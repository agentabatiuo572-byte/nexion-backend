package ffdd.opsconsole.team.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NumericNode;
import ffdd.opsconsole.content.application.PublishedContentSnapshot;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.core.env.Environment;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.core.context.SecurityContextHolder;

/** Structured publication of the Rank "How it works" policy. */
@Service
@RequiredArgsConstructor
public class PublishedRankHowPolicyService {
    static final String CONFIG_KEY = "team.rank_how.published";
    static final String B155_ARCHIVE_KEY = "team.rank_how.b155_previous";
    private static final String B155_REASON = "按 11.23 等级规则更新等级说明";
    /** Shipped default guide; it is the published content until operations publish their own version. */
    static final String DEFAULT_RESOURCE = "/policies/rank-how-policy-default-2026.11.30.json";
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{7,95}");
    private final PlatformConfigFacade config;
    private final Environment environment;
    private final AuditLogService audit;
    private final VRankPromotionEngine promotionEngine;
    private final LeadershipPoolConfigGuard leadershipPoolConfigGuard;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String defaultPolicy = ffdd.opsconsole.content.application.PublishedContentDefaults.read(DEFAULT_RESOURCE);
    private final Map<String, Object> defaultPublication = parse(defaultPolicy);

    public ApiResult<Map<String, Object>> publicPolicy(String requestedLocale) {
        try {
            Map<String, Object> stored = PublishedContentSnapshot.published(read());
            Map<String, Object> document = "PUBLISHED".equals(stored.get("status")) ? stored : defaultPublication;
            String version = text(document.get("version"));
            Map<String, Object> locales = map(document.get("locales"));
            String locale = resolveLocale(locales, requestedLocale);
            Map<String, Object> policy = map(locales == null ? null : locales.get(locale));
            if (version == null || policy == null || !validPolicy(policy)) return unavailable();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hero", policy.get("hero"));
            out.put("sections", ((List<?>) policy.get("sections")).stream().map(raw -> {
                Map<String, Object> section = map(raw);
                return Map.of("id", section.get("id"), "title", section.get("title"),
                        "body", section.get("body"), "order", section.get("order"));
            }).toList());
            out.put("version", version);
            out.put("locale", locale);
            out.put("status", "PUBLISHED");
            out.put("source", "server");
            out.put("rules", publicRuleFacts());
            String sourceEnvironment = sourceEnvironment();
            String runId = "";
            if ("SANDBOX".equals(sourceEnvironment)) {
                runId = environment.getProperty("NEXION_ACCEPTANCE_RUN_ID", "").trim();
                if (!RUN_ID.matcher(runId).matches()) return unavailable();
            }
            out.put("sourceEnvironment", sourceEnvironment);
            out.put("runId", runId);
            return ApiResult.ok(out);
        } catch (Exception ex) { return unavailable(); }
    }

