package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.Attribution;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.PayoutAddressRow;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WalletRow;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalRefundFact;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalRiskFacts;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalWrite;
import ffdd.opsconsole.growth.facade.GrowthRhythmFacade;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.risk.facade.WithdrawalRiskContext;
import ffdd.opsconsole.risk.facade.WithdrawalRiskDecision;
import ffdd.opsconsole.risk.facade.WithdrawalRiskRuleFacade;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.Clock;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.core.env.Environment;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.util.StringUtils;

/** D2/D5 user entry point; fixed D5 fees and the accepted policy version are snapshotted at submission. */
@Service
@RequiredArgsConstructor
public class AppWithdrawalService {
    private static final Set<String> CHAINS = Set.of("USDT-TRC20", "USDT-BEP20", "USDT-ERC20");
    private static final String WITHDRAW_KILLSWITCH_KEY = "killswitch.withdraw";
    private static final String WITHDRAW_LEGACY_KILLSWITCH_KEY = "emergency.killswitch.withdraw";

    public record ConfirmedQuote(BigDecimal networkFee, BigDecimal nexBurned, BigDecimal netReceive) {
        public Map<String, String> amounts() {
            return Map.of("networkFee", networkFee.toPlainString(), "nexBurned", nexBurned.toPlainString(),
                    "netReceive", netReceive.toPlainString());
        }
    }

    public record FeeBreakdown(ConfirmedQuote quote, BigDecimal feeWaived, BigDecimal actualFee) { }

    private final AppWithdrawalMapper mapper;
    private final PlatformConfigFacade config;
    private final GrowthRhythmFacade growthRhythmFacade;
    private final AdminIdempotencyService idempotency;
    private final AuditLogService audit;
    private final EventOutboxService outbox;
    private final WithdrawalRiskRuleFacade withdrawalRiskRuleFacade;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final SupportWithdrawalFundSourceService withdrawalFunds;
    private final EarningsReleaseService earningsReleaseService;
    private final Environment environment;
    private final Clock clock;
    private final ffdd.opsconsole.finance.mapper.BankWithdrawalMapper bankWithdrawalMapper;
    private final WithdrawalRiskTimePolicy riskTimePolicy;
    private final ffdd.opsconsole.finance.cregis.CregisPayoutControl providerPayout;
    private final WithdrawalNetworkPolicy networkPolicy;

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> list(Long userId) {
        return list(userId, 1, 50);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> listSnapshot(Long userId, int pageNum, int pageSize, String snapshotId) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        long boundary = ffdd.opsconsole.shared.api.HistorySnapshotId.resolve(snapshotId, () -> mapper.maxIssuedHistoryId(userId));
        return listAt(userId, pageNum, pageSize, boundary);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> list(Long userId, int requestedPageNum, int requestedPageSize) {
        return listAt(userId, requestedPageNum, requestedPageSize, null);
    }

    private ApiResult<Map<String, Object>> listAt(Long userId, int requestedPageNum, int requestedPageSize, Long snapshotId) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        int pageNum = Math.max(1, requestedPageNum);
        int pageSize = Math.max(1, Math.min(requestedPageSize, 100));
        long total = Math.max(0L, snapshotId == null ? mapper.countUserWithdrawals(userId) : mapper.countUserWithdrawalsAt(userId, snapshotId));
        long offset = (long) (pageNum - 1) * pageSize;
        Map<String, Object> page = linked("total", total, "pageNum", pageNum, "pageSize", pageSize);
        if (snapshotId != null) page.put("snapshotId", snapshotId.toString());
        List<Map<String, Object>> withdrawals = snapshotId == null ? mapper.userWithdrawals(userId, offset, pageSize)
                : mapper.userWithdrawalsAt(userId, offset, pageSize, snapshotId);
        addComplianceSnapshots(userId, withdrawals);
        addPayoutRefundHistory(userId, withdrawals);
        return ApiResult.ok(linked("withdrawals", withdrawals,
                "page", page,
                "source", "nx_withdrawal_order", "sourceEnvironment", "PRODUCTION"));
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> get(Long userId, String withdrawalNo) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        if (!StringUtils.hasText(withdrawalNo)) throw new BizException(404, "WITHDRAWAL_NOT_FOUND");
        Map<String, Object> row = mapper.userWithdrawal(userId, withdrawalNo.trim());
        if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND");
        addComplianceSnapshots(userId, List.of(row));
        addPayoutRefundHistory(userId, List.of(row));
        return ApiResult.ok(linked("withdrawal", row,
                "source", "nx_withdrawal_order", "sourceEnvironment", "PRODUCTION"));
    }

