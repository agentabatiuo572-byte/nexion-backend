package ffdd.opsconsole.bi.web;


import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.bi.application.ClientDownloadsService;
import ffdd.opsconsole.bi.application.OpsBiService;
import ffdd.opsconsole.bi.domain.BiReportStreamDownload;
import ffdd.opsconsole.bi.domain.BiReportPage;
import ffdd.opsconsole.bi.dto.BiDashboardValueRequest;
import ffdd.opsconsole.bi.dto.BiRegulatoryTemplateRequest;
import ffdd.opsconsole.bi.dto.BiReportActionRequest;
import ffdd.opsconsole.bi.dto.BiReportCreateRequest;
import ffdd.opsconsole.bi.dto.BiReportQueryRequest;
import ffdd.opsconsole.common.api.OpsAdminApi;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/bi")
@RequiredArgsConstructor
public class OpsBiController {
    private final OpsBiService biService;
    private final ObjectMapper objectMapper;

    @GetMapping("/overview")
    @PreAuthorize("hasAnyAuthority('bi_l1_read','bi_l2_read','bi_l3_read','bi_l4_read','bi_l5_read','bi_l6_read')")
    public ApiResult<Map<String, Object>> overview() {
        return biService.overview();
    }

    @GetMapping("/kpi/overview")
    @PreAuthorize("hasAuthority('bi_l1_read')")
    public ApiResult<Map<String, Object>> kpiOverview() {
        return biService.kpiOverview();
    }

    @GetMapping("/kpi")
    @PreAuthorize("hasAuthority('bi_l1_read')")
    public ApiResult<Map<String, Object>> kpi(
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref,
            @RequestParam(value = "granularity", required = false) String granularity,
            @RequestParam(value = "asOf", required = false) String asOf) {
        if (granularity != null || asOf != null) {
            return biService.registrationKpis(null, null, window, from, to, cohort, phase, locale, ref, granularity, asOf);
        }
        return biService.kpiOverview(l1Window(window, from, to), cohort, phase, locale, ref);
    }

    @GetMapping("/kpi/{kpiId}/drilldown")
    @PreAuthorize("hasAuthority('bi_l1_read')")
    public ApiResult<Map<String, Object>> kpiDrilldown(
            @PathVariable int kpiId,
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref,
            @RequestParam(value = "granularity", required = false) String granularity,
            @RequestParam(value = "asOf", required = false) String asOf,
            @RequestParam(value = "bucketKey", required = false) String bucketKey) {
        if (granularity != null || asOf != null || bucketKey != null) {
            return biService.registrationKpis(kpiId, bucketKey, window, from, to, cohort, phase, locale, ref, granularity, asOf);
        }
        return biService.kpiDrilldown(kpiId, l1Window(window, from, to), cohort, phase, locale, ref);
    }

    @GetMapping("/kpi/trend")
    @PreAuthorize("hasAuthority('bi_l1_read')")
    public ApiResult<Map<String, Object>> kpiTrend(
            @RequestParam("kpiId") int kpiId,
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref,
            @RequestParam(value = "granularity", required = false) String granularity,
            @RequestParam(value = "asOf", required = false) String asOf) {
        if (granularity != null || asOf != null) {
            return biService.registrationKpis(kpiId, null, window, from, to, cohort, phase, locale, ref, granularity, asOf);
        }
        return biService.kpiTrend(kpiId, l1Window(window, from, to), cohort, phase, locale, ref);
    }

    private String l1Window(String window, String from, String to) {
        if (window != null && "custom".equalsIgnoreCase(window.trim())) {
            return "custom|" + (from == null ? "" : from.trim())
                    + "|" + (to == null ? "" : to.trim());
        }
        return window;
    }

    @GetMapping("/funnel/overview")
    @PreAuthorize("hasAuthority('bi_l2_read')")
    public ApiResult<Map<String, Object>> funnelOverview() {
        return biService.funnelOverview();
    }

