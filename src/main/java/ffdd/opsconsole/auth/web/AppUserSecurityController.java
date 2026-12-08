package ffdd.opsconsole.auth.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import org.springframework.beans.factory.annotation.Autowired;

import ffdd.opsconsole.auth.application.AppUserSecurityService;
import ffdd.opsconsole.auth.dto.AppPhoneBindingRequest;
import ffdd.opsconsole.auth.dto.UserRegistrationOtpRequest;
import ffdd.opsconsole.auth.dto.UserRegistrationOtpResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import ffdd.opsconsole.auth.application.AppPhoneNumberChangeService;
import ffdd.opsconsole.auth.dto.AppPasswordChangeRequest;
import ffdd.opsconsole.auth.dto.AppAccountDeletionRequest;
import ffdd.opsconsole.auth.dto.AppAccountDeletionCancelRequest;
import ffdd.opsconsole.auth.dto.AppSecurityMutationResponse;
import ffdd.opsconsole.auth.dto.AppSecurityStateResponse;
import ffdd.opsconsole.auth.dto.AppTwoFactorUpdateRequest;
import ffdd.opsconsole.auth.dto.AppTwoFactorChallengeRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/security")
@RequiredArgsConstructor
public class AppUserSecurityController {
    private final AppUserSecurityService securityService;
    private final AppPhoneNumberChangeService phoneNumberChangeService;
    private RobotAppSessionService robotSessions;
    @Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotAppTwoFactorService robotTwoFactor;

    @Autowired(required = false)
    void setRobotSessions(RobotAppSessionService robotSessions) {
        this.robotSessions = robotSessions;
    }

