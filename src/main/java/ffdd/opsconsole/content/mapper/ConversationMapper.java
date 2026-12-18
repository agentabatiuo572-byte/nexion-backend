package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.infrastructure.ConversationEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import org.apache.ibatis.annotations.Update;

public interface ConversationMapper extends BaseMapper<ConversationEntity> {
    @Select("SELECT conversation_no FROM nx_conversation WHERE user_id=#{userId} AND owner_agent_id=#{ownerAgentId} AND is_deleted=0 AND conversation_type IN ('advisor','support') ORDER BY id DESC LIMIT 1 FOR UPDATE")
    String currentCustomerConversation(@Param("userId") Long userId, @Param("ownerAgentId") String ownerAgentId);

    @Select("SELECT c.conversation_no FROM nx_conversation c WHERE c.user_id=#{customer} AND c.owner_agent_id IS NULL AND c.is_deleted=0 AND c.conversation_type='advisor' AND EXISTS(SELECT 1 FROM nx_conversation_message m WHERE m.conversation_no=c.conversation_no AND m.origin='WELCOME' AND m.sender_id IS NULL AND m.is_deleted=0) ORDER BY c.id DESC LIMIT 1 FOR UPDATE")
    String unassignedWelcome(Long customer);

    @Select("SELECT owner_agent_id FROM nx_conversation WHERE conversation_no=#{conversationNo} AND is_deleted=0 FOR SHARE")
    String storedPeerAgentId(@Param("conversationNo") String conversationNo);

    @Select("SELECT owner_agent_id FROM nx_conversation WHERE conversation_no=#{conversationNo} AND is_deleted=0")
    String storedPeerAgentIdForRead(@Param("conversationNo") String conversationNo);

    @Select("SELECT COALESCE(NULLIF(owner_agent_name,''),'待分配') FROM nx_conversation WHERE conversation_no=#{conversationNo} AND is_deleted=0")
    String storedPeerAgentNameForRead(@Param("conversationNo") String conversationNo);

    @Select("""
            SELECT conversation_no
              FROM nx_conversation
             WHERE user_id=#{userId}
               AND owner_agent_id=#{ownerAgentId}
               AND is_deleted=0
               AND conversation_type IN ('advisor','support')
             ORDER BY id DESC
             LIMIT 1
            """)
    String currentCustomerConversationForRead(@Param("userId") Long userId,
                                              @Param("ownerAgentId") String ownerAgentId);

    String UNASSIGNED_PEER_JOINS = """
            JOIN nx_support_agent_user_assignment sa ON sa.user_id=c.user_id
              AND sa.status='ACTIVE' AND sa.is_deleted=0
            JOIN nx_admin a ON a.id=sa.agent_admin_id AND a.status=1 AND a.is_deleted=0
            JOIN nx_support_agent_profile sp ON sp.admin_id=sa.agent_admin_id AND sp.enabled=1 AND sp.is_deleted=0
            """;

    String UNASSIGNED_PEER_FILTER = """
            WHERE c.conversation_no=#{conversationNo} AND c.is_deleted=0
              AND c.conversation_type IN ('advisor','support') AND c.owner_agent_id IS NULL
              AND CAST(sa.agent_admin_id AS CHAR)=#{staffId}
              AND NOT EXISTS (SELECT 1 FROM nx_conversation_message m
                WHERE m.conversation_no=c.conversation_no AND m.sender_type='agent' AND (m.origin IS NULL OR m.sender_id IS NOT NULL))
            """;

    @Select("""
            SELECT EXISTS (
              SELECT 1 FROM nx_conversation c
            """ + UNASSIGNED_PEER_JOINS + UNASSIGNED_PEER_FILTER + """
            )
            """)
    boolean canClaimUnassignedPeer(@Param("conversationNo") String conversationNo, @Param("staffId") String staffId);

    @Update("UPDATE nx_conversation c\n" + UNASSIGNED_PEER_JOINS + """
            SET c.owner_agent_id=CAST(sa.agent_admin_id AS CHAR),
                c.owner_agent_name=COALESCE(NULLIF(a.nickname,''),a.username)
            """ + UNASSIGNED_PEER_FILTER)
    int claimUnassignedPeer(@Param("conversationNo") String conversationNo, @Param("staffId") String staffId);

