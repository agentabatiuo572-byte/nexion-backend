package ffdd.opsconsole.device.mapper;

import static ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper.ACTIVE_CANONICAL_COMPUTE_TASK;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** SQL authority for one current simulated task per device and immutable task quotes. */
@Mapper
public interface SimulatedTaskMapper {
    String REPLACEMENT_STOP_REASON = "DEVICE_REPLACED";
    String STOPPED_ERROR_WRITE_GUARD = " AND NOT (state='STOPPED' AND COALESCE(last_error,'') IN "
            + "('PROMOTION_REFUND','ORDER_REFUND','GIFT_TRIAL_ENDED','" + REPLACEMENT_STOP_REASON + "'))"
            + " AND NOT (state='STOPPED' AND COALESCE(last_error,'')='DEVICE_PAUSED' AND EXISTS (SELECT 1 FROM nx_gift_code_claim c"
            + " WHERE c.device_id=nx_simulated_device_runtime.user_device_id))";

    record TaskRow(String taskNo,String receiptNo,long userId,long deviceId,String instanceNo,long generation,
            Long productId,String productCode,String productTier,String deviceName,String deviceType,String gpuModel,Integer vramTotalGb,
            String taskTypeId,long taskTypeVersion,long productPolicyVersion,long e3Version,String taskName,String taskClass,
            int durationSeconds,String asset,BigDecimal baseReward,BigDecimal rewardAmount,BigDecimal e3Multiplier,BigDecimal cloudDailyNex,
            BigDecimal phoneRewardNex,BigDecimal phoneDailyUsdt,BigDecimal phoneDailyNex,
            long walletId,String walletIncarnation,LocalDateTime startedAt,LocalDateTime dueAt,String status,
            LocalDateTime completedAt,LocalDateTime postedAt,String cancelReason,LocalDateTime targetCycleStart,String targetSnapshotJson) {
        public BigDecimal baseRewardNex() {
            return phoneRewardNex!=null ? phoneRewardNex : "UVT".equals(asset) ? rewardAmount : BigDecimal.ZERO;
        }

        @com.fasterxml.jackson.annotation.JsonValue
        public java.util.Map<String,Object> evidenceProjection() {
            var result=new java.util.LinkedHashMap<String,Object>();
            result.put("taskNo",taskNo);
            result.put("receiptNo",receiptNo);
            result.put("userId",userId);
            result.put("deviceId",deviceId);
            result.put("instanceNo",instanceNo);
            result.put("generation",generation);
            result.put("productId",productId);
            result.put("productCode",productCode);
            result.put("productTier",productTier);
            result.put("deviceName",deviceName);
            result.put("deviceType",deviceType);
            result.put("gpuModel",gpuModel);
            result.put("vramTotalGb",vramTotalGb);
            result.put("taskTypeId",taskTypeId);
            result.put("taskTypeVersion",taskTypeVersion);
            result.put("productPolicyVersion",productPolicyVersion);
            result.put("e3Version",e3Version);
            result.put("taskName",taskName);
            result.put("taskClass",taskClass);
            result.put("durationSeconds",durationSeconds);
            result.put("asset",asset);
            result.put("baseReward",baseReward);
            result.put("rewardAmount",rewardAmount);
            result.put("e3Multiplier",e3Multiplier);
            result.put("cloudDailyNex",cloudDailyNex);
            result.put("walletId",walletId);
            result.put("walletIncarnation",walletIncarnation);
            result.put("startedAt",startedAt);
            result.put("dueAt",dueAt);
            result.put("status",status);
            result.put("completedAt",completedAt);
            result.put("postedAt",postedAt);
            result.put("cancelReason",cancelReason);
            if(phoneRewardNex!=null) {
                result.put("phoneRewardNex",phoneRewardNex);
                result.put("phoneDailyUsdt",phoneDailyUsdt);
                result.put("phoneDailyNex",phoneDailyNex);
            }
            if(targetSnapshotJson!=null) {
                result.put("targetCycleStart",targetCycleStart.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS")));
                result.put("targetSnapshotJson",targetSnapshotJson);
            }
            return result;
        }
    }

    record DeviceRow(long deviceId,long userId,Long productId,String productCode,String productTier,String instanceNo,
            String deviceName,String deviceType,String gpuModel,Integer vramTotalGb,LocalDateTime purchasedAt,
            LocalDateTime activatedAt,LocalDateTime deactivatedAt,boolean pendingDeactivate,String status,
            String pausedReason,boolean opsPaused,LocalDateTime updatedAt,LocalDateTime runtimeUpdatedAt,String seriesCode,
            LocalDateTime giftTrialEndsAt) { }
    record RuntimeRow(long deviceId,long userId,String instanceNo,String productCode,boolean phone,long generation,
            LocalDateTime intervalStartedAt,LocalDateTime phoneValidUntil,LocalDateTime stopAt,boolean stopAfterCurrent,
            LocalDateTime finishAfterAt,LocalDateTime nextStartAt,String currentTaskNo,LocalDateTime nextActionAt,String state,String lastError) { }
    record Candidate(long userId,long deviceId) { }
    record DueCandidate(long userId,long deviceId,long generation,String currentTaskNo,LocalDateTime nextActionAt,boolean activeAccount) { }
    record WalletRow(long walletId,String incarnation) { }

    String DEVICE="""
            SELECT d.id deviceId,d.user_id userId,d.product_id productId,d.product_code productCode,d.product_tier productTier,
              d.instance_no instanceNo,d.name deviceName,d.device_type deviceType,d.gpu_model gpuModel,d.vram_total_gb vramTotalGb,
              d.purchased_at purchasedAt,d.activated_at activatedAt,d.deactivated_at deactivatedAt,
              d.pending_deactivate pendingDeactivate,d.status,r.paused_reason pausedReason,
              COALESCE(r.ops_paused,0) opsPaused,
              d.updated_at updatedAt,r.updated_at runtimeUpdatedAt,d.series_code seriesCode,gc.trial_ends_at giftTrialEndsAt
            FROM nx_user_device d
            LEFT JOIN nx_user_device_runtime r ON r.user_device_id=d.id AND r.is_deleted=0
            LEFT JOIN nx_gift_code_claim gc ON d.source_channel='GIFT_CODE_TRIAL' AND gc.device_id=d.id AND gc.user_id=d.user_id

            WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
              AND d.source_environment='PRODUCTION' AND d.run_id=''
              AND (d.source_channel!='GIFT_CODE_TRIAL' OR (gc.ended_at IS NULL AND gc.trial_ends_at IS NOT NULL))
            """;
    String REFUNDED_DEVICE="""
            (d.ownership_status='REFUNDED' AND d.deactivated_at IS NOT NULL
             AND d.source_channel<>'PROMOTION_GIFT' AND EXISTS (
               SELECT 1 FROM nx_order o WHERE o.order_no=d.source_order_no AND o.user_id=d.user_id
                 AND o.is_deleted=0 AND o.payment_status='REFUNDED' AND o.order_status='REFUNDED'
                 AND UPPER(o.order_type)<>'TRIAL_CONVERT'))
            """;
    String RUNTIME="""
            SELECT user_device_id deviceId,user_id userId,instance_no instanceNo,product_code productCode,phone,generation,
              interval_started_at intervalStartedAt,phone_valid_until phoneValidUntil,stop_at stopAt,stop_after_current stopAfterCurrent,
              finish_after_at finishAfterAt,next_start_at nextStartAt,current_task_no currentTaskNo,next_action_at nextActionAt,state,last_error lastError
            FROM nx_simulated_device_runtime
            """;
    String TASK="""
            SELECT task_no taskNo,receipt_no receiptNo,user_id userId,user_device_id deviceId,instance_no instanceNo,generation,
              product_id productId,product_code productCode,product_tier productTier,device_name deviceName,device_type deviceType,
              gpu_model gpuModel,vram_total_gb vramTotalGb,task_type_id taskTypeId,task_type_version taskTypeVersion,
              product_policy_version productPolicyVersion,e3_version e3Version,task_name taskName,task_class taskClass,
              duration_seconds durationSeconds,asset,base_reward baseReward,reward_amount rewardAmount,e3_multiplier e3Multiplier,cloud_daily_nex cloudDailyNex,
              phone_reward_nex phoneRewardNex,phone_daily_usdt phoneDailyUsdt,phone_daily_nex phoneDailyNex,
              wallet_id walletId,wallet_incarnation walletIncarnation,started_at startedAt,due_at dueAt,status,
              completed_at completedAt,posted_at postedAt,cancel_reason cancelReason,target_cycle_start targetCycleStart,target_snapshot_json targetSnapshotJson
            FROM nx_simulated_task
            """;

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND sandbox=0 AND is_deleted=0 FOR UPDATE")
    Long lockUser(@Param("userId")long userId);
    @Select(DEVICE + " AND UPPER(d.ownership_status)='OWNED'")
    DeviceRow readOwnedDevice(@Param("userId") long userId, @Param("deviceId") long deviceId);

    // Device and runtime changes remain exclusive.
    @Select(DEVICE+" AND UPPER(d.ownership_status)='OWNED' FOR UPDATE OF d,r")
    DeviceRow lockDevice(@Param("userId")long userId,@Param("deviceId")long deviceId);
    @Select(DEVICE+" AND (d.ownership_status='OWNED' OR "+REFUNDED_DEVICE+") FOR UPDATE OF d,r")
    DeviceRow lockSettlementDevice(@Param("userId")long userId,@Param("deviceId")long deviceId);
    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_device d WHERE d.id=#{deviceId} AND d.user_id=#{userId}"
            +" AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id='' AND "+REFUNDED_DEVICE+")")
    boolean refundedOrderDevice(@Param("userId")long userId,@Param("deviceId")long deviceId);
    @Select("SELECT user_id userId,id deviceId FROM nx_user_device WHERE id=#{deviceId} AND is_deleted=0 AND source_environment='PRODUCTION' AND run_id='' AND UPPER(ownership_status)='OWNED'")
    Candidate subject(@Param("deviceId")long deviceId);
    @Select("SELECT id walletId,fund_incarnation incarnation FROM nx_user_wallet WHERE user_id=#{userId} AND sandbox=0 AND is_deleted=0 FOR UPDATE")
    List<WalletRow> wallets(@Param("userId")long userId);
    @Select(RUNTIME+" WHERE user_device_id=#{deviceId} FOR UPDATE")
    RuntimeRow lockRuntime(@Param("deviceId")long deviceId);
    @Select(RUNTIME+" WHERE user_device_id=#{deviceId}")
    RuntimeRow runtime(@Param("deviceId")long deviceId);
    @Select(RUNTIME+" WHERE user_id=#{userId} ORDER BY user_device_id")
    List<RuntimeRow> runtimesByUser(@Param("userId")long userId);
    @Select(TASK+" WHERE task_no=#{taskNo} FOR UPDATE")
    TaskRow lockTask(@Param("taskNo")String taskNo);
    @Select(TASK+"""
             t WHERE t.user_device_id=#{deviceId} AND t.user_id=#{userId} AND t.status='RUNNING'
               AND t.target_snapshot_json IS NOT NULL
               AND NOT EXISTS(SELECT 1 FROM nx_compute_retired_task a
                 WHERE a.user_id=t.user_id AND a.task_no=t.task_no COLLATE utf8mb4_0900_ai_ci)
             ORDER BY t.task_no FOR UPDATE
            """)
    List<TaskRow> lockRunningMonthlyTargetTasks(@Param("userId")long userId,@Param("deviceId")long deviceId);
    @Select("SELECT EXISTS(SELECT 1 FROM nx_simulated_task WHERE user_id=#{userId} AND user_device_id=#{deviceId} AND generation=#{generation})")
    boolean hasGenerationTasks(@Param("userId")long userId,@Param("deviceId")long deviceId,@Param("generation")long generation);
    @Select(TASK+" WHERE task_no=#{taskNo}")
    TaskRow task(@Param("taskNo")String taskNo);
    @Select("<script>"+TASK+" WHERE user_id=#{userId} AND task_no IN <foreach collection='taskNos' item='no' open='(' separator=',' close=')'>#{no}</foreach></script>")
    List<TaskRow> tasksByUser(@Param("userId")long userId,@Param("taskNos")List<String> taskNos);
    @Select("<script>"+TASK+"""
            WHERE user_id=#{userId} AND task_no IN (SELECT task_no FROM (
              <foreach collection='deviceIds' item='id' separator=' UNION ALL '>
                (SELECT task_no FROM nx_visible_simulated_task
                 WHERE user_id=#{userId} AND user_device_id=#{id} AND status='COMPLETED'
                 ORDER BY completed_at DESC,task_no DESC LIMIT #{perDeviceLimit})
              </foreach>
            ) recent) ORDER BY completed_at DESC,task_no DESC
            </script>
            """)
    List<TaskRow> recentTasksByUser(@Param("userId")long userId,@Param("deviceIds")List<Long> deviceIds,@Param("perDeviceLimit")int perDeviceLimit);
    @Select(TASK+" WHERE user_id=#{userId} AND task_no IN (SELECT current_task_no FROM nx_simulated_device_runtime WHERE user_id=#{userId}) ORDER BY user_device_id")
    List<TaskRow> currentTasks(@Param("userId")long userId);
    String DUE_QUEUE="""
            FROM nx_simulated_device_runtime r FORCE INDEX (idx_simulated_due)
            STRAIGHT_JOIN nx_user_device d ON d.id=r.user_device_id AND d.user_id=r.user_id
            STRAIGHT_JOIN nx_user u ON u.id=r.user_id
            WHERE r.next_action_at<=#{now} AND d.is_deleted=0
            """ + AppTaskAssignmentMapper.TRIAL_WITHIN_TERM + """
              AND (d.ownership_status='OWNED' OR (
            """+REFUNDED_DEVICE+" AND r.stop_after_current=1 AND r.stop_at IS NOT NULL)) ";
    // Take the account lock first, in the same order as device commands and wallet settlement.
    @Select("""
            SELECT r.user_id userId,r.user_device_id deviceId,r.generation,r.current_task_no currentTaskNo,
                   r.next_action_at nextActionAt,(u.status='ACTIVE' AND u.sandbox=0 AND u.is_deleted=0) activeAccount
            """+DUE_QUEUE+" ORDER BY r.next_action_at,r.user_device_id LIMIT 1 FOR UPDATE OF u SKIP LOCKED")
    DueCandidate claimDue(@Param("now")LocalDateTime now);
    @Select("""
            SELECT r.user_id userId,r.user_device_id deviceId,r.generation,r.current_task_no currentTaskNo,
                   r.next_action_at nextActionAt,(u.status='ACTIVE' AND u.sandbox=0 AND u.is_deleted=0) activeAccount
            """+DUE_QUEUE+" AND r.current_task_no IS NOT NULL ORDER BY r.next_action_at,r.user_device_id LIMIT 1 FOR UPDATE OF u SKIP LOCKED")
    DueCandidate claimCurrentDue(@Param("now")LocalDateTime now);
    @Select("SELECT EXISTS(SELECT 1 "+DUE_QUEUE+" LIMIT 1)")
    boolean hasDue(@Param("now")LocalDateTime now);
    @Select("SELECT 1 "+DUE_QUEUE+" LIMIT #{limit}")
    List<Integer> probeDue(@Param("now")LocalDateTime now,@Param("limit")int limit);
    @Select("""
            SELECT d.user_id userId,d.id deviceId FROM nx_user_device d
            JOIN nx_user u ON u.id=d.user_id AND u.status='ACTIVE' AND u.sandbox=0 AND u.is_deleted=0
            LEFT JOIN nx_simulated_device_runtime r ON r.user_device_id=d.id
            WHERE d.id>#{afterId} AND d.is_deleted=0 AND d.source_environment='PRODUCTION' AND d.run_id=''
              AND UPPER(d.ownership_status)='OWNED' AND UPPER(d.device_type) NOT IN ('PHONE','MOBILE')
              AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL AND d.pending_deactivate=0
              AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING')
            """ + AppTaskAssignmentMapper.TRIAL_WITHIN_TERM + """
              AND (r.user_device_id IS NULL OR (r.state IN ('STOPPED','EXPIRED') AND d.activated_at>r.interval_started_at)
                OR (r.state='STOPPED' AND r.last_error='DEVICE_PAUSED')
                OR (r.state IN ('RUNNING','WAITING_CONFIG') AND r.current_task_no IS NULL
                  AND r.stop_at IS NULL AND r.stop_after_current=0
                  AND (r.next_action_at IS NULL OR r.next_action_at<=#{now})))
            ORDER BY d.id LIMIT #{limit}
            """)
    List<Candidate> initialDevices(@Param("afterId")long afterId,@Param("limit")int limit,@Param("now")LocalDateTime now);
    @Select("""
            SELECT (SELECT COUNT(*) FROM nx_compute_task t WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId}
              AND (
            """ + ACTIVE_CANONICAL_COMPUTE_TASK + """
                OR t.source_environment='PRODUCTION' AND t.is_deleted=0 AND t.status='PAUSED')
              AND t.task_no NOT LIKE 'CV2-%' AND t.task_no NOT LIKE 'SIM-%')
              +(SELECT COUNT(*) FROM nx_test_cloud_request r WHERE r.owner_id=#{userId} AND r.device_id=#{deviceId}
                AND r.state IN ('PROCESSING','UNKNOWN') AND NOT EXISTS (
            """+LegacyZeroCreditResolutionSql.RESOLVED_REQUEST+"))")
    int unresolvedLegacy(@Param("userId")long userId,@Param("deviceId")long deviceId);
    @Select("""
            SELECT COUNT(DISTINCT e.task_no,e.generation) FROM nx_compute_v2_event e
            WHERE e.user_id=#{userId} AND e.user_device_id=#{deviceId} AND e.kind IN ('ISSUED','STARTED','VERIFIED')
              AND NOT EXISTS(SELECT 1 FROM nx_compute_v2_event x WHERE x.task_no=e.task_no AND x.generation=e.generation AND x.kind='EXITED')
              AND (NOT #{allowAdminTerminal} OR NOT EXISTS(SELECT 1 FROM nx_compute_v2_admin_cancellation c
                WHERE c.task_no=e.task_no AND c.generation=e.generation AND c.user_id=e.user_id
                  AND c.user_device_id=e.user_device_id AND c.deployment_scope=e.deployment_scope))
              AND (NOT #{allowAdminTerminal} OR NOT EXISTS(SELECT 1 FROM nx_compute_v2_event v
                WHERE v.task_no=e.task_no AND v.generation=e.generation AND v.kind='VERIFIED'))
              AND (EXISTS(SELECT 1 FROM nx_compute_v2_event s WHERE s.task_no=e.task_no AND s.generation=e.generation AND s.kind='STARTED')
                OR NOT EXISTS(SELECT 1 FROM nx_compute_v2_event f WHERE f.task_no=e.task_no AND f.generation=e.generation AND f.kind='FAILED'))
            """)
    int unresolvedV2(@Param("userId")long userId,@Param("deviceId")long deviceId,
                     @Param("allowAdminTerminal")boolean allowAdminTerminal);

