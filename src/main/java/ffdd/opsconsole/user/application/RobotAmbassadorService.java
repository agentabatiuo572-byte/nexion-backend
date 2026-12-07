package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.team.application.AppAmbassadorApplicationService;
import ffdd.opsconsole.team.application.AppAmbassadorPolicyService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotAmbassadorService {
    private static final String APPLICATIONS = """
            SELECT a.*,r.nickname FROM nx_robot_ambassador_application a
            JOIN nx_robot_account r ON r.id=a.user_id
            """;

    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final AppAmbassadorPolicyService policy;

    @Transactional
    public Map<String, Object> submit(long userId, LocalDate date, String city, BigDecimal budget, String bucket, String key) {
        city = trim(city);
        bucket = trim(bucket);
        key = trim(key);
        LocalDate today = BusinessCalendar.legacy().dateAt(clock.instant());
        if (!AppAmbassadorApplicationService.validDraft(today, date, city, budget, bucket, key)) {
            throw new BizException(422, "AMBASSADOR_APPLICATION_INVALID");
        }

        accounts.lockActiveAccount(userId);
        String category = bucket.toLowerCase(Locale.ROOT);
        BigDecimal amount = budget.setScale(6);
        String fingerprint = ffdd.opsconsole.promotion.domain.PromotionValues.hash(List.of(date.toString(), city,
                amount.toPlainString(), category));
        var existing = findByKey(userId, key);
        if (existing != null) {
            if (!existing.fingerprint().equals(fingerprint)) throw new BizException(409, "IDEMPOTENCY_PAYLOAD_CONFLICT");
            return appView(existing);
        }
        String rank = db.queryForObject("SELECT rank_code FROM nx_robot_account WHERE id=?", String.class, userId);
        if (!rank.matches("V[5-8]")) throw new BizException(403, "AMBASSADOR_V5_REQUIRED");
        if (!policy.budgetAllowed(policy.requiredRobotPolicy(), category, amount)) {
            throw new BizException(422, "AMBASSADOR_APPLICATION_INVALID");
        }
        if (db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_ambassador_application WHERE user_id=? AND status='PENDING')
                """, Boolean.class, userId)) throw new BizException(409, "AMBASSADOR_APPLICATION_PENDING");
        db.update("""
                INSERT INTO nx_robot_ambassador_application
                    (user_id,rank_code,city,event_date,budget_usdt,bucket,idempotency_key,request_hash,submitted_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, userId, rank, city, date, amount, category, key, fingerprint, LocalDateTime.now(clock));
        var created = findByKey(userId, key);
        if (created == null) throw new IllegalStateException("ROBOT_AMBASSADOR_APPLICATION_NOT_CREATED");
        return appView(created);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> latest(long userId) {
        var rows = db.query(APPLICATIONS + " WHERE a.user_id=? ORDER BY a.id DESC LIMIT 1", this::row, userId);
        return rows.isEmpty() ? Map.of("status", "NONE", "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "")
                : appView(rows.get(0));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> history(long userId, int requestedPage, int requestedSize) {
        int page = Math.max(1, requestedPage);
        int size = Math.max(1, Math.min(100, requestedSize));
        long offset = (page - 1L) * size;
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_ambassador_application WHERE user_id=?",
                Long.class, userId);
        var rows = db.query(APPLICATIONS + " WHERE a.user_id=? ORDER BY a.id DESC LIMIT ? OFFSET ?",
                this::row, userId, size, offset).stream().map(this::appView).toList();
        return Map.of("rows", rows, "pageNum", page, "pageSize", size, "total", total,
                "hasMore", offset + rows.size() < total, "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "");
    }

    public Map<String, Object> materials(long userId, long applicationId) {
        var rows = db.query(APPLICATIONS + " WHERE a.id=? AND a.user_id=?", this::row, applicationId, userId);
        if (rows.isEmpty()) throw new BizException(404, "AMBASSADOR_APPLICATION_NOT_FOUND");
        Application app = rows.get(0);
        var result = materialSummary(app);
        result.put("applicationId", app.id());
        result.put("bucket", app.bucket());
        result.put("eventDate", app.eventDate().toString());
        result.put("budgetUsdt", app.budget());
        result.put("requirements", List.of());
        result.put("attachments", List.of());
        result.put("statement", "");
        result.put("canSubmit", false);
        return result;
    }

    public List<Map<String, Object>> applications(long userId) {
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, userId)) {
            throw new BizException(404, "ROBOT_NOT_FOUND");
        }
        return db.query(APPLICATIONS + " WHERE a.user_id=? ORDER BY a.id DESC", this::row, userId)
                .stream().map(this::adminView).toList();
    }

    public long pendingCount() {
        return db.queryForObject("SELECT COUNT(*) FROM nx_robot_ambassador_application WHERE status='PENDING'", Long.class);
    }

    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> pending(int page, int size) {
        RobotAccountService.checkPage(page, size);
        var records = db.query(APPLICATIONS + " WHERE a.status='PENDING' ORDER BY a.id DESC LIMIT ? OFFSET ?",
                this::row, size, (page - 1L) * size).stream().map(this::adminView).toList();
        return new PageResult<>(pendingCount(), page, size, records);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> decide(long applicationId, boolean approve, String note, String commandKey) {
        note = RobotAccountService.optional(note, 200);
        var applications = db.query(APPLICATIONS + " WHERE a.id=? FOR UPDATE OF a", this::row, applicationId);
        if (applications.isEmpty()) throw new BizException(404, "ROBOT_NOT_FOUND");
        Application application = applications.get(0);
        String status = approve ? "APPROVED" : "REJECTED";
        if (!"PENDING".equals(application.status())) throw new BizException(409, "ROBOT_PENDING_ALREADY_DECIDED");
        db.update("""
                UPDATE nx_robot_ambassador_application SET status=?,decided_at=?,decided_by=? WHERE id=?
                """, status, LocalDateTime.now(clock), AdminActorResolver.resolve("admin"), applicationId);
        accounts.record(application.userId(), approve ? "AMBASSADOR_APPROVE" : "AMBASSADOR_REJECT",
                Map.of("applicationId", applicationId, "status", "PENDING"),
                Map.of("applicationId", applicationId, "status", status), note, commandKey);
        return adminView(db.query(APPLICATIONS + " WHERE a.id=?", this::row, applicationId).get(0));
    }

    private Application findByKey(long userId, String key) {
        return db.query(APPLICATIONS + " WHERE a.user_id=? AND a.idempotency_key=?", this::row, userId, key)
                .stream().findFirst().orElse(null);
    }

    private Map<String, Object> appView(Application app) {
        var view = materialSummary(app);
        view.put("applicationId", app.id());
        view.put("status", app.status());
        view.put("city", app.city());
        view.put("eventDate", app.eventDate().toString());
        view.put("budgetUsdt", app.budget());
        view.put("bucket", app.bucket());
        view.put("submittedAt", instant(app.submittedAt()));
        view.put("source", "server");
        view.put("sourceEnvironment", "PRODUCTION");
        view.put("runId", "");
        return view;
    }

    private Map<String, Object> adminView(Application app) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("applicationId", app.id());
        view.put("userId", Long.toString(app.userId()));
        view.put("userNo", "U" + app.userId());
        view.put("nickname", app.nickname());
        view.put("rank", app.rank());
        view.put("city", app.city());
        view.put("eventDate", app.eventDate().toString());
        view.put("budgetUsdt", app.budget().toPlainString());
        view.put("bucket", app.bucket());
        view.put("materialState", materialState(app));
        view.put("submittedAt", instant(app.submittedAt()));
        view.put("status", app.status());
        view.put("decidedAt", instant(app.decidedAt()));
        view.put("decidedBy", app.decidedBy());
        return view;
    }

    private Map<String, Object> materialSummary(Application application) {
        boolean pending = "PENDING".equals(application.status());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("materialRevision", 1);
        summary.put("materialState", materialState(application));
        summary.put("missingKinds", List.of());
        summary.put("businessReview", review(application));
        summary.put("financeReview", review(application));
        summary.put("approvalBlockers", pending ? List.of() : List.of("APPLICATION_NOT_PENDING"));
        summary.put("legacyApproved", false);
        return summary;
    }

    private Map<String, Object> review(Application application) {
        Map<String, Object> review = new LinkedHashMap<>();
        boolean pending = "PENDING".equals(application.status());
        review.put("status", pending ? "PENDING" : materialState(application));
        review.put("reviewerLabel", pending ? null : "平台审核");
        review.put("reviewedAt", instant(application.decidedAt()));
        review.put("reason", null);
        review.put("verifiedAttendees", null);
        review.put("recognizedBudgetUsdt", null);
        return review;
    }

    private static String materialState(Application app) {
        return switch (app.status()) {
            case "APPROVED" -> "PASSED";
            case "REJECTED" -> "NEEDS_MORE";
            default -> "PENDING";
        };
    }

    private Application row(ResultSet row, int index) throws SQLException {
        return new Application(row.getLong("id"), row.getLong("user_id"), row.getString("nickname"),
                row.getString("rank_code"), row.getString("city"), row.getObject("event_date", LocalDate.class),
                row.getBigDecimal("budget_usdt"), row.getString("bucket"), row.getString("status"), row.getString("request_hash"),
                row.getObject("submitted_at", LocalDateTime.class), row.getObject("decided_at", LocalDateTime.class),
                row.getString("decided_by"));
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String instant(LocalDateTime time) {
        return time == null ? null : time.atZone(StorageTime.ZONE).toInstant().toString();
    }

    private record Application(long id, long userId, String nickname, String rank, String city, LocalDate eventDate,
                               BigDecimal budget, String bucket, String status, String fingerprint,
                               LocalDateTime submittedAt, LocalDateTime decidedAt, String decidedBy) {}
}