    @Update("UPDATE nx_conversation SET status='OPEN',archived=0,version=version+1,updated_at=#{now} WHERE conversation_no=#{no} AND is_deleted=0 AND status IN ('OPEN','RESOLVED','CLOSED') AND version=#{version}")
    int resumeCustomerConversation(@Param("no") String no, @Param("version") Long version, @Param("now") LocalDateTime now);
    @Insert("""
            INSERT INTO nx_conversation_timeout_segment
              (conversation_no,policy_version,warn_minutes,close_minutes)
            SELECT #{conversationNo},version,warn_minutes,close_minutes
              FROM nx_conversation_timeout_policy
             WHERE policy_key='GLOBAL' AND version>0
               AND warn_minutes BETWEEN 1 AND 30
               AND close_minutes BETWEEN 2 AND 120 AND close_minutes>warn_minutes
            """)
    int insertTimeoutSnapshot(@Param("conversationNo") String conversationNo);

    @Update("""
            UPDATE nx_conversation c SET unread_count=(
                SELECT COUNT(*) FROM nx_conversation_message m
                LEFT JOIN nx_conversation_message_receipt r ON r.message_id=m.id
                WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0 AND m.sender_type='user'
                  AND (r.message_id IS NULL OR r.receipt_status<>'read'))
            WHERE c.conversation_no=#{conversationNo} AND c.is_deleted=0
            """)
    int refreshUserUnreadCount(@Param("conversationNo") String conversationNo);
    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND status='OPEN'")
    long countOpen();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND status='TRANSFERRED' AND archived=0")
    long countIncomingPending();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND unread_count>0 AND status<>'CLOSED' AND archived=0")
    long countUnread();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND status='RESOLVED'")
    long countResolved();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND status='CLOSED'")
    long countClosed();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted=0 AND archived=1")
    long countArchived();

    @Update("UPDATE nx_conversation SET archived=#{archived},version=version+1,updated_at=#{now} WHERE conversation_no=#{no} AND is_deleted=0 AND archived=#{previous} AND version=#{version}")
    int updateArchived(@Param("no") String no,@Param("archived") boolean archived,@Param("previous") boolean previous,@Param("version") Long version,@Param("now") LocalDateTime now);

    // Only authorized admin queries supply a scope. Keep the shared customer query alias-free.
    String CONVERSATION_KEYWORD = """
             <if test='keyword != null and keyword != ""'>
               AND (c.conversation_no LIKE CONCAT('%', #{keyword}, '%')
                    OR COALESCE((SELECT COALESCE(NULLIF(a.nickname,''),a.username) FROM nx_support_agent_user_assignment sa JOIN nx_admin a ON a.id=sa.agent_admin_id WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0),'待分配') LIKE CONCAT('%', #{keyword}, '%')
                    <if test='_parameter.containsKey("scope") and scope != null'>
                      OR EXISTS(SELECT 1 FROM nx_support_agent_user_assignment sa
                          JOIN nx_admin a ON a.id=sa.agent_admin_id AND a.is_deleted=0
                          WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0
                            AND LOCATE(LOWER(#{keyword}),LOWER(a.alias)) &gt; 0)
                    </if>
                    OR c.last_message LIKE CONCAT('%', #{keyword}, '%'))
             </if>
            """;

