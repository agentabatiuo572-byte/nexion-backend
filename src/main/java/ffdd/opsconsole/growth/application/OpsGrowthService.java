package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;


import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.H3StorefrontTargets;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.device.domain.DeviceCatalogRepository;
import ffdd.opsconsole.device.domain.DeviceSkuView;
import ffdd.opsconsole.device.dto.DeviceSkuQueryRequest;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.growth.dto.GrowthConfigUpdateRequest;
import ffdd.opsconsole.growth.facade.StreakPerkBusinessAvailabilityFacade;
import ffdd.opsconsole.growth.dto.GrowthPowerUpUpdateRequest;
import ffdd.opsconsole.growth.dto.GrowthEarnMilestoneCreateRequest;
import ffdd.opsconsole.growth.dto.GrowthEarnMilestoneUpdateRequest;
import ffdd.opsconsole.growth.dto.GrowthQuestEventRequest;
import ffdd.opsconsole.growth.dto.GrowthMissionRequest;
import ffdd.opsconsole.growth.dto.GrowthQuestEventBindingRequest;
import ffdd.opsconsole.growth.dto.GrowthMissionEditRequest;
import ffdd.opsconsole.growth.dto.GrowthMissionPresentationRequest;
import ffdd.opsconsole.growth.dto.GrowthMissionStatusRequest;
import ffdd.opsconsole.growth.dto.GrowthMonthlyMissionRequest;
import ffdd.opsconsole.growth.dto.GrowthWheelTierRequest;
import ffdd.opsconsole.growth.dto.GrowthWheelTierRetireRequest;
import ffdd.opsconsole.growth.dto.GrowthWheelGuardRequest;
import ffdd.opsconsole.growth.dto.GrowthWheelProbabilityBatchRequest;
import ffdd.opsconsole.growth.dto.GrowthVoucherRequest;
import ffdd.opsconsole.growth.dto.ReferralSettlementRunRequest;
import ffdd.opsconsole.growth.mapper.GrowthQuestEventMapper;
import ffdd.opsconsole.growth.mapper.GrowthVoucherMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.application.PendingApprovalProjection;
import ffdd.opsconsole.platform.domain.AuditReplayable;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.platform.dto.PlatformConfigChangedEvent;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.shared.i18n.AuthoringWhitespace;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.util.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
public class OpsGrowthService implements AuditReplayable, ApplicationEventPublisherAware {
    private static final String COMPLIANCE_REVIEW_THRESHOLD_DIAL = GrowthRhythmSnapshot.COMPLIANCE_REVIEW_THRESHOLD_DIAL;
    private final H4EventRuleService h4EventRules;
    private final WeeklyQuestSnapshotService weeklySnapshots;
    private final WeeklyRegionPolicyService weeklyRegionPolicies;

    private static final String PHASE_CONFIG_KEY = "platform.phase.config";
    private static final String CURRENT_MONTH_KEY = "growth.phase.current_month";
    private static final String CURRENT_PHASE_KEY = "growth.phase.current";
    private static final String RHYTHM_TOTAL_MONTHS_KEY = "H1.rhythm.totalMonths";
    private static final String RHYTHM_CURRENT_MONTH_KEY = "H1.rhythm.currentMonth";
    private static final String RHYTHM_PHASE_PROGRESS_KEY = "H1.rhythm.phaseProgressPct";
    private static final String MONTH_DIAL_PREFIX = "growth.phase.month.";
    private static final String CONTROL_PREFIX = "growth.phase.control.";
    private static final String OVERRIDE_PREFIX = "growth.phase.override.";
    private static final String CHECKIN_REWARD_KEY = "growth.checkin.reward_nex";
    private static final String CHECKIN_STREAK_BONUS_KEY = "growth.checkin.streak_bonus_nex";
    private static final String CHECKIN_LUCKY_MULTIPLIER_KEY = "growth.checkin.lucky_multiplier_max";
    private static final String CHECKIN_LUCKY_15_PCT_KEY = "growth.checkin.lucky_1_5_pct";
    private static final String CHECKIN_LUCKY_2_PCT_KEY = "growth.checkin.lucky_2_pct";
    private static final String CHECKIN_BROKEN_HOURS_KEY = "growth.checkin.broken_hours";
    private static final String CHECKIN_REVIVE_CARDS_KEY = "growth.checkin.revive_cards";
    private static final String EARN_TICK_INTERVAL_KEY = "growth.earn_milestone.tick_interval_seconds";
    private static final BigDecimal EARN_MILESTONE_AMOUNT_MAX = new BigDecimal("100000000");
    private static final String WITHDRAW_MIN_BALANCE_KEY = "growth.withdraw_nex_gate.min_balance_nex";
    private static final String WITHDRAW_HOLD_DAYS_KEY = "growth.withdraw_nex_gate.hold_days";
    private static final String WITHDRAW_MIN_BALANCE_MIRROR_KEY = "withdrawal.nex_gate.min_balance_nex";
    private static final String WITHDRAW_HOLD_DAYS_MIRROR_KEY = "withdrawal.nex_gate.hold_days";
    private static final String WITHDRAW_STAKING_DISCLOSURE_GATE_KEY = "disclosure.gate.staking";
    private static final String TRIAL_KILLSWITCH_KEY = "killswitch.trial";
    private static final String TRIAL_LEGACY_KILLSWITCH_KEY = "emergency.killswitch.trial";
    private static final String LEGACY_TRIAL_PRODUCT_ID = "device-trial-standard";
    private static final String CANONICAL_TRIAL_PRODUCT_ID = "stellarbox-s1";
    private static final String QUEST_PREFIX = "growth.quest.";
    private static final Set<String> MISSION_CATEGORIES = Set.of(
            "WALLET", "EXPLORE", "RECOMMEND", "IDENTITY", "SOCIAL");
    private static final Set<String> MISSION_ACTION_ROUTES = Set.of(
            "/pages/missions/missions",
            "/pages/me/profile",
            "/pages/me/wallet-cards-new",
            "/pages/me/wallet-topup",
            "/pages/me/wallet-exchange",
            "/pages/me/wallet-repurchase",
            "/pages/me/devices",
            "/pages/earn/earn",
            "/pages/store/store",
            "/pages/team/team",
            "/pages/team/commissions",
            "/pages/learn/courses",
            "/pages/genesis/marketplace");
    private static final String LOCALIZED_CONTENT_KEY = H4EventRuleService.LOCALIZED_CONTENT_KEY;
    /** H3 config objects exposed by the task read; only these keys can carry pending approval metadata. */
    private static final List<String> H3_PENDING_CONFIG_KEYS = List.of(
            "dayOne.triReward", "weekly.mult.P1", "weekly.mult.P2", "weekly.mult.P3",
            "weekly.mult.P4", "weekly.mult.P5", "weekly.mult.P6");
    private static final String WHEEL_PREFIX = "growth.wheel.";
    private static final String VOUCHER_SKUS_KEY = "growth.voucher.sku_options";
    private static final String SUNSET_EXCLUSIONS_KEY = "growth.sunset.exclusions";
    private static final Set<String> RETIRED_KEYS = Set.of(
            "withdrawPointsRatio",
            "pointsExchangeRate",
            "premiumUnlock",
            "premiumTrial",
            "nexV2Unlock",
            "nexV2LockReward");
    private static final List<String> PHASE_DIAL_KEYS = List.of(
            "newUserBonusMultiplier",
            "inviteRewardMultiplier",
            "reinvestMultiplier",
            "withdrawPenaltyFeeRate",
            "withdrawCooldownDays",
            "binaryDailyCap",
            "questBonusMultiplier",
            "complianceHoldEnabled");
    private static final List<String> RHYTHM_READ_KEYS = List.of(
            RHYTHM_TOTAL_MONTHS_KEY, RHYTHM_CURRENT_MONTH_KEY, RHYTHM_PHASE_PROGRESS_KEY,
            CURRENT_PHASE_KEY, PHASE_CONFIG_KEY, CONTROL_PREFIX + "schedule");
    private static final List<Integer> RHYTHM_TOTAL_OPTIONS = List.of(9, 12, 15, 18, 24);
    private static final List<Integer> RHYTHM_PHASE_WEIGHTS = List.of(2, 2, 3, 1, 2, 2);
    private static final Set<String> PHASE_CONTROL_KEYS = Set.of("schedule", "pin", "override");
    private static final Set<String> RETIRED_TRIAL_AUTO_PUSH_KEYS = Set.of(
            "autoPushEnabled", "autoPushDelayMs", "autoPushCooldownHours", "autoPushMaxPerSession");
    private static final List<String> TRIAL_PARAM_KEYS = List.of(
            "trialDays",
            "graceDays",
            "extensionDays",
            "discountRate",
            "discountCapUSD",
            "trialOffsetCapUSD",
            "autoChargeAtEnd",
            "highQualityThresholdUSD",
            "chargeFailRate",
            "trialProductId",
            "trialPriceUSD",
            "shadowDailyUSD",
            "shadowDailyNEX",
            "cooldownDays",
            "phaseOpen",
            "seatsLeftToday",
            "earlyPurchaseDiscountUSD");
    private static final Set<String> TRIAL_TERMINAL_STATES = Set.of("cancelled", "redeemed", "failed");
    private static final Set<String> EVENT_STATES = Set.of("upcoming", "ongoing", "ended");
    private static final Set<String> EVENT_KINDS = H4EventRuleService.KINDS;
    private static final Set<String> WHEEL_REWARD_KINDS = Set.of("uvt", "usdt", "coupon");
    private static final Set<String> WHEEL_REDEEMABLE_KINDS = Set.of("uvt", "usdt", "coupon");
    private static final Set<String> WHEEL_GUARD_KEYS = Set.of("budget", "cap", "kill");
    private static final Pattern WHEEL_BUDGET_VALUE_PATTERN = Pattern.compile("^\\$?\\s*\\d[\\d,]*(?:\\.\\d{1,2})?$");
    private static final Map<String, Set<String>> H3_BINDING_EVENT_TYPES = Map.of(
            "ORDER", Set.of("checkout.started"),
            "REFERRAL", Set.of("H8_REFERRAL_REWARD_SETTLED"),
            "LEARNING", Set.of("LEARNING_COURSE_COMPLETED"),
            "DEVICE", Set.of("admin.device_activated"),
            "COMMISSION", Set.of("COMMISSION_UNLOCKED"),
            "SYSTEM", Set.of(
                    "H3_STOREFRONT_THREE_PRODUCTS_VIEWED",
                    "H3_GENESIS_SECONDARY_MARKET_VIEWED",
                    "H3_COMPUTE_COMPLETED_50",
                    "H3_REFERRAL_REGISTERED",
                    "H3_EXCHANGE_COMPLETED",
                    "H3_DAY_ONE_EARN_PAGE_VIEWED",
                    "H3_DAY_ONE_STORE_PAGE_VIEWED",
                    "H3_DAY_ONE_PROFILE_SAVED",
                    "H3_DAY_ONE_CARD_BOUND",
                    "H3_DAY_ONE_S1_ROI_VIEWED"));
    private static final Set<String> H3_BINDING_USER_FIELDS = Set.of("user_id", "inviter_user_id");
    private static final Set<String> SANDBOX_DAY_ONE_MISSION_CODES = Set.of(
            "bind_bank_card", "visit_earn", "visit_store", "view_product_roi", "setup_profile", "invite_friend");
    private static final Map<String, String> WEEKLY_SYSTEM_EVENTS = Map.of(
            "weekly_t2_browse_store", "H3_STOREFRONT_THREE_PRODUCTS_VIEWED",
            "weekly_t2_invite_friend", "H3_REFERRAL_REGISTERED",
            "weekly_t2_nex_swap", "H3_EXCHANGE_COMPLETED",
            "weekly_t2_ai_jobs_50", "H3_COMPUTE_COMPLETED_50",
            "weekly_t2_genesis_browse", "H3_GENESIS_SECONDARY_MARKET_VIEWED");
    /** The three weekly staking missions the original row retired; they must never be enabled again. */
    private static final Set<String> RETIRED_STAKING_MISSION_CODES = Set.of(
            "weekly_t1_nex_v2_lock", "weekly_t1_stake_fallback", "weekly_t2_stake_small");

    private static final Set<String> WEEKLY_WITHOUT_VERIFIED_COMPLETION = Set.of(
            "weekly_t1_nex_v2_lock", "weekly_t1_buy_genesis", "weekly_t1_buy_additional_hw",
            "weekly_t1_tradein_upgrade", "weekly_t1_upgrade_s1_to_pro_v2",
            "weekly_t1_subscribe_premium", "weekly_t1_buy_first_box",
            "weekly_t1_topup_balance", "weekly_t1_stake_fallback",
            "weekly_t2_reinvest", "weekly_t2_stake_small", "weekly_t2_top_up_small");

    private final PlatformConfigFacade configFacade;
    private final EmergencyControlRepository emergencyRepository;
    private final TreasuryCoverageFacade coverageFacade;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final Optional<DeviceCatalogRepository> deviceCatalogRepository;
    private final Optional<GrowthQuestEventMapper> questEventMapper;
    private final Optional<GrowthVoucherMapper> voucherMapper;
    private final AuditObjectLockMapper lockMapper;
    private final AppTrialLifecycleService appTrialLifecycleService;

    private final Optional<OpsReferralRewardService> referralRewardService;
    private final StreakPerkBusinessAvailabilityFacade streakPerkAvailability;
    private final ffdd.opsconsole.promotion.application.PromotionAdminService promotionAdmin;
    private ApplicationEventPublisher publicConfigEvents;
    private PendingApprovalProjection pendingApprovalProjection;

    @org.springframework.beans.factory.annotation.Autowired
    private H3StorefrontTargets h3StorefrontTargets;

    @org.springframework.beans.factory.annotation.Autowired
    void setPendingApprovalProjection(PendingApprovalProjection projection) {
        this.pendingApprovalProjection = projection;
    }

    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher events) {
        publicConfigEvents = events;
    }

    private void voucherRulesChanged() {
        if (publicConfigEvents != null) publicConfigEvents.publishEvent(new VoucherRulesCache.Changed());
    }

    /** Legacy direct construction; Spring uses the complete constructor below. */
    public OpsGrowthService(PlatformConfigFacade configFacade, EmergencyControlRepository emergencyRepository,
            TreasuryCoverageFacade coverageFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            AuditLogService auditLogService, ObjectMapper objectMapper, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            Optional<DeviceCatalogRepository> deviceCatalogRepository, Optional<GrowthQuestEventMapper> questEventMapper,
            Optional<GrowthVoucherMapper> voucherMapper, AuditObjectLockMapper lockMapper,
            AppTrialLifecycleService appTrialLifecycleService, Optional<OpsReferralRewardService> referralRewardService,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            ffdd.opsconsole.promotion.application.PromotionAdminService promotionAdmin) {
        this(configFacade, emergencyRepository, coverageFacade, ledgerPostingFacade, auditLogService, objectMapper, readTimeSeedPolicy, deviceCatalogRepository, questEventMapper, voucherMapper, lockMapper, appTrialLifecycleService, referralRewardService, streakPerkAvailability, promotionAdmin, null);
    }

    public OpsGrowthService(PlatformConfigFacade configFacade, EmergencyControlRepository emergencyRepository,
            TreasuryCoverageFacade coverageFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            AuditLogService auditLogService, ObjectMapper objectMapper, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            Optional<DeviceCatalogRepository> deviceCatalogRepository, Optional<GrowthQuestEventMapper> questEventMapper,
            Optional<GrowthVoucherMapper> voucherMapper, AuditObjectLockMapper lockMapper,
            AppTrialLifecycleService appTrialLifecycleService, Optional<OpsReferralRewardService> referralRewardService,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            ffdd.opsconsole.promotion.application.PromotionAdminService promotionAdmin,
            WeeklyQuestSnapshotService weeklySnapshots) {
        this(configFacade, emergencyRepository, coverageFacade, ledgerPostingFacade, auditLogService, objectMapper,
                readTimeSeedPolicy, deviceCatalogRepository, questEventMapper, voucherMapper, lockMapper,
                appTrialLifecycleService, referralRewardService, streakPerkAvailability, promotionAdmin, weeklySnapshots, null);
    }

    /** Legacy direct construction; production also supplies the event rules. */
    public OpsGrowthService(PlatformConfigFacade configFacade, EmergencyControlRepository emergencyRepository,
            TreasuryCoverageFacade coverageFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            AuditLogService auditLogService, ObjectMapper objectMapper, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            Optional<DeviceCatalogRepository> deviceCatalogRepository, Optional<GrowthQuestEventMapper> questEventMapper,
            Optional<GrowthVoucherMapper> voucherMapper, AuditObjectLockMapper lockMapper,
            AppTrialLifecycleService appTrialLifecycleService, Optional<OpsReferralRewardService> referralRewardService,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            ffdd.opsconsole.promotion.application.PromotionAdminService promotionAdmin,
            WeeklyQuestSnapshotService weeklySnapshots, WeeklyRegionPolicyService weeklyRegionPolicies) {
        this(configFacade, emergencyRepository, coverageFacade, ledgerPostingFacade, auditLogService, objectMapper,
                readTimeSeedPolicy, deviceCatalogRepository, questEventMapper, voucherMapper, lockMapper,
                appTrialLifecycleService, referralRewardService, streakPerkAvailability, promotionAdmin,
                weeklySnapshots, weeklyRegionPolicies, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OpsGrowthService(PlatformConfigFacade configFacade, EmergencyControlRepository emergencyRepository,
            TreasuryCoverageFacade coverageFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            AuditLogService auditLogService, ObjectMapper objectMapper, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            Optional<DeviceCatalogRepository> deviceCatalogRepository, Optional<GrowthQuestEventMapper> questEventMapper,
            Optional<GrowthVoucherMapper> voucherMapper, AuditObjectLockMapper lockMapper,
            AppTrialLifecycleService appTrialLifecycleService, Optional<OpsReferralRewardService> referralRewardService,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability,
            ffdd.opsconsole.promotion.application.PromotionAdminService promotionAdmin,
            WeeklyQuestSnapshotService weeklySnapshots, WeeklyRegionPolicyService weeklyRegionPolicies,
            H4EventRuleService h4EventRules) {
        this.configFacade=configFacade;this.emergencyRepository=emergencyRepository;this.coverageFacade=coverageFacade;
        this.ledgerPostingFacade=ledgerPostingFacade;this.auditLogService=auditLogService;this.objectMapper=objectMapper;
        this.readTimeSeedPolicy=readTimeSeedPolicy;this.deviceCatalogRepository=deviceCatalogRepository;
        this.questEventMapper=questEventMapper;this.voucherMapper=voucherMapper;this.lockMapper=lockMapper;
        this.appTrialLifecycleService=appTrialLifecycleService;this.referralRewardService=referralRewardService;
        this.streakPerkAvailability=streakPerkAvailability;this.promotionAdmin=promotionAdmin;
        this.weeklySnapshots = weeklySnapshots;
        this.weeklyRegionPolicies = weeklyRegionPolicies;
        this.h4EventRules = h4EventRules;
    }

    public OpsGrowthService(PlatformConfigFacade configFacade, EmergencyControlRepository emergencyRepository,
            TreasuryCoverageFacade coverageFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            AuditLogService auditLogService, ObjectMapper objectMapper, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            Optional<DeviceCatalogRepository> deviceCatalogRepository, Optional<GrowthQuestEventMapper> questEventMapper,
            Optional<GrowthVoucherMapper> voucherMapper, AuditObjectLockMapper lockMapper,
            AppTrialLifecycleService appTrialLifecycleService, Optional<OpsReferralRewardService> referralRewardService,
            StreakPerkBusinessAvailabilityFacade streakPerkAvailability) {
        this(configFacade,emergencyRepository,coverageFacade,ledgerPostingFacade,auditLogService,objectMapper,readTimeSeedPolicy,
            deviceCatalogRepository,questEventMapper,voucherMapper,lockMapper,appTrialLifecycleService,referralRewardService,streakPerkAvailability,null);
    }

    public ApiResult<Map<String, Object>> phases() {
        return phases(coverageFacade::overviewSnapshot);
    }

    private ApiResult<Map<String, Object>> phases(Supplier<TreasuryCoverageSnapshot> coverageRead) {
        ensurePhaseSeedData();
        ensureWithdrawGateSeedData();
        List<String> keys = new ArrayList<>(RHYTHM_READ_KEYS);
        keys.addAll(List.of(CONTROL_PREFIX + "pin", CONTROL_PREFIX + "override",
                SUNSET_EXCLUSIONS_KEY, WITHDRAW_MIN_BALANCE_KEY, WITHDRAW_HOLD_DAYS_KEY));
        // The schedule is bounded. Fetch every allowed month with its controlling rhythm in one read.
        int maxMonths = java.util.Collections.max(RHYTHM_TOTAL_OPTIONS);
        for (int month = 1; month <= maxMonths; month++) {
            for (String key : PHASE_DIAL_KEYS) keys.add(monthDialConfigKey(month, key));
            keys.add(monthDialConfigKey(month, COMPLIANCE_REVIEW_THRESHOLD_DIAL));
        }
        Map<String, String> values = configFacade.activeValuesByKeys(keys);
        int totalMonths = rhythmTotalMonths(values);
        int currentMonth = rhythmCurrentMonth(values, totalMonths);
        Map<String, Object> rhythm = rhythmOverview(values, totalMonths, currentMonth);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H1");
        response.put("currentMonth", currentMonth);
        response.put("currentPhase", rhythm.get("currentPhase"));
        response.put("rhythm", rhythm);
        response.put("rhythmState", rhythm.get("rhythmState"));
        response.put("schedule", rhythm.get("schedule"));
        response.put("phaseConfig", phaseConfig(values));
        Map<String, Object> activeDials = activeDials(currentMonth, values);
        response.put("dialCount", activeDials.size());
        response.put("activeDials", activeDials);
        response.put("monthlyDials", monthlyDials(currentMonth, totalMonths, values));
        response.put("controls", phaseControls(values));
        response.put("overrides", phaseOverrides());
        response.put("attribution", phaseAttribution());
        response.put("coverage", coverage(coverageRead.get()));
        response.put("withdrawNexGate", withdrawGate(values).getData());
        response.put("retiredDials", List.copyOf(RETIRED_KEYS));
        response.put("sunsetExclusions", sunsetExclusions(values));
        response.put("sources", List.of("nx_config_item:" + PHASE_CONFIG_KEY, "nx_config_item:" + SUNSET_EXCLUSIONS_KEY, "nx_config_item:growth.*"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> rhythm() {
        ensureRhythmSeedData();
        var values = configFacade.activeValuesByKeys(RHYTHM_READ_KEYS);
        int total = rhythmTotalMonths(values);
        return ApiResult.ok(rhythmOverview(values, total, rhythmCurrentMonth(values, total)));
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateRhythmParam(
            String idempotencyKey,
            String paramKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        ensureRhythmSeedData();
        try {
            if (questEventMapper.isEmpty()
                    || !"H1_RHYTHM".equals(questEventMapper.get().lockGrowthMutation("H1_RHYTHM"))) {
                return validation("H1_RHYTHM_MUTEX_UNAVAILABLE");
            }
            String normalizedKey = normalizeRhythmParamKey(paramKey);
            int totalMonths = rhythmTotalMonths();
            String normalizedValue = normalizeRhythmValue(normalizedKey, request.value(), totalMonths);
            int storedCurrentMonth = storedRhythmCurrentMonth();
            String configKey = rhythmConfigKey(normalizedKey);
            if ("currentMonth".equals(normalizedKey)) {
                int nextMonth = Integer.parseInt(normalizedValue);
                if (monthTransitionAmplifiesPayout(storedCurrentMonth, nextMonth) && coverageBelowRedline()) {
                    return coverageRedline();
                }
            }
            if ("totalMonths".equals(normalizedKey)) {
                int nextTotalMonths = Integer.parseInt(normalizedValue);
                int mirroredMonth = Math.min(storedCurrentMonth, nextTotalMonths);
                if (mirroredMonth > 0
                        && monthTransitionAmplifiesPayout(storedCurrentMonth, mirroredMonth)
                        && coverageBelowRedline()) {
                    return coverageRedline();
                }
            }
            configFacade.upsertAdminValue(configKey, normalizedValue, "NUMBER", "growth", "H1 rhythm state");
            if ("currentMonth".equals(normalizedKey)) {
                int nextMonth = Integer.parseInt(normalizedValue);
                configFacade.upsertAdminValue(CURRENT_MONTH_KEY, normalizedValue, "NUMBER", "growth", "H1 rhythm current month mirror");
                configFacade.upsertAdminValue(
                        CURRENT_PHASE_KEY,
                        phaseForRhythmMonth(nextMonth, totalMonths),
                        "STRING",
                        "growth",
                        "H1 rhythm current phase mirror");
                syncActivePhaseDialsFromMonth(nextMonth);
            }
            if ("totalMonths".equals(normalizedKey)) {
                int nextTotalMonths = Integer.parseInt(normalizedValue);
                int mirroredMonth = Math.min(storedCurrentMonth, nextTotalMonths);
                if (storedCurrentMonth > nextTotalMonths) {
                    configFacade.upsertAdminValue(RHYTHM_CURRENT_MONTH_KEY, normalizedValue, "NUMBER", "growth", "H1 rhythm current month clamp");
                    configFacade.upsertAdminValue(CURRENT_MONTH_KEY, normalizedValue, "NUMBER", "growth", "H1 rhythm current month mirror");
                }
                configFacade.upsertAdminValue(
                        CURRENT_PHASE_KEY,
                        phaseForRhythmMonth(mirroredMonth, nextTotalMonths),
                        "STRING",
                        "growth",
                        "H1 rhythm current phase mirror");
                if (mirroredMonth > 0) {
                    syncActivePhaseDialsFromMonth(mirroredMonth);
                }
            }
            audit("H1_RHYTHM_CHANGED", "GROWTH_RHYTHM", configKey, request.operator(), Map.of(
                    "key", normalizedKey,
                    "value", normalizedValue,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return rhythm();
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updatePhaseDial(
            String idempotencyKey,
            String dialKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        String normalizedKey = normalizePhaseDialKey(dialKey);
        if (RETIRED_KEYS.contains(normalizedKey)) {
            return retiredFeature();
        }
        int month = currentMonth();
        requireH1DialUnlocked(month, normalizedKey);
        String configKey = phaseDialConfigKey(normalizedKey);
        BigDecimal fallback = month > 0
                ? lockedPhaseDialValue(monthDialConfigKey(month, normalizedKey), normalizedKey, null) : null;
        BigDecimal oldValue = lockedPhaseDialValue(configKey, normalizedKey, fallback);
        BigDecimal newValue = normalizePhaseDialValue(normalizedKey, request.value());
        if (oldValue == null || amplifiesPhasePayout(normalizedKey, oldValue, newValue)) {
            requireH1DialApproval();
            if (coverageBelowRedline()) return coverageRedline();
        }
        writeActivePhaseDial(normalizedKey, newValue);
        audit("H1_PHASE_DIAL_CHANGED", "GROWTH_PHASE_DIAL", configKey, request.operator(), row(
                "key", normalizedKey,
                "oldValue", oldValue,
                "newValue", newValue,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return phases(coverageFacade::snapshot);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updatePhaseMonthDial(
            String idempotencyKey,
            int month,
            String dialKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (month < 1 || month > rhythmTotalMonths()) {
            return validation("MONTH_OUT_OF_RANGE");
        }
        boolean complianceThreshold = COMPLIANCE_REVIEW_THRESHOLD_DIAL.equals(dialKey);
        String normalizedKey = complianceThreshold ? dialKey : normalizePhaseDialKey(dialKey);
        if (RETIRED_KEYS.contains(normalizedKey)) {
            return retiredFeature();
        }
        requireH1DialUnlocked(month, normalizedKey);
        String configKey = monthDialConfigKey(month, normalizedKey);
        BigDecimal oldValue = complianceThreshold
                ? GrowthRhythmSnapshot.parseComplianceReviewThreshold(configFacade.activeValueForUpdate(configKey).orElse(null))
                : lockedPhaseDialValue(configKey, normalizedKey, null);
        if (complianceThreshold && oldValue == null) return ApiResult.fail(503, "H1_COMPLIANCE_THRESHOLD_UNAVAILABLE");
        if (complianceThreshold && GrowthRhythmSnapshot.parseComplianceReviewThreshold(request.value()) == null) {
            return validation("H1_COMPLIANCE_THRESHOLD_INVALID");
        }
        BigDecimal newValue = normalizePhaseDialValue(normalizedKey, request.value());
        boolean currentMonth = month == currentMonth();
        boolean amplifies = oldValue == null || amplifiesPhasePayout(normalizedKey, oldValue, newValue);
        if (!complianceThreshold && currentMonth) {
            // The legacy global dial can differ from the saved monthly value.
            BigDecimal activeValue = lockedPhaseDialValue(phaseDialConfigKey(normalizedKey), normalizedKey, oldValue);
            amplifies |= activeValue == null || amplifiesPhasePayout(normalizedKey, activeValue, newValue);
        }
        if (amplifies) {
            requireH1DialApproval();
            if (coverageBelowRedline()) return coverageRedline();
        }
        configFacade.upsertAdminValue(configKey, newValue.toPlainString(), "NUMBER", "growth", "H1 monthly phase dial");
        if (currentMonth && !complianceThreshold) {
            writeActivePhaseDial(normalizedKey, newValue);
        }
        audit("H1_MONTH_DIAL_CHANGED", "GROWTH_PHASE_MONTH_DIAL", configKey, request.operator(), row(
                "month", month,
                "key", normalizedKey,
                "oldValue", oldValue,
                "newValue", newValue,
                "currentMonth", currentMonth,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return phases(coverageFacade::snapshot);
    }

    private BigDecimal lockedPhaseDialValue(String configKey, String dialKey, BigDecimal fallback) {
        var value = configFacade.activeValueForUpdate(configKey);
        if (value.isEmpty()) return fallback;
        String raw = value.get();
        try {
            BigDecimal stored = new BigDecimal(raw.trim());
            if (stored.compareTo(normalizePhaseDialValue(dialKey, raw)) == 0) return stored;
        } catch (IllegalArgumentException invalidStoredValue) {
            // An invalid stored value does not establish a safe direction for a direct change.
        }
        return null;
    }

    private void requireH1DialUnlocked(int month, String dialKey) {
        if (!A2ReplayContext.isReplaying() && month > 0
                && lockMapper.countActiveByTarget("H", "growth_phase_dial", month + ":" + dialKey) > 0) {
            throw new BizException(409, "OBJECT_LOCKED_BY_A2");
        }
    }

    private void requireH1DialApproval() {
        if (!A2ReplayContext.isReplaying()) {
            throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
        }
    }

    public BigDecimal complianceThresholdBeforeIncrease(int month, BigDecimal proposed) {
        if (month < 1 || month > rhythmTotalMonths()) throw new BizException(422, "MONTH_OUT_OF_RANGE");
        BigDecimal current = monthDialValue(month, COMPLIANCE_REVIEW_THRESHOLD_DIAL);
        if (current == null) throw new BizException(503, "H1_COMPLIANCE_THRESHOLD_UNAVAILABLE");
        if (proposed.compareTo(current) <= 0) throw new BizException(422, "H1_COMPLIANCE_THRESHOLD_INCREASE_REQUIRED");
        if (coverageBelowRedline()) throw new BizException(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        return current;
    }

    public ApiResult<Map<String, Object>> updatePhaseControl(
            String idempotencyKey,
            String controlKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedKey = requireText(controlKey, "Phase control key is required");
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("H", "growth_phase_control", normalizedKey) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        if (!PHASE_CONTROL_KEYS.contains(normalizedKey)) {
            return validation("PHASE_CONTROL_KEY_INVALID");
        }
        if (!StringUtils.hasText(request.value())) {
            return validation("VALUE_REQUIRED");
        }
        String value = request.value().trim();
        String configKey = CONTROL_PREFIX + normalizedKey;
        configFacade.upsertAdminValue(configKey, value, "STRING", "growth", "H1 phase control");
        audit("H1_PHASE_CONTROL_CHANGED", "GROWTH_PHASE_CONTROL", configKey, request.operator(), Map.of(
                "key", normalizedKey,
                "value", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return phases(coverageFacade::snapshot);
    }

    public ApiResult<Map<String, Object>> updatePhaseOverride(
            String idempotencyKey,
            String overrideId,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedId = requireText(overrideId, "Phase override id is required");
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("H", "growth_phase_override", normalizedId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        if (!normalizedId.matches("[A-Za-z0-9_-]+")) {
            return validation("PHASE_OVERRIDE_ID_INVALID");
        }
        Boolean disabled = parseBooleanValue(request.value());
        if (disabled == null) {
            return validation("BOOLEAN_VALUE_INVALID");
        }
        String configKey = OVERRIDE_PREFIX + normalizedId + ".disabled";
        configFacade.upsertAdminValue(configKey, disabled.toString(), "BOOLEAN", "growth", "H1 phase override state");
        audit("H1_PHASE_OVERRIDE_CHANGED", "GROWTH_PHASE_OVERRIDE", configKey, request.operator(), Map.of(
                "overrideId", normalizedId,
                "disabled", disabled,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return phases(coverageFacade::snapshot);
    }

    public ApiResult<Map<String, Object>> trials() {
        return trials(1, 100, false);
    }

    public ApiResult<Map<String, Object>> trials(int requestedPageNum, int requestedPageSize) {
        return trials(requestedPageNum, requestedPageSize, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private TrialPurchaseOptions trialPurchaseOptions;

    public ApiResult<Map<String, Object>> replaceTrialPurchaseOptions(TrialPurchaseOptions.ReplaceRequest request) {
        return trialPurchaseOptions.replace(request);
    }

    private ApiResult<Map<String, Object>> trials(int requestedPageNum, int requestedPageSize, boolean includePendingApproval) {
        int pageNum = Math.max(1, requestedPageNum);
        int pageSize = Math.max(1, Math.min(requestedPageSize, 100));
        long totalSessions = growthCount(GrowthQuestEventMapper::countTrialSessions);
        List<Map<String, Object>> trialProducts = trialProductOptions();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H2");
        response.put("stats", trialStats());
        response.put("modelA", trialModelA());
        response.put("params", trialParams(trialProducts));
        response.put("trialProducts", trialProducts);
        if (trialPurchaseOptions != null) {
            String target = canonicalTrialProductId(trialParamCurrentValue("trialProductId", ""));
            response.putAll(trialPurchaseOptions.adminView(target));
        }
        response.put("gates", trialGates());
        response.put("states", trialStates());
        var sessions = trialSessions(pageNum, pageSize);
        response.put("sessions", includePendingApproval ? withPendingTrialApprovals(sessions) : sessions);
        response.put("sessionsPage", Map.of(
                "total", totalSessions,
                "pageNum", pageNum,
                "pageSize", pageSize));
        response.put("j1TrialGate", trialKillSwitch());
        response.put("serverOnlyFields", List.of("chargeFailRate"));
        response.put("coverage", coverage());
        response.put("sources", List.of(
                "nx_growth_trial_policy",
                "nx_growth_trial_daily_quota",
                "nx_growth_trial_gate",
                "nx_trial_claim",
                "nx_config_item:" + TRIAL_KILLSWITCH_KEY));
        return ApiResult.ok(response);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateTrialParam(
            String idempotencyKey,
            String paramKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (RETIRED_TRIAL_AUTO_PUSH_KEYS.contains(paramKey == null ? "" : paramKey.trim())) {
            return validation("TRIAL_AUTO_PUSH_CONFIG_RETIRED");
        }
        String key = normalizeTrialParamKey(paramKey);
        if (Set.of("phaseOpen", "trialPriceUSD", "autoChargeAtEnd", "chargeFailRate", "actualSeatsLeftToday").contains(key)) {
            return validation("TRIAL_PARAM_READONLY");
        }
        if ("trialProductId".equals(key)) {
            return updateTrialProduct(idempotencyKey, request);
        }
        String value;
        try {
            value = normalizeTrialParamValue(key, request.value());
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        boolean serverOnly = "chargeFailRate".equals(key);
        ensureGrowthBusinessTables();
        if (questEventMapper.isEmpty()) {
            return validation("TRIAL_POLICY_BUSINESS_TABLE_UNAVAILABLE");
        }
        if ("trialOffsetCapUSD".equals(key) && request.expectedValue()!=null &&
                !request.expectedValue().trim().equals(questEventMapper.get().lockTrialPolicyValue(key))) {
            return ApiResult.fail(409,"TRIAL_PARAM_CHANGED");
        }
        questEventMapper.get().upsertTrialPolicyValue(
                key,
                value,
                trialParamValueType(key),
                trialParamHot(key),
                trialParamSection(key),
                serverOnly,
                TRIAL_PARAM_KEYS.indexOf(key));
        audit("H2_TRIAL_PARAM_CHANGED", "TRIAL_PARAM", key, request.operator(), Map.of(
                "key", key,
                "newValue", serverOnly ? "MASKED_SERVER_ONLY" : value,
                "serverOnly", serverOnly,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = trials().getData();
        response.put("updated", Map.of(
                "key", key,
                "source", "nx_growth_trial_policy",
                "value", serverOnly ? "•••(server only)" : value,
                "serverOnly", serverOnly));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> cancelTrialSession(
            String idempotencyKey,
            String sessionId,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String sid = normalizeTrialSessionId(sessionId);
        if (trialSessionLockedByApproval(sid)) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (questEventMapper.isEmpty()) {
            return validation("TRIAL_SESSION_BUSINESS_TABLE_UNAVAILABLE");
        }
        Map<String, Object> locked = questEventMapper.get().lockTrialSession(sid);
        if (locked == null || locked.isEmpty()) {
            return validation("TRIAL_SESSION_NOT_FOUND");
        }
        String state = String.valueOf(locked.get("state")).toLowerCase(Locale.ROOT);
        if (TRIAL_TERMINAL_STATES.contains(state)) {
            return invalidState("TRIAL_SESSION_ALREADY_TERMINAL");
        }
        Long userId = locked.get("userId") instanceof Number number ? number.longValue() : null;
        if (userId == null || userId <= 0) {
            return validation("TRIAL_SESSION_USER_INVALID");
        }
        if (appTrialLifecycleService != null) {
            ApiResult<Map<String, Object>> lifecycle =
                    appTrialLifecycleService.cancelFromOps(userId, idempotencyKey);
            if (lifecycle.getCode() != 0) {
                return lifecycle;
            }
            audit("H2_TRIAL_SESSION_CANCELLED", "TRIAL_SESSION", sid, request.operator(), Map.of(
                    "sessionId", sid,
                    "userId", userId,
                    "oldState", state,
                    "newState", "cancelled",
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim(),
                    "lifecycle", lifecycle.getData()));
            Map<String, Object> response = trials().getData();
            response.put("updated", Map.of("sessionId", sid, "state", "cancelled"));
            return ApiResult.ok(response);
        }
        if (questEventMapper.get().transitionTrialSessionStatus(sid, "CANCELLED") != 1) {
            return invalidState("TRIAL_SESSION_STATE_CONFLICT");
        }
        audit("H2_TRIAL_SESSION_CANCELLED", "TRIAL_SESSION", sid, request.operator(), Map.of(
                "sessionId", sid,
                "oldState", state,
                "newState", "cancelled",
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = trials().getData();
        response.put("updated", Map.of("sessionId", sid, "state", "cancelled"));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> chargeTrialSession(
            String idempotencyKey,
            String sessionId,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return ApiResult.fail(410, "TRIAL_EXPLICIT_PURCHASE_REQUIRED");
    }

    public ApiResult<Map<String, Object>> questEventCreateCandidates() {
        if (questEventMapper.isEmpty()) {
            return ApiResult.fail(503, "QUEST_EVENT_BUSINESS_TABLE_UNAVAILABLE");
        }
        var mapper = questEventMapper.get();
        var candidates = H4EventRuleService.CODES.stream().sorted()
                .map(code -> Map.of("id", code, "occupied", mapper.countReservedEventId(code) > 0))
                .toList();
        return ApiResult.ok(Map.of("candidates", candidates));
    }

    public ApiResult<Map<String, Object>> questEvents() {
        ensureQuestEventSeedData();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H3_H4");
        response.put("rewardAsset", "UVT");
        response.put("h3Stats", questStats());
        response.put("h4Stats", eventStats());
        response.put("dayOneRewardTierBasis", "CLAIM_TIME");
        response.put("dayOneRewardTierNote", "奖励档位按领取时刻与冻结任务窗口计算；完成任务本身不锁定金额。");
        response.put("dayOneEligibilityHours", questConfig("dayOne.eligibilityHours"));
        response.put("dayOneTriReward", questConfig("dayOne.triReward"));
        response.put("dayOneTasks", dayOneTasks());
        response.put("dayOneStates", dayOneStates());
        response.put("weeklyTier1", weeklyTier1());
        response.put("weeklyTier2", weeklyTier2());
        response.put("weeklyMultipliers", weeklyMultipliers());
        response.put("monthlyMissions", monthlyMissions());
        response.put("taskMonitor", taskMonitor());
        response.put("taskContracts", taskContracts());
        var localized = localizedContent();
        response.put("contentLocales", localized);
        response.put("phaseMultiplierReadonly", phaseMultiplierReadonly());
        response.put("events", questEventsList(localizedBranch(localized, "event")));
        response.put("eventStates", eventStateLegend());
        response.put("wheelTiers", wheelTiers());
        response.put("wheelSignature", wheelPoolSignature());
        response.put("wheelEvUsd", wheelEvUsd());
        response.put("wheelEvByAsset", wheelEvByAsset());
        response.put("wheelAwardsToday", wheelAwardsToday());
        response.put("wheelGuards", wheelGuards());
        response.put("trackables", trackables());
        response.put("coverage", coverage());
        response.put("pointsSystemStatus", "SUNSET_HISTORY_ONLY");
        response.put("disabledOutputs", List.of("已退役权益写入", "已退役积分账本写入"));
        response.put("sources", List.of(
                "nx_mission",
                "nx_user_mission",
                "nx_monthly_challenge",
                "nx_growth_promo_banner",
                "nx_event_quest",
                "nx_user_event_quest",
                "nx_growth_wheel_tier",
                "nx_growth_wheel_guard"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> questTasks() {
        Map<String, Object> response = new LinkedHashMap<>(questEvents().getData());
        List.of("h4Stats", "events", "eventStates", "wheelTiers", "wheelSignature", "wheelEvUsd",
                        "wheelGuards", "trackables")
                .forEach(response::remove);
        response.put("domain", "H3");
        response.put("eventBindings", growthRows(GrowthQuestEventMapper::questEventBindings));
        return ApiResult.ok(response);
    }

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private ffdd.opsconsole.platform.application.PlatformExperienceConfigService h3Experience;

    /** GET-only task read: attaches pending H3 config approvals without changing mutation receipts. */
    public ApiResult<Map<String, Object>> questTasksForRead() {
        var response = withPendingH3Approvals(questTasksWithOperatingStats().getData());
        response.put("productActionTargets", h3StorefrontTargets.list());
        return ApiResult.ok(response);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> withPendingH3Approvals(Map<String, Object> response) {
        if (pendingApprovalProjection == null) {
            throw new IllegalStateException("PENDING_APPROVAL_PROJECTION_UNAVAILABLE");
        }
        List<Map<String, Object>> dayOne = (List<Map<String, Object>>) response.get("dayOneTasks");
        List<Map<String, Object>> weeklyTier1 = (List<Map<String, Object>>) response.get("weeklyTier1");
        List<Map<String, Object>> weeklyTier2 = (List<Map<String, Object>>) response.get("weeklyTier2");
        List<Map<String, Object>> taskContracts = (List<Map<String, Object>>) response.get("taskContracts");
        List<Map<String, Object>> monthlyMissions = (List<Map<String, Object>>) response.get("monthlyMissions");
        Set<String> keys = new LinkedHashSet<>(H3_PENDING_CONFIG_KEYS);
        for (List<Map<String, Object>> rows : List.of(dayOne, weeklyTier1, weeklyTier2, taskContracts)) {
            for (Map<String, Object> row : rows) {
                Object code = row.get("taskCode") == null ? row.get("missionCode") : row.get("taskCode");
                if (code instanceof String text && text.matches("[A-Za-z0-9_-]{2,64}")) {
                    keys.add("mission." + text + ".reward");
                }
            }
        }
        for (Map<String, Object> row : monthlyMissions) {
            Object code = row.get("taskCode");
            if (code instanceof String text && text.matches("[A-Za-z0-9_-]{2,64}")) {
                keys.add("monthly." + text + ".reward");
            }
        }
        Map<String, PendingApprovalProjection.H3PendingApproval> pending =
                pendingApprovalProjection.readH3Configs(keys);
        var names = h3MissionCopy(configFacade.activeValue("growth.content.localized"));
        response.put("dayOneTasks", withH3TaskPending(dayOne, "taskCode", pending, names));
        response.put("weeklyTier1", withH3TaskPending(weeklyTier1, "taskCode", pending, names));
        response.put("weeklyTier2", withH3TaskPending(weeklyTier2, "taskCode", pending, names));
        response.put("taskContracts", withH3TaskPending(taskContracts, "missionCode", pending, names));
        Map<String, Object> configs = new LinkedHashMap<>();
        keys.forEach(key -> configs.put(key, pending.get(key)));
        response.put("pendingApprovals", configs);
        response.put("pendingMissionCreations", pendingApprovalProjection.readH3MissionCreations());
        return response;
    }

    private List<Map<String, Object>> withH3TaskPending(
            List<Map<String, Object>> rows, String codeField,
            Map<String, PendingApprovalProjection.H3PendingApproval> pending, com.fasterxml.jackson.databind.JsonNode names) {
        return rows.stream().map(row -> {
            Map<String, Object> projected = new LinkedHashMap<>(row);
            Object code = row.get(codeField);
            projected.put("pendingApproval", code instanceof String text
                    ? pending.get("mission." + text + ".reward") : null);
            if (code instanceof String text) projected.put("missionNames", h3MissionNames(names, text));
            return projected;
        }).toList();
    }

    private com.fasterxml.jackson.databind.JsonNode h3MissionCopy(java.util.Optional<String> config) {
        if (config.isEmpty()) return objectMapper.createObjectNode();
        try {
            var copy = objectMapper.readTree(config.get());
            if (copy != null && copy.isObject()) return copy.path("mission");
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            // Never publish a name from a malformed translation catalogue.
        }
        throw new BizException(503, "H3_MISSION_COPY_UNAVAILABLE");
    }

    private Map<String, String> h3MissionNames(com.fasterxml.jackson.databind.JsonNode names, String code) {
        Map<String, String> group = new LinkedHashMap<>();
        for (String language : ffdd.opsconsole.shared.i18n.InterfaceLanguages.CODES) {
            var field = names.path(code).path(language).path("name");
            if (field.isTextual() && ffdd.opsconsole.content.domain.I18nCopyQuality.hasCopyText(field.textValue())) {
                group.put(language, field.textValue());
            }
        }
        return group;
    }

    /** Operating aggregates belong to the H3 GET, not to the existing mutation receipts. */
    @SuppressWarnings("unchecked")
    public ApiResult<Map<String, Object>> questTasksWithOperatingStats() {
        Map<String, Object> response = questTasks().getData();
        Map<String, Object> stats = new LinkedHashMap<>((Map<String, Object>) response.get("h3Stats"));
        response.put("h3Stats", stats);
        List.of("dayOneRate24h", "dayOneRateGrace", "weeklyDone", "t1Done", "t2Done",
                "weeklyNex", "monthlyInflight").forEach(key -> stats.put(key, null));
        stats.put("operatingStatsComplete", false);
        stats.put("monthlyInflightAvailable", false);
        stats.put("monthlyInflightReason", "MONTHLY_PROGRESS_WRITER_UNAVAILABLE");
        stats.put("dayOneRateBasis", "CLOSED_REGISTERED_V1_COHORT_POSTED_UVT_CLAIM");
        stats.put("dayOneRateUnit", "PERCENT");
        stats.put("weeklyNexAsset", "UVT");
        stats.put("userScope", "RECORDED_NON_SANDBOX_USERS");
        if (questEventMapper.isEmpty()) {
            stats.put("operatingStatsAvailable", false);
            stats.put("operatingStatsReason", "MAPPER_UNAVAILABLE");
            return ApiResult.ok(response);
        }
        Instant asOf = Instant.now();
        var calendar = BusinessCalendar.growthTeam();
        var businessDate = calendar.dateAt(asOf);
        LocalDateTime through = LocalDateTime.ofInstant(asOf, BusinessCalendar.STORAGE_ZONE);
        LocalDateTime from = calendar.storageStart(businessDate.minusDays(businessDate.getDayOfWeek().getValue() - 1L));
        var mapper = questEventMapper.get();
        var claims = mapper.h3ClaimCounts(through);
        var completions = mapper.h3CompletionCounts(from, through, calendar.weekKey(through));
        var paid = mapper.h3PaidAssets(from, through);
        LocalDateTime monthFrom = calendar.storageStart(businessDate.withDayOfMonth(1));
        long monthlyParticipants = mapper.h3MonthlyParticipants(monthFrom, through);
        stats.put("monthlyInflight", monthlyParticipants);
        stats.put("monthlyInflightAvailable", true);
        stats.put("monthlyInflightReason", null);
        stats.put("monthlyParticipantsBasis", "nx_user_mission + nx_user_event_quest created_at in current business month; non-sandbox distinct users");
        stats.put("monthlyWindowFromStorage", monthFrom);
        stats.put("asOf", asOf);
        stats.put("weekTimeZone", calendar.zoneAt(asOf).getId());
        stats.put("storageTimeZone", BusinessCalendar.STORAGE_ZONE.getId());
        stats.put("weekFromStorage", from);
        stats.put("weekUntilExclusiveStorage", through);
        stats.put("dayOneClaimTimeSource", "nx_wallet_ledger.created_at");
        stats.put("dayOneWindowSource", "nx_growth_day_one_instance");
        stats.put("dayOneClaimCounts", claims);
        stats.put("dayOneRate24h", h3ClaimPercent(claims.fullClaimed(), claims.fullEligible()));
        stats.put("dayOneRateGrace", h3ClaimPercent(claims.graceClaimed(), claims.graceEligible()));
        stats.put("dayOneRate24hAvailable", claims.fullEligible() > 0);
        stats.put("dayOneRateGraceAvailable", claims.graceEligible() > 0);
        stats.put("weeklyDone", completions.undatedCount() == 0 ? completions.completedCount() : null);
        stats.put("weeklyDoneAvailable", completions.undatedCount() == 0);
        stats.put("weeklyKnownDone", completions.completedCount());
        stats.put("weeklyUndatedCount", completions.undatedCount());
        boolean tiersAvailable = completions.undatedCount() == 0 && completions.unknownTierCount() == 0;
        stats.put("t1Done", tiersAvailable ? completions.tier1Count() : null);
        stats.put("t2Done", tiersAvailable ? completions.tier2Count() : null);
        stats.put("weeklyUnknownTierCount", completions.unknownTierCount());
        stats.put("weeklyCompletionTimeSource", "nx_user_mission.completed_at");
        stats.put("weeklyTierSource", "nx_growth_weekly_definition_item.layer");
        stats.put("weeklyPaidByAsset", paid);
        stats.put("weeklyNex", paid.stream().filter(row -> "UVT".equals(row.asset()))
                .map(GrowthQuestEventMapper.H3PaidAsset::amount).reduce(BigDecimal.ZERO, BigDecimal::add));
        stats.put("weeklyPaidSource", "nx_wallet_ledger.QUEST_REWARD.IN.POSTED");
        stats.put("operatingStatsAvailable", true);
        return ApiResult.ok(response);
    }

    private BigDecimal h3ClaimPercent(long claimed, long eligible) {
        return eligible == 0 ? null : BigDecimal.valueOf(claimed).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(eligible), 2, RoundingMode.HALF_UP);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> createQuestEventBinding(String idempotencyKey, String bindingCode, GrowthQuestEventBindingRequest request) {
        return mutateQuestEventBinding(idempotencyKey, bindingCode, request, "created", false, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateQuestEventBinding(String idempotencyKey, String bindingCode, GrowthQuestEventBindingRequest request) {
        return mutateQuestEventBinding(idempotencyKey, bindingCode, request, "updated", true, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> deleteQuestEventBinding(String idempotencyKey, String bindingCode, GrowthQuestEventBindingRequest request) {
        return mutateQuestEventBinding(idempotencyKey, bindingCode, request, "deleted", true, true);
    }

    private ApiResult<Map<String, Object>> mutateQuestEventBinding(
            String key, String rawCode, GrowthQuestEventBindingRequest request,
            String action, boolean exists, boolean deleting) {
        ApiResult<Map<String, Object>> guard = requireCommand(key, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            GrowthQuestEventMapper mapper = questEventMapper.get();
            mapper.ensureH3ConfigMutex();
            if (!"H3_CONFIG".equals(mapper.lockH3ConfigMutex())) return validation("H3_CONFIG_LOCK_UNAVAILABLE");
            String code = normalizePlainText(rawCode, 48);
            if (!code.matches("[A-Z0-9_-]{2,48}")) throw new IllegalArgumentException("H3_BINDING_CODE_INVALID");
            Map<String, Object> current = mapper.lockQuestEventBinding(code);
            if (exists && current == null) return validation("H3_BINDING_NOT_FOUND");
            if (!exists && current != null) return validation("H3_BINDING_EXISTS");

            String expectedProducer = null;
            String expectedEventType = null;
            String expectedQuestCode = null;
            String expectedUserIdField = null;
            int expectedStatus = -1;
            if (exists) {
                String currentProducer = stringValue(current.get("producer"), "");
                String requestedProducer = normalizePlainText(request.expectedProducer(), 32);
                expectedProducer = currentProducer.equals(requestedProducer)
                        ? currentProducer : requestedProducer.toUpperCase(Locale.ROOT);
                expectedEventType = normalizePlainText(request.expectedEventType(), 128);
                expectedQuestCode = normalizeMissionCode(request.expectedQuestCode());
                expectedUserIdField = normalizePlainText(request.expectedUserIdField(), 64);
                if (request.expectedEnabled() == null) throw new IllegalArgumentException("H3_BINDING_EXPECTED_STATUS_REQUIRED");
                expectedStatus = request.expectedEnabled() ? 1 : 0;
                if (!expectedProducer.equals(currentProducer)
                        || !expectedEventType.equals(stringValue(current.get("eventType"), ""))
                        || !expectedQuestCode.equals(stringValue(current.get("questCode"), ""))
                        || !expectedUserIdField.equals(stringValue(current.get("userIdField"), ""))
                        || expectedStatus != intValue(current.get("status"), -1)) {
                    return ApiResult.fail(409, "H3_BINDING_STALE");
                }
            }

            Map<String, Object> before = exists ? bindingSnapshot(current) : Map.of();
            if (deleting) {
                requireDayOneBindingRetained(mapper, current);
                if (mapper.deleteQuestEventBindingCas(code, expectedProducer, expectedEventType, expectedQuestCode,
                        expectedUserIdField, expectedStatus) != 1) return ApiResult.fail(409, "H3_BINDING_STALE");
            } else {
                String producer = normalizePlainText(request.producer(), 32).toUpperCase(Locale.ROOT);
                String eventType = normalizePlainText(request.eventType(), 128);
                String questCode = normalizeMissionCode(request.questCode());
                String userIdField = normalizePlainText(request.userIdField(), 64);
                int status = Boolean.TRUE.equals(request.enabled()) ? 1 : 0;
                String dayOneError = H3DayOneBindingPolicy.mismatch(producer, eventType, questCode, userIdField);
                if (status == 1 && dayOneError != null) throw new IllegalArgumentException(dayOneError);
                boolean disablingLegacyMismatch = status == 0 && expectedStatus == 1 && dayOneError != null
                        && producer.equalsIgnoreCase(expectedProducer) && eventType.equals(expectedEventType)
                        && questCode.equals(expectedQuestCode) && userIdField.equals(expectedUserIdField);
                if (!disablingLegacyMismatch && (!H3_BINDING_EVENT_TYPES.getOrDefault(producer, Set.of()).contains(eventType)
                        || !H3_BINDING_USER_FIELDS.contains(userIdField))) {
                    throw new IllegalArgumentException("H3_BINDING_EVENT_INVALID");
                }
                if (status == 1 && "H3_STOREFRONT_THREE_PRODUCTS_VIEWED".equals(eventType)
                        && !("SYSTEM".equals(producer) && "weekly_t2_browse_store".equals(questCode)
                        && "user_id".equals(userIdField))) {
                    throw new IllegalArgumentException("H3_STOREFRONT_BINDING_INVALID");
                }
                if (status == 1 && (WEEKLY_SYSTEM_EVENTS.containsKey(questCode)
                        || WEEKLY_SYSTEM_EVENTS.containsValue(eventType))
                        && !("SYSTEM".equals(producer) && "user_id".equals(userIdField)
                        && eventType.equals(WEEKLY_SYSTEM_EVENTS.get(questCode)))) {
                    throw new IllegalArgumentException("H3_WEEKLY_BINDING_INVALID");
                }
                if (exists && (status != 1 || !questCode.equalsIgnoreCase(expectedQuestCode))) {
                    requireDayOneBindingRetained(mapper, current);
                }
                if (!disablingLegacyMismatch && mapper.activatableMissionByCode(questCode) != 1) {
                    throw new IllegalArgumentException("H3_BINDING_TARGET_NOT_ACTIVATABLE");
                }
                if (status == 1 && mapper.activeBindingSlotCount(producer, eventType, userIdField, code) > 0) {
                    throw new IllegalArgumentException("H3_BINDING_EVENT_ALREADY_MAPPED");
                }
                int changed = exists
                        ? mapper.updateQuestEventBindingCas(code, producer, eventType, questCode, userIdField, status,
                                expectedProducer, expectedEventType, expectedQuestCode, expectedUserIdField, expectedStatus)
                        : mapper.insertQuestEventBinding(code, producer, eventType, questCode, userIdField, status);
                if (changed != 1) return ApiResult.fail(409, "H3_BINDING_STALE");
            }
            Map<String, Object> after = deleting ? Map.of() : bindingSnapshot(mapper.lockQuestEventBinding(code));
            audit("H3_QUEST_EVENT_BINDING_" + action.toUpperCase(Locale.ROOT), "GROWTH_QUEST_EVENT_BINDING", code,
                    request.operator(), row("action", action, "before", before, "after", after,
                            "reason", request.reason().trim(), "idempotencyKey", key.trim()));
            Map<String, Object> response = questTasks().getData();
            response.put("updated", Map.of("bindingCode", code, "action", action));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    private void requireDayOneBindingRetained(GrowthQuestEventMapper mapper, Map<String, Object> current) {
        String questCode = stringValue(current.get("questCode"), "");
        if (intValue(current.get("status"), -1) != 1 || mapper.activeDayOneMissionCount(questCode) == 0) return;
        boolean legacyMismatch = H3DayOneBindingPolicy.hasFixedQuest(questCode) && !H3DayOneBindingPolicy.permits(
                stringValue(current.get("producer"), ""), stringValue(current.get("eventType"), ""),
                questCode, stringValue(current.get("userIdField"), ""));
        // Startup replay requires a raw row even when a legacy fixed task only has wrong bindings.
        int retainedCount = legacyMismatch ? mapper.activeBindingCountByQuestCode(questCode)
                : activeMissionBindingCount(mapper, questCode);
        if (retainedCount <= 1) {
            throw new IllegalArgumentException("H3_ACTIVE_DAY_ONE_BINDING_REQUIRED");
        }
    }

    private int activeMissionBindingCount(GrowthQuestEventMapper mapper, String questCode) {
        return H3DayOneBindingPolicy.hasFixedQuest(questCode)
                ? activeFixedDayOneBindings(mapper, List.of(questCode)).size()
                : mapper.activeBindingCountByQuestCode(questCode);
    }

    private List<GrowthQuestEventMapper.ActiveBindingRule> activeFixedDayOneBindings(
            GrowthQuestEventMapper mapper, List<String> questCodes) {
        return mapper.activeBindingRules(questCodes).stream().filter(binding -> H3DayOneBindingPolicy.permits(
                binding.producer(), binding.eventType(), binding.questCode(), binding.userIdField())).toList();
    }

    private Map<String, Object> bindingSnapshot(Map<String, Object> binding) {
        return row("producer", stringValue(binding.get("producer"), ""),
                "eventType", stringValue(binding.get("eventType"), ""),
                "questCode", stringValue(binding.get("questCode"), ""),
                "userIdField", stringValue(binding.get("userIdField"), ""),
                "enabled", intValue(binding.get("status"), 0) == 1);
    }

    public ApiResult<Map<String, Object>> questEventOverview() {
        Map<String, Object> response = new LinkedHashMap<>(questEvents().getData());
        List.of("h3Stats", "dayOneWindow", "dayOneWindowConfig", "dayOneTriReward", "dayOneTasks", "dayOneStates",
                        "weeklyTier1", "weeklyTier2", "weeklyChampionBonus", "weeklyMultipliers",
                        "monthlyMissions", "taskMonitor", "taskContracts", "promoBanner", "phaseMultiplierReadonly")
                .forEach(response::remove);
        response.put("domain", "H4");
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> createQuestEvent(
            String idempotencyKey,
            GrowthQuestEventRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        ApiResult<Map<String, Object>> trialGate = requireTrialGateForH4Mutation();
        if (trialGate != null) {
            return trialGate;
        }
        if (questEventMapper.isEmpty()) {
            return validation("QUEST_EVENT_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_EVENT".equals(questEventMapper.get().lockGrowthMutation("H4_EVENT"))) {
                return validation("H4_EVENT_MUTEX_UNAVAILABLE");
            }
            String id = normalizeNewEventId(request.id());
            if (questEventMapper.get().countReservedEventId(id) > 0) {
                return ApiResult.fail(409, "EVENT_ALREADY_EXISTS");
            }
            String name = normalizePlainText(request.name(), 128);
            String kind = normalizePlainText(StringUtils.hasText(request.kind()) ? request.kind() : "discount", 64)
                    .toLowerCase(Locale.ROOT);
            if (!EVENT_KINDS.contains(kind)) {
                return validation("EVENT_KIND_INVALID");
            }
            int requestedTarget = Optional.ofNullable(request.targetValue()).orElse(1);
            if (requestedTarget < 1 || requestedTarget > 1_000_000_000) {
                return validation("EVENT_TARGET_VALUE_INVALID");
            }
            boolean wheelEvent = "wheel".equals(kind);
            if (wheelEvent && questEventMapper.get().lockExistingWheelEvent() != null) {
                return validation("EVENT_WHEEL_SINGLETON");
            }
            String state = h4EventRules == null ? normalizeEventState(request.state()) : "upcoming";
            String reward = wheelEvent
                    ? "Wheel pool award"
                    : normalizePlainText(StringUtils.hasText(request.reward()) ? request.reward() : "0 UVT", 128);
            boolean ruleManaged = supportsH4EventRules(id);
            // H4 economic terms live in the disabled rule draft, not in display copy.
            String rewardType = wheelEvent || ruleManaged ? "UVT" : eventRewardAsset(reward);
            BigDecimal rewardAmount = wheelEvent || ruleManaged ? BigDecimal.ZERO : rewardFlow(reward);
            if (!wheelEvent && !ruleManaged && rewardAmount.signum() <= 0) {
                return validation("EVENT_REWARD_INVALID");
            }
            boolean featured = h4EventRules == null && Boolean.TRUE.equals(request.featured());
            if (featured && !"ongoing".equals(state)) {
                return validation("EVENT_FEATURED_REQUIRES_ONGOING");
            }
            if (featured && questEventsList().stream()
                    .filter(row -> truthy(row.get("featured")))
                    .filter(row -> "ongoing".equals(row.get("state")))
                    .anyMatch(row -> !id.equals(row.get("id")))) {
                return validation("EVENT_FEATURED_UNIQUE_VIOLATION");
            }
            if (rewardAmount.compareTo(BigDecimal.ZERO) > 0 && coverageBelowRedline()) {
                return coverageRedline();
            }
            boolean trackable = !wheelEvent && Boolean.TRUE.equals(request.trackable());
            int targetValue = trackable ? requestedTarget : 0;
            String geo = StringUtils.hasText(request.geo()) ? normalizePlainText(request.geo(), 64) : "";
            String href = StringUtils.hasText(request.href()) ? normalizePlainText(request.href(), 255) : "";
            if (StringUtils.hasText(href) && !href.matches("^/pages/[A-Za-z0-9_./-]+$")) {
                return validation("EVENT_HREF_INVALID");
            }
            LocalDateTime startsAt = request.startsAt();
            LocalDateTime endsAt = request.endsAt();
            if (startsAt != null && endsAt != null && !endsAt.isAfter(startsAt)) {
                return validation("EVENT_TIME_WINDOW_INVALID");
            }
            // Direct creation as ongoing is publication too; use the same gate as a status transition.
            if ("ongoing".equals(state)) {
                var localized = eventPublicationContent(id, false,
                        H4EventRuleService.publicationFields(kind, false, rewardType, rewardAmount));
                if (localized != null) return localized;
            }
            if (!H4EventRuleService.CODES.contains(id)) {
                return validation("EVENT_CODE_UNSUPPORTED");
            }
            int sortOrder = Math.toIntExact(Math.min(Integer.MAX_VALUE, questEventRows().size() * 10L + 10L));
            questEventMapper.get().insertEvent(
                    id,
                    name,
                    normalizeEventCondition(request.condition()),
                    geo,
                    href,
                    startsAt,
                    endsAt,
                    kind,
                    targetValue,
                    rewardType,
                    rewardAmount,
                    reward,
                    featured ? "FEATURED" : null,
                    sortOrder,
                    eventStatusCode(state),
                    LocalDateTime.now());
            if(h4EventRules != null)h4EventRules.registerDraft(id,kind);
            audit("H4_EVENT_CREATED", "GROWTH_EVENT", id, request.operator(), row(
                    "eventId", id,
                    "name", name,
                    "state", state,
                    "reward", reward,
                    "featured", featured,
                    "trackable", trackable,
                    "targetValue", targetValue,
                    "geo", geo,
                    "href", href,
                    "startsAt", startsAt == null ? "NONE" : startsAt,
                    "endsAt", endsAt == null ? "NONE" : endsAt,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("eventId", id, "action", "created"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> createMission(
            String idempotencyKey,
            GrowthMissionRequest request) {
        return createMission(idempotencyKey, request, false, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> previewH3Mission(GrowthMissionRequest request) {
        return createMission("H3_PREVIEW", request, true, true);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> executeApprovedH3Mission(
            String idempotencyKey, GrowthMissionRequest request, AuditLockTarget target) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h3_mission", request.missionCode()).equals(target)) {
            return ApiResult.fail(403, "H3_APPROVAL_FORBIDDEN");
        }
        return createMission(idempotencyKey, request, true, false);
    }

    private ApiResult<Map<String, Object>> createMission(
            String idempotencyKey, GrowthMissionRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        questEventMapper.get().ensureH3ConfigMutex();
        if (!"H3_CONFIG".equals(questEventMapper.get().lockH3ConfigMutex())) {
            return validation("H3_CONFIG_LOCK_UNAVAILABLE");
        }
        try {
            String code = normalizePlainText(request.missionCode(), 64);
            if (!Pattern.compile("^[A-Za-z0-9_-]{2,64}$").matcher(code).matches()) {
                throw new IllegalArgumentException("MISSION_CODE_INVALID");
            }
            if (questEventMapper.get().countByMissionCode(code) > 0) {
                return validation("MISSION_ALREADY_EXISTS");
            }
            String name = normalizePlainText(request.missionName(), 128);
            String type = normalizePlainText(request.missionType(), 32).toUpperCase(Locale.ROOT);
            if (!Set.of("DAY_ONE", "WEEKLY_T1", "WEEKLY_T2").contains(type)) {
                throw new IllegalArgumentException("MISSION_TYPE_UNSUPPORTED");
            }
            if (type.startsWith("WEEKLY_")
                    && SANDBOX_DAY_ONE_MISSION_CODES.contains(code.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("MISSION_CODE_RESERVED_FOR_DAY_ONE");
            }
            // The beginner group (DAY_ONE) has never carried a staking task and must not start now.
            if ("DAY_ONE".equals(type) && stakingMissionCode(code)) {
                throw new IllegalArgumentException("H3_DAY_ONE_STAKING_MISSION_REFUSED");
            }
            String category = normalizeMissionCategory(request.category());
            String actionRoute = normalizeMissionActionRoute(request.actionRoute(), code);
            int rewardPoints = request.rewardPoints() == null ? 0 : request.rewardPoints();
            if (rewardPoints < 0) {
                throw new IllegalArgumentException("MISSION_REWARD_INVALID");
            }
            ApiResult<Map<String, Object>> approval = h3ApprovalGate(rewardPoints > 0, approved, preview,
                    "任务不存在：" + code,
                    code + "；" + name + "；" + type + "；奖励 " + rewardPoints + " UVT；"
                            + category + "；" + actionRoute + "；paused");
            if (approval != null) return approval;
            if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
            // A mission cannot become user-visible until a trusted canonical event is bound.
            // Current H3 storage has no executable visit/manual completion type, so every
            // newly created mission starts paused and is activated only after a binding exists.
            questEventMapper.get().insertMission(
                    code, name, type, category, actionRoute, rewardPoints, 0, LocalDateTime.now());
            audit("H3_MISSION_CREATED", "GROWTH_MISSION", code, request.operator(), Map.of(
                    "missionCode", code,
                    "missionName", name,
                    "missionType", type,
                    "category", category,
                    "actionRoute", actionRoute,
                    "status", "paused",
                    "rewardPoints", rewardPoints,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questTasks().getData();
            response.put("updated", Map.of("missionCode", code, "missionType", type, "action", "created"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    public ApiResult<Map<String, Object>> createMonthlyMission(
            String idempotencyKey,
            GrowthMonthlyMissionRequest request) {
        return ApiResult.fail(422, "H3_MONTHLY_CREATION_RETIRED");
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> editMission(
            String idempotencyKey, String taskCode, GrowthMissionEditRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            String code = normalizeMissionCode(taskCode);
            String kind = normalizeMissionKind(request.taskKind());
            String name = normalizePlainText(request.name(), 128);
            String expectedName = normalizePlainText(request.expectedName(), 128);
            Map<String, Object> current = lockMission(kind, code);
            if (current == null) return validation("H3_MISSION_NOT_FOUND");
            int currentStatus = intValue(current.get("status"), -1);
            if (currentStatus == 2) return invalidMissionTransition();
            if (!expectedName.equals(String.valueOf(current.get("taskName")))) {
                return ApiResult.fail(409, "H3_MISSION_STALE");
            }
            if (name.equals(expectedName)) return validation("H3_MISSION_NO_CHANGE");
            int updated = "MISSION".equals(kind)
                    ? questEventMapper.get().updateMissionNameCas(code, expectedName, name)
                    : questEventMapper.get().updateMonthlyMissionNameCas(code, expectedName, name);
            if (updated != 1) return ApiResult.fail(409, "H3_MISSION_STALE");
            audit("H3_MISSION_EDITED", "GROWTH_MISSION", code, request.operator(), row(
                    "taskCode", code, "taskKind", kind, "before", expectedName, "after", name,
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
            return missionMutationResponse(code, kind, "edited");
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateMissionPresentation(
            String idempotencyKey, String taskCode, GrowthMissionPresentationRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            String code = normalizeMissionCode(taskCode);
            String category = normalizeMissionCategory(request.category());
            String expectedCategory = normalizeMissionCategory(request.expectedCategory());
            String expectedActionRoute = normalizePlainText(request.expectedActionRoute(), 255);
            String actionRoute = expectedActionRoute.equals(request.actionRoute())
                    ? expectedActionRoute : normalizeMissionActionRoute(request.actionRoute(), code);
            Map<String, Object> current = questEventMapper.get().lockMission(code);
            if (current == null) return validation("H3_MISSION_NOT_FOUND");
            if (intValue(current.get("status"), -1) == 2) return invalidMissionTransition();
            if (!expectedCategory.equals(stringValue(current.get("category"), ""))
                    || !expectedActionRoute.equals(stringValue(current.get("actionRoute"), ""))) {
                return ApiResult.fail(409, "H3_MISSION_STALE");
            }
            if (category.equals(expectedCategory) && actionRoute.equals(expectedActionRoute)) {
                return validation("H3_MISSION_NO_CHANGE");
            }
            if (questEventMapper.get().updateMissionPresentationCas(
                    code, expectedCategory, expectedActionRoute, category, actionRoute) != 1) {
                return ApiResult.fail(409, "H3_MISSION_STALE");
            }
            audit("H3_MISSION_PRESENTATION_CHANGED", "GROWTH_MISSION", code, request.operator(), row(
                    "taskCode", code,
                    "beforeCategory", expectedCategory,
                    "afterCategory", category,
                    "beforeActionRoute", expectedActionRoute,
                    "afterActionRoute", actionRoute,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return missionMutationResponse(code, "MISSION", "presentation-updated");
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> transitionMission(
            String idempotencyKey, String taskCode, GrowthMissionStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            String code = normalizeMissionCode(taskCode);
            String kind = normalizeMissionKind(request.taskKind());
            int expected = missionStatusCode(request.expectedStatus());
            int target = missionStatusCode(request.targetStatus());
            if (!((expected == 1 && target == 0) || (expected == 0 && target == 1))) {
                return invalidMissionTransition();
            }
            questEventMapper.get().ensureH3ConfigMutex();
            if (!"H3_CONFIG".equals(questEventMapper.get().lockH3ConfigMutex())) return validation("H3_CONFIG_LOCK_UNAVAILABLE");
            Map<String, Object> current = lockMission(kind, code);
            if (current == null) return validation("H3_MISSION_NOT_FOUND");
            if (intValue(current.get("status"), -1) != expected) return ApiResult.fail(409, "H3_MISSION_STALE");
            if ("MISSION".equals(kind) && target == 1 && RETIRED_STAKING_MISSION_CODES.contains(code.toLowerCase(Locale.ROOT))) {
                return validation("H3_MISSION_RETIRED");
            }
            if ("MISSION".equals(kind) && target == 1 && WEEKLY_WITHOUT_VERIFIED_COMPLETION.contains(code)) {
                return validation("H3_MISSION_VERIFIED_COMPLETION_UNAVAILABLE");
            }
            if ("MISSION".equals(kind) && target == 1
                    && activeMissionBindingCount(questEventMapper.get(), code) < 1) {
                return validation("H3_MISSION_ACTIVE_BINDING_REQUIRED");
            }
            if ("MISSION".equals(kind) && target == 1 && "weekly_t2_browse_store".equals(code)
                    && questEventMapper.get().activeStorefrontThreeProductBindingCount(code) < 1) {
                return validation("H3_STOREFRONT_EVENT_BINDING_REQUIRED");
            }
            if ("MISSION".equals(kind) && target == 1 && WEEKLY_SYSTEM_EVENTS.containsKey(code)
                    && !"weekly_t2_browse_store".equals(code)
                    && questEventMapper.get().activeWeeklySystemBindingCount(code, WEEKLY_SYSTEM_EVENTS.get(code)) < 1) {
                return validation("H3_WEEKLY_EVENT_BINDING_REQUIRED");
            }
            if ("MISSION".equals(kind) && target == 1
                    && (code.contains("stake") || code.contains("lock"))
                    && !streakPerkAvailability.stakingAvailableForMissionPublication()) {
                return validation("H3_MISSION_TARGET_BUSINESS_UNAVAILABLE");
            }
            if ("MISSION".equals(kind) && target == 1 && code.contains("genesis")
                    && !streakPerkAvailability.genesisAvailableForMissionPublication()) {
                return validation("H3_MISSION_TARGET_BUSINESS_UNAVAILABLE");
            }
            if ("MISSION".equals(kind) && target == 1 && "weekly_t2_nex_swap".equals(code)
                    && !streakPerkAvailability.exchangeAvailableForMissionPublication()) {
                return validation("H3_MISSION_TARGET_BUSINESS_UNAVAILABLE");
            }
            if ("MISSION".equals(kind) && target == 1) {
                var names = h3MissionNames(h3MissionCopy(configFacade.activeValueForUpdate("growth.content.localized")), code);
                var missing = h3Experience.operatingLanguages().stream().filter(language -> !names.containsKey(language)).toList();
                if (!missing.isEmpty()) return ApiResult.fail(422, "H3_MISSION_NAMES_REQUIRED", Map.of("missingLanguages", missing));
            }
            if (transitionMissionStatus(kind, code, expected, target) != 1) return ApiResult.fail(409, "H3_MISSION_STALE");
            audit("H3_MISSION_STATUS_CHANGED", "GROWTH_MISSION", code, request.operator(), row(
                    "taskCode", code, "taskKind", kind, "before", missionStatusName(expected),
                    "after", missionStatusName(target), "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return missionMutationResponse(code, kind, "status_changed");
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> archiveMission(
            String idempotencyKey, String taskCode, GrowthMissionStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            String code = normalizeMissionCode(taskCode);
            String kind = normalizeMissionKind(request.taskKind());
            int expected = missionStatusCode(request.expectedStatus());
            int target = missionStatusCode(request.targetStatus());
            if ((expected != 0 && expected != 1) || target != 2) return invalidMissionTransition();
            questEventMapper.get().ensureH3ConfigMutex();
            if (!"H3_CONFIG".equals(questEventMapper.get().lockH3ConfigMutex())) return validation("H3_CONFIG_LOCK_UNAVAILABLE");
            Map<String, Object> current = lockMission(kind, code);
            if (current == null) return validation("H3_MISSION_NOT_FOUND");
            if (intValue(current.get("status"), -1) != expected) return ApiResult.fail(409, "H3_MISSION_STALE");
            if (transitionMissionStatus(kind, code, expected, 2) != 1) return ApiResult.fail(409, "H3_MISSION_STALE");
            audit("H3_MISSION_ARCHIVED", "GROWTH_MISSION", code, request.operator(), row(
                    "taskCode", code, "taskKind", kind, "before", missionStatusName(expected),
                    "after", "archived", "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return missionMutationResponse(code, kind, "archived");
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> deleteMission(
            String idempotencyKey, String taskCode, GrowthMissionStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            String code = normalizeMissionCode(taskCode);
            String kind = normalizeMissionKind(request.taskKind());
            if (missionStatusCode(request.expectedStatus()) != 2
                    || !"deleted".equalsIgnoreCase(request.targetStatus())) {
                return invalidMissionTransition();
            }
            Map<String, Object> current = lockMission(kind, code);
            if (current == null) return validation("H3_MISSION_NOT_FOUND");
            if (intValue(current.get("status"), -1) != 2) return invalidMissionTransition();
            int deleted = "MISSION".equals(kind)
                    ? questEventMapper.get().softDeleteMissionCas(code, 2)
                    : questEventMapper.get().softDeleteMonthlyMissionCas(code, 2);
            if (deleted != 1) return ApiResult.fail(409, "H3_MISSION_STALE");
            audit("H3_MISSION_DELETED", "GROWTH_MISSION", code, request.operator(), row(
                    "taskCode", code, "taskKind", kind, "before", "archived", "after", "deleted",
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
            return missionMutationResponse(code, kind, "deleted");
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    private String normalizeMissionCode(String taskCode) {
        String code = normalizePlainText(taskCode, 64);
        if (!Pattern.compile("^[A-Za-z0-9_-]{2,64}$").matcher(code).matches()) {
            throw new IllegalArgumentException("MISSION_CODE_INVALID");
        }
        return code;
    }

    private String normalizeMissionKind(String taskKind) {
        String kind = normalizePlainText(taskKind, 16).toUpperCase(Locale.ROOT);
        if (!Set.of("MISSION", "MONTHLY").contains(kind)) {
            throw new IllegalArgumentException("H3_MISSION_KIND_INVALID");
        }
        return kind;
    }

    /**
     * The only staking signal this service already uses when gating publication; kept identical so the
     * beginner-group check needs no new type framework or fuzzier matching.
     */
    private boolean stakingMissionCode(String code) {
        String normalized = code.toLowerCase(Locale.ROOT);
        return normalized.contains("stake") || normalized.contains("lock");
    }

    private String normalizeMissionCategory(String raw) {
        String category = normalizePlainText(raw, 32).toUpperCase(Locale.ROOT);
        if (!MISSION_CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("MISSION_CATEGORY_INVALID");
        }
        return category;
    }

    private String normalizeMissionActionRoute(String raw, String missionCode) {
        String route = normalizePlainText(raw, 255);
        boolean needsRoi = "view_product_roi".equalsIgnoreCase(missionCode);
        if (route.startsWith(H3StorefrontTargets.PRODUCT_DETAIL)) {
            var target = h3ProductTarget(route);
            if (target != null && target.openable() && (!needsRoi || target.roiEligible())) return route;
        } else if (!needsRoi && MISSION_ACTION_ROUTES.contains(route)) {
            return route;
        }
        throw new IllegalArgumentException("MISSION_ACTION_ROUTE_INVALID");
    }

    H3StorefrontTargets.Target h3ProductTarget(String route) {
        String prefix = H3StorefrontTargets.PRODUCT_DETAIL;
        return route.startsWith(prefix) ? h3StorefrontTargets.byProductNo(route.substring(prefix.length())) : null;
    }

    private int missionStatusCode(String status) {
        return switch (status == null ? "" : status.trim().toLowerCase(Locale.ROOT)) {
            case "paused" -> 0;
            case "active" -> 1;
            case "archived" -> 2;
            default -> -1;
        };
    }

    private String missionStatusName(int status) {
        return switch (status) {
            case 0 -> "paused";
            case 1 -> "active";
            case 2 -> "archived";
            default -> "unknown";
        };
    }

    private Map<String, Object> lockMission(String kind, String code) {
        return "MISSION".equals(kind)
                ? questEventMapper.get().lockMission(code)
                : questEventMapper.get().lockMonthlyMission(code);
    }

    private int transitionMissionStatus(String kind, String code, int expected, int target) {
        if (!"MISSION".equals(kind)) return questEventMapper.get().transitionMonthlyMissionStatusCas(code, expected, target);
        int updated = questEventMapper.get().transitionMissionStatusCas(code, expected, target);
        if (updated == 1) PlatformConfigChangedEvent.publish(publicConfigEvents);
        return updated;
    }

    private ApiResult<Map<String, Object>> invalidMissionTransition() {
        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "H3_MISSION_STATE_TRANSITION_INVALID");
    }

    private ApiResult<Map<String, Object>> missionMutationResponse(String code, String kind, String action) {
        Map<String, Object> response = questTasks().getData();
        response.put("updated", Map.of("taskCode", code, "taskKind", kind, "action", action));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> createWheelTier(
            String idempotencyKey,
            GrowthWheelTierRequest request) {
        return createWheelTier(idempotencyKey, request, false, false);
    }

    ApiResult<Map<String, Object>> previewH4WheelTierCreate(GrowthWheelTierRequest request) {
        return createWheelTier("H4_PREVIEW", request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4WheelTierCreate(String key, GrowthWheelTierRequest request) {
        return createWheelTier(key, request, true, false);
    }

    private ApiResult<Map<String, Object>> createWheelTier(
            String idempotencyKey, GrowthWheelTierRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            boolean requireCompletePool = approved && !preview && questEventMapper.get().hasOpenWheelEvent();
            List<Map<String, Object>> currentPool = questEventMapper.get().wheelTiers();
            if (!wheelSignatureMatches(request.expectedSignature(), currentPool, approved)) {
                return validation("WHEEL_CONFIG_STALE");
            }
            String tierName = normalizePlainText(request.tierName(), 128);
            if (questEventMapper.get().countByTierName(tierName) > 0) {
                return validation("WHEEL_TIER_ALREADY_EXISTS");
            }
            if (questEventMapper.get().countActiveWheelTiers() >= 12) {
                return validation("WHEEL_TIER_COUNT_OUT_OF_RANGE");
            }
            String rewardName = normalizePlainText(request.rewardName(), 128);
            AppDisplayText.requireNoHan("rewardName", rewardName);
            BigDecimal probability = request.probabilityPct() == null ? BigDecimal.ZERO : request.probabilityPct();
            if (probability.compareTo(BigDecimal.ZERO) < 0 || probability.compareTo(new BigDecimal("100")) > 0) {
                throw new IllegalArgumentException("WHEEL_TIER_PROBABILITY_INVALID");
            }
            BigDecimal currentProbability = Optional.ofNullable(questEventMapper.get().activeWheelProbabilitySum())
                    .orElse(BigDecimal.ZERO);
            BigDecimal nextTotal = currentProbability.add(probability);
            if (nextTotal.compareTo(new BigDecimal("100")) > 0) {
                return validation("WHEEL_PROBABILITY_TOTAL_EXCEEDS_100");
            }
            if (requireCompletePool && nextTotal.setScale(4, RoundingMode.HALF_UP).compareTo(new BigDecimal("100")) != 0) {
                return validation("WHEEL_PROBABILITY_TOTAL_MUST_EQUAL_100");
            }
            int realOutflow = (request.realOutflow() != null && request.realOutflow() == 1) ? 1 : 0;
            String rewardKind = normalizePlainText(StringUtils.hasText(request.rewardKind()) ? request.rewardKind() : "uvt", 64).toLowerCase(Locale.ROOT);
            if (!WHEEL_REWARD_KINDS.contains(rewardKind)) {
                return validation("WHEEL_TIER_KIND_INVALID");
            }
            BigDecimal rewardAmount = request.rewardAmount() == null ? BigDecimal.ZERO : request.rewardAmount();
            if (realOutflow == 1 && request.dailyStock() == null) {
                return validation("WHEEL_TIER_DAILY_STOCK_REQUIRED");
            }
            int dailyStock = Optional.ofNullable(request.dailyStock()).orElse(0);
            String voucherId = StringUtils.hasText(request.voucherId())
                    ? normalizePlainText(request.voucherId(), 80) : null;
            ApiResult<Map<String, Object>> tierValueGuard = validateWheelTierValue(
                    rewardKind, rewardAmount, voucherId, dailyStock, realOutflow);
            if (tierValueGuard != null) {
                return tierValueGuard;
            }
            // UVT is also eligible for the fallback prize, even at zero draw probability.
            // Tier creation keeps the original four-decimal storage rounding.
            boolean amplifies = "uvt".equals(rewardKind) || (WHEEL_REDEEMABLE_KINDS.contains(rewardKind)
                    && probability.setScale(4, RoundingMode.HALF_UP).signum() > 0);
            var approval = h4ApprovalGate(amplifies, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of());
            if (!amplifies && realOutflow == 1 && coverageBelowRedline()) {
                return coverageRedline();
            }
            int sortOrder = Math.toIntExact(Math.min(Integer.MAX_VALUE, currentPool.size() * 10L + 10L));
            questEventMapper.get().insertWheelTier(
                    tierName, rewardName, probability, realOutflow, rewardKind,
                    rewardAmount, voucherId, dailyStock, sortOrder, 1, LocalDateTime.now());
            audit("H4_WHEEL_TIER_CREATED", "WHEEL_CONFIG", tierName, request.operator(), row(
                    "tierName", tierName,
                    "rewardName", rewardName,
                    "probabilityPct", probability,
                    "realOutflow", realOutflow,
                    "rewardAmount", rewardAmount,
                    "voucherId", voucherId == null ? "NONE" : voucherId,
                    "dailyStock", dailyStock,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("tierName", tierName, "action", "created"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateWheelTier(
            String idempotencyKey,
            String existingTierName,
            GrowthWheelTierRequest request) {
        return updateWheelTier(idempotencyKey, existingTierName, request, false, false);
    }

    ApiResult<Map<String, Object>> previewH4WheelTierUpdate(GrowthWheelTierRequest request) {
        return updateWheelTier("H4_PREVIEW", request.tierName(), request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4WheelTierUpdate(String key, GrowthWheelTierRequest request) {
        return updateWheelTier(key, request.tierName(), request, true, false);
    }

    private ApiResult<Map<String, Object>> updateWheelTier(
            String idempotencyKey, String existingTierName, GrowthWheelTierRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            String tierName = normalizePlainText(existingTierName, 128);
            List<Map<String, Object>> currentPool = questEventMapper.get().wheelTiers();
            if (!wheelSignatureMatches(request.expectedSignature(), currentPool, approved)) {
                return validation("WHEEL_CONFIG_STALE");
            }
            Map<String, Object> before = currentPool.stream()
                    .filter(row -> tierName.equals(String.valueOf(row.get("tier"))))
                    .findFirst()
                    .orElse(null);
            if (before == null) {
                return validation("WHEEL_TIER_NOT_FOUND");
            }
            if ("points".equalsIgnoreCase(String.valueOf(before.get("kind")))) {
                return validation("WHEEL_POINTS_TIER_RETIRED");
            }
            String rewardName = normalizePlainText(request.rewardName(), 128);
            AppDisplayText.requireNoHan("rewardName", rewardName);
            BigDecimal probability = request.probabilityPct() == null
                    ? parseDecimal(String.valueOf(before.get("prob")), BigDecimal.ZERO)
                    : request.probabilityPct();
            if (probability.compareTo(BigDecimal.ZERO) < 0 || probability.compareTo(new BigDecimal("100")) > 0
                    || probability.scale() > 4) {
                return validation("WHEEL_TIER_PROBABILITY_INVALID");
            }
            BigDecimal previousProbability = parseDecimal(String.valueOf(before.get("prob")), BigDecimal.ZERO);
            BigDecimal currentTotal = Optional.ofNullable(questEventMapper.get().activeWheelProbabilitySum())
                    .orElse(BigDecimal.ZERO);
            if (currentTotal.subtract(previousProbability).add(probability).compareTo(new BigDecimal("100")) != 0) {
                return validation("WHEEL_PROBABILITY_TOTAL_MUST_EQUAL_100");
            }
            int realOutflow = request.realOutflow() != null
                    ? (request.realOutflow() == 1 ? 1 : 0)
                    : (truthy(before.get("real")) ? 1 : 0);
            String rewardKind = normalizePlainText(
                    StringUtils.hasText(request.rewardKind()) ? request.rewardKind() : String.valueOf(before.get("kind")), 64)
                    .toLowerCase(Locale.ROOT);
            if (!WHEEL_REWARD_KINDS.contains(rewardKind)) {
                return validation("WHEEL_TIER_KIND_INVALID");
            }
            BigDecimal previousAmount = parseDecimal(String.valueOf(before.get("amount")), BigDecimal.ZERO);
            BigDecimal rewardAmount = request.rewardAmount() == null ? previousAmount : request.rewardAmount();
            int previousStock = intValue(before.get("dailyStock"), 0);
            int dailyStock = request.dailyStock() == null ? previousStock : request.dailyStock();
            String voucherId = request.voucherId() == null
                    ? String.valueOf(before.getOrDefault("voucherId", ""))
                    : request.voucherId().trim();
            if (!StringUtils.hasText(voucherId)) {
                voucherId = null;
            }
            ApiResult<Map<String, Object>> tierValueGuard = validateWheelTierValue(
                    rewardKind, rewardAmount, voucherId, dailyStock, realOutflow);
            if (tierValueGuard != null) {
                return tierValueGuard;
            }
            boolean sameKind = rewardKind.equalsIgnoreCase(String.valueOf(before.get("kind")));
            if (rewardName.equals(String.valueOf(before.get("reward")))
                    && probability.compareTo(previousProbability) == 0
                    && realOutflow == (truthy(before.get("real")) ? 1 : 0)
                    && sameKind
                    && rewardAmount.compareTo(previousAmount) == 0
                    && dailyStock == previousStock
                    && java.util.Objects.equals(
                            voucherId == null ? "" : voucherId,
                            String.valueOf(before.getOrDefault("voucherId", "")))) {
                return validation("WHEEL_CONFIG_NO_CHANGE");
            }
            // Voucher amount is display-only. Comparing currency amounts requires the same asset.
            // T11-6：改奖型时旧奖型数量视为 0，新奖励数量 > 0 即算放大；券只比数量、不估价。
            BigDecimal comparablePreviousAmount = sameKind ? previousAmount : BigDecimal.ZERO;
            boolean increasesAmount = WHEEL_REDEEMABLE_KINDS.contains(rewardKind)
                    && rewardAmount.compareTo(comparablePreviousAmount) > 0;
            boolean increasesProbability = probability.compareTo(previousProbability) > 0;
            boolean increasesStock = previousStock > 0 && (dailyStock == 0 || dailyStock > previousStock);
            boolean reducesUvtStock = sameKind && "uvt".equals(rewardKind) && dailyStock > 0
                    && (previousStock == 0 || dailyStock < previousStock);
            boolean directlyDrawn = previousProbability.signum() > 0 && probability.signum() > 0;
            boolean amplifies = WHEEL_REDEEMABLE_KINDS.contains(rewardKind)
                    && (increasesAmount || increasesProbability || increasesStock || (reducesUvtStock
                    && increasesUvtFallback(currentPool, before, previousAmount, directlyDrawn)));
            var approval = h4ApprovalGate(amplifies, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of());
            if (!amplifies && realOutflow == 1 && !truthy(before.get("real")) && coverageBelowRedline()) {
                return coverageRedline();
            }
            if (questEventMapper.get().updateWheelTier(
                    tierName, rewardName, probability, realOutflow, rewardKind,
                    rewardAmount, voucherId, dailyStock) != 1) {
                throw new IllegalStateException("WHEEL_TIER_UPDATE_FAILED");
            }
            audit("H4_WHEEL_TIER_CHANGED", "WHEEL_CONFIG", tierName, request.operator(), row(
                    "before", before,
                    "rewardName", rewardName,
                    "probabilityPct", probability,
                    "realOutflow", realOutflow,
                    "rewardKind", rewardKind,
                    "rewardAmount", rewardAmount,
                    "voucherId", voucherId == null ? "NONE" : voucherId,
                    "dailyStock", dailyStock,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("tierName", tierName, "action", "changed"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> deleteWheelTier(
            String idempotencyKey,
            String tierNameRaw,
            GrowthConfigUpdateRequest request) {
        return deleteWheelTier(idempotencyKey, tierNameRaw, request, false, false);
    }

    ApiResult<Map<String, Object>> previewH4WheelTierDelete(GrowthConfigUpdateRequest request) {
        return deleteWheelTier("H4_PREVIEW", request.key(), request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4WheelTierDelete(String key, GrowthConfigUpdateRequest request) {
        return deleteWheelTier(key, request.key(), request, true, false);
    }

    private ApiResult<Map<String, Object>> deleteWheelTier(
            String idempotencyKey, String tierNameRaw, GrowthConfigUpdateRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            boolean requireCompletePool = approved && !preview && questEventMapper.get().hasOpenWheelEvent();
            String tierName = normalizePlainText(tierNameRaw, 128);
            List<Map<String, Object>> tiers = growthRows(GrowthQuestEventMapper::wheelTiers);
            if (!wheelSignatureMatches(request.expectedValue(), tiers, approved)) {
                return validation("WHEEL_CONFIG_STALE");
            }
            Map<String, Object> before = tiers.stream()
                    .filter(row -> tierName.equals(String.valueOf(row.get("tier"))))
                    .findFirst()
                    .orElse(null);
            if (before == null) {
                return validation("WHEEL_TIER_NOT_FOUND");
            }
            if ("points".equalsIgnoreCase(String.valueOf(before.get("kind")))) {
                return validation("WHEEL_POINTS_TIER_RETIRED");
            }
            if (tiers.size() <= 2) {
                return validation("WHEEL_TIER_COUNT_OUT_OF_RANGE");
            }
            if (parseDecimal(String.valueOf(before.get("prob")), BigDecimal.ZERO).compareTo(BigDecimal.ZERO) != 0) {
                return validation("WHEEL_TIER_DELETE_REQUIRES_ZERO_PROBABILITY");
            }
            if (requireCompletePool && questEventMapper.get().activeWheelProbabilitySum().compareTo(new BigDecimal("100")) != 0) {
                return validation("WHEEL_PROBABILITY_TOTAL_MUST_EQUAL_100");
            }
            boolean amplifies = !truthy(before.get("real")) && "uvt".equalsIgnoreCase(String.valueOf(before.get("kind")))
                    && increasesUvtFallback(tiers, before, parseDecimal(String.valueOf(before.get("amount")), BigDecimal.ZERO), false);
            var approval = h4ApprovalGate(amplifies, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of());
            if (questEventMapper.get().softDeleteWheelTier(tierName) != 1) {
                throw new IllegalStateException("WHEEL_TIER_DELETE_FAILED");
            }
            audit("H4_WHEEL_TIER_DELETED", "WHEEL_CONFIG", tierName, request.operator(), Map.of(
                    "before", before,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("tierName", tierName, "action", "deleted"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateWheelProbabilities(
            String idempotencyKey,
            GrowthWheelProbabilityBatchRequest request) {
        return updateWheelProbabilities(idempotencyKey, request, false, false);
    }

    ApiResult<Map<String, Object>> previewH4WheelProbabilities(GrowthWheelProbabilityBatchRequest request) {
        return updateWheelProbabilities("H4_PREVIEW", request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4WheelProbabilities(String key, GrowthWheelProbabilityBatchRequest request) {
        return updateWheelProbabilities(key, request, true, false);
    }

    private ApiResult<Map<String, Object>> updateWheelProbabilities(
            String idempotencyKey, GrowthWheelProbabilityBatchRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            List<Map<String, Object>> rows = questEventMapper.get().wheelTiers();
            if (!wheelSignatureMatches(request.expectedSignature(), rows, approved)) {
                return validation("WHEEL_CONFIG_STALE");
            }
            Map<String, BigDecimal> requested = request.probabilities() == null
                    ? Map.of() : new LinkedHashMap<>(request.probabilities());
            Set<String> activeNames = rows.stream()
                    .map(row -> String.valueOf(row.get("tier")))
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            if (requested.size() != activeNames.size() || !requested.keySet().equals(activeNames)) {
                return validation("WHEEL_TIER_SET_CHANGED");
            }
            BigDecimal total = BigDecimal.ZERO;
            boolean amplifies = false;
            Map<String, BigDecimal> updates = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                String tierName = String.valueOf(row.get("tier"));
                BigDecimal probability = requested.get(tierName);
                if (probability == null || probability.compareTo(BigDecimal.ZERO) < 0
                        || probability.compareTo(new BigDecimal("100")) > 0
                        || probability.scale() > 4) {
                    return validation("WHEEL_TIER_PROBABILITY_INVALID");
                }
                total = total.add(probability);
                BigDecimal before = parseDecimal(String.valueOf(row.get("prob")), BigDecimal.ZERO);
                if (probability.compareTo(before) != 0) {
                    if ("points".equalsIgnoreCase(String.valueOf(row.get("kind")))) {
                        return validation("WHEEL_POINTS_TIER_RETIRED");
                    }
                    updates.put(tierName, probability);
                }
                String tierKind = String.valueOf(row.get("kind")).toLowerCase(Locale.ROOT);
                // Legacy nex tiers pay the same UVT reward, so raising their probability must take the
                // same A2/redline path; they stay outside the editable kind whitelist.
                if (probability.compareTo(before) > 0
                        && WHEEL_REDEEMABLE_KINDS.contains("nex".equals(tierKind) ? "uvt" : tierKind)) {
                    amplifies = true;
                }
            }
            if (total.compareTo(new BigDecimal("100")) != 0) {
                return validation("WHEEL_PROBABILITY_TOTAL_MUST_EQUAL_100");
            }
            if (updates.isEmpty()) {
                return validation("WHEEL_CONFIG_NO_CHANGE");
            }
            var approval = h4ApprovalGate(amplifies, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of());
            for (Map.Entry<String, BigDecimal> entry : updates.entrySet()) {
                if (questEventMapper.get().updateWheelTierProbability(entry.getKey(), entry.getValue()) != 1) {
                    throw new IllegalStateException("WHEEL_TIER_UPDATE_FAILED");
                }
            }
            audit("H4_WHEEL_PROBABILITIES_CHANGED", "WHEEL_CONFIG", "ACTIVE_POOL", request.operator(), Map.of(
                    "probabilities", requested,
                    "total", total,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("probabilities", requested, "total", total));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> createWheelGuard(
            String idempotencyKey,
            GrowthWheelGuardRequest request) {
        return createWheelGuard(idempotencyKey, request, false, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> previewH4GuardCreate(GrowthWheelGuardRequest request) {
        return createWheelGuard("H4_PREVIEW", request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4GuardCreate(String key, GrowthWheelGuardRequest request) {
        return createWheelGuard(key, request, true, false);
    }

    private ApiResult<Map<String, Object>> createWheelGuard(
            String idempotencyKey, GrowthWheelGuardRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            String key = normalizePlainText(request.guardKey(), 64).toLowerCase(Locale.ROOT);
            if (!Pattern.compile("^[a-z][a-z0-9_]{1,63}$").matcher(key).matches()) {
                throw new IllegalArgumentException("GUARD_KEY_INVALID");
            }
            if (!WHEEL_GUARD_KEYS.contains(key)) {
                return validation("WHEEL_GUARD_INVALID");
            }
            if (questEventMapper.get().countByGuardKey(key) > 0) {
                return validation("WHEEL_GUARD_ALREADY_EXISTS");
            }
            String label = normalizePlainText(request.guardLabel(), 128);
            String value = normalizeWheelGuardValue(key, request.guardValue());
            String note = request.note() == null ? "" : request.note().trim();
            boolean opensRealPayout = "kill".equals(key) && h4RealPrizeEnabled(value);
            boolean addsBudget = "budget".equals(key) && numericToken(value).signum() > 0;
            var approval = h4ApprovalGate(opensRealPayout || addsBudget, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of("before", "missing", "after", value));
            int sortOrder = Math.toIntExact(Math.min(Integer.MAX_VALUE, growthRows(GrowthQuestEventMapper::wheelGuards).size() * 10L + 10L));
            questEventMapper.get().insertWheelGuard(key, label, value, note, sortOrder, 1, LocalDateTime.now());
            audit("H4_WHEEL_GUARD_CREATED", "WHEEL_CONFIG", key, request.operator(), Map.of(
                    "guardKey", key,
                    "guardLabel", label,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("guardKey", key, "action", "created"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateQuestConfig(
            String idempotencyKey,
            String configKey,
            GrowthConfigUpdateRequest request) {
        return updateQuestConfig(idempotencyKey, configKey, request, false, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> previewH3Config(String key, GrowthConfigUpdateRequest request) {
        return updateQuestConfig("H3_PREVIEW", key, request, true, true);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> executeApprovedH3Config(
            String idempotencyKey, String key, GrowthConfigUpdateRequest request, AuditLockTarget target) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h3_quest_config", key).equals(target)) {
            return ApiResult.fail(403, "H3_APPROVAL_FORBIDDEN");
        }
        return updateQuestConfig(idempotencyKey, key, request, true, false);
    }

    private ApiResult<Map<String, Object>> updateQuestConfig(
            String idempotencyKey, String configKey, GrowthConfigUpdateRequest request,
            boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        GrowthQuestEventMapper mapper = questEventMapper.get();
        mapper.ensureH3ConfigMutex();
        if (!"H3_CONFIG".equals(mapper.lockH3ConfigMutex())) {
            return validation("H3_CONFIG_LOCK_UNAVAILABLE");
        }
        Matcher taskReward = Pattern.compile("^mission\\.([A-Za-z0-9_-]{2,64})\\.reward$")
                .matcher(configKey == null ? "" : configKey);
        if (taskReward.matches()) {
            String missionCode = taskReward.group(1);
            int newReward;
            try {
                newReward = h3Reward(request.value(), 0).setScale(0, RoundingMode.UNNECESSARY).intValueExact();
            } catch (RuntimeException ex) {
                return validation("QUEST_REWARD_INVALID");
            }
            Integer oldReward = mapper.missionRewardByCode(missionCode);
            if (oldReward == null) {
                return validation("QUEST_TASK_NOT_FOUND");
            }
            if ("DAY_ONE".equalsIgnoreCase(mapper.missionTypeByCode(missionCode))) {
                return validation("QUEST_DAY_ONE_GROUP_REWARD_REQUIRED");
            }
            if (!expectedIntegerMatches(request.expectedValue(), oldReward)) {
                if (approved && !preview && confirmedH3RewardChange(request.expectedValue(), BigDecimal.valueOf(oldReward), 0)) {
                    throw new H3GrowthApproval.ConfirmedRecheckFailure(
                            OpsErrorCode.VALIDATION_FAILED.httpStatus(), "QUEST_CONFIG_STALE");
                }
                return validation("QUEST_CONFIG_STALE");
            }
            if (newReward == oldReward) {
                return validation("QUEST_CONFIG_NO_CHANGE");
            }
            ApiResult<Map<String, Object>> approval = h3ApprovalGate(newReward > oldReward, approved, preview,
                    oldReward + " UVT", newReward + " UVT");
            if (approval != null) return approval;
            if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
            int updated = mapper.updateMissionRewardByCode(missionCode, oldReward, newReward);
            if (updated != 1) {
                return validation("QUEST_CONFIG_STALE");
            }
            audit("H3_MISSION_REWARD_CHANGED", "GROWTH_MISSION", missionCode, request.operator(), Map.of(
                    "oldValue", oldReward, "newValue", newReward,
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questTasks().getData();
            response.put("updated", Map.of("key", configKey, "value", newReward + " UVT"));
            return ApiResult.ok(response);
        }
        Matcher monthlyReward = Pattern.compile("^monthly\\.([A-Za-z0-9_-]{2,64})\\.reward$")
                .matcher(configKey == null ? "" : configKey);
        if (monthlyReward.matches()) {
            String challengeCode = monthlyReward.group(1);
            BigDecimal newReward;
            try {
                newReward = h3Reward(request.value(), 6).setScale(6, RoundingMode.UNNECESSARY);
            } catch (RuntimeException ex) {
                return validation("MONTHLY_REWARD_INVALID");
            }
            BigDecimal oldReward = mapper.monthlyRewardByCode(challengeCode);
            if (oldReward == null) {
                return validation("MONTHLY_CHALLENGE_NOT_FOUND");
            }
            if (!expectedDecimalMatches(request.expectedValue(), oldReward)) {
                if (approved && !preview && confirmedH3RewardChange(request.expectedValue(), oldReward, 6)) {
                    throw new H3GrowthApproval.ConfirmedRecheckFailure(
                            OpsErrorCode.VALIDATION_FAILED.httpStatus(), "QUEST_CONFIG_STALE");
                }
                return validation("QUEST_CONFIG_STALE");
            }
            if (newReward.compareTo(oldReward) == 0) {
                return validation("QUEST_CONFIG_NO_CHANGE");
            }
            ApiResult<Map<String, Object>> approval = h3ApprovalGate(newReward.compareTo(oldReward) > 0,
                    approved, preview, oldReward.toPlainString(), newReward.toPlainString());
            if (approval != null) return approval;
            if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
            if (mapper.updateMonthlyRewardByCode(challengeCode, oldReward, newReward) != 1) {
                return validation("QUEST_CONFIG_STALE");
            }
            audit("H3_MONTHLY_REWARD_CHANGED", "GROWTH_MONTHLY_CHALLENGE", challengeCode, request.operator(), Map.of(
                    "oldValue", oldReward, "newValue", newReward,
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questTasks().getData();
            response.put("updated", Map.of("key", configKey, "value", newReward.stripTrailingZeros().toPlainString()));
            return ApiResult.ok(response);
        }
        Matcher promoConfig = Pattern.compile("^promoBanner\\.(baseReward|multiplier|countdownDays|countdownHours|targetDevice|targetDaily|status)$")
                .matcher(configKey == null ? "" : configKey);
        if (promoConfig.matches()) {
            // The App parses promoBanner at the API layer but no screen renders it, so these seven fields
            // are management settings with no consumer. Refuse new values while leaving stored banners and
            // anything already shown untouched.
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        Matcher localizedContent = Pattern.compile("^content\\.mission\\.([A-Za-z0-9_-]{2,64})\\.name\\.(" + String.join("|", InterfaceLanguages.CODES) + ")$")
                .matcher(configKey == null ? "" : configKey);
        if (localizedContent.matches()) {
            String missionCode = localizedContent.group(1);
            Map<String, Object> mission = mapper.lockMission(missionCode);
            if (mission == null) {
                return validation("MISSION_NOT_FOUND");
            }
            if (intValue(mission.get("status"), -1) == 2) return invalidMissionTransition();
            boolean neverOpenedDraft = "DRAFT".equals(String.valueOf(mission.get("contentState")))
                    && intValue(mission.get("status"), -1) == 0;
            if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
            return updateLocalizedContent("mission", missionCode, "name",
                    localizedContent.group(2), configKey, idempotencyKey, request, neverOpenedDraft);
        }
        String normalizedKey;
        try {
            normalizedKey = normalizeQuestConfigKey(configKey);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        if ("weekly.champBonus".equals(normalizedKey)) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        String value;
        try {
            value = normalizeQuestValue(normalizedKey, request.value());
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        String storageKey = questConfigStorageKey(normalizedKey);
        String oldValue = questConfig(normalizedKey);
        if (!expectedTextMatches(request.expectedValue(), oldValue)) {
            return validation("QUEST_CONFIG_STALE");
        }
        if (oldValue.equals(value)) {
            return validation("QUEST_CONFIG_NO_CHANGE");
        }
        if ("dayOne.triReward".equals(normalizedKey) || normalizedKey.startsWith("weekly.mult.")) {
            ApiResult<Map<String, Object>> approval = h3ApprovalGate(
                    amplifiesQuestValue(normalizedKey, oldValue, value), approved, preview, oldValue, value);
            if (approval != null) return approval;
        } else if (amplifiesQuestValue(normalizedKey, oldValue, value) && coverageBelowRedline()) {
            return coverageRedline();
        }
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        ensureQuestEventSeedData();
        configFacade.upsertAdminValue(storageKey, value, questValueType(normalizedKey), "growth", "H3/H4 quest and event config");
        audit(questAuditAction(normalizedKey), questResourceType(normalizedKey), storageKey, request.operator(), Map.of(
                "key", normalizedKey,
                "oldValue", oldValue,
                "newValue", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = questTasks().getData();
        response.put("updated", Map.of("key", normalizedKey, "configKey", storageKey, "value", value));
        return ApiResult.ok(response);
    }

    /**
     * T04 controlled retirement: a historical points tier can be deactivated so operations can complete the
     * active pool with current UVT/USDT/coupon tiers. It never restores points payout and keeps the row readable.
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> retireWheelTier(
            String idempotencyKey, String tierName, GrowthWheelTierRetireRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            return validation("WHEEL_TIER_RETIRE_CONFIRMATION_REQUIRED");
        }
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            String name = normalizePlainText(tierName, 128);
            List<Map<String, Object>> currentPool = questEventMapper.get().wheelTiers();
            if (!wheelSignatureMatches(request.expectedSignature(), currentPool, false)) {
                return validation("WHEEL_CONFIG_STALE");
            }
            Map<String, Object> before = currentPool.stream()
                    .filter(row -> name.equals(String.valueOf(row.get("tier"))))
                    .findFirst()
                    .orElse(null);
            if (before == null) return validation("WHEEL_TIER_NOT_FOUND");
            if (!"points".equalsIgnoreCase(String.valueOf(before.get("kind")))) {
                return validation("WHEEL_TIER_RETIRE_ONLY_POINTS");
            }
            if (questEventMapper.get().hasOpenWheelEvent()) {
                BigDecimal retiringProbability = parseDecimal(String.valueOf(before.get("prob")), BigDecimal.ZERO);
                BigDecimal nextTotal = questEventMapper.get().activeWheelProbabilitySum().subtract(retiringProbability);
                if (nextTotal.compareTo(new BigDecimal("100")) != 0) {
                    return validation("WHEEL_PROBABILITY_TOTAL_MUST_EQUAL_100");
                }
            }
            if (questEventMapper.get().retirePointsWheelTier(name) != 1) {
                return validation("WHEEL_TIER_NOT_FOUND");
            }
            audit("H4_WHEEL_TIER_RETIRED", "WHEEL_CONFIG", name, request.operator(), row(
                    "before", before,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("tierName", name, "action", "retired"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateWheelGuard(
            String idempotencyKey,
            String guardKey,
            GrowthConfigUpdateRequest request) {
        return updateWheelGuard(idempotencyKey, guardKey, request, false, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> previewH4GuardUpdate(String key, GrowthConfigUpdateRequest request) {
        return updateWheelGuard("H4_PREVIEW", key, request, true, true);
    }

    ApiResult<Map<String, Object>> executeApprovedH4GuardUpdate(
            String commandKey, String key, GrowthConfigUpdateRequest request) {
        return updateWheelGuard(commandKey, key, request, true, false);
    }

    private ApiResult<Map<String, Object>> updateWheelGuard(
            String idempotencyKey, String guardKey, GrowthConfigUpdateRequest request, boolean approved, boolean preview) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()) {
            return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        }
        try {
            if (!"H4_WHEEL".equals(questEventMapper.get().lockWheelMutation())) {
                return validation("H4_WHEEL_MUTEX_UNAVAILABLE");
            }
            String key = normalizePlainText(guardKey, 64).toLowerCase(Locale.ROOT);
            if (!Pattern.compile("^[a-z][a-z0-9_]{1,63}$").matcher(key).matches()) {
                return validation("GUARD_KEY_INVALID");
            }
            String oldValue = questEventMapper.get().lockWheelGuardValue(key);
            if (!StringUtils.hasText(oldValue)) {
                return validation("WHEEL_GUARD_NOT_FOUND");
            }
            String value = normalizeWheelGuardValue(key, request.value());
            if (!expectedTextMatches(request.expectedValue(), oldValue)) {
                return validation("WHEEL_GUARD_STALE");
            }
            boolean isBudget = "budget".equals(key);
            int budgetChange = isBudget ? numericToken(value).compareTo(numericToken(oldValue)) : 0;
            if (oldValue.equalsIgnoreCase(value) || (isBudget && budgetChange == 0
                    && WHEEL_BUDGET_VALUE_PATTERN.matcher(oldValue.trim()).matches())) {
                return validation("WHEEL_GUARD_NO_CHANGE");
            }
            boolean realPrizeWasEnabled = "kill".equals(key) && h4RealPrizeEnabled(oldValue);
            boolean realPrizeWillBeEnabled = "kill".equals(key) && h4RealPrizeEnabled(value);
            boolean enablesRealPrize = !realPrizeWasEnabled && realPrizeWillBeEnabled;
            boolean disablesRealPrize = realPrizeWasEnabled && !realPrizeWillBeEnabled;
            boolean increasesBudget = budgetChange > 0;
            if (!disablesRealPrize && budgetChange >= 0) {
                var trialGate = requireTrialGateForH4Mutation();
                if (trialGate != null) return trialGate;
            }
            var approval = h4ApprovalGate(enablesRealPrize || increasesBudget, approved);
            if (approval != null) return approval;
            if (preview) return ApiResult.ok(Map.of("before", oldValue, "after", value));
            if (questEventMapper.get().updateWheelGuardValue(key, oldValue, value) != 1) {
                return validation("WHEEL_GUARD_STALE");
            }
            audit("H4_WHEEL_GUARD_CHANGED", "WHEEL_CONFIG", key, request.operator(), Map.of(
                    "oldValue", oldValue,
                    "newValue", value,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = questEventOverview().getData();
            response.put("updated", Map.of("guardKey", key, "value", value));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    private boolean h4RealPrizeEnabled(String value) {
        return value != null && Set.of("1", "true", "on", "enabled", "open", "开")
                .contains(value.trim().toLowerCase(Locale.ROOT));
    }

    private ApiResult<Map<String, Object>> h4ApprovalGate(boolean amplifies, boolean approved) {
        if (!amplifies) return approved ? validation("H4_APPROVAL_NOT_REQUIRED") : null;
        if (!approved) return ApiResult.fail(409, "H4_APPROVAL_REQUIRED");
        TreasuryCoverageSnapshot snapshot = coverageFacade.snapshot();
        if (snapshot == null || !snapshot.reliable() || snapshot.coverageRatio() == null
                || snapshot.redlinePct() == null || snapshot.redlinePct().signum() <= 0) return coverageRedline();
        if (A2ReplayContext.isReplaying() && H4GrowthApproval.confirmedCoverageBreach(snapshot)) {
            OpsErrorCode failure = OpsErrorCode.COVERAGE_BELOW_REDLINE;
            throw new H4GrowthApproval.ConfirmedRecheckFailure(failure.httpStatus(), failure.name());
        }
        return snapshot.coverageRatio().signum() <= 0 || snapshot.redlineBreached() ? coverageRedline() : null;
    }

    private static BigDecimal h3Decimal(String raw, int scale) {
        BigDecimal value = parseDecimal(raw);
        if (value.stripTrailingZeros().scale() > scale) throw new IllegalArgumentException("H3_VALUE_PRECISION_INVALID");
        return value;
    }

    private static BigDecimal h3Reward(String raw, int scale) {
        return bounded(h3Decimal(raw, scale), BigDecimal.ZERO, new BigDecimal("100000"));
    }

    private static boolean confirmedH3RewardChange(String expected, BigDecimal current, int scale) {
        try {
            return h3Reward(expected, scale).compareTo(h3Reward(current.toPlainString(), scale)) != 0;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private ApiResult<Map<String, Object>> h3ApprovalGate(
            boolean amplifies, boolean approved, boolean preview, String before, String after) {
        if (preview && !amplifies) return validation("H3_APPROVAL_NOT_REQUIRED");
        if (amplifies) {
            if (!approved) return ApiResult.fail(409, "H3_APPROVAL_REQUIRED");
            TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
            if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                    || coverage.redlinePct() == null || coverage.coverageRatio().signum() <= 0
                    || coverage.redlinePct().signum() <= 0 || coverage.nexUsdRate() == null
                    || coverage.nexUsdRate().signum() <= 0) {
                throw new BizException(422, "B1_COVERAGE_DATA_UNAVAILABLE");
            }
            if (coverage.redlineBreached()) {
                String reason = "B1_COVERAGE_BELOW_REDLINE";
                throw preview ? new BizException(422, reason) : new H3GrowthApproval.ConfirmedRecheckFailure(422, reason);
            }
        }
        return preview ? ApiResult.ok(Map.of("before", before, "after", after)) : null;
    }

    /** Bind the real object and lifecycle; reward/config CAS is rechecked by the original mutation. */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, String> h3ApprovalState(AuditLockTarget target) {
        GrowthQuestEventMapper mapper = questEventMapper.orElseThrow(
                () -> new BizException(503, "GROWTH_BUSINESS_TABLE_UNAVAILABLE"));
        mapper.ensureH3ConfigMutex();
        if (!"H3_CONFIG".equals(mapper.lockH3ConfigMutex())) throw new BizException(409, "H3_CONFIG_LOCK_UNAVAILABLE");
        Map<String, Object> state;
        String key = target.id();
        if ("h3_mission".equals(target.type())) {
            state = mapper.lockH3MissionApprovalState(key);
        } else if (key.startsWith("mission.")) {
            state = mapper.lockH3MissionApprovalState(key.substring(8, key.length() - 7));
        } else if (key.startsWith("monthly.")) {
            state = mapper.lockH3MonthlyApprovalState(key.substring(8, key.length() - 7));
        } else if (key.startsWith("promoBanner.")) {
            state = mapper.lockPromoBanner();
        } else {
            state = Map.of("value", questConfig(key));
        }
        Map<String, String> snapshot = new java.util.TreeMap<>();
        if (state != null) state.forEach((name, value) -> snapshot.put(name, String.valueOf(value)));
        return snapshot;
    }

    private ApiResult<Map<String, Object>> updatePromoBannerConfig(
            GrowthQuestEventMapper mapper,
            String field,
            String configKey,
            String idempotencyKey,
            GrowthConfigUpdateRequest request, boolean approved, boolean preview) {
        Map<String, Object> current = mapper.lockPromoBanner();
        if (current == null || current.get("id") == null) {
            return validation("PROMO_BANNER_NOT_CONFIGURED");
        }
        String oldValue = String.valueOf(current.getOrDefault(field, ""));
        String value;
        try {
            value = normalizePromoBannerValue(field, request.value());
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        boolean numericField = Set.of("baseReward", "multiplier", "countdownDays", "countdownHours", "targetDaily")
                .contains(field);
        if (numericField
                ? !expectedDecimalMatches(request.expectedValue(), parseDecimal(oldValue, BigDecimal.valueOf(-1)))
                : !expectedTextMatches(request.expectedValue(), oldValue)) {
            return validation("QUEST_CONFIG_STALE");
        }
        if (numericField
                ? parseDecimal(oldValue, BigDecimal.valueOf(-1)).compareTo(parseDecimal(value)) == 0
                : oldValue.equalsIgnoreCase(value)) {
            return validation("QUEST_CONFIG_NO_CHANGE");
        }
        ApiResult<Map<String, Object>> approval = h3ApprovalGate(promoAmplifiesOutflow(field, oldValue, value),
                approved, preview, oldValue, value);
        if (approval != null) return approval;
        if (weeklySnapshots != null) weeklySnapshots.beforeConfigurationChange();
        long id = Long.parseLong(String.valueOf(current.get("id")));
        if (mapper.updatePromoBannerField(id, field, value) != 1) {
            return validation("QUEST_CONFIG_STALE");
        }
        if ("status".equals(field)) PlatformConfigChangedEvent.publish(publicConfigEvents);
        audit("H3_PROMO_BANNER_CHANGED", "GROWTH_PROMO_BANNER", String.valueOf(id), request.operator(), Map.of(
                "field", field, "oldValue", oldValue, "newValue", value,
                "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = questTasks().getData();
        response.put("updated", Map.of("key", configKey, "value", value));
        return ApiResult.ok(response);
    }

    private String normalizePromoBannerValue(String field, String raw) {
        return switch (field) {
            case "baseReward" -> bounded(h3Decimal(raw, 0), BigDecimal.ZERO, new BigDecimal("100000"))
                    .stripTrailingZeros().toPlainString();
            case "multiplier" -> bounded(h3Decimal(raw, 6), new BigDecimal("0.1"), new BigDecimal("5"))
                    .stripTrailingZeros().toPlainString();
            case "countdownDays" -> wholeDays(parseDecimal(raw), 0, 365).toPlainString();
            case "countdownHours" -> wholeDays(parseDecimal(raw), 0, 23).toPlainString();
            case "targetDaily" -> bounded(parseDecimal(raw), BigDecimal.ZERO, new BigDecimal("1000000"))
                    .stripTrailingZeros().toPlainString();
            case "targetDevice" -> normalizePlainText(raw, 128);
            case "status" -> {
                String status = normalizePlainText(raw, 16).toLowerCase(Locale.ROOT);
                if (!Set.of("active", "paused").contains(status)) {
                    throw new IllegalArgumentException("PROMO_BANNER_STATUS_INVALID");
                }
                yield status;
            }
            default -> throw new IllegalArgumentException("PROMO_BANNER_FIELD_INVALID");
        };
    }

    private boolean promoAmplifiesOutflow(String field, String oldValue, String newValue) {
        return switch (field) {
            case "baseReward", "multiplier" -> parseDecimal(newValue).compareTo(parseDecimal(oldValue, BigDecimal.ZERO)) > 0;
            case "status" -> !"active".equalsIgnoreCase(oldValue) && "active".equalsIgnoreCase(newValue);
            default -> false;
        };
    }

    private boolean expectedIntegerMatches(String expectedValue, int actual) {
        if (!StringUtils.hasText(expectedValue)) {
            return false;
        }
        try {
            return parseDecimal(expectedValue).setScale(0, RoundingMode.UNNECESSARY).intValueExact() == actual;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean expectedDecimalMatches(String expectedValue, BigDecimal actual) {
        return StringUtils.hasText(expectedValue)
                && parseDecimal(expectedValue, BigDecimal.valueOf(-1)).compareTo(actual) == 0;
    }

    private boolean expectedTextMatches(String expectedValue, String actual) {
        String current = actual == null ? "" : actual.trim();
        return "__MISSING__".equals(expectedValue)
                ? current.isEmpty()
                : StringUtils.hasText(expectedValue) && expectedValue.trim().equalsIgnoreCase(current);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateQuestEventReward(
            String idempotencyKey,
            String eventId,
            GrowthConfigUpdateRequest request) {
        return updateQuestEventReward(idempotencyKey, eventId, request, false, false);
    }

    ApiResult<Map<String, Object>> previewH4LegacyEvent(String eventId, GrowthConfigUpdateRequest request, boolean opening) {
        return opening ? updateQuestEventStatus("H4_PREVIEW", eventId, request, true, true)
                : updateQuestEventReward("H4_PREVIEW", eventId, request, true, true);
    }

    // Read the committed translations and rules after acquiring the event mutex.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> previewQuestEventChange(
            String eventId, String field, GrowthConfigUpdateRequest request) {
        return switch (field) {
            case "reward" -> updateQuestEventReward(null, eventId, request, false, true);
            case "status" -> updateQuestEventStatus(null, eventId, request, false, true);
            default -> validation("EVENT_FIELD_INVALID");
        };
    }

    ApiResult<Map<String, Object>> executeApprovedH4LegacyEvent(
            String key, String eventId, GrowthConfigUpdateRequest request, boolean opening) {
        return opening ? updateQuestEventStatus(key, eventId, request, true, false)
                : updateQuestEventReward(key, eventId, request, true, false);
    }

    private ApiResult<Map<String, Object>> updateQuestEventReward(
            String idempotencyKey, String eventId, GrowthConfigUpdateRequest request, boolean approved, boolean preview) {
        boolean review = preview && !approved;
        if (!review) {
            var guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
            if (guard != null) return guard;
        }
        ApiResult<Map<String, Object>> trialGate = requireTrialGateForH4Mutation();
        if (trialGate != null) {
            return trialGate;
        }
        String id = requireText(eventId, "Event id is required");
        Map<String, Object> current;
        if (review) {
            // Preview is read-only: use a committed non-locking read and do not take the H4
            // operation mutex. Submit/publication/approval still take both locks below.
            current = requireEventForPreview(id);
        } else {
            if (!lockH4Event()) {
                return validation("H4_EVENT_MUTEX_UNAVAILABLE");
            }
            current = requireEventForMutation(id);
        }
        if ("wheel".equalsIgnoreCase(String.valueOf(current.get("targetType")))) {
            return validation("EVENT_WHEEL_REWARD_MANAGED_BY_POOL");
        }
        if (H4EventRuleService.isRetiredEvent(id)) return validation("EVENT_CODE_UNSUPPORTED");
        boolean hasRule = hasEventRule(id, false);
        boolean copyOnly = supportsH4EventRules(id) && hasRule;
        String value;
        LegacyEventReward reward;
        try {
            if (copyOnly) {
                value = normalizePlainText(request.value(), 160);
                reward = null;
            } else {
                reward = legacyEventReward(request.value());
                value = reward.name();
            }
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        String oldValue = stringValue(current.get("rewardName"), "0 UVT");
        if (!expectedTextMatches(request.expectedValue(), oldValue)) {
            return validation("EVENT_CONFIG_STALE");
        }
        if (oldValue.equalsIgnoreCase(value)) {
            return validation("EVENT_CONFIG_NO_CHANGE");
        }
        boolean canPay = !hasRule && ((Number) current.get("status")).intValue() == 1 && legacyEventRewardWindow(id, current);
        BigDecimal oldAmount = legacyEventCashAmount(current);
        boolean comparable = reward != null && (oldAmount.signum() <= 0 || reward.type().equals(legacyEventAsset(current)));
        // T11-6：奖励按资产分开看，改币种时旧资产数量视为 0；任一资产数量增加即放大，减少的不能抵。
        BigDecimal oldSameAssetAmount = comparable ? oldAmount.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        boolean amplifies = canPay && reward != null && reward.amount().compareTo(oldSameAssetAmount) > 0;
        // Both the previewed and approved values must fit the original columns.
        if ((amplifies || review) && (value.codePointCount(0, value.length()) > 128
                || reward != null && reward.amount().precision() > 18)) {
            return validation("EVENT_REWARD_INVALID");
        }
        if (review) {
            var result = row("approvalRequired", amplifies, "current", oldValue, "proposed", value);
            if (!hasRule) {
                result.put("currentReward", oldAmount.signum() > 0
                        ? row("asset", legacyEventAsset(current), "amount", oldAmount.toPlainString()) : null);
                result.put("proposedReward", row("asset", reward.type(), "amount", reward.amount().toPlainString()));
            }
            return ApiResult.ok(result);
        }
        var approval = h4ApprovalGate(amplifies, approved);
        if (approval != null) return approval;
        if (preview) return ApiResult.ok(Map.of());
        // Preserve the former coverage check on branches outside the agreed economic comparison.
        if (!copyOnly && (!canPay || !comparable)) {
            String oldAsset;
            try {
                oldAsset = eventRewardAsset(oldValue);
            } catch (IllegalArgumentException ignored) {
                oldAsset = "";
            }
            boolean amplifiesOutflow = rewardFlow(value).compareTo(rewardFlow(oldValue)) > 0
                    || ("USDT".equals(reward.type()) && !"USDT".equals(oldAsset));
            if (amplifiesOutflow && coverageBelowRedline()) {
                return coverageRedline();
            }
        }
        boolean updated = copyOnly
                ? questEventMapper.get().updateRewardName(id, value, LocalDateTime.now()) > 0
                : questEventMapper.get().updateReward(id, value, reward.type(), reward.amount(), LocalDateTime.now()) > 0;
        if (!updated) {
            return validation("QUEST_EVENT_BUSINESS_TABLE_UPDATE_FAILED");
        }
        audit("H4_EVENT_REWARD_CHANGED", "GROWTH_EVENT", id, request.operator(), Map.of(
                "eventId", id,
                "oldValue", oldValue,
                "newValue", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = questEventOverview().getData();
        response.put("updated", Map.of("eventId", id, "field", "reward", "value", value));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateQuestEventStatus(
            String idempotencyKey,
            String eventId,
            GrowthConfigUpdateRequest request) {
        return updateQuestEventStatus(idempotencyKey, eventId, request, false, false);
    }

    private ApiResult<Map<String, Object>> updateQuestEventStatus(
            String idempotencyKey, String eventId, GrowthConfigUpdateRequest request, boolean approved, boolean preview) {
        boolean review = preview && !approved;
        if (!review) {
            var guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
            if (guard != null) return guard;
        }
        if (!lockH4Event()) {
            return validation("H4_EVENT_MUTEX_UNAVAILABLE");
        }
        String id = requireText(eventId, "Event id is required");
        // Rule updates lock the rule before the quest. Closing keeps the same order.
        var rule = h4EventRules == null ? null : h4EventRules.find(id, true);
        boolean hasRule = rule != null;
        var current = requireEventForMutation(id);
        String status = requireText(request.value(), "Event status is required").toLowerCase(Locale.ROOT);
        if (!EVENT_STATES.contains(status)) {
            return validation("EVENT_STATUS_INVALID");
        }
        String oldStatus = switch (((Number) current.get("status")).intValue()) {
            case 0 -> "upcoming";
            case 2 -> "ended";
            default -> "ongoing";
        };
        if (!expectedTextMatches(request.expectedValue(), oldStatus)) {
            return validation("EVENT_CONFIG_STALE");
        }
        if (oldStatus.equals(status)) {
            return validation("EVENT_CONFIG_NO_CHANGE");
        }
        if ("ended".equals(oldStatus)) {
            return validation("EVENT_STATUS_TERMINAL");
        }
        boolean validTransition = ("upcoming".equals(oldStatus)
                && Set.of("ongoing", "ended").contains(status))
                || ("ongoing".equals(oldStatus) && "ended".equals(status));
        if (!validTransition) {
            return validation("EVENT_STATUS_TRANSITION_INVALID");
        }
        if ("ongoing".equals(status)) {
            if (H4EventRuleService.isRetiredEvent(id)) return validation("EVENT_CODE_UNSUPPORTED");
            var trialGate = requireTrialGateForH4Mutation();
            if (trialGate != null) return trialGate;
            var localized = eventPublicationContent(id, approved && !preview,
                    eventPublicationFields(current.get("targetType"), current.get("rewardType"), current.get("rewardAmount"), rule));
            if (localized != null) return localized;
        }
        BigDecimal openingReward = "ongoing".equals(status) && !hasRule && legacyEventRewardWindow(id, current)
                ? legacyEventCashAmount(current) : BigDecimal.ZERO;
        boolean amplifies = openingReward.signum() > 0;
        if (review) {
            var result = row("approvalRequired", amplifies, "current", oldStatus, "proposed", status);
            if (amplifies) {
                result.put("proposedReward", row("asset", legacyEventAsset(current), "amount", openingReward.toPlainString()));
            }
            return ApiResult.ok(result);
        }
        var approval = h4ApprovalGate(amplifies, approved);
        if (approval != null) return approval;
        if (preview) return ApiResult.ok(Map.of());
        if (!amplifies && "ongoing".equals(status) && rewardFlow(stringValue(current.get("rewardName"), "0 UVT")).signum() > 0
                && coverageBelowRedline()) {
            return coverageRedline();
        }
        if ("ongoing".equals(status) && !approved) {
            var localized = saveEventPublicationCopy(id, request.operator(), Map.of(
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim(),
                    "operation", "EVENT_STATUS_UPDATE", "sourceLocale", "en"));
            if (!localized.complete()) return ApiResult.fail(422, "EVENT_LOCALIZED_CONTENT_INCOMPLETE",
                    eventPublicationDetails(id, localized));
        }
        if (!"ongoing".equals(status) && hasRule) h4EventRules.stop(id);
        if (!updateBusinessEventStatus(id, status)) {
            if ("ongoing".equals(status)) {
                throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "QUEST_EVENT_BUSINESS_TABLE_UPDATE_FAILED");
            }
            return validation("QUEST_EVENT_BUSINESS_TABLE_UPDATE_FAILED");
        }
        if (!"ongoing".equals(status) && eventFeatured(id)) {
            if (!updateBusinessEventFeatured(id, false)) {
                return validation("QUEST_EVENT_BUSINESS_TABLE_UPDATE_FAILED");
            }
        }
        audit("H4_EVENT_STATUS_CHANGED", "GROWTH_EVENT", id, request.operator(), Map.of(
                "eventId", id,
                "oldStatus", oldStatus,
                "newStatus", status,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = questEventOverview().getData();
        response.put("updated", Map.of("eventId", id, "field", "status", "value", status));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateQuestEventFeatured(
            String idempotencyKey,
            String eventId,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        ApiResult<Map<String, Object>> trialGate = requireTrialGateForH4Mutation();
        if (trialGate != null) {
            return trialGate;
        }
        ensureQuestEventSeedData();
        String id = normalizeEventId(eventId);
        Boolean featured = parseBooleanValue(request.value());
        if (featured == null) {
            return validation("BOOLEAN_VALUE_INVALID");
        }
        if (questEventMapper.isEmpty()) {
            return validation("QUEST_EVENT_BUSINESS_TABLE_UNAVAILABLE");
        }
        if (!"H4_EVENT".equals(questEventMapper.get().lockGrowthMutation("H4_EVENT"))) {
            return validation("H4_EVENT_MUTEX_UNAVAILABLE");
        }
        questEventMapper.get().lockEventRowsForUpdate();
        String oldFeatured = String.valueOf(eventFeatured(id));
        if (!expectedTextMatches(request.expectedValue(), oldFeatured)) {
            return validation("EVENT_CONFIG_STALE");
        }
        if (oldFeatured.equalsIgnoreCase(String.valueOf(featured))) {
            return validation("EVENT_CONFIG_NO_CHANGE");
        }
        if (featured && !"ongoing".equals(eventStatus(id))) {
            return validation("EVENT_FEATURED_REQUIRES_ONGOING");
        }
        if (featured) {
            // This must be a current locking read, not the read-model snapshot:
            // two commands can establish snapshots before one waits on H4_EVENT.
            if (!questEventMapper.get().featuredOngoingEventIdsForUpdate(id).isEmpty()) {
                return validation("EVENT_FEATURED_UNIQUE_VIOLATION");
            }
        }
        if (!updateBusinessEventFeatured(id, featured)) {
            return validation("QUEST_EVENT_BUSINESS_TABLE_UPDATE_FAILED");
        }
        audit("H4_EVENT_FEATURED_CHANGED", "GROWTH_EVENT", id, request.operator(), Map.of(
                "eventId", id,
                "featured", featured,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = questEventOverview().getData();
        response.put("updated", Map.of("eventId", id, "field", "featured", "value", featured));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> checkIn() {
        ensureCheckInSeedData();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H5");
        response.put("rewardAsset", "UVT");
        response.put("baseRewardNex", currentCheckInValue("baseRewardNex"));
        response.put("streakBonusNex", currentCheckInValue("streakBonusNex"));
        response.put("luckyMultiplierMax", currentCheckInValue("luckyMultiplierMax"));
        response.put("stats", checkInStats());
        response.put("rules", checkInRules());
        response.put("streakMilestones", streakMilestones());
        response.put("streakDistribution", streakDistribution());
        response.put("powerUps", powerUpManagementRows());
        response.put("earnMilestones", earnMilestones());
        response.put("tickInterval", tickInterval());
        response.put("coverage", coverage());
        response.put("pointsSystemStatus", "SUNSET_HISTORY_ONLY");
        response.put("disabledOutputs", List.of("已退役积分账本写入", "已退役积分兑换"));
        response.put("sources", List.of(
                "nx_growth_checkin_rule",
                "nx_daily_check_in",
                "nx_user_streak",
                "nx_streak_milestone",
                "nx_user_streak_power_up",
                "nx_earning_milestone_rule",
                "nx_earning_milestone"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> updateCheckIn(String idempotencyKey, GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String key = normalizeCheckInKey(request.key());
        BigDecimal oldValue = currentCheckInValue(key);
        BigDecimal newValue = normalizeCheckInValue(key, request.value());
        if (newValue.compareTo(oldValue) > 0 && coverageBelowRedline()) {
            return coverageRedline();
        }
        String ruleKey = checkInRewardRuleKey(key);
        ensureGrowthBusinessTables();
        if (questEventMapper.isEmpty()) {
            return validation("CHECKIN_RULE_BUSINESS_TABLE_UNAVAILABLE");
        }
        questEventMapper.get().upsertCheckInRuleValue(
                ruleKey,
                newValue.toPlainString(),
                "NUMBER",
                checkInRuleHot(ruleKey),
                checkInRuleSortOrder(ruleKey));
        audit("H5_CHECKIN_NEX_CONFIG_CHANGED", "CHECKIN_NEX_REWARD", ruleKey, request.operator(), Map.of(
                "key", key,
                "oldValue", oldValue,
                "newValue", newValue,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of("key", key, "source", "nx_growth_checkin_rule", "ruleKey", ruleKey, "oldValue", oldValue, "newValue", newValue));
        return ApiResult.ok(response);
    }

    /**
     * Proposal creation uses the same persisted check-in rule value and stale comparison as approval.
     * Missing/blank expectations keep the existing approval-time fallback; this guard never replaces the
     * operator's expected value with the current value.
     */
    public ApiResult<Void> validateCheckInRuleProposal(Map<String, Object> params) {
        if (params == null) {
            return ApiResult.ok();
        }
        Object expectedValue = params.get("expectedValue");
        Object ruleKey = params.get("ruleKey");
        if (!(expectedValue instanceof String expected) || !StringUtils.hasText(expected)
                || !(ruleKey instanceof String rawKey) || !StringUtils.hasText(rawKey)) {
            return ApiResult.ok();
        }
        String key = normalizeCheckInRuleKey(rawKey);
        if (questEventMapper.isEmpty()) {
            return ApiResult.ok();
        }
        String persistedValue = questEventMapper.get().checkInRuleValue(key);
        if (!StringUtils.hasText(persistedValue)) {
            return ApiResult.ok();
        }
        return persistedValue.equals(expected.trim())
                ? ApiResult.ok()
                : ApiResult.fail(409, "H5_CONFIG_STALE");
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateCheckInRule(
            String idempotencyKey,
            String ruleKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("H", "checkin_rule", ruleKey) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String key = normalizeCheckInRuleKey(ruleKey);
        String value = requireText(request.value(), "value is required");
        String persistedValue = questEventMapper.isEmpty()
                ? null
                : questEventMapper.get().checkInRuleValue(key);
        if (!StringUtils.hasText(persistedValue)) {
            return validation("CHECKIN_RULE_BUSINESS_ROW_NOT_FOUND");
        }
        String expectedValue = StringUtils.hasText(request.expectedValue())
                ? request.expectedValue().trim()
                : persistedValue;
        if (!persistedValue.equals(expectedValue)) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        if (Set.of("baseline", "bonus7", "p15", "p2", "broken").contains(key)) {
            BigDecimal oldValue = currentCheckInRuleNumber(key);
            BigDecimal newValue = normalizeCheckInRuleNumber(key, value);
            if (("p15".equals(key) || "p2".equals(key)) && luckyProbabilitySum(key, newValue).compareTo(new BigDecimal("100")) > 0) {
                return validation("LUCKY_PROBABILITY_SUM_EXCEEDS_100");
            }
            if (amplifiesCheckInRule(key, oldValue, newValue) && coverageBelowRedline()) {
                return coverageRedline();
            }
            value = newValue.toPlainString();
        }
        ensureGrowthBusinessTables();
        if (questEventMapper.isEmpty()) {
            return validation("CHECKIN_RULE_BUSINESS_TABLE_UNAVAILABLE");
        }
        if (questEventMapper.get().updateCheckInRuleValueCas(
                key,
                value,
                persistedValue,
                checkInRuleValueType(key),
                checkInRuleHot(key),
                checkInRuleSortOrder(key)) != 1) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        audit("H5_CHECKIN_RULE_CHANGED", "CHECKIN_RULE", key, request.operator(), Map.of(
                "key", key,
                "value", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of("key", key, "source", "nx_growth_checkin_rule", "value", value));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateStreakMilestone(
            String idempotencyKey,
            int milestoneId,
            GrowthConfigUpdateRequest request) {
        return updateStreakMilestone(idempotencyKey, milestoneId, request, null, false);
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedStreakMilestone(
            String idempotencyKey, int milestoneId, GrowthConfigUpdateRequest request,
            Map<?, ?> expectedBefore, AuditLockTarget target) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h5_streak_milestone", String.valueOf(milestoneId)).equals(target)) {
            return ApiResult.fail(403, "H5_APPROVAL_FORBIDDEN");
        }
        return updateStreakMilestone(idempotencyKey, milestoneId, request, expectedBefore, true);
    }

    private ApiResult<Map<String, Object>> updateStreakMilestone(
            String idempotencyKey, int milestoneId, GrowthConfigUpdateRequest request,
            Map<?, ?> expectedBefore, boolean approved) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        Map<String, Object> before = lockStreakMilestoneState(milestoneId);
        if (approved && !before.equals(expectedBefore)) {
            if (expectedBefore != null && before.keySet().equals(expectedBefore.keySet())
                    && before.get("id").equals(expectedBefore.get("id"))
                    && Objects.equals(request.expectedValue(), expectedBefore.get("reward"))
                    && isCompleteActiveStreakSnapshot(expectedBefore)
                    && isCompleteActiveStreakSnapshot(before)) {
                throw new H5ApprovalRecheckFailure(409, "H5_CONFIG_STALE");
            }
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        requireActiveStreakMilestone(before);
        if (StringUtils.hasText(request.expectedValue())
                && !before.get("reward").equals(approved ? request.expectedValue() : request.expectedValue().trim())) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        String reward = requireText(request.value(), "reward is required");
        StreakReward oldReward = currentStreakReward(before);
        StreakReward newReward = parseStreakReward(reward, before, oldReward);
        boolean amplifies = streakRewardAmplifies(oldReward, newReward);
        if (amplifies) {
            if (!approved) return ApiResult.fail(409, "H5_APPROVAL_REQUIRED");
            requireH5Coverage(Objects.equals(request.expectedValue(), before.get("reward"))
                    && isCompleteActiveStreakSnapshot(before));
        } else if (approved) {
            return ApiResult.fail(422, "H5_APPROVAL_NOT_REQUIRED");
        }
        if (questEventMapper.get().updateStreakMilestoneRewardCas(
                milestoneId, reward, newReward.type(), newReward.amount(), before) != 1) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        audit("H5_STREAK_MILESTONE_CHANGED", "STREAK_MILESTONE", String.valueOf(milestoneId), request.operator(), Map.of(
                "milestoneId", milestoneId,
                "before", before,
                "after", Map.of("reward", reward, "rewardType", newReward.type(), "amount", newReward.amount(),
                        "badgeCode", before.get("badgeCode") == null ? "" : before.get("badgeCode")),
                "reward", reward,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of("milestoneId", milestoneId, "source", "nx_streak_milestone", "reward", reward));
        return ApiResult.ok(response);
    }

    @Transactional
    public Map<String, Object> streakMilestoneApprovalBefore(int milestoneId, String expectedReward) {
        Map<String, Object> before = lockStreakMilestoneState(milestoneId);
        requireActiveStreakMilestone(before);
        if (expectedReward == null || !before.get("reward").equals(expectedReward)) {
            throw new BizException(409, "H5_CONFIG_STALE");
        }
        return before;
    }

    @Transactional
    public ApiResult<H5ConfigReview> previewStreakMilestoneApproval(int milestoneId, GrowthConfigUpdateRequest request) {
        var guard = requireCommand("H5_PREVIEW", request == null ? null : request.reason());
        if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        Map<String, Object> before = streakMilestoneApprovalBefore(milestoneId, request.expectedValue());
        String reward = requireText(request.value(), "reward is required");
        StreakReward oldReward = currentStreakReward(before);
        StreakReward newReward = parseStreakReward(reward, before, oldReward);
        if (!streakRewardAmplifies(oldReward, newReward)) return ApiResult.fail(422, "H5_APPROVAL_NOT_REQUIRED");
        requireH5Coverage();
        return ApiResult.ok(new H5ConfigReview(new AuditLockTarget("H", "h5_streak_milestone", String.valueOf(milestoneId)),
                "放宽连签里程碑奖励", streakRewardSummary(before, oldReward),
                streakRewardSummary(before, newReward) + "；批准后尚未领取者按新配置领取，已领取者不补发"));
    }

    private Map<String, Object> lockStreakMilestoneState(int milestoneId) {
        Map<String, Object> row = questEventMapper.map(mapper -> mapper.lockStreakMilestone(milestoneId)).orElse(null);
        if (row == null) throw new BizException(422, "STREAK_MILESTONE_ID_INVALID");
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("id", milestoneId);
        before.put("day", ((Number) row.get("day")).intValue());
        before.put("rewardType", row.get("rewardType"));
        before.put("amount", ((BigDecimal) row.get("amount")).stripTrailingZeros().toPlainString());
        before.put("reward", row.get("reward"));
        before.put("badgeCode", row.get("badgeCode"));
        before.put("status", ((Number) row.get("status")).intValue());
        before.put("deleted", ((Number) row.get("deleted")).intValue());
        return before;
    }

    private void requireActiveStreakMilestone(Map<String, Object> before) {
        if (!isActiveStreakSnapshot(before)) {
            throw new BizException(422, "STREAK_MILESTONE_ID_INVALID");
        }
    }

    private static boolean isActiveStreakSnapshot(Map<?, ?> snapshot) {
        return Integer.valueOf(1).equals(snapshot.get("status")) && Integer.valueOf(0).equals(snapshot.get("deleted"));
    }

    private static boolean isCompleteActiveStreakSnapshot(Map<?, ?> snapshot) {
        Object badgeCode = snapshot.get("badgeCode");
        if (!isActiveStreakSnapshot(snapshot) || !(snapshot.get("day") instanceof Integer)
                || !(snapshot.get("reward") instanceof String reward) || !StringUtils.hasText(reward)
                || reward.codePointCount(0, reward.length()) > 128
                || !(snapshot.get("rewardType") instanceof String type)
                || !(snapshot.get("amount") instanceof String amount)
                || !amount.matches("(?:0|[1-9][0-9]{0,11})(?:\\.[0-9]{0,5}[1-9])?")
                || (badgeCode != null && !(badgeCode instanceof String code && code.codePointCount(0, code.length()) <= 64))) {
            return false;
        }
        String rewardType = type.toUpperCase(Locale.ROOT);
        return (!"BADGE".equals(rewardType) || StringUtils.hasText((String) badgeCode))
                && new StreakReward(rewardType, new BigDecimal(amount)).isSupported();
    }

    public static final class H5ApprovalRecheckFailure extends BizException {
        private H5ApprovalRecheckFailure(int code, String reason) {
            super(code, reason);
        }
    }

    private record StreakReward(String type, BigDecimal amount) {
        boolean isSupported() {
            return Set.of("UVT", "USDT", "SPIN", "BADGE").contains(type) && amount.signum() >= 0
                    && (!"SPIN".equals(type) || (amount.stripTrailingZeros().scale() <= 0
                        && amount.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0));
        }
    }

    private StreakReward currentStreakReward(Map<String, Object> before) {
        String type = String.valueOf(before.get("rewardType")).toUpperCase(Locale.ROOT);
        StreakReward reward = new StreakReward(type, new BigDecimal((String) before.get("amount")));
        if (!reward.isSupported()) {
            throw new BizException(422, "STREAK_REWARD_STATE_UNSUPPORTED");
        }
        return reward;
    }

    private StreakReward parseStreakReward(String reward, Map<String, Object> before, StreakReward oldReward) {
        if (reward.length() > 128) throw new BizException(422, "STREAK_REWARD_TEXT_TOO_LONG");
        String text = reward.toUpperCase(Locale.ROOT);
        if (Pattern.compile("(?<![A-Z0-9_])(?:NEX|POINTS)(?![A-Z0-9_])|积分").matcher(text).find()) {
            throw new BizException(422, "REWARD_TYPE_UNSUPPORTED");
        }
        List<String> types = new ArrayList<>();
        if (Pattern.compile("(?<![A-Z0-9_])UVT(?![A-Z0-9_])").matcher(text).find()) types.add("UVT");
        if (Pattern.compile("(?<![A-Z0-9_])USDT(?![A-Z0-9_])|\\$").matcher(text).find()) types.add("USDT");
        if (Pattern.compile("(?<![A-Z0-9_])SPIN(?![A-Z0-9_])|转盘").matcher(text).find()) types.add("SPIN");
        if (Pattern.compile("(?<![A-Z0-9_])BADGE(?![A-Z0-9_])|徽章").matcher(text).find()) types.add("BADGE");
        if (types.isEmpty()) throw new BizException(422, "REWARD_TYPE_UNSUPPORTED");
        if (types.size() != 1) throw new BizException(422, "STREAK_REWARD_AMBIGUOUS");
        String type = types.get(0);
        if ("BADGE".equals(type)) {
            String code = (String) before.get("badgeCode");
            if (!StringUtils.hasText(code) || questEventMapper.get().activeStreakBadge(code) != 1) {
                throw new BizException(422, "STREAK_BADGE_NOT_CONFIGURED");
            }
            return new StreakReward(type, "BADGE".equals(oldReward.type()) ? oldReward.amount() : BigDecimal.ZERO);
        }
        String number = "[0-9]+(?:\\.[0-9]+)?";
        String label = "SPIN".equals(type) ? "(?:(?:LUCKY\\s+)?SPIN(?:\\s*票)?|转盘票?)" : type;
        String expression = "(?:\\+?" + number + "\\s*" + label + "|" + label + "\\s*[×X*]?\\s*\\+?" + number
                + ("USDT".equals(type) ? "|\\$\\s*\\+?" + number + "(?:\\s*USDT)?" : "") + ")";
        if (!text.matches(expression)) throw new BizException(422, "STREAK_REWARD_AMOUNT_INVALID");
        Matcher quantity = Pattern.compile(number).matcher(text);
        quantity.find();
        BigDecimal amount = new BigDecimal(quantity.group());
        if (amount.stripTrailingZeros().scale() > 6 || amount.setScale(6).precision() > 18) {
            throw new BizException(422, "STREAK_REWARD_AMOUNT_PRECISION_INVALID");
        }
        if (amount.signum() <= 0) throw new BizException(422, "STREAK_REWARD_AMOUNT_INVALID");
        if ("SPIN".equals(type) && (amount.stripTrailingZeros().scale() > 0
                || amount.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0)) {
            throw new BizException(422, "STREAK_SPIN_INTEGER_REQUIRED");
        }
        return new StreakReward(type, amount);
    }

    private boolean streakRewardAmplifies(StreakReward before, StreakReward after) {
        // Independent wallet assets and actual tickets have no approved netting or exchange valuation.
        return !"BADGE".equals(after.type()) && after.amount().compareTo(
                before.type().equals(after.type()) ? before.amount() : BigDecimal.ZERO) > 0;
    }

    private String streakRewardSummary(Map<String, Object> before, StreakReward reward) {
        String amount = reward.amount().stripTrailingZeros().toPlainString();
        String display = switch (reward.type()) {
            case "SPIN" -> "抽奖 " + amount + " 次";
            case "BADGE" -> "徽章：" + before.get("badgeCode");
            default -> amount + " " + reward.type();
        };
        return "连签 " + before.get("day") + " 天；" + display;
    }

    @Transactional
    public ApiResult<Map<String, Object>> updatePowerUp(
            String idempotencyKey,
            int powerUpId,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        List<Map<String, Object>> rows = powerUps();
        Optional<Map<String, Object>> current = indexedBusinessRow(rows, powerUpId);
        if (current.isEmpty()) {
            return validation("POWER_UP_ID_INVALID");
        }
        if (Boolean.FALSE.equals(current.get().get("businessAvailable"))) {
            return validation("H5_POWER_UP_BUSINESS_RETIRED");
        }
        String key = requireText(request.key(), "Power-up key is required");
        if (!Set.of("day", "note").contains(key)) {
            return validation("POWER_UP_KEY_INVALID");
        }
        if ("note".equals(key) && !"CHECKIN_MULTIPLIER".equals(current.get().get("effectType"))) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        String value = requireText(request.value(), "value is required");
        String persistedValue = "day".equals(key)
                ? String.valueOf(current.get().get("day"))
                : String.valueOf(current.get().getOrDefault("note", ""));
        String expectedValue = StringUtils.hasText(request.expectedValue())
                ? request.expectedValue().trim()
                : persistedValue;
        if (!persistedValue.equals(expectedValue)) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        int updated;
        if ("day".equals(key)) {
            BigDecimal oldDay = rowDecimal(current.get(), "day");
            BigDecimal parsedDay = parseDecimal(value);
            if (parsedDay.stripTrailingZeros().scale() > 0) return validation("POWER_UP_DAY_INTEGER_REQUIRED");
            BigDecimal newDay = bounded(parsedDay, BigDecimal.ONE, new BigDecimal("365"));
            // Unlocking earlier increases reward exposure; delaying the unlock is restrictive.
            if (newDay.compareTo(oldDay) < 0) return ApiResult.fail(409, "H5_APPROVAL_REQUIRED");
            value = newDay.toBigIntegerExact().toString();
            updated = questEventMapper.isEmpty() ? 0 : questEventMapper.get().updatePowerUpDayCas(
                    powerUpId, Integer.parseInt(value), Integer.parseInt(persistedValue));
        } else {
            if (powerUpNoteAmplifies(current.get(), value)) return ApiResult.fail(409, "H5_APPROVAL_REQUIRED");
            updated = questEventMapper.isEmpty() ? 0 : questEventMapper.get().updatePowerUpNoteCas(
                    powerUpId, value, persistedValue);
        }
        if (updated <= 0) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        audit("H5_POWER_UP_CHANGED", "POWER_UP", String.valueOf(powerUpId), request.operator(), Map.of(
                "powerUpId", powerUpId,
                "key", key,
                "value", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of("powerUpId", powerUpId, "source", "nx_streak_power_up", "key", key, "value", value));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedEarnMilestoneCreate(
            String idempotencyKey, GrowthEarnMilestoneCreateRequest request, AuditLockTarget target) {
        String key = request.milestoneKey();
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h5_earn_milestone", key).equals(target)) {
            return ApiResult.fail(403, "H5_APPROVAL_FORBIDDEN");
        }
        var guard = requireCommand(idempotencyKey, request.reason());
        if (guard != null) return guard;
        if (questEventMapper.isEmpty()
                || !"H5_MILESTONE".equals(questEventMapper.get().lockGrowthMutation("H5_MILESTONE"))) {
            return validation("H5_MILESTONE_MUTEX_UNAVAILABLE");
        }
        var mapper = questEventMapper.get();
        validateEarnMilestoneCreation(mapper, request);
        requireH5Coverage(true);
        mapper.insertEarnMilestoneRule(key, request.label(), request.thresholdUsd(), request.rewardNex(),
                request.sortOrder().intValueExact());
        audit("H5_EARN_MILESTONE_CREATED", "EARN_MILESTONE", key, null, Map.of(
                "key", key, "label", request.label(), "sortOrder", request.sortOrder(),
                "thresholdUsd", request.thresholdUsd(), "rewardNex", request.rewardNex(),
                "operationId", A2ReplayContext.operationId(), "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(Map.of("key", key, "source", "nx_earning_milestone_rule"));
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateEarnMilestone(
            String idempotencyKey,
            String milestoneKey,
            GrowthEarnMilestoneUpdateRequest request) {
        return updateEarnMilestone(idempotencyKey, milestoneKey, request, null, null, false);
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedEarnMilestone(
            String idempotencyKey, String milestoneKey, GrowthEarnMilestoneUpdateRequest request,
            BigDecimal expectedThreshold, BigDecimal expectedReward, AuditLockTarget target) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h5_earn_milestone", milestoneKey).equals(target)) {
            return ApiResult.fail(403, "H5_APPROVAL_FORBIDDEN");
        }
        return updateEarnMilestone(idempotencyKey, milestoneKey, request, expectedThreshold, expectedReward, true);
    }

    private ApiResult<Map<String, Object>> updateEarnMilestone(
            String idempotencyKey, String milestoneKey, GrowthEarnMilestoneUpdateRequest request,
            BigDecimal expectedThreshold, BigDecimal expectedReward, boolean approved) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (questEventMapper.isEmpty()
                || !"H5_MILESTONE".equals(questEventMapper.get().lockGrowthMutation("H5_MILESTONE"))) {
            return validation("H5_MILESTONE_MUTEX_UNAVAILABLE");
        }
        String key = normalizeEarnMilestoneKey(milestoneKey);
        List<Map<String, Object>> rows = earnMilestones();
        Optional<Map<String, Object>> current = earnMilestoneRow(rows, key);
        if (current.isEmpty()) {
            return validation("EARN_MILESTONE_BUSINESS_ROW_NOT_FOUND");
        }
        BigDecimal oldThreshold = earnMilestoneThreshold(current.get());
        BigDecimal oldReward = earnMilestoneReward(current.get());
        boolean comparableSnapshot = approved && current.get().get("nex") != null
                && validEarnMilestoneAmounts(oldThreshold, oldReward)
                && validEarnMilestoneAmounts(expectedThreshold, expectedReward);
        if (approved && (expectedThreshold == null || expectedReward == null
                || oldThreshold.compareTo(expectedThreshold) != 0 || oldReward.compareTo(expectedReward) != 0)) {
            if (comparableSnapshot) throw new H5ApprovalRecheckFailure(409, "H5_CONFIG_STALE");
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        if (request.thresholdUsd() == null || request.rewardNex() == null) {
            return validation("EARN_MILESTONE_AMOUNTS_REQUIRED");
        }
        if (request.thresholdUsd().stripTrailingZeros().scale() > 6 || request.rewardNex().stripTrailingZeros().scale() > 6) {
            return validation("EARN_MILESTONE_AMOUNT_PRECISION_INVALID");
        }
        BigDecimal newThreshold = bounded(request.thresholdUsd(), BigDecimal.ONE, EARN_MILESTONE_AMOUNT_MAX);
        BigDecimal newReward = bounded(request.rewardNex(), BigDecimal.ZERO, EARN_MILESTONE_AMOUNT_MAX);
        if (!earnMilestonesRemainOrdered(rows, key, newThreshold)) {
            return validation("EARN_MILESTONE_THRESHOLD_ORDER_INVALID");
        }
        if (newReward.compareTo(oldReward) > 0 || newThreshold.compareTo(oldThreshold) < 0) {
            if (!approved) return ApiResult.fail(409, "H5_APPROVAL_REQUIRED");
            requireH5Coverage(comparableSnapshot);
        }
        if (questEventMapper.isEmpty()
                || questEventMapper.get().updateEarnMilestoneRuleCas(key, newThreshold, newReward, oldThreshold, oldReward) <= 0) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        audit("H5_EARN_MILESTONE_CHANGED", "EARN_MILESTONE", key, request.operator(), Map.of(
                "key", key,
                "oldThresholdUsd", oldThreshold,
                "newThresholdUsd", newThreshold,
                "oldRewardNex", oldReward,
                "newRewardNex", newReward,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of(
                "key", key,
                "source", "nx_earning_milestone_rule",
                "oldThresholdUsd", oldThreshold,
                "newThresholdUsd", newThreshold,
                "oldRewardNex", oldReward,
                "newRewardNex", newReward));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> updateEarnMilestoneTickInterval(
            String idempotencyKey,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        BigDecimal seconds;
        try {
            seconds = bounded(parseDecimal(request.value()), BigDecimal.ONE, new BigDecimal("60"));
        } catch (IllegalArgumentException ex) {
            return validation("TICK_INTERVAL_OUT_OF_RANGE");
        }
        String value = String.valueOf(seconds.setScale(0, RoundingMode.DOWN).intValue());
        configFacade.upsertAdminValue(EARN_TICK_INTERVAL_KEY, value, "NUMBER", "growth", "H5 milestone tick interval");
        audit("H5_TICK_INTERVAL_CHANGED", "EARN_MILESTONE_TICK", EARN_TICK_INTERVAL_KEY, request.operator(), Map.of(
                "seconds", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        response.put("updated", Map.of("configKey", EARN_TICK_INTERVAL_KEY, "seconds", value));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> withdrawGate() {
        ensureWithdrawGateSeedData();
        return withdrawGate(configFacade.activeValuesByKeys(List.of(WITHDRAW_MIN_BALANCE_KEY, WITHDRAW_HOLD_DAYS_KEY)));
    }

    private ApiResult<Map<String, Object>> withdrawGate(Map<String, String> values) {
        boolean disclosureGateActive = disclosureGateActive(WITHDRAW_STAKING_DISCLOSURE_GATE_KEY);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "D5_H1");
        response.put("asset", "UVT");
        response.put("enabled", !disclosureGateActive);
        response.put("blockedBy", disclosureGateActive ? "I5_DISCLOSURE_GATE" : null);
        response.put("disclosureGate", Map.of("staking", disclosureGateActive));
        response.put("minBalanceNex", parseDecimal(values.get(WITHDRAW_MIN_BALANCE_KEY), BigDecimal.ZERO));
        response.put("holdDays", parseDecimal(values.get(WITHDRAW_HOLD_DAYS_KEY), BigDecimal.ZERO).intValue());
        response.put("canonicalOwner", "H1");
        response.put("mirrors", List.of("D5 withdrawal parameters", "D2 withdrawal queue readonly"));
        response.put("retiredReplacement", "withdrawPointsRatio -> withdrawNexGate");
        response.put("sources", List.of(
                "nx_config_item:" + WITHDRAW_MIN_BALANCE_KEY,
                "nx_config_item:" + WITHDRAW_HOLD_DAYS_KEY,
                "nx_emergency_control_setting:" + WITHDRAW_STAKING_DISCLOSURE_GATE_KEY));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> vouchers() {
        return voucherResponse(false);
    }

    /** GET /growth/vouchers only: adds real pending H7 approval metadata without touching write paths. */
    public ApiResult<Map<String, Object>> vouchersForRead() {
        return voucherResponse(true);
    }

    private ApiResult<Map<String, Object>> voucherResponse(boolean includePendingApproval) {
        List<Map<String, Object>> rows = voucherRows();
        if (includePendingApproval) {
            rows = withVoucherPendingApprovals(rows);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H7");
        response.put("vouchers", rows);
        response.put("skus", voucherSkuOptions());
        response.put("stats", row(
                "total", rows.size(),
                "active", rows.stream().filter(voucher -> "active".equals(voucher.get("status"))).count(),
                "paused", rows.stream().filter(voucher -> "paused".equals(voucher.get("status"))).count(),
                "popup", rows.stream()
                        .filter(voucher -> "active".equals(voucher.get("status")))
                        .filter(voucher -> Boolean.TRUE.equals(voucher.get("popupEnabled")))
                        .filter(voucher -> Boolean.TRUE.equals(voucher.get("popupCadenceEnabled")))
                        .count()));
        response.put("sources", List.of(
                "nx_growth_voucher",
                "nx_growth_voucher_grant",
                "nx_device_sku"));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> createVoucher(String idempotencyKey, GrowthVoucherRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        try {
            List<Map<String, Object>> rows = new ArrayList<>(voucherRows());
            Map<String, Object> next = normalizeVoucher(request, null);
            String id = next.get("id").toString();
            if ("active".equals(stringValue(next.get("status"), ""))) {
                long endAt = longValue(next.get("endAt"));
                if (endAt > 0 && endAt < System.currentTimeMillis()) {
                    return ApiResult.fail(409, "H7_VOUCHER_EXPIRED");
                }
            }
            if (rows.stream().anyMatch(row -> id.equals(row.get("id")))) {
                return validation("VOUCHER_ID_ALREADY_EXISTS");
            }
            if (voucherMapper.isEmpty()) {
                return validation("VOUCHER_BUSINESS_TABLE_UNAVAILABLE");
            }
            voucherMapper.get().insertVoucher(
                    id,
                    stringValue(next.get("name"), ""),
                    stringValue(next.get("type"), ""),
                    voucherNumberValue(next.get("amountUSD")),
                    voucherNumberValue(next.get("percent")),
                    voucherNumberValue(next.get("minPurchaseUSD")),
                    voucherNumberValue(next.get("maxDiscountUSD")),
                    toJsonString(normalizeStringList(castStringList(next.get("applicableSkus")), 16, 40)),
                    stringValue(next.get("audience"), ""),
                    longValue(next.get("startAt")),
                    longValue(next.get("endAt")),
                    toJsonString(normalizeStringList(castStringList(next.get("claimSurfaces")), 8, 20)),
                    Boolean.TRUE.equals(next.get("popupEnabled")),
                    longValue(next.get("popupDelayMs")),
                    longValue(next.get("popupCooldownHours")),
                    longValue(next.get("popupMaxPerSession")),
                    Boolean.TRUE.equals(next.get("popupCadenceEnabled")),
                    Boolean.TRUE.equals(next.get("stackWithTrial")),
                    Boolean.TRUE.equals(next.get("stackWithOthers")),
                    Boolean.TRUE.equals(next.get("splittable")),
                    longValue(next.get("issuanceLimit")),
                    stringValue(next.get("status"), ""),
                    request.operator());
            voucherRulesChanged();
            audit("H7_VOUCHER_CREATED", "VOUCHER", id, request.operator(), Map.of(
                    "voucherId", id,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = vouchers().getData();
            response.put("updated", Map.of("voucherId", id, "action", "created"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateVoucher(String idempotencyKey, String voucherId, GrowthVoucherRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        try {
            String id = normalizeVoucherId(voucherId);
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("H", "voucher", id) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            Map<String, Object> next = normalizeVoucher(request, id);
            long expectedVersion = expectedVoucherVersion(request.expectedVersion());
            if (voucherMapper.isEmpty()) {
                return validation("VOUCHER_BUSINESS_TABLE_UNAVAILABLE");
            }
            GrowthVoucherMapper mapper = voucherMapper.get();
            Map<String, Object> current = mapper.lockVoucherTemplate(id);
            if (current == null) {
                return validation("VOUCHER_NOT_FOUND");
            }
            if (longValue(current.get("version")) != expectedVersion) {
                return ApiResult.fail(409, "H7_VOUCHER_STALE");
            }
            if ("active".equals(stringValue(next.get("status"), ""))
                    && !"active".equalsIgnoreCase(stringValue(current.get("status"), ""))) {
                long endAt = longValue(next.get("endAt"));
                if (endAt > 0 && endAt < System.currentTimeMillis()) {
                    return ApiResult.fail(409, "H7_VOUCHER_EXPIRED");
                }
            }
            String nextType = stringValue(next.get("type"), "");
            if (!nextType.equalsIgnoreCase(stringValue(current.get("type"), ""))
                    && mapper.findIssuedGrantForUpdate(id) != null) {
                return ApiResult.fail(409, "H7_VOUCHER_TYPE_LOCKED_AFTER_ISSUE");
            }
            int updatedRows = mapper.updateVoucher(
                    id,
                    stringValue(next.get("name"), ""),
                    nextType,
                    voucherNumberValue(next.get("amountUSD")),
                    voucherNumberValue(next.get("percent")),
                    voucherNumberValue(next.get("minPurchaseUSD")),
                    voucherNumberValue(next.get("maxDiscountUSD")),
                    toJsonString(normalizeStringList(castStringList(next.get("applicableSkus")), 16, 40)),
                    stringValue(next.get("audience"), ""),
                    longValue(next.get("startAt")),
                    longValue(next.get("endAt")),
                    toJsonString(normalizeStringList(castStringList(next.get("claimSurfaces")), 8, 20)),
                    Boolean.TRUE.equals(next.get("popupEnabled")),
                    longValue(next.get("popupDelayMs")),
                    longValue(next.get("popupCooldownHours")),
                    longValue(next.get("popupMaxPerSession")),
                    Boolean.TRUE.equals(next.get("popupCadenceEnabled")),
                    Boolean.TRUE.equals(next.get("stackWithTrial")),
                    Boolean.TRUE.equals(next.get("stackWithOthers")),
                    request.splittable() == null && truthy(current.get("splittable")),
                    longValue(next.get("issuanceLimit")),
                    stringValue(next.get("status"), ""),
                    expectedVersion,
                    request.operator());
            if (updatedRows == 0) {
                return ApiResult.fail(409, "H7_VOUCHER_STALE");
            }
            voucherRulesChanged();
            audit("H7_VOUCHER_UPDATED", "VOUCHER", id, request.operator(), Map.of(
                    "voucherId", id,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = vouchers().getData();
            response.put("updated", Map.of("voucherId", id, "action", "updated"));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateVoucherStatus(String idempotencyKey, String voucherId, GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        try {
            String id = normalizeVoucherId(voucherId);
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("H", "voucher", id) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            String status = normalizeVoucherStatus(request.value());
            long expectedVersion = expectedVoucherVersion(request.expectedValue());
            List<Map<String, Object>> rows = new ArrayList<>(voucherRows());
            int currentIndex = voucherIndex(rows, id);
            Map<String, Object> current = rows.get(currentIndex);
            if (longValue(current.get("version")) != expectedVersion) {
                return ApiResult.fail(409, "H7_VOUCHER_STALE");
            }
            if ("active".equals(status) && !"active".equalsIgnoreCase(stringValue(current.get("status"), ""))) {
                long endAt = longValue(current.get("endAt"));
                if (endAt > 0 && endAt < System.currentTimeMillis()) {
                    return ApiResult.fail(409, "H7_VOUCHER_EXPIRED");
                }
            }
            if (voucherMapper.isEmpty()) {
                return validation("VOUCHER_BUSINESS_TABLE_UNAVAILABLE");
            }
            if (voucherMapper.get().updateStatus(id, status, expectedVersion, request.operator()) == 0) {
                return ApiResult.fail(409, "H7_VOUCHER_STALE");
            }
            voucherRulesChanged();
            audit("H7_VOUCHER_STATUS_CHANGED", "VOUCHER", id, request.operator(), Map.of(
                    "voucherId", id,
                    "status", status,
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            Map<String, Object> response = vouchers().getData();
            response.put("updated", Map.of("voucherId", id, "status", status));
            return ApiResult.ok(response);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
    }

    public Map<String, Object> reviewVoucherDisposition(H7VoucherDisposition request) {
        if (voucherMapper.isEmpty()) {
            throw new BizException(503, "VOUCHER_BUSINESS_TABLE_UNAVAILABLE");
        }
        Map<String, Object> voucher = voucherRows().stream()
                .filter(row -> request.voucherId().equals(row.get("id")))
                .findFirst()
                .orElseThrow(() -> new BizException(404, "VOUCHER_NOT_FOUND"));
        if (request.expectedVersion() != longValue(voucher.get("version"))) {
            throw new BizException(409, "H7_VOUCHER_STALE");
        }
        return voucher;
    }

    private ApiResult<?> replayVoucherDisposition(AuditReplayCommand command, AuditReplayContext context) {
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        var request = H7VoucherDisposition.parse(command);
        var locks = lockMapper.selectActiveByTicketId(A2ReplayContext.operationId());
        if (locks.size() != 1 || !request.target().equals(new AuditLockTarget(
                locks.get(0).getTargetDomain(), locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        var guard = requireCommand(context.idempotencyKey(), context.reason());
        if (guard != null) {
            return guard;
        }
        if (voucherMapper.isEmpty()) {
            return ApiResult.fail(503, "VOUCHER_BUSINESS_TABLE_UNAVAILABLE");
        }
        var mapper = voucherMapper.get();
        String id = request.voucherId();
        boolean delete = H7VoucherDisposition.DELETE.equals(command.op());
        int updated = delete ? mapper.softDelete(id, request.expectedVersion(), context.operator())
                : mapper.touchVersion(id, request.expectedVersion(), context.operator());
        if (updated == 0) {
            return ApiResult.fail(409, "H7_VOUCHER_STALE");
        }
        Map<String, Object> detail = row("voucherId", id, "reason", context.reason().trim(),
                "idempotencyKey", context.idempotencyKey().trim());
        if (!delete) {
            detail.put("revoked", mapper.revokeAvailableGrants(id));
        }
        voucherRulesChanged();
        audit(delete ? "H7_VOUCHER_DELETED" : "H7_VOUCHER_AVAILABLE_GRANTS_REVOKED",
                "VOUCHER", id, context.operator(), detail);
        return ApiResult.ok();
    }

    public ApiResult<Map<String, Object>> updateWithdrawGate(String idempotencyKey, GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String key = normalizeWithdrawGateKey(request.key());
        BigDecimal oldValue = currentWithdrawGateValue(key);
        BigDecimal newValue = normalizeWithdrawGateValue(key, request.value());
        if (loosensWithdrawGate(key, oldValue, newValue) && coverageBelowRedline()) {
            return coverageRedline();
        }
        String configKey = withdrawGateConfigKey(key);
        String mirrorKey = withdrawGateMirrorKey(key);
        configFacade.upsertAdminValue(configKey, newValue.toPlainString(), "NUMBER", "growth", "H1 withdraw UVT gate");
        configFacade.upsertAdminValue(mirrorKey, newValue.toPlainString(), "NUMBER", "wallet", "D5 mirror of H1 withdraw UVT gate");
        audit("H1_WITHDRAW_NEX_GATE_CHANGED", "WITHDRAW_NEX_GATE", configKey, request.operator(), Map.of(
                "key", key,
                "mirrorKey", mirrorKey,
                "oldValue", oldValue,
                "newValue", newValue,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = withdrawGate().getData();
        response.put("updated", Map.of("key", key, "configKey", configKey, "mirrorKey", mirrorKey, "oldValue", oldValue, "newValue", newValue));
        return ApiResult.ok(response);
    }

    private Map<String, Object> questStats() {
        if (dayOneTaskRows().isEmpty() && weeklyTier1Rows().isEmpty() && weeklyTier2Rows().isEmpty()
                && monthlyMissionRows().isEmpty() && !StringUtils.hasText(weeklyMultiplier("P3"))) {
            return Map.of();
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("dayOneTaskCount", dayOneTaskRows().size());
        stats.put("weeklyTier1Count", weeklyTier1Rows().size());
        stats.put("weeklyTier2Count", weeklyTier2Rows().size());
        stats.put("monthlyMissionCount", monthlyMissionRows().size());
        stats.put("phaseBonusP3", weeklyMultiplier("P3"));
        return stats;
    }

    private Map<String, Object> eventStats() {
        List<Map<String, Object>> events = questEventsList();
        Map<String, Object> stats = new LinkedHashMap<>();
        long ongoing = events.stream().filter(row -> "ongoing".equals(row.get("state"))).count();
        String featured = events.stream()
                .filter(row -> Boolean.TRUE.equals(row.get("featured")))
                .map(row -> row.get("name").toString())
                .findFirst()
                .orElse("--");
        int join = events.stream().mapToInt(row -> intValue(row.get("joinCount"), 0)).sum();
        int done = events.stream().mapToInt(row -> intValue(row.get("doneCount"), 0)).sum();
        int claim = events.stream().mapToInt(row -> intValue(row.get("claimCount"), 0)).sum();
        stats.put("ongoing", ongoing);
        stats.put("featuredEv", featured);
        stats.put("trackJoin", join);
        stats.put("trackDone", done);
        stats.put("trackClaim", claim);
        // Real wheel rows for the wheel's own current day; the wheel records spin_date itself, so this is
        // the same column its daily limits are enforced on. Unknown stays null instead of a made-up zero.
        stats.put("wheelSpinsToday", wheelSpinsToday());
        stats.put("wheelSpinsTodayBasis", "nx_growth_wheel_spin.spin_date");
        Long restricted = h4EventRules == null ? null : h4EventRules.liveRegionRestrictedCampaigns();
        stats.put("geoBlocked", restricted);
        stats.put("regionRestrictionCount", restricted);
        stats.put("regionRestrictionsAvailable", restricted != null);
        stats.put("regionRestrictionsReason", restricted == null ? "H4_REGION_RESTRICTION_SOURCE_MISSING" : null);
        stats.put("regionRestrictionsBasis", "LIVE_H4_COUNTRY_ALLOWLIST_OR_ACTIVE_PROMOTION_BUYER_MARKETS");
        return stats;
    }

    private List<Map<String, Object>> dayOneTasks() {
        return dayOneTaskRows();
    }

    private String dayOneWindow() {
        return questConfig("dayOne.windowMs");
    }

    @Transactional
    public ApiResult<Map<String, Object>> updatePowerUpConfig(
            String idempotencyKey,
            int powerUpId,
            GrowthPowerUpUpdateRequest request) {
        return updatePowerUpConfig(idempotencyKey, powerUpId, request, false);
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedPowerUp(
            String idempotencyKey, int powerUpId, GrowthPowerUpUpdateRequest request, AuditLockTarget target) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !new AuditLockTarget("H", "h5_power_up", String.valueOf(powerUpId)).equals(target)) {
            return ApiResult.fail(403, "H5_APPROVAL_FORBIDDEN");
        }
        return updatePowerUpConfig(idempotencyKey, powerUpId, request, true);
    }

    private ApiResult<Map<String, Object>> updatePowerUpConfig(
            String idempotencyKey, int powerUpId, GrowthPowerUpUpdateRequest request, boolean approved) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (request.day() == null || request.expectedDay() == null) {
            return validation("POWER_UP_EXPECTED_STATE_REQUIRED");
        }
        List<Map<String, Object>> rows = powerUps();
        Optional<Map<String, Object>> current = indexedBusinessRow(rows, powerUpId);
        if (current.isEmpty()) return validation("POWER_UP_ID_INVALID");
        if (Boolean.FALSE.equals(current.get().get("businessAvailable"))) return validation("H5_POWER_UP_BUSINESS_RETIRED");
        boolean multiplier = "CHECKIN_MULTIPLIER".equals(current.get().get("effectType"));
        if (multiplier && (request.expectedNote() == null || request.note() == null)) {
            return validation("POWER_UP_EXPECTED_STATE_REQUIRED");
        }
        int persistedDay = rowDecimal(current.get(), "day").intValue();
        String persistedNote = String.valueOf(current.get().getOrDefault("note", ""));
        BigDecimal comparableMultiplier = approved && multiplier && persistedDay >= 1 && persistedDay <= 365
                && request.expectedDay() >= 1 && request.expectedDay() <= 365
                ? parsePowerUpMultiplier(persistedNote) : null;
        if (persistedDay != request.expectedDay()
                || (multiplier && !persistedNote.equals(request.expectedNote()))) {
            if (comparableMultiplier != null) {
                BigDecimal expectedMultiplier = parsePowerUpMultiplier(request.expectedNote());
                if (expectedMultiplier != null && (persistedDay != request.expectedDay()
                        || comparableMultiplier.compareTo(expectedMultiplier) != 0)) {
                    throw new H5ApprovalRecheckFailure(409, "H5_CONFIG_STALE");
                }
            }
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        int day = bounded(new BigDecimal(request.day()), BigDecimal.ONE, new BigDecimal("365"))
                .setScale(0, RoundingMode.DOWN).intValueExact();
        boolean multiplierIncreased = multiplier && powerUpNoteAmplifies(current.get(), request.note());
        boolean requiresApproval = multiplier && (day < persistedDay || multiplierIncreased);
        if (requiresApproval) {
            if (!approved) return ApiResult.fail(409, "H5_APPROVAL_REQUIRED");
            requireH5Coverage(comparableMultiplier != null);
        }
        int updated = questEventMapper.isEmpty()
                ? 0
                : multiplier
                    ? questEventMapper.get().updatePowerUpConfigCas(
                            powerUpId, day, request.note(), persistedDay, persistedNote)
                    : questEventMapper.get().updatePowerUpDayCas(powerUpId, day, persistedDay);
        if (updated != 1) return ApiResult.fail(409, "H5_CONFIG_STALE");
        String nextNote = multiplier ? request.note() : persistedNote;
        audit("H5_POWER_UP_CHANGED", "POWER_UP", String.valueOf(powerUpId), request.operator(), Map.of(
                "powerUpId", powerUpId,
                "oldDay", persistedDay,
                "newDay", day,
                "oldNote", persistedNote,
                "newNote", nextNote,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = checkIn().getData();
        Map<String, Object> updatedView = new LinkedHashMap<>();
        updatedView.put("powerUpId", powerUpId);
        updatedView.put("source", "nx_streak_power_up");
        updatedView.put("day", day);
        if (multiplier) updatedView.put("note", request.note());
        response.put("updated", updatedView);
        return ApiResult.ok(response);
    }

    public record H5ConfigReview(AuditLockTarget target, String action, String before, String after) {}

    public ApiResult<H5ConfigReview> previewEarnMilestoneCreateApproval(
            GrowthEarnMilestoneCreateRequest request, AuditLockTarget target) {
        var guard = requireCommand("H5_PREVIEW", request.reason());
        if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        var mapper = questEventMapper.orElseThrow(() -> new BizException(422, "H5_MILESTONE_MUTEX_UNAVAILABLE"));
        // The A2 proposal transaction keeps this mutex through creation of the ticket and its object lock.
        if (!"H5_MILESTONE".equals(mapper.lockGrowthMutation("H5_MILESTONE"))) {
            return ApiResult.fail(422, "H5_MILESTONE_MUTEX_UNAVAILABLE");
        }
        validateEarnMilestoneCreation(mapper, request);
        requireH5Coverage();
        return ApiResult.ok(new H5ConfigReview(target, H5GrowthApproval.EARN_CREATE_ACTION,
                H5GrowthApproval.EARN_CREATE_BEFORE, request.label() + " · 排序 " + request.sortOrder().toPlainString()
                        + " · 累计收益 " + request.thresholdUsd().toPlainString() + " USDT · 奖励 "
                        + request.rewardNex().toPlainString() + " UVT"));
    }

    @Transactional
    public ApiResult<H5ConfigReview> previewPowerUpApproval(int powerUpId, GrowthPowerUpUpdateRequest request) {
        var guard = requireCommand("H5_PREVIEW", request == null ? null : request.reason());
        if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        if (request.day() == null || request.expectedDay() == null) {
            return ApiResult.fail(422, "POWER_UP_EXPECTED_STATE_REQUIRED");
        }
        var current = indexedBusinessRow(powerUps(), powerUpId);
        if (current.isEmpty()) return ApiResult.fail(422, "POWER_UP_ID_INVALID");
        if (Boolean.FALSE.equals(current.get().get("businessAvailable"))) return ApiResult.fail(422, "H5_POWER_UP_BUSINESS_RETIRED");
        boolean multiplier = "CHECKIN_MULTIPLIER".equals(current.get().get("effectType"));
        if (multiplier && (request.note() == null || request.expectedNote() == null)) {
            return ApiResult.fail(422, "POWER_UP_EXPECTED_STATE_REQUIRED");
        }
        int oldDay = rowDecimal(current.get(), "day").intValueExact();
        String oldNote = String.valueOf(current.get().getOrDefault("note", ""));
        if (oldDay != request.expectedDay() || (multiplier && !oldNote.equals(request.expectedNote()))) {
            return ApiResult.fail(409, "H5_CONFIG_STALE");
        }
        int day = bounded(new BigDecimal(request.day()), BigDecimal.ONE, new BigDecimal("365")).intValueExact();
        boolean multiplierIncreased = multiplier && powerUpNoteAmplifies(current.get(), request.note());
        if (!multiplier || (day >= oldDay && !multiplierIncreased)) {
            return ApiResult.fail(422, "H5_APPROVAL_NOT_REQUIRED");
        }
        requireH5Coverage();
        String oldValue = "连签 " + oldDay + " 天";
        String newValue = "连签 " + day + " 天";
        if ("CHECKIN_MULTIPLIER".equals(current.get().get("effectType"))) {
            oldValue += "；签到倍率：" + oldNote;
            newValue += "；签到倍率：" + request.note();
        }
        return ApiResult.ok(new H5ConfigReview(new AuditLockTarget("H", "h5_power_up", String.valueOf(powerUpId)),
                "放宽连签权益", oldValue, newValue));
    }

    @Transactional
    public ApiResult<H5ConfigReview> previewEarnMilestoneApproval(
            String milestoneKey, GrowthEarnMilestoneUpdateRequest request,
            BigDecimal expectedThreshold, BigDecimal expectedReward) {
        var guard = requireCommand("H5_PREVIEW", request == null ? null : request.reason());
        if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        var rows = earnMilestones();
        var current = earnMilestoneRow(rows, milestoneKey);
        if (current.isEmpty()) return ApiResult.fail(422, "EARN_MILESTONE_BUSINESS_ROW_NOT_FOUND");
        BigDecimal oldThreshold = earnMilestoneThreshold(current.get());
        BigDecimal oldReward = earnMilestoneReward(current.get());
        if (expectedThreshold == null || expectedReward == null || oldThreshold.compareTo(expectedThreshold) != 0
                || oldReward.compareTo(expectedReward) != 0) return ApiResult.fail(409, "H5_CONFIG_STALE");
        BigDecimal threshold = bounded(request.thresholdUsd(), BigDecimal.ONE, EARN_MILESTONE_AMOUNT_MAX);
        BigDecimal reward = bounded(request.rewardNex(), BigDecimal.ZERO, EARN_MILESTONE_AMOUNT_MAX);
        if (threshold.stripTrailingZeros().scale() > 6 || reward.stripTrailingZeros().scale() > 6) {
            return ApiResult.fail(422, "EARN_MILESTONE_AMOUNT_PRECISION_INVALID");
        }
        if (!earnMilestonesRemainOrdered(rows, milestoneKey, threshold)) {
            return ApiResult.fail(422, "EARN_MILESTONE_THRESHOLD_ORDER_INVALID");
        }
        if (reward.compareTo(oldReward) <= 0 && threshold.compareTo(oldThreshold) >= 0) {
            return ApiResult.fail(422, "H5_APPROVAL_NOT_REQUIRED");
        }
        requireH5Coverage();
        return ApiResult.ok(new H5ConfigReview(new AuditLockTarget("H", "h5_earn_milestone", milestoneKey),
                "放宽收益里程碑", "累计收益 " + oldThreshold.toPlainString() + " USDT；奖励 " + oldReward.toPlainString() + " UVT",
                "累计收益 " + threshold.toPlainString() + " USDT；奖励 " + reward.toPlainString() + " UVT"));
    }

    private void requireH5Coverage() {
        requireH5Coverage(false);
    }

    private void requireH5Coverage(boolean confirmedBusinessSnapshot) {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null || coverage.redlinePct() == null
                || coverage.coverageRatio().signum() <= 0 || coverage.redlinePct().signum() <= 0) {
            throw new BizException(422, "B1_COVERAGE_DATA_UNAVAILABLE");
        }
        if (coverage.redlineBreached()) {
            String reason = "B1_COVERAGE_BELOW_REDLINE";
            throw confirmedBusinessSnapshot ? new H5ApprovalRecheckFailure(422, reason)
                    : new BizException(422, reason);
        }
    }

    private boolean powerUpNoteAmplifies(Map<String, Object> current, String note) {
        if (!"CHECKIN_MULTIPLIER".equals(current.get("effectType"))) return false;
        BigDecimal multiplier = parsePowerUpMultiplier(note);
        if (multiplier == null) throw new BizException(422, "POWER_UP_MULTIPLIER_INVALID");
        return multiplier.compareTo(new BigDecimal(String.valueOf(current.get("note")))) > 0;
    }

    private static BigDecimal parsePowerUpMultiplier(String note) {
        // The App reads this field as DECIMAL(12,4).
        if (note == null || !note.matches("[0-9]+(?:\\.[0-9]{1,4})?")) return null;
        BigDecimal multiplier = new BigDecimal(note);
        return multiplier.signum() > 0 && multiplier.setScale(4).precision() <= 12 ? multiplier : null;
    }

    private static boolean validEarnMilestoneAmounts(BigDecimal threshold, BigDecimal reward) {
        return threshold != null && reward != null
                && threshold.compareTo(BigDecimal.ONE) >= 0 && threshold.compareTo(EARN_MILESTONE_AMOUNT_MAX) <= 0
                && reward.signum() >= 0 && reward.compareTo(EARN_MILESTONE_AMOUNT_MAX) <= 0
                && threshold.stripTrailingZeros().scale() <= 6 && reward.stripTrailingZeros().scale() <= 6;
    }

    private List<Map<String, Object>> dayOneTaskRows() {
        List<Map<String, Object>> rows = requiredMissionRows("DAY_ONE");
        List<String> fixedCodes = rows.stream().map(row -> stringValue(row.get("taskCode"), ""))
                .filter(H3DayOneBindingPolicy::hasFixedQuest).toList();
        if (fixedCodes.isEmpty()) return rows;
        Map<String, List<String>> effectiveEvents = new LinkedHashMap<>();
        for (var binding : activeFixedDayOneBindings(questEventMapper.get(), fixedCodes)) {
            effectiveEvents.computeIfAbsent(binding.questCode().toLowerCase(Locale.ROOT), key -> new ArrayList<>())
                    .add(binding.eventType());
        }
        return rows.stream().map(row -> {
            String code = stringValue(row.get("taskCode"), "");
            if (!H3DayOneBindingPolicy.hasFixedQuest(code)) return row;
            List<String> events = effectiveEvents.getOrDefault(code.toLowerCase(Locale.ROOT), List.of());
            Map<String, Object> display = new LinkedHashMap<>(row);
            display.put("completionType", events.isEmpty() ? "unbound" : "event");
            display.put("completionEvent", String.join(", ", events));
            return display;
        }).toList();
    }

    /** Strict H3 projection used by the public platform config; missing H3 data must fail closed. */
    public ApiResult<HomeFeatureFlags> platformHomeFeatureFlags() {
        if (questEventMapper.isEmpty()) {
            return ApiResult.fail(503, "PLATFORM_HOME_FLAGS_UNAVAILABLE");
        }
        try {
            List<Map<String, Object>> missions = questEventMapper.get().missionRows("DAY_ONE");
            List<Map<String, Object>> weeklyTier1 = questEventMapper.get().missionRows("WEEKLY_T1");
            List<Map<String, Object>> weeklyTier2 = questEventMapper.get().missionRows("WEEKLY_T2");
            Map<String, Object> promo = questEventMapper.get().promoBanner();
            if (missions == null || weeklyTier1 == null || weeklyTier2 == null || promo == null) {
                return ApiResult.fail(503, "PLATFORM_HOME_FLAGS_UNAVAILABLE");
            }
            boolean newcomer = missions.stream().anyMatch(row -> "active".equalsIgnoreCase(stringValue(row.get("status"), "")));
            boolean weeklyMission = Stream.concat(weeklyTier1.stream(), weeklyTier2.stream())
                    .anyMatch(row -> "active".equalsIgnoreCase(stringValue(row.get("status"), "")));
            boolean weekly = weeklyMission || "active".equalsIgnoreCase(stringValue(promo.get("status"), ""));
            return ApiResult.ok(new HomeFeatureFlags(newcomer, weekly));
        } catch (RuntimeException ex) {
            return ApiResult.fail(503, "PLATFORM_HOME_FLAGS_UNAVAILABLE");
        }
    }

    public record HomeFeatureFlags(boolean homeNewcomerTasksEnabled, boolean homeWeeklyPromoEnabled) {
    }

    private List<Map<String, Object>> dayOneStates() {
        return defaultDayOneStates();
    }

    private List<Map<String, Object>> defaultDayOneStates() {
        return List.of(
                row("st", "active", "label", "ACTIVE", "tone", "ok"),
                row("st", "grace", "label", "GRACE", "tone", "warn"),
                row("st", "expired", "label", "EXPIRED", "tone", "dim"));
    }

    private List<Map<String, Object>> weeklyTier1() {
        return weeklyTier1Rows();
    }

    private List<Map<String, Object>> weeklyTier1Rows() {
        return requiredMissionRows("WEEKLY_T1");
    }

    private List<Map<String, Object>> weeklyTier2() {
        return weeklyTier2Rows();
    }

    private List<Map<String, Object>> weeklyTier2Rows() {
        return requiredMissionRows("WEEKLY_T2");
    }

    private List<Map<String, Object>> weeklyTaskRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.addAll(weeklyTier1Rows());
        rows.addAll(weeklyTier2Rows());
        return rows;
    }

    private String rewardSummary(List<Map<String, Object>> rows) {
        return rows.stream()
                .map(row -> stringValue(row.get("reward"), ""))
                .filter(StringUtils::hasText)
                .distinct()
                .collect(java.util.stream.Collectors.joining(" / "));
    }

    private List<Map<String, Object>> weeklyMultipliers() {
        List<Map<String, Object>> rows = List.of(
                row("p", "P1", "mult", weeklyMultiplier("P1")),
                row("p", "P2", "mult", weeklyMultiplier("P2")),
                row("p", "P3 当前", "mult", weeklyMultiplier("P3")),
                row("p", "P4", "mult", weeklyMultiplier("P4")),
                row("p", "P5", "mult", weeklyMultiplier("P5")),
                row("p", "P6", "mult", weeklyMultiplier("P6")));
        boolean hasRuntimeMultiplier = rows.stream()
                .map(row -> row.get("mult"))
                .map(value -> value == null ? "" : value.toString())
                .anyMatch(StringUtils::hasText);
        return hasRuntimeMultiplier ? rows : List.of();
    }

    private List<Map<String, Object>> monthlyMissions() {
        return monthlyMissionRows();
    }

    private List<Map<String, Object>> monthlyMissionRows() {
        return growthRows(GrowthQuestEventMapper::monthlyMissions);
    }

    private Map<String, Object> promoBanner() {
        Map<String, Object> banner = growthMap(GrowthQuestEventMapper::promoBanner);
        if (banner.isEmpty()) {
            return banner;
        }
        banner.put("promoBannerConfigurable", false);
        banner.put("promoBannerRetired", true);
        banner.put("promoBannerRetiredReason", OpsErrorCode.RETIRED_FEATURE.name());
        banner.put("promoBannerConfigNote", "备用卡配置入口已退役；这里仅展示存量，不表示 App 停止显示已有活动。");
        // Same banner row, same daily amount the weekly promo projection turns into product.dailyUsdt.
        banner.put("targetDailyAsset", promoBannerTargetDailyAsset(banner));
        // productType only feeds the judgement above; it is not part of this read and must not leak.
        banner.remove("productType");
        return banner;
    }

    /**
     * Currency of the banner's target daily amount under the existing weekly-promo contract: the App
     * projection yields a USDT daily amount only when the banner is not a share product, so a share
     * banner, a missing value or an unparsable/negative one stays unknown instead of being labelled.
     */
    private String promoBannerTargetDailyAsset(Map<String, Object> banner) {
        Object raw = banner.get("targetDaily");
        BigDecimal daily;
        try {
            daily = raw == null ? null : new BigDecimal(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            daily = null;
        }
        if (daily == null || daily.signum() < 0) {
            return null;
        }
        Object typeRaw = banner.get("productType");
        String productType = typeRaw == null || String.valueOf(typeRaw).isBlank()
                ? null : String.valueOf(typeRaw).trim();
        boolean share = (productType != null && "SHARE".equalsIgnoreCase(productType))
                || (productType == null && isCloudShareDeviceName(String.valueOf(banner.getOrDefault("targetDevice", ""))));
        return share ? null : "USDT";
    }

    /** Mirrors only the home projection's cloud-share fallback, used when no product row matches. */
    private boolean isCloudShareDeviceName(String value) {
        if (!StringUtils.hasText(value)) {
            return false;
        }
        String name = value.trim().toUpperCase(Locale.ROOT).replace('_', '-');
        if (name.contains("PHONE")) {
            return false;
        }
        return name.contains("CLOUD") || name.contains("SHARE");
    }

    private List<Map<String, Object>> taskMonitor() {
        return growthRows(GrowthQuestEventMapper::taskMonitor);
    }

    private List<Map<String, Object>> taskContracts() {
        return growthRows(GrowthQuestEventMapper::taskContracts).stream().map(row -> {
            Map<String, Object> contract = new LinkedHashMap<>(row);
            contract.put("missionCode", row.get("taskKey"));
            contract.put("completed24h", row.get("sample24h"));
            contract.put("b3Default", row.get("b3"));
            contract.put("retentionOnlyDefault", row.get("retentionOnly"));
            contract.put("attributionAvailable", false);
            contract.put("fieldSemantics", Map.of(
                    "serverEvent", "MISSION_CODE_COMPATIBILITY_ALIAS",
                    "b3", "STATIC_DEFAULT_COMPATIBILITY_ALIAS",
                    "retentionOnly", "STATIC_DEFAULT_COMPATIBILITY_ALIAS",
                    "sample24h", "TIMESTAMPED_COMPLETED_MISSION_INSTANCES",
                    "anomalyPct", "CREATED_INSTANCE_CURRENT_STATUS_RATIO"));
            contract.put("completionBasis", Map.of(
                    "source", "nx_user_mission",
                    "timestamp", "completed_at",
                    "states", List.of("COMPLETED", "CLAIMABLE", "CLAIMED"),
                    "window", "DB_NOW_MINUS_1_DAY_TO_DB_NOW_INCLUSIVE",
                    "deduplication", "UNIQUE_USER_MISSION_INSTANCE"));
            return contract;
        }).toList();
    }

    private Map<String, Object> phaseMultiplierReadonly() {
        int totalMonths = rhythmTotalMonths();
        int currentMonth = currentMonth();
        return row(
                "sourceDomain", "H1",
                "currentPhase", currentPhaseForRhythm(currentMonth, totalMonths),
                "value", activeDials().get("questBonusMultiplier"),
                "note", "H1 owns global quest reward multiplier; H3 only consumes it");
    }

    @Transactional(rollbackFor=Exception.class)
    public ApiResult<Map<String,Object>> deleteQuestEvent(String key,String eventId,
            ffdd.opsconsole.growth.dto.GrowthEventDeleteRequest request) {
        var guard=requireCommand(key,request==null?null:request.reason());
        if(guard!=null)return guard;
        if(h4EventRules==null||questEventMapper.isEmpty())return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        if(!"H4_EVENT".equals(questEventMapper.get().lockGrowthMutation("H4_EVENT")))return validation("H4_EVENT_MUTEX_UNAVAILABLE");
        return h4EventRules.delete(eventId,request);
    }

    private List<Map<String, Object>> questEventsList() {
        return questEventsList(null);
    }

    private List<Map<String, Object>> questEventsList(Map<String, Object> localized) {
        var required = localized == null || h4EventRules == null ? List.of("en") : h4EventRules.operatingLanguages();
        return questEventRows().stream()
                .map(row -> {
                    Map<String, Object> copy = new LinkedHashMap<>(row);
                    copy.remove("rewardType");
                    copy.remove("rewardAmount");
                    String id = copy.get("id").toString();
                    // B77: the persisted single reward (current rule first, legacy pair second); names never parse.
                    Map<String,Object> singleReward=singleReward(row,id);
                    copy.put("rewardType", singleReward==null?null:singleReward.get("type"));
                    copy.put("rewardAmount", singleReward==null?null:singleReward.get("amount"));
                    copy.put("state", eventStatus(id));
                    copy.put("reward", eventReward(id));
                    copy.put("featured", eventFeatured(id));
                    if(h4EventRules==null){
                        copy.put("supported",null);
                        copy.put("rewardCopyOnly",null);
                    }else{
                        copy.putAll(h4EventRules.deletionInfo(id));
                        boolean supported=H4EventRuleService.CODES.contains(id);
                        copy.put("supported",supported);
                        if(!supported){
                            copy.put("rewardCopyOnly",Boolean.FALSE);
                        }else{
                            Object hasRule=copy.get("hasRule");
                            // A confirmed missing active rule follows the real write branch:
                            // supports && hasRule is false. Null means the rule row was not read.
                            copy.put("rewardCopyOnly",hasRule instanceof Boolean present?present:null);
                        }
                    }
                    if (localized != null) {
                        var rule = h4EventRules == null ? null : h4EventRules.find(id, false);
                        var authored = localizedBranch(localized, id);
                        if (h4EventRules != null) {
                            copy.putAll(h4EventRules.appRewardPresentation(id, rule, authored));
                        }
                        var fields = eventPublicationFields(row.get("kind"), row.get("rewardType"), row.get("rewardAmount"), rule);
                        var readiness = H4EventRuleService.localizedGaps(authored, required, fields);
                        copy.put("copyReadiness", Map.of(
                                "missing", readiness.missing().stream().map(H4EventRuleService.ContentGap::path).toList(),
                                "incomplete", readiness.incomplete().stream().map(H4EventRuleService.ContentGap::path).toList()));
                    }
                    return copy;
                })
                .toList();
    }

    /** Rule JSON is read with decimals preserved so the published amount keeps the stored precision. */
    private static final ObjectMapper RULE_DECIMALS = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    /**
     * B77 single funded amount: a rule activity publishes its current rule's unique currency reward
     * (the seven-day event pays rewardNex UVT; streak savers are non-funding and never make it
     * multi-currency). Legacy events keep their persisted pair. Everything else is null.
     */
    private Map<String, Object> singleReward(Map<String, Object> row, String id) {
        if ("wheel".equalsIgnoreCase(H4EventRuleService.text(row.get("kind")).trim())) return null;
        if (h4EventRules != null && H4EventRuleService.CODES.contains(id)) {
            Map<String, Object> rule;
            try { rule = h4EventRules.find(id, false); } catch (RuntimeException ex) { return null; }
            if (rule != null) {
                // Only the onboarding branch actually pays rewardNex as UVT (H4EventEngine:290-296);
                // other kinds may keep unrelated fields with the same name, so they stay null.
                if (!"onboarding".equalsIgnoreCase(H4EventRuleService.text(rule.get("kind")).trim())) return null;
                Map<String, Object> facts = ruleFacts(rule);
                // Same coercion as the payout path: a historical boolean true really pays 1 UVT.
                BigDecimal uvt = H4EventRuleService.number(facts == null ? null : facts.get("rewardNex"));
                return uvt.signum() > 0 ? rewardPair("UVT", uvt) : null;
            }
            // No rule row: the write path has no rule (hasRule=false) and keeps the legacy pair.
        }
        String asset = H4EventRuleService.text(row.get("rewardType")).trim().toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("UVT", "USDT").contains(asset)) return null;
        BigDecimal amount = positiveDecimal(row.get("rewardAmount"));
        return amount == null ? null : rewardPair(asset, amount);
    }
    private static Map<String, Object> rewardPair(String type, BigDecimal amount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("amount", amount.stripTrailingZeros().toPlainString());
        return out;
    }
    private static BigDecimal positiveDecimal(Object value) {
        if (value == null) return null;
        try {
            BigDecimal amount = new BigDecimal(value.toString());
            return amount.signum() > 0 ? amount : null;
        } catch (NumberFormatException ex) { return null; }
    }
    private static Map<String, Object> ruleFacts(Map<String, Object> rule) {
        Object raw = rule.get("rules_json");
        if (raw == null) return Map.of();
        try {
            Map<String, Object> facts = RULE_DECIMALS.readValue(raw.toString(), new TypeReference<Map<String, Object>>() { });
            return facts == null ? Map.of() : facts;
        } catch (Exception ex) { return Map.of(); }
    }

    private List<Map<String, Object>> questEventRows() {
        return businessQuestEventRows();
    }

    private List<Map<String, Object>> businessQuestEventRows() {
        if (questEventMapper.isEmpty()) {
            return List.of();
        }
        return questEventMapper.get().listEvents().stream()
                .map(row -> {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("id", stringValue(row.get("id"), ""));
                    event.put("name", stringValue(row.get("name"), ""));
                    event.put("kind", stringValue(row.get("kind"), "EVENT_ACTIONS"));
                    event.put("state", stringValue(row.get("state"), "ongoing"));
                    event.put("reward", stringValue(row.get("reward"), "0 UVT"));
                    event.put("rewardName", stringValue(row.get("rewardName"), ""));
                    event.put("rewardType", row.get("rewardType"));
                    event.put("rewardAmount", row.get("rewardAmount"));
                    event.put("description", stringValue(row.get("description"), ""));
                    event.put("featured", truthy(row.get("featured")));
                    event.put("trackable", truthy(row.get("trackable")));
                    event.put("condition", stringValue(row.get("condition"), ""));
                    event.put("geo", stringValue(row.get("geo"), ""));
                    event.put("joinCount", intValue(row.get("joinCount"), 0));
                    event.put("doneCount", intValue(row.get("doneCount"), 0));
                    event.put("claimCount", intValue(row.get("claimCount"), 0));
                    return event;
                })
                .filter(row -> StringUtils.hasText(String.valueOf(row.get("id"))))
                .toList();
    }

    private List<Map<String, Object>> eventStateLegend() {
        return defaultEventStateLegend();
    }

    private List<Map<String, Object>> defaultEventStateLegend() {
        return List.of(
                row("state", "upcoming", "label", "预告", "tone", "dim"),
                row("state", "ongoing", "label", "进行中", "tone", "ok"),
                row("state", "ended", "label", "已结束", "tone", "dim"));
    }

    private List<Map<String, Object>> wheelTiers() {
        return growthRows(GrowthQuestEventMapper::wheelTiers);
    }

    /** Real persisted spins for the wheel's current day, or null when the business table is unavailable. */
    private Long wheelSpinsToday() {
        if (questEventMapper.isEmpty()) return null;
        // The wheel records spin_date as the UTC date (AppGrowthWheelService uses the same basis).
        return questEventMapper.get().countWheelSpinsOnDate(java.time.LocalDate.now(java.time.ZoneOffset.UTC));
    }

    /**
     * Same expectation calculation as before, reported per reward asset: amount x probability for the real
     * tiers, at the stored precision. Adding assets together would silently mix UVT and USDT.
     */
    private Map<String, BigDecimal> wheelEvByAsset() {
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (Map<String, Object> row : wheelTiers()) {
            if (!truthy(row.get("real"))) continue;
            String rawKind = row.get("kind") == null ? "" : String.valueOf(row.get("kind")).trim();
            String asset = rawKind.isEmpty() ? "UNKNOWN" : rawKind.toUpperCase(Locale.ROOT);
            BigDecimal ev = parseDecimal(String.valueOf(row.get("amount")), BigDecimal.ZERO)
                    .multiply(parseDecimal(String.valueOf(row.get("prob")), BigDecimal.ZERO))
                    .divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP);
            totals.merge(asset, ev, BigDecimal::add);
        }
        return totals;
    }

    /**
     * Today's awards as the wheel actually persisted them, per reward asset and at the stored precision.
     * Basis is nx_growth_wheel_spin.spin_date (the same UTC day the wheel writes and limits on).
     */
    private Map<String, Object> wheelAwardsToday() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("basis", "nx_growth_wheel_spin.spin_date");
        if (questEventMapper.isEmpty()) {
            result.put("available", false);
            result.put("reason", "GROWTH_BUSINESS_TABLE_UNAVAILABLE");
            result.put("byAsset", Map.of());
            return result;
        }
        java.time.LocalDate spinDate = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        result.put("spinDate", spinDate.toString());
        Map<String, Object> byAsset = new LinkedHashMap<>();
        for (Map<String, Object> row : questEventMapper.get().wheelAwardsOnDate(spinDate)) {
            Map<String, Object> award = new LinkedHashMap<>();
            award.put("count", row.get("awardedCount"));
            // Money only where the wheel actually credited a wallet: same real_outflow the payout guard uses.
            // A coupon tier creates a voucher grant, so its face value is never reported as awarded money.
            award.put("realOutflowCount", row.get("realOutflowCount"));
            award.put("amount", row.get("realOutflowAmount"));
            byAsset.put(String.valueOf(row.get("asset")), award);
        }
        result.put("available", true);
        result.put("amountBasis", "real_outflow = 1");
        result.put("byAsset", byAsset);
        return result;
    }

    private BigDecimal wheelEvUsd() {
        Map<String, BigDecimal> byAsset = wheelEvByAsset();
        BigDecimal value = byAsset.getOrDefault("USDT",
                byAsset.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).stripTrailingZeros();
        return new BigDecimal(value.toPlainString());
    }

    private String wheelPoolSignature() {
        List<Map<String, Object>> tiers = wheelTiers();
        return wheelPoolSignature(tiers);
    }

    List<Map<String, Object>> lockH4WheelPool() {
        lockH4Wheel();
        return questEventMapper.get().wheelTiers();
    }

    void lockH4Wheel() {
        GrowthQuestEventMapper mapper = questEventMapper.orElseThrow(
                () -> new BizException(422, "GROWTH_BUSINESS_TABLE_UNAVAILABLE"));
        if (!"H4_WHEEL".equals(mapper.lockWheelMutation())) {
            throw new BizException(409, "H4_WHEEL_MUTEX_UNAVAILABLE");
        }
    }

    private boolean wheelSignatureMatches(String expected, List<Map<String, Object>> tiers, boolean approved) {
        String current = wheelPoolSignature(tiers);
        return approved ? current.equals(expected) : expectedTextMatches(expected, current);
    }

    private boolean increasesUvtFallback(List<Map<String, Object>> tiers, Map<String, Object> changedTier,
            BigDecimal previousAmount, boolean directlyDrawn) {
        boolean afterChangedTier = false;
        // Follow the same ordered UVT pool as AppGrowthWheelService.comfortTier.
        for (Map<String, Object> tier : tiers) {
            if (truthy(tier.get("real")) || !"uvt".equalsIgnoreCase(String.valueOf(tier.get("kind")))) continue;
            if (tier == changedTier) {
                afterChangedTier = true;
                continue;
            }
            boolean higherFallback = (directlyDrawn || afterChangedTier)
                    && parseDecimal(String.valueOf(tier.get("amount")), BigDecimal.ZERO).compareTo(previousAmount) > 0;
            if (higherFallback && (directlyDrawn || tiers.stream().anyMatch(draw -> draw != changedTier && draw != tier
                    && parseDecimal(String.valueOf(draw.get("prob")), BigDecimal.ZERO).signum() > 0
                    && (truthy(draw.get("real")) || intValue(draw.get("dailyStock"), 0) > 0)))) return true;
            if (intValue(tier.get("dailyStock"), 0) <= 0) return false;
        }
        return false;
    }

    String wheelPoolSignature(List<Map<String, Object>> tiers) {
        if (tiers.isEmpty()) {
            return "__EMPTY__";
        }
        return tiers.stream()
                .map(row -> String.join("|",
                        String.valueOf(row.get("tier")),
                        String.valueOf(row.get("reward")),
                        parseDecimal(String.valueOf(row.get("prob")), BigDecimal.ZERO)
                                .stripTrailingZeros().toPlainString(),
                        String.valueOf(truthy(row.get("real"))),
                        String.valueOf(row.get("kind")),
                        parseDecimal(String.valueOf(row.get("amount")), BigDecimal.ZERO)
                                .stripTrailingZeros().toPlainString(),
                        String.valueOf(row.getOrDefault("voucherId", "")),
                        String.valueOf(intValue(row.get("dailyStock"), 0))))
                .collect(java.util.stream.Collectors.joining(";"));
    }

    private ApiResult<Map<String, Object>> validateWheelTierValue(
            String rewardKind,
            BigDecimal rewardAmount,
            String voucherId,
            int dailyStock,
            int realOutflow) {
        if (rewardAmount == null || rewardAmount.signum() <= 0 || rewardAmount.scale() > 6) {
            return validation("WHEEL_TIER_REWARD_AMOUNT_INVALID");
        }
        if (dailyStock < 0 || dailyStock > 1_000_000) {
            return validation("WHEEL_TIER_DAILY_STOCK_INVALID");
        }
        if ("coupon".equals(rewardKind) && !StringUtils.hasText(voucherId)) {
            return validation("WHEEL_TIER_VOUCHER_REQUIRED");
        }
        if ("usdt".equals(rewardKind) != (realOutflow == 1)) {
            return validation("WHEEL_REAL_PRIZE_CLASSIFICATION_INVALID");
        }
        if ("points".equals(rewardKind) && rewardAmount.stripTrailingZeros().scale() > 0) {
            return validation("WHEEL_POINTS_REWARD_INVALID");
        }
        return null;
    }

    private List<Map<String, Object>> wheelGuards() {
        return growthRows(GrowthQuestEventMapper::wheelGuards);
    }

    private List<Map<String, Object>> trackables() {
        return questEventsList().stream()
                .filter(event -> truthy(event.get("trackable")))
                .map(event -> row(
                        "id", event.get("id"),
                        "name", event.get("name"),
                        "cond", event.get("condition"),
                        "join", intValue(event.get("joinCount"), 0),
                        "done", intValue(event.get("doneCount"), 0),
                        "claim", intValue(event.get("claimCount"), 0),
                        "geo", event.get("geo")))
                .toList();
    }

    private Map<String, Object> trialStats() {
        Map<String, Object> row = growthMap(GrowthQuestEventMapper::trialStats);
        if (row.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("activeSessions", intValue(row.get("activeSessions"), 0));
        stats.put("inTrial", intValue(row.get("inTrial"), 0));
        stats.put("inGrace", intValue(row.get("inGrace"), 0));
        stats.put("inExtended", intValue(row.get("inExtended"), 0));
        long started = longValue(row.get("started"));
        long redeemed = longValue(row.get("redeemed"));
        long classifiedRedeemed = longValue(row.get("classifiedRedeemed"));
        stats.put("trialBuyRate", trialRate(redeemed, started));
        stats.put("earlyBuyRate", classifiedRedeemed == redeemed ? trialRate(longValue(row.get("earlyRedeemed")), started) : null);
        // The current trial claim does not have a card-binding step.
        stats.put("bindCardRate", null);
        stats.put("k2Blocked", longValue(row.get("k2Blocked")));
        return stats;
    }

    private String trialRate(long conversions, long started) {
        return started == 0 ? null : formatPercentNumber(BigDecimal.valueOf(conversions).movePointRight(2)
                .divide(BigDecimal.valueOf(started), 2, RoundingMode.HALF_UP));
    }

    private Map<String, Object> trialModelA() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("offsetRule", "min(accrued USDT, optional claim cap, price after trial discount)");
        model.put("offsetLiability", false);
        model.put("bonusLedgerRule", "settled USDT minus applied credit, and all settled UVT, enter the wallet after purchase");
        model.put("serverCanonical", "computeTrialOffset");
        return model;
    }

    private List<Map<String, Object>> trialParams(List<Map<String, Object>> trialProducts) {
        List<Map<String, Object>> policies = growthRows(GrowthQuestEventMapper::listTrialPolicies);
        String productNo = policies.stream()
                .filter(row -> "trialProductId".equals(row.get("key")))
                .map(row -> canonicalTrialProductId(stringValue(row.get("cur"), "")))
                .findFirst()
                .orElse("");
        String livePrice = liveTrialProductPrice(productNo, trialProducts);
        List<Map<String, Object>> params = new ArrayList<>(policies.stream()
                .filter(row -> !RETIRED_TRIAL_AUTO_PUSH_KEYS.contains(stringValue(row.get("key"), "")))
                .filter(row -> !"autoChargeAtEnd".equals(row.get("key"))
                        && !"actualSeatsLeftToday".equals(row.get("key")))
                .map(row -> {
                    Map<String, Object> copy = new LinkedHashMap<>(row);
                    if ("seatsLeftToday".equals(copy.get("key"))) {
                        copy.put("name", "每日免费名额上限");
                        copy.put("sub", "每日可领取的总名额；领取后的实际剩余见下方");
                        copy.put("readOnly", false);
                        copy.put("unit", "张");
                    }
                    if ("trialProductId".equals(copy.get("key"))) {
                        copy.put("cur", canonicalTrialProductId(stringValue(copy.get("cur"), "")));
                    }
                    if ("trialPriceUSD".equals(copy.get("key")) && livePrice != null) {
                        copy.put("cur", livePrice);
                    }
                    if (truthy(copy.get("serverOnly"))) {
                        copy.put("cur", "•••(server only)");
                    }
                    return copy;
                })
                .toList());
        AppTrialLifecycleService.TrialQuotaSnapshot quota = null;
        try {
            if (appTrialLifecycleService != null) quota = appTrialLifecycleService.dailyQuota();
        } catch (RuntimeException ex) {
            // An unavailable canonical counter must not be presented as the configured limit.
        }
        boolean known = quota != null && quota.remaining() != null;
        params.add(Map.of(
                "key", "actualSeatsLeftToday",
                "name", "今日实际剩余免费名额",
                "sub", known ? "按试用业务日实时读取，与 App 使用同一名额计数"
                        : "名额计数暂不可用，请稍后刷新；不能作为领取依据",
                "cur", known ? quota.remaining().toString() : "UNKNOWN",
                "section", "live",
                "readOnly", true,
                "unit", "张",
                "businessDate", quota == null ? "UNKNOWN" : quota.businessDate().toString(),
                "status", known ? "READY" : "UNKNOWN",
                "source", "nx_growth_trial_daily_quota + nx_growth_trial_policy"));
        return params;
    }

    private String liveTrialProductPrice(String productNo, List<Map<String, Object>> trialProducts) {
        return trialProducts.stream()
                .filter(product -> productNo.equals(stringValue(product.get("productNo"), "")))
                .map(product -> product.get("priceUsdt"))
                .filter(value -> value != null)
                .map(this::voucherNumberValue)
                .filter(price -> price.signum() > 0)
                .map(price -> price.stripTrailingZeros().toPlainString())
                .findFirst()
                .orElse(null);
    }

    private ApiResult<Map<String, Object>> updateTrialProduct(
            String idempotencyKey, GrowthConfigUpdateRequest request) {
        String requested = canonicalTrialProductId(requireText(request.value(), "VALUE_REQUIRED"));
        if (!requested.matches("[A-Za-z0-9._-]{2,64}")) {
            return validation("TRIAL_PRODUCT_ID_INVALID");
        }
        if (deviceCatalogRepository.isEmpty()) {
            return validation("TRIAL_PRODUCT_CATALOG_UNAVAILABLE");
        }
        DeviceSkuView product = deviceCatalogRepository.get().findSku(requested).orElse(null);
        if (product == null) {
            return validation("TRIAL_PRODUCT_NOT_FOUND_IN_E1");
        }
        String unavailableReason = trialProductUnavailableReason(product);
        if (unavailableReason != null) {
            return validation(unavailableReason);
        }
        if (questEventMapper.isEmpty()) {
            return validation("TRIAL_POLICY_BUSINESS_TABLE_UNAVAILABLE");
        }
        String price = product.price().stripTrailingZeros().toPlainString();
        questEventMapper.get().upsertTrialPolicyValue(
                "trialProductId", requested, "STRING", false, "newonly", false,
                TRIAL_PARAM_KEYS.indexOf("trialProductId"));
        questEventMapper.get().upsertTrialPolicyValue(
                "trialPriceUSD", price, "NUMBER", true, "newonly", false,
                TRIAL_PARAM_KEYS.indexOf("trialPriceUSD"));
        audit("H2_TRIAL_PRODUCT_CHANGED", "TRIAL_PARAM", "trialProductId", request.operator(), Map.of(
                "productNo", requested,
                "productName", product.name(),
                "priceUsdt", price,
                "source", "E1.nx_product",
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = trials().getData();
        response.put("updated", Map.of(
                "key", "trialProductId",
                "source", "E1.nx_product",
                "value", requested,
                "priceUsdt", price,
                "serverOnly", false));
        return ApiResult.ok(response);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateEventLocalizedContent(
            String idempotencyKey,
            String eventCode,
            String field,
            String locale,
            GrowthConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (questEventMapper.isEmpty()) return validation("GROWTH_BUSINESS_TABLE_UNAVAILABLE");
        if (eventCode == null || !eventCode.matches("[A-Za-z0-9_-]{2,64}")
                || !Set.of("name", "description", "rewardName").contains(field)
                || !InterfaceLanguages.CODES.contains(locale)) {
            return validation("CONTENT_LOCALE_INVALID");
        }
        GrowthQuestEventMapper mapper = questEventMapper.get();
        if (!"H4_EVENT".equals(mapper.lockGrowthMutation("H4_EVENT"))) return validation("H4_EVENT_MUTEX_UNAVAILABLE");
        ensureQuestEventSeedData();
        var event = mapper.lockEventForMutation(eventCode);
        if (event == null || truthy(event.get("deleted"))) return validation("EVENT_NOT_FOUND");
        mapper.ensureH3ConfigMutex();
        if (!"H3_CONFIG".equals(mapper.lockH3ConfigMutex())) return validation("H3_CONFIG_LOCK_UNAVAILABLE");
        boolean allowClear = intValue(event.get("status"), 0) == 0
                && !(h4EventRules == null ? List.of("en") : h4EventRules.operatingLanguages()).contains(locale);
        return updateLocalizedContent("event", eventCode, field, locale,
                "content.event." + eventCode + "." + field + "." + locale, idempotencyKey, request, allowClear);
    }

    private List<Map<String, Object>> trialProductOptions() {
        if (deviceCatalogRepository.isEmpty()) {
            return List.of();
        }
        return deviceCatalogRepository.get()
                .pageSkus(new DeviceSkuQueryRequest(null, null, 1L, 500L))
                .getRecords()
                .stream()
                .filter(this::isPhysicalTrialProduct)
                .filter(product -> Boolean.TRUE.equals(product.trialEligible()))
                .map(this::trialProductOption)
                .toList();
    }

    private Map<String, Object> trialProductOption(DeviceSkuView product) {
        String reason = trialProductUnavailableReason(product);
        return row(
                "productNo", product.skuId(),
                "name", product.name(),
                "priceUsdt", product.price(),
                "stock", product.stock(),
                "status", product.status(),
                "productType", product.productType(),
                "inventoryMode", product.inventoryMode(),
                "selectable", reason == null,
                "unavailableReason", reason == null ? "" : reason);
    }

    private boolean isPhysicalTrialProduct(DeviceSkuView product) {
        return product != null
                && Set.of("DEVICE", "SERVER").contains(stringValue(product.productType(), "").toUpperCase(Locale.ROOT))
                && "FINITE".equalsIgnoreCase(product.inventoryMode());
    }

    private String trialProductUnavailableReason(DeviceSkuView product) {
        if (product != null && !Boolean.TRUE.equals(product.trialEligible())) {
            return "E1 商品未开启允许试用";
        }
        if (!isPhysicalTrialProduct(product)) {
            return "TRIAL_PRODUCT_PHYSICAL_FINITE_REQUIRED";
        }
        if (!StringUtils.hasText(product.name())) {
            return "TRIAL_PRODUCT_NAME_REQUIRED";
        }
        if (!"on".equalsIgnoreCase(product.status())) {
            return "TRIAL_PRODUCT_NOT_ON_SALE";
        }
        if (product.price() == null || product.price().signum() <= 0) {
            return "TRIAL_PRODUCT_PRICE_INVALID";
        }
        try {
            if (!StringUtils.hasText(product.stock()) || Integer.parseInt(product.stock().trim()) <= 0) {
                return "TRIAL_PRODUCT_OUT_OF_STOCK";
            }
        } catch (NumberFormatException ex) {
            return "TRIAL_PRODUCT_STOCK_INVALID";
        }
        return null;
    }

    private String canonicalTrialProductId(String value) {
        String normalized = value == null ? "" : value.trim();
        return LEGACY_TRIAL_PRODUCT_ID.equals(normalized)
                ? questEventMapper.map(GrowthQuestEventMapper::standardS1ProductNo).orElse(CANONICAL_TRIAL_PRODUCT_ID)
                : normalized;
    }

    private String trialParamCurrentValue(String key, String fallback) {
        if ("chargeFailRate".equals(key)) {
            return "•••(server only)";
        }
        if (questEventMapper.isEmpty()) {
            return "";
        }
        try {
            return Optional.ofNullable(questEventMapper.get().trialPolicyValue(key))
                    .filter(StringUtils::hasText)
                    .orElse("");
        } catch (RuntimeException ex) {
            return "";
        }
    }

    private List<Map<String, Object>> trialGates() {
        String cooldownDays = trialParamCurrentValue("cooldownDays", "");
        String cooldownNote = "冷却参数暂不可用，请刷新核对；已有会话按记录的冷却截止时间裁决。";
        if (cooldownDays.matches("\\d{1,3}") && Integer.parseInt(cooldownDays) <= 365) {
            cooldownNote = "当前新取消试用的冷却期为 " + Integer.parseInt(cooldownDays)
                    + " 天；已有会话按记录的冷却截止时间裁决。";
        }
        final String resolvedNote = cooldownNote;
        return growthRows(GrowthQuestEventMapper::trialGates).stream().map(gate -> {
            Map<String, Object> view = new LinkedHashMap<>(gate);
            if ("cooldown".equals(gate.get("gateKey"))) view.put("note", resolvedNote);
            return view;
        }).toList();
    }

    private List<Map<String, Object>> trialStates() {
        return List.of(
                trialState("idle", "待启动", "dim"),
                trialState("active", "试用中", "ok"),
                trialState("grace", "宽限中", "warn"),
                trialState("extended", "已延长", "warn"),
                trialState("cancelled", "已取消", "dim"),
                trialState("redeemed", "已购买", "ok"),
                trialState("failed", "扣款失败", "bad"));
    }

    private Map<String, Object> trialState(String key, String label, String tone) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", key);
        row.put("label", label);
        row.put("tone", tone);
        return row;
    }

    private List<Map<String, Object>> trialSessions() {
        return trialSessions(1, 100);
    }

    private List<Map<String, Object>> trialSessions(int pageNum, int pageSize) {
        long offset = (long) (pageNum - 1) * pageSize;
        return growthRows(mapper -> mapper.trialSessionsPage(offset, pageSize));
    }

    private List<Map<String, Object>> withPendingTrialApprovals(List<Map<String, Object>> rows) {
        if (rows.isEmpty() || pendingApprovalProjection == null) return rows;
        var ids = rows.stream().map(row -> (String) row.get("sid"))
                .flatMap(sid -> Stream.of(sid, bareTrialClaimNo(sid))).toList();
        var pending = pendingApprovalProjection.read("H", "trial_session", ids);
        return rows.stream().map(row -> {
            String sid = (String) row.get("sid");
            var approval = pending.getOrDefault(sid, pending.get(bareTrialClaimNo(sid)));
            if (approval == null) return row;
            Map<String, Object> projected = new LinkedHashMap<>(row);
            projected.put("pendingApproval", approval);
            return projected;
        }).toList();
    }

    private boolean trialSessionLockedByApproval(String sid) {
        return !A2ReplayContext.isReplaying()
                && (lockMapper.countActiveByTarget("H", "trial_session", sid) > 0
                    || lockMapper.countActiveByTarget("H", "trial_session", bareTrialClaimNo(sid)) > 0);
    }

    private static String bareTrialClaimNo(String sid) {
        return sid.substring("trial-".length());
    }

    private Map<String, Object> trialKillSwitch() {
        boolean enabled = trialKillSwitchEnabled();
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("ownerDomain", "J1");
        gate.put("configKey", TRIAL_KILLSWITCH_KEY);
        gate.put("enabled", enabled);
        gate.put("blockedBy", enabled ? null : "J1_TRIAL_KILL_SWITCH");
        return gate;
    }

    private boolean trialKillSwitchEnabled() {
        return ffdd.opsconsole.emergency.domain.KillSwitchState.enabled(
                controlValue(TRIAL_KILLSWITCH_KEY),
                controlValue(TRIAL_LEGACY_KILLSWITCH_KEY));
    }

    private ApiResult<Map<String, Object>> requireTrialGateForH4Mutation() {
        if (!trialKillSwitchEnabled()) {
            return validation("J1_TRIAL_KILLSWITCH_DISABLED");
        }
        return null;
    }

    private String normalizeTrialParamKey(String key) {
        String normalized = requireText(key, "Trial parameter key is required");
        if (!TRIAL_PARAM_KEYS.contains(normalized) && !"actualSeatsLeftToday".equals(normalized)) {
            throw new IllegalArgumentException("Unsupported H2 trial parameter");
        }
        return normalized;
    }

    private String normalizeTrialParamValue(String key, String raw) {
        if ("trialOffsetCapUSD".equals(key) && !StringUtils.hasText(raw)) return "";
        String value = requireText(raw, "VALUE_REQUIRED");
        if (value.length() > 120) {
            throw new IllegalArgumentException("TRIAL_PARAM_VALUE_TOO_LONG");
        }
        if (value.startsWith("{") || value.startsWith("[")) {
            throw new IllegalArgumentException("JSON_VALUE_NOT_ALLOWED");
        }
        if ("chargeFailRate".equals(key)) {
            return bounded(parseDecimal(value), BigDecimal.ZERO, new BigDecimal("100")).toPlainString();
        }
        if (isTrialDayParam(key)) {
            return normalizeTrialDayParam(key, value).toPlainString();
        }
        if (Set.of("autoChargeAtEnd", "phaseOpen").contains(key)) {
            return normalizeTrialAutoCharge(value);
        }
        if ("earlyPurchaseDiscountUSD".equals(key)) {
            // A fixed USDT amount off the remaining purchase price, independent of trial rewards.
            BigDecimal amount = parseDecimal(value.replace("$", "").replace(",", ""));
            if (amount.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("TRIAL_EARLY_DISCOUNT_SCALE_INVALID");
            }
            return bounded(amount, BigDecimal.ZERO, new BigDecimal("100")).stripTrailingZeros().toPlainString();
        }
        if (Set.of("discountRate").contains(key)) {
            return bounded(parseDecimal(value.replace("%", "")), BigDecimal.ZERO, new BigDecimal("100")).stripTrailingZeros().toPlainString();
        }
        if (Set.of("discountCapUSD", "trialOffsetCapUSD", "highQualityThresholdUSD", "trialPriceUSD", "shadowDailyUSD", "shadowDailyNEX").contains(key)) {
            return bounded(parseDecimal(value.replace("$", "").replace(",", "")), BigDecimal.ZERO, new BigDecimal("1000000")).stripTrailingZeros().toPlainString();
        }
        if ("seatsLeftToday".equals(key)) {
            if (!value.matches("[0-9]+")) {
                throw new IllegalArgumentException("TRIAL_QUOTA_INTEGER_REQUIRED");
            }
            BigDecimal quota = parseDecimal(value);
            if (quota.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("TRIAL_QUOTA_INTEGER_REQUIRED");
            }
            return wholeDays(quota, 0, 1000000).toPlainString();
        }
        return value;
    }

    private boolean isTrialDayParam(String key) {
        return Set.of("trialDays", "graceDays", "extensionDays", "cooldownDays").contains(key);
    }

    private BigDecimal normalizeTrialDayParam(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "trialDays" -> wholeDays(value, 1, 90);
            case "graceDays", "extensionDays" -> wholeDays(value, 0, 30);
            case "cooldownDays" -> wholeDays(value, 0, 365);
            default -> throw new IllegalArgumentException("Unsupported H2 trial day parameter");
        };
    }

    private String normalizeTrialAutoCharge(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "开", "on", "true", "1", "enabled" -> "开";
            case "关", "off", "false", "0", "disabled" -> "关";
            default -> throw new IllegalArgumentException("AUTO_CHARGE_VALUE_INVALID");
        };
    }

    private String normalizeTrialSessionId(String sessionId) {
        String sid = requireText(sessionId, "Trial session id is required");
        if (!sid.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("TRIAL_SESSION_ID_INVALID");
        }
        String canonical = canonicalTrialSessionId(sid);
        if (canonical == null) {
            throw new IllegalArgumentException("TRIAL_SESSION_NOT_FOUND");
        }
        return canonical;
    }

    public String canonicalTrialSessionId(String sessionId) {
        if (!StringUtils.hasText(sessionId)) return null;
        return questEventMapper.map(mapper -> mapper.trialSession(sessionId.trim()))
                .map(row -> (String) row.get("sid")).orElse(null);
    }

    private String trialSessionState(String sid) {
        if (questEventMapper.isEmpty()) {
            return "idle";
        }
        return Optional.ofNullable(questEventMapper.get().trialSession(sid))
                .map(row -> stringValue(row.get("state"), "idle").toLowerCase(Locale.ROOT))
                .orElse("idle");
    }

    private Map<String, Object> checkInStats() {
        BigDecimal lucky15Pct = currentCheckInRuleNumber("p15");
        BigDecimal lucky2Pct = currentCheckInRuleNumber("p2");
        Map<String, Object> stats = new LinkedHashMap<>(growthMap(GrowthQuestEventMapper::checkInStats));
        stats.put("lucky15Config", lucky15Pct.stripTrailingZeros().toPlainString() + "%");
        stats.put("lucky2Config", lucky2Pct.stripTrailingZeros().toPlainString() + "%");
        stats.put("statBasis", checkInStatBasis());
        return stats;
    }

    /**
     * Machine-readable basis for every H5 statistic, mirroring the SQL in
     * GrowthQuestEventMapper.checkInStats(): which table, which window, which aggregate and which
     * condition produced each number. Values, labels and rules are untouched.
     */
    private Map<String, Object> checkInStatBasis() {
        Map<String, Object> basis = new LinkedHashMap<>();
        basis.put("todaySign", statBasis("nx_daily_check_in", "BUSINESS_DAY_TODAY", "GrowthTeam.TODAY",
                "COUNT_DISTINCT_USER", "check_in_date = window", null, null, "available=true"));
        basis.put("signRate", statBasis("nx_daily_check_in / nx_user_streak", "BUSINESS_DAY_TODAY", "GrowthTeam.TODAY",
                "RATIO_OF_DISTINCT_USERS", "check_in_date = window", "COUNT_DISTINCT_USER(nx_user_streak)", "PERCENT_1_DECIMAL",
                "available=true"));
        basis.put("lucky15Actual", statBasis("nx_daily_check_in", "BUSINESS_DAY_TODAY", "GrowthTeam.TODAY",
                "COUNT_ROWS_RATIO", "check_in_date = window AND reward_multiplier >= 1.5", "COUNT_ROWS(same window)",
                "PERCENT_1_DECIMAL", "available=true"));
        basis.put("lucky2Actual", statBasis("nx_daily_check_in", "BUSINESS_DAY_TODAY", "GrowthTeam.TODAY",
                "COUNT_ROWS_RATIO", "check_in_date = window AND reward_multiplier >= 2", "COUNT_ROWS(same window)",
                "PERCENT_1_DECIMAL", "available=true"));
        basis.put("weekRevive", statBasis("nx_user_streak_power_up", "ROLLING_7_DAYS", "NOW() - INTERVAL 7 DAY",
                "COUNT_ROWS", "activated_at >= window_start AND (power_up_code LIKE %revive% OR power_up_status = 'revived')",
                null, null, "available=true"));
        basis.put("weekMsTrigger", statBasis("nx_earning_milestone", "ROLLING_7_DAYS", "NOW() - INTERVAL 7 DAY",
                "COUNT_ROWS", "achieved_at >= window_start", null, null, "available=true"));
        basis.put("weekMsNex", statBasis("nx_earning_milestone", "ROLLING_7_DAYS", "NOW() - INTERVAL 7 DAY",
                "SUM", "achieved_at >= window_start AND reward_nex summed", null, "UVT", "available=true"));
        basis.put("lucky15Config", statBasis("nx_growth_checkin_rule.current_value", "CONFIG", null, "RULE_VALUE",
                "rule_key = p15", null, "PERCENT", "available=true",
                "ZERO_FALLBACK:missing_blank_unparseable_or_table_unavailable_returns_0"));
        basis.put("lucky2Config", statBasis("nx_growth_checkin_rule.current_value", "CONFIG", null, "RULE_VALUE",
                "rule_key = p2", null, "PERCENT", "available=true",
                "ZERO_FALLBACK:missing_blank_unparseable_or_table_unavailable_returns_0"));
        return basis;
    }

    private Map<String, Object> statBasis(String source, String windowType, String window, String aggregate,
            String condition, String denominator, String unit, String availability) {
        return statBasis(source, windowType, window, aggregate, condition, denominator, unit, availability, null);
    }

    private Map<String, Object> statBasis(String source, String windowType, String window, String aggregate,
            String condition, String denominator, String unit, String availability, String fallback) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("source", source);
        row.put("windowType", windowType);
        row.put("window", window);
        row.put("aggregate", aggregate);
        row.put("condition", condition);
        row.put("denominator", denominator);
        row.put("unit", unit);
        row.put("availability", availability);
        row.put("fallback", fallback);
        return row;
    }

    private List<Map<String, Object>> checkInRules() {
        return growthRows(GrowthQuestEventMapper::checkInRules).stream().map(row -> {
            if (!"interval".equals(row.get("key")) && !"broken".equals(row.get("key"))
                    && !"saver".equals(row.get("key")) && !"revive".equals(row.get("key"))) return row;
            Map<String, Object> retired = new LinkedHashMap<>(row);
            retired.put("configurable", false);
            retired.put("writeBlockedReason", OpsErrorCode.RETIRED_FEATURE.name());
            return retired;
        }).toList();
    }

    private List<Map<String, Object>> streakMilestones() {
        return growthRows(GrowthQuestEventMapper::streakMilestones);
    }

    private List<Map<String, Object>> streakDistribution() {
        return growthRows(GrowthQuestEventMapper::streakDistribution);
    }

    private Map<String, Object> streakDistribution(String day, String count, int height) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("day", day);
        row.put("count", count);
        row.put("height", height);
        return row;
    }

    /**
     * 连签增益 + 业务可用性(PC 侧)。
     *
     * <p>与 App 的 {@code AppGrowthEngagementService.streakPowerUpsWithAvailability} 同源:
     * 权益行来自 {@code nx_streak_power_up},可用性来自各域自己的权威读模型。PC 运营页据此
     * 标出「该档指向的业务当前已停用」,不再让运营看到一条会承诺不可用入口的权益却毫不知情。</p>
     */
    private List<Map<String, Object>> powerUpManagementRows() {
        return powerUps().stream().map(row -> {
            if ("CHECKIN_MULTIPLIER".equals(row.get("effectType"))) return row;
            Map<String, Object> visible = new LinkedHashMap<>(row);
            visible.remove("note");
            return visible;
        }).toList();
    }

    private List<Map<String, Object>> powerUps() {
        List<Map<String, Object>> rows = growthRows(GrowthQuestEventMapper::powerUps);
        if (rows.isEmpty()) return rows;
        boolean needsStaking = rows.stream()
                .anyMatch(row -> STAKING_PERK_PATHS.contains(String.valueOf(row.get("downstream"))));
        boolean needsGenesis = rows.stream()
                .anyMatch(row -> GENESIS_PERK_PATHS.contains(String.valueOf(row.get("downstream"))));
        Boolean staking = needsStaking ? streakPerkAvailability.stakingAvailable() : null;
        Boolean genesis = needsGenesis ? streakPerkAvailability.genesisPrimaryAvailable() : null;
        List<Map<String, Object>> enriched = new java.util.ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> next = new LinkedHashMap<>(row);
            String path = String.valueOf(row.get("downstream"));
            next.put("businessAvailable", STAKING_PERK_PATHS.contains(path) ? staking
                    : GENESIS_PERK_PATHS.contains(path) ? genesis : null);
            enriched.add(next);
        }
        return enriched;
    }

    private static final Set<String> STAKING_PERK_PATHS = Set.of("/wallet/staking");
    private static final Set<String> GENESIS_PERK_PATHS = Set.of("/market/genesis");

    private List<Map<String, Object>> earnMilestones() {
        return growthRows(GrowthQuestEventMapper::earnMilestones);
    }

    private Map<String, Object> tickInterval() {
        Map<String, Object> tick = new LinkedHashMap<>();
        tick.put("value", configDecimal(EARN_TICK_INTERVAL_KEY, new BigDecimal("4")).intValue() + " 秒");
        tick.put("seconds", configDecimal(EARN_TICK_INTERVAL_KEY, new BigDecimal("4")).intValue());
        tick.put("min", 1);
        tick.put("max", 60);
        tick.put("note", "过密会拉高平台负载 · 内部参数,超管确认");
        return tick;
    }

    private Map<String, Object> phaseConfig(Map<String, String> values) {
        Optional<String> raw = Optional.ofNullable(values.get(PHASE_CONFIG_KEY)).filter(StringUtils::hasText);
        if (raw.isEmpty()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw.get(), new TypeReference<Map<String, Object>>() {
            });
        } catch (JsonProcessingException ex) {
            return Map.of("invalidSource", PHASE_CONFIG_KEY);
        }
    }

    private Map<String, Object> defaultPhaseConfig() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("calendar", "12_MONTH");
        defaults.put("activePhase", "P1");
        defaults.put("activeDialCount", PHASE_DIAL_KEYS.size());
        return defaults;
    }

    private void ensurePhaseSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        ensureRhythmSeedData();
        seedJsonIfMissing(PHASE_CONFIG_KEY, defaultPhaseConfig(), "platform", "H1 phase config seed");
        seedIfMissing(CURRENT_PHASE_KEY, phaseForRhythmMonth(rhythmCurrentMonth(rhythmTotalMonths()), rhythmTotalMonths()), "STRING", "growth", "H1 current phase seed");
        for (String key : PHASE_DIAL_KEYS) {
            seedIfMissing(phaseDialConfigKey(key), defaultPhaseDialValue(key).toPlainString(), "NUMBER", "growth", "H1 active phase dial seed");
        }
        for (int month = 1; month <= rhythmTotalMonths(); month++) {
            for (String key : PHASE_DIAL_KEYS) {
                seedIfMissing(monthDialConfigKey(month, key), defaultPhaseMonthDialValue(month, key).toPlainString(), "NUMBER", "growth", "H1 monthly phase dial seed");
            }
        }
        seedIfMissing(CONTROL_PREFIX + "schedule", "按 12 个月增长曲线自动推进", "STRING", "growth", "H1 phase control seed");
        seedIfMissing(CONTROL_PREFIX + "pin", "P3", "STRING", "growth", "H1 phase control seed");
        seedIfMissing(CONTROL_PREFIX + "override", "启用 cohort override", "STRING", "growth", "H1 phase control seed");
        for (Map<String, Object> override : phaseOverrides()) {
            seedIfMissing(OVERRIDE_PREFIX + override.get("id") + ".disabled", "false", "BOOLEAN", "growth", "H1 phase override seed");
        }
        ensureWithdrawGateSeedData();
    }

    private void ensureGrowthBusinessTables() {
        questEventMapper.ifPresent(mapper -> {
            mapper.createGrowthTrialPolicyTable();
            mapper.createGrowthTrialGateTable();
            mapper.createGrowthCheckinRuleTable();
            mapper.createGrowthWheelTierTable();
            mapper.createGrowthWheelGuardTable();
            mapper.createGrowthPromoBannerTable();
        });
    }

    private List<Map<String, Object>> growthRows(Function<GrowthQuestEventMapper, List<Map<String, Object>>> reader) {
        GrowthQuestEventMapper mapper = questEventMapper.orElseThrow(
                () -> new BizException(503, "GROWTH_BUSINESS_TABLE_UNAVAILABLE"));
        List<Map<String, Object>> rows = reader.apply(mapper);
        return rows == null ? List.of() : rows;
    }

    private Map<String, Object> growthMap(Function<GrowthQuestEventMapper, Map<String, Object>> reader) {
        GrowthQuestEventMapper mapper = questEventMapper.orElseThrow(
                () -> new BizException(503, "GROWTH_BUSINESS_TABLE_UNAVAILABLE"));
        Map<String, Object> row = reader.apply(mapper);
        return row == null ? Map.of() : row;
    }

    private String trialParamValueType(String key) {
        return Set.of("discountRate", "discountCapUSD", "trialOffsetCapUSD", "earlyPurchaseDiscountUSD",
                "highQualityThresholdUSD", "chargeFailRate",
                "trialPriceUSD", "shadowDailyUSD", "shadowDailyNEX", "seatsLeftToday").contains(key)
                || isTrialDayParam(key) ? "NUMBER" : "STRING";
    }

    private boolean trialParamHot(String key) {
        return Set.of("trialPriceUSD", "chargeFailRate", "autoChargeAtEnd").contains(key);
    }

    private String trialParamSection(String key) {
        return Set.of("trialDays", "graceDays", "extensionDays", "autoChargeAtEnd", "trialProductId", "trialOffsetCapUSD",
                "trialPriceUSD", "shadowDailyUSD", "shadowDailyNEX").contains(key) ? "newonly" : "live";
    }

    private void ensureQuestEventSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        if (!readTimeSeedPolicy.enabled()) {
            return;
        }
        seedIfMissing(questConfigStorageKey("dayOne.windowMs"), defaultQuestConfigValue("dayOne.windowMs"), "STRING", "growth", "H3 day-one seed");
        seedIfMissing(questConfigStorageKey("dayOne.eligibilityHours"), defaultQuestConfigValue("dayOne.eligibilityHours"), "INTEGER", "growth", "H3 day-one eligibility seed");
        seedIfMissing(questConfigStorageKey("dayOne.triReward"), defaultQuestConfigValue("dayOne.triReward"), "STRING", "growth", "H3 day-one seed");
        for (String phase : List.of("P1", "P2", "P3", "P4", "P5", "P6")) {
            String key = "weekly.mult." + phase;
            seedIfMissing(questConfigStorageKey(key), defaultQuestConfigValue(key), "STRING", "growth", "H3 weekly multiplier seed");
        }
        seedIfMissing(questConfigStorageKey("wheel.pool"), defaultQuestConfigValue("wheel.pool"), "STRING", "growth", "H4 wheel seed");
        for (String guard : WHEEL_GUARD_KEYS) {
            String key = "wheel.guards." + guard;
            seedIfMissing(questConfigStorageKey(key), defaultQuestConfigValue(key), "STRING", "growth", "H4 wheel guard seed");
        }
    }

    private void ensureCheckInSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        seedIfMissing(CHECKIN_REWARD_KEY, "2", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_STREAK_BONUS_KEY, "5", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_LUCKY_MULTIPLIER_KEY, "2", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_LUCKY_15_PCT_KEY, "15", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_LUCKY_2_PCT_KEY, "5", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_BROKEN_HOURS_KEY, "48", "NUMBER", "growth", "H5 check-in seed");
        seedIfMissing(CHECKIN_REVIVE_CARDS_KEY, "1 张 / 30 天", "STRING", "growth", "H5 check-in seed");
        seedIfMissing(EARN_TICK_INTERVAL_KEY, "4", "NUMBER", "growth", "H5 milestone tick interval seed");
    }

    private void ensureWithdrawGateSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        seedIfMissing(WITHDRAW_MIN_BALANCE_KEY, "100", "NUMBER", "growth", "H1 withdraw UVT gate seed");
        seedIfMissing(WITHDRAW_HOLD_DAYS_KEY, "7", "NUMBER", "growth", "H1 withdraw UVT gate seed");
        seedIfMissing(WITHDRAW_MIN_BALANCE_MIRROR_KEY, "100", "NUMBER", "wallet", "D5 mirror of H1 withdraw UVT gate seed");
        seedIfMissing(WITHDRAW_HOLD_DAYS_MIRROR_KEY, "7", "NUMBER", "wallet", "D5 mirror of H1 withdraw UVT gate seed");
    }

    private void seedIfMissing(String key, String value, String type, String group, String remark) {
        // Intentionally empty: read paths must not initialize business configuration.
    }

    private void seedJsonIfMissing(String key, Object value, String group, String remark) {
        // Intentionally empty: read paths must not initialize business configuration.
    }

    private void backfillJsonRows(String key, List<Map<String, Object>> defaults, String remark) {
        // Intentionally empty: read paths must not backfill business rows.
    }

    private boolean backfillJsonRowsByIdentity(String key, List<Map<String, Object>> rows, List<Map<String, Object>> defaults) {
        String identityField = jsonRowIdentityField(key);
        if (!StringUtils.hasText(identityField)) {
            return backfillJsonRowsByPosition(rows, defaults);
        }
        Map<String, Map<String, Object>> existingById = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object id = row.get(identityField);
            if (id != null) {
                existingById.putIfAbsent(id.toString(), row);
            }
        }

        boolean changed = false;
        for (Map<String, Object> defaultRow : defaults) {
            Object id = defaultRow.get(identityField);
            if (id == null) {
                continue;
            }
            Map<String, Object> row = existingById.get(id.toString());
            if (row == null) {
                Map<String, Object> copy = new LinkedHashMap<>(defaultRow);
                rows.add(copy);
                existingById.put(id.toString(), copy);
                changed = true;
                continue;
            }
            changed |= backfillJsonRow(row, defaultRow);
        }
        return changed;
    }

    private boolean backfillJsonRowsByPosition(List<Map<String, Object>> rows, List<Map<String, Object>> defaults) {
        boolean changed = false;
        for (int i = 0; i < defaults.size(); i++) {
            if (i >= rows.size()) {
                rows.add(new LinkedHashMap<>(defaults.get(i)));
                changed = true;
                continue;
            }
            changed |= backfillJsonRow(rows.get(i), defaults.get(i));
        }
        return changed;
    }

    private boolean backfillJsonRow(Map<String, Object> row, Map<String, Object> defaults) {
        boolean changed = false;
        for (Map.Entry<String, Object> entry : defaults.entrySet()) {
            if (!row.containsKey(entry.getKey()) || row.get(entry.getKey()) == null) {
                row.put(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        return changed;
    }

    private String jsonRowIdentityField(String key) {
        return "";
    }

    private void backfillJsonMap(String key, Map<String, Object> defaults, String remark) {
        // Intentionally empty: read paths must not backfill business rows.
    }

    private void writeJsonConfig(String key, Object value, String remark) {
        writeJsonConfig(key, value, remark, "growth");
    }

    private void writeJsonConfig(String key, Object value, String remark, String group) {
        try {
            configFacade.upsertAdminValue(key, objectMapper.writeValueAsString(value), "JSON", group, remark);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("GROWTH_CONFIG_JSON_SERIALIZE_FAILED", ex);
        }
    }

    private void ensureRhythmSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        seedRhythmValue(RHYTHM_TOTAL_MONTHS_KEY, "12");
        seedRhythmValue(RHYTHM_CURRENT_MONTH_KEY, "7");
        seedRhythmValue(RHYTHM_PHASE_PROGRESS_KEY, "58");
        if (readTimeSeedPolicy.enabled() && configFacade.activeValue(CURRENT_MONTH_KEY).isEmpty()) {
            configFacade.upsertAdminValue(CURRENT_MONTH_KEY, "7", "NUMBER", "growth", "H1 rhythm current month mirror");
        }
    }

    private void seedRhythmValue(String key, String value) {
        // Intentionally empty: read paths must not initialize rhythm configuration.
    }

    private boolean readTimeBusinessSeedsDisabled() {
        return true;
    }

    private Map<String, Object> rhythmOverview(Map<String, String> values, int totalMonths, int currentMonth) {
        int phaseProgressPct = rhythmPhaseProgressPct(values);
        String currentPhase = Optional.ofNullable(values.get(CURRENT_PHASE_KEY)).filter(StringUtils::hasText).orElse("");
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "H1");
        response.put("totalMonths", totalMonths);
        response.put("currentMonth", currentMonth);
        response.put("currentPhase", currentPhase);
        response.put("phaseProgressPct", phaseProgressPct);
        response.put("rhythmState", rhythmConfigState(values, totalMonths, currentMonth, phaseProgressPct));
        response.put("options", RHYTHM_TOTAL_OPTIONS);
        response.put("schedule", phaseSchedule(values));
        response.put("sources", List.of(
                "nx_config_item:" + RHYTHM_TOTAL_MONTHS_KEY,
                "nx_config_item:" + RHYTHM_CURRENT_MONTH_KEY,
                "nx_config_item:" + RHYTHM_PHASE_PROGRESS_KEY,
                "nx_config_item:" + CURRENT_MONTH_KEY,
                "nx_config_item:" + CONTROL_PREFIX + "schedule"));
        return response;
    }

    /**
     * H1 排程的权威事实,页头与「Phase 切换控制」同源。
     *
     * <p>此前页头把「每月自动推进」写死成常量,与下方控制项读的
     * growth.phase.control.schedule 无关 —— 同一页可以一边声称自动推进、一边显示排程未设置。</p>
     *
     * <p>{@code automatic} 恒为 false:仓库内没有任何 H1 月度自动推进实现。currentMonth 只由
     * 运营经 updateRhythmParam 显式改写,唯一的 growth 域 @Scheduled 是 H2 试用生命周期。
     * 所以未配置排程时不声称自动,已配置时也只陈述配置原文,不编造 cron/时区/下次执行时刻。</p>
     */
    private Map<String, Object> phaseSchedule(Map<String, String> values) {
        String expression = Optional.ofNullable(values.get(CONTROL_PREFIX + "schedule"))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .orElse(null);
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("configured", expression != null);
        schedule.put("expression", expression);
        schedule.put("timezone", null);
        schedule.put("nextAdvanceAt", null);
        schedule.put("automatic", false);
        return schedule;
    }

    /**
     * Read-only config state for H1 rhythm. It never fills a missing value and never changes
     * the legacy totalMonths/currentMonth/currentPhase/phaseProgressPct fields.
     */
    private Map<String, Object> rhythmConfigState(Map<String, String> values, int totalMonths, int currentMonth, int phaseProgressPct) {
        List<String> missing = new ArrayList<>();
        List<Map<String, Object>> invalid = new ArrayList<>();
        List<String> zero = new ArrayList<>();

        Optional<String> totalRaw = nonBlankConfig(values, RHYTHM_TOTAL_MONTHS_KEY);
        Integer totalValue = totalRaw.map(this::normalizedConfigInteger).orElse(null);
        if (totalRaw.isEmpty()) {
            missing.add(RHYTHM_TOTAL_MONTHS_KEY);
        } else if (totalValue == null || !RHYTHM_TOTAL_OPTIONS.contains(totalValue)) {
            invalid.add(configIssue(RHYTHM_TOTAL_MONTHS_KEY, "RHYTHM_TOTAL_MONTHS_INVALID"));
        }

        // The old read chain calls configDecimal(primary, legacy), but configDecimal returns 0
        // for a missing/invalid primary and never uses the fallback. Do not let the legacy key
        // make a missing primary look available.
        Optional<String> currentRaw = nonBlankConfig(values, RHYTHM_CURRENT_MONTH_KEY);
        Integer currentValue = currentRaw.map(this::normalizedConfigInteger).orElse(null);
        if (currentRaw.isEmpty()) {
            missing.add(RHYTHM_CURRENT_MONTH_KEY);
        } else if (currentValue == null || currentValue < 1
                || (totalMonths > 0 && currentValue > totalMonths)) {
            invalid.add(configIssue(RHYTHM_CURRENT_MONTH_KEY, "RHYTHM_CURRENT_MONTH_OUT_OF_RANGE"));
        }

        Optional<String> progressRaw = nonBlankConfig(values, RHYTHM_PHASE_PROGRESS_KEY);
        Integer progressValue = progressRaw.map(this::normalizedConfigInteger).orElse(null);
        if (progressRaw.isEmpty()) {
            missing.add(RHYTHM_PHASE_PROGRESS_KEY);
        } else if (progressValue == null || progressValue < 0 || progressValue > 100) {
            invalid.add(configIssue(RHYTHM_PHASE_PROGRESS_KEY, "RHYTHM_PHASE_PROGRESS_OUT_OF_RANGE"));
        } else if (progressValue == 0) {
            zero.add(RHYTHM_PHASE_PROGRESS_KEY);
        }

        Optional<String> phaseRaw = nonBlankConfig(values, CURRENT_PHASE_KEY);
        if (phaseRaw.isEmpty()) {
            missing.add(CURRENT_PHASE_KEY);
        } else if (!phaseRaw.get().matches("P[1-6]")) {
            invalid.add(configIssue(CURRENT_PHASE_KEY, "CURRENT_PHASE_INVALID"));
        }

        Optional<String> phaseConfigRaw = nonBlankConfig(values, PHASE_CONFIG_KEY);
        if (phaseConfigRaw.isEmpty()) {
            missing.add(PHASE_CONFIG_KEY);
        } else {
            Map<String, Object> parsedPhaseConfig = phaseConfig(values);
            if (parsedPhaseConfig == null || parsedPhaseConfig.containsKey("invalidSource")) {
                invalid.add(configIssue(PHASE_CONFIG_KEY, "PHASE_CONFIG_INVALID"));
            }
        }

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("available", missing.isEmpty() && invalid.isEmpty());
        state.put("missing", List.copyOf(missing));
        state.put("invalid", List.copyOf(invalid));
        state.put("zero", List.copyOf(zero));
        state.put("totalMonths", totalMonths);
        state.put("currentMonth", currentMonth);
        state.put("phaseProgressPct", phaseProgressPct);
        return state;
    }

    private Optional<String> nonBlankConfig(Map<String, String> values, String key) {
        return Optional.ofNullable(values.get(key))
                .map(String::trim)
                .filter(StringUtils::hasText);
    }

    private Integer normalizedConfigInteger(String raw) {
        try {
            return new BigDecimal(raw.trim().replace("%", "").replace(",", ""))
                    .setScale(0, RoundingMode.DOWN).intValue();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Map<String, Object> configIssue(String key, String reason) {
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("key", key);
        issue.put("reason", reason);
        return issue;
    }

    private int rhythmTotalMonths(Map<String, String> values) {
        int total = parseDecimal(values.get(RHYTHM_TOTAL_MONTHS_KEY), BigDecimal.ZERO).intValue();
        return RHYTHM_TOTAL_OPTIONS.contains(total) ? total : 0;
    }

    private int rhythmCurrentMonth(Map<String, String> values, int totalMonths) {
        int month = parseDecimal(values.get(RHYTHM_CURRENT_MONTH_KEY), BigDecimal.ZERO).intValue();
        return Math.max(0, Math.min(month, totalMonths));
    }

    private int rhythmTotalMonths() {
        int total = configDecimal(RHYTHM_TOTAL_MONTHS_KEY, new BigDecimal("12"))
                .setScale(0, RoundingMode.DOWN)
                .intValue();
        return RHYTHM_TOTAL_OPTIONS.contains(total) ? total : 0;
    }

    private int storedRhythmCurrentMonth() {
        return configDecimal(RHYTHM_CURRENT_MONTH_KEY, configDecimal(CURRENT_MONTH_KEY, new BigDecimal("7")))
                .setScale(0, RoundingMode.DOWN)
                .intValue();
    }

    private int rhythmCurrentMonth(int totalMonths) {
        if (totalMonths < 1) {
            return 0;
        }
        int month = storedRhythmCurrentMonth();
        if (month < 1) {
            return 0;
        }
        return Math.min(month, totalMonths);
    }

    private int rhythmPhaseProgressPct(Map<String, String> values) {
        int progress = parseDecimal(values.get(RHYTHM_PHASE_PROGRESS_KEY), BigDecimal.ZERO)
                .setScale(0, RoundingMode.DOWN)
                .intValue();
        return Math.max(0, Math.min(100, progress));
    }

    private String normalizeRhythmParamKey(String key) {
        String normalized = requireText(key, "Rhythm parameter key is required");
        return switch (normalized) {
            case "totalMonths", "H1.rhythm.totalMonths" -> "totalMonths";
            case "currentMonth", "H1.rhythm.currentMonth" -> "currentMonth";
            case "phaseProgressPct", "H1.rhythm.phaseProgressPct" -> "phaseProgressPct";
            default -> throw new IllegalArgumentException("RHYTHM_PARAM_KEY_INVALID");
        };
    }

    private String rhythmConfigKey(String key) {
        return switch (key) {
            case "totalMonths" -> RHYTHM_TOTAL_MONTHS_KEY;
            case "currentMonth" -> RHYTHM_CURRENT_MONTH_KEY;
            case "phaseProgressPct" -> RHYTHM_PHASE_PROGRESS_KEY;
            default -> throw new IllegalArgumentException("RHYTHM_PARAM_KEY_INVALID");
        };
    }

    private String normalizeRhythmValue(String key, String raw, int totalMonths) {
        int value = parseDecimal(raw)
                .setScale(0, RoundingMode.DOWN)
                .intValue();
        return switch (key) {
            case "totalMonths" -> {
                if (!RHYTHM_TOTAL_OPTIONS.contains(value)) {
                    throw new IllegalArgumentException("RHYTHM_TOTAL_MONTHS_INVALID");
                }
                yield String.valueOf(value);
            }
            case "currentMonth" -> {
                if (value < 1 || value > totalMonths) {
                    throw new IllegalArgumentException("RHYTHM_CURRENT_MONTH_OUT_OF_RANGE");
                }
                yield String.valueOf(value);
            }
            case "phaseProgressPct" -> {
                if (value < 0 || value > 100) {
                    throw new IllegalArgumentException("RHYTHM_PHASE_PROGRESS_OUT_OF_RANGE");
                }
                yield String.valueOf(value);
            }
            default -> throw new IllegalArgumentException("RHYTHM_PARAM_KEY_INVALID");
        };
    }

    private Map<String, Object> activeDials() {
        int month = currentMonth();
        if (month < 1) return new LinkedHashMap<>();
        return activeDials(month, configFacade.activeValuesByKeys(
                PHASE_DIAL_KEYS.stream().map(key -> monthDialConfigKey(month, key)).toList()));
    }

    private Map<String, Object> activeDials(int month, Map<String, String> values) {
        Map<String, Object> dials = new LinkedHashMap<>();
        if (month < 1) {
            return dials;
        }
        for (String key : PHASE_DIAL_KEYS) {
            dials.put(key, displayPhaseDialValue(key, monthDialValue(month, key, values.get(monthDialConfigKey(month, key)))));
        }
        return dials;
    }

    private int currentMonth() {
        int totalMonths = rhythmTotalMonths();
        if (totalMonths < 1) {
            return 0;
        }
        int month = storedRhythmCurrentMonth();
        if (month < 1) {
            return 0;
        }
        return Math.min(month, totalMonths);
    }

    private String phaseForMonth(int month) {
        if (month <= 2) {
            return "P1";
        }
        if (month <= 4) {
            return "P2";
        }
        if (month <= 7) {
            return "P3";
        }
        if (month == 8) {
            return "P4";
        }
        if (month <= 10) {
            return "P5";
        }
        return "P6";
    }

    private String phaseForRhythmMonth(int month, int totalMonths) {
        if (totalMonths < 1 || month < 1) {
            return "";
        }
        if (totalMonths == 12) {
            return phaseForMonth(month);
        }
        int clampedMonth = Math.max(1, Math.min(month, totalMonths));
        int weightSum = RHYTHM_PHASE_WEIGHTS.stream().mapToInt(Integer::intValue).sum();
        int accumulatedWeight = 0;
        int previousEnd = 0;
        for (int i = 0; i < RHYTHM_PHASE_WEIGHTS.size(); i++) {
            accumulatedWeight += RHYTHM_PHASE_WEIGHTS.get(i);
            int phaseEnd = Math.round((float) accumulatedWeight / weightSum * totalMonths);
            phaseEnd = Math.max(previousEnd, phaseEnd);
            if (clampedMonth <= phaseEnd) {
                return "P" + (i + 1);
            }
            previousEnd = phaseEnd;
        }
        return "P6";
    }

    private String currentPhaseForRhythm(int currentMonth, int totalMonths) {
        return configFacade.activeValue(CURRENT_PHASE_KEY)
                .filter(StringUtils::hasText)
                .orElse("");
    }

    private List<Map<String, Object>> monthlyDials(int currentMonth, int totalMonths, Map<String, String> values) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int month = 1; month <= totalMonths; month++) {
            Map<String, Object> dials = activeDials(month, values);
            dials.put(COMPLIANCE_REVIEW_THRESHOLD_DIAL, GrowthRhythmSnapshot.parseComplianceReviewThreshold(
                    values.get(monthDialConfigKey(month, COMPLIANCE_REVIEW_THRESHOLD_DIAL))));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", month);
            row.put("phase", phaseForRhythmMonth(month, totalMonths));
            row.put("current", month == currentMonth);
            row.put("dials", dials);
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> phaseControls(Map<String, String> values) {
        // 三项阶段控制是固定目录,不再按 value 是否配置过滤(value 空时前端显示"未配置")。
        return List.of(
                phaseControl(values, "schedule", "排程", "保存排程配置，不触发独立调度"),
                phaseControl(values, "pin", "锁定阶段", "保存阶段锁定配置，不锁定当前阶段"),
                phaseControl(values, "override", "覆盖策略", "保存人群覆盖配置，不执行分组覆盖"));
    }

    private Map<String, Object> phaseControl(Map<String, String> values, String key, String label, String description) {
        Map<String, Object> control = new LinkedHashMap<>();
        control.put("key", key);
        control.put("label", label);
        control.put("value", values.getOrDefault(CONTROL_PREFIX + key, ""));
        control.put("description", description);
        control.put("executionMode", "CONFIG_ONLY");
        return control;
    }

    private List<Map<String, Object>> phaseOverrides() {
        return List.of();
    }

    private List<Map<String, Object>> phaseAttribution() {
        // P1-P6 归因目录必须与 H1 的六阶段节奏完整对齐，B4 深链可直接定位任一阶段。
        return List.of(
                phaseAttributionRow("P1", "新用户与任务加成配置", "newUserBonusMultiplier", "增长主导"),
                phaseAttributionRow("P2", "邀请奖励加成配置", "inviteRewardMultiplier", "增长主导"),
                phaseAttributionRow("P3", "锁定计划加成配置", "reinvestMultiplier", "增长+运营"),
                phaseAttributionRow("P4", "提现冷却期配置", "withdrawCooldownDays", "增长+风控"),
                phaseAttributionRow("P5", "团队平衡奖励每日封顶配置", "binaryDailyCap", "增长+资金"),
                phaseAttributionRow("P6", "增强合规审查配置", "complianceHoldEnabled", "增长+风控"));
    }

    private Map<String, Object> phaseAttributionRow(String phase, String driver, String paramKey, String owner) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phase", phase);
        row.put("name", GrowthRhythmSnapshot.phaseNames().get(phase));
        row.put("driver", driver);
        row.put("paramKey", paramKey);
        row.put("value", "未提供效果数据");
        row.put("owner", owner);
        return row;
    }

    private Map<String, Object> coverage() {
        return coverage(coverageFacade.snapshot());
    }

    private Map<String, Object> coverage(TreasuryCoverageSnapshot snapshot) {
        Map<String, Object> coverage = new LinkedHashMap<>();
        boolean reliable = snapshot != null && snapshot.reliable()
                && snapshot.coverageRatio() != null && snapshot.redlinePct() != null
                && snapshot.coverageRatio().signum() > 0 && snapshot.redlinePct().signum() > 0;
        coverage.put("reliable", reliable);
        coverage.put("coverageRatio", snapshot == null ? null : snapshot.coverageRatio());
        coverage.put("redlinePct", snapshot == null ? null : snapshot.redlinePct());
        coverage.put("redlineBreached", !reliable
                || snapshot.coverageRatio().compareTo(snapshot.redlinePct()) < 0);
        return coverage;
    }

    private String monthDialConfigKey(int month, String key) {
        return MONTH_DIAL_PREFIX + month + "." + key;
    }

    private BigDecimal defaultPhaseMonthDialValue(int month, String key) {
        return switch (key) {
            case "newUserBonusMultiplier", "inviteRewardMultiplier" -> month <= 2 ? new BigDecimal("2")
                    : month <= 4 ? new BigDecimal("1.5") : BigDecimal.ONE;
            case "reinvestMultiplier" -> month >= 5 && month <= 6 ? new BigDecimal("2") : BigDecimal.ONE;
            case "withdrawPenaltyFeeRate" -> month <= 8 ? new BigDecimal("0.20")
                    : month <= 10 ? new BigDecimal("0.25") : new BigDecimal("0.30");
            case "withdrawCooldownDays" -> month <= 7 ? new BigDecimal("30")
                    : month == 8 ? new BigDecimal("35") : new BigDecimal("45");
            case "binaryDailyCap" -> month <= 6 ? new BigDecimal("5000") : new BigDecimal("2000");
            case "questBonusMultiplier" -> month <= 2 ? new BigDecimal("4") : BigDecimal.ONE;
            case "complianceHoldEnabled" -> month >= 8 ? BigDecimal.ONE : BigDecimal.ZERO;
            default -> throw new IllegalArgumentException("Unsupported H1 phase dial");
        };
    }

    private Object displayPhaseDialValue(String key, BigDecimal value) {
        return switch (key) {
            case "withdrawPenaltyFeeRate" -> percent(value);
            case "withdrawCooldownDays" -> value.intValue();
            case "complianceHoldEnabled" -> value.signum() > 0 ? "是" : "否";
            default -> value.stripTrailingZeros();
        };
    }

    private void writeActivePhaseDial(String normalizedKey, BigDecimal newValue) {
        configFacade.upsertAdminValue(
                phaseDialConfigKey(normalizedKey),
                newValue.toPlainString(),
                "NUMBER",
                "growth",
                "H1 phase dial");
    }

    private List<Map<String, Object>> voucherRows() {
        if (voucherMapper.isEmpty()) {
            return new ArrayList<>();
        }
        return voucherMapper.get().listVouchers().stream()
                .map(this::voucherRowFromBusinessTable)
                .toList();
    }

    private List<Map<String, Object>> withVoucherPendingApprovals(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return rows;
        if (pendingApprovalProjection == null) {
            throw new IllegalStateException("PENDING_APPROVAL_PROJECTION_UNAVAILABLE");
        }
        var pending = pendingApprovalProjection.readVouchers(
                rows.stream().map(row -> (String) row.get("id")).toList());
        return rows.stream().map(row -> {
            Map<String, Object> projected = new LinkedHashMap<>(row);
            projected.put("pendingApproval", pending.get((String) row.get("id")));
            return projected;
        }).toList();
    }

    private List<Map<String, Object>> voucherSkuOptions() {
        if (deviceCatalogRepository.isPresent()) {
            List<Map<String, Object>> skus = deviceCatalogRepository.get()
                    .pageSkus(new DeviceSkuQueryRequest(null, null, 1L, 500L))
                    .getRecords()
                    .stream()
                    .map(this::voucherSkuOption)
                    .toList();
            if (!skus.isEmpty()) {
                return skus;
            }
        }
        return new ArrayList<>();
    }

    private Map<String, Object> voucherSkuOption(DeviceSkuView sku) {
        return row(
                "id", sku.skuId(),
                "name", sku.name(),
                "status", "ACTIVE".equalsIgnoreCase(sku.status()) || "ON".equalsIgnoreCase(sku.status()) ? "on" : "off");
    }

    private Map<String, Object> voucherRowFromBusinessTable(Map<String, Object> row) {
        Map<String, Object> voucher = new LinkedHashMap<>();
        voucher.put("id", stringValue(row.get("id"), ""));
        voucher.put("name", stringValue(row.get("name"), ""));
        voucher.put("type", stringValue(row.get("type"), ""));
        voucher.put("amountUSD", voucherNumberValue(row.get("amountUSD")).stripTrailingZeros());
        voucher.put("percent", voucherNumberValue(row.get("percent")).stripTrailingZeros());
        voucher.put("minPurchaseUSD", voucherNumberValue(row.get("minPurchaseUSD")).stripTrailingZeros());
        voucher.put("maxDiscountUSD", voucherNumberValue(row.get("maxDiscountUSD")).stripTrailingZeros());
        voucher.put("applicableSkus", parseJsonStringList(row.get("applicableSkusJson")));
        voucher.put("audience", stringValue(row.get("audience"), ""));
        voucher.put("startAt", longValue(row.get("startAt")));
        voucher.put("endAt", longValue(row.get("endAt")));
        voucher.put("claimSurfaces", parseJsonStringList(row.get("claimSurfacesJson")));
        voucher.put("wheelOnly", truthy(row.get("wheelOnly")));
        voucher.put("popupEnabled", truthy(row.get("popupEnabled")));
        voucher.put("popupDelayMs", longValue(row.get("popupDelayMs")));
        voucher.put("popupCooldownHours", longValue(row.get("popupCooldownHours")));
        voucher.put("popupMaxPerSession", longValue(row.get("popupMaxPerSession")));
        voucher.put("popupCadenceEnabled", truthy(row.get("popupCadenceEnabled")));
        voucher.put("stackWithTrial", truthy(row.get("stackWithTrial")));
        voucher.put("stackWithOthers", truthy(row.get("stackWithOthers")));
        voucher.put("splittable", truthy(row.get("splittable")));
        voucher.put("splittableConfigurable", false);
        voucher.put("splittableRetired", true);
        voucher.put("splittableWriteBlockedReason", OpsErrorCode.RETIRED_FEATURE.name());
        voucher.put("issuanceLimit", longValue(row.get("issuanceLimit")));
        voucher.put("version", longValue(row.get("version")));
        voucher.put("issuedCount", longValue(row.get("issuedCount")));
        voucher.put("availableCount", longValue(row.get("availableCount")));
        voucher.put("redeemedCount", longValue(row.get("redeemedCount")));
        voucher.put("revokedCount", longValue(row.get("revokedCount")));
        voucher.put("batchCount", longValue(row.get("batchCount")));
        voucher.put("status", stringValue(row.get("status"), ""));
        return voucher;
    }

    private List<Map<String, Object>> readJsonRows(String key, List<Map<String, Object>> fallback) {
        Optional<String> raw = configFacade.activeValue(key).filter(StringUtils::hasText);
        if (raw.isEmpty()) {
            return fallbackRows(fallback);
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(raw.get(), new TypeReference<List<Map<String, Object>>>() {
            });
            return rows == null ? fallbackRows(fallback) : new ArrayList<>(rows);
        } catch (JsonProcessingException ex) {
            return fallbackRows(fallback);
        }
    }

    private Map<String, Object> readJsonMap(String key, Map<String, Object> fallback) {
        Optional<String> raw = configFacade.activeValue(key).filter(StringUtils::hasText);
        if (raw.isEmpty()) {
            return fallbackMap(fallback);
        }
        try {
            Map<String, Object> row = objectMapper.readValue(raw.get(), new TypeReference<Map<String, Object>>() {
            });
            return row == null ? fallbackMap(fallback) : new LinkedHashMap<>(row);
        } catch (JsonProcessingException ex) {
            return fallbackMap(fallback);
        }
    }

    private List<Map<String, Object>> fallbackRows(List<Map<String, Object>> fallback) {
        return new ArrayList<>();
    }

    private Map<String, Object> fallbackMap(Map<String, Object> fallback) {
        return new LinkedHashMap<>();
    }

    private boolean disclosureGateActive(String key) {
        return controlValue(key)
                .map(value -> switch (value.trim().toLowerCase(Locale.ROOT)) {
                    case "enabled", "enable", "on", "true", "1", "blocked", "required" -> true;
                    default -> false;
                })
                .orElse(false);
    }

    private Optional<String> controlValue(String key) {
        return emergencyRepository.settingValue(key);
    }

    private Map<String, Object> normalizeVoucher(GrowthVoucherRequest request, String enforcedId) {
        if (request == null) {
            throw new IllegalArgumentException("VOUCHER_BODY_REQUIRED");
        }
        String id = StringUtils.hasText(enforcedId)
                ? enforcedId.trim()
                : (StringUtils.hasText(request.id()) ? request.id().trim() : "vc-" + Instant.now().toEpochMilli());
        id = normalizeVoucherId(id);
        String name = normalizePlainText(request.name(), 80);
        AppDisplayText.requireNoHan("name", name);
        String type = requireText(request.type(), "VOUCHER_TYPE_REQUIRED").toLowerCase(Locale.ROOT);
        if (!Set.of("fixed", "percent").contains(type)) {
            throw new IllegalArgumentException("VOUCHER_TYPE_INVALID");
        }
        BigDecimal amount = "fixed".equals(type)
                ? bounded(voucherMoney(request.amountUSD(), BigDecimal.ZERO), BigDecimal.ONE, new BigDecimal("1000000"))
                : BigDecimal.ZERO;
        BigDecimal percent = "percent".equals(type) ? voucherNumber(request.percent(), BigDecimal.ZERO) : BigDecimal.ZERO;
        if ("percent".equals(type) && (percent.stripTrailingZeros().scale() > 0
                || percent.compareTo(BigDecimal.ONE) < 0 || percent.compareTo(BigDecimal.valueOf(99)) > 0)) {
            throw new IllegalArgumentException("H7_VOUCHER_PERCENT_INVALID");
        }
        BigDecimal minPurchase = bounded(voucherMoney(request.minPurchaseUSD(), BigDecimal.ZERO), BigDecimal.ZERO, new BigDecimal("10000000"));
        BigDecimal maxDiscount = bounded(voucherMoney(request.maxDiscountUSD(), BigDecimal.ZERO), BigDecimal.ZERO, new BigDecimal("10000000"));
        String audience = requireText(request.audience(), "VOUCHER_AUDIENCE_REQUIRED").toLowerCase(Locale.ROOT);
        if (!Set.of("new", "all").contains(audience)) {
            throw new IllegalArgumentException("VOUCHER_AUDIENCE_INVALID");
        }
        String status = normalizeVoucherStatus(request.status());
        long startAt = voucherTimestamp(request.startAt());
        long endAt = voucherTimestamp(request.endAt());
        if (startAt > 0 && endAt > 0 && endAt < startAt) {
            throw new IllegalArgumentException("VOUCHER_TIME_RANGE_INVALID");
        }
        List<String> skus = normalizeVoucherSkus(request.applicableSkus());
        List<String> claimSurfaces = normalizeClaimSurfaces(request.claimSurfaces());
        Map<String, Object> voucher = new LinkedHashMap<>();
        voucher.put("id", id);
        voucher.put("name", name);
        voucher.put("type", type);
        voucher.put("amountUSD", amount.stripTrailingZeros());
        voucher.put("percent", percent.stripTrailingZeros());
        voucher.put("minPurchaseUSD", minPurchase.stripTrailingZeros());
        voucher.put("maxDiscountUSD", maxDiscount.stripTrailingZeros());
        voucher.put("applicableSkus", skus);
        voucher.put("audience", audience);
        voucher.put("startAt", startAt);
        voucher.put("endAt", endAt);
        voucher.put("claimSurfaces", claimSurfaces);
        voucher.put("popupEnabled", Boolean.TRUE.equals(request.popupEnabled()));
        long popupDelayMs = request.popupDelayMs() == null ? 1300L : request.popupDelayMs();
        long popupCooldownHours = request.popupCooldownHours() == null ? 24L : request.popupCooldownHours();
        long popupMaxPerSession = request.popupMaxPerSession() == null ? 1L : request.popupMaxPerSession();
        if (popupDelayMs < 0L || popupDelayMs > 60000L) {
            throw new IllegalArgumentException("VOUCHER_POPUP_DELAY_INVALID");
        }
        if (popupCooldownHours < 0L || popupCooldownHours > 720L) {
            throw new IllegalArgumentException("VOUCHER_POPUP_COOLDOWN_INVALID");
        }
        if (popupMaxPerSession < 1L || popupMaxPerSession > 10L) {
            throw new IllegalArgumentException("VOUCHER_POPUP_SESSION_CAP_INVALID");
        }
        voucher.put("popupDelayMs", popupDelayMs);
        voucher.put("popupCooldownHours", popupCooldownHours);
        voucher.put("popupMaxPerSession", popupMaxPerSession);
        voucher.put("popupCadenceEnabled", request.popupCadenceEnabled() == null || request.popupCadenceEnabled());
        voucher.put("stackWithTrial", Boolean.TRUE.equals(request.stackWithTrial()));
        voucher.put("stackWithOthers", Boolean.TRUE.equals(request.stackWithOthers()));
        if (Boolean.TRUE.equals(request.splittable())) {
            throw new IllegalArgumentException("H7_VOUCHER_SPLITTABLE_RETIRED");
        }
        voucher.put("splittable", false);
        long issuanceLimit = request.issuanceLimit() == null ? 0L : request.issuanceLimit();
        if (issuanceLimit < 0L || issuanceLimit > 10_000_000L) {
            throw new IllegalArgumentException("VOUCHER_ISSUANCE_LIMIT_INVALID");
        }
        voucher.put("issuanceLimit", issuanceLimit);
        voucher.put("status", status);
        return voucher;
    }

    private long expectedVoucherVersion(Long value) {
        if (value == null || value <= 0L) {
            throw new IllegalArgumentException("H7_VOUCHER_EXPECTED_VERSION_REQUIRED");
        }
        return value;
    }

    private long expectedVoucherVersion(String value) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException("H7_VOUCHER_EXPECTED_VERSION_REQUIRED");
        }
        try {
            return expectedVoucherVersion(Long.valueOf(value.trim()));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("H7_VOUCHER_EXPECTED_VERSION_INVALID");
        }
    }

    private BigDecimal voucherNumber(BigDecimal value, BigDecimal fallback) {
        return value == null ? fallback : value;
    }

    /** Money columns are DECIMAL(24,6); reject extra fractional digits before MySQL can round them. */
    private BigDecimal voucherMoney(BigDecimal value, BigDecimal fallback) {
        if (value == null) {
            return fallback;
        }
        if (value.stripTrailingZeros().scale() > 6) {
            throw new IllegalArgumentException("H7_VOUCHER_AMOUNT_PRECISION_INVALID");
        }
        return value;
    }

    private long voucherTimestamp(Long value) {
        if (value == null || value < 0) {
            return 0;
        }
        return value;
    }

    private List<String> normalizeVoucherSkus(List<String> raw) {
        List<String> skus = normalizeStringList(raw, 16, 40);
        Set<String> skuIds = voucherSkuIds();
        for (String sku : skus) {
            if (!skuIds.contains(sku)) {
                throw new IllegalArgumentException("VOUCHER_SKU_INVALID");
            }
        }
        return skus;
    }

    private Set<String> voucherSkuIds() {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (Map<String, Object> sku : voucherSkuOptions()) {
            Object id = sku.get("id");
            if (id != null && StringUtils.hasText(id.toString())) {
                ids.add(id.toString());
            }
        }
        return ids;
    }

    private List<String> normalizeClaimSurfaces(List<String> raw) {
        if (raw == null) {
            return List.of("home", "store");
        }
        if (raw.stream().anyMatch(surface -> !StringUtils.hasText(surface))) {
            throw new IllegalArgumentException("VOUCHER_SURFACE_INVALID");
        }
        List<String> surfaces = normalizeStringList(raw, 8, 20);
        Set<String> allowed = Set.of("home", "store", "me", "earn");
        for (String surface : surfaces) {
            if (!allowed.contains(surface)) {
                throw new IllegalArgumentException("VOUCHER_SURFACE_INVALID");
            }
        }
        return surfaces;
    }

    private List<String> normalizeStringList(List<String> raw, int maxItems, int maxLength) {
        if (raw == null) {
            return List.of();
        }
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        for (String item : raw) {
            if (!StringUtils.hasText(item)) {
                continue;
            }
            String value = item.trim();
            if (value.length() > maxLength) {
                throw new IllegalArgumentException("VOUCHER_LIST_ITEM_TOO_LONG");
            }
            values.add(value);
        }
        if (values.size() > maxItems) {
            throw new IllegalArgumentException("VOUCHER_LIST_TOO_LONG");
        }
        return List.copyOf(values);
    }

    private String normalizeVoucherId(String raw) {
        String id = requireText(raw, "VOUCHER_ID_REQUIRED");
        if (!id.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("VOUCHER_ID_INVALID");
        }
        return id;
    }

    private String normalizeVoucherStatus(String raw) {
        String status = requireText(raw, "VOUCHER_STATUS_REQUIRED").toLowerCase(Locale.ROOT);
        return switch (status) {
            case "active", "on", "enabled", "投放", "投放中" -> "active";
            case "paused", "pause", "off", "disabled", "暂停", "已暂停" -> "paused";
            default -> throw new IllegalArgumentException("VOUCHER_STATUS_INVALID");
        };
    }

    private int voucherIndex(List<Map<String, Object>> rows, String id) {
        for (int i = 0; i < rows.size(); i++) {
            if (id.equals(rows.get(i).get("id"))) {
                return i;
            }
        }
        throw new IllegalArgumentException("VOUCHER_NOT_FOUND");
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason) || reason.trim().length() < 8 || reason.trim().length() > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private ApiResult<Map<String, Object>> retiredFeature() {
        return ApiResult.fail(OpsErrorCode.PHASE_PARAM_READONLY.httpStatus(), OpsErrorCode.PHASE_PARAM_READONLY.name());
    }

    private ApiResult<Map<String, Object>> coverageRedline() {
        return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(), OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
    }

    private ApiResult<Map<String, Object>> validation(String message) {
        return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), message);
    }

    private ApiResult<Map<String, Object>> invalidState(String message) {
        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), message);
    }

    private boolean coverageBelowRedline() {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        return coverage == null || !coverage.reliable()
                || coverage.coverageRatio() == null || coverage.redlinePct() == null
                || coverage.coverageRatio().signum() <= 0 || coverage.redlinePct().signum() <= 0
                || coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0;
    }

    private String normalizePhaseDialKey(String key) {
        String normalized = requireText(key, "Phase dial key is required");
        if (RETIRED_KEYS.contains(normalized)) {
            return normalized;
        }
        try {
            phaseDialConfigKey(normalized);
            return normalized;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported H1 phase dial", ex);
        }
    }

    private String phaseDialConfigKey(String key) {
        return switch (key) {
            case "newUserBonusMultiplier" -> "growth.phase.new_user_bonus_multiplier";
            case "inviteRewardMultiplier" -> "growth.phase.invite_reward_multiplier";
            case "reinvestMultiplier" -> "growth.phase.reinvest_multiplier";
            case "withdrawPenaltyFeeRate" -> "growth.phase.withdraw_penalty_fee_rate";
            case "withdrawCooldownDays" -> "growth.phase.withdraw_cooldown_days";
            case "binaryDailyCap" -> "growth.phase.binary_daily_cap";
            case "questBonusMultiplier" -> "growth.phase.quest_bonus_multiplier";
            case "complianceHoldEnabled" -> "growth.phase.compliance_hold_enabled";
            default -> throw new IllegalArgumentException("Unsupported H1 phase dial");
        };
    }

    private BigDecimal defaultPhaseDialValue(String key) {
        return switch (key) {
            case "newUserBonusMultiplier", "inviteRewardMultiplier", "reinvestMultiplier", "questBonusMultiplier" -> BigDecimal.ONE;
            case "withdrawPenaltyFeeRate" -> new BigDecimal("0.20");
            case "withdrawCooldownDays" -> new BigDecimal("30");
            case "binaryDailyCap" -> new BigDecimal("5000");
            case "complianceHoldEnabled" -> BigDecimal.ZERO;
            default -> throw new IllegalArgumentException("Unsupported H1 phase dial");
        };
    }

    private BigDecimal monthDialValue(int month, String key) {
        return monthDialValue(month, key, configFacade.activeValue(monthDialConfigKey(month, key)).orElse(null));
    }

    private BigDecimal monthDialValue(int month, String key, String raw) {
        if (COMPLIANCE_REVIEW_THRESHOLD_DIAL.equals(key)) {
            return GrowthRhythmSnapshot.parseComplianceReviewThreshold(raw);
        }
        BigDecimal fallback = defaultPhaseMonthDialValue(month, key);
        return raw == null ? fallback : parseDecimal(raw, fallback);
    }

    private boolean monthTransitionAmplifiesPayout(int currentMonth, int nextMonth) {
        if (nextMonth < 1 || currentMonth == nextMonth) {
            return false;
        }
        BigDecimal currentThreshold = monthDialValue(Math.max(1, currentMonth), COMPLIANCE_REVIEW_THRESHOLD_DIAL);
        BigDecimal nextThreshold = monthDialValue(nextMonth, COMPLIANCE_REVIEW_THRESHOLD_DIAL);
        if (currentThreshold == null || nextThreshold == null) {
            throw new IllegalArgumentException("H1_COMPLIANCE_THRESHOLD_UNAVAILABLE");
        }
        if (nextThreshold.compareTo(currentThreshold) > 0) return true;
        for (String key : PHASE_DIAL_KEYS) {
            BigDecimal oldValue = configFacade.activeValue(phaseDialConfigKey(key))
                    .filter(StringUtils::hasText)
                    .map(ignored -> configDecimal(phaseDialConfigKey(key), defaultPhaseMonthDialValue(Math.max(1, currentMonth), key)))
                    .orElseGet(() -> monthDialValue(Math.max(1, currentMonth), key));
            if (amplifiesPhasePayout(key, oldValue, monthDialValue(nextMonth, key))) {
                return true;
            }
        }
        return false;
    }

    private void syncActivePhaseDialsFromMonth(int month) {
        for (String key : PHASE_DIAL_KEYS) {
            writeActivePhaseDial(key, monthDialValue(month, key));
        }
    }

    private BigDecimal normalizePhaseDialValue(String key, String raw) {
        if (COMPLIANCE_REVIEW_THRESHOLD_DIAL.equals(key)) {
            return GrowthRhythmSnapshot.parseComplianceReviewThreshold(raw);
        }
        if ("complianceHoldEnabled".equals(key)) {
            String value = requireText(raw, "Compliance dial value is required").trim().toLowerCase(Locale.ROOT);
            if (Set.of("1", "true", "on", "是").contains(value)) return BigDecimal.ONE;
            if (Set.of("0", "false", "off", "否").contains(value)) return BigDecimal.ZERO;
            throw new IllegalArgumentException("COMPLIANCE_DIAL_INVALID");
        }
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "newUserBonusMultiplier", "inviteRewardMultiplier", "reinvestMultiplier", "questBonusMultiplier" ->
                    bounded(value, BigDecimal.ONE, new BigDecimal("4"));
            case "withdrawPenaltyFeeRate" -> bounded(ratio(value), BigDecimal.ZERO, BigDecimal.ONE);
            case "withdrawCooldownDays" -> {
                if (value.stripTrailingZeros().scale() > 0)
                    throw new IllegalArgumentException("Review days must be a whole number");
                yield wholeDays(value, 0, 90);
            }
            case "binaryDailyCap" -> {
                BigDecimal cap = bounded(value, BigDecimal.ZERO, new BigDecimal("50000"));
                if (cap.signum() == 0) throw new IllegalArgumentException("H1_BINARY_DAILY_CAP_INVALID");
                yield cap;
            }
            default -> throw new IllegalArgumentException("Unsupported H1 phase dial");
        };
    }

    private String booleanDialLabel(String value) {
        return Set.of("1", "true", "on", "是").contains(value.trim().toLowerCase(Locale.ROOT)) ? "是" : "否";
    }

    private boolean amplifiesPhasePayout(String key, BigDecimal oldValue, BigDecimal newValue) {
        return switch (key) {
            case "newUserBonusMultiplier", "inviteRewardMultiplier", "reinvestMultiplier", "binaryDailyCap", "questBonusMultiplier", COMPLIANCE_REVIEW_THRESHOLD_DIAL ->
                    newValue.compareTo(oldValue) > 0;
            case "withdrawCooldownDays", "withdrawPenaltyFeeRate", "complianceHoldEnabled" ->
                    newValue.compareTo(oldValue) < 0;
            default -> false;
        };
    }

    private String normalizeCheckInKey(String key) {
        String normalized = requireText(key, "Check-in key is required");
        if (normalized.toLowerCase(Locale.ROOT).contains("point")) {
            throw new IllegalArgumentException("Points system is sunset");
        }
        return switch (normalized) {
            case "baseRewardNex", "streakBonusNex", "luckyMultiplierMax" -> normalized;
            default -> throw new IllegalArgumentException("Unsupported H5 check-in key");
        };
    }

    private String checkInRewardRuleKey(String key) {
        return switch (key) {
            case "baseRewardNex" -> "baseline";
            case "streakBonusNex" -> "bonus7";
            case "luckyMultiplierMax" -> "luckyMultiplierMax";
            default -> throw new IllegalArgumentException("Unsupported H5 check-in key");
        };
    }

    private BigDecimal currentCheckInValue(String key) {
        return checkInRuleNumber(checkInRewardRuleKey(key));
    }

    private BigDecimal normalizeCheckInValue(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "baseRewardNex" -> positiveWholeReward(value, new BigDecimal("100"));
            case "streakBonusNex" -> positiveWholeReward(value, new BigDecimal("1000"));
            case "luckyMultiplierMax" -> bounded(value, BigDecimal.ONE, new BigDecimal("10"));
            default -> throw new IllegalArgumentException("Unsupported H5 check-in key");
        };
    }

    private String normalizeWithdrawGateKey(String key) {
        String normalized = requireText(key, "Withdraw gate key is required");
        if (normalized.toLowerCase(Locale.ROOT).contains("point")) {
            return "withdrawPointsRatio";
        }
        if ("withdrawPointsRatio".equals(normalized)) {
            throw new IllegalArgumentException("Points withdrawal gate is sunset");
        }
        return switch (normalized) {
            case "minBalanceNex", "holdDays" -> normalized;
            default -> throw new IllegalArgumentException("Unsupported H1 withdraw gate key");
        };
    }

    private String withdrawGateConfigKey(String key) {
        return switch (key) {
            case "minBalanceNex" -> WITHDRAW_MIN_BALANCE_KEY;
            case "holdDays" -> WITHDRAW_HOLD_DAYS_KEY;
            default -> throw new IllegalArgumentException("Unsupported H1 withdraw gate key");
        };
    }

    private String withdrawGateMirrorKey(String key) {
        return switch (key) {
            case "minBalanceNex" -> WITHDRAW_MIN_BALANCE_MIRROR_KEY;
            case "holdDays" -> WITHDRAW_HOLD_DAYS_MIRROR_KEY;
            default -> throw new IllegalArgumentException("Unsupported H1 withdraw gate key");
        };
    }

    private BigDecimal currentWithdrawGateValue(String key) {
        return switch (key) {
            case "minBalanceNex" -> configDecimal(WITHDRAW_MIN_BALANCE_KEY, new BigDecimal("100"));
            case "holdDays" -> configDecimal(WITHDRAW_HOLD_DAYS_KEY, new BigDecimal("7"));
            default -> throw new IllegalArgumentException("Unsupported H1 withdraw gate key");
        };
    }

    private BigDecimal normalizeWithdrawGateValue(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "minBalanceNex" -> bounded(value, BigDecimal.ZERO, new BigDecimal("1000000"));
            case "holdDays" -> wholeDays(value, 0, 365);
            default -> throw new IllegalArgumentException("Unsupported H1 withdraw gate key");
        };
    }

    private boolean loosensWithdrawGate(String key, BigDecimal oldValue, BigDecimal newValue) {
        return switch (key) {
            case "minBalanceNex", "holdDays" -> newValue.compareTo(oldValue) < 0;
            default -> false;
        };
    }

    private String normalizeQuestConfigKey(String raw) {
        String key = requireText(raw, "Quest config key is required")
                .replace("H3.", "")
                .replace("H4.", "")
                .replace("event.", "");
        if (key.startsWith("weekly.mult.")) {
            String phase = key.substring("weekly.mult.".length()).replace(" 当前", "").trim();
            if (!phase.matches("P[1-6]")) {
                throw new IllegalArgumentException("QUEST_WEEKLY_MULT_INVALID");
            }
            return "weekly.mult." + phase;
        }
        if (Set.of("dayOne.windowMs", "dayOne.eligibilityHours", "dayOne.triReward", "weekly.champBonus", "wheel.pool").contains(key)) {
            return key;
        }
        if (key.startsWith("wheel.guard.")) {
            key = "wheel.guards." + key.substring("wheel.guard.".length());
        }
        if (key.startsWith("wheel.guards.")) {
            String guard = key.substring("wheel.guards.".length());
            if (!WHEEL_GUARD_KEYS.contains(guard)) {
                throw new IllegalArgumentException("WHEEL_GUARD_INVALID");
            }
            return key;
        }
        throw new IllegalArgumentException("QUEST_CONFIG_KEY_INVALID");
    }

    private String normalizeQuestValue(String key, String raw) {
        if ("dayOne.windowMs".equals(key)) {
            throw new IllegalArgumentException("H3_DAY_ONE_WINDOW_RETIRED");
        }
        String value = normalizePlainText(raw, key.startsWith("wheel.") ? 300 : 160);
        if ("dayOne.eligibilityHours".equals(key)) {
            int hours;
            try {
                hours = Integer.parseInt(value);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("QUEST_DAY_ONE_ELIGIBILITY_HOURS_INVALID");
            }
            if (hours < 24 || hours > 720) {
                throw new IllegalArgumentException("QUEST_DAY_ONE_ELIGIBILITY_HOURS_INVALID");
            }
            return String.valueOf(hours);
        }
        if ("dayOne.triReward".equals(key)) {
            try {
                return DayOneTriRewardPolicy.normalizePolicy(value);
            } catch (BizException ex) {
                throw new IllegalArgumentException("QUEST_DAY_ONE_TRI_REWARD_INVALID");
            }
        }
        if (key.startsWith("weekly.mult.")) {
            return parseWeeklyPhaseMultiplier(value).toPlainString() + "×";
        }
        if (key.startsWith("wheel.guards.kill")) {
            if (!Set.of("开", "关", "on", "off", "true", "false").contains(value)) {
                throw new IllegalArgumentException("WHEEL_KILL_VALUE_INVALID");
            }
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "on", "true" -> "开";
                case "off", "false" -> "关";
                default -> value;
            };
        }
        return value;
    }

    private String normalizeWheelGuardValue(String key, String raw) {
        if ("cap".equals(key)) {
            throw new IllegalArgumentException("WHEEL_CAP_DERIVED_FROM_TIER_STOCK");
        }
        String value = normalizeQuestValue("wheel.guards." + key, raw);
        if ("budget".equals(key)) {
            BigDecimal budget = wheelBudgetAmount(value);
            if (budget == null) {
                throw new IllegalArgumentException("WHEEL_BUDGET_INVALID");
            }
            return "$" + budget.stripTrailingZeros().toPlainString();
        }
        return value;
    }

    BigDecimal wheelBudgetAmount(String raw) {
        if (raw == null || !WHEEL_BUDGET_VALUE_PATTERN.matcher(raw.trim()).matches()) return null;
        BigDecimal budget = numericToken(raw);
        return budget.signum() > 0 && budget.compareTo(new BigDecimal("1000000000")) <= 0 ? budget : null;
    }

    private String normalizePlainText(String raw, int maxLength) {
        String value = requireText(raw, "value is required");
        if (value.length() > maxLength) {
            throw new IllegalArgumentException("VALUE_TOO_LONG");
        }
        if (value.startsWith("{") || value.startsWith("[")) {
            throw new IllegalArgumentException("MANUAL_JSON_NOT_ALLOWED");
        }
        return value;
    }

    private String questConfig(String normalizedKey) {
        return configFacade.activeValue(questConfigStorageKey(normalizedKey))
                .orElse("");
    }

    private String questConfigStorageKey(String key) {
        if (key.startsWith("weekly.mult.")) {
            return weeklyPhaseMultiplierConfigKey(key.substring("weekly.mult.".length()));
        }
        if (key.startsWith("wheel.guards.")) {
            return WHEEL_PREFIX + "guard." + key.substring("wheel.guards.".length());
        }
        return switch (key) {
            case "dayOne.windowMs" -> QUEST_PREFIX + "day_one.window_ms";
            case "dayOne.eligibilityHours" -> QUEST_PREFIX + "day_one.eligibility_hours";
            case "dayOne.triReward" -> QUEST_PREFIX + "day_one.tri_reward";
            case "weekly.champBonus" -> QUEST_PREFIX + "weekly.champ_bonus";
            case "wheel.pool" -> WHEEL_PREFIX + "pool_signature";
            default -> throw new IllegalArgumentException("QUEST_CONFIG_KEY_INVALID");
        };
    }

    static String weeklyPhaseMultiplierConfigKey(String phase) {
        return QUEST_PREFIX + "weekly.mult." + phase;
    }

    static BigDecimal parseWeeklyPhaseMultiplier(String raw) {
        String value = raw == null ? null : raw.replace("×", "").replace("x", "");
        return bounded(h3Decimal(value, 6), new BigDecimal("0.1"), new BigDecimal("5"));
    }

    private String defaultQuestConfigValue(String key) {
        if (key.startsWith("weekly.mult.")) {
            return switch (key.substring("weekly.mult.".length())) {
                case "P1", "P2" -> "1.0×";
                case "P3" -> "1.1×";
                case "P4" -> "1.2×";
                case "P5" -> "1.3×";
                case "P6" -> "1.5×";
                default -> throw new IllegalArgumentException("QUEST_CONFIG_KEY_INVALID");
            };
        }
        if (key.startsWith("wheel.guards.")) {
            return switch (key.substring("wheel.guards.".length())) {
                case "budget" -> "$2,000";
                case "cap" -> "$500×5 · $20×50 · 券×200";
                case "kill" -> "开";
                default -> throw new IllegalArgumentException("QUEST_CONFIG_KEY_INVALID");
            };
        }
        return switch (key) {
            case "dayOne.windowMs" -> "24h 全额 / 72h 宽限";
            case "dayOne.eligibilityHours" -> "72";
            case "dayOne.triReward" -> "500 / 200 / 0 UVT";
            case "weekly.champBonus" -> "+500 UVT × P3 1.1×";
            case "wheel.pool" -> "8 档 · EV $" + wheelEvUsd().toPlainString() + "/spin";
            default -> throw new IllegalArgumentException("QUEST_CONFIG_KEY_INVALID");
        };
    }

    /** T11-5：`weekly.champBonus` 只是冠军奖励的展示文字，不按文字里的数字判断放大、也不触发发奖。 */
    private boolean amplifiesQuestValue(String key, String oldValue, String newValue) {
        if (key.equals("dayOne.triReward")) {
            return DayOneTriRewardPolicy.increases(oldValue, newValue);
        }
        if (key.startsWith("weekly.mult.")) {
            BigDecimal next = parseWeeklyPhaseMultiplier(newValue);
            try {
                return next.compareTo(parseWeeklyPhaseMultiplier(oldValue)) > 0;
            } catch (IllegalArgumentException invalidPriorValue) {
                return true; // A repair follows the existing approval path for a missing prior value.
            }
        }
        if (key.equals("wheel.pool")) {
            return !oldValue.equals(newValue);
        }
        if (key.contains("reward") || key.equals("dayOne.triReward")) {
            return rewardFlow(newValue).compareTo(rewardFlow(oldValue)) > 0;
        }
        return false;
    }

    private String questAuditAction(String key) {
        if (key.startsWith("wheel.guards.")) {
            return "H4_WHEEL_GUARD_CHANGED";
        }
        if (key.equals("wheel.pool")) {
            return "H4_WHEEL_POOL_CHANGED";
        }
        return "H3_QUEST_CONFIG_CHANGED";
    }

    private String questResourceType(String key) {
        return key.startsWith("wheel.") ? "WHEEL_CONFIG" : "QUEST_CONFIG";
    }

    private String questValueType(String key) {
        return "STRING";
    }

    private String weeklyMultiplier(String phase) {
        return questConfig("weekly.mult." + phase.replace(" 当前", ""));
    }

    private String normalizeEventId(String raw) {
        String id = requireText(raw, "Event id is required");
        boolean exists = questEventRows().stream().anyMatch(row -> id.equals(row.get("id")));
        if (!exists) {
            throw new IllegalArgumentException("EVENT_NOT_FOUND");
        }
        return id;
    }

    private String normalizeNewEventId(String raw) {
        String id = requireText(raw, "EVENT_ID_REQUIRED").trim();
        if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{1,62}")) {
            throw new IllegalArgumentException("EVENT_ID_INVALID");
        }
        return id;
    }

    private String normalizeEventState(String raw) {
        String state = StringUtils.hasText(raw) ? raw.trim().toLowerCase(Locale.ROOT) : "upcoming";
        if (!EVENT_STATES.contains(state)) {
            throw new IllegalArgumentException("EVENT_STATUS_INVALID");
        }
        return state;
    }

    private int eventStatusCode(String state) {
        return switch (state) {
            case "upcoming" -> 0;
            case "ended" -> 2;
            default -> 1;
        };
    }

    private String normalizeEventCondition(String raw) {
        return StringUtils.hasText(raw) ? normalizePlainText(raw, 512) : "";
    }

    private boolean supportsH4EventRules(String eventId) {
        return h4EventRules != null && H4EventRuleService.CODES.contains(eventId);
    }

    boolean lockH4Event() {
        return questEventMapper.isPresent() && "H4_EVENT".equals(questEventMapper.get().lockGrowthMutation("H4_EVENT"));
    }

    private boolean hasEventRule(String eventId, boolean lock) {
        return h4EventRules != null && h4EventRules.find(eventId, lock) != null;
    }

    private Map<String, Object> requireEventForPreview(String eventId) {
        var current = questEventMapper.get().findEventForPreview(eventId);
        if (current == null || !eventId.equals(current.get("eventCode")) || truthy(current.get("deleted"))) {
            throw new IllegalArgumentException("EVENT_NOT_FOUND");
        }
        return current;
    }

    private Map<String, Object> requireEventForMutation(String eventId) {
        var current = questEventMapper.get().lockEventForMutation(eventId);
        if (current == null || !eventId.equals(current.get("eventCode")) || truthy(current.get("deleted"))) {
            throw new IllegalArgumentException("EVENT_NOT_FOUND");
        }
        return current;
    }

    Map<String, String> lockH4LegacyEventState(String eventId, boolean opening) {
        if (!lockH4Event()) throw new BizException(409, "H4_EVENT_MUTEX_UNAVAILABLE");
        boolean hasRule = hasEventRule(eventId, opening);
        var current = questEventMapper.get().lockEventForMutation(eventId);
        boolean exists = current != null && eventId.equals(current.get("eventCode"));
        Map<String, String> state = new TreeMap<>();
        state.put("hasRule", String.valueOf(hasRule));
        state.put("exists", String.valueOf(exists));
        if (exists) {
            current.forEach((field, value) -> state.put(field, String.valueOf(value)));
            if (opening) state.put("localized", h4EventRules.encode(eventLocalizedContent(eventId)));
        }
        return state;
    }

    private boolean legacyEventRewardWindow(String eventId, Map<String, Object> current) {
        return legacyEventCode(eventId) && truthy(current.get("rewardWindow"));
    }

    static boolean legacyEventCode(String eventId) {
        // The same event codes are accepted by AppGrowthEngagementService.reference.
        return eventId.matches("[A-Za-z0-9._:-]{1,64}");
    }

    private String legacyEventAsset(Map<String, Object> current) {
        return ((String) current.get("rewardType")).trim().toUpperCase(Locale.ROOT);
    }

    private BigDecimal legacyEventCashAmount(Map<String, Object> current) {
        return switch (legacyEventAsset(current)) {
            case "UVT", "USDT" -> (BigDecimal) current.get("rewardAmount");
            default -> BigDecimal.ZERO;
        };
    }

    record LegacyEventReward(String name, String type, BigDecimal amount) {}

    LegacyEventReward legacyEventReward(String raw) {
        String value = normalizePlainText(raw, 160);
        String type = eventRewardAsset(value);
        BigDecimal amount = rewardFlow(value);
        if (amount.signum() <= 0) throw new IllegalArgumentException("EVENT_REWARD_INVALID");
        // MySQL exact DECIMAL(18,6) assignments round half away from zero.
        return new LegacyEventReward(value, type, amount.setScale(6, RoundingMode.HALF_UP));
    }

    private String eventRewardAsset(String reward) {
        String value = reward == null ? "" : reward.toUpperCase(Locale.ROOT);
        if (value.matches(".*(?<![A-Z0-9_])NEX(?![A-Z0-9_]).*")) throw new IllegalArgumentException("EVENT_REWARD_ASSET_INVALID");
        boolean nex = value.matches(".*\\bUVT\\b.*");
        boolean usdt = value.matches(".*\\bUSDT\\b.*");
        if (nex == usdt) {
            throw new IllegalArgumentException("EVENT_REWARD_ASSET_INVALID");
        }
        return usdt ? "USDT" : "UVT";
    }

    private boolean updateBusinessEventStatus(String eventId, String status) {
        return questEventMapper.isPresent()
                && questEventMapper.get().updateStatus(eventId, eventStatusCode(status), LocalDateTime.now()) > 0;
    }

    private boolean updateBusinessEventFeatured(String eventId, boolean featured) {
        return questEventMapper.isPresent()
                && questEventMapper.get().updateFeatured(eventId, featured ? "FEATURED" : null, LocalDateTime.now()) > 0;
    }

    private String stringValue(Object raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String value = raw.toString();
        return StringUtils.hasText(value) ? value : fallback;
    }

    private long longValue(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.toString());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private int intValue(Object raw, int fallback) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw == null || !StringUtils.hasText(raw.toString())) {
            return fallback;
        }
        try {
            return new BigDecimal(raw.toString().replace(",", "")).intValue();
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private BigDecimal voucherNumberValue(Object raw) {
        if (raw instanceof BigDecimal value) {
            return value;
        }
        if (raw instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        if (raw == null || !StringUtils.hasText(raw.toString())) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(raw.toString());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private String toJsonString(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON_SERIALIZE_FAILED");
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> castStringList(Object raw) {
        if (raw instanceof List<?> list) {
            return list.stream()
                    .filter(item -> item != null && StringUtils.hasText(item.toString()))
                    .map(Object::toString)
                    .toList();
        }
        return List.of();
    }

    private List<String> parseJsonStringList(Object raw) {
        if (raw == null || !StringUtils.hasText(raw.toString())) {
            return List.of();
        }
        try {
            List<String> values = objectMapper.readValue(raw.toString(), new TypeReference<List<String>>() {
            });
            return values == null ? List.of() : values;
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    private boolean truthy(Object raw) {
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.TRUE.equals(parseBooleanValue(raw == null ? null : raw.toString()));
    }

    private String eventStatus(String eventId) {
        Map<String, Object> row = eventRow(eventId);
        return row.get("state").toString();
    }

    private String eventReward(String eventId) {
        Map<String, Object> row = eventRow(eventId);
        return row.get("reward").toString();
    }

    private boolean eventFeatured(String eventId) {
        Map<String, Object> row = eventRow(eventId);
        return truthy(row.get("featured"));
    }

    private Map<String, Object> eventRow(String eventId) {
        return questEventRows().stream()
                .filter(event -> eventId.equals(event.get("id")))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("EVENT_NOT_FOUND"));
    }

    private BigDecimal configDecimal(String key, BigDecimal fallback) {
        return configFacade.activeValue(key)
                .flatMap(value -> Optional.ofNullable(parseDecimal(value, fallback)))
                .orElse(BigDecimal.ZERO);
    }

    private List<String> sunsetExclusions(Map<String, String> config) {
        Optional<String> raw = Optional.ofNullable(config.get(SUNSET_EXCLUSIONS_KEY)).filter(StringUtils::hasText);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String item : raw.get().split("[,;，；\\r\\n]+")) {
            if (StringUtils.hasText(item)) {
                String trimmed = item.trim();
                if (!values.contains(trimmed)) {
                    values.add(trimmed);
                }
            }
        }
        return values;
    }

    private static BigDecimal parseDecimal(String raw) {
        return parseDecimal(raw, null);
    }

    private static BigDecimal parseDecimal(String raw, BigDecimal fallback) {
        if (!StringUtils.hasText(raw)) {
            if (fallback != null) {
                return BigDecimal.ZERO;
            }
            throw new IllegalArgumentException("Numeric value is required");
        }
        try {
            return new BigDecimal(raw.trim().replace("%", "").replace(",", ""));
        } catch (NumberFormatException ex) {
            if (fallback != null) {
                return BigDecimal.ZERO;
            }
            throw new IllegalArgumentException("Numeric value is invalid", ex);
        }
    }

    private BigDecimal ratio(BigDecimal raw) {
        return raw.compareTo(BigDecimal.ONE) > 0
                ? raw.divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP)
                : raw;
    }

    private static BigDecimal bounded(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException("Numeric value is out of range");
        }
        return value.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    /** App check-in payout parses baseline/bonus7 with Integer.parseInt; reject non-positive/fractional values instead of rounding. */
    private BigDecimal positiveWholeReward(BigDecimal value, BigDecimal max) {
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.signum() <= 0 || normalized.scale() > 0 || normalized.compareTo(max) > 0) {
            throw new IllegalArgumentException("CHECKIN_REWARD_POSITIVE_INTEGER_REQUIRED");
        }
        return normalized;
    }

    private BigDecimal wholeDays(BigDecimal value, int min, int max) {
        BigDecimal whole = value.setScale(0, RoundingMode.DOWN);
        if (whole.compareTo(BigDecimal.valueOf(min)) < 0
                || whole.compareTo(BigDecimal.valueOf(max)) > 0) {
            throw new IllegalArgumentException("Days value is out of range");
        }
        return whole;
    }

    /** H3 task lists are the page's source of truth; an SQL fault must not masquerade as zero tasks. */
    private List<Map<String, Object>> requiredMissionRows(String missionType) {
        if (questEventMapper.isEmpty()) {
            throw new BizException(503, "H3_TASK_PROJECTION_UNAVAILABLE");
        }
        try {
            List<Map<String, Object>> rows = questEventMapper.get().missionRows(missionType);
            if (rows == null) {
                throw new BizException(503, "H3_TASK_PROJECTION_UNAVAILABLE");
            }
            return rows;
        } catch (BizException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new BizException(503, "H3_TASK_PROJECTION_UNAVAILABLE");
        }
    }

    private long growthCount(Function<GrowthQuestEventMapper, Long> reader) {
        if (questEventMapper.isEmpty()) return 0L;
        try {
            Long count = reader.apply(questEventMapper.get());
            return count == null ? 0L : Math.max(0L, count);
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    private Map<String, Object> localizedContent() {
        Optional<String> raw = configFacade.activeValue(LOCALIZED_CONTENT_KEY).filter(StringUtils::hasText);
        if (raw.isEmpty()) return Map.of();
        try {
            Map<String, Object> parsed = objectMapper.readValue(raw.get(), new TypeReference<LinkedHashMap<String, Object>>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException ex) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> localizedBranch(Map<String, Object> root, String key) {
        Object value = root.get(key);
        if (value instanceof Map<?, ?> map) return new LinkedHashMap<>((Map<String, Object>) map);
        return new LinkedHashMap<>();
    }

    private static List<String> eventPublicationFields(Object targetType, Object rewardType, Object rewardAmount,
            Map<String, Object> rule) {
        String kind = String.valueOf(rule == null ? targetType : rule.get("kind")).toLowerCase(Locale.ROOT);
        String asset = Objects.toString(rewardType, "").toUpperCase(Locale.ROOT);
        return H4EventRuleService.publicationFields(kind, rule != null, asset, rewardAmount);
    }

    private ApiResult<Map<String, Object>> eventPublicationContent(String eventCode, boolean approved, List<String> fields) {
        var localized = h4EventRules == null
                ? H4EventRuleService.localizedGaps(eventLocalizedContent(eventCode), List.of("en"), fields)
                : approved ? h4EventRules.savedLocalizedContent(eventCode, fields) : h4EventRules.checkLocalizedContent(eventCode, fields);
        if (localized.complete()) return null;
        return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "EVENT_LOCALIZED_CONTENT_INCOMPLETE",
                eventPublicationDetails(eventCode, localized));
    }

    Map<String, Object> eventPublicationDetails(String eventCode, H4EventRuleService.LocalizedReadiness localized) {
        var details = row("missing", localized.missing().stream()
                .map(gap -> row("eventCode", eventCode, "field", gap.field(), "locale", gap.locale())).toList());
        if (!localized.incomplete().isEmpty()) {
            details.put("incomplete", localized.incomplete().stream()
                    .map(gap -> row("eventCode", eventCode, "field", gap.field(), "locale", gap.locale())).toList());
        }
        return details;
    }

    Map<String, Object> eventLocalizedContent(String eventCode) {
        return localizedBranch(localizedBranch(localizedContent(), "event"), eventCode);
    }

    H4EventRuleService.LocalizedReadiness saveEventPublicationCopy(
            String eventCode, String operator, Map<String, Object> operation) {
        // The caller holds the H4 mutex and event row lock. H3 shares the localized config row.
        var rule = h4EventRules == null ? null : h4EventRules.find(eventCode, false);
        var current = requireEventForMutation(eventCode);
        var fields = eventPublicationFields(current.get("targetType"), current.get("rewardType"), current.get("rewardAmount"), rule);
        var mapper = questEventMapper.orElseThrow();
        mapper.ensureH3ConfigMutex();
        if (!"H3_CONFIG".equals(mapper.lockH3ConfigMutex())) throw new BizException(409, "H3_CONFIG_LOCK_UNAVAILABLE");
        var root = lockLocalizedContent();
        var event = localizedBranch(localizedBranch(root, "event"), eventCode);
        var required = h4EventRules == null ? List.of("en") : h4EventRules.operatingLanguages();
        var readiness = H4EventRuleService.localizedGaps(event, required, fields);
        if (!readiness.complete()) return readiness;
        var english = localizedBranch(event, "en");
        for (String locale : List.of("zh", "vi")) {
            if (required.contains(locale)) continue;
            var translation = localizedBranch(event, locale);
            if (fields.stream().anyMatch(field -> H4EventRuleService.hasCopy(translation.get(field)))) continue;
            for (String field : fields) {
                String expected = Objects.toString(translation.get(field), null);
                writeDerivedEventCell(root, eventCode, field, locale, (String) english.get(field), expected, operator, operation);
            }
        }
        return H4EventRuleService.localizedGaps(localizedBranch(localizedBranch(root, "event"), eventCode), required, fields);
    }

    private Map<String, Object> lockLocalizedContent() {
        try {
            return objectMapper.readValue(configFacade.activeValueForUpdate(LOCALIZED_CONTENT_KEY).orElse("{}"),
                    new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (JsonProcessingException ex) {
            throw new BizException(503, "EVENT_RULE_INVALID");
        }
    }

    private record LocalizedCell(String entity, String code, String field, String locale, String key) {}

    private ApiResult<Map<String, Object>> updateLocalizedContent(
            String entity, String code, String field, String locale,
            String configKey, String idempotencyKey, GrowthConfigUpdateRequest request,
            boolean allowBaseClear) {
        boolean eventCopy = "event".equals(entity);
        String value;
        try {
            boolean blank = request.value() != null && (eventCopy
                    ? AuthoringWhitespace.isBlank(request.value()) : request.value().isBlank());
            if (eventCopy && blank && !InterfaceLanguages.isAdditional(locale) && !allowBaseClear) {
                return validation("value is required");
            }
            value = blank && (InterfaceLanguages.isAdditional(locale) || allowBaseClear)
                    ? "" : normalizePlainText(request.value(), 512);
        } catch (IllegalArgumentException ex) {
            return validation(ex.getMessage());
        }
        var cell = new LocalizedCell(entity, code, field, locale, configKey);
        var root = eventCopy ? lockLocalizedContent() : new LinkedHashMap<>(localizedContent());
        var operation = Map.<String, Object>of("reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim());
        var previousEvent = eventCopy ? localizedBranch(localizedBranch(root, "event"), code) : Map.<String, Object>of();
        String expectedValue = request.expectedValue();
        Predicate<String> expected = eventCopy
                ? previous -> "__MISSING__".equals(expectedValue) ? AuthoringWhitespace.isBlank(previous)
                        : expectedValue != null && expectedValue.equals(previous)
                : previous -> expectedTextMatches(expectedValue, previous);
        String failure = writeLocalizedCell(root, cell, value, expected, request.operator(), operation);
        if (eventCopy && "CONTENT_LOCALE_STALE".equals(failure)) return ApiResult.fail(409, failure);
        if (failure != null) return validation(failure);
        if (eventCopy && "en".equals(locale)) {
            followEventEnglish(root, previousEvent, cell, value, request.operator(), operation);
        }
        if (eventCopy && allowBaseClear && value.isEmpty() && List.of("zh", "vi").contains(locale)) {
            clearEventCopyGroup(root, cell, request.operator(), operation);
        }
        Map<String, Object> response = "event".equals(entity)
                ? questEventOverview().getData() : questTasks().getData();
        response.put("updated", Map.of("key", configKey, "locale", locale, "field", field));
        return ApiResult.ok(response);
    }

    private void followEventEnglish(Map<String, Object> root, Map<String, Object> previousEvent,
            LocalizedCell englishCell, String value, String operator, Map<String, Object> operation) {
        var english = localizedBranch(previousEvent, "en");
        var follow = new LinkedHashMap<>(operation);
        follow.put("copyAction", "FOLLOW_ENGLISH");
        follow.put("sourceLocale", "en");
        for (String locale : List.of("zh", "vi")) {
            var translation = localizedBranch(previousEvent, locale);
            String field = englishCell.field();
            String previous = Objects.toString(translation.get(field), "");
            if (AuthoringWhitespace.isBlank(previous) || previous.equals(value) || !isEnglishCopy(english, translation)) continue;
            writeDerivedEventCell(root, englishCell.code(), field, locale, value, previous, operator, follow);
        }
    }

    private void clearEventCopyGroup(Map<String, Object> root, LocalizedCell cleared,
            String operator, Map<String, Object> operation) {
        var event = localizedBranch(localizedBranch(root, "event"), cleared.code());
        var translation = localizedBranch(event, cleared.locale());
        if (!isEnglishCopy(localizedBranch(event, "en"), translation)) return;
        var clear = new LinkedHashMap<>(operation);
        clear.put("copyAction", "CLEAR_DRAFT_COPY");
        for (String field : H4EventRuleService.REQUIRED_EVENT_FIELDS) {
            if (translation.containsKey(field)) {
                writeDerivedEventCell(root, cleared.code(), field, cleared.locale(), "",
                        Objects.toString(translation.get(field), null), operator, clear);
            }
        }
    }

    private static boolean isEnglishCopy(Map<String, Object> english, Map<String, Object> translation) {
        return H4EventRuleService.REQUIRED_EVENT_FIELDS.stream().allMatch(field -> {
            String copy = AuthoringWhitespace.trim(Objects.toString(translation.get(field), ""));
            return copy.isEmpty() || copy.equals(AuthoringWhitespace.trim(Objects.toString(english.get(field), "")));
        });
    }

    private void writeDerivedEventCell(Map<String, Object> root, String code, String field, String locale,
            String value, String expected, String operator, Map<String, Object> operation) {
        var cell = new LocalizedCell("event", code, field, locale, "content.event." + code + "." + field + "." + locale);
        String failure = writeLocalizedCell(root, cell, value, previous -> Objects.equals(expected, previous), operator, operation);
        if (failure != null) throw new BizException(422, failure);
    }

    private String writeLocalizedCell(Map<String, Object> root, LocalizedCell cell, String value,
            Predicate<String> expected, String operator, Map<String, Object> operation) {
        var entities = localizedBranch(root, cell.entity());
        var item = localizedBranch(entities, cell.code());
        var languages = localizedBranch(item, cell.locale());
        String oldValue = "event".equals(cell.entity())
                ? Objects.toString(languages.get(cell.field()), null)
                : String.valueOf(languages.getOrDefault(cell.field(), ""));
        if (!expected.test(oldValue)) return "CONTENT_LOCALE_STALE";
        if (value.isEmpty() ? !languages.containsKey(cell.field()) : value.equals(oldValue)) return "CONTENT_LOCALE_NO_CHANGE";
        if (value.isEmpty()) languages.remove(cell.field()); else languages.put(cell.field(), value);
        if (languages.isEmpty()) item.remove(cell.locale()); else item.put(cell.locale(), languages);
        entities.put(cell.code(), item);
        root.put(cell.entity(), entities);
        writeJsonConfig(LOCALIZED_CONTENT_KEY, root, "H3/H4 operator-authored localized content", "growth");
        var detail = row("key", cell.key(), "locale", cell.locale(), "field", cell.field());
        detail.putAll(operation);
        audit("H3_H4_LOCALIZED_CONTENT_CHANGED", "GROWTH_CONTENT", cell.entity() + ":" + cell.code(), operator, detail);
        return null;
    }

    private BigDecimal percent(BigDecimal ratio) {
        return ratio.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private Boolean parseBooleanValue(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "on", "enabled", "active" -> true;
            case "false", "0", "no", "off", "disabled", "inactive" -> false;
            default -> null;
        };
    }

    private String normalizeCheckInRuleKey(String key) {
        String normalized = requireText(key, "Check-in rule key is required");
        return switch (normalized) {
            case "baseRewardNex", "baseline" -> "baseline";
            case "streakBonusNex", "bonus7" -> "bonus7";
            case "lucky15Pct", "p15" -> "p15";
            case "lucky2Pct", "p2" -> "p2";
            case "interval", "brokenHours", "broken", "reviveCards", "saver", "revive" -> throw new BizException(
                    OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
            default -> throw new IllegalArgumentException("Unsupported H5 check-in rule");
        };
    }

    private String checkInRuleValueType(String key) {
        return "saver".equals(key) ? "STRING" : "NUMBER";
    }

    private boolean checkInRuleHot(String key) {
        return Set.of("p15", "p2", "luckyMultiplierMax").contains(key);
    }

    private int checkInRuleSortOrder(String key) {
        return switch (key) {
            case "baseline" -> 10;
            case "bonus7" -> 20;
            case "luckyMultiplierMax" -> 25;
            case "p15" -> 30;
            case "p2" -> 40;
            case "broken" -> 50;
            case "saver" -> 60;
            default -> 100;
        };
    }

    private BigDecimal currentCheckInRuleNumber(String key) {
        return checkInRuleNumber(key);
    }

    private BigDecimal checkInRuleNumber(String key) {
        if (questEventMapper.isEmpty()) {
            return BigDecimal.ZERO;
        }
        String value;
        try {
            value = questEventMapper.get().checkInRuleValue(key);
        } catch (RuntimeException ex) {
            return BigDecimal.ZERO;
        }
        if (!StringUtils.hasText(value)) {
            return BigDecimal.ZERO;
        }
        return parseDecimal(value, BigDecimal.ZERO);
    }

    private BigDecimal normalizeCheckInRuleNumber(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "baseline", "bonus7" -> positiveWholeReward(value, new BigDecimal("100000"));
            case "p15", "p2" -> bounded(value, BigDecimal.ZERO, new BigDecimal("100"));
            case "broken" -> wholeDays(value, 1, 720);
            default -> throw new IllegalArgumentException("Unsupported H5 numeric check-in rule");
        };
    }

    private BigDecimal luckyProbabilitySum(String key, BigDecimal newValue) {
        BigDecimal lucky15 = "p15".equals(key)
                ? newValue
                : currentCheckInRuleNumber("p15");
        BigDecimal lucky2 = "p2".equals(key)
                ? newValue
                : currentCheckInRuleNumber("p2");
        return lucky15.add(lucky2);
    }

    private boolean amplifiesCheckInRule(String key, BigDecimal oldValue, BigDecimal newValue) {
        return switch (key) {
            case "baseline", "bonus7", "p15", "p2" -> newValue.compareTo(oldValue) > 0;
            case "broken" -> newValue.compareTo(oldValue) < 0;
            default -> false;
        };
    }

    private BigDecimal rewardFlow(String reward) {
        if (!StringUtils.hasText(reward)) {
            return BigDecimal.ZERO;
        }
        Matcher matcher = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(reward.replace(",", ""));
        return matcher.find() ? new BigDecimal(matcher.group(1)) : BigDecimal.ZERO;
    }

    private BigDecimal numericToken(String value) {
        if (!StringUtils.hasText(value)) {
            return BigDecimal.ZERO;
        }
        Matcher matcher = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(value.replace(",", ""));
        return matcher.find() ? new BigDecimal(matcher.group(1)) : BigDecimal.ZERO;
    }

    private BigDecimal parseMoney(String value) {
        return numericToken(value.replace("$", ""));
    }

    private BigDecimal trialChargeAmount() {
        return parseMoney(trialParamCurrentValue("trialPriceUSD", "1299"));
    }

    private Long userIdFromToken(String token) {
        if (!StringUtils.hasText(token)) {
            return 0L;
        }
        String digits = token.replaceAll("\\D+", "");
        if (!StringUtils.hasText(digits)) {
            return 0L;
        }
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private String normalizeEarnMilestoneKey(String key) {
        return requireText(key, "Earn milestone key is required");
    }

    private Optional<Map<String, Object>> indexedBusinessRow(List<Map<String, Object>> rows, int id) {
        return rows.stream()
                .filter(row -> row.get("id") != null)
                .filter(row -> String.valueOf(id).equals(String.valueOf(row.get("id"))))
                .findFirst();
    }

    private Optional<Map<String, Object>> earnMilestoneRow(List<Map<String, Object>> rows, String key) {
        return rows.stream()
                .filter(row -> key.equals(String.valueOf(row.get("key"))))
                .findFirst();
    }

    private BigDecimal earnMilestoneThreshold(Map<String, Object> row) {
        return rowDecimal(row, "threshold");
    }

    private BigDecimal earnMilestoneReward(Map<String, Object> row) {
        return rowDecimal(row, "nex");
    }

    private boolean earnMilestonesRemainOrdered(List<Map<String, Object>> rows, String targetKey, BigDecimal targetThreshold) {
        BigDecimal previous = null;
        for (Map<String, Object> row : rows) {
            String key = String.valueOf(row.get("key"));
            BigDecimal threshold = key.equals(targetKey) ? targetThreshold : earnMilestoneThreshold(row);
            if (previous != null && threshold.compareTo(previous) <= 0) {
                return false;
            }
            previous = threshold;
        }
        return true;
    }

    // Approval calls this after taking the same mutex as the H5 update command.
    private void validateEarnMilestoneCreation(GrowthQuestEventMapper mapper, GrowthEarnMilestoneCreateRequest request) {
        String key = request.milestoneKey();
        if (mapper.countReservedEarnMilestoneKey(key) > 0) {
            throw new BizException(409, "EARN_MILESTONE_KEY_ALREADY_EXISTS");
        }
        var rows = new ArrayList<>(mapper.earnMilestones());
        rows.add(Map.of("key", key, "sortOrder", request.sortOrder(), "threshold", request.thresholdUsd()));
        rows.sort(Comparator.comparingInt((Map<String, Object> row) -> rowDecimal(row, "sortOrder").intValueExact())
                .thenComparing(this::earnMilestoneThreshold));
        if (!earnMilestonesRemainOrdered(rows, key, request.thresholdUsd())) {
            throw new BizException(422, "EARN_MILESTONE_THRESHOLD_ORDER_INVALID");
        }
    }

    private BigDecimal rowDecimal(Map<String, Object> row, String field) {
        Object value = row.get(field);
        if (value instanceof BigDecimal decimal) {
            return decimal.stripTrailingZeros();
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).stripTrailingZeros();
        }
        if (value != null && StringUtils.hasText(value.toString())) {
            return parseDecimal(value.toString()).stripTrailingZeros();
        }
        return BigDecimal.ZERO;
    }

    private String formatSignedNex(BigDecimal value) {
        return "+" + value.stripTrailingZeros().toPlainString() + " UVT";
    }

    private String formatPercentNumber(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString() + "%";
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private void audit(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(AdminActorResolver.resolve(
                        StringUtils.hasText(operator) ? operator.trim() : "system"))
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put(pairs[i].toString(), pairs[i + 1]);
        }
        return row;
    }

    @Override
    public String domain() {
        return "H";
    }

    @Override
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        String operator = ctx.operator();
        String reason = ctx.reason();
        String idem = ctx.idempotencyKey();
        switch (cmd.op()) {
            case H7VoucherDisposition.DELETE, H7VoucherDisposition.REVOKE_AVAILABLE -> {
                return replayVoucherDisposition(cmd, ctx);
            }
            case "h3_weekly_region_policy" -> {
                if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
                if (weeklyRegionPolicies == null || weeklySnapshots == null) {
                    return ApiResult.fail(503, "WEEKLY_REGION_POLICY_UNAVAILABLE");
                }
                ApiResult<Map<String, Object>> guard = requireCommand(idem, reason);
                if (guard != null) return guard;
                var proposal = weeklyRegionPolicies.proposal(p);
                var before = weeklyRegionPolicies.read();
                var candidate = weeklyRegionPolicies.candidate(proposal, before);
                // A2 owns the outer transaction. Core holds H3_CONFIG and never locks user rows here.
                weeklySnapshots.beforeRegionPolicyChange(WeeklyRegionPolicyService.zones(candidate.mappings()));
                var after = weeklyRegionPolicies.publish(proposal);
                audit("growth.weekly_region_policy_published", "H3_WEEKLY_REGION_POLICY", WeeklyRegionPolicyService.TARGET,
                        operator, row("before", before, "after", after, "reason", reason, "idempotencyKey", idem));
                return ApiResult.ok(after);
            }
            case "promotion_reward_correction" -> {
                if(promotionAdmin==null)return ApiResult.fail(503,"PROMOTION_GOVERNANCE_UNAVAILABLE");
                return promotionAdmin.approveCorrection(p,ctx);
            }
            case "h1_phase_dial" -> {
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(null, str(p, "value"), reason, operator);
                Integer month = intVal(p, "month");
                return updatePhaseMonthDial(idem, month == null ? 0 : month, str(p, "dialKey"), req);
            }
            case "h1_phase_control" -> {
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(null, str(p, "value"), reason, operator);
                return updatePhaseControl(idem, str(p, "controlKey"), req);
            }
            case "h1_phase_override" -> {
                // updatePhaseOverride 内部用 parseBooleanValue(request.value()) 解析布尔,disabled 以字符串放入 value
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(null, String.valueOf(boolVal(p, "disabled")), reason, operator);
                return updatePhaseOverride(idem, str(p, "overrideId"), req);
            }
            case "h2_trial_cancel" -> {
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(null, null, reason, operator);
                return cancelTrialSession(idem, str(p, "sid"), req);
            }
            case "h2_trial_charge" -> {
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(null, null, reason, operator);
                return chargeTrialSession(idem, str(p, "sid"), req);
            }
            case "h5_checkin_rule" -> {
                GrowthConfigUpdateRequest req = new GrowthConfigUpdateRequest(
                        null, str(p, "value"), reason, operator, str(p, "expectedValue"));
                return updateCheckInRule(idem, str(p, "ruleKey"), req);
            }
            case "h8_referral_settlement", "h8_referral_settlement_user" -> {
                boolean targeted = "h8_referral_settlement_user".equals(cmd.op());
                Long invitedUserId = targeted ? referralSettlementUserId(p) : null;
                if (targeted && invitedUserId == null) {
                    return ApiResult.fail(422, "REFERRAL_REWARD_INVITED_USER_INVALID");
                }
                if (referralRewardService.isEmpty()) {
                    return ApiResult.fail(503, "H8_REFERRAL_REWARD_SERVICE_UNAVAILABLE");
                }
                Integer requestedLimit = intVal(p, "limit");
                int limit = requestedLimit == null ? 20 : requestedLimit;
                ReferralSettlementRunRequest request = new ReferralSettlementRunRequest(
                                limit,
                                reason,
                                operator,
                                longVal(p, "expectedH8Version"),
                                intVal(p, "expectedRhythmMonth"),
                                str(p, "rewardSnapshotHash"));
                return ApiResult.ok(targeted
                        ? referralRewardService.get().runSettlementForUser(idem, invitedUserId, request)
                        : referralRewardService.get().runSettlements(idem, request));
            }
            default -> {
                return ApiResult.fail(422, "UNKNOWN_REPLAY_OP:" + cmd.op());
            }
        }
    }

    public ApiResult<WeeklyRegionPolicyService.View> weeklyRegionPolicy() {
        if (weeklyRegionPolicies == null) return ApiResult.fail(503, "WEEKLY_REGION_POLICY_UNAVAILABLE");
        return ApiResult.ok(weeklyRegionPolicies.overview());
    }

    /** 从 replay params 取字符串,null 安全。 */
    private static String str(Map<String, Object> params, String key) {
        Object v = params.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    /** 从 replay params 取 Boolean,null 安全。 */
    private static Boolean boolVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

    /** 从 replay params 取 Integer,null 安全(缺失返回 null,由 DTO 默认逻辑兜底)。 */
    private static Integer intVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long referralSettlementUserId(Map<String, Object> params) {
        String raw = str(params, "invitedUserId");
        if (raw == null || !raw.matches("[1-9]\\d{0,15}")) return null;
        long value = Long.parseLong(raw);
        return value <= 9_007_199_254_740_991L ? value : null;
    }

    /** 从 replay params 取 Long；非法或缺失均返回 null，由业务快照 CAS fail-closed。 */
    private static Long longVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

}
