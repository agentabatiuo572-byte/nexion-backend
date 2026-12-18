package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface D1CustomerIdentityMapper {
    @Select("""
            <script>
            SELECT u.id userId, u.nickname,
                   u.avatar_url avatarObjectKey, COALESCE(NULLIF(a.nickname,''),a.username) supportAdvisorName,
                   a.username supportAdvisorAccount, IF(a.is_deleted=0,a.`alias`,NULL) supportAdvisorAlias
              FROM nx_user u
              LEFT JOIN nx_support_agent_user_assignment scope_binding
                ON scope_binding.user_id=u.id AND
            """ + SupportBindingMapper.UNIQUE_SCOPE_BINDING + """
              LEFT JOIN nx_admin a ON a.id=scope_binding.agent_admin_id
             WHERE u.is_deleted=0 AND u.id IN
            <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<Customer> customers(@Param("ids") Collection<Long> ids);

    record Customer(Long userId, String nickname, String avatarObjectKey, String supportAdvisorName,
                    String supportAdvisorAccount, String supportAdvisorAlias) {}
}
