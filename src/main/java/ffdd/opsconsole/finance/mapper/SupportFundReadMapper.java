package ffdd.opsconsole.finance.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.SourceRevision;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.Peer;
import org.apache.ibatis.annotations.*;

/** Fixed scope MVCC projections. No locking read or hidden production/deletion filter. */
@Mapper
@SuppressWarnings("MybatisPlusBaseMapper")
public interface SupportFundReadMapper {
    @Select("<script>SELECT o.operation_no operationNo,o.incident_id incidentId,o.resolution_version resolutionVersion,o.phase,"
        +"o.original_fact_id originalFactId,o.attribution_effect attributionEffect,o.snapshot_json snapshotJson,o.proof_json proofJson,"
        +"o.events_json eventsJson,o.created_at createdAt,r.user_id userId,r.event_id eventId,r.net_amount netAmount,"
        +"(SELECT COUNT(*) FROM nx_treasury_reserve_ledger t WHERE t.idempotency_key=o.operation_no AND t.is_deleted=0 "
        +"AND t.status='CONFIRMED' AND t.amount_usd=r.net_amount AND t.direction=CASE o.phase WHEN 'REVERSE' THEN 'OUT' WHEN 'RESTORE' THEN 'IN' ELSE 'NONE' END) reserveCount,"
        +"(SELECT COUNT(*) FROM nx_audit_log a WHERE a.action=CONCAT('CREGIS_REORG_OPERATION_',o.phase) "
        +"AND a.resource_type='CREGIS_INCIDENT' AND a.resource_id=CAST(o.incident_id AS CHAR) AND a.result='SUCCESS' "
        +"AND JSON_UNQUOTE(JSON_EXTRACT(a.detail_json,'$.operationNo'))=o.operation_no AND a.is_deleted=0) auditCount "
        +"FROM nx_cregis_reorg_operation o JOIN nx_cregis_reorg_resolution r ON r.incident_id=o.incident_id WHERE r.user_id IN "
        +"<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> ORDER BY o.incident_id,o.resolution_version</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> cregisReorgOperations(@Param("ids") List<Long> ids);
    @Select("<script>SELECT incident_id incidentId,user_id userId,held_amount heldAmount,status FROM nx_cregis_reorg_resolution WHERE user_id IN "
        +"<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> AND held_amount>0 ORDER BY incident_id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> cregisReorgHoldings(@Param("ids") List<Long> ids);
    String IDS="<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>";
    String WALLET="SELECT id,user_id userId,usdt_available usdtAvailable,nex_available nexAvailable,"
        +"pending_withdraw pendingWithdraw,cregis_risk_held cregisRiskHeld,version,sandbox,is_deleted isDeleted,"
        +"created_at createdAt,fund_incarnation incarnation,fund_revision revision FROM nx_user_wallet";
    String RAW="SELECT id,wallet_incarnation incarnation,revision,observation,old_id oldId,new_id newId,"
        +"old_user_id oldUserId,new_user_id newUserId,old_usdt_available oldUsdtAvailable,new_usdt_available newUsdtAvailable,"
        +"old_nex_available oldNexAvailable,new_nex_available newNexAvailable,old_pending_withdraw oldPendingWithdraw,"
        +"new_pending_withdraw newPendingWithdraw,old_cregis_risk_held oldCregisRiskHeld,new_cregis_risk_held newCregisRiskHeld,"
        +"old_version oldVersion,new_version newVersion,old_sandbox oldSandbox,new_sandbox newSandbox,"
        +"old_is_deleted oldIsDeleted,new_is_deleted newIsDeleted,old_created_at oldCreatedAt,new_created_at newCreatedAt,"
        +"recorded_db_utc recordedDbUtc,protocol_sha256 protocolSha256 FROM nx_support_wallet_journal";
    String OPS="SELECT id,op_key operationKey,business_type businessType,phase,source_table sourceTable,source_key sourceKey,"
        +"source_environment sourceEnvironment,ordered_events orderedEventsJson,source_snapshot sourceSnapshotJson,"
        +"source_proof sourceProofJson,receipt_sha256 receiptSha256,protocol_version protocolVersion,recorded_db_utc recordedDbUtc "
        +"FROM nx_support_fund_operation";
    String OPS_DIRECTORY="SELECT id,op_key operationKey,business_type businessType,phase,source_table sourceTable,source_key sourceKey,"
        +"source_environment sourceEnvironment,receipt_sha256 receiptSha256,protocol_version protocolVersion,recorded_db_utc recordedDbUtc "
        +"FROM nx_support_fund_operation";

    @Select("SELECT UTC_TIMESTAMP(6)") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    LocalDateTime observedAt();
    @Select("SELECT nx_support_fund_schema_ready_v1()") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Boolean schemaReady();

    // Compare committed sets rather than a timestamp watermark. A late commit is still visible
    // on the following read, including zero-cash receipts and updates to an older order.
    @Select("""
        SELECT user_id customerId,'wallet' channel,CONCAT_WS(':',id,fund_incarnation,fund_revision,version,sandbox,is_deleted) revision
          FROM nx_user_wallet
        UNION ALL SELECT customer_id,'receipt',CONCAT_WS(':',COUNT(*),MAX(operation_id))
          FROM nx_support_fund_operation_party GROUP BY customer_id
        UNION ALL SELECT user_id,'ledger',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,status,is_deleted,asset,direction,amount,balance_after))))
          FROM nx_wallet_ledger GROUP BY user_id
        UNION ALL SELECT user_id,'withdrawal',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,status,is_deleted,amount,d2_actual_fee,d2_net_receive,completed_at,d5_payout_attempt_no))))
          FROM nx_withdrawal_order GROUP BY user_id
        UNION ALL SELECT user_id,'deposit',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,status,is_deleted,amount,ledger_id,credited_at))))
          FROM nx_deposit_order GROUP BY user_id
        UNION ALL SELECT user_id,'order',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,payment_status,order_status,is_deleted,amount_usdt,paid_at))))
          FROM nx_order GROUP BY user_id
        UNION ALL SELECT user_id,'payment',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,payment_status,is_deleted,amount_usdt,wallet_ledger_id,paid_at))))
          FROM nx_payment_record GROUP BY user_id
        UNION ALL SELECT user_id,'genesis',CONCAT_WS(':',COUNT(*),MAX(id),MAX(updated_at),
          BIT_XOR(CRC32(CONCAT_WS(':',id,status,is_deleted,amount_usdt,wallet_ledger_id,paid_at))))
          FROM nx_genesis_order GROUP BY user_id
        UNION ALL SELECT user_id,'purchase',CONCAT_WS(':',COUNT(*),SUM(version),MAX(updated_at))
          FROM nx_purchase_payment_intent GROUP BY user_id
        UNION ALL SELECT user_id,'chain',CONCAT_WS(':',COUNT(*),MAX(id),
          BIT_XOR(CRC32(CONCAT_WS(':',id,status,net_amount,ledger_id,credited_at))))
          FROM nx_cregis_deposit_event GROUP BY user_id
        UNION ALL SELECT user_id,'reorg',CONCAT_WS(':',COUNT(*),SUM(version),MAX(updated_at))
          FROM nx_cregis_reorg_resolution GROUP BY user_id
        UNION ALL SELECT i.user_id,'bank',CONCAT_WS(':',COUNT(*),SUM(i.version),SUM(h.version),MAX(i.updated_at),MAX(h.updated_at))
          FROM nx_vietqr_intent i LEFT JOIN nx_hdpay_payin_order h ON h.merchant_order_id=i.intent_no GROUP BY i.user_id
        UNION ALL SELECT user_id,'reconciliation',CONCAT_WS(':',COUNT(*),SUM(version),MAX(updated_at))
          FROM nx_vietqr_reconciliation WHERE user_id IS NOT NULL GROUP BY user_id
        ORDER BY customerId,channel
        """)
    List<SourceRevision> sourceRevisions();

    @Select("""
        SELECT DISTINCT p.customer_id customerId,q.customer_id relatedId
          FROM nx_support_fund_operation_party p JOIN nx_support_fund_operation_party q
            ON q.operation_id=p.operation_id AND p.customer_id < q.customer_id
        """)
    List<Peer> relatedCustomers();
    @Select("SELECT datetime_precision FROM information_schema.COLUMNS WHERE table_schema=DATABASE() AND table_name='nx_withdrawal_order' AND column_name='completed_at'")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Integer withdrawalSuccessPrecision();
    @Select("<script>"+WALLET+" WHERE user_id IN "+IDS+" ORDER BY user_id,id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> wallets(@Param("ids") List<Long> ids);
    @Select("<script>"+RAW+" WHERE old_user_id IN "+IDS+" OR new_user_id IN "+IDS
        +" OR old_id IN <foreach collection='walletIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
        +" OR new_id IN <foreach collection='walletIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
        +" ORDER BY wallet_incarnation,revision,id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> raw(@Param("ids") List<Long> ids,@Param("walletIds") List<Long> walletIds);
    @Select("<script>SELECT DISTINCT operation_id FROM nx_support_fund_operation_party WHERE customer_id IN "+IDS
        +" ORDER BY operation_id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Long> operationIds(@Param("ids") List<Long> ids);
    @Select("<script>"+OPS+" WHERE id IN "+IDS+" ORDER BY id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> operations(@Param("ids") List<Long> ids);
    @Select("<script>"+OPS_DIRECTORY+" WHERE id IN "+IDS+" ORDER BY id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> operationDirectory(@Param("ids") List<Long> ids);
    @Select("<script>SELECT operation_id operationId,customer_id customerId FROM nx_support_fund_operation_party WHERE operation_id IN "
        +IDS+" ORDER BY operation_id,customer_id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> parties(@Param("ids") List<Long> ids);
    @Select("<script>SELECT operation_id operationId,wallet_incarnation incarnation,revision FROM nx_support_fund_operation_leg WHERE operation_id IN "
        +IDS+" ORDER BY operation_id,wallet_incarnation,revision</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> legs(@Param("ids") List<Long> ids);
    @Select("<script>SELECT id,user_id userId,withdrawal_no withdrawalNo,asset,chain,amount,d2_net_receive netReceive,"
        +"d2_actual_fee actualFee,d2_nex_burned nexBurned,d2_idempotency_key idempotencyKey,status,created_at createdAt,"
        +"completed_at completedAt,failed_at failedAt,is_deleted isDeleted,d5_payout_attempt_no payoutAttemptNo,"
        +"d2_network_fee networkFee,CAST(d5_provider_cid AS CHAR) providerCid,d5_payout_source payoutSource,chain_tx_hash chainTxHash"
        +" FROM nx_withdrawal_order WHERE user_id IN "
        +IDS+" ORDER BY user_id,id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> withdrawals(@Param("ids") List<Long> ids);
    @Select("""
        SELECT EXISTS (SELECT 1 FROM nx_withdrawal_order w JOIN nx_withdrawal_cregis_attempt a
          ON a.withdrawal_no=w.withdrawal_no AND BINARY a.withdrawal_no=BINARY w.withdrawal_no
         AND a.payout_attempt_no=w.d5_payout_attempt_no AND a.provider_cid=w.d5_provider_cid
         AND a.provider_request_key=w.d5_provider_idempotency_key COLLATE utf8mb4_0900_bin
         AND BINARY a.chain=BINARY w.chain AND BINARY a.target_address=BINARY w.target_address AND a.net_receive=w.d2_net_receive
         WHERE w.withdrawal_no=#{withdrawalNo} AND w.d5_payout_attempt_no=#{round} AND w.is_deleted=0)
        """)
    boolean registeredCregisRound(@Param("withdrawalNo") String withdrawalNo, @Param("round") int round);
    @Select("<script>SELECT id,user_id userId,biz_no bizNo,biz_type bizType,asset,direction,amount,balance_after balanceAfter,"
        +"status,created_at createdAt,is_deleted isDeleted FROM nx_wallet_ledger WHERE user_id IN "+IDS+" ORDER BY user_id,id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE) List<Map<String,Object>> ledgers(@Param("ids") List<Long> ids);
    @Select("""
        <script>
        SELECT i.user_id userId,i.intent_no intentNo,i.status,i.payment_method paymentMethod,i.bank_provider bankProvider,
               i.confirmed_at confirmedAt,i.confirmed_bank_amount_vnd receivedVnd,i.provider_reference providerReference,
               i.receipt_json deliveryReceipt,i.refund_receipt_json refundReceipt,
               JSON_UNQUOTE(JSON_EXTRACT(i.quote_json,'$.totalUsdt')) quotedUsdt,
               JSON_UNQUOTE(JSON_EXTRACT(i.quote_json,'$.amountVnd')) quotedVnd,
               (SELECT COUNT(*) FROM nx_audit_log a WHERE a.action='PURCHASE_PAYMENT_REFUND_CLOSED'
                 AND a.resource_type='PURCHASE_PAYMENT_INTENT' AND a.resource_id=i.intent_no AND a.biz_no=i.intent_no
                 AND a.user_id=i.user_id AND a.actor_type='ADMIN' AND a.result='SUCCESS' AND a.is_deleted=0
                 AND CAST(a.actor_id AS CHAR)=JSON_UNQUOTE(JSON_EXTRACT(i.refund_receipt_json,'$.adminId'))
                 AND JSON_REMOVE(CAST(a.detail_json AS JSON),'$._adminCommand','$.schemaVersion')=i.refund_receipt_json) auditCount,
               (SELECT COUNT(*) FROM nx_treasury_reserve_ledger r WHERE r.voucher_no=i.intent_no
                 AND r.idempotency_key=CONCAT('D1-PURCHASE-REFUND:',i.intent_no)
                 AND r.direction='IN' AND r.status='CONFIRMED' AND r.is_deleted=0
                 AND r.amount_usd=CAST(JSON_UNQUOTE(JSON_EXTRACT(i.quote_json,'$.totalUsdt')) AS DECIMAL(20,8))) reserveCount
        FROM nx_purchase_payment_intent i
        WHERE JSON_UNQUOTE(JSON_EXTRACT(i.refund_receipt_json,'$.method'))='WALLET' AND i.user_id IN
        """ + IDS + "</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> purchaseWalletRefunds(@Param("ids") List<Long> ids);
    @Select("<script>SELECT id,user_id userId,actor_id actorId,actor_type actorType,result,detail_json detailJson,created_at createdAt,"
        +"resource_id resourceId,biz_no bizNo,is_deleted isDeleted FROM nx_audit_log WHERE action='D2_WITHDRAWAL_SUBMITTED'"
        +" AND resource_type='WITHDRAWAL' AND user_id IN "+IDS+" ORDER BY user_id,id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> withdrawalAudits(@Param("ids") List<Long> ids);
    @Select("<script>SELECT p.withdrawal_no withdrawalNo,p.user_id userId,p.quote_no quoteNo,p.state,q.amount_usdt amount,"
        +"q.fee_usdt fee,q.net_usdt net,q.created_at quoteCreatedAt,p.created_at createdAt,q.beneficiary_no beneficiaryNo,"
        +"q.d7_version d7Version,q.d5_version d5Version FROM nx_hdpay_payout p JOIN nx_bank_payout_quote q"
        +" ON q.quote_no=p.quote_no AND q.user_id=p.user_id AND q.withdrawal_no=p.withdrawal_no WHERE p.user_id IN "
        +IDS+" ORDER BY p.user_id,p.withdrawal_no</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> bankReservations(@Param("ids") List<Long> ids);
    @Select("""
        SELECT l.event_no FROM nx_withdrawal_payout_ledger l
        JOIN nx_audit_log a ON a.action='D5_WITHDRAWAL_PAYOUT_CHAIN_PROOF' AND a.resource_type='WITHDRAWAL'
             AND a.resource_id=l.withdrawal_no AND a.biz_no=l.withdrawal_no AND a.user_id=#{customerId}
             AND a.actor_type='SYSTEM' AND a.result='SUCCESS' AND a.is_deleted=0
             AND JSON_UNQUOTE(JSON_EXTRACT(a.detail_json,'$.txid'))=l.txid
             AND JSON_UNQUOTE(JSON_EXTRACT(a.detail_json,'$.providerCid'))=CAST(l.provider_cid AS CHAR)
             AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.detail_json,'$.amount')) AS DECIMAL(18,6))=l.amount_usdt
             AND JSON_EXTRACT(a.detail_json,'$.requiredConfirmations') >= 15
             AND JSON_EXTRACT(a.detail_json,'$.confirmations') >= JSON_EXTRACT(a.detail_json,'$.requiredConfirmations')
        WHERE l.withdrawal_no=#{withdrawalNo} AND l.provider_cid=#{providerCid} AND l.source='provider'
          AND l.event_type='CALLBACK' AND l.status='CONFIRMED' AND l.txid=#{txid}
          AND l.amount_usdt=#{net} AND l.created_at=#{completedAt}
        LIMIT 2
        """)
    List<String> chainSettlementEvents(@Param("withdrawalNo") String withdrawalNo, @Param("customerId") long customerId,
            @Param("providerCid") long providerCid, @Param("txid") String txid, @Param("net") BigDecimal net,
            @Param("completedAt") LocalDateTime completedAt);
    @Select("""
        <script>
        SELECT w.withdrawal_no withdrawalNo, e.event_id eventId, p.provider_order_id providerOrderId,
               q.amount_vnd quotedVnd, e.payload
          FROM nx_withdrawal_order w
          JOIN nx_hdpay_payout p ON p.withdrawal_no=w.withdrawal_no AND p.user_id=w.user_id
          JOIN nx_bank_payout_quote q ON q.quote_no=p.quote_no AND q.user_id=w.user_id AND q.withdrawal_no=w.withdrawal_no
          JOIN nx_event_outbox e ON e.aggregate_type='WITHDRAWAL' AND e.aggregate_id=w.withdrawal_no
               AND e.event_type='withdraw.confirmed' AND e.is_server_authoritative=1 AND e.is_deleted=0
         WHERE w.status='CONFIRMED' AND w.asset='USDT'
           AND w.completed_at &gt;= #{from} AND w.completed_at &lt; #{to}
           AND w.user_id IN
        """+IDS+"""
           AND EXISTS (SELECT 1 FROM nx_withdrawal_payout_ledger l WHERE
        """+BankWithdrawalMapper.PROVIDER_SETTLEMENT_PROOF+"""
           )
         ORDER BY w.withdrawal_no,e.id
        </script>
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<BankSettlementEvent> bankSettlementEvents(@Param("ids") List<Long> ids,
            @Param("from") LocalDateTime from,@Param("to") LocalDateTime to);
    record BankSettlementEvent(String withdrawalNo,String eventId,long providerOrderId,BigDecimal quotedVnd,String payload) { }

    @Select("<script>SELECT user_id userId,idempotency_key idempotencyKey,status,withdrawal_no withdrawalNo,"
        +"created_at createdAt FROM nx_withdrawal_attempt_control WHERE user_id IN "+IDS+" ORDER BY user_id,idempotency_key</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE) List<Map<String,Object>> withdrawalAttempts(@Param("ids") List<Long> ids);
    @Select("<script>SELECT id,CONCAT('nx_wallet_ledger:',id) sourceId,user_id customerId,biz_no businessId,biz_type ledgerType,"
        +"status,created_at successAt,is_deleted deleted,asset currency,direction,amount,balance_after balanceAfter,remark,"
        +"updated_at updatedAt FROM nx_wallet_ledger WHERE user_id IN "+IDS+" ORDER BY id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE) List<Map<String,Object>> paymentLedgers(@Param("ids") List<Long> ids);
    @Select("<script>SELECT entry_no entryNo,user_id userId,source_type sourceType,source_ref sourceRef,asset,amount,bucket,status,"
        +"source_environment sourceEnvironment,is_deleted isDeleted,recovered_amount recoveredAmount,source_debit_baseline debitBaseline,"
        +"source_wallet_id sourceWalletId,released_at releasedAt,release_source releaseSource FROM nx_earnings_release_entry WHERE user_id IN "
        +IDS+" ORDER BY id</script>") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earnings(@Param("ids") List<Long> ids);
    @Select("<script>SELECT id orderId,user_id customerId,order_no orderNo,order_type orderType,"
        +"payment_status paymentStatus,order_status orderStatus,is_deleted isDeleted FROM nx_order"
        +" WHERE user_id IN "+IDS+" AND order_type='TRIAL_CONVERT' ORDER BY id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> trialRefundOrders(@Param("ids") List<Long> ids);
    @Select("<script>"+EarningsReleaseMapper.FUND_ENTRY+" WHERE user_id IN "+IDS+" ORDER BY user_id,id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earningsSources(@Param("ids") List<Long> ids);
    @Select(B140TestWalletResetMapper.SOURCE + " WHERE entry_no=#{entryNo}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Map<String,Object> b140ResetSource(@Param("entryNo") String entryNo);
    @Select("<script>"+EarningsReleaseMapper.FUND_RECOVERY+" WHERE user_id IN "+IDS+" ORDER BY user_id,id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earningsRecoveries(@Param("ids") List<Long> ids);
    @Select("<script>"+EarningsReleaseMapper.FUND_APPLIED_PROOF+" WHERE user_id IN "+IDS+" ORDER BY user_id,proof_id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earningsAppliedProofs(@Param("ids") List<Long> ids);
    @Select("<script>"+EarningsReleaseMapper.FUND_RELEASE_AUDIT+" WHERE resource_type='EARNINGS_RELEASE_ENTRY'"
        +" AND action IN ('K1_EARNINGS_ATTESTATION_RELEASED','K1_EARNINGS_MANUALLY_RELEASED','EARNINGS_SOURCE_RECOVERED')"
        +" AND resource_id IN (SELECT entry_no FROM nx_earnings_release_entry WHERE user_id IN "+IDS+") ORDER BY id</script>")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earningsAudits(@Param("ids") List<Long> ids);
    @Select("SELECT table_name tableName,column_name columnName,datetime_precision `precision` FROM information_schema.COLUMNS"
        +" WHERE table_schema=DATABASE() AND ((table_name='nx_earnings_release_entry' AND column_name IN ('created_at','released_at'))"
        +" OR (table_name='nx_earnings_source_recovery' AND column_name='created_at')) ORDER BY table_name,column_name")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> earningsTimePrecisions();
    @SelectProvider(type=PaymentSourceSql.class,method="batch") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> paymentSources(@Param("source") Source source,@Param("customerIds") List<Long> ids);
    @Select(SupportPaymentSourceSql.HISTORY_PAYMENT_AUDITS) @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> paymentAudits(@Param("customerIds") List<Long> ids);
    @SelectProvider(type=PaymentSourceSql.class,method="trials") @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Map<String,Object>> trialSources(@Param("ids") List<Long> ids);
    final class PaymentSourceSql {
        private PaymentSourceSql() {}
        public static String trials() {
            String sql=SupportPaymentSourceSql.TRIAL_FUND_SOURCE.stripTrailing();
            String suffix="WHERE c.user_id=#{customerId} AND c.claim_no=#{claimNo} FOR SHARE OF c,d,o,u";
            if(!sql.endsWith(suffix))throw new IllegalStateException("Trial source projection changed");
            return "<script>"+sql.substring(0,sql.length()-suffix.length())+"WHERE c.user_id IN "+IDS+"</script>";
        }
        public static String batch(Map<String,Object> parameters) {
            var source=(Source)parameters.get("source");
            if(source==null)throw new IllegalArgumentException("Unsupported payment source");
            String predicate=switch(source) {
                case DEPOSIT_ORDER->"d.deposit_no=#{key}";case CARD_TOPUP->"p.payment_no=#{key}";
                case VIETQR->"r.reconciliation_no=#{rawKey}";case HDPAY->"i.intent_no=#{key}";
                case WALLET_ORDER,TRADE_IN,CAPACITY_KEEP->"o.order_no=#{key}";
                case TRIAL_CONVERT->"c.claim_no=#{rawKey}";case ORDER_REFUND->"l.biz_no=#{key}";
                default->throw new IllegalArgumentException("Unsupported payment source");
            };
            var request=new HashMap<>(parameters);
            request.put("key",switch(source) {case VIETQR->"D1-VIETQR-BATCH";case TRIAL_CONVERT->"BATCH:CHARGE";case ORDER_REFUND->"E4-REFUND-BATCH";default->"BATCH";});
            String sql=SupportPaymentSourceSql.settled(request).stripTrailing();
            String suffix=" AND "+predicate+"</script>";
            if(!sql.endsWith(suffix))throw new IllegalStateException("Payment source projection changed");
            return sql.substring(0,sql.length()-suffix.length())+"</script>";
        }
    }
}
