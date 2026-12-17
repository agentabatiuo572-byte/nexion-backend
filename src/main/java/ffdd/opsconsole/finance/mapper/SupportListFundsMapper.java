package ffdd.opsconsole.finance.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import static ffdd.opsconsole.finance.mapper.SupportListFundsSql.*;

public interface SupportListFundsMapper {
    @Select("""
        <script>
        SELECT u.id customerId,w.usdt_available usdtAvailable,w.nex_available uvtAvailable
        FROM nx_user u LEFT JOIN nx_user_wallet w ON w.user_id=u.id AND w.is_deleted=0 AND w.sandbox=u.sandbox
        WHERE u.is_deleted=0 AND u.sandbox IN (0,1) AND u.id IN
          <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </script>
        """)
    List<Map<String, Object>> profileWallets(@Param("ids") List<Long> ids);

    @Select("<script>" + SCOPED_ACCOUNTS + """
        SELECT a.customerId,a.historyStart,w.usdt_available usdtAvailable,w.nex_available uvtAvailable
        FROM accounts a LEFT JOIN nx_user_wallet w ON w.user_id=a.customerId AND w.is_deleted=0
        </script>
        """)
    List<Map<String, Object>> accounts(@Param("ids") List<Long> ids, @Param("storageOffsetSeconds") int storageOffsetSeconds);

    record PageSources(boolean credits, boolean withdrawals) {}

    // Check the smaller sources first. A hit requires full reconciliation without scanning the ledger twice.
    @Select("<script>" + SCOPED_ACCOUNTS + """
        SELECT /*+ SET_VAR(optimizer_switch='derived_merge=off') */
          (EXISTS (SELECT 1 FROM nx_purchase_payment_intent p JOIN accounts a ON a.customerId=p.user_id
                     WHERE p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL)
          OR EXISTS (SELECT 1 FROM nx_deposit_order d JOIN accounts a ON a.customerId=d.user_id
                     WHERE d.is_deleted=0 AND (d.status IN ('CONFIRMED','CREDITED','SUCCESS') OR d.credited_at IS NOT NULL))
          OR EXISTS (SELECT 1 FROM nx_cregis_deposit_event e JOIN accounts a ON a.customerId=e.user_id WHERE e.status='CREDITED')
          OR EXISTS (SELECT 1 FROM nx_payment_record p JOIN accounts a ON a.customerId=p.user_id
                     WHERE p.is_deleted=0 AND p.amount_usdt&gt;0
                       AND (a.historyStart IS NULL OR COALESCE(p.paid_at,p.created_at)&gt;=a.historyStart)
                       AND NOT EXISTS (SELECT 1 FROM nx_order o WHERE o.user_id=p.user_id
                                       AND o.order_no=p.order_no AND o.payment_no=p.payment_no))
          OR EXISTS (SELECT 1 FROM nx_vietqr_reconciliation r JOIN accounts a ON a.customerId=r.user_id
                     WHERE r.is_deleted=0 AND r.status='CREDITED')
          OR EXISTS (SELECT 1 FROM nx_vietqr_intent i JOIN accounts a ON a.customerId=i.user_id
                     LEFT JOIN nx_hdpay_payin_order h ON h.merchant_order_id=i.intent_no
                     WHERE i.settlement_target_type='WALLET_TOPUP'
                       AND (i.status='CREDITED' OR h.settlement_status='CREDITED' OR h.settled_at IS NOT NULL))
          OR EXISTS (SELECT 1 FROM nx_audit_log e JOIN accounts a ON a.customerId=e.user_id
                     JOIN nx_hdpay_payin_order h ON h.merchant_order_id=e.resource_id
                     WHERE e.action IN ('D1_HDPAY_TOPUP_SETTLED','D1_HDPAY_MANUAL_CREDITED'))
          OR EXISTS (SELECT 1
            FROM (
              SELECT user_id,asset,biz_type FROM nx_wallet_ledger
              WHERE direction='IN' AND status='SUCCESS' AND is_deleted=0 AND user_id IN
        """ + ACCOUNT_IDS + """
              GROUP BY direction,status,is_deleted,user_id,asset,biz_type
              HAVING CAST(biz_type AS BINARY) NOT IN ('TEAM_COMMISSION','COMPUTE_TASK_REWARD')
            ) types
            STRAIGHT_JOIN nx_wallet_ledger l ON l.user_id=types.user_id
              AND l.asset&lt;=&gt;types.asset AND l.biz_type&lt;=&gt;types.biz_type
        """ + LIST_LEDGER_FILTER + """
          )) credits,
          (EXISTS (SELECT 1 FROM nx_withdrawal_order w JOIN accounts a ON a.customerId=w.user_id WHERE w.is_deleted=0)
           OR EXISTS (SELECT 1 FROM nx_hdpay_payout p JOIN accounts a ON a.customerId=p.user_id
                      WHERE p.state='PAID' AND p.provider_status=3)) withdrawals
        </script>
        """)
    PageSources pageSources(@Param("ids") List<Long> ids, @Param("storageOffsetSeconds") int storageOffsetSeconds);

