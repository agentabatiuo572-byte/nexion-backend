package ffdd.opsconsole.home.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.home.application.AppHomeOverviewService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotHomeOverviewService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/home")
@RequiredArgsConstructor
public class AppHomeOverviewController {
    private final AppHomeOverviewService service;

    @Autowired(required = false)
    private RobotHomeOverviewService robotHome;

    @GetMapping("/overview")
    public ApiResult<Map<String, Object>> overview(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robotHome == null) throw new BizException(403, "USER_SUBJECT_REQUIRED");
            String session = (String) ((Map<?, ?>) authentication.getDetails()).get("sessionId");
            return robotHome.overview(Long.parseLong(authentication.getName()), session);
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : service.overview(userId);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long value = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
