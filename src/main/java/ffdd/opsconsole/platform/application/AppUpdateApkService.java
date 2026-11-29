package ffdd.opsconsole.platform.application;

import com.android.apksig.ApkVerifier;
import ffdd.opsconsole.content.push.NativePushService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import net.dongliu.apk.parser.ApkFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
public class AppUpdateApkService {
    public static final long MAX_BYTES = 64L * 1024 * 1024;
    public static final String DOWNLOAD_PATH = "/api/app/updates/apk/";
    public static final String PRODUCTION_DOWNLOAD_PATH = "/app-updates/android/";
    public static final String PRODUCTION_ORIGIN = "https://api.uvel.ai";
    public static final String MIME = "application/vnd.android.package-archive";
    static final String MANAGED_PREFIX = "apk-sha256-";
    private static final String TEST_SIGNER = "30dd78c1168e4936cb8177dda82917637b2d19320fde0e792ad551ed4d67305a";
    // Certificate of the published ai.uvel.app APK, used for Android in-place upgrades.
    private static final String PRODUCTION_SIGNER = "38066bdb885ce8b52e29af497a32972c21ffcc421f122198fad02a21d02666e1";
    private final JdbcTemplate jdbc;
    private final ObjectStorageService storage;
    private final Environment environment;
    private final String origin;

    public AppUpdateApkService(JdbcTemplate jdbc, ObjectStorageService storage, Environment environment,
                              @Value("${nexion.app-updates.android-download-origin:}") String origin) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.environment = environment;
        this.origin = origin;
    }

    public boolean enabled() {
        if (production()) return true;
        return (UserAuthEnvironment.hasSingleActiveProfile(environment, "dev")
                || UserAuthEnvironment.hasSingleActiveProfile(environment, "test"))
                && Boolean.TRUE.equals(environment.getProperty("nexion.deployment.public-test", Boolean.class))
                && "https://api-test.uvel.ai".equals(origin);
    }

    public boolean production() {
        return UserAuthEnvironment.hasSingleActiveProfile(environment, "prod");
    }

    private String signer() {
        return production() ? PRODUCTION_SIGNER : TEST_SIGNER;
    }

    String downloadUrl(String hash) {
        return production() ? PRODUCTION_ORIGIN + PRODUCTION_DOWNLOAD_PATH + hash + ".apk"
                : origin + DOWNLOAD_PATH + hash + ".apk";
    }

    public record Registered(String artifactId, String versionName, int latestBuild, String sha256) {}

    @Transactional
    public Registered upload(MultipartFile apk) {
        if (!enabled()) throw new BizException(403, "此环境尚未启用 APK 上传");
        if (apk.isEmpty() || apk.getSize() > MAX_BYTES) throw new BizException(413, "APK 须小于等于 64 MB");
        Path temp = null;
        try {
            temp = Files.createTempFile("uvel-app-update-", ".apk");
            apk.transferTo(temp);
            var verified = new ApkVerifier.Builder(temp.toFile()).build().verify();
            if (!verified.isVerified() || (!production() && !verified.isVerifiedUsingV2Scheme()) || verified.getSignerCertificates().size() != 1
                    || !signer().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(verified.getSignerCertificates().get(0).getEncoded())))) {
                throw new BizException(422, "APK 签名与本环境已发布的安装包不符");
            }
            String version;
            int build;
            try (ApkFile parser = new ApkFile(temp.toFile())) {
                var metadata = parser.getApkMeta();
                String packageName = production() ? NativePushService.PRODUCTION_ANDROID_PACKAGE : NativePushService.TEST_ANDROID_PACKAGE;
                if (!packageName.equals(metadata.getPackageName()) || metadata.getVersionCode() == null
                        || metadata.getVersionCode() < 1 || metadata.getVersionCode() > Integer.MAX_VALUE
                        || metadata.getVersionName() == null || metadata.getVersionName().isBlank()
                        || metadata.getVersionName().length() > 48) {
                    throw new BizException(422, "APK 包名或版本不符合本环境的发布要求");
                }
                version = metadata.getVersionName();
                build = metadata.getVersionCode().intValue();
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(temp), digest)) {
                stream.transferTo(java.io.OutputStream.nullOutputStream());
            }
            String hash = HexFormat.of().formatHex(digest.digest());
            String id = MANAGED_PREFIX + hash;
            String url = downloadUrl(hash);
            jdbc.update("""
                    INSERT INTO nx_app_update_artifact(artifact_id,platform,version_name,latest_build,download_url,sha256)
                    VALUES (?,'android',?,?,?,?) ON DUPLICATE KEY UPDATE artifact_id=artifact_id
                    """, id, version, build, url, hash);
            Integer exact = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM nx_app_update_artifact
                    WHERE artifact_id=? AND platform='android' AND version_name=? AND latest_build=?
                      AND download_url=? AND sha256=? AND available=TRUE
                    """, Integer.class, id, version, build, url, hash);
            if (exact == null || exact != 1) throw new BizException(409, "该构建号已有其他产物，或产物已撤销");
            String key = objectKey(hash);
            if (!storage.exists(key)) {
                try (InputStream body = Files.newInputStream(temp)) {
                    storage.put(key, MIME, body, Files.size(temp));
                }
            }
            return new Registered(id, version, build, hash);
        } catch (IOException | GeneralSecurityException | com.android.apksig.apk.ApkFormatException ex) {
            throw new BizException(422, "无法读取或校验 APK");
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); }
                catch (IOException ignored) { temp.toFile().deleteOnExit(); }
            }
        }
    }

    public boolean published(String hash) {
        if (!enabled() || !hash.matches("[a-f0-9]{64}")) return false;
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM nx_app_update_platform s
                JOIN nx_app_update_artifact a ON a.artifact_id=JSON_UNQUOTE(JSON_EXTRACT(s.state_json,'$.livePackage.artifactId'))
                WHERE s.platform='android' AND a.platform='android' AND a.available=TRUE AND a.artifact_id=?
                  AND a.sha256=? AND a.sha256=JSON_UNQUOTE(JSON_EXTRACT(s.state_json,'$.livePackage.sha256'))
                  AND a.download_url=? AND a.download_url=JSON_UNQUOTE(JSON_EXTRACT(s.state_json,'$.livePackage.downloadUrl'))
                """, Integer.class, MANAGED_PREFIX + hash, hash, downloadUrl(hash));
        return count != null && count == 1 && stored(hash);
    }

    boolean stored(String hash) {
        return storage.exists(objectKey(hash));
    }

    public InputStream open(String hash) {
        return storage.get(objectKey(hash));
    }

    private static String objectKey(String hash) { return "app-updates/android/" + hash + ".apk"; }
}
