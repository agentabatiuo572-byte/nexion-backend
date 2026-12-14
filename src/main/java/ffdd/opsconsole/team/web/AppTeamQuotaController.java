package ffdd.opsconsole.team.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.AppTeamQuotaService;
import ffdd.opsconsole.user.application.RobotTeamReadService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/team")
@RequiredArgsConstructor
public class AppTeamQuotaController {
    private final AppTeamQuotaService service;

    @Autowired(required = false)
    private RobotTeamReadService robotTeam;

    @GetMapping("/quota")
    public ResponseEntity<ApiResult<Map<String, Object>>> quota(Authentication authentication,
            @RequestParam(name = "includeDisabled", defaultValue = "false") boolean includeDisabled) {
        ApiResult<Map<String, Object>> result = snapshot(authentication);
        if (result.getCode() != 0) return ResponseEntity.status(result.getCode()).body(result);
        // Older installed clients show the entry on every code=0 and only hide it
        // for this business signal. They accept the signal over HTTP 200.
        if (!includeDisabled && Boolean.FALSE.equals(result.getData().get("enabled"))) {
            return ResponseEntity.ok(ApiResult.fail(503, "TEAM_QUOTA_NOT_READY", result.getData()));
        }
        return ResponseEntity.ok(result);
    }

    private ApiResult<Map<String, Object>> snapshot(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robotTeam == null) throw new BizException(403, "USER_SUBJECT_REQUIRED");
            return robotTeam.quota(Long.parseLong(authentication.getName()));
        }
        Long userId = authenticatedUserId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : service.snapshot(userId);
    }

    private Long authenticatedUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try { long value = Long.parseLong(String.valueOf(authentication.getPrincipal())); return value > 0 ? value : null; }
        catch (NumberFormatException exception) { return null; }
    }
}
