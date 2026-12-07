package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.shared.customer.CustomerPhoneSql;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.shared.canonical.mapper.PurchaseGateQuotaMapper;
import ffdd.opsconsole.promotion.mapper.PromotionMapper;
import ffdd.opsconsole.shared.canonical.mapper.HardwareQuotaPurchaseMapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.*;
import org.apache.ibatis.annotations.*;

/** Statements are server-owned SQL; all request values use bound parameters. */
public interface PurchasePaymentMapper extends BaseMapper<Object>, HardwareQuotaPurchaseMapper, PurchaseGateQuotaMapper {
    String REFUND_OWNER_UNAVAILABLE = "PURCHASE_PAYMENT_REFUND_OWNER_UNAVAILABLE";
    String REFUND_WALLET_UNAVAILABLE = "PURCHASE_PAYMENT_REFUND_WALLET_UNAVAILABLE";
    String REFUND_OWNER_AVAILABLE = "u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=0";
    String ADMIN_RECORD_COLUMNS = """
            SELECT p.*, CASE WHEN p.bank_provider='ALLPAY' THEN
                CASE WHEN NOT EXISTS (SELECT 1 FROM nx_user u WHERE u.id=p.user_id AND
            """ + REFUND_OWNER_AVAILABLE + ") THEN '" + REFUND_OWNER_UNAVAILABLE + "'" + """
                     WHEN NOT EXISTS (SELECT 1 FROM nx_user_wallet w
                                      WHERE w.user_id=p.user_id AND w.is_deleted=0)
            """ + " THEN '" + REFUND_WALLET_UNAVAILABLE + "' END END AS refund_wallet_block_reason ";

    String RECORDS_FILTER = """
            FROM nx_purchase_payment_intent p
            WHERE (#{status} IS NULL OR p.status=#{status})
              AND (#{method} IS NULL OR p.payment_method=#{method})
            <if test='userId != null'>AND p.user_id=#{userId}</if>
            <if test='keyword != null'>
              AND (p.intent_no LIKE CONCAT('%',#{keyword},'%') OR CAST(p.user_id AS CHAR)=#{keyword})
            </if>
            """ + FinanceCustomerOrderSql.CREATED_AT
            + FinanceCustomerOrderSql.START + "p.user_id" + FinanceCustomerOrderSql.END + CustomerPhoneSql.FILTER_START + "p.user_id" + CustomerPhoneSql.FILTER_END;

    @Select("<script>SELECT COUNT(*) " + RECORDS_FILTER + "</script>")
    long countRecords(@Param("status") String status, @Param("method") String method,
                      @Param("userId") Long userId, @Param("keyword") String keyword, @Param("date") BusinessDateWindow date,
                      @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId);

    @Select("<script>" + ADMIN_RECORD_COLUMNS + RECORDS_FILTER + " ORDER BY p.created_at DESC LIMIT #{limit} OFFSET #{offset}</script>")
    @ResultMap("purchaseRows")
    List<Map<String,Object>> records(@Param("status") String status, @Param("method") String method,
            @Param("userId") Long userId, @Param("keyword") String keyword, @Param("date") BusinessDateWindow date,
            @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId,
            @Param("limit") int limit, @Param("offset") long offset);

    @Select(ADMIN_RECORD_COLUMNS + "FROM nx_purchase_payment_intent p WHERE p.intent_no=#{intentNo}")
    @ResultMap("purchaseRows")
    Map<String,Object> adminRecord(@Param("intentNo") String intentNo);

    @Select("SELECT u.id FROM nx_user u WHERE u.id=#{userId} AND " + REFUND_OWNER_AVAILABLE + " FOR UPDATE")
    Long lockRefundWalletOwner(@Param("userId") long userId);

    @Select("""
            <script>
            SELECT intent_no,txid,log_index,CAST(amount AS CHAR) amount,block_number,block_hash,confirmations,status
              FROM nx_purchase_payment_arrival WHERE intent_no IN
            <foreach collection='intentNos' item='no' open='(' separator=',' close=')'>#{no}</foreach>
             ORDER BY id
            </script>
            """)
    List<Map<String,Object>> recordArrivals(@Param("intentNos") List<String> intentNos);

    @SelectProvider(type=PromotionMapper.StatementProvider.class,method="statement")
    @Lang(PromotionMapper.PreparedSqlDriver.class) @Options(useCache=false)
    @Results(id="purchaseRows",value={@Result(column="expires_at",property="expires_at",javaType=java.sql.Timestamp.class),
        @Result(column="confirmed_at",property="confirmed_at",javaType=java.sql.Timestamp.class),
        @Result(column="created_at",property="created_at",javaType=java.sql.Timestamp.class),
        @Result(column="updated_at",property="updated_at",javaType=java.sql.Timestamp.class)})
    List<Map<String,Object>> rows(@Param("sql") String sql,@Param("args") Object... args);
    @UpdateProvider(type=PromotionMapper.StatementProvider.class,method="statement")
    @Lang(PromotionMapper.PreparedSqlDriver.class)
    int write(@Param("sql") String sql,@Param("args") Object... args);
    default Map<String,Object> one(String sql,Object... args) {
        var rows=rows(sql,args);
        if(rows.size()>1)throw new IllegalStateException("PURCHASE_PAYMENT_EXPECTED_SINGLE_ROW");
        return rows.isEmpty()?null:rows.get(0);
    }
}
