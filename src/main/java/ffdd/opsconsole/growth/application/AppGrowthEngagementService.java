package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.shared.i18n.AppDisplayText;

import ffdd.opsconsole.device.application.TestCloudActivationAdmission;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import ffdd.opsconsole.growth.facade.VoucherGrantFacade;
import ffdd.opsconsole.growth.facade.StreakPerkBusinessAvailabilityFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.growth.facade.VoucherGrantFacade.VoucherGrantCommand;
import ffdd.opsconsole.growth.facade.VoucherGrantFacade.VoucherGrantResult;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.Attribution;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.DailyMilestone;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.DayOneQuestState;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.DayOneSnapshot;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.DayOneSnapshotQuestState;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.EarningMilestone;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.EventReward;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.QuestReward;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.StreakState;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.StreakPowerUp;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper.VoucherClaimDefinition;
import ffdd.opsconsole.finance.application.EarningsReleaseService;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService.RecoveryResult;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService.RecoveryStatus;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** Real user claim/join/check-in/milestone commands for H3-H7. */
@Service
public class AppGrowthEngagementService {
    private final WeeklyQuestSnapshotService weeklySnapshots;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ZoneId H5_BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final ObjectReader VOUCHER_LIST_READER = new ObjectMapper().readerFor(List.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> VOUCHER_CLAIM_SURFACES = Set.of("home", "store", "me", "earn");
    private static final Set<String> SHARE_CHANNELS = Set.of(
            "telegram", "zalo", "whatsapp", "messenger", "sms", "x",
            "copy", "poster", "system", "code", "link");
    private static final Set<String> SHARE_SURFACES = Set.of(
            "team_hero", "poster_sheet", "share_sheet", "proof");

    /**
     * 连签增益里依赖业务的那些目标路径。
     *
     * <p>路径来自 {@code nx_streak_power_up.target_path} 的权威定义(见
     * 20260722_h_domain_closure.sql 的种子);此处只做「这条权益依赖哪个业务」的归类,
     * 不决定「那个业务现在开不开」——后者由 StreakPerkBusinessAvailabilityFacade 回答。</p>
     */
    private static final Set<String> STAKING_PERK_PATHS = Set.of("/wallet/staking");
    private static final Set<String> GENESIS_PERK_PATHS = Set.of("/market/genesis");

    private final AppGrowthEngagementMapper mapper;
    private final VoucherGrantFacade voucherGrantFacade;
    private final GrowthRhythmFacade growthRhythmFacade;
    private final TreasuryCoverageFacade coverageFacade;
    private final AdminIdempotencyService idempotencyService;
    private final AuditLogService auditLogService;
    private final EventOutboxService outboxService;
    private final EarningsReleaseService earningsReleaseService;

    private final AppGrowthWheelSandboxService sandboxService;
    private final QuestCompletionFactConsumer questFactConsumer;
    private final StreakPerkBusinessAvailabilityFacade streakPerkAvailability;

    /** The run-fenced projection is absent from production-only deployments.
     * Optional is constructor-resolved by Spring and avoids mutable field injection. */
    private final Optional<AppGrowthVoucherSandboxService> voucherSandboxService;
    private final Environment environment;
    private final Clock clock;
    private final H4EventEngine eventEngine;
    private final TestCloudActivationAdmission testCloudAdmission;
    private final VoucherRulesCache voucherRulesCache;

    /** Backward-compatible local construction; production Spring injection uses the business-zone clock. */
    public AppGrowthEngagementService(
            AppGrowthEngagementMapper mapper,
            VoucherGrantFacade voucherGrantFacade,
            GrowthRhythmFacade growthRhythmFacade,
            TreasuryCoverageFacade coverageFacade,
            AdminIdempotencyService idempotencyService,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            EarningsReleaseService earningsReleaseService,
            AppGrowthWheelSandboxService sandboxService,
            QuestCompletionFactConsumer questFactConsumer,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            Optional<AppGrowthVoucherSandboxService> voucherSandboxService,
            Environment environment, TestCloudActivationAdmission testCloudAdmission) {
        this(mapper, voucherGrantFacade, growthRhythmFacade, coverageFacade, idempotencyService,
                auditLogService, outboxService, earningsReleaseService, sandboxService, questFactConsumer,
                streakPerkAvailability, voucherSandboxService, environment,
                Clock.system(DateTimeFormatConfig.BUSINESS_ZONE), testCloudAdmission);
    }

    /** Legacy direct construction; Spring uses the complete constructor below. */
    public AppGrowthEngagementService(
            AppGrowthEngagementMapper mapper,
            VoucherGrantFacade voucherGrantFacade,
            GrowthRhythmFacade growthRhythmFacade,
            TreasuryCoverageFacade coverageFacade,
            AdminIdempotencyService idempotencyService,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            EarningsReleaseService earningsReleaseService,
            AppGrowthWheelSandboxService sandboxService,
            QuestCompletionFactConsumer questFactConsumer,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            Optional<AppGrowthVoucherSandboxService> voucherSandboxService,
            Environment environment,
            Clock clock, TestCloudActivationAdmission testCloudAdmission) {
        this(mapper, voucherGrantFacade, growthRhythmFacade, coverageFacade, idempotencyService, auditLogService, outboxService, earningsReleaseService, sandboxService, questFactConsumer, streakPerkAvailability, voucherSandboxService, environment, clock, null, testCloudAdmission);
    }

    /** Legacy direct construction; production also supplies the event engine. */
    public AppGrowthEngagementService(
            AppGrowthEngagementMapper mapper,
            VoucherGrantFacade voucherGrantFacade,
            GrowthRhythmFacade growthRhythmFacade,
            TreasuryCoverageFacade coverageFacade,
            AdminIdempotencyService idempotencyService,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            EarningsReleaseService earningsReleaseService,
            AppGrowthWheelSandboxService sandboxService,
            QuestCompletionFactConsumer questFactConsumer,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            Optional<AppGrowthVoucherSandboxService> voucherSandboxService,
            Environment environment,
            Clock clock,
            WeeklyQuestSnapshotService weeklySnapshots, TestCloudActivationAdmission testCloudAdmission) {
        this(mapper, voucherGrantFacade, growthRhythmFacade, coverageFacade, idempotencyService,
                auditLogService, outboxService, earningsReleaseService, sandboxService, questFactConsumer,
                streakPerkAvailability, voucherSandboxService, environment, clock, weeklySnapshots, null, testCloudAdmission,
                null);
    }

    @Autowired
    public AppGrowthEngagementService(
            AppGrowthEngagementMapper mapper,
            VoucherGrantFacade voucherGrantFacade,
            GrowthRhythmFacade growthRhythmFacade,
            TreasuryCoverageFacade coverageFacade,
            AdminIdempotencyService idempotencyService,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            EarningsReleaseService earningsReleaseService,
            AppGrowthWheelSandboxService sandboxService,
            QuestCompletionFactConsumer questFactConsumer,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            Optional<AppGrowthVoucherSandboxService> voucherSandboxService,
            Environment environment,
            Clock clock,
            WeeklyQuestSnapshotService weeklySnapshots,
            H4EventEngine eventEngine, TestCloudActivationAdmission testCloudAdmission,
            VoucherRulesCache voucherRulesCache) {
        this.mapper = mapper;
        this.voucherGrantFacade = voucherGrantFacade;
        this.growthRhythmFacade = growthRhythmFacade;
        this.coverageFacade = coverageFacade;
        this.idempotencyService = idempotencyService;
        this.auditLogService = auditLogService;
        this.outboxService = outboxService;
        this.earningsReleaseService = earningsReleaseService;
        this.sandboxService = sandboxService;
        this.questFactConsumer = questFactConsumer;
        this.streakPerkAvailability = streakPerkAvailability;
        this.voucherSandboxService = voucherSandboxService;
        this.environment = environment;
        this.clock = clock;
        this.weeklySnapshots = weeklySnapshots;
        this.eventEngine = eventEngine;
        this.testCloudAdmission = java.util.Objects.requireNonNull(testCloudAdmission);
        this.voucherRulesCache = voucherRulesCache;
    }

    public ApiResult<Map<String, Object>> questState(Long userId) {
        return questState(userId, "en");
    }

    public ApiResult<Map<String, Object>> questState(Long userId, String locale) {
        if (sandboxService != null) {
            if (sandboxService.enabled()) return sandboxService.questState(userId);
            if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
        }
        requireReadableUser(userId);
        ffdd.opsconsole.growth.mapper.WeeklyQuestSnapshotMapper.Header weekly = null;
        if (weeklySnapshots != null) {
            try { weekly = weeklySnapshots.current(userId); }
            catch (BizException failure) {
                if (!"H1_RHYTHM_UNAVAILABLE".equals(failure.getMessage())) throw failure;
            }
        }
        GrowthRhythmSnapshot rhythm = weekly == null ? growthRhythmFacade.snapshot() : null;
        boolean liveRhythmAvailable = rhythm != null && rhythm.reliable() && rhythm.currentMonth() > 0
                && rhythm.questBonusMultiplier() != null && rhythm.questBonusMultiplier().signum() > 0;
        DayOneSnapshot dayOneSnapshot = mapper.findLatestDayOneSnapshot(userId);
        boolean emptyDayOneSnapshot = dayOneSnapshot != null && "EMPTY".equals(dayOneSnapshot.snapshotStatus());
        boolean completeDayOneSnapshot = validDayOneSnapshot(dayOneSnapshot);
        // A persisted header is sufficient to read its own history even when the
        // current H1 dial is unavailable; weekly rows remain unavailable in that case.
        if (!liveRhythmAvailable && !completeDayOneSnapshot && weekly == null) {
            throw conflict("H1_RHYTHM_UNAVAILABLE");
        }
        String language = contentLocale(locale);
        Map<String, Object> promo = mapper.questPromoBanner();
        List<Map<String, Object>> liveRows = safeList(mapper.questState(userId, language));
        // `nx_user_mission` only records a mutable mission id/status.  A missing
        // immutable header therefore cannot prove the original name, route,
        // reward or window; never reconstruct a legacy Day One row from today's
        // live definition.  A valid (or individually verifiable damaged) header
        // supplies the only frozen Day One rows below.
        List<Map<String, Object>> rawQuests = new ArrayList<>(liveRows.stream()
                .filter(row -> !"DAY_ONE".equalsIgnoreCase(String.valueOf(row.get("layer")))).toList());
        if (weeklySnapshots != null && weekly == null) {
            rawQuests.removeIf(row -> String.valueOf(row.get("layer")).startsWith("WEEKLY_"));
        }
        // A market can close after a mission was published. Preserve completed
        // history, but stop advertising a pending Genesis action while closed.
        if (weekly == null && rawQuests.stream().anyMatch(row -> "weekly_t2_genesis_browse".equals(row.get("questCode"))
                && "PENDING".equals(row.get("status")))
                && !streakPerkAvailability.genesisAvailableForMissionPublication()) {
            rawQuests.removeIf(row -> "weekly_t2_genesis_browse".equals(row.get("questCode"))
                    && "PENDING".equals(row.get("status")));
        }
        // The exchange page and execution gate use the same canonical caps.
        // A paused definition projects unresolved instances as EXPIRED.
        // Withhold both unresolved states; earned and claimable history stays visible.
        if (weekly == null && rawQuests.stream().anyMatch(row -> "weekly_t2_nex_swap".equals(row.get("questCode"))
                && Set.of("PENDING", "EXPIRED").contains(String.valueOf(row.get("status"))))
                && !streakPerkAvailability.exchangeAvailableForMissionPublication()) {
            rawQuests.removeIf(row -> "weekly_t2_nex_swap".equals(row.get("questCode"))
                    && Set.of("PENDING", "EXPIRED").contains(String.valueOf(row.get("status"))));
        }
        if (weekly != null) {
            List<String> legacyCodes = weeklySnapshots.legacyProgressCodes(weekly,userId);
            rawQuests.removeIf(row -> String.valueOf(row.get("layer")).startsWith("WEEKLY_")
                    && !(legacyCodes.contains(String.valueOf(row.get("questCode")))
                    && Set.of("COMPLETED","CLAIMABLE","CLAIMED").contains(String.valueOf(row.get("status")))));
            rawQuests.addAll(weeklySnapshots.state(weekly, userId, language));
        }
        if (!liveRhythmAvailable && weekly == null) {
            rawQuests.removeIf(row -> !"DAY_ONE".equalsIgnoreCase(String.valueOf(row.get("layer"))));
        }
        String dayOneSnapshotStatus = "LEGACY_UNVERIFIED";
        Integer dayOneRequiredTaskCount = null;
        BigDecimal dayOneReward = BigDecimal.ZERO;
        if (emptyDayOneSnapshot) {
            dayOneSnapshotStatus = "EMPTY";
            dayOneRequiredTaskCount = 0;
        } else if (completeDayOneSnapshot) {
            List<Map<String, Object>> snapshotRows = safeList(
                    mapper.dayOneSnapshotState(userId, dayOneSnapshot.instanceId(), language));
            if (validDayOneSnapshotRows(dayOneSnapshot, snapshotRows)) {
                dayOneSnapshotStatus = "SNAPSHOT";
                dayOneRequiredTaskCount = dayOneSnapshot.requiredTaskCount();
                rawQuests.addAll(snapshotRows);
                dayOneReward = dayOneBaseReward(dayOneSnapshot, businessNow())
                        .multiply(positive(dayOneSnapshot.questBonusMultiplier()))
                        .setScale(6, RoundingMode.DOWN);
            } else if (!liveRhythmAvailable && weekly == null) {
                // Never label malformed members as a usable snapshot-only H1 fallback.
                throw conflict("H1_RHYTHM_UNAVAILABLE");
            } else {
                // A damaged header cannot authorize a claim, but individually
                // verifiable frozen rows remain useful historical evidence.
                rawQuests.addAll(verifiableDayOneSnapshotRows(dayOneSnapshot, snapshotRows));
            }
        }
        List<Map<String, Object>> quests = rawQuests.stream()
                .map(row -> {
                    Map<String, Object> quest = projectQuestRewardPolicy(row);
                    String requested = (String) quest.remove("requestedName");
                    String english = (String) quest.remove("englishName");
                    boolean vietnamese = "vi".equals(language);
                    String legacyName = !"zh".equals(language) && "DAY_ONE".equals(quest.get("layer"))
                            ? legacyDayOneName((String) quest.get("questCode"), (String) quest.get("name"), vietnamese)
                            : null;
                    String nameLocale = "und";
                    if (requested != null && (legacyName == null || !AppDisplayText.containsHan(requested))) {
                        quest.put("name", requested);
                        nameLocale = language;
                    } else if (english != null && (legacyName == null || !AppDisplayText.containsHan(english))) {
                        quest.put("name", english);
                        nameLocale = "en";
                    } else if (legacyName != null) {
                        // Old snapshots can have only the original operator title. Localize the response only.
                        quest.put("name", legacyName);
                        nameLocale = vietnamese ? "vi" : "en";
                    }
                    quest.put("nameLocale", nameLocale);
                    return quest;
                }).toList();
        projectWeeklyCredits(userId, quests);
        BigDecimal responseMultiplier = weekly != null ? weekly.effectiveQuestBonusMultiplier() : liveRhythmAvailable
                ? positiveOrOne(rhythm.questBonusMultiplier())
                : positive(dayOneSnapshot.questBonusMultiplier());
        int responseRhythmMonth = weekly != null ? weekly.rhythmMonth() : liveRhythmAvailable ? rhythm.currentMonth()
                : dayOneSnapshot.rhythmMonth();
        String stateSource = weekly != null ? "nx_mission + nx_user_mission + nx_growth_day_one_instance + nx_growth_weekly_definition + nx_growth_weekly_definition_item" : liveRhythmAvailable
                ? "nx_mission + nx_user_mission + nx_growth_day_one_instance + nx_growth_day_one_instance_item + nx_growth_promo_banner + H1 rhythm"
                : "nx_mission + nx_user_mission + nx_growth_day_one_instance + nx_growth_day_one_instance_item + day_one_snapshot_only";
        return ApiResult.ok(productionResponse(linked(
                "quests", quests,
                "dayOneRewardNex", dayOneReward, "dayOneRewardTierBasis", "CLAIM_TIME",
                "dayOneRequiredTaskCount", dayOneRequiredTaskCount,
                "dayOneSnapshotStatus", dayOneSnapshotStatus,
                "promoBanner", projectPromoBanner(promo),
                "questBonusMultiplier", responseMultiplier,
                "rhythmMonth", responseRhythmMonth,
                "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", "",
                "source", stateSource)));
    }

    private static String legacyDayOneName(String code, String name, boolean vietnamese) {
        return switch (code.toLowerCase(Locale.ROOT)) {
            case "visit_earn" -> "逛赚取".equals(name) ? (vietnamese ? "Mở trang Kiếm thưởng" : "Open Earn tab") : null;
            case "visit_store" -> "逛商城".equals(name) ? (vietnamese ? "Dạo cửa hàng" : "Browse the store") : null;
            case "setup_profile" -> "完善资料".equals(name) ? (vietnamese ? "Hoàn thiện hồ sơ" : "Set up your profile") : null;
            default -> null;
        };
    }

    Map<String, Object> projectPromoBanner(Map<String, Object> promo) {
        if (promo == null || promo.isEmpty()) return Map.of();
        Map<String, Object> projected = new LinkedHashMap<>(promo);
        String productType = promo.get("productType") == null ? "" : String.valueOf(promo.get("productType"));
        String targetDevice = promo.get("targetDevice") == null ? "" : String.valueOf(promo.get("targetDevice"));
        String target = targetDevice.toUpperCase(Locale.ROOT);
        boolean share = "SHARE".equalsIgnoreCase(productType)
                || (productType.isBlank() && (target.contains("CLOUD SHARE") || target.contains("CLOUD-SHARE")));
        if (share) projected.put("targetDaily", null);
        if (AppDisplayText.containsHan(targetDevice)) projected.put("targetDevice", share ? "Cloud Share" : "Device");
        return projected;
    }

    public ApiResult<Map<String, Object>> eventState(Long userId) {
        return eventState(userId, "en");
    }

    public ApiResult<Map<String, Object>> eventState(Long userId, String locale) {
        requireCanonicalEngagementRuntime();
        requireReadableUser(userId);
        List<Map<String, Object>> events = safeList(mapper.eventState(userId, contentLocale(locale)));
        if (eventEngine != null) events = eventEngine.project(userId, events, contentLocale(locale));
        long featuredOngoing = events.stream()
                .filter(row -> Boolean.TRUE.equals(row.get("featured"))
                        || row.get("featured") instanceof Number number && number.intValue() == 1)
                .filter(row -> "ongoing".equals(String.valueOf(row.get("state"))))
                .count();
        if (featuredOngoing > 1) {
            throw conflict("EVENT_FEATURED_UNIQUE_VIOLATION");
        }
        return ApiResult.ok(linked(
                "events", events,
                "serverTimeUtc", java.time.Instant.now().toString(),
                "source", "nx_event_quest + nx_user_event_quest"));
    }

    private String contentLocale(String locale) {
        return InterfaceLanguages.baseCode(locale);
    }

    public ApiResult<Map<String, Object>> pointState(Long userId) {
        if (sandboxService != null) {
            if (sandboxService.enabled()) return sandboxService.pointState(userId);
            if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
        }
        requireReadableUser(userId);
        LocalDate today = ffdd.opsconsole.shared.config.BusinessCalendar.growthTeam().dateAt(java.time.Instant.now());
        Map<String, Object> rawStreak = mapper.pointState(userId, today);
        Map<String, Object> streak = rawStreak == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(rawStreak);
        Object checkedInToday = streak.get("checkedInToday");
        streak.put("checkedInToday", checkedInToday instanceof Boolean value
                ? value
                : checkedInToday instanceof Number number && number.intValue() != 0);
        streak.putIfAbsent("lastCheckInDate", null);
        return ApiResult.ok(productionResponse(linked(
                "rewardAsset", "UVT",
                "serverDate", today.toString(),
                "nextResetAtUtc", ffdd.opsconsole.shared.config.BusinessCalendar.growthTeam().startOf(today.plusDays(1)).toString(),
                "streak", streak,
                "dailyMilestones", safeList(mapper.dailyMilestoneState(userId)),
                "earningMilestones", safeList(mapper.earningMilestoneState(userId)),
                "badgeAchievements", safeList(mapper.achievementState(userId)),
                "rules", safeList(mapper.checkInRuleState()),
                "powerUps", streakPowerUpsWithAvailability(userId),
                "topStreakers", safeList(mapper.topStreakers()),
                "source", "nx_user_streak + nx_daily_check_in + UVT wallet + milestone ledgers + nx_achievement")));
    }

    /**
     * 连签增益 + 业务可用性。
     *
     * <p>权益行本身来自 {@code nx_streak_power_up}(天数、目标路径、文案),这里只**附加**
     * 一个 {@code businessAvailable}:该权益指向的业务当前是否对客可用。App 据此在业务
     * 停用时不再给「激活」入口,PC 据此标停用态 —— 两端读同一份事实。</p>
     *
     * <p>只有指向受管业务的权益才带这个字段(其余为 null = 不适用),避免把「没有业务依赖」
     * 与「业务停了」混成一件事。</p>
     */
    private List<Map<String, Object>> streakPowerUpsWithAvailability(Long userId) {
        return withPowerUpAvailability(safeList(mapper.streakPowerUpState(userId)));
    }

    List<Map<String, Object>> withPowerUpAvailability(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return rows;
        // 只在真的存在受管权益时才去读市场态,避免每次签到页都多打两枪无关查询。
        boolean needsStaking = rows.stream()
                .anyMatch(row -> STAKING_PERK_PATHS.contains(String.valueOf(row.get("targetPath"))));
        boolean needsGenesis = rows.stream()
                .anyMatch(row -> GENESIS_PERK_PATHS.contains(String.valueOf(row.get("targetPath"))));
        Boolean staking = needsStaking ? streakPerkAvailability.stakingAvailable() : null;
        Boolean genesis = needsGenesis ? streakPerkAvailability.genesisPrimaryAvailable() : null;
        List<Map<String, Object>> enriched = new java.util.ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> next = new LinkedHashMap<>(row);
            String path = String.valueOf(row.get("targetPath"));
            Boolean available = "CHECKIN_MULTIPLIER".equals(row.get("effectType")) ? Boolean.TRUE
                    : STAKING_PERK_PATHS.contains(path) ? staking
                    : GENESIS_PERK_PATHS.contains(path) ? genesis : null;
            next.put("businessAvailable", available);
            enriched.add(next);
        }
        return enriched;
    }

