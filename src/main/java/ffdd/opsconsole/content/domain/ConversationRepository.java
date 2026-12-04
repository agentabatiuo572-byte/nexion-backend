package ffdd.opsconsole.content.domain;

import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.content.dto.ConversationQueryRequest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ConversationRepository {
    default Map<String,Object> counters(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        throw new UnsupportedOperationException("SCOPED_CONVERSATION_COUNTERS_REQUIRED");
    }
    default PageResult<ContentConversationView> pageConversations(ConversationQueryRequest request, ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        throw new UnsupportedOperationException("SCOPED_CONVERSATION_PAGE_REQUIRED");
    }
    default PageResult<ContentConversationView> pageConversationsBeforeId(ConversationQueryRequest request, Long beforeId, ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        throw new UnsupportedOperationException("SCOPED_CONVERSATION_PAGE_REQUIRED");
    }
    /** Used after durable replay wins under a pre-existing RR snapshot; caller holds the customer mutex. */
    default List<ContentConversationMessageView> currentRecentUserVisibleMessages(String no,int limit) {
        throw new UnsupportedOperationException("CURRENT_MESSAGE_READ_REQUIRED");
    }
    default int currentUnreadUserVisibleAgentMessageCount(String no) {
        throw new UnsupportedOperationException("CURRENT_UNREAD_READ_REQUIRED");
    }
    void ensureSeedData(LocalDateTime now);

    Map<String, Object> counters();
    default Map<String,Object> counters(Long agent) {
        if(agent!=null)throw new UnsupportedOperationException("SCOPED_CONVERSATION_COUNTERS_REQUIRED");return counters();
    }

    PageResult<ContentConversationView> pageConversations(ConversationQueryRequest request);

    /** App keyset window ordered by immutable database id; production overrides with a SQL cursor. */
    default PageResult<ContentConversationView> pageConversationsBeforeId(
            ConversationQueryRequest request, Long beforeId) {
        return pageConversations(request);
    }

    Optional<ContentConversationView> findByConversationNo(String conversationNo);

    /** Locks the conversation header first and its active transfer second. */
    Optional<ContentConversationView> findByConversationNoForUpdate(String conversationNo);

    /** Caller holds the customer/header lock. A new write cannot silently retag another staff member's history. */
    default void requirePeerForWrite(String conversationNo, String staffId) {
        throw new UnsupportedOperationException("STABLE_CONVERSATION_PEER_REQUIRED");
    }

    /** Management send authority is limited to the assigned advisor's current thread. */
    default void requireCurrentAdvisorThread(ContentConversationView row,String advisorId) {
        throw new UnsupportedOperationException("CURRENT_ADVISOR_THREAD_REQUIRED");
    }

    /** After snapshot validation, first reply may claim a never-answered, unassigned peer. */
    default boolean claimUnassignedPeerForWrite(String conversationNo, String staffId) { return false; }

    /** Check the existing claim conditions without changing the conversation peer. */
    default boolean canClaimUnassignedPeerForRead(String conversationNo, String staffId) { return false; }

    /** Read-only projections for the M3 history/write distinction; no write authority. */
    default String storedPeerAgentIdForRead(String conversationNo) { return null; }

    default String storedPeerAgentNameForRead(String conversationNo) { return null; }

    default String currentCustomerConversationForRead(Long userId, String ownerAgentId) { return null; }

    List<ContentConversationMessageView> messages(String conversationNo);

    /** Exact receipt target lookup; never loads the conversation's message bodies. */
    default boolean containsCustomerMessage(String conversationNo,Long messageId) {
        throw new UnsupportedOperationException("EXACT_CUSTOMER_MESSAGE_LOOKUP_REQUIRED");
    }

    /** Public App projection: transfer reasons and other SYSTEM traces remain ops-only. */
    default List<ContentConversationMessageView> userVisibleMessages(String conversationNo) {
        return messages(conversationNo).stream()
                .filter(message -> "user".equalsIgnoreCase(message.senderType())
                        || "agent".equalsIgnoreCase(message.senderType()))
                .toList();
    }

    /**
     * Receipt mutation is a guarded write: the header expectation is repeated in
     * the write itself even though callers hold the header lock.  This prevents a
     * late receipt from crossing a status/version transition when an alternate
     * repository implementation does not share the same transaction boundary.
     */
    boolean markAgentMessagesReadThrough(
            String conversationNo, Long lastSeenMessageId, String operator, LocalDateTime now,
            String expectedStatus, Long expectedVersion);

    SupportStrongReminderView.Pending pendingStrongReminder(Long userId);

    record StrongReminderOpenTarget(String conversationNo, long lastSeenMessageId) {}

    StrongReminderOpenTarget strongReminderOpenTarget(Long userId, long messageId);

    void advanceStrongReminder(Long userId, long messageId);

    default boolean markUserMessagesReadThrough(ContentConversationView conversation, Long lastSeenMessageId,
            String operator, LocalDateTime now) {
        throw new UnsupportedOperationException("ADMIN_READ_RECEIPT_NOT_IMPLEMENTED");
    }

    List<ContentConversationView> overdueTransferredConversations(LocalDateTime cutoff, int limit);

    boolean transferToPending(
            ContentConversationView conversation,
            String targetType,
            String targetId,
            String targetName,
            String reason,
            String operator,
            LocalDateTime now);

    boolean acceptTransfer(ContentConversationView conversation, String ownerAgentId, String ownerAgentName, String operator, LocalDateTime now);

    default boolean returnTransfer(
            ContentConversationView conversation,
            String target,
            String reason,
            String operator,
            LocalDateTime now) {
        return returnTransfer(conversation, reason, operator, now);
    }

    /** Compatibility seam for older repository fakes; production overrides the explicit-target command. */
    default boolean returnTransfer(
            ContentConversationView conversation,
            String reason,
            String operator,
            LocalDateTime now) {
        throw new UnsupportedOperationException("EXPLICIT_RETURN_TARGET_REQUIRED");
    }

    boolean waitTransfer(ContentConversationView conversation, String reason, String operator, LocalDateTime now);

    boolean reply(ContentConversationView conversation, String body, String operator, LocalDateTime now);

    /** Returns the exact persisted row id for SSE correlation; production overrides atomically. */
    default Long replyAndReturnMessageId(
            ContentConversationView conversation, String body, String operator, LocalDateTime now) {
        throw new UnsupportedOperationException("EXACT_MESSAGE_ID_REQUIRED");
    }

    default Long replyAndReturnMessageId(
            ContentConversationView conversation,String body,Long senderAdminId,String senderName,LocalDateTime now) {
        throw new UnsupportedOperationException("EXPLICIT_MESSAGE_ACTOR_REQUIRED");
    }

    /** App user reply, kept separate from the agent command so sender/audit semantics cannot be forged. */
    default boolean replyAsUser(ContentConversationView conversation, Long userId, String body, LocalDateTime now) {
        throw new UnsupportedOperationException("APP_CONVERSATION_REPLY_NOT_IMPLEMENTED");
    }

    boolean updateStatus(ContentConversationView conversation, String status, String operator, LocalDateTime now);

    boolean archive(ContentConversationView conversation, boolean archived, String operator, LocalDateTime now);

    boolean fallbackTransfer(ContentConversationView conversation, String reason, String operator, LocalDateTime now);

    ContentConversationView createConversation(
            String conversationNo,
            Long userId,
            String conversationType,
            String ownerAgentId,
            String ownerAgentName,
            String openingText,
            LocalDateTime now);

    /** Exact conversation + first persisted message pair used by management SSE. */
    default PersistedConversation createConversationWithMessage(
            String conversationNo,
            Long userId,
            String conversationType,
            String ownerAgentId,
            String ownerAgentName,
            String openingText,
            LocalDateTime now) {
        throw new UnsupportedOperationException("EXACT_MESSAGE_ID_REQUIRED");
    }

    default PersistedConversation createConversationWithMessage(
            String conversationNo,Long userId,String conversationType,String ownerAgentId,String ownerAgentName,
            String openingText,Long senderAdminId,String senderName,LocalDateTime now) {
        throw new UnsupportedOperationException("EXPLICIT_MESSAGE_ACTOR_REQUIRED");
    }

    /** The owner is the assigned advisor. The speaker is the authenticated sender. */
    record Speaker(long id,String name,String role,boolean bulk) {}
    default Long replyAndReturnMessageId(ContentConversationView conversation,String body,Speaker speaker,LocalDateTime now) {
        throw new UnsupportedOperationException("EXPLICIT_MESSAGE_ACTOR_REQUIRED");
    }
    default PersistedConversation createConversationWithMessage(String no,Long customer,String type,String owner,String ownerName,
            String text,Speaker speaker,LocalDateTime now) {
        throw new UnsupportedOperationException("EXPLICIT_MESSAGE_ACTOR_REQUIRED");
    }
    record PersistedConversation(ContentConversationView conversation, Long messageId) {}

    /** Creates an inbound App conversation whose first message is authored by the authenticated user. */
    default ContentConversationView createUserConversation(
            String conversationNo,
            Long userId,
            String conversationType,
            String openingText,
            LocalDateTime now) {
        throw new UnsupportedOperationException("APP_CONVERSATION_CREATE_NOT_IMPLEMENTED");
    }

    default List<ContentConversationMessageView> recentUserVisibleMessages(String conversationNo, int limit) {
        List<ContentConversationMessageView> all = userVisibleMessages(conversationNo);
        return all.stream().skip(Math.max(0, all.size() - limit)).toList();
    }

    /** A cursor is always applied inside an already authorized conversation. */
    default List<ContentConversationMessageView> recentUserVisibleMessagesBefore(
            String conversationNo, Long beforeMessageId, int limit) {
        return recentUserVisibleMessages(conversationNo, limit);
    }

    /** Counts every public agent message which has not been acknowledged by this user. */
    default int unreadUserVisibleAgentMessageCount(String conversationNo) {
        return (int) userVisibleMessages(conversationNo).stream()
                .filter(message -> "agent".equalsIgnoreCase(message.senderType()))
                .filter(message -> !"read".equalsIgnoreCase(message.receiptStatus()))
                .count();
    }

    default ContentConversationView createUserConversation(
            String conversationNo, Long userId, String conversationType, String openingText,
            String ownerAgentId, String ownerAgentName, LocalDateTime now) {
        return createUserConversation(conversationNo, userId, conversationType, openingText, now);
    }
}
