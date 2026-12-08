package ffdd.opsconsole.user.application;

import ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest;
import ffdd.opsconsole.promotion.domain.PromotionValues;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.promotion.domain.PromotionValues.values;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotPromotionCommands {
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final AdminIdempotencyService idempotency;
    private final Clock clock;
    private static final String REJECTION_MARKER = "retainedPromotionRejection";

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void bind(long user, String operation, String key, String target, String body) {
        String lane = lane(operation);
        String hash = HdPayPayoutDigest.sha(body);
        accounts.lockActiveAccount(user);
        var previous = binding(user, lane, key);
        if (previous != null) {
            if (!operation.equals(previous.operation()) || !hash.equals(previous.hash())
                    || (!"quote".equals(operation) && !Objects.equals(target, previous.target()))) {
                throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
            }
            return;
        }
        String previousHash = idempotency.retainedRequestHash(orderScope(user, lane), key);
        if (previousHash != null && !hash.equals(previousHash)) throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        db.update("""
                INSERT INTO nx_robot_app_command(user_id,scope,command_key,request_hash,result_status,
                                                 operation_code,target_reference)
                VALUES (?,?,?,UNHEX(?),'BOUND',?,?)
                """, user, bindingScope(lane), key, hash, operation, target);
    }

    public void completed(long user, String lane, String key, ApiResult<Map<String, Object>> receipt) {
        if (!("QUOTE".equals(lane) || "CREATE".equals(lane) || "PAY".equals(lane) || "CANCEL".equals(lane))
                || receipt.getCode() != 0 || receipt.getData() == null) return;
        Object resource = receipt.getData().get("QUOTE".equals(lane) ? "quoteId" : "orderNo");
        if (!(resource instanceof String value)) return;
        db.update("""
                UPDATE nx_robot_app_command SET resource_reference=?,result_status='SUCCEEDED',updated_at=CURRENT_TIMESTAMP(6),
                  target_reference=IF(operation_code='quote',?,target_reference)
                WHERE user_id=? AND scope=? AND command_key=?
                """, value, value, user, bindingScope(lane), key);
    }

    boolean retainsRejection(long user, String lane, String key) {
        if ("QUOTE".equals(lane)) return true;
        if (!"CREATE".equals(lane) && !"CANCEL".equals(lane)) return false;
        var target = binding(user, lane, key);
        if (target == null || target.target() == null) return false;
        return "CREATE".equals(lane) || db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_promotion_quote WHERE buyer_id=? AND order_no=?)
                """, Boolean.class, user, target.target());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> own(long user, String operation, String target, String rawKey,
            Function<String, Map<String, Object>> orderView) {
        String lane = lane(operation);
        if (rawKey == null || rawKey.isBlank() || rawKey.trim().length() > 128) {
            throw new BizException(409, "PROMOTION_COMMAND_KEY_INVALID");
        }
        String key = rawKey.trim();
        boolean quoteTarget = "QUOTE".equals(lane) || "CREATE".equals(lane);
        Long owner = db.queryForList(quoteTarget
                ? "SELECT buyer_id FROM nx_robot_promotion_quote WHERE quote_id=?"
                : "SELECT user_id FROM nx_robot_order WHERE order_no=?", Long.class, target).stream().findFirst().orElse(null);
        if (owner == null) throw new BizException(404, "PROMOTION_RESOURCE_NOT_FOUND");
        if (owner != user) throw new BizException(409, "PROMOTION_COMMAND_TARGET_FORBIDDEN");

        var binding = binding(user, lane, key);
        if (binding != null && (!binding.operation().equals(operation)
                || (binding.target() != null && !binding.target().equals(target)))) {
            throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
        }
        String scope = orderScope(user, lane);
        var execution = db.query("""
                SELECT request_hash,created_at,updated_at
                FROM nx_admin_idempotency_record WHERE scope=? AND idempotency_key=? AND is_deleted=0
                """, (rs, i) -> new Execution(rs.getString(1),
                rs.getObject(2, LocalDateTime.class), rs.getObject(3, LocalDateTime.class)), scope, key)
                .stream().findFirst().orElse(null);
        if (execution == null) {
            var now = clock.instant().toString();
            return receipt(operation, target, key, "NOT_FOUND", null, null, now, now);
        }
        if (binding != null && !binding.hash().equals(execution.hash())) {
            throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
        }
        if (!quoteTarget && !HdPayPayoutDigest.sha(target).equals(execution.hash())) {
            throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
        }
        var result = idempotency.recoveryResult(scope, key, execution.hash(), ApiResult.class);
        var saved = result.response();
        String status = switch (result.status()) {
            case SUCCEEDED -> saved != null && saved.getCode() != 0 ? "FAILED" : "SUCCEEDED";
            case FAILED, PROCESSING, NOT_FOUND -> result.status().name();
            default -> "OUTCOME_UNKNOWN";
        };
        if (quoteTarget && binding == null && "PROCESSING".equals(status)) status = "OUTCOME_UNKNOWN";
        Map<String, Object> order = null;
        Map<String, Object> error = null;
        if ("SUCCEEDED".equals(status)) {
            var data = saved != null && saved.getData() instanceof Map<?, ?> raw ? PromotionValues.map(raw) : Map.<String, Object>of();
            if ("QUOTE".equals(lane)) {
                if (!target.equals(data.get("quoteId"))) throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
            } else if (data.get("orderNo") instanceof String no) {
                if (!quoteTarget && !target.equals(no)) throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
                if (quoteTarget) {
                    boolean hasItems = db.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM nx_robot_purchase_item WHERE order_no=?)
                            """, Boolean.class, no);
                    boolean matches = db.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM nx_robot_promotion_quote
                              WHERE quote_id=? AND buyer_id=? AND order_no=?)
                            """, Boolean.class, target, user, no);
                    if (!matches || hasItems != "createBundle".equals(operation)) {
                        throw new BizException(409, "PROMOTION_COMMAND_TARGET_MISMATCH");
                    }
                }
                order = orderView.apply(no);
            } else status = "OUTCOME_UNKNOWN";
        } else if ("FAILED".equals(status)) {
            if (saved == null || saved.getCode() == 0
                    || (quoteTarget && (binding == null || binding.target() == null))) status = "OUTCOME_UNKNOWN";
            else {
                String reason = saved.getMessage();
                int code = saved.getCode() >= 400 && saved.getCode() < 600 ? saved.getCode() : 409;
                error = values("code", code,
                        "message", reason != null && reason.matches("[A-Z][A-Z0-9_]{0,127}") ? reason : "ORDER_COMMAND_FAILED",
                        "data", retainedRejection(saved) ? null : saved.getData());
            }
        }
        return receipt(operation, target, key, status, order, error,
                PromotionValues.instant(execution.created()).toString(), PromotionValues.instant(execution.updated()).toString());
    }

    static ApiResult<Map<String, Object>> rejected(BizException rejection) {
        return ApiResult.fail(rejection.getCode(), rejection.getMessage(), Map.of(REJECTION_MARKER, true));
    }

    static boolean retainedRejection(ApiResult<?> result) {
        return result.getCode() != 0 && result.getData() instanceof Map<?, ?> data
                && Boolean.TRUE.equals(data.get(REJECTION_MARKER));
    }

    private Binding binding(long user, String lane, String key) {
        return db.query("""
                SELECT operation_code,target_reference,LOWER(HEX(request_hash)) FROM nx_robot_app_command
                WHERE user_id=? AND scope=? AND command_key=?
                """, (rs, i) -> new Binding(rs.getString(1), rs.getString(2), rs.getString(3)),
                user, bindingScope(lane), key).stream().findFirst().orElse(null);
    }

    private static String lane(String operation) {
        return switch (operation) {
            case "quote" -> "QUOTE";
            case "createOrder", "createBundle" -> "CREATE";
            case "payOrder" -> "PAY";
            case "cancelOrder" -> "CANCEL";
            default -> throw new BizException(422, "PROMOTION_COMMAND_OPERATION_INVALID");
        };
    }

    private static String bindingScope(String lane) { return "PROMOTION_ORDER_REQUEST:" + lane; }
    private static String orderScope(long user, String lane) { return "ROBOT_ORDER_" + lane + ":" + user; }

    private static Map<String, Object> receipt(String operation, String target, String key, String status,
            Map<String, Object> order, Map<String, Object> error, String created, String updated) {
        var resource = order == null ? null : values("type", "ORDER", "id", order.get("orderNo"), "revision", null);
        return values("commandId", "PCQ-" + PromotionValues.sha256(operation + ":" + target + ":" + key),
                "operation", operation, "targetId", target, "idempotencyKey", key,
                "status", status, "resource", resource, "order", order, "error", error,
                "createdAt", created, "updatedAt", updated);
    }

    private record Binding(String operation, String target, String hash) {}
    private record Execution(String hash, LocalDateTime created, LocalDateTime updated) {}
}
