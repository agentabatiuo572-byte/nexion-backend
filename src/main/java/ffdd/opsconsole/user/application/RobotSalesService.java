package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.DirectReferralPolicyService;
import ffdd.opsconsole.team.application.UnilevelCommissionService;
import ffdd.opsconsole.team.domain.DirectReferralPolicy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotSalesService {
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final UnilevelCommissionService commissions;
    private final DirectReferralPolicyService referral;
    @Value("${nexion.robot.phase2-first-enabled:false}")
    private boolean phase2FirstEnabled;

    void record(long buyer, String order, BigDecimal amount, LocalDate businessDay, LocalDateTime sourceTime,
                boolean purchase) {
        var chain = db.query("""
                WITH RECURSIVE ancestors AS (
                    SELECT s.id,s.sponsor_id,child.f3_leg AS leg,s.f3_leg AS parent_leg,s.rank_code,s.enabled,1 AS depth
                    FROM nx_robot_account child JOIN nx_robot_account s ON s.id=child.sponsor_id WHERE child.id=?
                    UNION ALL
                    SELECT s.id,s.sponsor_id,a.parent_leg,s.f3_leg,s.rank_code,s.enabled,a.depth+1
                    FROM ancestors a JOIN nx_robot_account s ON s.id=a.sponsor_id WHERE a.depth<1000
                )
                SELECT id,depth,leg,rank_code,enabled FROM ancestors ORDER BY depth
                """, (rs, index) -> new Ancestor(rs.getLong(1), rs.getInt(2), rs.getString(3),
                Integer.parseInt(rs.getString(4).substring(1)), rs.getBoolean(5)), buyer);
        var firstSeven = chain.stream().limit(7).toList();
        var ranks = firstSeven.stream().map(a -> a.enabled() ? a.rank() : null).toList();
        var month = YearMonth.from(businessDay);
        var volume = firstSeven.stream().map(a -> db.queryForObject("""
                SELECT COALESCE(SUM(v.amount_usdt),0) FROM nx_robot_sale_volume v
                JOIN nx_robot_sale_upline u ON u.order_no=v.order_no
                JOIN nx_robot_order o ON o.order_no=v.order_no AND o.status='PAID'
                WHERE u.beneficiary_id=? AND u.layer_no<=7 AND o.purchase_day>=? AND o.purchase_day<?
                """, BigDecimal.class, a.id(), month.atDay(1), month.plusMonths(1).atDay(1)).add(amount)).toList();
        var plan = commissions.previewRobotBudget(amount, ranks, volume);
        if (!plan.available()) throw new BizException(503, plan.reason());
        db.update("""
                INSERT INTO nx_robot_sale_volume(order_no,amount_usdt,binary_day,pool_day,compute_points)
                SELECT o.order_no,?,?,?,COALESCE((
                    SELECT SUM(i.quantity * item.compute_points)
                    FROM nx_robot_purchase_item i JOIN nx_product item ON item.id=i.product_id WHERE i.order_no=o.order_no
                ),o.quantity*p.compute_points)
                FROM nx_robot_order o JOIN nx_product p ON p.product_no=o.sku_id AND p.is_deleted=0 WHERE o.order_no=?
                """, amount, openDay("BINARY", businessDay), openDay("LEADERSHIP", businessDay), order);
        LocalDateTime unlock = sourceTime.plusDays(commissions.robotCoolingDays());
        var split = firstSeven.isEmpty() || !referral.sevenLayerActive(sourceTime) ? null : referral.atForShare(sourceTime);
        for (var ancestor : chain) {
            var layer = plan.available() && ancestor.depth() <= 7 ? plan.layers().get(ancestor.depth() - 1) : null;
            BigDecimal usdt = layer == null ? BigDecimal.ZERO : layer.budgetUsdt();
            BigDecimal uvt = layer == null ? BigDecimal.ZERO : layer.legacyNex();
            DirectPurchase snapshot = null;
            if (ancestor.depth() == 1 && usdt.signum() > 0 && split != null && split.schemaVersion() == 2
                    && split.purchase().enabled()) {
                BigDecimal price = referral.price();
                if (price == null) throw new BizException(503, "DIRECT_REFERRAL_PRICE_UNAVAILABLE");
                var rule = new DirectReferralPolicy.Rule(true, BigDecimal.valueOf(100),
                        split.purchase().usdtSharePct(), split.purchase().coolingDays());
                var amounts = rule.calculate(usdt, price);
                if (purchase && phase2FirstEnabled) {
                    snapshot = new DirectPurchase(split.policyVersion(), usdt, price, LocalDateTime.now(clock), sourceTime);
                }
                usdt = amounts.usdt();
                uvt = amounts.nex();
            }
            db.update("""
                    INSERT INTO nx_robot_sale_upline(order_no,layer_no,beneficiary_id,f3_leg,usdt,uvt,unlock_at,status,
                        direct_policy_version,direct_basis_usdt,direct_nex_usdt_price,direct_price_locked_at,direct_source_occurred_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, order, ancestor.depth(), ancestor.id(), ancestor.leg(), usdt, uvt, unlock,
                    usdt.signum() == 0 && uvt.signum() == 0 ? "NO_AWARD" : "COOLING",
                    snapshot == null ? null : snapshot.policyVersion(), snapshot == null ? null : snapshot.basis(),
                    snapshot == null ? null : snapshot.price(), snapshot == null ? null : snapshot.lockedAt(),
                    snapshot == null ? null : snapshot.sourceOccurredAt());
        }
        releaseDue(order);
    }

    private LocalDate openDay(String kind, LocalDate purchaseDay) {
        LocalDate end = db.queryForObject("SELECT MAX(end_day) FROM nx_robot_pool_period WHERE kind=?", LocalDate.class, kind);
        return end != null && !purchaseDay.isAfter(end) ? VietnamBusinessPeriod.dateAt(clock.instant()) : purchaseDay;
    }

    @Scheduled(fixedDelayString = "${nexion.robot.commission-unlock-delay-ms:60000}")
    @Transactional
    public void releaseDue() {
        accounts.lockTopology();
        releaseDue(null);
    }

    private void releaseDue(String order) {
        LocalDateTime now = LocalDateTime.now(clock);
        db.update("""
                UPDATE nx_robot_sale_upline u SET u.status='NO_AWARD'
                WHERE u.status='COOLING' AND u.unlock_at<=? AND (? IS NULL OR u.order_no=?)
                  AND NOT (%s)
                """.formatted(RobotAccountService.enabledAtSql("u.beneficiary_id", "u.unlock_at")), now, order, order);
        for (var award : db.query("""
                SELECT u.order_no,u.layer_no,u.beneficiary_id,u.usdt,u.uvt FROM nx_robot_sale_upline u
                JOIN nx_robot_account r ON r.id=u.beneficiary_id AND r.enabled=1
                WHERE u.status='COOLING' AND u.unlock_at<=? AND (? IS NULL OR u.order_no=?)
                ORDER BY u.unlock_at,u.order_no,u.layer_no LIMIT 500
                """, RobotSalesService::award, now, order, order)) {
            accounts.credit(award.beneficiary(), award.usdt(), award.uvt(), "commission", award.reference());
            db.update("UPDATE nx_robot_sale_upline SET status='PAID' WHERE order_no=? AND layer_no=?",
                    award.order(), award.layer());
        }
    }

    void refund(String order) {
        var paid = db.query("""
                SELECT order_no,layer_no,beneficiary_id,usdt,uvt FROM nx_robot_sale_upline
                WHERE order_no=? AND status='PAID' ORDER BY layer_no
                """, RobotSalesService::award, order);
        for (var award : paid) accounts.reverseCommission(award.beneficiary(), award.reference(), award.usdt(), award.uvt());
        db.update("UPDATE nx_robot_sale_upline SET status='REFUNDED' WHERE order_no=? AND status IN ('COOLING','PAID')", order);
    }

    private static Award award(java.sql.ResultSet rs, int index) throws java.sql.SQLException {
        return new Award(rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getBigDecimal(4), rs.getBigDecimal(5));
    }

    private record Ancestor(long id, int depth, String leg, int rank, boolean enabled) {}
    private record DirectPurchase(long policyVersion, BigDecimal basis, BigDecimal price, LocalDateTime lockedAt,
                                  LocalDateTime sourceOccurredAt) {}
    private record Award(String order, int layer, long beneficiary, BigDecimal usdt, BigDecimal uvt) {
        String reference() { return order + ":L" + layer; }
    }
}
