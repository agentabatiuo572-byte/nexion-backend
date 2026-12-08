package ffdd.opsconsole.user.application;

import ffdd.opsconsole.commerce.application.AppStoreProductNotificationService.NotificationListView;
import ffdd.opsconsole.commerce.application.AppStoreProductNotificationService.NotificationView;
import ffdd.opsconsole.commerce.mapper.AppStoreProductNotificationMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.StorefrontProductReleasePolicy;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class RobotProductSubscriptionService {
    private final AppStoreProductNotificationMapper catalog;
    private final StorefrontProductReleasePolicy releases;
    private final RobotAccountService accounts;
    private final JdbcTemplate db;

    @Transactional(readOnly = true)
    public ApiResult<NotificationView> status(long user, String rawProduct) {
        if (!valid(rawProduct)) return ApiResult.fail(400, "PRODUCT_NO_INVALID");
        var product = published(rawProduct.trim());
        if (product == null) return ApiResult.fail(404, "PRODUCT_NOT_FOUND");
        String revision = product.available() ? null : subscribedRevision(user, product.no());
        return ApiResult.ok(product.view(revision));
    }

    @Transactional(readOnly = true)
    public ApiResult<NotificationListView> list(long user) {
        List<NotificationView> pending = db.query("""
                SELECT product_no,revision FROM nx_robot_product_subscription
                WHERE user_id=? AND active=1 ORDER BY updated_at DESC,product_no
                """, (row, index) -> new Subscription(row.getString(1), row.getString(2)), user).stream().map(row -> {
                    var product = published(row.no());
                    return product == null || product.available() ? null : product.view(row.revision());
                }).filter(java.util.Objects::nonNull).toList();
        return ApiResult.ok(new NotificationListView(true, "nx_product", pending));
    }

    @Transactional
    public ApiResult<NotificationView> subscribe(long user, String rawProduct) {
        if (!valid(rawProduct)) return ApiResult.fail(400, "PRODUCT_NO_INVALID");
        accounts.lockActiveAccount(user);
        var product = published(rawProduct.trim());
        if (product == null) return ApiResult.fail(404, "PRODUCT_NOT_FOUND");
        if (product.available()) return ApiResult.fail(409, "PRODUCT_ALREADY_AVAILABLE");
        db.update("""
                INSERT INTO nx_robot_product_subscription(user_id,product_no,product_id,revision,release_state,release_phase_id)
                VALUES (?,?,?,?,?,?) AS requested ON DUPLICATE KEY UPDATE
                    updated_at=IF(nx_robot_product_subscription.active=0
                        OR nx_robot_product_subscription.revision<>requested.revision,
                        CURRENT_TIMESTAMP(6), nx_robot_product_subscription.updated_at),
                    product_id=requested.product_id,revision=requested.revision,release_state=requested.release_state,
                    release_phase_id=requested.release_phase_id,active=1
                """, user, product.no(), product.id(), product.revision(), product.state(), product.phase());
        String saved = subscribedRevision(user, product.no());
        return saved == null ? ApiResult.fail(503, "PRODUCT_NOTIFICATION_UNAVAILABLE") : ApiResult.ok(product.view(saved));
    }

    @Transactional
    public ApiResult<NotificationView> unsubscribe(long user, String rawProduct) {
        if (!valid(rawProduct)) return ApiResult.fail(400, "PRODUCT_NO_INVALID");
        accounts.lockActiveAccount(user);
        String no = rawProduct.trim();
        var previous = db.query("""
                SELECT product_no,revision,release_state,release_phase_id FROM nx_robot_product_subscription
                WHERE user_id=? AND product_no=? AND active=1
                """, (row, index) -> new NotificationView(true, "nx_product", false, row.getString(2),
                row.getString(1), row.getString(3), row.getString(4)), user, no).stream().findFirst().orElse(null);
        if (previous == null) return ApiResult.ok(new NotificationView(true, "nx_product", false, "", no, null, null));
        db.update("UPDATE nx_robot_product_subscription SET active=0,updated_at=CURRENT_TIMESTAMP(6) WHERE user_id=? AND product_no=?",
                user, no);
        return ApiResult.ok(previous);
    }

    private PublishedProduct published(String no) {
        var product = catalog.product(no);
        if (product == null || !("ACTIVE".equalsIgnoreCase(product.status()) || "ON_SALE".equalsIgnoreCase(product.status()))) {
            return null;
        }
        var release = releases.evaluate(product.productNo(), product.unlockPhase());
        return new PublishedProduct(product.id(), product.productNo(), product.updatedAt() == null ? "" : product.updatedAt().toString(),
                release.reason(), release.releasePhaseId(), release.available());
    }

    private String subscribedRevision(long user, String productNo) {
        return db.query("""
                SELECT revision FROM nx_robot_product_subscription WHERE user_id=? AND product_no=? AND active=1
                """, (row, index) -> row.getString(1), user, productNo).stream().findFirst().orElse(null);
    }

    private boolean valid(String value) {
        return value != null && value.trim().matches("[A-Za-z0-9._-]{1,64}");
    }

    private record Subscription(String no, String revision) {}

    private record PublishedProduct(long id, String no, String revision, String state, String phase, boolean available) {
        NotificationView view(String subscribedRevision) {
            return new NotificationView(true, "nx_product", subscribedRevision != null,
                    subscribedRevision == null || subscribedRevision.isBlank() ? revision : subscribedRevision, no, state, phase);
        }
    }
}
