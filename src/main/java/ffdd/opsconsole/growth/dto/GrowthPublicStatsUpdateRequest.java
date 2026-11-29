package ffdd.opsconsole.growth.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.List;

/** Whole-set H9 update. The aggregate is deliberately not patchable field-by-field. */
public record GrowthPublicStatsUpdateRequest(
        Integer fleetDevices,
        BigDecimal onlineRatePct,
        Integer onlineJitter,
        Long registeredUsersBase,
        BigDecimal registeredUsersMonthlyGrowthPct,
        Long virtualUserCount,
        List<PercentileBand> hashratePercentileTable,
        Long expectedVersion,
        String reason,
        String operator,
        Long homeOnlineCurrent,
        Integer homeOnlineStepMin,
        Integer homeOnlineStepMax,
        BigDecimal homePaidCurrent,
        BigDecimal homePaidStepMin,
        BigDecimal homePaidStepMax,
        Boolean homeDisplayEnabled,
        Integer registeredUsersTickIntervalSec,
        Long registeredUsersTickStepMin,
        Long registeredUsersTickStepMax,
        GlobeDisplayConfig globeDisplay,
        JsonNode activeJobsBase,
        BigDecimal homeOnlineIntervalSec,
        BigDecimal homePaidIntervalSec) {

    public GrowthPublicStatsUpdateRequest(Integer fleetDevices, BigDecimal onlineRatePct, Integer onlineJitter,
            Long registeredUsersBase, BigDecimal registeredUsersMonthlyGrowthPct, Long virtualUserCount,
            List<PercentileBand> hashratePercentileTable, Long expectedVersion, String reason, String operator,
            Long homeOnlineCurrent, Integer homeOnlineStepMin, Integer homeOnlineStepMax,
            BigDecimal homePaidCurrent, BigDecimal homePaidStepMin, BigDecimal homePaidStepMax, Boolean homeDisplayEnabled,
            Integer registeredUsersTickIntervalSec, Long registeredUsersTickStepMin, Long registeredUsersTickStepMax,
            GlobeDisplayConfig globeDisplay, JsonNode activeJobsBase) {
        this(fleetDevices, onlineRatePct, onlineJitter, registeredUsersBase, registeredUsersMonthlyGrowthPct,
                virtualUserCount, hashratePercentileTable, expectedVersion, reason, operator, homeOnlineCurrent,
                homeOnlineStepMin, homeOnlineStepMax, homePaidCurrent, homePaidStepMin, homePaidStepMax,
                homeDisplayEnabled, registeredUsersTickIntervalSec, registeredUsersTickStepMin, registeredUsersTickStepMax,
                globeDisplay, activeJobsBase, null, null);
    }

    // Jackson gives an omitted JsonNode a Java null and an explicit JSON null a NullNode.
    public GrowthPublicStatsUpdateRequest(Integer fleetDevices, BigDecimal onlineRatePct, Integer onlineJitter,
            Long registeredUsersBase, BigDecimal registeredUsersMonthlyGrowthPct, Long virtualUserCount,
            List<PercentileBand> hashratePercentileTable, Long expectedVersion, String reason, String operator,
            Long homeOnlineCurrent, Integer homeOnlineStepMin, Integer homeOnlineStepMax,
            BigDecimal homePaidCurrent, BigDecimal homePaidStepMin, BigDecimal homePaidStepMax, Boolean homeDisplayEnabled,
            Integer registeredUsersTickIntervalSec, Long registeredUsersTickStepMin, Long registeredUsersTickStepMax,
            GlobeDisplayConfig globeDisplay) {
        this(fleetDevices, onlineRatePct, onlineJitter, registeredUsersBase, registeredUsersMonthlyGrowthPct,
                virtualUserCount, hashratePercentileTable, expectedVersion, reason, operator, homeOnlineCurrent,
                homeOnlineStepMin, homeOnlineStepMax, homePaidCurrent, homePaidStepMin, homePaidStepMax,
                homeDisplayEnabled, registeredUsersTickIntervalSec, registeredUsersTickStepMin, registeredUsersTickStepMax,
                globeDisplay, null);
    }

    public GrowthPublicStatsUpdateRequest(Integer fleetDevices, BigDecimal onlineRatePct, Integer onlineJitter,
            Long registeredUsersBase, BigDecimal registeredUsersMonthlyGrowthPct, Long virtualUserCount,
            List<PercentileBand> hashratePercentileTable, Long expectedVersion, String reason, String operator,
            Long homeOnlineCurrent, Integer homeOnlineStepMin, Integer homeOnlineStepMax,
            BigDecimal homePaidCurrent, BigDecimal homePaidStepMin, BigDecimal homePaidStepMax, Boolean homeDisplayEnabled,
            Integer registeredUsersTickIntervalSec, Long registeredUsersTickStepMin, Long registeredUsersTickStepMax) {
        this(fleetDevices, onlineRatePct, onlineJitter, registeredUsersBase, registeredUsersMonthlyGrowthPct,
                virtualUserCount, hashratePercentileTable, expectedVersion, reason, operator, homeOnlineCurrent,
                homeOnlineStepMin, homeOnlineStepMax, homePaidCurrent, homePaidStepMin, homePaidStepMax,
                homeDisplayEnabled, registeredUsersTickIntervalSec, registeredUsersTickStepMin, registeredUsersTickStepMax, null);
    }

    public GrowthPublicStatsUpdateRequest(Integer fleetDevices, BigDecimal onlineRatePct, Integer onlineJitter,
            Long registeredUsersBase, BigDecimal registeredUsersMonthlyGrowthPct, Long virtualUserCount,
            List<PercentileBand> hashratePercentileTable, Long expectedVersion, String reason, String operator) {
        this(fleetDevices, onlineRatePct, onlineJitter, registeredUsersBase, registeredUsersMonthlyGrowthPct,
                virtualUserCount, hashratePercentileTable, expectedVersion, reason, operator, null, null, null, null, null, null, null);
    }

    public GrowthPublicStatsUpdateRequest(Integer fleetDevices, BigDecimal onlineRatePct, Integer onlineJitter,
            Long registeredUsersBase, BigDecimal registeredUsersMonthlyGrowthPct, Long virtualUserCount,
            List<PercentileBand> hashratePercentileTable, Long expectedVersion, String reason, String operator,
            Long homeOnlineCurrent, Integer homeOnlineStepMin, Integer homeOnlineStepMax,
            BigDecimal homePaidCurrent, BigDecimal homePaidStepMin, BigDecimal homePaidStepMax, Boolean homeDisplayEnabled) {
        this(fleetDevices, onlineRatePct, onlineJitter, registeredUsersBase, registeredUsersMonthlyGrowthPct,
                virtualUserCount, hashratePercentileTable, expectedVersion, reason, operator, homeOnlineCurrent,
                homeOnlineStepMin, homeOnlineStepMax, homePaidCurrent, homePaidStepMin, homePaidStepMax,
                homeDisplayEnabled, null, null, null);
    }


    public record PercentileBand(BigDecimal tops, BigDecimal cumPct) {
    }
}
