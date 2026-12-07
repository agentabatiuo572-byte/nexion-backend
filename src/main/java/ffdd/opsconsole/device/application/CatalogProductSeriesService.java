package ffdd.opsconsole.device.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.capacity.ProductSeries;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CatalogProductSeriesService {
    public static final String OPERATION = "e1_product_series_upsert";
    public static final String REVIEW_FIELD = "productSeriesReview";
    public static final String TARGET_TYPE = "catalog_product_series";
    private static final String KEY = "E.device.catalogProductSeries";
    private static final List<Series> DEFAULTS = List.of(
            new Series("S1", "S1", "S1", true, true, 10),
            new Series("PRO", "Pro", "PRO", true, true, 20),
            new Series("PRO_V2", "Pro v2", "PRO_V2", true, true, 30),
            new Series("RACK_P1", "Rack P1", "RACK_P1", true, true, 40),
            new Series("RACK_P2", "Rack P2", "RACK_P2", true, true, 50),
            new Series("CLOUD_SHARE", "Cloud Share", "CLOUD_SHARE", true, false, 60));

    private final PlatformConfigFacade config;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final AuditLogService audit;

    public record Series(String code, String name, String ruleFamily, boolean enabled, boolean showInLadder, int sortOrder) {}
    public record State(long revision, List<Series> series) {}
    public record Review(Series before, Series after, State state) {}
    public record AdminView(long revision, List<Series> series, Map<String,String> assignments) {}
    public record Selection(String code, String ruleFamily, boolean changed) {}

    public State read() {
        return parse(config.activeValue(KEY).orElse(null));
    }

    public AdminView adminView() {
        State state = read();
        return new AdminView(state.revision(), state.series(), assignments());
    }

    public Map<String, String> assignments() {
        return db.query("SELECT product_no, catalog_series_code FROM nx_product WHERE is_deleted=0 AND catalog_series_code IS NOT NULL",
                rs -> {
                    Map<String,String> rows = new LinkedHashMap<>();
                    while (rs.next()) rows.put(rs.getString(1), rs.getString(2));
                    return rows;
                });
    }

    public Map<String, String> ownedAssignments(Long userId) {
        return db.query("""
                SELECT DISTINCT p.product_no,p.catalog_series_code
                  FROM nx_user_device d
                  JOIN nx_product p ON p.id=d.product_id AND p.is_deleted=0
                 WHERE d.user_id=? AND d.is_deleted=0 AND d.ownership_status='OWNED'
                   AND d.source_environment='PRODUCTION' AND d.run_id=''
                   AND p.catalog_series_code IS NOT NULL
                """, rs -> {
                    Map<String,String> rows = new LinkedHashMap<>();
                    while (rs.next()) rows.put(rs.getString(1), rs.getString(2));
                    return rows;
                }, userId);
    }

    public Map<String, String> robotOwnedAssignments(long userId) {
        return db.query("""
                SELECT DISTINCT p.product_no,p.catalog_series_code
                  FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                  JOIN nx_product p ON p.product_no=COALESCE(d.purchase_sku,o.sku_id) AND p.is_deleted=0
                 WHERE d.user_id=? AND d.slot_state<>'STOPPED' AND p.catalog_series_code IS NOT NULL
                """, rs -> {
                    Map<String, String> rows = new LinkedHashMap<>();
                    while (rs.next()) rows.put(rs.getString(1), rs.getString(2));
                    return rows;
                }, userId);
    }

    public String selectedCode(String skuId, String ruleFamily) {
        if (skuId == null) return ruleFamily;
        String assignment = db.query("SELECT catalog_series_code FROM nx_product WHERE product_no=? AND is_deleted=0",
                rs -> rs.next() ? rs.getString(1) : null, skuId);
        return assignment == null ? ruleFamily : assignment;
    }

    public Selection selection(String requested, String skuId, String currentFamily, boolean locked, boolean share, boolean forUpdate) {
        String current = selectedCode(skuId, currentFamily);
        String code = requested == null ? current : requested;
        if (code == null || code.isBlank()) throw new BizException(422, "SKU_SERIES_REQUIRED");
        boolean changed = !Objects.equals(current, code);
        if (locked && changed) throw new BizException(409, "SKU_SERIES_LOCKED");
        State state = forUpdate ? parse(config.activeValueForUpdate(KEY).orElse(null)) : read();
        Series selected = state.series().stream().filter(row -> row.code().equals(code))
                .findFirst().orElseThrow(() -> new BizException(422, "SKU_SERIES_INVALID"));
        if ((changed || skuId == null) && !selected.enabled()) throw new BizException(422, "SKU_SERIES_DISABLED");
        if (share != "CLOUD_SHARE".equals(selected.ruleFamily())) throw new BizException(422, "SKU_SERIES_TYPE_MISMATCH");
        return new Selection(code, selected.ruleFamily(), changed);
    }

    public void bind(String skuId, Selection selection) {
        db.update("UPDATE nx_product SET catalog_series_code=? WHERE product_no=? AND is_deleted=0",
                selection.code().equals(selection.ruleFamily()) ? null : selection.code(), skuId);
    }

    public String label(String code) {
        if (code == null) return null;
        return read().series().stream().filter(row -> row.code().equals(code)).map(Series::name).findFirst().orElse(code);
    }

    public Review review(Map<String,Object> params) {
        return candidate(params, read());
    }

    @Transactional(rollbackFor = Exception.class)
    public void apply(Map<String,Object> params, String operator, String reason) {
        if (!A2ReplayContext.isReplaying()) throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
        String raw = config.activeValueForUpdate(KEY).orElse(null);
        Review review = candidate(params, parse(raw));
        final String value;
        try {
            value = json.writeValueAsString(review.state());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialize catalog product series", failure);
        }
        if (raw != null) config.upsertAdminValue(KEY, value, "JSON", "E1", "商品系列清单");
        else if (!config.upsertAdminValueIfUnconfigured(KEY, value, "JSON", "E1", "商品系列清单"))
            throw new BizException(409, "PRODUCT_SERIES_REVISION_CONFLICT");
        audit.recordRequired(AuditLogWriteRequest.builder().action("E1_PRODUCT_SERIES_CHANGED")
                .resourceType("CATALOG_PRODUCT_SERIES").resourceId(review.after().code())
                .actorType("ADMIN").actorUsername(operator).method("POST").path("/api/admin/platform/audit/operations")
                .result("SUCCESS").riskLevel("LOW").detail(Map.of("change", review, "reason", reason)).build());
    }

    private Review candidate(Map<String,Object> params, State before) {
        JsonNode input = json.valueToTree(params);
        JsonNode expected = input.path("expectedRevision");
        if (!input.isObject() || input.size() != 2 || !expected.isIntegralNumber() || !expected.canConvertToLong()
                || expected.longValue() < 0) throw new BizException(422, "PRODUCT_SERIES_INVALID");
        if (expected.longValue() != before.revision()) throw new BizException(409, "PRODUCT_SERIES_REVISION_CONFLICT");
        Series after = decodeRow(input.path("series"));
        AppDisplayText.requireNoHan("name", after.name());
        Series original = before.series().stream().filter(r -> r.code().equals(after.code())).findFirst().orElse(null);
        if (original != null && !original.ruleFamily().equals(after.ruleFamily()))
            throw new BizException(409, "PRODUCT_SERIES_FAMILY_LOCKED");
        List<Series> rows = new ArrayList<>(before.series());
        rows.removeIf(r -> r.code().equals(after.code()));
        if (rows.size() >= 100 || rows.stream().anyMatch(r -> r.name().toLowerCase(Locale.ROOT)
                .equals(after.name().toLowerCase(Locale.ROOT)))) throw new BizException(422, "PRODUCT_SERIES_DUPLICATE_NAME");
        rows.add(after);
        rows.sort(Comparator.comparingInt(Series::sortOrder).thenComparing(Series::code));
        return new Review(original, after, new State(Math.addExact(before.revision(), 1), rows));
    }

    private State parse(String raw) {
        if (raw == null) return new State(0, DEFAULTS);
        try {
            JsonNode state = json.readTree(raw);
            JsonNode revision = state.path("revision");
            JsonNode rows = state.path("series");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                    || revision.longValue() == Long.MAX_VALUE || !rows.isArray() || rows.size() > 100)
                throw new BizException(409, "PRODUCT_SERIES_UNAVAILABLE");
            Map<String, Series> series = new LinkedHashMap<>();
            for (JsonNode row : rows) {
                Series item = decodeRow(row);
                if (series.putIfAbsent(item.code(), item) != null) throw new BizException(409, "PRODUCT_SERIES_UNAVAILABLE");
            }
            for (Series seed : DEFAULTS) {
                if (!series.containsKey(seed.code()) || !seed.ruleFamily().equals(series.get(seed.code()).ruleFamily()))
                    throw new BizException(409, "PRODUCT_SERIES_UNAVAILABLE");
            }
            return new State(revision.longValue(), List.copyOf(series.values()));
        } catch (JsonProcessingException | BizException invalid) {
            throw new BizException(409, "PRODUCT_SERIES_UNAVAILABLE");
        }
    }

    private Series decodeRow(JsonNode row) {
        String code = row.path("code").asText("");
        String name = row.path("name").asText("").strip();
        String family = row.path("ruleFamily").asText("");
        JsonNode rank = row.path("sortOrder");
        if (!row.isObject() || row.size() != 6 || !code.matches("[A-Z][A-Z0-9_]{0,31}")
                || !row.path("name").isTextual() || name.isEmpty() || name.codePointCount(0, name.length()) > 64
                || name.codePoints().anyMatch(Character::isISOControl) || !ProductSeries.valid(family)
                || !row.path("enabled").isBoolean() || !row.path("showInLadder").isBoolean()
                || !rank.isIntegralNumber() || !rank.canConvertToInt() || rank.intValue() < 0 || rank.intValue() > 9999)
            throw new BizException(422, "PRODUCT_SERIES_INVALID");
        return new Series(code, name, family, row.path("enabled").booleanValue(),
                row.path("showInLadder").booleanValue(), rank.intValue());
    }
}