    public ApiResult<Map<String, Object>> policy(Long userId) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        return ApiResult.ok(readPolicy(false));
    }

    public Map<String, Object> robotPolicy() {
        return readPolicy(true);
    }

    private Map<String, Object> readPolicy(boolean simulated) {
        Map<String, Object> providerCapability = simulated ? Map.of("configured", false, "enabled", false)
                : providerPayout.readPolicyCapability();
        List<Map<String, Object>> networkCapabilities = simulated ? List.of()
                : providerPayout.networkCapabilities(providerCapability);
        Map<String, String> policyValues;
        try {
            policyValues = config.activeValuesByKeys(List.of(
                    "withdrawal.d5.version", PayoutAddressProtection.QUOTE_VERSION_KEY, "withdrawal.network_confirm_fee_usd.trc20",
                    "withdrawal.network_confirm_fee_usd.bep20", "withdrawal.network_confirm_fee_usd.erc20",
                    "withdrawal.nex_fee_offset_rate", "withdrawal.small_amount_threshold_usd",
                    "withdrawal.payout_sla_hours", "withdrawal.trc20.enabled",
                    "withdrawal.bep20.enabled", "withdrawal.erc20.enabled",
                    "withdrawal.daily_count_limit", "withdrawal.max_balance_pct", "withdrawal.strong_review_threshold_usdt",
                    WithdrawalMinimumAmount.CONFIG_KEY));
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_POLICY_VERSION_UNAVAILABLE");
        }
        var gate = networkPolicy.withdrawalGateStatus();
        var networkStatus = simulated ? networkPolicy.simulatedClientStatuses(policyValues, gate)
                : networkPolicy.clientStatuses(policyValues, networkCapabilities, gate);
        PolicySnapshot policy = currentPolicy(policyValues, () -> networkStatus.stream()
                .filter(row -> Boolean.TRUE.equals(row.get("enabled")))
                .map(row -> (String) row.get("network")).toList());
        int dailyLimit = validatedDailyLimit(() -> requiredDecimal("withdrawal.daily_count_limit", policyValues));
        BigDecimal balanceMaxRatio = validatedBalanceMaxRatio(() -> requiredDecimal("withdrawal.max_balance_pct", policyValues));
        GrowthRhythmSnapshot rhythm = policy.rhythm();
        boolean withdrawalEnabled = gate == KillSwitchState.Status.ENABLED;
        BigDecimal strongReviewThreshold = D2WithdrawalReviewThreshold.require(policyValues.get("withdrawal.strong_review_threshold_usdt"));
        BigDecimal minUsdt = policy.requireMinUsdt();
        // Installed clients require a positive minimum. Zero has no business floor beyond valid amount precision.
        BigDecimal clientMinAmount = minUsdt.signum() == 0 ? BigDecimal.ONE.movePointLeft(6) : minUsdt;
        return linked(
                "minAmount", clientMinAmount, "dailyLimitCount", dailyLimit,
                "balanceMaxRatio", balanceMaxRatio,
                "networkConfirmFeeUsd", policy.networkConfirmFeeUsd(),
                "nexFeeOffsetRate", policy.nexFeeOffsetRate(),
                "smallAmountThresholdUsd", policy.smallAmountThresholdUsd(),
                "strongReviewThresholdUsdt", strongReviewThreshold,
                "payoutSlaHours", policy.payoutSlaHours(),
                "policyVersion", policy.policyVersion(),
                "cooldownDays", rhythm.withdrawCooldownDays(),
                "complianceHoldEnabled", rhythm.complianceHoldEnabled(),
                "complianceReviewThresholdUsdt", WithdrawalCompliancePolicy.require(rhythm).requireThresholdUsdt(),
                "enabledNetworks", policy.enabledNetworks(), "providerPayout", providerCapability,
                "networkCapabilities", networkCapabilities, "networkStatus", networkStatus,
                "currentPhase", rhythm.currentPhase(),
                "currentMonth", rhythm.currentMonth(), "withdrawalEnabled", withdrawalEnabled,
                "j1State", gate, "j1Reason", switch (gate) {
                    case ENABLED -> null;
                    case DISABLED -> "WITHDRAWAL_KILL_SWITCH_DISABLED";
                    case UNKNOWN -> "WITHDRAWAL_KILL_SWITCH_UNAVAILABLE";
                }, "gateSource", "J1", "source", "D5+H1");
    }

    /** Parameter preview only: no risk decision, address approval, reservation or payout. */
    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> testPreview(Long userId, BigDecimal amount) {
        if (!FundsSandboxProfileGuard.isStrictDevelopmentProfile(environment.getActiveProfiles())
                || !environment.getProperty("nexion.withdrawal.test-preview.enabled", Boolean.class, false)) {
            return ApiResult.fail(404, "WITHDRAWAL_TEST_PREVIEW_DISABLED");
        }
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        WalletRow wallet = mapper.walletForEligibility(userId);
        if (wallet == null || wallet.usdtAvailable() == null || wallet.usdtAvailable().signum() < 0)
            throw new BizException(503, "WITHDRAWAL_WALLET_UNAVAILABLE");
        BigDecimal fee = requiredDecimal("withdrawal.network_confirm_fee_usd.bep20");
        if (fee.signum() < 0 || fee.compareTo(new BigDecimal("25")) > 0
                || fee.multiply(new BigDecimal("2")).stripTrailingZeros().scale() > 0)
            throw new BizException(503, "D5_NETWORK_FEE_INVALID");
        int dailyLimit = validatedDailyLimit();
        BigDecimal ratio = validatedBalanceMaxRatio();
        BigDecimal minUsdt = requireMinUsdt(WithdrawalMinimumAmount.fromConfig(
                config.activeValue(WithdrawalMinimumAmount.CONFIG_KEY).orElse(null)));
        WithdrawalDayWindow day = WithdrawalDayWindow.at(clock);
        int dailyCount = mapper.countBusinessDay(userId, day.fromInclusive(), day.toExclusive());
        BigDecimal requested = amount == null ? null : money(amount);
        if (requested != null && requested.signum() <= 0) throw new BizException(422, "WITHDRAWAL_AMOUNT_INVALID");
        List<String> reasons = new java.util.ArrayList<>();
        if (requested != null) {
            if (requested.compareTo(minUsdt) < 0) reasons.add("BELOW_MINIMUM");
            if (requested.compareTo(wallet.usdtAvailable()) > 0) reasons.add("INSUFFICIENT_BALANCE");
            else if (requested.compareTo(wallet.usdtAvailable().multiply(ratio)) > 0) reasons.add("BALANCE_RATIO_LIMIT");
            if (dailyCount >= dailyLimit) reasons.add("DAILY_LIMIT_REACHED");
            if (requested.compareTo(fee) <= 0) reasons.add("NET_RECEIVE_NON_POSITIVE");
        }
        return ApiResult.ok(linked("testPreview", true, "readOnly", true, "canSubmit", false,
                "validationScope", "amount-fee-balance-limits-only", "network", "USDT-BEP20",
                "walletUsdt", wallet.usdtAvailable(), "minAmount", minUsdt,
                "networkFeeUsdt", fee, "dailyLimitCount", dailyLimit, "dailyCount", dailyCount,
                "balanceMaxRatio", ratio, "amount", requested,
                "netReceiveUsdt", requested == null ? null : requested.subtract(fee).max(BigDecimal.ZERO),
                "validationPassed", requested == null ? null : reasons.isEmpty(), "reasons", reasons));
    }

    /** Read-only server risk/policy snapshot. It never reserves funds or records a decision. */
    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> eligibility(Long userId, BigDecimal amount, String chain, String address,
                                                      String requestedPolicyVersion) {
        return eligibility(userId, amount, chain, address, requestedPolicyVersion, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> eligibility(Long userId, BigDecimal amount, String chain, String address,
                                                      String requestedPolicyVersion, Boolean useNexFeeOffset) {
        WithdrawalDayWindow day = WithdrawalDayWindow.at(clock);
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        BigDecimal requested = money(amount);
        String normalizedChain = normalizeChain(chain);
        String normalizedAddress = normalizeAddress(address);
        PolicySnapshot policy = currentPolicy();
        WithdrawalCompliancePolicy compliance = WithdrawalCompliancePolicy.require(policy.rhythm());
        compliance.requireThresholdUsdt();
        boolean complianceReviewRequired = compliance.reviewRequired(normalizedChain);
        boolean complianceHoldApplies = compliance.holdApplies(normalizedChain, requested);
        int complianceHoldDays = compliance.holdDays(normalizedChain, requested);
        if (!StringUtils.hasText(requestedPolicyVersion)
                || !policy.policyVersion().equals(requestedPolicyVersion.trim())) {
            return ApiResult.fail(409, "WITHDRAWAL_POLICY_VERSION_CONFLICT",
                    Map.of("policyVersion", policy.policyVersion()));
        }
        int dailyLimit = validatedDailyLimit();
        BigDecimal balanceMaxRatio = validatedBalanceMaxRatio();
        if (!policy.enabledNetworks().contains(normalizedChain)) {
            return ApiResult.ok(linked("canSubmit", false, "maxWithdrawableUsdt", BigDecimal.ZERO,
                    "route", "reject", "riskReasons", List.of("network-disabled"),
                    "fastLaneApplied", false, "waivedGates", List.of(), "dailyLimitReached", false,
                    "complianceReviewRequired", complianceReviewRequired,
                    "complianceHoldApplies", complianceHoldApplies, "complianceHoldDays", complianceHoldDays,
                    "dailyCountResetAt", day.resetAt(), "configVersion", policy.policyVersion()));
        }
        WalletRow wallet = mapper.walletForEligibility(userId);
        if (wallet == null || wallet.usdtAvailable() == null) throw new BizException(503, "WITHDRAWAL_WALLET_UNAVAILABLE");
        BigDecimal max = maximumWithdrawable(userId, wallet.usdtAvailable(), balanceMaxRatio, false);
        boolean dailyLimitReached = mapper.countBusinessDay(userId, day.fromInclusive(), day.toExclusive()) >= dailyLimit;
        PayoutAddressRow payoutAddress = mapper.payoutAddressForEligibility(userId, normalizedChain);
        LocalDateTime businessNow = LocalDateTime.now(clock);
        boolean payoutAddressReady = payoutAddress != null
                && StringUtils.hasText(payoutAddress.address())
                && payoutAddress.effectiveAt() != null
                && !payoutAddress.effectiveAt().isAfter(businessNow)
                && payoutAddressMatches(normalizedChain, normalizedAddress, payoutAddress.address());
        WithdrawalRiskFacts facts = mapper.withdrawalRiskFacts(userId, normalizedAddress, riskTimePolicy.enabled());
        if (facts == null || facts.k4RiskScore() == null || !StringUtils.hasText(facts.k4ModelVersion())
                || facts.k4AsOf() == null || !validK4Thresholds(facts)) {
            throw new BizException(503, "K3_WITHDRAWAL_FACTS_UNAVAILABLE");
        }
        WithdrawalRiskDecision decision;
        try {
            decision = withdrawalRiskRuleFacade.evaluate(new WithdrawalRiskContext(
                    userId, "ELIGIBILITY-" + hash(userId + "|" + requested + "|" + normalizedAddress), facts.userNo(),
                    requested, facts.withdrawalCount24h() + 1, facts.withdrawalSum24h().add(requested),
                    facts.accountAgeDays(), facts.addressReputation(), normalizedChain, normalizedAddress, null));
        } catch (RuntimeException ex) {
            throw new BizException(503, "K3_WITHDRAWAL_DECISION_UNAVAILABLE");
        }
        int score = facts.k4RiskScore();
        BigDecimal strongThreshold = D2WithdrawalReviewThreshold.require(config);
        boolean strong = D2WithdrawalReviewThreshold.applies(strongThreshold, requested);
        boolean small = requested.compareTo(policy.smallAmountThresholdUsd()) <= 0;
        boolean fast = small && !strong && !complianceReviewRequired
                && score < facts.k4BandLowMax() && "pass".equals(decision.action());
        String route = strong && !Set.of("freeze", "delay").contains(decision.action()) ? "manual"
                : toClientRiskRoute(finalRiskRoute(score, facts, decision, fast));
        List<String> reasons = new java.util.ArrayList<>();
        if (decision.held()) reasons.add("K3_ROUTE:" + decision.action());
        if (score >= facts.k4AutoEscalateScore()) reasons.add("K4_ESCALATED:" + score);
        else if (score >= facts.k4BandHighMin()) reasons.add("K4_HIGH_PRIORITY:" + score);
        else if (score >= facts.k4BandLowMax()) reasons.add("K4_MANUAL:" + score);
        if (strong) reasons.add("A3_STRONG_REVIEW_THRESHOLD");
        if (complianceReviewRequired) reasons.add(WithdrawalCompliancePolicy.REVIEW_REQUIRED);
        if (payoutAddress == null || !StringUtils.hasText(payoutAddress.address())) {
            reasons.add("PAYOUT_ADDRESS_REQUIRED");
        } else if (payoutAddress.effectiveAt() == null || payoutAddress.effectiveAt().isAfter(businessNow)) {
            reasons.add("PAYOUT_ADDRESS_CHANGE_PENDING");
        } else if (!payoutAddressMatches(normalizedChain, normalizedAddress, payoutAddress.address())) {
            reasons.add("PAYOUT_ADDRESS_MISMATCH");
        }
        List<String> waived = fast ? List.of("first-withdrawal-review") : List.of();
        boolean canSubmit = requested.signum() > 0 && requested.compareTo(policy.requireMinUsdt()) >= 0 && requested.compareTo(max) <= 0
                && !dailyLimitReached && payoutAddressReady && withdrawGateEnabled();
        Map<String, Object> data = linked("canSubmit", canSubmit, "maxWithdrawableUsdt", max, "route", route,
                "riskReasons", reasons, "fastLaneApplied", fast, "waivedGates", waived,
                "dailyLimitReached", dailyLimitReached, "dailyCountResetAt", day.resetAt(),
                "complianceReviewRequired", complianceReviewRequired,
                "complianceHoldApplies", complianceHoldApplies, "complianceHoldDays", complianceHoldDays,
                "configVersion", policy.policyVersion());
        if (useNexFeeOffset != null) {
            ConfirmedQuote quote = feeBreakdown(requested, policy.networkConfirmFeeUsd().get(networkKey(normalizedChain)),
                    policy.nexFeeOffsetRate(), wallet.nexAvailable(), useNexFeeOffset).quote();
            data.put("quote", quote.amounts());
            if (quote.netReceive().signum() <= 0) data.put("canSubmit", false);
        }
        return ApiResult.ok(data);
    }

    /** Reads inside BankWithdrawalService.config's transaction, without marking recoverable reads rollback-only. */
    public Map<String, Object> bankCapacity(Long userId) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.findActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        WalletRow wallet = mapper.walletForEligibility(userId);
        if (wallet == null || wallet.usdtAvailable() == null) throw new BizException(503, "WITHDRAWAL_WALLET_UNAVAILABLE");
        int dailyLimit = validatedDailyLimit();
        WithdrawalDayWindow day = WithdrawalDayWindow.at(clock);
        long used = mapper.countBusinessDay(userId, day.fromInclusive(), day.toExclusive());
        return linked("maxWithdrawableUsdt", maximumWithdrawable(userId, wallet.usdtAvailable(), validatedBalanceMaxRatio(), false),
                "dailyRemainingCount", Math.max(0L, dailyLimit - used), "dailyLimitCount", dailyLimit,
                "dailyCountResetAt", java.time.Instant.ofEpochMilli(day.resetAt()).toString(), "withdrawalEnabled", withdrawGateEnabled());
    }

    BigDecimal maximumWithdrawable(Long userId, BigDecimal walletAvailable, BigDecimal ratio, boolean lock) {
        BigDecimal available = safe(walletAvailable).max(BigDecimal.ZERO);
        BigDecimal released = earningsReleaseService == null ? available
                : lock ? earningsReleaseService.withdrawableAmountForUpdate(userId, available)
                : earningsReleaseService.withdrawableAmount(userId, available);
        BigDecimal remaining = available.subtract(providerPayout.uncoveredWithdrawalRisk(userId));
        return released.min(remaining).max(BigDecimal.ZERO).multiply(ratio).setScale(6, RoundingMode.DOWN);
    }

    private String toClientRiskRoute(String route) {
        return switch (route == null ? "manual" : route) {
            case "fast-pass", "pass" -> "pass";
            case "high-manual", "escalated-manual", "manual" -> "manual";
            default -> route;
        };
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    @Deprecated
    public ApiResult<Map<String, Object>> submit(
            Long userId, BigDecimal amount, String chain, String address, String idempotencyKey) {
        // Compatibility callers never expressed an offset intent; defaulting them
        // to true would silently burn UVT. Only the explicit D5 request may opt in.
        return submit(userId, amount, chain, address, currentPolicy().policyVersion(), false, idempotencyKey);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> submit(
            Long userId, BigDecimal amount, String chain, String address, String policyVersion,
            boolean useNexFeeOffset, String idempotencyKey) {
        return submit(userId, amount, chain, address, policyVersion, useNexFeeOffset, idempotencyKey, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> submit(
            Long userId, BigDecimal amount, String chain, String address, String policyVersion,
            boolean useNexFeeOffset, String idempotencyKey, ConfirmedQuote confirmedQuote) {
        requireProductionWithdrawalSubject(userId);
        networkPolicy.lockBeforeUser();
        if (userId == null || mapper.lockActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        BigDecimal normalizedAmount = money(amount);
        String normalizedChain = normalizeChain(chain);
        String normalizedAddress = normalizeAddress(address);
        ConfirmedQuote quote = normalizeConfirmedQuote(confirmedQuote);
        String requestHash = withdrawalAttemptHash(userId, normalizedAmount, normalizedChain, normalizedAddress,
                policyVersion, useNexFeeOffset, quote);
        String key = requireKey(idempotencyKey);
        mapper.insertWithdrawalAttempt(userId, key, requestHash, "ACTIVE");
        AppWithdrawalMapper.WithdrawalAttemptRow attempt = mapper.lockWithdrawalAttempt(userId, key);
        if (attempt == null || !requestHash.equals(attempt.requestHash())) {
            return ApiResult.fail(409, "WITHDRAWAL_ATTEMPT_PAYLOAD_CONFLICT");
        }
        if ("ABANDONED".equals(attempt.status())) {
            return ApiResult.fail(409, "WITHDRAWAL_ATTEMPT_ABANDONED");
        }
        ApiResult<Map<String, Object>> result = (ApiResult<Map<String, Object>>) (ApiResult) idempotency.execute(
                "USER_WITHDRAWAL_SUBMIT", key, requestHash, ApiResult.class,
                () -> submitOnce(userId, normalizedAmount, normalizedChain, normalizedAddress,
                        policyVersion, useNexFeeOffset, key, quote, null));
        if (result.getCode() == 0 && result.getData() != null
                && StringUtils.hasText(String.valueOf(result.getData().get("withdrawalNo")))) {
            String withdrawalNo = String.valueOf(result.getData().get("withdrawalNo"));
            if (mapper.commitWithdrawalAttempt(userId, key, withdrawalNo) != 1) {
                throw new BizException(409, "WITHDRAWAL_ATTEMPT_COMMIT_CONFLICT");
            }
        }
        return result;
    }

    /** Shares the submit/abandon user mutex; never claims a key, repairs a fence, or writes business data. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> readAttempt(Long userId, String idempotencyKey) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.lockActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        String key = requireKey(idempotencyKey);
        AppWithdrawalMapper.WithdrawalAttemptRow attempt = mapper.lockWithdrawalAttempt(userId, key);
        String withdrawalNo = mapper.readWithdrawalNoByIdempotencyKey(userId, key);
        // Canonical ownership and the original key must both match, even if an old fence is incomplete.
        if (StringUtils.hasText(withdrawalNo)) {
            Map<String, Object> withdrawal = mapper.userWithdrawal(userId, withdrawalNo);
            if (withdrawal != null) {
                addComplianceSnapshots(userId, List.of(withdrawal));
                return ApiResult.ok(linked("state", "COMMITTED", "withdrawalNo", withdrawalNo,
                        "withdrawal", withdrawal, "canRetrySameKey", false));
            }
            return ApiResult.ok(linked("state", "UNKNOWN", "canRetrySameKey", false));
        }
        if (attempt == null) {
            // A foreign key and an unseen key have exactly the same response. Do not inspect a foreign receipt.
            return ApiResult.fail(404, "WITHDRAWAL_ATTEMPT_NOT_FOUND",
                    linked("state", "NOT_SEEN", "canRetrySameKey", true));
        }
        if ("ABANDONED".equals(attempt.status())) {
            return ApiResult.ok(linked("state", "REJECTED", "reasonCode", 409,
                    "reason", "WITHDRAWAL_ATTEMPT_ABANDONED", "canRetrySameKey", false));
        }
        if ("ACTIVE".equals(attempt.status())) {
            var recovery = idempotency.recoveryResult("USER_WITHDRAWAL_SUBMIT", key,
                    attempt.requestHash(), ApiResult.class);
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.PROCESSING) {
                return ApiResult.ok(linked("state", "PROCESSING", "canRetrySameKey", false));
            }
            ApiResult<?> receipt = recovery.response();
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.SUCCEEDED && receipt != null
                    && receipt.getCode() != 0 && StringUtils.hasText(receipt.getMessage())) {
                return ApiResult.ok(linked("state", "REJECTED", "reasonCode", receipt.getCode(),
                        "reason", receipt.getMessage(), "canRetrySameKey", false));
            }
        }
        // FAILED only retains an exception class, not a business refusal. Missing/corrupt/conflicting
        // receipts or a COMMITTED fence without its owned order never authorize retiring the local attempt.
        return ApiResult.ok(linked("state", "UNKNOWN", "canRetrySameKey", false));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> abandonAttempt(
            Long userId, String idempotencyKey, BigDecimal amount, String chain, String address,
            String policyVersion, boolean useNexFeeOffset) {
        return abandonAttempt(userId, idempotencyKey, amount, chain, address, policyVersion, useNexFeeOffset, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> abandonAttempt(
            Long userId, String idempotencyKey, BigDecimal amount, String chain, String address,
            String policyVersion, boolean useNexFeeOffset, ConfirmedQuote confirmedQuote) {
        requireProductionWithdrawalSubject(userId);
        if (userId == null || mapper.lockActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        BigDecimal normalizedAmount = money(amount);
        String normalizedChain = normalizeChain(chain);
        String normalizedAddress = normalizeAddress(address);
        String key = requireKey(idempotencyKey);
        String requestHash = withdrawalAttemptHash(userId, normalizedAmount, normalizedChain, normalizedAddress,
                policyVersion, useNexFeeOffset, normalizeConfirmedQuote(confirmedQuote));
        mapper.insertWithdrawalAttempt(userId, key, requestHash, "ABANDONED");
        AppWithdrawalMapper.WithdrawalAttemptRow attempt = mapper.lockWithdrawalAttempt(userId, key);
        if (attempt == null || !requestHash.equals(attempt.requestHash())) {
            return ApiResult.fail(409, "WITHDRAWAL_ATTEMPT_PAYLOAD_CONFLICT");
        }
        // The attempt row is only a coordination fence. The idempotency
        // executor commits the canonical order in its own transaction, so a
        // rolled-back outer transaction can leave this row ACTIVE. Never write
        // ABANDONED until the canonical order lookup is empty.
        String authoritativeWithdrawalNo = mapper.findWithdrawalNoByIdempotencyKey(userId, key);
        if (StringUtils.hasText(authoritativeWithdrawalNo)) {
            Map<String, Object> withdrawal = mapper.userWithdrawal(userId, authoritativeWithdrawalNo);
            if (withdrawal == null || mapper.commitWithdrawalAttempt(userId, key, authoritativeWithdrawalNo) != 1) {
                throw new BizException(503, "WITHDRAWAL_ATTEMPT_READBACK_UNAVAILABLE");
            }
            addComplianceSnapshots(userId, List.of(withdrawal));
            return ApiResult.ok(linked("state", "COMMITTED", "withdrawalNo", authoritativeWithdrawalNo,
                    "withdrawal", withdrawal));
        }
        if ("COMMITTED".equals(attempt.status())) {
            if (!StringUtils.hasText(attempt.withdrawalNo())) {
                throw new BizException(503, "WITHDRAWAL_ATTEMPT_READBACK_UNAVAILABLE");
            }
            Map<String, Object> withdrawal = mapper.userWithdrawal(userId, attempt.withdrawalNo());
            if (withdrawal == null) throw new BizException(503, "WITHDRAWAL_ATTEMPT_READBACK_UNAVAILABLE");
            addComplianceSnapshots(userId, List.of(withdrawal));
            return ApiResult.ok(linked("state", "COMMITTED", "withdrawalNo", attempt.withdrawalNo(),
                    "withdrawal", withdrawal));
        }
        if ("ACTIVE".equals(attempt.status()) && mapper.abandonWithdrawalAttempt(userId, key) != 1) {
            throw new BizException(409, "WITHDRAWAL_ATTEMPT_ABANDON_CONFLICT");
        }
        return ApiResult.ok(linked("state", "ABANDONED", "withdrawal", null));
    }

    private String withdrawalAttemptHash(Long userId, BigDecimal amount, String chain, String address,
                                         String policyVersion, boolean useNexFeeOffset, ConfirmedQuote quote) {
        String payload = userId + "|" + amount + "|" + chain + "|" + address + "|" + policyVersion + "|"
                + useNexFeeOffset;
        if (quote != null) {
            payload += "|" + quote.networkFee() + "|" + quote.nexBurned() + "|" + quote.netReceive();
        }
        return hash(payload);
    }

    String withdrawalAttemptHashForTest(Long userId, BigDecimal amount, String chain, String address,
                                        String policyVersion, boolean useNexFeeOffset) {
        return withdrawalAttemptHash(userId, money(amount), normalizeChain(chain), normalizeAddress(address),
                policyVersion, useNexFeeOffset, null);
    }

    private ConfirmedQuote normalizeConfirmedQuote(ConfirmedQuote quote) {
        if (quote == null) return null;
        ConfirmedQuote normalized = new ConfirmedQuote(quoteValue(quote.networkFee()), quoteValue(quote.nexBurned()),
                quoteValue(quote.netReceive()));
        if (normalized.netReceive().signum() <= 0) throw new BizException(422, "WITHDRAWAL_CONFIRMED_QUOTE_INVALID");
        return normalized;
    }

    private BigDecimal quoteValue(BigDecimal value) {
        if (value == null || value.signum() < 0 || value.stripTrailingZeros().scale() > 6
                || (long) value.precision() - value.scale() > 12) {
            throw new BizException(422, "WITHDRAWAL_CONFIRMED_QUOTE_INVALID");
        }
        return value.setScale(6, RoundingMode.UNNECESSARY);
    }

    public static FeeBreakdown feeBreakdown(BigDecimal amount, BigDecimal networkFee, BigDecimal nexOffsetRate,
                                      BigDecimal nexAvailable, boolean useNexFeeOffset) {
        BigDecimal fee = networkFee.setScale(6, RoundingMode.UNNECESSARY);
        BigDecimal nexBurned = BigDecimal.ZERO.setScale(6);
        BigDecimal feeWaived = BigDecimal.ZERO.setScale(6);
        if (useNexFeeOffset) {
            BigDecimal requiredNex = fee.divide(nexOffsetRate, 0, RoundingMode.CEILING);
            nexBurned = safe(nexAvailable).min(requiredNex).setScale(6, RoundingMode.DOWN);
            feeWaived = nexBurned.multiply(nexOffsetRate).min(fee).setScale(6, RoundingMode.DOWN);
        }
        BigDecimal actualFee = fee.subtract(feeWaived).max(BigDecimal.ZERO).setScale(6, RoundingMode.DOWN);
        BigDecimal netReceive = amount.subtract(actualFee).setScale(6, RoundingMode.DOWN);
        return new FeeBreakdown(new ConfirmedQuote(fee, nexBurned, netReceive), feeWaived, actualFee);
    }

    /** Internal adapter only: the owned, locked bank quote and its order link share the caller's transaction. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, rollbackFor = Exception.class)
    ApiResult<Map<String, Object>> reserveBank(Long userId, ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Quote quote, String key) {
        requireProductionWithdrawalSubject(userId);
        if (quote == null || !userId.equals(quote.userId()) || mapper.lockActiveUser(userId) == null)
            throw new BizException(404, "BANK_QUOTE_NOT_FOUND");
        return submitOnce(userId, quote.amountUsdt(), "BANK-VND", "BANK-VND:" + quote.beneficiaryNo(),
                quote.d5Version(), false, key, null, quote);
    }

    private ApiResult<Map<String, Object>> submitOnce(
            Long userId, BigDecimal amount, String chain, String address, String requestedPolicyVersion,
            boolean useNexFeeOffset, String idempotencyKey, ConfirmedQuote confirmedQuote,
            ffdd.opsconsole.finance.mapper.BankWithdrawalMapper.Quote bankQuote) {
        if (!withdrawGateEnabled()) {
            return ApiResult.fail(409, "WITHDRAWAL_KILL_SWITCH_DISABLED");
        }
        if(bankQuote==null)networkPolicy.requireEnabledForWrite(chain);
        PolicySnapshot policy = currentPolicy();
        String acceptedPolicyVersion = bankQuote == null ? policy.policyVersion() : policy.bankPolicyVersion();
        if (!StringUtils.hasText(requestedPolicyVersion)
                || !acceptedPolicyVersion.equals(requestedPolicyVersion.trim())) {
            return ApiResult.fail(409, "WITHDRAWAL_POLICY_VERSION_CONFLICT",
                    Map.of("policyVersion", acceptedPolicyVersion));
        }
        LocalDateTime businessNow = LocalDateTime.now(clock);
        if (bankQuote == null && BankWithdrawalEligibility.hasUnresolvedIntent(bankWithdrawalMapper, userId, businessNow))
            return ApiResult.fail(409, "BANK_WITHDRAWAL_UNRESOLVED_INTENT");
        if (bankQuote == null) {
        if (!cryptoPayoutAllowed()) return ApiResult.fail(409, "WITHDRAWAL_NETWORK_DISABLED");
        PayoutAddressRow payoutAddress = mapper.lockPayoutAddress(userId, chain);
        if (payoutAddress == null || !StringUtils.hasText(payoutAddress.address())) {
            return ApiResult.fail(409, "WITHDRAWAL_PAYOUT_ADDRESS_REQUIRED");
        }
        if (payoutAddress.effectiveAt() == null || payoutAddress.effectiveAt().isAfter(businessNow)) {
            return ApiResult.fail(409, "WITHDRAWAL_PAYOUT_ADDRESS_CHANGE_PENDING");
        }
        if (!payoutAddressMatches(chain, address, payoutAddress.address())) {
            return ApiResult.fail(409, "WITHDRAWAL_PAYOUT_ADDRESS_MISMATCH");
        }
        if (!policy.enabledNetworks().contains(chain)) return ApiResult.fail(409, "WITHDRAWAL_NETWORK_DISABLED");
        }

        int dailyLimit = validatedDailyLimit();
        WithdrawalDayWindow day = WithdrawalDayWindow.at(clock);
        if (mapper.countBusinessDay(userId, day.fromInclusive(), day.toExclusive()) >= dailyLimit) {
            return ApiResult.fail(409, "WITHDRAWAL_DAILY_LIMIT_EXCEEDED");
        }

        WalletRow wallet = mapper.lockWallet(userId);
        if (wallet == null || wallet.version() == null) throw new BizException(409, "WITHDRAWAL_WALLET_UNAVAILABLE");
        BigDecimal maxRatio = validatedBalanceMaxRatio();
        BigDecimal maxAmount = maximumWithdrawable(userId, wallet.usdtAvailable(), maxRatio, true);
        // Bank amounts have already passed the versioned D7 quote limits; the crypto floor is independent.
        if (amount.signum() <= 0 || (bankQuote == null && amount.compareTo(policy.requireMinUsdt()) < 0))
            return ApiResult.fail(422, "WITHDRAWAL_MIN_AMOUNT_NOT_MET");
        if (amount.compareTo(maxAmount) > 0 || amount.compareTo(safe(wallet.usdtAvailable())) > 0) {
            return ApiResult.fail(409, "WITHDRAWAL_BALANCE_LIMIT_EXCEEDED");
        }
        if (earningsReleaseService != null) {
            earningsReleaseService.assertWithdrawable(userId, safe(wallet.usdtAvailable()), amount);
        }

        GrowthRhythmSnapshot rhythm = policy.rhythm();
        WithdrawalCompliancePolicy compliance = WithdrawalCompliancePolicy.require(rhythm);
        BigDecimal complianceThreshold = bankQuote == null ? compliance.requireThresholdUsdt() : null;
        boolean complianceReviewRequired = bankQuote == null && compliance.reviewRequired(chain);
        boolean complianceHoldApplies = bankQuote == null && compliance.holdApplies(chain, amount);
        int complianceHoldDays = bankQuote == null ? compliance.holdDays(chain, amount) : 0;
        // Legacy D2 fee snapshot columns also carry the bank channel fee; posting uses a distinct BANK_FEE type.
        BigDecimal configuredFee = bankQuote == null
                ? policy.networkConfirmFeeUsd().get(networkKey(chain)) : bankQuote.feeUsdt();
        BigDecimal nexOffsetRate = policy.nexFeeOffsetRate();
        FeeBreakdown fees = feeBreakdown(amount, configuredFee, nexOffsetRate, wallet.nexAvailable(), useNexFeeOffset);
        ConfirmedQuote currentQuote = fees.quote();
        if (confirmedQuote != null && !confirmedQuote.equals(currentQuote)) {
            return ApiResult.fail(409, "WITHDRAWAL_QUOTE_CHANGED",
                    Map.of("policyVersion", acceptedPolicyVersion, "quote", currentQuote.amounts()));
        }
        BigDecimal networkFee = currentQuote.networkFee();
        BigDecimal nexBurned = currentQuote.nexBurned();
        BigDecimal netReceive = currentQuote.netReceive();
        BigDecimal penaltyPct = BigDecimal.ZERO.setScale(6);
        BigDecimal penaltyFee = BigDecimal.ZERO.setScale(6);
        BigDecimal grossFee = networkFee;
        BigDecimal feeWaived = fees.feeWaived();
        BigDecimal actualFee = fees.actualFee();
        BigDecimal penaltyFeeWaived = BigDecimal.ZERO.setScale(6);
        BigDecimal networkFeeWaived = feeWaived;
        BigDecimal actualPenaltyFee = BigDecimal.ZERO.setScale(6);
        BigDecimal actualNetworkFee = actualFee;
        if (actualNetworkFee.add(actualPenaltyFee).compareTo(actualFee) != 0) {
            throw new BizException(503, "D5_FEE_COMPONENT_INVARIANT_BROKEN");
        }
        if (netReceive.signum() <= 0) return ApiResult.fail(422, "WITHDRAWAL_NET_AMOUNT_INVALID");

        String withdrawalNo = "WD-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        LocalDateTime holdUntil = WithdrawalCompliancePolicy.supports(chain)
                ? compliance.holdUntil(chain, amount, businessNow) : businessNow.plusDays(rhythm.withdrawCooldownDays());
        boolean validateRiskTime = riskTimePolicy.enabled();
        WithdrawalRiskFacts riskFacts = mapper.withdrawalRiskFacts(userId, address, validateRiskTime);
        if (riskFacts == null || !StringUtils.hasText(riskFacts.userNo())
                || riskFacts.withdrawalCount24h() == null || riskFacts.withdrawalSum24h() == null
                || riskFacts.accountAgeDays() == null || !StringUtils.hasText(riskFacts.addressReputation())) {
            throw new BizException(503, "K3_WITHDRAWAL_FACTS_UNAVAILABLE");
        }
        if (riskFacts.k4RiskScore() == null
                || !StringUtils.hasText(riskFacts.k4ModelVersion())
                || !riskFacts.k4ModelVersion().matches("k4-v\\d+")
                || riskFacts.k4AsOf() == null
                || (validateRiskTime && (riskFacts.k4AsOf().isAfter(LocalDateTime.now(clock))
                    || riskFacts.k4AsOf().isBefore(LocalDateTime.now(clock).minusDays(1))))
                || !validK4Thresholds(riskFacts)) {
            throw new BizException(503, "K4_RISK_SCORE_UNAVAILABLE");
        }
        WithdrawalRiskContext riskContext = new WithdrawalRiskContext(
                userId, withdrawalNo, riskFacts.userNo(), amount,
                riskFacts.withdrawalCount24h() + 1,
                riskFacts.withdrawalSum24h().add(amount),
                riskFacts.accountAgeDays(), riskFacts.addressReputation(),
                chain, address, null);
        WithdrawalRiskDecision riskDecision;
        try {
            riskDecision = withdrawalRiskRuleFacade.evaluate(riskContext);
        } catch (RuntimeException unavailable) {
            throw new BizException(503, "K3_WITHDRAWAL_DECISION_UNAVAILABLE");
        }
        if (riskDecision == null || !Set.of("pass", "delay", "manual", "freeze").contains(riskDecision.action())) {
            throw new BizException(503, "K3_WITHDRAWAL_DECISION_UNAVAILABLE");
        }
        int k4Score = riskFacts.k4RiskScore();
        String k4Priority = k4Priority(k4Score, riskFacts);
        boolean frozen = "freeze".equals(riskDecision.action());
        boolean delayed = "delay".equals(riskDecision.action());
        // K3 owns its existing delay/freeze deadline independently of the H1 compliance switch.
        if (frozen || delayed) holdUntil = businessNow.plusDays(rhythm.withdrawCooldownDays());
        BigDecimal strongReviewThreshold = D2WithdrawalReviewThreshold.require(config);
        boolean strongReview = D2WithdrawalReviewThreshold.applies(strongReviewThreshold, amount);
        boolean smallAmountEligible = amount.compareTo(policy.smallAmountThresholdUsd()) <= 0;
        boolean zeroDayAutoReview = rhythm.withdrawCooldownDays() == 0;
        boolean fastTrack = (bankQuote == null || zeroDayAutoReview) && smallAmountEligible
                && !strongReview && !complianceReviewRequired && k4Score < riskFacts.k4BandLowMax()
                && "pass".equals(riskDecision.action());
        String riskRoute = strongReview && !frozen && !delayed ? "strong-review"
                : finalRiskRoute(k4Score, riskFacts, riskDecision, fastTrack);
        boolean complianceWaiting = WithdrawalCompliancePolicy.supports(chain) && complianceHoldDays > 0;
        String status = frozen ? "FROZEN" : fastTrack ? "EXTENDED_HOLD"
                : delayed || complianceWaiting ? "EXTENDED_HOLD" : "REVIEW_PENDING";
        String failureReason = frozen || delayed ? riskRouteEvidence(k4Score, riskFacts, riskDecision)
                : strongReview ? "A3_STRONG_REVIEW_THRESHOLD"
                : complianceReviewRequired ? WithdrawalCompliancePolicy.REVIEW_REQUIRED
                : fastTrack ? "H1_COOLDOWN_FAST_TRACK"
                : riskRouteEvidence(k4Score, riskFacts, riskDecision);
        LocalDateTime payoutDueAt = holdUntil.plusHours(policy.payoutSlaHours());
        var fundBefore = bankQuote==null ? withdrawalFunds.begin(userId) : null;
        if (mapper.reserveFunds(userId, amount, nexBurned, wallet.version()) != 1) {
            throw new BizException(409, "WITHDRAWAL_WALLET_CONFLICT");
        }
        WithdrawalWrite write = new WithdrawalWrite(
                userId, withdrawalNo, chain, amount, address, holdUntil, payoutDueAt,
                BigDecimal.ZERO, networkFee, networkFee, networkFee,
                penaltyPct, grossFee,
                nexBurned, nexOffsetRate, feeWaived, actualFee, netReceive,
                acceptedPolicyVersion, useNexFeeOffset, idempotencyKey,
                complianceThreshold,
                frozen ? "K3_RULE_FREEZE"
                        : delayed ? "K3_RULE_DELAY" : fastTrack
                            ? (holdUntil.equals(businessNow) ? "H1_ZERO_DAY_AUTO_REVIEW" : "H1_PHASE_COOLDOWN")
                            : complianceWaiting ? WithdrawalCompliancePolicy.HOLD_OWNER : null,
                "H1:M" + rhythm.currentMonth() + ":" + rhythm.currentPhase(),
                k4Priority, riskDecision.action(), k4Score, riskFacts.k4ModelVersion(), riskFacts.k4AsOf(),
                riskFacts.k4BandLowMax(), riskFacts.k4BandHighMin(), riskFacts.k4AutoEscalateScore(),
                status, failureReason,
                fastTrack ? "REVIEW_PASSED" : (bankQuote != null || frozen || delayed || complianceWaiting) ? "REVIEW_PENDING"
                        : "fast-pass".equals(riskRoute) ? "REVIEW_PASSED" : null, riskRoute);
        if (mapper.insertWithdrawal(write) != 1) throw new BizException(409, "WITHDRAWAL_CREATE_CONFLICT");
        if (riskDecision.held()) {
            withdrawalRiskRuleFacade.recordDecision(riskContext, riskDecision);
        }

        if (bankQuote == null) postWithdrawalLedgers(
                withdrawalNo, userId, amount, netReceive, actualNetworkFee, actualPenaltyFee, nexBurned, null);
        else {
            if (netReceive.compareTo(bankQuote.netUsdt()) != 0 || netReceive.add(actualFee).compareTo(amount) != 0)
                throw new BizException(409, "BANK_QUOTE_FEE_MISMATCH");
            postPositiveLedger(withdrawalNo + ":USDT:PRINCIPAL", userId, "WITHDRAW_NET_PRINCIPAL", "USDT", netReceive, "Bank payout net principal");
            postPositiveLedger(withdrawalNo + ":USDT:BANK_FEE", userId, "WITHDRAW_BANK_FEE", "USDT", actualFee, "D7 bank payout fee");
        }

        if(bankQuote==null) {
            if (mapper.commitWithdrawalAttempt(userId, idempotencyKey, withdrawalNo) != 1)
                throw new BizException(409, "WITHDRAWAL_ATTEMPT_COMMIT_CONFLICT");
            withdrawalFunds.reserved(fundBefore, withdrawalNo);
        }
        Attribution at = mapper.attribution(userId);
        if (at == null || at.accountAgeMonths() == null || !StringUtils.hasText(at.cohort())) {
            throw new BizException(409, "USER_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        Map<String, Object> detail = linked(
                "withdrawal_id", withdrawalNo, "amount_usdt", amount, "chain", chain,
                "network_confirm_usd", networkFee, "network_fee", networkFee,
                "policy_version", acceptedPolicyVersion, "use_nex_fee_offset", useNexFeeOffset,
                "penalty_fee_rate", penaltyPct, "penalty_fee", penaltyFee,
                "gross_fee", grossFee, "nex_burned", nexBurned,
                "fee_waived", feeWaived,
                "penalty_fee_waived", penaltyFeeWaived, "network_fee_waived", networkFeeWaived,
                "actual_penalty_fee", actualPenaltyFee, "actual_network_fee", actualNetworkFee,
                "actual_fee", actualFee, "net_receive", netReceive,
                "cooldown_days", rhythm.withdrawCooldownDays(), "hold_until", holdUntil,
                "compliance_review_required", complianceReviewRequired,
                "compliance_review_threshold_usdt", complianceThreshold,
                "compliance_hold_applies", complianceHoldApplies, "compliance_hold_days", complianceHoldDays,
                "small_amount_auto_review", fastTrack,
                "small_amount_threshold_usd", policy.smallAmountThresholdUsd(),
                "payout_sla_hours", policy.payoutSlaHours(), "payout_due_at", payoutDueAt,
                "risk_route", riskRoute, "k3_risk_route", riskDecision.action(),
                "strong_review", strongReview,
                "strong_review_threshold_usdt", strongReviewThreshold,
                "risk_rule_id", riskDecision.primaryRuleId(), "k4_priority", k4Priority,
                "k4_risk_score", riskFacts.k4RiskScore(), "k4_model_version", riskFacts.k4ModelVersion(),
                "k4_as_of", riskFacts.k4AsOf());
        audit.recordRequired(AuditLogWriteRequest.builder().action("D2_WITHDRAWAL_SUBMITTED")
                .resourceType("WITHDRAWAL").resourceId(withdrawalNo).bizNo(withdrawalNo)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .riskLevel("HIGH").result("SUCCESS").detail(detail).build());
        outbox.publishUserEvent("WITHDRAWAL", withdrawalNo, "withdraw.submitted", userId,
                normalizePhase(at.phase()), at.accountAgeMonths(), at.cohort(), detail);
        if (k4Score >= riskFacts.k4AutoEscalateScore()) {
            outbox.publishUserEvent("WITHDRAWAL", withdrawalNo, "risk.withdraw_escalated", userId,
                    normalizePhase(at.phase()), at.accountAgeMonths(), at.cohort(), linked(
                            "withdrawal_id", withdrawalNo, "user_no", riskFacts.userNo(),
                            "risk_score", k4Score, "priority", k4Priority,
                            "notify_permission", "risk_k4_user_override", "model_version", riskFacts.k4ModelVersion(),
                            "score_as_of", riskFacts.k4AsOf()));
        }
        if (riskDecision.held()) {
            outbox.publishUserEvent("WITHDRAWAL", withdrawalNo, "risk.withdraw_held", userId,
                    normalizePhase(at.phase()), at.accountAgeMonths(), at.cohort(), linked(
                            "rule_id", riskDecision.primaryRuleId(),
                            "action", riskDecision.action(),
                            "withdrawalId", withdrawalNo,
                            "amountUsdt", amount,
                            "dimension", riskDecision.primaryDimension(),
                            "ts", System.currentTimeMillis()));
        }
        return ApiResult.ok(linked(
                "withdrawalNo", withdrawalNo, "amount", amount, "chain", chain, "status", status,
                "holdUntil", holdUntil, "networkConfirmUsd", networkFee,
                "smallAmountEligible", smallAmountEligible, "payoutDueAt", payoutDueAt,
                "networkFee", networkFee, "penaltyFeeRate", penaltyPct,
                "penaltyFee", penaltyFee, "grossFee", grossFee,
                "nexBurned", nexBurned, "feeWaived", feeWaived,
                "penaltyFeeWaived", penaltyFeeWaived, "networkFeeWaived", networkFeeWaived,
                "actualPenaltyFee", actualPenaltyFee, "actualNetworkFee", actualNetworkFee,
                "actualFee", actualFee,
                "netReceive", netReceive, "policyVersion", acceptedPolicyVersion,
                "complianceReviewRequired", complianceReviewRequired,
                "complianceHoldApplies", complianceHoldApplies, "complianceHoldDays", complianceHoldDays,
                "useNexFeeOffset", useNexFeeOffset,
                "riskRoute", riskRoute, "k3RiskRoute", riskDecision.action(),
                "strongReview", strongReview, "strongReviewRequired", strongReview,
                "k4Priority", k4Priority,
                "riskRuleId", riskDecision.primaryRuleId(),
                "idSource", "server"));
    }

    /**
     * There is no automatic bridge between acceptance funds fixtures and a real
     * withdrawal.  This must run before the idempotency table, user lock and
     * every wallet/order/ledger/audit/outbox interaction.
     */
    private void requireProductionWithdrawalSubject(Long userId) {
        boolean development = false;
        boolean production = isProductionOrDefaultProfile(environment.getActiveProfiles());
        if (!development && !production) {
            throw new BizException(503, "WITHDRAWAL_PRODUCTION_PROFILE_REQUIRED");
        }
        if (userId == null || userId <= 0) return;
        Integer sandbox = mapper.isSandboxUser(userId);
        if (production && Integer.valueOf(1).equals(sandbox)) {
            throw new BizException(403, "WITHDRAWAL_SANDBOX_USER_FORBIDDEN");
        }
    }

    private boolean isProductionOrDefaultProfile(String... profiles) {
        return FundsSandboxProfileGuard.isStrictProductionProfile(profiles);
    }

    private int validatedDailyLimit() {
        return validatedDailyLimit(() -> requiredDecimal("withdrawal.daily_count_limit"));
    }

    private int validatedDailyLimit(java.util.function.Supplier<BigDecimal> read) {
        try {
            int value = read.get().intValueExact();
            if (value < 1 || value > 10) throw new ArithmeticException("range");
            return value;
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_DAILY_LIMIT_INVALID");
        }
    }

    BigDecimal validatedBalanceMaxRatio() {
        return validatedBalanceMaxRatio(() -> requiredDecimal("withdrawal.max_balance_pct"));
    }

    private BigDecimal validatedBalanceMaxRatio(java.util.function.Supplier<BigDecimal> read) {
        BigDecimal value;
        try {
            value = read.get();
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_BALANCE_RATIO_INVALID");
        }
        if (value.signum() <= 0 || value.compareTo(BigDecimal.ONE) > 0) {
            throw new BizException(503, "D5_BALANCE_RATIO_INVALID");
        }
        return value;
    }

    private boolean validK4Thresholds(WithdrawalRiskFacts facts) {
        return facts.k4BandLowMax() != null && facts.k4BandHighMin() != null
                && facts.k4AutoEscalateScore() != null
                && facts.k4BandLowMax() >= 0
                && facts.k4BandLowMax() < facts.k4BandHighMin()
                && facts.k4BandHighMin() <= 100
                && facts.k4AutoEscalateScore() >= facts.k4BandHighMin()
                && facts.k4AutoEscalateScore() <= 100;
    }

    private String k4Priority(int score, WithdrawalRiskFacts facts) {
        if (score >= facts.k4AutoEscalateScore()) return "ESCALATED";
        if (score >= facts.k4BandHighMin()) return "HIGH";
        if (score >= facts.k4BandLowMax()) return "NORMAL";
        return "LOW";
    }

    private String finalRiskRoute(
            int k4Score, WithdrawalRiskFacts facts,
            WithdrawalRiskDecision k3Decision, boolean fastTrack) {
        if ("freeze".equals(k3Decision.action())) return "freeze";
        if ("delay".equals(k3Decision.action())) return "delay";
        if (k4Score >= facts.k4AutoEscalateScore()) return "escalated-manual";
        if (k4Score >= facts.k4BandHighMin()) return "high-manual";
        if (k3Decision.held()) return k3Decision.action();
        if (k4Score >= facts.k4BandLowMax()) return "manual";
        return fastTrack ? "fast-pass" : "manual";
    }

    private String riskRouteEvidence(
            int k4Score, WithdrawalRiskFacts facts,
            WithdrawalRiskDecision k3Decision) {
        String k3 = k3Decision.held()
                ? "K3_ROUTE:" + k3Decision.action() + ":" + k3Decision.primaryRuleId() : null;
        String k4 = k4Score >= facts.k4AutoEscalateScore() ? "K4_ESCALATED:" + k4Score
                : k4Score >= facts.k4BandHighMin() ? "K4_HIGH_PRIORITY:" + k4Score
                : k4Score >= facts.k4BandLowMax() ? "K4_MANUAL:" + k4Score : null;
        return java.util.stream.Stream.of(k3, k4)
                .filter(StringUtils::hasText)
                .collect(java.util.stream.Collectors.collectingAndThen(
                        java.util.stream.Collectors.joining(";"), value -> value.isEmpty() ? null : value));
    }

    void postWithdrawalLedgers(
            String withdrawalNo,
            Long userId,
            BigDecimal amount,
            BigDecimal netReceive,
            BigDecimal actualNetworkFee,
            BigDecimal actualPenaltyFee,
            BigDecimal nexBurned,
            WalletRow walletBefore) {
        BigDecimal totalUsdtOut = netReceive.add(actualNetworkFee).add(actualPenaltyFee);
        if (totalUsdtOut.compareTo(amount) != 0) {
            throw new BizException(503, "D5_LEDGER_COMPONENT_INVARIANT_BROKEN");
        }
        BigDecimal afterPrincipal = walletBefore == null ? null : walletBefore.usdtAvailable().subtract(netReceive);
        BigDecimal afterNetworkFee = afterPrincipal == null ? null : afterPrincipal.subtract(actualNetworkFee);
        BigDecimal afterPenaltyFee = afterNetworkFee == null ? null : afterNetworkFee.subtract(actualPenaltyFee);
        BigDecimal afterNex = walletBefore == null ? null : safe(walletBefore.nexAvailable()).subtract(nexBurned);
        postPositiveLedger(
                withdrawalNo + ":USDT:PRINCIPAL", userId, "WITHDRAW_NET_PRINCIPAL", "USDT",
                netReceive, "D2 withdrawal net principal", afterPrincipal);
        postPositiveLedger(
                withdrawalNo + ":USDT:NETWORK_FEE", userId, "WITHDRAW_NETWORK_FEE", "USDT",
                actualNetworkFee, "D5 actual network fee after UVT offset", afterNetworkFee);
        postPositiveLedger(
                withdrawalNo + ":USDT:PENALTY_FEE", userId, "WITHDRAW_PENALTY_FEE", "USDT",
                actualPenaltyFee, "H1 actual withdrawal penalty after UVT offset", afterPenaltyFee);
        postPositiveLedger(
                withdrawalNo + ":NEX:OFFSET", userId, "WITHDRAW_FEE_OFFSET", "UVT",
                nexBurned, "D5 UVT fee offset; penalty first, then network fee", afterNex);
    }

    private void postPositiveLedger(
            String bizNo,
            Long userId,
            String bizType,
            String asset,
            BigDecimal amount,
            String remark) {
        postPositiveLedger(bizNo, userId, bizType, asset, amount, remark, null);
    }

    private void postPositiveLedger(String bizNo, Long userId, String bizType, String asset,
                                    BigDecimal amount, String remark, BigDecimal balanceAfter) {
        if (amount.signum() <= 0) return;
        if (balanceAfter == null) {
            ledgerPostingFacade.postLedgerEntry(bizNo, userId, bizType, asset, "OUT", amount, "POSTED", remark);
        } else {
            ledgerPostingFacade.postLedgerEntryWithBalanceAfter(bizNo, userId, bizType, asset, "OUT", amount,
                    balanceAfter, "POSTED", remark);
        }
    }

    private PolicySnapshot currentPolicy() {
        Map<String, String> policyValues;
        try {
            policyValues = config.activeValuesByKeys(List.of(
                    "withdrawal.d5.version", PayoutAddressProtection.QUOTE_VERSION_KEY, "withdrawal.network_confirm_fee_usd.trc20",
                    "withdrawal.network_confirm_fee_usd.bep20", "withdrawal.network_confirm_fee_usd.erc20",
                    "withdrawal.nex_fee_offset_rate", "withdrawal.small_amount_threshold_usd",
                    "withdrawal.payout_sla_hours", "withdrawal.trc20.enabled",
                    "withdrawal.bep20.enabled", "withdrawal.erc20.enabled", WithdrawalMinimumAmount.CONFIG_KEY));
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_POLICY_VERSION_UNAVAILABLE");
        }
        return currentPolicy(policyValues, () -> networkPolicy.enabledNetworks(policyValues));
    }

    private PolicySnapshot currentPolicy(Map<String, String> policyValues, java.util.function.Supplier<List<String>> enabledNetworks) {
        long version;
        try {
            String versionKey = policyValues.containsKey(PayoutAddressProtection.QUOTE_VERSION_KEY)
                    ? PayoutAddressProtection.QUOTE_VERSION_KEY : "withdrawal.d5.version";
            version = requiredDecimal(versionKey, policyValues).longValueExact();
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_POLICY_VERSION_UNAVAILABLE");
        }
        Map<String, BigDecimal> fees = new LinkedHashMap<>();
        fees.put("trc20", requiredDecimal("withdrawal.network_confirm_fee_usd.trc20", policyValues));
        fees.put("bep20", requiredDecimal("withdrawal.network_confirm_fee_usd.bep20", policyValues));
        fees.put("erc20", requiredDecimal("withdrawal.network_confirm_fee_usd.erc20", policyValues));
        if (fees.values().stream().anyMatch(fee -> fee.signum() < 0
                || fee.compareTo(new BigDecimal("25")) > 0
                || fee.multiply(new BigDecimal("2")).stripTrailingZeros().scale() > 0)) {
            throw new BizException(503, "D5_NETWORK_FEE_INVALID");
        }
        BigDecimal nexOffsetRate = requiredDecimal("withdrawal.nex_fee_offset_rate", policyValues);
        if (nexOffsetRate.signum() <= 0) throw new BizException(503, "D5_NEX_OFFSET_INVALID");
        BigDecimal smallAmountThresholdUsd = requiredDecimal("withdrawal.small_amount_threshold_usd", policyValues);
        int payoutSlaHours;
        try {
            payoutSlaHours = requiredDecimal("withdrawal.payout_sla_hours", policyValues).intValueExact();
        } catch (ArithmeticException ex) {
            throw new BizException(503, "D5_PAYOUT_SLA_INVALID");
        }
        if (smallAmountThresholdUsd.signum() < 0
                || smallAmountThresholdUsd.compareTo(new BigDecimal("500")) > 0
                || payoutSlaHours < 1 || payoutSlaHours > 168) {
            throw new BizException(503, "D5_WD01_CONFIG_INVALID");
        }
        List<String> enabled = enabledNetworks.get();
        GrowthRhythmSnapshot rhythm = growthRhythmFacade.snapshot();
        WithdrawalCompliancePolicy compliance = WithdrawalCompliancePolicy.require(rhythm);
        BigDecimal minUsdt = WithdrawalMinimumAmount.fromConfig(policyValues.get(WithdrawalMinimumAmount.CONFIG_KEY));

        String versionMaterial = version + "|" + fees + "|" + nexOffsetRate.stripTrailingZeros().toPlainString()
                + "|" + smallAmountThresholdUsd.stripTrailingZeros().toPlainString()
                + "|" + payoutSlaHours + "|" + enabled;
        return new PolicySnapshot(version, Map.copyOf(fees), nexOffsetRate, smallAmountThresholdUsd,
                payoutSlaHours, minUsdt, enabled, rhythm, hash(versionMaterial),
                hash(versionMaterial + "|" + compliance.versionMaterial() + "|" + minUsdt));
    }

    /** D7 keeps its existing D5-only quote contract; USDT compliance policy does not change bank routing. */
    String bankPolicyVersion() {
        return currentPolicy().bankPolicyVersion();
    }

    private void addPayoutRefundHistory(Long userId, List<Map<String, Object>> withdrawals) {
        if (withdrawals.isEmpty()) return;
        List<String> numbers = withdrawals.stream().map(row -> (String) row.get("withdrawalNo")).toList();
        var refunds = mapper.withdrawalRefundFacts(userId, numbers).stream()
                .collect(Collectors.groupingBy(WithdrawalRefundFact::withdrawalNo));
        List<Map<String, Object>> debitRows = refunds.isEmpty() ? List.of()
                : mapper.withdrawalRefundDebitLedgers(userId, List.copyOf(refunds.keySet()));
        var debits = debitRows.stream().collect(Collectors.groupingBy(debit -> (String) debit.get("withdrawalNo"),
                Collectors.groupingBy(debit -> ((Number) debit.get("payoutAttemptNo")).intValue())));
        for (var row : withdrawals) {
            String no = (String) row.get("withdrawalNo");
            var withdrawalDebits = debits.getOrDefault(no, Map.of());
            var history = refunds.getOrDefault(no, List.of()).stream()
                    .filter(refund -> hasPayoutRefundReservation(userId, row, refund,
                            withdrawalDebits.getOrDefault(refund.payoutAttemptNo(), List.of())))
                    .sorted(Comparator.comparingInt(WithdrawalRefundFact::payoutAttemptNo))
                    .toList();
            row.put("payoutRefundHistory", history.stream().map(refund -> linked(
                    "payoutAttemptNo", refund.payoutAttemptNo(), "usdtRefunded", refund.usdtRefunded(),
                    "nexRefunded", refund.nexRefunded(), "refundedAt", refund.refundedAt())).toList());
            if (history.isEmpty()) continue;
            var latestUvtRefund = history.stream()
                    .filter(refund -> refund.nexRefundedAt() != null && refund.nexRefunded().signum() > 0)
                    .max(Comparator.comparing(WithdrawalRefundFact::nexRefundedAt)
                            .thenComparingInt(WithdrawalRefundFact::payoutAttemptNo))
                    .orElse(history.get(0));
            row.put("nexRefunded", latestUvtRefund.nexRefunded());
            row.put("nexRefundedAt", latestUvtRefund.nexRefundedAt());
        }
    }

    private boolean hasPayoutRefundReservation(Long userId, Map<String, Object> row, WithdrawalRefundFact refund,
                                               List<Map<String, Object>> debits) {
        var reservation = new LinkedHashMap<>(row);
        reservation.put("userId", userId);
        if (refund.payoutAttemptNo() > 1) {
            reservation.put("withdrawalNo", refund.withdrawalNo() + ":R" + refund.payoutAttemptNo());
        }
        return SupportWithdrawalFundSourceService.reservationLedgers(reservation, debits);
    }

    private void addComplianceSnapshots(Long userId, List<Map<String, Object>> withdrawals) {
        if (withdrawals.isEmpty()) return;
        List<String> numbers = withdrawals.stream().map(row -> String.valueOf(row.get("withdrawalNo"))).toList();
        Map<String, AppWithdrawalMapper.WithdrawalComplianceSnapshot> snapshots = new LinkedHashMap<>();
        for (var snapshot : mapper.withdrawalComplianceSnapshots(userId, numbers)) {
            snapshots.put(snapshot.withdrawalNo(), snapshot);
        }
        for (var row : withdrawals) {
            var snapshot = snapshots.get(String.valueOf(row.get("withdrawalNo")));
            if (snapshot == null || snapshot.complianceReviewRequired() == null) continue;
            row.put("complianceReviewRequired", snapshot.complianceReviewRequired());
            row.put("complianceHoldApplies", snapshot.complianceHoldApplies());
            row.put("complianceHoldDays", snapshot.complianceHoldDays());
        }
    }

    private boolean cryptoPayoutAllowed() {
        return !providerMode() || providerPayout.enabled();
    }

    private boolean providerMode() {
        return "PROVIDER".equalsIgnoreCase(environment.getProperty("nexion.finance.cregis.mode", "DISABLED"));
    }

    private boolean withdrawGateEnabled() {
        return KillSwitchState.enabled(
                Optional.ofNullable(mapper.emergencyValue(WITHDRAW_KILLSWITCH_KEY)),
                Optional.ofNullable(mapper.emergencyValue(WITHDRAW_LEGACY_KILLSWITCH_KEY)));
    }

    private BigDecimal requiredDecimal(String key) {
        return requiredDecimal(key, () -> config.activeValue(key));
    }

    private BigDecimal requiredDecimal(String key, Map<String, String> values) {
        return requiredDecimal(key, () -> Optional.ofNullable(values.get(key)));
    }

    private BigDecimal requiredDecimal(String key, java.util.function.Supplier<Optional<String>> read) {
        try {
            return read.get().filter(StringUtils::hasText)
                    .map(String::trim).map(BigDecimal::new)
                    .orElseThrow(() -> new IllegalStateException(key));
        } catch (RuntimeException ex) {
            throw new BizException(503, "D5_CONFIG_UNAVAILABLE");
        }
    }

    private BigDecimal money(BigDecimal value) {
        if (value == null) throw new BizException(422, "WITHDRAWAL_AMOUNT_REQUIRED");
        try {
            return value.setScale(6, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException ex) {
            throw new BizException(422, "WITHDRAWAL_AMOUNT_SCALE_INVALID");
        }
    }

    private BigDecimal ratio(BigDecimal value) {
        BigDecimal result = value == null ? null : value;
        if (result == null) throw new BizException(503, "H1_WITHDRAWAL_PENALTY_INVALID");
        return result.compareTo(BigDecimal.ONE) > 0 ? result.movePointLeft(2) : result;
    }

    private String networkKey(String chain) {
        return switch (chain) {
            case "USDT-TRC20" -> "trc20";
            case "USDT-BEP20" -> "bep20";
            case "USDT-ERC20" -> "erc20";
            default -> throw new BizException(422, "WITHDRAWAL_CHAIN_INVALID");
        };
    }

    private String normalizeChain(String value) {
        String result = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!CHAINS.contains(result)) throw new BizException(422, "WITHDRAWAL_CHAIN_INVALID");
        return result;
    }

    private boolean payoutAddressMatches(String chain, String submitted, String configured) {
        if (!StringUtils.hasText(submitted) || !StringUtils.hasText(configured)) return false;
        String expected = configured.trim();
        if("USDT-TRC20".equals(chain))return ffdd.opsconsole.finance.cregis.CregisNetwork.TRC20.validAddress(submitted)
                && submitted.equals(expected);
        // TRON Base58 is case-sensitive. Only EVM hexadecimal addresses may be
        // compared case-insensitively after their format was validated when saved.
        return "USDT-ERC20".equals(chain)
                && submitted.matches("^0x[0-9a-fA-F]{40}$")
                && expected.matches("^0x[0-9a-fA-F]{40}$")
                ? submitted.equalsIgnoreCase(expected)
                : submitted.equals(expected);
    }

    private String normalizeAddress(String value) {
        String result = value == null ? "" : value.trim();
        if (result.length() < 11 || result.length() > 128 || !result.matches("[A-Za-z0-9:_-]+")) {
            throw new BizException(422, "WITHDRAWAL_ADDRESS_INVALID");
        }
        return result;
    }

    private String requireKey(String value) {
        if (!StringUtils.hasText(value) || value.trim().length() > 128) {
            throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        return value.trim();
    }

    private String normalizePhase(String phase) {
        String result = phase == null ? "P1" : phase.trim().toUpperCase(Locale.ROOT);
        return result.matches("P[1-6]") ? result : "P1";
    }

    private static BigDecimal safe(BigDecimal value) { return value == null ? BigDecimal.ZERO : value; }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Map<String, Object> linked(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return map;
    }

    private static BigDecimal requireMinUsdt(BigDecimal value) {
        if (value == null) throw new BizException(503, "D5_CONFIG_UNAVAILABLE");
        return value;
    }

    private record PolicySnapshot(
            long version,
            Map<String, BigDecimal> networkConfirmFeeUsd,
            BigDecimal nexFeeOffsetRate,
            BigDecimal smallAmountThresholdUsd,
            int payoutSlaHours,
            BigDecimal minUsdt,
            List<String> enabledNetworks,
            GrowthRhythmSnapshot rhythm,
            String bankPolicyVersion,
            String policyVersion) {
        BigDecimal requireMinUsdt() {
            return AppWithdrawalService.requireMinUsdt(minUsdt);
        }
    }
}
