package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper;
import ffdd.opsconsole.content.mapper.SupportBindingSourceMapper;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MultiValueMap;

@ApplicationService
@RequiredArgsConstructor
public class SupportBindingSourceService {
    private static final List<String> SOURCES = List.of("ADVISOR_CODE", "INHERITED", "ASSIGNED", "MIGRATED");
    private final SupportOwnershipService ownership;
    private final SupportAnalyticsMapper analytics;
    private final SupportBindingSourceMapper bindings;
    private final SupportPerformanceCache performance;
    private final Clock clock;

    private record Access(ReadScope scope, List<SupportAnalyticsMapper.PermissionStamp> grants, List<Long> groups) {}

    private Access authorize(ReadMode mode, Long groupId) {
        var scope = mode == null ? ownership.defaultQueryScope(groupId, null) : ownership.queryScope(mode, groupId, null);
        if (groupId != null && scope.mode() != ReadMode.MANAGED) throw invalid();
        return new Access(scope, grants(scope.actorId()), scope.mode() == ReadMode.MANAGED
                ? analytics.currentGrantedGroupIds(scope) : List.of());
    }

    private List<SupportAnalyticsMapper.PermissionStamp> grants(long actor) {
        var grants = analytics.currentReadGrants(actor).stream()
                .filter(g -> ("service_m1_read".equals(g.permissionCode()) || "service_m3_read".equals(g.permissionCode()))
                        && SupportOwnershipService.hasAuthority(g.permissionCode())).toList();
        if (grants.isEmpty()) throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
        return grants;
    }