    @Select("<script>" + SCOPED_ACCOUNTS + LIST_CREDITS + CREDIT_ANOMALIES + """
        , grouped AS (
          SELECT user_id,asset,SUM(amount) total,COUNT(*) creditCount,SUM(amount) walletTotal,COUNT(*) walletCount,
                 CAST(0 AS DECIMAL(24,6)) directPurchaseTotal,0 directPurchaseCount,0 anomaly
            FROM credits GROUP BY user_id,asset
          UNION ALL
          SELECT user_id,asset,SUM(amount) total,COUNT(*) creditCount,CAST(0 AS DECIMAL(24,6)) walletTotal,0 walletCount,
                 SUM(amount) directPurchaseTotal,COUNT(*) directPurchaseCount,0 anomaly
            FROM direct_purchases GROUP BY user_id,asset
          UNION ALL
          SELECT user_id,asset,NULL,0,NULL,0,NULL,0,1 FROM anomalies GROUP BY user_id,asset
        )
        SELECT user_id customerId,asset,
               COALESCE(SUM(total),0) total,SUM(creditCount) creditCount,
               COALESCE(SUM(walletTotal),0) walletTotal,SUM(walletCount) walletCount,
               COALESCE(SUM(directPurchaseTotal),0) directPurchaseTotal,SUM(directPurchaseCount) directPurchaseCount,
               MAX(anomaly) anomaly
          FROM grouped GROUP BY user_id,asset
        </script>
        """)
    List<Map<String, Object>> credits(@Param("ids") List<Long> ids, @Param("storageOffsetSeconds") int storageOffsetSeconds);

