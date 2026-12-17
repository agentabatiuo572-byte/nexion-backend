package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.bi.mapper.BehaviorAnalyticsMapper;
import ffdd.opsconsole.platform.mapper.EventGovernanceMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class A4EventRetentionService {
    static final int BATCH_SIZE = 200;
    static final int MAX_BATCHES_PER_RUN = 10;
    private final EventGovernanceMapper mapper;
    private final BehaviorAnalyticsMapper behaviorMapper;
    private final AuditLogService auditLogService;
    private final A4RuntimePolicyService policy;

    /** One independently committed batch per scheduler call. */
    @Transactional(rollbackFor = Exception.class)
    public RetentionRun scheduledCleanup() {
        return runNowInternal(null, 1);
    }

    @Transactional(rollbackFor = Exception.class)
    public RetentionRun runNow() {
        return runNowInternal(null, MAX_BATCHES_PER_RUN);
    }

    @Transactional(rollbackFor = Exception.class)
    public RetentionRun runNow(Integer expectedRetentionMonths) {
        if (expectedRetentionMonths == null) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "RETENTION_EXPECTED_MONTHS_REQUIRED");
        }
        return runNowInternal(expectedRetentionMonths, MAX_BATCHES_PER_RUN);
    }

    private RetentionRun runNowInternal(Integer expectedRetentionMonths, int maxBatches) {
        LocalDateTime evaluatedAt = LocalDateTime.now();
        int months = policy.eventRetentionMonths();
        if (expectedRetentionMonths != null && expectedRetentionMonths != months) {
            throw new ffdd.opsconsole.shared.exception.BizException(409, "RETENTION_PARAMETERS_STALE");
        }
        if (!Integer.valueOf(1).equals(mapper.tryAcquireRetentionLock())) {
            return new RetentionRun(months, evaluatedAt, evaluatedAt, 0, 0, false);
        }
        try {
            LocalDateTime cutoff = evaluatedAt.minusMonths(months);
            int outbox = drainOutbox(cutoff, maxBatches);
            int behaviorFacts = drainBehaviorFacts(cutoff, maxBatches);
            auditLogService.recordRequired(AuditLogWriteRequest.builder()
                    .action("A4_EVENT_RETENTION_EXECUTED")
                    .resourceType("A4_EVENT_RETENTION")
                    .resourceId(cutoff.toLocalDate().toString())
                    .actorType("SYSTEM").actorUsername("system")
                    .result("SUCCESS").riskLevel("MEDIUM")
                    .detail(Map.of("retentionMonths", months, "cutoff", cutoff.toString(),
                            "batchSize", BATCH_SIZE, "maxBatches", maxBatches,
                            "outboxRows", outbox, "behaviorFactRows", behaviorFacts,
                            "terminalOutboxOnly", true, "idempotent", true))
                    .build());
            return new RetentionRun(months, evaluatedAt, cutoff, outbox, behaviorFacts, true);
        } finally {
            mapper.releaseRetentionLock();
        }
    }

    private int drainOutbox(LocalDateTime cutoff, int maxBatches) {
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            int affected = mapper.deleteTerminalAnalyticsEventsBefore(cutoff, BATCH_SIZE);
            total += affected;
            if (affected < BATCH_SIZE) break;
        }
        return total;
    }

    private int drainBehaviorFacts(LocalDateTime cutoff, int maxBatches) {
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            int affected = behaviorMapper.deleteExpiredFacts(cutoff, BATCH_SIZE);
            total += affected;
            if (affected < BATCH_SIZE) break;
        }
        return total;
    }

    public record RetentionRun(
            int retentionMonths, LocalDateTime evaluatedAt, LocalDateTime cutoff,
            int outboxRows, int behaviorFactRows, boolean lockAcquired) {
        /** Keeps the legacy five-field construction shape when no separate execution time is available. */
        public RetentionRun(int retentionMonths, LocalDateTime cutoff,
                            int outboxRows, int behaviorFactRows, boolean lockAcquired) {
            this(retentionMonths, cutoff, cutoff, outboxRows, behaviorFactRows, lockAcquired);
        }
        public int affectedRows() { return outboxRows + behaviorFactRows; }
    }
}
