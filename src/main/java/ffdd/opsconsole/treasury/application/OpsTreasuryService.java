package ffdd.opsconsole.treasury.application;

import static ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot.pct;
import static ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot.pctScale;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.ExportMaskingAuthorization;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.risk.facade.RiskSignalCategorySummaryFacade;
import ffdd.opsconsole.risk.facade.RiskTamperSignalFacade;
import ffdd.opsconsole.treasury.domain.TreasuryCoverageSource;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository.CommissionCoverageAmounts;
import ffdd.opsconsole.treasury.dto.TreasuryAlertAckRequest;
import ffdd.opsconsole.treasury.dto.TreasuryForecastConfigRequest;
import ffdd.opsconsole.treasury.dto.TreasuryForecastPreviewRequest;
import ffdd.opsconsole.treasury.dto.TreasuryExportRequest;
import ffdd.opsconsole.treasury.dto.TreasuryInjectionRequest;
import ffdd.opsconsole.treasury.dto.TreasuryLedgerQueryRequest;
import ffdd.opsconsole.treasury.dto.TreasuryScopeRequest;
import ffdd.opsconsole.treasury.dto.TreasuryThresholdRequest;
import ffdd.opsconsole.treasury.dto.BankRunThresholdRequest;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot.Projection;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.dao.DuplicateKeyException;

@ApplicationService
@RequiredArgsConstructor
public class OpsTreasuryService {
    @Autowired
    private ExportMaskingAuthorization exportMaskingAuthorization;

    private static final int DEFAULT_DAYS = 7;
    private static final int MAX_DAYS = 90;
    private static final String REDLINE_CONFIG_KEY = "wallet.dual-ledger.redline-pct";
    private static final String HEALTHY_CONFIG_KEY = "wallet.dual-ledger.healthy-pct";
    private static final String RUN_RISK_CONFIG_KEY = "wallet.dual-ledger.run-risk-pct";
    private static final String BANK_RUN_YELLOW_CONFIG_KEY = BankRunThresholdPolicy.YELLOW_CONFIG_KEY;
    private static final String SCOPE_CONFIG_KEY = "wallet.dual-ledger.scope";
    private static final String D3_FORECAST_CONFIG_KEY = "treasury.d3.forecast-config";
    private static final String D3_FORECAST_CONFIG_PENDING_KEY = "treasury.d3.forecast-config.pending";
    private static final String D3_FORECAST_CONFIG_PENDING_EFFECTIVE_AT_KEY = "treasury.d3.forecast-config.pending-effective-at";
    private static final String D3_FORECAST_CONFIG_VERSION_KEY = "treasury.d3.forecast-config.version";
    private static final String D3_FORECAST_CONFIG_ACTIVE_VERSION_KEY = "treasury.d3.forecast-config.active-version";
    private static final String D3_FORECAST_CONFIG_PENDING_VERSION_KEY = "treasury.d3.forecast-config.pending-version";
    private static final String D3_WITHDRAW_COOLDOWN_DAYS_KEY = "growth.phase.withdraw_cooldown_days";
    private static final String D3_WITHDRAW_COOLDOWN_DAYS_LEGACY_KEY = "wallet.withdrawal.cooldown_days";
    private static final String D3_FORECAST_CONFIG_IDEMPOTENCY_SCOPE = "D3_FORECAST_CONFIG_UPDATE";
    private static final String D3_RESERVE_INJECTION_IDEMPOTENCY_SCOPE = "D3_RESERVE_INJECTION";
    private static final String D3_DEVELOPMENT_RESERVE_MUTEX = "D3_DEVELOPMENT_RESERVE";
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final List<String> D4_BILL_TYPE_ORDER = List.of(
            "swap", "topup", "withdraw", "earning", "commission", "refund", "bonus", "purchase");
    private static final Set<String> D4_BILL_TYPES = Set.copyOf(D4_BILL_TYPE_ORDER);
    private static final List<String> D4_ASSET_ORDER = List.of("USDT", "UVT");
    private static final int D4_MAX_AUDIT_ROWS = 100_000;
    private static final List<String> D3_RESERVE_CATEGORIES = List.of("usdt", "otherLiquid");
    private static final List<String> D3_LIABILITY_CATEGORIES = List.of(
            "withdrawable_balance", "usdt_staking_principal", "staking_interest", "genesis_daily_emission",
            "nex_v2_future", "withdrawal_queue", "commission_cooling", "lock_other", "unverified_deposit");
    private static final int B1_COVERAGE_SERIES_INTERVAL_HOURS = 3;
    private static final String B_ALERT_COVERAGE_ID = "coverage-redline";
    private static final String B_ALERT_COVERAGE_ACK_KEY = "wallet.dual-ledger.alert.coverage-redline.ack";
    private static final String B_ALERT_ACK_IDEMPOTENCY_SCOPE = "TREASURY_B_ALERT_ACK";
    private static final String B_SCOPE_IDEMPOTENCY_SCOPE = "TREASURY_B_SCOPE_UPDATE";
    private static final String B_THRESHOLD_IDEMPOTENCY_SCOPE = "TREASURY_B_THRESHOLD_UPDATE";
    private static final String B1_THRESHOLD_MUTEX = "B1_DUAL_LEDGER_THRESHOLDS";
    private static final String B1_THRESHOLD_VERSION_KEY = "wallet.dual-ledger.thresholds.version";
    private static final String B_BANK_RUN_THRESHOLD_IDEMPOTENCY_SCOPE = "TREASURY_B_BANKRUN_THRESHOLD";
    private static final BigDecimal B_GROWTH_OUTFLOW_HEALTHY_RATIO = new BigDecimal("1.2");
    private static final List<BudgetSeed> B4_OPERATION_BUDGETS = List.of(
            new BudgetSeed("acquisition", "拉新", "operations.budget.current-month.acquisition"),
            new BudgetSeed("commission", "返佣", "operations.budget.current-month.commission"),
            new BudgetSeed("genesis", "创世", "operations.budget.current-month.genesis"),
            new BudgetSeed("reserve", "储备", "operations.budget.current-month.reserve"));
    private static final String B4_OPERATION_BUDGET_USAGE_UNDEFINED = "B4_OPERATION_BUDGET_USAGE_UNDEFINED";
    private static final List<GateSeed> B_RISK_GATE_SEEDS = List.of(
            new GateSeed("withdraw", "提现开关"),
            new GateSeed("exchange", "兑换开关"),
            new GateSeed("staking", "质押开关"),
            new GateSeed("genesis", "创世节点开关"),
            new GateSeed("trial", "试用开关"),
            new GateSeed("gift_code", "礼品码开关"));
    private final TreasuryLedgerRepository ledgerRepository;
    private final PlatformConfigFacade configFacade;
    private final AuditObjectLockMapper lockMapper;
    private final EmergencyControlRepository emergencyRepository;
    private final RiskTamperSignalFacade riskTamperSignalFacade;
    private final RiskSignalCategorySummaryFacade riskSignalCategorySummaryFacade;
    private final AuditLogService auditLogService;
    private final AdminIdempotencyService idempotencyService;
    private final EventOutboxService eventOutboxService;
    private final Clock clock;
    private final TreasuryDualLedgerProperties dualLedgerProperties;
    private final ObjectMapper objectMapper;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final A2RuntimePolicy a2RuntimePolicy;
    private final SupportOwnershipService supportOwnership;

