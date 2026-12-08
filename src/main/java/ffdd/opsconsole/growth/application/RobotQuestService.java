package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.application.RobotQuestSnapshots.Instance;
import ffdd.opsconsole.growth.application.RobotQuestSnapshots.Item;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper;
import ffdd.opsconsole.market.application.GenesisCatalogService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.H3StorefrontTargets;
import ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
public class RobotQuestService {
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final RobotQuestSnapshots snapshots;
    private final RobotAppCommandStore commands;
    private final AppGrowthEngagementService shared;
    private final AppGrowthEngagementMapper publications;
    private final H3StorefrontTargets targets;
    private final CanonicalStateMapper storefront;
    private final GenesisCatalogService genesis;
    private final Clock clock;

    @Transactional
    public ApiResult<Map<String, Object>> state(long user, String locale) {
        shared.requireCanonicalEngagementRuntime();
        accounts.lockActiveAccount(user);
        var now = now();
        var day = snapshots.latest(user, "DAY_ONE");
        Instance week;
        try {
            week = snapshots.week(user);
        } catch (BizException ex) {
            if (!"H1_RHYTHM_UNAVAILABLE".equals(ex.getMessage()) || day == null || day.bonus() == null) throw ex;
            week = null;
        }
        var rows = new ArrayList<Map<String, Object>>();
        if (day != null) rows.addAll(views(user, day, now, locale));
        if (week != null) {
            projectWeek(user, week);
            rows.addAll(views(user, week, now, locale));
        }
        var basis = week == null ? day : week;
        return ok(map("quests", rows, "dayOneRewardNex", dayReward(day, now),
                "dayOneRewardTierBasis", "CLAIM_TIME", "dayOneRequiredTaskCount", day == null ? null : day.items().size(),
                "dayOneSnapshotStatus", day == null ? "LEGACY_UNVERIFIED" : day.status(),
                "promoBanner", shared.projectPromoBanner(publications.questPromoBanner()),
                "questBonusMultiplier", week == null ? basis.bonus() : week.bonus().multiply(week.phase()),
                "rhythmMonth", basis.month(), "source", "ROBOT_LEDGER"));
    }

    @Transactional
    public ApiResult<Map<String, Object>> observeDayOne(long user, String surface, String productNo) {
        shared.requireCanonicalEngagementRuntime();
        var rule = H3DayOnePageObservationContract.forSurface(surface);
        if (rule == null) return ApiResult.fail(422, "H3_DAY_ONE_PAGE_OBSERVATION_INVALID");
        accounts.lockActiveAccount(user);
        if ("s1-roi".equals(rule.surface())) {
            var target = targets.byProductNo(productNo);
            if (target == null && "stellarbox-s1".equals(productNo)) target = targets.originalS1();
            if (target == null || !target.roiEligible()) return ApiResult.ok(Map.of("accepted", true, "recorded", false));
        }
        boolean recorded = dayOneFact(user, rule.eventType(), rule.surface());
        return ApiResult.ok(Map.of("accepted", true, "recorded", recorded));
    }

    /** Internal success path. The business action has locked the account and uses the same transaction. */
    public boolean dayOneFact(long user, String event, String subject) {
        var instance = snapshots.latest(user, "DAY_ONE");
        var at = now();
        if (instance == null || !instance.contains(at)) return false;
        return recordFact(user, instance, event, null, subject, at, 1);
    }

    public void referralCredited(long user, String settlementNo) {
        dayOneFact(user, RobotQuestSnapshots.REFERRAL_DAY, settlementNo);
    }

    public void learningCompleted(long user, String course, String version) {
        dayOneFact(user, RobotQuestSnapshots.LEARNING,
                ffdd.opsconsole.promotion.domain.PromotionValues.sha256(course + "|" + version));
    }

    @Transactional
    public ApiResult<Map<String, Object>> observeStoreDetail(long user, String productNo) {
        shared.requireCanonicalEngagementRuntime();
        if (productNo == null || !productNo.trim().matches("[A-Za-z0-9._:-]{1,64}")) {
            return ApiResult.fail(422, "H3_STOREFRONT_OBSERVATION_INVALID");
        }
        accounts.lockActiveAccount(user);
        var visible = storefront.findVisibleStorefrontProduct(productNo.trim());
        if (visible == null) return ApiResult.fail(404, "PRODUCT_NOT_AVAILABLE");
        var instance = snapshots.week(user);
        recordFact(user, instance, RobotQuestSnapshots.PAGE_STORE, null, visible.toString(), now(), 3);
        return ApiResult.ok(Map.of("accepted", true));
    }

