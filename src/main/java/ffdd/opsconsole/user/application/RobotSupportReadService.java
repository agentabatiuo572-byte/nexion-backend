package ffdd.opsconsole.user.application;

import ffdd.opsconsole.finance.application.SupportListFundsReadService;
import ffdd.opsconsole.shared.config.StorageTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;
import static ffdd.opsconsole.finance.application.FinanceSupportReadService.decimal;

/** M3 read projections. The caller holds the robot assignment lock for the entire read. */
@Service
@RequiredArgsConstructor
public class RobotSupportReadService {
    private final JdbcTemplate db;

    public Map<String,Object> devices(long user, long page, int size) {
        var counts = db.queryForMap("""
                SELECT COUNT(*) total, COUNT(IF(slot_state<>'STOPPED',1,NULL)) held,
                       COUNT(IF(slot_state='ACTIVE',1,NULL)) online
                FROM nx_robot_device WHERE user_id=?
                """, user);
        var records = db.query("""
                SELECT d.id,d.slot_state,d.daily_usdt,d.daily_uvt,o.source,
                       COALESCE(i.product_name,o.product_name) device_name,
                       COALESCE(p.placed_at,CONVERT_TZ(CAST(o.purchase_day AS DATETIME),'+07:00',@@session.time_zone)) purchased_at
                FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no AND o.user_id=d.user_id
                LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
                LEFT JOIN nx_robot_purchase_item i ON i.order_no=d.order_no AND i.sku_id=d.purchase_sku
                WHERE d.user_id=? ORDER BY d.id DESC LIMIT ? OFFSET ?
                """, (rs, n) -> {
            long id = rs.getLong("id");
            String status = rs.getString("slot_state");
            boolean active = "ACTIVE".equals(status);
            String source = rs.getString("source");
            LocalDateTime at = rs.getObject("purchased_at", LocalDateTime.class);
            String purchased = at == null ? null : at.atZone(StorageTime.ZONE).toInstant().toString();
            return map("id", UserIds.FIRST_ROBOT_ID + id, "userId", user, "instanceNo", "RD-" + id,
                    "sourceChannel", "TRIAL".equals(source) || "PROMOTION_GIFT".equals(source) ? source : "ORDER",
                    "name", rs.getString("device_name"), "status", status, "runtimeStatus", active ? "ONLINE" : "OFFLINE",
                    "datacenter", null, "hashrate", null, "hashrateUnit", null, "storedHashrate", null,
                    "dailyUsdt", null, "dailyNex", null, "estimatedDailyUsdt", decimal(rs.getBigDecimal("daily_usdt")),
                    "estimatedDailyNex", decimal(rs.getBigDecimal("daily_uvt")), "earningsSource", "DEVICE_CONFIGURATION",
                    "hashrateSource", null, "fieldStatuses", Map.of("hashrate","UNKNOWN","dailyUsdt","UNKNOWN","dailyNex","UNKNOWN"),
                    "lastSeenAt", null, "purchasedAt", purchased, "activatedAt", active ? purchased : null, "heartbeatAt", null);
        }, user, size, (page - 1) * size);
        long total = ((Number) counts.get("total")).longValue();
        return map("records", records, "total", total, "pageNum", page, "pageSize", size,
                "heldCount", counts.get("held"), "observedHeldCount", counts.get("held"), "unknownHoldingCount", 0,
                "onlineCount", counts.get("online"), "observedOnlineCount", counts.get("online"), "telemetryUnknownCount", 0,
                "hashrateTotal", total == 0 ? "0" : null, "fieldStatuses",
                Map.of("heldCount", "READY", "onlineCount", "READY", "hashrateTotal", total == 0 ? "READY" : "UNKNOWN"));
    }

    public Map<String,Object> fundSummary(long user) {
        var facts = db.queryForMap("""
                SELECT a.usdt,a.uvt,totals.*,first_pending.withdrawal_no earliestNo,
                       first_pending.submitted_at earliestAt,'REVIEW' earliestStage
                FROM (
                  SELECT COALESCE(SUM(IF(status='ARRIVED',amount_usdt,0)),0) principal,
                         COALESCE(SUM(IF(status='ARRIVED',fee_usdt,0)),0) fee,
                         COALESCE(SUM(IF(status='ARRIVED',net_receive,0)),0) net,
                         COUNT(IF(status='ARRIVED',1,NULL)) successCount,
                         MAX(status='ARRIVED' AND finished_at IS NULL) principalAnomaly,
                         MAX(status='ARRIVED' AND (net_receive IS NULL OR net_receive<0 OR amount_usdt<>fee_usdt+net_receive)) settlementAnomaly,
                         COUNT(IF(status='REVIEWING',1,NULL)) unfinishedCount,
                         COALESCE(SUM(IF(status='REVIEWING',amount_usdt,0)),0) unfinishedPrincipal
                  FROM nx_robot_withdrawal WHERE user_id=?
                ) totals
                LEFT JOIN nx_robot_wallet a ON a.user_id=?
                LEFT JOIN (SELECT withdrawal_no,submitted_at FROM nx_robot_withdrawal
                           WHERE user_id=? AND status='REVIEWING' ORDER BY submitted_at,id LIMIT 1) first_pending ON TRUE
                """, user, user, user);
        return SupportListFundsReadService.robotSummary(facts);
    }

