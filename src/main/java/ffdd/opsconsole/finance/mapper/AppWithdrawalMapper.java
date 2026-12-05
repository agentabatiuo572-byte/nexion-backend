package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** User withdrawal command-side persistence; every money mutation is executed in one transaction. */
@Mapper
// Statement-only command boundary spanning users, wallets, orders, ledgers and outbox rows.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface AppWithdrawalMapper {

    @Select("""
            SELECT COLUMN_NAME FROM information_schema.COLUMNS
             WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_withdrawal_order'
            """)
    List<String> withdrawalOrderColumns();

    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS
             WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_bank_payout_quote_expiry'
               AND COLUMN_NAME IN ('quote_no','expired_at')
            """)
    int withdrawalQuoteExpiryColumnCount();

    @Update("""
            CREATE TABLE IF NOT EXISTS nx_withdrawal_attempt_control (
              id BIGINT AUTO_INCREMENT PRIMARY KEY,
              user_id BIGINT NOT NULL,
              idempotency_key VARCHAR(128) NOT NULL,
              request_hash CHAR(64) NOT NULL,
              status VARCHAR(16) NOT NULL,
              withdrawal_no VARCHAR(96) NULL,
              created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
              UNIQUE KEY uk_withdrawal_attempt_user_key (user_id,idempotency_key),
              KEY idx_withdrawal_attempt_status (status,updated_at),
              CONSTRAINT chk_withdrawal_attempt_status CHECK (status IN ('ACTIVE','COMMITTED','ABANDONED'))
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """)
    void createWithdrawalAttemptTable();

    @Select("""
            SELECT COUNT(1)
              FROM information_schema.TABLE_CONSTRAINTS
             WHERE CONSTRAINT_SCHEMA=DATABASE()
               AND TABLE_NAME='nx_withdrawal_attempt_control'
               AND CONSTRAINT_NAME='chk_withdrawal_attempt_status'
               AND CONSTRAINT_TYPE='CHECK'
            """)
    int withdrawalAttemptStatusCheckCount();

    @Insert("""
            INSERT IGNORE INTO nx_withdrawal_attempt_control
              (user_id,idempotency_key,request_hash,status,created_at,updated_at)
            VALUES (#{userId},#{idempotencyKey},#{requestHash},#{status},CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
            """)
    int insertWithdrawalAttempt(@Param("userId") Long userId,
                                @Param("idempotencyKey") String idempotencyKey,
                                @Param("requestHash") String requestHash,
                                @Param("status") String status);

    @Select("""
            SELECT user_id AS userId,idempotency_key AS idempotencyKey,request_hash AS requestHash,
                   status,withdrawal_no AS withdrawalNo
              FROM nx_withdrawal_attempt_control
             WHERE user_id=#{userId} AND idempotency_key=#{idempotencyKey}
             LIMIT 1 FOR UPDATE
            """)
    WithdrawalAttemptRow lockWithdrawalAttempt(@Param("userId") Long userId,
                                               @Param("idempotencyKey") String idempotencyKey);

    @Select("""
            SELECT withdrawal_no
              FROM nx_withdrawal_order
             WHERE user_id=#{userId} AND d2_idempotency_key=#{idempotencyKey} AND is_deleted=0
             ORDER BY id ASC LIMIT 1
            """)
    String readWithdrawalNoByIdempotencyKey(@Param("userId") Long userId,
                                           @Param("idempotencyKey") String idempotencyKey);

    @Select("""
            SELECT withdrawal_no
              FROM nx_withdrawal_order
             WHERE user_id=#{userId} AND d2_idempotency_key=#{idempotencyKey} AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    String findWithdrawalNoByIdempotencyKey(@Param("userId") Long userId,
                                           @Param("idempotencyKey") String idempotencyKey);

    @Update("""
            UPDATE nx_withdrawal_attempt_control
               SET status='ABANDONED',updated_at=CURRENT_TIMESTAMP(6)
             WHERE user_id=#{userId} AND idempotency_key=#{idempotencyKey} AND status='ACTIVE'
            """)
    int abandonWithdrawalAttempt(@Param("userId") Long userId,
                                 @Param("idempotencyKey") String idempotencyKey);

    @Update("""
            UPDATE nx_withdrawal_attempt_control
               SET status='COMMITTED',withdrawal_no=#{withdrawalNo},updated_at=CURRENT_TIMESTAMP(6)
             WHERE user_id=#{userId} AND idempotency_key=#{idempotencyKey}
               AND ((status IN ('ACTIVE','ABANDONED'))
                    OR (status='COMMITTED' AND withdrawal_no=#{withdrawalNo}))
               AND (withdrawal_no IS NULL OR withdrawal_no=#{withdrawalNo})
            """)
    int commitWithdrawalAttempt(@Param("userId") Long userId,
                                @Param("idempotencyKey") String idempotencyKey,
                                @Param("withdrawalNo") String withdrawalNo);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    Long lockActiveUser(@Param("userId") Long userId);

    /** A production withdrawal may never proceed for an acceptance fixture user. */
    @Select("SELECT 1 FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 AND COALESCE(sandbox,0)=1 LIMIT 1")
    Integer isSandboxUser(@Param("userId") Long userId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    Long findActiveUser(@Param("userId") Long userId);

    @Select("""
            SELECT setting_value
              FROM nx_emergency_control_setting
             WHERE setting_key=#{settingKey} AND is_deleted=0
             LIMIT 1
            """)
    String emergencyValue(@Param("settingKey") String settingKey);

    @Select("""
            SELECT w.user_id userId,w.usdt_available usdtAvailable,w.nex_available nexAvailable,
                   w.pending_withdraw pendingWithdraw,w.version
              FROM nx_user_wallet w
             WHERE w.user_id=#{userId} AND w.is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    WalletRow lockWallet(@Param("userId") Long userId);

    @Select("""
            SELECT w.user_id userId,w.usdt_available usdtAvailable,w.nex_available nexAvailable,
                   w.pending_withdraw pendingWithdraw,w.version
              FROM nx_user_wallet w
             WHERE w.user_id=#{userId} AND w.is_deleted=0 LIMIT 1
            """)
    WalletRow walletForEligibility(@Param("userId") Long userId);

    @Select("""
            SELECT network,address,effective_at effectiveAt,next_change_allowed_at nextChangeAllowedAt
              FROM nx_user_payout_address
             WHERE user_id=#{userId} AND network=#{network} AND status='ACTIVE' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    PayoutAddressRow lockPayoutAddress(@Param("userId") Long userId, @Param("network") String network);

    @Select("""
            SELECT network,address,effective_at effectiveAt,next_change_allowed_at nextChangeAllowedAt
              FROM nx_user_payout_address
             WHERE user_id=#{userId} AND network=#{network} AND status='ACTIVE' AND is_deleted=0
             LIMIT 1
            """)
    PayoutAddressRow payoutAddressForEligibility(
            @Param("userId") Long userId,
            @Param("network") String network);

    @Select("""
            SELECT COUNT(1) FROM nx_withdrawal_order
             WHERE user_id=#{userId} AND created_at>=#{fromInclusive}
               AND created_at<#{toExclusive} AND is_deleted=0
            """)
    int countBusinessDay(@Param("userId") Long userId,
                         @Param("fromInclusive") LocalDateTime fromInclusive,
                         @Param("toExclusive") LocalDateTime toExclusive);

    @Select("""
            <script>
            SELECT id FROM nx_withdrawal_order
             WHERE user_id=#{userId} AND id&gt;#{failedOrderId} AND created_at&gt;=#{failedAt}
             LIMIT 1 <if test="locking">FOR SHARE</if>
            </script>
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long newerWithdrawalAfterFailure(@Param("userId") Long userId, @Param("failedOrderId") Long failedOrderId,
                                     @Param("failedAt") LocalDateTime failedAt, @Param("locking") boolean locking);

    // Convert the order to Vietnam time to find its date, then return that midnight to storage time.
    String VIETNAM_TO_STORAGE_MINUTES = "(" + BusinessPeriodSql.STORAGE_OFFSET_MINUTES + "-420)";
    String VIETNAM_DAY_START_IN_STORAGE = "DATE_ADD(DATE(DATE_SUB(current_order.created_at, INTERVAL "
            + VIETNAM_TO_STORAGE_MINUTES + " MINUTE)), INTERVAL " + VIETNAM_TO_STORAGE_MINUTES + " MINUTE)";

    /** Same half-open Vietnam day as WithdrawalDayWindow, for the day of the order. */
    @Select("""
            SELECT COUNT(1) FROM nx_withdrawal_order w
            JOIN nx_withdrawal_order current_order ON current_order.withdrawal_no=#{withdrawalNo}
             AND current_order.user_id=#{userId} AND current_order.is_deleted=0
            WHERE w.user_id=current_order.user_id AND w.is_deleted=0
              AND w.created_at >=
            """ + VIETNAM_DAY_START_IN_STORAGE + """

              AND w.created_at < DATE_ADD(
            """ + VIETNAM_DAY_START_IN_STORAGE + """
              , INTERVAL 1 DAY)
              AND w.id<=current_order.id
            """)
    int businessDayOrdinal(@Param("userId") Long userId, @Param("withdrawalNo") String withdrawalNo);

    @Select("""
            SELECT CONCAT('U', LPAD(u.id, GREATEST(8, CHAR_LENGTH(CAST(u.id AS CHAR))), '0')) userNo,
                   (SELECT COUNT(1) FROM nx_withdrawal_order w
                     WHERE w.user_id=u.id AND w.created_at>=DATE_SUB(NOW(),INTERVAL 24 HOUR)
                       AND w.is_deleted=0) withdrawalCount24h,
                   (SELECT COALESCE(SUM(w.amount),0) FROM nx_withdrawal_order w
                     WHERE w.user_id=u.id AND w.created_at>=DATE_SUB(NOW(),INTERVAL 24 HOUR)
                       AND w.is_deleted=0) withdrawalSum24h,
                   GREATEST(TIMESTAMPDIFF(DAY,u.created_at,NOW()),0) accountAgeDays,
                   CASE WHEN EXISTS(
                       SELECT 1 FROM nx_risk_signal s
                        WHERE (s.user_id=u.id
                               OR UPPER(COALESCE(s.evidence,'')) LIKE CONCAT('%',UPPER(SHA2(#{targetAddress},256)),'%'))
                          AND s.is_deleted=0
                          AND UPPER(s.signal_type) IN ('ADDRESS_BLACKLIST','ADDRESS_REPUTATION_LOW')
                          AND UPPER(s.severity) IN ('HIGH','CRITICAL')
                   ) OR EXISTS(
                       SELECT 1 FROM nx_risk_decision rd
                        WHERE rd.user_id=u.id AND rd.is_deleted=0
                          AND (UPPER(COALESCE(rd.rule_codes,'')) REGEXP 'ADDRESS_(BLACKLIST|REPUTATION_LOW)'
                            OR UPPER(COALESCE(rd.reason,'')) REGEXP 'ADDRESS_(BLACKLIST|REPUTATION_LOW)')
                   ) THEN 'low' ELSE 'normal' END addressReputation,
                   COALESCE(k4o.override_score,k4.model_score,
                     CASE WHEN COALESCE(u.sandbox,0)=1 AND k4.user_no IS NULL THEN 0 END) k4RiskScore,
                   COALESCE(k4.model_version,
                     CASE WHEN COALESCE(u.sandbox,0)=1 AND k4.user_no IS NULL
                          THEN CONCAT('k4-v',k4m.model_version) END) k4ModelVersion,
                   COALESCE(k4.as_of,
                     CASE WHEN COALESCE(u.sandbox,0)=1 AND k4.user_no IS NULL THEN NOW() END) k4AsOf,
                   k4m.band_low_max k4BandLowMax,
                   k4m.band_high_min k4BandHighMin,
                   k4m.auto_escalate_score k4AutoEscalateScore
              FROM nx_user u
              LEFT JOIN nx_admin_risk_score_user k4
                ON k4.user_no=CONCAT('U',LPAD(u.id,GREATEST(8,CHAR_LENGTH(CAST(u.id AS CHAR))),'0'))
               AND k4.is_deleted=0
               AND (#{validateRiskTime}=FALSE OR k4.as_of>=DATE_SUB(NOW(),INTERVAL 1 DAY))
              LEFT JOIN nx_admin_risk_score_model k4m
                ON k4m.state='active' AND k4m.is_deleted=0
               AND (k4.model_version=CONCAT('k4-v',k4m.model_version)
                    OR (COALESCE(u.sandbox,0)=1 AND k4.user_no IS NULL))
              LEFT JOIN nx_admin_risk_score_override k4o
                ON k4o.user_no=k4.user_no AND k4o.active=1 AND k4o.is_deleted=0
             WHERE u.id=#{userId} AND u.is_deleted=0
             LIMIT 1
            """)
    WithdrawalRiskFacts withdrawalRiskFacts(
            @Param("userId") Long userId,
            @Param("targetAddress") String targetAddress,
            @Param("validateRiskTime") boolean validateRiskTime);

    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available=usdt_available-#{amount},
                   nex_available=nex_available-#{nexBurned},
                   pending_withdraw=pending_withdraw+#{amount},
                   version=version+1,updated_at=NOW()
             WHERE user_id=#{userId} AND version=#{version} AND is_deleted=0
               AND usdt_available>=#{amount} AND nex_available>=#{nexBurned}
            """)
    int reserveFunds(
            @Param("userId") Long userId,
            @Param("amount") BigDecimal amount,
            @Param("nexBurned") BigDecimal nexBurned,
            @Param("version") Long version);

    @Insert("""
            INSERT INTO nx_withdrawal_order
               (user_id,withdrawal_no,asset,chain,amount,fee,target_address,status,d2_idempotency_key,
               d2_version,d2_hold_until,d5_payout_due_at,d2_penalty_fee_rate,d2_gross_fee,d2_nex_burned,
               d2_network_fee_rate,d2_network_fee_min,d2_network_fee_max,d2_network_fee,
               d2_nex_fee_offset_rate,d2_fee_waived,d2_actual_fee,d2_net_receive,
               d5_policy_version,d5_use_nex_fee_offset,h1_compliance_threshold_usdt,
               d2_lifecycle_owner,d2_freeze_period,d2_routing_priority,d2_k3_risk_route,
               d2_k4_risk_score,d2_k4_model_version,d2_k4_as_of,
               d2_k4_band_low_max,d2_k4_band_high_min,d2_k4_auto_escalate_score,
               failure_reason,d2_previous_status,d2_submission_risk_route,
               created_at,updated_at,is_deleted)
            VALUES
               (#{userId},#{withdrawalNo},'USDT',#{chain},#{amount},#{actualFee},#{targetAddress},#{status},#{idempotencyKey},
               0,#{holdUntil},#{payoutDueAt},#{penaltyFeeRate},#{grossFee},#{nexBurned},
               #{networkFeeRate},#{networkFeeMin},#{networkFeeMax},#{networkFee},
               #{nexFeeOffsetRate},#{feeWaived},#{actualFee},#{netReceive},
               #{policyVersion},#{useNexFeeOffset},#{complianceThresholdUsdt},
               #{lifecycleOwner},#{freezePeriod},#{routingPriority},#{k3RiskRoute},
               #{k4RiskScore},#{k4ModelVersion},#{k4AsOf},#{k4BandLowMax},#{k4BandHighMin},#{k4AutoEscalateScore},
               #{failureReason},#{previousStatus},#{submissionRiskRoute},NOW(),NOW(),0)
            """)
    int insertWithdrawal(WithdrawalWrite write);

    String WITHDRAWAL_UVT_REFUND_FACT = " " + """
            l.user_id=w.user_id AND l.asset='UVT' AND l.direction='IN'
            AND l.status IN ('SUCCESS','POSTED') AND l.is_deleted=0 AND l.amount>0
            AND ((l.biz_type='WITHDRAW_FEE_OFFSET_REFUND'
                   AND l.biz_no=CONCAT('D2-NEX-REFUND-',w.withdrawal_no))
                 OR (l.biz_type='WITHDRAW_PAYOUT_NEX_REFUND'
                     AND l.biz_no=CONCAT(w.withdrawal_no,':PAYOUT:NEX:REFUND')))
            """;

    @Select("""
            SELECT w.withdrawal_no withdrawalNo,w.amount,w.fee,w.chain,w.target_address targetAddress,
                   w.status,w.d2_hold_until holdUntil,w.d5_payout_due_at payoutDueAt,w.d2_penalty_fee_rate penaltyFeeRate,
                   w.d5_payout_attempt_no payoutAttemptNo,
                   w.d2_network_fee_rate networkFeeRate,w.d2_network_fee_min networkFeeMin,
                   w.d2_network_fee_max networkFeeMax,w.d2_network_fee networkFee,
                   w.d2_gross_fee grossFee,w.d2_nex_burned nexBurned,w.d2_fee_waived feeWaived,
                   w.d2_network_fee networkConfirmUsd,0 penaltyFee,
                   w.d2_actual_fee actualFee,w.d2_net_receive netReceive,w.created_at createdAt,w.completed_at confirmedAt,
                   w.d5_policy_version policyVersion,w.d5_use_nex_fee_offset useNexFeeOffset,
                   COALESCE(w.d2_submission_risk_route,
                   CASE WHEN UPPER(COALESCE(w.failure_reason,''))='A3_STRONG_REVIEW_THRESHOLD' THEN 'manual'
                        WHEN UPPER(COALESCE(w.d2_k3_risk_route,''))='PASS' THEN 'fast-pass'
                        WHEN UPPER(COALESCE(w.d2_k3_risk_route,''))='MANUAL' THEN 'manual'
                        ELSE LOWER(COALESCE(w.d2_k3_risk_route,'manual')) END) riskRoute,
                   'server' idSource,
                   CASE WHEN UPPER(w.status) IN ('REFUNDED','REVIEW_REJECTED','REJECTED','FAILED','TX_FAILED','TX_ORPHANED','DEAD','ADDRESS_INVALID')
                        THEN COALESCE(w.terminal_reason,w.failure_reason) ELSE NULL END terminalReason,
                   CASE WHEN UPPER(w.status) IN ('REFUNDED','REVIEW_REJECTED','REJECTED','FAILED','TX_FAILED','TX_ORPHANED','DEAD','ADDRESS_INVALID')
                        THEN w.retriable ELSE NULL END retriable,
                   COALESCE((SELECT l.amount FROM nx_wallet_ledger l WHERE """ + WITHDRAWAL_UVT_REFUND_FACT + """
                   ORDER BY l.created_at DESC,l.id DESC LIMIT 1
                   ),0) nexRefunded,
                   (SELECT MAX(l.created_at) FROM nx_wallet_ledger l WHERE """ + WITHDRAWAL_UVT_REFUND_FACT + """
                   ) nexRefundedAt
              FROM nx_withdrawal_order w
              JOIN nx_user u ON u.id=w.user_id AND u.status='ACTIVE' AND u.is_deleted=0
             WHERE w.user_id=#{userId} AND w.is_deleted=0
               AND (#{snapshotId} IS NULL OR w.id <= #{snapshotId})
             ORDER BY w.created_at DESC,w.id DESC LIMIT #{offset},#{limit}
            """)
    List<Map<String, Object>> userWithdrawalsAt(
            @Param("userId") Long userId, @Param("offset") long offset, @Param("limit") int limit,
            @Param("snapshotId") Long snapshotId);

    default List<Map<String, Object>> userWithdrawals(Long userId, long offset, int limit) {
        return userWithdrawalsAt(userId, offset, limit, null);
    }

    @Select("SELECT COALESCE(MAX(id),0) FROM nx_withdrawal_order WHERE user_id=#{userId}")
    long maxIssuedHistoryId(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM nx_withdrawal_order WHERE user_id=#{userId} AND is_deleted=0 AND id <= #{snapshotId}")
    long countUserWithdrawalsAt(@Param("userId") Long userId, @Param("snapshotId") long snapshotId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_withdrawal_order w
              JOIN nx_user u ON u.id=w.user_id AND u.status='ACTIVE' AND u.is_deleted=0
             WHERE w.user_id=#{userId} AND w.is_deleted=0
            """)
    long countUserWithdrawals(@Param("userId") Long userId);

    @Select("""
            SELECT w.withdrawal_no withdrawalNo,w.amount,w.fee,w.chain,w.target_address targetAddress,
                   w.status,w.d2_hold_until holdUntil,w.d5_payout_due_at payoutDueAt,w.d2_penalty_fee_rate penaltyFeeRate,
                   w.d5_payout_attempt_no payoutAttemptNo,
                   w.d2_network_fee_rate networkFeeRate,w.d2_network_fee_min networkFeeMin,
                   w.d2_network_fee_max networkFeeMax,w.d2_network_fee networkFee,
                   w.d2_network_fee networkConfirmUsd,0 penaltyFee,
                   w.d2_gross_fee grossFee,w.d2_nex_burned nexBurned,w.d2_fee_waived feeWaived,
                   w.d2_actual_fee actualFee,w.d2_net_receive netReceive,w.created_at createdAt,w.completed_at confirmedAt,
                   w.d5_policy_version policyVersion,w.d5_use_nex_fee_offset useNexFeeOffset,
                   COALESCE(w.d2_submission_risk_route,
                   CASE WHEN UPPER(COALESCE(w.failure_reason,''))='A3_STRONG_REVIEW_THRESHOLD' THEN 'manual'
                        WHEN UPPER(COALESCE(w.d2_k3_risk_route,''))='PASS' THEN 'fast-pass'
                        WHEN UPPER(COALESCE(w.d2_k3_risk_route,''))='MANUAL' THEN 'manual'
                        ELSE LOWER(COALESCE(w.d2_k3_risk_route,'manual')) END) riskRoute,
                   'server' idSource,
                   CASE WHEN UPPER(w.status) IN ('REFUNDED','REVIEW_REJECTED','REJECTED','FAILED','TX_FAILED','TX_ORPHANED','DEAD','ADDRESS_INVALID')
                        THEN COALESCE(w.terminal_reason,w.failure_reason) ELSE NULL END terminalReason,
                   CASE WHEN UPPER(w.status) IN ('REFUNDED','REVIEW_REJECTED','REJECTED','FAILED','TX_FAILED','TX_ORPHANED','DEAD','ADDRESS_INVALID')
                        THEN w.retriable ELSE NULL END retriable,
                   COALESCE((SELECT l.amount FROM nx_wallet_ledger l WHERE """ + WITHDRAWAL_UVT_REFUND_FACT + """
                   ORDER BY l.created_at DESC,l.id DESC LIMIT 1
                   ),0) nexRefunded,
                   (SELECT MAX(l.created_at) FROM nx_wallet_ledger l WHERE """ + WITHDRAWAL_UVT_REFUND_FACT + """
                   ) nexRefundedAt
              FROM nx_withdrawal_order w
              JOIN nx_user u ON u.id=w.user_id AND u.status='ACTIVE' AND u.is_deleted=0
             WHERE w.user_id=#{userId} AND w.withdrawal_no=#{withdrawalNo} AND w.is_deleted=0
             LIMIT 1
            """)
    Map<String, Object> userWithdrawal(@Param("userId") Long userId,
                                       @Param("withdrawalNo") String withdrawalNo);

    String WITHDRAWAL_REFUND_ORDER_KEYS = """
            <script>
            WITH refund_order_keys AS (
                SELECT w.withdrawal_no,w.user_id,w.amount,w.d2_nex_burned,w.d2_net_receive,
                       w.chain,w.target_address,w.d5_payout_attempt_no,
            """ + WithdrawalPayoutMapper.REVIEW_ORDER_KEY + """
                       AS review_key
                  FROM nx_withdrawal_order w
                 WHERE w.user_id=#{userId} AND w.is_deleted=0 AND w.asset='USDT' AND w.amount>0
            """;

    String WITHDRAWAL_REFUND_ROUND_ROWS = """
            ), refund_rounds AS (
                SELECT k.*,1 payout_attempt_no,NULL provider_cid,
                       k.withdrawal_no round_key,k.review_key review_body
                  FROM refund_order_keys k
                UNION ALL
                SELECT k.*,a.payout_attempt_no,a.provider_cid,
                       CONCAT(k.withdrawal_no,':R',a.payout_attempt_no),
                       CONCAT('R',a.payout_attempt_no,'-',k.review_key)
                  FROM refund_order_keys k
                  JOIN nx_withdrawal_cregis_attempt a ON a.withdrawal_no=k.withdrawal_no
                   AND CAST(a.withdrawal_no AS BINARY)=CAST(k.withdrawal_no AS BINARY)
                   AND a.payout_attempt_no BETWEEN 2 AND k.d5_payout_attempt_no
                   AND k.chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')
                   AND CAST(a.chain AS BINARY)=CAST(k.chain AS BINARY)
                   AND CAST(a.target_address AS BINARY)=CAST(k.target_address AS BINARY)
                   AND a.net_receive=k.d2_net_receive
            )
            """;

    String WITHDRAWAL_REFUND_ROUNDS = WITHDRAWAL_REFUND_ORDER_KEYS + " AND w.withdrawal_no IN "
            + WithdrawalPayoutMapper.WITHDRAWAL_NOS + WITHDRAWAL_REFUND_ROUND_ROWS;

    String WITHDRAWAL_REFUND_LEDGER_KEYS = """
            , refund_orders AS (
                SELECT k.*,
                       CONCAT(k.round_key,':PAYOUT:USDT:REFUND') payout_usdt_key,
                       CONCAT(k.round_key,':PAYOUT:NEX:REFUND') payout_uvt_key,
                       CONCAT('D2-REFUND-',IF(CHAR_LENGTH(k.review_body)>86,SHA2(k.review_body,256),k.review_body)) review_usdt_key,
                       CONCAT('D2-NEX-REFUND-',IF(CHAR_LENGTH(k.review_body)>82,SHA2(k.review_body,256),k.review_body)) review_uvt_key
                  FROM refund_rounds k
            )
            """;

    /** Use the later credit time when both assets were returned. */
    @Select(WITHDRAWAL_REFUND_ROUNDS + WITHDRAWAL_REFUND_LEDGER_KEYS + """
            SELECT w.withdrawal_no withdrawalNo,w.payout_attempt_no payoutAttemptNo,
                   COALESCE(payout_usdt.amount,review_usdt.amount) usdtRefunded,
                   CAST(COALESCE(payout_uvt.amount,review_uvt.amount,0) AS DECIMAL(18,6)) nexRefunded,
                   GREATEST(COALESCE(payout_usdt.created_at,review_usdt.created_at),
                            COALESCE(payout_uvt.created_at,review_uvt.created_at,
                                     payout_usdt.created_at,review_usdt.created_at)) refundedAt,
                   COALESCE(payout_uvt.created_at,review_uvt.created_at) nexRefundedAt
              FROM refund_orders w
              LEFT JOIN nx_wallet_ledger payout_usdt
                ON payout_usdt.biz_no=w.payout_usdt_key
               AND payout_usdt.asset='USDT' AND payout_usdt.direction='IN' AND payout_usdt.user_id=w.user_id
               AND payout_usdt.biz_type='WITHDRAW_PAYOUT_REFUND' AND payout_usdt.status='POSTED'
               AND payout_usdt.is_deleted=0 AND payout_usdt.amount>0
              LEFT JOIN nx_wallet_ledger payout_uvt
                ON payout_uvt.biz_no=w.payout_uvt_key
               AND payout_uvt.asset='UVT' AND payout_uvt.direction='IN' AND payout_uvt.user_id=w.user_id
               AND payout_uvt.biz_type='WITHDRAW_PAYOUT_NEX_REFUND' AND payout_uvt.status='POSTED'
               AND payout_uvt.is_deleted=0 AND payout_uvt.amount>0
              LEFT JOIN nx_wallet_ledger review_usdt
                ON review_usdt.biz_no=w.review_usdt_key
               AND review_usdt.asset='USDT' AND review_usdt.direction='IN' AND review_usdt.user_id=w.user_id
               AND review_usdt.biz_type='WITHDRAW_REFUND' AND review_usdt.status='SUCCESS'
               AND review_usdt.is_deleted=0 AND review_usdt.amount>0
              LEFT JOIN nx_wallet_ledger review_uvt
                ON review_uvt.biz_no=w.review_uvt_key
               AND review_uvt.asset='UVT' AND review_uvt.direction='IN' AND review_uvt.user_id=w.user_id
               AND review_uvt.biz_type='WITHDRAW_FEE_OFFSET_REFUND' AND review_uvt.status='SUCCESS'
               AND review_uvt.is_deleted=0 AND review_uvt.amount>0
             WHERE COALESCE(payout_usdt.amount,review_usdt.amount)=w.amount
               AND COALESCE(payout_uvt.amount,review_uvt.amount,0)=COALESCE(w.d2_nex_burned,0)
               AND (payout_usdt.id IS NULL OR review_usdt.id IS NULL)
               AND (payout_uvt.id IS NULL OR payout_usdt.id IS NOT NULL)
               AND (review_uvt.id IS NULL OR review_usdt.id IS NOT NULL)
               AND (w.payout_attempt_no=1 OR (
                    (payout_usdt.id IS NULL OR CAST(payout_usdt.biz_no AS BINARY)=CAST(w.payout_usdt_key AS BINARY))
                AND (payout_uvt.id IS NULL OR CAST(payout_uvt.biz_no AS BINARY)=CAST(w.payout_uvt_key AS BINARY))
                AND (review_usdt.id IS NULL OR CAST(review_usdt.biz_no AS BINARY)=CAST(w.review_usdt_key AS BINARY))
                AND (review_uvt.id IS NULL OR CAST(review_uvt.biz_no AS BINARY)=CAST(w.review_uvt_key AS BINARY))
                AND (payout_usdt.id IS NULL OR EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger p
                       WHERE p.withdrawal_no=w.withdrawal_no
                         AND CAST(p.withdrawal_no AS BINARY)=CAST(w.withdrawal_no AS BINARY)
                         AND p.provider_cid=w.provider_cid AND p.source='provider'
                         AND p.event_type='CALLBACK' AND p.status='FAILED'
                         AND p.amount_usdt=w.d2_net_receive AND p.txid IS NULL))))
               AND NOT EXISTS(SELECT 1 FROM nx_wallet_ledger other_credit
                 WHERE other_credit.user_id=w.user_id AND other_credit.is_deleted=0
                   AND other_credit.biz_no IN (w.payout_usdt_key,w.payout_uvt_key,w.review_usdt_key,w.review_uvt_key)
                   AND other_credit.id NOT IN (COALESCE(payout_usdt.id,0),COALESCE(payout_uvt.id,0),
                        COALESCE(review_usdt.id,0),COALESCE(review_uvt.id,0)))
               AND (review_usdt.id IS NULL OR NOT EXISTS(SELECT 1 FROM nx_withdrawal_order peer
                 WHERE peer.user_id=w.user_id AND peer.is_deleted=0 AND peer.withdrawal_no&lt;&gt;w.withdrawal_no
                   AND peer.amount=w.amount
                   AND REGEXP_REPLACE(TRIM(peer.withdrawal_no),'[^A-Za-z0-9_.-]','-') IN (w.review_key,w.review_body)))
            </script>
            """)
    List<WithdrawalRefundFact> withdrawalRefundFacts(
            @Param("userId") Long userId, @Param("withdrawalNos") List<String> withdrawalNos);

    @Select(WITHDRAWAL_REFUND_ROUNDS + """
            SELECT w.withdrawal_no withdrawalNo,w.payout_attempt_no payoutAttemptNo,
                   l.id,l.user_id userId,l.biz_no bizNo,l.biz_type bizType,l.asset,l.direction,l.amount,
                   l.balance_after balanceAfter,l.status,l.created_at createdAt,l.is_deleted isDeleted
              FROM refund_rounds w
              CROSS JOIN (SELECT ':USDT:PRINCIPAL' suffix UNION ALL SELECT ':USDT:NETWORK_FEE'
                   UNION ALL SELECT ':USDT:PENALTY_FEE' UNION ALL SELECT ':USDT:BANK_FEE'
                   UNION ALL SELECT ':NEX:OFFSET') kinds
              JOIN nx_wallet_ledger l ON l.biz_no=CONCAT(w.round_key,kinds.suffix)
             ORDER BY l.id
            </script>
            """)
    List<Map<String, Object>> withdrawalRefundDebitLedgers(
            @Param("userId") Long userId, @Param("withdrawalNos") List<String> withdrawalNos);

    /** Submission audit is immutable; do not reinterpret a historical order using today's H1 dials. */
    @Select("""
            <script>
            SELECT snapshot.withdrawalNo,
                   CASE WHEN JSON_EXTRACT(snapshot.detailJson,'$.compliance_review_required') IS NULL THEN NULL
                        ELSE JSON_UNQUOTE(JSON_EXTRACT(snapshot.detailJson,'$.compliance_review_required'))='true'
                        END complianceReviewRequired,
                   CASE WHEN JSON_EXTRACT(snapshot.detailJson,'$.compliance_hold_applies') IS NULL THEN NULL
                        ELSE JSON_UNQUOTE(JSON_EXTRACT(snapshot.detailJson,'$.compliance_hold_applies'))='true'
                        END complianceHoldApplies,
                   CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot.detailJson,'$.compliance_hold_days')) AS UNSIGNED) complianceHoldDays
              FROM (
                SELECT resource_id withdrawalNo,detail_json detailJson
                  FROM nx_audit_log
                 WHERE action='D2_WITHDRAWAL_SUBMITTED' AND resource_type='WITHDRAWAL'
                   AND user_id=#{userId} AND result='SUCCESS' AND is_deleted=0
                   AND resource_id IN
                   <foreach collection='withdrawalNos' item='withdrawalNo' open='(' separator=',' close=')'>
                     #{withdrawalNo}
                   </foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) withdrawalNo,
                       JSON_EXTRACT(cold_payload,'$.detail') detailJson
                  FROM nx_audit_log_archive
                 WHERE JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='D2_WITHDRAWAL_SUBMITTED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='WITHDRAWAL'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.userId'))=CAST(#{userId} AS CHAR)
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                   <foreach collection='withdrawalNos' item='withdrawalNo' open='(' separator=',' close=')'>
                     #{withdrawalNo}
                   </foreach>
              ) snapshot
            </script>
            """)
    List<WithdrawalComplianceSnapshot> withdrawalComplianceSnapshots(
            @Param("userId") Long userId, @Param("withdrawalNos") List<String> withdrawalNos);

    @Select("""
            SELECT COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH,u.created_at,NOW()),0) accountAgeMonths,
                   DATE_FORMAT(u.created_at,'%x-W%v') cohort
              FROM nx_user u WHERE u.id=#{userId} AND u.is_deleted=0 LIMIT 1
            """)
    Attribution attribution(@Param("userId") Long userId);

    record WalletRow(Long userId, BigDecimal usdtAvailable, BigDecimal nexAvailable,
                     BigDecimal pendingWithdraw, Long version) { }

    record PayoutAddressRow(String network, String address, LocalDateTime effectiveAt,
                            LocalDateTime nextChangeAllowedAt) { }

    record WithdrawalAttemptRow(Long userId, String idempotencyKey, String requestHash,
                                String status, String withdrawalNo) { }

    record WithdrawalComplianceSnapshot(String withdrawalNo, Boolean complianceReviewRequired,
                                        Boolean complianceHoldApplies, Integer complianceHoldDays) { }

    record WithdrawalRefundFact(String withdrawalNo, int payoutAttemptNo, BigDecimal usdtRefunded, BigDecimal nexRefunded,
                                LocalDateTime refundedAt, LocalDateTime nexRefundedAt) { }

    record WithdrawalWrite(
            Long userId, String withdrawalNo, String chain, BigDecimal amount, String targetAddress,
            LocalDateTime holdUntil, LocalDateTime payoutDueAt,
            BigDecimal networkFeeRate, BigDecimal networkFeeMin, BigDecimal networkFeeMax, BigDecimal networkFee,
            BigDecimal penaltyFeeRate, BigDecimal grossFee,
            BigDecimal nexBurned, BigDecimal nexFeeOffsetRate, BigDecimal feeWaived,
            BigDecimal actualFee, BigDecimal netReceive, String policyVersion, Boolean useNexFeeOffset,
            String idempotencyKey, BigDecimal complianceThresholdUsdt,
            String lifecycleOwner, String freezePeriod,
            String routingPriority, String k3RiskRoute,
            Integer k4RiskScore, String k4ModelVersion, LocalDateTime k4AsOf,
            Integer k4BandLowMax, Integer k4BandHighMin, Integer k4AutoEscalateScore,
            String status, String failureReason, String previousStatus, String submissionRiskRoute) { }

    record WithdrawalRiskFacts(
            String userNo,
            Integer withdrawalCount24h,
            BigDecimal withdrawalSum24h,
            Integer accountAgeDays,
            String addressReputation,
            Integer k4RiskScore,
            String k4ModelVersion,
            LocalDateTime k4AsOf,
            Integer k4BandLowMax,
            Integer k4BandHighMin,
            Integer k4AutoEscalateScore) { }

    record Attribution(String phase, Integer accountAgeMonths, String cohort) { }
}
