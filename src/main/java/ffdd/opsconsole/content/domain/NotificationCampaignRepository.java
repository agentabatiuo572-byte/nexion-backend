package ffdd.opsconsole.content.domain;

import ffdd.opsconsole.content.dto.NotificationCampaignCreateRequest;
import ffdd.opsconsole.content.dto.NotificationCampaignDraftRequest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface NotificationCampaignRepository {
    void ensureSeedData(LocalDateTime now);

    List<NotificationCampaignRow> listCampaigns();

    List<CampaignDeliveryFacts> campaignDeliveryFacts(LocalDateTime asOf, LocalDateTime weekFrom);

    record CampaignDeliveryFacts(String campaignNo, LocalDateTime campaignCreatedAt,
            long linkedNotifications, long sentCount, long readCount, long weeklyReadCount,
            long undatedReadCount, LocalDateTime firstSentAt, LocalDateTime lastSentAt) { }

    Optional<NotificationCampaignRow> findCampaign(String campaignNo);

    NotificationCampaignRow createCampaign(String campaignNo, NotificationCampaignCreateRequest request, long estimatedAudience, LocalDateTime now);

    boolean updateDraft(String campaignNo, NotificationCampaignDraftRequest request, long estimatedAudience, long expectedRevision, LocalDateTime now);

    long estimateAudience(NotificationAudienceTarget target, String currentPhase, LocalDateTime now);

    boolean deleteDraft(String campaignNo, long expectedRevision, LocalDateTime now);

    boolean scheduleDraft(String campaignNo, String schedule, String operator, long expectedRevision, LocalDateTime now);

    void updateStatus(String campaignNo, String status, String schedule, String operator, LocalDateTime now);

    int dispatchCampaignNotification(String campaignNo, String bizNo, String currentPhase, String trigger, String operator, LocalDateTime now);

    List<NotificationEventFact> listNotificationEventFactsByBizNo(
            String bizNo, String currentPhase, LocalDateTime now);

    default int countNotificationsByBizNo(String bizNo) {
        return 0;
    }

    List<String> listDueScheduledCampaignNos(LocalDateTime now, int limit);

    boolean claimScheduled(String campaignNo, LocalDateTime now);

    boolean claimForImmediateDispatch(String campaignNo, long expectedRevision, LocalDateTime now);

    boolean cancelScheduled(String campaignNo, String operator, long expectedRevision, LocalDateTime now);

    void completeDispatch(String campaignNo, String status, int sentCount, String schedule, String operator, LocalDateTime now);

    int recoverStaleSending(LocalDateTime staleBefore, LocalDateTime now);

    void applyRetention(LocalDateTime now);

    void applyRetentionForUser(Long userId);

    default AppNotificationPage pageUserNotifications(Long userId, Long cursorId, String priority, int limit) {
        return pageUserNotifications(userId, cursorId, priority, limit, null);
    }

    AppNotificationPage pageUserNotifications(Long userId, Long cursorId, String priority, int limit, String category);

    boolean markNotificationRead(Long userId, Long notificationId);

    Optional<NotificationEventFact> lockNotificationEventFact(Long userId, Long notificationId);

    List<NotificationEventFact> lockUnreadNotificationEventFacts(Long userId);

    Optional<NotificationActionReceipt> findNotificationActionReceipt(String idempotencyKey);

    default boolean ownsBankWithdrawal(Long userId, String withdrawalNo) {
        return false;
    }

    boolean recordNotificationAction(
            Long userId, Long notificationId, String action, String route, String idempotencyKey);

    int markAllNotificationsRead(Long userId, List<Long> notificationIds);

    int clearReadNotifications(Long userId);

    record DeletionFact(Long notificationId, Long userId, String kind, String priority,
                        boolean deleted, String phase, Integer accountAgeMonths, String cohort) {}

    Optional<DeletionFact> lockNotificationForDeletion(Long userId, Long notificationId);

    void deleteNotification(Long userId, Long notificationId);

    List<NotificationCapRuleView> listCapRules();

    Optional<NotificationCapRuleView> findCapRule(String tier);

    boolean updateCapRuleIfCurrent(
            String tier,
            String cap,
            String expectedCap,
            String operator,
            LocalDateTime now);
}