    @Select("<script>" + SCOPED_ACCOUNTS + STAGED_WITHDRAWALS + """
        , evidence AS (
          SELECT staged.*,
             withdrawalStage='SUCCEEDED' AND (completed_at IS NULL OR completed_at&gt;=historyStart) succeeded,
             withdrawalStage='UNKNOWN' AND COALESCE(completed_at,created_at)&gt;=historyStart uncertain,
             withdrawalStage IN
        """ + UNFINISHED + """
             unfinished
            FROM staged
        ), totals AS (
          SELECT user_id,asset,SUM(CASE WHEN succeeded THEN amount ELSE 0 END) principal,
                 SUM(CASE WHEN succeeded THEN fee ELSE 0 END) fee,
                 SUM(CASE WHEN succeeded THEN net ELSE 0 END) net,
                 SUM(IF(succeeded,1,0)) successCount,
                 MAX(IF(succeeded AND (completed_at IS NULL OR amount IS NULL OR amount&lt;=0),1,0)) principalAnomaly,
                 MAX(IF(succeeded AND (fee IS NULL OR net IS NULL OR fee&lt;0 OR net&lt;0 OR amount&lt;&gt;fee+net),1,0)) settlementAnomaly,
                 MAX(IF(uncertain,1,0)) uncertain,
                 SUM(IF(withdrawalStage='UNKNOWN',1,0)) unknownCount,
                 SUM(IF(unfinished,1,0)) unfinishedCount,
                 SUM(CASE WHEN unfinished THEN amount ELSE 0 END) unfinishedPrincipal,
                 MAX(IF(unfinished AND (amount IS NULL OR amount&lt;=0),1,0)) unfinishedAnomaly
          FROM evidence GROUP BY user_id,asset
        ), earliest AS (
          SELECT user_id,asset,withdrawal_no,withdrawalStage,created_at,
                 ROW_NUMBER() OVER (PARTITION BY user_id,asset ORDER BY created_at,id) AS ordinal
          FROM evidence WHERE unfinished
        ), unmatched AS (
          SELECT p.user_id FROM nx_hdpay_payout p JOIN accounts a ON a.customerId=p.user_id
          WHERE p.state='PAID' AND p.provider_status=3 AND p.updated_at&gt;=a.historyStart
            AND NOT EXISTS (SELECT 1 FROM staged s WHERE s.user_id=p.user_id AND s.asset='USDT'
                           AND s.withdrawal_no=p.withdrawal_no AND s.withdrawalStage='SUCCEEDED')
          GROUP BY p.user_id
        ), currencies AS (
          SELECT user_id,asset FROM totals UNION SELECT user_id,'USDT' FROM unmatched
        )
        SELECT c.user_id customerId,c.asset,t.principal,t.fee,t.net,t.successCount,
               t.principalAnomaly,t.settlementAnomaly,t.uncertain,t.unknownCount,t.unfinishedCount,
               t.unfinishedPrincipal,t.unfinishedAnomaly,e.withdrawal_no earliestNo,
               e.withdrawalStage earliestStage,e.created_at earliestAt,IF(m.user_id IS NULL,0,1) sourceUnmatched
        FROM currencies c LEFT JOIN totals t ON t.user_id=c.user_id AND t.asset=c.asset
        LEFT JOIN earliest e ON e.user_id=c.user_id AND e.asset=c.asset AND e.ordinal=1
        LEFT JOIN unmatched m ON m.user_id=c.user_id AND c.asset='USDT'
        </script>
        """)
    List<Map<String, Object>> withdrawals(@Param("ids") List<Long> ids, @Param("storageOffsetSeconds") int storageOffsetSeconds);

    String WITHDRAWAL_ROWS = """
        , selected AS (
          SELECT w.id businessId,w.id rowId,CONCAT('WITHDRAWAL:',w.id) sourceId,w.withdrawal_no bizNo,
                 'WITHDRAWAL' kind,w.asset currency,w.amount principal,w.d2_actual_fee fee,w.d2_net_receive net,
                 w.status,w.created_at createdAt,w.completed_at completedAt,
                 CASE WHEN w.chain='BANK-VND' THEN 'VND' END paymentCurrency,q.amount_vnd paymentAmount,
                 CASE WHEN w.chain='BANK-VND' THEN 'BANK' ELSE 'CHAIN' END payoutMethod,
        """ + VERIFIED_VND + " settledPaymentAmount, " + STAGE + """
                 withdrawalStage,a.historyStart
          FROM nx_withdrawal_order w JOIN accounts a ON a.customerId=w.user_id
          LEFT JOIN nx_bank_payout_quote q ON q.withdrawal_no=w.withdrawal_no AND q.user_id=w.user_id
          WHERE w.is_deleted=0
        )
        """;
    String WITHDRAWAL_GROUP_FILTER = """
        <choose>
          <when test='group == "SUCCEEDED"'>AND withdrawalStage='SUCCEEDED'</when>
          <when test='group == "UNFINISHED"'>AND withdrawalStage IN
        """ + UNFINISHED + """
          </when>
        </choose>
        """;
    String PAGE = """
        <choose><when test='group == "UNFINISHED"'>ORDER BY createdAt,businessId</when>
                <otherwise>ORDER BY createdAt DESC,businessId DESC,rowId DESC</otherwise></choose>
        LIMIT #{limit} OFFSET #{offset}
        """;

    @Select("<script>" + SCOPED_ACCOUNTS + WITHDRAWAL_ROWS + "SELECT * FROM selected "
            + SupportFinanceSql.FLOW_FILTER + WITHDRAWAL_GROUP_FILTER + PAGE + "</script>")
    List<Map<String, Object>> withdrawalFlows(Map<String, Object> parameters);