    @GetMapping("/funnel/drilldown")
    @PreAuthorize("hasAuthority('bi_l2_read')")
    public ApiResult<Map<String, Object>> funnelDrilldown(
            @RequestParam(value = "stage", required = false) String stage,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref) {
        return biService.funnelDrilldown(stage, cohort, phase, locale, ref);
    }

    @GetMapping("/retention/cohort-matrix")
    @PreAuthorize("hasAuthority('bi_l2_read')")
    public ApiResult<Map<String, Object>> retentionCohortMatrix(
            @RequestParam(value = "cohortRange", required = false) String cohortRange,
            @RequestParam(value = "window", required = false) String window,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref) {
        return biService.retentionCohortMatrix(cohortRange, window, phase, locale, ref);
    }

    @GetMapping("/retention/curve")
    @PreAuthorize("hasAuthority('bi_l2_read')")
    public ApiResult<Map<String, Object>> retentionCurve(
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref) {
        return biService.retentionCurve(cohort, phase, locale, ref);
    }

    @GetMapping("/funnel/cross")
    @PreAuthorize("hasAuthority('bi_l2_read')")
    public ApiResult<Map<String, Object>> funnelCross(
            @RequestParam(value = "dim1", required = false) String dim1,
            @RequestParam(value = "dim2", required = false) String dim2,
            @RequestParam(value = "metric", required = false) String metric,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "ref", required = false) String ref) {
        return biService.funnelCross(dim1, dim2, metric, cohort, phase, locale, ref);
    }

    @GetMapping("/finance/overview")
    @PreAuthorize("hasAuthority('bi_l3_read')")
    public ApiResult<Map<String, Object>> financeOverview() {
        return biService.financeOverview();
    }

    @GetMapping("/operations/overview")
    @PreAuthorize("hasAuthority('bi_l4_read')")
    public ApiResult<Map<String, Object>> operationsOverview(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return biService.operationsOverview(period, phase, from, to);
    }

    @GetMapping("/devices")
    @PreAuthorize("hasAuthority('bi_l4_read')")
    public ApiResult<Map<String, Object>> operationsDevices(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "generation", required = false) String generation,
            @RequestParam(value = "model", required = false) String model) {
        return biService.operationsDevices(period, phase, from, to, generation, model);
    }

    @GetMapping("/tasks")
    @PreAuthorize("hasAuthority('bi_l4_read')")
    public ApiResult<Map<String, Object>> operationsTasks(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "tier", required = false) String tier) {
        return biService.operationsTasks(period, phase, from, to, tier);
    }

    @GetMapping("/network")
    @PreAuthorize("hasAuthority('bi_l4_read')")
    public ApiResult<Map<String, Object>> operationsNetwork(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return biService.operationsNetwork(period, phase, from, to);
    }

    @GetMapping("/phase-effect")
    @PreAuthorize("hasAuthority('bi_l4_read')")
    public ApiResult<Map<String, Object>> operationsPhaseEffect(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "phase", required = false) String phase,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "metric", required = false) String metric) {
        return biService.operationsPhaseEffect(period, phase, from, to, metric);
    }

    @GetMapping("/export/overview")
    @PreAuthorize("hasAuthority('bi_l5_read')")
    public ApiResult<Map<String, Object>> exportOverview() {
        return biService.exportOverview();
    }

    @GetMapping("/behavior-heatmap/overview")
    @PreAuthorize("hasAuthority('bi_l6_read')")
    public ApiResult<Map<String, Object>> behaviorHeatmapOverview(
            @RequestParam(value = "window", required = false) String window) {
        return biService.behaviorHeatmapOverview(window);
    }

    @GetMapping("/client-downloads")
    @PreAuthorize("hasAuthority('bi_l7_read')")
    public ApiResult<ClientDownloadsService.Result> clientDownloads(
            @RequestParam(value = "granularity", required = false) String granularity,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return biService.clientDownloads(granularity, from, to);
    }

    @GetMapping("/reports")
    @PreAuthorize("hasAuthority('bi_l5_read')")
    public ApiResult<BiReportPage> reports(@ModelAttribute BiReportQueryRequest request) {
        return biService.reports(request);
    }

    @PostMapping("/reports")
    @PreAuthorize("hasAnyAuthority('bi_l1_write','bi_l2_write','bi_l3_write','bi_l3_export_detail','bi_l4_write','bi_l4_export_tree','bi_l5_write','bi_l5_regulatory_generate','bi_l7_write')")
    public ApiResult<Map<String, Object>> createReport(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody BiReportCreateRequest request) {
        return biService.createReport(idempotencyKey, request);
    }

    @GetMapping("/regulatory/templates")
    @PreAuthorize("hasAuthority('bi_l5_read')")
    public ApiResult<Map<String, Object>> regulatoryTemplates() {
        return biService.regulatoryTemplates();
    }

    @PostMapping("/regulatory/templates")
    @PreAuthorize("hasAuthority('bi_l5_write')")
    public ApiResult<Map<String, Object>> createRegulatoryTemplate(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody BiRegulatoryTemplateRequest request) {
        return biService.createRegulatoryTemplate(idempotencyKey, request);
    }

    @PatchMapping("/regulatory/schedule")
    @PreAuthorize("hasAuthority('bi_l5_write')")
    public ApiResult<Map<String, Object>> updateRegulatorySchedule(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody BiDashboardValueRequest request) {
        return biService.updateRegulatorySchedule(idempotencyKey, request);
    }

    @PatchMapping("/export/params/{paramKey}")
    @PreAuthorize("hasAuthority('bi_l5_write')")
    public ApiResult<Map<String, Object>> updateExportParam(
            @PathVariable String paramKey,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody BiDashboardValueRequest request) {
        return biService.updateExportParam(paramKey, idempotencyKey, request);
    }

    @GetMapping("/exports/{reportId}/download-token")
    @PreAuthorize("hasAnyAuthority('bi_l1_write','bi_l2_write','bi_l3_write','bi_l3_export_detail','bi_l4_write','bi_l4_export_tree','bi_l5_write','bi_l5_regulatory_generate','bi_l7_write')")
    public ApiResult<Map<String, Object>> downloadToken(@PathVariable String reportId) {
        return biService.downloadToken(reportId);
    }

    @GetMapping("/exports/{reportId}/download")
    @PreAuthorize("hasAnyAuthority('bi_l1_write','bi_l2_write','bi_l3_write','bi_l3_export_detail','bi_l4_write','bi_l4_export_tree','bi_l5_write','bi_l5_regulatory_generate','bi_l7_write')")
    public ResponseEntity<StreamingResponseBody> downloadFile(
            @PathVariable String reportId,
            @RequestParam(value = "token", required = false) String downloadToken) {
        ApiResult<BiReportStreamDownload> result = biService.downloadStreamFile(reportId, downloadToken);
        if (result.getCode() != 0) {
            StreamingResponseBody errorBody = output -> objectMapper.writeValue(output, result);
            return ResponseEntity.status(result.getCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(errorBody);
        }
        BiReportStreamDownload file = result.getData();
        StreamingResponseBody body = output -> {
            try (var input = file.inputStream()) {
                input.transferTo(output);
            }
            file.onComplete().run();
        };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.contentType()))
                .contentLength(file.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(body);
    }

    @PostMapping("/reports/{reportId}/{action}")
    @PreAuthorize("hasAnyAuthority('bi_l1_write','bi_l2_write','bi_l3_write','bi_l3_export_detail','bi_l4_write','bi_l4_export_tree','bi_l5_write','bi_l5_regulatory_generate','bi_l7_write')")
    public ApiResult<Map<String, Object>> reportAction(
            @PathVariable String reportId,
            @PathVariable String action,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody BiReportActionRequest request) {
        return biService.reportAction(reportId, action, idempotencyKey, request);
    }

    @PostMapping({"/reports/{reportId}/approve", "/reports/{reportId}/APPROVE"})
    public ApiResult<Void> retiredReportApproval() {
        return ApiResult.fail(410, "BI_REPORT_APPROVAL_RETIRED");
    }
}
