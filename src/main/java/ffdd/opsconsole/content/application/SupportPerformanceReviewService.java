package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.domain.SupportPerformance.ChannelCoverage;
import ffdd.opsconsole.content.domain.SupportPerformance.Coverage;
import ffdd.opsconsole.content.domain.SupportPerformance.Month;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;

@ApplicationService
@RequiredArgsConstructor
public class SupportPerformanceReviewService {
    private final SupportPerformanceCache cache;
    private final SupportPerformanceHistoryMapper history;
    private final SupportOwnershipService ownership;
    private final AuditLogService audit;
    private final AdminIdempotencyService commands;

    public record Review(String month, String from, String to, String evidenceRef, Map<String, String> digests) { }
    public record Receipt(String month, String to, String sourceVersion, Set<String> channels) { }

    public Receipt review(String key, Review input) {
        ownership.requireSuperAdminSnapshot();
        if (input == null || input.evidenceRef() == null || !input.evidenceRef().matches("[A-Za-z0-9][A-Za-z0-9_./:-]{2,254}")
                || input.month() == null || !input.month().matches("[0-9]{4}-[0-9]{2}")
                || input.from() == null || input.to() == null || input.digests() == null || input.digests().isEmpty()
                || input.digests().size() > 9 || input.digests().entrySet().stream().anyMatch(entry ->
                !entry.getKey().matches("[A-Z0-9_]{1,40}") || entry.getValue() == null || !entry.getValue().matches("[a-f0-9]{64}"))) {
            throw new BizException(422, "SUPPORT_REVIEW_EVIDENCE_REQUIRED");
        }
        long actor = ownership.actorId();
        var ordered = new TreeMap<>(input.digests());
        String hash = SupportPerformance.digest(List.of(input.month(), input.from(), input.to(),
                input.evidenceRef(), ordered).toString());
        var receipt = commands.executeRetained("SUPPORT_CHANNEL_REVIEW:" + actor, key, hash, Receipt.class, () -> {
            ownership.requireSuperAdmin();
            var snapshot = cache.current().filter(s -> s.generation() == SupportPerformance.Generation.READY)
                    .orElseThrow(() -> new BizException(409, "SUPPORT_REVIEW_WINDOW_CHANGED"));
            var month = snapshot.months().stream().filter(row -> row.month().equals(input.month())
                    && row.from().toString().equals(input.from()) && row.to().toString().equals(input.to()))
                    .findFirst().orElseThrow(() -> new BizException(409, "SUPPORT_REVIEW_WINDOW_CHANGED"));
            if (cache.refreshFailed() || !cache.pendingReview(snapshot, month.month()).containsAll(ordered.keySet())) {
                throw new BizException(409, "SUPPORT_REVIEW_SOURCE_NOT_READY");
            }
            for (var entry : ordered.entrySet()) {
                String expected = "FIRST_PAYMENT_HISTORY".equals(entry.getKey())
                        ? SupportPerformance.digest(snapshot.firstPayments().stream()
                            .filter(payment -> month.contains(payment.at())).toList().toString())
                        : month.channels().get(entry.getKey()).evidenceDigest();
                if (!expected.equals(entry.getValue())) throw new BizException(409, "SUPPORT_REVIEW_DIGEST_MISMATCH");
            }
            for (var entry : ordered.entrySet()) {
                var row = new SupportPerformanceHistoryMapper.ChannelReview(month.month(), entry.getKey(),
                        LocalDateTime.ofInstant(month.from(), ZoneOffset.UTC), LocalDateTime.ofInstant(month.to(), ZoneOffset.UTC),
                        entry.getValue());
                try {
                    if (history.insertReview(row, input.evidenceRef(), actor) != 1)
                        throw new BizException(409, "SUPPORT_REVIEW_WRITE_FAILED");
                } catch (DuplicateKeyException duplicate) {
                    throw new BizException(409, "SUPPORT_REVIEW_ALREADY_RECORDED");
                }
            }
            audit.recordRequired(AuditLogWriteRequest.builder().action("SUPPORT_CHANNEL_REVIEW")
                    .resourceType("SUPPORT_PERFORMANCE").resourceId(input.month()).bizNo(input.month())
                    .actorType("ADMIN").actorUsername(String.valueOf(actor)).result("SUCCESS").riskLevel("HIGH")
                    .detail(Map.of("from", input.from(), "to", input.to(), "evidenceRef", input.evidenceRef(),
                            "digests", ordered, "sourceVersion", snapshot.sourceVersion(), "commandKey", key)).build());
            return new Receipt(input.month(), input.to(), snapshot.sourceVersion(), Set.copyOf(ordered.keySet()));
        });
        cache.reviewed(receipt.sourceVersion(), receipt.month(), receipt.channels());
        return receipt;
    }

    static Month reviewed(Month month, Set<String> approved) {
        var channels = new HashMap<>(month.channels());
        var reasons = EnumSet.noneOf(SupportPerformance.Reason.class);
        channels.replaceAll((name, row) -> {
            if (approved.contains(name)) return new ChannelCoverage(Coverage.COMPLETE, List.of(),
                    row.observedUsdt() == null ? BigDecimal.ZERO : row.observedUsdt(), row.observedEvents(), row.evidenceDigest());
            reasons.addAll(row.reasons());
            return row;
        });
        var status = reasons.isEmpty() ? Coverage.COMPLETE : channels.values().stream()
                .anyMatch(row -> row.status() != Coverage.UNKNOWN) ? Coverage.PARTIAL : Coverage.UNKNOWN;
        return new Month(month.month(), month.from(), month.to(), month.businessZone(), status, List.copyOf(reasons),
                channels, month.firstHistoryComplete() || approved.contains("FIRST_PAYMENT_HISTORY"));
    }
}
