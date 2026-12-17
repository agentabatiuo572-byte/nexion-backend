package ffdd.opsconsole.treasury.application;


import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot.Projection;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TreasuryCoverageFacadeAdapter implements TreasuryCoverageFacade {
    private final OpsTreasuryService treasuryService;

    @Override
    public TreasuryCoverageSnapshot snapshot() {
        return readSnapshot(treasuryService.dualLedgerCoverageSnapshot(null));
    }

    @Override
    public TreasuryCoverageSnapshot overviewSnapshot() {
        return readSnapshot(treasuryService.overviewCoverageSnapshot());
    }

    @Override
    public Projection projection() {
        return treasuryService.coverageProjection();
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public TreasuryCoverageSnapshot snapshotIsolated() {
        return snapshot();
    }

    @Override
    public TreasuryCoverageSnapshot snapshotAtNexPrice(BigDecimal proposedPrice) {
        return readSnapshot(treasuryService.dualLedgerCoverageSnapshot(proposedPrice));
    }

    private TreasuryCoverageSnapshot readSnapshot(Map<String, Object> dualLedger) {
        if (dualLedger == null) {
            return new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);
        }
        Object snapshot = dualLedger.get("snapshot");
        if (!(snapshot instanceof Map<?, ?> values)) {
            return new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);
        }
        BigDecimal coverageRatio = decimal(values.get("coverageRatio"));
        BigDecimal redlinePct = decimal(values.get("redlinePct"));
        BigDecimal healthyPct = decimal(values.get("healthyPct"));
        BigDecimal reserveUsd = decimal(values.get("reserveUsd"));
        BigDecimal liabilitiesUsd = decimal(values.get("liabilitiesUsd"));
        BigDecimal ratioReserveUsd = decimal(values.get("ratioReserveUsd"));
        BigDecimal ratioLiabilitiesUsd = decimal(values.get("ratioLiabilitiesUsd"));
        BigDecimal nexUsdRate = decimal(values.get("nexUsdRate"));
        boolean reliable = coverageRatio != null && redlinePct != null
                && Boolean.TRUE.equals(values.get("valuationReliable"));
        return new TreasuryCoverageSnapshot(
                coverageRatio == null ? BigDecimal.ZERO : coverageRatio,
                redlinePct == null ? BigDecimal.ZERO : redlinePct,
                reliable,
                reserveUsd == null ? BigDecimal.ZERO : reserveUsd,
                liabilitiesUsd == null ? BigDecimal.ZERO : liabilitiesUsd,
                nexUsdRate == null ? BigDecimal.ZERO : nexUsdRate,
                ratioReserveUsd == null ? (reserveUsd == null ? BigDecimal.ZERO : reserveUsd) : ratioReserveUsd,
                ratioLiabilitiesUsd == null ? (liabilitiesUsd == null ? BigDecimal.ZERO : liabilitiesUsd) : ratioLiabilitiesUsd,
                healthyPct,
                Boolean.TRUE.equals(values.get("redlineBreached")));
    }

    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
