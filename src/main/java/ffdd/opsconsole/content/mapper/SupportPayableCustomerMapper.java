package ffdd.opsconsole.content.mapper;

import ffdd.opsconsole.commerce.facade.SupportPayableOrderReadFacade;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Only the explicitly scoped workbench projection is available here. */
@SuppressWarnings("MybatisPlusBaseMapper")
public interface SupportPayableCustomerMapper {
    @Select("SELECT NOW(6)")
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    LocalDateTime evaluatedAt();

    record Customer(long customerId, String customerNo, String nickname, Long agentAdminId, String agentName) {}

    String CUSTOMER_NO = "CONCAT('U', LPAD(scope_customer.id, GREATEST(8, LENGTH(CAST(scope_customer.id AS CHAR))), '0'))";

    // A single-customer lookup authorizes even customers with no orders, so absence is distinguishable from denial.
    @Select("""
        <script>
        SELECT scope_customer.id customerId,
        """ + CUSTOMER_NO + """
               AS customerNo, scope_customer.nickname, scope_binding.agent_admin_id agentAdminId,
               COALESCE(NULLIF(TRIM(ad.nickname),''),ad.username) agentName
          FROM nx_user scope_customer
          <if test="customerId == null">
            JOIN (
        """ + SupportPayableOrderReadFacade.CANDIDATE_CUSTOMERS + """
            ) buyer ON buyer.user_id=scope_customer.id
          </if>
          LEFT JOIN nx_support_agent_user_assignment scope_binding ON scope_binding.user_id=scope_customer.id AND
        """ + SupportBindingMapper.UNIQUE_SCOPE_BINDING + """
           AND NOT EXISTS (SELECT 1 FROM nx_support_agent_user_assignment other
                            WHERE other.user_id=scope_binding.user_id AND other.id&lt;&gt;scope_binding.id
                              AND other.status='ACTIVE' AND other.is_deleted=0)
          LEFT JOIN nx_admin ad ON ad.id=scope_binding.agent_admin_id
         WHERE scope_customer.sandbox=0
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + """
          <if test="scope.mode.name() != 'ALL' or scope.requestedGroupId != null or scope.requestedAgentId != null">
            AND ad.id IS NOT NULL
          </if>
          <if test="customerId != null">AND scope_customer.id=#{customerId}</if>
          <if test="keyword != null">
            AND (LOCATE(#{keyword},scope_customer.nickname)&gt;0 OR CAST(scope_customer.id AS CHAR)=#{keyword}
                 OR
        """ + CUSTOMER_NO + """
                 =#{keyword})
          </if>
        </script>
        """)
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    List<Customer> customers(@Param("scope") ReadScope scope, @Param("keyword") String keyword,
                             @Param("customerId") Long customerId);
}
