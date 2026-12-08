package ffdd.opsconsole.content.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;

import ffdd.opsconsole.content.application.AppRiskDisclosureService;
import ffdd.opsconsole.content.domain.AppRiskDisclosureView;
import ffdd.opsconsole.content.dto.AppRiskDisclosureAckRequest;
import ffdd.opsconsole.content.dto.AppRiskDisclosureGateCheckRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/legal/risk-disclosure")
@RequiredArgsConstructor
public class AppRiskDisclosureController {
    private final AppRiskDisclosureService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotDisclosureReadService robotReads;

    public ApiResult<AppRiskDisclosureView> current(Authentication authentication) {
        return service.current(authenticatedUserId(authentication));
    }

    @GetMapping("/current")
    public ApiResult<AppRiskDisclosureView> current(Authentication authentication, @RequestParam(required = false) String locale) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robotReads == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return robotReads.current(Long.parseLong(authentication.getName()),
                    RobotAppSessionService.sessionId(authentication), locale);
        }
        return locale == null ? current(authentication) : service.current(authenticatedUserId(authentication), locale);
    }

    public ApiResult<AppRiskDisclosureView> publicCurrent(String country) {
        return service.publicCurrent(country);
    }

    @GetMapping("/public/current")
    public ApiResult<AppRiskDisclosureView> publicCurrent(@RequestParam(required = false) String country,
                                                         @RequestParam(required = false) String locale) {
        return locale == null ? publicCurrent(country) : service.publicCurrent(country, locale);
    }

    @PostMapping("/acknowledgment")
    public ApiResult<AppRiskDisclosureView> acknowledge(
            @RequestBody AppRiskDisclosureAckRequest request, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotReads.acknowledge(Long.parseLong(authentication.getName()),
                    RobotAppSessionService.sessionId(authentication), request);
        }
        return service.acknowledge(authenticatedUserId(authentication), request);
    }

    @PostMapping("/gates/{actionKey}/check")
    public ApiResult<Void> checkGate(
            @PathVariable String actionKey,
            @RequestBody(required = false) AppRiskDisclosureGateCheckRequest request,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotReads.checkGate(Long.parseLong(authentication.getName()), actionKey,
                    request == null ? null : request.operationId());
        }
        return service.checkGate(authenticatedUserId(authentication), actionKey,
                request == null ? null : request.operationId());
    }

    private Long authenticatedUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long userId = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return userId > 0 ? userId : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
