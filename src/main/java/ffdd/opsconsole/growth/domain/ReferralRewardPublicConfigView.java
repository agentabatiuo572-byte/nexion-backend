package ffdd.opsconsole.growth.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** App/H5 登录前可读的 H8 实际发放金额投影。 */
public record ReferralRewardPublicConfigView(
        boolean enabled,
        WelcomeGift welcomeGift,
        InviterReward inviterReward,
        int rhythmMonth,
        BigDecimal newcomerMultiplier,
        BigDecimal inviterMultiplier,
        Instant effectiveAt,
        List<String> sources,
        boolean autoSettle) {

    public ReferralRewardPublicConfigView(boolean enabled, WelcomeGift welcomeGift, InviterReward inviterReward,
            int rhythmMonth, BigDecimal newcomerMultiplier, BigDecimal inviterMultiplier, Instant effectiveAt,
            List<String> sources) {
        this(enabled, welcomeGift, inviterReward, rhythmMonth, newcomerMultiplier, inviterMultiplier, effectiveAt, sources, false);
    }

    public ReferralRewardPublicConfigView(
            WelcomeGift welcomeGift,
            InviterReward inviterReward,
            int rhythmMonth,
            BigDecimal newcomerMultiplier,
            BigDecimal inviterMultiplier,
            Instant effectiveAt,
            List<String> sources) {
        this(true, welcomeGift, inviterReward, rhythmMonth, newcomerMultiplier,
                inviterMultiplier, effectiveAt, sources, false);
    }

    public record WelcomeGift(
            String lockMode,
            BigDecimal usdtAmount,
            BigDecimal nexAmount,
            int delayHours,
            boolean freezeUntilFirstOrder) {
        public WelcomeGift(String lockMode, BigDecimal usdtAmount, BigDecimal nexAmount) {
            this(lockMode, usdtAmount, nexAmount, 0, true);
        }
    }

    public record InviterReward(BigDecimal nexAmount, int delayHours) {
        public InviterReward(BigDecimal nexAmount) {
            this(nexAmount, 0);
        }
    }
}
