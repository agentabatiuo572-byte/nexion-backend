package ffdd.opsconsole.team.application;

import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.ExportMaskingAuthorization;
import ffdd.opsconsole.team.dto.F5CommissionAnomalyConfigRequest;
import ffdd.opsconsole.team.dto.F5CommissionExportPayload;
import ffdd.opsconsole.team.dto.F5CommissionExportRequest;
import ffdd.opsconsole.team.dto.F5CommissionQuery;
import ffdd.opsconsole.team.dto.F5CommissionReissueRequest;
import ffdd.opsconsole.team.dto.F5CommissionReverseRequest;
import ffdd.opsconsole.team.dto.F5CommissionSuspensionRequest;
import ffdd.opsconsole.team.mapper.F5CommissionMapper;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class F5CommissionService {
    @Autowired
    private ExportMaskingAuthorization exportMaskingAuthorization;

    public static final Set<String> KINDS =
            Set.of("network", "binary", "peer", "cultivation", "leadership", "genesis", "direct_purchase", "direct_device_earning", VRankSalaryService.KIND);
    public static final List<String> SUSPENDABLE_KINDS = KINDS.stream()
            .filter(kind -> !VRankSalaryService.KIND.equals(kind)).sorted().toList();
    private static final Set<String> STATUSES =
            Set.of("cooling", "unlocked", "withdrawn", "reversed", "frozen", "rejected", "recovery_pending");
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int EXPORT_PAGE_SIZE = 1000;
    private static final long EXPORT_MAX_ROWS = 50_000L;
    private static final int EXPORT_MAX_BYTES = 10 * 1024 * 1024;
    private static final String EXPORT_SCOPE = "F5_COMMISSION_EXPORT";
    private static final String ANOMALY_SIGMA_KEY = "commission/anomaly-sigma";
    private static final String LAYER_RATIO_KEY = "commission/layer-ratio-anomaly-pct";
    private static final String COOLING_DAYS_KEY = "commission/cooling-days";

    private final F5CommissionMapper mapper;
    private final PlatformConfigFacade configFacade;
    private final TreasuryCoverageFacade coverageFacade;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final AuditLogService auditLogService;
    private final EventOutboxService eventOutboxService;
    private final AdminIdempotencyService idempotencyService;
    private final org.springframework.beans.factory.ObjectProvider<DirectReferralService> directReferrals;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotCommissionReads robotReads;

    public ApiResult<Map<String, Object>> overview(F5CommissionQuery query) {
        return overview(query, false);
    }

    public ApiResult<Map<String, Object>> overview(F5CommissionQuery query, boolean includeRobots) {
        NormalizedQuery normalized = normalizeQuery(query);
        List<Map<String, Object>> rows = mapper.queryEvents(
                normalized.kind(), normalized.currency(), normalized.userId(), normalized.status(),
                normalized.cohort(), normalized.cursor(), normalized.limit() + 1, null);
        long robotTotal = 0;
        if (includeRobots && robotReads != null) {
            var both = new java.util.ArrayList<>(rows);
            for (var robot : robotReads.page(normalized.kind(), normalized.currency(), normalized.userId(),
                    normalized.status(), normalized.cohort(), normalized.cursor(), normalized.limit() + 1)) {
                robot.put("robot", true);
                both.add(robot);
            }
            both.sort(java.util.Comparator.<Map<String, Object>, Long>comparing(row -> longValue(row.get("eventId"))).reversed());
            rows = both;
            robotTotal = robotReads.count(normalized.kind(), normalized.currency(), normalized.userId(),
                    normalized.status(), normalized.cohort());
        }
        boolean hasNext = rows.size() > normalized.limit();
        List<Map<String, Object>> items = rows.stream().limit(normalized.limit()).map(this::eventView).toList();
        Long nextCursor = hasNext && !items.isEmpty()
                ? longValue(items.get(items.size() - 1).get("eventId"))
                : null;
        long total = robotTotal + mapper.countEvents(
                normalized.kind(), normalized.currency(), normalized.userId(), normalized.status(), normalized.cohort());
        List<Map<String, Object>> sample = mapper.queryExportEvents(null, null, null, null, null, null, 200);
        AnomalySnapshot anomalySnapshot = anomalyViews(sample);
        List<Map<String, Object>> anomalies = anomalySnapshot.anomalies();
        List<Map<String, Object>> kindAggregates = mapper.aggregateCommissionKinds();
        List<Map<String, Object>> statusAggregates = mapper.aggregateCommissionStatuses();
        if (kindAggregates == null || statusAggregates == null) {
            throw new BizException(500, "F5_COMMISSION_AGGREGATE_UNAVAILABLE");
        }
        if (mapper.unknownCommissionKindCount() > 0) {
            throw new BizException(500, "F5_COMMISSION_KIND_UNKNOWN");
        }
        if (kindAggregates.stream().anyMatch(row -> !KINDS.contains(text(row.get("kind"))))) {
            throw new BizException(500, "F5_COMMISSION_KIND_UNKNOWN");
        }
        if (java.util.stream.Stream.concat(kindAggregates.stream(), statusAggregates.stream())
                .anyMatch(row -> !Set.of("USDT", "UVT").contains(text(row.get("currency")).toUpperCase(Locale.ROOT)))) {
            throw new BizException(500, "F5_COMMISSION_CURRENCY_UNKNOWN");
        }
        if (statusAggregates.stream().anyMatch(row -> !STATUSES.contains(text(row.get("status"))))) {
            throw new BizException(500, "F5_COMMISSION_STATUS_UNKNOWN");
        }
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "F5");
        response.put("summary", summary(kindAggregates, statusAggregates));
        response.put("commissionKinds", kindSummary(kindAggregates));
        response.put("suspendableKinds", SUSPENDABLE_KINDS);
        response.put("commissionFilters", List.of(
                Map.of("key", "all", "label", "全部状态"),
                Map.of("key", "cooling", "label", "冷却计提"),
                Map.of("key", "unlocked", "label", "已解锁可提"),
                Map.of("key", "withdrawn", "label", "已提现"),
                Map.of("key", "reversed", "label", "已撤销"),
                Map.of("key", "frozen", "label", "已冻结"),
                Map.of("key", "rejected", "label", "已拒绝"),
                Map.of("key", "recovery_pending", "label", "待追回")));
        response.put("commissionEvents", items);
        response.put("items", items);
        var direct=directReferrals==null?null:directReferrals.getIfAvailable();
        var waiting=direct==null||normalized.status()!=null&&!normalized.status().equals("waiting_calculation")?List.<Map<String,Object>>of():direct.pendingForOps(normalized.kind(),normalized.userId(),normalized.cohort());
        response.put("pendingCalculations",waiting);response.put("pendingCalculationCount",waiting.size());
        response.put("nextCursor", nextCursor == null ? "" : String.valueOf(nextCursor));
        response.put("total", total);
        response.put("pagination", linked(
                "mode", "server-cursor",
                "defaultWindow", "全量游标",
                "defaultPageSize", DEFAULT_LIMIT,
                "pageSize", normalized.limit(),
                "maxPageSize", MAX_LIMIT,
                "requestCursor", normalized.cursor() == null ? "" : String.valueOf(normalized.cursor()),
                "nextCursor", nextCursor == null ? "" : String.valueOf(nextCursor),
                "total", total));
        response.put("anomalies", anomalies);
        response.put("layerRatioComparisons", anomalySnapshot.layerRatioComparisons());
        response.put("coolingPolicy", coolingPolicy());
        response.put("operationHistory", mapper.recentOperations(50));
        response.put("activeSuspensions", mapper.activeSuspensions(100));
        response.put("statusDistribution", statusDistribution(statusAggregates));
        response.put("recentAuditFeed", recentAudit(sample));
        response.put("configValues", linked(
                "commissionAnomalySigma", anomalySigma().toPlainString(),
                "layerRatioAnomalyPct", layerRatioThreshold().toPlainString(),
                "commissionCoolingDays", String.valueOf(coolingDays()),
                "F.commission.anomalyThreshold",
                "{\"commissionAnomalySigma\":" + anomalySigma().toPlainString()
                        + ",\"layerRatioAnomalyPct\":" + layerRatioThreshold().toPlainString() + "}"));
        response.put("commissionPolicy", Map.of(
                "coolingAuthority", COOLING_DAYS_KEY,
                "coolingKinds", List.of("network", "binary", "direct_purchase", "direct_device_earning"),
                "directCoolingAuthority", "/api/config/commission/direct-referral",
                "immediateKinds", List.of("peer", "cultivation", "leadership", "genesis", VRankSalaryService.KIND)));
        response.put("guardrails", List.of(
                "F5 writes require Idempotency-Key and an 8-200 character reason",
                "reissue is fail-closed on an unavailable or below-redline B1 snapshot",
                "reverse uses a status CAS and a server-validated refund/evidence reference",
                "D4 ledger, A2 audit and A4 admin event share one transaction"));
        response.put("coverage", linked(
                "coverageRatio", coverage.coverageRatio(),
                "redlinePct", coverage.redlinePct(),
                "reliable", coverage.reliable()));
        response.put("sources", List.of(
                "nx_commission_event",
                "nx_commission_operation",
                "nx_commission_user_suspension",
                "nx_wallet_ledger",
                "nx_event_outbox"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> pricePendingPauses(F5CommissionQuery query) {
        NormalizedQuery filter = normalizeQuery(query);
        var rows = directReferrals.getObject().pricePendingPauses(
                filter.kind(), filter.userId(), filter.cohort(), filter.cursor(), filter.limit() + 1);
        var items = rows.stream().limit(filter.limit()).map(raw -> {
            var group = new LinkedHashMap<>(raw);
            group.put("ts", storageMillis(raw.get("ts")));
            group.put("releaseAt", storageMillis(raw.get("releaseAt")));
            return group;
        }).toList();
        String nextCursor = rows.size() > filter.limit() ? text(items.get(items.size() - 1).get("groupId")) : "";
        return ApiResult.ok(linked("items", items, "nextCursor", nextCursor));
    }

    public ApiResult<Map<String, Object>> commission(String commissionId) {
        Long id = parseEventId(commissionId);
        if (robotReads != null && RobotCommissionReads.reservedId(id)) {
            var robot = robotReads.detail(id);
            if (robot == null) return ApiResult.fail(404, "COMMISSION_EVENT_NOT_FOUND");
            robot.put("robot", true);
            return ApiResult.ok(eventView(robot));
        }
        Long eventId = id;
        List<Map<String, Object>> rows = mapper.queryEvents(
                null, null, null, null, null, null, 1, eventId);
        if (rows == null || rows.isEmpty()) {
            return ApiResult.fail(404, "COMMISSION_EVENT_NOT_FOUND");
        }
        Map<String, Object> event = eventView(rows.get(0));
        if (VRankSalaryService.KIND.equals(event.get("kind")) && "recovery_pending".equals(event.get("status"))) {
            BigDecimal recovered = mapper.recoveredSalaryAmount(eventId, longValue(event.get("userId")));
            event.put("recoveredAmount", recovered);
            event.put("pendingRecoveryAmount", decimal(event.get("amount")).subtract(recovered));
        }
        return ApiResult.ok(event);
    }

    /**
     * Produces the requested artifact from the canonical database query. The caller's
     * cursor/limit are intentionally absent: paging is controlled here until every matching row
     * has been read or a hard safety bound is reached.
     */
    public F5CommissionExportPayload export(
            String idempotencyKey, F5CommissionExportRequest request, String authenticatedOperator) {
        long actorId = exportActorId();
        boolean masked = request == null || !Boolean.FALSE.equals(request.masked());
        if (!masked) exportMaskingAuthorization.requireComplete();
        NormalizedQuery query = normalizeQuery(new F5CommissionQuery(
                request == null ? null : request.kind(),
                request == null ? null : request.currency(),
                exportUserId(request == null ? null : request.userId()),
                request == null ? null : request.status(),
                request == null ? null : request.cohort(),
                null,
                EXPORT_PAGE_SIZE));
        String normalizedReason = reason(request == null ? null : request.reason());
        String operator = operator(authenticatedOperator);
        // The reason is immutable audit metadata, not export selection.  Keep the execution
        // identity aligned with the PC retry key so an uncertain response can replay its exact
        // artifact even if the operator clarifies the displayed reason before retrying.
        String requestHash = requestHash(
                masked ? "export" : "export:unmasked:" + actorId,
                Objects.toString(query.kind(), ""), Objects.toString(query.currency(), ""),
                Objects.toString(query.userId(), ""), Objects.toString(query.status(), ""),
                Objects.toString(query.cohort(), ""));
        F5CommissionExportPayload payload = idempotencyService.execute(
                EXPORT_SCOPE, idempotencyKey, requestHash,
                F5CommissionExportPayload.class,
                () -> exportInternal(query, normalizedReason, operator, masked));
        if (masked != !Boolean.FALSE.equals(payload.masked())) {
            throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        requireExportOwner(idempotencyService.activeReceipt(EXPORT_SCOPE, idempotencyKey), payload, actorId);
        return payload;
    }

    public F5CommissionExportPayload originalExport(String idempotencyKey) {
        long actorId = exportActorId();
        var receipt = idempotencyService.activeReceipt(EXPORT_SCOPE, idempotencyKey);
        if (receipt == null) throw new BizException(404, "F5_EXPORT_ORIGINAL_NOT_AVAILABLE");
        var payload = idempotencyService.replayActiveSuccess(
                EXPORT_SCOPE, idempotencyKey, receipt.requestHash(), F5CommissionExportPayload.class);
        requireExportOwner(receipt, payload, actorId);
        if (Boolean.FALSE.equals(payload.masked())) exportMaskingAuthorization.requireComplete();
        return payload;
    }

    private static long exportActorId() {
        String actor = AdminActorResolver.subjectId();
        if (actor == null) throw new BizException(403, "ADMIN_PERMISSION_DENIED");
        return Long.parseLong(actor);
    }

    private void requireExportOwner(AdminIdempotencyService.ActiveReceipt receipt,
                                    F5CommissionExportPayload payload, long actorId) {
        if (receipt == null || payload == null
                || !auditLogService.isF5ExportOwner(receipt.recordId(), payload.exportId(), actorId)) {
            throw new BizException(404, "F5_EXPORT_ORIGINAL_NOT_AVAILABLE");
        }
    }

    private F5CommissionExportPayload exportInternal(
            NormalizedQuery query, String reason, String operator, boolean masked) {
        long expectedRows = mapper.countEvents(
                query.kind(), query.currency(), query.userId(), query.status(), query.cohort());
        if (expectedRows < 0) {
            throw new BizException(500, "F5_EXPORT_COUNT_INVALID");
        }
        if (expectedRows > EXPORT_MAX_ROWS) {
            throw new BizException(413, "F5_EXPORT_ROW_LIMIT_EXCEEDED");
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(
                EXPORT_MAX_BYTES, 256L + expectedRows * 160L));
        output.writeBytes(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
        writeCsvLine(output, List.of(
                "commissionId", "eventId", "user", "kind", "currency", "amount",
                "sourceUser", "layer", "status", "settledAt", "sourceRef", "settlementNo",
                "salaryMonth", "salaryRank", "claimNo", "claimedAt"));
        long written = 0L;
        Long cursor = null;
        while (written < expectedRows) {
            List<Map<String, Object>> page = mapper.queryExportEvents(
                    query.kind(), query.currency(), query.userId(), query.status(), query.cohort(),
                    cursor, EXPORT_PAGE_SIZE);
            if (page == null || page.isEmpty()) {
                throw new BizException(409, "F5_EXPORT_SOURCE_CHANGED_RETRY");
            }
            if (page.size() > EXPORT_PAGE_SIZE) {
                throw new BizException(500, "F5_EXPORT_PAGE_BOUNDARY_INVALID");
            }
            Long previousCursor = cursor;
            for (Map<String, Object> row : page) {
                Long eventId = longValue(row.get("eventId"));
                if (eventId == null || eventId <= 0 || (cursor != null && eventId >= cursor)) {
                    throw new BizException(500, "F5_EXPORT_CURSOR_INVALID");
                }
                String commissionId = text(row.get("commissionId"));
                Long userId = longValue(row.get("userId"));
                String kind = text(row.get("kind")).toLowerCase(Locale.ROOT);
                String currency = text(row.get("currency")).toUpperCase(Locale.ROOT);
                String status = text(row.get("status")).toLowerCase(Locale.ROOT);
                if (!commissionId.equals("CM-" + eventId)
                        || userId == null || userId <= 0
                        || !KINDS.contains(kind)
                        || !Set.of("USDT", "UVT").contains(currency)
                        || !STATUSES.contains(status)
                        || row.get("amount") == null || decimal(row.get("amount")).signum() < 0) {
                    throw new BizException(500, "F5_EXPORT_ROW_INVALID");
                }
                writeCsvLine(output, List.of(
                        commissionId,
                        eventId.toString(),
                        exportUserNo(userId, masked),
                        kind,
                        currency,
                        decimal(row.get("amount")).stripTrailingZeros().toPlainString(),
                        exportUserNo(longValue(row.get("sourceUserId")), masked),
                        Objects.toString(row.get("layer"), ""),
                        status,
                        text(row.get("settledAt")), text(row.get("orderNo")), text(row.get("settlementNo")),
                        text(row.get("salaryMonth")), text(row.get("salaryRank")), text(row.get("claimNo")),
                        Objects.toString(salaryClaimedAt(row), "")));
                cursor = eventId;
                written++;
                if (written > expectedRows || written > EXPORT_MAX_ROWS) {
                    throw new BizException(409, "F5_EXPORT_SOURCE_CHANGED_RETRY");
                }
                if (output.size() > EXPORT_MAX_BYTES) {
                    throw new BizException(413, "F5_EXPORT_SIZE_LIMIT_EXCEEDED");
                }
            }
            if (Objects.equals(previousCursor, cursor)) {
                throw new BizException(500, "F5_EXPORT_CURSOR_STALLED");
            }
        }
        if (written != expectedRows) {
            throw new BizException(409, "F5_EXPORT_SOURCE_CHANGED_RETRY");
        }

        byte[] content = output.toByteArray();
        String digest = sha256(content);
        String exportId = "F5-CSV-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String filename = "f5-commissions-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneOffset.UTC).format(Instant.now()) + ".csv";
        Map<String, Object> detail = linked(
                "reason", reason,
                "filters", linked(
                        "kind", query.kind(), "currency", query.currency(), "userId", query.userId(),
                        "status", query.status(), "cohort", query.cohort()),
                "rowCount", written,
                "byteSize", content.length,
                "sha256", digest,
                "redacted", masked);
        Map<String, Object> auditDetail = new LinkedHashMap<>(detail);
        auditDetail.put("masked", masked);
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("F5_COMMISSION_CSV_EXPORTED")
                .resourceType("COMMISSION_EXPORT")
                .resourceId(exportId)
                .bizNo(exportId)
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(auditDetail)
                .build());
        eventOutboxService.publish("ADMIN_COMMISSION_EXPORT", exportId, "admin.commission_exported", detail);
        return new F5CommissionExportPayload(exportId, filename, written, content.length, digest, content, masked);
    }

    private void writeCsvLine(ByteArrayOutputStream output, List<String> values) {
        String line = values.stream().map(this::csvCell).collect(java.util.stream.Collectors.joining(",")) + "\r\n";
        output.writeBytes(line.getBytes(StandardCharsets.UTF_8));
    }

    private String csvCell(String value) {
        String safe = value == null ? "" : value.replace("\r", " ").replace("\n", " ");
        if (!safe.isEmpty() && "=+-@".indexOf(safe.charAt(0)) >= 0) safe = "'" + safe;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private String exportUserNo(Long value, boolean masked) {
        if (value == null) return "";
        String raw = value.toString();
        return masked ? "U***" + raw.substring(Math.max(0, raw.length() - 4))
                : "U" + "0".repeat(Math.max(0, 8 - raw.length())) + raw;
    }

    private Long exportUserId(String value) {
        if (!StringUtils.hasText(value)) return null;
        String normalized = value.trim();
        if (!normalized.matches("^[1-9]\\d{0,18}$")) {
            throw new IllegalArgumentException("COMMISSION_USER_ID_INVALID");
        }
        try {
            long parsed = Long.parseLong(normalized);
            if (parsed > 0) return parsed;
        } catch (NumberFormatException ignored) {
            // converted to a stable validation error below
        }
        throw new IllegalArgumentException("COMMISSION_USER_ID_INVALID");
    }

    private String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public ApiResult<Map<String, Object>> anomalies(String type, Long cursor) {
        AnomalySnapshot snapshot = anomalyViews(
                mapper.queryExportEvents(null, null, null, null, null, cursor, 200));
        List<Map<String, Object>> anomalies = snapshot.anomalies();
        if (StringUtils.hasText(type)) {
            String expected = type.trim().toLowerCase(Locale.ROOT);
            anomalies = anomalies.stream()
                    .filter(row -> expected.equals(String.valueOf(row.get("type")).toLowerCase(Locale.ROOT)))
                    .toList();
        }
        return ApiResult.ok(linked("items", anomalies, "nextCursor", "",
                "layerRatioComparisons", snapshot.layerRatioComparisons()));
    }

    public ApiResult<Map<String, Object>> reverse(
            String commissionId, String idempotencyKey, F5CommissionReverseRequest request) {
        ApiResult<Map<String, Object>> denied = requireApprovedReplay();
        if (denied != null) return denied;
        Long eventId = eventId(commissionId);
        String reason = reason(request == null ? null : request.reason());
        String refundRef = requireText(request == null ? null : request.refundRef(), "REFUND_REF_REQUIRED");
        String operator = operator(request == null ? null : request.operator());
        String hash = requestHash("reverse", commissionId, refundRef, reason);
        return executeIdempotent("F5_COMMISSION_REVERSE", idempotencyKey, hash,
                () -> reverseInternal(eventId, commissionId, refundRef, reason, operator, idempotencyKey));
    }

    public ApiResult<Map<String, Object>> reissue(
            String idempotencyKey, F5CommissionReissueRequest request) {
        ApiResult<Map<String, Object>> denied = requireApprovedReplay();
        if (denied != null) return denied;
        String reason = reason(request == null ? null : request.reason());
        String operator = operator(request == null ? null : request.operator());
        List<Long> eventIds = normalizeCommissionIds(request == null ? null : request.commissionIds());
        String hash = requestHash("reissue", eventIds.toString(), reason);
        return executeIdempotent("F5_COMMISSION_REISSUE", idempotencyKey, hash,
                () -> reissueInternal(eventIds, reason, operator, idempotencyKey));
    }

    public ApiResult<Map<String, Object>> suspend(
            Long userId, String idempotencyKey, F5CommissionSuspensionRequest request) {
        ApiResult<Map<String, Object>> denied = requireApprovedReplay();
        if (denied != null) return denied;
        if (userId == null || userId <= 0) {
            return ApiResult.fail(422, "USER_ID_INVALID");
        }
        String reason = reason(request == null ? null : request.reason());
        String operator = operator(request == null ? null : request.operator());
        List<String> kinds = normalizeKinds(request == null ? null : request.kinds());
        boolean suspended = request == null || request.suspended() == null || request.suspended();
        String hash = requestHash("suspension", userId.toString(), kinds.toString(), String.valueOf(suspended), reason);
        return executeIdempotent("F5_COMMISSION_SUSPENSION", idempotencyKey, hash,
                () -> suspensionInternal(userId, kinds, suspended, reason, operator, idempotencyKey));
    }

    /** F5 reverse/reissue/suspension mutate commission entitlements and may run only from an approved A2 replay. */
    private ApiResult<Map<String, Object>> requireApprovedReplay() {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        return null;
    }

    public ApiResult<Map<String, Object>> updateAnomalyConfig(
            String idempotencyKey, F5CommissionAnomalyConfigRequest request) {
        String reason = reason(request == null ? null : request.reason());
        String operator = operator(request == null ? null : request.operator());
        BigDecimal sigma = request == null ? null : request.commissionAnomalySigma();
        BigDecimal layerRatio = request == null ? null : request.layerRatioAnomalyPct();
        if (sigma == null || sigma.compareTo(new BigDecimal("2")) < 0
                || sigma.compareTo(new BigDecimal("5")) > 0
                || sigma.multiply(new BigDecimal("2")).stripTrailingZeros().scale() > 0) {
            return ApiResult.fail(422, "COMMISSION_ANOMALY_SIGMA_RANGE_2_5_STEP_0_5");
        }
        if (layerRatio == null || layerRatio.compareTo(new BigDecimal("10")) < 0
                || layerRatio.compareTo(new BigDecimal("50")) > 0) {
            return ApiResult.fail(422, "LAYER_RATIO_ANOMALY_PCT_RANGE_10_50");
        }
        String hash = requestHash("anomaly-config", sigma.toPlainString(), layerRatio.toPlainString(), reason);
        return executeIdempotent("F5_COMMISSION_ANOMALY_CONFIG", idempotencyKey, hash, () -> {
            BigDecimal beforeSigma = anomalySigma();
            BigDecimal beforeLayer = layerRatioThreshold();
            configFacade.upsertAdminValue(
                    ANOMALY_SIGMA_KEY, sigma.stripTrailingZeros().toPlainString(),
                    "NUMBER", "team", "F5 commission amount anomaly sigma");
            configFacade.upsertAdminValue(
                    LAYER_RATIO_KEY, layerRatio.stripTrailingZeros().toPlainString(),
                    "NUMBER", "team", "F5 network layer-ratio anomaly threshold");
            String operationNo = operationNo("CFG");
            mapper.insertOperation(
                    operationNo, "ANOMALY_CONFIG", null, null, null, "all", null, null, null,
                    reason, operator, idempotencyKey);
            Map<String, Object> detail = linked(
                    "beforeCommissionAnomalySigma", beforeSigma,
                    "afterCommissionAnomalySigma", sigma,
                    "beforeLayerRatioAnomalyPct", beforeLayer,
                    "afterLayerRatioAnomalyPct", layerRatio,
                    "operator", operator,
                    "reason", reason);
            audit("ADMIN_COMMISSION_ANOMALY_CONFIG_CHANGED", operationNo, null, operator, detail);
            eventOutboxService.publish(
                    "ADMIN_COMMISSION", operationNo, "admin.commission_anomaly_config_changed", detail);
            return ApiResult.ok(linked(
                    "operationNo", operationNo,
                    "commissionAnomalySigma", sigma,
                    "layerRatioAnomalyPct", layerRatio));
        });
    }

    private ApiResult<Map<String, Object>> reverseInternal(
            Long eventId,
            String commissionId,
            String refundRef,
            String reason,
            String operator,
            String idempotencyKey) {
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        if (direct != null) direct.lockEventSource(eventId, false);
        if (direct != null && direct.groupForEvent(eventId) != null) {
            if (mapper.countEvidenceReference(eventId, refundRef) < 1) return ApiResult.fail(422, "REFUND_REF_NOT_FOUND");
            var reversal = direct.reverseEventWithAssets(eventId);
            Map<String,Object> result = reversal.detail();
            Long userId = longValue(result.get("userId"));
            String operationNo = operationNo("REV");
            mapper.insertOperation(operationNo, "REVERSE", eventId, null, userId, text(result.get("kind")),
                    null, null, refundRef, reason, operator, idempotencyKey);
            Map<String,Object> detail = new LinkedHashMap<>(result);
            detail.putAll(linked("operationNo", operationNo, "commissionId", commissionId,
                    "refundRef", refundRef, "operator", operator, "reason", reason));
            audit("ADMIN_COMMISSION_REVERSED", commissionId, userId, operator, detail);
            if (DirectReferralService.KINDS.contains(text(result.get("kind")))) {
                for (var asset : reversal.directAssets()) {
                    if (asset.eventId() == null) throw new BizException(409, "DIRECT_REFERRAL_WRITE_CONFLICT");
                    String assetId = "CM-" + asset.eventId();
                    eventOutboxService.publish("ADMIN_COMMISSION", assetId, "admin.commission_reversed", linked(
                            "commissionId", assetId, "userId", userId, "kind", result.get("kind"),
                            "amount", asset.amount(), "currency", asset.currency(),
                            "refundRef", refundRef, "operator", operator, "reason", reason));
                }
            } else {
                eventOutboxService.publish("ADMIN_COMMISSION", commissionId, "admin.commission_reversed", detail);
            }
            return ApiResult.ok(detail);
        }
        Map<String, Object> event = mapper.findEventForUpdate(eventId);
        if (event == null) {
            return ApiResult.fail(404, "COMMISSION_EVENT_NOT_FOUND");
        }
        String status = text(event.get("rawStatus")).toUpperCase(Locale.ROOT);
        if (!Set.of("PENDING", "COOLING", "UNLOCKED", "AVAILABLE").contains(status)) {
            return ApiResult.fail(409, "COMMISSION_REVERSE_STATE_CONFLICT");
        }
        if (mapper.countEvidenceReference(eventId, refundRef) < 1) {
            return ApiResult.fail(422, "REFUND_REF_NOT_FOUND");
        }
        if (mapper.reverseEventCas(eventId) != 1) {
            return ApiResult.fail(409, "COMMISSION_REVERSE_CAS_CONFLICT");
        }
        BigDecimal amount = decimal(event.get("amount"));
        Long userId = longValue(event.get("userId"));
        String currency = text(event.get("currency")).toUpperCase(Locale.ROOT);
        boolean reversedFunds = ledgerPostingFacade.reverseCommissionFunds(eventId);
        boolean salary = VRankSalaryService.KIND.equals(event.get("kind"));
        BigDecimal recovered = salary && reversedFunds ? mapper.recoveredSalaryAmount(eventId, userId) : BigDecimal.ZERO;
        BigDecimal pending = salary ? amount.subtract(recovered) : BigDecimal.ZERO;
        String operationNo = operationNo("REV");
        mapper.insertOperation(
                operationNo, "REVERSE", eventId, null, userId, text(event.get("kind")), amount,
                currency, refundRef, reason, operator, idempotencyKey);
        Map<String, Object> detail = linked(
                "commissionId", commissionId,
                "userId", userId,
                "kind", event.get("kind"),
                "amount", amount,
                "currency", currency,
                "refundRef", refundRef,
                "operator", operator,
                "reason", reason);
        Map<String, Object> auditDetail = detail;
        if (salary) {
            auditDetail = new LinkedHashMap<>(detail);
            auditDetail.put("recoveredAmount", recovered);
            auditDetail.put("pendingRecoveryAmount", pending);
        }
        audit("ADMIN_COMMISSION_REVERSED", commissionId, userId, operator, auditDetail);
        eventOutboxService.publish("ADMIN_COMMISSION", commissionId, "admin.commission_reversed", detail);
        Map<String, Object> result = linked(
                "operationNo", operationNo,
                "commissionId", commissionId,
                "status", pending.signum() > 0 ? "recovery_pending" : "reversed",
                "ledgerBizNo", reversedFunds ? "F5-COMMISSION-" + eventId + "-REVERSE" : "");
        if (salary) {
            result.put("recoveredAmount", recovered);
            result.put("pendingRecoveryAmount", pending);
        }
        return ApiResult.ok(result);
    }

    private ApiResult<Map<String, Object>> reissueInternal(
            List<Long> eventIds, String reason, String operator, String idempotencyKey) {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                || coverage.redlinePct() == null || coverage.redlinePct().signum() <= 0) {
            throw new BizException(503, "COVERAGE_SNAPSHOT_UNAVAILABLE");
        }
        if (coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0) {
            throw new BizException(
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
        // Lock in canonical order and validate the entire batch before the first
        // event, ledger or operation write. Overlapping batches serialize on the
        // source rows; the database unique guard remains the final arbiter.
        List<ReissueSource> sources = new ArrayList<>(eventIds.size());
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        if (direct != null) direct.lockEventSources(eventIds, true);
        for (Long eventId : eventIds) {
            Map<String, Object> original = mapper.findEventForUpdate(eventId);
            if (original == null) {
                throw new BizException(409, "COMMISSION_REISSUE_SOURCE_NOT_FOUND:CM-" + eventId);
            }
            String status = text(original.get("rawStatus")).toUpperCase(Locale.ROOT);
            if (!Set.of("REVERSED", "REJECTED", "ROLLBACK").contains(status)) {
                throw new BizException(409, "COMMISSION_REISSUE_STATE_CONFLICT:CM-" + eventId);
            }
            if (mapper.findReissueOperationForUpdate(eventId) != null) {
                throw new BizException(409, "COMMISSION_REISSUE_ALREADY_CONSUMED:CM-" + eventId);
            }
            if (DirectReferralService.KINDS.contains(text(original.get("kind")))) {
                throw new BizException(409, "DIRECT_REFERRAL_REISSUE_REQUIRES_SOURCE_RECONCILIATION");
            }
            sources.add(new ReissueSource(eventId, original));
        }

        String batchNo = operationNo("REI");
        List<Map<String, Object>> reissued = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (ReissueSource source : sources) {
            Long eventId = source.eventId();
            Map<String, Object> original = source.original();
            if (mapper.insertReissueFromOriginal(eventId, batchNo, coolingDays(), reason) != 1) {
                throw new BizException(409, "COMMISSION_REISSUE_CAS_CONFLICT:CM-" + eventId);
            }
            Long newEventId = mapper.selectLastInsertId();
            if (newEventId == null || newEventId <= 0) {
                throw new IllegalStateException("COMMISSION_REISSUE_INSERT_ID_MISSING");
            }
            BigDecimal amount = decimal(original.get("amount"));
            Long userId = longValue(original.get("userId"));
            String currency = text(original.get("currency")).toUpperCase(Locale.ROOT);
            String kind = text(original.get("kind")).toLowerCase(Locale.ROOT);
            String ledgerStatus = Set.of("network", "binary").contains(kind) ? "PENDING" : "SUCCESS";
            if ("SUCCESS".equals(ledgerStatus)) {
                ledgerPostingFacade.releaseCommissionFunds(newEventId);
            } else if (amount.signum() > 0) {
                ledgerPostingFacade.postLedgerEntry(
                        "F5-REISSUE-" + newEventId,
                        userId,
                        "TEAM_COMMISSION",
                        currency,
                        "IN",
                        amount,
                        ledgerStatus,
                        "F5 commission reissue | source=CM-" + eventId + " | batch=" + batchNo);
            }
            try {
                int operationWritten = mapper.insertOperation(
                        batchNo + "-" + eventId, "REISSUE", eventId, newEventId, userId, kind, amount,
                        currency, null, reason, operator, reissueOperationEvidenceKey(idempotencyKey, eventId));
                if (operationWritten != 1) {
                    throw new BizException(500, "COMMISSION_REISSUE_OPERATION_WRITE_FAILED:CM-" + eventId);
                }
            } catch (DuplicateKeyException ex) {
                throw new BizException(409, "COMMISSION_REISSUE_ALREADY_CONSUMED:CM-" + eventId);
            }
            total = total.add(amount);
            reissued.add(linked(
                    "sourceCommissionId", "CM-" + eventId,
                    "commissionId", "CM-" + newEventId,
                    "userId", userId,
                    "kind", kind,
                    "currency", currency,
                    "amount", amount));
        }
        Map<String, Object> detail = linked(
                "batchNo", batchNo,
                "commissionIds", eventIds.stream().map(id -> "CM-" + id).toList(),
                "count", reissued.size(),
                "amount", total,
                "operator", operator,
                "reason", reason);
        audit("ADMIN_COMMISSION_REISSUED", batchNo, null, operator, detail);
        eventOutboxService.publish("ADMIN_COMMISSION", batchNo, "admin.commission_reissued", detail);
        return ApiResult.ok(linked(
                "batchNo", batchNo,
                "count", reissued.size(),
                "totalAmount", total,
                "items", reissued));
    }

    private ApiResult<Map<String, Object>> suspensionInternal(
            Long userId,
            List<String> kinds,
            boolean suspended,
            String reason,
            String operator,
            String idempotencyKey) {
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        List<String> directKinds = kinds.stream().filter(DirectReferralService.KINDS::contains).toList();
        DirectReferralService.SuspensionBatch batch = null;
        if (!directKinds.isEmpty()) {
            if (direct == null) throw new BizException(503, "DIRECT_REFERRAL_UNAVAILABLE");
            batch = direct.lockSuspensionBatch(userId, directKinds, suspended);
        }
        int changed = 0;
        int frozen = 0;
        for (String kind : kinds) {
            int rows = suspended
                    ? mapper.suspendUserKind(userId, kind, reason, operator)
                    : mapper.resumeUserKind(userId, kind, reason, operator);
            changed += rows;
            if (DirectReferralService.KINDS.contains(kind)) {
                int directChanged = direct.suspend(batch, kind);
                if (suspended) frozen += directChanged;
            } else if (suspended) {
                frozen += mapper.freezeOpenEventsForSuspension(userId, kind);
            }
        }
        if (changed < 1) {
            return ApiResult.fail(409, suspended
                    ? "COMMISSION_USER_KINDS_ALREADY_SUSPENDED"
                    : "COMMISSION_USER_KINDS_NOT_SUSPENDED");
        }
        String operationNo = operationNo(suspended ? "SUS" : "RES");
        String operationType = suspended ? "SUSPEND" : "RESUME";
        mapper.insertOperation(
                operationNo, operationType, null, null, userId, String.join(",", kinds), null, null,
                null, reason, operator, idempotencyKey);
        Map<String, Object> detail = linked(
                "userId", userId,
                "kinds", kinds,
                "suspended", suspended,
                "frozenOpenEvents", frozen,
                "operator", operator,
                "reason", reason);
        String action = suspended
                ? "ADMIN_COMMISSION_USER_SUSPENDED"
                : "ADMIN_COMMISSION_USER_RESUMED";
        audit(action, String.valueOf(userId), userId, operator, detail);
        eventOutboxService.publish(
                "ADMIN_COMMISSION_USER",
                String.valueOf(userId),
                suspended ? "admin.commission_user_suspended" : "admin.commission_user_resumed",
                detail);
        return ApiResult.ok(linked(
                "operationNo", operationNo,
                "userId", userId,
                "kinds", kinds,
                "suspended", suspended,
                "frozenOpenEvents", frozen));
    }

    private record AnomalySnapshot(
            List<Map<String, Object>> anomalies, List<Map<String, Object>> layerRatioComparisons) { }

    private AnomalySnapshot anomalyViews(List<Map<String, Object>> source) {
        List<Map<String, Object>> rows = source.stream().map(this::eventView).toList();
        Map<List<String>, List<Map<String, Object>>> byKindAndCurrency = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            List<String> key = List.of(text(row.get("kind")), text(row.get("currency")));
            byKindAndCurrency.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        List<Map<String, Object>> anomalies = new ArrayList<>();
        double sigmaThreshold = anomalySigma().doubleValue();
        for (Map.Entry<List<String>, List<Map<String, Object>>> entry : byKindAndCurrency.entrySet()) {
            double mean = entry.getValue().stream().mapToDouble(row -> decimal(row.get("amount")).doubleValue()).average().orElse(0);
            double variance = entry.getValue().stream()
                    .mapToDouble(row -> {
                        double delta = decimal(row.get("amount")).doubleValue() - mean;
                        return delta * delta;
                    })
                    .average().orElse(0);
            double standardDeviation = Math.sqrt(variance);
            if (standardDeviation > 0) {
                for (Map<String, Object> row : entry.getValue()) {
                    double z = Math.abs(decimal(row.get("amount")).doubleValue() - mean) / standardDeviation;
                    if (z > sigmaThreshold) {
                        Map<String, Object> anomaly = anomaly(
                                "amount",
                                row,
                                "单笔金额偏离 " + entry.getKey().get(0) + " 均值 "
                                        + BigDecimal.valueOf(z).setScale(2, RoundingMode.HALF_UP) + "σ",
                                "K4 金额异常维度");
                        anomaly.put("currency", entry.getKey().get(1));
                        anomalies.add(anomaly);
                    }
                }
            }
        }

        Map<Long, Long> frequency = rows.stream()
                .filter(row -> row.get("userId") != null)
                .collect(java.util.stream.Collectors.groupingBy(
                        row -> longValue(row.get("userId")),
                        LinkedHashMap::new,
                        java.util.stream.Collectors.counting()));
        for (Map.Entry<Long, Long> entry : frequency.entrySet()) {
            if (entry.getValue() >= 10) {
                Map<String, Object> row = rows.stream()
                        .filter(candidate -> Objects.equals(entry.getKey(), longValue(candidate.get("userId"))))
                        .findFirst().orElse(Map.of());
                anomalies.add(anomaly(
                        "frequency",
                        row,
                        "最近 200 笔样本中同用户出现 " + entry.getValue() + " 笔",
                        "K1/K2 高频簇复核"));
            }
        }
        AnomalySnapshot layerRatios = layerRatioAnomalies(rows);
        anomalies.addAll(layerRatios.anomalies());
        return new AnomalySnapshot(List.copyOf(anomalies), layerRatios.layerRatioComparisons());
    }

    private AnomalySnapshot layerRatioAnomalies(List<Map<String, Object>> rows) {
        boolean rankBased = PurchaseRankPolicy.active(configFacade);
        Map<Integer, BigDecimal> configuredTheory = new LinkedHashMap<>();
        for (Map<String, Object> row : rankBased ? List.<Map<String, Object>>of() : mapper.theoreticalLayerRates()) {
            Long layer = longValue(row.get("layer"));
            if (layer != null && row.get("theoreticalPct") != null) {
                configuredTheory.put(layer.intValue(), decimal(row.get("theoreticalPct")));
            }
        }
        Map<String, List<Map<String, Object>>> byCurrency = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            if ("network".equals(text(row.get("kind")))) {
                byCurrency.computeIfAbsent(text(row.get("currency")), ignored -> new ArrayList<>()).add(row);
            }
        }
        Map<Long, BigDecimal> snapshotTheory = new LinkedHashMap<>();
        if (rankBased && !byCurrency.isEmpty()) {
            var ids = byCurrency.values().stream().flatMap(List::stream)
                    .map(row -> longValue(row.get("eventId"))).filter(java.util.Objects::nonNull).toList();
            if (!ids.isEmpty()) {
                for (var row : mapper.snapshotLayerAmounts(ids)) {
                    if (row.get("expectedAmount") != null) {
                        snapshotTheory.put(longValue(row.get("eventId")), decimal(row.get("expectedAmount")));
                    }
                }
            }
        }
        BigDecimal threshold = layerRatioThreshold();
        List<Map<String, Object>> anomalies = new ArrayList<>();
        List<Map<String, Object>> comparisons = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> currency : byCurrency.entrySet()) {
            if (!rankBased && !"USDT".equals(currency.getKey())) {
                comparisons.add(linked("currency", currency.getKey(), "available", false,
                        "reason", "F5_LAYER_RATIO_THEORY_UNAVAILABLE", "layers", null,
                        "theoreticalPct", null, "deviation", null));
                continue;
            }
            Map<Integer, BigDecimal> actual = new LinkedHashMap<>();
            Map<Integer, BigDecimal> theory = rankBased ? new LinkedHashMap<>() : configuredTheory;
            boolean missingLayer = false;
            for (Map<String, Object> row : currency.getValue()) {
                Long layer = longValue(row.get("layer"));
                BigDecimal expected = rankBased ? snapshotTheory.get(longValue(row.get("eventId")))
                        : layer == null ? null : theory.get(layer.intValue());
                if (layer == null || expected == null || (rankBased && expected.signum() <= 0)) {
                    missingLayer = true;
                } else {
                    actual.merge(layer.intValue(), decimal(row.get("amount")), BigDecimal::add);
                    if (rankBased) theory.merge(layer.intValue(), expected, BigDecimal::add);
                }
            }
            BigDecimal networkTotal = actual.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal theoryTotal = theory.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            String unavailable = rankBased && missingLayer ? "F5_LAYER_RATIO_SNAPSHOT_UNAVAILABLE"
                    : theoryTotal.signum() <= 0 ? "F5_LAYER_RATIO_THEORY_UNAVAILABLE"
                    : missingLayer ? "F5_LAYER_RATIO_LAYER_UNAVAILABLE"
                    : networkTotal.signum() <= 0 ? "F5_LAYER_RATIO_SAMPLE_UNAVAILABLE" : null;
            if (unavailable != null) {
                comparisons.add(linked("currency", currency.getKey(), "available", false,
                        "reason", unavailable, "layers", null, "theoreticalPct", null, "deviation", null));
                continue;
            }
            List<Map<String, Object>> layers = new ArrayList<>();
            for (Map.Entry<Integer, BigDecimal> entry : actual.entrySet()) {
                BigDecimal actualPct = entry.getValue().multiply(new BigDecimal("100"))
                        .divide(networkTotal, 6, RoundingMode.HALF_UP);
                BigDecimal theoreticalPct = theory.get(entry.getKey()).multiply(new BigDecimal("100"))
                        .divide(theoryTotal, 6, RoundingMode.HALF_UP);
                BigDecimal deviation = actualPct.subtract(theoreticalPct).abs();
                layers.add(linked("layer", entry.getKey(), "actualPct", actualPct,
                        "theoreticalPct", theoreticalPct, "deviation", deviation));
                if (deviation.compareTo(threshold) > 0) {
                    anomalies.add(linked(
                            "id", "LAYER-L" + entry.getKey(),
                            "type", "layer-ratio", "currency", currency.getKey(),
                            "userId", "",
                            "cluster", "K4",
                            "evidence", "L" + entry.getKey() + " 实际占比 "
                                    + actualPct.setScale(2, RoundingMode.HALF_UP) + "% / 理论占比 "
                                    + theoreticalPct.setScale(2, RoundingMode.HALF_UP) + "%",
                            "relatedKCluster", "K4 层比例套利维度",
                            "status", "open"));
                }
            }
            comparisons.add(linked("currency", currency.getKey(), "available", true, "reason", null,
                    "basis", rankBased ? "ORDER_SETTLEMENT_SNAPSHOT" : "CURRENT_ACTIVE_UNILEVEL_USDT_RATE",
                    "layers", List.copyOf(layers)));
        }
        return new AnomalySnapshot(List.copyOf(anomalies), List.copyOf(comparisons));
    }

    private Map<String, Object> anomaly(
            String type, Map<String, Object> row, String evidence, String cluster) {
        return linked(
                "id", "AN-" + text(row.getOrDefault("commissionId", UUID.randomUUID().toString())),
                "type", type,
                "commissionId", row.getOrDefault("commissionId", ""),
                "userId", row.getOrDefault("userId", ""),
                "cluster", cluster,
                "evidence", evidence,
                "relatedKCluster", cluster,
                "status", "open");
    }

    private Instant salaryClaimedAt(Map<String, Object> row) {
        LocalDateTime claimedAt = (LocalDateTime) row.get("claimedAt");
        return claimedAt == null ? null : claimedAt.atZone(StorageTime.ZONE).toInstant();
    }

    private Long storageMillis(Object value) {
        if (value == null) return null;
        LocalDateTime time = value instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : (LocalDateTime) value;
        return time.atZone(StorageTime.ZONE).toInstant().toEpochMilli();
    }

    private Map<String, Object> eventView(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>(raw);
        boolean robot = Boolean.TRUE.equals(raw.get("robot"));
        row.put("robot", robot);
        if (raw.containsKey("claimedAt")) {
            row.put("claimedAt", salaryClaimedAt(raw));
        }
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        Long eventId = longValue(raw.get("eventId"));
        boolean grouped = !robot && direct != null && eventId != null && direct.groupForEvent(eventId) != null;
        if (grouped) row.putAll(direct.eventSnapshot(eventId));
        String commissionId = text(raw.get("commissionId"));
        Long userId = longValue(raw.get("userId"));
        String status = text(row.get("status"));
        row.put("id", commissionId);
        row.put("user", userId == null ? "" : "U" + String.format("%08d", userId));
        row.put("cooldownPercent", "cooling".equals(status) ? 0 : 100);
        row.put("cooldownLabel", switch (status) {
            case "cooling" -> "冷却计提";
            case "unlocked" -> "已解锁";
            case "withdrawn" -> "已提现";
            case "reversed" -> "已撤销";
            case "frozen" -> "已冻结";
            default -> status;
        });
        row.put("state", switch (status) {
            case "cooling" -> "计提";
            case "unlocked" -> "unlocked";
            case "withdrawn" -> "withdrawn";
            case "reversed" -> "异常回退";
            case "frozen" -> "frozen";
            default -> status;
        });
        row.put("auditKey", "F.commission." + commissionId + ".status");
        if (robot) {
            row.putAll(linked("canUnlock", false, "canReverse", false,
                    "unlockBlockedReason", "ROBOT_MANAGED_IN_C7", "reverseBlockedReason", "ROBOT_MANAGED_IN_C7",
                    "recoveryPendingUSDT", "0", "recoveryPendingNEX", "0", "reversalRecorded", false));
        } else {
            row.putAll(actionAvailability(grouped, text(row.get("rawStatus")), text(row.get("groupStatus")),
                    text(row.get("kind")), longValue(row.get("unlockAt")), flagValue(row.get("reversalRecorded"))));
            row.put("eventUnlockAt", storageMillis(raw.get("eventUnlockAt")));
        }
        return row;
    }

    /**
     * 当前读取快照下两操作是否可提交。与 F5 写入口保持同一状态、冷却、结算组口径；
     * 只做投影，不调用 release/reverse，也不替代写入前的原复核。
     */
    private Map<String, Object> actionAvailability(boolean grouped, String status, String groupStatus,
            String sourceType, Long unlockAt, boolean reversalRecorded) {
        if (status.isBlank() || (grouped && groupStatus.isBlank())) {
            return linked(
                    "canUnlock", false,
                    "unlockBlockedReason", "F5_COMMISSION_STATE_UNAVAILABLE",
                    "canReverse", false,
                    "reverseBlockedReason", "F5_COMMISSION_STATE_UNAVAILABLE");
        }
        String eventState = OpsTeamService.canonicalCommissionState(status);
        String groupState = OpsTeamService.canonicalCommissionState(groupStatus);
        boolean coolingActive = unlockAt != null && unlockAt > Instant.now().toEpochMilli();
        boolean canUnlock;
        String unlockBlockedReason = null;
        boolean canReverse;
        String reverseBlockedReason = null;
        if (grouped) {
            boolean groupOpen = "network".equals(sourceType)
                    ? Set.of("COOLING", "FROZEN", "UNLOCKED").contains(groupState)
                    : Set.of("COOLING", "UNLOCKED").contains(groupState);
            boolean unlockState = "COOLING".equals(eventState);
            canUnlock = unlockState && groupOpen && !reversalRecorded && !coolingActive;
            if (!canUnlock) {
                if (!unlockState) unlockBlockedReason = "INVALID_STATE_TRANSITION";
                else if (!groupOpen || reversalRecorded) unlockBlockedReason = "DIRECT_REFERRAL_RELEASE_STATE_CONFLICT";
                else unlockBlockedReason = "DIRECT_REFERRAL_COOLING_ACTIVE";
            }
            // reverseEvent 的组状态统一允许 COOLING/FROZEN/UNLOCKED；非网络组直接走整组 reverse，不读单事件状态。
            boolean reverseGroupOpen = Set.of("COOLING", "FROZEN", "UNLOCKED").contains(groupState);
            boolean reverseState = !"network".equals(sourceType)
                    || Set.of("COOLING", "FROZEN", "UNLOCKED", "AVAILABLE").contains(eventState);
            canReverse = reverseGroupOpen && !reversalRecorded && reverseState;
            if (!canReverse) reverseBlockedReason = "COMMISSION_REVERSE_STATE_CONFLICT";
        } else {
            // 无分组 legacy 的 A2 解锁只受状态机约束，冷却期内仍可手工解锁。
            canUnlock = "COOLING".equals(eventState);
            if (!canUnlock) unlockBlockedReason = "INVALID_STATE_TRANSITION";
            // 无分组冲正允许 PENDING/COOLING/UNLOCKED/AVAILABLE，FROZEN 不在现执行范围。
            canReverse = Set.of("COOLING", "UNLOCKED", "AVAILABLE").contains(eventState);
            if (!canReverse) reverseBlockedReason = "COMMISSION_REVERSE_STATE_CONFLICT";
        }
        return linked(
                "canUnlock", canUnlock,
                "unlockBlockedReason", unlockBlockedReason,
                "canReverse", canReverse,
                "reverseBlockedReason", reverseBlockedReason);
    }

    private boolean flagValue(Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof Number number && number.intValue() != 0);
    }

    private Map<String, Object> summary(
            List<Map<String, Object>> kindAggregates,
            List<Map<String, Object>> statusAggregates) {
        long frozen = statusAggregates.stream()
                .filter(row -> "frozen".equals(text(row.get("status"))))
                .mapToLong(row -> longValue(row.get("count")) == null ? 0L : longValue(row.get("count")))
                .sum();
        List<Map<String, Object>> cooling = statusAggregates.stream()
                .filter(row -> "cooling".equals(text(row.get("status")))).toList();
        List<Map<String, Object>> unlocked = statusAggregates.stream()
                .filter(row -> "unlocked".equals(text(row.get("status")))).toList();
        return linked(
                "monthlyCommissionSpendLabel", currencyLabel(kindAggregates),
                "monthlyCommissionSpend", currencySnapshot(kindAggregates),
                "coolingBalanceLabel", currencyLabel(cooling),
                "coolingBalance", currencySnapshot(cooling),
                "withdrawableThisMonthLabel", currencyLabel(unlocked),
                "withdrawableThisMonth", currencySnapshot(unlocked),
                "frozenCount", frozen);
    }

    private List<Map<String, Object>> kindSummary(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String kind = text(row.get("kind"));
            grouped.computeIfAbsent(kind, ignored -> new ArrayList<>()).add(row);
            Long count = longValue(row.get("count"));
            counts.merge(kind, count == null ? 0L : count, Long::sum);
        }
        Map<String, String> labels = Map.of(
                "network", "团队购买奖励",
                "binary", "团队平衡奖励",
                "peer", "同级奖励",
                "cultivation", "好友升级奖励",
                "leadership", "团队激励池",
                "genesis", "创世节点收益",
                "direct_purchase", "好友购买奖励",
                "direct_device_earning", "好友设备收益奖励",
                VRankSalaryService.KIND, "等级月薪");
        return List.of("network", "binary", "peer", "cultivation", "leadership", "genesis", "direct_purchase", "direct_device_earning", VRankSalaryService.KIND)
                .stream()
                .map(kind -> {
                    List<Map<String, Object>> aggregateRows = grouped.getOrDefault(kind, List.of());
                    long count = counts.getOrDefault(kind, 0L);
                    return linked(
                            "key", kind,
                            "code", kind.toUpperCase(Locale.ROOT),
                            "label", labels.get(kind),
                            "amountLabel", currencyLabel(aggregateRows),
                            "amounts", currencySnapshot(aggregateRows),
                            "count", count,
                            "countLabel", count + " 笔",
                            "className", "k-" + kind,
                            "amountColor", "");
                })
                .toList();
    }

    private List<Map<String, Object>> coolingPolicy() {
        int days = coolingDays();
        return List.of(
                linked("kind", "network", "days", days, "policy", COOLING_DAYS_KEY),
                linked("kind", "binary", "days", days, "policy", COOLING_DAYS_KEY),
                linked("kind", "peer", "days", 0, "policy", "无独立冷却"),
                linked("kind", "cultivation", "days", 0, "policy", "UVT 即时入账"),
                linked("kind", "leadership", "days", 0, "policy", "周结后即时入账"),
                linked("kind", "genesis", "days", 0, "policy", "每日发放即时入账"));
    }

    private List<Map<String, Object>> statusDistribution(List<Map<String, Object>> rows) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Long count = longValue(row.get("count"));
            counts.merge(text(row.get("status")), count == null ? 0L : count, Long::sum);
        }
        return List.of(
                linked("name", "已解锁可提", "color", "var(--success)", "count", counts.getOrDefault("unlocked", 0L)),
                linked("name", "冷却计提中", "color", "var(--warning)", "count", counts.getOrDefault("cooling", 0L)),
                linked("name", "已提现", "color", "var(--cyan)", "count", counts.getOrDefault("withdrawn", 0L)),
                linked("name", "已撤销", "color", "var(--danger)", "count", counts.getOrDefault("reversed", 0L)),
                linked("name", "已冻结", "color", "var(--ink-4)", "count", counts.getOrDefault("frozen", 0L)),
                linked("name", "已拒绝", "color", "var(--danger)", "count", counts.getOrDefault("rejected", 0L)),
                linked("name", "待追回", "color", "var(--warning)", "count", counts.getOrDefault("recovery_pending", 0L)));
    }

    private String currencyLabel(List<Map<String, Object>> rows) {
        Map<String, Object> totals = currencySnapshot(rows);
        return "USDT " + totals.get("usdt") + " · UVT " + totals.get("nex");
    }

    private Map<String, Object> currencySnapshot(List<Map<String, Object>> rows) {
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        long count = 0L;
        for (Map<String, Object> row : rows) {
            String currency = text(row.get("currency")).toUpperCase(Locale.ROOT);
            if (!Set.of("USDT", "UVT").contains(currency)) {
                throw new BizException(500, "F5_COMMISSION_CURRENCY_UNKNOWN");
            }
            BigDecimal amount = decimal(row.get("amount"));
            Long rowCount = longValue(row.get("count"));
            if (amount.signum() < 0 || rowCount == null || rowCount < 0) {
                throw new BizException(500, "F5_COMMISSION_AGGREGATE_INVALID");
            }
            totals.merge(currency, amount, BigDecimal::add);
            count = Math.addExact(count, rowCount);
        }
        // The stored amounts are DECIMAL(18,6); the summary reports their own precision, never a re-rounded one.
        return linked(
                "usdt", totals.getOrDefault("USDT", BigDecimal.ZERO),
                "nex", totals.getOrDefault("UVT", BigDecimal.ZERO),
                "count", count);
    }

    private List<Map<String, Object>> recentAudit(List<Map<String, Object>> rows) {
        return rows.stream().limit(12).map(this::eventView).map(row -> linked(
                "when", row.getOrDefault("settledAt", ""),
                "text", "奖励记录 " + row.get("commissionId") + " 状态 " + row.get("status")
                        + " · " + row.get("kind"),
                "level", Set.of("reversed", "frozen").contains(text(row.get("status"))) ? "HIGH" : "LOW"))
                .toList();
    }

    private NormalizedQuery normalizeQuery(F5CommissionQuery query) {
        String kind = normalizedOptional(query == null ? null : query.kind());
        if (kind != null && !KINDS.contains(kind)) {
            throw new IllegalArgumentException("COMMISSION_KIND_INVALID");
        }
        String currency = normalizedOptional(query == null ? null : query.currency());
        if (currency != null && !Set.of("usdt", "uvt").contains(currency)) {
            throw new IllegalArgumentException("COMMISSION_CURRENCY_INVALID");
        }
        String status = normalizedOptional(query == null ? null : query.status());
        if (status != null && !"all".equals(status) && !STATUSES.contains(status)) {
            throw new IllegalArgumentException("COMMISSION_STATUS_INVALID");
        }
        if ("all".equals(status)) status = null;
        String cohort = StringUtils.hasText(query == null ? null : query.cohort())
                ? query.cohort().trim()
                : null;
        if (cohort != null && !cohort.matches("^\\d{4}-(0[1-9]|1[0-2])$")) {
            throw new IllegalArgumentException("COMMISSION_COHORT_INVALID");
        }
        Long userId = query == null ? null : query.userId();
        if (userId != null && userId <= 0) {
            throw new IllegalArgumentException("COMMISSION_USER_ID_INVALID");
        }
        int limit = query == null || query.limit() == null
                ? DEFAULT_LIMIT
                : Math.max(1, Math.min(query.limit(), MAX_LIMIT));
        return new NormalizedQuery(
                kind,
                currency == null ? null : currency.toUpperCase(Locale.ROOT),
                userId,
                status,
                cohort,
                query == null ? null : query.cursor(),
                limit);
    }

    private List<Long> normalizeCommissionIds(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > 100) {
            throw new IllegalArgumentException("COMMISSION_IDS_REQUIRED_1_100");
        }
        List<Long> normalized = ids.stream().map(this::eventId).distinct().sorted().toList();
        if (normalized.size() != ids.size()) {
            throw new IllegalArgumentException("COMMISSION_IDS_DUPLICATED");
        }
        return normalized;
    }

    private List<String> normalizeKinds(List<String> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            throw new IllegalArgumentException("COMMISSION_KINDS_REQUIRED");
        }
        List<String> normalized = kinds.stream().map(this::normalizedOptional).distinct().toList();
        if (normalized.stream().anyMatch(kind -> !SUSPENDABLE_KINDS.contains(kind))) {
            throw new IllegalArgumentException("COMMISSION_KIND_INVALID");
        }
        return normalized;
    }

    private Long eventId(String commissionId) {
        Long id = parseEventId(commissionId);
        if (RobotCommissionReads.reservedId(id)) throw new BizException(409, "ROBOT_MANAGED_IN_C7");
        return id;
    }

    private Long parseEventId(String commissionId) {
        String value = requireText(commissionId, "COMMISSION_ID_REQUIRED").toUpperCase(Locale.ROOT);
        if (!value.matches("^CM-\\d+$")) {
            throw new IllegalArgumentException("COMMISSION_ID_INVALID");
        }
        return Long.parseLong(value.substring(3));
    }

    private String reason(String value) {
        String normalized = requireText(value, OpsErrorCode.REASON_REQUIRED.name());
        if (normalized.length() < 8 || normalized.length() > 200) {
            throw new IllegalArgumentException("REASON_LENGTH_8_200");
        }
        return normalized;
    }

    private String operator(String value) {
        return StringUtils.hasText(value) ? value.trim() : "authenticated-admin";
    }

    private String requireText(String value, String error) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(error);
        }
        return value.trim();
    }

    private String normalizedOptional(String value) {
        return StringUtils.hasText(value) ? value.trim().toLowerCase(Locale.ROOT) : null;
    }

    private int coolingDays() {
        return configFacade.activeValue(COOLING_DAYS_KEY)
                .map(value -> intValue(value, 30))
                .filter(value -> value >= 0 && value <= 90)
                .orElse(30);
    }

    private BigDecimal anomalySigma() {
        return configFacade.activeValue(ANOMALY_SIGMA_KEY)
                .map(value -> decimal(value, new BigDecimal("3")))
                .orElse(new BigDecimal("3"));
    }

    private BigDecimal layerRatioThreshold() {
        return configFacade.activeValue(LAYER_RATIO_KEY)
                .map(value -> decimal(value, new BigDecimal("20")))
                .orElse(new BigDecimal("20"));
    }

    private void audit(
            String action, String resourceId, Long userId, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("COMMISSION_EVENT")
                .resourceId(resourceId)
                .bizNo(resourceId)
                .userId(userId)
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> executeIdempotent(
            String scope,
            String idempotencyKey,
            String hash,
            java.util.function.Supplier<ApiResult<Map<String, Object>>> action) {
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                scope,
                idempotencyKey,
                hash,
                ApiResult.class,
                action::get);
    }

    private String requestHash(String... parts) {
        String joined = String.join("\u001f", parts);
        return UUID.nameUUIDFromBytes(joined.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String operationNo(String prefix) {
        return "F5-" + prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private String reissueOperationEvidenceKey(String idempotencyKey, Long eventId) {
        String material = "F5_REISSUE_OPERATION\u001f" + idempotencyKey + "\u001f" + eventId;
        return "F5R:" + UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8));
    }

    private String money(BigDecimal value) {
        return "$" + value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private BigDecimal decimal(Object value) {
        return decimal(value, BigDecimal.ZERO);
    }

    private BigDecimal decimal(Object value, BigDecimal fallback) {
        if (value instanceof BigDecimal decimal) return decimal;
        if (value == null) return fallback;
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null) return null;
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private int intValue(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index + 1 < values.length; index += 2) {
            map.put(String.valueOf(values[index]), values[index + 1]);
        }
        return map;
    }

    private record ReissueSource(Long eventId, Map<String, Object> original) {}

    private record NormalizedQuery(
            String kind,
            String currency,
            Long userId,
            String status,
            String cohort,
            Long cursor,
            int limit) {
    }
}
