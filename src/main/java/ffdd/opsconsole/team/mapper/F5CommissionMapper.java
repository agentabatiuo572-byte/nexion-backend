package ffdd.opsconsole.team.mapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@SuppressWarnings("MybatisPlusBaseMapper")
public interface F5CommissionMapper {

    @Select("""
            <script>
            SELECT CONCAT('CM-', e.id) AS commissionId,
                   e.id AS eventId,
                   e.user_id AS userId,
                   LOWER(e.commission_type) AS kind,
                   UPPER(e.currency) AS currency,
                   CASE WHEN UPPER(e.currency) = 'UVT' THEN e.amount_nex ELSE e.amount_usdt END AS amount,
                   e.source_user_id AS sourceUserId,
                   e.layer_no AS layer,
                   e.order_no AS orderNo,
                   COALESCE(
                       (SELECT s.settlement_no FROM nx_direct_referral_settlement s WHERE s.usdt_event_id = e.id LIMIT 1),
                       (SELECT s.settlement_no FROM nx_direct_referral_settlement s WHERE s.nex_event_id = e.id LIMIT 1)
                   ) AS settlementNo,
                   e.status AS rawStatus,
                   e.version AS version,
                   e.frozen_from_status AS frozenFromStatus,
                   e.unlock_at AS eventUnlockAt,
                   (
                     SELECT l.biz_no
                       FROM nx_wallet_ledger l IGNORE INDEX FOR ORDER BY (PRIMARY)
                      WHERE l.is_deleted = 0
                        AND l.user_id = e.user_id
                        AND l.biz_type = 'TEAM_COMMISSION'
                        AND (
                          (LOWER(e.commission_type) = 'network' AND
                            (l.biz_no = CONCAT('F2-NETWORK-', e.id)
                              OR l.biz_no = CONCAT('F2-NETWORK-NEX-', e.id)))
                          OR (LOWER(e.commission_type) = 'binary' AND l.biz_no = CONCAT(
                            'F3-BINARY-', e.user_id, '-',
                            (SELECT DATE_FORMAT(s.settlement_date, '%Y%m%d')
                               FROM nx_binary_commission_settlement s
                              WHERE s.commission_event_id = e.id AND s.is_deleted = 0
                              LIMIT 1)))
                          OR (LOWER(e.commission_type) = 'leadership'
                            AND l.biz_no LIKE CONCAT('F4-POOL-%-', e.id))
                          OR (LOWER(e.commission_type) = 'cultivation'
                            AND l.biz_no = CONCAT('F1-VRANKREWARD-', e.id))
                          OR (LOWER(e.commission_type) IN ('direct_purchase', 'direct_device_earning', 'network')
                            AND l.asset = UPPER(e.currency) AND l.status = 'SUCCESS'
                            AND EXISTS (
                              SELECT 1
                                FROM (
                                  SELECT settlement_no FROM nx_direct_referral_settlement
                                   WHERE UPPER(e.currency) = 'USDT' AND usdt_event_id = e.id
                                     AND beneficiary_user_id = e.user_id AND source_type = LOWER(e.commission_type)
                                  UNION ALL
                                  SELECT settlement_no FROM nx_direct_referral_settlement
                                   WHERE UPPER(e.currency) = 'UVT' AND nex_event_id = e.id
                                     AND beneficiary_user_id = e.user_id AND source_type = LOWER(e.commission_type)
                                ) s
                               WHERE ((l.direction = 'IN' AND l.biz_no = CONCAT(s.settlement_no, '-RELEASE'))
                                   OR (l.direction = 'OUT'
                                     AND LEFT(l.biz_no, CHAR_LENGTH(CONCAT(s.settlement_no, '-RECOVER-', UPPER(e.currency), '-')))
                                       = CONCAT(s.settlement_no, '-RECOVER-', UPPER(e.currency), '-')
                                     AND SUBSTRING(l.biz_no, CHAR_LENGTH(CONCAT(s.settlement_no, '-RECOVER-', UPPER(e.currency), '-')) + 1)
                                       REGEXP '^[0-9]+([.][0-9]+)?$'))
                            ))
                          OR l.biz_no = CONCAT('F5-REISSUE-', e.id)
                          OR l.biz_no IN (CONCAT('F5-COMMISSION-', e.id, '-RELEASE'),
                                         CONCAT('F5-COMMISSION-', e.id, '-REVERSE'))
                          OR l.remark LIKE CONCAT('%commissionId=CM-', e.id, '%')
                          OR l.remark LIKE CONCAT('%eventId=', e.id, '%')
                        )
                      ORDER BY l.id DESC
                      LIMIT 1
                   ) AS ledgerBizNo,
                   DATE_FORMAT(COALESCE(e.updated_at, e.created_at), '%Y-%m-%d %H:%i:%s') AS settledAt,
                   DATE_FORMAT(salary.salary_month, '%Y-%m') AS salaryMonth,
                   salary.rank_code AS salaryRank,
                   salary.claim_no AS claimNo,
                   salary.claimed_at AS claimedAt,
                   CASE
                     WHEN LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                       THEN GREATEST(0, COALESCE(DATEDIFF(e.unlock_at, NOW()), 0))
                     ELSE 0
                   END AS coolingDaysLeft,
                   CASE
                     WHEN UPPER(e.status) IN ('REVERSED', 'ROLLBACK') THEN 'reversed'
                     WHEN UPPER(e.status) = 'REJECTED' THEN 'rejected'
                     WHEN UPPER(e.status) = 'RECOVERY_PENDING' THEN 'recovery_pending'
                     WHEN UPPER(e.status) = 'FROZEN' THEN 'frozen'
                      WHEN UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED') THEN 'withdrawn'
                      WHEN UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE') THEN 'unlocked'
                      WHEN UPPER(e.status) IN ('PENDING', 'COOLING')
                        AND LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning') THEN 'unlocked'
                      WHEN UPPER(e.status) IN ('PENDING', 'COOLING') THEN 'cooling'
                      ELSE 'unknown'
                   END AS status,
                   DATE_FORMAT(u.created_at, '%Y-%m') AS cohort
              FROM (
                SELECT e.*
                  FROM nx_commission_event e
                <if test="cohort != null and cohort != ''">
                  LEFT JOIN nx_user u ON u.id = e.user_id AND u.is_deleted = 0
                </if>
                 WHERE e.is_deleted = 0
                   AND LOWER(e.commission_type) IN
                       ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary')
                 <if test="kind != null and kind != ''">
                   AND LOWER(e.commission_type) = LOWER(#{kind})
                 </if>
                 <if test="currency != null and currency != ''">
                   AND UPPER(e.currency) = UPPER(#{currency})
                 </if>
                 <if test="userId != null">
                   AND e.user_id = #{userId}
                 </if>
                 <if test="cohort != null and cohort != ''">
                   AND DATE_FORMAT(u.created_at, '%Y-%m') = #{cohort}
                 </if>
                 <if test="status != null and status != ''">
                   AND (
                     (LOWER(#{status}) = 'cooling'
                       AND LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                       AND UPPER(e.status) IN ('PENDING', 'COOLING'))
                     OR (LOWER(#{status}) = 'unlocked'
                       AND (UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE')
                         OR (LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                           AND UPPER(e.status) IN ('PENDING', 'COOLING'))))
                     OR (LOWER(#{status}) = 'withdrawn'
                       AND UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED'))
                     OR (LOWER(#{status}) = 'reversed'
                       AND UPPER(e.status) IN ('REVERSED', 'ROLLBACK'))
                     OR (LOWER(#{status}) = 'rejected' AND UPPER(e.status) = 'REJECTED')
                     OR (LOWER(#{status}) = 'recovery_pending' AND UPPER(e.status) = 'RECOVERY_PENDING')
                     OR (LOWER(#{status}) = 'frozen' AND UPPER(e.status) = 'FROZEN')
                   )
                 </if>
                 <if test="cursor != null">
                   AND e.id &lt; #{cursor}
                 </if>
                 <if test="eventId != null">
                   AND e.id = #{eventId}
                 </if>
                 ORDER BY e.id DESC
                 LIMIT #{limit}
              ) e
              LEFT JOIN nx_user u ON u.id = e.user_id AND u.is_deleted = 0
              LEFT JOIN nx_v_rank_salary_claim salary
                ON salary.commission_event_id = e.id AND LOWER(e.commission_type) = 'vrank_salary'
             ORDER BY e.id DESC
            </script>
            """)
    List<Map<String, Object>> queryEvents(
            @Param("kind") String kind,
            @Param("currency") String currency,
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("cohort") String cohort,
            @Param("cursor") Long cursor,
            @Param("limit") int limit,
            @Param("eventId") Long eventId);

