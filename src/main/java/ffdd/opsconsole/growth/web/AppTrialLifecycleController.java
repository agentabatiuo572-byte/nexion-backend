package ffdd.opsconsole.growth.web;

import ffdd.opsconsole.growth.application.AppTrialLifecycleService;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotTrialService;
import org.springframework.beans.factory.annotation.Autowired;
import ffdd.opsconsole.shared.api.ApiResult;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/trial")
@RequiredArgsConstructor
public class AppTrialLifecycleController {
    private final AppTrialLifecycleService service;
    private RobotTrialService robots;

    @Autowired(required = false)
    void setRobotTrials(RobotTrialService robotTrials) {
        this.robots = robotTrials;
    }

    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state(Authentication authentication) {
        Long userId = userId(authentication);
        if (RobotAppSessionService.isRobot(authentication)) return robots.state(Long.parseLong(authentication.getName()));
        return userId == null ? forbidden() : service.state(userId);
    }

    @GetMapping("/commands/{kind}")
    public ApiResult<Map<String, Object>> command(@PathVariable String kind,
                                                   @RequestParam(name = "commandKey", required = false) String commandKey,
                                                   Authentication authentication) {
        Long userId = userId(authentication);
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.command(Long.parseLong(authentication.getName()), kind, commandKey);
        }
        return userId == null ? forbidden() : service.command(userId, kind, commandKey);
    }

    @GetMapping("/purchase-options")
    public ApiResult<Map<String, Object>> purchaseOptions(Authentication authentication) {
        Long userId = userId(authentication);
        if (RobotAppSessionService.isRobot(authentication)) return robots.options(Long.parseLong(authentication.getName()));
        return userId == null ? forbidden() : service.purchaseOptions(userId);
    }

    @PostMapping("/start")
    public ApiResult<Map<String, Object>> start(
            @RequestBody(required = false) StartRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        StartRequest body = request == null ? new StartRequest(null, null, null, null) : request;
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.start(Long.parseLong(authentication.getName()), body.trialProductId(),
                    body.deviceName(), body.trialTermsVersion(), idempotencyKey);
        }
        return userId == null ? forbidden()
                : service.withProductImage(service.start(userId, body.paymentMethodId(), body.deviceName(),
                        body.trialProductId(), body.trialTermsVersion(), idempotencyKey));
    }

    @PostMapping("/cancel")
    public ApiResult<Map<String, Object>> cancel(
            @RequestBody(required = false) CancelRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        CancelRequest body = request == null ? new CancelRequest(null, null) : request;
        if (RobotAppSessionService.isRobot(authentication)) {
            return robots.cancel(Long.parseLong(authentication.getName()), body.claimNo(), body.reason(), idempotencyKey);
        }
        return userId == null ? forbidden()
                : service.withProductImage(service.cancel(userId, body.reason(), body.claimNo(), idempotencyKey));
    }

    @PostMapping("/extension")
    public ApiResult<Map<String, Object>> extension(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.withProductImage(service.extend(userId, idempotencyKey));
    }

    @PostMapping("/redeem-early")
    public ApiResult<Map<String, Object>> redeemEarly(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.redeemEarly(userId, idempotencyKey);
    }

    @PostMapping("/convert")
    public ApiResult<Map<String, Object>> convert(
            @RequestBody(required = false) ConvertRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        if (RobotAppSessionService.isRobot(authentication) && request != null) {
            return robots.convert(Long.parseLong(authentication.getName()), request.productNo(),
                    request.expectedAmountUsdt(), request.quoteVersion(), idempotencyKey,
                    new ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization(
                            request.paymentPassword(), request.credentialVersion(), request.attemptNo()));
        }
        return userId == null ? forbidden()
                : service.convert(userId,
                        request == null ? null : request.productNo(),
                        request == null ? null : request.expectedAmountUsdt(),
                        request == null ? null : request.quoteVersion(),
                        idempotencyKey,request==null ? null : new ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization(
                                request.paymentPassword(),request.credentialVersion(),request.attemptNo()));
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

    public record StartRequest(Long paymentMethodId, String deviceName, String trialProductId, String trialTermsVersion) {
    }

    public record CancelRequest(String reason, String claimNo) {
    }

    public record ConvertRequest(String productNo, BigDecimal expectedAmountUsdt, String quoteVersion,
                                 String paymentPassword,Long credentialVersion,String attemptNo) {
        @com.fasterxml.jackson.annotation.JsonProperty("paymentMethod")
        public void requireWalletMethod(String method){ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.requireWalletMethod(method);}
        public ConvertRequest(String productNo,BigDecimal expectedAmountUsdt,String quoteVersion) {
            this(productNo,expectedAmountUsdt,quoteVersion,null,null,null);
        }
        @Override public String toString() { return "ConvertRequest[REDACTED]"; }
    }
}