    @Transactional
    public ApiResult<Map<String, Object>> observeGenesis(long user) {
        shared.requireCanonicalEngagementRuntime();
        accounts.lockActiveAccount(user);
        if (!genesis.marketOpen()) return ApiResult.fail(409, "H3_GENESIS_MARKET_UNAVAILABLE");
        recordFact(user, snapshots.week(user), RobotQuestSnapshots.GENESIS_MARKET, null, "market", now(), 1);
        return ApiResult.ok(Map.of("accepted", true));
    }

    @Transactional
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> claim(long user, String rawCode, String rawInstance, String rawKey) {
        shared.requireCanonicalEngagementRuntime();
        String code = AppGrowthEngagementService.reference(rawCode, "QUEST_CODE_REQUIRED");
        String instanceKey = AppGrowthEngagementService.reference(rawInstance, "QUEST_INSTANCE_KEY_REQUIRED");
        if (!StringUtils.hasText(rawKey)) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockActiveAccount(user);
        String fingerprint = code + "|" + instanceKey;
        var replay = commands.replay(user, "QUEST_CLAIM", key, fingerprint, Map.class);
        if (replay != null) return (ApiResult) replay;
        var instance = snapshots.byKey(user, instanceKey);
        if (instance == null) return ApiResult.fail(409, instanceKey.startsWith("DAY_ONE:")
                ? "DAY_ONE_SNAPSHOT_UNAVAILABLE" : "QUEST_INSTANCE_NOT_FOUND");
        var result = claim(user, code, instance);
        commands.recordReplacingExpired(user, "QUEST_CLAIM", key, fingerprint, result, result.getCode() != 0);
        return result;
    }

    private ApiResult<Map<String, Object>> claim(long user, String code, Instance instance) {
        var at = now();
        if (!instance.contains(at)) return ApiResult.fail(409, "QUEST_EXPIRED");
        boolean day = "DAY_ONE".equals(instance.kind());
        if (day && instance.items().isEmpty()) return ApiResult.fail(409, "DAY_ONE_EMPTY_INSTANCE");
        var item = instance.items().stream().filter(i -> i.code().equals(code)).findFirst().orElse(null);
        if (item == null) return ApiResult.fail(409, day ? "DAY_ONE_SNAPSHOT_MEMBER_NOT_FOUND" : "QUEST_DEFINITION_INACTIVE");
        if (!day) projectWeek(user, instance);
        var progress = progress(user, instance);
        if (day ? instance.groupClaimedAt() != null : progress.get(code) != null && progress.get(code).claimed() != null) {
            return ApiResult.fail(409, "QUEST_ALREADY_CLAIMED");
        }
        boolean ready = day ? instance.items().stream().allMatch(i -> completed(progress.get(i.code()))) : completed(progress.get(code));
        if (!ready) return ApiResult.fail(409, day ? "DAY_ONE_GROUP_NOT_CLAIMABLE" : "QUEST_NOT_COMPLETED");
        var reward = day ? dayReward(instance, at) : item.reward().multiply(instance.bonus()).multiply(instance.phase())
                .setScale(6, RoundingMode.DOWN);
        shared.positive(reward);
        if (day) {
            db.update("""
                    UPDATE nx_robot_quest_instance SET group_claimed_at=?,group_reward_uvt=?
                    WHERE user_id=? AND instance_key=?
                    """, at, reward, user, instance.key());
        } else {
            db.update("""
                    UPDATE nx_robot_quest_progress SET claimed_at=?,credited_uvt=?
                    WHERE user_id=? AND instance_key=? AND quest_code=?
                    """, at, reward, user, instance.key(), code);
        }
        // Hash the pair so long quest and instance keys still fit the existing wallet bill number.
        accounts.credit(user, BigDecimal.ZERO, reward, "QUEST_REWARD",
                "QUEST:" + user + ":" + ffdd.opsconsole.promotion.domain.PromotionValues.sha256(
                        instance.key() + ":" + (day ? "DAY_ONE" : code)));
        return ok(map("questId", code, "rewardNex", reward, "status", "CLAIMED",
                "rewardTierBasis", day ? "CLAIM_TIME" : null, "instanceKey", instance.key()));
    }

