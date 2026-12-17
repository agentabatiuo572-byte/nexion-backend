package ffdd.opsconsole.team.infrastructure;

import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.domain.VRankConfigRow;
import ffdd.opsconsole.team.domain.VRankRewardPayout;
import ffdd.opsconsole.team.domain.VRankRewardRuleRow;
import ffdd.opsconsole.team.mapper.TeamCommissionMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class MybatisTeamCommissionRepository implements TeamCommissionRepository {
    private final TeamCommissionMapper mapper;

    @Override
    public List<Map<String, Object>> vRankVoucherOptions(long nowMillis) {
        return mapper.vRankVoucherOptions(nowMillis);
    }

    @Override
    public List<Map<String, Object>> vRankSkuOptions() {
        return mapper.vRankSkuOptions();
    }

    @Override
    public List<Map<String, Object>> binarySettlements(int limit) {
        return mapper.binarySettlements(Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public Map<String, Object> binarySettlementSummary() {
        Map<String, Object> row = mapper.binarySettlementSummary();
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public Map<String, Object> binarySettlementSummaryWithPolicy(String residualPolicy) {
        Map<String, Object> row = mapper.binarySettlementSummaryWithPolicy(residualPolicy);
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public List<Map<String, Object>> vRankRows() {
        return mapper.vRankRows();
    }

    @Override
    public RankOverview rankOverview() {
        Map<Object, Map<String, Object>> ranks = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rewards = new LinkedHashMap<>();
        for (var row : mapper.rankOverview()) {
            ranks.putIfAbsent(row.get("rankId"), row);
            var items = rewards.computeIfAbsent(String.valueOf(row.get("v")), ignored -> new ArrayList<>());
            if (row.get("id") != null) items.add(row);
        }
        return new RankOverview(List.copyOf(ranks.values()), rewards);
    }

    @Override
    public Map<String, Object> lockVRankPolicy(String rank) {
        Map<String, Object> row = mapper.lockVRankPolicy(rank);
        return row == null ? Map.of() : row;
    }

    @Override
    public boolean updateVRankThreshold(String rank, String field, Object value) {
        return switch (field) {
            case "selfBuy" -> mapper.updateVRankSelfBuy(rank, value) > 0;
            case "directRefs" -> mapper.updateVRankDirectRefs(rank, value) > 0;
            case "teamGv" -> mapper.updateVRankTeamGv(rank, value) > 0;
            case "legCount" -> mapper.updateVRankLegCount(rank, value) > 0;
            case "legRank" -> mapper.updateVRankLegRank(rank, value == null ? null : String.valueOf(value)) > 0;
            case "purchaseL1Rate" -> mapper.updatePurchaseL1Rate(rank, value) > 0;
            case "purchaseL2Rate" -> mapper.updatePurchaseL2Rate(rank, value) > 0;
            case "monthlySalaryUsdt" -> {
                if (mapper.updateMonthlySalary(rank, value) != 1 || mapper.insertMonthlySalaryRate(rank, value) != 1) {
                    throw new IllegalStateException("VRANK_SALARY_RATE_WRITE_FAILED");
                }
                yield true;
            }
            default -> false;
        };
    }

    @Override
    public List<Map<String, Object>> f2Metrics() {
        return mapper.f2Metrics();
    }

    @Override
    public List<Map<String, Object>> f2PayoutStatistics() {
        return mapper.f2PayoutStatistics();
    }

    @Override
    public RateOverview rateOverview() {
        var rows = mapper.rateOverview();
        return new RateOverview(rows, rows.stream().filter(row -> row.get("currency") != null).toList());
    }

    @Override
    public List<Map<String, Object>> unilevelRates() {
        return mapper.unilevelRates();
    }

    @Override
    public boolean updateUnilevelRule(int layerNo, String field, Object value) {
        return switch (field) {
            case "usdtRate" -> mapper.updateUnilevelUsdtRate(layerNo, value) > 0;
            case "nexPerUsd" -> mapper.updateUnilevelNexPerUsd(layerNo, value) > 0;
            default -> false;
        };
    }

    @Override
    public List<Long> allUnilevelRuleIds() {
        return mapper.allUnilevelRuleIds();
    }

    @Override
    public List<Long> lockAllUnilevelRules() {
        return mapper.lockAllUnilevelRuleIds();
    }

    @Override
    public boolean insertUnilevelRule(int layerNo, BigDecimal usdtRate, BigDecimal nexPerUsd) {
        return mapper.insertUnilevelRule(layerNo, usdtRate, nexPerUsd) > 0;
    }

    @Override
    public List<Map<String, Object>> rateTiers() {
        return mapper.rateTiers();
    }

    @Override
    public List<Map<String, Object>> vRankRewards(String rank) {
        return mapper.vRankRewards(rank);
    }

    @Override
    public List<Map<String, Object>> vRankRewardsForUpdate(String rank) {
        return mapper.vRankRewardsForUpdate(rank);
    }

    @Override
    public boolean addVRankReward(String rank, Map<String, Object> reward) {
        return mapper.insertVRankReward(
                rank,
                text(reward, "id"),
                text(reward, "type"),
                reward.get("amount"),
                text(reward, "voucherId"),
                text(reward, "skuId"),
                text(reward, "custom")) > 0;
    }

    @Override
    public boolean updateVRankReward(String rank, String rewardId, Map<String, Object> reward) {
        return mapper.updateVRankReward(
                rank,
                rewardId,
                text(reward, "type"),
                reward.get("amount"),
                text(reward, "voucherId"),
                text(reward, "skuId"),
                text(reward, "custom")) > 0;
    }

    @Override
    public boolean deleteVRankReward(String rank, String rewardId) {
        return mapper.deleteVRankReward(rank, rewardId) > 0;
    }

    @Override
    public Map<String, Object> leadershipPoolSummary() {
        Map<String, Object> row = mapper.leadershipPoolSummary();
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public Map<String, Object> rankLeadershipTotals() {
        return mapper.rankLeadershipTotals();
    }

    @Override
    public PoolOverview poolOverview(List<Map<String, Object>> loadedRanks) {
        if (loadedRanks != null) return new PoolOverview(mapper.adminPoolSummary(), loadedRanks);
        var rows = mapper.adminPoolWithRanks();
        var summary = rows.get(0);
        return new PoolOverview(summary, summary.get("rankId") == null ? List.of() : rows);
    }

    @Override
    public List<Map<String, Object>> leadershipRanks() {
        return mapper.leadershipRanks();
    }

    @Override
    public List<Map<String, Object>> leadershipVoterRanks(int minRank) {
        return mapper.leadershipVoterRanks(minRank);
    }

    @Override
    public List<Map<String, Object>> quotaRows() {
        return mapper.quotaRows();
    }

    @Override
    public List<Map<String, Object>> quotaUsages(int limit) {
        return mapper.quotaUsages(Math.max(1, Math.min(limit, 100)));
    }

    @Override
    public QuotaOverview quotaOverview(int limit) {
        List<Map<String, Object>> tiers = new ArrayList<>();
        List<Map<String, Object>> usages = new ArrayList<>();
        for (var row : mapper.quotaOverview(Math.max(1, Math.min(limit, 100)))) {
            if (row.get("usageId") == null) {
                tiers.add(row);
                continue;
            }
            var usage = new LinkedHashMap<String, Object>();
            usage.put("id", row.get("usageId"));
            if (row.containsKey("usageQuotaCode")) usage.put("quotaCode", row.get("usageQuotaCode"));
            if (row.containsKey("usageProductNo")) usage.put("productNo", row.get("usageProductNo"));
            for (var key : List.of("userId", "orderNo", "quantity")) {
                if (row.containsKey(key)) usage.put(key, row.get(key));
            }
            usage.put("status", row.get("usageStatus"));
            usage.put("occurredAt", row.get("occurredAt"));
            usages.add(usage);
        }
        return new QuotaOverview(tiers, usages);
    }

    @Override
    public boolean updateHardwareQuotaTierCas(String quotaCode, int expectedMonthlyQuota, int monthlyQuota) {
        return mapper.updateHardwareQuotaTierCas(quotaCode, expectedMonthlyQuota, monthlyQuota) > 0;
    }

    @Override
    public boolean recycleHardwareQuotaUsage(Long usageId, String reason) {
        return mapper.recycleHardwareQuotaUsage(usageId, reason) > 0;
    }

    @Override
    public List<Map<String, Object>> ambassadorBands() {
        return mapper.ambassadorBands();
    }

    @Override
    public Map<String, Object> ambassadorSummary() {
        Map<String, Object> row = mapper.ambassadorSummary();
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public List<Map<String, Object>> ambassadorApplications(int limit) {
        return mapper.ambassadorApplications(Math.max(1, Math.min(limit, 100)));
    }

    @Override
    public AmbassadorOverview ambassadorOverview(int limit) {
        var rows = mapper.ambassadorOverview(Math.max(1, Math.min(limit, 100)));
        var summary = new LinkedHashMap<>(rows.get(0));
        summary.put("requestedBudgetUsd", summary.get("totalBudgetUsd"));
        summary.put("kolBudgetPct", summary.get("maxKolBudgetPct"));
        summary.put("status", summary.get("summaryStatus"));
        List<Map<String, Object>> bands = new ArrayList<>();
        List<Map<String, Object>> applications = new ArrayList<>();
        for (var row : rows) {
            if (row.get("count") != null) bands.add(row);
            if (row.get("id") != null) {
                var application = new LinkedHashMap<String, Object>();
                for (var key : List.of("id", "userId", "applicantName", "region", "city", "currentRank",
                        "requestedBudgetUsd", "kolBudgetPct", "status", "eventDate", "createdAt")) {
                    if (row.containsKey(key)) application.put(key, row.get(key));
                }
                applications.add(application);
            }
        }
        return new AmbassadorOverview(summary, bands, applications);
    }

    @Override
    public Map<String, Object> ambassadorPolicy() {
        Map<String, Object> row = mapper.ambassadorPolicy();
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public boolean updateAmbassadorPolicyCas(
            long expectedRevision,
            String policyVersion,
            BigDecimal defaultBudgetUsdt,
            String bucketsJson,
            String operator) {
        return mapper.updateAmbassadorPolicyCas(
                expectedRevision, policyVersion, defaultBudgetUsdt, bucketsJson, operator) == 1;
    }

    @Override
    public boolean insertAmbassadorBudgetGrants(Long applicationId, String operator) {
        return mapper.insertAmbassadorBudgetGrants(applicationId, operator) == 1;
    }

    @Override
    public List<Map<String, Object>> leaderboardPodium(BigDecimal minVolumeUsd, int limit) {
        return mapper.leaderboardPodium(
                minVolumeUsd == null ? BigDecimal.ZERO : minVolumeUsd,
                Math.max(1, Math.min(limit, 50)));
    }

    @Override
    public Map<String, Object> leaderboardSummary() {
        Map<String, Object> row = mapper.leaderboardSummary();
        return row == null ? new LinkedHashMap<>() : row;
    }

    @Override
    public List<Map<String, Object>> commissionEvents(int limit) {
        return mapper.commissionEvents(Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public Map<String, Object> commissionEventById(long eventId) {
        return mapper.commissionEventById(eventId);
    }

    @Override
    public int countEventUserSuspended(long eventId) {
        return mapper.countEventUserSuspended(eventId);
    }

    @Override
    public List<Map<String, Object>> commissionKindSummary() {
        return mapper.commissionKindSummary();
    }

    @Override
    public List<Map<String, Object>> commissionAuditFeed(int limit) {
        return mapper.commissionAuditFeed(Math.max(1, Math.min(limit, 50)));
    }

    @Override
    public boolean updateCommissionStatus(String eventId, String status) {
        return mapper.updateCommissionStatus(eventId, normalizeStatus(status)) > 0;
    }

    @Override
    public boolean updateCommissionStatusCas(String eventId,String expectedStatus,String status,long expectedVersion){
        return mapper.updateCommissionStatusCas(eventId,normalizeStatus(expectedStatus),normalizeStatus(status),expectedVersion)>0;
    }

    @Override
    public boolean recordCommissionOperation(String eventId,String operationType,String idempotencyKey,long expectedVersion,String operator,String reason){
        return mapper.insertCommissionOperation(eventId,operationType,idempotencyKey,expectedVersion,operator,reason)>0;
    }

    // F4 · 修复2:V-Rank 票权写业务表。votes 由 service 校验非负后传入。
    @Override
    public boolean updateVRankLeadershipVotes(String rankCode, int votes) {
        return mapper.updateVRankLeadershipVotes(rankCode, votes) > 0;
    }

    // 大使审批只允许按申请 id 精确更新，禁止“最新 PENDING”并发误批。
    @Override
    public boolean updateAmbassadorStatus(String applicationId, String status, String reviewer, String reason) {
        String canonical = normalizeStatus(status);
        Long numericId = parseLongOrNull(applicationId);
        return numericId != null && mapper.updateAmbassadorStatusById(numericId, canonical, reviewer, reason) > 0;
    }

    // F4 · 修复4:榜单处置 INSERT 流水。
    @Override
    public boolean insertLeaderboardAction(String period, String actionType, String reason, String operator) {
        return mapper.insertLeaderboardAction(period, actionType, reason, operator) > 0;
    }

    @Override
    public String leaderboardDisqualificationEvidence(long memberUserId) {
        return mapper.leaderboardDisqualificationEvidence(memberUserId);
    }

    @Override
    public boolean insertLeaderboardMemberAction(String period, Long memberUserId, String actionType, String reason, String operator) {
        return mapper.insertLeaderboardMemberAction(period, memberUserId, actionType, reason, operator) > 0;
    }

    @Override
    public List<Map<String, Object>> leaderboardCandidates(BigDecimal minVolumeUsd, int limit) {
        return mapper.leaderboardCandidates(minVolumeUsd, Math.max(1, Math.min(limit, 100)));
    }

    @Override
    public List<Map<String, Object>> leaderboardCandidates(
            String period,
            java.time.LocalDateTime fromInclusive,
            java.time.LocalDateTime toExclusive,
            BigDecimal minComputePoints,
            int limit) {
        return mapper.leaderboardCandidatesByPeriod(
                period, fromInclusive, toExclusive, minComputePoints, Math.max(1, Math.min(limit, 100)), 0,
                java.time.LocalDateTime.now(ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE));
    }

    // ============================================================
    // F1 V-Rank 晋升引擎(Sprint 1+2)
    // ============================================================

    @Override
    public List<VRankConfigRow> vRankConfigRows() {
        return mapper.vRankConfigRows().stream()
                .map(this::toVRankConfigRow)
                .toList();
    }

    private VRankConfigRow toVRankConfigRow(Map<String, Object> raw) {
        return new VRankConfigRow(
                text(raw, "rankCode"),
                decimal(raw.get("selfComputePoints")).longValue(),
                integer(raw.get("directRefs"), 0),
                decimal(raw.get("teamComputePoints")).longValue(),
                textOr(raw.get("requiredDownlineRank"), null),
                integer(raw.get("requiredDownlineCount"), 0),
                integer(raw.get("sortOrder"), 0),
                textOr(raw.get("unilevelDepth"), null),
                decimal(raw.get("peerBonusRate")),
                integer(raw.get("leadershipVotes"), 0));
    }

    @Override
    public String currentMemberVRank(Long userId) {
        String rank = mapper.currentMemberVRank(userId);
        return rank == null || rank.isBlank() ? "V0" : rank;
    }

    @Override
    public boolean updateMemberVRank(Long userId, String newRank) {
        boolean canonicalUpdated = mapper.updateMemberVRank(userId, newRank) > 0;
        if (!canonicalUpdated) {
            return false;
        }
        mapper.syncUserVRank(userId, newRank);
        mapper.syncMemberVRankProjections(userId, newRank);
        return true;
    }

    @Override
    public boolean hasPreviouslyReachedVRank(Long userId, int rankLevel) {
        return mapper.hasPreviouslyReachedVRank(userId, rankLevel);
    }

    @Override
    public boolean insertUserLevelLog(Long userId,
                                      String fromCode,
                                      String toCode,
                                      String reason,
                                      String operator,
                                      String snapshotJson,
                                      String triggerEventId,
                                      String auditNo,
                                      boolean isManual) {
        return mapper.insertUserLevelLog(
                userId,
                fromCode,
                toCode,
                reason,
                operator,
                snapshotJson,
                triggerEventId,
                auditNo,
                isManual ? 1 : 0,
                mapper.lockMonthlySalaryForArrival(toCode)) > 0;
    }

    // ============================================================
    // F1 V-Rank 奖励派发(Sprint 3)
    // ============================================================

    @Override
    public List<VRankRewardRuleRow> selectVRankRewardRulesByRank(String rankCode) {
        return mapper.selectVRankRewardRulesByRank(rankCode).stream()
                .map(this::toVRankRewardRuleRow)
                .toList();
    }

    private VRankRewardRuleRow toVRankRewardRuleRow(Map<String, Object> raw) {
        return new VRankRewardRuleRow(
                text(raw, "rewardId"),
                text(raw, "rankCode"),
                text(raw, "rewardType"),
                optionalDecimal(raw.get("amount")),
                textOr(raw.get("voucherId"), null),
                textOr(raw.get("skuId"), null),
                textOr(raw.get("customLabel"), null),
                integer(raw.get("sortOrder"), 0));
    }

    @Override
    public Long findSponsorUserId(Long userId) {
        return mapper.findSponsorUserId(userId);
    }

    @Override
    public boolean existsVRankRewardPayout(Long userId, String rankCode, String rewardType) {
        return mapper.countVRankRewardPayout(userId, rankCode, rewardType) > 0;
    }

    @Override
    public Long insertCommissionEvent(Long userId,
                                      String commissionType,
                                      Long sourceUserId,
                                      String currency,
                                      BigDecimal amountUsdt,
                                      BigDecimal amountNex,
                                      String status,
                                      int coolingDays,
                                      String remark) {
        int rows = mapper.insertCommissionEvent(
                userId,
                commissionType,
                sourceUserId,
                currency,
                amountUsdt == null ? BigDecimal.ZERO : amountUsdt,
                amountNex == null ? BigDecimal.ZERO : amountNex,
                status,
                coolingDays,
                remark);
        if (rows == 0) {
            return null;
        }
        Long id = mapper.selectLastInsertId();
        return id;
    }

    @Override
    public Long insertNetworkCommissionEvent(Long userId,
                                             String commissionType,
                                             Long sourceUserId,
                                             Integer layerNo,
                                             String orderNo,
                                             BigDecimal orderAmountUsdt,
                                             String currency,
                                             BigDecimal amountUsdt,
                                             BigDecimal amountNex,
                                             String status,
                                             int coolingDays,
                                             String remark) {
        int rows = mapper.insertNetworkCommissionEvent(
                userId,
                commissionType,
                sourceUserId,
                layerNo,
                orderNo,
                orderAmountUsdt,
                currency,
                amountUsdt == null ? BigDecimal.ZERO : amountUsdt,
                amountNex == null ? BigDecimal.ZERO : amountNex,
                status,
                coolingDays,
                remark);
        if (rows == 0) {
            return null;
        }
        return mapper.selectLastInsertId();
    }

    @Override
    public int countNetworkCommissionByOrder(Long userId, String orderNo) {
        return mapper.countNetworkCommissionByOrder(userId, orderNo);
    }

    @Override
    public boolean insertVRankRewardPayout(VRankRewardPayout payout) {
        return mapper.insertVRankRewardPayout(
                payout.payoutId(),
                payout.userId(),
                payout.rankCode(),
                payout.rewardType(),
                payout.amount(),
                payout.voucherId(),
                payout.skuId(),
                payout.customLabel(),
                payout.sponsorUserId(),
                payout.status(),
                payout.commissionEventId(),
                payout.billId(),
                payout.triggerEventId(),
                payout.operator(),
                payout.reason()) > 0;
    }

    @Override
    public boolean enqueueVRankSkuFulfillment(Long userId, String rankCode, String skuId, String reason) {
        return mapper.enqueueVRankSkuFulfillment(userId, rankCode, skuId, reason) > 0;
    }

    // Sprint5 端点 3:promotion-log 查询委托 mapper。SQL 用 IF(...) 兼容 MyBatis Boolean 映射,
    // 这里直接透传 mapper 返回的 Map 列表,字段 normalize 由 OpsTeamService.normalizePromotionLogRow 处理。
    @Override
    public List<Map<String, Object>> queryPromotionLog(Long userId,
                                                       String v,
                                                       String cohort,
                                                       String from,
                                                       String to) {
        return mapper.queryPromotionLogPage(userId, v, cohort, from, to, null, 100);
    }

    @Override
    public List<Map<String, Object>> queryPromotionLogPage(
            Long userId, String v, String cohort, String from, String to, Long beforeId, int limit) {
        return mapper.queryPromotionLogPage(userId, v, cohort, from, to, beforeId, limit);
    }

    @Override
    public long countPromotionLog(Long userId, String v, String cohort, String from, String to) {
        return mapper.countPromotionLog(userId, v, cohort, from, to);
    }

    @Override
    public Long countUpwardPromotions(LocalDateTime from, LocalDateTime until) {
        return mapper.countUpwardPromotions(from, until);
    }

    // ============================================================
    // F1 V-Rank 派发流水查询/补发/撤销(Sprint 6 端点第二组)
    // ============================================================

    @Override
    public List<Map<String, Object>> queryRewardPayoutsPage(
            String type, String v, String status, Long userId, Long beforeId, int limit) {
        return mapper.queryRewardPayoutsPage(type, v, status, userId, beforeId, limit);
    }

    @Override
    public long countRewardPayouts(String type, String v, String status, Long userId) {
        return mapper.countRewardPayouts(type, v, status, userId);
    }

    @Override
    public Map<String, Object> findRewardPayoutByPayoutId(String payoutId) {
        return mapper.findRewardPayoutByPayoutId(payoutId);
    }

    @Override
    public boolean updateRewardPayoutStatus(String payoutId, String newStatus, String operator, String reason) {
        return mapper.updateRewardPayoutStatus(payoutId, newStatus, operator, reason) > 0;
    }

    @Override
    public int reverseCommissionEvent(Long commissionEventId) {
        if (commissionEventId == null) {
            return 0;
        }
        return mapper.reverseCommissionEvent(commissionEventId);
    }

    @Override
    public Map<String, Object> lockVrankVoucherGrant(Long userId, String voucherId, String sourceId) {
        return mapper.lockVrankVoucherGrant(userId, voucherId, sourceId);
    }

    @Override
    public Map<String, Object> lockLatestVrankVoucherGrant(Long userId, String voucherId, String sourcePrefix) {
        // 下单、支付和订单关闭都先锁买家，再读取订单和券。
        mapper.lockVrankVoucherBuyer(userId);
        return mapper.lockLatestVrankVoucherGrant(userId, voucherId, sourcePrefix);
    }

    @Override
    public int revokeVrankVoucherGrant(Long userId, String voucherId, String sourceId, String expectedStatus) {
        return mapper.revokeVrankVoucherGrant(userId, voucherId, sourceId, expectedStatus);
    }

    @Override
    public BigDecimal lockVrankWalletUsdt(Long userId) {
        return mapper.lockVrankWalletUsdt(userId);
    }

    @Override
    public int debitVrankWalletUsdt(Long userId, BigDecimal amount) {
        return mapper.debitVrankWalletUsdt(userId, amount);
    }

    @Override
    public boolean linkReissuedRewardCommission(String payoutId, Long eventId, String billId) {
        return mapper.linkReissuedRewardCommission(payoutId, eventId, billId) == 1;
    }

    private String text(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** textOr:text 的 "非空或 fallback" 变体,用于可空字段(如 required_downline_rank)。 */
    private String textOr(Object raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String value = String.valueOf(raw).trim();
        return value.isEmpty() || "null".equalsIgnoreCase(value) ? fallback : value;
    }

    private BigDecimal decimal(Object raw) {
        if (raw == null) {
            return BigDecimal.ZERO;
        }
        if (raw instanceof BigDecimal decimal) {
            return decimal;
        }
        if (raw instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        try {
            return new BigDecimal(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    /** A missing entitlement amount is semantically different from a zero monetary reward. */
    private BigDecimal optionalDecimal(Object raw) {
        return raw == null ? null : decimal(raw);
    }

    private int integer(Object raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String normalizeStatus(String status) {
        if (status == null) {
            return "PENDING";
        }
        String normalized = status.trim().toLowerCase();
        return switch (normalized) {
            case "unlocked", "available", "可提", "已解锁" -> "UNLOCKED";
            case "frozen", "已冻结" -> "FROZEN";
            case "rejected", "已驳回" -> "REJECTED";
            case "rollback", "reversed", "异常回退" -> "REVERSED";
            case "pending", "计提", "冷却中" -> "PENDING";
            default -> status.trim().toUpperCase();
        };
    }
}
