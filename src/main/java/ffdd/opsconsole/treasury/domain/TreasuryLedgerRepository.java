package ffdd.opsconsole.treasury.domain;

import ffdd.opsconsole.shared.admin.AdminIdentities;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface TreasuryLedgerRepository extends TreasuryCoverageSource {
    long countDeposits(LocalDateTime since, String status);

    long countWithdrawals(LocalDateTime since, String status);

    long countExchanges(LocalDateTime since, String status);

    long countLedgers(LocalDateTime since, String direction);

    BigDecimal sumUsdtAvailable();

    BigDecimal sumPendingWithdraw();

    BigDecimal sumNexAvailable();

    default BigDecimal legacyLockOtherLiabilityUsd() {
        return BigDecimal.ZERO;
    }

    default BigDecimal pendingUnverifiedDepositUsdt() {
        return BigDecimal.ZERO;
    }

    default BigDecimal vietQrHeldReserveUsdt() {
        return BigDecimal.ZERO;
    }

    BigDecimal sumActiveStakingPrincipalUsdt();

    BigDecimal sumActiveStakingInterestUsdt();

    BigDecimal sumActiveNexLocked();

    BigDecimal sumActiveNexReward();

    BigDecimal sumActiveWithdrawalQueueUsdt();

    default BigDecimal sumWithdrawalRequested24hUsdt() {
        return sumActiveWithdrawalQueueUsdt();
    }

    long countActiveWithdrawalQueue();

    BigDecimal avgActiveWithdrawalQueueRiskScore();

    BigDecimal sumPendingCommissionUsdt();

    /** Available funds and pending commissions from the same committed view. */
    CommissionCoverageAmounts commissionCoverageAmounts();

    record CommissionCoverageAmounts(BigDecimal withdrawableUsdt, BigDecimal coolingUsdt) { }

    /** Implementations without a combined overview read keep the normal ledger lookups. */
    default TreasuryCoverageSource overviewCoverage(String redlineKey, String healthyKey) {
        return this;
    }

    BigDecimal sumNetUsdtFlowBetween(LocalDateTime startAt, LocalDateTime endAt);

    /** Each key is inclusive. The value covers that point up to the shared exclusive end. */
    default Map<LocalDateTime, BigDecimal> reserveFlowsSince(List<LocalDateTime> starts, LocalDateTime end) {
        var totals = new java.util.HashMap<LocalDateTime, BigDecimal>();
        for (LocalDateTime start : starts) {
            totals.put(start, sumNetUsdtFlowBetween(start, end));
        }
        return totals;
    }

    default List<Map<String, Object>> liquidityFlowWindows(LocalDateTime startAt, LocalDateTime endAt) {
        return List.of();
    }

    default List<Map<String, Object>> monthlyGrowthFlowWindows(LocalDateTime startAt, LocalDateTime endAt) {
        return List.of();
    }

    List<Map<String, Object>> maturityBuckets(LocalDateTime startAt, LocalDateTime endAt);

    default List<Map<String, Object>> maturityBuckets(
            LocalDateTime startAt, LocalDateTime endAt, int withdrawCooldownDays, String interestMode) {
        return maturityBuckets(startAt, endAt);
    }

    default List<Map<String, Object>> trialStressBuckets(LocalDateTime startAt, LocalDateTime endAt) {
        return List.of();
    }

    List<BigDecimal> riskPressureSeries(LocalDateTime since);

    List<Map<String, Object>> riskRuleBuckets(LocalDateTime since);

    List<Map<String, Object>> riskSeverityBuckets(LocalDateTime since);

    List<Map<String, Object>> riskVolumeBuckets(LocalDateTime since);

    /**
     * B5 read model sourced from K4's already-computed current effective scores.
     * Consumers must not recompute the score dimensions outside K4.
     */
    default Map<String, Object> currentK4RiskScoreSnapshot() {
        return Map.of();
    }

    BigDecimal currentReserveUsd();

    default BigDecimal injectedCumulativeUsd() {
        return BigDecimal.ZERO;
    }

    default BigDecimal genesisDailyLiabilityUsd() {
        return BigDecimal.ZERO;
    }

    default boolean reserveVoucherExists(String voucherNo) {
        return false;
    }

    default BigDecimal walletLedgerReconciliationGapUsdt() {
        return BigDecimal.ZERO;
    }

    Optional<BigDecimal> latestNexUsdtPrice();

    /** Acquires a transaction-scoped, database-backed mutex for a treasury command. */
    void lockOperationMutex(String lockKey);

    void recordReserveInjection(String voucherNo, BigDecimal amountUsd, String reason, String operator, String idempotencyKey);

    default void recordWithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, String reason, String operator, String idempotencyKey) {
        throw new UnsupportedOperationException("WITHDRAWAL_RESERVE_WRITER_NOT_IMPLEMENTED");
    }

    default void recordWithdrawalReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd,
                                         String reason, String operator, String idempotencyKey) {
        throw new UnsupportedOperationException("CREGIS_ROUND_RESERVE_NOT_IMPLEMENTED");
    }

    default void settleBankWithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, long providerId, LocalDateTime now) {
        throw new UnsupportedOperationException("BANK_RESERVE_SETTLEMENT_NOT_IMPLEMENTED");
    }

    default void reverseLegacyBankWithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, LocalDateTime now) {
        throw new UnsupportedOperationException("BANK_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    default void reverseBep20WithdrawalReserve(String withdrawalNo, BigDecimal amountUsd, LocalDateTime now) {
        throw new UnsupportedOperationException("BEP20_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    /** Proves the current Cregis round has an unreversed D3 OUT for the gross withdrawal amount. */
    default boolean hasActiveCregisPayoutReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd) {
        return false;
    }

    default boolean hasActiveCregisPayoutReserveForRead(String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd) {
        return false;
    }

    default void reverseBep20WithdrawalReserve(
            String withdrawalNo, int payoutAttemptNo, BigDecimal amountUsd, LocalDateTime now) {
        throw new UnsupportedOperationException("CREGIS_ROUND_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    default void releaseCommissionFunds(Long eventId) {
        throw new UnsupportedOperationException("COMMISSION_FUNDS_RELEASE_NOT_IMPLEMENTED");
    }

    default boolean reverseCommissionFunds(Long eventId) {
        throw new UnsupportedOperationException("COMMISSION_FUNDS_REVERSAL_NOT_IMPLEMENTED");
    }

    default void refundWithdrawal(String withdrawalNo, Long userId, BigDecimal amount, String asset, String reason) {
        throw new UnsupportedOperationException("WITHDRAWAL_REFUND_WRITER_NOT_IMPLEMENTED");
    }

    default void refundCregisWithdrawalRound(String withdrawalNo, int payoutAttemptNo, Long userId,
                                               BigDecimal amount, BigDecimal nexBurned, String reason) {
        throw new UnsupportedOperationException("CREGIS_ROUND_REFUND_NOT_IMPLEMENTED");
    }

    default Set<String> withdrawalRefundReserveProofs(Map<String, BigDecimal> withdrawalAmounts,
                                                       Set<String> originalRequired, Set<String> bankRejects) {
        return Set.of();
    }

    default void refundWithdrawal(
            String withdrawalNo,
            Long userId,
            BigDecimal amount,
            String asset,
            BigDecimal nexBurned,
            String reason) {
        refundWithdrawal(withdrawalNo, userId, amount, asset, reason);
    }

    /** Returns a verified, undispatched reservation after D2 transitions the locked order to REFUNDED. */
    default void refundFrozenWithdrawal(
            String withdrawalNo, Long userId, BigDecimal amount, String asset, BigDecimal nexBurned, String reason) {
        throw new UnsupportedOperationException("FROZEN_WITHDRAWAL_REFUND_WRITER_NOT_IMPLEMENTED");
    }

    /** Verifies any D3 entries for the frozen refund under the current command's locks. */
    default boolean frozenWithdrawalReserveProven(String withdrawalNo, BigDecimal amount) {
        return false;
    }

    default void recordTopupReserve(String paymentNo, BigDecimal amountUsd, String eventId) {
        throw new UnsupportedOperationException("TOPUP_RESERVE_WRITER_NOT_IMPLEMENTED");
    }

    default void recordManualTopupReserve(String paymentNo, BigDecimal amountUsd, String eventId, String operator) {
        throw new UnsupportedOperationException("MANUAL_TOPUP_RESERVE_WRITER_NOT_IMPLEMENTED");
    }

    default void recordPurchaseRefundReserve(String intentNo, BigDecimal amountUsd, String operator) {
        throw new UnsupportedOperationException("PURCHASE_REFUND_RESERVE_WRITER_NOT_IMPLEMENTED");
    }

    default void reverseTopupReserve(String paymentNo, BigDecimal amountUsd, String idempotencyKey) {
        throw new UnsupportedOperationException("TOPUP_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    long countLedgerBills(String type, Long userId, String keyword);

    default long countLedgerBills(String type, Long userId, String keyword, String bizNo) {
        return countLedgerBills(type, userId, bizNo == null ? keyword : bizNo);
    }

    default long countLedgerBills(String type, Long userId, String keyword, String bizNo,
                                  String status, LocalDateTime from, LocalDateTime to) {
        return countLedgerBills(type, userId, keyword, bizNo);
    }

    List<TreasuryLedgerBillView> pageLedgerBills(String type, Long userId, String keyword, int pageSize, int offset);

    default List<TreasuryLedgerBillView> pageLedgerBills(
            String type, Long userId, String keyword, String bizNo, int pageSize, int offset) {
        return pageLedgerBills(type, userId, bizNo == null ? keyword : bizNo, pageSize, offset);
    }

    default List<TreasuryLedgerBillView> pageLedgerBills(
            String type, Long userId, String keyword, String bizNo, String status,
            LocalDateTime from, LocalDateTime to, int pageSize, long offset) {
        return pageLedgerBills(type, userId, keyword, bizNo, pageSize, Math.toIntExact(offset));
    }

    List<TreasuryLedgerBillView> userLedgerRows(Long userId, int limit);

    record D4Account(Long userId, String nickname, String supportAdvisorName, String advisorAccount, String advisorAlias) {
        public AdminIdentities.Identity advisorIdentity() {
            return advisorAccount == null ? null : new AdminIdentities.Identity(advisorAccount, supportAdvisorName, advisorAlias);
        }
    }

    default List<D4Account> d4Accounts(List<Long> userIds) {
        return List.of();
    }

    record LedgerBalance(String asset, BigDecimal balanceAfter) { }

    default List<LedgerBalance> settledBalancesBefore(Long userId, LocalDateTime before) {
        throw new UnsupportedOperationException("SETTLED_OPENING_BALANCE_READER_NOT_IMPLEMENTED");
    }

    Optional<BigDecimal> currentUserBalance(Long userId, String asset);

    default Optional<BigDecimal> actualUserBalance(Long userId, String asset) {
        return currentUserBalance(userId, asset);
    }

    default boolean userExists(Long userId) {
        return true;
    }

    void postLedgerEntry(String bizNo, Long userId, String bizType, String asset, String direction,
                         BigDecimal amount, String status, String remark);

    /**
     * F1 已用券扣回等场景:余额后由调用方在同一事务内锁定真实钱包后计算,允许为负数。
     * 幂等与指纹校验同 postLedgerEntry,但不再用最后一条账单推算余额。
     */
    void postLedgerEntryWithBalanceAfter(String bizNo, Long userId, String bizType, String asset, String direction,
                                         BigDecimal amount, BigDecimal balanceAfter, String status, String remark);

    /**
     * F1-BE-18: the caller already credited the real wallet in this transaction; read that
     * locked post-credit balance and use it as balanceAfter without adding the amount again.
     */
    default void postLedgerEntryWithActualBalance(String bizNo, Long userId, String bizType, String asset,
                                                  String direction, BigDecimal amount, String status, String remark) {
        throw new UnsupportedOperationException("LEDGER_ACTUAL_BALANCE_NOT_IMPLEMENTED");
    }
}
