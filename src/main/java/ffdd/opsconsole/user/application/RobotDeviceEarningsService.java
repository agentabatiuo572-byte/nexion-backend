package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyExecutionContext;
import ffdd.opsconsole.team.application.DirectReferralPolicyService;
import ffdd.opsconsole.team.domain.DirectReferralPolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
class RobotDeviceEarningsService {
    static final int MAX_BACKFILL_DAYS = 90;
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final String DELIVERED_AT = """
            CASE o.source
                WHEN 'PURCHASE' THEN p.paid_at
                WHEN 'TRIAL_CONVERT' THEN p.paid_at
                WHEN 'GRANT' THEN (SELECT MIN(g.created_at) FROM nx_robot_operation g
                    WHERE g.user_id=o.user_id AND g.action='DEVICES_GRANT'
                      AND JSON_UNQUOTE(JSON_EXTRACT(g.after_value,'$.orderNo'))=o.order_no)
                WHEN 'RANK_REWARD' THEN (SELECT MIN(r.reached_at) FROM nx_robot_rank_reward w
                    JOIN nx_robot_rank_reached r ON r.user_id=w.user_id AND r.rank_code=w.rank_code
                    WHERE w.user_id=o.user_id AND w.reward_type='SKU' AND w.reward_ref=o.order_no)
                WHEN 'PROMOTION_GIFT' THEN (SELECT MIN(paid.paid_at) FROM nx_robot_promotion_quote q
                    JOIN nx_robot_purchase paid ON paid.order_no=q.order_no
                    WHERE JSON_SEARCH(q.snapshot,'one',o.order_no,NULL,'$.effects[*].gift') IS NOT NULL)
            END
            """;
    private static final String AUTO_START = "AND a.business_day>=DATE("
            + BusinessPeriodSql.businessTime(BusinessCalendar.GROWTH_TEAM, "f.delivered_at") + ")";
    private static final String ACTIVE_DEVICE = "d.slot_state='ACTIVE' AND o.status='PAID'";
    private static final String READY_REWARD = "e.price_usdt>0 AND (e.usdt>0 OR e.uvt>0)";
    private static final String FORFEITURE = RobotAccountService.deviceRewardForfeitureSql(
            "d.user_id", "e.beneficiary_id", "e.business_day", "e.release_at");

    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final DirectReferralPolicyService policies;
    private final TransactionTemplate transaction;

    RobotDeviceEarningsService(JdbcTemplate db, Clock clock, RobotAccountService accounts,
                               DirectReferralPolicyService policies, PlatformTransactionManager transactions) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
        this.policies = policies;
        transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void creditDailyEarnings(long owner) {
        LocalDate today = VietnamBusinessPeriod.dateAt(clock.instant());
        settle(owner, null, today.minusDays(MAX_BACKFILL_DAYS), today, null);
    }

    void settleBeforeRateChange(long owner, long deviceId, LocalDate today) {
        settle(owner, deviceId, today.minusDays(MAX_BACKFILL_DAYS), today, null);
    }

