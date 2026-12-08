package ffdd.opsconsole.user.application;

import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.team.application.BinarySettlementPolicyProvider;
import ffdd.opsconsole.team.application.LeadershipPoolConfigGuard;
import ffdd.opsconsole.team.application.UnilevelCommissionService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotTeamSettlementService {
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(6);
    private static final String BINARY_BRANCHES = """
            WITH RECURSIVE branches AS (
                SELECT id,f3_leg FROM nx_robot_account WHERE sponsor_id=? AND f3_leg IN ('A','B')
                UNION ALL
                SELECT r.id,b.f3_leg FROM nx_robot_account r JOIN branches b ON r.sponsor_id=b.id
            )
            """;
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final BinarySettlementPolicyProvider binaryPolicy;
    private final LeadershipPoolConfigGuard poolPolicy;
    private final UnilevelCommissionService commissions;
    private final PlatformConfigFacade config;

    @Scheduled(fixedDelayString = "${nexion.robot.settlement-poll-ms:60000}")
    @Transactional
    public void settleBinary() {
        accounts.lockTopology();
        releaseBinary();
        if (!config.activeValue("team.ui.F.binary.autoSettle").filter("on"::equalsIgnoreCase).isPresent()) return;
        LocalDate latest = VietnamBusinessPeriod.dateAt(clock.instant()).minusDays(1);
        LocalDate first = firstSale("BINARY");
        if (first == null || first.isAfter(latest)) return;
        BinarySettlementPolicyProvider.BinarySettlementPolicy policy;
        try {
            policy = binaryPolicy.lockRobotPolicy();
        } catch (BinarySettlementPolicyProvider.PolicyBlocked unavailable) {
            return;
        }
        if (policy.paused()) return;
        LocalDate last = lastPeriod("BINARY");
        LocalDate seed = last == null ? first : last.plusDays(1);
        LocalDate end = switch (policy.settlePeriod()) {
            case "每月" -> YearMonth.from(seed).atEndOfMonth();
            case "每周" -> seed.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
            default -> seed;
        };
        if (end.isAfter(latest)) return;
        LocalDate canonicalStart = switch (policy.settlePeriod()) {
            case "每月" -> end.withDayOfMonth(1);
            case "每周" -> end.minusDays(6);
            default -> end;
        };
        LocalDate start = last != null && !last.isBefore(canonicalStart) ? last.plusDays(1) : canonicalStart;
        var sales = sales("binary_day", start, end);
        var platformLimit = sales.multiply(binaryPolicy.platformCapPctForUpdate()).movePointLeft(2).setScale(6, RoundingMode.DOWN);
        var dailyLimit = policy.dailyCap().multiply(BigDecimal.valueOf(java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1));
        var candidates = db.query("""
                SELECT DISTINCT r.id FROM nx_robot_account r JOIN nx_robot_account child ON child.sponsor_id=r.id
                WHERE r.enabled=1 AND child.f3_leg IS NOT NULL ORDER BY r.id
                """, (rs, index) -> rs.getLong(1));
        var entries = new java.util.ArrayList<BinaryShare>();
        for (long id : candidates) {
            String residual = policy.residualPolicy();
            BinaryVolume volume = binaryVolume(id, end, residual);
            BigDecimal weaker = volume.grossA().min(volume.grossB());
            BigDecimal available = weaker.subtract(volume.consumed()).max(ZERO);
            BigDecimal thresholdVolume = "转结".equals(residual) ? available : weaker;
            if (thresholdVolume.compareTo(policy.threshold()) < 0) continue;
            BigDecimal matched = available.min(dailyLimit.divide(policy.matchRate(), 6, RoundingMode.DOWN));
            BigDecimal raw = matched.multiply(policy.matchRate()).setScale(6, RoundingMode.DOWN);
            if (raw.signum() > 0) entries.add(new BinaryShare(id, matched, raw));
        }
        BigDecimal rawTotal = entries.stream().map(BinaryShare::raw).reduce(ZERO, BigDecimal::add);
        BigDecimal budget = platformLimit.min(rawTotal);
        db.queryForObject("SELECT id FROM nx_robot_control WHERE id=3 FOR UPDATE", Long.class);
        insertPeriod("BINARY", start, end, sales, budget);
        BigDecimal cumulative = ZERO;
        BigDecimal used = ZERO;
        for (var entry : entries) {
            cumulative = cumulative.add(entry.raw());
            BigDecimal next = budget.multiply(cumulative).divide(rawTotal, 6, RoundingMode.DOWN);
            BigDecimal amount = next.subtract(used);
            BigDecimal matched = amount.divide(policy.matchRate(), 6, RoundingMode.DOWN).min(entry.matched());
            if (amount.signum() > 0) insertAward("BINARY", end, entry.userId(), matched, entry.raw(), amount,
                    LocalDateTime.now(clock).plusDays(commissions.robotCoolingDays()), false);
            used = next;
        }
        releaseBinary();
    }

    private BinaryVolume binaryVolume(long userId, LocalDate through, String residual) {
        LocalDate reset = "每月清零".equals(residual) ? through.withDayOfMonth(1) : LocalDate.of(1900, 1, 1);
        if ("每次对碰清零".equals(residual)) {
            LocalDate previous = db.queryForObject("""
                    SELECT MAX(end_day) FROM nx_robot_pool_award WHERE kind='BINARY' AND user_id=?
                    """, LocalDate.class, userId);
            if (previous != null) reset = previous.plusDays(1);
        }
        var legs = db.queryForMap(BINARY_BRANCHES + """
                SELECT COALESCE(SUM(CASE WHEN b.f3_leg='A' THEN v.amount_usdt END),0) a,
                       COALESCE(SUM(CASE WHEN b.f3_leg='B' THEN v.amount_usdt END),0) b
                FROM branches b JOIN nx_robot_order o ON o.user_id=b.id JOIN nx_robot_sale_volume v ON v.order_no=o.order_no
                WHERE v.binary_day>=? AND v.binary_day<=?
                """, userId, reset, through);
        BigDecimal consumed = "每次对碰清零".equals(residual) ? ZERO : db.queryForObject("""
                SELECT COALESCE(SUM(basis),0) FROM nx_robot_pool_award WHERE kind='BINARY' AND user_id=? AND end_day>=?
                """, BigDecimal.class, userId, reset);
        return new BinaryVolume((BigDecimal) legs.get("a"), (BigDecimal) legs.get("b"), consumed);
    }

    @Transactional(readOnly = true)
    public BinarySnapshot binarySnapshot(long userId, LocalDate today, String residual) {
        BinaryVolume volume = binaryVolume(userId, today, residual);
        var members = db.queryForObject(BINARY_BRANCHES + """
                SELECT COUNT(CASE WHEN b.f3_leg='A' AND r.sponsor_id=? THEN 1 END),
                       COUNT(CASE WHEN b.f3_leg='B' AND r.sponsor_id=? THEN 1 END),
                       COUNT(CASE WHEN b.f3_leg='A' THEN 1 END),
                       COUNT(CASE WHEN b.f3_leg='B' THEN 1 END)
                FROM branches b JOIN nx_robot_account r ON r.id=b.id
                """, (rs, i) -> new BinaryMembers(rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getLong(4)), userId, userId, userId);
        int directMembers = db.queryForObject("SELECT COUNT(*) FROM nx_robot_account WHERE sponsor_id=?", Integer.class, userId);
        var matches = db.query("""
                SELECT a.read_id,a.payout_usdt,
                       CASE WHEN a.credited THEN 'UNLOCKED' WHEN %s THEN 'REJECTED' ELSE 'COOLING' END,
                       p.settled_on,a.unlock_at
                FROM nx_robot_pool_award a
                JOIN nx_robot_pool_period p ON p.kind=a.kind AND p.end_day=a.end_day
                WHERE a.kind='BINARY' AND a.user_id=?
                ORDER BY a.end_day DESC LIMIT 20
                """.formatted(RobotAccountService.forfeitedRewardSql("a.user_id", "a.unlock_at")),
                (rs, i) -> map("id", rs.getLong(1), "amountUsdt", rs.getBigDecimal(2), "status", rs.getString(3),
                "createdAt", VietnamBusinessPeriod.storageBoundary(rs.getObject(4, LocalDate.class))
                        .atZone(clock.getZone()).toOffsetDateTime().toString(),
                "unlockAt", accounts.at(rs.getTimestamp(5))), userId);
        return new BinarySnapshot(volume, members, directMembers, matches);
    }

    public record BinaryVolume(BigDecimal grossA, BigDecimal grossB, BigDecimal consumed) {}
    public record BinaryMembers(int directA, int directB, long totalA, long totalB) {}
    public record BinarySnapshot(BinaryVolume volume, BinaryMembers members, int directMembers,
                                 List<Map<String, Object>> recentMatches) {}

    private void releaseBinary() {
        for (var award : db.query("""
                SELECT a.user_id,a.end_day,a.payout_usdt FROM nx_robot_pool_award a
                JOIN nx_robot_account r ON r.id=a.user_id AND r.enabled=1
                WHERE a.kind='BINARY' AND a.credited=0 AND a.unlock_at<=? AND %s
                ORDER BY a.unlock_at,a.user_id LIMIT 500
                """.formatted(RobotAccountService.enabledAtSql("a.user_id", "a.unlock_at")),
                (rs, index) -> new PoolCredit(rs.getLong(1), rs.getObject(2, LocalDate.class), rs.getBigDecimal(3)),
                LocalDateTime.now(clock))) {
            accounts.credit(award.userId(), award.amount(), ZERO, "binary", "R-F3:" + award.day() + ":" + award.userId());
            db.update("UPDATE nx_robot_pool_award SET credited=1 WHERE kind='BINARY' AND end_day=? AND user_id=?",
                    award.day(), award.userId());
        }
    }

    @Scheduled(fixedDelayString = "${nexion.robot.settlement-poll-ms:60000}")
    @Transactional
    public void settleLeadership() {
        accounts.lockTopology();
        var first = firstSale("LEADERSHIP");
        if (first == null) return;
        LeadershipPoolConfigGuard.SettlementConfig policy;
        try {
            policy = poolPolicy.requireValid();
        } catch (LeadershipPoolConfigGuard.ConfigUnavailableException unavailable) {
            return;
        }
        var last = lastPeriod("LEADERSHIP");
        var start = last == null ? monday(first) : last.plusDays(1);
        var end = start.plusDays(6);
        var now = ZonedDateTime.now(clock.withZone(BusinessCalendar.growthTeam().currentZone(clock)));
        var eligibleAt = CronExpression.parse(policy.springCron()).next(end.plusDays(1).atStartOfDay(now.getZone()).minusSeconds(1));
        if (eligibleAt == null || eligibleAt.isAfter(now)) return;
        BigDecimal weekly = sales("pool_day", start, end);
        var voters = voters(policy.unlockRank());
        long votes = voters.stream().mapToLong(Voter::votes).sum();
        BigDecimal payout = votes == 0 ? ZERO : leadershipAmount(weekly, policy);
        insertPeriod("LEADERSHIP", start, end, weekly, payout);
        if (payout.signum() == 0) return;
        BigDecimal used = ZERO;
        for (int i = 0; i < voters.size(); i++) {
            var voter = voters.get(i);
            BigDecimal amount = i == voters.size() - 1 ? payout.subtract(used)
                    : payout.multiply(BigDecimal.valueOf(voter.votes())).divide(BigDecimal.valueOf(votes), 6, RoundingMode.DOWN);
            if (amount.signum() > 0) {
                insertAward("LEADERSHIP", end, voter.id(), BigDecimal.valueOf(voter.votes()), amount, amount, LocalDateTime.now(clock), true);
                accounts.credit(voter.id(), amount, ZERO, "leadership", "R-F4:" + end + ":" + voter.id());
                used = used.add(amount);
            }
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> leadership(long userId) {
        var policy = poolPolicy.requireValid();
        int rank = db.queryForObject("SELECT CAST(SUBSTRING(rank_code,2) AS UNSIGNED) FROM nx_robot_account WHERE id=?", Integer.class, userId);
        var eligible = voters(policy.unlockRank());
        long total = eligible.stream().mapToLong(Voter::votes).sum();
        int mine = eligible.stream().filter(v -> v.id() == userId).mapToInt(Voter::votes).findFirst().orElse(0);
        var distribution = new java.util.TreeMap<Integer, Map<String, Object>>();
        for (var voter : eligible) {
            var group = distribution.computeIfAbsent(voter.rank(), v -> map("vRank", v, "votes", voter.votes(), "people", 0));
            group.put("people", ((Integer) group.get("people")) + 1);
        }
        distribution.putIfAbsent(rank, map("vRank", rank, "votes", 0, "people", 1));
        var start = monday(VietnamBusinessPeriod.dateAt(clock.instant()));
        var amount = leadershipAmount(sales("pool_day", start, start.plusDays(6)), policy);
        var share = total == 0 ? ZERO : BigDecimal.valueOf(mine).divide(BigDecimal.valueOf(total), 12, RoundingMode.HALF_UP);
        var history = db.query("""
                SELECT end_day,payout_usdt FROM nx_robot_pool_award
                WHERE user_id=? AND kind='LEADERSHIP' ORDER BY end_day DESC LIMIT 30
                """, (rs, i) -> map("weekId", weekKey(rs.getObject(1, LocalDate.class)), "payoutUSDT", rs.getBigDecimal(2)), userId);
        var next = CronExpression.parse(policy.springCron()).next(ZonedDateTime.now(clock.withZone(BusinessCalendar.growthTeam().currentZone(clock))));
        int top = config.activeValue("team.ui.F.vrank.leadership.topN").map(Integer::parseInt).orElse(0);
        return map("source", "server", "sourceEnvironment", "PRODUCTION", "serverCanonical", true, "runId", "",
                "currentWeekPoolUSDT", amount, "myRank", rank, "myVotes", mine, "totalVotes", total,
                "mySharePct", share, "projectedPayoutUSDT", amount.multiply(share), "distribution", List.copyOf(distribution.values()),
                "history", history, "nextPayoutAt", next.toOffsetDateTime().toString(), "unlockRank", policy.unlockRank(),
                "injectRate", policy.injectRate(), "topN", top);
    }

    private BigDecimal leadershipAmount(BigDecimal weekly, LeadershipPoolConfigGuard.SettlementConfig policy) {
        LocalDate today = VietnamBusinessPeriod.dateAt(clock.instant());
        var paid = db.queryForObject("""
                SELECT COALESCE(SUM(payout_usdt),0) FROM nx_robot_pool_period WHERE kind='LEADERSHIP' AND settled_on>=?
                """, BigDecimal.class, today.withDayOfMonth(1));
        return weekly.multiply(policy.injectRate()).setScale(6, RoundingMode.HALF_UP)
                .min(policy.monthlyCap().subtract(paid).max(ZERO)).setScale(6, RoundingMode.DOWN);
    }

    private List<Voter> voters(int minimum) {
        return db.query("""
                SELECT r.id,CAST(SUBSTRING(r.rank_code,2) AS UNSIGNED),c.leadership_votes
                FROM nx_robot_account r JOIN nx_v_rank_config c ON c.rank_code=r.rank_code AND c.is_deleted=0
                WHERE r.enabled=1 AND CAST(SUBSTRING(r.rank_code,2) AS UNSIGNED)>=? AND c.leadership_votes>0
                ORDER BY r.id ASC
                """, (rs, i) -> new Voter(rs.getLong(1), rs.getInt(2), rs.getInt(3)), minimum);
    }

    private void insertPeriod(String kind, LocalDate start, LocalDate end, BigDecimal sales, BigDecimal payout) {
        var settled = clock.instant();
        db.update("""
                INSERT INTO nx_robot_pool_period(kind,end_day,start_day,sale_usdt,payout_usdt,settled_on,settled_at)
                VALUES (?,?,?,?,?,?,?)
                """, kind, end, start, sales, payout, VietnamBusinessPeriod.dateAt(settled),
                "BINARY".equals(kind) ? LocalDateTime.ofInstant(settled, clock.getZone()) : null);
    }

    private void insertAward(String kind, LocalDate end, long userId, BigDecimal basis, BigDecimal raw, BigDecimal amount,
                             LocalDateTime unlock, boolean credited) {
        db.update("""
                INSERT INTO nx_robot_pool_award(kind,end_day,user_id,basis,raw_usdt,payout_usdt,unlock_at,credited) VALUES (?,?,?,?,?,?,?,?)
                """, kind, end, userId, basis, raw, amount, unlock, credited);
    }

    private LocalDate lastPeriod(String kind) {
        return db.queryForObject("SELECT MAX(end_day) FROM nx_robot_pool_period WHERE kind=?", LocalDate.class, kind);
    }

    private LocalDate firstSale(String kind) {
        String field = "BINARY".equals(kind) ? "binary_day" : "pool_day";
        return db.queryForObject("SELECT MIN(" + field + ") FROM nx_robot_sale_volume", LocalDate.class);
    }

    private BigDecimal sales(String field, LocalDate start, LocalDate end) {
        return db.queryForObject("SELECT COALESCE(SUM(amount_usdt),0) FROM nx_robot_sale_volume WHERE "
                + field + ">=? AND " + field + "<=?", BigDecimal.class, start, end);
    }

    private static LocalDate monday(LocalDate date) {
        return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    private static String weekKey(LocalDate date) {
        return "%04d%02d".formatted(date.get(WeekFields.ISO.weekBasedYear()), date.get(WeekFields.ISO.weekOfWeekBasedYear()));
    }

    private record Voter(long id, int rank, int votes) {}
    private record BinaryShare(long userId, BigDecimal matched, BigDecimal raw) {}
    private record PoolCredit(long userId, LocalDate day, BigDecimal amount) {}
}