    String SCOPED_COUNT_BASE = """
            <script>
            SELECT COUNT(*)
              FROM nx_conversation c
             WHERE c.is_deleted=0
             <if test='archived != null'>AND c.archived=#{archived}</if>
             <if test='status != null and status != ""'>AND c.status=UPPER(#{status})</if>
             <if test='type != null and type != ""'>AND ((LOWER(#{type})='human' AND c.conversation_type IN ('advisor','support')) OR c.conversation_type=LOWER(#{type}))</if>
             <if test='ownerAgentId != null and ownerAgentId != ""'>AND EXISTS(SELECT 1 FROM nx_support_agent_user_assignment sa JOIN nx_support_agent_profile sp ON sp.admin_id=sa.agent_admin_id AND sp.enabled=1 AND sp.is_deleted=0 JOIN nx_admin a ON a.id=sa.agent_admin_id AND a.status=1 AND a.is_deleted=0 WHERE sa.user_id=c.user_id AND sa.agent_admin_id=#{ownerAgentId} AND sa.status='ACTIVE' AND sa.is_deleted=0)</if>
             <if test='userId != null'>AND c.user_id=#{userId}</if>
            """ + CONVERSATION_KEYWORD + """
             <if test='unreadOnly != null and unreadOnly'>AND c.unread_count &gt; 0 AND c.status &lt;&gt; 'CLOSED' AND c.archived=0</if>
            </script>
            """;
    @Select(SCOPED_COUNT_BASE)
    long countConversations(@Param("status") String status, @Param("type") String type,
                            @Param("ownerAgentId") String ownerAgentId, @Param("userId") Long userId,
                            @Param("keyword") String keyword, @Param("unreadOnly") Boolean unreadOnly,@Param("archived") Boolean archived);
    default long countConversations(String status,String type,String owner,Long user,String keyword,Boolean unread) {
        return countConversations(status,type,owner,user,keyword,unread,null);
    }

    int LAST_MESSAGE_LIMIT = 512;

    // A transfer wait or fallback can replace the header preview with system text.
    // Other system events leave the public preview in place.
    String PUBLIC_PREVIEW_KIND = "(SELECT CASE WHEN s.id IS NULL OR LEFT(m.content," + LAST_MESSAGE_LIMIT + """
            )=COALESCE(c.last_message,'')
                         THEN COALESCE(m.support_kind,h.kind,'TEXT') END
             FROM nx_conversation_message m
             LEFT JOIN nx_support_human_message h ON h.message_id=m.id
             LEFT JOIN nx_conversation_message s ON s.conversation_no=m.conversation_no
               AND s.sender_type='system' AND s.is_deleted=0 AND s.id>m.id AND s.created_at=c.last_message_at
             WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0 AND m.sender_type IN ('user','agent')
             ORDER BY m.id DESC LIMIT 1
            """;

