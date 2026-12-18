package ffdd.opsconsole.team.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.AutomapConstructor;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Delete;

/** F3 server-authoritative binary settlement persistence boundary. */
@Mapper
public interface BinaryCommissionSettlementMapper extends BaseMapper<Object> {

    /** Same owner/member scope for count and rows; EXISTS avoids duplicate team links. */
    String ASSIGNMENT_READ_SCOPE = """
              FROM nx_user u
              LEFT JOIN nx_binary_leg_assignment a
                ON a.owner_user_id=#{ownerUserId} AND a.member_user_id=u.id
             WHERE u.status='ACTIVE' AND u.is_deleted=0
               AND EXISTS (SELECT 1 FROM nx_user owner
                            WHERE owner.id=#{ownerUserId} AND owner.status='ACTIVE' AND owner.is_deleted=0)
               AND EXISTS (SELECT 1 FROM nx_team_member m
                            WHERE m.user_id=#{ownerUserId} AND m.member_user_id=u.id
                              AND m.level=1 AND m.is_deleted=0)
               AND (#{memberUserId} IS NULL OR u.id=#{memberUserId})
               AND (#{status}='ALL' OR (#{status}='ASSIGNED' AND a.id IS NOT NULL)
                    OR (#{status}='UNASSIGNED' AND a.id IS NULL))
            """;

    @Select("SELECT COUNT(*) " + ASSIGNMENT_READ_SCOPE)
    long countAssignmentMembers(@Param("ownerUserId") Long ownerUserId,
                                @Param("memberUserId") Long memberUserId,
                                @Param("status") String status);

    @Select("""
            SELECT #{ownerUserId} ownerUserId,u.id memberUserId,a.leg,
                   a.assigned_by assignedBy,a.assigned_at assignedAt,
                   CASE WHEN a.id IS NULL THEN NULL
                        WHEN """ + BinaryPlacementSourceSql.AUTOMATIC + """
                          THEN 'AUTO'
                        ELSE 'MANUAL' END assignmentSource, a.assigned_by_admin_id assignedByAdminId
            """ + ASSIGNMENT_READ_SCOPE + " ORDER BY u.created_at ASC, u.id ASC LIMIT #{limit} OFFSET #{offset}")
    List<AssignmentMemberRow> listAssignmentMembers(@Param("ownerUserId") Long ownerUserId,
                                                   @Param("memberUserId") Long memberUserId,
                                                   @Param("status") String status,
                                                   @Param("offset") long offset,
                                                   @Param("limit") int limit);

