package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper;
import ffdd.opsconsole.finance.mapper.CregisProviderAttemptMapper;
import ffdd.opsconsole.finance.cregis.BscDepositProof;
import ffdd.opsconsole.finance.cregis.CregisGateway;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class WithdrawalPayoutFinalizer {
    private static final String ERC20_CONFIRMATION_LOST = "ERC20_CONFIRMATION_LOST";
    private static final String PAYOUT_EVIDENCE_CONFLICT = "PAYOUT_EVIDENCE_CONFLICT";

    private final WithdrawalPayoutMapper mapper;
    private final AuditLogService audit;
    private final TreasuryLedgerPostingFacade ledger;
    private final Clock clock;
    private final SupportWithdrawalFundSourceService withdrawalFunds;
    private final EventOutboxService outbox;
    @Autowired private CregisProviderAttemptMapper providerAttempts;

    /** Keep the same customer-first lock order as withdrawal submission. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, rollbackFor = Exception.class)
    public void lockCashCustomer(Long userId) {
        if (userId == null || !userId.equals(mapper.lockCashCustomer(userId)))
            throw new BizException(409,"提现账户暂不可处理，请复核后重试");
    }

    /** Called only after the existing D2 SENT CAS, inside that same transaction. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, rollbackFor = Exception.class)
    public boolean settleManualConfirmation(String withdrawalNo, Long userId, BigDecimal amount,
                                             BigDecimal nexBurned, LocalDateTime confirmedAt) {
        if (requiresProviderProof(withdrawalNo)) throw new BizException(409,"PROVIDER_CHAIN_CONFIRMATION_REQUIRED");
        lockCashCustomer(userId);
        if (!withdrawalFunds.hasCashReservation(withdrawalNo,userId,amount,nexBurned)) return false;
        var before = withdrawalFunds.begin(userId);
        settlePending(userId,amount,confirmedAt);
        withdrawalFunds.confirmed(before,withdrawalNo,confirmedAt);
        return true;
    }

    public boolean requiresProviderProof(String withdrawalNo) {
        var row = mapper.payout(withdrawalNo);
        return row != null && "provider".equals(row.payoutSource());
    }

    public java.util.Set<String> returnedPayouts(java.util.List<String> withdrawalNos) {
        return withdrawalNos.isEmpty() ? java.util.Set.of() : mapper.returnedPayouts(withdrawalNos);
    }

    List<WithdrawalPayoutMapper.PayoutReviewFacts> payoutReviewFacts(List<String> withdrawalNos) {
        return withdrawalNos.isEmpty() ? List.of() : mapper.payoutReviewFacts(withdrawalNos);
    }

    List<WithdrawalPayoutMapper.PayoutAttemptNumber> payoutAttemptNumbers(List<String> withdrawalNos) {
        return withdrawalNos.isEmpty() ? List.of() : mapper.payoutAttemptNumbers(withdrawalNos);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public String closeReturnedPayout(String withdrawalNo, Long userId, String expectedStatus) {
        lockCashCustomer(userId);
        if (mapper.closeReturnedPayout(withdrawalNo, expectedStatus) == 1) return null;
        if (Boolean.TRUE.equals(mapper.closeBlockedByProviderConflict(withdrawalNo, expectedStatus))) {
            return PAYOUT_EVIDENCE_CONFLICT;
        }
        return returnedPayouts(java.util.List.of(withdrawalNo)).contains(withdrawalNo)
                ? "WITHDRAWAL_STATE_CONFLICT" : "AUTO_REFUND_UNPROVEN";
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean providerDispatchStarted(String withdrawalNo, Long userId) {
        lockCashCustomer(userId);
        return "provider".equals(mapper.lockPayoutSource(withdrawalNo));
    }

    /** Only an independently queried canonical token Transfer may settle a provider payout. */
    @Transactional(rollbackFor = Exception.class)
    public boolean confirmProviderChain(WithdrawalPayoutMapper.PayoutRow row, String txid,
                                        BscDepositProof.Proof proof, int requiredConfirmations) {
        if (proof == null || requiredConfirmations < 15 || proof.confirmations() < requiredConfirmations
                || !java.util.Set.of("USDT-BEP20","USDT-ERC20","USDT-TRC20").contains(row.chain()) || !"provider".equals(row.payoutSource())
                || row.providerCid() == null || !("SENT".equals(row.status()) || row.orphanedProviderPayout())
                || !ffdd.opsconsole.finance.cregis.CregisNetwork.fromNetwork(row.chain().substring(5)).validTxid(txid))
            throw new BizException(409,"CREGIS_CHAIN_PROOF_REQUIRED");
        txid = ffdd.opsconsole.finance.cregis.CregisNetwork.fromNetwork(row.chain().substring(5)).normalizeTxid(txid);
        String hash = sha(row.withdrawalNo() + "|" + row.providerCid() + "|" + txid
                + "|" + proof.blockHash() + "|" + proof.logIndex());
        String eventNo = "CREGIS-" + CregisNetwork.fromNetwork(row.chain().substring(5)).policyChainId() + "-" + hash.substring(0,48);
        lockCashCustomer(row.userId());
        String existing = mapper.payoutLedgerPayloadHash(eventNo);
        if (existing != null) {
            if (!existing.equals(hash)) throw new BizException(409,"WITHDRAWAL_PAYOUT_EVENT_HASH_CONFLICT");
            return true;
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_CHAIN_PROOF").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("SYSTEM").actorUsername("cregis-payout-observer").riskLevel("CRITICAL").result("SUCCESS")
                .detail(Map.of("txid",txid,"blockNumber",proof.blockNumber(),"blockHash",proof.blockHash(),
                        "logIndex",proof.logIndex(),"confirmations",proof.confirmations(),
                        "requiredConfirmations",requiredConfirmations,"recipient",row.targetAddress(),
                        "amount",row.netReceive(),"token",CregisNetwork.fromNetwork(row.chain().substring(5)).tokenId(),
                        "providerCid",row.providerCid())).build());
        return terminalChecked(row,row.providerCid(),"provider",eventNo,hash,"CONFIRMED",txid,null);
    }

    private void settlePending(Long userId, BigDecimal gross, LocalDateTime at) {
        if (mapper.settlePending(userId,gross,at)!=1) throw new BizException(409,"WITHDRAWAL_PENDING_SETTLEMENT_CONFLICT");
    }

    private WithdrawalPayoutMapper.PayoutRow currentProviderSnapshot(WithdrawalPayoutMapper.PayoutRow expected) {
        var current = mapper.lockPayout(expected.withdrawalNo());
        if (current == null || current.payoutAttemptNo() != expected.payoutAttemptNo()
                || !Objects.equals(expected.userId(), current.userId())
                || !Objects.equals(expected.chain(), current.chain())
                || !Objects.equals(expected.targetAddress(), current.targetAddress())
                || !Objects.equals(expected.netReceive(), current.netReceive())
                || !Objects.equals(expected.amount(), current.amount())
                || !Objects.equals(expected.providerIdempotencyKey(), current.providerIdempotencyKey())) return null;
        return current;
    }

    private WithdrawalPayoutMapper.PayoutRow currentDispatch(WithdrawalPayoutMapper.PayoutRow expected) {
        var current = currentProviderSnapshot(expected);
        return current != null && Objects.equals(current.attempts(), expected.attempts())
                && Objects.equals(current.payoutSource(), expected.payoutSource()) ? current : null;
    }

    private void bindProviderCid(WithdrawalPayoutMapper.PayoutRow current, long cid, boolean legacyAllowed) {
        if (cid <= 0 || !validProviderSnapshot(current)
                || current.providerCid() != null && current.providerCid() != cid)
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");
        var attempt = providerAttempts.lockByWithdrawalAttempt(current.withdrawalNo(), current.payoutAttemptNo());
        if (attempt == null && legacyAllowed && current.payoutAttemptNo() == 1) {
            providerAttempts.register(current);
            attempt = providerAttempts.lockByWithdrawalAttempt(current.withdrawalNo(), current.payoutAttemptNo());
        }
        if (attempt == null || !attempt.matches(current)
                || (attempt.providerCid() == null ? providerAttempts.attachCid(current, cid) != 1 : attempt.providerCid() != cid))
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");
    }

    private void requireCurrentProvider(WithdrawalPayoutMapper.PayoutRow expected, long cid) {
        var current = currentProviderSnapshot(expected);
        if (current == null || !"provider".equals(current.payoutSource()) || !Objects.equals(current.providerCid(), cid))
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");
        var attempt = providerAttempts.lockByWithdrawalAttempt(current.withdrawalNo(), current.payoutAttemptNo());
        if (attempt == null || !attempt.matches(current) || !Objects.equals(attempt.providerCid(), cid))
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");
    }

    private static boolean validProviderSnapshot(WithdrawalPayoutMapper.PayoutRow current) {
        String key = current.providerIdempotencyKey();
        return Set.of("USDT-BEP20", "USDT-ERC20", "USDT-TRC20").contains(current.chain())
                && current.targetAddress() != null && !current.targetAddress().isBlank()
                && current.netReceive() != null && current.netReceive().signum() > 0
                && key != null && !key.isBlank() && key.equals(key.trim());
    }

    private static boolean matchesProviderQuery(WithdrawalPayoutMapper.PayoutRow row, CregisGateway.PayoutOrder observed) {
        if (!validProviderSnapshot(row) || observed == null || observed.cid() <= 0 || observed.status() == null
                || row.providerCid() != null && row.providerCid() != observed.cid()) return false;
        var network = CregisNetwork.fromNetwork(row.chain().substring(5));
        return row.providerIdempotencyKey().equals(observed.thirdPartyId()) && network.chainId().equals(observed.chainId())
                && network.tokenMatches(observed.tokenId()) && network.currencyMatches(observed.currency())
                && network.addressEquals(row.targetAddress(), observed.address()) && observed.amount() != null
                && row.netReceive().compareTo(observed.amount()) == 0;
    }

    private static String attemptMaterial(WithdrawalPayoutMapper.PayoutRow row) {
        return row.payoutAttemptNo() == 1 ? row.withdrawalNo() : row.withdrawalNo() + "|" + row.payoutAttemptNo();
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean submitted(WithdrawalPayoutMapper.PayoutRow row, long providerCid, String source) {
        LocalDateTime now = LocalDateTime.now(clock);
        if ("provider".equals(source)) {
            lockCashCustomer(row.userId());
            var current = currentDispatch(row);
            if (current == null || !"PROCESSING".equals(current.status()) || !"provider".equals(current.payoutSource()) || current.providerCid() != null)
                return false;
            bindProviderCid(current, providerCid, false);
        }
        if (mapper.markSubmitted(row.withdrawalNo(), providerCid, source, now) != 1) {
            if ("provider".equals(source)) throw new BizException(409, "CREGIS_PAYOUT_SUBMISSION_STATE_CONFLICT");
            return false;
        }
        String material = attemptMaterial(row);
        String payloadHash = sha(material + "|" + providerCid + "|" + source + "|SUBMITTED");
        if (mapper.insertPayoutLedger("SUB-" + sha(material).substring(0, 48),
                row.withdrawalNo(), providerCid, "SUBMITTED", "SENT", source,
                row.netReceive(), null, payloadHash, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_SUBMISSION_LEDGER_CONFLICT");
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_SUBMITTED").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("SYSTEM").actorUsername("withdrawal-payout-executor")
                .riskLevel("CRITICAL").result("SUCCESS")
                .detail(Map.of("providerCid", providerCid, "providerIdempotencyKey", row.providerIdempotencyKey(),
                        "source", source, "amount", row.netReceive())).build());
        return true;
    }

    /** Restore the main projection only after validation has bound the CID in this transaction. */
    boolean recoverProviderSubmission(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        var bound = providerAttempts.lockByWithdrawalAttempt(row.withdrawalNo(), row.payoutAttemptNo());
        if (bound == null || !bound.matches(row) || !Objects.equals(bound.providerCid(), providerCid)) return false;
        var evidence = mapper.providerEvidence(row.withdrawalNo(), providerCid);
        if (evidence == null) return false;
        String retainedReason = retainedProviderReason(row.chain(), evidence);
        if (retainedReason != null && evidence.providerCid() != null && !evidence.frozenByAccount() && "TX_ORPHANED".equals(evidence.status())
                && retainedReason.equals(evidence.failureReason()) && retainedReason.equals(evidence.lastBroadcastError()))
            return true;
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = retainedReason == null
                ? mapper.recoverOrphanToSent(row.withdrawalNo(), providerCid, row.providerIdempotencyKey(), now)
                : mapper.recoverProviderIdentity(row.withdrawalNo(), providerCid, row.providerIdempotencyKey(), retainedReason, now);
        if (changed != 1) return false;
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_SUBMISSION_RECOVERED").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("SYSTEM").actorUsername("cregis-query-recovery").riskLevel("CRITICAL").result("SUCCESS")
                .detail(Map.of("providerCid",providerCid,"providerIdempotencyKey",row.providerIdempotencyKey())).build());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean recoverProviderSubmission(WithdrawalPayoutMapper.PayoutRow expected, CregisGateway.PayoutOrder observed) {
        lockCashCustomer(expected.userId());
        var current = currentProviderSnapshot(expected);
        if (current == null || !matchesProviderQuery(current, observed)) return false;
        boolean recover = current.orphanedProviderPayout() || "PROCESSING".equals(current.status());
        if (!recover && !("SENT".equals(current.status()) && "provider".equals(current.payoutSource())
                && Objects.equals(current.providerCid(), observed.cid()))) return false;
        if (recover && current.payoutSource() != null && !"provider".equals(current.payoutSource())) return false;
        bindProviderCid(current, observed.cid(), true);
        if (recover) {
            if (!recoverProviderSubmission(current, observed.cid()))
                throw new BizException(409, "CREGIS_PAYOUT_RECOVERY_STATE_CONFLICT");
            recordProviderQueryEvidence(mapper.payout(current.withdrawalNo()), observed);
        }
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public String recoverProviderSubmission(WithdrawalPayoutMapper.PayoutRow expected, CregisGateway.PayoutOrder observed,
                                             String actor, String reason, String queriedConflictRef) {
        lockCashCustomer(expected.userId());
        var current = currentProviderSnapshot(expected);
        if (current == null || !"provider".equals(current.payoutSource()) || !matchesProviderQuery(current, observed))
            throw new BizException(409, "CREGIS_PAYOUT_RECOVERY_STATE_CONFLICT");
        long providerCid = observed.cid();
        String state = current.status();
        if ("REFUNDED".equals(state)) {
            var conflict = mapper.closedReceiptConflict(current.withdrawalNo(), providerCid);
            if (!"REFUNDED".equals(expected.status()) || conflict == null
                    || !mapper.provenClosedCregisPayout(current.withdrawalNo(), providerCid))
                throw new BizException(409, "CREGIS_PAYOUT_RECOVERY_STATE_CONFLICT");
            if (!conflict.eventNo().equals(queriedConflictRef)) throw new BizException(409, "LATE_CONFLICT_STALE");
            bindProviderCid(current, providerCid, true);
            audit.recordRequired(AuditLogWriteRequest.builder()
                    .action("D2_CREGIS_PAYOUT_CLOSED_RECEIPT_RECONCILED").resourceType("WITHDRAWAL")
                    .resourceId(current.withdrawalNo()).bizNo(current.withdrawalNo()).userId(current.userId())
                    .actorType("ADMIN").actorUsername(actor).riskLevel("CRITICAL").result("SUCCESS")
                    .detail(Map.of("providerCid", providerCid, "providerStatus", observed.status().providerCode(),
                            "txid", observed.txid() == null ? "" : observed.txid(), "state", state,
                            "lateReceiptEventNo", conflict.eventNo(), "reason", reason)).build());
            return state;
        }
        if (!current.orphanedProviderPayout() && (current.providerCid() == null || !Set.of("SENT", "CONFIRMED", "FAILED").contains(state)))
            throw new BizException(409, "CREGIS_PAYOUT_RECOVERY_STATE_CONFLICT");
        bindProviderCid(current, providerCid, true);
        if (current.orphanedProviderPayout()) {
            if (!recoverProviderSubmission(current, providerCid))
                throw new BizException(409, "CREGIS_PAYOUT_RECOVERY_STATE_CONFLICT");
            current = mapper.payout(current.withdrawalNo());
        }
        recordProviderQueryEvidence(current, observed);
        state = mapper.payout(current.withdrawalNo()).status();
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D2_CREGIS_PAYOUT_CID_RECOVERED").resourceType("WITHDRAWAL")
                .resourceId(current.withdrawalNo()).bizNo(current.withdrawalNo()).userId(current.userId())
                .actorType("ADMIN").actorUsername(actor).riskLevel("CRITICAL").result("SUCCESS")
                .detail(Map.of("providerCid", providerCid, "providerIdempotencyKey", current.providerIdempotencyKey(),
                        "reason", reason, "state", state)).build());
        return state;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean retry(WithdrawalPayoutMapper.PayoutRow row, String error) {
        if ("provider".equals(row.payoutSource())) {
            lockCashCustomer(row.userId());
            var current = currentDispatch(row);
            if (current == null || !"provider".equals(current.payoutSource()) || current.providerCid() != null) return false;
            var binding = providerAttempts.lockByWithdrawalAttempt(current.withdrawalNo(), current.payoutAttemptNo());
            if (binding == null || !binding.matches(current) || binding.providerCid() != null) return false;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (mapper.releaseRetry(row.withdrawalNo(), safeError(error), now) != 1) return false;
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_DEFERRED").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("SYSTEM").actorUsername("withdrawal-payout-executor")
                .riskLevel("HIGH").result("FAILED")
                .detail(Map.of("error", safeError(error), "attempts", attempts(row),
                        "payoutDueAt", String.valueOf(row.payoutDueAt()))).build());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean orphaned(WithdrawalPayoutMapper.PayoutRow row, Long providerCid, String source, String error) {
        if ("provider".equals(source)) {
            lockCashCustomer(row.userId());
            var current = currentDispatch(row);
            if (current == null || current.payoutSource() != null && !"provider".equals(current.payoutSource())) return false;
            var binding = providerAttempts.lockByWithdrawalAttempt(current.withdrawalNo(), current.payoutAttemptNo());
            if (binding != null && !binding.matches(current)) return false;
            providerCid = binding == null ? current.providerCid() : binding.providerCid();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (mapper.markOrphaned(row.withdrawalNo(), providerCid, source, safeError(error), now) != 1) return false;
        long cid = providerCid == null ? 0L : providerCid;
        String hash = sha(attemptMaterial(row) + "|" + cid + "|" + source + "|ORPHANED|" + safeError(error));
        if (mapper.insertPayoutLedger("ORPH-" + hash.substring(0, 48), row.withdrawalNo(), cid,
                "SUBMISSION_UNKNOWN", "TX_ORPHANED", source, row.netReceive(), null, hash, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_ORPHAN_LEDGER_CONFLICT");
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_SUBMISSION_UNKNOWN").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("SYSTEM").actorUsername("withdrawal-payout-executor")
                .riskLevel("CRITICAL").result("FAILED")
                .detail(Map.of("error", safeError(error), "providerCid", cid, "source", source)).build());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean completeSandbox(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        String txid = "0x" + sha("sandbox:" + row.withdrawalNo());
        String payloadHash = sha(row.withdrawalNo() + "|" + providerCid + "|mock|SUCCEEDED|" + txid);
        return terminal(row, providerCid, "mock", "SBX-" + payloadHash.substring(0, 48),
                payloadHash, "CONFIRMED", txid, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean completeDevelopmentSimulation(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        String txid = "0x" + sha("development:" + row.withdrawalNo());
        String source = "dev-simulator";
        String payloadHash = sha(row.withdrawalNo() + "|" + providerCid + "|" + source
                + "|SUCCEEDED|" + txid);
        return terminal(row, providerCid, source, "DEV-" + payloadHash.substring(0, 48),
                payloadHash, "CONFIRMED", txid, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean terminal(WithdrawalPayoutMapper.PayoutRow row, long providerCid, String source,
                            String eventNo, String payloadHash, String status, String txid, String failureReason) {
        if ("provider".equals(source) && "CONFIRMED".equals(status))
            throw new BizException(409,"CREGIS_CHAIN_PROOF_REQUIRED");
        return terminalChecked(row,providerCid,source,eventNo,payloadHash,status,txid,failureReason);
    }

    private boolean terminalChecked(WithdrawalPayoutMapper.PayoutRow row, long providerCid, String source,
                            String eventNo, String payloadHash, String status, String txid, String failureReason) {
        int attemptNo = row.payoutAttemptNo();
        boolean laterAttempt = attemptNo > 1;
        if (attemptNo < 1 || laterAttempt && !"provider".equals(source))
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_SETTLEMENT_UNAVAILABLE");
        // Lock before the first consistent read, including under MySQL REPEATABLE_READ.
        lockCashCustomer(row.userId());
        if ("provider".equals(source)) requireCurrentProvider(row, providerCid);
        String existingHash = mapper.payoutLedgerPayloadHash(eventNo);
        if (existingHash != null) {
            if (!existingHash.equals(payloadHash)) throw new BizException(409, "WITHDRAWAL_PAYOUT_EVENT_HASH_CONFLICT");
            return true;
        }
        if (!"CONFIRMED".equals(status) && !"FAILED".equals(status)) {
            throw new BizException(422, "WITHDRAWAL_PAYOUT_TERMINAL_STATUS_INVALID");
        }
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        if ("provider".equals(source) && "FAILED".equals(status)
                && (txid != null || protectsProviderReservationUnderLock(row, providerCid)))
            throw new BizException(409,"CREGIS_FAILURE_CONFLICTS_WITH_SUCCESS_EVIDENCE");
        boolean reservationProven = laterAttempt
                ? withdrawalFunds.hasCashReservation(row.withdrawalNo(), row.userId(), row.amount(), row.nexBurned(), attemptNo)
                : withdrawalFunds.hasCashReservation(row.withdrawalNo(), row.userId(), row.amount(), row.nexBurned());
        if (!reservationProven)
            throw new BizException(409,"该笔提现的预留资金尚未核实，请复核后重试");
        if (laterAttempt && !ledger.hasActiveCregisPayoutReserve(row.withdrawalNo(), attemptNo, row.amount()))
            throw new BizException(409, "CREGIS_PAYOUT_RESERVE_UNPROVEN");
        var fundBefore = productionSource(source) ? withdrawalFunds.begin(row.userId()) : null;
        if (mapper.insertPayoutLedger(eventNo, row.withdrawalNo(), providerCid, "CALLBACK", status,
                source, row.netReceive(), txid, payloadHash, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_CALLBACK_REPLAY_CONFLICT");
        }
        if (mapper.terminalOrder(row.withdrawalNo(), providerCid, status, txid,
                "FAILED".equals(status) ? safeError(failureReason) : null, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_TERMINAL_STATE_CONFLICT");
        }
        if ("CONFIRMED".equals(status)) {
            if ("BANK-VND".equals(row.chain()) && bankProvider(source))
                ledger.settleBankWithdrawalReserve(row.withdrawalNo(), row.amount(), providerCid, now);
            settlePending(row.userId(),row.amount(),now);
            if (fundBefore != null) {
                if (laterAttempt) withdrawalFunds.confirmed(fundBefore, row.withdrawalNo(), attemptNo, now);
                else withdrawalFunds.confirmed(fundBefore, row.withdrawalNo(), now);
            }
        } else {
            if ("BANK-VND".equals(row.chain()) && bankProvider(source))
                ledger.reverseLegacyBankWithdrawalReserve(row.withdrawalNo(), row.amount(), now);
            if ("provider".equals(source) && WithdrawalCompliancePolicy.supports(row.chain())) {
                if (laterAttempt) ledger.reverseBep20WithdrawalReserve(row.withdrawalNo(), attemptNo, row.amount(), now);
                else ledger.reverseBep20WithdrawalReserve(row.withdrawalNo(), row.amount(), now);
            }
            BigDecimal nexBurned = row.nexBurned() == null ? BigDecimal.ZERO : row.nexBurned();
            if (mapper.refundPending(row.userId(), row.amount(), nexBurned, now) != 1) {
                throw new BizException(409, "WITHDRAWAL_PENDING_REFUND_CONFLICT");
            }
            String walletReference = SupportWithdrawalFundSourceService.roundKey(row.withdrawalNo(), attemptNo);
            ledger.postLedgerEntryWithActualBalance(walletReference + ":PAYOUT:USDT:REFUND", row.userId(),
                    "WITHDRAW_PAYOUT_REFUND", "USDT", "IN", row.amount(), "POSTED",
                    "Provider payout failed; reserved withdrawal returned");
            if (nexBurned.signum() > 0) {
                String refundKey = walletReference + ":PAYOUT:NEX:REFUND";
                String remark = "Provider payout failed; UVT fee offset returned";
                if (laterAttempt) {
                    ledger.postLedgerEntryWithActualBalance(refundKey, row.userId(),
                            "WITHDRAW_PAYOUT_NEX_REFUND", "UVT", "IN", nexBurned, "POSTED", remark);
                } else {
                    ledger.postLedgerEntry(refundKey, row.userId(),
                            "WITHDRAW_PAYOUT_NEX_REFUND", "UVT", "IN", nexBurned, "POSTED", remark);
                }
            }
            if (fundBefore != null) {
                if (laterAttempt) withdrawalFunds.returned(fundBefore, row.withdrawalNo(), attemptNo);
                else withdrawalFunds.returned(fundBefore, row.withdrawalNo());
            }
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("CONFIRMED".equals(status) ? "D5_WITHDRAWAL_PAYOUT_CONFIRMED" : "D5_WITHDRAWAL_PAYOUT_FAILED")
                .resourceType("WITHDRAWAL").resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo())
                .userId(row.userId()).actorType("PROVIDER").actorUsername(source)
                .riskLevel("CRITICAL").result("CONFIRMED".equals(status) ? "SUCCESS" : "FAILED")
                .detail(Map.of("providerCid", providerCid, "source", source, "eventNo", eventNo,
                        "status", status, "txid", txid == null ? "" : txid)).build());
        if ("provider".equals(source)) {
            Map<String,Object> payload = new java.util.LinkedHashMap<>();
            payload.put("withdrawal_id",row.withdrawalNo()); payload.put("user_id",row.userId());
            if (laterAttempt) payload.put("payout_attempt_no", attemptNo);
            payload.put("amount",row.amount()); payload.put("currency","USDT"); payload.put("state",status);
            payload.put("operator","cregis-payout");
            payload.put("reason","CONFIRMED".equals(status) ? "CREGIS_CHAIN_CONFIRMED" : safeError(failureReason));
            if ("CONFIRMED".equals(status)) {
                payload.put("chain_tx_hash",txid); payload.put("confirmed_at",now.toString());
            } else {
                payload.put("address_hash",sha(row.targetAddress().trim()));
                payload.put("risk_score",mapper.payoutRiskScore(row.withdrawalNo()));
            }
            if ("CONFIRMED".equals(status))
                outbox.publish("WITHDRAWAL",row.withdrawalNo(),"withdraw.confirmed",payload);
            else outbox.publish("WITHDRAWAL",row.withdrawalNo(),"withdraw.refunded",payload);
        }
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordVerifiedCallback(WithdrawalPayoutMapper.PayoutRow row, long providerCid,
                                       int providerStatus, String txid, String eventNo, String payloadHash, LocalDateTime now) {
        lockCashCustomer(row.userId());
        var current = currentProviderSnapshot(row);
        var attempt = providerAttempts.lockByWithdrawalAttempt(row.withdrawalNo(), row.payoutAttemptNo());
        if (attempt == null && current != null && current.payoutAttemptNo() == 1 && validProviderSnapshot(current)
                && mapper.payoutByProviderKey(current.providerIdempotencyKey()) != null) {
            // The previous deployment could claim a first round after the migration's backfill.
            boolean recovering = "PROCESSING".equals(current.status()) || current.orphanedProviderPayout();
            if (current.providerCid() == null ? recovering && (current.payoutSource() == null || "provider".equals(current.payoutSource()))
                    : "provider".equals(current.payoutSource()) && current.providerCid() == providerCid) {
                providerAttempts.register(current);
                attempt = providerAttempts.lockByWithdrawalAttempt(row.withdrawalNo(), 1);
                if (attempt != null && attempt.matches(current) && current.providerCid() != null) {
                    var evidence = mapper.providerEvidence(current.withdrawalNo(), providerCid);
                    if (evidence != null && !"CREGIS_SUBMISSION_ID_MISMATCH".equals(evidence.failureReason())
                            && !"CREGIS_SUBMISSION_ID_MISMATCH".equals(evidence.lastBroadcastError())) {
                        bindProviderCid(current, providerCid, false);
                        attempt = providerAttempts.lockByWithdrawalAttempt(row.withdrawalNo(), 1);
                    }
                }
            }
        }
        if (providerCid <= 0 || attempt == null || !attempt.matches(row)
                || (attempt.providerCid() != null ? attempt.providerCid() != providerCid
                   : current == null || current.providerCid() != null && current.providerCid() != providerCid
                     || !("PROCESSING".equals(current.status()) || current.orphanedProviderPayout())
                     || current.payoutSource() != null && !"provider".equals(current.payoutSource())))
            throw new BizException(409, "CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");
        mapper.insertAttemptCallbackInbox(new WithdrawalPayoutMapper.CallbackInboxRow(eventNo, row.withdrawalNo(), providerCid,
                providerStatus, txid, payloadHash, row.payoutAttemptNo(), attempt.providerRequestKey()), now);
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordClosedProviderConflict(WithdrawalPayoutMapper.PayoutRow row,
                                             WithdrawalPayoutMapper.CallbackInboxRow event) {
        lockCashCustomer(row.userId());
        requireCurrentProvider(row, event.providerCid());
        if (!mapper.provenClosedCregisPayout(row.withdrawalNo(), event.providerCid()))
            throw new BizException(409, "CREGIS_CALLBACK_TERMINAL_CONFLICT");
        LocalDateTime now = LocalDateTime.now(clock);
        String existingHash = mapper.payoutLedgerPayloadHash(event.eventNo());
        if (existingHash == null) {
            if (mapper.insertPayoutLedger(event.eventNo(), row.withdrawalNo(), event.providerCid(),
                    "CLOSED_RECEIPT_CONFLICT", "REFUNDED", "provider", row.netReceive(),
                    event.txid(), event.payloadHash(), now) != 1) {
                throw new BizException(409, "WITHDRAWAL_PAYOUT_CONFLICT_REPLAY");
            }
            audit.recordRequired(AuditLogWriteRequest.builder()
                    .action("D5_WITHDRAWAL_PAYOUT_CLOSED_RECEIPT_CONFLICT").resourceType("WITHDRAWAL")
                    .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                    .actorType("PROVIDER").actorUsername("provider").riskLevel("CRITICAL").result("FAILED")
                    .detail(Map.of("providerCid", event.providerCid(), "providerStatus", event.providerStatus(),
                            "eventNo", event.eventNo(), "txid", event.txid() == null ? "" : event.txid())).build());
        } else if (!existingHash.equals(event.payloadHash())) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_EVENT_HASH_CONFLICT");
        }
        if (mapper.finishCallbackInbox(event.eventNo(), now) != 1)
            throw new BizException(409, "CREGIS_CALLBACK_INBOX_STATE_CONFLICT");
    }

    @Transactional(rollbackFor = Exception.class)
    public void acknowledgeClosedProviderFailure(WithdrawalPayoutMapper.PayoutRow row,
            WithdrawalPayoutMapper.CallbackInboxRow event, CregisGateway.PayoutStatus failure) {
        lockCashCustomer(row.userId());
        requireCurrentProvider(row, event.providerCid());
        var evidence = mapper.providerEvidence(row.withdrawalNo(), event.providerCid());
        if (evidence == null
                || !("CREGIS_" + failure.name()).equals(evidence.failureReason())
                || !mapper.provenClosedCregisPayout(row.withdrawalNo(), event.providerCid())) {
            throw new BizException(409, "CREGIS_CALLBACK_TERMINAL_CONFLICT");
        }
        // The original failure was already settled and closed. Later evidence cannot re-open it.
        providerProgress(row, event.providerCid(), event.eventNo(), event.payloadHash(), failure.providerCode(), null);
    }

    /** Preserve broadcast or conflict observed while checking a callback or binding the original CID. */
    @Transactional(rollbackFor = Exception.class)
    public void recordProviderQueryEvidence(WithdrawalPayoutMapper.PayoutRow row, CregisGateway.PayoutOrder observed) {
        if (!("SENT".equals(row.status()) || row.orphanedProviderPayout())
                || observed.txid() == null && observed.status() != CregisGateway.PayoutStatus.FAILED) return;
        String hash = providerQueryPayloadHash(row.withdrawalNo(), observed);
        String eventNo = "CREGIS-QRY-" + hash.substring(0, 48);
        int code = observed.status().providerCode();
        if (code == 0 || code == 1 || code == 5 || code == 6)
            providerProgress(row, observed.cid(), eventNo, hash, code, observed.txid());
        else
            holdAmbiguousCallback(row, observed.cid(), eventNo, hash, code, observed.txid());
    }

    static String providerQueryPayloadHash(String withdrawalNo, CregisGateway.PayoutOrder observed) {
        return sha(withdrawalNo + "|" + observed.cid() + "|QUERY|" + observed.status().providerCode() + "|" + observed.txid());
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean providerProgress(WithdrawalPayoutMapper.PayoutRow row, long providerCid,
                                    String eventNo, String payloadHash, int providerStatus, String txid) {
        // Serialize success evidence with a concurrent pre-broadcast failure refund.
        lockCashCustomer(row.userId());
        requireCurrentProvider(row, providerCid);
        String existingHash = mapper.payoutLedgerPayloadHash(eventNo);
        if (existingHash != null) {
            if (!existingHash.equals(payloadHash)) throw new BizException(409, "WITHDRAWAL_PAYOUT_EVENT_HASH_CONFLICT");
            return true;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (mapper.insertPayoutLedger(eventNo, row.withdrawalNo(), providerCid, "PROVIDER_PROGRESS",
                "PROVIDER_" + providerStatus, "provider", row.netReceive(), txid, payloadHash, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_PROGRESS_REPLAY_CONFLICT");
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_PROVIDER_PROGRESS").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("PROVIDER").actorUsername("provider").riskLevel("HIGH").result("SUCCESS")
                .detail(Map.of("providerCid", providerCid, "providerStatus", providerStatus,
                        "eventNo", eventNo, "txid", txid == null ? "" : txid)).build());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean holdAmbiguousCallback(WithdrawalPayoutMapper.PayoutRow row, long providerCid,
                                         String eventNo, String payloadHash, int providerStatus, String txid) {
        lockCashCustomer(row.userId());
        requireCurrentProvider(row, providerCid);
        String existingHash = mapper.payoutLedgerPayloadHash(eventNo);
        if (existingHash != null) {
            if (!existingHash.equals(payloadHash)) throw new BizException(409, "WITHDRAWAL_PAYOUT_EVENT_HASH_CONFLICT");
            return true;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        var evidence = mapper.providerEvidence(row.withdrawalNo(), providerCid);
        String retainedReason = retainedProviderReason(row.chain(), evidence);
        if (mapper.insertPayoutLedger(eventNo, row.withdrawalNo(), providerCid, "AMBIGUOUS_CALLBACK",
                "TX_ORPHANED", "provider", row.netReceive(), txid, payloadHash, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_AMBIGUOUS_REPLAY_CONFLICT");
        }
        if (mapper.holdAmbiguousCallback(row.withdrawalNo(), providerCid,
                retainedReason != null ? retainedReason : PAYOUT_EVIDENCE_CONFLICT, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_PAYOUT_AMBIGUOUS_STATE_CONFLICT");
        }
        audit.recordRequired(AuditLogWriteRequest.builder()
                .action("D5_WITHDRAWAL_PAYOUT_AMBIGUOUS_CALLBACK_HOLD").resourceType("WITHDRAWAL")
                .resourceId(row.withdrawalNo()).bizNo(row.withdrawalNo()).userId(row.userId())
                .actorType("PROVIDER").actorUsername("provider").riskLevel("CRITICAL").result("FAILED")
                .detail(Map.of("providerCid", providerCid, "providerStatus", providerStatus,
                        "eventNo", eventNo, "txid", txid == null ? "" : txid)).build());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean protectsProviderReservation(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        lockCashCustomer(row.userId());
        requireCurrentProvider(row, providerCid);
        return protectsProviderReservationUnderLock(row, providerCid);
    }

    private boolean protectsProviderReservationUnderLock(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        return protectsProviderReservationUnderLock(row, mapper.providerEvidence(row.withdrawalNo(), providerCid));
    }

    private boolean protectsProviderReservationUnderLock(WithdrawalPayoutMapper.PayoutRow row,
            WithdrawalPayoutMapper.ProviderEvidence evidence) {
        return evidence != null && evidence.providerCid() != null && (mapper.hasProviderSuccessEvidence(row.withdrawalNo())
                || retainedProviderReason(row.chain(), evidence) != null || hasOrderTxid(row.chain(), evidence));
    }

    static String retainedProviderReason(String chain, WithdrawalPayoutMapper.ProviderEvidence evidence) {
        if (evidence == null) return null;
        String reason = evidence.lastBroadcastError() == null ? evidence.failureReason() : evidence.lastBroadcastError();
        boolean conflict = evidence.ledgerConflict() || PAYOUT_EVIDENCE_CONFLICT.equals(reason)
                || reason != null && reason.startsWith("CREGIS_FAILURE_WITH_TXID_STATUS_");
        boolean unknownSubmission = evidence.unknownSubmission() || reason != null && (reason.startsWith("CREGIS_SUBMISSION_")
                || "CREGIS_DUPLICATE_BUSINESS_ID_UNKNOWN".equals(reason) || "CREGIS_RESPONSE_INVALID".equals(reason));
        // Legacy ERC20 orphan states lack an explicit loss marker. Unknown create and provider conflict have separate evidence.
        if ("USDT-ERC20".equals(chain) && ("DEAD".equals(evidence.status())
                || "TX_ORPHANED".equals(evidence.status()) && (ERC20_CONFIRMATION_LOST.equals(reason)
                    || ERC20_CONFIRMATION_LOST.equals(evidence.failureReason())
                    || evidence.providerCid() != null && (hasOrderTxid(chain, evidence) || !unknownSubmission && !conflict))))
            return ERC20_CONFIRMATION_LOST;
        return conflict ? PAYOUT_EVIDENCE_CONFLICT : null;
    }

    private static boolean hasOrderTxid(String chain, WithdrawalPayoutMapper.ProviderEvidence evidence) {
        return CregisNetwork.fromNetwork(chain.substring(5)).validTxid(evidence.txid());
    }

    private int attempts(WithdrawalPayoutMapper.PayoutRow row) {
        return row.attempts() == null ? 1 : row.attempts() + 1;
    }

    private boolean productionSource(String source) { return "provider".equals(source) || bankProvider(source); }

    private static boolean bankProvider(String source) {
        return "hdpay".equals(source) || "allpay".equals(source);
    }

    private String safeError(String value) {
        String safe = value == null || value.isBlank() ? "CREGIS_PROVIDER_UNAVAILABLE" : value.trim();
        return safe.length() <= 120 ? safe : safe.substring(0, 120);
    }

    private static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", impossible);
        }
    }
}