    /**
     * Bounded export with redacted identities and canonical business source/group references.
     */
    @Select("""
            <script>
            SELECT CONCAT('CM-', e.id) AS commissionId,
                   e.id AS eventId,
                   e.user_id AS userId,
                   LOWER(e.commission_type) AS kind,
                   UPPER(e.currency) AS currency,
                   CASE WHEN UPPER(e.currency) = 'UVT' THEN e.amount_nex ELSE e.amount_usdt END AS amount,
                   e.source_user_id AS sourceUserId,
                   e.layer_no AS layer,
                   e.order_no AS orderNo,
                   COALESCE(
                       (SELECT s.settlement_no FROM nx_direct_referral_settlement s WHERE s.usdt_event_id = e.id LIMIT 1),
                       (SELECT s.settlement_no FROM nx_direct_referral_settlement s WHERE s.nex_event_id = e.id LIMIT 1)
                   ) AS settlementNo,
                   DATE_FORMAT(COALESCE(e.updated_at, e.created_at), '%Y-%m-%d %H:%i:%s') AS settledAt,
                   DATE_FORMAT(salary.salary_month, '%Y-%m') AS salaryMonth,
                   salary.rank_code AS salaryRank,
                   salary.claim_no AS claimNo,
                   salary.claimed_at AS claimedAt,
                   CASE
                     WHEN UPPER(e.status) IN ('REVERSED', 'ROLLBACK') THEN 'reversed'
                     WHEN UPPER(e.status) = 'REJECTED' THEN 'rejected'
                     WHEN UPPER(e.status) = 'RECOVERY_PENDING' THEN 'recovery_pending'
                     WHEN UPPER(e.status) = 'FROZEN' THEN 'frozen'
                     WHEN UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED') THEN 'withdrawn'
                     WHEN UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE') THEN 'unlocked'
                     WHEN UPPER(e.status) IN ('PENDING', 'COOLING')
                       AND LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning') THEN 'unlocked'
                     WHEN UPPER(e.status) IN ('PENDING', 'COOLING') THEN 'cooling'
                     ELSE 'unknown'
                   END AS status
              FROM nx_commission_event e
              LEFT JOIN nx_user u ON u.id = e.user_id AND u.is_deleted = 0
              LEFT JOIN nx_v_rank_salary_claim salary
                ON salary.commission_event_id = e.id AND LOWER(e.commission_type) = 'vrank_salary'
             WHERE e.is_deleted = 0
               AND LOWER(e.commission_type) IN
                   ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary')
             <if test="kind != null and kind != ''">
               AND LOWER(e.commission_type) = LOWER(#{kind})
             </if>
             <if test="currency != null and currency != ''">
               AND UPPER(e.currency) = UPPER(#{currency})
             </if>
             <if test="userId != null">
               AND e.user_id = #{userId}
             </if>
             <if test="cohort != null and cohort != ''">
               AND DATE_FORMAT(u.created_at, '%Y-%m') = #{cohort}
             </if>
             <if test="status != null and status != ''">
               AND (
                 (LOWER(#{status}) = 'cooling'
                   AND LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                   AND UPPER(e.status) IN ('PENDING', 'COOLING'))
                 OR (LOWER(#{status}) = 'unlocked'
                   AND (UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE')
                     OR (LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                       AND UPPER(e.status) IN ('PENDING', 'COOLING'))))
                 OR (LOWER(#{status}) = 'withdrawn'
                   AND UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED'))
                 OR (LOWER(#{status}) = 'reversed'
                   AND UPPER(e.status) IN ('REVERSED', 'ROLLBACK'))
                 OR (LOWER(#{status}) = 'rejected' AND UPPER(e.status) = 'REJECTED')
                 OR (LOWER(#{status}) = 'recovery_pending' AND UPPER(e.status) = 'RECOVERY_PENDING')
                 OR (LOWER(#{status}) = 'frozen' AND UPPER(e.status) = 'FROZEN')
               )
             </if>
             <if test="cursor != null">
               AND e.id &lt; #{cursor}
             </if>
             ORDER BY e.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> queryExportEvents(
            @Param("kind") String kind,
            @Param("currency") String currency,
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("cohort") String cohort,
            @Param("cursor") Long cursor,
            @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(1)
              FROM nx_commission_event e
              LEFT JOIN nx_user u ON u.id = e.user_id AND u.is_deleted = 0
             WHERE e.is_deleted = 0
               AND LOWER(e.commission_type) IN
                   ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary')
             <if test="kind != null and kind != ''">
               AND LOWER(e.commission_type) = LOWER(#{kind})
             </if>
             <if test="currency != null and currency != ''">
               AND UPPER(e.currency) = UPPER(#{currency})
             </if>
             <if test="userId != null">
               AND e.user_id = #{userId}
             </if>
             <if test="cohort != null and cohort != ''">
               AND DATE_FORMAT(u.created_at, '%Y-%m') = #{cohort}
             </if>
             <if test="status != null and status != ''">
               AND (
                 (LOWER(#{status}) = 'cooling'
                   AND LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                   AND UPPER(e.status) IN ('PENDING', 'COOLING'))
                 OR (LOWER(#{status}) = 'unlocked'
                   AND (UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE')
                     OR (LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                       AND UPPER(e.status) IN ('PENDING', 'COOLING'))))
                 OR (LOWER(#{status}) = 'withdrawn'
                   AND UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED'))
                 OR (LOWER(#{status}) = 'reversed'
                   AND UPPER(e.status) IN ('REVERSED', 'ROLLBACK'))
                 OR (LOWER(#{status}) = 'rejected' AND UPPER(e.status) = 'REJECTED')
                 OR (LOWER(#{status}) = 'recovery_pending' AND UPPER(e.status) = 'RECOVERY_PENDING')
                 OR (LOWER(#{status}) = 'frozen' AND UPPER(e.status) = 'FROZEN')
               )
             </if>
            </script>
            """)
    long countEvents(
            @Param("kind") String kind,
            @Param("currency") String currency,
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("cohort") String cohort);

