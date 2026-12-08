package ffdd.opsconsole.growth.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.growth.domain.AccountWeeklyPeriod;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.growth.facade.StreakPerkBusinessAvailabilityFacade;
import ffdd.opsconsole.growth.mapper.DayOneInstanceMapper;
import ffdd.opsconsole.growth.mapper.WeeklyQuestSnapshotMapper;
import ffdd.opsconsole.growth.mapper.WeeklyQuestSnapshotMapper.Header;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotQuestSnapshots {
    static final String PAGE_STORE = "H3_STOREFRONT_THREE_PRODUCTS_VIEWED";
    static final String GENESIS_MARKET = "H3_GENESIS_SECONDARY_MARKET_VIEWED";
    static final String EXCHANGE = "H3_EXCHANGE_COMPLETED";
    static final String REFERRAL_DAY = "H8_REFERRAL_REWARD_SETTLED";
    static final String REFERRAL_WEEK = "H3_REFERRAL_REGISTERED";
    static final String LEARNING = "LEARNING_COURSE_COMPLETED";
    static final String PURCHASE = "order.paid";
    private static final String SELECT = """
            SELECT instance_key,kind,period_key,snapshot_status,eligible_from,eligible_until,business_timezone,
                   calendar_version,policy_version,rhythm_month,bonus_multiplier,phase_multiplier,
                   full_reward_hours,tri_reward,definition,group_claimed_at,group_reward_uvt
            FROM nx_robot_quest_instance WHERE user_id=?
            """;
    private final JdbcTemplate db;
    private final Clock clock;
    private final ObjectMapper json;
    private final PlatformConfigFacade config;
    private final GrowthRhythmFacade rhythm;
    private final DayOneInstanceMapper dayOneRules;
    private final WeeklyQuestSnapshotMapper weekRules;
    private final WeeklyRegionPolicyService regions;
    private final StreakPerkBusinessAvailabilityFacade availability;
    private final OpsReferralRewardService referralPolicy;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-second-enabled:false}")
    private boolean secondBatch;

    /** Called in C7's creation transaction; older accounts never gain a reconstructed Day One window. */
    public void captureRegistration(long user, Long sponsor, LocalDateTime created) {
        boolean freeze = !"0".equals(config.activeValue("auth.risk.h5_freeze_newcomer_gift").orElse("1"));
        db.update("""
                UPDATE nx_robot_account SET actual_created_at=?,original_sponsor_id=?,freeze_welcome_until_paid=? WHERE id=?
                """, created, sponsor, freeze, user);
        var items = new LinkedHashMap<String, Item>();
        var bindings = dayOneRules.lockActiveDayOneDefinitionBindings();
        for (var b : bindings) {
            var business = H3DayOneBusinessFactContract.forEventType(b.eventType());
            boolean supported = H3DayOnePageObservationContract.matches(b.producer(), b.eventType(), b.questCode(), b.userIdField())
                    || (business != null && business.matches(b.producer(), b.questCode(), b.userIdField()))
                    || learningBinding(b.producer(), b.userIdField(), b.eventType())
                    || (secondBatch && "invite_friend".equals(b.questCode()) && "REFERRAL".equals(b.producer())
                        && "inviter_user_id".equals(b.userIdField()) && REFERRAL_DAY.equals(b.eventType())
                        && currentInviterRewardAvailable(created));
            if (supported) {
                items.putIfAbsent(b.questCode(), new Item(b.questCode(), b.name(), "DAY_ONE", b.category(),
                        b.actionRoute(), BigDecimal.valueOf(b.rewardPoints()), b.eventType(),
                        names(readJson(b.nameTranslations(), "Day One translations"))));
            }
        }
        String rawHours = dayOneRules.lockConfigValue("growth.quest.day_one.eligibility_hours");
        int hours = rawHours == null || !rawHours.trim().matches("[0-9]{1,3}") ? 72 : Integer.parseInt(rawHours.trim());
        if (hours < 24 || hours > 720) hours = 72;
        var current = items.isEmpty() ? null : requireRhythm();
        var policy = items.isEmpty() ? null
                : DayOneTriRewardPolicy.normalizeStoredPolicy(dayOneRules.lockConfigValue("growth.quest.day_one.tri_reward"));
        insert(user, new Instance("DAY_ONE:" + UUID.randomUUID().toString().replace("-", ""), "DAY_ONE", "REGISTRATION",
                items.isEmpty() ? "EMPTY" : "SNAPSHOT", created, created.plusHours(hours), StorageTime.ZONE.getId(), null,
                null, current == null ? null : current.currentMonth(), current == null ? null : current.questBonusMultiplier(),
                null, 24, policy, List.copyOf(items.values()), null, null));
    }

    Instance byKey(long user, String key) {
        return db.query(SELECT + " AND instance_key=?", this::row, user, key).stream().findFirst().orElse(null);
    }

    Instance latest(long user, String kind) {
        return db.query(SELECT + " AND kind=? ORDER BY eligible_from DESC LIMIT 1", this::row, user, kind)
                .stream().findFirst().orElse(null);
    }

    Instance week(long user) {
        var previous = latest(user, "WEEK");
        Instant now = clock.instant();
        var at = LocalDateTime.ofInstant(now, StorageTime.ZONE);
        if (previous != null && previous.contains(at)) return previous;
        var policy = regions.read();
        var selection = regions.resolve(policy, "+84");
        LocalDate monday;
        LocalDateTime from;
        LocalDateTime until;
        String version = null;
        String zone;
        Header published;
        if (policy.effectiveFrom() == null || now.isBefore(policy.effectiveFrom())) {
            var legacy = BusinessCalendar.legacy();
            monday = legacy.dateAt(now).with(DayOfWeek.MONDAY);
            zone = legacy.zoneAt(now).getId();
            var open = weekRules.legacySnapshot(at);
            if (open.size() > 1) throw new BizException(409, "WEEKLY_LEGACY_WINDOW_OVERLAP");
            published = open.isEmpty() ? null : open.get(0);
            from = published == null ? legacy.storageStart(monday) : published.eligibleFrom();
            until = published == null ? legacy.storageStart(monday.plusWeeks(1)) : published.eligibleUntil();
        } else {
            zone = selection.zoneId();
            AccountWeeklyPeriod period;
            if (previous == null || previous.calendarVersion() == null) {
                var lastLegacy = weekRules.findPublished(policy.lastLegacyInstanceKey());
                if (lastLegacy == null || !policy.effectiveFrom().equals(AccountWeeklyPeriod.instant(lastLegacy.eligibleUntil()))) {
                    throw new BizException(409, "WEEKLY_ACTIVATION_HEADER_MISMATCH");
                }
                LocalDate priorMonday = lastLegacy.localWeekStart() != null ? lastLegacy.localWeekStart()
                        : BusinessCalendar.legacy().dateAtStorage(lastLegacy.eligibleFrom()).with(DayOfWeek.MONDAY);
                period = AccountWeeklyPeriod.successor(priorMonday, policy.effectiveFrom(), zone);
            } else {
                period = AccountWeeklyPeriod.successor(LocalDate.parse(previous.period()),
                        AccountWeeklyPeriod.instant(previous.until()), zone);
            }
            if (!now.isBefore(period.until())) period = AccountWeeklyPeriod.regular(now, zone);
            if (!period.contains(now) || period.from().isBefore(policy.effectiveFrom())
                    || (previous != null && period.storageFrom().isBefore(previous.until()))) {
                throw new BizException(409, "WEEKLY_PERIOD_SEQUENCE_CONFLICT");
            }
            monday = period.localWeekStart();
            from = period.storageFrom();
            until = period.storageUntil();
            version = AccountWeeklyPeriod.CALENDAR_VERSION;
            published = weekRules.regional(version, zone, monday, from, until);
            if (published == null) published = weekRules.template(version, zone, monday);
        }
        int month;
        BigDecimal bonus;
        BigDecimal phase;
        List<Item> items;
        if (published == null) {
            var current = requireRhythm();
            month = current.currentMonth();
            bonus = current.questBonusMultiplier();
            try {
                phase = OpsGrowthService.parseWeeklyPhaseMultiplier(
                        weekRules.activeWeeklyPhaseMultiplier(OpsGrowthService.weeklyPhaseMultiplierConfigKey(current.currentPhase())));
            } catch (IllegalArgumentException missing) {
                throw new BizException(409, "H3_WEEKLY_PHASE_MULTIPLIER_UNAVAILABLE");
            }
            var localized = readJson(config.activeValue("growth.content.localized").orElse(null), "weekly quest translations");
            items = weekRules.lockDefinitions().stream()
                    .filter(d -> weeklyBinding(d.producer(), d.userIdField(), d.eventType()))
                    .map(d -> new Item(d.questCode(), d.name(), d.layer(),
                    d.category(), d.actionRoute(), BigDecimal.valueOf(d.rewardPoints()), d.eventType(),
                    names(localized.path("mission").path(d.questCode())))).toList();
        } else {
            month = published.rhythmMonth();
            bonus = published.questBonusMultiplier();
            phase = published.weeklyPhaseMultiplier();
            items = db.query("""
                    SELECT i.quest_code,i.name,i.layer,i.category,i.action_route,i.reward_points,b.event_type,h.localized_content,
                           b.producer,b.user_id_field
                    FROM nx_growth_weekly_definition_item i
                    JOIN nx_growth_weekly_definition_binding b ON b.instance_key=i.instance_key AND b.source_mission_id=i.source_mission_id
                    JOIN nx_growth_weekly_definition h ON h.instance_key=i.instance_key
                    WHERE i.instance_key=?
                    ORDER BY i.ordinal,b.source_binding_id
                    """, (r, i) -> !weeklyBinding(r.getString(9), r.getString(10), r.getString(7)) ? null
                            : new Item(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getString(5), r.getBigDecimal(6), r.getString(7),
                    names(readJson(r.getString(8), "weekly quest translations").path("mission").path(r.getString(1)))),
                    published.instanceKey()).stream().filter(java.util.Objects::nonNull).toList();
        }
        var supported = new LinkedHashMap<String, Item>();
        for (Item item : items) {
            boolean eligible = switch (item.event()) {
                case PAGE_STORE -> "weekly_t2_browse_store".equals(item.code());
                case EXCHANGE -> "weekly_t2_nex_swap".equals(item.code())
                        && (published != null || availability.exchangeAvailableForMissionPublication());
                case GENESIS_MARKET -> "weekly_t2_genesis_browse".equals(item.code())
                        && (published != null || availability.genesisAvailableForMissionPublication());
                case REFERRAL_WEEK -> secondBatch && "weekly_t2_invite_friend".equals(item.code())
                        && (currentInviterRewardAvailable(at) || pendingInviterReward(user));
                case LEARNING -> true;
                case PURCHASE -> List.of("weekly_t1_buy_first_box", "weekly_t1_buy_additional_hw").contains(item.code());
                default -> false;
            };
            if (eligible) supported.putIfAbsent(item.code(), item);
        }
        var instance = new Instance("WEEK:" + UUID.randomUUID().toString().replace("-", ""), "WEEK", monday.toString(),
                supported.isEmpty() ? "EMPTY" : "SNAPSHOT", from, until, zone, version, selection.revision(),
                month, bonus, phase, null, null, List.copyOf(supported.values()), null, null);
        insert(user, instance);
        return instance;
    }

    private boolean currentInviterRewardAvailable(LocalDateTime at) {
        var policy = referralPolicy.robotRegistrationPolicy(at);
        return policy != null && policy.enabled() && policy.automatic() && policy.inviterUvt().signum() > 0;
    }

    private boolean pendingInviterReward(long sponsor) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_referral_reward r JOIN nx_robot_account a ON a.id=r.invited_id
                    WHERE r.leg='INVITER' AND r.uvt>0 AND r.status='WAITING' AND a.sponsor_id=? AND a.enabled=1)
                """, Boolean.class, sponsor));
    }

    private boolean weeklyBinding(String producer, String userField, String event) {
        return ("SYSTEM".equals(producer) && "user_id".equals(userField) && !LEARNING.equals(event))
                || learningBinding(producer, userField, event);
    }

    private boolean learningBinding(String producer, String userField, String event) {
        return secondBatch && "LEARNING".equals(producer) && "user_id".equals(userField) && LEARNING.equals(event);
    }

    private GrowthRhythmSnapshot requireRhythm() {
        var current = rhythm.snapshot();
        if (current == null || !current.reliable() || current.currentMonth() <= 0
                || current.questBonusMultiplier() == null || current.questBonusMultiplier().signum() <= 0) {
            throw new BizException(409, "H1_RHYTHM_UNAVAILABLE");
        }
        return current;
    }

    private void insert(long user, Instance instance) {
        try {
            db.update("""
                    INSERT INTO nx_robot_quest_instance(user_id,instance_key,kind,period_key,snapshot_status,
                        eligible_from,eligible_until,business_timezone,calendar_version,policy_version,rhythm_month,
                        bonus_multiplier,phase_multiplier,full_reward_hours,tri_reward,required_task_count,definition)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, user, instance.key(), instance.kind(), instance.period(), instance.status(), instance.from(),
                    instance.until(), instance.zone(), instance.calendarVersion(), instance.policyVersion(), instance.month(),
                    instance.bonus(), instance.phase(), instance.fullHours(), instance.triReward(),
                    instance.items().size(), json.writeValueAsString(instance.items()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Robot quest definition is unreadable", ex);
        }
    }

    private Instance row(ResultSet r, int index) throws SQLException {
        try {
            return new Instance(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getObject(5, LocalDateTime.class), r.getObject(6, LocalDateTime.class), r.getString(7), r.getString(8),
                    r.getObject(9, Long.class), r.getObject(10, Integer.class), r.getBigDecimal(11), r.getBigDecimal(12),
                    r.getObject(13, Integer.class), r.getString(14),
                    json.readValue(r.getString(15), new TypeReference<List<Item>>() {}),
                    r.getObject(16, LocalDateTime.class), r.getBigDecimal(17));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Stored robot quest definition is unreadable", ex);
        }
    }

    private JsonNode readJson(String raw, String purpose) {
        if (raw == null || raw.isBlank()) return json.createObjectNode();
        try {
            return json.readTree(raw);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Invalid " + purpose, ex);
        }
    }

    private Map<String, String> names(JsonNode values) {
        var names = new LinkedHashMap<String, String>();
        values.fields().forEachRemaining(entry -> {
            String name = entry.getValue().isTextual() ? entry.getValue().textValue() : entry.getValue().path("name").asText("");
            if (!name.isBlank()) names.put(entry.getKey(), name);
        });
        return names;
    }

    record Item(String code, String name, String layer, String category, String route, BigDecimal reward, String event,
                Map<String, String> names) {}
    record Instance(String key, String kind, String period, String status, LocalDateTime from, LocalDateTime until,
                    String zone, String calendarVersion, Long policyVersion, Integer month, BigDecimal bonus, BigDecimal phase,
                    Integer fullHours, String triReward, List<Item> items, LocalDateTime groupClaimedAt, BigDecimal groupReward) {
        boolean contains(LocalDateTime at) { return !at.isBefore(from) && at.isBefore(until); }
    }
}
