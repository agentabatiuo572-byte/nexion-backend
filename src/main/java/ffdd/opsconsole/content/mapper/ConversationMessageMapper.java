package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.domain.ContentConversationMessageView;
import ffdd.opsconsole.content.domain.ConversationRepository.StrongReminderOpenTarget;
import ffdd.opsconsole.content.domain.SupportStrongReminderView;
import ffdd.opsconsole.content.infrastructure.ConversationMessageEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;

public interface ConversationMessageMapper extends BaseMapper<ConversationMessageEntity> {
    @Select("SELECT EXISTS(SELECT 1 FROM nx_conversation_message WHERE id=#{id} AND conversation_no=#{no} AND sender_type='user' AND is_deleted=0)")
    boolean containsCustomerMessage(@Param("no") String no,@Param("id") Long id);
    // Legacy task actor references and bare login names resolve to the advisor's display name (M-38);
    // any other historical display name stays unchanged.
    String ADMIN_DISPLAY_NAME = "COALESCE(NULLIF(TRIM(display_admin.nickname),''),NULLIF(TRIM(display_admin.username),''))";
    String SENDER_NAME = "CASE WHEN sender_type='agent' AND (sender_name=CONCAT('admin:',sender_id) "
        + "OR EXISTS(SELECT 1 FROM nx_admin login_admin WHERE login_admin.id=sender_id AND login_admin.username=sender_name)) "
        + "THEN COALESCE((SELECT " + ADMIN_DISPLAY_NAME
        + " FROM nx_admin display_admin WHERE display_admin.id=sender_id AND display_admin.is_deleted=0),'客服') "
        + "ELSE sender_name END AS senderName";

    @Select("SELECT " + ADMIN_DISPLAY_NAME + " FROM nx_admin display_admin WHERE display_admin.id=#{adminId} AND display_admin.is_deleted=0")
    String senderDisplayName(@Param("adminId") Long adminId);

    String TARGET_AVAILABILITY="CASE WHEN h.kind='SKU' THEN CASE WHEN EXISTS(SELECT 1 FROM nx_product p WHERE p.product_no=h.sku_id AND p.is_deleted=0 AND p.store_visible=1 AND p.price_usdt>0 AND ("+
        ffdd.opsconsole.device.mapper.DeviceCatalogMapper.SKU_STATUS_SQL+")='on' AND "+ffdd.opsconsole.shared.canonical.StorefrontProductPublishGate.PUBLISHABLE_SQL+") THEN 'AVAILABLE' ELSE 'UNAVAILABLE' END "+
        "WHEN h.kind='LINK' THEN CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(h.link_target_json,'$.type')) IN ('HOME','WALLET','SUPPORT') THEN 'AVAILABLE' ELSE 'UNAVAILABLE' END ELSE NULL END AS targetAvailability ";
    String STRONG_REMINDER = "NULLIF(h.strong_reminder,0) AS strongReminder ";

    // Choose the latest before applying visibility, so clearing it cannot revive an older reminder.
    @Select("""
            SELECT msg.id AS messageId,msg.conversation_no AS conversationNo,msg.content,msg.created_at AS createdAt,
                   msg.sender_id AS senderId,
                   CASE WHEN NULLIF(TRIM(msg.sender_name),'') IS NOT NULL THEN msg.sender_name END AS senderName,
                   'VERIFIED' AS authorConfidence,
                   CASE WHEN h.actor_id=av.admin_id THEN av.avatar_asset_id END AS senderAvatarAssetId,
                   CASE WHEN h.actor_id=av.admin_id THEN av.avatar_version END AS senderAvatarVersion
            FROM (
                SELECT message_id,customer_id,actor_type,actor_id
                FROM nx_support_human_message
                WHERE customer_id=#{userId} AND strong_reminder=1
                ORDER BY message_id DESC LIMIT 1
            ) h
            JOIN nx_conversation_message msg ON msg.id=h.message_id AND msg.is_deleted=0 AND msg.sender_type='agent'
            JOIN nx_conversation c ON c.id=msg.conversation_id AND c.conversation_no=msg.conversation_no
                AND c.user_id=h.customer_id AND c.is_deleted=0
            LEFT JOIN nx_support_strong_reminder_view viewed ON viewed.customer_id=h.customer_id
            LEFT JOIN nx_admin_account_state av ON av.admin_id=msg.sender_id AND av.is_deleted=0
            WHERE h.actor_type='ADMIN' AND msg.id > COALESCE(viewed.last_seen_message_id,0)
              AND msg.id >
            """ + AppConversationVisibilitySql.THROUGH)
    SupportStrongReminderView.Pending pendingStrongReminder(@Param("userId") Long userId);

