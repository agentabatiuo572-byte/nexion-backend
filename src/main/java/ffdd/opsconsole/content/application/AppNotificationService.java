package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.AppNotificationPage;
import ffdd.opsconsole.content.domain.AppNotificationView;
import ffdd.opsconsole.content.domain.NotificationActionReceipt;
import ffdd.opsconsole.content.domain.NotificationActionResult;
import ffdd.opsconsole.content.domain.NotificationCampaignRepository;
import ffdd.opsconsole.content.domain.NotificationEventFact;
import ffdd.opsconsole.content.domain.NovaSocialRuntimeRepository;
import ffdd.opsconsole.content.businessnotification.BusinessNotificationService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.util.Map;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class AppNotificationService {
    private static final Set<String> PRIORITIES = Set.of("critical", "high", "normal", "low");
    private static final Set<String> CATEGORIES = Set.of("all", "finance", "device", "team", "rewards", "system");
    private static final Set<String> ACTIONS = Set.of("cta", "swipe_conversion");
    private static final String WITHDRAWAL_TRACKING_PREFIX = "/pages/me/wallet-withdraw-tracking?id=";
    /** 产品 2026-11-19 跳转清单:kind→规范左滑路由;未配置返回空(不跳)。 */
    static final Map<String, String> SWIPE_ROUTE_BY_KIND = Map.of(
            "commission", "/pages/me/wallet",
            "team", "/pages/team/team",
            "market", "/pages/market/market",
            "genesis", "/pages/genesis/marketplace");
    private final NotificationCampaignRepository repository;
    private final EventOutboxService eventOutboxService;
    private final NovaSocialRuntimeRepository novaRuntimeRepository;
    private final ObjectProvider<BusinessNotificationService> businessNotifications;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotNotificationService robotNotifications;

    public ApiResult<AppNotificationPage> page(Long userId, String cursor, String priority, Integer limit) {
        return page(userId, cursor, priority, limit, null);
    }

    public ApiResult<AppNotificationPage> page(Long userId, String cursor, String priority, Integer limit, String category) {
        return page(userId, cursor, priority, limit, category, false);
    }

    public ApiResult<AppNotificationPage> page(Long userId, String cursor, String priority, Integer limit, String category, boolean robot) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(403, "USER_AUTH_REQUIRED");
        }
        Long cursorId = parseCursor(cursor);
        if (StringUtils.hasText(cursor) && cursorId == null) {
            return ApiResult.fail(400, "NOTIFICATION_CURSOR_INVALID");
        }
        String normalizedPriority = normalizePriority(priority);
        if (StringUtils.hasText(priority) && normalizedPriority == null) {
            return ApiResult.fail(400, "NOTIFICATION_PRIORITY_INVALID");
        }
        String normalizedCategory = category == null ? "all" : category.trim().toLowerCase(Locale.ROOT);
        if (!CATEGORIES.contains(normalizedCategory)) {
            return ApiResult.fail(400, "NOTIFICATION_CATEGORY_INVALID");
        }
        int normalizedLimit = Math.max(1, Math.min(limit == null ? 30 : limit, 100));
        if (robot) {
            return robotNotifications == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                    : robotNotifications.page(userId, cursorId, normalizedPriority, normalizedLimit, normalizedCategory);
        }
        // Projection commits first. Retention releases each expired row before touching the next.
        businessNotifications.ifAvailable(service -> service.collectWithdrawalAttention(userId));
        repository.applyRetentionForUser(userId);
        return ApiResult.ok(repository.pageUserNotifications(
                userId, cursorId, normalizedPriority, normalizedLimit,
                "all".equals(normalizedCategory) ? null : normalizedCategory));
    }

    @Transactional
    public ApiResult<Void> markRead(Long userId, Long notificationId) {
        return markRead(userId, notificationId, false);
    }

    @Transactional
    public ApiResult<Void> markRead(Long userId, Long notificationId, boolean robot) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(403, "USER_AUTH_REQUIRED");
        }
        if (notificationId == null || notificationId <= 0) {
            return ApiResult.fail(400, "NOTIFICATION_ID_INVALID");
        }
        if (robot) {
            return robotNotifications == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                    : robotNotifications.markRead(userId, notificationId);
        }
        NotificationEventFact fact = repository.lockNotificationEventFact(userId, notificationId).orElse(null);
        if (fact == null) {
            return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        }
        if (fact.alreadyRead()) {
            return ApiResult.ok(null);
        }
        if (!repository.markNotificationRead(userId, notificationId)) {
            throw new IllegalStateException("NOTIFICATION_READ_FACT_MISMATCH");
        }
        publishUserEvent(fact, "notification.read", Map.of(
                "notification_id", fact.notificationId(),
                "kind", fact.kind(),
                "priority", fact.priority()));
        return ApiResult.ok(null);
    }

    @Transactional
    public ApiResult<Integer> markAllRead(Long userId) {
        return markAllRead(userId, false);
    }

    @Transactional
    public ApiResult<Integer> markAllRead(Long userId, boolean robot) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(403, "USER_AUTH_REQUIRED");
        }
        if (robot) {
            return robotNotifications == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : robotNotifications.markAllRead(userId);
        }
        var facts = repository.lockUnreadNotificationEventFacts(userId);
        if (facts.isEmpty()) return ApiResult.ok(0);
        List<Long> notificationIds = facts.stream()
                .map(NotificationEventFact::notificationId)
                .toList();
        int updated = repository.markAllNotificationsRead(userId, notificationIds);
        if (updated != facts.size()) {
            throw new IllegalStateException("NOTIFICATION_READ_FACT_MISMATCH");
        }
        facts.forEach(fact -> publishUserEvent(fact, "notification.read", Map.of(
                "notification_id", fact.notificationId(),
                "kind", fact.kind(),
                "priority", fact.priority())));
        return ApiResult.ok(updated);
    }

    // A missing key must not lock a gap while another request holds the notification row.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<NotificationActionResult> recordAction(
            Long userId, Long notificationId, String action, String idempotencyKey) {
        return recordAction(userId, notificationId, action, idempotencyKey, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<NotificationActionResult> recordAction(
            Long userId, Long notificationId, String action, String idempotencyKey, boolean robot) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(403, "USER_AUTH_REQUIRED");
        }
        if (notificationId == null || notificationId <= 0) {
            return ApiResult.fail(400, "NOTIFICATION_ID_INVALID");
        }
        if (!StringUtils.hasText(idempotencyKey)
                || idempotencyKey.trim().length() < 8 || idempotencyKey.trim().length() > 128) {
            return ApiResult.fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        String normalizedAction = StringUtils.hasText(action)
                ? action.trim().toLowerCase(Locale.ROOT) : "";
        if (!ACTIONS.contains(normalizedAction)) {
            return ApiResult.fail(422, "NOTIFICATION_ACTION_INVALID");
        }
        String key = idempotencyKey.trim();
        if (robot) {
            return robotNotifications == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                    : robotNotifications.recordAction(userId, notificationId, normalizedAction, key);
        }
        NotificationActionReceipt replay = repository.findNotificationActionReceipt(key).orElse(null);
        if (replay != null) {
            return matchesRequest(replay, userId, notificationId, normalizedAction)
                    ? actionResult(userId, notificationId, normalizedAction,
                            AppNotificationView.withoutRetiredStakingHref(replay.route().trim()), false)
                    : ApiResult.fail(409, "IDEMPOTENCY_KEY_CONFLICT");
        }
        NotificationEventFact fact = repository.lockNotificationEventFact(userId, notificationId).orElse(null);
        if (fact == null) {
            return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        }
        String route = canonicalRoute(fact.kind(), fact.ctaHref());
        if (!StringUtils.hasText(route)
                || ("swipe_conversion".equals(normalizedAction) && "system".equalsIgnoreCase(fact.kind()))) {
            return ApiResult.fail(422, "NOTIFICATION_ACTION_NOT_ALLOWED");
        }
        boolean recorded = false;
        boolean uniqueKeyConflict = false;
        try {
            recorded = repository.recordNotificationAction(userId, notificationId, normalizedAction, route, key);
        } catch (DuplicateKeyException conflict) {
            uniqueKeyConflict = true;
        }
        if (!recorded) {
            NotificationActionReceipt raced = repository.findNotificationActionReceipt(key).orElse(null);
            if (raced == null) {
                if (uniqueKeyConflict) {
                    return ApiResult.fail(409, "NOTIFICATION_ACTION_ALREADY_RECORDED");
                }
                throw new IllegalStateException("NOTIFICATION_ACTION_RECEIPT_MISMATCH");
            }
            return matches(raced, userId, notificationId, normalizedAction, route)
                    ? actionResult(userId, notificationId, normalizedAction, route, false)
                    : ApiResult.fail(409, "IDEMPOTENCY_KEY_CONFLICT");
        }
        publishUserEvent(fact, "notification.swipe_action_taken", Map.of(
                "notification_id", fact.notificationId(),
                "kind", fact.kind(),
                "action", normalizedAction,
                "route", route));
        if (isNova(fact)) {
            novaRuntimeRepository.ensureRuntimeTables();
            publishUserEvent(fact, "nova.push_clicked", Map.of(
                    "notification_id", fact.notificationId(),
                    "channel", novaChannel(fact),
                    "action", normalizedAction,
                    "route", route));
        }
        return actionResult(userId, notificationId, normalizedAction, route, true);
    }

    private ApiResult<NotificationActionResult> actionResult(
            Long userId, Long notificationId, String action, String route, boolean recorded) {
        // Resolve the in-app destination for both new actions and old receipts.
        // Stored routes are still used by older clients for native push.
        if (route.startsWith(WITHDRAWAL_TRACKING_PREFIX)) {
            String withdrawalNo = route.substring(WITHDRAWAL_TRACKING_PREFIX.length());
            if (repository.ownsBankWithdrawal(userId, withdrawalNo)) {
                route = "/pages/me/wallet-withdraw-bank?order=" + withdrawalNo;
            }
        }
        return ApiResult.ok(new NotificationActionResult(notificationId, action, route, recorded));
    }

    @Transactional
    public ApiResult<Integer> clearRead(Long userId) {
        return clearRead(userId, false);
    }

    @Transactional
    public ApiResult<Integer> clearRead(Long userId, boolean robot) {
        if (robot) {
            return robotNotifications == null || userId == null || userId <= 0
                    ? ApiResult.fail(403, "USER_AUTH_REQUIRED") : robotNotifications.clearRead(userId);
        }
        return userId == null || userId <= 0
                ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                : ApiResult.ok(repository.clearReadNotifications(userId));
    }

    @Transactional
    public ApiResult<Void> delete(Long userId, Long notificationId, boolean robot) {
        if (userId == null || userId <= 0) return ApiResult.fail(403, "USER_AUTH_REQUIRED");
        if (notificationId == null || notificationId <= 0) return ApiResult.fail(400, "NOTIFICATION_ID_INVALID");
        if (robot) {
            return robotNotifications == null ? ApiResult.fail(403, "USER_AUTH_REQUIRED")
                    : robotNotifications.delete(userId, notificationId);
        }
        var fact = repository.lockNotificationForDeletion(userId, notificationId).orElse(null);
        if (fact == null) return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        if (fact.deleted()) return ApiResult.ok();
        if (!AppNotificationView.isDeletable(fact.kind(), fact.priority())) {
            return ApiResult.fail(409, "NOTIFICATION_PROTECTED");
        }
        repository.deleteNotification(userId, notificationId);
        eventOutboxService.publishUserEvent("NOTIFICATION", notificationId.toString(), "notification.deleted",
                userId, fact.phase(), fact.accountAgeMonths(), fact.cohort(), Map.of(
                        "notification_id", notificationId, "kind", fact.kind(), "priority", fact.priority()));
        return ApiResult.ok();
    }

    private Long parseCursor(String cursor) {
        if (!StringUtils.hasText(cursor)) return null;
        try {
            long value = Long.parseLong(cursor.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String normalizePriority(String priority) {
        if (!StringUtils.hasText(priority)) return null;
        String value = priority.trim().toLowerCase(Locale.ROOT);
        return PRIORITIES.contains(value) ? value : null;
    }

    private boolean matches(
            NotificationActionReceipt receipt,
            Long userId,
            Long notificationId,
            String action,
            String route) {
        return userId.equals(receipt.userId())
                && notificationId.equals(receipt.notificationId())
                && action.equals(receipt.action())
                && route.equals(receipt.route());
    }

    private boolean matchesRequest(
            NotificationActionReceipt receipt,
            Long userId,
            Long notificationId,
            String action) {
        return userId.equals(receipt.userId())
                && notificationId.equals(receipt.notificationId())
                && action.equals(receipt.action())
                && StringUtils.hasText(receipt.route());
    }

    private void publishUserEvent(NotificationEventFact fact, String eventName, Map<String, Object> payload) {
        eventOutboxService.publishUserEvent(
                "NOTIFICATION", String.valueOf(fact.notificationId()), eventName,
                fact.userId(), fact.phase(), fact.accountAgeMonths(), fact.cohort(), payload);
    }

    static String canonicalRoute(String kind, String href) {
        if (StringUtils.hasText(href)) {
            return AppNotificationView.withoutRetiredStakingHref(href.trim());
        }
        return SWIPE_ROUTE_BY_KIND.getOrDefault(
                kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT), "");
    }

    private boolean isNova(NotificationEventFact fact) {
        return fact.kind() != null && fact.kind().trim().toLowerCase(Locale.ROOT).startsWith("nova_");
    }

    private String novaChannel(NotificationEventFact fact) {
        String channel = fact.kind().trim().toLowerCase(Locale.ROOT).substring("nova_".length());
        return switch (channel) {
            case "dailysummary" -> "dailySummary";
            case "eventclaim" -> "eventClaim";
            case "tasklockmonthly" -> "taskLockMonthly";
            default -> channel;
        };
    }
}
