package ffdd.opsconsole.finance.mapper;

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
    String RECORDS_FILTER = """
            FROM nx_purchase_payment_intent p
            WHERE (#{status} IS NULL OR p.status=#{status})
              AND (#{method} IS NULL OR p.payment_method=#{method})
            <if test='userId != null'>AND p.user_id=#{userId}</if>
            <if test='keyword != null'>
              AND (p.intent_no LIKE CONCAT('%',#{keyword},'%') OR CAST(p.user_id AS CHAR)=#{keyword})
            </if>
            """ + FinanceCustomerOrderSql.CREATED_AT
            + FinanceCustomerOrderSql.START + "p.user_id" + FinanceCustomerOrderSql.END;

    @Select("<script>SELECT COUNT(*) " + RECORDS_FILTER + "</script>")
    long countRecords(@Param("status") String status, @Param("method") String method,
                      @Param("userId") Long userId, @Param("keyword") String keyword, @Param("date") BusinessDateWindow date,
                      @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId);

    @Select("<script>SELECT p.* " + RECORDS_FILTER + " ORDER BY p.created_at DESC LIMIT #{limit} OFFSET #{offset}</script>")
    @ResultMap("purchaseRows")
    List<Map<String,Object>> records(@Param("status") String status, @Param("method") String method,
            @Param("userId") Long userId, @Param("keyword") String keyword, @Param("date") BusinessDateWindow date,
            @Param("scope") ReadScope scope, @Param("advisorAdminId") Long advisorAdminId,
            @Param("limit") int limit, @Param("offset") long offset);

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
