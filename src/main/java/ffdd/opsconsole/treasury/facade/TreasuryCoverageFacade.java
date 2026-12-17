package ffdd.opsconsole.treasury.facade;

import ffdd.opsconsole.common.boundary.DomainFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot.Projection;
import java.math.BigDecimal;

public interface TreasuryCoverageFacade extends DomainFacade {
    TreasuryCoverageSnapshot snapshot();

    /** Read-only admin overviews. Financial checks and writes keep their existing snapshot path. */
    default TreasuryCoverageSnapshot overviewSnapshot() {
        return snapshot();
    }

    default Projection projection() {
        return Projection.UNAVAILABLE;
    }

    /** Read committed coverage independently of a caller's pending financial writes. */
    default TreasuryCoverageSnapshot snapshotIsolated() {
        return snapshot();
    }

    default TreasuryCoverageSnapshot snapshotAtNexPrice(BigDecimal proposedPrice) {
        return new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);
    }
}