    default int unresolvedV2(long userId,long deviceId) {
        return unresolvedV2(userId,deviceId,false);
    }

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_compute_task
              WHERE user_device_id=#{deviceId} AND is_deleted=0 AND UPPER(status) IN ('CLAIMED','RUNNING','PAUSED')
                AND (#{blockLegacy} OR UPPER(status)='PAUSED' OR user_id<>#{userId}
                  OR NOT (source_environment <=> 'PRODUCTION') OR task_no LIKE 'CV2-%' OR task_no LIKE 'SIM-%'))
            """)
    boolean hasUncancellableReplacementTask(@Param("userId") long userId, @Param("deviceId") long deviceId,
            @Param("blockLegacy") boolean blockLegacy);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_compute_task
              WHERE user_device_id=#{deviceId} AND user_id=#{userId} AND is_deleted=0
                AND UPPER(status) IN ('CLAIMED','RUNNING','PAUSED')
                AND (UPPER(status)='PAUSED' OR NOT (source_environment <=> 'PRODUCTION')
                     OR task_no LIKE 'CV2-%' OR task_no LIKE 'SIM-%'))
            """)
    boolean hasUncancellableAdminRecycleTask(@Param("userId") long userId, @Param("deviceId") long deviceId);

    @Insert("""
            INSERT INTO nx_simulated_device_runtime(user_device_id,user_id,instance_no,product_code,phone,generation,
              interval_started_at,phone_valid_until,stop_at,stop_after_current,finish_after_at,next_start_at,current_task_no,next_action_at,state,last_error)
            VALUES(#{r.deviceId},#{r.userId},#{r.instanceNo},#{r.productCode},#{r.phone},#{r.generation},#{r.intervalStartedAt},
              #{r.phoneValidUntil},#{r.stopAt},#{r.stopAfterCurrent},#{r.finishAfterAt},#{r.nextStartAt},#{r.currentTaskNo},#{r.nextActionAt},#{r.state},#{r.lastError})
            """)
    int insertRuntime(@Param("r")RuntimeRow row);
    @Update("""
            UPDATE nx_simulated_device_runtime SET generation=#{r.generation},interval_started_at=#{r.intervalStartedAt},
              phone_valid_until=#{r.phoneValidUntil},stop_at=#{r.stopAt},stop_after_current=#{r.stopAfterCurrent},
              finish_after_at=#{r.finishAfterAt},next_start_at=#{r.nextStartAt},current_task_no=#{r.currentTaskNo},next_action_at=#{r.nextActionAt},state=#{r.state},last_error=#{r.lastError}
            WHERE user_device_id=#{r.deviceId} AND user_id=#{r.userId} AND instance_no=#{r.instanceNo}
            """)
    int updateRuntime(@Param("r")RuntimeRow row);

    @Update("""
            UPDATE nx_simulated_device_runtime r
            JOIN nx_user_device d ON d.id=r.user_device_id AND d.user_id=r.user_id
                                 AND CAST(d.instance_no AS BINARY)=CAST(r.instance_no AS BINARY)
               SET r.stop_at=LEAST(COALESCE(r.stop_at,d.deactivated_at),d.deactivated_at),
                   r.next_action_at=LEAST(COALESCE(r.next_action_at,d.deactivated_at),d.deactivated_at)
             WHERE r.user_id=#{userId} AND r.user_device_id=#{deviceId} AND r.phone=1
               AND r.state IN ('RUNNING','CLOSING','WAITING_CONFIG','ERROR')
               AND d.source_channel='ONBOARDING' AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND d.ownership_status='OWNED' AND d.is_deleted=0
               AND d.status='DEACTIVATED' AND d.deactivated_at IS NOT NULL
            """)
    int recordPhoneDeactivation(long userId, long deviceId);

    @Update("""
            UPDATE nx_simulated_device_runtime
               SET stop_after_current=0,finish_after_at=NULL,state='RUNNING'
             WHERE user_id=#{userId} AND user_device_id=#{deviceId}
               AND stop_after_current=1 AND stop_at IS NULL AND current_task_no IS NOT NULL
            """)
    int cancelPendingSlotStop(long userId, long deviceId);
    @Select("""
            SELECT DISTINCT duration_seconds FROM nx_simulated_task
             WHERE user_device_id=#{deviceId} AND generation=#{generation}
               AND started_at>=#{since} AND started_at<#{before}
            """)
    List<Integer> recentTaskDurations(long deviceId,long generation,LocalDateTime since,LocalDateTime before);

    @Insert("""
            INSERT INTO nx_simulated_task(task_no,receipt_no,user_id,user_device_id,instance_no,generation,product_id,product_code,
              product_tier,device_name,device_type,gpu_model,vram_total_gb,task_type_id,task_type_version,product_policy_version,e3_version,
              task_name,task_class,duration_seconds,asset,base_reward,reward_amount,e3_multiplier,cloud_daily_nex,
              phone_reward_nex,phone_daily_usdt,phone_daily_nex,wallet_id,wallet_incarnation,
              started_at,due_at,status,completed_at,posted_at,cancel_reason,target_cycle_start,target_snapshot_json)
            VALUES(#{t.taskNo},#{t.receiptNo},#{t.userId},#{t.deviceId},#{t.instanceNo},#{t.generation},#{t.productId},#{t.productCode},
              #{t.productTier},#{t.deviceName},#{t.deviceType},#{t.gpuModel},#{t.vramTotalGb},#{t.taskTypeId},#{t.taskTypeVersion},
              #{t.productPolicyVersion},#{t.e3Version},#{t.taskName},#{t.taskClass},#{t.durationSeconds},#{t.asset},#{t.baseReward},
              #{t.rewardAmount},#{t.e3Multiplier},#{t.cloudDailyNex},#{t.phoneRewardNex},#{t.phoneDailyUsdt},#{t.phoneDailyNex},
              #{t.walletId},#{t.walletIncarnation},#{t.startedAt},#{t.dueAt},#{t.status},
              #{t.completedAt},#{t.postedAt},#{t.cancelReason},#{t.targetCycleStart},#{t.targetSnapshotJson})
            """)
    int insertTask(@Param("t")TaskRow task);
    @Update("""
        UPDATE nx_simulated_task SET status='COMPLETED',completed_at=due_at,posted_at=#{postedAt},cloud_daily_nex=#{dailyUvt}
        WHERE task_no=#{taskNo} AND status='RUNNING'
        """)
    int completeTask(@Param("taskNo")String taskNo,@Param("postedAt")LocalDateTime postedAt,@Param("dailyUvt")BigDecimal dailyUvt);
    @Update("UPDATE nx_simulated_task SET status='CANCELLED',cancel_reason=#{reason} WHERE task_no=#{taskNo} AND status='RUNNING'")
    int cancelTask(@Param("taskNo")String taskNo,@Param("reason")String reason);
    @Update("""
            UPDATE nx_simulated_device_runtime SET state='ERROR',last_error=#{error},next_action_at=#{retryAt}
            WHERE user_device_id=#{deviceId}
            """+STOPPED_ERROR_WRITE_GUARD)
    int recordError(@Param("deviceId")long deviceId,@Param("error")String error,@Param("retryAt")LocalDateTime retryAt);
    @Update("""
            UPDATE nx_simulated_device_runtime SET state='ERROR',last_error=#{error},next_action_at=#{retryAt}
            WHERE user_device_id=#{due.deviceId} AND user_id=#{due.userId} AND generation=#{due.generation}
              AND current_task_no <=> #{due.currentTaskNo} AND next_action_at=#{due.nextActionAt}
            """+STOPPED_ERROR_WRITE_GUARD)
    int recordDueError(@Param("due")DueCandidate due,@Param("error")String error,@Param("retryAt")LocalDateTime retryAt);
}
