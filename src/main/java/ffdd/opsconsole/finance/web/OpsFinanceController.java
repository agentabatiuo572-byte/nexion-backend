package ffdd.opsconsole.finance.web;


import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.content.web.OpsSupportAdminAvatarController;
import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.finance.application.OpsFinanceService;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.dto.TopupCommandRequest;
import ffdd.opsconsole.finance.dto.WithdrawalParamUpdateRequest;
import ffdd.opsconsole.finance.dto.D2LateConflict;
import ffdd.opsconsole.finance.dto.WithdrawalQueryRequest;
import ffdd.opsconsole.finance.dto.WithdrawalReviewRequest;
import ffdd.opsconsole.finance.dto.WithdrawalReviewView;
import ffdd.opsconsole.finance.dto.WithdrawalConfirmationRequest;
import ffdd.opsconsole.finance.dto.WithdrawalBatchReviewRequest;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/finance")
@RequiredArgsConstructor
public class OpsFinanceController {
    private final OpsFinanceService financeService;
    private final D1CustomerIdentityService d1Customers;
    @Autowired private SupportOwnershipService supportOwnership;

    @GetMapping("/topup/overview")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    public ApiResult<Map<String, Object>> topupOverview() {
        return financeService.topupOverview();
    }

    @GetMapping("/topup/flows")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView(value = "records.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<DepositFlowView>> topupFlows(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId) {
        var date = BusinessDateWindow.parse(createdFrom, createdTo);
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var result = financeService.topupFlows(status, userId, keyword, pageNum, pageSize, date, scope, advisor);
        if (result.getCode() == 0 && !result.getData().getRecords().isEmpty()) {
            result.setData(d1Customers.flows(result.getData()));
        }
        return result;
    }

    ApiResult<PageResult<DepositFlowView>> topupFlows(String status, Long userId, String keyword, Integer pageNum, Integer pageSize) {
        var result = financeService.topupFlows(status, userId, keyword, pageNum, pageSize);
        if (result.getCode() == 0 && !result.getData().getRecords().isEmpty()) {
            result.setData(d1Customers.flows(result.getData()));
        }
        return result;
    }

    @GetMapping("/users/{userId}/avatar")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    public ResponseEntity<byte[]> customerAvatar(@PathVariable Long userId) {
        var scope = supportOwnership.currentCustomerOrderScope();
        if (!supportOwnership.canReadCustomerOrder(scope, userId)) {
            throw new ffdd.opsconsole.shared.exception.BizException(404, "CUSTOMER_AVATAR_NOT_FOUND");
        }
        return OpsSupportAdminAvatarController.image(d1Customers.avatar(userId));
    }

    @PatchMapping("/topup/channels/{channelCode}/enabled")
    @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String, Object>> updateTopupChannelEnabled(
            @PathVariable String channelCode,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.updateTopupChannelEnabled(channelCode, idempotencyKey, request);
    }

    @PatchMapping("/topup/channels/{channelCode}/fee")
    @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String, Object>> updateTopupChannelFee(
            @PathVariable String channelCode,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.updateTopupChannelFee(channelCode, idempotencyKey, request);
    }

    @PatchMapping("/topup/channels/{channelCode}/min-amount")
    @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String, Object>> updateTopupChannelMinAmount(
            @PathVariable String channelCode,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.updateTopupChannelMinAmount(channelCode, idempotencyKey, request);
    }

    @PatchMapping("/topup/channels/{channelCode}/max-amount")
    @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String, Object>> updateTopupChannelMaxAmount(
            @PathVariable String channelCode,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.updateTopupChannelMaxAmount(channelCode, idempotencyKey, request);
    }

    @PatchMapping("/topup/psp/primary")
    @PreAuthorize("hasAuthority('finance_d1_psp_switch')")
    public ApiResult<Map<String, Object>> switchTopupPsp(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.switchTopupPsp(idempotencyKey, request);
    }

    @PatchMapping("/topup/card-risk/{key}")
    @PreAuthorize("hasAuthority('finance_d1_config_manage')")
    public ApiResult<Map<String, Object>> updateTopupCardRiskParam(
            @PathVariable String key,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.updateTopupCardRiskParam(key, idempotencyKey, request);
    }

