package ffdd.opsconsole.overview.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.overview.mapper.BusinessSummaryMapper;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
@Slf4j
public class BusinessSummaryRollupService {
    static final String REPORT_ROLLUP_PREFIX = "B36_B262_B265_B345_V2:";
    private final BusinessSummaryMapper mapper;
    private final Clock clock;

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public void refresh() {
        var state=mapper.lockState();
        LocalDateTime asOf=LocalDateTime.ofInstant(clock.instant(),BusinessCalendar.STORAGE_ZONE).truncatedTo(ChronoUnit.MICROS);
        String signature=REPORT_ROLLUP_PREFIX+BusinessCalendar.legacy().versions();
        boolean rebuild=state.asOf()==null || !signature.equals(state.calendarSignature());
        var dates=new TreeSet<>(mapper.dirtyDates(rebuild?null:state.asOf().minusSeconds(1),asOf));
        LocalDate today=BusinessCalendar.legacy().dateAtStorage(asOf);
        dates.add(today);
        if(rebuild && state.statisticsStart()!=null) {
            // Remove old calendar buckets as well as rebuilding the currently mapped source dates.
            for(LocalDate date=state.statisticsStart();!date.isAfter(today);date=date.plusDays(1))
                dates.add(date);
        }
        // A plain SELECT shares dirtyDates' snapshot without INSERT...SELECT's source next-key locks.
        var selectedDates=List.copyOf(dates);
        var rows=mapper.readDates(selectedDates,asOf);
        mapper.deleteDates(selectedDates);
        // MySQL's prepared statement has a parameter limit. Keep large history writes in the same transaction.
        for (int firstRow=0;firstRow<rows.size();firstRow+=5000) {
            mapper.insertDates(rows.subList(firstRow,Math.min(firstRow+5000,rows.size())));
        }
        LocalDate first=dates.first();
        LocalDate start=state.statisticsStart()==null || first.isBefore(state.statisticsStart())?first:state.statisticsStart();
        if (rebuild) log.info("B262 purchase evidence gaps by order type and business month: {}",mapper.purchaseEvidenceGaps());
        mapper.publishReportSnapshot(asOf,start);
        mapper.saveState(start,asOf,signature);
    }
}
