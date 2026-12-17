package ffdd.opsconsole.risk.application;


import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.risk.domain.RiskArbitrageParamView;
import ffdd.opsconsole.risk.domain.RiskArbitrageRowView;
import ffdd.opsconsole.risk.domain.RiskArbitrageStatView;
import ffdd.opsconsole.risk.domain.RiskArbitrageViewGroup;
import ffdd.opsconsole.risk.domain.RiskCaseView;
import ffdd.opsconsole.risk.domain.RiskOpsRepository;
import ffdd.opsconsole.risk.domain.RiskRouteCountView;
import ffdd.opsconsole.risk.domain.RiskRuleDimensionView;
import ffdd.opsconsole.risk.domain.RiskRuleHitView;
import ffdd.opsconsole.risk.domain.RiskRuleView;
import ffdd.opsconsole.risk.domain.RiskScoreConfigView;
import ffdd.opsconsole.risk.domain.RiskScoreDimensionView;
import ffdd.opsconsole.risk.domain.RiskScoreDistributionView;
import ffdd.opsconsole.risk.domain.RiskScoreOverrideView;
import ffdd.opsconsole.risk.domain.RiskScoreModelView;
import ffdd.opsconsole.risk.domain.RiskScoreRawInput;
import ffdd.opsconsole.risk.domain.RiskScoreUserSearchView;
import ffdd.opsconsole.risk.domain.RiskScoreUserView;
import ffdd.opsconsole.risk.domain.RiskScoringAccountsView;
import ffdd.opsconsole.risk.domain.RiskScoringSourceCatalog;
import ffdd.opsconsole.risk.domain.RiskWithdrawCandidateView;
import ffdd.opsconsole.risk.dto.RiskArbitrageActionRequest;
import ffdd.opsconsole.risk.dto.RiskArbitrageParamUpdateRequest;
import ffdd.opsconsole.risk.dto.RiskCaseQueryRequest;
import ffdd.opsconsole.risk.dto.RiskClusterStatusRequest;
import ffdd.opsconsole.risk.dto.RiskClusterReviewRequest;
import ffdd.opsconsole.risk.dto.RiskDecisionRequest;
import ffdd.opsconsole.risk.dto.RiskIpWhitelistRequest;
import ffdd.opsconsole.risk.dto.RiskParamUpdateRequest;
import ffdd.opsconsole.risk.dto.RiskRuleConditionRequest;
import ffdd.opsconsole.risk.dto.RiskRuleCreateRequest;
import ffdd.opsconsole.risk.dto.RiskRuleDryRunRequest;
import ffdd.opsconsole.risk.dto.RiskRuleHitQueryRequest;
import ffdd.opsconsole.risk.dto.RiskRuleOverviewQueryRequest;
import ffdd.opsconsole.risk.dto.RiskRuleStatusRequest;
import ffdd.opsconsole.risk.dto.RiskScoreCommandRequest;
import ffdd.opsconsole.risk.dto.RiskScoreBatchCommandRequest;
import ffdd.opsconsole.risk.dto.RiskScoreOverrideRequest;
import ffdd.opsconsole.risk.dto.RiskScoringModelDraftRequest;
import ffdd.opsconsole.risk.dto.RiskScoringModelPublishRequest;
import ffdd.opsconsole.risk.dto.RiskScoringModelRestoreRequest;
import ffdd.opsconsole.risk.dto.RiskScoringOverviewQueryRequest;
import ffdd.opsconsole.risk.dto.RiskScoringBandRequest;
import ffdd.opsconsole.risk.dto.RiskScoringEscalateRequest;
import ffdd.opsconsole.risk.dto.RiskScoringSourceRequest;
import ffdd.opsconsole.risk.dto.RiskScoringWeightsRequest;
import ffdd.opsconsole.risk.dto.RiskSignalRequest;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.user.facade.UserAccountControlFacade;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.core.context.SecurityContextHolder;

@ApplicationService
@RequiredArgsConstructor
public class OpsRiskService implements ffdd.opsconsole.platform.domain.AuditReplayable {
    public static final String K4_SCORE_NOT_YET_SCORED = "K4_SCORE_NOT_YET_SCORED";

