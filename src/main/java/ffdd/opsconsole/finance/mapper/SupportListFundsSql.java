package ffdd.opsconsole.finance.mapper;

/** B153 reuses the D2 lifecycle and matches refund evidence to the original principal. */
public final class SupportListFundsSql {
    private SupportListFundsSql() {}

    static final String STATUS = """
        CASE REPLACE(UPPER(TRIM(COALESCE(w.status,''))), '-', '_')
          WHEN 'PENDING' THEN 'SUBMITTED' WHEN 'REVIEWING' THEN 'REVIEW_PENDING'
          WHEN 'DELAYED' THEN 'EXTENDED_HOLD' WHEN 'PENDING_CHAIN' THEN 'REVIEW_PASSED'
          WHEN 'CHAIN_SUBMITTED' THEN 'SENT' WHEN 'SUCCESS' THEN 'CONFIRMED'
          WHEN 'REJECTED' THEN 'REVIEW_REJECTED' WHEN 'FAILED' THEN 'TX_FAILED'
          WHEN 'DEAD' THEN 'TX_ORPHANED' ELSE REPLACE(UPPER(TRIM(COALESCE(w.status,''))), '-', '_')
        END
        """;
    private static final String FIRST_REFUND = """
        EXISTS (SELECT 1 FROM nx_wallet_ledger r
          WHERE r.user_id=w.user_id AND r.asset='USDT' AND r.asset=w.asset AND r.direction='IN'
            AND r.amount=w.amount AND r.is_deleted=0
            AND ((r.biz_no=CONCAT('D2-REFUND-',w.withdrawal_no) AND r.biz_type='WITHDRAW_REFUND' AND r.status='SUCCESS')
              OR (r.biz_no=CONCAT(w.withdrawal_no,':PAYOUT:USDT:REFUND')
                    AND r.biz_type='WITHDRAW_PAYOUT_REFUND' AND r.status='POSTED' AND r.asset='USDT')))
        """;
    private static final String CURRENT_CREGIS_ATTEMPT = """
        EXISTS (SELECT 1 FROM nx_withdrawal_cregis_attempt a
          WHERE a.withdrawal_no=w.withdrawal_no AND a.payout_attempt_no=w.d5_payout_attempt_no
            AND a.provider_request_key=w.d5_provider_idempotency_key COLLATE utf8mb4_0900_bin
            AND a.chain=w.chain AND BINARY a.target_address=BINARY w.target_address
            AND a.net_receive=w.d2_net_receive AND a.provider_cid &lt;=&gt; w.d5_provider_cid)
        """;
    private static final String ROUND_REVIEW_KEY = WithdrawalPayoutMapper.ROUND_REVIEW_KEY;
    private static final String ROUND_KEY = WithdrawalPayoutMapper.ROUND_WALLET_KEY;
    private static final String MANUAL_ROUND_REFUND = "(w.d5_payout_source IS NULL AND w.d5_provider_cid IS NULL"
            + " AND EXISTS (SELECT 1 FROM nx_wallet_ledger r WHERE r.user_id=w.user_id AND r.asset='USDT'"
            + " AND r.direction='IN' AND r.amount=w.amount AND r.is_deleted=0 AND r.biz_type='WITHDRAW_REFUND' AND r.status='SUCCESS'"
            + " AND BINARY r.biz_no=BINARY CONCAT('D2-REFUND-',IF(CHAR_LENGTH(" + ROUND_REVIEW_KEY + ")>86,SHA2("
            + ROUND_REVIEW_KEY + ",256)," + ROUND_REVIEW_KEY + ")))"
            + " AND (w.d2_nex_burned=0 OR EXISTS (SELECT 1 FROM nx_wallet_ledger r WHERE r.user_id=w.user_id AND r.asset='UVT'"
            + " AND r.direction='IN' AND r.amount=w.d2_nex_burned AND r.is_deleted=0 AND r.biz_type='WITHDRAW_FEE_OFFSET_REFUND' AND r.status='SUCCESS'"
            + " AND BINARY r.biz_no=BINARY CONCAT('D2-NEX-REFUND-',IF(CHAR_LENGTH(" + ROUND_REVIEW_KEY + ")>82,SHA2("
            + ROUND_REVIEW_KEY + ",256)," + ROUND_REVIEW_KEY + ")))))";
    private static final String CURRENT_REFUND = "(w.d5_payout_attempt_no=1 AND ( (" + STATUS + ")='REFUNDED' OR " + FIRST_REFUND
            + ")) OR (w.d5_payout_attempt_no>1 AND (" + STATUS + ") IN ('TX_FAILED','REFUNDED','REVIEW_REJECTED','CONFIRMED')"
            + " AND " + CURRENT_CREGIS_ATTEMPT
            + " AND EXISTS (SELECT 1 FROM nx_wallet_ledger d WHERE d.user_id=w.user_id AND d.asset='USDT'"
            + " AND d.biz_type='WITHDRAW_NET_PRINCIPAL' AND d.direction='OUT' AND d.status='POSTED' AND d.is_deleted=0"
            + " AND d.amount=w.d2_net_receive AND BINARY d.biz_no=BINARY CONCAT(" + ROUND_KEY + ",':USDT:PRINCIPAL'))"
            + " AND (" + WithdrawalPayoutMapper.CREGIS_RETURNED_PAYOUT + " OR " + MANUAL_ROUND_REFUND + "))";
    private static final String LEGACY_REFUND_EVIDENCE_LOST = """
        EXISTS (SELECT 1 FROM nx_config_item cutover WHERE cutover.config_key='E.catalog.b140.numbered'
          AND cutover.status=1 AND cutover.is_deleted=0 AND cutover.config_value='true'
          AND COALESCE(w.failed_at,w.updated_at,w.created_at)&lt;CONVERT_TZ(cutover.created_at,'+08:00',@@session.time_zone))
        """;
    private static final String FIRST_PROVIDER_SUCCESS = """
        EXISTS (SELECT 1 FROM nx_hdpay_payout p WHERE p.withdrawal_no=w.withdrawal_no
          AND p.user_id=w.user_id AND p.state='PAID' AND p.provider_status=3)
        OR EXISTS (SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE l.withdrawal_no=w.withdrawal_no
          AND (l.status='PROVIDER_6' OR (l.status='CONFIRMED' AND l.event_type='CALLBACK'
               AND l.amount_usdt=w.d2_net_receive)))
        """;
    private static final String CURRENT_PROVIDER_SUCCESS = "(w.d5_payout_attempt_no=1 AND (" + FIRST_PROVIDER_SUCCESS + "))"
            + " OR (w.d5_payout_attempt_no>1 AND w.d5_payout_source='provider' AND " + CURRENT_CREGIS_ATTEMPT
            + " AND EXISTS (SELECT 1 FROM nx_withdrawal_payout_ledger l"
            + " WHERE l.withdrawal_no=w.withdrawal_no AND l.provider_cid=w.d5_provider_cid AND l.source='provider'"
            + " AND (l.status='PROVIDER_6' OR (l.status='CONFIRMED' AND l.event_type='CALLBACK'"
            + " AND l.amount_usdt=w.d2_net_receive))))";
    static final String STAGE = "CASE WHEN (" + STATUS + ") NOT IN ("
            + "'SUBMITTED','REVIEW_PENDING','EXTENDED_HOLD','REVIEW_PASSED','PROCESSING','SENT','CONFIRMED',"
            + "'REVIEW_REJECTED','ADDRESS_INVALID','TX_FAILED','TX_ORPHANED','REFUNDED','FROZEN') THEN 'UNKNOWN'"
            + " WHEN ((" + STATUS + ")='CONFIRMED' OR " + CURRENT_PROVIDER_SUCCESS + ") AND "
            + "(" + CURRENT_REFUND + ") THEN 'UNKNOWN'"
            + " WHEN (" + STATUS + ")='CONFIRMED' THEN 'SUCCEEDED'"
            + " WHEN " + CURRENT_REFUND + " THEN 'RETURNED'"
            + " WHEN (" + STATUS + ")='REFUNDED' THEN 'UNKNOWN'"
            + " WHEN w.d5_payout_attempt_no=1 AND " + LEGACY_REFUND_EVIDENCE_LOST + " THEN 'UNKNOWN'"
            + " ELSE CASE (" + STATUS + ")"
            + " WHEN 'SUBMITTED' THEN 'REVIEW' WHEN 'REVIEW_PENDING' THEN 'REVIEW'"
            + " WHEN 'EXTENDED_HOLD' THEN 'WAITING' WHEN 'REVIEW_PASSED' THEN 'APPROVED'"
            + " WHEN 'PROCESSING' THEN 'PAYING' WHEN 'SENT' THEN 'PAYING' WHEN 'FROZEN' THEN 'FROZEN'"
            + " WHEN 'TX_ORPHANED' THEN 'RECONCILING' ELSE 'FAILED_UNREFUNDED' END END";
    static final String UNFINISHED = "('REVIEW','WAITING','APPROVED','PAYING','FROZEN','RECONCILING','FAILED_UNREFUNDED')";
    private static final String OBSERVED_ACCOUNT = "u.sandbox=0 AND u.is_deleted=0";

