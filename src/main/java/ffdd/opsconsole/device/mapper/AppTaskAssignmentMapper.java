package ffdd.opsconsole.device.mapper;

import static ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper.ACTIVE_CANONICAL_COMPUTE_TASK;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.device.infrastructure.UserDeviceEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AppTaskAssignmentMapper extends BaseMapper<UserDeviceEntity> {
    @Select("SELECT COUNT(*) " + TestCloudExecutorMapper.PAID_FLEET_FROM
            + " AND d.id=#{deviceId} AND d.user_id=#{userId} AND d.id<>#{legacyDeviceId}")
    int managedFleet(@Param("userId") long userId,@Param("deviceId") long deviceId,
                     @Param("cutoff") java.time.LocalDateTime cutoff,@Param("tradeinCutoff") java.time.LocalDateTime tradeinCutoff,
                     @Param("legacyDeviceId") long legacyDeviceId,@Param("legacyEnabled") boolean legacyEnabled);

    @Select("SELECT COUNT(*) FROM nx_test_cloud_binding WHERE owner_id=#{userId} AND device_id=#{deviceId}")
    int registeredFleet(@Param("userId") long userId,@Param("deviceId") long deviceId);

    String TEST_WORKER_RUNTIME = """
            SELECT r.online_status AS onlineStatus, r.active_task_no AS activeTaskNo,
                   r.client_name AS clientName, r.agent_version AS agentVersion,
                   r.heartbeat_at AS heartbeatAt, r.paused_reason AS pausedReason
              FROM nx_user_device_runtime r
              JOIN nx_user_device d ON d.id=r.user_device_id
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.instance_no=#{instanceNo}
               AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND r.is_deleted=0 LIMIT 1
            """;
    @Select(TEST_WORKER_RUNTIME)
    TestWorkerRuntimeRow testWorkerRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                          @Param("instanceNo") String instanceNo);
    @Select(TEST_WORKER_RUNTIME + " FOR UPDATE")
    TestWorkerRuntimeRow lockTestWorkerRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                               @Param("instanceNo") String instanceNo);

    @Insert("""
            INSERT IGNORE INTO nx_user_device_runtime(user_device_id,online_status,active_task_no,client_name,
              agent_version,heartbeat_at,created_at,updated_at,is_deleted)
            SELECT id,'ONLINE',#{taskNo},'UVEL TEST deterministic',#{marker},#{now},#{now},#{now},0
              FROM nx_user_device
             WHERE id=#{deviceId} AND user_id=#{userId} AND instance_no=#{instanceNo} AND is_deleted=0
               AND source_environment='PRODUCTION' AND run_id='' AND UPPER(ownership_status)='OWNED'
               AND UPPER(status) IN ('ACTIVE','ONLINE') AND activated_at IS NOT NULL AND deactivated_at IS NULL
            """)
    int insertTestWorkerRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                @Param("instanceNo") String instanceNo, @Param("taskNo") String taskNo,
                                @Param("marker") String marker, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_device_runtime r JOIN nx_user_device d ON d.id=r.user_device_id
               SET r.online_status='ONLINE',r.active_task_no=#{taskNo},r.client_name='UVEL TEST deterministic',
                   r.agent_version=#{marker},r.heartbeat_at=#{now},r.updated_at=#{now}
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.instance_no=#{instanceNo}
               AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.ownership_status)='OWNED' AND UPPER(d.status) IN ('ACTIVE','ONLINE')
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL AND r.is_deleted=0
               AND COALESCE(r.paused_reason,'')='' AND r.online_status IN ('OFFLINE','ONLINE')
               AND (COALESCE(r.active_task_no,'')='' OR r.active_task_no=#{taskNo})
               AND (r.online_status='OFFLINE' OR COALESCE(r.agent_version,'')='' OR r.agent_version=#{marker})
            """)
    int markTestWorkerOnline(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                             @Param("instanceNo") String instanceNo, @Param("taskNo") String taskNo,
                             @Param("marker") String marker, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_device_runtime r JOIN nx_user_device d ON d.id=r.user_device_id
               SET r.online_status='OFFLINE',r.updated_at=#{now}
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.instance_no=#{instanceNo}
               AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND r.is_deleted=0 AND r.online_status='ONLINE' AND r.active_task_no=#{taskNo}
               AND r.agent_version=#{marker} AND r.client_name='UVEL TEST deterministic'
               AND COALESCE(r.paused_reason,'')=''
            """)
    int closeTestWorkerRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                               @Param("instanceNo") String instanceNo, @Param("taskNo") String taskNo,
                               @Param("marker") String marker, @Param("now") LocalDateTime now);

    /** Explicit v2 release cancels only its own unconsumed TEST task; never expires a lease or settles funds. */
    @Update("""
            UPDATE nx_compute_task t
              JOIN nx_user_device d ON d.id=t.user_device_id AND d.user_id=t.user_id
              JOIN nx_user_device_runtime r ON r.user_device_id=d.id
              JOIN nx_user u ON u.id=t.user_id
               SET t.status='CANCELLED',t.proof_consumed_at=#{now},
                   t.last_error='TEST_COMPUTE_WORKER_RELEASED',t.updated_at=#{now}
             WHERE t.task_no=#{taskNo} AND t.user_id=#{userId} AND t.user_device_id=#{deviceId}
               AND t.task_config_id=#{taskConfigId} AND t.model_name='TEST_DETERMINISTIC_V1'
               AND t.client_name='UVEL TEST deterministic' AND t.source_environment='PRODUCTION'
               AND t.is_deleted=0 AND UPPER(t.status) IN ('CLAIMED','RUNNING')
               AND t.proof_consumed_at IS NULL AND t.completed_at IS NULL
               AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0
               AND d.instance_no=#{instanceNo} AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND d.is_deleted=0 AND UPPER(d.ownership_status)='OWNED'
               AND UPPER(d.status) IN ('ACTIVE','ONLINE') AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND r.is_deleted=0 AND r.active_task_no=#{taskNo} AND r.agent_version=#{marker}
               AND r.client_name='UVEL TEST deterministic' AND r.online_status IN ('ONLINE','OFFLINE')
               AND COALESCE(r.paused_reason,'')=''
               AND NOT EXISTS (SELECT 1 FROM nx_compute_receipt receipt
                                WHERE receipt.task_no=t.task_no)
               AND NOT EXISTS (SELECT 1 FROM nx_wallet_ledger ledger
                                WHERE ledger.biz_no=t.task_no)
            """)
    int cancelTestWorkerAssignment(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                   @Param("instanceNo") String instanceNo, @Param("taskNo") String taskNo,
                                   @Param("taskConfigId") String taskConfigId, @Param("marker") String marker,
                                   @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_compute_task SET task_name='UVEL TEST vector statistics v1',
              model_name='TEST_DETERMINISTIC_V1',client_name='UVEL TEST deterministic',updated_at=#{now}
             WHERE user_id=#{userId} AND user_device_id=#{deviceId} AND task_no=#{taskNo}
               AND task_config_id=#{taskConfigId} AND is_deleted=0 AND source_environment='PRODUCTION'
               AND UPPER(status) IN ('CLAIMED','RUNNING') AND proof_consumed_at IS NULL
               AND lease_expires_at>#{now} AND proof_expires_at>#{now}
            """)
    int markTestWorkerTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                           @Param("taskNo") String taskNo, @Param("taskConfigId") String taskConfigId,
                           @Param("now") LocalDateTime now);

    record TestWorkerRuntimeRow(String onlineStatus, String activeTaskNo, String clientName, String agentVersion,
                                LocalDateTime heartbeatAt, String pausedReason) { }

    // All task admission and E5 batch commands observe the deadline even between expiry sweeps.
    String TRIAL_WITHIN_TERM = """
            AND (d.source_channel != 'GIFT_CODE_TRIAL' OR EXISTS (
                SELECT 1 FROM nx_gift_code_claim gc WHERE gc.device_id=d.id AND gc.user_id=d.user_id
                AND gc.ended_at IS NULL AND gc.trial_ends_at > NOW(6)))
            """;

    String OWNED_DEVICE = """
            SELECT d.id, d.instance_no AS instanceNo, d.device_type AS deviceType,
                   d.product_tier AS productTier, d.name, d.status,
                   d.product_code AS productCode, d.purchased_at AS purchasedAt, d.activated_at AS activatedAt,
                   d.vram_total_gb AS vramTotalGb, d.dc_location AS dcLocation,
                   CASE WHEN d.source_channel='GIFT_CODE_TRIAL' THEN NULLIF(r.online_status,'UNKNOWN')
                        ELSE r.online_status END AS onlineStatus, r.paused_reason AS pausedReason,
                   COALESCE(r.ops_paused,0) AS opsPaused, d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              LEFT JOIN nx_user_device_runtime r
                ON r.user_device_id = d.id AND r.is_deleted = 0

             WHERE d.id = #{deviceId} AND d.user_id = #{userId}
               AND d.is_deleted = 0 AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.ownership_status) = 'OWNED'
            """ + TRIAL_WITHIN_TERM + """
             LIMIT 1
            """;
    @Select(OWNED_DEVICE)
    DeviceRow ownedDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId);
    @Select(OWNED_DEVICE + " FOR UPDATE")
    DeviceRow lockOwnedDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("""
            SELECT d.id, d.instance_no AS instanceNo, d.device_type AS deviceType,
                   d.product_tier AS productTier, d.name, d.status,
                   d.product_code AS productCode, d.purchased_at AS purchasedAt, d.activated_at AS activatedAt,
                   d.vram_total_gb AS vramTotalGb, d.dc_location AS dcLocation,
                   r.online_status AS onlineStatus, r.paused_reason AS pausedReason,
                   COALESCE(r.ops_paused,0) AS opsPaused, d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              LEFT JOIN nx_user_device_runtime r
                ON r.user_device_id = d.id AND r.is_deleted = 0

             WHERE d.user_id = #{userId} AND d.is_deleted = 0
               AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.ownership_status) = 'OWNED'
            """ + TRIAL_WITHIN_TERM + """
             ORDER BY d.id
            """)
    List<DeviceRow> ownedDevices(@Param("userId") Long userId);

    // Large task histories can make MySQL choose a non-covering competitor despite the status key.
    // Deploy the active-read migration first; keep these equality probes on its covering index.
    String ASSIGNMENT_CANDIDATES_SQL = """
            <script>
            SELECT d.user_id AS userId, d.id AS deviceId
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              LEFT JOIN nx_user_device_runtime r
                ON r.user_device_id = d.id AND r.is_deleted = 0

             WHERE d.is_deleted = 0
               AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
               AND UPPER(d.ownership_status) = 'OWNED'
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND d.pending_deactivate = 0
               AND UPPER(d.status) IN ('ACTIVE','ONLINE')
               AND d.vram_total_gb IS NOT NULL AND d.vram_total_gb >= 0
            """ + TRIAL_WITHIN_TERM + """

               AND COALESCE(TRIM(r.paused_reason), '') = ''
               AND (r.online_status IS NULL OR UPPER(r.online_status) = 'ONLINE'
                    OR (d.source_channel = 'GIFT_CODE_TRIAL' AND r.online_status = 'UNKNOWN' AND r.ops_paused=0))
               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                    OR (r.heartbeat_at >= DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 120 SECOND)
                        AND r.battery_level >= 20 AND r.network_reachable = 1
                        AND EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                WHERE oc.user_device_id = d.id AND oc.user_id = d.user_id
                                  AND oc.activation_status = 'ACTIVE'
                                  AND oc.source_environment = 'PRODUCTION' AND oc.run_id = ''
                                  AND oc.is_deleted = 0)))
               AND NOT EXISTS (SELECT 1 FROM nx_compute_task t FORCE INDEX (idx_task_assignment_active)
                                WHERE t.user_id = d.user_id AND t.user_device_id = d.id
                                  AND t.source_environment = 'PRODUCTION' AND t.is_deleted = 0
                                  AND t.canonical_assignment_status = 'CLAIMED'
                                  AND (t.lease_expires_at IS NULL OR t.lease_expires_at > CURRENT_TIMESTAMP))
               AND NOT EXISTS (SELECT 1 FROM nx_compute_task t FORCE INDEX (idx_task_assignment_active)
                                WHERE t.user_id = d.user_id AND t.user_device_id = d.id
                                  AND t.source_environment = 'PRODUCTION' AND t.is_deleted = 0
                                  AND t.canonical_assignment_status = 'RUNNING'
                                  AND (t.lease_expires_at IS NULL OR t.lease_expires_at > CURRENT_TIMESTAMP))
               AND NOT EXISTS (SELECT 1 FROM nx_compute_device_task_lock l
                                WHERE l.user_id = d.user_id AND l.user_device_id = d.id
                                  AND l.source_environment = 'PRODUCTION' AND l.is_deleted = 0
                                  AND l.lock_until > CURRENT_TIMESTAMP)
               AND d.id > #{afterDeviceId}
               <if test="_parameter.containsKey('excludedDeviceIds') and excludedDeviceIds != null and !excludedDeviceIds.isEmpty()">
               AND d.id NOT IN
               <foreach collection="excludedDeviceIds" item="excludedDeviceId" open="(" separator="," close=")">#{excludedDeviceId}</foreach>
               </if>
             ORDER BY d.id
             LIMIT #{limit}
            </script>
            """;
    @Select(ASSIGNMENT_CANDIDATES_SQL)
    List<AssignmentCandidate> assignmentCandidates(@Param("afterDeviceId") Long afterDeviceId,
                                                    @Param("limit") int limit);
    @Select(ASSIGNMENT_CANDIDATES_SQL)
    List<AssignmentCandidate> assignmentCandidatesExcluding(@Param("afterDeviceId") Long afterDeviceId,
            @Param("limit") int limit,@Param("excludedDeviceIds") List<Long> excludedDeviceIds);

    @Select("""
            SELECT d.id, d.instance_no AS instanceNo, d.device_type AS deviceType,
                   d.product_tier AS productTier, d.name, d.status,
                   d.product_code AS productCode, d.purchased_at AS purchasedAt, d.activated_at AS activatedAt,
                   d.vram_total_gb AS vramTotalGb, d.dc_location AS dcLocation,
                   NULL AS onlineStatus, NULL AS pausedReason, 0 AS opsPaused, d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=1
             WHERE d.user_id=#{userId} AND d.source_environment='SANDBOX' AND d.run_id=#{runId}
               AND d.is_deleted=0 AND UPPER(d.ownership_status)='OWNED'
             ORDER BY d.id
            """)
    List<DeviceRow> sandboxOwnedDevices(@Param("userId") Long userId, @Param("runId") String runId);

    @Select("""
            SELECT d.id, d.instance_no AS instanceNo, d.device_type AS deviceType,
                   d.product_tier AS productTier, d.name, d.status,
                   d.product_code AS productCode, d.purchased_at AS purchasedAt, d.activated_at AS activatedAt,
                   d.vram_total_gb AS vramTotalGb, d.dc_location AS dcLocation,
                   r.online_status AS onlineStatus, r.paused_reason AS pausedReason,
                   COALESCE(r.ops_paused,0) AS opsPaused, d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 1
              LEFT JOIN nx_user_device_runtime r
                ON r.user_device_id = d.id AND r.is_deleted = 0

             WHERE d.user_id = #{userId} AND d.is_deleted = 0
               AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
               AND UPPER(d.ownership_status) = 'OWNED'
             ORDER BY d.id
            """)
    List<DeviceRow> developmentOwnedDevices(@Param("userId") Long userId);

    @Select("""
            SELECT task_id AS taskId, name, task_class AS taskClass, model_name AS modelName,
                   min_reward AS minReward, max_reward AS maxReward,
                   CASE WHEN UPPER(min_vram) REGEXP '^(0|[1-9][0-9]{0,3})(GB)?$'
                        THEN CAST(min_vram AS UNSIGNED) ELSE NULL END AS minVram,
                   status, kill_init AS killInit
              FROM nx_admin_device_task
             WHERE is_deleted = 0 AND LOWER(TRIM(status)) = 'active'
               AND LOWER(TRIM(COALESCE(kill_init, ''))) NOT IN ('kill','killed','已 kill','已kill')
               AND NOT EXISTS (SELECT 1 FROM nx_sim_task_type_version simulated
                               WHERE simulated.task_type_id=nx_admin_device_task.task_id COLLATE utf8mb4_unicode_ci)
             ORDER BY updated_at DESC, id DESC
             FOR UPDATE
            """)
    List<TaskConfigRow> eligibleTasks(@Param("vramTotalGb") Integer vramTotalGb);

    @Select("""
            SELECT config_key AS configKey, config_value AS configValue
              FROM nx_compute_e3_config
             WHERE config_key IN ('taskLockS1','taskLockPro','taskLockRack') AND is_deleted = 0
            """)
    List<ConfigRow> taskLockConfig();

    @Select("""
            SELECT config_key AS configKey, config_value AS configValue
              FROM nx_compute_e3_config
             WHERE config_key IN (
                   'capacityBand1DeltaPct','capacityBand2DeltaPct','capacityBand3DeltaPct',
                   'stageEarlyEnd','stageMidEnd','cycleMonths','capacityFloorPct','capacitySubsidyDays',
                   'taskLockS1','taskLockPro','taskLockRack',
                   'capacityApplyToPhone','capacityApplyToCloudShare','capacityApplyToPcGpu',
                   'capacityApplyToS1','capacityApplyToPro','capacityApplyToProV2',
                   'capacityApplyToRackP1','capacityApplyToRackP2')
               AND is_deleted = 0
            """)
    List<ConfigRow> e3CapacityConfig();

    @Select("""
            SELECT lock_until AS lockUntil, last_task_no AS lastTaskNo
             FROM nx_compute_device_task_lock
             WHERE user_device_id = #{deviceId} AND user_id = #{userId}
               AND source_environment = 'PRODUCTION' AND source_environment = #{sourceEnvironment} AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
             LIMIT 1 FOR UPDATE
            """)
    DeviceLockRow lockDeviceTaskLock(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                     @Param("sourceEnvironment") String sourceEnvironment);

    @Select("""
            SELECT lock_until AS lockUntil, last_task_no AS lastTaskNo
             FROM nx_compute_device_task_lock
             WHERE user_device_id = #{deviceId} AND user_id = #{userId}
               AND source_environment = 'PRODUCTION' AND source_environment = #{sourceEnvironment} AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
             LIMIT 1
            """)
    DeviceLockRow deviceTaskLock(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                 @Param("sourceEnvironment") String sourceEnvironment);

    @Select("""
            SELECT t.task_no AS taskNo, t.user_device_id AS deviceId, t.task_config_id AS taskId,
                   t.task_name AS taskName, t.task_type AS taskClass, t.model_name AS modelName,
                   t.client_name AS clientName, t.status, t.reward_usdt AS rewardUsdt,
                   t.required_seconds AS requiredSeconds, t.task_lock_minutes AS taskLockMinutes,
                   t.started_at AS startedAt, t.lease_expires_at AS leaseExpiresAt,
                   t.completed_at AS completedAt, r.receipt_no AS receiptNo,
                   t.completion_nonce AS completionNonce, t.proof_expires_at AS proofExpiresAt,
                   t.paused_at AS pausedAt, t.paused_seconds AS pausedSeconds
              FROM nx_compute_task t
              JOIN nx_user u ON u.id = t.user_id AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              LEFT JOIN nx_compute_receipt r ON r.task_no = t.task_no
                AND r.source_environment = t.source_environment AND r.is_deleted = 0
             WHERE t.user_id = #{userId} AND t.user_device_id = #{deviceId}
               AND t.source_environment = 'PRODUCTION' AND t.source_environment = #{sourceEnvironment}
               AND t.is_deleted = 0 AND UPPER(t.status) IN ('CLAIMED','RUNNING')
             ORDER BY t.created_at DESC LIMIT 1 FOR UPDATE
            """)
    AssignmentRow lockActiveAssignment(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                       @Param("sourceEnvironment") String sourceEnvironment);

    /**
     * Reads only the caller's already-authorized device set. Each completed branch walks its
     * device's descending task index until ten records have been found; it must not materialize
     * the user's entire task history merely to produce the App's ten-row preview.
     */
    default List<AssignmentRow> assignmentsForDevices(Long userId, String sourceEnvironment, List<Long> deviceIds) {
        return readAssignmentsForDevices(userId, sourceEnvironment, deviceIds, false);
    }

    @Select("""
            <script>
            SELECT t.task_no AS taskNo, t.user_device_id AS deviceId, t.task_config_id AS taskId,
                   t.task_name AS taskName, t.task_type AS taskClass, t.model_name AS modelName,
                   t.client_name AS clientName, t.status, t.reward_usdt AS rewardUsdt,
                   t.required_seconds AS requiredSeconds, t.task_lock_minutes AS taskLockMinutes,
                   t.started_at AS startedAt, t.lease_expires_at AS leaseExpiresAt,
                   t.completed_at AS completedAt, r.receipt_no AS receiptNo,
                   t.completion_nonce AS completionNonce, t.proof_expires_at AS proofExpiresAt,
                   t.paused_at AS pausedAt, t.paused_seconds AS pausedSeconds
              FROM (
                <foreach collection='deviceIds' item='deviceId' separator=' UNION ALL '>
                  (
                    SELECT t.id, t.created_at
                      FROM nx_visible_compute_task t
                      JOIN nx_user u ON u.id = t.user_id
                        AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
                     WHERE t.user_id = #{userId} AND t.user_device_id = #{deviceId}
                       AND t.source_environment = 'PRODUCTION'
                       AND t.source_environment = #{sourceEnvironment}
                       AND t.is_deleted = 0 AND t.status IN ('CLAIMED','RUNNING')
                    UNION ALL
                    (
                      SELECT t.id, t.created_at
                        FROM nx_visible_compute_task t
                        JOIN nx_user u ON u.id = t.user_id
                          AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
                       WHERE t.user_id = #{userId} AND t.user_device_id = #{deviceId}
                         AND t.source_environment = 'PRODUCTION'
                         AND t.source_environment = #{sourceEnvironment}
                         AND t.is_deleted = 0 AND t.status = 'COMPLETED'
                       ORDER BY t.created_at DESC, t.id DESC
                       LIMIT 10
                    )
                  )
                </foreach>
              ) picked
              JOIN nx_compute_task t ON t.id = picked.id
              <if test='omitCompletedSimulated'>
                AND NOT (t.status = 'COMPLETED' AND BINARY t.task_no LIKE BINARY 'SIM-%')
              </if>
              LEFT JOIN nx_visible_compute_receipt r ON r.task_no = t.task_no
                AND r.source_environment = t.source_environment AND r.is_deleted = 0
             ORDER BY t.created_at DESC, t.id DESC
            </script>
            """)
    List<AssignmentRow> readAssignmentsForDevices(@Param("userId") Long userId,
                                                 @Param("sourceEnvironment") String sourceEnvironment,
                                                 @Param("deviceIds") List<Long> deviceIds,
                                                 @Param("omitCompletedSimulated") boolean omitCompletedSimulated);

    @Select("""
            WITH ranked_tasks AS (
                SELECT t.*,
                       ROW_NUMBER() OVER (
                           PARTITION BY t.user_device_id,
                               CASE WHEN UPPER(t.status) IN ('CLAIMED','RUNNING')
                                    THEN 'ACTIVE' ELSE 'COMPLETED' END
                           ORDER BY t.created_at DESC, t.id DESC
                       ) AS device_rank
                  FROM nx_visible_compute_task t
                  JOIN nx_user u ON u.id = t.user_id
                    AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 1
                 WHERE t.user_id = #{userId}
                   AND t.source_environment = 'PRODUCTION'
                   AND t.source_environment = #{sourceEnvironment}
                   AND t.is_deleted = 0
                   AND UPPER(t.status) IN ('CLAIMED','RUNNING','COMPLETED')
            )
            SELECT t.task_no AS taskNo, t.user_device_id AS deviceId, t.task_config_id AS taskId,
                   t.task_name AS taskName, t.task_type AS taskClass, t.model_name AS modelName,
                   t.client_name AS clientName, t.status, t.reward_usdt AS rewardUsdt,
                   t.required_seconds AS requiredSeconds, t.task_lock_minutes AS taskLockMinutes,
                   t.started_at AS startedAt, t.lease_expires_at AS leaseExpiresAt,
                   t.completed_at AS completedAt, r.receipt_no AS receiptNo,
                   t.completion_nonce AS completionNonce, t.proof_expires_at AS proofExpiresAt,
                   t.paused_at AS pausedAt, t.paused_seconds AS pausedSeconds
              FROM ranked_tasks t
              LEFT JOIN nx_visible_compute_receipt r ON r.task_no = t.task_no
                AND r.source_environment = t.source_environment AND r.is_deleted = 0
             WHERE UPPER(t.status) IN ('CLAIMED','RUNNING')
                OR (UPPER(t.status) = 'COMPLETED' AND t.device_rank <= 10)
             ORDER BY t.created_at DESC, t.id DESC
            """)
    List<AssignmentRow> developmentAssignments(@Param("userId") Long userId,
                                               @Param("sourceEnvironment") String sourceEnvironment);

    @Select("""
             SELECT r.id AS receiptId, r.receipt_no AS receiptNo, r.task_no AS taskNo,
                   d.id AS deviceId, d.instance_no AS deviceInstanceNo, d.name AS deviceName,
                   d.device_type AS deviceType, d.gpu_model AS deviceGpu,
                   d.vram_total_gb AS vramTotalGb,
                   t.task_config_id AS taskId, t.task_name AS taskName, t.task_type AS taskClass,
                   t.model_name AS modelName, r.client_name AS clientName,
                   r.reward_usdt AS rewardUsdt, r.reward_nex AS rewardNex,
                   r.earning_status AS earningStatus, r.proof_hash AS proofHash,
                   t.started_at AS startedAt, r.completed_at AS completedAt,
                   GREATEST(TIMESTAMPDIFF(SECOND, t.started_at, r.completed_at), 0) AS durationSec
               FROM nx_visible_compute_receipt r
               JOIN nx_visible_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.is_deleted = 0
                AND t.source_environment = 'PRODUCTION'
                AND t.user_device_id = r.user_device_id
                AND UPPER(t.status) = 'COMPLETED' AND t.completed_at IS NOT NULL
                AND t.completed_at = r.completed_at AND t.task_type = r.task_type
               JOIN nx_user_device d ON d.id = r.user_device_id
                AND d.user_id = r.user_id AND d.is_deleted = 0
                AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
               JOIN nx_user u ON u.id = r.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
             WHERE r.user_id = #{userId} AND r.receipt_no = #{receiptNo}
                AND r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
                AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
                AND r.reward_usdt IS NOT NULL AND r.reward_usdt >= 0
                AND r.reward_nex IS NOT NULL AND r.reward_nex >= 0
             LIMIT 1
            """)
    ReceiptRow receipt(@Param("userId") Long userId, @Param("receiptNo") String receiptNo);

    // A notification can outlive receipt visibility, so read its task class from the source rows.
    String EARNING_TASK_CLASS_BY_RECEIPT = """
            SELECT CASE WHEN t.task_no LIKE 'SIM-%' THEN s.task_class ELSE t.task_type END
              FROM nx_compute_receipt r
              JOIN nx_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.user_device_id = r.user_device_id
                AND t.source_environment = r.source_environment AND t.is_deleted = 0
              LEFT JOIN nx_simulated_task s ON s.task_no = t.task_no COLLATE utf8mb4_unicode_ci
                AND s.user_id = r.user_id AND s.receipt_no = r.receipt_no COLLATE utf8mb4_unicode_ci
             WHERE r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
            """;

    @Select("""
            <script>
            SELECT r.receipt_no receiptNo,
                   (SELECT MAX(a.posted_at_utc) FROM nx_compute_v2_allocation a
                     WHERE a.receipt_no=r.receipt_no AND a.task_no=r.task_no AND a.user_id=r.user_id
                       AND a.user_device_id=r.user_device_id AND a.amount_micros &gt; 0) v2PostedUtc,
                   (SELECT MAX(e.wallet_posted_at) FROM nx_earning_event e
                     WHERE e.receipt_no=r.receipt_no AND e.user_id=r.user_id AND e.user_device_id=r.user_device_id
                       AND e.status='POSTED' AND e.amount &gt; 0 AND e.is_deleted=0) walletPostedAt
              FROM nx_compute_receipt r
             WHERE r.user_id=#{userId} AND r.is_deleted=0 AND r.receipt_no IN
               <foreach item="no" collection="receiptNos" open="(" separator="," close=")">#{no}</foreach>
            </script>
            """)
    List<ReceiptPosting> receiptPostings(@Param("userId") Long userId, @Param("receiptNos") List<String> receiptNos);

    record ReceiptPosting(String receiptNo, LocalDateTime v2PostedUtc, LocalDateTime walletPostedAt) {}

    @Select("""
             SELECT r.id AS receiptId, r.receipt_no AS receiptNo, r.task_no AS taskNo,
                   d.id AS deviceId, d.instance_no AS deviceInstanceNo, d.name AS deviceName,
                   d.device_type AS deviceType, d.gpu_model AS deviceGpu,
                   d.vram_total_gb AS vramTotalGb,
                   t.task_config_id AS taskId, t.task_name AS taskName, t.task_type AS taskClass,
                   t.model_name AS modelName, r.client_name AS clientName,
                   r.reward_usdt AS rewardUsdt, r.reward_nex AS rewardNex,
                   r.earning_status AS earningStatus, r.proof_hash AS proofHash,
                   t.started_at AS startedAt, r.completed_at AS completedAt,
                   GREATEST(TIMESTAMPDIFF(SECOND, t.started_at, r.completed_at), 0) AS durationSec
              FROM nx_visible_compute_receipt r
              JOIN nx_visible_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.is_deleted = 0
                AND t.source_environment = 'PRODUCTION'
                AND t.user_device_id = r.user_device_id
                AND UPPER(t.status) = 'COMPLETED' AND t.completed_at IS NOT NULL
                AND t.completed_at = r.completed_at AND t.task_type = r.task_type
              JOIN nx_user_device d ON d.id = r.user_device_id
                AND d.user_id = r.user_id AND d.is_deleted = 0
                AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
              JOIN nx_user u ON u.id = r.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 1
             WHERE r.user_id = #{userId} AND r.receipt_no = #{receiptNo}
                AND r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
                AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
                AND r.reward_usdt IS NOT NULL AND r.reward_usdt >= 0
                AND r.reward_nex IS NOT NULL AND r.reward_nex >= 0
             LIMIT 1
            """)
    ReceiptRow developmentReceipt(@Param("userId") Long userId, @Param("receiptNo") String receiptNo);

    @Select("""
             SELECT r.id AS receiptId, r.receipt_no AS receiptNo, r.task_no AS taskNo,
                   d.id AS deviceId, d.instance_no AS deviceInstanceNo, d.name AS deviceName,
                   d.device_type AS deviceType, d.gpu_model AS deviceGpu,
                   d.vram_total_gb AS vramTotalGb,
                   t.task_config_id AS taskId, t.task_name AS taskName, t.task_type AS taskClass,
                   t.model_name AS modelName, r.client_name AS clientName,
                   r.reward_usdt AS rewardUsdt, r.reward_nex AS rewardNex,
                   r.earning_status AS earningStatus, r.proof_hash AS proofHash,
                   t.started_at AS startedAt, r.completed_at AS completedAt,
                   GREATEST(TIMESTAMPDIFF(SECOND, t.started_at, r.completed_at), 0) AS durationSec
              FROM nx_compute_receipt r FORCE INDEX (idx_receipt_user_time)
               STRAIGHT_JOIN nx_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.is_deleted = 0
                AND t.source_environment = 'PRODUCTION'
                AND t.user_device_id = r.user_device_id
                AND UPPER(t.status) = 'COMPLETED' AND t.completed_at IS NOT NULL
                AND t.completed_at = r.completed_at AND t.task_type = r.task_type
               STRAIGHT_JOIN nx_user_device d ON d.id = r.user_device_id
                AND d.user_id = r.user_id AND d.is_deleted = 0
                AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
               STRAIGHT_JOIN nx_user u ON u.id = r.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              WHERE r.user_id = #{userId}
                AND NOT EXISTS (SELECT 1 FROM nx_compute_retired_task a WHERE a.receipt_id=r.id)
                AND r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
                AND r.id <= #{highWaterReceiptId}
               AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
               AND r.reward_usdt IS NOT NULL AND r.reward_usdt >= 0
               AND r.reward_nex IS NOT NULL AND r.reward_nex >= 0
             ORDER BY r.completed_at DESC, r.id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<ReceiptRow> receiptsAtOrBefore(@Param("userId") Long userId,
                                        @Param("highWaterReceiptId") long highWaterReceiptId,
                                        @Param("offset") int offset, @Param("limit") int limit);

    /**
     * The high-water mark intentionally includes retained soft-deleted receipts. It is used only to reject a
     * forged future boundary; the page query below still enforces all current visibility predicates.
     */
    @Select("SELECT COALESCE(MAX(id), 0) FROM nx_compute_receipt "
            + "WHERE user_id = #{userId} AND source_environment = 'PRODUCTION'")
    long maxIssuedReceiptId(@Param("userId") Long userId);

    @Select("""
            SELECT r.id AS receiptId, r.receipt_no AS receiptNo, r.task_no AS taskNo,
                   d.id AS deviceId, d.instance_no AS deviceInstanceNo, d.name AS deviceName,
                   d.device_type AS deviceType, d.gpu_model AS deviceGpu,
                   d.vram_total_gb AS vramTotalGb,
                   t.task_config_id AS taskId, t.task_name AS taskName, t.task_type AS taskClass,
                   t.model_name AS modelName, r.client_name AS clientName,
                   r.reward_usdt AS rewardUsdt, r.reward_nex AS rewardNex,
                   r.earning_status AS earningStatus, r.proof_hash AS proofHash,
                   t.started_at AS startedAt, r.completed_at AS completedAt,
                   GREATEST(TIMESTAMPDIFF(SECOND, t.started_at, r.completed_at), 0) AS durationSec
              FROM nx_compute_receipt r FORCE INDEX (idx_receipt_user_time)
              STRAIGHT_JOIN nx_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.is_deleted = 0
                AND t.source_environment = 'PRODUCTION'
                AND t.user_device_id = r.user_device_id
                AND UPPER(t.status) = 'COMPLETED' AND t.completed_at IS NOT NULL
                AND t.completed_at = r.completed_at AND t.task_type = r.task_type
              STRAIGHT_JOIN nx_user_device d ON d.id = r.user_device_id
                AND d.user_id = r.user_id AND d.is_deleted = 0
                AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
              STRAIGHT_JOIN nx_user u ON u.id = r.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
             WHERE r.user_id = #{userId}
                AND NOT EXISTS (SELECT 1 FROM nx_compute_retired_task a WHERE a.receipt_id=r.id)
               AND r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
               AND r.id <= #{highWaterReceiptId}
               AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
               AND r.reward_usdt IS NOT NULL AND r.reward_usdt >= 0
               AND r.reward_nex IS NOT NULL AND r.reward_nex >= 0
               AND (r.completed_at < #{beforeCompletedAt}
                    OR (r.completed_at = #{beforeCompletedAt} AND r.id < #{beforeReceiptId}))
             ORDER BY r.completed_at DESC, r.id DESC
             LIMIT #{limit}
            """)
    List<ReceiptRow> receiptsBefore(@Param("userId") Long userId,
                                    @Param("highWaterReceiptId") long highWaterReceiptId,
                                    @Param("beforeCompletedAt") LocalDateTime beforeCompletedAt,
                                    @Param("beforeReceiptId") long beforeReceiptId,
                                    @Param("limit") int limit);

    @Select("""
             SELECT r.id AS receiptId, r.receipt_no AS receiptNo, r.task_no AS taskNo,
                   d.id AS deviceId, d.instance_no AS deviceInstanceNo, d.name AS deviceName,
                   d.device_type AS deviceType, d.gpu_model AS deviceGpu,
                   d.vram_total_gb AS vramTotalGb,
                   t.task_config_id AS taskId, t.task_name AS taskName, t.task_type AS taskClass,
                   t.model_name AS modelName, r.client_name AS clientName,
                   r.reward_usdt AS rewardUsdt, r.reward_nex AS rewardNex,
                   r.earning_status AS earningStatus, r.proof_hash AS proofHash,
                   t.started_at AS startedAt, r.completed_at AS completedAt,
                   GREATEST(TIMESTAMPDIFF(SECOND, t.started_at, r.completed_at), 0) AS durationSec
              FROM nx_visible_compute_receipt r
              JOIN nx_visible_compute_task t ON t.task_no = r.task_no
                AND t.user_id = r.user_id AND t.is_deleted = 0
                AND t.source_environment = 'PRODUCTION'
                AND t.user_device_id = r.user_device_id
                AND UPPER(t.status) = 'COMPLETED' AND t.completed_at IS NOT NULL
                AND t.completed_at = r.completed_at AND t.task_type = r.task_type
              JOIN nx_user_device d ON d.id = r.user_device_id
                AND d.user_id = r.user_id AND d.is_deleted = 0
                AND d.source_environment = 'PRODUCTION' AND COALESCE(d.run_id, '') = ''
              JOIN nx_user u ON u.id = r.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 1
             WHERE r.user_id = #{userId}
               AND r.source_environment = 'PRODUCTION' AND r.is_deleted = 0
               AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
               AND r.reward_usdt IS NOT NULL AND r.reward_usdt >= 0
               AND r.reward_nex IS NOT NULL AND r.reward_nex >= 0
             ORDER BY r.completed_at DESC, r.id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<ReceiptRow> developmentReceipts(@Param("userId") Long userId, @Param("offset") int offset,
                                         @Param("limit") int limit);

    @Select("""
            SELECT lock_until AS lockUntil, last_task_no AS lastTaskNo
              FROM nx_compute_device_task_lock
             WHERE user_device_id = #{deviceId} AND user_id = #{userId}
               AND source_environment = 'PRODUCTION' AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 1)
             LIMIT 1
            """)
    DeviceLockRow developmentDeviceTaskLock(
            @Param("userId") Long userId,
            @Param("deviceId") Long deviceId);

    String ASSIGNMENT = """
            SELECT t.task_no AS taskNo, t.user_device_id AS deviceId, t.task_config_id AS taskId,
                   t.task_name AS taskName, t.task_type AS taskClass, t.model_name AS modelName,
                   t.client_name AS clientName, t.status, t.reward_usdt AS rewardUsdt,
                   t.required_seconds AS requiredSeconds, t.task_lock_minutes AS taskLockMinutes,
                   t.started_at AS startedAt, t.lease_expires_at AS leaseExpiresAt,
                   t.completed_at AS completedAt, r.receipt_no AS receiptNo,
                   t.completion_nonce AS completionNonce, t.proof_expires_at AS proofExpiresAt,
                   t.paused_at AS pausedAt, t.paused_seconds AS pausedSeconds
              FROM nx_compute_task t
              JOIN nx_user u ON u.id = t.user_id AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
              LEFT JOIN nx_compute_receipt r ON r.task_no = t.task_no
                AND r.source_environment = t.source_environment AND r.is_deleted = 0
             WHERE t.task_no = #{taskNo} AND t.user_id = #{userId}
               AND t.source_environment = 'PRODUCTION' AND t.source_environment = #{sourceEnvironment}
               AND t.is_deleted = 0
             LIMIT 1
            """;
    @Select(ASSIGNMENT)
    AssignmentRow assignment(@Param("userId") Long userId, @Param("taskNo") String taskNo,
                             @Param("sourceEnvironment") String sourceEnvironment);
    @Select(ASSIGNMENT + " FOR UPDATE")
    AssignmentRow lockAssignment(@Param("userId") Long userId, @Param("taskNo") String taskNo,
                                 @Param("sourceEnvironment") String sourceEnvironment);

    @Select("""
            SELECT id FROM nx_user
             WHERE id = #{userId} AND status = 'ACTIVE' AND is_deleted = 0 AND sandbox = 0
             LIMIT 1 FOR UPDATE
            """)
    Long lockProductionUser(@Param("userId") Long userId);

    // Routing hint only; revalidate the task after locking its device.
    @Select("""
            SELECT user_device_id FROM nx_compute_task
             WHERE user_id = #{userId} AND task_no = #{taskNo} AND is_deleted = 0
               AND source_environment = 'PRODUCTION' AND source_environment = #{sourceEnvironment}
             LIMIT 1
            """)
    Long assignmentDeviceId(@Param("userId") Long userId, @Param("taskNo") String taskNo,
                            @Param("sourceEnvironment") String sourceEnvironment);

    @Select("SELECT sandbox FROM nx_user WHERE id = #{userId} AND status = 'ACTIVE' AND is_deleted = 0 LIMIT 1")
    UserScope userScope(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_compute_task(
              task_no, user_id, user_device_id, task_type, task_config_id, task_name, model_name,
              reward_usdt, required_seconds, task_lock_minutes, completion_nonce, proof_expires_at,
              source_environment, client_name, status,
              started_at, worker_ack_at, lease_expires_at, attempt_count, max_attempts,
              created_at, updated_at, is_deleted)
            SELECT #{taskNo}, #{userId}, #{deviceId}, #{task.taskClass}, #{task.taskId}, #{task.name},
              #{task.modelName}, #{rewardUsdt}, #{requiredSeconds}, #{taskLockMinutes}, #{completionNonce},
              #{proofExpiresAt}, 'PRODUCTION', 'UVEL App',
              'RUNNING', #{now}, #{now}, #{leaseExpiresAt}, 1, 3, #{now}, #{now}, 0
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d
                            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
                               AND d.source_environment='PRODUCTION' AND d.run_id=''
                               AND UPPER(d.ownership_status) = 'OWNED' AND d.activated_at IS NOT NULL
                               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                               AND d.deactivated_at IS NULL AND d.pending_deactivate = 0
            """ + TRIAL_WITHIN_TERM + """
                               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                                    OR EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                                WHERE oc.user_device_id=d.id AND oc.user_id=#{userId}
                                                  AND oc.activation_status='ACTIVE'
                                                  AND oc.source_environment='PRODUCTION' AND oc.run_id=''
                                                  AND oc.is_deleted=0)))
            """)
    int insertAssignment(@Param("taskNo") String taskNo, @Param("userId") Long userId,
                         @Param("deviceId") Long deviceId, @Param("task") TaskConfigRow task,
                         @Param("rewardUsdt") BigDecimal rewardUsdt,
                         @Param("requiredSeconds") Integer requiredSeconds,
                         @Param("taskLockMinutes") Integer taskLockMinutes,
                         @Param("completionNonce") String completionNonce,
                         @Param("proofExpiresAt") LocalDateTime proofExpiresAt,
                         @Param("sourceEnvironment") String sourceEnvironment,
                         @Param("now") LocalDateTime now,
                         @Param("leaseExpiresAt") LocalDateTime leaseExpiresAt);

    @Insert("""
            INSERT INTO nx_user_device_runtime(user_device_id, online_status, active_task_no, client_name,
              heartbeat_at, created_at, updated_at, is_deleted)
            SELECT d.id, 'ONLINE', #{taskNo}, 'UVEL App', #{now}, #{now}, #{now}, 0
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id AND u.status = 'ACTIVE'
                AND u.is_deleted = 0 AND u.sandbox = 0
             WHERE d.id = #{deviceId} AND d.user_id = #{userId} AND d.is_deleted = 0
               AND d.source_environment='PRODUCTION' AND d.run_id=''
            ON DUPLICATE KEY UPDATE active_task_no = VALUES(active_task_no), client_name = VALUES(client_name),
              updated_at = VALUES(updated_at), is_deleted = 0
            """)
    int bindRuntimeTask(@Param("deviceId") Long deviceId, @Param("taskNo") String taskNo,
                        @Param("userId") Long userId,
                        @Param("now") LocalDateTime now);

    @Select("""
            SELECT r.battery_level AS batteryLevel, r.network_reachable AS networkReachable,
                   r.heartbeat_at AS heartbeatAt
              FROM nx_user_device_runtime r
              JOIN nx_user_device d ON d.id = r.user_device_id AND d.user_id = #{userId}
                AND d.source_environment = 'PRODUCTION' AND d.run_id = '' AND d.is_deleted = 0
             WHERE r.user_device_id = #{deviceId} AND r.is_deleted = 0
             LIMIT 1
            """)
    PhoneRuntimeRow phoneRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("""
            SELECT d.id
              FROM nx_onboarding_calibration oc
              JOIN nx_user_device d ON d.id = oc.user_device_id AND d.user_id = oc.user_id
             WHERE oc.user_id = #{userId} AND oc.device_id = #{calibrationDeviceId}
               AND oc.activation_status = 'ACTIVE' AND oc.source_environment = 'PRODUCTION'
               AND oc.run_id = '' AND oc.is_deleted = 0
               AND oc.source = 'server' AND oc.server_canonical = 1
               AND d.source_channel = 'ONBOARDING' AND d.source_environment = 'PRODUCTION'
               AND d.run_id = '' AND d.is_deleted = 0
               AND UPPER(d.device_type) IN ('MOBILE','PHONE')
               AND UPPER(d.ownership_status) = 'OWNED'
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND d.pending_deactivate = 0 AND UPPER(d.status) IN ('ACTIVE','ONLINE')
             LIMIT 1 FOR UPDATE
            """)
    Long activePhoneDeviceId(@Param("userId") Long userId,
                             @Param("calibrationDeviceId") String calibrationDeviceId);

    @Insert("""
            INSERT INTO nx_user_device_runtime(user_device_id, online_status, battery_level, is_charging,
              network_reachable, paused_reason, heartbeat_at, created_at, updated_at, is_deleted)
            SELECT d.id, #{onlineStatus}, COALESCE(#{batteryLevel}, 0), COALESCE(#{isCharging}, 0), #{networkReachable},
              #{pausedReason}, #{now}, #{now}, #{now}, 0
              FROM nx_user_device d JOIN nx_user u ON u.id = d.user_id
                AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
             WHERE d.id = #{deviceId} AND d.user_id = #{userId} AND d.is_deleted = 0
               AND d.source_environment = 'PRODUCTION' AND d.run_id = ''
               AND UPPER(d.device_type) IN ('MOBILE','PHONE')
            ON DUPLICATE KEY UPDATE online_status = VALUES(online_status),
              battery_level = COALESCE(#{batteryLevel}, battery_level, 0),
              is_charging = COALESCE(#{isCharging}, is_charging, 0),
              network_reachable = VALUES(network_reachable),
              paused_reason = CASE WHEN paused_reason IS NOT NULL
                                    AND paused_reason NOT IN ('PHONE_LOW_BATTERY','PHONE_OFFLINE')
                                   THEN paused_reason ELSE VALUES(paused_reason) END,
              heartbeat_at = VALUES(heartbeat_at), updated_at = VALUES(updated_at), is_deleted = 0
            """)
    int upsertPhoneRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                           @Param("batteryLevel") Integer batteryLevel,
                           @Param("isCharging") Boolean isCharging,
                           @Param("networkReachable") Boolean networkReachable,
                           @Param("onlineStatus") String onlineStatus,
                           @Param("pausedReason") String pausedReason,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_compute_task SET paused_at = #{pausedAt}, paused_seconds = #{pausedSeconds},
                   updated_at = #{now}
             WHERE task_no = #{taskNo} AND user_id = #{userId} AND user_device_id = #{deviceId}
               AND source_environment = 'PRODUCTION' AND is_deleted = 0
               AND status IN ('CLAIMED','RUNNING')
            """)
    int updatePhoneTaskPause(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                             @Param("taskNo") String taskNo,
                             @Param("pausedAt") LocalDateTime pausedAt,
                             @Param("pausedSeconds") Long pausedSeconds,
                             @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_compute_task SET status = 'COMPLETED', completed_at = #{now},
                   proof_consumed_at = #{now}, updated_at = #{now}
             WHERE task_no = #{taskNo} AND user_id = #{userId}
               AND source_environment = #{sourceEnvironment} AND source_environment = 'PRODUCTION'
               AND UPPER(status) IN ('CLAIMED','RUNNING')
               AND completion_nonce = #{proofNonce} AND proof_consumed_at IS NULL AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
               AND EXISTS (SELECT 1 FROM nx_user_device d WHERE d.id=nx_compute_task.user_device_id
                           AND d.user_id=#{userId}
            """ + TRIAL_WITHIN_TERM + ")")
    int completeAssignment(@Param("userId") Long userId, @Param("taskNo") String taskNo,
                           @Param("proofNonce") String proofNonce,
                           @Param("sourceEnvironment") String sourceEnvironment,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_compute_task
               SET status = 'EXPIRED', last_error = 'LEASE_EXPIRED', updated_at = #{now}
             WHERE task_no = #{taskNo} AND user_id = #{userId} AND task_no NOT LIKE 'CV2-%'
               AND source_environment = #{sourceEnvironment} AND source_environment = 'PRODUCTION'
               AND UPPER(status) IN ('CLAIMED','RUNNING') AND lease_expires_at <= #{now}
               AND proof_consumed_at IS NULL AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
            """)
    int expireAssignment(@Param("userId") Long userId, @Param("taskNo") String taskNo,
                          @Param("sourceEnvironment") String sourceEnvironment,
                          @Param("now") LocalDateTime now);

    String NO_ASSIGNMENT_SETTLEMENT_EVIDENCE = """
            AND t.completed_at IS NULL
            AND NOT EXISTS (SELECT 1 FROM nx_compute_receipt r
                WHERE r.task_no=t.task_no OR (r.user_id=t.user_id AND (r.user_device_id IS NULL OR r.user_device_id=t.user_device_id)
                    AND r.receipt_no=CONCAT('CTR-',RIGHT(t.task_no,32))))
            AND NOT EXISTS (SELECT 1 FROM nx_wallet_ledger l WHERE l.user_id=t.user_id AND l.biz_type='COMPUTE_TASK_REWARD'
                AND (l.biz_no=t.task_no OR l.biz_no=CONCAT('CTR-',RIGHT(t.task_no,32))))
            AND NOT EXISTS (SELECT 1 FROM nx_earning_event e WHERE e.user_id=t.user_id
                AND (e.user_device_id IS NULL OR e.user_device_id=t.user_device_id)
                AND (e.event_no=CONCAT('EARN-',t.task_no) OR e.receipt_no=CONCAT('CTR-',RIGHT(t.task_no,32))))
            """;

    String STANDARD_APP_EXPIRY = """
            t.is_deleted=0 AND t.status IN ('CLAIMED','RUNNING') AND t.source_environment='PRODUCTION'
            AND t.task_no LIKE 'CTA-%' AND t.lease_expires_at<=#{now} AND t.proof_consumed_at IS NULL
            AND REGEXP_LIKE(t.task_no,'^CTA-[A-Za-z0-9._:-]{1,92}\\\\z','c')
            """ + NO_ASSIGNMENT_SETTLEMENT_EVIDENCE;

    // Older task numbers can complete with a valid proof. A missing lease alone is insufficient.
    String LEGACY_APP_EXPIRY = ACTIVE_CANONICAL_COMPUTE_TASK + """
            AND t.task_no NOT LIKE 'CV2-%' AND t.task_no NOT LIKE 'SIM-%' AND t.task_no NOT LIKE 'DEV-TASK-%'
            AND (t.proof_consumed_at IS NOT NULL
                 OR NULLIF(TRIM(t.source_environment),'') IS NULL
                 OR t.lease_expires_at<=#{now}
                 OR t.lease_expires_at IS NULL AND (t.proof_expires_at IS NULL OR t.proof_expires_at<#{now}
                     OR NULLIF(TRIM(t.completion_nonce),'') IS NULL))
            """ + NO_ASSIGNMENT_SETTLEMENT_EVIDENCE + """
            AND NOT EXISTS (SELECT 1 FROM nx_test_cloud_execution e WHERE e.task_no=t.task_no)
            AND NOT EXISTS (SELECT 1 FROM nx_test_cloud_request r WHERE r.owner_id=t.user_id
                AND r.device_id=t.user_device_id AND r.state IN ('PROCESSING','UNKNOWN') AND NOT EXISTS (
            """ + LegacyZeroCreditResolutionSql.RESOLVED_REQUEST + "))";

    String PENDING_EXPIRY_HANDOFF = """
            t.is_deleted=0 AND t.status='EXPIRED' AND t.updated_at>=d.activated_at
            AND (t.source_environment='PRODUCTION' OR NULLIF(TRIM(t.source_environment),'') IS NULL)
            AND t.task_no NOT LIKE 'CV2-%' AND t.task_no NOT LIKE 'SIM-%' AND t.task_no NOT LIKE 'DEV-TASK-%'
            AND t.last_error IN ('LEASE_EXPIRED','LEGACY_TASK_SOURCE_MISSING',
                'LEGACY_TASK_PROOF_UNAVAILABLE','LEGACY_TASK_PROOF_ALREADY_CONSUMED')
            """;

    @Select("""
            SELECT t.id, t.task_no AS taskNo, t.lease_expires_at AS leaseExpiresAt, t.status='EXPIRED' AS expired,
                   CASE WHEN t.proof_consumed_at IS NOT NULL THEN 'LEGACY_TASK_PROOF_ALREADY_CONSUMED'
                        WHEN NULLIF(TRIM(t.source_environment),'') IS NULL THEN 'LEGACY_TASK_SOURCE_MISSING'
                        WHEN t.lease_expires_at IS NULL THEN 'LEGACY_TASK_PROOF_UNAVAILABLE'
                        ELSE 'LEASE_EXPIRED' END AS reason
              FROM nx_compute_task t
              JOIN nx_user_device d ON d.id=t.user_device_id AND d.user_id=t.user_id
             WHERE t.task_no=#{taskNo} AND t.user_id=#{userId} AND t.user_device_id=#{deviceId}
               AND (
            """ + STANDARD_APP_EXPIRY + " OR d.pending_deactivate=1 AND ("
            + LEGACY_APP_EXPIRY + " OR " + PENDING_EXPIRY_HANDOFF + ")) FOR UPDATE")
    ExpirableTask lockExpirableTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                    @Param("taskNo") String taskNo, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_compute_task SET status='EXPIRED',last_error=#{reason},updated_at=#{now}
             WHERE id=#{taskId}
            """)
    int expireLockedTask(@Param("taskId") long taskId, @Param("reason") String reason, @Param("now") LocalDateTime now);

    /** Bounded scheduler hint only; the service rechecks every row under user, device, then task locks. */
    @Select("""
            (SELECT t.id AS taskId,t.user_id AS userId,t.user_device_id AS deviceId,t.task_no AS taskNo
              FROM nx_compute_task t
              JOIN nx_user u ON u.id=t.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0
              JOIN nx_user_device d ON d.id=t.user_device_id AND d.user_id=t.user_id AND d.is_deleted=0
                AND d.source_environment='PRODUCTION' AND d.run_id='' AND UPPER(d.ownership_status)='OWNED'
             WHERE t.id > #{afterTaskId} AND
            """ + STANDARD_APP_EXPIRY + """
             ORDER BY t.id LIMIT #{limit})
            UNION DISTINCT
            (SELECT t.id AS taskId,t.user_id AS userId,t.user_device_id AS deviceId,t.task_no AS taskNo
              FROM nx_user_device d
              STRAIGHT_JOIN nx_user u ON u.id=d.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0
              STRAIGHT_JOIN nx_compute_task t ON t.user_id=d.user_id AND t.user_device_id=d.id
             WHERE d.pending_deactivate=1 AND d.is_deleted=0 AND d.source_environment='PRODUCTION'
               AND d.run_id='' AND UPPER(d.ownership_status)='OWNED' AND t.id>#{afterTaskId}
               AND (
            """ + LEGACY_APP_EXPIRY + " OR " + PENDING_EXPIRY_HANDOFF + """
               )
             ORDER BY t.id LIMIT #{limit})
            ORDER BY taskId LIMIT #{limit}
            """)
    List<LeaseExpiryCandidate> leaseExpiryCandidates(@Param("afterTaskId") Long afterTaskId,
                                                     @Param("limit") int limit,
                                                     @Param("now") LocalDateTime now);

    /** Canonical device lock for lease expiry; it deliberately permits a pending device to finish cleanup. */
    @Select("""
            SELECT d.id,d.instance_no AS instanceNo,d.status,d.row_version AS rowVersion,
                   d.pending_deactivate AS pendingDeactivate
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_environment='PRODUCTION' AND d.run_id='' AND UPPER(d.ownership_status)='OWNED'
             LIMIT 1 FOR UPDATE
            """)
    LeaseExpiryDevice lockLeaseExpiryDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("""
            SELECT COUNT(1)>0 FROM nx_compute_task t
             WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId} AND
            """ + ACTIVE_CANONICAL_COMPUTE_TASK)
    boolean hasActiveCanonicalTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_user_device d
               SET d.status='DEACTIVATED',d.activated_at=NULL,d.deactivated_at=#{now},
                   d.pending_deactivate=0,d.row_version=d.row_version+1,d.updated_at=#{now}
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_environment='PRODUCTION' AND d.run_id='' AND UPPER(d.ownership_status)='OWNED'
               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND d.pending_deactivate=1 AND d.row_version=#{expectedRowVersion}
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=d.user_id
                           AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0)
               AND NOT EXISTS (SELECT 1 FROM nx_compute_task t
                                WHERE t.user_id=d.user_id AND t.user_device_id=d.id AND
            """ + ACTIVE_CANONICAL_COMPUTE_TASK + ")")
    int deactivatePendingDeviceAfterLastTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                                @Param("expectedRowVersion") Long expectedRowVersion,
                                                @Param("now") LocalDateTime now);

    // Lock the paid order and purchased snapshot; later product config changes do not alter this unit.
    String PAID_CLOUD_SHARE_DAILY_NEX = """
            SELECT d.daily_nex
              FROM nx_user_device d
              JOIN nx_order o ON o.order_no=d.source_order_no AND o.user_id=d.user_id
              JOIN nx_product p ON p.id=d.product_id AND p.product_no=d.product_code
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND (d.source_channel='ORDER' OR (d.source_channel='TRIAL' AND o.order_type='TRIAL_CONVERT'))
               AND UPPER(d.ownership_status)='OWNED' AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
               AND d.series_code='CLOUD_SHARE' AND UPPER(d.device_type) IN ('SHARE','CLOUD_SHARE')
               AND o.is_deleted=0 AND o.payment_status='PAID'
               AND o.order_status='COMPLETED' AND o.activation_status IN ('ACTIVATED','INVENTORY')
               AND (o.amount_usdt>0 OR (o.amount_usdt=0
                    AND d.source_channel='TRIAL' AND o.order_type='TRIAL_CONVERT'))
               AND (o.product_id=d.product_id OR EXISTS (
                   SELECT 1 FROM nx_order_item oi WHERE oi.order_no=o.order_no
                     AND oi.product_id=d.product_id AND oi.is_deleted=0))
               AND (SELECT COUNT(1) FROM nx_user_device owned
                     WHERE owned.source_order_no=o.order_no AND owned.user_id=d.user_id
                       AND owned.product_id=d.product_id AND owned.is_deleted=0
                       AND owned.source_channel=d.source_channel AND owned.source_environment='PRODUCTION'
                       AND UPPER(owned.ownership_status)='OWNED'
                       AND owned.activated_at IS NOT NULL AND owned.deactivated_at IS NULL
                       AND UPPER(owned.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING'))
                   <= CASE WHEN o.order_type='BUNDLE' THEN
                       (SELECT COALESCE(SUM(oi.quantity),0) FROM nx_order_item oi
                         WHERE oi.order_no=o.order_no AND oi.product_id=d.product_id AND oi.is_deleted=0)
                       ELSE o.quantity END
             LIMIT 1
            """;
    @Select(PAID_CLOUD_SHARE_DAILY_NEX)
    BigDecimal paidCloudShareDailyNex(@Param("userId") Long userId, @Param("deviceId") Long deviceId);
    @Select(PAID_CLOUD_SHARE_DAILY_NEX + " FOR UPDATE OF o,d")
    BigDecimal lockPaidCloudShareDailyNex(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    record HardwareDailyUvt(BigDecimal dailyNex, LocalDateTime purchasedAt, LocalDateTime activatedAt, String seriesCode) {}

    String PAID_HARDWARE_DAILY_UVT = """
            SELECT CASE WHEN d.source_channel='GIFT_CODE_TRIAL' THEN gc.daily_uvt ELSE d.daily_nex END dailyNex,
                   d.purchased_at purchasedAt,d.activated_at activatedAt,d.series_code seriesCode
              FROM nx_user_device d
              LEFT JOIN nx_order o ON o.order_no=d.source_order_no AND o.user_id=d.user_id AND o.is_deleted=0
              LEFT JOIN nx_gift_code_claim gc ON d.source_channel='GIFT_CODE_TRIAL' AND gc.device_id=d.id AND gc.user_id=d.user_id
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.product_code=#{productCode}
               AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND d.activated_at<=#{completedAt}
               AND ((d.source_channel='GIFT_CODE_TRIAL' AND gc.daily_uvt>0 AND gc.ended_at IS NULL
                     AND gc.claimed_at<=#{completedAt} AND gc.trial_ends_at>=#{completedAt}
                     AND d.ownership_status='OWNED' AND d.deactivated_at IS NULL
                     AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING'))
                OR ((d.source_channel IN ('ORDER','TRADE_IN')
                    OR (d.source_channel='TRIAL' AND o.order_type='TRIAL_CONVERT')) AND d.daily_nex>0
               AND o.paid_at<=#{completedAt}
               AND (o.product_id=d.product_id OR (o.order_type='BUNDLE' AND EXISTS (
                   SELECT 1 FROM nx_order_item oi WHERE oi.order_no=o.order_no
                     AND oi.product_id=d.product_id AND oi.is_deleted=0)))
               AND ((d.ownership_status='OWNED' AND d.deactivated_at IS NULL
                     AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                     AND o.payment_status='PAID' AND o.order_status='COMPLETED'
                     AND (o.activation_status='ACTIVATED' OR (o.activation_status='INVENTORY'
                          AND (d.source_channel='ORDER' OR (d.source_channel='TRADE_IN' AND o.order_type='TRADE_IN')))))
                 OR (d.ownership_status='REFUNDED' AND d.deactivated_at>=#{completedAt}
                     AND o.payment_status='REFUNDED' AND o.order_status='REFUNDED'
                     AND o.order_type<>'TRIAL_CONVERT'))))
            """;

    @Select(PAID_HARDWARE_DAILY_UVT + " FOR UPDATE OF d")
    HardwareDailyUvt lockPaidHardwareDailyUvt(@Param("userId") long userId, @Param("deviceId") long deviceId,
            @Param("productCode") String productCode, @Param("completedAt") LocalDateTime completedAt);

    @Select(PAID_HARDWARE_DAILY_UVT)
    HardwareDailyUvt paidHardwareDailyUvt(@Param("userId") long userId, @Param("deviceId") long deviceId,
            @Param("productCode") String productCode, @Param("completedAt") LocalDateTime completedAt);

    String DAILY_UVT_LEDGER = """
            SELECT id FROM nx_wallet_ledger
             WHERE user_id=#{userId} AND biz_no=#{bizNo} AND asset='UVT' AND direction='IN'
             LIMIT 1
            """;
    @Select(DAILY_UVT_LEDGER + " FOR UPDATE")
    Long lockDailyCloudShareNex(@Param("userId") Long userId, @Param("bizNo") String bizNo);

    @Select(DAILY_UVT_LEDGER)
    Long dailyUvtLedgerUnderAccountLock(@Param("userId") long userId, @Param("bizNo") String bizNo);

    @Insert("""
            INSERT INTO nx_compute_receipt(user_id, user_device_id, task_no, receipt_no, task_type,
              client_name, reward_usdt, reward_nex, earning_status, source_environment, proof_hash, completed_at,
              created_at, updated_at, is_deleted)
            SELECT #{userId}, #{deviceId}, #{task.taskNo}, #{receiptNo}, #{task.taskClass},
              #{task.clientName}, #{task.rewardUsdt}, #{rewardNex}, #{earningStatus}, 'PRODUCTION',
              #{proofHash}, #{now}, #{now}, #{now}, 0
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d
                            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
                               AND d.source_environment='PRODUCTION' AND d.run_id=''
                               AND UPPER(d.ownership_status) = 'OWNED' AND d.activated_at IS NOT NULL
                               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                               AND d.deactivated_at IS NULL AND d.pending_deactivate IN (0, 1)
                               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                                    OR EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                                WHERE oc.user_device_id=d.id AND oc.user_id=#{userId}
                                                  AND oc.activation_status='ACTIVE'
                                                  AND oc.source_environment='PRODUCTION' AND oc.run_id=''
                                                  AND oc.is_deleted=0)))
            """)
    int insertReceipt(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                      @Param("task") AssignmentRow task, @Param("receiptNo") String receiptNo,
                      @Param("proofHash") String proofHash, @Param("rewardNex") BigDecimal rewardNex,
                      @Param("earningStatus") String earningStatus,
                      @Param("sourceEnvironment") String sourceEnvironment,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available = usdt_available + #{amount}, lifetime_earned = lifetime_earned + #{amount},
                   version = version + 1, updated_at = #{now}
             WHERE user_id = #{userId} AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                             AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
               AND EXISTS (SELECT 1 FROM nx_user_device d
                            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
                               AND d.source_environment='PRODUCTION' AND d.run_id=''
                               AND UPPER(d.ownership_status) = 'OWNED' AND d.activated_at IS NOT NULL
                               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                               AND d.deactivated_at IS NULL AND d.pending_deactivate IN (0, 1)
                               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                                    OR EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                                WHERE oc.user_device_id=d.id AND oc.user_id=#{userId}
                                                  AND oc.activation_status='ACTIVE'
                                                  AND oc.source_environment='PRODUCTION' AND oc.run_id=''
                                                  AND oc.is_deleted=0)))
            """)
    int creditWallet(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                     @Param("amount") BigDecimal amount,
                     @Param("now") LocalDateTime now);

    @Select("SELECT w.usdt_available FROM nx_user_wallet w JOIN nx_user u ON u.id = w.user_id "
            + "AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0 "
            + "WHERE w.user_id = #{userId} AND w.is_deleted = 0 LIMIT 1")
    BigDecimal walletUsdt(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_wallet_ledger(user_id, biz_no, biz_type, asset, direction, amount,
              balance_after, status, remark, created_at, updated_at, is_deleted)
            SELECT #{userId}, #{taskNo}, 'COMPUTE_TASK_REWARD', 'USDT', 'IN', #{amount},
              #{balanceAfter}, 'SUCCESS', 'server-authoritative compute task reward', #{now}, #{now}, 0
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d
                            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
                               AND d.source_environment='PRODUCTION' AND d.run_id=''
                               AND UPPER(d.ownership_status) = 'OWNED' AND d.activated_at IS NOT NULL
                               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                               AND d.deactivated_at IS NULL AND d.pending_deactivate IN (0, 1)
                               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                                    OR EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                                WHERE oc.user_device_id=d.id AND oc.user_id=#{userId}
                                                  AND oc.activation_status='ACTIVE'
                                                  AND oc.source_environment='PRODUCTION' AND oc.run_id=''
                                                  AND oc.is_deleted=0)))
            """)
    int insertWalletLedger(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                           @Param("taskNo") String taskNo,
                           @Param("amount") BigDecimal amount, @Param("balanceAfter") BigDecimal balanceAfter,
                           @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_earning_event(event_no, user_id, user_device_id, receipt_no, asset, amount,
              status, wallet_posted_at, created_at, updated_at, is_deleted)
            SELECT #{eventNo}, #{userId}, #{deviceId}, #{receiptNo}, 'USDT', #{amount},
              'POSTED', #{now}, #{now}, #{now}, 0
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d
                            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
                               AND d.source_environment='PRODUCTION' AND d.run_id=''
                               AND UPPER(d.ownership_status) = 'OWNED' AND d.activated_at IS NOT NULL
                               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
                               AND d.deactivated_at IS NULL AND d.pending_deactivate IN (0, 1)
                               AND (UPPER(d.device_type) NOT IN ('MOBILE','PHONE')
                                    OR EXISTS (SELECT 1 FROM nx_onboarding_calibration oc
                                                WHERE oc.user_device_id=d.id AND oc.user_id=#{userId}
                                                  AND oc.activation_status='ACTIVE'
                                                  AND oc.source_environment='PRODUCTION' AND oc.run_id=''
                                                  AND oc.is_deleted=0)))
            """)
    int insertEarningEvent(@Param("eventNo") String eventNo, @Param("userId") Long userId,
                           @Param("deviceId") Long deviceId, @Param("receiptNo") String receiptNo,
                           @Param("amount") BigDecimal amount, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_wallet w
               SET w.nex_available=w.nex_available+#{amount},
                   w.lifetime_earned=w.lifetime_earned+#{amount},
                   w.version=w.version+1,w.updated_at=#{now}
             WHERE w.user_id=#{userId} AND w.is_deleted=0 AND w.sandbox=0
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=w.user_id
                             AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0)
               AND EXISTS (SELECT 1 FROM nx_compute_receipt r
                            WHERE r.receipt_no=#{receiptNo} AND r.user_id=#{userId}
                              AND r.user_device_id=#{deviceId} AND r.reward_nex=#{amount}
                              AND r.earning_status='CREDITED' AND r.source_environment='PRODUCTION'
                              AND r.is_deleted=0)
            """)
    int creditCloudShareNex(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                            @Param("receiptNo") String receiptNo, @Param("amount") BigDecimal amount,
                            @Param("now") LocalDateTime now);

    @Select("SELECT nex_available FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0 AND sandbox=0")
    BigDecimal walletNex(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_wallet_ledger(user_id,biz_no,biz_type,asset,direction,amount,
              balance_after,status,remark,created_at,updated_at,is_deleted)
            SELECT #{userId},#{bizNo},'COMPUTE_TASK_REWARD','UVT','IN',#{amount},
                   #{balanceAfter},'SUCCESS',CASE WHEN #{hardware} THEN 'Hardware daily UVT from settled compute receipt'
                     ELSE 'Cloud Share daily UVT from settled compute receipt' END,#{now},#{now},0
              FROM nx_compute_receipt r
             WHERE r.receipt_no=#{receiptNo} AND r.user_id=#{userId}
               AND r.user_device_id=#{deviceId} AND r.reward_nex=#{amount}
               AND r.earning_status='CREDITED' AND r.source_environment='PRODUCTION' AND r.is_deleted=0
            """)
    int insertCloudShareNexLedger(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                  @Param("receiptNo") String receiptNo, @Param("bizNo") String bizNo,
                                  @Param("amount") BigDecimal amount,
                                  @Param("balanceAfter") BigDecimal balanceAfter,
                                  @Param("hardware") boolean hardware,
                                  @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_earning_event(event_no,user_id,user_device_id,receipt_no,asset,amount,
              status,wallet_posted_at,created_at,updated_at,is_deleted)
            SELECT #{eventNo},#{userId},#{deviceId},#{receiptNo},'UVT',#{amount},
                   'POSTED',#{now},#{now},#{now},0
              FROM nx_compute_receipt r
             WHERE r.receipt_no=#{receiptNo} AND r.user_id=#{userId}
               AND r.user_device_id=#{deviceId} AND r.reward_nex=#{amount}
               AND r.earning_status='CREDITED' AND r.source_environment='PRODUCTION' AND r.is_deleted=0
            """)
    int insertCloudShareNexEvent(@Param("eventNo") String eventNo, @Param("userId") Long userId,
                                 @Param("deviceId") Long deviceId, @Param("receiptNo") String receiptNo,
                                 @Param("amount") BigDecimal amount, @Param("now") LocalDateTime now);

    @Select("SELECT d.instance_no FROM nx_user_device d JOIN nx_user u ON u.id = d.user_id "
            + "AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0 "
            + "WHERE d.id = #{deviceId} AND d.user_id = #{userId} AND d.source_environment='PRODUCTION' "
            + "AND d.run_id='' AND d.is_deleted = 0 LIMIT 1")
    String deviceInstanceNo(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("""
            SELECT c.status, c.kill_init AS killInit,
                   CASE WHEN UPPER(c.min_vram) REGEXP '^(0|[1-9][0-9]{0,3})(GB)?$'
                         THEN CAST(c.min_vram AS UNSIGNED) ELSE NULL END AS minVram,
                   CASE WHEN d.series_code='CLOUD_SHARE'
                        THEN 8 ELSE d.vram_total_gb END AS deviceVram
              FROM nx_admin_device_task c
              JOIN nx_user_device d ON d.id = #{deviceId} AND d.user_id = #{userId} AND d.is_deleted = 0
                AND d.source_environment='PRODUCTION' AND d.run_id=''
              JOIN nx_user u ON u.id = d.user_id AND u.status = 'ACTIVE'
                AND u.is_deleted = 0 AND u.sandbox = 0
             WHERE c.task_id = #{taskId} AND c.is_deleted = 0
             LIMIT 1 FOR UPDATE
            """)
    TaskRuntimeGateRow taskRuntimeGate(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                       @Param("taskId") String taskId);

    @Update("""
            UPDATE nx_user_device_runtime SET active_task_no = NULL, updated_at = #{now}
             WHERE user_device_id = #{deviceId} AND active_task_no = #{taskNo} AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d JOIN nx_user u ON u.id = d.user_id
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
                           WHERE d.id = #{deviceId} AND d.user_id = #{userId}
                             AND d.source_environment='PRODUCTION' AND d.run_id='')
            """)
    int clearRuntimeTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId, @Param("taskNo") String taskNo,
                         @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_user_device SET status='DEACTIVATED',activated_at=NULL,deactivated_at=#{now},
                   pending_deactivate=0,row_version=row_version+1,updated_at=#{now}
             WHERE id=#{deviceId} AND user_id=#{userId} AND is_deleted=0
               AND source_environment='PRODUCTION' AND run_id=''
               AND UPPER(status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND pending_deactivate=1
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id = #{userId}
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0)
               AND NOT EXISTS (SELECT 1 FROM nx_compute_task t
                                WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId} AND
            """ + ACTIVE_CANONICAL_COMPUTE_TASK + ")")
    int deactivatePendingDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                @Param("now") LocalDateTime now);

    @Select("SELECT row_version FROM nx_user_device WHERE id=#{deviceId} AND user_id=#{userId} "
            + "AND status='DEACTIVATED' AND pending_deactivate=0 AND is_deleted=0 "
            + "AND source_environment='PRODUCTION' AND run_id='' LIMIT 1")
    Long deviceRowVersion(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_user_device_runtime SET online_status='OFFLINE',
                   paused_reason=CASE WHEN NULLIF(TRIM(paused_reason),'') IS NULL
                                      THEN 'USER_DEACTIVATED' ELSE paused_reason END,updated_at=#{now}
             WHERE user_device_id=#{deviceId} AND is_deleted=0
               AND EXISTS (SELECT 1 FROM nx_user_device d JOIN nx_user u ON u.id = d.user_id
                            AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
                           WHERE d.id = #{deviceId} AND d.user_id = #{userId}
                             AND d.source_environment='PRODUCTION' AND d.run_id='')
            """)
    int markRuntimeDeactivated(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                               @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_compute_device_task_lock(user_id, user_device_id, source_environment, lock_until, last_task_no,
              created_at, updated_at, is_deleted)
            SELECT #{userId}, #{deviceId}, 'PRODUCTION', #{lockUntil}, #{taskNo}, #{now}, #{now}, 0
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
            ON DUPLICATE KEY UPDATE user_id = VALUES(user_id), lock_until = VALUES(lock_until),
              last_task_no = VALUES(last_task_no), updated_at = VALUES(updated_at), is_deleted = 0
            """)
    int upsertDeviceTaskLock(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                             @Param("sourceEnvironment") String sourceEnvironment,
                             @Param("lockUntil") LocalDateTime lockUntil, @Param("taskNo") String taskNo,
                             @Param("now") LocalDateTime now);

    @Select("""
            SELECT COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key = 'growth.phase.current' AND status = 1 AND is_deleted = 0 LIMIT 1), 'P1') AS phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) AS accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') AS cohort
              FROM nx_user u
             WHERE u.id = #{userId} AND u.status = 'ACTIVE' AND u.is_deleted = 0 AND u.sandbox = 0
            """)
    UserEventAttribution userEventAttribution(@Param("userId") Long userId);

    record LeaseExpiryCandidate(Long taskId, Long userId, Long deviceId, String taskNo) {}

    record ExpirableTask(long id, String taskNo, LocalDateTime leaseExpiresAt, boolean expired, String reason) {}

    record LeaseExpiryDevice(Long id, String instanceNo, String status, Long rowVersion, Boolean pendingDeactivate) {}

    record DeviceRow(Long id, String instanceNo, String deviceType, String productTier, String name,
                     String status, String productCode, LocalDateTime purchasedAt,
                     LocalDateTime activatedAt, Integer vramTotalGb, String dcLocation,
                     String onlineStatus, String pausedReason, Integer opsPaused, String seriesCode) {}
    record AssignmentCandidate(Long userId, Long deviceId) {}
    record TaskConfigRow(String taskId, String name, String taskClass, String modelName,
                         BigDecimal minReward, BigDecimal maxReward, Integer minVram,
                         String status, String killInit) {}
    record ConfigRow(String configKey, String configValue) {}
    record DeviceLockRow(LocalDateTime lockUntil, String lastTaskNo) {}
    record UserScope(Integer sandbox) {}
    record PhoneRuntimeRow(Integer batteryLevel, Boolean networkReachable, LocalDateTime heartbeatAt) {}
    record AssignmentRow(String taskNo, Long deviceId, String taskId, String taskName, String taskClass,
                         String modelName, String clientName, String status, BigDecimal rewardUsdt,
                         Integer requiredSeconds, Integer taskLockMinutes, LocalDateTime startedAt,
                         LocalDateTime leaseExpiresAt,
                         LocalDateTime completedAt, String receiptNo, String completionNonce,
                         LocalDateTime proofExpiresAt, LocalDateTime pausedAt, Long pausedSeconds) {
        public AssignmentRow(String taskNo, Long deviceId, String taskId, String taskName, String taskClass,
                             String modelName, String clientName, String status, BigDecimal rewardUsdt,
                             Integer requiredSeconds, Integer taskLockMinutes, LocalDateTime startedAt,
                             LocalDateTime leaseExpiresAt, LocalDateTime completedAt, String receiptNo,
                             String completionNonce, LocalDateTime proofExpiresAt) {
            this(taskNo, deviceId, taskId, taskName, taskClass, modelName, clientName, status, rewardUsdt,
                    requiredSeconds, taskLockMinutes, startedAt, leaseExpiresAt, completedAt, receiptNo,
                    completionNonce, proofExpiresAt, null, 0L);
        }
    }
    record ReceiptRow(Long receiptId, String receiptNo, String taskNo, Long deviceId, String deviceInstanceNo,
                      String deviceName, String deviceType, String deviceGpu, Integer vramTotalGb,
                      String taskId, String taskName, String taskClass, String modelName,
                      String clientName, BigDecimal rewardUsdt, BigDecimal rewardNex,
                      String earningStatus, String proofHash, LocalDateTime startedAt,
                      LocalDateTime completedAt, Integer durationSec) {
        public ReceiptRow(String receiptNo, String taskNo, Long deviceId, String deviceInstanceNo,
                   String deviceName, String deviceType, String deviceGpu, Integer vramTotalGb,
                   String taskId, String taskName, String taskClass, String modelName,
                   String clientName, BigDecimal rewardUsdt, BigDecimal rewardNex,
                   String earningStatus, String proofHash, LocalDateTime startedAt,
                   LocalDateTime completedAt, Integer durationSec) {
            this(null, receiptNo, taskNo, deviceId, deviceInstanceNo, deviceName, deviceType, deviceGpu,
                    vramTotalGb, taskId, taskName, taskClass, modelName, clientName, rewardUsdt, rewardNex,
                    earningStatus, proofHash, startedAt, completedAt, durationSec);
        }
    }
    record UserEventAttribution(String phase, Integer accountAgeMonths, String cohort) {}
    record TaskRuntimeGateRow(String status, String killInit, Integer minVram, Integer deviceVram) {}
}