    record AssignmentMemberRow(Long ownerUserId, Long memberUserId, String leg,
                               String assignedBy, LocalDateTime assignedAt, String assignmentSource,
                               @JsonIgnore Long assignedByAdminId, AdminIdentities.Identity assignedByIdentity) {
        @AutomapConstructor
        public AssignmentMemberRow(Long ownerUserId, Long memberUserId, String leg, String assignedBy,
                                   LocalDateTime assignedAt, String assignmentSource, Long assignedByAdminId) {
            this(ownerUserId, memberUserId, leg, assignedBy, assignedAt, assignmentSource, assignedByAdminId, null);
        }

        public AssignmentMemberRow(Long ownerUserId, Long memberUserId, String leg, String assignedBy,
                                   LocalDateTime assignedAt, String assignmentSource) {
            this(ownerUserId, memberUserId, leg, assignedBy, assignedAt, assignmentSource, null, null);
        }

        public AssignmentMemberRow withAssigner(AdminIdentities.Directory directory) {
            if (!"MANUAL".equals(assignmentSource)) return this;
            return new AssignmentMemberRow(ownerUserId, memberUserId, leg, assignedBy, assignedAt, assignmentSource,
                    assignedByAdminId, directory.resolve(assignedByAdminId, assignedBy, assignedAt));
        }

        /**
         * DATETIME uses the configured storage zone. Expose
         * the same value as an offset-bearing instant while keeping assignedAt intact.
         */
        @JsonProperty("assignedAtIso")
        public String assignedAtIso() {
            return assignedAt == null ? null
                    : assignedAt.atZone(BusinessCalendar.STORAGE_ZONE).toOffsetDateTime().toString();
        }
    }
    @Select("SELECT sandbox FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    Integer userSandbox(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*) FROM nx_user u
             WHERE u.id=#{userId}
               AND REPLACE(TRIM(COALESCE(u.country_code,'')),'+','')=REPLACE(#{countryCode},'+','')
               AND u.phone=#{phone} AND u.sandbox=1
               AND u.status='ACTIVE' AND u.is_deleted=0
            """)
    int developmentUserScope(@Param("userId") Long userId,
                             @Param("countryCode") String countryCode,
                             @Param("phone") String phone);

    @Select("SELECT id FROM nx_user WHERE id=#{ownerUserId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    Long lockActiveOwner(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT id FROM nx_team_member
             WHERE user_id=#{ownerUserId} AND member_user_id=#{memberUserId}
               AND level=1 AND is_deleted=0
             ORDER BY id LIMIT 1 FOR UPDATE
            """)
    Long lockDirectMember(@Param("ownerUserId") Long ownerUserId,
                          @Param("memberUserId") Long memberUserId);

    @Select("""
            SELECT owner_user_id ownerUserId,member_user_id memberUserId,leg
              FROM nx_binary_leg_assignment
             WHERE owner_user_id=#{ownerUserId} AND member_user_id=#{memberUserId}
             LIMIT 1 FOR UPDATE
            """)
    BinaryLegAssignmentRow findAssignmentForUpdate(
            @Param("ownerUserId") Long ownerUserId,
            @Param("memberUserId") Long memberUserId);

    @Insert("""
            INSERT IGNORE INTO nx_binary_leg_assignment
              (owner_user_id,member_user_id,leg,assigned_by_admin_id,assigned_by,
               assigned_at,created_at,updated_at)
            VALUES
              (#{ownerUserId},#{memberUserId},#{leg},#{assignedByAdminId},#{assignedBy},NOW(),NOW(),NOW())
            """)
    int insertAssignment(@Param("ownerUserId") Long ownerUserId,
                         @Param("memberUserId") Long memberUserId,
                         @Param("leg") String leg,
                         @Param("assignedByAdminId") Long assignedByAdminId,
                         @Param("assignedBy") String assignedBy);

    @Select("""
            SELECT COUNT(DISTINCT member_user_id) FROM nx_team_member
             WHERE user_id=#{ownerUserId} AND level=1 AND is_deleted=0
            """)
    int countDirectMembers(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT COUNT(1)
              FROM nx_binary_leg_assignment a
              JOIN nx_team_member m
                ON m.user_id=a.owner_user_id AND m.member_user_id=a.member_user_id
               AND m.level=1 AND m.is_deleted=0
             WHERE a.owner_user_id=#{ownerUserId} AND a.leg=#{leg}
            """)
    int countAssignmentsByLeg(
            @Param("ownerUserId") Long ownerUserId,
            @Param("leg") String leg);

    @Select("""
            WITH RECURSIVE assigned_tree AS (
              SELECT a.leg, a.member_user_id AS node_user_id
                FROM nx_binary_leg_assignment a
                JOIN nx_team_member m ON m.user_id=a.owner_user_id AND m.member_user_id=a.member_user_id
                 AND m.level=1 AND m.is_deleted=0
               WHERE a.owner_user_id=#{ownerUserId} AND a.member_user_id<>#{ownerUserId}
              UNION DISTINCT
              SELECT t.leg, m.member_user_id
                FROM assigned_tree t
                JOIN nx_team_member m ON m.user_id=t.node_user_id AND m.level=1 AND m.is_deleted=0
               WHERE m.member_user_id<>#{ownerUserId}
            )
            SELECT COUNT(CASE WHEN leg='A' THEN 1 END) AS trackATotalMembers,
                   COUNT(CASE WHEN leg='B' THEN 1 END) AS trackBTotalMembers
              FROM assigned_tree
            """)
    BinaryLegMemberTotals countWholeLegMembers(@Param("ownerUserId") Long ownerUserId);

    record BinaryLegMemberTotals(long trackATotalMembers, long trackBTotalMembers) {}

    @Select("""
            SELECT COUNT(1)
              FROM nx_binary_leg_assignment a
             WHERE a.owner_user_id=#{ownerUserId}
               AND """ + BinaryPlacementSourceSql.AUTOMATIC)
    int countAutoPlacedMembers(@Param("ownerUserId") Long ownerUserId);

    @Select("SELECT id FROM nx_sponsor_graph_mutex WHERE id=1 FOR SHARE")
    Integer lockSponsorGraphForSettlement();

    @Select("""
            SELECT owner_user_id ownerUserId,MIN(before_root_id) memberUserId,before_leg leg
            FROM nx_sponsor_change_f3_boundary WHERE owner_user_id=#{ownerUserId}
              AND effective_at>#{from} AND before_root_id IS NOT NULL AND before_leg IN ('A','B')
            GROUP BY owner_user_id,before_leg
            """)
    List<BinaryLegAssignmentRow> historicalSponsorLegs(@Param("ownerUserId") Long ownerUserId,
                                                       @Param("from") LocalDateTime from);

    @Select("""
            SELECT a.owner_user_id ownerUserId,a.member_user_id memberUserId,a.leg
              FROM nx_binary_leg_assignment a
              JOIN nx_team_member m
                ON m.user_id=a.owner_user_id AND m.member_user_id=a.member_user_id
               AND m.level=1 AND m.is_deleted=0
             WHERE a.owner_user_id=#{ownerUserId}
             ORDER BY a.leg,a.member_user_id
             FOR UPDATE
            """)
    List<BinaryLegAssignmentRow> listAssignmentsForUpdate(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT m.member_user_id
              FROM nx_team_member m
              LEFT JOIN nx_binary_leg_assignment a
                ON a.owner_user_id=m.user_id AND a.member_user_id=m.member_user_id
             WHERE m.user_id=#{ownerUserId} AND m.level=1 AND m.is_deleted=0
               AND a.id IS NULL
             ORDER BY m.member_user_id
             FOR UPDATE
            """)
    List<Long> listUnassignedDirectMembersForUpdate(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            WITH RECURSIVE assigned_tree AS (
              SELECT a.member_user_id root_member_user_id,
                     a.member_user_id node_user_id,
                     a.leg,
                     0 depth,
                     CAST(a.member_user_id AS CHAR(2048)) path
                FROM nx_binary_leg_assignment a
                JOIN nx_team_member direct ON direct.user_id=a.owner_user_id AND direct.member_user_id=a.member_user_id
                   AND direct.level=1 AND direct.is_deleted=0
               WHERE a.owner_user_id=#{ownerUserId}
              UNION ALL
              SELECT t.root_member_user_id,
                     m.member_user_id,
                     t.leg,
                     t.depth+1,
                     CONCAT(t.path,',',m.member_user_id)
                FROM assigned_tree t
                JOIN nx_team_member m
                  ON m.user_id=t.node_user_id AND m.level=1 AND m.is_deleted=0
               WHERE t.depth<63
                 AND FIND_IN_SET(CAST(m.member_user_id AS CHAR),t.path)=0
            ), qualified_order AS (
              SELECT o.order_no,o.user_id,o.amount_usdt,COALESCE(o.paid_at,o.updated_at) paid_at
              FROM nx_order o
              WHERE o.is_deleted=0 AND o.amount_usdt>0
                AND UPPER(COALESCE(o.payment_status,'')) IN ('PAID','CONFIRMED','SUCCESS')
                AND UPPER(COALESCE(o.order_status,'')) NOT IN
                    ('REFUNDED','CHARGEBACK','CANCELLED','FAILED','EXPIRED','REVERSED')
                AND COALESCE(o.paid_at,o.updated_at)>=#{monthStart}
                AND COALESCE(o.paid_at,o.updated_at)<#{monthEnd}
            ), mapped_orders AS (
              SELECT o.order_no,o.user_id,o.amount_usdt,o.paid_at,t.root_member_user_id,t.leg
              FROM qualified_order o JOIN assigned_tree t ON t.node_user_id=o.user_id
              WHERE NOT EXISTS (
                SELECT 1 FROM nx_sponsor_change_f3_boundary b WHERE b.owner_user_id=#{ownerUserId}
                  AND b.order_user_id=o.user_id AND b.effective_at>o.paid_at
              )
              UNION ALL
              SELECT o.order_no,o.user_id,o.amount_usdt,o.paid_at,b.before_root_id,COALESCE(b.before_leg,old_leg.leg)
              FROM qualified_order o JOIN nx_sponsor_change_f3_boundary b
                ON b.owner_user_id=#{ownerUserId} AND b.order_user_id=o.user_id AND b.effective_at>o.paid_at
              LEFT JOIN nx_binary_leg_assignment old_leg ON old_leg.owner_user_id=b.owner_user_id
                AND old_leg.member_user_id=b.before_root_id
              WHERE b.before_root_id IS NOT NULL AND COALESCE(b.before_leg,old_leg.leg) IN ('A','B')
                AND NOT EXISTS (
                  SELECT 1 FROM nx_sponsor_change_f3_boundary next_at
                  WHERE next_at.owner_user_id=b.owner_user_id AND next_at.order_user_id=b.order_user_id
                    AND next_at.effective_at>o.paid_at AND next_at.effective_at<b.effective_at
                )
            )
            SELECT order_no orderNo, user_id orderUserId, MIN(root_member_user_id) rootMemberUserId,
                   MIN(leg) leg, amount_usdt amountUsdt, paid_at paidAt,
                   COUNT(DISTINCT root_member_user_id) mappedRootCount
              FROM mapped_orders GROUP BY order_no,user_id,amount_usdt,paid_at ORDER BY order_no
            """)
    List<PaidOrderVolumeCandidate> listPaidOrderCandidates(
            @Param("ownerUserId") Long ownerUserId,
            @Param("monthStart") LocalDateTime monthStart,
            @Param("monthEnd") LocalDateTime monthEnd);

    @Insert("""
            INSERT IGNORE INTO nx_binary_paid_order_volume
              (order_no,owner_user_id,order_user_id,root_member_user_id,leg,amount_usdt,paid_at,
               status,created_at,updated_at,is_deleted)
            VALUES
              (#{row.orderNo},#{ownerUserId},#{row.orderUserId},#{row.rootMemberUserId},#{row.leg},
               #{row.amountUsdt},#{row.paidAt},'ACTIVE',NOW(),NOW(),0)
            """)
    int insertPaidOrderVolume(@Param("ownerUserId") Long ownerUserId,
                              @Param("row") PaidOrderVolumeCandidate row);

    @Select("""
            SELECT order_no orderNo,order_user_id orderUserId,root_member_user_id rootMemberUserId,
                   leg,amount_usdt amountUsdt,paid_at paidAt,1 mappedRootCount
              FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId} AND order_no=#{orderNo}
               AND status='ACTIVE' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    PaidOrderVolumeCandidate findPaidOrderVolumeForUpdate(
            @Param("ownerUserId") Long ownerUserId,
            @Param("orderNo") String orderNo);

    @Select("""
            SELECT COUNT(1)
              FROM nx_binary_paid_order_volume v
              LEFT JOIN nx_order o ON o.order_no=v.order_no
             WHERE v.owner_user_id=#{ownerUserId}
               AND v.status='ACTIVE' AND v.is_deleted=0
               AND (o.id IS NULL OR o.is_deleted<>0
                    OR UPPER(COALESCE(o.payment_status,'')) NOT IN ('PAID','CONFIRMED','SUCCESS')
                    OR UPPER(COALESCE(o.order_status,'')) IN
                       ('REFUNDED','CHARGEBACK','CANCELLED','FAILED','EXPIRED','REVERSED'))
            """)
    int countInvalidPaidOrderVolumes(@Param("ownerUserId") Long ownerUserId);

    @Update("""
            UPDATE nx_binary_paid_order_volume v
            LEFT JOIN nx_order o ON o.order_no=v.order_no
               SET v.status='VOID',v.void_reason='SOURCE_ORDER_NOT_PAID',
                   v.is_deleted=1,v.updated_at=NOW()
             WHERE v.owner_user_id=#{ownerUserId}
               AND v.status='ACTIVE' AND v.is_deleted=0
               AND (o.id IS NULL OR o.is_deleted<>0
                    OR UPPER(COALESCE(o.payment_status,'')) NOT IN ('PAID','CONFIRMED','SUCCESS')
                    OR UPPER(COALESCE(o.order_status,'')) IN
                       ('REFUNDED','CHARGEBACK','CANCELLED','FAILED','EXPIRED','REVERSED'))
               AND NOT EXISTS (
                    SELECT 1 FROM nx_binary_commission_settlement s
                     WHERE s.user_id=v.owner_user_id AND s.is_deleted=0
                       AND s.status<>'BLOCKED' AND s.matched_volume>0
                       AND s.settlement_date>=DATE_FORMAT(v.paid_at,'%Y-%m-01')
                       AND s.settlement_date<DATE_ADD(DATE_FORMAT(v.paid_at,'%Y-%m-01'),INTERVAL 1 MONTH))
            """)
    int voidInvalidUnconsumedPaidOrderVolumes(@Param("ownerUserId") Long ownerUserId);

    @Update("""
            UPDATE nx_binary_paid_order_volume v
            LEFT JOIN nx_order o ON o.order_no=v.order_no
               SET v.status='REVERSAL_REQUIRED',v.void_reason='SOURCE_ORDER_REVERSED_AFTER_SETTLEMENT',
                   v.updated_at=NOW()
             WHERE v.owner_user_id=#{ownerUserId}
               AND v.status='ACTIVE' AND v.is_deleted=0
               AND (o.id IS NULL OR o.is_deleted<>0
                    OR UPPER(COALESCE(o.payment_status,'')) NOT IN ('PAID','CONFIRMED','SUCCESS')
                    OR UPPER(COALESCE(o.order_status,'')) IN
                       ('REFUNDED','CHARGEBACK','CANCELLED','FAILED','EXPIRED','REVERSED'))
               AND EXISTS (
                    SELECT 1 FROM nx_binary_commission_settlement s
                     WHERE s.user_id=v.owner_user_id AND s.is_deleted=0
                       AND s.status<>'BLOCKED' AND s.matched_volume>0
                       AND s.settlement_date>=DATE_FORMAT(v.paid_at,'%Y-%m-01')
                       AND s.settlement_date<DATE_ADD(DATE_FORMAT(v.paid_at,'%Y-%m-01'),INTERVAL 1 MONTH))
            """)
    int markInvalidPaidOrderVolumesReversalRequired(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT COUNT(1) FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId}
               AND status='REVERSAL_REQUIRED' AND is_deleted=0
            """)
    int countReversalRequiredVolumes(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN leg='A' THEN amount_usdt ELSE 0 END),0) leftVolume,
                   COALESCE(SUM(CASE WHEN leg='B' THEN amount_usdt ELSE 0 END),0) rightVolume
             FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId}
               AND status='ACTIVE' AND is_deleted=0
               AND paid_at>=#{monthStart} AND paid_at<#{monthEnd}
            """)
    LegVolumeSnapshot monthlyLegVolumes(
            @Param("ownerUserId") Long ownerUserId,
            @Param("monthStart") LocalDateTime monthStart,
            @Param("monthEnd") LocalDateTime monthEnd);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN leg='A' THEN amount_usdt ELSE 0 END),0) leftVolume,
                   COALESCE(SUM(CASE WHEN leg='B' THEN amount_usdt ELSE 0 END),0) rightVolume
              FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId}
               AND status='ACTIVE' AND is_deleted=0
               AND paid_at<#{windowEnd}
            """)
    LegVolumeSnapshot carriedLegVolumes(
            @Param("ownerUserId") Long ownerUserId,
            @Param("windowEnd") LocalDateTime windowEnd);

    String CONSUMED_MATCHED = """
            SELECT COALESCE(SUM(matched_volume),0)
              FROM nx_binary_commission_settlement
             WHERE user_id=#{ownerUserId} AND is_deleted=0 AND status<>'BLOCKED'
            """;

    @Select(CONSUMED_MATCHED)
    BigDecimal totalConsumedMatched(@Param("ownerUserId") Long ownerUserId);

    @Select(CONSUMED_MATCHED + " AND settlement_date<#{windowEnd}")
    BigDecimal consumedMatchedBefore(
            @Param("ownerUserId") Long ownerUserId,
            @Param("windowEnd") LocalDate windowEnd);

    @Select("""
            SELECT COALESCE(MAX(through_volume_id_inclusive),0)
              FROM nx_binary_volume_cursor
             WHERE owner_user_id=#{ownerUserId}
            """)
    Long latestPairResetThroughVolumeId(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT v.order_no
              FROM nx_binary_paid_order_volume v
             WHERE v.owner_user_id=#{ownerUserId}
               AND v.id<=COALESCE((
                    SELECT MAX(c.through_volume_id_inclusive)
                      FROM nx_binary_volume_cursor c
                     WHERE c.owner_user_id=#{ownerUserId}
                   ),0)
            """)
    List<String> listPairResetConsumedOrderNos(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT COALESCE(MAX(id),0)
              FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId}
               AND status='ACTIVE' AND is_deleted=0
               AND paid_at>=#{monthStart} AND paid_at<#{windowEnd}
            """)
    Long latestActiveVolumeIdInWindow(
            @Param("ownerUserId") Long ownerUserId,
            @Param("monthStart") LocalDateTime monthStart,
            @Param("windowEnd") LocalDateTime windowEnd);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN leg='A' THEN amount_usdt ELSE 0 END),0) leftVolume,
                   COALESCE(SUM(CASE WHEN leg='B' THEN amount_usdt ELSE 0 END),0) rightVolume
              FROM nx_binary_paid_order_volume
             WHERE owner_user_id=#{ownerUserId}
               AND id>#{fromVolumeId} AND id<=#{throughVolumeId}
               AND status='ACTIVE' AND is_deleted=0
               AND paid_at>=#{monthStart} AND paid_at<#{windowEnd}
            """)
    LegVolumeSnapshot pairResetLegVolumes(
            @Param("ownerUserId") Long ownerUserId,
            @Param("fromVolumeId") Long fromVolumeId,
            @Param("throughVolumeId") Long throughVolumeId,
            @Param("monthStart") LocalDateTime monthStart,
            @Param("windowEnd") LocalDateTime windowEnd);

    @Insert("""
            INSERT IGNORE INTO nx_binary_settlement_mutex
              (owner_user_id,settlement_date,created_at,updated_at)
            VALUES (#{ownerUserId},#{settlementDate},NOW(),NOW())
            """)
    int ensureSettlementMutex(@Param("ownerUserId") Long ownerUserId,
                              @Param("settlementDate") LocalDate settlementDate);

    @Select("""
            SELECT id FROM nx_binary_settlement_mutex
             WHERE owner_user_id=#{ownerUserId} AND settlement_date=#{settlementDate}
             FOR UPDATE
            """)
    Long lockSettlementMutex(@Param("ownerUserId") Long ownerUserId,
                             @Param("settlementDate") LocalDate settlementDate);

    String SETTLEMENT_BY_OWNER_DATE = """
            SELECT id,user_id userId,settlement_date settlementDate,
                   left_user_id leftUserId,right_user_id rightUserId,
                   left_volume leftVolume,right_volume rightVolume,matched_volume matchedVolume,
                   amount_usdt amountUsdt,daily_cap_usdt dailyCapUsdt,
                   commission_event_id commissionEventId,status
              FROM nx_binary_commission_settlement
             WHERE user_id=#{ownerUserId} AND settlement_date=#{settlementDate} AND is_deleted=0
            """;

    @Select(SETTLEMENT_BY_OWNER_DATE + " LIMIT 1 FOR UPDATE")
    BinarySettlementRow findSettlementForUpdate(
            @Param("ownerUserId") Long ownerUserId,
            @Param("settlementDate") LocalDate settlementDate);

    @Select(SETTLEMENT_BY_OWNER_DATE + """
             AND ((status<>'BLOCKED' AND amount_usdt>0 AND commission_event_id>0)
               OR (status='CAPPED' AND amount_usdt=0 AND commission_event_id IS NULL))
            """)
    BinarySettlementRow findSettlementReceipt(
            @Param("ownerUserId") Long ownerUserId,
            @Param("settlementDate") LocalDate settlementDate);

    @Delete("""
            DELETE FROM nx_binary_commission_settlement
             WHERE user_id=#{ownerUserId} AND settlement_date=#{settlementDate}
               AND status='BLOCKED' AND is_deleted=0
            """)
    int deleteBlockedSettlement(@Param("ownerUserId") Long ownerUserId,
                                @Param("settlementDate") LocalDate settlementDate);

    @Select("""
            SELECT COALESCE(SUM(matched_volume),0)
              FROM nx_binary_commission_settlement
             WHERE user_id=#{ownerUserId} AND settlement_date>=#{monthStart}
               AND settlement_date<DATE_ADD(#{monthStart},INTERVAL 1 MONTH) AND is_deleted=0
               AND status<>'BLOCKED'
            """)
    BigDecimal consumedMatchedInMonth(
            @Param("ownerUserId") Long ownerUserId,
            @Param("monthStart") LocalDate monthStart);

    @Select("""
            SELECT COALESCE(SUM(amount_usdt),0)
              FROM nx_binary_commission_settlement
             WHERE user_id=#{ownerUserId} AND settlement_date=#{settlementDate}
               AND is_deleted=0 AND status<>'BLOCKED'
            """)
    BigDecimal settledAmountOnDate(
            @Param("ownerUserId") Long ownerUserId,
            @Param("settlementDate") LocalDate settlementDate);

    @Insert("""
            INSERT INTO nx_binary_commission_settlement
              (user_id,settlement_date,left_user_id,right_user_id,left_volume,right_volume,
               matched_volume,amount_usdt,daily_cap_usdt,commission_event_id,status,
               created_at,updated_at,is_deleted)
            VALUES
              (#{row.userId},#{row.settlementDate},#{row.leftUserId},#{row.rightUserId},
               #{row.leftVolume},#{row.rightVolume},#{row.matchedVolume},#{row.amountUsdt},
               #{row.dailyCapUsdt},
               #{row.commissionEventId},#{row.status},NOW(),NOW(),0)
            """)
    int insertSettlement(@Param("row") BinarySettlementRow row);

    @Insert("""
            INSERT INTO nx_binary_volume_cursor
              (owner_user_id,settlement_date,from_volume_id_exclusive,
               through_volume_id_inclusive,left_volume,right_volume,matched_volume,
               policy,created_at)
            SELECT #{ownerUserId},#{settlementDate},#{fromVolumeId},#{throughVolumeId},
                   #{leftVolume},#{rightVolume},#{matchedVolume},'PER_PAIR_CLEAR',NOW()
             WHERE COALESCE((
                    SELECT MAX(c.through_volume_id_inclusive)
                      FROM nx_binary_volume_cursor c
                     WHERE c.owner_user_id=#{ownerUserId}
                   ),0)=#{fromVolumeId}
            """)
    int insertPairResetCursorCas(
            @Param("ownerUserId") Long ownerUserId,
            @Param("settlementDate") LocalDate settlementDate,
            @Param("fromVolumeId") Long fromVolumeId,
            @Param("throughVolumeId") Long throughVolumeId,
            @Param("leftVolume") BigDecimal leftVolume,
            @Param("rightVolume") BigDecimal rightVolume,
            @Param("matchedVolume") BigDecimal matchedVolume);

    @Insert("""
            INSERT INTO nx_commission_event
              (user_id,commission_type,source_user_id,source_user_name,layer_no,order_no,
               order_amount_usd,amount_usdt,amount_nex,currency,status,unlock_at,remark,
               created_at,updated_at,is_deleted)
            VALUES
              (#{row.userId},'binary',NULL,NULL,0,#{row.settlementNo},#{row.matchedVolume},
               #{row.amountUsdt},0,'USDT','COOLING',DATE_ADD(NOW(), INTERVAL #{row.coolingDays} DAY),#{row.remark},NOW(),NOW(),0)
            """)
    int insertBinaryCommissionEvent(@Param("row") BinaryCommissionEventRow row);

    @Select("SELECT LAST_INSERT_ID()")
    Long selectLastInsertId();

    @Update("""
            UPDATE nx_binary_commission_settlement
               SET commission_event_id=#{commissionEventId},updated_at=NOW()
             WHERE user_id=#{ownerUserId} AND settlement_date=#{settlementDate}
               AND commission_event_id IS NULL AND is_deleted=0
            """)
    int linkSettlementEvent(@Param("ownerUserId") Long ownerUserId,
                            @Param("settlementDate") LocalDate settlementDate,
                            @Param("commissionEventId") Long commissionEventId);

    @Select("""
            SELECT id,amount_usdt amountUsdt,status,created_at createdAt,unlock_at unlockAt
              FROM nx_commission_event
             WHERE user_id=#{ownerUserId} AND commission_type='binary' AND is_deleted=0
             ORDER BY created_at DESC,id DESC
             LIMIT #{limit}
            """)
    List<AppBinaryCommissionEventRow> listRecentBinaryCommissionEvents(
            @Param("ownerUserId") Long ownerUserId,
            @Param("limit") int limit);

    record BinaryLegAssignmentRow(Long ownerUserId, Long memberUserId, String leg) { }

    record PaidOrderVolumeCandidate(
            String orderNo,
            Long orderUserId,
            Long rootMemberUserId,
            String leg,
            BigDecimal amountUsdt,
            LocalDateTime paidAt,
            int mappedRootCount) { }

    record LegVolumeSnapshot(BigDecimal leftVolume, BigDecimal rightVolume) { }

    record BinarySettlementRow(
            Long id,
            Long userId,
            LocalDate settlementDate,
            Long leftUserId,
            Long rightUserId,
            BigDecimal leftVolume,
            BigDecimal rightVolume,
            BigDecimal matchedVolume,
            BigDecimal amountUsdt,
            BigDecimal dailyCapUsdt,
            Long commissionEventId,
            String status) { }

    record BinaryCommissionEventRow(
            Long userId,
            String settlementNo,
            BigDecimal matchedVolume,
            BigDecimal amountUsdt,
            String remark,
            int coolingDays) { }

    record AppBinaryCommissionEventRow(
            Long id,
            BigDecimal amountUsdt,
            String status,
            LocalDateTime createdAt,
            LocalDateTime unlockAt) { }
}