    public ApiResult<Map<String, Object>> overview(int days) {
        ensureD3FallbackSeedData();
        int normalizedDays = normalizeDays(days);
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime since = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now).minusDays(normalizedDays - 1L));
        Map<String, Object> response = section(
                "service", "nexion-backend",
                "domain", "B",
                "days", normalizedDays,
                "startAt", since,
                "endAt", now);
        response.put("deposits", section(
                "total", ledgerRepository.countDeposits(since, null),
                "success", ledgerRepository.countDeposits(since, "SUCCESS"),
                "pending", ledgerRepository.countDeposits(since, "PENDING"),
                "dead", ledgerRepository.countDeposits(since, "DEAD")));
        response.put("withdrawals", section(
                "total", ledgerRepository.countWithdrawals(since, null),
                "pendingChain", ledgerRepository.countWithdrawals(since, "PENDING_CHAIN"),
                "chainSubmitted", ledgerRepository.countWithdrawals(since, "CHAIN_SUBMITTED"),
                "success", ledgerRepository.countWithdrawals(since, "SUCCESS"),
                "failed", ledgerRepository.countWithdrawals(since, "FAILED"),
                "dead", ledgerRepository.countWithdrawals(since, "DEAD")));
        response.put("exchanges", section(
                "total", ledgerRepository.countExchanges(since, null),
                "completed", ledgerRepository.countExchanges(since, "COMPLETED"),
                "reviewing", ledgerRepository.countExchanges(since, "REVIEWING"),
                "rejected", ledgerRepository.countExchanges(since, "REJECTED")));
        response.put("ledger", section(
                "total", ledgerRepository.countLedgers(since, null),
                "credits", ledgerRepository.countLedgers(since, "IN"),
                "debits", ledgerRepository.countLedgers(since, "OUT")));
        response.put("dualLedger", dualLedger().getData());
        return ApiResult.ok(response);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> dualLedger() {
        ensureD3FallbackSeedData();
        return ApiResult.ok(dualLedgerSnapshot());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> dualLedgerCoverageSnapshot(BigDecimal proposedPrice) {
        return dualLedgerSnapshot(proposedPrice, false);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> overviewCoverageSnapshot() {
        var overview = ledgerRepository.overviewCoverage(REDLINE_CONFIG_KEY, HEALTHY_CONFIG_KEY);
        return readDualLedgerSnapshot(null, false, overview).data();
    }

    @Transactional(readOnly = true, noRollbackFor = DataAccessException.class)
    public Projection coverageProjection() {
        return readDualLedgerSnapshot(null, false).projection();
    }

    /** B1 canonical coverage read reused by L3; no BI-side recomputation. */
    @Transactional(rollbackFor = Exception.class)
    @SuppressWarnings("unchecked")
    public ApiResult<Map<String, Object>> coverage() {
        ensureD3FallbackSeedData();
        Map<String, Object> dualLedger = dualLedgerSnapshot();
        Map<String, Object> snapshot = (Map<String, Object>) dualLedger.getOrDefault("snapshot", Map.of());
        BigDecimal reserve = money(decimal(snapshot.get("reserveUsd")));
        BigDecimal liabilities = money(decimal(snapshot.get("liabilitiesUsd")));
        LocalDateTime asOf = LocalDateTime.now(clock);
        BigDecimal coverageRatio = pctScale(decimal(snapshot.get("coverageRatio")));
        BigDecimal netExposure = money(reserve.subtract(liabilities));
        boolean valuationReliable = Boolean.TRUE.equals(snapshot.get("valuationReliable"));
        Map<String, Object> response = section(
                "reserveTotalUsdt", reserve,
                "liabilityTotalUsdt", liabilities,
                "coverageRatio", coverageRatio,
                "netExposureUsdt", netExposure,
                "redLine", pctScale(decimal(snapshot.get("redlinePct"))),
                "yellowLine", pctScale(decimal(snapshot.get("healthyPct"))),
                "redlineBreached", Boolean.TRUE.equals(snapshot.get("redlineBreached")),
                "asOf", asOf,
                // Provenance marker, not display copy: the PC L3 contract requires a B1 source.
                "source", "B1 双账本");
        // Same B1 snapshot provenance as the raw fields above; null valued values must stay explicit.
        response.put("valuationReliable", valuationReliable);
        response.put("valuationStatus", valuationStatus(valuationReliable));
        response.put("valuedCoverageRatio", valuationReliable ? coverageRatio : null);
        response.put("valuedNetExposureUsdt", valuationReliable ? netExposure : null);
        return ApiResult.ok(response);
    }

    /** D3 canonical reserve source. Coverage is intentionally absent: B1 owns that decision. */
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> reserve() {
        LocalDateTime now = LocalDateTime.now(clock);
        TreasuryReserveBalance reserve = treasuryReserveBalance();
        BigDecimal injected = safe(ledgerRepository.injectedCumulativeUsd());
        BigDecimal reserveTotal = reserve.availableUsd();
        Map<String, Object> response = section(
                "usdtReserveUsdt", money(reserveTotal),
                "otherLiquidUsdt", money(BigDecimal.ZERO),
                "injectedCumulativeUsdt", money(injected),
                "lockedStakingPrincipalDeductedUsdt", money(reserve.lockedStakingPrincipal()),
                "reserveTotalUsdt", money(reserveTotal),
                "asOf", now,
                "waterLevel", waterLevel(reserveTotal));
        response.put("sources", List.of(
                "nx_treasury_reserve_ledger",
                "nx_vietqr_reconciliation.received_vnd converted at locked FX",
                "nx_staking_position.amount_usdt"));
        return ApiResult.ok(response);
    }

    /**
     * Pure reserve aggregate for read-only emergency-signal consumers. Same balance as reserve()
     * but deliberately does not enter waterLevel or promote a due D3 forecast configuration.
     */
    public BigDecimal currentReserveTotalUsdt() {
        return money(treasuryReserveBalance().availableUsd());
    }

    /** D3 canonical nine-category liability breakdown used as B1/B2 input. */
    public ApiResult<Map<String, Object>> liabilities(boolean breakdown) {
        BigDecimal nexRate = ledgerRepository.latestNexUsdtPrice().map(this::safe).orElse(BigDecimal.ZERO);
        BigDecimal nexLiabilityUnits = nexLiabilityUnits();
        boolean valuationReliable = uvtValuationReliable(nexLiabilityUnits, nexRate);
        var commissionCoverage = new CommissionCoverageAmounts(
                ledgerRepository.sumUsdtAvailable(), ledgerRepository.sumPendingCommissionUsdt());
        List<Map<String, Object>> rows = liabilityRows(nexRate, nexLiabilityUnits, commissionCoverage).stream().map(row -> {
            Map<String, Object> displayed = new LinkedHashMap<>(row);
            displayed.put("amountUsdt", money((BigDecimal) row.get("amountUsdt")));
            return displayed;
        }).toList();
        BigDecimal total = rows.stream().map(row -> (BigDecimal) row.get("amountUsdt")).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Map<String, Object>> withShare = rows.stream().map(row -> {
            Map<String, Object> next = new LinkedHashMap<>(row);
            BigDecimal amount = (BigDecimal) row.get("amountUsdt");
            BigDecimal share = total.signum() == 0 ? BigDecimal.ZERO.setScale(4) :
                    amount.divide(total, 6, RoundingMode.HALF_UP).setScale(4, RoundingMode.HALF_UP);
            next.put("share", share);
            next.put("valuedAmountUsdt", valuationReliable || !"nex_v2_future".equals(row.get("category")) ? amount : null);
            next.put("valuedShare", valuationReliable ? share : null);
            return next;
        }).toList();
        Map<String, Object> response = section(
                "totalUsdt", money(total),
                "valuationReliable", valuationReliable,
                "valuationStatus", valuationStatus(valuationReliable),
                "hardLiabilityCategoryCount", 9,
                "trialShadowIncluded", false,
                "asOf", LocalDateTime.now(clock));
        response.put("valuedTotalUsdt", valuationReliable ? money(total) : null);
        if (breakdown) {
            response.put("breakdown", withShare);
        }
        response.put("sources", List.of("nx_user_wallet", "nx_staking_position", "nx_nex_lock_order", "nx_withdrawal_order", "nx_wallet_ledger", "nx_genesis_holding", "nx_treasury_legacy_lock_liability", "nx_vietqr_reconciliation"));
        return ApiResult.ok(response);
    }

    private BigDecimal nexLiabilityUnits() {
        return nexLiabilityUnits(ledgerRepository);
    }

    private BigDecimal nexLiabilityUnits(TreasuryCoverageSource source) {
        return safe(source.sumActiveNexLocked()).add(safe(source.sumActiveNexReward()));
    }

    private static boolean uvtValuationReliable(BigDecimal units, BigDecimal rate) {
        return units.signum() == 0 || rate.signum() > 0;
    }

    private static String valuationStatus(boolean reliable) {
        return reliable ? "AVAILABLE" : "VALUATION_UNAVAILABLE";
    }

    private List<Map<String, Object>> liabilityRows(
            BigDecimal nexRate, BigDecimal nexLiabilityUnits, CommissionCoverageAmounts commissionCoverage) {
        return liabilityRows(nexRate, nexLiabilityUnits, commissionCoverage, ledgerRepository);
    }

    private List<Map<String, Object>> liabilityRows(
            BigDecimal nexRate, BigDecimal nexLiabilityUnits, CommissionCoverageAmounts commissionCoverage,
            TreasuryCoverageSource source) {
        return List.of(
                liability("withdrawable_balance", "可提余额", commissionCoverage.withdrawableUsdt(), "nx_user_wallet.usdt_available"),
                liability("usdt_staking_principal", "USDT staking 本金", source.sumActiveStakingPrincipalUsdt(), "nx_staking_position.amount_usdt"),
                liability("staking_interest", "staking 应付利息", source.sumActiveStakingInterestUsdt(), "nx_staking_position.estimated_interest_usdt"),
                liability("genesis_daily_emission", "Genesis 排放承诺", source.genesisDailyLiabilityUsd(), "nx_genesis_holding × nx_genesis_series.daily_dividend_rate_pct"),
                liability("nex_v2_future", "UVT v2 未来兑付", nexLiabilityUnits.multiply(nexRate), "nx_nex_lock_order active maturity"),
                liability("withdrawal_queue", "待提现 queue", source.sumActiveWithdrawalQueueUsdt(), "nx_withdrawal_order active queue"),
                liability("commission_cooling", "佣金冷却未解锁", commissionCoverage.coolingUsdt(), "nx_wallet_ledger pending commission"),
                liability("lock_other", "锁仓本息其他", source.legacyLockOtherLiabilityUsd(), "nx_treasury_legacy_lock_liability active principal + accrued interest"),
                liability("unverified_deposit", "待核实入金", source.pendingUnverifiedDepositUsdt(), "nx_vietqr_reconciliation open suspense rows"));
    }

    @SuppressWarnings("unchecked")
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> maturityForecast(String window) {
        return maturityForecast(window, LocalDateTime.now(clock));
    }

    private ApiResult<Map<String, Object>> maturityForecast(String window, LocalDateTime now) {
        int days = d3WindowDays(window, Set.of(7, 30));
        boolean sevenDay = days == 7;
        LocalDate start = BusinessCalendar.legacy().dateAtStorage(now);
        LocalDateTime startAt = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(start);
        LocalDateTime endAt = startAt.plusDays(days);
        Map<String, Object> config = forecastConfigSnapshot();
        String interestMode = String.valueOf(config.get("stakingInterestMode"));
        Map<String, Map<String, Object>> buckets = new LinkedHashMap<>();
        for (Map<String, Object> row : ledgerRepository.maturityBuckets(
                startAt, endAt, d3WithdrawCooldownDays(), interestMode)) {
            buckets.put(String.valueOf(row.get("day")), row);
        }
        Map<String, BigDecimal> trialBuckets = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(config.get("trialStressEnabled"))) {
            for (Map<String, Object> row : ledgerRepository.trialStressBuckets(startAt, endAt)) {
                trialBuckets.put(String.valueOf(row.get("day")), decimal(row.get("amountUsdt")));
            }
        }
        boolean withdrawalIncluded = categoryEnabled(config, "liabilityCategories", "withdrawal_queue");
        boolean interestIncluded = categoryEnabled(config, "liabilityCategories", "staking_interest");
        boolean genesisIncluded = Boolean.TRUE.equals(config.get("genesisIncluded"))
                && categoryEnabled(config, "liabilityCategories", "genesis_daily_emission");
        BigDecimal genesisDaily = genesisIncluded ? safe(ledgerRepository.genesisDailyLiabilityUsd()) : BigDecimal.ZERO;
        List<Map<String, Object>> daily = new ArrayList<>();
        List<Map<String, Object>> cumulative = new ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        LocalDate firstBucketDate = sevenDay ? startAt.toLocalDate() : start;
        for (int i = 0; i < days; i++) {
            String date = start.plusDays(i).toString();
            String bucketDate = firstBucketDate.plusDays(i).toString();
            Map<String, Object> bucket = buckets.getOrDefault(bucketDate, Map.of());
            BigDecimal withdraw = withdrawalIncluded ? decimal(bucket.get("withdrawUsd")) : BigDecimal.ZERO;
            BigDecimal interest = interestIncluded ? decimal(bucket.get("interestUsd")) : BigDecimal.ZERO;
            BigDecimal trialStress = trialBuckets.getOrDefault(bucketDate, BigDecimal.ZERO);
            if (sevenDay && i == days - 1) {
                // The trial query can also return a bucket on the final partial storage date.
                trialStress = trialStress.add(trialBuckets.getOrDefault(endAt.toLocalDate().toString(), BigDecimal.ZERO));
            }
            if (!sevenDay) {
                withdraw = money(withdraw);
                interest = money(interest);
                trialStress = money(trialStress);
            }
            BigDecimal total = withdraw.add(interest).add(genesisDaily).add(trialStress);
            running = running.add(total);
            daily.add(section("date", date, "withdrawDueUsdt", withdraw, "interestDueUsdt", interest,
                    "genesisDividendUsdt", sevenDay ? genesisDaily : money(genesisDaily), "trialShadowStressUsdt", trialStress,
                    "totalDueUsdt", sevenDay ? total : money(total)));
            cumulative.add(section("date", date, "amountUsdt", money(running)));
        }
        BigDecimal reserveTotal = configuredReserveTotal(config);
        BigDecimal average = (sevenDay ? money(running) : running).divide(BigDecimal.valueOf(days), 6, RoundingMode.HALF_UP);
        return ApiResult.ok(section(
                "window", days + "d",
                "daily", daily,
                "cumulative", cumulative,
                "cumulativeUsdt", money(running),
                "reserveCoverDays", reserveCoverDays(reserveTotal, average),
                "farLiabilityExcluded", !Boolean.TRUE.equals(config.get("includeFarLiabilities")),
                "farLiabilityNote", "UVT 锁仓到期金额超出预测范围（24 个月），图中不显示",
                "trialStressIncluded", Boolean.TRUE.equals(config.get("trialStressEnabled")),
                "stakingInterestMode", interestMode,
                "withdrawCooldownDays", d3WithdrawCooldownDays(),
                "appliedReserveCategories", config.get("reserveCategories"),
                "appliedLiabilityCategories", config.get("liabilityCategories"),
                "asOf", now));
    }

    @SuppressWarnings("unchecked")
    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> netExposure(String window) {
        int days = d3WindowDays(window, Set.of(7, 30, 90));
        return netExposure(days, reserveHistory(LocalDateTime.now(clock), days, false));
    }

    private ApiResult<Map<String, Object>> netExposure(int days, ReserveHistory flows) {
        LocalDateTime now = flows.now();
        LocalDate today = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now);
        Map<String, Object> config = forecastConfigSnapshot();
        ConfiguredTreasurySnapshot configured = configuredTreasurySnapshot(config);
        boolean valuationReliable = configured.valuationReliable();
        BigDecimal reserveTotal = configured.reserveUsdt();
        BigDecimal liabilityTotal = configured.liabilitiesUsdt();
        BigDecimal currentNet = reserveTotal.subtract(liabilityTotal);
        List<Map<String, Object>> series = new ArrayList<>();
        for (int offset = 0; offset < days; offset++) {
            LocalDate day = today.minusDays(offset);
            BigDecimal flowAfterDay = offset == 0 ? BigDecimal.ZERO
                    : flows.since(BusinessCalendar.legacy().storageStart(day.plusDays(1)));
            // Reserve is an asset balance.  Rolling the current balance back
            // across net inflows may expose that the historical ledger is
            // incomplete, but it must never manufacture a negative asset.
            // The resulting deficit remains visible in netExposureUsdt.
            BigDecimal historicalReserve = reserveTotal.subtract(flowAfterDay).max(BigDecimal.ZERO);
            BigDecimal net = historicalReserve.subtract(liabilityTotal);
            Map<String, Object> point = section("date", day.toString(), "reserveUsdt", money(historicalReserve),
                    "liabilitiesUsdt", money(liabilityTotal), "netExposureUsdt", money(net), "negative", net.signum() < 0);
            point.put("backcast", offset > 0);
            point.put("valuedLiabilitiesUsdt", valuationReliable ? money(liabilityTotal) : null);
            point.put("valuedNetExposureUsdt", valuationReliable ? money(net) : null);
            series.add(0, point);
        }
        Map<String, Object> response = section("window", days + "d", "series", series,
                "valuationReliable", valuationReliable,
                "valuationStatus", valuationStatus(valuationReliable),
                "appliedReserveCategories", config.get("reserveCategories"),
                "appliedLiabilityCategories", config.get("liabilityCategories"),
                "farLiabilitiesIncluded", config.get("includeFarLiabilities"),
                "historyMethod", "current reserve rolled backward by cumulative canonical ledger flow; active liability snapshot held constant",
                "currentNetExposureUsdt", money(currentNet),
                "asOf", now);
        response.put("valuedCurrentNetExposureUsdt", valuationReliable ? money(currentNet) : null);
        return ApiResult.ok(response);
    }

    /** B2 only: authoritative reserve-ledger windows plus canonical successful user deposits. */
    public ApiResult<Map<String, Object>> liquidityHistory() {
        LocalDateTime now = LocalDateTime.now(clock);
        var calendar = ffdd.opsconsole.shared.config.BusinessCalendar.legacy();
        LocalDate today = calendar.dateAtStorage(now);
        LocalDateTime dayStart = calendar.storageStart(today.minusDays(7));
        LocalDateTime dayEnd = calendar.storageStart(today.plusDays(1));
        LocalDate monthStartDate = today.withDayOfMonth(1).minusMonths(7);
        LocalDateTime monthStart = calendar.storageStart(monthStartDate);
        LocalDateTime monthEnd = calendar.storageStart(today.withDayOfMonth(1).plusMonths(1));
        List<Map<String, Object>> flowWindows = ledgerRepository.liquidityFlowWindows(dayStart, dayEnd).stream()
                .map(row -> {
                    BigDecimal inflowUsdt = decimal(row.get("inflowUsdt"));
                    BigDecimal outflowUsdt = decimal(row.get("outflowUsdt"));
                    BigDecimal netUsdt = decimal(row.get("netUsdt"));
                    return section(
                            "label", String.valueOf(row.get("label")),
                            "inflowWan", wan(inflowUsdt),
                            "outflowWan", wan(outflowUsdt),
                            "netWan", wan(netUsdt),
                            "inflowUsdt", inflowUsdt.stripTrailingZeros(),
                            "outflowUsdt", outflowUsdt.stripTrailingZeros(),
                            "netUsdt", netUsdt.stripTrailingZeros());
                })
                .toList();
        List<Map<String, Object>> months = monthlyGrowthFlowRows(monthStart, monthEnd);
        return ApiResult.ok(section(
                "generatedAt", now.toString(),
                "flowWindows", flowWindows,
                "monthlyNewDeposits", months.stream()
                        .map(row -> section(
                                "label", row.get("label"),
                                "amountWan", row.get("newInflowWan")))
                        .toList(),
                "sources", List.of(
                        "nx_treasury_reserve_ledger:CONFIRMED",
                        "nx_wallet_ledger:SUCCESS user deposit/topup/recharge")));
    }

    /** B4 only: month-aligned growth/outflow facts; budget is fail-closed until all four approved keys exist. */
    public ApiResult<Map<String, Object>> growthFlowHistory() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate month = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now).withDayOfMonth(1);
        LocalDateTime start = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(month.minusMonths(7));
        LocalDateTime end = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(month.plusMonths(1));
        List<Map<String, Object>> rows = monthlyGrowthFlowRows(start, end);
        BigDecimal latestRatio = rows.isEmpty() || rows.get(rows.size() - 1).get("ratio") == null
                ? null
                : decimal(rows.get(rows.size() - 1).get("ratio"));
        Map<String, Object> budget = operationalBudgetView();
        Map<String, Object> response = section(
                "generatedAt", now.toString(),
                "healthyRatio", B_GROWTH_OUTFLOW_HEALTHY_RATIO,
                "ratioSeries", rows,
                "suggestion", latestRatio == null
                        ? "数据不足，保持现状"
                        : latestRatio.compareTo(B_GROWTH_OUTFLOW_HEALTHY_RATIO) >= 0 ? "维持扩张" : "切入收紧",
                "budget", budget,
                "sources", List.of(
                        "nx_wallet_ledger:SUCCESS user deposit/topup/recharge",
                        "nx_wallet_ledger:SUCCESS withdrawal/payout/commission",
                        "nx_config_item:operations.budget.current-month.*"));
        response.put("currentRatio", latestRatio);
        return ApiResult.ok(response);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> forecastConfig() {
        Map<String, Object> response = new LinkedHashMap<>(forecastConfigSnapshot());
        response.put("version", configVersion(D3_FORECAST_CONFIG_VERSION_KEY));
        response.put("effectiveVersion", configVersion(D3_FORECAST_CONFIG_ACTIVE_VERSION_KEY));
        response.put("effectiveRule", "NEXT_UTC_DAY_00:00");
        pendingForecastConfig().ifPresent(pending -> {
            response.put("pendingConfig", pending.config());
            response.put("pendingEffectiveAt", pending.effectiveAt());
            response.put("pendingVersion", configVersion(D3_FORECAST_CONFIG_PENDING_VERSION_KEY));
        });
        return ApiResult.ok(response);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> previewForecastConfig(TreasuryForecastPreviewRequest request) {
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 0) {
            throw new BizException(400, "D3_EXPECTED_VERSION_REQUIRED");
        }
        long version = configVersion(D3_FORECAST_CONFIG_VERSION_KEY);
        if (request.expectedVersion() != version) {
            throw new BizException(409, "D3_FORECAST_CONFIG_VERSION_CONFLICT");
        }
        // Saving promotes due pending first; its candidate is the same pending policy either way.
        // Preview reads that candidate virtually, without promotion, locks or history writes.
        Map<String, Object> before = forecastConfigCandidateSnapshot();
        Map<String, Object> after = validateForecastConfig(new TreasuryForecastConfigRequest(
                request.reserveCategories(), request.liabilityCategories(), request.forecastWindow(),
                request.genesisIncluded(), request.includeFarLiabilities(), request.stakingInterestMode(),
                request.trialStressEnabled(), request.expectedVersion(), null, null), before);
        Instant effectiveAt = LocalDate.now(clock.withZone(ZoneOffset.UTC))
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return ApiResult.ok(section("before", before, "after", after,
                "forecastDeltaPreview", forecastDeltaPreview(before, after),
                "effectiveAt", effectiveAt, "version", version));
    }

    @Transactional(rollbackFor = Exception.class)
    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiResult<Map<String, Object>> updateForecastConfig(String idempotencyKey, TreasuryForecastConfigRequest request) {
        requireD3Command(idempotencyKey, request == null ? null : request.reason());
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 0) {
            throw new BizException(400, "D3_EXPECTED_VERSION_REQUIRED");
        }
        String operator = AdminActorResolver.resolve(request.operator());
        String reason = request.reason().trim();
        String requestHash = structuredRequestHash(section(
                "reserveCategories", request.reserveCategories(),
                "liabilityCategories", request.liabilityCategories(),
                "forecastWindow", request.forecastWindow(),
                "genesisIncluded", request.genesisIncluded(),
                "includeFarLiabilities", request.includeFarLiabilities(),
                "stakingInterestMode", request.stakingInterestMode(),
                "trialStressEnabled", request.trialStressEnabled(),
                "expectedVersion", request.expectedVersion(),
                "reason", reason,
                "operator", operator), "D3_FORECAST_CONFIG_HASH_FAILED");
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                D3_FORECAST_CONFIG_IDEMPOTENCY_SCOPE, idempotencyKey.trim(), requestHash, ApiResult.class,
                () -> updateForecastConfigNew(request, idempotencyKey.trim(), reason, operator));
    }

    private ApiResult<Map<String, Object>> updateForecastConfigNew(
            TreasuryForecastConfigRequest request, String idempotencyKey, String reason, String operator) {
        promoteDueForecastConfig();
        long currentVersion = configFacade.activeValueForUpdate(D3_FORECAST_CONFIG_VERSION_KEY)
                .map(this::parseConfigVersion)
                .orElse(0L);
        if (request.expectedVersion() != currentVersion) {
            throw new BizException(409, "D3_FORECAST_CONFIG_VERSION_CONFLICT");
        }
        Map<String, Object> before = forecastConfigCandidateSnapshot();
        Map<String, Object> after = validateForecastConfig(request, before);
        long version = currentVersion + 1L;
        Instant effectiveAt = LocalDate.now(clock.withZone(ZoneOffset.UTC))
                .plusDays(1)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant();
        try {
            configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_KEY, objectMapper.writeValueAsString(after), "JSON", "treasury", "D3 pending structured forecast configuration");
        } catch (JsonProcessingException ex) {
            throw new BizException(500, "D3_FORECAST_CONFIG_SERIALIZATION_FAILED");
        }
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_EFFECTIVE_AT_KEY, effectiveAt.toString(), "STRING", "treasury", "D3 pending forecast configuration UTC effective time");
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_VERSION_KEY, String.valueOf(version), "NUMBER", "treasury", "D3 pending forecast configuration version");
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_VERSION_KEY, String.valueOf(version), "NUMBER", "treasury", "D3 forecast configuration version");
        Map<String, Object> delta = forecastDeltaPreview(before, after);
        auditRequired("D3_FORECAST_CONFIG_CHANGED", "TREASURY_FORECAST_CONFIG", "D3", operator, section(
                "before", before, "after", after, "reason", reason, "forecastDeltaPreview", delta,
                "effectiveAt", effectiveAt, "idempotencyKey", idempotencyKey, "version", version));
        eventOutboxService.publish("TREASURY_CONFIG", "D3", "admin.treasury_forecast_config_changed", section(
                "operator", operator, "reason", reason, "version", version, "effectiveAt", effectiveAt));
        return ApiResult.ok(section("before", before, "after", after, "forecastDeltaPreview", delta,
                "effectiveAt", effectiveAt, "version", version));
    }

    @Transactional(rollbackFor = Exception.class)
    public byte[] reconciliationCsv() {
        Map<String, Object> reserve = reserve().getData();
        Map<String, Object> liabilities = liabilities(false).getData();
        String csv = "item,amount_usdt,as_of\r\n"
                + "reserve," + reserve.get("reserveTotalUsdt") + "," + reserve.get("asOf") + "\r\n"
                + "liabilities," + liabilities.get("totalUsdt") + "," + liabilities.get("asOf") + "\r\n"
                + "net_exposure," + ((BigDecimal) reserve.get("reserveTotalUsdt")).subtract((BigDecimal) liabilities.get("totalUsdt")) + "," + reserve.get("asOf") + "\r\n";
        auditRequired("D3_RECONCILIATION_EXPORTED", "TREASURY_EXPORT", "reconciliation", AdminActorResolver.resolve(null), section("scope", "reserve-liabilities"));
        return ("\ufeff" + csv).getBytes(StandardCharsets.UTF_8);
    }

    // The liabilities API keeps its canonical labels; exports show the operator-facing names
    // (same names as the PC console's lib/admin/liability-labels.ts).
    private static Object liabilityExportLabel(Object category, Object label) {
        return switch (String.valueOf(category)) {
            case "withdrawable_balance" -> "可提现余额";
            case "usdt_staking_principal" -> "USDT 质押锁定金额";
            case "staking_interest" -> "应付质押奖励";
            case "genesis_daily_emission" -> "创世节点应付收益";
            case "nex_v2_future" -> "UVT 锁仓到期应付";
            case "withdrawal_queue" -> "待处理提现";
            case "commission_cooling" -> "冷却期内未发放的奖励";
            case "lock_other" -> "其他锁定金额及奖励";
            case "unverified_deposit" -> "未确认的入金";
            default -> label;
        };
    }

    @SuppressWarnings("unchecked")
    @Transactional(rollbackFor = Exception.class)
    public byte[] liabilitiesCsv() {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) liabilities(true).getData().get("breakdown");
        StringBuilder csv = new StringBuilder("\ufeffcategory,label,amount_usdt,share,source\r\n");
        for (Map<String, Object> row : rows) {
            csv.append(csvCell(row.get("category"))).append(',').append(csvCell(liabilityExportLabel(row.get("category"), row.get("label")))).append(',')
                    .append(row.get("amountUsdt")).append(',').append(row.get("share")).append(',')
                    .append(csvCell(row.get("source"))).append("\r\n");
        }
        auditRequired("D3_LIABILITIES_EXPORTED", "TREASURY_EXPORT", "liabilities", AdminActorResolver.resolve(null), section("categoryCount", rows.size()));
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    public byte[] sensitiveExportCsv(String kind, String idempotencyKey, TreasuryExportRequest request) {
        if (request == null || !StringUtils.hasText(request.reason())
                || request.reason().trim().length() < 8 || request.reason().trim().length() > 200) {
            throw new BizException(422, "D3_EXPORT_REASON_INVALID");
        }
        String normalizedKind = "reconciliation".equalsIgnoreCase(kind) ? "reconciliation"
                : "liabilities".equalsIgnoreCase(kind) ? "liabilities" : null;
        if (normalizedKind == null) throw new BizException(422, "D3_EXPORT_KIND_INVALID");
        String operator = AdminActorResolver.resolve(request.operator());
        String requestHash = structuredRequestHash(section(
                "kind", normalizedKind, "reason", request.reason().trim(), "operator", operator),
                "D3_EXPORT_HASH_FAILED");
        return idempotencyService.execute("D3_SENSITIVE_EXPORT_" + normalizedKind.toUpperCase(Locale.ROOT),
                idempotencyKey, requestHash, byte[].class, () -> {
                    byte[] payload = "reconciliation".equals(normalizedKind)
                            ? reconciliationCsvPayload() : liabilitiesCsvPayload();
                    auditLogService.recordRequired(AuditLogWriteRequest.builder()
                            .action("D3_SENSITIVE_EXPORT_A2_AUDITED")
                            .resourceType("A2_SENSITIVE_EXPORT")
                            .resourceId(normalizedKind)
                            .bizNo(normalizedKind)
                            .actorType("ADMIN")
                            .actorUsername(operator)
                            .riskLevel("CRITICAL")
                            .result("SUCCESS")
                            .detail(section("kind", normalizedKind, "reason", request.reason().trim(),
                                    "idempotencyKey", idempotencyKey, "bytes", payload.length))
                            .build());
                    return payload;
                });
    }

    private byte[] reconciliationCsvPayload() {
        Map<String, Object> reserve = reserve().getData();
        Map<String, Object> liabilities = liabilities(false).getData();
        BigDecimal liabilityTotal = (BigDecimal) liabilities.get("valuedTotalUsdt");
        Object status = liabilities.get("valuationStatus");
        String csv = "item,amount_usdt,as_of,valuation_status\r\n"
                + "reserve," + reserve.get("reserveTotalUsdt") + "," + reserve.get("asOf") + ",AVAILABLE\r\n"
                + "liabilities," + (liabilityTotal == null ? "" : liabilityTotal) + "," + liabilities.get("asOf") + "," + status + "\r\n"
                + "net_exposure," + (liabilityTotal == null ? "" : ((BigDecimal) reserve.get("reserveTotalUsdt")).subtract(liabilityTotal)) + "," + reserve.get("asOf") + "," + status + "\r\n";
        return ("\ufeff" + csv).getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private byte[] liabilitiesCsvPayload() {
        Map<String, Object> liabilities = liabilities(true).getData();
        List<Map<String, Object>> rows = (List<Map<String, Object>>) liabilities.get("breakdown");
        StringBuilder csv = new StringBuilder("\ufeffcategory,label,amount_usdt,share,source,valuation_status\r\n");
        for (Map<String, Object> row : rows) {
            Object amount = row.get("valuedAmountUsdt");
            Object share = row.get("valuedShare");
            csv.append(csvCell(row.get("category"))).append(',').append(csvCell(liabilityExportLabel(row.get("category"), row.get("label")))).append(',')
                    .append(amount == null ? "" : amount).append(',').append(share == null ? "" : share).append(',')
                    .append(csvCell(row.get("source"))).append(',').append(liabilities.get("valuationStatus")).append("\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, Object> dualLedgerSnapshot() {
        return dualLedgerSnapshot(null, true);
    }

    private Map<String, Object> dualLedgerSnapshot(BigDecimal proposedNexPrice, boolean fullView) {
        return readDualLedgerSnapshot(proposedNexPrice, fullView).data();
    }

    private DualLedgerSnapshot readDualLedgerSnapshot(BigDecimal proposedNexPrice, boolean fullView) {
        return readDualLedgerSnapshot(proposedNexPrice, fullView, ledgerRepository);
    }

    private DualLedgerSnapshot readDualLedgerSnapshot(
            BigDecimal proposedNexPrice, boolean fullView, TreasuryCoverageSource source) {
        LocalDateTime now = LocalDateTime.now(clock);
        // B1 coverage needs the reserve balance, without the D3 forecast promotion used by the reserve panel.
        TreasuryReserveBalance reserve = treasuryReserveBalance(source);
        BigDecimal reserveUsd = reserve.availableUsd();
        BigDecimal currentNexPrice = source.latestNexUsdtPrice().map(this::safe).orElse(BigDecimal.ZERO);
        BigDecimal nexUsdRate = proposedNexPrice == null ? currentNexPrice : proposedNexPrice;
        // A concurrent change after this read can only make this version stale.
        long thresholdVersion = fullView ? b1ThresholdVersion() : 0;
        BigDecimal redlinePct;
        BigDecimal healthyPct;
        if (source instanceof TreasuryCoverageSource.Overview overview) {
            redlinePct = parseDecimalWithFallback(overview.redlinePct(), dualLedgerProperties.getRedlinePct());
            healthyPct = parseDecimalWithFallback(overview.healthyPct(), dualLedgerProperties.getHealthyPct());
        } else {
            redlinePct = safetyThresholdDecimal(REDLINE_CONFIG_KEY, dualLedgerProperties.getRedlinePct());
            healthyPct = safetyThresholdDecimal(HEALTHY_CONFIG_KEY, dualLedgerProperties.getHealthyPct());
        }

        BigDecimal nexLiabilityUnits = nexLiabilityUnits(source);
        boolean valuationReliable = uvtValuationReliable(nexLiabilityUnits, currentNexPrice)
                && (proposedNexPrice == null || proposedNexPrice.signum() > 0);
        // F5 moves a commission from cooling to available in one transaction.
        List<Map<String, Object>> accounts = liabilityRows(nexUsdRate, nexLiabilityUnits,
                source.commissionCoverageAmounts(), source).stream()
                .map(row -> account(
                        String.valueOf(row.get("category")),
                        String.valueOf(row.get("label")),
                        decimal(row.get("amountUsdt")),
                        String.valueOf(row.get("source"))))
                .toList();
        BigDecimal liabilitiesUsd = accounts.stream()
                .map(account -> (BigDecimal) account.get("amount"))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal coverageRatio = pct(reserveUsd, liabilitiesUsd);
        boolean redlineBreached = liabilitiesUsd.signum() <= 0 ? coverageRatio.compareTo(redlinePct) < 0
                : reserveUsd.multiply(BigDecimal.valueOf(100)).compareTo(liabilitiesUsd.multiply(redlinePct)) < 0;
        boolean healthyForAlert = valuationReliable && liabilitiesUsd.signum() > 0
                && reserveUsd.multiply(ONE_HUNDRED).compareTo(liabilitiesUsd.multiply(healthyPct)) >= 0;
        Map<String, Object> snapshot = section(
                "reserveUsd", money(reserveUsd),
                "liabilitiesUsd", money(liabilitiesUsd),
                "ratioReserveUsd", reserveUsd,
                "ratioLiabilitiesUsd", liabilitiesUsd,
                "nexUsdRate", nexUsdRate,
                "valuationReliable", valuationReliable,
                "coverageRatio", proposedNexPrice == null ? pctScale(coverageRatio) : coverageRatio,
                "redlinePct", pctScale(redlinePct),
                "healthyPct", pctScale(healthyPct),
                "redlineBreached", redlineBreached);
        if (!fullView) {
            Projection projection = valuationReliable
                    ? new Projection(pctScale(coverageRatio), reserve.beforeFloorUsd(), liabilitiesUsd)
                    : Projection.UNAVAILABLE;
            return new DualLedgerSnapshot(section("snapshot", snapshot), healthyForAlert, projection, null, null);
        }
        ReserveHistory flows = reserveHistory(now, 7, true);
        BigDecimal runRiskPct = safetyThresholdDecimal(RUN_RISK_CONFIG_KEY, dualLedgerProperties.getRunRiskPct());
        String scope = configValue(SCOPE_CONFIG_KEY, "all active liabilities");
        BigDecimal queueBacklogUsd = safe(ledgerRepository.sumActiveWithdrawalQueueUsdt());
        BigDecimal roundedQueueBacklogUsd = money(queueBacklogUsd);
        BigDecimal netFlow24hUsd = flows.since(now.minusDays(1));
        BigDecimal prevNetFlow24hUsd = flows.since(now.minusDays(2)).subtract(netFlow24hUsd);
        BigDecimal avgRiskScore = safe(ledgerRepository.avgActiveWithdrawalQueueRiskScore()).setScale(0, RoundingMode.HALF_UP);

        Map<String, Object> response = section(
                "service", "nexion-backend",
                "domain", "B",
                "generatedAt", now,
                "sources", List.of(
                        "nx_treasury_reserve_ledger",
                        "nx_price_index:UVT_USDT",
                        "nx_user_wallet",
                        "nx_wallet_ledger",
                        "nx_withdrawal_order",
                        "nx_staking_position",
                        "nx_nex_lock_order",
                        "nx_genesis_holding",
                        "nx_treasury_legacy_lock_liability",
                        "nx_config_item:wallet.dual-ledger.safety-thresholds",
                        "H1 growth rhythm facade"));
        response.put("h1Rhythm", bRhythmSummary());
        List<Map<String, Object>> coveragePoints = coverageSeriesPoints(flows, reserveUsd, liabilitiesUsd);
        snapshot.putAll(section(
                "runRiskPct", pctScale(runRiskPct),
                "netFlow24hUsd", money(netFlow24hUsd),
                "queueBacklogCount", ledgerRepository.countActiveWithdrawalQueue(),
                "queueBacklogUsd", roundedQueueBacklogUsd.signum() == 0 && queueBacklogUsd.signum() > 0
                        ? queueBacklogUsd : roundedQueueBacklogUsd,
                "avgRiskScore", avgRiskScore.longValue(),
                "coverageSeries", coveragePoints.stream().map(point -> point.get("coverageRatio")).toList(),
                "coverageSeriesPoints", coveragePoints,
                "coverageSeriesIntervalHours", B1_COVERAGE_SERIES_INTERVAL_HOURS,
                "scope", scope));
        response.put("snapshot", snapshot);
        snapshot.put("thresholdVersion", thresholdVersion);
        response.put("accounts", accounts.stream().map(this::scaleAccount).toList());
        Map<String, Object> maturity = maturityForecast("7d", now).getData();
        response.put("maturity7d", maturity7d(maturity));
        response.put("prev", section(
                "reserveUsd", money(reserveUsd.subtract(netFlow24hUsd)),
                "netFlow24hUsd", money(prevNetFlow24hUsd)));
        return new DualLedgerSnapshot(response, healthyForAlert, Projection.UNAVAILABLE, flows, maturity);
    }

    private record DualLedgerSnapshot(Map<String, Object> data, boolean healthyForAlert, Projection projection,
                                      ReserveHistory flows, Map<String, Object> maturity) {}

    private Map<String, Object> bRhythmSummary() {
        Map<String, Object> summary = new LinkedHashMap<>(GrowthRhythmSnapshot.from(configFacade, readTimeSeedPolicy).summary());
        String currentPhase = String.valueOf(summary.getOrDefault("currentPhase", ""));
        summary.put("currentPhaseName", StringUtils.hasText(currentPhase) ? currentPhase : "未配置");
        return summary;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> bDomainDashboard() {
        return bDomainDashboard(false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> bDomainDashboard(boolean categorizedRiskFeed) {
        boolean acknowledged = configFacade.activeValue(B_ALERT_COVERAGE_ACK_KEY).map(Boolean::parseBoolean).orElse(false);
        if (acknowledged) {
            // Read coverage after locking the acknowledgement so an older sample cannot clear a later acknowledgement.
            acknowledged = configFacade.activeValueForUpdate(B_ALERT_COVERAGE_ACK_KEY)
                    .map(Boolean::parseBoolean).orElse(false);
        }
        var snapshot = readDualLedgerSnapshot(null, true);
        if (acknowledged && snapshot.healthyForAlert()) {
            saveCoverageAlertAcknowledgement(false);
            acknowledged = false;
        }
        return ApiResult.ok(bDomainDashboard(snapshot, acknowledged, categorizedRiskFeed));
    }

    private Map<String, Object> bDomainDashboard(
            DualLedgerSnapshot snapshot, boolean acknowledged, boolean categorizedRiskFeed) {
        var dualLedger = snapshot.data();
        LocalDateTime now = snapshot.flows().now();
        List<BigDecimal> daily = netFlowSeries(snapshot.flows());
        List<Map<String, Object>> warnings = new ArrayList<>();
        Map<String, Object> response = section(
                "service", "nexion-backend",
                "domain", "B",
                "generatedAt", now,
                "sources", List.of(
                        "nx_user_wallet",
                        "nx_wallet_ledger",
                        "nx_withdrawal_order",
                        "nx_staking_position",
                        "nx_deposit_order",
                        "nx_exchange_order",
                        "nx_emergency_control_setting:killswitch.*",
                        "nx_emergency_control_setting:emergency.killswitch.*"));
        response.put("warnings", warnings);
        response.put("dualLedger", dualLedger);
        response.put("alerts", section(
                "coverageRedlineAcked", acknowledged,
                "sources", List.of("nx_config_item:" + B_ALERT_COVERAGE_ACK_KEY)));
        response.put("liquidity", liquidityDashboard(snapshot));
        response.put("funnel", funnelDashboard(now, daily));
        response.put("rhythm", rhythmDashboard(dualLedger, daily));
        response.put("riskRadar", riskRadarDashboard(dualLedger, warnings, categorizedRiskFeed, now));
        return response;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiResult<Map<String, Object>> acknowledgeBDomainAlert(String alertId, String idempotencyKey, TreasuryAlertAckRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedAlertId = alertId == null ? "" : alertId.trim().toLowerCase(Locale.ROOT);
        if (!B_ALERT_COVERAGE_ID.equals(normalizedAlertId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "B_ALERT_NOT_SUPPORTED");
        }
        String operator = trimToNull(request.operator());
        if (operator == null) {
            return ApiResult.fail(OpsErrorCode.OPERATOR_REQUIRED.httpStatus(), OpsErrorCode.OPERATOR_REQUIRED.name());
        }
        String reason = request.reason().trim();
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                B_ALERT_ACK_IDEMPOTENCY_SCOPE,
                idempotencyKey,
                bAlertAckRequestHash(normalizedAlertId, reason, operator),
                ApiResult.class,
                () -> acknowledgeBDomainAlertNew(normalizedAlertId, idempotencyKey.trim(), reason, operator));
    }

    private ApiResult<Map<String, Object>> acknowledgeBDomainAlertNew(
            String normalizedAlertId,
            String idempotencyKey,
            String reason,
            String operator) {
        configFacade.activeValueForUpdate(B_ALERT_COVERAGE_ACK_KEY);
        var snapshot = readDualLedgerSnapshot(null, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) snapshot.data().getOrDefault("snapshot", Map.of());
        BigDecimal coverageRatio = decimal(values.get("coverageRatio"));
        BigDecimal healthyPct = decimal(values.get("healthyPct"));
        if (coverageRatio.compareTo(healthyPct) >= 0) {
            return ApiResult.fail(409, "B_ALERT_NOT_ACTIVE");
        }
        saveCoverageAlertAcknowledgement(true);
        audit("B1_COVERAGE_ALERT_ACKED", "TREASURY_ALERT", normalizedAlertId, null, section(
                "alertId", normalizedAlertId,
                "reason", reason,
                "operator", operator,
                "idempotencyKey", idempotencyKey));
        Map<String, Object> response = bDomainDashboard(snapshot, true, false);
        response.put("alertAck", section("alertId", normalizedAlertId, "acknowledged", true));
        return ApiResult.ok(response);
    }

    private void saveCoverageAlertAcknowledgement(boolean acknowledged) {
        configFacade.upsertAdminValue(B_ALERT_COVERAGE_ACK_KEY, Boolean.toString(acknowledged),
                "BOOLEAN", "treasury_b", "B1 coverage redline alert acknowledgement");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> createInjection(String idempotencyKey, TreasuryInjectionRequest request) {
        requireD3Command(idempotencyKey, request == null ? null : request.reason());
        BigDecimal requestedAmount = request.amount();
        if (requestedAmount == null || requestedAmount.signum() <= 0) {
            throw new BizException(400, "AMOUNT_MUST_BE_POSITIVE");
        }
        if (requestedAmount.scale() > 2) {
            throw new BizException(400, "D3_INJECTION_AMOUNT_PRECISION_INVALID");
        }
        BigDecimal amount = requestedAmount.setScale(2, RoundingMode.UNNECESSARY);
        if (!StringUtils.hasText(request.voucherNo())) {
            throw new BizException(400, "VOUCHER_NO_REQUIRED");
        }
        String voucherNo = request.voucherNo().trim();
        String reason = request.reason().trim();
        String operator = AdminActorResolver.resolve(request.operator());
        if (!StringUtils.hasText(operator)) {
            throw new BizException(400, OpsErrorCode.OPERATOR_REQUIRED.name());
        }
        // Replay the original receipt before the voucher format rules below so that a
        // tightened rule never re-judges an already booked injection retried under the same key.
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBound(
                D3_RESERVE_INJECTION_IDEMPOTENCY_SCOPE,
                idempotencyKey,
                reserveInjectionRequestHash(amount, voucherNo, reason, operator),
                ApiResult.class, "finance_d3_read", voucherNo.toUpperCase(Locale.ROOT),
                () -> createInjectionValidated(idempotencyKey.trim(), amount, voucherNo, reason, operator));
    }

    private ApiResult<Map<String, Object>> createInjectionValidated(
            String idempotencyKey, BigDecimal amount, String voucherNo, String reason, String operator) {
        if (!voucherNo.matches("[A-Za-z0-9][A-Za-z0-9:_./-]{5,95}")
                || voucherNo.matches("(?i)^D3-\\d+$")
                || voucherNo.matches("(?i).*(bootstrap|fixture).*")) {
            throw new BizException(400, "VOUCHER_NO_INVALID");
        }
        return createInjectionNew(idempotencyKey, amount, voucherNo, reason, operator);
    }

    /**
     * Local-development only caller: serializes the target calculation and the canonical D3 injection
     * in one database transaction. The caller is profile-gated; this method itself never bypasses the
     * normal D3 idempotency, audit or outbox path.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> ensureDevelopmentReserve(
            BigDecimal minimumReserveUsdt,
            LocalDate businessDay) {
        BigDecimal minimum = minimumReserveUsdt == null
                ? BigDecimal.ZERO
                : minimumReserveUsdt.setScale(2, RoundingMode.CEILING);
        if (minimum.signum() <= 0 || businessDay == null) {
            throw new IllegalArgumentException("DEVELOPMENT_TREASURY_RESERVE_INPUT_INVALID");
        }

        ledgerRepository.lockOperationMutex(D3_DEVELOPMENT_RESERVE_MUTEX);
        Map<String, Object> dualLedger = dualLedgerSnapshot();
        Object rawSnapshot = dualLedger.get("snapshot");
        if (!(rawSnapshot instanceof Map<?, ?> snapshot)) {
            return ApiResult.fail(503, "DEVELOPMENT_TREASURY_SNAPSHOT_UNAVAILABLE");
        }
        BigDecimal reserve = decimal(snapshot.get("reserveUsd"));
        BigDecimal liabilities = decimal(snapshot.get("liabilitiesUsd"));
        BigDecimal redlinePct = decimal(snapshot.get("redlinePct"));
        BigDecimal healthyPct = decimal(snapshot.get("healthyPct"));
        BigDecimal nexUsdRate = decimal(snapshot.get("nexUsdRate"));
        if (!Boolean.TRUE.equals(snapshot.get("valuationReliable"))
                || reserve.signum() < 0
                || liabilities.signum() < 0
                || nexUsdRate.signum() <= 0
                || redlinePct.signum() <= 0
                || healthyPct.compareTo(redlinePct) <= 0) {
            return ApiResult.fail(503, "DEVELOPMENT_TREASURY_SNAPSHOT_INVALID");
        }

        BigDecimal coverageTarget = liabilities.multiply(healthyPct)
                .divide(ONE_HUNDRED, 2, RoundingMode.CEILING);
        BigDecimal targetReserve = minimum.max(coverageTarget).setScale(2, RoundingMode.CEILING);
        BigDecimal amount = targetReserve.subtract(reserve).setScale(2, RoundingMode.CEILING);
        if (amount.signum() <= 0) {
            return ApiResult.ok(section("injected", false, "amount", BigDecimal.ZERO));
        }

        String dayKey = DateTimeFormatter.BASIC_ISO_DATE.format(businessDay);
        String amountCents = amount.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).toPlainString();
        String commandSuffix = dayKey + ":" + amountCents;
        ApiResult<Map<String, Object>> injection = createInjection(
                "development:treasury-reserve:" + commandSuffix,
                new TreasuryInjectionRequest(
                        amount,
                        "DEV-LOCAL-TREASURY-" + dayKey + "-" + amountCents,
                        "Local development reserve for app reward flows",
                        "development-system"));
        if (injection == null || injection.getCode() != 0) {
            return injection == null
                    ? ApiResult.fail(500, "DEVELOPMENT_TREASURY_RESERVE_COMMAND_FAILED")
                    : injection;
        }
        return ApiResult.ok(section("injected", true, "amount", amount));
    }

    private ApiResult<Map<String, Object>> createInjectionNew(
            String idempotencyKey,
            BigDecimal amount,
            String voucherNo,
            String reason,
            String operator) {
        if (ledgerRepository.reserveVoucherExists(voucherNo)) {
            throw new BizException(409, "VOUCHER_ALREADY_REGISTERED");
        }
        BigDecimal oldReserve = currentReserveWithVietQr()
                .subtract(safe(ledgerRepository.sumActiveStakingPrincipalUsdt()))
                .max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal newReserve = oldReserve.add(amount).setScale(2, RoundingMode.HALF_UP);
        try {
            ledgerRepository.recordReserveInjection(voucherNo, amount, reason, operator, idempotencyKey);
        } catch (DuplicateKeyException race) {
            throw new BizException(409, "VOUCHER_ALREADY_REGISTERED");
        }
        if (configFacade.activeValueForUpdate(B_ALERT_COVERAGE_ACK_KEY).map(Boolean::parseBoolean).orElse(false)
                && readDualLedgerSnapshot(null, false).healthyForAlert()) {
            saveCoverageAlertAcknowledgement(false);
        }
        auditRequired("D3_TREASURY_RESERVE_INJECTION", "TREASURY_RESERVE", voucherNo, operator, section(
                "voucherNo", voucherNo,
                "amount", amount,
                "oldReserveUsd", oldReserve,
                "newReserveUsd", newReserve,
                "reason", reason,
                "idempotencyKey", idempotencyKey));
        eventOutboxService.publish("TREASURY_RESERVE", voucherNo, "admin.treasury_reserve_injected", section(
                "voucherNo", voucherNo, "amountUsdt", amount, "operator", operator, "reason", reason));
        Map<String, Object> response = new LinkedHashMap<>(reserve().getData());
        response.put("injection", section(
                "voucherNo", voucherNo,
                "amount", amount,
                "oldReserveUsd", oldReserve,
                "newReserveUsd", newReserve));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> updateScope(String idempotencyKey, TreasuryScopeRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!StringUtils.hasText(request.scope())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SCOPE_REQUIRED");
        }
        String scope = request.scope().trim();
        String reason = request.reason().trim();
        String operator = trimToNull(request.operator());
        if (operator == null) {
            return ApiResult.fail(OpsErrorCode.OPERATOR_REQUIRED.httpStatus(), OpsErrorCode.OPERATOR_REQUIRED.name());
        }
        String requestHash = structuredRequestHash(section(
                "scope", scope,
                "reason", reason,
                "operator", operator), "B_SCOPE_UPDATE_HASH_FAILED");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ApiResult<Map<String, Object>> result = (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                B_SCOPE_IDEMPOTENCY_SCOPE,
                idempotencyKey,
                requestHash,
                ApiResult.class,
                () -> updateScopeNew(idempotencyKey.trim(), scope, reason, operator));
        return result;
    }

    private ApiResult<Map<String, Object>> updateScopeNew(
            String idempotencyKey,
            String scope,
            String reason,
            String operator) {
        configFacade.upsertAdminValue(SCOPE_CONFIG_KEY, scope, "STRING", "wallet", "B1 dual ledger scope");
        audit("B1_DUAL_LEDGER_SCOPE_CHANGED", "TREASURY_SCOPE", SCOPE_CONFIG_KEY, operator, section(
                "scope", scope,
                "reason", reason,
                "idempotencyKey", idempotencyKey));
        Map<String, Object> response = dualLedger().getData();
        response.put("scopeUpdate", section("scope", scope));
        return ApiResult.ok(response);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiResult<Map<String, Object>> updateThresholds(String idempotencyKey, TreasuryThresholdRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request.redlinePct() == null && request.healthyPct() == null && request.runRiskPct() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "THRESHOLD_REQUIRED");
        }
        TreasuryThresholdRequest values = normalizeThresholds(request);
        String operator = trimToNull(values.operator());
        if (operator == null) {
            return ApiResult.fail(OpsErrorCode.OPERATOR_REQUIRED.httpStatus(), OpsErrorCode.OPERATOR_REQUIRED.name());
        }
        Map<String, Object> payload = section(
                "redlinePct", values.redlinePct(),
                "healthyPct", values.healthyPct(),
                "runRiskPct", values.runRiskPct(),
                "reason", values.reason().trim(),
                "operator", operator);
        if (values.expectedVersion() != null) {
            payload.put("expectedVersion", values.expectedVersion());
        }
        String requestHash = structuredRequestHash(payload, "B_THRESHOLD_UPDATE_HASH_FAILED");
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                B_THRESHOLD_IDEMPOTENCY_SCOPE,
                idempotencyKey,
                requestHash,
                ApiResult.class,
                () -> updateThresholdsNew(idempotencyKey.trim(), values, values.expectedVersion(), operator, null));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public ApiResult<Map<String, Object>> previewThresholdApproval(TreasuryThresholdRequest request, long expectedVersion) {
        if (request == null || request.redlinePct() == null || request.runRiskPct() != null) {
            return ApiResult.fail(422, "B1_THRESHOLDS_PROPOSAL_INVALID");
        }
        B1ThresholdChange change = thresholdChange(normalizeThresholds(request));
        ApiResult<Void> validation = validateThresholdChange(change, expectedVersion, true);
        if (validation.getCode() != 0) {
            return ApiResult.fail(validation.getCode(), validation.getMessage());
        }
        return ApiResult.ok(Map.of("before", change.before().summary(), "after", change.after().summary()));
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> executeApprovedThresholds(
            String idempotencyKey, TreasuryThresholdRequest request, long expectedVersion) {
        String operationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || operationId == null) {
            return ApiResult.fail(409, "B1_THRESHOLDS_APPROVAL_REQUIRED");
        }
        if (request == null || request.redlinePct() == null || request.runRiskPct() != null) {
            return ApiResult.fail(422, "B1_THRESHOLDS_PROPOSAL_INVALID");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request.reason());
        if (guard != null) {
            return guard;
        }
        return updateThresholdsNew(idempotencyKey.trim(), normalizeThresholds(request), expectedVersion,
                AdminActorResolver.resolve(null), operationId);
    }

    private ApiResult<Map<String, Object>> updateThresholdsNew(
            String idempotencyKey,
            TreasuryThresholdRequest values,
            Long expectedVersion,
            String operator,
            String approvalOperationId) {
        if (approvalOperationId == null) {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (((values.redlinePct() != null || values.healthyPct() != null)
                    && !TreasuryThresholdApproval.hasAuthority(authentication, "overview_b1_redline_write"))
                    || (values.runRiskPct() != null
                    && !TreasuryThresholdApproval.hasAuthority(authentication, "overview_b1_runrisk_write"))) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), OpsErrorCode.FORBIDDEN.name());
            }
        }
        if (!A2ReplayContext.isReplaying()
                && (values.redlinePct() != null || values.healthyPct() != null)
                && lockMapper.countActiveByTarget("B", "coverage_thresholds", "current") > 0) {
            throw new BizException(409, "OBJECT_LOCKED_BY_A2");
        }
        ledgerRepository.lockOperationMutex(B1_THRESHOLD_MUTEX);
        B1ThresholdChange change = thresholdChange(values);
        if (approvalOperationId != null && expectedVersion != null && change.version() > expectedVersion) {
            throw new ThresholdVersionAdvanced(409, "CONFIG_VERSION_CONFLICT");
        }
        ApiResult<Void> validation = validateThresholdChange(change, expectedVersion, approvalOperationId != null);
        if (validation.getCode() != 0) {
            return ApiResult.fail(validation.getCode(), validation.getMessage());
        }
        Map<String, Object> changed = new LinkedHashMap<>();
        if (values.redlinePct() != null) {
            configFacade.upsertAdminValue(REDLINE_CONFIG_KEY, values.redlinePct().toPlainString(), "NUMBER", "wallet", "B1 coverage redline threshold");
            changed.put("redlinePct", values.redlinePct());
        }
        if (values.healthyPct() != null) {
            configFacade.upsertAdminValue(HEALTHY_CONFIG_KEY, values.healthyPct().toPlainString(), "NUMBER", "wallet", "B1 coverage healthy threshold");
            changed.put("healthyPct", values.healthyPct());
        }
        if (values.runRiskPct() != null) {
            configFacade.upsertAdminValue(RUN_RISK_CONFIG_KEY, values.runRiskPct().toPlainString(), "NUMBER", "wallet", "B1 run-risk threshold");
            changed.put("runRiskPct", values.runRiskPct());
        }
        long version = change.version();
        if (change.redlineDirection() != 0 || change.before().healthyPct().compareTo(change.after().healthyPct()) != 0) {
            version++;
            configFacade.upsertAdminValue(B1_THRESHOLD_VERSION_KEY, Long.toString(version),
                    "NUMBER", "wallet", "B1 coverage thresholds version");
        }

        Map<String, Object> auditDetail = section("changed", changed, "reason", values.reason().trim(),
                "idempotencyKey", idempotencyKey);
        if (approvalOperationId != null) {
            auditDetail.put("operationId", approvalOperationId);
            auditDetail.put("before", change.before().summary());
            auditDetail.put("after", change.after().summary());
            auditRequired("B1_DUAL_LEDGER_THRESHOLDS_CHANGED", "DUAL_LEDGER_THRESHOLDS", "B1", operator, auditDetail);
            return ApiResult.ok(section("redlinePct", change.after().redlinePct(),
                    "healthyPct", change.after().healthyPct(), "thresholdVersion", version));
        }
        audit("B1_DUAL_LEDGER_THRESHOLDS_CHANGED", "DUAL_LEDGER_THRESHOLDS", "B1", operator, auditDetail);
        Map<String, Object> response = dualLedger().getData();
        response.put("thresholdUpdate", changed);
        return ApiResult.ok(response);
    }

    private TreasuryThresholdRequest normalizeThresholds(TreasuryThresholdRequest request) {
        return new TreasuryThresholdRequest(
                request.redlinePct() == null ? null
                        : threshold(request.redlinePct(), "redlinePct", new BigDecimal("79.9"), BigDecimal.valueOf(150)),
                request.healthyPct() == null ? null
                        : threshold(request.healthyPct(), "healthyPct", new BigDecimal("99.9"), BigDecimal.valueOf(200)),
                request.runRiskPct() == null ? null
                        : threshold(request.runRiskPct(), "runRiskPct", BigDecimal.ZERO, BigDecimal.valueOf(100)),
                request.reason(), request.operator(), request.expectedVersion());
    }

    private long b1ThresholdVersion() {
        return configFacade.activeValue(B1_THRESHOLD_VERSION_KEY).map(Long::parseLong).orElse(0L);
    }

    private B1ThresholdChange thresholdChange(TreasuryThresholdRequest values) {
        long version = b1ThresholdVersion();
        B1CoverageThresholds before = new B1CoverageThresholds(
                safetyThresholdDecimal(REDLINE_CONFIG_KEY, dualLedgerProperties.getRedlinePct()),
                safetyThresholdDecimal(HEALTHY_CONFIG_KEY, dualLedgerProperties.getHealthyPct()));
        B1CoverageThresholds after = new B1CoverageThresholds(
                values.redlinePct() == null ? before.redlinePct() : values.redlinePct(),
                values.healthyPct() == null ? before.healthyPct() : values.healthyPct());
        return new B1ThresholdChange(version, before, after);
    }

    private ApiResult<Void> validateThresholdChange(B1ThresholdChange change, Long expectedVersion, boolean approval) {
        if (expectedVersion != null && expectedVersion != change.version()) {
            return ApiResult.fail(409, "CONFIG_VERSION_CONFLICT");
        }
        if (change.after().redlinePct().compareTo(change.after().healthyPct()) >= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REDLINE_MUST_BE_BELOW_HEALTHY");
        }
        if (!approval) {
            return change.redlineDirection() < 0 ? ApiResult.fail(409, "B1_THRESHOLDS_APPROVAL_REQUIRED") : ApiResult.ok();
        }
        if (change.redlineDirection() >= 0) {
            return ApiResult.fail(422, "B1_THRESHOLDS_AMPLIFICATION_REQUIRED");
        }
        Map<?, ?> snapshot = (Map<?, ?>) dualLedgerSnapshot(null, false).get("snapshot");
        if (!Boolean.TRUE.equals(snapshot.get("valuationReliable"))) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_UNAVAILABLE.httpStatus(), OpsErrorCode.COVERAGE_UNAVAILABLE.name());
        }
        BigDecimal reserve = decimal(snapshot.get("ratioReserveUsd"));
        BigDecimal liabilities = decimal(snapshot.get("ratioLiabilitiesUsd"));
        BigDecimal redline = change.after().redlinePct();
        boolean belowRedline = liabilities.signum() == 0 ? pct(reserve, liabilities).compareTo(redline) < 0
                : reserve.multiply(ONE_HUNDRED).compareTo(liabilities.multiply(redline)) < 0;
        return belowRedline ? ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                OpsErrorCode.COVERAGE_BELOW_REDLINE.name()) : ApiResult.ok();
    }

    private record B1ThresholdChange(long version, B1CoverageThresholds before, B1CoverageThresholds after) {
        int redlineDirection() {
            return after.redlinePct().compareTo(before.redlinePct());
        }
    }

    public static final class ThresholdVersionAdvanced extends BizException {
        private ThresholdVersionAdvanced(int code, String reason) {
            super(code, reason);
        }
    }

    private record B1CoverageThresholds(BigDecimal redlinePct, BigDecimal healthyPct) {
        String summary() {
            return "红线 " + redlinePct.stripTrailingZeros().toPlainString()
                    + "% / 健康线 " + healthyPct.stripTrailingZeros().toPlainString() + "%";
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiResult<Map<String, Object>> updateBankRunThresholds(
            String idempotencyKey,
            BankRunThresholdRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        boolean hasYellow = StringUtils.hasText(request.yellowPct());
        boolean hasRedline = StringUtils.hasText(request.redlinePct());
        if (!hasYellow && !hasRedline) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "BANKRUN_THRESHOLD_REQUIRED");
        }
        BankRunThresholdPolicy.Bands currentBands = BankRunThresholdPolicy.resolve(configFacade);
        BigDecimal yellow = hasYellow
                ? bankRunThreshold(request.yellowPct(), "yellowPct", new BigDecimal("5"), new BigDecimal("50"))
                : currentBands.yellowPct();
        BigDecimal redline = hasRedline
                ? bankRunThreshold(request.redlinePct(), "redlinePct", new BigDecimal("10"), new BigDecimal("80"))
                : currentBands.redlinePct();
        String operator = AdminActorResolver.resolve(request.operator());
        if (!StringUtils.hasText(operator)) {
            return ApiResult.fail(OpsErrorCode.OPERATOR_REQUIRED.httpStatus(), OpsErrorCode.OPERATOR_REQUIRED.name());
        }
        String reason = request.reason().trim();
        String requestHash = structuredRequestHash(section(
                "yellowPct", yellow,
                "redlinePct", redline,
                "changeYellow", hasYellow,
                "changeRedline", hasRedline,
                "reason", reason,
                "operator", operator), "B5_BANKRUN_THRESHOLD_HASH_FAILED");
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                B_BANK_RUN_THRESHOLD_IDEMPOTENCY_SCOPE,
                idempotencyKey,
                requestHash,
                ApiResult.class,
                () -> updateBankRunThresholdsNew(
                        idempotencyKey.trim(), hasYellow ? yellow : null, hasRedline ? redline : null, reason, operator));
    }

    private ApiResult<Map<String, Object>> updateBankRunThresholdsNew(
            String idempotencyKey,
            BigDecimal yellow,
            BigDecimal redline,
            String reason,
            String operator) {
        var change = BankRunThresholdPolicy.applyDirect(configFacade, yellow, redline, null);
        audit("B5_BANKRUN_THRESHOLDS_CHANGED", "RISK_THRESHOLD", "bankrun", operator, section(
                "yellowPct", change.after().yellowPct(),
                "redlinePct", change.after().redlinePct(),
                "version", change.newVersion(),
                "reason", reason,
                "idempotencyKey", idempotencyKey,
                "linkedDomain", "J1:R1"));
        return bDomainDashboard();
    }

    public ApiResult<PageResult<TreasuryLedgerBillView>> ledgerBills(TreasuryLedgerQueryRequest request) {
        ensureD4FallbackSeedData();
        int pageNum = Math.max(1, request == null || request.pageNum() == null ? 1 : request.pageNum());
        int pageSize = clamp(request == null || request.pageSize() == null ? 20 : request.pageSize(), 1, 100);
        String type = normalizeLedgerType(request == null ? null : request.type());
        Long userId = request == null ? null : request.userId();
        if (userId != null && userId <= 0) {
            throw new BizException(400, "USER_ID_INVALID");
        }
        if (userId != null && !ledgerRepository.userExists(userId)) {
            throw new BizException(404, "USER_NOT_FOUND");
        }
        String keyword = trimToNull(request == null ? null : request.keyword());
        String bizNo = trimToNull(request == null ? null : request.bizNo());
        String status = normalizeD4Status(request == null ? null : request.status());
        LocalDateTime from = parseD4Time(request == null ? null : request.from(), false);
        LocalDateTime to = parseD4Time(request == null ? null : request.to(), true);
        requireD4TimeRange(from, to);
        long total = ledgerRepository.countLedgerBills(type, userId, keyword, bizNo, status, from, to);
        long offset = (pageNum - 1L) * pageSize;
        if (offset >= total) {
            return ApiResult.ok(new PageResult<>(total, pageNum, pageSize, List.of()));
        }
        List<TreasuryLedgerBillView> rows = ledgerRepository.pageLedgerBills(
                type, userId, keyword, bizNo, status, from, to, pageSize, offset);
        return ApiResult.ok(new PageResult<>(total, pageNum, pageSize, rows));
    }

    @Transactional(readOnly = true)
    public ApiResult<TreasuryLedgerBillView.D4Page> d4Bills(TreasuryLedgerQueryRequest request) {
        var page = ledgerBills(request).getData();
        var ids = page.getRecords().stream().map(TreasuryLedgerBillView::userId).distinct().toList();
        var accounts = new java.util.HashMap<Long, TreasuryLedgerRepository.D4Account>();
        for (var account : ledgerRepository.d4Accounts(ids)) {
            accounts.put(account.userId(), account);
        }
        var rows = page.getRecords().stream().map(bill -> {
            var account = accounts.get(bill.userId());
            return new TreasuryLedgerBillView.D4Row(bill, account == null ? null : account.supportAdvisorName(),
                    account == null ? null : account.advisorIdentity());
        }).toList();
        return ApiResult.ok(new TreasuryLedgerBillView.D4Page(
                page.getTotal(), page.getPageNum(), page.getPageSize(), rows, true));
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> d4UserLedger(Long userId, String from, String to) {
        var result = userLedger(userId, from, to);
        if (result.getCode() != 0) return result;
        var account = ledgerRepository.d4Accounts(List.of(userId)).stream().findFirst().orElse(null);
        result.getData().put("nickname", account == null ? null : account.nickname());
        result.getData().put("supportAdvisorName", account == null ? null : account.supportAdvisorName());
        result.getData().put("supportAdvisorIdentity", account == null ? null : account.advisorIdentity());
        return result;
    }

    public ApiResult<Map<String, Object>> userLedger(Long userId) {
        return userLedger(userId, null, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> userLedger(Long userId, String fromText, String toText) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        if (supportOwnership.currentSupportReader()) supportOwnership.customerQueryScope(userId);
        if (!ledgerRepository.userExists(userId)) {
            throw new BizException(404, "USER_NOT_FOUND");
        }
        ensureD4FallbackSeedData();
        LocalDateTime from = parseD4Time(fromText, false);
        LocalDateTime to = parseD4Time(toText, true);
        requireD4TimeRange(from, to);
        long total = ledgerRepository.countLedgerBills(null, userId, null, null, null, from, to);
        if (total > D4_MAX_AUDIT_ROWS) {
            return ApiResult.fail(422, "D4_USER_LEDGER_TOO_LARGE_REFINE_RANGE");
        }
        List<TreasuryLedgerBillView> rows = ledgerRepository.pageLedgerBills(
                null, userId, null, null, null, from, to, D4_MAX_AUDIT_ROWS, 0);
        String userNo = rows.stream()
                .map(TreasuryLedgerBillView::userNo)
                .filter(StringUtils::hasText)
                .findFirst()
                .orElse(formatUserNo(userId));
        String nickname = rows.stream()
                .map(TreasuryLedgerBillView::nickname)
                .filter(StringUtils::hasText)
                .findFirst()
                .orElse(null);
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        Map<String, BigDecimal> categorySums = new LinkedHashMap<>();
        for (String billType : D4_BILL_TYPE_ORDER) {
            for (String asset : D4_ASSET_ORDER) {
                categorySums.put(billType + ":" + asset, BigDecimal.ZERO);
            }
        }
        for (TreasuryLedgerBillView row : rows) {
            BigDecimal signed = isCreditDirection(row.direction()) ? safe(row.amount()) : safe(row.amount()).negate();
            sums.merge(row.asset(), signed, BigDecimal::add);
            categorySums.merge(row.billType() + ":" + row.asset(), signed, BigDecimal::add);
        }
        Map<String, Object> response = section(
                "userId", userId,
                "userNo", userNo,
                "nickname", nickname,
                "rows", rows,
                "total", total,
                "sums", sums,
                "categorySums", categorySums,
                "currentUsdtBalance", ledgerRepository.actualUserBalance(userId, "USDT").orElse(BigDecimal.ZERO),
                "currentNexBalance", ledgerRepository.actualUserBalance(userId, "UVT").orElse(BigDecimal.ZERO),
                "sources", List.of("nx_wallet_ledger", "nx_user_wallet"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> runningBalance(Long userId) {
        return runningBalance(userId, null, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> runningBalance(Long userId, String fromText, String toText) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(400, "USER_ID_REQUIRED");
        }
        if (supportOwnership.currentSupportReader()) supportOwnership.customerQueryScope(userId);
        if (!ledgerRepository.userExists(userId)) {
            throw new BizException(404, "USER_NOT_FOUND");
        }
        LocalDateTime from = parseD4Time(fromText, false);
        LocalDateTime to = parseD4Time(toText, true);
        requireD4TimeRange(from, to);
        long total = ledgerRepository.countLedgerBills(null, userId, null, null, null, from, to);
        if (total > D4_MAX_AUDIT_ROWS) {
            return ApiResult.fail(422, "D4_RUNNING_BALANCE_TOO_LARGE_REFINE_RANGE");
        }
        List<TreasuryLedgerBillView> ordered = ledgerRepository.pageLedgerBills(
                        null, userId, null, null, null, from, to, D4_MAX_AUDIT_ROWS, 0).stream()
                .sorted(java.util.Comparator.comparing(TreasuryLedgerBillView::createdAt)
                        .thenComparing(TreasuryLedgerBillView::id))
                .toList();
        Map<String, BigDecimal> openingBalances = new LinkedHashMap<>();
        if (from != null) {
            for (var balance : ledgerRepository.settledBalancesBefore(userId, from)) {
                openingBalances.put(balance.asset(), safe(balance.balanceAfter()));
            }
        }
        Map<String, BigDecimal> previous = new LinkedHashMap<>(openingBalances);
        Map<String, BigDecimal> latestLedger = new LinkedHashMap<>(openingBalances);
        List<Map<String, Object>> rows = new ArrayList<>();
        int breakCount = 0;
        int unsettledCount = 0;
        for (TreasuryLedgerBillView row : ordered) {
            boolean settled = isSettledLedgerStatus(row.status());
            if (!settled) {
                unsettledCount++;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("bill", row);
                item.put("expectedBalanceAfter", previous.get(row.asset()));
                item.put("difference", BigDecimal.ZERO);
                item.put("breakDetected", false);
                item.put("settlementBucket", "UNSETTLED");
                rows.add(item);
                continue;
            }
            BigDecimal signed = isCreditDirection(row.direction()) ? safe(row.amount()) : safe(row.amount()).negate();
            BigDecimal expected = previous.containsKey(row.asset())
                    ? previous.get(row.asset()).add(signed)
                    : safe(row.balanceAfter());
            BigDecimal difference = safe(row.balanceAfter()).subtract(expected);
            boolean broken = difference.compareTo(BigDecimal.ZERO) != 0;
            if (broken) breakCount++;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("bill", row);
            item.put("expectedBalanceAfter", expected);
            item.put("difference", difference);
            item.put("breakDetected", broken);
            item.put("settlementBucket", "SETTLED");
            rows.add(item);
            previous.put(row.asset(), safe(row.balanceAfter()));
            latestLedger.put(row.asset(), safe(row.balanceAfter()));
        }
        boolean currentWalletScope = to == null || !to.isBefore(LocalDateTime.now(clock));
        Map<String, BigDecimal> reconciliation = null;
        String reconciliationScope;
        String reconciliationNote;
        if (currentWalletScope) {
            reconciliation = new LinkedHashMap<>();
            for (String asset : List.of("USDT", "UVT")) {
                BigDecimal wallet = ledgerRepository.actualUserBalance(userId, asset).orElse(BigDecimal.ZERO);
                BigDecimal difference = wallet.subtract(latestLedger.getOrDefault(asset, BigDecimal.ZERO));
                reconciliation.put(asset, difference);
                if (difference.compareTo(BigDecimal.ZERO) != 0) breakCount++;
            }
            reconciliationScope = "CURRENT_WALLET";
            reconciliationNote = "区间覆盖当前账本末端，已核对最新已结算账本余额与当前钱包。";
        } else {
            reconciliationScope = "HISTORICAL_RANGE";
            reconciliationNote = "历史截止区间仅检查区间内已结算流水连续性，不使用当前钱包余额核对。";
        }
        Map<String, Object> response = section(
                "userId", userId,
                "total", total,
                "rows", rows,
                "openingBalances", openingBalances,
                "closingBalances", latestLedger,
                "breakCount", breakCount,
                "unsettledCount", unsettledCount,
                "reconciliationScope", reconciliationScope,
                "reconciliationNote", reconciliationNote,
                "balanced", breakCount == 0,
                "sources", currentWalletScope
                        ? List.of("nx_wallet_ledger", "nx_user_wallet")
                        : List.of("nx_wallet_ledger"));
        response.put("reconciliation", reconciliation);
        return ApiResult.ok(response);
    }

    private boolean isSettledLedgerStatus(String status) {
        String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return Set.of("SUCCESS", "POSTED", "COMPLETED", "CONFIRMED").contains(normalized);
    }

    public byte[] ledgerBillsCsv(TreasuryLedgerQueryRequest request, String reason) {
        return ledgerBillsCsv(request, reason, true);
    }

    public byte[] ledgerBillsCsv(TreasuryLedgerQueryRequest request, String reason, boolean masked) {
        if (!masked) exportMaskingAuthorization.requireComplete();
        String maskingPolicy = masked ? "MASKED" : "NONE";
        String exportReason = trimToNull(reason);
        try {
            a2RuntimePolicy.validateReason(exportReason);
        } catch (BizException ex) {
            if (ex.getCode() == 422) throw new BizException(422, "D4_EXPORT_REASON_LENGTH_INVALID");
            throw ex;
        }
        String type = normalizeLedgerType(request == null ? null : request.type());
        Long userId = request == null ? null : request.userId();
        if (userId != null && userId <= 0) throw new BizException(400, "USER_ID_INVALID");
        String keyword = trimToNull(request == null ? null : request.keyword());
        String bizNo = trimToNull(request == null ? null : request.bizNo());
        String status = normalizeD4Status(request == null ? null : request.status());
        LocalDateTime from = parseD4Time(request == null ? null : request.from(), false);
        LocalDateTime to = parseD4Time(request == null ? null : request.to(), true);
        requireD4TimeRange(from, to);
        long total = ledgerRepository.countLedgerBills(type, userId, keyword, bizNo, status, from, to);
        if (total > D4_MAX_AUDIT_ROWS) throw new BizException(422, "D4_EXPORT_TOO_LARGE_REFINE_RANGE");
        List<TreasuryLedgerBillView> rows = ledgerRepository.pageLedgerBills(
                type, userId, keyword, bizNo, status, from, to, D4_MAX_AUDIT_ROWS, 0);
        String fields = "bill_id," + (masked ? "user_masked" : "user_no")
                + ",bill_type,subtype,asset,direction,amount,balance_after,status,ref,created_at";
        StringBuilder csv = new StringBuilder("\uFEFF").append(fields).append("\r\n");
        for (TreasuryLedgerBillView row : rows) {
            csv.append(csvCell(row.id())).append(',')
                    .append(csvCell(masked ? maskUserNo(row.userNo()) : row.userNo())).append(',')
                    .append(csvCell(row.billType())).append(',')
                    .append(csvCell(row.subtype())).append(',')
                    .append(csvCell(row.asset())).append(',')
                    .append(csvCell(row.direction())).append(',')
                    .append(csvCell(row.amount())).append(',')
                    .append(csvCell(row.balanceAfter())).append(',')
                    .append(csvCell(row.status())).append(',')
                    .append(csvCell(masked ? maskBillReference(row) : row.bizNo())).append(',')
                    .append(csvCell(row.createdAt())).append("\r\n");
        }
        auditRequired("admin.report_exported", "D4_BILLS", type == null ? "all" : type,
                AdminActorResolver.resolve(null), section(
                        "exportType", "BILL_CSV",
                        "scope", userId == null ? "platform" : "user",
                        "userId", userId == null ? "" : userId,
                        "billType", type == null ? "all" : type,
                        "fields", fields,
                        "rowCount", rows.size(),
                        "containsPii", true,
                        "maskingPolicy", maskingPolicy,
                        "masked", masked,
                        "format", "CSV",
                        "reason", exportReason,
                        "masking", masked ? "forced" : "none"));
        String exportId = "D4-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        eventOutboxService.publish("BI_REPORT", exportId, "admin.report_exported", section(
                "reportId", exportId,
                "exportType", "BILL_CSV",
                "scope", userId == null ? "platform" : "user",
                "rowCount", rows.size(),
                "containsPii", true,
                "maskingPolicy", maskingPolicy,
                "operator", AdminActorResolver.resolve(null),
                "reason", exportReason,
                "format", "CSV"));
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> liquidityDashboard(DualLedgerSnapshot read) {
        var dualLedger = read.data();
        Map<String, Object> snapshot = (Map<String, Object>) dualLedger.getOrDefault("snapshot", Map.of());
        BigDecimal liabilitiesUsd = decimal(snapshot.get("liabilitiesUsd"));
        List<Map<String, Object>> accounts = ((List<Map<String, Object>>) dualLedger.getOrDefault("accounts", List.of()))
                .stream()
                .map(account -> {
                    BigDecimal amount = decimal(account.get("amount"));
                    Map<String, Object> row = new LinkedHashMap<>(account);
                    row.put("pc", pctScale(pct(amount, liabilitiesUsd)));
                    return row;
                })
                .toList();
        Map<String, Object> maturity = read.maturity();
        List<Map<String, Object>> runway = ((List<Map<String, Object>>) maturity.getOrDefault("daily", List.of()))
                .stream()
                .map(row -> {
                    BigDecimal valueUsdt = money(money(decimal(row.get("withdrawDueUsdt")))
                            .add(money(decimal(row.get("interestDueUsdt"))))
                            .add(decimal(row.get("genesisDividendUsdt")))
                            .add(money(decimal(row.get("trialShadowStressUsdt")))));
                    return section(
                            "day", String.valueOf(row.get("date")),
                            "valueWan", wan(valueUsdt),
                            "valueUsdt", valueUsdt.stripTrailingZeros(),
                            "source", "D3 /api/admin/treasury/maturity-forecast");
                })
                .toList();
        Map<String, Object> exposure = netExposure(7, read.flows()).getData();
        List<Map<String, Object>> flow = ((List<Map<String, Object>>) exposure.getOrDefault("series", List.of()))
                .stream()
                .map(row -> section("label", String.valueOf(row.get("date")),
                        "valueWan", wan(decimal(row.get("netExposureUsdt")))))
                .toList();
        BigDecimal runwayTotalWan = runway.stream()
                .map(row -> decimal(row.get("valueWan")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal runwayTotalUsdt = runway.stream()
                .map(row -> decimal(row.get("valueUsdt")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> response = section(
                "coverage", snapshot,
                "liabilities", accounts,
                "runway", runway,
                "runwayTotalWan", runwayTotalWan,
                "runwayTotalUsdt", runwayTotalUsdt.stripTrailingZeros(),
                "dueUsdt7d", decimal(maturity.get("cumulativeUsdt")).toPlainString(),
                "flow", flow,
                "sources", List.of("D3 liabilities", "D3 maturity-forecast", "D3 net-exposure"));
        return response;
    }

    private Map<String, Object> funnelDashboard(LocalDateTime now, List<BigDecimal> daily) {
        LocalDateTime since = now.minusDays(30);
        List<Map<String, Object>> stages = funnelStagesFromOrders(since);
        List<Map<String, Object>> transitions = funnelTransitions(stages);
        List<Map<String, Object>> channels = funnelChannelsFromOrders(since);
        BigDecimal dailyTarget = daily.isEmpty()
                ? BigDecimal.ZERO
                : daily.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(new BigDecimal(daily.size()), 2, RoundingMode.HALF_UP);
        BigDecimal first = stages.isEmpty() ? BigDecimal.ZERO : decimal(stages.get(0).get("ct"));
        BigDecimal last = stages.isEmpty() ? BigDecimal.ZERO : decimal(stages.get(stages.size() - 1).get("ct"));
        Map<String, Object> bottleneck = transitions.stream()
                .filter(row -> Boolean.TRUE.equals(row.get("bad")))
                .findFirst()
                .orElse(transitions.isEmpty() ? Map.of() : transitions.get(0));
        return section(
                "stages", stages,
                "transitions", transitions,
                "cohort", daily,
                "channels", channels,
                "daily", daily,
                "dailyTarget", dailyTarget,
                "overallConversionPct", pctScale(pct(last, first)),
                "bottleneck", bottleneck,
                "sources", List.of(
                        "nx_deposit_order",
                        "nx_exchange_order",
                        "nx_withdrawal_order",
                        "nx_wallet_ledger"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> rhythmDashboard(Map<String, Object> dualLedger, List<BigDecimal> inflow) {
        List<Map<String, Object>> phaseNodes = rhythmPhaseNodesFromH1(dualLedger);
        List<Map<String, Object>> budget = liabilityBudgetFromDualLedger(dualLedger);
        List<BigDecimal> ratio = coverageRatioSeries(dualLedger);
        BigDecimal healthyRatio = decimal(((Map<String, Object>) dualLedger.getOrDefault("snapshot", Map.of())).get("healthyPct"));
        Map<String, Object> h1Rhythm = (Map<String, Object>) dualLedger.getOrDefault("h1Rhythm", Map.of());
        BigDecimal currentRatio = ratio.isEmpty() ? BigDecimal.ZERO : ratio.get(ratio.size() - 1);
        return section(
                "h1", h1Rhythm,
                "phaseNodes", phaseNodes,
                "inflowWan", inflow,
                "budget", budget,
                "ratio", ratio,
                "healthyRatio", healthyRatio,
                "currentRatio", currentRatio,
                "suggestion", currentRatio.compareTo(healthyRatio) >= 0 ? "维持扩张" : "切入收紧",
                "sources", List.of(
                        "nx_config_item:H1.rhythm.*",
                        "B1 dualLedger",
                        "nx_wallet_ledger"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> riskRadarDashboard(
            Map<String, Object> dualLedger, List<Map<String, Object>> warnings, boolean categorizedRiskFeed,
            LocalDateTime now) {
        Map<String, Object> snapshot = (Map<String, Object>) dualLedger.getOrDefault("snapshot", Map.of());
        List<Map<String, Object>> feed = new ArrayList<>();
        LocalDateTime since = now.minusDays(7);
        List<BigDecimal> pressure = ledgerRepository.riskPressureSeries(since);
        List<Map<String, Object>> rules = ledgerRepository.riskRuleBuckets(since);
        List<Map<String, Object>> decisionSeverity = ledgerRepository.riskSeverityBuckets(since);
        List<Map<String, Object>> volume = ledgerRepository.riskVolumeBuckets(since);
        Map<String, Object> k4 = ledgerRepository.currentK4RiskScoreSnapshot();
        String k4ModelVersion = String.valueOf(k4.getOrDefault("modelVersion", "")).trim();
        Integer k4BandLowMax = k4Threshold(k4.get("bandLowMax"));
        Integer k4BandHighMin = k4Threshold(k4.get("bandHighMin"));
        Integer k4AutoEscalateScore = k4Threshold(k4.get("autoEscalateScore"));
        boolean k4ThresholdsValid = k4BandLowMax != null && k4BandHighMin != null
                && k4AutoEscalateScore != null && k4BandLowMax < k4BandHighMin;
        boolean k4ScoringAvailable = StringUtils.hasText(k4ModelVersion) && k4ThresholdsValid;
        long k4AutoEscalated = decimal(k4.get("autoEscalated")).longValue();
        long k4HighRisk = decimal(k4.get("highRisk")).longValue();
        long feedHighRisk = categorizedRiskFeed ? decimal(k4.get("highBelowAuto")).longValue() : k4HighRisk;
        long k4MediumRisk = decimal(k4.get("mediumRisk")).longValue();
        long k4LowRisk = decimal(k4.get("lowRisk")).longValue();
        long k4FlaggedAccounts = decimal(k4.get("flaggedAccounts")).longValue();
        long k4ActiveOverrides = decimal(k4.get("activeOverrides")).longValue();
        long k4StaleScoreUsers = decimal(k4.get("staleScoreUsers")).longValue();
        List<Map<String, Object>> severity = k4ScoringAvailable ? List.of(
                section("nm", "高风险", "v", k4HighRisk, "c", "var(--danger)", "band", "HIGH"),
                section("nm", "中风险", "v", k4MediumRisk, "c", "var(--warning)", "band", "MEDIUM"),
                section("nm", "低风险", "v", k4LowRisk, "c", "var(--success)")) : List.of();
        BigDecimal pressureTightPct = decimal(snapshot.get("runRiskPct"));
        BigDecimal reserveUsd = decimal(snapshot.get("reserveUsd"));
        BigDecimal withdrawalRequests24h = safe(ledgerRepository.sumWithdrawalRequested24hUsdt());
        BigDecimal bankRunRatio = BankRunThresholdPolicy.ratio(withdrawalRequests24h, reserveUsd).movePointRight(2);
        BigDecimal bankRunDisplayPct = pctScale(pct(withdrawalRequests24h, reserveUsd));
        BankRunThresholdPolicy.Bands bankRunBands = BankRunThresholdPolicy.resolve(configFacade);
        BigDecimal bankRunYellowPct = bankRunBands.yellowPct();
        BigDecimal bankRunRedlinePct = bankRunBands.redlinePct();
        feed.add(dynamicCoverageFeed(snapshot, bankRunDisplayPct, withdrawalRequests24h, reserveUsd, bankRunBands));
        if (!k4ScoringAvailable) {
            feed.add(section(
                    "sev", "p1",
                    "t", "风险评分暂时不可用，异常账户暂不统计",
                    "m", "风险评分规则",
                    "href", "/risk/scoring"));
        } else if (k4AutoEscalated > 0) {
            feed.add(section(
                    "sev", "p0",
                    "t", "自动上报分数线 " + k4AutoEscalateScore + " · " + k4AutoEscalated
                            + " 个账户 · 当前评分规则 " + k4ModelVersion,
                    "m", "按当前评分规则和最新得分统计（含手动改分）",
                    "band", "AUTO_REPORT",
                    "count", k4AutoEscalated,
                    "href", "/risk/scoring"));
        }
        if (k4ScoringAvailable && feedHighRisk > 0 && (categorizedRiskFeed || k4AutoEscalated <= 0)) {
            feed.add(section(
                    "sev", "p1",
                    "t", "高风险 " + feedHighRisk + " 个账户 · 当前评分规则 " + k4ModelVersion,
                    "m", "按手动改分后的最新得分统计",
                    "band", categorizedRiskFeed ? "HIGH_BELOW_AUTO" : "HIGH",
                    "count", feedHighRisk,
                    "href", "/risk/scoring"));
        }
        if (k4ScoringAvailable && k4MediumRisk > 0 && (categorizedRiskFeed || (k4AutoEscalated <= 0 && feedHighRisk <= 0))) {
            feed.add(section(
                    "sev", "p2",
                    "t", "中风险 " + k4MediumRisk + " 个账户 · 当前评分规则 " + k4ModelVersion,
                    "m", "按手动改分后的最新得分统计",
                    "band", "MEDIUM",
                    "count", k4MediumRisk,
                    "href", "/risk/scoring"));
        }
        if (k4ScoringAvailable && k4StaleScoreUsers > 0) {
            feed.add(section(
                    "sev", "p2",
                    "t", k4StaleScoreUsers + " 个账户等待按当前规则重新评分",
                    "m", "旧规则的得分不计入异常账户和风险分布",
                    "band", "STALE",
                    "count", k4StaleScoreUsers,
                    "href", "/risk/scoring"));
        }
        LocalDateTime signalsEndAt = now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        LocalDateTime signalsStartAt = signalsEndAt.minusDays(7);
        String startAt = riskSignalDateTime(signalsStartAt);
        String endAt = riskSignalDateTime(signalsEndAt);
        if (categorizedRiskFeed) {
            for (RiskSignalCategorySummaryFacade.Summary row
                    : riskSignalCategorySummaryFacade.openCategorySummaries(signalsStartAt, signalsEndAt)) {
                feed.add(section(
                        "sev", row.highestLevel().toLowerCase(Locale.ROOT),
                        "t", row.categoryName() + " " + row.count() + " 条待处理",
                        "m", "涉及 " + row.accountCount() + " 个账户",
                        "category", row.category(),
                        "categoryName", row.categoryName(),
                        "count", row.count(),
                        "accountCount", row.accountCount(),
                        "latestAt", riskSignalDateTime(row.latestAt()),
                        "startAt", startAt,
                        "endAt", endAt,
                        "handlingStatus", "open",
                        "href", "/overview/risk-radar"));
            }
        } else {
            RiskTamperSignalFacade.TamperRadarSnapshot tamperRadar = riskTamperSignalFacade.tamperRadarSnapshot(signalsStartAt);
            if (tamperRadar.signalCount() > 0) {
                LocalDateTime tamperLatestAt = LocalDateTime.parse(tamperRadar.latestAt(), DateTimeFormatConfig.DATE_TIME_FORMATTER);
                feed.add(section(
                        "sev", "p1",
                        "t", "篡改拦截 " + tamperRadar.signalCount() + " 起 · 涉及 " + tamperRadar.accountCount() + " 个账户",
                        "m", "篡改防御拦截 · 最近 " + tamperRadar.latestAt(),
                        "signalType", "TAMPER_DETECTED",
                        "count", tamperRadar.signalCount(),
                        "accountCount", tamperRadar.accountCount(),
                        "latestAt", riskSignalDateTime(tamperLatestAt),
                        "startAt", startAt,
                        "endAt", endAt,
                        "href", "/emergency/tamper"));
            }
        }
        List<Map<String, Object>> gates = riskGates();
        long tripped = gates.stream().filter(gate -> Boolean.FALSE.equals(gate.get("on"))).count();
        return section(
                "gates", gates,
                "trippedGateCount", tripped,
                "feed", feed,
                "pressureSeries", pressure,
                "pressureTightPct", pressureTightPct,
                "currentPressurePct", pressure.isEmpty() ? BigDecimal.ZERO : pressure.get(pressure.size() - 1),
                "rules", rules,
                "flaggedAccounts", k4ScoringAvailable ? k4FlaggedAccounts : 0L,
                "severity", severity,
                "decisionSeverity", decisionSeverity,
                "k4ScoringAvailable", k4ScoringAvailable,
                "k4ModelVersion", k4ScoringAvailable ? k4ModelVersion : null,
                "k4BandLowMax", k4ScoringAvailable ? k4BandLowMax : null,
                "k4BandHighMin", k4ScoringAvailable ? k4BandHighMin : null,
                "k4AutoEscalateScore", k4ScoringAvailable ? k4AutoEscalateScore : null,
                "k4AutoEscalatedAccounts", k4ScoringAvailable ? k4AutoEscalated : 0L,
                "k4ActiveOverrides", k4ScoringAvailable ? k4ActiveOverrides : 0L,
                "k4StaleScoreUsers", k4ScoringAvailable ? k4StaleScoreUsers : 0L,
                "volume", volume,
                "bankRunRatio", bankRunRatio,
                "bankRunYellowPct", bankRunYellowPct,
                "bankRunRedlinePct", bankRunRedlinePct,
                "sources", List.of(
                        "nx_emergency_control_setting:killswitch.*",
                        "nx_emergency_control_setting:emergency.killswitch.*",
                        "B1 dualLedger",
                        "nx_config_item:" + BANK_RUN_YELLOW_CONFIG_KEY,
                        "nx_config_item:" + TreasuryEmergencySignalFacadeAdapter.BANK_RUN_REDLINE_CONFIG_KEY,
                        "nx_withdrawal_order",
                        "nx_risk_decision",
                        "nx_admin_risk_score_user:current-model",
                        "nx_admin_risk_score_user:fresh-current-model",
                        "nx_admin_risk_score_model:active-thresholds",
                        "nx_admin_risk_score_override:active",
                        categorizedRiskFeed ? "nx_risk_signal:open-by-category" : "nx_risk_signal:TAMPER_DETECTED"));
    }

    private static String riskSignalDateTime(LocalDateTime time) {
        return time.atZone(StorageTime.ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private List<Map<String, Object>> riskGates() {
        List<Map<String, Object>> gates = new ArrayList<>();
        for (GateSeed seed : B_RISK_GATE_SEEDS) {
            String key = seed.key();
            String configKey = "killswitch." + key;
            String legacyKey = legacyKillSwitchKey(key);
            Optional<String> primary = controlValue(configKey).filter(StringUtils::hasText);
            if ("gift_code".equals(key) && primary.isEmpty()) continue;
            Optional<String> legacy = "gift_code".equals(key) ? Optional.empty() : controlValue(legacyKey).filter(StringUtils::hasText);
            boolean on = KillSwitchState.enabled(primary, legacy);
            boolean configuredPresent = primary.isPresent() || legacy.isPresent();
            String sourceKey = primary.isPresent() ? configKey : legacy.isPresent() ? legacyKey : configKey;
            String state = configuredPresent ? (on ? "on" : "off") : "default_off";
            gates.add(section("nm", seed.name(), "dom", key, "on", on, "state", state, "configKey", sourceKey));
        }
        return gates;
    }

    private String legacyKillSwitchKey(String key) {
        return Set.of("staking", "genesis").contains(key)
                ? "J.killswitch." + key
                : "emergency.killswitch." + key;
    }

    private Optional<String> controlValue(String key) {
        return emergencyRepository.settingValue(key);
    }

    private Map<String, Object> dynamicCoverageFeed(
            Map<String, Object> snapshot,
            BigDecimal bankRun,
            BigDecimal withdrawalRequests24h,
            BigDecimal reserveUsd,
            BankRunThresholdPolicy.Bands bands) {
        BigDecimal coverage = decimal(snapshot.get("coverageRatio"));
        String severity = BankRunThresholdPolicy.reached(withdrawalRequests24h, reserveUsd, bands.redlinePct())
                ? "p0"
                : BankRunThresholdPolicy.reached(withdrawalRequests24h, reserveUsd, bands.yellowPct()) ? "p1" : "p2";
        return section(
                "sev", severity,
                "t", "挤兑比率 " + bankRun.stripTrailingZeros().toPlainString() + "% · 覆盖率 " + coverage.stripTrailingZeros().toPlainString() + "%",
                "m", "资金总账 · 实时",
                "href", "/overview/dual-ledger");
    }

    private List<Map<String, Object>> flowRows(List<BigDecimal> flow) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < flow.size(); i++) {
            rows.add(section("label", "W" + (i + 1), "valueWan", safe(flow.get(i))));
        }
        return rows;
    }

    private List<Map<String, Object>> liquidityRunwayFromLedger(Map<String, Object> snapshot) {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(section("day", "withdraw_queue", "valueWan", wan(decimal(snapshot.get("queueBacklogUsd"))), "source", "nx_withdrawal_order"));
        rows.add(section("day", "liabilities", "valueWan", wan(decimal(snapshot.get("liabilitiesUsd"))), "source", "B1 dualLedger liabilities"));
        rows.add(section("day", "reserve", "valueWan", wan(decimal(snapshot.get("reserveUsd"))), "source", "nx_treasury_reserve_ledger"));
        return rows.stream()
                .filter(row -> decimal(row.get("valueWan")).compareTo(BigDecimal.ZERO) > 0)
                .toList();
    }

    private record ReserveHistory(LocalDateTime now, Map<LocalDateTime, BigDecimal> totals) {
        BigDecimal since(LocalDateTime point) {
            return point.equals(now) ? BigDecimal.ZERO : totals.get(point);
        }
    }

    private ReserveHistory reserveHistory(LocalDateTime now, int days, boolean dashboard) {
        var calendar = BusinessCalendar.legacy();
        LocalDate today = calendar.dateAtStorage(now);
        var starts = new java.util.LinkedHashSet<LocalDateTime>();
        for (int offset = 0; offset < days - 1; offset++) {
            starts.add(calendar.storageStart(today.minusDays(offset)));
        }
        if (dashboard) {
            // Rolling 24-hour windows and business-day starts are different cuts of the same ledger.
            for (int i = 1; i <= 8; i++) starts.add(now.minusDays(i));
            for (int i = 1; i <= 7; i++) starts.add(now.minusHours((long) i * B1_COVERAGE_SERIES_INTERVAL_HOURS));
        }
        return new ReserveHistory(now, ledgerRepository.reserveFlowsSince(List.copyOf(starts), now));
    }

    private List<BigDecimal> netFlowSeries(ReserveHistory flows) {
        LocalDateTime now = flows.now();
        List<BigDecimal> flow = new ArrayList<>();
        for (int i = 7; i >= 0; i--) {
            LocalDateTime start = now.minusDays(i + 1L);
            LocalDateTime end = now.minusDays(i);
            flow.add(wan(flows.since(start).subtract(flows.since(end))));
        }
        return flow;
    }

    private List<Map<String, Object>> monthlyGrowthFlowRows(LocalDateTime start, LocalDateTime end) {
        return ledgerRepository.monthlyGrowthFlowWindows(start, end).stream()
                .map(row -> {
                    BigDecimal newInflow = decimal(row.get("newInflowUsdt"));
                    BigDecimal outflow = decimal(row.get("outflowUsdt"));
                    Map<String, Object> point = section(
                            "label", String.valueOf(row.get("label")),
                            "newInflowWan", wan(newInflow),
                            "outflowWan", wan(outflow),
                            "newInflowUsdt", newInflow.stripTrailingZeros(),
                            "outflowUsdt", outflow.stripTrailingZeros());
                    point.put("ratio", outflow.signum() == 0
                            ? null
                            : newInflow.divide(outflow, 4, RoundingMode.HALF_UP).stripTrailingZeros());
                    return point;
                })
                .toList();
    }

    private Map<String, Object> operationalBudgetView() {
        List<String> missing = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (BudgetSeed seed : B4_OPERATION_BUDGETS) {
            Optional<String> raw = configFacade.activeValue(seed.configKey()).filter(StringUtils::hasText);
            if (raw.isEmpty()) {
                missing.add(seed.configKey());
                continue;
            }
            BigDecimal amount;
            try {
                amount = new BigDecimal(raw.get().trim());
            } catch (RuntimeException ex) {
                missing.add(seed.configKey());
                continue;
            }
            if (amount.signum() < 0) {
                missing.add(seed.configKey());
                continue;
            }
            total = total.add(amount);
            rows.add(section(
                    "key", seed.key(),
                    "label", seed.label(),
                    "amountUsdt", money(amount),
                    "source", "nx_config_item:" + seed.configKey()));
        }
        boolean available = missing.isEmpty() && rows.size() == B4_OPERATION_BUDGETS.size() && total.signum() > 0;
        if (!available) {
            return section(
                    "available", false,
                    "usageAvailable", false,
                    "usageReason", B4_OPERATION_BUDGET_USAGE_UNDEFINED,
                    "reason", total.signum() == 0 && missing.isEmpty()
                            ? "B4_OPERATION_BUDGET_TOTAL_ZERO"
                            : "B4_OPERATION_BUDGET_SOURCE_INCOMPLETE",
                    "missingKeys", missing,
                    "rows", List.of());
        }
        BigDecimal denominator = total;
        rows.forEach(row -> row.put("sharePct", decimal(row.get("amountUsdt"))
                .multiply(BigDecimal.valueOf(100))
                .divide(denominator, 2, RoundingMode.HALF_UP)));
        return section(
                "available", true,
                "usageAvailable", false,
                "usageReason", B4_OPERATION_BUDGET_USAGE_UNDEFINED,
                "totalUsdt", money(total),
                "missingKeys", List.of(),
                "rows", rows);
    }

    private List<Map<String, Object>> funnelStagesFromOrders(LocalDateTime since) {
        List<Map<String, Object>> stages = new ArrayList<>(List.of(
                funnelStage("deposit", "入金", ledgerRepository.countDeposits(since, null), "nx_deposit_order", "var(--brand)"),
                funnelStage("exchange", "兑换", ledgerRepository.countExchanges(since, null), "nx_exchange_order", "var(--cyan)"),
                funnelStage("withdraw", "提现", ledgerRepository.countWithdrawals(since, null), "nx_withdrawal_order", "var(--warning)"),
                funnelStage("ledger", "账本流水", ledgerRepository.countLedgers(since, null), "nx_wallet_ledger", "var(--success)")));
        for (int i = 0; i < stages.size(); i++) {
            Object previousCount = i == 0 ? stages.get(i).get("ct") : stages.get(i - 1).get("ct");
            stages.get(i).put("prevCount", previousCount);
        }
        return stages;
    }

    private Map<String, Object> funnelStage(String key, String name, long count, String source, String color) {
        return section("key", key, "nm", name, "ct", count, "lc", source, "color", color);
    }

    private List<Map<String, Object>> funnelTransitions(List<Map<String, Object>> stages) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i < stages.size(); i++) {
            Map<String, Object> from = stages.get(i - 1);
            Map<String, Object> to = stages.get(i);
            BigDecimal fromCount = decimal(from.get("ct"));
            BigDecimal toCount = decimal(to.get("ct"));
            BigDecimal conversion = pctScale(pct(toCount, fromCount));
            rows.add(section(
                    "from", from.get("key"),
                    "to", to.get("key"),
                    "a", from.get("nm") + "→" + to.get("nm"),
                    "v", conversion + "%",
                    "flow", fromCount.toPlainString() + " → " + toCount.toPlainString(),
                    "bad", fromCount.compareTo(BigDecimal.ZERO) > 0 && conversion.compareTo(new BigDecimal("30")) < 0));
        }
        return rows;
    }

    private List<Map<String, Object>> funnelChannelsFromOrders(LocalDateTime since) {
        return List.of(
                section("nm", "入金订单", "v", ledgerRepository.countDeposits(since, null), "c", "var(--brand)", "source", "nx_deposit_order"),
                section("nm", "兑换订单", "v", ledgerRepository.countExchanges(since, null), "c", "var(--cyan)", "source", "nx_exchange_order"),
                section("nm", "提现订单", "v", ledgerRepository.countWithdrawals(since, null), "c", "var(--warning)", "source", "nx_withdrawal_order"),
                section("nm", "账本流水", "v", ledgerRepository.countLedgers(since, null), "c", "var(--success)", "source", "nx_wallet_ledger"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rhythmPhaseNodesFromH1(Map<String, Object> dualLedger) {
        Map<String, Object> h1Rhythm = (Map<String, Object>) dualLedger.getOrDefault("h1Rhythm", Map.of());
        String currentPhase = String.valueOf(h1Rhythm.getOrDefault("currentPhase", ""));
        if (!StringUtils.hasText(currentPhase)) {
            return List.of();
        }
        return List.of(section(
                "code", currentPhase,
                "name", currentPhase,
                "intensity", decimal(h1Rhythm.get("phaseProgressPct")),
                "source", "H1 growth rhythm facade"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> liabilityBudgetFromDualLedger(Map<String, Object> dualLedger) {
        List<Map<String, Object>> accounts = (List<Map<String, Object>>) dualLedger.getOrDefault("accounts", List.of());
        return accounts.stream()
                .map(account -> section(
                        "nm", account.get("label"),
                        "v", wan(decimal(account.get("amount"))),
                        "source", account.get("source")))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private List<BigDecimal> coverageRatioSeries(Map<String, Object> dualLedger) {
        Map<String, Object> snapshot = (Map<String, Object>) dualLedger.getOrDefault("snapshot", Map.of());
        Object series = snapshot.get("coverageSeries");
        if (series instanceof List<?> list) {
            return list.stream().map(this::decimal).toList();
        }
        BigDecimal coverage = decimal(snapshot.get("coverageRatio"));
        return coverage.compareTo(BigDecimal.ZERO) > 0 ? List.of(coverage) : List.of();
    }

    private BigDecimal wan(BigDecimal value) {
        return money(safe(value)).divide(new BigDecimal("10000"), 2, RoundingMode.HALF_UP);
    }

    private BigDecimal decimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        String text = String.valueOf(value)
                .trim()
                .replace("%", "")
                .replace(",", "")
                .replace("$", "");
        if (!StringUtils.hasText(text)) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(text);
        } catch (RuntimeException ex) {
            return BigDecimal.ZERO;
        }
    }

    private Integer k4Threshold(Object value) {
        if (value == null) return null;
        try {
            int threshold = decimal(value).intValueExact();
            return threshold >= 0 && threshold <= 100 ? threshold : null;
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    private String bAlertAckRequestHash(String normalizedAlertId, String reason, String operator) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(objectMapper.writeValueAsString(section(
                    "alertId", normalizedAlertId,
                    "reason", reason,
                    "operator", operator)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (JsonProcessingException ex) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "B_ALERT_ACK_HASH_FAILED");
        } catch (NoSuchAlgorithmException ex) {
            throw new BizException(500, "SHA256_UNAVAILABLE");
        }
    }

    private String reserveInjectionRequestHash(BigDecimal amount, String voucherNo, String reason, String operator) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(objectMapper.writeValueAsString(section(
                    "amount", amount,
                    "voucherNo", voucherNo,
                    "reason", reason,
                    "operator", operator)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (JsonProcessingException ex) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "B_RESERVE_INJECTION_HASH_FAILED");
        } catch (NoSuchAlgorithmException ex) {
            throw new BizException(500, "SHA256_UNAVAILABLE");
        }
    }

    private String structuredRequestHash(Map<String, Object> payload, String errorCode) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (JsonProcessingException ex) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), errorCode);
        } catch (NoSuchAlgorithmException ex) {
            throw new BizException(500, "SHA256_UNAVAILABLE");
        }
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason)) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private void requireD3Command(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            throw new BizException(400, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int length = StringUtils.hasText(reason) ? reason.trim().length() : 0;
        if (length < 8 || length > 200) {
            throw new BizException(400, OpsErrorCode.REASON_REQUIRED.name());
        }
    }

    private void audit(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.record(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(StringUtils.hasText(operator) ? operator.trim() : null)
                .riskLevel("HIGH")
                .result("SUCCESS")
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
                .riskLevel("HIGH")
                .result("SUCCESS")
                .detail(detail)
                .build());
    }

    private Map<String, Object> liability(String category, String label, BigDecimal amount, String source) {
        return section("category", category, "label", label, "amountUsdt", safe(amount), "source", source);
    }

    private Map<String, Object> waterLevel(BigDecimal reserveTotal) {
        Map<String, Object> config = forecastConfigSnapshot();
        BigDecimal due = forecastTotal(config, 7);
        BigDecimal configuredReserve = categoryEnabled(config, "reserveCategories", "usdt")
                ? safe(reserveTotal)
                : BigDecimal.ZERO;
        BigDecimal dailyAverage = due.divide(BigDecimal.valueOf(7), 6, RoundingMode.HALF_UP);
        BigDecimal coverDays = reserveCoverDays(configuredReserve, dailyAverage);
        String tier;
        String color;
        String action;
        String notification;
        if (coverDays.compareTo(BigDecimal.valueOf(30)) >= 0) {
            tier = "NORMAL"; color = "green"; action = "正常运营，无需处理"; notification = "写入日报";
        } else if (coverDays.compareTo(BigDecimal.valueOf(15)) >= 0) {
            tier = "WATCH"; color = "cyan"; action = "加强监控到期金额和资金缺口"; notification = "在财务日报中标注";
        } else if (coverDays.compareTo(BigDecimal.valueOf(7)) >= 0) {
            tier = "WARNING"; color = "yellow"; action = "建议调整提现规则以收紧提现节奏，并在「提现审核」延后处理大额提现"; notification = "实时告警，值班人员跟进";
        } else {
            tier = "DANGER"; color = "red"; action = "建议评估是否在「紧急停用开关」暂停提现，并上报超级管理员"; notification = "立即上报超级管理员，并在「风险提醒」跟进";
        }
        return section("tier", tier, "color", color, "reserveCoverDays", coverDays,
                "dailyAverageDueUsdt", money(dailyAverage), "dueUsdt7d", due.toPlainString(),
                "coverDaysComputable", dailyAverage.signum() > 0, "suggestedAction", action, "notification", notification,
                "thresholds", List.of(
                        section("tier", "NORMAL", "condition", ">=30d"),
                        section("tier", "WATCH", "condition", "15-30d"),
                        section("tier", "WARNING", "condition", "7-15d"),
                        section("tier", "DANGER", "condition", "<7d")));
    }

    private BigDecimal reserveCoverDays(BigDecimal reserveTotal, BigDecimal dailyAverage) {
        if (dailyAverage == null || dailyAverage.signum() <= 0) {
            return reserveTotal != null && reserveTotal.signum() > 0 ? new BigDecimal("999.00") : BigDecimal.ZERO.setScale(2);
        }
        return safe(reserveTotal).divide(dailyAverage, 2, RoundingMode.HALF_UP);
    }

    private BigDecimal currentReserveWithVietQr() {
        return currentReserveWithVietQr(ledgerRepository);
    }

    private BigDecimal currentReserveWithVietQr(TreasuryCoverageSource source) {
        return safe(source.currentReserveUsd()).add(safe(source.vietQrHeldReserveUsdt()));
    }

    private TreasuryReserveBalance treasuryReserveBalance() {
        return treasuryReserveBalance(ledgerRepository);
    }

    private TreasuryReserveBalance treasuryReserveBalance(TreasuryCoverageSource source) {
        BigDecimal ledgerReserve = currentReserveWithVietQr(source);
        BigDecimal lockedPrincipal = safe(source.sumActiveStakingPrincipalUsdt());
        return new TreasuryReserveBalance(ledgerReserve.subtract(lockedPrincipal), lockedPrincipal);
    }

    private record TreasuryReserveBalance(BigDecimal beforeFloorUsd, BigDecimal lockedStakingPrincipal) {
        private BigDecimal availableUsd() {
            return beforeFloorUsd.max(BigDecimal.ZERO);
        }
    }

    private int d3WindowDays(String window, Set<Integer> allowed) {
        String normalized = StringUtils.hasText(window) ? window.trim().toLowerCase(Locale.ROOT) : "7d";
        int days;
        try {
            days = Integer.parseInt(normalized.endsWith("d") ? normalized.substring(0, normalized.length() - 1) : normalized);
        } catch (RuntimeException ex) {
            throw new BizException(400, "D3_WINDOW_INVALID");
        }
        if (!allowed.contains(days)) {
            throw new BizException(400, "D3_WINDOW_INVALID");
        }
        return days;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> forecastConfigSnapshot() {
        promoteDueForecastConfig();
        return activeForecastConfigSnapshot();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> activeForecastConfigSnapshot() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        Map<String, Boolean> reserves = new LinkedHashMap<>();
        D3_RESERVE_CATEGORIES.forEach(key -> reserves.put(key, true));
        defaults.put("reserveCategories", reserves);
        Map<String, Boolean> liabilities = new LinkedHashMap<>();
        for (String key : D3_LIABILITY_CATEGORIES) {
            liabilities.put(key, true);
        }
        defaults.put("liabilityCategories", liabilities);
        defaults.put("forecastWindow", "7d");
        defaults.put("genesisIncluded", true);
        defaults.put("includeFarLiabilities", false);
        defaults.put("stakingInterestMode", "LINEAR");
        defaults.put("trialStressEnabled", false);
        return configFacade.activeValue(D3_FORECAST_CONFIG_KEY).map(raw -> {
            try {
                Map<String, Object> parsed = objectMapper.readValue(raw, LinkedHashMap.class);
                validateStoredForecastConfig(parsed);
                defaults.putAll(parsed);
            } catch (JsonProcessingException | RuntimeException ignored) {
                // Fail closed to the documented conservative defaults; never coerce an absent liability to zero.
            }
            return defaults;
        }).orElse(defaults);
    }

    private Map<String, Object> forecastConfigCandidateSnapshot() {
        return pendingForecastConfig()
                .<Map<String, Object>>map(pending -> new LinkedHashMap<>(pending.config()))
                .orElseGet(this::activeForecastConfigSnapshot);
    }

    private void promoteDueForecastConfig() {
        String effectiveRaw = configFacade.activeValueForUpdate(D3_FORECAST_CONFIG_PENDING_EFFECTIVE_AT_KEY)
                .filter(StringUtils::hasText)
                .orElse(null);
        if (!StringUtils.hasText(effectiveRaw)) {
            return;
        }
        Instant effectiveAt;
        try {
            effectiveAt = Instant.parse(effectiveRaw);
        } catch (RuntimeException invalid) {
            return;
        }
        if (clock.instant().isBefore(effectiveAt)) {
            return;
        }
        PendingForecastConfig pending = pendingForecastConfig().orElse(null);
        if (pending == null) {
            return;
        }
        long pendingVersion = configVersion(D3_FORECAST_CONFIG_PENDING_VERSION_KEY);
        long activeVersion = configVersion(D3_FORECAST_CONFIG_ACTIVE_VERSION_KEY);
        if (pendingVersion <= 0) {
            pendingVersion = Math.max(configVersion(D3_FORECAST_CONFIG_VERSION_KEY), activeVersion + 1L);
        }
        try {
            String activeJson = objectMapper.writeValueAsString(pending.config());
            configFacade.upsertAdminValue(D3_FORECAST_CONFIG_KEY, activeJson, "JSON", "treasury", "D3 active structured forecast configuration");
            configFacade.upsertAdminValue(D3_FORECAST_CONFIG_ACTIVE_VERSION_KEY, String.valueOf(pendingVersion), "NUMBER", "treasury", "D3 active forecast configuration version");
            configFacade.upsertAdminValue(
                    D3_FORECAST_CONFIG_KEY + ".snapshot." + pendingVersion,
                    objectMapper.writeValueAsString(section(
                            "version", pendingVersion,
                            "effectiveAt", effectiveAt.toString(),
                            "promotedAt", clock.instant().toString(),
                            "config", pending.config())),
                    "JSON", "treasury-history", "D3 immutable effective forecast configuration snapshot");
        } catch (JsonProcessingException ex) {
            throw new BizException(500, "D3_FORECAST_CONFIG_PROMOTION_FAILED");
        }
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_KEY, "", "JSON", "treasury", "D3 pending structured forecast configuration");
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_EFFECTIVE_AT_KEY, "", "STRING", "treasury", "D3 pending forecast configuration UTC effective time");
        configFacade.upsertAdminValue(D3_FORECAST_CONFIG_PENDING_VERSION_KEY, "", "NUMBER", "treasury", "D3 pending forecast configuration version");
    }

    @SuppressWarnings("unchecked")
    private Optional<PendingForecastConfig> pendingForecastConfig() {
        Optional<String> raw = configFacade.activeValue(D3_FORECAST_CONFIG_PENDING_KEY);
        Optional<String> effectiveRaw = configFacade.activeValue(D3_FORECAST_CONFIG_PENDING_EFFECTIVE_AT_KEY);
        if (raw.isEmpty() || effectiveRaw.isEmpty() || !StringUtils.hasText(raw.get()) || !StringUtils.hasText(effectiveRaw.get())) {
            return Optional.empty();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(raw.get(), LinkedHashMap.class);
            Instant effectiveAt = Instant.parse(effectiveRaw.get());
            validateStoredForecastConfig(parsed);
            return Optional.of(new PendingForecastConfig(parsed, effectiveAt));
        } catch (JsonProcessingException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private void validateStoredForecastConfig(Map<String, Object> config) {
        // Legacy 90-day policies remain readable until operators explicitly replace them.
        // Dropping them here would silently reset unrelated stored forecast switches.
        d3WindowDays(String.valueOf(config.get("forecastWindow")), Set.of(7, 30, 90));
        String mode = String.valueOf(config.get("stakingInterestMode")).toUpperCase(Locale.ROOT);
        if (!Set.of("LINEAR", "AT_MATURITY").contains(mode)
                || !(config.get("genesisIncluded") instanceof Boolean)
                || !(config.get("includeFarLiabilities") instanceof Boolean)
                || !(config.get("trialStressEnabled") instanceof Boolean)
                || !(config.get("reserveCategories") instanceof Map<?, ?> reserveCategories)
                || !(config.get("liabilityCategories") instanceof Map<?, ?> liabilityCategories)
                || !reserveCategories.keySet().equals(Set.copyOf(D3_RESERVE_CATEGORIES))
                || !liabilityCategories.keySet().equals(Set.copyOf(D3_LIABILITY_CATEGORIES))
                || reserveCategories.values().stream().anyMatch(value -> !(value instanceof Boolean))
                || liabilityCategories.values().stream().anyMatch(value -> !(value instanceof Boolean))) {
            throw new IllegalArgumentException("D3_FORECAST_CONFIG_INVALID");
        }
    }

    private record PendingForecastConfig(Map<String, Object> config, Instant effectiveAt) {}

    private long configVersion(String key) {
        return configFacade.activeValue(key).map(this::parseConfigVersion).orElse(0L);
    }

    private long parseConfigVersion(String value) {
        try {
            return Long.parseLong(value == null ? "0" : value.trim());
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private Map<String, Object> validateForecastConfig(TreasuryForecastConfigRequest request, Map<String, Object> before) {
        if (request == null) {
            throw new BizException(400, "D3_FORECAST_CONFIG_REQUIRED");
        }
        String window = StringUtils.hasText(request.forecastWindow()) ? request.forecastWindow().trim().toLowerCase(Locale.ROOT) : String.valueOf(before.get("forecastWindow"));
        d3WindowDays(window, Set.of(7, 30));
        String mode = StringUtils.hasText(request.stakingInterestMode()) ? request.stakingInterestMode().trim().toUpperCase(Locale.ROOT) : String.valueOf(before.get("stakingInterestMode"));
        if (!Set.of("LINEAR", "AT_MATURITY").contains(mode)) {
            throw new BizException(400, "D3_STAKING_INTEREST_MODE_INVALID");
        }
        Map<String, Object> after = new LinkedHashMap<>(before);
        if (request.reserveCategories() != null) after.put("reserveCategories",
                validatedCategorySwitches(request.reserveCategories(), D3_RESERVE_CATEGORIES, "D3_RESERVE_CATEGORIES_INVALID"));
        if (request.liabilityCategories() != null) after.put("liabilityCategories",
                validatedCategorySwitches(request.liabilityCategories(), D3_LIABILITY_CATEGORIES, "D3_LIABILITY_CATEGORIES_INVALID"));
        after.put("forecastWindow", window);
        after.put("genesisIncluded", request.genesisIncluded() == null ? before.get("genesisIncluded") : request.genesisIncluded());
        after.put("includeFarLiabilities", request.includeFarLiabilities() == null ? before.get("includeFarLiabilities") : request.includeFarLiabilities());
        after.put("stakingInterestMode", mode);
        after.put("trialStressEnabled", request.trialStressEnabled() == null ? before.get("trialStressEnabled") : request.trialStressEnabled());
        return after;
    }

    private Map<String, Boolean> validatedCategorySwitches(
            Map<String, Boolean> values, List<String> requiredKeys, String errorCode) {
        if (!values.keySet().equals(Set.copyOf(requiredKeys))
                || values.values().stream().anyMatch(java.util.Objects::isNull)) {
            throw new BizException(400, errorCode);
        }
        Map<String, Boolean> ordered = new LinkedHashMap<>();
        requiredKeys.forEach(key -> ordered.put(key, values.get(key)));
        return ordered;
    }

    private Map<String, Object> forecastDeltaPreview(Map<String, Object> before, Map<String, Object> after) {
        BigDecimal genesisDaily = safe(ledgerRepository.genesisDailyLiabilityUsd());
        boolean beforeGenesis = Boolean.TRUE.equals(before.get("genesisIncluded"))
                && categoryEnabled(before, "liabilityCategories", "genesis_daily_emission");
        boolean afterGenesis = Boolean.TRUE.equals(after.get("genesisIncluded"))
                && categoryEnabled(after, "liabilityCategories", "genesis_daily_emission");
        BigDecimal beforeDaily = beforeGenesis ? genesisDaily : BigDecimal.ZERO;
        BigDecimal afterDaily = afterGenesis ? genesisDaily : BigDecimal.ZERO;
        BigDecimal before7d = forecastTotal(before, 7);
        BigDecimal after7d = forecastTotal(after, 7);
        BigDecimal before30d = forecastTotal(before, 30);
        BigDecimal after30d = forecastTotal(after, 30);
        ConfiguredTreasurySnapshot beforeTreasury = configuredTreasurySnapshot(before);
        ConfiguredTreasurySnapshot afterTreasury = configuredTreasurySnapshot(after);
        BigDecimal beforeCoverage = beforeTreasury.valuationReliable() && beforeTreasury.liabilitiesUsdt().signum() > 0
                ? pct(beforeTreasury.reserveUsdt(), beforeTreasury.liabilitiesUsdt()) : null;
        BigDecimal afterCoverage = afterTreasury.valuationReliable() && afterTreasury.liabilitiesUsdt().signum() > 0
                ? pct(afterTreasury.reserveUsdt(), afterTreasury.liabilitiesUsdt()) : null;
        Map<String, Object> preview = section("beforeDailyGenesisUsdt", money(beforeDaily), "afterDailyGenesisUsdt", money(afterDaily),
                "dailyDeltaUsdt", money(afterDaily.subtract(beforeDaily)),
                "before7dUsdt", money(before7d), "after7dUsdt", money(after7d),
                "delta7dUsdt", money(after7d.subtract(before7d)),
                "before30dUsdt", money(before30d), "after30dUsdt", money(after30d),
                "delta30dUsdt", money(after30d.subtract(before30d)),
                "beforeReserveUsdt", beforeTreasury.reserveUsdt(), "afterReserveUsdt", afterTreasury.reserveUsdt(),
                "reserveDeltaUsdt", money(afterTreasury.reserveUsdt().subtract(beforeTreasury.reserveUsdt())),
                "beforeLiabilitiesUsdt", beforeTreasury.liabilitiesUsdt(), "afterLiabilitiesUsdt", afterTreasury.liabilitiesUsdt(),
                "liabilitiesDeltaUsdt", money(afterTreasury.liabilitiesUsdt().subtract(beforeTreasury.liabilitiesUsdt())),
                "beforeNetExposureUsdt", money(beforeTreasury.reserveUsdt().subtract(beforeTreasury.liabilitiesUsdt())),
                "afterNetExposureUsdt", money(afterTreasury.reserveUsdt().subtract(afterTreasury.liabilitiesUsdt())),
                "netExposureDeltaUsdt", money(afterTreasury.reserveUsdt().subtract(afterTreasury.liabilitiesUsdt())
                        .subtract(beforeTreasury.reserveUsdt().subtract(beforeTreasury.liabilitiesUsdt()))),
                "beforeCoverageStatus", beforeTreasury.coverageStatus(), "afterCoverageStatus", afterTreasury.coverageStatus(),
                "coverageScope", "CONFIGURED_FULL_LIABILITIES",
                "coverageFormula", "configuredReserveUsdt / configuredLiabilitiesUsdt * 100",
                "coverageNote", "配置口径使用当前九类应付款按科目、创世和远期开关筛选；不含试用压力层，不是7/30天到期额；不改变B1全应付款安全覆盖率",
                "removedLiabilityCategories", D3_LIABILITY_CATEGORIES.stream()
                        .filter(category -> configuredLiabilityIncluded(before, category) && !configuredLiabilityIncluded(after, category)).toList(),
                "reserveCategoryChanges", changedCategoryCount(before, after, "reserveCategories"),
                "liabilityCategoryChanges", changedCategoryCount(before, after, "liabilityCategories"),
                "note", "科目开关从下一个结算日（UTC 00:00）开始生效，不影响历史数据");
        // section() omits nulls; these fields are explicitly nullable in the preview contract.
        preview.put("beforeCoveragePct", beforeCoverage);
        preview.put("afterCoveragePct", afterCoverage);
        preview.put("coverageDeltaPct", beforeCoverage == null || afterCoverage == null ? null : afterCoverage.subtract(beforeCoverage));
        return preview;
    }

    private BigDecimal forecastTotal(Map<String, Object> config, int days) {
        LocalDateTime startAt = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().today(clock));
        LocalDateTime endAt = startAt.plusDays(days);
        boolean withdrawalIncluded = categoryEnabled(config, "liabilityCategories", "withdrawal_queue");
        boolean interestIncluded = categoryEnabled(config, "liabilityCategories", "staking_interest");
        BigDecimal due = ledgerRepository.maturityBuckets(
                        startAt, endAt, d3WithdrawCooldownDays(), String.valueOf(config.get("stakingInterestMode")))
                .stream()
                .map(row -> (withdrawalIncluded ? decimal(row.get("withdrawUsd")) : BigDecimal.ZERO)
                        .add(interestIncluded ? decimal(row.get("interestUsd")) : BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (Boolean.TRUE.equals(config.get("genesisIncluded"))
                && categoryEnabled(config, "liabilityCategories", "genesis_daily_emission")) {
            due = due.add(safe(ledgerRepository.genesisDailyLiabilityUsd()).multiply(BigDecimal.valueOf(days)));
        }
        if (Boolean.TRUE.equals(config.get("trialStressEnabled"))) {
            due = due.add(ledgerRepository.trialStressBuckets(startAt, endAt).stream()
                    .map(row -> decimal(row.get("amountUsdt")))
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        return money(due);
    }

    private BigDecimal configuredReserveTotal(Map<String, Object> config) {
        // Same D3 balance as reserve(); otherLiquid is canonically zero. Do not enter waterLevel/promotion.
        return money(categoryEnabled(config, "reserveCategories", "usdt")
                ? treasuryReserveBalance().availableUsd() : BigDecimal.ZERO);
    }

    private ConfiguredTreasurySnapshot configuredTreasurySnapshot(Map<String, Object> config) {
        BigDecimal nexRate = ledgerRepository.latestNexUsdtPrice().map(this::safe).orElse(BigDecimal.ZERO);
        BigDecimal nexUnits = nexLiabilityUnits();
        var commissionCoverage = new CommissionCoverageAmounts(
                ledgerRepository.sumUsdtAvailable(), ledgerRepository.sumPendingCommissionUsdt());
        BigDecimal liabilities = liabilityRows(nexRate, nexUnits, commissionCoverage).stream()
                .filter(row -> configuredLiabilityIncluded(config, String.valueOf(row.get("category"))))
                .map(row -> money((BigDecimal) row.get("amountUsdt")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean valuationReliable = !configuredLiabilityIncluded(config, "nex_v2_future")
                || uvtValuationReliable(nexUnits, nexRate);
        return new ConfiguredTreasurySnapshot(configuredReserveTotal(config), money(liabilities), valuationReliable);
    }

    private boolean configuredLiabilityIncluded(Map<String, Object> config, String category) {
        return categoryEnabled(config, "liabilityCategories", category)
                && (Boolean.TRUE.equals(config.get("genesisIncluded")) || !"genesis_daily_emission".equals(category))
                && (Boolean.TRUE.equals(config.get("includeFarLiabilities")) || !"nex_v2_future".equals(category));
    }

    private record ConfiguredTreasurySnapshot(BigDecimal reserveUsdt, BigDecimal liabilitiesUsdt, boolean valuationReliable) {
        String coverageStatus() {
            return !valuationReliable ? "VALUATION_UNAVAILABLE" : liabilitiesUsdt.signum() <= 0 ? "NO_LIABILITIES" : "AVAILABLE";
        }
    }

    private int d3WithdrawCooldownDays() {
        String raw = configFacade.activeValue(D3_WITHDRAW_COOLDOWN_DAYS_KEY)
                .filter(StringUtils::hasText)
                .or(() -> configFacade.activeValue(D3_WITHDRAW_COOLDOWN_DAYS_LEGACY_KEY).filter(StringUtils::hasText))
                .orElse("30");
        try {
            int value = new BigDecimal(raw.trim()).setScale(0, RoundingMode.UNNECESSARY).intValueExact();
            return Math.max(1, Math.min(value, 365));
        } catch (RuntimeException ignored) {
            return 30;
        }
    }

    @SuppressWarnings("unchecked")
    private boolean categoryEnabled(Map<String, Object> config, String group, String category) {
        Object value = config.get(group);
        if (!(value instanceof Map<?, ?> categories)) {
            return true;
        }
        Object enabled = categories.get(category);
        return enabled == null || Boolean.TRUE.equals(enabled);
    }

    private int changedCategoryCount(Map<String, Object> before, Map<String, Object> after, String group) {
        Object beforeValue = before.get(group);
        Object afterValue = after.get(group);
        if (!(beforeValue instanceof Map<?, ?> beforeMap) || !(afterValue instanceof Map<?, ?> afterMap)) {
            return 0;
        }
        Set<Object> keys = new java.util.HashSet<>(beforeMap.keySet());
        keys.addAll(afterMap.keySet());
        return (int) keys.stream().filter(key -> !java.util.Objects.equals(beforeMap.get(key), afterMap.get(key))).count();
    }

    private String maskBillReference(TreasuryLedgerBillView row) {
        if (row.bizNo() == null) return null;
        String userId = row.userId() == null ? null : row.userId().toString();
        String userNo = trimToNull(row.userNo());
        String masked = maskUserNo(userNo);
        String[] segments = row.bizNo().split(":", -1);
        // Account tokens are separate from dates, course IDs and other reference metadata.
        for (int index = 0; index < segments.length; index++) {
            segments[index] = isBillReferenceAccount(segments[index], userId, userNo)
                    ? masked
                    : maskBinarySettlementAccount(segments[index], userId, userNo, masked);
        }
        return String.join(":", segments);
    }

    /**
     * Only the two binary settlement ids carry the account between dashes:
     * F3-BINARY-{account}-{yyyyMMdd} and BINARY-{account}-{yyyyMMdd}. Nothing else is touched, so an
     * event id, an order number or a date that happens to equal the account stays as the business wrote it.
     */
    private String maskBinarySettlementAccount(String segment, String userId, String userNo, String masked) {
        int accountIndex = segment.startsWith("F3-BINARY-") ? 2 : segment.startsWith("BINARY-") ? 1 : -1;
        if (accountIndex < 0) return segment;
        String[] parts = segment.split("-", -1);
        if (parts.length <= accountIndex || !isBillReferenceAccount(parts[accountIndex], userId, userNo)) {
            return segment;
        }
        parts[accountIndex] = masked;
        return String.join("-", parts);
    }

    /** Matches this row's own account only, so amounts, dates and event ids in a reference stay readable. */
    private boolean isBillReferenceAccount(String token, String userId, String userNo) {
        return token != null && !token.isEmpty() && (token.equals(userId) || token.equals(userNo));
    }

    private String csvCell(Object value) {
        String normalized = value == null ? "" : String.valueOf(value).replace("\r", " ").replace("\n", " ");
        String stripped = normalized.stripLeading();
        if (!stripped.isEmpty() && "=+-@".indexOf(stripped.charAt(0)) >= 0) normalized = "'" + normalized;
        return "\"" + normalized.replace("\"", "\"\"") + "\"";
    }

    private void ensureD3FallbackSeedData() {
    }

    private void ensureD4FallbackSeedData() {
        // D4 ledger bills are business records. Empty tables must remain empty until real posting flows create rows.
    }

    private boolean treasuryLiabilitiesPresent() {
        return safe(ledgerRepository.sumUsdtAvailable()).compareTo(BigDecimal.ZERO) > 0
                || safe(ledgerRepository.sumPendingWithdraw()).compareTo(BigDecimal.ZERO) > 0
                || safe(ledgerRepository.sumNexAvailable()).compareTo(BigDecimal.ZERO) > 0
                || safe(ledgerRepository.sumActiveWithdrawalQueueUsdt()).compareTo(BigDecimal.ZERO) > 0
                || ledgerRepository.countActiveWithdrawalQueue() > 0
                || safe(ledgerRepository.sumPendingCommissionUsdt()).compareTo(BigDecimal.ZERO) > 0
                || ledgerRepository.countLedgerBills(null, null, null) > 0;
    }

    private void ensureD3ConfigDefaults() {
        seedConfigIfAbsent(REDLINE_CONFIG_KEY, safe(dualLedgerProperties.getRedlinePct()).toPlainString(), "NUMBER", "wallet", "D3 coverage redline");
        seedConfigIfAbsent(HEALTHY_CONFIG_KEY, safe(dualLedgerProperties.getHealthyPct()).toPlainString(), "NUMBER", "wallet", "D3 healthy coverage");
        seedConfigIfAbsent(RUN_RISK_CONFIG_KEY, safe(dualLedgerProperties.getRunRiskPct()).toPlainString(), "NUMBER", "wallet", "D3 run risk threshold");
        seedConfigIfAbsent(SCOPE_CONFIG_KEY, "all active liabilities", "STRING", "wallet", "D3 dual-ledger scope");
    }

    private void seedConfigIfAbsent(String key, String value, String type, String group, String remark) {
        // Intentionally empty: read paths must not seed treasury configuration.
    }

    private int normalizeDays(int days) {
        if (days < 1) {
            return DEFAULT_DAYS;
        }
        return Math.min(days, MAX_DAYS);
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String normalizeLedgerType(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "all".equalsIgnoreCase(normalized)) {
            return null;
        }
        String canonical = switch (normalized.trim().toLowerCase(Locale.ROOT)) {
            case "swap", "exchange", "convert" -> "swap";
            case "topup", "deposit", "card_topup", "recharge" -> "topup";
            case "withdraw", "withdrawal", "payout" -> "withdraw";
            case "earning", "earnings", "adjustment", "reward" -> "earning";
            case "commission", "team_commission" -> "commission";
            case "refund", "chargeback", "chargeback_recovery", "reversal" -> "refund";
            case "bonus", "trial_bonus" -> "bonus";
            case "purchase" -> "purchase";
            default -> null;
        };
        if (canonical == null || !D4_BILL_TYPES.contains(canonical)) {
            throw new BizException(400, "D4_BILL_TYPE_INVALID");
        }
        return canonical;
    }

    private String normalizeD4Status(String value) {
        String normalized = trimToNull(value);
        if (normalized == null || "all".equalsIgnoreCase(normalized)) return null;
        String status = normalized.toUpperCase(Locale.ROOT);
        if (!status.matches("[A-Z][A-Z0-9_]{1,31}")) {
            throw new BizException(400, "D4_BILL_STATUS_INVALID");
        }
        return status;
    }

    private LocalDateTime parseD4Time(String value, boolean upperExclusive) {
        String normalized = trimToNull(value);
        if (normalized == null) return null;
        try {
            if (normalized.length() == 10) {
                LocalDate day = LocalDate.parse(normalized);
                return ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(upperExclusive ? day.plusDays(1) : day);
            }
            return LocalDateTime.parse(normalized);
        } catch (DateTimeParseException ex) {
            throw new BizException(400, "D4_TIME_INVALID");
        }
    }

    private void requireD4TimeRange(LocalDateTime from, LocalDateTime to) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BizException(400, "D4_TIME_RANGE_INVALID");
        }
    }

    private String maskUserNo(String value) {
        String normalized = trimToNull(value);
        if (normalized == null) return "**";
        if (normalized.length() <= 2) return "**";
        return normalized.substring(0, 1) + "*".repeat(Math.max(2, normalized.length() - 3))
                + normalized.substring(normalized.length() - 2);
    }

    private boolean isCreditDirection(String direction) {
        return "IN".equalsIgnoreCase(direction) || "CREDIT".equalsIgnoreCase(direction);
    }

    private String formatUserNo(Long userId) {
        return "U%08d".formatted(userId == null ? 0 : userId);
    }

    private BigDecimal threshold(BigDecimal value, String fieldName, BigDecimal min, BigDecimal max) {
        BigDecimal normalized = safe(value).setScale(1, RoundingMode.HALF_UP);
        if (normalized.compareTo(min) <= 0 || normalized.compareTo(max) > 0) {
            throw new IllegalArgumentException(fieldName + " is out of range");
        }
        return normalized;
    }

    private BigDecimal bankRunThreshold(String value, String fieldName, BigDecimal min, BigDecimal max) {
        try {
            BigDecimal normalized = new BigDecimal(value.trim()).setScale(1, RoundingMode.HALF_UP);
            if (normalized.compareTo(min) < 0 || normalized.compareTo(max) > 0) {
                throw new NumberFormatException("out of range");
            }
            return normalized;
        } catch (RuntimeException ex) {
            throw new BizException(
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "BANKRUN_" + fieldName.toUpperCase(Locale.ROOT) + "_OUT_OF_RANGE");
        }
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private BigDecimal configDecimal(String key, BigDecimal fallback) {
        return configFacade.activeValue(key)
                .map(value -> parseDecimal(value, fallback))
                .orElse(BigDecimal.ZERO);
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

    private String requiredConfigValue(String key) {
        return configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .orElseThrow(() -> new IllegalStateException("CONFIG_NOT_FOUND:" + key));
    }

    private BigDecimal safetyThresholdDecimal(String key, BigDecimal fallback) {
        return configFacade.activeValue(key)
                .map(value -> parseDecimalWithFallback(value, fallback))
                .orElseGet(() -> safe(fallback));
    }

    private String configValue(String key, String fallback) {
        return configFacade.activeValue(key)
                .filter(StringUtils::hasText)
                .orElse(fallback);
    }

    private BigDecimal parseDecimal(String value, BigDecimal fallback) {
        try {
            return new BigDecimal(value.trim());
        } catch (RuntimeException ex) {
            return BigDecimal.ZERO;
        }
    }

    private BigDecimal parseDecimalWithFallback(String value, BigDecimal fallback) {
        if (value == null) return safe(fallback);
        try {
            return new BigDecimal(value.trim());
        } catch (RuntimeException ex) {
            return safe(fallback);
        }
    }

    private List<Map<String, Object>> coverageSeriesPoints(ReserveHistory flows, BigDecimal reserveUsd, BigDecimal liabilitiesUsd) {
        List<Map<String, Object>> series = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            LocalDateTime point = flows.now().minusHours((7L - i) * B1_COVERAGE_SERIES_INTERVAL_HOURS);
            BigDecimal flowAfterPoint = flows.since(point);
            BigDecimal historicalReserve = reserveUsd.subtract(flowAfterPoint).max(BigDecimal.ZERO);
            series.add(section("at", point, "coverageRatio", pctScale(pct(historicalReserve, liabilitiesUsd)),
                    "backcast", i < 7));
        }
        return series;
    }

    private List<Map<String, Object>> maturity7d(Map<String, Object> maturity) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> daily = (List<Map<String, Object>>) maturity.get("daily");
        return daily.stream()
                .map(row -> section(
                        "day", String.valueOf(row.get("date")),
                        "withdrawUsd", money(decimal(row.get("withdrawDueUsdt"))),
                        "interestUsd", money(decimal(row.get("interestDueUsdt"))),
                        "genesisUsd", money(decimal(row.get("genesisDividendUsdt"))),
                        "trialStressUsd", money(decimal(row.get("trialShadowStressUsdt")))))
                .toList();
    }

    private Map<String, Object> account(String key, String label, BigDecimal amount, String source) {
        return section("key", key, "label", label, "amount", safe(amount), "source", source);
    }

    private Map<String, Object> scaleAccount(Map<String, Object> account) {
        Map<String, Object> scaled = new LinkedHashMap<>(account);
        scaled.put("amount", money((BigDecimal) account.get("amount")));
        return scaled;
    }

    private BigDecimal money(BigDecimal value) {
        return safe(value).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal safe(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private Map<String, Object> section(Object... pairs) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value != null) {
                detail.put(String.valueOf(pairs[i]), value);
            }
        }
        return detail;
    }

    private record GateSeed(String key, String name) {
    }

    private record BudgetSeed(String key, String label, String configKey) {
    }
}
