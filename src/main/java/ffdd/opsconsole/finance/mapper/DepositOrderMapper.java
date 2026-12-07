package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.shared.customer.CustomerPhoneSql;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.finance.domain.DepositAggregateView;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.infrastructure.DepositOrderEntity;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface DepositOrderMapper extends BaseMapper<DepositOrderEntity> {
    @Select("SELECT asset currency,SUM(amount) creditedDepositTotal,COUNT(*) creditedFactCount FROM ("+SupportFinanceSql.CREDITS+") credited GROUP BY asset")
    List<java.util.Map<String,Object>> supportCredits(@Param("userId") Long userId);

    @Select("""
      SELECT currency,SUM(anomalies) anomalies FROM (
       SELECT asset currency,COUNT(*) anomalies FROM (
        SELECT asset,biz_no FROM (
      """+SupportFinanceSql.CREDITS+"""
        ) c GROUP BY asset,biz_no HAVING COUNT(*)>1
       ) duplicates GROUP BY asset
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_vietqr_reconciliation r JOIN nx_hdpay_payin_order h ON h.merchant_order_id=r.intent_no
       WHERE r.user_id=#{userId} AND r.is_deleted=0 AND EXISTS (
        SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=r.user_id AND l.biz_no=CONCAT('D1-VIETQR-',r.reconciliation_no)
         AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0)
        AND EXISTS(SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=r.user_id AND l.biz_no=h.merchant_order_id
         AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0)
       HAVING COUNT(*)>0
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_vietqr_reconciliation r
       WHERE r.user_id=#{userId} AND r.is_deleted=0 AND r.intent_no IS NOT NULL AND EXISTS (
        SELECT 1 FROM nx_vietqr_reconciliation other WHERE other.user_id=r.user_id AND other.intent_no=r.intent_no
         AND other.id!=r.id AND other.is_deleted=0 AND EXISTS (
          SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=other.user_id AND l.biz_no=CONCAT('D1-VIETQR-',other.reconciliation_no)
           AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0))
        AND EXISTS(SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=r.user_id AND l.biz_no=CONCAT('D1-VIETQR-',r.reconciliation_no)
         AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0)
       HAVING COUNT(*)>0
       UNION ALL
       SELECT l.asset currency,COUNT(*) anomalies FROM nx_wallet_ledger l
       WHERE l.user_id=#{userId} AND l.is_deleted=0 AND l.direction='IN' AND l.status='SUCCESS'
        AND l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP','CARD_TOPUP','VIETQR_DEPOSIT')
        AND (l.amount<=0 OR NOT
      """+SupportFinanceSql.CREDIT_MATCH+"""
        ) GROUP BY l.asset
       UNION ALL
       SELECT d.asset,COUNT(*) FROM nx_deposit_order d WHERE d.user_id=#{userId} AND d.is_deleted=0
        AND d.status IN ('CONFIRMED','CREDITED','SUCCESS') AND NOT EXISTS (
         SELECT 1 FROM nx_wallet_ledger l WHERE l.id=d.ledger_id AND l.user_id=d.user_id
          AND l.biz_no=d.deposit_no AND l.asset=d.asset AND l.amount=d.amount AND l.direction='IN'
          AND l.status='SUCCESS' AND l.is_deleted=0 AND l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP','CARD_TOPUP')) GROUP BY d.asset
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_payment_record p WHERE p.user_id=#{userId} AND p.is_deleted=0
        AND
      """+SupportFinanceSql.CARD_SCOPE+"""
        AND p.payment_status IN ('CONFIRMED','CREDITED','SUCCESS') AND NOT EXISTS (
         SELECT 1 FROM nx_wallet_ledger l WHERE l.id=p.wallet_ledger_id AND l.user_id=p.user_id
          AND l.biz_no=p.payment_no AND l.asset='USDT' AND l.biz_type='CARD_TOPUP' AND l.amount=p.amount_usdt
          AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0)
       HAVING COUNT(*)>0
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_vietqr_reconciliation r
       WHERE r.user_id=#{userId} AND r.is_deleted=0 AND r.status='CREDITED'
        AND NOT EXISTS(SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=r.user_id
         AND l.biz_no=CONCAT('D1-VIETQR-',r.reconciliation_no) AND l.amount=r.credited_usdt
         AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0 AND l.biz_type='VIETQR_DEPOSIT')
        AND NOT EXISTS(SELECT 1 FROM nx_hdpay_payin_order h JOIN nx_vietqr_intent i ON i.intent_no=h.merchant_order_id
         JOIN nx_wallet_ledger l ON l.user_id=i.user_id AND l.biz_no=i.intent_no AND l.biz_no=h.wallet_ledger_biz_no
         AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.is_deleted=0
         AND l.amount=h.settled_usdt AND l.amount=i.credited_usdt AND l.amount=i.requested_usdt
         WHERE i.user_id=r.user_id AND i.intent_no=r.intent_no AND i.is_deleted=0 AND i.payment_rail='HDPAY'
         AND i.settlement_target_type='WALLET_TOPUP' AND h.settled_at IS NOT NULL AND i.payable_vnd=h.amount_vnd
         AND i.received_vnd=h.amount_vnd AND r.credited_usdt=l.amount)
       HAVING COUNT(*)>0
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_hdpay_payin_order h JOIN nx_vietqr_intent i ON i.intent_no=h.merchant_order_id
       WHERE i.user_id=#{userId} AND i.is_deleted=0 AND i.payment_rail='HDPAY' AND i.settlement_target_type='WALLET_TOPUP'
        AND (h.settlement_status='CREDITED' OR i.status='CREDITED' OR h.settled_at IS NOT NULL)
        AND NOT EXISTS(SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=i.user_id AND l.biz_no=i.intent_no
         AND l.biz_no=h.wallet_ledger_biz_no AND l.biz_type='VIETQR_DEPOSIT' AND l.asset='USDT' AND l.direction='IN'
         AND l.status='SUCCESS' AND l.is_deleted=0 AND l.amount=h.settled_usdt AND l.amount=i.credited_usdt
         AND l.amount=i.requested_usdt AND h.settled_at IS NOT NULL AND i.payable_vnd=h.amount_vnd AND i.received_vnd=h.amount_vnd)
       HAVING COUNT(*)>0
       UNION ALL
       SELECT 'USDT',COUNT(*) FROM nx_purchase_payment_intent p
       WHERE p.user_id=#{userId} AND p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL
        AND p.payment_method IN
      """+SupportFinanceSql.DIRECT_PURCHASE_METHODS+"""
        AND (p.reason='PAYMENT_REORG_REVIEW' OR (
      """+SupportFinanceSql.DIRECT_PURCHASE_AMOUNT_EXPR+")<=0)\n"+"""
       HAVING COUNT(*)>0
      ) anomalies GROUP BY currency
      """)
    List<java.util.Map<String,Object>> supportCreditAnomalies(@Param("userId") Long userId);

    @Select("SELECT 'USDT' currency,usdt_available availableBalance FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0 UNION ALL SELECT 'UVT',nex_available FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0")
    List<java.util.Map<String,Object>> supportBalances(@Param("userId") Long userId);

    @Select("<script>"+SupportFinanceSql.FLOWS+" SELECT * FROM flows "+SupportFinanceSql.FLOW_FILTER+" ORDER BY createdAt DESC,sourceId DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<java.util.Map<String,Object>> supportFlows(java.util.Map<String,Object> query);
    @Select("<script>"+SupportFinanceSql.FLOWS+" SELECT COUNT(*) FROM flows "+SupportFinanceSql.FLOW_FILTER+"</script>")
    long supportFlowCount(java.util.Map<String,Object> query);
    @Update("""
            CREATE TABLE IF NOT EXISTS nx_deposit_reconciliation_writeoff (
              id BIGINT PRIMARY KEY AUTO_INCREMENT,
              channel_code VARCHAR(64) NOT NULL,
              reconcile_date DATE NOT NULL,
              operator VARCHAR(64) NOT NULL,
              reason VARCHAR(255) NOT NULL,
              method VARCHAR(32) NOT NULL DEFAULT 'CONFIRM_EXCEPTION',
              evidence_ref VARCHAR(128) NOT NULL DEFAULT 'LEGACY',
              idempotency_key VARCHAR(128) NOT NULL,
              status VARCHAR(32) NOT NULL DEFAULT 'RECONCILED',
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
              is_deleted TINYINT NOT NULL DEFAULT 0,
              UNIQUE KEY uk_deposit_reconcile_writeoff (channel_code, reconcile_date),
              UNIQUE KEY uk_deposit_reconcile_idem (idempotency_key),
              KEY idx_deposit_reconcile_status (status, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """)
    void createReconciliationWriteoffTable();

    @Select("WITH " + D1HdPayReadSql.CTES + """
            , cregis_receipts AS (
                SELECT CASE e.chain_id WHEN '2510' THEN 'USDT-BEP20' WHEN '60' THEN 'USDT-ERC20' END AS channel,
                       e.txid, e.user_id, e.gross_amount
                  FROM nx_cregis_deposit_event e
                 WHERE e.chain_id IN ('2510', '60')
                   AND e.status IN ('CREDITED', 'DUST_HOLD', 'REVIEW_HOLD', 'REFUNDED')
                   AND e.created_at >= """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
                   AND e.created_at < """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_END + """
                   AND (e.status IN ('CREDITED', 'REFUNDED') OR NOT EXISTS (
                       SELECT 1 FROM nx_cregis_deposit_delivery d
                        WHERE d.cid = e.cid AND d.chain_id = e.chain_id AND d.accepted = 1
                          AND d.reason IN ('PROVIDER_FAILED_HOLD', 'PROVIDER_MISMATCH_HOLD',
                                           'CHAIN_MISMATCH_HOLD', 'PROVIDER_CONFLICT_HOLD')
                   ))
            ), provider_facts AS (
                SELECT s.channel_code AS channel, COUNT(1) AS provider_count,
                       COALESCE(SUM(s.amount_usdt), 0) AS provider_amount
                  FROM nx_topup_provider_statement s
                 WHERE s.is_deleted = 0 AND s.ingestion_event_id IS NOT NULL AND s.payload_hash IS NOT NULL
                   AND s.observed_at >= """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
                   AND s.statement_status IN ('PAID', 'CONFIRMED', 'SETTLED')
                   AND NOT EXISTS (
                       SELECT 1 FROM cregis_receipts c
                        WHERE s.observed_at < """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_END + """
                          AND c.channel = s.channel_code
                          AND c.user_id = s.user_id AND c.gross_amount = s.amount_usdt
                          AND (c.txid = s.provider_reference
                               OR c.txid = CONCAT('0x', s.provider_reference)
                               OR CONCAT('0x', c.txid) = s.provider_reference)
                   )
                 GROUP BY s.channel_code
                 UNION ALL
                SELECT channel, COUNT(1), SUM(gross_amount)
                  FROM cregis_receipts GROUP BY channel
                UNION ALL
                SELECT 'HDPAY', COUNT(1), COALESCE(SUM(requested_usdt), 0)
                  FROM hdpay_wallet_orders
                 WHERE provider_status = 3 AND settlement_status = 'CREDITED'
                   AND settled_at >= """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
                HAVING COUNT(1) > 0
            ), provider_side AS (
                SELECT channel, SUM(provider_count) AS provider_count, SUM(provider_amount) AS provider_amount
                  FROM provider_facts GROUP BY channel
            ), ledger_facts AS (
                SELECT COALESCE(d.chain_name,
                         CASE WHEN p.provider IN ('Checkout.com', 'Stripe', 'Card') THEN 'Card' ELSE p.provider END) AS channel,
                       COUNT(1) AS ledger_count,
                       COALESCE(SUM(CASE WHEN p.id IS NOT NULL
                                         THEN l.amount + p.fee_amount_usdt ELSE l.amount END), 0) AS ledger_amount
                  FROM nx_wallet_ledger l
                  LEFT JOIN nx_deposit_order d
                    ON d.ledger_id=l.id AND d.is_deleted=0 AND d.user_id=l.user_id
                   AND d.deposit_no=l.biz_no AND l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP')
                   AND d.asset=l.asset AND d.amount=l.amount
                  LEFT JOIN nx_payment_record p
                    ON p.wallet_ledger_id=l.id AND p.is_deleted=0 AND p.user_id=l.user_id
                   AND p.amount_usdt=l.amount AND l.biz_type='CARD_TOPUP' AND l.biz_no=p.payment_no
                 WHERE l.is_deleted = 0 AND l.created_at >= """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
                   AND l.asset = 'USDT' AND l.direction = 'IN' AND l.status = 'SUCCESS'
                   AND (d.id IS NOT NULL OR p.id IS NOT NULL)
                 GROUP BY COALESCE(d.chain_name,
                         CASE WHEN p.provider IN ('Checkout.com', 'Stripe', 'Card') THEN 'Card' ELSE p.provider END)
                UNION ALL
                SELECT 'HDPAY', COUNT(1), COALESCE(SUM(settled_usdt), 0)
                  FROM hdpay_credited WHERE ledger_created_at >= """ + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
                HAVING COUNT(1) > 0
            ), ledger_side AS (
                SELECT channel, SUM(ledger_count) AS ledger_count, SUM(ledger_amount) AS ledger_amount
                  FROM ledger_facts GROUP BY channel
            ), channels AS (
                SELECT channel FROM provider_side UNION SELECT channel FROM ledger_side
            )
            SELECT c.channel AS channel,
                   COALESCE(p.provider_count, 0) AS providerCount,
                   COALESCE(p.provider_amount, 0) AS providerAmount,
                   COALESCE(l.ledger_count, 0) AS ledgerCount,
                   COALESCE(l.ledger_amount, 0) AS ledgerAmount
              FROM channels c
              LEFT JOIN provider_side p ON p.channel = c.channel
              LEFT JOIN ledger_side l ON l.channel = c.channel
             ORDER BY c.channel
            """)
    List<DepositAggregateView> aggregateToday();

    @Select("""
            SELECT COUNT(1)
              FROM nx_deposit_reconciliation_writeoff
             WHERE is_deleted = 0
               AND status = 'RECONCILED'
               AND channel_code = #{channelCode}
               AND reconcile_date = #{reconcileDate}
            """)
    long countReconciliationWriteoff(@Param("channelCode") String channelCode,
                                     @Param("reconcileDate") LocalDate reconcileDate);

    @Insert("""
            INSERT INTO nx_deposit_reconciliation_writeoff (
              channel_code, reconcile_date, method, evidence_ref, operator, reason, idempotency_key, status,
              created_at, updated_at, is_deleted
            ) VALUES (
              #{channelCode}, #{reconcileDate}, #{method}, #{evidenceRef}, #{operator}, #{reason}, #{idempotencyKey}, 'RECONCILED',
              NOW(), NOW(), 0
            )
            """)
    int insertReconciliationWriteoff(@Param("channelCode") String channelCode,
                                     @Param("reconcileDate") LocalDate reconcileDate,
                                     @Param("method") String method,
                                     @Param("evidenceRef") String evidenceRef,
                                     @Param("operator") String operator,
                                     @Param("reason") String reason,
                                     @Param("idempotencyKey") String idempotencyKey);

    @Select("""
            <script>
            WITH all_flows AS (
              SELECT d.user_id AS user_id, d.deposit_no AS flow_no,
                     COALESCE(NULLIF(d.chain_tx_hash, ''), d.deposit_no) AS proof,
                     d.asset,
                     CASE WHEN d.status IN ('CONFIRMED','CREDITED','SUCCESS') AND l.id IS NULL
                          THEN 'ABNORMAL' ELSE d.status END AS status, d.created_at
                FROM nx_deposit_order d
                LEFT JOIN nx_wallet_ledger l
                  ON l.id=d.ledger_id AND l.is_deleted=0 AND l.user_id=d.user_id
                 AND l.biz_no=d.deposit_no AND l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP')
                 AND l.asset=d.asset AND l.direction='IN' AND l.status='SUCCESS' AND l.amount=d.amount
               WHERE d.is_deleted = 0
              UNION ALL
              SELECT p.user_id, p.payment_no,
                     COALESCE(NULLIF(p.provider_payment_id, ''), p.payment_no),
                     p.currency, p.payment_status, p.created_at
                FROM nx_payment_record p
               WHERE p.is_deleted = 0
                 AND NOT EXISTS (
                   SELECT 1 FROM nx_deposit_order d
                    WHERE d.is_deleted = 0
                      AND d.user_id = p.user_id
                      AND d.deposit_no IN (p.payment_no, p.order_no)
                 )
                 AND (
                   EXISTS (
                     SELECT 1 FROM nx_topup_card_admission a
                      WHERE a.is_deleted = 0
                        AND a.user_id = p.user_id
                        AND a.order_no = p.order_no
                   )
                   OR EXISTS (
                     SELECT 1 FROM nx_wallet_ledger l
                      WHERE l.id = p.wallet_ledger_id
                        AND l.is_deleted = 0
                        AND l.user_id = p.user_id
                        AND l.biz_type = 'CARD_TOPUP'
                        AND l.direction = 'IN'
                        AND l.status = 'SUCCESS'
                        AND l.biz_no = p.payment_no
                        AND l.amount = p.amount_usdt
                   )
                 )
              UNION ALL
              SELECT a.user_id, a.order_no, a.admission_event_id, 'USDT',
                      CASE WHEN a.decision!='ALLOWED' THEN 'REJECTED'
                          WHEN a.expires_at &lt;= NOW() THEN 'EXPIRED' ELSE 'PENDING' END, a.created_at
                FROM nx_topup_card_admission a
               WHERE a.is_deleted=0 AND a.settlement_event_id IS NULL AND a.failure_event_id IS NULL
                 AND NOT EXISTS (SELECT 1 FROM nx_payment_record p
                                  WHERE p.is_deleted=0 AND p.user_id=a.user_id AND p.order_no=a.order_no)
                 AND NOT EXISTS (SELECT 1 FROM nx_deposit_order d
                                  WHERE d.is_deleted=0 AND d.user_id=a.user_id AND d.deposit_no=a.order_no)
            )
            SELECT COUNT(1) FROM all_flows
             WHERE 1 = 1
             <if test='statuses != null and statuses.size() > 0'>
               AND status IN
               <foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach>
             </if>
             <if test='userId != null'>AND user_id = #{userId}</if>
            """ + FinanceCustomerOrderSql.CREATED_AT
            + FinanceCustomerOrderSql.START + "all_flows.user_id" + FinanceCustomerOrderSql.END + CustomerPhoneSql.FILTER_START + "all_flows.user_id" + CustomerPhoneSql.FILTER_END + """
             <if test='keyword != null and keyword != ""'>
               AND (flow_no LIKE CONCAT('%', #{keyword}, '%')
                    OR proof LIKE CONCAT('%', #{keyword}, '%')
                    OR asset LIKE CONCAT('%', #{keyword}, '%'))
             </if>
            </script>
            """)
    long countFlows(@Param("statuses") Collection<String> statuses, @Param("userId") Long userId,
                    @Param("keyword") String keyword, @Param("date") BusinessDateWindow date,
                    @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId);

    default long countFlows(Collection<String> statuses, Long userId, String keyword) {
        return countFlows(statuses, userId, keyword, BusinessDateWindow.parse(null, null), null, null);
    }

    @Select("""
            <script>
            WITH all_flows AS (
              SELECT d.id, d.user_id, d.deposit_no AS flow_no, d.chain_name AS channel, d.asset,
                     d.amount, d.amount AS provider_received,
                     COALESCE(NULLIF(d.chain_tx_hash, ''), d.deposit_no) AS proof,
                     CASE WHEN d.status IN ('CONFIRMED','CREDITED','SUCCESS') AND l.id IS NULL
                          THEN 'ABNORMAL' ELSE d.status END AS status,
                     CASE WHEN d.status IN ('CONFIRMED','CREDITED','SUCCESS') AND l.id IS NULL
                          THEN 'D4充值分录绑定不一致' ELSE d.failure_reason END AS failure_reason,
                     d.created_at, d.confirmed_at, d.credited_at
                FROM nx_deposit_order d
                LEFT JOIN nx_wallet_ledger l
                  ON l.id=d.ledger_id AND l.is_deleted=0 AND l.user_id=d.user_id
                 AND l.biz_no=d.deposit_no AND l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP')
                 AND l.asset=d.asset AND l.direction='IN' AND l.status='SUCCESS' AND l.amount=d.amount
               WHERE d.is_deleted = 0
              UNION ALL
              SELECT -p.id, p.user_id, p.payment_no,
                     CASE WHEN UPPER(p.provider) IN ('CHECKOUT.COM','STRIPE','CARD')
                          THEN 'Card' ELSE p.provider END,
                     p.currency, p.amount_usdt,
                     CASE WHEN p.payment_status IN ('CONFIRMED','CREDITED','SUCCESS','CHARGEBACK',
                                                     'DISPUTED','CHARGEBACK_REVIEW','CHARGEBACK_REFUNDED',
                                                     'CHARGEBACK_RECOVERED','CHARGEBACK_PARTIAL')
                          THEN p.amount_usdt + p.fee_amount_usdt ELSE 0 END,
                     COALESCE(NULLIF(p.provider_payment_id, ''), p.payment_no),
                     p.payment_status, p.failure_reason, p.created_at, p.paid_at, p.paid_at
                FROM nx_payment_record p
               WHERE p.is_deleted = 0
                 AND NOT EXISTS (
                   SELECT 1 FROM nx_deposit_order d
                    WHERE d.is_deleted = 0
                      AND d.user_id = p.user_id
                      AND d.deposit_no IN (p.payment_no, p.order_no)
                 )
                 AND (
                   EXISTS (
                     SELECT 1 FROM nx_topup_card_admission a
                      WHERE a.is_deleted = 0
                        AND a.user_id = p.user_id
                        AND a.order_no = p.order_no
                   )
                   OR EXISTS (
                     SELECT 1 FROM nx_wallet_ledger l
                      WHERE l.id = p.wallet_ledger_id
                        AND l.is_deleted = 0
                        AND l.user_id = p.user_id
                        AND l.biz_type = 'CARD_TOPUP'
                        AND l.direction = 'IN'
                        AND l.status = 'SUCCESS'
                        AND l.biz_no = p.payment_no
                        AND l.amount = p.amount_usdt
                   )
                 )
              UNION ALL
              SELECT -1000000000000-a.id, a.user_id, a.order_no, 'Card', 'USDT',
                     a.amount_usdt, CAST(0 AS DECIMAL(18,6)), a.admission_event_id,
                      CASE WHEN a.decision!='ALLOWED' THEN 'REJECTED'
                          WHEN a.expires_at &lt;= NOW() THEN 'EXPIRED' ELSE 'PENDING' END,
                     CASE WHEN a.decision='ALLOWED' AND a.expires_at &lt;= NOW()
                          THEN '入金授权已过期' ELSE a.reason END,
                     a.created_at, NULL, NULL
                FROM nx_topup_card_admission a
               WHERE a.is_deleted=0 AND a.settlement_event_id IS NULL AND a.failure_event_id IS NULL
                 AND NOT EXISTS (SELECT 1 FROM nx_payment_record p
                                  WHERE p.is_deleted=0 AND p.user_id=a.user_id AND p.order_no=a.order_no)
                 AND NOT EXISTS (SELECT 1 FROM nx_deposit_order d
                                  WHERE d.is_deleted=0 AND d.user_id=a.user_id AND d.deposit_no=a.order_no)
            )
            SELECT id, user_id AS userId, flow_no AS depositNo, channel, asset, amount,
                   provider_received AS providerReceived, proof, status,
                   CASE
                     WHEN status IN ('CONFIRMED', 'CREDITED', 'SUCCESS') THEN '已入账'
                     WHEN status = 'CHARGEBACK_RECOVERED' THEN '拒付已追回'
                     WHEN status = 'CHARGEBACK_PARTIAL' THEN '拒付部分追回'
                     WHEN status = 'CHARGEBACK_REVIEW' THEN '拒付复核中'
                     WHEN status = 'CHARGEBACK_REFUNDED' THEN '拒付已退款'
                     WHEN status = 'DISPUTED' THEN '拒付争议中'
                     WHEN status = 'CHARGEBACK' THEN '拒付待处理'
                     WHEN status = 'FAILED' THEN '处理失败'
                     WHEN status = 'DECLINED' THEN '支付被拒绝'
                     WHEN status = 'EXPIRED' THEN '已过期'
                     WHEN status = 'REJECTED' THEN '已拒绝'
                     WHEN status = 'ABNORMAL' THEN '账务异常'
                     ELSE '待确认'
                   END AS statusLabel,
                   created_at AS createdAt,
                   confirmed_at AS confirmedAt,
                   credited_at AS creditedAt
              FROM all_flows
             WHERE 1 = 1
             <if test='statuses != null and statuses.size() > 0'>
               AND status IN
               <foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach>
             </if>
             <if test='userId != null'>AND user_id = #{userId}</if>
            """ + FinanceCustomerOrderSql.CREATED_AT
            + FinanceCustomerOrderSql.START + "all_flows.user_id" + FinanceCustomerOrderSql.END + CustomerPhoneSql.FILTER_START + "all_flows.user_id" + CustomerPhoneSql.FILTER_END + """
             <if test='keyword != null and keyword != ""'>
               AND (flow_no LIKE CONCAT('%', #{keyword}, '%')
                    OR proof LIKE CONCAT('%', #{keyword}, '%')
                    OR asset LIKE CONCAT('%', #{keyword}, '%'))
             </if>
             ORDER BY created_at DESC, id DESC
             LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<DepositFlowView> pageFlows(@Param("statuses") Collection<String> statuses, @Param("userId") Long userId,
                                    @Param("keyword") String keyword, @Param("pageSize") int pageSize,
                                    @Param("offset") int offset, @Param("date") BusinessDateWindow date,
                                    @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId);

    default List<DepositFlowView> pageFlows(Collection<String> statuses, Long userId, String keyword, int pageSize, int offset) {
        return pageFlows(statuses, userId, keyword, pageSize, offset, BusinessDateWindow.parse(null, null), null, null);
    }
}
