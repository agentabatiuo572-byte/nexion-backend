package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.DirectReferralPolicyService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotTeamInsightsService {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final Set<String> PERIODS = Set.of("today", "week", "month", "all");
    private static final List<String> KINDS = List.of("unilevel", "binary", "peer", "cultivation", "leadership", "genesis",
            "direct_purchase", "direct_device_earning", "promotion", "other", "vrank_salary");

    private static final String PURCHASES = """
            SELECT CONCAT('RPU-',u.read_id) id,IF(u.direct_policy_version IS NULL,'unilevel','direct_purchase') kind,
                   CASE u.status
                       WHEN 'REFUNDED' THEN IF(COALESCE(cu.remaining,0)>0 OR COALESCE(cv.remaining,0)>0,'recovery_pending','reversed')
                       WHEN 'PAID' THEN 'unlocked'
                       WHEN 'NO_AWARD' THEN 'rejected'
                       ELSE 'cooling'
                   END status,
                   u.layer_no layer_no,b.id contributor,b.nickname source_name,o.order_no source_ref,
                   o.order_no order_no,o.amount_usdt order_amount,o.purchase_day event_day,
                   COALESCE(u.direct_source_occurred_at,p.paid_at,(SELECT MIN(g.created_at) FROM nx_robot_operation g
                      WHERE o.source='GRANT' AND g.user_id=o.user_id AND g.action='DEVICES_GRANT'
                        AND JSON_UNQUOTE(JSON_EXTRACT(g.after_value,'$.orderNo'))=o.order_no)) snapshot_at,
                   COALESCE(u.direct_source_occurred_at,p.paid_at) display_at,u.unlock_at unlock_at,u.usdt usdt,u.uvt uvt,
                   NULL device_id,u.direct_policy_version policy_version,u.direct_nex_usdt_price price_usdt,
                   u.direct_basis_usdt basis_usdt,
                   COALESCE(GREATEST(wu.created_at,wv.created_at),wu.created_at,wv.created_at) released_at,NULL salary_month,NULL salary_rank,
                   COALESCE(cu.remaining,0) recovery_usdt,COALESCE(cv.remaining,0) recovery_uvt,
                   u.direct_price_locked_at price_locked_at,wu.created_at credited_usdt_at,wv.created_at credited_uvt_at
            FROM requested r JOIN nx_robot_sale_upline u ON u.beneficiary_id=r.user_id
            JOIN nx_robot_order o ON o.order_no=u.order_no JOIN nx_robot_account b ON b.id=o.user_id
            LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
            LEFT JOIN nx_robot_clawback_item cu ON cu.user_id=u.beneficiary_id AND cu.asset='USDT'
                AND cu.reference_no=CONCAT(u.order_no,':L',u.layer_no)
            LEFT JOIN nx_robot_clawback_item cv ON cv.user_id=u.beneficiary_id AND cv.asset='UVT'
                AND cv.reference_no=CONCAT(u.order_no,':L',u.layer_no)
            LEFT JOIN nx_robot_wallet_entry wu ON u.direct_policy_version IS NOT NULL AND wu.user_id=u.beneficiary_id
                AND wu.bill_no=CONCAT(u.order_no,':L',u.layer_no,':USDT') AND wu.category='commission'
            LEFT JOIN nx_robot_wallet_entry wv ON u.direct_policy_version IS NOT NULL AND wv.user_id=u.beneficiary_id
                AND wv.bill_no=CONCAT(u.order_no,':L',u.layer_no,':UVT') AND wv.category='commission'
            WHERE u.layer_no<=7 AND (u.usdt>0 OR u.uvt>0)
            """;
    private static final String DEVICE_REWARDS = """
            SELECT CONCAT('RDE-',e.id) id,'direct_device_earning' kind,
                    CASE WHEN e.released_at IS NOT NULL THEN 'unlocked' WHEN %s IS NOT NULL THEN 'rejected' ELSE 'cooling' END status,
                   e.layer_no,d.user_id contributor,b.nickname source_name,
                   CONCAT('RE:',e.device_id,':',e.business_day) source_ref,NULL order_no,NULL order_amount,
                   e.business_day event_day,w.created_at snapshot_at,NULL display_at,e.release_at unlock_at,e.usdt,e.uvt,
                   e.device_id,e.policy_version,e.price_usdt,f.usdt+f.uvt*e.price_usdt basis_usdt,e.released_at,
                   NULL salary_month,NULL salary_rank,0 recovery_usdt,0 recovery_uvt,NULL price_locked_at,NULL,NULL
            FROM requested r JOIN nx_robot_earning_referral e ON e.beneficiary_id=r.user_id
            JOIN nx_robot_device_earning f ON f.device_id=e.device_id AND f.business_day=e.business_day
            JOIN nx_robot_device d ON d.id=e.device_id JOIN nx_robot_account b ON b.id=d.user_id
            LEFT JOIN nx_robot_wallet_entry w ON w.user_id=d.user_id AND w.category='earnings'
                AND w.bill_no=CONCAT('RE:',e.device_id,':',e.business_day,IF(f.usdt>0,':USDT',':UVT'))
            WHERE e.usdt>0 OR e.uvt>0 OR (e.released_at IS NULL AND %s IS NOT NULL)
             """.formatted(RobotAccountService.deviceRewardReasonSql("d.user_id"),
            RobotAccountService.deviceRewardReasonSql("d.user_id"));
    private static final String POOLS = """
            SELECT CONCAT('RPOOL-',a.read_id),LOWER(a.kind),
                   CASE WHEN a.credited THEN 'unlocked' WHEN %s THEN 'rejected' ELSE 'cooling' END,NULL,NULL,'System',
                   CAST(a.end_day AS CHAR),NULL,NULL,p.settled_on,IF(a.kind='BINARY',p.settled_at,a.unlock_at),
                   IF(a.kind='LEADERSHIP',a.unlock_at,NULL),a.unlock_at,a.payout_usdt,0,
                   NULL,NULL,NULL,NULL,NULL,NULL,NULL,0,0,NULL,NULL,NULL
            FROM requested r JOIN nx_robot_pool_award a ON a.user_id=r.user_id
            JOIN nx_robot_pool_period p ON p.kind=a.kind AND p.end_day=a.end_day
            WHERE a.payout_usdt>0
            """.formatted(RobotAccountService.forfeitedRewardSql("a.user_id", "a.unlock_at"));
    private static final String SALARIES = """
            SELECT CONCAT('RSAL-',s.read_id),'vrank_salary','unlocked',NULL,NULL,'System',s.claim_no,NULL,NULL,
                   DATE(%s),s.claimed_at,s.claimed_at,s.claimed_at,s.amount_usdt,0,
                   NULL,NULL,NULL,NULL,s.claimed_at,s.month_start,s.rank_code,0,0,NULL,NULL,NULL
            FROM requested r JOIN nx_robot_salary_claim s ON s.user_id=r.user_id WHERE s.amount_usdt>0
            """.formatted(BusinessPeriodSql.businessTime(BusinessCalendar.GROWTH_TEAM, "s.claimed_at"));
    private static final String WALLET_REWARDS = """
            SELECT CONCAT('RWR-',w.id),IF(w.category='promotion','promotion','other'),
                   CASE WHEN q.status<>'REVERSED' OR q.status IS NULL THEN 'unlocked'
                        WHEN COALESCE(cu.remaining,0)>0 OR COALESCE(cv.remaining,0)>0 THEN 'recovery_pending'
                        ELSE 'reversed' END,NULL,
                   o.user_id,b.nickname,w.bill_no,o.order_no,o.amount_usdt,
                   DATE(%s),w.created_at,w.created_at,w.created_at,IF(w.asset='USDT',w.amount,0),IF(w.asset='UVT',w.amount,0),
                   NULL,NULL,NULL,NULL,w.created_at,NULL,NULL,COALESCE(cu.remaining,0),COALESCE(cv.remaining,0),NULL,NULL,NULL
            FROM requested r JOIN nx_robot_wallet_entry w ON w.user_id=r.user_id
            LEFT JOIN nx_robot_promotion_quote q ON w.category='promotion' AND q.order_no=SUBSTRING_INDEX(w.bill_no,':',1)
            LEFT JOIN nx_robot_order o ON o.order_no=q.order_no LEFT JOIN nx_robot_account b ON b.id=o.user_id
            LEFT JOIN nx_robot_clawback_item cu ON w.asset='USDT' AND cu.user_id=w.user_id AND cu.asset=w.asset
                AND cu.reference_no=SUBSTRING_INDEX(w.bill_no,':',3)
            LEFT JOIN nx_robot_clawback_item cv ON w.asset='UVT' AND cv.user_id=w.user_id AND cv.asset=w.asset
                AND cv.reference_no=SUBSTRING_INDEX(w.bill_no,':',3)
            WHERE w.amount>0 AND (w.category='promotion' OR (w.category='rank' AND w.bill_no LIKE 'R-F1:%%'))
            """.formatted(BusinessPeriodSql.businessTime(BusinessCalendar.GROWTH_TEAM, "w.created_at"));
    private static final String ALL_REWARDS = String.join(" UNION ALL ", PURCHASES, DEVICE_REWARDS, POOLS, SALARIES, WALLET_REWARDS);
    private static final String AS_OF = """
            FROM events e WHERE ((e.kind<>'binary' AND e.snapshot_at<=?)
                OR ((e.kind='binary' OR e.snapshot_at IS NULL) AND e.event_day<=?))
            """;
    private static final String COMMISSION_MEMBERS = AS_OF + """
             AND (e.kind<>'binary' OR e.snapshot_at<=? OR (e.snapshot_at IS NULL AND e.event_day<?))
            """;
    private static final String WITHIN_PERIOD = """
             AND (? IS NULL OR e.event_day BETWEEN ? AND ?)
            """;
    private static final String PAGE = """
             ORDER BY COALESCE(e.display_at,%s) DESC,e.id DESC LIMIT ? OFFSET ?
            """.formatted(BusinessPeriodSql.storageStart(BusinessCalendar.GROWTH_TEAM, "e.event_day"));

    private final JdbcTemplate db;
    private final Clock clock;
    private final DirectReferralPolicyService policies;

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> commissions(long userId, long page, long size, String rawSnapshot) {
        validatePage(page, size, 1_000_000, "TEAM_COMMISSIONS_PAGE_INVALID");
        ReadTime time = memberTime(rawSnapshot, 60, true);
        String events = events(ALL_REWARDS);
        requireSnapshotTime(events, userId, time, null, false);
        long totalRows = db.queryForObject(events + "SELECT COUNT(*) " + COMMISSION_MEMBERS, Long.class,
                userId, time.boundary(), time.day(), time.boundary(), time.day());
        List<Map<String, Object>> rows = db.query(events + "SELECT e.* " + COMMISSION_MEMBERS + PAGE,
                (rs, i) -> reward(rs).view(), userId, time.boundary(), time.day(), time.boundary(), time.day(),
                size, offset(page, size));
        var kinds = new LinkedHashMap<String, Map<String, Object>>();
        KINDS.forEach(kind -> kinds.put(kind, Map.of("usdt", ZERO, "nex", ZERO, "count", 0L)));
        var aggregate = new LinkedHashMap<String, Object>();
        db.query(events + """
                SELECT e.kind,COUNT(*) count,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') THEN e.usdt END),0) total_usdt,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') THEN e.uvt END),0) total_uvt,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') AND e.layer_no=1 THEN e.usdt END),0) direct_usdt,
                       COUNT(DISTINCT CASE WHEN e.status IN ('cooling','unlocked') THEN e.contributor END) contributors,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') AND e.event_day BETWEEN ? AND ? THEN e.usdt END),0) month_usdt,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') AND e.event_day BETWEEN ? AND ? THEN e.uvt END),0) month_uvt,
                       COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') AND e.event_day=? THEN e.usdt END),0) today_usdt,
                       COALESCE(SUM(CASE WHEN e.status='unlocked' THEN e.usdt END),0) unlocked_usdt,
                       COALESCE(SUM(CASE WHEN e.status='unlocked' THEN e.uvt END),0) unlocked_uvt,
                       COALESCE(SUM(CASE WHEN e.status='cooling' THEN e.usdt END),0) cooling_usdt,
                       MIN(CASE WHEN e.status='cooling' THEN e.unlock_at END) next_unlock
                """ + AS_OF + " GROUP BY e.kind WITH ROLLUP", rs -> {
                    String kind = rs.getString("kind");
                    if (kind != null) {
                        kinds.put(kind, Map.of("usdt", rs.getBigDecimal("total_usdt"),
                                "nex", rs.getBigDecimal("total_uvt"), "count", rs.getLong("count")));
                    } else {
                        aggregate.put("totalUSDT", rs.getBigDecimal("total_usdt"));
                        aggregate.put("totalNEX", rs.getBigDecimal("total_uvt"));
                        aggregate.put("directUSDT", rs.getBigDecimal("direct_usdt"));
                        aggregate.put("extendedUSDT", rs.getBigDecimal("total_usdt").subtract(rs.getBigDecimal("direct_usdt")));
                        aggregate.put("contributorCount", rs.getLong("contributors"));
                        aggregate.put("eventCount", rs.getLong("count"));
                        aggregate.put("monthUSDT", rs.getBigDecimal("month_usdt"));
                        aggregate.put("monthNEX", rs.getBigDecimal("month_uvt"));
                        aggregate.put("todayUSDT", rs.getBigDecimal("today_usdt"));
                        aggregate.put("unlockedUSDT", rs.getBigDecimal("unlocked_usdt"));
                        aggregate.put("unlockedNEX", rs.getBigDecimal("unlocked_uvt"));
                        aggregate.put("coolingUSDT", rs.getBigDecimal("cooling_usdt"));
                        aggregate.put("nextUnlockAt", epoch(rs.getObject("next_unlock", LocalDateTime.class)));
                    }
                }, userId, time.day().withDayOfMonth(1), time.day(), time.day().withDayOfMonth(1), time.day(),
                time.day(), time.boundary(), time.day());
        for (String key : List.of("totalUSDT", "totalNEX", "directUSDT", "extendedUSDT", "contributorCount", "eventCount",
                "monthUSDT", "monthNEX", "todayUSDT", "unlockedUSDT", "unlockedNEX", "coolingUSDT")) {
            aggregate.putIfAbsent(key, ZERO);
        }
        aggregate.putIfAbsent("nextUnlockAt", null);
        aggregate.put("byKind", kinds);
        var response = page(time, page, size, totalRows, rows);
        response.put("aggregate", aggregate);
        return ApiResult.ok(response);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> unilevel(long userId, String requestedPeriod, long page, long size,
                                                   String rawSnapshot, String requestedFilter, int version) {
        String filter = normalized(requestedFilter, "all");
        String period = normalized(requestedPeriod, "week");
        if (version != 1 && version != 2) return ApiResult.fail(422, "TEAM_SCHEMA_VERSION_UNSUPPORTED");
        if (!Set.of("all", "direct", "extended").contains(filter)) return ApiResult.fail(422, "TEAM_UNILEVEL_FILTER_INVALID");
        if (!PERIODS.contains(period)) return ApiResult.fail(422, "TEAM_UNILEVEL_PERIOD_INVALID");
        validatePage(page, size, 1_000_000, "TEAM_UNILEVEL_PAGE_INVALID");
        ReadTime time = memberTime(rawSnapshot, 60, false);
        boolean sevenLayer = policies.sevenLayerActive(LocalDateTime.now(clock));
        if (version == 1 && (sevenLayer || !"all".equals(filter))) return ApiResult.fail(422, "TEAM_SCHEMA_VERSION_UNSUPPORTED");
        LocalDate first = time.firstDay(period);
        String source = events(PURCHASES);
        requireSnapshotTime(source, userId, time, first, false);
        var summaries = db.query(source + "SELECT e.layer_no=1 is_direct," + SUMMARY + AS_OF + WITHIN_PERIOD + " GROUP BY is_direct",
                (rs, i) -> Map.entry(rs.getBoolean("is_direct"), totals(rs)), userId, time.boundary(), time.day(), first, first, time.day());
        Totals direct = Totals.EMPTY;
        Totals extended = Totals.EMPTY;
        for (var entry : summaries) {
            if (entry.getKey()) direct = entry.getValue();
            else extended = entry.getValue();
        }
        String condition = switch (filter) {
            case "direct" -> " AND e.layer_no=1";
            case "extended" -> " AND e.layer_no>1";
            default -> "";
        };
        Totals summary = switch (filter) {
            case "direct" -> direct;
            case "extended" -> extended;
            default -> direct.plus(extended);
        };
        var rows = db.query(source + "SELECT e.* " + AS_OF + WITHIN_PERIOD + condition + PAGE,
                (rs, i) -> reward(rs).unilevel(), userId, time.boundary(), time.day(), first, first, time.day(),
                size, offset(page, size));
        var response = page(time, page, size, summary.count(), rows);
        response.put("period", period);
        response.put("split", Map.of("direct", direct.view(version == 2), "extended", extended.view(version == 2)));
        if (version == 2) {
            response.put("schemaVersion", 2);
            response.put("settlementMode", sevenLayer ? "SEVEN_V2" : "DIRECT_ONLY_V1");
            response.put("filter", filter);
            response.put("summary", summary.view(true));
        }
        return ApiResult.ok(response);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> directReferral(long userId, String period, long page, long size,
                                                         String rawSnapshot, String filter, boolean v2) {
        if (!PERIODS.contains(period) || (v2 && !Set.of("all", "purchase", "device_earning", "direct_device_earning").contains(filter))) {
            throw new BizException(422, "DIRECT_REFERRAL_QUERY_INVALID");
        }
        validatePage(page, size, Integer.MAX_VALUE, "DIRECT_REFERRAL_QUERY_INVALID");
        ReadTime time = memberTime(rawSnapshot, 5, false);
        LocalDate first = time.firstDay(period);
        String verifiedPurchases = PURCHASES + " AND u.direct_policy_version IS NOT NULL";
        String dataset = !v2 ? DEVICE_REWARDS : switch (filter) {
            case "purchase" -> verifiedPurchases;
            case "all" -> verifiedPurchases + " UNION ALL " + DEVICE_REWARDS;
            default -> DEVICE_REWARDS;
        };
        String source = events(dataset);
        requireSnapshotTime(source, userId, time, first, true);
        String scope = AS_OF + WITHIN_PERIOD + " AND e.policy_version>0";
        var byKind = db.query(source + "SELECT e.kind," + SUMMARY + scope + " GROUP BY e.kind",
                (rs, i) -> Map.entry(rs.getString("kind"), totals(rs)),
                userId, time.boundary(), time.day(), first, first, time.day());
        Totals purchase = Totals.EMPTY;
        Totals devices = Totals.EMPTY;
        for (var entry : byKind) {
            if ("direct_purchase".equals(entry.getKey())) purchase = entry.getValue();
            else devices = entry.getValue();
        }
        Totals summary = purchase.plus(devices);
        var rows = db.query(source + "SELECT e.* " + scope + PAGE, (rs, i) -> reward(rs).directReferral(),
                userId, time.boundary(), time.day(), first, first, time.day(), size, offset(page, size));
        var response = page(time, page, size, summary.count(), rows);
        response.put("period", period);
        response.put("split", Map.of("purchase", purchase.view(false), "deviceEarning", devices.view(false)));
        if (v2) {
            response.put("schemaVersion", 2);
            response.put("kind", filter);
            response.put("summary", summary.view(true));
        }
        return ApiResult.ok(response);
    }

    private static final String SUMMARY = """
            COUNT(*) count,
            COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') THEN e.usdt END),0) usdt,
            COALESCE(SUM(CASE WHEN e.status IN ('cooling','unlocked') THEN e.uvt END),0) uvt,
            COALESCE(SUM(CASE WHEN e.status='unlocked' THEN e.usdt END),0) credited_usdt,
            COALESCE(SUM(CASE WHEN e.status='unlocked' THEN e.uvt END),0) credited_uvt,
            COALESCE(SUM(CASE WHEN e.status='cooling' THEN e.usdt END),0) pending_usdt,
            COALESCE(SUM(CASE WHEN e.status='cooling' THEN e.uvt END),0) pending_uvt
            """;

    private void requireSnapshotTime(String source, long userId, ReadTime time, LocalDate first, boolean verifiedPolicyOnly) {
        if (!time.continuation()) return;
        String scope = """
                FROM events e WHERE e.kind<>'binary' AND e.snapshot_at IS NULL
                """ + WITHIN_PERIOD;
        if (verifiedPolicyOnly) scope += " AND e.policy_version>0";
        boolean missing = Boolean.TRUE.equals(db.queryForObject(source + "SELECT EXISTS(SELECT 1 " + scope + ")",
                Boolean.class, userId, first, first, time.day()));
        if (missing) throw new BizException(409, "TEAM_REWARD_SNAPSHOT_STALE");
    }

    private static String events(String select) {
        return """
                WITH requested AS (SELECT ? user_id), events
                (id,kind,status,layer_no,contributor,source_name,source_ref,order_no,order_amount,event_day,snapshot_at,
                 display_at,unlock_at,usdt,uvt,device_id,policy_version,price_usdt,basis_usdt,released_at,salary_month,salary_rank,
                 recovery_usdt,recovery_uvt,price_locked_at,credited_usdt_at,credited_uvt_at) AS (
                """ + select + ") ";
    }

    private Map<String, Object> page(ReadTime time, long page, long size, Number count, List<Map<String, Object>> rows) {
        return new LinkedHashMap<>(Map.of("source", "server", "sourceEnvironment", "PRODUCTION", "runId", "",
                "serverCanonical", true, "generatedAt", clock.instant().toString(), "snapshotAt", time.snapshot().toString(),
                "page", page, "pageSize", size, "totalRows", count, "events", rows));
    }

    private ReadTime readTime(String raw, long futureToleranceSeconds) {
        Instant now = clock.instant();
        try {
            boolean continuation = raw != null && !raw.isBlank();
            Instant snapshot = continuation ? Instant.parse(raw.trim()) : now;
            if (!snapshot.isAfter(now.plusSeconds(futureToleranceSeconds))) {
                return new ReadTime(snapshot, VietnamBusinessPeriod.dateAt(snapshot),
                        LocalDateTime.ofInstant(snapshot, StorageTime.ZONE), continuation);
            }
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new BizException(422, "TEAM_SNAPSHOT_INVALID");
        }
        throw new BizException(422, "TEAM_SNAPSHOT_INVALID");
    }

    private ReadTime memberTime(String snapshot, long futureToleranceSeconds, boolean includesF3) {
        if (snapshot == null || snapshot.isBlank()) {
            // Take the purchase topology lock first, as settlement does before its F3 lock.
            db.queryForObject("SELECT id FROM nx_robot_control WHERE id=1 FOR SHARE", Long.class);
            if (includesF3) db.queryForObject("SELECT id FROM nx_robot_control WHERE id=3 FOR SHARE", Long.class);
        }
        return readTime(snapshot, futureToleranceSeconds);
    }

    private static String normalized(String value, String fallback) {
        return value == null ? fallback : value.trim().toLowerCase(Locale.ROOT);
    }

    private static void validatePage(long page, long size, long pageCap, String error) {
        if (page < 1 || page > pageCap || size < 1 || size > 100) throw new BizException(422, error);
    }

    private static long offset(long page, long size) { return (page - 1) * size; }

    private static Long epoch(LocalDateTime time) {
        return time == null ? null : time.atZone(StorageTime.ZONE).toInstant().toEpochMilli();
    }

    private static Totals totals(ResultSet rs) throws SQLException {
        return new Totals(rs.getLong("count"), rs.getBigDecimal("usdt"), rs.getBigDecimal("uvt"),
                rs.getBigDecimal("credited_usdt"), rs.getBigDecimal("credited_uvt"),
                rs.getBigDecimal("pending_usdt"), rs.getBigDecimal("pending_uvt"));
    }

    private static Reward reward(ResultSet rs) throws SQLException {
        LocalDateTime displayed = rs.getObject("display_at", LocalDateTime.class);
        LocalDate day = rs.getObject("event_day", LocalDate.class);
        return new Reward(rs.getString("id"), rs.getString("kind"), rs.getString("status"), rs.getObject("layer_no", Integer.class),
                rs.getString("source_name"), rs.getString("source_ref"), rs.getString("order_no"), rs.getBigDecimal("order_amount"),
                day, displayed == null ? VietnamBusinessPeriod.storageBoundary(day) : displayed,
                rs.getObject("unlock_at", LocalDateTime.class), rs.getBigDecimal("usdt"), rs.getBigDecimal("uvt"),
                rs.getString("device_id"), rs.getObject("policy_version", Long.class), rs.getBigDecimal("price_usdt"),
                rs.getBigDecimal("basis_usdt"), rs.getObject("released_at", LocalDateTime.class),
                rs.getObject("salary_month", LocalDate.class), rs.getString("salary_rank"),
                rs.getBigDecimal("recovery_usdt"), rs.getBigDecimal("recovery_uvt"),
                rs.getObject("price_locked_at", LocalDateTime.class),
                rs.getObject("credited_usdt_at", LocalDateTime.class), rs.getObject("credited_uvt_at", LocalDateTime.class));
    }

    private record ReadTime(Instant snapshot, LocalDate day, LocalDateTime boundary, boolean continuation) {
        LocalDate firstDay(String period) {
            return switch (period) {
                case "today" -> day;
                case "week" -> day.with(DayOfWeek.MONDAY);
                case "month" -> day.withDayOfMonth(1);
                default -> null;
            };
        }
    }

    private record Totals(long count, BigDecimal usdt, BigDecimal uvt, BigDecimal creditedUsdt, BigDecimal creditedUvt,
                          BigDecimal pendingUsdt, BigDecimal pendingUvt) {
        private static final Totals EMPTY = new Totals(0, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO);

        Totals plus(Totals other) {
            return new Totals(count + other.count, usdt.add(other.usdt), uvt.add(other.uvt),
                    creditedUsdt.add(other.creditedUsdt), creditedUvt.add(other.creditedUvt),
                    pendingUsdt.add(other.pendingUsdt), pendingUvt.add(other.pendingUvt));
        }

        Map<String, Object> view(boolean withStatus) {
            var result = new LinkedHashMap<String, Object>(Map.of("count", count, "amountUSDT", usdt, "amountNEX", uvt));
            if (withStatus) {
                result.putAll(Map.of("creditedUSDT", creditedUsdt, "creditedNEX", creditedUvt,
                        "pendingUSDT", pendingUsdt, "pendingNEX", pendingUvt));
            }
            return result;
        }
    }

    private record Reward(String id, String kind, String status, Integer layer, String name, String sourceRef,
                          String order, BigDecimal orderAmount, LocalDate eventDay, LocalDateTime displayed, LocalDateTime unlock,
                          BigDecimal usdt, BigDecimal uvt, String device, Long policy, BigDecimal price,
                          BigDecimal basis, LocalDateTime released, LocalDate salaryMonth, String salaryRank,
                          BigDecimal recoveryUsdt, BigDecimal recoveryUvt, LocalDateTime priceLockedAt,
                          LocalDateTime creditedUsdtAt, LocalDateTime creditedUvtAt) {
        Map<String, Object> view() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id);
            result.put("kind", kind);
            result.put("status", status);
            result.put("sourceUserName", name == null || name.isBlank() ? "System" : name);
            result.put("sourceRef", sourceRef);
            result.put("layer", layer);
            result.put("orderId", order);
            result.put("orderAmountUSD", orderAmount);
            result.put("amountUSDT", usdt);
            result.put("amountNEX", uvt);
            result.put("ts", epoch(displayed));
            result.put("unlockAt", epoch(unlock));
            result.put("settlementState", "CANONICAL");
            result.put("withdrawable", "unlocked".equals(status));
            result.put("sourceDeviceId", device);
            result.put("recoveryPendingUSDT", recoveryUsdt);
            result.put("recoveryPendingNEX", recoveryUvt);
            if (salaryMonth != null) {
                result.put("salaryMonth", YearMonth.from(salaryMonth).toString());
                result.put("salaryRank", salaryRank);
            }
            return result;
        }

        Map<String, Object> unilevel() {
            var result = view();
            result.put("source", "network");
            result.put("cycle", VietnamBusinessPeriod.weekKey(VietnamBusinessPeriod.storageBoundary(eventDay)));
            result.put("currency", usdt.signum() > 0 ? "USDT" : "NEX");
            if ("direct_purchase".equals(kind)) {
                result.put("policyVersion", policy);
                result.put("nexUsdtPrice", price);
            }
            if ("recovery_pending".equals(status)) {
                if (usdt.signum() > 0) result.put("statusUSDT", recoveryUsdt.signum() > 0 ? "recovery_pending" : "reversed");
                if (uvt.signum() > 0) result.put("statusNEX", recoveryUvt.signum() > 0 ? "recovery_pending" : "reversed");
            }
            result.put("withdrawable", false);
            return result;
        }

        Map<String, Object> directReferral() {
            var result = view();
            if ("rejected".equals(status)) {
                result.put("amountUSDT", ZERO);
                result.put("amountNEX", ZERO);
            }
            result.put("settlementNo", id);
            result.put("policyVersion", policy);
            result.put("nexUsdtPrice", price);
            result.put("basisUsdt", basis);
            if (priceLockedAt != null) result.put("priceLockedAt", priceLockedAt);
            result.put("creditedAt", released);
            boolean purchase = "direct_purchase".equals(kind);
            result.put("creditedUSDTAt", purchase ? creditedUsdtAt : usdt.signum() > 0 ? released : null);
            result.put("creditedNEXAt", purchase ? creditedUvtAt : uvt.signum() > 0 ? released : null);
            boolean reversedPurchase = purchase
                    && ("reversed".equals(status) || "recovery_pending".equals(status));
            result.put("reversalRecorded", reversedPurchase);
            result.put("cancelledUSDT", reversedPurchase ? usdt : ZERO);
            result.put("cancelledNEX", reversedPurchase ? uvt : ZERO);
            return result;
        }
    }
}