    public ApiResult<AppSecurityStateResponse> overview(Authentication authentication) {
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.overview(context.userId(), context.sessionId()));
    }

    @GetMapping
    public ApiResult<AppSecurityStateResponse> overview(Authentication authentication,
            @RequestParam(required = false) String cursor) {
        if (robotSessions != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robotSessions.security(authentication));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.overview(context.userId(), context.sessionId(), cursor));
    }

    @PostMapping("/password")
    public ApiResult<AppSecurityMutationResponse> changePassword(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String commandKey,
            @RequestBody(required = false) AppPasswordChangeRequest request) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobotSessions().changePassword(authentication, commandKey, request));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.changePassword(context.userId(), context.sessionId(), commandKey, request));
    }

    @PostMapping("/phone/challenge")
    public ApiResult<UserRegistrationOtpResponse> sendPhoneBindingChallenge(
            Authentication authentication, @RequestBody(required = false) UserRegistrationOtpRequest request,
            HttpServletRequest servletRequest) {
        UserContext context = requireUser(authentication);
        return securityService.sendPhoneBindingChallenge(context.userId(), request, servletRequest.getRemoteAddr());
    }

    @PostMapping("/phone")
    public ApiResult<Map<String, Object>> bindPhone(Authentication authentication,
            @RequestBody(required = false) AppPhoneBindingRequest request) {
        UserContext context = requireUser(authentication);
        return securityService.bindPhone(context.userId(), request);
    }

    @GetMapping("/phone-number")
    public ApiResult<Map<String, Object>> phoneNumberPolicy(Authentication authentication) {
        UserContext context = requireUser(authentication);
        return ApiResult.ok(phoneNumberChangeService.policy(context.userId()));
    }

    @PostMapping("/phone-number/challenge")
    public ApiResult<Map<String, Object>> startPhoneNumberChange(Authentication authentication,
            @RequestBody(required = false) PhoneNumberChangeStartRequest request) {
        UserContext context = requireUser(authentication);
        if (request == null) throw new BizException(422, "USER_PHONE_CHANGE_REQUEST_REQUIRED");
        return ApiResult.ok(phoneNumberChangeService.start(context.userId(), request.currentPassword(),
                request.countryCode(), request.phone()));
    }

    @PostMapping("/phone-number/confirm")
    public ApiResult<Map<String, Object>> confirmPhoneNumberChange(Authentication authentication,
            @RequestBody(required = false) PhoneNumberChangeConfirmRequest request) {
        UserContext context = requireUser(authentication);
        if (request == null) throw new BizException(422, "USER_PHONE_CHANGE_REQUEST_REQUIRED");
        return ApiResult.ok(phoneNumberChangeService.confirm(context.userId(), context.sessionId(),
                request.changeNo(), request.oldCode(), request.newCode()));
    }

    @GetMapping("/password/commands/{commandKey}")
    public ApiResult<AppSecurityMutationResponse> passwordCommandReceipt(
            Authentication authentication, @PathVariable String commandKey) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobotSessions().passwordCommand(authentication, commandKey));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.passwordCommandReceipt(context.userId(), context.sessionId(), commandKey));
    }

    @PutMapping("/two-factor")
    public ApiResult<AppSecurityMutationResponse> updateTwoFactor(
            Authentication authentication,
            @RequestBody(required = false) AppTwoFactorUpdateRequest request) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robotTwoFactor == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return robotTwoFactor.update(authentication, request);
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.updateTwoFactor(context.userId(), request));
    }

    @PostMapping("/two-factor/challenge")
    public ApiResult<Map<String, Object>> sendTwoFactorChallenge(
            Authentication authentication,
            @RequestBody(required = false) AppTwoFactorChallengeRequest request) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robotTwoFactor == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return ApiResult.ok(robotTwoFactor.challenge(authentication, request));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.sendTwoFactorChallenge(context.userId(), request));
    }

    @ExceptionHandler(AppUserSecurityService.TwoFactorChallengeCooldown.class)
    public ApiResult<Void> twoFactorChallengeCooldown(AppUserSecurityService.TwoFactorChallengeCooldown ex,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.RETRY_AFTER, Integer.toString(ex.retryAfterSeconds()));
        return ApiResult.fail(ex.getCode(), ex.getMessage());
    }

    @PostMapping("/sessions/{sessionId}/revoke")
    public ApiResult<AppSecurityMutationResponse> revokeSession(
            Authentication authentication,
            @PathVariable String sessionId) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobotSessions().revokeSession(authentication, sessionId));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.revokeSession(context.userId(), context.sessionId(), sessionId));
    }

    @PostMapping("/sessions/revoke-others")
    public ApiResult<AppSecurityMutationResponse> revokeOtherSessions(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobotSessions().revokeOthers(authentication));
        }
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.revokeOtherSessions(context.userId(), context.sessionId()));
    }

    private RobotAppSessionService requireRobotSessions() {
        if (robotSessions == null) throw new BizException(403, "ROBOT_OPERATION_FORBIDDEN");
        return robotSessions;
    }

    @GetMapping("/account-deletion")
    public ApiResult<Map<String, Object>> accountDeletionStatus(Authentication authentication) {
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.accountDeletionStatus(context.userId(), context.sessionId()));
    }

    @PostMapping("/account-deletion")
    public ApiResult<Map<String, Object>> requestAccountDeletion(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) AppAccountDeletionRequest request) {
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.requestAccountDeletion(
                context.userId(), context.sessionId(), idempotencyKey, request));
    }

    @PostMapping("/account-deletion/cancel")
    public ApiResult<Map<String, Object>> cancelAccountDeletion(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) AppAccountDeletionCancelRequest request) {
        UserContext context = requireUser(authentication);
        return ApiResult.ok(securityService.cancelAccountDeletion(
                context.userId(), context.sessionId(), idempotencyKey, request));
    }

    private UserContext requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        Object sessionValue = details.get("sessionId");
        String sessionId = sessionValue == null ? "" : String.valueOf(sessionValue);
        if (!StringUtils.hasText(sessionId)) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        try {
            long userId = Long.parseLong(authentication.getName());
            if (userId <= 0) throw new NumberFormatException("non-positive");
            return new UserContext(userId, sessionId.trim());
        } catch (RuntimeException ex) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
    }

    private record UserContext(Long userId, String sessionId) {
    }

    public record PhoneNumberChangeStartRequest(String currentPassword, String countryCode, String phone) {
    }

    public record PhoneNumberChangeConfirmRequest(String changeNo, String oldCode, String newCode) {
    }
}