    /** Intersect with the authorized base list in its existing transaction, before pagination. */
    public Set<Long> currentCustomerIds(ReadScope scope, String source) {
        if (source == null || !SOURCES.contains(source)) throw invalid();
        grants(scope.actorId());
        var ids = new HashSet<Long>();
        for (var row : bindings.current(scope)) {
            if (source.equals(bucket(row.source()))) ids.add(row.customerId());
        }
        return ids;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> read(MultiValueMap<String, String> parameters, boolean daily) {
        for (var entry : parameters.entrySet()) {
            if (!(Set.of("mode", "groupId", "expectedVersion").contains(entry.getKey())
                    || daily && Set.of("days", "expectedSourceVersion").contains(entry.getKey()))
                    || entry.getValue().size() != 1 || entry.getValue().get(0).isBlank()) throw invalid();
        }
        String group = parameters.getFirst("groupId");
        String window = parameters.getFirst("days");
        String expected = parameters.getFirst("expectedVersion");
        String expectedSource = parameters.getFirst("expectedSourceVersion");
        if (group != null && !group.matches("[1-9][0-9]{0,15}")
                || window != null && !Set.of("7", "30").contains(window)
                || expected != null && !expected.matches("sbs-v1:[0-9a-f]{64}")
                || expectedSource != null && !expectedSource.matches("[0-9a-f]{64}")) throw invalid();
        ReadMode mode;
        try {
            mode = parameters.containsKey("mode") ? ReadMode.valueOf(parameters.getFirst("mode")) : null;
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
        Long groupId = group == null ? null : Long.valueOf(group);
        var access = authorize(mode, groupId);
        var result = new LinkedHashMap<String, Object>();
        result.put("mode", access.scope().mode().name());
        if (group != null) result.put("groupId", group);
        String evidence;
        if (daily) {
            int days = window == null ? 7 : Integer.parseInt(window);
            var snapshot = performance.current().filter(s -> s.generation() == SupportPerformance.Generation.READY
                    && s.publishedAt() != null && s.booked() != null).orElse(null);
            if (snapshot == null || expectedSource != null && !expectedSource.equals(snapshot.sourceVersion())) {
                if (expected != null || expectedSource != null) throw changed();
                throw new BizException(503, "SUPPORT_BINDING_SOURCES_NOT_READY");
            }
            evidence = daily(result, access, snapshot, days);
        } else {
            var asOf = bindings.nowUtc().toInstant(ZoneOffset.UTC);
            var current = bindings.current(access.scope());
            var counts = emptyCounts();
            for (var row : current) counts.merge(bucket(row.source()), 1L, Long::sum);
            result.put("asOf", asOf.toString());
            result.put("boundTotal", current.size());
            result.put("sources", counts);
            evidence = "current|" + current;
        }
        if (!access.equals(authorize(mode, groupId))) throw changed();
        String version = "sbs-v1:" + SupportPerformance.digest(access + "|" + evidence);
        if (expected != null && !expected.equals(version)) throw changed();
        result.put("queryVersion", version);
        return result;
    }

    private String daily(Map<String, Object> result, Access access, SupportPerformance.Snapshot snapshot, int days) {
        var calendar = BusinessCalendar.legacy();
        var today = calendar.today(clock);
        var start = today.minusDays(days - 1L);
        var history = calendar.dateAt(snapshot.historyStart());
        if (start.isBefore(history)) start = history;
        var from = start.equals(history) ? snapshot.historyStart() : calendar.startOf(start);
        var tomorrow = calendar.startOf(today.plusDays(1));
        var to = snapshot.asOf().isBefore(tomorrow) ? snapshot.asOf() : tomorrow;
        if (!to.isAfter(calendar.startOf(today)) || !from.isBefore(to))
            throw new BizException(503, "SUPPORT_BINDING_SOURCES_NOT_READY");
        var byDay = new LinkedHashMap<LocalDate, Map<String, Long>>();
        for (var date = start; !date.isAfter(today); date = date.plusDays(1)) byDay.put(date, emptyCounts());

        var scope = access.scope();
        var byAgent = snapshot.bindings().stream()
                .filter(b -> b.attribution().agentId() != null
                        && b.attribution().state() != SupportPerformance.AttributionState.UNKNOWN)
                .filter(b -> scope.mode() != ReadMode.PERSONAL || scope.actorId().equals(b.attribution().agentId()))
                .collect(Collectors.groupingBy(b -> b.attribution().agentId()));
        for (var historyRows : byAgent.values()) {
            // The first qualifying binding can predate the window or belong to a different group.
            for (var binding : SupportPerformanceMetrics.firstBindings(historyRows, to)) {
                if (binding.from().isBefore(from)) continue;
                Long groupId = binding.attribution().groupId();
                if (scope.mode() == ReadMode.MANAGED && (groupId == null || !access.groups().contains(groupId))) continue;
                byDay.get(calendar.dateAt(binding.from())).merge(bucket(binding.source()), 1L, Long::sum);
            }
        }
        var series = new ArrayList<Map<String, Object>>();
        long total = 0;
        for (var entry : byDay.entrySet()) {
            long count = entry.getValue().values().stream().mapToLong(Long::longValue).sum();
            series.add(Map.of("date", entry.getKey().toString(), "newlyBound", count, "sources", entry.getValue()));
            total += count;
        }
        result.put("metricVersion", snapshot.definitionVersion());
        result.put("sourceVersion", snapshot.sourceVersion());
        result.put("from", start.toString());
        result.put("to", today.toString());
        result.put("effectiveFrom", from.toString());
        result.put("effectiveTo", to.toString());
        result.put("businessZone", calendar.zoneAt(from).getId());
        result.put("asOf", snapshot.asOf().toString());
        result.put("publishedAt", snapshot.publishedAt().toString());
        result.put("stale", performance.staleForLeaderboardOrExport(snapshot));
        result.put("refreshFailed", performance.refreshFailed());
        result.put("newlyBound", total);
        result.put("days", series);
        return "daily|" + days + "|" + snapshot.sourceVersion() + "|" + from + "|" + to + "|" + byDay;
    }

    private static Map<String, Long> emptyCounts() {
        var counts = new LinkedHashMap<String, Long>();
        for (String source : SOURCES) counts.put(source, 0L);
        return counts;
    }

    private static String bucket(String source) {
        if ("MANUAL".equals(source) || "RANDOM".equals(source)) return "ASSIGNED";
        if ("ADVISOR_CODE".equals(source) || "INHERITED".equals(source) || "MIGRATED".equals(source)) return source;
        // Old publications have no historical source. Never substitute the latest assignment.
        throw new BizException(503, "SUPPORT_BINDING_SOURCE_UNAVAILABLE");
    }

    private static BizException invalid() { return new BizException(422, "SUPPORT_BINDING_SOURCES_QUERY_INVALID"); }
    private static BizException changed() { return new BizException(409, "SUPPORT_BINDING_SOURCES_CHANGED"); }
}
