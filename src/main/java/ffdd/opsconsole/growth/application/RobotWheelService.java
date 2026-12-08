package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.mapper.AppGrowthWheelMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import ffdd.opsconsole.user.application.RobotVoucherService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled", "phase2-second-enabled"}, havingValue = "true")
public class RobotWheelService {
    private final AppGrowthWheelMapper publications;
    private final AppGrowthWheelService rules;
    private final RobotAccountService accounts;
    private final RobotVoucherService vouchers;
    private final RobotAppCommandStore commands;
    private final JdbcTemplate db;
    private final Clock clock;

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> state(long user, String eventCode) {
        String code = AppGrowthEngagementService.reference(eventCode, "EVENT_CODE_REQUIRED");
        var event = publications.findOpenWheelEvent(code);
        boolean ended = event == null;
        if (ended) event = publications.findEndedWheelEvent(code);
        if (event == null) return ApiResult.fail(409, "WHEEL_EVENT_NOT_OPEN");
        var date = day();
        boolean free = !ended && free(user, event, date);
        int tickets = ended ? 0 : db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_spin_ticket WHERE user_id=? AND used_at IS NULL
                """, Integer.class, user);
        var tiers = ended ? List.<AppGrowthWheelMapper.WheelTier>of() : publications.listActiveTiers();
        var segments = IntStream.range(0, tiers.size()).mapToObj(i -> rules.publicSegment(tiers.get(i), i)).toList();
        var history = db.query("""
                SELECT spin_no,spin_date,source_type,tier_name,reward_type,reward_amount,reward_name,downgrade_reason,stamped_at
                FROM nx_robot_wheel_spin WHERE user_id=? AND event_code=?
                ORDER BY stamped_at DESC,spin_no DESC LIMIT 20
                """, (r, i) -> map("spinId", r.getString(1), "spinDate", r.getString(2), "sourceType", r.getString(3),
                "tierId", r.getString(4), "rewardType", r.getString(5), "rewardAmount", r.getBigDecimal(6),
                "rewardName", r.getString(7), "downgraded", !"NONE".equals(r.getString(8)), "downgradeReason", r.getString(8),
                "awardedAt", r.getObject(9, LocalDateTime.class).atZone(StorageTime.ZONE).toInstant().toString()), user, code);
        return ApiResult.ok(map("eventCode", code, "ended", ended, "eventId", event.eventId().toString(),
                "serverDate", date.toString(), "nextResetAtUtc", date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString(),
                "freeAvailable", free, "bonusTickets", tickets, "availableSpins", (free ? 1 : 0) + tickets,
                "segments", segments, "history", history, "source", "ROBOT_LEDGER", "sourceEnvironment", "PRODUCTION"));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> spin(long user, String eventCode, String rawKey) {
        String code = AppGrowthEngagementService.reference(eventCode, "EVENT_CODE_REQUIRED");
        if (rawKey == null || rawKey.isBlank()) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockActiveAccount(user);
        var date = day();
        String fingerprint = code + "|" + date;
        var replay = commands.replay(user, "WHEEL_SPIN", key, fingerprint, Map.class);
        if (replay != null) return (ApiResult) replay;
        var result = execute(user, code, date);
        commands.record(user, "WHEEL_SPIN", key, fingerprint, result);
        return result;
    }

    private ApiResult<Map<String, Object>> execute(long user, String code, LocalDate date) {
        if (!"H4_WHEEL_PAYOUT".equals(publications.lockWheelPayoutMutex())) throw new BizException(409, "WHEEL_PAYOUT_MUTEX_UNAVAILABLE");
        var event = publications.lockOpenWheelEvent(code);
        if (event == null) return ApiResult.fail(409, "WHEEL_EVENT_NOT_OPEN");
        boolean free = free(user, event, date);
        String ticket = free ? null : db.query("""
                SELECT ticket_id FROM nx_robot_spin_ticket
                WHERE user_id=? AND used_at IS NULL ORDER BY created_at,ticket_id LIMIT 1 FOR UPDATE
                """, (r, i) -> r.getString(1), user).stream().findFirst().orElse(null);
        if (!free && ticket == null) return ApiResult.fail(409, "WHEEL_DAILY_LIMIT_REACHED");
        String source = free ? "DAILY" : "BONUS";
        String spin = "SPIN-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        AppGrowthWheelService.Outcome outcome;
        try {
            outcome = rules.selectOutcome(date);
            var awarded = outcome.awarded();
            switch (awarded.rewardKind()) {
                case "uvt" -> accounts.credit(user, BigDecimal.ZERO, awarded.rewardAmount(), "WHEEL_REWARD", spin);
                case "usdt" -> accounts.credit(user, awarded.rewardAmount(), BigDecimal.ZERO, "WHEEL_REWARD", spin);
                case "coupon" -> vouchers.grantActivityReward(user, awarded.voucherId(), "WHEEL_SPIN", spin);
                default -> throw new BizException(409, "WHEEL_REWARD_KIND_UNSUPPORTED");
            }
        } catch (BizException ex) {
            if (ex.getCode() < 400 || ex.getCode() >= 500) throw ex;
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        }
        var tier = outcome.awarded();
        String kind = tier.rewardKind().toUpperCase(Locale.ROOT);
        String rewardName = tier.rewardName() == null || tier.rewardName().isBlank() ? tier.tierName() : tier.rewardName();
        db.update("""
                INSERT INTO nx_robot_wheel_spin(spin_no,user_id,event_id,event_code,spin_date,source_type,source_ref,
                  initial_tier_id,initial_tier_name,tier_id,tier_name,reward_type,reward_name,reward_amount,downgrade_reason)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, spin, user, event.eventId(), code, date, source, free ? date.toString() : ticket,
                outcome.initial().tierId(), outcome.initial().tierName(), tier.tierId(), tier.tierName(),
                kind, rewardName, tier.rewardAmount(), outcome.reason());
        if (ticket != null && db.update("""
                UPDATE nx_robot_spin_ticket SET used_at=NOW(6) WHERE ticket_id=? AND user_id=? AND used_at IS NULL
                """, ticket, user) != 1) throw new BizException(409, "WHEEL_SPIN_TICKET_CONFLICT");
        return ApiResult.ok(map("spinId", spin, "eventId", code, "spinDate", date.toString(),
                "sourceType", source, "tierId", tier.tierName(), "rewardType", kind, "rewardAmount", tier.rewardAmount(),
                "rewardName", rewardName, "downgraded", !"NONE".equals(outcome.reason()), "downgradeReason", outcome.reason(),
                "source", "server", "sourceEnvironment", "PRODUCTION"));
    }

    private boolean free(long user, AppGrowthWheelMapper.WheelEvent event, LocalDate at) {
        return "evt-spring-spin".equals(event.eventCode()) && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_wheel_spin
                  WHERE user_id=? AND event_id=? AND source_type='DAILY' AND spin_date=?)
                """, Boolean.class, user, event.eventId(), at));
    }

    private LocalDate day() { return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
