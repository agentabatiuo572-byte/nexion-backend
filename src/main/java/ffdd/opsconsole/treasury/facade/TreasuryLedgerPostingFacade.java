package ffdd.opsconsole.treasury.facade;

import ffdd.opsconsole.common.boundary.DomainFacade;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public interface TreasuryLedgerPostingFacade extends DomainFacade {
    void postLedgerEntry(String bizNo, Long userId, String bizType, String asset, String direction,
                         BigDecimal amount, String status, String remark);

    /**
     * 余额后由调用方在同一事务内锁定真实钱包后计算,允许为负数(F1 已用券扣回)。
     */
    default void postLedgerEntryWithBalanceAfter(String bizNo, Long userId, String bizType, String asset, String direction,
                                                 BigDecimal amount, BigDecimal balanceAfter, String status, String remark) {
        throw new UnsupportedOperationException("LEDGER_BALANCE_AFTER_NOT_IMPLEMENTED");
    }

    /** The caller already credited the wallet; post the locked actual balance without adding again. */
    default void postLedgerEntryWithActualBalance(String bizNo, Long userId, String bizType, String asset,
                                                  String direction, BigDecimal amount, String status, String remark) {
        throw new UnsupportedOperationException("LEDGER_ACTUAL_BALANCE_NOT_IMPLEMENTED");
    }

    default void releaseCommissionFunds(Long eventId) {
        throw new UnsupportedOperationException("COMMISSION_FUNDS_RELEASE_NOT_IMPLEMENTED");
    }

    default boolean reverseCommissionFunds(Long eventId) {
        throw new UnsupportedOperationException("COMMISSION_FUNDS_REVERSAL_NOT_IMPLEMENTED");
    }

    default void settleBankWithdrawalReserve(String withdrawalNo, BigDecimal amount, long providerId, LocalDateTime now) {
        throw new UnsupportedOperationException("BANK_RESERVE_SETTLEMENT_NOT_IMPLEMENTED");
    }

    default void reverseLegacyBankWithdrawalReserve(String withdrawalNo, BigDecimal amount, LocalDateTime now) {
        throw new UnsupportedOperationException("BANK_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    default void reverseBep20WithdrawalReserve(String withdrawalNo, BigDecimal amount, LocalDateTime now) {
        throw new UnsupportedOperationException("BEP20_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }

    default boolean hasActiveCregisPayoutReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amount) {
        return false;
    }

    default void reverseBep20WithdrawalReserve(String withdrawalNo, int payoutAttemptNo, BigDecimal amount,
                                               LocalDateTime now) {
        throw new UnsupportedOperationException("BEP20_RESERVE_REVERSAL_NOT_IMPLEMENTED");
    }
}
