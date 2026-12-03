package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.dto.BankChannelOperatorUpdateRequest;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class BankChannelOperatorPolicy {
    public static final String WITHDRAWAL_KEY = "finance.payout.vnd.operator-enabled";
    public static final String PURCHASE_KEY = "finance.purchase.payment.hdpay-bank.operator-enabled";
    public static final String WITHDRAWAL_SCOPE = "FINANCE:D7:CHANNEL_OPERATOR_UPDATE";
    public static final String PURCHASE_SCOPE = "D1:PURCHASE_BANK_CHANNEL_UPDATE";
    public static final String WITHDRAWAL_CHANGED = "D7_CHANNEL_OPERATOR_UPDATED";
    public static final String PURCHASE_CHANGED = "PURCHASE_BANK_CHANNEL_OPERATOR_UPDATED";
    public static final String STALE = "D7_CHANNEL_OPERATOR_VERSION_CONFLICT";
    public static final String COVERAGE_BELOW_REDLINE = "D7_TREASURY_COVERAGE_BELOW_REDLINE";
    public static final String COVERAGE_UNAVAILABLE = "D7_TREASURY_COVERAGE_UNAVAILABLE";

    private final PlatformConfigFacade config;
    private final ObjectMapper json;
    private final AuditLogService audit;
    private final AdminIdempotencyService commands;
    private final PayoutVndConfigService payoutVnd;

    public record State(boolean enabled, long version) {}

    public State withdrawal() {
        return state(config.activeValue(WITHDRAWAL_KEY));
    }

    public State purchase() {
        return state(config.activeValue(PURCHASE_KEY));
    }

    public State withdrawalForAdmission() {
        return state(config.activeValueForShare(WITHDRAWAL_KEY));
    }

    public State purchaseForAdmission() {
        return state(config.activeValueForShare(PURCHASE_KEY));
    }

    public ApiResult<State> closeWithdrawal(String idempotencyKey, BankChannelOperatorUpdateRequest request) {
        validate(request);
        if (request.enabled()) throw new BizException(409, "D7_CHANNEL_OPERATOR_APPROVAL_REQUIRED");
        return direct(WITHDRAWAL_KEY, WITHDRAWAL_SCOPE, idempotencyKey, request);
    }

    public ApiResult<State> updatePurchase(String idempotencyKey, BankChannelOperatorUpdateRequest request) {
        validate(request);
        return direct(PURCHASE_KEY, PURCHASE_SCOPE, idempotencyKey, request);
    }

    public ApiResult<Map<String, Object>> previewWithdrawalEnable(BankChannelOperatorUpdateRequest request) {
        validateEnable(request);
        State current = withdrawal();
        requireExpected(WITHDRAWAL_KEY, current, request);
        return ApiResult.ok(Map.of(
                "before", "v" + current.version() + " · 关闭",
                "after", "v" + (current.version() + 1) + " · 开放",
                "changes", List.of(Map.of("field", "operatorEnabled", "before", false, "after", true,
                        "unit", "boolean"))));
    }

    public ApiResult<?> replayWithdrawalEnable(String idempotencyKey, BankChannelOperatorUpdateRequest request) {
        if (!A2ReplayContext.isReplaying() || A2ReplayContext.operationId() == null) {
            return ApiResult.fail(409, "D7_CHANNEL_OPERATOR_APPROVAL_REQUIRED");
        }
        validateEnable(request);
        State current = state(config.activeValueForUpdate(WITHDRAWAL_KEY));
        requireExpected(WITHDRAWAL_KEY, current, request);
        var coverage = payoutVnd.validCoverageSnapshot();
        if (coverage == null) return ApiResult.fail(503, COVERAGE_UNAVAILABLE);
        if (coverage.redlineBreached()) return ApiResult.fail(409, COVERAGE_BELOW_REDLINE);
        return ApiResult.ok(write(WITHDRAWAL_KEY, current, request, idempotencyKey, A2ReplayContext.operationId()));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<State> direct(String key, String scope, String idempotencyKey,
                                    BankChannelOperatorUpdateRequest request) {
        String digest = HdPayPayoutDigest.sha(AdminActorResolver.subjectId() + "|" + request.enabled() + "|"
                + request.expectedValue() + "|" + request.expectedVersion() + "|" + request.reason().trim());
        return (ApiResult<State>) commands.executeBound(scope, idempotencyKey, digest, ApiResult.class,
                WITHDRAWAL_KEY.equals(key) ? "finance_d7_read" : "finance_d1_read", key, () -> {
                    State current = state(config.activeValueForUpdate(key));
                    requireExpected(key, current, request);
                    return ApiResult.ok(write(key, current, request, idempotencyKey, null));
                });
    }

    private State write(String key, State current, BankChannelOperatorUpdateRequest request, String idempotencyKey,
                        String operationId) {
        State next = new State(request.enabled(), current.version() + 1);
        String payload = json.createObjectNode().put("enabled", next.enabled()).put("version", next.version()).toString();
        config.upsertAdminValue(key, payload, "JSON", "finance", "Operator admission for new bank requests");
        boolean withdrawal = WITHDRAWAL_KEY.equals(key);
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action(withdrawal ? WITHDRAWAL_CHANGED : PURCHASE_CHANGED)
                .resourceType("BANK_CHANNEL_OPERATOR").resourceId(key).bizNo(operationId)
                .actorType("ADMIN").actorUsername(AdminActorResolver.resolve("system"))
                .riskLevel("CRITICAL").result("SUCCESS")
                .detail(Map.of("before", current, "after", next, "reason", request.reason().trim(),
                        "idempotencyKey", idempotencyKey.trim())).build());
        return next;
    }

    private State state(Optional<String> raw) {
        try {
            var value = json.readTree(raw.orElseThrow(
                    () -> new BizException(503, "BANK_CHANNEL_OPERATOR_CONFIG_MISSING")));
            var enabled = value.path("enabled");
            var version = value.path("version");
            if (!enabled.isBoolean() || !version.isIntegralNumber() || !version.canConvertToLong()
                    || version.longValue() < 1 || version.longValue() == Long.MAX_VALUE) throw unavailable();
            return new State(enabled.booleanValue(), version.longValue());
        } catch (JsonProcessingException invalid) {
            throw unavailable();
        }
    }

    private static BizException unavailable() {
        return new BizException(503, "BANK_CHANNEL_OPERATOR_CONFIG_UNAVAILABLE");
    }

    private static void validate(BankChannelOperatorUpdateRequest request) {
        if (request == null || request.enabled() == null || request.expectedValue() == null
                || request.expectedVersion() == null || request.expectedVersion() < 1
                || request.reason() == null || request.reason().trim().length() < 10
                || request.reason().trim().length() > 300) {
            throw new BizException(422, "BANK_CHANNEL_OPERATOR_REQUEST_INVALID");
        }
    }

    private static void validateEnable(BankChannelOperatorUpdateRequest request) {
        validate(request);
        if (!request.enabled() || request.expectedValue()) {
            throw new BizException(422, "D7_CHANNEL_OPERATOR_ENABLE_REQUIRED");
        }
    }

    private static void requireExpected(String key, State current, BankChannelOperatorUpdateRequest request) {
        if (current.enabled() != request.expectedValue() || current.version() != request.expectedVersion()) {
            throw new BizException(409, WITHDRAWAL_KEY.equals(key) ? STALE : "PURCHASE_BANK_CHANNEL_OPERATOR_VERSION_CONFLICT");
        }
        if (current.enabled() == request.enabled()) {
            throw new BizException(422, "BANK_CHANNEL_OPERATOR_NO_CHANGES");
        }
    }
}
