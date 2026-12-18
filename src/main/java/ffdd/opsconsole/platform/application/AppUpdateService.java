package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.shared.i18n.AppDisplayText;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.push.NativePushService;
import ffdd.opsconsole.content.push.mapper.NativePushMapper;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AppUpdateService {
    private final ffdd.opsconsole.shared.admin.AdminIdentities adminIdentities;
    private static final String IOS_SIGNING_PREFIX = "ios-signing-";
    private final JdbcTemplate jdbc;
    private final AppUpdateApkService apkUploads;
    private final ObjectMapper json;
    private final NativePushMapper push;
    private final AdminOperatorRoleResolver adminRoles;
    private final PlatformExperienceConfigService experience;
    private final Environment environment;
    @Value("${nexion.app-updates.android-download-origin:}")
    private final String androidDownloadOrigin;
    @Value("${nexion.app-updates.resource-public-key:}")
    private final String resourcePublicKey;
    @Value("${nexion.app-updates.ios-resource-bundle-id:}")
    private final String iosResourceBundleId;
    @Value("${nexion.app-updates.test-ios-install-url:}")
    private final String testIosInstallUrl;

    public record Text(String zh, String en, String vi) {}
    public record Artifact(String artifactId, String platform, String versionName, int latestBuild,
                           String updateType, String downloadUrl, String sha256, String appId, Integer minNativeBuild,
                           Integer maxNativeBuild, Long sizeBytes, String signature) {
        Policy policy(String releaseId, int minBuild, Text notes, Text reasons) {
            return new Policy(releaseId, artifactId, versionName, latestBuild, minBuild, updateType, downloadUrl,
                    sha256, notes, reasons, appId, minNativeBuild, maxNativeBuild, sizeBytes, signature);
        }
    }
    public record Policy(String releaseId, String artifactId, String versionName, int latestBuild, int minBuild,
                         String updateType, String downloadUrl, String sha256, Text notes, Text reasons, String appId,
                         Integer minNativeBuild, Integer maxNativeBuild, Long sizeBytes, String signature) {}
    public record SigningVersion(String versionName, JsonNode latestBuild) {}
    public record Draft(String artifactId, Integer minBuild, Text notes, Text reasons,
                        @JsonInclude(JsonInclude.Include.NON_NULL) SigningVersion iosSigning) {}
    public record Command(Long revision, UUID requestId, String reason, Draft policy) {}
    public record PublicView(String platform, String decision, Policy policy) {}
    public record Snapshot(String status, Policy live, Policy candidate, boolean restoring, Policy livePackage, Policy liveResource,
                           Policy previousPackage, Policy previousResource) {}
    public record Event(String action, String actor, String reason, String createdAt, Snapshot before, Snapshot after,
                        ffdd.opsconsole.shared.admin.AdminIdentities.Identity actorIdentity) {}
    public record AdminView(String platform, long revision, String status, Policy live, Policy candidate, Policy previous,
                            boolean canRestore, boolean restoring, String requestReason, List<Artifact> artifacts,
                            List<String> allowedActions, List<Event> history, Policy livePackage, Policy liveResource,
                            Policy previousPackage, Policy previousResource, boolean autoPublishOnApproval, boolean apkUploadEnabled, boolean androidPublishPush, String iosSigningUrl,
                            boolean iosSigningEntry, String iosSigningAddressRequiredMessage) {}

    // All mutable candidate fields belong to one platform row, locked throughout a command.
    public static class State {
        public String status = "idle";
        public Policy live, candidate, previous;
        public Policy livePackage, liveResource, previousPackage, previousResource;
        public Policy legacyAndroidPackage, legacyIosPackage;
        public boolean canRestore, restoring;
        public Set<String> editors = new LinkedHashSet<>();
        public String submitter, approver, requestReason;
        public Policy savedDraft;
        public Set<String> savedEditors;
    }
    private record Row(long revision, State state) {}
    private record Receipt(String action, String actorId, String hash) {}

    public PublicView current(String platform, int build, Integer resourceBuild, String appId, String hostPackage, boolean managedApk) {
        return current(platform, build, resourceBuild, appId, hostPackage, managedApk, false);
    }

    public PublicView current(String platform, int build, Integer resourceBuild, String appId, String hostPackage,
                              boolean managedApk, boolean signingInstaller) {
        checkPlatform(platform);
        if (build < 1 || (resourceBuild != null && resourceBuild < 0)) throw new BizException("构建号无效");
        State s = load(platform, false).state;
        List<Artifact> available = artifacts(platform);
        Policy pkg = s.livePackage;
        if (pkg != null && managedApk(pkg.artifactId)
                && !(apkUploads.production() ? NativePushService.PRODUCTION_ANDROID_PACKAGE.equals(hostPackage)
                : managedApk && NativePushService.TEST_ANDROID_PACKAGE.equals(hostPackage))) {
            pkg = s.legacyAndroidPackage;
        }
        if (apkUploads.production() && manualIos(pkg)
                && (!signingInstaller || !NativePushService.PRODUCTION_IOS_BUNDLE.equals(hostPackage))) {
            pkg = s.legacyIosPackage;
        }
        if (pkg != null && !currentArtifact(available, pkg)) pkg = null;
        if (pkg != null && testIosPackage(platform, pkg.updateType, pkg.downloadUrl)
                && !NativePushService.TEST_APNS_TOPIC.equals(hostPackage)) pkg = null;
        if (pkg != null && build < pkg.latestBuild)
            return new PublicView(platform, build < pkg.minBuild ? "required" : "optional", pkg);
        Policy resource = s.liveResource;
        if (resourceBuild != null && resource != null && build >= resource.minNativeBuild && build <= resource.maxNativeBuild
                && resource.appId.equals(appId) && matchesResourceHost(platform, appId, hostPackage)
                && currentArtifact(available, resource))
            return new PublicView(platform, resourceBuild < resource.latestBuild ? "optional" : "current", resource);
        return new PublicView(platform, pkg == null ? "none" : "current", pkg);
    }

    private boolean matchesResourceHost(String platform, String appId, String hostPackage) {
        if ("ios".equals(platform)) return !iosResourceBundleId.isBlank() && iosResourceBundleId.equals(hostPackage);
        return "HBuilder".equals(appId) ? "io.dcloud.HBuilder".equals(hostPackage) : "ai.uvel.app".equals(hostPackage);
    }

    @Transactional(readOnly = true)
    public AdminView overview(String platform, Authentication admin) {
        checkPlatform(platform);
        return view(platform, load(platform, false), admin);
    }

    @Transactional
    public AdminView change(String platform, String action, Command command, Authentication admin) {
        checkPlatform(platform);
        if (command == null || command.revision == null || command.revision < 0 || command.requestId == null)
            throw new BizException("请提供当前修订号与操作编号");
        String reason = command.reason == null ? "" : command.reason.trim();
        if ((!action.equals("save") && reason.length() < 8) || reason.length() > 200)
            throw new BizException("操作理由须为 8 至 200 字");
        if (!action.equals("save") && command.policy != null) throw new BizException("该操作不能修改策略内容");

        Row row = load(platform, true);
        String actor = admin.getName();
        String hash = digest(encode(command));
        List<Receipt> receipts = jdbc.query(
                "SELECT action,actor_id,request_hash FROM nx_app_update_history WHERE platform=? AND request_id=?",
                (r,n) -> new Receipt(r.getString(1), r.getString(2), r.getString(3)), platform, command.requestId.toString());
        if (!receipts.isEmpty()) {
            if (!receipts.get(0).equals(new Receipt(action, actor, hash))) throw new BizException(409, "操作编号已被使用");
            return view(platform, row, admin);
        }
        if (row.revision != command.revision) throw new BizException(409, "策略已变更，请刷新");
        State state = row.state;
        if (!actions(platform, state, admin).contains(action))
            throw new BizException(403, "当前账号或审批状态不允许这项操作");
        Snapshot before = snapshot(state);
        switch (action) {
            case "save" -> {
                Draft draft = command.policy;
                if (draft == null || draft.minBuild == null) throw new BizException("请填写版本策略");
                if (draft.iosSigning != null && draft.artifactId != null) throw new BizException("请选择一种发布来源");
                Artifact a = draft.iosSigning == null ? artifact(platform, draft.artifactId) : signingArtifact(platform, draft.iosSigning);
                Policy baseline = "resource".equals(a.updateType) ? state.liveResource : state.livePackage;
                if (baseline != null && a.latestBuild <= baseline.latestBuild)
                    throw new BizException("构建号必须大于同类线上构建号");
                if ("resource".equals(a.updateType) && draft.minBuild != 1) throw new BizException("日常更新只能设为推荐更新");
                if (draft.minBuild < 1 || draft.minBuild > a.latestBuild) throw new BizException("最低支持构建号超出范围");
                List<String> operatingLanguages = experience.operatingLanguages();
                Text notes = texts(draft.notes, true, operatingLanguages);
                Text reasons = draft.reasons;
                if (baseline != null && draft.minBuild <= baseline.minBuild
                        && (reasons == null || reasons.equals(new Text("", "", "")))) reasons = baseline.reasons;
                reasons = texts(reasons, draft.minBuild > 1, operatingLanguages);
                state.candidate = a.policy(UUID.randomUUID().toString(), draft.minBuild, notes, reasons);
                state.editors.add(actor);
                state.status = "draft";
            }
            case "restore" -> {
                state.savedDraft = state.candidate;
                state.savedEditors = new LinkedHashSet<>(state.editors);
                state.candidate = state.previous;
                state.editors.clear();
                state.restoring = true;
                checkArtifact(platform, state.previousPackage);
                checkArtifact(platform, state.previousResource);
                submit(state, actor, reason);
            }
            case "submit" -> {
                Policy baseline = "resource".equals(state.candidate.updateType) ? state.liveResource : state.livePackage;
                if (baseline != null && state.candidate.latestBuild <= baseline.latestBuild)
                    throw new BizException(409, "请重新选择高于线上版本的安装包");
                if (manualIos(state.candidate)) checkSigningCandidate(platform, state.candidate);
                else checkArtifact(platform, state.candidate);
                state.editors.add(actor);
                submit(state, actor, reason);
            }
            case "withdraw", "reject" -> finishCandidate(state, false);
            case "approve" -> {
                if (!state.restoring && manualIos(state.candidate)) checkSigningCandidate(platform, state.candidate);
                state.approver = actor;
                state.status = "approved";
                if (autoPublish(platform, state)) {
                    Policy candidate = state.candidate;
                    publish(platform, state);
                    queuePackageUpdate(platform, candidate);
                }
            }
            case "publish" -> {
                Policy candidate = state.restoring ? null : state.candidate;
                publish(platform, state);
                if (androidPublishPush(platform, candidate)) queuePackageUpdate(platform, candidate);
            }
            default -> throw new BizException("未知操作");
        }
        long revision = row.revision + 1;
        jdbc.update("UPDATE nx_app_update_platform SET revision=?,state_json=? WHERE platform=?",
                revision, encode(state), platform);
        jdbc.update("""
                INSERT INTO nx_app_update_history(platform,revision,request_id,request_hash,actor_id,actor,action,reason,before_json,after_json)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, platform, revision, command.requestId.toString(), hash, actor, AdminActorResolver.resolve(actor), action,
                reason, encode(before), encode(snapshot(state)));
        return view(platform, new Row(revision, state), admin);
    }

    private void publish(String platform, State state) {
        if (state.restoring) {
            checkArtifact(platform, state.previousPackage);
            checkArtifact(platform, state.previousResource);
        } else {
            if (manualIos(state.candidate)) registerSigningRelease(platform, state.candidate);
            checkArtifact(platform, state.candidate);
        }
        Policy oldPackage = state.livePackage, oldResource = state.liveResource;
        if (state.restoring) {
            state.livePackage = state.previousPackage;
            state.liveResource = state.previousResource;
        } else if ("resource".equals(state.candidate.updateType)) state.liveResource = state.candidate;
        else state.livePackage = state.candidate;
        if ("android".equals(platform) && oldPackage != null && !managedApk(oldPackage.artifactId)) {
            state.legacyAndroidPackage = oldPackage;
        }
        if (apkUploads.production() && "ios".equals(platform) && oldPackage != null && !manualIos(oldPackage)) {
            state.legacyIosPackage = oldPackage;
        }
        state.previousPackage = oldPackage;
        state.previousResource = oldResource;
        state.previous = state.live;
        state.canRestore = true;
        state.live = state.candidate;
        finishCandidate(state, true);
    }

    private void queuePackageUpdate(String platform, Policy candidate) {
        int sandbox = UserAuthEnvironment.resolve(environment).orElseThrow() == UserAuthEnvironment.SANDBOX ? 1 : 0;
        String topic = apkUploads.production() ? null : NativePushService.TEST_APNS_TOPIC;
        push.createPackageUpdateNotices(platform, candidate.latestBuild, candidate.versionName, sandbox, topic);
        push.queuePackageUpdateNotices(platform, candidate.latestBuild, sandbox, topic);
    }

    private boolean androidPublishPush(String platform, Policy candidate) {
        return "android".equals(platform) && candidate != null && "package".equals(candidate.updateType) && apkUploads.enabled();
    }

    private static boolean managedApk(String id) {
        return id != null && id.startsWith(AppUpdateApkService.MANAGED_PREFIX);
    }

    private boolean autoPublish(String platform, State state) {
        return !state.restoring && state.candidate != null
                && (testIosPackage(platform, state.candidate.updateType, state.candidate.downloadUrl)
                || (apkUploads.production() && "ios".equals(platform) && manualIos(state.candidate)));
    }

    private boolean testIosPackage(String platform, String type, String downloadUrl) {
        return "ios".equals(platform) && "package".equals(type)
                && Boolean.TRUE.equals(environment.getProperty("nexion.deployment.public-test", Boolean.class))
                && UserAuthEnvironment.resolve(environment).isPresent()
                && testIosInstallUrl.matches("https://[a-z0-9-]+[.]wvedkov[.]cn:8443/api/c/[a-zA-Z0-9]+")
                && testIosInstallUrl.equals(downloadUrl);
    }

    private String signingUrl(String platform) {
        if (!"ios".equals(platform)) return "";
        if (apkUploads.production()) return experience.officialIosInstaller();
        boolean test = (UserAuthEnvironment.hasSingleActiveProfile(environment, "dev")
                || UserAuthEnvironment.hasSingleActiveProfile(environment, "test"))
                && testIosPackage(platform, "package", testIosInstallUrl);
        return test ? testIosInstallUrl : "";
    }

    private static boolean manualIos(Policy policy) {
        return policy != null && policy.artifactId.startsWith(IOS_SIGNING_PREFIX);
    }

    private String signingAddressRequiredMessage() {
        return apkUploads.production() ? "请先配置官方 iOS 安装地址" : "请先配置测试 iOS 安装地址";
    }

    private Artifact signingArtifact(String platform, SigningVersion input) {
        String url = signingUrl(platform);
        if (url.isBlank()) throw new BizException(403, signingAddressRequiredMessage());
        String version = input.versionName == null ? "" : input.versionName.strip();
        if (version.isBlank() || version.length() > 48 || version.chars().anyMatch(Character::isISOControl)
                || input.latestBuild == null || !input.latestBuild.isIntegralNumber() || !input.latestBuild.canConvertToInt()
                || input.latestBuild.intValue() < 1) {
            throw new BizException("请输入 iOS 版本号和实际构建号");
        }
        int build = input.latestBuild.intValue();
        var matching = artifacts(platform).stream()
                .filter(a -> "package".equals(a.updateType) && a.latestBuild == build).findFirst();
        if (matching.isPresent()) {
            Artifact existing = matching.get();
            if (!existing.downloadUrl.equals(url) || !existing.versionName.equals(version))
                throw new BizException(409, "该构建号已登记，版本号或安装地址不一致");
            return existing;
        }
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM nx_app_update_artifact WHERE platform='ios' AND latest_build=?",
                Integer.class, build);
        if (rows != null && rows > 0) throw new BizException(409, "该构建号已有不可用的登记记录");
        return new Artifact(IOS_SIGNING_PREFIX + build, platform, version, build, "package",
                url, signingFingerprint(url, version, build), null, null, null, null, null);
    }

    private String signingFingerprint(String url, String versionName, int build) {
        // The legacy iOS client requires a hex SHA field for the fixed signing link.
        // For operator-attested releases this identifies the declared release, not IPA bytes.
        return digest("ios-signing-v1\n" + url + "\n" + build + "\n" + versionName);
    }

    private void checkSigningCandidate(String platform, Policy policy) {
        Artifact expected = signingArtifact(platform, new SigningVersion(policy.versionName, json.getNodeFactory().numberNode(policy.latestBuild)));
        if (!expected.policy(policy.releaseId, policy.minBuild, policy.notes, policy.reasons).equals(policy))
            throw new BizException(409, "签商发布记录或安装地址已改变，请重新创建草稿");
    }

    private void registerSigningRelease(String platform, Policy policy) {
        checkSigningCandidate(platform, policy);
        jdbc.update("""
                INSERT INTO nx_app_update_artifact(artifact_id,platform,version_name,latest_build,download_url,sha256)
                VALUES (?,'ios',?,?,?,?) ON DUPLICATE KEY UPDATE artifact_id=artifact_id
                """, policy.artifactId, policy.versionName, policy.latestBuild, policy.downloadUrl, policy.sha256);
    }

    private void checkArtifact(String platform, Policy policy) {
        if (policy == null) return; // Approved recovery to the original, empty policy.
        if (!currentArtifact(artifacts(platform), policy) || (managedApk(policy.artifactId) && !apkUploads.stored(policy.sha256)))
            throw new BizException(409, "当前产物与送审版本不一致");
    }

    private boolean currentArtifact(List<Artifact> artifacts, Policy p) {
        return artifacts.stream().anyMatch(a -> a.artifactId.equals(p.artifactId)
                && a.policy(p.releaseId, p.minBuild, p.notes, p.reasons).equals(p));
    }

    private Artifact artifact(String platform, String id) {
        return artifacts(platform).stream().filter(a -> a.artifactId.equals(id)).findFirst()
                .orElseThrow(() -> new BizException(409, "该平台没有此可用的可信安装产物"));
    }

    private List<Artifact> artifacts(String platform) {
        return jdbc.query("""
                SELECT artifact_id,platform,version_name,latest_build,download_url,sha256,'package' AS update_type,
                       NULL AS app_id,NULL AS min_native_build,NULL AS max_native_build,NULL AS size_bytes,NULL AS signature
                FROM nx_app_update_artifact WHERE platform=? AND available=TRUE
                UNION ALL
                SELECT artifact_id,platform,version_name,latest_build,download_url,sha256,'resource',
                       app_id,min_native_build,max_native_build,size_bytes,signature
                FROM nx_app_update_resource WHERE platform=? AND available=TRUE ORDER BY latest_build DESC
                """, (r,n) -> new Artifact(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),
                        r.getString(7),r.getString(5),r.getString(6),r.getString(8),r.getObject(9,Integer.class),
                        r.getObject(10,Integer.class),r.getObject(11,Long.class),r.getString(12)), platform,platform)
                .stream().filter(this::trusted).toList();
    }

    private boolean trusted(Artifact a) {
        if (!a.sha256.matches("[a-f0-9]{64}") || a.latestBuild < 1 || a.versionName.isBlank()) return false;
        if (a.artifactId.startsWith(IOS_SIGNING_PREFIX)) return !a.downloadUrl.isBlank()
                && "package".equals(a.updateType) && a.downloadUrl.equals(signingUrl(a.platform))
                && a.artifactId.equals(IOS_SIGNING_PREFIX + a.latestBuild)
                && a.sha256.equals(signingFingerprint(a.downloadUrl, a.versionName, a.latestBuild));
        if ("resource".equals(a.updateType)) return trustedResource(a);
        if ("android".equals(a.platform)) {
            if (managedApk(a.artifactId)) return apkUploads.enabled()
                    && a.artifactId.equals(AppUpdateApkService.MANAGED_PREFIX + a.sha256)
                    && a.downloadUrl.equals(apkUploads.downloadUrl(a.sha256));
            return androidDownloadOrigin.matches("https://[a-zA-Z0-9.-]+")
                    && a.downloadUrl.equals(androidDownloadOrigin + "/app-updates/android/" + a.sha256 + ".apk");
        }
        return testIosPackage(a.platform, a.updateType, a.downloadUrl)
                || a.downloadUrl.matches("https://apps[.]apple[.]com/(?:[a-z]{2}/)?app/(?:[A-Za-z0-9_%.-]+/)?id[0-9]+");
    }

    private boolean trustedResource(Artifact a) {
        boolean samsungTestBase = "https://api-test.uvel.ai".equals(androidDownloadOrigin) && "android".equals(a.platform)
                && "HBuilder".equals(a.appId) && a.minNativeBuild == 1532 && a.maxNativeBuild == 1532;
        if (resourcePublicKey.isBlank() || ("ios".equals(a.platform) && iosResourceBundleId.isBlank())
                || !androidDownloadOrigin.matches("https://[a-zA-Z0-9.-]+")
                || !a.downloadUrl.equals(androidDownloadOrigin + "/app-updates/" + a.platform + "/" + a.sha256 + ".wgt")
                || !a.signature.matches("[a-f0-9]{128}") || (!"__UNI__G77FFD9D".equals(a.appId) && !samsungTestBase)
                || a.versionName.indexOf('\n') >= 0 || a.versionName.indexOf('\r') >= 0
                || a.minNativeBuild < 1 || a.maxNativeBuild < a.minNativeBuild
                || a.sizeBytes <= 0) return false;
        String manifest = String.join("\n", "uvel-test-resource-v1", a.platform, a.appId, a.versionName,
                String.valueOf(a.latestBuild),String.valueOf(a.minNativeBuild),String.valueOf(a.maxNativeBuild),
                String.valueOf(a.sizeBytes),a.sha256);
        try {
            ECPublicKey key = (ECPublicKey) KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(resourcePublicKey)));
            if (key.getParams().getCurve().getField().getFieldSize() != 256) return false;
            Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(key);
            verifier.update(manifest.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(HexFormat.of().parseHex(a.signature));
        } catch (IllegalArgumentException | GeneralSecurityException invalid) {
            return false;
        }
    }

    private void submit(State s, String actor, String reason) {
        s.status = "pending";
        s.submitter = actor;
        s.requestReason = reason;
    }

    private void finishCandidate(State s, boolean published) {
        if (s.restoring) {
            s.candidate = s.savedDraft;
            s.editors = s.savedEditors;
            s.savedDraft = null;
            s.savedEditors = null;
        } else if (published) {
            s.candidate = null;
            s.editors.clear();
        }
        s.restoring = false;
        s.submitter = s.approver = s.requestReason = null;
        s.status = s.candidate == null ? "idle" : "draft";
    }

    private List<String> actions(String platform, State s, Authentication admin) {
        String actor = admin.getName();
        boolean write = admin.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("platform_a3_write"));
        boolean approve = admin.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("platform_a2_operation_approve"));
        List<String> actions = new ArrayList<>();
        if (write && (s.status.equals("idle") || s.status.equals("draft"))) {
            actions.add("save");
            if (s.status.equals("draft")) actions.add("submit");
            if (s.canRestore) actions.add("restore");
        }
        if (s.status.equals("pending")) {
            if (write && actor.equals(s.submitter)) actions.add("withdraw");
            if (approve && !actor.equals(s.submitter) && !s.editors.contains(actor)
                    && (!autoPublish(platform, s) || "SUPER_ADMIN".equals(adminRoles.resolveCode()))) {
                actions.addAll(List.of("approve","reject"));
            }
        }
        if (write && s.status.equals("approved") && !actor.equals(s.approver)) actions.add("publish");
        return actions;
    }

    private static Text texts(Text t, boolean required, List<String> operatingLanguages) {
        if (t == null) t = new Text("", "", "");
        String english = text(t.en, required);
        String chinese = text(t.zh, required && operatingLanguages.contains("zh"));
        String vietnamese = text(t.vi, required && operatingLanguages.contains("vi"));
        AppDisplayText.requireNoHan("en", english);
        AppDisplayText.requireNoHan("vi", vietnamese);
        return new Text(chinese.isEmpty() && !operatingLanguages.contains("zh") ? english : chinese,
                english, vietnamese.isEmpty() && !operatingLanguages.contains("vi") ? english : vietnamese);
    }

    private static String text(String value, boolean required) {
        String clean = value == null ? "" : value.strip();
        if ((required && clean.isEmpty()) || clean.length() > 2000) throw new BizException("请检查三种语言的说明，单项上限 2000 字");
        return clean;
    }

    private static void checkPlatform(String p) {
        if (!"android".equals(p) && !"ios".equals(p)) throw new BizException("请选择 Android 或 iOS");
    }

    private Row load(String platform, boolean lock) {
        String sql = "SELECT revision,state_json FROM nx_app_update_platform WHERE platform=?" + (lock ? " FOR UPDATE" : "");
        return jdbc.queryForObject(sql, (r,n) -> {
            State s = decode(r.getString(2), State.class);
            // Existing platform rows contain only native package snapshots.
            if (s.livePackage == null && s.live != null && "package".equals(s.live.updateType)) s.livePackage = s.live;
            if (s.previousPackage == null && s.previous != null && "package".equals(s.previous.updateType)) s.previousPackage = s.previous;
            return new Row(r.getLong(1), s);
        }, platform);
    }

    private Snapshot snapshot(State s) {
        return new Snapshot(s.status, s.live, s.candidate, s.restoring, s.livePackage, s.liveResource, s.previousPackage, s.previousResource);
    }

    private AdminView view(String platform, Row row, Authentication admin) {
        State s = row.state;
        String iosSigningUrl = signingUrl(platform);
        String addressRequiredMessage = "ios".equals(platform) && iosSigningUrl.isBlank()
                ? signingAddressRequiredMessage()
                : null;
        var directory = adminIdentities.load();
        List<Event> history = jdbc.query("""
                SELECT action,actor,reason,created_at,before_json,after_json,
                       IF(actor_id REGEXP '^[1-9][0-9]*$',CAST(actor_id AS UNSIGNED),NULL) AS admin_id
                FROM nx_app_update_history
                WHERE platform=? ORDER BY revision DESC LIMIT 100
                """, (r,n) -> new Event(r.getString(1),r.getString(2),r.getString(3),r.getTimestamp(4).toInstant().toString(),
                        decode(r.getString(5),Snapshot.class),decode(r.getString(6),Snapshot.class),
                        directory.resolveActor(r.getObject(7, Long.class), r.getString(2), r.getTimestamp(4).toLocalDateTime())),platform);
        return new AdminView(platform,row.revision,s.status,s.live,s.candidate,s.previous,s.canRestore,s.restoring,
                s.requestReason,artifacts(platform),actions(platform,s,admin),history,s.livePackage,s.liveResource,
                s.previousPackage,s.previousResource,autoPublish(platform,s),
                "android".equals(platform) && apkUploads.enabled(), !s.restoring && androidPublishPush(platform, s.candidate),
                iosSigningUrl.isBlank() ? null : iosSigningUrl, !iosSigningUrl.isBlank(), addressRequiredMessage);
    }

    private String encode(Object object) {
        try { return json.writeValueAsString(object); }
        catch (JsonProcessingException e) { throw new IllegalStateException("版本策略无法序列化", e); }
    }

    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value,type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("版本策略记录损坏", e); }
    }

    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
