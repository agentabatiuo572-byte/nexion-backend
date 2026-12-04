package ffdd.opsconsole.platform.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.platform.application.OpsEventCenterService;
import ffdd.opsconsole.platform.application.A4OutboxDiagnosticsService;
import ffdd.opsconsole.platform.dto.OutboxDeadLetterView;
import ffdd.opsconsole.platform.dto.OutboxDiagnosticsView;
import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.platform.application.A4EventRetentionService;
import ffdd.opsconsole.platform.dto.EventCenterMutationRequest;
import ffdd.opsconsole.platform.dto.EventCenterOverview;
import ffdd.opsconsole.platform.dto.EventLifecycleTransitionRequest;
import ffdd.opsconsole.platform.dto.RetentionExecutionRequest;
import ffdd.opsconsole.platform.dto.RetentionExecutionView;
import ffdd.opsconsole.platform.dto.H3OutboxRedriveRequest;
import ffdd.opsconsole.platform.dto.H3OutboxRedriveView;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.H3DeadLetterRedriveService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.exception.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.Map;
import java.util.List;
import org.springframework.util.StringUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/platform/events")
@PreAuthorize("hasAuthority('platform_a4_read')")
@RequiredArgsConstructor
public class OpsEventCenterController {
    private final OpsEventCenterService eventCenterService;
    private final A4EventRetentionService eventRetentionService;
    private final A2RuntimePolicy a2RuntimePolicy;
    private final AuditLogService auditLogService;
    private final AdminIdempotencyService idempotencyService;
    private final H3DeadLetterRedriveService h3DeadLetterRedriveService;
    private final ObjectMapper objectMapper;
    private final A4OutboxDiagnosticsService outboxDiagnosticsService;

    @GetMapping("/outbox-diagnostics")
    public ApiResult<OutboxDiagnosticsView> outboxDiagnostics(
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean unresolvedOnly,
            @RequestParam(defaultValue = "0") String afterId,
            @RequestParam(defaultValue = "25") int pageSize) {
        return ApiResult.ok(outboxDiagnosticsService.read(eventType, status, unresolvedOnly, afterId, pageSize));
    }

    @GetMapping("/outbox-dead-letters")
    public ApiResult<OutboxDeadLetterView> outboxDeadLetters() {
        return ApiResult.ok(outboxDiagnosticsService.deadLetters());
    }

    @GetMapping("/overview")
    public ApiResult<EventCenterOverview> overview() {
        return eventCenterService.overview();
    }

    @GetMapping("/schema-registrations/{eventName}")
    @PreAuthorize("hasAuthority('platform_a4_read')")
    public ApiResult<EventCenterOverview.EventSchemaRegistration> schemaRegistration(@PathVariable String eventName) {
        return eventCenterService.schemaRegistration(eventName);
    }

    @GetMapping("/retention-runs/latest")
    public ApiResult<RetentionExecutionView> latestRetentionRun() {
        AuditLogQueryRequest query = new AuditLogQueryRequest();
        query.setAction("A4_EVENT_RETENTION_MANUAL_EXECUTED");
        query.setResourceType("A4_EVENT_RETENTION");
        query.setLimit(1);
        List<AuditLogRecord> rows = auditLogService.list(query);
        if (rows == null || rows.isEmpty()) return ApiResult.ok(null);
        return ApiResult.ok(retentionView(rows.get(0)));
    }

    @PatchMapping("/params/{paramKey}")
    @PreAuthorize("hasAuthority('platform_a4_write')")
    public ApiResult<EventCenterOverview.EventDimensionParam> updateParam(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @PathVariable String paramKey,
            @RequestBody(required = false) EventCenterMutationRequest request) {
        return eventCenterService.updateParam(idempotencyKey, paramKey, request);
    }

    @PostMapping({"/schema-registrations", "/schema-registrations/properties", "/domain-extension-batches"})
    @PreAuthorize("hasAuthority('platform_a4_write')")
    public ApiResult<Void> requireRegistrationApproval() {
        return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
    }

