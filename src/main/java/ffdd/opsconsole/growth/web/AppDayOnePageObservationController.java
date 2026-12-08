package ffdd.opsconsole.growth.web;

import ffdd.opsconsole.growth.application.H3DayOnePageObservationService;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.growth.application.RobotQuestService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated boundary for the fixed Day One read-only page observations. */
@RestController
@RequiredArgsConstructor
public class AppDayOnePageObservationController {
    private final H3DayOnePageObservationService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotQuestService robotQuests;

    @PostMapping("/api/growth/day-one/page-observations/{surface}")
    public ApiResult<Map<String, Object>> observe(@PathVariable String surface,
            @RequestBody(required = false) ProductObservation observation, Authentication authentication) {
        Long userId = userId(authentication);
        // Older App and Lite builds report the original S1 detail without a request body.
        String productNo = observation == null ? "stellarbox-s1" : observation.productNo();
        if (RobotAppSessionService.isRobot(authentication) && robotQuests != null) {
            return robotQuests.observeDayOne(Long.parseLong(authentication.getName()), surface, productNo);
        }
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : service.observe(userId, surface, productNo);
    }

    public record ProductObservation(String productNo) { }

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
