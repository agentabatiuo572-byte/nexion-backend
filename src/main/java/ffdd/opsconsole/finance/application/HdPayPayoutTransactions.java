package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.hdpay.*;
import ffdd.opsconsole.finance.mapper.*;
import ffdd.opsconsole.shared.audit.*;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

/** Short DB transactions only. Outbound HTTP lives in the scheduler, after durable dispatch intent. */
@Service @RequiredArgsConstructor
public class HdPayPayoutTransactions {
    private final BankWithdrawalMapper bank;
    private final BankAccountRoutingGate accountRouting;
    private final AppWithdrawalMapper users;
    @org.springframework.beans.factory.annotation.Autowired private CregisDepositMapper deposits;
    private final WithdrawalPayoutMapper canonical;
    private final WithdrawalPayoutFinalizer finalizer;
    private final FinanceSensitiveDataCipher cipher;
    private final HdPayProperties transport;
    private final HdPayPayoutProperties properties;
    private final HdPayPayoutReadiness readiness;
    private final PayoutVndConfigService config;
    private final BankChannelOperatorPolicy operators;
    private final OpsFinanceService finance;
    private final AuditLogService audit;
    private final EventOutboxService outbox;
    private final Clock clock;

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public HdPayPayoutGateway.Request prepare(String orderNo) {
        var read = bank.order(orderNo);
        if (read == null || users.lockActiveUser(read.userId()) == null || Integer.valueOf(1).equals(users.isSandboxUser(read.userId()))) return null;
        if (!deposits.withdrawalRiskCovered(read.userId())) return null;
        var order = bank.lockOrder(orderNo);
        if (order == null || !"READY".equals(order.state()) || !readiness.source().equals(order.provider())
                || !operators.withdrawalForAdmission().enabled()) return null;
        boolean userSelected = readiness.userSelectedBank(order.provider());
        var gate = config.overview();
        if (gate.getCode() != 0
                || !Boolean.TRUE.equals(gate.getData().get("providerReady"))) return null;
        String block = finance.bankPayoutDispatchBlockReason(orderNo);
        if (block != null) {
            if (block.equals("BANK_PAYOUT_RISK_REVIEW_REQUIRED")) {
                if (bank.returnForReview(orderNo, LocalDateTime.now(clock), block) == 1)
                    record(order, "BANK_PAYOUT_RISK_REVIEW_REQUIRED", Map.of("reason", block));
            }
            return null;
        }
        var quote = bank.quote(order.quoteNo());
        if (!snapshotMatches(order, quote, canonical.payout(orderNo)))
            throw new BizException(409, "BANK_PAYOUT_SNAPSHOT_MISMATCH");
        var beneficiary = bank.lockBeneficiary(order.userId());
        LocalDateTime now = LocalDateTime.now(clock);
        String recipientBlock = BankWithdrawalEligibility.quoteBlock(beneficiary, quote, userSelected);
        if (recipientBlock != null) {
            if ("BANK_CODE_MISSING".equals(recipientBlock) && bank.returnForReview(orderNo, now, recipientBlock) == 1)
                record(order, "BANK_PAYOUT_BANK_CODE_MISSING", Map.of("reason", recipientBlock));
            return null;
        }
        boolean allPay = AllPayPayoutGateway.SOURCE.equals(order.provider());
        String selected = allPay ? BankWithdrawalEligibility.dispatchBank(beneficiary, quote) : "";
        boolean hasSelectedBank = AllPayPayoutBank.supported(selected);
        if (!userSelected && !hasSelectedBank && !accountRouting.contractConfirmed()) {
            String reason = "BANK_ROUTING_IDENTITY_UNVERIFIED";
            if (bank.returnForReview(orderNo, now, reason) == 1)
                record(order, "BANK_PAYOUT_ROUTING_IDENTITY_UNVERIFIED", Map.of("reason", reason));
            return null;
        }
        String[] recipient = recipient(quote);
        String holder = hasSelectedBank ? AllPayPayoutBank.normalizeHolder(recipient[1]) : recipient[1];
        if (hasSelectedBank && !AllPayPayoutBank.validHolder(holder)) {
            String reason = "BANK_BENEFICIARY_INVALID";
            if (bank.returnForReview(orderNo, now, reason) == 1)
                record(order, "BANK_PAYOUT_RECIPIENT_INVALID", Map.of("reason", reason));
            return null;
        }
        // The gateway uses deployment-owned egress IP; client_ip remains original user audit evidence.
        String bankCode = hasSelectedBank ? selected : allPay ? AllPayPayoutGateway.BANK_CODE : "";
        if (hasSelectedBank && quote.bankCode().isEmpty() && bank.recordDispatchBank(quote.quoteNo(), bankCode) != 1)
            throw new BizException(409, "BANK_PAYOUT_CLAIM_CONFLICT");
        var request = new HdPayPayoutGateway.Request(orderNo, quote.amountVnd(), bankCode, recipient[0], holder);
        if (bank.processing(orderNo, now, order.provider()) != 1 || bank.dispatch(orderNo, now) != 1)
            throw new BizException(409, "BANK_PAYOUT_CLAIM_CONFLICT");
        record(order, "BANK_PAYOUT_DISPATCH_INTENT", allPay
                ? Map.of("amountVnd", quote.amountVnd(), "bankCode", bankCode, "provider", "ALLPAY")
                : Map.of("amountVnd", quote.amountVnd(), "bankCode", "", "payType", HdPayPayoutProperties.PAY_TYPE,
                    "serverIp", properties.serverIp(transport)));
        return request;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void acknowledgeAllPay(AllPayPayoutGateway.Order receipt) {
        var order = bank.lockOrder(receipt.merchantOrderId());
        if (order == null || !AllPayPayoutGateway.SOURCE.equals(order.provider()) || !"DISPATCHING".equals(order.state())) return;
        if (bank.acceptAllPaySubmission(order.withdrawalNo(), receipt.providerOrderId(), receipt.ledgerOrder().status(),
                LocalDateTime.now(clock)) != 1) throw new BizException(409, "BANK_PAYOUT_SUBMISSION_CONFLICT");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public void reconcile(String orderNo, String provider, HdPayPayoutGateway.Order response) {
        var read = bank.order(orderNo);
        if (read == null) return;
        // Customer first, shared with withdrawal submit/binding; suspension does not block reconciliation.
        finalizer.lockCashCustomer(read.userId());
        users.lockWallet(read.userId());
        var order = bank.lockOrder(orderNo);
        if (order == null || !provider.equals(order.provider()) || "READY".equals(order.state())
                || "MANUAL_REVIEW".equals(order.state())) return;
        reconcileLocked(order, response, false);
    }

    /** Called only by the privileged query-only recovery command, never by a generic refund action. */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public String recover(String orderNo, String provider, long expectedVersion, HdPayPayoutGateway.Order response,
                          String actor, String reason, String queriedConflictRef) {
        var read = bank.order(orderNo);
        if (read == null) throw new BizException(404, "BANK_WITHDRAWAL_NOT_FOUND");
        finalizer.lockCashCustomer(read.userId());
        users.lockWallet(read.userId());
        var order = bank.lockOrder(orderNo);
        if (order == null || !provider.equals(order.provider()) || !canRequery(order)
                || !Long.valueOf(expectedVersion).equals(bank.version(orderNo)))
            throw new BizException(409, "BANK_PAYOUT_RECOVERY_STALE");
        reconcileLocked(order, response, true);
        String state = bank.order(orderNo).state();
        var detail = BankWithdrawalService.map("reason", reason, "expectedVersion", expectedVersion,
                "providerStatus", response.status(), "resultState", state);
        if (AllPayPayoutGateway.SOURCE.equals(provider)) {
            var conflict = lateAllPayConflict(order, bank.quote(order.quoteNo()));
            detail.put("latePayoutEvidenceRef", conflict != null && conflict.evidenceRef().equals(queriedConflictRef)
                    ? queriedConflictRef : "");
        }
        audit.recordRequired(AuditLogWriteRequest.builder().action("BANK_PAYOUT_QUERY_RECOVERY").resourceType("WITHDRAWAL")
                .resourceId(orderNo).bizNo(orderNo).userId(order.userId()).actorType("ADMIN").actorUsername(actor)
                .riskLevel("CRITICAL").result("SUCCESS").detail(detail).build());
        return state;
    }

    private void reconcileLocked(BankWithdrawalMapper.Order order, HdPayPayoutGateway.Order response, boolean recovering) {
        String orderNo = order.withdrawalNo();
        String source = order.provider();
        boolean allPay = AllPayPayoutGateway.SOURCE.equals(source);
        var quote = bank.quote(order.quoteNo());
        var withdrawal = canonical.payout(orderNo);
        if (isRetiredHdPayRefund(order)) {
            if (HdPayPayoutOutcome.from(response.status()) != HdPayPayoutOutcome.FAILED
                    || quote == null || quote.amountVnd().compareTo(response.amount()) != 0
                    || !orderNo.equals(response.merchantOrderId())) {
                record(order, "BANK_PAYOUT_RETIRED_QUERY_CONFLICT", Map.of(
                        "providerOrderId", response.providerOrderId(), "providerStatus", response.status(),
                        "amountVnd", response.amount()));
            }
            return;
        }
        if (allPay && isClosedAllPay(order, withdrawal)) {
            if (!matchesClosedReceipt(order, quote, withdrawal, response.merchantOrderId(),
                    response.providerOrderId(), response.amount())) {
                if (recovering) throw new BizException(409, "BANK_PAYOUT_EVIDENCE_CONFLICT");
                return;
            }
            var outcome = HdPayPayoutOutcome.from(response.status());
            if (outcome == HdPayPayoutOutcome.PENDING) {
                if (recovering) throw new BizException(409, "BANK_PAYOUT_QUERY_STILL_PENDING");
                return;
            }
            retainClosedReceipt(order, quote, outcome);
            return;
        }
        if (!snapshotMatches(order, quote, withdrawal)) { hold(order, "BANK_PAYOUT_SNAPSHOT_MISMATCH"); return; }
        boolean mismatch = !orderNo.equals(response.merchantOrderId()) || quote.amountVnd().compareTo(response.amount()) != 0
                || (order.providerOrderId() != null && order.providerOrderId() != response.providerOrderId())
                || (allPay && withdrawal.providerCid() != null && withdrawal.providerCid() != response.providerOrderId())
                || bank.conflictingCallbacks(orderNo, response.providerOrderId(), response.amount(), response.status()) > 0;
        if (!allPay) {
            String[] recipient = recipient(quote);
            mismatch = mismatch || !recipient[0].equals(response.account()) || !recipient[1].equals(response.holder()) || !"2".equals(response.type());
        }
        if (mismatch) { hold(order, "BANK_PAYOUT_EVIDENCE_CONFLICT"); return; }
        var outcome = HdPayPayoutOutcome.from(response.status());
        boolean frozenAllPay = allPay && "FROZEN".equals(withdrawal.status());
        if (recovering) {
            if ("CONFIRMED".equals(withdrawal.status()) || "FAILED".equals(withdrawal.status())) {
                String settled = "CONFIRMED".equals(withdrawal.status()) ? "PAID" : "FAILED";
                if (settled.equals(outcome.name()) && source.equals(withdrawal.payoutSource())
                        && withdrawal.providerCid() != null && withdrawal.providerCid() == response.providerOrderId())
                    bank.progress(orderNo, settled, response.providerOrderId(), response.status(), null, LocalDateTime.now(clock));
                else hold(order, "BANK_PAYOUT_TERMINAL_CONFLICT");
                return; // Never change money already settled by a previous finalizer.
            }
            if (outcome == HdPayPayoutOutcome.PENDING) { hold(order, "BANK_PAYOUT_QUERY_STILL_PENDING"); return; }
            // A C2 unfreeze can restore the main order while the bank suborder remains in manual review.
            boolean inFlightAllPay = allPay && source.equals(withdrawal.payoutSource())
                    && (("PROCESSING".equals(withdrawal.status()) && withdrawal.providerCid() == null)
                        || ("SENT".equals(withdrawal.status()) && withdrawal.providerCid() != null
                            && withdrawal.providerCid() == response.providerOrderId()));
            if (!frozenAllPay && !inFlightAllPay) {
                if (bank.resumeHeld(orderNo, LocalDateTime.now(clock), source) != 1) {
                    hold(order, "BANK_PAYOUT_CANONICAL_STATE_CONFLICT"); return;
                }
                withdrawal = canonical.payout(orderNo);
            }
        }
        if ("PAID".equals(order.state()) || "FAILED".equals(order.state())) {
            if (!order.state().equals(outcome.name())) hold(order, "BANK_PAYOUT_TERMINAL_CONFLICT");
            return;
        }
        if (outcome == HdPayPayoutOutcome.MANUAL_REVIEW) { hold(order, "BANK_PAYOUT_RETURN_REVIEW_REQUIRED"); return; }
        if (frozenAllPay) {
            if (bank.resumeAccountFrozenAllPay(orderNo, response.providerOrderId(), recovering, LocalDateTime.now(clock)) != 1) {
                hold(order, "BANK_PAYOUT_CANONICAL_STATE_CONFLICT"); return;
            }
            withdrawal = canonical.payout(orderNo);
        }
        if ("PROCESSING".equals(withdrawal.status())) {
            if (!source.equals(withdrawal.payoutSource())
                    || !finalizer.submitted(withdrawal, response.providerOrderId(), source))
                throw new BizException(409, "BANK_PAYOUT_SUBMISSION_CONFLICT");
            withdrawal = canonical.payout(orderNo);
        }
        if (!"SENT".equals(withdrawal.status()) || !source.equals(withdrawal.payoutSource())
                || withdrawal.providerCid() == null || withdrawal.providerCid() != response.providerOrderId()) {
            hold(order, "BANK_PAYOUT_CANONICAL_STATE_CONFLICT"); return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (outcome == HdPayPayoutOutcome.PENDING) {
            bank.progress(orderNo, "PENDING", response.providerOrderId(), response.status(), null, now);
            return;
        }
        String status = outcome == HdPayPayoutOutcome.PAID ? "CONFIRMED" : "FAILED";
        String digest = HdPayPayoutDigest.sha(orderNo + "|" + response.providerOrderId() + "|" + status + "|" + quote.amountVnd());
        String provider = source.toUpperCase(java.util.Locale.ROOT);
        String failure = allPay
                ? (response.status() == 4 ? "ALLPAY_PAYOUT_REJECTED" : "ALLPAY_PAYOUT_FAILED")
                : (response.status() == 4 ? "HDPAY_PAYOUT_RETURNED" : "HDPAY_PAYOUT_FAILED");
        if (!finalizer.terminal(withdrawal, response.providerOrderId(), source,
                (allPay ? "ALP-" : "HDP-") + digest.substring(0, 48), digest, status, null,
                outcome == HdPayPayoutOutcome.FAILED ? failure : null))
            throw new BizException(409, "BANK_PAYOUT_SETTLEMENT_CONFLICT");
        bank.progress(orderNo, outcome.name(), response.providerOrderId(), response.status(), null, now);
        var facts = bank.settlementEventFacts(orderNo);
        if (facts == null || !orderNo.equals(facts.withdrawalNo())) throw new BizException(409, "BANK_PAYOUT_EVENT_FACTS_MISSING");
        var payload = BankWithdrawalService.map("withdrawal_id", orderNo, "user_id", order.userId(),
                "amount", quote.amountUsdt(), "currency", "USDT", "state", status, "rail", "BANK-VND",
                "provider", provider, "provider_order_id", Long.toString(response.providerOrderId()),
                "amount_vnd", quote.amountVnd(), "operator", source + "-payout");
        if (outcome == HdPayPayoutOutcome.PAID) {
            if (facts.completedAt() == null) throw new BizException(409, "BANK_PAYOUT_EVENT_FACTS_MISSING");
            payload.put("confirmed_at", facts.completedAt().toString());
            payload.put("reason", provider + "_PAYOUT_CONFIRMED");
        } else {
            payload.put("reason", failure);
            payload.put("address_hash", HdPayPayoutDigest.sha(withdrawal.targetAddress()));
            if (facts.riskScore() == null) payload.put("risk_score_status", "UNAVAILABLE");
            else payload.put("risk_score", facts.riskScore());
        }
        outbox.publish("WITHDRAWAL", orderNo, outcome == HdPayPayoutOutcome.PAID ? "withdraw.confirmed" : "withdraw.refunded",
                payload);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public String accept(String provider, HdPayPayoutCallbackVerifier.Callback callback) {
        var read = bank.order(callback.merchantOrderId());
        if (read == null) throw new BizException(409, "BANK_PAYOUT_CALLBACK_ORDER_UNKNOWN");
        finalizer.lockCashCustomer(read.userId());
        var order = bank.lockOrder(callback.merchantOrderId());
        if (order == null || !provider.equals(order.provider()) || "READY".equals(order.state()))
            throw new BizException(409, "BANK_PAYOUT_CALLBACK_ORDER_UNKNOWN");
        var quote = bank.quote(order.quoteNo());
        if (quote == null) throw new BizException(409, "BANK_PAYOUT_CALLBACK_SNAPSHOT_MISSING");
        int received = bank.callback(callback);
        if (isRetiredHdPayRefund(order)) {
            if (received == 1 && (HdPayPayoutOutcome.from(callback.status()) != HdPayPayoutOutcome.FAILED
                    || quote.amountVnd().compareTo(callback.amount()) != 0)) {
                record(order, "BANK_PAYOUT_RETIRED_CALLBACK_CONFLICT", Map.of(
                        "receiptHash", callback.hash(), "providerOrderId", callback.providerOrderId(),
                        "providerStatus", callback.status(), "amountVnd", callback.amount()));
            }
            return "success";
        }
        if (AllPayPayoutGateway.SOURCE.equals(provider) && isClosedAllPayCandidate(order)) {
            var withdrawal = canonical.payout(order.withdrawalNo());
            if (isClosedAllPay(order, withdrawal)) {
                if (matchesClosedReceipt(order, quote, withdrawal, callback.merchantOrderId(),
                        callback.providerOrderId(), callback.amount())) {
                    var outcome = HdPayPayoutOutcome.from(callback.status());
                    if (outcome != HdPayPayoutOutcome.PENDING) retainClosedReceipt(order, quote, outcome);
                } else if (received == 1) {
                    record(order, "BANK_PAYOUT_CALLBACK_CONFLICT", Map.of("reason", "BANK_PAYOUT_EVIDENCE_CONFLICT",
                            "receiptHash", callback.hash(), "providerOrderId", callback.providerOrderId(),
                            "providerStatus", callback.status(), "amountVnd", callback.amount()));
                }
                return "success";
            }
        }
        if (quote.amountVnd().compareTo(callback.amount()) != 0 ||
                (order.providerOrderId() != null && order.providerOrderId() != callback.providerOrderId())
                || ("PAID".equals(order.state()) && (callback.status() == 4 || callback.status() == 5))
                || ("FAILED".equals(order.state()) && callback.status() == 3)) {
            hold(order, "BANK_PAYOUT_CALLBACK_CONFLICT");
        } else if ("hdpay".equals(provider) && ("DISPATCHING".equals(order.state()) || "PENDING".equals(order.state()))) {
            // Persist evidence, never settle directly from a callback. Query scheduler performs authoritative readback.
            bank.progress(order.withdrawalNo(), order.state(), null, order.providerStatus(), null, LocalDateTime.now(clock).minusMinutes(2));
        }
        return "success";
    }

    private static boolean isRetiredHdPayRefund(BankWithdrawalMapper.Order order) {
        return "hdpay".equals(order.provider()) && "FAILED".equals(order.state())
                && order.providerOrderId() == null && order.providerStatus() == null
                && OpsFinanceService.RETIRED_HDPAY_REFUND.equals(order.lastError());
    }

    boolean canRequery(BankWithdrawalMapper.Order order) {
        return "MANUAL_REVIEW".equals(order.state()) || isClosedAllPayCandidate(order)
                && lateAllPayConflict(order, bank.quote(order.quoteNo())) != null;
    }

    BankWithdrawalMapper.LatePayoutConflict lateAllPayConflict(BankWithdrawalMapper.Order order, BankWithdrawalMapper.Quote quote) {
        if (!isClosedAllPayCandidate(order)) return null;
        var withdrawal = canonical.payout(order.withdrawalNo());
        if (!snapshotMatches(order, quote, withdrawal) || !isClosedAllPay(order, withdrawal)) return null;
        String successHash = AllPayPayoutGateway.successCallbackHash(order.withdrawalNo(), order.providerOrderId(), quote.amountVnd());
        return bank.lateAllPayConflict(order.withdrawalNo(), order.providerOrderId(), successHash);
    }

    private boolean isClosedAllPayCandidate(BankWithdrawalMapper.Order order) {
        return AllPayPayoutGateway.SOURCE.equals(order.provider()) && order.providerOrderId() != null
                && (Integer.valueOf(4).equals(order.providerStatus()) || Integer.valueOf(5).equals(order.providerStatus()))
                && ("FAILED".equals(order.state()) || "MANUAL_REVIEW".equals(order.state()));
    }

    private boolean isClosedAllPay(BankWithdrawalMapper.Order order, WithdrawalPayoutMapper.PayoutRow withdrawal) {
        return isClosedAllPayCandidate(order) && withdrawal != null && "REFUNDED".equals(withdrawal.status())
                && canonical.returnedPayouts(List.of(order.withdrawalNo())).contains(order.withdrawalNo())
                && canonical.wasClosedAfterPayoutRefund(order.withdrawalNo());
    }

    private boolean matchesClosedReceipt(BankWithdrawalMapper.Order order, BankWithdrawalMapper.Quote quote,
                                         WithdrawalPayoutMapper.PayoutRow withdrawal, String merchantOrderId,
                                         long providerOrderId, BigDecimal amount) {
        return snapshotMatches(order, quote, withdrawal) && order.withdrawalNo().equals(merchantOrderId)
                && order.providerOrderId() == providerOrderId && withdrawal.providerCid() != null
                && withdrawal.providerCid() == providerOrderId && quote.amountVnd().compareTo(amount) == 0;
    }

    private void retainClosedReceipt(BankWithdrawalMapper.Order order, BankWithdrawalMapper.Quote quote,
                                     HdPayPayoutOutcome outcome) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (outcome == HdPayPayoutOutcome.PAID) {
            String hash = HdPayPayoutDigest.sha("allpay|" + order.withdrawalNo() + "|" + order.providerOrderId()
                    + "|CONFIRMED|" + quote.amountVnd().stripTrailingZeros().toPlainString());
            // Keep counter-evidence separate from the original, authoritative settlement record.
            String ref = "ALP-LATE-" + hash;
            if (canonical.insertPayoutLedger(ref, order.withdrawalNo(), order.providerOrderId(),
                    BankWithdrawalMapper.ALLPAY_LATE_TERMINAL_CONFLICT, "CONFIRMED", order.provider(), quote.netUsdt(), null, hash, now) == 1) {
                audit.recordRequired(AuditLogWriteRequest.builder().action("D5_BANK_PAYOUT_CLOSED_RECEIPT_CONFLICT")
                        .resourceType("WITHDRAWAL").resourceId(order.withdrawalNo()).bizNo(order.withdrawalNo()).userId(order.userId())
                        .actorType("PROVIDER").actorUsername(order.provider()).riskLevel("CRITICAL").result("FAILED")
                        .detail(Map.of("eventNo", ref, "providerOrderId", order.providerOrderId(), "providerStatus", "PAID",
                                "amountVnd", quote.amountVnd(), "receivedAt", now.toString())).build());
            }
        }
        if ("MANUAL_REVIEW".equals(order.state())) {
            // Repair an existing child held by the old behavior using the original failed settlement facts.
            bank.progress(order.withdrawalNo(), "FAILED", order.providerOrderId(), order.providerStatus(), null, now);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void defer(String orderNo) {
        defer(orderNo, "BANK_PAYOUT_QUERY_UNAVAILABLE");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deferReconciliation(String orderNo) {
        defer(orderNo, "BANK_PAYOUT_RECONCILIATION_RETRY");
    }

    private void defer(String orderNo, String error) {
        var order = bank.lockOrder(orderNo);
        if (order != null && ("DISPATCHING".equals(order.state()) || "PENDING".equals(order.state())))
            bank.progress(orderNo, order.state(), null, order.providerStatus(), error, LocalDateTime.now(clock));
    }

    private void hold(BankWithdrawalMapper.Order order, String reason) {
        bank.progress(order.withdrawalNo(), "MANUAL_REVIEW", null, order.providerStatus(), reason, LocalDateTime.now(clock));
        bank.hold(order.withdrawalNo(), reason, LocalDateTime.now(clock));
        record(order, "BANK_PAYOUT_MANUAL_REVIEW_REQUIRED", Map.of("reason", reason));
    }
    private boolean snapshotMatches(BankWithdrawalMapper.Order order, BankWithdrawalMapper.Quote quote,
                                    WithdrawalPayoutMapper.PayoutRow withdrawal) {
        return quote != null && withdrawal != null && "BANK-VND".equals(withdrawal.chain())
                && order.withdrawalNo().equals(withdrawal.withdrawalNo()) && order.withdrawalNo().equals(quote.withdrawalNo())
                && order.quoteNo().equals(quote.quoteNo()) && order.userId().equals(quote.userId())
                && order.userId().equals(withdrawal.userId())
                && ("BANK-VND:" + quote.beneficiaryNo()).equals(withdrawal.targetAddress())
                && quote.amountUsdt().compareTo(withdrawal.amount()) == 0
                && quote.netUsdt().compareTo(withdrawal.netReceive()) == 0
                && (withdrawal.nexBurned() == null || withdrawal.nexBurned().signum() == 0)
                && quote.amountUsdt().compareTo(quote.netUsdt().add(quote.feeUsdt())) == 0
                && quote.amountVnd().compareTo(quote.netUsdt().multiply(quote.rateVnd()).setScale(0, java.math.RoundingMode.DOWN)) == 0;
    }
    private String[] recipient(BankWithdrawalMapper.Quote quote) {
        String[] recipient = cipher.decrypt(quote.recipientCipher(), BankWithdrawalService.quoteAad(quote.userId(), quote.quoteNo())).split("\n", -1);
        if (recipient.length != 2) throw new BizException(503, "BANK_PAYOUT_RECIPIENT_INVALID");
        HttpHdPayPayoutGateway.account(recipient[0]); HttpHdPayPayoutGateway.holder(recipient[1]);
        return recipient;
    }
    private void record(BankWithdrawalMapper.Order order, String action, Map<String, Object> detail) {
        audit.recordRequired(AuditLogWriteRequest.builder().action(action).resourceType("WITHDRAWAL").resourceId(order.withdrawalNo())
                .bizNo(order.withdrawalNo()).userId(order.userId()).actorType("SYSTEM").actorUsername(order.provider() + "-payout")
                .riskLevel("CRITICAL").result("SUCCESS").detail(detail).build());
    }
}
