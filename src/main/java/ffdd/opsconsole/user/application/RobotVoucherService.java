package ffdd.opsconsole.user.application;

import ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest;
import ffdd.opsconsole.growth.application.AppGrowthEngagementService;
import ffdd.opsconsole.growth.application.AppGrowthLifecyclePublisher;
import ffdd.opsconsole.growth.application.AppGrowthLifecyclePublisher.VoucherRedemption;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper;
import ffdd.opsconsole.growth.mapper.AppGrowthLifecycleMapper.VoucherRedemptionRow;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotVoucherService {
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final AppGrowthEngagementService vouchers;
    private final AdminIdempotencyService idempotency;
    private final Clock clock;
    private final ffdd.opsconsole.growth.mapper.GrowthVoucherGrantMapper grantRules;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-second-enabled:false}")
    private boolean secondBatch;

    private static final String PERSONAL_GRANTS = """
            WITH grants AS (
              SELECT g.user_id,g.voucher_id,g.grant_id,g.grant_status,g.used_order_no,g.granted_at
              FROM nx_robot_voucher g WHERE g.user_id=? AND g.grant_id IS NOT NULL
              UNION ALL
              SELECT g.user_id,g.voucher_id,g.grant_id,g.grant_status,g.used_order_no,g.granted_at
              FROM nx_robot_reward_voucher g WHERE g.user_id=?
            ), states AS (
              SELECT g.*,CASE WHEN g.grant_status='USED' AND o.status='PENDING' AND p.expires_at<=NOW(6)
                     THEN 'AVAILABLE' ELSE g.grant_status END visible_status
              FROM grants g LEFT JOIN nx_robot_order o ON o.order_no=g.used_order_no
              LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
            ), representatives AS (
              SELECT g.*,ROW_NUMBER() OVER(PARTITION BY g.voucher_id ORDER BY
                  CASE
                    WHEN g.visible_status='AVAILABLE' AND (v.end_at=0 OR v.end_at>=?) THEN 1
                    WHEN g.visible_status='USED' THEN 2 WHEN g.visible_status='REVOKED' THEN 3 ELSE 4 END,
                  g.granted_at,g.grant_id) AS priority
              FROM states g JOIN nx_growth_voucher v ON v.voucher_id=g.voucher_id
            )
            """;

    public ApiResult<Map<String, Object>> state(long userId) {
        if (secondBatch) {
            long at = clock.millis();
            var rows = db.queryForList(PERSONAL_GRANTS + "SELECT " + AppGrowthEngagementMapper.VOUCHER_RULE_FIELDS + ", " + """
                    v.voucher_id voucherId,v.start_at startAt,v.end_at endAt,
                    COALESCE(p.popup_last_seen_at,0) popupLastSeenAt,COALESCE(p.popup_session_count,0) popupSessionCount,
                    v.status definitionStatus,v.is_deleted definitionDeleted,v.wheel_only wheelOnly,v.issuance_limit issuanceLimit,
                    (SELECT COUNT(*) FROM nx_growth_voucher_grant issued WHERE issued.voucher_id=v.voucher_id AND issued.is_deleted=0) issuedCount,
                    (p.grant_id IS NULL AND g.visible_status<>'AVAILABLE'
                        AND (v.start_at=0 OR v.start_at<=?) AND (v.end_at=0 OR v.end_at>=?)) ordinaryClaimCandidate,
                    g.grant_id grantId,COALESCE(g.visible_status,'UNCLAIMED') grantStatus,g.used_order_no usedOrderNo
                    FROM nx_growth_voucher v LEFT JOIN representatives g ON g.voucher_id=v.voucher_id AND g.priority=1
                    LEFT JOIN nx_robot_voucher p ON p.user_id=? AND p.voucher_id=v.voucher_id
                    WHERE g.grant_id IS NOT NULL OR (v.is_deleted=0 AND LOWER(v.status)='active'
                          AND (v.start_at=0 OR v.start_at<=?) AND (v.end_at=0 OR v.end_at>=?))
                    ORDER BY v.updated_at DESC,v.id DESC
                    """, userId, userId, at, at, at, userId, at, at);
            var response = vouchers.voucherStateForRows(rows, newcomer(userId), at);
            response.getData().put("source", "ROBOT_LEDGER");
            return response;
        }
        var rows = db.queryForList("SELECT " + AppGrowthEngagementMapper.VOUCHER_RULE_FIELDS + ", " + """
                v.voucher_id voucherId,v.start_at startAt,v.end_at endAt,
                COALESCE(g.popup_last_seen_at,0) popupLastSeenAt,COALESCE(g.popup_session_count,0) popupSessionCount,
                v.status definitionStatus,v.is_deleted definitionDeleted,v.wheel_only wheelOnly,
                v.issuance_limit issuanceLimit,
                (SELECT COUNT(*) FROM nx_growth_voucher_grant issued WHERE issued.voucher_id=v.voucher_id AND issued.is_deleted=0) issuedCount,
                g.grant_id grantId,CASE WHEN g.grant_status='USED' AND o.status='PENDING' AND p.expires_at<=NOW(6)
                     THEN 'AVAILABLE' ELSE COALESCE(g.grant_status,'UNCLAIMED') END grantStatus,g.used_order_no usedOrderNo
                FROM nx_growth_voucher v LEFT JOIN nx_robot_voucher g ON g.voucher_id=v.voucher_id AND g.user_id=?
                LEFT JOIN nx_robot_order o ON o.order_no=g.used_order_no LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE g.grant_id IS NOT NULL OR (
                    v.is_deleted=0 AND LOWER(v.status)='active' AND (v.start_at=0 OR v.start_at<=?)
                    AND (v.end_at=0 OR v.end_at>=?))
                ORDER BY v.updated_at DESC,v.id DESC
                """, userId, clock.millis(), clock.millis());
        return vouchers.voucherStateForRows(rows, newcomer(userId), clock.millis());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> claim(long userId, String voucherId, String surface, String key) {
        String code = reference(voucherId);
        String place = surface == null || surface.isBlank() ? "home" : surface.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("home", "store", "me", "earn").contains(place)) throw new BizException(422, "VOUCHER_SURFACE_INVALID");
        if (key == null || key.isBlank() || key.trim().length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        return (ApiResult) idempotency.executeRetained("ROBOT_VOUCHER_CLAIM:" + userId, key.trim(),
                HdPayPayoutDigest.sha(code + "|" + place), ApiResult.class, () -> {
                    accounts.lockActiveAccount(userId);
                    var grant = grant(userId, code, place);
                    if (grant == null) throw new BizException(409, "VOUCHER_NOT_CLAIMABLE_FROM_SURFACE");
                    return ApiResult.ok(map("voucherId", code, "grantId", grant.id(), "status", grant.status(),
                            "replay", grant.replayed(), "serverCanonical", true, "source",
                            secondBatch ? "ROBOT_LEDGER" : "nx_growth_voucher + nx_growth_voucher_grant",
                            "sourceEnvironment", "PRODUCTION", "runId", ""));
                });
    }

    @Transactional
    public ApiResult<Map<String, Object>> popupSeen(long userId, String id) {
        accounts.lockActiveAccount(userId);
        String code = reference(id);
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_growth_voucher WHERE voucher_id=? AND is_deleted=0)", Boolean.class, code)) {
            throw new BizException(404, "VOUCHER_NOT_FOUND");
        }
        db.update("""
                INSERT INTO nx_robot_voucher(user_id,voucher_id,popup_last_seen_at,popup_session_count) VALUES (?,?,?,1)
                ON DUPLICATE KEY UPDATE popup_last_seen_at=?,popup_session_count=popup_session_count+1
                """, userId, code, clock.millis(), clock.millis());
        return state(userId);
    }

    boolean grantRankReward(long userId, String voucherId) {
        return grant(userId, reference(voucherId), null) != null;
    }

    private Grant grant(long userId, String code, String surface) {
        var entries = db.query("""
                SELECT grant_id,grant_status FROM nx_robot_voucher WHERE user_id=? AND voucher_id=? AND grant_id IS NOT NULL
                """, (rs, i) -> new Grant(rs.getString(1), rs.getString(2), true), userId, code);
        if (!entries.isEmpty()) return entries.get(0);
        var definitions = db.query("""
                SELECT v.audience,v.issuance_limit,(SELECT COUNT(*) FROM nx_growth_voucher_grant g
                         WHERE g.voucher_id=v.voucher_id AND g.is_deleted=0) AS issued
                FROM nx_growth_voucher v WHERE v.voucher_id=? AND v.is_deleted=0 AND LOWER(v.status)='active'
                  AND v.wheel_only=0 AND (v.start_at=0 OR v.start_at<=?) AND (v.end_at=0 OR v.end_at>=?)
                  AND (? IS NULL OR v.claim_surfaces IS NULL OR JSON_LENGTH(v.claim_surfaces)=0
                      OR JSON_CONTAINS(v.claim_surfaces,JSON_QUOTE(?)))
                FOR UPDATE
                """, (rs, i) -> new Definition(rs.getString(1), rs.getInt(2), rs.getLong(3)),
                code, clock.millis(), clock.millis(), surface, surface);
        if (definitions.isEmpty()) return null;
        var voucher = definitions.get(0);
        if (voucher.limit() > 0 && voucher.issued() >= voucher.limit()) return null;
        if (surface != null && "new".equalsIgnoreCase(voucher.audience()) && !newcomer(userId)) {
            throw new BizException(409, "VOUCHER_AUDIENCE_NOT_ELIGIBLE");
        }
        String grant = "RV-" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO nx_robot_voucher(user_id,voucher_id,grant_id,grant_status,granted_at) VALUES (?,?,?,'AVAILABLE',NOW(6))
                ON DUPLICATE KEY UPDATE grant_id=?,grant_status='AVAILABLE',granted_at=NOW(6)
                """, userId, code, grant, grant);
        return new Grant(grant, "AVAILABLE", false);
    }

    /** Uses the same currently published template lock and real issuance count as H7. */
    public String grantActivityReward(long user, String voucherId, String source, String reference) {
        String voucher = reference(voucherId);
        var prior = db.query("""
                SELECT grant_id FROM nx_robot_reward_voucher WHERE user_id=? AND voucher_id=? AND source_type=? AND source_ref=?
                """, (r, i) -> r.getString(1), user, voucher, source, reference).stream().findFirst().orElse(null);
        if (prior != null) return prior;
        if (grantRules.lockGrantableVoucher(voucher, source, clock.millis()) == null) {
            throw new BizException(409, "H7_VOUCHER_NOT_GRANTABLE");
        }
        Long cap = grantRules.issuanceLimit(voucher);
        if (cap != null && cap > 0 && grantRules.issuedCount(voucher) >= cap) {
            throw new BizException(409, "H7_VOUCHER_INVENTORY_EXHAUSTED");
        }
        String grant = "VGR-RB" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        db.update("""
                INSERT INTO nx_robot_reward_voucher(user_id,voucher_id,grant_id,source_type,source_ref)
                VALUES (?,?,?,?,?)
                """, user, voucher, grant, source, reference);
        return grant;
    }

    VoucherRedemption prepare(long userId, String voucherId, String sku, BigDecimal subtotal) {
        if (voucherId == null || voucherId.isBlank()) return VoucherRedemption.none();
        String code = reference(voucherId);
        releaseExpired("nx_robot_voucher", userId, code);
        releaseExpired("nx_robot_reward_voucher", userId, code);
        var rows = db.query("""
                WITH grants AS (
                  SELECT grant_id,voucher_id,granted_at FROM nx_robot_voucher
                    WHERE user_id=? AND voucher_id=? AND grant_status='AVAILABLE'
                  UNION ALL
                  SELECT grant_id,voucher_id,granted_at FROM nx_robot_reward_voucher
                    WHERE user_id=? AND voucher_id=? AND grant_status='AVAILABLE'
                )
                SELECT g.grant_id,g.voucher_id,v.voucher_type,v.amount_usd,v.percent_value,v.min_purchase_usd,v.max_discount_usd
                FROM grants g JOIN nx_growth_voucher v ON v.voucher_id=g.voucher_id
                WHERE (? OR v.is_deleted=0) AND (v.start_at=0 OR v.start_at<=?) AND (v.end_at=0 OR v.end_at>=?)
                  AND (v.applicable_skus IS NULL OR JSON_LENGTH(v.applicable_skus)=0 OR JSON_CONTAINS(v.applicable_skus,JSON_QUOTE(?)))
                ORDER BY g.granted_at,g.grant_id LIMIT 1
                """, (rs, i) -> new VoucherRedemptionRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7)),
                userId, code, userId, code, secondBatch, clock.millis(), clock.millis(), sku);
        if (rows.isEmpty()) throw new BizException(409, "VOUCHER_NOT_AVAILABLE_OR_NOT_APPLICABLE");
        return AppGrowthLifecyclePublisher.priceVoucher(rows.get(0), subtotal);
    }

    private void releaseExpired(String table, long user, String voucher) {
        db.update("UPDATE " + table + " g JOIN nx_robot_purchase p ON p.order_no=g.used_order_no " + """
                JOIN nx_robot_order o ON o.order_no=p.order_no
                SET g.grant_status='AVAILABLE',g.used_order_no=NULL,g.redeemed_amount_usdt=NULL
                WHERE g.user_id=? AND g.voucher_id=? AND g.grant_status='USED' AND o.status='PENDING' AND p.expires_at<=?
                """, user, voucher, LocalDateTime.now(clock));
    }

    void redeem(long userId, String order, VoucherRedemption redemption) {
        if (!redemption.applied()) return;
        String grant = redemption.grantId();
        String table = grantTable(grant);
        if (db.update("UPDATE " + table + """
                 SET grant_status='USED',used_order_no=?,redeemed_amount_usdt=?
                WHERE user_id=? AND grant_id=? AND grant_status='AVAILABLE'
                """, order, redemption.discountUsdt(), userId, grant) != 1) {
            throw new BizException(409, "VOUCHER_REDEMPTION_CONFLICT");
        }
        String source = "nx_robot_voucher".equals(table) ? "ORDINARY"
                : db.queryForObject("SELECT source_type FROM nx_robot_reward_voucher WHERE grant_id=?", String.class, grant);
        db.update("""
                UPDATE nx_robot_purchase SET voucher_grant_id=?,voucher_source=?,voucher_id_snapshot=?,voucher_discount_usdt=?
                WHERE order_no=?
                """, grant, source, redemption.voucherId(), redemption.discountUsdt(), order);
    }

    void requireReserved(long user, String order, String grant) {
        if (grant == null) return;
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM " + grantTable(grant)
                + " WHERE user_id=? AND grant_id=? AND used_order_no=? AND grant_status='USED')",
                Boolean.class, user, grant, order))) {
            throw new BizException(409, "VOUCHER_REDEMPTION_CONFLICT");
        }
    }

    void releasePending(long userId, String order) {
        for (String table : Set.of("nx_robot_voucher", "nx_robot_reward_voucher")) {
            db.update("UPDATE " + table + """
                     SET grant_status='AVAILABLE',used_order_no=NULL,redeemed_amount_usdt=NULL
                    WHERE user_id=? AND used_order_no=? AND grant_status='USED'
                    """, userId, order);
        }
    }

    private String grantTable(String grant) {
        return grant.startsWith("VGR-RB") ? "nx_robot_reward_voucher" : "nx_robot_voucher";
    }

    private boolean newcomer(long userId) {
        return db.queryForObject("SELECT TIMESTAMPDIFF(MONTH,registered_at,?)=0 FROM nx_robot_account WHERE id=?",
                Boolean.class, LocalDateTime.now(clock), userId);
    }

    private static String reference(String voucherId) {
        if (voucherId == null || !voucherId.trim().matches("[A-Za-z0-9._:-]{1,80}")) throw new BizException(422, "VOUCHER_ID_REQUIRED");
        return voucherId.trim();
    }

    private record Grant(String id, String status, boolean replayed) {}
    private record Definition(String audience, int limit, long issued) {}
}
