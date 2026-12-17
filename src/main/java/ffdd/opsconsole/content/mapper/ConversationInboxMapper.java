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
    record Fact(Long id, String conversationNo, Long userId, String ownerAgentId, String ownerAgentName,
                String customerNickname, String conversationType, String status, LocalDateTime lastMessageAt,
                LocalDateTime updatedAt, Long version, Boolean archived, Integer unreadCount,
                Long pendingReplyCount, LocalDateTime pendingReplySince) {}

    @Select("""
        <script>
        SELECT c.id, c.conversation_no, c.user_id, CAST(sa.agent_admin_id AS CHAR) AS ownerAgentId,
          COALESCE(NULLIF(a.nickname,''),a.username,'待分配') AS ownerAgentName, scope_customer.nickname AS customerNickname,
          c.conversation_type,c.status,c.last_message_at,c.updated_at,c.version,c.archived,c.unread_count,
          (SELECT COUNT(*) FROM nx_conversation_message m
           WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0 AND m.sender_type='user'
             AND m.id>COALESCE(cursor_row.through_message_id,0)) AS pendingReplyCount,
          (SELECT MIN(m.created_at) FROM nx_conversation_message m
           WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0 AND m.sender_type='user'
             AND m.id>COALESCE(cursor_row.through_message_id,0)) AS pendingReplySince
        FROM nx_conversation c
        JOIN nx_user scope_customer ON scope_customer.id=c.user_id
        LEFT JOIN nx_support_agent_user_assignment sa ON sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0
        LEFT JOIN nx_admin a ON a.id=sa.agent_admin_id
        LEFT JOIN nx_support_reply_cursor cursor_row ON cursor_row.conversation_no=c.conversation_no
        WHERE c.is_deleted=0
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + " ORDER BY COALESCE(c.last_message_at,c.updated_at,c.created_at) DESC,c.id DESC</script>")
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
