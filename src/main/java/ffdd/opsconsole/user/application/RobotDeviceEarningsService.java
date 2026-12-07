package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.DirectReferralPolicyService;
import ffdd.opsconsole.team.domain.DirectReferralPolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final String ENABLED_AT_RELEASE = RobotAccountService.enabledAtSql("e.beneficiary_id", "e.release_at");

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
        settle(owner, null, today.minusDays(MAX_BACKFILL_DAYS), today, true, new Progress());
    }

    void settleBeforeRateChange(long owner, long deviceId, LocalDate today) {
        settle(owner, deviceId, today.minusDays(MAX_BACKFILL_DAYS), today, true, new Progress());
    }

    BackfillOutcome backfill(long owner, int days, LocalDate today) {
        var progress = new Progress();
        try {
            settle(owner, null, today.minusDays(days), today.minusDays(1), false, progress);
            return new BackfillOutcome(progress.summary(), null);
        } catch (BizException rejection) {
            if (rejection.getCode() < 400 || rejection.getCode() >= 500) throw rejection;
            return new BackfillOutcome(progress.summary(), rejection);
        }
    }

    private void settle(long owner, Long deviceId, LocalDate from, LocalDate through, boolean automatic,
                        Progress progress) {
        var missing = loadMissing(owner, deviceId, from, through, automatic);
        if (missing.isEmpty()) {
            if (!automatic && !Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, owner))) {
                throw new BizException(404, "ROBOT_NOT_FOUND");
            }
            progress.skip(from, through);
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
                progress.add(day.day(), creditDay(scope, new DeviceDay(device.id(), day.day()), rewards, price));
            }
            progress.finish(day.day());
        }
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

    private Credit creditDay(AccountScope scope, DeviceDay device, List<Reward> rewards, BigDecimal price) {
        return transaction.execute(status -> {
            accounts.lockTopology();
            accounts.lockAccount(scope.owner().id());
            requireSameAccounts(scope);
            var amounts = db.query("""
                    SELECT d.daily_usdt,d.daily_uvt FROM nx_robot_device d
                    JOIN nx_robot_order o ON o.order_no=d.order_no
                    WHERE d.id=? AND d.user_id=? AND %s AND NOT EXISTS(
                        SELECT 1 FROM nx_robot_device_earning e WHERE e.device_id=d.id AND e.business_day=?
                    )
                    """.formatted(ACTIVE_DEVICE), (rs, i) -> new Amounts(rs.getBigDecimal(1), rs.getBigDecimal(2)),
                    device.id(), scope.owner().id(), device.day());
            if (amounts.isEmpty()) return null;
            Amounts earning = amounts.get(0);
            db.update("INSERT INTO nx_robot_device_earning(device_id,business_day,usdt,uvt) VALUES (?,?,?,?)",
                    device.id(), device.day(), earning.usdt(), earning.uvt());
            if (earning.positive()) {
                accounts.credit(scope.owner().id(), earning.usdt(), earning.uvt(), "earnings",
                        "RE:" + device.id() + ":" + device.day());
            }
            Amounts referral = Amounts.ZERO;
            var now = LocalDateTime.now(clock);
            if (earning.positive()) {
                for (var reward : rewards) referral = referral.plus(insertReward(device, earning, reward, price, now));
            }
            return new Credit(earning, referral);
        });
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

    private Amounts insertReward(DeviceDay device, Amounts earning, Reward reward, BigDecimal price, LocalDateTime now) {
        if (price == null) {
            // A zero price is a pending calculation. It reserves the unique source and original policy/upline.
            writeReward(device, reward, ZERO, Amounts.ZERO, null);
            return Amounts.ZERO;
        }
        var amount = calculate(reward.rule(), earning, price);
        if (!amount.positive()) return Amounts.ZERO;
        boolean due = !reward.releaseAt().isAfter(now);
        boolean forfeited = due && !reward.member().enabledAt(reward.releaseAt());
        boolean release = due && !forfeited && reward.member().enabled();
        writeReward(device, reward, price, amount, release ? now : null);
        if (release) creditReward(reward.member().id(), device, reward.layer(), amount);
        return forfeited ? Amounts.ZERO : amount;
    }

    private void writeReward(DeviceDay device, Reward reward, BigDecimal price, Amounts amount, LocalDateTime released) {
        db.update("""
                INSERT INTO nx_robot_earning_referral
                   (device_id,business_day,layer_no,beneficiary_id,policy_version,price_usdt,usdt,uvt,release_at,released_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, device.id(), device.day(), reward.layer(), reward.member().id(), reward.version(),
                price, amount.usdt(), amount.uvt(), reward.releaseAt(), released);
    }

    void releaseDueReferrals() {
        try {
            pricePendingReferrals();
        } catch (RuntimeException failure) {
            log.warn("Robot referral pricing scan remains pending", failure);
        }
        var due = db.query("""
                SELECT e.id,e.device_id,e.business_day,e.layer_no,e.beneficiary_id,e.usdt,e.uvt
                FROM nx_robot_earning_referral e JOIN nx_robot_account r ON r.id=e.beneficiary_id AND r.enabled=1
                WHERE e.released_at IS NULL AND e.release_at<=? AND %s AND %s
                ORDER BY e.release_at,e.id LIMIT 500
                """.formatted(READY_REWARD, ENABLED_AT_RELEASE),
                (rs, row) -> new DueReward(rs.getLong(1), deviceDay(rs), rs.getInt(4), rs.getLong(5),
                        new Amounts(rs.getBigDecimal(6), rs.getBigDecimal(7))), LocalDateTime.now(clock));
        for (var reward : due) {
            try {
                transaction.executeWithoutResult(status -> {
                    accounts.lockTopology();
                    if (db.update("""
                            UPDATE nx_robot_earning_referral e JOIN nx_robot_account r ON r.id=e.beneficiary_id
                            SET e.released_at=? WHERE e.id=? AND e.released_at IS NULL AND r.enabled=1 AND %s
                            """.formatted(ENABLED_AT_RELEASE), LocalDateTime.now(clock), reward.id()) == 1) {
                        creditReward(reward.beneficiary(), reward.device(), reward.layer(), reward.amount());
                    }
                });
            } catch (RuntimeException failure) {
                log.warn("Robot referral release remains pending id={}", reward.id(), failure);
            }
        }
    }

    private void pricePendingReferrals() {
        BigDecimal price = policies.price();
        if (price == null) return;
        var pending = db.query("""
                SELECT e.id,e.layer_no,e.policy_version,d.usdt,d.uvt
                FROM nx_robot_earning_referral e JOIN nx_robot_device_earning d
                  ON d.device_id=e.device_id AND d.business_day=e.business_day
                WHERE e.released_at IS NULL AND e.price_usdt=0
                ORDER BY e.release_at,e.id LIMIT 500
                """, (rs, row) -> new PendingReward(rs.getLong(1), rs.getInt(2), rs.getLong(3),
                new Amounts(rs.getBigDecimal(4), rs.getBigDecimal(5))));
        Map<Long, DirectReferralPolicy> originalPolicies = new HashMap<>();
        for (var reward : pending) {
            try {
                var policy = originalPolicies.computeIfAbsent(reward.version(), policies::policyByVersion);
                if (policy.policyVersion() != reward.version()) throw new BizException(503, "DIRECT_REFERRAL_POLICY_INVALID");
                var rule = reward.layer() == 1 ? policy.deviceEarning() : secondLayer(policy.deviceEarning());
                var amount = calculate(rule, reward.earning(), price);
                transaction.executeWithoutResult(status -> db.update("""
                        UPDATE nx_robot_earning_referral SET price_usdt=?,usdt=?,uvt=?
                        WHERE id=? AND price_usdt=0 AND released_at IS NULL
                        """, price, amount.usdt(), amount.uvt(), reward.id()));
            } catch (RuntimeException failure) {
                log.warn("Robot referral calculation remains pending id={}", reward.id(), failure);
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
    private record PendingReward(long id, int layer, long version, Amounts earning) {}
    private record DueReward(long id, DeviceDay device, int layer, long beneficiary, Amounts amount) {}
    private record Amounts(BigDecimal usdt, BigDecimal uvt) {
        static final Amounts ZERO = new Amounts(BigDecimal.ZERO, BigDecimal.ZERO);

        boolean positive() {
            return usdt.signum() > 0 || uvt.signum() > 0;
        }

        Amounts plus(Amounts other) {
            return new Amounts(usdt.add(other.usdt()), uvt.add(other.uvt()));
        }
    }
    private record Credit(Amounts earning, Amounts referral) {}

    private static class Progress {
        private final Set<LocalDate> days = new HashSet<>();
        private int skipped;
        private Amounts earnings = Amounts.ZERO;
        private Amounts referrals = Amounts.ZERO;

        void add(LocalDate day, Credit credit) {
            if (credit == null) return;
            days.add(day);
            earnings = earnings.plus(credit.earning());
            referrals = referrals.plus(credit.referral());
        }

        void finish(LocalDate day) {
            if (!days.contains(day)) skipped++;
        }

        void skip(LocalDate from, LocalDate through) {
            skipped = (int) ChronoUnit.DAYS.between(from, through) + 1;
        }

        Map<String, Object> summary() {
            return Map.of("creditedDays", days.size(), "skippedDays", skipped,
                    "usdt", RobotAccountService.decimal(earnings.usdt()), "uvt", RobotAccountService.decimal(earnings.uvt()),
                    "referralUsdt", RobotAccountService.decimal(referrals.usdt()), "referralUvt", RobotAccountService.decimal(referrals.uvt()));
        }
    }
}
