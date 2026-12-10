package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.businessnotification.BusinessNotificationService;
import ffdd.opsconsole.content.domain.AppNotificationPage;
import ffdd.opsconsole.content.domain.AppNotificationView;
import ffdd.opsconsole.content.domain.I18nLearningRepository;
import ffdd.opsconsole.content.domain.NotificationActionReceipt;
import ffdd.opsconsole.content.domain.NotificationActionResult;
import ffdd.opsconsole.content.domain.NotificationCampaignRepository;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.user.application.RobotAccountService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotNotificationService {
    private static final String VISIBLE = """
            n.user_id=? AND n.deleted_at IS NULL
            AND (n.priority='critical' OR COALESCE((SELECT p.system_enabled FROM nx_robot_notification_preference p
                WHERE p.user_id=n.user_id), TRUE))
            """;
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final I18nLearningRepository messages;
    private final NotificationCampaignRepository rules;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<AppNotificationPage> page(long user, Long cursor, String priority, int limit, String category) {
        accounts.lockActiveAccount(user);
        collectWithdrawals(user);
        for (var rule : rules.listCapRules()) {
            Integer cap = rule.retentionLimit();
            if (cap != null) {
                db.update("""
                        UPDATE nx_robot_notification n JOIN (
                            SELECT id,ROW_NUMBER() OVER (ORDER BY created_at DESC,id DESC) AS position_in_tier
                            FROM nx_robot_notification WHERE user_id=? AND deleted_at IS NULL AND priority=?
                        ) ranked ON ranked.id=n.id
                        SET n.deleted_at=CURRENT_TIMESTAMP(6) WHERE ranked.position_in_tier>?
                        """, user, rule.tier().toLowerCase(Locale.ROOT), cap);
            }
        }
        db.update("""
                UPDATE nx_robot_notification SET deleted_at=CURRENT_TIMESTAMP(6)
                WHERE user_id=? AND deleted_at IS NULL AND priority='low'
                  AND created_at<DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 48 HOUR)
                """, user);
        var rows = db.query("""
                SELECT n.id,n.kind,n.priority,n.title,n.body,
                       COALESCE(n.cta_label,''),COALESCE(n.cta_href,''),n.created_at,n.read_at
                FROM nx_robot_notification n WHERE
                """ + VISIBLE + """
                AND (? IS NULL OR n.id<?) AND (? IS NULL OR n.priority=?)
                AND (?='all' OR CASE n.kind WHEN 'funds_result' THEN 'finance'
                    WHEN 'nova_eventclaim' THEN 'rewards' ELSE 'system' END=?)
                ORDER BY n.id DESC LIMIT ?
                """, (rs, i) -> new AppNotificationView(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getObject(8, LocalDateTime.class), rs.getObject(9, LocalDateTime.class)),
                user, cursor, cursor, priority, priority, category, category, limit + 1);
        long unread = db.queryForObject("SELECT COUNT(*) FROM nx_robot_notification n WHERE "
                + VISIBLE + " AND n.read_at IS NULL", Long.class, user);
        boolean more = rows.size() > limit;
        var items = more ? List.copyOf(rows.subList(0, limit)) : rows;
        return ApiResult.ok(new AppNotificationPage(items, more ? items.get(items.size() - 1).id().toString() : null, unread, unread));
    }

    private void collectWithdrawals(long user) {
        var facts = db.query("""
                SELECT w.withdrawal_no,w.status,w.network,COALESCE(w.finished_at,w.submitted_at) AS occurred_at
                FROM nx_robot_withdrawal w LEFT JOIN nx_robot_notification n
                  ON n.user_id=w.user_id AND n.source_key=CONCAT('WITHDRAWAL:',w.withdrawal_no,':',w.status)
                WHERE w.user_id=? AND w.status IN ('REVIEWING','RETURNED') AND n.id IS NULL
                ORDER BY occurred_at,w.id
                """, (rs, i) -> new Withdrawal(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class)), user);
        if (facts.isEmpty()) return;
        String language = InterfaceLanguages.baseCode(accounts.appLanguage(user));
        for (var fact : facts) {
            String key = "RETURNED".equals(fact.status()) ? "withdrawal_returned" : "withdrawal_review_required";
            var fallback = BusinessNotificationService.stationFallback(key, language);
            String prefix = "notifications.business." + key;
            String route = "BANK".equals(fact.network()) ? "/pages/me/wallet-withdraw-bank?order="
                    : "/pages/me/wallet-withdraw-tracking?id=";
            db.update("""
                    INSERT INTO nx_robot_notification(user_id,source_key,kind,priority,title,body,cta_label,cta_href,created_at)
                    VALUES (?,?,'funds_result','critical',?,?,?,?,?)
                    """, user, "WITHDRAWAL:" + fact.no() + ":" + fact.status(),
                    published(prefix + ".title", language, fallback.title()),
                    published(prefix + ".body", language, fallback.body()),
                    published("notifications.details", language, fallback.details()),
                    route + fact.no(), fact.at());
        }
    }

    private String published(String key, String language, String fallback) {
        return messages.findPublishedMessagePair(key).map(pair -> {
            String text = switch (language) {
                case "zh" -> pair.zh();
                case "vi" -> pair.vi();
                default -> pair.translations().getOrDefault(language, pair.en());
            };
            return StringUtils.hasText(text) ? text : fallback;
        }).orElse(fallback);
    }

    @Transactional
    public ApiResult<Void> markRead(long user, long id) {
        accounts.lockActiveAccount(user);
        if (findVisible(user, id) == null) return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        db.update("""
                UPDATE nx_robot_notification SET read_at=CURRENT_TIMESTAMP(6)
                WHERE user_id=? AND id=? AND read_at IS NULL
                """, user, id);
        return ApiResult.ok();
    }

    @Transactional
    public ApiResult<Integer> markAllRead(long user) {
        accounts.lockActiveAccount(user);
        return ApiResult.ok(db.update("UPDATE nx_robot_notification n SET n.read_at=CURRENT_TIMESTAMP(6) WHERE "
                + VISIBLE + " AND n.read_at IS NULL", user));
    }

    @Transactional
    public ApiResult<Integer> clearRead(long user) {
        accounts.lockActiveAccount(user);
        return ApiResult.ok(db.update("""
                UPDATE nx_robot_notification SET deleted_at=CURRENT_TIMESTAMP(6)
                WHERE user_id=? AND deleted_at IS NULL AND read_at IS NOT NULL
                  AND LOWER(REGEXP_REPLACE(COALESCE(priority,''), ?, ''))<>'critical'
                  AND LOWER(REGEXP_REPLACE(kind, ?, '')) NOT IN ('earning_first','earning_realtime','earning_daily','earning_half_hourly')
                """, user, AppNotificationView.APP_TEXT_TRIM_REGEX, AppNotificationView.APP_TEXT_TRIM_REGEX));
    }

    @Transactional
    public ApiResult<Void> delete(long user, long id) {
        accounts.lockActiveAccount(user);
        var target = db.query("""
                SELECT kind, priority, deleted_at FROM nx_robot_notification WHERE user_id=? AND id=?
                """, (rs, i) -> new DeleteTarget(rs.getString(1), rs.getString(2), rs.getTimestamp(3) != null),
                user, id).stream().findFirst().orElse(null);
        if (target == null) return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        if (target.deleted()) return ApiResult.ok();
        if (!AppNotificationView.isDeletable(target.kind(), target.priority())) {
            return ApiResult.fail(409, "NOTIFICATION_PROTECTED");
        }
        db.update("""
                UPDATE nx_robot_notification SET deleted_at=CURRENT_TIMESTAMP(6)
                WHERE user_id=? AND id=? AND deleted_at IS NULL
                """, user, id);
        return ApiResult.ok();
    }

    private record DeleteTarget(String kind, String priority, boolean deleted) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<NotificationActionResult> recordAction(long user, long id, String action, String key) {
        accounts.lockActiveAccount(user);
        var previous = db.query("""
                SELECT notification_id,action_code,route FROM nx_robot_notification_action
                WHERE user_id=? AND command_key=?
                """, (rs, i) -> new NotificationActionReceipt(user, rs.getLong(1), rs.getString(2), rs.getString(3), key),
                user, key).stream().findFirst().orElse(null);
        if (previous != null) {
            return previous.notificationId() == id && action.equals(previous.action())
                    ? ApiResult.ok(new NotificationActionResult(id, action, previous.route(), false))
                    : ApiResult.fail(409, "IDEMPOTENCY_KEY_CONFLICT");
        }
        var target = findVisible(user, id);
        if (target == null) return ApiResult.fail(404, "NOTIFICATION_NOT_FOUND");
        String route = AppNotificationService.canonicalRoute(target.kind(), target.href());
        if (!StringUtils.hasText(route) || ("swipe_conversion".equals(action) && "system".equals(target.kind()))) {
            return ApiResult.fail(422, "NOTIFICATION_ACTION_NOT_ALLOWED");
        }
        boolean recorded = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_notification_action
                WHERE user_id=? AND notification_id=? AND action_code=?)
                """, Boolean.class, user, id, action);
        if (recorded) return ApiResult.fail(409, "NOTIFICATION_ACTION_ALREADY_RECORDED");
        db.update("""
                INSERT INTO nx_robot_notification_action(user_id,notification_id,action_code,command_key,route)
                VALUES (?,?,?,?,?)
                """, user, id, action, key, route);
        return ApiResult.ok(new NotificationActionResult(id, action, route, true));
    }

    private VisibleNotification findVisible(long user, long id) {
        return db.query("SELECT n.kind,n.cta_href FROM nx_robot_notification n WHERE " + VISIBLE + " AND n.id=?",
                (rs, i) -> new VisibleNotification(rs.getString(1), rs.getString(2)), user, id)
                .stream().findFirst().orElse(null);
    }

    private record Withdrawal(String no, String status, String network, LocalDateTime at) {}
    private record VisibleNotification(String kind, String href) {}
}
