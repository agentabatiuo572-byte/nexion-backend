package ffdd.opsconsole.bi.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.bi.domain.BiReportRepository;
import ffdd.opsconsole.bi.domain.BiReportView;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class OpsBiExportQueryService {
    private final ffdd.opsconsole.shared.admin.AdminIdentities adminIdentities;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BiReportRepository reportRepository;
    private final AuditLogService auditLogService;
    private final AdminPermissionCache permissionCache;

    public ApiResult<BiReportView> exportTask(String exportId) {
        if (!StringUtils.hasText(exportId)) return ApiResult.fail(400, "REPORT_ID_REQUIRED");
        BiReportView report = reportRepository.findReport(exportId.trim()).orElse(null);
        if (report == null) return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        // L4-BE-11: 申请人没有 bi_l5_read 时,仍可读取自己创建的报表状态。
        Long adminId = parseAdminIdFromContext();
        boolean canReadAll = adminId != null && permissionCache.getPermissionCodes(adminId).contains("bi_l5_read");
        if (!canReadAll) {
            Long makerId = auditLogService.findBiReportMakers(List.of(exportId.trim())).get(exportId.trim());
            if (adminId == null || makerId == null || !makerId.equals(adminId)) {
                return ApiResult.fail(403, "PERMISSION_DENIED");
            }
        }
        return ApiResult.ok(report);
    }

    public ApiResult<List<Map<String, Object>>> exportAudits(
            String operator,
            LocalDateTime startTime,
            LocalDateTime endTime,
            Integer limit) {
        int boundedLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 100));
        Map<Long, AuditLogRecord> records = new LinkedHashMap<>();
        for (String action : List.of("ADMIN.REPORT_EXPORTED", "ADMIN.USER_LIST_EXPORTED", "L_BI_REPORT_CREATE")) {
            AuditLogQueryRequest query = new AuditLogQueryRequest();
            query.setAction(action);
            query.setOperator(operator);
            query.setStartTime(startTime);
            query.setEndTime(endTime);
            query.setLimit(boundedLimit);
            // Use the original audit query boundary; L5 access remains guarded by bi_l5_read in the controller.
            for (AuditLogRecord record : auditLogService.list(query)) {
                if (action.equals(record.getAction()) && record.getId() != null) records.put(record.getId(), record);
            }
        }
        // Same canonical append order as each A2 query, so each bounded head is sufficient.
        var directory = adminIdentities.load();
        return ApiResult.ok(records.values().stream()
                .sorted(Comparator.comparing(AuditLogRecord::getId).reversed())
                .limit(boundedLimit).map(audit -> {
                    var row = auditRow(audit);
                    if ("ADMIN".equals(audit.getActorType())) {
                        row.put("whoIdentity", directory.resolveActor(
                                audit.getActorId(), audit.getActorUsername(), audit.getCreatedAt()));
                    }
                    return row;
                }).toList());
    }

    private Map<String, Object> auditRow(AuditLogRecord audit) {
        JsonNode detail = detail(audit.getDetailJson());
        if ("ADMIN.USER_LIST_EXPORTED".equals(audit.getAction())) {
            String hash = text(detail, "filterHash");
            String scope = hash.matches("[a-fA-F0-9]{64}") ? "检索条件摘要 " + hash.substring(0, 12) : "检索条件摘要不可用";
            return linked("ts", audit.getCreatedAt() == null ? "—" : audit.getCreatedAt().toString(),
                    "who", StringUtils.hasText(audit.getActorUsername()) ? audit.getActorUsername() : "system",
                    "what", "用户列表 / " + scope, "rows", number(detail, "rowCount", 0),
                    // Masking is not anonymization: the CSV still contains user identifiers and financial data.
                    "pii", true, "mask", bool(detail, "masked", false) ? "masked" : "—",
                    "maskingPolicy", bool(detail, "masked", false) ? "MASKED" : "NONE",
                    "chain", "服务端权限 → 理由确认 → 强制审计", "dl", "已记录");
        }
        String exportType = text(detail, "exportType");
        if (!StringUtils.hasText(exportType)) exportType = text(detail, "reportType");
        BiReportView report = reportRepository.findReport(audit.getResourceId()).orElse(null);
        if (!StringUtils.hasText(exportType) && report != null) exportType = report.type();
        String scope = text(detail, "scope");
        if (!StringUtils.hasText(scope) && report != null) scope = report.scope();
        String jurisdiction = text(detail, "jurisdictionCode");
        String disclosureVersion = text(detail, "disclosureVersion");
        String context = StringUtils.hasText(jurisdiction)
                ? " · " + jurisdiction + "/" + disclosureVersion
                : "";
        String maskingPolicy = text(detail, "maskingPolicy");
        if (!StringUtils.hasText(maskingPolicy) && report != null) maskingPolicy = report.maskingPolicy();
        maskingPolicy = maskingPolicy == null ? "" : maskingPolicy.trim().toUpperCase(Locale.ROOT);
        maskingPolicy = switch (maskingPolicy) {
            case "MASKED", "PARTIAL", "NONE", "DECRYPTED" -> maskingPolicy;
            default -> report != null && report.legacySnapshotRetired() ? "DECRYPTED" : "NONE";
        };
        boolean containsPii = bool(detail, "containsPii", report != null && Boolean.TRUE.equals(report.containsPii()));
        long rowCount = number(detail, "rowCount", report == null || report.rowCount() == null ? 0L : report.rowCount());
        return linked(
                "ts", audit.getCreatedAt() == null ? "—" : audit.getCreatedAt().toString(),
                "who", StringUtils.hasText(audit.getActorUsername()) ? audit.getActorUsername() : "system",
                "what", label(exportType) + " / " + (StringUtils.hasText(scope) ? scope : "按需范围") + context,
                "rows", rowCount,
                "pii", containsPii,
                "mask", "MASKED".equalsIgnoreCase(maskingPolicy) ? "masked"
                        : "PARTIAL".equalsIgnoreCase(maskingPolicy) ? "partial" : "—",
                "maskingPolicy", maskingPolicy,
                "chain", StringUtils.hasText(jurisdiction)
                        ? "服务端权限 → 理由确认 → I5 当前披露校验 → 强制审计"
                        : "服务端权限 → 理由确认 → 强制审计",
                "dl", "已记录");
    }

    private JsonNode detail(String raw) {
        if (!StringUtils.hasText(raw)) return JSON.createObjectNode();
        try {
            return JSON.readTree(raw);
        } catch (Exception ignored) {
            return JSON.createObjectNode();
        }
    }

    private String text(JsonNode node, String key) {
        JsonNode value = node.path(key);
        return value.isMissingNode() || value.isNull() ? "" : value.asText("");
    }

    private boolean bool(JsonNode node, String key, boolean fallback) {
        JsonNode value = node.path(key);
        return value.isMissingNode() || value.isNull() ? fallback : value.asBoolean(fallback);
    }

    private long number(JsonNode node, String key, long fallback) {
        JsonNode value = node.path(key);
        return value.isMissingNode() || value.isNull() ? fallback : value.asLong(fallback);
    }

    private String label(String reportType) {
        return switch (reportType == null ? "" : reportType.trim().toUpperCase(Locale.ROOT)) {
            case "KPI_SERIES" -> "KPI 聚合";
            case "FUNNEL_COHORT" -> "漏斗聚合";
            case "FINANCE_AGG" -> "财务聚合";
            case "OPERATIONS_AGG" -> "运营聚合";
            case "CLIENT_DOWNLOADS" -> "客户端与下载汇总";
            case "BILL_CSV" -> "八类账单明细";
            case "REGULATORY" -> "当前披露快照";
            default -> "导出任务";
        };
    }

    private Map<String, Object> linked(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) result.put(String.valueOf(pairs[index]), pairs[index + 1]);
        return result;
    }

    private Long parseAdminIdFromContext() {
        var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getPrincipal() == null) return null;
        try {
            return Long.valueOf(String.valueOf(authentication.getPrincipal()));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