    private List<Map<String, Object>> views(long user, Instance instance, LocalDateTime at, String locale) {
        var progress = progress(user, instance);
        boolean day = "DAY_ONE".equals(instance.kind());
        boolean eligible = instance.contains(at);
        boolean groupReady = day && instance.items().stream().allMatch(i -> completed(progress.get(i.code())));
        String language = InterfaceLanguages.baseCode(locale);
        return instance.items().stream().map(item -> {
            var current = progress.get(item.code());
            boolean claimed = day ? instance.groupClaimedAt() != null : current != null && current.claimed() != null;
            String status = claimed ? "CLAIMED" : !eligible ? "EXPIRED" : (day ? groupReady : completed(current))
                    ? "CLAIMABLE" : completed(current) ? "COMPLETED" : "PENDING";
            var row = map("questCode", item.code(), "name", item.names().getOrDefault(language,
                    item.names().getOrDefault("en", item.name())), "layer", item.layer(), "rewardNex",
                    day ? BigDecimal.ZERO : item.reward(),
                    "status", status, "category", item.category().toLowerCase(Locale.ROOT), "actionRoute", item.route(),
                    "instanceKey", instance.key(), "businessTimezone", instance.zone(),
                    "eligibleFrom", instance.from().atZone(StorageTime.ZONE).toInstant().toString(),
                    "eligibleUntil", instance.until().atZone(StorageTime.ZONE).toInstant().toString(),
                    "eligible", eligible);
            if (!day && claimed) row.put("creditedRewardNex", current.credited().setScale(6, RoundingMode.UNNECESSARY).toPlainString());
            return row;
        }).toList();
    }

    private Map<String, Progress> progress(long user, Instance instance) {
        return db.query("""
                SELECT quest_code,completed_at,claimed_at,credited_uvt
                FROM nx_robot_quest_progress WHERE user_id=? AND instance_key=?
                """, r -> {
            var result = new java.util.HashMap<String, Progress>();
            while (r.next()) result.put(r.getString(1), new Progress(r.getObject(2, LocalDateTime.class),
                    r.getObject(3, LocalDateTime.class), r.getBigDecimal(4)));
            return result;
        }, user, instance.key());
    }

