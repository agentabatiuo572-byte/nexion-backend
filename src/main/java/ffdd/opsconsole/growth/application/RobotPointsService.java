package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.mapper.AppEarningGoalMapper;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotPointsService {
    private static final String EARNING_RULES = """
            SELECT r.milestone_id AS milestoneId,r.threshold_usdt AS thresholdUsdt,r.reward_nex AS rewardNex,
                   ? AS lifetimeEarningsUsdt,
                   CASE WHEN m.earned_at IS NOT NULL THEN 'FIRED'
                        WHEN r.threshold_usdt<=? THEN 'CLAIMABLE' ELSE 'LOCKED' END AS status,m.earned_at AS achievedAt
            FROM nx_earning_milestone_rule r LEFT JOIN nx_robot_milestone m
              ON m.user_id=? AND m.kind='EARNING' AND m.milestone_key=r.milestone_id
            WHERE r.status=1 AND r.is_deleted=0
            ORDER BY r.threshold_usdt,r.id
            """;
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;
    private final AppGrowthEngagementService rules;
    private final AppGrowthEngagementMapper publications;
    private final AppEarningGoalMapper earnings;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotEventService events;

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> state(long user) {
        rules.requireCanonicalEngagementRuntime();
        var calendar = BusinessCalendar.growthTeam();
        var day = calendar.dateAt(clock.instant());
        var streak = streak(user);
        boolean checked = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_checkin WHERE user_id=? AND business_day=?)
                """, Boolean.class, user, day);
        var daily = db.queryForList("""
                SELECT r.id AS milestoneId,r.milestone_day AS milestoneDay,r.reward_type AS rewardType,
                       r.reward_amount AS rewardAmount,r.badge_achievement_code AS badgeCode,
                       CASE WHEN m.earned_at IS NOT NULL THEN 'CLAIMED'
                            WHEN ?>=r.milestone_day THEN 'CLAIMABLE' ELSE 'LOCKED' END AS status
                FROM nx_streak_milestone r LEFT JOIN nx_robot_milestone m
                  ON m.user_id=? AND m.kind='STREAK' AND m.milestone_key=CAST(r.milestone_day AS CHAR)
                WHERE r.status=1 AND r.is_deleted=0 ORDER BY r.milestone_day,r.id
                """, streak.current(), user);
        var badges = db.queryForList("""
                SELECT a.achievement_code AS achievementCode,a.achievement_name AS name,
                       COALESCE(a.description,'') AS description,UPPER(a.category) AS category,
                       COALESCE(a.icon_key,'') AS iconKey,COALESCE(a.accent_color,'') AS accentColor,
                       a.reward_points AS rewardPoints,IF(m.unlocked_at IS NULL,'LOCKED','UNLOCKED') AS status,
                       m.unlocked_at AS unlockedAt
                FROM nx_achievement a LEFT JOIN nx_robot_achievement m
                  ON m.user_id=? AND m.achievement_code=a.achievement_code
                WHERE a.is_deleted=0 AND (a.status=1 OR m.unlocked_at IS NOT NULL)
                ORDER BY a.category,a.sort_order,a.id
                """, user);
        var boosts = db.queryForList("""
                SELECT p.id AS powerUpId,p.power_up_code AS powerUpCode,p.power_up_name AS name,
                       p.unlock_streak_days AS unlockStreakDays,p.target_path AS targetPath,
                       p.effect_type AS effectType,p.effect_value AS effectValue,
                       CASE WHEN a.status='ACTIVATED' AND (a.power_up_code<>'CHECKIN_BOOST'
                                  OR a.expires_at IS NULL OR a.expires_at>CURRENT_TIMESTAMP(6))
                            THEN 'ACTIVATED' WHEN ?>=p.unlock_streak_days THEN 'AVAILABLE' ELSE 'LOCKED' END AS status
                FROM nx_streak_power_up p LEFT JOIN nx_robot_streak_power_up a
                  ON a.user_id=? AND a.power_up_code=p.power_up_code
                WHERE p.status=1 AND p.is_deleted=0 ORDER BY p.sort_order,p.unlock_streak_days,p.id
                """, streak.current(), user);
        var lifetime = deviceEarnings(user);
        return ok(map("source", "ROBOT_LEDGER", "rewardAsset", "UVT", "serverDate", day.toString(),
                "nextResetAtUtc", calendar.startOf(day.plusDays(1)).toString(),
                "streak", map("currentStreak", streak.current(), "longestStreak", streak.longest(),
                        "streakSavers", streak.savers(), "lastCheckInDate", streak.lastDay(), "checkedInToday", checked),
                "dailyMilestones", daily, "earningMilestones", db.queryForList(EARNING_RULES, lifetime, lifetime, user),
                "badgeAchievements", badges, "rules", publications.checkInRuleState(),
                "powerUps", rules.withPowerUpAvailability(boosts), "topStreakers", publications.topStreakers()));
    }

    @Transactional
    public ApiResult<Map<String, Object>> checkIn(long user, String key) {
        var day = day();
        return execute(user, "DAILY_CHECK_IN", key, day.toString(), () -> {
            Long mission = publications.dailyMissionId();
            if (mission == null) throw new BizException(409, "DAILY_MISSION_NOT_CONFIGURED");
            var before = streak(user);
            if (day.equals(before.lastDay())) return ApiResult.fail(409, "DAILY_ALREADY_CLAIMED");
            int days = day.minusDays(1).equals(before.lastDay()) ? before.current() + 1 : 1;
            int base = rules.positiveInt(publications.checkInRule("baseline"), 1);
            var lucky = rules.drawLuckyMultiplier();
            int luckyReward = BigDecimal.valueOf(base).multiply(lucky).setScale(0, RoundingMode.DOWN).intValueExact();
            int bonus = days % 7 == 0 ? rules.positiveInt(publications.checkInRule("bonus7"), 5) : 0;
            if (days == 1 && before.lastDay() != null) {
                db.update("""
                        UPDATE nx_robot_streak_power_up a JOIN nx_streak_power_up p ON p.id=a.power_up_id
                        SET a.status='EXPIRED',a.expires_at=CURRENT_TIMESTAMP(6)
                        WHERE a.user_id=? AND a.status='ACTIVATED' AND p.effect_type='CHECKIN_MULTIPLIER'
                        """, user);
            }
            var boost = db.queryForObject("""
                    SELECT COALESCE(MAX(CAST(p.effect_value AS DECIMAL(12,4))),1)
                    FROM nx_robot_streak_power_up a JOIN nx_streak_power_up p ON p.id=a.power_up_id
                    WHERE a.user_id=? AND a.status='ACTIVATED' AND p.status=1 AND p.is_deleted=0
                      AND p.effect_type='CHECKIN_MULTIPLIER' AND (a.expires_at IS NULL OR a.expires_at>CURRENT_TIMESTAMP(6))
                    """, BigDecimal.class, user);
            var reward = BigDecimal.valueOf(Math.addExact(luckyReward, bonus)).multiply(boost)
                    .setScale(0, RoundingMode.DOWN).setScale(6);
            if (events != null) reward = events.checkInReward(user, day, reward);
            db.update("""
                    INSERT INTO nx_robot_checkin(user_id,business_day,mission_id,streak_days,base_uvt,
                        lucky_multiplier,streak_bonus_uvt,power_up_multiplier,reward_uvt)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, user, day, mission, days, base, lucky, bonus, boost, reward);
            db.update("""
                    INSERT INTO nx_robot_streak(user_id,current_streak,longest_streak,streak_savers,effective_last_checkin_day)
                    VALUES (?,?,?,1,?)
                    ON DUPLICATE KEY UPDATE current_streak=?,longest_streak=GREATEST(longest_streak,?),
                        effective_last_checkin_day=?
                    """, user, days, days, day, days, days, day);
            accounts.credit(user, BigDecimal.ZERO, rules.positive(reward), "DAILY_CHECK_IN", "DAILY:" + user + ":" + day);
            return ok(map("checkInDate", day.toString(), "baseNex", BigDecimal.valueOf(base).setScale(6),
                    "rewardNex", reward, "streakBonusNex", BigDecimal.valueOf(bonus).setScale(6),
                    "multiplier", lucky, "streakDays", days, "powerUpMultiplier", boost));
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> useSaver(long user, String key) {
        var day = day();
        return execute(user, "DAILY_STREAK_SAVER", key, day.toString(), () -> {
            var before = streak(user);
            if (before.savers() <= 0) return ApiResult.fail(409, "DAILY_STREAK_SAVER_EMPTY");
            LocalDate previous = day.minusDays(1);
            if (before.lastDay() == null || !before.lastDay().isBefore(previous)) {
                return ApiResult.fail(409, "DAILY_STREAK_NOT_BROKEN");
            }
            int restored = Math.max(1, Math.min(30, before.longest()));
            db.update("""
                    UPDATE nx_robot_streak SET current_streak=?,effective_last_checkin_day=?,streak_savers=streak_savers-1
                    WHERE user_id=?
                    """, restored, previous, user);
            return ok(map("restoredStreak", restored, "streakSavers", before.savers() - 1,
                    "effectiveLastCheckInDate", previous.toString()));
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> activate(long user, Long id, String key) {
        if (id == null || id <= 0) return ApiResult.fail(422, "POWER_UP_ID_REQUIRED");
        return execute(user, "DAILY_POWER_UP_ACTIVATE", key, id.toString(), () -> {
            var power = db.query("""
                    SELECT p.power_up_code,p.badge_achievement_code,p.duration_days,p.target_path,
                           CASE WHEN a.power_up_code='CHECKIN_BOOST' AND a.expires_at<=CURRENT_TIMESTAMP(6)
                                THEN 'EXPIRED' ELSE a.status END
                    FROM nx_streak_power_up p LEFT JOIN nx_robot_streak_power_up a
                      ON a.user_id=? AND a.power_up_code=p.power_up_code
                    WHERE p.id=? AND p.status=1 AND p.is_deleted=0 AND p.unlock_streak_days<=?
                    """, (rs, i) -> new PowerUp(rs.getString(1), rs.getString(2), rs.getInt(3),
                    rs.getString(4), rs.getString(5)), user, id, streak(user).current()).stream().findFirst().orElse(null);
            if (power == null || "ACTIVATED".equals(power.status())) {
                return ApiResult.fail(409, "DAILY_POWER_UP_NOT_ACTIVATABLE");
            }
            if (!rules.powerUpAvailable(power.targetPath())) throw new BizException(409, "DAILY_POWER_UP_BUSINESS_UNAVAILABLE");
            if (power.status() != null && !("EXPIRED".equals(power.status()) && "CHECKIN_BOOST".equals(power.code()))) {
                throw new BizException(409, "DAILY_POWER_UP_ACTIVATION_CONFLICT");
            }
            db.update("""
                    INSERT INTO nx_robot_streak_power_up(user_id,power_up_code,power_up_id,status,activated_at,expires_at)
                    VALUES (?,?,?,'ACTIVATED',CURRENT_TIMESTAMP(6),
                        IF(?>0,TIMESTAMPADD(DAY,?,CURRENT_TIMESTAMP(6)),NULL))
                    ON DUPLICATE KEY UPDATE power_up_id=VALUES(power_up_id),status='ACTIVATED',
                        activated_at=VALUES(activated_at),expires_at=VALUES(expires_at)
                    """, user, power.code(), id, power.durationDays(), power.durationDays());
            if (StringUtils.hasText(power.badge())) grantBadge(user, power.badge(), "DAILY_POWER_UP_BADGE_GRANT_CONFLICT");
            return ok(map("powerUpId", id, "powerUpCode", power.code(), "badgeCode", power.badge(), "status", "ACTIVATED"));
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> claim(long user, Long id, String key) {
        if (id == null || id <= 0) return ApiResult.fail(422, "MILESTONE_ID_REQUIRED");
        return execute(user, "DAILY_MILESTONE_CLAIM", key, id.toString(), () -> {
            var milestone = db.query("""
                    SELECT p.milestone_day,p.reward_type,p.reward_amount,p.badge_achievement_code
                    FROM nx_streak_milestone p LEFT JOIN nx_robot_milestone m
                      ON m.user_id=? AND m.kind='STREAK' AND m.milestone_key=CAST(p.milestone_day AS CHAR)
                    WHERE p.id=? AND p.status=1 AND p.is_deleted=0 AND p.milestone_day<=? AND m.user_id IS NULL
                    """, (rs, i) -> new Milestone(rs.getInt(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4)),
                    user, id, streak(user).current()).stream().findFirst().orElse(null);
            if (milestone == null) return ApiResult.fail(409, "DAILY_MILESTONE_NOT_CLAIMABLE");
            String type = rules.normalizeDailyRewardType(milestone.type());
            var amount = milestone.amount() == null ? BigDecimal.ZERO : milestone.amount();
            String reference = "DAILY-MS:" + user + ":" + id;
            db.update("""
                    INSERT INTO nx_robot_milestone(user_id,kind,milestone_key,definition_id,reward_type,reward_amount,badge_code)
                    VALUES (?,'STREAK',?,?,?,?,?)
                    """, user, Integer.toString(milestone.days()), id.toString(), type, amount, milestone.badge());
            int tickets = 0;
            switch (type) {
                case "UVT" -> accounts.credit(user, BigDecimal.ZERO, rules.positive(amount), "DAILY_MILESTONE", reference);
                case "USDT" -> accounts.credit(user, rules.positive(amount), BigDecimal.ZERO, "DAILY_MILESTONE", reference);
                case "SPIN" -> {
                    tickets = rules.positiveWholeNumber(amount);
                    for (int i = 0; i < tickets; i++) {
                        String ticket = "SPIN-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
                        db.update("""
                                INSERT INTO nx_robot_spin_ticket(ticket_id,user_id,source_type,source_id,issue_index)
                                VALUES (?,?,'DAILY_MILESTONE',?,?)
                                """, ticket, user, id.toString(), i + 1);
                    }
                }
                case "BADGE" -> {
                    if (!StringUtils.hasText(milestone.badge())) throw new BizException(409, "DAILY_MILESTONE_BADGE_NOT_CONFIGURED");
                    grantBadge(user, milestone.badge(), "DAILY_MILESTONE_BADGE_GRANT_CONFLICT");
                }
                default -> throw new BizException(409, "REWARD_TYPE_UNSUPPORTED");
            }
            return ok(map("milestoneId", id, "milestoneDay", milestone.days(), "rewardType", type,
                    "rewardAmount", amount, "badgeCode", milestone.badge(), "spinTickets", tickets));
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> evaluate(long user, String requestedId, String key) {
        String id = requestedId == null ? null
                : AppGrowthEngagementService.reference(requestedId, "EARNING_MILESTONE_ID_REQUIRED");
        return execute(user, "EARNING_MILESTONE_EVALUATE", key, id == null ? "eligible-rules" : "milestone:" + id, () -> {
            var lifetime = deviceEarnings(user);
            var selected = db.queryForList(EARNING_RULES, lifetime, lifetime, user).stream()
                    .filter(r -> "CLAIMABLE".equals(r.get("status")) && (id == null || id.equals(r.get("milestoneId"))))
                    .findFirst().orElse(null);
            if (selected == null) {
                if (id != null) throw new BizException(409, "EARNING_MILESTONE_NOT_CLAIMABLE");
                return ok(map("fired", List.of(), "count", 0));
            }
            String milestoneId = (String) selected.get("milestoneId");
            var amount = (BigDecimal) selected.get("rewardNex");
            var threshold = (BigDecimal) selected.get("thresholdUsdt");
            if (amount == null || amount.signum() < 0) throw new BizException(409, "REWARD_AMOUNT_INVALID");
            db.update("""
                    INSERT INTO nx_robot_milestone(user_id,kind,milestone_key,definition_id,reward_type,reward_amount,
                                                  threshold_usdt,lifetime_usdt_at_award)
                    VALUES (?,'EARNING',?,?,'UVT',?,?,?)
                    """, user, milestoneId, milestoneId, amount, threshold, lifetime);
            accounts.credit(user, BigDecimal.ZERO, amount, "EARNING_MILESTONE", "EARNING-MS:" + user + ":" + milestoneId);
            return ok(map("fired", List.of(map("milestoneId", milestoneId, "thresholdUsd", threshold,
                    "rewardNex", amount, "lifetimeEarningsUsd", lifetime)), "count", 1));
        });
    }

    private void grantBadge(long user, String badge, String error) {
        db.update("""
                INSERT INTO nx_robot_achievement(user_id,achievement_code)
                SELECT ?,achievement_code FROM nx_achievement WHERE achievement_code=? AND status=1 AND is_deleted=0
                ON DUPLICATE KEY UPDATE unlocked_at=nx_robot_achievement.unlocked_at
                """, user, badge);
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_achievement WHERE user_id=? AND achievement_code=?)",
                Boolean.class, user, badge)) throw new BizException(409, error);
    }

    private BigDecimal deviceEarnings(long user) {
        return earnings.robotLifetimeEarnings(user).max(BigDecimal.ZERO);
    }

    private LocalDate day() {
        return BusinessCalendar.growthTeam().dateAt(clock.instant());
    }

    private Streak streak(long user) {
        return db.query("""
                SELECT current_streak,longest_streak,streak_savers,effective_last_checkin_day
                FROM nx_robot_streak WHERE user_id=?
                """, (rs, i) -> new Streak(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getObject(4, LocalDate.class)), user)
                .stream().findFirst().orElse(new Streak(0, 0, 0, null));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> execute(long user, String scope, String rawKey, String fingerprint,
            Supplier<ApiResult<Map<String, Object>>> action) {
        rules.requireCanonicalEngagementRuntime();
        if (!StringUtils.hasText(rawKey)) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockActiveAccount(user);
        var replay = commands.replay(user, scope, key, fingerprint, Map.class);
        if (replay != null) return (ApiResult) replay;
        var result = action.get();
        commands.recordReplacingExpired(user, scope, key, fingerprint, result,
                "DAILY_POWER_UP_ACTIVATE".equals(scope) || result.getCode() != 0);
        return result;
    }

    private ApiResult<Map<String, Object>> ok(Map<String, Object> payload) {
        return ApiResult.ok(rules.productionResponse(payload));
    }

    private record Streak(int current, int longest, int savers, LocalDate lastDay) {}
    private record PowerUp(String code, String badge, int durationDays, String targetPath, String status) {}
    private record Milestone(int days, String type, BigDecimal amount, String badge) {}
}