    @Select("""
            SELECT LOWER(e.commission_type) AS kind,
                   UPPER(e.currency) AS currency,
                   COALESCE(SUM(CASE WHEN UPPER(e.currency)='UVT' THEN e.amount_nex ELSE e.amount_usdt END), 0) AS amount,
                   COUNT(1) AS count
              FROM nx_commission_event e
             WHERE e.is_deleted=0
               AND LOWER(e.commission_type) IN
                   ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary')
             GROUP BY LOWER(e.commission_type), UPPER(e.currency)
             ORDER BY FIELD(kind,
                       'network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary'),
                      currency
            """)
    List<Map<String, Object>> aggregateCommissionKinds();

    @Select("""
            SELECT normalized.status,
                   normalized.currency,
                   COALESCE(SUM(normalized.amount), 0) AS amount,
                   COUNT(1) AS count
              FROM (
                    SELECT CASE
                             WHEN UPPER(e.status) IN ('REVERSED', 'ROLLBACK') THEN 'reversed'
                             WHEN UPPER(e.status)='REJECTED' THEN 'rejected'
                             WHEN UPPER(e.status)='RECOVERY_PENDING' THEN 'recovery_pending'
                             WHEN UPPER(e.status)='FROZEN' THEN 'frozen'
                              WHEN UPPER(e.status) IN ('PAID', 'WITHDRAWN', 'SETTLED') THEN 'withdrawn'
                              WHEN UPPER(e.status) IN ('UNLOCKED', 'AVAILABLE') THEN 'unlocked'
                              WHEN UPPER(e.status) IN ('PENDING', 'COOLING')
                                AND LOWER(e.commission_type) NOT IN ('network', 'binary', 'direct_purchase', 'direct_device_earning') THEN 'unlocked'
                              WHEN UPPER(e.status) IN ('PENDING', 'COOLING') THEN 'cooling'
                              ELSE 'unknown'
                           END AS status,
                           UPPER(e.currency) AS currency,
                           CASE WHEN UPPER(e.currency)='UVT' THEN e.amount_nex ELSE e.amount_usdt END AS amount
                      FROM nx_commission_event e
                     WHERE e.is_deleted=0
                       AND LOWER(e.commission_type) IN
                           ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary')
              ) normalized
             GROUP BY normalized.status, normalized.currency
             ORDER BY FIELD(normalized.status, 'unlocked', 'cooling', 'withdrawn', 'reversed', 'frozen'),
                      normalized.currency
            """)
    List<Map<String, Object>> aggregateCommissionStatuses();

