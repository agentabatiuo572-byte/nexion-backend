package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.finance.application.BankWithdrawalService;
import ffdd.opsconsole.finance.hdpay.HdPayClientIp;
import ffdd.opsconsole.shared.security.GatewaySecurityProperties;
import jakarta.servlet.http.HttpServletRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotBankWithdrawalService;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/withdrawals/bank")
public class BankWithdrawalController {
    private final BankWithdrawalService service;
    private final GatewaySecurityProperties gatewaySecurity;
    private RobotBankWithdrawalService robots;

    @Autowired(required = false)
    void setRobotBankWithdrawals(RobotBankWithdrawalService robots) {
        this.robots = robots;
    }

    @GetMapping("/config") public ApiResult<Map<String, Object>> config(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.config(robotId(auth)));
        return service.config(user(auth));
    }
    @GetMapping("/recovery") public ApiResult<Map<String, Object>> recovery(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.intent(robotId(auth)));
        return service.recovery(user(auth));
    }
    @PostMapping("/beneficiary/verify") public ApiResult<Map<String, Object>> verify(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) throw new BizException(410, "BANK_BENEFICIARY_VERIFICATION_NOT_REQUIRED");
        return service.verifyBeneficiary(user(auth));
    }
    @PostMapping("/beneficiary/otp") public ApiResult<Map<String, Object>> otp(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.sendOtp(robotId(auth)));
        return service.sendOtp(user(auth));
    }
    @PostMapping("/beneficiary") public ApiResult<Map<String, Object>> bind(Authentication auth,
            @RequestHeader("Idempotency-Key") String key, @RequestBody BankWithdrawalService.BindRequest request) {
        if (RobotAppSessionService.isRobot(auth)) return robots.bind(robotId(auth), request, key);
        return service.bind(user(auth), request, key);
    }
    @PostMapping("/beneficiary/bank") public ApiResult<Map<String, Object>> supplementBank(Authentication auth,
            @RequestHeader("Idempotency-Key") String key, @RequestBody BankSelectionRequest request) {
        if (RobotAppSessionService.isRobot(auth)) return robots.supplementBank(robotId(auth), request.bankCode(), key);
        return service.supplementBank(user(auth), request.bankCode(), key);
    }
    @PostMapping("/quotes") public ApiResult<Map<String, Object>> quote(Authentication auth, @RequestBody QuoteRequest request) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.quote(robotId(auth), request.amountUsdt()));
        return service.quote(user(auth), request.amountUsdt());
    }
    @GetMapping("/quotes/{quoteNo}") public ApiResult<Map<String, Object>> recover(Authentication auth, @PathVariable String quoteNo) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.recover(robotId(auth), quoteNo, false));
        return service.recoverQuote(user(auth), quoteNo);
    }
    @PostMapping("/quotes/{quoteNo}/abandon") public ApiResult<Map<String, Object>> abandon(Authentication auth, @PathVariable String quoteNo) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.recover(robotId(auth), quoteNo, true));
        return service.abandonQuote(user(auth), quoteNo);
    }
    @PostMapping("/orders") public ApiResult<Map<String, Object>> submit(Authentication auth,
            @RequestHeader("Idempotency-Key") String key, @RequestBody SubmitRequest request, HttpServletRequest httpRequest) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.submit(robotId(auth), request.quoteNo(), key));
        return service.submit(user(auth), request.quoteNo(), key, HdPayClientIp.resolve(httpRequest, gatewaySecurity));
    }
    @GetMapping("/orders/{orderNo}") public ApiResult<Map<String, Object>> get(Authentication auth, @PathVariable String orderNo) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(robots.order(robotId(auth), orderNo));
        return service.orderView(user(auth), orderNo);
    }

    private static long robotId(Authentication auth) {
        return Long.parseLong(auth.getName());
    }

    private long user(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(details.get("subjectType"))) throw new BizException(401, "USER_AUTH_REQUIRED");
        try { long id = Long.parseLong(String.valueOf(auth.getPrincipal())); if (id > 0) return id; }
        catch (NumberFormatException ignored) { }
        throw new BizException(401, "USER_AUTH_REQUIRED");
    }
    public record BankSelectionRequest(String bankCode) {}
    public record QuoteRequest(BigDecimal amountUsdt) {}
    public record SubmitRequest(String quoteNo) {}
}
