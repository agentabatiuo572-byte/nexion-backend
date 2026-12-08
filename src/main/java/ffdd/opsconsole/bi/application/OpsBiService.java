package ffdd.opsconsole.bi.application;

import static ffdd.opsconsole.bi.domain.BiReportView.LEGACY_SNAPSHOT_RETIRED;

import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminCommandOrigin;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import ffdd.opsconsole.shared.security.ExportMaskingAuthorization;
import ffdd.opsconsole.bi.domain.BiReportCreateCommand;
import ffdd.opsconsole.bi.domain.BiReportPage;
import ffdd.opsconsole.bi.domain.BiReportDownloadFile;
import ffdd.opsconsole.bi.domain.BiReportRepository;
import ffdd.opsconsole.bi.domain.BiReportSnapshot;
import ffdd.opsconsole.bi.domain.BiReportStreamDownload;
import ffdd.opsconsole.bi.domain.BiReportView;
import ffdd.opsconsole.bi.domain.L1ExportSelection;
import ffdd.opsconsole.bi.domain.L1KpiAnalytics;
import ffdd.opsconsole.bi.domain.L1RegistrationCohortQuery;
import ffdd.opsconsole.bi.dto.BiDashboardValueRequest;
import ffdd.opsconsole.bi.dto.BiRegulatoryTemplateRequest;
import ffdd.opsconsole.bi.dto.BiReportActionRequest;
import ffdd.opsconsole.bi.dto.BiReportCreateRequest;
import ffdd.opsconsole.bi.dto.BiReportQueryRequest;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import ffdd.opsconsole.treasury.facade.TreasuryFinanceAnalyticsFacade;
import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class OpsBiService {
    private static final Set<String> ACTIONS = Set.of("GENERATE", "RERUN", "DOWNLOAD");
    private static final Set<String> AGGREGATE_EXPORT_TYPES = Set.of(
            "KPI_SERIES", "FUNNEL_COHORT", "FINANCE_AGG", "OPERATIONS_AGG", "CLIENT_DOWNLOADS");
    private static final Set<String> DOWNLOADABLE_REPORT_TYPES = Set.of(
            "KPI_SERIES", "FUNNEL_COHORT", "FINANCE_AGG", "OPERATIONS_AGG", "NETWORK_TREE", "REGULATORY",
            "CLIENT_DOWNLOADS");
    private static final Set<String> L2_STAGES = Set.of(
            "auth.register_completed", "checkout.completed",
            "wallet.reinvest", "withdraw.submitted");
    private static final Set<String> L2_WINDOWS = Set.of("Day1", "Day7", "Day14", "Day30", "Day60");
    private static final Set<String> L2_DIMENSIONS = Set.of("phase", "locale", "ref");
    private static final Set<String> L2_METRICS = Set.of("cvr", "retention", "trial");
    private static final int NETWORK_TREE_ROW_CAP = 100_000;
    private static final int FINANCE_DETAIL_ROW_CAP = 100_000;
    private static final Set<String> FINANCE_DETAIL_FIELDS = Set.of(
            "交易时间", "用户编码（脱敏）", "业务编号", "账单类型",
            "资产", "方向", "金额", "余额", "状态");

    private final BiReportRepository reportRepository;
    private final GrowthRhythmFacade growthRhythmFacade;
    private final TreasuryLedgerRepository ledgerRepository;
    private final TreasuryFinanceAnalyticsFacade financeAnalyticsFacade;
    private final AuditLogService auditLogService;
    private final AdminPermissionCache permissionCache;
    private final AuditObjectLockMapper lockMapper;
    private final AdminIdempotencyService idempotencyService;
    private final A2RuntimePolicy a2RuntimePolicy;
    private final ClientDownloadsService clientDownloads;
    @Autowired
    private ExportMaskingAuthorization exportMaskingAuthorization;

    public ApiResult<Map<String, Object>> overview() {
        Long adminId = parseAdminIdFromContext();
        Set<String> permissions = adminId == null ? Set.of() : permissionCache.getPermissionCodes(adminId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "L");
        response.put("currentPhase", currentPhase());
        response.put("phases", phases());
        if (permissions.contains("bi_l1_read")) response.put("l1", reportRepository.dashboard("L1"));
        if (permissions.contains("bi_l2_read")) response.put("l2", reportRepository.dashboard("L2"));
        if (permissions.contains("bi_l3_read")) response.put("l3", reportRepository.dashboard("L3"));
        if (permissions.contains("bi_l4_read")) response.put("l4", reportRepository.dashboard("L4"));
        if (permissions.contains("bi_l5_read")) {
            response.putAll(reportRepository.overview());
            response.put("maskingRules", maskingRules());
            response.put("securityParams", List.of(
                    "sensitive exports require confirm-with-reason and A2 audit",
                    "download token TTL is 24 hours",
                    "decrypted PII export is blocked in active admin API"));
            response.put("l5", exportOverview().getData());
        }
        if (permissions.contains("bi_l6_read")) response.put("l6", behaviorHeatmapOverview("7d").getData());
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> kpiOverview() {
        return ApiResult.ok(l1ReadResponse(reportRepository.dashboard("L1")));
    }

    public ApiResult<Map<String, Object>> kpiOverview(
            String window, String cohort, String phase, String locale, String ref) {
        return ApiResult.ok(l1ReadResponse(reportRepository.kpiDashboard(window, cohort, phase, locale, ref)));
    }

    private Map<String, Object> l1ReadResponse(Map<String, Object> dashboard) {
        Map<String, Object> response = new LinkedHashMap<>(dashboard);
        response.put("currentPhase", currentPhase());
        return response;
    }

    public ApiResult<Map<String, Object>> kpiDrilldown(
            int kpiId, String window, String cohort, String phase, String locale, String ref) {
        if (kpiId == 6) return retiredKpi();
        if (!L1KpiAnalytics.KPI_IDS.contains(kpiId)) {
            return ApiResult.fail(400, "L1_KPI_ID_INVALID");
        }
        return ApiResult.ok(reportRepository.kpiDrilldown(kpiId, window, cohort, phase, locale, ref));
    }

    public ApiResult<Map<String, Object>> kpiTrend(
            int kpiId, String window, String cohort, String phase, String locale, String ref) {
        if (kpiId == 6) return retiredKpi();
        if (!L1KpiAnalytics.KPI_IDS.contains(kpiId)) {
            return ApiResult.fail(400, "L1_KPI_ID_INVALID");
        }
        return ApiResult.ok(reportRepository.kpiTrend(kpiId, window, cohort, phase, locale, ref));
    }

    public ApiResult<Map<String, Object>> registrationKpis(Integer kpiId, String bucketKey,
            String window, String from, String to, String cohort, String phase, String locale, String ref,
            String granularity, String asOf) {
        if (Integer.valueOf(6).equals(kpiId)) return retiredKpi();
        if (kpiId != null && !L1KpiAnalytics.KPI_IDS.contains(kpiId)) {
            return ApiResult.fail(400, "L1_KPI_ID_INVALID");
        }
        L1RegistrationCohortQuery query;
        try {
            query = L1RegistrationCohortQuery.parse(window, from, to, cohort, phase, locale, ref,
                    granularity, asOf, Instant.now());
            query.requireBucket(bucketKey);
        } catch (IllegalArgumentException invalid) {
            return ApiResult.fail(422, invalid.getMessage());
        }

        Map<String, Object> response = l1ReadResponse(reportRepository.registrationKpis(query));
        response.put("query", query.auditFields());
        if (kpiId != null) {
            List<?> kpis = (List<?>) response.remove("kpis");
            Map<String, Object> selected = kpis.stream()
                    .map(this::mutableObjectMap)
                    .filter(item -> String.valueOf(kpiId).equals(item.get("kpiId")))
                    .findFirst().orElseThrow();
            List<?> points = (List<?>) selected.get("points");
            response.put("kpiId", kpiId);
            response.put("selected", selected);
            response.put("points", points);
            if (bucketKey != null) {
                Object point = points.stream()
                        .filter(item -> item instanceof Map<?, ?> row && bucketKey.equals(row.get("bucketKey")))
                        .findFirst().orElseThrow();
                response.put("bucketKey", bucketKey);
                response.put("selectedPoint", point);
            }
        }
        return ApiResult.ok(response);
    }

    private ApiResult<Map<String, Object>> retiredKpi() {
        return ApiResult.fail(410, "L1_KPI_RETIRED", Map.of("reason", "站内通知点击率已下线"));
    }

    public ApiResult<Map<String, Object>> funnelOverview() {
        return ApiResult.ok(reportRepository.dashboard("L2"));
    }

    public ApiResult<Map<String, Object>> funnelDrilldown(
            String stage, String cohort, String phase, String locale, String ref) {
        String normalizedStage = trimOrDefault(stage, "");
        String normalizedCohort = trimOrDefault(cohort, "");
        String normalizedPhase = trimOrDefault(phase, "");
        String normalizedLocale = trimOrDefault(locale, "");
        String normalizedRef = trimOrDefault(ref, "");
        String invalid = validateL2Filters(normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        if (invalid != null) return ApiResult.fail(400, invalid);
        if (!normalizedStage.isEmpty() && !L2_STAGES.contains(normalizedStage)) {
            return ApiResult.fail(400, "L2_STAGE_INVALID");
        }
        Map<String, Object> dashboard = reportRepository.l2Dashboard(
                normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        Map<String, Object> response = l2ReadResponse(dashboard, stage, cohort, phase, locale, ref);
        response.put("funnel", dashboard.getOrDefault("funnel", List.of()));
        response.put("funnelExt", dashboard.getOrDefault("funnelExt", List.of()));
        response.put("trialSteps", dashboard.getOrDefault("trialSteps", List.of()));
        response.put("stageEvents", dashboard.getOrDefault("stageEvents", List.of()));
        response.put("cohorts", dashboard.getOrDefault("cohorts", List.of()));
        response.put("monthlyCohorts", dashboard.getOrDefault("monthlyCohorts", List.of()));
        response.put("curves", dashboard.getOrDefault("curves", Map.of()));
        response.put("monthlyCurves", dashboard.getOrDefault("monthlyCurves", Map.of()));
        response.put("crossAnalysis", dashboard.getOrDefault("crossAnalysis", Map.of()));
        response.put("day7Kpi", dashboard.getOrDefault("day7Kpi", Map.of()));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> retentionCohortMatrix(
            String cohortRange, String window, String phase, String locale, String ref) {
        String normalizedCohort = trimOrDefault(cohortRange, "");
        String normalizedPhase = trimOrDefault(phase, "");
        String normalizedLocale = trimOrDefault(locale, "");
        String normalizedRef = trimOrDefault(ref, "");
        String invalid = validateL2Filters(normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        if (invalid != null) return ApiResult.fail(400, invalid);
        String normalizedWindow = trimOrDefault(window, "Day1,Day7,Day30");
        List<String> windows = Arrays.stream(normalizedWindow.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        if (windows.isEmpty() || windows.stream().anyMatch(value -> !L2_WINDOWS.contains(value))) {
            return ApiResult.fail(400, "L2_RETENTION_WINDOW_INVALID");
        }
        Map<String, Object> dashboard = reportRepository.l2Dashboard(
                normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        Map<String, Object> response = l2ReadResponse(dashboard, null, cohortRange, phase, locale, ref);
        response.put("window", String.join(",", windows));
        response.put("cohorts", dashboard.getOrDefault("cohorts", List.of()));
        response.put("retentionEvent", "app.dau");
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> retentionCurve(
            String cohort, String phase, String locale, String ref) {
        String normalizedCohort = trimOrDefault(cohort, "");
        String normalizedPhase = trimOrDefault(phase, "");
        String normalizedLocale = trimOrDefault(locale, "");
        String normalizedRef = trimOrDefault(ref, "");
        String invalid = validateL2Filters(normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        if (normalizedCohort.isEmpty() || invalid != null) {
            return ApiResult.fail(400, invalid == null ? "L2_COHORT_INVALID" : invalid);
        }
        Map<String, Object> dashboard = reportRepository.l2Dashboard(
                normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        Map<String, Object> response = l2ReadResponse(dashboard, null, cohort, phase, locale, ref);
        Map<String, Object> curves = mutableObjectMap(dashboard.get("curves"));
        String rowsKey = "cohorts";
        if (normalizedCohort.matches("\\d{4}-\\d{2}")) {
            curves = mutableObjectMap(dashboard.get("monthlyCurves"));
            rowsKey = "monthlyCohorts";
        }
        response.put("curve", curves.getOrDefault(normalizedCohort, List.of()));
        if (dashboard.get(rowsKey) instanceof List<?> rows) {
            rows.stream().map(this::mutableObjectMap).filter(row -> normalizedCohort.equals(row.get("w")))
                    .findFirst().ifPresent(row -> {
                        response.put("retentionUnavailableReasons", row.get("retentionUnavailableReasons"));
                        if (Boolean.TRUE.equals(row.get("suppressed"))) response.put("suppressed", true);
                    });
        }
        response.put("retentionEvent", "app.dau");
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> funnelCross(
            String dim1, String dim2, String metric,
            String cohort, String phase, String locale, String ref) {
        String normalizedDim1 = trimOrDefault(dim1, "ref").toLowerCase(Locale.ROOT);
        String normalizedDim2 = trimOrDefault(dim2, "locale").toLowerCase(Locale.ROOT);
        String normalizedMetric = trimOrDefault(metric, "cvr").toLowerCase(Locale.ROOT);
        if (!L2_DIMENSIONS.contains(normalizedDim1) || !L2_DIMENSIONS.contains(normalizedDim2)
                || normalizedDim1.equals(normalizedDim2)) {
            return ApiResult.fail(400, "L2_CROSS_DIMENSION_INVALID");
        }
        if (!L2_METRICS.contains(normalizedMetric)) {
            return ApiResult.fail(400, "L2_CROSS_METRIC_INVALID");
        }
        String normalizedCohort = trimOrDefault(cohort, "");
        String normalizedPhase = trimOrDefault(phase, "");
        String normalizedLocale = trimOrDefault(locale, "");
        String normalizedRef = trimOrDefault(ref, "");
        String invalid = validateL2Filters(normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        if (invalid != null) return ApiResult.fail(400, invalid);
        Map<String, Object> dashboard = reportRepository.l2Dashboard(
                normalizedCohort, normalizedPhase, normalizedLocale, normalizedRef);
        Map<String, Object> response = l2ReadResponse(dashboard, null, cohort, phase, locale, ref);
        response.put("dimensions", List.of(normalizedDim1, normalizedDim2));
        response.put("metric", normalizedMetric);
        response.put("crossAnalysis", dashboard.getOrDefault("crossAnalysis", Map.of()));
        return ApiResult.ok(response);
    }

    private String validateL2Filters(String cohort, String phase, String locale, String ref) {
        if (StringUtils.hasText(cohort) && !validL2Cohort(cohort)) return "L2_COHORT_INVALID";
        if (StringUtils.hasText(phase) && !phase.matches("(?i)^P[1-6]$")) return "L2_PHASE_INVALID";
        if (StringUtils.hasText(locale) && !locale.matches("(?i)^[a-z]{2,8}(?:-[a-z0-9]{2,8})?$")) {
            return "L2_LOCALE_INVALID";
        }
        if (StringUtils.hasText(ref) && (ref.length() > 96 || !ref.matches("^[\\p{L}\\p{N}._:-]+$"))) {
            return "L2_REF_INVALID";
        }
        return null;
    }

    private boolean validL2Cohort(String cohort) {
        return cohort.matches("^\\d{4}-W(?:0[1-9]|[1-4]\\d|5[0-3])$")
                || cohort.matches("^\\d{4}-(?:0[1-9]|1[0-2])$");
    }

    private Map<String, Object> l2ReadResponse(
            Map<String, Object> dashboard,
            String stage,
            String cohort,
            String phase,
            String locale,
            String ref) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("module", "L2");
        response.put("retentionCollectionFrom", dashboard.get("retentionCollectionFrom"));
        response.put("available", dashboard.containsKey("funnel"));
        response.put("filters", linked(
                "stage", trimOrDefault(stage, ""),
                "cohort", trimOrDefault(cohort, ""),
                "phase", trimOrDefault(phase, ""),
                "locale", trimOrDefault(locale, ""),
                "ref", trimOrDefault(ref, "")));
        response.put("quality", dashboard.getOrDefault("quality", Map.of(
                "sameUserJoin", false,
                "incompleteRatesAreNull", true)));
        response.put("sources", dashboard.getOrDefault("sources", List.of()));
        if (dashboard.containsKey("reason")) response.put("reason", dashboard.get("reason"));
        if (dashboard.containsKey("message")) response.put("message", dashboard.get("message"));
        return response;
    }

    public ApiResult<Map<String, Object>> financeOverview() {
        Map<String, Object> response = new LinkedHashMap<>(reportRepository.dashboard("L3"));
        response.put("ledgerLive", ledgerLiveSummary());
        Map<String, Object> financeLive = financeAnalyticsFacade.currentFinanceSnapshot();
        if (financeLive != null && !financeLive.isEmpty()) {
            response.put("financeLive", financeLive);
        }
        response.put("sources", appendSources(response.get("sources"), "nx_wallet_ledger"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> operationsOverview() {
        return operationsOverview("week", "ALL", null, null);
    }

    public ApiResult<Map<String, Object>> operationsOverview(
            String period, String phase, String from, String to) {
        L4QuerySelection query = l4QuerySelection(period, phase, from, to);
        if (query.error() != null) return ApiResult.fail(400, query.error());
        return ApiResult.ok(reportRepository.operationsDashboard(
                query.period(), query.phase(), query.from(), query.to()));
    }

    public ApiResult<Map<String, Object>> operationsDevices(
            String period, String phase, String from, String to, String generation, String model) {
        return operationsSection("device", period, phase, from, to, linked(
                "generation", trimOrDefault(generation, "ALL"),
                "model", trimOrDefault(model, "ALL")));
    }

    public ApiResult<Map<String, Object>> operationsTasks(
            String period, String phase, String from, String to, String tier) {
        return operationsSection("tasks", period, phase, from, to,
                linked("tier", trimOrDefault(tier, "ALL")));
    }

    public ApiResult<Map<String, Object>> operationsNetwork(
            String period, String phase, String from, String to) {
        return operationsSection("network", period, phase, from, to, Map.of());
    }

    public ApiResult<Map<String, Object>> operationsPhaseEffect(
            String period, String phase, String from, String to, String metric) {
        return operationsSection("phaseEffect", period, phase, from, to,
                linked("metric", trimOrDefault(metric, "all")));
    }

    @Transactional
    public ApiResult<Map<String, Object>> exportNetworkTree(
            String period, String detail, Integer depth, String reason, String idempotencyKey) {
        return exportNetworkTree(period, detail, depth, reason, idempotencyKey, null);
    }

    @Transactional
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> exportNetworkTree(
            String period, String detail, Integer depth, String reason, String idempotencyKey, Boolean requestedMasked) {
        ApiResult<Map<String, Object>> guard = requireNetworkTreeCommand(idempotencyKey, reason);
        if (guard != null) return guard;
        if (!"tree".equalsIgnoreCase(trimOrDefault(detail, ""))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "NETWORK_TREE_DETAIL_REQUIRED");
        }
        String normalizedPeriod = normalizeNetworkTreePeriod(period);
        if (normalizedPeriod == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "NETWORK_TREE_PERIOD_INVALID");
        }
        int normalizedDepth = depth == null ? 3 : depth;
        if (normalizedDepth < 1 || normalizedDepth > 10) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "NETWORK_TREE_DEPTH_INVALID");
        }
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        if (!permissionCache.getPermissionCodes(adminId).contains("bi_l4_export_tree")) {
            return ApiResult.fail(403, "PERMISSION_DENIED");
        }
        boolean masked = !Boolean.FALSE.equals(requestedMasked);
        if (!masked) exportMaskingAuthorization.requireComplete();
        String requestIdentity = String.join("\u001f", normalizedPeriod, String.valueOf(normalizedDepth),
                reason.trim(), trimOrDefault(currentActorUsername(), ""));
        String hash = sha256(masked ? requestIdentity : requestIdentity + "\u001fNONE");
        ApiResult<Map<String, Object>> receipt = (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeRetained(
                "L4_NETWORK_TREE_EXPORT", idempotencyKey.trim(), hash, ApiResult.class,
                () -> exportNetworkTreeOnce(normalizedPeriod, normalizedDepth, reason.trim(), idempotencyKey.trim(), masked));
        return projectSensitiveExportReceipt(receipt, "NETWORK_TREE", masked);
    }

    private ApiResult<Map<String, Object>> exportNetworkTreeOnce(
            String period, int depth, String reason, String idempotencyKey, boolean masked) {
        List<Map<String, Object>> rows = reportRepository.networkTreeRows(period, depth, NETWORK_TREE_ROW_CAP + 1);
        if (rows.isEmpty()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "NETWORK_TREE_SCOPE_EMPTY");
        }
        if (rows.size() > NETWORK_TREE_ROW_CAP) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "NETWORK_TREE_ROW_CAP_EXCEEDED");
        }
        String reportId = "L4TREE-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        String scope = "period=" + period + ";depth=" + depth;
        BiReportView created = reportRepository.createReport(new BiReportCreateCommand(
                reportId,
                "网络/团队结构明细",
                "NETWORK_TREE",
                scope,
                "CSV",
                scope,
                String.join("、", networkTreeColumns(masked)),
                (long) rows.size(),
                true,
                masked ? "PARTIAL" : "NONE",
                "READY",
                BiExportApprovalRetirement.NETWORK_TREE_NOTE));
        reportRepository.saveSnapshotCsv(created.reportId(), networkTreeCsv(rows, masked));
        Map<String, Object> auditDetail = linked(
                "reportId", created.reportId(),
                "reportType", created.type(),
                "scope", created.scope(),
                "fields", created.fields(),
                "rowCount", created.rowCount(),
                "maskingPolicy", created.maskingPolicy(),
                "masked", masked,
                "operator", trimOrDefault(currentActorUsername(), "unknown"),
                "reason", reason,
                "format", created.format(),
                "idempotencyKey", idempotencyKey,
                // Nothing is delivered to these roles for this export: record that plainly instead of
                // naming recipients that never receive a notification.
                "alertRecipients", List.of(),
                "notificationDelivery", "AUDIT_ONLY");
        audit("L_BI_REPORT_CREATE", created, currentActorUsername(), auditDetail);
        auditResource("admin.sensitive_export_alerted", "BI_EXPORT_ALERT", created.reportId(),
                currentActorUsername(), "HIGH", linked(
                        "reportId", created.reportId(),
                        "recipients", List.of(),
                        "delivery", "AUDIT_ONLY",
                        "reason", reason));
        reportRepository.publishReportExported(created.reportId(), linked(
                "reportId", created.reportId(),
                "exportType", created.type(),
                "scope", created.scope(),
                "rowCount", created.rowCount(),
                "containsPii", true,
                "maskingPolicy", created.maskingPolicy(),
                "operator", currentActorUsername(),
                "reason", reason,
                "format", created.format()));
        return ApiResult.ok(Map.of("reportId", created.reportId()));
    }

    private ApiResult<Map<String, Object>> projectSensitiveExportReceipt(
            ApiResult<Map<String, Object>> receipt, String expectedType, boolean masked) {
        if (receipt.getCode() != 0) return receipt;
        Map<String, Object> data = receipt.getData();
        Object reportId = data == null ? null : data.get("reportId");
        if (reportId == null && data != null && data.get("created") instanceof Map<?, ?> legacyReport) {
            reportId = legacyReport.get("reportId");
        }
        if (!(reportId instanceof String id) || !StringUtils.hasText(id)) {
            return ApiResult.fail(409, "BI_EXPORT_RECEIPT_UNAVAILABLE");
        }
        BiReportView report = reportRepository.findReport(id)
                .filter(found -> expectedType.equals(normalizeText(found.type()))
                        && Boolean.TRUE.equals(found.containsPii()))
                .orElse(null);
        if (report == null) return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        if (report.hasCompleteSnapshotPolicy() == masked) {
            return ApiResult.fail(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        boolean canDownload = "READY".equals(normalizeText(report.status())) && Boolean.TRUE.equals(report.snapshotAvailable());
        return ApiResult.ok(linked(
                "created", report,
                "reportId", report.reportId(),
                "status", report.status(),
                "reason", report.reason(),
                "rowCount", report.rowCount(),
                "scope", report.scope(),
                "maskingPolicy", report.maskingPolicy(),
                "containsPii", report.containsPii(),
                "snapshotAvailable", report.snapshotAvailable(),
                "approvalRequired", false,
                "canDownload", canDownload,
                "downloadTtlHours", 24,
                "downloadTokenPath", canDownload ? "/api/admin/bi/exports/" + report.reportId() + "/download-token" : null,
                "alertedRoles", List.of()));
    }

    private ApiResult<Map<String, Object>> operationsSection(
            String section, String period, String phase, String from, String to, Map<String, Object> filters) {
        L4QuerySelection query = l4QuerySelection(period, phase, from, to);
        if (query.error() != null) return ApiResult.fail(400, query.error());
        Map<String, Object> dashboard = reportRepository.operationsDashboard(
                query.period(), query.phase(), query.from(), query.to());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("module", "L4");
        response.put("available", dashboard.getOrDefault("available", false));
        response.put("period", dashboard.getOrDefault("period", Map.of()));
        response.put("phaseFilter", dashboard.getOrDefault("phaseFilter", "ALL"));
        response.put("filters", filters);
        response.put(section, dashboard.getOrDefault(section, section.equals("phaseEffect") ? List.of() : Map.of()));
        response.put("quality", dashboard.getOrDefault("quality", Map.of()));
        response.put("sources", dashboard.getOrDefault("sources", List.of()));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> exportOverview() {
        return exportOverview(true);
    }

    private ApiResult<Map<String, Object>> exportOverview(boolean includeFailureCount) {
        Map<String, Object> response = new LinkedHashMap<>(reportRepository.dashboard("L5"));
        response.put("module", "L5");
        response.put("domain", "L5");
        response.put("serverCanonical", true);
        Map<String, Object> summary = reportRepository.overview();
        if (includeFailureCount) summary.put("failedReports", reportRepository.countFailedReports());
        response.put("summary", summary);
        response.put("ledgerLive", ledgerLiveSummary());
        response.put("reports", reportRepository.reports(null, List.of(), 1, 20));
        response.put("capabilities", linked(
                "aggregateExport", true,
                "networkTreeExport", true,
                "ledgerBillExport", true,
                "download", true,
                "decryptedExport", false,
                "regulatoryReport", true,
                "configMutation", false,
                "scheduleMutation", false,
                "templateMutation", false));
        response.put("exportParams", exportSafetyParams());
        response.put("maskRules", l5MaskRules());
        response.put("crossModuleBlockers", List.of(
                linked("code", "PII_DECRYPTION", "label", "敏感字段解密导出", "status", "BLOCKED",
                        "reason", "后台不允许导出明文敏感信息")));
        response.put("statusEnum", List.of(
                "PENDING", "GENERATING", "READY", "EXPIRED", "FAILED"));
        response.put("sources", List.of(
                "nx_admin_fourth_batch_report", "nx_audit_log", "nx_wallet_ledger",
                "nx_admin_disclosure_jurisdiction", "nx_admin_disclosure_version"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> behaviorHeatmapOverview(String window) {
        String normalizedWindow = normalizeHeatmapWindow(window);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("module", "L6");
        response.put("window", normalizedWindow);
        response.put("available", false);
        response.put("status", "BLOCKED_CROSS_MODULE");
        response.put("message", "用户行为数据还没接入，暂时无法显示热力图");
        response.put("requiredEvents", List.of("app.page_viewed", "app.element_clicked"));
        response.put("missingDependencies", List.of(
                linked("module", "APP", "item", "页面浏览埋点 app.page_viewed"),
                linked("module", "APP", "item", "元素点击埋点 app.element_clicked"),
                linked("module", "A4", "item", "埋点目录与字段字典")));
        response.put("totalPages", 0);
        response.put("trackedCount", 0);
        response.put("pageTree", List.of());
        response.put("excludedPages", List.of());
        response.put("activityByWindow", linked("24h", List.of(), "7d", List.of(), "30d", List.of()));
        response.put("activity", List.of());
        response.put("clickHeatByRoute", Map.of());
        response.put("sources", List.of());
        return ApiResult.ok(response);
    }

    public ApiResult<BiReportPage> reports(BiReportQueryRequest request) {
        int pageNum = normalizePageNum(request == null ? null : request.pageNum());
        int pageSize = normalizePageSize(request == null ? null : request.pageSize(), request == null ? null : request.limit());
        PageResult<BiReportView> page = reportRepository.reports(
                request == null ? null : request.type(),
                normalizeStatuses(request == null ? null : request.status()),
                pageNum,
                pageSize);
        return ApiResult.ok(new BiReportPage(page.getTotal(), page.getPageNum(), page.getPageSize(),
                page.getRecords()));
    }

    public ApiResult<Map<String, Object>> regulatoryTemplates() {
        Map<String, Object> response = new LinkedHashMap<>(reportRepository.dashboard("L5"));
        response.put("domain", "L5");
        response.put("templates", response.get("regulatoryTemplates"));
        response.put("exportPolicy", "masked-by-default");
        return ApiResult.ok(response);
    }

    public ApiResult<ClientDownloadsService.Result> clientDownloads(String granularity, String from, String to) {
        return ApiResult.ok(clientDownloads.read(clientDownloads.query(granularity, from, to)));
    }

    @Transactional
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> createReport(String idempotencyKey, BiReportCreateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        ApiResult<Map<String, Object>> inputGuard = validateReportCreateRequest(request);
        if (inputGuard != null) {
            return inputGuard;
        }
        String reportType = normalizeReportType(request.exportType());
        if (!AGGREGATE_EXPORT_TYPES.contains(reportType)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "L5_EXPORT_TYPE_NOT_AVAILABLE");
        }
        var l7Query = "CLIENT_DOWNLOADS".equals(reportType)
                ? clientDownloads.query(request.granularity(), request.from(), request.to()) : null;
        L1ReportSelection l1Selection;
        try {
            l1Selection = "KPI_SERIES".equals(reportType) ? l1ReportSelection(request) : null;
        } catch (IllegalArgumentException invalid) {
            return ApiResult.fail(hasRegistrationCohortParameters(request) ? 422 : 400, invalid.getMessage());
        }
        if (l1Selection == null && l7Query == null && (hasRegistrationCohortParameters(request)
                || StringUtils.hasText(request.window()) || StringUtils.hasText(request.from()) || StringUtils.hasText(request.to()))) {
            return ApiResult.fail(400, "BI_REPORT_WINDOW_NOT_SUPPORTED");
        }
        if ("FUNNEL_COHORT".equals(reportType)) {
            String invalid = validateL2Filters(
                    trimOrDefault(request.cohort(), ""),
                    trimOrDefault(request.phase(), ""),
                    trimOrDefault(request.locale(), ""),
                    trimOrDefault(request.ref(), ""));
            if (invalid != null) {
                return ApiResult.fail(400, invalid);
            }
        } else if ("OPERATIONS_AGG".equals(reportType)) {
            L4ExportSelection selection = l4Selection(request.timeRange());
            L4QuerySelection query = l4QuerySelection(
                    selection.period(), selection.phase(), selection.from(), selection.to());
            if (query.error() != null) {
                return ApiResult.fail(400, query.error());
            }
        } else if (l1Selection == null && (StringUtils.hasText(request.cohort())
                || StringUtils.hasText(request.phase())
                || StringUtils.hasText(request.locale())
                || StringUtils.hasText(request.ref()))) {
            return ApiResult.fail(400, "BI_REPORT_FILTER_NOT_SUPPORTED");
        }
        boolean containsPii = containsSensitiveFields(request);
        boolean financeDetail = "FINANCE_AGG".equals(reportType) && containsPii;
        if (containsPii && !financeDetail) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "AGGREGATE_EXPORT_MUST_BE_NON_SENSITIVE");
        }
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) {
            return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        }
        String requiredPermission = createReportPermission(reportType, containsPii);
        Set<String> grantedPermissions = permissionCache.getPermissionCodes(adminId);
        if (!grantedPermissions.contains(requiredPermission)) {
            return ApiResult.fail(403, "PERMISSION_DENIED");
        }
        if (financeDetail) {
            if (Boolean.FALSE.equals(request.masked())) exportMaskingAuthorization.requireComplete();
            ApiResult<Map<String, Object>> detailGuard = validateFinanceDetailRequest(request);
            if (detailGuard != null) return detailGuard;
        }
        if ("NETWORK_TREE".equals(reportType)) {
            return ApiResult.fail(
                    OpsErrorCode.RETIRED_FEATURE.httpStatus(),
                    "NETWORK_TREE_EXPORT_NOT_AVAILABLE");
        }
        if (l7Query != null) {
            String target = sha256(reportType + ":" + adminId + ":" + l7Query.scope());
            String requestHash = reportRequestHash(request, null, trimOrDefault(request.maskPolicy(), ""),
                    "\u001f" + l7Query.granularity());
            return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBoundTargets(
                    AdminCommandOrigin.L7_CLIENT_DOWNLOADS_EXPORT, idempotencyKey.trim(), requestHash, ApiResult.class,
                    "bi_l7_read", List.of(new AdminCommandOrigin.Target("CREATE", "L7", "selection", target)),
                    () -> createReportOnce(idempotencyKey.trim(), request, null, l7Query));
        }
        if (l1Selection != null) {
            String selectionTarget = l1Selection.grouped() == null ? l1Selection.legacy().toString()
                    : L1RegistrationCohortQuery.CONTRACT_VERSION + ":" + l1Selection.auditFields();
            String target = sha256(reportType + ":" + adminId + ":" + selectionTarget);
            return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBound(
                    "L_BI_REPORT_CREATE", idempotencyKey.trim(), reportRequestHash(request, l1Selection.grouped()), ApiResult.class,
                    "bi_l1_read", target, () -> createReportOnce(idempotencyKey.trim(), request, l1Selection, null));
        }
        if (financeDetail) {
            boolean masked = !Boolean.FALSE.equals(request.masked());
            ApiResult<Map<String, Object>> receipt = (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeRetained(
                    "L_BI_REPORT_CREATE", idempotencyKey.trim(), financeDetailRequestHash(request, idempotencyKey.trim(), masked), ApiResult.class,
                    () -> createReportOnce(idempotencyKey.trim(), request, null, null));
            return projectSensitiveExportReceipt(receipt, "FINANCE_AGG", masked);
        }
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                "L_BI_REPORT_CREATE",
                idempotencyKey.trim(),
                reportRequestHash(request, null),
                ApiResult.class,
                () -> createReportOnce(idempotencyKey.trim(), request, null, null));
    }

    private ApiResult<Map<String, Object>> createReportOnce(
            String idempotencyKey, BiReportCreateRequest request, L1ReportSelection l1Selection,
            ClientDownloadsService.Query l7Query) {
        String reportName = trimOrDefault(request.exportType(), "后台导出报表");
        String reportType = normalizeReportType(reportName);
        String maskingPolicy = normalizeMaskingPolicy(request.maskPolicy());
        if ("DECRYPTED".equals(maskingPolicy)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "DECRYPTED_PII_EXPORT_BLOCKED");
        }
        boolean containsPii = containsSensitiveFields(request);
        if (containsPii && "FINANCE_AGG".equals(reportType)) {
            maskingPolicy = Boolean.FALSE.equals(request.masked()) ? "NONE" : "MASKED";
        }
        PreparedReportSnapshot preparedL2Snapshot = "FUNNEL_COHORT".equals(reportType)
                ? prepareL2ReportSnapshot(request)
                : null;
        if (preparedL2Snapshot != null && preparedL2Snapshot.rowCount() == 0L) {
            return ApiResult.fail(422, "L2_EXPORT_EMPTY");
        }
        PreparedReportSnapshot preparedL1Snapshot = null;
        try {
            if (l1Selection != null) {
                preparedL1Snapshot = l1Selection.grouped() == null
                        ? prepareL1ReportSnapshot(l1Selection.legacy())
                        : prepareRegistrationCohortSnapshot(l1Selection.grouped());
            }
        } catch (L1ExportDataException invalid) {
            if (l1Selection.grouped() != null) {
                throw new BizException(502, "L1_EXPORT_DATA_INVALID");
            }
            return ApiResult.fail(502, "L1_EXPORT_DATA_INVALID");
        }
        if (preparedL1Snapshot != null && preparedL1Snapshot.rowCount() == 0L) {
            return ApiResult.fail(422, "L1_EXPORT_NO_AVAILABLE_KPI");
        }
        PreparedReportSnapshot preparedSnapshot = preparedL1Snapshot != null ? preparedL1Snapshot : preparedL2Snapshot;
        if (l7Query != null) preparedSnapshot = prepareClientDownloadsSnapshot(clientDownloads.read(l7Query));
        long rowCount = preparedSnapshot == null ? estimateRowCount(request) : preparedSnapshot.rowCount();
        if (containsPii && rowCount > FINANCE_DETAIL_ROW_CAP) {
            return ApiResult.fail(422, "FINANCE_DETAIL_ROW_CAP_EXCEEDED");
        }
        String reportId = "EXP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        BiReportView created = reportRepository.createReport(new BiReportCreateCommand(
                reportId,
                l7Query == null ? reportName : "客户端与下载汇总",
                reportType,
                trimOrDefault(request.timeRange(), "ON_DEMAND"),
                "REGULATORY".equals(reportType) ? "PDF" : "CSV",
                l7Query == null ? reportScope(request, l1Selection) : l7Query.scope(),
                containsPii ? request.fields() : trimOrDefault(request.fields(), "聚合指标"),
                rowCount,
                containsPii,
                containsPii ? maskingPolicy : "NONE",
                "READY",
                StringUtils.hasText(request.ticket()) ? "工单:" + request.ticket().trim() : "后台创建导出任务"));
        PreparedReportSnapshot snapshot = preparedSnapshot == null
                ? prepareReportSnapshot(reportCsv(created, request), created.rowCount())
                : preparedSnapshot;
        reportRepository.saveSnapshotCsv(created.reportId(), snapshot.csv());
        Map<String, Object> auditDetail = linked(
                "reportId", created.reportId(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey,
                "recipient", trimOrDefault(request.recipient(), "未指定"),
                "containsPii", created.containsPii(),
                "maskingPolicy", created.maskingPolicy(),
                "scope", created.scope(),
                "filters", l1Selection == null ? l2FilterAudit(request) : l1Selection.auditFields(),
                "fields", created.fields(),
                "rowCount", created.rowCount(),
                "format", created.format(),
                "status", created.status(),
                "artifactStore", "MINIO",
                "artifactSha256", snapshot.sha256(),
                "artifactSizeBytes", snapshot.sizeBytes(),
                "snapshot", "CREATION_TIME");
        if (containsPii) auditDetail.put("masked", created.hasMaskedSnapshotPolicy());
        audit(containsPii ? "L_BI_REPORT_CREATE" : "admin.report_exported", created, currentActorUsername(), auditDetail);
        reportRepository.publishReportExported(created.reportId(), linked(
                "reportId", created.reportId(),
                "exportType", created.type(),
                "scope", created.scope(),
                "rowCount", created.rowCount(),
                "containsPii", containsPii,
                "maskingPolicy", created.maskingPolicy(),
                "operator", currentActorUsername(),
                "reason", request.reason().trim(),
                "format", created.format(),
                "artifactStore", "MINIO",
                "artifactSha256", snapshot.sha256(),
                "artifactSizeBytes", snapshot.sizeBytes()));
        if (containsPii) return ApiResult.ok(Map.of("reportId", created.reportId()));
        if (l7Query != null) {
            return ApiResult.ok(Map.of("created", reportRepository.findReport(created.reportId()).orElseThrow()));
        }
        Map<String, Object> response = exportOverview(false).getData();
        response.put("created", reportRepository.findReport(created.reportId()).orElseThrow());
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> updateExportParam(String paramKey, String idempotencyKey, BiDashboardValueRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!StringUtils.hasText(paramKey) || !StringUtils.hasText(request.value())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_EXPORT_PARAM_VALUE_REQUIRED");
        }
        return ApiResult.fail(501, "BI_DASHBOARD_PAYLOAD_DISABLED");
    }

    public ApiResult<Map<String, Object>> updateRegulatorySchedule(String idempotencyKey, BiDashboardValueRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!StringUtils.hasText(request.value())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_REGULATORY_SCHEDULE_REQUIRED");
        }
        return ApiResult.fail(501, "BI_DASHBOARD_PAYLOAD_DISABLED");
    }

    public ApiResult<Map<String, Object>> createRegulatoryTemplate(String idempotencyKey, BiRegulatoryTemplateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!StringUtils.hasText(request.name())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_REGULATORY_TEMPLATE_NAME_REQUIRED");
        }
        return ApiResult.fail(501, "BI_DASHBOARD_PAYLOAD_DISABLED");
    }

    @Transactional
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> reportAction(String reportId, String action, String idempotencyKey, BiReportActionRequest request) {
        if ("APPROVE".equals(normalizeText(action))) {
            return ApiResult.fail(410, "BI_REPORT_APPROVAL_RETIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedAction = normalizeAction(action);
        if (normalizedAction == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "UNSUPPORTED_L_REPORT_ACTION");
        }
        BiReportView originReport = StringUtils.hasText(reportId) ? reportRepository.findReport(reportId.trim()).orElse(null) : null;
        if (originReport != null && originReport.legacySnapshotRetired()) {
            return ApiResult.fail(410, LEGACY_SNAPSHOT_RETIRED);
        }
        if (originReport != null && (originReport.hasCompleteSnapshotPolicy()
                || "CLIENT_DOWNLOADS".equals(normalizeText(originReport.type())))) {
            ApiResult<Map<String, Object>> permissionFailure = requireReportAccess(originReport);
            if (permissionFailure != null) return permissionFailure;
        }
        String originDomain = originReport == null ? null : switch (normalizeText(originReport.type())) {
            case "KPI_SERIES" -> "L1";
            case "FUNNEL_COHORT" -> "L2";
            case "FINANCE_AGG" -> "L3";
            case "OPERATIONS_AGG" -> "L4";
            case "NETWORK_TREE" -> "L4";
            case "REGULATORY" -> "L5";
            case "CLIENT_DOWNLOADS" -> "L7";
            default -> null;
        };
        if (originDomain != null) {
            return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBoundTargets(
                    "L_BI_REPORT_ACTION_" + normalizedAction, idempotencyKey.trim(),
                    reportActionRequestHash(reportId, normalizedAction, request), ApiResult.class,
                    "bi_" + originDomain.toLowerCase(Locale.ROOT) + "_read",
                    List.of(new AdminCommandOrigin.Target(normalizedAction, originDomain, "report", originReport.reportId())),
                    () -> reportActionOnce(reportId, normalizedAction, idempotencyKey.trim(), request));
        }
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                "L_BI_REPORT_ACTION_" + normalizedAction,
                idempotencyKey.trim(),
                reportActionRequestHash(reportId, normalizedAction, request),
                ApiResult.class,
                () -> reportActionOnce(reportId, normalizedAction, idempotencyKey.trim(), request));
    }

    private ApiResult<Map<String, Object>> reportActionOnce(String reportId, String normalizedAction,
                                                             String idempotencyKey, BiReportActionRequest request) {
        if (lockMapper.countActiveByTarget("L", "report", reportId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) {
            return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        }
        if (Boolean.TRUE.equals(request.includeDecrypted())) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "DECRYPTED_PII_EXPORT_BLOCKED");
        }
        if (!StringUtils.hasText(reportId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REPORT_ID_REQUIRED");
        }
        BiReportView report = reportRepository.findReport(reportId.trim()).orElse(null);
        if (report == null) {
            return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        }
        if (report.legacySnapshotRetired()) {
            return ApiResult.fail(410, LEGACY_SNAPSHOT_RETIRED);
        }
        if (!isSupportedAggregateReport(report)
                && !"REGULATORY".equals(normalizeText(report.type()))
                && !"NETWORK_TREE".equals(normalizeText(report.type()))) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "L5_EXPORT_TYPE_NOT_AVAILABLE");
        }
        if (!permissionCache.getPermissionCodes(adminId).contains(reportAccessPermission(report))) {
            return ApiResult.fail(403, "PERMISSION_DENIED");
        }
        if (!reportRepository.hasSnapshot(report.reportId())) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REPORT_SNAPSHOT_NOT_AVAILABLE");
        }
        String nextStatus = nextStatus(report, normalizedAction);
        if (nextStatus == null) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        if (!reportRepository.updateActionIfStatus(
                report.reportId(), normalizedAction, normalizeText(report.status()), nextStatus, request.reason().trim())) {
            return ApiResult.fail(409, "BI_REPORT_STATE_CHANGED");
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reportId", report.reportId());
        response.put("action", normalizedAction);
        response.put("status", nextStatus);
        response.put("containsPii", report.containsPii());
        response.put("maskingPolicy", report.maskingPolicy());
        if ("DOWNLOAD".equals(normalizedAction)) {
            response.put("downloadTokenIssued", true);
            response.put("downloadTtlHours", 24);
            response.put("downloadPath", "/api/admin/bi/exports/" + report.reportId() + "/download-token");
        }
        Map<String, Object> detail = linked(
                "reportId", report.reportId(),
                "action", normalizedAction,
                "status", nextStatus,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey,
                "includeSensitive", Boolean.TRUE.equals(request.includeSensitive()),
                "includeDecrypted", false);
        detail.put("maskingPolicy", report.maskingPolicy());
        if (Boolean.TRUE.equals(report.containsPii())) detail.put("masked", report.hasMaskedSnapshotPolicy());
        audit("L_BI_REPORT_" + normalizedAction, report, currentActorUsername(), detail);
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> downloadToken(String reportId) {
        if (!StringUtils.hasText(reportId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REPORT_ID_REQUIRED");
        }
        BiReportView report = reportRepository.findReport(reportId.trim()).orElse(null);
        if (report == null) {
            return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        }
        if (!isDownloadableReport(report)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "L5_EXPORT_TYPE_NOT_AVAILABLE");
        }
        if (report.legacySnapshotRetired()) return ApiResult.fail(410, LEGACY_SNAPSHOT_RETIRED);
        if (!"READY".equals(normalizeText(report.status()))) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        ApiResult<Map<String, Object>> permissionFailure = requireReportAccess(report);
        if (permissionFailure != null) {
            return permissionFailure;
        }
        if (!reportRepository.hasSnapshot(report.reportId())) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REPORT_SNAPSHOT_NOT_AVAILABLE");
        }
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        LocalDateTime issuedAt = LocalDateTime.now();
        LocalDateTime expiresAt = issuedAt.plusHours(24);
        String downloadToken = UUID.randomUUID().toString();
        reportRepository.saveDownloadToken(report.reportId(), sha256(downloadToken), expiresAt, adminId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reportId", report.reportId());
        response.put("downloadToken", downloadToken);
        response.put("issuedAt", issuedAt);
        response.put("expiresAt", expiresAt);
        response.put("maskingPolicy", report.maskingPolicy());
        response.put("containsPii", report.containsPii());
        response.put("decryptedPiiBlocked", true);
        response.put("sources", List.of("nx_admin_fourth_batch_report", "nx_audit_log"));
        return ApiResult.ok(response);
    }

    public ApiResult<BiReportDownloadFile> downloadFile(String reportId, String downloadToken) {
        if (!StringUtils.hasText(reportId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REPORT_ID_REQUIRED");
        }
        if (!StringUtils.hasText(downloadToken)) {
            return ApiResult.fail(403, "DOWNLOAD_TOKEN_REQUIRED");
        }
        BiReportView report = reportRepository.findReport(reportId.trim()).orElse(null);
        if (report == null) {
            return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        }
        if (!isDownloadableReport(report)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "L5_EXPORT_TYPE_NOT_AVAILABLE");
        }
        if (report.legacySnapshotRetired()) return ApiResult.fail(410, LEGACY_SNAPSHOT_RETIRED);
        if (!"READY".equals(normalizeText(report.status()))) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        ApiResult<BiReportDownloadFile> permissionFailure = requireReportAccess(report);
        if (permissionFailure != null) {
            return permissionFailure;
        }
        Optional<String> snapshot = reportRepository.findSnapshotCsv(report.reportId()).filter(StringUtils::hasText);
        if (snapshot.isEmpty()) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REPORT_SNAPSHOT_NOT_AVAILABLE");
        }
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        if (!reportRepository.isDownloadTokenValid(
                report.reportId(), sha256(downloadToken.trim()), LocalDateTime.now(), adminId)) {
            return ApiResult.fail(403, "DOWNLOAD_TOKEN_INVALID_OR_EXPIRED");
        }
        String body = "\ufeff" + snapshot.get();
        String fileName = report.reportId().toLowerCase(Locale.ROOT) + ".csv";
        String content = switch (normalizeText(report.type())) {
            case "KPI_SERIES" -> "L1_KPI_FACTS";
            case "FUNNEL_COHORT" -> "L2_LIFECYCLE_FACTS";
            case "FINANCE_AGG" -> {
                if (report.hasCompleteSnapshotPolicy()) yield "L3_FINANCE_DETAIL";
                yield Boolean.TRUE.equals(report.containsPii()) ? "L3_FINANCE_MASKED_DETAIL" : "L3_FINANCE_FACTS";
            }
            case "OPERATIONS_AGG" -> "L4_OPERATIONS_FACTS";
            case "NETWORK_TREE" -> report.hasCompleteSnapshotPolicy() ? "L4_NETWORK_TREE" : "L4_NETWORK_TREE_PARTIAL";
            case "CLIENT_DOWNLOADS" -> "L7_CLIENT_DOWNLOADS";
            default -> "REPORT_METADATA";
        };
        Map<String, Object> detail = linked(
                "reportId", report.reportId(),
                "type", report.type(),
                "ledgerBillCount", ledgerRepository.countLedgerBills(null, null, null),
                "maskingPolicy", report.maskingPolicy(),
                "scope", report.scope(),
                "fields", report.fields(),
                "rowCount", report.rowCount(),
                "format", report.format(),
                "snapshot", snapshot.isPresent() ? "CREATION_TIME" : "LEGACY_LIVE_FALLBACK",
                "content", content);
        if (Boolean.TRUE.equals(report.containsPii())) detail.put("masked", report.hasMaskedSnapshotPolicy());
        auditResource("L_BI_REPORT_DOWNLOAD_FILE", "BI_REPORT", report.reportId(), currentActorUsername(),
                Boolean.TRUE.equals(report.containsPii()) ? "HIGH" : "MEDIUM", detail);
        return ApiResult.ok(new BiReportDownloadFile(fileName, "text/csv;charset=UTF-8", body.getBytes(StandardCharsets.UTF_8)));
    }

    public ApiResult<BiReportStreamDownload> downloadStreamFile(String reportId, String downloadToken) {
        if (!StringUtils.hasText(reportId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REPORT_ID_REQUIRED");
        }
        if (!StringUtils.hasText(downloadToken)) {
            return ApiResult.fail(403, "DOWNLOAD_TOKEN_REQUIRED");
        }
        BiReportView report = reportRepository.findReport(reportId.trim()).orElse(null);
        if (report == null) return ApiResult.fail(404, "BI_REPORT_NOT_FOUND");
        if (!isDownloadableReport(report)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "L5_EXPORT_TYPE_NOT_AVAILABLE");
        }
        if (report.legacySnapshotRetired()) return ApiResult.fail(410, LEGACY_SNAPSHOT_RETIRED);
        if (!"READY".equals(normalizeText(report.status()))) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        ApiResult<BiReportStreamDownload> permissionFailure = requireReportAccess(report);
        if (permissionFailure != null) return permissionFailure;
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        if (!reportRepository.isDownloadTokenValid(
                report.reportId(), sha256(downloadToken.trim()), LocalDateTime.now(), adminId)) {
            return ApiResult.fail(403, "DOWNLOAD_TOKEN_INVALID_OR_EXPIRED");
        }
        Optional<BiReportSnapshot> snapshot = reportRepository.openSnapshot(report.reportId());
        if (snapshot.isEmpty()) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "REPORT_SNAPSHOT_NOT_AVAILABLE");
        }
        BiReportSnapshot artifact = snapshot.get();
        byte[] bom = "\ufeff".getBytes(StandardCharsets.UTF_8);
        SequenceInputStream stream = new SequenceInputStream(
                new ByteArrayInputStream(bom), artifact.inputStream());
        String actor = currentActorUsername();
        Map<String, Object> detail = linked(
                "reportId", report.reportId(),
                "type", report.type(),
                "maskingPolicy", report.maskingPolicy(),
                "scope", report.scope(),
                "fields", report.fields(),
                "rowCount", report.rowCount(),
                "format", report.format(),
                "snapshot", artifact.objectKey().startsWith("legacy-db:")
                        ? "LEGACY_DATABASE" : "MINIO_CREATION_TIME",
                "artifactSha256", artifact.sha256());
        if (Boolean.TRUE.equals(report.containsPii())) detail.put("masked", report.hasMaskedSnapshotPolicy());
        Runnable onComplete = () -> auditResource(
                "L_BI_REPORT_DOWNLOAD_FILE", "BI_REPORT", report.reportId(), actor,
                Boolean.TRUE.equals(report.containsPii()) ? "HIGH" : "MEDIUM", detail);
        return ApiResult.ok(new BiReportStreamDownload(
                report.reportId().toLowerCase(Locale.ROOT) + ".csv",
                artifact.contentType(),
                artifact.sizeBytes() + bom.length,
                stream,
                onComplete));
    }

    private String reportCsv(BiReportView report, BiReportCreateRequest request) {
        return switch (normalizeText(report.type())) {
            case "FUNNEL_COHORT" -> funnelReportCsv(request);
            case "FINANCE_AGG" -> Boolean.TRUE.equals(report.containsPii())
                    ? financeDetailReportCsv(request, !report.hasCompleteSnapshotPolicy())
                    : financeReportCsv();
            case "OPERATIONS_AGG" -> operationsReportCsv(report);
            case "NETWORK_TREE" -> networkTreeReportCsv(report);
            default -> metadataReportCsv(report);
        };
    }

    private String kpiReportCsv(Map<String, Object> dashboard) {
        Object kpis = dashboard.get("kpis");
        if (kpis instanceof List<?> rows && !rows.isEmpty()) {
            List<?> weeks = (List<?>) dashboard.get("weeks");
            List<String> columns = new ArrayList<>(List.of("指标编号", "指标名称", "当前值", "目标值", "单位", "同期群", "成熟度", "可用", "不可用原因", "分子", "分母"));
            weeks.forEach(week -> columns.add("趋势 " + week));
            StringBuilder csv = new StringBuilder(csvRow(columns));
            for (Object item : rows) {
                Map<String, Object> row = mutableObjectMap(item);
                List<String> values = new ArrayList<>(List.of(
                        stringValue(row.getOrDefault("n", row.get("kpiId"))),
                        stringValue(row.get("name")),
                        stringValue(row.get("value")),
                        stringValue(row.get("target")),
                        stringValue(row.get("unit")),
                        stringValue(row.get("cohort")),
                        stringValue(row.getOrDefault("vis", row.get("maturity"))),
                        stringValue(row.get("available")),
                        Boolean.TRUE.equals(row.get("suppressed")) ? "样本过小" : stringValue(row.get("unavailableReason")),
                        stringValue(row.get("numerator")),
                        stringValue(row.get("denominator"))));
                List<?> spark = (List<?>) row.get("spark");
                List<?> suppressedPoints = row.get("sparkSuppressed") instanceof List<?> points ? points : List.of();
                List<?> unavailableReasons = row.get("sparkUnavailableReasons") instanceof List<?> reasons
                        ? reasons : List.of();
                for (int index = 0; index < weeks.size(); index++) {
                    if (index < suppressedPoints.size() && Boolean.TRUE.equals(suppressedPoints.get(index))) {
                        values.add("样本过小");
                    } else if (index < unavailableReasons.size() && "DAU_NOT_COLLECTED".equals(unavailableReasons.get(index))) {
                        values.add("未采集");
                    } else {
                        values.add(index < spark.size() ? stringValue(spark.get(index)) : "");
                    }
                }
                csv.append(csvRow(values));
            }
            return csv.toString();
        }
        Map<String, Object> totals = mutableObjectMap(dashboard.get("totals"));
        StringBuilder csv = new StringBuilder(csvRow(List.of("指标", "当前值")));
        totals.forEach((metric, value) -> csv.append(csvRow(List.of(kpiFactLabel(metric), stringValue(value)))));
        return csv.toString();
    }

    private String funnelReportCsv(BiReportCreateRequest request) {
        return funnelReportCsv(l2ExportDashboard(request));
    }

    private String funnelReportCsv(Map<String, Object> dashboard) {
        Object funnel = dashboard.get("funnel");
        if (funnel instanceof List<?> rows && !rows.isEmpty()) {
            StringBuilder csv = new StringBuilder(csvRow(List.of(
                    "记录类型", "阶段或同期群", "去重人数", "转化率", "Day1", "Day7",
                    "Day14", "Day30", "Day60", "业务事件", "数据来源", "样本状态")));
            for (Object item : rows) {
                Map<String, Object> row = mutableObjectMap(item);
                csv.append(csvRow(List.of(
                        "漏斗",
                        lifecycleStageLabel(stringValue(row.get("stage"))),
                        stringValue(row.get("users")),
                        stringValue(row.getOrDefault("cvr", row.get("conversionRate"))),
                        "", "", "", "", "",
                        stringValue(row.getOrDefault("ev", row.get("event"))),
                        businessSourceLabel(stringValue(row.get("source"))), sampleStatus(row))));
            }
            Object cohorts = dashboard.get("cohorts");
            if (cohorts instanceof List<?> cohortRows) {
                for (Object item : cohortRows) {
                    Map<String, Object> row = mutableObjectMap(item);
                    csv.append(csvRow(List.of(
                            "留存",
                            trimOrDefault(stringValue(row.get("w")), stringValue(row.get("cohort"))),
                            stringValue(row.get("size")),
                            "",
                            retentionCsvValue(row, "d1"),
                            retentionCsvValue(row, "d7"),
                            retentionCsvValue(row, "d14"),
                            retentionCsvValue(row, "d30"),
                            retentionCsvValue(row, "d60"),
                            "app.dau",
                            "事件事实", sampleStatus(row))));
                }
            }
            return csv.toString();
        }
        StringBuilder csv = new StringBuilder(csvRow(List.of("生命周期阶段", "数量", "数据来源", "样本状态")));
        Object stages = dashboard.get("stages");
        if (stages instanceof List<?> rows) {
            for (Object item : rows) {
                Map<String, Object> row = mutableObjectMap(item);
                csv.append(csvRow(List.of(
                        lifecycleStageLabel(stringValue(row.get("key"))),
                        stringValue(row.get("count")),
                        businessSourceLabel(stringValue(row.get("source"))), sampleStatus(row))));
            }
        }
        return csv.toString();
    }

    private String retentionCsvValue(Map<String, Object> row, String key) {
        return "DAU_NOT_COLLECTED".equals(mutableObjectMap(row.get("retentionUnavailableReasons")).get(key))
                ? "未采集" : stringValue(row.get(key));
    }

    private String sampleStatus(Map<String, Object> row) {
        return Boolean.TRUE.equals(row.get("suppressed")) ? "样本过小" : "";
    }

    private Map<String, Object> l2ExportDashboard(BiReportCreateRequest request) {
        return hasL2Filters(request)
                ? reportRepository.l2Dashboard(
                        trimOrDefault(request.cohort(), ""),
                        trimOrDefault(request.phase(), ""),
                        trimOrDefault(request.locale(), ""),
                        trimOrDefault(request.ref(), ""))
                : reportRepository.dashboard("L2");
    }

    private boolean hasL2Filters(BiReportCreateRequest request) {
        return StringUtils.hasText(request.cohort())
                || StringUtils.hasText(request.phase())
                || StringUtils.hasText(request.locale())
                || StringUtils.hasText(request.ref());
    }

    private PreparedReportSnapshot prepareL2ReportSnapshot(BiReportCreateRequest request) {
        Map<String, Object> dashboard = l2ExportDashboard(request);
        Object funnel = dashboard.get("funnel");
        long rowCount;
        if (funnel instanceof List<?> rows && !rows.isEmpty()) {
            long cohortRows = dashboard.get("cohorts") instanceof List<?> cohorts ? cohorts.size() : 0L;
            rowCount = rows.size() + cohortRows;
        } else {
            rowCount = dashboard.get("stages") instanceof List<?> rows ? rows.size() : 0L;
        }
        return prepareReportSnapshot(funnelReportCsv(dashboard), rowCount);
    }

    private boolean hasRegistrationCohortParameters(BiReportCreateRequest request) {
        return request.granularity() != null || request.asOf() != null;
    }

    private L1ReportSelection l1ReportSelection(BiReportCreateRequest request) {
        Instant now = Instant.now();
        if (hasRegistrationCohortParameters(request)) {
            L1RegistrationCohortQuery query = L1RegistrationCohortQuery.parse(request.window(), request.from(),
                    request.to(), request.cohort(), request.phase(), request.locale(), request.ref(),
                    request.granularity(), request.asOf(), now);
            if (request.asOf() == null) {
                throw new IllegalArgumentException("L1_AS_OF_INVALID");
            }
            return new L1ReportSelection(null, query);
        }
        // Legacy L1 buttons used these default-window labels. A user-supplied
        // month/week/date range is not a 7-day query and must never silently become one.
        if (!StringUtils.hasText(request.window())
                && !java.util.Set.of("当前时间窗", "当前快照", "当前筛选快照", "近 7 天")
                        .contains(trimOrDefault(request.timeRange(), ""))) {
            throw new IllegalArgumentException("L1_EXPORT_WINDOW_REQUIRED");
        }
        return new L1ReportSelection(L1ExportSelection.parse(request.window(), request.from(), request.to(),
                request.cohort(), request.phase(), request.locale(), request.ref(), now), null);
    }

    private record L1ReportSelection(L1ExportSelection legacy, L1RegistrationCohortQuery grouped) {
        Map<String, Object> auditFields() {
            return grouped == null ? legacy.auditFields() : grouped.auditFields();
        }
    }

    private PreparedReportSnapshot prepareL1ReportSnapshot(L1ExportSelection selection) {
        // Read once: row count, CSV bytes, hash and stored artifact describe the same selection.
        Map<String, Object> dashboard = reportRepository.kpiDashboard(selection.analyticsWindow(), selection.cohort(),
                selection.phase(), selection.locale(), selection.ref());
        if (Boolean.FALSE.equals(dashboard.get("available"))) return prepareReportSnapshot("", 0L);
        Object raw = dashboard.get("kpis");
        if (raw != null && !(raw instanceof List<?>)
                || raw == null && (dashboard.containsKey("weeks") || dashboard.containsKey("kpiPlain") || dashboard.containsKey("kpiExt"))) {
            throw new L1ExportDataException();
        }
        if (raw instanceof List<?> rows && !rows.isEmpty()) {
            if (rows.size() != L1KpiAnalytics.KPI_IDS.size() || !"L1".equals(dashboard.get("module"))
                    || !(dashboard.get("weeks") instanceof List<?> weeks) || weeks.size() != 6
                    || weeks.stream().anyMatch(week -> !(week instanceof String label) || label.isBlank())) {
                throw new L1ExportDataException();
            }
            boolean anyExportable = false;
            for (int index = 0; index < rows.size(); index++) {
                Map<String, Object> row = mutableObjectMap(rows.get(index));
                int expectedId = L1KpiAnalytics.KPI_IDS.get(index);
                if (!(row.get("n") instanceof Number number) || number.doubleValue() != expectedId
                        || !String.valueOf(expectedId).equals(String.valueOf(row.get("kpiId")))
                        || !(row.get("available") instanceof Boolean available)
                        || !(row.get("name") instanceof String name) || name.isBlank()
                        || !(row.get("target") instanceof Number target) || !Double.isFinite(target.doubleValue())
                        || !List.of("%", "d").contains(row.get("unit"))
                        || !(row.get("spark") instanceof List<?> spark) || (spark.size() != 0 && spark.size() != 6)
                        || spark.stream().anyMatch(point -> point != null
                                && (!(point instanceof Number numeric) || !Double.isFinite(numeric.doubleValue())))) {
                    throw new L1ExportDataException();
                }
                boolean suppressed = Boolean.TRUE.equals(row.get("suppressed"));
                boolean notCollected = "DAU_NOT_COLLECTED".equals(row.get("unavailableReason"));
                if (suppressed || notCollected ? available || row.get("numerator") != null || row.get("denominator") != null
                        : !nonnegativeInteger(row.get("numerator")) || !nonnegativeInteger(row.get("denominator"))) {
                    throw new L1ExportDataException();
                }
                Object value = row.get("value");
                if (available && (!(value instanceof Number numeric) || !Double.isFinite(numeric.doubleValue()))
                        || !available && value != null) throw new L1ExportDataException();
                if (available) {
                    double numeric = ((Number) value).doubleValue();
                    if ("%".equals(row.get("unit")) && (numeric < 0 || numeric > 100)
                            || "d".equals(row.get("unit")) && numeric <= 0) throw new L1ExportDataException();
                }
                anyExportable |= available || suppressed;
            }
            return anyExportable ? prepareReportSnapshot(kpiReportCsv(dashboard), (long) rows.size()) : prepareReportSnapshot("", 0L);
        }
        // Older authoritative aggregate responses remain a distinct totals export.
        Map<String, Object> totals = mutableObjectMap(dashboard.get("totals"));
        boolean valid = !totals.isEmpty() && totals.values().stream()
                .allMatch(value -> value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() >= 0);
        return valid ? prepareReportSnapshot(kpiReportCsv(dashboard), (long) totals.size()) : prepareReportSnapshot("", 0L);
    }

    private PreparedReportSnapshot prepareRegistrationCohortSnapshot(L1RegistrationCohortQuery query) {
        Map<String, Object> dashboard = reportRepository.registrationKpis(query);
        String asOf = query.asOf().toString();
        Map<String, Object> calendar = mutableObjectMap(dashboard.get("calendar"));
        if (!"L1".equals(dashboard.get("module"))
                || !L1RegistrationCohortQuery.CONTRACT_VERSION.equals(dashboard.get("contractVersion"))
                || !query.granularity().equals(dashboard.get("granularity"))
                || !asOf.equals(dashboard.get("observationAsOf"))
                || !(dashboard.get("kpis") instanceof List<?> kpis) || kpis.size() != L1KpiAnalytics.KPI_IDS.size()
                || !"LEGACY".equals(calendar.get("track"))
                || !(calendar.get("versions") instanceof List<?> versions) || versions.isEmpty()) {
            throw new L1ExportDataException();
        }

        List<String> calendarVersions = new ArrayList<>();
        for (Object item : versions) {
            Map<String, Object> version = mutableObjectMap(item);
            if (!(version.get("effectiveDate") instanceof String effectiveDate)
                    || !(version.get("zoneId") instanceof String zoneId)) {
                throw new L1ExportDataException();
            }
            calendarVersions.add(effectiveDate + "=" + zoneId);
        }
        String versionText = String.join(" | ", calendarVersions);
        StringBuilder csv = new StringBuilder(csvRow(List.of(
                "kpiId", "name", "bucketKey", "startDate", "endDateExclusive", "registrationFrom",
                "registrationToExclusive", "selectedFrom", "selectedToExclusive", "observationAsOf",
                "calendarTrack", "calendarVersions", "partial", "value", "target", "unit", "numerator",
                "denominator", "sampleSize", "maturityStatus", "suppressed", "available", "unavailableReason")));
        List<L1RegistrationCohortQuery.Bucket> buckets = query.buckets();
        long rowCount = 0L;
        for (int index = 0; index < kpis.size(); index++) {
            Map<String, Object> kpi = mutableObjectMap(kpis.get(index));
            String kpiId = String.valueOf(L1KpiAnalytics.KPI_IDS.get(index));
            if (!kpiId.equals(kpi.get("kpiId"))
                    || !(kpi.get("name") instanceof String name) || name.isBlank()
                    || !(kpi.get("target") instanceof Number target) || !Double.isFinite(target.doubleValue())
                    || !(kpi.get("unit") instanceof String unit) || !List.of("%", "d").contains(unit)
                    || !(kpi.get("points") instanceof List<?> points) || points.size() != buckets.size()) {
                throw new L1ExportDataException();
            }
            for (int pointIndex = 0; pointIndex < points.size(); pointIndex++) {
                Map<String, Object> point = mutableObjectMap(points.get(pointIndex));
                requireRegistrationExportPoint(point, buckets.get(pointIndex), asOf);
                csv.append(csvRow(List.of(
                        kpiId, name, stringValue(point.get("bucketKey")), stringValue(point.get("startDate")),
                        stringValue(point.get("endDateExclusive")), stringValue(point.get("registrationFrom")),
                        stringValue(point.get("registrationToExclusive")), stringValue(point.get("selectedFrom")),
                        stringValue(point.get("selectedToExclusive")), asOf, "LEGACY", versionText,
                        stringValue(point.get("partial")), stringValue(point.get("value")), target.toString(), unit,
                        stringValue(point.get("numerator")), stringValue(point.get("denominator")),
                        stringValue(point.get("sampleSize")), stringValue(point.get("maturityStatus")),
                        stringValue(point.get("suppressed")), stringValue(point.get("available")),
                        stringValue(point.get("unavailableReason")))));
                rowCount++;
            }
        }
        return prepareReportSnapshot(csv.toString(), rowCount);
    }

    private void requireRegistrationExportPoint(
            Map<String, Object> point, L1RegistrationCohortQuery.Bucket bucket, String asOf) {
        Object value = point.get("value");
        if (!bucket.key().equals(point.get("bucketKey"))
                || !bucket.startDate().toString().equals(point.get("startDate"))
                || !bucket.endDateExclusive().toString().equals(point.get("endDateExclusive"))
                || !bucket.from().toString().equals(point.get("registrationFrom"))
                || !bucket.toExclusive().toString().equals(point.get("registrationToExclusive"))
                || !bucket.selectedFrom().toString().equals(point.get("selectedFrom"))
                || !bucket.selectedToExclusive().toString().equals(point.get("selectedToExclusive"))
                || !asOf.equals(point.get("observationAsOf"))
                || !Boolean.valueOf(bucket.partial()).equals(point.get("partial"))
                || !(point.get("maturityStatus") instanceof String)
                || !(point.get("suppressed") instanceof Boolean suppressed)
                || !(point.get("available") instanceof Boolean available)
                || (available ? suppressed || !(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                        : value != null || !(point.get("unavailableReason") instanceof String))) {
            throw new L1ExportDataException();
        }
        for (String key : List.of("cohortSize", "eligibleUsers", "sampleSize", "numerator", "denominator")) {
            Object count = point.get(key);
            if (count != null && (!available || !nonnegativeInteger(count))) {
                throw new L1ExportDataException();
            }
        }
    }

    private static final class L1ExportDataException extends RuntimeException {}

    private boolean nonnegativeInteger(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() >= 0 && number.doubleValue() == Math.rint(number.doubleValue());
    }

    private PreparedReportSnapshot prepareReportSnapshot(String csv, Long rowCount) {
        String value = csv == null ? "" : csv;
        return new PreparedReportSnapshot(
                value,
                rowCount == null ? 0L : rowCount,
                sha256(value),
                value.getBytes(StandardCharsets.UTF_8).length);
    }

    private PreparedReportSnapshot prepareClientDownloadsSnapshot(ClientDownloadsService.Result result) {
        StringBuilder csv = new StringBuilder(csvRow(List.of(
                "开始日期", "结束日期", "H5 点击 iOS", "H5 点击 Android", "H5 点击官网",
                "官网点击 iOS", "官网点击 Android", "官网点击 Web App", "首次打开 iOS", "首次打开 Android",
                "注册 iOS", "注册 Android", "注册 H5", "注册 App 端未知", "注册来源未知", "注册合计", "asOf", "备注")));
        for (var row : result.rows()) {
            var bucket = row.bucket();
            var h5 = bucket.h5Clicks();
            var website = bucket.websiteClicks();
            var firstOpens = bucket.firstOpens();
            var registrations = bucket.registrations();
            String remark = "";
            if ("UNAVAILABLE".equals(result.website().status())) remark = "官网数据读取失败";
            else if (website == null && result.since().websiteClicks() != null
                    && !row.to().isBefore(result.since().websiteClicks())) remark = "官网数据尚未同步";
            csv.append(csvRow(List.of(row.from().toString(), row.to().toString(),
                    h5 == null ? "" : Long.toString(h5.ios()),
                    h5 == null ? "" : Long.toString(h5.android()),
                    h5 == null ? "" : Long.toString(h5.official()),
                    website == null ? "" : Long.toString(website.ios()),
                    website == null ? "" : Long.toString(website.android()),
                    website == null ? "" : Long.toString(website.webApp()),
                    firstOpens == null ? "" : Long.toString(firstOpens.ios()),
                    firstOpens == null ? "" : Long.toString(firstOpens.android()),
                    Long.toString(registrations.ios()), Long.toString(registrations.android()),
                    Long.toString(registrations.h5()), Long.toString(registrations.appUnknown()),
                    Long.toString(registrations.unknown()), Long.toString(registrations.total()),
                    result.asOf(), remark)));
        }
        return prepareReportSnapshot(csv.toString(), (long) result.rows().size());
    }

    private String reportScope(BiReportCreateRequest request, L1ReportSelection l1Selection) {
        String base = trimOrDefault(request.timeRange(), "按需导出");
        if (l1Selection != null) {
            L1RegistrationCohortQuery query = l1Selection.grouped();
            if (query == null) return "L1 " + l1Selection.auditFields();
            // Scope is stored in VARCHAR(255). Custom dates can share one field.
            String window = "custom".equals(query.window()) ? query.from() + "/" + query.to() : query.window();
            return "L1 granularity=" + query.granularity() + " asOf=" + query.asOf()
                    + " window=" + window + " cohort=" + query.cohort() + " phase=" + query.phase()
                    + " locale=" + query.locale() + " ref=" + query.ref();
        }
        if (!"FUNNEL_COHORT".equals(normalizeReportType(request.exportType()))) {
            return base;
        }
        Map<String, Object> filters = l2FilterAudit(request);
        boolean hasSlice = filters.values().stream().anyMatch(value -> StringUtils.hasText(String.valueOf(value)));
        return hasSlice ? base + "；切片=" + filters : base + "；切片=全部";
    }

    private Map<String, Object> l2FilterAudit(BiReportCreateRequest request) {
        if (request == null || !"FUNNEL_COHORT".equals(normalizeReportType(request.exportType()))) {
            return Map.of();
        }
        return linked(
                "cohort", trimOrDefault(request.cohort(), ""),
                "phase", trimOrDefault(request.phase(), "").toUpperCase(Locale.ROOT),
                "locale", trimOrDefault(request.locale(), "").toLowerCase(Locale.ROOT),
                "ref", trimOrDefault(request.ref(), ""));
    }

    private String financeReportCsv() {
        StringBuilder csv = new StringBuilder(csvRow(List.of("分类", "财务事实", "当前值", "单位", "数据来源")));
        financeFactRows().forEach(row -> csv.append(csvRow(row)));
        return csv.toString();
    }

    private ApiResult<Map<String, Object>> validateFinanceDetailRequest(BiReportCreateRequest request) {
        FinanceDetailSelection selection = financeDetailSelection(request);
        if (selection == null) {
            return ApiResult.fail(400, "FINANCE_DETAIL_SCOPE_INVALID");
        }
        if (selection.fields().isEmpty()) {
            return ApiResult.fail(400, "FINANCE_DETAIL_FIELDS_INVALID");
        }
        String maskingPolicy = normalizeMaskingPolicy(request.maskPolicy());
        if ("DECRYPTED".equals(maskingPolicy)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "DECRYPTED_PII_EXPORT_BLOCKED");
        }
        return null;
    }

    private String financeDetailReportCsv(BiReportCreateRequest request, boolean masked) {
        FinanceDetailSelection selection = financeDetailSelection(request);
        if (selection == null) {
            throw new IllegalStateException("FINANCE_DETAIL_SCOPE_INVALID_AFTER_VALIDATION");
        }
        List<TreasuryLedgerBillView> rows = ledgerRepository.pageLedgerBills(
                null, null, null, null, null, selection.from(), selection.to(),
                FINANCE_DETAIL_ROW_CAP, 0);
        List<String> columns = masked ? selection.fields() : selection.fields().stream()
                .map(field -> "用户编码（脱敏）".equals(field) ? "用户编码" : field).toList();
        StringBuilder csv = new StringBuilder(csvRow(columns));
        for (TreasuryLedgerBillView row : rows) {
            List<String> values = selection.fields().stream()
                    .map(field -> financeDetailValue(field, row, masked))
                    .toList();
            csv.append(csvRow(values));
        }
        return csv.toString();
    }

    private String financeDetailValue(String field, TreasuryLedgerBillView row, boolean masked) {
        return safeFinanceCsvValue(switch (field) {
            case "交易时间" -> stringValue(row.createdAt());
            case "用户编码（脱敏）" -> masked ? maskFinanceUser(row.userNo(), row.userId()) : stringValue(row.userNo());
            case "业务编号" -> stringValue(row.bizNo());
            case "账单类型" -> stringValue(row.billType());
            case "资产" -> stringValue(row.asset());
            case "方向" -> stringValue(row.direction());
            case "金额" -> stringValue(row.amount());
            case "余额" -> stringValue(row.balanceAfter());
            case "状态" -> stringValue(row.status());
            default -> "";
        });
    }

    private String safeFinanceCsvValue(String value) {
        String text = trimOrDefault(value, "");
        return text.matches("^[=+\\-@].*") ? "'" + text : text;
    }

    private String maskFinanceUser(String userNo, Long userId) {
        String raw = StringUtils.hasText(userNo) ? userNo.trim()
                : userId == null ? "" : "U" + userId;
        return partiallyMaskUserCode(raw);
    }

    private String partiallyMaskUserCode(String raw) {
        if (raw.length() <= 4) return "***";
        return raw.substring(0, 2) + "***" + raw.substring(raw.length() - 2);
    }

    private FinanceDetailSelection financeDetailSelection(BiReportCreateRequest request) {
        if (request == null || !StringUtils.hasText(request.timeRange())
                || !StringUtils.hasText(request.fields())) {
            return null;
        }
        String[] dates = request.timeRange().trim().split("/", -1);
        if (dates.length != 2) return null;
        try {
            LocalDate from = LocalDate.parse(dates[0].trim());
            LocalDate inclusiveTo = LocalDate.parse(dates[1].trim());
            if (inclusiveTo.isBefore(from) || inclusiveTo.isAfter(from.plusYears(1))) return null;
            List<String> fields = Arrays.stream(request.fields().split("[,/，]"))
                    .map(String::trim)
                    .filter(StringUtils::hasText)
                    .distinct()
                    .toList();
            if (fields.isEmpty() || fields.stream().anyMatch(field -> !FINANCE_DETAIL_FIELDS.contains(field))) {
                return null;
            }
            return new FinanceDetailSelection(
                    ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(from),
                    ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(inclusiveTo.plusDays(1)),
                    fields);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private record PreparedReportSnapshot(
            String csv,
            long rowCount,
            String sha256,
            long sizeBytes) {
    }

    private record FinanceDetailSelection(
            LocalDateTime from,
            LocalDateTime to,
            List<String> fields) {
    }

    private List<List<String>> financeFactRows() {
        List<List<String>> rows = new ArrayList<>();
        ledgerLiveSummary().forEach((metric, value) -> rows.add(List.of(
                "钱包账单", financeFactLabel(metric), stringValue(value), "笔", "钱包流水")));

        Map<String, Object> finance = mutableObjectMap(financeAnalyticsFacade.currentFinanceSnapshot());
        Map<String, Object> snapshot = mutableObjectMap(finance.get("snapshot"));
        addFinanceSnapshotRow(rows, snapshot, "reserveUsd", "真实储备", "USD");
        addFinanceSnapshotRow(rows, snapshot, "liabilitiesUsd", "应付负债", "USD");
        addFinanceSnapshotRow(rows, snapshot, "coverageRatio", "兑付覆盖率", "%");
        addFinanceSnapshotRow(rows, snapshot, "redlinePct", "覆盖率红线", "%");
        addFinanceSnapshotRow(rows, snapshot, "netFlow24hUsd", "近 24 小时净资金流", "USD");
        addFinanceSnapshotRow(rows, snapshot, "queueBacklogCount", "待处理提现笔数", "笔");
        addFinanceSnapshotRow(rows, snapshot, "queueBacklogUsd", "待处理提现金额", "USD");
        addFinanceSnapshotRow(rows, snapshot, "avgRiskScore", "待处理提现平均风险分", "分");

        Object accounts = finance.get("accounts");
        if (accounts instanceof List<?> values) {
            for (Object value : values) {
                Map<String, Object> account = mutableObjectMap(value);
                if (!account.containsKey("key") || !account.containsKey("amount")) continue;
                rows.add(List.of(
                        "负债科目",
                        liabilityAccountLabel(stringValue(account.get("key"))),
                        stringValue(account.get("amount")),
                        "USD",
                        "负债账本"));
            }
        }

        Object maturity = finance.get("maturity7d");
        if (maturity instanceof List<?> values) {
            for (Object value : values) {
                Map<String, Object> item = mutableObjectMap(value);
                String day = stringValue(item.get("day"));
                if (item.containsKey("withdrawUsd")) {
                    rows.add(List.of("七日到期", day + " 提现到期", stringValue(item.get("withdrawUsd")), "USD", "到期排程"));
                }
                if (item.containsKey("interestUsd")) {
                    rows.add(List.of("七日到期", day + " 质押奖励到期", stringValue(item.get("interestUsd")), "USD", "到期排程"));
                }
            }
        }
        return rows;
    }

    private String operationsReportCsv(BiReportView report) {
        L4ExportSelection selection = l4Selection(report == null ? null : report.cycle());
        StringBuilder csv = new StringBuilder(csvRow(List.of("分类", "周期/阶段", "运营指标", "值", "单位", "数据来源")));
        operationsFactRows(selection).forEach(row -> csv.append(csvRow(row)));
        return csv.toString();
    }

    private String networkTreeReportCsv(BiReportView report) {
        Map<String, String> selection = new LinkedHashMap<>();
        String raw = report == null ? null : report.scope();
        if (raw != null) {
            Arrays.stream(raw.split(";"))
                    .map(part -> part.split("=", 2))
                    .filter(parts -> parts.length == 2)
                    .forEach(parts -> selection.put(parts[0].trim().toLowerCase(Locale.ROOT), parts[1].trim()));
        }
        String period = normalizeNetworkTreePeriod(selection.get("period"));
        if (period == null) period = "week";
        int depth;
        try {
            depth = Integer.parseInt(trimOrDefault(selection.get("depth"), "3"));
        } catch (NumberFormatException ignored) {
            depth = 3;
        }
        return networkTreeCsv(reportRepository.networkTreeRows(period, Math.max(1, Math.min(10, depth)), NETWORK_TREE_ROW_CAP),
                report == null || !report.hasCompleteSnapshotPolicy());
    }

    private List<String> networkTreeColumns(boolean masked) {
        String suffix = masked ? "（部分脱敏）" : "";
        return List.of("成员用户编码" + suffix, "根节点用户编码" + suffix, "关系深度", "V-Rank", "关系表累计量 USDT", "加入时间");
    }

    private String networkTreeCsv(List<Map<String, Object>> rows, boolean masked) {
        StringBuilder csv = new StringBuilder(csvRow(networkTreeColumns(masked)));
        for (Map<String, Object> row : rows) {
            String member = stringValue(row.get("memberUserNo"));
            String root = stringValue(row.get("rootUserNo"));
            csv.append(csvRow(List.of(
                    safeNetworkCsvValue(masked ? partiallyMaskUserCode(member) : member),
                    safeNetworkCsvValue(masked ? partiallyMaskUserCode(root) : root),
                    safeNetworkCsvValue(row.get("treeDepth")),
                    safeNetworkCsvValue(row.get("vRank")),
                    safeNetworkCsvValue(row.get("teamVolumeUsdt")),
                    safeNetworkCsvValue(row.get("joinedAt")))));
        }
        return csv.toString();
    }

    private String safeNetworkCsvValue(Object value) {
        String text = stringValue(value);
        return text.matches("^[=+\\-@].*") ? "'" + text : text;
    }

    private List<List<String>> operationsFactRows(L4ExportSelection selection) {
        Map<String, Object> dashboard = reportRepository.operationsDashboard(
                selection.period(), selection.phase(), selection.from(), selection.to());
        String slice = stringValue(mutableObjectMap(dashboard.get("period")).get("label"))
                + " / " + stringValue(dashboard.get("phaseFilter"));
        List<List<String>> rows = new ArrayList<>();
        Map<String, Object> device = mutableObjectMap(dashboard.get("device"));
        Map<String, Object> tasks = mutableObjectMap(dashboard.get("tasks"));
        Map<String, Object> network = mutableObjectMap(dashboard.get("network"));
        appendOperationsSummary(rows, slice, "设备", mutableObjectMap(device.get("summary")), Map.of(
                "activeDevices", "当前活跃设备", "periodPurchasedDevices", "期间设备购置数",
                "periodRetiredDevices", "期间设备退役数", "periodLockedDevices", "期间设备锁定数",
                "periodFirstYieldDevices", "期间完成首次产出设备", "dailyYieldUsdt", "期间产出 USDT",
                "dailyYieldNex", "期间产出 UVT", "degradationLossUsdt", "衰减影响 USDT"), "设备与产出事件");
        appendOperationsSummary(rows, slice, "任务", mutableObjectMap(tasks.get("summary")), Map.of(
                "dispatched", "任务分配量", "completed", "任务完成量", "acceptanceRate", "任务承接率",
                "queueSaturation", "队列饱和度", "checkinActive", "签到活跃人数"), "任务与签到事件");
        appendOperationsSummary(rows, slice, "网络", mutableObjectMap(network.get("summary")), Map.of(
                "directRefs", "直接邀请用户数（去重）", "commissionEvents", "奖励事件数",
                "commissionPaidUsdt", "奖励发放 USDT", "teamGmvUsdt", "团队 GMV USDT",
                "promotionRate", "L4→L5 推广率", "commissionTriggerRate", "团队奖励触发率"), "团队事件");
        Object phaseRows = dashboard.get("phaseEffect");
        if (phaseRows instanceof List<?> values) {
            for (Object value : values) {
                Map<String, Object> phase = mutableObjectMap(value);
                String phaseCode = stringValue(phase.get("phase"));
                appendOperationsFact(rows, slice, "运营阶段", phaseCode + " 活跃人数", phase.get("activeUsers"), "人", "运营阶段事件");
                appendOperationsFact(rows, slice, "运营阶段", phaseCode + " 留存率", phase.get("retentionRate"), "%", "运营阶段事件");
                appendOperationsFact(rows, slice, "运营阶段", phaseCode + " 转化率", phase.get("conversionRate"), "%", "运营阶段事件");
                appendOperationsFact(rows, slice, "运营阶段", phaseCode + " 产出", phase.get("yieldUsdt"), "USDT", "运营阶段事件");
            }
        }
        return rows;
    }

    private void appendOperationsSummary(List<List<String>> rows, String slice, String category,
                                         Map<String, Object> summary, Map<String, String> labels, String source) {
        labels.forEach((key, label) -> appendOperationsFact(rows, slice, category, label, summary.get(key),
                key.toLowerCase(Locale.ROOT).contains("rate") || key.toLowerCase(Locale.ROOT).contains("saturation") ? "%"
                        : key.toLowerCase(Locale.ROOT).contains("usdt") ? "USDT"
                        : key.toLowerCase(Locale.ROOT).contains("nex") ? "UVT" : "条",
                source));
    }

    private void appendOperationsFact(List<List<String>> rows, String slice, String category,
                                      String label, Object raw, String unit, String source) {
        if (!(raw instanceof Number number) || !Double.isFinite(number.doubleValue())) return;
        rows.add(List.of(category, slice, label, stringValue(raw), unit, source));
    }

    private L4ExportSelection l4Selection(String raw) {
        Map<String, String> values = new LinkedHashMap<>();
        if (raw != null) {
            Arrays.stream(raw.split(";"))
                    .map(part -> part.split("=", 2))
                    .filter(parts -> parts.length == 2)
                    .forEach(parts -> values.put(parts[0].trim().toLowerCase(Locale.ROOT), parts[1].trim()));
        }
        return new L4ExportSelection(
                trimOrDefault(values.get("period"), "week"),
                trimOrDefault(values.get("phase"), "ALL"),
                values.get("from"),
                values.get("to"));
    }

    private record L4ExportSelection(String period, String phase, String from, String to) { }

    private L4QuerySelection l4QuerySelection(String period, String phase, String from, String to) {
        String normalizedPeriod = trimOrDefault(period, "week").toLowerCase(Locale.ROOT);
        String normalizedPhase = trimOrDefault(phase, "ALL").toUpperCase(Locale.ROOT);
        String normalizedFrom = trimOrDefault(from, "");
        String normalizedTo = trimOrDefault(to, "");
        if (!Set.of("day", "week", "month", "custom").contains(normalizedPeriod)) {
            return new L4QuerySelection(normalizedPeriod, normalizedPhase, null, null, "L4_PERIOD_INVALID");
        }
        if (!"ALL".equals(normalizedPhase) && !normalizedPhase.matches("^P[1-6]$")) {
            return new L4QuerySelection(normalizedPeriod, normalizedPhase, null, null, "L4_PHASE_INVALID");
        }
        if (!"custom".equals(normalizedPeriod)) {
            if (StringUtils.hasText(normalizedFrom) || StringUtils.hasText(normalizedTo)) {
                return new L4QuerySelection(normalizedPeriod, normalizedPhase, null, null, "L4_RANGE_NOT_SUPPORTED");
            }
            return new L4QuerySelection(normalizedPeriod, normalizedPhase, null, null, null);
        }
        try {
            LocalDate start = LocalDate.parse(normalizedFrom);
            LocalDate end = LocalDate.parse(normalizedTo);
            LocalDate businessToday = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(java.time.Instant.now());
            if (start.isAfter(end) || end.isAfter(businessToday)
                    || java.time.temporal.ChronoUnit.DAYS.between(start, end) > 399) {
                return new L4QuerySelection(
                        normalizedPeriod, normalizedPhase, normalizedFrom, normalizedTo, "L4_CUSTOM_RANGE_INVALID");
            }
            return new L4QuerySelection(normalizedPeriod, normalizedPhase, normalizedFrom, normalizedTo, null);
        } catch (RuntimeException invalid) {
            return new L4QuerySelection(
                    normalizedPeriod, normalizedPhase, normalizedFrom, normalizedTo, "L4_CUSTOM_RANGE_INVALID");
        }
    }

    private record L4QuerySelection(
            String period,
            String phase,
            String from,
            String to,
            String error) {
    }

    private void addFinanceSnapshotRow(List<List<String>> rows, Map<String, Object> snapshot,
                                       String key, String label, String unit) {
        if (snapshot.containsKey(key)) {
            rows.add(List.of("资金池概览", label, stringValue(snapshot.get(key)), unit, "资金池总账"));
        }
    }

    private String liabilityAccountLabel(String key) {
        return switch (key) {
            case "balance" -> "可提现余额";
            case "stake_principal" -> "质押锁定金额";
            case "stake_interest" -> "质押应计奖励";
            case "nex_payable" -> "UVT 应付款";
            case "withdraw_queue" -> "提现队列";
            case "commission_cooling" -> "奖励冷却期余额";
            case "pending_withdraw" -> "钱包待提现金额";
            default -> "其他负债";
        };
    }

    private String metadataReportCsv(BiReportView report) {
        return csvRow(List.of("report_id", "name", "type", "cycle", "format", "scope", "fields", "row_count", "ledger_bill_count", "contains_pii", "masking_policy", "status"))
                + csvRow(List.of(
                        report.reportId(),
                        report.name(),
                        report.type(),
                        report.cycle(),
                        report.format(),
                        report.scope(),
                        report.fields(),
                        String.valueOf(report.rowCount()),
                        String.valueOf(ledgerRepository.countLedgerBills(null, null, null)),
                        String.valueOf(Boolean.TRUE.equals(report.containsPii())),
                        report.maskingPolicy(),
                        report.status()));
    }

    private String kpiFactLabel(String key) {
        return switch (key) {
            case "users" -> "注册用户";
            case "orders" -> "订单记录";
            case "withdrawals" -> "提现申请";
            case "exchanges" -> "兑换记录";
            case "stakingPositions" -> "质押持仓";
            case "walletLedgerRows" -> "钱包流水";
            case "supportTickets" -> "客服工单";
            case "auditLogs" -> "操作记录";
            default -> "其他业务指标";
        };
    }

    private String financeFactLabel(String key) {
        return switch (key) {
            case "totalBills" -> "钱包账单总数";
            case "earningBills" -> "收益账单";
            case "teamCommissionBills" -> "团队奖励账单";
            case "genesisDividendBills" -> "创世节点收益账单";
            case "refundBills" -> "退款账单";
            default -> "其他财务事实";
        };
    }

    private String lifecycleStageLabel(String key) {
        return switch (key) {
            case "registered" -> "已注册";
            case "profileCompleted" -> "已完善资料";
            case "ordered" -> "订单记录";
            case "walletActivity" -> "钱包活动";
            default -> StringUtils.hasText(key) ? key : "其他阶段";
        };
    }

    private String businessSourceLabel(String source) {
        return switch (source) {
            case "nx_user" -> "用户主数据";
            case "nx_user_profile" -> "用户资料";
            case "nx_order", "nx_order/nx_admin_device_order" -> "订单主数据"; // old label kept for stored snapshots
            case "nx_wallet_ledger/nx_wallet_bill" -> "钱包活动记录";
            default -> "业务统计";
        };
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private Map<String, Object> ledgerLiveSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalBills", ledgerRepository.countLedgerBills(null, null, null));
        summary.put("earningBills", ledgerRepository.countLedgerBills("EARNING", null, null));
        summary.put("teamCommissionBills", ledgerRepository.countLedgerBills("TEAM_COMMISSION", null, null));
        summary.put("genesisDividendBills",
                ledgerRepository.countLedgerBills("GENESIS_DIVIDEND", null, null)
                        + ledgerRepository.countLedgerBills("GENESIS_EMISSION", null, null));
        summary.put("refundBills", ledgerRepository.countLedgerBills("REFUND", null, null));
        return summary;
    }

    private List<Object> appendSources(Object rawSources, String source) {
        List<Object> sources = new ArrayList<>();
        if (rawSources instanceof List<?> values) {
            sources.addAll(values);
        }
        if (!sources.contains(source)) {
            sources.add(source);
        }
        return sources;
    }

    private String currentActorUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object details = authentication.getDetails();
        if (details instanceof Map<?, ?> values) {
            Object username = values.get("username");
            if (username instanceof String text && StringUtils.hasText(text)) {
                return text.trim();
            }
        }
        Object principal = authentication.getPrincipal();
        String username = principal == null ? "" : String.valueOf(principal);
        return "anonymousUser".equals(username) ? null : username;
    }

    private String nextStatus(BiReportView report, String action) {
        String current = normalizeText(report.status());
        return switch (action) {
            case "GENERATE", "RERUN" -> "READY";
            case "DOWNLOAD" -> "READY".equals(current) ? "READY" : null;
            default -> null;
        };
    }

    private List<Map<String, Object>> maskingRules() {
        return List.of(
                mask("phone", "PII", "hash", "decryption blocked in active API"),
                mask("cardToken", "PII", "last4", "strong confirm required for export"),
                mask("billAmount", "funds", "plain", "batch export requires reason"));
    }

    private List<Map<String, Object>> exportSafetyParams() {
        return List.of(
                linked("k", "汇总数据导出", "v", "关键指标 / 漏斗 / 财务 / 运营", "fixed", true,
                        "s", "导出创建时的汇总数据，之后不再变化"),
                linked("k", "当前披露快照", "v", "按适用地区当前生效的披露版本生成", "fixed", true,
                        "s", "只包含七个章节的完整性、确认进度和汇总指标，不含单个用户明细"),
                linked("k", "账单明细", "v", "8 类敏感字段强制脱敏", "fixed", true,
                        "s", "导出敏感财务明细要填写 8–200 字用途，最多 10 万行，并记入操作记录"),
                linked("k", "单任务行数上限", "v", "用户名单 5,000 行；财务资金明细、团队树、账单各 100,000 行", "fixed", true,
                        "s", "用户名单最多取前 5,000 行。其余三类超过上限时请缩小范围。"),
                linked("k", "下载链接有效期", "v", "24 小时", "fixed", true,
                        "s", "过期后链接失效"),
                linked("k", "敏感数据明文导出", "v", "始终禁止", "fixed", true,
                        "s", "后台不提供解密导出，也不能导出原始敏感数据"));
    }

    private List<Map<String, Object>> l5MaskRules() {
        return List.of(
                linked("f", "手机号", "cat", "隐私信息", "catTone", "bad", "rule", "masked",
                        "ruleNote", "汇总数据不含这个字段", "dec", "不允许", "appr", "系统禁止"),
                linked("f", "卡 Token", "cat", "隐私信息", "catTone", "bad", "rule", "partial",
                        "ruleNote", "只显示后 4 位", "dec", "不允许", "appr", "系统禁止"),
                linked("f", "地址 / 证件", "cat", "隐私信息", "catTone", "bad", "rule", "masked",
                        "ruleNote", "汇总数据不含这个字段", "dec", "不允许", "appr", "系统禁止"),
                linked("f", "聚合金额", "cat", "资金", "catTone", "warn", "rule", "partial",
                        "ruleNote", "只输出汇总值，不含账户明细", "dec", "不适用", "appr", "创建时填写理由并记录"));
    }

    private Map<String, Object> mask(String field, String className, String policy, String note) {
        return Map.of("field", field, "class", className, "policy", policy, "note", note);
    }

    private Map<String, Object> template(String key, String name, String cycle, String fields) {
        return Map.of("key", key, "name", name, "cycle", cycle, "fields", fields);
    }

    private Map<String, Object> currentPhase() {
        GrowthRhythmSnapshot rhythm = growthRhythmFacade.snapshot();
        return linked(
                "code", rhythm.currentPhase(),
                "name", phaseName(rhythm.currentPhase()),
                "index", phaseIndex(rhythm.currentPhase()),
                "month", rhythm.currentMonth(),
                "total", rhythm.totalMonths(),
                "phaseProgressPct", rhythm.phaseProgressPct(),
                "sourceDomain", "H1",
                "focus", phaseFocus(rhythm.currentPhase()));
    }

    private List<Map<String, Object>> phases() {
        return List.of(
                phase("P1", "拉新"),
                phase("P2", "激活"),
                phase("P3", "扩张"),
                phase("P4", "深化"),
                phase("P5", "收紧"),
                phase("P6", "软退场"));
    }

    private Map<String, Object> phase(String code, String name) {
        return Map.of("code", code, "name", name);
    }

    private int phaseIndex(String code) {
        return switch (normalizeText(code)) {
            case "P1" -> 0;
            case "P2" -> 1;
            case "P3" -> 2;
            case "P4" -> 3;
            case "P5" -> 4;
            case "P6" -> 5;
            default -> 0;
        };
    }

    private String phaseName(String code) {
        return switch (normalizeText(code)) {
            case "P1" -> "拉新期";
            case "P2" -> "激活期";
            case "P3" -> "扩张期";
            case "P4" -> "深化期";
            case "P5" -> "收紧期";
            case "P6" -> "软退场期";
            default -> "未定义阶段";
        };
    }

    private String phaseFocus(String code) {
        return switch (normalizeText(code)) {
            case "P1" -> "重心:获客、注册和首笔收益体验";
            case "P2" -> "重心:激活和首购转化";
            case "P3" -> "重心:拉新和首购转化,放宽试用,谨慎增加资金流出";
            case "P4" -> "重心:锁定计划、留存和任务节奏稳定";
            case "P5" -> "重心:收紧奖励、控制提现和奖励流出";
            case "P6" -> "重心:平稳退出、报表归档和收紧风险缺口";
            default -> "重心:等待设置运营阶段";
        };
    }

    private Map<String, Object> linked(Object... pairs) {
        Map<String, Object> response = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            response.put((String) pairs[i], pairs[i + 1]);
        }
        return response;
    }

    private String csvRow(List<String> values) {
        return values.stream()
                .map(this::csvCell)
                .reduce((left, right) -> left + "," + right)
                .orElse("")
                + "\n";
    }

    private String csvCell(String value) {
        String text = value == null ? "" : value.replace("\r", " ").replace("\n", " ");
        String stripped = text.stripLeading();
        if (!stripped.isEmpty() && "=+-@".indexOf(stripped.charAt(0)) >= 0) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        try {
            a2RuntimePolicy.validateReason(reason);
        } catch (ffdd.opsconsole.shared.exception.BizException ex) {
            return ApiResult.fail(ex.getCode(), ex.getCode() == 422 ? "REASON_LENGTH_INVALID" : ex.getMessage());
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireNetworkTreeCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason)) {
            return ApiResult.fail(400, OpsErrorCode.REASON_REQUIRED.name());
        }
        String normalized = reason.trim();
        int length = normalized.codePointCount(0, normalized.length());
        if (length < 8 || length > 200) {
            return ApiResult.fail(400, "REASON_LENGTH_INVALID");
        }
        return null;
    }

    private ApiResult<Map<String, Object>> validateReportCreateRequest(BiReportCreateRequest request) {
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_REPORT_REQUIRED_FIELD_MISSING");
        }
        boolean financeDetail = "FINANCE_AGG".equals(normalizeReportType(request.exportType()))
                && containsSensitiveFields(request);
        if (!StringUtils.hasText(request.exportType())
                || !StringUtils.hasText(request.timeRange())
                || !StringUtils.hasText(request.fields())
                || !StringUtils.hasText(request.piiLevel())
                || (!financeDetail && !StringUtils.hasText(request.maskPolicy()))
                || !StringUtils.hasText(request.recipient())
                || !StringUtils.hasText(request.ticket())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_REPORT_REQUIRED_FIELD_MISSING");
        }
        boolean groupedL1 = hasRegistrationCohortParameters(request)
                && "KPI_SERIES".equals(normalizeReportType(request.exportType()));
        if (exceeds(request.exportType(), 128)
                || exceeds(request.timeRange(), 64)
                || exceeds(request.fields(), 255)
                || exceeds(request.piiLevel(), 64)
                || exceeds(request.maskPolicy(), 64)
                || exceeds(request.recipient(), 128)
                || exceeds(request.ticket(), 220)
                || (!groupedL1 && (exceeds(request.cohort(), 10)
                        || exceeds(request.phase(), 8)
                        || exceeds(request.locale(), 32)
                        || exceeds(request.ref(), 96)))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BI_REPORT_FIELD_LENGTH_INVALID");
        }
        return null;
    }

    private boolean exceeds(String value, int maxLength) {
        return value != null && value.trim().length() > maxLength;
    }

    private Long parseAdminIdFromContext() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getPrincipal() == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(authentication.getPrincipal()));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String normalizeAction(String action) {
        String normalized = normalizeText(action);
        if (!ACTIONS.contains(normalized)) {
            return null;
        }
        return normalized;
    }

    private int normalizePageNum(Integer pageNum) {
        int value = pageNum == null ? 1 : pageNum;
        if (value < 1) {
            return 1;
        }
        return Math.min(value, 10_000);
    }

    private int normalizePageSize(Integer pageSize, Integer legacyLimit) {
        int value = pageSize != null ? pageSize : (legacyLimit == null ? 20 : legacyLimit);
        if (value < 1) {
            return 20;
        }
        return Math.min(value, 100);
    }

    private List<String> normalizeStatuses(String status) {
        if (!StringUtils.hasText(status)) {
            return List.of();
        }
        String normalized = normalizeText(status);
        if ("ALL".equals(normalized)) {
            return List.of();
        }
        return Arrays.stream(normalized.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
    }

    private String normalizeReportType(String reportName) {
        String text = reportName == null ? "" : reportName.trim();
        String upper = text.toUpperCase(Locale.ROOT);
        if ("CLIENT_DOWNLOADS".equals(upper)) {
            return "CLIENT_DOWNLOADS";
        }
        if (text.contains("监管") || upper.contains("REGULATORY")) {
            return "REGULATORY";
        }
        if (text.contains("账单") || upper.contains("BILL")) {
            return "BILL_CSV";
        }
        if (text.contains("团队") || upper.contains("NETWORK")) {
            return "NETWORK_TREE";
        }
        if (text.contains("漏斗") || upper.contains("FUNNEL")) {
            return "FUNNEL_COHORT";
        }
        if (text.contains("财务") || upper.contains("FINANCE")) {
            return "FINANCE_AGG";
        }
        if (text.contains("运营") || upper.contains("OPERATIONS")) {
            return "OPERATIONS_AGG";
        }
        if (upper.contains("KPI")) {
            return "KPI_SERIES";
        }
        return "ON_DEMAND";
    }

    private String createReportPermission(String reportType, boolean containsPii) {
        return switch (normalizeText(reportType)) {
            case "KPI_SERIES" -> "bi_l1_write";
            case "FUNNEL_COHORT" -> "bi_l2_write";
            case "FINANCE_AGG" -> containsPii ? "bi_l3_export_detail" : "bi_l3_write";
            case "OPERATIONS_AGG" -> "bi_l4_write";
            case "CLIENT_DOWNLOADS" -> "bi_l7_write";
            case "REGULATORY" -> "bi_l5_regulatory_generate";
            case "NETWORK_TREE" -> "bi_l4_export_tree";
            default -> "bi_l5_write";
        };
    }

    private String reportAccessPermission(BiReportView report) {
        return createReportPermission(report.type(), Boolean.TRUE.equals(report.containsPii()));
    }

    private boolean isSupportedAggregateReport(BiReportView report) {
        return report != null && AGGREGATE_EXPORT_TYPES.contains(normalizeText(report.type()));
    }

    private boolean isDownloadableReport(BiReportView report) {
        return report != null && DOWNLOADABLE_REPORT_TYPES.contains(normalizeText(report.type()));
    }

    private <T> ApiResult<T> requireReportAccess(BiReportView report) {
        Long adminId = parseAdminIdFromContext();
        if (adminId == null) return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
        if (!permissionCache.getPermissionCodes(adminId).contains(reportAccessPermission(report))) {
            return ApiResult.fail(403, "PERMISSION_DENIED");
        }
        if (report.hasCompleteSnapshotPolicy()) exportMaskingAuthorization.requireComplete();
        return null;
    }

    private String normalizeMaskingPolicy(String value) {
        String text = value == null ? "" : value.trim();
        String upper = text.toUpperCase(Locale.ROOT);
        if ("解密".equals(text) || text.contains("解密导出") || text.contains("明文") || upper.contains("DECRYPTED") || upper.contains("RAW")) {
            return "DECRYPTED";
        }
        if (text.contains("部分") || text.contains("后 4") || text.contains("后4") || upper.contains("PARTIAL")) {
            return "PARTIAL";
        }
        return "MASKED";
    }

    private boolean containsSensitiveFields(BiReportCreateRequest request) {
        String piiLevel = trimOrDefault(request.piiLevel(), "");
        String normalizedLevel = piiLevel.toUpperCase(Locale.ROOT);
        String compactLevel = normalizedLevel.replaceAll("\\s+", "").replace("_", "").replace("-", "");
        boolean explicitlyNonSensitive = "NONE".equals(compactLevel)
                || "NOPII".equals(compactLevel)
                || piiLevel.contains("无 PII")
                || piiLevel.contains("无PII")
                || piiLevel.contains("不含 PII")
                || piiLevel.contains("不含PII")
                || piiLevel.contains("无敏感");
        if (explicitlyNonSensitive) {
            return containsIdentityField(request.fields());
        }
        if (normalizedLevel.contains("PII") || piiLevel.contains("敏感")) {
            return true;
        }
        return containsIdentityField(piiLevel + " " + request.fields() + " " + request.maskPolicy());
    }

    private boolean containsIdentityField(String raw) {
        String text = trimOrDefault(raw, "").toLowerCase(Locale.ROOT);
        return text.contains("pii")
                || text.contains("userid")
                || text.contains("user_id")
                || text.contains("用户编码")
                || text.contains("用户id")
                || text.contains("用户 id")
                || text.contains("phone")
                || text.contains("card")
                || text.contains("passport")
                || text.contains("email")
                || text.contains("address")
                || text.contains("手机")
                || text.contains("手机号")
                || text.contains("证件")
                || text.contains("身份证")
                || text.contains("护照")
                || text.contains("邮箱")
                || text.contains("卡 token")
                || text.contains("地址");
    }

    private long estimateRowCount(BiReportCreateRequest request) {
        String reportType = normalizeReportType(request.exportType());
        if ("KPI_SERIES".equals(reportType)) {
            return dashboardRowCount("L1", "kpis", "totals");
        }
        if ("FUNNEL_COHORT".equals(reportType)) {
            Map<String, Object> dashboard = l2ExportDashboard(request);
            long funnelRows = dashboard.get("funnel") instanceof List<?> rows
                    ? rows.size()
                    : dashboard.get("stages") instanceof List<?> rows ? rows.size() : 0L;
            long cohortRows = dashboard.get("cohorts") instanceof List<?> rows ? rows.size() : 0L;
            return funnelRows + cohortRows;
        }
        if ("FINANCE_AGG".equals(reportType)) {
            if (containsSensitiveFields(request)) {
                FinanceDetailSelection selection = financeDetailSelection(request);
                return selection == null ? 0L : ledgerRepository.countLedgerBills(
                        null, null, null, null, null, selection.from(), selection.to());
            }
            return financeFactRows().size();
        }
        if ("OPERATIONS_AGG".equals(reportType)) {
            return operationsFactRows(l4Selection(request.timeRange())).size();
        }
        String text = trimOrDefault(request.timeRange(), "") + " " + trimOrDefault(request.fields(), "");
        if (text.contains("全量")) {
            return 1_000_000L;
        }
        if ("REGULATORY".equals(reportType)) {
            return 12_000L;
        }
        if (text.contains("聚合")) {
            return 1_000L;
        }
        return 0L;
    }

    private long dashboardRowCount(String moduleCode, String primaryListKey, String fallbackMapOrListKey) {
        Map<String, Object> dashboard = reportRepository.dashboard(moduleCode);
        Object primary = dashboard.get(primaryListKey);
        if (primary instanceof List<?> rows && !rows.isEmpty()) {
            return rows.size();
        }
        Object fallback = dashboard.get(fallbackMapOrListKey);
        if (fallback instanceof List<?> rows) {
            return rows.size();
        }
        if (fallback instanceof Map<?, ?> values) {
            return values.size();
        }
        return 0L;
    }

    private String trimOrDefault(String value, String defaultValue) {
        return StringUtils.hasText(value) ? value.trim() : defaultValue;
    }

    private Map<String, Object> mutableObjectMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private String normalizeText(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private String normalizeNetworkTreePeriod(String period) {
        String value = period == null ? "week" : period.trim().toLowerCase(Locale.ROOT);
        return Set.of("day", "week", "month").contains(value) ? value : null;
    }

    private String normalizeHeatmapWindow(String window) {
        String value = window == null ? "" : window.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "24h", "30d" -> value;
            default -> "7d";
        };
    }

    private void auditResource(String action, String resourceType, String resourceId, String operator, String riskLevel, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(actorUsername(operator))
                .result("SUCCESS")
                .riskLevel(riskLevel)
                .detail(detail)
                .build());
    }

    private void audit(String action, BiReportView report, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("BI_REPORT")
                .resourceId(report.reportId())
                .bizNo(report.reportId())
                .actorType("ADMIN")
                .actorUsername(actorUsername(operator))
                .result("SUCCESS")
                .riskLevel(Boolean.TRUE.equals(report.containsPii()) ? "HIGH" : "MEDIUM")
                .detail(detail)
                .build());
    }

    private String actorUsername(String fallback) {
        String resolved = AdminActorResolver.resolve(fallback);
        return StringUtils.hasText(resolved) ? resolved.trim() : "system";
    }

    private String reportRequestHash(BiReportCreateRequest request, L1RegistrationCohortQuery query) {
        return reportRequestHash(request, query, trimOrDefault(request.maskPolicy(), ""), "");
    }

    private String financeDetailRequestHash(BiReportCreateRequest request, String idempotencyKey, boolean masked) {
        if (!masked) return reportRequestHash(request, null, "NONE", "\u001fB186:NONE");
        String hash = reportRequestHash(request, null, "MASKED", "");
        String retained = idempotencyService.retainedRequestHash("L_BI_REPORT_CREATE", idempotencyKey);
        // The previous digest hashed the raw maskPolicy, including blank or the legacy NONE alias.
        if (retained != null && !retained.equals(hash)
                && (retained.equals(reportRequestHash(request, null))
                || retained.equals(reportRequestHash(request, null, "", ""))
                || retained.equals(reportRequestHash(request, null, "NONE", "")))) return retained;
        return hash;
    }

    private String reportRequestHash(
            BiReportCreateRequest request, L1RegistrationCohortQuery query, String maskPolicy, String modeSuffix) {
        String canonical = String.join("\u001f",
                trimOrDefault(request.reason(), ""),
                trimOrDefault(request.exportType(), ""),
                trimOrDefault(request.timeRange(), ""),
                trimOrDefault(request.fields(), ""),
                trimOrDefault(request.piiLevel(), ""),
                maskPolicy,
                trimOrDefault(request.recipient(), ""),
                trimOrDefault(request.ticket(), ""),
                trimOrDefault(request.cohort(), ""),
                trimOrDefault(request.phase(), ""),
                trimOrDefault(request.locale(), ""),
                trimOrDefault(request.ref(), ""),
                trimOrDefault(currentActorUsername(), ""));
        // Preserve existing idempotency receipts for clients that do not send the new L1 window fields.
        if (StringUtils.hasText(request.window()) || StringUtils.hasText(request.from()) || StringUtils.hasText(request.to())) {
            canonical += "\u001f" + String.join("\u001f", trimOrDefault(request.window(), ""),
                    trimOrDefault(request.from(), ""), trimOrDefault(request.to(), ""));
        }
        if (query != null) {
            canonical += "\u001f" + L1RegistrationCohortQuery.CONTRACT_VERSION
                    + "\u001f" + query.granularity() + "\u001f" + query.asOf();
        }
        return sha256(canonical + modeSuffix);
    }

    private String reportActionRequestHash(String reportId, String action, BiReportActionRequest request) {
        return sha256(String.join("\u001f",
                trimOrDefault(reportId, ""),
                trimOrDefault(action, ""),
                trimOrDefault(request.reason(), ""),
                String.valueOf(Boolean.TRUE.equals(request.includeSensitive())),
                String.valueOf(Boolean.TRUE.equals(request.includeDecrypted())),
                trimOrDefault(currentActorUsername(), "")));
    }

    private String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

}
