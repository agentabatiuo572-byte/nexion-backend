package ffdd.opsconsole.shared.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.platform.application.A4RuntimePolicyService;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.mapper.EventOutboxMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class EventOutboxService {
    private static final ZoneId BUSINESS_ZONE = StorageTime.ZONE;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_ERROR_LENGTH = 512;
    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_FAILED = "FAILED";
    private static final String STATUS_PUBLISHED = "PUBLISHED";
    private static final String STATUS_DEAD = "DEAD";
    private static final String STATUS_PENDING_BINDING = "PENDING_BINDING";
    /**
     * A durable record whose delivery path is the table itself (Nova runtime,
     * A4/B3 reports, notification evidence) rather than a bus listener. The
     * broad dispatcher only scans an explicit allowlist because publishing an
     * event with no listener still "succeeds" and would falsely mark it
     * PUBLISHED. Such facts therefore stay PENDING forever, inflating the A3
     * backlog and masking genuine delivery failures, so they are retired into
     * an explicit terminal state once they are past the dispatch window.
     */
    private static final String STATUS_RECORDED = "RECORDED";
    private static final Set<String> COMMON_FIELDS = Set.of(
            "event_id", "event_name", "ts", "user_id", "anon_id", "session_id", "phase",
            "account_age_months", "cohort", "ref", "source", "platform", "app_version", "locale",
            "is_server_authoritative", "schema_revision");

    private final EventOutboxMapper mapper;
    private final ObjectMapper objectMapper;
    private final OutboxProperties properties;
    private final A4RuntimePolicyService a4RuntimePolicy;

    public String publish(String aggregateType, String aggregateId, String eventType, Object payload) {
        return publishInternal(
                aggregateType, aggregateId, eventType, null, "SYSTEM", 0, currentCohort(), payload);
    }

    /**
     * Trusted client-ingest and stable-sampling boundary. The stable sampling key must be derived by the server
     * (for example from the authenticated actor), never accepted from the request body.
     */
    public ClientAnalyticsPublishResult publishTrustedClientAnalyticsEvent(
            String aggregateId, String trustedSamplingKey, String eventType, Object payload) {
        return publishInternal(
                "APP_BEHAVIOR", aggregateId, eventType, null, "SYSTEM", 0, currentCohort(), payload,
                trustedSamplingKey);
    }

    /** The actor and dimensions come from authenticated server state, never a client analytics body. */
    public ClientAnalyticsPublishResult publishTrustedStoreView(
            String aggregateId, String trustedSamplingKey, Long userId,
            String phase, Integer accountAgeMonths, String cohort, Object payload) {
        String normalizedPhase = phase == null ? "" : phase.trim().toUpperCase(Locale.ROOT);
        String normalizedCohort = cohort == null ? "" : cohort.trim();
        int cohortWeek = normalizedCohort.matches("^\\d{4}-W\\d{2}$")
                ? Integer.parseInt(normalizedCohort.substring(6)) : 0;
        if (userId == null || userId <= 0 || !normalizedPhase.matches("^P[1-6]$")
                || accountAgeMonths == null || accountAgeMonths < 0
                || cohortWeek < 1 || cohortWeek > 53) {
            throw validation("A4_USER_ATTRIBUTION_INVALID");
        }
        return publishInternal("APP_BEHAVIOR", aggregateId, "store.viewed", userId,
                normalizedPhase, accountAgeMonths, normalizedCohort, payload, trustedSamplingKey);
    }

    public String publishUserEvent(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long userId,
            String phase,
            Integer accountAgeMonths,
            String cohort,
            Object payload) {
        String normalizedPhase = phase == null ? "" : phase.trim().toUpperCase(Locale.ROOT);
        String normalizedCohort = cohort == null ? "" : cohort.trim();
        int cohortWeek = normalizedCohort.matches("^\\d{4}-W\\d{2}$")
                ? Integer.parseInt(normalizedCohort.substring(6))
                : 0;
        if (userId == null || userId <= 0
                || !normalizedPhase.matches("^P[1-6]$")
                || accountAgeMonths == null || accountAgeMonths < 0
                || cohortWeek < 1 || cohortWeek > 53) {
            throw validation("A4_USER_ATTRIBUTION_INVALID");
        }
        return publishInternal(
                aggregateType, aggregateId, eventType, userId, normalizedPhase,
                accountAgeMonths, normalizedCohort, payload);
    }

    /**
     * Server-only variant for a derived fact whose eligibility is tied to an
     * already re-read canonical occurrence.  It keeps the durable event time
     * and envelope timestamp on that occurrence rather than on queue write.
     */
    public String publishUserEventAt(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long userId,
            String phase,
            Integer accountAgeMonths,
            String cohort,
            LocalDateTime occurredAt,
            Object payload) {
        if (occurredAt == null) throw validation("A4_SERVER_EVENT_TIME_INVALID");
        LocalDateTime persistedOccurredAt = occurredAt.truncatedTo(ChronoUnit.MILLIS);
        String normalizedPhase = phase == null ? "" : phase.trim().toUpperCase(Locale.ROOT);
        String normalizedCohort = cohort == null ? "" : cohort.trim();
        int cohortWeek = normalizedCohort.matches("^\\d{4}-W\\d{2}$")
                ? Integer.parseInt(normalizedCohort.substring(6))
                : 0;
        if (userId == null || userId <= 0
                || !normalizedPhase.matches("^P[1-6]$")
                || accountAgeMonths == null || accountAgeMonths < 0
                || cohortWeek < 1 || cohortWeek > 53) {
            throw validation("A4_USER_ATTRIBUTION_INVALID");
        }
        return publishInternal(
                aggregateType, aggregateId, eventType, userId, normalizedPhase,
                accountAgeMonths, normalizedCohort, payload, persistedOccurredAt).eventId();
    }

    private String publishInternal(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long canonicalUserId,
            String phase,
            int accountAgeMonths,
            String cohort,
            Object payload) {
        return publishInternal(aggregateType, aggregateId, eventType, canonicalUserId, phase,
                accountAgeMonths, cohort, payload, (String) null).eventId();
    }

    private ClientAnalyticsPublishResult publishInternal(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long canonicalUserId,
            String phase,
            int accountAgeMonths,
            String cohort,
            Object payload,
            LocalDateTime occurredAt) {
        return publishInternal(aggregateType, aggregateId, eventType, canonicalUserId, phase,
                accountAgeMonths, cohort, payload, null, occurredAt);
    }

    private ClientAnalyticsPublishResult publishInternal(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long canonicalUserId,
            String phase,
            int accountAgeMonths,
            String cohort,
            Object payload,
            String trustedSamplingKey) {
        return publishInternal(aggregateType, aggregateId, eventType, canonicalUserId, phase,
                accountAgeMonths, cohort, payload, trustedSamplingKey, null);
    }

    private ClientAnalyticsPublishResult publishInternal(
            String aggregateType,
            String aggregateId,
            String eventType,
            Long canonicalUserId,
            String phase,
            int accountAgeMonths,
            String cohort,
            Object payload,
            String trustedSamplingKey,
            LocalDateTime occurredAt) {
        String eventId = UUID.randomUUID().toString().replace("-", "");
        EventMetadata metadata = metadata(eventType);
        EventOutboxMapper.SchemaGateRow schema = metadata.analyticsEvent()
                ? mapper.findActiveSchema(metadata.eventName())
                : null;
        if (metadata.analyticsEvent() && schema == null) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "A4_SCHEMA_NOT_REGISTERED");
        }
        if (metadata.analyticsEvent()) {
            enforceLifecycle(metadata.eventName(), aggregateType, aggregateId);
        }
        boolean serverAuthoritative = schema == null || schema.serverAuthoritative();
        int revision = schema == null ? 0 : schema.revision();
        String familyKey = schema == null ? metadata.familyKey() : schema.familyKey();
        ObjectNode payloadObject = payloadObject(payload);
        addCanonicalAliases(payloadObject);
        if (canonicalUserId != null) {
            payloadObject.remove("userId");
            payloadObject.remove("accountAgeMonths");
            payloadObject.put("user_id", canonicalUserId);
        }
        if (metadata.analyticsEvent()) {
            validateAnalyticsPayload(metadata.eventName(), payloadObject);
        }
        if (trustedSamplingKey != null) {
            int samplingPercent = a4RuntimePolicy.samplingPercent(schema.familyKey(), schema.serverAuthoritative());
            if (!isSampledIn(trustedSamplingKey, metadata.eventName(), samplingPercent)) {
                return new ClientAnalyticsPublishResult(null, false);
            }
        }
        String payloadJson = toEnvelopeJson(
                eventId, metadata.eventName(), phase, accountAgeMonths, cohort,
                serverAuthoritative, revision, payloadObject, occurredAt);
        if (occurredAt == null) {
            mapper.insertEvent(
                    eventId, aggregateType, aggregateId, eventType,
                    metadata.eventName(), familyKey, phase, accountAgeMonths, cohort,
                    serverAuthoritative, schema == null ? null : revision,
                    schema != null, metadata.analyticsEvent(), payloadJson);
        } else {
            mapper.insertEventAt(
                    eventId, aggregateType, aggregateId, eventType,
                    metadata.eventName(), familyKey, occurredAt, phase, accountAgeMonths, cohort,
                    serverAuthoritative, schema == null ? null : revision,
                    schema != null, metadata.analyticsEvent(), payloadJson);
        }
        return new ClientAnalyticsPublishResult(eventId, true);
    }

    static boolean isSampledIn(String trustedSamplingKey, String eventName, int samplingPercent) {
        if (samplingPercent < 0 || samplingPercent > 100 || trustedSamplingKey == null || trustedSamplingKey.isBlank()) {
            throw new BizException(503, "A4_SAMPLING_POLICY_INVALID");
        }
        if (samplingPercent == 0) return false;
        if (samplingPercent == 100) return true;
        return Math.floorMod((trustedSamplingKey + "|" + eventName).hashCode(), 100) < samplingPercent;
    }

    public record ClientAnalyticsPublishResult(String eventId, boolean sampledIn) {}

    public List<EventOutboxMessage> listPending(int limit) {
        return mapper.listPending(normalizeLimit(limit));
    }

    /** Shared by specialized dispatchers that isolate a bounded event family from the broad scan. */
    public void assertDispatchAllowed(EventOutboxMessage message) {
        if (message != null && Boolean.TRUE.equals(message.getAnalyticsEvent())) {
            enforceLifecycle(message.getEventName(), message.getAggregateType(), message.getAggregateId());
        }
    }

    private void enforceLifecycle(String eventName, String aggregateType, String aggregateId) {
        String raw = mapper.findLifecycleState(eventName);
        if (raw == null) return; // legacy registered schemas predate lifecycle rollout
        String state = raw.trim().toLowerCase(Locale.ROOT);
        switch (state) {
            case "full" -> { return; }
            case "gray" -> {
                String trustedScope = "APP_BEHAVIOR".equals(aggregateType)
                        ? null : aggregateType + ":" + aggregateId;
                if (trustedScope != null && isGrayEligible(eventName, trustedScope)) return;
                throw validation("A4_EVENT_GRAY_SCOPE_REJECTED");
            }
            case "new", "pending_publish", "disabled" ->
                    throw validation("A4_EVENT_LIFECYCLE_BLOCKED_" + state.toUpperCase(Locale.ROOT));
            default -> throw validation("A4_EVENT_LIFECYCLE_INVALID");
        }
    }

    static boolean isGrayEligible(String eventName, String trustedScope) {
        return Math.floorMod((String.valueOf(eventName) + "|" + String.valueOf(trustedScope)).hashCode(), 100) < 10;
    }

    public List<EventOutboxMessage> listPendingByEventType(String eventType, int limit) {
        return mapper.listPendingByEventType(eventType, normalizeLimit(limit));
    }

    /**
     * Reads one canonical family after a durable-scan cursor. Canonical producers are allowed to use a
     * transport event_type alias while event_name remains the canonical contract, so both columns are matched.
     */
    public List<EventOutboxMessage> listPendingByCanonicalType(String canonicalType, long afterId, int limit) {
        return mapper.listPendingByCanonicalType(canonicalType, Math.max(0L, afterId), normalizeLimit(limit));
    }

    public List<EventOutboxMessage> listNewestPendingByCanonicalType(String canonicalType, int limit) {
        return mapper.listNewestPendingByCanonicalType(canonicalType, normalizeLimit(limit));
    }

    public List<EventOutboxMessage> listByAggregate(String aggregateType, String aggregateId, int limit) {
        return mapper.listByAggregate(aggregateType, aggregateId, normalizeLimit(limit));
    }

    public List<EventOutboxMessage> listDead(int limit) {
        return mapper.listByStatus(STATUS_DEAD, normalizeLimit(limit));
    }

    boolean markPublished(long id, long ownerId) {
        return mapper.markPublished(id, STATUS_PUBLISHED, ownerId) > 0;
    }

    boolean markFailed(long id, String errorMessage, long ownerId) {
        String clippedError = clip(errorMessage);
        if (mapper.markFailed(id, clippedError, properties.maxRetries(), STATUS_DEAD, STATUS_FAILED, STATUS_PENDING, ownerId) == 0) {
            return false;
        }
        // Only the dispatcher that changed PENDING/FAILED can alert. Do not log payloads or exception text.
        var dead = mapper.newlyDead(id);
        if (dead != null) {
            log.error("OUTBOX_EVENT_DEAD id={} eventId={} eventType={} retryCount={}",
                    id, dead.eventId(), dead.eventType(), dead.retryCount());
        }
        return true;
    }

    /**
     * Facts whose only delivery path is the outbox table itself: Nova runtime
     * projections, A4/B3 report reads and notification evidence queries. No
     * Spring listener consumes them, so no dispatcher may ever mark them
     * PUBLISHED; they are retired explicitly instead of aging in the A3
     * backlog forever. Any type that gains a listener must be removed here.
     *
     * Deliberately excluded: the dispatcher allowlist families, the developer
     * webhook canonical types, the L6 behaviour facts, the F4 configuration
     * alert, and every H3 binding-wait fact (those are requeued from PUBLISHED
     * back to PENDING when a binding appears, so they must stay dispatchable).
     */
    private static final Set<String> UNRESTRICTED_RECORD_TYPES = Set.of(
            "E2_TASK_POOL_RANDOM_ADDED",
            "E2_TASK_POOL_STATUS_CHANGED",
            "E2_TASK_POOL_TASK_CREATED",
            "E2_TASK_POOL_TASK_UPDATED",
            "account.app_session_replaced",
            "app.dau",
            "phone.replacement_succeeded",
            "phone.replacement_rejected",
            "phone.replacement_request_created",
            "admin.phone_replacement_policy_updated",
            "admin.phone_replacement_grant_issued",
            "admin.phone_replacement_grant_consumed",
            "admin.phone_replacement_grant_revoked",
            "admin.phone_replacement_grant_expired",
            "admin.phone_replacement_grant_stale",
            "admin.phone_replacement_grant_rejected",
            "admin.phone_replacement_request_closed",
            "promotion.reward.committed",
            "promotion.reward.issued",
            "promotion.refund.confirmed",
            "C2_USER_IMPERSONATION_PAGE_VIEWED",
            "C2_USER_STATUS_CHANGED_BY_K1",
            "C2_USER_STATUS_RESTORED_BY_K1",
            "COMPUTE_SHARE_DEVICE_CONNECTED",
            "COMPUTE_SHARE_ENROLLMENT_CREATED",
            "E4_ORDER_STATE_CHANGED",
            "F_TEAM_UI_CONFIG_APPROVED",
            "H7_VOUCHER_GRANTED",
            "H8_REFERRAL_REWARD_BATCH_COMPLETED",
            "H8_REFERRAL_REWARD_PARAM_CHANGED",
            "J1_KILLSWITCH_CHANGED",
            "RISK_MULTI_ACCOUNT_FLAGGED",
            "RISK_MULTI_ACCOUNT_INCIDENT_CREATED",
            "TASK_ASSIGNMENT_CLAIMED",
            "TASK_ASSIGNMENT_LEASE_EXPIRED",
            "TASK_ASSIGNMENT_PHONE_REPLACED",
            "VRANK_REWARD_PAYOUT_REISSUED",
            "VRANK_REWARD_PAYOUT_REVERSED",
            JanusOutboxEventTypes.DEVICE_COMMAND_ACKED,
            JanusOutboxEventTypes.DEVICE_COMMAND_FAILED,
            JanusOutboxEventTypes.DEVICE_STATUS_REQUESTED,
            JanusOutboxEventTypes.STRATEGY_PUBLISH,
            JanusOutboxEventTypes.STRATEGY_PAUSE,
            JanusOutboxEventTypes.STRATEGY_ARCHIVE,
            JanusOutboxEventTypes.STRATEGY_COMMAND_PUBLISHED,
            JanusOutboxEventTypes.STRATEGY_DRAFT_DELETED,
            JanusOutboxEventTypes.STRATEGY_ROLLED_BACK,
            "admin.commission_anomaly_config_changed",
            "admin.commission_exported",
            "admin.commission_reissued",
            "admin.commission_reversed",
            "admin.commission_user_resumed",
            "admin.commission_user_suspended",
            "admin.conversation_autopush_changed",
            "admin.conversation_autopush_toggled",
            "admin.conversation_category_toggled",
            "admin.conversation_script_published",
            "admin.conversation_template_published",
            "admin.device_deactivated",
            "admin.device_deactivation_requested",
            "admin.emergency_playbook_edited",
            "admin.emergency_playbook_executed",
            "admin.exchange_paused",
            "admin.exchange_queue_batch_processed",
            "admin.exchange_queue_cancelled",
            "admin.genesis_emission_batch_rerun",
            "admin.genesis_market_paused",
            "admin.genesis_param_changed",
            "admin.growth_config_changed",
            "admin.i18n_published",
            "admin.i18n_rolledback",
            "admin.market_resumed",
            "admin.market_schedule_changed",
            "admin.nex_price_curve_changed",
            "admin.order_refunded",
            "admin.product_listed",
            "admin.product_price_changed",
            "admin.product_unlisted",
            "admin.report_exported",
            "admin.staking_visibility_changed",
            "admin.staking_pool_config_changed",
            "admin.staking_pool_enabled_changed",
            "admin.staking_pool_killed",
            "admin.staking_pool_restored",
            "admin.support_faq_updated",
            "admin.task_pricing_changed",
            "admin.tradein_action_executed",
            "admin.tradein_config_changed",
            "admin.trust_content_archived",
            "admin.trust_content_published",
            "auth.development_passkey_login",
            "auth.oauth_sandbox_account_created",
            "auth.oauth_sandbox_login",
            "auth.password_reset_completed",
            "capacity_replacement.completed",
            "commission.paid",
            "compute.config_changed",
            "content.trust_section_viewed",
            "content.variant_converted",
            "content.variant_exposed",
            "daily.checkin",
            "daily.lucky_triggered",
            "daily.milestone_claimed",
            "daily.power_up_activated",
            "daily.spin_awarded",
            "daily.streak_restored",
            "device.activated",
            "device.deactivated",
            "device.purchase_completed",
            "disclosure.acked",
            "disclosure.reack_triggered",
            "disclosure.viewed",
            "event.claimed",
            "event.joined",
            "event.spin_awarded",
            "exchange.gated",
            "exchange.queue_cancelled",
            "genesis.emission_paid",
            "genesis.listed",
            "genesis.listing_cancelled",
            "genesis.purchased",
            "genesis.secondary_traded",
            "milestone.fired",
            "notification.delivered",
            "notification.read",
            "notification.deleted",
            "notification.swipe_action_taken",
            "nova.push_clicked",
            "nova.push_sent",
            "quest.claimed",
            "quest.completed",
            "referral.invite_sent",
            "risk.leaderboard_velocity_flagged",
            "risk.score_overridden",
            "risk.score_updated",
            "risk.trial_cycle_detected",
            "risk.withdraw_held",
            "sku.entitlement.granted",
            "staking.claimed",
            "staking.early_withdrawn",
            "staking.opened",
            "store.viewed",
            "tradein.completed",
            "trial.redeemed",
            "trial.started",
            "voucher.claimed",
            "wallet.reinvest");

    static final Set<String> RECORD_ONLY_EVENT_TYPES = java.util.stream.Stream.concat(
            UNRESTRICTED_RECORD_TYPES.stream(), EventOutboxMapper.RECORD_ONLY_SOURCES.keySet().stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** A record-only fact is left dispatchable for this long before retiring. */
    static final int RECORD_ONLY_GRACE_MINUTES = 15;

    /**
     * Retires record-only facts that no dispatcher can ever deliver. Bounded per
     * call so a large historical backlog drains over several ticks without
     * holding a long transaction or starving genuine delivery work.
     */
    public int retireRecordOnlyPending(int limit) {
        return mapper.retireRecordOnlyPending(List.copyOf(RECORD_ONLY_EVENT_TYPES), RECORD_ONLY_GRACE_MINUTES,
                normalizeLimit(limit), "EVENT_RECORDED_NO_BUS_CONSUMER", STATUS_RECORDED, STATUS_PENDING, STATUS_FAILED);
    }

    /** The one C1 type whose audit link decides whether it is dispatchable. */
    static final String C1_PROFILE_VIEW_EVENT_TYPE = "ADMIN_USER_PROFILE_VIEWED";

    /**
     * Retires legacy C1 profile-view facts that can never be delivered: the
     * dispatch scan refuses to select a profile fact without its
     * {@code C1-VIEW-<eventId>} audit row (the consumer would reject it), and the
     * type has a real bus consumer so it may not join the record-only set.
     * Without this terminal sweep those rows sit in PENDING forever — neither
     * deliverable nor retryable — which is what kept A3 reporting a permanently
     * growing oldest-wait with a non-zero unlinked count.
     *
     * <p>Producers link the audit row in the same transaction as the publish, so
     * only historical rows can match. The reason string keeps the distinction
     * auditable instead of presenting them as ordinary delivered facts.
     */
    public int retireUnlinkedC1ProfileEvidence(int limit) {
        return mapper.retireUnlinkedC1ProfileEvidence(C1_PROFILE_VIEW_EVENT_TYPE, RECORD_ONLY_GRACE_MINUTES,
                normalizeLimit(limit), "C1_AUDIT_EVIDENCE_UNLINKED", STATUS_RECORDED, STATUS_PENDING, STATUS_FAILED);
    }

    /**
     * Requeues an already published fact only after the canonical H3 consumer
     * recorded a binding wait and an active PC-owned binding now exists.
     */
    public int requeuePublishedPendingBinding(String eventType, String consumerGroup) {
        return mapper.requeuePublishedPendingBinding(
                eventType, consumerGroup, STATUS_PENDING_BINDING, STATUS_PENDING, STATUS_PUBLISHED);
    }
    private String toEnvelopeJson(
            String eventId,
            String eventName,
            String phase,
            int accountAgeMonths,
            String cohort,
            boolean serverAuthoritative,
            int schemaRevision,
            ObjectNode payload,
            LocalDateTime occurredAt) {
        try {
            ObjectNode envelope = payload.deepCopy();
            envelope.put("event_id", eventId);
            envelope.put("event_name", eventName);
            envelope.put("ts", occurredAt == null
                    ? System.currentTimeMillis()
                    : occurredAt.atZone(BUSINESS_ZONE).toInstant().toEpochMilli());
            if (!envelope.has("user_id")) envelope.putNull("user_id");
            if (!envelope.has("anon_id")) envelope.putNull("anon_id");
            if (!envelope.has("session_id")) envelope.putNull("session_id");
            envelope.put("phase", phase);
            envelope.put("account_age_months", accountAgeMonths);
            envelope.put("cohort", cohort);
            if (!envelope.has("ref")) envelope.putNull("ref");
            if (!envelope.has("source")) envelope.putNull("source");
            if (!envelope.hasNonNull("platform")) envelope.put("platform", "server");
            if (!envelope.hasNonNull("app_version")) envelope.put("app_version", "backend");
            if (!envelope.hasNonNull("locale")) envelope.put("locale", "und");
            envelope.put("is_server_authoritative", serverAuthoritative);
            if (schemaRevision > 0) envelope.put("schema_revision", schemaRevision);
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new BizException("Failed to serialize outbox payload");
        }
    }

    private ObjectNode payloadObject(Object payload) {
        JsonNode converted = objectMapper.valueToTree(payload);
        if (converted != null && converted.isObject()) {
            return (ObjectNode) converted.deepCopy();
        }
        ObjectNode object = objectMapper.createObjectNode();
        object.set("value", converted == null ? objectMapper.nullNode() : converted);
        return object;
    }

    private void addCanonicalAliases(ObjectNode payload) {
        List<String> fields = new java.util.ArrayList<>();
        payload.fieldNames().forEachRemaining(fields::add);
        for (String field : fields) {
            String canonical = snakeCase(field);
            if (!canonical.equals(field) && !payload.has(canonical)) {
                payload.set(canonical, payload.get(field));
            }
        }
    }

    private void validateAnalyticsPayload(String eventName, ObjectNode payload) {
        List<EventOutboxMapper.SchemaPropertyGateRow> propertyRows = mapper.listActiveProperties(eventName);
        Map<String, EventOutboxMapper.SchemaPropertyGateRow> properties = new HashMap<>();
        for (EventOutboxMapper.SchemaPropertyGateRow row : propertyRows) {
            properties.put(row.propertyName(), row);
        }

        Set<String> checked = new HashSet<>();
        payload.fields().forEachRemaining(entry -> {
            String propertyName = snakeCase(entry.getKey());
            if (!checked.add(propertyName) || COMMON_FIELDS.contains(propertyName)) {
                return;
            }
            if (containsRawPii(propertyName)) {
                throw validation("A4_EVENT_PAYLOAD_PII_REJECTED");
            }
            EventOutboxMapper.SchemaPropertyGateRow schemaProperty = properties.get(propertyName);
            if (schemaProperty == null) {
                throw validation("A4_SCHEMA_PROPERTY_NOT_REGISTERED");
            }
            if (!matchesType(entry.getValue(), schemaProperty.propertyType())) {
                throw validation("A4_SCHEMA_PROPERTY_TYPE_MISMATCH");
            }
        });

        for (EventOutboxMapper.SchemaPropertyGateRow row : propertyRows) {
            if (!row.requiredField() || COMMON_FIELDS.contains(row.propertyName())) {
                continue;
            }
            JsonNode value = payload.get(row.propertyName());
            if (value == null || value.isNull()) {
                throw validation("A4_SCHEMA_REQUIRED_PROPERTY_MISSING");
            }
        }
        WithdrawalSettlementEventContract.validate(eventName, payload);
    }

    private boolean matchesType(JsonNode value, String propertyType) {
        if (value == null || value.isNull()) {
            return true;
        }
        return switch (propertyType == null ? "" : propertyType.toLowerCase(Locale.ROOT)) {
            case "string", "enum" -> value.isTextual();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "timestamp" -> value.isTextual() || value.isIntegralNumber();
            case "id" -> value.isTextual() || value.isIntegralNumber();
            case "json" -> true;
            default -> false;
        };
    }

    private boolean containsRawPii(String propertyName) {
        boolean identifier = propertyName.contains("phone") || propertyName.contains("mobile")
                || propertyName.contains("address") || propertyName.contains("email");
        boolean pseudonymized = propertyName.endsWith("_hash") || propertyName.endsWith("_id");
        return identifier && !pseudonymized;
    }

    private BizException validation(String message) {
        return new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), message);
    }

    private EventMetadata metadata(String eventType) {
        String canonical = eventType == null ? "" : eventType.trim().toLowerCase(Locale.ROOT);
        if (canonical.matches("^[a-z][a-z0-9_]*\\.[a-z0-9]+(?:_[a-z0-9]+)*$")) {
            return analytics(canonical, "registry");
        }
        String normalized = eventType == null ? "UNKNOWN" : eventType.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            // Keep the stable delivery type consumed by H3 while governing the same
            // durable fact under A4's canonical learn-domain schema.
            case "LEARNING_COURSE_COMPLETED" -> analytics("learn.course_completed", "learn");
            case "ADMIN_J3_TAMPER_CONFIG_CHANGED" -> analytics("admin.tamper_config_changed", "phase_admin");
            case "ADMIN_KILLSWITCH_TOGGLED", "J1_KILLSWITCH_CHANGED" -> analytics("admin.killswitch_toggled", "phase_admin");
            case "J2_GEO_POLICY_CHANGED" -> analytics("admin.geo_policy_changed", "phase_admin");
            case "RISK_TAMPER_DETECTED" -> analytics("risk.tamper_detected", "risk");
            case "RISK_MULTI_ACCOUNT_FLAGGED" -> analytics("risk.multi_account_flagged", "risk");
            case "RISK_MULTI_ACCOUNT_INCIDENT_CREATED" -> analytics("risk.multi_account_incident_created", "risk");
            default -> {
                if (normalized.startsWith("ADMIN_")) {
                    yield analytics("admin." + snake(normalized.substring("ADMIN_".length())), "phase_admin");
                }
                if (normalized.startsWith("RISK_")) {
                    yield analytics("risk." + snake(normalized.substring("RISK_".length())), "risk");
                }
                if (normalized.startsWith("J1_") || normalized.startsWith("J2_")) {
                    yield analytics("admin." + snake(normalized.substring(3)), "phase_admin");
                }
                String domain = normalized.startsWith("JANUS_") ? "device" : "internal";
                yield new EventMetadata(domain + "." + snake(normalized), "internal", false);
            }
        };
    }

    private EventMetadata analytics(String eventName, String familyKey) {
        return new EventMetadata(eventName, familyKey, true);
    }

    private String snake(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
    }

    private String snakeCase(String value) {
        return snake(value.replaceAll("([a-z0-9])([A-Z])", "$1_$2"));
    }

    private String currentCohort() {
        LocalDate today = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(java.time.Instant.now());
        WeekFields weekFields = WeekFields.ISO;
        return String.format(Locale.ROOT, "%d-W%02d",
                today.get(weekFields.weekBasedYear()), today.get(weekFields.weekOfWeekBasedYear()));
    }

    private record EventMetadata(String eventName, String familyKey, boolean analyticsEvent) {
    }

    private String clip(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return "Unknown outbox delivery error";
        }
        return errorMessage.length() <= MAX_ERROR_LENGTH ? errorMessage : errorMessage.substring(0, MAX_ERROR_LENGTH);
    }

    private int normalizeLimit(int limit) {
        return Math.max(1, Math.min(limit, MAX_LIMIT));
    }

    /** Maps each FAQ to the server operator of the event that matches its exact current version. */
    public Map<String, String> findLatestSupportFaqOperators(
            java.util.Collection<EventOutboxMapper.SupportFaqVersion> refs) {
        if (refs == null || refs.isEmpty()) {
            return Map.of();
        }
        List<EventOutboxMapper.SupportFaqEventOperator> rows = mapper.findLatestSupportFaqEventOperators(refs);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new HashMap<>();
        rows.forEach(row -> result.put(row.faqId(), row.operator()));
        return result;
    }
}