    @Select("""
            SELECT msg.conversation_no AS conversationNo,COALESCE(viewed.last_seen_message_id,0) AS lastSeenMessageId
            FROM nx_support_human_message h
            JOIN nx_conversation_message msg ON msg.id=h.message_id AND msg.is_deleted=0 AND msg.sender_type='agent'
            JOIN nx_conversation c ON c.id=msg.conversation_id AND c.conversation_no=msg.conversation_no
                AND c.user_id=h.customer_id AND c.is_deleted=0
            LEFT JOIN nx_support_strong_reminder_view viewed ON viewed.customer_id=h.customer_id
            WHERE h.message_id=#{messageId} AND h.customer_id=#{userId} AND h.strong_reminder=1 AND h.actor_type='ADMIN'
            """)
    StrongReminderOpenTarget strongReminderOpenTarget(@Param("userId") Long userId, @Param("messageId") long messageId);

    String ADVANCE_STRONG_REMINDER = " ON DUPLICATE KEY UPDATE "
            + "last_seen_message_id=GREATEST(last_seen_message_id,VALUES(last_seen_message_id))";

    @Insert("INSERT INTO nx_support_strong_reminder_view(customer_id,last_seen_message_id) "
            + "VALUES(#{userId},#{messageId})" + ADVANCE_STRONG_REMINDER)
    void advanceStrongReminder(@Param("userId") Long userId, @Param("messageId") long messageId);

    @Insert("""
            INSERT INTO nx_support_strong_reminder_view(customer_id,last_seen_message_id)
            SELECT h.customer_id,h.message_id
            FROM nx_conversation c
            JOIN nx_support_human_message h ON h.customer_id=c.user_id AND h.strong_reminder=1 AND h.actor_type='ADMIN'
            JOIN nx_conversation_message msg ON msg.id=h.message_id AND msg.conversation_id=c.id
                AND msg.conversation_no=c.conversation_no AND msg.is_deleted=0 AND msg.sender_type='agent'
            WHERE c.conversation_no=#{conversationNo} AND c.is_deleted=0
              AND c.status=UPPER(#{expectedStatus}) AND c.version=#{expectedVersion}
              AND msg.id<=#{lastSeenMessageId}
              AND msg.id >
            """ + AppConversationVisibilitySql.THROUGH + " " + """
            ORDER BY h.message_id DESC LIMIT 1
            """ + ADVANCE_STRONG_REMINDER)
    void advanceStrongReminderReadThrough(@Param("conversationNo") String conversationNo,
            @Param("lastSeenMessageId") Long lastSeenMessageId, @Param("expectedStatus") String expectedStatus,
            @Param("expectedVersion") Long expectedVersion);

