package ffdd.opsconsole.growth.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AppEarningGoalMapper extends BaseMapper<Object> {
    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    Long activeUser(@Param("userId") Long userId);

    @Select("""
            SELECT id,user_id AS userId,target_usdt AS targetUsdt,deadline_at AS deadlineAt,
                   achieved,achieved_at AS achievedAt,created_at AS createdAt,updated_at AS updatedAt
              FROM nx_earning_goal
             WHERE user_id=#{userId} AND is_deleted=0
             ORDER BY achieved ASC, deadline_at ASC, id DESC
            """)
    List<GoalRow> list(@Param("userId") Long userId);

    @Select("""
            SELECT id,user_id AS userId,target_usdt AS targetUsdt,deadline_at AS deadlineAt,
                   achieved,achieved_at AS achievedAt,created_at AS createdAt,updated_at AS updatedAt
              FROM nx_earning_goal
             WHERE user_id=#{userId} AND is_deleted=0
             ORDER BY id DESC LIMIT 1
            """)
    GoalRow latest(@Param("userId") Long userId);

    @Select("""
            SELECT id,user_id AS userId,target_usdt AS targetUsdt,deadline_at AS deadlineAt,
                   achieved,achieved_at AS achievedAt,created_at AS createdAt,updated_at AS updatedAt
              FROM nx_earning_goal
             WHERE id=#{goalId} AND user_id=#{userId} AND is_deleted=0
             """)
    GoalRow findById(@Param("userId") Long userId, @Param("goalId") Long goalId);

    @Select("""
            SELECT COALESCE(SUM(reward_usdt),0)
              FROM nx_visible_compute_receipt
             WHERE user_id=#{userId} AND is_deleted=0
               AND UPPER(earning_status) IN ('POSTED','SUCCESS','SETTLED','CREDITED','PAID')
            """)
    BigDecimal lifetimeEarnings(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_earning_goal
              (user_id,target_usdt,deadline_at,achieved,created_at,updated_at,is_deleted)
            VALUES (#{userId},#{targetUsdt},#{deadlineAt},0,NOW(),NOW(),0)
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insert(GoalInsert goal);

    @Update("""
            UPDATE nx_earning_goal SET achieved=#{achieved},
                   achieved_at=CASE WHEN #{achieved}=1 THEN COALESCE(achieved_at,NOW()) ELSE NULL END,
                   updated_at=NOW()
             WHERE id=#{goalId} AND user_id=#{userId} AND is_deleted=0
            """)
    int updateStatus(@Param("userId") Long userId, @Param("goalId") Long goalId,
                     @Param("achieved") boolean achieved);

    @Update("""
            UPDATE nx_earning_goal SET is_deleted=1, deleted_at=NOW(), updated_at=NOW()
             WHERE id=#{goalId} AND user_id=#{userId} AND is_deleted=0
            """)
    int softDelete(@Param("userId") Long userId, @Param("goalId") Long goalId);

    @Select("""
            SELECT id,user_id AS userId,target_usdt AS targetUsdt,deadline_at AS deadlineAt,
                   achieved,achieved_at AS achievedAt,created_at AS createdAt,updated_at AS updatedAt
              FROM nx_robot_earning_goal
             WHERE user_id=#{userId} AND deleted_at IS NULL
             ORDER BY achieved ASC, deadline_at ASC, id DESC
            """)
    List<GoalRow> robotList(@Param("userId") long userId);

    @Select("""
            SELECT id,user_id AS userId,target_usdt AS targetUsdt,deadline_at AS deadlineAt,
                   achieved,achieved_at AS achievedAt,created_at AS createdAt,updated_at AS updatedAt
              FROM nx_robot_earning_goal
             WHERE id=#{goalId} AND user_id=#{userId} AND deleted_at IS NULL
            """)
    GoalRow robotById(@Param("userId") long userId, @Param("goalId") long goalId);

    @Select("""
            SELECT COALESCE(SUM(w.amount),0)
              FROM nx_robot_device d JOIN nx_robot_device_earning e ON e.device_id=d.id
              JOIN nx_robot_wallet_entry w ON w.user_id=d.user_id
               AND w.bill_no=CONCAT('RE:',d.id,':',e.business_day,':USDT')
               AND w.category='earnings' AND w.asset='USDT' AND w.amount>0
             WHERE d.user_id=#{userId}
            """)
    BigDecimal robotLifetimeEarnings(@Param("userId") long userId);

    @Insert("""
            INSERT INTO nx_robot_earning_goal(user_id,target_usdt,deadline_at)
            VALUES (#{userId},#{targetUsdt},#{deadlineAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertRobot(GoalInsert goal);

    @Update("""
            UPDATE nx_robot_earning_goal SET updated_at=IF(achieved=#{achieved},updated_at,NOW(6)),
                   achieved_at=CASE WHEN #{achieved}=1 THEN COALESCE(achieved_at,NOW(6)) ELSE NULL END,
                   achieved=#{achieved}
             WHERE id=#{goalId} AND user_id=#{userId} AND deleted_at IS NULL
            """)
    int updateRobotStatus(@Param("userId") long userId, @Param("goalId") long goalId,
                          @Param("achieved") boolean achieved);

    @Update("""
            UPDATE nx_robot_earning_goal SET deleted_at=NOW(6),updated_at=NOW(6)
             WHERE id=#{goalId} AND user_id=#{userId} AND deleted_at IS NULL
            """)
    int softDeleteRobot(@Param("userId") long userId, @Param("goalId") long goalId);

    record GoalRow(Long id, Long userId, BigDecimal targetUsdt, LocalDateTime deadlineAt,
                    boolean achieved, LocalDateTime achievedAt, LocalDateTime createdAt,
                    LocalDateTime updatedAt) { }

    class GoalInsert {
        private Long id;
        private final Long userId;
        private final BigDecimal targetUsdt;
        private final LocalDateTime deadlineAt;

        public GoalInsert(Long userId, BigDecimal targetUsdt, LocalDateTime deadlineAt) {
            this.userId = userId;
            this.targetUsdt = targetUsdt;
            this.deadlineAt = deadlineAt;
        }

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getUserId() { return userId; }
        public BigDecimal getTargetUsdt() { return targetUsdt; }
        public LocalDateTime getDeadlineAt() { return deadlineAt; }
    }
}