    private void projectWeek(long user, Instance instance) {
        for (Item item : instance.items()) {
            WeekFact source = switch (item.event()) {
                case RobotQuestSnapshots.EXCHANGE -> db.query("""
                        SELECT e.exchange_no,e.completed_at FROM nx_robot_exchange_order e
                        JOIN nx_growth_weekly_exchange_referral_rollout r ON r.id=1 AND e.completed_at>=r.effective_at
                        WHERE e.user_id=? AND e.status='COMPLETED' AND e.completed_at>=? AND e.completed_at<?
                        ORDER BY e.completed_at,e.id LIMIT 1
                        """, (r, i) -> new WeekFact(r.getString(1), r.getObject(2, LocalDateTime.class)),
                        user, instance.from(), instance.until()).stream().findFirst().orElse(null);
                case RobotQuestSnapshots.REFERRAL_WEEK -> db.query("""
                        SELECT r.settlement_no,r.credited_at FROM nx_robot_referral_reward r JOIN nx_robot_wallet_entry w
                          ON w.user_id=r.beneficiary_id AND w.bill_no=CONCAT(r.settlement_no,':INVITER:UVT')
                          AND w.category='REFERRAL_REWARD' AND w.asset='UVT' AND w.amount=r.uvt
                        JOIN nx_growth_weekly_exchange_referral_rollout g ON g.id=1 AND r.credited_at>=g.effective_at
                        WHERE r.beneficiary_id=? AND r.leg='INVITER' AND r.status='CREDITED' AND r.uvt>0
                          AND r.credited_at>=? AND r.credited_at<?
                        ORDER BY r.credited_at,r.settlement_no LIMIT 1
                        """, (r, i) -> new WeekFact(r.getString(1), r.getObject(2, LocalDateTime.class)),
                        user, instance.from(), instance.until()).stream().findFirst().orElse(null);
                case RobotQuestSnapshots.LEARNING -> db.query("""
                        SELECT SHA2(CONCAT(course_id,'|',course_version),256),completed_at FROM nx_robot_learning_progress
                        WHERE user_id=? AND completed_at>=? AND completed_at<?
                        ORDER BY completed_at,course_id,course_version LIMIT 1
                        """, (r, i) -> new WeekFact(r.getString(1), r.getObject(2, LocalDateTime.class)),
                        user, instance.from(), instance.until()).stream().findFirst().orElse(null);
                case RobotQuestSnapshots.PURCHASE -> db.query("""
                        SELECT o.order_no,p.paid_at FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                        WHERE o.user_id=? AND o.source='PURCHASE' AND o.status='PAID' AND o.amount_usdt>0
                          AND p.paid_at>=? AND p.paid_at<?
                          AND (EXISTS(SELECT 1 FROM nx_robot_order older JOIN nx_robot_purchase x ON x.order_no=older.order_no
                               WHERE older.user_id=o.user_id AND older.source='PURCHASE' AND older.status='PAID'
                                 AND older.amount_usdt>0 AND x.paid_at<p.paid_at))=?
                        ORDER BY p.paid_at,o.order_no LIMIT 1
                        """, (r, i) -> new WeekFact(r.getString(1), r.getObject(2, LocalDateTime.class)),
                        user, instance.from(), instance.until(),
                        "weekly_t1_buy_additional_hw".equals(item.code())).stream().findFirst().orElse(null);
                default -> null;
            };
            if (source != null) {
                recordFact(user, instance, item.event(), item.code(), source.no(), source.at(), 1);
            } else if (RobotQuestSnapshots.PURCHASE.equals(item.event())) {
                db.update("""
                        UPDATE nx_robot_quest_progress SET completed_at=NULL
                        WHERE user_id=? AND instance_key=? AND quest_code=? AND claimed_at IS NULL
                        """, user, instance.key(), item.code());
            }
        }
    }

    private boolean recordFact(long user, Instance instance, String event, String code, String subject,
            LocalDateTime at, int needed) {
        var items = instance.items().stream().filter(i -> i.event().equals(event) && (code == null || code.equals(i.code()))).toList();
        if (items.isEmpty() || !instance.contains(at)) return false;
        String factType = code == null ? event : event + ":" + code;
        int recorded = db.update("""
                INSERT IGNORE INTO nx_robot_quest_fact(user_id,instance_key,fact_type,subject_key,occurred_at)
                VALUES (?,?,?,?,?)
                """, user, instance.key(), factType, subject, at);
        if (recorded == 0 && code == null) return false;
        int facts = db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_quest_fact WHERE user_id=? AND instance_key=? AND fact_type=?
                """, Integer.class, user, instance.key(), factType);
        if (facts >= needed) for (Item item : items) {
            db.update("""
                    INSERT INTO nx_robot_quest_progress(user_id,instance_key,quest_code,completed_at)
                    VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE completed_at=COALESCE(completed_at,VALUES(completed_at))
                    """, user, instance.key(), item.code(), at);
        }
        return recorded == 1;
    }

    private BigDecimal dayReward(Instance day, LocalDateTime at) {
        if (day == null || day.bonus() == null) return BigDecimal.ZERO;
        if (day.groupClaimedAt() != null) return day.groupReward();
        return DayOneTriRewardPolicy.effectiveDayOneReward(day.triReward(), Duration.between(day.from(), at).toHours(),
                Duration.between(day.from(), day.until()).toHours(), day.fullHours())
                .multiply(day.bonus()).setScale(6, RoundingMode.DOWN);
    }

    private boolean completed(Progress progress) { return progress != null && progress.completed() != null; }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), StorageTime.ZONE); }
    private ApiResult<Map<String, Object>> ok(Map<String, Object> payload) {
        return ApiResult.ok(shared.productionResponse(payload));
    }

    private record Progress(LocalDateTime completed, LocalDateTime claimed, BigDecimal credited) {}
    private record WeekFact(String no, LocalDateTime at) {}
}
