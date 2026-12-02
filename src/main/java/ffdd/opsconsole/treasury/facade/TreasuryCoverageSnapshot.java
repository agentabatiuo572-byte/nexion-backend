package ffdd.opsconsole.treasury.facade;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigDecimal;
import java.math.RoundingMode;

public record TreasuryCoverageSnapshot(
        BigDecimal coverageRatio,
        BigDecimal redlinePct,
        boolean reliable,
        BigDecimal reserveUsd,
        BigDecimal liabilitiesUsd,
        BigDecimal nexUsdRate,
        BigDecimal ratioReserveUsd,
        BigDecimal ratioLiabilitiesUsd,
        BigDecimal healthyPct,
        @JsonIgnore boolean redlineBreached) {

    public TreasuryCoverageSnapshot(
            BigDecimal coverageRatio,
            BigDecimal redlinePct,
            boolean reliable,
            BigDecimal reserveUsd,
            BigDecimal liabilitiesUsd,
            BigDecimal nexUsdRate,
            BigDecimal ratioReserveUsd,
            BigDecimal ratioLiabilitiesUsd,
            BigDecimal healthyPct) {
        this(coverageRatio, redlinePct, reliable, reserveUsd, liabilitiesUsd, nexUsdRate,
                ratioReserveUsd, ratioLiabilitiesUsd, healthyPct,
                coverageRatio != null && redlinePct != null && coverageRatio.compareTo(redlinePct) < 0);
    }

    public TreasuryCoverageSnapshot(
            BigDecimal coverageRatio,
            BigDecimal redlinePct,
            boolean reliable,
            BigDecimal reserveUsd,
            BigDecimal liabilitiesUsd,
            BigDecimal nexUsdRate,
            BigDecimal ratioReserveUsd,
            BigDecimal ratioLiabilitiesUsd) {
        this(coverageRatio, redlinePct, reliable, reserveUsd, liabilitiesUsd, nexUsdRate,
                ratioReserveUsd, ratioLiabilitiesUsd, null);
    }

    public TreasuryCoverageSnapshot(
            BigDecimal coverageRatio,
            BigDecimal redlinePct,
            boolean reliable,
            BigDecimal reserveUsd,
            BigDecimal liabilitiesUsd,
            BigDecimal nexUsdRate) {
        this(coverageRatio, redlinePct, reliable, reserveUsd, liabilitiesUsd, nexUsdRate, reserveUsd, liabilitiesUsd);
    }

    public TreasuryCoverageSnapshot(BigDecimal coverageRatio, BigDecimal redlinePct) {
        this(coverageRatio, redlinePct, true, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    public TreasuryCoverageSnapshot(BigDecimal coverageRatio, BigDecimal redlinePct, boolean reliable) {
        this(coverageRatio, redlinePct, reliable, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    public static BigDecimal pct(BigDecimal numerator, BigDecimal denominator) {
        if (denominator == null || denominator.signum() == 0) {
            return numerator.signum() > 0 ? BigDecimal.valueOf(100) : BigDecimal.ZERO;
        }
        return numerator.multiply(BigDecimal.valueOf(100)).divide(denominator, 6, RoundingMode.HALF_UP);
    }

    public static BigDecimal pctScale(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    public record Projection(BigDecimal currentPct, BigDecimal reserveBeforeFloorUsd, BigDecimal liabilitiesUsd) {
        public static final Projection UNAVAILABLE = new Projection(null, null, null);

        public BigDecimal after(BigDecimal reserveDeltaUsd, BigDecimal liabilityDeltaUsd) {
            if (currentPct == null) return null;
            return pctScale(pct(reserveBeforeFloorUsd.add(reserveDeltaUsd).max(BigDecimal.ZERO),
                    liabilitiesUsd.add(liabilityDeltaUsd)));
        }
    }
}
