package ffdd.opsconsole.user.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Read-only projections across the current invitation tree, orders and E4 refund bills. */
@Mapper
@SuppressWarnings("MybatisPlusBaseMapper")
public interface TeamStatisticsMapper {
    record Cut(LocalDateTime observedAt, long users, long orders) {}
    record AnalysisRoot(int sandbox, boolean deleted) {}

    @Select("SELECT sandbox, is_deleted AS deleted FROM nx_user WHERE id = #{id}")
    AnalysisRoot analysisRoot(@Param("id") long id);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id = #{id})")
    boolean robotExists(@Param("id") long id);

    record UserRow(long id, long sponsorId, int sandbox, boolean deleted, String nickname,
                   LocalDateTime registeredAt, long expected) {}
    record OrderRow(long userId, LocalDateTime paidAt, BigDecimal amountUsdt, boolean refunded,
                    BigDecimal refundedUsdt) {}
    record CurrentUser(long id, Integer deleted, String nickname, String status, String vRank) {
        public boolean active() { return Integer.valueOf(0).equals(deleted); }
    }

    @Select("""
            <script>
            SELECT id, is_deleted AS deleted, CASE WHEN is_deleted = 0 THEN nickname END AS nickname,
                   CASE WHEN is_deleted = 0 THEN COALESCE(status, 'ACTIVE') END AS status,
                   CASE WHEN is_deleted = 0 THEN v_rank END AS vRank
              FROM nx_user
             WHERE sandbox = #{sandbox} AND id IN
               <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<CurrentUser> currentUsers(@Param("ids") List<Long> ids, @Param("sandbox") Integer sandbox);

    @Select("""
            SELECT CURRENT_TIMESTAMP(6) AS observedAt, COUNT(*) AS users,
                   (SELECT COUNT(*) FROM nx_order) AS orders
              FROM nx_user
            """)
    Cut cut();

    String CANDIDATE = "(" + UserOpsMapper.C1_VALID_PAID_ORDER + """
            ) OR (o.is_deleted = 0 AND o.amount_usdt > 0
              AND o.payment_status = 'REFUNDED' AND o.order_status = 'REFUNDED')
            """;

    // Count the same candidate set independently, so a short order read affects only its owners.
    @Select("""
            SELECT u.id, COALESCE(u.sponsor_user_id, 0) AS sponsorId, u.sandbox, u.is_deleted AS deleted,
                   u.nickname, u.created_at AS registeredAt,
                   COALESCE(t.expected, 0) AS expected
              FROM nx_user u
              LEFT JOIN (SELECT o.user_id, COUNT(*) AS expected FROM nx_order o WHERE
            """ + CANDIDATE + " GROUP BY o.user_id) t ON t.user_id = u.id")
    List<UserRow> users();

    // nx_wallet_bill.bill_no is unique. Reading at order grain also keeps a bundle as one payment.
    @Select("""
            SELECT o.user_id AS userId, o.paid_at AS paidAt, o.amount_usdt AS amountUsdt,
                   o.order_status = 'REFUNDED' AS refunded, COALESCE(o.refund_amount_usdt, b.amount) AS refundedUsdt
              FROM nx_order o
              LEFT JOIN nx_wallet_bill b ON o.order_status = 'REFUNDED' AND o.refund_amount_usdt IS NULL
               AND b.user_id = o.user_id AND b.bill_no = CONCAT('E4-BILL-', o.order_no)
               AND b.type = 'ORDER_REFUND' AND b.token = 'USDT' AND b.direction = 'IN' AND b.deleted = 0
             WHERE
            """ + CANDIDATE)
    List<OrderRow> orders();
}