    BackfillOutcome backfill(long owner, int days, AdminIdempotencyExecutionContext.Command command) {
        var id = command.recordId();
        // The receipt's committed creation time fixes the first request day even if the worker dies before starting.
        var submittedAt = db.queryForObject("SELECT created_at FROM nx_admin_idempotency_record WHERE id=?",
                LocalDateTime.class, id);
        var firstDay = VietnamBusinessPeriod.dateAt(submittedAt.atZone(VietnamBusinessPeriod.STORAGE_ZONE).toInstant());
        var from = firstDay.minusDays(days);
        var through = firstDay.minusDays(1);
        var completed = transaction.execute(status -> {
            db.update("""
                    INSERT INTO nx_robot_earnings_backfill(command_id,from_day,through_day,completed_through) VALUES (?,?,?,?)
                    ON DUPLICATE KEY UPDATE command_id=nx_robot_earnings_backfill.command_id
                    """, id, from, through, from.minusDays(1));
            return db.queryForObject("""
                    SELECT through_day,completed_through,rejection_code,rejection_message
                    FROM nx_robot_earnings_backfill WHERE command_id=?
                    """, (rs, i) -> new BackfillRange(rs.getObject(1, LocalDate.class),
                    rs.getObject(2, LocalDate.class), rs.getObject(3, Integer.class), rs.getString(4)), id);
        });
        BizException businessRejection = completed.rejectionCode() == null ? null
                : new BizException(completed.rejectionCode(), completed.rejectionMessage());
        try {
            if (businessRejection == null && completed.completedThrough().isBefore(completed.through())) {
                settle(owner, null, completed.completedThrough().plusDays(1), completed.through(), id);
            }
        } catch (BizException rejection) {
            if (rejection.getCode() < 400 || rejection.getCode() >= 500) throw rejection;
            transaction.executeWithoutResult(status -> db.update("""
                    UPDATE nx_robot_earnings_backfill SET rejection_code=?,rejection_message=? WHERE command_id=?
                    """, rejection.getCode(), rejection.getMessage(), id));
            businessRejection = rejection;
        }
        var summary = db.queryForObject("""
                SELECT COUNT(DISTINCT e.business_day) credited,
                       COUNT(DISTINCT CASE WHEN e.business_day<=b.completed_through THEN e.business_day END) finished_credited,
                       DATEDIFF(b.completed_through,b.from_day)+1 finished,
                       COALESCE(SUM(e.usdt),0) usdt,COALESCE(SUM(e.uvt),0) uvt
                FROM nx_robot_earnings_backfill b LEFT JOIN nx_robot_device_earning e ON e.backfill_id=b.command_id
                WHERE b.command_id=? GROUP BY b.command_id,b.completed_through,b.from_day
                """, (rs, i) -> new BackfillTotals(rs.getInt("credited"),
                rs.getInt("finished") - rs.getInt("finished_credited"),
                new Amounts(rs.getBigDecimal("usdt"), rs.getBigDecimal("uvt"))), id);
        var referrals = db.queryForObject("""
                SELECT COALESCE(SUM(e.usdt),0),COALESCE(SUM(e.uvt),0)
                FROM nx_robot_device_earning f JOIN nx_robot_earning_referral e
                  ON e.device_id=f.device_id AND e.business_day=f.business_day
                JOIN nx_robot_device d ON d.id=e.device_id
                WHERE f.backfill_id=? AND (e.released_at IS NOT NULL OR (e.forfeiture_reason IS NULL AND (%s) IS NULL))
                """.formatted(FORFEITURE), (rs, i) -> new Amounts(rs.getBigDecimal(1), rs.getBigDecimal(2)), id);
        return new BackfillOutcome(summary(summary.credited(), summary.skipped(), summary.earnings(), referrals), businessRejection);
    }