    public static final String CUSTOMER_WITHDRAWING = """
        EXISTS (SELECT 1 FROM nx_withdrawal_order w JOIN nx_user u ON u.id=w.user_id
          WHERE w.user_id=customers.customerId AND w.is_deleted=0 AND w.asset='USDT' AND
        """ + OBSERVED_ACCOUNT + " AND (" + STAGE + ") IN " + UNFINISHED + ") ";

    static final String VERIFIED_VND = """
        (SELECT MAX(settledQuote.amount_vnd)
           FROM nx_hdpay_payout p
           JOIN nx_withdrawal_payout_ledger l ON l.withdrawal_no=p.withdrawal_no
           JOIN nx_bank_payout_quote settledQuote ON settledQuote.quote_no=p.quote_no
              AND settledQuote.user_id=w.user_id AND settledQuote.withdrawal_no=w.withdrawal_no
              AND settledQuote.amount_usdt=w.amount AND settledQuote.net_usdt=w.d2_net_receive
          WHERE p.state='PAID' AND p.provider_status=3 AND
        """ + BankWithdrawalMapper.PROVIDER_SETTLEMENT_PROOF + ")";

    static final String ACCOUNT_IDS = """
        <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        """;
    static final String SCOPED_ACCOUNTS = """
        WITH accounts AS (
          SELECT u.id customerId,
            CASE WHEN cfg.config_value='true' THEN CONVERT_TZ(cfg.created_at,'+08:00',@@session.time_zone)
                 WHEN cfg.id IS NULL AND birth.birth_db_utc &lt;= UTC_TIMESTAMP(6)
                   THEN TIMESTAMPADD(SECOND, #{storageOffsetSeconds}, birth.birth_db_utc)
            END historyStart
          FROM nx_user u
          LEFT JOIN nx_config_item cfg ON cfg.config_key='E.catalog.b140.numbered' AND cfg.is_deleted=0 AND cfg.status=1
          LEFT JOIN nx_support_payment_history_birth birth ON birth.customer_id=u.id
             AND birth.capture_protocol='support-payment-attribution-v1'
             AND birth.birth_origin='AUTH_NEW_ACCOUNT_REGISTRATION'
             AND birth.sandbox_at_birth=0 AND birth.environment_status='PRODUCTION'
          WHERE
        """ + OBSERVED_ACCOUNT + " AND u.id IN " + ACCOUNT_IDS + ") ";

