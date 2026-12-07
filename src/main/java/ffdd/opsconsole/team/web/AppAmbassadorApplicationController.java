package ffdd.opsconsole.team.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.team.application.AppAmbassadorApplicationService;
import ffdd.opsconsole.team.application.AppAmbassadorPolicyService;
import ffdd.opsconsole.user.application.RobotAmbassadorService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/team/ambassador-applications")
@RequiredArgsConstructor
public class AppAmbassadorApplicationController {
    private final AppAmbassadorApplicationService service;
    private final AppAmbassadorPolicyService policyService;
    @Autowired(required = false)
    private RobotAmbassadorService robots;

    @GetMapping("/policy")
    public ApiResult<Map<String, Object>> policy(Authentication authentication) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(policyService.view(policyService.requiredRobotPolicy()));
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : policyService.policy(userId);
    }

    @PostMapping
    public ApiResult<Map<String, Object>> submit(@RequestBody(required = false) Request request,
                                                  @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                  Authentication authentication) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            if (request == null) return ApiResult.fail(422, "AMBASSADOR_APPLICATION_INVALID");
            return ApiResult.ok(robots.submit(Long.parseLong(authentication.getName()),
                    request.eventDate(), request.city(), request.budgetUsdt(), request.bucket(), key));
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : service.submit(userId,
                request == null ? null : request.eventDate(), request == null ? null : request.city(),
                request == null ? null : request.budgetUsdt(), request == null ? null : request.bucket(), key);
    }

    @GetMapping("/latest")
    public ApiResult<Map<String, Object>> latest(Authentication authentication) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robots.latest(Long.parseLong(authentication.getName())));
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : service.latest(userId);
    }

    @GetMapping
    public ApiResult<Map<String, Object>> history(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            Authentication authentication) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robots.history(Long.parseLong(authentication.getName()), pageNum, pageSize));
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                : service.history(userId, pageNum, pageSize);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try { long value = Long.parseLong(String.valueOf(authentication.getPrincipal())); return value > 0 ? value : null; }
        catch (NumberFormatException ignored) { return null; }
    }

    public record Request(LocalDate eventDate, String city, BigDecimal budgetUsdt, String bucket) { }
}
