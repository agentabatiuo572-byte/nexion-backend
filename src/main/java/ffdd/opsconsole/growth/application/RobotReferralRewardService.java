package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.domain.AppReferralRewardView;
import ffdd.opsconsole.growth.domain.AppReferralRewardView.RewardLedgerItem;
import ffdd.opsconsole.growth.domain.WelcomeGiftStatus;
import ffdd.opsconsole.growth.domain.WelcomeGiftStatus.Status;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotReferralRewardService {
    private static final String FACT = """
            SELECT r.invited_id,r.leg,r.settlement_no,r.beneficiary_id,r.initial_config_version,r.initial_enabled,
                   r.initial_automatic,r.initial_delay_hours,r.usdt,r.uvt,r.status,r.settled_at,
                   a.actual_created_at,a.freeze_welcome_until_paid
            FROM nx_robot_referral_reward r JOIN nx_robot_account a ON a.id=r.invited_id
            """;
    private static final String ENVIRONMENT = "PRODUCTION";
    private static final List<String> SOURCES = List.of("nx_robot_account", "nx_robot_referral_reward",
            "nx_robot_wallet", "nx_robot_wallet_entry");
    private final JdbcTemplate db;
    private final Clock clock;
    private final OpsReferralRewardService policy;
    private final RobotAccountService accounts;
    private final RobotQuestService quests;
    private final ApplicationEventPublisher events;
    private final PlatformTransactionManager transactions;

    @Value("${nexion.robot.phase2-second-enabled:false}")
    private boolean secondBatch;

    /** Uses the policy, inviter attribution and actual registration time captured in C7's transaction. */
    public void captureRegistration(long invited, LocalDateTime registered) {
        var snapshot = policy.robotRegistrationPolicy(registered);
        if (snapshot == null) return;
        if (snapshot.newcomerUsdt().signum() > 0 || snapshot.newcomerUvt().signum() > 0) {
            insert(invited, registered, "NEWCOMER", snapshot.newcomerDelay(), snapshot.newcomerUsdt(), snapshot.newcomerUvt(), snapshot);
        }
        insert(invited, registered, "INVITER", snapshot.inviterDelay(), BigDecimal.ZERO, snapshot.inviterUvt(), snapshot);
        if (secondBatch && (snapshot.newcomerDelay() == 0 || snapshot.inviterDelay() == 0)) events.publishEvent(new Registered(invited));
    }

    private void insert(long invited, LocalDateTime registered, String leg, int delay, BigDecimal usdt, BigDecimal uvt,
            OpsReferralRewardService.RobotRegistrationPolicy snapshot) {
        db.update("""
                INSERT INTO nx_robot_referral_reward(invited_id,leg,settlement_no,policy_effective_at,initial_config_version,
                  initial_enabled,initial_automatic,initial_delay_hours,evaluated_config_version,due_at,usdt,uvt,status)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'WAITING')
                """, invited, leg, "REF-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24).toUpperCase(Locale.ROOT),
                snapshot.effectiveAt(), snapshot.version(), snapshot.enabled(), snapshot.automatic(), delay,
                snapshot.version(), registered.plusHours(delay), usdt, uvt);
    }

    @TransactionalEventListener
    public void afterRegistration(Registered registration) {
        settle(registration.invited());
    }

    @Scheduled(fixedDelayString = "${nexion.robot.h8-settlement-delay-ms:60000}", scheduler = "robotEarningsTaskScheduler")
    public void settleDue() {
        if (!secondBatch) return;
        long currentVersion = policy.robotConfigVersion();
        var candidates = db.queryForList("""
                SELECT DISTINCT r.invited_id FROM nx_robot_referral_reward r
                WHERE (r.status='WAITING' AND (r.due_at<=? OR r.evaluated_config_version<>?))
                   OR (r.status='HELD' AND EXISTS (
                    SELECT 1 FROM nx_robot_account a JOIN nx_robot_order o ON o.user_id=a.id
                    JOIN nx_robot_purchase p ON p.order_no=o.order_no
                    WHERE a.id=r.invited_id AND a.enabled=1 AND o.source='PURCHASE' AND o.status='PAID'
                      AND o.amount_usdt>0 AND p.paid_at IS NOT NULL))
                ORDER BY r.invited_id
                """, Long.class, now(), currentVersion);
        candidates.forEach(this::settle);
    }

    private void settle(long invited) {
        var transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            transaction.executeWithoutResult(status -> {
                accounts.lockTopology();
                var owners = db.query("""
                        SELECT enabled,sponsor_id FROM nx_robot_account WHERE id=? FOR UPDATE
                        """, (r, i) -> new Owner(r.getBoolean(1), r.getObject(2, Long.class)), invited);
                if (owners.isEmpty()) return;
                Owner owner = owners.get(0);
                for (var leg : facts(invited, "WAITING")) settle(leg, owner);
                if (owner.active()) releasePurchased(invited);
            });
        } catch (RuntimeException failure) {
            log.warn("Robot referral reward remains pending invitedId={}", invited, failure);
        }
    }

    private void settle(Fact fact, Owner owner) {
        var at = now();
        var timing = timing(fact, at);
        if (!timing.known()) {
            skip(fact, timing, "POLICY_EVIDENCE_UNAVAILABLE");
            return;
        }
        if (timing.due().isAfter(at)) {
            db.update("""
                    UPDATE nx_robot_referral_reward SET due_at=?,evaluated_config_version=? WHERE invited_id=? AND leg=?
                    """, timing.due(), timing.version(), fact.invited(), fact.leg());
            return;
        }
        if (!timing.enabled() || !timing.automatic()) {
            skip(fact, timing, "GLOBAL_DISABLED");
            return;
        }
        Long beneficiary = fact.newcomer() ? Long.valueOf(fact.invited()) : owner.sponsor();
        if (beneficiary == null || (!fact.newcomer() && beneficiary == fact.invited())) {
            skip(fact, timing, "BENEFICIARY_UNAVAILABLE");
            return;
        }
        Boolean invitedActiveAtDue = activeAt(fact.invited(), timing.due());
        Boolean beneficiaryActiveAtDue = fact.newcomer() ? invitedActiveAtDue : activeAt(beneficiary, timing.due());
        if (invitedActiveAtDue == null || beneficiaryActiveAtDue == null) {
            skip(fact, timing, "ACCOUNT_EVIDENCE_UNAVAILABLE");
            return;
        }
        if (!invitedActiveAtDue || !beneficiaryActiveAtDue) {
            skip(fact, timing, "ACCOUNT_DISABLED");
            return;
        }
        if (!owner.active() || (!fact.newcomer() && !lockCurrentBeneficiary(beneficiary))) return;
        boolean held = fact.newcomer() && fact.freeze();
        db.update("""
                UPDATE nx_robot_referral_reward SET beneficiary_id=?,status=?,settled_at=?,credited_at=?,
                    due_at=?,evaluated_config_version=? WHERE invited_id=? AND leg=? AND status='WAITING'
                """, beneficiary, held ? "HELD" : "CREDITED", at, held ? null : at,
                timing.due(), timing.version(), fact.invited(), fact.leg());
        if (held) {
            db.update("""
                    UPDATE nx_robot_referral_reward r JOIN nx_robot_wallet w ON w.user_id=r.invited_id
                    SET r.hold_usdt_balance=w.usdt,r.hold_uvt_balance=w.uvt,r.hold_cursor_anchor=(
                        SELECT COALESCE(MAX(e.id),0) FROM nx_robot_wallet_entry e WHERE e.user_id=r.invited_id)
                    WHERE r.invited_id=? AND r.leg='NEWCOMER'
                    """, fact.invited());
            releasePurchased(fact.invited());
        } else {
            credit(fact, beneficiary);
        }
    }

    private void credit(Fact fact, long beneficiary) {
        if (fact.usdt().signum() == 0 && fact.uvt().signum() == 0) return;
        accounts.credit(beneficiary, fact.usdt(), fact.uvt(), "REFERRAL_REWARD", fact.settlementNo() + ":" + fact.leg());
        if (!fact.newcomer()) quests.referralCredited(beneficiary, fact.settlementNo());
    }

    /** The caller has already locked the buyer. Called on real positive robot payment and immediately after creating a hold. */
    public void releasePurchased(long buyer) {
        if (!secondBatch) return;
        var facts = facts(buyer, "HELD");
        if (facts.isEmpty()) return;
        String order = db.query("""
                SELECT o.order_no FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE o.user_id=? AND o.source='PURCHASE' AND o.status='PAID' AND o.amount_usdt>0 AND p.paid_at IS NOT NULL
                ORDER BY p.paid_at,o.order_no LIMIT 1
                """, (r, i) -> r.getString(1), buyer).stream().findFirst().orElse(null);
        if (order == null) return;
        for (var fact : facts) {
            if (!fact.newcomer() || fact.beneficiary() == null || fact.beneficiary() != buyer) throw ledgerConflict();
            credit(fact, buyer);
            db.update("""
                    UPDATE nx_robot_referral_reward SET status='CREDITED',credited_at=?,release_order_no=?
                    WHERE invited_id=? AND leg='NEWCOMER' AND status='HELD'
                    """, now(), order, buyer);
        }
    }

    private void skip(Fact fact, Timing timing, String reason) {
        db.update("""
                UPDATE nx_robot_referral_reward SET status='SKIPPED',due_at=?,evaluated_config_version=?,skip_reason=?
                WHERE invited_id=? AND leg=? AND status='WAITING'
                """, timing.due(), timing.version(), reason, fact.invited(), fact.leg());
        if (reason.endsWith("_EVIDENCE_UNAVAILABLE")) {
            log.warn("Robot referral policy history is incomplete invitedId={} leg={}", fact.invited(), fact.leg());
        }
    }

    private Boolean activeAt(long user, LocalDateTime at) {
        return db.query("""
                SELECT enabled FROM nx_robot_status_history WHERE user_id=? AND changed_at<=?
                ORDER BY changed_at DESC,id DESC LIMIT 1
                """, (r, i) -> r.getBoolean(1), user, at).stream().findFirst().orElse(null);
    }

    private boolean lockCurrentBeneficiary(long user) {
        return db.query("SELECT enabled FROM nx_robot_account WHERE id=? FOR UPDATE",
                (r, i) -> r.getBoolean(1), user).stream().findFirst().orElse(false);
    }

    private Timing timing(Fact fact, LocalDateTime at) {
        long current = policy.robotConfigVersion();
        long version = fact.initialVersion();
        boolean enabled = fact.initialEnabled();
        boolean automatic = fact.initialAutomatic();
        int delay = fact.initialDelay();
        var due = fact.registered().plusHours(delay);
        if (version == current) return new Timing(current, due, enabled, automatic, true);
        // Both copies can be visible while archiving. The original audit id deduplicates them.
        var changes = db.query("""
                WITH history AS (
                  SELECT id audit_id,resource_id parameter,created_at changed_at,detail_json detail
                  FROM nx_audit_log WHERE resource_type='REFERRAL_REWARD' AND is_deleted=0 AND result='SUCCESS'
                    AND action IN ('REFERRAL_REWARD_PARAM_UPDATE','REFERRAL_REWARD_AUTO_SETTLEMENT_ENABLED',
                                   'REFERRAL_REWARD_AUTO_SETTLEMENT_DISABLED')
                  UNION ALL
                  SELECT original_audit_id,JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')),original_created_at,
                         JSON_EXTRACT(cold_payload,'$.detail')
                  FROM nx_audit_log_archive
                  WHERE JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='REFERRAL_REWARD'
                    AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                    AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action')) IN ('REFERRAL_REWARD_PARAM_UPDATE',
                      'REFERRAL_REWARD_AUTO_SETTLEMENT_ENABLED','REFERRAL_REWARD_AUTO_SETTLEMENT_DISABLED')
                ), versions AS (
                  SELECT DISTINCT audit_id,parameter,changed_at,
                    CAST(JSON_UNQUOTE(JSON_EXTRACT(detail,'$.versionBefore')) AS UNSIGNED) previous_version,
                    CAST(JSON_UNQUOTE(JSON_EXTRACT(detail,'$.versionAfter')) AS UNSIGNED) next_version,
                    JSON_UNQUOTE(JSON_EXTRACT(detail,'$.before')) before_value,
                    JSON_UNQUOTE(JSON_EXTRACT(detail,'$.after')) after_value
                  FROM history
                )
                SELECT v.parameter,COALESCE(o.event_ts,v.changed_at),v.previous_version,v.next_version,
                       v.before_value,v.after_value,o.event_ts IS NOT NULL
                FROM versions v LEFT JOIN nx_event_outbox o
                  ON o.aggregate_type='REFERRAL_REWARD_PARAM' AND o.aggregate_id=v.parameter
                  AND o.event_type='H8_REFERRAL_REWARD_PARAM_CHANGED' AND o.is_server_authoritative=1 AND o.is_deleted=0
                  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.version')) AS UNSIGNED)=v.next_version
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.before'))=v.before_value
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.after'))=v.after_value
                WHERE v.next_version>? AND v.next_version<=? ORDER BY v.next_version,v.audit_id
                """, (r, i) -> new Change(r.getString(1), r.getObject(2, LocalDateTime.class), r.getLong(3),
                r.getLong(4), r.getString(5), r.getString(6), r.getBoolean(7)), version, current);
        String delayParameter = fact.newcomer() ? OpsReferralRewardService.NEWCOMER_DELAY_PARAM : OpsReferralRewardService.INVITER_DELAY_PARAM;
        for (var change : changes) {
            if (change.version() == version) continue;
            if (change.previous() != version || change.version() != version + 1 || change.at().isAfter(at)) {
                return new Timing(current, due, enabled, automatic, false);
            }
            if (due.isBefore(change.at())) return new Timing(current, due, enabled, automatic, true);
            if (!change.precise() && due.isBefore(change.at().plusSeconds(1))) {
                return new Timing(current, due, enabled, automatic, false);
            }
            if ("enabled".equals(change.parameter())) {
                if (!Boolean.toString(enabled).equals(change.before())) return new Timing(current, due, enabled, automatic, false);
                enabled = Boolean.parseBoolean(change.after());
            }
            if (OpsReferralRewardService.AUTO_SETTLE_PARAM.equals(change.parameter())) {
                if (!Boolean.toString(automatic).equals(change.before())) return new Timing(current, due, enabled, automatic, false);
                automatic = Boolean.parseBoolean(change.after());
            }
            if (delayParameter.equals(change.parameter())) {
                if (!Integer.toString(delay).equals(change.before())) return new Timing(current, due, enabled, automatic, false);
                delay = Integer.parseInt(change.after());
                due = fact.registered().plusHours(delay);
                if (due.isBefore(change.at())) {
                    if (!change.precise()) return new Timing(current, due, enabled, automatic, false);
                    due = change.at();
                }
            }
            version = change.version();
        }
        return new Timing(current, due, enabled, automatic, version == current);
    }

    @Transactional(readOnly = true)
    public ApiResult<WelcomeGiftStatus> welcomeGift(long user) {
        var account = subject(user);
        var fact = db.query(FACT + " WHERE r.invited_id=? AND r.leg='NEWCOMER'", this::fact, user)
                .stream().findFirst().orElse(null);
        if (fact == null || "SKIPPED".equals(fact.status())) {
            return ApiResult.ok(new WelcomeGiftStatus(Status.NONE, null, null, account.freeze(), null, null));
        }
        if ("WAITING".equals(fact.status())) {
            var timing = timing(fact, now());
            return ApiResult.ok(new WelcomeGiftStatus(Status.WAITING, fact.usdt(), fact.uvt(), fact.freeze(),
                    timing.known() && timing.enabled() && timing.automatic() && policy.robotTimingEnabled() ? timing.due().atZone(StorageTime.ZONE).toOffsetDateTime() : null, null));
        }
        if (fact.settledAt() == null || fact.beneficiary() == null || fact.beneficiary() != user) throw ledgerConflict();
        Status status = Status.valueOf(fact.status());
        if (status == Status.CREDITED && !credited(user, fact)) throw ledgerConflict();
        return ApiResult.ok(new WelcomeGiftStatus(status, fact.usdt(), fact.uvt(), fact.freeze(), null,
                fact.settledAt().atZone(StorageTime.ZONE).toOffsetDateTime()));
    }

    @Transactional(readOnly = true)
    public ApiResult<AppReferralRewardView> snapshot(long user, Integer requestedLimit) {
        var account = subject(user);
        int limit = Math.max(1, Math.min(requestedLimit == null ? 10 : requestedLimit, AppReferralRewardService.MAX_LIMIT));
        var config = policy.publicConfig();
        long invited = db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_account a
                WHERE a.original_sponsor_id=? AND a.actual_created_at IS NOT NULL AND a.enabled=1
                """, Long.class, user);
        long pending = db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_referral_reward r JOIN nx_robot_account a ON a.id=r.invited_id
                WHERE a.sponsor_id=? AND a.enabled=1 AND r.leg='INVITER' AND r.status='WAITING'
                """, Long.class, user);
        var paid = db.query(FACT + """
                WHERE r.beneficiary_id=? AND r.leg='INVITER' AND r.status='CREDITED'
                ORDER BY r.credited_at DESC,r.settlement_no
                """, this::fact, user);
        BigDecimal total = BigDecimal.ZERO;
        var recent = new java.util.ArrayList<RewardLedgerItem>();
        for (var reward : paid) {
            if (reward.uvt().signum() == 0) continue;
            BigDecimal balance = balanceAtReward(user, reward, "UVT", reward.uvt());
            if (balance == null || reward.settledAt() == null) throw ledgerConflict();
            total = total.add(reward.uvt());
            if (recent.size() < limit) recent.add(new RewardLedgerItem(reward.settlementNo(), reward.uvt(), "SUCCESS",
                    balance, "withdrawable", ENVIRONMENT, reward.settledAt().atZone(StorageTime.ZONE).toInstant()));
        }
        return ApiResult.ok(new AppReferralRewardView(account.code(), config.enabled(), config.inviterReward().nexAmount(),
                Math.max(invited, pending + paid.size()), pending, paid.size(), total, account.uvt(),
                recent, limit, "ledger", ENVIRONMENT, null, SOURCES, clock.instant()));
    }

    private RobotSubject subject(long user) {
        return db.query("""
                SELECT a.invite_code,a.freeze_welcome_until_paid,w.uvt FROM nx_robot_account a
                JOIN nx_robot_wallet w ON w.user_id=a.id WHERE a.id=? AND a.enabled=1
                """, (r, i) -> new RobotSubject(r.getString(1), r.getBoolean(2), r.getBigDecimal(3)), user)
                .stream().findFirst().orElseThrow(() -> new BizException(403, "USER_SUBJECT_REQUIRED"));
    }

    private boolean credited(long user, Fact fact) {
        return (fact.usdt().signum() == 0 || balanceAtReward(user, fact, "USDT", fact.usdt()) != null)
                && (fact.uvt().signum() == 0 || balanceAtReward(user, fact, "UVT", fact.uvt()) != null);
    }

    private BigDecimal balanceAtReward(long user, Fact fact, String asset, BigDecimal amount) {
        return db.query("""
                SELECT balance_after FROM nx_robot_wallet_entry
                WHERE bill_no=? AND user_id=? AND category='REFERRAL_REWARD' AND asset=? AND amount=?
                """, (r, i) -> r.getBigDecimal(1), fact.settlementNo() + ":" + fact.leg() + ":" + asset, user, asset, amount)
                .stream().findFirst().orElse(null);
    }

    private List<Fact> facts(long user, String status) {
        return db.query(FACT + " WHERE r.invited_id=? AND r.status=? ORDER BY r.leg DESC", this::fact, user, status);
    }

    private Fact fact(ResultSet r, int index) throws SQLException {
        return new Fact(r.getLong(1), r.getString(2), r.getString(3), r.getObject(4, Long.class),
                r.getLong(5), r.getBoolean(6), r.getBoolean(7), r.getInt(8), r.getBigDecimal(9), r.getBigDecimal(10),
                r.getString(11), r.getObject(12, LocalDateTime.class), r.getObject(13, LocalDateTime.class), r.getBoolean(14));
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), StorageTime.ZONE); }
    private BizException ledgerConflict() { return new BizException(503, "H8_REWARD_LEDGER_INCONSISTENT"); }

    public record Registered(long invited) {}
    private record Owner(boolean active, Long sponsor) {}
    private record Fact(long invited, String leg, String settlementNo, Long beneficiary, long initialVersion,
            boolean initialEnabled, boolean initialAutomatic, int initialDelay, BigDecimal usdt, BigDecimal uvt,
            String status, LocalDateTime settledAt, LocalDateTime registered, boolean freeze) {
        boolean newcomer() { return "NEWCOMER".equals(leg); }
    }
    private record Timing(long version, LocalDateTime due, boolean enabled, boolean automatic, boolean known) {}
    private record Change(String parameter, LocalDateTime at, long previous, long version, String before, String after, boolean precise) {}
    private record RobotSubject(String code, boolean freeze, BigDecimal uvt) {}
}
