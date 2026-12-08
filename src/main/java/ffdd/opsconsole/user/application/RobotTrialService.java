package ffdd.opsconsole.user.application;

import ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization;
import ffdd.opsconsole.growth.application.AppTrialLifecycleService;
import ffdd.opsconsole.growth.mapper.AppTrialLifecycleMapper.TrialRow;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotTrialService {
    private final JdbcTemplate db;
    private final Clock clock;
    private final AppTrialLifecycleService terms;
    private final RobotOrderService orders;
    private final RobotDeviceService devices;
    private final RobotAccountService accounts;

    public ApiResult<Map<String, Object>> command(long userId, String kind, String key) {
        return orders.trialCommand(userId, kind, key);
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> state(long userId) {
        var row = find(userId);
        return terms.robotState(row == null ? null : row.trial(), hasRoom(userId),
                row == null ? null : row.orderNo(), row != null && row.refunded(), row == null ? null : row.policy());
    }

    public ApiResult<Map<String, Object>> options(long userId) {
        var row = find(userId);
        return terms.robotPurchaseOptions(row == null ? null : row.trial(), sku -> orders.checkTrialProduct(userId, sku));
    }

    public ApiResult<Map<String, Object>> start(long userId, String product, String name, String version, String key) {
        return orders.command(userId, "TRIAL_START", key, String.valueOf(map("product", product, "name", name, "version", version)), () -> {
            accounts.lockActiveAccount(userId);
            var row = find(userId);
            var claim = terms.newRobotClaim(userId, row == null ? null : row.trial(), hasRoom(userId), product, name, version);
            db.update("DELETE FROM nx_robot_trial WHERE user_id=?", userId);
            db.update("""
                    INSERT INTO nx_robot_trial(user_id,claim_no,sku,product_name,status,days,grace_days,extension_days,
                        daily_usdt,daily_uvt,offset_cap,price,claimed_at,expires_at)
                    VALUES (?,?,?,?,'ACTIVE',?,?,?,?,?,?,?,?,?)
                    """, userId, claim.claimNo(), claim.quotaSnapshot().substring("productCode=".length()), claim.deviceName(),
                    claim.durationDays(), claim.graceDaysSnapshot(), claim.extensionDaysSnapshot(), claim.dailyUsdt(),
                    claim.dailyNex(), claim.offsetCapUsdt(), claim.priceUsdt(), claim.claimedAt(), claim.expiresAt());
            return state(userId);
        });
    }

    public ApiResult<Map<String, Object>> cancel(long userId, String claimNo, String reason, String key) {
        return orders.command(userId, "TRIAL_CANCEL", key, String.valueOf(map("claimNo", claimNo, "reason", reason)), () -> {
            accounts.lockActiveAccount(userId);
            var row = find(userId);
            if (row == null || !"ACTIVE".equals(row.trial().status())
                    || (claimNo != null && !claimNo.equals(row.trial().claimNo()))) {
                throw new BizException(409, "TRIAL_NOT_CANCELLABLE");
            }
            db.update("UPDATE nx_robot_trial SET status='CANCELLED',closed_at=?,reason=?,version=version+1 WHERE user_id=?",
                    LocalDateTime.now(clock), RobotAccountService.optional(reason, 80), userId);
            return state(userId);
        });
    }

    public ApiResult<Map<String, Object>> convert(long userId, String product, BigDecimal amount, String version,
                                                  String key, Authorization authorization) {
        return orders.walletCommand(userId, "TRIAL_CONVERT", key,
                String.valueOf(map("product", product, "amount", amount, "version", version)), authorization, () -> {
                    var row = find(userId);
                    var quote = terms.robotQuote(row == null ? null : row.trial(), product, amount);
                    return new RobotOrderService.WalletAdmission(true,
                            map("claimNo", row.trial().claimNo(), "productNo", quote.productNo()),
                            rejectQuote(row, quote, amount, version));
                }, verifiedVersion -> {
            accounts.lockTopology();
            accounts.lockActiveAccount(userId);
            var row = find(userId);
            var quote = terms.robotQuote(row == null ? null : row.trial(), product, amount);
            var rejection = rejectQuote(row, quote, amount, version);
            if (rejection != null) return rejection;
            // A zero-value trial confirmation still requires payment authorization.
            orders.requireWalletPayment(userId, verifiedVersion, true);
            if (devices.usedSlots(userId) > RobotDeviceService.ACTIVE_SLOTS) {
                throw new BizException(409, "CAPACITY_REPLACEMENT_REQUIRED");
            }
            db.update("""
                    UPDATE nx_robot_trial SET status='REDEEMED',closed_at=?,shadow_usdt=?,shadow_uvt=?,
                        reward_usdt=?,reward_uvt=?,discount=?,amount=?,policy=?,version=version+1 WHERE user_id=?
                    """, LocalDateTime.now(clock), quote.shadowUsdt(), quote.shadowNex(), quote.remainder(),
                    quote.rewardNex(), quote.discount(), quote.amount(), quote.policy(), userId);
            var receipt = orders.convertTrial(userId, key.trim(), quote);
            String no = (String) receipt.get("orderNo");
            db.update("UPDATE nx_robot_trial SET order_no=? WHERE user_id=?", no, userId);
            accounts.credit(userId, quote.remainder(), quote.rewardNex(), "trial", no + ":TRIAL");
            String source = "nx_trial_claim + nx_order + nx_order_item";
            receipt.putAll(map("source", source, "serverCanonical", true, "sourceEnvironment", "PRODUCTION",
                    "provenance", map("source", source, "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", ""),
                    "runId", "", "orderStatus", "PAID", "paymentRail", "UVEL_USDT_WALLET",
                    "paidTotalUsdt", quote.amount().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString(),
                    "claimNo", row.trial().claimNo(), "discountUsdt", quote.discount(),
                    "settlementPolicy", quote.policy(), "quoteVersion", quote.version(),
                    "shadowUsdt", quote.shadowUsdt(), "shadowNex", quote.shadowNex(), "remainderUsdt", quote.remainder(),
                    "rewardNex", quote.rewardNex(), "settlement", quote.settlement()));
            return ApiResult.ok(receipt);
        });
    }

    private ApiResult<Map<String, Object>> rejectQuote(Claim row, AppTrialLifecycleService.RobotQuote quote,
            BigDecimal amount, String version) {
        String code;
        if (!quote.version().equals(version)) code = "TRIAL_QUOTE_CHANGED";
        else if (quote.amount().setScale(2, java.math.RoundingMode.HALF_UP).compareTo(amount) > 0) code = "TRIAL_AMOUNT_MISMATCH";
        else return null;
        return ApiResult.fail(409, code, map("claimNo", row.trial().claimNo(), "productNo", quote.productNo(),
                "quoteVersion", quote.version(), "quote", quote.settlement()));
    }

    private boolean hasRoom(long userId) {
        return devices.usedSlots(userId) < RobotDeviceService.ACTIVE_SLOTS;
    }

    private Claim find(long userId) {
        return db.query("""
                SELECT t.*, COALESCE(o.status='REFUNDED',false) AS refunded
                FROM nx_robot_trial t LEFT JOIN nx_robot_order o ON t.order_no=o.order_no WHERE t.user_id=?
                """, (rs, index) -> {
            var expires = rs.getObject("expires_at", LocalDateTime.class);
            var closed = rs.getObject("closed_at", LocalDateTime.class);
            int grace = rs.getInt("grace_days");
            String status = rs.getString("status");
            String reason = rs.getString("reason");
            var now = LocalDateTime.now(clock);
            if ("ACTIVE".equals(status) && !now.isBefore(expires.plusDays(grace))) {
                status = "CANCELLED";
                reason = "auto_settlement_window_expired";
                closed = expires.plusDays(grace);
            }
            return new Claim(new TrialRow(userId, userId, rs.getString("claim_no"), status, null, null,
                    rs.getString("product_name"), rs.getInt("days"), rs.getBigDecimal("daily_usdt"),
                    rs.getBigDecimal("daily_uvt"), rs.getBigDecimal("offset_cap"), rs.getBigDecimal("price"),
                    "productCode=" + rs.getString("sku"), rs.getObject("claimed_at", LocalDateTime.class), expires,
                    rs.getBigDecimal("shadow_usdt"), rs.getBigDecimal("shadow_uvt"), rs.getBigDecimal("reward_usdt"),
                    rs.getBigDecimal("discount"), rs.getBigDecimal("amount"), null, rs.getLong("version"), reason, closed,
                    grace, rs.getInt("extension_days")), rs.getString("order_no"), rs.getBoolean("refunded"), rs.getString("policy"));
        }, userId).stream().findFirst().orElse(null);
    }

    private record Claim(TrialRow trial, String orderNo, boolean refunded, String policy) {}
}
