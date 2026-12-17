package ffdd.opsconsole.treasury.infrastructure;


import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.treasury.domain.TreasuryCoverageSource;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import ffdd.opsconsole.treasury.mapper.TreasuryLedgerMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class MybatisTreasuryLedgerRepository implements TreasuryLedgerRepository {
    private final TreasuryLedgerMapper mapper;
    private final EventOutboxService outboxService;
    private final ffdd.opsconsole.treasury.facade.SupportCommissionCaptureFacade commissionCapture;

    @Override
    public long countDeposits(LocalDateTime since, String status) {
        return mapper.countDeposits(since, status);
    }

    @Override
    public long countWithdrawals(LocalDateTime since, String status) {
        return mapper.countWithdrawals(since, status);
    }

    @Override
    public long countExchanges(LocalDateTime since, String status) {
        return mapper.countExchanges(since, status);
    }

    @Override
    public long countLedgers(LocalDateTime since, String direction) {
        return mapper.countLedgers(since, direction);
    }

    @Override
    public BigDecimal sumUsdtAvailable() {
        return nz(mapper.sumUsdtAvailable());
    }

    @Override
    public BigDecimal sumPendingWithdraw() {
        return nz(mapper.sumPendingWithdraw());
    }

    @Override
    public BigDecimal sumNexAvailable() {
        return nz(mapper.sumNexAvailable());
    }

    @Override
    public BigDecimal legacyLockOtherLiabilityUsd() {
        return nz(mapper.legacyLockOtherLiabilityUsd());
    }

    @Override
    public BigDecimal pendingUnverifiedDepositUsdt() {
        return nz(mapper.pendingUnverifiedDepositUsdt());
    }

    @Override
    public BigDecimal vietQrHeldReserveUsdt() {
        return nz(mapper.vietQrHeldReserveUsdt());
    }

    @Override
    public BigDecimal sumActiveStakingPrincipalUsdt() {
        return nz(mapper.sumActiveStakingPrincipalUsdt());
    }

    @Override
    public BigDecimal sumActiveStakingInterestUsdt() {
        return nz(mapper.sumActiveStakingInterestUsdt());
    }

    @Override
    public BigDecimal sumActiveNexLocked() {
        return nz(mapper.sumActiveNexLocked());
    }

    @Override
    public BigDecimal sumActiveNexReward() {
        return nz(mapper.sumActiveNexReward());
    }

    @Override
    public BigDecimal sumActiveWithdrawalQueueUsdt() {
        return nz(mapper.sumActiveWithdrawalQueueUsdt());
    }

    @Override
    public BigDecimal sumWithdrawalRequested24hUsdt() {
        return nz(mapper.sumWithdrawalRequested24hUsdt());
    }

    @Override
    public long countActiveWithdrawalQueue() {
        return mapper.countActiveWithdrawalQueue();
    }

    @Override
    public BigDecimal avgActiveWithdrawalQueueRiskScore() {
        return nz(mapper.avgActiveWithdrawalQueueRiskScore());
    }

    @Override
    public BigDecimal sumPendingCommissionUsdt() {
        return nz(mapper.sumPendingCommissionUsdt());
    }

    @Override
    public CommissionCoverageAmounts commissionCoverageAmounts() {
        return mapper.commissionCoverageAmounts();
    }

    @Override
    public TreasuryCoverageSource.Overview overviewCoverage(String redlineKey, String healthyKey) {
        return mapper.overviewCoverage(redlineKey, healthyKey);
    }

    @Override
    public BigDecimal sumNetUsdtFlowBetween(LocalDateTime startAt, LocalDateTime endAt) {
        return nz(mapper.sumNetUsdtFlowBetween(startAt, endAt));
    }

    @Override
    public Map<LocalDateTime, BigDecimal> reserveFlowsSince(List<LocalDateTime> starts, LocalDateTime end) {
        var ordered = starts.stream().distinct().sorted(java.util.Comparator.reverseOrder()).toList();
        var intervals = new BigDecimal[ordered.size()];
        for (var row : mapper.reserveIntervals(ordered, ordered.get(ordered.size() - 1), end)) {
            intervals[row.bucket()] = row.net();
        }
        var totals = new HashMap<LocalDateTime, BigDecimal>();
        BigDecimal cumulative = BigDecimal.ZERO;
        for (int i = 0; i < intervals.length; i++) {
            cumulative = cumulative.add(nz(intervals[i]));
            totals.put(ordered.get(i), cumulative);
        }
        return totals;
    }

    @Override
    public List<Map<String, Object>> liquidityFlowWindows(LocalDateTime startAt, LocalDateTime endAt) {
        return Optional.ofNullable(mapper.liquidityFlowWindows(startAt, endAt)).orElseGet(List::of);
    }

    @Override
    public List<Map<String, Object>> monthlyGrowthFlowWindows(LocalDateTime startAt, LocalDateTime endAt) {
        return Optional.ofNullable(mapper.monthlyGrowthFlowWindows(startAt, endAt)).orElseGet(List::of);
    }

    @Override
    public List<Map<String, Object>> maturityBuckets(LocalDateTime startAt, LocalDateTime endAt) {
        return mapper.maturityBuckets(startAt, endAt, 30, "LINEAR");
    }

    @Override
    public List<Map<String, Object>> maturityBuckets(
            LocalDateTime startAt, LocalDateTime endAt, int withdrawCooldownDays, String interestMode) {
        return mapper.maturityBuckets(startAt, endAt, withdrawCooldownDays, interestMode);
    }

    @Override
    public List<Map<String, Object>> trialStressBuckets(LocalDateTime startAt, LocalDateTime endAt) {
        return mapper.trialStressBuckets(startAt, endAt);
    }

    @Override
    public List<BigDecimal> riskPressureSeries(LocalDateTime since) {
        var calendar = BusinessCalendar.legacy();
        var today = calendar.dateAtStorage(since.plusDays(7));
        return mapper.riskPressureSeries(today.minusDays(7), calendar.storageStart(today).minusDays(7),
                        calendar.storageStart(today.plusDays(1))).stream()
                .map(this::nz)
                .toList();
    }

    @Override
    public List<Map<String, Object>> riskRuleBuckets(LocalDateTime since) {
        return mapper.riskRuleBuckets(since);
    }

    @Override
    public List<Map<String, Object>> riskSeverityBuckets(LocalDateTime since) {
        return mapper.riskSeverityBuckets(since);
    }

    @Override
    public List<Map<String, Object>> riskVolumeBuckets(LocalDateTime since) {
        return mapper.riskVolumeBuckets(since);
    }

    @Override
    public Map<String, Object> currentK4RiskScoreSnapshot() {
        return Optional.ofNullable(mapper.currentK4RiskScoreSnapshot()).orElseGet(Map::of);
    }

    @Override
    public BigDecimal currentReserveUsd() {
        return nz(mapper.currentReserveUsd());
    }

    @Override
    public BigDecimal injectedCumulativeUsd() {
        return nz(mapper.injectedCumulativeUsd());
    }

    @Override
    public BigDecimal genesisDailyLiabilityUsd() {
        return nz(mapper.genesisDailyLiabilityUsd());
    }

    @Override
    public boolean reserveVoucherExists(String voucherNo) {
        return mapper.countReserveVoucher(trim(voucherNo)) > 0;
    }

    @Override
    public BigDecimal walletLedgerReconciliationGapUsdt() {
        return nz(mapper.walletLedgerReconciliationGapUsdt());
    }

    @Override
    public Optional<BigDecimal> latestNexUsdtPrice() {
        return Optional.ofNullable(mapper.latestNexUsdtPrice()).map(this::nz);
    }

    @Override
    public void recordReserveInjection(String voucherNo, BigDecimal amountUsd, String reason, String operator, String idempotencyKey) {
        mapper.insertReserveInjection(
                "RSV-D3-" + java.util.UUID.randomUUID(),
                trim(voucherNo),
                nz(amountUsd).setScale(2, java.math.RoundingMode.HALF_UP),
                trim(reason),
                trim(operator),
                trim(idempotencyKey));
    }

    @Override
    public void recordWithdrawalReserve(
            String withdrawalNo, BigDecimal amountUsd, String reason, String operator, String idempotencyKey) {
        writeWithdrawalReserve(withdrawalReserveKeys(withdrawalNo), amountUsd, reason, operator, idempotencyKey);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void recordWithdrawalReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd,
                                        String reason, String operator, String idempotencyKey) {
        var order = mapper.lockCregisReserveWithdrawal(withdrawalNo, payoutAttemptNo);
        if (payoutAttemptNo < 2 || order == null || !isCregisChain(order.chain())
                || !"REVIEW_PASSED".equals(order.status()) || order.payoutSource() != null && !order.payoutSource().isBlank()
                || order.txid() != null && !order.txid().isBlank() || order.amount() == null || amountUsd == null
                || order.amount().compareTo(amountUsd) != 0 || amountUsd.signum() <= 0) {
            throw new BizException(409, "CREGIS_ROUND_RESERVE_ORDER_MISMATCH");
        }
        var keys = withdrawalReserveKeys(withdrawalNo, payoutAttemptNo);
        if (!mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher()).isEmpty())
            throw new BizException(409, "CREGIS_ROUND_RESERVE_ALREADY_RETURNED");
        writeWithdrawalReserve(keys, amountUsd, reason, operator, idempotencyKey);
    }

    private void writeWithdrawalReserve(WithdrawalReserveKeys keys, BigDecimal amountUsd, String reason,
                                        String operator, String idempotencyKey) {
        String reserveNo = keys.reserveNo(), voucherNo = keys.voucherNo();
        BigDecimal amount = nz(amountUsd).setScale(6, java.math.RoundingMode.UNNECESSARY);
        var existing = mapper.lockReserveEntries(reserveNo, voucherNo);
        if (!existing.isEmpty()) {
            // Returning an unsent approval to compliance review must retain its original cash reservation.
            requireReserveEntry(existing, reserveNo, voucherNo, "OUT", amount, null);
            return;
        }
        if (mapper.insertTopupReserveEntry(
                reserveNo,
                voucherNo,
                "OUT",
                amount,
                trim(reason),
                trim(operator),
                trim(idempotencyKey)) != 1) {
            throw new IllegalStateException("WITHDRAWAL_RESERVE_WRITE_FAILED");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void settleBankWithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, long providerId, LocalDateTime now) {
        if (providerId <= 0) throw new IllegalStateException("BANK_RESERVE_PROVIDER_REQUIRED");
        BigDecimal amount = requireBankAmount(withdrawalNo, amountUsd);
        // Earlier releases posted OUT at approval. Retain that immutable entry and
        // compensate it exactly once before using the new settlement-only voucher.
        reverseLegacyBankWithdrawalReserve(withdrawalNo, amount, now);
        String key = safeBiz(withdrawalNo);
        writeBankReserveEntry(compactKey("RSV-WD-PAID-", key, 64), compactKey("WD-PAID-", key, 96),
                "OUT", amount, "HDPay success: withdrawal reserve settlement", "hdpay:" + providerId, now);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reverseLegacyBankWithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, LocalDateTime now) {
        BigDecimal amount = requireBankAmount(withdrawalNo, amountUsd);
        String key = safeBiz(withdrawalNo);
        String reserveNo = compactKey("RSV-WD-", key, 64), voucherNo = compactKey("WD-", key, 96);
        var rows = mapper.lockReserveEntries(reserveNo, voucherNo);
        if (rows.isEmpty()) return; // New bank approvals never post an actual cash OUT.
        requireReserveEntry(rows, reserveNo, voucherNo, "OUT", amount, null);
        writeBankReserveEntry(compactKey("RSV-WD-REV-", key, 64), compactKey("WD-REV-", key, 96),
                "IN", amount, "Correction of bank reserve posted before provider success: " + voucherNo,
                "reverse:" + voucherNo, now);
    }

    private BigDecimal requireBankAmount(String withdrawalNo, BigDecimal amountUsd) {
        BigDecimal stored = mapper.lockBankWithdrawalAmount(withdrawalNo);
        if (amountUsd == null || amountUsd.signum() <= 0 || stored == null || stored.compareTo(amountUsd) != 0)
            throw new IllegalStateException("BANK_RESERVE_ORDER_AMOUNT_MISMATCH");
        return amountUsd.setScale(6, java.math.RoundingMode.UNNECESSARY);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reverseBep20WithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, LocalDateTime now) {
        returnProviderReserve(withdrawalNo, 1, mapper.lockReserveWithdrawal(withdrawalNo), amountUsd, now);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasActiveCregisPayoutReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd) {
        return hasActiveCregisPayoutReserve(withdrawalNo, payoutAttemptNo, amountUsd, true);
    }

    @Override
    public boolean hasActiveCregisPayoutReserveForRead(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd) {
        return hasActiveCregisPayoutReserve(withdrawalNo, payoutAttemptNo, amountUsd, false);
    }

    private boolean hasActiveCregisPayoutReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd, boolean lock) {
        if (payoutAttemptNo < 1 || amountUsd == null || amountUsd.signum() <= 0) return false;
        var order = lock ? mapper.lockCregisReserveWithdrawal(withdrawalNo, payoutAttemptNo)
                : mapper.readCregisReserveWithdrawal(withdrawalNo, payoutAttemptNo);
        if (order == null || !isCregisChain(order.chain()) || order.amount() == null
                || order.amount().compareTo(amountUsd) != 0) return false;
        var keys = withdrawalReserveKeys(withdrawalNo, payoutAttemptNo);
        var original = lock ? mapper.lockReserveEntries(keys.reserveNo(), keys.voucherNo())
                : mapper.readReserveEntries(keys.reserveNo(), keys.voucherNo());
        return matchesReserveEntry(original, keys.reserveNo(), keys.voucherNo(), "OUT", amountUsd, null)
                && (lock ? mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher())
                        : mapper.readReserveEntries(keys.reversalNo(), keys.reversalVoucher())).isEmpty();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void reverseBep20WithdrawalReserve(
            String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd, LocalDateTime now) {
        if (payoutAttemptNo < 1) throw new IllegalStateException("BEP20_RESERVE_RETURN_STATE_INVALID");
        returnProviderReserve(withdrawalNo, payoutAttemptNo,
                mapper.lockCregisReserveWithdrawal(withdrawalNo, payoutAttemptNo), amountUsd, now);
    }

    private void returnProviderReserve(String withdrawalNo, int payoutAttemptNo, TreasuryLedgerMapper.ReserveWithdrawal order,
                                       BigDecimal amountUsd, LocalDateTime now) {
        if (order == null || !isCregisChain(order.chain()) || !"FAILED".equals(order.status())
                || !"provider".equals(order.payoutSource()) || (order.txid() != null && !order.txid().isBlank()))
            throw new IllegalStateException("BEP20_RESERVE_RETURN_STATE_INVALID");
        returnBep20Reserve(withdrawalNo, payoutAttemptNo, order, amountUsd, now, false);
    }

    private static boolean isCregisChain(String chain) {
        return "USDT-BEP20".equals(chain) || "USDT-ERC20".equals(chain) || "USDT-TRC20".equals(chain);
    }

    private void returnBep20Reserve(String withdrawalNo, int payoutAttemptNo, TreasuryLedgerMapper.ReserveWithdrawal order,
                                    BigDecimal amountUsd, LocalDateTime now, boolean beforeApproval) {
        if (amountUsd == null || amountUsd.signum() <= 0 || order.amount() == null
                || order.amount().compareTo(amountUsd) != 0 || now == null)
            throw new IllegalStateException("BEP20_RESERVE_ORDER_AMOUNT_MISMATCH");
        BigDecimal amount = amountUsd.setScale(6, java.math.RoundingMode.UNNECESSARY);
        var keys = withdrawalReserveKeys(withdrawalNo, payoutAttemptNo);
        var original = mapper.lockReserveEntries(keys.reserveNo(), keys.voucherNo());
        if (original.isEmpty() && beforeApproval) {
            if (!mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher()).isEmpty())
                throw new IllegalStateException("BEP20_RESERVE_ORIGINAL_MISSING");
            return;
        }
        requireReserveEntry(original, keys.reserveNo(), keys.voucherNo(), "OUT", amount, null);
        String evidence = "reverse:" + keys.voucherNo();
        var reversal = mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher());
        if (!reversal.isEmpty()) {
            requireReserveEntry(reversal, keys.reversalNo(), keys.reversalVoucher(), "IN", amount, evidence);
            return;
        }
        if (mapper.insertBep20ReserveReversal(keys.reversalNo(), keys.reversalVoucher(), amount, evidence, now) != 1)
            throw new IllegalStateException("BEP20_RESERVE_RETURN_WRITE_FAILED");
    }

    private void writeBankReserveEntry(String reserveNo, String voucherNo, String direction, BigDecimal amount,
                                       String reason, String evidence, LocalDateTime now) {
        var existing = mapper.lockReserveEntries(reserveNo, voucherNo);
        if (!existing.isEmpty()) {
            requireReserveEntry(existing, reserveNo, voucherNo, direction, amount, evidence);
            return;
        }
        if (mapper.insertBankReserveEntry(reserveNo, voucherNo, direction, amount, reason, evidence, now) != 1)
            throw new IllegalStateException("BANK_RESERVE_POST_FAILED");
    }

    private void requireReserveEntry(List<TreasuryLedgerMapper.ReserveEntry> rows, String reserveNo, String voucherNo,
                                     String direction, BigDecimal amount, String evidence) {
        if (!matchesReserveEntry(rows, reserveNo, voucherNo, direction, amount, evidence)) {
            throw new IllegalStateException("BANK_RESERVE_EVIDENCE_CONFLICT");
        }
    }

    private static boolean matchesReserveEntry(List<TreasuryLedgerMapper.ReserveEntry> rows, String reserveNo,
                                               String voucherNo, String direction, BigDecimal amount, String evidence) {
        if (rows.size() != 1) return false;
        var row = rows.get(0);
        return reserveNo.equals(row.reserveNo()) && voucherNo.equals(row.voucherNo()) && direction.equals(row.direction())
                && row.amountUsd() != null && row.amountUsd().compareTo(amount) == 0 && "CONFIRMED".equals(row.status())
                && Integer.valueOf(0).equals(row.deleted()) && (evidence == null || evidence.equals(row.idempotencyKey()));
    }

    private record WithdrawalReserveKeys(String reserveNo, String voucherNo, String reversalNo, String reversalVoucher) { }

    private WithdrawalReserveKeys withdrawalReserveKeys(String withdrawalNo) {
        return withdrawalReserveKeys(withdrawalNo, 1);
    }

    private WithdrawalReserveKeys withdrawalReserveKeys(String withdrawalNo, int payoutAttemptNo) {
        String key = safeBiz(withdrawalNo);
        String round = payoutAttemptNo == 1 ? "" : "R" + payoutAttemptNo + "-";
        return new WithdrawalReserveKeys(compactKey("RSV-WD-" + round, key, 64), compactKey("WD-" + round, key, 96),
                compactKey("RSV-WD-REV-" + round, key, 64), compactKey("WD-REV-" + round, key, 96));
    }

    private static boolean matchesWithdrawalReserve(WithdrawalReserveKeys keys,
            List<TreasuryLedgerMapper.ReserveEntry> original, List<TreasuryLedgerMapper.ReserveEntry> reversal, BigDecimal amount) {
        return matchesReserveEntry(original, keys.reserveNo(), keys.voucherNo(), "OUT", amount, null)
                && (reversal.isEmpty() || matchesReserveEntry(reversal, keys.reversalNo(), keys.reversalVoucher(),
                        "IN", amount, "reverse:" + keys.voucherNo()));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean frozenWithdrawalReserveProven(String withdrawalNo, BigDecimal amount) {
        var keys = withdrawalReserveKeys(withdrawalNo);
        var original = mapper.lockReserveEntries(keys.reserveNo(), keys.voucherNo());
        var reversal = mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher());
        return (original.isEmpty() && reversal.isEmpty()) || matchesWithdrawalReserve(keys, original, reversal, amount);
    }

    @Override
    public Set<String> withdrawalRefundReserveProofs(Map<String, BigDecimal> withdrawalAmounts,
                                                      Set<String> originalRequired, Set<String> bankRejects) {
        if (withdrawalAmounts.isEmpty()) return Set.of();
        var withdrawals = List.copyOf(withdrawalAmounts.entrySet());
        var lookups = new ArrayList<TreasuryLedgerMapper.WithdrawalReserveLookup>();
        for (int index = 0; index < withdrawals.size(); index++) {
            var keys = withdrawalReserveKeys(withdrawals.get(index).getKey());
            lookups.add(new TreasuryLedgerMapper.WithdrawalReserveLookup(index * 2, keys.reserveNo(), keys.voucherNo()));
            lookups.add(new TreasuryLedgerMapper.WithdrawalReserveLookup(index * 2 + 1, keys.reversalNo(), keys.reversalVoucher()));
        }
        // The database groups the evidence using the same comparisons as the locked write query.
        var entries = new HashMap<Integer, List<TreasuryLedgerMapper.ReserveEntry>>();
        for (var row : mapper.withdrawalReserveEntries(lookups)) {
            entries.computeIfAbsent(row.lookupOrdinal(), index -> new ArrayList<>()).add(row.entry());
        }
        var proven = new HashSet<String>();
        for (int index = 0; index < withdrawals.size(); index++) {
            var entry = withdrawals.get(index);
            var keys = withdrawalReserveKeys(entry.getKey());
            var original = entries.getOrDefault(index * 2, List.of());
            var reversal = entries.getOrDefault(index * 2 + 1, List.of());
            if (original.isEmpty() && !originalRequired.contains(entry.getKey())
                        && (reversal.isEmpty() || bankRejects.contains(entry.getKey()))
                    || matchesWithdrawalReserve(keys, original, reversal, entry.getValue())) {
                proven.add(entry.getKey());
            }
        }
        return proven;
    }

    @Override
    @Transactional
    public void refundWithdrawal(String withdrawalNo, Long userId, BigDecimal amount, String asset, String reason) {
        refundWithdrawal(withdrawalNo, userId, amount, asset, BigDecimal.ZERO, reason);
    }

    @Override
    @Transactional
    public void refundWithdrawal(
            String withdrawalNo,
            Long userId,
            BigDecimal amount,
            String asset,
            BigDecimal nexBurned,
            String reason) {
        refundWithdrawal(withdrawalNo, 1, userId, amount, asset, nexBurned, reason, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void refundFrozenWithdrawal(
            String withdrawalNo, Long userId, BigDecimal amount, String asset, BigDecimal nexBurned, String reason) {
        refundWithdrawal(withdrawalNo, 1, userId, amount, asset, nexBurned, reason, true);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void refundCregisWithdrawalRound(String withdrawalNo, int payoutAttemptNo, Long userId,
                                              BigDecimal amount, BigDecimal nexBurned, String reason) {
        if (payoutAttemptNo < 2 || !hasActiveCregisPayoutReserve(withdrawalNo, payoutAttemptNo, amount))
            throw new BizException(409, "RESERVATION_UNPROVEN");
        refundWithdrawal(withdrawalNo, payoutAttemptNo, userId, amount, "USDT", nexBurned, reason, false);
    }

    private void refundWithdrawal(
            String withdrawalNo, int payoutAttemptNo, Long userId, BigDecimal amount, String asset, BigDecimal nexBurned, String reason,
            boolean frozenClose) {
        if (!"USDT".equalsIgnoreCase(trim(asset))) {
            throw new IllegalStateException("WITHDRAWAL_REFUND_ASSET_UNSUPPORTED");
        }
        BigDecimal safeAmount = nz(amount).abs().setScale(6, java.math.RoundingMode.UNNECESSARY);
        BigDecimal safeNexBurned = nz(nexBurned).abs().setScale(6, java.math.RoundingMode.UNNECESSARY);
        boolean laterAttempt = payoutAttemptNo > 1;
        String walletReference = laterAttempt ? withdrawalNo + ":R" + payoutAttemptNo : withdrawalNo;
        WalletLedgerEntity providerRefund = mapper.findLedgerEntry(walletReference + ":PAYOUT:USDT:REFUND", "USDT", "IN");
        if (providerRefund != null) {
            assertSameLedgerFingerprint(providerRefund, userId, "WITHDRAW_PAYOUT_REFUND", safeAmount, "POSTED",
                    "Provider payout failed; reserved withdrawal returned");
            throw new BizException(409, "WITHDRAWAL_ALREADY_REFUNDED_BY_PROVIDER");
        }
        var order = laterAttempt ? mapper.lockCregisReserveWithdrawal(withdrawalNo, payoutAttemptNo)
                : mapper.lockReserveWithdrawal(withdrawalNo);
        if (order == null || !java.util.Objects.equals(userId, order.userId()) || order.amount() == null
                || order.amount().compareTo(safeAmount) != 0)
            throw new IllegalStateException("WITHDRAWAL_REFUND_ORDER_MISMATCH");
        boolean crypto = java.util.Set.of("USDT-BEP20", "USDT-ERC20", "USDT-TRC20").contains(order.chain());
        String key = laterAttempt ? "R" + payoutAttemptNo + "-" + safeBiz(withdrawalNo) : safeBiz(withdrawalNo);
        String refundNo = withdrawalReviewRefundKey("D2-REFUND-", key);
        String nexRefundNo = withdrawalReviewRefundKey("D2-NEX-REFUND-", key);
        if (frozenClose || crypto) {
            WalletLedgerEntity manualRefund = mapper.findLedgerEntry(refundNo, "USDT", "IN");
            if (manualRefund != null) {
                assertSameLedgerFingerprint(manualRefund, userId, "WITHDRAW_REFUND", safeAmount, "SUCCESS", trim(reason));
                throw new BizException(409, "WITHDRAWAL_ALREADY_REFUNDED");
            }
        }
        if (laterAttempt && (!crypto || mapper.findLedgerEntry(nexRefundNo, "UVT", "IN") != null
                || mapper.findLedgerEntry(walletReference + ":PAYOUT:NEX:REFUND", "UVT", "IN") != null)) {
            throw new BizException(409, "WITHDRAWAL_ALREADY_REFUNDED");
        }
        if (frozenClose) {
            if (!"REFUNDED".equals(order.status()) || !(crypto || "BANK-VND".equals(order.chain()))) {
                throw new IllegalStateException("FROZEN_WITHDRAWAL_REFUND_STATE_INVALID");
            }
            if (mapper.findLedgerEntry(nexRefundNo, "UVT", "IN") != null
                    || mapper.findLedgerEntry(withdrawalNo + ":PAYOUT:NEX:REFUND", "UVT", "IN") != null) {
                throw new BizException(409, "WITHDRAWAL_ALREADY_REFUNDED");
            }
            reverseFrozenWithdrawalReserve(withdrawalNo, safeAmount, reason);
        } else if (crypto) {
            if (!("REVIEW_REJECTED".equals(order.status()) || "REFUNDED".equals(order.status()))
                    || (order.txid() != null && !order.txid().isBlank())
                    || (order.payoutSource() != null && !order.payoutSource().isBlank()))
                throw new BizException(409, "BEP20_RESERVE_RETURN_STATE_INVALID");
            returnBep20Reserve(withdrawalNo, payoutAttemptNo, order, safeAmount, LocalDateTime.now(),
                    !laterAttempt && "REVIEW_REJECTED".equals(order.status()));
        }
        BigDecimal usdtBefore = frozenClose || laterAttempt ? mapper.lockCommissionWallet(userId, "USDT")
                : actualUserBalance(userId, "USDT").orElse(BigDecimal.ZERO);
        BigDecimal nexBefore = frozenClose || laterAttempt ? mapper.lockCommissionWallet(userId, "UVT")
                : actualUserBalance(userId, "UVT").orElse(BigDecimal.ZERO);
        if (usdtBefore == null || nexBefore == null) throw new BizException(409, "WITHDRAWAL_WALLET_UNAVAILABLE");
        if (mapper.releasePendingWithdrawalWithNex(userId, safeAmount, safeNexBurned) != 1) {
            throw new IllegalStateException("WITHDRAWAL_PENDING_FUNDS_INCONSISTENT");
        }
        insertImmutableLedgerEntry(
                refundNo,
                userId,
                "WITHDRAW_REFUND",
                "USDT",
                "IN",
                safeAmount,
                usdtBefore.add(safeAmount),
                "SUCCESS",
                trim(reason));
        if (safeNexBurned.signum() > 0) {
            insertImmutableLedgerEntry(
                    nexRefundNo,
                    userId,
                    "WITHDRAW_FEE_OFFSET_REFUND",
                    "UVT",
                    "IN",
                    safeNexBurned,
                    nexBefore.add(safeNexBurned),
                    "SUCCESS",
                    trim(reason));
        }
    }

    private void reverseFrozenWithdrawalReserve(String withdrawalNo, BigDecimal amount, String reason) {
        var keys = withdrawalReserveKeys(withdrawalNo);
        var original = mapper.lockReserveEntries(keys.reserveNo(), keys.voucherNo());
        var reversal = mapper.lockReserveEntries(keys.reversalNo(), keys.reversalVoucher());
        if (original.isEmpty() && reversal.isEmpty()) return;
        if (!matchesWithdrawalReserve(keys, original, reversal, amount)) {
            throw new BizException(409, "RESERVATION_UNPROVEN");
        }
        if (!reversal.isEmpty()) return;
        if (mapper.insertTopupReserveEntry(keys.reversalNo(), keys.reversalVoucher(), "IN", amount,
                trim(reason), "d2-refund-close", "reverse:" + keys.voucherNo()) != 1) {
            throw new IllegalStateException("FROZEN_WITHDRAWAL_RESERVE_RETURN_WRITE_FAILED");
        }
    }

    @Override
    public void recordTopupReserve(String paymentNo, BigDecimal amountUsd, String eventId) {
        recordTopupReserve(paymentNo, amountUsd, eventId, "D1 topup confirmed", "payment-gateway");
    }

    @Override
    public void recordManualTopupReserve(String paymentNo, BigDecimal amountUsd, String eventId, String operator) {
        recordTopupReserve(paymentNo, amountUsd, eventId, "D1 ADMIN manual topup confirmed", trim(operator));
    }

    @Override
    public void recordPurchaseRefundReserve(String intentNo, BigDecimal amountUsd, String operator) {
        String source = safeBiz(intentNo);
        if (mapper.insertTopupReserveEntry(compactKey("RSV-D1-REFUND-", source, 64), source, "IN",
                amountUsd.setScale(8, java.math.RoundingMode.UNNECESSARY),
                "D1 AllPay purchase funds refunded to wallet", trim(operator), "D1-PURCHASE-REFUND:" + source) != 1) {
            throw new IllegalStateException("PURCHASE_REFUND_RESERVE_WRITE_FAILED");
        }
    }

    private void recordTopupReserve(String paymentNo, BigDecimal amountUsd, String eventId,
                                   String reason, String operator) {
        String safePaymentNo = safeBiz(paymentNo);
        if (mapper.insertTopupReserveEntry(
                compactKey("RSV-TOPUP-", safePaymentNo, 64),
                safePaymentNo,
                "IN",
                nz(amountUsd).setScale(8, java.math.RoundingMode.UNNECESSARY),
                reason,
                operator,
                trim(eventId)) != 1) {
            throw new IllegalStateException("TOPUP_RESERVE_WRITE_FAILED");
        }
    }

    @Override
    public void reverseTopupReserve(String paymentNo, BigDecimal amountUsd, String idempotencyKey) {
        String safePaymentNo = safeBiz(paymentNo);
        if (mapper.insertTopupReserveEntry(
                compactKey("RSV-CB-", safePaymentNo, 64),
                compactKey("CB-", safePaymentNo, 96),
                "OUT",
                nz(amountUsd).setScale(8, java.math.RoundingMode.UNNECESSARY),
                "D1 chargeback reserve reversal",
                "d1-chargeback",
                trim(idempotencyKey)) != 1) {
            throw new IllegalStateException("TOPUP_RESERVE_REVERSAL_FAILED");
        }
    }

    private static void requireLedgerPrecision(BigDecimal amount, String asset, String businessType) {
        int scale = "USDT".equals(asset) && businessType.startsWith("CREGIS_REORG_") ? 8 : 6;
        if (amount.stripTrailingZeros().scale() > scale || amount.precision() - amount.scale() > 12)
            throw new IllegalArgumentException("D4_LEDGER_AMOUNT_PRECISION_OR_OVERFLOW");
    }

    @Override
    public long countLedgerBills(String type, Long userId, String keyword) {
        return mapper.countLedgerBills(trim(type), userId, trim(keyword), null, null, null, null);
    }

    @Override
    public long countLedgerBills(String type, Long userId, String keyword, String bizNo) {
        return mapper.countLedgerBills(trim(type), userId, trim(keyword), trim(bizNo), null, null, null);
    }

    @Override
    public long countLedgerBills(String type, Long userId, String keyword, String bizNo,
                                 String status, java.time.LocalDateTime from, java.time.LocalDateTime to) {
        return mapper.countLedgerBills(trim(type), userId, trim(keyword), trim(bizNo), trim(status), from, to);
    }

    @Override
    public List<TreasuryLedgerBillView> pageLedgerBills(String type, Long userId, String keyword, int pageSize, int offset) {
        return mapper.pageLedgerBills(trim(type), userId, trim(keyword), null, null, null, null, pageSize, offset);
    }

    @Override
    public List<TreasuryLedgerBillView> pageLedgerBills(
            String type, Long userId, String keyword, String bizNo, int pageSize, int offset) {
        return mapper.pageLedgerBills(trim(type), userId, trim(keyword), trim(bizNo), null, null, null, pageSize, offset);
    }

    @Override
    public List<TreasuryLedgerBillView> pageLedgerBills(
            String type, Long userId, String keyword, String bizNo, String status,
            java.time.LocalDateTime from, java.time.LocalDateTime to, int pageSize, long offset) {
        return mapper.pageLedgerBills(trim(type), userId, trim(keyword), trim(bizNo), trim(status), from, to, pageSize, offset);
    }

    @Override
    public List<D4Account> d4Accounts(List<Long> userIds) {
        return userIds.isEmpty() ? List.of() : mapper.d4Accounts(userIds);
    }

    @Override
    public List<TreasuryLedgerBillView> userLedgerRows(Long userId, int limit) {
        return mapper.userLedgerRows(userId, limit);
    }

    @Override
    public List<LedgerBalance> settledBalancesBefore(Long userId, java.time.LocalDateTime before) {
        return mapper.settledBalancesBefore(userId, before);
    }

    @Override
    public Optional<BigDecimal> currentUserBalance(Long userId, String asset) {
        return Optional.ofNullable(mapper.currentUserBalance(userId, trim(asset))).map(this::nz);
    }

    @Override
    public Optional<BigDecimal> actualUserBalance(Long userId, String asset) {
        return Optional.ofNullable(mapper.actualUserBalance(userId, trim(asset))).map(this::nz);
    }

    @Override
    public boolean userExists(Long userId) {
        return userId != null && userId > 0 && mapper.countActiveUser(userId) > 0;
    }

    @Override
    @Transactional
    public void lockOperationMutex(String lockKey) {
        String normalized = requiredUpperOrOriginal(lockKey, "TREASURY_MUTEX_KEY_REQUIRED", true);
        if (normalized.length() > 64) {
            throw new IllegalArgumentException("TREASURY_MUTEX_KEY_INVALID");
        }
        mapper.ensureLedgerMutex(normalized);
        if (!normalized.equals(mapper.lockLedgerMutex(normalized))) {
            throw new IllegalStateException("TREASURY_MUTEX_UNAVAILABLE");
        }
    }

    @Override
    @Transactional
    public void postLedgerEntry(String bizNo, Long userId, String bizType, String asset, String direction,
                                BigDecimal amount, String status, String remark) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("D4_LEDGER_USER_REQUIRED");
        }
        String normalizedBizNo = requiredUpperOrOriginal(bizNo, "D4_LEDGER_BIZ_NO_REQUIRED", false);
        String normalizedBizType = requiredUpperOrOriginal(bizType, "D4_LEDGER_BIZ_TYPE_REQUIRED", true);
        String normalizedAsset = requiredUpperOrOriginal(asset, "D4_LEDGER_ASSET_REQUIRED", true);
        String normalizedDirection = requiredUpperOrOriginal(direction, "D4_LEDGER_DIRECTION_REQUIRED", true);
        String normalizedStatus = requiredUpperOrOriginal(status, "D4_LEDGER_STATUS_REQUIRED", true);
        if (!java.util.Set.of("USDT", "UVT").contains(normalizedAsset)) {
            throw new IllegalArgumentException("D4_LEDGER_ASSET_INVALID");
        }
        if (!java.util.Set.of("IN", "OUT").contains(normalizedDirection)) {
            throw new IllegalArgumentException("D4_LEDGER_DIRECTION_INVALID");
        }
        if (!java.util.Set.of("PENDING", "SUCCESS", "POSTED", "COMPLETED", "CONFIRMED",
                "FAILED", "REJECTED", "CANCELLED").contains(normalizedStatus)) {
            throw new IllegalArgumentException("D4_LEDGER_STATUS_INVALID");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("D4_LEDGER_AMOUNT_MUST_BE_POSITIVE");
        }
        requireLedgerPrecision(amount, normalizedAsset, normalizedBizType);
        Long safeUserId = userId;
        BigDecimal safeAmount = amount.abs();
        String uniqueKey = "D4_BIZ_" + UUID.nameUUIDFromBytes(
                (normalizedBizNo + "|" + normalizedAsset + "|" + normalizedDirection)
                        .getBytes(StandardCharsets.UTF_8));
        mapper.ensureLedgerMutex(uniqueKey);
        if (!uniqueKey.equals(mapper.lockLedgerMutex(uniqueKey))) {
            throw new IllegalStateException("D4_LEDGER_IDEMPOTENCY_MUTEX_UNAVAILABLE");
        }
        String lockKey = "D4_LEDGER_" + safeUserId + "_" + normalizedAsset;
        mapper.ensureLedgerMutex(lockKey);
        if (!lockKey.equals(mapper.lockLedgerMutex(lockKey))) {
            throw new IllegalStateException("D4_LEDGER_MUTEX_UNAVAILABLE");
        }
        WalletLedgerEntity existing = mapper.findLedgerEntry(
                normalizedBizNo, normalizedAsset, normalizedDirection);
        if (existing != null) {
            assertSameLedgerFingerprint(
                    existing, safeUserId, normalizedBizType, safeAmount, normalizedStatus, trim(remark));
            return;
        }
        boolean commissionAccrual = "TEAM_COMMISSION".equals(normalizedBizType) && "PENDING".equals(normalizedStatus);
        boolean registrationHold = "REGISTRATION_GIFT_HOLD".equals(normalizedBizType) && "PENDING".equals(normalizedStatus);
        boolean directWalletAlreadyPosted = "TEAM_COMMISSION".equals(normalizedBizType)
                && normalizedBizNo.startsWith("DR-") && "SUCCESS".equals(normalizedStatus);
        BigDecimal current = (commissionAccrual || registrationHold || directWalletAlreadyPosted ? actualUserBalance(safeUserId, normalizedAsset)
                : currentUserBalance(safeUserId, normalizedAsset)).orElse(BigDecimal.ZERO);
        BigDecimal balanceAfter = commissionAccrual || registrationHold || directWalletAlreadyPosted ? current : "OUT".equals(normalizedDirection)
                ? current.subtract(safeAmount)
                : current.add(safeAmount);
        if (balanceAfter.signum() < 0) {
            throw new IllegalStateException("D4_LEDGER_INSUFFICIENT_BALANCE");
        }
        insertImmutableLedgerEntry(
                normalizedBizNo,
                safeUserId,
                normalizedBizType,
                normalizedAsset,
                normalizedDirection,
                safeAmount,
                balanceAfter,
                normalizedStatus,
                trim(remark));
    }

    /**
     * F1-BE-18: the caller already credited the real wallet in this transaction (for example
     * EarningsReleaseService.creditReward), so lock that wallet and post its actual post-credit
     * balance without adding the amount a second time.
     */
    @Override
    @Transactional
    public void postLedgerEntryWithActualBalance(String bizNo, Long userId, String bizType, String asset,
                                                 String direction, BigDecimal amount, String status, String remark) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("D4_LEDGER_USER_REQUIRED");
        }
        String normalizedAsset = asset == null ? "" : asset.trim().toUpperCase(Locale.ROOT);
        if (!java.util.Set.of("USDT", "UVT").contains(normalizedAsset)) {
            throw new IllegalArgumentException("D4_LEDGER_ASSET_INVALID");
        }
        BigDecimal actual = mapper.lockCommissionWallet(userId, normalizedAsset);
        if (actual == null) {
            throw new IllegalStateException("D4_LEDGER_WALLET_UNAVAILABLE");
        }
        postLedgerEntryWithBalanceAfter(bizNo, userId, bizType, asset, direction, amount, actual, status, remark);
    }

    /**
     * F1 已用券扣回:余额后使用调用方在同一事务内锁定并扣减后的真实钱包余额,允许为负数。
     * 幂等互斥与既有指纹校验保持一致,不做余额推算。
     */
    @Override
    @Transactional
    public void postLedgerEntryWithBalanceAfter(String bizNo, Long userId, String bizType, String asset, String direction,
                                                BigDecimal amount, BigDecimal balanceAfter, String status, String remark) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("D4_LEDGER_USER_REQUIRED");
        }
        if (balanceAfter == null) {
            throw new IllegalArgumentException("D4_LEDGER_BALANCE_AFTER_REQUIRED");
        }
        String normalizedBizNo = requiredUpperOrOriginal(bizNo, "D4_LEDGER_BIZ_NO_REQUIRED", false);
        String normalizedBizType = requiredUpperOrOriginal(bizType, "D4_LEDGER_BIZ_TYPE_REQUIRED", true);
        String normalizedAsset = requiredUpperOrOriginal(asset, "D4_LEDGER_ASSET_REQUIRED", true);
        String normalizedDirection = requiredUpperOrOriginal(direction, "D4_LEDGER_DIRECTION_REQUIRED", true);
        String normalizedStatus = requiredUpperOrOriginal(status, "D4_LEDGER_STATUS_REQUIRED", true);
        if (!java.util.Set.of("USDT", "UVT").contains(normalizedAsset)) {
            throw new IllegalArgumentException("D4_LEDGER_ASSET_INVALID");
        }
        if (!java.util.Set.of("IN", "OUT").contains(normalizedDirection)) {
            throw new IllegalArgumentException("D4_LEDGER_DIRECTION_INVALID");
        }
        if (!java.util.Set.of("PENDING", "SUCCESS", "POSTED", "COMPLETED", "CONFIRMED",
                "FAILED", "REJECTED", "CANCELLED").contains(normalizedStatus)) {
            throw new IllegalArgumentException("D4_LEDGER_STATUS_INVALID");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("D4_LEDGER_AMOUNT_MUST_BE_POSITIVE");
        }
        requireLedgerPrecision(amount, normalizedAsset, normalizedBizType);
        String uniqueKey = "D4_BIZ_" + UUID.nameUUIDFromBytes(
                (normalizedBizNo + "|" + normalizedAsset + "|" + normalizedDirection)
                        .getBytes(StandardCharsets.UTF_8));
        mapper.ensureLedgerMutex(uniqueKey);
        if (!uniqueKey.equals(mapper.lockLedgerMutex(uniqueKey))) {
            throw new IllegalStateException("D4_LEDGER_IDEMPOTENCY_MUTEX_UNAVAILABLE");
        }
        String lockKey = "D4_LEDGER_" + userId + "_" + normalizedAsset;
        mapper.ensureLedgerMutex(lockKey);
        if (!lockKey.equals(mapper.lockLedgerMutex(lockKey))) {
            throw new IllegalStateException("D4_LEDGER_MUTEX_UNAVAILABLE");
        }
        insertImmutableLedgerEntry(
                normalizedBizNo,
                userId,
                normalizedBizType,
                normalizedAsset,
                normalizedDirection,
                amount.abs(),
                balanceAfter,
                normalizedStatus,
                trim(remark));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void releaseCommissionFunds(Long eventId) {
        postCommissionFunds(eventId, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean reverseCommissionFunds(Long eventId) {
        return postCommissionFunds(eventId, true);
    }

    private boolean postCommissionFunds(Long eventId, boolean reverse) {
        if (eventId == null || eventId <= 0) {
            throw new IllegalArgumentException("COMMISSION_EVENT_ID_REQUIRED");
        }
        TreasuryLedgerMapper.CommissionFundsRow event = mapper.lockCommissionFundsEvent(eventId);
        if (event == null || event.userId() == null || event.userId() <= 0
                || event.asset() == null || !java.util.Set.of("USDT", "UVT").contains(event.asset())
                || event.amount() == null || event.amount().signum() <= 0) {
            throw new IllegalStateException("COMMISSION_FUNDS_EVENT_INVALID");
        }
        if (event.status() == null || !(reverse ? java.util.Set.of("REVERSED", "REJECTED", "ROLLBACK")
                : java.util.Set.of("UNLOCKED", "AVAILABLE")).contains(event.status())) {
            throw new IllegalStateException("COMMISSION_FUNDS_STATE_CONFLICT");
        }
        String releaseNo = "F5-COMMISSION-" + eventId + "-RELEASE";
        String releaseRemark = "Commission wallet release | eventId=" + eventId;
        WalletLedgerEntity release = mapper.findLedgerEntry(releaseNo, event.asset(), "IN");
        if (release != null) {
            assertSameLedgerFingerprint(release, event.userId(), "TEAM_COMMISSION",
                    event.amount(), "SUCCESS", releaseRemark);
            if (!reverse) return true;
        } else if (reverse) {
            // Cooling/frozen accrual was never spendable, so cancellation cannot debit the wallet.
            mapper.closeCommissionAccrual(eventId, event.userId(), event.asset());
            return false;
        }
        String bizNo = reverse ? "F5-COMMISSION-" + eventId + "-REVERSE" : releaseNo;
        String direction = reverse ? "OUT" : "IN";
        String remark = reverse ? "Commission wallet reversal | eventId=" + eventId : releaseRemark;
        WalletLedgerEntity existing = mapper.findLedgerEntry(bizNo, event.asset(), direction);
        if (existing != null) {
            assertSameLedgerFingerprint(existing, event.userId(), "TEAM_COMMISSION",
                    event.amount(), "SUCCESS", remark);
            return true;
        }
        BigDecimal before = mapper.lockCommissionWallet(event.userId(), event.asset());
        if (before == null) throw new IllegalStateException("COMMISSION_WALLET_UNAVAILABLE");
        BigDecimal amount = event.amount();
        if (reverse && "REVERSED".equals(event.status()) && "USDT".equals(event.asset())
                && before.compareTo(amount) < 0 && mapper.markSalaryRecoveryPending(eventId) == 1) {
            amount = before.max(BigDecimal.ZERO);
            if (amount.signum() == 0) {
                mapper.closeCommissionAccrual(eventId, event.userId(), event.asset());
                return false;
            }
        }
        BigDecimal delta = reverse ? amount.negate() : amount;
        BigDecimal after = before.add(delta);
        // A USDT commission release is a credit and may only partially repay a
        // negative wallet balance. Debits and UVT keep the non-negative guard.
        if (after.signum() < 0 && (reverse || !"USDT".equals(event.asset())))
            throw new IllegalStateException("COMMISSION_WALLET_INSUFFICIENT_BALANCE");
        var fundBefore=commissionCapture.begin(event.userId(),eventId,reverse?"REVERSE":"RELEASE");
        if (mapper.adjustCommissionWallet(event.userId(), event.asset(), delta) != 1) {
            throw new IllegalStateException("COMMISSION_WALLET_WRITE_CONFLICT");
        }
        insertImmutableLedgerEntry(bizNo, event.userId(), "TEAM_COMMISSION", event.asset(), direction,
                amount, after, "SUCCESS", remark);
        mapper.closeCommissionAccrual(eventId, event.userId(), event.asset());
        commissionCapture.recorded(fundBefore);
        return true;
    }

    private void insertImmutableLedgerEntry(
            String bizNo,
            Long userId,
            String bizType,
            String asset,
            String direction,
            BigDecimal amount,
            BigDecimal balanceAfter,
            String status,
            String remark) {
        WalletLedgerEntity existing = mapper.findLedgerEntry(bizNo, asset, direction);
        if (existing != null) {
            assertSameLedgerFingerprint(existing, userId, bizType, amount, status, remark);
            return;
        }
        int inserted;
        try {
            inserted = mapper.insertLedgerEntry(
                    bizNo, userId, bizType, asset, direction, amount, balanceAfter, status, remark);
        } catch (DuplicateKeyException duplicate) {
            existing = mapper.findLedgerEntry(bizNo, asset, direction);
            assertSameLedgerFingerprint(existing, userId, bizType, amount, status, remark);
            return;
        }
        if (inserted == 1) {
            outboxService.publish("WALLET_LEDGER", bizNo, "wallet.ledger_posted", Map.of(
                    "bizNo", bizNo,
                    "userId", userId,
                    "bizType", bizType,
                    "asset", asset,
                    "direction", direction,
                    "amount", amount,
                    "balanceAfter", balanceAfter,
                    "status", status));
            return;
        }
        existing = mapper.findLedgerEntry(bizNo, asset, direction);
        assertSameLedgerFingerprint(existing, userId, bizType, amount, status, remark);
    }

    private void assertSameLedgerFingerprint(
            WalletLedgerEntity existing,
            Long userId,
            String bizType,
            BigDecimal amount,
            String status,
            String remark) {
        if (existing == null
                || !java.util.Objects.equals(existing.getUserId(), userId)
                || !sameDecimal(existing.getAmount(), amount)
                || !java.util.Objects.equals(upper(existing.getBizType(), ""), upper(bizType, ""))
                || !java.util.Objects.equals(upper(existing.getStatus(), ""), upper(status, ""))
                || !java.util.Objects.equals(trim(existing.getRemark()), trim(remark))) {
            throw new IllegalStateException("D4_LEDGER_IDEMPOTENCY_CONFLICT");
        }
    }

    private boolean sameDecimal(BigDecimal left, BigDecimal right) {
        return left != null && right != null && left.compareTo(right) == 0;
    }

    private String requiredUpperOrOriginal(String value, String error, boolean uppercase) {
        String normalized = trim(value);
        if (normalized == null || normalized.isBlank()) {
            throw new IllegalArgumentException(error);
        }
        return uppercase ? normalized.toUpperCase(Locale.ROOT) : normalized;
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String trim(String value) {
        return value == null ? null : value.trim();
    }

    private String upper(String value, String fallback) {
        String trimmed = trim(value);
        return trimmed == null || trimmed.isBlank()
                ? fallback
                : trimmed.toUpperCase(Locale.ROOT);
    }

    private String safeBiz(String value) {
        String normalized = trim(value);
        return normalized == null ? "UNKNOWN" : normalized.replaceAll("[^A-Za-z0-9_.-]", "-");
    }

    private String withdrawalReviewRefundKey(String prefix, String value) {
        String candidate = prefix + value;
        // App refund history uses a full SHA-256 hex digest when the original key exceeds the ledger column.
        return candidate.length() <= 96 ? candidate : compactKey(prefix, value, prefix.length() + 64);
    }

    private String compactKey(String prefix, String value, int maxLength) {
        String candidate = prefix + value;
        if (candidate.length() <= maxLength) {
            return candidate;
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return prefix + java.util.HexFormat.of().formatHex(digest).substring(0, maxLength - prefix.length());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", ex);
        }
    }
}
