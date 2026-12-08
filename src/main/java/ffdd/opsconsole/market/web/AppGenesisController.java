package ffdd.opsconsole.market.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;

import ffdd.opsconsole.market.application.AppGenesisService;
import ffdd.opsconsole.growth.application.H3WeeklyParticipationObservationService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import java.math.BigDecimal;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AppGenesisController {
    private final AppGenesisService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotAccountService robots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotQuestService robotQuests;
    private final H3WeeklyParticipationObservationService h3WeeklyParticipationObservationService;

    @GetMapping("/api/genesis/state")
    public ApiResult<Map<String, Object>> state() {
        return service.state();
    }

    @GetMapping("/api/genesis/account")
    public ApiResult<Map<String, Object>> account(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robots == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return service.accountWithoutHoldings(robots.appWalletBalanceUsdt(Long.parseLong(authentication.getName())));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.account(userId);
    }

    @GetMapping("/api/genesis/eligibility")
    public ApiResult<Map<String, Object>> eligibility(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) return ApiResult.fail(403, "GENESIS_PRODUCTION_USER_REQUIRED");
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.eligibility(userId);
    }

    @PostMapping("/api/genesis/secondary-market/observation")
    public ApiResult<Map<String, Object>> observeSecondaryMarket(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotQuests != null) {
            return robotQuests.observeGenesis(Long.parseLong(authentication.getName()));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : h3WeeklyParticipationObservationService.observeGenesisSecondaryMarket(userId);
    }

    @GetMapping("/api/genesis/holdings/{holdingNo}/commands/{operation}")
    public ApiResult<Map<String, Object>> commandStatus(
            @PathVariable String holdingNo,
            @PathVariable String operation,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestParam(required = false) BigDecimal priceUsdt,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.commandStatus(userId, operation, holdingNo, idempotencyKey, priceUsdt);
    }
    @PostMapping("/api/genesis/purchase")
    public ApiResult<Map<String, Object>> purchase(
            @RequestBody AppGenesisService.PurchaseRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) return ApiResult.fail(403, "GENESIS_PRODUCTION_USER_REQUIRED");
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.purchase(userId, idempotencyKey, request);
    }

    @PostMapping("/api/genesis/holdings/{holdingNo}/listing")
    public ApiResult<Map<String, Object>> list(
            @PathVariable String holdingNo,
            @RequestBody AppGenesisService.ListingRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.list(userId, holdingNo, idempotencyKey, request);
    }

    @DeleteMapping("/api/genesis/holdings/{holdingNo}/listing")
    public ApiResult<Map<String, Object>> cancel(
            @PathVariable String holdingNo,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.cancel(userId, holdingNo, idempotencyKey);
    }

    @PostMapping("/api/genesis/listings/{holdingNo}/buy")
    public ApiResult<Map<String, Object>> buy(
            @PathVariable String holdingNo,
            @RequestBody AppGenesisService.BuyRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.buyListing(userId, holdingNo, idempotencyKey, request);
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