    @Select("""
            SELECT COUNT(1)
              FROM nx_commission_event
             WHERE is_deleted=0
               AND (commission_type IS NULL OR LOWER(commission_type) NOT IN
                   ('network', 'binary', 'peer', 'cultivation', 'leadership', 'genesis', 'direct_purchase', 'direct_device_earning', 'vrank_salary',
                    'vrank_reward', 'leaderboard_prize'))
            """)
    // F1 self rewards and F4 leaderboard prizes are legitimate independent rewards outside F5's eight kinds.
    // Keep query/count/export/aggregates unchanged; only truly unknown kinds trip the full-table fuse.
    long unknownCommissionKindCount();

    @Select("""
            SELECT CONCAT('CM-', e.id) AS commissionId,
                   e.id AS eventId,
                   e.user_id AS userId,
                   LOWER(e.commission_type) AS kind,
                   UPPER(e.currency) AS currency,
                   CASE WHEN UPPER(e.currency) = 'UVT' THEN e.amount_nex ELSE e.amount_usdt END AS amount,
                   e.source_user_id AS sourceUserId,
                   e.layer_no AS layer,
                   e.order_no AS orderNo,
                   (SELECT s.settlement_no FROM nx_direct_referral_settlement s WHERE s.usdt_event_id=e.id OR s.nex_event_id=e.id LIMIT 1) AS settlementNo,
                   e.status AS rawStatus,
                   e.version AS version,
                   e.frozen_from_status AS frozenFromStatus
              FROM nx_commission_event e
             WHERE e.id = #{eventId}
               AND e.is_deleted = 0
             FOR UPDATE
            """)
    Map<String, Object> findEventForUpdate(@Param("eventId") Long eventId);