    @Insert("""
            INSERT INTO nx_conversation_message_receipt(message_id,conversation_no,receipt_status,read_by,read_at)
            SELECT m.id,m.conversation_no,'read',#{operator},#{now}
            FROM nx_conversation_message m
            LEFT JOIN nx_conversation_message_receipt r ON r.message_id=m.id
            WHERE m.conversation_no=#{conversationNo} AND m.is_deleted=0 AND m.sender_type='user'
              AND m.id<=#{lastSeenMessageId} AND (r.message_id IS NULL OR r.receipt_status<>'read')
            ON DUPLICATE KEY UPDATE receipt_status='read',read_by=#{operator},read_at=#{now},updated_at=NOW()
            """)
    int markUserMessagesReadThrough(@Param("conversationNo") String conversationNo,
            @Param("lastSeenMessageId") Long lastSeenMessageId, @Param("operator") String operator,
            @Param("now") LocalDateTime now);
    @Select("""
            SELECT
              msg.id,
              msg.conversation_id AS conversationId,
              msg.conversation_no AS conversationNo,
              sender_id AS senderId,
              sender_type AS senderType,
              """ + SENDER_NAME + """
              ,
              content,
              COALESCE(receipt.receipt_status, CASE WHEN msg.sender_type IN ('agent','user') THEN 'sent' ELSE NULL END) AS receiptStatus,
              msg.created_at AS createdAt,
              h.assignment_id AS assignmentId,COALESCE(msg.support_kind,h.kind,'TEXT') AS kind,COALESCE(h.intent,'SERVICE') AS intent,
              h.client_message_id AS clientMessageId,h.attachment_id AS attachmentId,
              CASE WHEN h.message_id IS NULL AND msg.origin IS NULL THEN 'UNKNOWN' ELSE 'VERIFIED' END AS authorConfidence,
              DATE_FORMAT(h.committed_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS committedAt,
              h.sku_id AS skuId,h.sku_name AS skuName,h.link_target_json AS linkTargetJson,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (msg.origin='WELCOME' AND msg.sender_id=av.admin_id)) THEN av.avatar_asset_id END AS senderAvatarAssetId,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (msg.origin='WELCOME' AND msg.sender_id=av.admin_id)) THEN av.avatar_version END AS senderAvatarVersion,
            """ + TARGET_AVAILABILITY + """
              ,msg.sender_role senderRole,msg.origin origin,
            """ + STRONG_REMINDER + """
            FROM nx_conversation_message msg
            LEFT JOIN nx_support_human_message h ON h.message_id=msg.id
              LEFT JOIN nx_admin_account_state av ON av.admin_id=msg.sender_id AND av.is_deleted=0 AND msg.sender_type='agent'
              LEFT JOIN nx_conversation_message_receipt receipt ON receipt.message_id=msg.id
            WHERE msg.is_deleted=0 AND msg.conversation_no=#{conversationNo}
            ORDER BY msg.created_at ASC,msg.id ASC
            """)
    List<ContentConversationMessageView> listByConversationNo(@Param("conversationNo") String conversationNo);

    @Select("""
            SELECT msg.id,msg.conversation_id AS conversationId,msg.conversation_no AS conversationNo,
                   sender_id AS senderId,sender_type AS senderType,""" + SENDER_NAME + """
              ,CASE WHEN COALESCE(msg.support_kind,h.kind)='LINK' AND msg.content='打开链接'
                    THEN '' ELSE msg.content END AS content,
                   COALESCE(receipt.receipt_status, CASE WHEN msg.sender_type IN ('agent','user') THEN 'sent' ELSE NULL END) AS receiptStatus,
                   msg.created_at AS createdAt,
              h.assignment_id AS assignmentId,COALESCE(msg.support_kind,h.kind,'TEXT') AS kind,COALESCE(h.intent,'SERVICE') AS intent,
              h.client_message_id AS clientMessageId,h.attachment_id AS attachmentId,
              CASE WHEN h.message_id IS NULL AND msg.origin IS NULL THEN 'UNKNOWN' ELSE 'VERIFIED' END AS authorConfidence,
              DATE_FORMAT(h.committed_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS committedAt,
              h.sku_id AS skuId,h.sku_name AS skuName,h.link_target_json AS linkTargetJson,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (msg.origin='WELCOME' AND msg.sender_id=av.admin_id)) THEN av.avatar_asset_id END AS senderAvatarAssetId,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (msg.origin='WELCOME' AND msg.sender_id=av.admin_id)) THEN av.avatar_version END AS senderAvatarVersion,
            """ + TARGET_AVAILABILITY + """
              ,NULL senderRole,NULL origin,
            """ + STRONG_REMINDER + """
              FROM nx_conversation_message msg
              LEFT JOIN nx_support_human_message h ON h.message_id=msg.id
              LEFT JOIN nx_admin_account_state av ON av.admin_id=msg.sender_id AND av.is_deleted=0 AND msg.sender_type='agent'
              LEFT JOIN nx_conversation_message_receipt receipt ON receipt.message_id=msg.id
             WHERE msg.is_deleted=0 AND msg.conversation_no=#{conversationNo}
               AND (msg.sender_type IN ('user','agent') OR (msg.sender_type='system' AND msg.support_kind='AGENT_SWITCH'))
               AND msg.id > """ + AppConversationVisibilitySql.CONVERSATION_THROUGH + """
             ORDER BY msg.created_at ASC,msg.id ASC
            """)
    List<ContentConversationMessageView> listUserVisibleByConversationNo(@Param("conversationNo") String conversationNo);

