package ffdd.opsconsole.treasury.domain;

import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository.CommissionCoverageAmounts;
import java.math.BigDecimal;
import java.util.Optional;

/** The B1 calculation accepts either the ledger or a single read-only overview row. */
public interface TreasuryCoverageSource {
    BigDecimal currentReserveUsd();
    BigDecimal vietQrHeldReserveUsdt();
    BigDecimal sumActiveStakingPrincipalUsdt();
    Optional<BigDecimal> latestNexUsdtPrice();
    BigDecimal sumActiveNexLocked();
    BigDecimal sumActiveNexReward();
    CommissionCoverageAmounts commissionCoverageAmounts();
    BigDecimal sumActiveStakingInterestUsdt();
    BigDecimal genesisDailyLiabilityUsd();
    BigDecimal sumActiveWithdrawalQueueUsdt();
    BigDecimal legacyLockOtherLiabilityUsd();
    BigDecimal pendingUnverifiedDepositUsdt();

    record Overview(
            BigDecimal currentReserveUsd,
            BigDecimal vietQrHeldReserveUsdt,
            BigDecimal sumActiveStakingPrincipalUsdt,
            BigDecimal nexUsdtPrice,
            BigDecimal sumActiveNexLocked,
            BigDecimal sumActiveNexReward,
            BigDecimal withdrawableUsdt,
            BigDecimal coolingUsdt,
            BigDecimal sumActiveStakingInterestUsdt,
            BigDecimal genesisDailyLiabilityUsd,
            BigDecimal sumActiveWithdrawalQueueUsdt,
            BigDecimal legacyLockOtherLiabilityUsd,
            BigDecimal pendingUnverifiedDepositUsdt,
            String redlinePct,
            String healthyPct) implements TreasuryCoverageSource {
        @Override
        public Optional<BigDecimal> latestNexUsdtPrice() {
            return Optional.ofNullable(nexUsdtPrice);
        }

        @Override
        public CommissionCoverageAmounts commissionCoverageAmounts() {
            return new CommissionCoverageAmounts(withdrawableUsdt, coolingUsdt);
        }
    }
}