    public ApiResult<Map<String, Object>> adminView() {
        try {
            Map<String, Object> value = read();
            if (value.isEmpty()) value = defaultAdminDocument();
            value = PublishedContentSnapshot.admin(value);
            PublishedContentSnapshot.markDefaultPublic(value);
            value.put("source", "server");
            value.put("configKey", CONFIG_KEY);
            var previous = config.activeValue(B155_ARCHIVE_KEY).map(this::parse)
                    .map(PublishedContentSnapshot::published).orElseGet(Map::of);
            if (!previous.isEmpty()) value.put("previousPublication", previous);
            return ApiResult.ok(value);
        } catch (Exception ex) {
            Map<String, Object> value = defaultAdminDocument();
            value.put("configKey", CONFIG_KEY);
            return ApiResult.ok(value);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void publishRevisedDefaultOnce() {
        if (config.activeValue(B155_ARCHIVE_KEY).isPresent()) return;

        String stored = config.activeValueForUpdate(CONFIG_KEY).orElse("{}");
        Map<String, Object> before = parse(stored);
        if (!config.insertAdminValueIfMissing(B155_ARCHIVE_KEY, stored, "JSON", "published_content", B155_REASON)) {
            return;
        }

        Map<String, Object> previous = PublishedContentSnapshot.published(before);
        if (previous.isEmpty()) return;
        var result = publishShippedDefault(revision(before), B155_REASON);
        if (result.getCode() != 0) {
            throw new IllegalStateException("RANK_HOW_B155_PUBLICATION_FAILED: " + result.getMessage());
        }
    }

    /** Startup callers hold the configuration lock in their transaction. */
    ApiResult<Map<String, Object>> publishShippedDefault(long expectedRevision, String reason) {
        return write(text(defaultPublication.get("version")), "PUBLISHED", map(defaultPublication.get("locales")),
                expectedRevision, reason, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> update(String version, String status, Map<String, Object> locales,
                                                  Long expectedRevision, String reason) {
        return write(version, status, locales, expectedRevision, reason, "PUBLISHED".equals(status));
    }

    private ApiResult<Map<String, Object>> write(String version, String status, Map<String, Object> locales,
                                                 Long expectedRevision, String reason, boolean publishSavedDraft) {
        if (version == null || version.isBlank() || version.length() > 64
                || (!"PUBLISHED".equals(status) && !"DRAFT".equals(status))
                || locales == null || locales.isEmpty() || locales.size()>10
                || expectedRevision==null || expectedRevision<0
                || reason==null || reason.trim().length()<8 || reason.trim().length()>500)
            return ApiResult.fail(422, "RANK_HOW_POLICY_INVALID");
        for (Map.Entry<String,Object> entry : locales.entrySet()) {
            if(!entry.getKey().matches("(?:[a-z]{2}|fil)(?:-[a-z0-9]{2,8})?")) return ApiResult.fail(422,"RANK_HOW_POLICY_INVALID");
            Object raw=entry.getValue();
            Map<String, Object> policy = map(raw);
            if (policy == null || !validPolicy(policy)) return ApiResult.fail(422, "RANK_HOW_POLICY_INVALID");
        }
        try {
            Map<String,Object> before=read(true);
            long currentRevision=revision(before);
            String normalizedVersion = version.trim();
            if (currentRevision != expectedRevision || (publishSavedDraft
                    && (!"DRAFT".equals(before.get("status")) || !normalizedVersion.equals(before.get("version"))
                        || !sameLocales(before.get("locales"), locales)))) {
                return ApiResult.fail(409, "RANK_HOW_POLICY_VERSION_CONFLICT");
            }
            Map<String, Object> document = new LinkedHashMap<>();
            document.put("version", publishSavedDraft ? before.get("version") : normalizedVersion);
            document.put("status", status);
            document.put("locales", publishSavedDraft ? before.get("locales") : locales);
            document.put("revision",currentRevision+1);
            PublishedContentSnapshot.retainPublished(document, before);
            String serialized=mapper.writeValueAsString(document);
            if(serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>PublishedContentSnapshot.MAX_STORED_BYTES)
                return ApiResult.fail(422,"RANK_HOW_POLICY_TOO_LARGE");
            config.upsertAdminValue(CONFIG_KEY, serialized, "JSON", "published_content", reason.trim());
            boolean systemPublication = SecurityContextHolder.getContext().getAuthentication() == null;
            audit.recordRequired(AuditLogWriteRequest.builder().action("RANK_HOW_POLICY_CHANGED")
                    .actorType(systemPublication ? "SYSTEM" : "ADMIN")
                    .actorUsername(systemPublication ? "development-baseline" : null)
                    .resourceType("PUBLISHED_CONTENT").resourceId(CONFIG_KEY).result("SUCCESS").riskLevel("MEDIUM")
                    .detail(Map.of("beforeRevision",currentRevision,"afterRevision",currentRevision+1,
                            "status",status,"version",normalizedVersion,"reason",reason.trim())).build());
            return ApiResult.ok(PublishedContentSnapshot.admin(document));
        } catch (RuntimeException ex) { throw ex; }
        catch (Exception ex) { return ApiResult.fail(422, "RANK_HOW_POLICY_INVALID"); }
    }

    private boolean sameLocales(Object saved, Map<String, Object> submitted) {
        JsonNode savedLocales = mapper.valueToTree(saved);
        JsonNode submittedLocales = mapper.valueToTree(submitted);
        return savedLocales.equals((left, right) -> {
            if (left instanceof NumericNode a && right instanceof NumericNode b && !a.isNaN() && !b.isNaN()) {
                return a.decimalValue().compareTo(b.decimalValue());
            }
            return left.equals(right) ? 0 : 1;
        }, submittedLocales);
    }

    private boolean validPolicy(Map<String, Object> policy) {
        if (!bounded(policy.get("hero"),500) || !(policy.get("sections") instanceof List<?> sections)
                || sections.isEmpty() || sections.size()>100) return false;
        java.util.Set<String> ids=new java.util.HashSet<>();
        for (Object raw : sections) {
            Map<String, Object> section = map(raw);
            if (section == null || !bounded(section.get("id"),64) || !bounded(section.get("title"),256)
                    || !bounded(section.get("body"),10_000) || !ids.add(text(section.get("id")))) return false;
            Object order = section.get("order");
            if (!(order instanceof Number number) || number.doubleValue()!=Math.rint(number.doubleValue())
                    || number.doubleValue()<0 || number.doubleValue()>9_007_199_254_740_991D) return false;
        }
        return true;
    }

    /** Operations edit from the shipped default; revision 0 lets them save the first draft. */
    private Map<String, Object> defaultAdminDocument() {
        Map<String, Object> document = parse(defaultPolicy);
        document.put("revision", 0);
        document.put("defaultContent", true);
        return document;
    }
    private Map<String, Object> parse(String raw) {
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            throw new IllegalStateException("RANK_HOW_DEFAULT_INVALID", ex);
        }
    }
    private Map<String, Object> read() throws Exception { return read(false); }
    private Map<String,Object> read(boolean lock)throws Exception{return mapper.readValue((lock?config.activeValueForUpdate(CONFIG_KEY):config.activeValue(CONFIG_KEY)).orElse("{}"),new TypeReference<>(){});}
    private long revision(Map<String,Object> document){Object raw=document.get("revision");if(raw==null)return 0;if(!(raw instanceof Number number)||number.longValue()<0||number.doubleValue()!=number.longValue())throw new IllegalArgumentException("RANK_HOW_REVISION_INVALID");return number.longValue();}
    @SuppressWarnings("unchecked") private Map<String, Object> map(Object value) { return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : null; }
    private String resolveLocale(Map<String, Object> locales, String requested) {
        if (locales == null) return "";
        String normalized = normalize(requested);
        if (map(locales.get(normalized)) != null) return normalized;
        String language = normalized.split("-")[0];
        if (map(locales.get(language)) != null) return language;
        return map(locales.get("en")) == null ? "" : "en";
    }
    private String normalize(String value) { String locale = value == null ? "en" : value.trim().replace('_', '-').toLowerCase(Locale.ROOT); return locale.isBlank() ? "en" : locale; }
    private String text(Object value) { String text = value == null ? null : String.valueOf(value).trim(); return text == null || text.isBlank() ? null : text; }
    private boolean bounded(Object value,int max){String v=text(value);return v!=null&&v.length()<=max;}
    private ApiResult<Map<String, Object>> unavailable() { return ApiResult.fail(503, "RANK_HOW_POLICY_UNAVAILABLE"); }
    private String sourceEnvironment() {
        String[] profiles = environment == null ? new String[0] : environment.getActiveProfiles();
        if (profiles.length == 1 && "test".equals(profiles[0])) return "SANDBOX";
        if (profiles.length == 0 || (profiles.length == 1 && ("dev".equals(profiles[0]) || "prod".equals(profiles[0])))) {
            return "PRODUCTION";
        }
        throw new IllegalStateException("RANK_HOW_RUNTIME_PROFILE_INVALID");
    }

    private Map<String, Object> publicRuleFacts() {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("permanentProtection", promotionEngine.permanentProtectionEnabled());
        facts.put("qualifiedReferralSelfComputePoints", promotionEngine.qualifiedReferralSelfComputePoints());
        facts.put("leadershipConfigured", leadershipPoolConfigGuard.isConfigured());
        return facts;
    }
}
