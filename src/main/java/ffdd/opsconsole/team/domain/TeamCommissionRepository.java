package ffdd.opsconsole.team.domain;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public interface TeamCommissionRepository {
    List<Map<String, Object>> binarySettlements(int limit);

    Map<String, Object> binarySettlementSummary();

    default Map<String, Object> binarySettlementSummaryWithPolicy(String residualPolicy) {
        return binarySettlementSummary();
    }

    List<Map<String, Object>> vRankRows();

    record RankOverview(List<Map<String, Object>> ranks, Map<String, List<Map<String, Object>>> rewards) { }

    default RankOverview rankOverview() {
        var ranks = vRankRows();
        Map<String, List<Map<String, Object>>> rewards = new LinkedHashMap<>();
        for (var row : ranks) {
            String rank = String.valueOf(row.get("v"));
            rewards.put(rank, vRankRewards(rank));
        }
        return new RankOverview(ranks, rewards);
    }

    Map<String, Object> lockVRankPolicy(String rank);

    boolean updateVRankThreshold(String rank, String field, Object value);

    List<Map<String, Object>> f2Metrics();

    List<Map<String, Object>> f2PayoutStatistics();

    record RateOverview(List<Map<String, Object>> metrics, List<Map<String, Object>> payouts) { }

    default RateOverview rateOverview() {
        return new RateOverview(f2Metrics(), f2PayoutStatistics());
    }

    List<Map<String, Object>> unilevelRates();

    boolean updateUnilevelRule(int layerNo, String field, Object value);

    default List<Long> allUnilevelRuleIds() {
        throw new UnsupportedOperationException("UNILEVEL_BOOTSTRAP_NOT_IMPLEMENTED");
    }

    default List<Long> lockAllUnilevelRules() {
        throw new UnsupportedOperationException("UNILEVEL_BOOTSTRAP_NOT_IMPLEMENTED");
    }

    default boolean insertUnilevelRule(int layerNo, BigDecimal usdtRate, BigDecimal nexPerUsd) {
        throw new UnsupportedOperationException("UNILEVEL_BOOTSTRAP_NOT_IMPLEMENTED");
    }

    List<Map<String, Object>> rateTiers();

    List<Map<String, Object>> vRankRewards(String rank);

    List<Map<String, Object>> vRankRewardsForUpdate(String rank);

    default List<Map<String, Object>> vRankVoucherOptions(long nowMillis) { return List.of(); }

    default List<Map<String, Object>> vRankSkuOptions() { return List.of(); }

    boolean addVRankReward(String rank, Map<String, Object> reward);

    boolean updateVRankReward(String rank, String rewardId, Map<String, Object> reward);

    boolean deleteVRankReward(String rank, String rewardId);

    Map<String, Object> leadershipPoolSummary();

    default Map<String, Object> rankLeadershipTotals() { return leadershipPoolSummary(); }

    record PoolOverview(Map<String, Object> summary, List<Map<String, Object>> ranks) { }

    default PoolOverview poolOverview(List<Map<String, Object>> loadedRanks) {
        var summary = new LinkedHashMap<>(leadershipPoolSummary());
        summary.putAll(leaderboardSummary());
        return new PoolOverview(summary, loadedRanks == null ? vRankRows() : loadedRanks);
    }

    List<Map<String, Object>> leadershipRanks();

    List<Map<String, Object>> leadershipVoterRanks(int minRank);

    List<Map<String, Object>> quotaRows();

    default List<Map<String, Object>> quotaUsages(int limit) { return List.of(); }

    record QuotaOverview(List<Map<String, Object>> tiers, List<Map<String, Object>> usages) { }

    default QuotaOverview quotaOverview(int limit) {
        return new QuotaOverview(quotaRows(), quotaUsages(limit));
    }

    default boolean updateHardwareQuotaTierCas(String quotaCode, int expectedMonthlyQuota, int monthlyQuota) {
        return false;
    }

    default boolean recycleHardwareQuotaUsage(Long usageId, String reason) { return false; }

    List<Map<String, Object>> ambassadorBands();

    Map<String, Object> ambassadorSummary();

    default List<Map<String, Object>> ambassadorApplications(int limit) { return List.of(); }

    record AmbassadorOverview(Map<String, Object> summary, List<Map<String, Object>> bands,
                              List<Map<String, Object>> applications) { }

    default AmbassadorOverview ambassadorOverview(int limit) {
        return new AmbassadorOverview(ambassadorSummary(), ambassadorBands(), ambassadorApplications(limit));
    }

    default Map<String, Object> ambassadorPolicy() { return Map.of(); }

    default boolean updateAmbassadorPolicyCas(
            long expectedRevision,
            String policyVersion,
            BigDecimal defaultBudgetUsdt,
            String bucketsJson,
            String operator) { return false; }

    default boolean insertAmbassadorBudgetGrants(Long applicationId, String operator) { return false; }

    /** 领奖台必须与结算同口径:低于榜单最小额(F.leaderboard.minUsd)的成员不进榜。 */
    List<Map<String, Object>> leaderboardPodium(BigDecimal minVolumeUsd, int limit);

    Map<String, Object> leaderboardSummary();

    default String leaderboardDisqualificationEvidence(long memberUserId) { return null; }

    List<Map<String, Object>> commissionEvents(int limit);

    Map<String, Object> commissionEventById(long eventId);

    int countEventUserSuspended(long eventId);

    List<Map<String, Object>> commissionKindSummary();

    List<Map<String, Object>> commissionAuditFeed(int limit);

    boolean updateCommissionStatus(String eventId, String status);

    boolean updateCommissionStatusCas(String eventId,String expectedStatus,String status,long expectedVersion);

    boolean recordCommissionOperation(String eventId,String operationType,String idempotencyKey,long expectedVersion,String operator,String reason);

    // F4 · 修复2:V-Rank 票权权重(leadership_votes)写业务表 nx_v_rank_config。
    // F.pool.votes.V{n} → UPDATE nx_v_rank_config.leadership_votes WHERE rank_code=V{n}。
    boolean updateVRankLeadershipVotes(String rankCode, int votes);

    // F4 · 修复3:大使审批写业务表 nx_team_ambassador_application.status。
    // applicationId 可解析为数字时按 id 精确匹配;否则 fallback 到"最新一条 PENDING"处置。
    boolean updateAmbassadorStatus(String applicationId, String status, String reviewer, String reason);

    // F4 · 修复4:榜单处置 INSERT 流水到 nx_team_leaderboard_action。
    // member_user_id=0 表示"本期全局期处置"(非针对具体用户的期级 action)。
    boolean insertLeaderboardAction(String period, String actionType, String reason, String operator);

    default boolean insertLeaderboardMemberAction(String period, Long memberUserId, String actionType, String reason, String operator) { return false; }

    default List<Map<String, Object>> leaderboardCandidates(BigDecimal minVolumeUsd, int limit) { return List.of(); }

    default List<Map<String, Object>> leaderboardCandidates(
            String period,
            java.time.LocalDateTime fromInclusive,
            java.time.LocalDateTime toExclusive,
            BigDecimal minComputePoints,
            int limit) {
        return leaderboardCandidates(minComputePoints, limit);
    }

    // ============================================================
    // F1 V-Rank 晋升引擎(Sprint 1+2):引擎读取 + 写入接口
    // ============================================================

    /** 读 13 阶 nx_v_rank_config(按 sort_order 升序),供引擎逐阶判定。 */
    List<VRankConfigRow> vRankConfigRows();

    /**
     * 读用户当前 v_rank — 来自 nx_team_member 自循环行(user_id=member_user_id=userId)。
     * 行不存在时返回 "V0"(默认阶)。
     */
    String currentMemberVRank(Long userId);

    /**
     * 更新用户 v_rank(自循环行 user_id=member_user_id=userId)。
     * 若自循环行不存在则插入一条(WHERE 条件命中 0 行时返回 false,引擎上层负责保证自循环行存在或先 INSERT)。
     */
    boolean updateMemberVRank(Long userId, String newRank);

    /** Checks both sides of prior changes so a downgrade cannot reopen a reward. */
    default boolean hasPreviouslyReachedVRank(Long userId, int rankLevel) {
        return false;
    }

    /**
     * INSERT nx_user_level_log 晋升流水(level_type='VRANK')。
     *
     * @param userId          被晋升用户
     * @param fromCode        原阶(如 "V0")
     * @param toCode          新阶(如 "V2")
     * @param reason          审计原因(triggerType.code())
     * @param operator        操作来源(ENGINE / admin 账号)
     * @param snapshotJson    评估快照 JSON(可 null)
     * @param triggerEventId  触发事件 ID(可 null,幂等链)
     * @param auditNo         审计序号(单次晋升唯一)
     * @param isManual        1=运营手动,0=引擎自动
     */
    boolean insertUserLevelLog(Long userId,
                               String fromCode,
                               String toCode,
                               String reason,
                               String operator,
                               String snapshotJson,
                               String triggerEventId,
                               String auditNo,
                               boolean isManual);

    // ============================================================
    // F1 V-Rank 奖励派发(Sprint 3):规则读 + commission_event/payout 写 + sponsor 查询
    // ============================================================

    /**
     * 读指定阶的全部奖励规则(is_deleted=0 AND status=1,按 sort_order 升序)。
     * 由 {@code VRankRewardDispatcher} 在晋升达成后消费。
     */
    List<VRankRewardRuleRow> selectVRankRewardRulesByRank(String rankCode);

    /**
     * 查 L1 上线 sponsor_user_id(来自 nx_sponsorship.user_id=userId)。
     * 无有效上级时返回 null。
     */
    Long findSponsorUserId(Long userId);

    /**
     * 幂等检查:同 user/rank/rewardType 是否已有派发记录（含撤销；补发须走原记录）。
     * 派发前调用,防止多次评估触发重复派发。
     */
    boolean existsVRankRewardPayout(Long userId, String rankCode, String rewardType);

    /**
     * INSERT nx_commission_event — 资金类奖励(usdt/培育 nex)落 D4 台账事件。
     *
     * @param userId          接收方 user_id
     * @param commissionType  {@code vrank_reward}(本人奖励) / {@code cultivation}(培育类给 sponsor)
     * @param sourceUserId    触发用户(被晋升人);cultivation 时为下线
     * @param currency        USDT / UVT
     * @param amountUsdt      USDT 金额(UVT 类为 0)
     * @param amountNex       UVT 金额(USDT 类为 0)
     * @param status          默认 PENDING(冷却) — 由后续结算流程 UNLOCKED
     * @param coolingDays     冷却天数(unlock_at = NOW()+coolingDays;PRD line231 默认30,读 commission/cooling-days 配置)
     * @param remark          审计备注(含 rank_code/operator)
     * @return 自增 id(用于 payout 关联)
     */
    Long insertCommissionEvent(Long userId,
                               String commissionType,
                               Long sourceUserId,
                               String currency,
                               java.math.BigDecimal amountUsdt,
                               java.math.BigDecimal amountNex,
                               String status,
                               int coolingDays,
                               String remark);

    /**
     * F2: INSERT nx_commission_event (network kind,带 layer_no + order_no + order_amount_usd)。
     * @param coolingDays 冷却天数(unlock_at = NOW()+coolingDays;PRD line231 默认30,读 commission/cooling-days 配置)
     * @return 自增 id(用于 D4 台账关联);0 行返回 null
     */
    Long insertNetworkCommissionEvent(Long userId,
                                      String commissionType,
                                      Long sourceUserId,
                                      Integer layerNo,
                                      String orderNo,
                                      java.math.BigDecimal orderAmountUsdt,
                                      String currency,
                                      java.math.BigDecimal amountUsdt,
                                      java.math.BigDecimal amountNex,
                                      String status,
                                      int coolingDays,
                                      String remark);

    /** F2 幂等:同 orderNo + userId + network 已派发计数。 */
    int countNetworkCommissionByOrder(Long userId, String orderNo);

    /**
     * INSERT nx_v_rank_reward_payout — 派发流水落库(所有类型最终都写一条)。
     *
     * @param payout 完整流水字段(资金类带 commission_event_id/bill_id,H7 voucher 已授权为 GRANTED,
     *               E 域 SKU 未接入时为 PENDING_GRANT)
     * @return true=插入成功
     */
    boolean insertVRankRewardPayout(VRankRewardPayout payout);

    default boolean enqueueVRankSkuFulfillment(Long userId, String rankCode, String skuId, String reason) { return false; }

    // ============================================================
    // F1 V-Rank 晋升流水查询(Sprint 5):promotion-log 端点读取
    // ============================================================

    /**
     * 查 V-Rank 晋升流水(nx_user_level_log WHERE level_type='VRANK' AND is_deleted=0)。
     *
     * <p>LEFT JOIN nx_user 取 nickname;cohort 取 nx_janus_device.cohort_id(最新一条);
     * reason LIKE '[MANUAL]%' 标记为手动覆盖。ORDER BY created_at DESC, id DESC LIMIT 100。
     *
     * @param userId 精确匹配 user_id(null=不过滤)
     * @param v      阶代码(如 "V3",同时匹配 from_code/to_code;null/空=不过滤)
     * @param cohort nx_janus_device.cohort_id 模糊匹配(null/空=不过滤)
     * @param from   created_at >= from(YYYY-MM-DD;null/空=不过滤)
     * @param to     created_at <= to(YYYY-MM-DD 闭区间,内部拼 ' 23:59:59';null/空=不过滤)
     * @return 流水行列表(id/userId/fromCode/toCode/reason/operator/isManual/cohort/nickname/createdAt)
     */
    List<Map<String, Object>> queryPromotionLog(Long userId,
                                                String v,
                                                String cohort,
                                                String from,
                                                String to);

    default List<Map<String, Object>> queryPromotionLogPage(
            Long userId, String v, String cohort, String from, String to, Long beforeId, int limit) {
        return queryPromotionLog(userId, v, cohort, from, to).stream().limit(limit).toList();
    }

    default long countPromotionLog(Long userId, String v, String cohort, String from, String to) {
        return queryPromotionLog(userId, v, cohort, from, to).size();
    }

    default Long countUpwardPromotions(LocalDateTime from, LocalDateTime until) { return null; }

    // ============================================================
    // F1 V-Rank 派发流水查询/补发/撤销(Sprint 6 端点第二组)
    // ============================================================

    /** Stable keyset page ordered by descending row id; beforeId is the opaque cursor. */
    default List<Map<String, Object>> queryRewardPayoutsPage(
            String type, String v, String status, Long userId, Long beforeId, int limit) {
        return List.of();
    }

    default long countRewardPayouts(String type, String v, String status, Long userId) {
        return 0;
    }

    /**
     * 按 payout_id 精确查单条 payout(忽略软删)。
     * 用于 reissue/reverse 端点定位原流水。
     */
    Map<String, Object> findRewardPayoutByPayoutId(String payoutId);

    /**
     * UPDATE payout 状态 + operator + reason + 时间戳(REVERSED 时同步写 reversed_at)。
     */
    boolean updateRewardPayoutStatus(String payoutId, String newStatus, String operator, String reason);

    /**
     * 红冲反向:UPDATE nx_commission_event.status='REVERSED' WHERE id=commissionEventId。
     * 用于 reverse 端点的 D4 反向冲正(OpsTeamService.postCommissionLedgerIfStatusChanged 范式)。
     *
     * @return 影响行数(0=事件不存在或已软删,调用方按需处理)
     */
    int reverseCommissionEvent(Long commissionEventId);

    /**
     * F1 券冲正:按 H7 发放来源定位发放记录并锁定,返回状态与券面额(未实现时返回 null)。
     */
    default Map<String, Object> lockVrankVoucherGrant(Long userId, String voucherId, String sourceId) {
        return null;
    }

    /** F1 券冲正:锁定该用户该券下最新一轮 VRANK_REWARD 发放记录(未实现时返回 null)。 */
    default Map<String, Object> lockLatestVrankVoucherGrant(Long userId, String voucherId, String sourcePrefix) {
        return null;
    }

    /** F1 券冲正:作废尚未产生已结算抵扣的券，返回受影响行数。 */
    default int revokeVrankVoucherGrant(Long userId, String voucherId, String sourceId, String expectedStatus) {
        return 0;
    }

    /** F1 券冲正:锁定用户钱包 USDT 可用余额;无钱包返回 null。 */
    default BigDecimal lockVrankWalletUsdt(Long userId) {
        return null;
    }

    /** F1 券冲正:已用券扣回余额,允许扣成负数。 */
    default int debitVrankWalletUsdt(Long userId, BigDecimal amount) {
        return 0;
    }

    default boolean linkReissuedRewardCommission(String payoutId, Long eventId, String billId) {
        throw new UnsupportedOperationException("PAYOUT_COMMISSION_LINK_NOT_IMPLEMENTED");
    }
}
