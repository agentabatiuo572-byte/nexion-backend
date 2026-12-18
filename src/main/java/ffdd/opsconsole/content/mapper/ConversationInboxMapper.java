package ffdd.opsconsole.content.mapper;

import com.fasterxml.jackson.annotation.JsonInclude;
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
                Long pendingReplyCount, LocalDateTime pendingReplySince,
                @JsonInclude(JsonInclude.Include.NON_NULL) String routeState,
                @JsonInclude(JsonInclude.Include.NON_NULL) Long routeGroupId) {}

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
        <choose><when test="includeRouting">
          ,CASE WHEN sa.agent_admin_id IS NOT NULL THEN NULL
            WHEN route.customer_id IS NULL THEN 'GLOBAL_UNROUTED'
            WHEN route.hits!=1 OR route.openRows!=1 THEN 'UNKNOWN'
            WHEN route.groupId IS NULL THEN 'GLOBAL_UNROUTED'
            WHEN scope_group.id IS NOT NULL THEN 'GROUP'
            ELSE 'UNKNOWN' END routeState,
          CASE WHEN sa.agent_admin_id IS NULL AND route.hits=1 AND route.openRows=1
               THEN scope_group.id END routeGroupId
        </when><otherwise>,NULL routeState,NULL routeGroupId</otherwise></choose>
        FROM nx_conversation c
        JOIN nx_user scope_customer ON scope_customer.id=c.user_id
        <if test="includeRouting">
          LEFT JOIN (SELECT customer_id, COUNT(*) hits, SUM(ends_at IS NULL) openRows, MIN(group_id) groupId
                     FROM nx_support_customer_route_history
                     WHERE starts_at &lt;= UTC_TIMESTAMP(6) AND (ends_at IS NULL OR ends_at &gt; UTC_TIMESTAMP(6))
                     GROUP BY customer_id) route ON route.customer_id=c.user_id
          LEFT JOIN nx_support_group scope_group ON scope_group.id=route.groupId
        """ + SupportGroupMapper.GROUP_SCOPE_PREDICATE + """
        </if>
        LEFT JOIN nx_support_agent_user_assignment sa ON sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0
        LEFT JOIN nx_admin a ON a.id=sa.agent_admin_id
        LEFT JOIN nx_support_reply_cursor cursor_row ON cursor_row.conversation_no=c.conversation_no
        WHERE c.is_deleted=0
        """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + " ORDER BY COALESCE(c.last_message_at,c.updated_at,c.created_at) DESC,c.id DESC</script>")
    List<Fact> facts(@Param("scope") ReadScope scope, @Param("includeRouting") boolean includeRouting);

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

    record PageKey(long id, boolean robot) {}

    @SelectProvider(type=PageSql.class,method="count")
    long pageCount(Map<String,Object> parameters);

    @SelectProvider(type=PageSql.class,method="keys")
    List<PageKey> pageKeys(Map<String,Object> parameters);

    @SelectProvider(type=PageSql.class,method="details")
    List<ContentConversationView> pageDetails(Map<String,Object> parameters);

    final class PageSql {
        private PageSql() {}
        // Apply one visibility predicate before LIMIT. A supervisor's personal and managed scopes can overlap.
        private static final String VISIBLE = """
                JOIN nx_user scope_customer ON scope_customer.id=c.user_id
                WHERE c.is_deleted=0 AND ((1=1
                """ + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + """
                ) <if test='includePersonal'>OR (scope_customer.is_deleted=0 AND
                """ + SupportBindingMapper.SCOPE_PERSONAL_BINDING + ")</if>) ";

        private static final String KEYS = ConversationMapper.SCOPED_COUNT_BASE
                .replace("<script>","").replace("</script>","")
                .replace("SELECT COUNT(*)","""
                        SELECT c.id,0 AS robot,CAST(c.conversation_no AS BINARY) cursorNo,
                          <choose><when test="updatedAfter != null">c.updated_at</when>
                          <otherwise>COALESCE(c.last_message_at,c.updated_at,c.created_at)</otherwise></choose> sortAt
                        """)
                .replace("WHERE c.is_deleted=0",VISIBLE) + """
                <if test="includeRobots">
                  UNION ALL
                  SELECT c.id,1 AS robot,CAST(c.conversation_no AS BINARY) cursorNo,m.created_at sortAt
                  FROM nx_robot_account r JOIN nx_admin a ON a.id=r.support_agent_id
                  JOIN nx_robot_conversation c ON r.id=c.user_id
                  LEFT JOIN nx_robot_support_message m ON m.id=c.last_message_id
                  WHERE r.enabled=1 AND r.support_agent_id=#{scope.actorId}
                  <if test="userId != null">AND r.id=#{userId}</if>
                  <if test="keyword != null and keyword != ''">
                    AND (LOCATE(BINARY LOWER(#{keyword}),BINARY LOWER(r.nickname))>0
                      OR CAST(r.id AS CHAR)=#{keyword} OR CONCAT('u',r.id)=LOWER(#{keyword})
                      OR LOCATE(BINARY LOWER(#{keyword}),BINARY LOWER(c.conversation_no))>0)
                  </if>
                </if>
                """;

        private static final String FROM = " FROM (" + KEYS + """
                ) visible_conversations
                <if test="updatedAfter != null">
                  WHERE (sortAt &gt; #{updatedAfter}
                    <if test="afterConversationNo != null">
                      OR (sortAt=#{updatedAfter} AND cursorNo &gt; CAST(#{afterConversationNo} AS BINARY))
                    </if>)
                </if>
                """;

        public static String count() {
            return "<script>SELECT COUNT(*)" + FROM + "</script>";
        }

        public static String keys() {
            return "<script>SELECT id,robot" + FROM + """
                    <choose><when test="updatedAfter != null">ORDER BY sortAt,cursorNo</when>
                      <otherwise>ORDER BY sortAt DESC,id DESC,robot DESC</otherwise></choose>
                    LIMIT #{pageSize} OFFSET #{offset}
                    </script>
                    """;
        }

        public static String details(Map<String,Object> parameters) {
            String sql=ConversationMapper.SCOPED_PAGE_BASE.replace("WHERE c.is_deleted=0",VISIBLE + """
                    AND c.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
                    """);
            return parameters.get("updatedAfter")==null
                    ? sql.replace("c.last_message AS lastMessage,", "NULL AS lastMessage,") : sql;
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
