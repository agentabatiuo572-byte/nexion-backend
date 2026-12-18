package ffdd.opsconsole.team.application;

import ffdd.opsconsole.growth.facade.VoucherGrantFacade;


import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.domain.AuditReplayable;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.V8PromotionSnapshot;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.VRankBenefits;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.domain.TeamCommissionRepository.RankOverview;
import ffdd.opsconsole.team.domain.LeaderboardComputePoints;
import ffdd.opsconsole.team.domain.TeamFulfillmentQueueRepository;
import ffdd.opsconsole.team.domain.TeamFulfillmentQueueRow;
import ffdd.opsconsole.team.domain.VRankConfigRow;
import ffdd.opsconsole.team.domain.VRankEvaluationSnapshot;
import ffdd.opsconsole.team.domain.VRankPromotionContext;
import ffdd.opsconsole.team.dto.TeamCommissionConfigUpdateRequest;
import ffdd.opsconsole.team.dto.AmbassadorPolicyUpdateRequest;
import ffdd.opsconsole.team.dto.F5CommissionReissueRequest;
import ffdd.opsconsole.team.dto.F5CommissionReverseRequest;
import ffdd.opsconsole.team.dto.F5CommissionSuspensionRequest;
import ffdd.opsconsole.team.dto.VRankOverrideRequest;
import ffdd.opsconsole.team.dto.VRankPromotionLogQuery;
import ffdd.opsconsole.team.dto.VRankRewardPayoutActionRequest;
import ffdd.opsconsole.team.dto.VRankRewardRequest;
import ffdd.opsconsole.team.dto.VRankPolicyChangeRequest;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.util.ArrayList;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

@ApplicationService
@RequiredArgsConstructor
@Slf4j
public class OpsTeamService implements AuditReplayable {
    private static final String COMMISSION_COOLING_DAYS_KEY = "commission/cooling-days";
    private static final int DEFAULT_COMMISSION_COOLING_DAYS = 30;
    private static final Set<String> ACTIVE_KEYS = Set.of(
            "directRoyaltyPct",
            "networkRoyaltyPct",
            "binaryPairRatePct",
            "maxCombinedOutflowPct",
            "minPayoutUsdt",
            "rankWindowDays",
            "hardwareQuotaPerRank");
    private static final String AUTO_SETTLE_UI_KEY = "F.binary.autoSettle";
    private static final String PLATFORM_CAP_PCT_UI_KEY = "F.binary.platformCapPct";
    /**
     * updateConfig/updateUiConfig key→权限码(service 层二次精确校验,防跨域越权)。
     * 涵盖 ACTIVE_KEYS(数值政策) + UI keys(F.* 配置面、动态 key 由 {@link #resolvePermissionCode} 前缀兜底)。
     * F.commission.{id}.status 不在此映射:所需权限取决于状态转换,由 updateCommissionEventStatus 按 from/to 精确判定。
     */
    private static final Map<String, String> CONFIG_KEY_PERMISSION = Map.ofEntries(
            Map.entry("directRoyaltyPct", "network_f2_royalty_rate"),
            Map.entry("networkRoyaltyPct", "network_f2_royalty_rate"),
            Map.entry("binaryPairRatePct", "network_f2_royalty_rate"),
            Map.entry("maxCombinedOutflowPct", "network_f2_royalty_rate"),
            Map.entry("minPayoutUsdt", "network_f2_royalty_rate"),
            Map.entry("rankWindowDays", "network_f2_write"),
            Map.entry("hardwareQuotaPerRank", "network_f2_write"),
            Map.entry("promo", "network_f2_policy_amplify"),
            Map.entry("peer", "network_f2_policy_amplify"),
            Map.entry("clampMin", "network_f2_policy_amplify"),
            Map.entry("clampMax", "network_f2_policy_amplify"),
            Map.entry("cool", "network_f2_write"),
            Map.entry("min", "network_f2_write"),
            Map.entry("depth", "network_f2_write"),
            Map.entry("nexcap", "network_f2_write"),
            Map.entry("backfill", "network_f2_write"),
            Map.entry("binary-rate", "network_f3_match_rate"),
            Map.entry("pool-ratio", "network_f4_pool_fund"),
            Map.entry("binary-threshold", "network_f3_write"),
            // F1 V-Rank 不降级开关:HIGH 权限点 network_f1_permanent_protection(EF.sql:44 注册,02-role-permission-seed:7 全量授权 SUPER_ADMIN)。
            // controller @PreAuthorize 仅负责允许 F1-F5 writer 进入共享端点,service 层按 key 精确校验 F1 专属权限,防越权。
            Map.entry("F.vrank.permanent", "network_f1_permanent_protection"),
            Map.entry("F.vrank.leadership.unlockRank", "network_f1_write"),
            Map.entry("F.vrank.leadership.topN", "network_f1_write"),
            Map.entry("F.vrank.titles", "network_f1_write"),
            Map.entry("F.prize.name", "network_f1_write"),
            // F 域 UI keys 精确权限映射(A1 批1a 修复4):静态 key 直查;F.unilevel.L{n}/F.commission.{id} 动态 key 走 resolvePermissionCode 前缀。
            // F2 版税费率类:promo 周倍率/peer 平级比例/unilevel 版税费率 → royalty_rate(HIGH)。
            Map.entry("F.promo.weekMultiplier", "network_f2_royalty_rate"),
            Map.entry("F.peer.rate", "network_f2_royalty_rate"),
            Map.entry("F.influence.clampMin", "network_f2_policy_amplify"),
            Map.entry("F.influence.clampMax", "network_f2_policy_amplify"),
            Map.entry("F.cooldown", "network_f2_policy_amplify"),
            Map.entry("F.partner.tiers", "network_f2_policy_amplify"),
            Map.entry("F.royalty.minPayout", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.depthGate", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.depthGateRank", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.nexCap", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.backfill", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.depth", "network_f2_policy_amplify"),
            Map.entry("F.unilevel.mergeExitMaxPct", "network_f2_policy_amplify"),
            Map.entry("F.sunset.exclusions", "network_f2_policy_amplify"),
            // F3 双轨类:matchRate 阈值类放大 → match_rate(HIGH);threshold/spillover/settlePeriod 等走 write。
            Map.entry("F.binary.matchRate", "network_f3_match_rate"),
            Map.entry("F.binary.threshold", "network_f3_match_rate"),
            Map.entry("F.binary.paused", "network_f3_engine_pause"),
            Map.entry(AUTO_SETTLE_UI_KEY, "network_f3_engine_pause"),
            Map.entry(PLATFORM_CAP_PCT_UI_KEY, "network_f3_match_rate"),
            // F4 领导池资金类 → pool_fund(HIGH)。
            Map.entry("F.pool.ratio", "network_f4_pool_fund"),
            Map.entry("F.pool.top1MaxPct", "network_f4_pool_fund"),
            Map.entry("F.pool.top5MaxPct", "network_f4_pool_fund"),
            Map.entry("F.pool.periodPrize", "network_f4_pool_fund"),
            Map.entry("F.pool.monthlyCap", "network_f4_write"),
            Map.entry("F.pool.settleCron", "network_f4_write"),
            Map.entry("F.pool.unlockVRank", "network_f4_write"),
            // F4 · A1 批2b 修复1:F4 主流程按钮 key 对齐白名单 + 权限码。
            // 配额常规写 → f4_write;票权 F.pool.votes.V{n} → f4_pool_fund;大使审批 → f4_ambassador_approve(HIGH);榜单控制 → f4_leaderboard_control(HIGH)。
            Map.entry("F.quota.proUnlock", "network_f4_write"),
            Map.entry("F.quota.rackUnlock", "network_f4_write"),
            Map.entry("F.quota.monthlyStock", "network_f4_write"),
            Map.entry("F.leaderboard.poolUsd", "network_f4_pool_fund"),
            Map.entry("F.leaderboard.minUsd", "network_f4_write"),
            Map.entry("F.leaderboard.minComputePoints", "network_f4_write"),
            Map.entry("F.leaderboard.period.status", "network_f4_leaderboard_control"));

    /**
     * 动态 key 前缀→权限码兜底(A1 批1a 修复4):CONFIG_KEY_PERMISSION 静态 Map 无法覆盖 F.unilevel.L{n}/F.commission.{id}
     * 等动态片段,故按前缀校验。未匹配返回 null(controller @PreAuthorize 已兜底)。
     */
    private String resolvePermissionCode(String key) {
        if (key == null) {
            return null;
        }
        String exact = CONFIG_KEY_PERMISSION.get(key);
        if (exact != null) {
            return exact;
        }
        // F.unilevel.L{n} / F.unilevel.nex.L{n}(版税费率,放大佣金流出)→ royalty_rate
        if (key.matches("^F\\.unilevel\\.(?:nex\\.)?L[1-7]$")) {
            return "network_f2_royalty_rate";
        }
        if (key.matches("^F\\.unilevel\\.L[1-7]\\.paused$")) {
            return "network_f2_policy_amplify";
        }
        if (key.matches("^F\\.fulfillment\\.V[1-8]\\.queue\\.status$")) {
            return "network_f1_write";
        }
        // F.binary.*(默认 match_rate;threshold/matchRate 已在静态表精确映射,其余 binary 字段保守要求 match_rate 防越权)
        if (key.startsWith("F.binary.")) {
            return "network_f3_match_rate";
        }
        // F.pool.* → pool_fund(产品 2026-11-19:票权 F.pool.votes.V{n} 与资金权限统一走 pool_fund)
        if (key.startsWith("F.pool.")) {
            return "network_f4_pool_fund";
        }
        // F4 · A1 批2b 修复3:F.ambassador.{label}.status 动态分发 → f4_ambassador_approve(HIGH 大使审批专用)。
        if (key.startsWith("F.ambassador.") && key.endsWith(".status")) {
            return "network_f4_ambassador_approve";
        }
        // F4 · A1 批2b 修复4:F.leaderboard.{poolUsd|period.status|paused} 动态分发 → f4_leaderboard_control(HIGH 榜单控制)。
        if (key.startsWith("F.leaderboard.")) {
            return "network_f4_leaderboard_control";
        }
        // F4 · A1 批2b 修复1:F.quota.{proUnlock|rackUnlock|monthlyStock} 配置层兜底 → f4_write(配额门槛为展示态,非资金直接放大)。
        if (key.startsWith("F.quota.")) {
            return "network_f4_write";
        }
        return null;
    }

    /**
     * Exact read family for a key inside the shared F_TEAM_CONFIG_UPDATE scope.
     * Derived from the same key→write map; an unmapped key grants no broad F read.
     */
    private String resolveReadAuthority(String key) {
        if (key != null && key.startsWith("F.commission.")) return "network_f5_read";
        if (key != null && key.startsWith("F3.dailyCap.")) return "network_f3_read";
        String write = resolvePermissionCode(key);
        if (write == null) return null;
        if (write.startsWith("network_f1_")) return "network_f1_read";
        if (write.startsWith("network_f2_")) return "network_f2_read";
        if (write.startsWith("network_f3_")) return "network_f3_read";
        if (write.startsWith("network_f4_")) return "network_f4_read";
        if (write.startsWith("network_f5_")) return "network_f5_read";
        return null;
    }

    private static final List<String> VRANK_LEVELS = List.of(
            "V0", "V1", "V2", "V3", "V4", "V5", "V6", "V7", "V8");
    private static final List<String> PURCHASE_RANK_FIELDS = List.of("purchaseL1Rate", "purchaseL2Rate");
    private static final Set<String> VRANK_THRESHOLD_FIELDS = Set.of(
            "selfBuy", "directRefs", "teamGv", "legCount", "legRank", "purchaseL1Rate", "purchaseL2Rate",
            VRankSalaryService.POLICY_FIELD);
    private static final Set<String> VRANK_ORDERED_FIELDS = Set.of("selfBuy", "teamGv", "legCount", "legRank");
    private static final long MAX_SAFE_COMPUTE_POINTS = 9_007_199_254_740_991L;
    private static final Set<String> VRANK_REWARD_TYPES = Set.of("usdt", "uvt", "voucher", "sku", "custom");
    private static final List<F2PolicyParamSeed> F2_POLICY_PARAM_SEEDS = List.of(
            new F2PolicyParamSeed("clampMin", "影响分下限", "F.influence.clampMin", "1.0", "", "InfluenceScore 下限;clamp 后参与团队购买奖励权重计算。", false, false, ""),
            new F2PolicyParamSeed("clampMax", "影响分上限", "F.influence.clampMax", "5.0", "", "InfluenceScore 上限;clamp 后参与团队购买奖励权重计算。", false, false, ""),
            new F2PolicyParamSeed("cool", "奖励冷却", "F.cooldown", "30d", "", "计提后冷却期;期满才进入可提余额。改后对新计提奖励生效。", true, true, "天"),
            new F2PolicyParamSeed("promo", "promo 周倍率", "F.promo.weekMultiplier", "1.0×", "warn", "活动周对团队购买奖励的倍率放大。放大奖励流出,受 B1 覆盖率约束。", true, true, "×"),
            new F2PolicyParamSeed("min", "奖励支付阈值", "F.royalty.minPayout", "$10", "", "最小可提金额。调高 = 凑不够提不出。", false, false, ""),
            new F2PolicyParamSeed("peer", "peer 同级奖励比例", "F.peer.rate", "5%", "brand", "同 V 级同级奖励比例(V3+)。放大奖励流出。", true, true, "%"),
            new F2PolicyParamSeed("depth", "等级解锁起点", "F.unilevel.depthGate", "L4", "cyan", "从该编号（L1-L7）起，团队购买奖励需达到解锁等级。", false, false, ""),
            new F2PolicyParamSeed("depthRank", "解锁等级", "F.unilevel.depthGateRank", "V2", "cyan", "等级解锁起点及之后获得团队购买奖励所需的最低 V 级；V0-V8。", false, false, ""),
            new F2PolicyParamSeed("nexcap", "UVT/USDT 折算上限", "F.unilevel.nexCap", "$50/d", "", "单用户单日 UVT 派发折算 USDT 的上限。", false, false, ""),
            new F2PolicyParamSeed("backfill", "回溯窗口", "F.unilevel.backfill", "0d", "", "改后是否回溯已计提,原则上不回溯。", true, false, "天"));
    private static final List<F2PolicyParamSeed> F_SHARED_POLICY_PARAM_SEEDS = List.of(
            new F2PolicyParamSeed("binary-threshold", "两组发放门槛", "F.binary.threshold", "$1,000 / 轨", "", "最低门槛;改后对下一周期结算生效。", false, false, ""),
            new F2PolicyParamSeed("binary-rate", "团队平衡奖励比例", "F.binary.matchRate", "10%", "brand", "min(A,B) × 该比例按日发放;放大奖励流出,受 B1 覆盖率约束。", true, true, "%"),
            new F2PolicyParamSeed("pool-ratio", "团队激励池比例", "F.pool.ratio", "5%", "brand", "每周 GMV 注入团队激励池的比例;放大池子流出,受 B1 约束。", true, true, "%"));
    private static final Set<String> UI_CONFIG_KEYS = uiConfigKeys();

    private final PlatformConfigFacade configFacade;
    private final TreasuryCoverageFacade coverageFacade;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final AuditLogService auditLogService;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final TeamFulfillmentQueueRepository fulfillmentQueueRepository;
    private final TeamCommissionRepository commissionRepository;
    private final AdminPermissionCache permissionCache;
    private final AuditObjectLockMapper lockMapper;
    // Sprint5:F1 V-Rank 晋升引擎 + 奖励派发器(evaluate 端点调引擎,override promote 方向直调 dispatcher 越级派奖)
    private final VRankPromotionEngine vRankPromotionEngine;
    private final VRankRewardDispatcher vRankRewardDispatcher;
    private final EventOutboxService eventOutboxService;
    private final LeadershipPoolService leadershipPoolService;
    private final F5CommissionService f5CommissionService;
    private final AdminIdempotencyService idempotencyService;
    private final org.springframework.beans.factory.ObjectProvider<DirectReferralPolicyService> directPolicies;
    private final org.springframework.beans.factory.ObjectProvider<DirectReferralService> directReferrals;
    private final VRankSkuFulfillmentService skuFulfillmentService;
    private final LeaderboardPauseSnapshotService pauseSnapshots;
    private final VRankBootstrapService rankBootstrap;
    private final AmbassadorMaterialService ambassadorMaterials;
    @org.springframework.beans.factory.annotation.Autowired private AdminIdentities adminIdentities;

    // These service methods also build write receipts and the App's rate response. Keep those reads independent.
    private static boolean adminGet(String method) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return false;
        var request = attributes.getRequest();
        return "GET".equals(request.getMethod())
                && request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String route
                && route.startsWith(OpsAdminApi.ADMIN_PREFIX + "/")
                && request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler
                && method.equals(handler.getMethod().getName());
    }

    public ApiResult<Map<String, Object>> overview() {
        boolean admin = adminGet("overview");
        var settings = teamReadConfig();
        Map<String, Object> binarySummary = binarySettlementSummary();
        Map<String, String> values = configValues(settings);
        RankOverview ranks = admin ? commissionRepository.rankOverview() : null;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F");
        response.put("commissionPolicy", commissionPolicy(settings));
        response.put("rankLadder", rankLadder());
        response.put("vrankRows", vrankRows(values.get("F.vrank.titles"), ranks));
        response.put("fulfillmentQueues", fulfillmentQueues());
        response.put("unilevelRates", unilevelRates());
        response.put("policyParams", policyParams(settings));
        response.put("rateTiers", rateTiers());
        response.put("binarySettlements", binarySettlements());
        response.put("binaryMaxTrackGmv", intValue(binarySummary.get("maxTrackGmv"), 0));
        response.put("binaryMaxTrackGmvRaw", decimalValue(binarySummary.get("maxTrackGmvRaw"), null));
        response.put("binaryParticipantCount", intValue(binarySummary.get("participantCount"), 0));
        response.put("binaryMonthlyMatchedUsd", intValue(binarySummary.get("monthlyMatchedUsd"), 0));
        response.put("binaryMonthlyMatchedUsdRaw", decimalValue(binarySummary.get("monthlyMatchedUsdRaw"), null));
        response.put("binaryDailyMatchUsdRaw", decimalValue(binarySummary.get("dailyMatchUsdRaw"), null));
        response.put("binaryMaxDailyCapUsdRaw", decimalValue(binarySummary.get("maxDailyCapUsdRaw"), null));
        response.put("binaryResidualPoolUsdRaw", decimalValue(binarySummary.get("residualPoolUsdRaw"), null));
        response.put("binaryAutoPlacement7dCount", intValue(binarySummary.get("autoPlacement7dCount"), 0));
        Map<String, Object> dailyCap = f3DailyCap(settings);
        response.put("binaryDailyCapCurrentLabel", dailyCap.get("currentLabel"));
        response.put("binaryDailyCapWindowLabel", dailyCap.get("windowLabel"));
        response.put("binaryDailyCapNextTrigger", dailyCap.get("nextTrigger"));
        response.put("binaryDailyCapNextLabel", dailyCap.get("nextLabel"));
        response.put("binaryDailyCapRaw", dailyCap.get("h1BinaryDailyCap"));
        response.put("binaryStatistics", f3Statistics(dailyCap));
        response.put("leadershipPool", leadershipPoolReadModel(settings, admin, ranks));
        response.put("quotaPolicy", quotaPolicy(settings));
        response.put("payoutGuardrails", admin ? guardrails(coverageFacade.overviewSnapshot()) : guardrails());
        response.put("configValues", values);
        response.put("sunsetExclusions", sunsetExclusions(settings));
        response.put("sources", List.of(
                "nx_config_item:team.* policy keys",
                "nx_config_item:team.ui.F.sunset.exclusions",
                "nx_v_rank_config",
                "nx_team_member",
                "nx_v_rank_reward_fulfillment",
                "nx_binary_commission_settlement",
                "nx_commission_event",
                "nx_audit_log:F4_LEADERSHIP_POOL_SETTLED",
                "nx_team_hardware_quota_tier",
                "nx_team_hardware_quota_usage",
                "nx_team_ambassador_application",
                "nx_team_leaderboard_action",
                "B1 treasury coverage facade",
                "H1 growth rhythm facade"));
        return ApiResult.ok(response);
    }

