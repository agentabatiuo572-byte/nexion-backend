package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import java.util.List;
import java.util.Map;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.InsertProvider;

// Exact source observations, not generic CRUD; every read bypasses both MyBatis caches.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface SupportPaymentSourceMapper {
    record BookedDepositRow(long ledgerId, long customerId, String businessNo, String source,
                            java.math.BigDecimal amount, LocalDateTime at) { }

    @Select("""
        <script>
        SELECT l.id ledgerId,l.user_id customerId,l.biz_no businessNo,
               IF(l.biz_type='VIETQR_DEPOSIT','VIETQR','DEPOSIT_ORDER') source,l.amount,l.created_at at
          FROM nx_visible_wallet_ledger l JOIN nx_user u ON u.id=l.user_id AND u.sandbox=0
         WHERE l.user_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND l.is_deleted=0 AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.amount&gt;0
           AND (l.biz_type='VIETQR_DEPOSIT' OR (l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP')
                AND l.biz_no REGEXP '^CR-[0-9]+$'))
         ORDER BY l.id
        </script>
        """)
    List<BookedDepositRow> bookedDeposits(@Param("ids") List<Long> ids);

    record BookedPurchaseRow(long orderId, String intentNo, long customerId, String orderNo, String purchaseKind,
                             String paymentMethod, String providerReference, LocalDateTime paidAt,
                             java.math.BigDecimal amount, java.math.BigDecimal paidVnd, boolean deliveredTrial,
                             boolean deliveredDirect) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public BookedPurchaseRow { }
        public BookedPurchaseRow(long orderId, String intentNo, long customerId, String orderNo, String purchaseKind,
                                 String paymentMethod, String providerReference, LocalDateTime paidAt,
                                 java.math.BigDecimal amount, java.math.BigDecimal paidVnd, boolean deliveredTrial) {
            this(orderId, intentNo, customerId, orderNo, purchaseKind, paymentMethod, providerReference,
                    paidAt, amount, paidVnd, deliveredTrial, false);
        }
    }

    @Select("""
        <script>
        SELECT o.id orderId,i.intent_no intentNo,i.user_id customerId,o.order_no orderNo,i.kind purchaseKind,
               i.payment_method paymentMethod,i.provider_reference providerReference,
               COALESCE(i.paid_at,o.paid_at,p.paid_at) paidAt,p.amount_usdt amount,i.confirmed_bank_amount_vnd paidVnd,
               CASE WHEN i.kind='TRIAL_CONVERT' AND o.order_type='TRIAL_CONVERT'
                 AND i.status='DELIVERED' AND i.reconciliation_status='CONFIRMED'
                 AND o.payment_status='PAID' AND o.order_status='COMPLETED' AND o.paid_at IS NOT NULL
                 AND o.amount_usdt=p.amount_usdt AND p.signature_status='VERIFIED'
                 AND i.paid_at IS NOT NULL AND p.paid_at IS NOT NULL AND i.confirmed_at IS NOT NULL
                 AND p.provider=COALESCE(i.bank_provider,i.payment_method) AND p.provider_payment_id=i.provider_reference
                 AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.orderNo'))=o.order_no
                 AND (SELECT COUNT(*) FROM nx_user_device d JOIN nx_trial_claim c ON c.user_device_id=d.id
                       WHERE d.source_order_no=o.order_no AND d.is_deleted=0 AND d.source_channel='TRIAL'
                         AND d.id=JSON_EXTRACT(i.receipt_json,'$.deviceId')
                         AND c.claim_no=JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.claimNo'))
                         AND d.source_environment='PRODUCTION' AND c.user_id=o.user_id AND c.is_deleted=0
                         AND c.status='REDEEMED' AND c.settled_at IS NOT NULL
                         AND c.settlement_amount_usdt=o.amount_usdt
                         AND ((o.paid_at=i.paid_at AND p.paid_at=TIMESTAMPADD(MICROSECOND,-MICROSECOND(i.paid_at),i.paid_at))
                              OR (o.paid_at&gt;=i.paid_at AND p.paid_at=c.settled_at
                                  AND ABS(TIMESTAMPDIFF(MICROSECOND,o.paid_at,c.settled_at))&lt;1000000))
                         AND NOT EXISTS (SELECT 1 FROM nx_wallet_ledger l
                                         WHERE l.biz_no=CONCAT(c.claim_no,':CHARGE') AND l.biz_type='TRIAL_CHARGE'))=1
                 THEN 1 ELSE 0 END deliveredTrial,
               CASE WHEN i.kind IN ('ORDER_PAY','TRADE_IN','CAPACITY_REPLACE','CAPACITY_KEEP')
                 AND i.status='DELIVERED' AND i.reconciliation_status='CONFIRMED'
                 AND i.paid_at IS NOT NULL AND i.confirmed_at IS NOT NULL
                 AND o.payment_status='PAID' AND o.order_status='COMPLETED'
                 AND o.activation_status IN ('ACTIVATED','INVENTORY') AND o.paid_at IS NOT NULL
                 AND o.amount_usdt=p.amount_usdt AND p.signature_status='VERIFIED'
                 AND p.paid_at=TIMESTAMPADD(MICROSECOND,-MICROSECOND(i.paid_at),i.paid_at)
                 AND (i.bank_provider IS NULL OR (i.payment_method='HDPAY_BANK' AND i.bank_provider='ALLPAY'))
                 AND p.provider=COALESCE(i.bank_provider,i.payment_method)
                 AND p.provider_payment_id=i.provider_reference AND TRIM(i.provider_reference)!=''
                 AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.orderNo'))=o.order_no
                 AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.paymentMethod'))=i.payment_method
                 AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.amountUsdt')) REGEXP '^[0-9]{1,12}([.][0-9]{1,6})?$'
                 AND CAST(JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.amountUsdt')) AS DECIMAL(18,6))=o.amount_usdt
                 AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.walletDebitUsdt')) REGEXP '^0([.]0+)?$'
                 AND NOT EXISTS (SELECT 1 FROM nx_wallet_ledger l WHERE l.biz_no=o.order_no AND l.direction='OUT')
                 AND ((i.kind='ORDER_PAY' AND o.order_type IN ('SINGLE','BUNDLE') AND o.paid_at=i.paid_at
                       AND JSON_UNQUOTE(JSON_EXTRACT(i.payload_json,'$.orderNo'))=o.order_no
                       AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.paymentNo'))=i.intent_no
                       AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.paymentStatus'))='PAID'
                       AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.orderStatus'))='COMPLETED'
                       AND o.quantity&gt;0 AND o.quantity=(SELECT COUNT(*) FROM nx_user_device d
                           WHERE d.source_order_no=o.order_no AND d.source_channel='ORDER'
                             AND d.source_environment='PRODUCTION' AND d.run_id='' AND d.activated_on_delivery IS NOT NULL))
                   OR (i.kind IN ('TRADE_IN','CAPACITY_REPLACE') AND o.order_type='TRADE_IN')
                   OR (i.kind='CAPACITY_KEEP' AND o.order_type='CAPACITY_KEEP'))
                 THEN 1 ELSE 0 END deliveredDirect
          FROM nx_purchase_payment_intent i
          JOIN nx_user u ON u.id=i.user_id AND u.sandbox=0
          JOIN nx_order o ON o.payment_no=i.intent_no AND o.user_id=i.user_id AND o.is_deleted=0
          JOIN nx_payment_record p ON p.payment_no=i.intent_no AND p.order_no=o.order_no AND p.user_id=i.user_id
                AND p.payment_status='PAID' AND p.currency='USDT' AND p.wallet_ledger_id IS NULL AND p.is_deleted=0
         WHERE i.user_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND i.payment_method IN ('CREGIS_USDT_BSC','CREGIS_USDT_ERC20','CREGIS_USDT_TRC20','HDPAY_BANK')
           AND p.amount_usdt&gt;0
         ORDER BY o.order_no,p.id
        </script>
        """)
    List<BookedPurchaseRow> bookedPurchases(@Param("ids") List<Long> ids);

    record BookedCorrectionRow(String operationNo, long customerId, String originalFactId, String phase,
                               LocalDateTime effectiveAt, java.math.BigDecimal signedUsdt) { }

    @Select("""
        <script>
        SELECT o.operation_no operationNo,r.user_id customerId,o.original_fact_id originalFactId,o.phase,
               o.created_at effectiveAt,IF(o.phase='REVERSE',-r.net_amount,r.net_amount) signedUsdt
          FROM nx_cregis_reorg_operation o JOIN nx_cregis_reorg_resolution r ON r.incident_id=o.incident_id
          JOIN nx_user u ON u.id=r.user_id AND u.sandbox=0
         WHERE r.user_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND o.phase IN ('REVERSE','RESTORE') AND r.net_amount&gt;0
           AND o.created_at&gt;=#{from} AND o.created_at&lt;#{to}
         ORDER BY o.created_at,o.operation_no
        </script>
        """)
    List<BookedCorrectionRow> bookedCorrections(@Param("ids") List<Long> ids,
            @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    record BankTopupAmount(Long ledgerId, java.math.BigDecimal amountVnd) { }

    @Select("""
        <script>
        SELECT l.id ledgerId,r.received_vnd amountVnd
          FROM nx_wallet_ledger l JOIN nx_vietqr_reconciliation r
            ON l.biz_no COLLATE utf8mb4_0900_ai_ci=CONCAT('D1-VIETQR-',r.reconciliation_no) COLLATE utf8mb4_0900_ai_ci
           AND l.user_id=r.user_id AND l.amount=r.credited_usdt
         WHERE l.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND r.status='CREDITED' AND r.is_deleted=0 AND r.received_at IS NOT NULL AND r.received_vnd&gt;0
        UNION ALL
        SELECT l.id ledgerId,i.received_vnd amountVnd
          FROM nx_wallet_ledger l JOIN nx_vietqr_intent i
            ON l.biz_no COLLATE utf8mb4_0900_ai_ci=i.intent_no COLLATE utf8mb4_0900_ai_ci AND l.user_id=i.user_id
          JOIN nx_hdpay_payin_order h ON h.merchant_order_id COLLATE utf8mb4_0900_ai_ci=i.intent_no COLLATE utf8mb4_0900_ai_ci
            AND h.wallet_ledger_biz_no COLLATE utf8mb4_0900_ai_ci=l.biz_no COLLATE utf8mb4_0900_ai_ci
         WHERE l.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND i.is_deleted=0 AND i.payment_rail='HDPAY' AND i.settlement_target_type='WALLET_TOPUP'
           AND h.settled_at IS NOT NULL AND h.settled_usdt=l.amount AND i.credited_usdt=l.amount
           AND i.received_vnd=h.amount_vnd AND i.received_vnd&gt;0
        </script>
        """)
    List<BankTopupAmount> bankTopupVnd(@Param("ids") List<Long> ids);

    record ChainTopupRow(long ledgerId, long customerId, long cid, String chainId, String status,
                         java.math.BigDecimal creditedUsdt, java.math.BigDecimal feeUsdt) { }

    @Select("""
        <script>
        SELECT e.ledger_id ledgerId,e.user_id customerId,e.cid,e.chain_id chainId,e.status,
               e.net_amount creditedUsdt,e.fee_amount feeUsdt
          FROM nx_cregis_deposit_event e
          JOIN nx_deposit_order d ON d.deposit_no=CONCAT('CR-',e.cid) AND d.user_id=e.user_id
                AND d.ledger_id=e.ledger_id AND d.is_deleted=0
                AND (d.status=e.status OR (d.status='CREDITED' AND e.status IN ('REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')))
         WHERE e.ledger_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND e.credited_at IS NOT NULL AND e.chain_id IN ('2510','60','195')
        </script>
        """)
    List<ChainTopupRow> chainTopups(@Param("ids") List<Long> ids);

    record WalletReferenceRow(long ledgerId, long customerId, String businessNo, String kind,
                              java.math.BigDecimal amount, LocalDateTime at) { }

    @Select("""
        <script>
        SELECT l.id ledgerId,l.user_id customerId,l.biz_no businessNo,
               IF(l.biz_type IN ('MANUAL_CREDIT','ADMIN_MANUAL_CREDIT'),'MANUAL_CREDIT','REWARD') kind,
               l.amount,l.created_at at
          FROM nx_visible_wallet_ledger l JOIN nx_user u ON u.id=l.user_id AND u.sandbox=0
         WHERE l.user_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
           AND l.created_at &gt;= #{from} AND l.created_at &lt; #{to}
           AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS' AND l.amount&gt;0 AND l.is_deleted=0
           AND l.biz_type IN ('MANUAL_CREDIT','ADMIN_MANUAL_CREDIT','COMPUTE_TASK_REWARD','TRIAL_BONUS',
                              'DAILY_CHECK_IN','TEAM_COMMISSION','REFERRAL_REWARD','MILESTONE_REWARD','GIFT_CODE_REWARD')
           AND NOT EXISTS (SELECT 1 FROM nx_simulated_task t WHERE t.user_id=l.user_id
                 AND t.task_no COLLATE utf8mb4_0900_ai_ci=l.biz_no COLLATE utf8mb4_0900_ai_ci)
         ORDER BY l.id
        </script>
        """)
    List<WalletReferenceRow> walletReferences(@Param("ids") List<Long> ids,
            @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Select("SELECT UTC_TIMESTAMP(6)")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    LocalDateTime historyNowUtc();
    @Select(SupportPaymentSourceSql.HISTORY_PAYMENT_AUDITS)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historyPaymentAudits(@Param("customerIds") List<Long> customers);

    @Select(SupportPaymentSourceSql.HISTORY_REFUND_ORIGINS)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historyRefundOrigins(@Param("customerIds") List<Long> customers);
    enum Marker { CREGIS_EVENT, LEDGER, PAYMENT, CARD_SETTLEMENT, INTENT, REFUND_BILL, DEVICE }

    @SelectProvider(type=SupportPaymentSourceSql.class,method="historyBeforeBatch")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historyBeforeBatch(@Param("source") Source source,@Param("customerIds") List<Long> customers,@Param("keys") List<String> keys);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="historySettledBatch")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historySettledBatch(@Param("source") Source source,@Param("customerIds") List<Long> customers,@Param("keys") List<String> keys);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="historyMarkerBatch")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historyMarkerBatch(@Param("marker") Marker marker,@Param("customerIds") List<Long> customers,@Param("refs") List<Map<String,Object>> refs);

    @Select(SupportPaymentSourceSql.TRIAL_FUND_SOURCE)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> trialFundSource(@Param("customerId") long customer,@Param("claimNo") String claimNo);

    @Select(SupportPaymentSourceSql.PROOF+" FOR SHARE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Map<String,Object> currentSourceProof(@Param("factId") String factId);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="currentMarker")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Map<String,Object> currentMarker(@Param("marker") Marker marker,@Param("id") long id);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="currentBefore")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> currentBefore(@Param("source") Source source,@Param("customerId") long customer,@Param("key") String key,@Param("id") long id);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="currentSettled")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> currentSettled(@Param("source") Source source,@Param("customerIds") List<Long> customers,@Param("key") String key,@Param("ids") Map<String,Object> ids);

    @InsertProvider(type=SupportPaymentSourceSql.class,method="insertLedger")
    @Options(useGeneratedKeys=true,keyProperty="ledger.id",keyColumn="id",flushCache=Options.FlushCachePolicy.TRUE)
    int insertLedger(@Param("source") Source source,@Param("ledger") Map<String,Object> ledger);

    @Select(SupportPaymentSourceSql.PROOF)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Map<String,Object> originalSourceProof(@Param("factId") String factId);

    @Select(SupportPaymentSourceSql.HISTORY_LEDGERS)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> historyLedgers(@Param("customerIds") List<Long> customers,@Param("ledgerIds") List<Long> ledgers);

    @Select(SupportPaymentSourceSql.CREGIS_EVENT)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> cregisEvents(@Param("partition") long partition,@Param("cid") long cid);
    @SelectProvider(type=SupportPaymentSourceSql.class,method="before")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> before(@Param("source") Source source,@Param("customerId") long customer,@Param("key") String key);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="settled")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> settled(@Param("source") Source source,@Param("customerIds") List<Long> customers,@Param("key") String key);

    @Select(SupportPaymentSourceSql.LEDGER)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> ledgers(@Param("key") String key);

    // Only after the canonical positive ledger has been written; absence never authorizes NEW.
    @Select(SupportPaymentSourceSql.LEDGER+" FOR SHARE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> settledVietqrCounterpart(@Param("key") String key);

    @Select(SupportPaymentSourceSql.PAYMENT)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> payments(@Param("orderNo") String order);

    @Select(SupportPaymentSourceSql.CARD_SETTLEMENT)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> cardSettlements(@Param("key") String key);

    @Select(SupportPaymentSourceSql.INTENT)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> intent(@Param("key") String key);

    @Select(SupportPaymentSourceSql.REFUND_BILL)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> refundBills(@Param("key") String key);

    @Select(SupportPaymentSourceSql.DEVICE)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> device(@Param("id") long id);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="refunds")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> refunds(@Param("customerIds") List<Long> customers,@Param("orderNo") String order);

    @SelectProvider(type=SupportPaymentSourceSql.class,method="trialOrder")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> trialOrder(@Param("customerIds") List<Long> customers,@Param("orderNo") String order);
}
