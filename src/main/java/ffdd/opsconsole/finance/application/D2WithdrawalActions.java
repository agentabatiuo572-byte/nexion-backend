package ffdd.opsconsole.finance.application;

import static ffdd.opsconsole.finance.application.D2WithdrawalStateMachine.*;

import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.hdpay.AllPayPayoutGateway;
import ffdd.opsconsole.finance.mapper.BankWithdrawalMapper;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.PayoutReviewFacts;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.ProviderEvidence;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.util.StringUtils;

record D2WithdrawalActions(List<String> allowedActions, String blockedReason) {
    private static final D2WithdrawalActions NONE = new D2WithdrawalActions(List.of(), null);
    private static final String ERC20_CONFIRMATION_LOST = "ERC20_CONFIRMATION_LOST";
    private static final String PAYOUT_EVIDENCE_CONFLICT = "PAYOUT_EVIDENCE_CONFLICT";
    private static final Set<String> BANK_CONFLICTS = Set.of("BANK_PAYOUT_EVIDENCE_CONFLICT",
            "BANK_PAYOUT_CALLBACK_CONFLICT", "BANK_PAYOUT_TERMINAL_CONFLICT", "BANK_PAYOUT_CANONICAL_STATE_CONFLICT");

    static boolean isRetryStatus(WithdrawalOrderView order) {
        return "USDT".equals(order.asset()) && order.chain() != null
                && WithdrawalCompliancePolicy.supports(order.chain()) && next(order.status(), "RETRY_PAYOUT") != null;
    }

    D2WithdrawalActions withRetryPayout() {
        var actions = new ArrayList<>(allowedActions);
        actions.add("RETRY_PAYOUT");
        return new D2WithdrawalActions(List.copyOf(actions), blockedReason);
    }

    static boolean needsPayoutFacts(WithdrawalOrderView order) {
        return switch (canonical(order.status())) {
            case REVIEW_PENDING, REVIEW_PASSED, PROCESSING, SENT, FROZEN, REVIEW_REJECTED,
                 ADDRESS_INVALID, TX_FAILED, TX_ORPHANED -> true;
            default -> false;
        };
    }

    static boolean isLegacyRefundCandidate(WithdrawalOrderView order, PayoutReviewFacts payout) {
        return payout != null && next(order.status(), "REFUND") != null && !"BANK-VND".equals(order.chain())
                && !payout.priorSettlement() && !providerDispatched(order, payout)
                && !("USDT-ERC20".equals(order.chain()) && TX_ORPHANED.equals(canonical(order.status())))
                && localCryptoFunds(order, payout);
    }

    static D2WithdrawalActions resolve(WithdrawalOrderView order, PayoutReviewFacts payout,
                                        BankWithdrawalMapper.Order bank, String refundCloseBlock,
                                        boolean cashProven, boolean treasuryProven) {
        if (payout == null) return NONE;
        String status = canonical(order.status());
        if (FROZEN.equals(status)) {
            boolean unfreeze = !order.accountFreezeTakeover() && !providerDispatched(order, payout)
                    && !ERC20_CONFIRMATION_LOST.equals(refundCloseBlock);
            String blocked = refundCloseBlock;
            if (blocked == null && !treasuryProven) blocked = "RESERVATION_UNPROVEN";
            if (blocked != null) return new D2WithdrawalActions(unfreeze ? List.of("UNFREEZE") : List.of(), blocked);
            return new D2WithdrawalActions(unfreeze ? List.of("UNFREEZE", "REFUND_CLOSE") : List.of("REFUND_CLOSE"), null);
        }
        String payoutBlock = payoutBlock(order, status, payout, bank);
        if (payoutBlock != null) {
            boolean processing = PROCESSING.equals(status);
            boolean pendingCreate = processing && "CREGIS_CID_MISSING".equals(payoutBlock)
                    && !payout.unknownSubmission() && !StringUtils.hasText(order.lastBroadcastError());
            boolean waitingResult = (processing || SENT.equals(status))
                    && ("WAITING_CREGIS_RESULT".equals(payoutBlock) || "WAITING_BANK_RESULT".equals(payoutBlock));
            boolean systemWaiting = !order.accountFreezeTakeover() && (pendingCreate || waitingResult);
            return systemWaiting ? NONE : new D2WithdrawalActions(List.of(), payoutBlock);
        }
        if (payout.closeAllowed()) return new D2WithdrawalActions(List.of("CLOSE"), null);
        boolean refundProof = cashProven && (!WithdrawalCompliancePolicy.supports(order.chain()) || treasuryProven);
        if (isLegacyRefundCandidate(order, payout) && refundProof) {
            return new D2WithdrawalActions(List.of("REFUND"), null);
        }
        if (REVIEW_PENDING.equals(status)) {
            boolean canReject = refundProof && !payout.priorSettlement() && localCryptoFunds(order, payout)
                    && (!"BANK-VND".equals(order.chain()) || treasuryProven);
            return new D2WithdrawalActions(canReject
                    ? List.of("APPROVE", "DELAY", "FREEZE", "REJECT") : List.of("APPROVE", "DELAY", "FREEZE"), null);
        }
        if ((REVIEW_PASSED.equals(status) || PROCESSING.equals(status))
                && (!"BANK-VND".equals(order.chain()) || "REVIEW_PASSED".equals(order.status()))) {
            return new D2WithdrawalActions(List.of("FREEZE"), null);
        }
        if (TX_FAILED.equals(status) && cashProven) {
            return new D2WithdrawalActions(List.of(), "AUTO_REFUND_UNPROVEN");
        }
        return NONE;
    }

