package ffdd.opsconsole.content.mapper;

import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;

/** Same live binding, group queue and super-admin filters as the paged inbox. */
public interface ConversationInboxMapper {
    record Fact(String conversationNo, Long userId, Long owner, Long version, Boolean archived,
                Integer unread, Long repliedThrough, LocalDateTime pendingSince) {}

    @Select("""
        <script>
        SELECT c.conversation_no, c.user_id,
          (SELECT sa.agent_admin_id FROM nx_support_agent_user_assignment sa
           WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0) AS owner,
          c.version, c.archived, c.unread_count AS unread, cursor_row.through_message_id AS repliedThrough,
          (SELECT MIN(m.created_at) FROM nx_conversation_message m
           WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0 AND m.sender_type='user'
             AND m.id>COALESCE(cursor_row.through_message_id,0)) AS pending_since
        FROM nx_conversation c
        JOIN nx_user scope_customer ON scope_customer.id=c.user_id
        LEFT JOIN nx_support_reply_cursor cursor_row ON cursor_row.conversation_no=c.conversation_no
        WHERE c.is_deleted=0
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + " ORDER BY c.id</script>")
    List<Fact> facts(@Param("scope") ReadScope scope);

    // Keep the original pending, timeout, transfer and author projections. Text is read only for requested rows.
    @SelectProvider(type=Sql.class, method="index")
    List<ContentConversationView> index(Map<String,Object> parameters);

    final class Sql {
        private Sql() {}
        public static String index(Map<String,Object> parameters) {
            String sql = ConversationMapper.ScopedSql.page();
            if (parameters.containsKey("dock")) {
                return sql.replace("WHERE c.is_deleted=0", "WHERE c.is_deleted=0 AND c.conversation_no=#{dock}");
            }
            return sql.replace("c.last_message AS lastMessage,", "NULL AS lastMessage,");
        }
    }

    record Preview(Long id, String conversationNo, Long version, String lastMessage) {}

    @Select("""
        <script>
        SELECT c.id,c.conversation_no,c.version,c.last_message
        FROM nx_conversation c JOIN nx_user scope_customer ON scope_customer.id=c.user_id
        WHERE c.is_deleted=0 AND c.id IN
          <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</script>")
    List<Preview> previews(@Param("scope") ReadScope scope, @Param("ids") List<Long> ids);
}
