package ffdd.opsconsole.device.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.device.application.ComputeV2ReadService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class AppComputeV2Controller {
    private final ComputeV2ReadService service;

    @GetMapping("/api/tasks/v2/assignments")
    public ApiResult<Map<String,Object>> assignments(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            var response = emptyRobotProjection();
            response.putAll(Map.of("protocolVersion", 2, "serverNow", Instant.now().toString(),
                    "devices", List.of(), "pendingEarned", List.of()));
            return ApiResult.ok(response);
        }
        return ApiResult.ok(service.assignments(userId(authentication)));
    }

    @GetMapping("/api/tasks/v2/settlements")
    public ApiResult<Map<String,Object>> settlements(@RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="20") String limit,Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (limit == null || !limit.matches("[0-9]{1,2}") || Integer.parseInt(limit) < 1 || Integer.parseInt(limit) > 50) {
                throw new BizException(422, "COMPUTE_V2_PAGE_INVALID");
            }
            if (cursor != null) throw new BizException(422, "COMPUTE_V2_CURSOR_INVALID");
            var response = emptyRobotProjection();
            response.put("records", List.of());
            response.put("nextCursor", null);
            return ApiResult.ok(response);
        }
        Long userId=userId(authentication);
        if (limit==null || !limit.matches("[0-9]{1,2}")) throw new BizException(422,"COMPUTE_V2_PAGE_INVALID");
        return ApiResult.ok(service.settlements(userId,cursor,Integer.parseInt(limit)));
    }

    @GetMapping("/api/tasks/v2/settlements/{batchNo}")
    public ApiResult<Map<String,Object>> settlement(@PathVariable String batchNo,Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            throw new BizException(404, "COMPUTE_V2_SETTLEMENT_NOT_FOUND");
        }
        return ApiResult.ok(service.settlement(userId(authentication),batchNo));
    }

    private Map<String, Object> emptyRobotProjection() {
        return new LinkedHashMap<>(Map.of("source", "server", "sourceEnvironment", "PRODUCTION", "runId", "",
                "serverCanonical", true, "deploymentScope", "TEST"));
    }

    private Long userId(Authentication authentication) {
        if (authentication==null || !authentication.isAuthenticated() || authentication.getPrincipal()==null
                || !(authentication.getDetails() instanceof Map<?,?> details) || !"USER".equals(details.get("subjectType")))
            throw new BizException(403,"USER_SUBJECT_REQUIRED");
        try {
            long value=Long.parseLong(String.valueOf(authentication.getPrincipal()));
            if (value>0) return value;
        } catch (NumberFormatException ignored) { }
        throw new BizException(403,"USER_SUBJECT_REQUIRED");
    }
}
