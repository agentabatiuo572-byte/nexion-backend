package ffdd.opsconsole.market.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.market.application.AppExchangeService;
import ffdd.opsconsole.market.application.RobotExchangeService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Map;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AppExchangeController {
    private final AppExchangeService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotExchangeService robots;

    @GetMapping("/api/config/exchange/caps")
    public ApiResult<Map<String,Object>> caps() { return service.caps(); }

    @GetMapping("/api/config/market/nex")
    public ApiResult<Map<String,Object>> market() { return service.market(); }

    @GetMapping("/api/market/nex")
    public ApiResult<Map<String,Object>> marketAlias() { return service.market(); }

    @GetMapping("/api/config/market/external")
    public ApiResult<Map<String,Object>> externalMarket() { return service.externalMarket(); }

    @GetMapping("/api/exchange")
    public ApiResult<Map<String,Object>> state(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String snapshotId,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots == null ? forbidden() : robots.state(Long.parseLong(authentication.getName()), pageNum, pageSize, snapshotId);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.state(userId, pageNum, pageSize, snapshotId);
    }

    @GetMapping("/api/exchange/recovery")
    public ApiResult<Map<String,Object>> recovery(@RequestParam String direction,
            @RequestParam BigDecimal fromAmount, @RequestParam(defaultValue="false") Boolean queueIfCapped,
            @RequestHeader(name="Idempotency-Key",required=false) String idempotencyKey,
            Authentication authentication) {
        var request = new AppExchangeService.SwapRequest(direction, fromAmount, queueIfCapped);
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots == null ? forbidden() : robots.recovery(Long.parseLong(authentication.getName()), idempotencyKey, request);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.recovery(userId, idempotencyKey, request);
    }

    @PostMapping("/api/exchange")
    public ApiResult<Map<String,Object>> swap(@RequestBody AppExchangeService.SwapRequest request,
            @RequestHeader(name="Idempotency-Key",required=false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robots == null) return forbidden();
            var result = robots.swap(Long.parseLong(authentication.getName()), idempotencyKey, request);
            if (result.getCode() != 0) throw new BizException(result.getCode(), result.getMessage());
            return result;
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.swap(userId,idempotencyKey,request);
    }

    @PostMapping("/api/exchange/{exchangeNo}/cancel")
    public ApiResult<Map<String,Object>> cancel(@PathVariable String exchangeNo,
            @RequestHeader(name="Idempotency-Key",required=false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.cancel(userId,exchangeNo,idempotencyKey);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?,?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long id = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return id > 0 ? id : null;
        } catch (NumberFormatException ex) { return null; }
    }
    private ApiResult<Map<String,Object>> forbidden() { return ApiResult.fail(403,"USER_SUBJECT_REQUIRED"); }
}