    // The list and the flow view use the same settlement proof and direct purchase rules.
    private static final String CREDIT_EVIDENCE = """
            AND
        """ + SupportFinanceSql.CREDIT_MATCH + """
        ), direct_purchases AS (
          SELECT p.intent_no,p.user_id,'USDT' asset,
        """ + SupportFinanceSql.DIRECT_PURCHASE_AMOUNT_EXPR + """
                 amount,p.created_at submitted_at,COALESCE(p.confirmed_at,p.paid_at,p.created_at) settled_at,
                 CASE WHEN p.payment_method='HDPAY_BANK' THEN 'VND' END payment_currency,
        """ + SupportFinanceSql.DIRECT_PURCHASE_VND_EXPR + """
                 payment_amount
          FROM nx_purchase_payment_intent p JOIN accounts a ON a.customerId=p.user_id
          WHERE p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL
            AND p.payment_method IN
        """ + SupportFinanceSql.DIRECT_PURCHASE_METHODS + """
            AND (p.reason IS NULL OR p.reason!='PAYMENT_REORG_REVIEW')
            AND (
        """ + SupportFinanceSql.DIRECT_PURCHASE_AMOUNT_EXPR + """
                )&gt;0
            AND (a.historyStart IS NULL OR COALESCE(p.confirmed_at,p.paid_at,p.created_at)&gt;=a.historyStart)
        ) """;

    static final String VERIFIED_CREDITS = """
        , credits AS (
          SELECT l.id,l.user_id,l.biz_no,l.biz_type,l.asset,l.amount,l.created_at
          FROM nx_wallet_ledger l JOIN accounts a ON a.customerId=l.user_id
          WHERE l.is_deleted=0 AND l.direction='IN' AND l.status='SUCCESS'
            AND l.amount&gt;0 AND (a.historyStart IS NULL OR l.created_at&gt;=a.historyStart)
        """ + CREDIT_EVIDENCE;