    public ApiResult<Map<String, Object>> voucherState(Long userId) {
        return voucherState(userId, null);
    }

    public ApiResult<Map<String, Object>> voucherState(Long userId, String requestedRunId) {
        if (voucherSandboxService.isPresent()) {
            if (voucherSandboxService.get().enabled()) return voucherSandboxService.get().voucherState(userId, requestedRunId);
            if (voucherSandboxService.get().unknownProfile()) {
                throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
            }
        }
        requireCanonicalEngagementRuntime();
        requireReadableUser(userId);
        Attribution attribution = attribution(userId);
        long nowMillis = System.currentTimeMillis();
        List<Map<String, Object>> rows = safeList(voucherRulesCache == null
                ? mapper.voucherState(userId, nowMillis)
                : voucherRulesCache.state(userId, nowMillis));
        return voucherStateForRows(rows, attribution.accountAgeMonths() == 0, nowMillis);
    }

    public ApiResult<Map<String, Object>> voucherStateForRows(List<Map<String, Object>> rows, boolean newcomer, long nowMillis) {
        List<Map<String, Object>> vouchers = rows.stream().map(row -> {
            Map<String, Object> item = new LinkedHashMap<>(row);
            item.put("applicableSkus", voucherStringList(row.get("applicableSkus")));
            List<String> claimSurfaces = voucherStringList(row.get("claimSurfaces"));
            if (!VOUCHER_CLAIM_SURFACES.containsAll(claimSurfaces)) {
                throw new BizException(503, "VOUCHER_CONFIGURATION_INVALID");
            }
            item.put("claimSurfaces", claimSurfaces);
            boolean audienceEligible = !"new".equalsIgnoreCase(String.valueOf(row.get("audience")))
                    || newcomer;
            String grantStatus = String.valueOf(row.getOrDefault("grantStatus", "UNCLAIMED")).toUpperCase(Locale.ROOT);
            long endAt = row.get("endAt") instanceof Number number ? number.longValue() : 0L;
            if ("AVAILABLE".equals(grantStatus) && endAt > 0 && endAt < nowMillis) {
                grantStatus = "EXPIRED";
            }
            boolean definitionOpen = !truthy(row.get("definitionDeleted"))
                    && "active".equalsIgnoreCase(String.valueOf(row.get("definitionStatus")));
            long issuanceLimit = numberValue(item.remove("issuanceLimit"));
            long issuedCount = numberValue(item.remove("issuedCount"));
            boolean wheelOnly = truthy(item.remove("wheelOnly"));
            boolean ordinaryClaimCandidate = truthy(item.remove("ordinaryClaimCandidate"));
            boolean claimable = audienceEligible && definitionOpen
                    && ("UNCLAIMED".equals(grantStatus) || ordinaryClaimCandidate)
                    && !wheelOnly && (issuanceLimit == 0L || issuedCount < issuanceLimit);
            if (claimable && ordinaryClaimCandidate) {
                grantStatus = "UNCLAIMED";
                item.put("grantId", null);
                item.put("usedOrderNo", null);
            }
            long lastSeenAt = numberValue(row.get("popupLastSeenAt"));
            long delayMs = boundedCadence(row, "popupDelayMs", 1300L, 0L, 60_000L);
            long cooldownHours = boundedCadence(row, "popupCooldownHours", 24L, 0L, 720L);
            long maxPerSession = boundedCadence(row, "popupMaxPerSession", 1L, 1L, 10L);
            long nextEligibleAt = lastSeenAt > 0 ? safeNextEligibleAt(lastSeenAt, cooldownHours) : 0L;
            boolean cadenceEnabled = truthy(row.get("popupCadenceEnabled"));
            item.put("popupDelayMs", delayMs);
            item.put("popupCooldownHours", cooldownHours);
            item.put("popupMaxPerSession", maxPerSession);
            item.put("grantStatus", grantStatus);
            item.put("claimable", claimable);
            item.put("audienceEligible", audienceEligible);
            item.put("nextEligibleAt", nextEligibleAt);
            item.put("popupEligible", cadenceEnabled && truthy(row.get("popupEnabled"))
                    && claimable
                    && (nextEligibleAt == 0L || nextEligibleAt <= nowMillis));
            return item;
        }).toList();
        return ApiResult.ok(linked("vouchers", vouchers, "source", "nx_growth_voucher + nx_growth_voucher_grant",
                "serverCanonical", true,
                "provenance", linked("source", "nx_growth_voucher", "sourceEnvironment", "PRODUCTION", "runId", "")));
    }

