package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.growth.dto.ReferralRewardParamUpdateRequest;
import ffdd.opsconsole.growth.dto.AcceptanceSandboxReferralSettlementRequest;
import ffdd.opsconsole.growth.dto.ReferralSettlementRunRequest;
import ffdd.opsconsole.growth.domain.ReferralRewardPublicConfigView;
import ffdd.opsconsole.growth.domain.WelcomeGiftStatus;
import ffdd.opsconsole.growth.mapper.ReferralRewardMapper;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.finance.application.EarningsReleaseService;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.time.Instant;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.core.env.Environment;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class OpsReferralRewardService {
    private static final ZoneId DATABASE_ZONE = StorageTime.ZONE;
    private static final String SETTLEMENT_ENVIRONMENT = "PRODUCTION";
    private static final String EFFECTIVE_AT_KEY = "K.rewards.referral.effectiveAt";
    private static final String VERSION_KEY = "K.rewards.referral.version";
    private static final String ENABLED_KEY = "K.rewards.referral.enabled";
    static final String AUTO_SETTLE_PARAM = "autoSettle.enabled";
    static final String NEWCOMER_DELAY_PARAM = "newcomer.delayHours";
    static final String INVITER_DELAY_PARAM = "inviter.delayHours";
    private static final String FREEZE_GIFT_KEY = "auth.risk.h5_freeze_newcomer_gift";
    private static final int AUTO_BATCH_LIMIT = 100;
    private static final String AUTO_REASON = "系统自动结算到时效且符合资格的新人礼与邀请奖励";
    static final String REWARD_DISABLED = "REFERRAL_REWARD_DISABLED";
    private static final Set<String> COVERAGE_BLOCKS = Set.of(
            "B1_COVERAGE_DATA_UNAVAILABLE", "B1_COVERAGE_BELOW_REDLINE");
    private static final String PRIOR_POLICY_KEY = "K.rewards.referral.priorPolicy";
    // This product ceiling is exact in JavaScript and remains below DECIMAL(18,6).
    private static final BigDecimal MAX_EFFECTIVE_REWARD = new BigDecimal("999999999.000000");
    // H1 payout multipliers are bounded to 4x. Capping the editable base here
    // prevents a later valid H1 change from making H8 unreadable or unpayable.
    private static final BigDecimal MAX_INVITER_BASE = new BigDecimal("249999999.750000");
    private static final Map<String, String> STORAGE_KEYS = Map.of(
            "enabled", ENABLED_KEY,
            AUTO_SETTLE_PARAM, "K.rewards.referral.autoSettle.enabled",
            NEWCOMER_DELAY_PARAM, "K.rewards.welcomeGift.delayHours",
            INVITER_DELAY_PARAM, "K.rewards.inviterReward.delayHours",
            "newcomer.usdt", "K.rewards.welcomeGift.usdtAmount",
            "newcomer.nex", "K.rewards.welcomeGift.nexAmount",
            "newcomer.lockMode", "K.rewards.welcomeGift.lockMode",
            "inviter.nex", "K.rewards.inviterReward.nexAmount");
    // Money defaults must be fail-safe. Product prototypes used 5/20/200 as display
    // samples; carrying those values into the real ledger would create unapproved awards.
    private static final Map<String, String> SAFE_DEFAULTS = Map.of(
            "enabled", "false",
            AUTO_SETTLE_PARAM, "false",
            NEWCOMER_DELAY_PARAM, "0", INVITER_DELAY_PARAM, "0",
            "newcomer.usdt", "0", "newcomer.nex", "0",
            "newcomer.lockMode", "risk_bucket", "inviter.nex", "0");
    private static final Set<String> PARAMS = STORAGE_KEYS.keySet();
    private final ReferralRewardMapper mapper;
    private final PlatformConfigFacade config;
    private final TreasuryLedgerPostingFacade ledger;
    private final AuditLogService audit;
    private final AdminIdempotencyService idempotency;
    private final TreasuryCoverageFacade coverage;
    private final EventOutboxService outbox;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final EarningsReleaseService earningsReleaseService;
    private final Environment environment;
    private final Clock clock;
    private final H8AcceptanceSandboxRunScope sandboxRunScope;
    private final H8AcceptanceSandboxCommandService sandboxCommands;
    private final H8AcceptanceSandboxAuditService sandboxAudit;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> overview() {
        return overview(null, 20);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> overview(Long cursor, Integer requestedPageSize) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_OVERVIEW_FORBIDDEN_IN_SANDBOX");
        if (cursor != null && cursor <= 0) {
            throw new BizException(422, "H8_SETTLEMENT_CURSOR_INVALID");
        }
        int pageSize = requestedPageSize == null ? 20 : Math.max(1, Math.min(100, requestedPageSize));
        int accountSandbox = canonicalAccountSandbox();
        boolean autoEnabled = autoSettlementEnabled();
        Map<String, Object> params = new LinkedHashMap<>();
        PARAMS.stream().sorted().forEach(key -> params.put(key, switch (key) {
            case "enabled" -> referralEnabled();
            case AUTO_SETTLE_PARAM -> autoEnabled;
            case NEWCOMER_DELAY_PARAM, INVITER_DELAY_PARAM -> delayHours(key);
            case "newcomer.lockMode" -> lockMode();
            default -> amount(key);
        }));
        boolean enabled = referralEnabled();
        EffectiveRewards effectiveRewards = effectiveRewards();
        LocalDateTime effectiveAt = effectiveAtRequired();
        String currentLockMode = lockMode();
        long currentVersion = version(config.activeValue(VERSION_KEY).orElse("1"));
        String snapshotHash = rewardSnapshotHash(
                currentVersion, enabled, effectiveAt, currentLockMode, effectiveRewards);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("params", params);
        result.put("enabled", enabled);
        result.put("rhythmMonth", effectiveRewards.rhythmMonth());
        result.put("newcomerMultiplier", effectiveRewards.newcomerMultiplier());
        result.put("inviterMultiplier", effectiveRewards.inviterMultiplier());
        result.put("effectiveRewards", Map.of(
                "newcomer.usdt", effectiveRewards.newcomerUsdt(),
                "newcomer.nex", effectiveRewards.newcomerNex(),
                "inviter.nex", effectiveRewards.inviterNex()));
        List<PriorPolicy> priorPolicies = priorPolicies();
        var pending = pendingCounts(enabled, effectiveAt, effectiveRewards, currentLockMode, priorPolicies, accountSandbox);
        long blockedByK2 = rewardCohorts(enabled, effectiveAt, effectiveRewards, currentLockMode, priorPolicies).stream()
                .mapToLong(cohort -> mapper.blockedRewardCandidates(cohort.effectiveAt(), cohort.effectiveUntil(),
                        accountSandbox, "risk_bucket".equals(cohort.lockMode()), hasNewcomerReward(cohort.rewards())))
                .sum();
        result.put("pending", pending.pending());
        Map<String, Object> automatic = new LinkedHashMap<>();
        automatic.put("minAgeHours", 24);
        automatic.put("pendingObserving", 0);
        automatic.put("lastRun", lastAutoSettlementRun());
        result.put("autoSettle", automatic);
        result.put("freezeGiftOnRegistration", freezeGiftOnRegistration());
        var done = mapper.settledRewardCounts(accountSandbox);
        result.put("settled", done.people());
        result.put("legs", Map.of(
                "newcomer", Map.of("pending", pending.newcomerPending(), "waiting", pending.newcomerWaiting(), "settled", done.newcomer()),
                "inviter", Map.of("pending", pending.inviterPending(), "waiting", pending.inviterWaiting(), "settled", done.inviter())));
        result.put("blockedByK2", blockedByK2);
        List<Map<String, Object>> queried = mapper.recentSettlementsPage(accountSandbox, cursor, pageSize + 1);
        List<Map<String, Object>> fetched = queried == null ? List.of() : queried;
        boolean hasMore = fetched.size() > pageSize;
        List<Map<String, Object>> visible = fetched.stream().limit(pageSize).toList();
        Map<String, ffdd.opsconsole.shared.audit.AuditLogService.H8SettlementBatch> settlementBatches =
                audit.findH8SettlementBatches(visible.stream()
                        .map(row -> row.get("settlementNo"))
                        .filter(java.util.Objects::nonNull)
                        .map(String::valueOf)
                        .filter(value -> !value.isBlank())
                        .toList());
        Map<String, Long> frozenByTrace = new LinkedHashMap<>();
        List<Map<String, Object>> page = visible.stream().map(row -> {
            Map<String, Object> publicRow = new LinkedHashMap<>(row);
            publicRow.remove("rowId");
            Object createdAt = publicRow.get("createdAt");
            LocalDateTime createdAtLocal = createdAt instanceof LocalDateTime value ? value
                    : createdAt instanceof java.sql.Timestamp value ? value.toLocalDateTime() : null;
            publicRow.put("createdAt", createdAtLocal == null ? null
                    : createdAtLocal.atZone(DATABASE_ZONE).toOffsetDateTime().toString());
            String settlementNo = String.valueOf(publicRow.get("settlementNo"));
            var batch = settlementBatches.get(settlementNo);
            if (batch == null || !batch.complete() || batch.settlementNos().isEmpty()) {
                publicRow.put("frozenCount", null);
            } else {
                publicRow.put("frozenCount", frozenByTrace.computeIfAbsent(batch.traceId(),
                        ignored -> mapper.countHoldsBySettlementNos(batch.settlementNos())));
            }
            boolean showActors = batch != null && !"AUTO".equals(publicRow.get("trigger"));
            publicRow.put("proposerName", showActors ? batch.proposerName() : null);
            publicRow.put("approverName", showActors ? batch.approverName() : null);
            publicRow.put("proposerAccount", showActors ? batch.proposerAccount() : null);
            publicRow.put("approverAccount", showActors ? batch.approverAccount() : null);
            return publicRow;
        }).toList();
        String nextCursor = hasMore && !fetched.isEmpty()
                ? String.valueOf(fetched.get(pageSize - 1).get("rowId")) : "";
        result.put("recentSettlements", page);
        result.put("settlementPageSize", pageSize);
        result.put("settlementHasMore", hasMore);
        result.put("settlementNextCursor", nextCursor);
        result.put("source", "nx_user.sponsor_user_id");
        result.put("settlementMode", "REAL_WALLET_LEDGER");
        result.put("effectiveAt", effectiveAt.atZone(DATABASE_ZONE).toInstant());
        result.put("version", currentVersion);
        result.put("rewardSnapshotHash", snapshotHash);
        return result;
    }

    private ReferralRewardMapper.RewardCounts pendingCounts(boolean enabled, LocalDateTime effectiveAt,
            EffectiveRewards rewards, String lockMode, List<PriorPolicy> policies, int accountSandbox) {
        RewardCutoffs cutoffs = timingCutoffs(clock.instant(), false);
        var counts = new ReferralRewardMapper.RewardCounts(0, 0, 0, 0, 0);
        for (PriorPolicy policy : rewardCohorts(enabled, effectiveAt, rewards, lockMode, policies)) {
            counts = counts.add(mapper.rewardCounts(policy.effectiveAt(), policy.effectiveUntil(), accountSandbox,
                    "risk_bucket".equals(policy.lockMode()), hasNewcomerReward(policy.rewards()), cutoffs.newcomer(), cutoffs.inviter()));
        }
        return counts;
    }

    private Map<String, Object> lastAutoSettlementRun() {
        var state = mapper.autoSettlementState();
        if (state.finishedAt() == null) return null;
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("at", state.finishedAt().atZone(DATABASE_ZONE).toOffsetDateTime().toString());
        run.put("status", state.reason() == null ? "COMPLETED" : "BLOCKED");
        run.put("reason", state.reason());
        run.put("settled", state.settled());
        run.put("skipped", state.skipped());
        return run;
    }

    /** Read-only preflight for one newbie; uses the same production qualification query as settlement, never writes. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> settlementEligibility(Long invitedUserId) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_SETTLEMENT_FORBIDDEN_IN_SANDBOX");
        if (invitedUserId == null || invitedUserId <= 0 || invitedUserId > 9_007_199_254_740_991L) {
            throw new BizException(422, "REFERRAL_REWARD_INVITED_USER_INVALID");
        }
        RewardSnapshot reward = rewardSnapshot();
        var cohorts = rewardCohorts(reward.enabled(), reward.effectiveAt(), reward.rewards(), reward.lockMode(), priorPolicies());
        var snapshot = mapper.eligibilitySnapshot(invitedUserId);
        LocalDateTime registeredAt = snapshot == null ? null : snapshot.createdAt();
        var policy = policyAt(cohorts, registeredAt);
        boolean configReady = !cohorts.isEmpty();
        boolean newcomerSettled = snapshot != null && snapshot.newcomerSettled();
        Boolean inviterSettled = snapshot == null ? null : snapshot.inviterSettled();
        boolean newcomerRemaining = policy != null && hasNewcomerReward(policy.rewards()) && !newcomerSettled;
        boolean inviterRemaining = policy != null && Boolean.FALSE.equals(inviterSettled) && !snapshot.legacySettlement();
        boolean settled = (newcomerSettled || Boolean.TRUE.equals(inviterSettled)) && !newcomerRemaining && !inviterRemaining;
        var pending = snapshot == null || !reward.enabled() ? null : firstCandidate(cohorts, 0, invitedUserId, false);
        var riskScope = snapshot == null || !reward.enabled() || pending != null
                ? pending : firstCandidate(cohorts, 0, invitedUserId, true);
        var legsToSettle = new java.util.ArrayList<String>(2);
        if (pending != null && pending.candidate().newcomerDue()) legsToSettle.add("NEWCOMER");
        if (pending != null && pending.candidate().inviterDue()) legsToSettle.add("INVITER");
        Boolean riskBlocked = riskScope == null ? null : pending == null;
        boolean freezeGift = snapshot != null && Boolean.TRUE.equals(snapshot.freezeGift());
        var releaseHolds = snapshot == null ? List.<ReferralRewardMapper.GiftHold>of() : mapper.releaseCandidates(invitedUserId);
        boolean firstPaidOrder = snapshot != null && mapper.firstPaidOrderCount(invitedUserId) > 0;
        boolean releasePossible = settled && freezeGift && firstPaidOrder && releaseHolds.stream().anyMatch(this::giftReleaseAllowed);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("invitedUserId", invitedUserId);
        result.put("effectiveAt", reward.effectiveAt().atZone(DATABASE_ZONE).toOffsetDateTime().toString());
        result.put("configReady", configReady);
        result.put("registeredAt", registeredAt == null ? null : registeredAt.atZone(DATABASE_ZONE).toOffsetDateTime().toString());
        result.put("walletPresent", snapshot == null ? null : Boolean.TRUE.equals(snapshot.walletPresent()));
        result.put("settled", snapshot == null ? null : settled);
        result.put("newcomerSettled", snapshot == null ? null : newcomerSettled);
        result.put("inviterSettled", inviterSettled);
        result.put("legsToSettle", legsToSettle);
        result.put("giftSettlementNo", snapshot == null ? null : snapshot.giftSettlementNo());
        result.put("freezeGift", snapshot == null ? null : snapshot.freezeGift());
        result.put("frozenGiftCount", snapshot == null ? null : releaseHolds.size());
        result.put("firstPaidOrder", snapshot == null ? null : firstPaidOrder);
        result.put("riskBlocked", riskBlocked);
        result.put("eligible", pending != null);
        result.put("willFreeze", freezeGift && legsToSettle.contains("NEWCOMER"));
        result.put("releasePossible", releasePossible);
        String reason;
        if (!reward.enabled()) reason = "DISABLED";
        else if (!configReady) reason = "NOT_CONFIGURED";
        else if (snapshot == null) reason = "USER_NOT_FOUND";
        else if (!"ACTIVE".equals(snapshot.status())) reason = "USER_NOT_ACTIVE";
        else if (pending == null && (registeredAt == null || policy == null && registeredAt.isBefore(reward.effectiveAt()))) {
            reason = "REGISTERED_BEFORE_EFFECTIVE_AT";
        } else if (!Boolean.TRUE.equals(snapshot.walletPresent())) reason = "WALLET_MISSING";
        else if (Boolean.TRUE.equals(riskBlocked)) reason = "RISK_BLOCKED";
        else if (settled) reason = releasePossible ? "ALREADY_SETTLED_GIFT_RELEASABLE" : "ALREADY_SETTLED";
        else if (pending != null) reason = "ELIGIBLE";
        else reason = "NOT_ELIGIBLE";
        result.put("reason", reason);
        return result;
    }

    public record SettlementProposalReview(String before, String after) { }

    /** Proposal-time amounts from the approved scope's read-only sources. */
    public SettlementProposalReview previewSettlementProposal(Long invitedUserId, ReferralSettlementRunRequest request) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_SETTLEMENT_FORBIDDEN_IN_SANDBOX");
        RewardSnapshot snapshot = rewardSnapshot();
        requireApprovedSnapshot(request, snapshot);
        String before = "发起时奖励设置 v" + snapshot.h8Version() + " · 第 " + snapshot.rewards().rhythmMonth() + " 个月";
        if (invitedUserId == null) {
            return new SettlementProposalReview(before, "最多结算 " + request.limit() + " 人，按各自政策段尚未发放的奖励执行");
        }
        String scope = "新人 " + invitedUserId;
        var cohorts = rewardCohorts(snapshot.enabled(), snapshot.effectiveAt(),
                snapshot.rewards(), snapshot.lockMode(), priorPolicies());
        var pending = snapshot.enabled() ? firstCandidate(cohorts, canonicalAccountSandbox(), invitedUserId, false) : null;
        if (pending != null) {
            EffectiveRewards amounts = pending.cohort().rewards();
            var components = new java.util.ArrayList<String>(2);
            if (pending.candidate().newcomerDue()) {
                components.add("新人礼 " + giftAmountText(amounts.newcomerUsdt(), amounts.newcomerNex()));
            }
            if (pending.candidate().inviterDue()) components.add("邀请奖励 " + amounts.inviterNex().stripTrailingZeros().toPlainString() + " UVT");
            return new SettlementProposalReview(before, "为" + scope + "结算 " + String.join(" · ", components));
        }
        var eligibility = settlementEligibility(invitedUserId);
        if (snapshot.enabled() && Boolean.TRUE.equals(eligibility.get("settled"))) {
            var holds = mapper.releaseCandidates(invitedUserId).stream().filter(this::giftReleaseAllowed).toList();
            String amount = "金额暂无法确认";
            if (!holds.isEmpty() && Boolean.TRUE.equals(eligibility.get("firstPaidOrder"))) {
                BigDecimal usdt = holds.stream().map(ReferralRewardMapper.GiftHold::usdt).reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal nex = holds.stream().map(ReferralRewardMapper.GiftHold::nex).reduce(BigDecimal.ZERO, BigDecimal::add);
                amount = giftAmountText(usdt, nex);
            }
            return new SettlementProposalReview(before + " · " + scope + "已结算",
                    "符合解冻条件时，仅按原冻结金额解冻 · " + amount);
        }
        return new SettlementProposalReview(before, "仅结算" + scope + "符合资格且尚未发放的奖励");
    }

    private PriorPolicy policyAt(List<PriorPolicy> cohorts, LocalDateTime registeredAt) {
        if (registeredAt == null) return null;
        return cohorts.stream().filter(policy -> !registeredAt.isBefore(policy.effectiveAt())
                        && (policy.effectiveUntil() == null || registeredAt.isBefore(policy.effectiveUntil())))
                .findFirst().orElse(null);
    }

    private boolean giftReleaseAllowed(ReferralRewardMapper.GiftHold hold) {
        return mapper.giftReleaseAllowed(hold.userId(), hold.sandbox(), "risk_bucket".equals(hold.lockMode())) == 1;
    }

    private String giftAmountText(BigDecimal usdt, BigDecimal nex) {
        return usdt.stripTrailingZeros().toPlainString() + " USDT + " + nex.stripTrailingZeros().toPlainString() + " UVT";
    }

    /**
     * Acceptance-only H8 projection. It admits only pre-existing sandbox users
     * for the explicit RunID and never creates or updates nx_user records.
     */
    public Map<String, Object> acceptanceSandboxOverview(String rawRunId) {
        requireAcceptanceSandboxProfile();
        String runId = sandboxRunScope.requireCurrentRunId(rawRunId);
        EffectiveRewards rewards = effectiveRewards();
        boolean enabled = referralEnabled();
        LocalDateTime effectiveAt = effectiveAtRequired();
        long currentVersion = version(config.activeValue(VERSION_KEY).orElse("1"));
        List<ReferralRewardMapper.ReferralRow> fixtures = enabled && hasPositiveRewards(rewards)
                ? mapper.findEligibleSandboxReferral(effectiveAt, runId, null, "risk_bucket".equals(lockMode())) : List.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("params", Map.of(
                "enabled", enabled,
                "newcomer.usdt", amount("newcomer.usdt"),
                "newcomer.nex", amount("newcomer.nex"),
                "newcomer.lockMode", lockMode(),
                "inviter.nex", amount("inviter.nex")));
        result.put("rhythmMonth", rewards.rhythmMonth());
        result.put("enabled", enabled);
        result.put("newcomerMultiplier", rewards.newcomerMultiplier());
        result.put("inviterMultiplier", rewards.inviterMultiplier());
        result.put("effectiveRewards", Map.of(
                "newcomer.usdt", rewards.newcomerUsdt(), "newcomer.nex", rewards.newcomerNex(),
                "inviter.nex", rewards.inviterNex()));
        result.put("pending", fixtures.size());
        result.put("settled", mapper.totalSandboxSettled(runId));
        result.put("blockedByK2", 0);
        result.put("fixtureCandidates", fixtures);
        result.put("recentSettlements", mapper.recentSandboxSettlements(runId, 20));
        result.put("source", "mock");
        result.put("sourceEnvironment", "SANDBOX");
        result.put("sourceType", "MOCK_REFERRAL");
        result.put("settlementMode", "SANDBOX");
        result.put("runId", runId);
        result.put("effectiveAt", effectiveAt.atZone(DATABASE_ZONE).toInstant());
        result.put("version", currentVersion);
        result.put("rewardSnapshotHash", rewardSnapshotHash(currentVersion, enabled, effectiveAt, lockMode(), rewards));
        return result;
    }

    /**
     * App/H5 登录前展示使用的服务端权威奖励投影。
     *
     * <p>这里返回 H1 当月倍率生效后的真实发放金额，而不是后台配置的基础金额；
     * 任一配置或 H1 节奏不可用时沿用现有 fail-closed 异常，不回退到原型常量。
     */
    public ReferralRewardPublicConfigView publicConfig() {
        return publicConfig(false);
    }

    public ReferralRewardPublicConfigView publicConfigWithTiming() {
        return publicConfig(true);
    }

    private ReferralRewardPublicConfigView publicConfig(boolean includeTiming) {
        EffectiveRewards rewards = effectiveRewards();
        boolean enabled = referralEnabled();
        BigDecimal newcomerUsdt = enabled ? rewards.newcomerUsdt() : BigDecimal.ZERO;
        BigDecimal newcomerNex = enabled ? rewards.newcomerNex() : BigDecimal.ZERO;
        BigDecimal inviterNex = enabled ? rewards.inviterNex() : BigDecimal.ZERO;
        return new ReferralRewardPublicConfigView(
                enabled,
                new ReferralRewardPublicConfigView.WelcomeGift(
                        lockMode(), newcomerUsdt, newcomerNex,
                        includeTiming ? delayHours(NEWCOMER_DELAY_PARAM) : 0, !includeTiming || freezeGiftOnRegistration()),
                new ReferralRewardPublicConfigView.InviterReward(inviterNex, includeTiming ? delayHours(INVITER_DELAY_PARAM) : 0),
                rewards.rhythmMonth(),
                rewards.newcomerMultiplier(),
                rewards.inviterMultiplier(),
                effectiveAtRequired().atZone(DATABASE_ZONE).toInstant(),
                List.of(
                        "nx_config_item:K.rewards.*",
                        "nx_config_item:growth.phase.month.*",
                        "nx_user.sponsor_user_id"), includeTiming && autoSettlementEnabled());
    }

    @Transactional
    public Map<String, Object> updateParam(
            String paramKey,
            String idempotencyKey,
            ReferralRewardParamUpdateRequest request) {
        return updateParam(paramKey, idempotencyKey, request, false);
    }

    public record H8ParamReview(AuditLockTarget target, String action, String before, String after) {}

    @Transactional
    public H8ParamReview previewParamApproval(ReferralRewardParamUpdateRequest request) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_CONFIG_FORBIDDEN_IN_SANDBOX");
        requireReason(request == null ? null : request.reason());
        String key = request.key();
        if (!PARAMS.contains(key)) {
            throw new BizException(422, "REFERRAL_PARAM_NOT_ALLOWED");
        }
        String value = normalizeParam(key, request.value());
        long expectedVersion = requireExpectedVersion(request.expectedVersion());
        requireRewardMutex();
        long currentVersion = version(config.activeValueForUpdate(VERSION_KEY).orElse("1"));
        if (expectedVersion != currentVersion) {
            throw new BizException(409, "H8_CONFIG_VERSION_CONFLICT");
        }
        String before = rawValue(key);
        if (!amplifies(key, before, value)) {
            throw new BizException(422, "H8_PARAM_APPROVAL_NOT_REQUIRED");
        }
        if (AUTO_SETTLE_PARAM.equals(key)) {
            requireHealthyCoverage();
            RewardSnapshot snapshot = rewardSnapshot();
            EffectiveRewards rewards = snapshot.rewards();
            long pending = pendingCounts(snapshot.enabled(), snapshot.effectiveAt(), rewards,
                    snapshot.lockMode(), priorPolicies(), 0).pending();
            String rewardText;
            if (!hasPositiveRewards(rewards)) {
                rewardText = "现行政策下新注册的用户没有奖励可结。只处理之前有效区间内已到时效、仍符合条件的未结奖励。";
            } else {
                String newcomer = hasNewcomerReward(rewards)
                        ? "新人礼" + timingText(delayHours(NEWCOMER_DELAY_PARAM))
                        : "新注册的用户没有新人礼";
                boolean paysInviter = rewards.inviterNex().signum() > 0;
                String inviter = "有有效邀请人且符合条件时，邀请奖励"
                        + timingText(delayHours(INVITER_DELAY_PARAM), paysInviter)
                        + (paysInviter ? "" : "，只记结算、不发钱");
                rewardText = newcomer + "。" + inviter + "。";
            }
            return new H8ParamReview(H8RewardParamApproval.TARGET, "开启自动结算",
                    "自动结算已关闭，配置版本 " + currentVersion,
                    String.format(java.util.Locale.US,
                            "自动结算已开启，配置版本 %d。发起时待结算 %,d 位。奖励启用时，%s"
                                    + "约 10 分钟一轮的任务继续处理符合条件的未结奖励。",
                            Math.addExact(currentVersion, 1L), pending, rewardText));
        }
        if (isDelayParam(key)) {
            requireHealthyCoverage();
            String label = H8RewardParamApproval.delayName(key);
            String reward = NEWCOMER_DELAY_PARAM.equals(key) ? "新人礼" : "邀请奖励";
            return new H8ParamReview(H8RewardParamApproval.TARGET, "缩短" + label,
                    label + "：" + timingText(parseDelayHours(before)) + "，配置版本 " + currentVersion,
                    label + "：" + timingText(parseDelayHours(value)) + "，配置版本 " + Math.addExact(currentVersion, 1L)
                            + "。还没发的" + reward + "按新时效算，仍要符合条件。");
        }
        EffectiveRewards proposed = effectiveRewards(key, value);
        requireHealthyCoverage();
        String label = switch (key) {
            case "newcomer.usdt" -> "新人 USDT 基础额";
            case "newcomer.nex" -> "新人 UVT 基础额";
            case "inviter.nex" -> "邀请人 UVT 基础额";
            case "newcomer.lockMode" -> "新人礼发放模式";
            case "enabled" -> "新人礼与邀请奖励";
            default -> throw new IllegalStateException("REFERRAL_PARAM_NOT_ALLOWED");
        };
        String unit = "newcomer.usdt".equals(key) ? " USDT" : key.endsWith(".nex") ? " UVT" : "";
        String beforeDisplay = "enabled".equals(key) ? Boolean.parseBoolean(before) ? "已启用" : "已停用"
                : "newcomer.lockMode".equals(key) ? "direct".equals(before) ? "符合资格就直接发" : "按风险检查发放" : before;
        String afterDisplay = "enabled".equals(key) ? "已启用"
                : "newcomer.lockMode".equals(key) ? "符合资格就直接发" : value;
        String after = label + "：" + afterDisplay + unit + "；配置版本：" + Math.addExact(currentVersion, 1L);
        if (Set.of("newcomer.usdt", "newcomer.nex", "inviter.nex").contains(key)) {
            boolean inviter = "inviter.nex".equals(key);
            BigDecimal multiplier = inviter ? proposed.inviterMultiplier() : proposed.newcomerMultiplier();
            BigDecimal amount = inviter ? proposed.inviterNex()
                    : "newcomer.usdt".equals(key) ? proposed.newcomerUsdt() : proposed.newcomerNex();
            after += "；提案参考：第 " + proposed.rhythmMonth() + " 个月，倍率 " + multiplier.stripTrailingZeros().toPlainString()
                    + "，有效额 " + amount.toPlainString() + unit;
        }
        String action = switch (key) {
            case "newcomer.usdt" -> "提高新人 USDT 基础额";
            case "newcomer.nex" -> "提高新人 UVT 基础额";
            case "inviter.nex" -> "提高邀请人 UVT 基础额";
            case "newcomer.lockMode" -> "改为符合资格就直接发";
            case "enabled" -> "启用新人礼与邀请奖励";
            default -> throw new IllegalStateException("REFERRAL_PARAM_NOT_ALLOWED");
        };
        return new H8ParamReview(H8RewardParamApproval.TARGET, action,
                label + "：" + beforeDisplay + unit + "；配置版本：" + currentVersion, after);
    }

    @Transactional
    public Map<String, Object> executeApprovedParam(
            String idempotencyKey, ReferralRewardParamUpdateRequest request, AuditLockTarget expectedTarget) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())
                || !H8RewardParamApproval.TARGET.equals(expectedTarget)) {
            throw new BizException(403, "H8_PARAM_APPROVAL_FORBIDDEN");
        }
        return updateParam(request.key(), idempotencyKey, request, true);
    }

    private Map<String, Object> updateParam(
            String paramKey, String idempotencyKey, ReferralRewardParamUpdateRequest request, boolean approved) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_CONFIG_FORBIDDEN_IN_SANDBOX");
        try {
            validateIdempotency(idempotencyKey);
            if (!PARAMS.contains(paramKey)) {
                throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REFERRAL_PARAM_NOT_ALLOWED");
            }
            String reason = requireReason(request == null ? null : request.reason());
            String value = normalizeParam(paramKey, request.value());
            long expectedVersion = requireExpectedVersion(request.expectedVersion());
            requireRewardMutex();
            return idempotency.execute("REFERRAL_REWARD_PARAM", idempotencyKey,
                    hash(paramKey + ":" + value + ":" + expectedVersion + ":" + reason), Map.class, () -> {
                        long currentVersion = version(config.activeValueForUpdate(VERSION_KEY).orElse("1"));
                        if (expectedVersion != currentVersion) {
                            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                                    "H8_CONFIG_VERSION_CONFLICT");
                        }
                        String before = rawValue(paramKey);
                        boolean amplification = amplifies(paramKey, before, value);
                        if (amplification && !approved) {
                            throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
                        }
                        if (approved && !amplification) {
                            throw new BizException(422, "H8_PARAM_APPROVAL_NOT_REQUIRED");
                        }
                        if (value.equals(normalizeParam(paramKey, before))) {
                            Map<String, Object> unchanged = new LinkedHashMap<>();
                            unchanged.put("key", paramKey);
                            unchanged.put("value", value);
                            unchanged.put("status", "UNCHANGED");
                            unchanged.put("version", currentVersion);
                            unchanged.put("effectiveAt", config.activeValue(EFFECTIVE_AT_KEY).orElse(null));
                            return unchanged;
                        }
                        boolean changingAutomatic = AUTO_SETTLE_PARAM.equals(paramKey);
                        boolean changingDelay = isDelayParam(paramKey);
                        boolean changingPolicy = !changingAutomatic && !changingDelay;
                        EffectiveRewards appliedRewards = approved && changingPolicy
                                ? effectiveRewards(paramKey, value) : null;
                        Map<String, Object> coverageEvidence;
                        if (amplification) {
                            coverageEvidence = coverageDetail(requireHealthyCoverage());
                        } else {
                            coverageEvidence = Map.of(
                                    "checked", false,
                                    "reason", "NOT_REQUIRED_FOR_NON_AMPLIFYING_CHANGE");
                        }
                        long nextVersion = Math.addExact(currentVersion, 1L);
                        Long pendingBeforePolicyChange = null;
                        if (changingPolicy) {
                            Instant policyChangeAt = clock.instant();
                            boolean hasEffectiveAt = config.activeValue(EFFECTIVE_AT_KEY).isPresent();
                            // Even if temporarily no one qualifies, keep a sealed positive policy for its cohort.
                            LocalDateTime priorEffectiveAt = hasEffectiveAt ? effectiveAtRequired() : null;
                            if (hasEffectiveAt && referralEnabled()) {
                                EffectiveRewards priorRewards = effectiveRewards();
                                if (hasPositiveRewards(priorRewards)) {
                                    var stop = LocalDateTime.ofInstant(policyChangeAt, DATABASE_ZONE);
                                    pendingBeforePolicyChange = mapper.rewardCounts(priorEffectiveAt, stop, 0,
                                            "risk_bucket".equals(lockMode()), hasNewcomerReward(priorRewards), stop, stop).pending();
                                    storePriorPolicy(priorEffectiveAt, policyChangeAt, priorRewards);
                                }
                            }
                            boolean disabling = "enabled".equals(paramKey) && "false".equals(value);
                            if (!disabling || !hasEffectiveAt) {
                                config.upsertAdminValue(EFFECTIVE_AT_KEY, policyChangeAt.toString(), "DATETIME", "GROWTH_REFERRAL",
                                        "H8 reward policy version " + nextVersion
                                                + " effective time; earlier pending referrals are never repriced");
                            }
                        }
                        config.upsertAdminValue(STORAGE_KEYS.get(paramKey), value,
                                isBooleanParam(paramKey) ? "BOOLEAN"
                                        : changingDelay ? "NUMBER" : "newcomer.lockMode".equals(paramKey) ? "STRING" : "DECIMAL", "GROWTH_REFERRAL",
                                "H8 邀请奖励真实发奖参数；" + reason);
                        config.upsertAdminValue(VERSION_KEY, String.valueOf(nextVersion), "NUMBER",
                                "GROWTH_REFERRAL", "H8 referral reward configuration version");
                        String operator = actor(request.operator());
                        Map<String, Object> detail = new LinkedHashMap<>(Map.of(
                                "before", before, "after", value, "reason", reason,
                                "versionBefore", currentVersion, "versionAfter", nextVersion,
                                "coverage", coverageEvidence));
                        if (appliedRewards != null) {
                            detail.put("approvalOperationId", A2ReplayContext.operationId());
                            detail.put("rhythmMonth", appliedRewards.rhythmMonth());
                            detail.put("newcomerMultiplier", appliedRewards.newcomerMultiplier());
                            detail.put("inviterMultiplier", appliedRewards.inviterMultiplier());
                            detail.put("effectiveRewards", Map.of("newcomer.usdt", appliedRewards.newcomerUsdt(),
                                    "newcomer.nex", appliedRewards.newcomerNex(), "inviter.nex", appliedRewards.inviterNex()));
                        }
                        if (pendingBeforePolicyChange != null) {
                            detail.put("pendingBeforePolicyChange", pendingBeforePolicyChange);
                            if (pendingBeforePolicyChange > 0) detail.put("priorCohortDisposition", "AUTO_SETTLE_UNDER_PRIOR_POLICY");
                        }
                        String action = "REFERRAL_REWARD_PARAM_UPDATE";
                        if (changingAutomatic) {
                            boolean opening = Boolean.parseBoolean(value);
                            action = opening ? "REFERRAL_REWARD_AUTO_SETTLEMENT_ENABLED" : "REFERRAL_REWARD_AUTO_SETTLEMENT_DISABLED";
                            detail.put("actionName", opening ? "开启自动结算" : "关闭自动结算");
                            if (opening) detail.put("approvalOperationId", A2ReplayContext.operationId());
                        } else if (changingDelay) {
                            detail.put("actionName", (amplification ? "缩短" : "延长") + H8RewardParamApproval.delayName(paramKey));
                            if (approved) detail.put("approvalOperationId", A2ReplayContext.operationId());
                        }
                        audit(action, paramKey, operator, idempotencyKey, detail);
                        outbox.publish("REFERRAL_REWARD_PARAM", paramKey, "H8_REFERRAL_REWARD_PARAM_CHANGED",
                                Map.of("paramKey", paramKey, "before", before, "after", value,
                                        "version", nextVersion, "operator", operator, "reason", reason,
                                        "idempotencyKey", idempotencyKey));
                        Map<String, Object> result = new LinkedHashMap<>(Map.of("key", paramKey, "value", value,
                                "status", "UPDATED", "version", nextVersion));
                        if (pendingBeforePolicyChange != null) {
                            result.put("pendingBeforePolicyChange", pendingBeforePolicyChange);
                            if (pendingBeforePolicyChange > 0) result.put("priorCohortDisposition", "AUTO_SETTLE_UNDER_PRIOR_POLICY");
                        }
                        return result;
                    });
        } catch (RuntimeException ex) {
            rejectedAudit("REFERRAL_REWARD_PARAM_UPDATE_REJECTED", paramKey,
                    request == null ? null : request.operator(), idempotencyKey,
                    request == null ? null : request.reason(), ex);
            throw ex;
        }
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Map<String, Object> runSettlements(String idempotencyKey, ReferralSettlementRunRequest request) {
        return runSettlements(idempotencyKey, request, null);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Map<String, Object> runSettlementForUser(
            String idempotencyKey, Long invitedUserId, ReferralSettlementRunRequest request) {
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_SETTLEMENT_FORBIDDEN_IN_SANDBOX");
        if (invitedUserId == null || invitedUserId <= 0 || invitedUserId > 9_007_199_254_740_991L) {
            throw new BizException(422, "REFERRAL_REWARD_INVITED_USER_INVALID");
        }
        return runSettlements(idempotencyKey, request, invitedUserId);
    }

    private Map<String, Object> runSettlements(
            String idempotencyKey, ReferralSettlementRunRequest request, Long onlyInvitedUserId) {
        // This is deliberately before validation/audit/idempotency: acceptance must not
        // create any production H8 write, including a rejected-action audit row.
        requireProductionH8UnavailableInStrictSandbox("H8_PRODUCTION_SETTLEMENT_FORBIDDEN_IN_SANDBOX");
        int accountSandbox = canonicalAccountSandbox();
        try {
            validateIdempotency(idempotencyKey);
            String reason = requireReason(request == null ? null : request.reason());
            if (!A2ReplayContext.isReplaying()) {
                throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        "A2_CONFIRMATION_REQUIRED");
            }
            int limit = onlyInvitedUserId != null ? 1 : Math.min(100, Math.max(
                    1,
                    request == null || request.limit() == null ? 20 : request.limit()));
            // The database mutex survives until commit, serializes all H8 batches across
            // instances, and also freezes the reward configuration for the whole batch.
            requireRewardMutex();
            RewardSnapshot snapshot = rewardSnapshot();
            requireApprovedSnapshot(request, snapshot);
            return idempotency.execute("REFERRAL_REWARD_SETTLEMENT", idempotencyKey,
                    hash((onlyInvitedUserId == null ? "" : onlyInvitedUserId + ":")
                            + limit + ":" + snapshot.hash() + ":" + reason), Map.class,
                    () -> settle(limit, reason, actor(request.operator()), idempotencyKey, snapshot,
                            accountSandbox, onlyInvitedUserId, manualCutoffs(), false).receipt(limit));
        } catch (RuntimeException ex) {
            Map<String, Object> riskEvidence = ex instanceof RiskBlockedReferralException blocked
                    ? blocked.evidence() : Map.of();
            rejectedAudit("REFERRAL_REWARD_SETTLEMENT_RUN_REJECTED", "batch",
                    request == null ? null : request.operator(), idempotencyKey,
                    request == null ? null : request.reason(), ex, riskEvidence);
            throw ex;
        }
    }

    /**
     * Acceptance-only entry point. Its web controller is profile-gated, and the
     * settlement remains the same server-side H8 chain while using the explicit
     * MOCK_REFERRAL/SANDBOX source pair.
     */
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Map<String, Object> runAcceptanceSandboxSettlement(
            String idempotencyKey, AcceptanceSandboxReferralSettlementRequest request) {
        requireAcceptanceSandboxProfile();
        // Do not record a foreign-run rejection: no request-supplied RunID may
        // create a command or audit fact in another acceptance fixture scope.
        String runId = sandboxRunScope.requireCurrentRunId(request == null ? null : request.runId());
        try {
            validateIdempotency(idempotencyKey);
            if (request == null || request.invitedUserId() == null || request.invitedUserId() <= 0) {
                throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                        "H8_SANDBOX_INVITED_USER_REQUIRED");
            }
            String reason = requireReason(request.reason());
            requireRewardMutex();
            RewardSnapshot snapshot = rewardSnapshot();
            Map<String, Object> result = sandboxCommands.execute(runId, idempotencyKey,
                    hash(runId + ":" + request.invitedUserId() + ":" + snapshot.hash() + ":" + reason),
                    () -> settleSandbox(reason, actor(request.operator()), idempotencyKey, snapshot,
                            runId, request.invitedUserId()));
            Map<String, Object> response = new LinkedHashMap<>(result);
            response.put("source", "mock");
            response.put("sourceEnvironment", "SANDBOX");
            response.put("sourceType", "MOCK_REFERRAL");
            response.put("runId", runId);
            return response;
        } catch (RuntimeException ex) {
            sandboxAudit.recordRejected(runId, idempotencyKey,
                    actor(request == null ? null : request.operator()),
                    request == null ? null : request.reason(), ex);
            throw ex;
        }
    }

    private Map<String, Object> settleSandbox(
            String reason,
            String operator,
            String key,
            RewardSnapshot snapshot,
            String runId,
            Long onlyInvitedUserId) {
        EffectiveRewards rewards = snapshot.rewards();
        if (!snapshot.enabled()) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REFERRAL_REWARD_DISABLED");
        }
        if (rewards.newcomerUsdt().signum() == 0
                && rewards.newcomerNex().signum() == 0
                && rewards.inviterNex().signum() == 0) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "REFERRAL_REWARD_NOT_CONFIGURED");
        }
        String configSnapshot = "usdt=" + rewards.newcomerUsdt().toPlainString()
                + ",newcomerNex=" + rewards.newcomerNex().toPlainString()
                + ",inviterNex=" + rewards.inviterNex().toPlainString()
                + ",newcomerMultiplier=" + rewards.newcomerMultiplier().toPlainString()
                + ",inviterMultiplier=" + rewards.inviterMultiplier().toPlainString()
                + ",lockMode=" + snapshot.lockMode();
        int settled = 0;
        int skipped = 0;
        for (ReferralRewardMapper.ReferralRow row : mapper.findEligibleSandboxReferral(
                snapshot.effectiveAt(), runId, onlyInvitedUserId,"risk_bucket".equals(snapshot.lockMode()))) {
            String settlementNo = "SBX-REF-"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 24).toUpperCase();
            BigDecimal inviterNex = row.inviterUserId()==null ? BigDecimal.ZERO : rewards.inviterNex();
            if (mapper.insertSandboxSettlement(settlementNo, row.invitedUserId(), row.inviterUserId(),
                    rewards.newcomerUsdt(), rewards.newcomerNex(), inviterNex,
                    snapshot.lockMode(), configSnapshot, operator, reason, key, runId, snapshot.effectiveAt()) != 1) {
                skipped++;
                continue;
            }
            settleNewcomer(settlementNo,row.invitedUserId(),rewards.newcomerUsdt(),rewards.newcomerNex(),1,runId);
            if (row.inviterUserId()!=null) postSandboxAsset(settlementNo, row.inviterUserId(), "UVT", inviterNex,
                    runId, "[SANDBOX][MOCK_REFERRAL] inviter referral reward");
            Map<String,Object> detail=new LinkedHashMap<>(Map.of("invitedUserId",row.invitedUserId(),
                    "source","mock","sourceEnvironment","SANDBOX","runId",runId,"reason",reason));
            detail.put("inviterUserId",row.inviterUserId());
            sandboxAudit.recordSuccess(runId, "H8_ACCEPTANCE_SANDBOX_REFERRAL_SETTLED", settlementNo, operator, key, detail);
            settled++;
        }
        sandboxAudit.recordSuccess(runId, "H8_ACCEPTANCE_SANDBOX_SETTLEMENT_RUN", "sandbox", operator, key,
                Map.of("limit", 1, "settled", settled, "skipped", skipped,
                        "source", "mock", "sourceEnvironment", "SANDBOX", "runId", runId));
        return Map.of("settled", settled, "skipped", skipped, "limit", 1, "runId", runId);
    }

    private void postSandboxAsset(
            String settlementNo,
            Long userId,
            String asset,
            BigDecimal amount,
            String runId,
            String remark) {
        if (amount == null || amount.signum() <= 0) return;
        if (mapper.insertSandboxLedger(settlementNo, runId, userId, asset, amount, remark) != 1) {
            throw new BizException(409, "H8_SANDBOX_LEDGER_WRITE_CONFLICT");
        }
    }

    boolean automaticSettlementRuntime() {
        String[] profiles = environment.getActiveProfiles();
        return profiles.length == 1 && profiles[0] != null
                && Set.of("dev", "prod").contains(profiles[0].trim().toLowerCase(java.util.Locale.ROOT));
    }

    boolean autoSettlementEnabled() {
        return Boolean.parseBoolean(rawValue(AUTO_SETTLE_PARAM));
    }

    @Transactional
    boolean claimAutomaticSettlementSlot(long slot) {
        requireRewardMutex();
        return autoSettlementEnabled() && mapper.claimAutoSettlementSlot(slot) == 1;
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    SettlementResult settleAutomaticBatch(Instant roundTime) {
        requireRewardMutex();
        if (!autoSettlementEnabled()) return SettlementResult.empty();
        if (!referralEnabled()) throw new BizException(409, REWARD_DISABLED);
        String batchId = UUID.randomUUID().toString();
        return settle(AUTO_BATCH_LIMIT, AUTO_REASON, "SYSTEM", batchId, rewardSnapshot(),
                canonicalAccountSandbox(), null, timingCutoffs(roundTime, false), true);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public void settleImmediateReward(long invitedUserId) {
        if (!automaticSettlementRuntime()) return;
        requireRewardMutex();
        if (!autoSettlementEnabled() || !referralEnabled()) return;
        RewardCutoffs cutoffs = timingCutoffs(clock.instant(), true);
        if (cutoffs.newcomer() == null && cutoffs.inviter() == null) return;
        settle(1, AUTO_REASON, "SYSTEM", UUID.randomUUID().toString(), rewardSnapshot(), 0, invitedUserId, cutoffs, true);
    }

    private RewardCutoffs timingCutoffs(Instant base, boolean immediateOnly) {
        int newcomerHours = delayHours(NEWCOMER_DELAY_PARAM);
        int inviterHours = delayHours(INVITER_DELAY_PARAM);
        return new RewardCutoffs(immediateOnly && newcomerHours != 0 ? null
                        : LocalDateTime.ofInstant(base.minus(newcomerHours, ChronoUnit.HOURS), DATABASE_ZONE),
                immediateOnly && inviterHours != 0 ? null
                        : LocalDateTime.ofInstant(base.minus(inviterHours, ChronoUnit.HOURS), DATABASE_ZONE), false);
    }

    static boolean isCoverageBlock(String reason) {
        return reason != null && COVERAGE_BLOCKS.contains(reason);
    }

    @Transactional
    String finishAutomaticSettlementSlot(long slot, String reason, long settled, long skipped, boolean verifiedBatch) {
        boolean coverageBlocked = isCoverageBlock(reason);
        boolean previouslyBlocked = mapper.autoSettlementState().coverageBlocked();
        boolean alertBlocked = coverageBlocked && !previouslyBlocked;
        boolean alertRecovered = reason == null && verifiedBatch && previouslyBlocked;
        if (mapper.finishAutoSettlementSlot(slot, LocalDateTime.ofInstant(clock.instant(), DATABASE_ZONE),
                reason, settled, skipped, coverageBlocked || (previouslyBlocked && !alertRecovered)) != 1) {
            throw new IllegalStateException("H8_AUTO_SETTLEMENT_SLOT_LOST");
        }
        if (!alertBlocked && !alertRecovered) return null;
        String action = alertBlocked ? "REFERRAL_REWARD_AUTO_SETTLEMENT_COVERAGE_BLOCKED"
                : "REFERRAL_REWARD_AUTO_SETTLEMENT_COVERAGE_RECOVERED";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("actionName", alertBlocked ? "自动结算因覆盖率暂停" : "自动结算覆盖率恢复");
        detail.put("reason", reason);
        detail.put("settled", settled);
        detail.put("skipped", skipped);
        settlementAudit(action, "coverage", "SYSTEM", "h8-auto-slot-" + slot, detail, true);
        return action;
    }

    private SettlementResult settle(
            int limit, String reason, String operator, String key, RewardSnapshot snapshot,
            int accountSandbox, Long onlyInvitedUserId, RewardCutoffs cutoffs, boolean automatic) {
        if (!snapshot.enabled()) throw new BizException(409, REWARD_DISABLED);
        if (!automatic) requireHealthyCoverage();

        List<PriorPolicy> prior = priorPolicies();
        List<PriorPolicy> cohorts = rewardCohorts(true, snapshot.effectiveAt(),
                snapshot.rewards(), snapshot.lockMode(), prior);
        var selected = new LinkedHashMap<PriorPolicy, List<ReferralRewardMapper.RewardCandidate>>();
        int remaining = limit;
        for (PriorPolicy cohort : cohorts) {
            if (remaining == 0) break;
            var rows = candidates(cohort, accountSandbox, cutoffs, onlyInvitedUserId, remaining, false);
            if (rows.isEmpty()) continue;
            selected.put(cohort, rows);
            remaining -= rows.size();
        }
        if (selected.isEmpty() && automatic) return SettlementResult.empty();
        if (selected.isEmpty() && onlyInvitedUserId != null) {
            var unsettled = firstCandidate(cohorts, accountSandbox, onlyInvitedUserId, true);
            if (unsettled == null && Boolean.TRUE.equals(mapper.freezeNewcomer(onlyInvitedUserId))) {
                var holds = mapper.releaseCandidates(onlyInvitedUserId);
                int released = releasePurchasedGifts(onlyInvitedUserId);
                if (released > 0) return new SettlementResult(List.of(), 0, released, holds.get(0).settlementNo());
            }
            Map<String, Object> riskEvidence = riskBlockedEvidence(unsettled);
            if (riskEvidence != null) throw new RiskBlockedReferralException(riskEvidence);
            throw new BizException(409, "REFERRAL_REWARD_USER_NOT_ELIGIBLE_OR_SETTLED");
        }
        if (automatic) requireHealthyCoverage();

        var paid = new java.util.ArrayList<SettledReward>();
        int skipped = 0;
        int priorSettled = 0;
        int priorSkipped = 0;
        for (var entry : selected.entrySet()) {
            PriorPolicy cohort = entry.getKey();
            boolean archived = cohort.effectiveUntil() != null;
            int added = 0;
            for (var row : entry.getValue()) {
                var settlement = settleReward(row, cohort, reason, operator, key, accountSandbox, automatic);
                if (settlement == null) {
                    if (!automatic && onlyInvitedUserId != null) {
                        throw new BizException(409, "REFERRAL_REWARD_USER_NOT_ELIGIBLE_OR_SETTLED");
                    }
                    skipped++;
                    if (archived) priorSkipped++;
                    continue;
                }
                paid.add(settlement);
                added++;
            }
            if (archived) priorSettled += added;
        }
        // The registration hand-off has no batch or alert side effects when it cannot settle.
        if (automatic && onlyInvitedUserId != null && paid.isEmpty()) return SettlementResult.empty();
        TreasuryCoverageSnapshot confirmedCoverage = requireHealthyCoverage();
        Map<String, Object> batchAudit = new LinkedHashMap<>();
        batchAudit.put("limit", limit);
        batchAudit.put("settled", paid.size());
        batchAudit.put("skipped", skipped);
        batchAudit.put("settlements", paid);
        batchAudit.put("reason", reason);
        batchAudit.put("lockMode", snapshot.lockMode());
        batchAudit.put("effectiveAt", snapshot.effectiveAt());
        batchAudit.put("sourceEnvironment", SETTLEMENT_ENVIRONMENT);
        batchAudit.put("coverage", coverageDetail(confirmedCoverage));
        if (!prior.isEmpty()) {
            batchAudit.put("priorPolicyIntervals", prior.size());
            batchAudit.put("priorCohortSettled", priorSettled);
            batchAudit.put("priorCohortSkipped", priorSkipped);
        }
        if (onlyInvitedUserId != null) batchAudit.put("invitedUserId", onlyInvitedUserId);
        if (automatic) batchAudit.put("actionName", "自动结算新人礼与邀请奖励");
        settlementAudit(automatic ? "REFERRAL_REWARD_AUTO_SETTLEMENT_RUN" : "REFERRAL_REWARD_SETTLEMENT_RUN",
                "batch", operator, key, batchAudit, automatic);
        Map<String, Object> completed = new LinkedHashMap<>(Map.of(
                "limit", limit, "settled", paid.size(), "skipped", skipped,
                "operator", operator, "idempotencyKey", key));
        if (onlyInvitedUserId != null) completed.put("invitedUserId", onlyInvitedUserId);
        outbox.publish("REFERRAL_REWARD_SETTLEMENT", key, "H8_REFERRAL_REWARD_BATCH_COMPLETED", completed);
        return new SettlementResult(List.copyOf(paid), skipped, 0, null);
    }

    record SettledReward(String settlementNo, long invitedUserId, String legs,
                         BigDecimal newcomerUsdt, BigDecimal newcomerNex, BigDecimal inviterNex) { }

    record SettlementResult(List<SettledReward> rewards, int skipped, int released, String giftSettlementNo) {
        static SettlementResult empty() {
            return new SettlementResult(List.of(), 0, 0, null);
        }

        int settled() {
            return rewards.size();
        }

        Map<String, Object> receipt(int limit) {
            if (released > 0) return Map.of("settled", 0, "skipped", skipped, "released", released,
                    "limit", limit, "giftSettlementNo", giftSettlementNo);
            return Map.of("settled", settled(), "skipped", skipped, "limit", limit, "settlements", rewards);
        }
    }

    private record RewardCutoffs(LocalDateTime newcomer, LocalDateTime inviter, boolean manual) { }
    private record CandidateInCohort(PriorPolicy cohort, ReferralRewardMapper.RewardCandidate candidate) { }

    private List<PriorPolicy> rewardCohorts(boolean enabled, LocalDateTime effectiveAt, EffectiveRewards rewards,
                                            String lockMode, List<PriorPolicy> prior) {
        var cohorts = new java.util.ArrayList<PriorPolicy>();
        if (enabled && hasPositiveRewards(rewards)) cohorts.add(new PriorPolicy(effectiveAt, null, lockMode, rewards));
        cohorts.addAll(prior);
        return cohorts;
    }

    private List<ReferralRewardMapper.RewardCandidate> candidates(PriorPolicy cohort, int accountSandbox,
            RewardCutoffs cutoffs, Long user, int limit, boolean ignoreRisk) {
        return mapper.rewardCandidates(cohort.effectiveAt(), cohort.effectiveUntil(), accountSandbox,
                "risk_bucket".equals(cohort.lockMode()), hasNewcomerReward(cohort.rewards()),
                cutoffs.newcomer(), cutoffs.inviter(), cutoffs.manual(), user, limit, ignoreRisk);
    }

    private CandidateInCohort firstCandidate(List<PriorPolicy> cohorts, int accountSandbox, long user, boolean ignoreRisk) {
        var cutoffs = manualCutoffs();
        for (PriorPolicy cohort : cohorts) {
            var rows = candidates(cohort, accountSandbox, cutoffs, user, 1, ignoreRisk);
            if (!rows.isEmpty()) return new CandidateInCohort(cohort, rows.get(0));
        }
        return null;
    }

    private RewardCutoffs manualCutoffs() {
        return new RewardCutoffs(null, null, true);
    }

    private String snapshotText(EffectiveRewards rewards, String lockMode) {
        return "usdt=" + rewards.newcomerUsdt().toPlainString()
                + ",newcomerNex=" + rewards.newcomerNex().toPlainString()
                + ",inviterNex=" + rewards.inviterNex().toPlainString()
                + ",newcomerMultiplier=" + rewards.newcomerMultiplier().toPlainString()
                + ",inviterMultiplier=" + rewards.inviterMultiplier().toPlainString()
                + ",lockMode=" + lockMode;
    }

    private SettledReward settleReward(ReferralRewardMapper.RewardCandidate row, PriorPolicy cohort,
            String reason, String operator, String key, int accountSandbox, boolean automatic) {
        EffectiveRewards rewards = cohort.rewards();
        String settlementNo = "REF-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24).toUpperCase();
        BigDecimal newcomerUsdt = row.newcomerDue() ? rewards.newcomerUsdt() : BigDecimal.ZERO;
        BigDecimal newcomerNex = row.newcomerDue() ? rewards.newcomerNex() : BigDecimal.ZERO;
        BigDecimal inviterNex = row.inviterDue() ? rewards.inviterNex() : BigDecimal.ZERO;
        String lockMode = cohort.lockMode();
        if (mapper.insertTriggeredSettlement(settlementNo, row.invitedUserId(), row.inviterUserId(),
                newcomerUsdt, newcomerNex, inviterNex, lockMode, snapshotText(rewards, lockMode), operator, reason, key,
                cohort.effectiveAt(), SETTLEMENT_ENVIRONMENT, accountSandbox, "risk_bucket".equals(lockMode),
                automatic ? "AUTO" : "MANUAL", row.legs()) != 1) return null;

        if (row.newcomerDue()) settleNewcomer(settlementNo, row.invitedUserId(), newcomerUsdt, newcomerNex, 0, null);
        if (row.inviterDue()) {
            creditReward(row.inviterUserId(), settlementNo + ":INVITER", "UVT", inviterNex);
            post(settlementNo + ":INVITER", row.inviterUserId(), BigDecimal.ZERO, inviterNex, "邀请人奖励");
        }
        Map<String, Object> detail = new LinkedHashMap<>(Map.of("invitedUserId", row.invitedUserId(),
                "newcomerUsdt", newcomerUsdt, "newcomerNex", newcomerNex, "inviterNex", inviterNex,
                "lockMode", lockMode, "reason", reason, "sourceEnvironment", SETTLEMENT_ENVIRONMENT,
                "policy", cohort.effectiveUntil() == null ? "CURRENT" : "PRIOR", "legs", row.legs()));
        if (row.inviterDue()) detail.put("inviterUserId", row.inviterUserId());
        settlementAudit("REFERRAL_REWARD_SETTLED", settlementNo, operator, key, detail, automatic);
        if (row.inviterDue()) outbox.publish("REFERRAL_REWARD_SETTLEMENT", settlementNo,
                "H8_REFERRAL_REWARD_SETTLED", detail);
        return new SettledReward(settlementNo, row.invitedUserId(), row.legs(), newcomerUsdt, newcomerNex, inviterNex);
    }

    private void settleNewcomer(String no,long user,BigDecimal usdt,BigDecimal nex,int sandbox,String run) {
        if(Boolean.TRUE.equals(mapper.freezeNewcomer(user))) {
            mapper.holdGift(no,user,sandbox,run,usdt,nex);
            if(sandbox==0) {
                if(usdt.signum()>0) ledger.postLedgerEntry(no+":HOLD",user,"REGISTRATION_GIFT_HOLD","USDT","IN",usdt,"PENDING","新人礼待首笔购买");
                if(nex.signum()>0) ledger.postLedgerEntry(no+":HOLD",user,"REGISTRATION_GIFT_HOLD","UVT","IN",nex,"PENDING","新人礼待首笔购买");
            }
            releasePurchasedGifts(user);
        } else creditNewcomer(no,user,usdt,nex,run);
    }

    private void creditNewcomer(String no,long user,BigDecimal usdt,BigDecimal nex,String run) {
        if(run!=null) {
            postSandboxAsset(no,user,"USDT",usdt,run,"[SANDBOX][MOCK_REFERRAL] newcomer reward");
            postSandboxAsset(no,user,"UVT",nex,run,"[SANDBOX][MOCK_REFERRAL] newcomer reward");
        } else {
            creditReward(user,no+":NEWCOMER","USDT",usdt);
            creditReward(user,no+":NEWCOMER","UVT",nex);
            post(no+":NEWCOMER",user,usdt,nex,"注册新人奖励");
        }
    }

    @org.springframework.context.event.EventListener
    @Transactional
    public void purchaseCompleted(ffdd.opsconsole.shared.outbox.EventOutboxMessage message) {
        if(!"checkout.completed".equals(message.getEventType()) || !"ORDER".equals(message.getAggregateType())
                || !Boolean.TRUE.equals(message.getServerAuthoritative())) return;
        Long user=mapper.paidOrderUser(message.getAggregateId());
        if(user!=null && Boolean.TRUE.equals(mapper.freezeNewcomer(user))) releasePurchasedGifts(user);
    }

    private int releasePurchasedGifts(long user) {
        boolean sandbox=H8AcceptanceSandboxProfileCondition.isStrictIsolatedProfile(environment.getActiveProfiles());
        var holds=mapper.frozenForUser(user,sandbox?1:0);
        if(holds.isEmpty()) return 0;
        String order=mapper.firstPaidOrder(user);
        if(order==null) return 0;
        int released=0;
        for(var hold:holds) {
            if(sandbox && !hold.runId().equals(sandboxRunScope.requireRunId())) continue;
            if(mapper.giftReleaseAllowed(user,hold.sandbox(),"risk_bucket".equals(hold.lockMode()))!=1) continue;
            if(hold.sandbox()==0) requireHealthyCoverage();
            creditNewcomer(hold.settlementNo(),user,hold.usdt(),hold.nex(),hold.runId());
            if(mapper.releaseGift(hold.settlementNo(),order)!=1) throw new BizException(409,"H8_GIFT_RELEASE_CONFLICT");
            if(hold.sandbox()==0) requireHealthyCoverage();
            released++;
        }
        return released;
    }

    private void creditReward(Long userId, String sourceRef, String asset, BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) return;
        earningsReleaseService.creditReward(userId, "H8_REFERRAL", sourceRef + ":" + ("USDT".equals(asset) ? "USDT" : "NEX"),
                asset, amount, SETTLEMENT_ENVIRONMENT, "H8:" + sourceRef + ":" + ("USDT".equals(asset) ? "USDT" : "NEX"));
    }

    private EffectiveRewards effectiveRewards() {
        return effectiveRewards(null, null);
    }

    private EffectiveRewards effectiveRewards(String changedKey, String normalizedValue) {
        GrowthRhythmSnapshot rhythm = GrowthRhythmSnapshot.from(config, readTimeSeedPolicy);
        BigDecimal newcomerMultiplier = rhythm.newUserBonusMultiplier();
        BigDecimal inviterMultiplier = rhythm.inviteRewardMultiplier();
        if (newcomerMultiplier.signum() <= 0 || inviterMultiplier.signum() <= 0) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "H1_REWARD_MULTIPLIER_UNAVAILABLE");
        }
        return new EffectiveRewards(
                rhythm.currentMonth(), newcomerMultiplier, inviterMultiplier,
                effectiveAmount("newcomer.usdt".equals(changedKey) ? new BigDecimal(normalizedValue)
                        : amount("newcomer.usdt"), newcomerMultiplier),
                effectiveAmount("newcomer.nex".equals(changedKey) ? new BigDecimal(normalizedValue)
                        : amount("newcomer.nex"), newcomerMultiplier),
                effectiveAmount("inviter.nex".equals(changedKey) ? new BigDecimal(normalizedValue)
                        : amount("inviter.nex"), inviterMultiplier));
    }

    /** 钱包、结算表、D4 与 App/PC 展示共用六位小数，不把数据库隐式舍入当业务规则。 */
    private BigDecimal effectiveAmount(BigDecimal base, BigDecimal multiplier) {
        BigDecimal effective = base.multiply(multiplier).setScale(6, RoundingMode.HALF_UP);
        if (effective.signum() < 0 || effective.compareTo(MAX_EFFECTIVE_REWARD) > 0) {
            throw new BizException(
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "REFERRAL_REWARD_EFFECTIVE_AMOUNT_OVERFLOW");
        }
        return effective;
    }

    private record EffectiveRewards(
            int rhythmMonth,
            BigDecimal newcomerMultiplier,
            BigDecimal inviterMultiplier,
            BigDecimal newcomerUsdt,
            BigDecimal newcomerNex,
            BigDecimal inviterNex) {
    }


    private boolean hasPositiveRewards(EffectiveRewards rewards) {
        return rewards.newcomerUsdt().signum() > 0 || rewards.newcomerNex().signum() > 0 || rewards.inviterNex().signum() > 0;
    }

    private record PriorPolicy(
            LocalDateTime effectiveAt,
            LocalDateTime effectiveUntil,
            String lockMode,
            EffectiveRewards rewards) {
    }

    private void storePriorPolicy(LocalDateTime priorEffectiveAt, Instant nextEffectiveAt, EffectiveRewards priorRewards) {
        String record = String.join("|",
                priorEffectiveAt.atZone(DATABASE_ZONE).toInstant().toString(),
                nextEffectiveAt.toString(),
                lockMode(),
                String.valueOf(priorRewards.rhythmMonth()),
                priorRewards.newcomerMultiplier().toPlainString(),
                priorRewards.inviterMultiplier().toPlainString(),
                priorRewards.newcomerUsdt().toPlainString(),
                priorRewards.newcomerNex().toPlainString(),
                priorRewards.inviterNex().toPlainString());
        List<String> records = new java.util.ArrayList<>(priorPolicyRecords());
        records.add(record);
        config.upsertAdminValue(PRIOR_POLICY_KEY, String.join("\n", records), "STRING", "GROWTH_REFERRAL",
                "H8 prior reward policy intervals for pending referrals registered before each policy change");
    }

    private List<String> priorPolicyRecords() {
        String raw = config.activeValue(PRIOR_POLICY_KEY).orElse(null);
        if (!StringUtils.hasText(raw)) return new java.util.ArrayList<>();
        return new java.util.ArrayList<>(List.of(raw.split("\\n", -1)).stream()
                .filter(StringUtils::hasText).toList());
    }

    private List<PriorPolicy> priorPolicies() {
        List<PriorPolicy> policies = new java.util.ArrayList<>();
        for (String record : priorPolicyRecords()) {
            String[] p = record.split("\\|", -1);
            if (p.length != 9) throw new IllegalStateException("H8_PRIOR_POLICY_INVALID");
            Instant effectiveAt = Instant.parse(p[0]);
            // The legacy default is not evidence that a reward policy covered this cohort.
            if (Instant.EPOCH.equals(effectiveAt)) continue;
            EffectiveRewards rewards = new EffectiveRewards(
                    Integer.parseInt(p[3]), new BigDecimal(p[4]), new BigDecimal(p[5]),
                    new BigDecimal(p[6]), new BigDecimal(p[7]), new BigDecimal(p[8]));
            if (!hasPositiveRewards(rewards)) continue;
            policies.add(new PriorPolicy(
                    LocalDateTime.ofInstant(effectiveAt, DATABASE_ZONE),
                    LocalDateTime.ofInstant(Instant.parse(p[1]), DATABASE_ZONE),
                    p[2], rewards));
        }
        return policies;
    }

    /** Read-only policy evidence for a separately stored robot registration. */
    RobotRegistrationPolicy robotRegistrationPolicy(LocalDateTime registeredAt) {
        boolean enabled = referralEnabled();
        PriorPolicy policy = policyAt(priorPolicies(), registeredAt);
        if (enabled && config.activeValue(EFFECTIVE_AT_KEY).filter(value -> !Instant.EPOCH.toString().equals(value)).isPresent()) {
            var start = effectiveAtRequired();
            if (!registeredAt.isBefore(start)) policy = new PriorPolicy(start, null, lockMode(), effectiveRewards());
        }
        if (policy == null || !hasPositiveRewards(policy.rewards())) return null;
        var rewards = policy.rewards();
        return new RobotRegistrationPolicy(policy.effectiveAt(), robotConfigVersion(), enabled, autoSettlementEnabled(),
                delayHours(NEWCOMER_DELAY_PARAM), delayHours(INVITER_DELAY_PARAM),
                rewards.newcomerUsdt(), rewards.newcomerNex(), rewards.inviterNex());
    }

    boolean robotTimingEnabled() { return referralEnabled() && autoSettlementEnabled(); }

    long robotConfigVersion() { return version(config.activeValue(VERSION_KEY).orElse("1")); }

    record RobotRegistrationPolicy(LocalDateTime effectiveAt, long version, boolean enabled, boolean automatic,
            int newcomerDelay, int inviterDelay, BigDecimal newcomerUsdt, BigDecimal newcomerUvt, BigDecimal inviterUvt) {}

    public List<ReferralRewardMapper.AppPendingRewardWindow> appPriorPendingRewardWindows() {
        return priorPolicies().stream()
                .map(prior -> new ReferralRewardMapper.AppPendingRewardWindow(
                        prior.effectiveAt(), prior.effectiveUntil()))
                .toList();
    }

    WelcomeGiftStatus pendingWelcomeGift(ReferralRewardMapper.WelcomeGiftSubject subject, boolean sandbox) {
        boolean enabled = referralEnabled();
        PriorPolicy policy = null;
        if (enabled && config.activeValue(EFFECTIVE_AT_KEY).filter(value -> !Instant.EPOCH.toString().equals(value)).isPresent()) {
            LocalDateTime start = effectiveAtRequired();
            if (!subject.registeredAt().isBefore(start)) policy = new PriorPolicy(start, null, lockMode(), effectiveRewards());
        }
        if (policy == null) policy = policyAt(priorPolicies(), subject.registeredAt());
        if (policy == null || !hasNewcomerReward(policy.rewards())) {
            return new WelcomeGiftStatus(WelcomeGiftStatus.Status.NONE, null, null, subject.freezeGift(), null, null);
        }
        var expectedAt = !sandbox && enabled && autoSettlementEnabled()
                ? subject.registeredAt().atZone(DATABASE_ZONE).plusHours(delayHours(NEWCOMER_DELAY_PARAM)).toOffsetDateTime() : null;
        return new WelcomeGiftStatus(WelcomeGiftStatus.Status.WAITING, policy.rewards().newcomerUsdt(),
                policy.rewards().newcomerNex(), subject.freezeGift(), expectedAt, null);
    }

    private record RewardSnapshot(
            long h8Version,
            boolean enabled,
            LocalDateTime effectiveAt,
            String lockMode,
            EffectiveRewards rewards,
            String hash) {
    }

    private RewardSnapshot rewardSnapshot() {
        long currentVersion = version(config.activeValue(VERSION_KEY).orElse("1"));
        boolean enabled = referralEnabled();
        LocalDateTime effectiveAt = effectiveAtRequired();
        String currentLockMode = lockMode();
        EffectiveRewards rewards = effectiveRewards();
        return new RewardSnapshot(
                currentVersion,
                enabled,
                effectiveAt,
                currentLockMode,
                rewards,
                rewardSnapshotHash(currentVersion, enabled, effectiveAt, currentLockMode, rewards));
    }

    private String rewardSnapshotHash(
            long h8Version,
            boolean enabled,
            LocalDateTime effectiveAt,
            String currentLockMode,
            EffectiveRewards rewards) {
        String canonical = "h8Version=" + h8Version
                + "|enabled=" + enabled
                + "|effectiveAt=" + effectiveAt
                + "|lockMode=" + currentLockMode
                + "|rhythmMonth=" + rewards.rhythmMonth()
                + "|newcomerMultiplier=" + rewards.newcomerMultiplier().toPlainString()
                + "|inviterMultiplier=" + rewards.inviterMultiplier().toPlainString()
                + "|newcomerUsdt=" + rewards.newcomerUsdt().toPlainString()
                + "|newcomerNex=" + rewards.newcomerNex().toPlainString()
                + "|inviterNex=" + rewards.inviterNex().toPlainString();
        return hash(canonical);
    }

    private void requireApprovedSnapshot(
            ReferralSettlementRunRequest request,
            RewardSnapshot current) {
        if (request == null
                || request.expectedH8Version() == null
                || request.expectedRhythmMonth() == null
                || !StringUtils.hasText(request.rewardSnapshotHash())
                || request.expectedH8Version().longValue() != current.h8Version()
                || request.expectedRhythmMonth().intValue() != current.rewards().rhythmMonth()
                || !current.hash().equalsIgnoreCase(request.rewardSnapshotHash().trim())) {
            throw new BizException(409, "H8_REWARD_SNAPSHOT_CHANGED_REPROPOSE");
        }
    }

    private void requireRewardMutex() {
        if (!"H8_REWARD".equals(mapper.lockRewardMutation())) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "H8_REWARD_MUTEX_UNAVAILABLE");
        }
    }

    private void post(String bizNo, Long userId, BigDecimal usdt, BigDecimal nex, String remark) {
        if (usdt.signum() > 0) {
            postAsset(bizNo, userId, "USDT", usdt, remark);
        }
        if (nex.signum() > 0) {
            postAsset(bizNo, userId, "UVT", nex, remark);
        }
    }

    private void postAsset(String bizNo, Long userId, String asset, BigDecimal amount, String remark) {
        if ("USDT".equals(asset)) {
            ledger.postLedgerEntryWithActualBalance(bizNo, userId, "REFERRAL_REWARD", asset, "IN", amount, "SUCCESS", remark);
        } else {
            ledger.postLedgerEntry(bizNo, userId, "REFERRAL_REWARD", asset, "IN", amount, "SUCCESS", remark);
        }
    }

    private BigDecimal amount(String key) {
        return parseAmount(key, rawValue(key));
    }

    private String rawValue(String key) {
        String value = config.activeValue(STORAGE_KEYS.get(key)).orElse(SAFE_DEFAULTS.get(key));
        return AUTO_SETTLE_PARAM.equals(key) ? String.valueOf(Boolean.parseBoolean(value.trim())) : value;
    }

    private String lockMode() {
        String mode = rawValue("newcomer.lockMode").trim().toLowerCase();
        if (!Set.of("risk_bucket", "direct").contains(mode)) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REFERRAL_REWARD_LOCK_MODE_INVALID");
        }
        return mode;
    }

    private boolean referralEnabled() {
        String value = rawValue("enabled").trim().toLowerCase();
        if (!Set.of("true", "false").contains(value)) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REFERRAL_REWARD_ENABLED_INVALID");
        }
        return Boolean.parseBoolean(value);
    }

    private String normalizeParam(String key, String value) {
        if (isDelayParam(key)) return Integer.toString(parseDelayHours(value));
        if (isBooleanParam(key)) {
            String normalized = value == null ? "" : value.trim().toLowerCase();
            if (!Set.of("true", "false").contains(normalized)) {
                throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), AUTO_SETTLE_PARAM.equals(key)
                        ? "REFERRAL_REWARD_AUTO_SETTLE_ENABLED_INVALID" : "REFERRAL_REWARD_ENABLED_INVALID");
            }
            return normalized;
        }
        if ("newcomer.lockMode".equals(key)) {
            String normalized = value == null ? "" : value.trim().toLowerCase();
            if (!Set.of("risk_bucket", "direct").contains(normalized)) {
                throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REFERRAL_REWARD_LOCK_MODE_INVALID");
            }
            return normalized;
        }
        return parseAmount(key, value).toPlainString();
    }

    private BigDecimal parseAmount(String key, String value) {
        try {
            BigDecimal parsed = new BigDecimal(value).setScale(6, RoundingMode.UNNECESSARY);
            BigDecimal max = "newcomer.usdt".equals(key) ? new BigDecimal("50")
                    : "newcomer.nex".equals(key) ? new BigDecimal("500") : MAX_INVITER_BASE;
            if (parsed.signum() < 0 || parsed.compareTo(max) > 0) {
                throw new NumberFormatException();
            }
            return parsed.stripTrailingZeros();
        } catch (RuntimeException ex) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REFERRAL_REWARD_AMOUNT_INVALID");
        }
    }

    private boolean amplifies(String key, String before, String after) {
        if (isDelayParam(key)) return parseDelayHours(after) < parseDelayHours(before);
        if (isBooleanParam(key)) {
            return !Boolean.parseBoolean(before) && Boolean.parseBoolean(after);
        }
        if ("newcomer.lockMode".equals(key)) return !"direct".equalsIgnoreCase(before) && "direct".equalsIgnoreCase(after);
        return parseAmount(key, after).compareTo(parseAmount(key, before)) > 0;
    }

    private boolean isBooleanParam(String key) {
        return "enabled".equals(key) || AUTO_SETTLE_PARAM.equals(key);
    }

    public static boolean isDelayParam(String key) {
        return NEWCOMER_DELAY_PARAM.equals(key) || INVITER_DELAY_PARAM.equals(key);
    }

    private int parseDelayHours(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]?") || Integer.parseInt(value) > 72) {
            throw new BizException(422, "REFERRAL_REWARD_AMOUNT_INVALID");
        }
        return Integer.parseInt(value);
    }

    private int delayHours(String key) {
        return parseDelayHours(rawValue(key));
    }

    private static String timingText(int hours) {
        return timingText(hours, true);
    }

    private static String timingText(int hours, boolean paysReward) {
        return hours == 0 ? "预计注册后立即尝试" + (paysReward ? "发放" : "结算")
                : "预计注册满 " + hours + " 小时后" + (paysReward ? "发" : "结算");
    }

    private boolean freezeGiftOnRegistration() {
        return !"0".equals(config.activeValue(FREEZE_GIFT_KEY).orElse("1"));
    }

    private TreasuryCoverageSnapshot requireHealthyCoverage() {
        TreasuryCoverageSnapshot snapshot = coverage.snapshot();
        if (snapshot == null || !snapshot.reliable() || snapshot.coverageRatio() == null
                || snapshot.redlinePct() == null || snapshot.coverageRatio().signum() <= 0
                || snapshot.redlinePct().signum() <= 0) {
            throw new BizException(422, "B1_COVERAGE_DATA_UNAVAILABLE");
        }
        if (snapshot.redlineBreached()) {
            throw new BizException(422, "B1_COVERAGE_BELOW_REDLINE");
        }
        return snapshot;
    }

    private Map<String, Object> coverageDetail(TreasuryCoverageSnapshot snapshot) {
        return Map.of("coverageRatio", snapshot.coverageRatio(), "redlinePct", snapshot.redlinePct(),
                "reliable", snapshot.reliable(), "reserveUsd", snapshot.ratioReserveUsd(),
                "liabilitiesUsd", snapshot.ratioLiabilitiesUsd(), "redlineBreached", snapshot.redlineBreached());
    }

    private LocalDateTime effectiveAtRequired() {
        String raw = config.activeValue(EFFECTIVE_AT_KEY).orElseThrow(() ->
                new BizException(
                        OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        "REFERRAL_REWARD_EFFECTIVE_AT_MISSING"));
        try {
            Instant effectiveAt = Instant.parse(raw);
            if (Instant.EPOCH.equals(effectiveAt)) {
                throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REFERRAL_REWARD_EFFECTIVE_AT_INVALID");
            }
            return LocalDateTime.ofInstant(effectiveAt, DATABASE_ZONE);
        } catch (DateTimeException ex) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "REFERRAL_REWARD_EFFECTIVE_AT_INVALID");
        }
    }

    private void audit(String action, String resourceId, String operator, String key, Map<String, Object> detail) {
        settlementAudit(action, resourceId, operator, key, detail, false);
    }

    private void settlementAudit(String action, String resourceId, String operator, String key,
            Map<String, Object> detail, boolean automatic) {
        Map<String, Object> safe = new LinkedHashMap<>(detail);
        safe.put("idempotencyKey", key);
        audit.recordRequired(AuditLogWriteRequest.builder().action(action).resourceType("REFERRAL_REWARD")
                .resourceId(resourceId).actorUsername(StringUtils.hasText(operator) ? operator.trim() : "unknown-admin")
                .actorType(automatic ? "SYSTEM" : "ADMIN").traceId(automatic ? key : null)
                .riskLevel("HIGH").detail(safe).build());
    }

    private String actor(String fallback) {
        String resolved = AdminActorResolver.resolve(fallback);
        return StringUtils.hasText(resolved) ? resolved.trim() : "system";
    }

    private String requireReason(String reason) {
        if (!StringUtils.hasText(reason) || reason.trim().length() < 8 || reason.trim().length() > 200) {
            throw new BizException(OpsErrorCode.REASON_REQUIRED.httpStatus(), "OPERATION_REASON_TOO_SHORT");
        }
        return reason.trim();
    }

    private long requireExpectedVersion(Long expectedVersion) {
        if (expectedVersion == null || expectedVersion < 1) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "H8_EXPECTED_VERSION_REQUIRED");
        }
        return expectedVersion;
    }

    private long version(String raw) {
        try {
            long parsed = Long.parseLong(raw == null ? "" : raw.trim());
            if (parsed < 1 || parsed == Long.MAX_VALUE) throw new NumberFormatException();
            return parsed;
        } catch (RuntimeException ex) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "H8_CONFIG_VERSION_INVALID");
        }
    }

    /**
     * Explains a single-user settlement rejection only when the reward exists outside the
     * risk filter and a definitive K2 disposition/cluster hit proves the denial. Review
     * holds and preflight reads never produce this evidence.
     */
    private Map<String, Object> riskBlockedEvidence(CandidateInCohort scoped) {
        if (scoped == null || !scoped.candidate().newcomerDue()) return null;
        var candidate = scoped.candidate();
        EffectiveRewards reward = scoped.cohort().rewards();
        Map<String, Object> evidence = new LinkedHashMap<>();
        String rewardIdentity = "H8_NEWCOMER_GIFT:" + candidate.invitedUserId();
        evidence.put("rewardIdentity", rewardIdentity);
        evidence.put("rewardType", "NEWCOMER_WELCOME_GIFT");
        evidence.put("invitedUserId", candidate.invitedUserId());
        if (candidate.inviterUserId() != null) evidence.put("inviterUserId", candidate.inviterUserId());
        evidence.put("newcomerUsdt", reward.newcomerUsdt());
        evidence.put("newcomerNex", reward.newcomerNex());
        List<ReferralRewardMapper.K2GiftBlock> hits = mapper.findK2GiftBlocks(
                candidate.invitedUserId(), candidate.inviterUserId());
        List<String> clusters = hits.stream().map(ReferralRewardMapper.K2GiftBlock::clusterId)
                .filter(StringUtils::hasText).distinct().sorted().toList();
        if (clusters.size() == 1) {
            String clusterId = clusters.get(0);
            ReferralRewardMapper.K2GiftBlock hit = hits.stream()
                    .filter(candidateHit -> clusterId.equals(candidateHit.clusterId()))
                    .findFirst().orElseThrow();
            evidence.put("attribution", "UNIQUE_CLUSTER");
            evidence.put("clusterId", hit.clusterId());
            evidence.put("hitSource", hit.hitSource());
            if (StringUtils.hasText(hit.riskRowId())) evidence.put("riskRowId", hit.riskRowId());
            if (StringUtils.hasText(hit.disposition())) evidence.put("disposition", hit.disposition());
        } else if (clusters.size() > 1) {
            // Both the invited user and the inviter may match different hard blocks.
            // Keep the real rejection reason, but never attribute the reward to one cluster.
            evidence.put("attribution", "MULTI_CLUSTER");
            evidence.put("clusterIds", clusters);
            evidence.put("hitSources", hits.stream().map(ReferralRewardMapper.K2GiftBlock::hitSource)
                    .filter(StringUtils::hasText).distinct().sorted().toList());
        } else {
            List<ReferralRewardMapper.K2GiftBlock> fuzzy = mapper.findK2FuzzyGiftBlocks(
                    candidate.invitedUserId(), candidate.inviterUserId());
            if (fuzzy.isEmpty()) return null;
            // A substring LIKE match cannot prove which cluster owns the denial.
            evidence.put("attribution", "FUZZY_TEXT_ONLY");
            evidence.put("fuzzyClusterIds", fuzzy.stream().map(ReferralRewardMapper.K2GiftBlock::clusterId)
                    .filter(StringUtils::hasText).distinct().sorted().toList());
        }
        evidence.put("riskBlocked", true);
        return evidence;
    }

    private boolean hasNewcomerReward(EffectiveRewards rewards) {
        return rewards.newcomerUsdt().signum() > 0 || rewards.newcomerNex().signum() > 0;
    }

    private static final class RiskBlockedReferralException extends BizException {
        private final Map<String, Object> evidence;

        private RiskBlockedReferralException(Map<String, Object> evidence) {
            super(409, "REFERRAL_REWARD_USER_NOT_ELIGIBLE_OR_SETTLED");
            this.evidence = evidence;
        }

        private Map<String, Object> evidence() {
            return evidence;
        }
    }

    private void rejectedAudit(
            String action,
            String resourceId,
            String operator,
            String idempotencyKey,
            String reason,
            RuntimeException error) {
        rejectedAudit(action, resourceId, operator, idempotencyKey, reason, error, Map.of());
    }

    private void rejectedAudit(
            String action,
            String resourceId,
            String operator,
            String idempotencyKey,
            String reason,
            RuntimeException error,
            Map<String, Object> evidence) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("reason", StringUtils.hasText(reason) ? reason.trim() : "");
        detail.put("idempotencyKey", StringUtils.hasText(idempotencyKey) ? idempotencyKey.trim() : "");
        detail.put("error", StringUtils.hasText(error.getMessage())
                ? error.getMessage()
                : error.getClass().getSimpleName());
        if (!evidence.isEmpty()) detail.putAll(evidence);
        audit.recordRequiredInNewTransaction(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("REFERRAL_REWARD")
                .resourceId(StringUtils.hasText(resourceId) ? resourceId.trim() : "unknown")
                .actorUsername(actor(operator))
                .result("REJECTED")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private void validateIdempotency(String key) {
        if (!StringUtils.hasText(key)) {
            throw new BizException(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
    }

    private void requireProductionH8UnavailableInStrictSandbox(String code) {
        if (H8AcceptanceSandboxProfileCondition.isStrictIsolatedProfile(environment.getActiveProfiles())) {
            throw new BizException(409, code);
        }
        canonicalAccountSandbox();
    }

    private int canonicalAccountSandbox() {
        String[] activeProfiles = environment.getActiveProfiles();
        if (activeProfiles == null || activeProfiles.length != 1 || activeProfiles[0] == null) {
            throw new BizException(503, "H8_RUNTIME_PROFILE_UNSUPPORTED");
        }
        String profile = activeProfiles[0].trim().toLowerCase(java.util.Locale.ROOT);
        if ("dev".equals(profile)) return 0;
        if ("prod".equals(profile)) return 0;
        throw new BizException(503, "H8_RUNTIME_PROFILE_UNSUPPORTED");
    }

    private void requireAcceptanceSandboxProfile() {
        if (!H8AcceptanceSandboxProfileCondition.isStrictIsolatedProfile(environment.getActiveProfiles())) {
            throw new BizException(409, "H8_ACCEPTANCE_SANDBOX_PROFILE_REQUIRED");
        }
    }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
