package ffdd.opsconsole.overview.mapper;

import ffdd.opsconsole.finance.mapper.D1HdPayReadSql;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;

/** Committed business facts only. Wallet purchases and treasury injections are never external deposits. */
public final class BusinessSummarySql {
    private BusinessSummarySql() {}

    public static final String DATE = "DATE(" + BusinessPeriodSql.Legacy.BUSINESS_TIME_HEAD + "occurred_at"
            + BusinessPeriodSql.Legacy.BUSINESS_TIME_MID + "occurred_at"
            + BusinessPeriodSql.Legacy.BUSINESS_TIME_TAIL + ")";

    private static final String DEPOSIT_HEAD = D1HdPayReadSql.CTES + """
            , deposits AS (
                SELECT l.user_id, l.created_at AS occurred_at, l.amount,
                       CASE WHEN l.biz_type='CARD_TOPUP' THEN 'CARD'
                            WHEN UPPER(d.chain_name) IN ('CREGIS_USDT_BEP20','BEP20','BSC','BNB SMART CHAIN') THEN 'BEP20'
                            WHEN UPPER(d.chain_name) IN ('CREGIS_USDT_ERC20','ERC20','ETH','ETHEREUM') THEN 'ERC20'
                            WHEN UPPER(d.chain_name) IN ('CREGIS_USDT_TRC20','TRC20','TRON') THEN 'TRC20'
                            ELSE 'OTHER' END AS channel
            """;
    private static final String LEDGER = """
                  FROM nx_wallet_ledger l
            """;
    private static final String DEPOSIT_EVIDENCE = """
                  LEFT JOIN nx_deposit_order d ON d.ledger_id=l.id AND d.user_id=l.user_id
                   AND d.deposit_no=l.biz_no AND d.asset=l.asset AND d.amount=l.amount
                   AND d.is_deleted=0 AND d.status IN ('CONFIRMED','CREDITED','SUCCESS')
                 WHERE l.is_deleted=0 AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS'
                   AND l.amount>0
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=l.user_id AND u.sandbox=1)
                   AND ((l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP') AND d.id IS NOT NULL)
                     OR (l.biz_type='CARD_TOPUP' AND EXISTS (
                       SELECT 1 FROM nx_payment_record p WHERE p.wallet_ledger_id=l.id AND p.user_id=l.user_id
                        AND p.payment_no=l.biz_no AND p.amount_usdt=l.amount AND p.is_deleted=0
                        AND p.payment_status IN ('PAID','CONFIRMED','CREDITED','SUCCESS'))))
                UNION ALL
                SELECT h.user_id,h.ledger_created_at,h.settled_usdt,'BANK' FROM hdpay_credited h
                 WHERE NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=h.user_id AND u.sandbox=1)
                UNION ALL
                SELECT l.user_id,l.created_at,l.amount,'BANK'
            """;
    // B345: exclude only the verified pre-launch order numbers from B0/B6. Keep settlement and device records intact.
    private static final String EXCLUDE_TEST_PURCHASES = """
                   AND SHA2(o.order_no,256) NOT IN (
                       'd70aeae1a6691763cd470c174a7c434f4f845e0d1dc8b16aff2fdb119f80159a',
                       'b4209335abbc9702bef399af6f19201d570a5635c9983a37c61ef73b748c6572',
                       'fdbf33a1068d06bf8ec3d7d6b0f8da222f3bc01330b5a029b44d8847d389357e')
            """;
    private static final String REMAINING_FACTS = """
                 WHERE l.is_deleted=0 AND l.asset='USDT' AND l.direction='IN' AND l.status='SUCCESS'
                   AND l.biz_type='VIETQR_DEPOSIT' AND l.amount>0
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=l.user_id AND u.sandbox=1)
                   AND EXISTS (SELECT 1 FROM nx_vietqr_reconciliation r
                     WHERE r.user_id=l.user_id AND CONCAT('D1-VIETQR-',r.reconciliation_no)=l.biz_no
                       AND r.credited_usdt=l.amount AND r.status='CREDITED' AND r.is_deleted=0
                       AND NOT EXISTS (SELECT 1 FROM hdpay_credited h
                         WHERE h.intent_no=r.intent_no AND h.user_id=r.user_id))
                UNION ALL
                SELECT p.user_id,p.confirmed_at,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(p.quote_json,'$.subtotalUsdt')) AS DECIMAL(24,6)),'DIRECT'
                  FROM nx_purchase_payment_intent p
                 WHERE p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL
                   AND p.payment_method IN ('HDPAY_BANK','CREGIS_USDT_BSC','CREGIS_USDT_ERC20','CREGIS_USDT_TRC20')
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=p.user_id AND u.sandbox=1)
            ), sales AS (
                SELECT o.user_id,COALESCE(o.paid_at,o.created_at) AS occurred_at,o.amount_usdt AS gross,
                       CASE WHEN o.order_status='REFUNDED' THEN COALESCE(o.refund_amount_usdt,
                         (SELECT SUM(l.amount) FROM nx_wallet_ledger l
                           WHERE l.user_id=o.user_id AND l.biz_no=CONCAT('E4-REFUND-',o.order_no)
                             AND l.biz_type='ORDER_REFUND' AND l.asset='USDT' AND l.direction='IN'
                             AND l.status='SUCCESS' AND l.is_deleted=0),
                         (SELECT SUM(b.amount) FROM nx_wallet_bill b
                           WHERE b.user_id=o.user_id AND b.bill_no=CONCAT('E4-BILL-',o.order_no)
                             AND b.type='ORDER_REFUND' AND b.token='USDT' AND b.direction='IN' AND b.deleted=0))
                         ELSE 0 END AS refunded
                  FROM nx_order o
                 WHERE o.is_deleted=0 AND o.amount_usdt>0
            """ + EXCLUDE_TEST_PURCHASES + """
                   AND ((o.payment_status='PAID' AND o.order_status='COMPLETED')
                     OR (o.payment_status='REFUNDED' AND o.order_status='REFUNDED'))
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=o.user_id AND u.sandbox=1)
            ), settled_withdrawals AS (
                SELECT w.user_id,w.completed_at,w.chain,w.amount,COALESCE(w.d2_actual_fee,w.fee,0) AS fee
                  FROM nx_withdrawal_order w
                 WHERE w.is_deleted=0 AND w.asset='USDT' AND w.status IN ('CONFIRMED','SUCCESS')
                   AND w.completed_at IS NOT NULL
                   AND (w.d5_payout_source IS NULL OR w.d5_payout_source NOT IN ('mock','dev-simulator'))
                   AND SHA2(w.withdrawal_no,256) != '7d66d0857c606c55f641d42362d40cf001a5eebf68db5e464cb488575d0b91cb'
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=w.user_id AND u.sandbox=1)
            ), registration_facts AS (
                SELECT u.id,u.created_at,CONCAT('registered_', """
            + ffdd.opsconsole.auth.application.SessionClient.REGISTRATION_PLATFORM_SQL + """
                ) AS client_metric
                FROM nx_user u LEFT JOIN nx_user_registration_origin o ON o.user_id=u.id
                WHERE u.is_deleted=0 AND u.sandbox=0
            ), facts AS (
                SELECT user_id,occurred_at,CONCAT('deposit_',channel) AS metric,amount AS value FROM deposits
                UNION ALL SELECT user_id,occurred_at,'depositCount',1 FROM deposits
                UNION ALL SELECT w.user_id,w.completed_at,
                    CASE WHEN w.chain='BANK-VND' THEN 'withdrawalVnd' ELSE 'withdrawalUsdt' END,w.amount
                  FROM settled_withdrawals w
                UNION ALL SELECT user_id,completed_at,'withdrawalFees',fee FROM settled_withdrawals
                UNION ALL SELECT user_id,completed_at,'withdrawalCount',1 FROM settled_withdrawals
                UNION ALL SELECT user_id,occurred_at,'salesGross',gross FROM sales
                UNION ALL SELECT user_id,occurred_at,'salesRefunds',COALESCE(refunded,0) FROM sales
                UNION ALL SELECT user_id,occurred_at,'salesRefundUnknown',1 FROM sales WHERE refunded IS NULL
                UNION ALL SELECT user_id,occurred_at,'salesCount',CASE WHEN gross>refunded THEN 1 ELSE 0 END FROM sales
                UNION ALL SELECT id,created_at,'registered',1 FROM registration_facts
                UNION ALL SELECT id,created_at,client_metric,1 FROM registration_facts
                UNION ALL SELECT d.user_id,MIN(d.occurred_at),'firstDeposit',1
                  FROM deposits d JOIN nx_user u ON u.id=d.user_id AND u.is_deleted=0 AND u.sandbox=0 WHERE d.amount>=5 GROUP BY d.user_id
                UNION ALL SELECT s.user_id,MIN(s.occurred_at),'firstPurchase',1
                  FROM sales s JOIN nx_user u ON u.id=s.user_id AND u.is_deleted=0 AND u.sandbox=0
                 WHERE s.gross>s.refunded GROUP BY s.user_id
            )
            """;

