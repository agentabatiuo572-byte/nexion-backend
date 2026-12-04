package ffdd.opsconsole.shared.outbox;

import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.platform.application.A4UserNumberService;
import ffdd.opsconsole.platform.dto.H3OutboxRedriveRequest;
import ffdd.opsconsole.platform.dto.H3OutboxRedriveView;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.mapper.EventConsumerDeliveryMapper;
import ffdd.opsconsole.shared.outbox.mapper.EventOutboxMapper;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * One-way recovery boundary for governed H3 facts which exhausted ordinary
 * outbox retries. It preserves the original event and reopens only the paired
 * canonical completion delivery after both DEAD snapshots are CAS-verified.
 */
@Service
public class H3DeadLetterRedriveService {
    private static final String IDEMPOTENCY_SCOPE_PREFIX = "A4_H3_OUTBOX_REDRIVE:";
    private static final String DEAD_STATUS = "DEAD";
    private static final String PENDING_STATUS = "PENDING";
    private static final String FAILED_STATUS = "FAILED";
    private static final String H3_QUEST_COMPLETION_CONSUMER = "h3-quest-completion";
    private static final String H8_REFERRAL_EVENT = "H8_REFERRAL_REWARD_SETTLED";
    private static final String H8_INSTANCE_MISS = "QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE";
    private static final String ELIGIBILITY_ERROR = "A4_H3_OUTBOX_REDRIVE_NOT_ELIGIBLE";
    private static final String STALE_ERROR = "A4_H3_OUTBOX_REDRIVE_STATE_STALE";

    private final EventOutboxMapper outboxMapper;
    private final EventConsumerDeliveryMapper deliveryMapper;
    private final AdminIdempotencyService idempotencyService;
    private final A2RuntimePolicy a2RuntimePolicy;
    private final AuditLogService auditLogService;
    private final A4UserNumberService userNumbers;

    @Autowired
    public H3DeadLetterRedriveService(EventOutboxMapper outboxMapper,
            EventConsumerDeliveryMapper deliveryMapper,
            AdminIdempotencyService idempotencyService,
            A2RuntimePolicy a2RuntimePolicy,
            AuditLogService auditLogService,
            A4UserNumberService userNumbers) {
        this.outboxMapper = outboxMapper;
        this.deliveryMapper = deliveryMapper;
        this.idempotencyService = idempotencyService;
        this.a2RuntimePolicy = a2RuntimePolicy;
        this.auditLogService = auditLogService;
        this.userNumbers = userNumbers;
    }

    /** Compatibility constructor for focused tests that do not exercise the optional user projection. */
    H3DeadLetterRedriveService(EventOutboxMapper outboxMapper,
            EventConsumerDeliveryMapper deliveryMapper,
            AdminIdempotencyService idempotencyService,
            A2RuntimePolicy a2RuntimePolicy,
            AuditLogService auditLogService) {
        this(outboxMapper, deliveryMapper, idempotencyService, a2RuntimePolicy, auditLogService, null);
    }

    public H3OutboxRedriveView redrive(String eventId, String idempotencyKey, H3OutboxRedriveRequest request) {
        return redrive(eventId, idempotencyKey, request, false);
    }

    public H3OutboxRedriveView redrive(String eventId, String idempotencyKey, H3OutboxRedriveRequest request,
                                     boolean h8Referral) {
        String normalizedEventId = normalizeEventId(eventId);
        if (!StringUtils.hasText(idempotencyKey)) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (request == null || request.reason() == null) throw new BizException(422, "REASON_REQUIRED");
        int expectedRetryCount = requiredCount(request.expectedRetryCount(), "A4_H3_OUTBOX_RETRY_COUNT_INVALID");
        String expectedDeliveryStatus = requiredDeadDeliveryStatus(request.expectedDeliveryStatus());
        int expectedDeliveryAttemptCount = requiredCount(
                request.expectedDeliveryAttemptCount(), "A4_H3_OUTBOX_DELIVERY_ATTEMPT_COUNT_INVALID");
        String actor = StringUtils.hasText(AdminActorResolver.resolve(null)) ? AdminActorResolver.resolve(null) : "unknown";
        String normalizedReason = request.reason().trim();
        String normalizedKey = idempotencyKey.trim();
        H3OutboxRedriveView receipt = idempotencyService.execute(
                IDEMPOTENCY_SCOPE_PREFIX + normalizedEventId, normalizedKey,
                requestHash(actor, normalizedEventId, normalizedReason, expectedRetryCount,
                        expectedDeliveryStatus, expectedDeliveryAttemptCount, h8Referral), H3OutboxRedriveView.class,
                () -> redriveLocked(actor, normalizedKey, normalizedEventId, normalizedReason, expectedRetryCount,
                        expectedDeliveryStatus, expectedDeliveryAttemptCount, h8Referral));
        // The replayable POST receipt never carries a user number. This also strips
        // a value from a receipt written by the prior candidate implementation.
        return receipt == null ? null : receipt.withoutUserNo();
    }