    private void settle(long owner, Long deviceId, LocalDate from, LocalDate through, Long backfillId) {
        boolean automatic = backfillId == null;
        var missing = loadMissing(owner, deviceId, from, through, automatic);
        if (missing.isEmpty()) {
            if (!automatic) {
                loadAccounts(owner);
                completeThrough(backfillId, through);
            }
            return;
        }
        AccountScope scope = loadAccounts(owner);
        var now = LocalDateTime.now(clock);
        var days = new ArrayList<EarningDay>();
        for (LocalDate day = from; !day.isAfter(through); day = day.plusDays(1)) {
            var start = VietnamBusinessPeriod.storageBoundary(day);
            var end = VietnamBusinessPeriod.storageBoundary(day.plusDays(1));
            var eligible = scope.owner().enabledOn(start, end)
                    ? missing.getOrDefault(day, List.of()) : List.<Device>of();
            days.add(new EarningDay(day, start, end, eligible));
        }

        var timeline = new TreeMap<Instant, DirectReferralPolicy>();
        Instant cutover = null;
        BigDecimal price = null;
        if (scope.first() != null && days.stream().anyMatch(day -> !day.devices().isEmpty())) {
            for (var policy : policies.policiesDuring(VietnamBusinessPeriod.storageBoundary(from), now)) {
                timeline.put(policy.effectiveAt(), policy);
            }
            cutover = policies.cutoverAt();
            price = policies.price();
        }
        for (var day : days) {
            for (var device : day.devices()) {
                LocalDateTime source = automatic && device.deliveredAt().isAfter(day.start())
                        ? device.deliveredAt() : day.start();
                var policyAt = source.atZone(clock.getZone()).toInstant();
                var policy = timeline.floorEntry(policyAt);
                var rewards = policy == null || cutover == null || policyAt.isBefore(cutover) ? List.<Reward>of()
                        : rewards(scope, day, source, policy.getValue());
                var sourceDevice = new DeviceDay(device.id(), day.day());
                if (deviceId != null) {
                    // C7 rate change already owns the topology and wallet transaction.
                    creditDay(scope, sourceDevice, rewards, price, null);
                } else {
                    var capturedPrice = price;
                    transaction.executeWithoutResult(status -> creditDay(scope, sourceDevice, rewards, capturedPrice, backfillId));
                }
            }
            if (!automatic) completeThrough(backfillId, day.day());
        }
    }

    private void completeThrough(long backfillId, LocalDate day) {
        transaction.executeWithoutResult(status -> db.update(
                "UPDATE nx_robot_earnings_backfill SET completed_through=? WHERE command_id=?", day, backfillId));
    }

    private Map<LocalDate, List<Device>> loadMissing(long owner, Long deviceId, LocalDate from, LocalDate through,
                                                     boolean automatic) {
        return db.query("""
                WITH RECURSIVE earning_days(business_day) AS (
                    SELECT CAST(? AS DATE)
                    UNION ALL
                    SELECT DATE_ADD(business_day, INTERVAL 1 DAY) FROM earning_days WHERE business_day<?
                ), fleet AS (
                    SELECT d.id,o.purchase_day,%s AS delivered_at
                    FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                    LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
                    WHERE d.user_id=? AND %s AND (? IS NULL OR d.id=?)
                      AND (d.phone_device=0 OR NOT EXISTS(
                          SELECT 1 FROM nx_robot_session s
                          WHERE s.user_id=d.user_id AND s.surface<>'APP' AND s.revoked=0 AND s.expires_at>?
                      ))
                )
                SELECT f.id,a.business_day,f.delivered_at
                FROM fleet f JOIN earning_days a ON a.business_day>=f.purchase_day
                WHERE NOT EXISTS(
                    SELECT 1 FROM nx_robot_device_earning e WHERE e.device_id=f.id AND e.business_day=a.business_day
                )
                %s
                ORDER BY a.business_day,f.id
                """.formatted(automatic ? DELIVERED_AT : "NULL", ACTIVE_DEVICE, automatic ? AUTO_START : ""),
                rs -> {
                    var missing = new LinkedHashMap<LocalDate, List<Device>>();
                    while (rs.next()) {
                        var day = rs.getObject("business_day", LocalDate.class);
                        missing.computeIfAbsent(day, key -> new ArrayList<>())
                                .add(new Device(rs.getLong("id"), rs.getObject("delivered_at", LocalDateTime.class)));
                    }
                    return missing;
                }, from, through, owner, deviceId, deviceId, LocalDateTime.now(clock));
    }