    private static String payoutBlock(WithdrawalOrderView order, String status, PayoutReviewFacts payout,
                                      BankWithdrawalMapper.Order bank) {
        var evidence = new ProviderEvidence(order.status(), order.accountFreezeTakeover(), payout.providerCid(),
                order.failureReason(), order.lastBroadcastError(), order.chainTxHash(), payout.providerConflict(), payout.unknownSubmission());
        String retained = WithdrawalPayoutFinalizer.retainedProviderReason(order.chain(), evidence);
        if (ERC20_CONFIRMATION_LOST.equals(retained)
                || "USDT-ERC20".equals(order.chain()) && (ERC20_CONFIRMATION_LOST.equals(order.failureReason())
                    || ERC20_CONFIRMATION_LOST.equals(order.lastBroadcastError()))) return ERC20_CONFIRMATION_LOST;
        boolean allPay = isAllPayOrder(order, bank);
        if (PAYOUT_EVIDENCE_CONFLICT.equals(retained) || payout.closeConflict()
                || allPay && bankEvidenceConflict(bank)) return PAYOUT_EVIDENCE_CONFLICT;
        boolean cregisDispatched = providerDispatched(order, payout);
        if (cregisDispatched && payout.providerCid() == null) return "CREGIS_CID_MISSING";
        if (allPay && "MANUAL_REVIEW".equals(bank.state())) return "BANK_MANUAL_REVIEW";
        if (cregisDispatched && !TX_FAILED.equals(status) && !REVIEW_REJECTED.equals(status)
                && !ADDRESS_INVALID.equals(status)) return "WAITING_CREGIS_RESULT";
        if (allPay && Set.of("DISPATCHING", "PENDING").contains(bank.state())) return "WAITING_BANK_RESULT";
        return null;
    }

    static boolean isAllPayOrder(WithdrawalOrderView order, BankWithdrawalMapper.Order bank) {
        return bank != null && AllPayPayoutGateway.SOURCE.equals(bank.provider())
                && order.withdrawalNo().equals(bank.withdrawalNo()) && Objects.equals(order.userId(), bank.userId());
    }

    static boolean bankEvidenceConflict(BankWithdrawalMapper.Order bank) {
        return "MANUAL_REVIEW".equals(bank.state()) && bank.lastError() != null && BANK_CONFLICTS.contains(bank.lastError());
    }

    private static boolean providerDispatched(WithdrawalOrderView order, PayoutReviewFacts payout) {
        return providerDispatched(order.chain(), payout.payoutSource(), payout.providerCid(), payout.unknownSubmission());
    }

    static boolean providerDispatched(String chain, String payoutSource, Long providerCid, boolean unknownSubmission) {
        return "provider".equals(payoutSource) || WithdrawalCompliancePolicy.supports(chain)
                && !StringUtils.hasText(payoutSource) && (providerCid != null || unknownSubmission);
    }

    private static boolean localCryptoFunds(WithdrawalOrderView order, PayoutReviewFacts payout) {
        return !WithdrawalCompliancePolicy.supports(order.chain())
                || !StringUtils.hasText(payout.payoutSource()) && !StringUtils.hasText(order.chainTxHash());
    }
}