    // The C1 source check must see every candidate, including duplicates and non-positive amounts.
    static final String LIST_LEDGER_FILTER = """
          JOIN accounts a ON a.customerId=l.user_id
          WHERE l.is_deleted=0 AND l.direction='IN' AND l.status='SUCCESS'
            AND CAST(l.biz_type AS BINARY) NOT IN ('TEAM_COMMISSION','COMPUTE_TASK_REWARD')
            AND (a.historyStart IS NULL OR l.created_at&gt;=a.historyStart)
            AND (l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP','CARD_TOPUP','VIETQR_DEPOSIT')
                 OR (a.historyStart IS NOT NULL AND l.asset='USDT' AND UPPER(l.biz_type) REGEXP 'DEPOSIT|TOPUP|RECHARGE'))
        """;

    // DISTINCT includes the ledger PK. Materialize candidates once for totals and anomaly checks.
    static final String LIST_CREDITS = """
        , ledger_candidates AS (
          SELECT DISTINCT l.id,l.user_id,l.biz_no,l.biz_type,l.asset,l.amount,l.created_at,a.historyStart
          FROM nx_wallet_ledger l
        """ + LIST_LEDGER_FILTER + """
        ), credits AS (
          SELECT l.id,l.user_id,l.biz_no,l.biz_type,l.asset,l.amount,l.created_at
          FROM ledger_candidates l WHERE l.amount&gt;0
        """ + CREDIT_EVIDENCE;