    String SCOPED_PAGE_BASE = """
            <script>
            SELECT
              c.id,
              c.conversation_no AS conversationNo,
              c.user_id AS userId,
              c.conversation_type AS conversationType,
              c.status,
              CAST((SELECT sa.agent_admin_id FROM nx_support_agent_user_assignment sa WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0) AS CHAR) AS ownerAgentId,
              COALESCE((SELECT COALESCE(NULLIF(a.nickname,''),a.username) FROM nx_support_agent_user_assignment sa JOIN nx_admin a ON a.id=sa.agent_admin_id WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0),'待分配') AS ownerAgentName,
              c.unread_count AS unreadCount,
              c.last_message AS lastMessage,
              c.last_message_at AS lastMessageAt,
              t.from_agent_id AS transferFromAgentId,
              t.from_agent_name AS transferFromAgentName,
              t.to_type AS transferToType,
              t.to_id AS transferToId,
              t.to_name AS transferToName,
              t.reason AS transferReason,
              t.transferred_at AS transferredAt,
              c.updated_at AS updatedAt,
              c.version,
              (SELECT COALESCE(MAX(m.id),0) FROM nx_conversation_message m
                WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0
                  AND m.sender_type IN ('user','agent')) AS lastPublicMessageId,
              CASE WHEN c.status='CLOSED' AND EXISTS (
                SELECT 1 FROM nx_conversation_timeout_event e
                WHERE e.conversation_no=c.conversation_no AND e.event_type='CLOSE'
                  AND e.created_at=c.last_message_at
                  AND EXISTS (
                    SELECT 1 FROM nx_conversation_message sm
                    WHERE sm.conversation_no=c.conversation_no AND sm.is_deleted=0
                      AND sm.sender_type='system' AND sm.created_at=e.created_at
                      AND sm.content=c.last_message
                      AND NOT EXISTS (SELECT 1 FROM nx_conversation_message m
                        WHERE m.conversation_no=c.conversation_no AND m.sender_type IN ('user','agent')
                          AND m.id>sm.id)
                  )
              ) THEN 'IDLE_TIMEOUT_CLOSE' ELSE
            """ + PUBLIC_PREVIEW_KIND + """
              ) END AS lastMessageKind, c.archived,
              (SELECT COUNT(*) FROM nx_conversation_message pending_message
                LEFT JOIN nx_support_reply_cursor reply_cursor ON reply_cursor.conversation_no=pending_message.conversation_no
                WHERE pending_message.conversation_no=c.conversation_no AND pending_message.is_deleted=0
                  AND pending_message.sender_type='user'
                  AND pending_message.id>COALESCE(reply_cursor.through_message_id,0)) AS pendingReplyCount,
              (SELECT MIN(waiting.created_at) FROM nx_conversation_message waiting
                LEFT JOIN nx_support_reply_cursor handled ON handled.conversation_no=waiting.conversation_no
                WHERE waiting.conversation_no=c.conversation_no AND waiting.is_deleted=0 AND waiting.sender_type='user'
                  AND waiting.id>COALESCE(handled.through_message_id,0)) AS pendingReplySince,
              (SELECT MAX(human_message.created_at) FROM nx_conversation_message human_message
                WHERE human_message.conversation_no=c.conversation_no AND human_message.is_deleted=0
                  AND human_message.sender_type IN ('user','agent') AND human_message.origin IS NULL) AS lastHumanMessageAt,
              (SELECT nickname_user.nickname FROM nx_user nickname_user WHERE nickname_user.id=c.user_id) AS customerNickname,
              (SELECT avatar_user.avatar_url FROM nx_user avatar_user WHERE avatar_user.id=c.user_id) AS customerAvatarKey
            FROM nx_conversation c
            LEFT JOIN nx_conversation_transfer t
              ON t.conversation_no=c.conversation_no AND t.status='PENDING' AND t.is_deleted=0
            WHERE c.is_deleted=0
             <if test='archived != null'>AND c.archived=#{archived}</if>
             <if test='status != null and status != ""'>AND c.status=UPPER(#{status})</if>
             <if test='type != null and type != ""'>AND ((LOWER(#{type})='human' AND c.conversation_type IN ('advisor','support')) OR c.conversation_type=LOWER(#{type}))</if>
             <if test='ownerAgentId != null and ownerAgentId != ""'>AND EXISTS(SELECT 1 FROM nx_support_agent_user_assignment sa JOIN nx_support_agent_profile sp ON sp.admin_id=sa.agent_admin_id AND sp.enabled=1 AND sp.is_deleted=0 JOIN nx_admin a ON a.id=sa.agent_admin_id AND a.status=1 AND a.is_deleted=0 WHERE sa.user_id=c.user_id AND sa.agent_admin_id=#{ownerAgentId} AND sa.status='ACTIVE' AND sa.is_deleted=0)</if>
             <if test='userId != null'>AND c.user_id=#{userId}</if>
            """ + CONVERSATION_KEYWORD + """
             <if test='unreadOnly != null and unreadOnly'>AND c.unread_count &gt; 0 AND c.status &lt;&gt; 'CLOSED' AND c.archived=0</if>
             <if test='stableCursor != null and stableCursor and beforeId != null'>AND c.id &lt; #{beforeId}</if>
             <choose>
               <when test='stableCursor != null and stableCursor'>ORDER BY c.id DESC</when>
               <otherwise>ORDER BY COALESCE(c.last_message_at,c.updated_at,c.created_at) DESC, c.id DESC</otherwise>
             </choose>
            LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """;
    @Select(SCOPED_PAGE_BASE)
    List<ContentConversationView> pageConversations(@Param("status") String status, @Param("type") String type,
                                                     @Param("ownerAgentId") String ownerAgentId, @Param("keyword") String keyword,
                                                     @Param("userId") Long userId, @Param("unreadOnly") Boolean unreadOnly,
                                                     @Param("beforeId") Long beforeId, @Param("stableCursor") Boolean stableCursor,
                                                     @Param("pageSize") long pageSize,
                                                    @Param("offset") long offset,@Param("archived") Boolean archived);
    default List<ContentConversationView> pageConversations(String status,String type,String owner,String keyword,Long user,Boolean unread,Long before,Boolean stable,long size,long offset) {
        return pageConversations(status,type,owner,keyword,user,unread,before,stable,size,offset,null);
    }