    private AccountScope loadAccounts(long owner) {
        return db.query("""
                SELECT a.id owner_id,a.enabled owner_enabled,b.id first_id,b.enabled first_enabled,
                       c.id second_id,c.enabled second_enabled,h.id,h.user_id,h.changed_at,h.enabled
                FROM nx_robot_account a LEFT JOIN nx_robot_account b ON b.id=a.sponsor_id
                LEFT JOIN nx_robot_account c ON c.id=b.sponsor_id
                LEFT JOIN nx_robot_status_history h ON h.user_id IN (a.id,b.id,c.id)
                WHERE a.id=? ORDER BY h.changed_at,h.id
                """, rs -> {
            if (!rs.next()) throw new BizException(404, "ROBOT_NOT_FOUND");
            var account = member(rs, "owner");
            var first = member(rs, "first");
            var second = member(rs, "second");
            long historyVersion = 0L;
            var history = new HashMap<Long, List<StatusChange>>();
            do {
                long id = rs.getLong("id");
                if (id == 0) continue;
                historyVersion = Math.max(historyVersion, id);
                history.computeIfAbsent(rs.getLong("user_id"), key -> new ArrayList<>())
                        .add(new StatusChange(rs.getObject("changed_at", LocalDateTime.class), rs.getBoolean("enabled")));
            } while (rs.next());
            return new AccountScope(account.withHistory(history),
                    first == null ? null : first.withHistory(history), second == null ? null : second.withHistory(history),
                    historyVersion);
        }, owner);
    }

    private static Member member(ResultSet rs, String name) throws SQLException {
        Long id = rs.getObject(name + "_id", Long.class);
        return id == null ? null : new Member(id, rs.getBoolean(name + "_enabled"), List.of());
    }

    private static List<Reward> rewards(AccountScope scope, EarningDay day, LocalDateTime source,
                                        DirectReferralPolicy policy) {
        var rule = policy.deviceEarning();
        if (!rule.enabled()) return List.of();
        var result = new ArrayList<Reward>(2);
        var releaseAt = source.plusDays(rule.coolingDays());
        if (scope.first().enabledOn(day.start(), day.end())) {
            result.add(new Reward(scope.first(), 1, policy.policyVersion(), rule, releaseAt));
        }
        if (scope.second() != null && rule.level2RatePct().signum() > 0
                && scope.second().enabledOn(day.start(), day.end())) {
            result.add(new Reward(scope.second(), 2, policy.policyVersion(), secondLayer(rule), releaseAt));
        }
        return result;
    }

    private void creditDay(AccountScope scope, DeviceDay device, List<Reward> rewards, BigDecimal price, Long backfillId) {
        accounts.lockTopology();
        accounts.lockAccount(scope.owner().id());
        requireSameAccounts(scope);
        var amounts = db.query("""
                    SELECT COALESCE(r.prior_usdt,d.daily_usdt),COALESCE(r.prior_uvt,d.daily_uvt)
                    FROM nx_robot_device d
                    JOIN nx_robot_order o ON o.order_no=d.order_no
                    LEFT JOIN nx_robot_device_rate_change r ON r.device_id=d.id AND r.effective_day=(
                        SELECT MIN(h.effective_day) FROM nx_robot_device_rate_change h WHERE h.device_id=d.id AND h.effective_day>?
                    )
                    WHERE d.id=? AND d.user_id=? AND %s AND NOT EXISTS(
                        SELECT 1 FROM nx_robot_device_earning e WHERE e.device_id=d.id AND e.business_day=?
                    )
                    AND (d.phone_device=0 OR NOT EXISTS(SELECT 1 FROM nx_robot_session s
                        WHERE s.user_id=d.user_id AND s.surface<>'APP' AND s.revoked=0 AND s.expires_at>?))
                    """.formatted(ACTIVE_DEVICE), (rs, i) -> new Amounts(rs.getBigDecimal(1), rs.getBigDecimal(2)),
                    device.day(), device.id(), scope.owner().id(), device.day(), LocalDateTime.now(clock));
        if (amounts.isEmpty()) return;
        Amounts earning = amounts.get(0);
        db.update("INSERT INTO nx_robot_device_earning(device_id,business_day,usdt,uvt,backfill_id) VALUES (?,?,?,?,?)",
                device.id(), device.day(), earning.usdt(), earning.uvt(), backfillId);
        if (!earning.positive()) return;
        accounts.credit(scope.owner().id(), earning.usdt(), earning.uvt(), "earnings",
                "RE:" + device.id() + ":" + device.day());
        var now = LocalDateTime.now(clock);
        for (var reward : rewards) insertReward(device, earning, reward, price, now);
    }

