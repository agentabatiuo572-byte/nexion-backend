package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.finance.application.D1BankOrderService;
import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.finance.dto.HdPayManualCreditRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/finance/vietqr/orders")
@RequiredArgsConstructor
public class OpsD1BankOrderController {
    private final D1BankOrderService service;
    private final AuditLogService audit;
    private final D1CustomerIdentityService d1Customers;
    @org.springframework.beans.factory.annotation.Autowired
    private SupportOwnershipService supportOwnership;

    @GetMapping
    @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView(value = "records.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<Map<String, Object>> list(@RequestParam(required = false) String paymentRail,
            @RequestParam(required = false) String status, @RequestParam(required = false) String settlementStatus,
            @RequestParam(required = false) String keyword, @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Integer pageNum, @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) String createdFrom, @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId) {
        var date = BusinessDateWindow.parse(createdFrom, createdTo);
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var result = service.list(paymentRail, status, settlementStatus, keyword, pageNum, pageSize, userId,
                date, scope, advisor);
        if (result.getCode() == 0 && result.getData().containsKey("records")) {
            result.setData(d1Customers.page(result.getData(), "records"));
        }
        return result;
    }

    @PostMapping("/{intentNo}/manual-credit")
    @PreAuthorize("hasAuthority('finance_d1_bank_reconcile')")
    public ApiResult<Map<String, Object>> manualCredit(@PathVariable String intentNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String key,
            @RequestBody(required = false) HdPayManualCreditRequest request) {
        ApiResult<Map<String, Object>> result;
        try { result = service.manualCredit(intentNo, key, request); }
        catch (BizException ex) { result = ApiResult.fail(ex.getCode(), ex.getMessage()); }
        if (result.getCode() != 0) {
            audit.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                    .action("D1_HDPAY_MANUAL_CREDIT_REJECTED").resourceType("HDPAY_PAYIN_ORDER")
                    .resourceId(intentNo).actorType("ADMIN")
                    .actorUsername(AdminActorResolver.resolve("authenticated-finance-admin"))
                    .result("REJECTED").riskLevel("CRITICAL")
                    .detail(Map.of("code", result.getCode(), "message", result.getMessage())).build());
        }
        return result;
    }
}