    @Select("""
            SELECT id
             FROM nx_commission_operation
             WHERE operation_type = 'REISSUE'
               AND source_commission_id = #{eventId}
             ORDER BY id DESC
             LIMIT 1
             FOR UPDATE
            """)
    Long findReissueOperationForUpdate(@Param("eventId") Long eventId);

    @Select("""
            SELECT COUNT(1)
              FROM (
                SELECT e.order_no AS evidence_ref
                  FROM nx_commission_event e
                 WHERE e.id = #{eventId} AND e.order_no IS NOT NULL
                UNION ALL
                SELECT p.payout_id
                  FROM nx_v_rank_reward_payout p
                 WHERE p.commission_event_id = #{eventId} AND p.is_deleted = 0
                UNION ALL
                SELECT s.claim_no
                  FROM nx_v_rank_salary_claim s
                 WHERE s.commission_event_id = #{eventId}
                UNION ALL
                SELECT t.ticket_no
                  FROM nx_support_ticket t
                 WHERE t.is_deleted = 0
              ) evidence
             WHERE evidence.evidence_ref = #{refundRef}
            """)
    int countEvidenceReference(@Param("eventId") Long eventId, @Param("refundRef") String refundRef);

    @Update("""
            UPDATE nx_commission_event
               SET status = 'REVERSED',
                   version = version + 1,
                   updated_at = NOW()
             WHERE id = #{eventId}
               AND is_deleted = 0
               AND UPPER(status) IN ('PENDING', 'COOLING', 'UNLOCKED', 'AVAILABLE')
            """)
    int reverseEventCas(@Param("eventId") Long eventId);

