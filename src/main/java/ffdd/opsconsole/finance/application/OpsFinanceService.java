package ffdd.opsconsole.finance.application;


import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.facade.RiskDisclosureGateFacade;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.finance.domain.DepositAggregateView;
import ffdd.opsconsole.finance.domain.DepositBinRiskView;
import ffdd.opsconsole.finance.domain.DepositCardRiskParamView;
import ffdd.opsconsole.finance.domain.DepositChannelView;
import ffdd.opsconsole.finance.domain.DepositChargebackView;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.domain.DepositOpsRepository;
import ffdd.opsconsole.finance.domain.DepositReconciliationRowView;
import ffdd.opsconsole.finance.domain.WithdrawalOrderRepository;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.dto.WithdrawalReviewView;
import ffdd.opsconsole.finance.dto.TopupCommandRequest;
import ffdd.opsconsole.finance.dto.WithdrawalParamUpdateRequest;
import ffdd.opsconsole.finance.dto.WithdrawalLimitsUpdateRequest;
import ffdd.opsconsole.finance.dto.D2LateConflict;
import ffdd.opsconsole.finance.dto.WithdrawalQueryRequest;
import ffdd.opsconsole.finance.dto.WithdrawalReviewRequest;
import ffdd.opsconsole.finance.dto.WithdrawalBatchReviewRequest;
import ffdd.opsconsole.finance.dto.WithdrawalConfirmationRequest;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.finance.mapper.BankWithdrawalMapper;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutReadiness;
import ffdd.opsconsole.finance.mapper.D1BankOrderMapper;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalRiskFacts;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.PayoutAttemptNumber;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.PayoutReviewFacts;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.risk.domain.RiskOpsRepository;
import ffdd.opsconsole.risk.facade.WithdrawalRiskContext;
import ffdd.opsconsole.risk.facade.WithdrawalRiskDecision;
import ffdd.opsconsole.risk.facade.WithdrawalRiskRuleFacade;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class OpsFinanceService implements ffdd.opsconsole.platform.domain.AuditReplayable {
    private static final String TOPUP_CONFIG_GROUP = "finance-topup";
    private static final Set<String> CONFIRMED_DEPOSIT_STATUSES = Set.of("CONFIRMED", "CREDITED", "SUCCESS");
    private static final Map<String, List<String>> TOPUP_FLOW_STATUSES = Map.of(
            "pending", List.of("CREATED", "PENDING", "CONFIRMING", "WAITING_CONFIRMATION"),
            "confirmed", List.of("CONFIRMED", "CREDITED", "SUCCESS"),
            "abnormal", List.of("FAILED", "DECLINED", "EXPIRED", "REJECTED", "ABNORMAL",
                    "CHARGEBACK", "DISPUTED", "CHARGEBACK_REVIEW", "CHARGEBACK_REFUNDED",
                    "CHARGEBACK_RECOVERED", "CHARGEBACK_PARTIAL"));
    private static final List<TopupChannelDef> TOPUP_CHANNELS = List.of(
            new TopupChannelDef("USDT-TRC20", "trc20", new BigDecimal("1"), "USDT_FIXED", new BigDecimal("10"), null, true),
            new TopupChannelDef("USDT-BEP20", "bep20", new BigDecimal("1"), "USDT_FIXED", new BigDecimal("10"), null, true),
            new TopupChannelDef("USDT-ERC20", "erc20", new BigDecimal("5"), "USDT_FIXED", new BigDecimal("10"), null, true),
            new TopupChannelDef("银行卡支付", "vietqr", BigDecimal.ZERO, "PERCENT", new BigDecimal("10"), null, true),
            new TopupChannelDef("国际卡", "card", new BigDecimal("3.5"), "PERCENT", new BigDecimal("30"), new BigDecimal("5000"), false));
    private static final List<TopupCardParamDef> TOPUP_CARD_PARAMS = List.of(
            new TopupCardParamDef("threeDsThreshold", "3DS 强认证金额门槛", new BigDecimal("50"), "USD", BigDecimal.ZERO, new BigDecimal("500"), "达到门槛的银行卡支付必须通过发卡行验证"),
            new TopupCardParamDef("cardRetryLimit", "同卡 24 小时失败次数上限", new BigDecimal("5"), "COUNT", new BigDecimal("3"), new BigDecimal("10"), "达到上限后，系统自动锁定对应 BIN、IP 与设备"),
            new TopupCardParamDef("cardLockHours", "银行卡风控锁定时长", new BigDecimal("24"), "HOUR", BigDecimal.ONE, new BigDecimal("72"), "自动和手动锁定的有效时长（1 至 72 小时）"));
    private static final Set<String> REVIEWABLE = Set.of("REVIEW_PENDING", "REVIEWING");
    private static final Set<String> REJECTABLE = Set.of(
            "REVIEW_PENDING", "REVIEWING", "FROZEN", "REVIEW_PASSED", "PENDING_CHAIN",
            "PROCESSING", "SENT", "CHAIN_SUBMITTED", "TX_ORPHANED", "DEAD");
    private static final Set<String> FINAL_STATUSES = Set.of(
            "CONFIRMED", "SUCCESS", "TX_FAILED", "FAILED", "REVIEW_REJECTED", "REJECTED", "REFUNDED");
    private static final Set<String> D2_REASON_CODES = Set.of(
            "RISK_HIT", "ADDRESS_RISK", "DATA_MISMATCH", "USER_CANCELLED", "OTHER");
    private static final Set<String> D2_SORT_FIELDS = Set.of("createdAt", "amount", "riskScore", "status");
    private static final String WITHDRAW_KILLSWITCH_KEY = "killswitch.withdraw";
    private static final String WITHDRAW_LEGACY_KILLSWITCH_KEY = "emergency.killswitch.withdraw";
    private static final String WITHDRAW_GEO_EMERGENCY_KEY = "emergency.geo.j4.block.required";
    private static final String WITHDRAW_GEO_ENDPOINT_KEY = "withdraw";
    private static final String D2_SCHEDULED_EXPIRY = "SCHEDULED_EXPIRY";
    private static final String RETRY_PAYOUT = "RETRY_PAYOUT";
    private static final String RETRY_PAYOUT_PREFLIGHT_UNAVAILABLE = "RETRY_PAYOUT_PREFLIGHT_UNAVAILABLE";
    private static final String DEVELOPMENT_SIMULATED_DUE = "DEVELOPMENT_SIMULATED_DUE";
    private static final Pattern FIRST_DECIMAL = Pattern.compile("(\\d+(?:\\.\\d+)?)");
    private final PlatformConfigFacade configFacade;
    private final GrowthRhythmFacade growthRhythmFacade;
    private final EmergencyControlRepository emergencyRepository;
    private final TreasuryCoverageFacade coverageFacade;
    private final WithdrawalOrderRepository withdrawalRepository;
    private final DepositOpsRepository depositOpsRepository;
    private final D1BankOrderMapper bankOrders;
    private final RiskOpsRepository riskOpsRepository;
    private final AuditLogService auditLogService;
    private final AdminIdempotencyService idempotencyService;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper;
    private final RiskDisclosureGateFacade disclosureGateFacade;
    private final TreasuryLedgerRepository treasuryLedgerRepository;
    private final WithdrawalPayoutFinalizer withdrawalPayoutFinalizer;
    private final SupportWithdrawalFundSourceService withdrawalFunds;
    private final EventOutboxService eventOutboxService;
    private final AdminOperatorRoleResolver operatorRoleResolver;
    private final AppWithdrawalMapper appWithdrawalMapper;
    private final WithdrawalRiskRuleFacade withdrawalRiskRuleFacade;
    private final ffdd.opsconsole.finance.mapper.BankWithdrawalMapper bankWithdrawalMapper;
    private final Clock clock;
    private final WithdrawalRiskTimePolicy riskTimePolicy;
    private final ffdd.opsconsole.finance.cregis.CregisDepositPolicyService depositPolicies;
    private final WithdrawalNetworkPolicy networkPolicy;
    @Autowired private WithdrawalRetryFundingService retryFunding;
    @Autowired private HdPayPayoutReadiness payoutReadiness;
    @Autowired private ffdd.opsconsole.finance.mapper.D2LateConflictMapper lateConflicts;

    public ApiResult<Map<String, Object>> topupOverview() {
        ensureD1FallbackSeedData();
        List<DepositChannelView> channels;
        try {
            channels = topupChannels();
        } catch (IllegalStateException ex) {
            if ("D1_TOPUP_CONFIG_INVALID".equals(ex.getMessage())) {
                return ApiResult.fail(503, "D1_TOPUP_CONFIG_INVALID");
            }
            throw ex;
        }
        List<DepositReconciliationRowView> reconciliation = reconciliationRows();
        BigDecimal ledgerTotal = reconciliation.stream()
                .map(DepositReconciliationRowView::ledgerAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        long ledgerCount = reconciliation.stream()
                .mapToLong(row -> row.ledgerCount() == null ? 0L : row.ledgerCount())
                .sum();
        List<DepositReconciliationRowView> diffRows = reconciliation.stream()
                .filter(row -> row.diff() != null && !Boolean.TRUE.equals(row.reconciled()))
                .toList();
        BigDecimal diffAmount = diffRows.stream()
                .map(DepositReconciliationRowView::diffAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal feeBuffer = depositOpsRepository.feeBufferBalance();
        List<DepositBinRiskView> bins = binRiskRows();
        long lockedBins = bins.stream().filter(row -> Boolean.TRUE.equals(row.locked())).count();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("channels", channels);
        String primaryPsp = configValue("finance.topup.psp.primary", "Checkout.com");
        response.put("primaryPsp", primaryPsp);
        response.put("backupPsp", StringUtils.hasText(primaryPsp)
                ? ("Checkout.com".equals(primaryPsp) ? "Stripe" : "Checkout.com")
                : "");
        response.put("cardParams", topupCardParams());
        response.put("reconciliation", reconciliation);
        response.put("ledgerTotal", ledgerTotal);
        response.put("ledgerCount", ledgerCount);
        response.put("diffCount", diffRows.size());
        response.put("diffAmount", diffAmount);
        response.put("feeBufferUsd", feeBuffer);
        long feeEvidenceAnomalies = depositOpsRepository.feeEvidenceAnomalyCount();
        long treasuryReserveAnomalies = depositOpsRepository.treasuryReserveAnomalyCount();
        long historicalBackfillAnomalies = depositOpsRepository.historicalBackfillAnomalyCount();
        response.put("feeBufferComplete", feeEvidenceAnomalies == 0);
        response.put("treasuryReserveComplete", treasuryReserveAnomalies == 0);
        response.put("historicalBackfillComplete",
                depositOpsRepository.historicalBackfillRunRecorded() && historicalBackfillAnomalies == 0);
        response.put("feeEvidenceAnomalyCount", feeEvidenceAnomalies);
        response.put("treasuryReserveAnomalyCount", treasuryReserveAnomalies);
        response.put("historicalBackfillAnomalyCount", historicalBackfillAnomalies);
        response.put("bankManualReviewCount", bankOrders.countOrders(
                null, null, "MANUAL_REVIEW", null, LocalDateTime.now(clock)));
        response.put("bins", bins);
        response.put("binLockedCount", lockedBins);
        response.put("chargebacks", chargebacks());
        response.put("sources", List.of(
                "nx_deposit_order",
                "nx_payment_record",
                "nx_topup_provider_statement",
                "nx_cregis_deposit_event",
                "nx_wallet_ledger",
                "nx_topup_fee_buffer_account/nx_topup_fee_buffer_ledger",
                "nx_topup_chargeback_recovery",
                "nx_topup_risk_lock",
                "nx_deposit_reconciliation_writeoff",
                "nx_config_item: finance.topup.params"));
        return ApiResult.ok(response);
    }

    public ApiResult<PageResult<DepositFlowView>> topupFlows(String status, Long userId, String keyword,
            Integer pageNum, Integer pageSize) {
        return topupFlows(status, userId, keyword, pageNum, pageSize, BusinessDateWindow.parse(null, null), null, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<DepositFlowView>> topupFlows(String status, Long userId, String keyword,
            Integer pageNum, Integer pageSize, BusinessDateWindow date, ReadScope scope, Long advisorAdminId) {
        ensureD1FallbackSeedData();
        int normalizedPageNum = clamp(pageNum == null ? 1 : pageNum, 1, 10_000);
        int normalizedPageSize = clamp(pageSize == null ? 20 : pageSize, 1, 100);
        List<String> statuses = TOPUP_FLOW_STATUSES.getOrDefault(normalizeFlowStatus(status), List.of());
        return ApiResult.ok(depositOpsRepository.pageFlows(statuses, userId, trimToNull(keyword), normalizedPageNum,
                normalizedPageSize, date, scope, advisorAdminId));
    }

    public ApiResult<Map<String, Object>> updateTopupChannelEnabled(String channelCode, String idempotencyKey, TopupCommandRequest request) {
        TopupChannelDef channel = topupChannel(channelCode);
        if (channel == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TOPUP_CHANNEL_NOT_FOUND");
        }
        if ("card".equals(channel.code())) {
            return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request.enabled() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "ENABLED_REQUIRED");
        }
        String actor = AdminActorResolver.resolve(request.operator());
        if (!StringUtils.hasText(request.expectedValue())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "EXPECTED_VALUE_REQUIRED");
        }
        return executeD1("D1_TOPUP_CHANNEL_ENABLED_" + channel.code().toUpperCase(Locale.ROOT), idempotencyKey, request, () -> {
            String configKey = channelConfigKey(channel.code(), "enabled");
            String before = configValueForUpdate(configKey, String.valueOf(channel.defaultEnabled()));
            if (!sameBoolean(before, request.expectedValue())) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "CONFIG_VERSION_CONFLICT");
            }
            configFacade.upsertAdminValue(configKey, String.valueOf(request.enabled()), "BOOLEAN", TOPUP_CONFIG_GROUP, "D1 topup channel enabled");
            auditRequired("D1_TOPUP_CHANNEL_STATUS_CHANGED", "TOPUP_CHANNEL", channel.id(), actor, Map.of(
                    "channel", channel.id(), "before", before, "enabled", request.enabled(), "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return topupOverview();
        });
    }

    public ApiResult<Map<String, Object>> updateTopupChannelFee(String channelCode, String idempotencyKey, TopupCommandRequest request) {
        return updateTopupChannelText(channelCode, "fee", "D1_TOPUP_CHANNEL_FEE_CHANGED", idempotencyKey, request);
    }

    public ApiResult<Map<String, Object>> updateTopupChannelMinAmount(String channelCode, String idempotencyKey, TopupCommandRequest request) {
        return updateTopupChannelText(channelCode, "min_amount", "D1_TOPUP_CHANNEL_MIN_CHANGED", idempotencyKey, request);
    }

    public ApiResult<Map<String, Object>> updateTopupChannelMaxAmount(String channelCode, String idempotencyKey, TopupCommandRequest request) {
        return updateTopupChannelText(channelCode, "max_amount", "D1_TOPUP_CHANNEL_MAX_CHANGED", idempotencyKey, request);
    }

    public ApiResult<Map<String, Object>> switchTopupPsp(String idempotencyKey, TopupCommandRequest request) {
        return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
    }

    public ApiResult<Map<String, Object>> updateTopupCardRiskParam(String key, String idempotencyKey, TopupCommandRequest request) {
        return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
    }

    public ApiResult<Map<String, Object>> writeoffTopupReconciliation(String channelCode, String idempotencyKey, TopupCommandRequest request) {
        TopupChannelDef channel = topupChannel(channelCode);
        if (channel == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TOPUP_CHANNEL_NOT_FOUND");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String method = request.method() == null ? "" : request.method().trim().toUpperCase(Locale.ROOT);
        if (!"CONFIRM_EXCEPTION".equals(method)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RECONCILIATION_METHOD_INVALID");
        }
        String evidenceRef = trimToNull(request.evidenceRef());
        if (evidenceRef == null || evidenceRef.length() > 128) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "RECONCILIATION_EVIDENCE_REQUIRED");
        }
        String expected = trimToNull(request.expectedValue());
        if ((request.expectedProviderCount() == null) != (request.expectedLedgerCount() == null)
                || (request.expectedProviderCount() != null
                        && (request.expectedProviderCount() < 0 || request.expectedLedgerCount() < 0))) {
            return ApiResult.fail(400, "RECONCILIATION_COUNTS_INVALID");
        }
        String actor = AdminActorResolver.resolve(request.operator());
        return executeD1("D1_TOPUP_RECONCILIATION_" + channel.code().toUpperCase(Locale.ROOT), idempotencyKey, request, () -> {
            if (expected == null) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "EXPECTED_VALUE_REQUIRED");
            }
            LocalDate reconcileDate = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().today(clock);
            if (depositOpsRepository.hasReconciliationWriteoff(channel.code(), reconcileDate)) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
            }
            DepositReconciliationRowView row = reconciliationRows().stream()
                    .filter(candidate -> channel.id().equalsIgnoreCase(candidate.channel()))
                    .findFirst().orElse(null);
            if (row == null) {
                return ApiResult.fail(409, "RECONCILIATION_HAS_NO_DIFFERENCE");
            }
            if (!sameDecimal(safe(row.diffAmount()).toPlainString(), expected)
                    || (request.expectedProviderCount() != null
                            && (!java.util.Objects.equals(request.expectedProviderCount(), row.providerCount())
                                    || !java.util.Objects.equals(request.expectedLedgerCount(), row.ledgerCount())))) {
                return ApiResult.fail(409, "RECONCILIATION_DIFF_CHANGED");
            }
            if (safe(row.diffAmount()).signum() == 0
                    && java.util.Objects.equals(row.providerCount(), row.ledgerCount())) {
                return ApiResult.fail(409, "RECONCILIATION_HAS_NO_DIFFERENCE");
            }
            depositOpsRepository.writeoffReconciliation(
                    channel.code(), reconcileDate, method, evidenceRef, actor, request.reason().trim(), idempotencyKey.trim());
            var audit = new LinkedHashMap<String, Object>(Map.of(
                    "channel", channel.id(), "reconcileDate", reconcileDate.toString(), "method", method,
                    "evidenceRef", evidenceRef, "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim(), "expectedValue", expected));
            if (request.expectedProviderCount() != null) {
                audit.put("expectedProviderCount", request.expectedProviderCount());
                audit.put("expectedLedgerCount", request.expectedLedgerCount());
            }
            auditRequired("D1_TOPUP_RECONCILIATION_WRITEOFF", "TOPUP_RECONCILIATION", channel.id(), actor, audit);
            var result = topupOverview();
            if (result.getCode() != 0) throw new BizException(result.getCode(), result.getMessage());
            return result;
        });
    }

    public ApiResult<Map<String, Object>> createTopupBinLock(String idempotencyKey, TopupCommandRequest request) {
        return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
    }

    public ApiResult<Map<String, Object>> setTopupBinLock(String segment, String idempotencyKey, TopupCommandRequest request) {
        return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
    }

    public ApiResult<Map<String, Object>> refundTopupChargeback(String caseNo, String idempotencyKey, TopupCommandRequest request) {
        return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
    }

    public ApiResult<Map<String, Object>> withdrawalParams() {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        GrowthRhythmSnapshot rhythm = requiredGrowthRhythm();
        BigDecimal dailyLimitCount = configDecimal("withdrawal.daily_count_limit", BigDecimal.ZERO);
        BigDecimal maxBalanceRatio = configDecimal("withdrawal.max_balance_pct", BigDecimal.ZERO);
        BigDecimal feeRate = configDecimal("withdrawal.fee_rate", BigDecimal.ZERO);
        BigDecimal nexFeeOffsetRate = configDecimal(
                "withdrawal.nex_fee_offset_rate", new BigDecimal("0.40"));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("dailyLimitCount", dailyLimitCount.intValue());
        response.put("maxBalancePct", percent(maxBalanceRatio));
        response.put("maxBalanceRatio", maxBalanceRatio);
        response.put("feeRatePct", percent(feeRate));
        response.put("feeRate", feeRate);
        response.put("nexFeeOffsetRate", nexFeeOffsetRate);
        response.put("minUsdt", configDecimal("withdrawal.min_usdt", BigDecimal.ZERO));
        response.put("trc20Enabled", optionalConfigBoolean("withdrawal.trc20.enabled"));
        response.put("bep20Enabled", optionalConfigBoolean("withdrawal.bep20.enabled"));
        response.put("erc20Enabled", optionalConfigBoolean("withdrawal.erc20.enabled"));
        response.put("h1Rhythm", rhythm.summary());
        response.put("h1WithdrawRules", Map.of(
                "sourceDomain", "H1",
                "penaltyFeeRate", rhythm.withdrawPenaltyFeeRate(),
                "cooldownDays", rhythm.withdrawCooldownDays()));
        response.put("coverageRatio", coverage.coverageRatio());
        response.put("redlinePct", coverage.redlinePct());
        response.put("sources", List.of("nx_config_item: withdrawal.*", "B1 treasury coverage facade", "H1 growth rhythm facade"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> withdrawalLimits() {
        try {
            return ApiResult.ok(withdrawalLimitsData());
        } catch (IllegalStateException ex) {
            return ApiResult.fail(503, "D5_CONFIG_UNAVAILABLE");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> updateWithdrawalLimits(
            String idempotencyKey,
            WithdrawalLimitsUpdateRequest request) {
        ApiResult<Map<String, Object>> validation = validateWithdrawalLimitsCommand(request, idempotencyKey, false);
        if (validation != null) {
            return validation;
        }
        Set<String> changedFields = request.changedD5Fields();
        String actor = AdminActorResolver.resolve(request.getOperator());
        String requestMaterial = String.join("|",
                "D5_WITHDRAWAL_LIMITS_UPDATE",
                String.valueOf(request.getExpectedVersion()),
                changedFields.stream().sorted().toList().toString(),
                String.valueOf(request.getDailyLimitCount()),
                String.valueOf(request.getBalanceMaxRatio()),
                String.valueOf(request.getNetworkFeeRatio()),
                String.valueOf(request.getNetworkFeeMin()),
                String.valueOf(request.getNetworkFeeMax()),
                String.valueOf(request.getNexFeeOffsetRate()),
                String.valueOf(request.getNetworkConfirmFeeUsd()),
                String.valueOf(request.getNetworkEnabled()),
                String.valueOf(request.getSmallAmountThresholdUsd()),
                String.valueOf(request.getPayoutSlaHours()),
                request.getReason().trim(), trimToEmpty(actor));
        if (changedFields.contains("minUsdt")) {
            requestMaterial += "|" + request.getMinUsdt().stripTrailingZeros().toPlainString();
        }
        if (changedFields.contains(PayoutAddressProtection.EFFECTIVE_DELAY_FIELD)) {
            requestMaterial += "|" + request.getAddressEffectiveDelayHours().intValueExact();
        }
        if (changedFields.contains(PayoutAddressProtection.CHANGE_COOLDOWN_FIELD)) {
            requestMaterial += "|" + request.getAddressChangeCooldownDays().intValueExact();
        }
        String requestHash = sha256(requestMaterial);
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                "D5_WITHDRAWAL_LIMITS_UPDATE",
                idempotencyKey.trim(),
                requestHash,
                ApiResult.class,
                () -> updateWithdrawalLimitsNew(idempotencyKey.trim(), request, changedFields, actor, null));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public ApiResult<Map<String, Object>> previewWithdrawalLimits(WithdrawalLimitsUpdateRequest request) {
        ApiResult<Map<String, Object>> validation = validateWithdrawalLimitsCommand(request, null, true);
        if (validation != null) {
            return validation;
        }
        Set<String> changedFields = request.changedD5Fields();
        ApiResult<D5WithdrawalChange> result = readWithdrawalLimitsChange(request, changedFields, false, false);
        if (result.getCode() != 0) {
            return ApiResult.fail(result.getCode(), result.getMessage());
        }
        D5WithdrawalChange change = result.getData();
        ApiResult<Map<String, Object>> guard = requireWithdrawalLimitsAmplification(change);
        if (guard != null) {
            return guard;
        }
        Map<String, String> before = new LinkedHashMap<>();
        Map<String, String> after = new LinkedHashMap<>();
        List<Map<String, Object>> changes = new ArrayList<>();
        for (String field : changedFields.stream().sorted().toList()) {
            if ("networkConfirmFeeUsd".equals(field)) {
                var original = d5NetworkFees(change.before());
                var proposed = request.getNetworkConfirmFeeUsd();
                before.put(field, d5NetworkSummary(original));
                after.put(field, d5NetworkSummary(proposed));
                changes.add(Map.of("field", field, "before", original, "after", proposed, "unit", "USDT"));
            } else if ("networkEnabled".equals(field)) {
                var original = change.beforeNetworkEnabled();
                var proposed = request.getNetworkEnabled();
                before.put(field, d5NetworkSummary(original));
                after.put(field, d5NetworkSummary(proposed));
                changes.add(Map.of("field", field, "before", original, "after", proposed, "unit", "boolean"));
            } else {
                BigDecimal original = change.before().get(field);
                BigDecimal proposed = requestedWithdrawalLimitValue(field, request);
                before.put(field, d5SummaryValue(original));
                after.put(field, d5SummaryValue(proposed));
                String unit = switch (field) {
                    case "dailyLimitCount" -> "count";
                    case "balanceMaxRatio", "networkFeeRatio" -> "ratio";
                    case "minUsdt", "networkFeeMin", "networkFeeMax", "smallAmountThresholdUsd" -> "USDT";
                    case "nexFeeOffsetRate" -> "USDT/UVT";
                    case "payoutSlaHours", PayoutAddressProtection.EFFECTIVE_DELAY_FIELD -> "hours";
                    case PayoutAddressProtection.CHANGE_COOLDOWN_FIELD -> "days";
                    default -> throw new IllegalArgumentException("Unsupported D5 field");
                };
                boolean integer = "count".equals(unit) || "hours".equals(unit) || "days".equals(unit);
                changes.add(Map.of("field", field, "before", integer ? original.intValueExact() : original,
                        "after", integer ? proposed.intValueExact() : proposed, "unit", unit));
            }
        }
        return ApiResult.ok(Map.of("before", before.toString(), "after", after.toString(), "changes", changes));
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> replayWithdrawalLimits(
            String idempotencyKey,
            WithdrawalLimitsUpdateRequest request) {
        String approvalOperationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || approvalOperationId == null) {
            return ApiResult.fail(409, "D5_WITHDRAWAL_LIMITS_APPROVAL_REQUIRED");
        }
        ApiResult<Map<String, Object>> validation = validateWithdrawalLimitsCommand(request, idempotencyKey, false);
        if (validation != null) {
            return validation;
        }
        // A2 owns the transaction and idempotency key.
        return updateWithdrawalLimitsNew(idempotencyKey.trim(), request, request.changedD5Fields(),
                AdminActorResolver.resolve(request.getOperator()), approvalOperationId);
    }

    private ApiResult<D5WithdrawalChange> readWithdrawalLimitsChange(
            WithdrawalLimitsUpdateRequest request, Set<String> changedFields, boolean lock, boolean approving) {
        long currentVersion;
        try {
            currentVersion = (lock ? configFacade.activeValueForUpdate("withdrawal.d5.version")
                    : configFacade.activeValue("withdrawal.d5.version"))
                    .filter(StringUtils::hasText)
                    .map(String::trim)
                    .map(Long::parseLong)
                    .orElseThrow(() -> new IllegalStateException("D5_VERSION_MISSING"));
        } catch (RuntimeException ex) {
            return ApiResult.fail(503, "D5_CONFIG_UNAVAILABLE");
        }
        long expectedVersion = request.getExpectedVersion();
        ApiResult<D5WithdrawalChange> versionConflict = currentVersion == expectedVersion
                ? null : ApiResult.fail(409, "CONFIG_VERSION_CONFLICT");
        if (versionConflict != null && (!approving || expectedVersion <= 0 || currentVersion < expectedVersion)) {
            return versionConflict;
        }

        Map<String, BigDecimal> before;
        Map<String, Boolean> beforeNetworkEnabled;
        try {
            before = currentD5OwnedValues();
            beforeNetworkEnabled = currentD5NetworkEnabledValues();
        } catch (IllegalStateException ex) {
            return versionConflict != null ? versionConflict : ApiResult.fail(503, "D5_CONFIG_UNAVAILABLE");
        }
        if (changedFields.stream().anyMatch(field -> PayoutAddressProtection.isField(field) && !before.containsKey(field))) {
            return versionConflict != null ? versionConflict : ApiResult.fail(503, PayoutAddressProtection.UNAVAILABLE);
        }
        if (versionConflict != null) {
            if (!hasValidD5VersionEvidence(before, changedFields)) return versionConflict;
            throw new WithdrawalLimitsVersionAdvanced();
        }
        BigDecimal nextFeeMin = changedFields.contains("networkFeeMin")
                ? request.getNetworkFeeMin() : before.get("networkFeeMin");
        BigDecimal nextFeeMax = changedFields.contains("networkFeeMax")
                ? request.getNetworkFeeMax() : before.get("networkFeeMax");
        if (nextFeeMin.compareTo(nextFeeMax) > 0) {
            return ApiResult.fail(400, "NETWORK_FEE_RANGE_INVALID");
        }
        boolean amplifies = changedFields.stream().anyMatch(field -> {
            if ("networkConfirmFeeUsd".equals(field)) {
                return request.getNetworkConfirmFeeUsd().entrySet().stream().anyMatch(entry ->
                        entry.getValue().compareTo(before.get("networkConfirmFeeUsd." + entry.getKey())) < 0);
            }
            if ("networkEnabled".equals(field)) {
                return request.getNetworkEnabled().entrySet().stream().anyMatch(entry ->
                        entry.getValue() && !beforeNetworkEnabled.get(entry.getKey()));
            }
            return loosensWithdrawalLimit(field, before.get(field), requestedWithdrawalLimitValue(field, request));
        });
        return ApiResult.ok(new D5WithdrawalChange(currentVersion, before, beforeNetworkEnabled, amplifies));
    }

    private boolean hasValidD5VersionEvidence(Map<String, BigDecimal> values, Set<String> changedFields) {
        BigDecimal balanceRatio = values.get("balanceMaxRatio");
        BigDecimal feeMin = values.get("networkFeeMin");
        BigDecimal feeMax = values.get("networkFeeMax");
        boolean changesFeeRange = changedFields.contains("networkFeeMin") || changedFields.contains("networkFeeMax");
        return wholeD5ValueInRange(values.get("dailyLimitCount"), 1, 10)
                && balanceRatio.signum() > 0 && balanceRatio.compareTo(BigDecimal.ONE) <= 0
                && d5NetworkFees(values).values().stream().allMatch(this::validNetworkConfirmFee)
                && values.get("nexFeeOffsetRate").signum() > 0
                && inRange(values.get("smallAmountThresholdUsd"), BigDecimal.ZERO, BigDecimal.valueOf(500))
                && wholeD5ValueInRange(values.get("payoutSlaHours"), 1, 168)
                && feeMin.compareTo(feeMax) <= 0
                && (!changesFeeRange || (validLegacyD5FeeBound(feeMin) && validLegacyD5FeeBound(feeMax)))
                && (!changedFields.contains("networkFeeRatio") || validLegacyD5FeeRatio(values.get("networkFeeRatio")));
    }

    private boolean wholeD5ValueInRange(BigDecimal value, int min, int max) {
        return inRange(value, BigDecimal.valueOf(min), BigDecimal.valueOf(max))
                && value.stripTrailingZeros().scale() <= 0;
    }

    private ApiResult<Map<String, Object>> requireWithdrawalLimitsAmplification(D5WithdrawalChange change) {
        if (!change.amplifies()) {
            return ApiResult.fail(422, "D5_WITHDRAWAL_LIMITS_AMPLIFICATION_REQUIRED");
        }
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        if (!coverage.reliable()) {
            return ApiResult.fail(422, "COVERAGE_UNAVAILABLE");
        }
        if (coverage.redlineBreached()) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name(),
                    Map.of("coverageRatio", coverage.coverageRatio(), "redlinePct", coverage.redlinePct()));
        }
        return null;
    }

    private ApiResult<Map<String, Object>> updateWithdrawalLimitsNew(
            String idempotencyKey,
            WithdrawalLimitsUpdateRequest request,
            Set<String> changedFields,
            String actor,
            String approvalOperationId) {
        ApiResult<D5WithdrawalChange> result = readWithdrawalLimitsChange(
                request, changedFields, true, approvalOperationId != null);
        if (result.getCode() != 0) {
            return ApiResult.fail(result.getCode(), result.getMessage());
        }
        D5WithdrawalChange change = result.getData();
        if (approvalOperationId == null && change.amplifies()) {
            return ApiResult.fail(409, "D5_WITHDRAWAL_LIMITS_APPROVAL_REQUIRED");
        }
        if (approvalOperationId != null) {
            ApiResult<Map<String, Object>> guard = requireWithdrawalLimitsAmplification(change);
            if (guard != null) {
                return guard;
            }
        }

        long currentVersion = change.version();
        Map<String, BigDecimal> before = change.before();
        String reason = request.getReason().trim();
        String role = operatorRoleResolver.resolve();
        for (String field : changedFields.stream().sorted().toList()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("field", field);
            detail.put("operator", trimToEmpty(actor));
            detail.put("role", role);
            detail.put("reason", reason);
            detail.put("versionBefore", currentVersion);
            detail.put("versionAfter", currentVersion + 1);
            detail.put("idempotencyKey", idempotencyKey);
            if (approvalOperationId != null) {
                detail.put("operationId", approvalOperationId);
            }
            if ("networkConfirmFeeUsd".equals(field)) {
                Map<String, BigDecimal> fees = request.getNetworkConfirmFeeUsd();
                Map<String, BigDecimal> previous = d5NetworkFees(before);
                fees.forEach((network, nextFee) -> configFacade.upsertAdminValue(
                        "withdrawal.network_confirm_fee_usd." + network,
                        nextFee.toPlainString(), "NUMBER", "wallet",
                        "D5 fixed network confirmation fee in USD"));
                detail.put("before", previous);
                detail.put("after", fees);
                auditRequired("D5_WITHDRAWAL_PARAM_CHANGED", "WITHDRAWAL_PARAM", field, actor, detail);
                fees.forEach((network, nextFee) -> {
                    BigDecimal previousFee = previous.get(network);
                    if (previousFee.compareTo(nextFee) != 0) {
                        publishWithdrawalLimitChange(field, field + "." + network, previousFee, nextFee, actor, reason);
                    }
                });
                continue;
            }
            if ("networkEnabled".equals(field)) {
                Map<String, Boolean> enabled = request.getNetworkEnabled();
                Map<String, Boolean> previous = change.beforeNetworkEnabled();
                enabled.forEach((network, nextEnabled) -> {
                    String value = String.valueOf(nextEnabled);
                    configFacade.upsertAdminValue("withdrawal." + network + ".enabled", value,
                            "BOOLEAN", "wallet", "D5 withdrawal network enabled");
                    configFacade.upsertAdminValue("wallet.withdrawal." + network + ".enabled", value,
                            "BOOLEAN", "wallet", "D5 withdrawal network enabled mirror");
                });
                detail.put("before", previous);
                detail.put("after", enabled);
                auditRequired("D5_WITHDRAWAL_PARAM_CHANGED", "WITHDRAWAL_PARAM", field, actor, detail);
                enabled.forEach((network, nextEnabled) -> {
                    boolean previousEnabled = previous.get(network);
                    if (previousEnabled != nextEnabled) {
                        publishWithdrawalLimitChange(field, field + "." + network,
                                previousEnabled ? BigDecimal.ONE : BigDecimal.ZERO,
                                nextEnabled ? BigDecimal.ONE : BigDecimal.ZERO, actor, reason);
                    }
                });
                continue;
            }
            BigDecimal nextValue = requestedWithdrawalLimitValue(field, request);
            String configKey = canonicalD5ConfigKey(field);
            configFacade.upsertAdminValue(configKey, nextValue.toPlainString(), "NUMBER", "wallet",
                    "D5 canonical withdrawal limit");
            if (!PayoutAddressProtection.isField(field)) {
                configFacade.upsertAdminValue(walletD5ConfigKey(field), nextValue.toPlainString(), "NUMBER", "wallet",
                        "D5 withdrawal limit mirror");
            }
            detail.put("before", before.get(field));
            detail.put("after", nextValue);
            auditRequired("D5_WITHDRAWAL_PARAM_CHANGED", "WITHDRAWAL_PARAM", configKey, actor, detail);
            publishWithdrawalLimitChange(configKey, field, before.get(field), nextValue, actor, reason);
        }
        configFacade.upsertAdminValue("withdrawal.d5.version", String.valueOf(currentVersion + 1),
                "NUMBER", "wallet", "D5 aggregate config version");
        if (changedFields.stream().allMatch(PayoutAddressProtection::isField)) {
            // Address changes get an admin revision without invalidating pending withdrawal quotes.
            configFacade.insertAdminValueIfMissing(PayoutAddressProtection.QUOTE_VERSION_KEY, String.valueOf(currentVersion),
                    "NUMBER", "wallet", "D5 withdrawal quote version");
        } else {
            configFacade.upsertAdminValue(PayoutAddressProtection.QUOTE_VERSION_KEY, String.valueOf(currentVersion + 1),
                    "NUMBER", "wallet", "D5 withdrawal quote version");
        }
        Map<String, Object> response = withdrawalLimitsData();
        response.put("updatedFields", changedFields.stream().sorted().toList());
        return ApiResult.ok(response);
    }

    private void publishWithdrawalLimitChange(String resourceId, String field,
            BigDecimal before, BigDecimal after, String actor, String reason) {
        eventOutboxService.publish("WITHDRAWAL_PARAM", resourceId, "admin.withdraw_limit_changed", Map.of(
                "field", field,
                "before", before,
                "after", after,
                "operator", trimToEmpty(actor),
                "reason", reason));
    }

    public ApiResult<PageResult<WithdrawalOrderView>> withdrawals(WithdrawalQueryRequest request) {
        return withdrawals(request, null, null);
    }

    ApiResult<PageResult<WithdrawalOrderView>> withdrawals(WithdrawalQueryRequest request,
            ReadScope scope, Long advisorAdminId) {
        return ApiResult.ok(withdrawalPage(request,scope,advisorAdminId,null,false));
    }

    private PageResult<WithdrawalOrderView> withdrawalPage(WithdrawalQueryRequest request, ReadScope scope,
            Long advisorAdminId, List<String> statuses, boolean includeLateConflicts) {
        if (request==null) request=new WithdrawalQueryRequest(null,null,null,null,null);
        var filters=withdrawalFilters(request,scope,advisorAdminId);
        ensureD2FallbackSeedData();
        int pageNum = clamp(request.pageNum() == null ? 1 : request.pageNum(), 1, 10_000);
        int pageSize = clamp(request.pageSize() == null ? 20 : request.pageSize(), 1, 100);
        String status = trimToNull(request.status());
        if (status != null) status = D2WithdrawalStateMachine.canonical(status);
        String sortBy = !D2_SORT_FIELDS.contains(trimToEmpty(request.sortBy())) ? "createdAt" : request.sortBy().trim();
        String sortDirection = "asc".equalsIgnoreCase(request.sortDirection()) ? "asc" : "desc";
        if (statuses != null) {
            return withdrawalRepository.pageStatuses(filters,statuses,includeLateConflicts,sortBy,sortDirection,pageNum,pageSize);
        }
        return withdrawalRepository.page(status,filters.userId(),filters.keyword(),filters.minAmount(),
                filters.maxAmount(),filters.minRiskScore(),filters.ipSegment(),sortBy,sortDirection,pageNum,pageSize,
                filters.createdAtFrom(),filters.createdAtToExclusive(),scope,advisorAdminId,
                filters.lateConflictNeedsReview(),filters.chain());
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<WithdrawalReviewView>> withdrawalsForReview(WithdrawalQueryRequest request) {
        return withdrawalsForReview(request, null, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<WithdrawalReviewView>> withdrawalsForReview(WithdrawalQueryRequest request,
            ReadScope scope, Long advisorAdminId) {
        PageResult<WithdrawalOrderView> page = withdrawals(request, scope, advisorAdminId).getData();
        BigDecimal threshold = readReviewThreshold();
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(),
                withdrawalReviewViews(page.getRecords(), threshold)));
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<WithdrawalReviewView>> withdrawalsForReview(WithdrawalQueryRequest request,
            ReadScope scope, Long advisorAdminId, List<String> statuses, boolean includeLateConflicts) {
        if (trimToNull(request.status()) != null || (includeLateConflicts && request.lateConflictNeedsReview())) {
            throw new BizException(400,"WITHDRAWAL_STATUS_FILTER_CONFLICT");
        }
        var states = statuses.stream().flatMap(value -> java.util.Arrays.stream(value.split(",",-1)))
                .map(D2WithdrawalStateMachine::canonical).distinct().toList();
        if (states.isEmpty() || states.stream().anyMatch(state -> !D2_TODO.contains(state) && !D2_SYSTEM.contains(state)
                && !"CONFIRMED".equals(state) && !"REFUNDED".equals(state))) {
            throw new BizException(400,"WITHDRAWAL_STATUSES_INVALID");
        }
        var page = withdrawalPage(request,scope,advisorAdminId,states,includeLateConflicts);
        return ApiResult.ok(new PageResult<>(page.getTotal(),page.getPageNum(),page.getPageSize(),
                withdrawalReviewViews(page.getRecords(),readReviewThreshold())));
    }

    private static final List<String> D2_TODO = List.of(
            "REVIEW_PENDING","FROZEN","REVIEW_REJECTED","ADDRESS_INVALID","TX_FAILED","TX_ORPHANED");
    private static final List<String> D2_SYSTEM = List.of(
            "SUBMITTED","EXTENDED_HOLD","REVIEW_PASSED","PROCESSING","SENT");

    @Transactional(readOnly = true)
    public Map<String,Object> withdrawalCounts(WithdrawalQueryRequest request, ReadScope scope, Long advisorAdminId) {
        var filters = withdrawalFilters(request,scope,advisorAdminId);
        var counts = new LinkedHashMap<String,Long>();
        D2_TODO.forEach(key -> counts.put(key,0L));
        D2_SYSTEM.forEach(key -> counts.put(key,0L));
        counts.put("CONFIRMED",0L);
        counts.put("REFUNDED",0L);
        long total = 0, conflicts = 0;
        var asOf = clock.instant().toString();
        for (var group : withdrawalRepository.statusCounts(filters)) {
            counts.merge(D2WithdrawalStateMachine.canonical(group.status()),group.quantity(),Long::sum);
            total += group.quantity();
            conflicts += group.lateConflicts();
        }
        return Map.of("asOf",asOf,"total",total,"counts",counts,"lateConflictCount",conflicts,
                "todoTotal",conflicts+D2_TODO.stream().mapToLong(counts::get).sum(),
                "systemProcessingTotal",D2_SYSTEM.stream().mapToLong(counts::get).sum());
    }

    private WithdrawalOrderRepository.Filters withdrawalFilters(WithdrawalQueryRequest request,
            ReadScope scope, Long advisorAdminId) {
        LocalDate from = parseWithdrawalDate(request.createdFrom());
        LocalDate to = parseWithdrawalDate(request.createdTo());
        if (from != null && to != null && from.isAfter(to)) {
            throw new BizException(400, "WITHDRAWAL_DATE_RANGE_INVALID");
        }
        BigDecimal min = request.minAmount(), max = request.maxAmount();
        if (min != null && min.signum() < 0) min = null;
        if (max != null && max.signum() < 0) max = null;
        if (min != null && max != null && min.compareTo(max) > 0) {
            var originalMin = min;
            min = max;
            max = originalMin;
        }
        String chain = trimToNull(request.chain());
        return new WithdrawalOrderRepository.Filters(request.userId(),trimToNull(request.keyword()),min,max,
                request.minRiskScore()==null?null:clamp(request.minRiskScore(),0,100), trimToNull(normalizeIpSegment(request.ipSegment())),
                from==null?null:WithdrawalDayWindow.storageStart(from),
                to==null?null:WithdrawalDayWindow.storageStart(to.plusDays(1)),scope,advisorAdminId,
                request.lateConflictNeedsReview(),chain==null?null:chain.toUpperCase(Locale.ROOT));
    }

    private static LocalDate parseWithdrawalDate(String value) {
        if (value == null) {
            return null;
        }
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new BizException(400, "WITHDRAWAL_DATE_RANGE_INVALID");
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw new BizException(400, "WITHDRAWAL_DATE_RANGE_INVALID");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> updateWithdrawalParam(String idempotencyKey, WithdrawalParamUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String key = normalizeParamKey(request.key());
        BigDecimal newValue = normalizeParamValue(key, request.value());
        String actor = AdminActorResolver.resolve(request.operator());
        String reason = request.reason().trim();
        String requestHash = sha256(String.join("|",
                "D5_WITHDRAWAL_PARAM_UPDATE",
                key,
                newValue.toPlainString(),
                reason,
                trimToEmpty(actor)));
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                "D5_WITHDRAWAL_PARAM_UPDATE",
                idempotencyKey.trim(),
                requestHash,
                ApiResult.class,
                () -> updateWithdrawalParamNew(idempotencyKey.trim(), key, newValue, reason, actor));
    }

    private ApiResult<Map<String, Object>> updateWithdrawalParamNew(
            String idempotencyKey,
            String key,
            BigDecimal newValue,
            String reason,
            String actor) {
        BigDecimal oldValue = currentParamValue(key);
        if (loosensWithdrawalControl(key, oldValue, newValue)) {
            TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
            if (coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0) {
                return ApiResult.fail(
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
        }
        String configKey = configKey(key);
        configFacade.upsertAdminValue(configKey, newValue.toPlainString(), "NUMBER", "wallet", "D5 withdrawal parameter");
        mirrorWalletWithdrawalConfig(key, newValue);
        auditRequired("D5_WITHDRAWAL_PARAM_CHANGED", "WITHDRAWAL_PARAM", configKey, actor, Map.of(
                "key", key,
                "configKey", configKey,
                "oldValue", oldValue,
                "newValue", newValue,
                "reason", reason,
                "idempotencyKey", idempotencyKey));
        eventOutboxService.publish("WITHDRAWAL_PARAM", configKey, "admin.withdraw_limit_changed", Map.of(
                "field", key,
                "before", oldValue,
                "after", newValue,
                "operator", trimToEmpty(actor),
                "reason", reason));
        Map<String, Object> response = withdrawalParams().getData();
        response.put("updated", Map.of("key", key, "configKey", configKey, "oldValue", oldValue, "newValue", newValue));
        return ApiResult.ok(response);
    }

    @Transactional(readOnly = true)
    public ApiResult<WithdrawalReviewView> withdrawalDetail(String withdrawalNo) {
        return withdrawalDetail(withdrawalNo, null, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<WithdrawalReviewView> withdrawalDetail(String withdrawalNo, ReadScope scope,
            SupportOwnershipService ownership) {
        if (!StringUtils.hasText(withdrawalNo)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_NO_REQUIRED");
        }
        ensureD2FallbackSeedData();
        return withdrawalRepository.findByWithdrawalNo(withdrawalNo.trim())
                .filter(order -> scope == null || ownership.canReadCustomerOrder(scope, order.userId()))
                .map(order -> ApiResult.ok(withdrawalReviewViews(List.of(order), readReviewThreshold()).get(0)))
                .orElseGet(() -> ApiResult.fail(404, "WITHDRAWAL_NOT_FOUND"));
    }

    private BigDecimal readReviewThreshold() {
        try {
            return D2WithdrawalReviewThreshold.read(configFacade);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private List<WithdrawalReviewView> withdrawalReviewViews(List<WithdrawalOrderView> orders, BigDecimal threshold) {
        var attemptNumbers = withdrawalPayoutFinalizer.payoutAttemptNumbers(orders.stream()
                .map(WithdrawalOrderView::withdrawalNo).toList()).stream()
                .collect(Collectors.toMap(PayoutAttemptNumber::withdrawalNo, PayoutAttemptNumber::payoutAttemptNo));
        var returned = withdrawalPayoutFinalizer.returnedPayouts(orders.stream()
                .filter(this::canHavePayoutRefund).map(WithdrawalOrderView::withdrawalNo).toList());
        var actionable = orders.stream().filter(D2WithdrawalActions::needsPayoutFacts).toList();
        var payouts = withdrawalPayoutFinalizer.payoutReviewFacts(actionable.stream().map(WithdrawalOrderView::withdrawalNo).toList())
                .stream().collect(Collectors.toMap(PayoutReviewFacts::withdrawalNo, payout -> payout));
        var bankNos = orders.stream().filter(order -> "BANK-VND".equals(order.chain()))
                .map(WithdrawalOrderView::withdrawalNo).toList();
        var bankOrders = bankNos.isEmpty() ? Map.<String, BankWithdrawalMapper.Order>of()
                : bankWithdrawalMapper.ordersByWithdrawalNos(bankNos).stream()
                        .collect(Collectors.toMap(BankWithdrawalMapper.Order::withdrawalNo, bank -> bank));
        var frozen = actionable.stream().filter(order -> D2WithdrawalStateMachine.FROZEN.equals(
                D2WithdrawalStateMachine.canonical(order.status()))).toList();
        var quoteNos = bankOrders.values().stream().map(BankWithdrawalMapper.Order::quoteNo).distinct().toList();
        var quotes = quoteNos.isEmpty() ? Map.<String, BankWithdrawalMapper.Quote>of()
                : bankWithdrawalMapper.quotesByNos(quoteNos).stream()
                        .collect(Collectors.toMap(BankWithdrawalMapper.Quote::quoteNo, quote -> quote));
        var legacyRecipients = bankOrders.values().stream()
                .filter(bank -> "READY".equals(bank.state()) && payoutReadiness.userSelectedBank(bank.provider()))
                .filter(bank -> {
                    var quote = quotes.get(bank.quoteNo());
                    return quote != null && quote.bankCode().isEmpty();
                }).map(BankWithdrawalMapper.Order::userId).distinct().toList();
        var beneficiaries = legacyRecipients.isEmpty() ? Map.<Long, BankWithdrawalMapper.Beneficiary>of()
                : bankWithdrawalMapper.beneficiariesByUserIds(legacyRecipients).stream()
                        .collect(Collectors.toMap(BankWithdrawalMapper.Beneficiary::userId, recipient -> recipient));
        var frozenBlocks = withdrawalFunds.refundCloseBlockedReasons(frozen, bankOrders, quotes);
        var cashProofs = withdrawalFunds.cashReservationProofs(actionable.stream()
                .filter(order -> !returned.contains(order.withdrawalNo()))
                .filter(order -> D2WithdrawalStateMachine.REVIEW_PENDING.equals(D2WithdrawalStateMachine.canonical(order.status()))
                        || D2WithdrawalStateMachine.isRefundable(order.status())).toList());
        var manualAmounts = actionable.stream().filter(order -> attemptNumbers.getOrDefault(order.withdrawalNo(), 1) == 1
                && cashProofs.contains(order.withdrawalNo())
                && WithdrawalCompliancePolicy.supports(order.chain())
                && D2WithdrawalActions.isLegacyRefundCandidate(order, payouts.get(order.withdrawalNo())))
                .collect(Collectors.toMap(WithdrawalOrderView::withdrawalNo, WithdrawalOrderView::amount));
        var treasuryAmounts = new HashMap<>(manualAmounts);
        var bankRejects = new HashSet<String>();
        frozen.stream().filter(order -> attemptNumbers.getOrDefault(order.withdrawalNo(), 1) == 1)
                .filter(order -> !frozenBlocks.containsKey(order.withdrawalNo()))
                .forEach(order -> treasuryAmounts.put(order.withdrawalNo(), order.amount()));
        actionable.stream().filter(order -> attemptNumbers.getOrDefault(order.withdrawalNo(), 1) == 1
                        && D2WithdrawalStateMachine.REVIEW_PENDING.equals(D2WithdrawalStateMachine.canonical(order.status()))
                        && cashProofs.contains(order.withdrawalNo()))
                .forEach(order -> {
                    if ("BANK-VND".equals(order.chain())) bankRejects.add(order.withdrawalNo());
                    if ("BANK-VND".equals(order.chain()) || WithdrawalCompliancePolicy.supports(order.chain())) {
                        treasuryAmounts.put(order.withdrawalNo(), order.amount());
                    }
                });
        var treasuryProofs = treasuryLedgerRepository.withdrawalRefundReserveProofs(treasuryAmounts, manualAmounts.keySet(), bankRejects);
        var refundedNos = orders.stream().filter(order -> "REFUNDED".equals(order.status()))
                .map(WithdrawalOrderView::withdrawalNo).toList();
        var conflicts = lateConflicts == null || refundedNos.isEmpty() ? Map.<String,D2LateConflict>of()
                : lateConflicts.conflicts(refundedNos).stream().collect(Collectors.toMap(
                        ffdd.opsconsole.finance.mapper.D2LateConflictMapper.Facts::withdrawalNo,
                        ffdd.opsconsole.finance.mapper.D2LateConflictMapper.Facts::view));
        return orders.stream().map(order -> {
            String no = order.withdrawalNo();
            int attemptNo = attemptNumbers.getOrDefault(no, 1);
            var payout = payouts.get(no);
            boolean cash = cashProofs.contains(no);
            boolean treasury = treasuryProofs.contains(no);
            boolean frozenCash = D2WithdrawalStateMachine.FROZEN.equals(D2WithdrawalStateMachine.canonical(order.status()))
                    && !frozenBlocks.containsKey(no);
            if (attemptNo > 1 && (cash || frozenCash)) {
                treasury = treasuryLedgerRepository.hasActiveCregisPayoutReserveForRead(no, attemptNo, order.amount());
            }
            var actions = D2WithdrawalActions.resolve(order, payout, bankOrders.get(no), frozenBlocks.get(no), cash, treasury);
            Boolean verificationRequired = threshold == null || order.amount() == null
                    ? null : D2WithdrawalReviewThreshold.applies(threshold, order.amount());
            var retry = previewRetryPayout(order, attemptNo, threshold);
            if (retry.candidate()) actions = actions.withRetryPayout();
            var bank = bankOrders.get(no);
            var quote = bank == null ? null : quotes.get(bank.quoteNo());
            String bankCode = null;
            if (quote != null) {
                bankCode = quote.bankCode();
                if (payoutReadiness.userSelectedBank(bank.provider())
                        && BankWithdrawalEligibility.awaitingDispatch(bank, order.status())) {
                    bankCode = BankWithdrawalEligibility.dispatchBank(beneficiaries.get(bank.userId()), quote);
                    if (!ffdd.opsconsole.finance.hdpay.AllPayPayoutBank.supported(bankCode)
                            && actions.allowedActions().contains("APPROVE")) {
                        actions = new D2WithdrawalActions(actions.allowedActions().stream()
                                .filter(action -> !"APPROVE".equals(action)).toList(), "BANK_CODE_MISSING");
                    }
                }
            }
            var view = new WithdrawalReviewView(order, threshold, verificationRequired, returned.contains(no),
                    attemptNo, actions.allowedActions(), actions.blockedReason(), retry.blockedReason())
                    .withLateConflict(conflicts.get(no));
            return "BANK-VND".equals(order.chain())
                    ? view.withBank(bankCode == null ? "" : bankCode, BankWithdrawalService.bankName(bankCode, true))
                    : view;
        }).toList();
    }

    private RetryPayoutPreview previewRetryPayout(WithdrawalOrderView order, int attemptNo, BigDecimal threshold) {
        if (retryFunding == null || !D2WithdrawalActions.isRetryStatus(order)) return RetryPayoutPreview.NONE;
        var candidate = retryCandidateForRead(order.withdrawalNo());
        if (candidate == null || candidate.payoutAttemptNo() != attemptNo) return RetryPayoutPreview.NONE;
        try {
            var preflight = retryPayoutPreflight(order, candidate, () -> threshold, null, LocalDateTime.now(clock));
            return new RetryPayoutPreview(true, preflight.rejection() == null ? null : preflight.rejection().getMessage());
        } catch (RuntimeException unavailable) {
            return new RetryPayoutPreview(true, RETRY_PAYOUT_PREFLIGHT_UNAVAILABLE);
        }
    }

    private WithdrawalRetryFundingService.Candidate retryCandidateForRead(String no) {
        try {
            return retryFunding.candidate(no, false);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private record RetryPayoutPreview(boolean candidate, String blockedReason) {
        private static final RetryPayoutPreview NONE = new RetryPayoutPreview(false, null);
    }

    private boolean canHavePayoutRefund(WithdrawalOrderView order) {
        String status = D2WithdrawalStateMachine.canonical(order.status());
        return Set.of(D2WithdrawalStateMachine.TX_FAILED, D2WithdrawalStateMachine.REFUNDED).contains(status);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<WithdrawalOrderView> reviewWithdrawal(
            String withdrawalNo,
            String idempotencyKey,
            WithdrawalReviewRequest request) {
        ApiResult<WithdrawalOrderView> guard = requireWithdrawalCommand(withdrawalNo, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        if (Set.of("CLOSE", "REFUND_CLOSE").contains(action) && !isD2RoleAllowed(action, false)) {
            return ApiResult.fail(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
        }
        if ("REFUND_CLOSE".equals(action) && RETIRED_HDPAY_REFUND.equals(trimToEmpty(request.reasonCode()))
                && !"SUPER_ADMIN".equalsIgnoreCase(operatorRoleResolver.resolveCode())) {
            return ApiResult.fail(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
        }
        if (!RETRY_PAYOUT.equals(action) && isWithdrawalLockedByA2(withdrawalNo.trim())) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        ensureD2FallbackSeedData();
        return executeD2Review(withdrawalNo.trim(), idempotencyKey.trim(), request, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiResult<D2LateConflict> reviewLateConflict(String suppliedNo, String key, D2LateConflict.ReviewRequest request,
            ReadScope scope, SupportOwnershipService ownership) {
        if (!isD2RoleAllowed("CLOSE", false)) return ApiResult.fail(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
        if (!StringUtils.hasText(key) || key.trim().length() > 128) {
            return ApiResult.fail(400, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || !StringUtils.hasText(request.ref()) || request.ref().trim().length() > 128
                || !Set.of("NO_DUPLICATE", "RECOVERED").contains(trimToEmpty(request.conclusion()))
                || !validReason(request.reason())) {
            return ApiResult.fail(422, "LATE_CONFLICT_REVIEW_INVALID");
        }
        var order = withdrawalRepository.findByWithdrawalNo(suppliedNo.trim()).orElse(null);
        if (order == null || !ownership.canReadCustomerOrder(scope, order.userId())) {
            return ApiResult.fail(404, "WITHDRAWAL_NOT_FOUND");
        }
        String no = order.withdrawalNo();
        String ref = request.ref().trim(), conclusion = request.conclusion().trim(), reason = request.reason().trim();
        String hash = sha256(String.join("|", "D2_LATE_CONFLICT_REVIEW", no, ref, conclusion, reason));
        return (ApiResult<D2LateConflict>) (ApiResult) idempotencyService.executeBoundTargets(
                "D2_LATE_CONFLICT_REVIEW_" + no, key.trim(), hash, ApiResult.class, "finance_d2_read",
                List.of(withdrawalRecoveryTarget(no)), () -> {
                    withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
                    if (isWithdrawalLockedByA2(no)) return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                    var facts = lateConflicts.conflicts(List.of(no)).stream().findFirst().orElse(null);
                    if (facts == null || !ref.equals(facts.ref())) return ApiResult.fail(409, "LATE_CONFLICT_STALE");
                    var conflict = facts.view();
                    if (!conflict.needsReview()) return ApiResult.fail(409, "LATE_CONFLICT_NOT_PENDING");
                    if (facts.recheckedAt() == null || facts.recheckAuditId() == null) {
                        return ApiResult.fail(409, "LATE_CONFLICT_RECHECK_REQUIRED");
                    }
                    String operator = AdminActorResolver.resolve(null);
                    LocalDateTime now = LocalDateTime.now(clock).withNano(0);
                    lateConflicts.recordReview(no, ref, conclusion, reason, operator,
                            facts.recheckedAt(), facts.recheckAuditId(), now);
                    auditLogService.recordRequired(AuditLogWriteRequest.builder().action("D2_LATE_CONFLICT_REVIEW")
                            .resourceType("WITHDRAWAL").resourceId(no).bizNo(no).userId(order.userId())
                            .actorType("ADMIN").actorUsername(operator).riskLevel("CRITICAL").result("SUCCESS")
                            .detail(Map.of("ref", ref, "conclusion", conclusion, "reason", reason,
                                    "recheckAuditId", facts.recheckAuditId(), "recheckedAt", facts.recheckedAt().toString(),
                                    "idempotencyKey", key.trim())).build());
                    return ApiResult.ok(new D2LateConflict(ref, facts.channel(), facts.kind(), facts.receivedAt(),
                            facts.recheckedAt(), false, new D2LateConflict.Review(conclusion, reason, operator, now)));
                });
    }

    /**
     * Closes the only server-controlled SENT -> CONFIRMED transition.
     *
     * <p>A chain transaction hash is mandatory, immutable and single-use. The
     * status CAS, A2 audit and A4 event share one transaction; any outbox
     * failure rolls the confirmation back instead of leaving L3 with a
     * counterfeit terminal fact.</p>
     */
    @Transactional(rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<WithdrawalOrderView> confirmWithdrawal(
            String withdrawalNo,
            String idempotencyKey,
            WithdrawalConfirmationRequest request) {
        if (!StringUtils.hasText(withdrawalNo)) {
            return ApiResult.fail(400, "WITHDRAWAL_NO_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey) || idempotencyKey.trim().length() > 128) {
            return ApiResult.fail(400, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || !validReason(request.reason())) {
            return ApiResult.fail(400, OpsErrorCode.REASON_REQUIRED.name());
        }
        String txHash = trimToEmpty(request.chainTxHash());
        if (!txHash.matches("^[A-Za-z0-9:_-]{16,128}$")) {
            return ApiResult.fail(400, "WITHDRAWAL_CHAIN_TX_HASH_INVALID");
        }
        String normalizedNo = withdrawalNo.trim();
        String operator = AdminActorResolver.resolve(request.operator());
        String requestHash = sha256(String.join("|",
                "D2_CONFIRM", normalizedNo, txHash, request.reason().trim(), operator));
        var originOrder = withdrawalRecoveryTarget(normalizedNo);
        return (ApiResult<WithdrawalOrderView>) (ApiResult) idempotencyService.executeBoundTargets(
                "D2_CONFIRM_" + normalizedNo,
                idempotencyKey.trim(),
                requestHash,
                ApiResult.class, "finance_d2_read", List.of(
                        new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target("CONFIRM", "D2", "withdrawal", originOrder.id())),
                () -> confirmWithdrawalOnce(normalizedNo, txHash, request.reason().trim(), operator));
    }

    private ApiResult<WithdrawalOrderView> confirmWithdrawalOnce(
            String withdrawalNo,
            String chainTxHash,
            String reason,
            String operator) {
        WithdrawalOrderView order = withdrawalRepository.findByWithdrawalNo(withdrawalNo).orElse(null);
        if (order == null) return ApiResult.fail(404, "WITHDRAWAL_NOT_FOUND");
        if ("BANK-VND".equals(order.chain())) return ApiResult.fail(409, "BANK_PAYOUT_PROVIDER_CONFIRMATION_REQUIRED");
        if (withdrawalPayoutFinalizer.requiresProviderProof(withdrawalNo))
            return ApiResult.fail(409, "PROVIDER_CHAIN_CONFIRMATION_REQUIRED");
        if (!D2WithdrawalStateMachine.SENT.equals(D2WithdrawalStateMachine.canonical(order.status()))) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "WITHDRAWAL_CONFIRM_REQUIRES_SENT");
        }
        if (StringUtils.hasText(order.chainTxHash())
                && !order.chainTxHash().trim().equals(chainTxHash)) {
            return ApiResult.fail(409, "WITHDRAWAL_CHAIN_TX_HASH_CONFLICT");
        }
        if (withdrawalRepository.chainTxHashUsedByOtherWithdrawal(withdrawalNo, chainTxHash)) {
            return ApiResult.fail(409, "WITHDRAWAL_CHAIN_TX_HASH_ALREADY_USED");
        }
        LocalDateTime confirmedAt = LocalDateTime.now(clock).withNano(0);
        withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
        if (currentPayoutAttempt(order) > 1) return ApiResult.fail(409, "PROVIDER_CHAIN_CONFIRMATION_REQUIRED");
        if (!withdrawalRepository.confirmSent(
                withdrawalNo, order.status(), chainTxHash, confirmedAt)) {
            return ApiResult.fail(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        boolean cashSettled = withdrawalPayoutFinalizer.settleManualConfirmation(
                withdrawalNo,order.userId(),order.amount(),order.nexBurned(),confirmedAt);
        Map<String, Object> detail = linked(
                "from", D2WithdrawalStateMachine.canonical(order.status()),
                "to", D2WithdrawalStateMachine.CONFIRMED,
                "chainTxHash", chainTxHash,
                "confirmedAt", confirmedAt,
                "cashSettlement", cashSettled ? "SETTLED" : "UNKNOWN",
                "reason", reason);
        auditRequired(
                "D2_WITHDRAWAL_CHAIN_CONFIRMED",
                "WITHDRAWAL",
                withdrawalNo,
                operator,
                detail);
        eventOutboxService.publish(
                "WITHDRAWAL",
                withdrawalNo,
                "withdraw.confirmed",
                linked(
                        "withdrawal_id", withdrawalNo,
                        "amount", order.amount(),
                        "currency", order.asset(),
                        "state", D2WithdrawalStateMachine.CONFIRMED,
                        "chain_tx_hash", chainTxHash,
                        "confirmed_at", confirmedAt,
                        "operator", operator,
                        "reason", reason));
        WithdrawalOrderView updated = withdrawalRepository.findByWithdrawalNo(withdrawalNo).orElse(null);
        if(updated==null) throw new ffdd.opsconsole.shared.exception.BizException(409,"WITHDRAWAL_RELOAD_FAILED");
        return ApiResult.ok(updated);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> reviewWithdrawalsBatch(
            String idempotencyKey,
            WithdrawalBatchReviewRequest request) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || request.withdrawalIds() == null || !StringUtils.hasText(request.action())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_BATCH_INVALID");
        }
        List<String> canonicalIds = request.withdrawalIds().stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .sorted()
                .toList();
        if (canonicalIds.isEmpty() || canonicalIds.size() > 100) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_BATCH_INVALID");
        }
        if (!validReason(request.reason())) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("APPROVE", "REJECT", "DELAY", "FREEZE").contains(action)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_BATCH_ACTION_INVALID");
        }
        var recoveryTargets = canonicalIds.stream().map(this::withdrawalRecoveryTarget).distinct()
                .sorted(java.util.Comparator.comparing(ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target::id)).toList();
        var executionIds = recoveryTargets.stream().map(ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target::id).toList();
        String requestHash = d2CompatibleRequestHash("D2_BATCH_" + action, idempotencyKey.trim(),
                d2BatchRequestHash(action, canonicalIds, request), d2BatchRequestHash(action, executionIds, request));
        @SuppressWarnings({"rawtypes", "unchecked"})
        ApiResult<Map<String, Object>> result = (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBoundTargets(
                "D2_BATCH_" + action,
                idempotencyKey.trim(),
                requestHash,
                ApiResult.class, "finance_d2_read", recoveryTargets,
                () -> executeD2Batch(idempotencyKey.trim(), request, action, executionIds));
        return result;
    }

    private ApiResult<Map<String, Object>> executeD2Batch(
            String idempotencyKey,
            WithdrawalBatchReviewRequest request,
            String action,
            List<String> canonicalIds) {
        BigDecimal threshold = "APPROVE".equals(action) ? D2WithdrawalReviewThreshold.require(configFacade) : null;
        List<String> accepted = new java.util.ArrayList<>();
        List<String> rejected = new java.util.ArrayList<>();
        List<Map<String, Object>> conflicts = new java.util.ArrayList<>();
        for (String withdrawalId : canonicalIds) {
            if (isWithdrawalLockedByA2(withdrawalId)) {
                conflicts.add(Map.of("withdrawalId", withdrawalId, "reason", "OBJECT_LOCKED_BY_A2"));
                continue;
            }
            WithdrawalOrderView order = withdrawalRepository.findByWithdrawalNo(withdrawalId).orElse(null);
            if (order == null) {
                conflicts.add(Map.of("withdrawalId", withdrawalId, "reason", "WITHDRAWAL_NOT_FOUND"));
                continue;
            }
            if (threshold != null && D2WithdrawalReviewThreshold.applies(threshold, order.amount())) {
                rejected.add(withdrawalId);
                continue;
            }
            ApiResult<WithdrawalOrderView> item = executeD2Review(
                    withdrawalId,
                    sha256("D2_ITEM|" + idempotencyKey + "|" + withdrawalId),
                    request.toSingleRequest(), threshold);
            if (item.getCode() == 0) {
                accepted.add(withdrawalId);
            } else {
                conflicts.add(Map.of("withdrawalId", withdrawalId, "reason", item.getMessage()));
            }
        }
        String batchId = "D2B-" + sha256(idempotencyKey).substring(0, 16).toUpperCase(Locale.ROOT);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("batchId", batchId);
        data.put("accepted", accepted);
        data.put("rejected", rejected);
        data.put("conflicts", conflicts);
        data.put("reason", rejected.isEmpty() ? "" : "LARGE_AMOUNT_REQUIRES_SINGLE_MANUAL_REVIEW");
        auditRequired("D2_WITHDRAWAL_BATCH_" + action, "WITHDRAWAL_BATCH", batchId,
                AdminActorResolver.resolve(request.operator()), Map.of(
                        "accepted", accepted, "rejected", rejected, "conflicts", conflicts,
                        "reason", request.reason().trim(), "idempotencyKey", idempotencyKey));
        return ApiResult.ok(data);
    }

    private boolean isWithdrawalLockedByA2(String withdrawalNo) {
        return !A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("D", "withdrawal", withdrawalNo) > 0;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<WithdrawalOrderView> executeD2Review(
            String withdrawalNo,
            String idempotencyKey,
            WithdrawalReviewRequest request,
            BigDecimal batchThreshold) {
        var recoveryTarget = withdrawalRecoveryTarget(withdrawalNo);
        String requestHash = d2CompatibleRequestHash("D2_REVIEW_" + withdrawalNo, idempotencyKey,
                d2RequestHash(withdrawalNo, request), d2RequestHash(recoveryTarget.id(), request));
        ApiResult<WithdrawalOrderView> result = (ApiResult<WithdrawalOrderView>) (ApiResult) idempotencyService.executeBoundTargets(
                "D2_REVIEW_" + withdrawalNo,
                idempotencyKey,
                requestHash,
                ApiResult.class, "finance_d2_read", List.of(recoveryTarget),
                () -> executeD2ReviewOnce(withdrawalNo, idempotencyKey, request, batchThreshold));
        // These exact replies occur before any withdrawal/reserve mutation. Older
        // durable receipts used 503; project their known rejection as 409 even on
        // replay, without deleting a receipt or weakening unknown-outcome handling.
        if (result.getCode() == 503 && result.getMessage() != null && Set.of("K3_WITHDRAWAL_FACTS_UNAVAILABLE",
                "K4_RISK_SCORE_UNAVAILABLE", "K3_WITHDRAWAL_DECISION_UNAVAILABLE").contains(result.getMessage())) {
            return ApiResult.fail(409, result.getMessage());
        }
        return result;
    }

    private ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target withdrawalRecoveryTarget(String suppliedNo) {
        var original = withdrawalRepository.findByWithdrawalNo(suppliedNo).orElse(null);
        return new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                "REVIEW", "D2", "withdrawal", original == null ? suppliedNo : original.withdrawalNo());
    }

    private String d2CompatibleRequestHash(String scope, String key, String legacyHash, String canonicalHash) {
        if (legacyHash.equals(canonicalHash)) return canonicalHash;
        var existing = idempotencyService.recoveryStatus(scope, key, legacyHash);
        return existing == AdminIdempotencyService.RecoveryStatus.NOT_FOUND || existing == AdminIdempotencyService.RecoveryStatus.MISMATCH
                ? canonicalHash : legacyHash;
    }

    private ApiResult<WithdrawalOrderView> executeD2ReviewOnce(
            String withdrawalNo,
            String idempotencyKey,
            WithdrawalReviewRequest request,
            BigDecimal batchThreshold) {
        WithdrawalOrderView order = withdrawalRepository.findByWithdrawalNo(withdrawalNo).orElse(null);
        if (order == null) {
            return ApiResult.fail(404, "WITHDRAWAL_NOT_FOUND");
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        if ("CLOSE".equals(action)) {
            return closeReturnedWithdrawal(order, idempotencyKey, request);
        }
        if ("REFUND_CLOSE".equals(action)) {
            if (RETIRED_HDPAY_REFUND.equals(trimToEmpty(request.reasonCode()))) {
                return refundRetiredHdPayWithdrawal(order, idempotencyKey, request);
            }
            return refundAndCloseFrozenWithdrawal(order, idempotencyKey, request);
        }
        if (RETRY_PAYOUT.equals(action)) {
            return retryReturnedPayout(order, idempotencyKey, request);
        }
        D2CurrentRisk currentRisk = null;
        WithdrawalCompliancePolicy compliance = null;
        boolean strongReview = false;
        if (withdrawalPayoutFinalizer.providerDispatchStarted(withdrawalNo,order.userId()))
            return ApiResult.fail(409,"CREGIS_PAYOUT_ALREADY_DISPATCHED");
        int attemptNo = currentPayoutAttempt(order);
        if (attemptNo > 1) {
            order = withdrawalRepository.findByWithdrawalNo(order.withdrawalNo()).orElse(null);
            if (order == null) return ApiResult.fail(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        // A bank failure is already atomically refunded by its provider finalizer. An unknown
        // result may still be paid: the generic D2 refund must never consume another order's reserve.
        if ("BANK-VND".equals(order.chain()) && "REFUND".equals(action))
            return ApiResult.fail(409, "BANK_PAYOUT_PROVIDER_REFUND_REQUIRED");
        if ("BANK-VND".equals(order.chain()) && !Set.of("REVIEW_PENDING", "REVIEWING", "REVIEW_PASSED", "EXTENDED_HOLD", "DELAYED", "FROZEN").contains(order.status()))
            return ApiResult.fail(409, "BANK_PAYOUT_ALREADY_DISPATCHED");
        if ("BANK-VND".equals(order.chain()) && "APPROVE".equals(action)) {
            if (appWithdrawalMapper.lockActiveUser(order.userId()) == null) return ApiResult.fail(409, "USER_NOT_FOUND");
            var payout = bankWithdrawalMapper.lockOrder(withdrawalNo);
            var quote = payout == null ? null : bankWithdrawalMapper.quote(payout.quoteNo());
            var beneficiary = bankWithdrawalMapper.lockBeneficiary(order.userId());
            String recipientBlock = BankWithdrawalEligibility.quoteBlock(beneficiary, quote,
                    payout != null && payoutReadiness.userSelectedBank(payout.provider()));
            if (recipientBlock != null) return ApiResult.fail(409, recipientBlock);
        }
        if ("APPROVE".equals(action)) {
            if (WithdrawalCompliancePolicy.supports(order.chain()))
                compliance = WithdrawalCompliancePolicy.require(growthRhythmFacade.snapshot())
                        .withOrderThreshold(withdrawalRepository.findComplianceThreshold(order.withdrawalNo()));
            BigDecimal threshold = batchThreshold == null ? D2WithdrawalReviewThreshold.require(configFacade) : batchThreshold;
            strongReview = D2WithdrawalReviewThreshold.applies(threshold, order.amount());
            currentRisk = currentD2Risk(order, LocalDateTime.now(clock));
            if (currentRisk.failureReason() != null) {
                return ApiResult.fail(409, currentRisk.failureReason());
            }
            if ("freeze".equals(currentRisk.k3Action())) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_CURRENT_ROUTE_REQUIRES_FREEZE");
            }
            if ("delay".equals(currentRisk.k3Action())) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "K3_CURRENT_ROUTE_REQUIRES_DELAY");
            }
        }
        ApiResult<WithdrawalOrderView> formGuard = validateD2ActionFields(action, request, strongReview, order.chain());
        if (formGuard != null) {
            return formGuard;
        }
        if (!isD2RoleAllowed(action, strongReview)) {
            return ApiResult.fail(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
        }
        if (withdrawalRepository.isFrozenByUserStatus(order.withdrawalNo())) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "WITHDRAWAL_FROZEN_BY_C2_USER_STATUS");
        }
        if ("USDT-ERC20".equals(order.chain()) && "REFUND".equals(action)
                && D2WithdrawalStateMachine.TX_ORPHANED.equals(D2WithdrawalStateMachine.canonical(order.status()))) {
            return ApiResult.fail(409, "ERC20_ORPHANED_REFUND_FORBIDDEN");
        }
        String authenticatedOperator = AdminActorResolver.resolve(request.operator());
        String newStatus = D2WithdrawalStateMachine.next(order.status(), action);
        if (newStatus == null) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        int dailyLimitCount = withdrawalDailyLimitCount();
        if ("APPROVE".equals(action)) {
            ApiResult<Void> disclosureGate = disclosureGateFacade.checkUserGate(
                    order.userId(), "withdraw", order.withdrawalNo());
            if (disclosureGate.getCode() != 0) {
                return ApiResult.fail(disclosureGate.getCode(), disclosureGate.getMessage());
            }
            String blockedReason = approvalBlockReason(order, dailyLimitCount);
            if (blockedReason != null) {
                auditWithdrawalReviewBlocked(order, action, blockedReason, dailyLimitCount, idempotencyKey, request);
                int httpStatus = OpsErrorCode.COVERAGE_UNAVAILABLE.name().equals(blockedReason)
                        ? OpsErrorCode.COVERAGE_UNAVAILABLE.httpStatus()
                        : OpsErrorCode.COVERAGE_BELOW_REDLINE.name().equals(blockedReason)
                                ? OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus()
                                : OpsErrorCode.VALIDATION_FAILED.httpStatus();
                return ApiResult.fail(httpStatus, blockedReason);
            }
        }
        String failureReason = d2FailureReason(action, request);
        LocalDateTime reviewAt = Set.of("DELAY", "FREEZE").contains(action)
                ? parseD2ReviewAt(request.reviewAt()) : null;
        // Scoped USDT approvals have already passed the current compliance window.
        if ("APPROVE".equals(action)) {
            reviewAt = compliance != null ? LocalDateTime.now(clock)
                    : order.holdUntil() != null ? order.holdUntil() : LocalDateTime.now(clock);
        }
        String owner = Set.of("DELAY", "FREEZE").contains(action) ? request.owner().trim()
                : compliance != null && compliance.reviewRequired(order.chain()) ? compliance.approvalOwner() : null;
        String period = "FREEZE".equals(action) ? request.period().trim().toUpperCase(Locale.ROOT) : null;
        String previousStatus = "FREEZE".equals(action) ? D2WithdrawalStateMachine.canonical(order.status()) : null;
        boolean refundsCash = Set.of("REJECT", "REFUND").contains(action);
        if (attemptNo > 1 && (refundsCash || "APPROVE".equals(action))
                && (!hasRoundCashReservation(order, attemptNo) || !hasRoundTreasuryReserve(order, attemptNo))) {
            return ApiResult.fail(409, "RESERVATION_UNPROVEN");
        }
        if (attemptNo == 1 && refundsCash) {
            withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
            if (!withdrawalFunds.hasCashReservation(order.withdrawalNo(),order.userId(),order.amount(),order.nexBurned()))
                return ApiResult.fail(409,"该笔提现的预留资金尚未核实，请复核后重试");
        }
        if ("REJECT".equals(action)) {
            if (!withdrawalRepository.transitionStatusWithLifecycle(
                    order.withdrawalNo(), order.status(), D2WithdrawalStateMachine.REVIEW_REJECTED,
                    failureReason, null, null, null, null)) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "WITHDRAWAL_STATE_CONFLICT");
            }
            auditRequired("D2_WITHDRAWAL_REVIEW_REJECTED", "WITHDRAWAL", order.withdrawalNo(), authenticatedOperator,
                    Map.of("from", D2WithdrawalStateMachine.canonical(order.status()),
                            "to", D2WithdrawalStateMachine.REVIEW_REJECTED,
                            "reasonCode", request.reasonCode().trim(), "reason", request.reason().trim()));
            publishD2Event(order, "withdraw.rejected", D2WithdrawalStateMachine.REVIEW_REJECTED, request.reason().trim(), request, attemptNo);
            refundD2Cash(order, attemptNo, request.reason().trim(), false);
            if ("BANK-VND".equals(order.chain()))
                treasuryLedgerRepository.reverseLegacyBankWithdrawalReserve(
                        order.withdrawalNo(), order.amount(), LocalDateTime.now(clock));
            if (!withdrawalRepository.transitionStatusWithLifecycle(
                    order.withdrawalNo(), D2WithdrawalStateMachine.REVIEW_REJECTED, D2WithdrawalStateMachine.REFUNDED,
                    failureReason, null, null, null, null)) {
                throw new IllegalStateException("D2_REJECT_REFUND_STATE_CONFLICT");
            }
            publishD2Event(order, "withdraw.refunded", D2WithdrawalStateMachine.REFUNDED, request.reason().trim(), request, attemptNo);
            newStatus = D2WithdrawalStateMachine.REFUNDED;
        } else if (!withdrawalRepository.transitionStatusWithLifecycle(
                order.withdrawalNo(), order.status(), newStatus, failureReason,
                reviewAt, owner, period, previousStatus)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "WITHDRAWAL_STATE_CONFLICT");
        }
        if ("APPROVE".equals(action)) {
            if ("BANK-VND".equals(order.chain()) && (bankWithdrawalMapper == null
                    || bankWithdrawalMapper.approveRisk(order.withdrawalNo(), currentRisk.fingerprint()) != 1))
                throw new IllegalStateException("BANK_PAYOUT_APPROVAL_SNAPSHOT_UNAVAILABLE");
            // Bank funds are already reserved in wallet.pending_withdraw and the canonical
            // order/quote. D3 cash is posted only after verified HDPay success.
            if (attemptNo == 1 && !"BANK-VND".equals(order.chain()))
                treasuryLedgerRepository.recordWithdrawalReserve(
                        order.withdrawalNo(), order.amount(), request.reason().trim(), authenticatedOperator, idempotencyKey);
        }
        if ("REFUND".equals(action)) {
            refundD2Cash(order, attemptNo, request.reason().trim(), false);
        }
        WithdrawalOrderView updated = withdrawalRepository.findByWithdrawalNo(order.withdrawalNo())
                .orElse(null);
        if (updated == null) {
            throw new ffdd.opsconsole.shared.exception.BizException(409,"WITHDRAWAL_RELOAD_FAILED");
        }
        Map<String, Object> detail = withdrawalReviewAuditDetail(
                order, newStatus, dailyLimitCount, request.reason().trim(), idempotencyKey.trim());
        detail.put("reasonCode", trimToEmpty(request.reasonCode()));
        detail.put("holdDays", request.holdDays());
        detail.put("period", trimToEmpty(request.period()));
        detail.put("owner", trimToEmpty(request.owner()));
        detail.put("reviewAt", trimToEmpty(request.reviewAt()));
        if (attemptNo > 1) detail.put("payoutAttemptNo", attemptNo);
        if (compliance != null) {
            detail.put("complianceReviewRequired", compliance.reviewRequired(order.chain()));
            detail.put("complianceRuleVersion", compliance.versionMaterial());
            detail.put("complianceApprovalOwner", trimToEmpty(owner));
        }
        auditRequired("D2_WITHDRAWAL_REVIEW_" + action, "WITHDRAWAL", order.withdrawalNo(), authenticatedOperator, detail);
        if (!"REJECT".equals(action)) {
            publishD2Event(order, "withdraw." + d2EventAction(action), newStatus, request.reason().trim(), request, attemptNo);
        }
        return ApiResult.ok(updated);
    }

    private int currentPayoutAttempt(WithdrawalOrderView order) {
        if (retryFunding == null || order.chain() == null || !WithdrawalCompliancePolicy.supports(order.chain())) return 1;
        Integer attemptNo = retryFunding.currentAttemptNo(order.withdrawalNo(), true);
        if (attemptNo == null || attemptNo < 1) throw new BizException(409, "WITHDRAWAL_STATE_CONFLICT");
        return attemptNo;
    }

    private boolean hasRoundCashReservation(WithdrawalOrderView order, int attemptNo) {
        return withdrawalFunds.hasCashReservation(order.withdrawalNo(), order.userId(), order.amount(), order.nexBurned(), attemptNo);
    }

    private boolean hasRoundTreasuryReserve(WithdrawalOrderView order, int attemptNo) {
        return treasuryLedgerRepository.hasActiveCregisPayoutReserve(order.withdrawalNo(), attemptNo, order.amount());
    }

    private void refundD2Cash(WithdrawalOrderView order, int attemptNo, String reason, boolean frozenClose) {
        String no = order.withdrawalNo();
        var before = withdrawalFunds.begin(order.userId());
        if (attemptNo > 1) {
            treasuryLedgerRepository.refundCregisWithdrawalRound(no, attemptNo, order.userId(), order.amount(), order.nexBurned(), reason);
            withdrawalFunds.returned(before, no, attemptNo);
        } else {
            if (frozenClose) {
                treasuryLedgerRepository.refundFrozenWithdrawal(no, order.userId(), order.amount(), order.asset(), order.nexBurned(), reason);
            } else {
                treasuryLedgerRepository.refundWithdrawal(no, order.userId(), order.amount(), order.asset(), order.nexBurned(), reason);
            }
            withdrawalFunds.returned(before, no);
        }
    }

    private ApiResult<WithdrawalOrderView> retryReturnedPayout(
            WithdrawalOrderView original, String idempotencyKey, WithdrawalReviewRequest request) {
        if (request.payoutAttemptNo() == null || request.payoutAttemptNo() < 1
                || request.payoutAttemptNo() > Integer.MAX_VALUE) {
            return ApiResult.fail(422, "RETRY_ROUND_REQUIRED");
        }
        String no = original.withdrawalNo();
        if (retryFunding.lockCustomer(original.userId()) == null) {
            return ApiResult.fail(409, "WITHDRAWAL_USER_STATUS_BLOCKED");
        }
        Integer currentAttempt = retryFunding.currentAttemptNo(no, true);
        var order = withdrawalRepository.findByWithdrawalNo(no).orElse(null);
        if (currentAttempt == null || order == null || !D2WithdrawalActions.isRetryStatus(order)) {
            return ApiResult.fail(409, OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        if (request.payoutAttemptNo().longValue() != currentAttempt.longValue()) {
            return ApiResult.fail(409, "RETRY_ROUND_STALE");
        }
        if (isWithdrawalLockedByA2(no)) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        var candidate = retryFunding.candidate(no, true);
        if (candidate == null || candidate.payoutAttemptNo() != currentAttempt) {
            return ApiResult.fail(409, OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        LocalDateTime now = LocalDateTime.now(clock);
        var preflight = retryPayoutPreflight(order, candidate, this::readReviewThreshold, request, now);
        if (preflight.rejection() != null) {
            return ApiResult.fail(preflight.rejection().getCode(), preflight.rejection().getMessage());
        }
        String reason = request.reason().trim();
        String operator = AdminActorResolver.resolve(request.operator());
        var compliance = preflight.compliance();
        String owner = compliance.reviewRequired(order.chain()) ? compliance.approvalOwner() : null;
        int acceptedAttempt = retryFunding.accept(preflight.funding(), reason, operator, idempotencyKey, owner, now);
        var updated = withdrawalRepository.findByWithdrawalNo(no)
                .orElseThrow(() -> new BizException(409, "WITHDRAWAL_RELOAD_FAILED"));
        auditRequired("D2_WITHDRAWAL_REVIEW_RETRY_PAYOUT", "WITHDRAWAL", no, operator, Map.of(
                "from", D2WithdrawalStateMachine.TX_FAILED, "to", D2WithdrawalStateMachine.REVIEW_PASSED,
                "previousPayoutAttemptNo", currentAttempt, "payoutAttemptNo", acceptedAttempt,
                "reason", reason, "idempotencyKey", idempotencyKey));
        eventOutboxService.publish("WITHDRAWAL", no, "withdraw.approved", canonicalApprovedPayload(updated, reason, operator));
        return ApiResult.ok(updated);
    }

    private RetryPayoutPreflight retryPayoutPreflight(
            WithdrawalOrderView order, WithdrawalRetryFundingService.Candidate candidate,
            Supplier<BigDecimal> readThreshold, WithdrawalReviewRequest request, LocalDateTime now) {
        WithdrawalCompliancePolicy compliance;
        try {
            compliance = WithdrawalCompliancePolicy.read(growthRhythmFacade.snapshot());
        } catch (RuntimeException unavailable) {
            return RetryPayoutPreflight.blocked(409, "H1_WITHDRAWAL_DIAL_UNAVAILABLE");
        }
        if (compliance == null) return RetryPayoutPreflight.blocked(409, "H1_WITHDRAWAL_DIAL_UNAVAILABLE");
        BigDecimal threshold = readThreshold.get();
        if (threshold == null) return RetryPayoutPreflight.blocked(409, D2WithdrawalReviewThreshold.UNAVAILABLE);
        boolean locked = request != null;
        if (locked) {
            boolean strong = D2WithdrawalReviewThreshold.applies(threshold, order.amount());
            if (!isD2RoleAllowed(RETRY_PAYOUT, strong)) {
                return RetryPayoutPreflight.blocked(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
            }
            if (strong && !Boolean.TRUE.equals(request.addressVerified())) {
                return RetryPayoutPreflight.blocked(422, "WITHDRAWAL_ADDRESS_CONFIRMATION_REQUIRED");
            }
        }
        D2CurrentRisk risk;
        try {
            risk = currentD2Risk(order, now);
        } catch (DataAccessException unavailable) {
            return RetryPayoutPreflight.blocked(409, "K3_WITHDRAWAL_FACTS_UNAVAILABLE");
        }
        if (risk.failureReason() != null) return RetryPayoutPreflight.blocked(409, risk.failureReason());
        if ("freeze".equals(risk.k3Action())) return RetryPayoutPreflight.blocked(422, "K3_CURRENT_ROUTE_REQUIRES_FREEZE");
        if ("delay".equals(risk.k3Action())) return RetryPayoutPreflight.blocked(422, "K3_CURRENT_ROUTE_REQUIRES_DELAY");
        var disclosure = locked ? disclosureGateFacade.checkUserGate(order.userId(), "withdraw", order.withdrawalNo())
                : disclosureGateFacade.previewUserGate(order.userId(), "withdraw");
        if (disclosure.getCode() != 0) {
            return RetryPayoutPreflight.blocked(disclosure.getCode(), disclosure.getMessage());
        }
        String blocked;
        try {
            blocked = approvalBlockReason(order, withdrawalDailyLimitCount(), now, compliance);
        } catch (BizException unavailable) {
            return RetryPayoutPreflight.blocked(unavailable.getCode(), unavailable.getMessage());
        }
        if (blocked != null) {
            int status = OpsErrorCode.COVERAGE_UNAVAILABLE.name().equals(blocked) ? 409 : 422;
            return RetryPayoutPreflight.blocked(status, blocked);
        }
        var funding = retryFunding.check(candidate, locked);
        return funding.blockedReason() == null ? new RetryPayoutPreflight(null, compliance, funding)
                : RetryPayoutPreflight.blocked(409, funding.blockedReason());
    }

    private record RetryPayoutPreflight(ApiResult<Void> rejection, WithdrawalCompliancePolicy compliance,
                                       WithdrawalRetryFundingService.FundingCheck funding) {
        private static RetryPayoutPreflight blocked(int status, String reason) {
            return new RetryPayoutPreflight(ApiResult.fail(status >= 500 ? 409 : status, reason), null, null);
        }
    }

    private ApiResult<WithdrawalOrderView> closeReturnedWithdrawal(
            WithdrawalOrderView order, String idempotencyKey, WithdrawalReviewRequest request) {
        String newStatus = D2WithdrawalStateMachine.next(order.status(), "CLOSE");
        if (newStatus == null) {
            return ApiResult.fail(409, OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        String orderNo = order.withdrawalNo();
        String blockedReason = withdrawalPayoutFinalizer.closeReturnedPayout(orderNo, order.userId(), order.status());
        if (blockedReason != null) {
            return ApiResult.fail(409, blockedReason);
        }
        var updated = withdrawalRepository.findByWithdrawalNo(orderNo)
                .orElseThrow(() -> new BizException(409, "WITHDRAWAL_RELOAD_FAILED"));
        int attemptNo = currentPayoutAttempt(order);
        auditRequired("D2_WITHDRAWAL_REVIEW_CLOSE", "WITHDRAWAL", orderNo,
                AdminActorResolver.resolve(request.operator()), Map.of(
                        "from", D2WithdrawalStateMachine.canonical(order.status()), "to", newStatus,
                        "reason", request.reason().trim(), "idempotencyKey", idempotencyKey,
                        "payoutAttemptNo", attemptNo));
        return ApiResult.ok(updated);
    }

    static final String RETIRED_HDPAY_REFUND = "HDPAY_RETIRED_MANUAL_REFUND";
    private static final Map<String, BigDecimal> RETIRED_HDPAY_REFUNDS = Map.of(
            "WD-2EA041BA139D413EB7B4CEF694BBE18D", new BigDecimal("3.6462"),
            "WD-A9F7E72BD88145A593B6982C5F54987A", new BigDecimal("3.0026"),
            "WD-4768F4839E78400AB50A592BE914D1CE", new BigDecimal("3.0000"));

    private ApiResult<WithdrawalOrderView> refundRetiredHdPayWithdrawal(
            WithdrawalOrderView order, String idempotencyKey, WithdrawalReviewRequest request) {
        String no = order.withdrawalNo();
        BigDecimal approvedAmount = RETIRED_HDPAY_REFUNDS.get(no);
        if (approvedAmount == null || !Boolean.TRUE.equals(request.fundsVerified())
                || !"BANK-VND".equals(order.chain()) || !"PROCESSING".equals(order.status())
                || order.amount().compareTo(approvedAmount) != 0) {
            return ApiResult.fail(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
        var bank = bankWithdrawalMapper.lockOrder(no);
        if (bank == null || !order.userId().equals(bank.userId())
                || !withdrawalFunds.hasCashReservation(no, order.userId(), approvedAmount, order.nexBurned())) {
            return ApiResult.fail(409, "RESERVATION_UNPROVEN");
        }
        var quote = bankWithdrawalMapper.lockQuote(bank.quoteNo(), order.userId());
        if (quote == null || !no.equals(quote.withdrawalNo()) || quote.amountUsdt().compareTo(approvedAmount) != 0) {
            return ApiResult.fail(409, "BANK_PAYOUT_SNAPSHOT_MISMATCH");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (bankWithdrawalMapper.closeRetiredHdPay(no, now) != 1) {
            return ApiResult.fail(409, "BANK_PAYOUT_EVIDENCE_CONFLICT");
        }
        if (bankWithdrawalMapper.closeRetiredHdPayWithdrawal(no, order.userId(), approvedAmount, now) != 1) {
            throw new BizException(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        String reason = request.reason().trim();
        String operator = AdminActorResolver.resolve(request.operator());
        refundD2Cash(order, 1, reason, true);
        auditRequired("D2_WITHDRAWAL_REVIEW_REFUND_CLOSE", "WITHDRAWAL", no, operator, Map.of(
                "from", order.status(), "to", D2WithdrawalStateMachine.REFUNDED,
                "reasonCode", RETIRED_HDPAY_REFUND, "reason", reason, "idempotencyKey", idempotencyKey));
        var payload = linked("withdrawal_id", no, "user_id", order.userId(), "amount", approvedAmount,
                "currency", "USDT", "state", D2WithdrawalStateMachine.REFUNDED, "operator", operator,
                "reason", reason, "rail", "BANK-VND", "amount_vnd", quote.amountVnd(),
                "address_hash", sha256(trimToEmpty(order.targetAddress())));
        if (order.riskScore() == null) payload.put("risk_score_status", "UNAVAILABLE");
        else payload.put("risk_score", order.riskScore());
        eventOutboxService.publish("WITHDRAWAL", no, "withdraw.refunded", payload);
        return ApiResult.ok(withdrawalRepository.findByWithdrawalNo(no)
                .orElseThrow(() -> new BizException(409, "WITHDRAWAL_RELOAD_FAILED")));
    }

    private ApiResult<WithdrawalOrderView> refundAndCloseFrozenWithdrawal(
            WithdrawalOrderView order, String idempotencyKey, WithdrawalReviewRequest request) {
        String no = order.withdrawalNo();
        withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
        int attemptNo = currentPayoutAttempt(order);
        if (attemptNo > 1) {
            order = withdrawalRepository.findByWithdrawalNo(no).orElse(null);
            if (order == null) return ApiResult.fail(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        var eligibility = refundCloseEligibility(order, attemptNo);
        if (eligibility.blockedReason() != null) return ApiResult.fail(409, eligibility.blockedReason());
        String reason = request.reason().trim();
        String operator = AdminActorResolver.resolve(request.operator());
        if (!withdrawalFunds.closeFrozenRefund(no, order.userId(), reason)) {
            return ApiResult.fail(409, "WITHDRAWAL_STATE_CONFLICT");
        }
        refundD2Cash(order, attemptNo, reason, true);
        auditRequired("D2_WITHDRAWAL_REVIEW_REFUND_CLOSE", "WITHDRAWAL", no, operator, Map.of(
                "from", D2WithdrawalStateMachine.FROZEN, "to", D2WithdrawalStateMachine.REFUNDED,
                "reason", reason, "idempotencyKey", idempotencyKey, "payoutAttemptNo", attemptNo));
        var payload = linked("withdrawal_id", no, "user_id", order.userId(), "amount", order.amount(),
                "currency", order.asset(), "state", D2WithdrawalStateMachine.REFUNDED, "operator", operator,
                "reason", reason, "address_hash", sha256(trimToEmpty(order.targetAddress())));
        if (order.riskScore() == null) payload.put("risk_score_status", "UNAVAILABLE");
        else payload.put("risk_score", order.riskScore());
        if (attemptNo > 1) payload.put("payout_attempt_no", attemptNo);
        if (eligibility.bankAmountVnd() != null) {
            payload.put("rail", "BANK-VND");
            payload.put("amount_vnd", eligibility.bankAmountVnd());
        }
        eventOutboxService.publish("WITHDRAWAL", no, "withdraw.refunded", payload);
        return ApiResult.ok(withdrawalRepository.findByWithdrawalNo(no)
                .orElseThrow(() -> new BizException(409, "WITHDRAWAL_RELOAD_FAILED")));
    }

    private record RefundCloseEligibility(String blockedReason, BigDecimal bankAmountVnd) {}

    private RefundCloseEligibility refundCloseEligibility(WithdrawalOrderView order, int attemptNo) {
        String no = order.withdrawalNo();
        boolean bankRail = "BANK-VND".equals(order.chain());
        // Native bank admission takes the cash owner and bank suborder before updating the main order.
        var bank = bankRail ? bankWithdrawalMapper.lockOrder(no) : null;
        String blocked = withdrawalFunds.refundCloseBlockedReason(order, bank);
        if (blocked != null) return new RefundCloseEligibility(blocked, null);
        BigDecimal bankAmount = null;
        if (bankRail) {
            var quote = bankWithdrawalMapper.lockQuote(bank.quoteNo(), order.userId());
            bankAmount = SupportWithdrawalFundSourceService.matchingAllPayQuoteAmount(order, quote);
            if (bankAmount == null) return new RefundCloseEligibility("RESERVATION_UNPROVEN", null);
        }
        boolean treasuryProven = attemptNo > 1 ? hasRoundTreasuryReserve(order, attemptNo)
                : treasuryLedgerRepository.frozenWithdrawalReserveProven(no, order.amount());
        if (!treasuryProven) {
            return new RefundCloseEligibility("RESERVATION_UNPROVEN", null);
        }
        return new RefundCloseEligibility(null, bankAmount);
    }

    /** Releases due lifecycles. H1 low-risk fast-track is re-evaluated, never blindly restored. */
    @Transactional(rollbackFor = Exception.class)
    public int releaseExpiredD2Lifecycles(LocalDateTime now) {
        LocalDateTime effectiveNow = now == null ? LocalDateTime.now(clock) : now;
        var compliance = WithdrawalCompliancePolicy.read(growthRhythmFacade.snapshot());
        int released = 0;
        for (String withdrawalNo : withdrawalRepository.findExpiredLifecycleNos(
                effectiveNow, compliance == null ? null : compliance.enabled(),
                compliance == null ? 0 : compliance.cooldownDays())) {
            if (releaseDueD2Lifecycle(
                    withdrawalNo, effectiveNow, "system:d2-scheduler", D2_SCHEDULED_EXPIRY, null)
                    == D2LifecycleReleaseResult.RELEASED) {
                released++;
            }
        }
        return released;
    }

    /**
     * Executes one due lifecycle through the same K3/K4/B1/D3/A2 state machine used by the scheduler.
     * Development simulation may make the hold due first, but it cannot choose the resulting state.
     */
    @Transactional(rollbackFor = Exception.class)
    public D2LifecycleReleaseResult releaseDueD2Lifecycle(
            String withdrawalNo,
            LocalDateTime now,
            String operator,
            String trigger,
            String operatorReason) {
        LocalDateTime effectiveNow = now == null ? LocalDateTime.now(clock) : now;
        WithdrawalOrderView order = withdrawalRepository.findByWithdrawalNo(withdrawalNo).orElse(null);
        if (order == null
                || order.holdUntil() == null
                || !Set.of(D2WithdrawalStateMachine.EXTENDED_HOLD, D2WithdrawalStateMachine.FROZEN)
                        .contains(D2WithdrawalStateMachine.canonical(order.status()))) {
            return D2LifecycleReleaseResult.NOT_DUE;
        }
        if (D2WithdrawalStateMachine.FROZEN.equals(D2WithdrawalStateMachine.canonical(order.status()))
                && withdrawalRepository.isFrozenByUserStatus(order.withdrawalNo())) {
            return D2LifecycleReleaseResult.NOT_DUE;
        }
        boolean scopedH1Hold = WithdrawalCompliancePolicy.supports(order.chain())
                && D2WithdrawalStateMachine.EXTENDED_HOLD.equals(D2WithdrawalStateMachine.canonical(order.status()))
                && WithdrawalCompliancePolicy.h1Hold(order.lifecycleOwner(), order.previousStatus());
        var compliance = scopedH1Hold ? WithdrawalCompliancePolicy.read(growthRhythmFacade.snapshot()) : null;
        LocalDateTime effectiveHoldUntil = compliance == null ? order.holdUntil()
                : compliance.withOrderThreshold(withdrawalRepository.findComplianceThreshold(order.withdrawalNo()))
                        .holdUntil(order.chain(), order.amount(), order.createdAt());
        if (effectiveHoldUntil.isAfter(effectiveNow)) return D2LifecycleReleaseResult.NOT_DUE;
        if (isWithdrawalLockedByA2(order.withdrawalNo())) {
            return D2LifecycleReleaseResult.LOCKED;
        }
        String authenticatedOperator = StringUtils.hasText(operator) ? operator.trim() : "system:d2-scheduler";
        String canonicalTrigger = DEVELOPMENT_SIMULATED_DUE.equals(trigger)
                ? DEVELOPMENT_SIMULATED_DUE : D2_SCHEDULED_EXPIRY;
        boolean h1FastTrack = Set.of("H1_PHASE_COOLDOWN", "H1_ZERO_DAY_AUTO_REVIEW").contains(trimToEmpty(order.lifecycleOwner()))
                && D2WithdrawalStateMachine.REVIEW_PASSED.equals(
                        D2WithdrawalStateMachine.canonical(order.previousStatus()));
        if (h1FastTrack && retryFunding != null && WithdrawalCompliancePolicy.supports(order.chain())) {
            withdrawalPayoutFinalizer.lockCashCustomer(order.userId());
            h1FastTrack = currentPayoutAttempt(order) == 1;
        }
        D2ExpiryDecision decision = scopedH1Hold && compliance == null
                ? new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        "H1_WITHDRAWAL_DIAL_UNAVAILABLE", "withdraw.review_due", null)
                : h1FastTrack
                ? h1FastTrackDecision(order, effectiveNow)
                : new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        "scheduled-review-due", "withdraw.review_due", null);
        boolean transitioned;
        if (D2WithdrawalStateMachine.EXTENDED_HOLD.equals(decision.status())) {
            transitioned = withdrawalRepository.transitionStatusWithLifecycle(
                    order.withdrawalNo(), order.status(), decision.status(), decision.reason(),
                    decision.nextReviewAt(), "K3_EXPIRY_DELAY", "K3_DELAY_ONCE",
                    D2WithdrawalStateMachine.REVIEW_PENDING);
        } else if (scopedH1Hold && order.holdUntil().isAfter(effectiveNow)) {
            // Only H1-owned USDT windows may end early after the switch or amount policy changes.
            transitioned = withdrawalRepository.transitionStatusWithLifecycle(
                    order.withdrawalNo(), order.status(), decision.status(),
                    D2WithdrawalStateMachine.REVIEW_PASSED.equals(decision.status()) ? null : decision.reason(),
                    D2WithdrawalStateMachine.REVIEW_PASSED.equals(decision.status()) ? effectiveNow : null,
                    null, null, null);
        } else {
            transitioned = withdrawalRepository.releaseExpiredLifecycle(
                    order.withdrawalNo(), order.status(), decision.status(),
                    D2WithdrawalStateMachine.REVIEW_PASSED.equals(decision.status()) ? null : decision.reason(),
                    effectiveNow);
        }
        if (!transitioned) {
            return D2LifecycleReleaseResult.CONFLICT;
        }
        if (D2WithdrawalStateMachine.REVIEW_PASSED.equals(decision.status())) {
            if ("BANK-VND".equals(order.chain()) && (decision.approvedRiskHash() == null
                    || bankWithdrawalMapper.approveRisk(order.withdrawalNo(), decision.approvedRiskHash()) != 1))
                throw new IllegalStateException("BANK_PAYOUT_APPROVAL_SNAPSHOT_UNAVAILABLE");
            if (!"BANK-VND".equals(order.chain()))
                treasuryLedgerRepository.recordWithdrawalReserve(
                        order.withdrawalNo(), order.amount(), decision.reason(), authenticatedOperator,
                        "d2-lifecycle:" + order.withdrawalNo() + ":review-passed");
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("from", D2WithdrawalStateMachine.canonical(order.status()));
        detail.put("to", decision.status());
        detail.put("owner", trimToEmpty(order.lifecycleOwner()));
        detail.put("reviewAt", order.holdUntil());
        detail.put("effectiveReviewAt", effectiveHoldUntil);
        detail.put("period", trimToEmpty(order.freezePeriod()));
        detail.put("cause", decision.reason());
        detail.put("trigger", canonicalTrigger);
        if (StringUtils.hasText(operatorReason)) detail.put("operatorReason", operatorReason.trim());
        if (decision.nextReviewAt() != null) detail.put("nextReviewAt", decision.nextReviewAt());
        String auditAction = switch (decision.status()) {
            case D2WithdrawalStateMachine.REVIEW_PASSED -> "D2_WITHDRAWAL_COOLDOWN_AUTO_APPROVED";
            case D2WithdrawalStateMachine.FROZEN -> "D2_WITHDRAWAL_COOLDOWN_FROZEN";
            case D2WithdrawalStateMachine.EXTENDED_HOLD -> "D2_WITHDRAWAL_COOLDOWN_DELAYED";
            default -> "D2_WITHDRAWAL_REVIEW_DUE";
        };
        auditRequired(auditAction, "WITHDRAWAL", order.withdrawalNo(), authenticatedOperator, detail);
        boolean delayedAgain = decision.nextReviewAt() != null;
        publishD2LifecycleEvent(order, decision.eventName(), decision.status(), decision.reason(),
                delayedAgain ? 7 : null,
                delayedAgain ? "K3_EXPIRY_DELAY" : order.lifecycleOwner(),
                delayedAgain ? decision.nextReviewAt() : order.holdUntil(),
                delayedAgain ? "K3_DELAY_ONCE" : order.freezePeriod(),
                authenticatedOperator, 1);
        return D2LifecycleReleaseResult.RELEASED;
    }

    public enum D2LifecycleReleaseResult {
        RELEASED,
        NOT_DUE,
        LOCKED,
        CONFLICT
    }

    private ApiResult<Map<String, Object>> updateTopupChannelText(
            String channelCode,
            String field,
            String auditAction,
            String idempotencyKey,
            TopupCommandRequest request) {
        TopupChannelDef channel = topupChannel(channelCode);
        if (channel == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TOPUP_CHANNEL_NOT_FOUND");
        }
        if ("fee".equals(field) && "vietqr".equals(channel.code())) {
            return ApiResult.fail(410, "BANK_TOPUP_FEE_RETIRED");
        }
        if ("card".equals(channel.code())) {
            return ApiResult.fail(410, "CARD_TOPUP_CHANNEL_RETIRED");
        }
        if ("max_amount".equals(field) && channel.defaultMaxAmountValue() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TOPUP_CHANNEL_MAX_NOT_SUPPORTED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        CanonicalNumeric value;
        try {
            value = normalizeChannelValue(field, request);
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        String actor = AdminActorResolver.resolve(request.operator());
        String scope = auditAction.replace("_CHANGED", "_") + channel.code().toUpperCase(Locale.ROOT);
        if (!StringUtils.hasText(request.expectedValue())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "EXPECTED_VALUE_REQUIRED");
        }
        return executeD1(scope, idempotencyKey, request, () -> {
            String configKey = channelConfigKey(channel.code(), field);
            BigDecimal fallback = switch (field) {
                case "fee" -> channel.defaultFeeValue();
                case "max_amount" -> channel.defaultMaxAmountValue();
                default -> channel.defaultMinAmountValue();
            };
            String before = configValueForUpdate(configKey, fallback.toPlainString());
            if (!sameDecimal(before, request.expectedValue())) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "CONFIG_VERSION_CONFLICT");
            }
            BigDecimal next = new BigDecimal(value.value());
            BigDecimal min;
            BigDecimal max;
            try {
                min = "min_amount".equals(field)
                        ? next
                        : strictChannelDecimal(channelConfigKey(channel.code(), "min_amount"), channel.defaultMinAmountValue());
                max = "max_amount".equals(field)
                        ? next
                        : channel.defaultMaxAmountValue() == null ? null
                        : strictChannelDecimal(channelConfigKey(channel.code(), "max_amount"), channel.defaultMaxAmountValue());
            } catch (IllegalStateException ex) {
                return ApiResult.fail(503, "D1_TOPUP_CONFIG_INVALID");
            }
            if (max != null && min.compareTo(max) > 0) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TOPUP_CHANNEL_AMOUNT_RANGE_INVALID");
            }
            configFacade.upsertAdminValue(configKey, value.value(), "NUMBER", TOPUP_CONFIG_GROUP, "D1 topup channel " + field);
            configFacade.upsertAdminValue(configKey + "_unit", value.unit(), "STRING", TOPUP_CONFIG_GROUP, "D1 topup channel " + field + " unit");
            auditRequired(auditAction, "TOPUP_CHANNEL", channel.id(), actor, Map.of(
                    "channel", channel.id(), "field", field, "before", before, "value", value.value(), "unit", value.unit(),
                    "reason", request.reason().trim(), "idempotencyKey", idempotencyKey.trim()));
            return topupOverview();
        });
    }

    private List<DepositChannelView> topupChannels() {
        // Retired card metadata remains for historical reconciliation, never for new top-ups.
        return TOPUP_CHANNELS.stream()
                .filter(channel -> !"card".equals(channel.code()))
                .map(channel -> {
                    BigDecimal feeValue = strictChannelDecimal(channelConfigKey(channel.code(), "fee"), channel.defaultFeeValue());
                    String feeUnit = strictChannelUnit(
                            channelConfigKey(channel.code(), "fee_unit"),
                            channel.defaultFeeUnit(),
                            Set.of("PERCENT", "USDT_FIXED"));
                    BigDecimal minValue = strictChannelDecimal(
                            channelConfigKey(channel.code(), "min_amount"),
                            channel.defaultMinAmountValue());
                    strictChannelUnit(
                            channelConfigKey(channel.code(), "min_amount_unit"),
                            "USD",
                            Set.of("USD"));
                    BigDecimal maxValue = channel.defaultMaxAmountValue() == null
                            ? null
                            : strictChannelDecimal(
                                    channelConfigKey(channel.code(), "max_amount"),
                                    channel.defaultMaxAmountValue());
                    if (maxValue != null) {
                        strictChannelUnit(
                                channelConfigKey(channel.code(), "max_amount_unit"),
                                "USD",
                                Set.of("USD"));
                    }
                    if (feeValue.compareTo(BigDecimal.ZERO) < 0
                            || ("PERCENT".equals(feeUnit) && feeValue.compareTo(new BigDecimal("10")) > 0)
                            || ("USDT_FIXED".equals(feeUnit) && feeValue.compareTo(new BigDecimal("100")) > 0)
                            || minValue.compareTo(BigDecimal.ZERO) <= 0
                            || minValue.compareTo(new BigDecimal("100000")) > 0
                            || (maxValue != null && (maxValue.compareTo(minValue) < 0
                            || maxValue.compareTo(BigDecimal.ZERO) <= 0
                            || maxValue.compareTo(new BigDecimal("100000")) > 0))) {
                        throw new IllegalStateException("D1_TOPUP_CONFIG_INVALID");
                    }
                    return new DepositChannelView(
                            channel.id(), channel.code(), formatFee(feeValue, feeUnit), "$" + minValue.stripTrailingZeros().toPlainString(),
                            strictChannelBoolean(channelConfigKey(channel.code(), "enabled"), channel.defaultEnabled()),
                            feeValue, feeUnit, minValue, "USD",
                            maxValue == null ? null : "$" + maxValue.stripTrailingZeros().toPlainString(),
                            maxValue, maxValue == null ? null : "USD");
                })
                .toList();
    }

    private List<DepositCardRiskParamView> topupCardParams() {
        // 三条刷卡风控参数是固定目录;不再按 DB 是否配置过滤,value 空时落回 seed defaultValue。
        return TOPUP_CARD_PARAMS.stream()
                .map(param -> {
                    BigDecimal numeric = configNumericValue(cardParamConfigKey(param.key()), param.defaultValue());
                    String unit = configValue(cardParamConfigKey(param.key()) + ".unit", param.unit());
                    return new DepositCardRiskParamView(
                            param.key(), param.name(), formatCardParam(numeric, unit), param.note(),
                            numeric, unit, param.minValue(), param.maxValue());
                })
                .toList();
    }

    private List<DepositReconciliationRowView> reconciliationRows() {
        Map<String, DepositAggregateView> aggregates = new HashMap<>();
        for (DepositAggregateView aggregate : depositOpsRepository.aggregateToday()) {
            String canonicalChannel = normalizeChannelCode(aggregate.channel());
            aggregates.merge(canonicalChannel, aggregate,
                    (left, right) -> mergeDepositAggregate(canonicalChannel, left, right));
        }
        return aggregates.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> {
                    String channelCode = entry.getKey();
                    TopupChannelDef channel = topupChannel(channelCode);
                    return reconciliationRow(channel == null ? channelCode : channel.id(), channelCode, entry.getValue());
                })
                .toList();
    }

    private DepositAggregateView mergeDepositAggregate(
            String canonicalChannel, DepositAggregateView left, DepositAggregateView right) {
        return new DepositAggregateView(
                canonicalChannel,
                (left.providerCount() == null ? 0L : left.providerCount())
                        + (right.providerCount() == null ? 0L : right.providerCount()),
                safe(left.providerAmount()).add(safe(right.providerAmount())),
                (left.ledgerCount() == null ? 0L : left.ledgerCount())
                        + (right.ledgerCount() == null ? 0L : right.ledgerCount()),
                safe(left.ledgerAmount()).add(safe(right.ledgerAmount())));
    }

    private DepositReconciliationRowView reconciliationRow(String channelId, String channelCode, DepositAggregateView aggregate) {
        BigDecimal providerAmount = safe(aggregate.providerAmount());
        BigDecimal ledgerAmount = safe(aggregate.ledgerAmount());
        BigDecimal diffAmount = providerAmount.subtract(ledgerAmount);
        boolean reconciled = depositOpsRepository.hasReconciliationWriteoff(channelCode, ffdd.opsconsole.shared.config.BusinessCalendar.legacy().today(clock));
        String diff = diffText(diffAmount, aggregate.providerCount(), aggregate.ledgerCount(), reconciled);
        return new DepositReconciliationRowView(
                channelId,
                aggregate.providerCount() == null ? 0L : aggregate.providerCount(),
                providerAmount,
                aggregate.ledgerCount() == null ? 0L : aggregate.ledgerCount(),
                ledgerAmount,
                diffAmount,
                diff,
                reconciled);
    }

    private String diffText(BigDecimal diffAmount, Long providerCount, Long ledgerCount, boolean reconciled) {
        if (reconciled) {
            return "已核销";
        }
        long diffCount = (providerCount == null ? 0L : providerCount) - (ledgerCount == null ? 0L : ledgerCount);
        if (diffAmount.compareTo(BigDecimal.ZERO) == 0 && diffCount == 0) {
            return null;
        }
        String amount = diffAmount.abs().setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        if (diffCount != 0) {
            return "单边挂账 $" + amount;
        }
        return diffAmount.compareTo(BigDecimal.ZERO) > 0 ? "支付商侧多 $" + amount : "平台侧多 $" + amount;
    }

    private List<DepositBinRiskView> binRiskRows() {
        int threshold = parseInteger(configValue("finance.topup.card.cardRetryLimit", "5"), 5);
        return depositOpsRepository.failedPaymentRiskRows(threshold).stream()
                .sorted(Comparator.comparing((DepositBinRiskView row) -> !Boolean.TRUE.equals(row.locked()))
                        .thenComparing(row -> row.segment() == null ? "" : row.segment()))
                .toList();
    }

    private List<DepositChargebackView> chargebacks() {
        return depositOpsRepository.chargebacks();
    }

    private void ensureD1FallbackSeedData() {
    }

    private void ensureD2FallbackSeedData() {
        // D2 withdrawals are business orders. Empty tables must remain empty until real orders are created.
    }

    private void ensureD5ConfigDefaults() {
    }

    private void syncWalletWithdrawalMirrors() {
        configFacade.upsertAdminValue("wallet.withdrawal.daily_count_limit",
                requiredConfigDecimal("withdrawal.daily_count_limit").toPlainString(),
                "NUMBER", "wallet", "D5 withdrawal daily count mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.max_balance_pct",
                requiredConfigDecimal("withdrawal.max_balance_pct").toPlainString(),
                "NUMBER", "wallet", "D5 withdrawal balance cap mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.fee_rate",
                requiredConfigDecimal("withdrawal.fee_rate").toPlainString(),
                "NUMBER", "wallet", "D5 withdrawal fee rate mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.nex_fee_offset_rate",
                configDecimal("withdrawal.nex_fee_offset_rate", new BigDecimal("0.40")).toPlainString(),
                "NUMBER", "wallet", "D5 UVT fee offset mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.min_usdt",
                requiredConfigDecimal("withdrawal.min_usdt").toPlainString(),
                "NUMBER", "wallet", "D5 minimum withdrawal USDT mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.trc20.enabled",
                String.valueOf(requiredConfigBoolean("withdrawal.trc20.enabled")),
                "BOOLEAN", "wallet", "D5 TRC20 withdrawal enabled mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.bep20.enabled",
                String.valueOf(requiredConfigBoolean("withdrawal.bep20.enabled")),
                "BOOLEAN", "wallet", "D5 BEP20 withdrawal enabled mirror");
        configFacade.upsertAdminValue("wallet.withdrawal.erc20.enabled",
                String.valueOf(requiredConfigBoolean("withdrawal.erc20.enabled")),
                "BOOLEAN", "wallet", "D5 ERC20 withdrawal enabled mirror");
    }

    private void ensureBaseConfigIfAbsent(String key, String value, String type, String group, String remark) {
        if (configFacade.activeValue(key).filter(StringUtils::hasText).isPresent()) {
            return;
        }
        configFacade.upsertAdminValue(key, value, type, group, remark);
    }

    private void seedConfigIfAbsent(String key, String value, String type, String group, String remark) {
        // Intentionally empty: read paths must not seed finance configuration.
    }

    private TopupChannelDef topupChannel(String channelCode) {
        String normalized = normalizeChannelCode(channelCode);
        return TOPUP_CHANNELS.stream()
                .filter(channel -> channel.code().equals(normalized) || normalizeChannelCode(channel.id()).equals(normalized))
                .findFirst()
                .orElse(null);
    }

    private String normalizeFlowStatus(String status) {
        if (!StringUtils.hasText(status)) {
            return "";
        }
        return status.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeChannelCode(String value) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace("_", "-");
        if (normalized.contains("trc20")) {
            return "trc20";
        }
        if (normalized.contains("erc20")) {
            return "erc20";
        }
        if (normalized.contains("bep20")) {
            return "bep20";
        }
        if (normalized.contains("vietqr") || normalized.contains("bank")) {
            return "vietqr";
        }
        if (normalized.contains("card") || normalized.contains("checkout") || normalized.contains("stripe")) {
            return "card";
        }
        if (normalized.contains("btc")) {
            return "btc";
        }
        if (normalized.contains("eth")) {
            return "eth";
        }
        return normalized.replaceAll("[^a-z0-9-]", "-");
    }

    private String channelConfigKey(String channelCode, String field) {
        return "finance.topup.channel." + normalizeChannelCode(channelCode) + "." + field;
    }

    private String cardParamConfigKey(String key) {
        return "finance.topup.card." + key;
    }

    private String configValue(String key, String fallback) {
        return configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .orElse(fallback);
    }

    private String configValueForUpdate(String key, String fallback) {
        return configFacade.activeValueForUpdate(key).filter(StringUtils::hasText).orElse(fallback);
    }

    private boolean sameBoolean(String current, String expected) {
        return Boolean.parseBoolean(current.trim()) == Boolean.parseBoolean(expected.trim())
                && Set.of("true", "false").contains(expected.trim().toLowerCase(Locale.ROOT));
    }

    private boolean sameDecimal(String current, String expected) {
        try {
            return new BigDecimal(current.trim()).compareTo(new BigDecimal(expected.trim())) == 0;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private BigDecimal configNumericValue(String key, BigDecimal fallback) {
        String raw = configValue(key, fallback.toPlainString());
        Matcher matcher = FIRST_DECIMAL.matcher(raw.replace(",", ""));
        if (!matcher.find()) {
            return fallback;
        }
        try {
            return new BigDecimal(matcher.group(1));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private BigDecimal strictChannelDecimal(String key, BigDecimal fallback) {
        String raw = configValue(key, fallback.toPlainString()).trim();
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("D1_TOPUP_CONFIG_INVALID", ex);
        }
    }

    private String strictChannelUnit(String key, String fallback, Set<String> allowed) {
        String unit = configValue(key, fallback).trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(unit)) {
            throw new IllegalStateException("D1_TOPUP_CONFIG_INVALID");
        }
        return unit;
    }

    private boolean strictChannelBoolean(String key, boolean fallback) {
        String raw = configValue(key, String.valueOf(fallback)).trim();
        if (!Set.of("true", "false", "1", "0").contains(raw.toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("D1_TOPUP_CONFIG_INVALID");
        }
        return "true".equalsIgnoreCase(raw) || "1".equals(raw);
    }

    private String formatFee(BigDecimal value, String unit) {
        String number = value.stripTrailingZeros().toPlainString();
        return "PERCENT".equalsIgnoreCase(unit) ? number + "%" : number + " USDT 固定手续费";
    }

    private String formatCardParam(BigDecimal value, String unit) {
        String number = value.stripTrailingZeros().toPlainString();
        return switch (unit == null ? "" : unit.toUpperCase(Locale.ROOT)) {
            case "USD" -> "$" + number;
            case "COUNT" -> number + " 次";
            case "HOUR" -> number + " 小时";
            default -> number;
        };
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> executeD1(
            String scope,
            String idempotencyKey,
            TopupCommandRequest request,
            Supplier<ApiResult<Map<String, Object>>> action) {
        Supplier rawAction = action;
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                scope,
                idempotencyKey.trim(),
                d1RequestHash(scope, request),
                ApiResult.class,
                rawAction);
    }

    private String d1RequestHash(String scope, TopupCommandRequest request) {
        String canonical = scope + "|" + String.valueOf(request.value()) + "|" + String.valueOf(request.enabled())
                + "|" + String.valueOf(request.numericValue()) + "|" + String.valueOf(request.unit())
                + "|" + String.valueOf(request.method()) + "|" + String.valueOf(request.evidenceRef())
                + "|" + String.valueOf(request.evidenceConfirmed()) + "|" + String.valueOf(request.expectedValue())
                + "|" + request.reason().trim();
        if (scope.startsWith("D1_TOPUP_RECONCILIATION_") && request.expectedProviderCount() != null) {
            canonical = "RECONCILIATION_COUNTS|" + request.expectedProviderCount() + "|"
                    + request.expectedLedgerCount() + "|" + canonical;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA256_NOT_AVAILABLE", ex);
        }
    }

    private boolean configBooleanValue(String value) {
        return "true".equalsIgnoreCase(value) || "1".equals(value) || "locked".equalsIgnoreCase(value) || "enabled".equalsIgnoreCase(value);
    }

    private int parseInteger(String value, int fallback) {
        try {
            return Integer.parseInt(value.replaceAll("[^0-9-]", ""));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private CanonicalNumeric normalizeChannelValue(String field, TopupCommandRequest request) {
        if (request == null || request.numericValue() == null || !StringUtils.hasText(request.unit())) {
            throw new IllegalArgumentException("TOPUP_STRUCTURED_VALUE_REQUIRED");
        }
        BigDecimal amount = request.numericValue();
        String unit = request.unit().trim().toUpperCase(Locale.ROOT);
        if ("min_amount".equals(field) || "max_amount".equals(field)) {
            if (!"USD".equals(unit)) {
                throw new IllegalArgumentException("TOPUP_AMOUNT_UNIT_INVALID");
            }
            if (amount.compareTo(BigDecimal.ZERO) <= 0 || amount.compareTo(new BigDecimal("100000")) > 0) {
                throw new IllegalArgumentException("TOPUP_AMOUNT_OUT_OF_RANGE");
            }
            return new CanonicalNumeric(amount.stripTrailingZeros().toPlainString(), unit);
        }
        if (!Set.of("PERCENT", "USDT_FIXED").contains(unit)) {
            throw new IllegalArgumentException("TOPUP_FEE_UNIT_INVALID");
        }
        BigDecimal max = "PERCENT".equals(unit) ? new BigDecimal("10") : new BigDecimal("100");
        if (amount.compareTo(BigDecimal.ZERO) < 0 || amount.compareTo(max) > 0) {
            throw new IllegalArgumentException("TOPUP_FEE_OUT_OF_RANGE");
        }
        return new CanonicalNumeric(amount.stripTrailingZeros().toPlainString(), unit);
    }

    private BigDecimal safe(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private record TopupChannelDef(String id, String code, BigDecimal defaultFeeValue, String defaultFeeUnit,
                                   BigDecimal defaultMinAmountValue, BigDecimal defaultMaxAmountValue,
                                   boolean defaultEnabled) {
    }

    private record TopupCardParamDef(String key, String name, BigDecimal defaultValue, String unit,
                                     BigDecimal minValue, BigDecimal maxValue, String note) {
    }

    private record CanonicalNumeric(String value, String unit) {
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        return requireCommandReason(reason);
    }

    private ApiResult<Map<String, Object>> requireCommandReason(String reason) {
        if (!StringUtils.hasText(reason) || reason.trim().length() < 8 || reason.trim().length() > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private ApiResult<WithdrawalOrderView> requireWithdrawalCommand(
            String withdrawalNo,
            String idempotencyKey,
            WithdrawalReviewRequest request) {
        if (!StringUtils.hasText(withdrawalNo)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_NO_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || !validReason(request.reason())) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        if (!StringUtils.hasText(request.action())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "ACTION_REQUIRED");
        }
        return null;
    }

    private boolean validReason(String reason) {
        return StringUtils.hasText(reason) && reason.trim().length() >= 8 && reason.trim().length() <= 200;
    }

    private ApiResult<WithdrawalOrderView> validateD2ActionFields(
            String action, WithdrawalReviewRequest request, boolean strongReview, String chain) {
        if ("REJECT".equals(action) && !D2_REASON_CODES.contains(
                trimToEmpty(request.reasonCode()).toUpperCase(Locale.ROOT))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_REASON_CODE_REQUIRED");
        }
        if ("DELAY".equals(action)) {
            if (request.holdDays() == null || request.holdDays() < 1 || request.holdDays() > 45
                    || !StringUtils.hasText(request.owner()) || !validReviewAt(request.reviewAt(), request.holdDays(), 1)) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_DELAY_LIFECYCLE_REQUIRED");
            }
        }
        if ("FREEZE".equals(action)) {
            String period = trimToEmpty(request.period()).toUpperCase(Locale.ROOT);
            boolean reviewValid = switch (period) {
                case "7D" -> validReviewAt(request.reviewAt(), 7, 1);
                case "14D" -> validReviewAt(request.reviewAt(), 14, 1);
                case "30D" -> validReviewAt(request.reviewAt(), 30, 1);
                case "45D" -> validReviewAt(request.reviewAt(), 45, 1);
                case "LONG_TERM" -> validReviewAt(request.reviewAt(), 365, 2);
                case "INDEFINITE" -> WithdrawalCompliancePolicy.supports(chain) && !StringUtils.hasText(request.reviewAt());
                default -> false;
            };
            if (!StringUtils.hasText(request.owner()) || !reviewValid) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_FREEZE_LIFECYCLE_REQUIRED");
            }
        }
        if (strongReview && !Boolean.TRUE.equals(request.addressVerified())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_ADDRESS_CONFIRMATION_REQUIRED");
        }
        if ("REFUND".equals(action) && !Boolean.TRUE.equals(request.fundsVerified())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "WITHDRAWAL_FUNDS_CONFIRMATION_REQUIRED");
        }
        return null;
    }

    private boolean isD2RoleAllowed(String action, boolean strongReview) {
        String role = trimToEmpty(operatorRoleResolver.resolveCode()).toUpperCase(Locale.ROOT);
        if (RETRY_PAYOUT.equals(action)) {
            return "FINANCE_LEAD".equals(role) || !strongReview && "SUPER_ADMIN".equals(role);
        }
        if ("CLOSE".equals(action)) {
            return Set.of("FINANCE_LEAD", "SUPER_ADMIN").contains(role);
        }
        if ("REFUND_CLOSE".equals(action)) {
            return Set.of("FINANCE_LEAD", "RISK_LEAD", "SUPER_ADMIN").contains(role);
        }
        if (!StringUtils.hasText(role)) {
            // Endpoint authorization remains the first gate. Blank role is only expected for direct-construction
            // tests/system replay; authenticated production admins resolve through AdminOperatorRoleResolver.
            return true;
        }
        if ("SUPER_ADMIN".equals(role)) {
            return true;
        }
        boolean lead = Set.of("FINANCE_LEAD", "RISK_LEAD").contains(role);
        if ("REFUND".equals(action) || "FREEZE".equals(action) || "UNFREEZE".equals(action)) {
            return lead;
        }
        if (strongReview) {
            return "FINANCE_LEAD".equals(role);
        }
        return true;
    }

    private String d2FailureReason(String action, WithdrawalReviewRequest request) {
        if (!Set.of("REJECT", "REFUND", "DELAY", "FREEZE").contains(action)) {
            return null;
        }
        StringBuilder value = new StringBuilder(request.reason().trim());
        if (StringUtils.hasText(request.reasonCode())) value.append(" | code=").append(request.reasonCode().trim());
        if (request.holdDays() != null) value.append(" | holdDays=").append(request.holdDays());
        if (StringUtils.hasText(request.period())) value.append(" | period=").append(request.period().trim());
        if (StringUtils.hasText(request.owner())) value.append(" | owner=").append(request.owner().trim());
        if (StringUtils.hasText(request.reviewAt())) value.append(" | reviewAt=").append(request.reviewAt().trim());
        return value.length() <= 512 ? value.toString() : value.substring(0, 512);
    }

    private String d2EventAction(String action) {
        return switch (action) {
            case "APPROVE" -> "approved";
            case "REJECT" -> "rejected";
            case "DELAY" -> "delayed";
            case "FREEZE" -> "frozen";
            case "UNFREEZE" -> "unfrozen";
            case "REFUND" -> "refunded";
            default -> "updated";
        };
    }

    private String d2RequestHash(String withdrawalNo, WithdrawalReviewRequest request) {
        String material = String.join("|",
                "D2", withdrawalNo, trimToEmpty(request.action()), trimToEmpty(request.reason()),
                trimToEmpty(request.reasonCode()), String.valueOf(request.holdDays()), trimToEmpty(request.period()),
                trimToEmpty(request.owner()), trimToEmpty(request.reviewAt()), String.valueOf(request.fundsVerified()),
                String.valueOf(request.addressVerified()));
        return sha256(RETRY_PAYOUT.equalsIgnoreCase(trimToEmpty(request.action()))
                ? material + "|" + request.payoutAttemptNo() : material);
    }

    private void publishD2Event(
            WithdrawalOrderView order, String eventName, String state, String reason, WithdrawalReviewRequest request,
            int attemptNo) {
        Integer holdDays = request == null ? null : request.holdDays();
        String owner = request == null ? null : request.owner();
        LocalDateTime reviewAt = request == null ? null : parseD2ReviewAt(request.reviewAt());
        String period = request == null ? null : request.period();
        String operator = request == null ? null : AdminActorResolver.resolve(request.operator());
        publishD2LifecycleEvent(order, eventName, state, reason, holdDays, owner, reviewAt, period, operator, attemptNo);
    }

    private void publishD2LifecycleEvent(
            WithdrawalOrderView order,
            String eventName,
            String state,
            String reason,
            Integer holdDays,
            String owner,
            LocalDateTime reviewAt,
            String period,
            String operator,
            int attemptNo) {
        if ("withdraw.approved".equals(eventName)) {
            eventOutboxService.publish("WITHDRAWAL", order.withdrawalNo(), eventName,
                    canonicalApprovedPayload(order, reason, operator));
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("withdrawal_id", order.withdrawalNo());
        payload.put("amount", order.amount());
        payload.put("currency", order.asset());
        payload.put("state", state);
        payload.put("reason", reason);
        if (attemptNo > 1 && "withdraw.refunded".equals(eventName)) payload.put("payout_attempt_no", attemptNo);
        payload.put("address_hash", sha256(trimToEmpty(order.targetAddress())));
        if (order.riskScore() == null) {
            payload.put("risk_score_status", "UNAVAILABLE");
        } else {
            payload.put("risk_score", order.riskScore());
        }
        if (holdDays != null) payload.put("hold_days", holdDays);
        if (StringUtils.hasText(owner)) payload.put("lifecycle_owner", owner.trim());
        if (reviewAt != null) payload.put("review_at", reviewAt);
        if (StringUtils.hasText(period)) payload.put("freeze_period", period.trim().toUpperCase(Locale.ROOT));
        if (StringUtils.hasText(operator)) payload.put("operator", operator.trim());
        eventOutboxService.publish("WITHDRAWAL", order.withdrawalNo(), eventName, payload);
    }

    Map<String, Object> canonicalApprovedPayload(
            WithdrawalOrderView order, String reason, String operator) {
        if (order.riskScore() == null || !StringUtils.hasText(operator)) {
            throw new IllegalStateException("WITHDRAW_APPROVED_CANONICAL_FACTS_UNAVAILABLE");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("withdrawal_id", order.withdrawalNo());
        payload.put("amount", order.amount());
        payload.put("currency", order.asset());
        payload.put("state", D2WithdrawalStateMachine.REVIEW_PASSED);
        payload.put("reason", reason);
        payload.put("address_hash", sha256(trimToEmpty(order.targetAddress())));
        payload.put("risk_score", order.riskScore());
        payload.put("operator", operator.trim());
        return payload;
    }

    private D2ExpiryDecision h1FastTrackDecision(WithdrawalOrderView order, LocalDateTime now) {
        var rhythm = growthRhythmFacade.snapshot();
        if (rhythm == null || !rhythm.reliable() || rhythm.withdrawCooldownDays() < 0)
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    "H1_WITHDRAWAL_DIAL_UNAVAILABLE", "withdraw.review_due", null);
        BigDecimal threshold = D2WithdrawalReviewThreshold.read(configFacade);
        if (threshold == null)
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    D2WithdrawalReviewThreshold.UNAVAILABLE, "withdraw.review_due", null);
        boolean zeroDayAutoReview = "H1_ZERO_DAY_AUTO_REVIEW".equals(order.lifecycleOwner());
        boolean scopedUsdt = WithdrawalCompliancePolicy.supports(order.chain());
        if ((!scopedUsdt && zeroDayAutoReview && rhythm.withdrawCooldownDays() != 0) || order.amount() == null
                || D2WithdrawalReviewThreshold.applies(threshold, order.amount()))
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    "WITHDRAWAL_AUTO_REVIEW_POLICY_CHANGED", "withdraw.review_due", null);
        boolean bankOrder = "BANK-VND".equals(order.chain());
        if (bankOrder) {
            if (!zeroDayAutoReview)
                return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        "BANK_PAYOUT_MANUAL_REVIEW_REQUIRED", "withdraw.review_due", null);
            if (appWithdrawalMapper.lockActiveUser(order.userId()) == null)
                return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        "WITHDRAWAL_USER_STATUS_BLOCKED", "withdraw.review_due", null);
            var payout = bankWithdrawalMapper.lockOrder(order.withdrawalNo());
            var quote = payout == null ? null : bankWithdrawalMapper.quote(payout.quoteNo());
            var recipient = bankWithdrawalMapper.lockBeneficiary(order.userId());
            String recipientBlock = BankWithdrawalEligibility.quoteBlock(recipient, quote,
                    payout != null && payoutReadiness.userSelectedBank(payout.provider()));
            if (payout == null || !"READY".equals(payout.state()) || recipientBlock != null)
                return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        recipientBlock == null ? "BANK_PAYOUT_REVIEW_REQUIRED" : recipientBlock, "withdraw.review_due", null);
            var disclosure = disclosureGateFacade.checkUserGate(order.userId(), "withdraw", order.withdrawalNo());
            if (disclosure.getCode() != 0)
                return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                        disclosure.getMessage(), "withdraw.review_due", null);
        }
        LocalDateTime effectiveNow = now;
        D2CurrentRisk currentRisk = currentD2Risk(order, now);
        if (currentRisk.failureReason() != null) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    currentRisk.failureReason(), "withdraw.review_due", null);
        }
        String k3Route = currentRisk.k3Action();
        if ("freeze".equals(k3Route)) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.FROZEN,
                    "K3_ROUTE:freeze", "withdraw.frozen", null);
        }
        if ("delay".equals(k3Route)) {
            // One bounded D2 hold preserves K3 authority; previousStatus is changed so this rule cannot loop forever.
            return new D2ExpiryDecision(D2WithdrawalStateMachine.EXTENDED_HOLD,
                    "K3_ROUTE:delay", "withdraw.delayed", effectiveNow.plusDays(7));
        }
        if ("manual".equals(k3Route)) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    "K3_ROUTE:manual", "withdraw.review_due", null);
        }
        if (!"LOW".equals(currentRisk.k4Priority())) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    "K4_FAST_TRACK_NO_LONGER_ELIGIBLE", "withdraw.review_due", null);
        }
        if (scopedUsdt && WithdrawalCompliancePolicy.require(rhythm).reviewRequired(order.chain())) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    WithdrawalCompliancePolicy.REVIEW_REQUIRED, "withdraw.review_due", null);
        }
        String gateReason = approvalBlockReason(order, withdrawalDailyLimitCount(), effectiveNow);
        if (gateReason != null) {
            return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PENDING,
                    gateReason, "withdraw.review_due", null);
        }
        return new D2ExpiryDecision(D2WithdrawalStateMachine.REVIEW_PASSED,
                "H1_COOLDOWN_FAST_TRACK_APPROVED", "withdraw.approved", null,
                bankOrder ? currentRisk.fingerprint() : null);
    }

    private record D2ExpiryDecision(String status, String reason, String eventName, LocalDateTime nextReviewAt,
                                   String approvedRiskHash) {
        private D2ExpiryDecision(String status, String reason, String eventName, LocalDateTime nextReviewAt) {
            this(status, reason, eventName, nextReviewAt, null);
        }
    }

    /**
     * D2 写操作和 H1 到期放行都必须重新读取当前 K4 模型与 K3 规则。
     * 队列表中的风险字段只是提交时快照，可用于审计展示，不能授权今天的资金动作。
     */
    private D2CurrentRisk currentD2Risk(WithdrawalOrderView order, LocalDateTime now) {
        boolean validateRiskTime = riskTimePolicy.enabled();
        WithdrawalRiskFacts facts = appWithdrawalMapper.withdrawalRiskFacts(order.userId(), order.targetAddress(), validateRiskTime);
        if (facts == null || !StringUtils.hasText(facts.userNo())
                || facts.withdrawalCount24h() == null || facts.withdrawalSum24h() == null
                || facts.accountAgeDays() == null || !StringUtils.hasText(facts.addressReputation())) {
            return D2CurrentRisk.unavailable("K3_WITHDRAWAL_FACTS_UNAVAILABLE");
        }
        LocalDateTime effectiveNow = now == null ? LocalDateTime.now(clock) : now;
        if (facts.k4RiskScore() == null
                || facts.k4RiskScore() < 0
                || facts.k4RiskScore() > 100
                || !StringUtils.hasText(facts.k4ModelVersion())
                || !facts.k4ModelVersion().matches("k4-v\\d+")
                || facts.k4AsOf() == null
                || (validateRiskTime && (facts.k4AsOf().isAfter(effectiveNow)
                    || facts.k4AsOf().isBefore(effectiveNow.minusDays(1))))
                || !validD2K4Thresholds(facts)) {
            return D2CurrentRisk.unavailable("K4_RISK_SCORE_UNAVAILABLE");
        }
        WithdrawalRiskDecision decision;
        try {
            decision = withdrawalRiskRuleFacade.evaluate(new WithdrawalRiskContext(
                    order.userId(), order.withdrawalNo(), facts.userNo(), order.amount(),
                    facts.withdrawalCount24h(), facts.withdrawalSum24h(),
                    facts.accountAgeDays(), facts.addressReputation(),
                    order.chain(), order.targetAddress(), null));
        } catch (RuntimeException unavailable) {
            return D2CurrentRisk.unavailable("K3_WITHDRAWAL_DECISION_UNAVAILABLE");
        }
        if (decision == null || !Set.of("pass", "delay", "manual", "freeze").contains(decision.action())) {
            return D2CurrentRisk.unavailable("K3_WITHDRAWAL_DECISION_UNAVAILABLE");
        }
        return new D2CurrentRisk(
                decision.action(), d2K4Priority(facts.k4RiskScore(), facts), null, bankRiskFingerprint(facts, decision));
    }

    /** Bind manual approval to material facts and rule versions; refresh timestamp alone is not a risk change. */
    private String bankRiskFingerprint(WithdrawalRiskFacts f, WithdrawalRiskDecision d) {
        var fields = new java.util.ArrayList<String>();
        for (Object value : new Object[]{f.userNo(), f.withdrawalCount24h(), f.withdrawalSum24h().stripTrailingZeros().toPlainString(),
                f.accountAgeDays(), f.addressReputation(), f.k4RiskScore(), f.k4ModelVersion(), f.k4BandLowMax(),
                f.k4BandHighMin(), f.k4AutoEscalateScore(), d.action(), d.primaryRuleId(), d.primaryDimension()})
            fields.add(sha256(value == null ? "<null>" : value.toString()));
        if (d.matchedRules() != null) d.matchedRules().stream().map(rule -> sha256(rule.toString())).sorted().forEach(fields::add);
        return sha256(String.join("|", fields));
    }

    private boolean validD2K4Thresholds(WithdrawalRiskFacts facts) {
        return facts.k4BandLowMax() != null && facts.k4BandHighMin() != null
                && facts.k4AutoEscalateScore() != null
                && facts.k4BandLowMax() >= 0
                && facts.k4BandLowMax() < facts.k4BandHighMin()
                && facts.k4BandHighMin() <= 100
                && facts.k4AutoEscalateScore() >= facts.k4BandHighMin()
                && facts.k4AutoEscalateScore() <= 100;
    }

    private String d2K4Priority(int score, WithdrawalRiskFacts facts) {
        if (score >= facts.k4AutoEscalateScore()) return "ESCALATED";
        if (score >= facts.k4BandHighMin()) return "HIGH";
        if (score >= facts.k4BandLowMax()) return "NORMAL";
        return "LOW";
    }

    private record D2CurrentRisk(String k3Action, String k4Priority, String failureReason, String fingerprint) {
        private static D2CurrentRisk unavailable(String reason) {
            return new D2CurrentRisk(null, null, reason, null);
        }
    }

    private String normalizeIpSegment(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim().replace("*", "");
        return value.length() > 64 ? value.substring(0, 64) : value;
    }

    private boolean validReviewAt(String raw, int expectedDays, int toleranceDays) {
        LocalDateTime reviewAt = parseD2ReviewAt(raw);
        if (reviewAt == null || !reviewAt.isAfter(LocalDateTime.now(clock))) {
            return false;
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().today(clock), ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(reviewAt));
        if (expectedDays == 365) {
            return days >= 1 && days <= 365;
        }
        return Math.abs(days - expectedDays) <= toleranceDays;
    }

    private LocalDateTime parseD2ReviewAt(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException ignored) {
            try {
                return ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(LocalDate.parse(value));
            } catch (DateTimeParseException invalid) {
                return null;
            }
        }
    }

    private String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA256_NOT_AVAILABLE", ex);
        }
    }

    private String d2BatchRequestHash(
            String action,
            List<String> canonicalIds,
            WithdrawalBatchReviewRequest request) {
        return sha256(String.join("\u001f",
                "D2_BATCH",
                action,
                String.join(",", canonicalIds),
                AdminActorResolver.resolve(request.operator()),
                request.reason().trim(),
                trimToEmpty(request.reasonCode()),
                request.holdDays() == null ? "" : request.holdDays().toString(),
                trimToEmpty(request.period()).toUpperCase(Locale.ROOT),
                trimToEmpty(request.owner()),
                trimToEmpty(request.reviewAt())));
    }

    private int withdrawalDailyLimitCount() {
        int count = configDecimal("withdrawal.daily_count_limit", BigDecimal.ZERO)
                .setScale(0, RoundingMode.DOWN)
                .intValue();
        if (count <= 0) {
            return 0;
        }
        return clamp(count, 1, 10);
    }

    private boolean exceedsDailyLimit(WithdrawalOrderView order, int dailyLimitCount) {
        int ordinal = appWithdrawalMapper.businessDayOrdinal(order.userId(), order.withdrawalNo());
        return dailyLimitCount > 0 && (ordinal < 1 || ordinal > dailyLimitCount);
    }

    private String approvalBlockReason(WithdrawalOrderView order, int dailyLimitCount) {
        return approvalBlockReason(order, dailyLimitCount, LocalDateTime.now(clock));
    }

    /** Bank executor re-checks the existing D2/J1/J2/I5/coverage boundaries before its first network attempt. */
    String bankPayoutDispatchBlockReason(String withdrawalNo) {
        var order = withdrawalRepository.findByWithdrawalNo(withdrawalNo).orElse(null);
        if (order == null || !"BANK-VND".equals(order.chain()) || !"REVIEW_PASSED".equals(order.status()))
            return "BANK_PAYOUT_REVIEW_REQUIRED";
        String block = approvalBlockReason(order, withdrawalDailyLimitCount());
        if (block != null) return block;
        var risk = currentD2Risk(order, LocalDateTime.now(clock));
        if (risk.failureReason() != null) return risk.failureReason();
        if (!Set.of("pass", "manual").contains(risk.k3Action()) || bankWithdrawalMapper == null
                || !risk.fingerprint().equals(bankWithdrawalMapper.approvedRiskHash(withdrawalNo)))
            return "BANK_PAYOUT_RISK_REVIEW_REQUIRED";
        return null;
    }

    private String approvalBlockReason(
            WithdrawalOrderView order, int dailyLimitCount, LocalDateTime effectiveNow) {
        return approvalBlockReason(order, dailyLimitCount, effectiveNow, null);
    }

    private String approvalBlockReason(
            WithdrawalOrderView order, int dailyLimitCount, LocalDateTime effectiveNow,
            WithdrawalCompliancePolicy retryCompliance) {
        if (!withdrawGateEnabled()) {
            return "WITHDRAWAL_KILL_SWITCH_DISABLED";
        }
        if (withdrawGeoEmergencyBlocked() || withdrawGeoEndpointBlocked(order)) {
            return "WITHDRAWAL_GEO_BLOCKED";
        }
        LocalDateTime holdUntil = order.holdUntil();
        if (WithdrawalCompliancePolicy.supports(order.chain())) {
            if (retryCompliance != null && order.createdAt() == null) return "WITHDRAWAL_SUBMISSION_TIME_UNAVAILABLE";
            var compliance = retryCompliance == null ? WithdrawalCompliancePolicy.require(growthRhythmFacade.snapshot()) : retryCompliance;
            BigDecimal orderThreshold = retryCompliance == null || compliance.reviewRequired(order.chain())
                    ? withdrawalRepository.findComplianceThreshold(order.withdrawalNo()) : null;
            LocalDateTime complianceUntil = compliance.withOrderThreshold(orderThreshold)
                    .holdUntil(order.chain(), order.amount(), order.createdAt());
            boolean independentHold = StringUtils.hasText(order.lifecycleOwner())
                    && !WithdrawalCompliancePolicy.h1Hold(order.lifecycleOwner(), order.previousStatus())
                    && !order.lifecycleOwner().startsWith("H1_COMPLIANCE_APPROVED:");
            if (!independentHold || holdUntil == null || complianceUntil.isAfter(holdUntil)) holdUntil = complianceUntil;
        }
        if (holdUntil != null && holdUntil.isAfter(effectiveNow)) {
            return "WITHDRAWAL_COOLDOWN_ACTIVE";
        }
        String coverageBlockReason = retryCompliance == null ? coverageBlockReason()
                : coverageBlockReason(coverageFacade::snapshotIsolated);
        if (coverageBlockReason != null) {
            return coverageBlockReason;
        }
        if (exceedsDailyLimit(order, dailyLimitCount)) {
            return "WITHDRAWAL_DAILY_LIMIT_EXCEEDED";
        }
        if (!"ACTIVE".equalsIgnoreCase(trimToEmpty(order.userStatus()))
                || retryCompliance != null && (order.accountFreezeTakeover() || appWithdrawalMapper.findActiveUser(order.userId()) == null)) {
            return "WITHDRAWAL_USER_STATUS_BLOCKED";
        }
        return null;
    }

    private void auditWithdrawalReviewBlocked(
            WithdrawalOrderView order,
            String action,
            String blockedReason,
            int dailyLimitCount,
            String idempotencyKey,
            WithdrawalReviewRequest request) {
        Map<String, Object> detail = withdrawalReviewAuditDetail(
                order, order.status(), dailyLimitCount, request.reason().trim(), idempotencyKey.trim());
        detail.put("requestedAction", action);
        detail.put("blockedReason", blockedReason);
        detail.put("statusUnchanged", true);
        if (Set.of(OpsErrorCode.COVERAGE_UNAVAILABLE.name(), OpsErrorCode.COVERAGE_BELOW_REDLINE.name())
                .contains(blockedReason)) {
            try {
                TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
                detail.put("coverageReliable", coverage != null && coverage.reliable());
                if (coverage != null && coverage.coverageRatio() != null) {
                    detail.put("coverageRatio", coverage.coverageRatio());
                }
                if (coverage != null && coverage.redlinePct() != null) {
                    detail.put("redlinePct", coverage.redlinePct());
                }
            } catch (RuntimeException unavailable) {
                detail.put("coverageReliable", false);
            }
        }
        audit("D2_WITHDRAWAL_REVIEW_BLOCKED", "WITHDRAWAL", order.withdrawalNo(), request.operator(), "BLOCKED", detail);
    }

    private boolean withdrawGateEnabled() {
        return ffdd.opsconsole.emergency.domain.KillSwitchState.enabled(
                controlValue(WITHDRAW_KILLSWITCH_KEY),
                controlValue(WITHDRAW_LEGACY_KILLSWITCH_KEY));
    }

    private boolean withdrawGeoEmergencyBlocked() {
        return controlValue(WITHDRAW_GEO_EMERGENCY_KEY)
                .map(this::parseDisclosureGateActive)
                .orElse(false);
    }

    private boolean withdrawGeoEndpointBlocked(WithdrawalOrderView order) {
        if (order == null || order.userId() == null) {
            return false;
        }
        Set<String> blockedCountries = withdrawEndpointBlockedCountries();
        if (blockedCountries.isEmpty()) {
            return false;
        }
        return withdrawalRepository.findUserCountryCode(order.userId())
                .map(country -> blockedCountries.contains(country.trim().toUpperCase(Locale.ROOT)))
                .orElse(false);
    }

    private Set<String> withdrawEndpointBlockedCountries() {
        return emergencyRepository.geoEndpointPolicies().stream()
                .filter(row -> WITHDRAW_GEO_ENDPOINT_KEY.equalsIgnoreCase(String.valueOf(row.getOrDefault("endpointKey", "")).trim()))
                .map(row -> String.valueOf(row.getOrDefault("countryCode", "")).trim().toUpperCase(Locale.ROOT))
                .filter(StringUtils::hasText)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private Optional<String> controlValue(String key) {
        return emergencyRepository.settingValue(key);
    }

    private String coverageBlockReason() {
        return coverageBlockReason(coverageFacade::snapshot);
    }

    private String coverageBlockReason(Supplier<TreasuryCoverageSnapshot> readCoverage) {
        try {
            TreasuryCoverageSnapshot coverage = readCoverage.get();
            if (coverage == null || !coverage.reliable()
                    || coverage.coverageRatio() == null || coverage.redlinePct() == null
                    || coverage.coverageRatio().signum() <= 0 || coverage.redlinePct().signum() <= 0) {
                return OpsErrorCode.COVERAGE_UNAVAILABLE.name();
            }
            return coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0
                    ? OpsErrorCode.COVERAGE_BELOW_REDLINE.name()
                    : null;
        } catch (RuntimeException unavailable) {
            return OpsErrorCode.COVERAGE_UNAVAILABLE.name();
        }
    }

    private boolean parseSwitchEnabled(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "enabled", "enable", "on", "true", "1" -> true;
            case "disabled", "disable", "off", "false", "0" -> false;
            default -> false;
        };
    }

    private boolean parseDisclosureGateActive(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "enabled", "enable", "on", "true", "1", "blocked", "required" -> true;
            default -> false;
        };
    }

    private Map<String, Object> withdrawalReviewAuditDetail(
            WithdrawalOrderView order,
            String toStatus,
            int dailyLimitCount,
            String reason,
            String idempotencyKey) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("fromStatus", order.status());
        detail.put("toStatus", toStatus);
        detail.put("asset", order.asset());
        detail.put("amount", order.amount());
        detail.put("fee", order.fee());
        detail.put("userStatus", order.userStatus());
        detail.put("riskScore", order.riskScore());
        detail.put("hitRules", order.hitRules());
        detail.put("riskReason", order.riskReason());
        detail.put("withdrawalCount24h", order.withdrawalCount24h());
        detail.put("dailyLimitCount", dailyLimitCount);
        detail.put("reason", reason);
        detail.put("idempotencyKey", idempotencyKey);
        return detail;
    }

    private Map<String, Object> withdrawalLimitsData() {
        Map<String, BigDecimal> owned = currentD5OwnedValues();
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        GrowthRhythmSnapshot rhythm = requiredGrowthRhythm();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("version", requiredConfigDecimal("withdrawal.d5.version").longValueExact());
        response.put("dailyLimitCount", owned.get("dailyLimitCount").intValueExact());
        response.put("minUsdt", owned.get("minUsdt"));
        // Wire contract stays aligned with the existing PC flat request/response key.
        // The PC view model renames this to maxBalanceRatio after validation.
        response.put("balanceMaxRatio", owned.get("balanceMaxRatio"));
        response.put("networkConfirmFeeUsd", d5NetworkFees(owned));
        var configuredNetworks = currentD5NetworkEnabledValues();
        response.put("networkEnabled", configuredNetworks);
        var networkStatuses=networkPolicy.operatorStatuses(configuredNetworks);
        boolean reliable = networkStatuses.stream().noneMatch(row -> "UNKNOWN".equals(row.get("state")));
        response.put("networkStatusReliable", reliable);
        response.put("effectiveNetworks", reliable ? networkStatuses.stream().filter(row->Boolean.TRUE.equals(row.get("enabled"))).map(row->row.get("network")).toList() : null);
        response.put("networkStatus",networkStatuses);
        response.put("nexFeeOffsetRate", owned.get("nexFeeOffsetRate"));
        response.put("smallAmountThresholdUsd", owned.get("smallAmountThresholdUsd"));
        response.put("payoutSlaHours", owned.get("payoutSlaHours").intValueExact());
        response.put("cooldownDays", rhythm.withdrawCooldownDays());
        response.put("penaltyFeeRate", rhythm.withdrawPenaltyFeeRate().movePointLeft(2));
        response.put("complianceHoldEnabled", rhythm.complianceHoldEnabled());
        if (rhythm.complianceReviewThresholdUsdt() != null) {
            response.put("complianceReviewThresholdUsdt", rhythm.complianceReviewThresholdUsdt());
        }
        response.put("currentPhase", rhythm.currentPhase());
        response.put("currentMonth", rhythm.currentMonth());
        response.put("coverageRatio", coverage.coverageRatio());
        response.put("redlinePct", coverage.redlinePct());
        response.put("coverageReliable", coverage.reliable());
        Map<String, String> sourceByField = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("dailyLimitCount", "d5"),
                Map.entry("minUsdt", "d5"),
                Map.entry("balanceMaxRatio", "d5"),
                Map.entry("networkConfirmFeeUsd", "d5"),
                Map.entry("networkEnabled", "d5"),
                Map.entry("nexFeeOffsetRate", "d5"),
                Map.entry("smallAmountThresholdUsd", "d5"),
                Map.entry("payoutSlaHours", "d5"),
                Map.entry("cooldownDays", "phase-h1"),
                Map.entry("penaltyFeeRate", "phase-h1"),
                Map.entry("complianceHoldEnabled", "phase-h1")));
        if (rhythm.complianceReviewThresholdUsdt() != null) {
            sourceByField.put("complianceReviewThresholdUsdt", "compliance-rule");
        }
        for (String field : List.of(PayoutAddressProtection.EFFECTIVE_DELAY_FIELD, PayoutAddressProtection.CHANGE_COOLDOWN_FIELD)) {
            if (owned.containsKey(field)) {
                response.put(field, owned.get(field).intValueExact());
                sourceByField.put(field, "d5");
            }
        }
        response.put("sourceByField", sourceByField);
        return response;
    }

    private GrowthRhythmSnapshot requiredGrowthRhythm() {
        GrowthRhythmSnapshot rhythm = growthRhythmFacade.snapshot();
        if (rhythm == null || !rhythm.reliable() || !StringUtils.hasText(rhythm.currentPhase())
                || rhythm.currentMonth() < 1 || rhythm.withdrawCooldownDays() < 0
                || rhythm.withdrawPenaltyFeeRate() == null
                || rhythm.withdrawPenaltyFeeRate().signum() < 0
                || rhythm.withdrawPenaltyFeeRate().compareTo(new BigDecimal("100")) > 0) {
            throw new IllegalStateException("H1_PHASE_UNAVAILABLE");
        }
        return rhythm;
    }

    private Map<String, BigDecimal> currentD5OwnedValues() {
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        values.put("dailyLimitCount", requiredConfigDecimal("withdrawal.daily_count_limit"));
        values.put("balanceMaxRatio", requiredConfigDecimal("withdrawal.max_balance_pct"));
        values.put("networkFeeRatio", requiredConfigDecimal("withdrawal.fee_rate"));
        values.put("networkFeeMin", requiredConfigDecimal("withdrawal.fee_min_usdt"));
        values.put("networkFeeMax", requiredConfigDecimal("withdrawal.fee_max_usdt"));
        values.put("nexFeeOffsetRate", requiredConfigDecimal("withdrawal.nex_fee_offset_rate"));
        values.put("networkConfirmFeeUsd.trc20", requiredConfigDecimal("withdrawal.network_confirm_fee_usd.trc20"));
        values.put("networkConfirmFeeUsd.bep20", requiredConfigDecimal("withdrawal.network_confirm_fee_usd.bep20"));
        values.put("networkConfirmFeeUsd.erc20", requiredConfigDecimal("withdrawal.network_confirm_fee_usd.erc20"));
        values.put("smallAmountThresholdUsd", requiredConfigDecimal("withdrawal.small_amount_threshold_usd"));
        BigDecimal minimum = requiredConfigDecimal(WithdrawalMinimumAmount.CONFIG_KEY);
        if (!WithdrawalMinimumAmount.valid(minimum)) throw new IllegalStateException("D5_MIN_USDT_INVALID");
        values.put("minUsdt", minimum);
        values.put("payoutSlaHours", requiredConfigDecimal("withdrawal.payout_sla_hours"));
        PayoutAddressProtection protection = PayoutAddressProtection.read(configFacade);
        if (protection != null) {
            values.put(PayoutAddressProtection.EFFECTIVE_DELAY_FIELD, BigDecimal.valueOf(protection.effectiveDelayHours()));
            values.put(PayoutAddressProtection.CHANGE_COOLDOWN_FIELD, BigDecimal.valueOf(protection.changeCooldownDays()));
        }
        return values;
    }

    private Map<String, Boolean> currentD5NetworkEnabledValues() {
        return Map.of(
                "trc20", requiredConfigBoolean("withdrawal.trc20.enabled"),
                "bep20", requiredConfigBoolean("withdrawal.bep20.enabled"),
                "erc20", requiredConfigBoolean("withdrawal.erc20.enabled"));
    }

    private Map<String, BigDecimal> d5NetworkFees(Map<String, BigDecimal> values) {
        return Map.of(
                "trc20", values.get("networkConfirmFeeUsd.trc20"),
                "bep20", values.get("networkConfirmFeeUsd.bep20"),
                "erc20", values.get("networkConfirmFeeUsd.erc20"));
    }

    private String d5NetworkSummary(Map<String, ?> values) {
        return "[TRC20=" + d5SummaryValue(values.get("trc20"))
                + ", BEP20=" + d5SummaryValue(values.get("bep20"))
                + ", ERC20=" + d5SummaryValue(values.get("erc20")) + "]";
    }

    private String d5SummaryValue(Object value) {
        String text = value.toString();
        return text.length() > 48 ? text.substring(0, 47) + "…" : text;
    }

    private record D5WithdrawalChange(long version, Map<String, BigDecimal> before,
            Map<String, Boolean> beforeNetworkEnabled, boolean amplifies) {}

    public static final class WithdrawalLimitsVersionAdvanced extends BizException {
        private WithdrawalLimitsVersionAdvanced() {
            super(409, "CONFIG_VERSION_CONFLICT");
        }
    }

    private ApiResult<Map<String, Object>> validateWithdrawalLimitsCommand(
            WithdrawalLimitsUpdateRequest request, String idempotencyKey, boolean preview) {
        if (request != null && request.hasPhaseFields()) {
            return ApiResult.fail(OpsErrorCode.PHASE_PARAM_READONLY.httpStatus(),
                    OpsErrorCode.PHASE_PARAM_READONLY.name(), Map.of("redirect", "/admin/phase/h1"));
        }
        String reason = request == null ? null : request.getReason();
        ApiResult<Map<String, Object>> guard = preview
                ? requireCommandReason(reason) : requireCommand(idempotencyKey, reason);
        if (guard != null) {
            return guard;
        }
        if (request.getExpectedVersion() == null || request.getExpectedVersion() < 0) {
            return ApiResult.fail(400, "EXPECTED_VERSION_REQUIRED");
        }
        Set<String> changedFields = request.changedD5Fields();
        if (changedFields.isEmpty()) {
            return ApiResult.fail(400, "D5_CHANGE_REQUIRED");
        }
        if (changedFields.contains("dailyLimitCount")
                && (request.getDailyLimitCount() == null
                || request.getDailyLimitCount() < 1 || request.getDailyLimitCount() > 10)) {
            return ApiResult.fail(400, "DAILY_LIMIT_COUNT_INVALID");
        }
        if (changedFields.contains("balanceMaxRatio")
                && !inRange(request.getBalanceMaxRatio(), new BigDecimal("0.50"), BigDecimal.ONE)) {
            return ApiResult.fail(400, "BALANCE_MAX_RATIO_INVALID");
        }
        if (changedFields.contains("networkFeeRatio") && !validLegacyD5FeeRatio(request.getNetworkFeeRatio())) {
            return ApiResult.fail(400, "NETWORK_FEE_RATIO_INVALID");
        }
        if (changedFields.contains("networkFeeMin") && !validLegacyD5FeeBound(request.getNetworkFeeMin())) {
            return ApiResult.fail(400, "NETWORK_FEE_MIN_INVALID");
        }
        if (changedFields.contains("networkFeeMax") && !validLegacyD5FeeBound(request.getNetworkFeeMax())) {
            return ApiResult.fail(400, "NETWORK_FEE_MAX_INVALID");
        }
        if (changedFields.contains("nexFeeOffsetRate")
                && !inRange(request.getNexFeeOffsetRate(), new BigDecimal("0.000001"),
                new BigDecimal("999999999999.999999"))) {
            return ApiResult.fail(400, "NEX_FEE_OFFSET_RATE_INVALID");
        }
        if (changedFields.contains("networkConfirmFeeUsd")) {
            Map<String, BigDecimal> fees = request.getNetworkConfirmFeeUsd();
            if (fees == null || !fees.keySet().equals(Set.of("trc20", "bep20", "erc20"))
                    || fees.values().stream().anyMatch(value -> !validNetworkConfirmFee(value))) {
                return ApiResult.fail(400, "NETWORK_CONFIRM_FEE_INVALID");
            }
        }
        if (changedFields.contains("networkEnabled")) {
            Map<String, Boolean> enabled = request.getNetworkEnabled();
            if (enabled == null || !enabled.keySet().equals(Set.of("trc20", "bep20", "erc20"))
                    || enabled.values().stream().anyMatch(java.util.Objects::isNull)) {
                return ApiResult.fail(400, "NETWORK_ENABLED_INVALID");
            }
        }
        if (changedFields.contains("smallAmountThresholdUsd")
                && !inRange(request.getSmallAmountThresholdUsd(), BigDecimal.ZERO, new BigDecimal("500"))) {
            return ApiResult.fail(400, "SMALL_AMOUNT_THRESHOLD_INVALID");
        }
        if (changedFields.contains("minUsdt") && !WithdrawalMinimumAmount.valid(request.getMinUsdt())) {
            return ApiResult.fail(400, "D5_MIN_USDT_INVALID");
        }
        if (changedFields.contains("payoutSlaHours")
                && (request.getPayoutSlaHours() == null
                || request.getPayoutSlaHours() < 1 || request.getPayoutSlaHours() > 168)) {
            return ApiResult.fail(400, "PAYOUT_SLA_HOURS_INVALID");
        }
        if (changedFields.contains(PayoutAddressProtection.EFFECTIVE_DELAY_FIELD)
                && !PayoutAddressProtection.valid(request.getAddressEffectiveDelayHours(), PayoutAddressProtection.MAX_HOURS)) {
            return ApiResult.fail(400, "PAYOUT_ADDRESS_EFFECTIVE_DELAY_INVALID");
        }
        if (changedFields.contains(PayoutAddressProtection.CHANGE_COOLDOWN_FIELD)
                && !PayoutAddressProtection.valid(request.getAddressChangeCooldownDays(), PayoutAddressProtection.MAX_DAYS)) {
            return ApiResult.fail(400, "PAYOUT_ADDRESS_CHANGE_INTERVAL_INVALID");
        }
        return null;
    }

    private boolean validNetworkConfirmFee(BigDecimal value) {
        return inRange(value, BigDecimal.ZERO, new BigDecimal("25"))
                && value.multiply(new BigDecimal("2")).stripTrailingZeros().scale() <= 0;
    }

    private boolean validLegacyD5FeeRatio(BigDecimal value) {
        return inRange(value, BigDecimal.ZERO, new BigDecimal("0.05"));
    }

    private boolean validLegacyD5FeeBound(BigDecimal value) {
        return inRange(value, BigDecimal.ZERO, BigDecimal.valueOf(1_000_000));
    }

    private boolean inRange(BigDecimal value, BigDecimal min, BigDecimal max) {
        return value != null && value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
    }

    private BigDecimal requestedWithdrawalLimitValue(String field, WithdrawalLimitsUpdateRequest request) {
        return switch (field) {
            case "dailyLimitCount" -> BigDecimal.valueOf(request.getDailyLimitCount());
            case "balanceMaxRatio" -> request.getBalanceMaxRatio();
            case "minUsdt" -> request.getMinUsdt();
            case "networkFeeRatio" -> request.getNetworkFeeRatio();
            case "networkFeeMin" -> request.getNetworkFeeMin();
            case "networkFeeMax" -> request.getNetworkFeeMax();
            case "nexFeeOffsetRate" -> request.getNexFeeOffsetRate();
            case "smallAmountThresholdUsd" -> request.getSmallAmountThresholdUsd();
            case "payoutSlaHours" -> BigDecimal.valueOf(request.getPayoutSlaHours());
            case PayoutAddressProtection.EFFECTIVE_DELAY_FIELD -> request.getAddressEffectiveDelayHours();
            case PayoutAddressProtection.CHANGE_COOLDOWN_FIELD -> request.getAddressChangeCooldownDays();
            default -> throw new IllegalArgumentException("Unsupported D5 field");
        };
    }

    private boolean loosensWithdrawalLimit(String field, BigDecimal before, BigDecimal after) {
        return switch (field) {
            case "dailyLimitCount", "balanceMaxRatio", "nexFeeOffsetRate", "smallAmountThresholdUsd" -> after.compareTo(before) > 0;
            case "minUsdt", "networkFeeRatio", "networkFeeMin", "networkFeeMax", "payoutSlaHours",
                    PayoutAddressProtection.EFFECTIVE_DELAY_FIELD, PayoutAddressProtection.CHANGE_COOLDOWN_FIELD
                    -> after.compareTo(before) < 0;
            default -> false;
        };
    }

    private String canonicalD5ConfigKey(String field) {
        return switch (field) {
            case "dailyLimitCount" -> "withdrawal.daily_count_limit";
            case "balanceMaxRatio" -> "withdrawal.max_balance_pct";
            case "minUsdt" -> WithdrawalMinimumAmount.CONFIG_KEY;
            case "networkFeeRatio" -> "withdrawal.fee_rate";
            case "networkFeeMin" -> "withdrawal.fee_min_usdt";
            case "networkFeeMax" -> "withdrawal.fee_max_usdt";
            case "nexFeeOffsetRate" -> "withdrawal.nex_fee_offset_rate";
            case "smallAmountThresholdUsd" -> "withdrawal.small_amount_threshold_usd";
            case "payoutSlaHours" -> "withdrawal.payout_sla_hours";
            case PayoutAddressProtection.EFFECTIVE_DELAY_FIELD -> PayoutAddressProtection.EFFECTIVE_DELAY_KEY;
            case PayoutAddressProtection.CHANGE_COOLDOWN_FIELD -> PayoutAddressProtection.CHANGE_COOLDOWN_KEY;
            default -> throw new IllegalArgumentException("Unsupported D5 field");
        };
    }

    private String walletD5ConfigKey(String field) {
        return switch (field) {
            case "dailyLimitCount" -> "wallet.withdrawal.daily_count_limit";
            case "balanceMaxRatio" -> "wallet.withdrawal.max_balance_pct";
            case "minUsdt" -> "wallet." + WithdrawalMinimumAmount.CONFIG_KEY;
            case "networkFeeRatio" -> "wallet.withdrawal.fee_rate";
            case "networkFeeMin" -> "wallet.withdrawal.fee_min_usdt";
            case "networkFeeMax" -> "wallet.withdrawal.fee_max_usdt";
            case "nexFeeOffsetRate" -> "wallet.withdrawal.nex_fee_offset_rate";
            case "smallAmountThresholdUsd" -> "wallet.withdrawal.small_amount_threshold_usd";
            case "payoutSlaHours" -> "wallet.withdrawal.payout_sla_hours";
            default -> throw new IllegalArgumentException("Unsupported D5 field");
        };
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String normalizeParamKey(String key) {
        String normalized = key == null ? "" : key.trim();
        return switch (normalized) {
            case "dailyLimitCount", "balanceMaxRatio", "networkFee", "nexFeeOffsetRate" -> normalized;
            default -> throw new IllegalArgumentException("Unsupported withdrawal parameter");
        };
    }

    private String configKey(String key) {
        return switch (key) {
            case "dailyLimitCount" -> "withdrawal.daily_count_limit";
            case "balanceMaxRatio" -> "withdrawal.max_balance_pct";
            case "networkFee" -> "withdrawal.fee_rate";
            case "nexFeeOffsetRate" -> "withdrawal.nex_fee_offset_rate";
            default -> throw new IllegalArgumentException("Unsupported withdrawal parameter");
        };
    }

    private void mirrorWalletWithdrawalConfig(String key, BigDecimal value) {
        String walletKey = switch (key) {
            case "dailyLimitCount" -> "wallet.withdrawal.daily_count_limit";
            case "balanceMaxRatio" -> "wallet.withdrawal.max_balance_pct";
            case "networkFee" -> "wallet.withdrawal.fee_rate";
            case "nexFeeOffsetRate" -> "wallet.withdrawal.nex_fee_offset_rate";
            default -> throw new IllegalArgumentException("Unsupported withdrawal parameter");
        };
        configFacade.upsertAdminValue(walletKey, value.toPlainString(), "NUMBER", "wallet", "D5 withdrawal parameter mirror");
    }

    private BigDecimal currentParamValue(String key) {
        return switch (key) {
            case "dailyLimitCount" -> configDecimal("withdrawal.daily_count_limit", BigDecimal.ONE);
            case "balanceMaxRatio" -> configDecimal("withdrawal.max_balance_pct", new BigDecimal("0.80"));
            case "networkFee" -> configDecimal("withdrawal.fee_rate", new BigDecimal("0.02"));
            case "nexFeeOffsetRate" -> configDecimal("withdrawal.nex_fee_offset_rate", new BigDecimal("0.40"));
            default -> throw new IllegalArgumentException("Unsupported withdrawal parameter");
        };
    }

    private BigDecimal normalizeParamValue(String key, String raw) {
        BigDecimal value = parseDecimal(raw);
        if ("dailyLimitCount".equals(key)) {
            int count = value.setScale(0, RoundingMode.DOWN).intValue();
            if (count < 1 || count > 10) {
                throw new IllegalArgumentException("Daily withdrawal count must be 1-10");
            }
            return BigDecimal.valueOf(count);
        }
        if ("balanceMaxRatio".equals(key)) {
            BigDecimal ratio = value.compareTo(BigDecimal.ONE) > 0
                    ? value.divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP)
                    : value;
            if (ratio.compareTo(new BigDecimal("0.50")) < 0 || ratio.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("Withdrawal balance ratio must be 50%-100%");
            }
            return ratio.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
        }
        if ("networkFee".equals(key)) {
            BigDecimal rate = value.compareTo(BigDecimal.ONE) > 0
                    ? value.divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP)
                    : value;
            if (rate.compareTo(BigDecimal.ZERO) < 0 || rate.compareTo(new BigDecimal("0.05")) > 0) {
                throw new IllegalArgumentException("Withdrawal fee rate must be 0%-5%");
            }
            return rate.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
        }
        if ("nexFeeOffsetRate".equals(key)) {
            BigDecimal normalized = value.setScale(6, RoundingMode.HALF_UP);
            if (normalized.compareTo(BigDecimal.ZERO) <= 0
                    || normalized.compareTo(new BigDecimal("999999999999.999999")) > 0) {
                throw new IllegalArgumentException("UVT fee offset rate must be positive and fit DECIMAL(18,6)");
            }
            return normalized.stripTrailingZeros();
        }
        throw new IllegalArgumentException("Unsupported withdrawal parameter");
    }

    private boolean loosensWithdrawalControl(String key, BigDecimal oldValue, BigDecimal newValue) {
        return switch (key) {
            case "dailyLimitCount", "balanceMaxRatio" -> newValue.compareTo(oldValue) > 0;
            case "networkFee" -> newValue.compareTo(oldValue) < 0;
            case "nexFeeOffsetRate" -> newValue.compareTo(oldValue) > 0;
            default -> false;
        };
    }

    private BigDecimal parseDecimal(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("value is required");
        }
        try {
            return new BigDecimal(raw.trim().replace("%", "").replace(",", ""));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("value is invalid", ex);
        }
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private BigDecimal configDecimal(String key, BigDecimal fallback) {
        return configFacade.activeValue(key)
                .map(value -> {
                    try {
                        return new BigDecimal(value.trim());
                    } catch (RuntimeException ex) {
                        return fallback;
                    }
                })
                .orElse(fallback);
    }

    private BigDecimal requiredConfigDecimal(String key) {
        return configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .map(value -> {
                    try {
                        return new BigDecimal(value.trim());
                    } catch (RuntimeException ex) {
                        throw new IllegalStateException("INVALID_CONFIG:" + key, ex);
                    }
                })
                .orElseThrow(() -> new IllegalStateException("CONFIG_NOT_FOUND:" + key));
    }

    private boolean requiredConfigBoolean(String key) {
        String value = configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .orElseThrow(() -> new IllegalStateException("CONFIG_NOT_FOUND:" + key));
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
            return false;
        }
        throw new IllegalStateException("INVALID_CONFIG:" + key);
    }

    private boolean optionalConfigBoolean(String key) {
        return configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .map(value -> "true".equalsIgnoreCase(value) || "1".equals(value))
                .orElse(false);
    }

    private boolean configBoolean(String key, boolean fallback) {
        return configFacade.activeValue(key)
                .map(value -> "true".equalsIgnoreCase(value) || "1".equals(value))
                .orElse(fallback);
    }

    private BigDecimal percent(BigDecimal ratio) {
        return ratio.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private void audit(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        audit(action, resourceType, resourceId, operator, "SUCCESS", detail);
    }

    private void audit(
            String action,
            String resourceType,
            String resourceId,
            String operator,
            String result,
            Map<String, Object> detail) {
        auditLogService.record(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(StringUtils.hasText(operator) ? operator.trim() : null)
                .result(result)
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private void auditRequired(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(StringUtils.hasText(operator) ? operator.trim() : null)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put(String.valueOf(values[index]), values[index + 1]);
        }
        return result;
    }

    @Override
    public String domain() {
        return "D";
    }

    @Override
    public ApiResult<Void> validateReplayPermission(AuditReplayCommand cmd) {
        String action = switch (cmd.op()) {
            case "d2_withdraw_approve" -> "APPROVE";
            case "d2_withdraw_unfreeze" -> "UNFREEZE";
            default -> null;
        };
        if (action == null) return ApiResult.ok();

        boolean strongReview = false;
        if ("APPROVE".equals(action)) {
            Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
            var order = withdrawalRepository.findByWithdrawalNo(
                    String.valueOf(p.get("withdrawalNo"))).orElse(null);
            BigDecimal threshold = order == null
                    ? null : D2WithdrawalReviewThreshold.read(configFacade);
            strongReview = order != null && threshold != null
                    && D2WithdrawalReviewThreshold.applies(threshold, order.amount());
        }
        return isD2RoleAllowed(action, strongReview)
                ? ApiResult.ok() : ApiResult.fail(403, "WITHDRAWAL_ROLE_NOT_ALLOWED");
    }

    @Override
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        if ("d_cregis_deposit_policy".equals(cmd.op())) return ApiResult.ok(depositPolicies.publish(p,ctx.operator()));
        String withdrawalNo = String.valueOf(p.get("withdrawalNo"));
        String action;
        switch (cmd.op()) {
            case "d2_withdraw_approve" -> action = "APPROVE";
            case "d2_withdraw_unfreeze" -> action = "UNFREEZE";
            default -> {
                return ApiResult.fail(422, "UNKNOWN_REPLAY_OP:" + cmd.op());
            }
        }
        WithdrawalReviewRequest req = new WithdrawalReviewRequest(action, ctx.operator(), ctx.reason());
        return reviewWithdrawal(withdrawalNo, ctx.idempotencyKey(), req);
    }
}
