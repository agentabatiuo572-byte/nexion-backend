package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.shared.audit.AuditRetentionService;
import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/** Keep the delay outside the transaction and off the shared scheduler. */
@Slf4j
@Component
@PrimaryOnly
@RequiredArgsConstructor
public class RetentionCleanupScheduler {
    private final AuditRetentionService audit;
    private final A4EventRetentionService events;

    @Bean
    static ThreadPoolTaskScheduler retentionTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("retention-");
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }

    @Scheduled(cron = "${nexion.audit.retention.cron:0 15 3 * * *}", scheduler = "retentionTaskScheduler")
    public void archiveAudit() throws InterruptedException {
        long archived = 0, removed = 0;
        while (true) {
            var batch = audit.scheduledCleanup();
            archived += batch.archivedRows();
            removed += batch.affectedRows();
            if (!batch.lockAcquired() || batch.affectedRows() < AuditRetentionService.ARCHIVE_BATCH_SIZE) {
                log.info("A2 audit archive lockAcquired={} archivedRows={} removedHotRows={} evaluatedAt={}",
                        batch.lockAcquired(), archived, removed, batch.evaluatedAt());
                return;
            }
            Thread.sleep(100);
        }
    }

    @Scheduled(cron = "${nexion.events.retention.cron:0 45 3 * * *}", scheduler = "retentionTaskScheduler")
    public void clearEvents() throws InterruptedException {
        long outbox = 0, facts = 0;
        while (true) {
            var batch = events.scheduledCleanup();
            outbox += batch.outboxRows();
            facts += batch.behaviorFactRows();
            if (!batch.lockAcquired() || Math.max(batch.outboxRows(), batch.behaviorFactRows()) < A4EventRetentionService.BATCH_SIZE) {
                log.info("A4 event retention lockAcquired={} outboxRows={} behaviorFactRows={} cutoff={}",
                        batch.lockAcquired(), outbox, facts, batch.cutoff());
                return;
            }
            Thread.sleep(100);
        }
    }
}