    private static final Set<String> FINAL_DECISIONS = Set.of("ALLOW", "BLOCK", "REJECT", "DENY");
    private static final Set<String> MANUAL_DECISIONS = Set.of("ALLOW", "BLOCK", "HOLD");
    private static final Set<String> SEVERITIES = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> RULE_ACTIONS = Set.of("pass", "delay", "freeze", "manual");
    private static final Set<String> K3_CONFIGURABLE_ACTIONS = Set.of("delay", "freeze", "manual");
    private static final Set<String> RULE_STATES = Set.of("draft", "active", "paused", "archived");
    private static final Map<String, Set<String>> K3_RULE_TRANSITIONS = Map.of(
            "draft", Set.of("active"),
            "active", Set.of("paused"),
            "paused", Set.of("active", "archived"),
            "archived", Set.of());
    private static final Map<String, Integer> K3_ACTION_SEVERITY = Map.of(
            "pass", 0, "delay", 1, "manual", 2, "freeze", 3);
    private static final Set<String> CLUSTER_STATES = Set.of("detected", "flagged", "frozen", "released", "cleared");
    private static final Set<String> CLUSTER_LAYERS = Set.of("ip", "device", "payment");
    private static final Set<String> K1_CLUSTER_SORTS = Set.of("strength_desc", "account_desc");
    private static final Map<String, int[]> K1_INTEGER_PARAMS = Map.of(
            "maxSignupPerIp24h", new int[]{1, 50},
            "maxAccountsPerDevice", new int[]{1, 5},
            "maxAccountsPerPaymentInstrument", new int[]{1, 5});
    private static final Set<String> K1_DECIMAL_PARAMS = Set.of("clusterFreezeSuggestThreshold");
    private static final Map<String, Set<String>> K1_CLUSTER_TRANSITIONS = Map.of(
            "detected", Set.of("flagged", "cleared"),
            "flagged", Set.of("frozen", "released"),
            "frozen", Set.of("released"),
            "released", Set.of(),
            "cleared", Set.of());
    private static final Map<String, String> K1_STATUS_AUTHORITIES = Map.of(
            "flagged", "risk_k1_cluster_flag",
            "frozen", "risk_k1_cluster_freeze",
            "released", "risk_k1_cluster_release",
            "cleared", "risk_k1_cluster_cleared");
    private static final List<String> K4_DIMENSION_KEYS = List.of(
            "multiAccount", "arbitrage", "withdrawVelocity", "accountAge", "anomalyBehavior");
    private static final Pattern K2_TRIAL_THRESHOLD = Pattern.compile("^(>=|>)\\s*(\\d+)\\s*次\\s*/\\s*(\\d+)\\s*天$");
    private static final Pattern K2_WELCOME_GIFT_THRESHOLD = Pattern.compile("^(>=|>)\\s*(\\d+)\\s*笔\\s*/\\s*(实体|账户簇|手机号|设备)$");
    private static final Pattern K2_LEADERBOARD_THRESHOLD = Pattern.compile("^(>=|>)\\s*(\\d+)\\s*x\\s*(基线|上周期|7日均值|同层级均值)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern K2_LEADERBOARD_DISPLAY_CELL = Pattern.compile("^(\\d+(?:\\.\\d+)?)x 基线$");
    private static final Pattern K3_AMOUNT_RULE = Pattern.compile("^单笔\\s*(>=|>)\\s*\\$?([\\d,]+)$");
    private static final Pattern K3_VELOCITY_RULE = Pattern.compile("^24h\\s*(>=|>)\\s*(\\d+)\\s*笔\\s*或\\s*(>=|>)\\s*\\$?([\\d,]+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern K3_NEW_ACCOUNT_RULE = Pattern.compile("^注册\\s*(<|<=)\\s*(\\d+)\\s*天$");
    private static final Map<String, String> OTP_CANONICAL_CONFIG_KEYS = Map.of(
            "otpGate.resendSeconds", "auth.risk.otp_send_cooldown_seconds",
            "otpGate.dayLimit", "auth.risk.otp_send_day_limit",
            "otpGate.otpTtlSeconds", "auth.risk.otp_ttl_minutes",
            "otpGate.maxVerifyAttempts", "auth.risk.otp_max_verify_attempts",
            "captchaGate.alwaysScenes", "auth.risk.captcha_always_scenes",
            "captchaGate.afterSends", "auth.risk.captcha_after_sends");
    private static final Set<String> RETIRED_K2_PARAM_KEYS = Set.of(
            "rewardRisk.lockMode", "rewardRisk.usdtAmount", "rewardRisk.nexAmount");
    private static final Map<String, K2ActionSpec> K2_ACTIONS = Map.of(
            "mark", new K2ActionSpec("flag", "account_flagged", "K2_ARBITRAGE_MARKED", "risk_k2_row_flag"),
            "block-gift", new K2ActionSpec("blockgift", "gift_blocked", "K2_WELCOME_GIFT_BLOCKED", "risk_k2_row_blockgift"),
            "board-flag", new K2ActionSpec("boardflag", "leaderboard_flagged", "K2_LEADERBOARD_FLAGGED", "risk_k2_row_boardflag"),
            "freeze-cluster", new K2ActionSpec("freeze", "cluster_frozen", "K2_CLUSTER_FREEZE_LINKED", "risk_k2_row_freeze"));
    private static final Map<String, DimensionMeta> K3_DIMENSION_META = Map.ofEntries(
            Map.entry("largeAmountUsdt", new DimensionMeta("largeAmountUsdt", "金额", "由 nx_admin_risk_withdraw_rule 配置", "card", 0)),
            Map.entry("amount", new DimensionMeta("largeAmountUsdt", "金额", "由 nx_admin_risk_withdraw_rule 配置", "card", 0)),
            Map.entry("金额", new DimensionMeta("largeAmountUsdt", "金额", "由 nx_admin_risk_withdraw_rule 配置", "card", 0)),
            Map.entry("velocity24h", new DimensionMeta("velocity24h", "速度", "由 nx_admin_risk_withdraw_rule 配置", "wave", 1)),
            Map.entry("velocity", new DimensionMeta("velocity24h", "速度", "由 nx_admin_risk_withdraw_rule 配置", "wave", 1)),
            Map.entry("速度", new DimensionMeta("velocity24h", "速度", "由 nx_admin_risk_withdraw_rule 配置", "wave", 1)),
            Map.entry("newAccountProtectDays", new DimensionMeta("newAccountProtectDays", "新账户", "由 nx_admin_risk_withdraw_rule 配置", "user", 2)),
            Map.entry("accountAge", new DimensionMeta("newAccountProtectDays", "新账户", "由 nx_admin_risk_withdraw_rule 配置", "user", 2)),
            Map.entry("新账户", new DimensionMeta("newAccountProtectDays", "新账户", "由 nx_admin_risk_withdraw_rule 配置", "user", 2)),
            Map.entry("addressReputationSource", new DimensionMeta("addressReputationSource", "地址信誉", "由 nx_admin_risk_withdraw_rule 配置", "shield", 3)),
            Map.entry("addressReputation", new DimensionMeta("addressReputationSource", "地址信誉", "由 nx_admin_risk_withdraw_rule 配置", "shield", 3)),
            Map.entry("地址信誉", new DimensionMeta("addressReputationSource", "地址信誉", "由 nx_admin_risk_withdraw_rule 配置", "shield", 3)));

    private final RiskOpsRepository riskRepository;
    private final ffdd.opsconsole.risk.mapper.RiskOpsMapper riskMapper;
    private final PlatformConfigFacade configFacade;
    private final AuditLogService auditLogService;
    private final ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper;
    private final AdminIdempotencyService idempotencyService;
    private final SuperAdminAuthorization superAdminAuthorization;
    private final UserAccountControlFacade userAccountControlFacade;
    private final EventOutboxService eventOutboxService;
    private final TreasuryCoverageFacade coverageFacade;
    private final ChainAddressReputationGateway chainAddressReputationGateway;
    private final RiskReleaseParamsService riskReleaseParamsService;
    private final K4RiskScorer k4RiskScorer = new K4RiskScorer();
    private final K3WithdrawalRuleEvaluator k3WithdrawalRuleEvaluator = new K3WithdrawalRuleEvaluator();

    public ApiResult<Map<String, Object>> overview() {
        Map<String, Object> response = new LinkedHashMap<>(riskRepository.overview());
        response.put("domain", "K");
        response.put("capabilities", List.of("RiskCase", "FraudSignal", "DeviceFingerprint", "DecisionEvidence", "WithdrawRule", "ArbitrageSignal", "RiskScoringModel"));
        response.put("decisionStates", List.of("REVIEWING", "FINALIZED"));
        response.put("redlines", List.of("finalized cases cannot be re-decided", "manual decisions require reason and A2 audit"));
        response.put("sources", List.of("nx_risk_decision", "nx_risk_signal", "nx_admin_risk_withdraw_rule", "nx_admin_risk_score_dimension"));
        return ApiResult.ok(response);
    }

    public ApiResult<PageResult<RiskCaseView>> cases(RiskCaseQueryRequest request) {
        return ApiResult.ok(riskRepository.pageCases(request));
    }

    public ApiResult<RiskCaseView> detail(String caseNo) {
        if (!StringUtils.hasText(caseNo)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RISK_CASE_NO_REQUIRED");
        }
        return riskRepository.findByCaseNo(caseNo.trim())
                .map(ApiResult::ok)
                .orElseGet(() -> ApiResult.fail(404, "RISK_CASE_NOT_FOUND"));
    }

    public ApiResult<RiskCaseView> decide(String caseNo, String idempotencyKey, RiskDecisionRequest request) {
        ApiResult<RiskCaseView> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!StringUtils.hasText(caseNo)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RISK_CASE_NO_REQUIRED");
        }
        RiskCaseView before = riskRepository.findByCaseNo(caseNo.trim()).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "RISK_CASE_NOT_FOUND");
        }
        if (isFinal(before)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        String decision = normalizeDecision(request.decision());
        riskRepository.updateDecision(caseNo.trim(), decision, request.reason().trim(), operator(request.operator()));
        RiskCaseView updated = riskRepository.findByCaseNo(caseNo.trim())
                .orElse(null);
        if (updated == null) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "RISK_CASE_RELOAD_FAILED");
        }
        audit("K_RISK_CASE_DECIDED", "RISK_CASE", before.caseNo(), before.userId(), operator(request.operator()), Map.of(
                "fromDecision", before.decision(),
                "toDecision", decision,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
    }

    public ApiResult<Map<String, Object>> recordSignal(String idempotencyKey, RiskSignalRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request.userId() == null || request.userId() <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        String signalType = requireText(request.signalType(), "SIGNAL_TYPE_REQUIRED").toUpperCase(Locale.ROOT);
        String severity = normalizeSeverity(request.severity());
        String signalNo = "SIG-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);
        String evidence = sanitizeEvidence(request.evidence());
        riskRepository.recordSignal(signalNo, request.userId(), signalType, severity, evidence, operator(request.operator()));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("signalNo", signalNo);
        response.put("userId", request.userId());
        response.put("signalType", signalType);
        response.put("severity", severity);
        response.put("status", "RECORDED");
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("signalType", signalType);
        auditDetail.put("severity", severity);
        auditDetail.put("reason", request.reason().trim());
        auditDetail.put("idempotencyKey", idempotencyKey.trim());
        audit("K_RISK_SIGNAL_RECORDED", "RISK_SIGNAL", signalNo, request.userId(), operator(request.operator()), auditDetail);
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> multiAccountOverview(Integer clusterPageNum, Integer clusterPageSize, String clusterLayer,
                                                               Integer whitelistPageNum, Integer whitelistPageSize) {
        return multiAccountOverview(clusterPageNum, clusterPageSize, clusterLayer, null, "strength_desc",
                whitelistPageNum, whitelistPageSize);
    }

    public ApiResult<Map<String, Object>> multiAccountOverview(
            Integer clusterPageNum, Integer clusterPageSize, String clusterLayer,
            String clusterStatus, String clusterSort,
            Integer whitelistPageNum, Integer whitelistPageSize) {
        String normalizedStatus = trimmed(clusterStatus).toLowerCase(Locale.ROOT);
        String normalizedSort = trimmed(clusterSort).toLowerCase(Locale.ROOT);
        String normalizedLayer = normalizeClusterLayer(clusterLayer);
        if (StringUtils.hasText(clusterLayer) && normalizedLayer == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_LAYER_FILTER_INVALID");
        }
        if (StringUtils.hasText(clusterStatus) && !CLUSTER_STATES.contains(normalizedStatus)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_STATUS_FILTER_INVALID");
        }
        if (!StringUtils.hasText(normalizedSort)) normalizedSort = "strength_desc";
        if (!K1_CLUSTER_SORTS.contains(normalizedSort)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_SORT_INVALID");
        }
        Map<String, Object> response = new LinkedHashMap<>(riskRepository.multiAccountOverview(
                normalizePageNum(clusterPageNum),
                normalizeLimit(clusterPageSize, 5, 50),
                normalizedLayer,
                StringUtils.hasText(normalizedStatus) ? normalizedStatus : null,
                normalizedSort,
                normalizePageNum(whitelistPageNum),
                normalizeLimit(whitelistPageSize, 5, 50)));
        response.put("serverCanonical", true);
        response.put("domain", "K1");
        response.put("sources", List.of(
                "nx_user_registration_otp:consumed_client_ip",
                "nx_risk_decision:device_fingerprint",
                "nx_wallet_bank_card:card_token",
                "nx_referral_reward_settlement:welcome_gift",
                "nx_user_wallet:cumulative_deposit_usdt",
                "nx_wallet_ledger:deposit_fallback",
                "nx_admin_risk_multi_account_cluster",
                "nx_admin_risk_ip_whitelist",
                "nx_admin_risk_param:k1"));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateMultiAccountParam(String key, String idempotencyKey, RiskParamUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireK1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedKey = trimmed(key);
        String value = normalizeK1Param(normalizedKey, request.value());
        if (!StringUtils.hasText(value)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_PARAM_VALUE_INVALID");
        }
        String actor = authenticatedOperator();
        String normalizedValue = value;
        return idempotentK1("K1_PARAM:" + normalizedKey, idempotencyKey,
                requestHash(normalizedKey, normalizedValue, request.reason()), () -> {
                    String beforeValue = riskRepository.multiAccountParamValue(normalizedKey)
                            .orElseThrow(() -> new IllegalStateException("K1_PARAM_NOT_FOUND"));
                    if (K1_INTEGER_PARAMS.containsKey(normalizedKey)) {
                        String beforeLimit = normalizeK1Param(normalizedKey, beforeValue);
                        if (beforeLimit == null || !beforeValue.equals(beforeValue.trim())
                                || Integer.parseInt(normalizedValue) > Integer.parseInt(beforeLimit)) {
                            riskReleaseParamsService.requireCoverageForAmplifyingRelease();
                        }
                    }
                    Map<String, Object> updated = riskRepository.updateMultiAccountParam(normalizedKey, normalizedValue);
                    String afterValue = riskRepository.multiAccountParamValue(normalizedKey)
                            .orElseThrow(() -> new IllegalStateException("K1_PARAM_WRITE_NOT_VISIBLE"));
                    auditRequired("K1_MULTI_ACCOUNT_PARAM_CHANGED", "RISK_MULTI_ACCOUNT_PARAM", normalizedKey, actor, Map.of(
                            "key", normalizedKey,
                            "value", normalizedValue,
                            "before", k1ParamSnapshot(normalizedKey, beforeValue),
                            "after", k1ParamSnapshot(normalizedKey, afterValue),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(updated);
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateMultiAccountClusterStatus(String clusterId, String idempotencyKey, RiskClusterStatusRequest request) {
        ApiResult<Map<String, Object>> approvalGuard = delegatedDirectExecutionGuard(
                "k1_cluster_status", "RISK_MULTI_ACCOUNT_CLUSTER", clusterId);
        if (approvalGuard != null) {
            return approvalGuard;
        }
        ApiResult<Map<String, Object>> guard = requireK1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedCluster = trimmed(clusterId);
        String status = trimmed(request.status()).toLowerCase(Locale.ROOT);
        if (!StringUtils.hasText(normalizedCluster) || !CLUSTER_STATES.contains(status)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_STATUS_INVALID");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_EXPECTED_VERSION_REQUIRED");
        }
        ApiResult<Map<String, Object>> permissionGuard = requireK1StatusAuthority(status);
        if (permissionGuard != null) {
            return permissionGuard;
        }
        String actor = authenticatedOperator();
        return idempotentK1("K1_CLUSTER_STATUS:" + normalizedCluster, idempotencyKey,
                requestHash(normalizedCluster, status, String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "cluster", normalizedCluster) > 0) {
                        return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                    }
                    RiskOpsRepository.MultiAccountClusterState before = riskRepository.multiAccountClusterState(normalizedCluster).orElse(null);
                    if (before == null) {
                        return ApiResult.fail(404, "K1_CLUSTER_NOT_FOUND");
                    }
                    if (before.version() != request.expectedVersion()) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                    }
                    if (!K1_CLUSTER_TRANSITIONS.getOrDefault(before.status(), Set.of()).contains(status)) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
                    }
                    if ("released".equals(status) || "cleared".equals(status)) {
                        riskReleaseParamsService.requireCoverageForAmplifyingRelease();
                    }
                    if ("frozen".equals(status) || "released".equals(status)) {
                        userAccountControlFacade.lockUsersByUserNos(before.affectedUserIds());
                    }
                    if (!riskRepository.updateMultiAccountClusterStatus(
                            normalizedCluster, before.status(), request.expectedVersion(), status, request.reason().trim(), actor)) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                    }
                    int accountsFrozen = "frozen".equals(status)
                            ? userAccountControlFacade.freezeActiveUsersByUserNos(
                                    before.affectedUserIds(), request.reason().trim(), actor, normalizedCluster)
                            : 0;
                    int accountsRestored = "released".equals(status)
                            ? userAccountControlFacade.restoreUsersFrozenBySource(
                                    before.affectedUserIds(), request.reason().trim(), actor, normalizedCluster)
                            : 0;
                    auditRequired("K1_CLUSTER_STATUS_CHANGED", "RISK_MULTI_ACCOUNT_CLUSTER", normalizedCluster, actor, Map.of(
                            "clusterId", normalizedCluster,
                            "fromStatus", before.status(),
                            "status", status,
                            "accountsFrozen", accountsFrozen,
                            "accountsRestored", accountsRestored,
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return multiAccountOverview(1, 5, null, 1, 5);
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> upsertIpWhitelist(String idempotencyKey, RiskIpWhitelistRequest request) {
        ApiResult<Map<String, Object>> guard = requireK1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String cidr = normalizeIpv4Cidr(request.cidr());
        String note = trimmed(request.note());
        String expireText = trimmed(request.expireText());
        if (!StringUtils.hasText(cidr) || note.length() < 2 || note.length() > 200 || !futureDate(expireText)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_WHITELIST_INVALID");
        }
        String actor = authenticatedOperator();
        return idempotentK1("K1_WHITELIST_UPSERT:" + cidr, idempotencyKey,
                requestHash(cidr, note, expireText, request.reason()), () -> {
                    RiskOpsRepository.IpWhitelistState before = riskRepository.ipWhitelistState(cidr).orElse(null);
                    if (before == null || !before.active() || !futureDate(before.expireText())
                            || LocalDate.parse(expireText).isAfter(LocalDate.parse(before.expireText()))) {
                        riskReleaseParamsService.requireCoverageForAmplifyingRelease();
                    }
                    riskRepository.upsertIpWhitelist(cidr, note, actor, expireText);
                    RiskOpsRepository.IpWhitelistState after = riskRepository.ipWhitelistState(cidr)
                            .orElseThrow(() -> new IllegalStateException("K1_WHITELIST_WRITE_NOT_VISIBLE"));
                    auditRequired("K1_IP_WHITELIST_UPSERTED", "RISK_IP_WHITELIST", cidr, actor, Map.of(
                            "cidr", cidr,
                            "note", note,
                            "expireText", expireText,
                            "before", k1WhitelistSnapshot(cidr, before),
                            "after", k1WhitelistSnapshot(cidr, after),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return multiAccountOverview(1, 5, null, 1, 5);
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateMultiAccountClusterReviewNote(
            String clusterId, String idempotencyKey, RiskClusterReviewRequest request) {
        ApiResult<Map<String, Object>> guard = requireK1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        String normalizedCluster = trimmed(clusterId);
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_CLUSTER_EXPECTED_VERSION_REQUIRED");
        }
        ApiResult<Map<String, Object>> authorityGuard = requireK1Authority("risk_k1_write");
        if (authorityGuard != null) return authorityGuard;
        String actor = authenticatedOperator();
        return idempotentK1("K1_CLUSTER_REVIEW:" + normalizedCluster, idempotencyKey,
                requestHash(normalizedCluster, String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (lockMapper.countActiveByTarget("K", "cluster", normalizedCluster) > 0) {
                        return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                    }
                    RiskOpsRepository.MultiAccountClusterState before = riskRepository.multiAccountClusterState(normalizedCluster).orElse(null);
                    if (before == null) return ApiResult.fail(404, "K1_CLUSTER_NOT_FOUND");
                    if (before.version() != request.expectedVersion()) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                    }
                    if (!riskRepository.updateMultiAccountClusterReviewNote(
                            normalizedCluster, request.expectedVersion(), request.reason().trim(), actor)) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                    }
                    auditRequired("K1_CLUSTER_REVIEW_NOTED", "RISK_MULTI_ACCOUNT_CLUSTER", normalizedCluster, actor, Map.of(
                            "clusterId", normalizedCluster, "status", before.status(),
                            "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
                    return multiAccountOverview(1, 5, null, 1, 5);
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> disableIpWhitelist(String idempotencyKey, RiskIpWhitelistRequest request) {
        ApiResult<Map<String, Object>> guard = requireK1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String cidr = normalizeIpv4Cidr(request.cidr());
        if (!StringUtils.hasText(cidr)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K1_WHITELIST_CIDR_REQUIRED");
        }
        String actor = authenticatedOperator();
        return idempotentK1("K1_WHITELIST_DISABLE:" + cidr, idempotencyKey,
                requestHash(cidr, request.reason()), () -> {
                    RiskOpsRepository.IpWhitelistState before = riskRepository.ipWhitelistState(cidr).orElse(null);
                    if (!riskRepository.disableIpWhitelist(cidr, actor)) {
                        return ApiResult.fail(404, "K1_WHITELIST_NOT_FOUND");
                    }
                    RiskOpsRepository.IpWhitelistState after = riskRepository.ipWhitelistState(cidr)
                            .orElseThrow(() -> new IllegalStateException("K1_WHITELIST_DISABLE_NOT_VISIBLE"));
                    auditRequired("K1_IP_WHITELIST_DISABLED", "RISK_IP_WHITELIST", cidr, actor, Map.of(
                            "cidr", cidr,
                            "before", k1WhitelistSnapshot(cidr, before),
                            "after", k1WhitelistSnapshot(cidr, after),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return multiAccountOverview(1, 5, null, 1, 5);
                });
    }

    public ApiResult<Map<String, Object>> withdrawRuleOverview() {
        return withdrawRuleOverview(null);
    }

    public ApiResult<Map<String, Object>> withdrawRuleOverview(RiskRuleOverviewQueryRequest request) {
        String hitAction = request == null ? null : request.hitAction();
        if (!validRuleActionFilter(hitAction)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_ACTION_INVALID");
        }
        int rulePageNum = normalizePageNum(request == null ? null : request.rulePageNum());
        int rulePageSize = normalizeLimit(request == null ? null : request.rulePageSize(), 5, 50);
        int hitPageNum = normalizePageNum(request == null ? null : request.hitPageNum());
        int hitPageSize = normalizeLimit(request == null ? null : request.hitPageSize(), 10, 100);
        List<RiskRuleView> allRules = riskRepository.withdrawRules();
        PageResult<RiskRuleView> rules = riskRepository.pageWithdrawRules(rulePageNum, rulePageSize);
        List<RiskRouteCountView> routeCounts = riskRepository.withdrawRouteCounts();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("dimensions", dimensions(allRules.stream()
                .filter(rule -> "active".equalsIgnoreCase(rule.state()))
                .toList()));
        response.put("rules", rules);
        response.put("routeCounts", routeCounts);
        response.put("routeTotal", routeCounts.stream().mapToLong(r -> r.count() == null ? 0L : r.count()).sum());
        response.put("hits", riskRepository.pageWithdrawRuleHits(hitAction, hitPageNum, hitPageSize));
        response.put("stateMachine", List.of("draft", "active", "paused", "archived"));
        response.put("redlines", List.of("archived rules are terminal", "rule changes require reason and A2 audit", "rule relaxation triggers B1 coverage precheck"));
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        boolean coverageReliable = coverage != null && coverage.reliable()
                && coverage.coverageRatio() != null && coverage.redlinePct() != null
                && coverage.coverageRatio().signum() >= 0 && coverage.redlinePct().signum() > 0;
        Map<String, Object> coverageView = new LinkedHashMap<>();
        coverageView.put("coverageRatio", coverageReliable ? coverage.coverageRatio() : null);
        coverageView.put("redlinePct", coverageReliable ? coverage.redlinePct() : null);
        coverageView.put("reliable", coverageReliable);
        coverageView.put("redlineBreached", coverageReliable ? coverage.redlineBreached() : null);
        response.put("coverage", coverageView);
        return ApiResult.ok(response);
    }

    public ApiResult<PageResult<RiskRuleHitView>> withdrawRuleHits(RiskRuleHitQueryRequest request) {
        String action = request == null ? null : request.action();
        if (!validRuleActionFilter(action)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_ACTION_INVALID");
        }
        int pageNum = normalizePageNum(request == null ? null : request.pageNum());
        int pageSize = normalizeLimit(request == null ? null : request.pageSize(), normalizeLimit(request == null ? null : request.limit(), 20, 200), 200);
        return ApiResult.ok(riskRepository.pageWithdrawRuleHits(action, pageNum, pageSize));
    }

    @Transactional
    public ApiResult<RiskRuleView> createWithdrawRule(String idempotencyKey, RiskRuleCreateRequest request) {
        ApiResult<RiskRuleView> guard = requireK3Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_REQUIRED_FIELDS_MISSING");
        }
        String dimension = trimmed(request.dimension());
        String condition = trimmed(request.conditionText());
        if (!StringUtils.hasText(dimension) || !StringUtils.hasText(condition)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_REQUIRED_FIELDS_MISSING");
        }
        if (condition.length() > 1000) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_TOO_LONG");
        }
        condition = normalizeWithdrawRuleCondition(dimension, condition);
        if (!StringUtils.hasText(condition)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_INVALID");
        }
        String action = normalizeK3ConfigurableAction(request.action());
        if (action == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_ACTION_INVALID");
        }
        Integer priority = normalizeK3Priority(request.priority());
        if (priority == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_PRIORITY_INVALID");
        }
        ApiResult<RiskRuleView> permissionGuard = requireK3Authority("risk_k3_rule_create");
        if (permissionGuard != null) return permissionGuard;
        String ruleKey = dimension + ":" + condition;
        String normalizedCondition = condition;
        String actor = authenticatedK3Operator();
        return idempotentCommand("K3_RULE_CREATE", idempotencyKey,
                requestHash(dimension, normalizedCondition, action, String.valueOf(priority), request.reason()), () -> {
                    if (k3PriorityConflicts(null, dimension, priority)) {
                        return rejectK3Write("CREATE", ruleKey, actor,
                                OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_PRIORITY_CONFLICT",
                                request.reason(), idempotencyKey);
                    }
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "rule", ruleKey) > 0) {
                        return rejectK3Write("CREATE", ruleKey, actor, 409, "OBJECT_LOCKED_BY_A2",
                                request.reason(), idempotencyKey);
                    }
                    String ruleId = nextRuleId();
                    RiskRuleView created = riskRepository.createWithdrawRule(
                            ruleId, dimension, normalizedCondition, action, "draft", priority, actor);
                    auditRequired("K3_WITHDRAW_RULE_CREATED", "WITHDRAW_RULE", created.ruleId(), actor, Map.of(
                            "ruleId", created.ruleId(),
                            "dimension", created.dimension(),
                            "action", created.action(),
                            "priority", created.priority(),
                            "after", k3RuleSnapshot(created),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(created);
                });
    }

    @Transactional
    public ApiResult<RiskRuleView> updateWithdrawRuleState(String ruleId, String idempotencyKey, RiskRuleStatusRequest request) {
        ApiResult<RiskRuleView> guard = requireK3Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_REQUIRED_FIELDS_MISSING");
        }
        String normalized = trimmed(ruleId);
        if (!StringUtils.hasText(normalized)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_ID_REQUIRED");
        }
        String state = normalizeRuleState(request.state());
        if (state == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_STATE_INVALID");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_EXPECTED_VERSION_REQUIRED");
        }
        String requiredAuthority = "archived".equals(state) ? "risk_k3_rule_archive" : "risk_k3_rule_toggle";
        ApiResult<RiskRuleView> permissionGuard = requireK3Authority(requiredAuthority);
        if (permissionGuard != null) return permissionGuard;
        String actor = authenticatedK3Operator();
        return idempotentCommand("K3_RULE_STATE:" + normalized, idempotencyKey,
                requestHash(normalized, state, String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "rule", normalized) > 0) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor, 409, "OBJECT_LOCKED_BY_A2",
                                request.reason(), idempotencyKey);
                    }
                    RiskRuleView before = riskRepository.findWithdrawRule(normalized).orElse(null);
                    if (before == null) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor, 404, "RULE_NOT_FOUND",
                                request.reason(), idempotencyKey);
                    }
                    if (!request.expectedVersion().equals(before.version())) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor, 409, "K3_RULE_CONCURRENT_UPDATE",
                                request.reason(), idempotencyKey);
                    }
                    if ("active".equals(state) && "pass".equalsIgnoreCase(trimmed(before.action()))) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor, 422, "K3_LEGACY_PASS_ENABLE_FORBIDDEN",
                                request.reason(), idempotencyKey);
                    }
                    if (!K3_RULE_TRANSITIONS.getOrDefault(trimmed(before.state()).toLowerCase(Locale.ROOT), Set.of()).contains(state)) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor,
                                OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K3_RULE_TRANSITION_INVALID",
                                request.reason(), idempotencyKey);
                    }
                    if (k3RuleStateChangeRelaxes(before, state)) {
                        requireK3CoveragePrecheck("STATE_CHANGE", normalized, actor, request.reason(), idempotencyKey);
                    }
                    RiskRuleView updated = riskRepository.updateWithdrawRuleState(
                            normalized, request.expectedVersion(), state).orElse(null);
                    if (updated == null) {
                        return rejectK3Write("STATE_CHANGE", normalized, actor, 409, "K3_RULE_CONCURRENT_UPDATE",
                                request.reason(), idempotencyKey);
                    }
                    auditRequired("K3_WITHDRAW_RULE_STATE_CHANGED", "WITHDRAW_RULE", normalized, actor, Map.of(
                            "ruleId", normalized,
                            "before", k3RuleSnapshot(before),
                            "after", k3RuleSnapshot(updated),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(updated);
                });
    }

    @Transactional
    public ApiResult<RiskRuleView> updateWithdrawRuleCondition(String ruleId, String idempotencyKey, RiskRuleConditionRequest request) {
        ApiResult<RiskRuleView> guard = requireK3Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_REQUIRED");
        }
        String normalized = trimmed(ruleId);
        String condition = trimmed(request.conditionText());
        if (!StringUtils.hasText(normalized) || !StringUtils.hasText(condition)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_REQUIRED");
        }
        if (condition.length() > 1000) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_TOO_LONG");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_EXPECTED_VERSION_REQUIRED");
        }
        ApiResult<RiskRuleView> permissionGuard = requireK3Authority("risk_k3_write");
        if (permissionGuard != null) return permissionGuard;
        String actor = authenticatedK3Operator();
        RiskRuleView current = riskRepository.findWithdrawRule(normalized).orElse(null);
        if (current == null) {
            return rejectK3Write("CONFIG_CHANGE", normalized, actor, 404, "RULE_NOT_FOUND",
                    request.reason(), idempotencyKey);
        }
        condition = normalizeWithdrawRuleCondition(current.dimension(), condition);
        if (!StringUtils.hasText(condition)) {
            return rejectK3Write("CONFIG_CHANGE", normalized, actor,
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_CONDITION_INVALID",
                    request.reason(), idempotencyKey);
        }
        String action = request.action() == null ? current.action() : normalizeK3ConfigurableAction(request.action());
        Integer priority = request.priority() == null ? current.priority() : normalizeK3Priority(request.priority());
        if (action == null) {
            return rejectK3Write("CONFIG_CHANGE", normalized, actor,
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RULE_ACTION_INVALID",
                    request.reason(), idempotencyKey);
        }
        if (priority == null) {
            return rejectK3Write("CONFIG_CHANGE", normalized, actor,
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_PRIORITY_INVALID",
                    request.reason(), idempotencyKey);
        }
        String normalizedCondition = condition;
        return idempotentCommand("K3_RULE_CONFIG:" + normalized, idempotencyKey,
                requestHash(normalized, normalizedCondition, action, String.valueOf(priority),
                        String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "rule", normalized) > 0) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor, 409, "OBJECT_LOCKED_BY_A2",
                                request.reason(), idempotencyKey);
                    }
                    RiskRuleView before = riskRepository.findWithdrawRule(normalized).orElse(null);
                    if (before == null) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor, 404, "RULE_NOT_FOUND",
                                request.reason(), idempotencyKey);
                    }
                    if ("archived".equalsIgnoreCase(before.state())) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor,
                                OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K3_RULE_TRANSITION_INVALID",
                                request.reason(), idempotencyKey);
                    }
                    if (!request.expectedVersion().equals(before.version())) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor, 409, "K3_RULE_CONCURRENT_UPDATE",
                                request.reason(), idempotencyKey);
                    }
                    if (k3PriorityConflicts(normalized, before.dimension(), priority)) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor,
                                OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_RULE_PRIORITY_CONFLICT",
                                request.reason(), idempotencyKey);
                    }
                    if (k3RuleUpdateRelaxes(before, normalizedCondition, action)) {
                        requireK3CoveragePrecheck("CONFIG_CHANGE", normalized, actor, request.reason(), idempotencyKey);
                    }
                    RiskRuleView updated = riskRepository.updateWithdrawRuleConfiguration(
                            normalized, request.expectedVersion(), normalizedCondition, action, priority).orElse(null);
                    if (updated == null) {
                        return rejectK3Write("CONFIG_CHANGE", normalized, actor, 409, "K3_RULE_CONCURRENT_UPDATE",
                                request.reason(), idempotencyKey);
                    }
                    auditRequired("K3_WITHDRAW_RULE_CONDITION_CHANGED", "WITHDRAW_RULE", normalized, actor, Map.of(
                            "ruleId", normalized,
                            "before", k3RuleSnapshot(before),
                            "after", k3RuleSnapshot(updated),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(updated);
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> dryRunWithdrawRules(String idempotencyKey, RiskRuleDryRunRequest request) {
        ApiResult<Map<String, Object>> guard = requireK3Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        ApiResult<Map<String, Object>> permissionGuard = requireK3Authority("risk_k3_write");
        if (permissionGuard != null) return permissionGuard;
        String actor = authenticatedK3Operator();
        return idempotentCommand("K3_RULE_DRY_RUN", idempotencyKey,
                requestHash(request.reason()), () -> {
                    String batchNo = "K3-DRY-" + UUID.randomUUID().toString().replace("-", "")
                            .substring(0, 10).toUpperCase(Locale.ROOT);
                    List<RiskRuleView> activeRules = riskRepository.withdrawRules().stream()
                            .filter(rule -> "active".equalsIgnoreCase(trimmed(rule.state())))
                            .toList();
                    final boolean requiresThirdParty;
                    try {
                        requiresThirdParty = k3WithdrawalRuleEvaluator.requiresThirdParty(activeRules);
                    } catch (RuntimeException invalidRules) {
                        return ApiResult.fail(503, "K3_DRY_RUN_RULES_UNAVAILABLE");
                    }
                    List<RiskWithdrawCandidateView> candidates = activeRules.isEmpty()
                            ? List.of() : riskRepository.withdrawRuleCandidates(requiresThirdParty ? 50 : 200);
                    int hitCount = 0;
                    Map<String, Integer> hitCountsByRule = new LinkedHashMap<>();
                    Map<String, Integer> routeCountMap = new LinkedHashMap<>();
                    Map<String, String> primaryRuleIds = new LinkedHashMap<>();
                    Map<String, BigDecimal> thirdPartyScores = new LinkedHashMap<>();
                    long providerDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    for (RiskWithdrawCandidateView candidate : candidates) {
                        BigDecimal thirdPartyScore = null;
                        if (requiresThirdParty) {
                            if (System.nanoTime() >= providerDeadline) {
                                return ApiResult.fail(503, "K3_DRY_RUN_ADDRESS_REPUTATION_TIMEOUT");
                            }
                            String scoreKey = addressReputationCacheKey(
                                    candidate.chain(), candidate.targetAddress());
                            try {
                                thirdPartyScore = thirdPartyScores.get(scoreKey);
                                if (thirdPartyScore == null) {
                                    thirdPartyScore = chainAddressReputationGateway.score(
                                            candidate.chain(), candidate.targetAddress());
                                    thirdPartyScores.put(scoreKey, thirdPartyScore);
                                }
                            } catch (RuntimeException unavailable) {
                                return ApiResult.fail(503, "K3_DRY_RUN_ADDRESS_REPUTATION_UNAVAILABLE");
                            }
                        }
                        final ffdd.opsconsole.risk.facade.WithdrawalRiskDecision decision;
                        try {
                            decision = k3WithdrawalRuleEvaluator.evaluate(activeRules,
                                    new ffdd.opsconsole.risk.facade.WithdrawalRiskContext(
                                            null, candidate.withdrawalNo(), candidate.userNo(), candidate.amount(),
                                            candidate.withdrawalCount24h(), candidate.withdrawalSum24h(),
                                            candidate.accountAgeDays(), candidate.addressReputation(),
                                            candidate.chain(), candidate.targetAddress(), thirdPartyScore));
                        } catch (RuntimeException unavailable) {
                            return ApiResult.fail(503, "K3_DRY_RUN_ADDRESS_REPUTATION_UNAVAILABLE");
                        }
                        List<RiskRuleView> matches = decision.matchedRules();
                        hitCount += matches.size();
                        matches.forEach(rule -> hitCountsByRule.merge(rule.ruleId(), 1, Integer::sum));
                        routeCountMap.merge(decision.action(), 1, Integer::sum);
                        if (decision.primaryRuleId() != null) {
                            primaryRuleIds.put(candidate.withdrawalNo(), decision.primaryRuleId());
                        }
                    }
                    List<RiskRouteCountView> routeCounts = List.of(
                            k3DryRunRoute("pass", "通过", routeCountMap, "#22c55e"),
                            k3DryRunRoute("delay", "延迟", routeCountMap, "#f59e0b"),
                            k3DryRunRoute("manual", "人工审核", routeCountMap, "#3b82f6"),
                            k3DryRunRoute("freeze", "冻结", routeCountMap, "#ef4444"));
                    ZonedDateTime completedAtWithZone = ZonedDateTime.now();
                    LocalDateTime completedAt = completedAtWithZone.toLocalDateTime();
                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("batchNo", batchNo);
                    response.put("status", "COMPLETED");
                    response.put("sampleWindowDays", 30);
                    response.put("evaluatedWithdrawals", candidates.size());
                    response.put("activeRules", activeRules.size());
                    response.put("hitCount", hitCount);
                    response.put("hitCountsByRule", hitCountsByRule);
                    response.put("routeCounts", routeCounts);
                    response.put("primaryRuleIdsByWithdrawal", primaryRuleIds);
                    response.put("completedAt", completedAt);
                    response.put("completedAtZone", completedAtWithZone.getZone().getId());
                    response.put("completedAtOffset", completedAtWithZone.getOffset().getId());
                    auditRequired("K3_WITHDRAW_RULE_DRY_RUN_COMPLETED", "WITHDRAW_RULE_DRY_RUN", batchNo, actor, Map.of(
                            "batchNo", batchNo,
                            "evaluatedWithdrawals", candidates.size(),
                            "activeRules", activeRules.size(),
                            "hitCount", hitCount,
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(response);
                });
    }

    private boolean withdrawRuleMatches(RiskRuleView rule, RiskWithdrawCandidateView candidate) {
        String dimension = dimensionMeta(rule.dimension()).ruleKey();
        String condition = trimmed(rule.conditionText()).toLowerCase(Locale.ROOT);
        if ("largeAmountUsdt".equals(dimension)) {
            BigDecimal threshold = firstDecimal(condition);
            return threshold != null && candidate.amount() != null
                    && compareRuleValue(candidate.amount(), threshold, condition);
        }
        if ("velocity24h".equals(dimension)) {
            return withdrawVelocityRuleMatches(
                    condition, candidate.withdrawalCount24h(), candidate.withdrawalSum24h());
        }
        if ("newAccountProtectDays".equals(dimension)) {
            BigDecimal threshold = firstDecimal(condition);
            return threshold != null && candidate.accountAgeDays() != null
                    && compareRuleValue(BigDecimal.valueOf(candidate.accountAgeDays()), threshold, condition);
        }
        if ("addressReputationSource".equals(dimension)) {
            String reputation = trimmed(candidate.addressReputation()).toLowerCase(Locale.ROOT);
            return Set.of("low", "blacklist", "blacklisted").contains(reputation);
        }
        return false;
    }

    private boolean withdrawVelocityRuleMatches(String condition, Integer count24h, BigDecimal withdrawalSum24h) {
        Matcher matcher = K3_VELOCITY_RULE.matcher(trimmed(condition).replace(",", ""));
        if (matcher.matches()) {
            boolean countMatched = count24h != null
                    && compareRuleValue(BigDecimal.valueOf(count24h), new BigDecimal(matcher.group(2)), matcher.group(1));
            boolean amountMatched = withdrawalSum24h != null
                    && compareRuleValue(withdrawalSum24h, new BigDecimal(matcher.group(4)), matcher.group(3));
            return countMatched || amountMatched;
        }
        BigDecimal threshold = firstDecimal(condition);
        return threshold != null && count24h != null
                && compareRuleValue(BigDecimal.valueOf(count24h), threshold, condition);
    }

    private Comparator<RiskRuleView> k3RuleStrengthComparator() {
        return Comparator
                .comparingInt((RiskRuleView rule) -> K3_ACTION_SEVERITY.getOrDefault(rule.action(), 0))
                .thenComparingInt(rule -> rule.priority() == null ? 0 : rule.priority())
                .thenComparing(RiskRuleView::ruleId);
    }

    private RiskRouteCountView k3DryRunRoute(
            String routeKey, String label, Map<String, Integer> routeCounts, String color) {
        return new RiskRouteCountView(routeKey, label, routeCounts.getOrDefault(routeKey, 0).longValue(), color);
    }

    private BigDecimal firstDecimal(String value) {
        Matcher matcher = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(trimmed(value).replace(",", ""));
        return matcher.find() ? new BigDecimal(matcher.group(1)) : null;
    }

    private boolean compareRuleValue(BigDecimal actual, BigDecimal threshold, String condition) {
        String text = trimmed(condition);
        if (text.contains("<=" ) || text.contains("≤")) {
            return actual.compareTo(threshold) <= 0;
        }
        if (text.contains("<")) {
            return actual.compareTo(threshold) < 0;
        }
        if (text.contains(">=") || text.contains("≥")) {
            return actual.compareTo(threshold) >= 0;
        }
        if (text.contains(">")) return actual.compareTo(threshold) > 0;
        return actual.compareTo(threshold) >= 0;
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> arbitrageOverview() {
        List<RiskArbitrageParamView> currentParams = riskRepository.arbitrageParams();
        int[] trialBoundary = trialCycleBoundary(currentParams);
        List<RiskArbitrageRowView> rows = withK2StructuredFacts(riskRepository.arbitrageRows());
        Map<String, List<RiskArbitrageRowView>> byView = rows.stream()
                .map(row -> {
                    if ("gift".equals(row.viewKey()) && row.cells().size() >= 3) {
                        List<String> cells = new ArrayList<>(row.cells());
                        String legacy = cells.get(2);
                        if (legacy != null && legacy.endsWith(" / 0 已拦")) {
                            Object settled = row.structured().get("settledCount");
                            Object blocked = row.structured().get("blockedCount");
                            String settledText = settled instanceof Number
                                    ? ((Number) settled).intValue() + " 已发"
                                    : legacy.substring(0, legacy.length() - " / 0 已拦".length());
                            String blockedText = blocked instanceof Number
                                    ? ((Number) blocked).intValue() + " 已拦"
                                    : "已拦无可核数据";
                            cells.set(2, settledText + " / " + blockedText);
                            return new RiskArbitrageRowView(row.rowId(), row.viewKey(), row.clusterId(), cells,
                                    row.level(), row.actions(), row.disposition(), row.version(), row.clusterStatus(),
                                    row.clusterVersion(), row.structured());
                        }
                    }
                    if (!"board".equals(row.viewKey()) || row.cells().size() < 3) return row;
                    Matcher multiplier = K2_LEADERBOARD_DISPLAY_CELL.matcher(row.cells().get(2));
                    if (!multiplier.matches()) return row;
                    List<String> cells = new ArrayList<>(row.cells());
                    cells.set(2, multiplier.group(1) + " 倍");
                    return new RiskArbitrageRowView(
                            row.rowId(), row.viewKey(), row.clusterId(), cells, row.level(), row.actions(),
                            row.disposition(), row.version(), row.clusterStatus(), row.clusterVersion(),
                            row.structured());
                })
                .collect(Collectors.groupingBy(RiskArbitrageRowView::viewKey, LinkedHashMap::new, Collectors.toList()));
        List<RiskArbitrageViewGroup> views = k2Views(trialBoundary[1]).stream()
                .map(spec -> new RiskArbitrageViewGroup(
                        spec.key(),
                        spec.label(),
                        spec.sub(),
                        spec.head(),
                        spec.note(),
                        byView.getOrDefault(spec.key(), List.of())))
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        List<RiskArbitrageParamView> params = currentParams.stream()
                .filter(param -> !"minHoldingMonths".equals(param.key()))
                .filter(param -> !RETIRED_K2_PARAM_KEYS.contains(param.key()))
                .map(this::withCanonicalOtpValue)
                .map(param -> "leaderboardVelocityMultiplier".equals(param.key())
                        ? new RiskArbitrageParamView(param.key(), param.name(), param.value(),
                                "奖励增长超过比较样本中位数的设定倍数时，产生刷榜风险信号。", param.note(), param.version())
                        : param)
                .toList();
        response.put("serverCanonical", true);
        response.put("domain", "K2");
        response.put("stats", canonicalK2Stats(rows));
        response.put("riskLevelScale", Map.of("min", 0, "max", 5,
                "trial", "按试用循环次数计，最低 2，最高 5",
                "gift", "已结算新人礼不超过 2 笔为 3 级、3 笔为 4 级、4 笔及以上为 5 级（以实际入桶为前提）",
                "board", "超过比较基线 10 倍为 4 级，其他入桶记录为 3 级",
                "meaning", "不同监测场景独立计级，等级不是处置动作"));
        response.put("params", params);
        response.put("welcomeGiftScopeSupported", Map.of(
                "实体", true, "账户簇", true, "手机号", false, "设备", false));
        Map<String, Object> paramScopeStatus = new LinkedHashMap<>();
        params.stream().filter(param -> retiredWelcomeGiftScope(param.key(), param.value())).forEach(param ->
                paramScopeStatus.put(param.key(), Map.of(
                        "retired", true, "requiresScopeChange", true,
                        "reason", "K2_WELCOME_GIFT_SCOPE_RETIRED")));
        response.put("paramScopeStatus", paramScopeStatus);
        Map<String, Boolean> otpInitializationRequired = new LinkedHashMap<>();
        OTP_CANONICAL_CONFIG_KEYS.forEach((key, canonicalKey) -> otpInitializationRequired.put(key,
                !activeOtpSource(riskMapper.otpCanonicalSource(canonicalKey, false))));
        response.put("otpInitializationRequired", otpInitializationRequired);
        Set<String> activeGiftRowIds = rows.stream()
                .filter(row -> "gift".equals(row.viewKey()))
                .map(RiskArbitrageRowView::rowId)
                .collect(Collectors.toSet());
        List<Map<String, Object>> giftDenialFacts = riskMapper.retiredGiftDenialFacts().stream()
                .map(this::k2GiftDenialFact)
                .filter(fact -> !activeGiftRowIds.contains(String.valueOf(fact.get("rowId"))))
                .toList();
        response.put("giftDenialFacts", giftDenialFacts);
        response.put("views", views);
        response.put("sources", List.of(
                "nx_tradein_application:E3",
                "nx_event_outbox:H2",
                "nx_admin_risk_multi_account_cluster:K1",
                "nx_commission_event:F4/F5",
                "nx_risk_k2_leaderboard_snapshot:F4",
                "nx_admin_risk_arbitrage_stat",
                "nx_admin_risk_arbitrage_param",
                "nx_admin_risk_arbitrage_row"));
        response.put("redlines", List.of("K2 only marks and emits signals", "account freezing is linked to K1 action chain", "welcome gift blocking never touches settled assets"));
        return ApiResult.ok(response);
    }

    private List<RiskArbitrageRowView> withK2StructuredFacts(List<RiskArbitrageRowView> rows) {
        Map<String, Map<String, Object>> facts = k2StructuredFacts();
        return rows.stream().map(row -> {
            Map<String, Object> structured = new LinkedHashMap<>(row.structured());
            Map<String, Object> rowFacts = facts.get(row.rowId());
            if (rowFacts != null) structured.putAll(rowFacts);
            if ("trial".equals(row.viewKey())) {
                Integer eventCount = k2TrialEventCount(row);
                if (eventCount != null) structured.put("trialStartEventCount", eventCount);
                structured.put("trialCellMeaning", "TRIAL_STARTED_EVENT_COUNT_NOT_REWARD");
                structured.put("trialEventBasis", "H2 trial.started event count materialized in cell2");
            }
            if (structured.isEmpty()) return row;
            return new RiskArbitrageRowView(
                    row.rowId(), row.viewKey(), row.clusterId(), row.cells(), row.level(), row.actions(),
                    row.disposition(), row.version(), row.clusterStatus(), row.clusterVersion(), structured);
        }).toList();
    }

    private Map<String, Object> k2GiftDenialFact(Map<String, Object> raw) {
        String rowId = String.valueOf(raw.get("rowId") == null ? "" : raw.get("rowId"));
        String clusterId = String.valueOf(raw.get("clusterId") == null ? "" : raw.get("clusterId"));
        Integer blockedCount = k2Integer(raw.get("blockedCount"));
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("rowId", rowId);
        fact.put("clusterId", clusterId);
        fact.put("viewKey", "gift");
        fact.put("retired", true);
        fact.put("blockedCount", blockedCount);
        fact.put("blockedCountAvailable", blockedCount != null);
        fact.put("blockedCountBasis", "nx_audit_log hot+cold REFERRAL_REWARD_SETTLEMENT_RUN_REJECTED; UNIQUE_CLUSTER detail.rewardIdentity");
        return fact;
    }

    private Map<String, Map<String, Object>> k2StructuredFacts() {
        Map<String, Map<String, Object>> facts = new LinkedHashMap<>();
        for (Map<String, Object> raw : riskMapper.arbitrageGiftAmounts()) {
            String rowId = String.valueOf(raw.get("rowId") == null ? "" : raw.get("rowId"));
            if (!StringUtils.hasText(rowId)) continue;
            Map<String, Object> fact = new LinkedHashMap<>();
            List<Map<String, Object>> amounts = new ArrayList<>();
            amounts.add(k2Amount("USDT", k2Decimal(raw.get("usdtRaw"))));
            amounts.add(k2Amount("UVT", k2Decimal(raw.get("nexRaw"))));
            fact.put("amounts", amounts);
            fact.put("settledCount", k2Integer(raw.get("settledCount")));
            Integer blockedCount = k2Integer(raw.get("blockedCount"));
            fact.put("blockedCount", blockedCount);
            fact.put("blockedCountAvailable", blockedCount != null);
            fact.put("blockedCountBasis", blockedCount == null
                    ? "NO_PERSISTED_DENIED_GIFT_FACT"
                    : "nx_audit_log hot+cold REFERRAL_REWARD_SETTLEMENT_RUN_REJECTED; UNIQUE_CLUSTER detail.rewardIdentity");
            fact.put("amountBasis", "nx_referral_reward_settlement.newcomer_usdt/newcomer_nex; SETTLED rows; same cluster membership as gift projection");
            fact.put("cellMeaning", "SETTLED_GIFTS_WITH_DENIED_GIFT_EVIDENCE");
            facts.put(rowId, fact);
        }
        for (Map<String, Object> raw : riskMapper.arbitrageBoardAmounts()) {
            String rowId = String.valueOf(raw.get("rowId") == null ? "" : raw.get("rowId"));
            if (!StringUtils.hasText(rowId)) continue;
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("amounts", List.of(k2Amount("USDT", k2Decimal(raw.get("usdtRaw")))));
            fact.put("amountBasis", "nx_risk_k2_leaderboard_snapshot.cumulative_usdt; current business week; latest bucket");
            fact.put("cellMeaning", "CURRENT_WEEK_CUMULATIVE_USDT");
            Integer weekDirectInviteCount = k2Integer(raw.get("weekDirectInviteCount"));
            if (weekDirectInviteCount != null && weekDirectInviteCount >= 0) {
                fact.put("weekDirectInviteCount", weekDirectInviteCount);
            }
            facts.put(rowId, fact);
        }
        return facts;
    }

    private Map<String, Object> k2Amount(String currency, BigDecimal amountRaw) {
        Map<String, Object> amount = new LinkedHashMap<>();
        amount.put("currency", currency);
        amount.put("amountRaw", amountRaw);
        return amount;
    }

    private Integer k2TrialEventCount(RiskArbitrageRowView row) {
        if (row.cells().size() < 2) return null;
        Matcher matcher = Pattern.compile("^(\\d+)").matcher(row.cells().get(1).trim());
        if (!matcher.find()) return null;
        try { return Integer.parseInt(matcher.group(1)); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static BigDecimal k2Decimal(Object value) {
        if (value == null) return null;
        try { return new BigDecimal(String.valueOf(value)); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static Integer k2Integer(Object value) {
        BigDecimal decimal = k2Decimal(value);
        return decimal == null ? null : decimal.intValue();
    }

    private static List<K2ViewSpec> k2Views(int trialDays) {
        return List.of(
                new K2ViewSpec("trial", "试用循环", "· 试用循环养号 · 服务器端复活计数,不信客户端状态",
                        List.of("实体 / 簇", trialDays + " 天循环次数", "关联账户", "累计套取试用收益"),
                        "循环次数是服务器记的开试用、取消、再开的轮数。层数命中 = 多账户 / 绑邀请人 / 试用循环。"),
                new K2ViewSpec("tradein", "换新套利", "· 高频下架置换 · 礼金/返佣叠加行为证据后再判定闭环",
                        List.of("账户 / 实体", "设备链", "观察窗口", "高频下架置换", "礼金/返佣叠加"),
                        "置换抵扣阶梯归 E3；K2 只根据高频下架置换与礼金/返佣叠加证据判定异常，不使用持有月或旧残值闸门。"),
                new K2ViewSpec("gift", "新人礼刷取", "· 新人礼刷取 · 看领完礼就走的闭环行为",
                        List.of("簇", "实体", "已发 / 已拦", "涉及金额", "闭环特征"),
                        "K1 看同一实体重复领；K2 加看行为闭环。拦截只停发后续,不动已入账资产。"),
                new K2ViewSpec("board", "排行榜刷榜", "· 排行榜刷榜 · 邀请/奖励增速异常的冲榜账户",
                        List.of("账户", "本期累计奖励", "奖励增长倍数", "直接邀请增长", "关联簇"),
                        "这里只标记并发信号给「奖励池、名额与排行榜」和风险雷达。取消参榜资格和从奖池剔除在「奖励池、名额与排行榜」执行。"
                                + "奖励增长倍数＝该账户奖励增加额÷比较样本奖励增加额的中位数。比较样本取本周最近两次快照的正向增长记录，并排除已标记刷榜风险的账户。"));
    }

    private List<RiskArbitrageStatView> canonicalK2Stats(List<RiskArbitrageRowView> rows) {
        long loopConfirmed = rows.stream().filter(row -> row.level() != null && row.level() >= 3).count();
        long loopWarn = rows.stream().filter(row -> row.level() != null && row.level() == 2).count();
        long giftBlocked = rows.stream().filter(row -> "gift_blocked".equals(row.disposition())).count();
        long boardSignals = rows.stream().filter(row -> "board".equals(row.viewKey())).count();
        return List.of(
                new RiskArbitrageStatView("loopConfirmed", "闭环判定(3 层全中)",
                        String.valueOf(loopConfirmed), "当前服务端权威投影", "warn"),
                new RiskArbitrageStatView("loopWarn", "预警转人工(2 层可疑)",
                        String.valueOf(loopWarn), "当前服务端权威投影", ""),
                new RiskArbitrageStatView("giftBlockedCnt", "新人礼拦截",
                        String.valueOf(giftBlocked), "已确认停发的后续奖励", "ok"),
                new RiskArbitrageStatView("boardSignals", "刷榜信号",
                        String.valueOf(boardSignals), "当前榜单异常投影 · 到「奖励池、名额与排行榜」处置", "danger"));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void refreshK2AuthoritativeProjection() {
        List<RiskArbitrageParamView> params = riskRepository.arbitrageParams();
        refreshK2AuthoritativeProjection(params, trialCycleBoundary(params));
    }

    private void refreshK2AuthoritativeProjection(List<RiskArbitrageParamView> params, int[] trialBoundary) {
        int giftMinimum = thresholdMinimum(
                params, "welcomeGiftAnomalyThreshold", K2_WELCOME_GIFT_THRESHOLD, 2);
        int boardMultiplier = thresholdValue(
                params, "leaderboardVelocityMultiplier", K2_LEADERBOARD_THRESHOLD, 5);
        boolean boardInclusive = thresholdOperator(
                params, "leaderboardVelocityMultiplier", K2_LEADERBOARD_THRESHOLD).equals(">=");

        riskRepository.refreshE3TradeinArbitrageProjection();
        List<RiskOpsRepository.TrialCycleDetection> trialDetections =
                riskRepository.refreshTrialCycleArbitrageProjection(trialBoundary[0], trialBoundary[1]);
        riskRepository.refreshWelcomeGiftArbitrageProjection(giftMinimum);
        riskRepository.refreshLeaderboardArbitrageProjection(boardMultiplier, boardInclusive);
        riskRepository.retireInactiveK2ProjectionSignals();
        emitTrialCycleSignals(trialDetections, trialBoundary[1]);
        emitDetectedArbitrageSignals(riskRepository.arbitrageRows());
    }

    @Transactional
    public ApiResult<RiskArbitrageParamView> updateArbitrageParam(String key, String idempotencyKey, RiskArbitrageParamUpdateRequest request) {
        ApiResult<RiskArbitrageParamView> guard = requireK2Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedKey = trimmed(key);
        String value = trimmed(request.value());
        if (!StringUtils.hasText(normalizedKey) || !StringUtils.hasText(value)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_PARAM_VALUE_REQUIRED");
        }
        ApiResult<RiskArbitrageParamView> permissionGuard = requireK2ActionAuthority("risk_k2_write");
        if (permissionGuard != null) return permissionGuard;
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_PARAM_EXPECTED_VERSION_REQUIRED");
        }
        if (value.length() > 128) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_PARAM_VALUE_TOO_LONG");
        }
        value = normalizeArbitrageParam(normalizedKey, value);
        if (!StringUtils.hasText(value)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_PARAM_VALUE_INVALID");
        }
        String normalizedValue = value;
        String actor = authenticatedOperator();
        return idempotentCommand("K2_PARAM:" + normalizedKey, idempotencyKey,
                requestHash(normalizedKey, normalizedValue, String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    RiskArbitrageParamView before = riskRepository.arbitrageParams().stream()
                            .filter(param -> normalizedKey.equals(param.key()))
                            .findFirst().orElse(null);
                    if (before == null) return ApiResult.fail(404, "K2_PARAM_NOT_FOUND");
                    // Capture the canonical value before either persistence layer is mutated.
                    // Otherwise OTP-backed parameters would re-read the newly written config
                    // and make the audit before/after snapshots identical.
                    RiskArbitrageParamView beforeCanonical = withCanonicalOtpValue(before);
                    if (OTP_CANONICAL_CONFIG_KEYS.containsKey(normalizedKey)) {
                        var canonical = riskMapper.otpCanonicalSource(OTP_CANONICAL_CONFIG_KEYS.get(normalizedKey), true);
                        if (!activeOtpSource(canonical)) {
                            return ApiResult.fail(409, "K2_OTP_INITIAL_APPROVAL_REQUIRED");
                        }
                        canonicalOtpValue(normalizedKey, canonical.value());
                    }
                    if (before.version() != request.expectedVersion()) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K2_PARAM_CONCURRENT_UPDATE");
                    }
                    if (retiredWelcomeGiftScope(normalizedKey, normalizedValue)) {
                        return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), "K2_WELCOME_GIFT_SCOPE_RETIRED");
                    }
                    RiskArbitrageParamView updated = riskRepository.updateArbitrageParam(
                            normalizedKey, request.expectedVersion(), normalizedValue).orElse(null);
                    if (updated == null) throw new BizException(409, "K2_PARAM_CONCURRENT_UPDATE");
                    persistCanonicalOtpValue(normalizedKey, normalizedValue);
                    // Return and audit the value accepted by this command. Re-reading the
                    // canonical facade here can expose a stale cache immediately after the
                    // successful write and make the operator see the previous value.
                    RiskArbitrageParamView after = updated;
                    auditRequired("K2_PARAM_CHANGED", "RISK_ARBITRAGE_PARAM", normalizedKey, actor, Map.of(
                            "key", normalizedKey,
                            "before", k2ParamSnapshot(beforeCanonical),
                            "after", k2ParamSnapshot(after),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(after);
                });
    }

    public record K2OtpReview(ffdd.opsconsole.platform.domain.AuditLockTarget target, String action,
                              String before, String after, Map<String, Object> sources) {}

    @Transactional
    public K2OtpReview previewOtpInitialization(String key, RiskArbitrageParamUpdateRequest request) {
        if (!OTP_CANONICAL_CONFIG_KEYS.containsKey(key) || request == null || request.expectedVersion() == null
                || request.expectedVersion() < 0 || request.value() == null || request.value().length() > 128) {
            throw new BizException(422, "K2_OTP_PROPOSAL_INVALID");
        }
        String value = normalizeArbitrageParam(key, request.value());
        if (!StringUtils.hasText(value)) throw new BizException(422, "K2_PARAM_VALUE_INVALID");
        var risk = riskMapper.otpRiskSource(key, true);
        var canonical = riskMapper.otpCanonicalSource(OTP_CANONICAL_CONFIG_KEYS.get(key), true);
        if (activeOtpSource(canonical)) {
            canonicalOtpValue(key, canonical.value());
            throw new BizException(409, "K2_OTP_ALREADY_CONFIGURED");
        }
        long visibleVersion = risk == null || risk.deleted() != 0 ? 0L : risk.version();
        if (visibleVersion != request.expectedVersion()) throw new BizException(409, "K2_PARAM_CONCURRENT_UPDATE");
        return new K2OtpReview(K2OtpInitialApproval.target(key), "首次配置验证码设置 · " + key,
                "auth 未配置；risk " + (risk == null ? "不存在" : risk.value() + " v" + risk.version()),
                value, otpSourceSnapshot(risk, canonical));
    }

    @Transactional
    public ApiResult<RiskArbitrageParamView> executeApprovedOtpInitialization(
            String key, String idempotencyKey, RiskArbitrageParamUpdateRequest request,
            Map<?, ?> expectedSources, long makerAdminId) {
        ApiResult<RiskArbitrageParamView> guard = requireK2Command(idempotencyKey, request.reason());
        if (guard != null) return guard;
        return idempotentCommand("K2_PARAM:" + key, idempotencyKey,
                requestHash(key, request.value(), String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    var risk = riskMapper.otpRiskSource(key, true);
                    var canonical = riskMapper.otpCanonicalSource(OTP_CANONICAL_CONFIG_KEYS.get(key), true);
                    Map<String, Object> before = otpSourceSnapshot(risk, canonical);
                    if (!before.equals(expectedSources)) throw new BizException(409, "K2_OTP_SOURCE_CHANGED");
                    previewOtpInitialization(key, request);
                    String value = normalizeArbitrageParam(key, request.value());
                    RiskArbitrageParamView definition = riskRepository.arbitrageParams().stream()
                            .filter(param -> key.equals(param.key())).findFirst().orElseThrow();
                    int changed = risk == null ? riskMapper.insertArbitrageParam(key, definition.name(), value,
                            definition.sub(), definition.note(), 1L) : riskMapper.initializeOtpRiskSource(risk, value);
                    if (changed != 1) throw new BizException(409, "K2_OTP_SOURCE_CHANGED");
                    String canonicalValue = "otpGate.otpTtlSeconds".equals(key)
                            ? String.valueOf(Integer.parseInt(value) / 60) : value;
                    String valueType = "captchaGate.alwaysScenes".equals(key) ? "STRING" : "NUMBER";
                    boolean saved = canonical == null ? configFacade.insertAdminValueIfMissing(
                            OTP_CANONICAL_CONFIG_KEYS.get(key), canonicalValue, valueType, "auth-risk",
                            "K2 OTP gate canonical configuration")
                            : riskMapper.initializeOtpCanonicalSource(canonical, canonicalValue, valueType) == 1;
                    if (!saved) throw new BizException(409, "K2_OTP_SOURCE_CHANGED");
                    RiskArbitrageParamView after = riskMapper.findArbitrageParam(key);
                    auditRequired("K2_PARAM_CHANGED", "RISK_ARBITRAGE_PARAM", key, authenticatedOperator(), Map.of(
                            "key", key, "before", before,
                            "after", otpSourceSnapshot(riskMapper.otpRiskSource(key, false),
                                    riskMapper.otpCanonicalSource(OTP_CANONICAL_CONFIG_KEYS.get(key), false)),
                            "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim(),
                            "initialConfiguration", true, "makerAdminId", makerAdminId,
                            "operationId", A2ReplayContext.operationId()));
                    return ApiResult.ok(after);
                });
    }

    private static boolean activeOtpSource(ffdd.opsconsole.risk.mapper.RiskOpsMapper.K2OtpCanonicalSource source) {
        return source != null && source.status() == 1 && source.deleted() == 0;
    }

    private static Map<String, Object> otpSourceSnapshot(
            ffdd.opsconsole.risk.mapper.RiskOpsMapper.K2OtpRiskSource risk,
            ffdd.opsconsole.risk.mapper.RiskOpsMapper.K2OtpCanonicalSource canonical) {
        return Map.of("risk", risk == null ? Map.of("exists", false) : Map.of("exists", true,
                        "id", risk.id().toString(), "value", risk.value(),
                        "version", Long.toString(risk.version()), "deleted", Integer.toString(risk.deleted())),
                "canonical", canonical == null ? Map.of("exists", false) : Map.of("exists", true,
                        "id", canonical.id().toString(), "value", canonical.value(),
                        "status", Integer.toString(canonical.status()), "deleted", Integer.toString(canonical.deleted())));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @SuppressWarnings("unchecked")
    public ApiResult<RiskArbitrageRowView> executeArbitrageAction(String rowId, String action, String idempotencyKey, RiskArbitrageActionRequest request) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        String normalizedRowId = trimmed(rowId);
        String normalizedAction = trimmed(action).toLowerCase(Locale.ROOT);
        K2ActionSpec spec = K2_ACTIONS.get(normalizedAction);
        if (!StringUtils.hasText(normalizedRowId) || spec == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_ACTION_INVALID");
        }
        if ("freeze-cluster".equals(normalizedAction)) {
            ApiResult<RiskArbitrageRowView> approvalGuard = delegatedDirectExecutionGuard(
                    "k2_row_freeze", "RISK_ARBITRAGE_ROW", normalizedRowId);
            if (approvalGuard != null) return approvalGuard;
        }
        ApiResult<RiskArbitrageRowView> permissionGuard = requireK2ActionAuthority(spec.requiredAuthority());
        if (permissionGuard != null) return permissionGuard;
        String reason = request == null ? null : request.reason();
        String scope = "K2_ACTION:" + normalizedRowId;
        String hash = request == null ? null : requestHash(normalizedRowId, normalizedAction,
                String.valueOf(request.expectedVersion()), String.valueOf(request.clusterExpectedVersion()), reason);
        try {
            int minimum = A2RuntimePolicy.parseReasonMinChars(
                    configFacade.activeValue(A2RuntimePolicy.REASON_MIN_KEY).orElse(null));
            A2RuntimePolicy.validateReason(reason, minimum);
        } catch (BizException invalidReason) {
            if (hash != null) {
                ApiResult<RiskArbitrageRowView> prior = idempotencyService.replayActiveSuccess(
                        scope, idempotencyKey, hash, ApiResult.class);
                if (prior != null) return prior;
            }
            return ApiResult.fail(invalidReason.getCode(), invalidReason.getMessage());
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_ROW_EXPECTED_VERSION_REQUIRED");
        }
        String actor = authenticatedOperator();
        return idempotentCommand(scope, idempotencyKey, hash, () -> {
                    RiskArbitrageRowView before = riskRepository.findArbitrageRow(normalizedRowId).orElse(null);
                    if (before == null) return ApiResult.fail(404, "K2_ROW_NOT_FOUND");
                    if (!request.expectedVersion().equals(before.version())) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K2_ROW_CONCURRENT_UPDATE");
                    }
                    if (StringUtils.hasText(before.disposition()) || !before.actions().contains(spec.requiredRowAction())) {
                        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
                    }
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "arbitrage_row", normalizedRowId) > 0) {
                        return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                    }
                    List<Long> subjectUserIds = riskRepository.arbitrageSubjectUserIds(normalizedRowId);
                    if (subjectUserIds.isEmpty()) {
                        return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_SIGNAL_SUBJECT_NOT_RESOLVED");
                    }
                    String auditReason = A2RuntimePolicy.reasonForAudit(reason);
                    boolean linkedClusterFrozen = false;
                    if ("freeze-cluster".equals(normalizedAction)) {
                        String clusterId = trimmed(before.clusterId());
                        if (!StringUtils.hasText(clusterId)) {
                            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_CLUSTER_ID_REQUIRED");
                        }
                        if (request.clusterExpectedVersion() == null || request.clusterExpectedVersion() < 0) {
                            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K2_CLUSTER_EXPECTED_VERSION_REQUIRED");
                        }
                        if (!A2ReplayContext.isReplaying()
                                && lockMapper.countActiveByTarget("K", "cluster", clusterId) > 0) {
                            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                        }
                        RiskOpsRepository.MultiAccountClusterState clusterBefore =
                                riskRepository.multiAccountClusterState(clusterId).orElse(null);
                        if (clusterBefore == null) return ApiResult.fail(404, "K1_CLUSTER_NOT_FOUND");
                        if (clusterBefore.version() != request.clusterExpectedVersion()) {
                            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                        }
                        if (!K1_CLUSTER_TRANSITIONS.getOrDefault(clusterBefore.status(), Set.of()).contains("frozen")) {
                            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_FLAG_REQUIRED");
                        }
                        // The account freeze also writes the linked withdrawal failure_reason VARCHAR(255).
                        String freezeReason = A2RuntimePolicy.reasonExcerpt(reason, 255);
                        userAccountControlFacade.lockUsersByUserNos(clusterBefore.affectedUserIds());
                        if (!riskRepository.updateMultiAccountClusterStatus(
                                clusterId, clusterBefore.status(), clusterBefore.version(), "frozen",
                                freezeReason, actor)) {
                            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "K1_CLUSTER_CONCURRENT_UPDATE");
                        }
                        int accountsFrozen = userAccountControlFacade.freezeActiveUsersByUserNos(
                                clusterBefore.affectedUserIds(), freezeReason, actor, clusterId);
                        linkedClusterFrozen = true;
                        auditRequired("K1_CLUSTER_STATUS_CHANGED_BY_K2", "RISK_MULTI_ACCOUNT_CLUSTER", clusterId, actor, Map.of(
                                "clusterId", clusterId,
                                "before", Map.of("status", clusterBefore.status(), "version", clusterBefore.version()),
                                "after", Map.of("status", "frozen", "version", clusterBefore.version() + 1),
                                "accountsFrozen", accountsFrozen,
                                "sourceRowId", normalizedRowId,
                                "reason", auditReason,
                                "idempotencyKey", idempotencyKey.trim()));
                    }
                    RiskArbitrageRowView updated = riskRepository.updateArbitrageDisposition(
                            normalizedRowId, request.expectedVersion(), spec.disposition()).orElse(null);
                    if (updated == null) throw new BizException(409, "K2_ROW_CONCURRENT_UPDATE");
                    emitArbitrageActionSignal(before, normalizedAction, subjectUserIds, actor);
                    auditRequired(spec.auditAction(), "RISK_ARBITRAGE_ROW", normalizedRowId, actor, Map.of(
                            "rowId", normalizedRowId,
                            "action", normalizedAction,
                            "before", k2RowSnapshot(before),
                            "after", k2RowSnapshot(updated),
                            "linkedClusterFrozen", linkedClusterFrozen,
                            "reason", auditReason,
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(updated);
                });
    }

    private int[] trialCycleBoundary(List<RiskArbitrageParamView> params) {
        String configured = params.stream()
                .filter(param -> "trialCycleThreshold".equals(param.key()))
                .map(RiskArbitrageParamView::value)
                .findFirst()
                .orElse(">= 3 次 / 30 天");
        Matcher matcher = K2_TRIAL_THRESHOLD.matcher(configured.trim());
        if (!matcher.matches()) return new int[]{3, 30};
        int count = Integer.parseInt(matcher.group(2));
        if (">".equals(matcher.group(1))) count++;
        return new int[]{Math.max(1, Math.min(count, 100)),
                Math.max(1, Math.min(Integer.parseInt(matcher.group(3)), 365))};
    }

    private int thresholdMinimum(
            List<RiskArbitrageParamView> params, String key, Pattern pattern, int fallback) {
        int value = thresholdValue(params, key, pattern, fallback);
        return ">".equals(thresholdOperator(params, key, pattern)) ? value + 1 : value;
    }

    private int thresholdValue(
            List<RiskArbitrageParamView> params, String key, Pattern pattern, int fallback) {
        String configured = params.stream()
                .filter(param -> key.equals(param.key()))
                .map(RiskArbitrageParamView::value)
                .findFirst()
                .orElse("");
        Matcher matcher = pattern.matcher(configured.trim().replace("X", "x"));
        if (!matcher.matches()) return fallback;
        try {
            return Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private String thresholdOperator(
            List<RiskArbitrageParamView> params, String key, Pattern pattern) {
        String configured = params.stream()
                .filter(param -> key.equals(param.key()))
                .map(RiskArbitrageParamView::value)
                .findFirst()
                .orElse("");
        Matcher matcher = pattern.matcher(configured.trim().replace("X", "x"));
        if (matcher.matches()) return matcher.group(1);
        return "welcomeGiftAnomalyThreshold".equals(key) ? ">=" : ">";
    }

    private void emitTrialCycleSignals(List<RiskOpsRepository.TrialCycleDetection> detections, int windowDays) {
        for (RiskOpsRepository.TrialCycleDetection detection : detections) {
            String signalNo = "K2-TC-" + requestHash(
                    detection.rowId(),
                    String.valueOf(detection.userId())).substring(0, 40);
            String evidence = "row=" + detection.rowId() + ";cycles=" + detection.cycleCount()
                    + ";windowDays=" + windowDays + ";source=A4:trial.started";
            if (!riskRepository.recordSignalIfAbsent(signalNo, detection.userId(),
                    "risk.trial_cycle_detected", "HIGH", evidence, "K2_PROJECTION")) {
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("row_id", detection.rowId());
            payload.put("cycle_count", detection.cycleCount());
            payload.put("window_days", windowDays);
            payload.put("severity", "HIGH");
            payload.put("subject_user_ids", List.of(detection.userId()));
            if (StringUtils.hasText(detection.clusterId())) payload.put("cluster_id", detection.clusterId());
            eventOutboxService.publish("RISK_ARBITRAGE_ROW", detection.rowId(),
                    "risk.trial_cycle_detected", payload);
        }
    }

    private void emitArbitrageActionSignal(
            RiskArbitrageRowView row, String action, List<Long> subjectUserIds, String actor) {
        String signalType = "board".equals(row.viewKey()) || "board-flag".equals(action)
                ? "risk.leaderboard_velocity_flagged"
                : "risk.arbitrage_suspected";
        String severity = "freeze-cluster".equals(action) ? "CRITICAL" : "HIGH";
        boolean inserted = false;
        for (Long userId : subjectUserIds) {
            String signalNo = "K2-" + requestHash(row.rowId(), String.valueOf(userId)).substring(0, 40);
            inserted |= riskRepository.recordSignalIfAbsent(signalNo, userId, signalType, severity,
                    "row=" + row.rowId() + ";view=" + row.viewKey() + ";action=" + action,
                    actor);
        }
        if (!inserted) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("row_id", row.rowId());
        payload.put("view_key", row.viewKey());
        payload.put("action", action);
        payload.put("severity", severity);
        payload.put("subject_user_ids", subjectUserIds);
        if (StringUtils.hasText(row.clusterId())) payload.put("cluster_id", row.clusterId());
        eventOutboxService.publish("RISK_ARBITRAGE_ROW", row.rowId(), signalType, payload);
    }

    private void emitDetectedArbitrageSignals(List<RiskArbitrageRowView> rows) {
        for (RiskArbitrageRowView row : rows) {
            if ("trial".equals(row.viewKey())) continue;
            List<Long> subjectUserIds = riskRepository.arbitrageSubjectUserIds(row.rowId());
            if (subjectUserIds.isEmpty()) continue;
            emitArbitrageActionSignal(row, "detected", subjectUserIds, "K2_PROJECTION");
        }
    }

    public ApiResult<Map<String, Object>> scoringOverview() {
        return scoringOverview(new RiskScoringOverviewQueryRequest(null, null));
    }

    public ApiResult<Map<String, Object>> scoringOverview(RiskScoringOverviewQueryRequest request) {
        List<RiskScoreDistributionView> distribution = riskRepository.scoringDistribution();
        RiskScoreModelView activeModel = riskRepository.activeScoringModel().orElse(null);
        int overridePageNum = normalizePageNum(request == null ? null : request.overridePageNum());
        int overridePageSize = normalizeLimit(request == null ? null : request.overridePageSize(), 5, 50);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("model", activeModel);
        response.put("draft", riskRepository.draftScoringModel().orElse(null));
        response.put("modelHistory", riskRepository.scoringModels());
        response.put("dimensions", riskRepository.scoringDimensions());
        response.put("config", riskRepository.scoringConfig());
        response.put("distribution", distribution);
        response.put("totalUsers", distribution.stream().mapToLong(v -> v.count() == null ? 0L : v.count()).sum());
        response.put("recomputePending", activeModel == null
                ? 0L : riskRepository.countScoreUsersNeedingProjection(activeModel.version()));
        response.put("overrides", riskRepository.pageScoreOverrides(overridePageNum, overridePageSize));
        response.put("overrideActive", riskRepository.countActiveScoreOverrides());
        response.put("redlines", List.of(
                "API weight ratios must sum to 1 +/- 0.001; the UI displays canonical percentage points",
                "model changes require platform admin reason",
                "single-user override must be reversible"));
        return ApiResult.ok(response);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<RiskScoringAccountsView> scoringAccounts(
            RiskScoringAccountsView.Band band, Integer pageNum, Integer pageSize) {
        if (band == null) {
            return ApiResult.fail(400, "RISK_SCORE_BAND_REQUIRED");
        }
        return riskRepository.pageScoreAccounts(band, normalizePageNum(pageNum), normalizeLimit(pageSize, 20, 100))
                .map(ApiResult::ok)
                .orElseGet(() -> ApiResult.fail(503, "K4_RISK_SCORE_UNAVAILABLE"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<RiskScoreUserView> scoreUser(String userNo) {
        String normalized = trimmed(userNo);
        if (!StringUtils.hasText(normalized)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SCORE_USER_REQUIRED");
        }
        return riskRepository.findScoreUser(normalized)
                .map(user -> {
                    boolean scored = user.scored();
                    String asOf = scored && user.asOf() != null
                            ? LocalDateTime.parse(user.asOf().replace(' ', 'T')).atZone(StorageTime.ZONE)
                                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                            : null;
                    return ApiResult.ok(new RiskScoreUserView(
                            user.userNo(), scored ? user.modelScore() : null,
                            scored || Boolean.TRUE.equals(user.overridden()) ? user.effectiveScore() : null,
                            user.overridden(), scored ? user.bandLabel() : null, scored ? user.bandTone() : null,
                            scored ? user.modelVersion() : null, user.rowVersion(), asOf, user.updatedText(),
                            scored ? user.contributions() : List.of(), riskRepository.scoreHistory(user.userNo(), 20)));
                })
                .orElseGet(() -> ApiResult.fail(404, "SCORE_USER_NOT_FOUND"));
    }

    public ApiResult<RiskScoreUserView> currentScoreUser(String userNo) {
        String normalized = trimmed(userNo);
        if (!StringUtils.hasText(normalized)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SCORE_USER_REQUIRED");
        }
        return riskRepository.findCurrentScoreUser(normalized)
                .map(this::withK4ScoreHistory)
                .map(ApiResult::ok)
                .orElseGet(() -> ApiResult.fail(503, "K4_RISK_SCORE_UNAVAILABLE"));
    }

    public ApiResult<List<RiskScoreUserSearchView>> searchScoreUsers(String keyword, Integer limit) {
        int normalizedLimit = normalizeLimit(limit, 8, 20);
        return ApiResult.ok(riskRepository.searchScoreUsers(trimmed(keyword), normalizedLimit));
    }

    /** @deprecated K4 model changes must be saved as a versioned draft and explicitly published. */
    @Deprecated
    public ApiResult<Map<String, Object>> updateScoringWeights(String idempotencyKey, RiskScoringWeightsRequest request) {
        return rejectK4Write("legacyWeights", "active", authenticatedK4Operator(), 409,
                "K4_MODEL_DRAFT_REQUIRED", request == null ? null : request.reason(), idempotencyKey);
    }

    public ApiResult<Map<String, Object>> updateScoringSource(String idempotencyKey, RiskScoringSourceRequest request) {
        return rejectK4Write("legacySource", "active", authenticatedK4Operator(), 409,
                "K4_MODEL_DRAFT_REQUIRED", request == null ? null : request.reason(), idempotencyKey);
    }

    public ApiResult<Map<String, Object>> updateScoringBand(String idempotencyKey, RiskScoringBandRequest request) {
        return rejectK4Write("legacyBand", "active", authenticatedK4Operator(), 409,
                "K4_MODEL_DRAFT_REQUIRED", request == null ? null : request.reason(), idempotencyKey);
    }

    public ApiResult<Map<String, Object>> updateScoringEscalate(String idempotencyKey, RiskScoringEscalateRequest request) {
        return rejectK4Write("legacyEscalate", "active", authenticatedK4Operator(), 409,
                "K4_MODEL_DRAFT_REQUIRED", request == null ? null : request.reason(), idempotencyKey);
    }

    public ApiResult<Map<String, Object>> saveScoringModelDraft(
            String idempotencyKey, RiskScoringModelDraftRequest request) {
        String actor = authenticatedK4Operator();
        ApiResult<Map<String, Object>> guard = validateK4Draft(idempotencyKey, request);
        if (guard != null) {
            return rejectK4Write("saveDraft", "draft", actor, guard.getCode(), guard.getMessage(),
                    request == null ? null : request.reason(), idempotencyKey);
        }
        return executeK4Write("saveDraft", "draft", actor, request.reason(), idempotencyKey, () ->
                idempotentCommand("K4_MODEL_DRAFT", idempotencyKey,
                requestHash(k4DraftHash(request)), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "score_model", "draft") > 0) {
                        return rejectK4Write("saveDraft", "draft", actor, 409,
                                "OBJECT_LOCKED_BY_A2", request.reason(), idempotencyKey);
                    }
                    RiskScoreModelView before = riskRepository.draftScoringModel()
                            .orElseGet(() -> riskRepository.activeScoringModel().orElse(null));
                    RiskScoreModelView saved = riskRepository.saveScoringModelDraft(
                            request.expectedVersion(), request, actor).orElse(null);
                    if (saved == null) {
                        return rejectK4Write("saveDraft", "draft", actor, 409,
                                "K4_MODEL_CONCURRENT_UPDATE", request.reason(), idempotencyKey);
                    }
                    auditRequired("K4_MODEL_DRAFT_SAVED", "RISK_SCORE_MODEL", String.valueOf(saved.version()), actor,
                            k4AuditDetail(before, saved, request.reason(), idempotencyKey));
                    return scoringOverview();
                }));
    }

    public ApiResult<Map<String, Object>> publishScoringModel(
            String idempotencyKey, RiskScoringModelPublishRequest request) {
        String actor = authenticatedK4Operator();
        ApiResult<Map<String, Object>> guard = requireK4Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return rejectK4Write("publish", "draft", actor, guard.getCode(), guard.getMessage(),
                    request == null ? null : request.reason(), idempotencyKey);
        }
        if (request == null || request.expectedVersion() == null) {
            return rejectK4Write("publish", "draft", actor, OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "K4_MODEL_VERSION_REQUIRED", request == null ? null : request.reason(), idempotencyKey);
        }
        if (!A2ReplayContext.isReplaying()
                && !superAdminAuthorization.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
            return rejectK4Write("publish", "draft", actor, OpsErrorCode.FORBIDDEN.httpStatus(),
                    OpsErrorCode.FORBIDDEN.name(), request.reason(), idempotencyKey);
        }
        return executeK4Write("publish", "draft", actor, request.reason(), idempotencyKey, () ->
                idempotentCommand("K4_MODEL_PUBLISH", idempotencyKey,
                requestHash(String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "score_model", "draft") > 0) {
                        return rejectK4Write("publish", "draft", actor, 409,
                                "OBJECT_LOCKED_BY_A2", request.reason(), idempotencyKey);
                    }
                    RiskScoreModelView candidate = riskRepository.draftScoringModel().orElse(null);
                    if (candidate != null && !validK4ModelSnapshot(candidate)) {
                        return rejectK4Write("publish", "draft", actor, 422,
                                "K4_MODEL_SNAPSHOT_INVALID", request.reason(), idempotencyKey);
                    }
                    RiskScoreModelView before = riskRepository.activeScoringModel().orElse(null);
                    RiskScoreModelView published = riskRepository.publishScoringModel(
                            request.expectedVersion(), request.reason(), actor).orElse(null);
                    if (published == null) {
                        return rejectK4Write("publish", "draft", actor, 409,
                                "K4_MODEL_CONCURRENT_UPDATE", request.reason(), idempotencyKey);
                    }
                    recomputeK4Scores(
                            published,
                            riskRepository.scoreUserNosNeedingProjection(
                                    published.version(), K4ScoreBackfillInitializer.CHUNK_SIZE),
                            request.reason().trim(),
                            actor,
                            idempotencyKey.trim());
                    riskMapper.queueModelChange(published.version());
                    auditRequired("K4_MODEL_PUBLISHED", "RISK_SCORE_MODEL", String.valueOf(published.version()), actor,
                            k4AuditDetail(before, published, request.reason(), idempotencyKey));
                    return scoringOverview();
                }));
    }

    public ApiResult<Map<String, Object>> restoreScoringModelDraft(
            String idempotencyKey, RiskScoringModelRestoreRequest request) {
        String actor = authenticatedK4Operator();
        ApiResult<Map<String, Object>> guard = requireK4Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null || request == null || request.modelVersion() == null || request.expectedVersion() == null) {
            String code = guard == null ? "K4_MODEL_RESTORE_INVALID" : guard.getMessage();
            int status = guard == null ? OpsErrorCode.VALIDATION_FAILED.httpStatus() : guard.getCode();
            return rejectK4Write("restoreDraft", "model-history", actor, status, code,
                    request == null ? null : request.reason(), idempotencyKey);
        }
        RiskScoreModelView historical = riskRepository.scoringModel(request.modelVersion()).orElse(null);
        if (historical == null || "draft".equals(historical.state())) {
            return rejectK4Write("restoreDraft", String.valueOf(request.modelVersion()), actor, 404,
                    "K4_MODEL_HISTORY_NOT_FOUND", request.reason(), idempotencyKey);
        }
        if (!validK4ModelSnapshot(historical)) {
            return rejectK4Write("restoreDraft", String.valueOf(request.modelVersion()), actor, 422,
                    "K4_MODEL_SNAPSHOT_INVALID", request.reason(), idempotencyKey);
        }
        return executeK4Write("restoreDraft", String.valueOf(request.modelVersion()), actor,
                request.reason(), idempotencyKey, () -> idempotentCommand("K4_MODEL_RESTORE_DRAFT", idempotencyKey,
                requestHash(String.valueOf(request.modelVersion()), String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    RiskScoringModelDraftRequest restored = new RiskScoringModelDraftRequest(
                            request.expectedVersion(), historical.weights(), historical.inputSources(), historical.scoreMappings(),
                            historical.bandLowMax(), historical.bandHighMin(), historical.autoEscalateScore(),
                            request.reason(), actor);
                    RiskScoreModelView saved = riskRepository.saveScoringModelDraft(
                            request.expectedVersion(), restored, actor).orElse(null);
                    if (saved == null) {
                        return rejectK4Write("restoreDraft", String.valueOf(request.modelVersion()), actor, 409,
                                "K4_MODEL_CONCURRENT_UPDATE", request.reason(), idempotencyKey);
                    }
                    auditRequired("K4_MODEL_HISTORY_RESTORED_TO_DRAFT", "RISK_SCORE_MODEL",
                            String.valueOf(saved.version()), actor,
                            k4AuditDetail(historical, saved, request.reason(), idempotencyKey));
                    return scoringOverview();
                }));
    }

    public ApiResult<Map<String, Object>> recomputeScores(
            String idempotencyKey, RiskScoreBatchCommandRequest request) {
        String actor = authenticatedK4Operator();
        ApiResult<Map<String, Object>> guard = requireK4Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return rejectK4Write("batchRecompute", "batch", actor, guard.getCode(), guard.getMessage(),
                    request == null ? null : request.reason(), idempotencyKey);
        }
        if (request.expectedModelVersion() == null || request.expectedModelVersion() < 1) {
            return rejectK4Write("batchRecompute", "batch", actor, 422,
                    "K4_MODEL_VERSION_REQUIRED", request.reason(), idempotencyKey);
        }
        List<String> requested = canonicalK4ScoreUserOrder(request.userNos());
        ApiResult<Map<String, Object>> legacy = legacyK4BatchReceipt(
                idempotencyKey, requested, request, actor);
        if (legacy != null) return legacy;
        String batchHash = requestHash(String.join(",", requested),
                String.valueOf(request.expectedModelVersion()), request.reason());
        return executeK4Write("batchRecompute", "batch", actor, request.reason(), idempotencyKey, () ->
                idempotentCommand("K4_SCORE_BATCH_RECOMPUTE", idempotencyKey, batchHash, () -> {
                    // The empty-list marker is the original empty intent; only a genuinely new
                    // execution expands the current score-user set and enforces the cap.
                    List<String> targets = requested.isEmpty()
                            ? canonicalK4ScoreUserOrder(riskRepository.scoreUserNos())
                            : requested;
                    if (targets.size() > 1000) {
                        return rejectK4Write("batchRecompute", "batch", actor, 422,
                                "K4_SCORE_BATCH_TOO_LARGE", request.reason(), idempotencyKey);
                    }
                    RiskScoreModelView model = riskRepository.activeScoringModel().orElse(null);
                    if (model == null) {
                        return rejectK4Write("batchRecompute", "batch", actor, 409,
                                "K4_ACTIVE_MODEL_REQUIRED", request.reason(), idempotencyKey);
                    }
                    if (!java.util.Objects.equals(model.version(), request.expectedModelVersion())) {
                        return rejectK4Write("batchRecompute", "batch", actor, 409,
                                "K4_MODEL_VERSION_CONFLICT", request.reason(), idempotencyKey);
                    }
                    List<Map<String, Object>> results = new java.util.ArrayList<>();
                    for (String userNo : targets) {
                        RiskScoreUserView current = riskRepository.findScoreUser(userNo).orElse(null);
                        RiskScoreRawInput input = riskRepository.scoringInput(userNo).orElse(null);
                        if (current == null || input == null) {
                            throw new BizException(404, "SCORE_USER_NOT_FOUND:" + userNo);
                        }
                        K4RiskScorer.ScoreResult score = k4RiskScorer.score(input, model);
                        RiskScoreUserView updated = riskRepository.recomputeScore(
                                userNo, current.rowVersion(), model, score.score(), score.contributions()).orElse(null);
                        if (updated == null) throw new BizException(409, "K4_SCORE_CONCURRENT_UPDATE:" + userNo);
                        K4ScoreEventPublisher.publishScoreUpdated(eventOutboxService, current, updated);
                        results.add(Map.of("userNo", userNo, "before", current.effectiveScore(),
                                "after", updated.effectiveScore(), "modelVersion", model.version()));
                    }
                    auditRequired("K4_SCORE_BATCH_RECOMPUTED", "RISK_SCORE_USER_BATCH", "batch", actor, Map.of(
                            "users", results,
                            "count", results.size(),
                            "reason", request.reason().trim(),
                            "idempotencyKey", idempotencyKey.trim()));
                    return ApiResult.ok(Map.of("count", results.size(), "users", results));
                }));
    }

    @SuppressWarnings("unchecked")
    private ApiResult<Map<String, Object>> legacyK4BatchReceipt(
            String idempotencyKey, List<String> requested, RiskScoreBatchCommandRequest request, String actor) {
        var active = idempotencyService.activeReceipt("K4_SCORE_BATCH_RECOMPUTE", idempotencyKey);
        if (active == null) return null;
        Long adminId = authenticatedK4AdminId();
        if (adminId == null) throw new BizException(409, "K4_SCORE_BATCH_RECEIPT_OWNER_UNPROVEN");
        if (!auditLogService.isK4BatchRecomputeOwner(active.recordId(), "K4_SCORE_BATCH_RECOMPUTE",
                idempotencyKey.trim(), active.requestHash(), adminId)) {
            throw new BizException(409, "K4_SCORE_BATCH_RECEIPT_OWNER_UNPROVEN");
        }
        var recovered = idempotencyService.recoveryResult("K4_SCORE_BATCH_RECOMPUTE",
                idempotencyKey, active.requestHash(), ApiResult.class);
        if (recovered.status() != AdminIdempotencyService.RecoveryStatus.SUCCEEDED
                || recovered.response() == null) {
            throw new BizException(409, "K4_SCORE_BATCH_RECEIPT_UNREADABLE");
        }
        ApiResult<?> receipt = recovered.response();
        List<String> oldTargets = k4ReceiptTargets(receipt);
        if (oldTargets == null) throw new BizException(409, "K4_SCORE_BATCH_RECEIPT_UNREADABLE");
        if (!requested.isEmpty() && !requested.equals(oldTargets)) return null;
        String oldHash = requestHash(String.join(",", oldTargets),
                String.valueOf(request.expectedModelVersion()), request.reason());
        if (!oldHash.equals(active.requestHash())) return null;
        return (ApiResult<Map<String, Object>>) receipt;
    }

    private List<String> k4ReceiptTargets(ApiResult<?> receipt) {
        if (receipt == null || receipt.getCode() != 0
                || !(receipt.getData() instanceof Map<?, ?> data)
                || !(data.get("users") instanceof List<?> users)) return null;
        List<String> targets = new ArrayList<>(users.size());
        for (Object item : users) {
            if (!(item instanceof Map<?, ?> row) || !(row.get("userNo") instanceof String userNo)
                    || !StringUtils.hasText(userNo)) return null;
            targets.add(userNo);
        }
        return canonicalK4ScoreUserOrder(targets);
    }

    public ApiResult<RiskScoreUserView> overrideScore(String userNo, String idempotencyKey, RiskScoreOverrideRequest request) {
        String actor = authenticatedK4Operator();
        String normalized = trimmed(userNo);
        ApiResult<RiskScoreUserView> guard = requireK4Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return rejectK4Write("override", normalized, actor, guard.getCode(), guard.getMessage(),
                    request == null ? null : request.reason(), idempotencyKey);
        }
        Integer score = request.score();
        if (!StringUtils.hasText(normalized) || request.expectedVersion() == null
                || score == null || score < 0 || score > 100) {
            return rejectK4Write("override", normalized, actor, OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "SCORE_OVERRIDE_INVALID", request.reason(), idempotencyKey);
        }
        return executeK4Write("override", normalized, actor, request.reason(), idempotencyKey, () ->
                idempotentCommand("K4_SCORE_OVERRIDE:" + normalized, idempotencyKey,
                requestHash(normalized, String.valueOf(request.expectedVersion()), String.valueOf(score), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "score_user", normalized) > 0) {
                        return rejectK4Write("override", normalized, actor, 409,
                                "OBJECT_LOCKED_BY_A2", request.reason(), idempotencyKey);
                    }
                    RiskScoreUserView before = riskRepository.findScoreUser(normalized).orElse(null);
                    if (before == null) {
                        return rejectK4Write("override", normalized, actor, 404,
                                "SCORE_USER_NOT_FOUND", request.reason(), idempotencyKey);
                    }
                    if (!before.scored()) {
                        return rejectK4Write("override", normalized, actor, 409,
                                K4_SCORE_NOT_YET_SCORED, request.reason(), idempotencyKey);
                    }
                    RiskScoreOverrideView updated = riskRepository.overrideScore(
                            normalized, request.expectedVersion(), score, request.reason().trim(), actor).orElse(null);
                    if (updated == null) {
                        return rejectK4Write("override", normalized, actor, 409,
                                "K4_SCORE_CONCURRENT_UPDATE", request.reason(), idempotencyKey);
                    }
                    RiskScoreUserView scoreUser = riskRepository.findScoreUser(normalized).orElseThrow();
                    auditRequired("K4_SCORE_OVERRIDDEN", "RISK_SCORE_USER", normalized, actor,
                            k4AuditDetail(before, scoreUser, request.reason(), idempotencyKey), "MEDIUM");
                    K4ScoreEventPublisher.publishScoreOverridden(
                            eventOutboxService, scoreUser, request.reason().trim(), actor);
                    return ApiResult.ok(scoreUser);
                }));
    }

    public ApiResult<RiskScoreUserView> recomputeScore(String userNo, String idempotencyKey, RiskScoreCommandRequest request) {
        String actor = authenticatedK4Operator();
        String normalized = trimmed(userNo);
        ApiResult<RiskScoreUserView> guard = requireK4Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return rejectK4Write("recompute", normalized, actor, guard.getCode(), guard.getMessage(),
                    request == null ? null : request.reason(), idempotencyKey);
        }
        if (!StringUtils.hasText(normalized) || request.expectedVersion() == null) {
            return rejectK4Write("recompute", normalized, actor, OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "SCORE_USER_REQUIRED", request.reason(), idempotencyKey);
        }
        return executeK4Write("recompute", normalized, actor, request.reason(), idempotencyKey, () ->
                idempotentCommand("K4_SCORE_RECOMPUTE:" + normalized, idempotencyKey,
                requestHash(normalized, String.valueOf(request.expectedVersion()), request.reason()), () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("K", "score_user", normalized) > 0) {
                        return rejectK4Write("recompute", normalized, actor, 409,
                                "OBJECT_LOCKED_BY_A2", request.reason(), idempotencyKey);
                    }
                    RiskScoreUserView before = riskRepository.findScoreUser(normalized).orElse(null);
                    RiskScoreRawInput input = riskRepository.scoringInput(normalized).orElse(null);
                    RiskScoreModelView model = riskRepository.activeScoringModel().orElse(null);
                    if (before == null || input == null) {
                        return rejectK4Write("recompute", normalized, actor, 404,
                                "SCORE_USER_NOT_FOUND", request.reason(), idempotencyKey);
                    }
                    if (model == null) {
                        return rejectK4Write("recompute", normalized, actor, 409,
                                "K4_ACTIVE_MODEL_REQUIRED", request.reason(), idempotencyKey);
                    }
                    K4RiskScorer.ScoreResult result = k4RiskScorer.score(input, model);
                    RiskScoreUserView updated = riskRepository.recomputeScore(
                            normalized, request.expectedVersion(), model, result.score(), result.contributions()).orElse(null);
                    if (updated == null) {
                        return rejectK4Write("recompute", normalized, actor, 409,
                                "K4_SCORE_CONCURRENT_UPDATE", request.reason(), idempotencyKey);
                    }
                    auditRequired("K4_SCORE_RECOMPUTED", "RISK_SCORE_USER", normalized, actor,
                            k4AuditDetail(before, updated, request.reason(), idempotencyKey));
                    K4ScoreEventPublisher.publishScoreUpdated(eventOutboxService, before, updated);
                    return ApiResult.ok(updated);
                }));
    }

    private <T> ApiResult<T> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason) || reason.trim().length() < 6) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private <T> ApiResult<T> requireK1Command(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int length = StringUtils.hasText(reason) ? reason.trim().length() : 0;
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private <T> ApiResult<T> requireK2Command(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int length = StringUtils.hasText(reason) ? reason.trim().length() : 0;
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private <T> ApiResult<T> requireK3Command(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int length = StringUtils.hasText(reason) ? reason.trim().length() : 0;
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private <T> ApiResult<T> requireK4Command(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(),
                    OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int length = StringUtils.hasText(reason) ? reason.trim().length() : 0;
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private ApiResult<Map<String, Object>> validateK4Draft(
            String idempotencyKey, RiskScoringModelDraftRequest request) {
        ApiResult<Map<String, Object>> guard = requireK4Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        if (request == null || request.expectedVersion() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_VERSION_REQUIRED");
        }
        Map<String, Integer> weightPercentages = request.weightPercentages();
        if (!weightPercentages.keySet().equals(Set.copyOf(K4_DIMENSION_KEYS))
                || weightPercentages.values().stream().anyMatch(value -> value < 0 || value > 100)
                || weightPercentages.values().stream().mapToInt(Integer::intValue).sum() != 100) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_WEIGHTS_INVALID");
        }
        if (request.inputSources() == null
                || !request.inputSources().keySet().equals(Set.copyOf(K4_DIMENSION_KEYS))
                || request.inputSources().values().stream().anyMatch(java.util.Objects::isNull)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_SOURCES_INVALID");
        }
        if (!validK4Mappings(request.scoreMappings())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_MAPPINGS_INVALID");
        }
        if (request.lowMax() == null || request.highMin() == null
                || request.lowMax() < 0 || request.highMin() > 100 || request.lowMax() >= request.highMin()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_BANDS_INVALID");
        }
        if (!validK4EscalationThreshold(request.highMin(), request.autoEscalateScore())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K4_MODEL_ESCALATE_INVALID");
        }
        return null;
    }

    private String k4DraftHash(RiskScoringModelDraftRequest request) {
        List<String> values = new java.util.ArrayList<>();
        values.add(String.valueOf(request.expectedVersion()));
        Map<String, Integer> weights = request.weightPercentages();
        K4_DIMENSION_KEYS.forEach(key -> values.add(key + "=" + weights.get(key)));
        K4_DIMENSION_KEYS.forEach(key -> values.add(key + "=" + request.inputSources().get(key)));
        K4RiskScorer.DEFAULT_MAPPINGS.keySet().stream().sorted()
                .forEach(key -> values.add(key + "=" + request.scoreMappings().get(key)));
        values.add(String.valueOf(request.lowMax()));
        values.add(String.valueOf(request.highMin()));
        values.add(String.valueOf(request.autoEscalateScore()));
        values.add(request.reason());
        return String.join("|", values);
    }

    private boolean validK4Mappings(Map<String, Integer> mappings) {
        if (mappings == null || !mappings.keySet().equals(K4RiskScorer.DEFAULT_MAPPINGS.keySet())
                || mappings.values().stream().anyMatch(java.util.Objects::isNull)) {
            return false;
        }
        for (Map.Entry<String, Integer> entry : mappings.entrySet()) {
            int value = entry.getValue();
            if (entry.getKey().endsWith("Score") && (value < 0 || value > 100)) return false;
            if ("withdraw.largeAmountUsd".equals(entry.getKey()) && (value < 1 || value > 1_000_000)) return false;
            if ("withdraw.baselineMultiplierPct".equals(entry.getKey()) && (value < 100 || value > 1_000)) return false;
            if (Set.of("multiAccount.mediumMin", "multiAccount.highMin",
                            "withdraw.highFrequency24h").contains(entry.getKey())
                    && (value < 1 || value > 100)) return false;
            if ("arbitrage.repeatMin".equals(entry.getKey()) && (value < 2 || value > 100)) return false;
            if (Set.of("account.newDays", "account.matureDays").contains(entry.getKey())
                    && (value < 1 || value > 10_000)) return false;
        }
        return mappings.get("multiAccount.mediumMin") < mappings.get("multiAccount.highMin")
                && mappings.get("account.newDays") < mappings.get("account.matureDays")
                && nonDecreasing(mappings, "multiAccount.mediumScore", "multiAccount.highScore", "multiAccount.fraudScore")
                && nonDecreasing(mappings, "arbitrage.singleScore", "arbitrage.repeatScore", "arbitrage.severeScore")
                && nonDecreasing(mappings, "withdraw.baselineScore", "withdraw.highScore")
                && nonDecreasing(mappings, "account.middleScore", "account.newLargeScore")
                && nonDecreasing(mappings, "anomaly.lowScore", "anomaly.tamperScore");
    }

    private boolean validK4ModelSnapshot(RiskScoreModelView model) {
        return K4RiskScorer.isCurrentModelSnapshot(model);
    }

    private boolean validK4EscalationThreshold(Integer bandHighMin, Integer autoEscalateScore) {
        return bandHighMin != null
                && autoEscalateScore != null
                && autoEscalateScore >= 70
                && autoEscalateScore <= 100
                && autoEscalateScore >= bandHighMin;
    }

    private boolean nonDecreasing(Map<String, Integer> mappings, String... keys) {
        for (int index = 1; index < keys.length; index++) {
            if (mappings.get(keys[index - 1]) > mappings.get(keys[index])) return false;
        }
        return true;
    }

    private String authenticatedK4Operator() {
        return authenticatedK3Operator();
    }

    private Long authenticatedK4AdminId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"ADMIN".equals(details.get("subjectType"))) return null;
        try {
            long id = Long.parseLong(authentication.getName());
            return id > 0 ? id : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private RiskScoreUserView withK4ScoreHistory(RiskScoreUserView user) {
        return new RiskScoreUserView(
                user.userNo(), user.modelScore(), user.effectiveScore(), user.overridden(),
                user.bandLabel(), user.bandTone(), user.modelVersion(), user.rowVersion(),
                user.asOf(), user.updatedText(), user.contributions(),
                riskRepository.scoreHistory(user.userNo(), 20));
    }

    private void recomputeK4Scores(
            RiskScoreModelView model,
            List<String> scoreUsers,
            String reason,
            String operator,
            String idempotencyKey) {
        for (String userNo : canonicalK4ScoreUserOrder(scoreUsers)) {
            RiskScoreUserView current = riskRepository.findScoreUser(userNo)
                    .orElseThrow(() -> new BizException(409, "K4_SCORE_USER_MISSING_DURING_PUBLISH"));
            RiskScoreRawInput input = riskRepository.scoringInput(userNo)
                    .orElseThrow(() -> new BizException(409, "K4_SCORE_INPUT_MISSING_DURING_PUBLISH"));
            K4RiskScorer.ScoreResult score = k4RiskScorer.score(input, model);
            RiskScoreUserView updated = riskRepository.refreshScoreProjection(
                    userNo, current.rowVersion(), model, score.score(), score.contributions()).orElse(null);
            if (updated == null) {
                throw new BizException(409, "K4_SCORE_CONCURRENT_UPDATE_DURING_PUBLISH");
            }
            K4ScoreEventPublisher.publishScoreUpdated(eventOutboxService, current, updated);
        }
    }

    static List<String> canonicalK4ScoreUserOrder(List<String> scoreUsers) {
        if (scoreUsers == null || scoreUsers.isEmpty()) {
            return List.of();
        }
        return scoreUsers.stream()
                .map(value -> value == null ? "" : value.trim())
                .filter(StringUtils::hasText)
                .distinct()
                .sorted()
                .toList();
    }

    private String normalizeK1Param(String key, String rawValue) {
        String value = trimmed(rawValue);
        if ("linkWeight".equals(key)) {
            return normalizeLinkWeight(value);
        }
        int[] range = K1_INTEGER_PARAMS.get(key);
        if (range != null) {
            if (!value.matches("\\d+")) {
                return null;
            }
            try {
                int parsed = Integer.parseInt(value);
                return parsed >= range[0] && parsed <= range[1] ? String.valueOf(parsed) : null;
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        if (K1_DECIMAL_PARAMS.contains(key)) {
            try {
                BigDecimal parsed = new BigDecimal(value);
                if (parsed.compareTo(BigDecimal.ZERO) < 0 || parsed.compareTo(BigDecimal.ONE) > 0) {
                    return null;
                }
                return parsed.stripTrailingZeros().toPlainString();
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireK1StatusAuthority(String targetStatus) {
        if (A2ReplayContext.isReplaying()) {
            return null;
        }
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        String required = K1_STATUS_AUTHORITIES.get(targetStatus);
        boolean allowed = required != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> required.equals(authority.getAuthority()));
        return allowed ? null : ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
    }

    private ApiResult<Map<String, Object>> requireK1Authority(String required) {
        if (A2ReplayContext.isReplaying()) return null;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) return null;
        return authentication.getAuthorities().stream().anyMatch(authority -> required.equals(authority.getAuthority()))
                ? null : ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
    }

    private <T> ApiResult<T> requireK2ActionAuthority(String required) {
        if (A2ReplayContext.isReplaying()) return null;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
        }
        return authentication.getAuthorities().stream().anyMatch(authority -> required.equals(authority.getAuthority()))
                ? null : ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
    }

    private <T> ApiResult<T> requireK3Authority(String required) {
        if (A2ReplayContext.isReplaying()) return null;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
        }
        return authentication.getAuthorities().stream().anyMatch(authority -> required.equals(authority.getAuthority()))
                ? null : ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> idempotentK1(
            String scope, String idempotencyKey, String requestHash,
            java.util.function.Supplier<ApiResult<Map<String, Object>>> action) {
        if (scope.startsWith("K1_CLUSTER_STATUS:") || scope.startsWith("K1_CLUSTER_REVIEW:")) {
            int separator = scope.indexOf(':');
            String suppliedId = scope.substring(separator + 1);
            String actualId = riskRepository.multiAccountClusterState(suppliedId)
                    .map(RiskOpsRepository.MultiAccountClusterState::clusterId).orElse(suppliedId);
            return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBoundTargets(
                    scope, idempotencyKey.trim(), requestHash, ApiResult.class, "risk_k1_read",
                    java.util.List.of(new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                            scope.substring(0, separator), "K1", "cluster", actualId)), (java.util.function.Supplier) action);
        }
        return idempotentCommand(scope, idempotencyKey, requestHash, action);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> idempotentCommand(
            String scope, String idempotencyKey, String requestHash,
            java.util.function.Supplier<ApiResult<T>> action) {
        return (ApiResult<T>) idempotencyService.execute(
                scope, idempotencyKey.trim(), requestHash, ApiResult.class, (java.util.function.Supplier) action);
    }

    private String requestHash(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                digest.update((value == null ? "<null>" : value).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof java.util.Collection<?> values)) return List.of();
        return values.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList();
    }

    private String normalizeIpv4Cidr(String value) {
        String[] parts = trimmed(value).split("/", -1);
        if (parts.length != 2) {
            return null;
        }
        int prefix;
        try {
            prefix = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ex) {
            return null;
        }
        if (prefix < 0 || prefix > 32) {
            return null;
        }
        String[] octets = parts[0].split("\\.", -1);
        if (octets.length != 4) {
            return null;
        }
        long address = 0;
        for (String octet : octets) {
            if (!octet.matches("0|[1-9]\\d{0,2}")) {
                return null;
            }
            int parsed = Integer.parseInt(octet);
            if (parsed > 255) return null;
            address = (address << 8) | parsed;
        }
        long mask = prefix == 0 ? 0L : (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        long network = address & mask;
        return ((network >>> 24) & 255) + "." + ((network >>> 16) & 255) + "."
                + ((network >>> 8) & 255) + "." + (network & 255) + "/" + prefix;
    }

    private boolean futureDate(String value) {
        try {
            return LocalDate.parse(value).isAfter(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(java.time.Instant.now()));
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    private String authenticatedOperator() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated() && StringUtils.hasText(authentication.getName())
                ? authentication.getName().trim()
                : "system";
    }

    private String authenticatedK3Operator() {
        String actor = AdminActorResolver.resolve("system");
        return StringUtils.hasText(actor) ? actor : "system";
    }

    private boolean isFinal(RiskCaseView riskCase) {
        return "FINALIZED".equalsIgnoreCase(riskCase.status())
                || FINAL_DECISIONS.contains(normalizeText(riskCase.decision()));
    }

    private String normalizeDecision(String decision) {
        String normalized = requireText(decision, "RISK_DECISION_REQUIRED").toUpperCase(Locale.ROOT);
        if (!MANUAL_DECISIONS.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported K manual risk decision");
        }
        return normalized;
    }

    private String normalizeSeverity(String severity) {
        String normalized = requireText(severity, "SEVERITY_REQUIRED").toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported K risk severity");
        }
        return normalized;
    }

    private String normalizeRuleAction(String action) {
        String normalized = trimmed(action).toLowerCase(Locale.ROOT);
        return RULE_ACTIONS.contains(normalized) ? normalized : null;
    }

    private String normalizeK3ConfigurableAction(String action) {
        String normalized = trimmed(action).toLowerCase(Locale.ROOT);
        return K3_CONFIGURABLE_ACTIONS.contains(normalized) ? normalized : null;
    }

    private Integer normalizeK3Priority(Integer priority) {
        return priority != null && priority >= 1 && priority <= 100 ? priority : null;
    }

    private boolean k3PriorityConflicts(String excludedRuleId, String dimension, int priority) {
        String canonicalDimension = dimensionMeta(dimension).ruleKey();
        return riskRepository.withdrawRules().stream()
                .filter(rule -> excludedRuleId == null || !excludedRuleId.equals(rule.ruleId()))
                .filter(rule -> !"archived".equalsIgnoreCase(trimmed(rule.state())))
                .filter(rule -> canonicalDimension.equals(dimensionMeta(rule.dimension()).ruleKey()))
                .anyMatch(rule -> rule.priority() != null && rule.priority() == priority);
    }

    private String normalizeRuleState(String state) {
        String normalized = trimmed(state).toLowerCase(Locale.ROOT);
        return RULE_STATES.contains(normalized) ? normalized : null;
    }

    private String sanitizeEvidence(String evidence) {
        if (!StringUtils.hasText(evidence)) {
            return "{}";
        }
        return evidence.length() > 4000 ? evidence.substring(0, 4000) : evidence.trim();
    }

    private int normalizeLimit(Integer limit, int fallback, int max) {
        int value = limit == null ? fallback : limit;
        if (value < 1) {
            return fallback;
        }
        return Math.min(value, max);
    }

    private int normalizePageNum(Integer pageNum) {
        return pageNum == null || pageNum < 1 ? 1 : pageNum;
    }

    private boolean validRuleActionFilter(String action) {
        return !StringUtils.hasText(action) || "all".equalsIgnoreCase(action) || RULE_ACTIONS.contains(action.trim().toLowerCase(Locale.ROOT));
    }

    private String normalizeClusterLayer(String layer) {
        String normalized = trimmed(layer).toLowerCase(Locale.ROOT);
        return CLUSTER_LAYERS.contains(normalized) ? normalized : null;
    }

    private String normalizeLinkWeight(String value) {
        Double device = parseNamedWeight(value, "设备");
        Double payment = parseNamedWeight(value, "支付");
        Double ip = parseNamedWeight(value, "IP");
        if (device == null || payment == null || ip == null) {
            return null;
        }
        if (!validWeight(device) || !validWeight(payment) || !validWeight(ip)) {
            return null;
        }
        if (Math.abs(device + payment + ip - 1.0d) > 0.001d) {
            return null;
        }
        return String.format(Locale.ROOT, "设备 %.2f · 支付 %.2f · IP %.2f", device, payment, ip);
    }

    private Double parseNamedWeight(String value, String label) {
        String text = trimmed(value);
        int labelIndex = text.indexOf(label);
        if (labelIndex < 0) {
            return null;
        }
        String suffix = text.substring(labelIndex + label.length()).trim();
        StringBuilder number = new StringBuilder();
        for (int i = 0; i < suffix.length(); i += 1) {
            char ch = suffix.charAt(i);
            if ((ch >= '0' && ch <= '9') || ch == '.') {
                number.append(ch);
                continue;
            }
            if (!number.isEmpty()) {
                break;
            }
        }
        if (number.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(number.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private boolean validWeight(double value) {
        return value >= 0d && value <= 1d;
    }

    private String normalizeArbitrageParam(String key, String value) {
        return switch (key) {
            case "trialCycleThreshold" -> normalizeTrialCycleThreshold(value);
            case "welcomeGiftAnomalyThreshold" -> normalizeWelcomeGiftThreshold(value);
            case "leaderboardVelocityMultiplier" -> normalizeLeaderboardThreshold(value);
            case "otpGate.resendSeconds" -> normalizeBoundedInteger(value, 30, 300);
            case "otpGate.dayLimit" -> normalizeBoundedInteger(value, 5, 50);
            case "otpGate.otpTtlSeconds" -> normalizeOtpTtlSeconds(value);
            case "otpGate.maxVerifyAttempts" -> normalizeBoundedInteger(value, 1, 10);
            case "captchaGate.alwaysScenes" -> normalizeCaptchaScenes(value);
            case "captchaGate.afterSends" -> normalizeBoundedInteger(value, 0, 50);
            default -> "";
        };
    }

    private String normalizeBoundedInteger(String value, int min, int max) {
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed >= min && parsed <= max ? String.valueOf(parsed) : "";
        } catch (NumberFormatException ex) {
            return "";
        }
    }

    private String normalizeOtpTtlSeconds(String value) {
        String normalized = normalizeBoundedInteger(value, 60, 900);
        if (!StringUtils.hasText(normalized)) {
            return "";
        }
        int seconds = Integer.parseInt(normalized);
        return seconds % 60 == 0 ? normalized : "";
    }

    private String normalizeCaptchaScenes(String value) {
        Set<String> scenes = Set.of("register", "login", "reset");
        Set<String> requested = List.of(value.toLowerCase(Locale.ROOT).split(","))
                .stream()
                .map(String::trim)
                .filter(StringUtils::hasText)
                .collect(Collectors.toSet());
        if (requested.isEmpty() || !scenes.containsAll(requested)) {
            return "";
        }
        return List.of("register", "login", "reset").stream()
                .filter(requested::contains)
                .collect(Collectors.joining(","));
    }

    private RiskArbitrageParamView withCanonicalOtpValue(RiskArbitrageParamView param) {
        String configKey = OTP_CANONICAL_CONFIG_KEYS.get(param.key());
        if (configKey == null) {
            return param;
        }
        Optional<String> configured = configFacade.activeValue(configKey);
        if (configured.isEmpty()) {
            return param;
        }
        String value = canonicalOtpValue(param.key(), configured.get());
        return new RiskArbitrageParamView(param.key(), param.name(), value, param.sub(), param.note(), param.version());
    }

    private String canonicalOtpValue(String key, String value) {
        if ("otpGate.otpTtlSeconds".equals(key)) {
            String minutes = normalizeBoundedInteger(value, 1, 15);
            if (!StringUtils.hasText(minutes)) throw new BizException(503, "K2_OTP_CANONICAL_INVALID");
            value = String.valueOf(Integer.parseInt(minutes) * 60);
        }
        String normalized = normalizeArbitrageParam(key, value);
        if (!StringUtils.hasText(normalized)) throw new BizException(503, "K2_OTP_CANONICAL_INVALID");
        return normalized;
    }

    private void persistCanonicalOtpValue(String key, String value) {
        String configKey = OTP_CANONICAL_CONFIG_KEYS.get(key);
        if (configKey == null) {
            return;
        }
        String canonicalValue = "otpGate.otpTtlSeconds".equals(key)
                ? String.valueOf(Integer.parseInt(value) / 60)
                : value;
        String valueType = "captchaGate.alwaysScenes".equals(key) ? "STRING" : "NUMBER";
        configFacade.upsertAdminValue(configKey, canonicalValue, valueType, "auth-risk", "K2 OTP gate canonical configuration");
    }

    private String normalizeWithdrawRuleCondition(String dimension, String value) {
        String condition = stripRuleActionSuffix(trimmed(value)).replace("，", ",");
        return switch (trimmed(dimension)) {
            case "金额", "largeAmountUsdt", "amount" -> normalizeK3AmountRule(condition);
            case "速度", "velocity24h", "velocity" -> normalizeK3VelocityRule(condition);
            case "新账户", "newAccountProtectDays", "accountAge" -> normalizeK3NewAccountRule(condition);
            case "地址信誉", "addressReputationSource", "addressReputation" -> normalizeK3AddressReputationRule(condition);
            default -> "";
        };
    }

    private String stripRuleActionSuffix(String value) {
        int idx = value.indexOf("->");
        if (idx < 0) {
            idx = value.indexOf("→");
        }
        return idx >= 0 ? value.substring(0, idx).trim() : value.trim();
    }

    private String normalizeK3AmountRule(String value) {
        Matcher matcher = K3_AMOUNT_RULE.matcher(value);
        if (!matcher.matches()) {
            return "";
        }
        int amount = parseMoney(matcher.group(2), -1);
        if (amount < 100 || amount > 50_000) {
            return "";
        }
        return "单笔 " + matcher.group(1) + " $" + formatMoney(amount);
    }

    private String normalizeK3VelocityRule(String value) {
        Matcher matcher = K3_VELOCITY_RULE.matcher(value);
        if (!matcher.matches()) {
            return "";
        }
        int count = parseInt(matcher.group(2), -1);
        int amount = parseMoney(matcher.group(4), -1);
        if (count < 1 || count > 20 || amount < 500 || amount > 50_000) {
            return "";
        }
        return "24h " + matcher.group(1) + " " + count + " 笔 或 " + matcher.group(3) + " $" + formatMoney(amount);
    }

    private String normalizeK3NewAccountRule(String value) {
        Matcher matcher = K3_NEW_ACCOUNT_RULE.matcher(value);
        if (!matcher.matches()) {
            return "";
        }
        int days = parseInt(matcher.group(2), -1);
        if (days < 0 || days > 30) {
            return "";
        }
        return "注册 " + matcher.group(1) + " " + days + " 天";
    }

    private String normalizeK3AddressReputationRule(String value) {
        return K3AddressReputationRuleConfig.parse(value)
                .map(K3AddressReputationRuleConfig::canonicalCondition)
                .orElse("");
    }

    private String normalizeTrialCycleThreshold(String value) {
        Matcher matcher = K2_TRIAL_THRESHOLD.matcher(value);
        if (!matcher.matches()) {
            return "";
        }
        int count = parseInt(matcher.group(2), -1);
        int days = parseInt(matcher.group(3), -1);
        if (count < 2 || count > 10 || days < 7 || days > 60) {
            return "";
        }
        return matcher.group(1) + " " + count + " 次 / " + days + " 天";
    }

    private boolean retiredWelcomeGiftScope(String key, String value) {
        if (!"welcomeGiftAnomalyThreshold".equals(key)) return false;
        Matcher matcher = K2_WELCOME_GIFT_THRESHOLD.matcher(value.trim());
        return matcher.matches() && Set.of("手机号", "设备").contains(matcher.group(3));
    }

    private String normalizeWelcomeGiftThreshold(String value) {
        Matcher matcher = K2_WELCOME_GIFT_THRESHOLD.matcher(value);
        if (!matcher.matches()) {
            return "";
        }
        int count = parseInt(matcher.group(2), -1);
        if (count < 1 || count > 5) {
            return "";
        }
        return matcher.group(1) + " " + count + " 笔 / " + matcher.group(3);
    }

    private String normalizeLeaderboardThreshold(String value) {
        Matcher matcher = K2_LEADERBOARD_THRESHOLD.matcher(value.replace("X", "x"));
        if (!matcher.matches()) {
            return "";
        }
        int multiplier = parseInt(matcher.group(2), -1);
        if (multiplier < 2 || multiplier > 20) {
            return "";
        }
        return matcher.group(1) + " " + multiplier + "x " + matcher.group(3);
    }

    private int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private int parseMoney(String value, int fallback) {
        try {
            return Integer.parseInt(value.replace(",", ""));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private String formatMoney(int value) {
        return String.format(Locale.US, "%,d", value);
    }

    private String nextRiskCaseNo(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
    }

    private int riskScore(String severity) {
        return switch (severity) {
            case "CRITICAL" -> 95;
            case "HIGH" -> 88;
            case "MEDIUM" -> 72;
            default -> 55;
        };
    }

    private String normalizeText(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    private String addressReputationCacheKey(String chain, String address) {
        String normalizedChain = trimmed(chain).toUpperCase(Locale.ROOT);
        String normalizedAddress = trimmed(address);
        if (("USDT-ERC20".equals(normalizedChain) || "ERC20".equals(normalizedChain))
                && normalizedAddress.matches("^0x[0-9a-fA-F]{40}$")) {
            normalizedAddress = normalizedAddress.toLowerCase(Locale.ROOT);
        }
        return normalizedChain + "|" + normalizedAddress;
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String operator(String operator) {
        return StringUtils.hasText(operator) ? operator.trim() : "system";
    }

    private List<RiskRuleDimensionView> dimensions(List<RiskRuleView> rules) {
        return rules.stream()
                .map(rule -> {
                    DimensionMeta meta = dimensionMeta(rule.dimension());
                    return new RiskRuleDimensionView(
                            meta.ruleKey(),
                            rule.ruleId(),
                            meta.name(),
                            rule.conditionText(),
                            "",
                            meta.note(),
                            rule.action(),
                            meta.note(),
                            meta.icon(),
                            rule.priority(),
                            rule.version());
                })
                .sorted(Comparator
                        .comparingInt((RiskRuleDimensionView v) -> dimensionMeta(v.ruleKey()).sortOrder())
                        .thenComparing(RiskRuleDimensionView::ruleId))
                .toList();
    }

    private DimensionMeta dimensionMeta(String dimension) {
        String normalized = trimmed(dimension);
        return K3_DIMENSION_META.getOrDefault(normalized, new DimensionMeta(
                normalized,
                StringUtils.hasText(normalized) ? normalized : "自定义规则",
                "由 nx_admin_risk_withdraw_rule 配置",
                "card",
                9));
    }

    private String configuredParamValue(List<RiskArbitrageParamView> params, String key) {
        return params.stream()
                .filter(param -> key.equals(param.key()))
                .map(RiskArbitrageParamView::value)
                .filter(StringUtils::hasText)
                .findFirst()
                .orElse("");
    }

    private String nextRuleId() {
        return "WR-C" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase(Locale.ROOT);
    }

    private void audit(String action, String resourceType, String resourceId, Long userId, String operator, Map<String, Object> detail) {
        auditLogService.record(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .userId(userId)
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private void auditRequired(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditRequired(action, resourceType, resourceId, operator, detail, "HIGH");
    }

    private void auditRequired(
            String action, String resourceType, String resourceId, String operator,
            Map<String, Object> detail, String riskLevel) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel(riskLevel)
                .detail(detail)
                .build());
    }

    private <T> ApiResult<T> rejectK3Write(
            String operation,
            String resourceId,
            String actor,
            int status,
            String reasonCode,
            String requestReason,
            String idempotencyKey) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operation", operation);
        detail.put("reasonCode", reasonCode);
        detail.put("requestReason", trimmed(requestReason));
        detail.put("idempotencyKey", trimmed(idempotencyKey));
        detail.put("businessDataChanged", false);
        auditLogService.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                .action("K3_WITHDRAW_RULE_WRITE_REJECTED")
                .resourceType("WITHDRAW_RULE")
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(actor)
                .result("REJECTED")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
        return ApiResult.fail(status, reasonCode);
    }

    /**
     * T11 K3 relaxation gate: only a direction that can amplify fund outflow is checked,
     * against the current exact B1 ratio and redline. No future volume is forecast and no
     * Δ is added, so the check is the current coverage ratio versus the redline. A blocked
     * write keeps every rule, version and business fact unchanged; the rejection audit
     * commits independently and the exception fails the idempotency claim, so the same key
     * can be retried once coverage recovers (same contract as the K1 release-parameter gate).
     */
    private void requireK3CoveragePrecheck(
            String operation, String resourceId, String actor, String requestReason, String idempotencyKey) {
        TreasuryCoverageSnapshot coverage;
        try {
            coverage = coverageFacade.snapshot();
        } catch (RuntimeException unavailable) {
            rejectK3Coverage(operation, resourceId, actor, OpsErrorCode.COVERAGE_UNAVAILABLE.httpStatus(),
                    "K3_COVERAGE_UNAVAILABLE", requestReason, idempotencyKey, null);
            return;
        }
        if (coverage == null || !coverage.reliable()
                || coverage.coverageRatio() == null || coverage.redlinePct() == null
                || coverage.coverageRatio().signum() < 0 || coverage.redlinePct().signum() <= 0) {
            rejectK3Coverage(operation, resourceId, actor, OpsErrorCode.COVERAGE_UNAVAILABLE.httpStatus(),
                    "K3_COVERAGE_UNAVAILABLE", requestReason, idempotencyKey, coverage);
            return;
        }
        if (coverage.redlineBreached()) {
            rejectK3Coverage(operation, resourceId, actor,
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name(), requestReason, idempotencyKey, coverage);
        }
    }

    private void rejectK3Coverage(
            String operation, String resourceId, String actor, int status, String reasonCode,
            String requestReason, String idempotencyKey, TreasuryCoverageSnapshot coverage) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operation", operation);
        detail.put("reasonCode", reasonCode);
        detail.put("requestReason", trimmed(requestReason));
        detail.put("idempotencyKey", trimmed(idempotencyKey));
        detail.put("businessDataChanged", false);
        if (coverage != null) {
            detail.put("coverageRatio", coverage.coverageRatio());
            detail.put("coverageRedlinePct", coverage.redlinePct());
            detail.put("coverageReliable", coverage.reliable());
            detail.put("coverageRedlineBreached", coverage.redlineBreached());
        }
        auditLogService.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                .action("K3_WITHDRAW_RULE_WRITE_REJECTED")
                .resourceType("WITHDRAW_RULE")
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(actor)
                .result("REJECTED")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
        throw new BizException(status, reasonCode);
    }

    /**
     * A 'pass' rule never participates in the evaluator, so disabling it changes nothing.
     * The only transition that removes an effective restriction is active → paused.
     */
    private boolean k3RuleStateChangeRelaxes(RiskRuleView before, String afterState) {
        if (before == null || !"paused".equals(afterState)) {
            return false;
        }
        if (!"active".equalsIgnoreCase(trimmed(before.state()))) {
            return false;
        }
        return k3ActionSeverity(before.action()) != 0;
    }

    /**
     * Active rules drive D2 immediately. Paused rules were active before, so relaxing their
     * stored configuration while paused is the same relaxation when they are re-enabled;
     * gating it here closes the pause → edit → enable path. Drafts have no current effect
     * and activation only adds a restriction, so they are not gated.
     */
    private boolean k3RuleUpdateRelaxes(RiskRuleView before, String afterCondition, String afterAction) {
        String state = trimmed(before.state()).toLowerCase(Locale.ROOT);
        if (!"active".equals(state) && !"paused".equals(state)) {
            return false;
        }
        int beforeSeverity = k3ActionSeverity(before.action());
        int afterSeverity = k3ActionSeverity(afterAction);
        // A pass rule never participates in the evaluator. Changing or keeping 'pass' cannot
        // remove a restriction; turning it into delay/manual/freeze only adds one.
        if (beforeSeverity == 0) {
            return false;
        }
        if (beforeSeverity < 0 || afterSeverity < 0) {
            return true;
        }
        K3TriggerRelation relation = k3TriggerRelation(before.dimension(), before.conditionText(), afterCondition);
        // Only "not fewer triggers with no weaker action" is provably not a relaxation.
        // Mixed or unparsable changes are treated as relaxation (gate) rather than guessed.
        return afterSeverity < beforeSeverity
                || relation == K3TriggerRelation.AFTER_SUBSET
                || relation == K3TriggerRelation.INCOMPARABLE;
    }

    private int k3ActionSeverity(String action) {
        return K3_ACTION_SEVERITY.getOrDefault(trimmed(action).toLowerCase(Locale.ROOT), -1);
    }

    /**
     * Compares the withdrawal set that triggers the rule. AFTER_SUBSET means the new
     * configuration triggers on fewer withdrawals (relaxation); AFTER_SUPERSET means more
     * (tightening). Operator strictness is part of the set: >= covers >, <= covers <.
     */
    private K3TriggerRelation k3TriggerRelation(String dimension, String beforeCondition, String afterCondition) {
        String before = k3ConditionCore(beforeCondition);
        String after = k3ConditionCore(afterCondition);
        return switch (k3RuleDimension(dimension)) {
            case AMOUNT -> {
                Matcher beforeMatch = K3_AMOUNT_RULE.matcher(before);
                Matcher afterMatch = K3_AMOUNT_RULE.matcher(after);
                yield beforeMatch.matches() && afterMatch.matches()
                        ? k3LowerBoundRelation(
                                parseMoney(beforeMatch.group(2), -1), ">=".equals(beforeMatch.group(1)),
                                parseMoney(afterMatch.group(2), -1), ">=".equals(afterMatch.group(1)))
                        : K3TriggerRelation.INCOMPARABLE;
            }
            case VELOCITY -> {
                Matcher beforeMatch = K3_VELOCITY_RULE.matcher(before);
                Matcher afterMatch = K3_VELOCITY_RULE.matcher(after);
                yield beforeMatch.matches() && afterMatch.matches()
                        ? k3UnionRelation(
                                k3LowerBoundRelation(
                                        parseInt(beforeMatch.group(2), -1), ">=".equals(beforeMatch.group(1)),
                                        parseInt(afterMatch.group(2), -1), ">=".equals(afterMatch.group(1))),
                                k3LowerBoundRelation(
                                        parseMoney(beforeMatch.group(4), -1), ">=".equals(beforeMatch.group(3)),
                                        parseMoney(afterMatch.group(4), -1), ">=".equals(afterMatch.group(3))))
                        : K3TriggerRelation.INCOMPARABLE;
            }
            case NEW_ACCOUNT -> {
                Matcher beforeMatch = K3_NEW_ACCOUNT_RULE.matcher(before);
                Matcher afterMatch = K3_NEW_ACCOUNT_RULE.matcher(after);
                yield beforeMatch.matches() && afterMatch.matches()
                        ? k3UpperBoundRelation(
                                parseInt(beforeMatch.group(2), -1), "<=".equals(beforeMatch.group(1)),
                                parseInt(afterMatch.group(2), -1), "<=".equals(afterMatch.group(1)))
                        : K3TriggerRelation.INCOMPARABLE;
            }
            case ADDRESS -> {
                Optional<K3AddressReputationRuleConfig> beforeConfig = K3AddressReputationRuleConfig.parse(before);
                Optional<K3AddressReputationRuleConfig> afterConfig = K3AddressReputationRuleConfig.parse(after);
                yield beforeConfig.isPresent() && afterConfig.isPresent()
                        ? k3AddressRelation(beforeConfig.get(), afterConfig.get())
                        : K3TriggerRelation.INCOMPARABLE;
            }
            case UNKNOWN -> K3TriggerRelation.INCOMPARABLE;
        };
    }

    private K3TriggerRelation k3LowerBoundRelation(
            int beforeThreshold, boolean beforeInclusive, int afterThreshold, boolean afterInclusive) {
        if (beforeThreshold < 0 || afterThreshold < 0) {
            return K3TriggerRelation.INCOMPARABLE;
        }
        if (afterThreshold < beforeThreshold) return K3TriggerRelation.AFTER_SUPERSET;
        if (afterThreshold > beforeThreshold) return K3TriggerRelation.AFTER_SUBSET;
        if (afterInclusive && !beforeInclusive) return K3TriggerRelation.AFTER_SUPERSET;
        if (!afterInclusive && beforeInclusive) return K3TriggerRelation.AFTER_SUBSET;
        return K3TriggerRelation.EQUAL;
    }

    private K3TriggerRelation k3UpperBoundRelation(
            int beforeThreshold, boolean beforeInclusive, int afterThreshold, boolean afterInclusive) {
        if (beforeThreshold < 0 || afterThreshold < 0) {
            return K3TriggerRelation.INCOMPARABLE;
        }
        if (afterThreshold > beforeThreshold) return K3TriggerRelation.AFTER_SUPERSET;
        if (afterThreshold < beforeThreshold) return K3TriggerRelation.AFTER_SUBSET;
        if (afterInclusive && !beforeInclusive) return K3TriggerRelation.AFTER_SUPERSET;
        if (!afterInclusive && beforeInclusive) return K3TriggerRelation.AFTER_SUBSET;
        return K3TriggerRelation.EQUAL;
    }

    /** The velocity rule matches on count OR sum, so the union moves only when both arms do. */
    private K3TriggerRelation k3UnionRelation(K3TriggerRelation count, K3TriggerRelation sum) {
        if (count == K3TriggerRelation.INCOMPARABLE || sum == K3TriggerRelation.INCOMPARABLE) {
            return K3TriggerRelation.INCOMPARABLE;
        }
        if (count == sum) return count;
        if (count == K3TriggerRelation.EQUAL) return sum;
        if (sum == K3TriggerRelation.EQUAL) return count;
        return K3TriggerRelation.INCOMPARABLE;
    }

    private K3TriggerRelation k3AddressRelation(
            K3AddressReputationRuleConfig before, K3AddressReputationRuleConfig after) {
        if (before.source() == after.source()) {
            return before.source() == K3AddressReputationRuleConfig.Source.INTERNAL
                    ? K3TriggerRelation.EQUAL
                    : k3AddressThresholdRelation(before.lowThreshold(), after.lowThreshold());
        }
        if (before.source() == K3AddressReputationRuleConfig.Source.INTERNAL
                && after.source() == K3AddressReputationRuleConfig.Source.COMBINED) {
            return K3TriggerRelation.AFTER_SUPERSET;
        }
        if (before.source() == K3AddressReputationRuleConfig.Source.COMBINED
                && after.source() == K3AddressReputationRuleConfig.Source.INTERNAL) {
            return K3TriggerRelation.AFTER_SUBSET;
        }
        if (before.source() == K3AddressReputationRuleConfig.Source.THIRD_PARTY
                && after.source() == K3AddressReputationRuleConfig.Source.COMBINED) {
            // after = internal ∪ (score < afterThreshold), before = (score < beforeThreshold).
            // It is a superset only when the third-party arm does not shrink: the added
            // internal arm cannot be assumed to cover the lost third-party range.
            return after.lowThreshold().compareTo(before.lowThreshold()) >= 0
                    ? K3TriggerRelation.AFTER_SUPERSET
                    : K3TriggerRelation.INCOMPARABLE;
        }
        // internal <-> third-party and combined -> third-party are data-dependent.
        return K3TriggerRelation.INCOMPARABLE;
    }

    private K3TriggerRelation k3AddressThresholdRelation(BigDecimal before, BigDecimal after) {
        int comparison = after.compareTo(before);
        if (comparison < 0) return K3TriggerRelation.AFTER_SUBSET;
        if (comparison > 0) return K3TriggerRelation.AFTER_SUPERSET;
        return K3TriggerRelation.EQUAL;
    }

    private K3RuleDimension k3RuleDimension(String dimension) {
        String actual = trimmed(dimension).toLowerCase(Locale.ROOT);
        if (k3Dimension(actual, "金额", "amount", "largeamountusdt")) return K3RuleDimension.AMOUNT;
        if (k3Dimension(actual, "速度", "velocity", "velocity24h")) return K3RuleDimension.VELOCITY;
        if (k3Dimension(actual, "新账户", "accountage", "newaccount", "newaccountprotectdays")) {
            return K3RuleDimension.NEW_ACCOUNT;
        }
        if (k3Dimension(actual, "地址信誉", "address", "addressreputation", "addressreputationsource")) {
            return K3RuleDimension.ADDRESS;
        }
        return K3RuleDimension.UNKNOWN;
    }

    private boolean k3Dimension(String actual, String... candidates) {
        for (String candidate : candidates) {
            if (actual.equals(candidate) || actual.contains(candidate)) return true;
        }
        return false;
    }

    private String k3ConditionCore(String value) {
        String text = trimmed(value).replace('，', ',');
        int arrow = text.indexOf("->");
        if (arrow < 0) arrow = text.indexOf('→');
        return arrow < 0 ? text : text.substring(0, arrow).trim();
    }

    private enum K3RuleDimension { AMOUNT, VELOCITY, NEW_ACCOUNT, ADDRESS, UNKNOWN }

    private enum K3TriggerRelation { AFTER_SUBSET, EQUAL, AFTER_SUPERSET, INCOMPARABLE }

    private <T> ApiResult<T> rejectK4Write(
            String operation,
            String resourceId,
            String actor,
            int status,
            String reasonCode,
            String requestReason,
            String idempotencyKey) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operation", operation);
        detail.put("reasonCode", reasonCode);
        detail.put("requestReason", trimmed(requestReason));
        detail.put("idempotencyKey", trimmed(idempotencyKey));
        detail.put("businessDataChanged", false);
        boolean userScoped = "override".equals(operation) || "recompute".equals(operation)
                || "batchRecompute".equals(operation);
        String resourceType = "batchRecompute".equals(operation)
                ? "RISK_SCORE_USER_BATCH" : userScoped ? "RISK_SCORE_USER" : "RISK_SCORE_MODEL";
        auditLogService.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                .action("K4_RISK_SCORING_WRITE_REJECTED")
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(actor)
                .result("REJECTED")
                .riskLevel("override".equals(operation) ? "MEDIUM" : "HIGH")
                .detail(detail)
                .build());
        return ApiResult.fail(status, reasonCode);
    }

    private <T> ApiResult<T> executeK4Write(
            String operation,
            String resourceId,
            String actor,
            String requestReason,
            String idempotencyKey,
            Supplier<ApiResult<T>> command) {
        RuntimeException failure = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return command.get();
            } catch (PessimisticLockingFailureException transientLockFailure) {
                failure = transientLockFailure;
                if (attempt < 2) {
                    continue;
                }
            } catch (RuntimeException nonRetryableFailure) {
                failure = nonRetryableFailure;
            }

            if (failure != null) {
                break;
            }
        }
        if (failure != null) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("operation", operation);
            detail.put("failureType", failure.getClass().getSimpleName());
            detail.put("requestReason", trimmed(requestReason));
            detail.put("idempotencyKey", trimmed(idempotencyKey));
            detail.put("businessDataChanged", false);
            boolean userScoped = "override".equals(operation) || "recompute".equals(operation)
                    || "batchRecompute".equals(operation);
            String resourceType = "batchRecompute".equals(operation)
                    ? "RISK_SCORE_USER_BATCH" : userScoped ? "RISK_SCORE_USER" : "RISK_SCORE_MODEL";
            try {
                auditLogService.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                        .action("K4_RISK_SCORING_WRITE_FAILED")
                        .resourceType(resourceType)
                        .resourceId(resourceId)
                        .bizNo(resourceId)
                        .actorType("ADMIN")
                        .actorUsername(actor)
                        .result("FAILED")
                        .riskLevel("override".equals(operation) ? "MEDIUM" : "HIGH")
                        .detail(detail)
                        .build());
            } catch (RuntimeException ignored) {
                failure.addSuppressed(ignored);
            }
            throw failure;
        }
        throw new IllegalStateException("K4 write ended without a result");
    }

    private static Map<String, Object> k4AuditDetail(
            Object before, Object after, String reason, String idempotencyKey) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("before", before);
        detail.put("after", after);
        detail.put("reason", reason == null ? "" : reason.trim());
        detail.put("idempotencyKey", idempotencyKey == null ? "" : idempotencyKey.trim());
        return detail;
    }

    private static Map<String, Object> k1ParamSnapshot(String key, String value) {
        return Map.of("exists", true, "key", key, "value", value);
    }

    private static Map<String, Object> k3RuleSnapshot(RiskRuleView rule) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("ruleId", rule.ruleId());
        snapshot.put("dimension", rule.dimension());
        snapshot.put("conditionText", rule.conditionText());
        snapshot.put("action", rule.action());
        snapshot.put("state", rule.state());
        snapshot.put("priority", rule.priority());
        snapshot.put("version", rule.version());
        return snapshot;
    }

    private static Map<String, Object> k2ParamSnapshot(RiskArbitrageParamView param) {
        return Map.of(
                "key", param.key(),
                "name", param.name(),
                "value", param.value(),
                "sub", param.sub(),
                "note", param.note(),
                "version", param.version());
    }

    private static Map<String, Object> k2RowSnapshot(RiskArbitrageRowView row) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("rowId", row.rowId());
        snapshot.put("viewKey", row.viewKey());
        snapshot.put("clusterId", row.clusterId() == null ? "" : row.clusterId());
        snapshot.put("cells", row.cells());
        snapshot.put("level", row.level());
        snapshot.put("actions", row.actions());
        snapshot.put("disposition", row.disposition() == null ? "" : row.disposition());
        snapshot.put("version", row.version());
        snapshot.put("clusterStatus", row.clusterStatus() == null ? "" : row.clusterStatus());
        snapshot.put("clusterVersion", row.clusterVersion() == null ? -1L : row.clusterVersion());
        return snapshot;
    }

    private static Map<String, Object> k1WhitelistSnapshot(
            String cidr, RiskOpsRepository.IpWhitelistState state) {
        if (state == null) return Map.of("exists", false, "cidr", cidr);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("exists", true);
        snapshot.put("cidr", state.cidr());
        snapshot.put("note", state.note());
        snapshot.put("expireText", state.expireText());
        snapshot.put("active", state.active());
        snapshot.put("operator", state.operator());
        return snapshot;
    }

    private record DimensionMeta(
            String ruleKey,
            String name,
            String note,
            String icon,
            int sortOrder
    ) {
    }

    private record K2ActionSpec(
            String requiredRowAction,
            String disposition,
            String auditAction,
            String requiredAuthority
    ) {
    }

    private record K2ViewSpec(
            String key,
            String label,
            String sub,
            List<String> head,
            String note
    ) {
    }

    @Override
    public String domain() {
        return "K";
    }

    private <T> ApiResult<T> delegatedDirectExecutionGuard(
            String operation, String resourceType, String resourceId) {
        if (A2ReplayContext.isReplaying()) {
            return null;
        }
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Set<String> authorities = authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .collect(Collectors.toSet());
        if (!authorities.contains("platform_a2_proposal_create")
                || authorities.contains("platform_a2_operation_approve")) {
            return null;
        }
        String safeResourceId = resourceId == null ? "" : resourceId;
        auditLogService.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                .action("A2_DIRECT_EXECUTION_REJECTED")
                .resourceType(resourceType)
                .resourceId(safeResourceId)
                .bizNo(safeResourceId)
                .actorType("ADMIN")
                .actorUsername(String.valueOf(authentication.getName()))
                .result("REJECTED")
                .riskLevel("HIGH")
                .detail(Map.of(
                        "operation", operation,
                        "target", safeResourceId,
                        "reason", "A2_PROPOSAL_REQUIRED",
                        "businessDataChanged", false))
                .build());
        return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "A2_PROPOSAL_REQUIRED");
    }

    @Override
    @Transactional
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        String operator = ctx.operator();
        String reason = ctx.reason();
        String idem = ctx.idempotencyKey();
        switch (cmd.op()) {
            case "k1_cluster_freeze", "k1_cluster_release", "k1_cluster_cleared", "k1_cluster_flag" -> {
                String status = switch (cmd.op()) {
                    case "k1_cluster_freeze" -> "frozen";
                    case "k1_cluster_release" -> "released";
                    case "k1_cluster_cleared" -> "cleared";
                    default -> "flagged";
                };
                RiskClusterStatusRequest req = new RiskClusterStatusRequest(
                        status, reason, operator, longVal(p, "expectedVersion"));
                return updateMultiAccountClusterStatus(str(p, "clusterId"), idem, req);
            }
            case "k2_row_flag", "k2_row_blockgift", "k2_row_boardflag", "k2_row_freeze" -> {
                String action = switch (cmd.op()) {
                    case "k2_row_flag" -> "mark";
                    case "k2_row_blockgift" -> "block-gift";
                    case "k2_row_boardflag" -> "board-flag";
                    default -> "freeze-cluster";
                };
                RiskArbitrageActionRequest req = new RiskArbitrageActionRequest(
                        reason, operator, longVal(p, "expectedVersion"), longVal(p, "clusterExpectedVersion"));
                return executeArbitrageAction(str(p, "rowId"), action, idem, req);
            }
            case "k3_rule_create" -> {
                RiskRuleCreateRequest req = new RiskRuleCreateRequest(
                        str(p, "dimension"),
                        str(p, "conditionText"),
                        str(p, "action"),
                        reason, operator);
                return createWithdrawRule(idem, req);
            }
            case "k3_rule_toggle" -> {
                RiskRuleStatusRequest req = new RiskRuleStatusRequest(str(p, "state"), reason, operator);
                return updateWithdrawRuleState(str(p, "ruleId"), idem, req);
            }
            case "k3_rule_archive" -> {
                RiskRuleStatusRequest req = new RiskRuleStatusRequest("archived", reason, operator);
                return updateWithdrawRuleState(str(p, "ruleId"), idem, req);
            }
            case "k4_user_override" -> {
                RiskScoreOverrideRequest req = new RiskScoreOverrideRequest(intVal(p, "score"), reason, operator);
                return overrideScore(str(p, "userNo"), idem, req);
            }
            case "k4_user_recompute" -> {
                RiskScoreCommandRequest req = new RiskScoreCommandRequest(reason, operator);
                return recomputeScore(str(p, "userNo"), idem, req);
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

    private static Long longVal(Map<String, Object> params, String key) {
        Object value = params.get(key);
        if (value instanceof Number number) return number.longValue();
        if (value == null) return null;
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
