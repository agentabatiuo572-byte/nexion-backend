package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.VRankSalaryService.ClaimRequest;
import ffdd.opsconsole.team.application.VRankSalaryService.MonthView;
import ffdd.opsconsole.team.application.VRankSalaryService.Receipt;
import ffdd.opsconsole.team.application.VRankSalaryService.Salary;
import ffdd.opsconsole.team.application.VRankSalaryService.Upcoming;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotSalaryService {
    private static final BusinessCalendar.Track CALENDAR = BusinessCalendar.growthTeam();
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;

    @Transactional(readOnly = true)
    public Salary salary(long userId) {
        LocalDate today = CALENDAR.dateAt(clock.instant());
        YearMonth month = YearMonth.from(today);
        List<MonthView> months = new ArrayList<>();
        if (today.getDayOfMonth() == 1) addMonth(months, userId, month.minusMonths(1));
        var upcoming = addMonth(months, userId, month);
        return new Salary(today, months, upcoming, upcoming == null ? null : upcoming.claimableFrom());
    }

    @Transactional
    public ApiResult<Receipt> claim(long userId, String key, ClaimRequest request) {
        accounts.lockActiveAccount(userId);
        if (key == null || !key.matches("[A-Za-z0-9][A-Za-z0-9._:-]{7,95}")) throw new BizException(422, "SALARY_IDEMPOTENCY_KEY_INVALID");
        if (request == null || request.month() == null || !request.month().matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")
                || request.amountUsdt() == null || !request.amountUsdt().matches("[0-9]{1,12}(\\.[0-9]{1,6})?")) {
            throw new BizException(422, "VRANK_SALARY_REQUEST_REQUIRED");
        }
        var month = YearMonth.parse(request.month());
        var replay = receipt(userId, key);
        if ("SUCCEEDED".equals(replay.status())) {
            if (!replay.month().equals(request.month())
                    || new BigDecimal(replay.amountUsdt()).compareTo(new BigDecimal(request.amountUsdt())) != 0) {
                throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
            }
            return ApiResult.ok(replay);
        }
        var views = new ArrayList<MonthView>();
        addMonth(views, userId, month);
        if (views.isEmpty() || !"CLAIMABLE".equals(views.get(0).status())) {
            throw new BizException(409, "SALARY_NOT_CLAIMABLE");
        }
        var view = views.get(0);
        var amount = new BigDecimal(view.amountUsdt());
        if (amount.compareTo(new BigDecimal(request.amountUsdt())) != 0) throw new BizException(409, "SALARY_AMOUNT_CHANGED");
        String claim = "RS-" + UUID.randomUUID();
        db.update("""
                INSERT INTO nx_robot_salary_claim(user_id,month_start,rank_code,amount_usdt,request_key,claim_no,claimable_from,claimed_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, userId, month.atDay(1), view.rankCode(), amount, key, claim,
                LocalDateTime.ofInstant(view.claimableFrom(), clock.getZone()), LocalDateTime.now(clock));
        accounts.credit(userId, amount, BigDecimal.ZERO, "rank", claim);
        return ApiResult.ok(new Receipt("SUCCEEDED", month.toString(), view.rankCode(), view.amountUsdt(), claim, null, 0));
    }

    public Receipt receipt(long userId, String key) {
        var rows = db.query("""
                SELECT month_start,rank_code,amount_usdt,claim_no FROM nx_robot_salary_claim WHERE user_id=? AND request_key=?
                """, (rs, i) -> new Receipt("SUCCEEDED", YearMonth.from(rs.getObject(1, LocalDate.class)).toString(),
                rs.getString(2), RobotAccountService.decimal(rs.getBigDecimal(3)), rs.getString(4), null, 0), userId, key);
        return rows.isEmpty() ? new Receipt("NOT_FOUND", null, null, null, null, null, 0) : rows.get(0);
    }

    private Upcoming addMonth(List<MonthView> views, long userId, YearMonth month) {
        LocalDate today = CALENDAR.dateAt(clock.instant());
        Instant now = clock.instant();
        if (today.isBefore(month.atDay(1)) || !today.isBefore(month.plusMonths(1).atDay(2))) return null;
        LocalDateTime start = CALENDAR.storageStart(month);
        LocalDateTime end = CALENDAR.storageStart(month.plusMonths(1));
        Instant standardExpiry = instant(end);
        var paid = db.query("""
                SELECT rank_code,amount_usdt,claim_no,claimable_from,claimed_at FROM nx_robot_salary_claim
                WHERE user_id=? AND month_start=?
                """, (rs, i) -> new MonthView(month, rs.getString(1), RobotAccountService.decimal(rs.getBigDecimal(2)),
                "CLAIMED", instant(rs.getObject(4, LocalDateTime.class)), standardExpiry, rs.getString(3),
                instant(rs.getObject(5, LocalDateTime.class))), userId, month.atDay(1));
        if (!paid.isEmpty()) {
            var entry = paid.get(0);
            if (entry.claimedAt().isBefore(standardExpiry) ? now.isBefore(standardExpiry) : today.equals(month.plusMonths(1).atDay(1))) views.add(entry);
            return null;
        }
        var history = db.query("""
                SELECT r.rank_code,r.changed_at FROM nx_robot_rank_change r WHERE r.user_id=? AND r.changed_at>=? AND r.changed_at<?
                UNION ALL
                SELECT held.rank_code,CAST(? AS DATETIME(6)) FROM (
                    SELECT rank_code FROM nx_robot_rank_change WHERE user_id=? AND changed_at<? ORDER BY changed_at DESC,id DESC LIMIT 1
                ) held
                """, (rs, i) -> new RankAt(rs.getString(1), rs.getObject(2, LocalDateTime.class)), userId, start, end, start, userId, start);
        List<Entitlement> candidates = history.stream().filter(row -> row.rank().matches("V[2-8]") && !instant(row.at()).isAfter(now))
                .map(row -> {
                    var rate = db.query("""
                            SELECT amount_usdt FROM nx_v_rank_salary_rate WHERE rank_code=? AND effective_at<=?
                            ORDER BY effective_at DESC LIMIT 1
                            """, (rs, i) -> rs.getBigDecimal(1), row.rank(), row.at());
                    var opens = row.at().equals(start) ? start : CALENDAR.storageStart(CALENDAR.dateAtStorage(row.at()).plusDays(1));
                    return new Entitlement(row.rank(), rate.isEmpty() ? BigDecimal.ZERO : rate.get(0), instant(opens));
                }).filter(item -> item.amount().signum() > 0).toList();
        Instant expiry = candidates.stream().anyMatch(item -> !item.opens().isBefore(standardExpiry))
                ? instant(CALENDAR.storageStart(month.plusMonths(1).atDay(2))) : standardExpiry;
        if (!now.isBefore(expiry)) return null;
        var comparator = Comparator.comparing(Entitlement::rank).thenComparing(Entitlement::opens, Comparator.reverseOrder());
        var claimable = candidates.stream().filter(item -> !item.opens().isAfter(now)).max(comparator).orElse(null);
        var next = candidates.stream().filter(item -> item.opens().isAfter(now)
                && (claimable == null || item.rank().compareTo(claimable.rank()) > 0)).max(comparator).orElse(null);
        var display = claimable != null ? claimable : next;
        if (display != null) views.add(new MonthView(month, display.rank(), RobotAccountService.decimal(display.amount()),
                claimable == null ? "PENDING" : "CLAIMABLE", display.opens(), expiry, null, null));
        return next == null ? null : new Upcoming(month, next.rank(), RobotAccountService.decimal(next.amount()), next.opens());
    }

    private Instant instant(LocalDateTime value) {
        return value.atZone(clock.getZone()).toInstant();
    }

    private record RankAt(String rank, LocalDateTime at) {}
    private record Entitlement(String rank, BigDecimal amount, Instant opens) {}
}
