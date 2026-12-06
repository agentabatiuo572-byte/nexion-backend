package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.growth.application.GrowthPublicStatsService;
import ffdd.opsconsole.media.application.OpsMediaUploadService;
import ffdd.opsconsole.media.dto.UploadedAsset;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * I8 官网动态配置中心：
 * - 单源聚合 PC 端 E1（仅已上架商品）、A3（下载入口）、H9（展示数字）、I5（法律）、J2（地区限制）
 * - 独立管理官网专属动态数据（9 语 SKU 图文与倍率、品牌历程、时钟、公告条、FAQ、SEO、快照回滚）
 * - 通过公开接口 /api/content/website/config 供官网前端 JS 即时拉取，无需重新编译部署
 */
@Service
public class OpsWebsiteConsoleService {
    private static final Logger log = LoggerFactory.getLogger(OpsWebsiteConsoleService.class);

    public static final String CONFIG_KEY = "content.website.config.v1";
    public static final String REVISIONS_KEY = "content.website.revisions.v1";
    public static final String CONFIG_GROUP = "content";
    public static final List<String> SUPPORTED_LOCALES = List.of("en", "vi", "zh", "es", "pt", "fr", "de", "ja", "ko");
    private static final int MAX_REVISIONS = 20;
    private static final Pattern WEBSITE_MEDIA_KEY_PATTERN = Pattern.compile(
            "^admin/content/website-sku-image/\\d{8}/[0-9a-f-]{36}\\.(?:jpg|jpeg|png|webp|gif)$");

    private final PlatformConfigFacade platformConfig;
    private final AuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;
    private final OpsMediaUploadService mediaUploadService;
    private final ObjectStorageService objectStorageService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, List<Map<String, String>>> defaultFaqsByLocale = loadDefaultFaqs();

    @Autowired
    public OpsWebsiteConsoleService(
            PlatformConfigFacade platformConfig,
            AuditLogService auditLogService,
            JdbcTemplate jdbcTemplate,
            OpsMediaUploadService mediaUploadService,
            ObjectStorageService objectStorageService) {
        this.platformConfig = platformConfig;
        this.auditLogService = auditLogService;
        this.jdbcTemplate = jdbcTemplate;
        this.mediaUploadService = mediaUploadService;
        this.objectStorageService = objectStorageService;
    }

    public ApiResult<Map<String, Object>> adminOverview() {
        Map<String, Object> stored = readStoredConfig();
        List<Map<String, Object>> revisions = readRevisions();
        Map<String, Object> synced = readSyncedSources();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", asInt(stored.get("version"), 1));
        out.put("updatedAt", stored.getOrDefault("updatedAt", Instant.now().toString()));
        out.put("updatedBy", stored.getOrDefault("updatedBy", "system"));
        out.put("supportedLocales", SUPPORTED_LOCALES);
        out.put("synced", synced);
        out.put("config", stored.get("config"));
        out.put("revisions", revisions);
        return ApiResult.ok(out);
    }