    private void requireSameAccounts(AccountScope scope) {
        Long first = scope.first() == null ? null : scope.first().id();
        Long second = scope.second() == null ? null : scope.second().id();
        // The lock prevents changes during this unit. Check whether inputs changed between committed units.
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM nx_robot_account a LEFT JOIN nx_robot_account b ON b.id=a.sponsor_id
                    WHERE a.id=? AND a.sponsor_id<=>? AND b.sponsor_id<=>? AND NOT EXISTS(
                        SELECT 1 FROM nx_robot_status_history h
                        WHERE h.user_id IN (a.id,b.id,b.sponsor_id) AND h.id>?
                    )
                )
                """, Boolean.class, scope.owner().id(), first, second, scope.historyVersion()))) {
            throw new BizException(409, "ROBOT_EARNINGS_SCOPE_CHANGED");
        }
    }

    private void insertReward(DeviceDay device, Amounts earning, Reward reward, BigDecimal price, LocalDateTime now) {
        if (price == null) {
            // A zero price is a pending calculation. It reserves the unique source and original policy/upline.
            writeReward(device, reward, ZERO, Amounts.ZERO, null, null);
            return;
        }
        var amount = calculate(reward.rule(), earning, price);
        if (!amount.positive()) return;
        boolean due = !reward.releaseAt().isAfter(now);
        boolean forfeited = due && !reward.member().enabledAt(reward.releaseAt());
        boolean release = due && !forfeited && reward.member().enabled();
        writeReward(device, reward, price, amount, release ? now : null,
                forfeited ? "BENEFICIARY_DISABLED_AT_MATURITY" : null);
        if (release) creditReward(reward.member().id(), device, reward.layer(), amount);
    }

    private void writeReward(DeviceDay device, Reward reward, BigDecimal price, Amounts amount, LocalDateTime released,
                             String forfeiture) {
        db.update("""
                INSERT INTO nx_robot_earning_referral
                   (device_id,business_day,layer_no,beneficiary_id,policy_version,price_usdt,usdt,uvt,release_at,released_at,forfeiture_reason)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, device.id(), device.day(), reward.layer(), reward.member().id(), reward.version(),
                price, amount.usdt(), amount.uvt(), reward.releaseAt(), released, forfeiture);
    }

    void releaseDueReferrals() {
        markForfeitedReferrals();
        try {
            pricePendingReferrals();
        } catch (RuntimeException failure) {
            log.warn("Robot referral pricing scan remains pending", failure);
        }
        var due = db.query("""
                SELECT e.id,e.device_id,e.business_day,e.layer_no,e.beneficiary_id,e.usdt,e.uvt
                FROM nx_robot_earning_referral e JOIN nx_robot_account r ON r.id=e.beneficiary_id AND r.enabled=1
                JOIN nx_robot_device d ON d.id=e.device_id
                WHERE e.released_at IS NULL AND e.forfeiture_reason IS NULL AND e.release_at<=? AND %s AND (%s) IS NULL
                ORDER BY e.release_at,e.id LIMIT 500
                """.formatted(READY_REWARD, FORFEITURE),
                (rs, row) -> new DueReward(rs.getLong(1), deviceDay(rs), rs.getInt(4), rs.getLong(5),
                        new Amounts(rs.getBigDecimal(6), rs.getBigDecimal(7))), LocalDateTime.now(clock));
        for (var reward : due) {
            try {
                transaction.executeWithoutResult(status -> {
                    accounts.lockTopology();
                    if (db.update("""
                            UPDATE nx_robot_earning_referral e JOIN nx_robot_account r ON r.id=e.beneficiary_id
                            JOIN nx_robot_device d ON d.id=e.device_id
                            SET e.released_at=? WHERE e.id=? AND e.released_at IS NULL AND e.forfeiture_reason IS NULL
                              AND r.enabled=1 AND (%s) IS NULL
                            """.formatted(FORFEITURE), LocalDateTime.now(clock), reward.id()) == 1) {
                        creditReward(reward.beneficiary(), reward.device(), reward.layer(), reward.amount());
                    }
                });
            } catch (RuntimeException failure) {
                log.warn("Robot referral release remains pending id={}", reward.id(), failure);
            }
        }
    }

    private void markForfeitedReferrals() {
        transaction.executeWithoutResult(status -> {
            accounts.lockTopology();
            var losses = db.query("""
                    SELECT e.id,%s reason FROM nx_robot_earning_referral e JOIN nx_robot_device d ON d.id=e.device_id
                    WHERE e.released_at IS NULL AND e.forfeiture_reason IS NULL AND (%s) IS NOT NULL
                    ORDER BY e.release_at,e.id LIMIT 500
                    """.formatted(FORFEITURE, FORFEITURE),
                    (rs, i) -> new Object[] {rs.getString("reason"), rs.getLong("id")});
            if (!losses.isEmpty()) {
                db.batchUpdate("UPDATE nx_robot_earning_referral SET forfeiture_reason=? WHERE id=?", losses);
            }
        });
    }

    private void pricePendingReferrals() {
        var pending = db.query("""
                SELECT e.device_id,e.business_day FROM nx_robot_earning_referral e
                WHERE e.released_at IS NULL AND e.forfeiture_reason IS NULL AND e.price_usdt=0
                GROUP BY e.device_id,e.business_day ORDER BY MIN(e.release_at),MIN(e.id) LIMIT 250
                """, (rs, row) -> new DeviceDay(rs.getLong(1), rs.getObject(2, LocalDate.class)));
        if (pending.isEmpty()) return;
        BigDecimal currentPrice = policies.price();
        Map<Long, DirectReferralPolicy> originalPolicies = new HashMap<>();
        for (var device : pending) {
            try {
                transaction.executeWithoutResult(status -> {
                    accounts.lockTopology();
                    // Reuse a priced sibling on legacy/partially restored rows. New rows price both layers together.
                    BigDecimal lockedPrice = db.queryForObject("""
                            SELECT MIN(price_usdt) FROM nx_robot_earning_referral
                            WHERE device_id=? AND business_day=? AND price_usdt>0
                            """, BigDecimal.class, device.id(), device.day());
                    BigDecimal price = lockedPrice == null ? currentPrice : lockedPrice;
                    if (price == null) return;
                    var rewards = db.query("""
                            SELECT e.id,e.layer_no,e.policy_version,f.usdt,f.uvt,%s reason
                            FROM nx_robot_earning_referral e JOIN nx_robot_device d ON d.id=e.device_id
                            JOIN nx_robot_device_earning f ON f.device_id=e.device_id AND f.business_day=e.business_day
                            WHERE e.device_id=? AND e.business_day=? AND e.released_at IS NULL
                              AND e.forfeiture_reason IS NULL AND e.price_usdt=0
                            """.formatted(FORFEITURE), (rs, row) -> new PendingReward(rs.getLong(1), rs.getInt(2), rs.getLong(3),
                            new Amounts(rs.getBigDecimal(4), rs.getBigDecimal(5)), rs.getString("reason")), device.id(), device.day());
                    for (var reward : rewards) {
                        if (reward.forfeiture() != null) {
                            db.update("UPDATE nx_robot_earning_referral SET forfeiture_reason=? WHERE id=?",
                                    reward.forfeiture(), reward.id());
                            continue;
                        }
                        var policy = originalPolicies.computeIfAbsent(reward.version(), policies::policyByVersion);
                        if (policy.policyVersion() != reward.version()) throw new BizException(503, "DIRECT_REFERRAL_POLICY_INVALID");
                        var rule = reward.layer() == 1 ? policy.deviceEarning() : secondLayer(policy.deviceEarning());
                        var amount = calculate(rule, reward.earning(), price);
                        db.update("UPDATE nx_robot_earning_referral SET price_usdt=?,usdt=?,uvt=? WHERE id=?",
                                price, amount.usdt(), amount.uvt(), reward.id());
                    }
                });
            } catch (RuntimeException failure) {
                log.warn("Robot referral calculation remains pending device={} day={}", device.id(), device.day(), failure);
            }
        }
    }

    private static DeviceDay deviceDay(ResultSet rs) throws SQLException {
        return new DeviceDay(rs.getLong(2), rs.getObject(3, LocalDate.class));
    }

    private static DirectReferralPolicy.Rule secondLayer(DirectReferralPolicy.Rule rule) {
        return new DirectReferralPolicy.Rule(true, rule.level2RatePct(), rule.usdtSharePct(), rule.coolingDays());
    }

    private static Amounts calculate(DirectReferralPolicy.Rule rule, Amounts earning, BigDecimal price) {
        var amount = rule.calculate(earning.usdt().add(earning.uvt().multiply(price)), price);
        return amount.payable() ? new Amounts(amount.usdt(), amount.nex()) : Amounts.ZERO;
    }

    private void creditReward(long beneficiary, DeviceDay device, int layer, Amounts payout) {
        accounts.credit(beneficiary, payout.usdt(), payout.uvt(), "commission",
                "RR:" + device.id() + ":" + device.day() + ":" + layer);
    }

    record BackfillOutcome(Map<String, Object> summary, BizException rejection) {}
    private record BackfillRange(LocalDate through, LocalDate completedThrough, Integer rejectionCode,
                                 String rejectionMessage) {}
    private record BackfillTotals(int credited, int skipped, Amounts earnings) {}
    private record Device(long id, LocalDateTime deliveredAt) {}
    private record DeviceDay(long id, LocalDate day) {}
    private record EarningDay(LocalDate day, LocalDateTime start, LocalDateTime end, List<Device> devices) {}
    private record AccountScope(Member owner, Member first, Member second, long historyVersion) {}
    private record StatusChange(LocalDateTime at, boolean enabled) {}
    private record Member(long id, boolean enabled, List<StatusChange> history) {
        Member withHistory(Map<Long, List<StatusChange>> changes) {
            return new Member(id, enabled, changes.getOrDefault(id, List.of()));
        }

        boolean enabledAt(LocalDateTime at) {
            boolean eligible = true;
            for (var change : history) {
                if (change.at().isAfter(at)) break;
                eligible = change.enabled();
            }
            return eligible;
        }

        boolean enabledOn(LocalDateTime start, LocalDateTime end) {
            return enabledAt(start) && history.stream().noneMatch(change ->
                    !change.enabled() && !change.at().isBefore(start) && change.at().isBefore(end));
        }
    }
    private record Reward(Member member, int layer, long version, DirectReferralPolicy.Rule rule, LocalDateTime releaseAt) {}
    private record PendingReward(long id, int layer, long version, Amounts earning, String forfeiture) {}
    private record DueReward(long id, DeviceDay device, int layer, long beneficiary, Amounts amount) {}
    private record Amounts(BigDecimal usdt, BigDecimal uvt) {
        static final Amounts ZERO = new Amounts(BigDecimal.ZERO, BigDecimal.ZERO);

        boolean positive() {
            return usdt.signum() > 0 || uvt.signum() > 0;
        }

    }
    static Map<String, Object> emptySummary() {
        return summary(0, 0, Amounts.ZERO, Amounts.ZERO);
    }

    private static Map<String, Object> summary(int credited, int skipped, Amounts earnings, Amounts referrals) {
        return Map.of("creditedDays", credited, "skippedDays", skipped,
                "usdt", RobotAccountService.decimal(earnings.usdt()), "uvt", RobotAccountService.decimal(earnings.uvt()),
                "referralUsdt", RobotAccountService.decimal(referrals.usdt()), "referralUvt", RobotAccountService.decimal(referrals.uvt()));
    }
}