    /** Read-only F4 vote-value projection: current estimate plus latest actual settlement audit. */
    public ApiResult<Map<String, Object>> leadershipPoolVoteProjection() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F4");
        response.put("estimate", leadershipPoolEstimate());
        response.put("settled", leadershipPoolSettledVoteValue());
        response.put("sources", List.of(
                "nx_v_rank_config",
                "nx_team_member",
                "nx_config_item:team.ui.F.pool.*",
                "nx_commission_event:leadership",
                "nx_audit_log:F4_LEADERSHIP_POOL_SETTLED"));
        return ApiResult.ok(response);
    }

    private Map<String, Object> leadershipPoolEstimate() {
        Map<String, Object> estimate = new LinkedHashMap<>();
        Map<String, Object> summary = commissionRepository.leadershipPoolSummary();
        if (LeadershipPoolProjection.currentWeekSettled(summary)) {
            estimate.put("available", false);
            estimate.put("reason", "CURRENT_WEEK_SETTLED");
            return estimate;
        }
        LeadershipPoolConfigGuard.SettlementConfig config;
        try {
            config = new LeadershipPoolConfigGuard(configFacade).requireValid();
        } catch (LeadershipPoolConfigGuard.ConfigUnavailableException failure) {
            estimate.put("available", false);
            estimate.put("reason", "SETTLEMENT_CONFIG_UNAVAILABLE");
            return estimate;
        }
        BigDecimal poolUsd = LeadershipPoolProjection.amount(summary, config);
        List<Map<String, Object>> ranks = commissionRepository.leadershipVoterRanks(config.unlockRank());
        List<Map<String, Object>> rankRows = new ArrayList<>();
        BigDecimal totalVotes = BigDecimal.ZERO;
        int eligibleCount = 0;
        for (Map<String, Object> rank : ranks) {
            int rankNo = intValue(rank.get("v"), 0);
            int votesPerMember = intValue(rank.get("votes"), 0);
            int eligible = intValue(rank.get("pop"), 0);
            if (rankNo < config.unlockRank() || votesPerMember <= 0 || eligible <= 0) continue;
            BigDecimal votes = BigDecimal.valueOf(votesPerMember)
                    .multiply(BigDecimal.valueOf(eligible));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rank", "V" + rankNo);
            row.put("eligibleCount", eligible);
            row.put("votesPerMember", votesPerMember);
            row.put("totalVotes", votes);
            rankRows.add(row);
            totalVotes = totalVotes.add(votes);
            eligibleCount += eligible;
        }
        if (eligibleCount == 0 || totalVotes.signum() <= 0) {
            estimate.put("available", false);
            estimate.put("reason", "NO_ELIGIBLE_VOTERS");
            return estimate;
        }
        if (poolUsd == null || poolUsd.signum() <= 0) {
            estimate.put("available", false);
            estimate.put("reason", "NO_CURRENT_POOL");
            return estimate;
        }
        estimate.put("available", true);
        estimate.put("period", "CURRENT_WEEK");
        estimate.put("currency", "USDT");
        estimate.put("poolUsd", poolUsd);
        estimate.put("eligibleCount", eligibleCount);
        estimate.put("totalVotes", totalVotes);
        estimate.put("perVoteUsd", perVoteUsd(poolUsd, totalVotes));
        estimate.put("ranks", rankRows);
        estimate.put("ranksAvailability", "CURRENT_ELIGIBILITY_ESTIMATE");
        return estimate;
    }

    private Map<String, Object> leadershipPoolSettledVoteValue() {
        Map<String, Object> settled = new LinkedHashMap<>();
        AuditLogService.LeadershipPoolSettlement audit = auditLogService.latestLeadershipPoolSettlement();
        if (audit == null) {
            settled.put("available", false);
            settled.put("reason", "NO_SETTLEMENT_AUDIT");
            return settled;
        }
        settled.put("available", true);
        settled.put("period", "SETTLED_WEEK");
        settled.put("currency", "USDT");
        settled.put("weekKey", audit.weekKey());
        settled.put("poolUsd", audit.poolAmountUsdt());
        settled.put("totalVotes", audit.totalVotes());
        settled.put("settledUsers", audit.settledUsers());
        settled.put("perVoteUsd", perVoteUsd(audit.poolAmountUsdt(), audit.totalVotes()));
        settled.put("ranks", null);
        settled.put("ranksAvailability", "PER_RANK_NOT_RECORDED");
        return settled;
    }

    private BigDecimal perVoteUsd(BigDecimal poolUsd, BigDecimal totalVotes) {
        if (poolUsd == null || totalVotes == null || totalVotes.signum() <= 0) return null;
        return poolUsd.divide(totalVotes, 6, RoundingMode.DOWN);
    }

    public ApiResult<Map<String, Object>> leadershipPool() {
        boolean admin = adminGet("leadershipPool");
        var settings = teamReadConfig();
        Map<String, Object> response = new LinkedHashMap<>();
        Map<String, Object> pool = leadershipPoolReadModel(settings, admin, null);
        response.put("domain", "F4");
        response.put("metrics", f4Metrics(pool));
        response.putAll(pool);
        response.put("config", f4Config(pool));
        response.put("commissionPolicy", commissionPolicy(settings));
        TreasuryCoverageSnapshot snapshot = admin ? coverageFacade.overviewSnapshot() : null;
        response.put("guardrails", admin ? guardrails(snapshot) : guardrails());
        response.put("configValues", configValues(settings));
        // B1 备付金覆盖率快照:供前端 F4 OperationConfirmModal 对资金类调参(领导池比例/榜单奖池)显示覆盖率 + covBlocked 拦截,范式同 ranks()。
        TreasuryCoverageSnapshot coverage = admin ? snapshot : coverageFacade.snapshot();
        Map<String, Object> coverageOverview = new LinkedHashMap<>();
        coverageOverview.put("coverageRatio", coverage.coverageRatio());
        coverageOverview.put("redlinePct", coverage.redlinePct());
        coverageOverview.put("reliable", coverage.reliable());
        response.put("coverage", coverageOverview);
        response.put("sources", List.of(
                "nx_v_rank_config",
                "nx_team_member",
                "nx_team_hardware_quota_tier",
                "nx_team_hardware_quota_usage",
                "nx_team_ambassador_application",
                "nx_team_leaderboard_action",
                "nx_commission_event:leadership",
                "nx_audit_log:F4_LEADERSHIP_POOL_SETTLED",
                "nx_config_item:team.ui.F.pool.ratio policy",
                "nx_config_item:team.ui.F.pool.monthlyCap policy",
                "B1 treasury coverage facade"));
        return ApiResult.ok(response);
    }

    private static final AuditLockTarget AMBASSADOR_POLICY_TARGET = new AuditLockTarget("F", "ambassador_policy", "default");

    public record AmbassadorPolicyReview(AuditLockTarget target, String before, String after,
                                         Map<String, Object> beforeFields, Map<String, Object> afterFields) { }

    private record AmbassadorPolicyValues(String policyVersion, BigDecimal defaultBudgetUsdt,
                                          List<Map<String, Object>> buckets, long revision) { }

    public ApiResult<Map<String, Object>> ambassadorPolicy() {
        try {
            var policy = requireAmbassadorPolicy();
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("policyVersion", policy.policyVersion());
            output.put("revision", policy.revision());
            output.put("defaultBudgetUsdt", policy.defaultBudgetUsdt());
            output.put("buckets", policy.buckets());
            output.put("source", "nx_team_ambassador_policy");
            output.put("serverCanonical", true);
            return ApiResult.ok(output);
        } catch (IllegalArgumentException exception) {
            return ApiResult.fail(503, "AMBASSADOR_POLICY_UNAVAILABLE");
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateAmbassadorPolicy(
            String idempotencyKey,
            AmbassadorPolicyUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        var values = requestedAmbassadorPolicy(request);
        String bucketsJson = ambassadorPolicyBucketsJson(values.buckets());
        String operator = actor(request.operator());
        return executeIdempotent(
                "F4_AMBASSADOR_POLICY_UPDATE",
                idempotencyKey,
                requestHash(values.policyVersion(), values.defaultBudgetUsdt(), bucketsJson,
                        values.revision(), request.reason(), operator),
                () -> updateAmbassadorPolicyInternal(idempotencyKey, request.reason(), operator, values, bucketsJson, null));
    }

    public ApiResult<AmbassadorPolicyReview> previewAmbassadorPolicyApproval(AmbassadorPolicyUpdateRequest request) {
        var values = requestedAmbassadorPolicy(request);
        var current = currentAmbassadorPolicyForUpdate(values);
        if (current.getCode() != 0) return ApiResult.fail(current.getCode(), current.getMessage());
        var before = current.getData();
        var gate = validateAmbassadorPolicyApproval(expandsAmbassadorBudget(before, values));
        if (gate.getCode() != 0) return ApiResult.fail(gate.getCode(), gate.getMessage());

        Map<String, Object> beforeFields = new LinkedHashMap<>();
        Map<String, Object> afterFields = new LinkedHashMap<>();
        beforeFields.put("revision", before.revision());
        afterFields.put("revision", before.revision() + 1);
        addAmbassadorPolicyReviewField(beforeFields, afterFields, "policyVersion", before.policyVersion(), values.policyVersion());
        addAmbassadorPolicyReviewField(beforeFields, afterFields, "defaultBudgetUsdt",
                before.defaultBudgetUsdt().stripTrailingZeros(), values.defaultBudgetUsdt().stripTrailingZeros());
        for (int index = 0; index < values.buckets().size(); index++) {
            var oldBucket = before.buckets().get(index);
            var newBucket = values.buckets().get(index);
            for (String field : List.of("title", "range", "rule", "minBudgetUsdt", "maxBudgetUsdt")) {
                addAmbassadorPolicyReviewField(beforeFields, afterFields, newBucket.get("id") + "." + field,
                        oldBucket.get(field), newBucket.get(field));
            }
        }
        return ApiResult.ok(new AmbassadorPolicyReview(AMBASSADOR_POLICY_TARGET,
                ambassadorPolicyBudgetSummary(before), ambassadorPolicyBudgetSummary(values), beforeFields, afterFields));
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedAmbassadorPolicy(
            String idempotencyKey, AmbassadorPolicyUpdateRequest request) {
        String operationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(operationId)) {
            return ApiResult.fail(403, "AMBASSADOR_POLICY_APPROVAL_FORBIDDEN");
        }
        var locks = lockMapper.selectActiveByTicketId(operationId);
        if (locks.size() != 1 || !operationId.equals(locks.get(0).getTicketId()) || !AMBASSADOR_POLICY_TARGET.equals(
                new AuditLockTarget(locks.get(0).getTargetDomain(), locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
            return ApiResult.fail(403, "AMBASSADOR_POLICY_APPROVAL_FORBIDDEN");
        }
        var guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        var values = requestedAmbassadorPolicy(request);
        return updateAmbassadorPolicyInternal(idempotencyKey, request.reason(), actor(null), values,
                ambassadorPolicyBucketsJson(values.buckets()), operationId);
    }

    private AmbassadorPolicyValues requestedAmbassadorPolicy(AmbassadorPolicyUpdateRequest request) {
        if (request == null || request.expectedRevision() == null || request.expectedRevision() <= 0) {
            throw new BizException(422, "AMBASSADOR_POLICY_REVISION_REQUIRED");
        }
        List<Map<String, Object>> buckets = normalizeAmbassadorPolicyBuckets(request.buckets());
        String version = requireText(request.policyVersion(), "AMBASSADOR_POLICY_VERSION_REQUIRED");
        if (!version.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")) {
            throw new BizException(422, "AMBASSADOR_POLICY_VERSION_INVALID");
        }
        BigDecimal defaultBudget = request.defaultBudgetUsdt();
        if (defaultBudget == null || defaultBudget.signum() <= 0 || defaultBudget.stripTrailingZeros().scale() > 6
                || defaultBudget.compareTo(new BigDecimal("1000000")) > 0
                || buckets.stream().noneMatch(bucket -> defaultBudget.compareTo((BigDecimal) bucket.get("minBudgetUsdt")) >= 0
                && defaultBudget.compareTo((BigDecimal) bucket.get("maxBudgetUsdt")) <= 0)) {
            throw new BizException(422, "AMBASSADOR_POLICY_DEFAULT_BUDGET_INVALID");
        }
        return new AmbassadorPolicyValues(version, defaultBudget, buckets, request.expectedRevision());
    }

    private String ambassadorPolicyBucketsJson(List<Map<String, Object>> buckets) {
        try {
            return JSON_PROBE.writeValueAsString(buckets);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("AMBASSADOR_POLICY_JSON_WRITE_FAILED", exception);
        }
    }

    private ApiResult<AmbassadorPolicyValues> currentAmbassadorPolicyForUpdate(AmbassadorPolicyValues values) {
        AmbassadorPolicyValues before;
        try {
            before = requireAmbassadorPolicy();
        } catch (IllegalArgumentException exception) {
            return ApiResult.fail(503, "AMBASSADOR_POLICY_UNAVAILABLE");
        }
        if (before.revision() != values.revision()) {
            return ApiResult.fail(409, "AMBASSADOR_POLICY_VERSION_CONFLICT");
        }
        for (int index = 0; index < values.buckets().size(); index++) {
            for (String field : List.of("minBudgetUsdt", "maxBudgetUsdt")) {
                BigDecimal budget = (BigDecimal) values.buckets().get(index).get(field);
                if (budget.scale() > 6 && !budget.equals(before.buckets().get(index).get(field))) {
                    return ApiResult.fail(422, "AMBASSADOR_POLICY_BUCKETS_INVALID");
                }
            }
        }
        return ApiResult.ok(before);
    }

    private ApiResult<Map<String, Object>> updateAmbassadorPolicyInternal(
            String idempotencyKey, String reason, String operator, AmbassadorPolicyValues values,
            String bucketsJson, String approvalOperationId) {
        var current = currentAmbassadorPolicyForUpdate(values);
        if (current.getCode() != 0) return ApiResult.fail(current.getCode(), current.getMessage());
        var before = current.getData();
        boolean expandsBudget = expandsAmbassadorBudget(before, values);
        if (approvalOperationId != null) {
            var gate = validateAmbassadorPolicyApproval(expandsBudget);
            if (gate.getCode() != 0) return ApiResult.fail(gate.getCode(), gate.getMessage());
        } else if (expandsBudget) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }

        long currentRevision = before.revision();
        if (!commissionRepository.updateAmbassadorPolicyCas(
                currentRevision, values.policyVersion(), values.defaultBudgetUsdt(), bucketsJson, operator)) {
            return ApiResult.fail(409, "AMBASSADOR_POLICY_VERSION_CONFLICT");
        }
        Map<String, Object> detail = new LinkedHashMap<>(Map.of(
                "oldRevision", currentRevision,
                "newRevision", currentRevision + 1,
                "oldPolicyVersion", before.policyVersion(),
                "newPolicyVersion", values.policyVersion(),
                "reason", reason.trim(),
                "idempotencyKey", idempotencyKey.trim()));
        if (approvalOperationId != null) detail.put("a2OperationId", approvalOperationId);
        audit("F4_AMBASSADOR_POLICY_CHANGED", "nx_team_ambassador_policy:default", operator, detail, approvalOperationId != null);
        return ambassadorPolicy();
    }

    private ApiResult<Void> validateAmbassadorPolicyApproval(boolean expandsBudget) {
        if (!expandsBudget) return ApiResult.fail(422, "AMBASSADOR_POLICY_APPROVAL_NOT_REQUIRED");
        return validateFundPolicyCoverage();
    }

    private ApiResult<Void> validateFundPolicyCoverage() {
        OpsErrorCode error = fundPolicyCoverageError(coverageFacade.snapshot());
        return error == null ? ApiResult.ok() : ApiResult.fail(error.httpStatus(), error.name());
    }

    static OpsErrorCode fundPolicyCoverageError(TreasuryCoverageSnapshot coverage) {
        if (coverage == null || !coverage.reliable() || coverage.redlinePct() == null
                || coverage.ratioReserveUsd() == null || coverage.ratioLiabilitiesUsd() == null
                || coverage.ratioLiabilitiesUsd().signum() < 0) {
            return OpsErrorCode.COVERAGE_UNAVAILABLE;
        }
        BigDecimal reserve = coverage.ratioReserveUsd();
        BigDecimal liabilities = coverage.ratioLiabilitiesUsd();
        BigDecimal redline = coverage.redlinePct();
        boolean belowRedline = liabilities.signum() == 0
                ? (reserve.signum() > 0 ? BigDecimal.valueOf(100) : BigDecimal.ZERO).compareTo(redline) < 0
                : reserve.movePointRight(2).compareTo(liabilities.multiply(redline)) < 0;
        return belowRedline ? OpsErrorCode.COVERAGE_BELOW_REDLINE : null;
    }

    private ApiResult<Void> validateVRankPolicyCoverage(String field) {
        if (!VRankSalaryService.POLICY_FIELD.equals(field)) return validateFundPolicyCoverage();
        OpsErrorCode error = VRankSalaryService.coverageError(coverageFacade);
        return error == null ? ApiResult.ok() : ApiResult.fail(error.httpStatus(), error.name());
    }

    /**
     * F5 payout coverage for an unlock: the same contract the reissue path applies (reliable
     * snapshot, coverage ratio at or above the redline), so releasing funds cannot run ahead of it.
     */
    private ApiResult<Void> requirePayoutCoverageForUnlock() {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                || coverage.redlinePct() == null || coverage.redlinePct().signum() <= 0) {
            return ApiResult.fail(503, "COVERAGE_SNAPSHOT_UNAVAILABLE");
        }
        if (coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
        return ApiResult.ok();
    }

    private void addAmbassadorPolicyReviewField(Map<String, Object> beforeFields, Map<String, Object> afterFields,
                                                 String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            beforeFields.put(field, before);
            afterFields.put(field, after);
        }
    }

    private String ambassadorPolicyBudgetSummary(AmbassadorPolicyValues values) {
        List<String> labels = List.of("场地", "KOL", "印刷", "开发");
        StringBuilder summary = new StringBuilder("USDT 默认 ")
                .append(values.defaultBudgetUsdt().stripTrailingZeros().toPlainString());
        for (int index = 0; index < values.buckets().size(); index++) {
            var bucket = values.buckets().get(index);
            summary.append(',').append(labels.get(index)).append(' ')
                    .append(((BigDecimal) bucket.get("minBudgetUsdt")).toPlainString()).append('–')
                    .append(((BigDecimal) bucket.get("maxBudgetUsdt")).toPlainString());
        }
        return summary.length() <= 128 ? summary.toString() : "USDT 预算（完整值见审批详情）";
    }

    private AmbassadorPolicyValues requireAmbassadorPolicy() {
        Map<String, Object> row = commissionRepository.ambassadorPolicy();
        String policyVersion = textValue(row, "policyVersion", "");
        Long revision = parseLongFromMap(row.get("revision"));
        BigDecimal defaultBudget = decimalValue(row.get("defaultBudgetUsdt"), BigDecimal.ZERO);
        String bucketsJson = textValue(row, "bucketsJson", "");
        if (!policyVersion.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")
                || revision == null || revision <= 0 || defaultBudget.signum() <= 0 || bucketsJson.isBlank()) {
            throw new IllegalArgumentException("AMBASSADOR_POLICY_UNAVAILABLE");
        }
        List<Map<String, Object>> raw;
        try {
            raw = JSON_PROBE.readerFor(new TypeReference<List<Map<String, Object>>>() { })
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(bucketsJson);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("AMBASSADOR_POLICY_UNAVAILABLE", exception);
        }
        List<AmbassadorPolicyUpdateRequest.Bucket> typed = raw.stream().map(bucket ->
                new AmbassadorPolicyUpdateRequest.Bucket(
                        String.valueOf(bucket.getOrDefault("id", "")),
                        String.valueOf(bucket.getOrDefault("title", "")),
                        String.valueOf(bucket.getOrDefault("range", "")),
                        String.valueOf(bucket.getOrDefault("rule", "")),
                        decimalValue(bucket.get("minBudgetUsdt"), BigDecimal.valueOf(-1)),
                        decimalValue(bucket.get("maxBudgetUsdt"), BigDecimal.valueOf(-1)))).toList();
        return new AmbassadorPolicyValues(policyVersion, defaultBudget, normalizeAmbassadorPolicyBuckets(typed), revision);
    }

    private List<Map<String, Object>> normalizeAmbassadorPolicyBuckets(
            List<AmbassadorPolicyUpdateRequest.Bucket> input) {
        List<String> ids = List.of("venue", "kol", "print", "dev");
        if (input == null || input.size() != ids.size() || input.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("AMBASSADOR_POLICY_BUCKETS_INVALID");
        }
        Map<String, AmbassadorPolicyUpdateRequest.Bucket> byId = input.stream().collect(
                java.util.stream.Collectors.toMap(
                        bucket -> bucket == null || bucket.id() == null ? "" : bucket.id().trim().toLowerCase(Locale.ROOT),
                        bucket -> bucket,
                        (left, right) -> { throw new IllegalArgumentException("AMBASSADOR_POLICY_BUCKETS_INVALID"); },
                        LinkedHashMap::new));
        if (!byId.keySet().equals(new LinkedHashSet<>(ids))) {
            throw new IllegalArgumentException("AMBASSADOR_POLICY_BUCKETS_INVALID");
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (String id : ids) {
            var bucket = byId.get(id);
            String title = requireText(bucket.title(), "AMBASSADOR_POLICY_BUCKET_TITLE_REQUIRED");
            String range = requireText(bucket.range(), "AMBASSADOR_POLICY_BUCKET_RANGE_REQUIRED");
            String rule = requireText(bucket.rule(), "AMBASSADOR_POLICY_BUCKET_RULE_REQUIRED");
            BigDecimal min = bucket.minBudgetUsdt();
            BigDecimal max = bucket.maxBudgetUsdt();
            if (title.length() > 80 || range.length() > 80 || rule.length() > 500
                    || min == null || max == null || min.compareTo(new BigDecimal("100")) < 0
                    || max.compareTo(min) < 0 || max.compareTo(new BigDecimal("10000")) > 0) {
                throw new IllegalArgumentException("AMBASSADOR_POLICY_BUCKETS_INVALID");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id); row.put("title", title); row.put("range", range); row.put("rule", rule);
            row.put("minBudgetUsdt", min.stripTrailingZeros()); row.put("maxBudgetUsdt", max.stripTrailingZeros());
            normalized.add(row);
        }
        return List.copyOf(normalized);
    }

    private boolean expandsAmbassadorBudget(AmbassadorPolicyValues before, AmbassadorPolicyValues after) {
        if (after.defaultBudgetUsdt().compareTo(before.defaultBudgetUsdt()) > 0) return true;
        for (int index = 0; index < after.buckets().size(); index++) {
            BigDecimal oldMax = (BigDecimal) before.buckets().get(index).get("maxBudgetUsdt");
            BigDecimal newMax = (BigDecimal) after.buckets().get(index).get("maxBudgetUsdt");
            if (newMax.compareTo(oldMax) > 0) return true;
        }
        return false;
    }

    public ApiResult<Map<String, Object>> commissions() {
        var settings = teamReadConfig();
        List<Map<String, Object>> commissionEvents = commissionEvents();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F5");
        response.put("commissionPolicy", commissionPolicy(settings));
        response.put("rateTiers", rateTiers());
        response.put("payoutAssetPolicy", Map.of(
                "primary", "USDT",
                "secondary", "UVT",
                "points", "SUNSET_HISTORY_ONLY"));
        response.put("guardrails", guardrails());
        response.put("configValues", configValues(settings));
        response.put("summary", commissionSummary(commissionEvents));
        response.put("commissionKinds", commissionKinds());
        response.put("commissionFilters", commissionFilters());
        response.put("commissionEvents", commissionEvents);
        response.put("statusDistribution", commissionStatusDistribution(commissionEvents));
        response.put("recentAuditFeed", commissionAuditFeed());
        response.put("pagination", Map.of(
                "mode", "server-pageable",
                "defaultWindow", "24h",
                "defaultPageSize", 20,
                "maxPageSize", 100));
        // B1 备付金覆盖率快照:供前端 F5 OperationConfirmModal 对资金类处置(冻结/解锁/红冲/结算/支付)显示覆盖率 + covBlocked 拦截,范式同 ranks()。
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        Map<String, Object> coverageOverview = new LinkedHashMap<>();
        coverageOverview.put("coverageRatio", coverage.coverageRatio());
        coverageOverview.put("redlinePct", coverage.redlinePct());
        response.put("coverage", coverageOverview);
        response.put("sources", List.of(
                "nx_commission_event",
                "nx_wallet_ledger"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> ranks() {
        boolean admin = adminGet("ranks");
        var settings = teamReadConfig();
        Map<String, String> values = configValues(settings);
        var calendar = BusinessCalendar.growthTeam();
        var month = calendar.month(Instant.now());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F1");
        response.put("rankLadder", rankLadder());
        RankOverview ranks = admin ? commissionRepository.rankOverview() : null;
        var rows = vrankRows(values.get("F.vrank.titles"), ranks);
        response.put("vrankRows", rows);
        response.put("monthlyPromotionCount", commissionRepository.countUpwardPromotions(
                calendar.storageStart(month), calendar.storageStart(month.plusMonths(1))));
        if (admin) {
            Map<String, Object> rewards = new LinkedHashMap<>();
            rows.forEach(row -> rewards.put(String.valueOf(row.get("v")), row.get("rewards")));
            response.put("rewards", rewards);
        } else {
            response.put("rewards", vRankRewards());
        }
        Map<String, String> voucherLabels = voucherLabels();
        Map<String, String> skuLabels = skuLabels();
        response.put("voucherOptions", new ArrayList<>(voucherLabels.keySet()));
        response.put("voucherLabels", voucherLabels);
        response.put("skuOptions", new ArrayList<>(skuLabels.keySet()));
        response.put("skuLabels", skuLabels);
        response.put("leadership", leadershipSnapshot(settings, ranks));
        response.put("promotionWindowDays", settings.decimal("team.rank_window_days").intValue());
        response.put("quotaPolicy", quotaPolicy(settings));
        response.put("configValues", values);
        // B1 备付金覆盖率快照:供前端 F1 OperationConfirmModal 对资金类奖励显示覆盖率 + covBlocked 拦截。
        TreasuryCoverageSnapshot coverage = admin ? coverageFacade.overviewSnapshot() : coverageFacade.snapshot();
        BigDecimal rewardRate = coverage.nexUsdRate();
        response.put("rewardValuationUsdtPerUvt", rewardRate == null || rewardRate.signum() <= 0
                ? null : rewardRate.stripTrailingZeros().toPlainString());
        Map<String, Object> coverageOverview = new LinkedHashMap<>();
        coverageOverview.put("coverageRatio", coverage.coverageRatio());
        coverageOverview.put("redlinePct", coverage.redlinePct());
        response.put("coverage", coverageOverview);
        response.put("sources", List.of(
                "nx_v_rank_config",
                "nx_team_member",
                "nx_user_level_log",
                "nx_v_rank_reward_rule",
                "nx_commission_event:leadership"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> rates() {
        boolean admin = adminGet("rates");
        var settings = admin ? teamReadConfig(DirectReferralPolicyService.SEVEN_REVISION_KEY) : teamReadConfig();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F2");
        var totals = admin ? commissionRepository.rateOverview() : null;
        response.put("metrics", f2Metrics(admin ? totals.metrics() : commissionRepository.f2Metrics()));
        response.put("payoutStatistics", f2PayoutStatistics(admin ? totals.payouts() : commissionRepository.f2PayoutStatistics()));
        response.put("unilevelRates", unilevelRates());
        var directPolicy=directPolicies==null?null:directPolicies.getIfAvailable();
        response.put("sevenLayerRevision", directPolicy == null ? 0L : admin
                ? Long.parseLong(settings.stored().getOrDefault(DirectReferralPolicyService.SEVEN_REVISION_KEY, "0"))
                : directPolicy.sevenLayerRevision());
        response.put("rateTiers", rateTiers());
        response.put("policyParams", f2PolicyParams(settings));
        response.put("commissionPolicy", commissionPolicy(settings));
        TreasuryCoverageSnapshot snapshot = admin ? coverageFacade.overviewSnapshot() : null;
        response.put("guardrails", admin ? guardrails(snapshot) : guardrails());
        response.put("configValues", configValues(settings));
        // B1 备付金覆盖率快照:供前端 F2 OperationConfirmModal 对版税费率/peer/promo 资金类调参显示覆盖率 + covBlocked 拦截,范式同 ranks()。
        TreasuryCoverageSnapshot coverage = admin ? snapshot : coverageFacade.snapshot();
        Map<String, Object> coverageOverview = new LinkedHashMap<>();
        coverageOverview.put("coverageRatio", coverage.coverageRatio());
        coverageOverview.put("redlinePct", coverage.redlinePct());
        response.put("coverage", coverageOverview);
        response.put("sources", List.of(
                "nx_config_item:team.ui.F.influence.*",
                "nx_commission_rule:UNILEVEL",
                "nx_v_rank_config",
                "nx_team_member",
                "nx_commission_event",
                "B1 treasury coverage facade"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> binary() {
        boolean admin = adminGet("binary");
        var settings = admin ? teamReadConfig(GrowthRhythmSnapshot.currentBatchKeys()) : teamReadConfig();
        String residualPolicy = admin ? settings.stored().get(uiConfigKey("F.binary.residualPolicy")) : null;
        Map<String, Object> summary = binarySettlementSummary(residualPolicy);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F3");
        response.put("metrics", f3Metrics(summary));
        var directory = admin ? adminIdentities.load() : null;
        var settlements = binarySettlements(directory);
        response.put("formula", f3Formula(settings, settlements));
        response.put("settlements", admin ? settlements : binarySettlements());
        response.put("blockedAttempts", auditLogService.f3BlockedSettlementAttempts(100, directory));
        response.put("maxTrackGmv", intValue(summary.get("maxTrackGmv"), 0));
        response.put("maxTrackGmvRaw", decimalValue(summary.get("maxTrackGmvRaw"), null));
        response.put("maxDailyCapUsdRaw", decimalValue(summary.get("maxDailyCapUsdRaw"), null));
        response.put("participantCount", intValue(summary.get("participantCount"), 0));
        response.put("blockedCount", intValue(summary.get("blockedCount"), 0));
        response.put("monthlyMatchedUsd", intValue(summary.get("monthlyMatchedUsd"), 0));
        response.put("monthlyMatchedUsdRaw", decimalValue(summary.get("monthlyMatchedUsdRaw"), null));
        response.put("autoPlacement7dCount", intValue(summary.get("autoPlacement7dCount"), 0));
        response.put("dailyMatchUsd", intValue(summary.get("dailyMatchUsd"), 0));
        response.put("dailyMatchUsdRaw", decimalValue(summary.get("dailyMatchUsdRaw"), null));
        response.put("residualPoolUsdRaw", decimalValue(summary.get("residualPoolUsdRaw"), null));
        Map<String, Object> dailyCap = admin
                ? f3DailyCap(settings, GrowthRhythmSnapshot.fromCurrentBatch(configFacade, settings.stored()))
                : f3DailyCap(settings);
        response.put("dailyCap", dailyCap);
        response.put("statistics", f3Statistics(dailyCap));
        response.put("config", f3Config(summary, settings));
        response.put("commissionPolicy", commissionPolicy(settings));
        TreasuryCoverageSnapshot snapshot = admin ? coverageFacade.overviewSnapshot() : null;
        response.put("guardrails", admin ? guardrails(snapshot) : guardrails());
        response.put("configValues", configValues(settings));
        // B1 备付金覆盖率快照:供前端 F3 OperationConfirmModal 对平衡匹配率/门槛资金类调参显示覆盖率 + covBlocked 拦截,范式同 ranks()。
        TreasuryCoverageSnapshot coverage = admin ? snapshot : coverageFacade.snapshot();
        Map<String, Object> coverageOverview = new LinkedHashMap<>();
        coverageOverview.put("coverageRatio", coverage.coverageRatio());
        coverageOverview.put("redlinePct", coverage.redlinePct());
        response.put("coverage", coverageOverview);
        response.put("sources", List.of(
                "nx_binary_commission_settlement",
                "B1 treasury coverage facade",
                "H1 growth rhythm facade"));
        return ApiResult.ok(response);
    }

    public record VRankPolicyReview(AuditLockTarget target, String before, String after,
                                    Map<String, Object> beforeFields, Map<String, Object> afterFields) { }

    private record VRankPolicyMutation(String rank, String action, String field, String value,
                                       Map<String, Object> reward, Map<String, Object> before,
                                       Map<String, Object> after, boolean amplifies) { }

    @Transactional
    public ApiResult<VRankPolicyReview> previewVRankPolicyApproval(VRankPolicyChangeRequest request) {
        VRankPolicyMutation change = requestedVRankPolicyMutation(request);
        if (!change.amplifies()) return ApiResult.fail(422, "VRANK_POLICY_APPROVAL_NOT_REQUIRED");
        var gate = validateVRankPolicyCoverage(change.field());
        if (gate.getCode() != 0) return ApiResult.fail(gate.getCode(), gate.getMessage());
        Map<String, Object> before = vRankPolicyChangedFields(change, change.before());
        Map<String, Object> after = vRankPolicyChangedFields(change, change.after());
        return ApiResult.ok(new VRankPolicyReview(vRankPolicyTarget(change.rank()),
                vRankPolicySummary(before), vRankPolicySummary(after),
                vRankPolicyReviewFields(before), vRankPolicyReviewFields(after)));
    }

    @Transactional
    public ApiResult<Map<String, Object>> executeApprovedVRankPolicy(
            String idempotencyKey, VRankPolicyChangeRequest request, String makerReason) {
        String operationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(operationId)) {
            return ApiResult.fail(403, "VRANK_POLICY_APPROVAL_FORBIDDEN");
        }
        String rank = requireVRank(request == null ? null : request.rank()).v();
        var locks = lockMapper.selectActiveByTicketId(operationId);
        if (locks.size() != 1 || !operationId.equals(locks.get(0).getTicketId())
                || !vRankPolicyTarget(rank).equals(new AuditLockTarget(locks.get(0).getTargetDomain(),
                locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
            return ApiResult.fail(403, "VRANK_POLICY_APPROVAL_FORBIDDEN");
        }
        var guard = requireCommand(idempotencyKey, makerReason);
        if (guard != null) return guard;
        VRankPolicyMutation change = requestedVRankPolicyMutation(request);
        if (change.amplifies()) {
            var gate = validateVRankPolicyCoverage(change.field());
            if (gate.getCode() != 0) return ApiResult.fail(gate.getCode(), gate.getMessage());
        }
        String rewardId = String.valueOf(change.reward().getOrDefault("id", ""));
        boolean written = switch (change.action()) {
            case "threshold" -> commissionRepository.updateVRankThreshold(change.rank(), change.field(),
                    vRankThresholdBusinessValue(change.field(), change.value()));
            case "reward_add" -> commissionRepository.addVRankReward(change.rank(), change.reward());
            case "reward_update" -> commissionRepository.updateVRankReward(change.rank(), rewardId, change.reward());
            default -> false;
        };
        if (!written) throw new BizException(422, "VRANK_POLICY_BUSINESS_TABLE_UPDATE_FAILED");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("a2OperationId", operationId);
        detail.put("rank", change.rank());
        detail.put("action", change.action());
        detail.put("beforeRevision", change.before().get("policyRevision"));
        detail.put("afterRevision", change.after().get("policyRevision"));
        var before = vRankPolicyChangedFields(change, change.before());
        var after = vRankPolicyChangedFields(change, change.after());
        detail.put("before", before);
        detail.put("after", after);
        if ("threshold".equals(change.action()) && isPromotionThreshold(change.field())) {
            detail.put("delta", vRankPolicySummary(before) + " → " + vRankPolicySummary(after));
        }
        detail.put("reason", makerReason.trim());
        detail.put("idempotencyKey", idempotencyKey.trim());
        audit("F_TEAM_VRANK_POLICY_CHANGED", "nx_v_rank_config:" + change.rank(), actor(null), detail, true);
        Map<String, Object> response = ranks().getData();
        response.put("updated", Map.of("rank", change.rank(), "action", change.action(), "a2OperationId", operationId));
        return ApiResult.ok(response);
    }

    private AuditLockTarget vRankPolicyTarget(String rank) {
        return new AuditLockTarget("F", "vrank_policy", rank);
    }

    private ApiResult<Map<String, Object>> rejectIfVRankPolicyLocked(String rank) {
        return !A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "vrank_policy", rank) > 0
                ? ApiResult.fail(409, "OBJECT_LOCKED_BY_A2") : null;
    }

    private void requireDirectVRankPolicyRevision(Map<String, Object> policy, String expectedRevision) {
        if (!StringUtils.hasText(expectedRevision) || !expectedRevision.matches("[0-9a-f]{64}")) {
            throw new BizException(422, "VRANK_POLICY_REVISION_REQUIRED");
        }
        if (!expectedRevision.equals(policy.get("policyRevision"))) {
            throw new BizException(409, "VRANK_POLICY_VERSION_CONFLICT");
        }
    }

    private VRankPolicyMutation requestedVRankPolicyMutation(VRankPolicyChangeRequest request) {
        if (request == null || request.expectedRevision() == null
                || !request.expectedRevision().matches("[0-9a-f]{64}")) {
            throw new BizException(422, "VRANK_POLICY_REVISION_REQUIRED");
        }
        String rank = requireVRank(request.rank()).v();
        String action = requireText(request.action(), "VRANK_POLICY_ACTION_REQUIRED");
        String field = request.field();
        var orderedThresholds = lockOrderedVRankThresholds("threshold".equals(action) ? field : null);
        Map<String, Object> before = currentVRankPolicy(rank);
        if (!request.expectedRevision().equals(before.get("policyRevision"))) {
            // Older tickets already hold the same rank lock. Match their original field set on replay.
            var legacy = new LinkedHashMap<>(before);
            legacy.remove(VRankSalaryService.POLICY_FIELD);
            boolean beforeSalary = request.expectedRevision().equals(vRankPolicyRevision(legacy));
            PURCHASE_RANK_FIELDS.forEach(legacy::remove);
            boolean beforePurchase = (field == null || !PURCHASE_RANK_FIELDS.contains(field))
                    && request.expectedRevision().equals(vRankPolicyRevision(legacy));
            if (!A2ReplayContext.isReplaying() || VRankSalaryService.POLICY_FIELD.equals(field)
                    || !(beforeSalary || beforePurchase)) {
                throw new BizException(409, "VRANK_POLICY_VERSION_CONFLICT");
            }
        }
        Map<String, Object> after = new LinkedHashMap<>(before);
        Map<String, Object> reward = Map.of();
        String value = request.value();
        boolean amplifies;
        if ("threshold".equals(action)) {
            if (field == null || !VRANK_THRESHOLD_FIELDS.contains(field) || request.reward() != null
                    || StringUtils.hasText(request.rewardId())) {
                throw new BizException(422, "VRANK_POLICY_THRESHOLD_INVALID");
            }
            value = normalizeVRankThreshold(rank, field, value);
            after.put(field, "legRank".equals(field) ? value : parseDecimal(value).stripTrailingZeros());
            validateVRankThresholdOrder(orderedThresholds, rank, field, after);
            amplifies = loosensVRankCondition(before, after, field);
        } else if ("reward_add".equals(action) || "reward_update".equals(action)) {
            if (request.reward() == null || StringUtils.hasText(field) || StringUtils.hasText(value)) {
                throw new BizException(422, "VRANK_POLICY_REWARD_INVALID");
            }
            List<Map<String, Object>> rewards = new ArrayList<>(policyRewards(before));
            Map<String, Object> oldReward = Map.of();
            String id;
            if ("reward_update".equals(action)) {
                id = requireText(request.rewardId(), "TEAM_VRANK_REWARD_ID_REQUIRED");
                oldReward = rewards.stream().filter(item -> id.equals(item.get("id"))).findFirst()
                        .orElseThrow(() -> new BizException(422, "TEAM_VRANK_REWARD_NOT_FOUND"));
            } else {
                if (StringUtils.hasText(request.rewardId())) throw new BizException(422, "VRANK_POLICY_REWARD_INVALID");
                var candidate = request.reward();
                id = "vr-" + rank + "-" + requestHash(rank, request.expectedRevision(), candidate.type(),
                        candidate.amount(), candidate.voucherId(), candidate.skuId(), candidate.custom()).substring(0, 32);
            }
            var candidate = request.reward();
            reward = normalizePolicyReward(id, new VRankRewardRequest(candidate.type(), candidate.amount(),
                    candidate.voucherId(), candidate.skuId(), candidate.custom(), null, null), oldReward);
            reward.put("sortOrder", oldReward.getOrDefault("sortOrder", 0));
            amplifies = amplifiesVRankReward(oldReward, reward);
            Map<String, Object> replacement = vRankPolicyRewardFields(reward);
            if (oldReward.isEmpty()) rewards.add(replacement);
            else rewards.set(rewards.indexOf(oldReward), replacement);
            rewards.sort(Comparator.comparingInt(item -> intValue(item.get("sortOrder"), 0)));
            after.put("rewards", rewards);
        } else {
            throw new BizException(422, "VRANK_POLICY_ACTION_INVALID");
        }
        after.put("policyRevision", vRankPolicyRevision(after));
        return new VRankPolicyMutation(rank, action, field, value, reward, before, after, amplifies);
    }

    private Map<String, Object> currentVRankPolicy(String rank) {
        Map<String, Object> row = commissionRepository.lockVRankPolicy(rank);
        if (row.isEmpty()) throw new BizException(422, "TEAM_VRANK_NOT_FOUND");
        return vRankPolicyFields(row, commissionRepository.vRankRewardsForUpdate(rank));
    }

    private List<Map<String, Object>> lockOrderedVRankThresholds(String field) {
        if (field == null || !VRANK_ORDERED_FIELDS.contains(field)) return List.of();
        return VRANK_LEVELS.stream().map(commissionRepository::lockVRankPolicy)
                .filter(row -> !row.isEmpty()).toList();
    }

    private void validateVRankThresholdOrder(List<Map<String, Object>> rows, String rank, String field,
                                             Map<String, Object> after) {
        if (rows.isEmpty()) return;
        requireVRankThresholdOrder(rows, rank, field, vRankOrderValue(after, field));
    }

    private void requireVRankThresholdOrder(List<Map<String, Object>> rows, String rank, String field, long value) {
        if (value <= 0) return;
        long lower = 0;
        long upper = Long.MAX_VALUE;
        for (var row : rows) {
            int position = textValue(row, "v", "").compareToIgnoreCase(rank);
            long neighbor = vRankOrderValue(row, field);
            if (position == 0 || neighbor <= 0) continue;
            if (position > 0) {
                upper = neighbor;
                break;
            }
            lower = neighbor;
        }
        if (value < lower || value > upper) {
            throw new BizException(422, "VRANK_THRESHOLD_ORDER_INVALID");
        }
    }

    private long vRankOrderValue(Map<String, Object> row, String field) {
        return switch (field) {
            // Keep the full int count range below the next rank.
            case "legCount", "legRank" -> hasVRankBranchThreshold(row)
                    ? (VRANK_LEVELS.indexOf(textValue(row, "legRank", "").toUpperCase(Locale.ROOT)) + 1L)
                            * (Integer.MAX_VALUE + 1L) + intValue(row.get("legCount"), 0)
                    : 0;
            default -> decimalValue(row.get(field), BigDecimal.ZERO).longValueExact();
        };
    }

    private boolean hasVRankBranchThreshold(Map<String, Object> row) {
        return intValue(row.get("legCount"), 0) > 0
                && VRANK_LEVELS.contains(textValue(row, "legRank", "").toUpperCase(Locale.ROOT));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> policyRewards(Map<String, Object> policy) {
        return (List<Map<String, Object>>) policy.get("rewards");
    }

    private Map<String, Object> vRankPolicyFields(Map<String, Object> row, List<Map<String, Object>> rewards) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("rank", row.get("v"));
        for (String field : List.of("selfBuy", "teamGv", "directRefs", "legCount")) {
            fields.put(field, decimalValue(row.get(field), BigDecimal.ZERO).stripTrailingZeros());
        }
        fields.put("legRank", textValue(row, "legRank", "NONE").toUpperCase(Locale.ROOT));
        fields.put("rewards", rewards.stream().map(this::vRankPolicyRewardFields).toList());
        for (String field : PURCHASE_RANK_FIELDS) {
            fields.put(field, decimalValue(row.get(field), BigDecimal.ZERO).stripTrailingZeros());
        }
        fields.put(VRankSalaryService.POLICY_FIELD,
                decimalValue(row.get(VRankSalaryService.POLICY_FIELD), BigDecimal.ZERO).stripTrailingZeros());
        fields.put("policyRevision", vRankPolicyRevision(fields));
        return fields;
    }

    private Map<String, Object> vRankPolicyRewardFields(Map<String, Object> reward) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String key : List.of("id", "type", "amount", "voucherId", "skuId", "custom", "sortOrder")) {
            Object value = reward.get(key);
            fields.put(key, value instanceof BigDecimal decimal ? decimal.stripTrailingZeros() : value);
        }
        return fields;
    }

    private String vRankPolicyRevision(Map<String, Object> policy) {
        Map<String, Object> fields = new LinkedHashMap<>(policy);
        fields.remove("policyRevision");
        try {
            return requestHash(JSON_PROBE.writeValueAsString(fields));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("VRANK_POLICY_JSON_WRITE_FAILED", exception);
        }
    }

    private Map<String, Object> vRankPolicyChangedFields(VRankPolicyMutation change, Map<String, Object> policy) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("rank", change.rank());
        if ("threshold".equals(change.action())) {
            if ("legCount".equals(change.field()) || "legRank".equals(change.field())) {
                fields.put("legCount", policy.get("legCount"));
                fields.put("legRank", policy.get("legRank"));
            } else {
                fields.put(change.field(), policy.get(change.field()));
            }
        } else {
            fields.put("reward", policyRewards(policy).stream()
                    .filter(reward -> change.reward().get("id").equals(reward.get("id"))).findFirst().orElse(null));
        }
        return fields;
    }

    private String vRankPolicySummary(Map<String, Object> policy) {
        Map<String, Object> fields = vRankPolicyReviewFields(policy);
        String prefix = policy.get("rank") + " · ";
        if (policy.containsKey("reward")) {
            if (policy.get("reward") == null) return prefix + "尚未配置该奖励";
            return prefix + fields.get("奖励类型") + " " + fields.getOrDefault("金额(USDT)",
                    fields.getOrDefault("数量(UVT)", fields.getOrDefault("代金券",
                    fields.getOrDefault("商品", fields.getOrDefault("自定义内容或原始备注", "")))));
        }
        fields.remove("等级");
        return prefix + fields.entrySet().stream().map(field -> field.getKey() + " " + field.getValue())
                .collect(java.util.stream.Collectors.joining("，"));
    }

    private boolean isPromotionThreshold(String field) {
        return VRANK_ORDERED_FIELDS.contains(field) || "directRefs".equals(field);
    }

    private String vRankPolicyFieldLabel(String field) {
        return switch (field) {
            case "selfBuy" -> "自购算力点";
            case "teamGv" -> "团队算力点";
            case "directRefs" -> "一二级已购人数";
            case "legCount" -> "下级领导者人数";
            case "legRank" -> "下级领导者最低等级";
            case "purchaseL1Rate" -> "好友购买一级比例";
            case "purchaseL2Rate" -> "好友购买二级比例";
            case VRankSalaryService.POLICY_FIELD -> "月薪(USDT)";
            default -> throw new IllegalArgumentException("Unknown V-rank policy field: " + field);
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> vRankPolicyReviewFields(Map<String, Object> policy) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("等级", policy.get("rank"));
        for (String field : List.of("selfBuy", "teamGv", "directRefs", "legCount", "legRank",
                "purchaseL1Rate", "purchaseL2Rate", VRankSalaryService.POLICY_FIELD)) {
            if (!policy.containsKey(field)) continue;
            String label = vRankPolicyFieldLabel(field);
            Object value = policy.get(field);
            if (PURCHASE_RANK_FIELDS.contains(field)) {
                value = ((BigDecimal) value).movePointRight(2).stripTrailingZeros().toPlainString() + "%";
            }
            fields.put(label, "NONE".equals(value) ? "未设置"
                    : value instanceof BigDecimal decimal ? decimal.toPlainString() : value);
        }
        if (policy.containsKey("reward")) {
            if (policy.get("reward") == null) {
                fields.put("奖励", "尚未配置");
                return fields;
            }
            Map<String, Object> reward = (Map<String, Object>) policy.get("reward");
            String type = String.valueOf(reward.get("type")).trim().toLowerCase(Locale.ROOT);
            fields.put("奖励编号", reward.get("id"));
            fields.put("奖励类型", switch (type) {
                case "usdt" -> "USDT 现金";
                case "uvt" -> "UVT 代币";
                case "voucher" -> "代金券";
                case "sku" -> "商品";
                case "custom" -> "自定义";
                default -> type;
            });
            Object amount = reward.get("amount");
            if (amount != null) fields.put("usdt".equals(type) ? "金额(USDT)" : "uvt".equals(type) ? "数量(UVT)" : "展示金额",
                    decimalValue(amount, BigDecimal.ZERO).toPlainString());
            if (reward.get("voucherId") != null) fields.put("代金券", reward.get("voucherId"));
            if (reward.get("skuId") != null) fields.put("商品", reward.get("skuId"));
            if (reward.get("custom") != null) fields.put("自定义内容或原始备注", reward.get("custom"));
            fields.put("排序", reward.get("sortOrder"));
            fields.put("受益人", "晋升用户本人");
        }
        return fields;
    }

    private boolean loosensVRankCondition(Map<String, Object> before, Map<String, Object> after, String field) {
        if (VRankSalaryService.POLICY_FIELD.equals(field) || PURCHASE_RANK_FIELDS.contains(field)) {
            return ((BigDecimal) after.get(field)).compareTo((BigDecimal) before.get(field)) > 0;
        }
        if (!"legCount".equals(field) && !"legRank".equals(field)) {
            return decimalValue(after.get(field), BigDecimal.ZERO).compareTo(decimalValue(before.get(field), BigDecimal.ZERO)) < 0;
        }
        int oldCount = intValue(before.get("legCount"), 0);
        int newCount = intValue(after.get("legCount"), 0);
        if (oldCount == 0) return false;
        if (newCount == 0) return true;
        int oldRank = VRANK_LEVELS.indexOf(before.get("legRank"));
        int newRank = VRANK_LEVELS.indexOf(after.get("legRank"));
        if (newRank < 0) return false;
        if (oldRank < 0) return true;
        return newCount < oldCount || newRank < oldRank;
    }

    private Map<String, Object> normalizePolicyReward(
            String id, VRankRewardRequest request, Map<String, Object> before) {
        Map<String, Object> reward = normalizeReward(id, request);
        if (isFundRewardItem(reward) && String.valueOf(reward.get("type")).equalsIgnoreCase(String.valueOf(before.get("type")).trim())
                && before.get("custom") != null) {
            reward.put("custom", before.get("custom"));
        }
        return reward;
    }

    private boolean amplifiesVRankReward(Map<String, Object> before, Map<String, Object> after) {
        if (!isFundRewardItem(after)) return false;
        if (!isFundRewardItem(before)) return true;
        BigDecimal oldAmount = decimalValue(before.get("amount"), BigDecimal.ZERO);
        BigDecimal newAmount = decimalValue(after.get("amount"), BigDecimal.ZERO);
        String oldType = String.valueOf(before.get("type")).trim().toLowerCase(Locale.ROOT);
        String newType = String.valueOf(after.get("type")).trim().toLowerCase(Locale.ROOT);
        if (oldType.equals(newType)) return newAmount.compareTo(oldAmount) > 0;
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        BigDecimal rate = coverage == null ? null : coverage.nexUsdRate();
        if (rate == null || rate.signum() <= 0) throw new BizException(503, "VRANK_REWARD_VALUATION_UNAVAILABLE");
        BigDecimal oldUsdt = "uvt".equals(oldType) ? oldAmount.multiply(rate) : oldAmount;
        BigDecimal newUsdt = "uvt".equals(newType) ? newAmount.multiply(rate) : newAmount;
        return newUsdt.compareTo(oldUsdt) > 0;
    }

    public ApiResult<Map<String, Object>> updateVRankThreshold(
            String rank, String field, String idempotencyKey, TeamCommissionConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return executeIdempotent(
                "F1_VRANK_THRESHOLD_UPDATE",
                idempotencyKey,
                vRankRequestHash(request.expectedRevision(), "threshold", rank, field, request.value(), request.reason(), actor(request.operator())),
                () -> updateVRankThresholdInternal(rank, field, idempotencyKey, request));
    }

    private ApiResult<Map<String, Object>> updateVRankThresholdInternal(
            String rank, String field, String idempotencyKey, TeamCommissionConfigUpdateRequest request) {
        String rankCode = requireVRank(rank).v();
        String normalizedField = requireText(field, "TEAM_VRANK_FIELD_REQUIRED");
        if (!VRANK_THRESHOLD_FIELDS.contains(normalizedField)) {
            throw new IllegalArgumentException("Unsupported F1 V-Rank threshold field");
        }
        String value = normalizeVRankThreshold(rankCode, normalizedField, request.value());
        Object businessValue = vRankThresholdBusinessValue(normalizedField, value);
        ApiResult<Map<String, Object>> policyLock = rejectIfVRankPolicyLocked(rankCode);
        if (policyLock != null) return policyLock;
        var orderedThresholds = lockOrderedVRankThresholds(normalizedField);
        Map<String, Object> before = currentVRankPolicy(rankCode);
        requireDirectVRankPolicyRevision(before, request.expectedRevision());
        String oldValue = "legRank".equals(normalizedField) ? String.valueOf(before.get(normalizedField))
                : decimalValue(before.get(normalizedField), BigDecimal.ZERO).toPlainString();
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put(normalizedField, "legRank".equals(normalizedField) ? value : parseDecimal(value).stripTrailingZeros());
        validateVRankThresholdOrder(orderedThresholds, rankCode, normalizedField, after);
        if (loosensVRankCondition(before, after, normalizedField)) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        if (!commissionRepository.updateVRankThreshold(rankCode, normalizedField, businessValue)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "VRANK_BUSINESS_TABLE_UPDATE_FAILED");
        }
        String resourceId = "nx_v_rank_config:" + rankCode + "." + normalizedField;
        Map<String, Object> detail = new LinkedHashMap<>(Map.of(
                "rank", rankCode,
                "field", normalizedField,
                "oldValue", oldValue,
                "newValue", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        if (isPromotionThreshold(normalizedField)) {
            detail.put("delta", rankCode + " · " + vRankPolicyFieldLabel(normalizedField)
                    + " " + oldValue + " → " + value);
        }
        audit("F_TEAM_VRANK_THRESHOLD_CHANGED", resourceId, actor(request.operator()), detail,
                VRankSalaryService.POLICY_FIELD.equals(normalizedField));
        Map<String, Object> response = ranks().getData();
        response.put("updated", Map.of("key", rankCode + "." + normalizedField, "source", "nx_v_rank_config", "oldValue", oldValue, "newValue", value));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> addVRankReward(String rank, String idempotencyKey, VRankRewardRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return executeIdempotent(
                "F1_VRANK_REWARD_ADD",
                idempotencyKey,
                vRankRequestHash(request.expectedRevision(),
                        "add", rank, request.type(), request.amount(), request.voucherId(),
                        request.skuId(), request.custom(), request.reason(), actor(request.operator())),
                () -> addVRankRewardInternal(rank, idempotencyKey, request));
    }

    private ApiResult<Map<String, Object>> addVRankRewardInternal(
            String rank, String idempotencyKey, VRankRewardRequest request) {
        VRankSeed seed = requireVRank(rank);
        ApiResult<Map<String, Object>> policyLock = rejectIfVRankPolicyLocked(seed.v());
        if (policyLock != null) return policyLock;
        Map<String, Object> beforePolicy = currentVRankPolicy(seed.v());
        requireDirectVRankPolicyRevision(beforePolicy, request.expectedRevision());
        Map<String, Object> item = normalizeReward(nextRewardId(seed.v()), request);
        if (isFundRewardItem(item)) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        if (!commissionRepository.addVRankReward(seed.v(), item)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "VRANK_REWARD_BUSINESS_TABLE_INSERT_FAILED");
        }
        audit("F_TEAM_VRANK_REWARD_ADDED", rewardResourceId(seed.v(), String.valueOf(item.get("id"))), actor(request.operator()), Map.of(
                "rank", seed.v(),
                "reward", item,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = ranks().getData();
        response.put("updated", Map.of("rank", seed.v(), "reward", item));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> updateVRankReward(
            String rank, String rewardId, String idempotencyKey, VRankRewardRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return executeIdempotent(
                "F1_VRANK_REWARD_UPDATE",
                idempotencyKey,
                vRankRequestHash(request.expectedRevision(),
                        "update", rank, rewardId, request.type(), request.amount(), request.voucherId(),
                        request.skuId(), request.custom(), request.reason(), actor(request.operator())),
                () -> updateVRankRewardInternal(rank, rewardId, idempotencyKey, request));
    }

    private ApiResult<Map<String, Object>> updateVRankRewardInternal(
            String rank, String rewardId, String idempotencyKey, VRankRewardRequest request) {
        VRankSeed seed = requireVRank(rank);
        String id = requireText(rewardId, "TEAM_VRANK_REWARD_ID_REQUIRED");
        ApiResult<Map<String, Object>> policyLock = rejectIfVRankPolicyLocked(seed.v());
        if (policyLock != null) return policyLock;
        Map<String, Object> policy = currentVRankPolicy(seed.v());
        requireDirectVRankPolicyRevision(policy, request.expectedRevision());
        Map<String, Object> before = policyRewards(policy).stream()
                .filter(item -> id.equals(item.get("id"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("F1 V-Rank reward not found"));
        Map<String, Object> item = normalizePolicyReward(id, request, before);
        if (amplifiesVRankReward(before, item)) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        if (!commissionRepository.updateVRankReward(seed.v(), id, item)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "VRANK_REWARD_BUSINESS_TABLE_UPDATE_FAILED");
        }
        audit("F_TEAM_VRANK_REWARD_CHANGED", rewardResourceId(seed.v(), id), actor(request.operator()), Map.of(
                "rank", seed.v(),
                "rewardId", id,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = ranks().getData();
        response.put("updated", Map.of("rank", seed.v(), "rewardId", id));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> removeVRankReward(
            String rank, String rewardId, String idempotencyKey, VRankRewardRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return executeIdempotent(
                "F1_VRANK_REWARD_REMOVE",
                idempotencyKey,
                vRankRequestHash(request.expectedRevision(),
                        "remove", rank, rewardId, request.type(), request.amount(), request.voucherId(),
                        request.skuId(), request.custom(), request.reason(), actor(request.operator())),
                () -> removeVRankRewardInternal(rank, rewardId, idempotencyKey, request));
    }

    private ApiResult<Map<String, Object>> removeVRankRewardInternal(
            String rank, String rewardId, String idempotencyKey, VRankRewardRequest request) {
        VRankSeed seed = requireVRank(rank);
        String id = requireText(rewardId, "TEAM_VRANK_REWARD_ID_REQUIRED");
        ApiResult<Map<String, Object>> policyLock = rejectIfVRankPolicyLocked(seed.v());
        if (policyLock != null) return policyLock;
        Map<String, Object> policy = currentVRankPolicy(seed.v());
        requireDirectVRankPolicyRevision(policy, request.expectedRevision());
        boolean exists = policyRewards(policy).stream()
                .anyMatch(item -> id.equals(String.valueOf(item.get("id"))));
        if (!exists) {
            throw new IllegalArgumentException("F1 V-Rank reward not found");
        }
        if (!commissionRepository.deleteVRankReward(seed.v(), id)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "VRANK_REWARD_BUSINESS_TABLE_DELETE_FAILED");
        }
        audit("F_TEAM_VRANK_REWARD_REMOVED", rewardResourceId(seed.v(), id), actor(request.operator()), Map.of(
                "rank", seed.v(),
                "rewardId", id,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = ranks().getData();
        response.put("updated", Map.of("rank", seed.v(), "rewardId", id));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateConfig(String idempotencyKey, TeamCommissionConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        // The writer trims the key before it writes, so the receipt has to bind the same canonical key;
        // otherwise a key sent with surrounding whitespace writes successfully without an origin.
        String bindingKey = request.key() == null ? null : request.key().trim();
        return executeBound(
                "F_TEAM_CONFIG_UPDATE",
                idempotencyKey,
                request.expectedMaterialRevision() == null
                        ? requestHash("config", request.key(), request.value(), request.reason(), actor(request.operator()))
                        : requestHash("config", request.key(), request.value(), request.reason(), actor(request.operator()), request.expectedMaterialRevision()),
                resolveReadAuthority(bindingKey),
                bindingKey,
                () -> updateConfigInternal(idempotencyKey, request));
    }

    private ApiResult<Map<String, Object>> updateConfigInternal(
            String idempotencyKey, TeamCommissionConfigUpdateRequest request) {
        String key = requireText(request.key(), "TEAM_CONFIG_KEY_REQUIRED");
        if (Set.of("F.royalty.minPayout", "F.peer.rate").contains(key)) {
            return ApiResult.fail(409, "F2_PARAMETER_NOT_CONSUMED");
        }
        // service 层二次精确校验(A1 批1a 修复4):ACTIVE_KEYS + UI keys 全覆盖,动态 key 前缀兜底,防跨域越权(如持 F2 改 F4)。
        String requiredCode = resolvePermissionCode(key);
        if (requiredCode != null && !A2ReplayContext.isReplaying()) {
            Long adminId = parseAdminIdFromContext();
            if (adminId == null) {
                return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
            }
            if (!permissionCache.getPermissionCodes(adminId).contains(requiredCode)) {
                return ApiResult.fail(403, "PERMISSION_DENIED");
            }
        }
        rejectSunsetKey(key);
        if (!ACTIVE_KEYS.contains(key)) {
            return updateUiConfig(idempotencyKey, request, key);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "team_config", key) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        BigDecimal oldValue = currentValue(key);
        BigDecimal newValue = normalizeValue(key, request.value());
        requirePayoutIncreaseCoverage(loosensPayoutControl(key, oldValue, newValue));
        String configKey = configKey(key);
        configFacade.upsertAdminValue(configKey, newValue.toPlainString(), "NUMBER", "team", "F domain team commission policy");
        Long settlementConfigVersion = bumpLeadershipPoolConfigVersion(key);
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("key", key);
        auditDetail.put("oldValue", oldValue);
        auditDetail.put("newValue", newValue);
        auditDetail.put("reason", request.reason().trim());
        auditDetail.put("idempotencyKey", idempotencyKey.trim());
        if (settlementConfigVersion != null) auditDetail.put("settlementConfigVersion", settlementConfigVersion);
        audit("F_TEAM_POLICY_CHANGED", configKey, actor(request.operator()), auditDetail);
        Map<String, Object> response = overview().getData();
        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("key", key);
        updated.put("configKey", configKey);
        updated.put("oldValue", oldValue);
        updated.put("newValue", newValue);
        if (settlementConfigVersion != null) updated.put("settlementConfigVersion", settlementConfigVersion);
        response.put("updated", updated);
        return ApiResult.ok(response);
    }

    private Long parseAdminIdFromContext() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getPrincipal() == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(authentication.getPrincipal()));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private ApiResult<Map<String, Object>> updateUiConfig(
            String idempotencyKey, TeamCommissionConfigUpdateRequest request, String key) {
        if ("F.leaderboard.minUsd".equals(key)) {
            return ApiResult.fail(409, "F4_LEADERBOARD_MIN_USD_RETIRED_USE_COMPUTE_POINTS");
        }
        var sevenPolicy=directPolicies==null?null:directPolicies.getIfAvailable();
        boolean affectsSeven=key.startsWith("F.unilevel.")||key.startsWith("F.influence.")||key.startsWith("F.promo.")||"F.cooldown".equals(key);
        if(affectsSeven&&sevenPolicy!=null)sevenPolicy.lockSevenLayerRevision();
        if (Set.of("F.royalty.minPayout", "F.peer.rate").contains(key)) {
            return ApiResult.fail(409, "F2_PARAMETER_NOT_CONSUMED");
        }
        // A1 批1a 修复4:UI keys 跨域越权收敛(原仅 ACTIVE_KEYS 二次校验,UI keys 跳过 → 持 F2 可改 F4)。
        String requiredCode = resolvePermissionCode(key);
        if (requiredCode != null && !A2ReplayContext.isReplaying()) {
            Long adminId = parseAdminIdFromContext();
            if (adminId == null) {
                return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
            }
            if (!permissionCache.getPermissionCodes(adminId).contains(requiredCode)) {
                return ApiResult.fail(403, "PERMISSION_DENIED");
            }
        }
        Optional<String> commissionEventId = commissionStatusEventId(key);
        if (commissionEventId.isPresent()) {
            return updateCommissionEventStatus(idempotencyKey, request, key, commissionEventId.get());
        }
        if (isUnilevelRuleKey(key)) {
            return updateUnilevelRule(idempotencyKey, request, key);
        }
        // A1 批2b 修复2:F.pool.votes.V{n} → 写业务表 nx_v_rank_config.leadership_votes。
        if (isVRankVoteKey(key)) {
            return updateVRankVotes(idempotencyKey, request, key);
        }
        // A1 批2b 修复3:F.ambassador.{label}.status → 写业务表 nx_team_ambassador_application.status。
        if (isAmbassadorStatusKey(key)) {
            return updateAmbassadorStatus(idempotencyKey, request, key);
        }
        if (isQuotaTierKey(key)) {
            return updateQuotaTier(idempotencyKey, request, key);
        }
        if (isQuotaRecycleKey(key)) {
            return recycleQuotaUsage(idempotencyKey, request, key);
        }
        if (isLeaderboardMemberStatusKey(key)) {
            return updateLeaderboardMemberStatus(idempotencyKey, request, key);
        }
        // A1 批2b 修复4:F.leaderboard.period.status=disqualified → INSERT 业务表 nx_team_leaderboard_action 流水。
        if (isLeaderboardPeriodStatusKey(key)) {
            return updateLeaderboardPeriodStatus(idempotencyKey, request, key);
        }
        if (!UI_CONFIG_KEYS.contains(key)) {
            throw new IllegalArgumentException("Unsupported F team UI config key");
        }
        boolean binaryPayoutControl = isBinaryPayoutControlKey(key);
        // F3 risk reductions remain available during pending approval. Replay rechecks the bound original value.
        if (!binaryPayoutControl && !A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "ui_config", key) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String value = normalizeUiValue(request.value());
        validateUiConfig(key, value);
        if ("F.leaderboard.paused".equals(key)) {
            if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
                return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
            }
            if (request.reason() == null || request.reason().trim().length() < 8 || request.reason().trim().length() > 200) {
                return ApiResult.fail(400, "REASON_REQUIRED");
            }
            leadershipPoolService.lockLeaderboardMaintenance();
        }
        // F.cooldown 使用引擎消费者读取的单一权威键，避免 UI 镜像键与业务键双写分叉。
        String configKey = uiConfigStorageKey(key);
        String oldValue = (binaryPayoutControl || "F.leaderboard.paused".equals(key)
                ? configFacade.activeValueForUpdate(configKey) : configFacade.activeValue(configKey))
                .orElseGet(() -> uiConfigDefault(key));
        int binaryControlChange = binaryPayoutControl ? compareBinaryPayoutControl(key, oldValue, value) : 0;
        if (binaryPayoutControl && A2ReplayContext.isReplaying()
                && !oldValue.equals(request.expectedValue())) {
            return ApiResult.fail(409, "F3_CONFIG_STALE");
        }
        if (binaryControlChange > 0) {
            if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
                return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
            }
            String block = BinarySettlementPolicyProvider.currentCoverageBlock(coverageFacade.snapshot());
            if (block != null) return ApiResult.fail(422, block);
        }
        // A2 F4 提案在服务端绑定发起时原值；回放时只对本类 F4 配置键比对，
        // 不一致保持 pending 且不写业务值。历史/在途票没有 expectedValue 时维持原行为。
        if (A2ReplayContext.isReplaying() && isF4StoredUiConfigKey(key) && request.expectedValue() != null
                && !request.expectedValue().equals(oldValue)) {
            return ApiResult.fail(409, "F4_CONFIG_STALE");
        }
        String effectiveOldValue = projectLegacyUiValue(key, oldValue);
        LeaderboardPauseSnapshotService.State pauseChange = null;
        if ("F.leaderboard.paused".equals(key)) {
            if (pauseSnapshots == null) throw new BizException(503, "F4_LEADERBOARD_SNAPSHOT_READ_FAILED");
            boolean wasPaused = LeaderboardPauseSnapshotService.paused(oldValue);
            boolean nextPaused = "on".equalsIgnoreCase(value);
            if (wasPaused == nextPaused) return ApiResult.fail(409, nextPaused ? "F4_LEADERBOARD_ALREADY_PAUSED" : "F4_LEADERBOARD_ALREADY_LIVE");
            if (nextPaused) pauseChange = pauseSnapshots.capture();
            else {
                pauseChange = pauseSnapshots.current();
                pauseSnapshots.resume();
            }
        }
        requirePayoutIncreaseCoverage(loosensPayoutControlUiKey(configFacade, key, effectiveOldValue, value));
        String persistedValue;
        if ("F.cooldown".equals(key)) {
            persistedValue = String.valueOf(
                    parseDecimal(value.replaceAll("[^0-9].*$", ""), BigDecimal.ZERO).intValueExact());
        } else if ("F.pool.settleCron".equals(key)) {
            persistedValue = LeadershipPoolSettleScheduler.normalizeWeeklyCron(value);
        } else if ("F.pool.ratio".equals(key)) {
            persistedValue = LeadershipPoolConfigGuard.canonicalConfiguredPercent(value);
        } else if ("F.binary.matchRate".equals(key)) {
            persistedValue = BinarySettlementPolicyProvider.normalizeMatchRate(value).movePointRight(2).toPlainString() + "%";
        } else if ("F.binary.threshold".equals(key)) {
            persistedValue = BinarySettlementPolicyProvider.normalizeThreshold(value).toPlainString();
        } else if ("F.binary.paused".equals(key) || AUTO_SETTLE_UI_KEY.equals(key)) {
            persistedValue = Boolean.TRUE.equals(BinarySettlementPolicyProvider.parsePaused(value)) ? "on" : "off";
        } else if (PLATFORM_CAP_PCT_UI_KEY.equals(key)) {
            persistedValue = BinarySettlementPolicyProvider.parsePlatformCapPct(value).toPlainString() + "%";
        } else {
            persistedValue = value;
        }
        String effectiveValue = binaryPayoutControl || "F.binary.paused".equals(key) ? persistedValue : value;
        boolean changed = !binaryPayoutControl || binaryControlChange != 0;
        if (changed) {
            configFacade.upsertAdminValue(configKey, persistedValue, "TEXT", "team", "F domain authoritative policy state");
            if (AUTO_SETTLE_UI_KEY.equals(key) && "on".equals(persistedValue)) {
                configFacade.upsertAdminValue(BinarySettlementPolicyProvider.AUTO_ENABLED_AT_UTC_KEY,
                        java.time.Instant.now().toString(), "TEXT", "team", "F3 automatic settlement activation instant");
            }
        }
        if(affectsSeven&&sevenPolicy!=null)sevenPolicy.bumpSevenLayerRevision();
        // F4 发布即校验(简报 #48):F.pool.* 的 configVersion 是 LeadershipPoolConfigGuard 的
        // 生效信号,必须整组通过权威预检才允许推进。此前任一次 F.pool.* 写入都会 bump 版本,
        // 于是「版本已为 4 但比例缺失」的部分配置被读成已发布态。
        // 这里在 bump 之前复用结算边界的同一 requireValid() 整组预检:不过则不推进版本,
        // 部分配置绝不进入生效态;值本身仍落库,运营才能逐项补齐(硬拒写会让整组永远无法配齐)。
        // 结算链路独立 fail-closed,不依赖此版本号。
        String settlementConfigIncompleteKey = key.startsWith("F.pool.") ? leadershipPoolConfigIncompleteKey() : null;
        Long settlementConfigVersion = settlementConfigIncompleteKey == null ? bumpLeadershipPoolConfigVersion(key) : null;
        postCommissionLedgerIfStatusChanged(key, effectiveValue);
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("key", key);
        auditDetail.put("oldValue", oldValue);
        auditDetail.put("newValue", effectiveValue);
        if ("F.leaderboard.minComputePoints".equals(key)) {
            auditDetail.put("rankingMetric", LeaderboardComputePoints.METRIC);
        }
        auditDetail.put("reason", request.reason().trim());
        auditDetail.put("idempotencyKey", idempotencyKey.trim());
        if (settlementConfigVersion != null) auditDetail.put("settlementConfigVersion", settlementConfigVersion);
        if (settlementConfigIncompleteKey != null) auditDetail.put("settlementConfigIncompleteKey", settlementConfigIncompleteKey);
        if (pauseChange != null) {
            auditDetail.put("pauseSnapshotId", pauseChange.id());
            auditDetail.put("pauseCapturedAt", pauseChange.capturedAt());
            auditDetail.put("pauseSnapshotState", pauseChange.mode());
        }
        if (changed) {
            audit("F_TEAM_UI_CONFIG_CHANGED", configKey, actor(request.operator()), auditDetail, pauseChange != null);
            publishApprovedUiConfigOutbox(key, oldValue, effectiveValue, request, pauseChange);
        }
        Map<String, Object> response = overview().getData();
        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("key", key);
        updated.put("configKey", configKey);
        updated.put("oldValue", oldValue);
        updated.put("newValue", effectiveValue);
        if (settlementConfigVersion != null) updated.put("settlementConfigVersion", settlementConfigVersion);
        if (settlementConfigIncompleteKey != null) {
            updated.put("settlementConfigIncompleteKey", settlementConfigIncompleteKey);
            updated.put("settlementConfigIncompleteReason", "F4_SETTLEMENT_CONFIG_INCOMPLETE");
        }
        response.put("updated", updated);
        return ApiResult.ok(response);
    }

    /**
     * F4 发布即校验:返回第一个仍不可执行的 F.pool.* 键,整组通过时返回 null。
     *
     * <p>复用结算边界的同一权威解析器,不另造一套浏览器可绕过的宽松判断。判定顺序固定为
     * 版本/比例/门槛/月度 cap/结算周期,便于运营按同一顺序补齐。这里只报告第一个缺项
     * (不暴露整组指纹),既让错误可定位,也不把资金配置细节外泄到响应体。</p>
     */
    private String leadershipPoolConfigIncompleteKey() {
        try {
            new LeadershipPoolConfigGuard(configFacade).requireValid();
            return null;
        } catch (LeadershipPoolConfigGuard.ConfigUnavailableException failure) {
            return failure.key().replaceFirst("^team\\.ui\\.", "");
        }
    }

    private Long bumpLeadershipPoolConfigVersion(String key) {
        if (key == null || !key.startsWith("F.pool.")) return null;
        String versionKey = LeadershipPoolConfigGuard.VERSION_KEY;
        long previous = configFacade.activeValueForUpdate(versionKey).map(value -> {
            try {
                return Math.max(0L, Long.parseLong(value.trim()));
            } catch (NumberFormatException ex) {
                return 0L;
            }
        }).orElse(0L);
        long next;
        try {
            next = Math.addExact(previous, 1L);
        } catch (ArithmeticException ex) {
            throw new IllegalStateException("F4_SETTLEMENT_CONFIG_VERSION_EXHAUSTED", ex);
        }
        configFacade.upsertAdminValue(
                versionKey, Long.toString(next), "NUMBER", "team",
                "F4 leadership pool authoritative configuration version");
        return next;
    }

    private ApiResult<Map<String, Object>> updateUnilevelRule(
            String idempotencyKey,
            TeamCommissionConfigUpdateRequest request,
            String key) {
        if (!isUnilevelRuleKey(key)) return ApiResult.fail(422, "F2_UNILEVEL_KEY_INVALID");
        String value = normalizeUiValue(request.value());
        var sevenPolicy=directPolicies==null?null:directPolicies.getIfAvailable();
        if(sevenPolicy!=null)sevenPolicy.lockSevenLayerRevision();
        int layerNo = unilevelLayerNo(key);
        requireUnilevelBaseRateEditable(configFacade, key, true);
        if (layerNo == 1 && !key.startsWith("F.unilevel.nex.")) {
            return ApiResult.fail(422, "F2_L1_DIRECT_RATE_FIXED_AT_10_PERCENT");
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "unilevel_rule", "L" + layerNo) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String field = key.startsWith("F.unilevel.nex.") ? "nexPerUsd" : "usdtRate";
        if(layerNo==1&&"nexPerUsd".equals(field)&&sevenPolicy!=null&&sevenPolicy.sevenLayerActive(sevenPolicy.now())&&sevenPolicy.at(sevenPolicy.now()).schemaVersion()==2&&sevenPolicy.at(sevenPolicy.now()).purchase().enabled())return ApiResult.fail(409,"L1_LEGACY_NEX_READ_ONLY_DURING_SPLIT");
        Object businessValue = "usdtRate".equals(field)
                ? unilevelUsdtRate(value)
                : parseDecimal(value, BigDecimal.ZERO);
        String oldValue = unilevelRuleValue(commissionRepository, key);
        requirePayoutIncreaseCoverage(
                loosensPayoutControlUiKey(configFacade, key, unilevelComparisonValue(key, oldValue), value));
        if (!commissionRepository.updateUnilevelRule(layerNo, field, businessValue)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "UNILEVEL_RULE_BUSINESS_TABLE_UPDATE_FAILED");
        }
        if(sevenPolicy!=null)sevenPolicy.bumpSevenLayerRevision();
        String resourceId = "nx_commission_rule:UNILEVEL:L" + layerNo + "." + field;
        audit("F_TEAM_UNILEVEL_RULE_CHANGED", resourceId, actor(request.operator()), Map.of(
                "key", key,
                "field", field,
                "oldValue", oldValue,
                "newValue", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = rates().getData();
        response.put("updated", Map.of("key", key, "source", "nx_commission_rule", "oldValue", oldValue, "newValue", value));
        return ApiResult.ok(response);
    }

    public static void requireUnilevelBaseRateEditable(PlatformConfigFacade config, String key, boolean currentRead) {
        if (Set.of("F.unilevel.L1", "F.unilevel.L2").contains(key)
                && config != null && PurchaseRankPolicy.cutover(config, currentRead) != null) {
            throw new BizException(422, "F2_PURCHASE_RATE_SET_BY_BENEFICIARY_RANK_IN_F1");
        }
    }

    /** Shared input boundary for the A2 proposal and its eventual execution. */
    public static List<Map<String, Object>> unilevelBootstrapLayerRates(
            TeamCommissionConfigUpdateRequest.UnilevelBootstrap request) {
        return unilevelBootstrapLayerRates(request, true);
    }

    public static List<Map<String, Object>> unilevelBootstrapLayerRates(
            TeamCommissionConfigUpdateRequest.UnilevelBootstrap request, boolean fixedL1) {
        List<Map<String, Object>> rows = new ArrayList<>(7);
        for (var layer : request.layers()) {
            BigDecimal usdtPct;
            BigDecimal usdtRate;
            BigDecimal nexPerUsd;
            try {
                usdtPct = parseDecimal(layer.usdtPct(), null);
                usdtRate = percentPointRatio(usdtPct);
                nexPerUsd = parseDecimal(layer.nexPerUsd(), null)
                        .setScale(6, RoundingMode.UNNECESSARY);
                if (nexPerUsd.precision() - nexPerUsd.scale() > 12) {
                    throw new ArithmeticException("UVT coefficient exceeds DECIMAL(18,6)");
                }
            } catch (ArithmeticException | IllegalArgumentException invalid) {
                throw new BizException(422, "F2_UNILEVEL_BOOTSTRAP_INVALID");
            }
            rows.add(Map.of("level", "L" + layer.layerNo(), "usdtPct", usdtPct, "nexReward", nexPerUsd, "usdtRate", usdtRate));
        }
        // Reuse the exact L1-L7 completeness, L1=10%, USDT 0-100 and UVT >= 0 checks.
        try {
            UnilevelCommissionService.requireCompleteLayerRates(rows, fixedL1);
        } catch (BizException invalid) {
            throw new BizException(422, invalid.getMessage());
        }
        return rows;
    }

    /**
     * The only first-configuration path for an empty F2 rule table. The operator must submit
     * every layer and both values explicitly; no old backup or default rate is used.
     */
    private Map<String, Object> initializeUnilevelRules(Map<String, Object> params, AuditReplayContext context) {
        if (!A2ReplayContext.isReplaying() || A2ReplayContext.operationId() == null) {
            throw new BizException(403, "A2_CONFIRMATION_REQUIRED");
        }
        var request = TeamCommissionConfigUpdateRequest.UnilevelBootstrap.from(params);
        var sevenPolicy = directPolicies == null ? null : directPolicies.getIfAvailable();
        if (sevenPolicy != null) {
            sevenPolicy.lockSevenLayerRevision();
            var policyTime = sevenPolicy.now();
            if (sevenPolicy.sevenLayerActive(policyTime)
                    && sevenPolicy.at(policyTime).schemaVersion() == 2
                    && sevenPolicy.at(policyTime).purchase().enabled()) {
                throw new BizException(409, "L1_LEGACY_NEX_READ_ONLY_DURING_SPLIT");
            }
        }
        // The existing rows are the initial-state proof; do not use a global F policy version.
        if (!commissionRepository.lockAllUnilevelRules().isEmpty()) {
            throw new BizException(409, "F2_UNILEVEL_RULES_ALREADY_CONFIGURED");
        }
        List<Map<String, Object>> rows = unilevelBootstrapLayerRates(request,
                configFacade == null || PurchaseRankPolicy.cutover(configFacade, true) == null);
        requirePayoutIncreaseCoverage(true);
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            BigDecimal usdtRate = (BigDecimal) row.get("usdtRate");
            if (!commissionRepository.insertUnilevelRule(
                    request.layers().get(index).layerNo(), usdtRate, (BigDecimal) row.get("nexReward"))) {
                throw new BizException(409, "F2_UNILEVEL_BOOTSTRAP_WRITE_FAILED");
            }
        }
        if (sevenPolicy != null) {
            sevenPolicy.bumpSevenLayerRevision();
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("layers", request.layers());
        detail.put("reason", context.reason());
        detail.put("idempotencyKey", context.idempotencyKey());
        detail.put("operationId", A2ReplayContext.operationId());
        audit("F_TEAM_UNILEVEL_RULE_CHANGED", "unilevel_rules/current", context.operator(), detail, true);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("initialized", true);
        response.put("layers", request.layers());
        response.put("source", "nx_commission_rule");
        return response;
    }

    /**
     * A1 批2b 修复2:F4 票权(领导池权重)写业务表 nx_v_rank_config.leadership_votes。
     * F.pool.votes.V{n} → 解析 V{n} → UPDATE leadership_votes WHERE rank_code=V{n}。
     * 票权权重放大头部分润,B1 资金护栏 loosensPayoutControl 不直连(权重非比例/阈值,业务复杂度留后续);
     * 当前策略：调高票权按放大处理，要求通过 B1 覆盖率检查。
     */
    private ApiResult<Map<String, Object>> updateVRankVotes(
            String idempotencyKey,
            TeamCommissionConfigUpdateRequest request,
            String key) {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "v_rank_votes", key) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String value = normalizeUiValue(request.value());
        int votes = parseDecimal(value, BigDecimal.valueOf(-1)).setScale(0, RoundingMode.DOWN).intValueExact();
        if (votes < 0 || votes > 1_000_000) {
            throw new IllegalArgumentException("F_TEAM_VOTES_OUT_OF_RANGE");
        }
        String rankCode = key.substring("F.pool.votes.".length());
        Map<String, Object> before = vrankRows().stream()
                .filter(row -> rankCode.equals(row.get("v")))
                .findFirst()
                .orElse(Map.of());
        String oldValue = String.valueOf(before.getOrDefault("votes", "0"));
        requirePayoutIncreaseCoverage(votes > parseIntSafe(oldValue, 0));
        if (!commissionRepository.updateVRankLeadershipVotes(rankCode, votes)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "VRANK_VOTES_BUSINESS_TABLE_UPDATE_FAILED");
        }
        String resourceId = "nx_v_rank_config:" + rankCode + ".leadership_votes";
        audit("F_TEAM_VRANK_VOTES_CHANGED", resourceId, actor(request.operator()), Map.of(
                "key", key,
                "rankCode", rankCode,
                "oldValue", oldValue,
                "newValue", votes,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_v_rank_config", "oldValue", oldValue, "newValue", votes));
        return ApiResult.ok(response);
    }

    /**
     * A1 批2b 修复3:F4 大使审批写业务表 nx_team_ambassador_application.status。
     * F.ambassador.{label}.status → label 数字按 id 精确匹配;非数字(如 q3-2025)→ 最新 PENDING 一条兜底。
     * approved=开通预算(资金放大,reject/dispose 分权限:approved 走 ambassador_approve;rejected 亦走同权限)。
     */
    private ApiResult<Map<String, Object>> updateAmbassadorStatus(
            String idempotencyKey,
            TeamCommissionConfigUpdateRequest request,
            String key) {
        String label = key.substring("F.ambassador.".length(), key.length() - ".status".length());
        Long applicationId = parseLongFromMap(label);
        if (applicationId == null || applicationId <= 0) {
            return ApiResult.fail(422, "AMBASSADOR_APPLICATION_ID_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "ambassador_application", label) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String value = normalizeUiValue(request.value());
        String canonical = canonicalAmbassadorStatus(value);
        if (!Set.of("APPROVED", "REJECTED").contains(canonical)) return ApiResult.fail(422, "AMBASSADOR_STATUS_INVALID");
        if ("APPROVED".equals(canonical)) ambassadorMaterials.requireApproval(applicationId, request.expectedMaterialRevision());
        // Final approval grants only the selected category, and still observes the B1 redline.
        if ("APPROVED".equals(canonical)) {
            var gate = validateFundPolicyCoverage();
            if (gate.getCode() != 0) return ApiResult.fail(gate.getCode(), gate.getMessage());
        }
        if (!commissionRepository.updateAmbassadorStatus(label, canonical, actor(request.operator()), request.reason().trim())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "AMBASSADOR_APPLICATION_UPDATE_FAILED");
        }
        if ("APPROVED".equals(canonical)
                && !commissionRepository.insertAmbassadorBudgetGrants(applicationId, actor(request.operator()))) {
            throw new IllegalStateException("AMBASSADOR_BUDGET_GRANT_FAILED");
        }
        String resourceId = "nx_team_ambassador_application:" + label + ".status";
        audit("F_TEAM_AMBASSADOR_REVIEWED", resourceId, actor(request.operator()), Map.of(
                "key", key,
                "applicationLabel", label,
                "newValue", canonical,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim(),
                "materialRevision", request.expectedMaterialRevision() == null ? -1 : request.expectedMaterialRevision()), true);
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_team_ambassador_application", "newValue", canonical));
        return ApiResult.ok(response);
    }

    /**
     * A1 批2b 修复4:F4 榜单期级处置(disqualified)INSERT 业务表 nx_team_leaderboard_action 流水。
     * F.leaderboard.period.status=disqualified → INSERT action_type='DISQUALIFIED', period='week', member_user_id=0(期级全局处置)。
     * paused/minUsd/poolUsd 三个 key 不进此分支(走配置层默认路径)。
     */
    private ApiResult<Map<String, Object>> updateLeaderboardPeriodStatus(
            String idempotencyKey,
            TeamCommissionConfigUpdateRequest request,
            String key) {
        String value = normalizeUiValue(request.value());
        String actionType = canonicalLeaderboardAction(value);
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "leaderboard_action", "week") > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!commissionRepository.insertLeaderboardAction("week", actionType, request.reason().trim(), actor(request.operator()))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "LEADERBOARD_ACTION_INSERT_FAILED");
        }
        String resourceId = "nx_team_leaderboard_action:week." + actionType;
        audit("F_TEAM_LEADERBOARD_CHANGED", resourceId, actor(request.operator()), Map.of(
                "key", key,
                "period", "week",
                "actionType", actionType,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_team_leaderboard_action", "actionType", actionType));
        return ApiResult.ok(response);
    }

    /** F4 大使状态归一:approved/rejected/pending 三态化(其余原样大写)。 */
    private String canonicalAmbassadorStatus(String raw) {
        String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "approved", "通过", "已批" -> "APPROVED";
            case "rejected", "驳回", "已驳" -> "REJECTED";
            case "pending", "待确认" -> "PENDING";
            default -> normalized.toUpperCase(Locale.ROOT);
        };
    }

    /** F4 榜单 action 归一:disqualified/paused/fraud 三态化(其余原样大写)。 */
    private static String canonicalLeaderboardAction(String raw) {
        String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "disqualified", "取消资格" -> "DISQUALIFIED";
            case "paused", "暂停" -> "PAUSED";
            case "fraud", "fraudhit", "刷榜" -> "FRAUD";
            default -> normalized.toUpperCase(Locale.ROOT);
        };
    }

    private int parseIntSafe(String raw, int fallback) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public List<AuditLockTarget> commissionEventApprovalTargets(AuditLockTarget target) {
        Long eventId = parseLongFromMap(target.id().replaceFirst("^CM-", ""));
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        Long pairedEventId = eventId == null || direct == null ? null : direct.pairedOperationEventId(eventId);
        if (pairedEventId == null || pairedEventId.equals(eventId)) return List.of(target);
        var paired = new AuditLockTarget(target.domain(), target.type(), "CM-" + pairedEventId);
        return List.of(target, paired).stream().sorted(Comparator.comparing(AuditLockTarget::id)).toList();
    }

    private ApiResult<Map<String, Object>> updateCommissionEventStatus(
            String idempotencyKey,
            TeamCommissionConfigUpdateRequest request,
            String key,
            String eventId) {
        String value = normalizeUiValue(request.value());
        String toCanonical = canonicalCommissionState(value);
        if (!A2ReplayContext.isReplaying()) {
            Long adminId = parseAdminIdFromContext();
            if (adminId == null) {
                return ApiResult.fail(401, "ADMIN_AUTH_REQUIRED");
            }
            String authority = switch (toCanonical) {
                case "REJECTED" -> "network_f5_commission_reverse";
                case "FROZEN", "COOLING" -> "network_f5_commission_freeze";
                default -> "network_f5_commission_release";
            };
            if (!permissionCache.getPermissionCodes(adminId).contains(authority)) {
                return ApiResult.fail(403, "PERMISSION_DENIED");
            }
        }
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        var target = new AuditLockTarget("F", "commission_event", eventId);
        var lockedTargets = lockMapper.selectActiveByTicketId(A2ReplayContext.operationId()).stream()
                .map(lock -> new AuditLockTarget(lock.getTargetDomain(), lock.getTargetType(), lock.getTargetId()))
                .toList();
        // Historical tickets carry only the requested event lock.
        if (!lockedTargets.equals(List.of(target)) && (lockedTargets.size() != 2
                || !Set.copyOf(lockedTargets).equals(Set.copyOf(commissionEventApprovalTargets(target))))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        Long directEventId = parseLongFromMap(eventId.replaceFirst("^CM-", ""));
        Map<String, Object> oldEvent = directEventId != null && eventId.equals("CM-" + directEventId)
                ? commissionRepository.commissionEventById(directEventId) : null;
        if (oldEvent == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "COMMISSION_EVENT_NOT_FOUND");
        }
        if ("REJECTED".equals(toCanonical) && VRankSalaryService.KIND.equals(oldEvent.get("kind"))) {
            return ApiResult.fail(409, "VRANK_SALARY_REVERSE_REQUIRES_EVIDENCE");
        }
        // A1 批1a 修复1:F5 佣金事件状态机校验(原接受任意 status,REJECTED→UNLOCKED 静默复活=资金漏洞)。
        String fromCanonical = canonicalCommissionState(String.valueOf(oldEvent.get("status")));
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(400,"F5_EXPECTED_VERSION_REQUIRED");
        }
        Long parsedVersion = parseLongFromMap(oldEvent.get("version"));
        if (parsedVersion == null || parsedVersion < 0 || !knownCommissionState(fromCanonical)) {
            return ApiResult.fail(503, "F5_COMMISSION_STATE_UNAVAILABLE");
        }
        if (!parsedVersion.equals(request.expectedVersion())) return ApiResult.fail(409,"F5_COMMISSION_VERSION_CONFLICT");
        if (!isLegalCommissionStateTransition(fromCanonical, toCanonical)) {
            return ApiResult.fail(409, knownCommissionState(toCanonical)
                    ? "F5_COMMISSION_STATE_CONFLICT" : OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        if (direct != null && direct.groupForEvent(directEventId) != null) {
            if ("UNLOCKED".equals(toCanonical)) {
                ApiResult<Void> coverage = requirePayoutCoverageForUnlock();
                if (coverage.getCode() != 0) {
                    return ApiResult.fail(coverage.getCode(), coverage.getMessage());
                }
            }
            direct.changeStatus(directEventId, toCanonical, request.expectedVersion());
            if (!commissionRepository.recordCommissionOperation(eventId, fromCanonical+"_TO_"+toCanonical, idempotencyKey.trim(), request.expectedVersion(), actor(request.operator()), request.reason().trim())) throw new IllegalStateException("F5_OPERATION_AUDIT_CONFLICT");
            return ApiResult.ok(Map.of("updated", direct.eventSnapshot(directEventId)));
        }
        // The grouped writer checks suspension itself; legacy events need the explicit check here.
        // Both manual unlock branches apply the same payout coverage gate before any write.
        if ("UNLOCKED".equals(toCanonical)) {
            if (commissionRepository.countEventUserSuspended(directEventId) > 0) {
                return ApiResult.fail(409, "COMMISSION_USER_SUSPENDED");
            }
            ApiResult<Void> coverage = requirePayoutCoverageForUnlock();
            if (coverage.getCode() != 0) {
                return ApiResult.fail(coverage.getCode(), coverage.getMessage());
            }
        }
        if(direct!=null)direct.lockEventSource(directEventId,"UNLOCKED".equals(toCanonical));
        if (direct != null && ("COOLING".equals(toCanonical) || "UNLOCKED".equals(toCanonical))) {
            String blocked = direct.legacySponsorBlockReason(directEventId, toCanonical, false);
            if (blocked != null) return ApiResult.fail(409, blocked);
        }
        String unfreezeBlocked = commissionUnfreezeBlockedReason(fromCanonical, toCanonical, oldEvent.get("unlockAt"));
        if (unfreezeBlocked != null) {
            return ApiResult.fail(409, unfreezeBlocked);
        }
        if (!commissionRepository.updateCommissionStatusCas(eventId,fromCanonical,toCanonical,request.expectedVersion())) {
            return ApiResult.fail(409, "F5_COMMISSION_VERSION_CONFLICT");
        }
        if(!commissionRepository.recordCommissionOperation(eventId,fromCanonical+"_TO_"+toCanonical,idempotencyKey.trim(),request.expectedVersion(),actor(request.operator()),request.reason().trim())){
            throw new IllegalStateException("F5_OPERATION_AUDIT_CONFLICT");
        }
        postCommissionLedgerIfStatusChanged(key, value);
        publishCommissionUnlockedIfEligible(fromCanonical, toCanonical, eventId, oldEvent);
        audit("F_TEAM_COMMISSION_STATUS_CHANGED", "nx_commission_event:" + eventId, actor(request.operator()), Map.of(
                "key", key,
                "eventId", eventId,
                "oldValue", oldEvent.get("state"),
                "newValue", value,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = overview().getData();
        response.put("updated", Map.of("key", key, "source", "nx_commission_event", "oldValue", oldEvent.get("state"), "newValue", value));
        return ApiResult.ok(response);
    }

    /**
     * H3 canonical quest trigger. Only the real COOLING -> UNLOCKED transition emits the event;
     * replayed/same-state requests and other legal dispositions stay silent. EventOutboxService
     * persists internal events as server-authoritative envelopes. Because this runs inside
     * {@link #updateConfig(String, TeamCommissionConfigUpdateRequest)}, an outbox failure rolls
     * back the commission status update in the same transaction.
     */
    private void publishCommissionUnlockedIfEligible(
            String fromCanonical,
            String toCanonical,
            String eventId,
            Map<String, Object> oldEvent) {
        if (!"COOLING".equals(fromCanonical) || !"UNLOCKED".equals(toCanonical)) {
            return;
        }
        Long userId = userIdFromText(String.valueOf(oldEvent.get("user")));
        if (userId <= 0) {
            throw new IllegalStateException("COMMISSION_EVENT_USER_ID_INVALID");
        }
        eventOutboxService.publish(
                "COMMISSION",
                eventId,
                "COMMISSION_UNLOCKED",
                Map.of("user_id", userId, "commission_event_id", eventId));
    }

    /**
     * F5 佣金事件状态归一化(PRD F5②:cooling/unlocked/withdrawn/reversed + 任务 A1 转换图 frozen/settled/paid)。
     * nx_commission_event 历史数据混用中英文,统一归一为大写英文供状态机判断。
     */
    /** Shared by proposal validation and the two existing deadline-dependent replay paths. */
    public static String commissionUnfreezeBlockedReason(String from, String to, Object unlockAt) {
        return "FROZEN".equals(from) && "COOLING".equals(to) && unlockAt == null
                ? "F5_COOLDOWN_DEADLINE_UNRECOVERABLE" : null;
    }

    public static String canonicalCommissionState(String raw) {
        String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "计提", "cooling", "pending" -> "COOLING";
            case "可提", "可提现", "unlocked" -> "UNLOCKED";
            case "frozen", "冻结" -> "FROZEN";
            case "异常回退", "rejected", "reversed", "驳回", "红冲" -> "REJECTED";
            case "settled", "已结算" -> "SETTLED";
            case "withdrawn", "paid", "已提现", "已支付" -> "PAID";
            default -> normalized.toUpperCase(Locale.ROOT);
        };
    }

    /**
     * F5 状态转换图(任务 A1 保守版):
     *   COOLING → {UNLOCKED, FROZEN, REJECTED}  冷却到期解锁 / 运营冻结 / 撤销
     *   FROZEN → {COOLING, REJECTED}  解冻必须恢复冻结前的冷却态,不得绕过冷却期
     *   SETTLED → PAID  结算→支付
     *   REJECTED 终态(红冲不可复活,核心资金安全约束)
     *   PAID 终态(已支付不可逆)
     */
    private static final Map<String, Set<String>> COMMISSION_STATE_TRANSITIONS = Map.of(
            "COOLING", Set.of("UNLOCKED", "FROZEN", "REJECTED"),
            "UNLOCKED", Set.of("REJECTED", "SETTLED", "PAID"),
            "FROZEN", Set.of("COOLING", "REJECTED"),
            "SETTLED", Set.of("PAID"));

    private boolean knownCommissionState(String status) {
        return COMMISSION_STATE_TRANSITIONS.containsKey(status) || "REJECTED".equals(status) || "PAID".equals(status);
    }

    private boolean isLegalCommissionStateTransition(String fromCanonical, String toCanonical) {
        if (fromCanonical.equals(toCanonical)) {
            return false;
        }
        Set<String> allowed = COMMISSION_STATE_TRANSITIONS.get(fromCanonical);
        return allowed != null && allowed.contains(toCanonical);
    }

    private void postCommissionLedgerIfStatusChanged(String key, String value) {
        Optional<String> eventId = commissionStatusEventId(key);
        if (eventId.isEmpty()) {
            return;
        }
        Long numericId = Long.valueOf(eventId.get().replaceFirst("^CM-", ""));
        String canonical = canonicalCommissionState(normalizeUiValue(value));
        if ("UNLOCKED".equals(canonical)) {
            ledgerPostingFacade.releaseCommissionFunds(numericId);
        } else if ("REJECTED".equals(canonical)) {
            ledgerPostingFacade.reverseCommissionFunds(numericId);
        }
        // Freezing and settlement/payment markers do not transfer the wallet funds again.
    }

    /** Derives the A2 ticket direction from the same configuration used at execution. */
    public static boolean uiConfigAmplifies(PlatformConfigFacade configs, TeamCommissionRepository rules,
            String key, String proposedValue) {
        String currentValue = isUnilevelRuleKey(key) && rules != null
                ? unilevelComparisonValue(key, unilevelRuleValue(rules, key))
                : proposalUiConfigValue(configs, key);
        if (isBinaryPayoutControlKey(key)) return binaryPayoutControlAmplifies(key, currentValue, proposedValue);
        return loosensPayoutControlUiKey(configs, key, currentValue, proposedValue);
    }

    public static boolean isBinaryPayoutControlKey(String key) {
        return AUTO_SETTLE_UI_KEY.equals(key) || PLATFORM_CAP_PCT_UI_KEY.equals(key);
    }

    public static boolean binaryPayoutControlAmplifies(String key, String currentValue, String nextValue) {
        return compareBinaryPayoutControl(key, currentValue, nextValue) > 0;
    }

    private static int compareBinaryPayoutControl(String key, String currentValue, String nextValue) {
        if (AUTO_SETTLE_UI_KEY.equals(key)) {
            Boolean current = BinarySettlementPolicyProvider.parsePaused(currentValue);
            Boolean next = BinarySettlementPolicyProvider.parsePaused(nextValue);
            if (next == null) return 0;
            return current == null ? (next ? 1 : -1) : next.compareTo(current);
        }
        BigDecimal current = BinarySettlementPolicyProvider.parsePlatformCapPct(currentValue);
        BigDecimal next = BinarySettlementPolicyProvider.parsePlatformCapPct(nextValue);
        if (next == null) return 0;
        // A positive repair of an invalid cap restores payout capacity.
        return current == null ? (next.signum() > 0 ? 1 : -1) : next.compareTo(current);
    }

    /**
     * A1 批1a 修复2:全域 B1 资金护栏接线 — UI keys 资金放大判断。
     * 费率/比例上调 = 放大;门槛下调 = 放大。复盖:
     *   F2 unilevel.L{n}(usdtRate 上调)/promo.weekMultiplier 上调/peer.rate 上调
     *   F3 binary.matchRate 上调 / binary.threshold 下调
     *   F4 pool.ratio/monthlyCap/periodPrize 与 leaderboard.poolUsd 上调
     * 新值解析失败由 validateUiConfig 上层报错；F2 旧门槛缺失或非法值修复会恢复结算，按放宽预检。
     */
    private static boolean loosensPayoutControlUiKey(PlatformConfigFacade configs, String key, String oldValue, String newValue) {
        if (key == null) {
            return false;
        }
        try {
            if (isUnilevelRuleKey(key)) {
                // Compare in percentage points or UVT per dollar. Historical values can exceed the write range.
                return parseDecimal(newValue, BigDecimal.ZERO)
                        .compareTo(parseDecimal(oldValue, BigDecimal.ZERO)) > 0;
            }
            return switch (key) {
                case "F.cooldown" -> parseDecimal(newValue.replaceAll("[^0-9].*$", ""), BigDecimal.ZERO)
                        .intValueExact() < commissionCoolingDays(oldValue);
                case "F.promo.weekMultiplier", "F.peer.rate" ->
                        parseDecimal(newValue, BigDecimal.ZERO).compareTo(parseDecimal(oldValue, BigDecimal.ZERO)) > 0;
                case "F.pool.periodPrize" -> periodPrizeIncreases(oldValue, newValue);
                case "F.pool.monthlyCap" -> {
                    BigDecimal proposed = LeadershipPoolConfigGuard.parseConfiguredMoney(newValue);
                    if (!StringUtils.hasText(oldValue)) yield proposed.signum() > 0;
                    try {
                        yield proposed.compareTo(LeadershipPoolConfigGuard.parseConfiguredMoney(oldValue)) > 0;
                    } catch (IllegalArgumentException blockedCurrent) {
                        // The settlement guard blocks an invalid current cap; a positive repair restores capacity.
                        yield proposed.signum() > 0;
                    }
                }
                case "F.leaderboard.poolUsd" -> {
                    BigDecimal current = LeadershipPoolService.parseMoney(oldValue);
                    BigDecimal proposed = LeadershipPoolService.parseMoney(newValue);
                    boolean currentOverride = current != null && current.signum() > 0;
                    boolean proposedOverride = proposed != null && proposed.signum() > 0;
                    BigDecimal fallback = currentOverride && proposedOverride ? BigDecimal.ZERO
                            : LeadershipPoolService.configuredPeriodPrize(configs, "week");
                    yield (proposedOverride ? proposed : fallback).compareTo(currentOverride ? current : fallback) > 0;
                }
                case "F.pool.ratio" -> LeadershipPoolConfigGuard.isConfiguredRateIncrease(oldValue, newValue);
                case "F.binary.matchRate" -> BinarySettlementPolicyProvider.normalizeMatchRate(newValue)
                        .compareTo(currentBinaryMatchRate(oldValue)) > 0;
                // 门槛下调 = 放大(更低门槛触发更多结算)
                case "F.binary.threshold" -> {
                    BigDecimal next = BinarySettlementPolicyProvider.normalizeThreshold(newValue);
                    try {
                        yield next.compareTo(BinarySettlementPolicyProvider.normalizeThreshold(oldValue)) < 0;
                    } catch (IllegalArgumentException invalidCurrent) {
                        // Repairing an invalid/missing threshold re-enables settlement.
                        yield true;
                    }
                }
                case "F.unilevel.depthGate" -> {
                    int next = depthGateLayer(newValue);
                    try {
                        // A later gate exempts more layers from the rank minimum.
                        yield next > existingDepthGateLayer(oldValue);
                    } catch (IllegalArgumentException legacyInvalid) {
                        // Repairing an invalid/missing gate re-enables settlement.
                        yield true;
                    }
                }
                case "F.unilevel.depthGateRank" -> {
                    int next = depthGateRank(newValue);
                    try {
                        yield next < depthGateRank(oldValue);
                    } catch (IllegalArgumentException legacyInvalid) {
                        yield true;
                    }
                }
                default -> false;
            };
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static BigDecimal currentBinaryMatchRate(String value) {
        try {
            return BinarySettlementPolicyProvider.normalizeMatchRate(value);
        } catch (IllegalArgumentException ex) {
            return BigDecimal.ZERO;
        }
    }

    private static boolean periodPrizeIncreases(String oldValue, String newValue) {
        try {
            var reader = JSON_PROBE.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
            com.fasterxml.jackson.databind.JsonNode proposed = reader.readTree(newValue);
            if (!proposed.isObject()) {
                return parseDecimal(newValue, BigDecimal.ZERO).compareTo(parseDecimal(oldValue, BigDecimal.ZERO)) > 0;
            }
            com.fasterxml.jackson.databind.JsonNode current = isValidJson(oldValue) && !oldValue.isBlank()
                    ? reader.readTree(oldValue) : JSON_PROBE.createObjectNode();
            return List.of("today", "week", "month", "allTime").stream().anyMatch(period ->
                    proposed.path(period).decimalValue().compareTo(current.path(period).decimalValue()) > 0);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return false;
        }
    }

    private static int depthGateLayer(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("L[1-7]")) throw new IllegalArgumentException("F_TEAM_DEPTH_GATE_LAYER_INVALID");
        return Integer.parseInt(normalized.substring(1));
    }

    private static int existingDepthGateLayer(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        // The settlement engine also accepts existing bare 1..7 values.
        return normalized.matches("[1-7]") ? Integer.parseInt(normalized) : depthGateLayer(normalized);
    }

    private static int depthGateRank(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("V[0-8]")) throw new IllegalArgumentException("F_TEAM_DEPTH_GATE_RANK_INVALID");
        return Integer.parseInt(normalized.substring(1));
    }

    public static boolean isCommissionEventStatusKey(String key) {
        return commissionStatusEventId(key).isPresent();
    }

    private static Optional<String> commissionStatusEventId(String key) {
        String prefix = "F.commission.";
        String suffix = ".status";
        if (!key.startsWith(prefix) || !key.endsWith(suffix)) {
            return Optional.empty();
        }
        return Optional.of(key.substring(prefix.length(), key.length() - suffix.length()));
    }

    private static boolean isUnilevelRuleKey(String key) {
        return key.matches("F[.]unilevel[.](?:nex[.])?L[1-7]");
    }

    /**
     * A1 批2b 修复2:F.pool.votes.V{n} 动态 key 判定。
     * V{n} 中 n 必须为 1-8 数字(V0 无票权、不入权重表;前端 voteWeights 来自 leadershipRanks 已过滤 votes>0)。
     */
    private boolean isVRankVoteKey(String key) {
        if (!key.startsWith("F.pool.votes.")) {
            return false;
        }
        String raw = key.substring("F.pool.votes.".length());
        if (!StringUtils.hasText(raw) || !raw.matches("V\\d{1,2}")) {
            return false;
        }
        try {
            int n = Integer.parseInt(raw.substring(1));
            return n >= 1 && n <= 8;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    /**
     * A1 批2b 修复3:F.ambassador.{label}.status 动态 key 判定。
     * label 可为数字 application id(逐条审批)或自由文本(如 q3-2025 周期级 → 最新 PENDING 兜底)。
     * status 取请求 value(approved/rejected),rejected 走 reject 权限分流(二次校验在 updateAmbassadorStatus 内)。
     */
    private boolean isAmbassadorStatusKey(String key) {
        if (!key.startsWith("F.ambassador.") || !key.endsWith(".status")) {
            return false;
        }
        String label = key.substring("F.ambassador.".length(), key.length() - ".status".length());
        return StringUtils.hasText(label) && !label.contains(".");
    }

    /**
     * A1 批2b 修复4:F.leaderboard.period.status 动态 key 判定。
     * 仅 period.status(disqualified/paused 等期级处置)走 INSERT 流水;poolUsd/paused/minUsd 走配置层默认路径。
     */
    private boolean isLeaderboardPeriodStatusKey(String key) {
        return "F.leaderboard.period.status".equals(key);
    }

    private static int unilevelLayerNo(String key) {
        String raw = key.startsWith("F.unilevel.nex.L")
                ? key.substring("F.unilevel.nex.L".length())
                : key.substring("F.unilevel.L".length());
        try {
            int value = Integer.parseInt(raw);
            if (value <= 0) {
                throw new IllegalArgumentException("Unsupported F2 unilevel layer");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Unsupported F2 unilevel layer", ex);
        }
    }

    private Long userIdFromText(String value) {
        if (!StringUtils.hasText(value)) {
            return 0L;
        }
        String digits = value.replaceAll("\\D+", "");
        if (!StringUtils.hasText(digits)) {
            return 0L;
        }
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private Map<String, Object> commissionPolicy(TeamReadConfig settings) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("directRoyaltyPct", percent(settings.decimal("team.direct_royalty_pct")));
        policy.put("networkRoyaltyPct", percent(settings.decimal("team.network_royalty_pct")));
        policy.put("binaryPairRatePct", percent(settings.decimal("team.binary_pair_rate_pct")));
        policy.put("maxCombinedOutflowPct", percent(settings.decimal("team.max_combined_outflow_pct")));
        policy.put("minPayoutUsdt", settings.decimal("team.min_payout_usdt"));
        policy.put("settlementStatus", settings.text("F.settlement.status"));
        return policy;
    }

    private List<Map<String, Object>> rankLadder() {
        return List.of();
    }

    private List<Map<String, Object>> vrankRows() {
        return commissionRepository.vRankRows().stream()
                .map(this::normalizeVRankRow)
                .toList();
    }

    private List<Map<String, Object>> vrankRows(String approvedTitles, RankOverview ranks) {
        List<Map<String, Object>> rows = ranks == null ? vrankRows() : ranks.ranks().stream()
                .map(row -> normalizeVRankRow(row, ranks.rewards().get(String.valueOf(row.get("v")))))
                .toList();
        if (!StringUtils.hasText(approvedTitles)) return rows;
        try {
            JsonNode titles = JSON_PROBE.readTree(approvedTitles);
            for (Map<String, Object> row : rows) {
                JsonNode title = titles.path(String.valueOf(row.get("v")));
                if (title.isTextual() && !title.asText().isBlank()) {
                    row.put("label", title.asText().trim());
                }
            }
        } catch (JsonProcessingException ex) {
            log.warn("Ignoring malformed approved F1 rank titles", ex);
        }
        return rows;
    }

    private Map<String, Object> normalizeVRankRow(Map<String, Object> raw) {
        return normalizeVRankRow(raw, commissionRepository.vRankRewards(textValue(raw, "v", "")));
    }

    private Map<String, Object> normalizeVRankRow(Map<String, Object> raw, List<Map<String, Object>> rewards) {
        String level = textValue(raw, "v", "");
        // The engine evaluates every configured dimension at every rank; expose the same editable values.
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("v", level);
        row.put("label", textValue(raw, "label", level));
        row.put("selfBuy", decimalValue(raw.get("selfComputePoints"), BigDecimal.ZERO).longValueExact());
        row.put("directRefs", intValue(raw.get("directRefs"), 0));
        row.put("teamGv", decimalValue(raw.get("teamComputePoints"), BigDecimal.ZERO).longValueExact());
        row.put("legCount", intValue(raw.get("legCount"), 0));
        row.put("legRank", textValue(raw, "legRank", "").isBlank() ? "NONE" : textValue(raw, "legRank", ""));
        row.put("unilevelDepth", textValue(raw, "unilevelDepth", ""));
        row.put("peerBonusRate", decimalValue(raw.get("peerBonusRate"), BigDecimal.ZERO));
        row.put("votes", intValue(raw.get("votes"), 0));
        row.put("visible", boolValue(raw.get("visible"), true));
        row.put("pop", intValue(raw.get("pop"), 0));
        row.put("rewards", rewards.stream().map(this::normalizeRewardMap).toList());
        for (String field : PURCHASE_RANK_FIELDS) {
            row.put(field, decimalValue(raw.get(field), BigDecimal.ZERO));
        }
        row.put(VRankSalaryService.POLICY_FIELD,
                decimalValue(raw.get(VRankSalaryService.POLICY_FIELD), BigDecimal.ZERO).stripTrailingZeros().toPlainString());
        row.put("policyRevision", vRankPolicyFields(row, rewards).get("policyRevision"));
        row.put("source", "nx_v_rank_config + nx_team_member");
        return row;
    }

    private List<Map<String, Object>> fulfillmentQueues() {
        return fulfillmentQueueRepository.fulfillmentQueues().stream()
                .map(this::fulfillmentQueue)
                .toList();
    }

    private Map<String, Object> fulfillmentQueue(TeamFulfillmentQueueRow source) {
        String rankCode = normalizeUiValue(source.rankCode());
        String rewardName = normalizeUiValue(source.rewardName());
        String status = normalizeUiValue(source.status());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("v", rankCode);
        row.put("name", rewardName);
        row.put("count", source.count() == null ? 0 : source.count());
        row.put("status", status);
        row.put("configKey", StringUtils.hasText(rankCode) ? "F.fulfillment." + rankCode + ".queue.status" : "");
        row.put("source", "nx_v_rank_reward_fulfillment");
        return row;
    }

    private List<Map<String, Object>> f2PayoutStatistics(List<Map<String, Object>> payouts) {
        Map<String, Map<String, Object>> found = new LinkedHashMap<>();
        for (Map<String, Object> raw : payouts) {
            String currency = String.valueOf(raw.get("currency") == null ? "" : raw.get("currency"))
                    .trim().toUpperCase(Locale.ROOT);
            if (!Set.of("USDT", "UVT").contains(currency)) continue;
            Map<String, Object> statistic = new LinkedHashMap<>();
            statistic.put("currency", currency);
            statistic.put("available", true);
            statistic.put("window", "created_at >= DB_NOW_MINUS_7_DAYS (no upper bound)");
            statistic.put("statusScope", "ALL_EVENT_STATUSES");
            statistic.put("allStatusAmountRaw", decimalValue(raw.get("allStatusAmountRaw"), null));
            statistic.put("allStatusEventCount", intValue(raw.get("allStatusEventCount"), 0));
            statistic.put("paidOrSettledStatuses", List.of("PAID", "SETTLED"));
            statistic.put("paidOrSettledAmountRaw", decimalValue(raw.get("paidOrSettledAmountRaw"), null));
            statistic.put("paidOrSettledEventCount", intValue(raw.get("paidOrSettledEventCount"), 0));
            statistic.put("paidStatuses", List.of("PAID"));
            statistic.put("paidAmountRaw", decimalValue(raw.get("paidAmountRaw"), null));
            statistic.put("paidEventCount", intValue(raw.get("paidEventCount"), 0));
            statistic.put("statusMarkerOnly", true);
            statistic.put("cashSettlementTimeAvailable", false);
            statistic.put("basis", "nx_commission_event.created_at; PAID/SETTLED are current status markers, not cash transfer or paid_at proof");
            found.put(currency, statistic);
        }
        List<Map<String, Object>> statistics = new ArrayList<>();
        for (String currency : List.of("USDT", "UVT")) {
            Map<String, Object> statistic = found.get(currency);
            if (statistic == null) {
                statistic = new LinkedHashMap<>();
                statistic.put("currency", currency);
                statistic.put("available", false);
                statistic.put("window", "created_at >= DB_NOW_MINUS_7_DAYS (no upper bound)");
                statistic.put("statusScope", "ALL_EVENT_STATUSES");
                statistic.put("allStatusAmountRaw", null);
                statistic.put("allStatusEventCount", null);
                statistic.put("paidOrSettledStatuses", List.of("PAID", "SETTLED"));
                statistic.put("paidOrSettledAmountRaw", null);
                statistic.put("paidOrSettledEventCount", null);
                statistic.put("paidStatuses", List.of("PAID"));
                statistic.put("paidAmountRaw", null);
                statistic.put("paidEventCount", null);
                statistic.put("statusMarkerOnly", true);
                statistic.put("cashSettlementTimeAvailable", false);
                statistic.put("basis", "nx_commission_event.created_at; no rows for this currency in the rolling window");
            }
            statistics.add(statistic);
        }
        return statistics;
    }

    private List<Map<String, Object>> f2Metrics(List<Map<String, Object>> metrics) {
        return metrics.stream()
                .map(row -> {
                    Map<String, Object> metric = new LinkedHashMap<>();
                    metric.put("id", textValue(row, "id", ""));
                    metric.put("label", textValue(row, "label", ""));
                    metric.put("value", textValue(row, "value", ""));
                    metric.put("sub", textValue(row, "sub", ""));
                    metric.put("tone", textValue(row, "tone", ""));
                    metric.put("source", "nx_commission_event / nx_team_member");
                    return metric;
                })
                .toList();
    }

    private List<Map<String, Object>> unilevelRates() {
        return commissionRepository.unilevelRates().stream()
                .map(this::normalizeUnilevelRate)
                .toList();
    }

    private static String unilevelRuleValue(TeamCommissionRepository rules, String key) {
        return unilevelRuleValue(rules, key, false);
    }

    private static String unilevelRuleValue(TeamCommissionRepository rules, String key, boolean preserveMissing) {
        String level = "L" + unilevelLayerNo(key);
        String field = key.startsWith("F.unilevel.nex.") ? "nexReward" : "usdtPct";
        return rules.unilevelRates().stream()
                .filter(row -> level.equals(row.get("level")))
                .findFirst()
                .filter(row -> !preserveMissing || row.get(field) != null)
                .map(row -> decimalValue(row.get(field), BigDecimal.ZERO).stripTrailingZeros().toString())
                .orElse("");
    }

    private static String unilevelComparisonValue(String key, String currentValue) {
        // usdtPct is expressed in percentage points; nexReward is a multiplier.
        return key.startsWith("F.unilevel.nex.") ? currentValue : currentValue + "%";
    }

    private Map<String, Object> normalizeUnilevelRate(Map<String, Object> raw) {
        String level = textValue(raw, "level", "");
        Object rawUsdtPct = raw.get("usdtPct");
        Object rawNexReward = raw.get("nexReward");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("level", level);
        // Keep the legacy numeric values (old clients require non-null, non-negative
        // numbers), but expose whether each raw projection was absent. A real zero
        // remains a configured zero: only a null/missing raw value sets the flag.
        row.put("usdtPct", decimalValue(rawUsdtPct, BigDecimal.ZERO).stripTrailingZeros());
        row.put("nexReward", decimalValue(rawNexReward, BigDecimal.ZERO).stripTrailingZeros());
        row.put("usdtPctMissing", rawUsdtPct == null);
        row.put("nexRewardMissing", rawNexReward == null);
        row.put("label", textValue(raw, "label", ""));
        row.put("direct", boolValue(raw.get("direct"), false));
        row.put("configKey", "nx_commission_rule:UNILEVEL:" + level + ".usdt_rate");
        row.put("nexConfigKey", "nx_commission_rule:UNILEVEL:" + level + ".nex_per_usd");
        row.put("source", "nx_commission_rule");
        return row;
    }

    private List<Map<String, Object>> policyParams(TeamReadConfig settings) {
        List<Map<String, Object>> params = new ArrayList<>();
        F2_POLICY_PARAM_SEEDS.stream().map(seed -> policyParam(seed, settings)).forEach(params::add);
        F_SHARED_POLICY_PARAM_SEEDS.stream().map(seed -> policyParam(seed, settings)).forEach(params::add);
        return params;
    }

    private List<Map<String, Object>> f2PolicyParams(TeamReadConfig settings) {
        return F2_POLICY_PARAM_SEEDS.stream().map(seed -> policyParam(seed, settings)).toList();
    }

    private Map<String, Object> policyParam(F2PolicyParamSeed seed, TeamReadConfig settings) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", seed.id());
        row.put("name", seed.name());
        row.put("key", seed.key());
        row.put("value", settings.stored().getOrDefault(uiConfigKey(seed.key()), ""));
        row.put("defaultValue", "");
        row.put("viewClass", seed.viewClass());
        row.put("sub", seed.sub());
        row.put("amplifies", seed.amplifies());
        row.put("visualAmplify", seed.visualAmplify());
        row.put("unit", seed.unit());
        return row;
    }

    private Map<String, Object> quotaPolicy(TeamReadConfig settings) {
        return Map.of(
                "hardwareQuotaPerRank", settings.decimal("team.hardware_quota_per_rank").intValue(),
                "quotaOwner", "F5",
                "deviceReleasePacing", "mirrors H1 but does not own H1 phase dials",
                "b1PrecheckOnLoosening", true);
    }

    private List<Map<String, Object>> rateTiers() {
        return commissionRepository.rateTiers().stream()
                .map(this::normalizeRateTier)
                .toList();
    }

    private Map<String, Object> normalizeRateTier(Map<String, Object> raw) {
        String rate = textValue(raw, "rate", "0%");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", textValue(raw, "name", ""));
        row.put("requirement", textValue(raw, "requirement", ""));
        row.put("rate", rate);
        row.put("ratePct", parseDecimal(rate, BigDecimal.ZERO).stripTrailingZeros());
        row.put("distribution", textValue(raw, "distribution", "0%"));
        row.put("className", textValue(raw, "className", ""));
        row.put("source", "nx_v_rank_config + nx_team_member");
        return row;
    }

    private List<Map<String, Object>> f3Metrics(Map<String, Object> summary) {
        if (summary.isEmpty() || intValue(summary.get("participantCount"), 0) == 0) {
            return List.of();
        }
        return List.of(
                f3Metric("todayBalanceMatch", "今日 Balance Match", moneyCompact(intValue(summary.get("dailyMatchUsd"), 0)),
                        intValue(summary.get("participantCount"), 0) + " 用户参与结算", "ok"),
                f3Metric("participantCount", "参与结算用户", String.valueOf(intValue(summary.get("participantCount"), 0)),
                        "两轨均达到结算门槛", ""),
                f3Metric("blockedUsers", "阻塞用户(轨不平衡)", String.valueOf(intValue(summary.get("blockedCount"), 0)),
                        "来自结算状态聚合", intValue(summary.get("blockedCount"), 0) > 0 ? "warn" : ""),
                f3Metric("residualPool", "沉淀池(未匹配)", f3ResidualPool(summary),
                        "来自左右轨未匹配差额", "cyan"));
    }

    private Map<String, Object> f3Metric(String id, String label, String value, String sub, String tone) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("label", label);
        row.put("value", value);
        row.put("sub", sub);
        row.put("tone", tone);
        row.put("source", "nx_binary_commission_settlement");
        return row;
    }

    private Map<String, Object> f3Formula(TeamReadConfig settings, List<Map<String, Object>> settlements) {
        Map<String, Object> settlement = settlements.stream().findFirst().orElse(Map.of());
        Map<String, Object> formula = new LinkedHashMap<>();
        formula.put("user", String.valueOf(settlement.getOrDefault("user", "")));
        formula.put("trackA", intValue(settlement.get("trackA"), 0));
        formula.put("trackARaw", settlement.get("trackARaw"));
        formula.put("trackB", intValue(settlement.get("trackB"), 0));
        formula.put("trackBRaw", settlement.get("trackBRaw"));
        formula.put("matchAmount", intValue(settlement.get("matchAmount"), 0));
        formula.put("matchAmountRaw", settlement.get("matchAmountRaw"));
        formula.put("todayPaidRaw", settlement.get("todayPaidRaw"));
        formula.put("matchRate", settings.text("F.binary.matchRate"));
        formula.put("threshold", settings.text("F.binary.threshold"));
        formula.put("settlePeriod", settings.text("F.binary.settlePeriod"));
        return formula;
    }

    private Map<String, Object> f3Config(Map<String, Object> summary, TeamReadConfig settings) {
        String spillover = settings.text("F.binary.spillover");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("threshold", settings.text("F.binary.threshold"));
        config.put("matchRate", settings.text("F.binary.matchRate"));
        config.put("spillover", spillover);
        config.put("spilloverEnabled", !"已关闭".equals(spillover));
        config.put("gvResetCron", settings.text("F.binary.gvResetCron"));
        config.put("settlePeriod", settings.text("F.binary.settlePeriod"));
        config.put("residualPolicy", settings.text("F.binary.residualPolicy"));
        config.put("paused", BinarySettlementPolicyProvider.parsePaused(settings.text("F.binary.paused")));
        config.put("autoSettle", BinarySettlementPolicyProvider.parsePaused(settings.stored().getOrDefault(uiConfigStorageKey(AUTO_SETTLE_UI_KEY), uiConfigDefault(AUTO_SETTLE_UI_KEY))));
        config.put("platformCapPct", BinarySettlementPolicyProvider.parsePlatformCapPct(
                settings.stored().getOrDefault(uiConfigStorageKey(PLATFORM_CAP_PCT_UI_KEY), uiConfigDefault(PLATFORM_CAP_PCT_UI_KEY))));
        config.put("residualPool", f3ResidualPool(summary));
        config.put("residualSub", "未匹配体量按当前沉淀策略处理");
        return config;
    }

    private Map<String, Object> f3Statistics(Map<String, Object> dailyCap) {
        Map<String, Object> statistics = new LinkedHashMap<>();
        statistics.put("basis", "CURRENT_BUSINESS_TIME_SQL_PROJECTION");
        statistics.put("participantCount", f3Statistic(
                "nx_binary_commission_settlement", "COUNT(DISTINCT user_id)", "user_id",
                "is_deleted=0", "ALL_NON_DELETED_SETTLEMENTS", "ALL_STATUSES", true));
        statistics.put("blockedCount", f3Statistic(
                "nx_binary_commission_settlement", "SUM(CASE WHEN UPPER(status) IN ('BLOCKED','REJECTED','FAILED','FROZEN') THEN 1 ELSE 0 END)", "status",
                "is_deleted=0", "ALL_NON_DELETED_SETTLEMENTS",
                "BLOCKED,REJECTED,FAILED,FROZEN", false));
        statistics.put("monthlyMatchedUsd", f3Statistic(
                "nx_binary_commission_settlement", "SUM(matched_volume)", "matched_volume",
                "is_deleted=0", "SETTLEMENT_DATE >= CURRENT_BUSINESS_MONTH_START",
                "ALL_STATUSES", false));
        statistics.put("dailyMatchUsd", f3Statistic(
                "nx_binary_commission_settlement", "SUM(matched_volume)", "matched_volume",
                "is_deleted=0", "SETTLEMENT_DATE = CURRENT_BUSINESS_DATE", "ALL_STATUSES", false));
        statistics.put("autoPlacement7dCount", f3Statistic(
                "nx_binary_leg_assignment", "COUNT(1)", "assigned_at",
                "SYSTEM_AUTO_PLACEMENT or F3_BINARY_AUTO_PLACED audit",
                "DB_NOW_MINUS_7_DAYS_TO_DB_NOW", "N/A", false));
        statistics.put("maxDailyCapUsd", f3Statistic(
                "nx_binary_commission_settlement", "MAX(daily_cap_usdt)", "daily_cap_usdt",
                "is_deleted=0", "ALL_NON_DELETED_SETTLEMENTS", "ALL_STATUSES", false));
        statistics.put("maxTrackGmv", f3Statistic(
                "nx_binary_commission_settlement", "MAX(GREATEST(left_volume,right_volume))",
                "left_volume,right_volume", "is_deleted=0", "ALL_NON_DELETED_SETTLEMENTS",
                "ALL_STATUSES", false));
        statistics.put("residualPoolUsd", f3Statistic(
                "nx_binary_paid_order_volume + nx_binary_commission_settlement + nx_binary_volume_cursor",
                "SUM(GREATEST(track_a-matched, track_b-matched, 0))", "amount_usdt,matched_volume",
                "volume status=ACTIVE; settlement status<>BLOCKED; current residualPolicy",
                "CURRENT_RESIDUAL_POLICY", "ALL_ACTIVE_VOLUME; NON_BLOCKED_SETTLEMENTS", false));
        statistics.put("settlements", f3Statistic(
                "nx_binary_commission_settlement", "SELECT", "left_volume,right_volume,matched_volume,amount_usdt,status",
                "is_deleted=0", "LATEST_100_BY_SETTLEMENT_DATE_DESC_ID_DESC", "ALL_STATUSES", false));
        statistics.put("h1BinaryDailyCap", f3Statistic(
                "H1 growth rhythm facade", "READ",
                "growth.phase.month." + dailyCap.get("currentMonth") + ".binaryDailyCap",
                "current business month/phase", "CURRENT_BUSINESS_MONTH", "N/A", false));
        return statistics;
    }

    private Map<String, Object> f3Statistic(String source, String aggregate, String field,
                                            String filter, String window, String status, boolean distinct) {
        Map<String, Object> statistic = new LinkedHashMap<>();
        statistic.put("source", source);
        statistic.put("aggregate", aggregate);
        statistic.put("field", field);
        statistic.put("filter", filter);
        statistic.put("window", window);
        statistic.put("status", status);
        statistic.put("distinct", distinct);
        return statistic;
    }

    private Map<String, Object> f3DailyCap(TeamReadConfig settings) {
        return f3DailyCap(settings, GrowthRhythmSnapshot.from(configFacade, readTimeSeedPolicy));
    }

    private Map<String, Object> f3DailyCap(TeamReadConfig settings, GrowthRhythmSnapshot rhythm) {
        Map<String, Object> cap = new LinkedHashMap<>();
        cap.put("currentLabel", rhythm.binaryDailyCap() == null
                ? ""
                : moneyCompact(rhythm.binaryDailyCap().setScale(0, RoundingMode.HALF_UP).intValue()));
        cap.put("windowLabel", "月 " + rhythm.currentMonth() + " · " + rhythm.currentPhase());
        cap.put("nextTrigger", settings.text("F3.dailyCap.nextTrigger"));
        cap.put("nextLabel", settings.text("F3.dailyCap.nextLabel"));
        cap.put("currentMonth", rhythm.currentMonth());
        cap.put("currentPhase", rhythm.currentPhase());
        cap.put("h1BinaryDailyCap", rhythm.binaryDailyCap());
        cap.put("h1Rhythm", rhythm.summary());
        return cap;
    }

    private List<Map<String, Object>> binarySettlements() {
        return binarySettlements(null);
    }

    private List<Map<String, Object>> binarySettlements(AdminIdentities.Directory directory) {
        var settlements = commissionRepository.binarySettlements(100);
        var reviews = auditLogService.f3SettlementReviews(settlements.stream()
                .map(row -> String.valueOf(row.get("settlementNo"))).toList(), directory);
        return settlements.stream().map(raw -> {
            Map<String, Object> row = normalizeBinarySettlementMap(raw);
            String settlementNo = (String) raw.get("settlementNo");
            row.put("settlementNo", settlementNo);
            var review = reviews.getOrDefault(settlementNo, Map.of());
            for (String key : List.of("residualTrackARaw", "residualTrackBRaw", "residualAmountUsdt",
                    "residualPolicy", "proposerName", "approverName", "a2OperationId")) {
                row.put(key, review.get(key));
            }
            if (!row.containsKey("settlementMode")) row.put("settlementMode", review.get("settlementMode"));
            if ("MANUAL".equals(row.get("settlementMode"))) {
                if (review.containsKey("proposerIdentity")) row.put("proposerIdentity", review.get("proposerIdentity"));
                if (review.containsKey("approverIdentity")) row.put("approverIdentity", review.get("approverIdentity"));
            }
            return row;
        }).toList();
    }

    private String f3ResidualPool(Map<String, Object> summary) {
        return summary.get("residualPoolUsd") == null ? "" : moneyCompact(intValue(summary.get("residualPoolUsd"), 0));
    }

    private Map<String, Object> binarySettlementSummary() {
        return binarySettlementSummary(null);
    }

    private Map<String, Object> binarySettlementSummary(String residualPolicy) {
        Map<String, Object> row = new LinkedHashMap<>(residualPolicy == null
                ? commissionRepository.binarySettlementSummary()
                : commissionRepository.binarySettlementSummaryWithPolicy(residualPolicy));
        row.putIfAbsent("autoPlacement7dCount", 0);
        return row;
    }

    private Map<String, Object> normalizeBinarySettlementMap(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        Long ownerUserId = parseLongFromMap(raw.get("ownerUserId"));
        row.put("ownerUserId", ownerUserId == null ? 0L : ownerUserId);
        row.put("user", String.valueOf(raw.getOrDefault("user", "")));
        row.put("settlementDate", String.valueOf(raw.getOrDefault("settlementDate", "")));
        row.put("cohort", String.valueOf(raw.getOrDefault("cohort", "")));
        row.put("trackA", intValue(raw.get("trackA"), 0));
        row.put("trackARaw", decimalValue(raw.get("trackARaw"), null));
        row.put("trackB", intValue(raw.get("trackB"), 0));
        row.put("trackBRaw", decimalValue(raw.get("trackBRaw"), null));
        row.put("matchAmount", intValue(raw.get("matchAmount"), 0));
        row.put("matchAmountRaw", decimalValue(raw.get("matchAmountRaw"), null));
        row.put("todayPaid", intValue(raw.get("todayPaid"), 0));
        row.put("todayPaidRaw", decimalValue(raw.get("todayPaidRaw"), null));
        row.put("platformRawAmountUsdt", decimalValue(raw.get("platformRawAmountUsdt"), null));
        row.put("platformSettledAmountUsdt", decimalValue(raw.get("platformSettledAmountUsdt"), null));
        if (raw.containsKey("settlementMode")) row.put("settlementMode", raw.get("settlementMode"));
        for (String key : List.of("platformReductionPct", "platformCapUsdt", "platformUsedUsdt")) {
            if (raw.containsKey(key)) row.put(key, decimalValue(raw.get(key), null));
        }
        row.put("state", String.valueOf(raw.getOrDefault("state", "")));
        row.put("tone", String.valueOf(raw.getOrDefault("tone", "")));
        return row;
    }

    private int binaryMaxTrackGmv() {
        return binarySettlements().stream()
                .mapToInt(row -> Math.max(intValue(row.get("trackA"), 0), intValue(row.get("trackB"), 0)))
                .max()
                .orElse(0);
    }

    private Map<String, Object> leadershipPoolReadModel(TeamReadConfig settings, boolean admin, RankOverview loaded) {
        PoolRatioReadModel ratio = poolRatioReadModel(settings);
        var overview = admin ? commissionRepository.poolOverview(loaded == null ? null : loaded.ranks()) : null;
        Map<String, Object> summary = admin ? overview.summary() : commissionRepository.leadershipPoolSummary();
        int weeklyGmvUsd = intValue(summary.get("weeklyGmvUsd"), 0);
        BigDecimal currentWeekPoolUsd = null;
        List<Map<String, Object>> rankRows = admin ? overview.ranks() : null;
        List<Map<String, Object>> ranks = admin ? positiveVoteRanks(rankRows) : leadershipRanks();
        int unlockRank = leadershipUnlockRank(ranks);
        int topN = settings.decimal(uiConfigKey("F.vrank.leadership.topN")).intValue();
        if (!admin) ranks = leadershipRanks();
        int participantCount = 0;
        var quotas = admin ? commissionRepository.quotaOverview(30) : null;
        List<Map<String, Object>> quotaRows = (admin ? quotas.tiers() : commissionRepository.quotaRows()).stream()
                .map(this::normalizeQuotaRow).toList();
        List<Map<String, Object>> activeQuotaRows = quotaRows.stream()
                .filter(OpsTeamService::activeQuota).toList();
        int quotaCurrent = activeQuotaRows.stream().mapToInt(row -> intValue(row.get("current"), 0)).sum();
        int quotaCap = activeQuotaRows.stream().mapToInt(row -> intValue(row.get("cap"), 0)).sum();
        var ambassadors = admin ? commissionRepository.ambassadorOverview(30) : null;
        Map<String, Object> ambassador = admin ? ambassadors.summary() : commissionRepository.ambassadorSummary();
        Map<String, Object> leaderboard = admin ? summary : commissionRepository.leaderboardSummary();
        String leaderboardStatus = textValue(leaderboard, "periodStatus", "");
        LeaderboardPauseSnapshotService.State pause = pauseSnapshots != null ? pauseSnapshots.current()
                : boolConfig(settings.stored().get(uiConfigKey("F.leaderboard.paused")))
                    ? LeaderboardPauseSnapshotService.State.unavailable("PRE_SNAPSHOT_PAUSE")
                    : LeaderboardPauseSnapshotService.State.live();
        Map<String, Map<String, Object>> leaderboardPeriods = pauseSnapshots == null ? Map.of()
                : pauseSnapshots.pcLeaderboards(pause);
        Map<String, Object> displayLeaderboard = leaderboardPeriods.getOrDefault("week", Map.of());
        Map<String, Object> pool = new LinkedHashMap<>();
        // Read-only projection of the same mandatory CAS version consumed by
        // LeadershipPoolConfigGuard; never synthesize a browser/default version.
        pool.put("configVersion", settings.text("F.pool.configVersion"));
        pool.put("nextSettlementAt", "");
        try {
            var settlementConfig = new LeadershipPoolConfigGuard(configFacade).requireValid(key -> Optional.ofNullable(settings.stored().get(key)));
            var nextSettlement = CronExpression.parse(settlementConfig.springCron())
                    .next(ZonedDateTime.now(ffdd.opsconsole.shared.config.BusinessCalendar.growthTeam().zoneAt(java.time.Instant.now())));
            pool.put("nextSettlementAt", nextSettlement == null ? "" : nextSettlement.toInstant().toString());
            currentWeekPoolUsd = LeadershipPoolProjection.amount(summary, settlementConfig);
            unlockRank = settlementConfig.unlockRank();
            participantCount = ranks.stream()
                    .filter(rank -> intValue(rank.get("v"), 0) >= settlementConfig.unlockRank()
                            && intValue(rank.get("votes"), 0) > 0)
                    .mapToInt(rank -> intValue(rank.get("pop"), 0))
                    .sum();
            pool.put("settlementConfigStatus", "READY");
            pool.put("settlementConfigUnavailableKey", "");
            pool.put("settlementConfigUnavailableReason", "");
        } catch (LeadershipPoolConfigGuard.ConfigUnavailableException failure) {
            pool.put("settlementConfigStatus", "HOLD");
            pool.put("settlementConfigUnavailableKey", failure.key().replaceFirst("^team\\.ui\\.", ""));
            pool.put("settlementConfigUnavailableReason", failure.reason());
        }
        pool.put("currentWeekPoolUsd", currentWeekPoolUsd);
        pool.put("currentWeekSettled", LeadershipPoolProjection.currentWeekSettled(summary));
        pool.put("weeklyInjectedAmount", LeadershipPoolProjection.injectedAmount(summary).setScale(6).toPlainString());
        pool.put("weeklyInjectedUsd", intValue(summary.get("weeklyInjectedUsd"), 0));
        pool.put("weeklyGmvUsd", weeklyGmvUsd);
        pool.put("poolRatio", ratio.label());
        pool.put("poolRatioValue", ratio.value());
        pool.put("poolRatioStatus", ratio.available() ? "READY" : "HOLD");
        pool.put("poolRatioAvailable", ratio.available());
        pool.put("poolRatioUnavailableReason", ratio.unavailableReason());
        pool.put("monthlyCapLabel", settings.text("F.pool.monthlyCap"));
        pool.put("monthlyCapUsd", moneyLabelToInt(settings.text("F.pool.monthlyCap"), 0));
        pool.put("monthLeadershipUsd", intValue(summary.get("monthLeadershipUsd"), 0));
        pool.put("participantCount", participantCount);
        pool.put("topN", topN);
        pool.put("topSharePct", leadershipTopConcentrationPct(ranks, topN));
        pool.put("unlockRank", unlockRank);
        // Retain legacy response keys without promising a nonexistent two-stage payout.
        pool.put("settlementWindow", "");
        pool.put("settlementDispatchWindow", "");
        pool.put("quotaRows", quotaRows);
        pool.put("quotaUsages", admin ? quotas.usages() : commissionRepository.quotaUsages(30));
        pool.put("quotaMonthlyStockLabel", String.valueOf(quotaCap));
        pool.put("quotaMonthlyStockTotal", quotaCap);
        pool.put("quotaMonthlyStockUsed", quotaCurrent);
        pool.put("quotaMonthlyStockRemaining", activeQuotaRows.stream()
                .mapToInt(row -> intValue(row.get("remaining"), 0)).sum());
        pool.put("quotaMonthlyStockSold", activeQuotaRows.stream()
                .mapToInt(row -> intValue(row.get("soldThisMonth"), 0)).sum());
        pool.put("quotaMonthlyStockPending", activeQuotaRows.stream()
                .mapToInt(row -> intValue(row.get("pendingThisMonth"), 0)).sum());
        pool.put("proUnlock", quotaUnlock(activeQuotaRows, "PRO"));
        pool.put("rackUnlock", quotaUnlock(activeQuotaRows, "RACK"));
        pool.put("ambassadorBands", (admin ? ambassadors.bands() : commissionRepository.ambassadorBands()).stream()
                .map(this::normalizeAmbassadorBand).toList());
        var applications = admin ? ambassadors.applications() : commissionRepository.ambassadorApplications(30);
        var materials = admin ? ambassadorMaterials.adminListPackets(applications.stream()
                .map(row -> parseLongFromMap(row.get("id"))).filter(Objects::nonNull).toList()) : null;
        pool.put("ambassadorApplications", applications.stream().map(row -> {
            Map<String, Object> view = new LinkedHashMap<>(row);
            Long id = parseLongFromMap(row.get("id"));
            if (id != null) view.putAll(admin ? materials.getOrDefault(id, Map.of()) : ambassadorMaterials.adminListPacket(id));
            return view;
        }).toList());
        pool.put("ambassadorStatus", textValue(ambassador, "status", ""));
        pool.put("ambassadorPendingCount", intValue(ambassador.get("pendingCount"), 0));
        pool.put("ambassadorBudgetApprovedLabel", moneyLabel(decimalValue(ambassador.get("approvedBudgetUsd"), BigDecimal.ZERO)));
        pool.put("ambassadorBudgetCapLabel", moneyLabel(decimalValue(ambassador.get("requestedBudgetUsd"), BigDecimal.ZERO)));
        pool.put("ambassadorKolBudgetPct", intValue(ambassador.get("kolBudgetPct"), 0));
        pool.put("ambassadorNextQuotaReviewDate", textValue(ambassador, "nextQuotaReviewDate", ""));
        pool.put("ambassadorMetricBasis", Map.of(
                "source", "nx_team_ambassador_application", "period", "ALL_TIME",
                "timeFilter", "NONE", "excludedDeleted", true,
                "metrics", Map.of(
                        "ambassadorPendingCount", Map.of("aggregation", "COUNT", "statusFilter", "PENDING", "unit", "APPLICATION"),
                        "ambassadorBudgetApprovedLabel", Map.of("aggregation", "SUM", "field", "requested_budget_usdt",
                                "statusFilter", "APPROVED", "currency", "USDT", "amountBasis", "APPLICATION_REQUESTED_BUDGET", "isPaidAmount", false),
                        "ambassadorBudgetCapLabel", Map.of("aggregation", "SUM", "field", "requested_budget_usdt",
                                "statusFilter", "ALL", "currency", "USDT", "amountBasis", "APPLICATION_REQUESTED_BUDGET", "isBudgetCap", false),
                        "ambassadorKolBudgetPct", Map.of("aggregation", "MAX", "field", "kol_budget_pct", "statusFilter", "ALL"),
                        "ambassadorNextQuotaReviewDate", Map.of("aggregation", "MIN", "field", "event_date",
                                "statusFilter", "PENDING", "isQuarterPlan", false))));
        pool.put("leaderboardPoolLabel", pause.available() ? moneyLabel(decimalValue(displayLeaderboard.get("poolUsd"), BigDecimal.ZERO)) : null);
        pool.put("leaderboardParticipantCount", pause.available() ? intValue(displayLeaderboard.get("participantCount"), 0) : null);
        pool.put("leaderboardFraudHitCount", intValue(leaderboard.get("fraudHitCount"), 0));
        pool.put("leaderboardDisqualified", "disqualified".equalsIgnoreCase(leaderboardStatus));
        pool.put("leaderboardPeriodStatus", leaderboardStatus);
        pause.metadata(pool, true);
        pool.put("leaderboardPeriods", leaderboardPeriods);
        pool.put("podium", displayLeaderboard.getOrDefault("podium", List.of()));
        pool.put("voteWeights", voteWeights(admin ? rankRows : commissionRepository.vRankRows()));
        return pool;
    }

    private PoolRatioReadModel poolRatioReadModel(TeamReadConfig settings) {
        String ratioLabel = settings.text("F.pool.ratio");
        if (ratioLabel.isBlank()) {
            return new PoolRatioReadModel("", BigDecimal.ZERO, false, "F4_POOL_RATE_MISSING");
        }
        try {
            BigDecimal poolRatio = LeadershipPoolConfigGuard.parseConfiguredRate(ratioLabel);
            return new PoolRatioReadModel(
                    LeadershipPoolConfigGuard.canonicalConfiguredPercent(ratioLabel),
                    poolRatio, true, "");
        } catch (IllegalArgumentException ignored) {
            // Management reads remain available and expose an explicit HOLD. Money settlement
            // independently calls LeadershipPoolConfigGuard.requireValid() and stays fail-closed.
            return new PoolRatioReadModel("", BigDecimal.ZERO, false, "F4_POOL_RATE_INVALID");
        }
    }

    private record PoolRatioReadModel(
            String label, BigDecimal value, boolean available, String unavailableReason) { }

    private List<Map<String, Object>> f4Metrics(Map<String, Object> pool) {
        if (intValue(pool.get("weeklyGmvUsd"), 0) == 0
                && intValue(pool.get("weeklyInjectedUsd"), 0) == 0
                && pool.get("quotaRows") instanceof List<?> quotaRows
                && quotaRows.stream().noneMatch(row -> row instanceof Map<?, ?> quota && activeQuota(quota))) {
            return List.of();
        }
        return List.of(
                f4Metric(
                        "weeklyLeadershipPool",
                        "本周已结算实付",
                        moneyCompact(intValue(pool.get("weeklyInjectedUsd"), 0)),
                        "本周领导奖已发放合计；预计池见下方",
                        "ok"),
                f4Metric(
                        "hardwareQuotaRemaining",
                        "硬件库存余量",
                        pool.get("quotaMonthlyStockRemaining") + " / " + pool.get("quotaMonthlyStockTotal"),
                        "Pro / Rack 月度库存",
                        "warn"),
                f4Metric(
                        "ambassadorPending",
                        "大使待确认",
                        ambassadorMetricValue(String.valueOf(pool.get("ambassadorStatus")), intValue(pool.get("ambassadorPendingCount"), 0)),
                        "预算 " + pool.get("ambassadorBudgetApprovedLabel") + " / " + pool.get("ambassadorBudgetCapLabel"),
                        "cyan"),
                f4Metric(
                        "leaderboardFraudHits",
                        "榜单风控命中",
                        String.valueOf(pool.get("leaderboardFraudHitCount")),
                        boolValue(pool.get("leaderboardDisqualified"), false) ? "已取消违规资格" : "等待运营复核",
                        boolValue(pool.get("leaderboardDisqualified"), false) ? "ok" : "err"));
    }

    private Map<String, Object> f4Metric(String id, String label, String value, String sub, String tone) {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("id", id);
        metric.put("label", label);
        metric.put("value", value);
        metric.put("sub", sub);
        metric.put("tone", tone);
        return metric;
    }

    private String ambassadorMetricValue(String status, int pendingCount) {
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "approved" -> "已批";
            case "rejected" -> "已驳";
            default -> String.valueOf(pendingCount);
        };
    }

    private Map<String, Object> f4Config(Map<String, Object> pool) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("poolRatio", pool.get("poolRatio"));
        config.put("monthlyCap", pool.get("monthlyCapLabel"));
        config.put("proUnlock", pool.get("proUnlock"));
        config.put("rackUnlock", pool.get("rackUnlock"));
        config.put("monthlyStock", pool.get("quotaMonthlyStockLabel"));
        config.put("ambassadorStatus", pool.get("ambassadorStatus"));
        config.put("leaderboardPoolUsd", pool.get("leaderboardPoolLabel"));
        config.put("leaderboardPeriodStatus", pool.get("leaderboardPeriodStatus"));
        return config;
    }

    private static boolean activeQuota(Map<?, ?> row) {
        return Integer.valueOf(1).equals(row.get("status"));
    }

    private Map<String, Object> normalizeQuotaRow(Map<String, Object> raw) {
        int current = intValue(raw.get("current"), 0);
        int monthlyQuota = intValue(raw.get("cap"), current);
        int cap = Math.max(current, monthlyQuota);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", parseLongFromMap(raw.get("id")));
        row.put("quotaCode", String.valueOf(raw.getOrDefault("quotaCode", "")));
        row.put("productNo", String.valueOf(raw.getOrDefault("productNo", "")));
        row.put("monthlyQuota", raw.get("cap"));
        row.put("name", String.valueOf(raw.getOrDefault("name", "Quota")));
        row.put("displayName", row.get("name"));
        row.put("note", String.valueOf(raw.getOrDefault("note", "")));
        row.put("status", intValue(raw.get("status"), 1));
        row.put("sortOrder", intValue(raw.get("sortOrder"), 0));
        row.put("directRefs", intValue(raw.get("directRefs"), 0));
        BigDecimal monthComputePoints = decimalValue(raw.get("monthComputePoints"), BigDecimal.ZERO);
        row.put("monthComputePoints", monthComputePoints);
        row.put("monthComputePointsText", monthComputePoints.toPlainString());
        row.put("unlockMode", "EITHER".equalsIgnoreCase(String.valueOf(raw.get("unlockMode"))) ? "EITHER" : "ALL");
        row.put("current", current);
        row.put("soldThisMonth", intValue(raw.get("soldThisMonth"), 0));
        row.put("pendingThisMonth", intValue(raw.get("pendingThisMonth"), 0));
        row.put("remaining", Math.max(0, monthlyQuota - current));
        row.put("cap", cap);
        row.put("tight", boolValue(raw.get("tight"), cap > 0 && current * 100 / cap >= 85));
        return row;
    }

    private Map<String, Object> normalizeAmbassadorBand(Map<String, Object> raw) {
        return Map.of(
                "name", String.valueOf(raw.getOrDefault("name", "BAND")),
                "count", intValue(raw.get("count"), 0));
    }

    private List<Map<String, Object>> leaderboardPodium() {
        // 领奖台与榜单结算同口径:低于 F.leaderboard.minUsd 的成员不进榜,且业绩必须为正。
        // 否则全员业绩为 0 时仍会产出第 1/2/3 名,误导运营并给派发提供错误对象(#133)。
        // 门槛未配置时不能退化成 0 —— 0 会让「零业绩」恰好满足 `volume >= 0`,领奖台照样满员;
        // 未配置意味着没有权威门槛,此时只保留「正业绩」这一条不可协商的底线。
        return commissionRepository.leaderboardPodium(leaderboardMinVolumeUsd(), 3).stream()
                .map(this::normalizePodium)
                .toList();
    }

    private BigDecimal leaderboardMinVolumeUsd() {
        String configured = configText("F.leaderboard.minUsd", "");
        if (!StringUtils.hasText(configured)) return BigDecimal.ZERO;
        try {
            BigDecimal parsed = new BigDecimal(configured.trim());
            return parsed.signum() < 0 ? BigDecimal.ZERO : parsed;
        } catch (NumberFormatException invalid) {
            return BigDecimal.ZERO;
        }
    }

    private Map<String, Object> normalizePodium(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rank", intValue(raw.get("rank"), 0));
        row.put("memberUserId", parseLongFromMap(raw.get("memberUserId")));
        row.put("userId", String.valueOf(raw.getOrDefault("userId", "")));
        row.put("gmvLabel", String.valueOf(raw.getOrDefault("gmvLabel", "-")));
        row.put("tip", String.valueOf(raw.getOrDefault("tip", "")));
        row.put("className", String.valueOf(raw.getOrDefault("className", "")));
        return row;
    }

    private List<Map<String, Object>> voteWeights(List<Map<String, Object>> rankRows) {
        // Management read must keep an active level with a legal zero vote value editable.
        // Business leadershipRanks() intentionally stays positive-only for participant/ranking reads.
        List<Map<String, Object>> weights = new ArrayList<>();
        for (Map<String, Object> row : rankRows) {
            int level = voteWeightLevel(row.get("v"));
            int votes = intValue(row.get("votes"), 0);
            if (level < 1 || level > 8 || votes < 0) continue;
            Map<String, Object> weight = new LinkedHashMap<>();
            weight.put("v", "V" + level);
            weight.put("votes", BigDecimal.valueOf(votes));
            weight.put("source", "nx_v_rank_config");
            weights.add(weight);
        }
        return weights;
    }

    private int voteWeightLevel(Object value) {
        String raw = String.valueOf(value == null ? "" : value).trim().toUpperCase(Locale.ROOT);
        if (raw.startsWith("V")) raw = raw.substring(1);
        try {
            int level = Integer.parseInt(raw);
            return level >= 1 && level <= 8 ? level : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private Map<String, Object> commissionSummary(List<Map<String, Object>> commissionEvents) {
        long abnormalOrFrozen = commissionEvents.stream()
                .map(event -> String.valueOf(event.get("state")))
                .filter(state -> "异常回退".equals(state) || "frozen".equals(state) || "rejected".equals(state))
                .count();
        BigDecimal total = sumCommissionAmount(commissionEvents);
        BigDecimal cooling = sumCommissionAmountByState(commissionEvents, "计提");
        BigDecimal withdrawable = sumCommissionAmountByState(commissionEvents, "可提", "unlocked");
        return Map.of(
                "monthlyCommissionSpendLabel", moneyLabel(total),
                "coolingBalanceLabel", moneyLabel(cooling),
                "withdrawableThisMonthLabel", moneyLabel(withdrawable),
                "abnormalOrFrozenCount", abnormalOrFrozen);
    }

    private BigDecimal sumCommissionAmount(List<Map<String, Object>> commissionEvents) {
        return commissionEvents.stream()
                .map(event -> decimalValue(event.get("amount"), BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal sumCommissionAmountByState(List<Map<String, Object>> commissionEvents, String... states) {
        Set<String> expected = Set.of(states);
        return commissionEvents.stream()
                .filter(event -> expected.contains(String.valueOf(event.get("state"))))
                .map(event -> decimalValue(event.get("amount"), BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private String moneyLabel(BigDecimal value) {
        BigDecimal safe = value == null ? BigDecimal.ZERO : value;
        return "$" + safe.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private List<Map<String, Object>> commissionKinds() {
        return commissionRepository.commissionKindSummary().stream()
                .map(this::normalizeCommissionKind)
                .toList();
    }

    private Map<String, Object> commissionKind(
            String key, String code, String label, String amountLabel, String countLabel, String className, String amountColor) {
        Map<String, Object> kind = new LinkedHashMap<>();
        kind.put("key", key);
        kind.put("code", code);
        kind.put("label", label);
        kind.put("amountLabel", amountLabel);
        kind.put("countLabel", countLabel);
        kind.put("className", className);
        kind.put("amountColor", amountColor);
        return kind;
    }

    private List<Map<String, Object>> commissionFilters() {
        return List.of(
                Map.of("key", "all", "label", "全部状态"),
                Map.of("key", "withdrawable", "label", "可提"),
                Map.of("key", "cooling", "label", "计提"),
                Map.of("key", "exception", "label", "异常/冻结/驳回"));
    }

    private List<Map<String, Object>> commissionEvents() {
        return commissionRepository.commissionEvents(100).stream()
                .map(this::normalizeCommissionEvent)
                .toList();
    }

    private Map<String, Object> commissionEvent(
            String id,
            String kind,
            String user,
            BigDecimal amount,
            String currency,
            int cooldownPercent,
            String cooldownLabel,
            String fallbackState) {
        String state = fallbackState;
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("kind", kind);
        event.put("user", user);
        event.put("amount", amount);
        event.put("currency", currency);
        event.put("cooldownPercent", cooldownPercent);
        event.put("cooldownLabel", "unlocked".equals(state) ? "已解锁(运营)" : cooldownLabel);
        event.put("state", state);
        event.put("auditKey", "F.commission." + id + ".status");
        return event;
    }

    private List<Map<String, Object>> commissionStatusDistribution(List<Map<String, Object>> commissionEvents) {
        return List.of(
                statusItem("var(--success)", "已解锁可提", countStates(commissionEvents, "可提", "unlocked")),
                statusItem("var(--warning)", "冷却计提中", countStates(commissionEvents, "计提")),
                statusItem("var(--danger)", "异常回退 · 红冲", countStates(commissionEvents, "异常回退")),
                statusItem("var(--ink-4)", "已驳回 / 已冻结", countStates(commissionEvents, "rejected", "frozen")));
    }

    private Map<String, Object> statusItem(String color, String name, long count) {
        return Map.of("color", color, "name", name, "count", count);
    }

    private long countStates(List<Map<String, Object>> events, String... states) {
        Set<String> expected = Set.of(states);
        return events.stream()
                .map(event -> String.valueOf(event.get("state")))
                .filter(expected::contains)
                .count();
    }

    private List<Map<String, Object>> commissionAuditFeed() {
        return commissionRepository.commissionAuditFeed(20).stream()
                .map(this::normalizeCommissionAuditFeedItem)
                .toList();
    }

    private Map<String, Object> normalizeCommissionKind(Map<String, Object> raw) {
        return commissionKind(
                textValue(raw, "key", "all"),
                textValue(raw, "code", "ALL"),
                textValue(raw, "label", "全部奖励类型"),
                textValue(raw, "amountLabel", "$0"),
                textValue(raw, "countLabel", "0 笔"),
                textValue(raw, "className", ""),
                textValue(raw, "amountColor", ""));
    }

    private Map<String, Object> normalizeCommissionFilter(Map<String, Object> raw) {
        return Map.of(
                "key", textValue(raw, "key", "all"),
                "label", textValue(raw, "label", "全部状态"));
    }

    private Map<String, Object> normalizeCommissionEvent(Map<String, Object> raw) {
        Map<String,Object> event=commissionEvent(
                textValue(raw, "id", ""),
                textValue(raw, "kind", "network"),
                textValue(raw, "user", "usr_unknown"),
                decimalValue(raw.get("amount"), BigDecimal.ZERO),
                textValue(raw, "currency", "USDT"),
                intValue(raw.get("cooldownPercent"), 0),
                textValue(raw, "cooldownLabel", "冷却中"),
                textValue(raw, "state", "计提"));
        Long parsedVersion = parseLongFromMap(raw.get("version"));
        event.put("version", parsedVersion == null ? 0L : parsedVersion);
        event.put("frozenFromStatus",textValue(raw,"frozenFromStatus",""));
        String rawStatus = textValue(raw, "rawStatus", textValue(raw, "state", "COOLING"));
        event.put("status", canonicalCommissionState(rawStatus).toLowerCase(Locale.ROOT));
        return event;
    }

    private ApiResult<Map<String, Object>> updateQuotaTier(
            String idempotencyKey, TeamCommissionConfigUpdateRequest request, String key) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
            return ApiResult.fail(409, lockMapper.countActiveByTarget("F", "ui_config", key) > 0
                    ? "OBJECT_LOCKED_BY_A2" : "A2_CONFIRMATION_REQUIRED");
        }
        String quotaCode = key.substring("F.quota.tier.".length(), key.length() - ".monthlyQuota".length());
        int monthlyQuota = parseDecimal(normalizeUiValue(request.value()), BigDecimal.valueOf(-1)).intValueExact();
        if (quotaCode.isBlank() || monthlyQuota < 0 || monthlyQuota > 1_000_000) {
            return ApiResult.fail(422, "HARDWARE_QUOTA_VALUE_INVALID");
        }
        Long expectedRaw = request.expectedVersion();
        if (expectedRaw == null || expectedRaw < 0 || expectedRaw > 1_000_000) {
            return ApiResult.fail(428, "HARDWARE_QUOTA_EXPECTED_VALUE_REQUIRED", leadershipPool().getData());
        }
        int expectedMonthlyQuota = expectedRaw.intValue();
        if (!commissionRepository.updateHardwareQuotaTierCas(quotaCode, expectedMonthlyQuota, monthlyQuota)) {
            Map<String, Object> authoritative = leadershipPool().getData();
            authoritative.put("conflict", Map.of(
                    "quotaCode", quotaCode,
                    "expectedMonthlyQuota", expectedMonthlyQuota,
                    "requestedMonthlyQuota", monthlyQuota,
                    "authoritativeReread", true));
            return ApiResult.fail(409, "HARDWARE_QUOTA_TIER_STALE_OR_MISSING", authoritative);
        }
        audit("F_TEAM_HARDWARE_QUOTA_UPDATED", "nx_team_hardware_quota_tier:" + quotaCode,
                actor(request.operator()), Map.of("quotaCode", quotaCode, "monthlyQuota", monthlyQuota,
                        "expectedMonthlyQuota", expectedMonthlyQuota,
                        "reason", request.reason().trim(), "idempotencyKey", idempotencyKey));
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_team_hardware_quota_tier", "newValue", monthlyQuota));
        return ApiResult.ok(response);
    }

    private ApiResult<Map<String, Object>> recycleQuotaUsage(
            String idempotencyKey, TeamCommissionConfigUpdateRequest request, String key) {
        String rawId = key.substring("F.quota.usage.".length(), key.length() - ".status".length());
        Long usageId = parseLongFromMap(rawId);
        if (usageId == null || usageId <= 0 || !"recycled".equalsIgnoreCase(normalizeUiValue(request.value()))) {
            return ApiResult.fail(422, "HARDWARE_QUOTA_RECYCLE_INVALID");
        }
        if (!commissionRepository.recycleHardwareQuotaUsage(usageId, request.reason().trim())) {
            return ApiResult.fail(409, "HARDWARE_QUOTA_ALREADY_RECYCLED_OR_MISSING");
        }
        audit("F_TEAM_HARDWARE_QUOTA_RECYCLED", "nx_team_hardware_quota_usage:" + usageId,
                actor(request.operator()), Map.of("usageId", usageId, "reason", request.reason().trim(),
                        "idempotencyKey", idempotencyKey));
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_team_hardware_quota_usage", "newValue", "RECYCLED"));
        return ApiResult.ok(response);
    }

    private ApiResult<Map<String, Object>> updateLeaderboardMemberStatus(
            String idempotencyKey, TeamCommissionConfigUpdateRequest request, String key) {
        Long memberUserId = leaderboardMemberUserId(key);
        String actionType = canonicalLeaderboardAction(normalizeUiValue(request.value()));
        if (memberUserId == null || memberUserId <= 0 || !Set.of("DISQUALIFIED", "FRAUD").contains(actionType)) {
            return ApiResult.fail(422, "LEADERBOARD_MEMBER_ACTION_INVALID");
        }
        String evidence = commissionRepository.leaderboardDisqualificationEvidence(memberUserId);
        if (evidence == null) {
            return ApiResult.fail(422, "NO_RISK_EVIDENCE");
        }
        if (!commissionRepository.insertLeaderboardMemberAction("week", memberUserId, actionType,
                request.reason().trim(), actor(request.operator()))) {
            return ApiResult.fail(409, "LEADERBOARD_MEMBER_ALREADY_DISQUALIFIED_OR_MISSING");
        }
        audit("F_TEAM_LEADERBOARD_MEMBER_DISQUALIFIED", "nx_team_leaderboard_action:week:" + memberUserId,
                actor(request.operator()), Map.of("memberUserId", memberUserId, "actionType", actionType,
                        "reason", request.reason().trim(), "idempotencyKey", idempotencyKey,
                        "riskEvidenceRef", evidence));
        Map<String, Object> response = leadershipPool().getData();
        response.put("updated", Map.of("key", key, "source", "nx_team_leaderboard_action", "memberUserId", memberUserId));
        return ApiResult.ok(response);
    }

    private boolean isQuotaTierKey(String key) {
        return key != null && key.matches("^F\\.quota\\.tier\\.[A-Za-z0-9_-]+\\.monthlyQuota$");
    }

    private boolean isQuotaRecycleKey(String key) {
        return key != null && key.matches("^F\\.quota\\.usage\\.[1-9][0-9]*\\.status$");
    }

    private static boolean isLeaderboardMemberStatusKey(String key) {
        return key != null && key.matches("^F\\.leaderboard\\.week\\.user\\.[1-9][0-9]*\\.status$");
    }

    private static Long leaderboardMemberUserId(String key) {
        return parseLongFromMap(key.substring("F.leaderboard.week.user.".length(), key.length() - ".status".length()));
    }

    public static ApiResult<Void> validateLeaderboardMemberProposal(
            TeamCommissionRepository repository, String key, String value) {
        if (!isLeaderboardMemberStatusKey(key)) return ApiResult.ok();
        Long memberUserId = leaderboardMemberUserId(key);
        if (memberUserId == null || !Set.of("DISQUALIFIED", "FRAUD").contains(canonicalLeaderboardAction(value))) {
            return ApiResult.fail(422, "LEADERBOARD_MEMBER_ACTION_INVALID");
        }
        return repository.leaderboardDisqualificationEvidence(memberUserId) == null
                ? ApiResult.fail(422, "NO_RISK_EVIDENCE") : ApiResult.ok();
    }

    private Map<String, Object> normalizeCommissionAuditFeedItem(Map<String, Object> raw) {
        return Map.of(
                "when", textValue(raw, "when", "-"),
                "text", textValue(raw, "text", ""),
                "level", textValue(raw, "level", "LOW"));
    }

    private String textValue(Map<String, Object> raw, String key, String fallback) {
        Object value = raw.get(key);
        if (value == null || !StringUtils.hasText(String.valueOf(value))) {
            return fallback;
        }
        return String.valueOf(value).trim();
    }

    private static BigDecimal decimalValue(Object raw, BigDecimal fallback) {
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof BigDecimal decimal) {
            return decimal;
        }
        if (raw instanceof Number) {
            return parseDecimal(String.valueOf(raw), fallback);
        }
        return parseDecimal(String.valueOf(raw), fallback);
    }

    private List<String> guardrails() {
        return guardrails(coverageFacade.snapshot());
    }

    private List<String> guardrails(TreasuryCoverageSnapshot coverage) {
        return List.of(
                "B1 coverageRatio=" + coverage.coverageRatio() + ", redline=" + coverage.redlinePct(),
                "payout-loosening writes require Idempotency-Key and confirm-with-reason",
                "team commission can request D ledger posting but cannot write wallet mapper directly");
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason) || reason.trim().length() < 6) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> executeIdempotent(
            String scope,
            String idempotencyKey,
            String hash,
            Supplier<ApiResult<Map<String, Object>>> action) {
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                scope,
                idempotencyKey,
                hash,
                ApiResult.class,
                (Supplier) action);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> executeBound(
            String scope,
            String idempotencyKey,
            String hash,
            String readAuthority,
            String target,
            Supplier<ApiResult<Map<String, Object>>> action) {
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBound(
                scope,
                idempotencyKey,
                hash,
                ApiResult.class,
                readAuthority,
                target,
                (Supplier) action);
    }

    private String vRankRequestHash(String expectedRevision, Object... parts) {
        if (expectedRevision == null) return requestHash(parts);
        Object[] command = java.util.Arrays.copyOf(parts, parts.length + 1);
        command[parts.length] = expectedRevision;
        return requestHash(command);
    }

    private String requestHash(Object... parts) {
        StringBuilder canonical = new StringBuilder();
        for (Object part : parts) {
            String value;
            if (part instanceof BigDecimal decimal) {
                value = decimal.stripTrailingZeros().toPlainString();
            } else {
                value = part == null ? "<null>" : String.valueOf(part).trim();
            }
            canonical.append(value.length()).append(':').append(value).append('\u001f');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA256_NOT_AVAILABLE", ex);
        }
    }

    private void rejectSunsetKey(String key) {
        String normalized = requireText(key, "TEAM_CONFIG_KEY_REQUIRED");
        if ("F.leaderboard.minComputePoints".equals(normalized)) return;
        String lower = normalized.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        if (lower.contains("premium") || lower.contains("points") || lower.contains("nexv2") || lower.contains("nex.v2")) {
            throw new IllegalArgumentException("Sunset capability is not an active F domain key");
        }
    }

    private BigDecimal currentValue(String key) {
        return switch (key) {
            case "directRoyaltyPct" -> configDecimal("team.direct_royalty_pct", BigDecimal.ZERO);
            case "networkRoyaltyPct" -> configDecimal("team.network_royalty_pct", BigDecimal.ZERO);
            case "binaryPairRatePct" -> configDecimal("team.binary_pair_rate_pct", BigDecimal.ZERO);
            case "maxCombinedOutflowPct" -> configDecimal("team.max_combined_outflow_pct", BigDecimal.ZERO);
            case "minPayoutUsdt" -> configDecimal("team.min_payout_usdt", BigDecimal.ZERO);
            case "rankWindowDays" -> configDecimal("team.rank_window_days", BigDecimal.ZERO);
            case "hardwareQuotaPerRank" -> configDecimal("team.hardware_quota_per_rank", BigDecimal.ZERO);
            default -> throw new IllegalArgumentException("Unsupported F team policy key");
        };
    }

    private static String configKey(String key) {
        return switch (key) {
            case "directRoyaltyPct" -> "team.direct_royalty_pct";
            case "networkRoyaltyPct" -> "team.network_royalty_pct";
            case "binaryPairRatePct" -> "team.binary_pair_rate_pct";
            case "maxCombinedOutflowPct" -> "team.max_combined_outflow_pct";
            case "minPayoutUsdt" -> "team.min_payout_usdt";
            case "rankWindowDays" -> "team.rank_window_days";
            case "hardwareQuotaPerRank" -> "team.hardware_quota_per_rank";
            default -> throw new IllegalArgumentException("Unsupported F team policy key");
        };
    }

    /**
     * F4 配置面键中，哪些走 updateUiConfig 的通用键值写入。动态业务键（票权、配额档、
     * 大使状态、榜单期状态）由各自 writer 的 CAS/修订校验处理，不能在这里绑定。
     */
    public static boolean isF4StoredUiConfigKey(String key) {
        if (key == null) {
            return false;
        }
        return (key.startsWith("F.pool.") || key.startsWith("F.quota.")
                || key.startsWith("F.ambassador.") || key.startsWith("F.leaderboard."))
                && UI_CONFIG_KEYS.contains(key);
    }

    /** Raw value of a stored UI key, read from the same source as the write path. */
    public static String proposalUiConfigValue(PlatformConfigFacade configs, String key) {
        return configs.activeValue(uiConfigStorageKey(key)).orElseGet(() -> uiConfigDefault(key));
    }

    private static String uiConfigDefault(String key) {
        if (AUTO_SETTLE_UI_KEY.equals(key)) return "on";
        return PLATFORM_CAP_PCT_UI_KEY.equals(key) ? BinarySettlementPolicyProvider.DEFAULT_PLATFORM_CAP_PCT : "";
    }

    public static String proposalCurrentValue(
            PlatformConfigFacade configs, TeamCommissionRepository rules, String operation, String key) {
        if ("f_config".equals(operation)) {
            return fConfigProposalCurrentValue(configs, key);
        }
        if ("f_unilevel_rule".equals(operation) || isUnilevelRuleKey(key)) {
            return unilevelProposalCurrentValue(rules, key);
        }
        if ("f_ui_config".equals(operation)) {
            return configs.activeValue(uiConfigStorageKey(key))
                    .filter(StringUtils::hasText)
                    .map(String::trim)
                    .orElse("未知（当前值不可用）");
        }
        return "未知（当前值不可用）";
    }

    private static String fConfigProposalCurrentValue(PlatformConfigFacade configs, String key) {
        return configs.activeValue(configKey(key))
                .filter(StringUtils::hasText)
                .map(String::trim)
                .map(value -> appendUnit(value, fConfigUnit(key)))
                .orElse("未知（当前值不可用）");
    }

    private static String appendUnit(String value, String unit) {
        if (!StringUtils.hasText(unit)) return value;
        if ("%".equals(unit)) return value.endsWith("%") ? value : value + "%";
        return value.endsWith(unit) ? value : value + " " + unit;
    }

    private static String fConfigUnit(String key) {
        return switch (key) {
            case "directRoyaltyPct", "networkRoyaltyPct", "binaryPairRatePct", "maxCombinedOutflowPct" -> "%";
            case "minPayoutUsdt" -> "USDT";
            case "rankWindowDays" -> "天";
            case "hardwareQuotaPerRank" -> "台";
            default -> "";
        };
    }

    private static String unilevelProposalCurrentValue(TeamCommissionRepository rules, String key) {
        String current = unilevelRuleValue(rules, key, true);
        if (!StringUtils.hasText(current)) return "未知（当前值不可用）";
        return key.startsWith("F.unilevel.nex.") ? current + " UVT/USDT" : current + "%";
    }

    private BigDecimal normalizeValue(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        return switch (key) {
            case "directRoyaltyPct", "networkRoyaltyPct", "binaryPairRatePct" -> bounded(value, BigDecimal.ZERO, new BigDecimal("30"));
            case "maxCombinedOutflowPct" -> bounded(value, BigDecimal.ZERO, new BigDecimal("60"));
            case "minPayoutUsdt" -> bounded(value, BigDecimal.ZERO, new BigDecimal("1000"));
            case "rankWindowDays" -> whole(value, 1, 365);
            case "hardwareQuotaPerRank" -> whole(value, 0, 100000);
            default -> throw new IllegalArgumentException("Unsupported F team policy key");
        };
    }

    private static final ObjectMapper JSON_PROBE = new ObjectMapper();

    private String normalizeUiValue(String raw) {
        String value = requireText(raw, "TEAM_CONFIG_VALUE_REQUIRED");
        String trimmed = value.trim();
        boolean isJson = trimmed.startsWith("{") || trimmed.startsWith("[");
        // JSON 类配置(头衔/Partner Status/PERIOD_PRIZE/大使预算等)放宽到 4000 字符;标量保持 160。
        int limit = isJson ? 4000 : 160;
        if (trimmed.length() > limit) {
            throw new IllegalArgumentException("F team UI config value is too long");
        }
        if (isJson && !isValidJson(trimmed)) {
            throw new IllegalArgumentException("F team UI config JSON is malformed");
        }
        return trimmed;
    }

    private static boolean isValidJson(String raw) {
        try {
            JSON_PROBE.readTree(raw);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    public static void validateBinaryUiConfig(String key, String value) {
        switch (key) {
            case "F.binary.threshold" -> BinarySettlementPolicyProvider.normalizeThreshold(value);
            case "F.binary.matchRate" -> BinarySettlementPolicyProvider.normalizeMatchRate(value);
            case "F.binary.paused", AUTO_SETTLE_UI_KEY -> {
                if (BinarySettlementPolicyProvider.parsePaused(value) == null) {
                    throw new IllegalArgumentException("F_TEAM_TOGGLE_INVALID");
                }
            }
            case PLATFORM_CAP_PCT_UI_KEY -> {
                if (BinarySettlementPolicyProvider.parsePlatformCapPct(value) == null) {
                    throw new IllegalArgumentException("F3_PLATFORM_CAP_PCT_INVALID");
                }
            }
            default -> { }
        }
    }

    // key-specific 校验:开关 / 数字范围 / JSON schema / 动态调度表达式。
    private void validateUiConfig(String key, String value) {
        validateBinaryUiConfig(key, value);
        switch (key) {
            case "F.vrank.permanent", "F.leaderboard.paused" -> {
                if (!"on".equalsIgnoreCase(value) && !"off".equalsIgnoreCase(value)) {
                    throw new IllegalArgumentException("F_TEAM_TOGGLE_INVALID");
                }
            }
            case "F.leaderboard.minComputePoints" -> {
                if (!LeaderboardComputePoints.valid(parseDecimal(value, BigDecimal.valueOf(-1)))) {
                    throw new IllegalArgumentException("F_TEAM_NUMBER_INVALID");
                }
            }
            case "F.unilevel.depth" -> {
                int depth;
                try {
                    depth = Integer.parseInt(value.trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("F_TEAM_NUMBER_INVALID");
                }
                if (depth < 1 || depth > 10) {
                    throw new IllegalArgumentException("F_TEAM_DEPTH_OUT_OF_RANGE");
                }
            }
            case "F.unilevel.depthGate" -> depthGateLayer(value);
            case "F.unilevel.depthGateRank" -> depthGateRank(value);
            // 批2a · 修复2:F.cooldown 佣金冷却期范围校验 · 单位"天",范围 0-90。
            // 越界(如 -1 / 100)拒绝,防止误填导致佣金永不解锁或冷却过长影响可提余额释放。
            case "F.cooldown" -> {
                var days = parseDecimal(value, BigDecimal.valueOf(-1));
                if (days.signum() < 0 || days.compareTo(BigDecimal.valueOf(90)) > 0) {
                    throw new IllegalArgumentException("F_TEAM_COOLDOWN_OUT_OF_RANGE");
                }
            }
            // 批2a · 修复2:F.promo.weekMultiplier promo 周倍率范围校验 · 范围 1.0-3.0。
            // 越界(如 0.5 / 3.5)拒绝,防止放大佣金流出突破 B1 覆盖率(放大杠杆参数,amplifies=true)。
            case "F.promo.weekMultiplier" -> {
                var mult = parseDecimal(value, BigDecimal.valueOf(-1));
                if (mult.compareTo(BigDecimal.ONE) < 0 || mult.compareTo(BigDecimal.valueOf(3)) > 0) {
                    throw new IllegalArgumentException("F_TEAM_PROMO_MULT_OUT_OF_RANGE");
                }
            }
            case "F.commission.anomalyThreshold" -> validateAnomalyThreshold(value);
            case "F.pool.top1MaxPct", "F.pool.top5MaxPct", "F.unilevel.mergeExitMaxPct" -> {
                var pct = parseDecimal(value, BigDecimal.valueOf(-1));
                if (pct.signum() < 0 || pct.compareTo(BigDecimal.valueOf(100)) > 0) {
                    throw new IllegalArgumentException("F_TEAM_PCT_OUT_OF_RANGE");
                }
            }
            case "F.pool.monthlyCap", "F.leaderboard.poolUsd" -> LeadershipPoolConfigGuard.parseConfiguredMoney(value);
            case "F.pool.ratio" -> LeadershipPoolConfigGuard.parseConfiguredRate(value);
            case "F.pool.unlockVRank" -> LeadershipPoolConfigGuard.parseConfiguredUnlockRank(value);
            case "F.pool.periodPrize" -> validatePeriodPrize(value);
            case "F.pool.settleCron" -> LeadershipPoolSettleScheduler.normalizeWeeklyCron(value);
            case "F.partner.tiers" -> validatePartnerTiers(value);
            case "F.vrank.titles" -> validateVrankTitles(value);
            default -> {
                // F.unilevel.L{1-7}.paused 动态 toggle(7 层独立暂停开关);非该 pattern 的 key 白名单已过滤。
                if (key.matches("F\\.unilevel\\.L[1-7]\\.paused")
                        && !"on".equalsIgnoreCase(value) && !"off".equalsIgnoreCase(value)) {
                    throw new IllegalArgumentException("F_TEAM_TOGGLE_INVALID");
                }
            }
        }
    }

    private void validateAnomalyThreshold(String value) {
        try {
            var node = JSON_PROBE.readTree(value);
            var frozen = node.get("frozen");
            var anomaly = node.get("anomaly");
            if (!node.isObject() || frozen == null || anomaly == null || !frozen.isNumber() || !anomaly.isNumber()) {
                throw new IllegalArgumentException("F_ANOMALY_THRESHOLD_SCHEMA_INVALID");
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("F_ANOMALY_THRESHOLD_SCHEMA_INVALID");
        }
    }

    // 4 周期榜单奖池(today/week/month/allTime)· 各须为非负数字。
    private void validatePeriodPrize(String value) {
        try {
            var node = JSON_PROBE.readTree(value);
            if (!node.isObject()) {
                throw new IllegalArgumentException("F_PERIOD_PRIZE_SCHEMA_INVALID");
            }
            for (String period : new String[]{"today", "week", "month", "allTime"}) {
                var amount = node.get(period);
                if (amount == null || !amount.isNumber() || amount.decimalValue().signum() < 0) {
                    throw new IllegalArgumentException("F_PERIOD_PRIZE_SCHEMA_INVALID");
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("F_PERIOD_PRIZE_SCHEMA_INVALID");
        }
    }

    // Partner Status 4 档门槛(bronze/silver/gold/diamond)· 须为数字且非递减。
    private void validatePartnerTiers(String value) {
        try {
            var node = JSON_PROBE.readTree(value);
            if (!node.isObject()) {
                throw new IllegalArgumentException("F_PARTNER_TIERS_SCHEMA_INVALID");
            }
            // Current contract: Standard / Verified / Premium / Diamond.
            // Legacy Bronze / Silver / Gold is accepted only for rolling
            // compatibility with already persisted rows.
            var bronze = node.has("standard") ? node.get("standard") : node.get("bronze");
            var silver = node.has("verified") ? node.get("verified") : node.get("silver");
            var gold = node.has("premium") ? node.get("premium") : node.get("gold");
            var diamond = node.get("diamond");
            if (bronze == null || silver == null || gold == null || diamond == null
                    || !bronze.isNumber() || !silver.isNumber() || !gold.isNumber() || !diamond.isNumber()) {
                throw new IllegalArgumentException("F_PARTNER_TIERS_SCHEMA_INVALID");
            }
            if (bronze.decimalValue().compareTo(silver.decimalValue()) > 0
                    || silver.decimalValue().compareTo(gold.decimalValue()) > 0
                    || gold.decimalValue().compareTo(diamond.decimalValue()) > 0) {
                throw new IllegalArgumentException("F_PARTNER_TIERS_NOT_ASCENDING");
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("F_PARTNER_TIERS_SCHEMA_INVALID");
        }
    }

    // V-Rank 9 阶头衔(V0-V8)· 每阶须为非空文本。
    private void validateVrankTitles(String value) {
        try {
            var node = JSON_PROBE.readTree(value);
            if (!node.isObject()) {
                throw new IllegalArgumentException("F_VRANK_TITLES_SCHEMA_INVALID");
            }
            for (String level : activeVRankLevels()) {
                var title = node.get(level);
                if (title == null || !title.isTextual() || title.asText().isBlank()) {
                    throw new IllegalArgumentException("F_VRANK_TITLES_SCHEMA_INVALID");
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("F_VRANK_TITLES_SCHEMA_INVALID");
        }
    }

    private TeamReadConfig teamReadConfig(String... additionalKeys) {
        Set<String> keys = new LinkedHashSet<>();
        Collections.addAll(keys, additionalKeys);
        UI_CONFIG_KEYS.forEach(key -> keys.add(uiConfigStorageKey(key)));
        // Policy rows still read team.ui.F.cooldown, while configValues projects the canonical cooling days.
        F2_POLICY_PARAM_SEEDS.forEach(seed -> keys.add(uiConfigKey(seed.key())));
        F_SHARED_POLICY_PARAM_SEEDS.forEach(seed -> keys.add(uiConfigKey(seed.key())));
        keys.addAll(List.of("team.direct_royalty_pct", "team.network_royalty_pct", "team.binary_pair_rate_pct",
                "team.max_combined_outflow_pct", "team.min_payout_usdt", "team.hardware_quota_per_rank",
                "team.rank_window_days", uiConfigKey("F.settlement.status"), LeadershipPoolConfigGuard.VERSION_KEY));
        return new TeamReadConfig(configFacade.activeValuesByKeys(keys));
    }

    private record TeamReadConfig(Map<String, String> stored) {
        String text(String key) {
            return Optional.ofNullable(stored.get(uiConfigKey(key))).filter(StringUtils::hasText).map(String::trim).orElse("");
        }

        BigDecimal decimal(String key) {
            return parseDecimal(stored.get(key), BigDecimal.ZERO);
        }
    }

    private Map<String, String> configValues(TeamReadConfig settings) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : UI_CONFIG_KEYS) {
            String canonicalKey = uiConfigStorageKey(key);
            String value = settings.stored().get(canonicalKey);
            if (value != null) values.put(key, projectLegacyUiValue(key, value));
        }
        values.putIfAbsent("F.leaderboard.minComputePoints", "1");
        return values;
    }

    private String projectLegacyUiValue(String key, String value) {
        return value;
    }

    private List<String> sunsetExclusions(TeamReadConfig settings) {
        Optional<String> raw = Optional.ofNullable(settings.stored().get(uiConfigKey("F.sunset.exclusions")));
        if (raw.isEmpty()) {
            return List.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (String item : raw.get().split("[,;，；\\r\\n]+")) {
            if (StringUtils.hasText(item)) {
                values.add(item.trim());
            }
        }
        return new ArrayList<>(values);
    }

    private Map<String, List<Map<String, Object>>> vRankRewards() {
        Map<String, List<Map<String, Object>>> rewards = new LinkedHashMap<>();
        for (String level : activeVRankLevels()) {
            rewards.put(level, activeRewards(level));
        }
        return rewards;
    }

    private List<Map<String, Object>> activeRewards(String level) {
        return commissionRepository.vRankRewards(level).stream()
                .map(this::normalizeRewardMap)
                .toList();
    }

    public V8PromotionSnapshot snapshotV8Promotion(long userId) {
        String originalRank = commissionRepository.currentMemberVRank(userId);
        var v7 = vRankBenefits(commissionRepository.lockVRankPolicy("V7"));
        var v8 = vRankBenefits(commissionRepository.lockVRankPolicy("V8"));
        var rewards = commissionRepository.vRankRewardsForUpdate("V8").stream()
                .map(this::normalizeRewardMap)
                .toList();
        Map<String, String> voucherNames = null;
        Map<String, String> skuNames = null;
        for (var reward : rewards) {
            String type = String.valueOf(reward.get("type")).trim().toLowerCase(Locale.ROOT);
            if ("voucher".equals(type) && reward.containsKey("voucherId")) {
                if (voucherNames == null) {
                    voucherNames = voucherLabels();
                }
                String name = voucherNames.get(reward.get("voucherId"));
                if (name != null) {
                    reward.put("voucherName", name);
                }
            } else if ("sku".equals(type) && reward.containsKey("skuId")) {
                if (skuNames == null) {
                    skuNames = skuLabels();
                }
                String name = skuNames.get(reward.get("skuId"));
                if (name != null) {
                    reward.put("skuName", name);
                }
            }
        }
        return new V8PromotionSnapshot(originalRank, rewards, v7, v8);
    }

    private VRankBenefits vRankBenefits(Map<String, Object> policy) {
        if (policy.isEmpty()) return null;
        return new VRankBenefits(
                decimalValue(policy.get("purchaseL1Rate"), BigDecimal.ZERO).stripTrailingZeros(),
                decimalValue(policy.get("purchaseL2Rate"), BigDecimal.ZERO).stripTrailingZeros(),
                decimalValue(policy.get(VRankSalaryService.POLICY_FIELD), BigDecimal.ZERO).stripTrailingZeros().toPlainString());
    }

    private Map<String, Object> normalizeRewardMap(Map<String, Object> raw) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", String.valueOf(raw.getOrDefault("id", "")));
        item.put("type", String.valueOf(raw.getOrDefault("type", "custom")));
        if (raw.containsKey("amount")) {
            item.put("amount", parseDecimal(String.valueOf(raw.get("amount")), BigDecimal.ZERO).stripTrailingZeros());
        }
        String type = String.valueOf(item.get("type")).trim().toLowerCase(Locale.ROOT);
        if ("usdt".equals(type) || "uvt".equals(type)) {
            item.put("amountText", raw.get("amount") == null ? null
                    : decimalValue(raw.get("amount"), BigDecimal.ZERO).stripTrailingZeros().toPlainString());
        }
        copyText(raw, item, "voucherId");
        copyText(raw, item, "skuId");
        copyText(raw, item, "custom");
        return item;
    }

    private void copyText(Map<String, Object> raw, Map<String, Object> target, String key) {
        Object value = raw.get(key);
        if (value != null && StringUtils.hasText(String.valueOf(value))) {
            target.put(key, String.valueOf(value));
        }
    }

    private String rewardResourceId(String level, String rewardId) {
        return "nx_v_rank_reward_rule:" + level + ":" + rewardId;
    }

    private Map<String, Object> normalizeReward(String id, VRankRewardRequest request) {
        String type = requireText(request.type(), "TEAM_VRANK_REWARD_TYPE_REQUIRED").toLowerCase(Locale.ROOT);
        if (!VRANK_REWARD_TYPES.contains(type)) {
            throw new IllegalArgumentException("Unsupported F1 V-Rank reward type");
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", requireText(id, "TEAM_VRANK_REWARD_ID_REQUIRED"));
        item.put("type", type);
        if ("usdt".equals(type) || "uvt".equals(type)) {
            if (request.amount() == null || request.amount().signum() <= 0
                    || request.amount().stripTrailingZeros().scale() > 6
                    || request.amount().compareTo(new BigDecimal("999999999999.999999")) > 0) {
                throw new IllegalArgumentException("F1 V-Rank fund reward amount must be positive and fit DECIMAL(18,6)");
            }
            item.put("amount", request.amount().stripTrailingZeros());
            return item;
        }
        if ("voucher".equals(type)) {
            String voucherId = requireText(request.voucherId(), "TEAM_VRANK_REWARD_VOUCHER_REQUIRED");
            if (!voucherLabels().containsKey(voucherId)) {
                throw new BizException(422, "TEAM_VRANK_REWARD_VOUCHER_NOT_GRANTABLE");
            }
            item.put("voucherId", voucherId);
            return item;
        }
        if ("sku".equals(type)) {
            String skuId = requireText(request.skuId(), "TEAM_VRANK_REWARD_SKU_REQUIRED");
            if (!skuLabels().containsKey(skuId)) {
                throw new BizException(422, "TEAM_VRANK_REWARD_SKU_NOT_FULFILLABLE");
            }
            item.put("skuId", skuId);
            return item;
        }
        item.put("custom", requireText(request.custom(), "TEAM_VRANK_REWARD_CUSTOM_REQUIRED"));
        return item;
    }

    /** 判定为资金类奖励:USDT/UVT 且金额>0。资金类放大平台资金流出,写入受 B1 备付金覆盖率约束。 */
    private boolean isFundRewardItem(Map<String, Object> item) {
        String type = String.valueOf(item.getOrDefault("type", "")).trim().toLowerCase(Locale.ROOT);
        if (!"usdt".equals(type) && !"uvt".equals(type)) {
            return false;
        }
        return decimalValue(item.get("amount"), BigDecimal.ZERO).compareTo(BigDecimal.ZERO) > 0;
    }

    private String nextRewardId(String level) {
        return "vr-" + level + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private Map<String, String> voucherLabels() {
        return rewardCatalogLabels(commissionRepository.vRankVoucherOptions(System.currentTimeMillis()));
    }

    private Map<String, String> skuLabels() {
        return rewardCatalogLabels(commissionRepository.vRankSkuOptions());
    }

    private Map<String, String> rewardCatalogLabels(List<Map<String, Object>> rows) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String id = String.valueOf(row.get("id"));
            String name = row.get("name") == null ? "" : String.valueOf(row.get("name"));
            labels.put(id, StringUtils.hasText(name) ? name : id);
        }
        return labels;
    }

    private Map<String, Object> leadershipSnapshot(TeamReadConfig settings, RankOverview loaded) {
        PoolRatioReadModel ratio = poolRatioReadModel(settings);
        Map<String, Object> summary = loaded == null ? commissionRepository.leadershipPoolSummary()
                : commissionRepository.rankLeadershipTotals();
        Object monthlyCap = loaded == null ? commissionRepository.leaderboardSummary().get("poolUsd")
                : summary.get("monthLeadershipUsd");
        List<Map<String, Object>> ranks = loaded == null ? leadershipRanks() : positiveVoteRanks(loaded.ranks());
        int unlockRank = leadershipUnlockRank(ranks);
        int topN = settings.decimal(uiConfigKey("F.vrank.leadership.topN")).intValue();
        if (loaded == null) ranks = leadershipRanks();
        int totalMembers = ranks.stream().mapToInt(rank -> ((Number) rank.get("pop")).intValue()).sum();
        int qualifiers = ranks.stream()
                .filter(rank -> ((Number) rank.get("v")).intValue() >= unlockRank)
                .mapToInt(rank -> ((Number) rank.get("pop")).intValue())
                .sum();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("weeklyGmvUsdt", decimalValue(summary.get("weeklyGmvUsd"), BigDecimal.ZERO));
        response.put("poolRatio", ratio.value());
        response.put("poolRatioLabel", ratio.label());
        response.put("poolRatioStatus", ratio.available() ? "READY" : "HOLD");
        response.put("poolRatioAvailable", ratio.available());
        response.put("poolRatioUnavailableReason", ratio.unavailableReason());
        response.put("monthlyCapUsdt", decimalValue(monthlyCap, BigDecimal.ZERO));
        response.put("unlockRank", unlockRank);
        response.put("topN", topN);
        response.put("ranks", ranks);
        response.put("topConcentrationPct", leadershipTopConcentrationPct(ranks, topN));
        response.put("qualifiers", qualifiers);
        response.put("totalMembers", totalMembers);
        return response;
    }

    private List<Map<String, Object>> leadershipRanks() {
        return normalizeLeadershipRanks(commissionRepository.leadershipRanks(), "v");
    }

    private List<Map<String, Object>> positiveVoteRanks(List<Map<String, Object>> levels) {
        var voters = levels.stream().filter(row -> intValue(row.get("votes"), 0) > 0).toList();
        return normalizeLeadershipRanks(voters, "leadershipRank");
    }

    private List<Map<String, Object>> normalizeLeadershipRanks(List<Map<String, Object>> rows, String rankKey) {
        return rows.stream()
                .map(row -> {
                    Map<String, Object> normalized = new LinkedHashMap<>();
                    normalized.put("v", intValue(row.get(rankKey), 0));
                    normalized.put("votes", intValue(row.get("votes"), 0));
                    normalized.put("pop", intValue(row.get("pop"), 0));
                    normalized.put("source", "nx_v_rank_config + nx_team_member");
                    return normalized;
                })
                .toList();
    }

    private int leadershipTopConcentrationPct(List<Map<String, Object>> ranks, int topN) {
        int totalVotes = ranks.stream()
                .mapToInt(rank -> ((Number) rank.get("votes")).intValue() * ((Number) rank.get("pop")).intValue())
                .sum();
        if (totalVotes <= 0) {
            return 0;
        }
        int remaining = topN;
        int topVotes = 0;
        List<Map<String, Object>> sorted = ranks.stream()
                .sorted(Comparator.comparingInt((Map<String, Object> rank) -> ((Number) rank.get("votes")).intValue()).reversed())
                .toList();
        for (Map<String, Object> rank : sorted) {
            int take = Math.min(remaining, ((Number) rank.get("pop")).intValue());
            topVotes += take * ((Number) rank.get("votes")).intValue();
            remaining -= take;
            if (remaining <= 0) {
                break;
            }
        }
        return BigDecimal.valueOf(topVotes)
                .multiply(new BigDecimal("100"))
                .divide(BigDecimal.valueOf(totalVotes), 0, RoundingMode.HALF_UP)
                .intValue();
    }

    private List<String> activeVRankLevels() {
        return commissionRepository.vRankRows().stream().map(row -> String.valueOf(row.get("v"))).toList();
    }

    private VRankSeed requireVRank(String rank) {
        String normalized = requireText(rank, "TEAM_VRANK_REQUIRED").toUpperCase(Locale.ROOT);
        if (!VRANK_LEVELS.contains(normalized) || !activeVRankLevels().contains(normalized)) {
            throw new IllegalArgumentException("Unsupported F1 V-Rank level");
        }
        return new VRankSeed(normalized);
    }

    private String normalizeVRankThreshold(String rank, String field, String raw) {
        if (VRankSalaryService.POLICY_FIELD.equals(field)) {
            if ("V0".equals(rank) || "V1".equals(rank)) {
                throw new BizException(422, "VRANK_SALARY_RANK_FIXED");
            }
            return VRankSalaryService.parseAmount(raw).toPlainString();
        }
        String value = normalizeUiValue(raw);
        if (PURCHASE_RANK_FIELDS.contains(field)) {
            BigDecimal rate;
            try {
                rate = new BigDecimal(value).stripTrailingZeros();
            } catch (NumberFormatException invalid) {
                throw new BizException(422, "VRANK_PURCHASE_RATE_INVALID");
            }
            if (rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) > 0 || rate.scale() > 4) {
                throw new BizException(422, "VRANK_PURCHASE_RATE_INVALID");
            }
            return rate.toPlainString();
        }
        if ("legRank".equals(field)) {
            String target = value.toUpperCase(Locale.ROOT);
            if (!"NONE".equals(target) && (!activeVRankLevels().contains(target)
                    || !VRANK_LEVELS.contains(target) || VRANK_LEVELS.indexOf(target) >= VRANK_LEVELS.indexOf(rank))) {
                throw new IllegalArgumentException("F1 V-Rank leg rank must be an active lower rank or NONE");
            }
            return target;
        }
        BigDecimal number = parseDecimal(value);
        boolean points = "selfBuy".equals(field) || "teamGv".equals(field);
        long max = points ? MAX_SAFE_COMPUTE_POINTS : Integer.MAX_VALUE;
        if (number.signum() < 0 || number.stripTrailingZeros().scale() > 0
                || number.compareTo(BigDecimal.valueOf(max)) > 0) {
            throw new IllegalArgumentException("F1 V-Rank threshold must be a non-negative whole number within " + max);
        }
        return number.toPlainString();
    }

    private Object vRankThresholdBusinessValue(String field, String value) {
        return switch (field) {
            case "selfBuy", "teamGv" -> parseDecimal(value).longValueExact();
            case "directRefs", "legCount" -> parseDecimal(value).intValueExact();
            case "legRank" -> "NONE".equals(value) ? null : value;
            case "purchaseL1Rate", "purchaseL2Rate", VRankSalaryService.POLICY_FIELD -> new BigDecimal(value);
            default -> throw new IllegalArgumentException("Unsupported F1 V-Rank threshold field");
        };
    }

    private int leadershipUnlockRank(List<Map<String, Object>> ranks) {
        return ranks.stream()
                .filter(row -> intValue(row.get("votes"), 0) > 0)
                .mapToInt(row -> intValue(row.get("v"), 0))
                .min()
                .orElse(0);
    }

    private String quotaUnlock(List<Map<String, Object>> activeQuotaRows, String code) {
        return activeQuotaRows.stream()
                .filter(row -> textValue(row, "name", "").toUpperCase(Locale.ROOT).contains(code))
                .findFirst()
                .map(row -> "月配额 " + row.get("cap"))
                .orElse("");
    }

    private static String uiConfigStorageKey(String key) {
        return "F.cooldown".equals(key) ? COMMISSION_COOLING_DAYS_KEY : uiConfigKey(key);
    }

    private static String uiConfigKey(String key) {
        return "team.ui." + key;
    }

    private static Set<String> uiConfigKeys() {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(List.of(
                "F.vrank.leadership.unlockRank",
                "F.vrank.leadership.topN"));
        for (int i = 1; i <= 12; i++) {
            keys.add("F.fulfillment.V" + i + ".queue.status");
        }
        for (F2PolicyParamSeed seed : F2_POLICY_PARAM_SEEDS) {
            keys.add(seed.key());
        }
        keys.addAll(List.of(
                "F.cooldown",
                "F.promo.weekMultiplier",
                "F.royalty.minPayout",
                "F.peer.rate",
                "F.unilevel.depthGate",
                "F.unilevel.depthGateRank",
                "F.unilevel.nexCap",
                "F.unilevel.backfill",
                "F.sunset.exclusions",
                "F.binary.threshold",
                "F.binary.matchRate",
                AUTO_SETTLE_UI_KEY,
                PLATFORM_CAP_PCT_UI_KEY,
                "F.binary.spillover",
                "F.binary.gvResetCron",
                "F.binary.settlePeriod",
                "F.binary.residualPolicy",
                "F3.dailyCap.currentLabel",
                "F3.dailyCap.windowLabel",
                "F3.dailyCap.nextTrigger",
                "F3.dailyCap.nextLabel",
                "F.pool.ratio",
                "F.pool.monthlyCap",
                "F.vrank.titles",
                "F.prize.name",
                "F.pool.settleCron",
                "F.pool.unlockVRank",
                // 批1b · 中风险:开关 / 数字范围 / JSON schema(配置面存储,业务逻辑消费留后续)。
                "F.vrank.permanent",
                "F.leaderboard.paused",
                "F.leaderboard.minComputePoints",
                "F.unilevel.depth",
                "F.unilevel.mergeExitMaxPct",
                "F.commission.anomalyThreshold",
                // 批1c · 高风险:资金/结算语义型配置(配置面存储 + schema 校验;业务逻辑消费 + B1 红线归属留后续批次)。
                "F.binary.paused",
                "F.pool.top1MaxPct",
                "F.pool.top5MaxPct",
                "F.pool.periodPrize",
                "F.unilevel.L1.paused",
                "F.unilevel.L2.paused",
                "F.unilevel.L3.paused",
                "F.unilevel.L4.paused",
                "F.unilevel.L5.paused",
                "F.unilevel.L6.paused",
                "F.unilevel.L7.paused",
                "F.partner.tiers",
                // A1 批2b 修复1:F4 主流程按钮 key 白名单补齐(票权/配额/榜单奖池)。
                // 票权 F.pool.votes.V{n} 由 isVRankVoteKey 动态分发到业务表,不在此静态白名单内,但 leadership_pool summary 已展示。
                // 配额 3 key(proUnlock/rackUnlock/monthlyStock)走配置层兜底(nx_team_hardware_quota_tier tier 级细化留后续)。
                "F.quota.proUnlock",
                "F.quota.rackUnlock",
                "F.quota.monthlyStock",
                // 榜单 poolUsd 走配置层(nx_team_leaderboard_action 无奖池字段,业务表落库留后续 D4 联动);
                // period.status 由 isLeaderboardPeriodStatusKey 动态分发到业务表 INSERT,不在此静态白名单。
                "F.leaderboard.poolUsd"));
        return Collections.unmodifiableSet(keys);
    }

    private boolean loosensPayoutControl(String key, BigDecimal oldValue, BigDecimal newValue) {
        return switch (key) {
            case "directRoyaltyPct", "networkRoyaltyPct", "binaryPairRatePct", "maxCombinedOutflowPct", "hardwareQuotaPerRank" ->
                    newValue.compareTo(oldValue) > 0;
            case "minPayoutUsdt", "rankWindowDays" -> newValue.compareTo(oldValue) < 0;
            default -> false;
        };
    }

    private void requirePayoutIncreaseCoverage(boolean increasesPayout) {
        if (!increasesPayout) return;
        String reason;
        try {
            reason = BinarySettlementPolicyProvider.currentCoverageBlock(coverageFacade.snapshot());
        } catch (DataAccessException failure) {
            log.debug("Could not read coverage for F payout increase", failure);
            reason = "B1_COVERAGE_UNRELIABLE";
        }
        if (reason != null) {
            throw new AdminCommandBusinessRejection(422, reason, ApiResult.fail(422, reason));
        }
    }

    private BigDecimal configDecimal(String key, BigDecimal fallback) {
        return configFacade.activeValue(key)
                .flatMap(value -> Optional.ofNullable(parseDecimal(value, fallback)))
                .orElse(BigDecimal.ZERO);
    }

    private int resolveCommissionCoolingDays() {
        return commissionCoolingDays(configFacade.activeValue(COMMISSION_COOLING_DAYS_KEY).orElse(""));
    }

    private static int commissionCoolingDays(String value) {
        try {
            int days = Integer.parseInt(value.trim());
            return days >= 0 && days <= 90 ? days : DEFAULT_COMMISSION_COOLING_DAYS;
        } catch (NumberFormatException ignored) {
            return DEFAULT_COMMISSION_COOLING_DAYS;
        }
    }

    private String configText(String key, String fallback) {
        return configFacade.activeValue(uiConfigKey(key))
                .filter(StringUtils::hasText)
                .map(String::trim)
                .orElse("");
    }

    private boolean boolConfig(String raw) {
        return Optional.ofNullable(raw)
                .filter(StringUtils::hasText)
                .map(value -> {
                    String normalized = value.trim().toLowerCase(Locale.ROOT);
                    return "true".equals(normalized) || "1".equals(normalized) || "on".equals(normalized);
                })
                .orElse(false);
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

    /** Check the proposed F2 layer rate before creating or approving a ticket. */
    public static void validateUnilevelUsdtRate(String key, String value) {
        if (isUnilevelRuleKey(key) && !key.startsWith("F.unilevel.nex.")) {
            unilevelUsdtRate(value);
        }
    }

    private static BigDecimal unilevelUsdtRate(String value) {
        BigDecimal percentagePoints;
        try {
            percentagePoints = parseDecimal(value);
        } catch (IllegalArgumentException invalid) {
            throw new BizException(422, "F2_USDT_RATE_INVALID");
        }
        if (percentagePoints.signum() < 0 || percentagePoints.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new BizException(422, "F2_USDT_RATE_OUT_OF_RANGE");
        }
        return percentPointRatio(percentagePoints);
    }

    /** F2 percentage points must convert exactly to the stored DECIMAL(10,6) ratio. */
    private static BigDecimal percentPointRatio(BigDecimal percentagePoints) {
        if (percentagePoints.stripTrailingZeros().scale() > 4) {
            throw new BizException(422, "F2_USDT_RATE_PRECISION_INVALID");
        }
        return percentagePoints.movePointLeft(2).setScale(6);
    }

    private static BigDecimal percentRatio(String raw, BigDecimal fallback) {
        if (!StringUtils.hasText(raw)) {
            return BigDecimal.ZERO;
        }
        String value = raw.trim();
        if (value.endsWith("%")) {
            return parseDecimal(value, fallback.multiply(new BigDecimal("100")))
                    .divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP);
        }
        BigDecimal parsed = parseDecimal(value, fallback);
        return parsed.compareTo(BigDecimal.ONE) > 0
                ? parsed.divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP)
                : parsed;
    }

    private int intValue(Object raw, int fallback) {
        if (raw instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue()).setScale(0, RoundingMode.DOWN).intValue();
        }
        if (raw == null) {
            return fallback;
        }
        return parseDecimal(String.valueOf(raw), BigDecimal.valueOf(fallback)).setScale(0, RoundingMode.DOWN).intValue();
    }

    private boolean boolValue(Object raw, boolean fallback) {
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw == null || !StringUtils.hasText(String.valueOf(raw))) {
            return fallback;
        }
        String normalized = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return "true".equals(normalized) || "1".equals(normalized) || "on".equals(normalized);
    }

    private int moneyLabelToInt(String raw, int fallback) {
        if (!StringUtils.hasText(raw)) {
            return 0;
        }
        String normalized = raw.trim()
                .replace("$", "")
                .replace(",", "")
                .replace("USDT", "")
                .replace("usdt", "")
                .trim();
        BigDecimal multiplier = BigDecimal.ONE;
        String upper = normalized.toUpperCase(Locale.ROOT);
        if (upper.endsWith("K")) {
            multiplier = new BigDecimal("1000");
            normalized = normalized.substring(0, normalized.length() - 1);
        } else if (upper.endsWith("M")) {
            multiplier = new BigDecimal("1000000");
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return parseDecimal(normalized, BigDecimal.valueOf(fallback))
                .multiply(multiplier)
                .setScale(0, RoundingMode.HALF_UP)
                .intValue();
    }

    private String moneyCompact(int value) {
        if (Math.abs(value) >= 1_000_000) {
            return "$" + BigDecimal.valueOf(value)
                    .divide(new BigDecimal("1000000"), 2, RoundingMode.HALF_UP)
                    .stripTrailingZeros()
                    .toPlainString() + "M";
        }
        if (Math.abs(value) >= 1_000) {
            return "$" + BigDecimal.valueOf(value)
                    .divide(new BigDecimal("1000"), 1, RoundingMode.HALF_UP)
                    .stripTrailingZeros()
                    .toPlainString() + "k";
        }
        return "$" + value;
    }

    private BigDecimal bounded(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException("Numeric value is out of range");
        }
        return value.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private BigDecimal whole(BigDecimal value, int min, int max) {
        int whole = value.setScale(0, RoundingMode.DOWN).intValue();
        if (whole < min || whole > max) {
            throw new IllegalArgumentException("Whole number is out of range");
        }
        return BigDecimal.valueOf(whole);
    }

    private BigDecimal percent(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private static String actor(String claimedOperator) {
        String resolved = AdminActorResolver.resolve(
                StringUtils.hasText(claimedOperator) ? claimedOperator.trim() : "system");
        return StringUtils.hasText(resolved) ? resolved : "system";
    }

    private void audit(String action, String resourceId, String operator, Map<String, Object> detail) {
        audit(action, resourceId, operator, detail, false);
    }

    private void audit(String action, String resourceId, String operator, Map<String, Object> detail, boolean required) {
        AuditLogWriteRequest write = AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("TEAM_POLICY")
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(actor(operator))
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build();
        if (required) auditLogService.recordRequired(write);
        else auditLogService.record(write);
    }

    /**
     * A2 approval is the only safe boundary for publishing a UI-backed F-domain policy change.
     * The ticket id is carried by {@link A2ReplayContext}, which makes the immutable outbox row
     * directly reconcilable with the approved operation and keeps ordinary direct writes silent.
     */
    private void publishApprovedUiConfigOutbox(
            String key,
            String oldValue,
            String newValue,
            TeamCommissionConfigUpdateRequest request,
            LeaderboardPauseSnapshotService.State pauseChange) {
        String operationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(operationId)) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>(Map.of(
                        "operationId", operationId,
                        "domain", "F",
                        "key", key,
                        "oldValue", oldValue,
                        "newValue", newValue,
                        "operator", actor(request.operator()),
                        "reason", request.reason().trim()));
        if (pauseChange != null) {
            payload.put("pauseSnapshotId", pauseChange.id());
            payload.put("pauseCapturedAt", pauseChange.capturedAt());
        }
        eventOutboxService.publish("A2_OPERATION", operationId, "F_TEAM_UI_CONFIG_APPROVED", payload);
    }

    // ============================================================
    // Sprint 5:F1 V-Rank 晋升引擎 HTTP 端点服务方法
    // ============================================================

    /**
     * 端点 1:手动触发用户 V-Rank 评估。
     *
     * <p>调 {@link VRankPromotionEngine#evaluate}(MANUAL ctx),返回 {before, after, promoted, rewards[]}:
     * <ul>
     *   <li>{@code before} — 评估前的当前阶(commissionRepository.currentMemberVRank)</li>
     *   <li>{@code after} — 引擎返回的新阶(engine.evaluate)</li>
     *   <li>{@code promoted} — after 的等级高于 before</li>
     *   <li>{@code rewards} — after 阶配置的奖励规则(nx_v_rank_reward_rule;实际派发流水查 payout 表)</li>
     * </ul>
     * 引擎内部已带 @Transactional + audit_no 幂等链,本方法无需 requireCommand。
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> evaluateVRank(Long userId) {
        if (userId == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        String before = commissionRepository.currentMemberVRank(userId);
        VRankPromotionContext ctx = new VRankPromotionContext(
                userId,
                VRankPromotionContext.TriggerType.MANUAL_OPERATION,
                null,
                resolveOperator("MANUAL"));
        String after = vRankPromotionEngine.evaluate(ctx);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("userId", userId);
        response.put("before", before);
        response.put("after", after);
        response.put("promoted", vRankIndex(after) > vRankIndex(before));
        response.put("rewards", activeRewards(after));
        response.put("source", "VRankPromotionEngine.evaluate");
        return ApiResult.ok(response);
    }

    /**
     * 端点 2:F1-MD1 手动晋升/回滚(越级 / 降阶处置)。
     *
     * <p>流程:① requireCommand(Idempotency-Key + reason) ② targetV ∈ V0-V8 + direction 与 (targetV vs currentV) 一致
     * ③ A2 对象锁 lockMapper.countActiveByTarget("F","vrank_override",userId)>0 → 409 OBJECT_LOCKED_BY_A2
     * ④ @Transactional:UPDATE nx_team_member.v_rank + INSERT nx_user_level_log(is_manual=1, reason="[MANUAL]"+reason)
     * ⑤ promote 方向调 rewardDispatcher.dispatch(MANUAL ctx) 越级派奖;rollback 不派奖不剥夺
     * ⑥ audit F_TEAM_VRANK_OVERRIDDEN ⑦ 响应含联动预览(unilevelDepth/peerBonus/votes 从 nx_v_rank_config before/after 读)
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> overrideVRank(Long userId, String idempotencyKey, VRankOverrideRequest request) {
        if (userId == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey,
                request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String targetV = requireVRank(request.targetV()).v();
        String direction = requireText(request.direction(), "TEAM_VRANK_DIRECTION_REQUIRED")
                .toLowerCase(Locale.ROOT);
        if (!"promote".equals(direction) && !"rollback".equals(direction)) {
            throw new IllegalArgumentException("F1 V-Rank direction must be promote or rollback");
        }
        String currentV = commissionRepository.currentMemberVRank(userId);
        int currentIdx = vRankIndex(currentV);
        int targetIdx = vRankIndex(targetV);
        // 方向一致性校验:promote 必须 targetV > currentV;rollback 必须 targetV < currentV
        if ("promote".equals(direction) && targetIdx <= currentIdx) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "VRANK_OVERRIDE_DIRECTION_MISMATCH: promote requires targetV > currentV");
        }
        if ("rollback".equals(direction) && targetIdx >= currentIdx) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "VRANK_OVERRIDE_DIRECTION_MISMATCH: rollback requires targetV < currentV");
        }
        // A2 对象锁:同 userId 存在未完成 A2 提案 → 409 OBJECT_LOCKED_BY_A2(对齐 updateConfig 范式)
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "vrank_override", String.valueOf(userId)) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String operator = resolveOperator("MANUAL", actor(request.operator()));
        boolean updated = commissionRepository.updateMemberVRank(userId, targetV);
        if (!updated) {
            return ApiResult.fail(422, "VRANK_MEMBER_UPDATE_FAILED");
        }
        boolean promoted = "promote".equals(direction);
        boolean firstReached = promoted && !commissionRepository.hasPreviouslyReachedVRank(userId, targetIdx);
        boolean logInserted = commissionRepository.insertUserLevelLog(
                userId,
                currentV,
                targetV,
                direction.toUpperCase(Locale.ROOT),
                operator,
                null,
                idempotencyKey.trim(),
                "VRANK-OVERRIDE-" + userId + "-" + currentV + "-" + targetV + "-" + UUID.randomUUID().toString().substring(0, 8),
                true);
        if (!logInserted) {
            throw new IllegalStateException("VRANK_LEVEL_LOG_INSERT_FAILED");
        }
        if (promoted) {
            if (firstReached) {
                VRankPromotionContext ctx = new VRankPromotionContext(
                        userId, VRankPromotionContext.TriggerType.MANUAL_OPERATION, idempotencyKey.trim(), operator);
                vRankRewardDispatcher.dispatch(userId, targetV, VRankEvaluationSnapshot.empty(), ctx);
            }
            vRankPromotionEngine.publishPromotionCompleted(userId, currentV, targetV);
        }
        audit("F_TEAM_VRANK_OVERRIDDEN", "nx_team_member:" + userId + ".v_rank", operator, Map.of(
                "userId", userId,
                "fromCode", currentV,
                "toCode", targetV,
                "direction", direction,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        // 联动预览:从 nx_v_rank_config 读 before/after 的 unilevelDepth/peerBonus/votes
        Map<String, Object> beforePreview = vRankPreview(currentV);
        Map<String, Object> afterPreview = vRankPreview(targetV);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("userId", userId);
        response.put("before", currentV);
        response.put("after", targetV);
        response.put("direction", direction);
        response.put("updated", updated);
        response.put("logInserted", logInserted);
        response.put("beforePreview", beforePreview);
        response.put("afterPreview", afterPreview);
        response.put("source", "nx_team_member + nx_user_level_log + nx_v_rank_config");
        return ApiResult.ok(response);
    }

    /**
     * 端点 3:V-Rank 晋升流水查询(nx_user_level_log WHERE level_type='VRANK')。
     */
    public ApiResult<Map<String, Object>> queryPromotionLog(VRankPromotionLogQuery query) {
        Long userId = query == null ? null : query.userId();
        String v = normalizeVRankCode(query == null ? null : query.v());
        String cohort = query == null ? null : trimToNull(query.cohort());
        String from = query == null ? null : trimToNull(query.from());
        String to = query == null ? null : trimToNull(query.to());
        Long beforeId = positiveCursor(query == null ? null : query.cursor(), "F1_PROMOTION_CURSOR_INVALID");
        List<Map<String, Object>> fetched = commissionRepository
                .queryPromotionLogPage(userId, v, cohort, from, to, beforeId, 101);
        boolean hasMore = fetched.size() > 100;
        List<Map<String, Object>> rawPage = fetched.stream().limit(100).toList();
        List<Map<String, Object>> rows = rawPage.stream()
                .map(this::normalizePromotionLogRow)
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F1");
        response.put("filters", Map.of(
                "userId", userId == null ? "" : userId,
                "v", v == null ? "" : v,
                "cohort", cohort == null ? "" : cohort,
                "from", from == null ? "" : from,
                "to", to == null ? "" : to,
                "cursor", beforeId == null ? "" : beforeId));
        response.put("total", Math.toIntExact(commissionRepository.countPromotionLog(userId, v, cohort, from, to)));
        response.put("limit", 100);
        response.put("nextCursor", hasMore && !rawPage.isEmpty()
                ? String.valueOf(rawPage.get(rawPage.size() - 1).get("id")) : "");
        response.put("items", rows);
        response.put("source", "nx_user_level_log LEFT JOIN nx_user + nx_janus_device");
        return ApiResult.ok(response);
    }

    /** 读 nx_v_rank_config 单阶联动字段(unilevelDepth/peerBonus/votes)。Sprint6 扩展:VRankConfigRow 已携带 3 字段。 */
    private Map<String, Object> vRankPreview(String rankCode) {
        VRankConfigRow row = commissionRepository.vRankConfigRows().stream()
                .filter(r -> rankCode != null && rankCode.equalsIgnoreCase(r.rankCode()))
                .findFirst()
                .orElse(null);
        Map<String, Object> preview = new LinkedHashMap<>();
        if (row == null) {
            preview.put("rankCode", rankCode);
            preview.put("unilevelDepth", null);
            preview.put("peerBonusRate", null);
            preview.put("votes", null);
            return preview;
        }
        preview.put("rankCode", row.rankCode());
        preview.put("unilevelDepth", row.unilevelDepth());
        preview.put("peerBonusRate", row.peerBonusRate());
        preview.put("votes", row.leadershipVotes());
        preview.put("source", "nx_v_rank_config.unilevel_depth/peer_bonus_rate/leadership_votes");
        return preview;
    }

    /** "V3" → 索引 3;非法 → 0。 */
    private int vRankIndex(String rankCode) {
        if (!StringUtils.hasText(rankCode)) {
            return 0;
        }
        String upper = rankCode.trim().toUpperCase(Locale.ROOT);
        if (!upper.startsWith("V")) {
            return 0;
        }
        try {
            int idx = Integer.parseInt(upper.substring(1));
            return (idx >= 0 && idx <= 12) ? idx : 0;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** 归一化 V 阶代码(大写);空字符串 → null;非法 → 原样大写(由 SQL 自然无命中)。 */
    private String normalizeVRankCode(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private String trimToNull(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private Long positiveCursor(String raw, String errorCode) {
        String value = trimToNull(raw);
        if (value == null) return null;
        if (!value.matches("[1-9]\\d{0,18}")) throw new BizException(422, errorCode);
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ex) {
            throw new BizException(422, errorCode);
        }
    }

    /** 解析 operator:有值用值,缺省用上下文 admin id 或 "MANUAL"。 */
    private String resolveOperator(String fallback) {
        Long adminId = parseAdminIdFromContext();
        if (adminId != null) {
            return "admin-" + adminId;
        }
        return fallback;
    }

    private String resolveOperator(String fallback, String explicit) {
        if (StringUtils.hasText(explicit)) {
            return explicit.trim();
        }
        return resolveOperator(fallback);
    }

    /** normalize promotion-log row:补全字段 + 统一 isManual 为 Boolean。 */
    private Map<String, Object> normalizePromotionLogRow(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", raw.getOrDefault("id", ""));
        row.put("userId", raw.getOrDefault("userId", ""));
        row.put("fromCode", textValue(raw, "fromCode", ""));
        row.put("toCode", textValue(raw, "toCode", ""));
        row.put("reason", textValue(raw, "reason", ""));
        row.put("operator", textValue(raw, "operator", ""));
        row.put("snapshot", raw.getOrDefault("snapshot", ""));
        row.put("triggerEventId", textValue(raw, "triggerEventId", ""));
        row.put("auditNo", textValue(raw, "auditNo", ""));
        row.put("isManual", boolValue(raw.get("isManual"), false));
        row.put("cohort", raw.getOrDefault("cohort", ""));
        row.put("nickname", textValue(raw, "nickname", ""));
        row.put("createdAt", textValue(raw, "createdAt", ""));
        return row;
    }

    // ============================================================
    // Sprint 6:F1 V-Rank 派发流水查询/补发/撤销 HTTP 端点服务方法(3 个)
    // ============================================================

    /**
     * 端点 4:F1-MD4 派发流水查询。
     *
     * <p>查 nx_v_rank_reward_payout WHERE is_deleted=0 ORDER BY id DESC LIMIT 100。
     * 支持 type/v/status/userId/cursor 五维筛选；cursor 是不透明的递减数字行 id。
     */
    public ApiResult<Map<String, Object>> queryRewardPayouts(String type,
                                                             String v,
                                                             String status,
                                                             Long userId,
                                                             String cursor) {
        String normType = trimToNull(type);
        String normV = normalizeVRankCode(v);
        String normStatus = trimToNull(status) == null ? null : trimToNull(status).toUpperCase(Locale.ROOT);
        Long beforeId = positiveCursor(cursor, "F1_PAYOUT_CURSOR_INVALID");
        List<Map<String, Object>> fetched = commissionRepository
                .queryRewardPayoutsPage(normType, normV, normStatus, userId, beforeId, 101);
        boolean hasMore = fetched.size() > 100;
        List<Map<String, Object>> rawPage = fetched.stream().limit(100).toList();
        List<Map<String, Object>> rows = rawPage.stream()
                .map(this::normalizeRewardPayoutRow)
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F1");
        response.put("filters", Map.of(
                "type", normType == null ? "" : normType,
                "v", normV == null ? "" : normV,
                "status", normStatus == null ? "" : normStatus,
                "userId", userId == null ? "" : userId,
                "cursor", beforeId == null ? "" : beforeId));
        response.put("total", Math.toIntExact(commissionRepository.countRewardPayouts(normType, normV, normStatus, userId)));
        response.put("limit", 100);
        response.put("nextCursor", hasMore && !rawPage.isEmpty()
                ? String.valueOf(rawPage.get(rawPage.size() - 1).get("rowId")) : "");
        response.put("items", rows);
        response.put("source", "nx_v_rank_reward_payout");
        return ApiResult.ok(response);
    }

    /**
     * 端点 5:F1-MD4 补发(找原 payout → 重派)。
     *
     * <p>流程:① requireCommand ② 找原 payout(by payout_id,不存在 → VALIDATION_FAILED PAYOUT_NOT_FOUND)
     * ③ 资金类 (USDT/UVT) 补发要求 B1 覆盖率可核实且不低于红线
     *   + 新 commission_event + TreasuryLedgerPostingFacade.postLedgerEntry(IN/PENDING);
     *   权益类(voucher/sku/custom)不进 D4,直接 UPDATE payout。
     * ④ UPDATE payout status=REISSUED + operator + reason ⑤ audit F_TEAM_REWARD_REISSUED
     *
     * <p>幂等保障:原 payout 状态非 REVERSED/REISSUED 才允许补发(防止重复补发)。
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> reissueRewardPayout(String payoutId,
                                                              String idempotencyKey,
                                                              VRankRewardPayoutActionRequest request) {
        if (!StringUtils.hasText(payoutId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PAYOUT_ID_REQUIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey,
                request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        Map<String, Object> original = commissionRepository.findRewardPayoutByPayoutId(payoutId.trim());
        if (original == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PAYOUT_NOT_FOUND");
        }
        String currentStatus = String.valueOf(original.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        // 幂等:仅 REVERSED 状态允许补发(已 REVERSED 的才需补发;GRANTED 已派发,REISSUED 已补发,均拒)
        if (!"REVERSED".equals(currentStatus)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "PAYOUT_REISSUE_REQUIRES_REVERSED: current=" + currentStatus);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "vrank_reward_payout", payoutId.trim()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String rewardType = String.valueOf(original.getOrDefault("rewardType", "")).toLowerCase(Locale.ROOT);
        Long userId = parseLongFromMap(original.get("userId"));
        Long sponsorUserId = parseLongFromMap(original.get("sponsorUserId"));
        String rankCode = String.valueOf(original.getOrDefault("rankCode", ""));
        BigDecimal amount = decimalValue(original.get("amount"), BigDecimal.ZERO);
        String operator = resolveOperator("MANUAL", request == null ? null : actor(request.operator()));
        String reason = request.reason().trim();

        // 资金类(usdt/nex)B1 预检 + 新 commission_event + ledgerPostingFacade.postLedgerEntry
        // SKU 按原 payout 标的联动真实权益;券/custom 保留既有分支。
        if ("usdt".equals(rewardType) || "uvt".equals(rewardType)) {
            requirePayoutIncreaseCoverage(amount.signum() > 0);
            String currency = "usdt".equals(rewardType) ? "USDT" : "UVT";
            boolean sponsorPayout = sponsorUserId != null;
            Long recipientUserId = sponsorPayout ? sponsorUserId : userId;
            BigDecimal amountUsdt = "USDT".equals(currency) ? amount : BigDecimal.ZERO;
            BigDecimal amountNex = "UVT".equals(currency) ? amount : BigDecimal.ZERO;
            String remark = "F1 V-Rank reward REISSUE | rank=" + rankCode + " type=" + rewardType + " operator=" + operator;
            Long newCommissionEventId = commissionRepository.insertCommissionEvent(
                    recipientUserId, sponsorPayout ? "cultivation" : "vrank_reward",
                    sponsorPayout ? userId : null, currency, amountUsdt, amountNex,
                    sponsorPayout ? "UNLOCKED" : "COOLING", sponsorPayout ? 0 : resolveCommissionCoolingDays(), remark);
            if (newCommissionEventId == null) {
                throw new IllegalStateException("COMMISSION_EVENT_INSERT_FAILED");
            }
            String billId;
            if (sponsorPayout) {
                billId = "F5-COMMISSION-" + newCommissionEventId + "-RELEASE";
                ledgerPostingFacade.releaseCommissionFunds(newCommissionEventId);
            } else {
                billId = "F1-VRANKREWARD-REISSUE-" + newCommissionEventId;
                ledgerPostingFacade.postLedgerEntry(
                        billId, recipientUserId, "TEAM_COMMISSION", currency, "IN", amount, "PENDING", remark);
            }
            if (!commissionRepository.linkReissuedRewardCommission(payoutId.trim(), newCommissionEventId, billId)) {
                throw new IllegalStateException("PAYOUT_COMMISSION_LINK_CONFLICT");
            }
        }

        if ("sku".equals(rewardType)) {
            skuFulfillmentService.reissueSkuReward(userId, rankCode, textValue(original, "skuId", ""), operator);
        }
        if ("voucher".equals(rewardType) && userId != null
                && StringUtils.hasText(textValue(original, "voucherId", ""))) {
            VoucherGrantFacade.VoucherGrantResult grantResult = vRankRewardDispatcher.reissueVoucherReward(userId, rankCode,
                    textValue(original, "voucherId", ""), payoutId.trim(), idempotencyKey.trim(), operator);
            if (grantResult == null || !"AVAILABLE".equalsIgnoreCase(String.valueOf(grantResult.status()))) {
                throw new BizException(409, "VOUCHER_REISSUE_GRANT_NOT_AVAILABLE: status="
                        + (grantResult == null ? "none" : grantResult.status()));
            }
        }
        boolean updated = commissionRepository.updateRewardPayoutStatus(
                payoutId.trim(), "REISSUED", operator, "[REISSUE] " + reason);
        if (!updated) {
            throw new IllegalStateException("PAYOUT_UPDATE_FAILED");
        }
        audit("F_TEAM_REWARD_REISSUED", "nx_v_rank_reward_payout:" + payoutId, operator, Map.of(
                "payoutId", payoutId,
                "userId", userId,
                "rankCode", rankCode,
                "rewardType", rewardType,
                "amount", amount,
                "reason", reason,
                "idempotencyKey", idempotencyKey.trim()));
        eventOutboxService.publish(
                "VRANK_REWARD_PAYOUT",
                payoutId.trim(),
                "VRANK_REWARD_PAYOUT_REISSUED",
                Map.of(
                        "payoutId", payoutId.trim(),
                        "userId", userId == null ? "" : userId,
                        "rankCode", rankCode,
                        "rewardType", rewardType,
                        "amount", amount,
                        "operator", operator,
                        "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("payoutId", payoutId);
        response.put("previousStatus", currentStatus);
        response.put("status", "REISSUED");
        response.put("rewardType", rewardType);
        response.put("rankCode", rankCode);
        response.put("amount", amount);
        response.put("source", "sku".equals(rewardType)
                ? "nx_v_rank_reward_payout + nx_user_sku_entitlement + nx_v_rank_reward_fulfillment"
                : "nx_v_rank_reward_payout + nx_commission_event (reissue)");
        return ApiResult.ok(response);
    }

    /**
     * 端点 6:F1-MD4 撤销(红冲反向)。
     *
     * <p>流程:① requireCommand ② 找原 payout(by payout_id,不存在 → PAYOUT_NOT_FOUND)
     * ③ 仅 GRANTED/REISSUED/PENDING_GRANT 允许撤销(REVERSED 已撤销 → 拒)④ UPDATE payout status=REVERSED + reversed_at + operator + reason
     * ⑤ 资金类 D4 红冲:UPDATE nx_commission_event.status='REVERSED'(对应 commission_event_id)
     *   + ledgerPostingFacade.postLedgerEntry(OUT/SUCCESS 反向冲正,对齐 postCommissionLedgerIfStatusChanged 范式)
     * ⑥ audit F_TEAM_REWARD_REVERSED
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> reverseRewardPayout(String payoutId,
                                                              String idempotencyKey,
                                                              VRankRewardPayoutActionRequest request) {
        if (!StringUtils.hasText(payoutId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PAYOUT_ID_REQUIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey,
                request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        Map<String, Object> original = commissionRepository.findRewardPayoutByPayoutId(payoutId.trim());
        if (original == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PAYOUT_NOT_FOUND");
        }
        String currentStatus = String.valueOf(original.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        // 状态机:仅 GRANTED/REISSUED/PENDING_GRANT 允许 → REVERSED;REVERSED 已终态
        if (!Set.of("GRANTED", "REISSUED", "PENDING_GRANT").contains(currentStatus)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "PAYOUT_REVERSE_STATE_INVALID: current=" + currentStatus);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("F", "vrank_reward_payout", payoutId.trim()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String rewardType = String.valueOf(original.getOrDefault("rewardType", "")).toLowerCase(Locale.ROOT);
        Long userId = parseLongFromMap(original.get("userId"));
        Long commissionEventId = parseLongFromMap(original.get("commissionEventId"));
        BigDecimal amount = decimalValue(original.get("amount"), BigDecimal.ZERO);
        String rankCode = String.valueOf(original.getOrDefault("rankCode", ""));
        String operator = resolveOperator("MANUAL", request == null ? null : actor(request.operator()));
        String reason = request.reason().trim();
        Boolean usedVoucherClawback = request == null ? null : request.usedVoucherClawback();
        if (usedVoucherClawback != null && !"voucher".equals(rewardType)) {
            return ApiResult.fail(422, "F1_CLAWBACK_VOUCHER_ONLY");
        }

        // 资金类 D4 红冲:UPDATE nx_commission_event.status='REVERSED' + ledgerPostingFacade 反向 OUT 条目
        // 权益类(voucher/sku/custom)无 commission_event_id,跳过 D4
        if (("usdt".equals(rewardType) || "uvt".equals(rewardType)) && commissionEventId != null) {
            int reversed = commissionRepository.reverseCommissionEvent(commissionEventId);
            if (reversed != 1) {
                throw new IllegalStateException("PAYOUT_COMMISSION_REVERSE_CONFLICT");
            }
            ledgerPostingFacade.reverseCommissionFunds(commissionEventId);
        }

        if ("sku".equals(rewardType)) {
            skuFulfillmentService.reverseSkuReward(userId, rankCode, textValue(original, "skuId", ""),
                    currentStatus, operator, reason);
        }
        Map<String, Object> voucherClawbackResult = new LinkedHashMap<>();
        if ("voucher".equals(rewardType) && userId != null
                && StringUtils.hasText(textValue(original, "voucherId", ""))) {
            voucherClawbackResult = reverseVoucherReward(userId, rankCode, textValue(original, "voucherId", ""),
                    payoutId.trim(), usedVoucherClawback);
        }
        boolean updated = commissionRepository.updateRewardPayoutStatus(
                payoutId.trim(), "REVERSED", operator, "[REVERSE] " + reason);
        if (!updated) {
            throw new IllegalStateException("PAYOUT_UPDATE_FAILED");
        }
        Map<String, Object> reverseAudit = new LinkedHashMap<>();
        reverseAudit.put("payoutId", payoutId);
        reverseAudit.put("userId", userId);
        reverseAudit.put("rankCode", rankCode);
        reverseAudit.put("rewardType", rewardType);
        reverseAudit.put("amount", amount);
        reverseAudit.put("commissionEventId", commissionEventId == null ? "" : commissionEventId);
        reverseAudit.put("reason", reason);
        reverseAudit.put("usedVoucherClawback", usedVoucherClawback == null ? "" : usedVoucherClawback);
        reverseAudit.put("idempotencyKey", idempotencyKey.trim());
        reverseAudit.putAll(voucherClawbackResult);
        audit("F_TEAM_REWARD_REVERSED", "nx_v_rank_reward_payout:" + payoutId, operator, reverseAudit);
        eventOutboxService.publish(
                "VRANK_REWARD_PAYOUT",
                payoutId.trim(),
                "VRANK_REWARD_PAYOUT_REVERSED",
                Map.of(
                        "payoutId", payoutId.trim(),
                        "userId", userId == null ? "" : userId,
                        "rankCode", rankCode,
                        "rewardType", rewardType,
                        "amount", amount,
                        "operator", operator,
                        "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("payoutId", payoutId);
        response.put("previousStatus", currentStatus);
        response.put("status", "REVERSED");
        response.put("rewardType", rewardType);
        response.put("rankCode", rankCode);
        response.put("commissionEventId", commissionEventId == null ? "" : commissionEventId);
        response.put("amount", amount);
        response.put("source", "sku".equals(rewardType)
                ? "nx_v_rank_reward_payout + nx_user_sku_entitlement + nx_v_rank_reward_fulfillment"
                : "nx_v_rank_reward_payout + nx_commission_event (reverse)");
        response.putAll(voucherClawbackResult);
        return ApiResult.ok(response);
    }

    /** F1 券冲正按订单付款状态区分已结算抵扣和待付款占用。 */
    private Map<String, Object> reverseVoucherReward(Long userId, String rankCode, String voucherId, String payoutId,
                                                     Boolean usedVoucherClawback) {
        Map<String, Object> result = new LinkedHashMap<>();
        String sourcePrefix = userId + ":" + rankCode + ":voucher";
        Map<String, Object> grant = commissionRepository.lockLatestVrankVoucherGrant(userId, voucherId, sourcePrefix);
        if (grant == null || grant.isEmpty()) {
            result.put("voucherClawback", "NO_GRANT_RECORD");
            return result;
        }
        String grantId = String.valueOf(grant.getOrDefault("grantId", ""));
        String sourceId = String.valueOf(grant.getOrDefault("sourceId", ""));
        String status = String.valueOf(grant.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
        String paymentStatus = textValue(grant, "orderPaymentStatus", "");
        boolean paid = "PAID".equalsIgnoreCase(paymentStatus);
        boolean available = "AVAILABLE".equals(status);
        boolean used = "USED".equals(status);
        if (available || (used && StringUtils.hasText(paymentStatus) && !paid)) {
            if (commissionRepository.revokeVrankVoucherGrant(userId, voucherId, sourceId, status) != 1) {
                throw new BizException(409, "VRANK_VOUCHER_REVOKE_CONFLICT");
            }
            result.put("voucherClawback", available ? "AVAILABLE_REVOKED" : "ORDER_VOUCHER_REVOKED");
            if (used) result.put("clawbackSkippedReason", "ORDER_NOT_SETTLED");
            return result;
        }
        if (used) {
            if (usedVoucherClawback != null && !usedVoucherClawback) {
                result.put("voucherClawback", "SKIPPED_BY_OPERATOR");
                return result;
            }
            Object redeemedRaw = grant.get("redeemedAmountUsd");
            BigDecimal amountUsd = decimalValue(redeemedRaw, BigDecimal.ZERO);
            if (amountUsd.compareTo(BigDecimal.ZERO) <= 0) {
                result.put("voucherClawback", "SKIPPED");
                result.put("clawbackSkippedReason",
                        redeemedRaw == null ? "REDEEMED_AMOUNT_UNKNOWN" : "REDEEMED_AMOUNT_ZERO");
                return result;
            }
            if (!paid) {
                result.put("voucherClawback", "SKIPPED");
                result.put("clawbackSkippedReason", "ORDER_SETTLEMENT_UNKNOWN");
                return result;
            }
            BigDecimal lockedBalance = commissionRepository.lockVrankWalletUsdt(userId);
            if (lockedBalance == null) {
                throw new BizException(409, "VRANK_WALLET_NOT_FOUND");
            }
            if (commissionRepository.debitVrankWalletUsdt(userId, amountUsd) != 1) {
                throw new BizException(409, "VRANK_WALLET_DEBIT_CONFLICT");
            }
            BigDecimal balanceAfter = lockedBalance.subtract(amountUsd);
            String billId = "F1-VRANKREWARD-REVERSE-" + payoutId.trim()
                    + (StringUtils.hasText(grantId) ? "-" + grantId : "");
            ledgerPostingFacade.postLedgerEntryWithBalanceAfter(billId, userId,
                    "VRANK_REWARD_PAYOUT_REVERSED", "USDT", "OUT", amountUsd, balanceAfter, "SUCCESS",
                    "F1 V-Rank voucher clawback | rank=" + rankCode);
            result.put("voucherClawback", "CLAWED_BACK");
            result.put("clawbackAmountUsdt", amountUsd);
            result.put("balanceAfterUsdt", balanceAfter);
            result.put("clawbackBillId", billId);
            return result;
        }
        result.put("voucherClawback", "GRANT_STATUS_" + status);
        return result;
    }

    /** normalize payout row:字段补全 + status 大写。 */
    private Map<String, Object> normalizeRewardPayoutRow(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("payoutId", textValue(raw, "payoutId", ""));
        row.put("userId", raw.getOrDefault("userId", ""));
        row.put("rankCode", textValue(raw, "rankCode", ""));
        row.put("rewardType", textValue(raw, "rewardType", ""));
        row.put("amount", decimalValue(raw.get("amount"), BigDecimal.ZERO));
        row.put("voucherId", textValue(raw, "voucherId", ""));
        row.put("skuId", textValue(raw, "skuId", ""));
        row.put("customLabel", textValue(raw, "customLabel", ""));
        row.put("sponsorUserId", raw.getOrDefault("sponsorUserId", ""));
        row.put("status", textValue(raw, "status", "").toUpperCase(Locale.ROOT));
        row.put("commissionEventId", raw.getOrDefault("commissionEventId", ""));
        row.put("billId", textValue(raw, "billId", ""));
        row.put("triggerEventId", textValue(raw, "triggerEventId", ""));
        row.put("operator", textValue(raw, "operator", ""));
        row.put("reason", textValue(raw, "reason", ""));
        row.put("grantedAt", textValue(raw, "grantedAt", ""));
        row.put("reversedAt", textValue(raw, "reversedAt", ""));
        return row;
    }

    /** 从 Map 取 Long(null 安全)。 */
    private static Long parseLongFromMap(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        try {
            String text = String.valueOf(raw).trim();
            return text.isEmpty() ? null : Long.parseLong(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record VRankSeed(String v) {
    }

    private record F2PolicyParamSeed(
            String id,
            String name,
            String key,
            String defaultValue,
            String viewClass,
            String sub,
            boolean amplifies,
            boolean visualAmplify,
            String unit) {
    }

    @Override
    public String domain() {
        return "F";
    }

    @Override
    public ApiResult<Void> validateReplayPermission(AuditReplayCommand command) {
        return ambassadorMaterials.validateApprovalActor(command);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        String operator = ctx.operator();
        String reason = ctx.reason();
        String idem = ctx.idempotencyKey();
        switch (cmd.op()) {
            case "f_vrank_bootstrap" -> {
                return ApiResult.ok(rankBootstrap.initialize(p, ctx));
            }
            case "f_seven_layer_activation" -> {
                return ApiResult.ok(directPolicies.getObject().activation(idem,
                        ffdd.opsconsole.team.dto.SevenLayerActivationRequest.from(p),reason));
            }
            case "f_direct_referral_policy" -> {
                var params = new java.util.LinkedHashMap<String, Object>(p);
                params.put("reason", reason);
                var request = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                        .convertValue(params, ffdd.opsconsole.team.dto.DirectReferralPolicyRequest.class);
                return ApiResult.ok(directPolicies.getObject().publish(idem, request));
            }
            // f_config: polymorphic ACTIVE_KEYS,key 分发(directRoyaltyPct/binary-rate/pool-ratio 等数值政策)。
            // amplifies true: royalty/match/pool 放大佣金流出。
            case "f_config" -> {
                TeamCommissionConfigUpdateRequest req = new TeamCommissionConfigUpdateRequest(str(p, "key"), str(p, "value"), reason, operator);
                return updateConfig(idem, req);
            }
            // f_ui_config: polymorphic UI keys，按当前值与拟改值判定放大方向。
            case "f_ui_config" -> {
                String key = str(p, "key");
                TeamCommissionConfigUpdateRequest req = new TeamCommissionConfigUpdateRequest(
                        key, str(p, "value"), reason, operator,
                        parseLongFromMap(p.containsKey("expectedMonthlyQuota")
                                ? p.get("expectedMonthlyQuota") : p.get("expectedVersion")),
                        parseLongFromMap(p.get("expectedMaterialRevision")), null,
                        p.get("expectedValue") instanceof String expected ? expected : null);
                return updateUiConfig(idem, req, key);
            }
            case "f_config_batch" -> {
                Object rawChanges = p.get("changes");
                if (!(rawChanges instanceof List<?> changes) || changes.isEmpty() || changes.size() > 32) {
                    return ApiResult.fail(422, "F_CONFIG_BATCH_INVALID");
                }
                if (changes.stream().anyMatch(item -> item instanceof Map<?, ?> row
                        && row.get("key") instanceof String key && key.trim().startsWith("F.binary."))) {
                    // Settlement takes the automatic-switch row before any other F3 configuration row.
                    configFacade.activeValueForUpdate(BinarySettlementPolicyProvider.AUTO_SETTLE_KEY);
                }
                List<Map<String, Object>> applied = new ArrayList<>();
                for (Object item : changes) {
                    if (!(item instanceof Map<?, ?> raw)) {
                        throw new BizException(422, "F_CONFIG_BATCH_ITEM_INVALID");
                    }
                    String key = raw.get("key") == null ? "" : String.valueOf(raw.get("key")).trim();
                    String value = raw.get("value") == null ? "" : String.valueOf(raw.get("value")).trim();
                    TeamCommissionConfigUpdateRequest req =
                            new TeamCommissionConfigUpdateRequest(key, value, reason, operator, null, null, null,
                                    raw.get("expectedValue") instanceof String expected ? expected : null);
                    ApiResult<Map<String, Object>> result = updateConfigInternal(idem + ":" + applied.size(), req);
                    if (result.getCode() != 0) {
                        throw new BizException(result.getCode(), result.getMessage());
                    }
                    applied.add(Map.of("key", key, "value", value));
                }
                Map<String, Object> response = overview().getData();
                response.put("updatedBatch", applied);
                response.put("authoritativeReread", true);
                return ApiResult.ok(response);
            }
            // f_unilevel_rule: key 承载 layerNo + 字段(F.unilevel.L{n} usdtRate / F.unilevel.nex.L{n} nexPerUsd)。
            // 方向由服务器按当前值与拟改值同单位比较：费率调低=param，调高=fund。
            case "f_unilevel_bootstrap" -> {
                return ApiResult.ok(initializeUnilevelRules(p, ctx));
            }
            case "f_unilevel_rule" -> {
                String key = str(p, "key");
                TeamCommissionConfigUpdateRequest req = new TeamCommissionConfigUpdateRequest(key, str(p, "value"), reason, operator);
                return updateUnilevelRule(idem, req, key);
            }
            // f_commission_status: F5 动资金 → updateCommissionEventStatus → postCommissionLedgerIfStatusChanged → postLedgerEntry。
            // amplifies true(解锁放大可提余额)。A2ReplayContext 跳锁后执行完整 postLedgerEntry 资金路径,无 @T(自调用代理被绕过,靠 decide() 外层兜底)。
            case "f_commission_status" -> {
                String key = str(p, "key");
                TeamCommissionConfigUpdateRequest req = new TeamCommissionConfigUpdateRequest(
                        key, str(p, "value"), reason, operator, parseLongFromMap(p.get("expectedVersion")));
                String eventId = commissionStatusEventId(key).orElse("");
                return updateCommissionEventStatus(idem, req, key, eventId);
            }
            case "f5_commission_reverse" -> {
                return f5CommissionService.reverse(
                        str(p, "commissionId"), idem,
                        new F5CommissionReverseRequest(str(p, "refundRef"), reason, operator));
            }
            case "f5_commission_reissue" -> {
                return f5CommissionService.reissue(
                        idem, new F5CommissionReissueRequest(strList(p.get("commissionIds")), reason, operator));
            }
            case "f5_commission_suspension" -> {
                Long userId = parseLongFromMap(p.get("userId"));
                Boolean suspended = boolVal(p, "suspended");
                return f5CommissionService.suspend(userId, idem,
                        new F5CommissionSuspensionRequest(strList(p.get("kinds")), suspended, reason, operator));
            }
            case "f_vrank_override" -> {
                Long userId = parseLongFromMap(p.get("userId"));
                return overrideVRank(userId, idem, new VRankOverrideRequest(
                        str(p, "targetV"), str(p, "direction"), reason, operator));
            }
            case "f_reward_payout_action" -> {
                String payoutId = str(p, "payoutId");
                String action = str(p, "action");
                Object rawClawback = p.get("usedVoucherClawback");
                Boolean usedVoucherClawback = null;
                if (rawClawback != null) {
                    if (!(rawClawback instanceof Boolean clawback)) {
                        return ApiResult.fail(422, "F1_CLAWBACK_VALUE_INVALID");
                    }
                    usedVoucherClawback = clawback;
                }
                if ("reissue".equalsIgnoreCase(action) && usedVoucherClawback != null) {
                    return ApiResult.fail(422, "F1_CLAWBACK_REVERSE_ONLY");
                }
                VRankRewardPayoutActionRequest request =
                        new VRankRewardPayoutActionRequest(reason, operator, usedVoucherClawback);
                if ("reissue".equalsIgnoreCase(action)) {
                    return reissueRewardPayout(payoutId, idem, request);
                }
                if ("reverse".equalsIgnoreCase(action)) {
                    return reverseRewardPayout(payoutId, idem, request);
                }
                return ApiResult.fail(422, "F1_PAYOUT_ACTION_INVALID");
            }
            case "f4_pool_settle" -> {
                return ApiResult.ok(leadershipPoolService.settleApprovedCurrentWeekResult(operator, reason));
            }
            case "f4_leaderboard_period_payout" -> {
                if (!LeadershipPoolService.LEADERBOARD_PAYOUT_RULE.equals(str(p, "payoutRule"))) {
                    return ApiResult.fail(409, "F4_LEADERBOARD_PAYOUT_REVIEW_REQUIRED");
                }
                return ApiResult.ok(leadershipPoolService.settleApprovedLeaderboardResult(
                        str(p, "period"), str(p, "periodKey"), operator, reason));
            }
            default -> {
                return ApiResult.fail(422, "UNKNOWN_REPLAY_OP:" + cmd.op());
            }
        }
    }

    /** 从 replay params 取字符串,null 安全。 */
    private static String str(Map<String, Object> params, String key) {
        Object v = params.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static List<String> strList(Object raw) {
        if (!(raw instanceof List<?> values)) return List.of();
        return values.stream().map(value -> value == null ? "" : String.valueOf(value).trim()).toList();
    }

    /** 从 replay params 取 Boolean,null 安全。 */
    private static Boolean boolVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

}