    @Select("""
            <script>
            SELECT
              c.id,
              c.conversation_no AS conversationNo,
              c.user_id AS userId,
              c.conversation_type AS conversationType,
              c.status,
              CAST((SELECT sa.agent_admin_id FROM nx_support_agent_user_assignment sa WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0 <if test='currentRead'>FOR SHARE</if>) AS CHAR) AS ownerAgentId,
              COALESCE((SELECT COALESCE(NULLIF(a.nickname,''),a.username) FROM nx_support_agent_user_assignment sa JOIN nx_admin a ON a.id=sa.agent_admin_id WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0 <if test='currentRead'>FOR SHARE</if>),'待分配') AS ownerAgentName,
              c.unread_count AS unreadCount,
              c.last_message AS lastMessage,
              c.last_message_at AS lastMessageAt,
              t.from_agent_id AS transferFromAgentId,
              t.from_agent_name AS transferFromAgentName,
              t.to_type AS transferToType,
              t.to_id AS transferToId,
              t.to_name AS transferToName,
              t.reason AS transferReason,
              t.transferred_at AS transferredAt,
              c.updated_at AS updatedAt,
              c.version,
              (SELECT COALESCE(MAX(m.id),0) FROM nx_conversation_message m
                WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0
                  AND m.sender_type IN ('user','agent') <if test='currentRead'>FOR SHARE</if>) AS lastPublicMessageId,
              CASE WHEN c.status='CLOSED' AND EXISTS (
                SELECT 1 FROM nx_conversation_timeout_event e
                WHERE e.conversation_no=c.conversation_no AND e.event_type='CLOSE'
                  AND e.created_at=c.last_message_at
                  AND EXISTS (
                    SELECT 1 FROM nx_conversation_message sm
                    WHERE sm.conversation_no=c.conversation_no AND sm.is_deleted=0
                      AND sm.sender_type='system' AND sm.created_at=e.created_at
                      AND sm.content=c.last_message
                      AND NOT EXISTS (SELECT 1 FROM nx_conversation_message m
                        WHERE m.conversation_no=c.conversation_no AND m.sender_type IN ('user','agent')
                          AND m.id>sm.id <if test="currentRead">FOR SHARE</if>)
                    <if test="currentRead">FOR SHARE</if>
                  )
                <if test="currentRead">FOR SHARE</if>
              ) THEN 'IDLE_TIMEOUT_CLOSE' ELSE
            """ + PUBLIC_PREVIEW_KIND + """
                <if test="currentRead">FOR SHARE</if>) END AS lastMessageKind, c.archived,
              (SELECT COUNT(*) FROM nx_conversation_message pending_message
                LEFT JOIN nx_support_reply_cursor reply_cursor ON reply_cursor.conversation_no=pending_message.conversation_no
                WHERE pending_message.conversation_no=c.conversation_no AND pending_message.is_deleted=0
                  AND pending_message.sender_type='user'
                  AND pending_message.id>COALESCE(reply_cursor.through_message_id,0)
                <if test='currentRead'>FOR SHARE</if>) AS pendingReplyCount,
              (SELECT MIN(waiting.created_at) FROM nx_conversation_message waiting
                LEFT JOIN nx_support_reply_cursor handled ON handled.conversation_no=waiting.conversation_no
                WHERE waiting.conversation_no=c.conversation_no AND waiting.is_deleted=0 AND waiting.sender_type='user'
                  AND waiting.id>COALESCE(handled.through_message_id,0)
                <if test='currentRead'>FOR SHARE</if>) AS pendingReplySince,
              (SELECT MAX(human_message.created_at) FROM nx_conversation_message human_message
                WHERE human_message.conversation_no=c.conversation_no AND human_message.is_deleted=0
                  AND human_message.sender_type IN ('user','agent') AND human_message.origin IS NULL) AS lastHumanMessageAt,
              (SELECT nickname_user.nickname FROM nx_user nickname_user WHERE nickname_user.id=c.user_id) AS customerNickname,
              (SELECT avatar_user.avatar_url FROM nx_user avatar_user WHERE avatar_user.id=c.user_id) AS customerAvatarKey
            FROM nx_conversation c
            LEFT JOIN nx_conversation_transfer t
              ON t.conversation_no=c.conversation_no AND t.status='PENDING' AND t.is_deleted=0
            WHERE c.is_deleted=0 AND c.conversation_no=#{conversationNo}
            LIMIT 1
            <if test="currentRead">FOR SHARE</if>
            </script>
            """)
    ContentConversationView selectConversation(@Param("conversationNo") String conversationNo, @Param("currentRead") boolean currentRead);

