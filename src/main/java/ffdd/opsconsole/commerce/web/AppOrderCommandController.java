package ffdd.opsconsole.commerce.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.promotion.web.PromotionItemImages;
import ffdd.opsconsole.commerce.application.AppOrderCommandService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.user.application.RobotOrderService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AppOrderCommandController {
    private final AppOrderCommandService service;
    private RobotOrderService robots;

    @Autowired(required = false)
    void setRobotOrders(RobotOrderService robots) {
        this.robots = robots;
    }

    @PostMapping({"/api/orders/{orderNo}/cancel", "/api/app/orders/{orderNo}/cancel"})
    @PromotionItemImages
    public ApiResult<Map<String, Object>> cancel(@PathVariable String orderNo,
                                                  @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                  Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.close(Long.parseLong(authentication.getName()), orderNo, key, false);
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : service.cancel(userId, orderNo, key);
    }

    @PostMapping({"/api/app/orders/{orderNo}/hide", "/api/orders/{orderNo}/hide"})
    public ApiResult<Map<String, Object>> hide(@PathVariable String orderNo,
                                                @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.close(Long.parseLong(authentication.getName()), orderNo, key, true);
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : service.hide(userId, orderNo, key);
    }

    @PostMapping({"/api/orders/{orderNo}/pay", "/api/app/orders/{orderNo}/pay"})
    @PromotionItemImages
    public ApiResult<Map<String, Object>> pay(@PathVariable String orderNo,
                                               @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                               @RequestBody(required = false) Authorization authorization,
                                               Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.pay(Long.parseLong(authentication.getName()), orderNo, key, authorization);
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : service.pay(userId, orderNo, key,authorization);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long id = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return id > 0 ? id : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
