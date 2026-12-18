package ffdd.opsconsole.treasury.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository.D4Account;
import ffdd.opsconsole.risk.mapper.K4ScoreAccountSql;
import ffdd.opsconsole.shared.canonical.mapper.GenesisEmissionSql;
import ffdd.opsconsole.treasury.domain.TreasuryCoverageSource;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository.CommissionCoverageAmounts;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository.LedgerBalance;
import ffdd.opsconsole.treasury.infrastructure.WalletLedgerEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface TreasuryLedgerMapper extends BaseMapper<WalletLedgerEntity> {

    @Select("""
        <script>
        SELECT u.id userId, u.nickname, COALESCE(NULLIF(a.nickname,''),a.username) supportAdvisorName,
               IF(a.is_deleted=0,a.username,NULL) advisorAccount, IF(a.is_deleted=0,a.`alias`,NULL) advisorAlias
        FROM nx_user u
        LEFT JOIN nx_support_agent_user_assignment scope_binding
          ON scope_binding.user_id=u.id AND
        """ + SupportBindingMapper.UNIQUE_SCOPE_BINDING + """
        LEFT JOIN nx_admin a ON a.id=scope_binding.agent_admin_id
        WHERE u.is_deleted=0 AND u.id IN
          <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        </script>
        """)
    List<D4Account> d4Accounts(@Param("ids") List<Long> ids);

    @Insert("""
            INSERT INTO nx_wallet_ledger (
                user_id, biz_no, biz_type, asset, direction, amount, balance_after, status, remark,
                created_at, updated_at, is_deleted
            )
            VALUES (
                #{userId}, #{bizNo}, #{bizType}, #{asset}, #{direction}, #{amount}, #{balanceAfter}, #{status}, #{remark},
                NOW(), NOW(), 0
            )
            """)
    int insertLedgerEntry(@Param("bizNo") String bizNo,
                          @Param("userId") Long userId,
                          @Param("bizType") String bizType,
                          @Param("asset") String asset,
                          @Param("direction") String direction,
                          @Param("amount") BigDecimal amount,
                          @Param("balanceAfter") BigDecimal balanceAfter,
                          @Param("status") String status,
                          @Param("remark") String remark);

    @Select("""
            SELECT *
              FROM nx_wallet_ledger
             WHERE biz_no = #{bizNo}
               AND asset = #{asset}
               AND direction = #{direction}
               AND is_deleted = 0
             LIMIT 1
            """)
    ffdd.opsconsole.treasury.infrastructure.WalletLedgerEntity findLedgerEntry(
            @Param("bizNo") String bizNo,
            @Param("asset") String asset,
            @Param("direction") String direction);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_deposit_order
             WHERE is_deleted = 0 AND created_at &gt;= #{since}
             <if test='status != null and status != ""'>AND status = #{status}</if>
            </script>
            """)
    long countDeposits(@Param("since") LocalDateTime since, @Param("status") String status);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_withdrawal_order
             WHERE is_deleted = 0 AND created_at &gt;= #{since}
             <if test='status != null and status != ""'>AND status = #{status}</if>
            </script>
            """)
    long countWithdrawals(@Param("since") LocalDateTime since, @Param("status") String status);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_exchange_order
             WHERE is_deleted = 0 AND created_at &gt;= #{since}
             <if test='status != null and status != ""'>AND status = #{status}</if>
            </script>
            """)
    long countExchanges(@Param("since") LocalDateTime since, @Param("status") String status);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_wallet_ledger
             WHERE is_deleted = 0 AND created_at &gt;= #{since}
             <if test='direction != null and direction != ""'>AND direction = #{direction}</if>
            </script>
            """)
    long countLedgers(@Param("since") LocalDateTime since, @Param("direction") String direction);

    String SUM_USDT_AVAILABLE = "SELECT COALESCE(SUM(usdt_available), 0) FROM nx_user_wallet WHERE is_deleted = 0";

    @Select(SUM_USDT_AVAILABLE)
    BigDecimal sumUsdtAvailable();

    @Select("SELECT COALESCE(SUM(pending_withdraw), 0) FROM nx_user_wallet WHERE is_deleted = 0")
    BigDecimal sumPendingWithdraw();

    @Select("SELECT COALESCE(SUM(nex_available), 0) FROM nx_user_wallet WHERE is_deleted = 0")
    BigDecimal sumNexAvailable();

    String STAKING_PRINCIPAL_USDT = "COALESCE(SUM(amount_usdt), 0)";
    String STAKING_INTEREST_USDT = "COALESCE(SUM(estimated_interest_usdt), 0)";
    String ACTIVE_STAKING_POSITIONS = " FROM nx_staking_position WHERE is_deleted = 0 AND status IN ('ACTIVE', 'LOCKED')";

    @Select("SELECT " + STAKING_PRINCIPAL_USDT + ACTIVE_STAKING_POSITIONS)
    BigDecimal sumActiveStakingPrincipalUsdt();

    @Select("SELECT " + STAKING_INTEREST_USDT + ACTIVE_STAKING_POSITIONS)
    BigDecimal sumActiveStakingInterestUsdt();

    String ACTIVE_NEX_LOCKED = "COALESCE(SUM(amount_nex), 0)";
    String ACTIVE_NEX_REWARD = "COALESCE(SUM(estimated_reward_nex), 0)";
    String ACTIVE_NEX_LOCK_ORDERS = " FROM nx_nex_lock_order WHERE is_deleted = 0 AND status IN ('ACTIVE', 'LOCKED')";

    @Select("SELECT " + ACTIVE_NEX_LOCKED + ACTIVE_NEX_LOCK_ORDERS)
    BigDecimal sumActiveNexLocked();

    @Select("SELECT " + ACTIVE_NEX_REWARD + ACTIVE_NEX_LOCK_ORDERS)
    BigDecimal sumActiveNexReward();

    String ACTIVE_WITHDRAWAL_QUEUE_USDT = """
            SELECT COALESCE(SUM(amount), 0)
              FROM nx_withdrawal_order
             WHERE is_deleted = 0
               AND asset = 'USDT'
               AND status IN (
                    'SUBMITTED', 'REVIEW_PENDING', 'EXTENDED_HOLD', 'REVIEW_PASSED', 'PROCESSING', 'SENT',
                    'FROZEN', 'REVIEW_REJECTED', 'ADDRESS_INVALID', 'TX_FAILED', 'TX_ORPHANED',
                    'PENDING', 'REVIEWING', 'DELAYED', 'PENDING_CHAIN', 'CHAIN_SUBMITTED', 'DEAD'
               )
            """;

    @Select(ACTIVE_WITHDRAWAL_QUEUE_USDT)
    BigDecimal sumActiveWithdrawalQueueUsdt();

    @Select("""
            SELECT COALESCE(SUM(amount), 0)
              FROM nx_withdrawal_order
             WHERE is_deleted = 0
               AND asset = 'USDT'
               AND created_at >= DATE_SUB(NOW(), INTERVAL 24 HOUR)
            """)
    BigDecimal sumWithdrawalRequested24hUsdt();

    @Select("""
            SELECT COUNT(*)
              FROM nx_withdrawal_order
             WHERE is_deleted = 0
               AND asset = 'USDT'
               AND status IN (
                    'SUBMITTED', 'REVIEW_PENDING', 'EXTENDED_HOLD', 'REVIEW_PASSED', 'PROCESSING', 'SENT',
                    'FROZEN', 'REVIEW_REJECTED', 'ADDRESS_INVALID', 'TX_FAILED', 'TX_ORPHANED',
                    'PENDING', 'REVIEWING', 'DELAYED', 'PENDING_CHAIN', 'CHAIN_SUBMITTED', 'DEAD'
               )
            """)
    long countActiveWithdrawalQueue();

    @Select("""
            SELECT COALESCE(AVG(COALESCE(rd.risk_score, 0)), 0)
              FROM nx_withdrawal_order w
              LEFT JOIN nx_risk_decision rd ON rd.id = w.risk_decision_id AND rd.is_deleted = 0
             WHERE w.is_deleted = 0
               AND w.asset = 'USDT'
               AND w.status IN (
                    'SUBMITTED', 'REVIEW_PENDING', 'EXTENDED_HOLD', 'REVIEW_PASSED', 'PROCESSING', 'SENT',
                    'FROZEN', 'REVIEW_REJECTED', 'ADDRESS_INVALID', 'TX_FAILED', 'TX_ORPHANED',
                    'PENDING', 'REVIEWING', 'DELAYED', 'PENDING_CHAIN', 'CHAIN_SUBMITTED', 'DEAD'
               )
            """)
    BigDecimal avgActiveWithdrawalQueueRiskScore();

    String SUM_PENDING_COMMISSION_USDT = """
            SELECT COALESCE(SUM(amount), 0)
              FROM nx_wallet_ledger
             WHERE is_deleted = 0
               AND asset = 'USDT'
               AND direction = 'IN'
               AND status = 'PENDING'
               AND biz_type IN ('REFERRAL_COMMISSION', 'COMMISSION', 'TEAM_COMMISSION')
            """;

    @Select(SUM_PENDING_COMMISSION_USDT)
    BigDecimal sumPendingCommissionUsdt();

    @Select("SELECT (" + SUM_USDT_AVAILABLE + ") AS withdrawableUsdt, ("
            + SUM_PENDING_COMMISSION_USDT + ") AS coolingUsdt")
    CommissionCoverageAmounts commissionCoverageAmounts();

    @Select("""
            <script>
            SELECT COALESCE(SUM(CASE WHEN direction = 'IN' THEN amount_usd ELSE -amount_usd END), 0)
              FROM nx_treasury_reserve_ledger
             WHERE is_deleted = 0
               AND status = 'CONFIRMED'
               AND created_at >= #{startAt}
               AND created_at &lt; #{endAt}
            </script>
            """)
    BigDecimal sumNetUsdtFlowBetween(@Param("startAt") LocalDateTime startAt, @Param("endAt") LocalDateTime endAt);

    // Starts are newest first. Each ledger entry belongs to exactly one disjoint interval.
    @Select("""
            <script>
            SELECT CASE
              <foreach collection="starts" item="start" index="position">
                WHEN created_at >= #{start} THEN #{position}
              </foreach>
              END AS bucket,
              SUM(CASE WHEN direction='IN' THEN amount_usd ELSE -amount_usd END) AS net
              FROM nx_treasury_reserve_ledger
             WHERE is_deleted=0 AND status='CONFIRMED'
               AND created_at >= #{first} AND created_at &lt; #{end}
             GROUP BY 1
            </script>
            """)
    List<ReserveInterval> reserveIntervals(@Param("starts") List<LocalDateTime> starts,
            @Param("first") LocalDateTime first, @Param("end") LocalDateTime end);

    record ReserveInterval(int bucket, BigDecimal net) { }

    @Select("""
            <script>
            WITH RECURSIVE days AS (
              SELECT 0 AS seq, DATE(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD + "#{startAt}" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_MID + "#{startAt}" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + """
) AS flowDay
              UNION ALL
              SELECT seq + 1, DATE_ADD(flowDay, INTERVAL 1 DAY)
                FROM days
               WHERE seq &lt; 7
            ), buckets AS (
              SELECT DATE(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD + "created_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_MID + "created_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + """
) AS flowDay,
                     COALESCE(SUM(CASE WHEN direction='IN' THEN amount_usd ELSE 0 END), 0) AS inflowUsdt,
                     COALESCE(SUM(CASE WHEN direction='OUT' THEN amount_usd ELSE 0 END), 0) AS outflowUsdt
                FROM nx_treasury_reserve_ledger
               WHERE is_deleted=0
                 AND status='CONFIRMED'
                 AND created_at &gt;= #{startAt}
                 AND created_at &lt; #{endAt}
               GROUP BY 1
            )
            SELECT DATE_FORMAT(days.flowDay, '%m-%d') AS label,
                   COALESCE(buckets.inflowUsdt, 0) AS inflowUsdt,
                   COALESCE(buckets.outflowUsdt, 0) AS outflowUsdt,
                   COALESCE(buckets.inflowUsdt, 0) - COALESCE(buckets.outflowUsdt, 0) AS netUsdt
              FROM days
              LEFT JOIN buckets ON buckets.flowDay=days.flowDay
             ORDER BY days.flowDay ASC
            </script>
            """)
    List<Map<String, Object>> liquidityFlowWindows(
            @Param("startAt") LocalDateTime startAt,
            @Param("endAt") LocalDateTime endAt);

    // For simultaneous changes only the highest id has a non-empty interval, as in the point lookup.
    String LEDGER_CALENDAR = """
            ledger_calendar AS (
              SELECT effective_storage_at AS starts_at,
                     LEAD(effective_storage_at) OVER (ORDER BY effective_storage_at,id) AS ends_at,
                     offset_minutes -
            """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.STORAGE_OFFSET_MINUTES + """
                     AS delta_minutes
                FROM nx_business_calendar
               WHERE is_deleted=0 AND track IN ('LEGACY','GLOBAL')
            )
            """;

    String LEDGER_CALENDAR_JOIN = """
              LEFT JOIN ledger_calendar c ON created_at >= c.starts_at
               AND (c.ends_at IS NULL OR c.ends_at > created_at)
            """;

    // Midnight in storage time can fall inside a business day. Keep both dates so partial
    // first days and changes of business offset are never rounded to a whole storage day.
    String WALLET_DAY_SELECT = """
            SELECT DATE(created_at) AS storageDay,
                   DATE(DATE_ADD(created_at, INTERVAL COALESCE(c.delta_minutes,0) MINUTE)) AS businessDay,
                   SUM(CASE WHEN direction='IN' AND (UPPER(biz_type) LIKE '%TOPUP%'
                         OR UPPER(biz_type) LIKE '%DEPOSIT%' OR UPPER(biz_type) LIKE '%RECHARGE%')
                         THEN amount ELSE 0 END) AS deposits,
                   SUM(CASE WHEN direction='IN' THEN amount ELSE 0 END) AS grossInflow,
                   SUM(CASE WHEN direction='OUT' AND (UPPER(biz_type) LIKE '%WITHDRAW%'
                         OR UPPER(biz_type) LIKE '%PAYOUT%' OR UPPER(biz_type) LIKE '%COMMISSION%')
                         THEN amount ELSE 0 END) AS payouts
              FROM nx_wallet_ledger
            """ + LEDGER_CALENDAR_JOIN + """
             WHERE asset='USDT' AND status='SUCCESS' AND is_deleted=0
            """;

    // Old ledger entries can change status. Until the next refresh, read from the earliest
    // changed storage day forward. Changes to the calendar invalidate the whole snapshot.
    String VALID_WALLET_DAYS = """
            SELECT CASE WHEN s.refreshed_at IS NULL OR EXISTS (
                    SELECT 1 FROM nx_business_calendar WHERE track IN ('LEGACY','GLOBAL')
                       AND updated_at>=s.refreshed_at)
                   THEN NULL
                   ELSE COALESCE((SELECT DATE(MIN(w.created_at)) FROM nx_wallet_ledger w
                              WHERE w.updated_at>=s.refreshed_at AND w.created_at<s.covered_until),
                                 s.covered_until) END AS validUntil
              FROM nx_wallet_flow_state s WHERE s.id=1
            """;

    String WALLET_DAYS = ", " + LEDGER_CALENDAR + """
            , valid AS (
            """ + VALID_WALLET_DAYS + """
            ), bounds AS (
                SELECT IF(TIME(#{startAt})='00:00:00',DATE(#{startAt}),DATE_ADD(DATE(#{startAt}),INTERVAL 1 DAY)) AS firstFull,
                       COALESCE((SELECT validUntil FROM valid),DATE(#{startAt})) AS liveFrom
            ), daily AS (
                SELECT storage_day AS storageDay,business_day AS businessDay,deposits,gross_inflow AS grossInflow,payouts
                  FROM nx_wallet_flow_daily
                 WHERE storage_day >= (SELECT firstFull FROM bounds) AND storage_day < (SELECT liveFrom FROM bounds)
                   AND storage_day < DATE(#{endAt})
                UNION ALL
            """ + WALLET_DAY_SELECT + """
                   AND created_at >= #{startAt}
                   AND created_at < (SELECT LEAST(firstFull,liveFrom) FROM bounds)
                 GROUP BY 1,2
                UNION ALL
            """ + WALLET_DAY_SELECT + """
                   AND created_at >= GREATEST(#{startAt},(SELECT liveFrom FROM bounds))
                   AND created_at < #{endAt}
                 GROUP BY 1,2
            )
            """;

    @Select("SELECT NOW() FROM nx_wallet_flow_state WHERE id=1 FOR UPDATE")
    LocalDateTime lockWalletFlowState();

    @Select(VALID_WALLET_DAYS)
    java.time.LocalDate validWalletDaysUntil();

    @Select("WITH " + LEDGER_CALENDAR + WALLET_DAY_SELECT + """
               AND (#{from} IS NULL OR created_at >= #{from}) AND created_at < #{until}
             GROUP BY 1,2
            """)
    List<WalletDay> readWalletDays(@Param("from") java.time.LocalDate from,@Param("until") java.time.LocalDate until);

    record WalletDay(java.time.LocalDate storageDay,java.time.LocalDate businessDay,BigDecimal deposits,
                     BigDecimal grossInflow,BigDecimal payouts) { }

    @org.apache.ibatis.annotations.Delete("DELETE FROM nx_wallet_flow_daily WHERE #{from} IS NULL OR storage_day>=#{from}")
    int clearWalletDays(@Param("from") java.time.LocalDate from);

    @Insert("""
            <script>
            INSERT INTO nx_wallet_flow_daily(storage_day,business_day,deposits,gross_inflow,payouts) VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.storageDay},#{r.businessDay},#{r.deposits},#{r.grossInflow},#{r.payouts})
            </foreach>
            </script>
            """)
    int writeWalletDays(@Param("rows") List<WalletDay> rows);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_wallet_flow_state SET covered_until=#{until},refreshed_at=#{asOf} WHERE id=1
            """)
    int publishWalletDays(@Param("until") java.time.LocalDate until,@Param("asOf") LocalDateTime asOf);

    @Select("""
            WITH RECURSIVE months AS (
              SELECT 0 AS seq, DATE(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD + "#{startAt}" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_MID + "#{startAt}" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + """
) AS monthStart
              UNION ALL
              SELECT seq + 1, DATE_ADD(monthStart, INTERVAL 1 MONTH)
                FROM months
               WHERE seq < 7
            )
            """ + WALLET_DAYS + """
            , buckets AS (
              SELECT DATE_FORMAT(businessDay,'%Y-%m-01') AS monthStart,
                     SUM(deposits) AS newInflowUsdt, SUM(payouts) AS outflowUsdt
                FROM daily
               GROUP BY 1
            )
            SELECT DATE_FORMAT(months.monthStart, '%Y-%m') AS label,
                   COALESCE(buckets.newInflowUsdt, 0) AS newInflowUsdt,
                   COALESCE(buckets.outflowUsdt, 0) AS outflowUsdt
              FROM months
              LEFT JOIN buckets
                ON buckets.monthStart=DATE_FORMAT(months.monthStart, '%Y-%m-01')
             ORDER BY months.monthStart ASC
            """)
    List<Map<String, Object>> monthlyGrowthFlowWindows(
            @Param("startAt") LocalDateTime startAt,
            @Param("endAt") LocalDateTime endAt);

    // Materialize the latest eligible ledger IDs once, then reuse that small user set.
    // The matching index allows MySQL to skip historical rows within each user's group.
    @Select("""
            WITH latest_ids AS (
                    SELECT user_id, MAX(id) AS latest_id
                      FROM nx_wallet_ledger
                     WHERE is_deleted = 0 AND asset = 'USDT' AND status = 'SUCCESS'
                     GROUP BY user_id
            ), users AS (
                    SELECT user_id
                      FROM nx_user_wallet
                     WHERE is_deleted = 0
                    UNION
                    SELECT user_id FROM latest_ids
            )
            SELECT COALESCE(SUM(ABS(COALESCE(w.usdt_available, 0) - COALESCE(latest.balance_after, 0))), 0)
              FROM users
              LEFT JOIN nx_user_wallet w
                ON w.user_id = users.user_id
               AND w.is_deleted = 0
              LEFT JOIN latest_ids ids ON ids.user_id = users.user_id
              LEFT JOIN nx_wallet_ledger latest
                ON latest.id = ids.latest_id AND latest.user_id = users.user_id AND latest.is_deleted = 0
            """)
    BigDecimal walletLedgerReconciliationGapUsdt();

    @Select("""
            <script>
            WITH RECURSIVE calendar AS (
                SELECT DATE(#{startAt}) AS day
                UNION ALL
                SELECT DATE_ADD(day, INTERVAL 1 DAY)
                  FROM calendar
                 WHERE DATE_ADD(day, INTERVAL 1 DAY) &lt; DATE(#{endAt})
            ), withdrawals AS (
                SELECT DATE(GREATEST(
                           COALESCE(d2_hold_until, DATE_ADD(created_at, INTERVAL #{withdrawCooldownDays} DAY)),
                           #{startAt}
                       )) AS day,
                       COALESCE(SUM(amount), 0) AS amount
                  FROM nx_withdrawal_order
                 WHERE is_deleted = 0
                   AND asset = 'USDT'
                   AND status IN (
                        'SUBMITTED', 'REVIEW_PENDING', 'EXTENDED_HOLD', 'REVIEW_PASSED', 'PROCESSING', 'SENT',
                        'FROZEN', 'REVIEW_REJECTED', 'ADDRESS_INVALID', 'TX_FAILED', 'TX_ORPHANED',
                        'PENDING', 'REVIEWING', 'DELAYED', 'PENDING_CHAIN', 'CHAIN_SUBMITTED', 'DEAD'
                   )
                   AND COALESCE(d2_hold_until, DATE_ADD(created_at, INTERVAL #{withdrawCooldownDays} DAY)) &lt; #{endAt}
                 GROUP BY DATE(GREATEST(
                           COALESCE(d2_hold_until, DATE_ADD(created_at, INTERVAL #{withdrawCooldownDays} DAY)),
                           #{startAt}
                       ))
            ), staking_interest AS (
                SELECT c.day,
                       COALESCE(SUM(CASE
                           WHEN #{interestMode} = 'AT_MATURITY' AND DATE(s.unlock_at) = c.day
                               THEN s.estimated_interest_usdt
                           WHEN #{interestMode} = 'LINEAR'
                                AND c.day &gt;= DATE(GREATEST(s.locked_at, #{startAt}))
                                AND c.day &lt;= DATE(s.unlock_at)
                               THEN s.estimated_interest_usdt / GREATEST(s.term_days, 1)
                           ELSE 0 END), 0) AS amount
                  FROM calendar c
                  LEFT JOIN nx_staking_position s
                    ON s.is_deleted = 0
                   AND s.status IN ('ACTIVE', 'LOCKED')
                   AND s.unlock_at &gt;= #{startAt}
                   AND s.locked_at &lt; #{endAt}
                 GROUP BY c.day
            )
            SELECT DATE_FORMAT(c.day, '%Y-%m-%d') AS day,
                   COALESCE(w.amount, 0) AS withdrawUsd,
                   COALESCE(si.amount, 0) AS interestUsd
              FROM calendar c
              LEFT JOIN withdrawals w ON w.day = c.day
              LEFT JOIN staking_interest si ON si.day = c.day
             ORDER BY c.day ASC
            </script>
            """)
    List<Map<String, Object>> maturityBuckets(
            @Param("startAt") LocalDateTime startAt,
            @Param("endAt") LocalDateTime endAt,
            @Param("withdrawCooldownDays") int withdrawCooldownDays,
            @Param("interestMode") String interestMode);

    @Select("""
            SELECT DATE_FORMAT(DATE(GREATEST(expires_at, #{startAt})), '%Y-%m-%d') AS day,
                   COALESCE(SUM(daily_usdt * GREATEST(duration_days, 1)), 0) AS amountUsdt
              FROM nx_trial_claim
             WHERE is_deleted = 0
               AND UPPER(status) NOT IN ('REDEEMED', 'CANCELLED', 'FAILED')
               AND expires_at < #{endAt}
             GROUP BY DATE_FORMAT(DATE(GREATEST(expires_at, #{startAt})), '%Y-%m-%d')
             ORDER BY day ASC
            """)
    List<Map<String, Object>> trialStressBuckets(
            @Param("startAt") LocalDateTime startAt,
            @Param("endAt") LocalDateTime endAt);

    @Select("""
            WITH RECURSIVE windows AS (
              SELECT 0 AS seq, CAST(#{firstDay} AS DATE) AS windowDay
              UNION ALL
              SELECT seq + 1, DATE_ADD(windowDay, INTERVAL 1 DAY)
                FROM windows
               WHERE seq < 7
            )
            """ + WALLET_DAYS + """
            , flow AS (
              SELECT businessDay AS windowDay, SUM(payouts) AS payoutCommission, SUM(grossInflow) AS grossInflow
                FROM daily
               GROUP BY businessDay
            )
            SELECT CASE
                     WHEN COALESCE(flow.grossInflow, 0) <= 0 THEN 0
                     ELSE ROUND(COALESCE(flow.payoutCommission, 0) / flow.grossInflow * 100, 2)
                   END AS value
              FROM windows
              LEFT JOIN flow ON flow.windowDay = windows.windowDay
             ORDER BY windows.windowDay ASC
            """)
    List<BigDecimal> riskPressureSeries(@Param("firstDay") java.time.LocalDate firstDay,
            @Param("startAt") LocalDateTime startAt, @Param("endAt") LocalDateTime endAt);

    @Select("""
            SELECT COALESCE(NULLIF(SUBSTRING_INDEX(rule_codes, ',', 1), ''), decision) AS nm,
                   COUNT(1) AS ct,
                   CASE
                     WHEN MAX(risk_score) >= 90 THEN 'P0'
                     WHEN MAX(risk_score) >= 70 THEN 'P1'
                     WHEN MAX(risk_score) >= 40 THEN 'P2'
                     ELSE 'P3'
                   END AS sev,
                   COALESCE(NULLIF(biz_type, ''), 'risk') AS dom,
                   'nx_risk_decision' AS source
              FROM nx_risk_decision
             WHERE is_deleted = 0
               AND created_at >= #{since}
             GROUP BY COALESCE(NULLIF(SUBSTRING_INDEX(rule_codes, ',', 1), ''), decision),
                      COALESCE(NULLIF(biz_type, ''), 'risk')
             ORDER BY ct DESC, nm ASC
             LIMIT 10
            """)
    List<Map<String, Object>> riskRuleBuckets(@Param("since") LocalDateTime since);

    @Select("""
            SELECT levels.nm,
                   COALESCE(buckets.v, 0) AS v,
                   levels.c
              FROM (
                    SELECT 'P0' AS nm, 'var(--danger)' AS c, 0 AS sortOrder
                    UNION ALL SELECT 'P1', 'var(--warning)', 1
                    UNION ALL SELECT 'P2', 'var(--cyan)', 2
                    UNION ALL SELECT 'P3', 'var(--muted)', 3
              ) levels
              LEFT JOIN (
                    SELECT CASE
                             WHEN risk_score >= 90 THEN 'P0'
                             WHEN risk_score >= 70 THEN 'P1'
                             WHEN risk_score >= 40 THEN 'P2'
                             ELSE 'P3'
                           END AS nm,
                           COUNT(1) AS v
                      FROM nx_risk_decision
                     WHERE is_deleted = 0
                       AND created_at >= #{since}
                     GROUP BY nm
              ) buckets ON buckets.nm = levels.nm
             ORDER BY levels.sortOrder
            """)
    List<Map<String, Object>> riskSeverityBuckets(@Param("since") LocalDateTime since);

    @Select("""
            WITH RECURSIVE days AS (
              SELECT 0 AS seq, DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.TODAY + """
, INTERVAL 6 DAY) AS riskDay
              UNION ALL
              SELECT seq + 1, DATE_ADD(riskDay, INTERVAL 1 DAY)
                FROM days
               WHERE seq < 6
            ), buckets AS (
              SELECT DATE(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD + "created_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_MID + "created_at" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + """
) AS riskDay, COUNT(1) AS count
                FROM nx_risk_decision
               WHERE is_deleted = 0
                 AND created_at >= DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
, INTERVAL 6 DAY)
               GROUP BY 1
            )
            SELECT DATE_FORMAT(days.riskDay, '%m-%d') AS label,
                   COALESCE(buckets.count, 0) AS count
              FROM days
              LEFT JOIN buckets ON buckets.riskDay = days.riskDay
             ORDER BY days.riskDay ASC
            """)
    List<Map<String, Object>> riskVolumeBuckets(@Param("since") LocalDateTime since);

    @Select(K4ScoreAccountSql.SNAPSHOT)
    Map<String, Object> currentK4RiskScoreSnapshot();

    String CURRENT_RESERVE_USD = """
            SELECT COALESCE(SUM(CASE WHEN direction = 'IN' THEN amount_usd ELSE -amount_usd END), 0)
              FROM nx_treasury_reserve_ledger
             WHERE is_deleted = 0
               AND status = 'CONFIRMED'
            """;

    @Select(CURRENT_RESERVE_USD)
    BigDecimal currentReserveUsd();

    @Select("SELECT amount FROM nx_withdrawal_order WHERE withdrawal_no=#{order} AND chain='BANK-VND' AND is_deleted=0 FOR UPDATE")
    BigDecimal lockBankWithdrawalAmount(@Param("order") String order);

    @Select("""
            SELECT user_id userId,chain,amount,status,chain_tx_hash txid,d5_payout_source payoutSource
            FROM nx_withdrawal_order WHERE withdrawal_no=#{order} AND is_deleted=0 FOR UPDATE
            """)
    ReserveWithdrawal lockReserveWithdrawal(@Param("order") String order);

    String CREGIS_RESERVE_WITHDRAWAL = """
            SELECT user_id userId,chain,amount,status,chain_tx_hash txid,d5_payout_source payoutSource
            FROM nx_withdrawal_order
            WHERE withdrawal_no=#{order} AND d5_payout_attempt_no=#{payoutAttemptNo} AND is_deleted=0
            """;
    @Select(CREGIS_RESERVE_WITHDRAWAL + " FOR UPDATE")
    ReserveWithdrawal lockCregisReserveWithdrawal(@Param("order") String order, @Param("payoutAttemptNo") int payoutAttemptNo);

    @Select(CREGIS_RESERVE_WITHDRAWAL)
    ReserveWithdrawal readCregisReserveWithdrawal(@Param("order") String order, @Param("payoutAttemptNo") int payoutAttemptNo);

    record ReserveWithdrawal(Long userId, String chain, BigDecimal amount, String status, String txid, String payoutSource) { }

    String RESERVE_ENTRIES = """
            SELECT reserve_no reserveNo,voucher_no voucherNo,direction,amount_usd amountUsd,
              idempotency_key idempotencyKey,status,is_deleted deleted
            FROM nx_treasury_reserve_ledger WHERE reserve_no=#{reserveNo} OR voucher_no=#{voucherNo}
            """;
    @Select(RESERVE_ENTRIES + " FOR UPDATE")
    List<ReserveEntry> lockReserveEntries(@Param("reserveNo") String reserveNo, @Param("voucherNo") String voucherNo);

    @Select(RESERVE_ENTRIES)
    List<ReserveEntry> readReserveEntries(@Param("reserveNo") String reserveNo, @Param("voucherNo") String voucherNo);

    @Select("""
            <script>
            <foreach collection="lookups" item="lookup" separator=" UNION ALL ">
              SELECT #{lookup.ordinal} lookupOrdinal,reserve_no reserveNo,voucher_no voucherNo,direction,amount_usd amountUsd,
                     idempotency_key idempotencyKey,status,is_deleted deleted
                FROM nx_treasury_reserve_ledger WHERE reserve_no=#{lookup.reserveNo} OR voucher_no=#{lookup.voucherNo}
            </foreach>
            </script>
            """)
    List<WithdrawalReserveEntry> withdrawalReserveEntries(@Param("lookups") List<WithdrawalReserveLookup> lookups);

    record WithdrawalReserveLookup(int ordinal, String reserveNo, String voucherNo) { }

    record WithdrawalReserveEntry(int lookupOrdinal, String reserveNo, String voucherNo, String direction,
                                  BigDecimal amountUsd, String idempotencyKey, String status, Integer deleted) {
        public ReserveEntry entry() {
            return new ReserveEntry(reserveNo, voucherNo, direction, amountUsd, idempotencyKey, status, deleted);
        }
    }

    @Insert("""
            INSERT INTO nx_treasury_reserve_ledger(reserve_no,voucher_no,direction,amount_usd,reason,operator,
              idempotency_key,status,created_at,updated_at,is_deleted)
            VALUES(#{reserveNo},#{voucherNo},#{direction},#{amount},#{reason},'hdpay-settlement',
              #{evidence},'CONFIRMED',#{now},#{now},0)
            """)
    int insertBankReserveEntry(@Param("reserveNo") String reserveNo, @Param("voucherNo") String voucherNo,
            @Param("direction") String direction, @Param("amount") BigDecimal amount,
            @Param("reason") String reason, @Param("evidence") String evidence, @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_treasury_reserve_ledger(reserve_no,voucher_no,direction,amount_usd,reason,operator,
              idempotency_key,status,created_at,updated_at,is_deleted)
            VALUES(#{reserveNo},#{voucherNo},'IN',#{amount},'Crypto reserved withdrawal returned','cregis-settlement',
              #{evidence},'CONFIRMED',#{now},#{now},0)
            """)
    int insertBep20ReserveReversal(@Param("reserveNo") String reserveNo, @Param("voucherNo") String voucherNo,
            @Param("amount") BigDecimal amount, @Param("evidence") String evidence, @Param("now") LocalDateTime now);

    record ReserveEntry(String reserveNo, String voucherNo, String direction, BigDecimal amountUsd,
                        String idempotencyKey, String status, Integer deleted) { }

    @Select("""
            SELECT COALESCE(SUM(amount_usd), 0)
              FROM nx_treasury_reserve_ledger
             WHERE is_deleted = 0
               AND status = 'CONFIRMED'
               AND direction = 'IN'
               AND reserve_no LIKE 'RSV-D3-%'
            """)
    BigDecimal injectedCumulativeUsd();

    @Select(GenesisEmissionSql.CURRENT_TOTAL)
    BigDecimal genesisDailyLiabilityUsd();

    String LEGACY_LOCK_OTHER_LIABILITY_USD = """
            SELECT COALESCE(SUM(principal_usdt + accrued_interest_usdt), 0)
              FROM nx_treasury_legacy_lock_liability
             WHERE is_deleted = 0
               AND status IN ('ACTIVE', 'LOCKED')
            """;

    @Select(LEGACY_LOCK_OTHER_LIABILITY_USD)
    BigDecimal legacyLockOtherLiabilityUsd();

    String PENDING_UNVERIFIED_DEPOSIT_USDT = """
            SELECT COALESCE(SUM(received_vnd / NULLIF(locked_fx_rate_vnd_per_usdt, 0)), 0)
             FROM nx_vietqr_reconciliation
             WHERE is_deleted = 0
               AND status = 'OPEN'
               AND received_vnd > 0
            """;

    @Select(PENDING_UNVERIFIED_DEPOSIT_USDT)
    BigDecimal pendingUnverifiedDepositUsdt();

    String VIET_QR_HELD_RESERVE_USDT = """
            SELECT COALESCE(SUM(received_vnd / NULLIF(locked_fx_rate_vnd_per_usdt, 0)), 0)
              FROM nx_vietqr_reconciliation
             WHERE is_deleted = 0
               AND received_vnd > 0
               AND status IN ('OPEN', 'CREDITED', 'RETURN_PENDING')
            """;

    @Select(VIET_QR_HELD_RESERVE_USDT)
    BigDecimal vietQrHeldReserveUsdt();

    @Select("""
            SELECT COUNT(1)
              FROM nx_treasury_reserve_ledger
             WHERE is_deleted = 0 AND voucher_no = #{voucherNo}
            """)
    long countReserveVoucher(@Param("voucherNo") String voucherNo);

    String LATEST_NEX_USDT_PRICE = """
            SELECT price_usdt
              FROM nx_price_index
             WHERE is_deleted = 0
               AND status = 'ACTIVE'
               AND metric_code IN ('UVT', 'UVT_USDT')
             ORDER BY sampled_at DESC, id DESC
             LIMIT 1
            """;

    @Select(LATEST_NEX_USDT_PRICE)
    BigDecimal latestNexUsdtPrice();

    // Keep B1 amounts, the latest price and both active settings on the same database snapshot.
    @Select("SELECT (" + CURRENT_RESERVE_USD + ") AS currentReserveUsd,"
            + " (" + VIET_QR_HELD_RESERVE_USDT + ") AS vietQrHeldReserveUsdt,"
            + " staking.principal AS sumActiveStakingPrincipalUsdt,"
            + " (" + LATEST_NEX_USDT_PRICE + ") AS nexUsdtPrice,"
            + " uvt.lockedUnits AS sumActiveNexLocked,"
            + " uvt.rewardUnits AS sumActiveNexReward,"
            + " (" + SUM_USDT_AVAILABLE + ") AS withdrawableUsdt,"
            + " (" + SUM_PENDING_COMMISSION_USDT + ") AS coolingUsdt,"
            + " staking.interestUsdt AS sumActiveStakingInterestUsdt,"
            + " (" + GenesisEmissionSql.CURRENT_TOTAL + ") AS genesisDailyLiabilityUsd,"
            + " (" + ACTIVE_WITHDRAWAL_QUEUE_USDT + ") AS sumActiveWithdrawalQueueUsdt,"
            + " (" + LEGACY_LOCK_OTHER_LIABILITY_USD + ") AS legacyLockOtherLiabilityUsd,"
            + " (" + PENDING_UNVERIFIED_DEPOSIT_USDT + ") AS pendingUnverifiedDepositUsdt,"
            + " (SELECT config_value FROM nx_config_item WHERE config_key = #{redlineKey}"
            + " AND status = 1 AND is_deleted = 0 LIMIT 1) AS redlinePct,"
            + " (SELECT config_value FROM nx_config_item WHERE config_key = #{healthyKey}"
            + " AND status = 1 AND is_deleted = 0 LIMIT 1) AS healthyPct"
            + " FROM (SELECT " + STAKING_PRINCIPAL_USDT + " AS principal, "
            + STAKING_INTEREST_USDT + " AS interestUsdt" + ACTIVE_STAKING_POSITIONS + ") staking"
            + " CROSS JOIN (SELECT " + ACTIVE_NEX_LOCKED + " AS lockedUnits, "
            + ACTIVE_NEX_REWARD + " AS rewardUnits" + ACTIVE_NEX_LOCK_ORDERS + ") uvt")
    TreasuryCoverageSource.Overview overviewCoverage(
            @Param("redlineKey") String redlineKey, @Param("healthyKey") String healthyKey);

    @Insert("""
            INSERT INTO nx_treasury_reserve_ledger (
                reserve_no, voucher_no, direction, amount_usd, reason, operator,
                idempotency_key, status, created_at, updated_at, is_deleted
            )
            VALUES (
                #{reserveNo}, #{voucherNo}, 'IN', #{amountUsd}, #{reason}, #{operator},
                #{idempotencyKey}, 'CONFIRMED', NOW(), NOW(), 0
            )
            """)
    int insertReserveInjection(
            @Param("reserveNo") String reserveNo,
            @Param("voucherNo") String voucherNo,
            @Param("amountUsd") BigDecimal amountUsd,
            @Param("reason") String reason,
            @Param("operator") String operator,
            @Param("idempotencyKey") String idempotencyKey);

    @Insert("""
            INSERT INTO nx_treasury_reserve_ledger (
                reserve_no, voucher_no, direction, amount_usd, reason, operator,
                idempotency_key, status, created_at, updated_at, is_deleted
            ) VALUES (
                #{reserveNo}, #{voucherNo}, #{direction}, #{amountUsd}, #{reason}, #{operator},
                #{idempotencyKey}, 'CONFIRMED', NOW(), NOW(), 0
            )
            """)
    int insertTopupReserveEntry(
            @Param("reserveNo") String reserveNo,
            @Param("voucherNo") String voucherNo,
            @Param("direction") String direction,
            @Param("amountUsd") BigDecimal amountUsd,
            @Param("reason") String reason,
            @Param("operator") String operator,
            @Param("idempotencyKey") String idempotencyKey);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_user_wallet
               SET usdt_available = usdt_available + #{amount},
                   pending_withdraw = pending_withdraw - #{amount},
                   version = version + 1,
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND is_deleted = 0
               AND pending_withdraw >= #{amount}
            """)
    int releasePendingWithdrawal(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_user_wallet
               SET usdt_available = usdt_available + #{amount},
                   nex_available = nex_available + #{nexBurned},
                   pending_withdraw = pending_withdraw - #{amount},
                   version = version + 1,
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND is_deleted = 0
               AND pending_withdraw >= #{amount}
            """)
    int releasePendingWithdrawalWithNex(
            @Param("userId") Long userId,
            @Param("amount") BigDecimal amount,
            @Param("nexBurned") BigDecimal nexBurned);

    @Select("""
            <script>
            SELECT COUNT(1)
              FROM nx_wallet_ledger l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.is_deleted = 0
             <if test='type != null and type != ""'>
               <choose>
                 <when test="type == 'swap' or type == 'topup' or type == 'withdraw' or type == 'earning' or type == 'commission' or type == 'refund' or type == 'bonus' or type == 'purchase'">
                   AND (CASE
                     WHEN UPPER(l.biz_type) LIKE '%REFUND%' OR UPPER(l.biz_type) LIKE '%CHARGEBACK%' OR UPPER(l.biz_type) LIKE '%REVERSAL%' THEN 'refund'
                     WHEN UPPER(TRIM(l.biz_type)) IN ('STAKING_EARLY_WITHDRAW', 'REPURCHASE_EARLY_WITHDRAW') AND UPPER(TRIM(l.direction)) = 'IN' THEN 'refund'
                     WHEN UPPER(TRIM(l.biz_type)) = 'ORDER_PURCHASE' AND UPPER(TRIM(l.direction)) IN ('OUT', 'DEBIT') THEN 'purchase'
                     WHEN UPPER(TRIM(l.biz_type)) = 'COMPUTE_TASK_REWARD' THEN 'earning'
                     WHEN UPPER(TRIM(l.biz_type)) = 'DAILY_CHECK_IN' THEN 'bonus'
                     WHEN UPPER(l.biz_type) LIKE '%BONUS%' OR UPPER(l.biz_type) LIKE '%TRIAL%' OR UPPER(l.biz_type) LIKE '%REWARD%' THEN 'bonus'
                     WHEN UPPER(l.biz_type) LIKE '%TOPUP%' OR UPPER(l.biz_type) LIKE '%DEPOSIT%' OR UPPER(l.biz_type) LIKE '%RECHARGE%' THEN 'topup'
                     WHEN UPPER(l.biz_type) LIKE '%WITHDRAW%' OR UPPER(l.biz_type) LIKE '%PAYOUT%' THEN 'withdraw'
                     WHEN UPPER(l.biz_type) LIKE '%COMMISSION%' THEN 'commission'
                     WHEN UPPER(l.biz_type) LIKE '%SWAP%' OR UPPER(l.biz_type) LIKE '%EXCHANGE%' OR UPPER(l.biz_type) LIKE '%CONVERT%' THEN 'swap'
                     ELSE 'earning'
                   END) = #{type}
                 </when>
                 <otherwise>AND UPPER(l.biz_type) = UPPER(#{type})</otherwise>
               </choose>
             </if>
             <if test='userId != null'>AND l.user_id = #{userId}</if>
             <if test='bizNo != null and bizNo != ""'>AND l.biz_no = #{bizNo}</if>
             <if test='status != null and status != ""'>AND UPPER(l.status) = #{status}</if>
             <if test='from != null'>AND l.created_at &gt;= #{from}</if>
             <if test='to != null'>AND l.created_at &lt; #{to}</if>
             <if test='keyword != null and keyword != ""'>
               AND (l.biz_no LIKE CONCAT('%', #{keyword}, '%')
                    OR l.remark LIKE CONCAT('%', #{keyword}, '%')
                    OR CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) LIKE CONCAT('%', #{keyword}, '%')
                    OR u.nickname LIKE CONCAT('%', #{keyword}, '%'))
             </if>
            </script>
            """)
    long countLedgerBills(@Param("type") String type, @Param("userId") Long userId,
                          @Param("keyword") String keyword, @Param("bizNo") String bizNo,
                          @Param("status") String status, @Param("from") java.time.LocalDateTime from,
                          @Param("to") java.time.LocalDateTime to);

    @Select("""
            <script>
            SELECT l.id,
                   l.user_id AS userId,
                   CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) AS userNo,
                   u.nickname AS nickname,
                   l.biz_no AS bizNo,
                   l.biz_type AS bizType,
                   l.asset,
                   l.direction,
                   l.amount,
                   l.balance_after AS balanceAfter,
                   l.status,
                   l.remark,
                   l.created_at AS createdAt,
                   l.updated_at AS updatedAt
              FROM nx_wallet_ledger l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.is_deleted = 0
             <if test='type != null and type != ""'>
               <choose>
                 <when test="type == 'swap' or type == 'topup' or type == 'withdraw' or type == 'earning' or type == 'commission' or type == 'refund' or type == 'bonus' or type == 'purchase'">
                   AND (CASE
                     WHEN UPPER(l.biz_type) LIKE '%REFUND%' OR UPPER(l.biz_type) LIKE '%CHARGEBACK%' OR UPPER(l.biz_type) LIKE '%REVERSAL%' THEN 'refund'
                     WHEN UPPER(TRIM(l.biz_type)) IN ('STAKING_EARLY_WITHDRAW', 'REPURCHASE_EARLY_WITHDRAW') AND UPPER(TRIM(l.direction)) = 'IN' THEN 'refund'
                     WHEN UPPER(TRIM(l.biz_type)) = 'ORDER_PURCHASE' AND UPPER(TRIM(l.direction)) IN ('OUT', 'DEBIT') THEN 'purchase'
                     WHEN UPPER(TRIM(l.biz_type)) = 'COMPUTE_TASK_REWARD' THEN 'earning'
                     WHEN UPPER(TRIM(l.biz_type)) = 'DAILY_CHECK_IN' THEN 'bonus'
                     WHEN UPPER(l.biz_type) LIKE '%BONUS%' OR UPPER(l.biz_type) LIKE '%TRIAL%' OR UPPER(l.biz_type) LIKE '%REWARD%' THEN 'bonus'
                     WHEN UPPER(l.biz_type) LIKE '%TOPUP%' OR UPPER(l.biz_type) LIKE '%DEPOSIT%' OR UPPER(l.biz_type) LIKE '%RECHARGE%' THEN 'topup'
                     WHEN UPPER(l.biz_type) LIKE '%WITHDRAW%' OR UPPER(l.biz_type) LIKE '%PAYOUT%' THEN 'withdraw'
                     WHEN UPPER(l.biz_type) LIKE '%COMMISSION%' THEN 'commission'
                     WHEN UPPER(l.biz_type) LIKE '%SWAP%' OR UPPER(l.biz_type) LIKE '%EXCHANGE%' OR UPPER(l.biz_type) LIKE '%CONVERT%' THEN 'swap'
                     ELSE 'earning'
                   END) = #{type}
                 </when>
                 <otherwise>AND UPPER(l.biz_type) = UPPER(#{type})</otherwise>
               </choose>
             </if>
             <if test='userId != null'>AND l.user_id = #{userId}</if>
             <if test='bizNo != null and bizNo != ""'>AND l.biz_no = #{bizNo}</if>
             <if test='status != null and status != ""'>AND UPPER(l.status) = #{status}</if>
             <if test='from != null'>AND l.created_at &gt;= #{from}</if>
             <if test='to != null'>AND l.created_at &lt; #{to}</if>
             <if test='keyword != null and keyword != ""'>
               AND (l.biz_no LIKE CONCAT('%', #{keyword}, '%')
                    OR l.remark LIKE CONCAT('%', #{keyword}, '%')
                    OR CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) LIKE CONCAT('%', #{keyword}, '%')
                    OR u.nickname LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY l.created_at DESC, l.id DESC
             LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<TreasuryLedgerBillView> pageLedgerBills(@Param("type") String type, @Param("userId") Long userId,
                                                 @Param("keyword") String keyword, @Param("bizNo") String bizNo,
                                                 @Param("status") String status,
                                                 @Param("from") java.time.LocalDateTime from,
                                                 @Param("to") java.time.LocalDateTime to,
                                                 @Param("pageSize") int pageSize, @Param("offset") long offset);

    @Select("""
            SELECT l.id,
                   l.user_id AS userId,
                   CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) AS userNo,
                   u.nickname AS nickname,
                   l.biz_no AS bizNo,
                   l.biz_type AS bizType,
                   l.asset,
                   l.direction,
                   l.amount,
                   l.balance_after AS balanceAfter,
                   l.status,
                   l.remark,
                   l.created_at AS createdAt,
                   l.updated_at AS updatedAt
              FROM nx_wallet_ledger l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.is_deleted = 0 AND l.user_id = #{userId}
             ORDER BY l.created_at DESC, l.id DESC
             LIMIT #{limit}
            """)
    List<TreasuryLedgerBillView> userLedgerRows(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("""
            SELECT asset, balance_after AS balanceAfter
              FROM (
                SELECT asset, balance_after,
                       ROW_NUMBER() OVER (PARTITION BY asset ORDER BY created_at DESC, id DESC) AS row_num
                  FROM nx_wallet_ledger
                 WHERE user_id=#{userId} AND is_deleted=0 AND created_at < #{before}
                   AND UPPER(TRIM(status)) IN ('SUCCESS','POSTED','COMPLETED','CONFIRMED')
              ) settled
             WHERE row_num=1
             ORDER BY asset
            """)
    List<LedgerBalance> settledBalancesBefore(@Param("userId") Long userId,
                                             @Param("before") LocalDateTime before);

    // Posting holds the account/asset ledger mutex. A locking read sees the last committed
    // posting even when the outer transaction opened a repeatable-read snapshot earlier.
    @Select("""
            SELECT balance_after
              FROM nx_wallet_ledger
             WHERE is_deleted = 0 AND user_id = #{userId} AND asset = #{asset}
             ORDER BY created_at DESC, id DESC
             LIMIT 1 FOR UPDATE
            """)
    BigDecimal currentUserBalance(@Param("userId") Long userId, @Param("asset") String asset);

    @Select("""
            SELECT CASE UPPER(#{asset})
                     WHEN 'USDT' THEN usdt_available
                     WHEN 'UVT' THEN nex_available
                     ELSE NULL
                   END
              FROM nx_user_wallet
             WHERE is_deleted = 0 AND user_id = #{userId}
             LIMIT 1
            """)
    BigDecimal actualUserBalance(@Param("userId") Long userId, @Param("asset") String asset);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_wallet_ledger
               SET status='CANCELLED', updated_at=NOW(6)
             WHERE user_id=#{userId} AND asset=#{asset} AND direction='IN'
               AND biz_type='TEAM_COMMISSION' AND status='PENDING' AND is_deleted=0
               AND (biz_no IN (CONCAT('F2-NETWORK-', #{eventId}),
                              CONCAT('F2-NETWORK-NEX-', #{eventId}),
                              CONCAT('F1-VRANKREWARD-', #{eventId}),
                              CONCAT('F1-VRANKREWARD-REISSUE-', #{eventId}),
                              CONCAT('F5-REISSUE-', #{eventId}))
                    OR biz_no IN (SELECT CONCAT('F3-BINARY-', user_id, '-',
                                                DATE_FORMAT(settlement_date, '%Y%m%d'))
                                    FROM nx_binary_commission_settlement
                                   WHERE commission_event_id=#{eventId} AND is_deleted=0))
            """)
    int closeCommissionAccrual(@Param("eventId") Long eventId, @Param("userId") Long userId,
                               @Param("asset") String asset);

    record CommissionFundsRow(Long userId, String asset, BigDecimal amount, String status) { }

    @Select("""
            SELECT user_id AS userId, UPPER(currency) AS asset,
                   CASE WHEN UPPER(currency)='UVT' THEN amount_nex ELSE amount_usdt END AS amount,
                   UPPER(status) AS status
              FROM nx_commission_event
             WHERE id=#{eventId} AND is_deleted=0
             FOR UPDATE
            """)
    CommissionFundsRow lockCommissionFundsEvent(@Param("eventId") Long eventId);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_commission_event SET status='RECOVERY_PENDING', updated_at=NOW()
             WHERE id=#{eventId} AND is_deleted=0 AND status='REVERSED'
               AND commission_type='vrank_salary' AND currency='USDT'
            """)
    int markSalaryRecoveryPending(@Param("eventId") Long eventId);

    @Select("""
            SELECT CASE #{asset} WHEN 'USDT' THEN usdt_available WHEN 'UVT' THEN nex_available END
              FROM nx_user_wallet
             WHERE user_id=#{userId} AND is_deleted=0
             FOR UPDATE
            """)
    BigDecimal lockCommissionWallet(@Param("userId") Long userId, @Param("asset") String asset);

    @org.apache.ibatis.annotations.Update("""
            UPDATE nx_user_wallet
               SET usdt_available=usdt_available+CASE WHEN #{asset}='USDT' THEN #{delta} ELSE 0 END,
                   nex_available=nex_available+CASE WHEN #{asset}='UVT' THEN #{delta} ELSE 0 END,
                   version=version+1, updated_at=NOW(6)
             WHERE user_id=#{userId} AND is_deleted=0
               AND (#{delta} >= 0 AND #{asset}='USDT'
                    OR CASE #{asset} WHEN 'USDT' THEN usdt_available WHEN 'UVT' THEN nex_available END
                       + #{delta} >= 0)
            """)
    int adjustCommissionWallet(@Param("userId") Long userId, @Param("asset") String asset,
                               @Param("delta") BigDecimal delta);

    @Select("SELECT COUNT(1) FROM nx_user WHERE id = #{userId} AND is_deleted = 0")
    long countActiveUser(@Param("userId") Long userId);

    @Insert("""
            INSERT IGNORE INTO nx_admin_operation_mutex(lock_key, updated_at)
            VALUES(#{lockKey}, NOW())
            """)
    int ensureLedgerMutex(@Param("lockKey") String lockKey);

    @Select("SELECT lock_key FROM nx_admin_operation_mutex WHERE lock_key=#{lockKey} FOR UPDATE")
    String lockLedgerMutex(@Param("lockKey") String lockKey);

}