    private static final String WITHDRAWALS = """
            SELECT CONCAT('WITHDRAWAL:',w.id) sourceId,w.withdrawal_no bizNo,'WITHDRAWAL' kind,'USDT' currency,
                   w.amount_usdt principal,w.fee_usdt fee,w.net_receive net,
                   CASE w.status WHEN 'ARRIVED' THEN 'CONFIRMED' WHEN 'RETURNED' THEN 'REFUNDED' ELSE 'REVIEW_PENDING' END status,
                   w.submitted_at createdAt,w.finished_at completedAt,IF(w.network='BANK','VND',NULL) paymentCurrency,
                   q.amount_vnd paymentAmount,IF(w.network='BANK','BANK','CHAIN') payoutMethod,
                   CASE w.status WHEN 'ARRIVED' THEN 'SUCCEEDED' WHEN 'RETURNED' THEN 'RETURNED' ELSE 'REVIEW' END withdrawalStage,
                   IF(w.status='ARRIVED' AND w.finished_at IS NOT NULL,q.amount_vnd,NULL) settledPaymentAmount
            FROM nx_robot_withdrawal w LEFT JOIN nx_robot_bank_quote q
              ON w.network='BANK' AND q.user_id=w.user_id AND q.withdrawal_no=w.withdrawal_no
            WHERE w.user_id=?
            """;

    public Map<String,Object> flows(long user, long page, int size, String currency, String status,
                                    LocalDateTime start, LocalDateTime end, String kind, String group) {
        var query = map("pageNum", page, "limit", size, "kind", kind, "group", group, "currency", currency,
                "from", storageTime(start), "to", storageTime(end));
        // Robots cannot deposit. The unfiltered activity feed also includes wallet entries.
        if ("DEPOSIT".equals(kind)) return SupportListFundsReadService.robotFlows(query, List.of(), 0);
        var args = new ArrayList<Object>();
        var sql = new StringBuilder();
        if (kind == null) {
            sql.append(RobotAccountService.VISIBLE_BILLS).append(", ");
            args.add(user);
            args.add(user);
        } else {
            sql.append("WITH ");
        }
        sql.append("flows AS (").append(WITHDRAWALS);
        args.add(user);
        if (kind == null) {
            sql.append("""
                    UNION ALL
                    SELECT CONCAT('LEDGER:',id),bill_no,
                           CASE category
                             WHEN 'withdrawal' THEN IF(asset='UVT',
                               IF(amount<0,'WITHDRAW_FEE_OFFSET','WITHDRAW_FEE_OFFSET_REFUND'),'WITHDRAW_REFUND')
                             WHEN 'other' THEN 'ADJUSTMENT'
                             WHEN 'purchase' THEN 'ORDER_PURCHASE'
                             WHEN 'refund' THEN 'ORDER_REFUND'
                             WHEN 'earnings' THEN 'DEVICE_EARNING'
                             WHEN 'commission' THEN 'DEVICE_REFERRAL'
                             WHEN 'binary' THEN 'BINARY_COMMISSION'
                             WHEN 'leadership' THEN 'LEADERSHIP_REWARD'
                             WHEN 'promotion' THEN 'PROMOTION_REWARD'
                             WHEN 'rank' THEN IF(bill_no LIKE 'RS-%','VRANK_SALARY','VRANK_REWARD')
                             WHEN 'clawback' THEN 'COMMISSION_CLAWBACK'
                             ELSE category
                           END,asset,amount,NULL,NULL,bill_status,created_at,
                           IF(bill_status='SUCCESS',created_at,NULL),NULL,NULL,NULL,NULL,NULL
                    FROM visible WHERE NOT (asset='USDT' AND category='withdrawal' AND amount<0)
                    """);
        }
        sql.append(") ");
        StringBuilder filter = new StringBuilder(" FROM flows WHERE 1=1");
        if (currency != null) { filter.append(" AND currency=?"); args.add(currency); }
        if (status != null) { filter.append(" AND status=?"); args.add(status); }
        if (start != null) { filter.append(" AND createdAt>=?"); args.add(query.get("from")); }
        if (end != null) { filter.append(" AND createdAt<?"); args.add(query.get("to")); }
        boolean pending = "UNFINISHED".equals(group);
        if (group != null) {
            filter.append(" AND withdrawalStage=?");
            args.add(pending ? "REVIEW" : "SUCCEEDED");
        }
        long total = db.queryForObject(sql + "SELECT COUNT(*)" + filter, Long.class, args.toArray());
        args.add(size);
        args.add((page - 1) * size);
        String order = pending ? " ORDER BY createdAt,sourceId" : " ORDER BY createdAt DESC,sourceId DESC";
        var rows = db.queryForList(sql + "SELECT *" + filter + order + " LIMIT ? OFFSET ?", args.toArray());
        for (var row : rows) {
            if (row.get("withdrawalStage") == null) {
                row.remove("withdrawalStage");
                row.remove("payoutMethod");
                row.remove("settledPaymentAmount");
            }
        }
        return SupportListFundsReadService.robotFlows(query, rows, total);
    }

    private static LocalDateTime storageTime(LocalDateTime utc) {
        return utc == null ? null : LocalDateTime.ofInstant(utc.toInstant(ZoneOffset.UTC), StorageTime.ZONE);
    }
}
