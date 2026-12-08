package ffdd.opsconsole.market.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;

import ffdd.opsconsole.market.application.AppStakingService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequiredArgsConstructor
public class AppStakingController {
    private final AppStakingService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotAccountService robots;

    @GetMapping("/api/config/staking/pools")
    public ApiResult<Map<String, Object>> pools() {
        return service.pools();
    }

    @GetMapping("/api/stakes")
    public ApiResult<Map<String, Object>> positions(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(required = false) String snapshotId,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robots == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return service.emptyPositions(robots.appWalletBalanceUsdt(Long.parseLong(authentication.getName())),
                    pageNum, pageSize, snapshotId);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.positionsSnapshot(userId, pageNum, pageSize, snapshotId);
    }

    @GetMapping("/api/stakes/open-status")
    public ApiResult<Map<String, Object>> openStatus(
            @RequestParam String tierKey,
            @RequestParam String amountUsdt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) return service.emptyOpenStatus(idempotencyKey, tierKey, amountUsdt);
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.openStatus(userId, idempotencyKey, tierKey, amountUsdt);
    }

    @PostMapping("/api/stakes")
    public ApiResult<Map<String, Object>> open(
            @RequestBody AppStakingService.OpenRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.open(userId, idempotencyKey, request);
    }

    @PostMapping("/api/stakes/{positionNo}/claim")
    public ApiResult<Map<String, Object>> claim(
            @PathVariable String positionNo,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.claim(userId, positionNo, idempotencyKey);
    }

    @PostMapping("/api/stakes/{positionNo}/early-withdraw")
    public ApiResult<Map<String, Object>> earlyWithdraw(
            @PathVariable String positionNo,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.earlyWithdraw(userId, positionNo, idempotencyKey);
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

    private ApiResult<Map<String, Object>> forbidden() {
        return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
    }
}
