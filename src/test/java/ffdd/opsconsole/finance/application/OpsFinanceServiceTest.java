package ffdd.opsconsole.finance.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.content.facade.RiskDisclosureGateFacade;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.finance.domain.DepositAggregateView;
import ffdd.opsconsole.finance.domain.DepositBinRiskView;
import ffdd.opsconsole.finance.domain.DepositChargebackView;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.domain.DepositOpsRepository;
import ffdd.opsconsole.finance.domain.TopupChargebackRecoveryCommand;
import ffdd.opsconsole.finance.domain.TopupChargebackRecoveryResult;
import ffdd.opsconsole.finance.domain.WithdrawalOrderRepository;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.dto.TopupCommandRequest;
import ffdd.opsconsole.finance.dto.WithdrawalParamUpdateRequest;
import ffdd.opsconsole.finance.dto.WithdrawalLimitsUpdateRequest;
import ffdd.opsconsole.finance.dto.WithdrawalQueryRequest;
import ffdd.opsconsole.finance.dto.WithdrawalReviewRequest;
import ffdd.opsconsole.finance.dto.WithdrawalConfirmationRequest;
import ffdd.opsconsole.finance.dto.WithdrawalBatchReviewRequest;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalRiskFacts;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.risk.domain.RiskOpsRepository;
import ffdd.opsconsole.risk.domain.RiskRuleView;
import ffdd.opsconsole.risk.facade.WithdrawalRiskDecision;
import ffdd.opsconsole.risk.facade.WithdrawalRiskRuleFacade;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OpsFinanceServiceTest {
    private final FakePlatformConfigFacade configFacade = new FakePlatformConfigFacade();
    private final GrowthRhythmFacade growthRhythmFacade = mock(GrowthRhythmFacade.class);
    private final FakeEmergencyControlRepository emergencyRepository = new FakeEmergencyControlRepository();
    private final FakeTreasuryCoverageFacade coverageFacade = new FakeTreasuryCoverageFacade();
    private final FakeWithdrawalOrderRepository withdrawalRepository = new FakeWithdrawalOrderRepository();
    private final FakeDepositOpsRepository depositOpsRepository = new FakeDepositOpsRepository();
    private final RiskOpsRepository riskOpsRepository = mock(RiskOpsRepository.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final AdminIdempotencyService idempotencyService = mock(AdminIdempotencyService.class);
    private final ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper =
            mock(ffdd.opsconsole.platform.mapper.AuditObjectLockMapper.class);
    private final RiskDisclosureGateFacade disclosureGateFacade = mock(RiskDisclosureGateFacade.class);
    private final TreasuryLedgerRepository treasuryLedgerRepository = mock(TreasuryLedgerRepository.class);
    private final WithdrawalPayoutFinalizer withdrawalPayoutFinalizer = mock(WithdrawalPayoutFinalizer.class);
    private final SupportWithdrawalFundSourceService withdrawalFunds = mock(SupportWithdrawalFundSourceService.class);
    private final EventOutboxService eventOutboxService = mock(EventOutboxService.class);
    private final AdminOperatorRoleResolver operatorRoleResolver = mock(AdminOperatorRoleResolver.class);
    private final AppWithdrawalMapper appWithdrawalMapper = mock(AppWithdrawalMapper.class);
    private final WithdrawalRiskRuleFacade withdrawalRiskRuleFacade = mock(WithdrawalRiskRuleFacade.class);
    private final ffdd.opsconsole.finance.mapper.BankWithdrawalMapper bankWithdrawalMapper =
            mock(ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.class);
    private final WithdrawalRiskTimePolicy riskTimePolicy = mock(WithdrawalRiskTimePolicy.class);
    private final OpsFinanceService service =
            new OpsFinanceService(
                    configFacade,
                    growthRhythmFacade,
                    emergencyRepository,
                    coverageFacade,
                    withdrawalRepository,
                    depositOpsRepository,
                    mock(ffdd.opsconsole.finance.mapper.D1BankOrderMapper.class),
                    riskOpsRepository,
                    auditLogService,
                    idempotencyService,
                    ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy.enabledForDirectConstruction(),
                    lockMapper,
                    disclosureGateFacade,
                    treasuryLedgerRepository,
                    withdrawalPayoutFinalizer, withdrawalFunds,
                    eventOutboxService,
                    operatorRoleResolver,
                    appWithdrawalMapper,
                    withdrawalRiskRuleFacade,
                    bankWithdrawalMapper, Clock.systemDefaultZone(), riskTimePolicy, mock(ffdd.opsconsole.finance.cregis.CregisDepositPolicyService.class), mock(WithdrawalNetworkPolicy.class));

    @BeforeEach
    void setUpRiskDefaults() {
        when(withdrawalFunds.hasCashReservation(anyString(), org.mockito.ArgumentMatchers.anyLong(), any(), any())).thenReturn(true);
        when(appWithdrawalMapper.businessDayOrdinal(org.mockito.ArgumentMatchers.anyLong(), anyString()))
                .thenAnswer(invocation -> withdrawalRepository.order == null ? 1 : withdrawalRepository.order.withdrawalCount24h());
        when(riskTimePolicy.enabled()).thenReturn(true);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        when(riskOpsRepository.withdrawRules()).thenReturn(List.of());
        when(lockMapper.countActiveByTarget(anyString(), anyString(), anyString())).thenReturn(0);
        when(disclosureGateFacade.checkUserGate(org.mockito.ArgumentMatchers.anyLong(), anyString(), anyString()))
                .thenReturn(ApiResult.ok(null));
        when(operatorRoleResolver.resolveCode()).thenReturn(null);
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(currentRiskFacts(40));
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new WithdrawalRiskDecision("pass", null, null, List.of()));
        when(growthRhythmFacade.snapshot()).thenReturn(new GrowthRhythmSnapshot(
                12, 7, "P3", 58,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                new BigDecimal("20"), 30, new BigDecimal("5000"), BigDecimal.ONE,
                false, List.of("H1"), true, List.of()));
        when(idempotencyService.execute(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(4)).get());
        emergencyRepository.settings.put("killswitch.withdraw", "enabled");
    }

    private OpsFinanceService service(OpsReadTimeSeedPolicy seedPolicy) {
        return service(seedPolicy, Clock.systemDefaultZone());
    }

    private OpsFinanceService service(OpsReadTimeSeedPolicy seedPolicy, Clock clock) {
        return new OpsFinanceService(
                configFacade,
                growthRhythmFacade,
                emergencyRepository,
                coverageFacade,
                withdrawalRepository,
                depositOpsRepository,
                mock(ffdd.opsconsole.finance.mapper.D1BankOrderMapper.class),
                riskOpsRepository,
                auditLogService,
                idempotencyService,
                seedPolicy,
                lockMapper,
                disclosureGateFacade,
                treasuryLedgerRepository,
                withdrawalPayoutFinalizer, withdrawalFunds,
                eventOutboxService,
                operatorRoleResolver,
                appWithdrawalMapper,
                withdrawalRiskRuleFacade,
                bankWithdrawalMapper, clock, riskTimePolicy, mock(ffdd.opsconsole.finance.cregis.CregisDepositPolicyService.class), mock(WithdrawalNetworkPolicy.class));
    }

    @Test
    void withdrawalParamsIncludeCoverageAndConfigValues() {
        configFacade.values.put("withdrawal.daily_count_limit", "2");
        configFacade.values.put("withdrawal.max_balance_pct", "0.75");
        configFacade.values.put("withdrawal.nex_fee_offset_rate", "0.55");
        configFacade.values.put("H1.rhythm.totalMonths", "12");
        configFacade.values.put("H1.rhythm.currentMonth", "11");
        configFacade.values.put("H1.rhythm.phaseProgressPct", "92");
        configFacade.values.put("growth.phase.current", "P6");
        configFacade.values.put("growth.phase.month.11.withdrawPenaltyFeeRate", "0.275");
        configFacade.values.put("growth.phase.month.11.withdrawCooldownDays", "14");
        when(growthRhythmFacade.snapshot()).thenReturn(new GrowthRhythmSnapshot(
                12, 11, "P6", 92,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                new BigDecimal("27.5"), 14, new BigDecimal("2000"), BigDecimal.ONE,
                true, List.of("H1"), true, List.of()));
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("110.00"), new BigDecimal("85.00"));

        ApiResult<Map<String, Object>> result = service.withdrawalParams();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData())
                .containsEntry("dailyLimitCount", 2)
                .containsEntry("maxBalanceRatio", new BigDecimal("0.75"))
                .containsEntry("nexFeeOffsetRate", new BigDecimal("0.55"))
                .containsEntry("coverageRatio", new BigDecimal("110.00"))
                .containsEntry("redlinePct", new BigDecimal("85.00"));
        assertThat(result.getData().get("h1Rhythm"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("currentMonth", 11)
                .containsEntry("currentPhase", "P6");
        assertThat(result.getData().get("h1WithdrawRules"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("sourceDomain", "H1")
                .containsEntry("penaltyFeeRate", new BigDecimal("27.5"))
                .containsEntry("cooldownDays", 14);
    }

    @Test
    void withdrawalParamsSeedsDefaultsIntoConfigWhenMissing() {
        configFacade.values.clear();
        ApiResult<Map<String, Object>> result = service.withdrawalParams();

        assertThat(result.getCode()).isZero();
        assertThat(configFacade.values).isEmpty();
        assertThat(result.getData())
                .containsEntry("dailyLimitCount", 0)
                .containsEntry("maxBalanceRatio", BigDecimal.ZERO);
    }

    @Test
    void withdrawalParamsCorrectsStaleWalletMirrorsFromCanonicalKeys() {
        configFacade.values.put("withdrawal.min_usdt", "30");
        configFacade.values.put("withdrawal.trc20.enabled", "false");
        configFacade.values.put("withdrawal.erc20.enabled", "true");
        configFacade.values.put("wallet.withdrawal.min_usdt", "10");
        configFacade.values.put("wallet.withdrawal.trc20.enabled", "true");
        configFacade.values.put("wallet.withdrawal.erc20.enabled", "false");

        ApiResult<Map<String, Object>> result = service.withdrawalParams();

        assertThat(result.getCode()).isZero();
        assertThat(configFacade.values)
                .containsEntry("wallet.withdrawal.min_usdt", "10")
                .containsEntry("wallet.withdrawal.trc20.enabled", "true")
                .containsEntry("wallet.withdrawal.erc20.enabled", "false");
    }

    @Test
    void looseningWithdrawalParamBelowB1CoverageRedlineReturns422() {
        configFacade.values.put("withdrawal.daily_count_limit", "1");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80.00"), new BigDecimal("85.00"));
        WithdrawalParamUpdateRequest request =
                new WithdrawalParamUpdateRequest("dailyLimitCount", "2", "increase capacity", "superadmin");

        ApiResult<Map<String, Object>> result = service.updateWithdrawalParam("idem-d5", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus());
        assertThat(result.getMessage()).isEqualTo(OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
    }

    @Test
    void stricterWithdrawalParamWritesConfigAndAudit() {
        configFacade.values.put("withdrawal.max_balance_pct", "0.80");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80.00"), new BigDecimal("85.00"));
        WithdrawalParamUpdateRequest request =
                new WithdrawalParamUpdateRequest("balanceMaxRatio", "70", "tighten risk", "superadmin");

        ApiResult<Map<String, Object>> result = service.updateWithdrawalParam("idem-d5", request);

        assertThat(result.getCode()).isZero();
        assertThat(configFacade.values)
                .containsEntry("withdrawal.max_balance_pct", "0.7")
                .containsEntry("wallet.withdrawal.max_balance_pct", "0.7");

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D5_WITHDRAWAL_PARAM_CHANGED");
        assertThat(detailMap(captor.getValue().getDetail())).containsEntry("idempotencyKey", "idem-d5");
    }

    @Test
    void nexFeeOffsetRateIsD5OwnedMirroredAuditedAndPublished() {
        configFacade.values.put("withdrawal.nex_fee_offset_rate", "0.40");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("120.00"), new BigDecimal("100.00"));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalParam(
                "idem-d5-nex-offset",
                new WithdrawalParamUpdateRequest(
                        "nexFeeOffsetRate", "0.55", "adjust UVT fee offset for current liquidity", "superadmin"));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("nexFeeOffsetRate", new BigDecimal("0.55"));
        assertThat(configFacade.values)
                .containsEntry("withdrawal.nex_fee_offset_rate", "0.55")
                .containsEntry("wallet.withdrawal.nex_fee_offset_rate", "0.55");
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL_PARAM"),
                org.mockito.ArgumentMatchers.eq("withdrawal.nex_fee_offset_rate"),
                org.mockito.ArgumentMatchers.eq("admin.withdraw_limit_changed"),
                org.mockito.ArgumentMatchers.any());
        verify(auditLogService).recordRequired(org.mockito.ArgumentMatchers.any(AuditLogWriteRequest.class));
        verify(idempotencyService).execute(
                org.mockito.ArgumentMatchers.eq("D5_WITHDRAWAL_PARAM_UPDATE"),
                org.mockito.ArgumentMatchers.eq("idem-d5-nex-offset"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(ApiResult.class),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void increasingNexFeeOffsetRateBelowCoverageRedlineIsRejected() {
        configFacade.values.put("withdrawal.nex_fee_offset_rate", "0.40");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80.00"), new BigDecimal("100.00"));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalParam(
                "idem-d5-nex-offset-redline",
                new WithdrawalParamUpdateRequest(
                        "nexFeeOffsetRate", "0.50", "must not amplify outflow below redline", "superadmin"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus());
        assertThat(configFacade.values).containsEntry("withdrawal.nex_fee_offset_rate", "0.40");
    }

    @Test
    void canonicalWithdrawalLimitsExposeD5AndH1Sources() {
        seedCanonicalD5();

        ApiResult<Map<String, Object>> result = service.withdrawalLimits();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData())
                .containsEntry("version", 7L)
                .containsEntry("dailyLimitCount", 2)
                .containsEntry("balanceMaxRatio", new BigDecimal("0.80"))
                .containsEntry("networkConfirmFeeUsd", Map.of(
                        "trc20", new BigDecimal("1.00"),
                        "bep20", new BigDecimal("1.00"),
                        "erc20", new BigDecimal("5.00")))
                .containsEntry("networkEnabled", Map.of(
                        "trc20", true, "bep20", false, "erc20", true))
                .containsEntry("nexFeeOffsetRate", new BigDecimal("0.40"))
                .containsEntry("smallAmountThresholdUsd", new BigDecimal("50"))
                .containsEntry("payoutSlaHours", 24)
                .containsEntry("cooldownDays", 30)
                .containsEntry("penaltyFeeRate", new BigDecimal("0.20"))
                .containsEntry("complianceHoldEnabled", false);
        assertThat(result.getData().get("sourceByField"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("dailyLimitCount", "d5")
                .containsEntry("smallAmountThresholdUsd", "d5")
                .containsEntry("payoutSlaHours", "d5")
                .containsEntry("cooldownDays", "phase-h1");
    }

    @Test
    void canonicalNetworkAvailabilityIsVersionedAuditedAndMirroredForAllThreeNetworks() {
        seedCanonicalD5();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("120"), new BigDecimal("100"));
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "enable approved BEP20 withdrawal channel");
        request.setNetworkEnabled(Map.of("trc20", true, "bep20", true, "erc20", true));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-network-enable", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("networkEnabled", Map.of(
                "trc20", true, "bep20", true, "erc20", true));
        assertThat(configFacade.values)
                .containsEntry("withdrawal.bep20.enabled", "true")
                .containsEntry("wallet.withdrawal.bep20.enabled", "true")
                .containsEntry("withdrawal.d5.version", "8");
        verify(auditLogService).recordRequired(org.mockito.ArgumentMatchers.any(AuditLogWriteRequest.class));
    }

    @Test
    void canonicalNetworkAvailabilityOpeningBelowCoverageRedlineIsRejectedWithoutWrites() {
        seedCanonicalD5();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80"), new BigDecimal("100"));
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "opening a channel must respect coverage redline");
        request.setNetworkEnabled(Map.of("trc20", true, "bep20", true, "erc20", true));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-network-open-redline", request);

        assertThat(result.getCode()).isEqualTo(422);
        assertThat(result.getMessage()).isEqualTo("COVERAGE_BELOW_REDLINE");
        assertThat(configFacade.values)
                .containsEntry("withdrawal.bep20.enabled", "false")
                .containsEntry("withdrawal.d5.version", "7");
    }

    @Test
    void canonicalWithdrawalLimitsUseGrowthRhythmFacadeInsteadOfLegacyFlatMirrors() {
        seedCanonicalD5();
        configFacade.values.put("growth.phase.withdraw_cooldown_days", "99");
        configFacade.values.put("growth.phase.withdraw_penalty_fee_rate", "0.99");
        configFacade.values.put("growth.phase.compliance_hold_enabled", "false");
        when(growthRhythmFacade.snapshot()).thenReturn(new GrowthRhythmSnapshot(
                12, 9, "P5", 40,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                new BigDecimal("25"), 45, new BigDecimal("2000"), BigDecimal.ONE,
                true, List.of("H1"), true, List.of()));

        ApiResult<Map<String, Object>> result = service.withdrawalLimits();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData())
                .containsEntry("cooldownDays", 45)
                .containsEntry("penaltyFeeRate", new BigDecimal("0.25"))
                .containsEntry("complianceHoldEnabled", true)
                .containsEntry("currentPhase", "P5")
                .containsEntry("currentMonth", 9);
    }

    @Test
    void canonicalUpdateRejectsAnyPhaseFieldWithRedirect() {
        WithdrawalLimitsUpdateRequest request = new WithdrawalLimitsUpdateRequest();
        request.setCooldownDays(null);

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits(null, request);

        assertThat(result.getCode()).isEqualTo(422);
        assertThat(result.getMessage()).isEqualTo("PHASE_PARAM_READONLY");
        assertThat(result.getData()).containsEntry("redirect", "/admin/phase/h1");
    }

    @Test
    void canonicalUpdateUsesVersionCasAndRejectsStaleSnapshot() {
        seedCanonicalD5();
        WithdrawalLimitsUpdateRequest request = canonicalRequest(6L, "tighten stale version test");
        request.setDailyLimitCount(1);

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-cas-stale", request);

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("CONFIG_VERSION_CONFLICT");
        assertThat(configFacade.values).containsEntry("withdrawal.daily_count_limit", "2");
    }

    @Test
    void canonicalTighteningBelowRedlineUpdatesAggregateVersionAndMirrors() {
        seedCanonicalD5();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80"), new BigDecimal("100"));
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "tighten limits below coverage redline");
        request.setDailyLimitCount(1);
        request.setNetworkFeeRatio(new BigDecimal("0.03"));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-tighten", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("version", 8L);
        assertThat(configFacade.values)
                .containsEntry("withdrawal.daily_count_limit", "1")
                .containsEntry("wallet.withdrawal.daily_count_limit", "1")
                .containsEntry("withdrawal.fee_rate", "0.03")
                .containsEntry("wallet.withdrawal.fee_rate", "0.03")
                .containsEntry("withdrawal.d5.version", "8");
    }

    @Test
    void canonicalAmplificationBelowRedlineIsRejectedWithoutPartialWrites() {
        seedCanonicalD5();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80"), new BigDecimal("100"));
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "amplify limits below coverage redline");
        request.setDailyLimitCount(3);
        request.setNetworkFeeMin(new BigDecimal("0.25"));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-amplify", request);

        assertThat(result.getCode()).isEqualTo(422);
        assertThat(result.getMessage()).isEqualTo("COVERAGE_BELOW_REDLINE");
        assertThat(configFacade.values)
                .containsEntry("withdrawal.daily_count_limit", "2")
                .containsEntry("withdrawal.fee_min_usdt", "0.50")
                .containsEntry("withdrawal.d5.version", "7");
    }

    @Test
    void canonicalNetworkFeeRangeIsAtomic() {
        seedCanonicalD5();
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "invalid network fee range should roll back");
        request.setNetworkFeeMin(new BigDecimal("30"));
        request.setNetworkFeeMax(new BigDecimal("20"));

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-fee-range", request);

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("NETWORK_FEE_RANGE_INVALID");
        assertThat(configFacade.values).containsEntry("withdrawal.d5.version", "7");
    }

    @Test
    void wd01ControlsPersistNowThatWithdrawalExecutorConsumesThem() {
        seedCanonicalD5();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("120"), new BigDecimal("100"));
        WithdrawalLimitsUpdateRequest request = canonicalRequest(7L, "update real WD01 controls");
        request.setSmallAmountThresholdUsd(new BigDecimal("75"));
        request.setPayoutSlaHours(12);

        ApiResult<Map<String, Object>> result = service.updateWithdrawalLimits("d5-wd01-real", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("version", 8L);
        assertThat(configFacade.values)
                .containsEntry("withdrawal.small_amount_threshold_usd", "75")
                .containsEntry("withdrawal.payout_sla_hours", "12")
                .containsEntry("withdrawal.d5.version", "8");
    }

    @Test
    void nexFeeOffsetRateRejectsPositiveInputThatRoundsToZero() {
        configFacade.values.put("withdrawal.nex_fee_offset_rate", "0.40");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.updateWithdrawalParam(
                        "idem-d5-nex-offset-tiny",
                        new WithdrawalParamUpdateRequest(
                                "nexFeeOffsetRate", "0.0000004", "must not persist a rounded zero rate", "superadmin")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive");

        assertThat(configFacade.values).containsEntry("withdrawal.nex_fee_offset_rate", "0.40");
    }

    @Test
    void bankProviderFailuresAndUnknownOutcomesCannotUseManualRefund() {
        for (String state : List.of("FAILED", "TX_FAILED", "TX_ORPHANED")) {
            withdrawalRepository.order = new WithdrawalOrderView(1L,1001L,"WD-BANK","USDT","BANK-VND",
                    new BigDecimal("100"),BigDecimal.ONE,"BANK-VND:BNK-fixture",null,null,state,
                    null,null,null,null,1,null,null,null,LocalDateTime.now(),LocalDateTime.now());
            var result = service.reviewWithdrawal("WD-BANK","bank-refund-"+state,
                    new WithdrawalReviewRequest("REFUND","superadmin","provider outcome must control refund"));
            assertThat(result.getMessage()).isEqualTo("BANK_PAYOUT_PROVIDER_REFUND_REQUIRED");
            assertThat(withdrawalRepository.lastStatus).isNull();
        }
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
    }

    @Test
    void providerAttemptCannotBeRefundedFrozenOrResetThroughGenericD2Review() {
        for (String state : List.of("PROCESSING","SENT","TX_ORPHANED")) {
            for (String action : List.of("REFUND","FREEZE","REJECT","UNFREEZE")) {
                withdrawalRepository.order = withdrawal("WD-CREGIS",state);
                when(withdrawalPayoutFinalizer.providerDispatchStarted("WD-CREGIS",withdrawalRepository.order.userId())).thenReturn(true);
                var result = service.reviewWithdrawal("WD-CREGIS","provider-"+state+action,
                        new WithdrawalReviewRequest(action,"superadmin","provider outcome must remain authoritative"));
                assertThat(result.getMessage()).isEqualTo("CREGIS_PAYOUT_ALREADY_DISPATCHED");
                assertThat(withdrawalRepository.lastStatus).isNull();
            }
        }
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
    }

    @Test
    void bankRejectionCannotRefundAnAlreadyDispatchedOrUnknownOrder() {
        for (String state : List.of("PROCESSING", "SENT", "TX_ORPHANED", "CONFIRMED")) {
            withdrawalRepository.order = new WithdrawalOrderView(1L,1001L,"WD-BANK","USDT","BANK-VND",
                    new BigDecimal("100"),BigDecimal.ONE,"BANK-VND:BNK-fixture",null,null,state,
                    null,null,null,null,1,null,null,null,LocalDateTime.now(),LocalDateTime.now());
            var result = service.reviewWithdrawal("WD-BANK","bank-reject-"+state,
                    new WithdrawalReviewRequest("REJECT","superadmin","never refund a dispatched bank payment"));
            assertThat(result.getMessage()).isEqualTo("BANK_PAYOUT_ALREADY_DISPATCHED");
            assertThat(withdrawalRepository.lastStatus).isNull();
        }
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
    }

    @Test
    void bankApprovalStillRequiresAnActiveAccount() {
        when(appWithdrawalMapper.lockActiveUser(1001L)).thenReturn(null);
        withdrawalRepository.order = new WithdrawalOrderView(1L,1001L,"WD-BANK","USDT","BANK-VND",
                new BigDecimal("100"),BigDecimal.ONE,"BANK-VND:BNK-fixture",null,null,"REVIEWING",
                null,null,null,null,1,null,null,null,LocalDateTime.now(),LocalDateTime.now(),
                "U00001001","fixture","***","ACTIVE",40,"","",1,"","");
        var result = service.reviewWithdrawal("WD-BANK","inactive-bank-approve",new WithdrawalReviewRequest("APPROVE","superadmin","inactive account must not pass"));
        assertThat(result.getMessage()).isEqualTo("USER_NOT_FOUND");
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(bankWithdrawalMapper, org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
    }

    @Test
    void bankApprovalIsBoundToRiskFactsAndMustBeReviewedAgainAfterRiskChange() {
        var bank = bankWithdrawalMapper;
        LocalDateTime now = LocalDateTime.now(ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
        when(appWithdrawalMapper.lockActiveUser(1001L)).thenReturn(1001L);
        when(bank.lockOrder("WD-BANK")).thenReturn(new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Order("WD-BANK","BQ-fixture",1001L,"READY",null,null,null));
        when(bank.quote("BQ-fixture")).thenReturn(new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Quote("BQ-fixture",1001L,"BNK-fixture",0L,"","****6789","cipher",
                new BigDecimal("100"),BigDecimal.ONE,new BigDecimal("99"),new BigDecimal("25000"),new BigDecimal("2475000"),1L,"d5",now,now.plusMinutes(5),"WD-BANK"));
        when(bank.lockBeneficiary(1001L)).thenReturn(new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Beneficiary(1001L,"BNK-fixture","","****6789","cipher",now.minusDays(1),now.plusDays(1),0L));
        when(bank.approveRisk(anyString(),anyString())).thenReturn(1);
        withdrawalRepository.order = new WithdrawalOrderView(1L,1001L,"WD-BANK","USDT","BANK-VND",
                new BigDecimal("100"),BigDecimal.ONE,"BANK-VND:BNK-fixture",null,null,"REVIEWING",
                null,null,null,null,1,null,null,null,LocalDateTime.now(),LocalDateTime.now(),
                "U00001001","fixture","***","ACTIVE",40,"","",1,"","");
        var result = service.reviewWithdrawal("WD-BANK","bank-approve",new WithdrawalReviewRequest("APPROVE","superadmin","review current bank risk"));
        assertThat(result.getCode()).as(result.getMessage()).isZero();
        assertThat(withdrawalRepository.lastHoldUntil).isNotNull();
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                anyString(), org.mockito.ArgumentMatchers.any(), anyString(), anyString(), anyString());
        ArgumentCaptor<String> captured = ArgumentCaptor.forClass(String.class);
        verify(bank).approveRisk(org.mockito.ArgumentMatchers.eq("WD-BANK"),captured.capture());
        when(bank.approvedRiskHash("WD-BANK")).thenReturn(captured.getValue());
        assertThat(service.bankPayoutDispatchBlockReason("WD-BANK")).isNull();
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new WithdrawalRiskDecision("manual",null,null,List.of()));
        assertThat(service.bankPayoutDispatchBlockReason("WD-BANK")).isEqualTo("BANK_PAYOUT_RISK_REVIEW_REQUIRED");
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new WithdrawalRiskDecision("pass",null,null,List.of()));
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(),anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(currentRiskFacts(90));
        assertThat(service.bankPayoutDispatchBlockReason("WD-BANK")).isEqualTo("BANK_PAYOUT_RISK_REVIEW_REQUIRED");
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(),anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(currentRiskFacts(40));
        when(bank.approvedRiskHash("WD-BANK")).thenReturn(null);
        assertThat(service.bankPayoutDispatchBlockReason("WD-BANK")).isEqualTo("BANK_PAYOUT_RISK_REVIEW_REQUIRED");
    }

    @Test
    void reviewWithdrawalRejectsIllegalTransitionWith409() {
        withdrawalRepository.order = withdrawal("WD-1", "SUCCESS");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus());
        assertThat(result.getMessage()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.name());
    }

    @Test
    void reviewWithdrawalCannotUnfreezeAnOrderOwnedByC2AccountFreeze() {
        withdrawalRepository.order = withdrawal("WD-C2", "FROZEN");
        withdrawalRepository.c2FrozenByUserStatus = true;

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-C2", "idem-c2-unfreeze-bypass",
                new WithdrawalReviewRequest("UNFREEZE", "superadmin", "manual D2 bypass must fail"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_FROZEN_BY_C2_USER_STATUS");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalCannotRejectAnOrderOwnedByC2AccountFreezeAndLeaveADirtyMarker() {
        withdrawalRepository.order = withdrawal("WD-C2-REJECT", "FROZEN");
        withdrawalRepository.c2FrozenByUserStatus = true;

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-C2-REJECT", "idem-c2-reject-bypass",
                new WithdrawalReviewRequest("REJECT", "superadmin", "manual terminal override must fail"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_FROZEN_BY_C2_USER_STATUS");
        assertThat(withdrawalRepository.lastStatus).isNull();
        assertThat(withdrawalRepository.c2FrozenByUserStatus).isTrue();
    }

    @Test
    void reviewWithdrawalApprovesReviewingOrderAndAudits() {
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().status()).isEqualTo("REVIEW_PASSED");
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        assertThat(withdrawalRepository.lastHoldUntil).isNotNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_APPROVE");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("fromStatus", "REVIEWING")
                .containsEntry("toStatus", "REVIEW_PASSED")
                .containsEntry("idempotencyKey", "idem-review");
    }

    @Test
    void manualApprovalKeepsExistingDeadlineAndUsesBusinessClockWhenMissing() {
        Clock clock = Clock.fixed(Instant.now(), ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
        LocalDateTime now = LocalDateTime.now(clock);
        var approvals = service(OpsReadTimeSeedPolicy.enabledForDirectConstruction(), clock);
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts("U00001001",1,new BigDecimal("100"),90,"normal",3,"k4-v1",now.minusMinutes(5),40,70,85));
        for (LocalDateTime hold : new LocalDateTime[]{null, now.minusDays(1), now}) {
            withdrawalRepository.order = withLifecycle(withdrawal("WD-1", "REVIEWING"), hold, null, null);
            var result = approvals.reviewWithdrawal("WD-1", "manual-due-" + hold,
                    new WithdrawalReviewRequest("APPROVE", "superadmin", "preserve dispatch deadline"));
            assertThat(result.getCode()).as(result.getMessage()).isZero();
            assertThat(withdrawalRepository.lastHoldUntil).isEqualTo(hold == null ? now : hold);
        }
    }

    @Test
    void batchReviewDoesNotBypassAnActiveA2WithdrawalLock() {
        withdrawalRepository.order = withdrawal("WD-A2-LOCKED", "REVIEWING");
        when(lockMapper.countActiveByTarget("D", "withdrawal", "WD-A2-LOCKED")).thenReturn(1);
        WithdrawalBatchReviewRequest request = new WithdrawalBatchReviewRequest(
                "APPROVE",
                List.of("WD-A2-LOCKED"),
                "superadmin",
                "batch must respect A2 lock",
                null,
                null,
                null,
                null,
                null);

        ApiResult<Map<String, Object>> result = service.reviewWithdrawalsBatch("idem-batch-a2-lock", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().get("accepted")).isEqualTo(List.of());
        assertThat(result.getData().get("conflicts")).isEqualTo(List.of(Map.of(
                "withdrawalId", "WD-A2-LOCKED",
                "reason", "OBJECT_LOCKED_BY_A2")));
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(eventOutboxService, org.mockito.Mockito.never()).publish(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyMap());
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void approvalUsesBusinessClockForCurrentRiskAndExpiredCooldownOnUtcHost() {
        java.util.TimeZone original = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            Clock businessClock = Clock.fixed(Instant.now(),
                    ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
            LocalDateTime now = LocalDateTime.now(businessClock);
            var businessService = service(OpsReadTimeSeedPolicy.enabledForDirectConstruction(), businessClock);
            withdrawalRepository.order = withLifecycle(withdrawal("WD-UTC-HOST", "REVIEW_PENDING"),
                    now.minusMinutes(1), null, null);
            when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                    .thenReturn(new WithdrawalRiskFacts("U00001001", 1, new BigDecimal("100"), 90, "normal",
                            3, "k4-v1", now.minusMinutes(5), 40, 70, 85));

            var result = businessService.reviewWithdrawal("WD-UTC-HOST", "utc-host-review",
                    new WithdrawalReviewRequest("APPROVE", "superadmin", "valid business-time evidence"));

            assertThat(result.getCode()).isZero();
            assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void businessClockStillRejectsFutureStaleRiskAndUnexpiredCooldown() {
        Clock businessClock = Clock.fixed(Instant.parse("2026-09-16T12:00:00Z"),
                ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
        LocalDateTime now = LocalDateTime.now(businessClock);
        var businessService = service(OpsReadTimeSeedPolicy.enabledForDirectConstruction(), businessClock);
        withdrawalRepository.order = withLifecycle(withdrawal("WD-CLOCK-GATES", "REVIEW_PENDING"),
                now.plusDays(30), null, null);
        for (LocalDateTime asOf : List.of(now.plusSeconds(1), now.minusDays(1).minusSeconds(1))) {
            when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                    .thenReturn(new WithdrawalRiskFacts("U00001001", 1, new BigDecimal("100"), 90, "normal",
                            3, "k4-v1", asOf, 40, 70, 85));
            var result = businessService.reviewWithdrawal("WD-CLOCK-GATES", "risk-clock-" + asOf,
                    new WithdrawalReviewRequest("APPROVE", "superadmin", "invalid current risk timestamp"));
            assertThat(result.getCode()).isEqualTo(409);
            assertThat(result.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");
        }
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts("U00001001", 1, new BigDecimal("100"), 90, "normal",
                        3, "k4-v1", now.minusMinutes(5), 40, 70, 85));
        var cooldown = businessService.reviewWithdrawal("WD-CLOCK-GATES", "cooldown-clock",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "cooldown must remain enforced"));
        assertThat(cooldown.getMessage()).isEqualTo("WITHDRAWAL_COOLDOWN_ACTIVE");
        assertThat(withdrawalRepository.lastStatus).isNull();
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
    }

    @Test
    void oldKnownRiskRejectionReplaysAsConflictWithoutExecutingFinancialAction() {
        org.mockito.Mockito.doReturn(ApiResult.fail(503, "K4_RISK_SCORE_UNAVAILABLE"))
                .when(idempotencyService).execute(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var result = service.reviewWithdrawal("WD-REPLAY", "same-original-command",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "keep original review request"));
        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");
        org.mockito.Mockito.verifyNoInteractions(appWithdrawalMapper, treasuryLedgerRepository, bankWithdrawalMapper);
    }

    @Test
    void unrelatedUnavailableResultStillKeepsUnknownOutcomeSemantics() {
        for (String message : new String[]{"COVERAGE_UNAVAILABLE", "UNEXPECTED_BACKEND_FAILURE", null}) {
            ApiResult<WithdrawalOrderView> original = ApiResult.fail(503, message);
            org.mockito.Mockito.doReturn(original).when(idempotencyService)
                    .execute(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            assertThat(service.reviewWithdrawal("WD-UNKNOWN", "keep-command-key",
                    new WithdrawalReviewRequest("APPROVE", "superadmin", "retain uncertain command result")))
                    .isSameAs(original);
        }
        org.mockito.Mockito.verifyNoInteractions(appWithdrawalMapper, treasuryLedgerRepository, bankWithdrawalMapper);
    }

    @Test
    void holdSchedulerPassesBusinessTimeToLifecycleReview() {
        Clock businessClock = Clock.fixed(Instant.parse("2026-09-16T12:00:00Z"),
                ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
        OpsFinanceService finance = mock(OpsFinanceService.class);
        new D2WithdrawalHoldScheduler(finance, businessClock).releaseExpiredHolds();
        verify(finance).releaseExpiredD2Lifecycles(LocalDateTime.parse("2026-09-16T20:00:00"));
    }

    @Test
    void reviewWithdrawalFailsClosedWhenK4ScoreIsUnavailable() {
        withdrawalRepository.order = withdrawal(
                "WD-K4-MISSING", "REVIEWING", "ACTIVE", null, "", 1);
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(currentRiskFacts(null));

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-K4-MISSING", "idem-k4-missing",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "K4 score is required"));

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void reviewWithdrawalFailsClosedWhenCurrentK4FactsAreStale() {
        withdrawalRepository.order = withdrawal("WD-K4-STALE", "REVIEWING");
        WithdrawalRiskFacts stale = new WithdrawalRiskFacts(
                "U00001001", 1, new BigDecimal("100.00"), 90, "normal",
                40, "k4-v1", LocalDateTime.now().minusDays(2), 41, 73, 91);
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(stale);

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-K4-STALE", "idem-k4-stale",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "current K4 facts required"));

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalFailsClosedWhenCoverageSnapshotIsUnreliable() {
        withdrawalRepository.order = withdrawal("WD-B1-UNAVAILABLE", "REVIEWING");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-B1-UNAVAILABLE", "idem-b1-unavailable",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "current B1 coverage is required"));

        assertThat(result.getCode()).isEqualTo(503);
        assertThat(result.getMessage()).isEqualTo("COVERAGE_UNAVAILABLE");
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void reviewWithdrawalFailsClosedForMissingInvalidOrFailedCoverageSnapshots() {
        withdrawalRepository.order = withdrawal("WD-B1-INVALID", "REVIEWING");

        coverageFacade.snapshot = null;
        assertCoverageUnavailable("null");

        for (TreasuryCoverageSnapshot invalid : List.of(
                new TreasuryCoverageSnapshot(BigDecimal.ZERO, new BigDecimal("85.00"), true),
                new TreasuryCoverageSnapshot(new BigDecimal("100.00"), BigDecimal.ZERO, true),
                new TreasuryCoverageSnapshot(new BigDecimal("-1.00"), new BigDecimal("85.00"), true),
                new TreasuryCoverageSnapshot(new BigDecimal("100.00"), new BigDecimal("-1.00"), true))) {
            coverageFacade.snapshot = invalid;
            assertCoverageUnavailable("invalid-" + invalid.coverageRatio() + "-" + invalid.redlinePct());
        }

        coverageFacade.failure = new IllegalStateException("coverage dependency unavailable");
        assertCoverageUnavailable("exception");
    }

    private void assertCoverageUnavailable(String suffix) {
        withdrawalRepository.lastStatus = null;
        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-B1-INVALID", "idem-b1-" + suffix,
                new WithdrawalReviewRequest("APPROVE", "superadmin", "current B1 coverage is required"));

        assertThat(result.getCode()).isEqualTo(503);
        assertThat(result.getMessage()).isEqualTo("COVERAGE_UNAVAILABLE");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void batchApproveReportsCoverageUnavailableWithoutAdvancingAnyItem() {
        withdrawalRepository.order = withdrawal("WD-B1-BATCH", "REVIEWING");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);
        WithdrawalBatchReviewRequest request = new WithdrawalBatchReviewRequest(
                "APPROVE", List.of("WD-B1-BATCH"), "superadmin", "batch B1 authority required",
                null, null, null, null, null);

        ApiResult<Map<String, Object>> result = service.reviewWithdrawalsBatch("idem-b1-batch", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().get("accepted")).isEqualTo(List.of());
        assertThat(result.getData().get("conflicts")).isEqualTo(List.of(Map.of(
                "withdrawalId", "WD-B1-BATCH", "reason", "COVERAGE_UNAVAILABLE")));
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalRejectsFutureOrNegativeCurrentK4Facts() {
        withdrawalRepository.order = withdrawal("WD-K4-FUTURE", "REVIEWING");
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts(
                        "U00001001", 1, new BigDecimal("100.00"), 90, "normal",
                        40, "k4-v1", LocalDateTime.now().plusMinutes(1), 41, 73, 91));

        ApiResult<WithdrawalOrderView> future = service.reviewWithdrawal(
                "WD-K4-FUTURE", "idem-k4-future",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "future K4 facts are invalid"));

        assertThat(future.getCode()).isEqualTo(409);
        assertThat(future.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");

        withdrawalRepository.order = withdrawal("WD-K4-NEGATIVE", "REVIEWING");
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts(
                        "U00001001", 1, new BigDecimal("100.00"), 90, "normal",
                        -1, "k4-v1", LocalDateTime.now(), 41, 73, 91));

        ApiResult<WithdrawalOrderView> negative = service.reviewWithdrawal(
                "WD-K4-NEGATIVE", "idem-k4-negative",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "negative K4 facts are invalid"));

        assertThat(negative.getCode()).isEqualTo(409);
        assertThat(negative.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");

        withdrawalRepository.order = withdrawal("WD-K4-OVERFLOW", "REVIEWING");
        when(appWithdrawalMapper.withdrawalRiskFacts(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts(
                        "U00001001", 1, new BigDecimal("100.00"), 90, "normal",
                        101, "k4-v1", LocalDateTime.now(), 41, 73, 91));

        ApiResult<WithdrawalOrderView> overflow = service.reviewWithdrawal(
                "WD-K4-OVERFLOW", "idem-k4-overflow",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "overflow K4 facts are invalid"));

        assertThat(overflow.getCode()).isEqualTo(409);
        assertThat(overflow.getMessage()).isEqualTo("K4_RISK_SCORE_UNAVAILABLE");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalCannotApproveWhenCurrentK3RequiresFreeze() {
        withdrawalRepository.order = withdrawal("WD-K3-FREEZE", "REVIEWING");
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new WithdrawalRiskDecision("freeze", "K3-ADDRESS", "address", List.of()));

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-K3-FREEZE", "idem-k3-freeze",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "current K3 route required"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("K3_CURRENT_ROUTE_REQUIRES_FREEZE");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void delayWithdrawalPublishesExplicitUnavailableRiskStatusWhenK4ScoreIsMissing() {
        withdrawalRepository.order = withdrawal(
                "WD-DELAY-K4-MISSING", "REVIEW_PENDING", "ACTIVE", null, "", 1);

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-DELAY-K4-MISSING",
                "idem-delay-k4-missing",
                new WithdrawalReviewRequest("DELAY", "finance-admin", "delay pending risk review"));

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("EXTENDED_HOLD");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL"),
                org.mockito.ArgumentMatchers.eq("WD-DELAY-K4-MISSING"),
                org.mockito.ArgumentMatchers.eq("withdraw.delayed"),
                payload.capture());
        assertThat(payload.getValue())
                .containsEntry("risk_score_status", "UNAVAILABLE")
                .doesNotContainKey("risk_score");
    }

    @Test
    void missingJ1RowsFailClosedForTheRealD2WithdrawalPath() {
        emergencyRepository.settings.remove("killswitch.withdraw");
        emergencyRepository.settings.remove("emergency.killswitch.withdraw");
        withdrawalRepository.order = withdrawal("WD-DEFAULT-ON", "REVIEWING");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-DEFAULT-ON",
                "idem-withdraw-default-on",
                new WithdrawalReviewRequest("APPROVE", "superadmin", "verify shared default state"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_KILL_SWITCH_DISABLED");
        assertThat(withdrawalRepository.order.status()).isEqualTo("REVIEWING");
    }

    @Test
    void reviewWithdrawalCannotApproveWhenUserDisclosureAckIsStale() {
        withdrawalRepository.order = withdrawal("WD-I5-1", "REVIEWING");
        when(disclosureGateFacade.checkUserGate(1001L, "withdraw", "WD-I5-1"))
                .thenReturn(ApiResult.fail(409, "RISK_DISCLOSURE_ACK_REQUIRED"));

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal(
                "WD-I5-1", "idem-i5-gate", new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review"));

        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("RISK_DISCLOSURE_ACK_REQUIRED");
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(disclosureGateFacade).checkUserGate(1001L, "withdraw", "WD-I5-1");
    }

    @Test
    void reviewWithdrawalDoesNotReevaluateK3WithALocalRuleInterpreter() {
        withdrawalRepository.order = withdrawal("WD-K3-1", "REVIEWING", new BigDecimal("150.00"));
        RiskRuleView rule = new RiskRuleView(
                "WR-K3-1",
                "amount",
                "single >= 100",
                "freeze",
                "active",
                false,
                LocalDateTime.now().minusDays(1),
                LocalDateTime.now());
        when(riskOpsRepository.withdrawRules()).thenReturn(List.of(rule));
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "k3 active rule review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-K3-1", "idem-k3-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        verify(riskOpsRepository, org.mockito.Mockito.never()).withdrawRules();
    }

    @Test
    void reviewWithdrawalDoesNotDuplicateK3ComparisonParsing() {
        withdrawalRepository.order = withdrawal("WD-K3-LOW-1", "REVIEWING", new BigDecimal("80.00"));
        RiskRuleView rule = new RiskRuleView(
                "WR-K3-LOW-1",
                "amount",
                "single <= 100",
                "freeze",
                "active",
                false,
                LocalDateTime.now().minusDays(1),
                LocalDateTime.now());
        when(riskOpsRepository.withdrawRules()).thenReturn(List.of(rule));
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "k3 low amount rule review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-K3-LOW-1", "idem-k3-low-review", request);

        assertThat(result.getCode()).isZero();
        verify(riskOpsRepository, org.mockito.Mockito.never()).withdrawRules();
    }

    @Test
    void reviewWithdrawalUsesCanonicalK3SnapshotInsteadOfIteratingCurrentRules() {
        withdrawalRepository.order = withdrawal("WD-K3-MULTI-1", "REVIEWING", new BigDecimal("150.00"));
        RiskRuleView auditOnlyRule = new RiskRuleView(
                "WR-K3-AUDIT-1",
                "amount",
                "single >= 100",
                "observe",
                "active",
                false,
                LocalDateTime.now().minusDays(1),
                LocalDateTime.now());
        RiskRuleView blockingRule = new RiskRuleView(
                "WR-K3-BLOCK-1",
                "amount",
                "single >= 120",
                "freeze",
                "active",
                false,
                LocalDateTime.now().minusDays(1),
                LocalDateTime.now());
        when(riskOpsRepository.withdrawRules()).thenReturn(List.of(auditOnlyRule, blockingRule));
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "k3 multiple rules review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-K3-MULTI-1", "idem-k3-multi-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        verify(riskOpsRepository, org.mockito.Mockito.never()).withdrawRules();
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenD5DailyLimitExceeded() {
        configFacade.values.put("withdrawal.daily_count_limit", "1");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING", 2);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_DAILY_LIMIT_EXCEEDED");
        assertThat(withdrawalRepository.lastStatus).isNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_BLOCKED");
        assertThat(captor.getValue().getResult()).isEqualTo("BLOCKED");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("fromStatus", "REVIEWING")
                .containsEntry("toStatus", "REVIEWING")
                .containsEntry("requestedAction", "APPROVE")
                .containsEntry("blockedReason", "WITHDRAWAL_DAILY_LIMIT_EXCEEDED")
                .containsEntry("statusUnchanged", true)
                .containsEntry("withdrawalCount24h", 2)
                .containsEntry("dailyLimitCount", 1)
                .containsEntry("idempotencyKey", "idem-review");
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenB1CoverageBelowRedline() {
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80.00"), new BigDecimal("85.00"));
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus());
        assertThat(result.getMessage()).isEqualTo(OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        assertThat(withdrawalRepository.lastStatus).isNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_BLOCKED");
        assertThat(captor.getValue().getResult()).isEqualTo("BLOCKED");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("blockedReason", OpsErrorCode.COVERAGE_BELOW_REDLINE.name())
                .containsEntry("coverageRatio", new BigDecimal("80.00"))
                .containsEntry("redlinePct", new BigDecimal("85.00"))
                .containsEntry("statusUnchanged", true);
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenWithdrawKillSwitchDisabled() {
        emergencyRepository.settings.put("killswitch.withdraw", "disabled");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_KILL_SWITCH_DISABLED");
        assertThat(withdrawalRepository.lastStatus).isNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_BLOCKED");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("blockedReason", "WITHDRAWAL_KILL_SWITCH_DISABLED")
                .containsEntry("statusUnchanged", true);
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenI4DisclosureGateActive() {
        emergencyRepository.settings.put("disclosure.gate.withdraw", "true");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_DISCLOSURE_REACK_REQUIRED");
        assertThat(withdrawalRepository.lastStatus).isNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_BLOCKED");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("blockedReason", "WITHDRAWAL_DISCLOSURE_REACK_REQUIRED")
                .containsEntry("statusUnchanged", true);
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenJ2EmergencyGeoBlockActive() {
        emergencyRepository.settings.put("emergency.geo.j4.block.required", "true");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_GEO_BLOCKED");
        assertThat(withdrawalRepository.lastStatus).isNull();

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_BLOCKED");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("blockedReason", "WITHDRAWAL_GEO_BLOCKED")
                .containsEntry("statusUnchanged", true);
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenJ2WithdrawEndpointPolicyBlocksUserCountry() {
        emergencyRepository.geoEndpointPolicies.add(Map.of(
                "endpointKey", "withdraw",
                "countryCode", "US",
                "source", "explicit"));
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_GEO_BLOCKED");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalIgnoresRetiredWithdrawGeoEndpointConfigKey() {
        emergencyRepository.settings.put("emergency.geo.endpoint.withdraw.countries", "US");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(0);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
    }

    @Test
    void reviewWithdrawalAllowsDelayWhenD5DailyLimitExceededAndAudits() {
        assertOverLimitReviewActionAudits("DELAY", "EXTENDED_HOLD");
    }

    @Test
    void reviewWithdrawalAllowsFreezeWhenD5DailyLimitExceededAndAudits() {
        assertOverLimitReviewActionAudits("FREEZE", "FROZEN");
    }

    @Test
    void reviewWithdrawalAllowsRejectWhenD5DailyLimitExceededAndAudits() {
        assertOverLimitReviewActionAudits("REJECT", "REFUNDED");
    }

    @Test
    void unreservedOldRejectCannotReturnAnotherOrdersPendingCash() {
        assertUnreservedOldReturnKeepsOtherOrdersCash("REJECT", "REVIEW_PENDING");
    }

    @Test
    void unreservedOldRefundCannotReturnAnotherOrdersPendingCash() {
        assertUnreservedOldReturnKeepsOtherOrdersCash("REFUND", "TX_FAILED");
    }

    private void assertUnreservedOldReturnKeepsOtherOrdersCash(String action, String state) {
        withdrawalRepository.order = withdrawal("WD1", state);
        var source = new SupportWithdrawalFundSourceServiceTest.Fixture("RETURN", BigDecimal.ZERO);
        source.order.put("userId",1001L);
        source.order.remove("attemptStatus");
        when(source.mapper.fundReservationLedgers("WD1")).thenReturn(List.of());
        when(withdrawalFunds.hasCashReservation(eq("WD1"),eq(1001L),any(),any()))
                .thenAnswer(i -> source.service.hasCashReservation(i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3)));
        var pending = new java.util.concurrent.atomic.AtomicReference<>(new BigDecimal("100"));
        var available = new java.util.concurrent.atomic.AtomicReference<>(new BigDecimal("900"));
        var cashMapper = mock(ffdd.opsconsole.treasury.mapper.TreasuryLedgerMapper.class);
        when(cashMapper.actualUserBalance(1001L,"USDT")).thenAnswer(i -> available.get());
        when(cashMapper.releasePendingWithdrawalWithNex(eq(1001L),any(),any())).thenAnswer(i -> {
            BigDecimal gross=i.getArgument(1);
            if(pending.get().compareTo(gross)<0)return 0;
            pending.set(pending.get().subtract(gross));available.set(available.get().add(gross));return 1;
        });
        when(cashMapper.insertLedgerEntry(any(),any(),any(),any(),any(),any(),any(),any(),any())).thenReturn(1);
        var cash = new ffdd.opsconsole.treasury.infrastructure.MybatisTreasuryLedgerRepository(cashMapper,eventOutboxService,mock(ffdd.opsconsole.treasury.facade.SupportCommissionCaptureFacade.class));
        org.mockito.Mockito.doAnswer(i -> {cash.refundWithdrawal(i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3),i.getArgument(4),i.getArgument(5));return null;})
                .when(treasuryLedgerRepository).refundWithdrawal(anyString(),any(),any(),anyString(),any(),anyString());
        var result=service.reviewWithdrawal("WD1","old-return-"+action,
                new WithdrawalReviewRequest(action,"superadmin","复核该笔提现资金返还"));
        assertThat(pending.get()).isEqualByComparingTo("100");
        assertThat(available.get()).isEqualByComparingTo("900");
        assertThat(result.getCode()).isEqualTo(409);
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(cashMapper,org.mockito.Mockito.never()).releasePendingWithdrawalWithNex(any(),any(),any());
        verify(withdrawalFunds,org.mockito.Mockito.never()).begin(anyLong());
        verify(eventOutboxService,org.mockito.Mockito.never()).publish(anyString(),anyString(),anyString(),any());
    }

    @Test
    void refundCashCasZeroRollsBackTheActualOpsStateTransition() {
        withdrawalRepository.order=withdrawal("WD-RETURN","TX_FAILED");
        var original=withdrawalRepository.order;
        org.mockito.Mockito.doThrow(new IllegalStateException("WITHDRAWAL_PENDING_FUNDS_INCONSISTENT"))
                .when(treasuryLedgerRepository).refundWithdrawal(anyString(),any(),any(),anyString(),any(),anyString());
        var manager=new WithdrawalCashClosureTest.MemoryTransactionManager(()->{},()->{
            withdrawalRepository.order=original;withdrawalRepository.lastStatus=null;
        });
        var transactional=WithdrawalCashClosureTest.transactionProxy(service,manager);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->transactional.reviewWithdrawal("WD-RETURN","refund-cas-zero",
                new WithdrawalReviewRequest("REFUND","superadmin","复核该笔提现资金返还")))
                .isInstanceOf(IllegalStateException.class).hasMessage("WITHDRAWAL_PENDING_FUNDS_INCONSISTENT");
        assertThat(withdrawalRepository.order.status()).isEqualTo("TX_FAILED");
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(withdrawalFunds,org.mockito.Mockito.never()).returned(any(),anyString());
    }

    @Test
    void refundRequiredAuditFailureRollsBackCashStatusAndBoundReceipt() {
        withdrawalRepository.order=withdrawal("WD-RETURN","TX_FAILED");
        var original=withdrawalRepository.order;
        var pending=new java.util.concurrent.atomic.AtomicReference<>(new BigDecimal("200"));
        var receipts=new ArrayList<String>();
        org.mockito.Mockito.doAnswer(i->{pending.set(pending.get().subtract(i.getArgument(2)));return null;})
                .when(treasuryLedgerRepository).refundWithdrawal(anyString(),any(),any(),anyString(),any(),anyString());
        org.mockito.Mockito.doAnswer(i->{receipts.add(i.getArgument(1));return null;}).when(withdrawalFunds).returned(any(),anyString());
        org.mockito.Mockito.doThrow(new IllegalStateException("audit unavailable")).when(auditLogService).recordRequired(any());
        var manager=new WithdrawalCashClosureTest.MemoryTransactionManager(()->{},()->{
            pending.set(new BigDecimal("200"));receipts.clear();withdrawalRepository.order=original;withdrawalRepository.lastStatus=null;
        });
        var transactional=WithdrawalCashClosureTest.transactionProxy(service,manager);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->transactional.reviewWithdrawal("WD-RETURN","refund-audit-failure",
                new WithdrawalReviewRequest("REFUND","superadmin","复核该笔提现资金返还")))
                .isInstanceOf(IllegalStateException.class).hasMessage("audit unavailable");
        assertThat(pending.get()).isEqualByComparingTo("200");assertThat(receipts).isEmpty();
        assertThat(withdrawalRepository.order.status()).isEqualTo("TX_FAILED");
        verify(eventOutboxService,org.mockito.Mockito.never()).publish(anyString(),anyString(),anyString(),any());
    }

    @Test
    void reviewWithdrawalRejectsApproveWhenUserStatusIsNotActive() {
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING", "FROZEN", 42, "", 1);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(result.getMessage()).isEqualTo("WITHDRAWAL_USER_STATUS_BLOCKED");
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test
    void reviewWithdrawalAllowsConfirmedManualRouteDespiteHistoricalHitText() {
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING", "ACTIVE", 69, "velocity:FREEZE", 1);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
    }

    @Test
    void reviewWithdrawalAllowsManualRouteAfterHumanReview() {
        withdrawalRepository.order = withdrawal(
                "WD-1",
                "REVIEWING",
                "ACTIVE",
                42,
                "",
                "单笔大额提现转人工",
                1);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
    }

    @Test
    void reviewWithdrawalAllowsApproveAfterD5DailyLimitRaised() {
        configFacade.values.put("withdrawal.daily_count_limit", "2");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING", 2);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest("APPROVE", "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().status()).isEqualTo("REVIEW_PASSED");
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
    }

    @Test
    void topupOverviewAggregatesDepositsAndConfigState() {
        depositOpsRepository.aggregates = List.of(new DepositAggregateView(
                "USDT-TRC20",
                3L,
                new BigDecimal("150.00"),
                2L,
                new BigDecimal("120.00")));
        configFacade.values.put("finance.topup.channel.trc20.enabled", "false");
        depositOpsRepository.binRows = List.of(new DepositBinRiskView(
                "bin-4716", "BIN · 自动锁", 8L, true, "2026-07-21 00:00 到期", false));

        ApiResult<Map<String, Object>> result = service.topupOverview();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData())
                .containsEntry("ledgerCount", 2L)
                .containsEntry("diffCount", 1);
        assertThat(result.getData().get("channels").toString()).contains("USDT-TRC20").contains("false");
        assertThat(result.getData().get("bins").toString()).contains("bin-4716");
    }

    @Test
    void topupOverviewDoesNotCreateFallbackBusinessRowsWhenDatabaseIsEmpty() {
        ApiResult<Map<String, Object>> result = service.topupOverview();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("ledgerCount", 0L);
        assertThat(result.getData().get("reconciliation")).asList().isEmpty();
    }

    @Test
    void topupOverviewMergesProviderAndLedgerAliasesIntoOneCanonicalReconciliationRow() {
        depositOpsRepository.aggregates = List.of(
                new DepositAggregateView("trc20", 3L, new BigDecimal("150.00"), 0L, BigDecimal.ZERO),
                new DepositAggregateView("USDT-TRC20", 0L, BigDecimal.ZERO, 2L, new BigDecimal("120.00")));

        ApiResult<Map<String, Object>> result = service.topupOverview();

        assertThat(result.getCode()).isZero();
        @SuppressWarnings("unchecked")
        List<ffdd.opsconsole.finance.domain.DepositReconciliationRowView> rows =
                (List<ffdd.opsconsole.finance.domain.DepositReconciliationRowView>) result.getData().get("reconciliation");
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.channel()).isEqualTo("USDT-TRC20");
            assertThat(row.providerCount()).isEqualTo(3L);
            assertThat(row.providerAmount()).isEqualByComparingTo("150.00");
            assertThat(row.ledgerCount()).isEqualTo(2L);
            assertThat(row.ledgerAmount()).isEqualByComparingTo("120.00");
            assertThat(row.diffAmount()).isEqualByComparingTo("30.00");
        });
    }

    @Test
    void disabledReadTimeSeedsDoNotSeedTopupFallbackData() {
        OpsFinanceService realOnlyService = service(OpsReadTimeSeedPolicy.disabledForDirectConstruction());

        ApiResult<Map<String, Object>> result = realOnlyService.topupOverview();

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).containsEntry("ledgerCount", 0L);
        assertThat(result.getData().get("reconciliation")).asList().isEmpty();
    }

    @Test
    void topupChannelWriteRequiresIdempotencyAndReason() {
        TopupCommandRequest request = new TopupCommandRequest(null, false, "pause incident channel", "superadmin");

        ApiResult<Map<String, Object>> missingIdem = service.updateTopupChannelEnabled("trc20", null, request);
        ApiResult<Map<String, Object>> missingReason = service.updateTopupChannelEnabled(
                "trc20",
                "idem-d1",
                new TopupCommandRequest(null, false, "", "superadmin"));

        assertThat(missingIdem.getCode()).isEqualTo(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus());
        assertThat(missingReason.getCode()).isEqualTo(OpsErrorCode.REASON_REQUIRED.httpStatus());
    }

    @Test
    void d1MissingBusinessValuesReturnValidationInsteadOfThrowingServerErrors() {
        TopupCommandRequest validReasonOnly = new TopupCommandRequest(null, null, "approved operational request", "superadmin");

        assertThat(service.switchTopupPsp("idem-empty-psp", validReasonOnly).getMessage()).isEqualTo("PSP_REQUIRED");
        assertThat(service.createTopupBinLock("idem-empty-bin", validReasonOnly).getMessage()).isEqualTo("BIN_SEGMENT_REQUIRED");
        assertThat(service.refundTopupChargeback(
                null,
                "idem-empty-chargeback",
                new TopupCommandRequest(null, null, null, null, null, "PROOF-1", true,
                        "approved operational request", "superadmin")).getMessage())
                .isEqualTo("CHARGEBACK_CASE_REQUIRED");
    }

    @Test
    void topupChannelWriteRejectsReasonShorterThanEightCharacters() {
        ApiResult<Map<String, Object>> result = service.updateTopupChannelEnabled(
                "trc20",
                "idem-d1-short-reason",
                new TopupCommandRequest(null, false, "short", "forged-client-actor"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.REASON_REQUIRED.httpStatus());
        assertThat(configFacade.values).doesNotContainKey("finance.topup.channel.trc20.enabled");
    }

    @Test
    void topupAllStatusDoesNotSilentlyFilterToConfirmedRows() {
        service.topupFlows("", null, null, 1, 20);

        assertThat(depositOpsRepository.lastFlowStatuses).isEmpty();
    }

    @Test
    void topupOverviewUsesDocumentedDefaultsWhenConfigIsAbsentOrMalformed() {
        configFacade.values.put("finance.topup.card.cardRetryLimit", "not-a-number");

        ApiResult<Map<String, Object>> result = service.topupOverview();

        assertThat(result.getData()).containsEntry("primaryPsp", "Checkout.com");
        assertThat(result.getData().get("channels").toString())
                .contains("1 USDT 固定手续费")
                .contains("$10")
                .contains("银行卡支付")
                .doesNotContain("国际卡");
        assertThat(result.getData().get("cardParams").toString())
                .contains("同卡 24 小时失败次数上限")
                .contains("5");
    }

    @Test
    void topupOverviewRetiresCardAndPreservesTheBankCardAndUsdtRails() {
        ApiResult<Map<String, Object>> result = service.topupOverview();

        @SuppressWarnings("unchecked")
        List<ffdd.opsconsole.finance.domain.DepositChannelView> channels =
                (List<ffdd.opsconsole.finance.domain.DepositChannelView>) result.getData().get("channels");

        assertThat(channels).extracting(ffdd.opsconsole.finance.domain.DepositChannelView::code)
                .containsExactly("trc20", "bep20", "erc20", "vietqr");
        assertThat(channels).filteredOn(channel -> "vietqr".equals(channel.code())).singleElement().satisfies(channel ->
                assertThat(channel.maxAmountValue()).isNull());
    }

    @Test
    void retiredCardCannotBeReenabledThroughTheAdminCommand() {
        var result = service.updateTopupChannelEnabled("card", "retired-card-enable",
                new TopupCommandRequest(null, true, "historical rail", "superadmin"));
        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getMessage()).isEqualTo("CARD_TOPUP_CHANNEL_RETIRED");
        assertThat(configFacade.values).doesNotContainKey("finance.topup.channel.card.enabled");
    }

    @Test
    void topupOverviewFailsClosedWhenActiveUsdtFeeValueOrUnitIsMalformed() {
        configFacade.values.put("finance.topup.channel.bep20.fee", "not-a-number");

        ApiResult<Map<String, Object>> invalidValue = service.topupOverview();

        assertThat(invalidValue.getCode()).isEqualTo(503);
        assertThat(invalidValue.getMessage()).isEqualTo("D1_TOPUP_CONFIG_INVALID");
        assertThat(invalidValue.getData()).isNull();

        configFacade.values.put("finance.topup.channel.bep20.fee", "1");
        configFacade.values.put("finance.topup.channel.bep20.fee_unit", "VND");

        ApiResult<Map<String, Object>> invalidUnit = service.topupOverview();

        assertThat(invalidUnit.getCode()).isEqualTo(503);
        assertThat(invalidUnit.getMessage()).isEqualTo("D1_TOPUP_CONFIG_INVALID");
        assertThat(invalidUnit.getData()).isNull();
    }

    @Test
    void topupOverviewFailsClosedWhenStoredValuesExceedTheWritableBounds() {
        configFacade.values.put("finance.topup.channel.bep20.fee", "999");
        assertThat(service.topupOverview()).satisfies(result -> {
            assertThat(result.getCode()).isEqualTo(503);
            assertThat(result.getMessage()).isEqualTo("D1_TOPUP_CONFIG_INVALID");
        });

        configFacade.values.put("finance.topup.channel.bep20.fee", "1");
        configFacade.values.put("finance.topup.channel.bep20.min_amount", "100001");
        assertThat(service.topupOverview()).satisfies(result -> {
            assertThat(result.getCode()).isEqualTo(503);
            assertThat(result.getMessage()).isEqualTo("D1_TOPUP_CONFIG_INVALID");
        });

        configFacade.values.put("finance.topup.channel.bep20.min_amount", "10");
        configFacade.values.put("finance.topup.channel.bep20.fee", "101");
        assertThat(service.topupOverview()).satisfies(result -> {
            assertThat(result.getCode()).isEqualTo(503);
            assertThat(result.getMessage()).isEqualTo("D1_TOPUP_CONFIG_INVALID");
        });
    }

    @Test
    void cardMaximumWriteUsesCompareAndSetAndCannotCrossTheMinimum() {
        TopupCommandRequest valid = new TopupCommandRequest(
                null, null, new BigDecimal("4500"), "USD", null, null, null,
                "5000", "tighten card transaction cap", "superadmin");
        ApiResult<Map<String, Object>> updated =
                service.updateTopupChannelMaxAmount("card", "idem-d1-card-max", valid);

        assertThat(updated.getCode()).isZero();
        assertThat(configFacade.values)
                .containsEntry("finance.topup.channel.card.max_amount", "4500")
                .containsEntry("finance.topup.channel.card.max_amount_unit", "USD");

        TopupCommandRequest belowMinimum = new TopupCommandRequest(
                null, null, new BigDecimal("20"), "USD", null, null, null,
                "4500", "invalid cap below minimum", "superadmin");
        ApiResult<Map<String, Object>> rejected =
                service.updateTopupChannelMaxAmount("card", "idem-d1-card-max-low", belowMinimum);
        assertThat(rejected.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(rejected.getMessage()).isEqualTo("TOPUP_CHANNEL_AMOUNT_RANGE_INVALID");
        assertThat(configFacade.values).containsEntry("finance.topup.channel.card.max_amount", "4500");
    }

    @Test
    void topupNumericConfigurationRejectsFreeTextAndOutOfRangeValues() {
        ApiResult<Map<String, Object>> freeTextFee = service.updateTopupChannelFee(
                "card", "idem-d1-fee-text",
                new TopupCommandRequest("cheap", null, "valid operational reason", "superadmin"));
        ApiResult<Map<String, Object>> zeroMinimum = service.updateTopupChannelMinAmount(
                "card", "idem-d1-min-zero",
                new TopupCommandRequest(
                        null, null, BigDecimal.ZERO, "USD", null, null, null,
                        "30", "zero minimum must fail closed", "superadmin"));
        ApiResult<Map<String, Object>> invalidRetryLimit = service.updateTopupCardRiskParam(
                "cardRetryLimit", "idem-d1-retry-range",
                new TopupCommandRequest("999", null, "valid operational reason", "superadmin"));

        assertThat(freeTextFee.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(zeroMinimum.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(invalidRetryLimit.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(configFacade.values).doesNotContainKeys(
                "finance.topup.channel.card.fee",
                "finance.topup.channel.card.min_amount",
                "finance.topup.card.cardRetryLimit");
    }

    @Test
    void topupStructuredNumericConfigurationPersistsCanonicalValueAndUnit() {
        TopupCommandRequest request = new TopupCommandRequest(
                null, null, new BigDecimal("3.25"), "PERCENT", null, null, null,
                "3.5", "approved card fee update", "forged-client-actor");

        ApiResult<Map<String, Object>> result = service.updateTopupChannelFee("card", "idem-d1-fee-structured", request);

        assertThat(result.getCode()).isZero();
        assertThat(configFacade.values)
                .containsEntry("finance.topup.channel.card.fee", "3.25")
                .containsEntry("finance.topup.channel.card.fee_unit", "PERCENT");
        verify(idempotencyService).execute(
                org.mockito.ArgumentMatchers.eq("D1_TOPUP_CHANNEL_FEE_CARD"),
                org.mockito.ArgumentMatchers.eq("idem-d1-fee-structured"),
                anyString(),
                org.mockito.ArgumentMatchers.eq(ApiResult.class),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reconciliationWriteoffRequiresMethodEvidenceAndRealDifference() {
        depositOpsRepository.aggregates = List.of(new DepositAggregateView(
                "USDT-TRC20", 2L, new BigDecimal("100"), 1L, new BigDecimal("60")));
        TopupCommandRequest missingEvidence = new TopupCommandRequest(
                null, null, null, null, "CONFIRM_EXCEPTION", null, null,
                "approved mismatch handling", "superadmin");

        ApiResult<Map<String, Object>> rejected = service.writeoffTopupReconciliation(
                "trc20", "idem-d1-recon-missing", missingEvidence);
        ApiResult<Map<String, Object>> accepted = service.writeoffTopupReconciliation(
                "trc20", "idem-d1-recon-ok",
                new TopupCommandRequest(
                        null, null, null, null, "CONFIRM_EXCEPTION", "PSP-STMT-20260720-01", null,
                        "approved mismatch handling", "superadmin"));

        assertThat(rejected.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(accepted.getCode()).isZero();
        assertThat(depositOpsRepository.lastWriteoffMethod).isEqualTo("CONFIRM_EXCEPTION");
        assertThat(depositOpsRepository.lastWriteoffEvidenceRef).isEqualTo("PSP-STMT-20260720-01");
    }

    @Test
    void chargebackRecoveryRequiresEvidenceAndDelegatesAtomicLedgerClosure() {
        depositOpsRepository.chargeback = new DepositChargebackView(
                "CB-100", 42L, "usr_42", new BigDecimal("100.00"), new BigDecimal("3.50"), "fraud", "已入账",
                "CHARGEBACK", LocalDateTime.now().minusHours(1), LocalDateTime.now());
        depositOpsRepository.recoveryResult = new TopupChargebackRecoveryResult(
                new BigDecimal("80.00"), new BigDecimal("20.00"), new BigDecimal("3.50"),
                new BigDecimal("0.00"), "PARTIAL_ANOMALY", "D1-CB-CB-100", "RSK-CB-100");

        ApiResult<Map<String, Object>> rejected = service.refundTopupChargeback(
                "CB-100", "idem-d1-cb-no-proof",
                new TopupCommandRequest(null, null, null, null, null, null, false,
                        "approved recovery request", "superadmin"));
        ApiResult<Map<String, Object>> accepted = service.refundTopupChargeback(
                "CB-100", "idem-d1-cb-ok",
                new TopupCommandRequest(null, null, null, null, null, "DISPUTE-PROOF-100", true,
                        "approved recovery request", "superadmin"));

        assertThat(rejected.getCode()).isEqualTo(OpsErrorCode.VALIDATION_FAILED.httpStatus());
        assertThat(accepted.getCode()).isZero();
        assertThat(depositOpsRepository.lastRecoveryCommand.caseNo()).isEqualTo("CB-100");
        assertThat(depositOpsRepository.lastRecoveryCommand.feeBufferRequired()).isEqualByComparingTo("3.500000");
        assertThat(depositOpsRepository.lastRecoveryCommand.evidenceRef()).isEqualTo("DISPUTE-PROOF-100");
    }

    @Test
    void legacyStatusOnlyChargebackRemainsRecoverableThroughTheAtomicClosure() {
        depositOpsRepository.chargeback = new DepositChargebackView(
                "CB-LEGACY", 42L, "usr_42", new BigDecimal("100.00"), new BigDecimal("3.50"),
                "legacy status-only refund", "已入账", "CHARGEBACK_REFUNDED",
                LocalDateTime.now().minusDays(1), LocalDateTime.now());
        depositOpsRepository.recoveryResult = new TopupChargebackRecoveryResult(
                new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("3.50"),
                BigDecimal.ZERO, "RECOVERED", "D1-CB-CB-LEGACY", null);

        ApiResult<Map<String, Object>> result = service.refundTopupChargeback(
                "CB-LEGACY", "idem-d1-cb-legacy",
                new TopupCommandRequest(null, null, null, null, null, "LEGACY-DISPUTE-PROOF", true,
                        "complete legacy atomic recovery", "superadmin"));

        assertThat(result.getCode()).isZero();
        assertThat(depositOpsRepository.lastRecoveryCommand.caseNo()).isEqualTo("CB-LEGACY");
    }

    @Test
    void chargebackRecoveryRejectsCaseWithoutOriginalD4CreditEntry() {
        depositOpsRepository.chargeback = new DepositChargebackView(
                "CB-NO-LEDGER", 42L, "usr_42", new BigDecimal("100.00"), new BigDecimal("3.50"), "fraud", "未找到入账分录",
                "CHARGEBACK", LocalDateTime.now().minusHours(1), LocalDateTime.now());

        ApiResult<Map<String, Object>> result = service.refundTopupChargeback(
                "CB-NO-LEDGER", "idem-d1-cb-no-ledger",
                new TopupCommandRequest(null, null, null, null, null, "DISPUTE-PROOF-100", true,
                        "approved recovery request", "superadmin"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus());
        assertThat(result.getMessage()).isEqualTo("CHARGEBACK_LEDGER_ENTRY_NOT_FOUND");
        assertThat(depositOpsRepository.lastRecoveryCommand).isNull();
    }

    @Test
    void topupChannelWritePersistsConfigAndAudits() {
        TopupCommandRequest request = new TopupCommandRequest(
                null, false, null, null, null, null, null, "true", "pause incident channel", "superadmin");

        ApiResult<Map<String, Object>> result = service.updateTopupChannelEnabled("trc20", "idem-d1", request);

        assertThat(result.getCode()).isZero();
        assertThat(configFacade.values).containsEntry("finance.topup.channel.trc20.enabled", "false");
        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D1_TOPUP_CHANNEL_STATUS_CHANGED");
        assertThat(detailMap(captor.getValue().getDetail())).containsEntry("idempotencyKey", "idem-d1");
    }

    @Test
    void withdrawalsPassesServerSideAmountAndRiskFiltersToRepository() {
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");

        ApiResult<PageResult<WithdrawalOrderView>> result = service.withdrawals(
                new WithdrawalQueryRequest("REVIEWING", 1001L, "WD", 2, 50, new BigDecimal("1000"), new BigDecimal("5000"), 70));

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastStatusFilter).isEqualTo("REVIEW_PENDING");
        assertThat(withdrawalRepository.lastUserIdFilter).isEqualTo(1001L);
        assertThat(withdrawalRepository.lastKeywordFilter).isEqualTo("WD");
        assertThat(withdrawalRepository.lastMinAmountFilter).isEqualByComparingTo("1000");
        assertThat(withdrawalRepository.lastMaxAmountFilter).isEqualByComparingTo("5000");
        assertThat(withdrawalRepository.lastMinRiskScoreFilter).isEqualTo(70);
    }

    @Test
    void withdrawalsNormalizesReversedAmountRangeBeforeRepositoryQuery() {
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING");

        ApiResult<PageResult<WithdrawalOrderView>> result = service.withdrawals(
                new WithdrawalQueryRequest("REVIEWING", null, null, 1, 20, new BigDecimal("5000"), new BigDecimal("1000"), null));

        assertThat(result.getCode()).isZero();
        assertThat(withdrawalRepository.lastMinAmountFilter).isEqualByComparingTo("1000");
        assertThat(withdrawalRepository.lastMaxAmountFilter).isEqualByComparingTo("5000");
    }

    @Test
    void withdrawalsDoesNotCreateFallbackBusinessRowsWhenDatabaseIsEmpty() {
        ApiResult<PageResult<WithdrawalOrderView>> result = service.withdrawals(
                new WithdrawalQueryRequest(null, null, null, 1, 20, null, null, null));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().getTotal()).isZero();
        assertThat(result.getData().getRecords()).isEmpty();
    }

    @Test
    void disabledReadTimeSeedsDoNotSeedWithdrawalFallbackData() {
        OpsFinanceService realOnlyService = service(OpsReadTimeSeedPolicy.disabledForDirectConstruction());

        ApiResult<PageResult<WithdrawalOrderView>> result = realOnlyService.withdrawals(
                new WithdrawalQueryRequest(null, null, null, 1, 20, null, null, null));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().getTotal()).isZero();
        assertThat(result.getData().getRecords()).isEmpty();
    }

    @Test
    void withdrawalsKeepsExistingFinalRowsWithoutCreatingActionableFallbackRows() {
        withdrawalRepository.order = withdrawal("WD-FINAL-1", "SUCCESS");

        ApiResult<PageResult<WithdrawalOrderView>> result = service.withdrawals(
                new WithdrawalQueryRequest(null, null, null, 1, 20, null, null, null));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().getRecords())
                .extracting(WithdrawalOrderView::status)
                .containsExactly("SUCCESS");
    }

    @Test
    void withdrawalsDoesNotSeedWhenOnlyRealFinalRowsExist() {
        withdrawalRepository.order = withdrawal("WD-REAL-1", "SUCCESS");

        ApiResult<PageResult<WithdrawalOrderView>> result = service.withdrawals(
                new WithdrawalQueryRequest(null, null, null, 1, 20, null, null, null));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().getRecords())
                .extracting(WithdrawalOrderView::withdrawalNo)
                .containsExactly("WD-REAL-1");
    }

    @Test
    void expiredFrozenLifecycleReturnsToReviewQueueWithAuditAndA4Event() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-DUE-1", "FROZEN"), dueAt, "finance:oncall", "SEVEN_DAYS");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-DUE-1");

        int released = service.releaseExpiredD2Lifecycles(LocalDateTime.now());

        assertThat(released).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        ArgumentCaptor<AuditLogWriteRequest> audit = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(audit.capture());
        assertThat(audit.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_DUE");
        assertThat(detailMap(audit.getValue().getDetail()))
                .containsEntry("from", "FROZEN")
                .containsEntry("to", "REVIEW_PENDING")
                .containsEntry("owner", "finance:oncall")
                .containsEntry("period", "SEVEN_DAYS");
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL"),
                org.mockito.ArgumentMatchers.eq("WD-DUE-1"),
                org.mockito.ArgumentMatchers.eq("withdraw.review_due"),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void expiredExtendedHoldReturnsToReviewQueueWithAuditAndA4Event() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-DUE-HOLD-1", "EXTENDED_HOLD"), dueAt, "risk:oncall", "SEVEN_DAYS");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-DUE-HOLD-1");

        int released = service.releaseExpiredD2Lifecycles(LocalDateTime.now());

        assertThat(released).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        ArgumentCaptor<AuditLogWriteRequest> audit = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(audit.capture());
        assertThat(audit.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_DUE");
        assertThat(detailMap(audit.getValue().getDetail()))
                .containsEntry("from", "EXTENDED_HOLD")
                .containsEntry("to", "REVIEW_PENDING")
                .containsEntry("owner", "risk:oncall")
                .containsEntry("period", "SEVEN_DAYS");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL"),
                org.mockito.ArgumentMatchers.eq("WD-DUE-HOLD-1"),
                org.mockito.ArgumentMatchers.eq("withdraw.review_due"),
                payload.capture());
        assertThat(payload.getValue())
                .containsEntry("lifecycle_owner", "risk:oncall")
                .containsEntry("review_at", dueAt)
                .containsEntry("freeze_period", "SEVEN_DAYS")
                .containsEntry("operator", "system:d2-scheduler");
    }

    @Test
    void expiredH1FastTrackRechecksAllGatesThenAutoApprovesWithCanonicalEvent() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-H1-FAST-1", "EXTENDED_HOLD"), dueAt, "H1_PHASE_COOLDOWN", "H1:M3:P2");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-H1-FAST-1");

        int released = service.releaseExpiredD2Lifecycles(LocalDateTime.now());

        assertThat(released).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL"),
                org.mockito.ArgumentMatchers.eq("WD-H1-FAST-1"),
                org.mockito.ArgumentMatchers.eq("withdraw.approved"),
                payload.capture());
        assertThat(payload.getValue()).containsOnlyKeys(
                "withdrawal_id", "amount", "currency", "state", "reason",
                "address_hash", "risk_score", "operator");
        verify(treasuryLedgerRepository, org.mockito.Mockito.times(1)).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.eq("WD-H1-FAST-1"),
                org.mockito.ArgumentMatchers.eq(new BigDecimal("100.00")),
                org.mockito.ArgumentMatchers.eq("H1_COOLDOWN_FAST_TRACK_APPROVED"),
                org.mockito.ArgumentMatchers.eq("system:d2-scheduler"),
                org.mockito.ArgumentMatchers.eq("d2-lifecycle:WD-H1-FAST-1:review-passed"));
    }

    private void prepareZeroDayBankOrder() {
        configFacade.values.put("withdrawal.strong_review_threshold_usdt", "1000");
        configFacade.values.put("withdrawal.daily_count_limit", "10");
        when(growthRhythmFacade.snapshot()).thenReturn(new GrowthRhythmSnapshot(
                12,3,"P2",0,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ZERO,0,
                new BigDecimal("5000"),BigDecimal.ONE,false,List.of("H1"),true,List.of()));
        var now = LocalDateTime.now();
        var base = new WithdrawalOrderView(1L,1001L,"WD-BANK-ZERO","USDT","BANK-VND",
                new BigDecimal("30"),BigDecimal.ONE,"BANK-VND:BNK-fixture",null,null,"EXTENDED_HOLD",
                null,null,null,null,0,null,null,null,now,now,"U00001001","fixture","***","ACTIVE",3,"","",1,"","");
        withdrawalRepository.order = withLifecycle(base, now.minusSeconds(1), "H1_ZERO_DAY_AUTO_REVIEW", "H1:M3:P2");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-BANK-ZERO");
        when(appWithdrawalMapper.lockActiveUser(1001L)).thenReturn(1001L);
        when(bankWithdrawalMapper.lockOrder("WD-BANK-ZERO")).thenReturn(
                new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Order("WD-BANK-ZERO","BQ-zero",1001L,"READY",null,null,null));
        when(bankWithdrawalMapper.quote("BQ-zero")).thenReturn(
                new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Quote("BQ-zero",1001L,"BNK-fixture",0L,"","****6789","cipher",
                        new BigDecimal("30"),BigDecimal.ONE,new BigDecimal("29"),new BigDecimal("25000"),new BigDecimal("725000"),1L,"d5",now,now.plusMinutes(5),"WD-BANK-ZERO"));
        when(bankWithdrawalMapper.lockBeneficiary(1001L)).thenReturn(
                new ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Beneficiary(1001L,"BNK-fixture","","****6789","cipher",now,now,0L));
        when(bankWithdrawalMapper.approveRisk(anyString(),anyString())).thenReturn(1);
    }

    @Test void zeroDayBankAutoApprovalPersistsRiskWithoutDebitingReserveWhileIgnoringOnlyTimeWhenDisabled() {
        prepareZeroDayBankOrder();
        when(riskTimePolicy.enabled()).thenReturn(false);
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(),anyString(),org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(new WithdrawalRiskFacts("U00001001",1,new BigDecimal("30"),90,"normal",3,"k4-v1",LocalDateTime.now().plusHours(8),40,70,85));
        assertThat(service.releaseExpiredD2Lifecycles(LocalDateTime.now())).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        verify(bankWithdrawalMapper).approveRisk(org.mockito.ArgumentMatchers.eq("WD-BANK-ZERO"),anyString());
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        verify(treasuryLedgerRepository,org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.eq("WD-BANK-ZERO"),org.mockito.ArgumentMatchers.eq(new BigDecimal("30")),anyString(),anyString(),anyString());
    }

    @Test void zeroDayBankStillHonorsRiskFreezeAndRecipientSnapshot() {
        prepareZeroDayBankOrder();
        when(riskTimePolicy.enabled()).thenReturn(false);
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any())).thenReturn(new WithdrawalRiskDecision("freeze",null,null,List.of()));
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("FROZEN");
        verify(bankWithdrawalMapper,org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
        prepareZeroDayBankOrder();
        when(bankWithdrawalMapper.lockBeneficiary(1001L)).thenReturn(null);
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        verify(bankWithdrawalMapper,org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
    }

    @Test void zeroDayBankStillRequiresRealRiskEvidence() {
        prepareZeroDayBankOrder();
        when(riskTimePolicy.enabled()).thenReturn(false);
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(),anyString(),org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(null);
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        verify(bankWithdrawalMapper,org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
    }

    @Test void zeroDayBankStillRequiresCoverageAndCurrentStrongReviewThreshold() {
        prepareZeroDayBankOrder();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("80"),new BigDecimal("100"));
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        verify(bankWithdrawalMapper,org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
        org.mockito.Mockito.verifyNoInteractions(treasuryLedgerRepository);
        prepareZeroDayBankOrder();
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(new BigDecimal("120"),new BigDecimal("100"));
        configFacade.values.put("withdrawal.strong_review_threshold_usdt", "20");
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        verify(bankWithdrawalMapper,org.mockito.Mockito.never()).approveRisk(anyString(),anyString());
    }

    @Test void dailyLimitUsesBusinessDateOrdinalRatherThanPriorDayVelocity() {
        prepareZeroDayBankOrder();
        when(appWithdrawalMapper.businessDayOrdinal(1001L,"WD-BANK-ZERO")).thenReturn(6);
        when(appWithdrawalMapper.withdrawalRiskFacts(org.mockito.ArgumentMatchers.anyLong(),anyString(),org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new WithdrawalRiskFacts("U00001001",11,new BigDecimal("330"),90,"normal",3,"k4-v1",LocalDateTime.now(),40,70,85));
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        prepareZeroDayBankOrder();
        when(appWithdrawalMapper.businessDayOrdinal(1001L,"WD-BANK-ZERO")).thenReturn(11);
        service.releaseExpiredD2Lifecycles(LocalDateTime.now());
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
    }

    @Test
    void developmentDueTriggerUsesTheRealH1DecisionAndAuditsTheAuthenticatedOperator() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-H1-DEV-DUE-1", "EXTENDED_HOLD"),
                dueAt, "H1_PHASE_COOLDOWN", "H1:M3:P2");

        OpsFinanceService.D2LifecycleReleaseResult result = service.releaseDueD2Lifecycle(
                "WD-H1-DEV-DUE-1",
                LocalDateTime.now(),
                "d2-tester",
                "DEVELOPMENT_SIMULATED_DUE",
                "开发验收模拟冷却到期");

        assertThat(result).isEqualTo(OpsFinanceService.D2LifecycleReleaseResult.RELEASED);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PASSED");
        ArgumentCaptor<AuditLogWriteRequest> audit = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(audit.capture());
        assertThat(audit.getValue().getActorUsername()).isEqualTo("d2-tester");
        assertThat(detailMap(audit.getValue().getDetail()))
                .containsEntry("trigger", "DEVELOPMENT_SIMULATED_DUE")
                .containsEntry("operatorReason", "开发验收模拟冷却到期")
                .containsEntry("to", "REVIEW_PASSED");
        verify(treasuryLedgerRepository).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.eq("WD-H1-DEV-DUE-1"),
                org.mockito.ArgumentMatchers.eq(new BigDecimal("100.00")),
                org.mockito.ArgumentMatchers.eq("H1_COOLDOWN_FAST_TRACK_APPROVED"),
                org.mockito.ArgumentMatchers.eq("d2-tester"),
                org.mockito.ArgumentMatchers.eq("d2-lifecycle:WD-H1-DEV-DUE-1:review-passed"));
    }

    @Test
    void developmentDueTriggerStopsAtTheCanonicalA2LockWithoutAnyMoneyOrEventWrite() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-H1-DEV-A2-LOCKED", "EXTENDED_HOLD"),
                dueAt, "H1_PHASE_COOLDOWN", "H1:M3:P2");
        when(lockMapper.countActiveByTarget("D", "withdrawal", "WD-H1-DEV-A2-LOCKED")).thenReturn(1);

        OpsFinanceService.D2LifecycleReleaseResult result = service.releaseDueD2Lifecycle(
                "WD-H1-DEV-A2-LOCKED",
                LocalDateTime.now(),
                "d2-tester",
                "DEVELOPMENT_SIMULATED_DUE",
                "开发验收模拟冷却到期");

        assertThat(result).isEqualTo(OpsFinanceService.D2LifecycleReleaseResult.LOCKED);
        assertThat(withdrawalRepository.lastStatus).isNull();
        verify(auditLogService, org.mockito.Mockito.never())
                .recordRequired(org.mockito.ArgumentMatchers.any());
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
        verify(eventOutboxService, org.mockito.Mockito.never()).publish(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void expiredH1FastTrackReturnsToManualReviewWhenCoverageIsUnavailable() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-H1-B1-UNAVAILABLE", "EXTENDED_HOLD"),
                dueAt, "H1_PHASE_COOLDOWN", "H1:M3:P2");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-H1-B1-UNAVAILABLE");
        coverageFacade.snapshot = new TreasuryCoverageSnapshot(BigDecimal.ZERO, BigDecimal.ZERO, false);

        int released = service.releaseExpiredD2Lifecycles(LocalDateTime.now());

        assertThat(released).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
        assertThat(withdrawalRepository.lastFailureReason).isEqualTo("COVERAGE_UNAVAILABLE");
        verify(treasuryLedgerRepository, org.mockito.Mockito.never()).recordWithdrawalReserve(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void expiredH1FastTrackReturnsToManualReviewWhenCurrentK3NoLongerPasses() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1);
        withdrawalRepository.order = withLifecycle(
                withdrawal("WD-H1-CURRENT-MANUAL", "EXTENDED_HOLD"),
                dueAt, "H1_PHASE_COOLDOWN", "H1:M3:P2");
        withdrawalRepository.expiredLifecycleNos = List.of("WD-H1-CURRENT-MANUAL");
        when(withdrawalRiskRuleFacade.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new WithdrawalRiskDecision("manual", "K3-VELOCITY", "velocity", List.of()));

        int released = service.releaseExpiredD2Lifecycles(LocalDateTime.now());

        assertThat(released).isEqualTo(1);
        assertThat(withdrawalRepository.lastStatus).isEqualTo("REVIEW_PENDING");
    }

    @Test
    void sentWithdrawalClosesOnceWithChainProofAuditAndA4Fact() {
        withdrawalRepository.order = withdrawal("WD-CONFIRM-1", "SENT");

        ApiResult<WithdrawalOrderView> result = service.confirmWithdrawal(
                "WD-CONFIRM-1",
                "confirm-idempotency-key",
                new WithdrawalConfirmationRequest(
                        "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                        "finance-admin",
                        "链上回执已达到最终确认数"));

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().status()).isEqualTo("CONFIRMED");
        assertThat(result.getData().chainTxHash())
                .isEqualTo("0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        assertThat(result.getData().completedAt()).isNotNull();
        assertThat(withdrawalRepository.lastStatus).isEqualTo("CONFIRMED");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(eventOutboxService).publish(
                org.mockito.ArgumentMatchers.eq("WITHDRAWAL"),
                org.mockito.ArgumentMatchers.eq("WD-CONFIRM-1"),
                org.mockito.ArgumentMatchers.eq("withdraw.confirmed"),
                payload.capture());
        assertThat(payload.getValue())
                .containsEntry("state", "CONFIRMED")
                .containsEntry(
                        "chain_tx_hash",
                        "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        ArgumentCaptor<AuditLogWriteRequest> audit = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(audit.capture());
        assertThat(audit.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_CHAIN_CONFIRMED");
        verify(withdrawalPayoutFinalizer).settleManualConfirmation(eq("WD-CONFIRM-1"),
                eq(result.getData().userId()),eq(result.getData().amount()),eq(result.getData().nexBurned()),any(LocalDateTime.class));
    }

    @Test void manualConfirmationUsesOneWholeSecondForOrderCashAuditAndEvent() {
        Clock clock=Clock.fixed(Instant.parse("2026-10-13T12:47:34.900Z"),
                ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
        LocalDateTime expected=LocalDateTime.now(clock).withNano(0);
        withdrawalRepository.order=withdrawal("WD-SECOND","SENT");
        var result=service(OpsReadTimeSeedPolicy.enabledForDirectConstruction(),clock).confirmWithdrawal(
                "WD-SECOND","confirm-whole-second",new WithdrawalConfirmationRequest(
                        "0x0123456789abcdef0123456789abcdef","finance-admin","复核该笔提现链上结果"));
        assertThat(result.getCode()).isZero();
        assertThat(result.getData().completedAt()).isEqualTo(expected);
        verify(withdrawalPayoutFinalizer).settleManualConfirmation(eq("WD-SECOND"),eq(result.getData().userId()),
                eq(result.getData().amount()),eq(result.getData().nexBurned()),eq(expected));
        ArgumentCaptor<AuditLogWriteRequest> audit=ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService).recordRequired(audit.capture());
        assertThat(audit.getValue().getDetail()).isInstanceOf(Map.class);
        assertThat(((Map<?,?>)audit.getValue().getDetail()).get("confirmedAt")).isEqualTo(expected);
        @SuppressWarnings("unchecked") ArgumentCaptor<Map<String,Object>> event=ArgumentCaptor.forClass(Map.class);
        verify(eventOutboxService).publish(eq("WITHDRAWAL"),eq("WD-SECOND"),eq("withdraw.confirmed"),event.capture());
        assertThat(event.getValue()).containsEntry("confirmed_at",expected);
    }

    @Test
    void confirmationFailsClosedBeforeTheWithdrawalWasSent() {
        withdrawalRepository.order = withdrawal("WD-CONFIRM-2", "REVIEW_PASSED");

        ApiResult<WithdrawalOrderView> result = service.confirmWithdrawal(
                "WD-CONFIRM-2",
                "confirm-idempotency-key",
                new WithdrawalConfirmationRequest(
                        "0xabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcd",
                        "finance-admin",
                        "链上回执已达到最终确认数"));

        assertThat(result.getCode()).isEqualTo(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus());
        assertThat(withdrawalRepository.lastStatus).isNull();
    }

    @Test void actualManualConfirmationClearsOnlyItsGrossAndReplayLeavesOtherOrderPending() {
        var f=new ManualCashFixture(true);
        assertThat(f.confirm().getCode()).isZero();
        assertThat(f.pending.get()).isEqualByComparingTo("100");
        assertThat(f.confirm().getCode()).isEqualTo(409);
        assertThat(f.pending.get()).isEqualByComparingTo("100");assertThat(f.receipts).hasSize(1);
        verify(f.cashMapper).settlePending(eq(1001L),eq(new BigDecimal("100.00")),any());
        verify(f.cashMapper,org.mockito.Mockito.never()).refundPending(any(),any(),any(),any());
    }
    @Test void actualManualConfirmationWithNoReservationPreservesOtherOrdersCash() {
        var f=new ManualCashFixture(false);
        assertThat(f.confirm().getCode()).isZero();
        assertThat(withdrawalRepository.order.status()).isEqualTo("CONFIRMED");
        assertThat(f.pending.get()).isEqualByComparingTo("200");assertThat(f.receipts).isEmpty();
        verify(f.cashMapper,org.mockito.Mockito.never()).settlePending(any(),any(),any());
    }
    @Test void actualManualConfirmationCashCasZeroRollsBackSentCas() {
        var f=new ManualCashFixture(true);
        when(f.cashMapper.settlePending(eq(1001L),any(),any())).thenReturn(0);
        org.assertj.core.api.Assertions.assertThatThrownBy(f::confirm).isInstanceOf(ffdd.opsconsole.shared.exception.BizException.class);
        f.assertRolledBack();
    }
    @Test void actualManualConfirmationAuditFailureRollsBackCashReceiptAndSentCas() {
        var f=new ManualCashFixture(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("audit unavailable")).when(auditLogService).recordRequired(any());
        org.assertj.core.api.Assertions.assertThatThrownBy(f::confirm).isInstanceOf(IllegalStateException.class).hasMessage("audit unavailable");
        f.assertRolledBack();
        verify(eventOutboxService,org.mockito.Mockito.never()).publish(anyString(),anyString(),anyString(),any());
    }
    private class ManualCashFixture {
        final ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper cashMapper=mock(ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper.class);
        final java.util.concurrent.atomic.AtomicReference<BigDecimal> pending=new java.util.concurrent.atomic.AtomicReference<>(new BigDecimal("200"));
        final List<String> receipts=new ArrayList<>();final OpsFinanceService transactional;
        ManualCashFixture(boolean reserved) {
            withdrawalRepository.order=withdrawal("WD-MANUAL","SENT");var original=withdrawalRepository.order;
            when(withdrawalFunds.hasCashReservation(eq("WD-MANUAL"),eq(1001L),any(),any())).thenReturn(reserved);
            when(cashMapper.lockCashCustomer(1001L)).thenReturn(1001L);
            when(cashMapper.settlePending(eq(1001L),any(),any())).thenAnswer(i->{pending.set(pending.get().subtract(i.getArgument(1)));return 1;});
            org.mockito.Mockito.doAnswer(i->{receipts.add(i.getArgument(1));return null;}).when(withdrawalFunds).confirmed(any(),anyString(),any());
            var finalizer=new WithdrawalPayoutFinalizer(cashMapper,auditLogService,mock(ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade.class),Clock.systemUTC(),withdrawalFunds, mock(ffdd.opsconsole.shared.outbox.EventOutboxService.class));
            var target=new OpsFinanceService(configFacade,growthRhythmFacade,emergencyRepository,coverageFacade,withdrawalRepository,
                    depositOpsRepository,mock(ffdd.opsconsole.finance.mapper.D1BankOrderMapper.class),riskOpsRepository,auditLogService,idempotencyService,OpsReadTimeSeedPolicy.enabledForDirectConstruction(),
                    lockMapper,disclosureGateFacade,treasuryLedgerRepository,finalizer,withdrawalFunds,eventOutboxService,operatorRoleResolver,
                    appWithdrawalMapper,withdrawalRiskRuleFacade,bankWithdrawalMapper,Clock.systemUTC(),riskTimePolicy, mock(ffdd.opsconsole.finance.cregis.CregisDepositPolicyService.class), mock(WithdrawalNetworkPolicy.class));
            transactional=WithdrawalCashClosureTest.transactionProxy(target,new WithdrawalCashClosureTest.MemoryTransactionManager(()->{},()->{
                pending.set(new BigDecimal("200"));receipts.clear();withdrawalRepository.order=original;withdrawalRepository.lastStatus=null;
            }));
        }
        ApiResult<WithdrawalOrderView> confirm(){return transactional.confirmWithdrawal("WD-MANUAL","manual-full-chain",
                new WithdrawalConfirmationRequest("0x0123456789abcdef0123456789abcdef","finance-admin","复核该笔提现链上结果"));}
        void assertRolledBack(){assertThat(pending.get()).isEqualByComparingTo("200");assertThat(receipts).isEmpty();
            assertThat(withdrawalRepository.order.status()).isEqualTo("SENT");assertThat(withdrawalRepository.lastStatus).isNull();}
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> detailMap(Object detail) {
        return (Map<String, Object>) detail;
    }

    private void seedCanonicalD5() {
        configFacade.values.put("withdrawal.daily_count_limit", "2");
        configFacade.values.put("withdrawal.max_balance_pct", "0.80");
        configFacade.values.put("withdrawal.fee_rate", "0.02");
        configFacade.values.put("withdrawal.fee_min_usdt", "0.50");
        configFacade.values.put("withdrawal.fee_max_usdt", "20.00");
        configFacade.values.put("withdrawal.nex_fee_offset_rate", "0.40");
        configFacade.values.put("withdrawal.network_confirm_fee_usd.trc20", "1.00");
        configFacade.values.put("withdrawal.network_confirm_fee_usd.bep20", "1.00");
        configFacade.values.put("withdrawal.network_confirm_fee_usd.erc20", "5.00");
        configFacade.values.put("withdrawal.trc20.enabled", "true");
        configFacade.values.put("withdrawal.bep20.enabled", "false");
        configFacade.values.put("withdrawal.erc20.enabled", "true");
        configFacade.values.put("withdrawal.small_amount_threshold_usd", "50");
        configFacade.values.put("withdrawal.payout_sla_hours", "24");
        configFacade.values.put("withdrawal.d5.version", "7");
        configFacade.values.put("growth.phase.withdraw_cooldown_days", "30");
        configFacade.values.put("growth.phase.withdraw_penalty_fee_rate", "0.20");
        configFacade.values.put("growth.phase.compliance_hold_enabled", "0");
        configFacade.values.put("H1.rhythm.totalMonths", "12");
        configFacade.values.put("H1.rhythm.currentMonth", "7");
        configFacade.values.put("growth.phase.current", "P3");
    }

    private WithdrawalLimitsUpdateRequest canonicalRequest(long version, String reason) {
        WithdrawalLimitsUpdateRequest request = new WithdrawalLimitsUpdateRequest();
        request.setExpectedVersion(version);
        request.setReason(reason);
        request.setOperator("superadmin");
        return request;
    }

    private void assertOverLimitReviewActionAudits(String action, String expectedStatus) {
        configFacade.values.put("withdrawal.daily_count_limit", "1");
        withdrawalRepository.order = withdrawal("WD-1", "REVIEWING", 2);
        WithdrawalReviewRequest request = new WithdrawalReviewRequest(action, "superadmin", "manual review");

        ApiResult<WithdrawalOrderView> result = service.reviewWithdrawal("WD-1", "idem-review", request);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData().status()).isEqualTo(expectedStatus);
        assertThat(withdrawalRepository.lastStatus).isEqualTo(expectedStatus);

        ArgumentCaptor<AuditLogWriteRequest> captor = ArgumentCaptor.forClass(AuditLogWriteRequest.class);
        verify(auditLogService, atLeastOnce()).recordRequired(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("D2_WITHDRAWAL_REVIEW_" + action);
        assertThat(captor.getValue().getResult()).isEqualTo("SUCCESS");
        assertThat(detailMap(captor.getValue().getDetail()))
                .containsEntry("fromStatus", "REVIEWING")
                .containsEntry("toStatus", expectedStatus)
                .containsEntry("withdrawalCount24h", 2)
                .containsEntry("dailyLimitCount", 1)
                .containsEntry("idempotencyKey", "idem-review");
    }

    private static WithdrawalOrderView withdrawal(String withdrawalNo, String status) {
        return withdrawal(withdrawalNo, status, 1);
    }

    private static WithdrawalOrderView withdrawal(String withdrawalNo, String status, Integer withdrawalCount24h) {
        return withdrawal(withdrawalNo, status, "ACTIVE", 42, "", withdrawalCount24h);
    }

    private static WithdrawalRiskFacts currentRiskFacts(Integer score) {
        return new WithdrawalRiskFacts(
                "U00001001", 1, new BigDecimal("100.00"), 90, "normal",
                score, "k4-v1", LocalDateTime.now(), 41, 73, 91);
    }

    private static WithdrawalOrderView withdrawal(String withdrawalNo, String status, BigDecimal amount) {
        return withdrawal(withdrawalNo, status, "ACTIVE", 42, "", "", 1, amount);
    }

    private static WithdrawalOrderView withdrawal(
            String withdrawalNo,
            String status,
            String userStatus,
            Integer riskScore,
            String hitRules,
            Integer withdrawalCount24h) {
        return withdrawal(withdrawalNo, status, userStatus, riskScore, hitRules, "", withdrawalCount24h);
    }

    private static WithdrawalOrderView withdrawal(
            String withdrawalNo,
            String status,
            String userStatus,
            Integer riskScore,
            String hitRules,
            String riskReason,
            Integer withdrawalCount24h) {
        return withdrawal(withdrawalNo, status, userStatus, riskScore, hitRules, riskReason, withdrawalCount24h, new BigDecimal("100.00"));
    }

    private static WithdrawalOrderView withdrawal(
            String withdrawalNo,
            String status,
            String userStatus,
            Integer riskScore,
            String hitRules,
            String riskReason,
            Integer withdrawalCount24h,
            BigDecimal amount) {
        return new WithdrawalOrderView(
                1L,
                1001L,
                withdrawalNo,
                "USDT",
                "USDT-TRC20",
                amount,
                new BigDecimal("1.00"),
                "Txxx",
                null,
                null,
                status,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                LocalDateTime.now(),
                LocalDateTime.now(),
                "U00001001",
                "测试用户",
                "138****0001",
                userStatus,
                riskScore,
                hitRules,
                riskReason,
                withdrawalCount24h,
                "",
                "");
    }

    private static WithdrawalOrderView withLifecycle(
            WithdrawalOrderView order,
            LocalDateTime holdUntil,
            String owner,
            String period) {
        return new WithdrawalOrderView(
                order.id(), order.userId(), order.withdrawalNo(), order.asset(), order.chain(), order.amount(), order.fee(),
                order.targetAddress(), order.riskDecisionId(), order.chainTxHash(), order.status(), order.chainSubmittedAt(),
                order.completedAt(), order.failedAt(), order.failureReason(), order.chainBroadcastAttempts(), order.nextBroadcastAt(),
                order.lastBroadcastError(), order.broadcastDeadAt(), order.createdAt(), order.updatedAt(), order.userNo(),
                order.nickname(), order.phoneMasked(), order.userStatus(), order.riskScore(), order.hitRules(),
                order.riskReason(), order.withdrawalCount24h(), order.statusHistory(), order.auditTrail(),
                null, null, null, null, null,
                new BigDecimal("0.01"), new BigDecimal("1.00"), new BigDecimal("0.40"), new BigDecimal("0.40"),
                new BigDecimal("0.40"), new BigDecimal("0.60"), order.amount().subtract(new BigDecimal("0.60")),
                "10.0.0", holdUntil, owner, period, "REVIEW_PASSED",
                "LOW", 41, 73, 91, "pass",
                order.networkFeeRate(), order.networkFeeMin(), order.networkFeeMax(), order.networkFee(),
                order.accountFreezeTakeover(), order.accountFreezeSource(), order.accountFreezeReason());
    }

    private static final class FakePlatformConfigFacade implements PlatformConfigFacade {
        private final Map<String, String> values = new LinkedHashMap<>();

        @Override
        public Optional<String> activeValue(String configKey) {
            return Optional.ofNullable(values.get(configKey));
        }

        @Override
        public void upsertAdminValue(String configKey, String configValue, String valueType, String configGroup, String remark) {
            values.put(configKey, configValue);
        }

        @Override
        public Map<String, String> activeValuesByGroup(String configGroup) {
            return values;
        }
    }

    private static final class FakeTreasuryCoverageFacade implements TreasuryCoverageFacade {
        private TreasuryCoverageSnapshot snapshot = new TreasuryCoverageSnapshot(new BigDecimal("100.00"), new BigDecimal("85.00"));
        private RuntimeException failure;

        @Override
        public TreasuryCoverageSnapshot snapshot() {
            if (failure != null) {
                throw failure;
            }
            return snapshot;
        }
    }

    private static final class FakeEmergencyControlRepository implements EmergencyControlRepository {
        private final Map<String, String> settings = new LinkedHashMap<>();
        private final List<Map<String, Object>> geoEndpointPolicies = new ArrayList<>();

        @Override
        public void ensureTables() {
        }

        @Override
        public List<Map<String, Object>> geoCountryPolicies() {
            return List.of();
        }

        @Override
        public void upsertGeoCountryPolicy(String countryCode, String countryName, String status, String reason, String operator) {
        }

        @Override
        public List<Map<String, Object>> geoEndpointCatalogs() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> geoEndpointCatalog(String endpointKey) {
            return Optional.empty();
        }

        @Override
        public List<Map<String, Object>> geoEndpointPolicies() {
            return geoEndpointPolicies;
        }

        @Override
        public void replaceGeoEndpointPolicies(String endpointKey, String endpointPath, String label, String biz, String domain,
                                               List<String> countryCodes, String source, String reason, String operator) {
        }

        @Override
        public List<Map<String, Object>> geoHits() {
            return List.of();
        }

        @Override
        public Map<String, Integer> geoEndpointHits() {
            return Map.of();
        }

        @Override
        public List<Map<String, Object>> geoEdgeMetrics() {
            return List.of();
        }

        @Override
        public Optional<String> settingValue(String settingKey) {
            return Optional.ofNullable(settings.get(settingKey));
        }

        @Override
        public void upsertSetting(String settingKey, String settingValue, String valueType, String groupCode, String remark, String operator) {
            settings.put(settingKey, settingValue);
        }

        @Override
        public Map<String, Object> tamperTrend(LocalDateTime now) {
            return Map.of();
        }

        @Override
        public List<Map<String, Object>> tamperPaths() {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> tamperAccounts() {
            return List.of();
        }

        @Override
        public void createTamperReport(String reportId, String window, boolean masked, String status,
                                       Map<String, Object> payload, String operator, String reason) {
        }

        @Override
        public List<Map<String, Object>> playbooks() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> playbook(String code) {
            return Optional.empty();
        }

        @Override
        public void createPlaybook(String code, String name, String scene, boolean emergency, String sla, String state,
                                   String owner, String notifyCampaignNo, String notifyTemplate, String rollback,
                                   boolean drillRequired, boolean draft, List<Map<String, Object>> sequence,
                                   String operator) {
        }

        @Override
        public void updatePlaybook(String code, String name, String scene, Boolean emergency, String sla, String state,
                                   String owner, String notifyCampaignNo, String notifyTemplate, String rollback,
                                   Boolean drillRequired, String summary, List<Map<String, Object>> sequence,
                                   String operator) {
        }

        @Override
        public void markPlaybookDrilled(String code, LocalDateTime drillAt, String operator) {
        }

        @Override
        public Optional<Map<String, Object>> executionByIdempotencyKey(String code, String idempotencyKey) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> execution(String executionId) {
            return Optional.empty();
        }

        @Override
        public List<Map<String, Object>> executions(int limit) {
            return List.of();
        }

        @Override
        public void createExecution(Map<String, Object> row) {
        }

        @Override
        public boolean claimExecutionRollback(String executionId) {
            return false;
        }

        @Override
        public boolean completeExecutionRollback(String executionId, LocalDateTime rollbackAt, String reason,
                                                 List<Map<String, Object>> rollbackActions) {
            return false;
        }
    }

    private static final class FakeWithdrawalOrderRepository implements WithdrawalOrderRepository {
        private boolean c2FrozenByUserStatus;
        private WithdrawalOrderView order;
        private String lastStatus;
        private String lastStatusFilter;
        private Long lastUserIdFilter;
        private String lastKeywordFilter;
        private BigDecimal lastMinAmountFilter;
        private BigDecimal lastMaxAmountFilter;
        private Integer lastMinRiskScoreFilter;
        private String lastFailureReason;
        private LocalDateTime lastHoldUntil;
        private List<String> expiredLifecycleNos = List.of();

        @Override
        public PageResult<WithdrawalOrderView> page(String status, Long userId, String keyword, BigDecimal minAmount,
                                                    BigDecimal maxAmount, Integer minRiskScore, int pageNum, int pageSize) {
            lastStatusFilter = status;
            lastUserIdFilter = userId;
            lastKeywordFilter = keyword;
            lastMinAmountFilter = minAmount;
            lastMaxAmountFilter = maxAmount;
            lastMinRiskScoreFilter = minRiskScore;
            if (order == null || (status != null && !status.equals(order.status()))) {
                return new PageResult<>(0, pageNum, pageSize, List.of());
            }
            return new PageResult<>(1, pageNum, pageSize, List.of(order));
        }

        @Override
        public Optional<WithdrawalOrderView> findByWithdrawalNo(String withdrawalNo) {
            return Optional.ofNullable(order);
        }

        @Override
        public Optional<String> findUserCountryCode(Long userId) {
            return Optional.of("US");
        }

        @Override
        public void updateStatus(String withdrawalNo, String status, String failureReason) {
            lastStatus = status;
            lastFailureReason = failureReason;
            order = new WithdrawalOrderView(
                    order.id(), order.userId(), order.withdrawalNo(), order.asset(), order.chain(), order.amount(), order.fee(),
                    order.targetAddress(), order.riskDecisionId(), order.chainTxHash(), status, order.chainSubmittedAt(),
                    order.completedAt(), order.failedAt(), failureReason, order.chainBroadcastAttempts(), order.nextBroadcastAt(),
                    order.lastBroadcastError(), order.broadcastDeadAt(), order.createdAt(), order.updatedAt(), order.userNo(),
                    order.nickname(), order.phoneMasked(), order.userStatus(), order.riskScore(), order.hitRules(),
                    order.riskReason(), order.withdrawalCount24h(), order.statusHistory(), order.auditTrail());
        }

        @Override
        public boolean transitionStatus(String withdrawalNo, String expectedStatus, String newStatus, String failureReason) {
            if (order == null || !withdrawalNo.equals(order.withdrawalNo()) || !expectedStatus.equals(order.status())) {
                return false;
            }
            updateStatus(withdrawalNo, newStatus, failureReason);
            return true;
        }

        @Override
        public boolean transitionStatusWithLifecycle(String withdrawalNo, String expectedStatus,
                String newStatus, String failureReason, LocalDateTime holdUntil,
                String owner, String period, String previousStatus) {
            boolean changed = transitionStatus(withdrawalNo, expectedStatus, newStatus, failureReason);
            if (changed) lastHoldUntil = holdUntil;
            return changed;
        }

        @Override
        public boolean confirmSent(
                String withdrawalNo,
                String expectedStatus,
                String chainTxHash,
                LocalDateTime completedAt) {
            if (order == null || !withdrawalNo.equals(order.withdrawalNo())
                    || !expectedStatus.equals(order.status())
                    || !"SENT".equals(D2WithdrawalStateMachine.canonical(order.status()))) {
                return false;
            }
            updateStatus(withdrawalNo, "CONFIRMED", null);
            order = new WithdrawalOrderView(
                    order.id(), order.userId(), order.withdrawalNo(), order.asset(), order.chain(), order.amount(), order.fee(),
                    order.targetAddress(), order.riskDecisionId(), chainTxHash, order.status(), order.chainSubmittedAt(),
                    completedAt, order.failedAt(), order.failureReason(), order.chainBroadcastAttempts(), order.nextBroadcastAt(),
                    order.lastBroadcastError(), order.broadcastDeadAt(), order.createdAt(), order.updatedAt(), order.userNo(),
                    order.nickname(), order.phoneMasked(), order.userStatus(), order.riskScore(), order.hitRules(),
                    order.riskReason(), order.withdrawalCount24h(), order.statusHistory(), order.auditTrail());
            return true;
        }

        @Override
        public int freezePendingByUserId(Long userId, String reason) {
            if (order == null || !userId.equals(order.userId())) {
                return 0;
            }
            updateStatus(order.withdrawalNo(), "FROZEN", reason);
            return 1;
        }

        @Override
        public int restoreFrozenByUserStatus(Long userId) {
            return 0;
        }

        @Override
        public boolean isFrozenByUserStatus(String withdrawalNo) {
            return c2FrozenByUserStatus;
        }

        @Override
        public List<String> findExpiredLifecycleNos(LocalDateTime now, Boolean complianceEnabled, int cooldownDays) {
            return expiredLifecycleNos;
        }

        @Override
        public boolean releaseExpiredLifecycle(
                String withdrawalNo,
                String expectedStatus,
                String newStatus,
                String failureReason,
                LocalDateTime now) {
            return transitionStatus(withdrawalNo, expectedStatus, newStatus, failureReason);
        }

        @Override
        public long countD2ActionableWithdrawals() {
            return order != null && isActionableStatus(order.status()) ? 1 : 0;
        }

        private boolean isActionableStatus(String status) {
            return List.of("REVIEWING", "DELAYED", "FROZEN", "PENDING_CHAIN", "CHAIN_SUBMITTED", "DEAD")
                    .contains(status);
        }
    }

    private static final class FakeDepositOpsRepository implements DepositOpsRepository {
        private List<DepositAggregateView> aggregates = List.of();
        private final Map<String, String> writeoffs = new LinkedHashMap<>();
        private Collection<String> lastFlowStatuses = List.of("UNSET");
        private String lastWriteoffMethod;
        private String lastWriteoffEvidenceRef;
        private DepositChargebackView chargeback;
        private TopupChargebackRecoveryCommand lastRecoveryCommand;
        private TopupChargebackRecoveryResult recoveryResult;
        private List<DepositBinRiskView> binRows = List.of();

        @Override
        public List<DepositAggregateView> aggregateToday() {
            return aggregates;
        }

        @Override
        public PageResult<DepositFlowView> pageFlows(Collection<String> statuses, Long userId, String keyword, int pageNum, int pageSize) {
            lastFlowStatuses = statuses == null ? List.of() : List.copyOf(statuses);
            return new PageResult<>(0, pageNum, pageSize, List.of());
        }

        @Override
        public boolean hasReconciliationWriteoff(String channelCode, LocalDate reconcileDate) {
            return writeoffs.containsKey(channelCode + "|" + reconcileDate);
        }

        @Override
        public void writeoffReconciliation(String channelCode, LocalDate reconcileDate, String method, String evidenceRef,
                                           String operator, String reason, String idempotencyKey) {
            writeoffs.put(channelCode + "|" + reconcileDate, reason);
            lastWriteoffMethod = method;
            lastWriteoffEvidenceRef = evidenceRef;
        }

        @Override
        public List<DepositBinRiskView> failedPaymentRiskRows(int threshold) {
            return binRows;
        }

        @Override
        public List<DepositChargebackView> chargebacks() {
            return List.of();
        }

        @Override
        public Optional<DepositChargebackView> findChargeback(String caseNo) {
            return Optional.ofNullable(chargeback != null && caseNo.equals(chargeback.caseNo()) ? chargeback : null);
        }

        @Override
        public BigDecimal feeBufferBalance() {
            return BigDecimal.ZERO;
        }

        @Override
        public TopupChargebackRecoveryResult recoverChargeback(TopupChargebackRecoveryCommand command) {
            lastRecoveryCommand = command;
            return recoveryResult;
        }

        @Override
        public void syncAutomaticRiskLocks(int threshold, int lockHours) {
        }

        @Override
        public List<ffdd.opsconsole.finance.domain.TopupRiskLockSnapshot> activeRiskLockSnapshotsForUpdate() {
            return List.of();
        }

        @Override
        public void setRiskLock(String targetType, String targetValue, boolean locked, int lockHours,
                                String reason, String operator) {
        }

    }
}
