package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.TeamStatistics.Snapshot;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/** One pinned publication for a complete C1 or support list request. */
public record TeamListing(Snapshot snapshot, String sort, String direction, String expected) {
    public static TeamListing open(TeamStatistics statistics, boolean authorized, String sort, String direction, String expected) {
        if (!authorized) return new TeamListing(null, "DEFAULT", "ASC", null);
        if (sort == null) sort = "DEFAULT";
        if (direction == null) direction = "ASC";
        if (!Set.of("DEFAULT", "TEAM_COUNT", "TEAM_PAID_COUNT", "TEAM_AMOUNT_USDT", "DIRECT_PAID_COUNT").contains(sort)
                || !Set.of("ASC", "DESC").contains(direction)) {
            throw new BizException(400, "TEAM_SORT_INVALID");
        }
        return new TeamListing(statistics.current(), sort, direction, expected);
    }

    public boolean available() {
        return snapshot != null && snapshot.available();
    }

    public void requireVersion(long page) {
        if (snapshot == null) return;
        if ((expected != null && !expected.equals(snapshot.version())) || (page > 1 && available() && expected == null)) {
            throw new BizException(409, "TEAM_STATISTICS_CHANGED");
        }
    }

    public Comparator<Long> order() {
        return available() && !"DEFAULT".equals(sort) ? comparator(snapshot, sort, direction, id -> true) : null;
    }

    public static Comparator<Long> comparator(Snapshot snapshot, String sort, String direction, LongPredicate readable) {
        Comparator<BigDecimal> numbers = "ASC".equals(direction) ? Comparator.naturalOrder() : Comparator.reverseOrder();
        return (a, b) -> {
            var left = metric(snapshot, a, sort, readable);
            var right = metric(snapshot, b, sort, readable);
            // Stable sort preserves the original order among hidden and unavailable values.
            if (left == null) return right == null ? 0 : 1;
            if (right == null) return -1;
            int different = numbers.compare(left, right);
            return different != 0 ? different : snapshot.identity(a).userNo().compareTo(snapshot.identity(b).userNo());
        };
    }

    private static BigDecimal metric(Snapshot snapshot, long id, String sort, LongPredicate readable) {
        if (!"TEAM_COUNT".equals(sort) && !readable.test(id)) return null;
        var stats = snapshot.user(id);
        return stats == null ? null : stats.metric(sort);
    }

    public void metadata(Map<String, Object> page) {
        if (snapshot == null) return;
        page.put("teamStatus", snapshot.status());
        page.put("teamVersion", snapshot.version());
        page.put("teamAsOf", snapshot.asOf());
        page.put("teamLastUpdateFailed", snapshot.lastUpdateFailed());
    }

    public Map<String, Object> fields(long id) {
        if (!available()) return Map.of();
        var row = new java.util.LinkedHashMap<String, Object>();
        project(row, id);
        return row;
    }

    public void project(Map<String, Object> row, long id) {
        if (!available()) return;
        var stats = snapshot.user(id);
        row.put("teamStatus", stats == null ? "PENDING" : stats.reason() == null ? "READY" : "UNAVAILABLE");
        row.put("teamStats", stats);
    }
}
