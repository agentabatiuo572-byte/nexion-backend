package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.VRankPromotionEngine;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.domain.VRankEvaluationSnapshot;
import ffdd.opsconsole.team.domain.VRankRewardRuleRow;
import ffdd.opsconsole.team.mapper.TeamCommissionMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotRankService {
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final RobotDeviceService devices;
    private final TeamCommissionRepository rules;
    private final TeamCommissionMapper options;
    private final VRankPromotionEngine engine;
    private final RobotSalaryService salaries;
    private final RobotVoucherService robotVouchers;

    public Map<String, Object> current(long userId) {
        var progress = snapshot(userId);
        return Map.of("rankCode", rank(userId), "source", "nx_team_member + server VRankPerformanceRepository",
                "sourceEnvironment", "PRODUCTION", "runId", "", "serverCanonical", true,
                "progress", Map.of("selfComputePoints", progress.selfComputePoints(), "directRefs", progress.directRefs(),
                        "teamComputePoints", progress.teamComputePoints(), "vDownlineCounts", progress.legCounts()),
                "salary", salaries.salary(userId));
    }

    public Map<String, Object> preview(long userId, String rank) {
        rank = valid(rank);
        var current = rank(userId);
        boolean first = firstReach(userId, rank, current);
        var rewards = first ? rules.selectVRankRewardRulesByRank(rank).stream()
                .filter(rule -> !type(rule).equals("VOUCHER") || voucherAvailable(rule.voucherId()))
                .map(rule -> Map.of("type", type(rule), "name", label(rule), "quantity", quantity(rule))).toList() : List.of();
        return Map.of("rank", rank, "firstReach", first, "rewards", rewards);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> set(long userId, String desired, boolean manual, String note, String key) {
        accounts.lockTopology();
        accounts.lockAccount(userId);
        String current = rank(userId);
        String target = manual ? valid(desired) : current;
        String source = manual ? "MANUAL" : "AUTO";
        apply(userId, current, target, source);
        if (!manual) db.update("DELETE FROM nx_robot_rank_eval WHERE user_id=?", userId);
        var result = Map.<String, Object>of("rank", target, "source", source);
        accounts.record(userId, manual ? "SET_RANK" : "AUTO_RANK", Map.of("rank", current), result,
                RobotAccountService.optional(note, 200), key);
        return result;
    }

    @Scheduled(fixedDelayString = "${nexion.robot.rank-evaluation-delay-ms:21600000}")
    @Transactional
    public void evaluate() {
        accounts.lockTopology();
        var configs = rules.vRankConfigRows();
        if (configs.isEmpty()) return;
        var members = db.query("""
                SELECT r.id,r.rank_code,r.rank_source FROM nx_robot_account r LEFT JOIN nx_robot_rank_eval x ON x.user_id=r.id
                WHERE r.enabled=1 ORDER BY x.evaluated_at,r.id LIMIT 1000
                """, (rs, i) -> new Member(rs.getLong(1), rs.getString(2), rs.getString(3)));
        boolean retain = engine.permanentProtectionEnabled();
        for (var member : members) {
            accounts.lockAccount(member.id());
            int current = Integer.parseInt(member.rank().substring(1));
            int eligible = Math.min(7, VRankPromotionEngine.reachableRankIndex(snapshot(member.id()), configs));
            int target = eligible > current ? current + 1 : retain || "MANUAL".equals(member.source()) ? current : eligible;
            if (target != current) apply(member.id(), member.rank(), "V" + target, member.source());
            LocalDateTime now = LocalDateTime.now(clock);
            db.update("""
                    INSERT INTO nx_robot_rank_eval(user_id,evaluated_at) VALUES (?,?)
                    ON DUPLICATE KEY UPDATE evaluated_at=?
                    """, member.id(), now, now);
        }
    }

    private void apply(long userId, String current, String target, String source) {
        if (firstReach(userId, target, current)) {
            db.update("INSERT INTO nx_robot_rank_reached(user_id,rank_code,reached_at) VALUES (?,?,?)",
                    userId, target, LocalDateTime.now(clock));
            for (var reward : rules.selectVRankRewardRulesByRank(target)) deliver(userId, target, reward);
        }
        if (!current.equals(target)) db.update("INSERT INTO nx_robot_rank_change(user_id,rank_code,changed_at) VALUES (?,?,?)",
                userId, target, LocalDateTime.now(clock));
        db.update("UPDATE nx_robot_account SET rank_code=?,rank_source=? WHERE id=?", target, source, userId);
    }

    private boolean firstReach(long userId, String target, String current) {
        return target.compareTo(current) > 0 && !db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_rank_change WHERE user_id=? AND rank_code>=?)
                """, Boolean.class, userId, target);
    }

    private void deliver(long userId, String rank, VRankRewardRuleRow reward) {
        String type = type(reward);
        BigDecimal quantity = quantity(reward);
        String reference = null;
        switch (type) {
            case "UVT", "USDT" -> {
                String bill = "R-F1:" + userId + ":" + rank + ":" + reward.sortOrder();
                accounts.credit(userId, "USDT".equals(type) ? quantity : BigDecimal.ZERO,
                        "UVT".equals(type) ? quantity : BigDecimal.ZERO, "rank", bill);
            }
            case "SKU" -> reference = devices.grantRankReward(userId, reward.skuId(), quantity.intValueExact());
            case "VOUCHER" -> {
                if (!robotVouchers.grantRankReward(userId, reward.voucherId())) return;
                reference = reward.voucherId();
            }
            default -> { }
        }
        db.update("""
                INSERT INTO nx_robot_rank_reward(user_id,rank_code,reward_id,reward_type,reward_ref,quantity)
                VALUES (?,?,?,?,?,?)
                """, userId, rank, reward.rewardId(), type, reference, quantity);
    }

    public VRankEvaluationSnapshot snapshot(long userId) {
        var self = db.queryForObject("""
                SELECT COALESCE(SUM(v.compute_points),0) FROM nx_robot_sale_volume v
                JOIN nx_robot_order o ON o.order_no=v.order_no WHERE o.user_id=?
                """, BigDecimal.class, userId);
        var team = db.queryForObject("""
                WITH RECURSIVE members AS (
                    SELECT id,1 AS depth FROM nx_robot_account WHERE sponsor_id=?
                    UNION ALL
                    SELECT r.id,m.depth+1 FROM nx_robot_account r JOIN members m ON r.sponsor_id=m.id WHERE m.depth<7
                )
                SELECT COALESCE(SUM(v.compute_points),0) FROM nx_robot_sale_volume v
                JOIN nx_robot_order o ON o.order_no=v.order_no JOIN members m ON m.id=o.user_id
                """, BigDecimal.class, userId);
        int direct = db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_account r WHERE (r.sponsor_id=? OR r.sponsor_id IN (
                    SELECT d.id FROM nx_robot_account d WHERE d.sponsor_id=?)) AND EXISTS (
                    SELECT 1 FROM nx_robot_order o JOIN nx_robot_sale_volume v ON v.order_no=o.order_no
                    WHERE o.user_id=r.id AND o.status='PAID')
                """, Integer.class, userId, userId);
        Map<Integer, Integer> legs = new java.util.TreeMap<>();
        db.query("""
                SELECT CAST(SUBSTRING(r.rank_code,2) AS UNSIGNED) AS rank_no,COUNT(*) AS total
                FROM nx_robot_account r WHERE r.enabled=1 AND (r.sponsor_id=? OR r.sponsor_id IN (
                    SELECT d.id FROM nx_robot_account d WHERE d.sponsor_id=? AND d.enabled=1))
                GROUP BY rank_no
                """, rs -> { legs.put(rs.getInt(1), rs.getInt(2)); }, userId, userId);
        return new VRankEvaluationSnapshot(self.longValue(), team.longValue(), direct, legs);
    }

    private boolean voucherAvailable(String id) {
        return options.vRankVoucherOptions(clock.millis()).stream().anyMatch(voucher -> id.equals(voucher.get("id")));
    }

    private String rank(long userId) {
        var rows = db.query("SELECT rank_code FROM nx_robot_account WHERE id=?", (rs, i) -> rs.getString(1), userId);
        if (rows.isEmpty()) throw new BizException(404, "ROBOT_NOT_FOUND");
        return rows.get(0);
    }

    private static String valid(String rank) {
        if (rank == null || !rank.matches("V[0-8]")) throw new BizException(422, "ROBOT_RANK_INVALID");
        return rank;
    }

    private static String type(VRankRewardRuleRow rule) {
        return switch (rule.rewardType().toLowerCase(Locale.ROOT)) {
            case "usdt" -> "USDT";
            case "nex", "uvt" -> "UVT";
            case "sku" -> "SKU";
            case "voucher" -> "VOUCHER";
            default -> "OTHER";
        };
    }

    private static String label(VRankRewardRuleRow reward) {
        if (reward.customLabel() != null && !reward.customLabel().isBlank()) return reward.customLabel();
        return switch (type(reward)) {
            case "SKU" -> reward.skuId();
            case "VOUCHER" -> reward.voucherId();
            default -> type(reward);
        };
    }

    private static BigDecimal quantity(VRankRewardRuleRow reward) {
        return reward.amount() == null ? BigDecimal.ONE : reward.amount();
    }

    private record Member(long id, String rank, String source) {}
}