    @Select("""
            <script>
            SELECT recent.id,recent.conversation_id AS conversationId,recent.conversation_no AS conversationNo,
                   recent.sender_id AS senderId,recent.sender_type AS senderType,""" + SENDER_NAME + """
              ,
                   CASE WHEN COALESCE(recent.support_kind,h.kind)='LINK' AND recent.content='打开链接'
                        THEN '' ELSE recent.content END AS content,
                   COALESCE(receipt.receipt_status, CASE WHEN recent.sender_type IN ('agent','user') THEN 'sent' ELSE NULL END) AS receiptStatus,
                   recent.created_at AS createdAt,
              h.assignment_id AS assignmentId,COALESCE(recent.support_kind,h.kind,'TEXT') AS kind,COALESCE(h.intent,'SERVICE') AS intent,
              h.client_message_id AS clientMessageId,h.attachment_id AS attachmentId,
              CASE WHEN h.message_id IS NULL AND recent.origin IS NULL THEN 'UNKNOWN' ELSE 'VERIFIED' END AS authorConfidence,
              DATE_FORMAT(h.committed_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS committedAt,
              h.sku_id AS skuId,h.sku_name AS skuName,h.link_target_json AS linkTargetJson,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (recent.origin='WELCOME' AND recent.sender_id=av.admin_id)) THEN av.avatar_asset_id END AS senderAvatarAssetId,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (recent.origin='WELCOME' AND recent.sender_id=av.admin_id)) THEN av.avatar_version END AS senderAvatarVersion,
            """ + TARGET_AVAILABILITY + """
              ,NULL senderRole,NULL origin,
            """ + STRONG_REMINDER + """
              FROM (
                SELECT id,conversation_id,conversation_no,sender_id,sender_type,sender_name,content,created_at,support_kind,origin
                  FROM nx_conversation_message
                 WHERE is_deleted=0 AND conversation_no=#{conversationNo} AND (sender_type IN ('user','agent') OR (sender_type='system' AND support_kind='AGENT_SWITCH'))
                   AND id > """ + AppConversationVisibilitySql.CONVERSATION_THROUGH + """
                 ORDER BY id DESC LIMIT #{limit}
                 <if test="currentRead">FOR SHARE</if>
              ) recent
              LEFT JOIN nx_support_human_message h ON h.message_id=recent.id
              LEFT JOIN nx_admin_account_state av ON av.admin_id=recent.sender_id AND av.is_deleted=0 AND recent.sender_type='agent'
              LEFT JOIN nx_conversation_message_receipt receipt ON receipt.message_id=recent.id
             ORDER BY recent.id ASC
             <if test="currentRead">FOR SHARE</if>
             </script>
            """)
    List<ContentConversationMessageView> selectRecentVisible(
            @Param("conversationNo") String conversationNo, @Param("limit") int limit, @Param("currentRead") boolean currentRead);

    default List<ContentConversationMessageView> listRecentUserVisibleByConversationNo(String no,int limit) { return selectRecentVisible(no,limit,false); }
    default List<ContentConversationMessageView> listCurrentRecentUserVisibleByConversationNo(String no,int limit) { return selectRecentVisible(no,limit,true); }

