package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.finance.application.BankChannelOperatorPolicy;
import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.finance.dto.BankChannelOperatorUpdateRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.finance.purchase.*;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/admin/finance") @RequiredArgsConstructor
public class OpsPurchasePaymentController {
    private final PurchasePaymentService service;
    private final PurchasePaymentPolicyService policy;
    private final D1CustomerIdentityService d1Customers;
    private final BankChannelOperatorPolicy operators;
    private final SupportOwnershipService supportOwnership;
    @GetMapping("/purchase-payment-policy") @PreAuthorize("hasAuthority('finance_d1_read')")
    public ApiResult<Map<String,Object>> policy(){return ApiResult.ok(withOperator(policy.current()));}
    @PatchMapping(value = "/purchase-payment-policy", params = "section!=operator")
    @PreAuthorize("hasAuthority('finance_d1_fx_manage')")
    public ApiResult<Map<String,Object>> update(@RequestHeader("Idempotency-Key") String key,@RequestBody Map<String,Object> body){return ApiResult.ok(withOperator(policy.update(key,body)));}
    @GetMapping(value = "/purchase-payment-policy", params = "section=operator")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    public ApiResult<BankChannelOperatorPolicy.State> bankChannel() {
        return ApiResult.ok(operators.purchase());
    }

    @PatchMapping(value = "/purchase-payment-policy", params = "section=operator")
    @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<BankChannelOperatorPolicy.State> updateBankChannel(
            @RequestHeader("Idempotency-Key") String key, @RequestBody BankChannelOperatorUpdateRequest body) {
        return operators.updatePurchase(key, body);
    }

    private Map<String,Object> withOperator(Map<String,Object> result) {
        var channels = ffdd.opsconsole.promotion.domain.PromotionValues.maps(result.get("channels"));
        var channel = channels.stream().filter(row -> "HDPAY_BANK".equals(row.get("paymentMethod"))).findFirst();
        channel.ifPresent(bank -> {
            try {
                var operator = operators.purchase();
                bank.put("operatorEnabled", operator.enabled());
                bank.put("operatorVersion", operator.version());
            } catch (BizException | org.springframework.dao.DataAccessException unavailable) {
                bank.put("operatorReadStatus", "READ_FAILED");
            }
        });
        result.put("channels", channels);
        return result;
    }
    @GetMapping("/purchase-payment-records") @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView(value = "items.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<Map<String,Object>> records(@RequestParam(required=false) String status,
            @RequestParam(required=false) String paymentMethod, @RequestParam(required=false) Long userId,
            @RequestParam(required=false) String keyword, @RequestParam(defaultValue="1") int pageNum,
            @RequestParam(defaultValue="20") int pageSize, @RequestParam(required=false) String createdFrom,
            @RequestParam(required=false) String createdTo, @RequestParam(required=false) String supportAdminId) {
        var date = BusinessDateWindow.parse(createdFrom, createdTo);
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        return ApiResult.ok(d1Customers.page(service.records(status, paymentMethod, userId, keyword, pageNum, pageSize,
                date, scope, advisor), "items"));
    }

    @GetMapping("/purchase-payment-records/{intentNo}") @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView(":userId")
    public ApiResult<Map<String,Object>> detail(@PathVariable String intentNo) {
        return ApiResult.ok(d1Customers.purchaseDetail(service.detail(intentNo, supportOwnership.currentCustomerOrderScope(), supportOwnership)));
    }
    @PostMapping("/purchase-payment-records/{intentNo}/revalidate-deliver") @PreAuthorize("hasAuthority('finance_d1_bank_reconcile')")
    public ApiResult<Map<String,Object>> revalidate(@PathVariable String intentNo,@RequestHeader("Idempotency-Key") String key,@RequestBody Map<String,Object> body){
        return ApiResult.ok(service.revalidate(intentNo,key,body));
    }
    @PostMapping("/purchase-payment-records/{intentNo}/refund-closeout") @PreAuthorize("hasAuthority('finance_d1_bank_reconcile')")
    public ApiResult<Map<String,Object>> closeRefunded(@PathVariable String intentNo,@RequestHeader("Idempotency-Key") String key,@RequestBody Map<String,Object> body){
        return ApiResult.ok(service.closeRefunded(intentNo,key,body));
    }
    @PostMapping("/purchase-payment-records/{intentNo}/refund-evidence") @PreAuthorize("hasAuthority('finance_d1_bank_reconcile')")
    public ApiResult<Map<String,Object>> recordDeliveredRefund(@PathVariable String intentNo,
            @RequestHeader("Idempotency-Key") String key,@RequestBody Map<String,Object> body){
        return ApiResult.ok(service.recordDeliveredRefund(intentNo,key,body));
    }
}