    static final String CREDIT_ANOMALIES = """
        , anomalies AS (
          SELECT user_id,asset FROM credits GROUP BY user_id,asset,biz_no HAVING COUNT(*)&gt;1
          UNION ALL
          SELECT l.user_id,l.asset FROM ledger_candidates l
           WHERE l.historyStart IS NOT NULL
             AND l.biz_type NOT IN ('CREGIS_REORG_RESTORE','CREGIS_REORG_RELEASE_HOLD','TOPUP_CREDIT')
             AND l.biz_type NOT LIKE '%REFUND%' AND l.biz_type NOT LIKE '%REVERS%'
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.id=l.id)
          UNION ALL
          SELECT d.user_id,d.asset FROM nx_deposit_order d JOIN accounts a ON a.customerId=d.user_id
           WHERE d.is_deleted=0 AND (d.status IN ('CONFIRMED','CREDITED','SUCCESS') OR d.credited_at IS NOT NULL)
             AND COALESCE(d.credited_at,d.confirmed_at,d.updated_at)&gt;=a.historyStart
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.id=d.ledger_id AND c.user_id=d.user_id
                               AND c.biz_no=d.deposit_no AND c.asset=d.asset AND c.amount=d.amount)
          UNION ALL
          SELECT e.user_id,'USDT' FROM nx_cregis_deposit_event e JOIN accounts a ON a.customerId=e.user_id
           WHERE e.status='CREDITED' AND COALESCE(e.credited_at,e.created_at)&gt;=a.historyStart
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.id=e.ledger_id AND c.user_id=e.user_id
                               AND c.asset='USDT' AND c.amount=e.net_amount)
          UNION ALL
          SELECT p.user_id,'USDT' FROM nx_payment_record p JOIN accounts a ON a.customerId=p.user_id
           WHERE p.is_deleted=0 AND COALESCE(p.paid_at,p.created_at)&gt;=a.historyStart
             AND p.amount_usdt&gt;0 AND p.provider NOT IN ('VOUCHER','CREGIS_USDT_BSC','CREGIS_USDT_ERC20','HDPAY_VND')
             AND NOT EXISTS (SELECT 1 FROM nx_order o WHERE o.user_id=p.user_id AND o.order_no=p.order_no AND o.payment_no=p.payment_no)
             AND p.payment_status IN ('CONFIRMED','CREDITED','PAID','SUCCESS','CHARGEBACK','DISPUTED','CHARGEBACK_REVIEW',
                    'CHARGEBACK_REFUNDED','CHARGEBACK_RECOVERED','CHARGEBACK_PARTIAL')
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.id=p.wallet_ledger_id AND c.user_id=p.user_id
                               AND c.biz_no=p.payment_no AND c.asset='USDT' AND c.amount=p.amount_usdt)
          UNION ALL
          SELECT r.user_id,'USDT' FROM nx_vietqr_reconciliation r JOIN accounts a ON a.customerId=r.user_id
           WHERE r.is_deleted=0 AND r.status='CREDITED' AND r.updated_at&gt;=a.historyStart
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.user_id=r.user_id AND c.asset='USDT'
                AND c.amount=r.credited_usdt AND c.biz_no IN (CONCAT('D1-VIETQR-',r.reconciliation_no),r.intent_no))
          UNION ALL
          SELECT i.user_id,'USDT' FROM nx_vietqr_intent i JOIN accounts a ON a.customerId=i.user_id
           LEFT JOIN nx_hdpay_payin_order h ON h.merchant_order_id=i.intent_no
           WHERE i.settlement_target_type='WALLET_TOPUP'
             AND (i.status='CREDITED' OR h.settlement_status='CREDITED' OR h.settled_at IS NOT NULL)
             AND COALESCE(h.settled_at,i.matched_at,i.updated_at)&gt;=a.historyStart
             AND NOT EXISTS (SELECT 1 FROM credits c WHERE c.user_id=i.user_id AND c.asset='USDT'
               AND (c.biz_no=i.intent_no OR EXISTS (
                 SELECT 1 FROM nx_vietqr_reconciliation r WHERE r.intent_no=i.intent_no AND r.user_id=i.user_id
                   AND r.is_deleted=0 AND c.biz_no=CONCAT('D1-VIETQR-',r.reconciliation_no) AND c.amount=r.credited_usdt)))
          UNION ALL
          SELECT e.user_id,'USDT' FROM nx_audit_log e JOIN accounts a ON a.customerId=e.user_id
           JOIN nx_hdpay_payin_order h ON h.merchant_order_id=e.resource_id
           WHERE e.action IN ('D1_HDPAY_TOPUP_SETTLED','D1_HDPAY_MANUAL_CREDITED') AND e.resource_type='HDPAY_PAYIN_ORDER'
             AND e.result='SUCCESS' AND e.is_deleted=0 AND COALESCE(h.settled_at,e.created_at)&gt;=a.historyStart
             AND NOT EXISTS (SELECT 1 FROM nx_vietqr_intent i WHERE i.intent_no=h.merchant_order_id
                               AND i.user_id=e.user_id AND i.is_deleted=0 AND i.settlement_target_type='WALLET_TOPUP')
          UNION ALL
          SELECT r.user_id,'USDT' FROM nx_vietqr_reconciliation r JOIN accounts a ON a.customerId=r.user_id
           JOIN credits c ON c.user_id=r.user_id AND c.biz_no=CONCAT('D1-VIETQR-',r.reconciliation_no) AND c.asset='USDT'
           WHERE r.is_deleted=0 AND EXISTS (SELECT 1 FROM credits other WHERE other.user_id=c.user_id AND other.asset='USDT'
               AND (other.biz_no=r.intent_no OR EXISTS (
                 SELECT 1 FROM nx_vietqr_reconciliation v WHERE v.user_id=r.user_id AND v.intent_no=r.intent_no
                   AND v.id&lt;&gt;r.id AND v.is_deleted=0 AND other.biz_no=CONCAT('D1-VIETQR-',v.reconciliation_no))))
          UNION ALL
          SELECT p.user_id,'USDT' FROM nx_purchase_payment_intent p JOIN accounts a ON a.customerId=p.user_id
           WHERE a.historyStart IS NOT NULL AND p.confirmed_at IS NOT NULL AND p.receipt_json IS NOT NULL
             AND p.payment_method IN
        """ + SupportFinanceSql.DIRECT_PURCHASE_METHODS + """
             AND COALESCE(p.confirmed_at,p.paid_at,p.created_at)&gt;=a.historyStart
             AND (p.reason='PAYMENT_REORG_REVIEW'
                  OR (
        """ + SupportFinanceSql.DIRECT_PURCHASE_AMOUNT_EXPR + """
                     )&lt;=0)
        )
        """;

    static final String STAGED_WITHDRAWALS = """
        , staged AS (
          SELECT w.user_id,w.asset,w.id,w.withdrawal_no,w.status,w.amount,w.d2_actual_fee fee,w.d2_net_receive net,
                 w.created_at,w.completed_at,a.historyStart,
        """ + STAGE + """
                 withdrawalStage
          FROM nx_withdrawal_order w JOIN accounts a ON a.customerId=w.user_id
          WHERE w.is_deleted=0
        )
        """;
}