    public H3OutboxRedriveView preview(String eventId) {
        return preview(eventId, false);
    }

    public H3OutboxRedriveView preview(String eventId, boolean h8Referral) {
        String normalizedEventId = normalizeEventId(eventId);
        EventOutboxMapper.H3DeadLetterRow outbox = h8Referral
                ? outboxMapper.findDeadH8ReferralEvent(normalizedEventId, false)
                : outboxMapper.findDeadH3ThresholdEvent(normalizedEventId);
        EventConsumerDeliveryMapper.H3DeadLetterDeliveryRow delivery =
                deliveryMapper.findDeadH3QuestCompletionDelivery(normalizedEventId);
        if (outbox == null || !eligibleDelivery(delivery, normalizedEventId, h8Referral))
            throw new BizException(409, ELIGIBILITY_ERROR);
        return view(outbox, DEAD_STATUS, delivery, DEAD_STATUS, true);
    }

    private H3OutboxRedriveView redriveLocked(
            String actor, String idempotencyKey, String eventId, String reason, int expectedRetryCount,
            String expectedDeliveryStatus, int expectedDeliveryAttemptCount, boolean h8Referral) {
        a2RuntimePolicy.validateReason(reason);
        EventOutboxMapper.H3DeadLetterRow outbox = h8Referral
                ? outboxMapper.findDeadH8ReferralEvent(eventId, true)
                : outboxMapper.lockDeadH3ThresholdEvent(eventId);
        if (outbox == null) throw new BizException(409, ELIGIBILITY_ERROR);
        EventConsumerDeliveryMapper.H3DeadLetterDeliveryRow delivery =
                deliveryMapper.lockDeadH3QuestCompletionDelivery(eventId);
        if (!eligibleDelivery(delivery, eventId, h8Referral)) throw new BizException(409, ELIGIBILITY_ERROR);
        if (outbox.retryCount() != expectedRetryCount
                || !expectedDeliveryStatus.equals(delivery.status())
                || delivery.attemptCount() != expectedDeliveryAttemptCount) {
            throw new BizException(409, STALE_ERROR);
        }
        int deliveryRecovered = deliveryMapper.redriveDeadH3QuestCompletionDelivery(eventId, expectedDeliveryAttemptCount);
        int outboxRedriven = h8Referral ? outboxMapper.redriveDeadH8ReferralEvent(eventId, expectedRetryCount)
                : outboxMapper.redriveDeadH3ThresholdEvent(eventId, expectedRetryCount);
        if (deliveryRecovered != 1 || outboxRedriven != 1) {
            throw new BizException(409, STALE_ERROR);
        }
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("A4_H3_OUTBOX_REDRIVEN")
                .resourceType("EVENT_OUTBOX")
                .resourceId(eventId)
                .bizNo(h8Referral ? eventId : null)
                .actorType("ADMIN")
                .actorUsername(actor)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(auditDetail(reason, idempotencyKey, outbox, delivery))
                .build());
        return view(outbox, PENDING_STATUS, delivery, FAILED_STATUS, false);
    }

    private boolean eligibleDelivery(EventConsumerDeliveryMapper.H3DeadLetterDeliveryRow delivery,
                                     String eventId, boolean h8Referral) {
        return delivery != null && (!h8Referral || (eventId.equals(delivery.eventId())
                && H3_QUEST_COMPLETION_CONSUMER.equals(delivery.consumerGroup())
                && H8_REFERRAL_EVENT.equals(delivery.eventType())
                && H8_INSTANCE_MISS.equals(delivery.lastError())));
    }

    private H3OutboxRedriveView view(
            EventOutboxMapper.H3DeadLetterRow outbox, String outboxStatus,
            EventConsumerDeliveryMapper.H3DeadLetterDeliveryRow delivery, String deliveryStatus,
            boolean includeUserNo) {
        return new H3OutboxRedriveView(outbox.eventId(), outbox.eventType(), outboxStatus,
                outbox.retryCount(), safeFailureSummary(outbox.lastError()), deliveryStatus,
                delivery.attemptCount(), safeFailureSummary(delivery.lastError()),
                includeUserNo && userNumbers != null ? userNumbers.userNo(outbox.userId()) : null);
    }

    private Map<String, Object> auditDetail(
            String reason, String idempotencyKey, EventOutboxMapper.H3DeadLetterRow outbox,
            EventConsumerDeliveryMapper.H3DeadLetterDeliveryRow delivery) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("reason", reason);
        detail.put("idempotencyKey", idempotencyKey);
        detail.put("eventType", outbox.eventType());
        detail.put("statusBefore", DEAD_STATUS);
        detail.put("statusAfter", PENDING_STATUS);
        detail.put("retryCountBefore", outbox.retryCount());
        detail.put("expectedRetryCount", outbox.retryCount());
        detail.put("lastErrorBefore", outbox.lastError());
        detail.put("deliveryConsumerGroup", H3_QUEST_COMPLETION_CONSUMER);
        detail.put("deliveryStatusBefore", delivery.status());
        detail.put("deliveryStatusAfter", FAILED_STATUS);
        detail.put("expectedDeliveryStatus", DEAD_STATUS);
        detail.put("deliveryAttemptCountBefore", delivery.attemptCount());
        detail.put("expectedDeliveryAttemptCount", delivery.attemptCount());
        detail.put("deliveryLastErrorBefore", delivery.lastError());
        detail.put("failureEvidencePreserved", true);
        detail.put("payloadUnchanged", true);
        detail.put("sourceUnchanged", true);
        return detail;
    }

    private String normalizeEventId(String value) {
        if (!StringUtils.hasText(value) || !value.trim().matches("[A-Za-z0-9][A-Za-z0-9._:-]{7,63}")) {
            throw new BizException(422, "A4_H3_OUTBOX_EVENT_ID_INVALID");
        }
        return value.trim();
    }

    private int requiredCount(Integer value, String errorCode) {
        if (value == null || value < 0 || value > 1000) throw new BizException(422, errorCode);
        return value;
    }

    private String requiredDeadDeliveryStatus(String value) {
        if (!DEAD_STATUS.equals(value)) throw new BizException(422, "A4_H3_OUTBOX_DELIVERY_STATUS_INVALID");
        return DEAD_STATUS;
    }

    /** Durable errors may be written by arbitrary consumers; API responses never mirror untrusted error text. */
    private String safeFailureSummary(String value) {
        String normalized = value == null ? "" : value.trim();
        return normalized.matches("[A-Z][A-Z0-9_:-]{0,127}")
                ? normalized
                : "OUTBOX_DELIVERY_FAILED";
    }

    private String requestHash(String actor, String eventId, String reason, int expectedRetryCount,
                               String expectedDeliveryStatus, int expectedDeliveryAttemptCount, boolean h8Referral) {
        try {
            String variant = h8Referral ? "A4_H8_REFERRAL_OUTBOX_REDRIVE" : "A4_H3_OUTBOX_REDRIVE";
            String value = variant + "\u001f" + actor + "\u001f" + eventId + "\u001f"
                    + expectedRetryCount + "\u001f" + expectedDeliveryStatus + "\u001f"
                    + expectedDeliveryAttemptCount + "\u001f" + reason;
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new BizException(422, "A4_H3_OUTBOX_REDRIVE_HASH_FAILED");
        }
    }
}
