package ffdd.opsconsole.content.mapper;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** B310 uses the same live assignments for source totals and both customer lists. */
@SuppressWarnings("MybatisPlusBaseMapper")
public interface SupportBindingSourceMapper {
    record Current(long customerId, long assignmentId, long agentId, long version, String source) {}

    @Select("SELECT UTC_TIMESTAMP(6)")
    LocalDateTime nowUtc();

    @Select("""
        <script>
        SELECT scope_customer.id customerId,scope_binding.id assignmentId,
               scope_binding.agent_admin_id agentId,scope_binding.version,scope_binding.source
          FROM nx_support_agent_user_assignment scope_binding
          JOIN nx_user scope_customer ON scope_customer.id=scope_binding.user_id
          JOIN nx_admin agent ON agent.id=scope_binding.agent_admin_id
         WHERE scope_customer.sandbox=0 AND
        """ + SupportBindingMapper.UNIQUE_SCOPE_BINDING + """
           AND NOT EXISTS (SELECT 1 FROM nx_support_agent_user_assignment other
             WHERE other.user_id=scope_customer.id AND other.id&lt;&gt;scope_binding.id
               AND other.status='ACTIVE' AND other.is_deleted=0)
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + """
         ORDER BY scope_customer.id
        </script>
        """)
    List<Current> current(@Param("scope") ReadScope scope);
}
