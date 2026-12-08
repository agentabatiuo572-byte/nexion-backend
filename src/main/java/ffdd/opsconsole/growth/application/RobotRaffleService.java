package ffdd.opsconsole.growth.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import ffdd.opsconsole.user.application.RobotDeviceService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static ffdd.opsconsole.growth.application.H4EventRuleService.date;
import static ffdd.opsconsole.growth.application.H4EventRuleService.text;
import static ffdd.opsconsole.growth.application.H4EventRuleService.values;

@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled", "phase2-second-enabled"}, havingValue = "true")
public class RobotRaffleService {
    private static final String VALID_TICKET = """
            EXISTS (SELECT 1 FROM nx_robot_order o WHERE o.order_no=t.order_no AND o.user_id=t.user_id
                    AND o.status='PAID' AND o.source='PURCHASE' AND o.amount_usdt>0)
            """;
    private static final String WITHDRAWALS = """
            SELECT DISTINCT r.draw_id FROM nx_robot_raffle_run r JOIN nx_genesis_raffle_draw d ON d.draw_id=r.draw_id
            WHERE r.status='OPEN' AND (d.status='DRAFT' OR d.opened_at IS NULL OR d.opened_at<>r.opened_at)
            """;
    private static final String RUN = "SELECT id,draw_id,opened_at,publication_revision,draw_at,publication,status FROM nx_robot_raffle_run";
    private final GenesisRaffleService publicDraws;
    private final RobotAccountService accounts;
    private final RobotDeviceService devices;
    private final RobotAppCommandStore commands;
    private final Clock clock;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final PlatformTransactionManager transactions;
    private final SecureRandom random = new SecureRandom();

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> state(long user, String locale) {
        var withdrawals = db.queryForList(WITHDRAWALS, String.class);
        if (!withdrawals.isEmpty()) {
            accounts.lockTopology();
            withdrawals.forEach(id -> {
                var publication = publication(id, true);
                withdrawSuperseded(id, date(publication.get("opened_at")), text(publication.get("status")));
            });
        }
        var draws = db.queryForList(GenesisRaffleService.DRAW_WITH_TRANSLATIONS + "WHERE d.status<>'DRAFT' ORDER BY d.draw_at DESC LIMIT 20")
                .stream().map(publication -> view(user, publication, locale)).toList();
        return ApiResult.ok(values("availableTickets", available(user), "draws", draws));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @SuppressWarnings({"unchecked","rawtypes"})
    public ApiResult<Map<String, Object>> enter(long user, String drawId, long count, String rawKey) {
        if (count < 1 || count > 1_000_000) throw new BizException(422, "RAFFLE_TICKETS_INVALID");
        String id = AppGrowthEngagementService.reference(drawId, "RAFFLE_NOT_OPEN");
        if (rawKey == null || rawKey.isBlank()) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockTopology();
        accounts.lockActiveAccount(user);
        String fingerprint = Long.toString(count);
        String scope = "RAFFLE_ENTER:" + id;
        var replay = commands.replay(user, scope, key, fingerprint, Map.class);
        if (replay != null) return (ApiResult) replay;
        var publication = publication(id, true);
        if (publication.isEmpty()) return ApiResult.fail(409, "RAFFLE_NOT_OPEN");
        LocalDateTime opened = date(publication.get("opened_at"));
        String status = text(publication.get("status"));
        withdrawSuperseded(id, opened, status);
        if (opened == null || "DRAFT".equals(status)) return ApiResult.fail(409, "RAFFLE_NOT_OPEN");
        var run = findRun(id, opened);
        if (run == null && "OPEN".equals(status) && now().isBefore(date(publication.get("draw_at")))) {
            run = open(publication, opened);
        }
        if (run == null || "WITHDRAWN".equals(run.status())) return ApiResult.fail(409, "RAFFLE_NOT_OPEN");
        if (!"OPEN".equals(status) || !"OPEN".equals(run.status()) || now().isBefore(date(publication.get("starts_at")))
                || !now().isBefore(run.drawAt())) return ApiResult.fail(409, "RAFFLE_NOT_OPEN");
        var tickets = db.query("""
                SELECT t.id,t.quantity-t.spent available FROM nx_robot_raffle_ticket t
                WHERE t.user_id=? AND t.quantity>t.spent AND
                """ + VALID_TICKET + " ORDER BY t.id FOR UPDATE", (r, i) -> new Ticket(r.getLong(1), r.getLong(2)), user);
        long total = tickets.stream().mapToLong(Ticket::available).sum();
        if (total < count) {
            ApiResult<Map<String, Object>> refused = ApiResult.fail(409, "RAFFLE_TICKETS_INSUFFICIENT");
            commands.record(user, scope, key, fingerprint, refused);
            return refused;
        }
        long remaining = count;
        for (var ticket : tickets) {
            long consume = Math.min(remaining, ticket.available());
            db.update("UPDATE nx_robot_raffle_ticket SET spent=spent+? WHERE id=?", consume, ticket.id());
            db.update("""
                    INSERT INTO nx_robot_raffle_entry(run_id,ticket_id,user_id,quantity) VALUES(?,?,?,?)
                    ON DUPLICATE KEY UPDATE quantity=quantity+VALUES(quantity)
                    """, run.id(), ticket.id(), user, consume);
            remaining -= consume;
            if (remaining == 0) break;
        }
        var response = ApiResult.ok(values("drawId", id, "enteredTickets", count, "availableTickets", total - count));
        commands.record(user, scope, key, fingerprint, response);
        return response;
    }

    /** Called in the qualifying promotional purchase transaction. */
    void grant(long user, String source, String order, long quantity) {
        db.update("""
                INSERT IGNORE INTO nx_robot_raffle_ticket(user_id,source_ref,order_no,quantity) VALUES(?,?,?,?)
                """, user, source, order, quantity);
    }

    @Scheduled(fixedDelayString = "${nexion.robot.raffle-delay-ms:60000}", scheduler = "robotEarningsTaskScheduler")
    public void settle() {
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        for (String id : db.queryForList("""
                SELECT DISTINCT draw_id FROM nx_robot_raffle_run WHERE status='OPEN' AND draw_at<=?
                UNION
                """ + WITHDRAWALS, String.class, now())) {
            try {
                transaction.executeWithoutResult(tx -> {
                    accounts.lockTopology();
                    var publication = publication(id, true);
                    if (publication.isEmpty()) return;
                    var opened = date(publication.get("opened_at"));
                    withdrawSuperseded(id, opened, text(publication.get("status")));
                    var run = opened == null ? null : findRun(id, opened);
                    if (run != null && "OPEN".equals(run.status()) && !now().isBefore(run.drawAt())) draw(run);
                });
            } catch (RuntimeException ex) {
                log.warn("Robot raffle draw remains open drawId={}", id, ex);
            }
        }
        var pending = db.query("""
                SELECT run_id,prize_id,award_index,user_id,receipt FROM nx_robot_raffle_result
                WHERE status='PENDING' ORDER BY run_id,prize_id,award_index
                """, (r, i) -> new Payout(r.getLong(1), r.getString(2), r.getInt(3), r.getLong(4), r.getString(5)));
        for (Payout item : pending) {
            try {
                transaction.executeWithoutResult(tx -> pay(item));
            } catch (BizException ex) {
                log.debug("Robot raffle result pending run={} prize={} reason={}", item.run(), item.prize(), ex.getMessage());
            } catch (RuntimeException ex) {
                log.warn("Robot raffle result pending run={} prize={}", item.run(), item.prize(), ex);
            }
        }
    }

    private Run open(Map<String, Object> publication, LocalDateTime opened) {
        String id = text(publication.get("draw_id"));
        var snapshot = new java.util.LinkedHashMap<>(publication);
        for (String dateField : List.of("starts_at", "draw_at", "opened_at")) snapshot.put(dateField, date(publication.get(dateField)).toString());
        db.update("""
                INSERT INTO nx_robot_raffle_run(draw_id,opened_at,publication_revision,draw_at,publication)
                VALUES(?,?,?,?,?)
                """, id, opened, publication.get("revision"), date(publication.get("draw_at")), encode(snapshot));
        return findRun(id, opened);
    }

    private void withdrawSuperseded(String id, LocalDateTime opened, String status) {
        for (long run : db.queryForList("""
                SELECT id FROM nx_robot_raffle_run WHERE draw_id=? AND status='OPEN'
                  AND (?='DRAFT' OR ? IS NULL OR opened_at<>?) FOR UPDATE
                """, Long.class, id, status, opened, opened)) {
            db.update("""
                    UPDATE nx_robot_raffle_ticket t JOIN nx_robot_raffle_entry e ON e.ticket_id=t.id
                    SET t.spent=t.spent-e.quantity WHERE e.run_id=? AND t.spent>=e.quantity AND
                    """ + VALID_TICKET, run);
            db.update("UPDATE nx_robot_raffle_run SET status='WITHDRAWN' WHERE id=? AND status='OPEN'", run);
        }
    }

    private Map<String, Object> view(long user, Map<String, Object> publication, String locale) {
        var opened = date(publication.get("opened_at"));
        var run = opened == null ? null : findRun(text(publication.get("draw_id")), opened);
        if (run == null) return publicDraws.drawView(publication, true, locale, 0, 0, List.of());
        var row = decode(run.publication());
        row.put("status", run.status());
        row.put("revision", run.revision());
        long count = db.queryForObject("SELECT COALESCE(SUM(quantity),0) FROM nx_robot_raffle_entry WHERE run_id=?", Long.class, run.id());
        long mine = db.queryForObject("SELECT COALESCE(SUM(quantity),0) FROM nx_robot_raffle_entry WHERE run_id=? AND user_id=?",
                Long.class, run.id(), user);
        var results = db.query("""
                SELECT prize_id,receipt,status FROM nx_robot_raffle_result
                WHERE run_id=? AND user_id=? ORDER BY award_index,prize_id
                """, (r, i) -> {
                    var receipt = decode(r.getString(2));
                    receipt.put("prizeId", r.getString(1));
                    receipt.put("status", r.getString(3));
                    return receipt;
                }, run.id(), user);
        return publicDraws.drawView(row, true, locale, mine, count, results);
    }

    private void draw(Run run) {
        var entries = db.query("""
                SELECT e.ticket_id,e.user_id,e.quantity FROM nx_robot_raffle_entry e
                JOIN nx_robot_raffle_ticket t ON t.id=e.ticket_id AND t.user_id=e.user_id
                JOIN nx_robot_account a ON a.id=e.user_id AND a.enabled=1
                WHERE e.run_id=? AND
                """ + VALID_TICKET + " ORDER BY e.ticket_id", (r, i) -> new Entry(r.getLong(1), r.getLong(2), r.getLong(3)), run.id());
        long[] weights = entries.stream().mapToLong(Entry::quantity).toArray();
        long available = Arrays.stream(weights).sum();
        int winners = 0;
        for (var prize : publicDraws.prizes(decode(run.publication()))) {
            for (int index = 0; index < prize.quantity() && available > 0; index++) {
                int winner = GenesisRaffleService.choose(weights, random.nextLong(available));
                weights[winner]--;
                available--;
                Entry entry = entries.get(winner);
                String ref = run.drawId() + ":" + run.opened() + ":" + prize.id() + ":" + index;
                String receipt = "GR:" + UUID.nameUUIDFromBytes(ref.getBytes(StandardCharsets.UTF_8));
                db.update("""
                        INSERT INTO nx_robot_raffle_result(run_id,prize_id,award_index,user_id,ticket_id,receipt)
                        VALUES(?,?,?,?,?,?)
                        """, run.id(), prize.id(), index, entry.user(), entry.ticket(),
                        encode(values("rewardType", prize.rewardType(), "amount", prize.amount(),
                                "productNo", prize.productNo(), "quantity", 1, "receiptId", receipt)));
                winners++;
            }
        }
        db.update("UPDATE nx_robot_raffle_run SET status=? WHERE id=?", winners == 0 ? "DRAWN" : "PROCESSING", run.id());
    }

    private void pay(Payout item) {
        accounts.lockTopology();
        accounts.lockActiveAccount(item.user());
        var locked = db.query("""
                SELECT status FROM nx_robot_raffle_result WHERE run_id=? AND prize_id=? AND award_index=? FOR UPDATE
                """, (r, i) -> r.getString(1), item.run(), item.prize(), item.index());
        if (locked.isEmpty() || !"PENDING".equals(locked.get(0))) return;
        publicDraws.covered(false);
        var receipt = decode(item.receipt());
        String reference = text(receipt.get("receiptId"));
        switch (text(receipt.get("rewardType"))) {
            case "DEVICE" -> {
                var delivered = devices.grantEventGift(item.user(), reference, text(receipt.get("productNo")), 1);
                receipt.put("instances", delivered.get("instances"));
                receipt.put("orderNo", delivered.get("orderNo"));
            }
            case "USDT" -> accounts.credit(item.user(), H4EventRuleService.number(receipt.get("amount")),
                    BigDecimal.ZERO, "EVENT_REWARD", reference);
            case "UVT" -> accounts.credit(item.user(), BigDecimal.ZERO, H4EventRuleService.number(receipt.get("amount")),
                    "EVENT_REWARD", reference);
            default -> throw new BizException(409, "RAFFLE_PRIZE_TYPE_INVALID");
        }
        db.update("""
                UPDATE nx_robot_raffle_result SET status='PAID',receipt=? WHERE run_id=? AND prize_id=? AND award_index=?
                """, encode(receipt), item.run(), item.prize(), item.index());
        db.update("""
                UPDATE nx_robot_raffle_run r SET r.status='DRAWN' WHERE r.id=? AND r.status='PROCESSING'
                  AND NOT EXISTS(SELECT 1 FROM nx_robot_raffle_result p WHERE p.run_id=r.id AND p.status='PENDING')
                """, item.run());
    }

    private long available(long user) {
        return db.queryForObject("SELECT COALESCE(SUM(t.quantity-t.spent),0) FROM nx_robot_raffle_ticket t WHERE t.user_id=? AND "
                + VALID_TICKET, Long.class, user);
    }

    private Map<String, Object> publication(String id, boolean lock) {
        var rows = db.queryForList(GenesisRaffleService.DRAW_WITH_TRANSLATIONS + "WHERE d.draw_id=?" + (lock ? " FOR UPDATE" : ""), id);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private Run findRun(String draw, LocalDateTime opened) {
        return db.query(RUN + " WHERE draw_id=? AND opened_at=?", (r, i) -> new Run(r.getLong(1), r.getString(2),
                r.getObject(3, LocalDateTime.class), r.getLong(4), r.getObject(5, LocalDateTime.class), r.getString(6), r.getString(7)),
                draw, opened).stream().findFirst().orElse(null);
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Robot raffle record cannot be saved", ex);
        }
    }

    private Map<String, Object> decode(String raw) {
        try {
            return json.readValue(raw, new TypeReference<>() {});
        } catch (JsonProcessingException ex) {
            throw new BizException(503, "RAFFLE_RECEIPT_INVALID");
        }
    }

    private record Ticket(long id, long available) {}
    private record Entry(long ticket, long user, long quantity) {}
    private record Run(long id, String drawId, LocalDateTime opened, long revision, LocalDateTime drawAt, String publication, String status) {}
    private record Payout(long run, String prize, int index, long user, String receipt) {}
}