    @Transactional
    public ApiResult<Map<String, Object>> markVoucherPopupSeen(Long userId, String voucherId) {
        return markVoucherPopupSeen(userId, voucherId, null);
    }

    @Transactional
    public ApiResult<Map<String, Object>> markVoucherPopupSeen(
            Long userId, String voucherId, String requestedRunId) {
        if (voucherSandboxService.isPresent()) {
            if (voucherSandboxService.get().enabled()) {
                return voucherSandboxService.get().markVoucherPopupSeen(userId, voucherId, requestedRunId);
            }
            if (voucherSandboxService.get().unknownProfile()) {
                throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
            }
        }
        requireUser(userId);
        String code = reference(voucherId, "VOUCHER_ID_REQUIRED");
        if (mapper.markVoucherPopupSeen(userId, code, System.currentTimeMillis()) != 1) {
            return ApiResult.fail(409, "VOUCHER_POPUP_STATE_CONFLICT");
        }
        return voucherState(userId, requestedRunId);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> claimQuest(
            Long userId, String questCode, String requestedInstanceKey, String idempotencyKey) {
        if (sandboxService != null) {
            if (sandboxService.enabled()) return sandboxService.claimQuest(userId, questCode, idempotencyKey);
            if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
        }
        requireUser(userId);
        String code = reference(questCode, "QUEST_CODE_REQUIRED");
        String instanceKey = reference(requestedInstanceKey, "QUEST_INSTANCE_KEY_REQUIRED");
        return executeOnce("QUEST_CLAIM", userId, idempotencyKey, code + "|" + instanceKey, () -> {
            if (instanceKey.startsWith("DAY_ONE:")) {
                return claimDayOneSnapshot(userId, code, instanceKey);
            }
            var weekly = weeklySnapshots == null ? null : weeklySnapshots.current(userId);
            if (weekly != null && !weekly.instanceKey().equals(instanceKey)) return ApiResult.fail(409, "QUEST_EXPIRED");
            var frozenReward = weekly == null ? null : weeklySnapshots.lockReward(weekly, code, userId);
            QuestReward reward = weekly == null ? mapper.lockClaimableQuest(userId, code, instanceKey)
                    : frozenReward == null ? null : new QuestReward(frozenReward.missionId(), frozenReward.questCode(),
                            frozenReward.layer(), frozenReward.rewardNex(), weekly.instanceKey(), null, 0L, 0L);
            if (reward == null && weekly != null && weeklySnapshots.legacyClaimEligible(weekly,userId,code)) {
                // Deployment compatibility only: retain the old verified fact/CAS contract for pre-snapshot progress.
                reward = mapper.lockClaimableQuest(userId,code,instanceKey);
            }
            if (reward == null) return ApiResult.fail(409,
                    claimFailure(mapper.lockQuestClaimState(userId, code, instanceKey)));
            if (!instanceKey.equals(reward.instanceKey())) throw conflict("QUEST_INSTANCE_MISMATCH");
            boolean dayOne = "DAY_ONE".equalsIgnoreCase(reward.layer());
            // The SQL is keyed by the requested instance. This guard also keeps a
            // malformed legacy mapper result from reopening the retired live group path.
            if (dayOne) return ApiResult.fail(409, "DAY_ONE_SNAPSHOT_UNAVAILABLE");
            if (mapper.claimQuest(userId, reward.missionId(), reward.instanceKey()) != 1) {
                throw conflict("QUEST_CLAIM_CONFLICT");
            }
            GrowthRhythmSnapshot rhythm = weekly == null ? growthRhythmFacade.snapshot() : null;
            if (weekly == null && (rhythm == null || rhythm.currentMonth() <= 0)) throw conflict("H1_RHYTHM_UNAVAILABLE");
            BigDecimal multiplier = weekly == null ? positiveOrOne(rhythm.questBonusMultiplier()) : weekly.effectiveQuestBonusMultiplier();
            BigDecimal baseReward = reward.rewardNex();
            BigDecimal amount = positive(baseReward).multiply(multiplier)
                    .setScale(6, RoundingMode.DOWN);
            creditNex(userId, questRewardBizNo(userId, code, reward.instanceKey()),
                    "QUEST_REWARD", amount, "H3 quest claim");
            Map<String, Object> detail = linked(
                    "layer", reward.layer(), "rewardNex", amount, "multiplier", multiplier,
                    "rhythmMonth", weekly == null ? rhythm.currentMonth() : weekly.rhythmMonth(), "instanceKey", reward.instanceKey());
            audit("H3_QUEST_CLAIMED", "USER_MISSION", code, code, userId, detail);
            publish("MISSION", code, "quest.claimed", userId, attribution(userId), detail);
            return ApiResult.ok(linked("questId", code, "rewardNex", amount, "status", "CLAIMED",
                    "instanceKey", reward.instanceKey(),
                    "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", ""));
        });
    }

    private String claimFailure(AppGrowthEngagementMapper.QuestClaimState state) {
        if (state == null) return "QUEST_INSTANCE_NOT_FOUND";
        if ("CLAIMED".equalsIgnoreCase(state.missionStatus())) return "QUEST_ALREADY_CLAIMED";
        if (state.definitionStatus() == null || state.definitionStatus() != 1) return "QUEST_DEFINITION_INACTIVE";
        if (state.expired() != null && state.expired() == 1) return "QUEST_EXPIRED";
        return "QUEST_NOT_COMPLETED";
    }

    private void projectWeeklyCredits(Long userId, List<Map<String, Object>> quests) {
        Map<String, List<Map<String, Object>>> claimed = new LinkedHashMap<>();
        Set<String> bizNos = new LinkedHashSet<>();
        String accountWeekSeparator = ":" + userId + ":WEEK:";
        for (Map<String, Object> quest : quests) {
            Object layer = quest.get("layer");
            if (("WEEKLY_T1".equals(layer) || "WEEKLY_T2".equals(layer))
                    && "CLAIMED".equals(quest.get("status"))
                    && quest.get("questCode") instanceof String code && StringUtils.hasText(code)
                    && quest.get("instanceKey") instanceof String instanceKey && instanceKey.startsWith("WEEK:")) {
                String bizNo = questRewardBizNo(userId, code, instanceKey);
                bizNos.add(bizNo);
                String lookupKey = weeklyCreditLookupKey(bizNo, accountWeekSeparator);
                claimed.computeIfAbsent(lookupKey, key -> new ArrayList<>()).add(quest);
            }
        }
        if (bizNos.isEmpty()) return;
        for (var credit : mapper.weeklyQuestCredits(userId, List.copyOf(bizNos))) {
            var matchingQuests = claimed.get(weeklyCreditLookupKey(credit.bizNo(), accountWeekSeparator));
            if (matchingQuests != null) {
                String amount = credit.amount().setScale(6, RoundingMode.UNNECESSARY).toPlainString();
                matchingQuests.forEach(quest -> quest.put("creditedRewardNex", amount));
            }
        }
    }

    /** Older claims write the request's ASCII quest code after a case-insensitive mission lookup. */
    private static String weeklyCreditLookupKey(String bizNo, String accountWeekSeparator) {
        String prefix = "QUEST:";
        int accountStart = bizNo.lastIndexOf(accountWeekSeparator);
        if (!bizNo.startsWith(prefix) || accountStart <= prefix.length()) return bizNo;
        String code = bizNo.substring(prefix.length(), accountStart);
        return code.matches("[A-Za-z0-9._:-]+")
                ? prefix + code.toLowerCase(Locale.ROOT) + bizNo.substring(accountStart)
                : bizNo;
    }

    private static String questRewardBizNo(Long userId, String code, String instanceKey) {
        return "QUEST:" + code + ":" + userId + ":" + instanceKey;
    }

    /**
     * Claims only members and rewards recorded at registration. Current mission
     * definitions and the live H1 dial intentionally cannot revise this path.
     */
    private ApiResult<Map<String, Object>> claimDayOneSnapshot(Long userId, String code, String instanceKey) {
        DayOneSnapshot snapshot = mapper.lockDayOneSnapshot(userId, instanceKey);
        if (snapshot == null) return ApiResult.fail(409, "DAY_ONE_SNAPSHOT_UNAVAILABLE");
        if ("EMPTY".equals(snapshot.snapshotStatus())) return ApiResult.fail(409, "DAY_ONE_EMPTY_INSTANCE");
        if (!validDayOneSnapshot(snapshot)) return ApiResult.fail(409, "DAY_ONE_SNAPSHOT_UNAVAILABLE");
        LocalDateTime now = businessNow();
        if (snapshot.eligibleUntil() == null || !now.isBefore(snapshot.eligibleUntil())) {
            return ApiResult.fail(409, "QUEST_EXPIRED");
        }
        List<DayOneSnapshotQuestState> group = Optional.ofNullable(
                mapper.lockDayOneSnapshotGroup(userId, snapshot.instanceId(), instanceKey)).orElseGet(List::of);
        if (!validDayOneSnapshotMemberSet(snapshot, group)) {
            return ApiResult.fail(409, "DAY_ONE_GROUP_NOT_CLAIMABLE");
        }
        if (group.stream().noneMatch(row -> code.equals(row.questCode()))) {
            return ApiResult.fail(409, "DAY_ONE_SNAPSHOT_MEMBER_NOT_FOUND");
        }
        if (mapper.claimDayOneSnapshotGroup(userId, snapshot.instanceId(), instanceKey) != snapshot.requiredTaskCount()) {
            throw conflict("QUEST_CLAIM_CONFLICT");
        }
        BigDecimal multiplier = positive(snapshot.questBonusMultiplier());
        BigDecimal amount = positive(dayOneBaseReward(snapshot, now)).multiply(multiplier)
                .setScale(6, RoundingMode.DOWN);
        creditNex(userId, "QUEST:DAY_ONE:" + userId + ":" + instanceKey,
                "QUEST_REWARD", amount, "H3 quest claim");
        Map<String, Object> detail = linked(
                "layer", "DAY_ONE", "rewardNex", amount, "multiplier", multiplier,
                "rhythmMonth", snapshot.rhythmMonth(), "instanceKey", instanceKey,
                "requiredTaskCount", snapshot.requiredTaskCount(), "rewardTierBasis", "CLAIM_TIME");
        audit("H3_QUEST_CLAIMED", "USER_MISSION", code, code, userId, detail);
        publish("MISSION", code, "quest.claimed", userId, attribution(userId), detail);
        return ApiResult.ok(linked("questId", code, "rewardNex", amount, "status", "CLAIMED",
                "rewardTierBasis", "CLAIM_TIME", "instanceKey", instanceKey,
                "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", ""));
    }

    private boolean validDayOneSnapshotRows(DayOneSnapshot snapshot, List<Map<String, Object>> rows) {
        if (rows.size() != snapshot.requiredTaskCount()) return false;
        Set<String> codes = new java.util.HashSet<>();
        for (Map<String, Object> row : rows) {
            if (row == null || !(row.get("questCode") instanceof String code) || !StringUtils.hasText(code)
                    || !(row.get("instanceKey") instanceof String instanceKey)
                    || !snapshot.instanceKey().equals(instanceKey) || !codes.add(code)) {
                return false;
            }
        }
        return codes.size() == snapshot.requiredTaskCount();
    }

    private List<Map<String, Object>> verifiableDayOneSnapshotRows(
            DayOneSnapshot snapshot, List<Map<String, Object>> rows) {
        Map<String, Long> matchingCodeCounts = rows.stream()
                .filter(row -> snapshotRowHasMatchingKey(snapshot, row))
                .map(row -> (String) row.get("questCode"))
                .collect(java.util.stream.Collectors.groupingBy(code -> code, java.util.stream.Collectors.counting()));
        return rows.stream()
                .filter(row -> snapshotRowHasMatchingKey(snapshot, row))
                // Do not choose an arbitrary member if corrupted storage returned duplicates.
                .filter(row -> matchingCodeCounts.getOrDefault(row.get("questCode"), 0L) == 1L)
                .toList();
    }

    private boolean snapshotRowHasMatchingKey(DayOneSnapshot snapshot, Map<String, Object> row) {
        return row != null && row.get("questCode") instanceof String code && StringUtils.hasText(code)
                && row.get("instanceKey") instanceof String instanceKey
                && snapshot.instanceKey().equals(instanceKey);
    }

    private boolean validDayOneSnapshotMemberSet(
            DayOneSnapshot snapshot, List<DayOneSnapshotQuestState> group) {
        if (group.size() != snapshot.requiredTaskCount()) return false;
        Set<String> codes = new java.util.HashSet<>();
        for (DayOneSnapshotQuestState row : group) {
            if (row == null || !StringUtils.hasText(row.questCode()) || !codes.add(row.questCode())
                    || !Set.of("COMPLETED", "CLAIMABLE").contains(row.missionStatus())) {
                return false;
            }
        }
        return codes.size() == snapshot.requiredTaskCount();
    }

    private boolean validDayOneSnapshot(DayOneSnapshot snapshot) {
        return snapshot != null && "SNAPSHOT".equals(snapshot.snapshotStatus())
                && snapshot.instanceId() != null && snapshot.instanceId() > 0
                && StringUtils.hasText(snapshot.instanceKey())
                && snapshot.requiredTaskCount() != null && snapshot.requiredTaskCount() > 0
                && snapshot.enteredAt() != null && snapshot.eligibleUntil() != null
                && snapshot.eligibilityHours() != null && snapshot.fullRewardHours() != null
                && snapshot.eligibilityHours() >= snapshot.fullRewardHours()
                && snapshot.fullRewardHours() > 0 && snapshot.eligibleUntil().isAfter(snapshot.enteredAt())
                && snapshot.questBonusMultiplier() != null && snapshot.questBonusMultiplier().signum() > 0
                && snapshot.rhythmMonth() != null && snapshot.rhythmMonth() > 0;
    }

    private LocalDateTime businessNow() {
        return LocalDateTime.ofInstant(clock.instant(), DateTimeFormatConfig.BUSINESS_ZONE);
    }

    private BigDecimal dayOneBaseReward(DayOneSnapshot snapshot, LocalDateTime now) {
        long accountAgeHours = Math.max(0L, java.time.Duration.between(snapshot.enteredAt(), now).toHours());
        return DayOneTriRewardPolicy.effectiveDayOneReward(snapshot.triReward(), accountAgeHours,
                snapshot.eligibilityHours(), snapshot.fullRewardHours());
    }

    private Map<String, Object> projectQuestRewardPolicy(Map<String, Object> source) {
        Map<String, Object> projected = new LinkedHashMap<>(source);
        if ("DAY_ONE".equalsIgnoreCase(String.valueOf(source.get("layer")))) {
            projected.put("rewardNex", BigDecimal.ZERO);
        }
        projected.remove("triReward");
        projected.remove("accountAgeHours");
        projected.remove("eligibilityHours");
        return projected;
    }

    private long numberValue(Object value, long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    /** Records a successful client share as a server-owned H3 fact. */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> recordShareEvent(
            Long userId, ShareEventRequest request, String idempotencyKey) {
        var share = normalizeShare(request);
        String eventId = share.eventId();
        String channel = share.channel();
        String surface = share.surface();
        String sourceEnvironment = share.sourceEnvironment();
        String runId = share.runId();
        if (sandboxService != null) {
            if (sandboxService.enabled()) {
                if (!"SANDBOX".equals(sourceEnvironment) || !validRunId(runId)) {
                    throw new BizException(409, "SHARE_EVENT_SCOPE_MISMATCH");
                }
                return sandboxService.recordShareEvent(userId, runId, eventId, channel, surface,
                        reference(idempotencyKey, "SHARE_IDEMPOTENCY_KEY_REQUIRED"));
            }
            if (sandboxService.unknownProfile()) {
                throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
            }
        }
        requireUser(userId);
        if (!"PRODUCTION".equals(sourceEnvironment) || !runId.isEmpty()) {
            throw new BizException(409, "SHARE_EVENT_SCOPE_MISMATCH");
        }
        if (questFactConsumer == null) throw new BizException(503, "SHARE_EVENT_UNAVAILABLE");
        String key = reference(idempotencyKey, "SHARE_IDEMPOTENCY_KEY_REQUIRED");
        String requestHash = eventId + "|" + channel + "|" + surface + "|PRODUCTION|";
        return executeOnce("SHARE_EVENT:PRODUCTION", userId, key, requestHash, () -> {
            QuestCompletionFactConsumer.CompletionResult completion = questFactConsumer.consume(
                    new QuestCompletionFactConsumer.QuestCompletionCommand(
                            "SHARE", eventId, userId, "invite_friend"));
            Map<String, Object> detail = linked(
                    "eventId", eventId, "channel", channel, "surface", surface,
                    "questCode", completion.questCode(), "replay", completion.replay());
            if (!completion.replay()) {
                audit("H3_SHARE_EVENT_RECORDED", "SHARE_EVENT", eventId,
                        "SHARE:" + eventId, userId, detail);
                publish("REFERRAL", eventId, "referral.invite_sent", userId, attribution(userId), detail);
            }
            return ApiResult.ok(productionResponse(linked(
                    "eventId", eventId, "questCode", completion.questCode(),
                    "status", completion.status(), "replay", completion.replay(),
                    "source", "nx_growth_quest_completion_fact")));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> joinEvent(Long userId, String eventCode, String idempotencyKey) {
        requireCanonicalEngagementRuntime();
        String code = reference(eventCode, "EVENT_CODE_REQUIRED");
        if (eventEngine != null && eventEngine.managed(code)) return executeOnce("EVENT_JOIN", userId, idempotencyKey, code,
                () -> eventEngine.join(userId, code));
        requireUser(userId);
        return executeOnce("EVENT_JOIN", userId, idempotencyKey, code, () -> {
            EventReward event = mapper.lockOpenEvent(code);
            if (event == null) return ApiResult.fail(409, "EVENT_NOT_OPEN");
            if (mapper.joinEvent(userId, event) != 1) return ApiResult.fail(409, "EVENT_ALREADY_JOINED");
            Map<String, Object> detail = linked("campaignId", code);
            audit("H4_EVENT_JOINED", "USER_EVENT_QUEST", code, code, userId, detail);
            publish("EVENT_QUEST", code, "event.joined", userId, attribution(userId), detail);
            return ApiResult.ok(linked("eventId", code, "status", "JOINED"));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> claimEvent(Long userId, String eventCode, String idempotencyKey) {
        testCloudAdmission.lock();
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        String code = reference(eventCode, "EVENT_CODE_REQUIRED");
        if (eventEngine != null && eventEngine.managed(code)) return eventEngine.claim(userId, code, idempotencyKey);
        return executeOnce("EVENT_CLAIM", userId, idempotencyKey, code, () -> {
            EventReward reward = mapper.lockClaimableEvent(userId, code);
            if (reward == null) return ApiResult.fail(409, "EVENT_NOT_CLAIMABLE");
            if (mapper.claimEvent(userId, code) != 1) throw conflict("EVENT_CLAIM_CONFLICT");
            String rewardType = reward.normalizedRewardType();
            BigDecimal amount = reward.rewardAmount() == null ? BigDecimal.ZERO : reward.rewardAmount();
            if ("UVT".equals(rewardType)) {
                amount = positive(amount);
                creditNex(userId, "EVENT:" + code + ":" + userId, "EVENT_REWARD", amount, "H4 event reward");
            } else if ("USDT".equals(rewardType)) {
                amount = positive(amount);
                creditUsdt(userId, "EVENT:" + code + ":" + userId, "EVENT_REWARD", amount, "H4 event reward");
            } else if ("BADGE".equals(rewardType) && StringUtils.hasText(reward.badgeCode())) {
                grantBadge(userId, reward.badgeCode(), "EVENT_BADGE_GRANT_CONFLICT");
            } else {
                throw conflict("REWARD_TYPE_UNSUPPORTED");
            }
            Map<String, Object> detail = linked(
                    "campaignId", code, "rewardType", rewardType, "rewardAmount", amount,
                    "badgeCode", "BADGE".equals(rewardType) ? reward.badgeCode() : "NONE");
            audit("H4_EVENT_CLAIMED", "USER_EVENT_QUEST", code, code, userId, detail);
            publish("EVENT_QUEST", code, "event.claimed", userId, attribution(userId), detail);
            return ApiResult.ok(linked(
                    "eventId", code, "rewardType", rewardType, "rewardAmount", amount,
                    "badgeCode", "BADGE".equals(rewardType) ? reward.badgeCode() : null));
        });
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> eventCommandReceipt(
            Long userId, String eventCode, String operation, String idempotencyKey) {
        requireCanonicalEngagementRuntime();
        String code = reference(eventCode, "EVENT_CODE_REQUIRED");
        String scope = switch (operation) {
            case "join" -> "APP:EVENT_JOIN:USER:" + userId;
            case "claim" -> "APP:EVENT_CLAIM:USER:" + userId;
            case "reminder" -> H4EventEngine.reminderCommandScope(userId);
            default -> throw new BizException(422, "EVENT_COMMAND_OPERATION_UNSUPPORTED");
        };
        String requestHash = "reminder".equals(operation) ? code : sha256(code);
        var receipt = idempotencyService.recoveryResult(scope, idempotencyKey, requestHash, JsonNode.class);
        if ("claim".equals(operation)) {
            receipt = eventClaimReceipt(userId, code, idempotencyKey, receipt);
        }
        return switch (receipt.status()) {
            case NOT_FOUND -> ApiResult.fail(404, "EVENT_COMMAND_NOT_FOUND", Map.of("status", "NOT_FOUND"));
            case PROCESSING -> ApiResult.ok(Map.of("status", "PROCESSING"));
            case FAILED -> failedEventCommand(receipt.response());
            case SUCCEEDED -> projectEventCommand(code, receipt.response());
            default -> ApiResult.ok(Map.of("status", "UNKNOWN"));
        };
    }

    private RecoveryResult<JsonNode> eventClaimReceipt(Long userId, String eventCode, String key,
            RecoveryResult<JsonNode> legacy) {
        // A rule may have been added since the original claim. Recover either write scope.
        var managed = idempotencyService.recoveryResult("H4_EVENT:" + userId + ":" + eventCode,
                key, eventCode, JsonNode.class);
        if (legacy.status() == RecoveryStatus.NOT_FOUND) return managed;
        if (managed.status() == RecoveryStatus.NOT_FOUND || managed.status() == RecoveryStatus.MISMATCH) return legacy;
        if (legacy.status() == RecoveryStatus.MISMATCH) return managed;
        return new RecoveryResult<>(RecoveryStatus.UNKNOWN, null);
    }

    private ApiResult<Map<String, Object>> projectEventCommand(String eventCode, JsonNode saved) {
        JsonNode code = saved.path("code");
        if (!code.isIntegralNumber() || !code.canConvertToInt()) {
            return ApiResult.ok(Map.of("status", "UNKNOWN"));
        }
        int savedCode = code.intValue();
        if (savedCode != 0) return failedEventCommand(savedCode, saved.path("message").textValue());
        JsonNode result = saved.path("data");
        if (!eventCode.equals(result.path("eventId").textValue())) {
            return ApiResult.ok(Map.of("status", "UNKNOWN"));
        }
        return ApiResult.ok(Map.of("status", "SUCCEEDED", "result", result));
    }

    private ApiResult<Map<String, Object>> failedEventCommand(JsonNode saved) {
        JsonNode code = saved == null ? null : saved.get("code");
        if (code == null || !code.isIntegralNumber() || !code.canConvertToInt()
                || code.intValue() < 400 || code.intValue() >= 500) {
            return failedEventCommand(500, null);
        }
        return failedEventCommand(code.intValue(), saved.path("message").textValue());
    }

    private ApiResult<Map<String, Object>> failedEventCommand(int code, String reason) {
        int status = code >= 400 && code <= 599 ? code : 500;
        String message = reason != null && reason.matches("[A-Z][A-Z0-9_]{0,127}")
                ? reason : "EVENT_COMMAND_FAILED";
        return ApiResult.ok(Map.of("status", "FAILED", "error", Map.of("code", status, "message", message)));
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> checkIn(Long userId, String idempotencyKey) {
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        LocalDate today = ffdd.opsconsole.shared.config.BusinessCalendar.growthTeam().dateAt(java.time.Instant.now());
        return executeOnce("DAILY_CHECK_IN", userId, idempotencyKey, today, () -> {
            Long missionId = mapper.dailyMissionId();
            if (missionId == null) throw conflict("DAILY_MISSION_NOT_CONFIGURED");
            mapper.ensureUserStreak(userId);
            StreakState before = mapper.lockStreak(userId);
            if (before == null) throw conflict("USER_STREAK_UNAVAILABLE");
            int streak = today.minusDays(1).equals(before.lastCheckInDate())
                    ? Math.max(0, before.currentStreak()) + 1 : 1;
            if (today.equals(before.lastCheckInDate())) return ApiResult.fail(409, "DAILY_ALREADY_CLAIMED");
            int base = positiveInt(mapper.checkInRule("baseline"), 1);
            BigDecimal multiplier = drawLuckyMultiplier();
            int luckyReward = BigDecimal.valueOf(base).multiply(multiplier)
                    .setScale(0, RoundingMode.DOWN).intValueExact();
            int streakBonus = streak % 7 == 0 ? positiveInt(mapper.checkInRule("bonus7"), 5) : 0;
            if (streak == 1 && before.lastCheckInDate() != null) mapper.expireCheckInBoost(userId);
            BigDecimal powerUpMultiplier = mapper.activeCheckInMultiplier(userId);
            int reward = BigDecimal.valueOf(Math.addExact(luckyReward, streakBonus)).multiply(powerUpMultiplier)
                    .setScale(0, RoundingMode.DOWN).intValueExact();
            if (eventEngine != null) reward = eventEngine.checkInReward(userId, today, reward);
            if (mapper.insertCheckIn(userId, missionId, today, base, multiplier,
                    luckyReward - base, streakBonus, reward, powerUpMultiplier) != 1) {
                throw conflict("DAILY_CHECK_IN_CONFLICT");
            }
            if (mapper.updateStreak(userId, streak, today) != 1) throw conflict("DAILY_STREAK_CONFLICT");
            BigDecimal rewardNex = BigDecimal.valueOf(reward).setScale(6);
            creditNex(userId, "DAILY:" + userId + ":" + today, "DAILY_CHECK_IN",
                    rewardNex, "H5 daily check-in; powerUpMultiplier=" + powerUpMultiplier.stripTrailingZeros().toPlainString());
            Map<String, Object> detail = linked(
                    "checkInDate", today.toString(),
                    "baseNex", BigDecimal.valueOf(base).setScale(6),
                    "rewardNex", rewardNex,
                    "streakBonusNex", BigDecimal.valueOf(streakBonus).setScale(6),
                    "multiplier", multiplier, "streakDays", streak);
            audit("H5_DAILY_CHECKED_IN", "DAILY_CHECK_IN", today.toString(), today.toString(), userId, detail);
            Attribution attribution = attribution(userId);
            publish("DAILY_CHECK_IN", userId + ":" + today, "daily.checkin",
                    userId, attribution, detail);
            detail.put("powerUpMultiplier", powerUpMultiplier);
            if (multiplier.compareTo(BigDecimal.ONE) > 0) {
                publish("DAILY_CHECK_IN", userId + ":" + today, "daily.lucky_triggered",
                        userId, attribution, linked("multiplier", multiplier));
            }
            return ApiResult.ok(productionResponse(detail));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> useStreakSaver(Long userId, String idempotencyKey) {
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        LocalDate today = ffdd.opsconsole.shared.config.BusinessCalendar.growthTeam().dateAt(java.time.Instant.now());
        return executeOnce("DAILY_STREAK_SAVER", userId, idempotencyKey, today, () -> {
            mapper.ensureUserStreak(userId);
            StreakState before = mapper.lockStreak(userId);
            if (before == null) throw conflict("USER_STREAK_UNAVAILABLE");
            if (before.streakSavers() == null || before.streakSavers() <= 0) {
                return ApiResult.fail(409, "DAILY_STREAK_SAVER_EMPTY");
            }
            if (before.lastCheckInDate() == null
                    || !before.lastCheckInDate().isBefore(today.minusDays(1))) {
                return ApiResult.fail(409, "DAILY_STREAK_NOT_BROKEN");
            }
            int restored = Math.max(1, Math.min(30, Math.max(0, before.longestStreak())));
            LocalDate effectiveLast = today.minusDays(1);
            if (mapper.useStreakSaver(userId, restored, effectiveLast) != 1) {
                throw conflict("DAILY_STREAK_SAVER_CONFLICT");
            }
            Map<String, Object> detail = linked(
                    "restoredStreak", restored,
                    "streakSavers", before.streakSavers() - 1,
                    "effectiveLastCheckInDate", effectiveLast.toString());
            audit("H5_STREAK_SAVER_USED", "USER_STREAK", String.valueOf(userId),
                    "STREAK-SAVER:" + userId + ":" + today, userId, detail);
            publish("USER_STREAK", String.valueOf(userId), "daily.streak_restored",
                    userId, attribution(userId), detail);
            return ApiResult.ok(productionResponse(detail));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> activateStreakPowerUp(
            Long userId, Long powerUpId, String idempotencyKey) {
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        if (powerUpId == null || powerUpId <= 0) {
            return ApiResult.fail(422, "POWER_UP_ID_REQUIRED");
        }
        return executeOnce("DAILY_POWER_UP_ACTIVATE", userId, idempotencyKey, powerUpId, () -> {
            StreakPowerUp row = mapper.lockActivatablePowerUp(userId, powerUpId);
            if (row == null) return ApiResult.fail(409, "DAILY_POWER_UP_NOT_ACTIVATABLE");
            if (!powerUpAvailable(row.targetPath())) {
                // A temporary closure must remain retryable with the same idempotency key.
                throw conflict("DAILY_POWER_UP_BUSINESS_UNAVAILABLE");
            }
            if (mapper.activatePowerUp(userId, row) != 1
                    && !("CHECKIN_BOOST".equals(row.powerUpCode()) && mapper.reactivateCheckInBoost(userId, row.powerUpId()) == 1)) {
                throw conflict("DAILY_POWER_UP_ACTIVATION_CONFLICT");
            }
            if (StringUtils.hasText(row.badgeCode())) {
                grantBadge(userId, row.badgeCode(), "DAILY_POWER_UP_BADGE_GRANT_CONFLICT");
            }
            Map<String, Object> detail = linked(
                    "powerUpId", row.powerUpId(),
                    "powerUpCode", row.powerUpCode(),
                    "badgeCode", row.badgeCode(),
                    "status", "ACTIVATED");
            String sourceId = userId + ":" + row.powerUpCode();
            audit("H5_POWER_UP_ACTIVATED", "USER_STREAK_POWER_UP", sourceId,
                    sourceId, userId, detail);
            publish("USER_STREAK_POWER_UP", sourceId, "daily.power_up_activated",
                    userId, attribution(userId), detail);
            return ApiResult.ok(productionResponse(detail));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> claimDailyMilestone(
            Long userId, Long milestoneId, String idempotencyKey) {
        if (sandboxService != null) {
            if (sandboxService.enabled()) return sandboxService.claimMilestone(userId, milestoneId, idempotencyKey);
            if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
        }
        requireUser(userId);
        if (milestoneId == null || milestoneId <= 0) return ApiResult.fail(422, "MILESTONE_ID_REQUIRED");
        return executeOnce("DAILY_MILESTONE_CLAIM", userId, idempotencyKey, milestoneId, () -> {
            DailyMilestone row = mapper.lockClaimableDailyMilestone(userId, milestoneId);
            if (row == null) return ApiResult.fail(409, "DAILY_MILESTONE_NOT_CLAIMABLE");
            if (mapper.claimDailyMilestone(userId, row) < 1) throw conflict("DAILY_MILESTONE_CLAIM_CONFLICT");
            String rewardType = normalizeDailyRewardType(row.rewardType());
            BigDecimal amount = row.rewardAmount() == null ? BigDecimal.ZERO : row.rewardAmount();
            String bizNo = "DAILY-MS:" + userId + ":" + row.milestoneId();
            int tickets = 0;
            switch (rewardType) {
                case "UVT" -> creditNex(userId, bizNo, "DAILY_MILESTONE", positive(amount),
                        "H5 daily milestone claim");
                case "USDT" -> creditUsdt(userId, bizNo, "DAILY_MILESTONE", positive(amount),
                        "H5 daily milestone claim");
                case "SPIN" -> tickets = issueSpinTickets(userId, row, positiveWholeNumber(amount));
                case "BADGE" -> {
                    if (!StringUtils.hasText(row.badgeCode())) throw conflict("DAILY_MILESTONE_BADGE_NOT_CONFIGURED");
                    grantBadge(userId, row.badgeCode(), "DAILY_MILESTONE_BADGE_GRANT_CONFLICT");
                }
                default -> throw conflict("REWARD_TYPE_UNSUPPORTED");
            }
            Map<String, Object> detail = linked(
                    "day", row.milestoneDay(), "rewardType", rewardType, "amount", amount);
            audit("H5_DAILY_MILESTONE_CLAIMED", "USER_STREAK_MILESTONE",
                    String.valueOf(row.milestoneId()), String.valueOf(row.milestoneId()), userId, detail);
            Attribution attribution = attribution(userId);
            publish("DAILY_MILESTONE", String.valueOf(row.milestoneId()), "daily.milestone_claimed",
                    userId, attribution, detail);
            if (tickets > 0) {
                publish("DAILY_MILESTONE", String.valueOf(row.milestoneId()), "daily.spin_awarded",
                        userId, attribution, linked("milestoneId", row.milestoneId(), "tickets", tickets));
            }
            return ApiResult.ok(productionResponse(linked(
                    "milestoneId", row.milestoneId(), "milestoneDay", row.milestoneDay(),
                    "rewardType", rewardType, "rewardAmount", amount, "badgeCode", row.badgeCode(),
                    "spinTickets", tickets)));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> evaluateEarningMilestones(Long userId, String idempotencyKey) {
        return evaluateEarningMilestones(userId, idempotencyKey, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> evaluateEarningMilestones(Long userId, String idempotencyKey, String requestedMilestoneId) {
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        String target = requestedMilestoneId == null ? null : reference(requestedMilestoneId, "EARNING_MILESTONE_ID_REQUIRED");
        return executeOnce("EARNING_MILESTONE_EVALUATE", userId, idempotencyKey, target == null ? "eligible-rules" : "milestone:" + target, () -> {
            List<EarningMilestone> eligible = mapper.lockEligibleEarningMilestones(userId);
            List<Map<String, Object>> fired = new ArrayList<>();
            Attribution attribution = attribution(userId);
            List<EarningMilestone> ordered = eligible == null ? List.of() : eligible;
            // Automatic evaluation advances one rung; an explicit claim must honor the selected reward.
            List<EarningMilestone> selected = ordered.stream()
                    .filter(row -> target == null || target.equals(row.milestoneId())).limit(1).toList();
            if (target != null && selected.isEmpty()) throw conflict("EARNING_MILESTONE_NOT_CLAIMABLE");
            for (EarningMilestone row : selected) {
                BigDecimal reward = row.rewardNex();
                if (reward == null || reward.signum() < 0) throw conflict("REWARD_AMOUNT_INVALID");
                String eventNo = "EMS-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
                if (mapper.insertEarningMilestone(userId, row, eventNo) != 1) {
                    throw conflict("EARNING_MILESTONE_CONFLICT");
                }
                if (reward.signum() > 0) {
                    creditNex(userId, "EARNING-MS:" + userId + ":" + row.milestoneId(),
                            "EARNING_MILESTONE", reward, "H5 earning milestone fired");
                }
                Map<String, Object> detail = linked(
                        "milestoneId", row.milestoneId(), "thresholdUsd", row.thresholdUsdt(),
                        "rewardNex", reward, "lifetimeEarningsUsd", row.lifetimeEarningsUsdt());
                audit("H5_EARNING_MILESTONE_FIRED", "EARNING_MILESTONE",
                        row.milestoneId(), eventNo, userId, detail);
                publish("EARNING_MILESTONE", eventNo, "milestone.fired", userId, attribution, detail);
                fired.add(detail);
            }
            return ApiResult.ok(productionResponse(linked("fired", fired, "count", fired.size())));
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> claimVoucher(
            Long userId, String voucherId, String surface, String idempotencyKey) {
        return claimVoucher(userId, voucherId, surface, idempotencyKey, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> claimVoucher(
            Long userId, String voucherId, String surface, String idempotencyKey,
            String requestedRunId) {
        if (voucherSandboxService.isPresent()) {
            if (voucherSandboxService.get().enabled()) {
                return voucherSandboxService.get().claimVoucher(
                        userId, voucherId, surface, idempotencyKey, requestedRunId);
            }
            if (voucherSandboxService.get().unknownProfile()) {
                throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
            }
        }
        requireCanonicalEngagementRuntime();
        requireUser(userId);
        String code = reference(voucherId, "VOUCHER_ID_REQUIRED");
        String normalizedSurface = StringUtils.hasText(surface) ? surface.trim().toLowerCase(Locale.ROOT) : "home";
        if (!Set.of("home", "store", "me", "earn").contains(normalizedSurface)) {
            return ApiResult.fail(422, "VOUCHER_SURFACE_INVALID");
        }
        return executeOnce("VOUCHER_CLAIM", userId, idempotencyKey,
                linked("voucherId", code, "surface", normalizedSurface), () -> {
            Attribution attribution = attribution(userId);
            VoucherClaimDefinition definition = mapper.lockUserClaimableVoucher(
                    code, normalizedSurface, System.currentTimeMillis());
            if (definition == null) return ApiResult.fail(409, "VOUCHER_NOT_CLAIMABLE_FROM_SURFACE");
            if ("new".equalsIgnoreCase(definition.audience()) && attribution.accountAgeMonths() > 0) {
                return ApiResult.fail(409, "VOUCHER_AUDIENCE_NOT_ELIGIBLE");
            }
            String sourceId = userId + ":" + code;
            VoucherGrantResult grant = voucherGrantFacade.grant(new VoucherGrantCommand(
                    userId, code, "user-claim:" + sourceId, "USER_CLAIM", sourceId,
                    "user:" + userId, "User claimed voucher from " + normalizedSurface));
            if (!grant.replayed()) {
                Map<String, Object> eventDetail = linked(
                        "voucherId", code, "surface", normalizedSurface, "audience", definition.audience());
                audit("H7_VOUCHER_CLAIMED", "USER_VOUCHER_GRANT", grant.grantId(), sourceId, userId,
                        linked("grantId", grant.grantId(), "voucherId", code,
                                "surface", normalizedSurface, "audience", definition.audience()));
                publish("VOUCHER_GRANT", grant.grantId(), "voucher.claimed", userId, attribution, eventDetail);
            }
            return ApiResult.ok(linked(
                    "voucherId", code, "grantId", grant.grantId(), "status", grant.status(),
                    "replay", grant.replayed(), "serverCanonical", true,
                    "source", "nx_growth_voucher + nx_growth_voucher_grant",
                    "sourceEnvironment", "PRODUCTION", "runId", ""));
        });
    }

    private void requireUser(Long userId) {
        Long activeUser = null;
        if (userId != null && userId > 0) {
            var resolved = UserAuthEnvironment.resolve(environment);
            if (environment != null && resolved.isEmpty()) {
                throw new BizException(503, "USER_AUTH_ENVIRONMENT_UNSUPPORTED");
            }
            activeUser = resolved.orElse(UserAuthEnvironment.PRODUCTION) == UserAuthEnvironment.SANDBOX
                    ? mapper.lockActiveSandboxUser(userId)
                    : mapper.lockActiveUser(userId);
        }
        if (activeUser == null) {
            throw new BizException(404, "USER_NOT_FOUND_OR_INACTIVE");
        }
    }

    private void requireReadableUser(Long userId) {
        if (userId == null || userId <= 0 || mapper.findActiveUser(userId) == null) {
            throw new BizException(404, "USER_NOT_FOUND_OR_INACTIVE");
        }
    }

    /**
     * These H3-H7 operations still use canonical tables and have no run-scoped
     * sandbox implementation.  They must never silently fall back to those
     * tables when a sandbox or mixed runtime is active.
     */
    boolean powerUpAvailable(String target) {
        return target == null
                || (!(STAKING_PERK_PATHS.contains(target) && !Boolean.TRUE.equals(streakPerkAvailability.stakingAvailable()))
                    && !(GENESIS_PERK_PATHS.contains(target) && !Boolean.TRUE.equals(streakPerkAvailability.genesisPrimaryAvailable())));
    }

    void requireCanonicalEngagementRuntime() {
        if (sandboxService == null) return;
        if (sandboxService.enabled()) throw new BizException(503, "GROWTH_SANDBOX_SCOPE_UNAVAILABLE");
        if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
    }

    private List<Map<String, Object>> safeList(List<Map<String, Object>> value) {
        return value == null ? List.of() : value;
    }

    private List<String> voucherStringList(Object value) {
        if (value == null) return List.of();
        Object parsed = value;
        if (value instanceof String json) {
            try {
                parsed = VOUCHER_LIST_READER.readValue(json);
            } catch (JsonProcessingException ex) {
                throw new BizException(503, "VOUCHER_CONFIGURATION_INVALID");
            }
        }
        if (!(parsed instanceof List<?> entries)) {
            throw new BizException(503, "VOUCHER_CONFIGURATION_INVALID");
        }
        List<String> result = new ArrayList<>(entries.size());
        for (Object entry : entries) {
            if (!(entry instanceof String text) || text.matches("[\\s\\p{Z}\\uFEFF]*")) {
                throw new BizException(503, "VOUCHER_CONFIGURATION_INVALID");
            }
            result.add(text);
        }
        return List.copyOf(result);
    }

    private boolean truthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return "true".equalsIgnoreCase(String.valueOf(value))
                || "1".equals(String.valueOf(value));
    }

    private long numberValue(Object value) {
        if (value instanceof Number number) return Math.max(0L, number.longValue());
        try { return value == null ? 0L : Math.max(0L, Long.parseLong(value.toString())); }
        catch (NumberFormatException ignored) { return 0L; }
    }

    private long boundedCadence(Map<String, Object> row, String key, long fallback, long minimum, long maximum) {
        Object value = row.get(key);
        long parsed;
        if (!row.containsKey(key)) {
            parsed = fallback;
        } else if (value instanceof Number number) {
            parsed = number.longValue();
        } else {
            try {
                parsed = value == null ? 0L : Long.parseLong(value.toString());
            } catch (NumberFormatException ex) {
                throw new BizException(503, "VOUCHER_CADENCE_INVALID");
            }
        }
        if (parsed < minimum || parsed > maximum) throw new BizException(503, "VOUCHER_CADENCE_INVALID");
        return parsed;
    }

    private long safeNextEligibleAt(long lastSeenAt, long cooldownHours) {
        try {
            return Math.addExact(lastSeenAt, Math.multiplyExact(cooldownHours, 3_600_000L));
        } catch (ArithmeticException ex) {
            throw new BizException(503, "VOUCHER_CADENCE_INVALID");
        }
    }

    private Attribution attribution(Long userId) {
        Attribution value = mapper.attribution(userId);
        if (value == null || value.accountAgeMonths() == null || !StringUtils.hasText(value.cohort())) {
            throw conflict("USER_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        String phase = value.phase() == null ? "P1" : value.phase().trim().toUpperCase(Locale.ROOT);
        if (phase.matches("[1-6]")) phase = "P" + phase;
        if (!phase.matches("P[1-6]")) phase = "P1";
        return new Attribution(phase, value.accountAgeMonths(), value.cohort());
    }

    private void creditNex(Long userId, String bizNo, String bizType, BigDecimal amount, String remark) {
        if (amount.signum() <= 0) throw conflict("REWARD_AMOUNT_INVALID");
        requireHealthyCoverage();
        BigDecimal before = mapper.lockWalletNex(userId);
        if (before == null) throw conflict("USER_WALLET_NOT_FOUND");
        if (earningsReleaseService == null) {
            if (mapper.creditWalletNex(userId, amount) != 1) throw conflict("USER_WALLET_CONFLICT");
        } else {
            creditReleasedReward(userId, bizType, bizNo, "UVT", amount,
                    "GROWTH:" + bizNo + ":NEX");
        }
        if (mapper.insertNexLedger(userId, bizNo, bizType, amount, before.add(amount), remark) != 1) {
            throw conflict("REWARD_LEDGER_CONFLICT");
        }
    }

    private void creditUsdt(Long userId, String bizNo, String bizType, BigDecimal amount, String remark) {
        if (amount.signum() <= 0) throw conflict("REWARD_AMOUNT_INVALID");
        requireHealthyCoverage();
        BigDecimal before = mapper.lockWalletUsdt(userId);
        if (before == null) throw conflict("USER_WALLET_NOT_FOUND");
        if (earningsReleaseService == null) {
            if (mapper.creditWalletUsdt(userId, amount) != 1) throw conflict("USER_WALLET_CONFLICT");
        } else {
            creditReleasedReward(userId, bizType, bizNo, "USDT", amount,
                    "GROWTH:" + bizNo + ":USDT");
        }
        if (mapper.insertUsdtLedger(userId, bizNo, bizType, amount, before.add(amount), remark) != 1) {
            throw conflict("REWARD_LEDGER_CONFLICT");
        }
    }

    private void creditReleasedReward(Long userId, String bizType, String bizNo, String asset,
                                      BigDecimal amount, String idempotencyKey) {
        String[] profiles = environment == null ? new String[0] : environment.getActiveProfiles();
        if (FundsSandboxProfileGuard.isStrictTestProfile(profiles)) {
            earningsReleaseService.creditReward(userId, "MOCK_" + bizType, bizNo, asset, amount,
                    "SANDBOX", idempotencyKey);
            return;
        }
        if (profiles.length != 0
                && !FundsSandboxProfileGuard.isStrictDevelopmentProfile(profiles)
                && !FundsSandboxProfileGuard.isStrictProductionProfile(profiles)) {
            throw new BizException(503, "EARNINGS_RELEASE_PROFILE_INVALID");
        }
        earningsReleaseService.creditReward(userId, bizType, bizNo, asset, amount, idempotencyKey);
    }

    private void creditPoints(Long userId, String bizNo, String bizType, int points) {
        if (points <= 0) throw conflict("REWARD_AMOUNT_INVALID");
        Integer before = mapper.currentPointsBalance(userId);
        int balance = before == null ? 0 : before;
        if (mapper.insertPointsLedger(userId, bizNo, bizType, points, Math.addExact(balance, points)) != 1) {
            throw conflict("REWARD_LEDGER_CONFLICT");
        }
    }

    private int issueSpinTickets(Long userId, DailyMilestone row, int count) {
        for (int index = 1; index <= count; index++) {
            String ticketId = "SPIN-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
            String sourceId = row.milestoneId() + ":" + index;
            if (mapper.insertSpinTicket(ticketId, userId, "DAILY_MILESTONE", sourceId) != 1) {
                throw conflict("DAILY_SPIN_TICKET_CONFLICT");
            }
        }
        return count;
    }

    private void grantBadge(Long userId, String badgeCode, String conflictMessage) {
        if (mapper.unlockAchievement(userId, badgeCode) == 1) return;
        if (mapper.lockUserAchievement(userId, badgeCode) == null) throw conflict(conflictMessage);
    }

    private void requireHealthyCoverage() {
        TreasuryCoverageSnapshot snapshot = coverageFacade.snapshot();
        if (snapshot == null || !snapshot.reliable() || snapshot.coverageRatio() == null
                || snapshot.redlinePct() == null || snapshot.coverageRatio().signum() <= 0
                || snapshot.redlinePct().signum() <= 0) {
            throw new BizException(422, "B1_COVERAGE_DATA_UNAVAILABLE");
        }
        if (snapshot.coverageRatio().compareTo(snapshot.redlinePct()) < 0) {
            throw new BizException(422, "B1_COVERAGE_BELOW_REDLINE");
        }
    }

    BigDecimal drawLuckyMultiplier() {
        double p2 = boundedProbability(mapper.checkInRule("p2"));
        double p15 = boundedProbability(mapper.checkInRule("p15"));
        if (p2 + p15 > 100d) throw new BizException(409, "DAILY_LUCKY_PROBABILITY_INVALID");
        double draw = RANDOM.nextDouble() * 100d;
        if (draw < p2) return new BigDecimal("2.0");
        if (draw < p2 + p15) return new BigDecimal("1.5");
        return BigDecimal.ONE;
    }

    private double boundedProbability(String value) {
        if (!StringUtils.hasText(value)) return 0d;
        try {
            double parsed = Double.parseDouble(value.trim());
            return Math.max(0d, Math.min(100d, parsed));
        } catch (NumberFormatException ex) {
            throw new BizException(409, "DAILY_LUCKY_PROBABILITY_INVALID");
        }
    }

    int positiveInt(String value, int fallback) {
        try {
            int parsed = StringUtils.hasText(value) ? Integer.parseInt(value.trim()) : fallback;
            if (parsed <= 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException ex) {
            throw new BizException(409, "DAILY_BASE_REWARD_INVALID");
        }
    }

    BigDecimal positive(BigDecimal value) {
        if (value == null || value.signum() <= 0) throw conflict("REWARD_AMOUNT_INVALID");
        return value;
    }

    private BigDecimal positiveOrOne(BigDecimal value) {
        return value == null || value.signum() <= 0 ? BigDecimal.ONE : value;
    }

    int positiveWholeNumber(BigDecimal value) {
        BigDecimal amount = positive(value).stripTrailingZeros();
        if (amount.scale() > 0) throw conflict("REWARD_AMOUNT_MUST_BE_WHOLE_NUMBER");
        try {
            return amount.intValueExact();
        } catch (ArithmeticException ex) {
            throw conflict("REWARD_AMOUNT_INVALID");
        }
    }

    String normalizeDailyRewardType(String rewardType) {
        String normalized = StringUtils.hasText(rewardType)
                ? rewardType.trim().toUpperCase(Locale.ROOT) : "";
        if (!Set.of("USDT", "UVT", "SPIN", "BADGE").contains(normalized)) {
            throw conflict("REWARD_TYPE_UNSUPPORTED");
        }
        return normalized;
    }

    static String reference(String value, String error) {
        if (!StringUtils.hasText(value) || value.length() > 64 || !value.matches("^[A-Za-z0-9._:-]+$")) {
            throw new BizException(422, error);
        }
        return value.trim();
    }

    private static String shareReference(String value, String error) {
        if (!StringUtils.hasText(value) || value.length() > 32
                || !value.matches("^[A-Za-z0-9._:-]+$")) {
            throw new BizException(422, error);
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String allowedShareReference(String value, Set<String> allowed, String error) {
        String normalized = shareReference(value, error);
        if (!allowed.contains(normalized)) throw new BizException(422, error);
        return normalized;
    }

    static ShareEventRequest normalizeShare(ShareEventRequest request) {
        if (request == null) throw new BizException(422, "SHARE_EVENT_REQUIRED");
        String event = reference(request.eventId(), "SHARE_EVENT_ID_INVALID");
        String channel = allowedShareReference(request.channel(), SHARE_CHANNELS, "SHARE_CHANNEL_INVALID");
        String surface = allowedShareReference(request.surface(), SHARE_SURFACES, "SHARE_SURFACE_INVALID");
        String environment = request.sourceEnvironment() == null
                ? "" : request.sourceEnvironment().trim().toUpperCase(Locale.ROOT);
        String run = request.runId() == null ? "" : request.runId().trim();
        return new ShareEventRequest(event, channel, surface, environment, run);
    }

    private boolean validRunId(String value) {
        return value.matches("^[A-Za-z0-9][A-Za-z0-9._-]{7,95}$");
    }

    private void audit(
            String action, String resourceType, String resourceId, String bizNo,
            Long userId, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action).resourceType(resourceType).resourceId(resourceId).bizNo(bizNo)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .result("SUCCESS").riskLevel("HIGH").detail(detail).build());
    }

    private void publish(
            String aggregateType, String aggregateId, String eventName, Long userId,
            Attribution attribution, Map<String, Object> detail) {
        outboxService.publishUserEvent(
                aggregateType, aggregateId, eventName, userId, attribution.phase(),
                attribution.accountAgeMonths(), attribution.cohort(), detail);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> executeOnce(
            String operation, Long userId, String idempotencyKey, Object request,
            Supplier<ApiResult<Map<String, Object>>> action) {
        String scope = "APP:" + operation + ":USER:" + userId;
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                scope, idempotencyKey, sha256(String.valueOf(request)), ApiResult.class, (Supplier) action);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private BizException conflict(String message) {
        return new BizException(409, message);
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    Map<String, Object> productionResponse(Map<String, Object> payload) {
        Map<String, Object> response = new LinkedHashMap<>(payload);
        response.put("serverCanonical", true);
        response.put("sourceEnvironment", "PRODUCTION");
        response.put("runId", "");
        return response;
    }

    public record ShareEventRequest(
            String eventId, String channel, String surface,
            String sourceEnvironment, String runId) {
    }
}
