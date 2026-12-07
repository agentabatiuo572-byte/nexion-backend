package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.finance.purchase.*;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/app") @RequiredArgsConstructor @Slf4j
public class AppPurchasePaymentController {
    private final PurchasePaymentService service;
    private final PurchasePaymentPolicyService policy;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotOrderService robotOrders;
    @GetMapping("/purchase-payment-policy")
    public ApiResult<Map<String,Object>> policy(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) {
            var result = policy.current();
            var channels = ffdd.opsconsole.promotion.domain.PromotionValues.maps(result.get("channels"));
            channels.stream().filter(row -> {
                String method = String.valueOf(row.get("paymentMethod"));
                return "HDPAY_BANK".equals(method) || method.startsWith("CREGIS_USDT_");
            }).forEach(row -> row.put("configured", false));
            result.put("channels", channels);
            result.remove("orderPayUsdtRoute");
            result.remove("purchaseUsdtRoutes");
            return ApiResult.ok(result);
        }
        owner(auth);
        var result = policy.current();
        var channels = ffdd.opsconsole.promotion.domain.PromotionValues.maps(result.get("channels"));
        var bank = channels.stream().filter(row -> "HDPAY_BANK".equals(row.get("paymentMethod"))).findFirst();
        if (bank.isPresent() && Boolean.TRUE.equals(bank.get().get("configured")) && !service.bankPaymentAvailable()) {
            bank.get().put("configured", false);
            for (String field : List.of("channelFeeRatePct", "channelFeeFixed", "networkConfirmFeeUsdt")) {
                bank.get().put(field, null);
            }
            result.put("channels", channels);
        }
        if (service.orderUsdtTopupEnabled()) result.put("orderPayUsdtRoute", "WALLET_TOPUP");
        var purchaseUsdtRoutes = service.purchaseUsdtRoutes();
        if (!purchaseUsdtRoutes.isEmpty()) result.put("purchaseUsdtRoutes", purchaseUsdtRoutes);
        return ApiResult.ok(result);
    }

    @GetMapping("/orders/{orderNo}/usdt-topup")
    public ApiResult<Map<String,Object>> orderTopup(Authentication auth, @PathVariable String orderNo,
                                                   @RequestParam(required = false) String network) {
        long userId = owner(auth);
        if (!"BEP20".equals(network) && !"ERC20".equals(network)) {
            throw new BizException(400, "ORDER_TOPUP_NETWORK_INVALID");
        }
        try {
            return ApiResult.ok(service.orderTopupFacts(userId, orderNo, CregisNetwork.valueOf(network)));
        } catch (BizException unavailable) {
            if (unavailable.getCode() == 503) throw new BizException(503, "ORDER_TOPUP_READ_FAILED");
            throw unavailable;
        } catch (DataAccessException | TransactionException | IllegalStateException unavailable) {
            log.warn("Could not read the order top-up snapshot", unavailable);
            throw new BizException(503, "ORDER_TOPUP_READ_FAILED");
        }
    }
    @PostMapping("/purchase-payment-quotes")
    public ApiResult<Map<String,Object>> quote(Authentication auth,@RequestBody Map<String,Object> body){return ApiResult.ok(service.quote(owner(auth),body));}
    @PostMapping("/purchase-payment-intents")
    public ApiResult<Map<String,Object>> create(Authentication auth,@RequestHeader("Idempotency-Key") String key,@RequestBody Map<String,Object> body){
        return ApiResult.ok(service.create(owner(auth),key,String.valueOf(body.getOrDefault("paymentQuoteId",""))));
    }
    @GetMapping("/purchase-payment-intents/{intentNo}")
    public ApiResult<Map<String,Object>> get(Authentication auth,@PathVariable String intentNo){
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.fail(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return ApiResult.ok(service.get(owner(auth),intentNo));
    }
    /** B58-BE-01: 凭原付款单号的本人只读快照 —— 不 refresh、不查供应商、不建单、不扣款。 */
    // 独立静态前缀 snapshots，避免与 /by-order/{orderNo} 形成「两段、字面量位置不同」的等权匹配。
    @GetMapping("/purchase-payment-intents/snapshots/{intentNo}")
    public ApiResult<Map<String,Object>> snapshot(Authentication auth,@PathVariable String intentNo){
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.fail(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return ApiResult.ok(service.snapshot(owner(auth),intentNo));
    }
    @GetMapping("/purchase-payment-intents")
    public ApiResult<Map<String,Object>> lookup(Authentication auth,@RequestParam String kind,@RequestParam String commandKey){
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.fail(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return ApiResult.ok(service.lookup(owner(auth),kind,commandKey));
    }
    /** 按本人订单号只读找回进行中的付款单:不要求本机原命令键,他人订单与不存在的订单同为 404。 */
    @GetMapping("/purchase-payment-intents/by-order/{orderNo}")
    public ApiResult<Map<String,Object>> activeByOrder(Authentication auth,@PathVariable String orderNo){
        if (RobotAppSessionService.isRobot(auth)) {
            if (robotOrders == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
            return ApiResult.ok(robotOrders.noExternalPaymentForOrder(Long.parseLong(auth.getName()), orderNo));
        }
        return ApiResult.ok(service.activeByOrder(owner(auth),orderNo));
    }
    private long owner(Authentication auth){
        if(auth==null||!auth.isAuthenticated()||!(auth.getDetails() instanceof Map<?,?> details)||!"USER".equals(details.get("subjectType")))
            throw new BizException(403,"USER_SUBJECT_REQUIRED");
        try{long owner=Long.parseLong(String.valueOf(auth.getPrincipal()));if(owner>0)return owner;}catch(NumberFormatException ignored){}
        throw new BizException(403,"USER_SUBJECT_REQUIRED");
    }
}
