package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.shared.customer.CustomerPhoneSql;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.finance.infrastructure.CregisDepositEventEntity;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.finance.cregis.CregisExceptionSourceService.Source;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CregisDepositMapper extends BaseMapper<CregisDepositEventEntity> {
    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('nx_cregis_deposit_event','nx_cregis_chain_observation','nx_cregis_deposit_delivery','nx_cregis_exception_source','nx_cregis_reconcile_run','nx_purchase_payment_arrival') AND COLUMN_NAME='chain_id'")
    int networkSchemaColumnCount();
    @Select("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND (TABLE_NAME='nx_cregis_deposit_event' AND INDEX_NAME='uk_cregis_event_log' AND COLUMN_NAME='chain_id' OR TABLE_NAME='nx_cregis_chain_observation' AND INDEX_NAME='uk_cregis_observation_log' AND COLUMN_NAME='chain_id' OR TABLE_NAME='nx_cregis_exception_source' AND INDEX_NAME='PRIMARY' AND COLUMN_NAME='chain_id' OR TABLE_NAME='nx_deposit_order' AND INDEX_NAME='uk_deposit_chain_tx_asset_log' AND COLUMN_NAME='chain_name' OR TABLE_NAME='nx_purchase_payment_intent' AND INDEX_NAME='uk_purchase_address' AND COLUMN_NAME='payment_method' OR TABLE_NAME='nx_purchase_payment_arrival' AND INDEX_NAME='uk_purchase_arrival' AND COLUMN_NAME='chain_id') AND NON_UNIQUE=0")
    int networkUniqueIndexCount();
    @Select("SELECT EXISTS(SELECT 1 FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}) OR EXISTS(SELECT 1 FROM nx_cregis_deposit_event WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}) OR EXISTS(SELECT 1 FROM nx_cregis_chain_observation WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}) OR EXISTS(SELECT 1 FROM nx_cregis_deposit_delivery WHERE chain_id=#{network.chainId,javaType=java.lang.String}) OR EXISTS(SELECT 1 FROM nx_cregis_exception_source WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}) OR EXISTS(SELECT 1 FROM nx_withdrawal_order WHERE chain=CONCAT('USDT-',#{network.network,javaType=java.lang.String}) AND is_deleted=0 AND d5_payout_source='provider')")
    boolean hasNetworkActivity(@Param("network") CregisNetwork network,@Param("projectId") long projectId);
    /** Additional historical money facts for the BEP20-only empty-pool bootstrap. */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_purchase_payment_intent
                           WHERE provider_project=#{projectId} AND payment_method='CREGIS_USDT_BSC')
                OR EXISTS(SELECT 1 FROM nx_purchase_payment_arrival
                           WHERE provider_project=#{projectId} AND chain_id='2510')
                OR EXISTS(SELECT 1 FROM nx_cregis_exception_refund
                           WHERE project_id=#{projectId} AND chain_id='2510')
                OR EXISTS(SELECT 1 FROM nx_cregis_exception_claim
                           WHERE project_id=#{projectId} AND chain_id='2510')
                OR EXISTS(SELECT 1 FROM nx_cregis_auto_forward_task
                           WHERE project_id=#{projectId} AND chain_id='2510')
                OR EXISTS(SELECT 1 FROM nx_cregis_funds_preparation_plan WHERE project_id=#{projectId})
                OR EXISTS(SELECT 1 FROM nx_cregis_deposit_policy_snapshot
                           WHERE project_id=#{projectId} AND chain_id='BSC')
                OR EXISTS(SELECT 1 FROM nx_deposit_order WHERE chain_name='CREGIS_USDT_BEP20')
                OR EXISTS(SELECT 1 FROM nx_withdrawal_order WHERE chain='USDT-BEP20')
            """)
    boolean hasBep20BootstrapMoneyActivity(@Param("projectId") long projectId);
    @Select("SELECT CASE WHEN is_deleted=0 THEN setting_value END FROM nx_emergency_control_setting WHERE setting_key=#{key} FOR SHARE")
    String lockWithdrawalEmergency(@Param("key") String key);
    @Select("SELECT COUNT(*) FROM nx_cregis_address_pool_policy WHERE id IN (2,3)")
    int networkPoolStateCount();
    @Select("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('nx_cregis_deposit_policy','nx_cregis_deposit_policy_snapshot','nx_cregis_deposit_policy_lock','nx_cregis_deposit_policy_install')")
    int policySchemaTableCount();
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_policy_install WHERE id=1")
    int depositPolicyInstallCount();
    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND (TABLE_NAME='nx_cregis_deposit_policy_snapshot' AND COLUMN_NAME IN ('project_id','chain_id','token_id','txid','policy_version','required_confirmations') OR TABLE_NAME='nx_cregis_exception_claim' AND COLUMN_NAME IN ('policy_version','policy_fee_usdt'))")
    int policySchemaColumnCount();
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_policy")
    int depositPolicyCount();
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_policy_lock WHERE id=1")
    int depositPolicyLockCount();
    @Select("""
        SELECT (SELECT COUNT(*) FROM nx_cregis_deposit_event e WHERE NOT EXISTS
          (SELECT 1 FROM nx_cregis_deposit_policy_snapshot s WHERE s.project_id=e.project_id AND s.txid=CASE WHEN e.chain_id='195' THEN LOWER(e.txid) WHEN LOWER(e.txid) LIKE '0x%' THEN LOWER(e.txid) ELSE CONCAT('0x',LOWER(e.txid)) END AND s.chain_id=CASE e.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END AND s.token_id=CASE e.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END))
        + (SELECT COUNT(*) FROM nx_cregis_chain_observation o WHERE NOT EXISTS
          (SELECT 1 FROM nx_cregis_deposit_policy_snapshot s WHERE s.project_id=o.project_id AND s.txid=CASE WHEN o.chain_id='195' THEN LOWER(o.txid) WHEN LOWER(o.txid) LIKE '0x%' THEN LOWER(o.txid) ELSE CONCAT('0x',LOWER(o.txid)) END AND s.chain_id=CASE o.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END AND s.token_id=CASE o.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END))
        + (SELECT COUNT(*) FROM nx_cregis_deposit_delivery d WHERE d.accepted=1
          AND NOT (d.processed_at IS NOT NULL AND (d.reason <=> 'RECEIPT_INVALID') AND d.received_project_id IS NULL)
          AND NOT EXISTS (SELECT 1 FROM nx_cregis_deposit_policy_snapshot s
            WHERE s.project_id=COALESCE(d.received_project_id, CASE WHEN d.payload_sha256=SHA2(d.raw_json,256)
                THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(d.raw_json),d.raw_json,'{}'),'$.pid')) AS UNSIGNED) END)
              AND s.txid=CASE WHEN d.chain_id='195' THEN LOWER(d.txid) WHEN LOWER(d.txid) LIKE '0x%' THEN LOWER(d.txid) ELSE CONCAT('0x',LOWER(d.txid)) END
              AND s.chain_id=CASE d.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END
              AND s.token_id=CASE d.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END))
        + (SELECT COUNT(*) FROM nx_cregis_deposit_policy_snapshot s LEFT JOIN nx_cregis_deposit_policy p ON p.version=s.policy_version WHERE p.version IS NULL OR s.required_confirmations<15)
        """)
    long incompletePolicySnapshotCount();
    @Select("SELECT COUNT(*) FROM nx_cregis_risk_alert WHERE project_id=#{projectId} AND kind='AUTO_FORWARD_UNKNOWN' AND resolved_at IS NULL")
    int openAutoForwardUnknownAlertCount(long projectId);
    @Select("""
            SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
             AND TABLE_NAME IN ('nx_cregis_deposit_address','nx_cregis_deposit_delivery',
               'nx_cregis_deposit_event','nx_cregis_chain_observation','nx_cregis_chain_cursor',
               'nx_cregis_provision_gate','nx_cregis_deposit_incident','nx_cregis_address_pool_policy')
            """)
    int schemaTableCount();

    @Select("""
            SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
              AND TABLE_NAME IN ('nx_cregis_reconcile_watermark','nx_cregis_reconcile_run',
                                 'nx_cregis_risk_alert','nx_cregis_review_case','nx_cregis_switch_case')
            """)
    int controlTableCount();
    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
              AND TABLE_NAME='nx_cregis_provision_gate'
              AND COLUMN_NAME IN ('assign_enabled','credit_enabled','payout_enabled','version','switch_reason',
                                  'assign_emergency_reason','credit_emergency_reason','payout_emergency_reason','risk_pause_reason')
            """)
    int controlColumnCount();
    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS
             WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_cregis_deposit_delivery'
               AND COLUMN_NAME IN ('source_ip','signature_valid','timestamp_valid','ip_valid')
            """)
    int deliveryEvidenceColumnCount();

    @Select("""
            SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
             AND (TABLE_NAME='nx_cregis_deposit_address' AND INDEX_NAME IN
                    ('uk_cregis_address_user','uk_cregis_address_value')
               OR TABLE_NAME='nx_cregis_deposit_event' AND INDEX_NAME IN
                    ('uk_cregis_event_log','uk_cregis_event_cid'))
             AND SEQ_IN_INDEX=1 AND NON_UNIQUE=0
            """)
    int schemaUniqueIndexCount();

    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
             AND TABLE_NAME='nx_cregis_deposit_address'
             AND ((COLUMN_NAME='user_id' AND IS_NULLABLE='YES') OR COLUMN_NAME IN ('creation_block','verification_block'))
            """)
    int schemaPoolColumnCount();
    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
              AND (TABLE_NAME='nx_user_wallet' AND COLUMN_NAME='cregis_risk_held'
                OR TABLE_NAME='nx_cregis_deposit_event' AND COLUMN_NAME IN
                   ('canonical_until','last_canonical_checked_block','last_canonical_checked_hash'))
            """)
    int schemaRiskColumnCount();
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_address
             WHERE state IN ('VERIFYING','UNASSIGNED','READY','UNATTRIBUTED_HOLD')
               AND (creation_block IS NULL OR (state='READY' AND
                   (allocation_block IS NULL OR allocation_hash IS NULL)))
            """)
    int legacyAddressCount();
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_event
             WHERE status='CREDITED' AND (canonical_until IS NULL
                   OR last_canonical_checked_block IS NULL OR last_canonical_checked_hash IS NULL)
            """)
    int legacyCreditedEventCount();

    @Select("""
            SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
              AND TABLE_NAME='nx_deposit_order' AND INDEX_NAME='uk_deposit_chain_tx_asset_log'
              AND SEQ_IN_INDEX=1 AND NON_UNIQUE=0
            """)
    int depositOrderLogIndexCount();

    @Update("""
            UPDATE nx_cregis_provision_gate SET state='BUSY'
             WHERE id=1 AND state='IDLE' AND assign_enabled=1
            """)
    int claimProvisionGate();
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId}")
    int allocatedAddressCount(@Param("projectId") long projectId, @Param("chainId") String chainId);
    String POOL_SCOPE = "a.chain_id IN (#{chainId},CASE #{chainId} WHEN '2510' THEN '60' WHEN '60' THEN '2510' ELSE #{chainId} END)";
    String FREE_POOL_ADDRESSES = """
            FROM nx_cregis_deposit_address a
            WHERE a.project_id=#{projectId} AND a.address IS NOT NULL
              AND a.state='UNASSIGNED' AND a.user_id IS NULL AND a.purpose='WALLET_TOPUP'
              AND
            """+ POOL_SCOPE + """
              AND (a.chain_id='195' OR NOT EXISTS (
                SELECT 1 FROM nx_cregis_deposit_address other
                 WHERE other.project_id=a.project_id AND other.address=a.address
                   AND other.chain_id=CASE a.chain_id WHEN '2510' THEN '60' WHEN '60' THEN '2510' END
                   AND (other.user_id IS NOT NULL OR other.purpose<>'WALLET_TOPUP'
                        OR other.state NOT IN ('UNASSIGNED','VERIFYING')
                        OR (other.state='UNASSIGNED' AND other.chain_id=#{chainId}))))
            """;
    String DISTINCT_PENDING_POOL_ADDRESSES = """
            AND NOT (a.chain_id IN ('2510','60') AND a.state='VERIFYING' AND EXISTS (
                SELECT 1 FROM nx_cregis_deposit_address other
                 WHERE other.project_id=a.project_id AND other.address=a.address
                   AND other.chain_id=CASE a.chain_id WHEN '2510' THEN '60' WHEN '60' THEN '2510' END
                   AND other.state IN ('UNASSIGNED','READY','DIRECT_PURCHASE')))
            """;
    @Select("SELECT COUNT(*) " + FREE_POOL_ADDRESSES)
    int availableAddressCount(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Select("""
            SELECT p.enabled,p.target_count AS target,p.low_watermark AS lowWatermark,
                   p.batch_size AS batchSize,p.max_concurrency AS concurrency,r.refill_active AS refillActive,
                   UNIX_TIMESTAMP(r.retry_after)*1000 AS retryAfter,
                   CASE WHEN r.id=1 AND legacy_erc20.last_error='CREGIS_ADDRESS_QUOTA_EXCEEDED'
                        THEN legacy_erc20.last_error ELSE r.last_error END AS lastError,p.version
              FROM nx_cregis_address_pool_policy p JOIN nx_cregis_address_pool_policy r ON r.id=#{network.cursorId,javaType=int}
              LEFT JOIN nx_cregis_address_pool_policy legacy_erc20 ON legacy_erc20.id=2
             WHERE p.id=1
            """)
    Map<String,Object> poolPolicy(@Param("network") CregisNetwork network);
    @Update("UPDATE nx_cregis_address_pool_policy SET enabled=#{enabled},target_count=#{target},low_watermark=#{low},batch_size=#{batch},max_concurrency=#{concurrency},retry_after=NULL,last_error=NULL,version=version+1 WHERE id=1 AND version=#{version}")
    int updatePoolPolicy(@Param("enabled") boolean enabled,@Param("target") int target,@Param("low") int low,
            @Param("batch") int batch,@Param("concurrency") int concurrency,@Param("version") long version);
    @Update("""
            UPDATE nx_cregis_address_pool_policy SET retry_after=NULL,last_error=NULL
             WHERE id<>1 AND last_error='CREGIS_ADDRESS_QUOTA_EXCEEDED'
            """)
    int clearAdditionalPoolQuotaPauses();
    @Update("UPDATE nx_cregis_address_pool_policy SET refill_active=#{active} WHERE id=#{network.cursorId,javaType=int}")
    int setPoolRefillActive(@Param("network") CregisNetwork network,boolean active);
    @Select("""
            SELECT COUNT(DISTINCT COALESCE(a.address,CONCAT('row:',a.id)))
            FROM nx_cregis_deposit_address a WHERE a.project_id=#{projectId}
            AND a.state IN ('QUEUED','PROVISIONING','VERIFYING','UNKNOWN') AND
            """ + POOL_SCOPE + DISTINCT_PENDING_POOL_ADDRESSES)
    int outstandingAddressCount(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='PROVISIONING'")
    int submittingAddressCount(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='QUEUED'")
    int queuedAddressCount(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Insert("INSERT INTO nx_cregis_deposit_address(user_id,project_id,chain_id,request_id,state) VALUES(NULL,#{projectId},#{chainId},#{requestId},'QUEUED')")
    int enqueuePoolAddress(@Param("projectId") long projectId,@Param("chainId") String chainId,@Param("requestId") String requestId);
    @Select("SELECT id,request_id AS requestId FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='QUEUED' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED")
    Map<String,Object> lockQueuedAddress(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Select("""
            SELECT id,request_id AS requestId FROM nx_cregis_deposit_address WHERE project_id=#{projectId}
              AND chain_id=#{chainId} AND state='QUEUED' AND request_id LIKE 'evm-fallback-%'
             ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
    Map<String,Object> lockFallbackQueuedAddress(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_address WHERE project_id=#{projectId}
              AND chain_id=#{chainId} AND state IN ('QUEUED','PROVISIONING','VERIFYING','UNASSIGNED')
              AND request_id LIKE 'evm-fallback-%'
            """)
    int fallbackAddressPending(@Param("projectId") long projectId,@Param("chainId") String chainId);
    @Update("UPDATE nx_cregis_deposit_address SET state='PROVISIONING',creation_block=#{block},updated_at=NOW() WHERE id=#{id} AND state='QUEUED'")
    int claimQueuedAddress(@Param("id") long id,@Param("block") long block);
    @Update("UPDATE nx_cregis_deposit_address SET state='CANCELLED' WHERE id=#{id} AND state='QUEUED'")
    int cancelQueuedAddress(long id);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state='CANCELLED'
             WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='QUEUED' AND request_id NOT LIKE 'evm-fallback-%'
            """)
    int cancelNetworkQueue(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state='CANCELLED'
             WHERE project_id=#{projectId} AND chain_id='60' AND state='QUEUED' AND request_id NOT LIKE 'evm-%'
            """)
    int cancelLegacyErc20Queue(@Param("projectId") long projectId);
    @Update("UPDATE nx_cregis_deposit_address SET state='REJECTED' WHERE request_id=#{requestId} AND state='PROVISIONING'")
    int rejectPoolAttempt(String requestId);
    @Update("""
            UPDATE nx_cregis_address_pool_policy
               SET retry_after=CASE WHEN #{code}='CREGIS_ADDRESS_QUOTA_EXCEEDED' THEN NULL
                                    ELSE DATE_ADD(NOW(),INTERVAL #{seconds} SECOND) END,
                   last_error=#{code}
             WHERE id=#{network.cursorId,javaType=int}
               AND COALESCE(last_error,'')<>'CREGIS_ADDRESS_QUOTA_EXCEEDED'
            """)
    int pausePoolSubmission(@Param("network") CregisNetwork network,@Param("code") String code,@Param("seconds") int seconds);
    @Select("SELECT id,address,creation_block AS creationBlock,COALESCE(verification_block,creation_block) AS verificationBlock FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='VERIFYING' ORDER BY id LIMIT #{limit}")
    List<Map<String,Object>> verifyingCandidates(@Param("projectId") long projectId,@Param("chainId") String chainId,@Param("limit") int limit);
    @Select("""
            SELECT COUNT(DISTINCT COALESCE(a.address,CONCAT('row:',a.id)))
            FROM nx_cregis_deposit_address a WHERE a.project_id=#{projectId}
            AND a.state IN ('PROVISIONING','VERIFYING','UNKNOWN') AND
            """ + POOL_SCOPE + DISTINCT_PENDING_POOL_ADDRESSES)
    int pendingAddressCount(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Select("SELECT COUNT(*) FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='UNKNOWN'")
    int unknownAddressCount(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Update("UPDATE nx_cregis_deposit_address SET state='UNKNOWN' WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='PROVISIONING' AND updated_at < DATE_SUB(NOW(),INTERVAL 2 MINUTE)")
    int expireProvisioning(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Select("""
            SELECT COUNT(DISTINCT COALESCE(a.address,CONCAT('row:',a.id))) AS total,
                   COUNT(DISTINCT CASE WHEN a.state='READY' THEN a.address END) AS assigned,
                   COUNT(DISTINCT CASE WHEN a.state IN ('VERIFYING','PROVISIONING')
                     THEN COALESCE(a.address,CONCAT('row:',a.id)) END) AS verifying,
                   COALESCE(SUM(a.state='QUEUED'),0) AS queued,
                   COUNT(DISTINCT CASE WHEN a.state='UNKNOWN'
                     THEN COALESCE(a.address,CONCAT('row:',a.id)) END) AS `unknown`
              FROM nx_cregis_deposit_address a WHERE a.project_id=#{projectId} AND
            """ + POOL_SCOPE)
    Map<String, Object> addressPool(@Param("projectId") long projectId, @Param("chainId") String chainId);
    @Update("UPDATE nx_cregis_provision_gate SET state='IDLE' WHERE id=1 AND state='BUSY'")
    int releaseProvisionGate();
    @Update("""
            UPDATE nx_cregis_provision_gate
               SET state='BLOCKED',assign_enabled=0,credit_enabled=0,payout_enabled=0,
                   version=version+1,switch_reason='CREGIS_PROVISION_UNKNOWN',risk_pause_reason='CREGIS_PROVISION_UNKNOWN'
             WHERE id=1 AND state='BUSY'
            """)
    int blockProvisionGate();
    @Update("""
            UPDATE nx_cregis_provision_gate
               SET switch_reason=IF(state='BLOCKED' AND assign_enabled=0 AND credit_enabled=0 AND payout_enabled=0,
                                    switch_reason,'CREGIS_DEPOSIT_INCIDENT'),
                   state='BLOCKED',assign_enabled=0,credit_enabled=0,payout_enabled=0,
                   version=version+1,risk_pause_reason='CREGIS_DEPOSIT_INCIDENT'
             WHERE id=1 AND (state<>'BLOCKED' OR assign_enabled<>0 OR credit_enabled<>0 OR payout_enabled<>0 OR risk_pause_reason IS NULL)
            """)
    int blockProvisionGateAny();

    @Insert("""
            INSERT INTO nx_cregis_deposit_address
            (user_id,project_id,chain_id,request_id,state,creation_block)
            VALUES (NULL,#{projectId},#{chainId},#{requestId},'PROVISIONING',#{creationBlock})
            """)
    int insertPoolAttempt(@Param("projectId") long projectId, @Param("chainId") String chainId,
                          @Param("requestId") String requestId, @Param("creationBlock") long creationBlock);
    @Update("""
            UPDATE nx_cregis_deposit_address SET address=#{address},state='VERIFYING'
             WHERE request_id=#{requestId} AND state='PROVISIONING' AND user_id IS NULL
            """)
    int recordPoolCandidate(@Param("requestId") String requestId, @Param("address") String address);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state='UNKNOWN'
             WHERE request_id=#{requestId} AND state='PROVISIONING'
            """)
    int unknownPoolAttempt(@Param("requestId") String requestId);
    @Select("""
            SELECT a.id, a.address, a.creation_block AS creationBlock,
                   COALESCE(a.verification_block,a.creation_block) AS verificationBlock
              FROM nx_cregis_deposit_address a
             WHERE a.project_id=#{projectId} AND a.chain_id=#{chainId}
               AND a.state='VERIFYING' AND a.purpose='WALLET_TOPUP' AND a.user_id IS NULL
               AND EXISTS (
                   SELECT 1 FROM nx_cregis_address_resolution_case c
                    WHERE c.project_id=a.project_id AND c.address_id=a.id
                      AND CAST(c.chain_id AS BINARY)=CAST(a.chain_id AS BINARY)
                      AND c.outcome='ADDRESS_CREATED' AND c.status='RESOLVED'
                      AND CAST(c.confirmed_address AS BINARY)=CAST(a.address AS BINARY)
               )
             ORDER BY a.id LIMIT #{limit}
            """)
    List<Map<String,Object>> approvedVerifyingAddresses(@Param("projectId") long projectId,
                                                        @Param("chainId") String chainId, @Param("limit") int limit);

    @Select("""
            SELECT id,address,creation_block AS creationBlock,
                   COALESCE(verification_block,creation_block) AS verificationBlock FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId} AND state='VERIFYING'
             ORDER BY id LIMIT 1
            """)
    Map<String, Object> verifyingCandidate(@Param("projectId") long projectId,
                                            @Param("chainId") String chainId);
    @Update("""
            UPDATE nx_cregis_deposit_address SET verification_block=#{next}
             WHERE id=#{id} AND state='VERIFYING' AND user_id IS NULL
               AND COALESCE(verification_block,creation_block)=#{expected}
            """)
    int advanceCandidateVerification(@Param("id") long id, @Param("expected") long expected, @Param("next") long next);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state='UNASSIGNED'
             WHERE id=#{id} AND state='VERIFYING' AND user_id IS NULL
            """)
    int readyPoolCandidate(@Param("id") long id);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state=CASE WHEN state='RETIRED' THEN 'RETIRED_HOLD' ELSE 'UNATTRIBUTED_HOLD' END
             WHERE project_id=#{projectId} AND chain_id=#{chainId} AND address=#{address}
               AND state IN ('VERIFYING','UNASSIGNED','RETIRED') AND user_id IS NULL
            """)
    int holdPoolAddress(@Param("projectId") long projectId, @Param("chainId") String chainId,
                        @Param("address") String address);
    @Select("""
            SELECT id,address FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId}
               AND state='UNASSIGNED' AND user_id IS NULL
             ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
    Map<String, Object> lockUnassignedAddress(@Param("projectId") long projectId,
                                               @Param("chainId") String chainId);
    String POOL_CANDIDATE_FIELDS = "SELECT a.id,a.address,a.chain_id AS chainId,a.request_id AS requestId,UNIX_TIMESTAMP(a.created_at) AS createdSecond ";
    @Select(POOL_CANDIDATE_FIELDS + FREE_POOL_ADDRESSES + """
            ORDER BY EXISTS (
                SELECT 1 FROM nx_cregis_deposit_address other
                 WHERE other.project_id=a.project_id AND other.address=a.address
                   AND other.chain_id=CASE a.chain_id WHEN '2510' THEN '60' WHEN '60' THEN '2510' END
                   AND other.state='UNASSIGNED' AND other.user_id IS NULL
                   AND other.purpose='WALLET_TOPUP'
             ) DESC,FIND_IN_SET(a.address,#{checkedAddresses})>0 DESC,a.chain_id=#{chainId} DESC,RAND() LIMIT 5
            """)
    List<Map<String,Object>> prioritizedSharedPoolCandidates(@Param("projectId") long projectId,
            @Param("chainId") String chainId,@Param("checkedAddresses") String checkedAddresses);
    default List<Map<String,Object>> sharedPoolCandidates(long projectId,String chainId) {
        return prioritizedSharedPoolCandidates(projectId,chainId,"");
    }
    @Select(POOL_CANDIDATE_FIELDS + """
            FROM nx_cregis_deposit_address a
            WHERE a.project_id=#{projectId} AND a.chain_id=#{sourceChainId} AND a.id>#{afterId}
              AND a.address IS NOT NULL AND a.state='UNASSIGNED' AND a.user_id IS NULL
              AND a.purpose='WALLET_TOPUP' AND a.request_id NOT LIKE 'evm-fallback-%'
              AND NOT EXISTS (
                SELECT 1 FROM nx_cregis_deposit_address other
                 WHERE other.project_id=a.project_id AND other.address=a.address
                   AND other.chain_id=CASE a.chain_id WHEN '2510' THEN '60' WHEN '60' THEN '2510' END
              )
            ORDER BY a.id LIMIT 1
            """)
    Map<String,Object> unpairedPoolCandidate(@Param("projectId") long projectId,
            @Param("sourceChainId") String sourceChainId,@Param("afterId") long afterId);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_deposit_delivery
              WHERE chain_id='60' AND accepted=1 AND processed_at IS NULL
                AND (received_project_id=#{projectId} OR received_project_id IS NULL))
            """)
    boolean pendingErc20Delivery(@Param("projectId") long projectId);
    @Select(POOL_CANDIDATE_FIELDS + FREE_POOL_ADDRESSES + " ORDER BY a.id LIMIT #{offset},1")
    Map<String,Object> peekUnassignedAddress(@Param("projectId") long projectId,@Param("chainId") String chainId,@Param("offset") int offset);
    @Select("SELECT a.id,a.address " + FREE_POOL_ADDRESSES + " AND a.id=#{id} FOR UPDATE SKIP LOCKED")
    Map<String,Object> lockPoolCandidate(@Param("projectId") long projectId,@Param("chainId") String chainId,@Param("id") long id);
    @Select("""
            SELECT id,state,user_id AS userId,purpose,creation_block AS creationBlock
             FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId} AND address=#{address}
            """)
    Map<String,Object> addressOnNetwork(@Param("projectId") long projectId,@Param("chainId") String chainId,
                                       @Param("address") String address);
    @Insert("""
            INSERT INTO nx_cregis_deposit_address
             (project_id,chain_id,address,request_id,state,creation_block)
            VALUES(#{projectId},#{chainId},#{address},#{requestId},'VERIFYING',#{block})
            """)
    int trackSharedPoolAddress(@Param("projectId") long projectId,@Param("chainId") String chainId,
            @Param("address") String address,@Param("requestId") String requestId,@Param("block") long block);
    @Insert("""
            INSERT INTO nx_cregis_deposit_address
             (project_id,chain_id,address,request_id,state,creation_block,verification_block)
            VALUES(#{projectId},#{chainId},#{address},#{requestId},'UNASSIGNED',#{block},#{block})
            """)
    int addProvenPoolAddress(@Param("projectId") long projectId,@Param("chainId") String chainId,
            @Param("address") String address,@Param("requestId") String requestId,@Param("block") long block);
    @Update("""
            UPDATE nx_cregis_deposit_address SET state='DIRECT_PURCHASE',purpose='PURCHASE_DIRECT',
             purchase_intent_no=#{intent},allocation_block=#{block},allocation_hash=#{hash}
             WHERE id=#{id} AND state='UNASSIGNED' AND user_id IS NULL AND purpose='WALLET_TOPUP'
            """)
    int dedicatePoolAddress(@Param("id") long id,@Param("intent") String intent,
                            @Param("block") long block,@Param("hash") String hash);
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_chain_observation
                           WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND address=#{address})
                OR EXISTS(SELECT 1 FROM nx_cregis_deposit_event
                           WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND address=#{address})
                OR EXISTS(SELECT 1 FROM nx_cregis_deposit_delivery
                           WHERE chain_id=#{network.chainId,javaType=java.lang.String} AND address=#{address} AND accepted=1
                             AND (received_project_id=#{projectId} OR received_project_id IS NULL)
                             AND (#{ignoreWaitingAfter} IS NULL OR processed_at IS NOT NULL
                               OR NOT (last_error <=> 'CREGIS_ERC20_BINDING_PENDING')
                               OR received_block_number IS NULL OR received_block_number<=#{ignoreWaitingAfter}))
            """)
    boolean hasAddressActivityAt(@Param("network") CregisNetwork network,@Param("projectId") long projectId,
                               @Param("address") String address,@Param("ignoreWaitingAfter") Long ignoreWaitingAfter);
    default boolean hasAddressActivity(CregisNetwork network, long projectId, String address) {
        return hasAddressActivityAt(network, projectId, address, null);
    }
    @Update("""
            UPDATE nx_cregis_deposit_address
               SET user_id=#{userId},state='READY',allocation_block=#{block},allocation_hash=#{hash}
             WHERE id=#{id} AND state='UNASSIGNED' AND user_id IS NULL
            """)
    int assignPoolAddress(@Param("id") long id, @Param("userId") long userId,
                          @Param("block") long block, @Param("hash") String hash);
    @Select("SELECT next_block FROM nx_cregis_chain_cursor WHERE id=#{network.cursorId,javaType=int} FOR UPDATE")
    Long lockCursor(@Param("network") CregisNetwork network);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND address=#{address} AND block_number<=#{block}
            """)
    int addressObservationCount(@Param("network") CregisNetwork network,@Param("projectId") long projectId,
                                @Param("address") String address, @Param("block") long block);

    @Select("""
            SELECT state,assign_enabled AS assignEnabled,credit_enabled AS creditEnabled,
                   payout_enabled AS payoutEnabled,version,switch_reason AS switchReason,
                   assign_emergency_reason AS assignEmergencyReason,credit_emergency_reason AS creditEmergencyReason,
                   payout_emergency_reason AS payoutEmergencyReason,risk_pause_reason AS riskPauseReason,
                   updated_at AS updatedAt FROM nx_cregis_provision_gate WHERE id=1
            """)
    Map<String, Object> provisionGate();
    @Select("""
            SELECT state,assign_enabled AS assignEnabled,credit_enabled AS creditEnabled,
                   payout_enabled AS payoutEnabled,version,switch_reason AS switchReason,
                   updated_at AS updatedAt FROM nx_cregis_provision_gate WHERE id=1 FOR UPDATE
            """)
    Map<String, Object> lockProvisionGate();
    @Select("""
            WITH delivery_json AS (
              SELECT d.*, IF(JSON_VALID(raw_json),raw_json,'{}') AS payload
                FROM nx_cregis_deposit_delivery d
               WHERE accepted=1 AND reason<>'DUST_PENDING' AND (received_project_id=#{projectId} OR received_project_id IS NULL)
                 AND (processed_at IS NULL OR reason IN
                 ('PROVIDER_FAILED_HOLD','PROVIDER_MISMATCH_HOLD','CHAIN_MISMATCH_HOLD','PROVIDER_CONFLICT_HOLD',
                  'ADDRESS_UNATTRIBUTED','BEFORE_ALLOCATION','RECEIPT_INVALID','DISPUTED_RECEIPT'))
            ), delivery_snapshots AS (
              SELECT d.*,
                     CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(payload,'$.block_height')) REGEXP '^[0-9]{1,16}$'
                          THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.block_height')) AS UNSIGNED) END AS snapshot_block,
                     CASE WHEN signature_valid=1 AND timestamp_valid=1 AND ip_valid=1
                          AND JSON_VALID(raw_json)
                          AND JSON_TYPE(JSON_EXTRACT(payload,'$.pid'))='INTEGER'
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.pid'))=CAST(#{projectId} AS CHAR)
                          AND JSON_TYPE(JSON_EXTRACT(payload,'$.cid'))='INTEGER'
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.cid'))=CAST(cid AS CHAR)
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.chain_id'))=d.chain_id AND d.chain_id IN ('2510','60','195')
                          AND (d.chain_id='195' AND BINARY JSON_UNQUOTE(JSON_EXTRACT(payload,'$.token_id'))=BINARY 'TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t' OR d.chain_id IN ('2510','60') AND LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.token_id')))=CASE d.chain_id WHEN '60' THEN '0xdac17f958d2ee523a2206206994597c13d831ec7' ELSE '0x55d398326f99059ff775485246999027b3197955' END)
                          AND UPPER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.currency'))) IN
                            ('USDT',CASE d.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END,CASE d.chain_id WHEN '60' THEN '60@0XDAC17F958D2EE523A2206206994597C13D831EC7' WHEN '195' THEN '195@TR7NHQJEKQXGTCI8Q8ZY4PL8OTSZGJLJ6T' ELSE '2510@0X55D398326F99059FF775485246999027B3197955' END)
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.status'))='1'
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.block_height')) REGEXP '^[0-9]{1,16}$'
                          AND LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.txid'))) REGEXP '^(0x)?[0-9a-f]{64}$'
                          AND CASE WHEN d.chain_id='195' THEN LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.txid'))) ELSE CONCAT('0x',RIGHT(LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.txid'))),64)) END=LOWER(txid)
                          AND CASE WHEN d.chain_id='195' THEN BINARY JSON_UNQUOTE(JSON_EXTRACT(payload,'$.address'))=BINARY address ELSE LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.address')))=LOWER(address) END
                          AND gross_amount>0
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.nonce')) REGEXP '^[A-Za-z0-9]{6}$'
                          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.sign')) REGEXP '^[0-9a-fA-F]{32}$'
                          THEN 1 ELSE 0 END AS snapshot_valid
                FROM delivery_json d
            ), delivery_exposure AS (
              SELECT MAX(CASE WHEN gross_amount>0 THEN gross_amount END) AS amount
                FROM delivery_snapshots d
               WHERE snapshot_valid=0 OR (
                 NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_event e
                             WHERE e.project_id=#{projectId} AND e.chain_id=d.chain_id AND e.cid=d.cid
                               AND e.txid=d.txid AND e.address=d.address
                               AND e.gross_amount=d.gross_amount AND e.block_number=d.snapshot_block)
                 AND NOT EXISTS(SELECT 1 FROM nx_cregis_chain_observation o
                                 WHERE o.project_id=#{projectId} AND o.chain_id=d.chain_id AND o.txid=d.txid AND o.address=d.address
                                   AND CAST(o.raw_amount AS DECIMAL(36,18))=d.gross_amount
                                   AND o.block_number=d.snapshot_block))
               GROUP BY CASE WHEN snapshot_valid=1 THEN 0 ELSE id END,
                        cid,txid,address,gross_amount,snapshot_block
            )
            SELECT
              COALESCE((SELECT SUM(gross_amount) FROM nx_cregis_deposit_event
                         WHERE project_id=#{projectId} AND status IN
                         ('REVIEW_HOLD','REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')),0)
              + COALESCE((SELECT SUM(CASE WHEN o.status='MATCHED_PRECISION_HOLD'
                                           THEN CAST(o.raw_amount AS DECIMAL(20,8))
                                           ELSE CAST(o.raw_amount AS DECIMAL(36,18)) END)
                            FROM nx_cregis_chain_observation o
                           WHERE o.project_id=#{projectId} AND o.status NOT IN ('MATCHED','REFUNDED','DUST_HOLD','DUST_CLOSED')
                             AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_event e
                                             WHERE e.project_id=o.project_id AND e.chain_id=o.chain_id
                                               AND e.txid=o.txid AND e.log_index=o.log_index)),0)
              + (SELECT CASE WHEN COUNT(*)<>COUNT(amount) THEN NULL ELSE COALESCE(SUM(amount),0) END
                   FROM delivery_exposure)
              + COALESCE((SELECT SUM(w.amount) FROM nx_withdrawal_order w
                           WHERE w.asset='USDT' AND w.is_deleted=0
                             AND w.status NOT IN ('CONFIRMED','FAILED','REFUNDED','CANCELLED','REJECTED')
                             AND (#{includeInternalWithdrawalReservations}
                               OR w.status NOT IN ('REVIEW_PENDING','REVIEW_PASSED','EXTENDED_HOLD','FROZEN')
                               OR w.d5_payout_source IS NOT NULL OR w.d5_provider_cid IS NOT NULL
                               OR w.d5_provider_idempotency_key IS NOT NULL OR w.chain_broadcast_attempts<>0
                               OR w.chain_submitted_at IS NOT NULL OR w.chain_tx_hash IS NOT NULL)),0)
            """)
    BigDecimal unresolvedExposure(@Param("projectId") long projectId,
            @Param("includeInternalWithdrawalReservations") boolean includeInternalWithdrawalReservations);
    @Update("""
            UPDATE nx_cregis_provision_gate
               SET assign_enabled=0,credit_enabled=0,payout_enabled=0,
                   assign_emergency_reason=SUBSTRING(#{reason},11),credit_emergency_reason=SUBSTRING(#{reason},11),
                   payout_emergency_reason=SUBSTRING(#{reason},11),state='BLOCKED',switch_reason=#{reason},version=version+1
             WHERE id=1 AND version=#{expectedVersion}
            """)
    int forceEmergencyOff(@Param("reason") String reason,
                          @Param("expectedVersion") long expectedVersion);
    @Update("""
            UPDATE nx_cregis_provision_gate
               SET assign_enabled=#{assign},credit_enabled=#{credit},payout_enabled=#{payout},
                   assign_emergency_reason=IF(#{assign}=1,NULL,assign_emergency_reason),
                   credit_emergency_reason=IF(#{credit}=1,NULL,credit_emergency_reason),
                   payout_emergency_reason=IF(#{payout}=1,NULL,payout_emergency_reason),
                   risk_pause_reason=IF(#{assign}=1 OR #{credit}=1 OR #{payout}=1,NULL,risk_pause_reason),
                   state=IF(#{assign}=1 OR #{credit}=1 OR #{payout}=1,'IDLE','BLOCKED'),
                   switch_reason=#{reason},version=version+1
             WHERE id=1 AND version=#{expectedVersion}
            """)
    int setSwitches(@Param("assign") int assign, @Param("credit") int credit,
                    @Param("payout") int payout, @Param("reason") String reason,
                    @Param("expectedVersion") long expectedVersion);
    @Insert("""
            INSERT IGNORE INTO nx_cregis_risk_alert(project_id,alert_key,severity,kind,evidence)
            VALUES(#{projectId},#{key},#{severity},#{kind},#{evidence})
            """)
    int insertRiskAlert(@Param("projectId") long projectId, @Param("key") String key,
                        @Param("severity") String severity, @Param("kind") String kind,
                        @Param("evidence") String evidence);
    @Insert("""
            INSERT IGNORE INTO nx_cregis_risk_alert(project_id,alert_key,severity,kind,evidence,txid,address,network)
            VALUES(#{projectId},#{key},#{severity},#{kind},#{evidence},#{txid},#{address},#{network})
            """)
    int insertChainRiskAlert(@Param("projectId") long projectId, @Param("key") String key,
                             @Param("severity") String severity, @Param("kind") String kind,
                             @Param("evidence") String evidence, @Param("txid") String txid,
                             @Param("address") String address, @Param("network") String network);
    @Select("""
            SELECT id,alert_key AS alertKey,severity,kind,evidence,created_at AS createdAt,txid,address,network
              FROM nx_cregis_risk_alert WHERE project_id=#{projectId}
               AND severity IN ('P0','P1') AND resolved_at IS NULL
             ORDER BY id DESC LIMIT 50
            """)
    List<Map<String, Object>> riskAlerts(@Param("projectId") long projectId);
    @Select("""
            SELECT id,alert_key AS alertKey,severity,kind,evidence,created_at AS createdAt,txid,address,network
              FROM nx_cregis_risk_alert WHERE project_id=#{projectId}
               AND severity IN ('P0','P1') AND resolved_at IS NULL AND id<#{beforeId}
             ORDER BY id DESC LIMIT 50
            """)
    List<Map<String, Object>> riskAlertsBefore(@Param("projectId") long projectId,
                                                @Param("beforeId") long beforeId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_risk_alert WHERE project_id=#{projectId}
              AND severity IN ('P0','P1') AND resolved_at IS NULL
            """)
    int openRiskAlertCount(@Param("projectId") long projectId);
    @Select("""
            SELECT TIMESTAMPDIFF(SECOND,created_at,NOW()) FROM nx_cregis_risk_alert
             WHERE project_id=#{projectId} AND alert_key=#{key}
            """)
    Long riskAlertAgeSeconds(@Param("projectId") long projectId, @Param("key") String key);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_risk_alert
             WHERE project_id=#{projectId} AND severity='P0' AND resolved_at IS NULL
            """)
    int openCriticalAlertCount(@Param("projectId") long projectId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_risk_alert
             WHERE project_id=#{projectId} AND severity='P0'
               AND kind<>'UNRESOLVED_EXPOSURE' AND resolved_at IS NULL
            """)
    int openNonExposureCriticalAlertCount(@Param("projectId") long projectId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_risk_alert
             WHERE project_id=#{projectId} AND severity='P0'
               AND kind<>'MANUAL_EMERGENCY_OFF' AND resolved_at IS NULL
            """)
    int openCriticalAlertCountExceptManual(@Param("projectId") long projectId);
    // D1 keeps the evidence. Only unresolved platform incidents stop unrelated payments.
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_cregis_risk_alert a
                 WHERE a.project_id=#{projectId} AND a.resolved_at IS NULL AND a.severity='P0'
                   AND a.kind NOT IN ('MANUAL_EMERGENCY_OFF','PROVIDER_ORPHAN','REFUND_LATE_EVIDENCE')
                   AND NOT (a.kind='PLATFORM_ORPHAN' AND EXISTS (
                       SELECT 1 FROM nx_cregis_deposit_event e
                         JOIN nx_cregis_reorg_resolution r ON r.event_id=e.id AND r.project_id=e.project_id
                        WHERE e.project_id=a.project_id AND e.txid=a.txid
                          AND a.alert_key=CONCAT('credited-provider-missing-',e.cid)))
            ) OR EXISTS (
                SELECT 1 FROM nx_cregis_deposit_address a
                 WHERE a.project_id=#{projectId} AND (a.state='UNKNOWN'
                    OR (a.state IN ('READY','VERIFYING','UNASSIGNED','UNATTRIBUTED_HOLD','RETIRED','RETIRED_HOLD')
                        AND a.creation_block IS NULL)
                    OR (a.state='READY' AND (a.user_id IS NULL OR a.allocation_block IS NULL OR a.allocation_hash IS NULL))
                    OR (a.state='VERIFYING' AND EXISTS (
                        SELECT 1 FROM nx_cregis_address_resolution_case c
                         WHERE c.project_id=a.project_id AND c.address_id=a.id
                           AND c.outcome='ADDRESS_CREATED' AND c.status='RESOLVED')))
            )
            """)
    boolean hasPlatformDepositRisk(@Param("projectId") long projectId);

    @Insert("""
            INSERT INTO nx_cregis_risk_alert(project_id,alert_key,severity,kind,evidence)
            VALUES(#{projectId},#{key},'P0','ADDRESS_INTEGRITY',#{evidence})
            ON DUPLICATE KEY UPDATE resolved_at=NULL,evidence=#{evidence}
            """)
    int flagAddressIntegrity(@Param("projectId") long projectId, @Param("key") String key,
                             @Param("evidence") String evidence);

    default void blockAddressIntegrity(long projectId, String reason, String detail) {
        blockProvisionGateAny();
        flagAddressIntegrity(projectId, "integrity-" + reason, reason + ": " + detail);
    }

    @Update("""
            UPDATE nx_cregis_risk_alert SET resolved_at=NOW()
             WHERE project_id=#{projectId} AND kind='MANUAL_EMERGENCY_OFF'
               AND resolved_at IS NULL
            """)
    int resolveManualEmergencyAlerts(@Param("projectId") long projectId);
    @Select("""
            SELECT id,evidence FROM nx_cregis_risk_alert
             WHERE project_id=#{projectId} AND kind='DEPOSIT_PENDING' AND resolved_at IS NULL
             ORDER BY id<=#{afterId},id LIMIT 20
            """)
    List<Map<String,Object>> pendingProviderRows(@Param("projectId") long projectId,@Param("afterId") long afterId);

    @Update("""
            UPDATE nx_cregis_risk_alert SET resolved_at=NOW()
             WHERE project_id=#{projectId} AND id=#{id} AND kind='DEPOSIT_PENDING' AND resolved_at IS NULL
            """)
    int resolveProviderRow(@Param("projectId") long projectId,@Param("id") long id);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    Long lockActiveUser(@Param("userId") long userId);
    @Select("SELECT EXISTS(SELECT 1 FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0)")
    boolean userIsActive(@Param("userId") long userId);
    @Select("""
            SELECT id,chain_id AS chainId,user_id AS userId,address,state,created_at AS createdAt
              FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND state IN ('UNKNOWN','PROVISIONING','VERIFYING','UNATTRIBUTED_HOLD','RETIRED_HOLD')
             ORDER BY id LIMIT 50
            """)
    List<Map<String, Object>> uncertainAddresses(@Param("projectId") long projectId);
    @Select("""
            SELECT e.id,e.chain_id AS chainId,e.user_id AS userId,CAST(e.cid AS CHAR) AS cid,
                   e.txid,e.address,e.gross_amount AS grossAmount,e.status,e.created_at AS createdAt,
                   CASE WHEN e.status IN ('REVIEW_HOLD','DUST_HOLD') THEN e.hold_reason END AS holdReason,
                   CASE WHEN e.status='REVIEW_HOLD' AND e.hold_reason='USER_NOT_ACTIVE' THEN u.status END AS userStatus
              FROM nx_cregis_deposit_event e
              LEFT JOIN nx_user u ON u.id=e.user_id AND e.hold_reason='USER_NOT_ACTIVE'
             WHERE e.project_id=#{projectId} AND e.status IN
               ('DUST_HOLD','REVIEW_HOLD','REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')
               AND (e.status<>'DUST_HOLD' OR NOT EXISTS (
                   SELECT 1 FROM nx_cregis_exception_source s
                    WHERE s.project_id=e.project_id AND s.chain_id=e.chain_id AND s.txid=e.txid
                      AND s.log_index=e.log_index AND s.cid=e.cid AND s.address=e.address
                      AND s.gross_amount=e.gross_amount AND s.state='TEST_CLOSED' AND s.operation_kind='TEST_CLOSE'
               ))
             ORDER BY e.id DESC LIMIT 50
            """)
    List<Map<String, Object>> heldDeposits(@Param("projectId") long projectId);
    @Select("""
            SELECT CONCAT('precision-',id) AS id,CAST(id AS CHAR) AS observationId,
                   chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   status,checked_at AS createdAt
              FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND status='MATCHED_PRECISION_HOLD'
             ORDER BY id DESC LIMIT 50
            """)
    List<Map<String, Object>> matchedPrecisionHolds(@Param("projectId") long projectId);

    // Discovery inserts one immutable policy snapshot per transaction. A closed observation's
    // checked_at records its disposition, which can be much later than discovery.
    @Select("""
            <script>
            SELECT CAST(o.id AS CHAR) AS observationId,
                   CASE o.chain_id WHEN '2510' THEN 'BEP20' WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' END AS network,
                   o.txid,o.log_index AS logIndex,o.address,CAST(a.user_id AS CHAR) AS userId,
                   e.transfer_from_address AS fromAddress,o.raw_amount AS rawAmount,
                   DATE_FORMAT(s.created_at,'%Y-%m-%d %H:%i:%s') AS observedAt,
                   IF(o.last_error='DUST_AUTO_CLOSED','AUTO_CLOSED','MANUAL_CLOSED') AS result,
                   DATE_FORMAT(o.checked_at,'%Y-%m-%d %H:%i:%s') AS closedAt
              FROM nx_cregis_chain_observation o
              JOIN nx_cregis_deposit_policy_snapshot s ON s.project_id=o.project_id
               AND s.chain_id=CASE o.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END
               AND s.token_id=CASE o.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END
               AND s.txid=CASE WHEN o.chain_id='195' OR LOWER(o.txid) LIKE '0x%' THEN LOWER(o.txid)
                               ELSE CONCAT('0x',LOWER(o.txid)) END
              LEFT JOIN nx_cregis_deposit_address a ON a.project_id=o.project_id
               AND a.chain_id=o.chain_id AND a.address=o.address AND o.block_number&gt;a.allocation_block
              LEFT JOIN nx_cregis_deposit_event e ON e.project_id=o.project_id AND e.chain_id=o.chain_id
               AND e.txid=o.txid AND e.log_index=o.log_index
             WHERE o.project_id=#{projectId} AND o.status='DUST_CLOSED'
              <if test='chainId != null'>AND o.chain_id=#{chainId}</if>
              <if test='date.fromInclusive != null'>AND s.created_at&gt;=#{date.fromInclusive}</if>
              <if test='date.toExclusive != null'>AND s.created_at&lt;#{date.toExclusive}</if>
            """ + FinanceCustomerOrderSql.START + "a.user_id" + FinanceCustomerOrderSql.END + """
               AND (#{cursor}=0 OR o.id &lt; #{cursor}) ORDER BY o.id DESC LIMIT 51
            </script>
            """)
    List<Map<String,Object>> dustRecords(@Param("projectId") long projectId,@Param("chainId") String chainId,
            @Param("date") BusinessDateWindow date,@Param("cursor") long cursor,
            @Param("scope") ReadScope scope,@Param("advisorAdminId") Long advisorAdminId);

    @Update("""
            UPDATE nx_cregis_chain_observation o SET status='DUST_CLOSED',last_error='DUST_AUTO_CLOSED',checked_at=NOW()
             WHERE o.project_id=#{projectId} AND o.id=#{id}
               AND o.status IN ('PROVIDER_MISSING','DUST_HOLD','MATCHED_PRECISION_HOLD','UNATTRIBUTED_HOLD',
                                'CHAIN_MISMATCH_HOLD','MATCHED')
               AND CAST(o.raw_amount AS DECIMAL(65,18))>=0 AND CAST(o.raw_amount AS DECIMAL(65,18))<0.01
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_exception_source s WHERE s.project_id=o.project_id
                      AND s.chain_id=o.chain_id AND s.txid=o.txid AND s.log_index=o.log_index AND s.state<>'AVAILABLE')
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_event e WHERE e.project_id=o.project_id
                      AND e.chain_id=o.chain_id AND e.txid=o.txid AND e.log_index=o.log_index AND e.status<>'DUST_CLOSED')
            """)
    int autoCloseDust(@Param("projectId") long projectId,@Param("id") long id);

    // Direct purchase addresses leave the pool scan and have their own next block after allocation.
    @Select("""
            SELECT EXISTS(
                SELECT 1 FROM nx_cregis_deposit_address a
                  LEFT JOIN nx_cregis_chain_cursor c ON c.id=#{network.cursorId,javaType=int}
                  LEFT JOIN nx_purchase_payment_intent p ON p.intent_no=a.purchase_intent_no
                       AND p.provider_project=a.project_id AND p.address=a.address
                       AND p.payment_method=CASE a.chain_id WHEN '2510' THEN 'CREGIS_USDT_BSC'
                           WHEN '60' THEN 'CREGIS_USDT_ERC20' WHEN '195' THEN 'CREGIS_USDT_TRC20' END
                 WHERE a.project_id=#{projectId} AND a.chain_id=#{network.chainId,javaType=java.lang.String}
                   AND a.address=#{address} AND a.creation_block<=#{height}
                   AND ((a.state IN ('VERIFYING','UNASSIGNED','READY','UNATTRIBUTED_HOLD','RETIRED','RETIRED_HOLD')
                         AND c.next_block>#{height})
                     OR (a.state='DIRECT_PURCHASE' AND a.allocation_block<#{height} AND p.scan_block>#{height})))
            """)
    boolean dustAddressScanned(@Param("projectId") long projectId, @Param("network") CregisNetwork network,
                               @Param("address") String address, @Param("height") long height);

    // A saved first CID already proves a complete scan. Replays never move the closure time.
    @Update("""
            UPDATE nx_cregis_chain_observation o
               SET dust_first_cid=COALESCE(dust_first_cid,#{cid}),
                   dust_changed_cid=IF(dust_first_cid<>#{cid},#{cid},NULL),
                   dust_cid_changed_at=IF(dust_first_cid<>#{cid},NOW(3),NULL)
             WHERE o.project_id=#{projectId} AND o.id=#{id} AND o.status='DUST_CLOSED'
               AND o.dust_changed_cid IS NULL
               AND ((#{scanned} AND o.dust_first_cid IS NULL) OR o.dust_first_cid<>#{cid})
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_event e WHERE e.project_id=o.project_id
                      AND e.chain_id=o.chain_id AND e.txid=o.txid AND e.log_index=o.log_index)
            """)
    int recordDustCid(@Param("projectId") long projectId, @Param("id") long id,
                      @Param("cid") long cid, @Param("scanned") boolean scanned);

    @Select("""
            SELECT id,chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   block_number AS blockNumber FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND status IN ('DUST_HOLD','MATCHED_PRECISION_HOLD','UNATTRIBUTED_HOLD','CHAIN_MISMATCH_HOLD')
               AND CAST(raw_amount AS DECIMAL(65,18))<0.01 ORDER BY id LIMIT 50
            """)
    List<Map<String,Object>> historicalDust(@Param("projectId") long projectId);

    @Select("""
            SELECT o.id,o.chain_id AS chainId,o.txid,o.log_index AS logIndex,o.address,o.raw_amount AS rawAmount,
                   o.block_number AS blockNumber FROM nx_cregis_chain_observation o
             WHERE o.project_id=#{projectId} AND o.status IN ('DUST_HOLD','MATCHED_PRECISION_HOLD')
               AND CAST(o.raw_amount AS DECIMAL(65,18))>=0.01 AND CAST(o.raw_amount AS DECIMAL(65,18))<5
               AND CAST(o.raw_amount AS DECIMAL(65,18))=CAST(o.raw_amount AS DECIMAL(20,8))
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_event e WHERE e.project_id=o.project_id
                       AND e.chain_id=o.chain_id AND e.txid=o.txid AND e.log_index=o.log_index)
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_exception_source s WHERE s.project_id=o.project_id
                       AND s.chain_id=o.chain_id AND s.txid=o.txid AND s.log_index=o.log_index AND s.state<>'AVAILABLE')
             ORDER BY o.id<=#{afterId},o.id LIMIT 20
            """)
    List<Map<String,Object>> formerSmallObservations(@Param("projectId") long projectId,@Param("afterId") long afterId);

    @Select("""
            SELECT e.id,e.chain_id AS chainId,e.cid,e.txid,e.address,e.gross_amount AS grossAmount,
                   e.block_number AS blockNumber,e.log_index AS logIndex,e.block_hash AS blockHash
              FROM nx_cregis_deposit_event e
             WHERE e.project_id=#{projectId} AND e.status='DUST_HOLD'
               AND (e.hold_reason='BELOW_MINIMUM' OR (e.hold_reason IS NULL AND e.gross_amount<5))
               AND e.ledger_id IS NULL AND NOT EXISTS (SELECT 1 FROM nx_cregis_review_case c
                       WHERE c.event_id=e.id AND c.project_id=e.project_id AND c.status='MAKER_DONE')
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_exception_source s WHERE s.project_id=e.project_id
                       AND s.chain_id=e.chain_id AND s.txid=e.txid AND s.log_index=e.log_index AND s.state<>'AVAILABLE')
             ORDER BY e.id<=#{afterId},e.id LIMIT 20
            """)
    List<Map<String,Object>> formerMinimumHolds(@Param("projectId") long projectId,@Param("afterId") long afterId);

    @Update("""
            UPDATE nx_cregis_deposit_event SET status='DUST_CLOSED',hold_reason='DUST_AUTO_CLOSED'
             WHERE id=#{id} AND status='DUST_HOLD' AND gross_amount<0.01 AND ledger_id IS NULL
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_exception_source s WHERE s.project_id=nx_cregis_deposit_event.project_id
                       AND s.chain_id=nx_cregis_deposit_event.chain_id AND s.txid=nx_cregis_deposit_event.txid
                       AND s.log_index=nx_cregis_deposit_event.log_index AND s.state<>'AVAILABLE')
            """)
    int closeFormerDustEvent(@Param("id") long id);

    @Select("""
            SELECT COUNT(*)=8 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND NUMERIC_SCALE>=8
              AND (TABLE_NAME,COLUMN_NAME) IN (('nx_cregis_deposit_event','gross_amount'),('nx_cregis_deposit_event','net_amount'),
                   ('nx_user_wallet','usdt_available'),('nx_wallet_ledger','amount'),('nx_deposit_order','amount'),
                   ('nx_cregis_exception_source','gross_amount'),('nx_treasury_reserve_ledger','amount_usd'),
                   ('nx_support_payment_attribution','amount'))
            """)
    boolean supportsEightDecimalDeposits();

    String DUST_OBSERVATION = """
            SELECT CAST(o.id AS CHAR) AS observationId,o.chain_id AS chainId,
                   CASE o.chain_id WHEN '2510' THEN 'BEP20' WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' END AS network,
                   o.txid,o.log_index AS logIndex,o.address,CAST(a.user_id AS CHAR) AS userId,
                   o.raw_amount AS rawAmount,o.status,o.last_error AS holdReason,
                   DATE_FORMAT(o.checked_at,'%Y-%m-%d %H:%i:%s') AS observedAt
              FROM nx_cregis_chain_observation o
              LEFT JOIN nx_cregis_deposit_address a ON a.project_id=o.project_id
                    AND a.chain_id=o.chain_id AND a.address=o.address
             WHERE o.project_id=#{projectId}
            """;
    @Select(DUST_OBSERVATION + " AND o.status='DUST_HOLD' ORDER BY o.id DESC LIMIT 50")
    List<Map<String, Object>> dustObservations(@Param("projectId") long projectId);
    @Select(DUST_OBSERVATION + " AND o.id=#{id} FOR UPDATE")
    Map<String, Object> lockDustObservation(@Param("projectId") long projectId, @Param("id") long id);
    @Update("""
            UPDATE nx_cregis_chain_observation
               SET status='DUST_CLOSED',last_error='DUST_NOT_CREDITED',checked_at=NOW()
             WHERE project_id=#{projectId} AND id=#{id} AND status='DUST_HOLD'
            """)
    int closeDustObservation(@Param("projectId") long projectId, @Param("id") long id);

    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId}
               AND status IN ('REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')
            """)
    int criticalHeldDepositCount(@Param("projectId") long projectId);
    @Select("""
            SELECT id,chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   status,last_error AS lastError,checked_at AS checkedAt,attempts,
                   CASE WHEN last_error IN ('TRADE_AMBIGUOUS','AMOUNT_REQUIRES_REVIEW','ADDRESS_UNATTRIBUTED','BEFORE_ALLOCATION')
                        THEN last_error END AS reason,
                   first_failed_at AS firstFailedAt,last_attempt_at AS lastAttemptAt
              FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND status IN
               ('PROVIDER_MISSING','UNATTRIBUTED_HOLD','CHAIN_MISMATCH_HOLD')
             ORDER BY id DESC LIMIT 50
            """)
    List<Map<String, Object>> providerMissing(@Param("projectId") long projectId);
    @Select("""
            SELECT EXISTS(
                SELECT 1 FROM nx_cregis_chain_observation
                 WHERE project_id=#{projectId}
                   AND (status IN ('UNATTRIBUTED_HOLD','CHAIN_MISMATCH_HOLD')
                        OR (status='PROVIDER_MISSING' AND last_error IN
                            ('CREGIS_CHAIN_ADDRESS_UNATTRIBUTED','CREGIS_CHAIN_BEFORE_ALLOCATION',
                             'CREGIS_CHAIN_LOG_MISMATCH','CREGIS_TRADE_AMBIGUOUS')))
            )
            """)
    boolean hasConflictingDepositObservation(@Param("projectId") long projectId);
    @Select("""
            SELECT d.id,d.chain_id AS chainId,d.cid,d.txid,d.address,d.gross_amount AS grossAmount,
                   d.last_error AS lastError,d.created_at AS createdAt,d.attempts,
                   d.first_failed_at AS firstFailedAt,d.last_attempt_at AS lastAttemptAt
              FROM nx_cregis_deposit_delivery d
             WHERE d.accepted=1 AND d.processed_at IS NULL AND d.reason<>'DUST_PENDING' AND d.last_error IS NOT NULL
               AND (d.received_project_id=#{projectId} OR d.received_project_id IS NULL)
             ORDER BY d.id DESC LIMIT 50
            """)
    List<Map<String, Object>> failedDeliveries(@Param("projectId") long projectId);
    @Select("""
            SELECT id,chain_id AS chainId,cid,txid,address,gross_amount AS grossAmount,reason,created_at AS createdAt,
                   CASE WHEN d.reason IN ('ADDRESS_UNATTRIBUTED','BEFORE_ALLOCATION') THEN (
                       SELECT CASE WHEN COUNT(*)=1 THEN CAST(MIN(o.id) AS CHAR) END
                         FROM nx_cregis_chain_observation o
                        WHERE o.project_id=d.received_project_id AND o.chain_id=d.chain_id AND o.txid=d.txid
                          AND CAST(o.address AS BINARY)=CAST(d.address AS BINARY)
                          AND CAST(o.raw_amount AS DECIMAL(65,18))=d.original_amount
                          AND o.block_number=d.received_block_number AND o.status='UNATTRIBUTED_HOLD'
                   ) END AS observationId
              FROM (
                  SELECT delivery.*, JSON_VALUE(IF(JSON_VALID(raw_json) AND payload_sha256=SHA2(raw_json,256),raw_json,NULL),
                             '$.amount' RETURNING DECIMAL(65,18) NULL ON EMPTY NULL ON ERROR) AS original_amount
                    FROM nx_cregis_deposit_delivery delivery
              ) d
             WHERE accepted=1 AND processed_at IS NOT NULL AND reason IN
                   ('PROVIDER_FAILED_HOLD','PROVIDER_MISMATCH_HOLD','PROVIDER_CONFLICT_HOLD','CHAIN_MISMATCH_HOLD',
                    'CHAIN_AMOUNT_PRECISION_MISMATCH','ADDRESS_UNATTRIBUTED','BEFORE_ALLOCATION','RECEIPT_INVALID','DISPUTED_RECEIPT')
               AND (received_project_id=#{projectId} OR received_project_id IS NULL)
               AND (#{beforeId}=0 OR id<#{beforeId})
               AND NOT (d.reason IN ('ADDRESS_UNATTRIBUTED','BEFORE_ALLOCATION') AND EXISTS (
                   SELECT 1 FROM nx_cregis_chain_observation o
                    WHERE o.project_id=#{projectId} AND o.chain_id=d.chain_id AND o.txid=d.txid
                      AND CAST(o.address AS BINARY)=CAST(d.address AS BINARY)
                      AND CAST(o.raw_amount AS DECIMAL(65,18))=d.original_amount
                      AND (d.received_block_number IS NULL OR o.block_number=d.received_block_number)
                      AND o.status IN ('MATCHED','REFUNDED')
               ))
             ORDER BY id DESC LIMIT 51
            """)
    List<Map<String, Object>> heldDeliveries(@Param("projectId") long projectId, @Param("beforeId") long beforeId);
    @Select("""
            SELECT id,chain_id AS chainId,cid,txid,address,gross_amount AS grossAmount,reason,
                   last_error AS lastError,created_at AS createdAt,wait_reason AS waitReason,
                   TIMESTAMPDIFF(SECOND,created_at,NOW()) AS ageSeconds
              FROM nx_cregis_deposit_delivery
             WHERE accepted=1 AND processed_at IS NULL AND reason<>'DUST_PENDING'
               AND (#{projectId} IS NULL OR received_project_id=#{projectId} OR received_project_id IS NULL)
             ORDER BY id LIMIT 50
            """)
    List<Map<String, Object>> pendingAcceptedDeliveries(@Param("projectId") Long projectId);
    default List<Map<String, Object>> pendingAcceptedDeliveries() { return pendingAcceptedDeliveries(null); }
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_delivery WHERE accepted=1 AND processed_at IS NULL AND reason<>'DUST_PENDING' AND id<>#{exceptId}
               AND (#{projectId} IS NULL OR received_project_id=#{projectId} OR received_project_id IS NULL)
            """)
    int pendingAcceptedDeliveryCount(@Param("projectId") Long projectId, @Param("exceptId") long exceptId);
    default int pendingAcceptedDeliveryCount(long exceptId) { return pendingAcceptedDeliveryCount(null, exceptId); }
    @Select("""
            SELECT raw_json AS rawJson FROM nx_cregis_deposit_delivery
             WHERE accepted=1 AND processed_at IS NULL AND id<>#{exceptId}
               AND (#{projectId} IS NULL OR received_project_id=#{projectId} OR received_project_id IS NULL)
             ORDER BY id
            """)
    List<Map<String, Object>> pendingAcceptedDeliveryEvidence(@Param("projectId") Long projectId, @Param("exceptId") long exceptId);
    default List<Map<String, Object>> pendingAcceptedDeliveryEvidence(long exceptId) {
        return pendingAcceptedDeliveryEvidence(null, exceptId);
    }
    @Select("""
            SELECT raw_json AS rawJson FROM nx_cregis_deposit_delivery
             WHERE accepted=1 AND processed_at IS NULL AND id<>#{exceptId}
               AND (received_project_id=#{projectId} OR received_project_id IS NULL)
               AND (chain_id=#{network.chainId,javaType=java.lang.String} OR chain_id IS NULL)
               AND (cid=#{cid} OR (txid=#{txid} AND address=#{address}))
            """)
    List<Map<String,Object>> pendingTransferEvidence(@Param("projectId") long projectId,
            @Param("network") CregisNetwork network, @Param("exceptId") long exceptId,
            @Param("cid") long cid, @Param("txid") String txid, @Param("address") String address);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_cregis_deposit_delivery WHERE accepted=1
                  AND (received_project_id=#{projectId} OR received_project_id IS NULL)
                  AND (chain_id=#{network.chainId,javaType=java.lang.String} OR chain_id IS NULL)
                  AND (cid=#{cid} OR (txid=#{txid} AND address=#{address}))
                  AND reason IN ('PROVIDER_FAILED_HOLD','PROVIDER_MISMATCH_HOLD','CHAIN_MISMATCH_HOLD','PROVIDER_CONFLICT_HOLD')
            ) OR EXISTS (
                SELECT 1 FROM nx_cregis_risk_alert WHERE project_id=#{projectId} AND resolved_at IS NULL
                  AND kind='DEPOSIT_CONFLICT' AND network=#{network.network,javaType=java.lang.String}
                  AND (alert_key=CONCAT('conflict-cid-',#{cid}) OR (txid=#{txid} AND address=#{address}))
            )
            """)
    boolean disputedTransfer(@Param("projectId") long projectId, @Param("network") CregisNetwork network,
                             @Param("cid") long cid, @Param("txid") String txid, @Param("address") String address);

    // A pending replay is harmless only when it proves the same successful transfer.
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_cregis_deposit_delivery d
                 WHERE d.accepted=1 AND d.processed_at IS NULL
                   AND (d.received_project_id=#{s.projectId} OR d.received_project_id IS NULL)
                   AND (d.chain_id=#{s.network.chainId,javaType=java.lang.String} OR d.chain_id IS NULL)
                   AND (d.cid=#{s.cid} OR (d.txid=#{s.txid} AND d.address=#{s.address}))
                   AND NOT (d.received_project_id<=>#{s.projectId} AND d.chain_id<=>#{s.network.chainId,javaType=java.lang.String}
                       AND d.cid<=>#{s.cid} AND d.txid<=>#{s.txid} AND d.address<=>#{s.address}
                       AND d.gross_amount<=>#{s.grossAmount} AND d.received_block_number<=>#{height}
                       AND d.signature_valid<=>1 AND d.timestamp_valid<=>1 AND d.ip_valid<=>1
                       AND d.payload_sha256<=>SHA2(d.raw_json,256)
                       AND JSON_VALUE(IF(JSON_VALID(d.raw_json),d.raw_json,NULL),'$.status')<=>'1')
            ) OR EXISTS (
                SELECT 1 FROM nx_cregis_chain_observation o
                 WHERE o.project_id=#{s.projectId} AND o.chain_id=#{s.network.chainId,javaType=java.lang.String}
                   AND o.txid=#{s.txid} AND o.log_index=#{s.logIndex}
                   AND (o.status='CHAIN_MISMATCH_HOLD' OR NOT (o.address<=>#{s.address}
                       AND o.block_number<=>#{height} AND CAST(o.raw_amount AS DECIMAL(65,18))<=>#{s.grossAmount}))
            ) OR EXISTS (
                SELECT 1 FROM nx_cregis_exception_source x
                 WHERE x.project_id=#{s.projectId} AND x.chain_id=#{s.network.chainId,javaType=java.lang.String}
                   AND x.cid=#{s.cid} AND x.state<>'AVAILABLE'
                   AND (x.txid<>#{s.txid} OR x.log_index<>#{s.logIndex})
            ) OR EXISTS (
                SELECT 1 FROM nx_cregis_risk_alert a
                 WHERE a.project_id=#{s.projectId} AND a.network=#{s.network.network,javaType=java.lang.String}
                   AND a.kind='DIRECT_CONFLICT' AND a.resolved_at IS NULL AND a.txid=#{s.txid} AND a.address=#{s.address}
            )
            """)
    boolean conflictingSourceEvidence(@Param("s") Source source, @Param("height") long height);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_cregis_deposit_event e
                 WHERE e.project_id=#{s.projectId} AND e.chain_id=#{s.network.chainId,javaType=java.lang.String}
                   AND (e.cid=#{s.cid} OR (e.txid=#{s.txid} AND e.log_index=#{s.logIndex}))
                   AND e.status IN ('REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD'))
            """)
    boolean criticalSourceDeposit(@Param("s") Source source);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_cregis_exception_refund r
                 WHERE r.project_id=#{s.projectId} AND r.chain_id=#{s.network.chainId,javaType=java.lang.String}
                   AND (r.deposit_cid=#{s.cid} OR (r.txid=#{s.txid} AND r.log_index=#{s.logIndex}))
                   AND r.id<>#{exceptId}
                   AND (r.state IN ('SUBMITTING','UNKNOWN','SENT','COMPLETED') OR EXISTS (
                       SELECT 1 FROM nx_cregis_risk_alert a
                        WHERE a.project_id=r.project_id AND a.kind='REFUND_LATE_EVIDENCE'
                          AND a.alert_key=CONCAT('refund-late-',r.case_no) AND a.resolved_at IS NULL)))
            """)
    boolean unresolvedSourceRefund(@Param("s") Source source, @Param("exceptId") long exceptId);

    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_delivery
             WHERE cid=#{cid} AND reason IN
               ('PROVIDER_FAILED_HOLD','PROVIDER_MISMATCH_HOLD','CHAIN_MISMATCH_HOLD','PROVIDER_CONFLICT_HOLD')
               AND (#{projectId} IS NULL OR received_project_id=#{projectId} OR received_project_id IS NULL)
            """)
    int disputedDeliveryCount(@Param("projectId") Long projectId, @Param("cid") long cid);
    default int disputedDeliveryCount(long cid) { return disputedDeliveryCount(null, cid); }
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_deposit_delivery d
             WHERE d.reason IN
               ('PROVIDER_FAILED_HOLD','PROVIDER_MISMATCH_HOLD','CHAIN_MISMATCH_HOLD','PROVIDER_CONFLICT_HOLD')
               AND (d.received_project_id=#{projectId} OR d.received_project_id IS NULL)
            """)
    int disputedDeliveryCountForProject(@Param("projectId") long projectId);

    @Select("""
            SELECT id,address,state,project_id AS projectId,allocation_block AS allocationBlock,
                   UNIX_TIMESTAMP(created_at) AS createdSecond
              FROM nx_cregis_deposit_address
             WHERE user_id=#{userId} AND chain_id=#{chainId}
            """)
    List<Map<String, Object>> addressForUser(@Param("userId") long userId, @Param("chainId") String chainId);

    @Select("""
            SELECT a.id,a.user_id AS userId FROM nx_cregis_deposit_address a
             WHERE a.project_id=#{projectId} AND a.chain_id='2510' AND a.state='READY'
               AND a.purpose='WALLET_TOPUP' AND a.user_id IS NOT NULL AND a.id>#{afterId}
               AND NOT EXISTS (
                   SELECT 1 FROM nx_cregis_deposit_address other
                    WHERE other.user_id=a.user_id AND other.chain_id='60'
               )
             ORDER BY a.id LIMIT #{limit}
            """)
    List<Map<String,Object>> missingErc20Bindings(@Param("projectId") long projectId,
            @Param("afterId") long afterId,@Param("limit") int limit);

    @Insert("""
            INSERT INTO nx_cregis_deposit_address
            (user_id,project_id,chain_id,request_id,state) VALUES
            (#{userId},#{projectId},#{chainId},#{requestId},'PROVISIONING')
            """)
    int insertAddressAttempt(@Param("userId") long userId, @Param("projectId") long projectId,
                             @Param("chainId") String chainId, @Param("requestId") String requestId);

    @Update("""
            UPDATE nx_cregis_deposit_address SET address=#{address}
             WHERE user_id=#{userId} AND request_id=#{requestId} AND state='PROVISIONING'
            """)
    int recordCandidateAddress(@Param("address") String address, @Param("userId") long userId,
                               @Param("requestId") String requestId);

    @Update("""
            UPDATE nx_cregis_deposit_address SET address=#{address},allocation_block=#{block},
              allocation_hash=#{hash},state='READY'
             WHERE user_id=#{userId} AND request_id=#{requestId} AND state='PROVISIONING'
            """)
    int readyAddress(@Param("address") String address, @Param("block") long block,
                     @Param("hash") String hash, @Param("userId") long userId,
                     @Param("requestId") String requestId);

    @Update("""
            UPDATE nx_cregis_deposit_address SET state='UNKNOWN'
             WHERE user_id=#{userId} AND request_id=#{requestId} AND state='PROVISIONING'
            """)
    int unknownAddress(@Param("userId") long userId, @Param("requestId") String requestId);

    @Select("""
            SELECT * FROM (
              SELECT CONCAT('CR-',e.cid) AS depositId,e.txid AS txHash,e.address,CASE e.chain_id WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' ELSE 'BEP20' END AS network,
                     e.gross_amount AS grossAmountUsdt,
                      CASE WHEN e.status IN ('CREDITED','REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')
                           THEN e.net_amount ELSE 0 END AS creditedUsdt,
                     e.confirmations,e.status,UNIX_TIMESTAMP(e.created_at)*1000 AS createdAt,
                     UNIX_TIMESTAMP(e.credited_at)*1000 AS creditedAt,
                     GREATEST(s.required_confirmations,#{safetyFloor}) AS requiredConfirmations
                FROM nx_cregis_deposit_event e
                LEFT JOIN nx_cregis_deposit_policy_snapshot s ON s.project_id=e.project_id
                 AND s.chain_id=CASE e.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END AND s.token_id=CASE e.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END
                 AND s.txid=CASE WHEN e.chain_id='195' THEN LOWER(e.txid) WHEN LOWER(e.txid) LIKE '0x%' THEN LOWER(e.txid) ELSE CONCAT('0x',LOWER(e.txid)) END
               WHERE e.user_id=#{userId} AND e.project_id=#{projectId}
                 AND e.status<>'DUST_CLOSED' AND NOT (e.status='DUST_HOLD' AND e.gross_amount<0.01)
              UNION ALL
              SELECT CONCAT('CR-',d.cid),d.txid,d.address,CASE d.chain_id WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' ELSE 'BEP20' END,d.gross_amount,0,0,'CONFIRMING',
                     UNIX_TIMESTAMP(MIN(d.created_at))*1000,NULL,
                     GREATEST(s.required_confirmations,#{safetyFloor})
                FROM nx_cregis_deposit_delivery d
                JOIN nx_cregis_deposit_address a ON a.project_id=#{projectId} AND a.address=d.address AND a.chain_id=d.chain_id
                 AND a.user_id=#{userId} AND a.state='READY'
                LEFT JOIN nx_cregis_deposit_policy_snapshot s ON s.project_id=#{projectId}
                 AND s.chain_id=CASE d.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END AND s.token_id=CASE d.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END
                 AND s.txid=CASE WHEN d.chain_id='195' THEN LOWER(d.txid) WHEN LOWER(d.txid) LIKE '0x%' THEN LOWER(d.txid) ELSE CONCAT('0x',LOWER(d.txid)) END
               WHERE d.accepted=1 AND d.processed_at IS NULL AND d.cid IS NOT NULL AND d.reason<>'DUST_PENDING' AND d.gross_amount>=0.01
                 AND NOT EXISTS (SELECT 1 FROM nx_cregis_deposit_event e
                                  WHERE e.project_id=#{projectId} AND e.chain_id=d.chain_id AND e.cid=d.cid)
               GROUP BY d.cid,d.txid,d.address,d.chain_id,d.gross_amount,s.required_confirmations
            ) deposit_rows ORDER BY createdAt DESC LIMIT 50
            """)
    List<Map<String, Object>> deposits(@Param("userId") long userId, @Param("projectId") long projectId,
                                       @Param("safetyFloor") int safetyFloor);

    @Select("""
            <script>
            SELECT CAST(e.id AS CHAR) AS id,CAST(e.cid AS CHAR) AS cid,CASE e.chain_id WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' ELSE 'BEP20' END AS network,
                   CAST(e.user_id AS CHAR) AS userId,e.txid,e.log_index AS logIndex,e.address,
                   CAST(e.gross_amount AS CHAR) AS grossAmount,
                   CAST(e.fee_amount AS CHAR) AS feeAmount,
                   CAST(e.net_amount AS CHAR) AS netAmount,e.confirmations,e.status,
                   e.created_at AS createdAt,e.credited_at AS creditedAt,
                   d.deposit_no AS depositNo,
                   CASE WHEN e.status IN ('REVIEW_HOLD','DUST_HOLD') THEN e.hold_reason END AS holdReason,
                   CASE WHEN e.status='REVIEW_HOLD' AND e.hold_reason='USER_NOT_ACTIVE' THEN u.status END AS userStatus
              FROM nx_cregis_deposit_event e
              LEFT JOIN nx_user u ON u.id=e.user_id AND e.hold_reason='USER_NOT_ACTIVE'
              LEFT JOIN nx_deposit_order d ON d.ledger_id=e.ledger_id AND d.is_deleted=0
               AND d.user_id=e.user_id AND d.deposit_no=CONCAT('CR-',e.cid)
               AND d.chain_name=CASE e.chain_id WHEN '60' THEN 'CREGIS_USDT_ERC20' WHEN '195' THEN 'CREGIS_USDT_TRC20' ELSE 'CREGIS_USDT_BEP20' END AND d.chain_tx_hash=e.txid
               AND d.chain_log_index=e.log_index
             WHERE e.project_id=#{projectId}
              <if test='userId != null'>AND e.user_id=#{userId}</if>
              <if test='status != null'>AND e.status=#{status}</if>
              <if test='keyword != null'>
                AND (e.txid LIKE CONCAT('%',#{keyword},'%') OR e.address LIKE CONCAT('%',#{keyword},'%')
                     OR d.deposit_no LIKE CONCAT('%',#{keyword},'%') OR CAST(e.user_id AS CHAR)=#{keyword})
              </if>
              <if test='date.fromInclusive != null'>AND e.created_at &gt;= #{date.fromInclusive}</if>
              <if test='date.toExclusive != null'>AND e.created_at &lt; #{date.toExclusive}</if>
            """ + FinanceCustomerOrderSql.START + "e.user_id" + FinanceCustomerOrderSql.END + CustomerPhoneSql.FILTER_START + "e.user_id" + CustomerPhoneSql.FILTER_END + """
              AND (#{beforeId}=0 OR e.id &lt; #{beforeId})
             ORDER BY e.id DESC LIMIT #{limit}
            </script>
            """)
    List<Map<String, Object>> adminDeposits(@Param("projectId") long projectId,
            @Param("beforeId") long beforeId, @Param("limit") int limit,
            @Param("userId") Long userId, @Param("status") String status, @Param("keyword") String keyword,
            @Param("date") BusinessDateWindow date, @Param("scope") ReadScope scope,
            @Param("advisorAdminId") Long advisorAdminId);

    default List<Map<String, Object>> adminDeposits(long projectId, long beforeId, int limit) {
        return adminDeposits(projectId, beforeId, limit, null, null, null, BusinessDateWindow.parse(null, null), null, null);
    }

    // Called under the same gate lock as receipt insertion and event creation.
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_deposit_event
                           WHERE project_id=#{projectId} AND chain_id=#{chainId}
                             AND (cid=#{cid} OR txid=#{txid}))
                OR EXISTS(SELECT 1 FROM nx_cregis_deposit_delivery
                           WHERE accepted=1 AND (received_project_id=#{projectId} OR received_project_id IS NULL)
                             AND chain_id=#{chainId} AND (cid=#{cid} OR txid=#{txid}))
            """)
    boolean hasDepositEvidence(@Param("projectId") long projectId, @Param("chainId") String chainId,
                               @Param("cid") long cid, @Param("txid") String txid);

    // Replay authorization still requires the signed receipt. Compare the original amount,
    // since the inbox DECIMAL may have lost digits or be NULL for an oversized transfer.
    @Select("""
            SELECT CASE WHEN COUNT(*)=1 THEN MAX(o.status) END
              FROM nx_cregis_chain_observation o
             WHERE o.project_id=#{projectId} AND o.chain_id=#{chainId} AND o.txid=#{txid}
               AND o.address=#{address} AND o.block_number=#{height}
               AND CAST(o.raw_amount AS DECIMAL(65,18))=#{amount}
               AND o.status IN ('DUST_HOLD','DUST_CLOSED')
               AND EXISTS (
                   SELECT 1 FROM nx_cregis_deposit_delivery d
                    WHERE d.received_project_id=o.project_id AND d.chain_id=o.chain_id AND d.cid=#{cid}
                      AND d.txid=o.txid AND d.address=o.address AND d.received_block_number=o.block_number
                      AND d.accepted=1 AND d.reason IN ('DUST_PENDING','DUST_HOLD','DUST_CLOSED')
                      AND d.payload_sha256=SHA2(d.raw_json,256)
                      AND JSON_VALUE(d.raw_json,'$.status')='1'
                      AND JSON_VALUE(d.raw_json,'$.amount' RETURNING DECIMAL(65,18) NULL ON EMPTY NULL ON ERROR)=#{amount})
            """)
    String dustReplayStatus(@Param("projectId") long projectId, @Param("chainId") String chainId,
                            @Param("cid") long cid, @Param("txid") String txid, @Param("address") String address,
                            @Param("height") long height, @Param("amount") BigDecimal amount);

    @Insert("""
            INSERT INTO nx_cregis_deposit_delivery
            (chain_id,payload_sha256,raw_json,cid,txid,address,gross_amount,accepted,reason,
             source_ip,signature_valid,timestamp_valid,ip_valid,received_project_id,received_block_number,processed_at)
            VALUES (CASE WHEN #{accepted}=1 THEN JSON_UNQUOTE(JSON_EXTRACT(#{raw},'$.chain_id')) ELSE '2510' END,#{hash},#{raw},#{cid},#{txid},#{address},#{amount},#{accepted},#{reason},
                    #{sourceIp},#{signatureValid},#{timestampValid},#{ipValid},#{projectId},#{blockNumber},
                    IF(#{reason} IN ('DUST_HOLD','DUST_CLOSED'),NOW(),NULL))
            """)
    int insertDelivery(@Param("hash") String hash, @Param("raw") String raw,
                       @Param("cid") Long cid, @Param("txid") String txid,
                       @Param("address") String address, @Param("amount") BigDecimal amount,
                       @Param("accepted") int accepted, @Param("reason") String reason,
                       @Param("sourceIp") String sourceIp, @Param("signatureValid") int signatureValid,
                       @Param("timestampValid") int timestampValid,
                       @Param("ipValid") int ipValid,@Param("projectId") Long projectId,@Param("blockNumber") Long blockNumber);
    default int insertDelivery(String hash, String raw, Long cid, String txid, String address, BigDecimal amount,
                               int accepted, String reason, String sourceIp, int signatureValid, int timestampValid,
                               int ipValid) {
        return insertDelivery(hash, raw, cid, txid, address, amount, accepted, reason, sourceIp, signatureValid,
                timestampValid, ipValid, null, null);
    }

    @Select("""
            SELECT id,reason,raw_json AS rawJson,payload_sha256 AS payloadHash,chain_id AS chainId,cid,txid,address,gross_amount AS grossAmount,
                   received_block_number AS blockNumber
              FROM nx_cregis_deposit_delivery
             WHERE accepted=1 AND processed_at IS NULL
               AND (#{projectId} IS NULL OR received_project_id=#{projectId} OR received_project_id IS NULL)
             ORDER BY COALESCE(last_attempt_at,created_at),id LIMIT 50
            """)
    List<Map<String, Object>> pendingDeliveries(@Param("projectId") Long projectId);
    default List<Map<String, Object>> pendingDeliveries() { return pendingDeliveries(null); }

    @Update("""
            UPDATE nx_cregis_deposit_delivery SET processed_at=NOW(),reason=#{reason},
                   last_error=NULL,wait_reason=NULL,last_attempt_at=NOW(3),attempts=attempts+1
             WHERE id=#{id} AND processed_at IS NULL
            """)
    int finishDelivery(@Param("id") long id, @Param("reason") String reason);
    @Update("""
            UPDATE nx_cregis_deposit_delivery SET last_error=#{reason},wait_reason=NULL,attempts=attempts+1,
                   first_failed_at=COALESCE(first_failed_at,NOW(3)),last_attempt_at=NOW(3)
             WHERE id=#{id} AND processed_at IS NULL
            """)
    int markDeliveryRetry(@Param("id") long id, @Param("reason") String reason);
    @Update("""
            UPDATE nx_cregis_deposit_delivery SET wait_reason='AWAITING_CONFIRMATIONS',last_error=NULL,
                   attempts=attempts+1,last_attempt_at=NOW(3)
             WHERE id=#{id} AND processed_at IS NULL
            """)
    int waitForDeliveryConfirmations(@Param("id") long id);
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}
               AND txid=#{txid} AND address=#{address} AND gross_amount=#{amount}
               AND (#{blockNumber} IS NULL OR block_number=#{blockNumber})
               AND status IN ('CREDITED','REVIEW_HOLD','DUST_HOLD','REFUNDED'))
              OR EXISTS(SELECT 1 FROM nx_cregis_chain_observation
               WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}
                 AND txid=#{txid} AND address=#{address} AND CAST(raw_amount AS DECIMAL(65,18))=#{amount}
                 AND (#{blockNumber} IS NULL OR block_number=#{blockNumber})
                 AND status IN ('MATCHED','MATCHED_PRECISION_HOLD','REFUNDED','DUST_HOLD','DUST_CLOSED'))
            """)
    boolean hasProcessedTransfer(@Param("projectId") long projectId, @Param("network") CregisNetwork network,
            @Param("txid") String txid, @Param("address") String address,
            @Param("amount") BigDecimal amount,@Param("blockNumber") Long blockNumber);

    @Select("""
            SELECT user_id AS userId,allocation_block AS allocationBlock,
                   allocation_hash AS allocationHash
              FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId} AND address=#{address} AND state='READY' AND user_id IS NOT NULL
            """)
    List<Map<String, Object>> addressOwner(@Param("projectId") long projectId,
                                           @Param("chainId") String chainId,
                                           @Param("address") String address);
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_deposit_address a
             WHERE a.project_id=#{projectId} AND a.chain_id='2510' AND a.address=#{address}
               AND a.state='READY' AND a.purpose='WALLET_TOPUP' AND a.user_id IS NOT NULL
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_address existing
                               WHERE existing.user_id=a.user_id AND existing.chain_id='60')
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_deposit_address alias
                               WHERE alias.project_id=a.project_id AND alias.chain_id='60' AND alias.address=a.address
                                 AND (alias.purpose<>'WALLET_TOPUP' OR alias.state NOT IN ('VERIFYING','UNASSIGNED')
                                      OR alias.user_id IS NOT NULL)))
            """)
    boolean awaitingSharedErc20Binding(@Param("projectId") long projectId, @Param("address") String address);

    @Select("""
            SELECT id,address,user_id AS userId,state,creation_block AS creationBlock,
                   allocation_block AS allocationBlock
              FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId}
               AND state IN ('VERIFYING','UNASSIGNED','READY','UNATTRIBUTED_HOLD','RETIRED','RETIRED_HOLD')
               AND id>#{afterId} AND id<=#{maxId}
             ORDER BY id LIMIT 60
            """)
    List<Map<String, Object>> allocations(@Param("projectId") long projectId,
                                          @Param("chainId") String chainId,
                                          @Param("afterId") long afterId, @Param("maxId") long maxId);

    @Select("""
            SELECT MIN(creation_block) AS firstBlock,MAX(id) AS maxId,
                   COALESCE(SUM(creation_block IS NULL),0) AS missingBlocks
              FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND chain_id=#{chainId}
               AND state IN ('VERIFYING','UNASSIGNED','READY','UNATTRIBUTED_HOLD','RETIRED','RETIRED_HOLD')
            """)
    Map<String,Object> allocationBounds(@Param("projectId") long projectId, @Param("chainId") String chainId);

    @Insert("INSERT IGNORE INTO nx_cregis_chain_cursor(id,next_block) VALUES (#{network.cursorId,javaType=int},#{block})")
    int ensureCursor(@Param("network") CregisNetwork network,@Param("block") long block);
    @Select("SELECT next_block FROM nx_cregis_chain_cursor WHERE id=#{network.cursorId,javaType=int}")
    Long cursor(@Param("network") CregisNetwork network);
    @Update("UPDATE nx_cregis_chain_cursor SET next_block=#{next} WHERE id=#{network.cursorId,javaType=int} AND next_block=#{expected}")
    int advanceCursor(@Param("network") CregisNetwork network,@Param("next") long next, @Param("expected") long expected);

    String OBSERVATION_WITH_EVENT = """
            SELECT o.id,o.address,o.raw_amount AS rawAmount,o.block_number AS blockNumber,o.status,e.cid AS eventCid
              FROM nx_cregis_chain_observation o
              LEFT JOIN nx_cregis_deposit_event e ON e.project_id=o.project_id AND e.chain_id=o.chain_id
                   AND e.txid=o.txid AND e.log_index=o.log_index
             WHERE o.project_id=#{projectId} AND o.chain_id=#{network.chainId,javaType=java.lang.String} AND o.txid=#{txid}
            """;
    @Select(OBSERVATION_WITH_EVENT + " AND o.log_index=#{logIndex}")
    Map<String, Object> observationByLog(@Param("network") CregisNetwork network,@Param("projectId") long projectId,
                                         @Param("txid") String txid, @Param("logIndex") int logIndex);

    // A provider page has no log index. Only a finalized scan of the exact transfer can resolve it.
    @Select(OBSERVATION_WITH_EVENT + """
               AND o.address=#{address} AND o.block_number=#{height}
               AND CAST(o.raw_amount AS DECIMAL(65,18))=#{amount}
            """)
    List<Map<String, Object>> transferObservations(@Param("network") CregisNetwork network,
            @Param("projectId") long projectId, @Param("txid") String txid, @Param("address") String address,
            @Param("height") long height, @Param("amount") BigDecimal amount);

    @Update("""
            UPDATE nx_cregis_chain_observation
               SET status='CHAIN_MISMATCH_HOLD',last_error='TRADE_AMBIGUOUS',checked_at=NOW()
             WHERE id=#{id} AND status IN ('PROVIDER_MISSING','DUST_HOLD')
            """)
    int holdAmbiguousObservation(@Param("id") long id);

    // A below-minimum callback can already own the review. Never offer two dispositions for one log.
    @Update("""
            UPDATE nx_cregis_chain_observation o
              LEFT JOIN nx_cregis_deposit_event e ON e.project_id=o.project_id AND e.chain_id=o.chain_id
                   AND e.txid=o.txid AND e.log_index=o.log_index AND e.address=o.address
                   AND e.gross_amount=CAST(o.raw_amount AS DECIMAL(65,18))
               SET o.status=IF(e.id IS NULL,'DUST_HOLD','MATCHED'),
                   o.last_error=IF(e.id IS NULL,#{reason},NULL),o.checked_at=NOW()
             WHERE o.id=#{id} AND o.status='PROVIDER_MISSING'
            """)
    int holdDustObservation(@Param("id") long id, @Param("reason") String reason);
    @Update("""
            UPDATE nx_cregis_chain_observation SET status='MATCHED',last_error=NULL,checked_at=NOW()
             WHERE id=#{id} AND status='DUST_HOLD'
            """)
    int matchDustCallback(@Param("id") long id);

    @Select("""
            SELECT chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   block_number AS blockNumber
              FROM nx_cregis_chain_observation
             WHERE id=#{id} AND project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}
               AND status IN ('PROVIDER_MISSING','MATCHED_PRECISION_HOLD')
            """)
    Map<String, Object> observationForReview(@Param("network") CregisNetwork network,
                                           @Param("projectId") long projectId, @Param("id") long id);
    @Update("""
            UPDATE nx_cregis_chain_observation SET status='MATCHED',last_error=NULL,checked_at=NOW()
             WHERE id=#{id} AND project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}
               AND txid=#{txid} AND log_index=#{logIndex}
               AND status IN ('PROVIDER_MISSING','MATCHED_PRECISION_HOLD')
            """)
    int matchReviewedObservation(@Param("network") CregisNetwork network, @Param("projectId") long projectId,
                                 @Param("id") long id, @Param("txid") String txid, @Param("logIndex") int logIndex);
    @Insert("""
            INSERT INTO nx_cregis_chain_observation
            (project_id,chain_id,txid,log_index,address,raw_amount,block_number,status)
            VALUES (#{projectId},#{network.chainId,javaType=java.lang.String},#{txid},#{logIndex},#{address},#{amount},#{blockNumber},#{status})
            """)
    int insertObservation(@Param("network") CregisNetwork network,@Param("projectId") long projectId, @Param("txid") String txid,
                          @Param("logIndex") int logIndex, @Param("address") String address,
                          @Param("amount") String amount, @Param("blockNumber") long blockNumber,
                          @Param("status") String status);

    @Select("""
            SELECT id,chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   block_number AS blockNumber FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND status='PROVIDER_MISSING'
             ORDER BY checked_at,id LIMIT 50
            """)
    List<Map<String, Object>> missingObservations(@Param("projectId") long projectId);
    @Select("""
            SELECT id,chain_id AS chainId,txid,log_index AS logIndex,address,raw_amount AS rawAmount,
                   block_number AS blockNumber,checked_at AS checkedAt,last_error AS lastError
              FROM nx_cregis_chain_observation
             WHERE project_id=#{projectId} AND status='UNATTRIBUTED_HOLD'
             ORDER BY checked_at,id LIMIT 50
            """)
    List<Map<String, Object>> unattributedObservations(@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_chain_observation SET checked_at=NOW(),
                   last_error=IF(last_error='CREGIS_CHAIN_LOG_MISMATCH',last_error,#{reason}),attempts=attempts+1,
                   last_attempt_at=NOW(3),first_failed_at=IF(#{reason}='AWAITING_CONFIRMATIONS',first_failed_at,
                                                         COALESCE(first_failed_at,NOW(3)))
             WHERE id=#{id} AND status='PROVIDER_MISSING'
            """)
    int touchObservation(@Param("id") long id, @Param("reason") String reason);
    @Update("""
            UPDATE nx_cregis_chain_observation SET status=#{status},last_error=#{reason},checked_at=NOW(),
                   last_attempt_at=NOW(3),attempts=attempts+1
             WHERE id=#{id} AND status='PROVIDER_MISSING'
            """)
    int finishObservation(@Param("id") long id, @Param("status") String status, @Param("reason") String reason);
    @Update("""
            UPDATE nx_cregis_chain_observation SET status='CHAIN_MISMATCH_HOLD',
              checked_at=NOW(),last_error='CREGIS_CHAIN_MISMATCH'
             WHERE id=#{id} AND status='PROVIDER_MISSING'
            """)
    int holdChainMismatch(@Param("id") long id);
    @Update("""
            UPDATE nx_cregis_chain_observation SET status='MATCHED',checked_at=NOW()
             WHERE id=#{id} AND status='PROVIDER_MISSING'
            """)
    int matchObservation(@Param("id") long id);
    @Update("""
            UPDATE nx_cregis_chain_observation
               SET status='MATCHED_PRECISION_HOLD',last_error=NULL,checked_at=NOW()
             WHERE id=#{id} AND status='PROVIDER_MISSING'
            """)
    int holdMatchedPrecision(@Param("id") long id);

    @Select("""
            SELECT id,chain_id AS chainId,user_id AS userId,txid,log_index AS logIndex,address,
                   gross_amount AS grossAmount,net_amount AS netAmount,status,hold_reason AS holdReason,
                   block_number AS blockNumber,block_hash AS blockHash,confirmations
              FROM nx_cregis_deposit_event WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND cid=#{cid} FOR UPDATE
            """)
    List<Map<String, Object>> lockEvent(@Param("network") CregisNetwork network,@Param("projectId") long projectId, @Param("cid") long cid);
    @Select("""
            SELECT id,cid,status,chain_id AS chainId,txid,log_index AS logIndex,address,
                   gross_amount AS grossAmount,hold_reason AS holdReason FROM nx_cregis_deposit_event WHERE id=#{eventId} FOR UPDATE
            """)
    List<Map<String, Object>> lockReviewEvent(@Param("eventId") long eventId);

    @Insert("""
            INSERT INTO nx_cregis_deposit_event
            (user_id,project_id,chain_id,cid,txid,log_index,origin_log_index,address,gross_amount,fee_amount,net_amount,
             block_number,block_hash,confirmations,canonical_until,
             last_canonical_checked_block,last_canonical_checked_hash,status,hold_reason)
            VALUES (#{userId},#{projectId},#{network.chainId,javaType=java.lang.String},#{cid},#{txid},#{logIndex},#{logIndex},#{address},#{amount},#{fee},#{net},
                    #{blockNumber},#{blockHash},#{confirmations},
                    #{blockNumber}+100,#{blockNumber},#{blockHash},#{status},#{holdReason})
            """)
    int insertEvent(@Param("network") CregisNetwork network,@Param("userId") long userId, @Param("projectId") long projectId,
                    @Param("cid") long cid, @Param("txid") String txid,
                    @Param("logIndex") int logIndex, @Param("address") String address,
                    @Param("amount") BigDecimal amount, @Param("fee") BigDecimal fee,
                    @Param("net") BigDecimal net, @Param("blockNumber") long blockNumber,
                    @Param("blockHash") String blockHash, @Param("confirmations") int confirmations,
                    @Param("status") String status, @Param("holdReason") String holdReason);

    @Update("UPDATE nx_cregis_deposit_event SET transfer_from_address=#{sender} WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND cid=#{cid} AND (transfer_from_address IS NULL OR transfer_from_address=#{sender})")
    int recordTransferSender(@Param("network") CregisNetwork network,@Param("projectId") long projectId,@Param("cid") long cid,@Param("sender") String sender);

    @Select("SELECT id FROM nx_cregis_deposit_event WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND cid=#{cid}")
    Long eventId(@Param("network") CregisNetwork network,@Param("projectId") long projectId, @Param("cid") long cid);

    // A project's CID is unique across networks. The CID-only review entry supports BEP20 and ERC20.
    @Select("""
            SELECT id FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId} AND cid=#{cid} AND chain_id IN ('2510','60')
            """)
    Long reviewEventIdByCid(@Param("projectId") long projectId,@Param("cid") long cid);

    @Select("""
            SELECT id,chain_id AS chainId,user_id AS userId,CAST(cid AS CHAR) AS cid,
                   gross_amount AS grossAmount,status
              FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId} AND cid=#{cid} AND status='DUST_HOLD' AND ledger_id IS NULL
            """)
    Map<String, Object> lowAmountTarget(@Param("projectId") long projectId, @Param("cid") long cid);

    @Select("""
            SELECT usdt_available AS usdtAvailable,cregis_risk_held AS cregisRiskHeld,version FROM nx_user_wallet
             WHERE user_id=#{userId} AND is_deleted=0 FOR UPDATE
            """)
    Map<String, Object> lockWallet(@Param("userId") long userId);

    @Select("""
            SELECT cid FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}
               AND status='CREDITED' AND txid=#{txid} AND address=#{address}
               AND gross_amount=#{amount} AND block_number=#{height} FOR UPDATE
            """)
    List<Long> creditedTransferCids(@Param("projectId") long projectId, @Param("network") CregisNetwork network,
                    @Param("txid") String txid, @Param("address") String address,
                    @Param("amount") BigDecimal amount, @Param("height") long height);

    default boolean withdrawalRiskCovered(long userId) {
        BigDecimal uncovered = uncoveredWithdrawalRisk(userId);
        if (uncovered.signum() <= 0) return true;
        var wallet = lockWallet(userId);
        return wallet != null && uncovered.compareTo((BigDecimal) wallet.get("usdtAvailable")) <= 0;
    }

    // The held part has already left usdt_available. Reserve only the uncovered remainder.
    @Select("""
            SELECT COALESCE((SELECT SUM(CASE WHEN status='INVESTIGATING'
                                             THEN GREATEST(net_amount-held_amount,0) ELSE outstanding_debt END)
                             FROM nx_cregis_reorg_resolution WHERE user_id=#{userId}),0)
                 + COALESCE((SELECT SUM(a.amount) FROM nx_purchase_payment_intent i
                              JOIN nx_purchase_payment_arrival a ON a.intent_no=i.intent_no
                             WHERE i.user_id=#{userId} AND i.status='MANUAL_REVIEW'
                               AND i.reason='PAYMENT_REORG_REVIEW' AND a.status='MANUAL_REVIEW'
                               AND i.receipt_json IS NOT NULL AND i.provider_reference=CONCAT(a.txid,':',a.log_index)),0)
            """)
    BigDecimal uncoveredWithdrawalRisk(@Param("userId") long userId);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0)")
    boolean walletExists(@Param("userId") long userId);
    @Update("""
            UPDATE nx_user_wallet SET usdt_available=usdt_available+#{amount},
              cumulative_deposit_usdt=cumulative_deposit_usdt+#{amount},version=version+1
             WHERE user_id=#{userId} AND version=#{version} AND is_deleted=0
            """)
    int creditWallet(@Param("amount") BigDecimal amount, @Param("userId") long userId,
                     @Param("version") long version);
    @Insert("""
            INSERT INTO nx_wallet_ledger
            (biz_no,user_id,biz_type,asset,direction,amount,balance_after,status,remark)
            VALUES (#{bizNo},#{userId},'CHAIN_TOPUP','USDT','IN',#{amount},#{balanceAfter},'SUCCESS',#{remark})
            """)
    int insertLedger(@Param("bizNo") String bizNo, @Param("userId") long userId,
                     @Param("amount") BigDecimal amount, @Param("balanceAfter") BigDecimal balanceAfter,
                     @Param("remark") String remark);
    @Select("SELECT id FROM nx_wallet_ledger WHERE biz_no=#{bizNo} AND asset='USDT' AND direction='IN'")
    Long ledgerId(@Param("bizNo") String bizNo);
    @Insert("""
            INSERT INTO nx_deposit_order
            (user_id,deposit_no,chain_name,chain_tx_hash,chain_log_index,asset,amount,confirmations,status,
             ledger_id,confirmed_at,credited_at)
            VALUES (#{userId},#{bizNo},#{network.depositChainName,javaType=java.lang.String},#{txid},#{logIndex},'USDT',#{amount},
                    #{confirmations},'CREDITED',#{ledgerId},NOW(),NOW())
            """)
    int insertDepositOrder(@Param("network") CregisNetwork network,@Param("userId") long userId, @Param("bizNo") String bizNo,
                           @Param("txid") String txid, @Param("logIndex") int logIndex,
                           @Param("amount") BigDecimal amount,
                           @Param("confirmations") int confirmations, @Param("ledgerId") long ledgerId);
    @Update("UPDATE nx_cregis_deposit_event SET ledger_id=#{ledgerId},credited_at=NOW() WHERE id=#{eventId}")
    int linkLedger(@Param("ledgerId") long ledgerId, @Param("eventId") long eventId);
    @Update("""
            <script>
            UPDATE nx_cregis_deposit_event SET status='CREDITED',fee_amount=#{fee},
              net_amount=#{net},confirmations=#{confirmations}
            <if test="holdStatus == 'DUST_HOLD'">
              ,canonical_until=block_number+100,last_canonical_checked_block=block_number,
               last_canonical_checked_hash=block_hash
            </if>
             WHERE id=#{id} AND status=#{holdStatus} AND ledger_id IS NULL
            </script>
            """)
    int releaseHeldEvent(@Param("id") long id, @Param("holdStatus") String holdStatus, @Param("fee") BigDecimal fee,
                         @Param("net") BigDecimal net, @Param("confirmations") int confirmations);

    default int releaseReviewedEvent(long id, BigDecimal fee, BigDecimal net, int confirmations) {
        return releaseHeldEvent(id, "REVIEW_HOLD", fee, net, confirmations);
    }

    @Select("""
            SELECT id,chain_id AS chainId,user_id AS userId,cid,txid,address,gross_amount AS grossAmount,
                   net_amount AS netAmount,block_number AS blockNumber,block_hash AS blockHash,
                   log_index AS logIndex,last_canonical_checked_block AS lastCheckedBlock,
                   canonical_until AS canonicalUntil
              FROM nx_cregis_deposit_event
             WHERE project_id=#{projectId} AND status='CREDITED'
               AND last_canonical_checked_block < canonical_until
             ORDER BY last_canonical_checked_block,id LIMIT 50
            """)
    List<Map<String, Object>> canonicalPending(@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_deposit_event
               SET last_canonical_checked_block=#{next},last_canonical_checked_hash=#{hash}
             WHERE id=#{id} AND status='CREDITED' AND last_canonical_checked_block=#{expected}
               AND #{next}>#{expected} AND #{next}<=canonical_until
            """)
    int advanceCanonical(@Param("id") long id, @Param("expected") long expected,
                         @Param("next") long next, @Param("hash") String hash);
    @Update("""
            UPDATE nx_cregis_deposit_event SET status=#{status}
             WHERE id=#{id} AND status='CREDITED'
            """)
    int markCreditedIncident(@Param("id") long id, @Param("status") String status);
    @Update("""
            UPDATE nx_user SET status='FROZEN',c2_freeze_source='CREGIS_DEPOSIT_INCIDENT',
              c2_freeze_source_ref=#{sourceRef},c2_freeze_reason=#{reason},
              c2_freeze_operator='cregis-reconciler',c2_frozen_at=NOW(),updated_at=NOW()
             WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0
            """)
    int freezeUser(@Param("userId") long userId, @Param("sourceRef") String sourceRef,
                   @Param("reason") String reason);
    @Update("""
            UPDATE nx_user_session SET revoked_at=NOW(),
              updated_at=NOW()
             WHERE user_id=#{userId} AND revoked_at IS NULL AND is_deleted=0
            """)
    int revokeUserSessions(@Param("userId") long userId);
    @Update("""
            UPDATE nx_user_wallet SET usdt_available=usdt_available-#{amount},
              cregis_risk_held=cregis_risk_held+#{amount},version=version+1
             WHERE user_id=#{userId} AND version=#{version} AND usdt_available>=#{amount} AND is_deleted=0
            """)
    int reserveRiskAmount(@Param("userId") long userId, @Param("version") long version,
                          @Param("amount") BigDecimal amount);
    @Insert("""
            INSERT INTO nx_wallet_ledger
              (biz_no,user_id,biz_type,asset,direction,amount,balance_after,status,remark)
            VALUES (#{bizNo},#{userId},'CREGIS_RISK_HOLD','USDT','OUT',#{amount},#{balanceAfter},
                    'SUCCESS',#{remark})
            """)
    int insertRiskHoldLedger(@Param("bizNo") String bizNo, @Param("userId") long userId,
                             @Param("amount") BigDecimal amount,
                             @Param("balanceAfter") BigDecimal balanceAfter,
                             @Param("remark") String remark);
    @Insert("""
            INSERT INTO nx_cregis_deposit_incident
              (event_id,project_id,cid,user_id,kind,held_amount)
            VALUES (#{eventId},#{projectId},#{cid},#{userId},#{kind},#{heldAmount})
            """)
    int insertIncident(@Param("eventId") long eventId, @Param("projectId") long projectId,
                       @Param("cid") long cid, @Param("userId") long userId,
                       @Param("kind") String kind, @Param("heldAmount") BigDecimal heldAmount);
    @Select("SELECT id FROM nx_cregis_deposit_incident WHERE event_id=#{eventId} AND kind=#{kind} ORDER BY id DESC LIMIT 1 FOR UPDATE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Long latestIncidentId(@Param("eventId") long eventId,@Param("kind") String kind);

    @Select("SELECT UNIX_TIMESTAMP(MIN(created_at)) FROM nx_cregis_deposit_address WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String}")
    Long firstAddressSecond(@Param("network") CregisNetwork network,@Param("projectId") long projectId);
    @Insert("INSERT IGNORE INTO nx_cregis_reconcile_watermark(id,complete_through) VALUES(#{network.cursorId,javaType=int},#{second})")
    int ensureWatermark(@Param("network") CregisNetwork network,@Param("second") long second);
    @Select("SELECT complete_through FROM nx_cregis_reconcile_watermark WHERE id=#{network.cursorId,javaType=int}")
    Long reconcileWatermark(@Param("network") CregisNetwork network);
    @Select("SELECT credit_audit_after_id FROM nx_cregis_reconcile_watermark WHERE id=#{network.cursorId,javaType=int}")
    long creditAuditAfterId(@Param("network") CregisNetwork network);
    @Update("UPDATE nx_cregis_reconcile_watermark SET credit_audit_after_id=#{afterId} WHERE id=#{network.cursorId,javaType=int}")
    int saveCreditAuditAfterId(@Param("network") CregisNetwork network, @Param("afterId") long afterId);
    /** A committed baseline can resume after inactivity; payout freshness is checked independently. */
    @Select("""
            SELECT w.complete_through FROM nx_cregis_reconcile_watermark w
              JOIN nx_cregis_reconcile_run r ON r.run_id=w.last_run_id
              JOIN nx_cregis_chain_cursor c ON c.id=w.id
             WHERE w.id=#{network.cursorId,javaType=int}
               AND r.project_id=#{projectId} AND r.chain_id=#{network.chainId,javaType=java.lang.String}
               AND r.status='COMPLETE' AND r.stable_passes=2 AND r.window_end=w.complete_through
               AND r.chain_cursor_block>0 AND r.chain_cursor_hash IS NOT NULL AND r.chain_cursor_hash<>''
               AND c.next_block>=r.chain_cursor_block
            """)
    Long completedReconcileWatermark(@Param("network") CregisNetwork network,@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_reconcile_watermark
               SET active_run_id=#{runId},lease_until=DATE_ADD(NOW(), INTERVAL 30 MINUTE)
             WHERE id=#{network.cursorId,javaType=int} AND (active_run_id IS NULL OR lease_until<NOW())
            """)
    int claimReconcileLease(@Param("network") CregisNetwork network,@Param("runId") String runId);
    @Select("SELECT active_run_id FROM nx_cregis_reconcile_watermark WHERE id=#{network.cursorId,javaType=int}")
    String activeReconcileRun(@Param("network") CregisNetwork network);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_reconcile_watermark w
              JOIN nx_cregis_reconcile_run r ON r.run_id=w.last_run_id
             WHERE w.id=1 AND r.chain_id='2510' AND r.project_id=#{projectId} AND r.status='COMPLETE'
               AND r.completed_at>=DATE_SUB(NOW(), INTERVAL 15 MINUTE)
               AND w.complete_through>=UNIX_TIMESTAMP(NOW())-900
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_reconcile_run later
                               WHERE later.project_id=r.project_id AND later.chain_id=r.chain_id
                                 AND later.status='INCOMPLETE'
                                 AND later.created_at>=r.completed_at)
            """)
    int recentCompleteReconcileCount(@Param("projectId") long projectId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_reconcile_watermark w
              JOIN nx_cregis_reconcile_run r ON r.run_id=w.last_run_id
             WHERE w.id=#{network.cursorId,javaType=int} AND r.chain_id=#{network.chainId,javaType=java.lang.String} AND r.project_id=#{projectId} AND r.status='COMPLETE'
               AND r.completed_at>=DATE_SUB(NOW(), INTERVAL 15 MINUTE)
               AND w.complete_through>=UNIX_TIMESTAMP(NOW())-900
               AND NOT EXISTS(SELECT 1 FROM nx_cregis_reconcile_run later
                               WHERE later.project_id=r.project_id AND later.chain_id=r.chain_id
                                 AND later.status='INCOMPLETE'
                                 AND later.created_at>=r.completed_at)
            """)
    int recentCompleteReconcileCountForNetwork(@Param("network") CregisNetwork network,@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_reconcile_run SET status='INCOMPLETE',
              failure_code='CREGIS_RECONCILE_INTERRUPTED',completed_at=NOW()
             WHERE project_id=#{projectId} AND chain_id=#{network.chainId,javaType=java.lang.String} AND status='RUNNING' AND run_id<>#{runId}
            """)
    int failInterruptedReconcileRuns(@Param("network") CregisNetwork network,@Param("projectId") long projectId, @Param("runId") String runId);
    @Update("""
            UPDATE nx_cregis_reconcile_watermark SET active_run_id=NULL,lease_until=NULL
             WHERE id=#{network.cursorId,javaType=int} AND active_run_id=#{runId}
            """)
    int releaseReconcileLease(@Param("network") CregisNetwork network,@Param("runId") String runId);
    @Select("SELECT complete_through FROM nx_cregis_reconcile_watermark WHERE id=#{network.cursorId,javaType=int} FOR UPDATE")
    Long lockReconcileWatermark(@Param("network") CregisNetwork network);
    @Update("""
            UPDATE nx_cregis_reconcile_watermark
               SET complete_through=#{end},last_run_id=#{runId}
             WHERE id=#{network.cursorId,javaType=int} AND complete_through=#{expected}
            """)
    int advanceReconcileWatermark(@Param("network") CregisNetwork network,@Param("expected") long expected,
                                  @Param("end") long end, @Param("runId") String runId);
    @Insert("""
            INSERT INTO nx_cregis_reconcile_run
              (run_id,project_id,chain_id,window_start,window_end,status)
            VALUES(#{runId},#{projectId},#{network.chainId,javaType=java.lang.String},#{start},#{end},'RUNNING')
            """)
    int createReconcileRun(@Param("network") CregisNetwork network,@Param("runId") String runId, @Param("projectId") long projectId,
                           @Param("start") long start, @Param("end") long end);
    @Update("""
            UPDATE nx_cregis_reconcile_run SET status='COMPLETE',provider_total=#{total},
              row_count=#{count},unique_cid_count=#{uniqueCount},full_row_hash=#{hash},
              stable_passes=2,chain_cursor_block=#{cursor},chain_cursor_hash=#{chainHash},
              completed_at=NOW()
            WHERE run_id=#{runId} AND status='RUNNING'
            """)
    int completeReconcileRun(@Param("runId") String runId, @Param("total") long total,
                             @Param("count") long count, @Param("uniqueCount") long uniqueCount,
                             @Param("hash") String hash, @Param("cursor") long cursor,
                             @Param("chainHash") String chainHash);
    @Update("""
            UPDATE nx_cregis_reconcile_run SET status='INCOMPLETE',failure_code=#{reason},
              completed_at=NOW() WHERE run_id=#{runId} AND status='RUNNING'
            """)
    int failReconcileRun(@Param("runId") String runId, @Param("reason") String reason);
    @Select("""
            SELECT chain_id AS chainId,CASE chain_id WHEN '60' THEN 'ERC20' WHEN '195' THEN 'TRC20' ELSE 'BEP20' END AS network,run_id AS runId,window_start AS windowStart,window_end AS windowEnd,
              status,provider_total AS providerTotal,row_count AS rowCount,
              unique_cid_count AS uniqueCidCount,full_row_hash AS fullRowHash,
              stable_passes AS stablePasses,chain_cursor_block AS chainCursorBlock,
              chain_cursor_hash AS chainCursorHash,
              failure_code AS failureCode,created_at AS createdAt,completed_at AS completedAt
            FROM nx_cregis_reconcile_run WHERE project_id=#{projectId}
            ORDER BY created_at DESC LIMIT 10
            """)
    List<Map<String, Object>> reconcileRuns(@Param("projectId") long projectId);
    @Select("""
            SELECT id,chain_id AS chainId,cid,txid,address,gross_amount AS grossAmount,status,block_number AS blockNumber
            FROM nx_cregis_deposit_event WHERE project_id=#{projectId}
              AND status IN ('CREDITED','REORG_INVESTIGATING','PROVIDER_CONFLICT_HOLD')
              AND id>#{afterId}
            ORDER BY id LIMIT 100
            """)
    List<Map<String, Object>> creditedEventsForAudit(@Param("projectId") long projectId,
                                                     @Param("afterId") long afterId);

    @Insert("""
            INSERT INTO nx_cregis_review_case
              (project_id,event_id,action,reason,evidence_hash,maker_id,status)
            VALUES(#{projectId},#{eventId},#{action},#{reason},#{evidenceHash},
                   #{makerId},'MAKER_DONE')
            """)
    int createReviewCase(@Param("projectId") long projectId, @Param("eventId") long eventId,
                         @Param("action") String action,
                         @Param("reason") String reason, @Param("evidenceHash") String evidenceHash,
                         @Param("makerId") long makerId);
    @Select("""
            SELECT COUNT(*) FROM nx_cregis_review_case WHERE project_id=#{projectId}
              AND event_id=#{eventId} AND status='MAKER_DONE'
            """)
    int pendingReviewCaseCount(@Param("projectId") long projectId, @Param("eventId") long eventId);
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_review_case WHERE project_id=#{projectId}
              AND event_id=#{eventId} AND action='CREDIT_OBSERVED_DEPOSIT')
            """)
    boolean hasObservedReview(@Param("projectId") long projectId, @Param("eventId") long eventId);
    @Select("""
            SELECT id FROM nx_cregis_review_case WHERE project_id=#{projectId}
              AND event_id=#{eventId} AND action='CREDIT_REVIEW_HOLD'
            """)
    Long reviewCaseId(@Param("projectId") long projectId, @Param("eventId") long eventId);
    @Select("""
            SELECT id,project_id AS projectId,event_id AS eventId,action,reason,
              evidence_hash AS evidenceHash,maker_id AS makerId,checker_id AS checkerId,
              status,version FROM nx_cregis_review_case WHERE id=#{id} FOR UPDATE
            """)
    Map<String, Object> lockReviewCase(@Param("id") long id);
    @Select("""
            SELECT id,project_id AS projectId,event_id AS eventId,maker_id AS makerId,action,
                   evidence_hash AS evidenceHash,status,version
              FROM nx_cregis_review_case WHERE id=#{id}
            """)
    Map<String, Object> reviewCaseSnapshot(@Param("id") long id);
    @Select("""
            SELECT id,chain_id AS chainId,user_id AS userId,cid,txid,address,gross_amount AS grossAmount,
                   status,hold_reason AS holdReason,block_number AS blockNumber,block_hash AS blockHash,
                   log_index AS logIndex FROM nx_cregis_deposit_event WHERE id=#{id}
            """)
    Map<String, Object> reviewEventSnapshot(@Param("id") long id);
    @Select("""
            SELECT c.id,c.event_id AS eventId,CAST(e.cid AS CHAR) AS cid,e.chain_id AS chainId,e.user_id AS userId,
              CAST(e.gross_amount AS CHAR) AS grossAmount,CAST(p.fee_usdt AS CHAR) AS feeAmount,
              CAST(e.gross_amount - p.fee_usdt AS CHAR) AS proposedNetAmount,
              e.address,e.txid,
              e.block_number AS blockNumber,e.block_hash AS blockHash,
              e.log_index AS logIndex,e.confirmations,c.action,c.reason,
              c.evidence_hash AS evidenceHash,c.maker_id AS makerId,
              c.checker_id AS checkerId,c.status,c.version,
              c.created_at AS createdAt,c.checked_at AS checkedAt
            FROM nx_cregis_review_case c
              JOIN nx_cregis_deposit_event e ON e.id=c.event_id
              LEFT JOIN nx_cregis_deposit_policy_snapshot s ON s.project_id=e.project_id AND s.chain_id=CASE e.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END AND s.token_id=CASE e.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END AND s.txid=e.txid
              LEFT JOIN nx_cregis_deposit_policy p ON p.version=s.policy_version
            WHERE c.project_id=#{projectId} AND c.status='MAKER_DONE'
              AND (#{beforeId}=0 OR c.id<#{beforeId})
            ORDER BY c.id DESC LIMIT 50
            """)
    List<Map<String, Object>> reviewCases(@Param("projectId") long projectId,
                                          @Param("beforeId") long beforeId);
    @Select("SELECT COUNT(*) FROM nx_cregis_review_case WHERE project_id=#{projectId} AND status='MAKER_DONE'")
    int openReviewCaseCount(@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_review_case SET checker_id=#{checkerId},status=#{status},
              version=version+1,checked_at=NOW()
            WHERE id=#{id} AND status='MAKER_DONE' AND version=#{expectedVersion}
              AND maker_id<>#{checkerId}
            """)
    int checkReviewCase(@Param("id") long id, @Param("checkerId") long checkerId,
                        @Param("status") String status, @Param("expectedVersion") long expectedVersion);
    @Insert("""
            INSERT INTO nx_cregis_switch_case
              (project_id,expected_version,assign_enabled,credit_enabled,payout_enabled,reason,maker_id,status)
            VALUES(#{projectId},#{version},#{assign},#{credit},#{payout},#{reason},#{makerId},'MAKER_DONE')
            """)
    int createSwitchCase(@Param("projectId") long projectId, @Param("version") long version,
                         @Param("assign") int assign, @Param("credit") int credit, @Param("payout") int payout,
                         @Param("reason") String reason, @Param("makerId") long makerId);
    @Select("SELECT network,deposit_enabled AS depositEnabled,emergency_reason AS emergencyReason,version,updated_at AS updatedAt FROM nx_cregis_network_switch WHERE network=#{network.network,javaType=java.lang.String}")
    Map<String,Object> networkSwitch(@Param("network") CregisNetwork network);

    @Select("SELECT network,deposit_enabled AS depositEnabled,version,updated_at AS updatedAt FROM nx_cregis_network_switch WHERE network=#{network.network,javaType=java.lang.String} FOR UPDATE")
    Map<String,Object> lockNetworkSwitch(@Param("network") CregisNetwork network);

    default boolean networkDepositEnabled(CregisNetwork network) {
        var row=networkSwitch(network);
        return row!=null && (Boolean.TRUE.equals(row.get("depositEnabled")) || row.get("depositEnabled") instanceof Number value && value.intValue()==1);
    }
    default boolean networkDepositEnabledLocked(CregisNetwork network) {
        var row=lockNetworkSwitch(network);
        return row!=null && (Boolean.TRUE.equals(row.get("depositEnabled")) || row.get("depositEnabled") instanceof Number value && value.intValue()==1);
    }
    @Select("SELECT config_value FROM nx_config_item WHERE config_key=#{key} AND is_deleted=0 AND status=1")
    String withdrawalNetworkPermission(@Param("key") String key);

    @Select("SELECT config_value FROM nx_config_item WHERE config_key=#{key} AND is_deleted=0 AND status=1 FOR SHARE")
    String lockWithdrawalNetworkPermission(@Param("key") String key);

    @Select("SELECT COUNT(*) FROM nx_cregis_network_switch WHERE network IN ('BEP20','ERC20','TRC20') AND deposit_enabled IN (0,1) AND version>=0")
    int networkSwitchCount();

    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
              AND ((TABLE_NAME='nx_cregis_network_switch' AND COLUMN_NAME IN ('network','deposit_enabled','version','updated_at','emergency_reason'))
                OR (TABLE_NAME='nx_cregis_switch_case' AND COLUMN_NAME IN ('network','expected_network_version','before_deposit_enabled')))
            """)
    int networkSwitchSchemaCount();

    @Update("UPDATE nx_cregis_network_switch SET deposit_enabled=#{deposit},emergency_reason=IF(#{deposit}=1,NULL,emergency_reason),version=version+1 WHERE network=#{network.network,javaType=java.lang.String} AND version=#{version}")
    int setNetworkSwitch(@Param("network") CregisNetwork network,@Param("deposit") int deposit,@Param("version") long version);

    @Update("UPDATE nx_cregis_network_switch SET deposit_enabled=0,version=version+1 WHERE network<>#{network.network,javaType=java.lang.String} AND deposit_enabled<>0")
    int keepOtherNetworksPaused(@Param("network") CregisNetwork network);

    @Update("""
            UPDATE nx_cregis_network_switch n JOIN nx_cregis_provision_gate g ON g.id=1
               SET n.deposit_enabled=0,n.emergency_reason=g.assign_emergency_reason,n.version=n.version+1
            """)
    int emergencyOffNetworks();

    @Insert("""
            INSERT INTO nx_cregis_switch_case
              (project_id,expected_version,network,expected_network_version,before_deposit_enabled,
               assign_enabled,credit_enabled,payout_enabled,reason,maker_id,status)
            VALUES(#{projectId},#{version},#{network.network,javaType=java.lang.String},#{networkVersion},#{beforeDeposit},
                   #{deposit},#{deposit},#{payout},#{reason},#{actor},'MAKER_DONE')
            """)
    int createNetworkSwitchCase(@Param("projectId") long projectId,@Param("version") long version,
            @Param("network") CregisNetwork network,@Param("networkVersion") long networkVersion,
            @Param("beforeDeposit") int beforeDeposit,
            @Param("deposit") int deposit,@Param("payout") int payout,@Param("reason") String reason,@Param("actor") long actor);

    @Select("SELECT LAST_INSERT_ID()")
    Long lastInsertId();
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_cregis_switch_case
                           WHERE project_id=#{projectId} AND status='MAKER_DONE' AND network <=> #{network,jdbcType=VARCHAR})
            """)
    boolean hasPendingSwitchCase(@Param("projectId") long projectId,@Param("network") String network);
    @Select("""
            SELECT id,project_id AS projectId,expected_version AS expectedVersion,
              assign_enabled AS assignEnabled,credit_enabled AS creditEnabled,payout_enabled AS payoutEnabled,
              network,expected_network_version AS expectedNetworkVersion,
              before_deposit_enabled AS beforeDepositEnabled,
              reason,maker_id AS makerId,status
            FROM nx_cregis_switch_case WHERE id=#{id} FOR UPDATE
            """)
    Map<String, Object> lockSwitchCase(@Param("id") long id);
    @Select("""
            SELECT id,expected_version AS expectedVersion,assign_enabled AS assignEnabled,
              credit_enabled AS creditEnabled,payout_enabled AS payoutEnabled,reason,
              network,expected_network_version AS expectedNetworkVersion,
              before_deposit_enabled AS beforeDepositEnabled,
              maker_id AS makerId,checker_id AS checkerId,status,
              created_at AS createdAt,checked_at AS checkedAt
            FROM nx_cregis_switch_case WHERE project_id=#{projectId}
            ORDER BY id DESC LIMIT 50
            """)
    List<Map<String, Object>> switchCases(@Param("projectId") long projectId);
    @Update("""
            UPDATE nx_cregis_switch_case SET checker_id=#{checkerId},status=#{status},checked_at=NOW()
             WHERE id=#{id} AND project_id=#{projectId} AND status='MAKER_DONE'
               AND maker_id<>#{checkerId}
            """)
    int checkSwitchCase(@Param("id") long id, @Param("projectId") long projectId,
                        @Param("checkerId") long checkerId, @Param("status") String status);
    /** General risk accounting keeps every reservation; only empty-pool bootstrap omits unsent internal holds. */
    default BigDecimal unresolvedExposure(long projectId) { return unresolvedExposure(projectId,true); }
    default Map<String,Object> poolPolicy() { return poolPolicy(CregisNetwork.BEP20); }
    default int setPoolRefillActive(boolean active) { return setPoolRefillActive(CregisNetwork.BEP20 ,active); }
    default int pausePoolSubmission(String code,int seconds) { return pausePoolSubmission(CregisNetwork.BEP20 ,code,seconds); }
    default Long lockCursor() { return lockCursor(CregisNetwork.BEP20); }
    default int ensureCursor(long block) { return ensureCursor(CregisNetwork.BEP20 ,block); }
    default Long cursor() { return cursor(CregisNetwork.BEP20); }
    default int advanceCursor(long next, long expected) { return advanceCursor(CregisNetwork.BEP20 ,next,expected); }
    default int addressObservationCount(long projectId,
                                String address, long block) { return addressObservationCount(CregisNetwork.BEP20 ,projectId,address,block); }
    default Map<String, Object> observationByLog(long projectId,
                                         String txid, int logIndex) { return observationByLog(CregisNetwork.BEP20 ,projectId,txid,logIndex); }
    default int insertObservation(long projectId, String txid,
                          int logIndex, String address,
                          String amount, long blockNumber,
                          String status) { return insertObservation(CregisNetwork.BEP20 ,projectId,txid,logIndex,address,amount,blockNumber,status); }
    default List<Map<String, Object>> lockEvent(long projectId, long cid) { return lockEvent(CregisNetwork.BEP20 ,projectId,cid); }
    default int insertEvent(CregisNetwork network, long userId, long projectId, long cid, String txid,
                    int logIndex, String address, BigDecimal amount, BigDecimal fee, BigDecimal net,
                    long blockNumber, String blockHash, int confirmations, String status) {
        return insertEvent(network, userId, projectId, cid, txid, logIndex, address, amount, fee, net,
                blockNumber, blockHash, confirmations, status, null);
    }
    default int insertEvent(long userId, long projectId,
                    long cid, String txid,
                    int logIndex, String address,
                    BigDecimal amount, BigDecimal fee,
                    BigDecimal net, long blockNumber,
                    String blockHash, int confirmations,
                    String status) { return insertEvent(CregisNetwork.BEP20 ,userId,projectId,cid,txid,logIndex,address,amount,fee,net,blockNumber,blockHash,confirmations,status,null); }
    default int recordTransferSender(long projectId,long cid,String sender) { return recordTransferSender(CregisNetwork.BEP20 ,projectId,cid,sender); }
    default Long eventId(long projectId, long cid) { return eventId(CregisNetwork.BEP20 ,projectId,cid); }
    default int insertDepositOrder(long userId, String bizNo,
                           String txid, int logIndex,
                           BigDecimal amount,
                           int confirmations, long ledgerId) { return insertDepositOrder(CregisNetwork.BEP20 ,userId,bizNo,txid,logIndex,amount,confirmations,ledgerId); }
    default Long firstAddressSecond(long projectId) { return firstAddressSecond(CregisNetwork.BEP20 ,projectId); }
    default int ensureWatermark(long second) { return ensureWatermark(CregisNetwork.BEP20 ,second); }
    default Long reconcileWatermark() { return reconcileWatermark(CregisNetwork.BEP20); }
    default int claimReconcileLease(String runId) { return claimReconcileLease(CregisNetwork.BEP20 ,runId); }
    default String activeReconcileRun() { return activeReconcileRun(CregisNetwork.BEP20); }
    default int failInterruptedReconcileRuns(long projectId, String runId) { return failInterruptedReconcileRuns(CregisNetwork.BEP20 ,projectId,runId); }
    default int releaseReconcileLease(String runId) { return releaseReconcileLease(CregisNetwork.BEP20 ,runId); }
    default Long lockReconcileWatermark() { return lockReconcileWatermark(CregisNetwork.BEP20); }
    default int advanceReconcileWatermark(long expected,
                                  long end, String runId) { return advanceReconcileWatermark(CregisNetwork.BEP20 ,expected,end,runId); }
    default int createReconcileRun(String runId, long projectId,
                           long start, long end) { return createReconcileRun(CregisNetwork.BEP20 ,runId,projectId,start,end); }
}