    default ContentConversationView findByConversationNo(String no) { return selectConversation(no,false); }
    default ContentConversationView findCurrentByConversationNo(String no) { return selectConversation(no,true); }

    @Select("""
            SELECT id
              FROM nx_conversation
             WHERE conversation_no=#{conversationNo} AND is_deleted=0
             FOR UPDATE
            """)
    Long lockConversationHeader(@Param("conversationNo") String conversationNo);

    @Select("""
            SELECT id
              FROM nx_conversation_transfer
             WHERE conversation_no=#{conversationNo} AND status='PENDING' AND is_deleted=0
             ORDER BY id ASC
             FOR UPDATE
            """)
    List<Long> lockPendingTransfers(@Param("conversationNo") String conversationNo);

    @Select("""
            SELECT
              c.id,
              c.conversation_no AS conversationNo,
              c.user_id AS userId,
              c.conversation_type AS conversationType,
              c.status,
              CAST((SELECT sa.agent_admin_id FROM nx_support_agent_user_assignment sa WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0) AS CHAR) AS ownerAgentId,
              COALESCE((SELECT COALESCE(NULLIF(a.nickname,''),a.username) FROM nx_support_agent_user_assignment sa JOIN nx_admin a ON a.id=sa.agent_admin_id WHERE sa.user_id=c.user_id AND sa.status='ACTIVE' AND sa.is_deleted=0),'待分配') AS ownerAgentName,
              c.unread_count AS unreadCount,
              c.last_message AS lastMessage,
              c.last_message_at AS lastMessageAt,
              t.from_agent_id AS transferFromAgentId,
              t.from_agent_name AS transferFromAgentName,
              t.to_type AS transferToType,
              t.to_id AS transferToId,
              t.to_name AS transferToName,
              t.reason AS transferReason,
              t.transferred_at AS transferredAt,
              c.updated_at AS updatedAt,
              c.version,
              (SELECT COALESCE(MAX(m.id),0) FROM nx_conversation_message m
                WHERE m.conversation_no=c.conversation_no AND m.is_deleted=0
                  AND m.sender_type IN ('user','agent')) AS lastPublicMessageId,
            """ + PUBLIC_PREVIEW_KIND + """
              ) AS lastMessageKind, c.archived,
              (SELECT COUNT(*) FROM nx_conversation_message pending_message
                LEFT JOIN nx_support_reply_cursor reply_cursor ON reply_cursor.conversation_no=pending_message.conversation_no
                WHERE pending_message.conversation_no=c.conversation_no AND pending_message.is_deleted=0
                  AND pending_message.sender_type='user'
                  AND pending_message.id>COALESCE(reply_cursor.through_message_id,0)) AS pendingReplyCount,
              (SELECT MIN(waiting.created_at) FROM nx_conversation_message waiting
                LEFT JOIN nx_support_reply_cursor handled ON handled.conversation_no=waiting.conversation_no
                WHERE waiting.conversation_no=c.conversation_no AND waiting.is_deleted=0 AND waiting.sender_type='user'
                  AND waiting.id>COALESCE(handled.through_message_id,0)) AS pendingReplySince,
              (SELECT MAX(human_message.created_at) FROM nx_conversation_message human_message
                WHERE human_message.conversation_no=c.conversation_no AND human_message.is_deleted=0
                  AND human_message.sender_type IN ('user','agent') AND human_message.origin IS NULL) AS lastHumanMessageAt,
              (SELECT nickname_user.nickname FROM nx_user nickname_user WHERE nickname_user.id=c.user_id) AS customerNickname,
              (SELECT avatar_user.avatar_url FROM nx_user avatar_user WHERE avatar_user.id=c.user_id) AS customerAvatarKey
            FROM nx_conversation c
            JOIN nx_conversation_transfer t
              ON t.conversation_no=c.conversation_no AND t.status='PENDING' AND t.is_deleted=0
            WHERE c.is_deleted=0
              AND c.status='TRANSFERRED'
              AND t.transferred_at <= #{cutoff}
              AND COALESCE(t.to_type,'') <> 'standby'
            ORDER BY t.transferred_at ASC
            LIMIT #{limit}
            """)
    List<ContentConversationView> overdueTransferredConversations(@Param("cutoff") LocalDateTime cutoff,
                                                                  @Param("limit") int limit);

