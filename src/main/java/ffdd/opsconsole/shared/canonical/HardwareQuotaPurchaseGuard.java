package ffdd.opsconsole.shared.canonical;

import ffdd.opsconsole.shared.config.HardwareQuotaPeriod;
import ffdd.opsconsole.shared.canonical.mapper.HardwareQuotaPurchaseMapper;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Shared F4b admission checks for quotes and settlement. */
public final class HardwareQuotaPurchaseGuard {
    private HardwareQuotaPurchaseGuard() { }

    /** The caller holds its product lock and a READ_COMMITTED settlement transaction. */
    public static Reservation reserve(HardwareQuotaPurchaseMapper mapper, Long userId,
                                      String productNo, LocalDateTime occurredAtUtc) {
        var tiers = mapper.lockHardwarePurchaseTiers(productNo);
        validate(mapper, userId, tiers, HardwareQuotaPeriod.atUtc(occurredAtUtc), 1,
                mapper::lockHardwarePurchaseUsage);
        return new Reservation(List.copyOf(tiers), occurredAtUtc);
    }

    public static List<HardwareQuotaPurchaseMapper.Tier> holdForIntent(
            HardwareQuotaPurchaseMapper mapper, long userId, String intentNo,
            Map<String, Integer> quantities, LocalDateTime occurredAtUtc) {
        var tiers = mapper.findIntentPurchaseTierIds(List.copyOf(quantities.keySet())).stream()
                .map(mapper::lockIntentPurchaseTier).toList();
        var month = HardwareQuotaPeriod.atUtc(occurredAtUtc);
        for (var tier : tiers) {
            if (tier == null) throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
            Integer quantity = quantities.get(tier.productNo());
            if (quantity == null) throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
            validate(mapper, userId, List.of(tier), month, quantity, mapper::lockHardwarePurchaseUsage);
            if (mapper.recordIntentPurchaseHold(tier, userId, intentNo, quantity, occurredAtUtc) != 1) {
                throw new BizException(409, "ORDER_MONTHLY_QUOTA_CONFLICT");
            }
        }
        return tiers;
    }

    public static void check(HardwareQuotaPurchaseMapper mapper, Long userId, String productNo,
                             long quantity, LocalDateTime occurredAtUtc) {
        validate(mapper, userId, mapper.findHardwarePurchaseTiers(productNo),
                HardwareQuotaPeriod.atUtc(occurredAtUtc), quantity, mapper::findHardwarePurchaseUsage);
    }

    public static void checkRobot(HardwareQuotaPurchaseMapper mapper, String productNo, long quantity,
                                  LocalDateTime occurredAtUtc, HardwareQuotaPurchaseMapper.Facts facts, boolean lock) {
        validate(lock ? mapper.lockHardwarePurchaseTiers(productNo) : mapper.findHardwarePurchaseTiers(productNo),
                HardwareQuotaPeriod.atUtc(occurredAtUtc), quantity,
                lock ? mapper::lockHardwarePurchaseUsage : mapper::findHardwarePurchaseUsage, () -> facts);
    }

    private static void validate(HardwareQuotaPurchaseMapper mapper, Long userId,
                                 List<HardwareQuotaPurchaseMapper.Tier> tiers, HardwareQuotaPeriod month,
                                 long quantity, UsageReader readUsage) {
        validate(tiers, month, quantity, readUsage,
                () -> mapper.hardwarePurchaseFacts(userId, month.fromOrderStorage(), month.untilOrderStorage()));
    }

    private static void validate(List<HardwareQuotaPurchaseMapper.Tier> tiers, HardwareQuotaPeriod month,
                                 long quantity, UsageReader readUsage,
                                 java.util.function.Supplier<HardwareQuotaPurchaseMapper.Facts> readFacts) {
        if (tiers == null || quantity <= 0) throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
        boolean needsFacts = tiers.stream().anyMatch(tier -> tier != null
                && ((tier.directRefs() != null && tier.directRefs() > 0)
                || (tier.monthComputePoints() != null && tier.monthComputePoints().signum() > 0)));
        var facts = needsFacts ? readFacts.get() : null;
        if (needsFacts && facts == null) throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
        for (var tier : tiers) {
            if (tier == null || tier.id() == null || tier.monthlyQuota() == null || tier.monthlyQuota() < 0) {
                throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
            }
            if (!Integer.valueOf(1).equals(tier.status())) throw new BizException(409, "ORDER_MONTHLY_QUOTA_PAUSED");
            if (!requirementsMet(tier.directRefs(), tier.monthComputePoints(), tier.unlockMode(),
                    facts == null ? null : facts.activeDirect(), facts == null ? null : facts.monthlyComputePoints())) {
                throw new BizException(409, "ORDER_MONTHLY_QUOTA_REQUIREMENTS_NOT_MET");
            }
            var usage = readUsage.read(tier.id(), month.fromUtc(), month.untilUtc());
            if (usage == null || usage.stream().anyMatch(value -> value == null || value < 0)) {
                throw new BizException(503, "ORDER_MONTHLY_QUOTA_UNAVAILABLE");
            }
            if (usage.stream().mapToLong(Integer::longValue).sum() + quantity > tier.monthlyQuota()) {
                throw new BizException(409, "ORDER_MONTHLY_QUOTA_EXHAUSTED");
            }
        }
    }

    @FunctionalInterface
    private interface UsageReader {
        List<Integer> read(Long tierId, LocalDateTime from, LocalDateTime until);
    }

    public static void record(HardwareQuotaPurchaseMapper mapper, Reservation reservation,
                              Long userId, String orderNo) {
        for (var tier : reservation.tiers()) {
            if (mapper.recordHardwarePurchase(tier, userId, orderNo, reservation.occurredAtUtc()) != 1) {
                throw new BizException(409, "ORDER_MONTHLY_QUOTA_CONFLICT");
            }
        }
    }

    public static boolean requirementsMet(Integer requiredDirect, BigDecimal requiredVolume, String mode,
                                          Long currentDirect, BigDecimal currentVolume) {
        boolean directRequired = requiredDirect != null && requiredDirect > 0;
        boolean volumeRequired = requiredVolume != null && requiredVolume.signum() > 0;
        if (!directRequired && !volumeRequired) return true;
        boolean directMet = !directRequired || Math.max(0L, currentDirect == null ? 0L : currentDirect) >= requiredDirect;
        boolean volumeMet = !volumeRequired || (currentVolume == null ? BigDecimal.ZERO : currentVolume)
                .max(BigDecimal.ZERO).compareTo(requiredVolume) >= 0;
        return "EITHER".equalsIgnoreCase(mode)
                ? (directRequired && directMet) || (volumeRequired && volumeMet) : directMet && volumeMet;
    }

    public record Reservation(List<HardwareQuotaPurchaseMapper.Tier> tiers, LocalDateTime occurredAtUtc) { }
}
