package ffdd.opsconsole.content.performanceexport;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Coverage;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Columns;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Preparation;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Scope;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Status;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Table;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Type;
import ffdd.opsconsole.content.performanceexport.PerformanceExportFactSource.Window;
import ffdd.opsconsole.content.performanceexport.mapper.SupportPerformanceExportMapper;
import ffdd.opsconsole.content.performanceexport.mapper.SupportPerformanceExportMapper.TaskRow;
import ffdd.opsconsole.platform.application.AdminObjectDisplayNameService;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Performance CSV exports. Tasks, frozen content and vouchers follow the
 * existing L5 practice; facts and aggregates arrive through {@link PerformanceExportFactSource}.
 */
@Service
@RequiredArgsConstructor
public class SupportPerformanceExportService {
    private static final Logger LOG = LoggerFactory.getLogger(SupportPerformanceExportService.class);
    static final String SUMMARY_PERMISSION = "service_performance_export_summary";
    static final String DETAIL_PERMISSION = "service_performance_export_detail";
    static final int SUMMARY_LIMIT = 5000;
    static final int CUSTOMER_DETAIL_LIMIT = 5000;
    static final int TRANSACTION_DETAIL_LIMIT = 100000;
    private static final int MAX_FROZEN_BYTES = 16_777_215;
    static final int MIN_REASON_CHARS = 8;
    static final int MAX_REASON_CHARS = 200;
    private static final int TOKEN_HOURS = 24;
    private static final int FILE_RETENTION_DAYS = 7;
    private static final int LEGACY_TASK_PAGE_SIZE = 100;
    private static final String COLUMN_LABELS_V2 = "v2:";
    private static final String COMPLETE_CUSTOMER_VERSION = COLUMN_LABELS_V2 + "none:";
    private static final String BOOKED_TEMPLATE_VERSION = "v3:";
    private static final String BOOKED_COMPLETE_CUSTOMER_VERSION = BOOKED_TEMPLATE_VERSION + "none:";

    private final SupportPerformanceExportMapper mapper;
    private final PerformanceExportFactSource facts;
    private final SupportOwnershipService ownership;
    private final AdminIdempotencyService idempotency;
    private final AuditLogService auditLog;
    private final ObjectMapper json;
    private final ffdd.opsconsole.content.mapper.SupportAnalyticsMapper analyticsMapper;
    private final ffdd.opsconsole.shared.security.AdminPermissionCache permissionCache;
    private final ffdd.opsconsole.shared.security.SuperAdminAuthorization superAdmins;
    private final ffdd.opsconsole.auth.mapper.AdminMapper adminMapper;
    private final PlatformTransactionManager transactions;
    private final ffdd.opsconsole.platform.application.A2RuntimePolicy reasonPolicy;
    private final ffdd.opsconsole.shared.idempotency.mapper.AdminIdempotencyRecordMapper commandRecords;
    private final AdminObjectDisplayNameService adminDisplayNames;
    private final AdminOperatorRoleResolver adminRoles;
    private final ffdd.opsconsole.shared.security.ExportMaskingAuthorization exportMaskingAuthorization;

    public boolean canSelectCompleteCustomerDetail() {
        Long actor = ownership.actorId();
        return actor != null && readCode() && superAdmin() && allowedTypes(actor).contains(Type.CUSTOMER_DETAIL);
    }

    public Map<String, Object> options() {
        Long actor = actorId();
        if (!readCode() || !(owns(SUMMARY_PERMISSION) || owns(DETAIL_PERMISSION))
                || employmentModes(actor).isEmpty()) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        List<Map<String, Object>> scopes = scopes(actor);
        List<Map<String, Object>> months = new ArrayList<>();
        for (var month : facts.months()) {
            months.add(row("month", month.month(), "from", month.from(), "to", month.to(), "businessZone", month.businessZone(),
                    "availability", month.availability(), "reasonCodes", month.reasonCodes()));
        }
        return row("months", months, "scopes", scopes,
                "limits", Map.of("SUMMARY", SUMMARY_LIMIT, "CUSTOMER_DETAIL", CUSTOMER_DETAIL_LIMIT,
                        "TRANSACTION_DETAIL", TRANSACTION_DETAIL_LIMIT),
                "minReasonChars", minReasonChars(), "maxReasonChars", MAX_REASON_CHARS);
    }

