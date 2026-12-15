package ffdd.opsconsole.shared.canonical.mapper;

import ffdd.opsconsole.shared.config.HardwareQuotaPeriod;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.device.mapper.AppTaskAssignmentMapper;
import ffdd.opsconsole.shared.canonical.infrastructure.CanonicalUserEntity;
import ffdd.opsconsole.shared.canonical.OrderDeviceDelivery;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CanonicalStateMapper extends BaseMapper<CanonicalUserEntity>, TrialSlotReservationMapper, OrderCreateReceiptMapper, PurchaseGateQuotaMapper {
    // Purchases still count active devices and earlier promises of activation slots.
    /** Old trial conversions already fulfilled a single device but used PAID/ACTIVE.
     * Preserve history and require the exact settled claim/device/order relationship.
     * A later legitimate deactivation must not resurrect the order reservation.
     */
    String FULFILLED_LEGACY_TRIAL = """
                SELECT 1 FROM nx_trial_claim tc
                JOIN nx_user_device td ON td.id=tc.user_device_id
                WHERE UPPER(o.order_type)='TRIAL_CONVERT' AND o.quantity=1 AND o.item_count=1
                  AND UPPER(o.payment_status)='PAID' AND UPPER(o.order_status)='PAID'
                  AND UPPER(o.activation_status)='ACTIVE'
                  AND tc.user_id=o.user_id AND tc.is_deleted=0
                  AND UPPER(tc.status)='REDEEMED' AND tc.settled_at IS NOT NULL
                  AND td.user_id=o.user_id AND td.source_order_no=o.order_no
                  AND td.product_id=o.product_id AND td.is_deleted=0
                  AND td.source_channel='TRIAL' AND td.source_environment='PRODUCTION' AND td.run_id=''
                  AND (td.activated_at IS NOT NULL OR td.deactivated_at IS NOT NULL)
            """;
    String EXCLUDE_FULFILLED_LEGACY_TRIAL = " AND NOT EXISTS (" + FULFILLED_LEGACY_TRIAL + ") ";

    // Capacity-keep purchases deliver one paid inventory unit before activation. Delivery remains
    // fulfilled after activation, deactivation, recycling or unbinding; mutable ownership is not proof.
    String CAPACITY_KEEP_DELIVERED_UNIT = """
                SELECT 1 FROM nx_user_device delivered
                JOIN nx_order_item delivered_item ON delivered_item.order_no=o.order_no
                  AND delivered_item.product_id=o.product_id AND delivered_item.quantity=1
                  AND delivered_item.is_deleted=0
                WHERE UPPER(o.order_type)='CAPACITY_KEEP' AND o.quantity=1 AND o.item_count=1
                  AND UPPER(o.payment_status)='PAID' AND o.paid_at IS NOT NULL
                  AND UPPER(o.order_status)='PAID' AND UPPER(o.activation_status)='WAITING_PROVISIONING'
                  AND delivered.user_id=o.user_id AND delivered.source_order_no=o.order_no
                  AND delivered.product_id=o.product_id AND delivered.is_deleted=0
                  AND delivered.source_channel='ORDER' AND delivered.source_environment='PRODUCTION'
                  AND delivered.run_id='' AND delivered.purchased_at IS NOT NULL
            """;
    String CAPACITY_KEEP_OTHER_ITEMS = """
                SELECT 1 FROM nx_order_item other_item
                 WHERE other_item.order_no=o.order_no AND other_item.is_deleted=0
                   AND other_item.id<>delivered_item.id
            """;
    String EXCLUDE_FULFILLED_CAPACITY_KEEP = " AND NOT EXISTS (" + CAPACITY_KEEP_DELIVERED_UNIT
            + " AND NOT EXISTS (" + CAPACITY_KEEP_OTHER_ITEMS + ")) ";
    String LOCK_EXCLUDE_FULFILLED_CAPACITY_KEEP = " AND NOT EXISTS (" + CAPACITY_KEEP_DELIVERED_UNIT
            + " AND NOT EXISTS (" + CAPACITY_KEEP_OTHER_ITEMS + " FOR SHARE) FOR SHARE) ";

    String PROMOTION_RESERVATION_ORDER = """
            SELECT 1 FROM nx_order gift_order WHERE gift_order.order_no=r.order_no
              AND gift_order.is_deleted=0 AND (gift_order.inventory_reserved=1
                OR UPPER(gift_order.payment_status) IN ('PAID','CONFIRMED','SUCCESS'))
            """;
    String LEGACY_PROMOTION_SLOT_PROMISE =
            " AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(r.snapshot_json,'$.inventoryOverflowAllowed')),'false')='false' ";
    String PROMOTION_RESERVED_AMOUNT_BASE = """
            SELECT SUM(r.amount) FROM nx_promotion_reservation r
                       WHERE r.beneficiary_id=#{userId} AND r.asset='DEVICE'
                         AND r.status IN ('RESERVED','COMMITTED')
            """ + LEGACY_PROMOTION_SLOT_PROMISE;
    String PROMOTION_RESERVED_AMOUNT = PROMOTION_RESERVED_AMOUNT_BASE+" AND EXISTS ("+PROMOTION_RESERVATION_ORDER+") ";
    String LOCK_PROMOTION_RESERVED_AMOUNT = PROMOTION_RESERVED_AMOUNT_BASE+" AND EXISTS ("+PROMOTION_RESERVATION_ORDER+" FOR SHARE) ";
    String FULFILLED_PROMOTION_RESERVATION = """
                           SELECT 1 FROM nx_promotion_reward rw
                             LEFT JOIN nx_promotion_device_receipt dr ON dr.obligation_id=rw.obligation_id
                            WHERE rw.reservation_id=r.reservation_id
                              AND (rw.status IN ('CANCELLED','REVERSED') OR dr.device_id IS NOT NULL)
            """;
    String PROMOTION_RESERVED_SLOTS = "COALESCE((" + PROMOTION_RESERVED_AMOUNT + " AND NOT EXISTS ("
            + FULFILLED_PROMOTION_RESERVATION + ")),0) ";
    @Select("""
            SELECT status
              FROM nx_trial_claim
             WHERE user_id = #{userId} AND is_deleted = 0
             ORDER BY id DESC
             LIMIT 1
            """)
    String findTrialState(@Param("userId") Long userId);

    @Select("""
            SELECT COALESCE((
                SELECT two_factor_enabled
                  FROM nx_user_security
                 WHERE user_id = #{userId} AND is_deleted = 0
                 LIMIT 1
            ), 0) = 1
            """)
    boolean twoFactorEnabled(@Param("userId") Long userId);

    @Select("""
            SELECT COALESCE((
                SELECT config_value
                  FROM nx_config_item
                 WHERE config_key = 'growth.phase.current' AND status = 1 AND is_deleted = 0
                 LIMIT 1
            ), 'P1')
            """)
    String currentPhase();

    @Select("SELECT id,sandbox FROM nx_user WHERE id = #{userId} AND status='ACTIVE' AND is_deleted = 0 FOR UPDATE")
    UserLock lockUser(@Param("userId") Long userId);

    @Select("SELECT sandbox FROM nx_user WHERE id = #{userId} AND status='ACTIVE' AND is_deleted = 0 LIMIT 1")
    Integer activeUserEnvironment(@Param("userId") Long userId);

    record UserLock(Long id, boolean sandbox) { }
    record HardwareQuota(String quotaCode, Integer directRefs, BigDecimal monthComputePoints, Integer monthlyQuota,
                         Long usedThisMonth, String unlockMode, Integer status) {
        public HardwareQuota(String quotaCode, Integer directRefs, BigDecimal monthComputePoints, Integer monthlyQuota,
                             long usedThisMonth, String unlockMode, Integer status) {
            this(quotaCode, directRefs, monthComputePoints, monthlyQuota, Long.valueOf(usedThisMonth), unlockMode, status);
        }
    }

    @Select("""
            SELECT COALESCE((
                       SELECT config_value
                         FROM nx_config_item
                        WHERE config_key = 'growth.phase.current' AND status = 1 AND is_deleted = 0
                        LIMIT 1
                   ), 'P1') AS phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) AS accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') AS cohort
              FROM nx_user u
             WHERE u.id = #{userId} AND u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0
             LIMIT 1
            """)
    UserEventAttribution userEventAttribution(@Param("userId") Long userId);

    @Select("""
            SELECT COALESCE((
                       SELECT config_value
                         FROM nx_config_item
                        WHERE config_key = 'growth.phase.current' AND status = 1 AND is_deleted = 0
                        LIMIT 1
                   ), 'P1') AS phase,
                   GREATEST(TIMESTAMPDIFF(MONTH, u.created_at, NOW()), 0) AS accountAgeMonths,
                   DATE_FORMAT(u.created_at, '%x-W%v') AS cohort
              FROM nx_user u
             WHERE u.id = #{userId} AND u.is_deleted = 0 AND u.sandbox=1
               AND UPPER(COALESCE(u.status,'ACTIVE'))='ACTIVE'
             LIMIT 1
            """)
    UserEventAttribution developmentUserEventAttribution(@Param("userId") Long userId);

    String PURCHASE_FACTS = """
            SELECT CAST(COALESCE(NULLIF(REPLACE(UPPER(u.v_rank),'V',''),''),'0') AS UNSIGNED) AS `rank`,
                   (SELECT COUNT(*) FROM nx_team_member tm JOIN nx_user child ON child.id=tm.member_user_id
                     WHERE tm.user_id=u.id AND tm.level=1 AND tm.is_deleted=0 AND child.sandbox=u.sandbox
                       AND child.status='ACTIVE' AND child.is_deleted=0) AS activeDirect,
                   (SELECT COALESCE(SUM(o.compute_points),0) FROM nx_team_member tm JOIN nx_user member
                     ON member.id=tm.member_user_id AND member.sandbox=u.sandbox
                     JOIN nx_order o ON o.user_id=tm.member_user_id AND o.is_deleted=0
                      AND o.payment_status IN ('PAID','CONFIRMED','SUCCESS')
                      AND o.order_status NOT IN ('REFUNDED','CHARGEBACK')
                    WHERE tm.user_id=u.id AND tm.member_user_id<>u.id AND tm.is_deleted=0 AND member.status='ACTIVE' AND member.is_deleted=0) AS teamComputePoints
              FROM nx_user u WHERE u.id=#{userId} AND u.status='ACTIVE' AND u.is_deleted=0 LIMIT 1
            """;
    @Select(PURCHASE_FACTS)
    PurchaseFacts purchaseFacts(@Param("userId") Long userId);

    /** F4b counts active direct sponsors; this is not the V-rank branch counter. */
    @Select("""
            SELECT COUNT(*) FROM nx_user child
              JOIN nx_user owner ON owner.id=#{userId}
               AND owner.status='ACTIVE' AND owner.is_deleted=0
               AND child.sponsor_user_id=owner.id AND child.sandbox=owner.sandbox
             WHERE child.status='ACTIVE' AND child.is_deleted=0
            """)
    int purchaseQuotaActiveDirect(@Param("userId") Long userId);

    /**
     * F4b month_compute_points uses the same versioned month as quota usage.
     * nx_order.paid_at remains a +08 DATETIME; quota usage remains UTC.
     * E1 retains its established accumulated nx_team_member volume definition.
     */
    @Select("""
            WITH RECURSIVE subtree AS (
                SELECT tm.member_user_id, owner.sandbox, 1 AS depth
                  FROM nx_team_member tm
                  JOIN nx_user owner ON owner.id=#{userId}
                   AND owner.status='ACTIVE' AND owner.is_deleted=0
                  JOIN nx_user direct ON direct.id=tm.member_user_id
                   AND direct.sandbox=owner.sandbox AND direct.status='ACTIVE' AND direct.is_deleted=0
                 WHERE tm.user_id=owner.id AND tm.level=1 AND tm.is_deleted=0
                UNION ALL
                SELECT child_member.member_user_id, s.sandbox, s.depth + 1
                  FROM subtree s
                  JOIN nx_team_member child_member ON child_member.user_id=s.member_user_id
                   AND child_member.level=1 AND child_member.is_deleted=0
                  JOIN nx_user child ON child.id=child_member.member_user_id
                   AND child.sandbox=s.sandbox AND child.status='ACTIVE' AND child.is_deleted=0
                 WHERE s.depth < 7
            )
            SELECT COALESCE(SUM(o.compute_points),0)
              FROM subtree s
              LEFT JOIN nx_order o ON o.user_id=s.member_user_id
               AND o.payment_status IN ('PAID','CONFIRMED','SUCCESS')
               AND o.order_status NOT IN ('REFUNDED','CHARGEBACK')
               AND COALESCE(o.paid_at,o.created_at)>=""" + HardwareQuotaPeriod.SQL_MONTH_START_ORDER_STORAGE + """

               AND COALESCE(o.paid_at,o.created_at)<""" + HardwareQuotaPeriod.SQL_NEXT_MONTH_START_ORDER_STORAGE + """

               AND o.is_deleted=0
            """)
    BigDecimal purchaseQuotaMonthlyComputePoints(@Param("userId") Long userId);

    /** All F4b rules tied to this SKU, in settlement lock order, with current versioned Vietnam-month usage. */
    @Select("""
            SELECT t.quota_code AS quotaCode, t.direct_refs AS directRefs,
                   t.month_compute_points AS monthComputePoints, t.monthly_quota AS monthlyQuota,
                   COALESCE(SUM(CASE WHEN u.is_deleted=0 AND UPPER(u.status)='ACTIVE'
                         AND u.occurred_at>=""" + HardwareQuotaPeriod.SQL_MONTH_START_UTC + """

                         AND u.occurred_at<""" + HardwareQuotaPeriod.SQL_NEXT_MONTH_START_UTC + """

                         THEN u.quantity ELSE 0 END),0) AS usedThisMonth,
                   t.unlock_mode AS unlockMode, t.status
              FROM nx_team_hardware_quota_tier t
              LEFT JOIN nx_team_hardware_quota_usage u ON u.quota_tier_id=t.id
             WHERE t.product_no=#{productNo} AND t.is_deleted=0
             GROUP BY t.id,t.quota_code,t.direct_refs,t.month_compute_points,t.monthly_quota,t.unlock_mode,t.status
             ORDER BY t.id ASC
            """)
    List<HardwareQuota> purchaseHardwareQuotas(@Param("productNo") String productNo);

    String ACTIVE_DEVICE_COUNT = """
            SELECT COUNT(1) FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id
             WHERE d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.ownership_status)='OWNED'
               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
            """;

    @Select(ACTIVE_DEVICE_COUNT + " AND COALESCE(u.sandbox,0)=0")
    int activeDeviceCount(@Param("userId") Long userId);

    @Select(ACTIVE_DEVICE_COUNT + " AND u.sandbox=1")
    int developmentActiveDeviceCount(@Param("userId") Long userId);

    /** Current reads are required even when the caller already established a REPEATABLE READ snapshot. */
    @Select(ACTIVE_DEVICE_COUNT + " AND COALESCE(u.sandbox,0)=#{sandbox} FOR SHARE")
    int lockActiveDeviceCount(@Param("userId") Long userId, @Param("sandbox") boolean sandbox);

    @Select("""
            SELECT d.id FROM nx_user_device d
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_channel='ONBOARDING' AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND UPPER(d.device_type) IN ('PHONE','MOBILE') AND UPPER(d.ownership_status)='OWNED'
               AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL AND d.pending_deactivate=0
             FOR UPDATE
            """)
    Long lockOccupiedOnboardingPhone(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    String PRESENT_ORDER_ITEMS = """
            SELECT 1 FROM nx_order_item present_item
             WHERE present_item.order_no=o.order_no AND present_item.is_deleted=0
            """;
    String RESERVED_ORDER_ITEM_QUANTITY = """
            SELECT SUM(order_item.quantity)
              FROM nx_order_item order_item
             WHERE order_item.order_no=o.order_no AND order_item.is_deleted=0
            """;
    String RESERVED_ORDER_HEADER_QUANTITY = """
            ),0)
              ELSE o.quantity END),0) +
            """;
    String RESERVED_ORDER_SOURCE = """
              FROM nx_order o
              JOIN nx_user u ON u.id=o.user_id
             WHERE o.user_id=#{userId} AND o.is_deleted=0
               AND UPPER(o.order_status) IN ('PENDING_PAYMENT','PAID','PROCESSING','PROVISIONING')
               AND (o.inventory_reserved=1 OR UPPER(o.payment_status) IN ('PAID','CONFIRMED','SUCCESS'))
               AND UPPER(COALESCE(o.activation_status,'WAITING_PAYMENT')) NOT IN
                   ('ACTIVATED','REFUNDED','CANCELLED','PROVISIONING_FAILED')
            """;
    String RESERVED_DEVICE_ORDERS = "SELECT COALESCE(SUM(CASE WHEN EXISTS (" + PRESENT_ORDER_ITEMS
            + ") THEN COALESCE((" + RESERVED_ORDER_ITEM_QUANTITY + RESERVED_ORDER_HEADER_QUANTITY
            + PROMOTION_RESERVED_SLOTS + RESERVED_ORDER_SOURCE + EXCLUDE_FULFILLED_LEGACY_TRIAL
            + EXCLUDE_FULFILLED_CAPACITY_KEEP;

    @Select(RESERVED_DEVICE_ORDERS + " AND COALESCE(u.sandbox,0)=0")
    int reservedDeviceOrderCount(@Param("userId") Long userId);

    @Select(RESERVED_DEVICE_ORDERS + " AND u.sandbox=1")
    int developmentReservedDeviceOrderCount(@Param("userId") Long userId);

    // Lock every nested query block: an outer locking SELECT does not refresh its scalar/EXISTS subqueries.
    String LOCK_RESERVED_DEVICE_ORDERS = "SELECT COALESCE(SUM(CASE WHEN EXISTS (" + PRESENT_ORDER_ITEMS + " FOR SHARE"
            + ") THEN COALESCE((" + RESERVED_ORDER_ITEM_QUANTITY + " FOR SHARE" + RESERVED_ORDER_HEADER_QUANTITY
            + "COALESCE((" + LOCK_PROMOTION_RESERVED_AMOUNT + " AND NOT EXISTS ("
            + FULFILLED_PROMOTION_RESERVATION + " FOR SHARE) FOR SHARE),0) "
            + RESERVED_ORDER_SOURCE + " AND NOT EXISTS (" + FULFILLED_LEGACY_TRIAL + " FOR SHARE) "
            + LOCK_EXCLUDE_FULFILLED_CAPACITY_KEEP;

    @Select(LOCK_RESERVED_DEVICE_ORDERS + " AND COALESCE(u.sandbox,0)=#{sandbox} FOR SHARE")
    int lockReservedDeviceOrderCount(@Param("userId") Long userId, @Param("sandbox") boolean sandbox);

    /** Caller holds the owner lock; all components must read the same current committed state. */
    default long lockOccupiedDeviceSlotCount(Long userId, boolean sandbox) {
        return (long) lockActiveDeviceCount(userId, sandbox)
                + lockReservedDeviceOrderCount(userId, sandbox)
                + (sandbox ? 0 : lockReservedTrialSlotCount(userId));
    }

    @Select("SELECT 6")
    int deviceSlotCap();

    @Select("SELECT 6")
    int lockDeviceSlotCap();

    @Update("""
            UPDATE nx_user_device
               SET status = 'ACTIVE', activated_at = COALESCE(activated_at, NOW()), deactivated_at = NULL,
                   row_version = row_version + 1, updated_at = NOW()
             WHERE id = #{deviceId} AND user_id = #{userId} AND is_deleted = 0
               AND UPPER(ownership_status) = 'OWNED' AND UPPER(status) <> 'ACTIVE'
               AND UPPER(TRIM(status)) NOT IN ('RECYCLED', 'RETIRED')
               AND row_version = #{expectedVersion}
               AND EXISTS (SELECT 1 FROM nx_user u
                            WHERE u.id = #{userId} AND COALESCE(u.sandbox,0)=0)
               AND (SELECT active_count FROM (
                    SELECT COUNT(1) AS active_count
                      FROM nx_user_device d
                      JOIN nx_user u ON u.id = d.user_id AND COALESCE(u.sandbox,0)=0
                     WHERE d.user_id = #{userId} AND d.is_deleted = 0
                       AND UPPER(d.ownership_status) = 'OWNED'
                       AND UPPER(d.status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
                       AND d.source_environment='PRODUCTION' AND d.run_id=''
                       AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               ) active_snapshot) < LEAST(6, #{slotCap})
            """)
    int activateOwnedDeviceCas(@Param("userId") Long userId,
                               @Param("deviceId") Long deviceId,
                               @Param("expectedVersion") Long expectedVersion,
                               @Param("slotCap") Integer slotCap);

    @Select("""
            SELECT d.id, d.user_id AS userId, d.instance_no AS instanceNo, d.status,
                   d.ownership_status AS ownershipStatus, d.row_version AS rowVersion,
                   d.pending_deactivate AS pendingDeactivate,d.device_type AS deviceType,
                   d.activated_at AS activatedAt,d.deactivated_at AS deactivatedAt,d.source_channel AS sourceChannel
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND COALESCE(u.sandbox,0)=0
             WHERE d.id = #{deviceId} AND d.is_deleted = 0
             LIMIT 1
             FOR UPDATE
            """)
    UserDeviceCommandRow lockDeviceForUserCommand(@Param("deviceId") Long deviceId);

    String ACTIVE_CANONICAL_COMPUTE_TASK = """
            t.is_deleted=0 AND UPPER(t.status) IN ('CLAIMED','RUNNING')
            AND (t.source_environment='PRODUCTION' OR NULLIF(TRIM(t.source_environment),'') IS NULL)
            """;

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_compute_task t
             WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId}
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=#{userId} AND COALESCE(u.sandbox,0)=0)
               AND
            """ + ACTIVE_CANONICAL_COMPUTE_TASK + ")")
    boolean hasActiveTask(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_test_cloud_request r WHERE owner_id=#{userId} AND device_id=#{deviceId} AND state IN ('PROCESSING','UNKNOWN') AND NOT EXISTS ("
            +ffdd.opsconsole.device.mapper.LegacyZeroCreditResolutionSql.RESOLVED_REQUEST+"))")
    boolean hasUnresolvedComputeV1Request(@Param("userId") long userId,@Param("deviceId") long deviceId);

    @Update("""
            UPDATE nx_test_cloud_request r
            SET r.state='ROLLED_BACK',r.recovery_used=1,r.recovery_token=NULL,
                r.response_json=JSON_OBJECT('reason','DEVICE_RECYCLED'),r.updated_at=NOW(6)
            WHERE r.owner_id=#{userId} AND r.device_id=#{deviceId}
              AND BINARY r.instance_no=BINARY #{instanceNo} AND r.state IN ('PROCESSING','UNKNOWN')
              AND NOT EXISTS (""" + ffdd.opsconsole.device.mapper.LegacyZeroCreditResolutionSql.RESOLVED_REQUEST + """
              )
              AND ((r.operation='NEXT' AND r.task_no IS NULL) OR EXISTS (
                SELECT 1 FROM nx_compute_task t
                WHERE t.task_no=r.task_no AND BINARY t.task_no=BINARY r.task_no
                  AND t.user_id=r.owner_id AND t.user_device_id=r.device_id
                  AND BINARY t.task_config_id=BINARY r.task_config_id
                  AND t.is_deleted=0 AND t.source_environment='PRODUCTION'
                  AND t.task_no NOT LIKE 'CV2-%' AND t.task_no NOT LIKE 'SIM-%'
                  AND t.completed_at IS NULL AND t.status IN ('CLAIMED','RUNNING','CANCELLED','EXPIRED')
            """ + AppTaskAssignmentMapper.NO_ASSIGNMENT_SETTLEMENT_EVIDENCE + "))")
    int cancelUnresolvedComputeV1Requests(@Param("userId") long userId,@Param("deviceId") long deviceId,
                                         @Param("instanceNo") String instanceNo);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_compute_task t WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId} AND "
            + ACTIVE_CANONICAL_COMPUTE_TASK + " AND t.task_no NOT LIKE 'CV2-%')")
    boolean hasActiveComputeV1Task(@Param("userId") long userId,@Param("deviceId") long deviceId);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_compute_v2_event WHERE user_id=#{userId} AND user_device_id=#{deviceId} AND task_no=#{taskNo} AND generation=#{generation} AND deployment_scope=#{scope} AND kind='EXITED')")
    boolean hasComputeV2Exit(@Param("userId") long userId,@Param("deviceId") long deviceId,@Param("taskNo") String taskNo,@Param("generation") long generation,@Param("scope") String scope);

    @Select("SELECT task_no taskNo,generation FROM nx_compute_v2_event WHERE deployment_scope=#{scope} AND user_device_id=#{deviceId} AND user_id=#{userId} AND kind='EXITED' ORDER BY generation DESC LIMIT 1")
    ComputeV2Exit lastComputeV2Exit(@Param("userId") long userId,@Param("deviceId") long deviceId,@Param("scope") String scope);
    record ComputeV2Exit(String taskNo,long generation) {}

    @Select("SELECT id deviceId,user_id userId FROM nx_user_device WHERE id>#{afterId} AND source_environment='PRODUCTION' AND run_id='' AND pending_deactivate=1 AND is_deleted=0 AND ownership_status='OWNED' ORDER BY id LIMIT #{limit}")
    List<ComputeV2PendingDevice> pendingComputeV2Deactivations(@Param("afterId") long afterId,@Param("limit") int limit);
    record ComputeV2PendingDevice(long deviceId,long userId) {}

    @Select("""
            SELECT t.task_no
              FROM nx_user_device d
              JOIN nx_device_slot_replacement r ON r.user_id=d.user_id AND r.old_device_id=d.id
              JOIN nx_phone_binding b ON b.user_id=d.user_id AND b.user_device_id=d.id
                    AND b.source_environment='PRODUCTION' AND b.run_id=''
              JOIN nx_compute_task t ON t.user_id=d.user_id AND t.user_device_id=d.id
             WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
               AND d.source_channel='ONBOARDING' AND d.source_environment='PRODUCTION' AND d.run_id=''
               AND d.ownership_status='OWNED' AND UPPER(d.device_type) IN ('MOBILE','PHONE')
               AND d.pending_deactivate=1 AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND t.source_environment='PRODUCTION' AND t.is_deleted=0 AND t.task_no LIKE 'CTA-%'
               AND t.status='CANCELLED' AND t.last_error='PHONE_REPLACED' AND t.updated_at>=d.activated_at
             ORDER BY t.id DESC LIMIT 1
            """)
    String cancelledPendingSlotPhoneTask(@Param("userId") long userId, @Param("deviceId") long deviceId);

    @Update("""
        UPDATE nx_user_device d SET status='DEACTIVATED',activated_at=NULL,deactivated_at=NOW(),
            pending_deactivate=0,row_version=row_version+1,updated_at=NOW()
        WHERE d.id=#{deviceId} AND d.user_id=#{userId} AND d.is_deleted=0
            AND d.source_environment='PRODUCTION' AND d.run_id='' AND d.ownership_status='OWNED'
            AND d.status IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE') AND d.pending_deactivate=1
            AND d.activated_at IS NOT NULL AND d.row_version=#{expectedVersion}
            AND NOT EXISTS(SELECT 1 FROM nx_compute_task t WHERE t.user_id=#{userId} AND t.user_device_id=#{deviceId}
                AND
        """ + ACTIVE_CANONICAL_COMPUTE_TASK + """
                AND t.task_no NOT LIKE 'CV2-%')
            AND NOT EXISTS(SELECT 1 FROM nx_simulated_device_runtime s WHERE s.user_device_id=d.id
                AND s.current_task_no IS NOT NULL)
            AND NOT EXISTS(SELECT 1 FROM nx_test_cloud_request r WHERE r.owner_id=#{userId} AND r.device_id=#{deviceId}
                AND r.state IN ('PROCESSING','UNKNOWN') AND NOT EXISTS (
        """+ffdd.opsconsole.device.mapper.LegacyZeroCreditResolutionSql.RESOLVED_REQUEST+"))")
    int deactivatePendingComputeV2Device(@Param("userId") long userId,@Param("deviceId") long deviceId,@Param("expectedVersion") Long expectedVersion);

    @Update("""
            UPDATE nx_user_device SET pending_deactivate=1,updated_at=NOW()
             WHERE id=#{deviceId} AND user_id=#{userId} AND is_deleted=0
               AND UPPER(ownership_status)='OWNED' AND UPPER(status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND activated_at IS NOT NULL
               AND pending_deactivate=0 AND row_version=#{expectedVersion}
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=#{userId} AND COALESCE(u.sandbox,0)=0)
            """)
    int markDevicePendingDeactivate(@Param("userId") Long userId, @Param("deviceId") Long deviceId,
                                    @Param("expectedVersion") Long expectedVersion);

    @Update("""
            UPDATE nx_user_device SET status='DEACTIVATED',activated_at=NULL,deactivated_at=NOW(),
                   pending_deactivate=0,row_version=row_version+1,updated_at=NOW()
             WHERE id=#{deviceId} AND user_id=#{userId} AND is_deleted=0
               AND UPPER(ownership_status)='OWNED' AND UPPER(status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND activated_at IS NOT NULL
               AND pending_deactivate=1
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=#{userId} AND COALESCE(u.sandbox,0)=0)
            """)
    int deactivatePendingDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_user_device
               SET status = 'DEACTIVATED', activated_at = NULL, deactivated_at = NOW(),
                   pending_deactivate = 0, row_version = row_version + 1, updated_at = NOW()
             WHERE id = #{deviceId} AND user_id = #{userId} AND is_deleted = 0
               AND UPPER(ownership_status) = 'OWNED' AND UPPER(status) IN ('ACTIVE','ONLINE','BUSY','RUNNING','OFFLINE')
               AND activated_at IS NOT NULL
               AND row_version = #{expectedVersion}
               AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=#{userId} AND COALESCE(u.sandbox,0)=0)
            """)
    int deactivateOwnedDeviceCas(@Param("userId") Long userId,
                                 @Param("deviceId") Long deviceId,
                                 @Param("expectedVersion") Long expectedVersion);

    @Update("""
            UPDATE nx_compute_task t
              JOIN nx_user_device d ON d.id = t.user_device_id AND d.user_id = t.user_id
              JOIN nx_user u ON u.id = d.user_id AND u.sandbox = 0 AND u.is_deleted = 0
               SET t.status = 'CANCELLED', t.proof_consumed_at = NOW(), t.updated_at = NOW()
             WHERE t.user_id = #{userId} AND t.user_device_id = #{deviceId} AND t.is_deleted = 0
               AND t.source_environment = 'PRODUCTION' AND UPPER(t.status) IN ('CLAIMED','RUNNING')
               AND t.task_no NOT LIKE 'CV2-%'
               AND d.source_environment = 'PRODUCTION' AND d.run_id = '' AND d.is_deleted = 0
               AND UPPER(d.ownership_status) = 'OWNED' AND UPPER(d.status) = 'DEACTIVATED'
            """)
    int cancelActiveDeviceTasks(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_compute_task t
              JOIN nx_user_device d ON d.id = t.user_device_id AND d.user_id = t.user_id
              JOIN nx_user u ON u.id = d.user_id AND u.sandbox = 0 AND u.is_deleted = 0
               SET t.status = 'CANCELLED', t.proof_consumed_at = NOW(), t.updated_at = NOW()
             WHERE t.user_id = #{userId} AND t.user_device_id = #{deviceId} AND t.is_deleted = 0
               AND t.source_environment = 'PRODUCTION' AND UPPER(t.status) IN ('CLAIMED','RUNNING')
               AND t.task_no NOT LIKE 'CV2-%' AND t.task_no NOT LIKE 'SIM-%'
               AND d.source_environment = 'PRODUCTION' AND d.run_id = '' AND d.is_deleted = 0
               AND UPPER(d.ownership_status) = 'OWNED' AND UPPER(d.status) = 'RECYCLED'
            """ + AppTaskAssignmentMapper.NO_ASSIGNMENT_SETTLEMENT_EVIDENCE)
    int cancelActiveRecycledDeviceTasks(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_user_device_runtime
               SET online_status = 'OFFLINE',
                   paused_reason = CASE WHEN NULLIF(TRIM(paused_reason),'') IS NULL
                                        THEN 'USER_DEACTIVATED' ELSE paused_reason END,
                   active_task_no = NULL, updated_at = NOW()
             WHERE user_device_id = #{deviceId} AND is_deleted = 0
               AND EXISTS (SELECT 1 FROM nx_user_device d JOIN nx_user u ON u.id=d.user_id
                            WHERE d.id=#{deviceId} AND COALESCE(u.sandbox,0)=0)
            """)
    int markDeviceRuntimeDeactivated(@Param("deviceId") Long deviceId);

    @Update("""
            UPDATE nx_user_device_runtime r
              JOIN nx_user_device d ON d.id = r.user_device_id
              JOIN nx_user u ON u.id = d.user_id
               SET r.online_status = 'ONLINE', r.paused_reason = NULL, r.updated_at = NOW()
             WHERE d.id = #{deviceId} AND d.user_id = #{userId}
               AND d.is_deleted = 0 AND r.is_deleted = 0 AND u.is_deleted = 0
               AND COALESCE(u.sandbox,0) = 0
               AND UPPER(d.ownership_status) = 'OWNED' AND UPPER(d.status) = 'ACTIVE'
               AND d.activated_at IS NOT NULL AND d.deactivated_at IS NULL
               AND UPPER(COALESCE(d.device_type,'')) NOT IN ('PHONE','MOBILE')
               AND (BINARY r.paused_reason = BINARY 'USER_DEACTIVATED'
                    OR BINARY r.paused_reason = BINARY 'deactivate')
            """)
    int resumeUserDeactivatedRuntime(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    String RESTORED_INVENTORY_RECYCLE_PAUSE = """
             FROM nx_user_device_runtime r
             JOIN nx_user_device d ON d.id = r.user_device_id
             WHERE d.id = #{deviceId} AND d.user_id = #{userId} AND d.is_deleted = 0
               AND d.ownership_status = 'OWNED' AND d.source_environment = 'PRODUCTION' AND d.run_id = ''
               AND UPPER(d.device_type) NOT IN ('PHONE','MOBILE')
               AND LOWER(COALESCE(d.product_code,'')) NOT IN ('phone','mobile')
               AND UPPER(COALESCE(d.product_tier,'')) NOT IN ('PHONE','MOBILE')
               AND r.is_deleted = 0 AND UPPER(TRIM(r.paused_reason)) = 'RECYCLE'
            """;

    @Select("SELECT EXISTS(SELECT 1 " + RESTORED_INVENTORY_RECYCLE_PAUSE + " FOR UPDATE)")
    boolean hasRestoredInventoryRecyclePause(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Update("UPDATE nx_user_device_runtime r JOIN nx_user_device d ON d.id = r.user_device_id"
            + " SET r.paused_reason = NULL, r.updated_at = NOW()"
            + " WHERE d.id = #{deviceId} AND d.user_id = #{userId} AND d.status = 'ACTIVE'"
            + " AND r.is_deleted = 0 AND UPPER(TRIM(r.paused_reason)) = 'RECYCLE'")
    int clearRestoredInventoryRecyclePause(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Select("""
            SELECT config_key AS configKey, config_value AS configValue
              FROM nx_compute_e3_config
             WHERE config_key IN (
                   'capacityBand1DeltaPct','capacityBand2DeltaPct','capacityBand3DeltaPct',
                   'stageEarlyEnd','stageMidEnd','cycleMonths','capacityFloorPct','capacitySubsidyDays',
                   'capacityApplyToPhone','capacityApplyToCloudShare','capacityApplyToPcGpu',
                   'capacityApplyToS1','capacityApplyToPro','capacityApplyToProV2',
                   'capacityApplyToRackP1','capacityApplyToRackP2',
                   'taskLockS1','taskLockPro','taskLockRack')
               AND is_deleted = 0
             ORDER BY config_key
            """)
    List<E3CapacityConfig> e3CapacityConfig();

    @Select("""
            SELECT COALESCE(SUM(daily_usdt), 0) AS dailyUsdt,
                   COALESCE(SUM(daily_nex), 0) AS dailyNex
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND COALESCE(u.sandbox,0)=0
             WHERE d.user_id = #{userId} AND d.is_deleted = 0
               AND UPPER(d.status) = 'ACTIVE'
            """)
    DeviceEarnings deviceEarnings(@Param("userId") Long userId);

    @Select("""
            SELECT r.user_device_id AS deviceId,
                   COALESCE(SUM(r.reward_usdt), 0) AS todayEarningsUsdt,
                   COALESCE(SUM(r.reward_nex), 0) AS todayEarningsNex
              FROM nx_visible_compute_receipt r
              JOIN nx_user u ON u.id=r.user_id AND COALESCE(u.sandbox,0)=0
             WHERE r.user_id = #{userId} AND r.is_deleted = 0
               AND COALESCE(r.source_environment, 'PRODUCTION') = 'PRODUCTION'
               AND UPPER(r.earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
               AND r.completed_at >= #{start}
               AND r.completed_at < #{end}
             GROUP BY r.user_device_id
            """)
    List<DeviceRealizedToday> realizedToday(
            @Param("userId") Long userId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end);

    // Returned trials leave the fleet, but today's posted earnings still belong to the user.
    @Select("""
            SELECT device_id AS deviceId, claimed_at AS startedAt, trial_ends_at AS endsAt,
                   ended_at AS endedAt, daily_uvt AS dailyUvt
              FROM nx_gift_code_claim
             WHERE user_id=#{userId} AND device_id IS NOT NULL
               AND (ended_at IS NULL OR ended_at>=#{dayStart})
            """)
    List<GiftTrial> giftTrialsForDay(@Param("userId") Long userId, @Param("dayStart") LocalDateTime dayStart);

    record GiftTrial(Long deviceId, LocalDateTime startedAt, LocalDateTime endsAt,
                     LocalDateTime endedAt, BigDecimal dailyUvt) { }

    @Select("""
            SELECT COUNT(*)
              FROM nx_user u
             WHERE u.id = #{userId}
               AND REPLACE(TRIM(COALESCE(u.country_code, '')), '+', '') = REPLACE(#{countryCode}, '+', '')
               AND u.phone = #{phone}
               AND u.sandbox = 1
               AND UPPER(COALESCE(u.status, 'ACTIVE')) = 'ACTIVE'
               AND u.is_deleted = 0
            """)
    int developmentUserScope(
            @Param("userId") Long userId,
            @Param("countryCode") String countryCode,
            @Param("phone") String phone);

    @Select("""
            SELECT w.usdt_available AS usdtAvailable,
                   w.nex_available AS nexAvailable,
                   u.created_at AS joinedAt
              FROM nx_user u
              JOIN nx_user_wallet w ON w.user_id = u.id AND w.is_deleted = 0
             WHERE u.id = #{userId}
               AND u.sandbox = 1
               AND UPPER(COALESCE(u.status, 'ACTIVE')) = 'ACTIVE'
               AND u.is_deleted = 0
             LIMIT 1
            """)
    UserCanonicalProfile developmentUserCanonicalProfile(@Param("userId") Long userId);

    @Select("""
            SELECT d.id,
                   d.instance_no AS instanceNo,
                   d.name,
                   d.device_type AS deviceType,
                   d.product_code AS productCode,
                   d.status,
                   CASE
                     WHEN UPPER(TRIM(COALESCE(runtime.online_status, ''))) = 'ONLINE' THEN 'ONLINE'
                     WHEN UPPER(TRIM(COALESCE(runtime.online_status, ''))) IN ('OFFLINE','ERROR','ABNORMAL','LOST') THEN 'OFFLINE'
                     ELSE 'UNKNOWN'
                   END AS runtimeStatus,
                   d.row_version AS rowVersion,
                   d.pending_deactivate AS pendingDeactivate,
                   d.activated_at AS activatedAt,
                   d.deactivated_at AS deactivatedAt,
                   d.purchased_at AS purchasedAt,
                   CASE WHEN p.monthly_target_usdt IS NOT NULL THEN ROUND(p.monthly_target_usdt/30,6) ELSE d.daily_usdt END AS dailyUsdt,
                   d.daily_nex AS dailyNex,
                   d.gpu_model AS gpuModel,
                   d.vram_total_gb AS vramTotalGb,
                   d.base_power_w AS basePowerW,
                   d.dc_location AS location,
                   CASE WHEN UPPER(COALESCE(d.source_channel,'')) IN ('PROMOTION_GIFT','GIFT_CODE_TRIAL') THEN 0
                        ELSE COALESCE(NULLIF(CASE WHEN o.quantity > 0 THEN o.amount_usdt / o.quantity END, 0),
                                      NULLIF(d.price_usdt_snapshot, 0), p.price_usdt, 0)
                   END AS actualPaidUsdt,
                   COALESCE((SELECT SUM(r.reward_usdt)
                              FROM nx_visible_compute_receipt r
                              WHERE r.user_device_id = d.id AND r.is_deleted = 0
                                AND COALESCE(r.source_environment, 'PRODUCTION') = 'PRODUCTION'
                                AND UPPER(r.earning_status) IN
                                    ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')), 0) AS cumulativeOutputUsdt,
                   d.hashrate AS hashrate,d.source_channel AS sourceChannel,d.product_tier AS productTier,p.monthly_target_usdt AS monthlyTargetUsdt,d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id = d.user_id
                            AND u.sandbox = 1
                            AND UPPER(COALESCE(u.status, 'ACTIVE')) = 'ACTIVE'
                            AND u.is_deleted = 0
              LEFT JOIN nx_user_device_runtime runtime
                ON runtime.user_device_id = d.id AND runtime.is_deleted = 0
              LEFT JOIN nx_product p
                ON p.id = d.product_id
              LEFT JOIN nx_order o
                ON o.order_no = d.source_order_no AND o.user_id = d.user_id
               AND o.payment_status = 'PAID' AND o.is_deleted = 0
             WHERE d.user_id = #{userId}
               AND d.is_deleted = 0
               AND UPPER(d.ownership_status) = 'OWNED'
               AND UPPER(COALESCE(d.source_environment, '')) = 'PRODUCTION'
               AND COALESCE(d.run_id, '') = ''
             ORDER BY d.purchased_at ASC, d.id ASC
            """)
    List<OwnedDevice> developmentOwnedDevices(@Param("userId") Long userId);

    @Select("""
            SELECT r.user_device_id AS deviceId,
                   COALESCE(SUM(r.reward_usdt), 0) AS todayEarningsUsdt,
                   COALESCE(SUM(r.reward_nex), 0) AS todayEarningsNex
              FROM nx_visible_compute_receipt r
              JOIN nx_user u ON u.id = r.user_id
                            AND u.sandbox = 1
                            AND UPPER(COALESCE(u.status, 'ACTIVE')) = 'ACTIVE'
                            AND u.is_deleted = 0
             WHERE r.user_id = #{userId}
               AND r.is_deleted = 0
               AND r.source_environment = 'PRODUCTION'
               AND r.earning_status IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
               AND r.completed_at >= #{start}
               AND r.completed_at < #{end}
             GROUP BY r.user_device_id
            """)
    List<DeviceRealizedToday> developmentRealizedToday(
            @Param("userId") Long userId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end);

    @Select("""
            SELECT w.usdt_available AS usdtAvailable,
                   w.nex_available AS nexAvailable,
                   u.created_at AS joinedAt
              FROM nx_user u
              JOIN nx_user_wallet w ON w.user_id = u.id AND w.is_deleted = 0
             WHERE u.id = #{userId} AND u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0
             LIMIT 1
            """)
    UserCanonicalProfile userCanonicalProfile(@Param("userId") Long userId);

    // E5 and App fleet reads share the 10-minute heartbeat window; task readiness keeps its 120-second lease.
    @Select("""
            SELECT d.id,
                   d.instance_no AS instanceNo,
                   d.name,
                   d.device_type AS deviceType,
                   d.product_code AS productCode,
                   d.status,
                   CASE
                     WHEN UPPER(TRIM(COALESCE(runtime.online_status, ''))) = 'ONLINE'
                          AND runtime.heartbeat_at BETWEEN DATE_SUB(NOW(6), INTERVAL 10 MINUTE) AND NOW(6) THEN 'ONLINE'
                     WHEN UPPER(TRIM(COALESCE(runtime.online_status, ''))) IN ('ONLINE','OFFLINE','ERROR','ABNORMAL','LOST') THEN 'OFFLINE'
                     ELSE 'UNKNOWN'
                   END AS runtimeStatus,
                   d.row_version AS rowVersion,
                   d.pending_deactivate AS pendingDeactivate,
                   d.activated_at AS activatedAt,
                   d.deactivated_at AS deactivatedAt,
                   d.purchased_at AS purchasedAt,
                   CASE WHEN p.monthly_target_usdt IS NOT NULL THEN ROUND(p.monthly_target_usdt/30,6) ELSE d.daily_usdt END AS dailyUsdt,
                   d.daily_nex AS dailyNex,
                   d.gpu_model AS gpuModel,
                   d.vram_total_gb AS vramTotalGb,
                   d.base_power_w AS basePowerW,
                   d.dc_location AS location,
                   CASE WHEN UPPER(COALESCE(d.source_channel,'')) IN ('PROMOTION_GIFT','GIFT_CODE_TRIAL') THEN 0
                        ELSE COALESCE(NULLIF(CASE WHEN o.quantity > 0 THEN o.amount_usdt / o.quantity END, 0),
                                      NULLIF(d.price_usdt_snapshot, 0), p.price_usdt, 0)
                   END AS actualPaidUsdt,
                   COALESCE(output.totalUsdt, 0) AS cumulativeOutputUsdt,
                   d.hashrate AS hashrate,d.source_channel AS sourceChannel,d.product_tier AS productTier,p.monthly_target_usdt AS monthlyTargetUsdt,d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND COALESCE(u.sandbox,0)=0
              LEFT JOIN nx_user_device_runtime runtime
                ON runtime.user_device_id = d.id AND runtime.is_deleted = 0
              LEFT JOIN (
                SELECT r.user_device_id, SUM(r.reward_usdt) AS totalUsdt
                  FROM nx_visible_compute_receipt r
                  JOIN nx_user_device owned ON owned.id = r.user_device_id
                                           AND owned.user_id = #{userId} AND owned.is_deleted = 0
                                           AND UPPER(owned.ownership_status) = 'OWNED'
                 WHERE r.is_deleted = 0 AND r.source_environment = 'PRODUCTION'
                   AND r.earning_status IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
                 GROUP BY r.user_device_id
              ) output ON output.user_device_id = d.id
              LEFT JOIN nx_product p
                ON p.id = d.product_id
              LEFT JOIN nx_order o
                ON o.order_no = d.source_order_no AND o.user_id = d.user_id
               AND o.payment_status = 'PAID' AND o.is_deleted = 0
             WHERE d.user_id = #{userId} AND d.is_deleted = 0
               AND UPPER(d.ownership_status) = 'OWNED'
             ORDER BY d.purchased_at ASC, d.id ASC
            """)
    List<OwnedDevice> ownedDevices(@Param("userId") Long userId);

    @Select("""
            SELECT 0 AS usdtAvailable,0 AS nexAvailable,u.created_at AS joinedAt
              FROM nx_user u
             WHERE u.id=#{userId} AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=1
             LIMIT 1
            """)
    UserCanonicalProfile sandboxUserCanonicalProfile(@Param("userId") Long userId);

    @Select("""
            SELECT d.id,d.instance_no AS instanceNo,d.name,d.device_type AS deviceType,
                   d.product_code AS productCode,d.status,'UNKNOWN' AS runtimeStatus,d.row_version AS rowVersion,
                   d.pending_deactivate AS pendingDeactivate,d.activated_at AS activatedAt,
                   d.deactivated_at AS deactivatedAt,
                   d.purchased_at AS purchasedAt,CASE WHEN p.monthly_target_usdt IS NOT NULL THEN ROUND(p.monthly_target_usdt/30,6) ELSE d.daily_usdt END AS dailyUsdt,
                   d.daily_nex AS dailyNex,
                   d.gpu_model AS gpuModel,d.vram_total_gb AS vramTotalGb,d.base_power_w AS basePowerW,
                   d.dc_location AS location,0 AS actualPaidUsdt,0 AS cumulativeOutputUsdt,
                   d.hashrate AS hashrate,d.source_channel AS sourceChannel,d.product_tier AS productTier,p.monthly_target_usdt AS monthlyTargetUsdt,d.series_code AS seriesCode
              FROM nx_user_device d
              JOIN nx_user u ON u.id=d.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=1
              LEFT JOIN nx_commerce_sandbox_catalog p ON p.product_no=d.product_code AND p.run_id=#{runId} AND p.is_deleted=0
             WHERE d.user_id=#{userId} AND d.source_environment='SANDBOX' AND d.run_id=#{runId}
               AND d.is_deleted=0 AND UPPER(d.ownership_status)='OWNED'
             ORDER BY d.purchased_at,d.id
            """)
    List<OwnedDevice> sandboxOwnedDevices(@Param("userId") Long userId, @Param("runId") String runId);

    @Update("""
            CREATE TABLE IF NOT EXISTS nx_user_otp_challenge (
              id BIGINT AUTO_INCREMENT PRIMARY KEY,
              challenge_no VARCHAR(96) NOT NULL,
              user_id BIGINT NOT NULL,
              code_hash CHAR(64) NOT NULL,
              expires_at DATETIME NOT NULL,
              attempts INT NOT NULL DEFAULT 0,
              consumed_at DATETIME NULL,
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
              is_deleted TINYINT NOT NULL DEFAULT 0,
              UNIQUE KEY uk_user_otp_challenge_no (challenge_no),
              KEY idx_user_otp_active (user_id, expires_at, consumed_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """)
    void createOtpChallengeTable();

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at = NOW(), attempts = attempts + 1, updated_at = NOW()
             WHERE challenge_no = #{challengeNo} AND user_id = #{userId}
               AND code_hash = SHA2(CONCAT(#{code}, ':', challenge_no), 256)
               AND consumed_at IS NULL AND expires_at >= NOW() AND attempts < 5 AND is_deleted = 0
            """)
    int consumeValidOtp(@Param("userId") Long userId,
                        @Param("challengeNo") String challengeNo,
                        @Param("code") String code);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET attempts = attempts + 1, updated_at = NOW()
             WHERE challenge_no = #{challengeNo} AND user_id = #{userId}
               AND consumed_at IS NULL AND expires_at >= NOW() AND attempts < 5 AND is_deleted = 0
            """)
    int incrementOtpFailure(@Param("userId") Long userId, @Param("challengeNo") String challengeNo);

    @Select("""
            SELECT p.id, p.product_no AS productNo, p.price_usdt AS priceUsdt, p.stock,
                   p.unlock_phase AS unlockPhase,
                   (SELECT s.purchase_gate_json FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS purchaseGateJson,
                   p.product_type AS productType, p.inventory_mode AS inventoryMode,
                   p.gpu_model AS gpuModel, p.vram_total_gb AS vramTotalGb,
                   (SELECT s.power_text FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS power,
                   (SELECT s.datacenter FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS datacenter
              FROM nx_product p
             WHERE p.is_deleted = 0
               AND (#{productId} IS NULL OR p.id=#{productId})
               AND (#{productNo} IS NULL OR p.product_no=#{productNo})
               AND UPPER(p.status) IN ('ACTIVE', 'ON_SALE')
               AND COALESCE(p.store_visible, 1) = 1
               AND p.price_usdt > 0 AND (p.inventory_mode='UNLIMITED' OR p.stock >= 1)
             LIMIT 1 FOR UPDATE
            """)
    ProductStock lockProduct(@Param("productId") Long productId, @Param("productNo") String productNo);

    @Select("""
            SELECT p.id, p.product_no AS productNo, p.price_usdt AS priceUsdt, p.stock,
                   p.unlock_phase AS unlockPhase,
                   (SELECT s.purchase_gate_json FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS purchaseGateJson,
                   p.product_type AS productType, p.inventory_mode AS inventoryMode,
                   p.gpu_model AS gpuModel, p.vram_total_gb AS vramTotalGb,
                   (SELECT s.power_text FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS power,
                   (SELECT s.datacenter FROM nx_admin_device_sku s
                     WHERE s.sku_id=p.product_no AND s.is_deleted=0 LIMIT 1) AS datacenter
              FROM nx_product p
             WHERE p.is_deleted=0
               AND ((#{productId} IS NOT NULL AND p.id=#{productId})
                 OR (#{productNo} IS NOT NULL AND p.product_no=#{productNo}))
               AND UPPER(p.status) IN ('ACTIVE','ON_SALE')
               AND COALESCE(p.store_visible,1)=1 AND p.price_usdt>0
               AND (p.inventory_mode='UNLIMITED' OR p.stock>=1)
             LIMIT 1
            """)
    ProductStock findPurchasableProduct(@Param("productId") Long productId,
                                        @Param("productNo") String productNo);

    @Select("SELECT UNIX_TIMESTAMP(TIMESTAMPADD(MINUTE,#{ttlMinutes},created_at)) FROM nx_order WHERE order_no=#{orderNo} AND is_deleted=0")
    Long orderDeadlineEpoch(@Param("orderNo") String orderNo, @Param("ttlMinutes") Integer ttlMinutes);

    @Select("""
            <script>
            SELECT p.id, p.product_no AS productNo, p.price_usdt AS priceUsdt, p.stock,
                   p.unlock_phase AS unlockPhase,
                   s.purchase_gate_json AS purchaseGateJson,
                   p.product_type AS productType, p.inventory_mode AS inventoryMode,
                   p.gpu_model AS gpuModel, p.vram_total_gb AS vramTotalGb,
                   s.power_text AS power, s.datacenter AS datacenter
              FROM nx_product p
              LEFT JOIN nx_admin_device_sku s ON s.sku_id=p.product_no AND s.is_deleted=0
             WHERE p.is_deleted=0
               AND p.product_no IN
               <foreach item="productNo" collection="productNos" open="(" separator="," close=")">
                 #{productNo}
               </foreach>
               AND UPPER(p.status) IN ('ACTIVE','ON_SALE')
               AND COALESCE(p.store_visible,1)=1 AND p.price_usdt&gt;0
               AND (p.inventory_mode='UNLIMITED' OR p.stock&gt;=1)
             ORDER BY p.id
            </script>
            """)
    List<ProductStock> findPurchasableProducts(@Param("productNos") List<String> productNos);

    @Select("""
            SELECT p.product_no FROM nx_product p
             WHERE p.product_no=#{productNo} AND p.is_deleted=0
               AND UPPER(p.status) IN ('ACTIVE','ON_SALE')
               AND COALESCE(p.store_visible,1)=1 AND p.price_usdt>0
               AND UPPER(p.product_type) IN ('DEVICE','SERVER')
               AND p.inventory_mode='FINITE' AND p.stock<=0
             LIMIT 1
            """)
    String findOutOfStockStorefrontProductNo(@Param("productNo") String productNo);

    /** Store detail observation may read an exhausted SKU; it must not inherit purchase stock gates. */
    @Select("""
            SELECT p.id
              FROM nx_product p
             WHERE p.product_no=#{productNo} AND p.is_deleted=0
               AND UPPER(p.status) IN ('ACTIVE','ON_SALE')
               AND COALESCE(p.store_visible,1)=1
             LIMIT 1
            """)
    Long findVisibleStorefrontProduct(@Param("productNo") String productNo);
    @Select("""
            SELECT s.purchase_gate_json
              FROM nx_admin_device_sku s
             WHERE s.sku_id=#{productNo} AND s.is_deleted=0 LIMIT 1 FOR UPDATE
            """)
    String purchaseGateJson(@Param("productNo") String productNo);

    /** Read after the quota CAS while its row lock is still held by the checkout transaction. */
    @Select("""
            SELECT purchase_gate_generation
              FROM nx_admin_device_sku
             WHERE sku_id=#{productNo} AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    Long lockPurchaseGateGeneration(@Param("productNo") String productNo);

    /** Canonical, quantity-aware lifetime quota CAS for ordinary checkout. */
    @Update("""
            UPDATE nx_admin_device_sku s
               SET purchase_gate_json=JSON_SET(purchase_gate_json,'$.quotaSold',
                   CAST(JSON_UNQUOTE(JSON_EXTRACT(purchase_gate_json,'$.quotaSold')) AS UNSIGNED)+#{quantity}),
                   updated_at=NOW()
             WHERE sku_id=#{productNo} AND is_deleted=0
               AND JSON_VALID(purchase_gate_json)=1
               AND JSON_UNQUOTE(JSON_EXTRACT(purchase_gate_json,'$.enforce'))='true'
               AND (JSON_EXTRACT(purchase_gate_json,'$.quotaPeriod') IS NULL
                    OR JSON_UNQUOTE(JSON_EXTRACT(purchase_gate_json,'$.quotaPeriod'))='lifetime')
               AND JSON_EXTRACT(purchase_gate_json,'$.quotaCap') IS NOT NULL
               AND JSON_EXTRACT(purchase_gate_json,'$.quotaSold') IS NOT NULL
               AND #{quantity} > 0
               AND CAST(JSON_UNQUOTE(JSON_EXTRACT(purchase_gate_json,'$.quotaSold')) AS UNSIGNED)+#{quantity} + """ + HELD + """
                   <= CAST(JSON_UNQUOTE(JSON_EXTRACT(purchase_gate_json,'$.quotaCap')) AS UNSIGNED)
            """)
    int consumePurchaseQuota(@Param("productNo") String productNo, @Param("quantity") Integer quantity);

    @Update("""
            UPDATE nx_product
               SET stock = CASE WHEN inventory_mode='FINITE' THEN stock - #{quantity} ELSE stock END,
                   sold_count = sold_count + #{quantity},
                   updated_at = GREATEST(CURRENT_TIMESTAMP(6),updated_at + INTERVAL 1 MICROSECOND)
             WHERE id = #{productId} AND is_deleted = 0
               AND (inventory_mode='UNLIMITED' OR stock >= #{quantity})
            """)
    int decrementProductStock(@Param("productId") Long productId, @Param("quantity") Integer quantity);

    @Insert("""
            INSERT INTO nx_order (
              user_id, order_no, product_id, quantity, order_type, item_count,
              subtotal_usdt, discount_usdt, amount_usdt, compute_points, payment_status,
              order_status, activation_status, inventory_reserved, created_at, updated_at, is_deleted
            ) VALUES (
              #{userId}, #{orderNo}, #{productId}, #{quantity}, 'SINGLE', #{quantity},
              #{subtotalUsdt}, #{discountUsdt}, #{amountUsdt},
              #{quantity} * (SELECT compute_points FROM nx_product WHERE id = #{productId}), 'PENDING',
              'PENDING_PAYMENT', 'WAITING_PAYMENT', 0, NOW(), NOW(), 0
            )
            """)
    int insertOrder(@Param("userId") Long userId,
                    @Param("orderNo") String orderNo,
                    @Param("productId") Long productId,
                    @Param("quantity") Integer quantity,
                    @Param("subtotalUsdt") BigDecimal subtotalUsdt,
                    @Param("discountUsdt") BigDecimal discountUsdt,
                    @Param("amountUsdt") BigDecimal amountUsdt);

    @Insert("""
            INSERT INTO nx_order_item
              (order_no,product_id,product_no,product_name,quantity,unit_price_usdt,line_amount_usdt,
               lifetime_quota_reserved,lifetime_quota_gate_generation,sort_order,created_at,updated_at,is_deleted)
            SELECT #{orderNo},p.id,p.product_no,p.name,#{quantity},p.price_usdt,#{lineAmountUsdt},
                   #{quotaReserved},#{quotaGateGeneration},0,NOW(6),NOW(6),0
              FROM nx_product p
             WHERE p.id=#{productId} AND p.is_deleted=0
            """)
    int insertOrderItem(@Param("orderNo") String orderNo,
                        @Param("productId") Long productId,
                        @Param("quantity") Integer quantity,
                        @Param("lineAmountUsdt") BigDecimal lineAmountUsdt,
                        @Param("quotaReserved") boolean quotaReserved,
                        @Param("quotaGateGeneration") Long quotaGateGeneration);

    @Select("""
            <script>
            SELECT o.order_no AS orderNo,
                   o.product_id AS productId,
                   COALESCE((SELECT CASE WHEN COUNT(*) = 1 THEN MAX(oi.product_no)
                                         ELSE GROUP_CONCAT(CONCAT(oi.product_no, '×', oi.quantity)
                                                           ORDER BY oi.sort_order, oi.id SEPARATOR ' + ')
                                    END
                               FROM nx_order_item oi
                              WHERE oi.order_no = o.order_no AND oi.is_deleted = 0), p.product_no) AS productNo,
                   COALESCE((SELECT GROUP_CONCAT(CONCAT(oi.product_name, '×', oi.quantity)
                                                       ORDER BY oi.sort_order, oi.id SEPARATOR ' + ')
                               FROM nx_order_item oi
                              WHERE oi.order_no = o.order_no AND oi.is_deleted = 0),
                            ta.target_product_name, p.name, o.order_no) AS productName,
                   o.quantity,
                   COALESCE((SELECT oi.unit_price_usdt
                               FROM nx_order_item oi
                              WHERE oi.order_no = o.order_no AND oi.is_deleted = 0
                              ORDER BY oi.sort_order, oi.id LIMIT 1),
                            p.price_usdt, o.subtotal_usdt) AS unitPriceUsdt,
                   o.discount_usdt AS discountUsdt,
                   o.amount_usdt AS amountUsdt,
                   COALESCE((SELECT pr.provider
                               FROM nx_payment_record pr
                              WHERE pr.order_no = o.order_no AND pr.user_id = o.user_id AND pr.is_deleted = 0
                              ORDER BY pr.id DESC LIMIT 1),
                            CASE WHEN o.order_type IN ('TRADE_IN','CAPACITY_KEEP') THEN 'USDT_WALLET' ELSE 'PENDING' END) AS paymentMethod,
                   o.payment_status AS paymentStatus,
                   CASE WHEN """ + TrialConversionReadSql.LEGACY_FULFILLED + """
                        THEN 'COMPLETED' ELSE o.order_status END AS orderStatus,
                   CASE WHEN """ + TrialConversionReadSql.LEGACY_FULFILLED + """
                        THEN 'ACTIVATED' ELSE o.activation_status END AS activationStatus,
                   o.order_type AS orderType,
                   o.created_at AS placedAt,
                   o.paid_at AS paidAt,
                   CASE WHEN o.activation_status='INVENTORY' THEN NULL
                        ELSE COALESCE(ud.activated_at, ta.completed_at) END AS activatedAt,
                   ud.dc_location AS dataCenter,
                   ta.tradein_no AS tradeinNo,
                   ta.source_device_id AS sourceDeviceId,
                   CASE WHEN o.order_type IN ('TRADE_IN','CAPACITY_KEEP')
                        THEN COALESCE(ta.target_device_id, ud.id)
                        ELSE NULL END AS targetDeviceId,
                   ud.instance_no AS targetDeviceInstanceNo,
                   o.item_count AS itemCount,
                   o.subtotal_usdt AS subtotalUsdt,
                   (SELECT wb.occurred_at
                     FROM nx_wallet_bill wb
                     WHERE wb.user_id = o.user_id AND wb.deleted = 0
                       AND wb.bill_no = CONCAT('E4-BILL-', o.order_no)
                       AND wb.type = 'ORDER_REFUND' AND wb.token = 'USDT'
                       AND wb.direction = 'IN' AND wb.amount > 0
                     ORDER BY wb.occurred_at DESC, wb.id DESC LIMIT 1) AS refundedAt,
                   COALESCE(o.refund_amount_usdt,(SELECT wb.amount
                     FROM nx_wallet_bill wb
                     WHERE wb.user_id = o.user_id AND wb.deleted = 0
                       AND wb.bill_no = CONCAT('E4-BILL-', o.order_no)
                       AND wb.type = 'ORDER_REFUND' AND wb.token = 'USDT'
                       AND wb.direction = 'IN' AND wb.amount > 0
                     ORDER BY wb.occurred_at DESC, wb.id DESC LIMIT 1)) AS refundAmountUsdt,
                   CASE WHEN EXISTS (
                       SELECT 1 FROM nx_wallet_bill wb
                        WHERE wb.user_id = o.user_id AND wb.deleted = 0
                          AND wb.bill_no = CONCAT('E4-BILL-', o.order_no)
                          AND wb.type = 'ORDER_REFUND' AND wb.token = 'USDT'
                          AND wb.direction = 'IN' AND wb.amount > 0
                   ) THEN 'WALLET' ELSE NULL END AS refundChannel,
                   (SELECT wb.bill_no
                     FROM nx_wallet_bill wb
                     WHERE wb.user_id = o.user_id AND wb.deleted = 0
                       AND wb.bill_no = CONCAT('E4-BILL-', o.order_no)
                       AND wb.type = 'ORDER_REFUND' AND wb.token = 'USDT'
                       AND wb.direction = 'IN' AND wb.amount > 0
                     ORDER BY wb.occurred_at DESC, wb.id DESC LIMIT 1) AS refundBillNo,
                   o.refund_reason_code AS refundReasonCode,
                   o.close_reason_code AS closeReasonCode,
                   """ + OrderPaidTotalReadSql.PAID_TOTAL + """
                   AS paidTotalUsdt,
                   COALESCE((SELECT oi.product_no FROM nx_order_item oi
                              WHERE oi.order_no = o.order_no AND oi.is_deleted = 0
                              ORDER BY oi.sort_order, oi.id LIMIT 1), p.product_no) AS firstItemSku
              FROM nx_order o
              LEFT JOIN nx_product p
                ON p.id = o.product_id AND p.is_deleted = 0
              LEFT JOIN nx_tradein_application ta
                ON ta.id = (
                    SELECT latest_tradein.id
                      FROM nx_tradein_application latest_tradein
                     WHERE latest_tradein.user_id = o.user_id
                       AND latest_tradein.target_order_no = o.order_no
                       AND latest_tradein.is_deleted = 0
                     ORDER BY latest_tradein.updated_at DESC, latest_tradein.id DESC
                     LIMIT 1
                )
              LEFT JOIN nx_user_device ud
                ON ud.id = COALESCE(ta.target_device_id, (
                     SELECT MIN(ordinary_device.id)
                       FROM nx_user_device ordinary_device
                      WHERE ordinary_device.user_id = o.user_id
                        AND ordinary_device.source_order_no = o.order_no
                        AND ordinary_device.is_deleted = 0
                        AND ordinary_device.source_channel IN ('ORDER','TRIAL')
                   ))
               AND ud.user_id = o.user_id AND ud.is_deleted = 0
             WHERE o.user_id = #{userId} AND o.is_deleted = 0
               AND NOT (UPPER(o.payment_status) = 'EXPIRED'
                        AND UPPER(o.order_status) = 'EXPIRED'
                        AND o.user_hidden_at IS NOT NULL)
               <if test="beforeOrderNo != null and beforeOrderNo != ''">
               AND EXISTS (
                   SELECT 1 FROM nx_order cursor_order
                    WHERE cursor_order.order_no = #{beforeOrderNo}
                      AND cursor_order.user_id = #{userId}
                      AND cursor_order.is_deleted = 0
                      AND (o.created_at &lt; cursor_order.created_at
                           OR (o.created_at = cursor_order.created_at AND o.id &lt; cursor_order.id))
               )
               </if>
             ORDER BY o.created_at DESC, o.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<UserOrder> userOrdersPage(@Param("userId") Long userId,
                                   @Param("beforeOrderNo") String beforeOrderNo,
                                   @Param("limit") Integer limit);

    default List<UserOrder> userOrders(Long userId) {
        return userOrdersPage(userId, null, 100);
    }

    /** Preserve order-line structure for bundle detail instead of collapsing SKUs into display text. */
    @Select("""
            SELECT product_no AS sku, product_name AS name, quantity,
                   unit_price_usdt AS unitPriceUsdt, line_amount_usdt AS lineAmountUsdt, id AS orderLineId
              FROM nx_order_item
             WHERE order_no=#{orderNo} AND is_deleted=0
             ORDER BY sort_order, id
            """)
    List<UserOrderLineItem> userOrderLineItems(@Param("orderNo") String orderNo);

    @Select("""
            <script>
            SELECT source_order_no orderNo,id deviceId,activated_on_delivery activatedOnDelivery
              FROM nx_user_device
             WHERE user_id=#{userId} AND source_channel='ORDER' AND source_environment='PRODUCTION'
               AND run_id='' AND activated_on_delivery IS NOT NULL AND source_order_no IN
               <foreach collection="orderNos" item="orderNo" open="(" separator="," close=")">#{orderNo}</foreach>
             ORDER BY id
            </script>
            """)
    List<OrderDeviceDelivery> userOrderDeviceDeliveries(@Param("userId") Long userId, @Param("orderNos") List<String> orderNos);

    @Select("""
            SELECT COALESCE((
                SELECT CAST(current_value AS DECIMAL(10,6))
                  FROM nx_growth_trial_policy
                 WHERE policy_key = 'chargeFailRate' AND is_deleted = 0
                 LIMIT 1
            ), 0.01)
            """)
    BigDecimal trialChargeFailRate();

    @Select("""
            SELECT id, claim_no AS claimNo, status, price_usdt AS priceUsdt,
                   LEAST(COALESCE(offset_cap_usdt,price_usdt), daily_usdt * duration_days) AS earnedOffsetUsdt
              FROM nx_trial_claim
             WHERE user_id = #{userId} AND is_deleted = 0
               AND UPPER(status) IN ('CLAIMED', 'ACTIVE', 'GRACE', 'EXTENDED')
             ORDER BY id DESC
             LIMIT 1 FOR UPDATE
            """)
    TrialClaim lockLatestChargeableTrial(@Param("userId") Long userId);

    @Select("""
            SELECT usdt_available
              FROM nx_user_wallet
             WHERE user_id = #{userId} AND is_deleted = 0
             LIMIT 1 FOR UPDATE
            """)
    BigDecimal lockWalletUsdt(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available = usdt_available - #{amount}, version = version + 1, updated_at = NOW()
             WHERE user_id = #{userId} AND is_deleted = 0 AND usdt_available >= #{amount}
            """)
    int debitWalletUsdt(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    @Insert("""
            INSERT INTO nx_wallet_ledger (
              user_id, biz_no, biz_type, asset, direction, amount, balance_after,
              status, remark, created_at, updated_at, is_deleted
            ) VALUES (
              #{userId}, #{claimNo}, 'TRIAL_CHARGE', 'USDT', 'DEBIT', #{amount}, #{balanceAfter},
              'POSTED', 'Trial converted by server canonical charge', NOW(), NOW(), 0
            )
            """)
    int insertTrialChargeLedger(@Param("userId") Long userId,
                                @Param("claimNo") String claimNo,
                                @Param("amount") BigDecimal amount,
                                @Param("balanceAfter") BigDecimal balanceAfter);

    @Update("""
            UPDATE nx_trial_claim
               SET status = #{outcome}, updated_at = NOW()
             WHERE id = #{claimId} AND is_deleted = 0
               AND UPPER(status) IN ('CLAIMED', 'ACTIVE', 'GRACE', 'EXTENDED')
            """)
    int markTrialChargeAttempt(@Param("claimId") Long claimId, @Param("outcome") String outcome);

    record DeviceEarnings(BigDecimal dailyUsdt, BigDecimal dailyNex) {
    }

    record DeviceRealizedToday(Long deviceId, BigDecimal todayEarningsUsdt, BigDecimal todayEarningsNex) {
    }

    record UserCanonicalProfile(BigDecimal usdtAvailable, BigDecimal nexAvailable, LocalDateTime joinedAt) {
    }

    record E3CapacityConfig(String configKey, String configValue) {
    }

    record UserDeviceCommandRow(
            Long id, Long userId, String instanceNo, String status, String ownershipStatus, Long rowVersion,
            boolean pendingDeactivate, String deviceType, LocalDateTime activatedAt, LocalDateTime deactivatedAt,
            String sourceChannel) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public UserDeviceCommandRow {}

        public boolean giftTrial() { return "GIFT_CODE_TRIAL".equals(sourceChannel); }
        public UserDeviceCommandRow(Long id, Long userId, String instanceNo, String status, String ownershipStatus,
                                    Long rowVersion, boolean pendingDeactivate, String deviceType,
                                    LocalDateTime activatedAt, LocalDateTime deactivatedAt) {
            this(id, userId, instanceNo, status, ownershipStatus, rowVersion, pendingDeactivate, deviceType,
                    activatedAt, deactivatedAt, null);
        }
        public UserDeviceCommandRow(Long id, Long userId, String instanceNo, String status,
                                    String ownershipStatus, Long rowVersion, boolean pendingDeactivate, String deviceType) {
            this(id, userId, instanceNo, status, ownershipStatus, rowVersion, pendingDeactivate, deviceType, null, null);
        }
        public UserDeviceCommandRow(Long id, Long userId, String instanceNo, String status,
                                    String ownershipStatus, Long rowVersion, boolean pendingDeactivate) {
            this(id, userId, instanceNo, status, ownershipStatus, rowVersion, pendingDeactivate, "DEVICE", null, null);
        }
        public UserDeviceCommandRow(Long id, Long userId, String instanceNo, String status,
                                    String ownershipStatus, Long rowVersion) {
            this(id, userId, instanceNo, status, ownershipStatus, rowVersion, false, "DEVICE", null, null);
        }
    }

    record OwnedDevice(
            Long id,
            String instanceNo,
            String name,
            String deviceType,
            String productCode,
            String status,
            String runtimeStatus,
            Long rowVersion,
            boolean pendingDeactivate,
            LocalDateTime activatedAt,
            LocalDateTime deactivatedAt,
            LocalDateTime purchasedAt,
            BigDecimal dailyUsdt,
            BigDecimal dailyNex,
            String gpuModel,
            Integer vramTotalGb,
            BigDecimal basePowerW,
            String location,
            BigDecimal actualPaidUsdt,
            BigDecimal cumulativeOutputUsdt,
            BigDecimal hashrate,
            String sourceChannel,
            String productTier, BigDecimal monthlyTargetUsdt, String seriesCode) {
    public OwnedDevice(
            Long id,
            String instanceNo,
            String name,
            String deviceType,
            String productCode,
            String status,
            String runtimeStatus,
            Long rowVersion,
            boolean pendingDeactivate,
            LocalDateTime activatedAt,
            LocalDateTime deactivatedAt,
            LocalDateTime purchasedAt,
            BigDecimal dailyUsdt,
            BigDecimal dailyNex,
            String gpuModel,
            Integer vramTotalGb,
            BigDecimal basePowerW,
            String location,
            BigDecimal actualPaidUsdt,
            BigDecimal cumulativeOutputUsdt,
            BigDecimal hashrate,
            String sourceChannel,
            String productTier) {
        this(id,instanceNo,name,deviceType,productCode,status,runtimeStatus,rowVersion,pendingDeactivate,activatedAt,deactivatedAt,purchasedAt,dailyUsdt,dailyNex,gpuModel,vramTotalGb,basePowerW,location,actualPaidUsdt,cumulativeOutputUsdt,hashrate,sourceChannel,productTier,null,null);
    }

        public OwnedDevice(
                Long id, String instanceNo, String name, String deviceType, String productCode, String status,
                String runtimeStatus, Long rowVersion, boolean pendingDeactivate, LocalDateTime activatedAt,
                LocalDateTime deactivatedAt, LocalDateTime purchasedAt, BigDecimal dailyUsdt, BigDecimal dailyNex,
                String gpuModel, Integer vramTotalGb, BigDecimal basePowerW, String location,
                BigDecimal actualPaidUsdt, BigDecimal cumulativeOutputUsdt) {
            this(id, instanceNo, name, deviceType, productCode, status, runtimeStatus, rowVersion, pendingDeactivate,
                    activatedAt, deactivatedAt, purchasedAt, dailyUsdt, dailyNex, gpuModel, vramTotalGb,
                    basePowerW, location, actualPaidUsdt, cumulativeOutputUsdt, null, null, null, null, null);
        }
        public OwnedDevice(
                Long id, String instanceNo, String name, String deviceType, String productCode, String status,
                String runtimeStatus, Long rowVersion, boolean pendingDeactivate, LocalDateTime activatedAt,
                LocalDateTime purchasedAt, BigDecimal dailyUsdt, BigDecimal dailyNex, String gpuModel,
                Integer vramTotalGb, BigDecimal basePowerW, String location, BigDecimal actualPaidUsdt,
                BigDecimal cumulativeOutputUsdt) {
            this(id, instanceNo, name, deviceType, productCode, status, runtimeStatus, rowVersion, pendingDeactivate,
                    activatedAt, null, purchasedAt, dailyUsdt, dailyNex, gpuModel, vramTotalGb, basePowerW, location,
                    actualPaidUsdt, cumulativeOutputUsdt, null, null, null, null, null);
        }

        public OwnedDevice(
                Long id, String instanceNo, String name, String deviceType, String productCode, String status,
                Long rowVersion, boolean pendingDeactivate, LocalDateTime activatedAt, LocalDateTime purchasedAt,
                BigDecimal dailyUsdt, BigDecimal dailyNex, String gpuModel, Integer vramTotalGb,
                BigDecimal basePowerW, String location, BigDecimal actualPaidUsdt, BigDecimal cumulativeOutputUsdt) {
            this(id, instanceNo, name, deviceType, productCode, status, "UNKNOWN", rowVersion, pendingDeactivate,
                    activatedAt, null, purchasedAt, dailyUsdt, dailyNex, gpuModel, vramTotalGb, basePowerW, location,
                    actualPaidUsdt, cumulativeOutputUsdt, null, null, null, null, null);
        }

        public OwnedDevice(
                Long id, String instanceNo, String name, String deviceType, String productCode, String status,
                Long rowVersion, LocalDateTime activatedAt, LocalDateTime purchasedAt,
                BigDecimal dailyUsdt, BigDecimal dailyNex, String gpuModel, Integer vramTotalGb,
                BigDecimal basePowerW, String location, BigDecimal actualPaidUsdt, BigDecimal cumulativeOutputUsdt) {
            this(id, instanceNo, name, deviceType, productCode, status, "UNKNOWN", rowVersion, false, activatedAt, null, purchasedAt,
                    dailyUsdt, dailyNex, gpuModel, vramTotalGb, basePowerW, location,
                    actualPaidUsdt, cumulativeOutputUsdt, null, null, null, null, null);
        }

        public OwnedDevice(
                Long id, String instanceNo, String name, String deviceType, String productCode, String status,
                LocalDateTime activatedAt, LocalDateTime purchasedAt, BigDecimal dailyUsdt, BigDecimal dailyNex,
                String gpuModel, Integer vramTotalGb, BigDecimal basePowerW, String location,
                BigDecimal actualPaidUsdt, BigDecimal cumulativeOutputUsdt) {
            this(id, instanceNo, name, deviceType, productCode, status, "UNKNOWN", 0L, false, activatedAt, null, purchasedAt,
                    dailyUsdt, dailyNex, gpuModel, vramTotalGb, basePowerW, location,
                    actualPaidUsdt, cumulativeOutputUsdt, null, null, null, null, null);
        }
    }

    record ProductStock(Long id, String productNo, BigDecimal priceUsdt, Integer stock, String unlockPhase,
                        String purchaseGateJson, String productType, String inventoryMode,
                        String gpuModel, Integer vramTotalGb, String power, String datacenter) {
        public ProductStock(Long id, String productNo, BigDecimal priceUsdt, Integer stock,
                            String unlockPhase, String purchaseGateJson, String productType, String inventoryMode) {
            this(id, productNo, priceUsdt, stock, unlockPhase, purchaseGateJson, productType, inventoryMode,
                    "SHARE".equalsIgnoreCase(productType) ? null : "configured",
                    "SHARE".equalsIgnoreCase(productType) ? null : 1,
                    "SHARE".equalsIgnoreCase(productType) ? null : "configured",
                    "SHARE".equalsIgnoreCase(productType) ? null : "configured");
        }
        public ProductStock(Long id, String productNo, BigDecimal priceUsdt, Integer stock,
                            String unlockPhase, String purchaseGateJson) {
            this(id, productNo, priceUsdt, stock, unlockPhase, purchaseGateJson, "DEVICE", "FINITE");
        }
        public ProductStock(Long id, String productNo, BigDecimal priceUsdt, Integer stock, String unlockPhase) {
            this(id, productNo, priceUsdt, stock, unlockPhase, null, "DEVICE", "FINITE");
        }
    }

    record UserEventAttribution(String phase, Integer accountAgeMonths, String cohort) {
    }

    record PurchaseFacts(Integer rank, Integer activeDirect, BigDecimal teamComputePoints) {
    }

    record UserOrder(
            String orderNo,
            Long productId,
            String productNo,
            String productName,
            Integer quantity,
            BigDecimal unitPriceUsdt,
            BigDecimal discountUsdt,
            BigDecimal amountUsdt,
            String paymentMethod,
            String paymentStatus,
            String orderStatus,
            String activationStatus,
            String orderType,
            LocalDateTime placedAt,
            LocalDateTime paidAt,
            LocalDateTime activatedAt,
            String dataCenter,
            String tradeinNo,
            Long sourceDeviceId,
            Long targetDeviceId,
            String targetDeviceInstanceNo,
            Integer itemCount,
            BigDecimal subtotalUsdt,
            LocalDateTime refundedAt,
            BigDecimal refundAmountUsdt,
            String refundChannel,
            String refundBillNo,
            String refundReasonCode,
            String closeReasonCode,
            String paidTotalUsdt,
            String firstItemSku) {

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo, Integer itemCount, BigDecimal subtotalUsdt,
                  LocalDateTime refundedAt, BigDecimal refundAmountUsdt, String refundChannel, String refundBillNo,
                  String refundReasonCode, String closeReasonCode, String paidTotalUsdt) {
            this(orderNo,productId,productNo,productName,quantity,unitPriceUsdt,discountUsdt,amountUsdt,
                    paymentMethod,paymentStatus,orderStatus,activationStatus,orderType,placedAt,paidAt,activatedAt,
                    dataCenter,tradeinNo,sourceDeviceId,targetDeviceId,targetDeviceInstanceNo,itemCount,subtotalUsdt,
                    refundedAt,refundAmountUsdt,refundChannel,refundBillNo,refundReasonCode,closeReasonCode,paidTotalUsdt,productNo);
        }

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo, Integer itemCount, BigDecimal subtotalUsdt,
                  LocalDateTime refundedAt, BigDecimal refundAmountUsdt, String refundChannel, String refundBillNo,
                  String refundReasonCode, String closeReasonCode) {
            this(orderNo,productId,productNo,productName,quantity,unitPriceUsdt,discountUsdt,amountUsdt,
                    paymentMethod,paymentStatus,orderStatus,activationStatus,orderType,placedAt,paidAt,activatedAt,
                    dataCenter,tradeinNo,sourceDeviceId,targetDeviceId,targetDeviceInstanceNo,itemCount,subtotalUsdt,
                    refundedAt,refundAmountUsdt,refundChannel,refundBillNo,refundReasonCode,closeReasonCode,null);
        }

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo, Integer itemCount, BigDecimal subtotalUsdt,
                  LocalDateTime refundedAt, BigDecimal refundAmountUsdt, String refundChannel, String refundBillNo,
                  String refundReasonCode) {
            this(orderNo, productId, productNo, productName, quantity, unitPriceUsdt, discountUsdt,
                    amountUsdt, paymentMethod, paymentStatus, orderStatus, activationStatus, orderType,
                    placedAt, paidAt, activatedAt, dataCenter, tradeinNo, sourceDeviceId, targetDeviceId,
                    targetDeviceInstanceNo, itemCount, subtotalUsdt, refundedAt, refundAmountUsdt,
                    refundChannel, refundBillNo, refundReasonCode, null);
        }

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo, Integer itemCount, BigDecimal subtotalUsdt,
                  LocalDateTime refundedAt, BigDecimal refundAmountUsdt, String refundChannel, String refundBillNo) {
            this(orderNo, productId, productNo, productName, quantity, unitPriceUsdt, discountUsdt,
                    amountUsdt, paymentMethod, paymentStatus, orderStatus, activationStatus, orderType,
                    placedAt, paidAt, activatedAt, dataCenter, tradeinNo, sourceDeviceId, targetDeviceId,
                    targetDeviceInstanceNo, itemCount, subtotalUsdt, refundedAt, refundAmountUsdt,
                    refundChannel, refundBillNo, null);
        }

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo, Integer itemCount, BigDecimal subtotalUsdt) {
            this(orderNo, productId, productNo, productName, quantity, unitPriceUsdt, discountUsdt,
                    amountUsdt, paymentMethod, paymentStatus, orderStatus, activationStatus, orderType,
                    placedAt, paidAt, activatedAt, dataCenter, tradeinNo, sourceDeviceId, targetDeviceId,
                    targetDeviceInstanceNo, itemCount, subtotalUsdt, null, null, null, null, null);
        }

        public UserOrder(String orderNo, Long productId, String productNo, String productName, Integer quantity,
                  BigDecimal unitPriceUsdt, BigDecimal discountUsdt, BigDecimal amountUsdt,
                  String paymentMethod, String paymentStatus, String orderStatus, String activationStatus,
                  String orderType, LocalDateTime placedAt, LocalDateTime paidAt, LocalDateTime activatedAt,
                  String dataCenter, String tradeinNo, Long sourceDeviceId, Long targetDeviceId,
                  String targetDeviceInstanceNo) {
            this(orderNo, productId, productNo, productName, quantity, unitPriceUsdt, discountUsdt,
                    amountUsdt, paymentMethod, paymentStatus, orderStatus, activationStatus, orderType,
                    placedAt, paidAt, activatedAt, dataCenter, tradeinNo, sourceDeviceId, targetDeviceId,
                    targetDeviceInstanceNo, quantity, unitPriceUsdt == null || quantity == null
                            ? null : unitPriceUsdt.multiply(BigDecimal.valueOf(quantity)),
                    null, null, null, null, null);
        }
    }

    /** Redeemed trial claims; the settlement snapshot names the conversion order and its discounts. */
    record TrialConversion(String settlementSnapshot, BigDecimal rewardUsdt, BigDecimal rewardNex) {
    }

    @Select("""
            SELECT settlement_snapshot AS settlementSnapshot, remainder_usdt AS rewardUsdt,
                   COALESCE(settled_trial_nex, shadow_accrued_nex) AS rewardNex
              FROM nx_trial_claim
             WHERE user_id = #{userId} AND is_deleted = 0 AND UPPER(status) = 'REDEEMED'
            """)
    List<TrialConversion> trialConversions(@Param("userId") Long userId);

    record UserOrderLineItem(String sku, String name, Integer quantity,
                             BigDecimal unitPriceUsdt, BigDecimal lineAmountUsdt, Long orderLineId) {
        public UserOrderLineItem(String sku, String name, Integer quantity, BigDecimal unitPriceUsdt, BigDecimal lineAmountUsdt) {
            this(sku, name, quantity, unitPriceUsdt, lineAmountUsdt, null);
        }
    }

    record TrialClaim(Long id, String claimNo, String status, BigDecimal priceUsdt, BigDecimal earnedOffsetUsdt) {
    }
}