    @PostMapping("/retention-runs")
    @PreAuthorize("hasAuthority('platform_a4_write') && hasAuthority('platform_a2_write')")
    public ApiResult<RetentionExecutionView> runRetentionNow(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) RetentionExecutionRequest request) {
        if (!StringUtils.hasText(idempotencyKey)) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (request == null) throw new BizException(422, "REASON_REQUIRED");
        String actor = StringUtils.hasText(AdminActorResolver.resolve(null)) ? AdminActorResolver.resolve(null) : "unknown";
        String key = idempotencyKey.trim();
        return ApiResult.ok(idempotencyService.execute("A4_EVENT_RETENTION_RUN", key,
                retentionHash(actor, request.reason(), request.expectedRetentionMonths()), RetentionExecutionView.class,
                () -> executeRetention(actor, key, request.reason(), request.expectedRetentionMonths())));
    }

    /** Retries one audited, governed H3 source event after ordinary delivery is DEAD. */
    @PostMapping("/outbox/{eventId}/redrive")
    @PreAuthorize("hasAuthority('platform_a4_write') && hasAuthority('platform_a2_write')")
    public ApiResult<H3OutboxRedriveView> redriveH3DeadLetter(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @PathVariable String eventId,
            @RequestBody(required = false) H3OutboxRedriveRequest request) {
        return ApiResult.ok(h3DeadLetterRedriveService.redrive(eventId, idempotencyKey, request));
    }

    @PostMapping(value = "/outbox/{eventId}/redrive", params = "h8Referral=true")
    @PreAuthorize("hasAuthority('platform_a4_write') && hasAuthority('platform_a2_write')")
    public ApiResult<H3OutboxRedriveView> redriveH8ReferralDeadLetter(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @PathVariable String eventId,
            @RequestBody(required = false) H3OutboxRedriveRequest request) {
        return ApiResult.ok(h3DeadLetterRedriveService.redrive(eventId, idempotencyKey, request, true));
    }

    @GetMapping("/outbox/{eventId}/redrive-preview")
    @PreAuthorize("hasAuthority('platform_a4_read') || (hasAuthority('platform_a4_write') && hasAuthority('platform_a2_write'))")
    public ApiResult<H3OutboxRedriveView> h3DeadLetterRedrivePreview(@PathVariable String eventId) {
        return ApiResult.ok(h3DeadLetterRedriveService.preview(eventId));
    }

    @GetMapping(value = "/outbox/{eventId}/redrive-preview", params = "h8Referral=true")
    @PreAuthorize("hasAuthority('platform_a4_read') || (hasAuthority('platform_a4_write') && hasAuthority('platform_a2_write'))")
    public ApiResult<H3OutboxRedriveView> h8ReferralDeadLetterRedrivePreview(@PathVariable String eventId) {
        return ApiResult.ok(h3DeadLetterRedriveService.preview(eventId, true));
    }

    private RetentionExecutionView executeRetention(
            String actor, String idempotencyKey, String reason, Integer expectedRetentionMonths) {
        a2RuntimePolicy.validateReason(reason);
        A4EventRetentionService.RetentionRun run = eventRetentionService.runNow(expectedRetentionMonths);
        RetentionExecutionView view = new RetentionExecutionView(run.retentionMonths(), run.evaluatedAt(), run.lockAcquired(),
                0, 0, run.outboxRows(), run.behaviorFactRows());
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("A4_EVENT_RETENTION_MANUAL_EXECUTED").resourceType("A4_EVENT_RETENTION")
                .resourceId(run.cutoff().toLocalDate().toString()).actorType("ADMIN").actorUsername(actor)
                .result(run.lockAcquired() ? "SUCCESS" : "LOCKED").riskLevel("HIGH")
                .detail(Map.ofEntries(Map.entry("reason", reason.trim()), Map.entry("idempotencyKey", idempotencyKey),
                        Map.entry("retentionMonths", view.retentionMonths()), Map.entry("evaluatedAt", view.evaluatedAt().toString()),
                        Map.entry("cutoff", run.cutoff().toString()),
                        Map.entry("lockAcquired", view.lockAcquired()), Map.entry("archivedRows", 0), Map.entry("deletedRows", 0),
                        Map.entry("outboxRows", view.outboxRows()), Map.entry("behaviorFactRows", view.behaviorFactRows()),
                        Map.entry("idempotent", true), Map.entry("terminalOutboxOnly", true)))
                .build());
        return view;
    }

    private String retentionHash(String actor, String reason, Integer expectedRetentionMonths) {
        try {
            // Sorted locally so the serialised bytes, and therefore the request hash, do not depend on
            // this JVM's Map.of iteration order. Fields are unchanged.
            var command = expectedRetentionMonths == null
                    ? new java.util.TreeMap<String, Object>(Map.of("actor", actor, "operation", "A4_EVENT_RETENTION_RUN", "reason", reason.trim()))
                    : new java.util.TreeMap<String, Object>(Map.of("actor", actor, "operation", "A4_EVENT_RETENTION_RUN", "reason", reason.trim(),
                            "expectedRetentionMonths", expectedRetentionMonths));
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    objectMapper.writeValueAsBytes(command)));
        } catch (Exception ex) {
            throw new BizException(422, "A4_RETENTION_HASH_FAILED");
        }
    }

    private RetentionExecutionView retentionView(AuditLogRecord record) {
        try {
            Map<?, ?> detail = objectMapper.readValue(record.getDetailJson(), Map.class);
            java.time.LocalDateTime evaluatedAt = java.time.LocalDateTime.parse(String.valueOf(detail.get("evaluatedAt")));
            if (!detail.containsKey("cutoff") && !Boolean.FALSE.equals(detail.get("lockAcquired"))) {
                // Historical successful manual rows put the cutoff in evaluatedAt. The audit row's own
                // creation time is the remaining real execution-record time; never use the read clock.
                evaluatedAt = record.getCreatedAt();
            }
            if (evaluatedAt == null) throw new IllegalArgumentException("A4_RETENTION_EXECUTION_TIME_MISSING");
            return new RetentionExecutionView(number(detail.get("retentionMonths")),
                    evaluatedAt,
                    Boolean.TRUE.equals(detail.get("lockAcquired")), number(detail.get("archivedRows")),
                    number(detail.get("deletedRows")), number(detail.get("outboxRows")),
                    number(detail.get("behaviorFactRows")));
        } catch (Exception ex) {
            // A present but unreadable row is not the same as no manual run at all.
            throw new BizException(500, "A4_RETENTION_RUN_UNREADABLE");
        }
    }

    private int number(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    @PostMapping("/schema-registrations/{eventName}/lifecycle")
    @PreAuthorize("hasAuthority('platform_a4_write')")
    public ApiResult<EventCenterOverview.EventLifecycleView> transitionLifecycle(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @PathVariable String eventName,
            @RequestBody(required = false) EventLifecycleTransitionRequest request) {
        return eventCenterService.transitionLifecycle(idempotencyKey, eventName, request);
    }
}
