package ffdd.opsconsole.bi.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ffdd.opsconsole.bi.infrastructure.WebsiteDownloadClicks;
import ffdd.opsconsole.bi.mapper.ClientDownloadMapper;
import ffdd.opsconsole.bi.mapper.ClientDownloadMapper.DailyCount;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ClientDownloadsService {
    private static final Duration WEBSITE_MAX_DELAY = Duration.ofHours(1);
    private static final Set<String> GRANULARITIES = Set.of("day", "week", "month");

    private final ClientDownloadMapper mapper;
    private final WebsiteDownloadClicks website;
    private final Clock clock;

    public Query query(String granularity, String rawFrom, String rawTo) {
        if (granularity == null || !GRANULARITIES.contains(granularity)
                || rawFrom == null || !rawFrom.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                || rawTo == null || !rawTo.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new BizException(400, "L7_RANGE_INVALID");
        }
        LocalDate from;
        LocalDate to;
        try {
            from = LocalDate.parse(rawFrom);
            to = LocalDate.parse(rawTo);
        } catch (DateTimeParseException invalid) {
            throw new BizException(400, "L7_RANGE_INVALID");
        }
        if (from.isAfter(to) || from.getYear() == 0) throw new BizException(400, "L7_RANGE_INVALID");
        if (ChronoUnit.DAYS.between(from, to) >= 366) throw new BizException(400, "L7_RANGE_TOO_LONG");
        LocalDate today = BusinessCalendar.legacy().today(clock);
        if (from.isAfter(today)) throw new BizException(400, "L7_RANGE_INVALID");
        return new Query(granularity, from, to.isAfter(today) ? today : to);
    }

    @Transactional(readOnly = true)
    public Result read(Query query) {
        BusinessCalendar.Track calendar = BusinessCalendar.legacy();
        Instant from = calendar.startOf(query.from());
        Instant end = calendar.startOf(query.to().plusDays(1));
        var websiteSnapshot = website.read(from, end);
        Instant asOf = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant cutoff = earlier(end, asOf);

        Map<String, LocalDate> starts = new HashMap<>();
        for (var start : mapper.reportingStarts()) {
            starts.put(start.kind(), calendar.dateAt(start.startedAt().toInstant(ZoneOffset.UTC)));
        }
        var coverage = websiteSnapshot.coverage();
        var since = new Since(starts.get("H5_CLICK"), coverage == null ? null : calendar.dateAt(coverage.startedAt()),
                starts.get("FIRST_OPEN"));

        Map<LocalDate, Map<String, Long>> dailyRegistrations = dailyCounts(mapper.registrations(
                LocalDateTime.ofInstant(from, BusinessCalendar.STORAGE_ZONE),
                LocalDateTime.ofInstant(cutoff, BusinessCalendar.STORAGE_ZONE)));
        Map<LocalDate, Map<String, Long>> dailyFirstOpens = since.firstOpens() == null || query.to().isBefore(since.firstOpens())
                ? Map.of() : dailyCounts(mapper.firstOpens(
                        LocalDateTime.ofInstant(later(from, calendar.startOf(since.firstOpens())), ZoneOffset.UTC),
                        LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC)));
        Map<LocalDate, Map<String, Long>> dailyH5Clicks = since.h5Clicks() == null || query.to().isBefore(since.h5Clicks())
                ? Map.of() : dailyCounts(mapper.h5Clicks(
                        query.from().isBefore(since.h5Clicks()) ? since.h5Clicks() : query.from(), query.to()));

        Instant requiredCoverage = earlier(cutoff, clock.instant().minus(WEBSITE_MAX_DELAY));
        boolean websiteAvailable = websiteSnapshot.valid()
                && (!coverage.startedAt().isBefore(cutoff) || !coverage.coveredUntil().isBefore(requiredCoverage));
        Map<LocalDate, Map<String, Long>> dailyWebsite = new HashMap<>();
        if (websiteAvailable) {
            for (var bucket : websiteSnapshot.buckets().values()) {
                if (bucket.start().isBefore(from) || !bucket.start().isBefore(cutoff)) continue;
                var counts = dailyWebsite.computeIfAbsent(calendar.dateAt(bucket.start()), key -> new HashMap<>());
                counts.merge("ios", bucket.ios(), Long::sum);
                counts.merge("android", bucket.android(), Long::sum);
                counts.merge("webApp", bucket.webApp(), Long::sum);
            }
        }
        Instant websiteEnd = websiteAvailable ? earlier(coverage.coveredUntil(), cutoff) : null;
        List<Row> rows = new ArrayList<>();
        for (LocalDate day = query.from(); !day.isAfter(query.to()); ) {
            LocalDate last = switch (query.granularity()) {
                case "week" -> day.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
                case "month" -> day.with(TemporalAdjusters.lastDayOfMonth());
                default -> day;
            };
            if (last.isAfter(query.to())) last = query.to();
            rows.add(new Row(day, last, summarize(day, last, since, calendar, websiteEnd, coverage,
                    dailyH5Clicks, dailyWebsite, dailyFirstOpens, dailyRegistrations)));
            day = last.plusDays(1);
        }
        Bucket totals = summarize(query.from(), query.to(), since, calendar, websiteEnd, coverage,
                dailyH5Clicks, dailyWebsite, dailyFirstOpens, dailyRegistrations);
        var zone = calendar.zoneAt(asOf);
        var websiteStatus = new Website(websiteAvailable ? "OK" : "UNAVAILABLE", coverage == null ? null
                : coverage.coveredUntil().atZone(zone).toOffsetDateTime().toString());
        return new Result(query.granularity(), query.from(), query.to(), zone.getId(),
                asOf.atZone(zone).toOffsetDateTime().toString(), since, websiteStatus, totals, rows);
    }

    private static Bucket summarize(LocalDate from, LocalDate to, Since since, BusinessCalendar.Track calendar,
                                    Instant websiteEnd, WebsiteDownloadClicks.Coverage coverage,
                                    Map<LocalDate, Map<String, Long>> h5, Map<LocalDate, Map<String, Long>> web,
                                    Map<LocalDate, Map<String, Long>> firstOpen, Map<LocalDate, Map<String, Long>> registrations) {
        var h5Clicks = visible(since.h5Clicks(), to)
                ? new H5Clicks(sum(h5, from, to, "ios"), sum(h5, from, to, "android"), sum(h5, from, to, "official")) : null;
        var firstOpens = visible(since.firstOpens(), to)
                ? new FirstOpens(sum(firstOpen, from, to, "ios"), sum(firstOpen, from, to, "android")) : null;
        var websiteClicks = websiteEnd != null && later(calendar.startOf(from), coverage.startedAt())
                .isBefore(earlier(calendar.startOf(to.plusDays(1)), websiteEnd))
                ? new WebsiteClicks(sum(web, from, to, "ios"), sum(web, from, to, "android"), sum(web, from, to, "webApp"))
                : null;
        long ios = sum(registrations, from, to, "ios");
        long android = sum(registrations, from, to, "android");
        long h5Registered = sum(registrations, from, to, "h5");
        long appUnknown = sum(registrations, from, to, "appUnknown");
        long unknown = sum(registrations, from, to, "unknown");
        return new Bucket(h5Clicks, websiteClicks, firstOpens,
                new Registrations(ios, android, h5Registered, appUnknown, unknown, ios + android + h5Registered + appUnknown + unknown));
    }

    private static Map<LocalDate, Map<String, Long>> dailyCounts(List<DailyCount> rows) {
        Map<LocalDate, Map<String, Long>> counts = new HashMap<>();
        for (var row : rows) counts.computeIfAbsent(row.day(), key -> new HashMap<>()).put(row.category(), row.amount());
        return counts;
    }

    private static long sum(Map<LocalDate, Map<String, Long>> counts, LocalDate from, LocalDate to, String category) {
        return from.datesUntil(to.plusDays(1)).mapToLong(day ->
                counts.getOrDefault(day, Map.of()).getOrDefault(category, 0L)).sum();
    }

    private static boolean visible(LocalDate since, LocalDate to) {
        return since != null && !to.isBefore(since);
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static Instant later(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }

    public record Query(String granularity, LocalDate from, LocalDate to) {
        public String scope() {
            return "granularity=" + granularity + ";from=" + from + ";to=" + to;
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Since(LocalDate h5Clicks, LocalDate websiteClicks, LocalDate firstOpens) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Website(String status, String coveredUntil) {}
    public record H5Clicks(long ios, long android, long official) {}
    public record WebsiteClicks(long ios, long android, long webApp) {}
    public record FirstOpens(long ios, long android) {}
    public record Registrations(long ios, long android, long h5, long appUnknown, long unknown, long total) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Bucket(H5Clicks h5Clicks, WebsiteClicks websiteClicks, FirstOpens firstOpens, Registrations registrations) {}
    public record Row(LocalDate from, LocalDate to, @JsonUnwrapped Bucket bucket) {}
    public record Result(String granularity, LocalDate from, LocalDate to, String timezone, String asOf,
                         Since since, Website website, Bucket totals, List<Row> rows) {}
}
