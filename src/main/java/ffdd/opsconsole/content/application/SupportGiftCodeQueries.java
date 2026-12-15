package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportGroupMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class SupportGiftCodeQueries {
    private final ProductionSupportPathGuard guard;
    private final SupportOwnershipService ownership;
    private final SupportGroupMapper groups;
    private final JdbcTemplate db;

    @Value("${nexion.robot.enabled:false}")
    private boolean robotEnabled;

    public record Claims(List<Claim> records, long total, long pageNum, int pageSize, String evaluatedAt) {}
    public record Claim(String claimNo, String claimedAt, String batchNo, String maskedCode, Boolean heldAtClaim,
                        String usdt, String usdtStatus, String uvt, String uvtStatus, int tickets, int usedTickets,
                        Trial device) {}
    public record Trial(long deviceId, String instanceNo, String productName, String startedAt, String trialEndsAt,
                        String endedAt, String endReason, boolean active) {}
    public record Attempts(List<Attempt> items, String lockedUntil, String evaluatedAt) {}
    public record Attempt(String attemptedAt, String category, boolean countsAsError, String lockedUntil) {}

    private boolean authorizeAndCheckRobot(long customer) {
        guard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customer);
        // Keep disabled robots distinct from IDs that may belong to a real customer.
        List<Long> agents = robotEnabled ? db.queryForList("""
                SELECT CASE WHEN enabled=1 THEN support_agent_id END
                FROM nx_robot_account WHERE id=? FOR SHARE
                """, Long.class, customer) : List.of();
        if (agents.isEmpty()) {
            ownership.requireRead(customer);
            return false;
        }

        Long agent = agents.get(0);
        if (agent != null) {
            Long actor = ownership.actorId();
            for (ReadMode mode : List.of(ReadMode.PERSONAL, ReadMode.MANAGED, ReadMode.ALL)) {
                if (groups.readableAgent(new ReadScope(actor, mode, null, null), agent) == 1) return true;
            }
        }
        throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
    }

    private LocalDateTime databaseNow() {
        return db.queryForObject("SELECT NOW(6)", LocalDateTime.class);
    }

    public Claims claims(long customer, long page, int size) {
        boolean robot = authorizeAndCheckRobot(customer);
        SupportWorkbenchService.validatePage(page, size);
        LocalDateTime now = databaseNow();
        if (robot) return new Claims(List.of(), 0, page, size, iso(now));
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_gift_code_claim WHERE user_id=?", Long.class, customer);
        var rows = db.query("""
                SELECT h.claim_no,h.claimed_at,h.usdt_status,h.device_id,h.trial_ends_at,h.ended_at,h.end_reason,
                       b.batch_no,c.masked_code,b.amount_usdt,b.amount_uvt,b.tickets,b.product_name,d.instance_no,
                       u.bucket usdt_bucket,u.released_at usdt_released,v.bucket uvt_bucket,v.released_at uvt_released,
                       (SELECT COUNT(*) FROM nx_growth_spin_ticket t WHERE t.user_id=h.user_id
                          AND t.source_type='GIFT_CODE_REWARD' AND t.source_id LIKE CONCAT(h.claim_no,':%')
                          AND t.status='USED' AND t.is_deleted=0) used_tickets
                FROM nx_gift_code_claim h
                JOIN nx_gift_code_batch b ON b.id=h.batch_id
                JOIN nx_gift_code c ON c.batch_id=h.batch_id AND c.serial_no=h.serial_no
                LEFT JOIN nx_user_device d ON d.id=h.device_id AND d.user_id=h.user_id
                LEFT JOIN nx_earnings_release_entry u ON u.user_id=h.user_id AND u.source_type='GIFT_CODE_REWARD'
                  AND u.source_ref=CONCAT(h.claim_no,':USDT') AND u.asset='USDT' AND u.source_environment='PRODUCTION'
                  AND u.status='ACTIVE' AND u.is_deleted=0
                LEFT JOIN nx_earnings_release_entry v ON v.user_id=h.user_id AND v.source_type='GIFT_CODE_REWARD'
                  AND v.source_ref=CONCAT(h.claim_no,':UVT') AND v.asset='UVT' AND v.source_environment='PRODUCTION'
                  AND v.status='ACTIVE' AND v.is_deleted=0
                WHERE h.user_id=? ORDER BY h.claimed_at DESC,h.claim_no DESC LIMIT ? OFFSET ?
                """, (rs, n) -> {
            String claimedAt = iso(rs.getObject("claimed_at", LocalDateTime.class));
            Trial device = null;
            if (rs.getObject("device_id") != null) {
                var expires = rs.getObject("trial_ends_at", LocalDateTime.class);
                var end = rs.getObject("ended_at", LocalDateTime.class);
                String reason = rs.getString("end_reason");
                if (end == null && !expires.isAfter(now)) {
                    end = expires;
                    reason = "EXPIRED";
                }
                device = new Trial(rs.getLong("device_id"), rs.getString("instance_no"), rs.getString("product_name"),
                        claimedAt, iso(expires), iso(end), reason, end == null);
            }
            String usdt = status(rs.getString("usdt_bucket"), rs.getObject("usdt_released") != null);
            String uvt = status(rs.getString("uvt_bucket"), rs.getObject("uvt_released") != null);
            // Both credits share one risk decision. Only the USDT receipt stores it separately.
            Boolean held = "PENDING_REVIEW".equals(rs.getString("usdt_status"));
            if (rs.getString("usdt_status") == null && rs.getBigDecimal("amount_uvt") != null) {
                held = uvt == null ? null : !"AVAILABLE".equals(uvt);
            }
            return new Claim(rs.getString("claim_no"), claimedAt, rs.getString("batch_no"), rs.getString("masked_code"),
                    held, rs.getString("amount_usdt"), usdt, rs.getString("amount_uvt"), uvt,
                    rs.getInt("tickets"), rs.getInt("used_tickets"), device);
        }, customer, size, (page - 1) * size);
        return new Claims(rows, total, page, size, iso(now));
    }

    private static String status(String bucket, boolean released) {
        if ("pending_review".equals(bucket) || "bonus_locked".equals(bucket)) return "PENDING_REVIEW";
        if ("withdrawable".equals(bucket)) return released ? "RELEASED" : "AVAILABLE";
        return null;
    }

    public Attempts attempts(long customer) {
        boolean robot = authorizeAndCheckRobot(customer);
        LocalDateTime now = databaseNow();
        if (robot) return new Attempts(List.of(), null, iso(now));
        var locked = db.queryForObject("""
                SELECT MAX(locked_until) FROM nx_gift_code_attempt WHERE user_id=? AND locked_until>?
                """, LocalDateTime.class, customer, now);
        var items = db.query("""
                SELECT attempted_at,rejection,counts_as_error,locked_until FROM nx_gift_code_attempt
                WHERE user_id=? AND rejection IS NOT NULL AND attempted_at BETWEEN ? AND ?
                ORDER BY attempted_at DESC,request_hash DESC LIMIT 20
                """, (rs, n) -> new Attempt(iso(rs.getObject("attempted_at", LocalDateTime.class)),
                category(rs.getString("rejection")), rs.getBoolean("counts_as_error"),
                iso(rs.getObject("locked_until", LocalDateTime.class))), customer, now.minusDays(30), now);
        return new Attempts(items, iso(locked), iso(now));
    }

    private static String category(String rejection) {
        return switch (rejection) {
            case "GIFT_CODE_ALREADY_CLAIMED_BY_SELF" -> "ALREADY_REDEEMED_BY_SELF";
            case "GIFT_CODE_ALREADY_CLAIMED" -> "CLAIMED_BY_OTHER";
            case "GIFT_CODE_INVALID_FORMAT", "GIFT_CODE_NOT_FOUND" -> "CODE_NOT_FOUND";
            case "GIFT_CODE_VOIDED" -> "CODE_VOIDED";
            case "GIFT_CODE_EXPIRED" -> "CODE_EXPIRED";
            case "GIFT_CODE_NOT_ACTIVE" -> "CODE_NOT_ACTIVE";
            case "GIFT_CODE_LIMIT_REACHED" -> "LIMIT_REACHED";
            case "GIFT_CODE_LOCKED" -> "LOCKED";
            case "GIFT_CODE_PAUSED" -> "PAUSED";
            case "GIFT_CODE_SLOT_FULL" -> "SLOT_FULL";
            case "GIFT_CODE_NO_CAPACITY", "GIFT_CODE_OUT_OF_STOCK", "GIFT_CODE_PRODUCT_UNAVAILABLE" -> "TRIAL_UNAVAILABLE";
            case "GIFT_CODE_ACCOUNT_INELIGIBLE", "GIFT_CODE_RISK_RESTRICTED" -> "ACCOUNT_RESTRICTED";
            default -> "OTHER";
        };
    }

    private static String iso(LocalDateTime value) {
        return value == null ? null : value.atZone(StorageTime.ZONE).toOffsetDateTime().toString();
    }
}
