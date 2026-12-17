package ffdd.opsconsole.team.mapper;

import ffdd.opsconsole.shared.canonical.StorefrontProductPublishGate;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriodSql;
import ffdd.opsconsole.shared.config.HardwareQuotaPeriod;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface TeamCommissionMapper extends BaseMapper<Object> {
    @Select("""
            SELECT v.voucher_id AS id, v.voucher_name AS name
              FROM nx_growth_voucher v
             WHERE v.is_deleted = 0
               AND v.status = 'active'
               AND v.wheel_only = 0
               AND (v.start_at = 0 OR v.start_at <= #{nowMillis})
               AND (v.end_at = 0 OR v.end_at >= #{nowMillis})
               AND (COALESCE(v.issuance_limit, 0) <= 0 OR
                    (SELECT COUNT(1) FROM nx_growth_voucher_grant g
                      WHERE g.voucher_id = v.voucher_id AND g.is_deleted = 0) < v.issuance_limit)
             ORDER BY v.updated_at DESC, v.id DESC
            """)
    List<Map<String, Object>> vRankVoucherOptions(@Param("nowMillis") long nowMillis);

    @Select("""
            SELECT product_no AS id, name
              FROM nx_product
             WHERE is_deleted = 0
               AND store_visible = 1
               AND UPPER(status) IN ('ACTIVE', 'ON_SALE')
               AND (inventory_mode='FINITE' OR UPPER(product_type)='SHARE')
               AND (inventory_mode='UNLIMITED' OR stock > 0)
             ORDER BY updated_at DESC, id DESC
            """)
    List<Map<String, Object>> vRankSkuOptions();

    String RANK_COLUMNS_AND_POPULATION = """
                   c.rank_code AS v,
                   c.title_cn AS label,
                   c.self_compute_points AS selfComputePoints,
                   c.direct_refs AS directRefs,
                   c.team_compute_points AS teamComputePoints,
                   c.required_downline_count AS legCount,
                   c.required_downline_rank AS legRank,
                   c.purchase_l1_rate AS purchaseL1Rate,
                   c.purchase_l2_rate AS purchaseL2Rate,
                   c.monthly_salary_usdt AS monthlySalaryUsdt,
                   c.unilevel_depth AS unilevelDepth,
                   c.peer_bonus_rate AS peerBonusRate,
                   c.leadership_votes AS votes,
                   c.status AS visible,
                   COALESCE(c.physical_reward, '') AS physicalReward,
                   COUNT(p.user_id) AS pop
              FROM nx_v_rank_config c
              LEFT JOIN (
                    SELECT u.id AS user_id,
                           CASE
                               WHEN m.v_rank IS NULL OR m.v_rank REGEXP '^[[:space:]]*$' THEN 'V0'
                               ELSE TRIM(UPPER(m.v_rank))
                           END AS rank_code
                      FROM nx_user u
                      /* Historical duplicate tolerance: use the same earliest active self row as currentMemberVRank. */
                      LEFT JOIN nx_team_member m
                        ON m.id = (
                            SELECT MIN(self_row.id)
                              FROM nx_team_member self_row
                             WHERE self_row.user_id = u.id
                               AND self_row.member_user_id = u.id
                               AND self_row.is_deleted = 0
                        )
                       AND m.is_deleted = 0
                     WHERE u.is_deleted = 0
              ) p ON p.rank_code = UPPER(c.rank_code)
             WHERE c.is_deleted = 0
               AND c.status = 1
             GROUP BY c.id, c.rank_code, c.title_cn, c.self_compute_points, c.direct_refs,
                      c.team_compute_points, c.required_downline_count, c.required_downline_rank,
                      c.unilevel_depth, c.peer_bonus_rate, c.leadership_votes, c.purchase_l1_rate, c.purchase_l2_rate,
                      c.status, c.physical_reward, c.sort_order, c.monthly_salary_usdt
             ORDER BY c.sort_order ASC, c.id ASC
            """;

    @Select("SELECT " + RANK_COLUMNS_AND_POPULATION)
    List<Map<String, Object>> vRankRows();

    String ADMIN_RANK_ROWS = """
            SELECT c.id AS rankId, c.sort_order AS rankOrder,
                   CAST(REPLACE(c.rank_code, 'V', '') AS SIGNED) AS leadershipRank,
            """ + RANK_COLUMNS_AND_POPULATION;

    // Count members before joining rewards. The old rewards query orders equal sort_order by reward_id (alias id).
    @Select("""
            SELECT r.*, a.reward_id AS id, a.reward_type AS type, a.amount, a.voucher_id AS voucherId,
                   a.sku_id AS skuId, a.custom_label AS custom, a.sort_order AS sortOrder
              FROM (
            """ + ADMIN_RANK_ROWS + """
              ) r
              LEFT JOIN nx_v_rank_reward_rule a
                ON a.rank_code = r.v AND a.is_deleted = 0 AND a.status = 1
             ORDER BY r.rankOrder, r.rankId, a.sort_order, a.reward_id
            """)
    List<Map<String, Object>> rankOverview();

    @Select("""
            SELECT rank_code AS v,
                   self_compute_points AS selfBuy,
                   direct_refs AS directRefs,
                   team_compute_points AS teamGv,
                   required_downline_count AS legCount,
                   required_downline_rank AS legRank,
                   purchase_l1_rate AS purchaseL1Rate, purchase_l2_rate AS purchaseL2Rate,
                   monthly_salary_usdt AS monthlySalaryUsdt
              FROM nx_v_rank_config
             WHERE rank_code = #{rank} AND is_deleted = 0 AND status = 1
             FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Map<String, Object> lockVRankPolicy(@Param("rank") String rank);

    @Update("UPDATE nx_v_rank_config SET purchase_l1_rate=#{value} WHERE rank_code=#{rank} AND is_deleted=0")
    int updatePurchaseL1Rate(@Param("rank") String rank, @Param("value") Object value);

    @Update("UPDATE nx_v_rank_config SET purchase_l2_rate=#{value} WHERE rank_code=#{rank} AND is_deleted=0")
    int updatePurchaseL2Rate(@Param("rank") String rank, @Param("value") Object value);

    @Update("UPDATE nx_v_rank_config SET monthly_salary_usdt=#{value} WHERE rank_code=#{rank} AND is_deleted=0")
    int updateMonthlySalary(@Param("rank") String rank, @Param("value") Object value);

    @Insert("""
            INSERT INTO nx_v_rank_salary_rate(rank_code,effective_at,amount_usdt)
            VALUES(#{rank},NOW(6),#{value})
            """)
    int insertMonthlySalaryRate(@Param("rank") String rank, @Param("value") Object value);

    @Select("SELECT monthly_salary_usdt FROM nx_v_rank_config WHERE rank_code=#{rank} AND is_deleted=0 FOR SHARE")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    java.math.BigDecimal lockMonthlySalaryForArrival(@Param("rank") String rank);

    @Select("""
            SELECT rank_code AS rankCode, purchase_l1_rate AS purchaseL1Rate, purchase_l2_rate AS purchaseL2Rate
              FROM nx_v_rank_config WHERE is_deleted=0 AND status=1 ORDER BY rank_code
            """)
    List<Map<String, Object>> purchaseRankRates();

    @Update("""
            UPDATE nx_v_rank_config
               SET self_compute_points = #{value},
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND is_deleted = 0
            """)
    int updateVRankSelfBuy(@Param("rank") String rank, @Param("value") Object value);

    @Update("""
            UPDATE nx_v_rank_config
               SET direct_refs = #{value},
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND is_deleted = 0
            """)
    int updateVRankDirectRefs(@Param("rank") String rank, @Param("value") Object value);

    @Update("""
            UPDATE nx_v_rank_config
               SET team_compute_points = #{value},
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND is_deleted = 0
            """)
    int updateVRankTeamGv(@Param("rank") String rank, @Param("value") Object value);

    @Update("""
            UPDATE nx_v_rank_config
               SET required_downline_count = #{value},
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND is_deleted = 0
            """)
    int updateVRankLegCount(@Param("rank") String rank, @Param("value") Object value);

    @Update("""
            UPDATE nx_v_rank_config
               SET required_downline_rank = #{value},
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND is_deleted = 0
            """)
    int updateVRankLegRank(@Param("rank") String rank, @Param("value") String value);

    String F2_MEMBER_METRIC = """
                    SELECT 'l1TriggerRate' AS id,
                           'L1 成员占比' AS label,
                           CONCAT(ROUND(SUM(CASE WHEN level = 1 THEN 1 ELSE 0 END) * 100 / COUNT(1), 1), '%') AS value,
                           CONCAT(SUM(CASE WHEN level = 1 THEN 1 ELSE 0 END), ' / ', COUNT(1), ' 团队成员') AS sub,
                           '' AS tone,
                           COUNT(1) AS sampleCount
                      FROM nx_team_member
                     WHERE is_deleted = 0
            """;

    @Select("""
            SELECT metric.id, metric.label, metric.value, metric.sub, metric.tone
              FROM (
            """ + F2_MEMBER_METRIC + """
                    UNION ALL
                    SELECT 'weeklyUsdtRoyalty' AS id,
                           '本周 USDT 奖励' AS label,
                           CONCAT('$', ROUND(SUM(amount_usdt), 2)) AS value,
                           CONCAT(COUNT(1), ' 笔奖励记录') AS sub,
                           'ok' AS tone,
                           COUNT(1) AS sampleCount
                      FROM nx_commission_event
                     WHERE is_deleted = 0
                       AND UPPER(currency) = 'USDT'
                       AND created_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
                    UNION ALL
                    SELECT 'weeklyNexPayout' AS id,
                           '本周 UVT 派发' AS label,
                           ROUND(SUM(amount_nex), 2) AS value,
                           CONCAT(COUNT(1), ' 笔 UVT 奖励记录') AS sub,
                           'cyan' AS tone,
                           COUNT(1) AS sampleCount
                      FROM nx_commission_event
                     WHERE is_deleted = 0
                       AND UPPER(currency) = 'UVT'
                       AND created_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
                   ) metric
             WHERE metric.sampleCount > 0
            """)
    List<Map<String, Object>> f2Metrics();
    String F2_PAYOUT_STATISTICS = """
            SELECT UPPER(currency) AS currency,
                   COUNT(1) AS allStatusEventCount,
                   SUM(CASE WHEN UPPER(currency)='USDT' THEN amount_usdt ELSE amount_nex END) AS allStatusAmountRaw,
                   SUM(CASE WHEN UPPER(status) IN ('PAID','SETTLED') THEN 1 ELSE 0 END) AS paidOrSettledEventCount,
                   SUM(CASE WHEN UPPER(status) IN ('PAID','SETTLED')
                            THEN CASE WHEN UPPER(currency)='USDT' THEN amount_usdt ELSE amount_nex END
                            ELSE 0 END) AS paidOrSettledAmountRaw,
                   SUM(CASE WHEN UPPER(status) = 'PAID' THEN 1 ELSE 0 END) AS paidEventCount,
                   SUM(CASE WHEN UPPER(status) = 'PAID'
                            THEN CASE WHEN UPPER(currency)='USDT' THEN amount_usdt ELSE amount_nex END
                            ELSE 0 END) AS paidAmountRaw
              FROM nx_commission_event
             WHERE is_deleted = 0
               AND UPPER(currency) IN ('USDT','UVT')
               AND created_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
             GROUP BY UPPER(currency)
             ORDER BY currency
            """;

    @Select(F2_PAYOUT_STATISTICS)
    List<Map<String, Object>> f2PayoutStatistics();

    // The two weekly cards and the detailed counts refer to the same seven-day event set.
    @Select("WITH payouts AS (" + F2_PAYOUT_STATISTICS + """
            )
            SELECT m.id, m.label, m.value, m.sub, m.tone, p.*
              FROM (
                    SELECT members.*, NULL AS currency FROM (
            """ + F2_MEMBER_METRIC + """
                    ) members
                    UNION ALL
                    SELECT 'weeklyUsdtRoyalty', '本周 USDT 奖励', CONCAT('$', ROUND(allStatusAmountRaw, 2)),
                           CONCAT(allStatusEventCount, ' 笔奖励记录'), 'ok', allStatusEventCount, currency
                      FROM payouts WHERE currency = 'USDT'
                    UNION ALL
                    SELECT 'weeklyNexPayout', '本周 UVT 派发', ROUND(allStatusAmountRaw, 2),
                           CONCAT(allStatusEventCount, ' 笔 UVT 奖励记录'), 'cyan', allStatusEventCount, currency
                      FROM payouts WHERE currency = 'UVT'
                   ) m
              LEFT JOIN payouts p ON p.currency = m.currency
             WHERE m.sampleCount > 0
             ORDER BY m.currency
            """)
    List<Map<String, Object>> rateOverview();

    String UNILEVEL_RATES_SQL = """
            SELECT CONCAT('L', layer_no) AS level,
                   ROUND(usdt_rate * 100, 6) AS usdtPct,
                   nex_per_usd AS nexReward,
                   CASE WHEN layer_no = 1 THEN '好友 DIRECT' ELSE '团队 EXTENDED' END AS label,
                   CASE WHEN layer_no = 1 THEN TRUE ELSE FALSE END AS direct,
                   'nx_commission_rule' AS source
              FROM nx_commission_rule
             WHERE is_deleted = 0
               AND status = 1
               AND LOWER(commission_type) = 'unilevel'
               AND layer_no IS NOT NULL
             ORDER BY layer_no ASC, id ASC
            """;

    @Select(UNILEVEL_RATES_SQL)
    List<Map<String, Object>> unilevelRates();
    @Select(UNILEVEL_RATES_SQL + " FOR UPDATE")
    List<Map<String,Object>> unilevelRatesForUpdate();

    /** Serializes all F2 settlement attempts for one buyer before idempotency checks. */
    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    Long lockUnilevelSettlementBuyer(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_commission_rule
               SET usdt_rate = #{value},
                   updated_at = NOW()
             WHERE is_deleted = 0
               AND LOWER(commission_type) = 'unilevel'
               AND layer_no = #{layerNo}
            """)
    int updateUnilevelUsdtRate(@Param("layerNo") int layerNo, @Param("value") Object value);

    @Update("""
            UPDATE nx_commission_rule
               SET nex_per_usd = #{value},
                   updated_at = NOW()
             WHERE is_deleted = 0
               AND LOWER(commission_type) = 'unilevel'
               AND layer_no = #{layerNo}
            """)
    int updateUnilevelNexPerUsd(@Param("layerNo") int layerNo, @Param("value") Object value);

    @Select("SELECT id FROM nx_commission_rule WHERE LOWER(commission_type) = 'unilevel'")
    List<Long> allUnilevelRuleIds();

    @Select("SELECT id FROM nx_commission_rule WHERE LOWER(commission_type) = 'unilevel' FOR UPDATE")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Long> lockAllUnilevelRuleIds();

    @Insert("""
            INSERT INTO nx_commission_rule(commission_type,layer_no,usdt_rate,nex_per_usd,status,is_deleted)
            VALUES('unilevel',#{layerNo},#{usdtRate},#{nexPerUsd},1,0)
            """)
    int insertUnilevelRule(@Param("layerNo") int layerNo,
            @Param("usdtRate") BigDecimal usdtRate,
            @Param("nexPerUsd") BigDecimal nexPerUsd);

    /**
     * F2: userId 的 L1-L7 上级链(递归 CTE 上溯 member_user_id→user_id,限深 maxDepth)。
     * 返回每行 {userId(上级 id), layer(1..maxDepth), vRank(上级自循环行 v_rank,null 视为 V0)},
     * 按 layer 升序。供 UnilevelCommissionService 按 layer 费率派发 network 佣金 + depthGate 阶位校验。
     * vRank 子查询取 nx_team_member 自循环行(user_id=member_user_id=该上级)的 v_rank。
     */
    @Select("""
            WITH RECURSIVE upline AS (
                SELECT user_id AS userId, 1 AS layer
                  FROM nx_team_member
                 WHERE member_user_id = #{userId}
                   AND level = 1
                   AND is_deleted = 0
                UNION ALL
                SELECT u.user_id, up.layer + 1
                  FROM upline up
                  JOIN nx_team_member u
                    ON u.member_user_id = up.userId
                   AND u.level = 1
                   AND u.is_deleted = 0
                 WHERE up.layer < #{maxDepth}
            )
            SELECT userId,
                   layer,
                   (SELECT tm.v_rank FROM nx_team_member tm
                     WHERE tm.user_id = upline.userId
                       AND tm.member_user_id = upline.userId
                       AND tm.is_deleted = 0) AS vRank
              FROM upline ORDER BY layer ASC
            """)
    List<Map<String, Object>> listUplineChain(@Param("userId") Long userId, @Param("maxDepth") int maxDepth);

    @Select("""
            SELECT c.rank_code AS name,
                   CONCAT('Team compute points >= ', c.team_compute_points) AS requirement,
                   CONCAT(ROUND(c.peer_bonus_rate * 100, 2), '%') AS rate,
                   CASE
                     WHEN totals.total_count = 0 THEN '0%'
                     ELSE CONCAT(ROUND(COUNT(m.id) * 100 / totals.total_count, 1), '%')
                   END AS distribution,
                   CONCAT('t-', c.sort_order) AS className
              FROM nx_v_rank_config c
              LEFT JOIN nx_team_member m
                ON m.v_rank = c.rank_code
               AND m.is_deleted = 0
              CROSS JOIN (
                    SELECT COUNT(1) AS total_count
                      FROM nx_team_member
                     WHERE is_deleted = 0
              ) totals
             WHERE c.is_deleted = 0
               AND c.status = 1
             GROUP BY c.id, c.rank_code, c.team_compute_points, c.peer_bonus_rate, c.sort_order, totals.total_count
             ORDER BY c.sort_order ASC, c.id ASC
            """)
    List<Map<String, Object>> rateTiers();

    @Select("""
            SELECT reward_id AS id,
                   reward_type AS type,
                   amount,
                   voucher_id AS voucherId,
                   sku_id AS skuId,
                   custom_label AS custom,
                   sort_order AS sortOrder,
                   'nx_v_rank_reward_rule' AS source
              FROM nx_v_rank_reward_rule
             WHERE is_deleted = 0
               AND status = 1
               AND rank_code = #{rank}
             ORDER BY sort_order ASC, id ASC
            """)
    List<Map<String, Object>> vRankRewards(@Param("rank") String rank);

    @Select("""
            SELECT reward_id AS id,
                   reward_type AS type,
                   amount,
                   voucher_id AS voucherId,
                   sku_id AS skuId,
                   custom_label AS custom,
                   sort_order AS sortOrder
              FROM nx_v_rank_reward_rule
             WHERE is_deleted = 0 AND status = 1 AND rank_code = #{rank}
             ORDER BY sort_order ASC, id ASC
             FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Map<String, Object>> vRankRewardsForUpdate(@Param("rank") String rank);

    @Insert("""
            INSERT INTO nx_v_rank_reward_rule
              (reward_id, rank_code, reward_type, amount, voucher_id, sku_id, custom_label, sort_order, status)
            VALUES
              (#{rewardId}, #{rank}, #{type}, #{amount}, #{voucherId}, #{skuId}, #{custom}, 0, 1)
            ON DUPLICATE KEY UPDATE
              rank_code = VALUES(rank_code),
              reward_type = VALUES(reward_type),
              amount = VALUES(amount),
              voucher_id = VALUES(voucher_id),
              sku_id = VALUES(sku_id),
              custom_label = VALUES(custom_label),
              status = VALUES(status),
              is_deleted = 0,
              updated_at = NOW()
            """)
    int insertVRankReward(@Param("rank") String rank,
                          @Param("rewardId") String rewardId,
                          @Param("type") String type,
                          @Param("amount") Object amount,
                          @Param("voucherId") String voucherId,
                          @Param("skuId") String skuId,
                          @Param("custom") String custom);

    @Update("""
            UPDATE nx_v_rank_reward_rule
               SET reward_type = #{type},
                   amount = #{amount},
                   voucher_id = #{voucherId},
                   sku_id = #{skuId},
                   custom_label = #{custom},
                   status = 1,
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND reward_id = #{rewardId}
               AND is_deleted = 0
            """)
    int updateVRankReward(@Param("rank") String rank,
                          @Param("rewardId") String rewardId,
                          @Param("type") String type,
                          @Param("amount") Object amount,
                          @Param("voucherId") String voucherId,
                          @Param("skuId") String skuId,
                          @Param("custom") String custom);

    @Update("""
            UPDATE nx_v_rank_reward_rule
               SET status = 0,
                   is_deleted = 1,
                   updated_at = NOW()
             WHERE rank_code = #{rank}
               AND reward_id = #{rewardId}
               AND is_deleted = 0
            """)
    int deleteVRankReward(@Param("rank") String rank, @Param("rewardId") String rewardId);

    String LEADERSHIP_CURRENT_WEEK = "YEARWEEK(" + VietnamBusinessPeriodSql.NOW + ", 1)";
    String LEADERSHIP_WEEK_REMARK = " CONCAT('F4 leadership pool | week=', ";

    String COMPLETED_EMPTY_LEADERSHIP_WEEK = """
            SELECT 1
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND resource_type = 'LEADERSHIP_POOL_SETTLEMENT'
               AND action = 'F4_LEADERSHIP_POOL_SETTLED'
               AND result = 'SUCCESS'
               AND JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.settledUsers')) = '0'
               AND JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.totalVotes')) REGEXP '^0([.]0+)?$'
               AND resource_id = CAST(
            """;

    String LEADERSHIP_WEEKLY_GMV = """
            SELECT (
                     SELECT COALESCE(SUM(o.subtotal_usdt), 0)
                       FROM nx_order o
                      WHERE o.payment_status IN ('PAID', 'CONFIRMED', 'SUCCESS')
                        AND o.order_status NOT IN ('REFUNDED', 'CHARGEBACK')
                        AND o.paid_at IS NOT NULL
                        AND YEARWEEK(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_HEAD + "o.paid_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_MID + "o.paid_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_TAIL + """
                        , 1) = """ + LEADERSHIP_CURRENT_WEEK + """
                        AND o.is_deleted = 0
                   ) AS weeklyGmvUsd
            """;
    String LEADERSHIP_WEEK_EVENTS = """
                       FROM nx_commission_event e
                      WHERE e.is_deleted = 0
                        AND LOWER(e.commission_type) = 'leadership'
                        AND CONCAT(e.remark, ' ') LIKE """ + LEADERSHIP_WEEK_REMARK + LEADERSHIP_CURRENT_WEEK + """
                        , ' %')
            """;
    String LEADERSHIP_EMPTY_WEEK = """
                   EXISTS (""" + COMPLETED_EMPTY_LEADERSHIP_WEEK + LEADERSHIP_CURRENT_WEEK + """
                   AS CHAR)) AS weeklyEmptySettlementConfirmed
            """;
    String LEADERSHIP_MONTHLY_AMOUNT = """
                   (
                     SELECT COALESCE(SUM(e.amount_usdt), 0)
                       FROM nx_commission_event e
                      WHERE e.is_deleted = 0
                        AND LOWER(e.commission_type) = 'leadership'
                        AND e.created_at >= """ + VietnamBusinessPeriodSql.MONTH_START + """
                   ) AS monthLeadershipUsd
            """;
    @Select(LEADERSHIP_WEEKLY_GMV + ", " + LEADERSHIP_MONTHLY_AMOUNT)
    Map<String, Object> rankLeadershipTotals();

    String LEADERSHIP_POOL_SUMMARY = LEADERSHIP_WEEKLY_GMV
            + ", (SELECT COALESCE(SUM(e.amount_usdt), 0) " + LEADERSHIP_WEEK_EVENTS + ") AS weeklyInjectedUsd"
            + ", (SELECT COUNT(*) " + LEADERSHIP_WEEK_EVENTS + ") AS weeklySettledCount, "
            + LEADERSHIP_EMPTY_WEEK + ", " + LEADERSHIP_MONTHLY_AMOUNT + """
                   ,
                   COUNT(DISTINCT CASE
                     WHEN m.user_id = m.member_user_id
                      AND m.v_rank REGEXP '^V[1-8]$'
                     THEN m.member_user_id END) AS participantCount
              FROM nx_team_member m
             WHERE m.is_deleted = 0
            """;
    @Select(LEADERSHIP_POOL_SUMMARY)
    Map<String, Object> leadershipPoolSummary();

    @Select("""
            SELECT CAST(REPLACE(c.rank_code, 'V', '') AS SIGNED) AS v,
                   c.leadership_votes AS votes,
                   COUNT(p.user_id) AS pop
              FROM nx_v_rank_config c
              LEFT JOIN (
                    SELECT u.id AS user_id,
                           CASE
                               WHEN m.v_rank IS NULL OR m.v_rank REGEXP '^[[:space:]]*$' THEN 'V0'
                               ELSE TRIM(UPPER(m.v_rank))
                           END AS rank_code
                      FROM nx_user u
                      /* Historical duplicate tolerance: use the same earliest active self row as currentMemberVRank. */
                      LEFT JOIN nx_team_member m
                        ON m.id = (
                            SELECT MIN(self_row.id)
                              FROM nx_team_member self_row
                             WHERE self_row.user_id = u.id
                               AND self_row.member_user_id = u.id
                               AND self_row.is_deleted = 0
                        )
                       AND m.is_deleted = 0
                     WHERE u.is_deleted = 0
              ) p ON p.rank_code = UPPER(c.rank_code)
             WHERE c.is_deleted = 0
               AND c.status = 1
               AND c.leadership_votes > 0
             GROUP BY c.id, c.rank_code, c.leadership_votes, c.sort_order
             ORDER BY c.sort_order ASC, c.id ASC
            """)
    List<Map<String, Object>> leadershipRanks();

    String QUOTA_TIERS = """
            SELECT t.id,
                   t.quota_code AS quotaCode,
                   t.product_no AS productNo,
                   COALESCE(t.display_name, t.quota_code) AS name,
                   COALESCE(t.note, '') AS note,
                   t.status,
                   t.sort_order AS sortOrder,
                   t.direct_refs AS directRefs,
                   t.month_compute_points AS monthComputePoints,
                   t.unlock_mode AS unlockMode,
                   COALESCE(SUM(CASE WHEN u.is_deleted = 0 AND UPPER(u.status) = 'ACTIVE' THEN u.quantity ELSE 0 END), 0) AS current,
                   COALESCE(SUM(CASE WHEN u.is_deleted=0 AND UPPER(u.status)='ACTIVE' AND u.usage_type='SOLD'
                                     THEN u.quantity ELSE 0 END),0) AS soldThisMonth,
                   COALESCE(SUM(CASE WHEN u.is_deleted=0 AND UPPER(u.status)='ACTIVE' AND u.usage_type='RESERVED'
                                      AND u.purchase_intent_no IS NOT NULL THEN u.quantity ELSE 0 END),0) AS pendingThisMonth,
                   t.monthly_quota AS cap,
                   CASE
                     WHEN t.monthly_quota <= 0 THEN FALSE
                     WHEN COALESCE(SUM(CASE WHEN u.is_deleted = 0 AND UPPER(u.status) = 'ACTIVE' THEN u.quantity ELSE 0 END), 0) * 100 / t.monthly_quota >= 85 THEN TRUE
                     ELSE FALSE
                   END AS tight
              FROM nx_team_hardware_quota_tier t
              LEFT JOIN nx_team_hardware_quota_usage u
                ON u.quota_tier_id = t.id
               AND u.occurred_at >= """ + HardwareQuotaPeriod.SQL_MONTH_START_UTC + """
               AND u.occurred_at < """ + HardwareQuotaPeriod.SQL_NEXT_MONTH_START_UTC + """
             WHERE t.is_deleted = 0
             GROUP BY t.id, t.display_name, t.quota_code, t.product_no, t.note, t.status, t.direct_refs,
                      t.month_compute_points, t.unlock_mode, t.monthly_quota, t.sort_order
             ORDER BY t.sort_order ASC, t.id ASC
            """;

    @Select(QUOTA_TIERS)
    List<Map<String, Object>> quotaRows();

    record QuotaProduct(String productNo, String unlockPhaseId, boolean sellable,
                        String tier, String productType, String gpu, Integer vramGb, String power) { }

    @Select("""
            <script>
            SELECT p.product_no AS productNo, p.unlock_phase AS unlockPhaseId,
                   (p.is_deleted = 0 AND p.store_visible = 1
                       AND UPPER(p.status) IN ('ACTIVE', 'ON_SALE') AND p.price_usdt > 0
                       AND (p.inventory_mode = 'FINITE' AND p.stock >= 1
                            OR p.inventory_mode = 'UNLIMITED' AND UPPER(p.product_type) = 'SHARE')
                       AND
            """ + StorefrontProductPublishGate.PUBLISHABLE_SQL + """
                   ) AS sellable,
                   p.tier, p.product_type AS productType, p.gpu_model AS gpu, p.vram_total_gb AS vramGb,
                   s.power_text AS power
              FROM nx_product p
              LEFT JOIN nx_admin_device_sku s ON s.sku_id = p.product_no AND s.is_deleted = 0
             WHERE p.product_no = #{productNo}
             <if test="lock">FOR UPDATE</if>
            </script>
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    QuotaProduct hardwareQuotaProduct(@Param("productNo") String productNo, @Param("lock") boolean lock);

    @Select("""
            <script>
            SELECT id FROM nx_team_hardware_quota_tier
             WHERE product_no = #{productNo} AND is_deleted = 0
             LIMIT 1 <if test="lock">FOR UPDATE</if>
            </script>
            """)
    Long hardwareQuotaTierForProduct(@Param("productNo") String productNo, @Param("lock") boolean lock);

    @Select("SELECT id FROM nx_team_hardware_quota_tier WHERE quota_code = #{quotaCode}")
    Long hardwareQuotaTierForCode(@Param("quotaCode") String quotaCode);

    @Insert("""
            INSERT INTO nx_team_hardware_quota_tier
                (quota_code, product_no, display_name, note, direct_refs, month_compute_points,
                 monthly_quota, unlock_mode, status, sort_order)
            VALUES
                (#{quotaCode}, #{productNo}, #{displayName}, #{note}, #{directRefs}, #{monthComputePoints},
                 #{monthlyQuota}, #{unlockMode}, #{status}, #{sortOrder})
            """)
    void insertHardwareQuotaTier(Map<String, Object> values);

    String QUOTA_USAGE_COLUMNS = """
                   u.id,
                   COALESCE(u.quota_code, t.quota_code) AS quotaCode,
                   COALESCE(u.product_no, t.product_no) AS productNo,
                   u.user_id AS userId,
                   u.order_no AS orderNo,
                   u.quantity,
                   UPPER(u.status) AS status,
                   DATE_FORMAT(u.occurred_at, '%Y-%m-%d %H:%i:%s') AS occurredAt
              FROM nx_team_hardware_quota_usage u
              JOIN nx_team_hardware_quota_tier t ON t.id = u.quota_tier_id
             WHERE u.is_deleted = 0
               AND UPPER(u.status) = 'ACTIVE'
               AND (u.purchase_intent_no IS NULL OR u.usage_type<>'RESERVED')
               AND u.occurred_at >= """ + HardwareQuotaPeriod.SQL_MONTH_START_UTC + """
               AND u.occurred_at < """ + HardwareQuotaPeriod.SQL_NEXT_MONTH_START_UTC + """
             ORDER BY u.occurred_at DESC, u.id DESC
             LIMIT #{limit}
            """;
    @Select("SELECT " + QUOTA_USAGE_COLUMNS)
    List<Map<String, Object>> quotaUsages(@Param("limit") int limit);

    // Two independent lists. A usage must not multiply the tier totals or disappear with a deleted tier.
    @Select("WITH tiers AS (" + QUOTA_TIERS + "), usages AS (SELECT u.occurred_at AS usageTime, "
            + QUOTA_USAGE_COLUMNS + """
            ), entries AS (
                SELECT id AS tierId, NULL AS usageId FROM tiers
                UNION ALL
                SELECT NULL, id FROM usages
            )
            SELECT t.*, u.id AS usageId, u.quotaCode AS usageQuotaCode, u.productNo AS usageProductNo,
                   u.userId, u.orderNo, u.quantity, u.status AS usageStatus, u.occurredAt
              FROM entries e
              LEFT JOIN tiers t ON t.id = e.tierId
              LEFT JOIN usages u ON u.id = e.usageId
             ORDER BY t.sortOrder, t.id, u.usageTime DESC, u.id DESC
            """)
    List<Map<String, Object>> quotaOverview(@Param("limit") int limit);

    @Update("""
            UPDATE nx_team_hardware_quota_tier
               SET monthly_quota = #{monthlyQuota}, updated_at = NOW()
             WHERE quota_code = #{quotaCode}
               AND monthly_quota = #{expectedMonthlyQuota}
               AND is_deleted = 0
               AND (#{monthlyQuota} <= monthly_quota OR #{monthlyQuota} >= (
                    SELECT COALESCE(SUM(u.quantity), 0)
                      FROM nx_team_hardware_quota_usage u
                     WHERE u.quota_tier_id = nx_team_hardware_quota_tier.id
                       AND u.is_deleted = 0
                       AND UPPER(u.status) = 'ACTIVE'
                        AND u.occurred_at >= """ + HardwareQuotaPeriod.SQL_MONTH_START_UTC + """
                        AND u.occurred_at < """ + HardwareQuotaPeriod.SQL_NEXT_MONTH_START_UTC + """
               ))
            """)
    int updateHardwareQuotaTierCas(@Param("quotaCode") String quotaCode,
                                   @Param("expectedMonthlyQuota") int expectedMonthlyQuota,
                                   @Param("monthlyQuota") int monthlyQuota);

    @Update("""
            UPDATE nx_team_hardware_quota_usage
               SET status = 'RECYCLED', usage_type = 'RECYCLED', remark = #{reason}, updated_at = NOW()
             WHERE id = #{usageId}
               AND is_deleted = 0
               AND UPPER(status) = 'ACTIVE'
               AND (purchase_intent_no IS NULL OR usage_type<>'RESERVED')
            """)
    int recycleHardwareQuotaUsage(@Param("usageId") Long usageId,
                                  @Param("reason") String reason);

    String AMBASSADOR_BANDS = """
            SELECT UPPER(status) AS name,
                   COUNT(1) AS count
              FROM nx_team_ambassador_application
             WHERE is_deleted = 0
             GROUP BY UPPER(status)
             ORDER BY COUNT(1) DESC, UPPER(status) ASC
            """;
    @Select(AMBASSADOR_BANDS)
    List<Map<String, Object>> ambassadorBands();

    String AMBASSADOR_SUMMARY = """
            SELECT COUNT(CASE WHEN UPPER(status) = 'PENDING' THEN 1 END) AS pendingCount,
                   COALESCE(SUM(CASE WHEN UPPER(status) = 'APPROVED' THEN requested_budget_usdt ELSE 0 END), 0) AS approvedBudgetUsd,
                   COALESCE(SUM(requested_budget_usdt), 0) AS requestedBudgetUsd,
                   COALESCE(MAX(kol_budget_pct), 0) AS kolBudgetPct,
                   MIN(CASE WHEN UPPER(status) = 'PENDING' THEN event_date END) AS nextQuotaReviewDate,
                   CASE
                     WHEN COUNT(CASE WHEN UPPER(status) = 'PENDING' THEN 1 END) > 0 THEN 'pending'
                     WHEN COUNT(CASE WHEN UPPER(status) = 'APPROVED' THEN 1 END) > 0 THEN 'approved'
                     WHEN COUNT(1) > 0 THEN 'closed'
                     ELSE ''
                   END AS status
              FROM nx_team_ambassador_application
             WHERE is_deleted = 0
            """;
    @Select(AMBASSADOR_SUMMARY)
    Map<String, Object> ambassadorSummary();

    String AMBASSADOR_APPLICATION_COLUMNS = """
                   id,
                   user_id AS userId,
                   applicant_name AS applicantName,
                   region,
                   city,
                   current_rank AS currentRank,
                   requested_budget_usdt AS requestedBudgetUsd,
                   kol_budget_pct AS kolBudgetPct,
                   UPPER(status) AS status,
                   DATE_FORMAT(event_date, '%Y-%m-%d') AS eventDate,
                   DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS createdAt
              FROM nx_team_ambassador_application
             WHERE is_deleted = 0
             ORDER BY CASE WHEN UPPER(status) = 'PENDING' THEN 0 ELSE 1 END, created_at DESC, id DESC
             LIMIT #{limit}
            """;
    @Select("SELECT " + AMBASSADOR_APPLICATION_COLUMNS)
    List<Map<String, Object>> ambassadorApplications(@Param("limit") int limit);

    // All-time totals and bands are independent of the bounded application page.
    @Select("WITH bands AS (" + AMBASSADOR_BANDS + "), totals AS (" + AMBASSADOR_SUMMARY
            + "), applications AS (SELECT created_at AS applicationTime, " + AMBASSADOR_APPLICATION_COLUMNS + """
            ), entries AS (
                SELECT name, count, NULL AS applicationId FROM bands
                UNION ALL
                SELECT NULL, NULL, id FROM applications
            )
            SELECT s.pendingCount, s.approvedBudgetUsd, s.requestedBudgetUsd AS totalBudgetUsd,
                   s.kolBudgetPct AS maxKolBudgetPct, s.nextQuotaReviewDate, s.status AS summaryStatus,
                   e.name, e.count, a.*
              FROM totals s
              LEFT JOIN entries e ON TRUE
              LEFT JOIN applications a ON a.id = e.applicationId
             ORDER BY e.count DESC, e.name, CASE WHEN a.status = 'PENDING' THEN 0 ELSE 1 END,
                      a.applicationTime DESC, a.id DESC
            """)
    List<Map<String, Object>> ambassadorOverview(@Param("limit") int limit);

    @Select("""
            SELECT policy_version policyVersion,revision,default_budget_usdt defaultBudgetUsdt,
                   buckets_json bucketsJson,updated_by updatedBy,updated_at updatedAt
              FROM nx_team_ambassador_policy
             WHERE policy_key='default' AND active=1 AND is_deleted=0
             LIMIT 1
            """)
    Map<String, Object> ambassadorPolicy();

    @Update("""
            UPDATE nx_team_ambassador_policy
               SET policy_version=#{policyVersion},default_budget_usdt=#{defaultBudgetUsdt},
                   buckets_json=#{bucketsJson},revision=revision+1,updated_by=#{operator},updated_at=NOW()
             WHERE policy_key='default' AND active=1 AND is_deleted=0 AND revision=#{expectedRevision}
            """)
    int updateAmbassadorPolicyCas(
            @Param("expectedRevision") long expectedRevision,
            @Param("policyVersion") String policyVersion,
            @Param("defaultBudgetUsdt") BigDecimal defaultBudgetUsdt,
            @Param("bucketsJson") String bucketsJson,
            @Param("operator") String operator);

    @Insert("""
            INSERT INTO nx_team_ambassador_budget_grant
              (application_id, user_id, budget_type, amount_usdt, status, operator)
            SELECT a.id, a.user_id,
                   CASE a.application_reason WHEN 'venue' THEN 'EVENT' WHEN 'kol' THEN 'KOL'
                     WHEN 'print' THEN 'PROMOTION' WHEN 'dev' THEN 'DEV' END,
                   a.requested_budget_usdt,
                   'ACTIVE', #{operator}
              FROM nx_team_ambassador_application a
             WHERE a.id = #{applicationId}
               AND a.is_deleted = 0
               AND UPPER(a.status) = 'APPROVED'
               AND a.application_reason IN ('venue','kol','print','dev')
               AND a.requested_budget_usdt > 0
            """)
    int insertAmbassadorBudgetGrants(@Param("applicationId") Long applicationId,
                                     @Param("operator") String operator);

    @Select("""
            SELECT COALESCE(
                (SELECT s.signal_no FROM nx_risk_signal s
                   JOIN nx_admin_risk_arbitrage_row r
                     ON r.row_id = SUBSTRING(SUBSTRING_INDEX(s.evidence, ';', 1), 5)
                    AND r.is_deleted = 0
                    AND r.view_key = 'board'
                  WHERE s.user_id = #{memberUserId}
                    AND s.is_deleted = 0
                    AND s.signal_no LIKE 'K2-%'
                    AND s.signal_type = 'risk.leaderboard_velocity_flagged'
                    AND SUBSTRING_INDEX(s.evidence, ';', 2) = CONCAT('row=', r.row_id, ';view=board')
                    AND r.cell1 = CONCAT('U', LPAD(#{memberUserId},
                        GREATEST(8, CHAR_LENGTH(CAST(#{memberUserId} AS CHAR))), '0'))
                    AND s.created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                    AND s.created_at < """ + VietnamBusinessPeriodSql.NEXT_WEEK_START + """
                  ORDER BY s.created_at DESC, s.id DESC LIMIT 1),
                (SELECT c.cluster_id FROM nx_admin_risk_multi_account_cluster c
                  WHERE c.is_deleted = 0
                    AND (c.status IN ('flagged', 'frozen') OR (c.status = 'detected' AND c.threshold_hit = 1))
                    AND JSON_CONTAINS(IF(JSON_VALID(c.nodes_json), c.nodes_json, '[]'),
                        JSON_ARRAY(JSON_OBJECT('userNo', CONCAT('U', LPAD(#{memberUserId},
                            GREATEST(8, CHAR_LENGTH(CAST(#{memberUserId} AS CHAR))), '0')))))
                  ORDER BY c.id DESC LIMIT 1))
            """)
    String leaderboardDisqualificationEvidence(@Param("memberUserId") long memberUserId);

    String LEADERBOARD_PODIUM_SQL = """
            SELECT ranked.rank_no AS `rank`,
                   ranked.member_user_id AS memberUserId,
                   ranked.volume AS volumeUsd,
                   CONCAT('U', LPAD(ranked.member_user_id, GREATEST(8, CHAR_LENGTH(CAST(ranked.member_user_id AS CHAR))), '0')) AS userId,
                   CONCAT('$', ROUND(ranked.volume, 0)) AS gmvLabel,
                   CASE
                     WHEN a.action_type IS NOT NULL THEN COALESCE(a.reason, 'F4 已执行反欺诈处置')
                     WHEN EXISTS (
                       SELECT 1 FROM nx_risk_signal risk_signal
                        WHERE risk_signal.user_id = ranked.member_user_id
                          AND risk_signal.is_deleted = 0
                          AND risk_signal.signal_type = 'risk.leaderboard_velocity_flagged'
                          AND risk_signal.created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                     ) THEN 'K2 刷榜信号 · 待 F4 处置'
                     ELSE '本期 GV'
                   END AS tip,
                   CASE
                     WHEN a.action_type IS NOT NULL THEN CONCAT('r-', ranked.rank_no, ' dq')
                     WHEN EXISTS (
                       SELECT 1 FROM nx_risk_signal risk_signal
                        WHERE risk_signal.user_id = ranked.member_user_id
                          AND risk_signal.is_deleted = 0
                          AND risk_signal.signal_type = 'risk.leaderboard_velocity_flagged'
                          AND risk_signal.created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                     ) THEN CONCAT('r-', ranked.rank_no, ' risk')
                     ELSE CONCAT('r-', ranked.rank_no)
                   END AS className
              FROM (
                    SELECT member_user_id,
                           volume,
                           ROW_NUMBER() OVER (ORDER BY volume DESC, id ASC) AS rank_no
                      FROM nx_team_member
                     WHERE is_deleted = 0
                       AND volume > 0
                       AND volume >= #{minVolumeUsd}
                   ) ranked
              LEFT JOIN nx_team_leaderboard_action a
                ON a.member_user_id = ranked.member_user_id
               AND a.is_deleted = 0
               AND a.period = 'week'
               AND UPPER(a.action_type) IN ('FRAUD', 'DISQUALIFIED', 'RISK')
               AND a.created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
               AND a.created_at < """ + VietnamBusinessPeriodSql.NEXT_WEEK_START + """
             WHERE ranked.rank_no <= #{limit}
             ORDER BY ranked.rank_no ASC
            """;

    @Select(LEADERBOARD_PODIUM_SQL)
    List<Map<String, Object>> leaderboardPodium(@Param("minVolumeUsd") BigDecimal minVolumeUsd,
                                                @Param("limit") int limit);

    String LEADERBOARD_FRAUD_HITS = """
                   (
                     SELECT COUNT(DISTINCT flags.member_user_id)
                       FROM (
                             SELECT member_user_id
                               FROM nx_team_leaderboard_action
                              WHERE is_deleted = 0
                                AND period = 'week'
                                AND UPPER(action_type) IN ('FRAUD', 'DISQUALIFIED', 'RISK')
                                AND created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                                AND created_at < """ + VietnamBusinessPeriodSql.NEXT_WEEK_START + """
                             UNION
                             SELECT user_id AS member_user_id
                               FROM nx_risk_signal
                              WHERE is_deleted = 0
                                AND signal_type = 'risk.leaderboard_velocity_flagged'
                                AND created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                            ) flags
                   ) AS fraudHitCount
            """;
    String LEADERBOARD_PERIOD_STATUS = """
                   CASE
                     WHEN (
                       SELECT COUNT(DISTINCT member_user_id)
                         FROM nx_team_leaderboard_action
                        WHERE is_deleted = 0
                          AND period = 'week'
                          AND UPPER(action_type) IN ('FRAUD', 'DISQUALIFIED', 'RISK')
                          AND created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                          AND created_at < """ + VietnamBusinessPeriodSql.NEXT_WEEK_START + """
                     ) > 0 THEN 'disqualified'
                     WHEN (
                       SELECT COUNT(DISTINCT user_id)
                         FROM nx_risk_signal
                        WHERE is_deleted = 0
                          AND signal_type = 'risk.leaderboard_velocity_flagged'
                          AND created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                     ) > 0 THEN 'flagged'
                     WHEN (
                       SELECT COUNT(1)
                         FROM nx_team_member
                        WHERE is_deleted = 0
                     ) > 0 THEN 'active'
                     ELSE ''
                   END AS periodStatus
            """;

    String LEADERBOARD_SUMMARY_SQL = """
            SELECT (
                     SELECT COUNT(DISTINCT member_user_id)
                       FROM nx_team_member
                      WHERE is_deleted = 0
                   ) AS participantCount,
            """ + LEADERBOARD_FRAUD_HITS + """
                   , (
                     SELECT COALESCE(SUM(amount_usdt), 0)
                       FROM nx_commission_event
                      WHERE is_deleted = 0
                        AND LOWER(commission_type) = 'leadership'
                        AND created_at >= """ + VietnamBusinessPeriodSql.MONTH_START + """
                   ) AS poolUsd,
            """ + LEADERBOARD_PERIOD_STATUS;

    @Select(LEADERBOARD_SUMMARY_SQL)
    Map<String, Object> leaderboardSummary();

    // The PC pool derives participants from the eligible ranks, and uses the live or frozen board for prizes.
    String ADMIN_POOL_SUMMARY = LEADERSHIP_WEEKLY_GMV + ", " + LEADERSHIP_MONTHLY_AMOUNT + ", "
            + LEADERSHIP_EMPTY_WEEK + ", " + LEADERBOARD_FRAUD_HITS + ", " + LEADERBOARD_PERIOD_STATUS
            + ", COALESCE(SUM(e.amount_usdt), 0) AS weeklyInjectedUsd, COUNT(*) AS weeklySettledCount "
            + LEADERSHIP_WEEK_EVENTS;

    @Select(ADMIN_POOL_SUMMARY)
    Map<String, Object> adminPoolSummary();

    @Select("SELECT s.*, r.* FROM (" + ADMIN_POOL_SUMMARY + ") s LEFT JOIN (" + ADMIN_RANK_ROWS
            + ") r ON TRUE ORDER BY r.rankOrder, r.rankId")
    List<Map<String, Object>> adminPoolWithRanks();

    @Select("""
            SELECT s.user_id AS ownerUserId,
                   CONCAT('BINARY-',s.user_id,'-',DATE_FORMAT(s.settlement_date,'%Y%m%d')) AS settlementNo,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, CHAR_LENGTH(CAST(s.user_id AS CHAR))), '0')) AS user,
                   DATE_FORMAT(u.created_at,'%Y-%m') AS cohort,
                   CAST(ROUND(s.left_volume, 0) AS SIGNED) AS trackA,
                   s.left_volume AS trackARaw,
                   CAST(ROUND(s.right_volume, 0) AS SIGNED) AS trackB,
                   s.right_volume AS trackBRaw,
                   CAST(ROUND(s.matched_volume, 0) AS SIGNED) AS matchAmount,
                   s.matched_volume AS matchAmountRaw,
                   CAST(ROUND(s.amount_usdt, 0) AS SIGNED) AS todayPaid,
                   s.amount_usdt AS todayPaidRaw,
                   a.settlement_mode AS settlementMode,
                   CASE WHEN a.settlement_mode IS NOT NULL THEN a.settled_raw_amount_usdt END AS platformRawAmountUsdt,
                   CASE WHEN a.settlement_mode IS NOT NULL THEN s.amount_usdt END AS platformSettledAmountUsdt,
                   CASE WHEN a.settlement_mode IS NOT NULL THEN
                     TRUNCATE(100*(a.settled_raw_amount_usdt-s.amount_usdt)/NULLIF(a.settled_raw_amount_usdt,0),6)
                   END AS platformReductionPct,
                   p.cap_amount_usdt AS platformCapUsdt,
                   CASE WHEN p.settlement_date IS NOT NULL THEN (
                     SELECT COALESCE(SUM(z.amount_usdt),0) FROM nx_binary_commission_settlement z
                      WHERE z.settlement_date=p.settlement_date AND z.is_deleted=0 AND EXISTS (
                        SELECT 1 FROM nx_binary_platform_allocation x
                         WHERE x.settlement_date=z.settlement_date AND x.user_id=z.user_id AND x.settlement_mode IS NOT NULL
                      )
                   ) END AS platformUsedUsdt,
                   CASE
                     WHEN UPPER(s.status) IN ('PAID', 'SETTLED', 'UNLOCKED') THEN 'paid'
                     WHEN UPPER(s.status) IN ('BLOCKED', 'REJECTED', 'FAILED', 'FROZEN') THEN 'blocked'
                     ELSE LOWER(s.status)
                   END AS state,
                   CASE
                     WHEN UPPER(s.status) IN ('PAID', 'SETTLED', 'UNLOCKED') THEN 'ok'
                     WHEN UPPER(s.status) IN ('BLOCKED', 'REJECTED', 'FAILED', 'FROZEN') THEN 'warn'
                     ELSE ''
                   END AS tone,
                   s.settlement_date AS settlementDate,
                   'nx_binary_commission_settlement' AS source
              FROM nx_binary_commission_settlement s
              LEFT JOIN nx_user u ON u.id=s.user_id AND u.is_deleted=0
              LEFT JOIN nx_binary_platform_allocation a ON a.settlement_date=s.settlement_date AND a.user_id=s.user_id
              LEFT JOIN nx_binary_platform_period p ON p.settlement_date=a.settlement_date
             WHERE s.is_deleted = 0
             ORDER BY s.settlement_date DESC, s.id DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> binarySettlements(@Param("limit") int limit);

    String BINARY_SUMMARY_AFTER_POLICY = " policy, " + VietnamBusinessPeriodSql.TODAY + """
                      business_date
            ), captured AS (
              SELECT v.owner_user_id,
                     SUM(CASE WHEN v.leg='A' THEN v.amount_usdt ELSE 0 END) track_a,
                     SUM(CASE WHEN v.leg='B' THEN v.amount_usdt ELSE 0 END) track_b
                FROM nx_binary_paid_order_volume v CROSS JOIN residual_settings p
               WHERE v.status='ACTIVE' AND v.is_deleted=0
                 AND v.paid_at<""" + VietnamBusinessPeriodSql.DAY_END + """
                 AND (p.policy='转结' OR v.paid_at>=""" + VietnamBusinessPeriodSql.MONTH_START + """
                  )
                 AND (p.policy<>'每次对碰清零' OR v.id>COALESCE((
                      SELECT MAX(c.through_volume_id_inclusive) FROM nx_binary_volume_cursor c
                       WHERE c.owner_user_id=v.owner_user_id),0))
               GROUP BY v.owner_user_id
            ), consumed AS (
              SELECT s.user_id,SUM(s.matched_volume) matched
                FROM nx_binary_commission_settlement s CROSS JOIN residual_settings p
               WHERE s.is_deleted=0 AND s.status<>'BLOCKED'
                 AND ((p.policy='转结' AND s.settlement_date<DATE_ADD(p.business_date,INTERVAL 1 DAY))
                   OR (p.policy='每月清零' AND s.settlement_date>=DATE_FORMAT(p.business_date,'%Y-%m-01')
                     AND s.settlement_date<DATE_ADD(DATE_FORMAT(p.business_date,'%Y-%m-01'),INTERVAL 1 MONTH)))
               GROUP BY s.user_id
            )
            SELECT COUNT(DISTINCT user_id) AS participantCount,
                   SUM(CASE WHEN UPPER(status) IN ('BLOCKED', 'REJECTED', 'FAILED', 'FROZEN') THEN 1 ELSE 0 END) AS blockedCount,
                   COALESCE(ROUND(SUM(CASE
                     WHEN settlement_date >= """ + VietnamBusinessPeriodSql.MONTH_DATE + """
                          THEN matched_volume
                     ELSE 0
                   END), 0), 0) AS monthlyMatchedUsd,
                   COALESCE(SUM(CASE
                     WHEN settlement_date >= """ + VietnamBusinessPeriodSql.MONTH_DATE + """
                          THEN matched_volume
                     ELSE 0
                   END), 0) AS monthlyMatchedUsdRaw,
                   COALESCE(ROUND(SUM(CASE
                     WHEN settlement_date = """ + VietnamBusinessPeriodSql.TODAY + """
                          THEN matched_volume
                     ELSE 0
                   END), 0), 0) AS dailyMatchUsd,
                   COALESCE(SUM(CASE
                     WHEN settlement_date = """ + VietnamBusinessPeriodSql.TODAY + """
                          THEN matched_volume
                     ELSE 0
                   END), 0) AS dailyMatchUsdRaw,
                   (SELECT COUNT(1)
                      FROM nx_binary_leg_assignment a
                     WHERE """ + BinaryPlacementSourceSql.AUTOMATIC + """
                       AND a.assigned_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
                       AND a.assigned_at <= NOW()) AS autoPlacement7dCount,
                   COALESCE(ROUND(MAX(daily_cap_usdt), 0), 0) AS maxDailyCapUsd,
                   MAX(daily_cap_usdt) AS maxDailyCapUsdRaw,
                   COALESCE(ROUND(MAX(GREATEST(left_volume, right_volume)), 0), 0) AS maxTrackGmv,
                   MAX(GREATEST(left_volume, right_volume)) AS maxTrackGmvRaw,
                   (SELECT CASE WHEN p.policy IN ('转结','每月清零','每次对碰清零') THEN
                     (SELECT COALESCE(ROUND(SUM(GREATEST(c.track_a-COALESCE(s.matched,0),
                                                       c.track_b-COALESCE(s.matched,0),0)),0),0)
                        FROM captured c LEFT JOIN consumed s ON s.user_id=c.owner_user_id)
                     ELSE NULL END FROM residual_settings p) AS residualPoolUsd,
                   (SELECT CASE WHEN p.policy IN ('转结','每月清零','每次对碰清零') THEN
                     (SELECT SUM(GREATEST(c.track_a-COALESCE(s.matched,0),
                                           c.track_b-COALESCE(s.matched,0),0))
                        FROM captured c LEFT JOIN consumed s ON s.user_id=c.owner_user_id)
                     ELSE NULL END FROM residual_settings p) AS residualPoolUsdRaw
              FROM nx_binary_commission_settlement
             WHERE is_deleted = 0
            """;

    @Select("""
            WITH residual_settings AS (
              SELECT (SELECT TRIM(config_value) FROM nx_config_item
                       WHERE config_key='team.ui.F.binary.residualPolicy'
                         AND status=1 AND is_deleted=0 LIMIT 1)
            """ + BINARY_SUMMARY_AFTER_POLICY)
    Map<String, Object> binarySettlementSummary();

    @Select("WITH residual_settings AS (SELECT TRIM(#{residualPolicy})" + BINARY_SUMMARY_AFTER_POLICY)
    Map<String, Object> binarySettlementSummaryWithPolicy(@Param("residualPolicy") String residualPolicy);

    @Select("""
            SELECT CONCAT('CM-', id) AS id,
                   LOWER(commission_type) AS kind,
                   CONCAT('U', LPAD(user_id, GREATEST(8, CHAR_LENGTH(CAST(user_id AS CHAR))), '0')) AS user,
                   CASE
                     WHEN UPPER(currency) = 'UVT' THEN amount_nex
                     ELSE amount_usdt
                   END AS amount,
                   currency,
                   CASE
                     WHEN unlock_at IS NULL OR unlock_at <= NOW() THEN 100
                     WHEN TIMESTAMPDIFF(SECOND, created_at, unlock_at) <= 0 THEN 0
                     ELSE GREATEST(0, LEAST(99, ROUND(
                       TIMESTAMPDIFF(SECOND, created_at, NOW()) * 100
                       / TIMESTAMPDIFF(SECOND, created_at, unlock_at)
                     )))
                   END AS cooldownPercent,
                   CASE
                     WHEN UPPER(status) = 'FROZEN' THEN 'frozen'
                     WHEN UPPER(status) = 'REJECTED' THEN 'rejected'
                     WHEN UPPER(status) IN ('REVERSED', 'ROLLBACK') THEN '异常回退'
                     WHEN UPPER(status) IN ('UNLOCKED', 'AVAILABLE', 'SETTLED', 'PAID') THEN '可提'
                     WHEN UPPER(status) IN ('COOLING', 'PENDING')
                       AND unlock_at IS NOT NULL AND unlock_at <= NOW() THEN '可提'
                     ELSE '计提'
                   END AS cooldownLabel,
                   CASE
                     WHEN UPPER(status) = 'FROZEN' THEN 'frozen'
                     WHEN UPPER(status) = 'REJECTED' THEN 'rejected'
                     WHEN UPPER(status) IN ('REVERSED', 'ROLLBACK') THEN '异常回退'
                     WHEN UPPER(status) IN ('UNLOCKED', 'AVAILABLE', 'SETTLED', 'PAID') THEN '可提'
                     WHEN UPPER(status) IN ('COOLING', 'PENDING')
                       AND unlock_at IS NOT NULL AND unlock_at <= NOW() THEN '可提'
                     ELSE '计提'
                   END AS state,
                   status AS rawStatus,
                   version,
                   frozen_from_status AS frozenFromStatus,
                   'nx_commission_event' AS source
              FROM nx_commission_event
             WHERE is_deleted = 0
             ORDER BY created_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> commissionEvents(@Param("limit") int limit);

    @Select("""
            SELECT status, version, unlock_at AS unlockAt, LOWER(commission_type) AS kind,
                   CONCAT('U', LPAD(user_id, GREATEST(8, CHAR_LENGTH(CAST(user_id AS CHAR))), '0')) AS user,
                   CASE
                     WHEN UPPER(status) = 'FROZEN' THEN 'frozen'
                     WHEN UPPER(status) = 'REJECTED' THEN 'rejected'
                     WHEN UPPER(status) IN ('REVERSED', 'ROLLBACK') THEN '异常回退'
                     WHEN UPPER(status) IN ('UNLOCKED', 'AVAILABLE', 'SETTLED', 'PAID') THEN '可提'
                     WHEN UPPER(status) IN ('COOLING', 'PENDING')
                       AND unlock_at IS NOT NULL AND unlock_at <= NOW() THEN '可提'
                     ELSE '计提'
                   END AS state,
                   (SELECT s.source_type FROM nx_direct_referral_settlement s
                     WHERE s.usdt_event_id = nx_commission_event.id OR s.nex_event_id = nx_commission_event.id
                     LIMIT 1) AS settlementSourceType
              FROM nx_commission_event
             WHERE id = #{eventId} AND is_deleted = 0
            """)
    Map<String, Object> commissionEventById(@Param("eventId") long eventId);

    /** F5 unlock gate: whether the event's owner is suspended for that commission kind. */
    @Select("""
            SELECT COUNT(*)
              FROM nx_commission_event e
              JOIN nx_commission_user_suspension s
                ON s.user_id = e.user_id
               AND s.kind = LOWER(e.commission_type)
               AND s.status = 'SUSPENDED'
             WHERE e.id = #{eventId} AND e.is_deleted = 0
            """)
    int countEventUserSuspended(@Param("eventId") long eventId);

    @Select("""
            SELECT LOWER(commission_type) AS `key`,
                   UPPER(commission_type) AS code,
                   CASE LOWER(commission_type)
                     WHEN 'direct' THEN '好友购买奖励'
                     WHEN 'network' THEN '团队购买奖励'
                     WHEN 'binary' THEN '团队平衡奖励'
                     WHEN 'leadership' THEN '团队激励池'
                     ELSE commission_type
                   END AS label,
                   CONCAT('$', ROUND(SUM(amount_usdt), 2)) AS amountLabel,
                   CONCAT(COUNT(1), ' 笔') AS countLabel,
                   CONCAT('k-', LOWER(commission_type)) AS className,
                   '' AS amountColor
              FROM nx_commission_event
             WHERE is_deleted = 0
             GROUP BY commission_type
             ORDER BY COUNT(1) DESC, commission_type ASC
            """)
    List<Map<String, Object>> commissionKindSummary();

    @Select("""
            SELECT DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i') AS `when`,
                   CONCAT('奖励记录 ', CONCAT('CM-', id), ' 状态 ', status, ' · ', LOWER(commission_type)) AS text,
                   CASE
                     WHEN UPPER(status) IN ('REJECTED', 'FROZEN', 'REVERSED', 'ROLLBACK') THEN 'HIGH'
                     WHEN UPPER(status) IN ('UNLOCKED', 'AVAILABLE', 'SETTLED', 'PAID') THEN 'MEDIUM'
                     ELSE 'LOW'
                   END AS level
              FROM nx_commission_event
             WHERE is_deleted = 0
             ORDER BY updated_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> commissionAuditFeed(@Param("limit") int limit);

    @Update("""
            UPDATE nx_commission_event
               SET status = #{status},
                   unlock_at = CASE
                     WHEN #{status} IN ('UNLOCKED', 'AVAILABLE', 'SETTLED', 'PAID') THEN COALESCE(unlock_at, NOW())
                     ELSE unlock_at
                   END,
                   updated_at = NOW()
             WHERE is_deleted = 0
               AND (CONCAT('CM-', id) = #{eventId} OR order_no = #{eventId})
            """)
    int updateCommissionStatus(@Param("eventId") String eventId,
                               @Param("status") String status);

    @Update("""
            UPDATE nx_commission_event
               SET status=#{nextStatus},
                   unlock_at=CASE
                     WHEN #{nextStatus}='UNLOCKED' THEN COALESCE(unlock_at,NOW())
                     WHEN frozen_from_status IN ('SPONSOR:COOLING','SPONSOR:PENDING') THEN unlock_at
                     WHEN #{nextStatus}='COOLING' AND #{expectedStatus}='FROZEN' AND unlock_at IS NOT NULL THEN
                       DATE_ADD(NOW(), INTERVAL GREATEST(0,
                         TIMESTAMPDIFF(SECOND, updated_at, unlock_at)) SECOND)
                     ELSE unlock_at
                   END,
                   frozen_from_status=CASE WHEN #{nextStatus}='FROZEN' THEN #{expectedStatus}
                                           WHEN #{expectedStatus}='FROZEN' THEN NULL ELSE frozen_from_status END,
                   version=version+1,updated_at=NOW()
             WHERE is_deleted=0 AND (CONCAT('CM-',id)=#{eventId} OR order_no=#{eventId})
               AND (UPPER(status)=#{expectedStatus}
                    OR (#{expectedStatus}='COOLING' AND UPPER(status)='PENDING'))
               AND version=#{expectedVersion}
            """)
    int updateCommissionStatusCas(@Param("eventId") String eventId,@Param("expectedStatus") String expectedStatus,
                                  @Param("nextStatus") String nextStatus,@Param("expectedVersion") long expectedVersion);

    @Insert("""
            INSERT INTO nx_commission_operation(operation_no,operation_type,source_commission_id,user_id,
              reason,operator,idempotency_key,expected_version,status)
            SELECT CONCAT('F5-',id,'-',#{expectedVersion},'-',LEFT(SHA2(#{idempotencyKey},256),16)),
              #{operationType},id,user_id,#{reason},#{operator},#{idempotencyKey},#{expectedVersion},'SUCCESS'
              FROM nx_commission_event
             WHERE is_deleted=0 AND (CONCAT('CM-',id)=#{eventId} OR order_no=#{eventId})
             LIMIT 1
            """)
    int insertCommissionOperation(@Param("eventId") String eventId,@Param("operationType") String operationType,
                                  @Param("idempotencyKey") String idempotencyKey,@Param("expectedVersion") long expectedVersion,
                                  @Param("operator") String operator,@Param("reason") String reason);

    // F4 · 修复2:V-Rank 票权权重写 nx_v_rank_config.leadership_votes。
    // F.pool.votes.V{n} 动态分发 → UPDATE WHERE rank_code=#{rankCode}。
    @Update("""
            UPDATE nx_v_rank_config
               SET leadership_votes = #{votes},
                   updated_at = NOW()
             WHERE rank_code = #{rankCode}
               AND is_deleted = 0
            """)
    int updateVRankLeadershipVotes(@Param("rankCode") String rankCode,
                                   @Param("votes") int votes);

    // F4 · 修复3:大使审批按数字 id 精确处置(UPDATE nx_team_ambassador_application)。
    // F.ambassador.{numericId}.status 动态分发 → 此处直匹配 BIGINT id。
    @Update("""
            UPDATE nx_team_ambassador_application
               SET status = #{status},
                   reviewer = #{reviewer},
                   review_reason = #{reason},
                   reviewed_at = NOW(),
                   updated_at = NOW()
             WHERE id = #{applicationId}
               AND is_deleted = 0
               AND UPPER(status) = 'PENDING'
            """)
    int updateAmbassadorStatusById(@Param("applicationId") Long applicationId,
                                   @Param("status") String status,
                                   @Param("reviewer") String reviewer,
                                   @Param("reason") String reason);

    // F4 · 修复3:大使审批周期级处置 — 标签非数字(如 q3-2025)时 fallback 到"最新一条 PENDING"。
    // 一条 UPDATE 完成(子查询绕过 MySQL "不能在 FROM 同表 UPDATE" 限制)。
    @Update("""
            UPDATE nx_team_ambassador_application
               SET status = #{status},
                   reviewer = #{reviewer},
                   review_reason = #{reason},
                   reviewed_at = NOW(),
                   updated_at = NOW()
             WHERE id = (
                   SELECT t.id FROM (
                     SELECT id FROM nx_team_ambassador_application
                      WHERE is_deleted = 0
                        AND UPPER(status) = 'PENDING'
                      ORDER BY created_at DESC, id DESC
                      LIMIT 1
                   ) t
             )
            """)
    int updateLatestPendingAmbassadorStatus(@Param("status") String status,
                                            @Param("reviewer") String reviewer,
                                            @Param("reason") String reason);

    // F4 · 修复4:榜单处置(取消资格/暂停)INSERT 流水到 nx_team_leaderboard_action。
    // member_user_id=0 表示"本期全局期处置"(非针对具体用户的期级 action);period='week' 对齐前端 4 周期榜单。
    @Insert("""
            INSERT INTO nx_team_leaderboard_action
              (period, user_id, member_user_id, member_no, nickname, action_type, reason, operator)
            VALUES
              (#{period}, 0, 0, 'period-scope', #{period}, #{actionType}, #{reason}, #{operator})
            """)
    int insertLeaderboardAction(@Param("period") String period,
                                @Param("actionType") String actionType,
                                @Param("reason") String reason,
                                @Param("operator") String operator);

    @Insert("""
            INSERT INTO nx_team_leaderboard_action
              (period, user_id, member_user_id, member_no, nickname, action_type, reason, operator)
            SELECT #{period}, m.user_id, m.member_user_id,
                   CONCAT('U', LPAD(m.member_user_id,
                       GREATEST(8, CHAR_LENGTH(CAST(m.member_user_id AS CHAR))), '0')),
                   CONCAT('U', LPAD(m.member_user_id,
                       GREATEST(8, CHAR_LENGTH(CAST(m.member_user_id AS CHAR))), '0')),
                   #{actionType}, #{reason}, #{operator}
              FROM nx_team_member m
             WHERE m.member_user_id = #{memberUserId}
               AND m.is_deleted = 0
             ORDER BY m.id ASC
             LIMIT 1
            """)
    int insertLeaderboardMemberAction(@Param("period") String period,
                                      @Param("memberUserId") Long memberUserId,
                                      @Param("actionType") String actionType,
                                      @Param("reason") String reason,
                                      @Param("operator") String operator);

    @Select("""
            SELECT m.member_user_id AS userId,
                   SUM(m.volume) AS volume
              FROM nx_team_member m
             WHERE m.is_deleted = 0
               AND m.volume >= #{minVolumeUsd}
               AND NOT EXISTS (
                   SELECT 1 FROM nx_team_leaderboard_action a
                    WHERE a.is_deleted = 0
                      AND a.period = 'week'
                      AND a.member_user_id = m.member_user_id
                      AND UPPER(a.action_type) IN ('FRAUD', 'DISQUALIFIED', 'RISK')
                      AND a.created_at >= """ + VietnamBusinessPeriodSql.WEEK_START + """
                      AND a.created_at < """ + VietnamBusinessPeriodSql.NEXT_WEEK_START + """
               )
             GROUP BY m.member_user_id
             ORDER BY SUM(m.volume) DESC, m.member_user_id ASC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> leaderboardCandidates(@Param("minVolumeUsd") BigDecimal minVolumeUsd,
                                                     @Param("limit") int limit);

    /** F4 settlement uses the identical point ranking as App and frozen display snapshots. */
    @Select(AppTeamInsightsMapper.LEADERBOARD_ELIGIBLE_SQL)
    List<Map<String, Object>> leaderboardCandidatesByPeriod(
            @Param("actionPeriod") String period,
            @Param("fromInclusive") java.time.LocalDateTime fromInclusive,
            @Param("toExclusive") java.time.LocalDateTime toExclusive,
            @Param("minComputePoints") BigDecimal minComputePoints,
            @Param("limit") int limit,
            @Param("sandbox") int sandbox,
            @Param("snapshotAt") java.time.LocalDateTime snapshotAt);

    // ============================================================
    // F1 V-Rank 晋升引擎(Sprint 1+2)
    // ============================================================

    /**
     * 读 9 阶 nx_v_rank_config,按 sort_order 升序(V0..V8)。
     * Sprint6 扩展:补 unilevel_depth/peer_bonus_rate/leadership_votes 三列,供 overrideVRank 联动预览读。
     */
    @Select("""
            SELECT rank_code AS rankCode,
                   self_compute_points AS selfComputePoints,
                   direct_refs AS directRefs,
                   team_compute_points AS teamComputePoints,
                   required_downline_rank AS requiredDownlineRank,
                   required_downline_count AS requiredDownlineCount,
                   sort_order AS sortOrder,
                   unilevel_depth AS unilevelDepth,
                   peer_bonus_rate AS peerBonusRate,
                   leadership_votes AS leadershipVotes
              FROM nx_v_rank_config
             WHERE is_deleted = 0
               AND status = 1
             ORDER BY sort_order ASC, id ASC
            """)
    List<Map<String, Object>> vRankConfigRows();

    /**
     * 读最早的有效 nx_team_member 自循环行(user_id=member_user_id=userId)的 v_rank。
     * 历史重复行只确定读取语义，不在此查询中合并或修复数据。
     */
    @Select("""
            SELECT v_rank
              FROM nx_team_member
              WHERE user_id = #{userId}
                AND member_user_id = #{userId}
                AND is_deleted = 0
             ORDER BY id ASC
             LIMIT 1
             FOR UPDATE
            """)
    String currentMemberVRank(@Param("userId") Long userId);

    /** 更新自循环行 v_rank(WHERE 命中 0 行时返回 0,引擎上层保证自循环行存在)。 */
    @Update("""
            UPDATE nx_team_member
               SET v_rank = #{newRank},
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND member_user_id = #{userId}
               AND is_deleted = 0
            """)
    int updateMemberVRank(@Param("userId") Long userId,
                          @Param("newRank") String newRank);

    /** Keep the user projection aligned with the canonical self-loop rank used by the engine. */
    @Update("""
            UPDATE nx_user
               SET v_rank = #{newRank},
                   updated_at = NOW()
             WHERE id = #{userId}
               AND is_deleted = 0
            """)
    int syncUserVRank(@Param("userId") Long userId,
                      @Param("newRank") String newRank);

    /** Keep every ancestor-owned team row aligned for legacy readers and exports. */
    @Update("""
            UPDATE nx_team_member
               SET v_rank = #{newRank},
                   updated_at = NOW()
             WHERE member_user_id = #{userId}
               AND is_deleted = 0
            """)
    int syncMemberVRankProjections(@Param("userId") Long userId,
                                   @Param("newRank") String newRank);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_user_level_log
                 WHERE user_id = #{userId} AND level_type = 'VRANK' AND is_deleted = 0
                   AND ((UPPER(TRIM(from_code)) REGEXP '^V([0-9]|1[0-2])$'
                         AND CAST(SUBSTRING(TRIM(from_code), 2) AS UNSIGNED) >= #{rankLevel})
                     OR (UPPER(TRIM(to_code)) REGEXP '^V([0-9]|1[0-2])$'
                         AND CAST(SUBSTRING(TRIM(to_code), 2) AS UNSIGNED) >= #{rankLevel}))
            )
            """)
    boolean hasPreviouslyReachedVRank(@Param("userId") Long userId, @Param("rankLevel") int rankLevel);

    /** INSERT nx_user_level_log 晋升流水(含 Sprint1 新增 operator/snapshot/trigger_event_id/audit_no/is_manual 列)。 */
    @Insert("""
            INSERT INTO nx_user_level_log
              (user_id, level_type, from_code, to_code, reason,
               operator, snapshot, trigger_event_id, audit_no, is_manual, salary_usdt, created_at)
            VALUES
              (#{userId}, 'VRANK', #{fromCode}, #{toCode}, #{reason},
               #{operator}, #{snapshotJson}, #{triggerEventId}, #{auditNo}, #{isManual}, #{salary}, NOW(6))
            """)
    int insertUserLevelLog(@Param("userId") Long userId,
                           @Param("fromCode") String fromCode,
                           @Param("toCode") String toCode,
                           @Param("reason") String reason,
                           @Param("operator") String operator,
                           @Param("snapshotJson") String snapshotJson,
                           @Param("triggerEventId") String triggerEventId,
                           @Param("auditNo") String auditNo,
                           @Param("isManual") int isManual,
                           @Param("salary") java.math.BigDecimal salary);

    // ============================================================
    // F1 V-Rank 奖励派发(Sprint 3)
    // ============================================================

    /** 读指定阶奖励规则(is_deleted=0 AND status=1,按 sort_order 升序)。 */
    @Select("""
            SELECT reward_id    AS rewardId,
                   rank_code    AS rankCode,
                   reward_type  AS rewardType,
                   amount,
                   voucher_id   AS voucherId,
                   sku_id       AS skuId,
                   custom_label AS customLabel,
                   sort_order   AS sortOrder
              FROM nx_v_rank_reward_rule
             WHERE is_deleted = 0
               AND status = 1
               AND rank_code = #{rankCode}
             ORDER BY sort_order ASC, id ASC
            """)
    List<Map<String, Object>> selectVRankRewardRulesByRank(@Param("rankCode") String rankCode);

    /** Find the direct upline using the same active team edge as the performance queries. */
    @Select("""
            SELECT COALESCE(
                (SELECT m.user_id
                   FROM nx_team_member m
                  WHERE m.member_user_id = #{userId}
                    AND m.user_id <> #{userId}
                    AND m.level = 1
                    AND m.is_deleted = 0
                  ORDER BY m.id
                  LIMIT 1),
                (SELECT s.sponsor_user_id
                   FROM nx_sponsorship s
                  WHERE s.user_id = #{userId}
                    AND s.is_deleted = 0
                    AND s.sponsor_user_id IS NOT NULL
                  LIMIT 1)
            )
            """)
    Long findSponsorUserId(@Param("userId") Long userId);

    /**
     * Sprint4: 列出 nx_team_member 自循环行(user_id=member_user_id)的 userId,供 Scheduler 兜底批量评估。
     * 限 limit 条,按 user_id 升序。MVP 不分批 cursor(假设测试数据小);生产大表需 cursor 分批。
     */
    @Select("""
            SELECT user_id
              FROM nx_team_member
             WHERE user_id = member_user_id
               AND is_deleted = 0
             ORDER BY user_id ASC
             LIMIT #{limit}
            """)
    List<Long> listSelfLoopUserIds(@Param("limit") int limit);

    /** 幂等检查:同 user/rank/rewardType 已派发过则返回 1(忽略软删,防同阶重发)。 */
    @Select("""
            SELECT COUNT(1)
              FROM nx_v_rank_reward_payout
             WHERE user_id = #{userId}
               AND rank_code = #{rankCode}
               AND reward_type = #{rewardType}
            """)
    int countVRankRewardPayout(@Param("userId") Long userId,
                               @Param("rankCode") String rankCode,
                               @Param("rewardType") String rewardType);

    /**
     * INSERT nx_commission_event — 资金类奖励落 D4 台账事件。
     * 注意:@Param 模式无法用 useGeneratedKeys 回填,impl 在调用后再 selectLastInsertId() 取自增 id。
     * unlock_at = NOW()+coolingDays(PRD line231 coolingDays 默认30,域独立;读 commission/cooling-days 配置),
     * COOLING 状态的 commission 由 F5 CommissionEventUnlockScheduler 到期自动解锁。
     */
    @Insert("""
            INSERT INTO nx_commission_event
              (user_id, commission_type, source_user_id, source_user_name,
               layer_no, order_no, order_amount_usd,
               amount_usdt, amount_nex, currency, status, unlock_at, remark)
            VALUES
              (#{userId}, #{commissionType}, #{sourceUserId}, NULL,
               NULL, NULL, NULL,
               #{amountUsdt}, #{amountNex}, #{currency}, #{status}, DATE_ADD(NOW(), INTERVAL #{coolingDays} DAY), #{remark})
            """)
    int insertCommissionEvent(@Param("userId") Long userId,
                              @Param("commissionType") String commissionType,
                              @Param("sourceUserId") Long sourceUserId,
                              @Param("currency") String currency,
                              @Param("amountUsdt") java.math.BigDecimal amountUsdt,
                              @Param("amountNex") java.math.BigDecimal amountNex,
                              @Param("status") String status,
                              @Param("coolingDays") int coolingDays,
                              @Param("remark") String remark);

    /**
     * F2: INSERT nx_commission_event (network kind,带 layer_no L1-L7 + order_no + order_amount_usd)。
     * 区别于通用 insertCommissionEvent(layer/order NULL);F2 unilevel 网络佣金专用,满足 PRD F5(network kind 带 layer)。
     * unlock_at = NOW()+coolingDays(PRD line231 coolingDays 默认30;读 commission/cooling-days 配置)。
     */
    @Insert("""
            INSERT INTO nx_commission_event
              (user_id, commission_type, source_user_id, source_user_name,
               layer_no, order_no, order_amount_usd,
               amount_usdt, amount_nex, currency, status, unlock_at, remark)
            VALUES
              (#{userId}, #{commissionType}, #{sourceUserId}, NULL,
               #{layerNo}, #{orderNo}, #{orderAmountUsdt},
               #{amountUsdt}, #{amountNex}, #{currency}, #{status}, DATE_ADD(NOW(), INTERVAL #{coolingDays} DAY), #{remark})
            """)
    int insertNetworkCommissionEvent(@Param("userId") Long userId,
                                     @Param("commissionType") String commissionType,
                                     @Param("sourceUserId") Long sourceUserId,
                                     @Param("layerNo") Integer layerNo,
                                     @Param("orderNo") String orderNo,
                                     @Param("orderAmountUsdt") java.math.BigDecimal orderAmountUsdt,
                                     @Param("currency") String currency,
                                     @Param("amountUsdt") java.math.BigDecimal amountUsdt,
                                     @Param("amountNex") java.math.BigDecimal amountNex,
                                     @Param("status") String status,
                                     @Param("coolingDays") int coolingDays,
                                     @Param("remark") String remark);

    /** F2 幂等:同 orderNo + 上级 userId + network 已派发计数(防订单重复结算)。 */
    @Select("""
            SELECT COUNT(1)
              FROM nx_commission_event
             WHERE order_no = #{orderNo}
               AND user_id = #{userId}
               AND LOWER(commission_type) = 'network'
            """)
    int countNetworkCommissionByOrder(@Param("userId") Long userId,
                                      @Param("orderNo") String orderNo);

    /**
     * F2 InfluenceScore 数据源(PRD line1400/1529):userId 的月度网络团队业绩 —
     * L1-L7 下级子树本月 PAID 订单 subtotal_usdt 之和(不含 userId 自己)。
     *
     * <p>递归 CTE 起点为 userId 的 level=1 直接下级(depth=1),递归步扩展 level=1 父子边,
     * WHERE s.depth < 7 限深 L7(参考 listUplineChain 的递归 + VRankPerformanceMapper.teamComputePoints 子树 SUM 范式)。
     * 月份口径取 COALESCE(paid_at, created_at) 的年月 = 当月;PAID/CONFIRMED/SUCCESS 且排除 REFUNDED/CHARGEBACK。
     * 用于 resolveInfluenceScore:clamp(1 + log10(volume/100), clampMin, clampMax) → L2-L7 扩展层佣金乘数。
     */
    @Select("""
            WITH RECURSIVE subtree AS (
                SELECT member_user_id, 1 AS depth
                  FROM nx_team_member
                 WHERE user_id = #{userId}
                   AND level = 1
                   AND is_deleted = 0
                UNION ALL
                SELECT c.member_user_id, s.depth + 1
                  FROM subtree s
                  JOIN nx_team_member c
                    ON c.user_id = s.member_user_id
                   AND c.level = 1
                   AND c.is_deleted = 0
                 WHERE s.depth < 7
            )
            SELECT COALESCE(SUM(o.subtotal_usdt), 0)
              FROM subtree s
              LEFT JOIN nx_order o
                ON o.user_id = s.member_user_id
               AND o.payment_status IN ('PAID', 'CONFIRMED', 'SUCCESS')
               AND o.order_status NOT IN ('REFUNDED', 'CHARGEBACK')
               AND COALESCE(o.paid_at, o.created_at) >= """ + VietnamBusinessPeriodSql.MONTH_START + """
               AND COALESCE(o.paid_at, o.created_at) < """ + VietnamBusinessPeriodSql.NEXT_MONTH_START + """
               AND o.is_deleted = 0
            """)
    java.math.BigDecimal monthlyNetworkVolume(@Param("userId") Long userId);

    /**
     * F5: 列出 COOLING 且 unlock_at 已到期(unlock_at<=now)的 commission_event,供自动解锁调度器处理。
     * 返回每行 {id, userId, amountUsdt, currency}。限 limit 条(分批)。
     */
    @Select("""
            SELECT id,
                   user_id AS userId,
                   version,
                   CASE
                     WHEN UPPER(currency) = 'UVT' THEN amount_nex
                     ELSE amount_usdt
                   END AS amount,
                   currency
              FROM nx_commission_event
             WHERE UPPER(status) IN ('COOLING', 'PENDING')
               AND unlock_at IS NOT NULL
               AND unlock_at <= NOW()
               AND is_deleted = 0
             ORDER BY unlock_at ASC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> listCoolingDueForUnlock(@Param("limit") int limit);

    /** F4: 按 F.pool.unlockVRank 动态门槛读取自循环用户与领导池票权。 */
    @Select("""
            SELECT m.user_id AS userId, c.leadership_votes AS votes
              FROM nx_team_member m
              JOIN nx_v_rank_config c ON c.rank_code = m.v_rank AND c.is_deleted = 0
             WHERE m.user_id = m.member_user_id
               AND m.v_rank REGEXP '^V[1-8]$'
               AND CAST(SUBSTRING(m.v_rank, 2) AS UNSIGNED) >= #{minRank}
               AND c.leadership_votes > 0
               AND m.is_deleted = 0
             ORDER BY m.user_id ASC
            """)
    List<Map<String, Object>> listLeadershipVoters(@Param("minRank") int minRank);

    /** Same self-row/vote population as listLeadershipVoters, grouped by current rank for read-only estimates. */
    @Select("""
            SELECT CAST(SUBSTRING(m.v_rank, 2) AS UNSIGNED) AS v,
                   c.leadership_votes AS votes,
                   COUNT(*) AS pop
              FROM nx_team_member m
              JOIN nx_v_rank_config c ON c.rank_code = m.v_rank AND c.is_deleted = 0
             WHERE m.user_id = m.member_user_id
               AND m.v_rank REGEXP '^V[1-8]$'
               AND CAST(SUBSTRING(m.v_rank, 2) AS UNSIGNED) >= #{minRank}
               AND c.leadership_votes > 0
               AND m.is_deleted = 0
             GROUP BY m.v_rank, c.leadership_votes
             ORDER BY v ASC, votes ASC
            """)
    List<Map<String, Object>> leadershipVoterRanks(@Param("minRank") int minRank);

    /**
     * F4: 平台某周(ISO YEARWEEK)已付订单 USDT 小计之和(领导池注入数据源)。
     * @param weekCode YEARWEEK(paid_at,1) 整数(如 202630)
     */
    @Select("""
            SELECT COALESCE(SUM(subtotal_usdt), 0)
              FROM nx_order
             WHERE payment_status IN ('PAID', 'CONFIRMED', 'SUCCESS')
               AND order_status NOT IN ('REFUNDED', 'CHARGEBACK')
               AND paid_at IS NOT NULL
               AND YEARWEEK(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_HEAD + "paid_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_MID + "paid_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.GrowthTeam.BUSINESS_TIME_TAIL + """
               , 1) = #{weekCode}
               AND is_deleted = 0
            """)
    java.math.BigDecimal weeklyPlatformVolume(@Param("weekCode") int weekCode);

    /** F4: 当前 ISO YEARWEEK(NOW,1)。 */
    @Select("SELECT YEARWEEK(" + VietnamBusinessPeriodSql.NOW + ", 1)")
    int currentYearWeek();

    /** F4: one-row-per-week mutex; unique week_code + FOR UPDATE is the durable CAS boundary. */
    @Insert("""
            INSERT IGNORE INTO nx_team_f4_settlement_mutex
              (week_code, created_at, updated_at)
            VALUES (#{weekCode}, NOW(), NOW())
            """)
    int ensureLeadershipSettlementMutex(@Param("weekCode") int weekCode);

    @Select("""
            SELECT id
              FROM nx_team_f4_settlement_mutex
             WHERE week_code = #{weekCode}
             FOR UPDATE
            """)
    Long lockLeadershipSettlementMutex(@Param("weekCode") int weekCode);

    @Select("""
            SELECT COALESCE(SUM(amount_usdt), 0)
              FROM nx_commission_event
             WHERE LOWER(commission_type) = 'leadership'
               AND created_at >= """ + VietnamBusinessPeriodSql.MONTH_START + """
               AND is_deleted = 0
            """)
    java.math.BigDecimal monthlyLeadershipAmount();

    /** The recorded week token, excluding coincidental matches in the vote counts. */
    @Select("""
            SELECT COUNT(1)
              FROM nx_commission_event
             WHERE LOWER(commission_type) = 'leadership'
               AND CONCAT(remark, ' ') LIKE """ + LEADERSHIP_WEEK_REMARK + """
                   #{weekKey}, ' %')
               AND is_deleted = 0
            """)
    int countLeadershipByWeek(@Param("weekKey") String weekKey);

    @Select("SELECT EXISTS (" + COMPLETED_EMPTY_LEADERSHIP_WEEK + "#{weekKey} AS CHAR))")
    boolean hasCompletedEmptyLeadershipWeek(@Param("weekKey") String weekKey);

    @Select("""
            SELECT COUNT(1)
              FROM nx_commission_event
             WHERE LOWER(commission_type) = 'leadership'
               AND remark LIKE CONCAT('%F4 leaderboard%', #{weekKey}, '%')
               AND is_deleted = 0
            """)
    int countLeaderboardByWeek(@Param("weekKey") String weekKey);

    @Select("""
            SELECT COUNT(1)
              FROM nx_commission_event
             WHERE LOWER(commission_type) = 'leaderboard_prize'
               AND remark LIKE CONCAT('%settlementKey=', #{settlementKey}, '|%')
               AND is_deleted = 0
            """)
    int countLeaderboardBySettlementKey(@Param("settlementKey") String settlementKey);

    /** 取上一条 INSERT 的自增 id(同连接内调用,紧跟 INSERT 后)。 */
    @Select("SELECT LAST_INSERT_ID()")
    Long selectLastInsertId();

    /** INSERT nx_v_rank_reward_payout — 派发流水落库。 */
    @Insert("""
            INSERT INTO nx_v_rank_reward_payout
              (payout_id, user_id, rank_code, reward_type, amount,
               voucher_id, sku_id, custom_label, sponsor_user_id, status,
               commission_event_id, bill_id, trigger_event_id, operator, reason)
            VALUES
              (#{payoutId}, #{userId}, #{rankCode}, #{rewardType}, #{amount},
               #{voucherId}, #{skuId}, #{customLabel}, #{sponsorUserId}, #{status},
               #{commissionEventId}, #{billId}, #{triggerEventId}, #{operator}, #{reason})
            """)
    int insertVRankRewardPayout(@Param("payoutId") String payoutId,
                                @Param("userId") Long userId,
                                @Param("rankCode") String rankCode,
                                @Param("rewardType") String rewardType,
                                @Param("amount") java.math.BigDecimal amount,
                                @Param("voucherId") String voucherId,
                                @Param("skuId") String skuId,
                                @Param("customLabel") String customLabel,
                                @Param("sponsorUserId") Long sponsorUserId,
                                @Param("status") String status,
                                @Param("commissionEventId") Long commissionEventId,
                                @Param("billId") String billId,
                                @Param("triggerEventId") String triggerEventId,
                                @Param("operator") String operator,
                                @Param("reason") String reason);

    @Insert("""
            INSERT INTO nx_v_rank_reward_fulfillment
              (user_id, rank_code, reward_name, status, reason)
            VALUES
              (#{userId}, #{rankCode}, #{skuId}, 'PENDING', #{reason})
            """)
    int enqueueVRankSkuFulfillment(@Param("userId") Long userId,
                                   @Param("rankCode") String rankCode,
                                   @Param("skuId") String skuId,
                                   @Param("reason") String reason);

    // ============================================================
    // F1 V-Rank 晋升流水查询(Sprint 5 端点 3):promotion-log
    // ============================================================

    /**
     * 查 V-Rank 晋升流水(nx_user_level_log WHERE level_type='VRANK' AND is_deleted=0)。
     *
     * <p>LEFT JOIN nx_user 取 nickname;cohort 取 nx_janus_device.cohort_id(最新一条该用户的设备 cohort);
     * reason LIKE '[MANUAL]%' → isManual=true(手动覆盖标记)。ORDER BY created_at DESC LIMIT 100。
     * 用 IF(条件, 1, 0) 兼容 MyBatis Boolean 映射。
     */
    @Select("""
            <script>
            SELECT l.id,
                   l.user_id              AS userId,
                   l.from_code            AS fromCode,
                   l.to_code              AS toCode,
                   l.reason,
                   l.operator,
                   l.snapshot,
                   l.trigger_event_id       AS triggerEventId,
                   l.audit_no               AS auditNo,
                   l.is_manual              AS isManual,
                   u.nickname,
                   (SELECT d.cohort_id FROM nx_janus_device d
                     WHERE d.user_id = l.user_id AND d.cohort_id IS NOT NULL
                     ORDER BY d.last_seen_at DESC, d.sid DESC LIMIT 1) AS cohort,
                   DATE_FORMAT(l.created_at, '%Y-%m-%d %H:%i:%s') AS createdAt
              FROM nx_user_level_log l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.is_deleted = 0
               AND l.level_type = 'VRANK'
               <if test="userId != null">AND l.user_id = #{userId}</if>
               <if test="v != null and v != ''">AND (l.from_code = #{v} OR l.to_code = #{v})</if>
               <if test="cohort != null and cohort != ''">
                 AND EXISTS (
                   SELECT 1 FROM nx_janus_device d
                    WHERE d.user_id = l.user_id
                      AND d.cohort_id LIKE CONCAT('%', #{cohort}, '%')
                 )
               </if>
               <if test="from != null and from != ''">AND l.created_at &gt;= #{from}</if>
               <if test="to != null and to != ''">AND l.created_at &lt;= CONCAT(#{to}, ' 23:59:59')</if>
               <if test="beforeId != null">AND l.id &lt; #{beforeId}</if>
             ORDER BY l.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> queryPromotionLogPage(@Param("userId") Long userId,
                                                    @Param("v") String v,
                                                    @Param("cohort") String cohort,
                                                    @Param("from") String from,
                                                    @Param("to") String to,
                                                    @Param("beforeId") Long beforeId,
                                                    @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_user_level_log l
             WHERE l.is_deleted = 0 AND l.level_type = 'VRANK'
               <if test="userId != null">AND l.user_id = #{userId}</if>
               <if test="v != null and v != ''">AND (l.from_code = #{v} OR l.to_code = #{v})</if>
               <if test="cohort != null and cohort != ''">
                 AND EXISTS (SELECT 1 FROM nx_janus_device d WHERE d.user_id=l.user_id AND d.cohort_id LIKE CONCAT('%',#{cohort},'%'))
               </if>
               <if test="from != null and from != ''">AND l.created_at &gt;= #{from}</if>
               <if test="to != null and to != ''">AND l.created_at &lt;= CONCAT(#{to}, ' 23:59:59')</if>
            </script>
            """)
    long countPromotionLog(@Param("userId") Long userId,
                           @Param("v") String v,
                           @Param("cohort") String cohort,
                           @Param("from") String from,
                           @Param("to") String to);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user_level_log
             WHERE is_deleted = 0 AND level_type = 'VRANK'
               AND created_at >= #{from} AND created_at < #{until}
               AND from_code REGEXP '^[Vv][0-9]+$' AND to_code REGEXP '^[Vv][0-9]+$'
               AND CAST(SUBSTRING(TRIM(to_code), 2) AS UNSIGNED) > CAST(SUBSTRING(TRIM(from_code), 2) AS UNSIGNED)
            """)
    long countUpwardPromotions(@Param("from") LocalDateTime from, @Param("until") LocalDateTime until);

    // ============================================================
    // F1 V-Rank 派发流水查询/补发/撤销(Sprint 6):3 端点
    // ============================================================

    /** Stable keyset page ordered by descending row id; beforeId is the opaque cursor. */
    @Select("""
            <script>
            SELECT id AS rowId,
                   payout_id AS payoutId,user_id AS userId,rank_code AS rankCode,reward_type AS rewardType,
                   amount,voucher_id AS voucherId,sku_id AS skuId,custom_label AS customLabel,
                   sponsor_user_id AS sponsorUserId,status,commission_event_id AS commissionEventId,
                   bill_id AS billId,trigger_event_id AS triggerEventId,operator,reason,
                   DATE_FORMAT(granted_at, '%Y-%m-%d %H:%i:%s') AS grantedAt,
                   DATE_FORMAT(reversed_at, '%Y-%m-%d %H:%i:%s') AS reversedAt
              FROM nx_v_rank_reward_payout
             WHERE is_deleted=0
               <if test="type != null and type != ''">AND LOWER(reward_type)=LOWER(#{type})</if>
               <if test="v != null and v != ''">AND rank_code=#{v}</if>
               <if test="status != null and status != ''">AND UPPER(status)=UPPER(#{status})</if>
               <if test="userId != null">AND user_id=#{userId}</if>
               <if test="beforeId != null">AND id &lt; #{beforeId}</if>
             ORDER BY id DESC LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> queryRewardPayoutsPage(
            @Param("type") String type,@Param("v") String v,@Param("status") String status,
            @Param("userId") Long userId,@Param("beforeId") Long beforeId,@Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_v_rank_reward_payout
             WHERE is_deleted=0
               <if test="type != null and type != ''">AND LOWER(reward_type)=LOWER(#{type})</if>
               <if test="v != null and v != ''">AND rank_code=#{v}</if>
               <if test="status != null and status != ''">AND UPPER(status)=UPPER(#{status})</if>
               <if test="userId != null">AND user_id=#{userId}</if>
            </script>
            """)
    long countRewardPayouts(@Param("type") String type,@Param("v") String v,
                            @Param("status") String status,@Param("userId") Long userId);

    /** 按 payout_id 精确查单条 payout(忽略软删,用于 reissue/reverse 锁定原流水)。 */
    @Select("""
            SELECT payout_id        AS payoutId,
                   user_id          AS userId,
                   rank_code        AS rankCode,
                   reward_type      AS rewardType,
                   amount,
                   voucher_id       AS voucherId,
                   sku_id           AS skuId,
                   custom_label     AS customLabel,
                   sponsor_user_id  AS sponsorUserId,
                   status,
                   commission_event_id AS commissionEventId,
                   bill_id          AS billId,
                   trigger_event_id AS triggerEventId,
                   operator,
                   reason,
                   DATE_FORMAT(granted_at, '%Y-%m-%d %H:%i:%s') AS grantedAt,
                   DATE_FORMAT(reversed_at, '%Y-%m-%d %H:%i:%s') AS reversedAt
              FROM nx_v_rank_reward_payout
             WHERE payout_id = #{payoutId}
               AND is_deleted = 0
             LIMIT 1
             FOR UPDATE
            """)
    Map<String, Object> findRewardPayoutByPayoutId(@Param("payoutId") String payoutId);

    @Update("""
            UPDATE nx_v_rank_reward_payout
               SET commission_event_id=#{eventId}, bill_id=#{billId}, updated_at=NOW(6)
             WHERE payout_id=#{payoutId} AND is_deleted=0 AND UPPER(status)='REVERSED'
            """)
    int linkReissuedRewardCommission(@Param("payoutId") String payoutId,
                                     @Param("eventId") Long eventId, @Param("billId") String billId);

    /**
     * UPDATE payout 状态 + operator + reason + 时间戳。
     * newStatus=REVERSED 时同时写 reversed_at=NOW();其他状态(granted_at)不动。
     * 也支持 reason 覆盖(reissue/reverse 都需要记录操作原因)。
     */
    @Update("""
            UPDATE nx_v_rank_reward_payout
               SET status = #{newStatus},
                   operator = #{operator},
                   reason = #{reason},
                   reversed_at = CASE WHEN #{newStatus} = 'REVERSED' THEN NOW() ELSE reversed_at END,
                   updated_at = NOW()
             WHERE payout_id = #{payoutId}
               AND is_deleted = 0
            """)
    int updateRewardPayoutStatus(@Param("payoutId") String payoutId,
                                 @Param("newStatus") String newStatus,
                                 @Param("operator") String operator,
                                 @Param("reason") String reason);

    /**
     * 红冲反向:UPDATE nx_commission_event.status='REVERSED'(对应 payout.commission_event_id)。
     * 用于 reverse 端点的 D4 反向冲正(OpsTeamService.postCommissionLedgerIfStatusChanged 范式)。
     */
    @Update("""
            UPDATE nx_commission_event
               SET status = 'REVERSED',
                   version = version + 1,
                   updated_at = NOW()
             WHERE id = #{commissionEventId}
               AND is_deleted = 0
               AND UPPER(status) IN ('PENDING', 'COOLING', 'UNLOCKED', 'AVAILABLE', 'FROZEN')
            """)
    int reverseCommissionEvent(@Param("commissionEventId") Long commissionEventId);

    /**
     * F1 券冲正:按 H7 发放来源定位发放记录并锁定,返回状态与券面额。
     * 幂等/并发安全:该行在本次 payout 事务内 FOR UPDATE,后续补发/再次冲正都以同一行状态为准。
     */
    @Select("""
            SELECT g.status, g.source_id AS sourceId, g.redeemed_amount_usdt AS redeemedAmountUsd
              FROM nx_growth_voucher_grant g
             WHERE g.user_id = #{userId}
               AND g.voucher_id = #{voucherId}
               AND g.source_type = 'VRANK_REWARD'
               AND g.source_id = #{sourceId}
               AND g.is_deleted = 0
             LIMIT 1
             FOR UPDATE
            """)
    Map<String, Object> lockVrankVoucherGrant(@Param("userId") Long userId,
                                              @Param("voucherId") String voucherId,
                                              @Param("sourceId") String sourceId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} FOR UPDATE")
    Long lockVrankVoucherBuyer(@Param("userId") Long userId);

    /** 锁定最新一轮 V-Rank 券及其关联订单，读取当前付款状态。 */
    @Select("""
            SELECT g.id AS grantId, g.status, g.source_id AS sourceId, g.redeemed_amount_usdt AS redeemedAmountUsd,
                   o.payment_status AS orderPaymentStatus
              FROM nx_growth_voucher_grant g
              LEFT JOIN nx_order o ON o.order_no = g.used_order_no AND o.user_id = g.user_id AND o.is_deleted = 0
             WHERE g.user_id = #{userId}
               AND g.voucher_id = #{voucherId}
               AND g.source_type = 'VRANK_REWARD'
               AND g.source_id LIKE CONCAT(#{sourcePrefix}, '%')
               AND g.is_deleted = 0
             ORDER BY g.granted_at DESC, g.id DESC
             LIMIT 1
             FOR UPDATE
            """)
    Map<String, Object> lockLatestVrankVoucherGrant(@Param("userId") Long userId,
                                                   @Param("voucherId") String voucherId,
                                                   @Param("sourcePrefix") String sourcePrefix);

    /** 作废尚未产生已结算抵扣的券，保留原订单关联。 */
    @Update("""
            UPDATE nx_growth_voucher_grant
               SET status = 'REVOKED', updated_at = NOW()
             WHERE user_id = #{userId}
               AND voucher_id = #{voucherId}
               AND source_type = 'VRANK_REWARD'
               AND source_id = #{sourceId}
               AND status = #{expectedStatus}
               AND is_deleted = 0
            """)
    int revokeVrankVoucherGrant(@Param("userId") Long userId,
                                @Param("voucherId") String voucherId,
                                @Param("sourceId") String sourceId,
                                @Param("expectedStatus") String expectedStatus);

    /** 冲正已用券:锁定用户钱包 USDT 可用余额。 */
    @Select("""
            SELECT usdt_available
              FROM nx_user_wallet
             WHERE user_id = #{userId} AND is_deleted = 0 AND sandbox = 0
             LIMIT 1
             FOR UPDATE
            """)
    BigDecimal lockVrankWalletUsdt(@Param("userId") Long userId);

    /** 已用券扣回:余额不够时允许扣成负数,不设下限。 */
    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available = usdt_available - #{amount},
                   version = version + 1,
                   updated_at = NOW()
             WHERE user_id = #{userId} AND is_deleted = 0 AND sandbox = 0
            """)
    int debitVrankWalletUsdt(@Param("userId") Long userId, @Param("amount") BigDecimal amount);
}
