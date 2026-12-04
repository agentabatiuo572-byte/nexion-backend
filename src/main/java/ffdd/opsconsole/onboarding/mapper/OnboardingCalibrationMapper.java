package ffdd.opsconsole.onboarding.mapper;

import ffdd.opsconsole.shared.canonical.StorefrontProductPublishGate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Persistence boundary for the authenticated user's onboarding calibration. */
@Mapper
// Statement-only SQL boundary for calibration plus versioned configuration.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface OnboardingCalibrationMapper {
    @Select("SELECT COALESCE(sandbox,0) FROM nx_user "
            + "WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    Integer userSandbox(@Param("userId") Long userId);

    @Select("SELECT COALESCE(sandbox,0) FROM nx_user "
            + "WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1 FOR UPDATE")
    Integer lockUserSandbox(@Param("userId") Long userId);

    @Select("""
            SELECT user_id userId,device_id deviceId,user_device_id userDeviceId,signal_json signalJson,derived_json derivedJson,
                   comparison_json comparisonJson,source,server_canonical serverCanonical,config_revision configRevision,
                   row_version rowVersion,idempotency_key idempotencyKey,request_hash requestHash,
                   activation_status activationStatus,activation_idempotency_key activationIdempotencyKey,
                   activation_request_hash activationRequestHash,source_environment sourceEnvironment,run_id runId
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment='PRODUCTION' AND run_id='' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    CalibrationRow findForUpdate(@Param("userId") Long userId, @Param("deviceId") String deviceId);

    @Select("""
            SELECT user_id userId,device_id deviceId,user_device_id userDeviceId,signal_json signalJson,derived_json derivedJson,
                   comparison_json comparisonJson,source,server_canonical serverCanonical,config_revision configRevision,
                   row_version rowVersion,idempotency_key idempotencyKey,request_hash requestHash,
                   activation_status activationStatus,activation_idempotency_key activationIdempotencyKey,
                   activation_request_hash activationRequestHash,source_environment sourceEnvironment,run_id runId
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId} AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    CalibrationRow findForUpdateScoped(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                                       @Param("sourceEnvironment") String sourceEnvironment,
                                       @Param("runId") String runId);

    @Select("""
            SELECT user_id userId,device_id deviceId,user_device_id userDeviceId,signal_json signalJson,derived_json derivedJson,
                   comparison_json comparisonJson,source,server_canonical serverCanonical,config_revision configRevision,
                   row_version rowVersion,idempotency_key idempotencyKey,request_hash requestHash,
                   activation_status activationStatus,activation_idempotency_key activationIdempotencyKey,
                   activation_request_hash activationRequestHash,source_environment sourceEnvironment,run_id runId
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment='PRODUCTION' AND run_id='' AND is_deleted=0
             LIMIT 1
            """)
    CalibrationRow find(@Param("userId") Long userId, @Param("deviceId") String deviceId);

    @Select("""
            SELECT user_id userId,device_id deviceId,user_device_id userDeviceId,signal_json signalJson,derived_json derivedJson,
                   comparison_json comparisonJson,source,server_canonical serverCanonical,config_revision configRevision,
                   row_version rowVersion,idempotency_key idempotencyKey,request_hash requestHash,
                   activation_status activationStatus,activation_idempotency_key activationIdempotencyKey,
                   activation_request_hash activationRequestHash,source_environment sourceEnvironment,run_id runId
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId} AND is_deleted=0
             LIMIT 1
            """)
    CalibrationRow findScoped(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                              @Param("sourceEnvironment") String sourceEnvironment,
                              @Param("runId") String runId);

    @Insert("""
            INSERT INTO nx_onboarding_calibration
              (user_id,device_id,signal_json,derived_json,comparison_json,source,server_canonical,source_environment,run_id,
               config_revision,row_version,idempotency_key,request_hash,activation_status,created_at,updated_at,is_deleted)
            VALUES (#{row.userId},#{row.deviceId},#{row.signalJson},#{row.derivedJson},#{row.comparisonJson},
                    'server',1,'PRODUCTION','',#{row.configRevision},0,#{row.idempotencyKey},#{row.requestHash},'CALIBRATED',NOW(6),NOW(6),0)
            ON DUPLICATE KEY UPDATE
              signal_json=IF(is_deleted=1,VALUES(signal_json),signal_json),
              derived_json=IF(is_deleted=1,VALUES(derived_json),derived_json),
              comparison_json=IF(is_deleted=1,VALUES(comparison_json),comparison_json),
              source=IF(is_deleted=1,'server',source),
              server_canonical=IF(is_deleted=1,1,server_canonical),
              config_revision=IF(is_deleted=1,VALUES(config_revision),config_revision),
              row_version=IF(is_deleted=1,0,row_version),
              idempotency_key=IF(is_deleted=1,VALUES(idempotency_key),idempotency_key),
              request_hash=IF(is_deleted=1,VALUES(request_hash),request_hash),
              activation_status=IF(is_deleted=1,'CALIBRATED',activation_status),
              activation_idempotency_key=IF(is_deleted=1,NULL,activation_idempotency_key),
              activation_request_hash=IF(is_deleted=1,NULL,activation_request_hash),
              updated_at=IF(is_deleted=1,NOW(6),updated_at),
              is_deleted=0
            """)
    int insert(@Param("row") CalibrationWrite row);

    @Insert("""
            INSERT INTO nx_onboarding_calibration
              (user_id,device_id,signal_json,derived_json,comparison_json,source,server_canonical,source_environment,run_id,
               config_revision,row_version,idempotency_key,request_hash,activation_status,created_at,updated_at,is_deleted)
            VALUES (#{row.userId},#{row.deviceId},#{row.signalJson},#{row.derivedJson},#{row.comparisonJson},
                    'server',1,#{row.sourceEnvironment},#{row.runId},#{row.configRevision},0,#{row.idempotencyKey},
                    #{row.requestHash},'CALIBRATED',NOW(6),NOW(6),0)
            ON DUPLICATE KEY UPDATE
              signal_json=IF(is_deleted=1,VALUES(signal_json),signal_json),
              derived_json=IF(is_deleted=1,VALUES(derived_json),derived_json),
              comparison_json=IF(is_deleted=1,VALUES(comparison_json),comparison_json),
              source=IF(is_deleted=1,'server',source),
              server_canonical=IF(is_deleted=1,1,server_canonical),
              config_revision=IF(is_deleted=1,VALUES(config_revision),config_revision),
              row_version=IF(is_deleted=1,0,row_version),
              idempotency_key=IF(is_deleted=1,VALUES(idempotency_key),idempotency_key),
              request_hash=IF(is_deleted=1,VALUES(request_hash),request_hash),
              activation_status=IF(is_deleted=1,'CALIBRATED',activation_status),
              activation_idempotency_key=IF(is_deleted=1,NULL,activation_idempotency_key),
              activation_request_hash=IF(is_deleted=1,NULL,activation_request_hash),
              updated_at=IF(is_deleted=1,NOW(6),updated_at),
              is_deleted=0
            """)
    int insertScoped(@Param("row") CalibrationWrite row);

    @Insert("""
            INSERT INTO nx_onboarding_calibration
              (user_id,device_id,signal_json,derived_json,comparison_json,source,server_canonical,source_environment,run_id,
               config_revision,row_version,idempotency_key,request_hash,activation_status,
               activation_idempotency_key,activation_request_hash,created_at,updated_at,is_deleted)
            VALUES (#{row.userId},#{row.deviceId},JSON_OBJECT(),JSON_OBJECT(),JSON_ARRAY(),
                    'server',1,#{row.sourceEnvironment},#{row.runId},0,0,#{row.calibrationIdempotencyKey},
                    #{row.calibrationRequestHash},'DEFERRED',#{row.activationIdempotencyKey},
                    #{row.activationRequestHash},NOW(6),NOW(6),0)
            ON DUPLICATE KEY UPDATE
              signal_json=IF(is_deleted=1,JSON_OBJECT(),signal_json),
              derived_json=IF(is_deleted=1,JSON_OBJECT(),derived_json),
              comparison_json=IF(is_deleted=1,JSON_ARRAY(),comparison_json),
              source=IF(is_deleted=1,'server',source),
              server_canonical=IF(is_deleted=1,1,server_canonical),
              source_environment=IF(is_deleted=1,VALUES(source_environment),source_environment),
              run_id=IF(is_deleted=1,VALUES(run_id),run_id),
              user_device_id=IF(is_deleted=1,NULL,user_device_id),
              config_revision=IF(is_deleted=1,0,config_revision),
              row_version=IF(is_deleted=1,0,row_version),
              idempotency_key=IF(is_deleted=1,VALUES(idempotency_key),idempotency_key),
              request_hash=IF(is_deleted=1,VALUES(request_hash),request_hash),
              activation_status=IF(is_deleted=1,'DEFERRED',activation_status),
              activation_idempotency_key=IF(is_deleted=1,VALUES(activation_idempotency_key),activation_idempotency_key),
              activation_request_hash=IF(is_deleted=1,VALUES(activation_request_hash),activation_request_hash),
              updated_at=IF(is_deleted=1,NOW(6),updated_at),
              is_deleted=0
            """)
    int insertDeferred(@Param("row") DeferredWrite row);

    @Update("""
             UPDATE nx_onboarding_calibration
               SET signal_json=#{signalJson},derived_json=#{derivedJson},comparison_json=#{comparisonJson},
                   config_revision=#{configRevision},row_version=row_version+1,
                   idempotency_key=#{idempotencyKey},request_hash=#{requestHash},
                   activation_status='CALIBRATED',activation_idempotency_key=NULL,activation_request_hash=NULL,
                   updated_at=NOW(6)
             WHERE user_id=#{userId} AND device_id=#{deviceId} AND source_environment='PRODUCTION' AND run_id=''
               AND row_version=#{expectedVersion} AND is_deleted=0
            """)
    int update(@Param("userId") Long userId, @Param("deviceId") String deviceId,
               @Param("expectedVersion") Long expectedVersion, @Param("signalJson") String signalJson,
               @Param("derivedJson") String derivedJson, @Param("comparisonJson") String comparisonJson,
               @Param("configRevision") Long configRevision, @Param("idempotencyKey") String idempotencyKey,
               @Param("requestHash") String requestHash);

    @Update("""
            UPDATE nx_onboarding_calibration
               SET signal_json=#{signalJson},derived_json=#{derivedJson},comparison_json=#{comparisonJson},
                   config_revision=#{configRevision},row_version=row_version+1,
                   idempotency_key=#{idempotencyKey},request_hash=#{requestHash},
                   activation_status='CALIBRATED',activation_idempotency_key=NULL,activation_request_hash=NULL,
                   updated_at=NOW(6)
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId}
               AND row_version=#{expectedVersion} AND is_deleted=0
            """)
    int updateScoped(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                     @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId,
                     @Param("expectedVersion") Long expectedVersion, @Param("signalJson") String signalJson,
                     @Param("derivedJson") String derivedJson, @Param("comparisonJson") String comparisonJson,
                     @Param("configRevision") Long configRevision, @Param("idempotencyKey") String idempotencyKey,
                     @Param("requestHash") String requestHash);

    @Update("""
            UPDATE nx_onboarding_calibration
               SET activation_status=#{status},user_device_id=#{userDeviceId},activation_idempotency_key=#{idempotencyKey},
                   activation_request_hash=#{requestHash},row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment='PRODUCTION' AND run_id=''
               AND row_version=#{expectedVersion} AND is_deleted=0
            """)
    int updateActivation(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                          @Param("expectedVersion") Long expectedVersion, @Param("userDeviceId") Long userDeviceId,
                          @Param("status") String status,
                          @Param("idempotencyKey") String idempotencyKey, @Param("requestHash") String requestHash);

    @Update("""
            UPDATE nx_onboarding_calibration
               SET activation_status=#{status},user_device_id=#{userDeviceId},activation_idempotency_key=#{idempotencyKey},
                   activation_request_hash=#{requestHash},row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND device_id=#{deviceId}
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId}
               AND row_version=#{expectedVersion} AND is_deleted=0
            """)
    int updateActivationScoped(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                               @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId,
                               @Param("expectedVersion") Long expectedVersion, @Param("userDeviceId") Long userDeviceId,
                               @Param("status") String status,
                               @Param("idempotencyKey") String idempotencyKey, @Param("requestHash") String requestHash);

    @Insert("""
            INSERT INTO nx_user_device(
              user_id,source_order_no,product_id,product_code,product_tier,instance_no,name,device_type,generation,
              gpu_model,vram_total_gb,base_power_w,dc_location,price_usdt_snapshot,ownership_status,source_channel,
              source_environment,run_id,status,hashrate,daily_usdt,daily_nex,last_seen_at,purchased_at,activated_at,deactivated_at,
              pending_deactivate,row_version,created_at,updated_at,is_deleted)
            VALUES(#{userId},#{instanceNo},NULL,'phone',#{productTier},#{instanceNo},'Your phone','MOBILE',1,
              #{gpuModel},#{vramTotalGb},0,'User device',0,'OWNED','ONBOARDING',
              #{sourceEnvironment},#{runId},'ACTIVE',#{tops},#{dailyUsdt},#{dailyNex},NOW(6),NOW(),NOW(),NULL,0,0,NOW(6),NOW(6),0)
            ON DUPLICATE KEY UPDATE
              user_id=IF(user_id=VALUES(user_id) AND source_environment=VALUES(source_environment)
                  AND run_id=VALUES(run_id),user_id,NULL),source_order_no=VALUES(source_order_no),
              product_code='phone',product_tier=VALUES(product_tier),name='Your phone',device_type='MOBILE',
              gpu_model=VALUES(gpu_model),vram_total_gb=VALUES(vram_total_gb),base_power_w=0,
              dc_location='User device',price_usdt_snapshot=0,ownership_status='OWNED',source_channel='ONBOARDING',
              status='ACTIVE',hashrate=VALUES(hashrate),daily_usdt=VALUES(daily_usdt),daily_nex=VALUES(daily_nex),
              last_seen_at=NOW(6),purchased_at=COALESCE(purchased_at,NOW()),activated_at=NOW(),deactivated_at=NULL,
              pending_deactivate=IF(EXISTS(SELECT 1 FROM nx_device_slot_replacement r
                WHERE r.user_id=#{userId} AND r.old_device_id=nx_user_device.id),pending_deactivate,0),
              row_version=row_version+1,updated_at=NOW(6),is_deleted=0
            """)
    int upsertPhoneDevice(@Param("userId") Long userId, @Param("instanceNo") String instanceNo,
                          @Param("productTier") String productTier, @Param("gpuModel") String gpuModel,
                          @Param("vramTotalGb") Integer vramTotalGb, @Param("tops") BigDecimal tops,
                          @Param("dailyUsdt") BigDecimal dailyUsdt, @Param("dailyNex") BigDecimal dailyNex,
                          @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId);

    @Select("SELECT UPPER(TRIM(status)) FROM nx_user_device WHERE user_id=#{userId} AND instance_no=#{instanceNo} "
            + "AND source_environment=#{sourceEnvironment} AND run_id=#{runId} FOR UPDATE")
    String lockPhoneDeviceStatus(@Param("userId") Long userId, @Param("instanceNo") String instanceNo,
                                 @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId);

    @Select("SELECT id FROM nx_user_device WHERE user_id=#{userId} AND instance_no=#{instanceNo} "
            + "AND source_channel='ONBOARDING' AND source_environment=#{sourceEnvironment} AND run_id=#{runId} "
            + "AND is_deleted=0 LIMIT 1 FOR UPDATE")
    Long phoneDeviceId(@Param("userId") Long userId, @Param("instanceNo") String instanceNo,
                       @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId);

    @Update("""
            UPDATE nx_user_device
               SET status='DEACTIVATED',activated_at=NULL,deactivated_at=NOW(6),pending_deactivate=0,
                   row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND instance_no=#{instanceNo} AND source_channel='ONBOARDING'
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId}
               AND UPPER(device_type) IN ('MOBILE','PHONE') AND activated_at IS NOT NULL AND is_deleted=0
               AND UPPER(TRIM(status)) NOT IN ('RECYCLED','RETIRED')
            """)
    int deactivatePhoneDevice(@Param("userId") Long userId,
                              @Param("instanceNo") String instanceNo,
                              @Param("sourceEnvironment") String sourceEnvironment,
                              @Param("runId") String runId);

    @Update("""
            UPDATE nx_user_device
               SET status='DEACTIVATED',activated_at=NULL,deactivated_at=NOW(6),pending_deactivate=0,
                   row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND id<>#{keepUserDeviceId} AND source_channel='ONBOARDING'
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId}
               AND UPPER(device_type) IN ('MOBILE','PHONE') AND activated_at IS NOT NULL AND is_deleted=0
               AND UPPER(TRIM(status)) NOT IN ('RECYCLED','RETIRED')
            """)
    int deactivateOtherPhoneDevices(@Param("userId") Long userId,
                                    @Param("keepUserDeviceId") Long keepUserDeviceId,
                                    @Param("sourceEnvironment") String sourceEnvironment,
                                    @Param("runId") String runId);

    @Select("""
            SELECT t.task_no AS taskNo, t.user_device_id AS userDeviceId
              FROM nx_compute_task t
              JOIN nx_user_device d ON d.id=t.user_device_id AND d.user_id=t.user_id
             WHERE t.user_id=#{userId} AND t.user_device_id<>#{keepUserDeviceId}
               AND t.source_environment='PRODUCTION' AND t.is_deleted=0
               AND UPPER(t.status) IN ('CLAIMED','RUNNING')
               AND d.source_channel='ONBOARDING' AND d.source_environment='PRODUCTION'
               AND d.run_id='' AND UPPER(d.device_type) IN ('MOBILE','PHONE') AND d.is_deleted=0
             ORDER BY t.id FOR UPDATE
            """)
    List<ReplacedPhoneTask> lockOtherPhoneTasks(@Param("userId") Long userId,
                                                @Param("keepUserDeviceId") Long keepUserDeviceId);

    @Update("""
            UPDATE nx_compute_task
               SET status='CANCELLED',last_error='PHONE_REPLACED',updated_at=NOW(6)
             WHERE user_id=#{userId} AND user_device_id=#{userDeviceId} AND task_no=#{taskNo}
               AND source_environment='PRODUCTION' AND is_deleted=0
               AND UPPER(status) IN ('CLAIMED','RUNNING') AND proof_consumed_at IS NULL
            """)
    int cancelReplacedPhoneTask(@Param("userId") Long userId,
                                @Param("userDeviceId") Long userDeviceId,
                                @Param("taskNo") String taskNo);

    @Update("""
            UPDATE nx_user_device_runtime r
              JOIN nx_user_device d ON d.id=r.user_device_id AND d.user_id=#{userId}
               SET r.active_task_no=NULL,r.online_status='OFFLINE',
                   r.paused_reason=CASE WHEN r.paused_reason IS NULL OR r.paused_reason IN ('','PHONE_LOW_BATTERY','PHONE_OFFLINE','PHONE_REPLACED') THEN 'PHONE_REPLACED' ELSE r.paused_reason END,
                   r.network_reachable=0,
                   r.updated_at=NOW(6)
             WHERE d.id<>#{keepUserDeviceId} AND d.source_channel='ONBOARDING'
               AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.device_type) IN ('MOBILE','PHONE') AND d.is_deleted=0 AND r.is_deleted=0
            """)
    int clearReplacedPhoneRuntime(@Param("userId") Long userId,
                                  @Param("keepUserDeviceId") Long keepUserDeviceId);

    @Select("SELECT id FROM nx_user_device WHERE user_id=#{userId} AND source_channel='ONBOARDING' "
            + "AND source_environment='PRODUCTION' AND run_id='' AND UPPER(device_type) IN ('MOBILE','PHONE') "
            + "AND is_deleted=0 ORDER BY id FOR UPDATE")
    List<Long> lockPhoneDevices(@Param("userId") Long userId);

    record ReplacedPhoneTask(String taskNo, Long userDeviceId) { }

    @Update("""
            UPDATE nx_user_device_runtime r JOIN nx_user_device d ON d.id=r.user_device_id
               SET r.paused_reason=NULL,r.online_status='OFFLINE',r.network_reachable=0,r.updated_at=NOW(6)
             WHERE d.user_id=#{userId} AND d.id=#{userDeviceId} AND d.source_channel='ONBOARDING'
               AND d.source_environment='PRODUCTION' AND d.run_id='' AND d.is_deleted=0 AND r.is_deleted=0
               AND UPPER(d.device_type) IN ('MOBILE','PHONE') AND r.paused_reason='PHONE_REPLACED'
               AND UPPER(TRIM(d.status)) NOT IN ('RECYCLED','RETIRED')
            """)
    int restoreBoundPhoneRuntime(@Param("userId") Long userId,@Param("userDeviceId") Long userDeviceId);

    @Update("""
            UPDATE nx_user_device_runtime r JOIN nx_user_device d ON d.id=r.user_device_id
               SET r.paused_reason=NULL,r.online_status='OFFLINE',r.network_reachable=0,r.updated_at=NOW(6)
             WHERE d.user_id=#{userId} AND d.id=#{userDeviceId} AND d.source_channel='ONBOARDING'
               AND d.source_environment='PRODUCTION' AND d.run_id='' AND d.is_deleted=0 AND r.is_deleted=0
               AND d.status='ACTIVE' AND d.ownership_status='OWNED'
               AND UPPER(d.device_type) IN ('MOBILE','PHONE')
               AND BINARY r.paused_reason = BINARY 'USER_DEACTIVATED'
            """)
    int resumeUserDeactivatedPhoneRuntime(@Param("userId") Long userId,@Param("userDeviceId") Long userDeviceId);

    @Update("""
            UPDATE nx_onboarding_calibration
               SET activation_status='DEFERRED',row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND (user_device_id IS NULL OR user_device_id<>#{keepUserDeviceId})
               AND source_environment=#{sourceEnvironment} AND run_id=#{runId}
               AND activation_status='ACTIVE' AND is_deleted=0
            """)
    int deferOtherPhoneCalibrations(@Param("userId") Long userId,
                                    @Param("keepUserDeviceId") Long keepUserDeviceId,
                                    @Param("sourceEnvironment") String sourceEnvironment,
                                    @Param("runId") String runId);

    @Select("""
            SELECT tier,name,tops_min topsMin,tops_max topsMax,base_rate_usdt baseRateUsdt,
                   base_rate_nex baseRateNex,revision
              FROM nx_onboarding_phone_tier_config
             WHERE active=1 AND is_deleted=0 ORDER BY tier
            """)
    List<TierRow> activeTiers();

    @Select("""
            SELECT tier,name,tops_min topsMin,tops_max topsMax,base_rate_usdt baseRateUsdt,
                   base_rate_nex baseRateNex,revision
              FROM nx_onboarding_phone_tier_config
             WHERE active=1 AND is_deleted=0 AND tier=#{tier}
            """)
    TierRow activeTier(int tier);

    @Select("""
            SELECT c.config_key configKey,
                   CASE WHEN c.config_key='phone' THEN c.label ELSE p.name END label,
                   CASE WHEN c.config_key='phone' THEN t.base_rate_usdt ELSE p.estimated_daily_usdt END dailyUsdt,
                   CASE WHEN c.config_key='phone' THEN t.base_rate_nex ELSE p.daily_nex END dailyNex,
                   c.sort_order sortOrder,
                   GREATEST(c.revision,COALESCE(t.revision,0),
                     COALESCE(CAST(UNIX_TIMESTAMP(p.updated_at)*1000000 AS SIGNED),0)) revision
              FROM nx_onboarding_yield_comparison_config c
              LEFT JOIN nx_onboarding_phone_tier_config t
                ON c.config_key='phone' AND t.tier=3 AND t.active=1 AND t.is_deleted=0
              LEFT JOIN nx_product p
                ON c.config_key<>'phone' AND p.product_no=c.product_no
               AND p.product_type IN ('DEVICE','SERVER')
               AND p.is_deleted=0 AND p.store_visible=1
               AND p.estimated_daily_usdt>0 AND p.daily_nex>0
               AND (LOWER(COALESCE(NULLIF(p.store_status,''),'')) IN ('on','active','listed','on_sale')
                    OR (COALESCE(p.store_status,'')='' AND UPPER(p.status) IN ('ACTIVE','ON_SALE')))
               AND
            """ + StorefrontProductPublishGate.PUBLISHABLE_SQL + """

             WHERE c.active=1 AND c.is_deleted=0
               AND ((c.config_key='phone' AND t.tier IS NOT NULL)
                    OR (c.config_key IN ('s1','pro','rack') AND p.id IS NOT NULL))
             ORDER BY c.sort_order,c.config_key
            """)
    List<ComparisonRow> activeComparisons();

    /** Snapshots holding the account's iPhone range allocations, newest first; the caller holds the user lock. */
    @Select("""
            SELECT derived_json FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND source_environment=#{sourceEnvironment} AND run_id=#{runId} AND is_deleted=0
               AND (JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.calibrationMethod')) IN ('IOS_MODEL_RANGE','ANDROID_SOC_RANGE')
                    OR JSON_CONTAINS_PATH(derived_json,'one','$.iosAllocations'))
             ORDER BY updated_at DESC,id DESC
            """)
    List<String> iosRangeAllocations(@Param("userId") Long userId, @Param("sourceEnvironment") String sourceEnvironment,
                                     @Param("runId") String runId);

    /** Calibrations grouped by what decides a match: platform, model and the reported chip identifiers. */
    @Select("""
            SELECT NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.model')),'null') model,
                   JSON_EXTRACT(signal_json,'$.socIds') socIds,
                   CAST(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.tier')) AS SIGNED) tier,
                   CAST(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.computeValue')) AS DECIMAL(12,3)) computeValue,
                   COUNT(*) count
              FROM nx_onboarding_calibration
             WHERE is_deleted=0 AND source_environment='PRODUCTION' AND run_id=''
             GROUP BY platform,model,socIds,tier,computeValue
            """)
    List<HardwareGroup> calibrationHardwareGroups();

    /** Calibrations waiting for verification by reported identifiers and reason, all identifiers of a request together. */
    @Select("""
            SELECT NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.model')),'null') model,
                   JSON_EXTRACT(signal_json,'$.socIds') socIds,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.pendingReason')),'null') reason,
                   COUNT(*) count
              FROM nx_onboarding_calibration
             WHERE is_deleted=0 AND source_environment='PRODUCTION' AND run_id=''
               AND JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.calibrationStatus'))='PENDING_VERIFICATION'
             GROUP BY platform,model,socIds,reason ORDER BY count DESC LIMIT 100
            """)
    List<PendingHardware> pendingHardware();

    /** Model reports of the account's installations touched within the window: the latest report and the lock. */
    @Select("""
            SELECT NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.model')),'null') model,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.platform')),'null') lockPlatform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.model')),'null') lockModel
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND source_environment=#{sourceEnvironment} AND run_id=#{runId} AND is_deleted=0
               AND updated_at >= NOW(6) - INTERVAL #{days} DAY
            """)
    List<ModelReport> accountModelReports(@Param("userId") Long userId, @Param("sourceEnvironment") String sourceEnvironment,
                                          @Param("runId") String runId, @Param("days") int days);

    /** Per model risk check: production calibrations touched within the window that it flagged or held, and their accounts. */
    @Select("""
            SELECT f.code code,COUNT(*) flagged,
                   SUM(JSON_UNQUOTE(JSON_EXTRACT(c.derived_json,'$.pendingReason'))=f.code) held,
                   COUNT(DISTINCT c.user_id) accounts
              FROM nx_onboarding_calibration c
              JOIN JSON_TABLE(c.derived_json,'$.riskFlags[*]' COLUMNS (code VARCHAR(32) PATH '$')) f
             WHERE c.is_deleted=0 AND c.source_environment='PRODUCTION' AND c.run_id=''
               AND c.updated_at >= NOW(6) - INTERVAL #{days} DAY
             GROUP BY f.code
            """)
    List<RiskCheckStat> riskCheckStats(@Param("days") int days);

    /** The most flagged reported models per check within the window. */
    @Select("""
            SELECT f.code code,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(c.signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(c.signal_json,'$.model')),'null') model,
                   COUNT(*) flagged,
                   SUM(JSON_UNQUOTE(JSON_EXTRACT(c.derived_json,'$.pendingReason'))=f.code) held
              FROM nx_onboarding_calibration c
              JOIN JSON_TABLE(c.derived_json,'$.riskFlags[*]' COLUMNS (code VARCHAR(32) PATH '$')) f
             WHERE c.is_deleted=0 AND c.source_environment='PRODUCTION' AND c.run_id=''
               AND c.updated_at >= NOW(6) - INTERVAL #{days} DAY
             GROUP BY f.code,platform,model ORDER BY flagged DESC,f.code LIMIT 50
            """)
    List<RiskModelStat> riskModelStats(@Param("days") int days);

    /** Every installation of the account with its model lock, for support. */
    @Select("""
            SELECT device_id deviceId,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.model')),'null') model,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.platform')),'null') lockPlatform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.model')),'null') lockModel,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.calibrationStatus')),'null') calibrationStatus,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.pendingReason')),'null') pendingReason,
                   activation_status activationStatus,
                   CAST(UNIX_TIMESTAMP(updated_at)*1000 AS UNSIGNED) updatedAt,
                   row_version rowVersion,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.released')),'null') released,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.socKey')),'null') lockSocKey
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND source_environment=#{sourceEnvironment} AND run_id=#{runId} AND is_deleted=0
             ORDER BY updated_at DESC,id DESC LIMIT 50
            """)
    List<ModelLockRow> modelLocks(@Param("userId") Long userId, @Param("sourceEnvironment") String sourceEnvironment,
                                  @Param("runId") String runId);

    /** One installation of the account with its model lock, whatever its age. */
    @Select("""
            SELECT device_id deviceId,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.platform')),'null') platform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(signal_json,'$.model')),'null') model,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.platform')),'null') lockPlatform,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.model')),'null') lockModel,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.calibrationStatus')),'null') calibrationStatus,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.pendingReason')),'null') pendingReason,
                   activation_status activationStatus,
                   CAST(UNIX_TIMESTAMP(updated_at)*1000 AS UNSIGNED) updatedAt,
                   row_version rowVersion,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.released')),'null') released,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(derived_json,'$.installModelLock.socKey')),'null') lockSocKey
              FROM nx_onboarding_calibration
             WHERE user_id=#{userId} AND device_id=#{deviceId} AND source_environment=#{sourceEnvironment}
               AND run_id=#{runId} AND is_deleted=0
            """)
    ModelLockRow modelLock(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                           @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId);

    /**
     * Support releases an installation's model lock with an explicit marker, so the next calibration
     * locks the model it then reports rather than falling back to the last report. The revision is the
     * row support looked at: a calibration in between changes it and the release does nothing.
     * updated_at is left alone so ordering and the churn window keep describing reports.
     */
    @Update("""
            UPDATE nx_onboarding_calibration
               SET derived_json=JSON_SET(derived_json,'$.installModelLock',JSON_OBJECT('released',TRUE)),updated_at=updated_at
             WHERE user_id=#{userId} AND device_id=#{deviceId} AND source_environment=#{sourceEnvironment}
               AND run_id=#{runId} AND is_deleted=0 AND row_version=#{expectedRevision}
            """)
    int releaseModelLock(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                         @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId,
                         @Param("expectedRevision") long expectedRevision);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_phone_binding WHERE user_id=#{userId} "
            + "AND source_environment=#{sourceEnvironment} AND run_id=#{runId})")
    Boolean hasPhoneBinding(@Param("userId") Long userId, @Param("sourceEnvironment") String sourceEnvironment,
                            @Param("runId") String runId);

    @Select("""
            SELECT installation_id installationId,user_device_id userDeviceId,hardware_key hardwareKey,
                   CAST(UNIX_TIMESTAMP(changed_at)*1000 AS UNSIGNED) changedAt,version
              FROM nx_phone_binding WHERE user_id=#{userId} AND source_environment=#{sourceEnvironment}
                AND run_id=#{runId} FOR UPDATE
            """)
    PhoneBindingRow phoneBinding(@Param("userId") Long userId, @Param("sourceEnvironment") String sourceEnvironment,
                                @Param("runId") String runId);

    @Insert("""
            INSERT INTO nx_phone_binding
                (user_id,source_environment,run_id,installation_id,execution_installation_id,user_device_id,hardware_key,changed_at,version)
            VALUES (#{userId},#{sourceEnvironment},#{runId},#{installationId},#{installationId},#{userDeviceId},#{hardwareKey},NOW(6),1)
            ON DUPLICATE KEY UPDATE
                recovery_key_hash=IF(installation_id=VALUES(installation_id) AND user_device_id=VALUES(user_device_id)
                    AND (hardware_key='' OR hardware_key=VALUES(hardware_key)),recovery_key_hash,NULL),
                changed_at=IF(installation_id=VALUES(installation_id)
                    AND (hardware_key='' OR hardware_key=VALUES(hardware_key)),changed_at,NOW(6)),
                installation_id=VALUES(installation_id),user_device_id=VALUES(user_device_id),
                execution_installation_id=VALUES(execution_installation_id),
                hardware_key=VALUES(hardware_key),version=version+1
            """)
    int savePhoneBinding(@Param("userId") Long userId, @Param("installationId") String installationId,
                         @Param("userDeviceId") Long userDeviceId, @Param("hardwareKey") String hardwareKey,
                         @Param("sourceEnvironment") String sourceEnvironment, @Param("runId") String runId);

    record PhoneBindingRow(String installationId, Long userDeviceId, String hardwareKey, long changedAt, long version) { }

    @Select("""
            SELECT recovery_key_hash FROM nx_phone_binding
             WHERE user_id=#{userId} AND source_environment=#{environment} AND run_id=#{runId}
            """)
    String phoneRecoveryKeyHash(@Param("userId") long userId, @Param("environment") String environment,
                                @Param("runId") String runId);

    @Update("""
            UPDATE nx_phone_binding SET recovery_key_hash=#{hash}
             WHERE user_id=#{userId} AND source_environment=#{environment} AND run_id=#{runId}
               AND recovery_key_hash IS NULL AND installation_id=#{installationId}
            """)
    int enrollPhoneRecoveryKey(@Param("userId") long userId, @Param("environment") String environment,
                               @Param("runId") String runId, @Param("installationId") String installationId,
                               @Param("hash") String hash);

    @Update("""
            UPDATE nx_phone_binding
               SET installation_id=#{installationId},execution_installation_id=#{installationId}
             WHERE user_id=#{userId} AND source_environment=#{environment} AND run_id=#{runId}
               AND version=#{version} AND installation_id=#{previousInstallationId}
            """)
    int recoverPhoneBinding(@Param("userId") long userId, @Param("environment") String environment,
                            @Param("runId") String runId, @Param("installationId") String installationId,
                            @Param("previousInstallationId") String previousInstallationId, @Param("version") long version);

    @Insert("""
            INSERT INTO nx_onboarding_calibration
              (user_id,device_id,user_device_id,signal_json,derived_json,comparison_json,source,server_canonical,
               source_environment,run_id,config_revision,row_version,idempotency_key,request_hash,activation_status,
               activation_idempotency_key,activation_request_hash,created_at,updated_at,is_deleted)
            SELECT previous.user_id,#{installationId},previous.user_device_id,previous.signal_json,previous.derived_json,
                   previous.comparison_json,previous.source,previous.server_canonical,previous.source_environment,
                   previous.run_id,previous.config_revision,previous.row_version+1,#{key},#{hash},'ACTIVE',NULL,NULL,NOW(6),NOW(6),0
              FROM nx_onboarding_calibration AS previous
             WHERE previous.user_id=#{userId} AND previous.device_id=#{oldInstallationId}
               AND previous.source_environment=#{environment} AND previous.run_id=#{runId}
               AND previous.activation_status='ACTIVE' AND previous.is_deleted=0
            ON DUPLICATE KEY UPDATE
                user_device_id=VALUES(user_device_id),signal_json=VALUES(signal_json),derived_json=VALUES(derived_json),
                comparison_json=VALUES(comparison_json),source=VALUES(source),server_canonical=VALUES(server_canonical),
                config_revision=VALUES(config_revision),row_version=nx_onboarding_calibration.row_version+1,
                idempotency_key=VALUES(idempotency_key),request_hash=VALUES(request_hash),activation_status='ACTIVE',
                activation_idempotency_key=NULL,activation_request_hash=NULL,updated_at=NOW(6),is_deleted=0
            """)
    int recoverPhoneCalibration(@Param("userId") long userId, @Param("environment") String environment,
                                @Param("runId") String runId, @Param("oldInstallationId") String oldInstallationId,
                                @Param("installationId") String installationId, @Param("key") String key,
                                @Param("hash") String hash);

    @Update("""
            UPDATE nx_onboarding_calibration
               SET activation_status='DEFERRED',user_device_id=NULL,row_version=row_version+1,updated_at=NOW(6)
             WHERE user_id=#{userId} AND device_id=#{installationId} AND source_environment=#{environment}
               AND run_id=#{runId} AND is_deleted=0 AND activation_status='ACTIVE'
            """)
    int retireRecoveredCalibration(@Param("userId") long userId, @Param("environment") String environment,
                                   @Param("runId") String runId, @Param("installationId") String installationId);

    @Select("""
            SELECT instance_no FROM nx_user_device
             WHERE user_id=#{userId} AND id=#{deviceId} AND source_environment=#{environment}
               AND run_id=#{runId} AND is_deleted=0 AND source_channel='ONBOARDING'
               AND device_type IN ('MOBILE','PHONE') AND ownership_status='OWNED'
               AND UPPER(TRIM(status)) NOT IN ('RECYCLED','RETIRED')
            """)
    String ownedPhoneInstance(@Param("userId") long userId, @Param("environment") String environment,
                              @Param("runId") String runId, @Param("deviceId") long deviceId);

    @Select("""
            SELECT d.instance_no FROM nx_phone_binding b JOIN nx_user_device d ON d.id=b.user_device_id
             WHERE b.user_id=#{userId} AND b.source_environment=#{environment} AND b.run_id=#{runId}
               AND b.installation_id=#{installationId} AND b.recovery_key_hash IS NOT NULL
               AND d.user_id=b.user_id AND d.source_environment=b.source_environment AND d.run_id=b.run_id
               AND d.source_channel='ONBOARDING' AND UPPER(d.device_type) IN ('MOBILE','PHONE')
               AND ((d.is_deleted=0 AND d.ownership_status='OWNED')
                    OR UPPER(TRIM(d.status)) IN ('RECYCLED','RETIRED'))
            """)
    String currentRecoverablePhoneInstance(@Param("userId") long userId, @Param("environment") String environment,
                                          @Param("runId") String runId, @Param("installationId") String installationId);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_phone_binding b JOIN nx_user_device d ON d.id=b.user_device_id
              WHERE b.user_id=#{userId} AND b.source_environment=#{environment} AND b.run_id=#{runId}
                AND b.installation_id<>#{installationId} AND b.recovery_key_hash IS NOT NULL
                AND d.user_id=b.user_id AND d.source_environment=b.source_environment AND d.run_id=b.run_id
                AND d.instance_no=#{instanceNo})
            """)
    boolean phoneInstanceBoundToOtherInstallation(@Param("userId") long userId, @Param("environment") String environment,
            @Param("runId") String runId, @Param("installationId") String installationId, @Param("instanceNo") String instanceNo);

    @Select("""
        SELECT r.paused_reason FROM nx_user_device_runtime r
          JOIN nx_user_device d ON d.id=r.user_device_id
         WHERE d.user_id=#{userId} AND d.id=#{deviceId} AND d.is_deleted=0 AND r.is_deleted=0
           AND NULLIF(TRIM(r.paused_reason),'') IS NOT NULL
           AND r.paused_reason NOT IN ('PHONE_REPLACED','PHONE_LOW_BATTERY','PHONE_OFFLINE')
           AND BINARY r.paused_reason <> BINARY 'USER_DEACTIVATED'
         FOR SHARE
        """)
    String phoneReplacementHardPause(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("UPDATE nx_phone_binding SET execution_installation_id=#{deviceId} "
            + "WHERE user_id=#{userId} AND source_environment='PRODUCTION' AND run_id=''")
    int claimPhoneExecution(@Param("userId") Long userId, @Param("deviceId") String deviceId);
    /** socIds: the reported identifiers as a JSON array, null when none were reported. */
    record HardwareGroup(String platform, String model, String socIds, Integer tier, BigDecimal computeValue, long count) {
        public List<String> socIdList() {
            if (socIds == null || socIds.isBlank()) return List.of();
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(socIds,
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
            } catch (Exception unreadable) {
                return List.of();
            }
        }
    }
    record PendingHardware(String platform, String model, String socIds, String reason, long count) { }
    record ModelReport(String platform, String model, String lockPlatform, String lockModel) { }
    record RiskCheckStat(String code, long flagged, long held, long accounts) { }
    record RiskModelStat(String code, String platform, String model, long flagged, long held) { }
    record ModelLockRow(String deviceId, String platform, String model, String lockPlatform, String lockModel,
                        String calibrationStatus, String pendingReason, String activationStatus, Long updatedAt,
                        Long rowVersion, String released, String lockSocKey) { }

    record CalibrationWrite(Long userId, String deviceId, String signalJson, String derivedJson,
                            String comparisonJson, Long configRevision, String idempotencyKey, String requestHash,
                            String sourceEnvironment, String runId) {
        public CalibrationWrite(Long userId, String deviceId, String signalJson, String derivedJson,
                                String comparisonJson, Long configRevision, String idempotencyKey, String requestHash) {
            this(userId, deviceId, signalJson, derivedJson, comparisonJson, configRevision, idempotencyKey,
                    requestHash, "PRODUCTION", "");
        }
    }

    record DeferredWrite(Long userId, String deviceId, String calibrationIdempotencyKey,
                         String calibrationRequestHash, String activationIdempotencyKey,
                         String activationRequestHash, String sourceEnvironment, String runId) { }

    record CalibrationRow(Long userId, String deviceId, Long userDeviceId, String signalJson, String derivedJson,
                          String comparisonJson, String source, Boolean serverCanonical, Long configRevision,
                          Long rowVersion, String idempotencyKey, String requestHash,
                          String activationStatus, String activationIdempotencyKey, String activationRequestHash,
                          String sourceEnvironment, String runId) {
        public CalibrationRow(Long userId, String deviceId, String signalJson, String derivedJson,
                              String comparisonJson, String source, Boolean serverCanonical, Long configRevision,
                              Long rowVersion, String idempotencyKey, String requestHash) {
            this(userId, deviceId, null, signalJson, derivedJson, comparisonJson, source, serverCanonical, configRevision,
                    rowVersion, idempotencyKey, requestHash, "CALIBRATED", null, null, "PRODUCTION", "");
        }

        public CalibrationRow(Long userId, String deviceId, String signalJson, String derivedJson,
                              String comparisonJson, String source, Boolean serverCanonical, Long configRevision,
                              Long rowVersion, String idempotencyKey, String requestHash,
                              String sourceEnvironment, String runId) {
            this(userId, deviceId, null, signalJson, derivedJson, comparisonJson, source, serverCanonical, configRevision,
                    rowVersion, idempotencyKey, requestHash, "CALIBRATED", null, null, sourceEnvironment, runId);
        }
    }

    record TierRow(Integer tier, String name, Integer topsMin, Integer topsMax, BigDecimal baseRateUsdt,
                   BigDecimal baseRateNex, Long revision) { }

    record ComparisonRow(String configKey, String label, BigDecimal dailyUsdt, BigDecimal dailyNex,
                         Integer sortOrder, Long revision) { }
}
