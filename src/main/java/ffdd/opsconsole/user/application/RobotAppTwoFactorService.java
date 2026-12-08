package ffdd.opsconsole.user.application;

import ffdd.opsconsole.auth.application.AppOtpPolicy;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.auth.dto.AppSecurityMutationResponse;
import ffdd.opsconsole.auth.dto.AppTwoFactorChallengeRequest;
import ffdd.opsconsole.auth.dto.AppTwoFactorUpdateRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "app-enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class RobotAppTwoFactorService {
    private static final int TTL_SECONDS = 600;
    private final RobotAppSessionService sessions;
    private final RobotAppOtpService otp;
    private final Clock clock;
    private final PlatformConfigFacade config;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-first-enabled:false}")
    private boolean phase2FirstEnabled;

    @Transactional(noRollbackFor = RobotAppSessionService.CurrentPasswordRejection.class)
    public Map<String, Object> challenge(Authentication auth, AppTwoFactorChallengeRequest request) {
        if (!phase2FirstEnabled && request != null && Boolean.TRUE.equals(request.enabled())) {
            throw new BizException(403, "ROBOT_OPERATION_FORBIDDEN");
        }
        if (request == null || request.enabled() == null || request.currentPassword() == null
                || request.currentPassword().isBlank()) throw new BizException(422, "CURRENT_PASSWORD_REQUIRED");
        long userId = Long.parseLong(auth.getName());
        String sessionId = RobotAppSessionService.sessionId(auth);
        String phone = sessions.requireCurrentPassword(userId, request.currentPassword());
        sessions.requireActiveSession(userId, sessionId);
        if (phone == null) throw new BizException(422, "USER_PHONE_INVALID");

        int cooldown = AppOtpPolicy.load(config).cooldownSeconds();
        Instant now = clock.instant();
        if (otp.issuedSince(userId, "SEC2FA", now.minusSeconds(cooldown)) > 0) {
            throw new BizException(429, "USER_OTP_SEND_RATE_LIMITED");
        }
        String challenge = prefix(request.enabled()) + UUID.randomUUID().toString().replace("-", "");
        otp.invalidate(userId, "SEC2FA");
        otp.issue(userId, "SEC2FA", sessionId, challenge, now.plusSeconds(TTL_SECONDS));
        return Map.of("challengeNo", challenge, "expiresInSeconds", TTL_SECONDS,
                "phoneMasked", "****" + phone.substring(phone.length() - 4), "resendAfterSeconds", cooldown);
    }

    @Transactional(noRollbackFor = RobotAppSessionService.CurrentPasswordRejection.class)
    public ApiResult<AppSecurityMutationResponse> update(Authentication auth, AppTwoFactorUpdateRequest request) {
        if (!phase2FirstEnabled && request != null && Boolean.TRUE.equals(request.enabled())) {
            return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
        }
        if (request == null || request.enabled() == null || request.currentPassword() == null
                || request.currentPassword().isBlank()) throw new BizException(422, "CURRENT_PASSWORD_REQUIRED");
        long userId = Long.parseLong(auth.getName());
        String sessionId = RobotAppSessionService.sessionId(auth);
        sessions.requireCurrentPassword(userId, request.currentPassword());
        sessions.requireActiveSession(userId, sessionId);

        String challenge = request.challengeNo() == null ? "" : request.challengeNo().trim();
        String code = request.code() == null ? "" : request.code().trim();
        if (!challenge.matches(prefix(request.enabled()) + "[a-f0-9]{32}") || !code.matches("[0-9]{6}")) {
            return ApiResult.fail(422, "USER_TWO_FACTOR_OTP_REQUIRED");
        }
        if (!otp.verify(userId, "SEC2FA", sessionId, challenge, code, AppOtpPolicy.securityVerifyAttempts(config))) {
            return ApiResult.fail(401, "USER_TWO_FACTOR_OTP_INVALID_OR_EXPIRED");
        }
        sessions.changeTwoFactor(userId, request.enabled());
        return ApiResult.ok(AppSecurityMutationResponse.twoFactor(request.enabled()));
    }

    private static String prefix(boolean enabled) { return enabled ? "SEC2FA-E-" : "SEC2FA-D-"; }
}
