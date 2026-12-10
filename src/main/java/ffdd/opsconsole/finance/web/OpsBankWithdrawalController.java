package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.content.application.SupportOwnershipService;
import org.springframework.beans.factory.annotation.Autowired;
import ffdd.opsconsole.finance.application.BankWithdrawalService;
import ffdd.opsconsole.finance.application.BankWithdrawalEligibility;
import ffdd.opsconsole.finance.hdpay.AllPayPayoutGateway;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutReadiness;
import ffdd.opsconsole.finance.mapper.BankWithdrawalMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/admin/finance/withdrawals")
public class OpsBankWithdrawalController {
    private final BankWithdrawalMapper mapper;
    private final ffdd.opsconsole.finance.application.BankPayoutRecoveryService recovery;
    private final BankWithdrawalService bankWithdrawal;
    @Autowired private SupportOwnershipService supportOwnership;
    @Autowired private HdPayPayoutReadiness payoutReadiness;
    @GetMapping("/{withdrawalNo}/bank")
    @PreAuthorize("hasAuthority('finance_d2_read')")
    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> detail(@PathVariable String withdrawalNo) {
        var order = mapper.order(withdrawalNo);
        if (order == null || !supportOwnership.canReadCustomerOrder(supportOwnership.currentCustomerOrderScope(), order.userId()))
            throw new BizException(404, "BANK_WITHDRAWAL_NOT_FOUND");
        var quote = mapper.quote(order.quoteNo());
        if (quote == null) throw new BizException(409, "BANK_PAYOUT_SNAPSHOT_MISMATCH");
        var beneficiary = mapper.beneficiary(order.userId());
        boolean userSelected = payoutReadiness.userSelectedBank(order.provider());
        var evidence = mapper.settlementEvidence(withdrawalNo);
        boolean awaitingDispatch = BankWithdrawalEligibility.awaitingDispatch(order, mapper.withdrawalStatus(withdrawalNo));
        String bankCode = userSelected && awaitingDispatch
                ? BankWithdrawalEligibility.dispatchBank(beneficiary, quote) : quote.bankCode();
        String blocker = BankWithdrawalEligibility.quoteBlock(beneficiary, quote, userSelected && awaitingDispatch);
        var quoteDetails = bankWithdrawal.quoteView(quote, bankCode, payoutReadiness.userSelectedBank());
        if ("hdpay".equals(order.provider()) && (bankCode == null || bankCode.isBlank())) {
            quoteDetails.put("bankName", "-");
        }
        var detail = BankWithdrawalService.map("withdrawalNo", withdrawalNo, "provider", "HDPAY",
                "payoutProvider", order.provider().toUpperCase(java.util.Locale.ROOT), "state", order.state(),
                "providerOrderId", order.providerOrderId() == null ? null : order.providerOrderId().toString(),
                "providerStatus", order.providerStatus(), "lastError", order.lastError(),
                "version", mapper.version(withdrawalNo),
                "bankCode", quoteDetails.get("bankCode"), "bankName", quoteDetails.get("bankName"),
                "quote", quoteDetails,
                "beneficiaryEligibility", BankWithdrawalService.map("canWithdraw", blocker == null, "reasonCode", blocker),
                "settlementEvidence", BankWithdrawalService.settlementView(order, evidence));
        if (AllPayPayoutGateway.SOURCE.equals(order.provider())) {
            var conflict = recovery.lateAllPayConflict(order, quote);
            detail.put("canRequery", conflict != null || "MANUAL_REVIEW".equals(order.state()));
            detail.put("latePayoutConflict", conflict == null ? null : BankWithdrawalService.map(
                    "evidenceRef", conflict.evidenceRef(), "checkedAt", conflict.checkedAt(),
                    "providerOrderId", order.providerOrderId().toString(), "amountVnd", quote.amountVnd(),
                    "reportedStatus", "CONFIRMED"));
        }
        return ApiResult.ok(detail);
    }
    @PostMapping("/{withdrawalNo}/bank/requery")
    @PreAuthorize("hasAuthority('finance_d2_read') and hasAuthority('finance_d2_withdrawal_approve') and hasAuthority('finance_d2_withdrawal_refund')")
    public ApiResult<Map<String, Object>> requery(@PathVariable String withdrawalNo,
            @RequestHeader("Idempotency-Key") String key, @RequestBody RecoveryRequest request) {
        if (request == null) throw new BizException(422, "BANK_PAYOUT_RECOVERY_REQUEST_INVALID");
        var order = mapper.order(withdrawalNo);
        if (order != null && AllPayPayoutGateway.SOURCE.equals(order.provider())
                && !supportOwnership.canReadCustomerOrder(supportOwnership.currentCustomerOrderScope(), order.userId()))
            throw new BizException(404, "BANK_WITHDRAWAL_NOT_FOUND");
        return ApiResult.ok(Map.of("withdrawalNo", withdrawalNo, "state",
                recovery.recover(withdrawalNo, key, request.version(), request.reason())));
    }
    public record RecoveryRequest(Long version, String reason) {}
}