    public ApiResult<Map<String, Object>> publicConfig() {
        Map<String, Object> stored = readStoredConfig();
        Map<String, Object> config = asMap(stored.get("config"));
        Map<String, Object> synced = readSyncedSources();

        Map<String, Object> mergedStats = new LinkedHashMap<>(asMap(config.get("stats")));
        Map<String, Object> h9 = asMap(synced.get("h9Stats"));
        if (Boolean.TRUE.equals(mergedStats.get("syncDevicesFromH9")) && h9.get("activeDevices") != null) {
            mergedStats.put("activeDevices", h9.get("activeDevices"));
        }
        if (Boolean.TRUE.equals(mergedStats.get("syncJobsFromH9")) && h9.get("activeJobs") != null) {
            mergedStats.put("activeJobs", h9.get("activeJobs"));
        }

        List<Map<String, Object>> e1Skus = asListOfMaps(synced.get("e1ActiveSkus"));
        Map<String, Object> skuOverrides = asMap(config.get("skuOverrides"));
        List<Map<String, Object>> mergedSkus = new ArrayList<>();
        for (Map<String, Object> sku : e1Skus) {
            String skuId = String.valueOf(sku.getOrDefault("skuId", ""));
            Map<String, Object> ov = asMap(skuOverrides.get(skuId));
            boolean visible = ov.isEmpty() || !Boolean.FALSE.equals(ov.get("visible"));
            if (!visible) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>(sku);
            if (ov.get("multiplierDisplay") != null && !String.valueOf(ov.get("multiplierDisplay")).isBlank()) {
                item.put("multiplierDisplay", String.valueOf(ov.get("multiplierDisplay")).trim());
            }
            item.put("i18n", asMap(ov.get("i18n")));
            mergedSkus.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", asInt(stored.get("version"), 1));
        out.put("updatedAt", stored.getOrDefault("updatedAt", Instant.now().toString()));
        out.put("enabledLocales", config.getOrDefault("enabledLocales", List.of("en", "vi")));
        out.put("clock", asMap(config.get("clock")));
        out.put("stats", mergedStats);
        out.put("downloads", asMap(synced.get("a3Downloads")));
        out.put("skus", mergedSkus);
        out.put("brandHistory", asMap(config.get("brandHistory")));
        out.put("announcement", asMap(config.get("announcement")));
        out.put("faqs", asMap(config.get("faqs")));
        out.put("seo", asMap(config.get("seo")));
        return ApiResult.ok(out);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> saveAndPublish(
            Map<String, Object> incomingConfig,
            String reason,
            String operator) {
        if (incomingConfig == null || incomingConfig.isEmpty()) {
            return ApiResult.fail(422, "WEBSITE_CONFIG_REQUIRED");
        }
        String cleanReason = reason == null ? "" : reason.trim();
        if (cleanReason.length() < 2 || cleanReason.length() > 500) {
            return ApiResult.fail(422, "REASON_REQUIRED");
        }

        Map<String, Object> current = readStoredConfig();
        int nextVersion = asInt(current.get("version"), 1) + 1;
        String nowIso = Instant.now().toString();
        String actor = (operator == null || operator.isBlank()) ? "admin" : operator.trim();

        Map<String, Object> normalized = normalizeConfig(incomingConfig);
        Map<String, Object> nextDoc = new LinkedHashMap<>();
        nextDoc.put("version", nextVersion);
        nextDoc.put("updatedAt", nowIso);
        nextDoc.put("updatedBy", actor);
        nextDoc.put("config", normalized);

        persistConfig(nextDoc, cleanReason);
        appendRevision(nextVersion, cleanReason, actor, nowIso, normalized);
        writeAudit("CONTENT_WEBSITE_PUBLISH", actor, cleanReason, current.get("version"), nextVersion);

        return adminOverview();
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> rollback(
            Integer targetVersion,
            String reason,
            String operator) {
        if (targetVersion == null || targetVersion <= 0) {
            return ApiResult.fail(422, "TARGET_VERSION_REQUIRED");
        }
        List<Map<String, Object>> revisions = readRevisions();
        Map<String, Object> target = null;
        for (Map<String, Object> rev : revisions) {
            if (asInt(rev.get("version"), -1) == targetVersion) {
                target = rev;
                break;
            }
        }
        if (target == null || !(target.get("snapshot") instanceof Map<?, ?>)) {
            return ApiResult.fail(404, "WEBSITE_REVISION_NOT_FOUND");
        }

        String cleanReason = (reason == null || reason.isBlank())
                ? ("回滚官网配置至 v" + targetVersion)
                : reason.trim();
        if (cleanReason.length() > 500) {
            return ApiResult.fail(422, "REASON_TOO_LONG");
        }
        String actor = (operator == null || operator.isBlank()) ? "admin" : operator.trim();
        Map<String, Object> current = readStoredConfig();
        int nextVersion = asInt(current.get("version"), 1) + 1;
        String nowIso = Instant.now().toString();

        Map<String, Object> restored = normalizeConfig(asMap(target.get("snapshot")));
        Map<String, Object> nextDoc = new LinkedHashMap<>();
        nextDoc.put("version", nextVersion);
        nextDoc.put("updatedAt", nowIso);
        nextDoc.put("updatedBy", actor);
        nextDoc.put("config", restored);

        persistConfig(nextDoc, cleanReason);
        appendRevision(nextVersion, "回滚至 v" + targetVersion + "：" + cleanReason, actor, nowIso, restored);
        writeAudit("CONTENT_WEBSITE_ROLLBACK", actor, cleanReason, current.get("version"), nextVersion);

        return adminOverview();
    }

    public ApiResult<Map<String, Object>> uploadSkuImage(
            MultipartFile file,
            String skuId,
            String locale,
            String slot,
            String idempotencyKey,
            String operator) {
        if (file == null || file.isEmpty()) {
            return ApiResult.fail(422, "UPLOAD_FILE_REQUIRED");
        }
        String ct = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        if (!ct.equals("image/png") && !ct.equals("image/jpeg") && !ct.equals("image/webp") && !ct.equals("image/gif")) {
            return ApiResult.fail(422, "UNSUPPORTED_MEDIA_TYPE");
        }
        try {
            byte[] head = file.getBytes();
            if (!matchesImageMagic(head)) {
                return ApiResult.fail(422, "UNSUPPORTED_MEDIA_TYPE");
            }
        } catch (Exception ex) {
            return ApiResult.fail(422, "UPLOAD_READ_FAILED");
        }
        String key = (idempotencyKey == null || idempotencyKey.isBlank())
                ? ("website-sku-" + UUID.randomUUID())
                : idempotencyKey.trim();
        String entityId = (skuId == null || skuId.isBlank() ? "sku" : skuId.trim())
                + "_" + (locale == null || locale.isBlank() ? "en" : locale.trim())
                + "_" + (slot == null || slot.isBlank() ? "std" : slot.trim());
        UploadedAsset asset = mediaUploadService.upload(
                file, key, "content", "website-sku-image", "website_sku", entityId, operator);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assetId", asset.assetId());
        out.put("objectKey", asset.objectKey());
        out.put("contentType", asset.contentType());
        out.put("sizeBytes", asset.sizeBytes());
        out.put("previewUrl", "/api/admin/content/website/media?objectKey=" + asset.objectKey());
        out.put("publicUrl", "/api/content/website/media?objectKey=" + asset.objectKey());
        return ApiResult.ok(out);
    }

    private boolean matchesImageMagic(byte[] b) {
        if (b == null || b.length < 12) return false;
        // PNG: 89 50 4E 47
        if ((b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) return true;
        // JPEG: FF D8 FF
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return true;
        // GIF: GIF8
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return true;
        // WEBP: RIFF....WEBP
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return true;
        return false;
    }

    public Optional<MediaStream> loadPublicMedia(String objectKey) {
        if (objectKey == null || !WEBSITE_MEDIA_KEY_PATTERN.matcher(objectKey.trim()).matches()) {
            return Optional.empty();
        }
        String cleanKey = objectKey.trim();
        try {
            InputStream stream = objectStorageService.get(cleanKey);
            String lower = cleanKey.toLowerCase();
            String contentType = lower.endsWith(".png") ? "image/png"
                    : lower.endsWith(".webp") ? "image/webp"
                    : lower.endsWith(".gif") ? "image/gif" : "image/jpeg";
            return Optional.of(new MediaStream(stream, contentType));
        } catch (Exception ex) {
            log.warn("Failed to load website media objectKey={}: {}", cleanKey, ex.getMessage());
            return Optional.empty();
        }
    }

    public record MediaStream(InputStream stream, String contentType) { }

    // ================= 内部聚合：单源读取 E1 / A3 / H9 / I5 / J2 =================

    private Map<String, Object> readSyncedSources() {
        Map<String, Object> synced = new LinkedHashMap<>();
        synced.put("e1ActiveSkus", readE1ActiveSkus());
        synced.put("e1OffShelfCount", readE1OffShelfCount());
        synced.put("a3Downloads", readA3Downloads());
        synced.put("h9Stats", readH9Stats());
        synced.put("i5LegalStatus", "已自动同步 I5 法律条款与风险披露");
        synced.put("j2GeoStatus", "已自动同步 J2 地区访问限制");
        return synced;
    }

    private List<Map<String, Object>> readE1ActiveSkus() {
        if (jdbcTemplate == null) {
            return List.of();
        }
        try {
            return jdbcTemplate.query(
                    "SELECT p.product_no AS sku_id, p.name, p.price_usdt, p.hashrate, "
                            + "COALESCE(NULLIF(p.store_status,''), p.status, 'on') AS sale_status "
                            + "FROM nx_product p "
                            + "WHERE COALESCE(p.is_deleted, 0) = 0 "
                            + "  AND (LOWER(COALESCE(NULLIF(p.store_status,''),'')) IN ('on','active','listed','on_sale') "
                            + "       OR UPPER(COALESCE(p.status,'')) IN ('ACTIVE','ON_SALE')) "
                            + "ORDER BY p.price_usdt ASC, p.id ASC",
                    (rs, rowNum) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("skuId", rs.getString("sku_id"));
                        row.put("name", rs.getString("name"));
                        BigDecimal price = rs.getBigDecimal("price_usdt");
                        row.put("priceUsd", price == null ? BigDecimal.ZERO : price);
                        Object hr = rs.getObject("hashrate");
                        row.put("hashRate", hr == null ? "" : String.valueOf(hr));
                        row.put("status", "on");
                        return row;
                    });
        } catch (Exception ex) {
            log.debug("Failed to query E1 active SKUs: {}", ex.getMessage());
            return List.of();
        }
    }

    private int readE1OffShelfCount() {
        if (jdbcTemplate == null) {
            return 0;
        }
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM nx_product p "
                            + "WHERE COALESCE(p.is_deleted, 0) = 0 "
                            + "  AND NOT (LOWER(COALESCE(NULLIF(p.store_status,''),'')) IN ('on','active','listed','on_sale') "
                            + "           OR UPPER(COALESCE(p.status,'')) IN ('ACTIVE','ON_SALE'))",
                    Integer.class);
            return count == null ? 0 : count;
        } catch (Exception ex) {
            return 0;
        }
    }

    private Map<String, Object> readA3Downloads() {
        Map<String, Object> downloads = new LinkedHashMap<>();
        String iosUrl = firstConfig("app.download.ios.url", "platform.download.ios.url", "download.ios.url");
        String androidUrl = firstConfig("app.download.android.url", "platform.download.android.url", "download.android.url");
        String h5Url = firstConfig("app.download.h5.url", "platform.download.h5.url", "download.h5.url");
        downloads.put("ios", Map.of("url", iosUrl, "enabled", !iosUrl.isBlank()));
        downloads.put("android", Map.of("url", androidUrl, "enabled", !androidUrl.isBlank()));
        downloads.put("h5", Map.of("url", h5Url, "enabled", !h5Url.isBlank()));
        return downloads;
    }

    private Map<String, Object> readH9Stats() {
        Map<String, Object> h9 = new LinkedHashMap<>();
        String raw = firstConfig(GrowthPublicStatsService.VALUES_KEY, "growth.public_stats", "home.public_stats", "h9.public_stats");
        if (!raw.isBlank()) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(raw, new TypeReference<>() { });
                if (parsed.get("homeOnlineCurrent") != null) {
                    h9.put("activeDevices", parsed.get("homeOnlineCurrent"));
                }
                if (parsed.get("activeJobsBase") != null) {
                    h9.put("activeJobs", parsed.get("activeJobsBase"));
                }
            } catch (Exception ignored) { }
        }
        return h9;
    }

    private String firstConfig(String... keys) {
        if (platformConfig == null) {
            return "";
        }
        for (String key : keys) {
            Optional<String> val = platformConfig.activeValue(key);
            if (val.isPresent() && !val.get().isBlank()) {
                return val.get().trim();
            }
        }
        return "";
    }

    // ================= 持久化、默认模板与标准化 =================

    private Map<String, Object> readStoredConfig() {
        if (platformConfig != null) {
            Optional<String> raw = platformConfig.activeValue(CONFIG_KEY);
            if (raw.isPresent() && !raw.get().isBlank()) {
                try {
                    Map<String, Object> doc = objectMapper.readValue(raw.get(), new TypeReference<>() { });
                    if (doc.get("config") instanceof Map<?, ?>) {
                        Map<String, Object> cfg = asMap(doc.get("config"));
                        Map<String, Object> faqs = asMap(cfg.get("faqs"));
                        Map<String, Object> faqI18n = asMap(faqs.get("i18n"));
                        if (faqI18n.isEmpty() && !defaultFaqsByLocale.isEmpty()) {
                            faqs.put("i18n", new LinkedHashMap<>(defaultFaqsByLocale));
                            cfg.put("faqs", faqs);
                            doc.put("config", cfg);
                        }
                        return doc;
                    }
                } catch (Exception ex) {
                    log.warn("Invalid website config JSON in nx_config_item: {}", ex.getMessage());
                }
            }
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("version", 1);
        fallback.put("updatedAt", Instant.now().toString());
        fallback.put("updatedBy", "system");
        fallback.put("config", defaultConfig());
        return fallback;
    }

    private List<Map<String, Object>> readRevisions() {
        if (platformConfig == null) {
            return new ArrayList<>();
        }
        Optional<String> raw = platformConfig.activeValue(REVISIONS_KEY);
        if (raw.isEmpty() || raw.get().isBlank()) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(raw.get(), new TypeReference<>() { });
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private void persistConfig(Map<String, Object> doc, String remark) {
        try {
            String json = objectMapper.writeValueAsString(doc);
            String safeRemark = remark == null ? "" : (remark.length() > 240 ? remark.substring(0, 240) : remark);
            platformConfig.upsertAdminValue(CONFIG_KEY, json, "JSON", CONFIG_GROUP, safeRemark);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize website config", ex);
        }
    }

    private void appendRevision(int version, String summary, String actor, String timeIso, Map<String, Object> snapshot) {
        List<Map<String, Object>> list = new ArrayList<>(readRevisions());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("version", version);
        entry.put("summary", summary.length() > 240 ? summary.substring(0, 240) : summary);
        entry.put("actor", actor);
        entry.put("updatedAt", timeIso);
        entry.put("snapshot", snapshot);
        list.add(0, entry);
        if (list.size() > MAX_REVISIONS) {
            list = new ArrayList<>(list.subList(0, MAX_REVISIONS));
        }
        try {
            // Keep serialized JSON safely under MySQL TEXT (65,535 bytes) by trimming oldest snapshots if needed
            String json = objectMapper.writeValueAsString(list);
            while (list.size() > 1 && json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 52000) {
                list.remove(list.size() - 1);
                json = objectMapper.writeValueAsString(list);
            }
            platformConfig.upsertAdminValue(REVISIONS_KEY, json, "JSON", CONFIG_GROUP, "website revision v" + version);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to save website revision", ex);
        }
    }

    private void writeAudit(String action, String actor, String reason, Object beforeVer, Object afterVer) {
        if (auditLogService == null) {
            return;
        }
        try {
            auditLogService.record(AuditLogWriteRequest.builder()
                    .action(action)
                    .resourceType("website_config")
                    .resourceId(CONFIG_KEY)
                    .actorType("ADMIN")
                    .actorUsername(actor)
                    .result("SUCCESS")
                    .riskLevel("MEDIUM")
                    .detail(Map.of(
                            "module", "I8",
                            "reason", reason,
                            "beforeVersion", "v" + String.valueOf(beforeVer),
                            "afterVersion", "v" + String.valueOf(afterVer)))
                    .build());
        } catch (Exception ex) {
            log.debug("Audit log write skipped for {}: {}", action, ex.getMessage());
        }
    }

    private Map<String, Object> normalizeConfig(Map<String, Object> incoming) {
        Map<String, Object> defaults = defaultConfig();
        Map<String, Object> out = new LinkedHashMap<>(defaults);
        for (String key : List.of("enabledLocales", "clock", "stats", "skuOverrides", "brandHistory", "announcement", "faqs", "seo")) {
            if (incoming.containsKey(key) && incoming.get(key) != null) {
                out.put(key, incoming.get(key));
            }
        }
        return out;
    }

    private Map<String, Object> defaultConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("enabledLocales", List.of("en", "vi"));

        Map<String, Object> clock = new LinkedHashMap<>();
        clock.put("enabled", true);
        clock.put("timeZone", "Asia/Ho_Chi_Minh");
        clock.put("label", "VN");
        clock.put("format", "12h");
        cfg.put("clock", clock);

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("syncDevicesFromH9", true);
        stats.put("syncJobsFromH9", true);
        stats.put("activeDevices", 30712);
        stats.put("activeJobs", 5287);
        stats.put("nodes", 175);
        stats.put("countries", "10+");
        stats.put("uptime", 99.7);
        stats.put("asOf", "2026-12");
        cfg.put("stats", stats);

        cfg.put("skuOverrides", new LinkedHashMap<>());

        Map<String, Object> histI18n = new LinkedHashMap<>();
        histI18n.put("en", Map.of(
                "eyebrow", "OUR JOURNEY",
                "title", "From 2024 incubation to U.S. FinCEN MSB registered entity.",
                "body", "Founded in 2024, UVEL began as an incubated distributed AI compute platform. Over two years of continuous product development and operational maturity, the team incorporated UVEL AI LTD in New York on October 8, 2026 and completed U.S. Treasury FinCEN MSB registration to meet global enterprise governance and Apple/Google developer compliance standards.",
                "milestones", List.of(
                        Map.of("date", "2024.06.08", "title", "Service Launch", "desc", "Incubated by the founding team and officially launched initial platform services."),
                        Map.of("date", "2024.09", "title", "Steady Operations", "desc", "Entered normalized operations, refining product architecture and building a global user base."),
                        Map.of("date", "2026.10.08", "title", "Corporate Entity & MSB", "desc", "Incorporated UVEL AI LTD in New York and completed U.S. FinCEN MSB registration."))));
        histI18n.put("vi", Map.of(
                "eyebrow", "HÀNH TRÌNH PHÁT TRIỂN",
                "title", "Từ ươm tạo năm 2024 đến pháp nhân đăng ký FinCEN MSB Hoa Kỳ.",
                "body", "Thành lập năm 2024, UVEL phát triển nền tảng điện toán AI phân tán từ giai đoạn ươm tạo đến vận hành ổn định. Ngày 08/10/2026, đội ngũ hoàn tất đăng ký công ty UVEL AI LTD tại New York và đạt chứng nhận MSB của Bộ Tài chính Hoa Kỳ (FinCEN).",
                "milestones", List.of(
                        Map.of("date", "2024.06.08", "title", "Khởi chạy dịch vụ", "desc", "Đội ngũ sáng lập ươm tạo và chính thức triển khai dịch vụ nền tảng."),
                        Map.of("date", "2024.09", "title", "Vận hành ổn định", "desc", "Bước vào vận hành thường xuyên, mở rộng hạ tầng và cộng đồng người dùng."),
                        Map.of("date", "2026.10.08", "title", "Pháp nhân & MSB", "desc", "Đăng ký pháp nhân UVEL AI LTD và hoàn tất chứng nhận FinCEN MSB Hoa Kỳ."))));
        histI18n.put("zh", Map.of(
                "eyebrow", "品牌发展历程",
                "title", "始于 2024 年孵化，2026 年完成主体注册并获美国 MSB 认证。",
                "body", "UVEL 成立于 2024 年，是一家专注于分布式 AI 算力与移动应用生态的创新型平台。平台最早由创始团队以项目形式孵化，自 2024 年 6 月 8 日起正式开展服务，并于同年 9 月步入常态化运营。于 2026 年 10 月 8 日正式完成公司落地注册，并通过美国财政部 MSB 认证。",
                "milestones", List.of(
                        Map.of("date", "2024.06.08", "title", "项目孵化启动", "desc", "由创始团队以项目形式孵化，正式对外开展核心平台服务。"),
                        Map.of("date", "2024.09", "title", "步入常态化运营", "desc", "持续完善服务体系与运营流程，积累扎实用户基础与实战经验。"),
                        Map.of("date", "2026.10.08", "title", "公司注册与 MSB 认证", "desc", "正式完成 UVEL AI LTD 落地注册，并通过美国财政部 FinCEN MSB 认证。"))));
        Map<String, Object> brandHistory = new LinkedHashMap<>();
        brandHistory.put("enabled", true);
        brandHistory.put("placement", "above-trust");
        brandHistory.put("i18n", histI18n);
        cfg.put("brandHistory", brandHistory);

        Map<String, Object> announcement = new LinkedHashMap<>();
        announcement.put("enabled", false);
        announcement.put("href", "");
        announcement.put("i18n", new LinkedHashMap<>());
        cfg.put("announcement", announcement);

        Map<String, Object> faqs = new LinkedHashMap<>();
        faqs.put("i18n", new LinkedHashMap<>(defaultFaqsByLocale));
        cfg.put("faqs", faqs);

        Map<String, Object> seo = new LinkedHashMap<>();
        seo.put("contactEmail", "service@uvel.ai");
        cfg.put("seo", seo);

        return cfg;
    }

    private Map<String, List<Map<String, String>>> loadDefaultFaqs() {
        try (InputStream in = OpsWebsiteConsoleService.class.getResourceAsStream("/published-defaults/website-faqs.json")) {
            if (in == null) {
                return Map.of();
            }
            return objectMapper.readValue(in, new TypeReference<>() { });
        } catch (Exception ex) {
            log.warn("Failed to load default website FAQs: {}", ex.getMessage());
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object val) {
        if (val instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asListOfMaps(Object val) {
        if (val instanceof List<?> list) {
            List<Map<String, Object>> res = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?>) {
                    res.add(asMap(item));
                }
            }
            return res;
        }
        return List.of();
    }

    private int asInt(Object val, int fallback) {
        if (val instanceof Number num) {
            return num.intValue();
        }
        if (val != null) {
            try {
                return Integer.parseInt(String.valueOf(val).trim());
            } catch (NumberFormatException ignored) { }
        }
        return fallback;
    }
}
