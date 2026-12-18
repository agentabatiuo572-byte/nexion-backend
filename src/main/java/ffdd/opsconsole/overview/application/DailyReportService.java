package ffdd.opsconsole.overview.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.auth.infrastructure.AdminEntity;
import ffdd.opsconsole.auth.mapper.AdminMapper;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.overview.mapper.BusinessSummaryMapper;
import ffdd.opsconsole.overview.mapper.DailyReportMapper;
import ffdd.opsconsole.overview.mapper.DailyReportMapper.ExportRow;
import ffdd.opsconsole.overview.mapper.DailyReportMapper.RemarkRow;
import ffdd.opsconsole.platform.application.A2RuntimePolicy;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class DailyReportService {
    private static final int MAX_DAYS = 366;
    private static final String INVALID_REMARK = "DAILY_REPORT_REMARK_INVALID";
    private static final Set<String> READ_GRANTS = Set.of("finance_d1_read", "finance_d2_read");
    private final BusinessSummaryMapper summary;
    private final DailyReportMapper report;
    private final SupportOwnershipService supportOwnership;
    private final SupportBindingMapper supportBindings;
    private final AdminMapper admins;
    private final SuperAdminAuthorization superAdmin;
    private final AdminIdempotencyService idempotency;
    private final AuditLogService audit;
    private final A2RuntimePolicy reasons;
    private final Clock clock;
    private final ObjectMapper json;

    public record Operator(String name, String account) {}
    public record RemarkRequest(String startDate, String endDate, String name, String description, Long version) {}
    public record ExportRequest(String from, String to, String asOf, Integer rowCount, String reason) {}
    public enum RemarkAction { CREATE, UPDATE, DELETE }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<?> daily(String fromText, String toText) {
        requireRead();
        LocalDate from = date(fromText);
        LocalDate to = date(toText);
        if (from == null || to == null || from.isAfter(to)) return ApiResult.fail(400,"DAILY_REPORT_RANGE_INVALID");
        if (days(from,to) > MAX_DAYS) return ApiResult.fail(400,"DAILY_REPORT_RANGE_TOO_LONG");

        var state = summary.state();
        if (state.asOf() == null || !state.calendarSignature().startsWith(BusinessSummaryRollupService.REPORT_ROLLUP_PREFIX)) {
            return ApiResult.fail(503,"DAILY_REPORT_NOT_READY");
        }
        var calendar = BusinessCalendar.legacy();
        Instant now = clock.instant();
        LocalDate current = calendar.dateAt(now);
        LocalDate lastScanned = calendar.dateAtStorage(state.asOf());
        from = later(from,state.statisticsStart());
        to = earlier(to,current);
        Map<LocalDate,Map<String,BigDecimal>> daily = new LinkedHashMap<>();
        List<Map<String,Object>> dayViews = new ArrayList<>();
        List<Map<String,Object>> remarks = new ArrayList<>();
        if (from.isAfter(to)) {
            from = null;
            to = null;
        } else {
            for (var fact : report.metrics(from,to)) {
                daily.computeIfAbsent(fact.date(),ignored -> new HashMap<>()).put(fact.metric(),fact.value());
            }
            for (LocalDate day=to; !day.isBefore(from); day=day.minusDays(1)) {
                String coverage = day.isAfter(lastScanned) ? "none" : day.equals(lastScanned) ? "partial" : "full";
                var values = day.isAfter(lastScanned) ? null : metrics(daily.getOrDefault(day,Map.of()));
                dayViews.add(fields("date",day.toString(),"coverage",coverage,"metrics",values));
            }
            for (var row : report.remarksInRange(from,to)) {
                LocalDate start = later(from,row.startDate());
                LocalDate end = earlier(to,row.endDate());
                var view = remarkView(row);
                view.put("daysInRange",days(start,end));
                view.put("totalDays",days(row.startDate(),row.endDate()));
                view.put("subtotal",metrics(sum(daily,start,earlier(end,lastScanned))));
                remarks.add(view);
            }
        }
        return ApiResult.ok(fields("from",from,"to",to,"timezone",calendar.zoneAt(now).getId(),
                "statisticsStart",state.statisticsStart(),"today",current,"asOf",instant(state.asOf()),
                "days",dayViews,"total",metrics(sum(daily,from,to == null ? null : earlier(to,lastScanned))),"remarks",remarks));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<?> remarks() {
        requireRead();
        return ApiResult.ok(fields("remarks",report.remarks().stream().map(DailyReportService::remarkView).toList(),
                "statisticsStart",statisticsStart(storage(clock.instant()))));
    }

    public ApiResult<?> mutate(RemarkAction action, Long remarkId, String key, RemarkRequest request) {
        long adminId = requireRead();
        if (supportBindings.rolesSnapshot(adminId).contains("AUDITOR")) throw new BizException(403,"ADMIN_PERMISSION_DENIED");
        return command(adminId,key,new Object[]{action,remarkId,request},() -> {
            // The shared idempotency executor commits its claim independently, then runs the action READ COMMITTED.
            // A second key waits at this mutex and sees the first write when testing inclusive overlap.
            if (report.lockRemarks() == null) throw new IllegalStateException("DAILY_REPORT_REMARK_MUTEX_UNAVAILABLE");
            var before = action == RemarkAction.CREATE ? null : report.remark(remarkId);
            if (action != RemarkAction.CREATE) {
                if (before == null) return ApiResult.fail(404,"DAILY_REPORT_REMARK_NOT_FOUND");
                if (request == null || request.version() == null || request.version() < 1) return invalid("version");
                if (request.version() != before.version()) {
                    return ApiResult.fail(409,"DAILY_REPORT_REMARK_VERSION_CONFLICT",Map.of("latest",remarkView(before)));
                }
            }
            LocalDateTime now = storage(clock.instant());
            Operator actor = operator(activeAdmin(adminId));
            if (action == RemarkAction.DELETE) {
                if (report.deleteRemark(remarkId) != 1) throw new IllegalStateException("DAILY_REPORT_REMARK_DELETE_FAILED");
                audit(adminId,actor,"B6_DAILY_REPORT_REMARK_DELETED","B6_DAILY_REPORT_REMARK",remarkId.toString(),
                        fields("sourceDomain","B","before",remarkView(before),"after",null,"idempotencyKey",key.trim()));
                return ApiResult.ok(remarkView(before));
            }

            LocalDate start = request == null ? null : date(request.startDate());
            LocalDate end = request == null ? null : date(request.endDate());
            if (start == null || start.isBefore(statisticsStart(now))) return invalid("startDate");
            if (end == null || end.isBefore(start) || end.isAfter(BusinessCalendar.legacy().dateAtStorage(now).plusYears(1))
                    || days(start,end) > MAX_DAYS) return invalid("endDate");
            int visibleName = A2RuntimePolicy.visibleCodePointCount(request.name());
            if (visibleName < 1 || visibleName > 20) return invalid("name");
            if (A2RuntimePolicy.visibleCodePointCount(request.description()) > 200) return invalid("description");
            var conflict = report.conflictingRemark(start,end,remarkId == null ? 0 : remarkId);
            if (conflict != null) {
                return ApiResult.fail(409,"DAILY_REPORT_REMARK_OVERLAP",
                        Map.of("conflict",fields("id",conflict.id(),"name",conflict.name(),
                                "startDate",conflict.startDate().toString(),"endDate",conflict.endDate().toString())));
            }
            var after = new RemarkRow(before == null ? 0 : before.id(),before == null ? 1 : before.version()+1,
                    start,end,request.name().strip(),request.description() == null ? null : request.description().strip(),
                    before == null ? actor.name() : before.createdName(),before == null ? actor.account() : before.createdAccount(),
                    before == null ? now : before.createdAt(),actor.name(),actor.account(),now);
            int written = before == null ? report.insertRemark(after) : report.updateRemark(after);
            if (written != 1) throw new IllegalStateException("DAILY_REPORT_REMARK_WRITE_FAILED");
            long id = before == null ? report.insertedRemarkId() : before.id();
            var saved = remarkView(report.remark(id));
            audit(adminId,actor,before == null ? "B6_DAILY_REPORT_REMARK_CREATED" : "B6_DAILY_REPORT_REMARK_UPDATED",
                    "B6_DAILY_REPORT_REMARK",Long.toString(id),
                    fields("sourceDomain","B","before",before == null ? null : remarkView(before),
                            "after",saved,"idempotencyKey",key.trim()));
            return ApiResult.ok(saved);
        });
    }

    public ApiResult<?> export(String key, ExportRequest request) {
        long adminId = requireRead();
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!superAdmin.isSuperAdmin(auth) || auth.getAuthorities().stream()
                .noneMatch(grant -> "overview_b6_export".equals(grant.getAuthority()))) {
            throw new BizException(403,"ADMIN_PERMISSION_DENIED");
        }
        return command(adminId,key,new Object[]{"EXPORT",request},() -> {
            if (request == null) return ApiResult.fail(400,"DAILY_REPORT_EXPORT_INVALID");
            LocalDate from = date(request.from());
            LocalDate to = date(request.to());
            boolean empty = request.from() == null && request.to() == null;
            if (!empty && (from == null || to == null || from.isAfter(to) || days(from,to) > MAX_DAYS)) {
                return ApiResult.fail(400,"DAILY_REPORT_EXPORT_INVALID",Map.of("field","from"));
            }
            if (request.rowCount() == null || request.rowCount() != (empty ? 0 : days(from,to))) {
                return ApiResult.fail(400,"DAILY_REPORT_EXPORT_INVALID",Map.of("field","rowCount"));
            }
            Instant submitted;
            try {
                submitted = request.asOf() == null ? null : OffsetDateTime.parse(request.asOf()).toInstant();
            } catch (DateTimeParseException malformed) {
                submitted = null;
            }
            if (submitted == null || submitted.getNano()%1000 != 0
                    || submitted.isBefore(Instant.EPOCH) || submitted.isAfter(clock.instant())) {
                return ApiResult.fail(400,"DAILY_REPORT_EXPORT_INVALID",Map.of("field","asOf"));
            }
            LocalDateTime asOf = storage(submitted);
            LocalDate statsStart = report.snapshotStart(asOf);
            if (statsStart == null) return ApiResult.fail(409,"DAILY_REPORT_EXPORT_SNAPSHOT_UNKNOWN");
            LocalDateTime now = storage(clock.instant());
            if (!empty && (from.isBefore(statsStart) || to.isAfter(BusinessCalendar.legacy().dateAtStorage(now)))) {
                return ApiResult.fail(400,"DAILY_REPORT_EXPORT_INVALID",Map.of("field","to"));
            }
            int minimum = Math.max(8,reasons.reasonMinChars());
            int visible = A2RuntimePolicy.visibleCodePointCount(request.reason());
            if (visible < minimum || visible > 200) return ApiResult.fail(400,"DAILY_REPORT_EXPORT_REASON_INVALID",
                    fields("field","reason","minChars",minimum,"maxChars",200));

            var admin = activeAdmin(adminId);
            Operator actor = operator(admin);
            String no = "B6-EXP-"+UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
            String reason = request.reason().strip();
            var row = new ExportRow(no,from,to,asOf,request.rowCount(),reason,adminId,actor.name(),actor.account(),now);
            if (report.insertExport(row) != 1) throw new IllegalStateException("DAILY_REPORT_EXPORT_WRITE_FAILED");
            audit(adminId,actor,"B6_DAILY_REPORT_EXPORT_RECORDED","B6_DAILY_REPORT_EXPORT",no,
                    fields("sourceDomain","B","exportNo",no,"from",from,"to",to,"asOf",instant(asOf),
                            "rowCount",row.rowCount(),"reason",A2RuntimePolicy.reasonForAudit(reason),
                            "operator",actor,"recordedAt",instant(now),"idempotencyKey",key.trim()));
            // Keep the export heading with the original receipt, including on a later retry after a rename.
            return ApiResult.ok(fields("exportNo",no,"recordedAt",instant(now),"operator",
                    fields("name",actor.name(),"account",actor.account(),"alias",admin.getAlias())));
        });
    }

    private ApiResult<?> command(long adminId, String key, Object[] arguments, Supplier<ApiResult<?>> action) {
        if (!StringUtils.hasText(key)) return ApiResult.fail(400,"IDEMPOTENCY_KEY_REQUIRED");
        if (key.trim().length() > 128) return ApiResult.fail(400,"IDEMPOTENCY_KEY_INVALID");
        // A rejected validation has no side effects. Complete the generic receipt with its final API envelope
        // so the executor replays it for 24h, while exceptions still roll back the write and required audit.
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.valueToTree(arguments).toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        return idempotency.execute("B6_DAILY_REPORT:"+adminId,key,hash,ApiResult.class,action::get);
    }

    private long requireRead() {
        String id = AdminActorResolver.subjectId();
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (id == null || !auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList().containsAll(READ_GRANTS)
                || supportOwnership.currentSupportReaderSnapshot()) {
            throw new BizException(403,"ADMIN_PERMISSION_DENIED");
        }
        return Long.parseLong(id);
    }

    private AdminEntity activeAdmin(long adminId) {
        var admin = admins.selectById(adminId);
        if (admin == null || !Integer.valueOf(1).equals(admin.getStatus()) || Integer.valueOf(1).equals(admin.getIsDeleted())) {
            throw new BizException(403,"ADMIN_PERMISSION_DENIED");
        }
        return admin;
    }

    private Operator operator(AdminEntity admin) {
        String account = admin.getUsername();
        return new Operator(StringUtils.hasText(admin.getNickname()) ? admin.getNickname() : account,account);
    }

    private void audit(long adminId, Operator actor, String action, String type, String id, Map<String,Object> detail) {
        audit.recordRequired(AuditLogWriteRequest.builder().action(action).resourceType(type).resourceId(id).bizNo(id)
                .actorId(adminId).actorType("ADMIN").actorUsername(actor.account()).riskLevel("MEDIUM")
                .result("SUCCESS").detail(detail).build());
    }

    private LocalDate statisticsStart(LocalDateTime now) {
        LocalDate start = summary.state().statisticsStart();
        if (start != null) return start;
        var dates = summary.dirtyDates(null,now);
        return dates.isEmpty() ? BusinessCalendar.legacy().dateAtStorage(now) : dates.get(0);
    }

    private static Map<String,Object> remarkView(RemarkRow row) {
        return fields("id",row.id(),"version",row.version(),"startDate",row.startDate().toString(),
                "endDate",row.endDate().toString(),"name",row.name(),"description",row.description(),
                "createdBy",new Operator(row.createdName(),row.createdAccount()),"createdAt",instant(row.createdAt()),
                "updatedBy",new Operator(row.updatedName(),row.updatedAccount()),"updatedAt",instant(row.updatedAt()));
    }

    private static Map<String,BigDecimal> sum(Map<LocalDate,Map<String,BigDecimal>> daily, LocalDate from, LocalDate to) {
        var sum = new HashMap<String,BigDecimal>();
        if (from != null) daily.forEach((day,metrics) -> {
            if (!day.isBefore(from) && !day.isAfter(to)) metrics.forEach((key,value) -> sum.merge(key,value,BigDecimal::add));
        });
        return sum;
    }

    private static Map<String,Object> metrics(Map<String,BigDecimal> values) {
        BigDecimal direct = value(values,"deposit_DIRECT");
        BigDecimal wallet = values.entrySet().stream().filter(e -> e.getKey().startsWith("deposit_")
                && !"deposit_DIRECT".equals(e.getKey())).map(Map.Entry::getValue).reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal deposits = wallet.add(direct);
        BigDecimal withdrawals = value(values,"withdrawalUsdt").add(value(values,"withdrawalVnd"));
        long walletCount = count(values,"walletTopupCount");
        long directCount = count(values,"directPurchaseCount");
        long depositCount = walletCount+directCount;
        long withdrawalCount = count(values,"withdrawalCount");
        long purchaseDirect = count(values,"purchaseDirectCount");
        long purchaseBalance = count(values,"purchaseBalanceCount");
        long purchaseFullDeduct = count(values,"purchaseFullDeductCount");
        BigDecimal purchaseDirectUsdt = value(values,"purchaseDirectUsdt");
        BigDecimal purchaseBalanceUsdt = value(values,"purchaseBalanceUsdt");
        return fields("walletTopupUsdt",wallet.toPlainString(),"walletTopupCount",walletCount,
                "directPurchaseUsdt",direct.toPlainString(),"directPurchaseCount",directCount,
                "depositUsdt",deposits.toPlainString(),"depositCount",depositCount,
                "withdrawalUsdt",withdrawals.toPlainString(),"withdrawalCount",withdrawalCount,
                "netDepositUsdt",deposits.subtract(withdrawals).toPlainString(),
                "avgDepositUsdt",average(deposits,depositCount),"avgWithdrawalUsdt",average(withdrawals,withdrawalCount),
                "purchaseCount",purchaseDirect+purchaseBalance+purchaseFullDeduct,"purchaseDirectCount",purchaseDirect,
                "purchaseBalanceCount",purchaseBalance,"purchaseFullDeductCount",purchaseFullDeduct,
                "purchaseUsdt",purchaseDirectUsdt.add(purchaseBalanceUsdt).toPlainString(),
                "purchaseDirectUsdt",purchaseDirectUsdt.toPlainString(),"purchaseBalanceUsdt",purchaseBalanceUsdt.toPlainString(),
                "firstDepositCount",count(values,"firstDeposit"));
    }

    private static BigDecimal value(Map<String,BigDecimal> values, String key) { return values.getOrDefault(key,BigDecimal.ZERO); }
    private static long count(Map<String,BigDecimal> values, String key) { return value(values,key).longValueExact(); }
    private static String average(BigDecimal value, long count) {
        return count == 0 ? null : value.divide(BigDecimal.valueOf(count),2,RoundingMode.DOWN).toPlainString();
    }

    private static ApiResult<?> invalid(String field) { return ApiResult.fail(400,INVALID_REMARK,Map.of("field",field)); }
    private static long days(LocalDate from, LocalDate to) { return ChronoUnit.DAYS.between(from,to)+1; }
    private static LocalDate later(LocalDate a, LocalDate b) { return a.isAfter(b) ? a : b; }
    private static LocalDate earlier(LocalDate a, LocalDate b) { return a.isBefore(b) ? a : b; }

    private static LocalDate date(String value) {
        if (value == null || !value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return null;
        try {
            LocalDate day = LocalDate.parse(value);
            return day.getYear() == 0 ? null : day;
        } catch (DateTimeParseException malformed) {
            return null;
        }
    }

    private static LocalDateTime storage(Instant time) {
        return LocalDateTime.ofInstant(time,BusinessCalendar.STORAGE_ZONE).truncatedTo(ChronoUnit.MICROS);
    }

    private static String instant(LocalDateTime time) { return time.atZone(BusinessCalendar.STORAGE_ZONE).toInstant().toString(); }

    private static Map<String,Object> fields(Object... values) {
        Map<String,Object> result = new LinkedHashMap<>();
        for (int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]);
        return result;
    }
}
