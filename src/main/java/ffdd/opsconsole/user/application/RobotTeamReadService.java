package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.AppTeamQuotaService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotTeamReadService {
    private static final int PAGE_SIZE = 500;
    private static final ZoneId PROOF_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final String ACTIVE_TREE = """
            WITH RECURSIVE members AS (
                SELECT id,1 AS depth,f3_leg AS leg FROM nx_robot_account WHERE sponsor_id=? AND enabled=1
                UNION ALL
                SELECT r.id,m.depth+1,m.leg FROM members m
                JOIN nx_robot_account r ON r.sponsor_id=m.id AND r.enabled=1 WHERE m.depth<7
            )
            """;
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotOrderService orders;
    private final RobotDeviceService devices;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-first-enabled:false}")
    private boolean phase2FirstEnabled;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-second-enabled:false}")
    private boolean phase2SecondEnabled;
    private final RobotRankService ranks;
    private final AppTeamQuotaService publishedQuota;

    public ApiResult<Map<String, Object>> network(long userId, long afterId) {
        if (afterId < 0) throw new BizException(422, "TEAM_NETWORK_CURSOR_INVALID");
        var monthStart = VietnamBusinessPeriod.dateAt(clock.instant()).withDayOfMonth(1);
        List<Member> rows = db.query(ACTIVE_TREE + """
                SELECT m.id,m.depth,m.leg,r.nickname,r.avatar_url,r.registered_at,r.rank_code,
                    (SELECT COALESCE(SUM(v.compute_points),0) FROM nx_robot_order o
                     JOIN nx_robot_sale_volume v ON v.order_no=o.order_no
                     WHERE o.user_id=m.id AND o.status='PAID' AND o.purchase_day>=? AND o.purchase_day<?) month_points,
                    (SELECT COALESCE(SUM(v.compute_points),0) FROM nx_robot_order o
                     JOIN nx_robot_sale_volume v ON v.order_no=o.order_no
                     WHERE o.user_id=m.id AND o.status='PAID') total_points,
                    (SELECT COUNT(*) FROM nx_robot_device d
                     WHERE d.user_id=m.id AND d.slot_state<>'STOPPED') device_count
                FROM members m JOIN nx_robot_account r ON r.id=m.id
                WHERE m.id>? ORDER BY m.id LIMIT ?
                """, (rs, index) -> new Member(rs.getLong("id"), rs.getInt("depth"), rs.getString("leg"),
                rs.getString("nickname"), rs.getString("avatar_url"), rs.getObject("registered_at", LocalDateTime.class),
                Integer.parseInt(rs.getString("rank_code").substring(1)), rs.getLong("month_points"),
                rs.getLong("total_points"), rs.getLong("device_count")),
                userId, monthStart, monthStart.plusMonths(1), afterId, PAGE_SIZE + 1);
        boolean hasMore = rows.size() > PAGE_SIZE;
        var page = hasMore ? rows.subList(0, PAGE_SIZE) : rows;
        var result = new LinkedHashMap<>(Map.<String, Object>of(
                "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "", "serverCanonical", true,
                "generatedAt", clock.instant().toString(), "totalMembers", page.size(), "activeMembers", page.size(),
                "directMembers", page.stream().filter(m -> m.layer() == 1).count(),
                "monthComputePoints", page.stream().mapToLong(Member::monthPoints).sum(),
                "lifetimeComputePoints", page.stream().mapToLong(Member::totalPoints).sum()));
        result.put("members", page.stream().map(Member::view).toList());
        result.put("nextCursor", hasMore ? Long.toString(page.get(page.size() - 1).id()) : null);
        return ApiResult.ok(result);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> quota(long userId) {
        String language = db.queryForObject("SELECT language FROM nx_robot_account WHERE id=?", String.class, userId);
        var facts = orders.eligibilityFacts(userId);
        long invited = db.queryForObject("SELECT COUNT(*) FROM nx_robot_account WHERE sponsor_id=?", Long.class, userId);
        return publishedQuota.robotSnapshot(language, Map.of("rank", facts.rank(),
                "directRefs", ranks.snapshot(userId).directRefs(), "directInvites", invited,
                "activeDirect", facts.directs(), "teamComputePoints", facts.monthlyPoints()));
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> proof(long userId) {
        var account = db.queryForObject("""
                SELECT registered_at,invite_code FROM nx_robot_account WHERE id=?
                """, (rs, index) -> new ProofAccount(rs.getObject("registered_at", LocalDateTime.class), rs.getString("invite_code")), userId);
        long members = db.queryForObject(ACTIVE_TREE + "SELECT COUNT(*) FROM members", Long.class, userId);
        long invited = db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_account a WHERE a.enabled=1
                  AND IF(? AND EXISTS(SELECT 1 FROM nx_robot_quest_instance q
                      WHERE q.user_id=a.id AND q.kind='DAY_ONE' AND q.period_key='REGISTRATION'),
                      a.original_sponsor_id,a.sponsor_id)=?
                """, Long.class, phase2SecondEnabled, userId);
        long online = devices.slotUsage(userId).active();
        var earned = db.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM nx_robot_wallet_entry
                WHERE user_id=? AND asset='USDT' AND amount>0
                  AND category IN ('earnings','commission','trial','promotion','rank','binary','leadership','DAILY_MILESTONE','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD')
                """, BigDecimal.class, userId);
        var now = clock.instant();
        var joined = account.joined().atZone(StorageTime.ZONE).toInstant();
        var result = new LinkedHashMap<>(Map.<String, Object>of(
                "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "", "serverCanonical", true,
                "generatedAt", now.toString(), "serverTime", now.toString(), "asOf", now.atZone(PROOF_ZONE).toLocalDate().toString(),
                "joinedAt", joined.toString(), "activeDays", Math.max(0L, Duration.between(joined, now).toDays())));
        result.put("onlineDevices", online);
        result.put("earningsTotalUsdt", earned);
        var proofDay = now.atZone(PROOF_ZONE).toLocalDate();
        var streak = phase2FirstEnabled ? db.query("""
                SELECT IF(effective_last_checkin_day BETWEEN ? AND ?,current_streak,0),longest_streak
                FROM nx_robot_streak WHERE user_id=?
                """, (rs, i) -> new ProofStreak(rs.getInt(1), rs.getInt(2)), proofDay.minusDays(1), proofDay, userId)
                .stream().findFirst().orElse(null) : null;
        result.put("currentStreak", streak == null ? null : streak.current());
        result.put("longestStreak", streak == null ? null : streak.longest());
        result.put("topPercentile", null);
        result.put("provenance", Map.of("source", "server", "environment", "PRODUCTION", "runId", "",
                "timeZone", PROOF_ZONE.getId(), "businessDateBoundary", "Vietnam business date at Asia/Ho_Chi_Minh (UTC+07:00)",
                "streakRule", "H5 business date; a missing date breaks current streak; longest is persisted maximum",
                "percentileRule", "USDT earnings against active production users; strict-greater tie-aware top share"));
        result.put("referralCode", account.referralCode());
        BigDecimal referralUvt = phase2SecondEnabled ? db.queryForObject("""
                SELECT COALESCE(SUM(w.amount),0) FROM nx_robot_referral_reward r JOIN nx_robot_wallet_entry w
                  ON w.user_id=r.beneficiary_id AND w.bill_no=CONCAT(r.settlement_no,':INVITER:UVT')
                  AND w.category='REFERRAL_REWARD' AND w.asset='UVT' AND w.amount=r.uvt
                WHERE r.beneficiary_id=? AND r.leg='INVITER' AND r.status='CREDITED' AND r.uvt>0
                """, BigDecimal.class, userId) : BigDecimal.ZERO;
        result.put("referral", Map.of("invitedCount", invited, "lifetimeInviterNex", referralUvt));
        result.put("team", Map.of("totalMembers", members, "activeMembers", members));
        result.put("availability", streak == null
                ? Map.of("status", "PARTIAL", "streak", "UNAVAILABLE", "percentile", "UNAVAILABLE")
                : Map.of("status", "PARTIAL", "percentile", "UNAVAILABLE"));
        return ApiResult.ok(result);
    }

    private record ProofAccount(LocalDateTime joined, String referralCode) {}
    private record ProofStreak(int current, int longest) {}

    private record Member(long id, int layer, String leg, String nickname, String avatar, LocalDateTime joined,
                          int rank, long monthPoints, long totalPoints, long deviceCount) {
        private Map<String, Object> view() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", Long.toString(id));
            row.put("name", nickname.isBlank() ? "Member " + id : nickname.trim());
            row.put("avatarUrl", avatar);
            row.put("vRank", rank);
            row.put("layer", layer);
            row.put("leg", leg);
            row.put("joinedAt", joined.atZone(StorageTime.ZONE).toInstant().toString());
            row.put("monthComputePoints", monthPoints);
            row.put("lifetimeComputePoints", totalPoints);
            row.put("deviceCount", deviceCount);
            row.put("status", "ACTIVE");
            row.put("region", null);
            return row;
        }
    }
}