    public Map<String, Object> preview(Map<String, Object> request) {
        Long actor = actorId();
        var plan = plan(actor, request, completeCustomerDetail(request));
        return row("previewVersion", plan.previewVersion(), "window", plan.window() == null ? null : windowView(plan.window()),
                "scope", Map.of("kind", plan.scope().kind(), "groupIds", plan.scope().groupIds(), "names", plan.scope().names()),
                "items", plan.items());
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> submit(String idempotencyKey, Map<String, Object> request) {
        Long actor = actorId();
        requireKey(idempotencyKey);
        boolean complete = completeCustomerDetail(request);
        String reason = reasonText(request == null ? null : request.get("reason"));
        String requestedVersion = request == null ? null : text(request.get("previewVersion"));
        String hash = sha256(String.valueOf(request == null ? "" : request.get("month")) + "|"
                + String.valueOf(request == null ? "" : request.get("scope")) + "|"
                + String.valueOf(request == null ? "" : request.get("types")) + "|" + reason + "|" + requestedVersion
                + (complete ? "|masking=NONE" : ""));
        String scope = "M_PERFORMANCE_EXPORT:" + actor;
        requireExactKey(scope, idempotencyKey);
        Map<?, ?> created = writeCommand(() -> idempotency.executeRetained(scope, idempotencyKey.trim(), hash,
                Map.class, () -> createTasks(actor, idempotencyKey.trim(), request, reason, requestedVersion, complete)));
        return projectBatch(actor, String.valueOf(created.get("requestId")));
    }

    private Map<String, Object> createTasks(Long actor, String idempotencyKey, Map<String, Object> request,
                                            String reason, String requestedVersion, boolean complete) {
        validateReason(reason);
        var plan = plan(actor, request, complete);
        if (requestedVersion == null || !requestedVersion.equals(plan.previewVersion())) {
            throw new BizException(409, "EXPORT_PREVIEW_CHANGED");
        }
        for (var item : plan.items()) {
            String status = text(item.get("status"));
            if ("LIMIT_EXCEEDED".equals(status)) throw new BizException(422, "EXPORT_ROW_LIMIT");
            if ("EMPTY".equals(status)) throw new BizException(422, "EXPORT_EMPTY");
            Object reasons = item.get("reasonCodes");
            boolean denied = reasons instanceof List<?> codes
                    && codes.stream().anyMatch(code -> "PERMISSION_DENIED".equals(String.valueOf(code)));
            if ("UNAVAILABLE".equals(status) && denied) {
                throw new BizException(403, "PERMISSION_DENIED");
            }
            if (!"AVAILABLE".equals(status)) {
                if (reasons instanceof List<?> codes && codes.contains("EXPORT_DATA_STALE")) throw new BizException(409, "EXPORT_DATA_STALE");
                if (reasons instanceof List<?> codes && codes.contains("EXPORT_REFRESH_FAILED")) throw new BizException(409, "EXPORT_REFRESH_FAILED");
                throw new BizException(503, "EXPORT_SOURCE_UNAVAILABLE");
            }
        }
        mapper.insertRequest(idempotencyKey, actor);
        String requestId = String.valueOf(mapper.lastInsertId());
        for (var item : plan.tables()) {
            boolean summary = item.type() == Type.SUMMARY;
            mapper.insertTask(requestId, actor, item.type().name(), write(plan.scope()), write(plan.window()),
                    plan.previewVersion(), reason, item.table().rows().size(),
                    item.table().restrictedHistoryRows(), write(item.table().columns()),
                    write(coverageMap(item.table().coverage())), write(item.table().rows()),
                    write(item.table().disclosedCustomerIds()));
            TaskRow task = mapper.findTaskByRequestAndType(requestId, item.type().name());
            generateFrozenFile(task, item::table);
            audit(summary ? "M_PERFORMANCE_EXPORT_SUMMARY_SUBMITTED" : "M_PERFORMANCE_EXPORT_DETAIL_SUBMITTED",
                    task, actor, reason, row("rows", item.table().rows().size(), "type", item.type().name()));
        }
        return row("requestId", requestId);
    }

    public Map<String, Object> list(String view, String requestKey, int pageNum, int pageSize) {
        Long actor = actorId();
        String normalized = view == null ? "MINE" : view.trim().toUpperCase(Locale.ROOT);
        if ("APPROVALS".equals(normalized)) throw new BizException(410, "EXPORT_APPROVAL_RETIRED");
        if (!"MINE".equals(normalized) || pageNum < 1 || pageSize < 1 || pageSize > 100
                || (long) (pageNum - 1) * pageSize > Integer.MAX_VALUE
                || requestKey != null && (requestKey.isBlank() || requestKey.trim().length() > 128)) {
            throw new BizException(422, "EXPORT_REQUEST_INVALID");
        }
        if (!readCode() || !(owns(SUMMARY_PERMISSION) || owns(DETAIL_PERMISSION))) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        List<String> types = laneTypes();
        List<String> requestIds = null;
        if (requestKey != null) {
            String key = requestKey.trim();
            requestIds = mapper.requestIdsForKey(actor, key).stream().map(String::valueOf).toList();
            if (requestIds.isEmpty() && key.matches("[0-9]+")) {
                requestIds = mapper.requestIdsForBatch(actor, key).stream().map(String::valueOf).toList();
            }
            if (requestIds.isEmpty()) {
                return row("records", List.of(), "total", 0, "pageNum", pageNum, "pageSize", pageSize);
            }
        }
        List<TaskRow> rows = mapper.listMine(actor, types, requestIds, (pageNum - 1) * pageSize, pageSize);
        long total = mapper.countMine(actor, types, requestIds);
        return row("records", rows.stream()
                        .filter(task -> accessLevel(actor, task) != ACCESS_NONE)
                        .map(task -> commandView(actor, task))
                        .toList(),
                "total", total, "pageNum", pageNum, "pageSize", pageSize);
    }

    public Map<String, Object> detail(Long taskId) {
        return detailView(actorId(), required(taskId));
    }

    public Map<String, Object> creationReceipt(String key) {
        Long actor = actorId();
        if (!readCode() || !(owns(SUMMARY_PERMISSION) || owns(DETAIL_PERMISSION))) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        requireKey(key);
        String scope = "M_PERFORMANCE_EXPORT:" + actor;
        var record = commandRecords.selectCurrent(scope, key.trim());
        if (record == null || !key.trim().equals(record.getIdempotencyKey())) {
            return row("status", "UNKNOWN", "batch", null);
        }
        var result = idempotency.recoveryResult(scope, key.trim(), record.getRequestHash(), Map.class);
        if (result.status() == AdminIdempotencyService.RecoveryStatus.SUCCEEDED && result.response() != null
                && result.response().get("requestId") instanceof String requestId) {
            return row("status", "SUCCEEDED", "batch", projectBatch(actor, requestId));
        }
        String status = switch (result.status()) {
            case FAILED, PROCESSING, CONFIRMED_NOT_EXECUTED -> result.status().name();
            default -> "UNKNOWN";
        };
        return row("status", status, "batch", null);
    }

    @Scheduled(fixedDelay = 60_000)
    public void expireFiles() {
        mapper.expireFiles(LocalDateTime.now().minusDays(FILE_RETENTION_DAYS));
    }

    void finishLegacyTasks() {
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        for (String status : List.of("PENDING_APPROVAL", "APPROVED", "PENDING_GENERATION")) {
            SupportPerformanceExportMapper.LegacyGenerationTask after = null;
            while (true) {
                var page = mapper.legacyGenerationTasks(status, after, LEGACY_TASK_PAGE_SIZE);
                for (var candidate : page) {
                    transaction.executeWithoutResult(tx -> {
                        TaskRow task = mapper.lockLegacyGenerationTask(candidate.id());
                        if (task != null) generateFrozenFile(task, () -> frozenTable(task));
                    });
                }
                if (page.size() < LEGACY_TASK_PAGE_SIZE) break;
                after = page.get(page.size() - 1);
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> downloadToken(Long taskId) {
        Long actor = actorId();
        TaskRow task = required(taskId);
        if (!task.requesterId().equals(actor) || !readCode() || !ownsType(task.taskType(), actor)) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        if (isCompleteCustomerTask(task)) exportMaskingAuthorization.requireComplete();
        if (!employmentAllows(actor, task) || !scopeStillAllowed(actor, task) || !disclosedCustomersAllowed(task)) {
            throw new BizException(409, "EXPORT_SCOPE_CHANGED");
        }
        requireLiveFile(task);
        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        LocalDateTime expiresAt = LocalDateTime.now().plusHours(TOKEN_HOURS);
        mapper.insertToken(sha256(token), taskId, actor, expiresAt);
        audit("M_PERFORMANCE_EXPORT_TOKEN_ISSUED", task, actor, "download voucher",
                row("expiresAt", instant(expiresAt)));
        return row("token", token, "expiresAt", instant(expiresAt));
    }

    @Transactional(rollbackFor = Exception.class)
    public FilePayload file(Long taskId, String token) {
        Long actor = actorId();
        TaskRow task = required(taskId);
        if (!StringUtils.hasText(token)) throw new BizException(403, "EXPORT_TOKEN_REQUIRED");
        if (!task.requesterId().equals(actor) || !readCode() || !ownsType(task.taskType(), actor)) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        if (isCompleteCustomerTask(task)) exportMaskingAuthorization.requireComplete();
        String hash = sha256(token.trim());
        if (mapper.tokenExists(hash, taskId, actor) == 0) throw new BizException(403, "EXPORT_TOKEN_INVALID");
        if (mapper.tokenExpired(hash, LocalDateTime.now()) > 0) throw new BizException(410, "EXPORT_TOKEN_EXPIRED");
        if (!employmentAllows(actor, task) || !scopeStillAllowed(actor, task) || !disclosedCustomersAllowed(task)) {
            throw new BizException(409, "EXPORT_SCOPE_CHANGED");
        }
        requireLiveFile(task);
        String csv = mapper.fileCsv(taskId);
        if (csv == null) throw new BizException(409, "EXPORT_NOT_READY");
        if (mapper.useToken(hash, LocalDateTime.now()) != 1) throw new BizException(410, "EXPORT_TOKEN_EXPIRED");
        mapper.markDelivered(taskId, LocalDateTime.now());
        audit("M_PERFORMANCE_EXPORT_DOWNLOADED", task, actor, "download", row());
        return new FilePayload(task.fileName(), csv.getBytes(StandardCharsets.UTF_8));
    }

    public record FilePayload(String fileName, byte[] content) { }

    private static String effectiveStatus(TaskRow task) {
        return "READY".equals(task.status()) && task.fileCreatedAt() != null
                && !task.fileCreatedAt().plusDays(FILE_RETENTION_DAYS).isAfter(LocalDateTime.now())
                ? "EXPIRED" : task.status();
    }

    private static void requireLiveFile(TaskRow task) {
        String status = effectiveStatus(task);
        if ("EXPIRED".equals(status)) throw new BizException(410, "EXPORT_FILE_EXPIRED");
        if (!"READY".equals(status)) throw new BizException(409, "EXPORT_NOT_READY");
    }

    // ---------- planning ----------

    private record TableItem(Type type, Table table) { }

    private record Plan(Window window, Scope scope, String previewVersion, List<Map<String, Object>> items,
                        List<TableItem> tables) { }

    private boolean completeCustomerDetail(Map<String, Object> request) {
        Object masked = request == null ? null : request.get("masked");
        if (masked == null || Boolean.TRUE.equals(masked)) return false;
        if (!Boolean.FALSE.equals(masked)) throw new BizException(422, "EXPORT_REQUEST_INVALID");
        if (!types(request.get("types")).contains(Type.CUSTOMER_DETAIL)) return false;
        exportMaskingAuthorization.requireComplete();
        if (!canSelectCompleteCustomerDetail()) throw new BizException(403, "PERMISSION_DENIED");
        return true;
    }

    private Plan plan(Long actor, Map<String, Object> request, boolean complete) {
        if (!readCode() || !(owns(SUMMARY_PERMISSION) || owns(DETAIL_PERMISSION)) || !outCapable(actor)) {
            throw new BizException(403, "PERMISSION_DENIED");
        }
        String month = text(request == null ? null : request.get("month"));
        if (month == null || !month.matches("[0-9]{4}-(0[1-9]|1[0-2])")) {
            throw new BizException(422, "EXPORT_REQUEST_INVALID");
        }
        Scope scope = resolveScope(actor, request == null ? null : request.get("scope"));
        List<Type> types = types(request == null ? null : request.get("types"));
        List<Type> permitted = allowedTypes(actor);
        if (types.stream().noneMatch(permitted::contains)) throw new BizException(403, "PERMISSION_DENIED");
        final Preparation preparation;
        try {
            preparation = complete ? facts.prepare(month, scope, true) : facts.prepare(month, scope);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw new BizException(503, "EXPORT_SOURCE_UNAVAILABLE");
        } catch (BizException unavailable) {
            if (unavailable.getCode() == 503) throw new BizException(503, "EXPORT_SOURCE_UNAVAILABLE");
            throw unavailable;
        }
        Window window = preparation.window();
        String blocker = preparation.blocker();
        List<Map<String, Object>> items = new ArrayList<>();
        List<TableItem> tables = new ArrayList<>();
        StringBuilder seed = new StringBuilder(actor + "|" + month + "|" + scope.kind() + "|" + String.join(",", scope.groupIds()));
        if (window != null) seed.append("|").append(window.sourceVersion()).append("|").append(window.asOf());
        for (Type type : types) {
            boolean allowed = permitted.contains(type);
            Table table = null;
            boolean readFailed = false;
            if (allowed && window != null) {
                try {
                    table = preparation.readTable().apply(type);
                } catch (org.springframework.dao.DataAccessException failed) {
                    readFailed = true;
                } catch (BizException failed) {
                    if (failed.getCode() != 503) throw failed;
                    if (failed.getMessage() != null && failed.getMessage().startsWith("SUPPORT_PERFORMANCE_CACHE_")) {
                        throw new BizException(503, "EXPORT_SOURCE_UNAVAILABLE");
                    }
                    readFailed = true;
                }
            }
            Map<String, Object> item = item(type, table, allowed, window, readFailed);
            if (type == Type.CUSTOMER_DETAIL) item.put("masking", complete ? "NONE" : "MASKED");
            if (allowed && blocker != null && !"READ_FAILED".equals(item.get("status"))) {
                item.put("status", "UNAVAILABLE");
                List<String> reasons = strings(item.get("reasonCodes")).stream()
                        .filter(reason -> !reason.startsWith("EXPORT_")).toList();
                item.put("reasonCodes", append(reasons, blocker));
            }
            items.add(item);
            seed.append("|").append(type).append(":").append(item.get("status")).append(":")
                    .append(item.get("reasonCodes")).append(":").append(write(item.get("columns")));
            if (table != null) {
                seed.append(":").append(sha256(write(table)));
                tables.add(new TableItem(type, table));
            }
        }
        String versionPrefix = complete ? BOOKED_COMPLETE_CUSTOMER_VERSION : BOOKED_TEMPLATE_VERSION;
        String version = versionPrefix + sha256(seed.toString()).substring(0, 64 - versionPrefix.length());
        return new Plan(window, scope, version, items, tables);
    }

    private Map<String, Object> item(Type type, Table table, boolean allowed, Window window, boolean readFailed) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type.name());
        item.put("limit", limit(type));
        if (!allowed) {
            item.put("columns", List.of());
            item.put("availableRows", null);
            item.put("restrictedHistoryRows", null);
            item.put("coverage", null);
            item.put("status", "UNAVAILABLE");
            item.put("reasonCodes", List.of("PERMISSION_DENIED"));
            return item;
        }
        if (readFailed || table != null && table.coverage() != null && table.coverage().status() == Status.FAILED) {
            item.put("columns", bookedColumnLabels(Columns.forType(type)));
            item.put("availableRows", null);
            item.put("restrictedHistoryRows", null);
            item.put("coverage", coverageMap(new Coverage(Status.FAILED, List.of("SOURCE_READ_FAILED"))));
            item.put("status", "READ_FAILED");
            item.put("reasonCodes", List.of("SOURCE_READ_FAILED", "EXPORT_SOURCE_UNAVAILABLE"));
            return item;
        }
        if (window == null || table == null) {
            item.put("columns", bookedColumnLabels(Columns.forType(type)));
            item.put("availableRows", null);
            item.put("restrictedHistoryRows", null);
            item.put("coverage", null);
            item.put("status", "UNAVAILABLE");
            item.put("reasonCodes", List.of(window == null ? "EXPORT_GENERATION_UPGRADING" : "EXPORT_SOURCE_UNAVAILABLE"));
            return item;
        }
        Coverage coverage = table.coverage();
        String status;
        List<String> reasons = coverage == null ? List.of() : coverage.reasons();
        if (table.rows().isEmpty()) {
            boolean verifiedEmpty = coverage != null && coverage.status() == Status.COMPLETE;
            status = verifiedEmpty ? "EMPTY" : "UNAVAILABLE";
            reasons = verifiedEmpty ? List.of("EXPORT_EMPTY") : append(reasons, "EXPORT_ROWS_UNVERIFIED");
        } else if (table.rows().size() > limit(type)
                || write(table.rows()).getBytes(StandardCharsets.UTF_8).length > MAX_FROZEN_BYTES
                || csv(table, bookedColumnLabels(table.columns())).getBytes(StandardCharsets.UTF_8).length > MAX_FROZEN_BYTES) {
            status = "LIMIT_EXCEEDED";
            reasons = append(reasons, "EXPORT_ROW_LIMIT");
        } else {
            status = "AVAILABLE";
        }
        item.put("columns", bookedColumnLabels(table.columns()));
        item.put("availableRows", "UNAVAILABLE".equals(status) ? null : table.rows().size());
        item.put("restrictedHistoryRows", table.restrictedHistoryRows());
        item.put("coverage", coverageMap(coverage));
        item.put("status", status);
        item.put("reasonCodes", reasons);
        return item;
    }

    // ---------- frozen content ----------

    private Table frozenTable(TaskRow task) {
        List<String> columns = readList(task.columnsJson());
        List<Map<String, String>> rows = readRows(task.contentJson());
        if (columns.isEmpty() || rows.isEmpty() || !Integer.valueOf(rows.size()).equals(task.rowCount())) {
            throw new IllegalStateException("EXPORT_FROZEN_CONTENT_INVALID");
        }
        Coverage coverage = coverageFrom(readMap(task.coverageJson()));
        return new Table(Type.valueOf(task.taskType()), columns, rows, coverage, task.restrictedRows(),
                readCustomerIds(task.disclosedCustomersJson()));
    }

    private void generateFrozenFile(TaskRow task, Supplier<Table> frozen) {
        String error = null;
        Map<String, Object> detail = new LinkedHashMap<>();
        if (!applicantStillEligible(task)) {
            error = "EXPORT_APPLICANT_INELIGIBLE";
        } else if (!applicantScopeOk(task)) {
            error = "EXPORT_SCOPE_CHANGED";
        } else {
            TransactionTemplate generation = new TransactionTemplate(transactions);
            generation.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            try {
                // Keep the task and its failure reason if the CSV write fails.
                detail.putAll(generation.execute(status -> writeFrozenFile(task, frozen.get())));
            } catch (RuntimeException ex) {
                LOG.warn("Performance export generation failed for task {}", task.id(), ex);
                error = "EXPORT_GENERATION_FAILED";
            }
        }
        if (error != null) {
            if (mapper.markFailed(task.id(), task.status(), error) != 1) {
                throw new BizException(409, "EXPORT_INVALID_STATE");
            }
            detail.put("error", error);
        }

        boolean autoReleased = "PENDING_APPROVAL".equals(task.status());
        boolean recoveringApproval = "APPROVED".equals(task.status());
        String result = error == null ? "SUCCESS" : "FAILED";
        if (autoReleased) {
            detail.put("fromStatus", task.status());
            detail.put("status", error == null ? "READY" : "FAILED");
            detail.put("requesterId", task.requesterId());
            writeAudit("M_PERFORMANCE_EXPORT_AUTO_RELEASED_B173", task, null, "SYSTEM",
                    "B173 规则变更自动放行", detail, result);
        } else {
            Long actor = recoveringApproval ? task.reviewerId() : task.requesterId();
            audit(error == null ? "M_PERFORMANCE_EXPORT_FILE_GENERATED" : "M_PERFORMANCE_EXPORT_GENERATION_FAILED",
                    task, actor, error == null ? "frozen snapshot" : error, detail, result);
        }
    }

    private Map<String, Object> writeFrozenFile(TaskRow task, Table table) {
        String csv = csv(table, frozenColumnLabels(task, table.columns()));
        String fileName = "support-performance-" + task.taskType().toLowerCase(Locale.ROOT).replace('_', '-')
                + "-" + task.requestId() + ".csv";
        if (mapper.markReady(task.id(), task.status(), csv, fileName, LocalDateTime.now()) != 1) {
            throw new BizException(409, "EXPORT_INVALID_STATE");
        }
        return row("sha256", sha256(csv), "rows", table.rows().size());
    }

    static String csv(Table table) {
        return csv(table, columnLabels(table.columns()));
    }

    private static String csv(Table table, List<String> labels) {
        StringBuilder out = new StringBuilder("\uFEFF");
        out.append(String.join(",", labels.stream().map(SupportPerformanceExportService::csvCell).toList())).append("\r\n");
        for (Map<String, String> row : table.rows()) {
            List<String> cells = new ArrayList<>(table.columns().size());
            for (String column : table.columns()) {
                String value = row.get(column);
                cells.add(isMoney(column) && value != null && !value.isBlank() ? value : csvCell(value));
            }
            out.append(String.join(",", cells)).append("\r\n");
        }
        return out.toString();
    }

    private static boolean isMoney(String column) {
        String c = column.toLowerCase(Locale.ROOT);
        return c.contains("amount") || c.contains("usdt") || c.contains("fee") || c.contains("received")
                || c.contains("total") || c.contains("correction") || c.contains("vnd")
                || c.contains("walletdebited") || c.contains("netreceived")
                || c.contains("inflow") || c.contains("withdrawal");
    }

    static String csvCell(String value) {
        String text = value == null ? "" : value.replace("\r", " ").replace("\n", " ");
        String stripped = text.stripLeading();
        if (!stripped.isEmpty() && "=+-@".indexOf(stripped.charAt(0)) >= 0) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static List<String> columnLabels(List<String> columns) {
        List<String> labels = new ArrayList<>(columns.size());
        for (String column : columns) labels.add(label(column));
        return labels;
    }

    private static List<String> frozenColumnLabels(TaskRow task, List<String> columns) {
        if (task.previewVersion().startsWith(BOOKED_TEMPLATE_VERSION)) return bookedColumnLabels(columns);
        return task.previewVersion().startsWith(COLUMN_LABELS_V2)
                ? columnLabels(columns)
                : columns.stream().map(SupportPerformanceExportService::legacyLabel).toList();
    }

    private static List<String> bookedColumnLabels(List<String> columns) {
        return columns.stream().map(column -> label(column)
                + ("performanceAmount".equals(column) || "performanceDeltaUsdt".equals(column)
                        ? "（以实际结算为准）" : "")).toList();
    }

    static String label(String column) {
        return label(column.toLowerCase(Locale.ROOT), "未识别列");
    }

    private static String legacyLabel(String column) {
        String c = column.toLowerCase(Locale.ROOT);
        if (c.startsWith("inflowbychannel.")) return "入金-" + c.substring(16);
        if (c.startsWith("correctionbychannel.")) return "更正-" + c.substring(20);
        if (c.startsWith("withdrawalbychannel.")) return "提现-" + c.substring(20);
        if (c.startsWith("vndreference.")) return "VND-" + c.substring(13);
        if (c.startsWith("references.")) return "参考-" + c.substring(11);
        if ("walletdebitusdt".equals(c)) return c;
        return label(c, c.startsWith("counts.") ? c.substring(7) : c);
    }

    private static String label(String c, String fallback) {
        if (c.startsWith("counts.")) return switch (c.substring(7)) {
            case "boundatcutoff" -> "截止在绑客户数";
            case "newlybound" -> "期间新绑客户数";
            case "withinflow" -> "期间入金客户数";
            case "withwithdrawal" -> "期间成功提现客户数";
            case "firstpayment" -> "期间首付客户数";
            case "negativeperformance" -> "负业绩客户数";
            case "customers" -> "客户数";
            case "negativeperformancecustomers" -> "负业绩客户数";
            case "firstpaymentcustomers" -> "首充客户数";
            case "directinvitecustomers" -> "直接邀请客户数";
            case "withinrewardrangecustomers" -> "范围内客户数";
            case "beyondrewardrangecustomers" -> "超出范围客户数";
            default -> fallback;
        };
        return switch (c) {
            case "agent" -> "客服";
            case "agentalias" -> "客服花名";
            case "group" -> "事件组";
            case "supervisoratcutoff" -> "截止时主管";
            case "supervisoratcutoffalias" -> "截止时主管花名";
            case "month" -> "月份";
            case "performanceamount" -> "业绩额(USDT)";
            case "inflowtotal" -> "入金合计(USDT)";
            case "inflowbychannel.chain_topup" -> "入金 · 链上充值";
            case "inflowbychannel.vn_bank_topup" -> "入金 · 越南银行充值";
            case "inflowbychannel.chain_direct_purchase" -> "入金 · 链上直购";
            case "inflowbychannel.vn_bank_direct_purchase" -> "入金 · 越南银行直购";
            case "withdrawaltotal" -> "提现合计(USDT)";
            case "withdrawalbychannel.trc20.walletdebited" -> "提现 · TRC20 钱包扣款";
            case "withdrawalbychannel.trc20.fee" -> "提现 · TRC20 手续费";
            case "withdrawalbychannel.trc20.netreceived" -> "提现 · TRC20 实际到账";
            case "withdrawalbychannel.bep20.walletdebited" -> "提现 · BEP20 钱包扣款";
            case "withdrawalbychannel.bep20.fee" -> "提现 · BEP20 手续费";
            case "withdrawalbychannel.bep20.netreceived" -> "提现 · BEP20 实际到账";
            case "withdrawalbychannel.erc20.walletdebited" -> "提现 · ERC20 钱包扣款";
            case "withdrawalbychannel.erc20.fee" -> "提现 · ERC20 手续费";
            case "withdrawalbychannel.erc20.netreceived" -> "提现 · ERC20 实际到账";
            case "withdrawalbychannel.vn_bank.walletdebited" -> "提现 · 越南银行钱包扣款";
            case "withdrawalbychannel.vn_bank.fee" -> "提现 · 越南银行手续费";
            case "withdrawalbychannel.vn_bank.netreceived" -> "提现 · 越南银行实际到账";
            case "correctiontotal" -> "本期更正(USDT)";
            case "correctionbychannel.chain_topup" -> "更正 · 链上充值";
            case "correctionbychannel.vn_bank_topup" -> "更正 · 越南银行充值";
            case "correctionbychannel.chain_direct_purchase" -> "更正 · 链上直购";
            case "correctionbychannel.vn_bank_direct_purchase" -> "更正 · 越南银行直购";
            case "vndreference.banktopupreceived" -> "VND · 银行充值到账";
            case "vndreference.bankdirectreceived" -> "VND · 银行直购到账";
            case "vndreference.bankpayoutreceived" -> "VND · 银行提现到账";
            case "vndreference.bankinflowcorrection" -> "VND · 银行入金更正";
            case "references.devicepurchases" -> "参考 · 购机";
            case "references.refunds" -> "参考 · 退款";
            case "references.manualcredits" -> "参考 · 人工入账";
            case "references.rewardscredited" -> "参考 · 奖励入账";
            case "customerno" -> "客户编码";
            case "maskednickname" -> "客户昵称";
            case "eventagent" -> "事件客服";
            case "eventagentalias" -> "事件客服花名";
            case "eventgroup" -> "事件组";
            case "bindingperiods" -> "绑定段";
            case "devicepurchases" -> "购机参考";
            case "refunds" -> "退款";
            case "customeragentcumulativeperformance" -> "当前客服累计业绩(USDT)";
            case "effectiveat" -> "生效时间";
            case "occurredat" -> "发生时间";
            case "kind" -> "类型";
            case "referencecategories" -> "参考类别";
            case "channel" -> "渠道";
            case "network" -> "网络";
            case "businessno" -> "业务单号";
            case "businessamount" -> "业务金额";
            case "businesscurrency" -> "业务币种";
            case "roundingadjustmentusdt" -> "进位调整(USDT)";
            case "totalpaidusdt" -> "总实付(USDT)";
            case "performancedeltausdt" -> "业绩变动(USDT)";
            case "walletdebitusdt", "walletdebitedusdt" -> "钱包扣款(USDT)";
            case "withdrawalfeeusdt" -> "提现费(USDT)";
            case "channelfeeusdt" -> "通道费(USDT)";
            case "networkfeeusdt" -> "网络费(USDT)";
            case "receivedusdt" -> "到账(USDT)";
            case "vndamount" -> "VND 参考";
            case "sourcestatus" -> "来源状态";
            case "status" -> "状态";
            case "originalbusinessno" -> "原单号";
            case "coveragereason" -> "覆盖原因";
            case "asof" -> "统计截至";
            case "businesszone" -> "业务时区";
            case "coverage" -> "数据覆盖";
            case "missingsources" -> "缺失来源";
            default -> fallback;
        };
    }

    // ---------- authorization ----------

    private boolean readCode() {
        return owns("service_m1_read") || owns("service_m3_read");
    }

    private boolean owns(String permission) {
        return SupportOwnershipService.hasAuthority(permission);
    }

    private boolean superAdmin() {
        return platformSuperAdmin();
    }

    private boolean platformSuperAdmin() {
        try {
            return superAdmins.isSuperAdmin(org.springframework.security.core.context.SecurityContextHolder
                    .getContext().getAuthentication());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean ownsType(String taskType, Long actor) {
        if ("SUMMARY".equals(taskType)) return owns(SUMMARY_PERMISSION);
        if ("CUSTOMER_DETAIL".equals(taskType) || "TRANSACTION_DETAIL".equals(taskType)) return owns(DETAIL_PERMISSION);
        return false;
    }

    private boolean outCapable(Long actor) {
        if (superAdmin()) return true;
        if (managerQualified()) return !ownedGroups().isEmpty();
        return selfEmployed(actor);
    }

    private boolean managerQualified() {
        try {
            return ownership.availableReadModes().contains(
                    ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.MANAGED);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private List<Map<String, Object>> scopes(Long actor) {
        List<Map<String, Object>> scopes = new ArrayList<>();
        List<Long> groups = ownedGroups();
        List<Type> types = allowedTypes(actor);
        if (groups.isEmpty() && !superAdmin() && managerQualified()) {
            scopes.add(row("kind", "MANAGED_GROUPS", "groups", List.of(), "allowedTypes", List.of(),
                    "blockedReason", "NO_MANAGED_GROUP"));
            return scopes;
        }
        if (selfEmployed(actor)) {
            scopes.add(row("kind", "SELF", "groups", List.of(), "allowedTypes", types, "blockedReason", null));
        }
        if (supervisorCurrent(actor)) {
            var groupNames = groupNames(actor, groups);
            scopes.add(row("kind", "MANAGED_GROUPS", "groups",
                    groups.stream().map(id -> row("id", String.valueOf(id), "name", groupNames.get(id))).toList(),
                    "allowedTypes", groups.isEmpty() ? List.of() : types,
                    "blockedReason", groups.isEmpty() ? "NO_MANAGED_GROUP" : null));
        }
        if (superAdmin()) scopes.add(row("kind", "ALL", "groups", List.of(), "allowedTypes", types, "blockedReason", null));
        return scopes;
    }

    /** Formal employment modes; an empty list means no current support qualification at all. */
    private List<ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode> employmentModes(Long actor) {
        try {
            var modes = ownership.availableReadModes(actor);
            return modes == null ? List.of() : modes;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private boolean supervisorCurrent(Long actor) {
        List<ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode> modes = employmentModes(actor);
        return modes.contains(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.MANAGED)
                || modes.contains(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.ALL);
    }

    private boolean selfEmployed(Long actor) {
        return employmentModes(actor).contains(ReadMode.PERSONAL);
    }

    /** §0.5: a supervisor with no owned group may not export; judged for the given actor, never the caller. */
    private boolean exportCapable(Long actor) {
        if (applicantSuperAdmin(actor)) return true;
        if (!groupsOf(actor).isEmpty()) return true;
        return !supervisorCurrent(actor);
    }

    /** Ordinary customer-service employment only buys the applicant's own summary. */
    private boolean employmentAllows(Long actor, TaskRow task) {
        if (!exportCapable(actor)) return false;
        boolean supervisor = supervisorCurrent(actor);
        String kind = text(readMap(task.scopeJson()).get("kind"));
        if ("ALL".equals(kind)) return applicantSuperAdmin(actor);
        if ("MANAGED_GROUPS".equals(kind)) return supervisor;
        return "SELF".equals(kind) && selfEmployed(actor) && ("SUMMARY".equals(task.taskType()) || supervisor);
    }

    private List<Type> allowedTypes(Long actor) {
        List<Type> types = new ArrayList<>();
        if (employmentModes(actor).isEmpty()) return types;
        if (owns(SUMMARY_PERMISSION)) types.add(Type.SUMMARY);
        if (supervisorCurrent(actor) && owns(DETAIL_PERMISSION)) {
            types.add(Type.CUSTOMER_DETAIL);
            types.add(Type.TRANSACTION_DETAIL);
        }
        return types;
    }

    private Scope resolveScope(Long actor, Object raw) {
        if (!(raw instanceof Map<?, ?> map)) throw new BizException(422, "EXPORT_REQUEST_INVALID");
        Map<String, Object> scope = toStringMap(map);
        String kind = text(scope.get("kind"));
        if (kind == null) throw new BizException(422, "EXPORT_REQUEST_INVALID");
        kind = kind.toUpperCase(Locale.ROOT);
        if (!Set.of("SELF", "MANAGED_GROUPS", "ALL").contains(kind)) throw new BizException(422, "EXPORT_REQUEST_INVALID");
        List<String> groupIds = strings(scope.get("groupIds"));
        if ((scope.containsKey("groupIds") && !(scope.get("groupIds") instanceof List<?>))
                || groupIds.stream().distinct().count() != groupIds.size()
                || groupIds.stream().anyMatch(id -> !id.matches("[1-9][0-9]{0,18}"))) {
            throw new BizException(422, "EXPORT_REQUEST_INVALID");
        }
        if (!"MANAGED_GROUPS".equals(kind) && !groupIds.isEmpty()) {
            throw new BizException(422, "EXPORT_REQUEST_INVALID");
        }
        if ("ALL".equals(kind) && !superAdmin()) throw new BizException(403, "PERMISSION_DENIED");
        if ("SELF".equals(kind) && !selfEmployed(actor)) throw new BizException(403, "PERMISSION_DENIED");
        if ("MANAGED_GROUPS".equals(kind)) {
            if (groupIds.isEmpty()) throw new BizException(422, "EXPORT_REQUEST_INVALID");
            if (!supervisorCurrent(actor)) throw new BizException(403, "PERMISSION_DENIED");
            Set<String> owned = ownedGroups().stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
            if (!owned.containsAll(groupIds)) throw new BizException(403, "PERMISSION_DENIED");
            List<Long> ids = groupIds.stream().map(Long::valueOf).toList();
            var names = groupNames(actor, ids);
            if (!names.keySet().containsAll(ids)) throw new BizException(409, "EXPORT_SCOPE_CHANGED");
            return new Scope(kind, groupIds, ids.stream().map(names::get).toList());
        }
        return new Scope(kind, groupIds, List.of());
    }

    private Map<Long, String> groupNames(Long actor, List<Long> groups) {
        if (groups.isEmpty()) return Map.of();
        return analyticsMapper.groupStamps(new ReadScope(actor, ReadMode.MANAGED, null, null), groups).stream()
                .collect(java.util.stream.Collectors.toMap(row -> row.id(), row -> row.name()));
    }

    private List<Long> ownedGroups() {
        Long actor = ownership.actorId();
        return actor == null ? List.of() : groupsOf(actor);
    }

    /** Supervisor-owned groups of one account, read with the same predicate the M analytics uses. */
    private List<Long> groupsOf(Long adminId) {
        try {
            var scope = new ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope(adminId,
                    ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.MANAGED, null, null);
            return new ArrayList<>(analyticsMapper.currentGrantedGroupIds(scope));
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private boolean scopeStillAllowed(Long actor, TaskRow task) {
        Map<String, Object> scope = readMap(task.scopeJson());
        String kind = text(scope.get("kind"));
        if (kind == null) return false;
        if ("SELF".equals(kind)) return task.requesterId().equals(actor) || superAdmin();
        if ("ALL".equals(kind)) return superAdmin();
        List<String> groupIds = strings(scope.get("groupIds"));
        Set<String> owned = ownedGroups().stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
        return owned.containsAll(groupIds);
    }

    /** Generation rechecks the original applicant's codes and employment. */
    private boolean applicantStillEligible(TaskRow task) {
        Long applicant = task.requesterId();
        Set<String> codes;
        try {
            codes = permissionCache.getPermissionCodes(applicant);
        } catch (RuntimeException ex) {
            return false;
        }
        boolean read = codes.contains("service_m1_read") || codes.contains("service_m3_read");
        boolean typed = "SUMMARY".equals(task.taskType())
                ? codes.contains(SUMMARY_PERMISSION)
                : codes.contains(DETAIL_PERMISSION);
        if (!read || !typed || isCompleteCustomerTask(task) && !applicantSuperAdmin(applicant)) return false;
        return employmentAllows(applicant, task);
    }

    /** Frozen groups and disclosed customers must still be readable by the original applicant. */
    private boolean applicantScopeOk(TaskRow task) {
        if (!applicantCustomersReadable(task)) return false;
        Long applicant = task.requesterId();
        Map<String, Object> scope = readMap(task.scopeJson());
        String kind = text(scope.get("kind"));
        if ("ALL".equals(kind)) return applicantSuperAdmin(applicant);
        if ("MANAGED_GROUPS".equals(kind)) {
            Set<String> owned = groupsOf(applicant).stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
            return owned.containsAll(strings(scope.get("groupIds")));
        }
        return true;
    }

    /** Same rule as SuperAdminAuthorization, applied to the applicant instead of the caller. */
    private boolean applicantSuperAdmin(Long applicant) {
        try {
            var admin = adminMapper.selectById(applicant);
            return admin != null && !Integer.valueOf(1).equals(admin.getIsDeleted())
                    && Integer.valueOf(1).equals(admin.getStatus())
                    && Integer.valueOf(1).equals(admin.getSuperAdmin());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Generation and download both recheck the original applicant's object rights. */
    private boolean applicantCustomersReadable(TaskRow task) {
        if ("SUMMARY".equals(task.taskType())) return true;
        List<Long> ids = readCustomerIds(task.disclosedCustomersJson());
        if (ids.isEmpty()) return true;
        try {
            Map<String, Object> scope = readMap(task.scopeJson());
            var original = new Scope(text(scope.get("kind")), strings(scope.get("groupIds")), List.of());
            return ownership.canReadCustomers(original.currentCustomerScopes(task.requesterId()), ids);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean disclosedCustomersAllowed(TaskRow task) {
        return task.requesterId().equals(ownership.actorId()) && applicantCustomersReadable(task);
    }

    // ---------- views and helpers ----------

    private Map<String, Object> taskView(TaskRow task, Long actor) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", String.valueOf(task.id()));
        out.put("requestId", task.requestId());
        out.put("version", task.version());
        out.put("type", task.taskType());
        if ("CUSTOMER_DETAIL".equals(task.taskType())) out.put("masking", isCompleteCustomerTask(task) ? "NONE" : "MASKED");
        out.put("requesterId", String.valueOf(task.requesterId()));
        out.put("scope", task.scopeJson() == null ? null : readMap(task.scopeJson()));
        out.put("window", task.windowJson() == null ? null : readMap(task.windowJson()));
        out.put("status", effectiveStatus(task));
        out.put("reasonCodes", outwardReason(task.generationError()));
        out.put("requestedAt", instant(task.createdAt()));
        out.put("approvedAt", task.approvedAt() == null ? null : instant(task.approvedAt()));
        out.put("reviewerId", task.reviewerId() == null ? null : String.valueOf(task.reviewerId()));
        out.put("rowCount", task.rowCount());
        out.put("restrictedHistoryRows", task.restrictedRows());
        boolean self = task.requesterId().equals(actor);
        out.put("canDownload", "READY".equals(effectiveStatus(task)) && self && readCode() && ownsType(task.taskType(), actor)
                && (!isCompleteCustomerTask(task) || superAdmin())
                && employmentAllows(actor, task) && scopeStillAllowed(actor, task)
                && disclosedCustomersAllowed(task));
        return out;
    }

    private List<String> laneTypes() {
        List<String> types = new ArrayList<>();
        if (owns(SUMMARY_PERMISSION)) types.add("SUMMARY");
        if (owns(DETAIL_PERMISSION)) {
            types.add("CUSTOMER_DETAIL");
            types.add("TRANSACTION_DETAIL");
        }
        return types;
    }

    private static final int ACCESS_NONE = 0;
    private static final int ACCESS_MINIMAL = 1;
    private static final int ACCESS_FULL = 2;

    /** One current-access decision shared by the detail shape and the command (ExportTask) shape. */
    private int accessLevel(Long actor, TaskRow task) {
        if (!readCode()) return ACCESS_NONE;
        if (task.requesterId().equals(actor) && ownsType(task.taskType(), actor)) {
            return employmentAllows(actor, task) && scopeStillAllowed(actor, task) ? ACCESS_FULL : ACCESS_MINIMAL;
        }
        return ACCESS_NONE;
    }

    private Map<String, Object> detailView(Long actor, TaskRow task) {
        int level = accessLevel(actor, task);
        if (level == ACCESS_NONE) throw new BizException(404, "EXPORT_TASK_NOT_FOUND");
        if (level == ACCESS_MINIMAL) {
            Map<String, Object> minimal = new LinkedHashMap<>(minimalView(task));
            minimal.put("requestReason", task.requestReason());
            minimal.put("columns", null);
            minimal.put("coverage", null);
            minimal.put("scopeSummary", null);
            minimal.put("decisionReason", null);
            return minimal;
        }
        Map<String, Object> out = identifiedTaskView(task, actor);
        out.put("requestReason", task.requestReason());
        out.put("columns", frozenColumnLabels(task, readList(task.columnsJson())));
        out.put("coverage", readMap(task.coverageJson()));
        out.put("scopeSummary", scopeSummary(task));
        out.put("decisionReason", task.decisionReason());
        return out;
    }

    /** §4.2 ExportTask: command replies never carry the detail-only keys. */
    private Map<String, Object> commandView(Long actor, TaskRow task) {
        int level = accessLevel(actor, task);
        if (level == ACCESS_NONE) throw new BizException(404, "EXPORT_TASK_NOT_FOUND");
        return level == ACCESS_MINIMAL ? minimalView(task) : identifiedTaskView(task, actor);
    }

    private Map<String, Object> identifiedTaskView(TaskRow task, Long actor) {
        Map<String, Object> out = taskView(task, actor);
        Long requester = task.requesterId();
        Long reviewer = task.reviewerId();
        Map<Long, String> names = adminDisplayNames.actorNamesByIds(
                reviewer == null ? List.of(requester) : List.of(requester, reviewer));
        out.put("requesterName", names.get(requester));
        out.put("requesterRole", adminRoles.resolveForAdmin(requester));
        out.put("reviewerName", reviewer == null ? null : names.get(reviewer));
        return out;
    }

    private Map<String, Object> minimalView(TaskRow task) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", String.valueOf(task.id()));
        out.put("requestId", task.requestId());
        out.put("version", task.version());
        out.put("type", task.taskType());
        if ("CUSTOMER_DETAIL".equals(task.taskType())) out.put("masking", isCompleteCustomerTask(task) ? "NONE" : "MASKED");
        out.put("requesterId", String.valueOf(task.requesterId()));
        out.put("scope", null);
        out.put("window", null);
        out.put("status", effectiveStatus(task));
        out.put("reasonCodes", List.of());
        out.put("requestedAt", instant(task.createdAt()));
        out.put("approvedAt", task.approvedAt() == null ? null : instant(task.approvedAt()));
        out.put("reviewerId", null);
        out.put("rowCount", null);
        out.put("restrictedHistoryRows", null);
        out.put("canDownload", false);
        return out;
    }

    private Map<String, Object> projectBatch(Long actor, String requestId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TaskRow task : mapper.listByRequest(requestId)) {
            if (!readCode() || !ownsType(task.taskType(), actor)) continue;
            items.add(commandView(actor, task));
        }
        return row("requestId", requestId, "items", items);
    }

    private static boolean isCompleteCustomerTask(TaskRow task) {
        return "CUSTOMER_DETAIL".equals(task.taskType()) && task.previewVersion() != null
                && (task.previewVersion().startsWith(COMPLETE_CUSTOMER_VERSION)
                        || task.previewVersion().startsWith(BOOKED_COMPLETE_CUSTOMER_VERSION));
    }

    private static List<String> outwardReason(String error) {
        if (error == null) return List.of();
        return switch (error) {
            case "EXPORT_GENERATION_FAILED", "EXPORT_SOURCE_UNAVAILABLE", "EXPORT_SCOPE_CHANGED",
                 "EXPORT_APPLICANT_INELIGIBLE", "PERMISSION_DENIED" -> List.of(error);
            default -> List.of("EXPORT_GENERATION_FAILED");
        };
    }

    private String scopeSummary(TaskRow task) {
        Map<String, Object> scope = readMap(task.scopeJson());
        String kind = text(scope.get("kind"));
        String month = text(readMap(task.windowJson()).get("month"));
        return kind + (month == null ? "" : " · " + month);
    }

    private Map<String, Object> windowView(Window window) {
        return row("definitionVersion", window.definitionVersion(), "sourceVersion", window.sourceVersion(),
                "sourceScopeVersion", window.sourceScopeVersion(), "month", window.month(), "basis", window.basis(), "from", window.from(), "to", window.to(),
                "asOf", window.asOf(), "businessZone", window.businessZone());
    }

    private void audit(String action, TaskRow task, Long actor, String reason, Map<String, Object> detail) {
        audit(action, task, actor, reason, detail, "SUCCESS");
    }

    private void audit(String action, TaskRow task, Long actor, String reason, Map<String, Object> detail, String result) {
        writeAudit(action, task, actor, "ADMIN", reason, detail, result);
    }

    private void writeAudit(String action, TaskRow task, Long actor, String actorType, String reason,
                            Map<String, Object> detail, String result) {
        Map<String, Object> payload = new LinkedHashMap<>(detail);
        payload.put("reason", reason);
        payload.put("resourceId", String.valueOf(task.id()));
        payload.put("requestId", task.requestId());
        payload.put("type", task.taskType());
        if ("CUSTOMER_DETAIL".equals(task.taskType())) payload.put("masked", !isCompleteCustomerTask(task));
        auditLog.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("SUPPORT_PERFORMANCE_EXPORT")
                .resourceId(String.valueOf(task.id()))
                .bizNo(task.requestId())
                .actorType(actorType)
                .actorId(actor)
                .actorUsername("SYSTEM".equals(actorType) ? "system" : null)
                .result(result)
                .detail(payload)
                .build());
    }

    private TaskRow required(Long taskId) {
        if (taskId == null || taskId <= 0) throw new BizException(400, "EXPORT_REQUEST_INVALID");
        TaskRow task = mapper.findTask(taskId);
        if (task == null) throw new BizException(404, "EXPORT_TASK_NOT_FOUND");
        return task;
    }

    public void auditDenial(String action, Long task, BizException failure) {
        auditLog.record(AuditLogWriteRequest.builder()
                .action("M_PERFORMANCE_EXPORT_" + action + "_DENIED")
                .resourceType("SUPPORT_PERFORMANCE_EXPORT").resourceId(task == null ? "BATCH" : String.valueOf(task))
                .actorType("ADMIN").actorId(actorId()).result("DENIED")
                .detail(row("code", failure.getCode(), "reason", failure.getMessage())).build());
    }

    private Long actorId() {
        Long actor = ownership.actorId();
        if (actor == null || actor <= 0) throw new BizException(401, "ADMIN_AUTH_REQUIRED");
        return actor;
    }

    private void requireKey(String key) {
        if (!StringUtils.hasText(key) || key.trim().length() < 8 || key.trim().length() > 128) {
            throw new BizException(422, "EXPORT_IDEMPOTENCY_KEY_INVALID");
        }
    }

    private void requireExactKey(String scope, String key) {
        var record = commandRecords.selectCurrent(scope, key.trim());
        if (record != null && !key.trim().equals(record.getIdempotencyKey())) {
            throw new BizException(409, "EXPORT_IDEMPOTENCY_CONFLICT");
        }
    }

    private static Map<?, ?> writeCommand(Supplier<Map<?, ?>> command) {
        try {
            return command.get();
        } catch (BizException failure) {
            if ("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH".equals(failure.getMessage())
                    || "IDEMPOTENCY_KEY_CONFLICT".equals(failure.getMessage())) {
                throw new BizException(409, "EXPORT_IDEMPOTENCY_CONFLICT");
            }
            throw failure;
        }
    }

    private static String reasonText(Object value) {
        String reason = value instanceof String input ? input : null;
        if (reason == null || reason.isBlank()) throw new BizException(422, "EXPORT_REASON_INVALID");
        return reason.strip();
    }

    private int minReasonChars() {
        return Math.max(MIN_REASON_CHARS, reasonPolicy.reasonMinChars());
    }

    private void validateReason(String reason) {
        int visible = ffdd.opsconsole.platform.application.A2RuntimePolicy.visibleCodePointCount(reason);
        if (visible < minReasonChars() || visible > MAX_REASON_CHARS || reason.getBytes(StandardCharsets.UTF_8).length > 65_535) {
            throw new BizException(422, "EXPORT_REASON_INVALID");
        }
    }

    private static List<Type> types(Object raw) {
        List<String> names = raw instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
        if (names.isEmpty()) throw new BizException(422, "EXPORT_REQUEST_INVALID");
        List<Type> types = new ArrayList<>();
        for (String name : names) {
            try {
                Type type = Type.valueOf(name.trim().toUpperCase(Locale.ROOT));
                if (types.contains(type)) throw new BizException(422, "EXPORT_REQUEST_INVALID");
                types.add(type);
            } catch (IllegalArgumentException ex) {
                throw new BizException(422, "EXPORT_REQUEST_INVALID");
            }
        }
        return types;
    }

    private static int limit(Type type) {
        return switch (type) {
            case SUMMARY -> SUMMARY_LIMIT;
            case CUSTOMER_DETAIL -> CUSTOMER_DETAIL_LIMIT;
            case TRANSACTION_DETAIL -> TRANSACTION_DETAIL_LIMIT;
        };
    }

    private static List<String> append(List<String> reasons, String... extra) {
        List<String> out = new ArrayList<>(reasons);
        for (String value : extra) if (!out.contains(value)) out.add(value);
        return out;
    }

    private Map<String, Object> coverageMap(Coverage coverage) {
        if (coverage == null) return null;
        return row("status", coverage.status().name(), "reasonCodes", coverage.reasons());
    }

    private Coverage coverageFrom(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return null;
        String status = text(raw.get("status"));
        try {
            return new Coverage(Status.valueOf(status == null ? "UNKNOWN" : status), strings(raw.get("reasonCodes")));
        } catch (IllegalArgumentException ex) {
            return new Coverage(Status.UNKNOWN, strings(raw.get("reasonCodes")));
        }
    }

    private static String instant(LocalDateTime value) {
        if (value == null) return null;
        return value.atZone(StorageTime.ZONE).toInstant().toString();
    }

    private String clip(String value) {
        return value.length() <= 200 ? value : value.substring(0, 200);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static List<String> strings(Object value) {
        return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    private static Map<String, Object> toStringMap(Map<?, ?> value) {
        Map<String, Object> out = new LinkedHashMap<>();
        value.forEach((key, item) -> out.put(String.valueOf(key), item));
        return out;
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return out;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("EXPORT_JSON_SERIALIZE_FAILED", ex);
        }
    }

    private Map<String, Object> readMap(String value) {
        if (value == null || value.isBlank()) return Map.of();
        try {
            Object parsed = json.readValue(value, Object.class);
            return parsed instanceof Map<?, ?> map ? toStringMap(map) : Map.of();
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<String> readList(String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            Object parsed = json.readValue(value, Object.class);
            return parsed instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> readRows(String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            Object parsed = json.readValue(value, Object.class);
            if (!(parsed instanceof List<?> list)) return List.of();
            List<Map<String, String>> rows = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) continue;
                Map<String, String> row = new LinkedHashMap<>();
                map.forEach((key, field) -> row.put(String.valueOf(key), field == null ? null : String.valueOf(field)));
                rows.add(row);
            }
            return rows;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<Long> readCustomerIds(String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            Object parsed = json.readValue(value, Object.class);
            List<Long> ids = new ArrayList<>();
            if (parsed instanceof List<?> list) {
                for (Object item : list) {
                    try {
                        ids.add(Long.valueOf(String.valueOf(item)));
                    } catch (NumberFormatException ignored) {
                        // Skip non-numeric identifiers; the fact source owns their shape.
                    }
                }
            }
            return ids;
        } catch (Exception ex) {
            return List.of();
        }
    }
}
