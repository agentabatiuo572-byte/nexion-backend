package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.TeamStatistics.Period;
import ffdd.opsconsole.user.application.TeamStatistics.Snapshot;
import ffdd.opsconsole.user.application.TeamStatistics.UserStats;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/** One pinned publication for a complete C1 or support list request. */
public record TeamListing(Snapshot snapshot, String sort, String direction, String expected,
                          boolean includeTeamGrowth, String teamWindow, String opportunity) {
    private static final Set<String> RECENT = Set.of("RECENT_TEAM_COUNT", "RECENT_TEAM_PAID_COUNT", "RECENT_TEAM_AMOUNT_USDT");
    private static final Set<String> OPPORTUNITIES = Set.of("BEST_TEAM", "PAID_NO_INVITES", "TEAM_TO_CONVERT", "FASTEST_GROWTH");

    public static TeamListing open(TeamStatistics statistics, boolean authorized, String sort, String direction, String expected) {
        return open(statistics, authorized, sort, direction, expected, false, null, null);
    }

    public static TeamListing open(TeamStatistics statistics, boolean authorized, String sort, String direction,
                                   String expected, boolean includeTeamGrowth, String teamWindow, String opportunity) {
        if (sort == null) sort = "DEFAULT";
        boolean recent = RECENT.contains(sort);
        if (!authorized) {
            if (opportunity != null || recent || includeTeamGrowth || teamWindow != null)
                throw new BizException(403, "TEAM_READ_FORBIDDEN");
            return new TeamListing(null, "DEFAULT", "ASC", null, false, null, null);
        }
        if (opportunity != null && (!OPPORTUNITIES.contains(opportunity) || !"DEFAULT".equals(sort) || direction != null))
            throw new BizException(400, "TEAM_OPPORTUNITY_INVALID");
        if (direction == null) direction = "ASC";
        if ((!recent && !Set.of("DEFAULT", "TEAM_COUNT", "TEAM_PAID_COUNT", "TEAM_AMOUNT_USDT", "DIRECT_PAID_COUNT").contains(sort))
                || (recent ? !validWindow(teamWindow) : teamWindow != null)
                || !Set.of("ASC", "DESC").contains(direction)) {
            throw new BizException(400, "TEAM_SORT_INVALID");
        }
        var snapshot = statistics.current();
        if (opportunity != null && !snapshot.available()) throw new BizException(503, "TEAM_STATISTICS_UNAVAILABLE");
        return new TeamListing(snapshot, sort, direction, expected, includeTeamGrowth, teamWindow, opportunity);
    }

    static boolean validWindow(String window) {
        return "7d".equals(window) || "30d".equals(window);
    }

    public String versionSort() {
        if (opportunity != null) return opportunity;
        return teamWindow == null ? sort : sort + ":" + teamWindow;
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

    public boolean matches(long id) {
        if (opportunity == null) return true;
        var stats = snapshot.user(id);
        if (stats == null || stats.reason() != null) return false;
        var total = stats.total();
        return switch (opportunity) {
            case "BEST_TEAM" -> total.paidCount() != null && total.paidCount() > 0;
            case "PAID_NO_INVITES" -> "PAID".equals(stats.payment().status()) && Long.valueOf(0L).equals(stats.direct().count());
            case "TEAM_TO_CONVERT" -> total.count() != null && total.paidCount() != null && total.count() > total.paidCount();
            case "FASTEST_GROWTH" -> {
                var paid = snapshot.growth(id, "7d").total().paidCount().value();
                yield paid != null && paid > 0;
            }
            default -> throw new IllegalStateException(opportunity);
        };
    }

    /** Called on the complete set of eligible IDs, before paging. */
    public Comparator<Long> order() {
        if (opportunity == null) return order(id -> true);
        Comparator<Long> size = Comparator.comparingLong((Long id) -> snapshot.user(id).total().count()).reversed();
        Comparator<Long> order = switch (opportunity) {
            case "BEST_TEAM" -> Comparator.comparingLong((Long id) -> snapshot.user(id).total().paidCount())
                    .reversed().thenComparing(size);
            case "TEAM_TO_CONVERT" -> Comparator.comparingLong((Long id) -> {
                var total = snapshot.user(id).total();
                return total.count() - total.paidCount();
            }).reversed().thenComparing(size);
            case "PAID_NO_INVITES" -> Comparator.comparing(id -> snapshot.user(id).payment().firstPaidAt(),
                    Comparator.nullsLast(Comparator.reverseOrder()));
            case "FASTEST_GROWTH" -> Comparator.comparingLong((Long id) -> snapshot.growth(id, "7d").total().paidCount().value())
                    .reversed().thenComparing(id -> snapshot.growth(id, "7d").total().count().value(),
                            Comparator.nullsLast(Comparator.reverseOrder()));
            default -> throw new IllegalStateException(opportunity);
        };
        return order.thenComparing(id -> snapshot.identity(id).userNo());
    }

    Comparator<Long> order(LongPredicate readable) {
        return available() && !"DEFAULT".equals(sort) ? comparator(snapshot, sort, direction, teamWindow, readable) : null;
    }

    public static Comparator<Long> comparator(Snapshot snapshot, String sort, String direction, LongPredicate readable) {
        return comparator(snapshot, sort, direction, null, readable);
    }

    private static Comparator<Long> comparator(Snapshot snapshot, String sort, String direction, String window, LongPredicate readable) {
        Comparator<BigDecimal> numbers = "ASC".equals(direction) ? Comparator.naturalOrder() : Comparator.reverseOrder();
        return (a, b) -> {
            var left = metric(snapshot, a, sort, window, readable);
            var right = metric(snapshot, b, sort, window, readable);
            // Stable sort preserves the original order among hidden and unavailable values.
            if (left == null) return right == null ? 0 : 1;
            if (right == null) return -1;
            int different = numbers.compare(left, right);
            return different != 0 ? different : snapshot.identity(a).userNo().compareTo(snapshot.identity(b).userNo());
        };
    }

    private static BigDecimal metric(Snapshot snapshot, long id, String sort, String window, LongPredicate readable) {
        if (!"TEAM_COUNT".equals(sort) && !"RECENT_TEAM_COUNT".equals(sort) && !readable.test(id)) return null;
        if (window != null) {
            var growth = snapshot.growth(id, window);
            if (growth == null) return null;
            if ("RECENT_TEAM_AMOUNT_USDT".equals(sort)) return growth.total().amountUsdt().value();
            var number = "RECENT_TEAM_COUNT".equals(sort) ? growth.total().count() : growth.total().paidCount();
            return number.value() == null ? null : BigDecimal.valueOf(number.value());
        }
        var stats = snapshot.user(id);
        return stats == null ? null : stats.metric(sort);
    }

    public void metadata(Map<String, Object> page) {
        if (snapshot == null) return;
        page.put("teamStatus", snapshot.status());
        page.put("teamVersion", snapshot.version());
        page.put("teamAsOf", snapshot.asOf());
        page.put("teamLastUpdateFailed", snapshot.lastUpdateFailed());
        if (opportunity != null) page.put("opportunity", opportunity);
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
        row.put("teamStats", projection(id, true));
    }

    private record WithGrowth(@JsonUnwrapped UserStats stats, Map<String, Period> growth) {}

    Object projection(long id, boolean readable) {
        var stats = snapshot.user(id);
        if (stats == null) return null;
        var visible = readable ? stats : stats.countsOnly();
        if (!includeTeamGrowth || stats.reason() != null) return visible;
        var week = snapshot.growth(id, "7d");
        var month = snapshot.growth(id, "30d");
        return new WithGrowth(visible, Map.of("7d", readable ? week : week.countsOnly(),
                "30d", readable ? month : month.countsOnly()));
    }
}