    @PostMapping("/topup/reconciliation/{channelCode}/writeoff")
    @PreAuthorize("hasAuthority('finance_d1_reconcile')")
    public ApiResult<Map<String, Object>> writeoffTopupReconciliation(
            @PathVariable String channelCode,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.writeoffTopupReconciliation(channelCode, idempotencyKey, request);
    }

    @PostMapping("/topup/bin-locks")
    @PreAuthorize("hasAuthority('finance_d1_bin_manual_lock')")
    public ApiResult<Map<String, Object>> createTopupBinLock(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.createTopupBinLock(idempotencyKey, request);
    }

    @PatchMapping("/topup/bin-locks/{segment}")
    @PreAuthorize("#request != null && ((#request.enabled == true && hasAuthority('finance_d1_bin_lock')) || (#request.enabled == false && hasAuthority('finance_d1_bin_unlock')))")
    public ApiResult<Map<String, Object>> setTopupBinLock(
            @PathVariable String segment,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.setTopupBinLock(segment, idempotencyKey, request);
    }

    @PostMapping("/topup/chargebacks/{caseNo}/refund")
    @PreAuthorize("hasAuthority('finance_d1_chargeback_refund')")
    public ApiResult<Map<String, Object>> refundTopupChargeback(
            @PathVariable String caseNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) TopupCommandRequest request) {
        return financeService.refundTopupChargeback(caseNo, idempotencyKey, request);
    }

    @GetMapping("/withdrawal-params")
    @PreAuthorize("hasAuthority('finance_d5_read')")
    public ApiResult<Map<String, Object>> withdrawalParams() {
        return financeService.withdrawalParams();
    }

    @PatchMapping("/withdrawal-params")
    @PreAuthorize("hasAuthority('finance_d5_read')")
    public ResponseEntity<Map<String, Object>> updateWithdrawalParam(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) WithdrawalParamUpdateRequest request) {
        return ResponseEntity.status(410).body(Map.of(
                "code", "LEGACY_D5_WRITE_DISABLED",
                "message", "旧提现参数写入入口已停用，请刷新后使用 D5 统一版本化提交",
                "redirect", "/api/admin/withdraw/limits"));
    }

    @GetMapping("/withdrawals/counts")
    @PreAuthorize("hasAuthority('finance_d2_read')")
    @CustomerPhoneView(value = {}, search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<Map<String,Object>> withdrawalCounts(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) Integer minRiskScore,
            @RequestParam(required = false) String ipSegment,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId,
            @RequestParam(defaultValue = "false") boolean lateConflictNeedsReview,
            @RequestParam(required = false) String chain) {
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        return ApiResult.ok(financeService.withdrawalCounts(new WithdrawalQueryRequest(
                null, userId, keyword, null, null, minAmount, maxAmount, minRiskScore,
                ipSegment, null, null, createdFrom, createdTo, lateConflictNeedsReview, chain), scope, advisor));
    }

    @GetMapping(value = "/withdrawals", params = "statuses")
    @PreAuthorize("hasAuthority('finance_d2_read')")
    @CustomerPhoneView(value = "records.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<WithdrawalReviewView>> withdrawalsByStatuses(
            @RequestParam java.util.List<String> statuses,
            @RequestParam(defaultValue = "false") boolean includeLateConflicts,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) Integer minRiskScore,
            @RequestParam(required = false) String ipSegment,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDirection,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId,
            @RequestParam(defaultValue = "false") boolean lateConflictNeedsReview,
            @RequestParam(required = false) String chain) {
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var result = financeService.withdrawalsForReview(new WithdrawalQueryRequest(
                status, userId, keyword, pageNum, pageSize, minAmount, maxAmount, minRiskScore,
                ipSegment, sortBy, sortDirection, createdFrom, createdTo, lateConflictNeedsReview, chain),
                scope, advisor, statuses, includeLateConflicts);
        return result.getCode() == 0 ? ApiResult.ok(d1Customers.withdrawals(result.getData())) : result;
    }

    @GetMapping("/withdrawals")
    @PreAuthorize("hasAuthority('finance_d2_read')")
    @CustomerPhoneView(value = "records.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<WithdrawalReviewView>> withdrawals(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) Integer minRiskScore,
            @RequestParam(required = false) String ipSegment,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDirection,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId,
            @RequestParam(defaultValue = "false") boolean lateConflictNeedsReview,
            @RequestParam(required = false) String chain) {
        var scope = supportOwnership.currentCustomerOrderScope();
        var advisor = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var result = financeService.withdrawalsForReview(new WithdrawalQueryRequest(
                status, userId, keyword, pageNum, pageSize, minAmount, maxAmount, minRiskScore,
                ipSegment, sortBy, sortDirection, createdFrom, createdTo, lateConflictNeedsReview, chain), scope, advisor);
        return result.getCode() == 0 ? ApiResult.ok(d1Customers.withdrawals(result.getData())) : result;
    }

    /** Compatibility entry used by existing controller-level tests and internal callers. */
    ApiResult<PageResult<WithdrawalOrderView>> withdrawals(
            String status,
            Long userId,
            String keyword,
            Integer pageNum,
            Integer pageSize,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            Integer minRiskScore) {
        return financeService.withdrawals(new WithdrawalQueryRequest(
                status, userId, keyword, pageNum, pageSize, minAmount, maxAmount, minRiskScore));
    }

    @GetMapping("/withdrawals/{withdrawalNo}")
    @PreAuthorize("hasAuthority('finance_d2_read')")
    @CustomerPhoneView(":userId")
    public ApiResult<WithdrawalReviewView> withdrawalDetail(@PathVariable String withdrawalNo) {
        var result = financeService.withdrawalDetail(withdrawalNo, supportOwnership.currentCustomerOrderScope(), supportOwnership);
        return result.getCode() == 0 ? ApiResult.ok(d1Customers.withdrawal(result.getData())) : result;
    }

    @PostMapping("/withdrawals/{withdrawalNo}/review")
    // Exact action authorities resolved by D2WithdrawalAuthorization:
    // finance_d2_withdrawal_approve, finance_d2_withdrawal_delay,
    // finance_d2_withdrawal_freeze, finance_d2_withdrawal_unfreeze,
    // finance_d2_withdrawal_reject, finance_d2_withdrawal_refund.
    @PreAuthorize("@d2WithdrawalAuthorization.canReview(authentication,#request)")
    @CustomerPhoneView(value = ":userId", maskOnly = true)
    public ApiResult<WithdrawalOrderView> reviewWithdrawal(
            @PathVariable String withdrawalNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) WithdrawalReviewRequest request) {
        return financeService.reviewWithdrawal(withdrawalNo, idempotencyKey, request);
    }

    @PostMapping("/withdrawals/{withdrawalNo}/confirm")
    @PreAuthorize("hasAuthority('finance_d2_withdrawal_approve')")
    @CustomerPhoneView(value = ":userId", maskOnly = true)
    public ApiResult<WithdrawalOrderView> confirmWithdrawal(
            @PathVariable String withdrawalNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) WithdrawalConfirmationRequest request) {
        return financeService.confirmWithdrawal(withdrawalNo, idempotencyKey, request);
    }

    @PostMapping("/withdrawals/{withdrawalNo}/late-conflict-review")
    @PreAuthorize("hasAuthority('finance_d2_withdrawal_refund')")
    public ApiResult<D2LateConflict> reviewLateConflict(
            @PathVariable String withdrawalNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) D2LateConflict.ReviewRequest request) {
        var review = financeService.reviewLateConflict(withdrawalNo, idempotencyKey, request,
                supportOwnership.currentCustomerOrderScope(), supportOwnership);
        return d1Customers.reviewedConflict(review);
    }

    @PostMapping("/withdrawals/batch")
    @PreAuthorize("hasAuthority('finance_d2_withdrawal_batch') and @d2WithdrawalAuthorization.canBatch(authentication,#request)")
    public ApiResult<Map<String, Object>> reviewWithdrawalsBatch(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) WithdrawalBatchReviewRequest request) {
        return financeService.reviewWithdrawalsBatch(idempotencyKey, request);
    }
}