    // Group only the index keys. Rejoin every matching entry before checking amounts and receipts.
    private static final String COMPARISON_LEDGER = """
                  FROM (
                    SELECT user_id,asset,biz_type FROM nx_wallet_ledger
                     WHERE direction='IN' AND status='SUCCESS' AND is_deleted=0
                     GROUP BY direction,status,is_deleted,user_id,asset,biz_type
                  ) types STRAIGHT_JOIN nx_wallet_ledger l ON l.user_id=types.user_id
                       AND l.asset=types.asset AND l.biz_type=types.biz_type
            """;
    static final String COMPARISON_CTES = DEPOSIT_HEAD + COMPARISON_LEDGER + DEPOSIT_EVIDENCE
            + COMPARISON_LEDGER + REMAINING_FACTS;
    public static final String CTES = DEPOSIT_HEAD + LEDGER + DEPOSIT_EVIDENCE + LEDGER + REMAINING_FACTS;

    // Keep the older B36 live query independent of the new, historic purchase classification.
    static final String REPORT_FACTS = CTES + """
            , purchase_evidence AS (
                SELECT o.order_no,o.order_type,o.user_id,COALESCE(o.paid_at,v.paid_at) AS order_paid_at,
                       o.amount_usdt,p.intent_no,COALESCE(p.paid_at,p.confirmed_at) AS external_paid_at,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(p.quote_json,'$.subtotalUsdt')) AS DECIMAL(24,6)) AS external_amount,
                       l.amount AS wallet_amount,tc.id AS redeemed_claim_id,v.id AS voucher_payment_id
                  FROM nx_order o
                  LEFT JOIN nx_purchase_payment_intent p ON p.intent_no=o.payment_no AND p.user_id=o.user_id
                   AND p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL
                   AND p.payment_method IN ('HDPAY_BANK','CREGIS_USDT_BSC','CREGIS_USDT_ERC20','CREGIS_USDT_TRC20')
                   AND JSON_UNQUOTE(JSON_EXTRACT(p.receipt_json,'$.orderNo'))=o.order_no
                  LEFT JOIN nx_user_device td ON o.order_type='TRIAL_CONVERT' AND td.user_id=o.user_id
                   AND td.source_order_no=o.order_no AND td.product_id=o.product_id AND td.source_channel='TRIAL'
                   AND td.source_environment='PRODUCTION' AND td.run_id=''
                  LEFT JOIN nx_trial_claim tc ON tc.user_id=o.user_id AND tc.user_device_id=td.id AND tc.is_deleted=0
                   AND tc.status='REDEEMED' AND tc.settled_at IS NOT NULL AND tc.settlement_amount_usdt=o.amount_usdt
                  LEFT JOIN nx_wallet_ledger l ON l.user_id=o.user_id AND l.asset='USDT' AND l.direction='OUT'
                   AND l.biz_no=CASE WHEN o.order_type='TRIAL_CONVERT' THEN CONCAT(tc.claim_no,':CHARGE') ELSE o.order_no END
                   AND l.biz_type=CASE o.order_type WHEN 'TRIAL_CONVERT' THEN 'TRIAL_CHARGE'
                        WHEN 'TRADE_IN' THEN 'TRADE_IN_PURCHASE' WHEN 'CAPACITY_KEEP' THEN 'DEVICE_PURCHASE'
                        ELSE 'ORDER_PURCHASE' END
                   AND l.status IN ('SUCCESS','POSTED') AND l.is_deleted=0
                  LEFT JOIN nx_payment_record v ON o.order_type IN ('SINGLE','BUNDLE')
                   AND v.id=(SELECT vr.id FROM nx_payment_record vr WHERE vr.user_id=o.user_id AND vr.order_no=o.order_no
                         AND vr.provider='VOUCHER' AND vr.amount_usdt=0 AND vr.currency='USDT' AND vr.is_deleted=0
                         AND vr.payment_status IN ('PAID','REFUNDED','CHARGEBACK','DISPUTED')
                       ORDER BY vr.paid_at IS NULL,vr.id LIMIT 1)
                 WHERE o.is_deleted=0 AND o.order_type IN ('SINGLE','BUNDLE','TRIAL_CONVERT','TRADE_IN','CAPACITY_KEEP')
            """ + EXCLUDE_TEST_PURCHASES + """
                   AND (p.intent_no IS NOT NULL OR l.amount>0
                       OR o.payment_status IN ('PAID','CONFIRMED','SUCCESS','REFUNDED','CHARGEBACK','DISPUTED')
                       OR (o.paid_at IS NOT NULL AND o.payment_status IN ('CLOSED','CANCELLED')))
                   AND NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=o.user_id AND u.sandbox=1)
            ), classified_orders AS (
                SELECT order_no,order_type,user_id,
                       CASE WHEN intent_no IS NOT NULL THEN external_paid_at ELSE order_paid_at END AS occurred_at,
                       CASE WHEN intent_no IS NOT NULL AND external_amount>0 THEN 'DIRECT'
                            WHEN intent_no IS NOT NULL THEN NULL
                            WHEN wallet_amount>0 THEN 'BALANCE'
                            WHEN amount_usdt=0 AND (voucher_payment_id IS NOT NULL
                                 OR order_type='TRIAL_CONVERT' AND redeemed_claim_id IS NOT NULL
                                 OR order_type='TRADE_IN' AND wallet_amount=0) THEN 'FULL_DEDUCT' END AS payment_source,
                       CASE WHEN intent_no IS NOT NULL THEN external_amount ELSE wallet_amount END AS amount
                  FROM purchase_evidence
            ), report_orders AS (
                SELECT order_no,user_id,occurred_at,payment_source,amount FROM (
                    SELECT c.*,ROW_NUMBER() OVER(PARTITION BY order_no ORDER BY payment_source IS NULL,
                           occurred_at IS NULL,occurred_at) AS fact_rank
                      FROM classified_orders c
                ) ranked WHERE fact_rank=1
            ), rollup_facts AS (
                SELECT user_id,occurred_at,metric,value FROM facts
                UNION ALL SELECT user_id,occurred_at,
                    CASE WHEN channel='DIRECT' THEN 'directPurchaseCount' ELSE 'walletTopupCount' END,1 FROM deposits
                UNION ALL SELECT user_id,occurred_at,
                    CASE payment_source WHEN 'DIRECT' THEN 'purchaseDirectCount' WHEN 'BALANCE' THEN 'purchaseBalanceCount'
                         ELSE 'purchaseFullDeductCount' END,1 FROM report_orders WHERE payment_source IS NOT NULL
                UNION ALL SELECT user_id,occurred_at,
                    CASE WHEN payment_source='DIRECT' THEN 'purchaseDirectUsdt' ELSE 'purchaseBalanceUsdt' END,amount
                  FROM report_orders WHERE payment_source IN ('DIRECT','BALANCE')
            )
            """;
}
