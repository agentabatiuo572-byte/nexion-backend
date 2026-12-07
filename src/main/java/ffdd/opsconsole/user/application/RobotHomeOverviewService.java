package ffdd.opsconsole.user.application;

import ffdd.opsconsole.home.application.AppHomeOverviewService;
import ffdd.opsconsole.home.mapper.AppHomeOverviewMapper.OwnedDeviceRow;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nexion.robot.enabled", havingValue = "true")
public class RobotHomeOverviewService {
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotDeviceService devices;
    private final RobotOrderService orders;
    private final AppHomeOverviewService published;
    private final PlatformTransactionManager transactions;

    public ApiResult<Map<String, Object>> overview(long userId, String sessionId) {
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        try {
            PersonalOverview personal = readOnly.execute(status -> personalOverview(userId, sessionId));
            return published.withPublishedOverview(personal.response(), personal.device(),
                    sku -> purchaseEligible(userId, sku));
        } catch (DataAccessException ex) {
            return ApiResult.fail(503, "APP_HOME_OVERVIEW_UNAVAILABLE");
        }
    }

    private PersonalOverview personalOverview(long userId, String sessionId) {
        boolean app = Boolean.TRUE.equals(db.queryForObject("""
                SELECT surface='APP' FROM nx_robot_session WHERE user_id=? AND session_id=?
                """, Boolean.class, userId, sessionId));
        var instant = clock.instant();
        var now = LocalDateTime.ofInstant(instant, StorageTime.ZONE);
        var today = VietnamBusinessPeriod.dateAt(instant);
        var yesterday = today.minusDays(1);
        var dayStart = VietnamBusinessPeriod.storageBoundary(today);
        var previousStart = VietnamBusinessPeriod.storageBoundary(yesterday);
        var previousCutoff = previousStart.plus(Duration.between(dayStart, now));
        var weekStart = today.minusDays(today.getDayOfWeek().getValue() - 1L);
        var monthStart = today.withDayOfMonth(1);
        // Device earnings are recorded by business day. A posting outside that day cannot date the earning within it.
        var totals = db.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN e.business_day=? THEN e.usdt END),0) today_usdt,
                       COALESCE(SUM(CASE WHEN e.business_day=? THEN e.uvt END),0) today_uvt,
                       COALESCE(SUM(CASE WHEN e.business_day=? AND w.created_at>=? AND w.created_at<? THEN e.usdt END),0)
                           yesterday_usdt,
                       COUNT(CASE WHEN e.business_day=? AND e.usdt>0
                           AND (w.created_at IS NULL OR w.created_at<? OR w.created_at>=?) THEN 1 END) undated_yesterday,
                       COALESCE(SUM(CASE WHEN e.business_day>=? THEN e.usdt END),0) week_usdt,
                       COALESCE(SUM(CASE WHEN e.business_day>=? THEN e.uvt END),0) week_uvt,
                       COALESCE(SUM(CASE WHEN e.business_day>=? THEN e.usdt END),0) month_usdt,
                       COALESCE(SUM(CASE WHEN e.business_day>=? THEN e.uvt END),0) month_uvt,
                       COALESCE(SUM(e.usdt),0) all_usdt,COALESCE(SUM(e.uvt),0) all_uvt
                FROM nx_robot_device d JOIN nx_robot_device_earning e ON e.device_id=d.id
                LEFT JOIN nx_robot_wallet_entry w ON w.user_id=d.user_id AND w.category='earnings'
                  AND e.business_day=? AND w.bill_no=CONCAT('RE:',d.id,':',e.business_day,':USDT')
                WHERE d.user_id=? AND e.business_day<=?
                """, today, today, yesterday, previousStart, previousCutoff,
                yesterday, previousStart, dayStart, weekStart, weekStart, monthStart, monthStart, yesterday, userId, today);
        var todayUsdt = (BigDecimal) totals.get("today_usdt");
        var previousUsdt = (BigDecimal) totals.get("yesterday_usdt");
        boolean comparisonKnown = ((Number) totals.get("undated_yesterday")).longValue() == 0L;
        var difference = comparisonKnown ? todayUsdt.subtract(previousUsdt) : null;
        var earnings = new LinkedHashMap<String, Object>();
        // These are simulated device payouts. Job count remains zero without official compute jobs.
        earnings.put("today", period(totals, "today"));
        earnings.put("todayVsYesterdayPct", !comparisonKnown || previousUsdt.signum() == 0 ? null
                : difference.movePointRight(2).divide(previousUsdt, 2, RoundingMode.HALF_UP));
        earnings.put("todayVsYesterdayUsdt", difference);
        earnings.put("week", period(totals, "week"));
        earnings.put("month", period(totals, "month"));
        earnings.put("all", period(totals, "all"));
        var ledger = db.query("""
                SELECT d.id,e.business_day,e.usdt,COALESCE(i.product_name,o.product_name) AS product_name,w.created_at
                FROM nx_robot_device d JOIN nx_robot_device_earning e ON e.device_id=d.id
                JOIN nx_robot_order o ON o.order_no=d.order_no
                LEFT JOIN nx_robot_purchase_item i ON i.order_no=d.order_no AND i.sku_id=d.purchase_sku
                JOIN nx_robot_wallet_entry w ON w.user_id=d.user_id AND w.category='earnings'
                  AND w.bill_no=CONCAT('RE:',d.id,':',e.business_day,IF(e.usdt>0,':USDT',':UVT'))
                WHERE d.user_id=? ORDER BY w.created_at DESC,w.id DESC LIMIT 5
                """, (rs, index) -> Map.of("id", "RE:" + rs.getLong("id") + ":" + rs.getString("business_day"),
                "client", "UVEL", "model", rs.getString("product_name"), "rewardUsdt", rs.getBigDecimal("usdt"),
                "completedAt", rs.getObject("created_at", LocalDateTime.class).atZone(StorageTime.ZONE).toInstant().toString(),
                "synthetic", false), userId);
        var paid = db.queryForObject("""
                SELECT COALESCE(SUM(o.amount_usdt),0)
                FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE o.user_id=? AND o.status='PAID' AND p.paid_at IS NOT NULL
                """, BigDecimal.class, userId);
        var wallet = db.queryForMap("SELECT usdt,uvt FROM nx_robot_wallet WHERE user_id=?", userId);
        var slots = devices.slotUsage(userId);
        var device = db.query("""
                SELECT d.id,d.phone_device,d.daily_usdt,COALESCE(i.product_name,o.product_name) AS product_name,
                       COALESCE(i.sku_id,o.sku_id) AS sku,p.series_code
                FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                LEFT JOIN nx_robot_purchase_item i ON i.order_no=d.order_no AND i.sku_id=d.purchase_sku
                LEFT JOIN nx_product p ON p.product_no=COALESCE(i.sku_id,o.sku_id) AND p.is_deleted=0
                WHERE d.user_id=? AND d.slot_state='ACTIVE' AND d.daily_usdt>0 AND (? OR d.phone_device=0)
                ORDER BY d.daily_usdt DESC,d.id LIMIT 1
                """, (rs, index) -> new OwnedDeviceRow(rs.getString("product_name"), rs.getString("sku"), null,
                rs.getBoolean("phone_device") ? "PHONE" : "DEVICE", rs.getBigDecimal("daily_usdt"),
                rs.getLong("id"), rs.getString("series_code")), userId, app).stream().findFirst().orElse(null);
        var result = new LinkedHashMap<String, Object>();
        result.put("serverCanonical", true);
        result.put("sourceEnvironment", "PRODUCTION");
        result.put("runId", "");
        result.put("generatedAt", instant.toString());
        result.put("accountScope", "authenticated-account");
        result.put("earnings", earnings);
        result.put("earningsLedgerMode", "SETTLED");
        result.put("earningsLedger", ledger);
        result.put("onboarding", Map.of("cumulativePaidUsdt", paid, "activeDevices", slots.active(),
                "slotsUsed", slots.used(), "slotCap", RobotDeviceService.ACTIVE_SLOTS, "reservedSlotCount", slots.reservedOrders(),
                "trialSlotCount", slots.trials(), "walletUsdt", wallet.get("usdt"), "walletNex", wallet.get("uvt")));
        return new PersonalOverview(result, device);
    }

    private Map<String, Object> period(Map<String, Object> totals, String period) {
        return Map.of("usdt", totals.get(period + "_usdt"), "nex", totals.get(period + "_uvt"), "jobCount", 0);
    }

    private boolean purchaseEligible(long userId, String sku) {
        try {
            return Boolean.TRUE.equals(orders.eligibility(userId, sku).get("eligible"));
        } catch (BizException unavailable) {
            return false;
        }
    }

    private record PersonalOverview(Map<String, Object> response, OwnedDeviceRow device) {}
}
