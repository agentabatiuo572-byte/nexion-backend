package ffdd.opsconsole.user.application;

import ffdd.opsconsole.auth.application.AppOtpPolicy;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService.Change;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService.ChangeVerification;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService.Reset;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService.Setup;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService.State;
import ffdd.opsconsole.auth.mapper.PaymentPasswordMapper;
import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotPaymentPasswordService {
    private static final String KEY_FORMAT = "[A-Za-z0-9:_-]{8,128}";
    private static final String CHANGE_PROOF_INVALID = "PAYMENT_PASSWORD_CHANGE_PROOF_INVALID_OR_EXPIRED";
    private static final String RESET_PROOF_INVALID = "PAYMENT_PASSWORD_RESET_PROOF_INVALID_OR_EXPIRED";
    private static final String RESET_CODE_INVALID = "PAYMENT_PASSWORD_RESET_CODE_INVALID_OR_EXPIRED";

    private final JdbcTemplate db;
    private final Clock clock;
    private final PasswordEncoder passwords;
    private final RobotAccountService accounts;
    private final RobotAppOtpService otp;
    private final FinanceSensitiveDataCipher secrets;
    private final AdminIdempotencyService commands;
    private final PaymentPasswordMapper sharedPolicy;
    private final PlatformConfigFacade config;

    @Transactional(readOnly = true)
    public State state(long userId) {
        Credential credential = credential(userId);
        return state(userId, credential, policy());
    }

    public ApiResult<Map<String, Object>> setup(long userId, String key, Setup request) {
        if (request == null) throw new BizException(422, "PAYMENT_PASSWORD_REQUIRED");
        AppPaymentPasswordService.requireNew(request.newPassword(), request.confirmPassword());
        // All valid robots receive their initial PIN in C7 and the column is NOT NULL.
        return command(userId, "setup", key, request.newPassword(),
                () -> ApiResult.fail(409, "PAYMENT_PASSWORD_ALREADY_CONFIGURED"));
    }

    public ApiResult<?> changeVerify(long userId, String session, ChangeVerification request) {
        if (request == null || request.currentPassword() == null || request.expectedCredentialVersion() == null
                || request.attemptNo() == null) return ApiResult.fail(422, "PAYMENT_PASSWORD_REQUIRED", state(userId));
        if (!request.attemptNo().matches(KEY_FORMAT) || !request.currentPassword().matches("[0-9]{6}")) {
            return ApiResult.fail(422, "PAYMENT_PASSWORD_INVALID", state(userId));
        }
        String binding = binding(session, request.expectedCredentialVersion());
        String attemptBinding = binding + "|" + request.attemptNo();
        String proof = secrets.robotCommandFingerprint("pin-change-proof|" + userId + "|" + attemptBinding);
        String attemptHash = secrets.robotCommandFingerprint("pin-change-attempt|" + attemptBinding + "|" + request.currentPassword());
        ApiResult<?> result = commands.execute("ROBOT_PIN_VERIFY:" + userId, request.attemptNo(), attemptHash,
                ApiResult.class, () -> {
                    accounts.lockActiveAccount(userId);
                    var verification = verifyCurrent(userId, credential(userId), request.currentPassword(),
                            request.expectedCredentialVersion());
                    if (verification.getCode() != 0) return verification;
                    Instant expiresAt = clock.instant().plusSeconds(600);
                    otp.issue(userId, "PINCHANGE", binding, proof, expiresAt);
                    return ApiResult.ok();
                });
        if (result.getCode() != 0) return result;

        Instant expiresAt = otp.openExpiry(userId, "PINCHANGE", binding, proof);
        if (expiresAt == null || credential(userId).version() != request.expectedCredentialVersion()) {
            return ApiResult.fail(409, "PAYMENT_PASSWORD_ATTEMPT_ALREADY_USED", state(userId));
        }
        return ApiResult.ok(Map.of("changeProof", proof, "expiresAt", expiresAt));
    }

    public ApiResult<Map<String, Object>> change(long userId, String session, String key, Change request) {
        if (request == null) throw new BizException(422, "PAYMENT_PASSWORD_REQUIRED");
        AppPaymentPasswordService.requireNew(request.newPassword(), request.confirmPassword());
        if (request.attemptNo() == null || request.expectedCredentialVersion() == null) {
            throw new BizException(422, "PAYMENT_PASSWORD_REQUIRED");
        }
        if (!request.attemptNo().matches(KEY_FORMAT)) throw new BizException(422, "PAYMENT_PASSWORD_INVALID");

        String binding = binding(session, request.expectedCredentialVersion());
        String input = binding + "|" + request.attemptNo() + "|" + request.newPassword() + "|" + request.currentPassword()
                + "|" + request.changeProof();
        return command(userId, "change", key, input, () -> {
            Credential credential = credential(userId);
            if (request.changeProof() == null) {
                var verification = verifyCurrent(userId, credential, request.currentPassword(), request.expectedCredentialVersion());
                if (verification.getCode() != 0) return failure(verification);
            } else {
                if (request.currentPassword() != null || !request.changeProof().matches("[a-f0-9]{64}")
                        || credential.version() != request.expectedCredentialVersion()
                        || !otp.consumeProof(userId, "PINCHANGE", binding, request.changeProof())) {
                    return ApiResult.fail(422, CHANGE_PROOF_INVALID);
                }
                State state = state(userId, credential, policy());
                if (state.lockedUntil() != null) return ApiResult.fail(429, "PAYMENT_PASSWORD_LOCKED", stateFields(state));
            }
            if (passwords.matches(request.newPassword(), credential.hash())) {
                return ApiResult.fail(422, "PAYMENT_PASSWORD_NEW_MUST_DIFFER");
            }
            return update(userId, key, "change", request.newPassword());
        });
    }

    @Transactional
    public Map<String, Object> resetChallenge(long userId, String session) {
        accounts.lockActiveAccount(userId);
        Credential credential = credential(userId);
        String phone = recoveryPhone(credential);
        String challenge = "PINRESET-" + UUID.randomUUID().toString().replace("-", "");
        Instant expiresAt = clock.instant().plusSeconds(AppOtpPolicy.load(config).ttlSeconds());
        otp.issue(userId, "PINRESET", binding(session, credential.version()), challenge, expiresAt);
        return Map.of("challengeNo", challenge, "phoneMasked", "****" + phone.substring(phone.length() - 4),
                "resendAfterSec", 0, "expiresAt", expiresAt);
    }

    @Transactional
    public ApiResult<Map<String, Object>> resetVerify(long userId, String session, String challenge, String code) {
        if (challenge == null || !challenge.matches("PINRESET-[a-f0-9]{32}") || code == null || !code.matches("[0-9]{6}")) {
            return ApiResult.fail(422, "PAYMENT_PASSWORD_RESET_CODE_INVALID");
        }
        accounts.lockActiveAccount(userId);
        Credential credential = credential(userId);
        recoveryPhone(credential);
        String binding = binding(session, credential.version());
        if (!otp.verify(userId, "PINRESET", binding, challenge, code, AppOtpPolicy.load(config).maxVerifyAttempts())) {
            return ApiResult.fail(422, RESET_CODE_INVALID);
        }
        String proof = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        Instant expiresAt = clock.instant().plusSeconds(300);
        otp.issue(userId, "PINPROOF", binding, proof, expiresAt);
        return ApiResult.ok(Map.of("resetProof", proof, "expiresAt", expiresAt));
    }

    public ApiResult<Map<String, Object>> reset(long userId, String session, String key, Reset request) {
        if (request == null || request.resetProof() == null || request.resetProof().length() > 128) {
            throw new BizException(422, "PAYMENT_PASSWORD_RESET_PROOF_REQUIRED");
        }
        AppPaymentPasswordService.requireNew(request.newPassword(), request.confirmPassword());
        String input = session + "|" + request.expectedCredentialVersion() + "|" + request.resetProof() + "|" + request.newPassword();
        return command(userId, "reset", key, input, () -> {
            Credential credential = credential(userId);
            recoveryPhone(credential);
            if (request.expectedCredentialVersion() == null || credential.version() != request.expectedCredentialVersion()) {
                return ApiResult.fail(409, "PAYMENT_PASSWORD_VERSION_CONFLICT");
            }
            if (!otp.consumeProof(userId, "PINPROOF", binding(session, credential.version()), request.resetProof())) {
                return ApiResult.fail(422, RESET_PROOF_INVALID);
            }
            return update(userId, key, "reset", request.newPassword());
        });
    }

    public Map<String, Object> commandReceipt(long userId, String key) {
        requireKey(key);
        String scope = scope(userId);
        String hash = commands.retainedRequestHash(scope, key);
        if (hash == null) return Map.of("commandKey", key, "status", "NOT_SEEN", "canResumeSameKey", true);
        var recovered = commands.recoveryResult(scope, key, hash, CommandReceipt.class);
        var receipt = recovered.response();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("commandKey", key);
        answer.put("canResumeSameKey", false);
        if (receipt == null) {
            answer.put("status", recovered.status() == AdminIdempotencyService.RecoveryStatus.PROCESSING
                    ? "PROCESSING" : "INDETERMINATE");
            return answer;
        }
        var result = receipt.result();
        answer.put("kind", receipt.kind());
        answer.put("status", result.getCode() == 0 ? "SUCCEEDED" : "REJECTED");
        answer.put("receipt", result.getData());
        if (result.getCode() == 0) answer.put("state", result.getData().get("state"));
        else {
            answer.put("code", result.getCode());
            answer.put("message", result.getMessage());
        }
        return answer;
    }

    ApiResult<State> verifyWalletPin(long userId, String pin, Long version) {
        return verifyCurrent(userId, credential(userId), pin, version);
    }

    private ApiResult<State> verifyCurrent(long userId, Credential credential, String pin, Long version) {
        Policy policy = policy();
        State before = state(userId, credential, policy);
        if (pin == null || version == null) return ApiResult.fail(422, "PAYMENT_PASSWORD_REQUIRED", before);
        if (!pin.matches("[0-9]{6}")) return ApiResult.fail(422, "PAYMENT_PASSWORD_INVALID", before);
        if (credential.version() != version) return ApiResult.fail(409, "PAYMENT_PASSWORD_VERSION_CONFLICT", before);
        if (before.lockedUntil() != null) return ApiResult.fail(429, "PAYMENT_PASSWORD_LOCKED", before);
        if (passwords.matches(pin, credential.hash())) {
            db.update("DELETE FROM nx_robot_otp_challenge WHERE challenge_no=? AND user_id=?", guardKey(userId, credential), userId);
            return ApiResult.ok(state(userId, credential, policy));
        }
        recordPinFailure(userId, credential, policy);
        State after = state(userId, credential, policy);
        return after.lockedUntil() == null ? ApiResult.fail(422, "PAYMENT_PASSWORD_INCORRECT", after)
                : ApiResult.fail(429, "PAYMENT_PASSWORD_LOCKED", after);
    }

    private void recordPinFailure(long userId, Credential credential, Policy policy) {
        Instant now = clock.instant();
        String key = guardKey(userId, credential);
        Timestamp current = dbTime(now);
        db.update("""
                DELETE FROM nx_robot_otp_challenge WHERE user_id=? AND challenge_no LIKE 'PINTRY-%' AND expires_at<=?
                """, userId, current);
        db.update("""
                INSERT INTO nx_robot_otp_challenge(challenge_no,user_id,expires_at,attempts) VALUES(?,?,?,1)
                ON DUPLICATE KEY UPDATE attempts=attempts+1
                """, key, userId, dbTime(now.plusSeconds(policy.windowSeconds())));
        db.update("""
                UPDATE nx_robot_otp_challenge SET consumed=1,expires_at=?
                WHERE challenge_no=? AND user_id=? AND attempts>=?
                """, dbTime(now.plusSeconds(policy.lockSeconds())), key, userId, policy.maxAttempts());
    }

    private State state(long userId, Credential credential, Policy policy) {
        Instant now = clock.instant();
        var guards = db.query("""
                SELECT attempts,consumed,expires_at FROM nx_robot_otp_challenge
                WHERE challenge_no=? AND user_id=? AND expires_at>?
                """, (row, index) -> new State(true, credential.version(), row.getBoolean(2)
                ? row.getObject(3, LocalDateTime.class).atZone(clock.getZone()).toInstant() : null,
                row.getBoolean(2) ? 0 : Math.max(0, policy.maxAttempts() - row.getInt(1)), now),
                guardKey(userId, credential), userId, dbTime(now));
        return guards.isEmpty() ? new State(true, credential.version(), null, policy.maxAttempts(), now) : guards.get(0);
    }

    private ApiResult<Map<String, Object>> update(long userId, String key, String kind, String newPassword) {
        db.update("UPDATE nx_robot_account SET payment_pin_hash=? WHERE id=?", passwords.encode(newPassword), userId);
        db.update("DELETE FROM nx_robot_otp_challenge WHERE user_id=? AND challenge_no LIKE 'PINTRY-%'", userId);
        db.update("""
                INSERT INTO nx_robot_operation(user_id,actor,action,after_value,command_key)
                VALUES (?,?,'PASSWORDS',JSON_OBJECT('paymentPinReset',CAST('true' AS JSON),'operation',?),?)
                """, userId, "user:" + userId, kind, key);
        return ApiResult.ok(Map.of("commandKey", key, "status", "SUCCEEDED", "state", state(userId)));
    }

    private ApiResult<Map<String, Object>> command(long userId, String kind, String key, String material,
            Supplier<ApiResult<Map<String, Object>>> action) {
        requireKey(key);
        String fingerprint = secrets.robotCommandFingerprint("pin-command|" + userId + "|" + kind + "|" + material);
        return commands.executeRetained(scope(userId), key, fingerprint, CommandReceipt.class, () -> {
            accounts.lockActiveAccount(userId);
            return new CommandReceipt(kind, action.get());
        }).result();
    }

    private Credential credential(long userId) {
        return db.query("""
                SELECT r.payment_pin_hash,r.phone,1+COALESCE((
                  SELECT MAX(o.id) FROM nx_robot_operation o WHERE o.user_id=r.id AND o.action='PASSWORDS'
                    AND JSON_UNQUOTE(JSON_EXTRACT(o.after_value,'$.paymentPinReset'))='true'
                  ),0)
                FROM nx_robot_account r WHERE r.id=? AND r.enabled=1
                """, (row, index) -> new Credential(row.getString(1), row.getString(2), row.getLong(3)), userId)
                .stream().findFirst().orElseThrow(() -> new BizException(401, "USER_AUTH_REQUIRED"));
    }

    private String recoveryPhone(Credential credential) {
        if (credential.phone() == null) throw new BizException(422, "PAYMENT_PASSWORD_RECOVERY_UNAVAILABLE");
        return credential.phone();
    }

    private Policy policy() {
        var row = sharedPolicy.policy(false);
        if (row == null) throw new BizException(503, "PAYMENT_PASSWORD_POLICY_UNAVAILABLE");
        int attempts = ((Number) row.get("max_attempts")).intValue();
        int window = ((Number) row.get("window_minutes")).intValue();
        int lock = ((Number) row.get("lock_minutes")).intValue();
        if (attempts < 1 || attempts > 20 || window < 1 || window > 1440 || lock < 1 || lock > 1440) {
            throw new BizException(503, "PAYMENT_PASSWORD_POLICY_UNAVAILABLE");
        }
        return new Policy(attempts, window * 60, lock * 60);
    }

    private String binding(String session, long version) {
        return session + "|" + version;
    }

    private String guardKey(long userId, Credential credential) {
        return "PINTRY-" + RobotAppOtpService.digest(userId + "|" + credential.version()).substring(0, 32);
    }

    private Timestamp dbTime(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, clock.getZone()));
    }

    private String scope(long userId) {
        return "APP:PAYMENT:PASSWORD:ROBOT:" + userId;
    }

    private void requireKey(String key) {
        if (key == null || !key.matches(KEY_FORMAT)) throw new BizException(422, "PAYMENT_COMMAND_KEY_INVALID");
    }

    static ApiResult<Map<String, Object>> failure(ApiResult<State> failure) {
        return ApiResult.fail(failure.getCode(), failure.getMessage(), stateFields(failure.getData()));
    }

    private static Map<String, Object> stateFields(State state) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("configured", state.configured());
        data.put("credentialVersion", state.credentialVersion());
        data.put("lockedUntil", state.lockedUntil());
        data.put("remainingAttempts", state.remainingAttempts());
        data.put("serverTime", state.serverTime());
        return data;
    }

    private record Policy(int maxAttempts, int windowSeconds, int lockSeconds) {}
    private record Credential(String hash, String phone, long version) {}
    private record CommandReceipt(String kind, ApiResult<Map<String, Object>> result) {}
}