    @Update("""
            UPDATE nx_conversation
               SET status='TRANSFERRED', owner_agent_id=#{targetId}, owner_agent_name=#{targetName}, version=version+1, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='OPEN' AND version=#{expectedVersion} AND is_deleted=0
            """)
    int markTransferred(@Param("conversationNo") String conversationNo, @Param("targetId") String targetId,
                        @Param("targetName") String targetName, @Param("expectedVersion") Long expectedVersion,
                        @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status='TRANSFERRED',
                   owner_agent_id=#{targetId},
                   owner_agent_name=#{targetName},
                   last_message=CONCAT('Transferred to ', #{targetName}),
                   last_message_at=#{now},
                   version=version+1,
                   updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND is_deleted=0
               AND status='TRANSFERRED'
               AND version=#{expectedVersion}
            """)
    int fallbackConversation(@Param("conversationNo") String conversationNo, @Param("targetId") String targetId,
                             @Param("targetName") String targetName, @Param("expectedVersion") Long expectedVersion,
                             @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO nx_conversation_transfer
              (conversation_no,from_agent_id,from_agent_name,to_type,to_id,to_name,reason,status,operator,transferred_at,is_deleted,created_at,updated_at)
            VALUES (#{conversationNo},#{fromAgentId},#{fromAgentName},#{targetType},#{targetId},#{targetName},#{reason},'PENDING',#{operator},#{now},0,#{now},#{now})
            """)
    int insertTransfer(@Param("conversationNo") String conversationNo, @Param("fromAgentId") String fromAgentId,
                       @Param("fromAgentName") String fromAgentName, @Param("targetType") String targetType,
                       @Param("targetId") String targetId, @Param("targetName") String targetName,
                       @Param("reason") String reason, @Param("operator") String operator,
                       @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status='OPEN', owner_agent_id=#{ownerAgentId}, owner_agent_name=#{ownerAgentName}, version=version+1, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='TRANSFERRED' AND version=#{expectedVersion} AND is_deleted=0
            """)
    int acceptConversation(@Param("conversationNo") String conversationNo,
                           @Param("ownerAgentId") String ownerAgentId,
                           @Param("ownerAgentName") String ownerAgentName,
                           @Param("expectedVersion") Long expectedVersion,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation_transfer
               SET status='ACCEPTED', accepted_by=#{operator}, accepted_at=#{now}, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='PENDING' AND is_deleted=0
            """)
    int markTransferAccepted(@Param("conversationNo") String conversationNo, @Param("operator") String operator,
                             @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status='OPEN', owner_agent_id=#{fromAgentId}, owner_agent_name=#{fromAgentName}, version=version+1, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='TRANSFERRED' AND version=#{expectedVersion} AND is_deleted=0
            """)
    int returnConversation(@Param("conversationNo") String conversationNo, @Param("fromAgentId") String fromAgentId,
                           @Param("fromAgentName") String fromAgentName, @Param("expectedVersion") Long expectedVersion,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation_transfer
               SET status='RETURNED', return_reason=#{reason}, returned_by=#{operator}, returned_at=#{now}, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='PENDING' AND is_deleted=0
            """)
    int markTransferReturned(@Param("conversationNo") String conversationNo, @Param("reason") String reason,
                             @Param("operator") String operator, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET last_message=#{message},
                   last_message_at=#{now},
                   version=version+1,
                   updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND is_deleted=0
               AND status='TRANSFERRED'
               AND version=#{expectedVersion}
               AND EXISTS (
                   SELECT 1 FROM nx_conversation_transfer t
                    WHERE t.conversation_no=#{conversationNo} AND t.status='PENDING' AND t.is_deleted=0
               )
            """)
    int markTransferWait(@Param("conversationNo") String conversationNo, @Param("message") String message,
                         @Param("expectedVersion") Long expectedVersion,
                         @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation_transfer
               SET to_type='standby',
                   to_id=#{targetId},
                   to_name=#{targetName},
                   fallback_reason=#{reason},
                   fallback_by=#{operator},
                   fallback_at=#{now},
                   updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND status='PENDING' AND is_deleted=0
               AND COALESCE(to_type,'') <> 'standby'
               AND fallback_at IS NULL
            """)
    int markTransferFallback(@Param("conversationNo") String conversationNo, @Param("targetId") String targetId,
                             @Param("targetName") String targetName, @Param("reason") String reason,
                             @Param("operator") String operator, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status=CASE WHEN status IN ('RESOLVED','CLOSED') THEN 'OPEN' ELSE status END,archived=0,
                   unread_count=0,
                   last_message=#{body},
                   last_message_at=#{now},
                   version=version+1,
                   updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND is_deleted=0
               AND status=#{expectedStatus}
               AND version=#{expectedVersion}
            """)
    int replyConversation(@Param("conversationNo") String conversationNo, @Param("body") String body,
                          @Param("expectedStatus") String expectedStatus,
                          @Param("expectedVersion") Long expectedVersion,
                          @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status=CASE WHEN status IN ('RESOLVED','CLOSED') THEN 'OPEN' ELSE status END,archived=0,
                   unread_count=unread_count+1,
                   last_message=#{body},
                   last_message_at=#{now},
                   version=version+1,
                   updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND user_id=#{userId} AND is_deleted=0
               AND status=#{expectedStatus} AND status IN ('OPEN','RESOLVED','CLOSED') AND version=#{expectedVersion}
            """)
    int replyConversationAsUser(
            @Param("conversationNo") String conversationNo,
            @Param("userId") Long userId,
            @Param("body") String body,
            @Param("expectedStatus") String expectedStatus,
            @Param("expectedVersion") Long expectedVersion,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_conversation
               SET status=#{status}, version=version+1, updated_at=#{now}
             WHERE conversation_no=#{conversationNo} AND is_deleted=0
               AND status=#{expectedStatus}
               AND version=#{expectedVersion}
            """)
    int updateConversationStatus(@Param("conversationNo") String conversationNo, @Param("status") String status,
                                 @Param("expectedStatus") String expectedStatus,
                                 @Param("expectedVersion") Long expectedVersion,
                                 @Param("now") LocalDateTime now);

    @SelectProvider(type=ScopedSql.class,method="count")
    long countConversationsScoped(@Param("status") String status,@Param("type") String type,
            @Param("ownerAgentId") String owner,@Param("userId") Long user,@Param("keyword") String keyword,
            @Param("unreadOnly") Boolean unread,@Param("archived") Boolean archived,@Param("scope") ReadScope scope);
    @SelectProvider(type=ScopedSql.class,method="page")
    List<ContentConversationView> pageConversationsScoped(@Param("status") String status,@Param("type") String type,
            @Param("ownerAgentId") String owner,@Param("keyword") String keyword,@Param("userId") Long user,
            @Param("unreadOnly") Boolean unread,@Param("beforeId") Long before,@Param("stableCursor") Boolean stable,
            @Param("pageSize") long size,@Param("offset") long offset,@Param("archived") Boolean archived,@Param("scope") ReadScope scope);
    final class ScopedSql {
        private ScopedSql() {}
        public static String count(){return scoped(SCOPED_COUNT_BASE);}
        public static String page(){return scoped(SCOPED_PAGE_BASE);}
        private static String scoped(String sql) {
            return sql.replace("WHERE c.is_deleted=0",
                "JOIN nx_user scope_customer ON scope_customer.id=c.user_id WHERE c.is_deleted=0 "
                    +SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE);
        }
    }
}
