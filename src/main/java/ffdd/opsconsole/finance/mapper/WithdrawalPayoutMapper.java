package ffdd.opsconsole.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.MapKey;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WithdrawalPayoutMapper extends BaseMapper<Object> {

    String PROVIDER_OBSERVATION_STATE = """
            CASE WHEN status='FROZEN' AND c2_frozen_by_user_status=1 AND d5_payout_source='provider'
                 AND c2_previous_status IN ('SENT','TX_ORPHANED','PROCESSING','DEAD')
                 THEN c2_previous_status ELSE status END
            """;

    @Select("SELECT config_value FROM nx_config_item WHERE config_key=#{key} AND is_deleted=0 AND status=1 FOR SHARE")
    String lockNetworkPayoutEnabled(@Param("key") String key);

    @Select("SELECT CASE WHEN is_deleted=0 THEN setting_value END FROM nx_emergency_control_setting WHERE setting_key=#{key} FOR SHARE")
    String lockWithdrawalSwitch(@Param("key") String key);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} FOR UPDATE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long lockCashCustomer(@Param("userId") Long userId);

    @Select("""
            SELECT status,d2_lifecycle_owner lifecycleOwner,created_at createdAt,d2_hold_until holdUntil,
                   d5_payout_source payoutSource,d5_provider_cid providerCid,
                   h1_compliance_threshold_usdt complianceThresholdUsdt
              FROM nx_withdrawal_order
             WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0 FOR UPDATE
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    ComplianceDispatchState lockComplianceDispatchState(@Param("withdrawalNo") String withdrawalNo);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status=CASE WHEN #{holdUntil}>#{now} THEN 'EXTENDED_HOLD' ELSE 'REVIEW_PENDING' END,
                   d2_hold_until=CASE WHEN #{holdUntil}>#{now} THEN #{holdUntil} ELSE NULL END,
                   d2_lifecycle_owner=CASE WHEN #{holdUntil}>#{now} THEN 'H1_COMPLIANCE_HOLD' ELSE NULL END,
                   d2_previous_status=CASE WHEN #{holdUntil}>#{now} THEN 'REVIEW_PENDING' ELSE NULL END,
                   d2_freeze_period=NULL,d2_version=d2_version+1,
                   failure_reason='H1_COMPLIANCE_REVIEW_REQUIRED',next_broadcast_at=NULL,
                   d5_payout_lease_until=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND status='REVIEW_PASSED' AND is_deleted=0
               AND chain IN ('USDT-BEP20','USDT-ERC20','USDT-TRC20') AND d5_payout_source IS NULL AND d5_provider_cid IS NULL
            """)
    int returnToComplianceReview(@Param("withdrawalNo") String withdrawalNo,
                                 @Param("holdUntil") LocalDateTime holdUntil, @Param("now") LocalDateTime now);

    record ComplianceDispatchState(String status, String lifecycleOwner, LocalDateTime createdAt,LocalDateTime holdUntil,
                                   String payoutSource, Long providerCid, BigDecimal complianceThresholdUsdt) { }

    String WITHDRAWAL_NOS = """
            <foreach collection="withdrawalNos" item="no" open="(" separator="," close=")">#{no}</foreach>
            """;
    String ROUND_WALLET_KEY = "IF(w.d5_payout_attempt_no=1,w.withdrawal_no,CONCAT(w.withdrawal_no,':R',w.d5_payout_attempt_no))";
    String REVIEW_ORDER_KEY = "REGEXP_REPLACE(TRIM(w.withdrawal_no),'[^A-Za-z0-9_.-]','-')";
    String ROUND_REVIEW_KEY = "IF(w.d5_payout_attempt_no=1," + REVIEW_ORDER_KEY
            + ",CONCAT('R',w.d5_payout_attempt_no,'-'," + REVIEW_ORDER_KEY + "))";
    String ROUND_REFUND_KEYS = "CONCAT(" + ROUND_WALLET_KEY + ",':PAYOUT:USDT:REFUND'),CONCAT("
            + ROUND_WALLET_KEY + ",':PAYOUT:NEX:REFUND')";
    String ROUND_REVIEW_REFUND_KEYS = "CONCAT('D2-REFUND-'," + ROUND_REVIEW_KEY + "),CONCAT('D2-NEX-REFUND-',"
            + ROUND_REVIEW_KEY + "),CONCAT('D2-REFUND-',SHA2(" + ROUND_REVIEW_KEY
            + ",256)),CONCAT('D2-NEX-REFUND-',SHA2(" + ROUND_REVIEW_KEY + ",256))";
    String FUND_ORDER_COLUMNS = """
            SELECT o.id,o.withdrawal_no withdrawalNo,o.user_id userId,o.asset,o.chain,o.amount,
                   o.d2_net_receive netReceive,o.d2_actual_fee actualFee,o.d2_network_fee networkFee,
                   o.d2_nex_burned nexBurned,o.d2_idempotency_key idempotencyKey,o.status,
                   o.chain_tx_hash chainTxHash,o.created_at createdAt,o.completed_at completedAt,
                   o.failed_at failedAt,CAST(o.d5_provider_cid AS CHAR) providerCid,o.d5_payout_source payoutSource,
                   u.sandbox userSandbox,u.is_deleted userDeleted,
                   a.user_id attemptUserId,a.idempotency_key attemptKey,a.request_hash attemptHash,
                   a.status attemptStatus,a.withdrawal_no attemptWithdrawalNo,a.created_at attemptCreatedAt
            """;
    String FUND_ORDER_FROM = """
              FROM nx_withdrawal_order o JOIN nx_user u ON u.id=o.user_id
              LEFT JOIN nx_withdrawal_attempt_control a ON a.user_id=o.user_id
                   AND a.idempotency_key=o.d2_idempotency_key
            """;
    String FUND_ORDER = FUND_ORDER_COLUMNS + FUND_ORDER_FROM;
    @Select(FUND_ORDER + " WHERE o.withdrawal_no=#{withdrawalNo} AND o.is_deleted=0 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Map<String,Object> fundOrder(@Param("withdrawalNo") String withdrawalNo);

    @Select(FUND_ORDER_COLUMNS + ",o.d5_payout_attempt_no payoutAttemptNo " + FUND_ORDER_FROM
            + " WHERE o.withdrawal_no=#{withdrawalNo} AND o.is_deleted=0 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Map<String,Object> fundRoundOrder(@Param("withdrawalNo") String withdrawalNo);

    @Select("""
            <script>
            SELECT EXISTS(SELECT 1 FROM nx_support_fund_operation WHERE op_key IN (#{confirmKey},#{returnKey})
                    <if test="locking">FOR SHARE</if>)
                OR EXISTS(SELECT 1 FROM nx_wallet_ledger WHERE biz_no IN (
                    CONCAT(#{roundKey},':PAYOUT:USDT:REFUND'), CONCAT(#{roundKey},':PAYOUT:NEX:REFUND'),
                    CONCAT('D2-REFUND-',IF(CHAR_LENGTH(#{reviewKey})>86,SHA2(#{reviewKey},256),#{reviewKey})),
                    CONCAT('D2-NEX-REFUND-',IF(CHAR_LENGTH(#{reviewKey})>82,SHA2(#{reviewKey},256),#{reviewKey}))
                ) <if test="locking">FOR SHARE</if>)
                OR EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger WHERE withdrawal_no=#{withdrawalNo}
                    AND provider_cid=CAST(#{providerCid} AS SIGNED) AND source='provider' AND event_type='CALLBACK'
                    AND status IN ('CONFIRMED','FAILED') <if test="locking">FOR SHARE</if>)
            </script>
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    boolean fundRoundAlreadySettled(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") String providerCid,
                                    @Param("roundKey") String roundKey, @Param("reviewKey") String reviewKey,
                                    @Param("confirmKey") String confirmKey, @Param("returnKey") String returnKey,
                                    @Param("locking") boolean locking);

    @Select("<script>" + FUND_ORDER_COLUMNS + ",o.d5_payout_attempt_no payoutAttemptNo " + FUND_ORDER_FROM
            + " WHERE o.is_deleted=0 AND o.withdrawal_no IN " + WITHDRAWAL_NOS + "</script>")
    @MapKey("withdrawalNo")
    Map<String,Map<String,Object>> readFundOrders(@Param("withdrawalNos") List<String> withdrawalNos);

    String FUND_RESERVATION_LEDGERS = """
            SELECT id,user_id userId,biz_no bizNo,biz_type bizType,asset,direction,amount,
                   balance_after balanceAfter,status,created_at createdAt,is_deleted isDeleted
              FROM nx_wallet_ledger
             WHERE biz_no IN (CONCAT(#{withdrawalNo},':USDT:PRINCIPAL'),CONCAT(#{withdrawalNo},':USDT:NETWORK_FEE'),
                   CONCAT(#{withdrawalNo},':USDT:PENALTY_FEE'),CONCAT(#{withdrawalNo},':USDT:BANK_FEE'),
                   CONCAT(#{withdrawalNo},':NEX:OFFSET')) ORDER BY id
            """;
    @Select(FUND_RESERVATION_LEDGERS + " FOR SHARE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    List<java.util.Map<String,Object>> fundReservationLedgers(@Param("withdrawalNo") String withdrawalNo);

    @Select(FUND_RESERVATION_LEDGERS)
    List<Map<String,Object>> readRoundReservationLedgers(@Param("withdrawalNo") String roundKey);

    String FUND_RESERVATION_LEDGER_ROWS = """
            SELECT w.withdrawal_no withdrawalNo,l.id,l.user_id userId,l.biz_no bizNo,l.biz_type bizType,
                   l.asset,l.direction,l.amount,l.balance_after balanceAfter,l.status,l.created_at createdAt,l.is_deleted isDeleted
              FROM nx_withdrawal_order w
              CROSS JOIN (SELECT ':USDT:PRINCIPAL' suffix UNION ALL SELECT ':USDT:NETWORK_FEE'
                   UNION ALL SELECT ':USDT:PENALTY_FEE' UNION ALL SELECT ':USDT:BANK_FEE'
                   UNION ALL SELECT ':NEX:OFFSET') kinds
              JOIN nx_wallet_ledger l ON l.biz_no=CONCAT(w.withdrawal_no,kinds.suffix)
            """;
    @Select("<script>" + FUND_RESERVATION_LEDGER_ROWS + " WHERE w.withdrawal_no IN "
            + WITHDRAWAL_NOS + " ORDER BY l.id </script>")
    List<Map<String,Object>> readFundReservationLedgers(@Param("withdrawalNos") List<String> withdrawalNos);

    String FUND_BANK_RESERVATION = """
            SELECT p.withdrawal_no withdrawalNo,p.user_id userId,p.quote_no quoteNo,p.state,
                   q.amount_usdt amount,q.fee_usdt fee,q.net_usdt net,q.created_at quoteCreatedAt,
                   p.created_at createdAt,q.beneficiary_no beneficiaryNo,q.d7_version d7Version,q.d5_version d5Version
              FROM nx_hdpay_payout p JOIN nx_bank_payout_quote q ON q.quote_no=p.quote_no AND q.user_id=p.user_id
                   AND q.withdrawal_no=p.withdrawal_no
            """;
    @Select(FUND_BANK_RESERVATION + " WHERE p.withdrawal_no=#{withdrawalNo} FOR SHARE")
    java.util.Map<String,Object> fundBankReservation(@Param("withdrawalNo") String withdrawalNo);

    @Select("<script>" + FUND_BANK_RESERVATION + " WHERE p.withdrawal_no IN " + WITHDRAWAL_NOS + "</script>")
    @MapKey("withdrawalNo")
    Map<String,Map<String,Object>> readFundBankReservations(@Param("withdrawalNos") List<String> withdrawalNos);

    @Select("""
            SELECT id,user_id userId,actor_id actorId,actor_type actorType,result,detail_json detailJson,created_at createdAt
              FROM nx_audit_log WHERE action='D2_WITHDRAWAL_SUBMITTED' AND resource_type='WITHDRAWAL'
                   AND resource_id=#{withdrawalNo} AND biz_no=#{withdrawalNo} AND is_deleted=0 ORDER BY id FOR SHARE
            """)
    List<java.util.Map<String,Object>> fundSubmissionAudits(@Param("withdrawalNo") String withdrawalNo);

    @Select("""
            <script>
            SELECT w.withdrawal_no withdrawalNo,a.id,a.user_id userId,a.actor_id actorId,a.actor_type actorType,
                   a.result,a.detail_json detailJson,a.created_at createdAt
              FROM nx_withdrawal_order w
              JOIN nx_audit_log a ON a.resource_id=w.withdrawal_no AND a.biz_no=w.withdrawal_no
             WHERE a.action='D2_WITHDRAWAL_SUBMITTED' AND a.resource_type='WITHDRAWAL' AND a.is_deleted=0
               AND w.withdrawal_no IN
            """ + WITHDRAWAL_NOS + " ORDER BY a.id </script>")
    List<Map<String,Object>> readFundSubmissionAudits(@Param("withdrawalNos") List<String> withdrawalNos);

    String FROZEN_FACTS_SHARE = "<if test=\"locking\"> FOR SHARE </if>";
    String PROVIDER_LEDGER_COUNTER_EVIDENCE = """
            SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
              AND l.provider_cid=w.d5_provider_cid AND l.source='provider'
              AND (l.status='PROVIDER_6' OR l.event_type='AMBIGUOUS_CALLBACK' OR NULLIF(TRIM(l.txid),'') IS NOT NULL)
            """;
    String PROVIDER_INBOX_COUNTER_EVIDENCE = """
            SELECT 1 FROM nx_withdrawal_payout_callback_inbox i WHERE i.withdrawal_no=w.withdrawal_no
              AND i.provider_cid=w.d5_provider_cid
              AND (i.payout_attempt_no=w.d5_payout_attempt_no OR (i.payout_attempt_no IS NULL AND w.d5_payout_attempt_no=1))
              AND (i.provider_status IN (6,7) OR NULLIF(TRIM(i.txid),'') IS NOT NULL)
            """;
    String SIGNED_PROVIDER_CONFLICT = """
            EXISTS(SELECT 1 FROM nx_withdrawal_payout_callback_inbox f WHERE f.withdrawal_no=w.withdrawal_no
              AND f.provider_cid=w.d5_provider_cid
              AND (f.payout_attempt_no=w.d5_payout_attempt_no OR (f.payout_attempt_no IS NULL AND w.d5_payout_attempt_no=1))
              AND (f.provider_status=7 OR (f.provider_status IN (2,3,4)
                AND (NULLIF(TRIM(w.chain_tx_hash),'') IS NOT NULL OR EXISTS(
            """ + PROVIDER_LEDGER_COUNTER_EVIDENCE + FROZEN_FACTS_SHARE + ") OR EXISTS("
            + PROVIDER_INBOX_COUNTER_EVIDENCE + FROZEN_FACTS_SHARE + "))))" + FROZEN_FACTS_SHARE + ")";
    String REVIEW_PROVIDER_CONFLICT = """
            (EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
              AND l.source='provider' AND l.provider_cid=w.d5_provider_cid AND l.event_type='AMBIGUOUS_CALLBACK'
            """ + FROZEN_FACTS_SHARE + ") OR " + SIGNED_PROVIDER_CONFLICT + ")";
    // CID zero was used when the create response did not supply a CID. Later-round event IDs encode the round.
    String CURRENT_UNKNOWN_SUBMISSION = """
            l.event_type='SUBMISSION_UNKNOWN' AND (
              (w.d5_payout_attempt_no=1 AND l.provider_cid=0) OR l.provider_cid=w.d5_provider_cid
              OR (w.d5_payout_attempt_no>1 AND l.provider_cid=0 AND l.event_no=CONCAT('ORPH-',LEFT(SHA2(CONCAT(
                  w.withdrawal_no,'|',w.d5_payout_attempt_no,'|0|provider|ORPHANED|',w.last_broadcast_error),256),48))))
            """;
    String REVIEW_UNKNOWN_SUBMISSION = """
            EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
              AND l.source='provider' AND
            """ + CURRENT_UNKNOWN_SUBMISSION + FROZEN_FACTS_SHARE + ")";

    String FROZEN_REFUND_FACTS = """
            <script>
            <bind name="locking" value="_parameter.containsKey('confirmKey')"/>
            SELECT w.withdrawal_no withdrawalNo,w.user_id userId,w.status,w.chain,w.asset,
                   w.d5_payout_source payoutSource,w.d5_provider_cid providerCid,
                   w.c2_frozen_by_user_status frozenByAccount,
                   w.c2_previous_status accountPreviousStatus,w.d2_previous_status reviewPreviousStatus,
                   w.chain_broadcast_attempts attempts,w.chain_tx_hash txid,w.chain_submitted_at submittedAt,
                   w.completed_at completedAt,w.failed_at failedAt,w.broadcast_dead_at broadcastDeadAt,
                   w.d5_payout_lease_until payoutLeaseUntil,
                   w.failure_reason failureReason,w.d2_pre_freeze_reason preFreezeReason,w.last_broadcast_error lastBroadcastError,
            """ + REVIEW_PROVIDER_CONFLICT + " providerConflict," + REVIEW_UNKNOWN_SUBMISSION + " unknownSubmission," + """
                   EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
                     AND (w.d5_payout_attempt_no=1 OR l.provider_cid=w.d5_provider_cid OR (
            """ + CURRENT_UNKNOWN_SUBMISSION + "))" + FROZEN_FACTS_SHARE + """
                   ) payoutLedger,
                   (EXISTS(SELECT 1 FROM nx_withdrawal_payout_callback_inbox i WHERE i.withdrawal_no=w.withdrawal_no
                      AND (i.payout_attempt_no=w.d5_payout_attempt_no OR (i.payout_attempt_no IS NULL AND w.d5_payout_attempt_no=1))
            """ + FROZEN_FACTS_SHARE + """
                   )
                       OR (w.chain='BANK-VND' AND EXISTS(SELECT 1 FROM nx_hdpay_payout_callback b
                           WHERE b.withdrawal_no=w.withdrawal_no
            """ + FROZEN_FACTS_SHARE + """
                   ))) payoutCallback,
                   EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.biz_no IN (
            """ + ROUND_REVIEW_REFUND_KEYS + "," + ROUND_REFUND_KEYS + ")" + FROZEN_FACTS_SHARE + """
                   ) refundLedger,
                   EXISTS(SELECT 1 FROM nx_support_fund_operation f WHERE f.op_key IN (
                     <choose>
                       <when test="locking">#{confirmKey},#{returnKey}</when>
                       <otherwise>
            """ + "CONCAT('WITHDRAWAL:CONFIRM:',SHA2(CONVERT(" + ROUND_WALLET_KEY + " USING utf8mb4),256)),"
            + "CONCAT('WITHDRAWAL:RETURN:',SHA2(CONVERT(" + ROUND_WALLET_KEY + " USING utf8mb4),256))" + """
                       </otherwise>
                     </choose>)
            """ + FROZEN_FACTS_SHARE + """
                   ) settledFund
              FROM nx_withdrawal_order w
             WHERE w.is_deleted=0
            """;
    @Select(FROZEN_REFUND_FACTS + " AND w.withdrawal_no=#{withdrawalNo} FOR UPDATE </script>")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    FrozenRefundFacts lockFrozenRefundFacts(@Param("withdrawalNo") String withdrawalNo,
                                            @Param("confirmKey") String confirmKey, @Param("returnKey") String returnKey);

    @Select(FROZEN_REFUND_FACTS + " AND w.withdrawal_no IN " + WITHDRAWAL_NOS + "</script>")
    @MapKey("withdrawalNo")
    Map<String,FrozenRefundFacts> readFrozenRefundFacts(@Param("withdrawalNos") List<String> withdrawalNos);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='REFUNDED',failure_reason=#{reason},c2_frozen_by_user_status=0,c2_previous_status=NULL,
                   d2_hold_until=NULL,d2_lifecycle_owner=NULL,d2_freeze_period=NULL,d2_previous_status=NULL,
                   d2_pre_freeze_reason=NULL,next_broadcast_at=NULL,d5_payout_lease_until=NULL,
                   d2_version=d2_version+1,updated_at=CURRENT_TIMESTAMP
             WHERE withdrawal_no=#{withdrawalNo} AND user_id=#{userId} AND status='FROZEN' AND is_deleted=0
            """)
    int closeFrozenRefund(@Param("withdrawalNo") String withdrawalNo, @Param("userId") Long userId,
                          @Param("reason") String reason);

    record FrozenRefundFacts(String withdrawalNo, Long userId, String status, String chain, String asset, String payoutSource,
                             Long providerCid, boolean frozenByAccount, String accountPreviousStatus, String reviewPreviousStatus,
                             Integer attempts, String txid, LocalDateTime submittedAt, LocalDateTime completedAt,
                             LocalDateTime failedAt, LocalDateTime broadcastDeadAt,
                             LocalDateTime payoutLeaseUntil, String failureReason, String preFreezeReason,
                             String lastBroadcastError, boolean providerConflict, boolean unknownSubmission,
                             boolean payoutLedger, boolean payoutCallback,
                             boolean refundLedger, boolean settledFund) {}

    @Select("""
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
                   CASE WHEN status='FROZEN' AND c2_frozen_by_user_status=1 AND d5_payout_source='provider'
                        AND c2_previous_status IN ('SENT','TX_ORPHANED','PROCESSING') THEN c2_previous_status ELSE status END AS status,
                   d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)) providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
             FROM nx_withdrawal_order
             WHERE is_deleted=0
               AND chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')
               AND EXISTS (
                   SELECT 1 FROM nx_user u
                    WHERE u.id=nx_withdrawal_order.user_id
                      AND u.is_deleted=0 AND u.sandbox=0 AND u.status='ACTIVE'
               )
               AND status='REVIEW_PASSED' AND (next_broadcast_at IS NULL OR next_broadcast_at<=#{now})
             ORDER BY COALESCE(d5_payout_due_at,created_at),id LIMIT #{limit}
            """)
    List<PayoutRow> claimable(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("""
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
                   CASE WHEN status='FROZEN' AND c2_frozen_by_user_status=1 AND d5_payout_source='provider'
                        AND c2_previous_status IN ('SENT','TX_ORPHANED','PROCESSING') THEN c2_previous_status ELSE status END AS status,
                   d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)) providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order
             WHERE is_deleted=0
               AND chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')
               AND EXISTS (
                   SELECT 1 FROM nx_user u
                    WHERE u.id=nx_withdrawal_order.user_id
                      AND u.is_deleted=0 AND u.sandbox=0
               )
               AND ((status='REVIEW_PASSED' AND (next_broadcast_at IS NULL OR next_broadcast_at<=#{now}))
                 OR (status='PROCESSING' AND d5_payout_lease_until<=#{now}))
             ORDER BY COALESCE(d5_payout_due_at,created_at),id LIMIT #{limit}
            """)
    List<PayoutRow> claimableDevelopment(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("""
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
                   CASE WHEN status='FROZEN' AND c2_frozen_by_user_status=1 AND d5_payout_source='provider'
                        AND c2_previous_status IN ('SENT','TX_ORPHANED','PROCESSING') THEN c2_previous_status ELSE status END AS status,
                   d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   d5_provider_idempotency_key providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order
             WHERE status='SENT' AND d5_payout_source='mock' AND completed_at IS NULL
               AND d5_provider_cid IS NOT NULL AND is_deleted=0
             ORDER BY chain_submitted_at,id LIMIT #{limit}
            """)
    List<PayoutRow> incompleteSandboxSubmissions(@Param("limit") int limit);

    @Select("""
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
            """ + PROVIDER_OBSERVATION_STATE + """
                   AS status,d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)) providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order
             WHERE (status IN ('SENT','TX_ORPHANED') OR (status='DEAD' AND chain='USDT-ERC20')
                 OR (status='FROZEN' AND c2_frozen_by_user_status=1 AND (
                    c2_previous_status IN ('SENT','TX_ORPHANED') OR (c2_previous_status='DEAD' AND chain='USDT-ERC20'))))
               AND d5_payout_source='provider' AND completed_at IS NULL
               AND d5_provider_cid IS NOT NULL AND is_deleted=0
               AND withdrawal_no>#{afterWithdrawalNo}
             ORDER BY withdrawal_no LIMIT #{limit}
            """)
    List<PayoutRow> incompleteProviderSubmissions(@Param("afterWithdrawalNo") String afterWithdrawalNo,
                                                @Param("limit") int limit);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='PROCESSING',d5_payout_lease_until=#{leaseUntil},
                   d5_provider_idempotency_key=COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)),
                   chain_broadcast_attempts=chain_broadcast_attempts+1,
                   last_broadcast_error=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0
               AND chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=nx_withdrawal_order.user_id
                           AND u.is_deleted=0 AND u.sandbox=0 AND u.status='ACTIVE')
               AND ((status='REVIEW_PASSED' AND (next_broadcast_at IS NULL OR next_broadcast_at<=#{now}))
                 OR (status='PROCESSING' AND d5_payout_lease_until<=#{now}))
            """)
    int claim(@Param("withdrawalNo") String withdrawalNo, @Param("now") LocalDateTime now,
              @Param("leaseUntil") LocalDateTime leaseUntil);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='PROCESSING',d5_payout_lease_until=#{leaseUntil},
                   d5_provider_idempotency_key=COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)),
                   chain_broadcast_attempts=chain_broadcast_attempts+1,
                   last_broadcast_error=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0
               AND chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=nx_withdrawal_order.user_id
                           AND u.is_deleted=0 AND u.sandbox=0 AND u.status='ACTIVE')
               AND status='REVIEW_PASSED' AND (next_broadcast_at IS NULL OR next_broadcast_at<=#{now})
               AND d5_payout_source IS NULL AND d5_provider_cid IS NULL
            """)
    int claimNewPayout(@Param("withdrawalNo") String withdrawalNo, @Param("now") LocalDateTime now,
                       @Param("leaseUntil") LocalDateTime leaseUntil);

    @Update("""
            UPDATE nx_withdrawal_order SET d5_payout_source='provider',updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND status='PROCESSING' AND is_deleted=0
               AND d5_provider_cid IS NULL AND d5_payout_source IS NULL
                AND EXISTS(SELECT 1 FROM nx_user u WHERE u.id=nx_withdrawal_order.user_id AND u.status='ACTIVE' AND u.is_deleted=0)
            """)
    int markProviderIntent(@Param("withdrawalNo") String withdrawalNo,@Param("now") LocalDateTime now);

    @Select("SELECT d5_payout_source FROM nx_withdrawal_order WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    String lockPayoutSource(@Param("withdrawalNo") String withdrawalNo);

    @Select("SELECT d2_k4_risk_score FROM nx_withdrawal_order WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0")
    Integer payoutRiskScore(@Param("withdrawalNo") String withdrawalNo);

    @Select("""
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
                   CASE WHEN status='FROZEN' AND c2_frozen_by_user_status=1 AND d5_payout_source='provider'
                        AND c2_previous_status IN ('SENT','TX_ORPHANED','PROCESSING') THEN c2_previous_status ELSE status END AS status,
                   d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)) providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order
             WHERE (status='PROCESSING' OR (status='FROZEN' AND c2_frozen_by_user_status=1
                    AND c2_previous_status='PROCESSING')) AND d5_payout_lease_until<=#{now} AND is_deleted=0
               AND chain IN ('USDT-BEP20','USDT-ERC20','USDT-TRC20') AND (d5_payout_source IS NULL OR d5_payout_source='provider')
             ORDER BY id LIMIT #{limit}
            """)
    List<PayoutRow> expiredProviderAttempts(@Param("now") LocalDateTime now, @Param("limit") int limit);

    String PAYOUT_PROJECTION = """
            SELECT withdrawal_no withdrawalNo,user_id userId,chain,target_address targetAddress,
                   amount,d2_net_receive netReceive,d2_nex_burned nexBurned,
            """ + PROVIDER_OBSERVATION_STATE + """
                   AS status,d5_payout_due_at payoutDueAt,d5_provider_cid providerCid,
                   COALESCE(d5_provider_idempotency_key,IF(d5_payout_attempt_no=1,withdrawal_no,NULL)) providerIdempotencyKey,
                   d5_payout_source payoutSource,chain_broadcast_attempts attempts,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order
            """;

    @Select(PAYOUT_PROJECTION + " WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0 LIMIT 1")
    PayoutRow payout(@Param("withdrawalNo") String withdrawalNo);

    @Select(PAYOUT_PROJECTION + " WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0 LIMIT 1 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    PayoutRow lockPayout(@Param("withdrawalNo") String withdrawalNo);

    @Select(PAYOUT_PROJECTION + """
             WHERE d5_provider_idempotency_key=#{providerIdempotencyKey}
               AND BINARY d5_provider_idempotency_key=BINARY #{providerIdempotencyKey}
               AND d5_payout_attempt_no=1 AND is_deleted=0
               AND NOT EXISTS (SELECT 1 FROM nx_withdrawal_cregis_attempt a
                 WHERE a.withdrawal_no=nx_withdrawal_order.withdrawal_no AND a.payout_attempt_no=1
                   AND a.provider_request_key<>#{providerIdempotencyKey})
             LIMIT 1
            """)
    PayoutRow payoutByProviderKey(@Param("providerIdempotencyKey") String providerIdempotencyKey);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='SENT',d5_provider_cid=#{providerCid},d5_payout_source=#{source},
                   d5_payout_lease_until=NULL,chain_submitted_at=#{now},next_broadcast_at=NULL,
                   failure_reason=NULL,c2_frozen_by_user_status=0,c2_previous_status=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND (status='PROCESSING' OR (status='FROZEN'
                AND c2_frozen_by_user_status=1 AND c2_previous_status='PROCESSING'
                AND d5_payout_source='provider' AND #{source}='provider')) AND is_deleted=0
            """)
    int markSubmitted(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") long providerCid,
                      @Param("source") String source, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='REVIEW_PASSED',d5_payout_lease_until=NULL,
                   d5_payout_source=NULL,d5_provider_cid=NULL,
                   next_broadcast_at=DATE_ADD(#{now},INTERVAL 5 MINUTE),
                   last_broadcast_error=#{error},failure_reason=#{error},updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND status='PROCESSING' AND is_deleted=0
            """)
    int releaseRetry(@Param("withdrawalNo") String withdrawalNo, @Param("error") String error,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='TX_ORPHANED',d5_payout_lease_until=NULL,d5_provider_cid=#{providerCid},
                   d5_payout_source=#{source},last_broadcast_error=#{error},failure_reason=#{error},
                    c2_frozen_by_user_status=0,c2_previous_status=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND (status='PROCESSING' OR (status='FROZEN'
                AND c2_frozen_by_user_status=1 AND c2_previous_status='PROCESSING')) AND is_deleted=0
            """)
    int markOrphaned(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") Long providerCid,
                     @Param("source") String source, @Param("error") String error,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status=#{status},chain_tx_hash=#{txid},completed_at=CASE WHEN #{status}='CONFIRMED' THEN #{now} ELSE completed_at END,
                   failed_at=CASE WHEN #{status}='FAILED' THEN #{now} ELSE failed_at END,
                   failure_reason=#{failureReason},d5_payout_lease_until=NULL,c2_frozen_by_user_status=0,c2_previous_status=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND (status='SENT' OR (status='FROZEN'
                    AND c2_frozen_by_user_status=1 AND c2_previous_status='SENT' AND d5_payout_source='provider')
                 OR (#{status}='CONFIRMED' AND d5_payout_source='provider' AND
                     (status='TX_ORPHANED' OR (status='FROZEN' AND c2_frozen_by_user_status=1
                                               AND c2_previous_status='TX_ORPHANED'))))
                AND d5_provider_cid=#{providerCid}
               AND is_deleted=0
            """)
    int terminalOrder(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") long providerCid,
                      @Param("status") String status, @Param("txid") String txid,
                      @Param("failureReason") String failureReason, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status='TX_ORPHANED',c2_frozen_by_user_status=0,c2_previous_status=NULL,
                    failure_reason=#{error},last_broadcast_error=#{error},updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND (status IN ('SENT','TX_ORPHANED') OR (status='FROZEN'
                    AND c2_frozen_by_user_status=1 AND c2_previous_status IN ('SENT','TX_ORPHANED')))
                AND d5_provider_cid=#{providerCid} AND d5_payout_source='provider'
               AND is_deleted=0
            """)
    int holdAmbiguousCallback(@Param("withdrawalNo") String withdrawalNo,
                              @Param("providerCid") long providerCid,
                              @Param("error") String error, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_withdrawal_order
               SET status=IF(#{retainedReason} IS NULL,'SENT','TX_ORPHANED'),c2_frozen_by_user_status=0,c2_previous_status=NULL,
                    d5_provider_cid=#{providerCid},d5_payout_source='provider',
                   d5_provider_idempotency_key=COALESCE(d5_provider_idempotency_key,withdrawal_no),
                   d5_payout_lease_until=NULL,chain_submitted_at=COALESCE(chain_submitted_at,#{now}),
                   failure_reason=#{retainedReason},last_broadcast_error=#{retainedReason},updated_at=#{now}
             WHERE withdrawal_no=#{withdrawalNo} AND (status IN ('PROCESSING','TX_ORPHANED')
                OR (status='DEAD' AND chain='USDT-ERC20')
                OR (status='FROZEN' AND c2_frozen_by_user_status=1 AND (c2_previous_status IN ('PROCESSING','TX_ORPHANED')
                    OR (c2_previous_status='DEAD' AND chain='USDT-ERC20'))))
               AND (d5_payout_source IS NULL OR d5_payout_source='provider')
               AND (d5_provider_cid IS NULL OR d5_provider_cid=#{providerCid})
               AND (d5_provider_idempotency_key=#{providerKey} OR (d5_payout_attempt_no=1 AND d5_provider_idempotency_key IS NULL
                    AND withdrawal_no=#{providerKey} AND d5_payout_source='provider' AND d5_provider_cid=#{providerCid}))
               AND is_deleted=0
            """)
    int recoverProviderIdentity(@Param("withdrawalNo") String withdrawalNo,
                                @Param("providerCid") long providerCid,
                                @Param("providerKey") String providerKey,
                                @Param("retainedReason") String retainedReason,
                                @Param("now") LocalDateTime now);

    default int recoverOrphanToSent(String withdrawalNo, long providerCid, String providerKey, LocalDateTime now) {
        return recoverProviderIdentity(withdrawalNo, providerCid, providerKey, null, now);
    }

    @Update("""
            UPDATE nx_user_wallet SET pending_withdraw=pending_withdraw-#{amount},version=version+1,updated_at=#{now}
             WHERE user_id=#{userId} AND is_deleted=0 AND pending_withdraw>=#{amount}
            """)
    int settlePending(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available=usdt_available+#{amount},nex_available=nex_available+#{nexBurned},
                   pending_withdraw=pending_withdraw-#{amount},version=version+1,updated_at=#{now}
             WHERE user_id=#{userId} AND is_deleted=0 AND pending_withdraw>=#{amount}
            """)
    int refundPending(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                      @Param("nexBurned") BigDecimal nexBurned, @Param("now") LocalDateTime now);

    @Insert("""
            INSERT IGNORE INTO nx_withdrawal_payout_ledger
              (event_no,withdrawal_no,provider_cid,event_type,status,source,amount_usdt,txid,payload_hash,created_at)
            VALUES (#{eventNo},#{withdrawalNo},#{providerCid},#{eventType},#{status},#{source},#{amount},#{txid},#{payloadHash},#{now})
            """)
    int insertPayoutLedger(@Param("eventNo") String eventNo, @Param("withdrawalNo") String withdrawalNo,
                           @Param("providerCid") long providerCid, @Param("eventType") String eventType,
                           @Param("status") String status, @Param("source") String source,
                           @Param("amount") BigDecimal amount, @Param("txid") String txid,
                           @Param("payloadHash") String payloadHash, @Param("now") LocalDateTime now);

    @Select("SELECT payload_hash FROM nx_withdrawal_payout_ledger WHERE event_no=#{eventNo} LIMIT 1")
    String payoutLedgerPayloadHash(@Param("eventNo") String eventNo);

    String POSTED_PAYOUT_USDT_REFUND = """
            EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.biz_no=CONCAT(
            """ + ROUND_WALLET_KEY + """
                ,':PAYOUT:USDT:REFUND')
                AND r.user_id=w.user_id AND r.biz_type='WITHDRAW_PAYOUT_REFUND' AND r.asset='USDT'
                AND r.direction='IN' AND r.amount=w.amount AND r.status='POSTED' AND r.is_deleted=0)
            """;
    String POSTED_PAYOUT_UVT_REFUND = """
            (COALESCE(w.d2_nex_burned,0)=0 OR (w.d2_nex_burned>0 AND EXISTS(SELECT 1 FROM nx_wallet_ledger r
                WHERE r.biz_no=CONCAT(
            """ + ROUND_WALLET_KEY + """
                ,':PAYOUT:NEX:REFUND') AND r.user_id=w.user_id
                  AND r.biz_type='WITHDRAW_PAYOUT_NEX_REFUND' AND r.asset='UVT' AND r.direction='IN'
                  AND r.amount=w.d2_nex_burned AND r.status='POSTED' AND r.is_deleted=0)))
            """;

    String CREGIS_RETURNED_PAYOUT = """
            (w.d5_payout_source='provider'
               AND w.chain IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20') AND w.d5_provider_cid>0
               AND w.amount>0 AND EXISTS(
                 SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
                   AND l.provider_cid=w.d5_provider_cid AND l.source='provider' AND l.event_type='CALLBACK'
                   AND l.status='FAILED' AND l.amount_usdt=w.d2_net_receive AND l.txid IS NULL)
               AND
            """ + POSTED_PAYOUT_USDT_REFUND + " AND " + POSTED_PAYOUT_UVT_REFUND + ")";
    String ALLPAY_REFUNDED_PAYOUT = """
                 SELECT 1 FROM nx_hdpay_payout p JOIN nx_withdrawal_payout_ledger l ON l.withdrawal_no=p.withdrawal_no
                 WHERE p.provider='allpay' AND
            """ + BankWithdrawalMapper.PROVIDER_SETTLEMENT_MATCH + " AND " + BankWithdrawalMapper.PROVIDER_REFUND_PROOF;

    @Select("""
            <script>
            SELECT w.withdrawal_no FROM nx_withdrawal_order w
             WHERE w.is_deleted=0 AND w.status IN ('FAILED','TX_FAILED','REFUNDED') AND w.withdrawal_no IN
               <foreach collection="withdrawalNos" item="no" open="(" separator="," close=")">#{no}</foreach>
               AND (
            """ + CREGIS_RETURNED_PAYOUT + " OR EXISTS(" + ALLPAY_REFUNDED_PAYOUT + "))</script>")
    java.util.Set<String> returnedPayouts(@Param("withdrawalNos") List<String> withdrawalNos);

    String CLOSE_PROVIDER_CONFLICT_PREFIX = """
            (w.d5_payout_source='provider' AND (NULLIF(TRIM(w.chain_tx_hash),'') IS NOT NULL
              OR COALESCE(w.last_broadcast_error,'') REGEXP '^(PAYOUT_EVIDENCE_CONFLICT$|CREGIS_FAILURE_WITH_TXID_STATUS_)'
              OR COALESCE(w.failure_reason,'') REGEXP '^(PAYOUT_EVIDENCE_CONFLICT$|CREGIS_FAILURE_WITH_TXID_STATUS_)'
              OR (w.chain='USDT-ERC20' AND (COALESCE(w.last_broadcast_error,'')='ERC20_CONFIRMATION_LOST'
                   OR COALESCE(w.failure_reason,'')='ERC20_CONFIRMATION_LOST'))
              OR EXISTS(
            """;
    // Locking reads see evidence committed before the customer lock, even after earlier snapshot reads.
    String CLOSE_PROVIDER_CONFLICT = CLOSE_PROVIDER_CONFLICT_PREFIX + PROVIDER_LEDGER_COUNTER_EVIDENCE
            + " FOR SHARE) OR EXISTS("
            + PROVIDER_INBOX_COUNTER_EVIDENCE + " FOR SHARE)))";
    String CLOSE_PROVIDER_CONFLICT_READ = CLOSE_PROVIDER_CONFLICT_PREFIX + PROVIDER_LEDGER_COUNTER_EVIDENCE
            + ") OR EXISTS(" + PROVIDER_INBOX_COUNTER_EVIDENCE + ")))";
    String CLOSE_BANK_PAYOUT = "EXISTS(" + ALLPAY_REFUNDED_PAYOUT
            + " AND p.state='FAILED' AND p.provider_status IN (4,5))";

    @Update("""
            UPDATE nx_withdrawal_order w
               SET status='REFUNDED',d2_version=d2_version+1,updated_at=CURRENT_TIMESTAMP
             WHERE w.withdrawal_no=#{withdrawalNo} AND w.status=#{status} AND w.is_deleted=0
               AND w.status IN ('FAILED','TX_FAILED') AND ((
            """ + CREGIS_RETURNED_PAYOUT + " AND NOT " + CLOSE_PROVIDER_CONFLICT + ") OR " + CLOSE_BANK_PAYOUT + ")")
    int closeReturnedPayout(@Param("withdrawalNo") String withdrawalNo, @Param("status") String status);

    @Select("""
            <script>
            SELECT w.id,w.withdrawal_no withdrawalNo,w.user_id userId,w.status,w.chain,w.target_address targetAddress,
                   w.amount,w.d2_actual_fee actualFee,w.d2_net_receive netReceive,w.d2_nex_burned nexBurned,
                   w.failed_at failedAt,w.d5_payout_attempt_no payoutAttemptNo,w.d5_provider_cid providerCid
              FROM nx_withdrawal_order w JOIN nx_user u ON u.id=w.user_id
             WHERE w.withdrawal_no=#{withdrawalNo} AND w.is_deleted=0 AND w.asset='USDT'
               AND u.is_deleted=0 AND u.sandbox=0 AND w.c2_frozen_by_user_status=0
               AND w.status IN ('FAILED','TX_FAILED') AND w.completed_at IS NULL
               AND w.d2_nex_burned&gt;=0 AND w.d5_payout_attempt_no BETWEEN 1 AND 2147483646
               AND EXISTS (SELECT 1 FROM nx_withdrawal_cregis_attempt a
                   WHERE a.withdrawal_no=w.withdrawal_no AND BINARY a.withdrawal_no=BINARY w.withdrawal_no
                     AND a.payout_attempt_no=w.d5_payout_attempt_no AND a.provider_cid=w.d5_provider_cid
                     AND a.provider_request_key=COALESCE(w.d5_provider_idempotency_key,IF(w.d5_payout_attempt_no=1,w.withdrawal_no,NULL)) COLLATE utf8mb4_0900_bin
                     AND BINARY a.chain=BINARY w.chain AND BINARY a.target_address=BINARY w.target_address
                     AND a.net_receive=w.d2_net_receive
            """ + FROZEN_FACTS_SHARE + ") AND " + CREGIS_RETURNED_PAYOUT + " AND NOT "
            + CLOSE_PROVIDER_CONFLICT_PREFIX + PROVIDER_LEDGER_COUNTER_EVIDENCE + FROZEN_FACTS_SHARE + ") OR EXISTS("
            + PROVIDER_INBOX_COUNTER_EVIDENCE + FROZEN_FACTS_SHARE + ")))" + """
               AND NOT EXISTS (SELECT 1 FROM nx_wallet_ledger r WHERE r.biz_no IN (
            """ + ROUND_REVIEW_REFUND_KEYS + " ) AND r.is_deleted=0" + FROZEN_FACTS_SHARE + """
               )
            <if test="locking"> FOR UPDATE </if>
            </script>
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    ReturnedRetryOrder returnedRetryOrder(@Param("withdrawalNo") String withdrawalNo, @Param("locking") boolean locking);

    @Select("""
            <script>
            SELECT d5_payout_attempt_no FROM nx_withdrawal_order WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0
            <if test="locking"> FOR UPDATE </if>
            </script>
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Integer currentAttemptNo(@Param("withdrawalNo") String withdrawalNo, @Param("locking") boolean locking);

    @Update("""
            UPDATE nx_withdrawal_order
               SET d5_payout_attempt_no=d5_payout_attempt_no+1,status='REVIEW_PASSED',d2_version=d2_version+1,
                   d5_provider_idempotency_key=#{providerKey},d5_payout_source=NULL,d5_provider_cid=NULL,
                   d5_payout_lease_until=NULL,chain_broadcast_attempts=0,next_broadcast_at=NULL,
                   chain_tx_hash=NULL,chain_submitted_at=NULL,completed_at=NULL,failed_at=NULL,
                   failure_reason=NULL,terminal_reason=NULL,retriable=NULL,last_broadcast_error=NULL,broadcast_dead_at=NULL,
                   nex_refunded=0,nex_refunded_at=NULL,c2_frozen_by_user_status=0,c2_previous_status=NULL,
                   d2_hold_until=NULL,d2_lifecycle_owner=#{lifecycleOwner},d2_previous_status=NULL,
                   d2_freeze_period=NULL,d2_pre_freeze_reason=NULL,updated_at=#{now}
             WHERE withdrawal_no=#{order.withdrawalNo} AND user_id=#{order.userId}
               AND d5_payout_attempt_no=#{order.payoutAttemptNo} AND status=#{order.status}
               AND d5_payout_source='provider' AND d5_provider_cid=#{order.providerCid} AND is_deleted=0
            """)
    int startRetryRound(@Param("order") ReturnedRetryOrder order, @Param("providerKey") String providerKey,
                        @Param("lifecycleOwner") String lifecycleOwner, @Param("now") LocalDateTime now);

    record ReturnedRetryOrder(Long id, String withdrawalNo, Long userId, String status, String chain, String targetAddress,
                              BigDecimal amount, BigDecimal actualFee, BigDecimal netReceive, BigDecimal nexBurned,
                              LocalDateTime failedAt, int payoutAttemptNo, Long providerCid) { }

    @Select("SELECT " + CLOSE_PROVIDER_CONFLICT + """
             FROM nx_withdrawal_order w WHERE w.withdrawal_no=#{withdrawalNo} AND w.status=#{status} AND w.is_deleted=0
             FOR UPDATE
            """)
    Boolean closeBlockedByProviderConflict(@Param("withdrawalNo") String withdrawalNo, @Param("status") String status);

    @Select("""
            <script>
            <bind name="locking" value="false"/>
            SELECT w.withdrawal_no withdrawalNo,w.d5_payout_source payoutSource,w.d5_provider_cid providerCid,
            """ + REVIEW_PROVIDER_CONFLICT + " providerConflict," + REVIEW_UNKNOWN_SUBMISSION + " unknownSubmission," + """
              COALESCE(w.status IN ('FAILED','TX_FAILED') AND
            """ + CLOSE_PROVIDER_CONFLICT_READ + ",0) closeConflict,"
            + "COALESCE(w.status IN ('FAILED','TX_FAILED') AND ((" + CREGIS_RETURNED_PAYOUT
            + " AND NOT " + CLOSE_PROVIDER_CONFLICT_READ + ") OR " + CLOSE_BANK_PAYOUT + "),0) closeAllowed,"
            // MySQL scans both ledger indexes for each order with a correlated IN.
            // Keep the same six inbound keys and two operation keys as independent index lookups.
            + " (EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT(" + ROUND_WALLET_KEY + ",':PAYOUT:USDT:REFUND'))"
            + " OR EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT(" + ROUND_WALLET_KEY + ",':PAYOUT:NEX:REFUND'))"
            + " OR EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT('D2-REFUND-'," + ROUND_REVIEW_KEY + "))"
            + " OR EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT('D2-NEX-REFUND-'," + ROUND_REVIEW_KEY + "))"
            + " OR EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT('D2-REFUND-',SHA2(" + ROUND_REVIEW_KEY + ",256)))"
            + " OR EXISTS(SELECT 1 FROM nx_wallet_ledger r WHERE r.direction='IN' AND r.biz_no=CONCAT('D2-NEX-REFUND-',SHA2(" + ROUND_REVIEW_KEY + ",256)))"
            + " OR EXISTS(SELECT 1 FROM nx_support_fund_operation f WHERE f.op_key=CONCAT('WITHDRAWAL:CONFIRM:',SHA2(CONVERT(" + ROUND_WALLET_KEY + " USING utf8mb4),256)))"
            + " OR EXISTS(SELECT 1 FROM nx_support_fund_operation f WHERE f.op_key=CONCAT('WITHDRAWAL:RETURN:',SHA2(CONVERT(" + ROUND_WALLET_KEY + " USING utf8mb4),256)))) priorSettlement"
            + """

              FROM nx_withdrawal_order w WHERE w.is_deleted=0 AND w.withdrawal_no IN
              <foreach collection="withdrawalNos" item="no" open="(" separator="," close=")">#{no}</foreach>
            </script>
            """)
    List<PayoutReviewFacts> payoutReviewFacts(@Param("withdrawalNos") List<String> withdrawalNos);

    record PayoutReviewFacts(String withdrawalNo, String payoutSource, Long providerCid,
                             boolean providerConflict, boolean unknownSubmission, boolean closeConflict, boolean closeAllowed,
                             boolean priorSettlement) { }

    @Select("""
            <script>
            SELECT withdrawal_no withdrawalNo,d5_payout_attempt_no payoutAttemptNo
              FROM nx_withdrawal_order WHERE is_deleted=0 AND withdrawal_no IN
            """ + WITHDRAWAL_NOS + "</script>")
    List<PayoutAttemptNumber> payoutAttemptNumbers(@Param("withdrawalNos") List<String> withdrawalNos);

    record PayoutAttemptNumber(String withdrawalNo, int payoutAttemptNo) { }

    String PAYOUT_REFUND_CLOSE_AUDIT = """
            (EXISTS(SELECT 1 FROM nx_audit_log WHERE resource_type='WITHDRAWAL'
                AND resource_id=#{withdrawalNo} AND action='D2_WITHDRAWAL_REVIEW_CLOSE'
                AND result='SUCCESS' AND is_deleted=0)
              OR EXISTS(SELECT 1 FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='WITHDRAWAL'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId'))=#{withdrawalNo}
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='D2_WITHDRAWAL_REVIEW_CLOSE'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'))
            """;

    @Select("SELECT " + PAYOUT_REFUND_CLOSE_AUDIT)
    boolean wasClosedAfterPayoutRefund(@Param("withdrawalNo") String withdrawalNo);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_withdrawal_order w
                WHERE w.withdrawal_no=#{withdrawalNo} AND w.is_deleted=0 AND w.status='REFUNDED'
                  AND w.d5_provider_cid=#{providerCid} AND
            """ + CREGIS_RETURNED_PAYOUT + ") AND " + PAYOUT_REFUND_CLOSE_AUDIT)
    boolean provenClosedCregisPayout(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") long providerCid);

    @Select("""
            SELECT l.event_no eventNo,i.provider_status providerStatus,l.txid,i.created_at receivedAt
              FROM nx_withdrawal_payout_ledger l JOIN nx_withdrawal_payout_callback_inbox i
                ON i.event_no=l.event_no AND i.withdrawal_no=l.withdrawal_no AND i.provider_cid=l.provider_cid
               AND i.payload_hash=l.payload_hash
             WHERE l.withdrawal_no=#{withdrawalNo} AND l.provider_cid=#{providerCid} AND l.source='provider'
               AND l.event_type='CLOSED_RECEIPT_CONFLICT' AND i.status='PROCESSED'
             ORDER BY l.id DESC LIMIT 1
            """)
    ClosedReceiptConflict closedReceiptConflict(@Param("withdrawalNo") String withdrawalNo,
                                                @Param("providerCid") long providerCid);

    record ClosedReceiptConflict(String eventNo, int providerStatus, String txid, LocalDateTime receivedAt) { }

    // Scope signed callbacks and ledger evidence to the current provider CID.
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_withdrawal_order w
                WHERE w.withdrawal_no=#{withdrawalNo} AND w.d5_payout_source='provider' AND w.is_deleted=0
                  AND (EXISTS(
            """ + PROVIDER_LEDGER_COUNTER_EVIDENCE + ") OR EXISTS(" + PROVIDER_INBOX_COUNTER_EVIDENCE + ")))")
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    boolean hasProviderSuccessEvidence(@Param("withdrawalNo") String withdrawalNo);

    @Select("""
            SELECT
            """ + PROVIDER_OBSERVATION_STATE + """
               AS status,c2_frozen_by_user_status frozenByAccount,d5_provider_cid providerCid,
               failure_reason failureReason,last_broadcast_error lastBroadcastError,chain_tx_hash txid,
               EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=#{withdrawalNo}
                   AND l.source='provider' AND l.provider_cid=#{providerCid} AND l.event_type='AMBIGUOUS_CALLBACK') ledgerConflict,
               EXISTS(SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=#{withdrawalNo}
                   AND l.source='provider' AND
            """ + CURRENT_UNKNOWN_SUBMISSION + ") unknownSubmission " + """
              FROM nx_withdrawal_order w WHERE withdrawal_no=#{withdrawalNo} AND is_deleted=0
               AND (d5_payout_source IS NULL OR d5_payout_source='provider')
               AND (d5_provider_cid IS NULL OR d5_provider_cid=#{providerCid})
             FOR UPDATE
            """)
    @org.apache.ibatis.annotations.Options(useCache=false, flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    ProviderEvidence providerEvidence(@Param("withdrawalNo") String withdrawalNo, @Param("providerCid") long providerCid);

    @Select(CregisProviderAttemptMapper.BY_PROVIDER_KEY_SQL)
    CregisProviderAttemptMapper.ProviderAttempt callbackAttemptByKey(@Param("key") String key);

    default int insertCallbackInbox(String eventNo, String withdrawalNo, long providerCid, int providerStatus,
                                    String txid, String payloadHash, LocalDateTime now) {
        return insertAttemptCallbackInbox(new CallbackInboxRow(eventNo, withdrawalNo, providerCid,
                providerStatus, txid, payloadHash, null, null), now);
    }

    @Insert("""
            INSERT INTO nx_withdrawal_payout_callback_inbox
              (event_no,withdrawal_no,provider_cid,provider_status,txid,payload_hash,payout_attempt_no,
               provider_request_key,status,attempts,next_attempt_at,created_at,updated_at)
            VALUES (#{event.eventNo},#{event.withdrawalNo},#{event.providerCid},#{event.providerStatus},#{event.txid},
                    #{event.payloadHash},#{event.payoutAttemptNo},#{event.providerRequestKey},'PENDING',0,#{now},#{now},#{now})
            ON DUPLICATE KEY UPDATE event_no=event_no
            """)
    int insertAttemptCallbackInbox(@Param("event") CallbackInboxRow event, @Param("now") LocalDateTime now);

    String CALLBACK_INBOX_COLUMNS = """
            event_no eventNo,withdrawal_no withdrawalNo,provider_cid providerCid,provider_status providerStatus,
            txid,payload_hash payloadHash,payout_attempt_no payoutAttemptNo,provider_request_key providerRequestKey
            """;

    @Select("SELECT " + CALLBACK_INBOX_COLUMNS + """
              FROM nx_withdrawal_payout_callback_inbox
             WHERE (status='PENDING' AND next_attempt_at<=#{now})
                OR (status='PROCESSING' AND lease_until<=#{now})
             ORDER BY id LIMIT #{limit}
            """)
    List<CallbackInboxRow> claimableCallbackInbox(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("SELECT " + CALLBACK_INBOX_COLUMNS + " FROM nx_withdrawal_payout_callback_inbox WHERE event_no=#{eventNo}")
    CallbackInboxRow callbackInbox(@Param("eventNo") String eventNo);

    @Update("""
            UPDATE nx_withdrawal_payout_callback_inbox i
              JOIN nx_withdrawal_cregis_attempt a ON a.withdrawal_no=i.withdrawal_no AND a.provider_cid=i.provider_cid
               SET i.payout_attempt_no=a.payout_attempt_no,i.provider_request_key=a.provider_request_key
             WHERE i.event_no=#{eventNo} AND i.payout_attempt_no IS NULL AND i.provider_request_key IS NULL
            """)
    int bindLegacyCallbackInbox(@Param("eventNo") String eventNo);

    @Update("""
            UPDATE nx_withdrawal_payout_callback_inbox
               SET status='PROCESSING',attempts=attempts+1,lease_until=#{leaseUntil},updated_at=#{now}
             WHERE event_no=#{eventNo} AND ((status='PENDING' AND next_attempt_at<=#{now})
                OR (status='PROCESSING' AND lease_until<=#{now}))
            """)
    int claimCallbackInbox(@Param("eventNo") String eventNo, @Param("now") LocalDateTime now,
                           @Param("leaseUntil") LocalDateTime leaseUntil);

    @Update("UPDATE nx_withdrawal_payout_callback_inbox SET status='PROCESSED',lease_until=NULL,last_error=NULL,updated_at=#{now} WHERE event_no=#{eventNo} AND status='PROCESSING'")
    int finishCallbackInbox(@Param("eventNo") String eventNo, @Param("now") LocalDateTime now);

    @Update("UPDATE nx_withdrawal_payout_callback_inbox SET status='PENDING',lease_until=NULL,next_attempt_at=DATE_ADD(#{now},INTERVAL 2 MINUTE),last_error=#{error},updated_at=#{now} WHERE event_no=#{eventNo} AND status='PROCESSING'")
    int retryCallbackInbox(@Param("eventNo") String eventNo, @Param("error") String error,
                           @Param("now") LocalDateTime now);

    record PayoutRow(String withdrawalNo, Long userId, String chain, String targetAddress,
                     BigDecimal amount, BigDecimal netReceive, BigDecimal nexBurned, String status,
                     LocalDateTime payoutDueAt, Long providerCid, String providerIdempotencyKey,
                     String payoutSource, Integer attempts, int payoutAttemptNo) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public PayoutRow { }

        public PayoutRow(String withdrawalNo, Long userId, String chain, String targetAddress,
                         BigDecimal amount, BigDecimal netReceive, BigDecimal nexBurned, String status,
                         LocalDateTime payoutDueAt, Long providerCid, String providerIdempotencyKey,
                         String payoutSource, Integer attempts) {
            this(withdrawalNo, userId, chain, targetAddress, amount, netReceive, nexBurned, status,
                    payoutDueAt, providerCid, providerIdempotencyKey, payoutSource, attempts, 1);
        }

        public boolean orphanedProviderPayout() {
            return "TX_ORPHANED".equals(status) || ("USDT-ERC20".equals(chain) && "DEAD".equals(status));
        }
    }

    record ProviderEvidence(String status, boolean frozenByAccount, Long providerCid, String failureReason,
                            String lastBroadcastError, String txid, boolean ledgerConflict, boolean unknownSubmission) { }

    record CallbackInboxRow(String eventNo, String withdrawalNo, Long providerCid,
                            Integer providerStatus, String txid, String payloadHash,
                            Integer payoutAttemptNo, String providerRequestKey) { }
}