    @Select("""
            SELECT recent.id,recent.conversation_id AS conversationId,recent.conversation_no AS conversationNo,
                   recent.sender_id AS senderId,recent.sender_type AS senderType,""" + SENDER_NAME + """
              ,
                   CASE WHEN COALESCE(recent.support_kind,h.kind)='LINK' AND recent.content='打开链接'
                        THEN '' ELSE recent.content END AS content,
                   COALESCE(receipt.receipt_status, CASE WHEN recent.sender_type IN ('agent','user') THEN 'sent' ELSE NULL END) AS receiptStatus,
                   recent.created_at AS createdAt,
              h.assignment_id AS assignmentId,COALESCE(recent.support_kind,h.kind,'TEXT') AS kind,COALESCE(h.intent,'SERVICE') AS intent,
              h.client_message_id AS clientMessageId,h.attachment_id AS attachmentId,
              CASE WHEN h.message_id IS NULL AND recent.origin IS NULL THEN 'UNKNOWN' ELSE 'VERIFIED' END AS authorConfidence,
              DATE_FORMAT(h.committed_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS committedAt,
              h.sku_id AS skuId,h.sku_name AS skuName,h.link_target_json AS linkTargetJson,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (recent.origin='WELCOME' AND recent.sender_id=av.admin_id)) THEN av.avatar_asset_id END AS senderAvatarAssetId,
              CASE WHEN ((h.actor_type='ADMIN' AND h.actor_id=av.admin_id) OR (recent.origin='WELCOME' AND recent.sender_id=av.admin_id)) THEN av.avatar_version END AS senderAvatarVersion,
            """ + TARGET_AVAILABILITY + """
              ,NULL senderRole,NULL origin,
            """ + STRONG_REMINDER + """
              FROM (
                SELECT id,conversation_id,conversation_no,sender_id,sender_type,sender_name,content,created_at,support_kind,origin
                  FROM nx_conversation_message
                 WHERE is_deleted=0 AND conversation_no=#{conversationNo} AND (sender_type IN ('user','agent') OR (sender_type='system' AND support_kind='AGENT_SWITCH'))
                   AND id > """ + AppConversationVisibilitySql.CONVERSATION_THROUGH + """
                   AND (#{beforeMessageId} IS NULL OR id < #{beforeMessageId})
                 ORDER BY id DESC LIMIT #{limit}
              ) recent
              LEFT JOIN nx_support_human_message h ON h.message_id=recent.id
              LEFT JOIN nx_admin_account_state av ON av.admin_id=recent.sender_id AND av.is_deleted=0 AND recent.sender_type='agent'
              LEFT JOIN nx_conversation_message_receipt receipt ON receipt.message_id=recent.id
             ORDER BY recent.id ASC
            """)
    List<ContentConversationMessageView> listRecentUserVisibleByConversationNoBefore(
            @Param("conversationNo") String conversationNo, @Param("beforeMessageId") Long beforeMessageId,
            @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_conversation_message msg
              LEFT JOIN nx_support_human_message h ON h.message_id=msg.id
              LEFT JOIN nx_admin_account_state av ON av.admin_id=msg.sender_id AND av.is_deleted=0 AND msg.sender_type='agent'
              LEFT JOIN nx_conversation_message_receipt receipt ON receipt.message_id=msg.id
             WHERE msg.is_deleted=0 AND msg.conversation_no=#{conversationNo} AND msg.sender_type='agent'
               AND msg.id > """ + AppConversationVisibilitySql.CONVERSATION_THROUGH + """
               AND (receipt.message_id IS NULL OR receipt.receipt_status&lt;&gt;'read')
            <if test="currentRead">FOR SHARE</if>
            </script>
            """)
    int selectUnreadUserVisibleAgentMessages(@Param("conversationNo") String conversationNo,@Param("currentRead") boolean currentRead);

    default int countUnreadUserVisibleAgentMessages(String no) { return selectUnreadUserVisibleAgentMessages(no,false); }
    default int countCurrentUnreadUserVisibleAgentMessages(String no) { return selectUnreadUserVisibleAgentMessages(no,true); }

    @Insert("""
            INSERT INTO nx_conversation_message_receipt(message_id,conversation_no,receipt_status,read_by,read_at)
            SELECT msg.id,msg.conversation_no,'read',#{operator},#{now}
             FROM nx_conversation_message msg
              LEFT JOIN nx_conversation_message_receipt existing ON existing.message_id=msg.id
              JOIN nx_conversation conversation
                ON conversation.conversation_no=msg.conversation_no
               AND conversation.is_deleted=0
               AND conversation.status=UPPER(#{expectedStatus})
               AND conversation.version=#{expectedVersion}
             WHERE msg.is_deleted=0
               AND msg.conversation_no=#{conversationNo}
               AND msg.sender_type='agent'
               AND msg.id > """ + AppConversationVisibilitySql.CONVERSATION_THROUGH + """
               AND #{lastSeenMessageId} >= msg.id
               AND (existing.message_id IS NULL OR existing.receipt_status<>'read')
            ON DUPLICATE KEY UPDATE receipt_status='read',read_by=#{operator},read_at=#{now},updated_at=NOW()
            """)
    int markAgentMessagesReadThrough(@Param("conversationNo") String conversationNo,
                                     @Param("lastSeenMessageId") Long lastSeenMessageId,
                                     @Param("operator") String operator,
                                     @Param("now") LocalDateTime now,
                                     @Param("expectedStatus") String expectedStatus,
                                     @Param("expectedVersion") Long expectedVersion);
}