    @Select("""
            SELECT COALESCE(MAX(amount), 0)
              FROM nx_wallet_ledger
             WHERE biz_no=CONCAT('F5-COMMISSION-', #{eventId}, '-REVERSE')
               AND user_id=#{userId} AND asset='USDT' AND direction='OUT'
               AND biz_type='TEAM_COMMISSION' AND status='SUCCESS' AND is_deleted=0
            """)
    BigDecimal recoveredSalaryAmount(@Param("eventId") Long eventId, @Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_commission_event
              (user_id, commission_type, source_user_id, source_user_name,
               layer_no, order_no, order_amount_usd, amount_usdt, amount_nex,
               currency, status, unlock_at, remark)
            SELECT e.user_id, e.commission_type, e.source_user_id, e.source_user_name,
                   e.layer_no, CONCAT('F5-REISSUE-', e.id, '-', #{operationNo}), e.order_amount_usd,
                   e.amount_usdt, e.amount_nex, e.currency,
                   CASE WHEN LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                        THEN 'COOLING' ELSE 'UNLOCKED' END,
                   CASE WHEN LOWER(e.commission_type) IN ('network', 'binary', 'direct_purchase', 'direct_device_earning')
                        THEN DATE_ADD(NOW(), INTERVAL #{coolingDays} DAY) ELSE NOW() END,
                   CONCAT('F5 reissue from CM-', e.id, ' | ', #{reason})
              FROM nx_commission_event e
             WHERE e.id = #{eventId}
               AND e.is_deleted = 0
               AND UPPER(e.status) IN ('REVERSED', 'REJECTED', 'ROLLBACK')
            """)
    int insertReissueFromOriginal(
            @Param("eventId") Long eventId,
            @Param("operationNo") String operationNo,
            @Param("coolingDays") int coolingDays,
            @Param("reason") String reason);

    @Select("SELECT LAST_INSERT_ID()")
    Long selectLastInsertId();

    @Insert("""
            INSERT INTO nx_commission_operation
              (operation_no, operation_type, source_commission_id, result_commission_id,
               user_id, kinds, amount, currency, evidence_ref, reason, operator,
               idempotency_key, status, created_at)
            VALUES
              (#{operationNo}, #{operationType}, #{sourceCommissionId}, #{resultCommissionId},
               #{userId}, #{kinds}, #{amount}, #{currency}, #{evidenceRef}, #{reason}, #{operator},
               #{idempotencyKey}, 'SUCCESS', NOW())
            """)
    int insertOperation(
            @Param("operationNo") String operationNo,
            @Param("operationType") String operationType,
            @Param("sourceCommissionId") Long sourceCommissionId,
            @Param("resultCommissionId") Long resultCommissionId,
            @Param("userId") Long userId,
            @Param("kinds") String kinds,
            @Param("amount") BigDecimal amount,
            @Param("currency") String currency,
            @Param("evidenceRef") String evidenceRef,
            @Param("reason") String reason,
            @Param("operator") String operator,
            @Param("idempotencyKey") String idempotencyKey);

    @Insert("""
            INSERT INTO nx_commission_user_suspension
              (user_id, kind, status, reason, operator, created_at, updated_at)
            VALUES (#{userId}, #{kind}, 'SUSPENDED', #{reason}, #{operator}, NOW(), NOW())
            ON DUPLICATE KEY UPDATE
              status = CASE WHEN status = 'SUSPENDED' THEN status ELSE 'SUSPENDED' END,
              reason = VALUES(reason),
              operator = VALUES(operator),
              updated_at = NOW()
            """)
    int suspendUserKind(
            @Param("userId") Long userId,
            @Param("kind") String kind,
            @Param("reason") String reason,
            @Param("operator") String operator);

    @Update("""
            UPDATE nx_commission_user_suspension
               SET status = 'ACTIVE',
                   reason = #{reason},
                   operator = #{operator},
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND kind = #{kind}
               AND status = 'SUSPENDED'
            """)
    int resumeUserKind(
            @Param("userId") Long userId,
            @Param("kind") String kind,
            @Param("reason") String reason,
            @Param("operator") String operator);

    @Update("""
            UPDATE nx_commission_event
               SET frozen_from_status = status,
                   status = 'FROZEN',
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND LOWER(commission_type) = #{kind}
               AND UPPER(status) IN ('PENDING', 'COOLING', 'UNLOCKED', 'AVAILABLE')
               AND is_deleted = 0
            """)
    int freezeOpenEventsForSuspension(@Param("userId") Long userId, @Param("kind") String kind);

    @Select("""
            SELECT operation_no AS operationNo,
                   operation_type AS operationType,
                   CONCAT('CM-', source_commission_id) AS sourceCommissionId,
                   CASE WHEN result_commission_id IS NULL THEN NULL
                        ELSE CONCAT('CM-', result_commission_id) END AS resultCommissionId,
                   user_id AS userId,
                   kinds,
                   amount,
                   currency,
                   evidence_ref AS evidenceRef,
                   reason,
                   operator,
                   status,
                   DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS createdAt
              FROM nx_commission_operation
             ORDER BY id DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> recentOperations(@Param("limit") int limit);

    @Select("""
            SELECT user_id AS userId, kind, status, reason, operator,
                   DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updatedAt
              FROM nx_commission_user_suspension
             WHERE status = 'SUSPENDED'
             ORDER BY updated_at DESC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> activeSuspensions(@Param("limit") int limit);

    @Select("""
            SELECT layer_no AS layer, ROUND(usdt_rate * 100, 6) AS theoreticalPct
              FROM nx_commission_rule
             WHERE LOWER(commission_type) = 'unilevel'
               AND status = 1
               AND is_deleted = 0
             ORDER BY layer_no
            """)
    List<Map<String, Object>> theoreticalLayerRates();

    @Select("""
            <script>
            SELECT e.id AS eventId,
                   CASE WHEN e.currency='UVT' THEN r.legacy_nex ELSE r.budget_usdt END AS expectedAmount
              FROM nx_commission_event e
              JOIN nx_direct_referral_settlement s
                ON (e.currency='USDT' AND s.usdt_event_id=e.id OR e.currency='UVT' AND s.nex_event_id=e.id)
               AND s.source_type='network' AND s.source_ref=e.order_no AND s.layer_no=e.layer_no
               AND s.beneficiary_user_id=e.user_id AND s.source_user_id=e.source_user_id
              JOIN nx_unilevel_order_settlement o
                ON o.source_environment=s.source_environment AND o.run_id=s.run_id AND o.order_no=s.source_ref
               AND o.source_user_id=s.source_user_id AND o.settlement_mode='SEVEN_V2'
              JOIN JSON_TABLE(o.chain_and_rules, '$.layers[*]' COLUMNS(
                   layer_no INT PATH '$.layer', beneficiary BIGINT PATH '$.beneficiaryUserId',
                   budget_usdt DECIMAL(18,6) PATH '$.budgetUsdt', legacy_nex DECIMAL(18,6) PATH '$.legacyNex'
              )) AS r ON r.layer_no=s.layer_no AND r.beneficiary=s.beneficiary_user_id
             WHERE NOT (o.split_enabled=1 AND s.layer_no=1)
               AND e.id IN <foreach collection="eventIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Map<String, Object>> snapshotLayerAmounts(@Param("eventIds") List<Long> eventIds);

    @Update("""
            UPDATE nx_commission_event
               SET status = 'UNLOCKED',
                   version = version + 1,
                   updated_at = NOW()
             WHERE id = #{eventId}
               AND version = #{expectedVersion}
               AND UPPER(status) IN ('COOLING', 'PENDING')
               AND unlock_at IS NOT NULL
               AND unlock_at <= NOW()
               AND is_deleted = 0
            """)
    int unlockCoolingEventCas(@Param("eventId") Long eventId,
                              @Param("expectedVersion") Long expectedVersion);

    @Insert("""
            INSERT INTO nx_commission_operation
              (operation_no, operation_type, source_commission_id, result_commission_id,
               user_id, kinds, amount, currency, evidence_ref, reason, operator,
               idempotency_key, expected_version, status, created_at)
            SELECT CONCAT('F5-AUTO-UNLOCK-', e.id), 'AUTO_UNLOCK', e.id, NULL,
                   e.user_id, LOWER(e.commission_type),
                   CASE WHEN UPPER(e.currency)='UVT' THEN e.amount_nex ELSE e.amount_usdt END,
                   UPPER(e.currency), CONCAT('unlock_at:', DATE_FORMAT(e.unlock_at,'%Y-%m-%dT%H:%i:%s')),
                   'cooling period elapsed', 'system', CONCAT('F5-AUTO-UNLOCK-', e.id),
                   #{expectedVersion}, 'SUCCESS', NOW()
              FROM nx_commission_event e
             WHERE e.id=#{eventId}
               AND e.version=#{expectedVersion}+1
               AND UPPER(e.status)='UNLOCKED'
               AND e.is_deleted=0
            """)
    int insertAutoUnlockOperation(@Param("eventId") Long eventId,
                                  @Param("expectedVersion") Long expectedVersion);
}
