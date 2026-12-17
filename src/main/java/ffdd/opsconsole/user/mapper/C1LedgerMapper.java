package ffdd.opsconsole.user.mapper;

import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import java.math.BigDecimal;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** C1 uses both the business type and the remark, independently of the D4 bill type. */
public interface C1LedgerMapper {
    String KIND = "UPPER(CONCAT_WS(' ', l.biz_type, l.remark))";
    // Incoming team commission satisfies both rules without scanning the remark.
    String INCOME = "UPPER(TRIM(l.direction)) = 'IN' AND (l.biz_type = _binary'TEAM_COMMISSION' OR " + KIND;
    String EARNING = INCOME + " REGEXP 'EARNING|REWARD|COMMISSION|MINING|YIELD|STAKING')";
    String COMMISSION = INCOME + " REGEXP 'REFERRAL|TEAM|COMMISSION')";
    String EXCHANGE = KIND + " REGEXP 'EXCHANGE|SWAP|CONVERT'";
    String STAKING = KIND + " REGEXP 'STAKING|STAKE|YIELD'";
    // DirectReferralService writes this literal plus a hex UUID. Neither can contain an
    // exchange or staking keyword. Other commissions still require both remark checks.
    String DIRECT_RELEASE = "l.biz_type = _binary'TEAM_COMMISSION' AND "
            + "REGEXP_LIKE(l.remark, '^Direct referral wallet release [|] DR-[0-9A-F]{32}$', 'c')";

    record Totals(String asset, long throughId, long total, BigDecimal net,
                  long earnings, BigDecimal earned, BigDecimal commission, long exchanges, long stakes,
                  long depositRows) {}

    @Select("SELECT l.asset, MAX(l.id) AS throughId, COUNT(*) AS total,"
            + " SUM(IF(UPPER(l.direction) IN ('IN','CREDIT'), l.amount, -l.amount)) AS net,"
            + " SUM(IF(" + EARNING + ", 1, 0)) AS earnings,"
            + " SUM(IF(" + EARNING + ", l.amount, 0)) AS earned,"
            + " SUM(IF(" + COMMISSION + ", l.amount, 0)) AS commission,"
            + " SUM(CASE WHEN " + DIRECT_RELEASE + " THEN 0 WHEN " + EXCHANGE + " THEN 1 ELSE 0 END) AS exchanges,"
            + " SUM(CASE WHEN " + DIRECT_RELEASE + " THEN 0 WHEN " + STAKING + " THEN 1 ELSE 0 END) AS stakes,"
            + " SUM(IF(l.biz_type IN ('CHAIN_TOPUP','DEPOSIT','TOPUP','CARD_TOPUP','VIETQR_DEPOSIT'),1,0)) AS depositRows"
            + " FROM nx_wallet_ledger l WHERE l.user_id = #{userId} AND l.is_deleted = 0 GROUP BY l.asset")
    List<Totals> totals(@Param("userId") long userId);

    // Superset of the non-ledger sources in supportCredits and supportCreditAnomalies.
    // HDPAY settlement is attributed via the customer's VietQR intent.
    @Select("""
            SELECT EXISTS (SELECT 1 FROM nx_deposit_order WHERE user_id=#{userId} AND is_deleted=0)
                OR EXISTS (SELECT 1 FROM nx_topup_card_admission WHERE user_id=#{userId} AND is_deleted=0)
                OR EXISTS (SELECT 1 FROM nx_payment_record WHERE user_id=#{userId} AND is_deleted=0
                            AND payment_status IN ('CONFIRMED','CREDITED','SUCCESS'))
                OR EXISTS (SELECT 1 FROM nx_vietqr_reconciliation WHERE user_id=#{userId} AND is_deleted=0)
                OR EXISTS (SELECT 1 FROM nx_vietqr_intent WHERE user_id=#{userId} AND is_deleted=0)
                OR EXISTS (SELECT 1 FROM nx_purchase_payment_intent WHERE user_id=#{userId})
            """)
    boolean hasDepositSource(@Param("userId") long userId);

    @Select("SELECT COUNT(*) FROM nx_wallet_ledger WHERE user_id = #{userId} AND is_deleted = 0")
    long count(@Param("userId") long userId);

    @Select("""
            <script>
            SELECT l.id, l.user_id AS userId,
                   CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) AS userNo,
                   u.nickname, l.biz_no AS bizNo, l.biz_type AS bizType, l.asset, l.direction,
                   l.amount, l.balance_after AS balanceAfter, l.status, l.remark,
                   l.created_at AS createdAt, l.updated_at AS updatedAt
              FROM nx_wallet_ledger l
              JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.user_id = #{userId} AND l.is_deleted = 0 AND l.id &lt;= #{throughId}
               AND
            """ + "<choose><when test='earnings'>" + EARNING + "</when><otherwise>" + EXCHANGE + "</otherwise></choose>"
            + " ORDER BY l.created_at DESC, l.id DESC LIMIT #{pageSize} OFFSET #{offset}</script>")
    List<TreasuryLedgerBillView> page(@Param("userId") long userId, @Param("throughId") long throughId,
                                      @Param("earnings") boolean earnings, @Param("pageSize") int pageSize,
                                      @Param("offset") long offset);
}
