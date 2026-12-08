package ffdd.opsconsole.shared.idempotency;

import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminIdempotencyService {
    private static final Duration DEFAULT_TTL = Duration.ofHours(24);
    private static final Set<String> M3_CHANGE_SCOPES = Set.of(
            "M3_CONVERSATION_STATUS", "M3_CONVERSATION_ARCHIVE", "M3_CONVERSATION_ARCHIVE_BATCH",
            "M3_CUSTOMER_TAG_ADD", "M3_CUSTOMER_TAG_REMOVE", "M3_CUSTOMER_NOTE_ADD", "M3_CUSTOMER_NOTE_REMOVE");

    public static boolean m3ChangeReceiptScope(String scope) {
        int actorSeparator = scope.indexOf(':');
        return actorSeparator > 0 && M3_CHANGE_SCOPES.contains(scope.substring(0, actorSeparator));
    }
    /** Must stay aligned with nx_admin_idempotency_record.idempotency_key VARCHAR(128). */
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private final AdminIdempotencyTransactionExecutor transactionExecutor;
    private final Clock clock;

    public <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType, Supplier<T> action) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, false);
    }

    /** For commands that lock a bounded evidence range and must reject phantom facts. */
    public <T> T executeRepeatableRead(String scope, String idempotencyKey, String requestHash, Class<T> responseType, Supplier<T> action) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, false, true);
    }

    /** Financial intents can be recovered long after the processing lease expires. */
    public <T> T executeRetained(String scope, String idempotencyKey, String requestHash, Class<T> responseType, Supplier<T> action) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, true);
    }

    /** The action owns independent commits; failure to retain its receipt must never authorize another execution. */
    public <T> T executeRetainedIndependent(String scope, String key, String requestHash, Class<T> responseType, Supplier<T> action) {
        return execute(scope, key, requestHash, responseType, action, true, false, AdminCommandOrigin.current(scope), true);
    }

    /** Retain the financial result while fencing a bounded, shared evidence range. */
    public <T> T executeRetainedRepeatableRead(String scope, String idempotencyKey, String requestHash, Class<T> responseType, Supplier<T> action) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, true, true);
    }

    /** Typed collection commands supply an exact business target, never a collection-wide fence. */
    public <T> T executeBound(String scope, String key, String requestHash, Class<T> responseType,
                              String readAuthority, String target, Supplier<T> action) {
        return execute(scope, key, requestHash, responseType, action, true, false,
                AdminCommandOrigin.current(scope, readAuthority, target));
    }

    public <T> T executeRobotBackfill(long owner, String key, String requestHash, Class<T> responseType,
                                     Supplier<T> action) {
        String scope = "C7_ROBOT_EARNINGS_BACKFILL:" + owner;
        String normalizedKey = normalizeIdempotencyKey(key);
        var origin = AdminCommandOrigin.current(scope, "user_c7_read", Long.toString(owner));
        var expiresAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS).plus(DEFAULT_TTL);
        var claim = transactionExecutor.claimRobotBackfill(scope, normalizedKey, requestHash, expiresAt,
                responseType, origin);
        return claim.executeAction()
                ? transactionExecutor.runRobotBackfill(claim.recordId(), requestHash, expiresAt, responseType, origin, action)
                : claim.replayResponse();
    }

    public <T> T executeBoundTargets(String scope, String key, String requestHash, Class<T> responseType,
                                     String readAuthority, java.util.List<AdminCommandOrigin.Target> targets,
                                     Supplier<T> action) {
        return execute(scope, key, requestHash, responseType, action, true, false,
                AdminCommandOrigin.current(scope, readAuthority, null, targets));
    }

    /** A2 decision commands store their authenticated submitter even though A2 has no read authority. */
    public <T> T executeOwned(String scope, String key, String requestHash, Class<T> responseType,
                              long actorId, java.util.List<AdminCommandOrigin.Target> targets,
                              Supplier<T> action) {
        AdminCommandOrigin origin = new AdminCommandOrigin(actorId, null, null, null, null, targets);
        return execute(scope, key, requestHash, responseType, action, true, false, origin, false);
    }

    /** A2 decision commands keep their trusted origin read authority and targets when the proposal provenance is known. */
    public <T> T executeOwned(String scope, String key, String requestHash, Class<T> responseType,
                              long actorId, String readAuthority, java.util.List<AdminCommandOrigin.Target> targets,
                              Supplier<T> action) {
        AdminCommandOrigin origin = AdminCommandOrigin.a2Decision(actorId, readAuthority, targets);
        return execute(scope, key, requestHash, responseType, action, true, false, origin, false);
    }


    /** An A2 approval can record a verified recheck outcome only after its replay transaction rolls back. */
    public <T> T executeA2Approval(String key, String requestHash, Class<T> responseType, long actorId,
                                   String readAuthority, java.util.List<AdminCommandOrigin.Target> targets,
                                   Supplier<T> action, Function<RuntimeException, Runnable> recheckFinalizer) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A2 approval must own its replay transaction");
        }
        AdminCommandOrigin origin = AdminCommandOrigin.a2Decision(actorId, readAuthority, targets);
        return execute("A2_COMMAND", key, requestHash, responseType, action, true, false, origin, false,
                recheckFinalizer);
    }

    /** Read-only recovery information. Callers must derive the scope from the authenticated actor. */
    public RecoveryStatus recoveryStatus(String scope, String idempotencyKey, String requestHash) {
        return transactionExecutor.recoveryStatus(normalizeScope(scope), normalizeIdempotencyKey(idempotencyKey),
                normalizeRequired(requestHash, "IDEMPOTENCY_REQUEST_HASH_REQUIRED"));
    }

    public enum RecoveryStatus { SUCCEEDED, FAILED, PROCESSING, UNKNOWN, NOT_FOUND, MISMATCH,
        CONFIRMED_SUCCEEDED, CONFIRMED_NOT_EXECUTED }

    /** Reads an owned receipt without reclaiming even an expired key. Callers must project only safe fields. */
    public <T> RecoveryResult<T> recoveryResult(String scope, String idempotencyKey, String requestHash,
                                               Class<T> responseType) {
        return transactionExecutor.recoveryResult(normalizeScope(scope), normalizeIdempotencyKey(idempotencyKey),
                normalizeRequired(requestHash, "IDEMPOTENCY_REQUEST_HASH_REQUIRED"), responseType);
    }

    public record RecoveryResult<T>(RecoveryStatus status, T response) {}

    /** Callers must bind both the scope to the actor and the retained response to the requested resource. */
    public ActiveReceipt retainedReceipt(String scope, String key) {
        return transactionExecutor.retainedReceipt(normalizeScope(scope), normalizeIdempotencyKey(key));
    }

    public record ActiveReceipt(long recordId, String requestHash) {}

    /** Locates an unexpired successful receipt without returning its response. */
    public ActiveReceipt activeReceipt(String scope, String idempotencyKey) {
        return transactionExecutor.activeReceipt(normalizeScope(scope), normalizeIdempotencyKey(idempotencyKey));
    }

    public record ActiveRequest(String requestHash, LocalDateTime updatedAt, boolean hasReceipt) {}

    public String retainedRequestHash(String scope, String idempotencyKey) {
        return transactionExecutor.retainedRequestHash(normalizeScope(scope), normalizeIdempotencyKey(idempotencyKey));
    }

    /** Probes an active key without claiming it. Command validation handles malformed keys. */
    public ActiveRequest activeRequest(String scope, String idempotencyKey) {
        if (!StringUtils.hasText(idempotencyKey) || idempotencyKey.trim().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            return null;
        }
        return transactionExecutor.activeRequest(normalizeScope(scope), idempotencyKey.trim());
    }

    /** Replays an active success without claiming a key. Callers must bind the request hash to the actor. */
    public <T> T replayActiveSuccess(String scope, String key, String requestHash, Class<T> responseType) {
        if (!StringUtils.hasText(key) || key.trim().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            return null;
        }
        return transactionExecutor.replayActiveSuccess(normalizeScope(scope), key.trim(), requestHash, responseType);
    }

    private <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType,
                          Supplier<T> action, boolean retainSuccess) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, retainSuccess, false);
    }

    private <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType,
                          Supplier<T> action, boolean retainSuccess, boolean repeatableRead) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, retainSuccess, repeatableRead,
                AdminCommandOrigin.current(scope));
    }

    private <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType,
                          Supplier<T> action, boolean retainSuccess, boolean repeatableRead, AdminCommandOrigin origin) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, retainSuccess, repeatableRead, origin, false);
    }

    private <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType,
                          Supplier<T> action, boolean retainSuccess, boolean repeatableRead, AdminCommandOrigin origin,
                          boolean independentAction) {
        return execute(scope, idempotencyKey, requestHash, responseType, action, retainSuccess, repeatableRead, origin,
                independentAction, null);
    }

    private <T> T execute(String scope, String idempotencyKey, String requestHash, Class<T> responseType,
                          Supplier<T> action, boolean retainSuccess, boolean repeatableRead, AdminCommandOrigin origin,
                          boolean independentAction, Function<RuntimeException, Runnable> recheckFinalizer) {
        String normalizedScope = normalizeScope(scope);
        String normalizedKey = normalizeIdempotencyKey(idempotencyKey);
        String normalizedHash = normalizeRequired(requestHash, "IDEMPOTENCY_REQUEST_HASH_REQUIRED");

        LocalDateTime expiresAt = LocalDateTime.now(clock)
                .truncatedTo(ChronoUnit.SECONDS)
                .plus(DEFAULT_TTL);
        AdminIdempotencyTransactionExecutor.Claim<T> claim = transactionExecutor.claimBound(
                normalizedScope, normalizedKey, normalizedHash, expiresAt, responseType, retainSuccess, origin);
        if (!claim.executeAction()) {
            return claim.replayResponse();
        }

        boolean joinedTransaction = TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive();
        AtomicReference<Object> businessRejection = new AtomicReference<>();
        AtomicReference<Integer> replayCompletion = recheckFinalizer == null ? null : new AtomicReference<>();
        Supplier<T> execution = recheckFinalizer == null ? action : () -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    replayCompletion.set(status);
                }
            });
            return action.get();
        };
        if (joinedTransaction) {
            // The success marker joins the caller's transaction. Its later rollback
            // restores the independently committed claim to PROCESSING. Finalize only
            // after rollback releases its locks; REQUIRES_NEW before then deadlocks.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_ROLLED_BACK || independentAction) return;
                    try {
                        transactionExecutor.markFailed(claim.recordId(), "EnclosingTransactionRolledBack",
                                businessRejection.get());
                    } catch (RuntimeException failure) {
                        // An uncertain outcome stays fenced; never make it retryable.
                        log.error("Could not finalize rolled-back idempotency claim {}", claim.recordId(), failure);
                    }
                }
            });
        }
        try {
            return independentAction ? transactionExecutor.runClaimedIndependent(claim.recordId(), execution)
                    : repeatableRead ? transactionExecutor.runClaimedRepeatableRead(claim.recordId(), execution)
                    : transactionExecutor.runClaimed(claim.recordId(), execution);
        } catch (RuntimeException ex) {
            if (replayCompletion != null && Integer.valueOf(TransactionSynchronization.STATUS_UNKNOWN).equals(replayCompletion.get())) {
                log.error("A2 approval transaction completion is unknown for {}", claim.recordId(), ex);
                throw conflictUnknownResult();
            }
            Object businessResponse = ex instanceof AdminCommandBusinessRejection rejection
                    ? rejection.response() : null;
            if (businessResponse == null && ex instanceof BizException businessError) {
                if ("A2_COMMAND".equals(normalizedScope)) {
                    Object errorData = businessError.errorData();
                    if (errorData != null) {
                        // Replay only the exception's existing structured rejection payload.
                        businessResponse = ApiResult.fail(businessError.getCode(), businessError.getMessage(), errorData);
                    }
                } else if (eventFailureReceiptScope(normalizedScope) || trialLifecycleReceiptScope(normalizedScope)
                        || (robotWalletPaymentReceiptScope(normalizedScope)
                            && !"PAYMENT_PASSWORD_VERSION_CONFLICT".equals(businessError.getMessage()))) {
                    int code = businessError.getCode();
                    String reason = businessError.getMessage();
                    if (code >= 400 && code < 500 && reason != null && reason.matches("[A-Z][A-Z0-9_]{0,127}")) {
                        // The original exception still rolls back the business action.
                        businessResponse = ApiResult.fail(code, reason,
                                eventFailureReceiptScope(normalizedScope) ? null : businessError.errorData());
                    }
                }
            }
            businessRejection.set(businessResponse);
            if (joinedTransaction || independentAction) throw ex;
            Runnable finalizeRecheck = recheckFinalizer == null ? null : recheckFinalizer.apply(ex);
            if (finalizeRecheck != null) {
                if (!Integer.valueOf(TransactionSynchronization.STATUS_ROLLED_BACK).equals(replayCompletion.get())) {
                    throw conflictUnknownResult();
                }
                try {
                    transactionExecutor.markA2RecheckFailed(claim.recordId(), businessResponse, finalizeRecheck);
                } catch (RuntimeException finalizationFailure) {
                    log.error("Could not finalize A2 approval recheck {}", claim.recordId(), finalizationFailure);
                    throw conflictUnknownResult();
                }
                throw ex;
            }
            try {
                String failure = robotWalletPaymentReceiptScope(normalizedScope)
                        && ex instanceof BizException business
                        && "PAYMENT_PASSWORD_VERSION_CONFLICT".equals(business.getMessage())
                        ? "PAYMENT_PASSWORD_VERSION_CONFLICT" : errorSummary(ex);
                transactionExecutor.markFailed(claim.recordId(), failure, businessResponse);
            } catch (RuntimeException markFailedError) {
                // Preserve the business/SQL root cause; persistence of failure metadata must never mask it.
                ex.addSuppressed(markFailedError);
            }
            throw ex;
        }
    }

    private BizException conflictUnknownResult() {
        return new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "IDEMPOTENCY_RESULT_UNKNOWN");
    }

    static boolean eventFailureReceiptScope(String scope) {
        return scope.startsWith("APP:EVENT_JOIN:USER:")
                || scope.startsWith("APP:EVENT_CLAIM:USER:")
                || scope.startsWith("H4_EVENT:");
    }

    static boolean salaryClaimReceiptScope(String scope) {
        return scope.startsWith("APP:VRANK_SALARY:USER:");
    }

    static boolean trialLifecycleReceiptScope(String scope) {
        return scope.startsWith("APP:TRIAL_START:USER:") || scope.startsWith("APP:TRIAL_CANCEL:USER:");
    }

    static boolean robotWalletPaymentReceiptScope(String scope) {
        return scope.startsWith("ROBOT_ORDER_PAY:") || scope.startsWith("ROBOT_ORDER_TRIAL_CONVERT:");
    }

    static boolean robotPromotionReceiptScope(String scope) {
        return scope.startsWith("ROBOT_ORDER_QUOTE:") || scope.startsWith("ROBOT_ORDER_CREATE:")
                || scope.startsWith("ROBOT_ORDER_CANCEL:");
    }

    private String errorSummary(RuntimeException ex) {
        // Exception text can contain request parameters, SQL fragments or an
        // upstream response. Durable idempotency metadata must be useful for
        // state recovery without becoming a second payload/audit store.
        return ex.getClass().getSimpleName();
    }

    private String normalizeScope(String scope) {
        String normalized = normalizeRequired(scope, "IDEMPOTENCY_SCOPE_REQUIRED")
                .toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9_.:-]", "_");
        if (normalized.length() > 96) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "IDEMPOTENCY_SCOPE_TOO_LONG");
        }
        return normalized;
    }

    private String normalizeIdempotencyKey(String value) {
        String normalized = normalizeRequired(value, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        if (normalized.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "IDEMPOTENCY_KEY_INVALID");
        }
        return normalized;
    }

    private String normalizeRequired(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), message);
        }
        return value.trim();
    }

}
