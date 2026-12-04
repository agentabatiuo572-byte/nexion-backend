package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WalletRow;
import ffdd.opsconsole.finance.mapper.CregisProviderAttemptMapper;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.ReturnedRetryOrder;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** D2 retry money checks and the atomic reservation of the next Cregis round. */
@Service
@RequiredArgsConstructor
public class WithdrawalRetryFundingService {
    private final AppWithdrawalMapper wallets;
    private final AppWithdrawalService app;
    private final EarningsReleaseService earnings;
    private final WithdrawalPayoutMapper payouts;
    private final CregisProviderAttemptMapper registry;
    private final SupportWithdrawalFundSourceService funds;
    private final TreasuryLedgerRepository treasury;

    public Long lockCustomer(Long userId) {
        return payouts.lockCashCustomer(userId);
    }

    public Integer currentAttemptNo(String withdrawalNo, boolean lock) {
        return payouts.currentAttemptNo(withdrawalNo, lock);
    }

    public Candidate candidate(String withdrawalNo, boolean lock) {
        var returned = payouts.returnedRetryOrder(withdrawalNo, lock);
        if (returned == null || returned.actualFee() == null || returned.netReceive() == null) return null;
        String nextRoundKey = SupportWithdrawalFundSourceService.roundKey(returned.withdrawalNo(), returned.payoutAttemptNo() + 1);
        if ((nextRoundKey + ":PAYOUT:USDT:REFUND").length() > 96) return null;
        String roundKey = SupportWithdrawalFundSourceService.roundKey(returned.withdrawalNo(), returned.payoutAttemptNo());
        var debits = lock ? payouts.fundReservationLedgers(roundKey) : payouts.readRoundReservationLedgers(roundKey);
        Map<String,Object> reservation = Map.of("withdrawalNo", roundKey, "userId", returned.userId(), "chain", returned.chain(),
                "amount", returned.amount(), "netReceive", returned.netReceive(), "actualFee", returned.actualFee(),
                "nexBurned", returned.nexBurned());
        if (!SupportWithdrawalFundSourceService.reservationLedgers(reservation, debits)) return null;

        BigDecimal networkFee = BigDecimal.ZERO;
        BigDecimal penaltyFee = BigDecimal.ZERO;
        for (var debit : debits) {
            if ((roundKey + ":USDT:NETWORK_FEE").equals(debit.get("bizNo"))) networkFee = (BigDecimal) debit.get("amount");
            if ((roundKey + ":USDT:PENALTY_FEE").equals(debit.get("bizNo"))) penaltyFee = (BigDecimal) debit.get("amount");
        }
        return new Candidate(returned, networkFee, penaltyFee);
    }

    public FundingCheck check(Candidate candidate, boolean lock) {
        var order = candidate.order();
        Long userId = order.userId();
        if (earnings.withdrawalClusterRestricted(userId, lock)) return blocked("WITHDRAWAL_CLUSTER_RESTRICTED");

        var wallet = lock ? wallets.lockWallet(userId) : wallets.walletForEligibility(userId);
        if (wallet == null || wallet.version() == null) return blocked("WITHDRAWAL_WALLET_UNAVAILABLE");

        BigDecimal ratio;
        try {
            ratio = app.validatedBalanceMaxRatio();
        } catch (BizException unavailable) {
            return blocked("D5_BALANCE_RATIO_INVALID");
        }
        if (order.amount().compareTo(app.maximumWithdrawable(userId, wallet.usdtAvailable(), ratio, lock)) > 0)
            return blocked("WITHDRAWAL_BALANCE_LIMIT_EXCEEDED");
        if (order.nexBurned().compareTo(wallet.nexAvailable() == null ? BigDecimal.ZERO : wallet.nexAvailable()) > 0)
            return blocked("UVT_BALANCE_INSUFFICIENT");

        // Both timestamps are stored to the second. A later application in the same second is ambiguous.
        if (order.failedAt() == null || wallets.newerWithdrawalAfterFailure(userId, order.id(), order.failedAt(), lock) != null)
            return blocked("NEWER_WITHDRAWAL_AFTER_FAILURE");
        return new FundingCheck(null, candidate, lock ? wallet : null);
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public int accept(FundingCheck check, String reason, String operator, String idempotencyKey,
                      String lifecycleOwner, LocalDateTime now) {
        if (check.blockedReason() != null || check.wallet() == null) throw new IllegalStateException("RETRY_FUNDING_NOT_LOCKED");
        var candidate = check.candidate();
        var order = candidate.order();
        String no = order.withdrawalNo();
        int round = order.payoutAttemptNo() + 1;
        String roundKey = SupportWithdrawalFundSourceService.roundKey(no, round);
        String providerKey = no + "-R" + round;

        var before = funds.begin(order.userId());
        if (wallets.reserveFunds(order.userId(), order.amount(), order.nexBurned(), check.wallet().version()) != 1)
            throw new BizException(409, "WITHDRAWAL_WALLET_CONFLICT");
        if (payouts.startRetryRound(order, providerKey, lifecycleOwner, now) != 1)
            throw new BizException(409, "WITHDRAWAL_STATE_CONFLICT");

        var next = payouts.lockPayout(no);
        registry.register(next);
        var registered = registry.lockByWithdrawalAttempt(no, round);
        if (registered == null || !registered.matches(next) || registered.providerCid() != null)
            throw new IllegalStateException("CREGIS_PAYOUT_ATTEMPT_IDENTITY_CONFLICT");

        app.postWithdrawalLedgers(roundKey, order.userId(), order.amount(), order.netReceive(), candidate.networkFee(),
                candidate.penaltyFee(), order.nexBurned(), check.wallet());
        treasury.recordWithdrawalReserve(no, round, order.amount(), reason, operator, idempotencyKey);
        funds.reserved(before, no, round);
        return round;
    }

    private static FundingCheck blocked(String reason) {
        return new FundingCheck(reason, null, null);
    }

    public record Candidate(ReturnedRetryOrder order, BigDecimal networkFee, BigDecimal penaltyFee) {
        public int payoutAttemptNo() { return order.payoutAttemptNo(); }
    }

    public record FundingCheck(String blockedReason, Candidate candidate, WalletRow wallet) { }
}