    @Select("<script>" + SCOPED_ACCOUNTS + WITHDRAWAL_ROWS + "SELECT COUNT(*) FROM selected "
            + SupportFinanceSql.FLOW_FILTER + WITHDRAWAL_GROUP_FILTER + "</script>")
    long withdrawalFlowCount(Map<String, Object> parameters);

    @Select("<script>SELECT w.withdrawal_no bizNo, " + STAGE + " withdrawalStage, " + VERIFIED_VND + """
        settledPaymentAmount, CASE WHEN w.chain='BANK-VND' THEN 'BANK' ELSE 'CHAIN' END payoutMethod
        FROM nx_withdrawal_order w WHERE w.user_id=#{customer} AND w.is_deleted=0 AND w.withdrawal_no IN
        <foreach collection="numbers" item="number" open="(" separator="," close=")">#{number}</foreach>
        </script>
        """)
    List<Map<String, Object>> withdrawalDetails(@Param("customer") Long customer, @Param("numbers") List<String> numbers);

    String CREDIT_FLOW_ROWS = """
        , selected AS (
          SELECT COALESCE(r.id,h.id,p.id,d.id,c.id) businessId,c.id rowId,CONCAT('LEDGER:',c.id) sourceId,
                 COALESCE(r.reconciliation_no,c.biz_no) bizNo,'DEPOSIT' kind,c.asset currency,
                 c.amount principal,NULL fee,c.amount net,
                 COALESCE(h.settlement_status,r.status,p.payment_status,d.status,'SUCCESS') status,
                 COALESCE(i.created_at,r.created_at,p.created_at,d.created_at,c.created_at) createdAt,
                 c.created_at completedAt,
                 CASE WHEN r.id IS NOT NULL OR h.id IS NOT NULL THEN 'VND' ELSE p.currency END paymentCurrency,
                 COALESCE(h.amount_vnd,r.received_vnd) paymentAmount
          FROM credits c
          LEFT JOIN nx_deposit_order d ON d.user_id=c.user_id AND d.deposit_no=c.biz_no AND d.ledger_id=c.id AND d.is_deleted=0
          LEFT JOIN nx_payment_record p ON p.user_id=c.user_id AND p.payment_no=c.biz_no AND p.wallet_ledger_id=c.id AND p.is_deleted=0
          LEFT JOIN nx_vietqr_reconciliation r ON c.biz_type='VIETQR_DEPOSIT' AND r.user_id=c.user_id
              AND CONCAT('D1-VIETQR-',r.reconciliation_no)=c.biz_no AND r.is_deleted=0
          LEFT JOIN nx_vietqr_intent i ON i.user_id=c.user_id AND i.is_deleted=0 AND i.intent_no=COALESCE(r.intent_no,c.biz_no)
              AND c.biz_type='VIETQR_DEPOSIT' AND i.settlement_target_type='WALLET_TOPUP'
          LEFT JOIN nx_hdpay_payin_order h ON h.merchant_order_id=i.intent_no
              AND i.payment_rail='HDPAY' AND h.wallet_ledger_biz_no=c.biz_no
          UNION ALL
          SELECT CRC32(dp.intent_no)+1 businessId,CRC32(dp.intent_no)+1 rowId,
                 CONCAT('DIRECT_PURCHASE:',dp.intent_no) sourceId,
                 dp.intent_no bizNo,'DEPOSIT' kind,dp.asset currency,
                 dp.amount principal,NULL fee,dp.amount net,
                 'DELIVERED' status,dp.submitted_at createdAt,dp.settled_at completedAt,
                 dp.payment_currency paymentCurrency,dp.payment_amount paymentAmount
          FROM direct_purchases dp
        )
        """;
    @Select("<script>" + SCOPED_ACCOUNTS + VERIFIED_CREDITS + CREDIT_FLOW_ROWS + " SELECT * FROM selected "
            + SupportFinanceSql.FLOW_FILTER + PAGE + "</script>")
    List<Map<String, Object>> creditedFlows(Map<String, Object> parameters);

    @Select("<script>" + SCOPED_ACCOUNTS + VERIFIED_CREDITS + CREDIT_FLOW_ROWS + " SELECT COUNT(*) FROM selected "
            + SupportFinanceSql.FLOW_FILTER + "</script>")
    long creditedFlowCount(Map<String, Object> parameters);
}
