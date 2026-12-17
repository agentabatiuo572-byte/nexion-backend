package ffdd.opsconsole.risk.application;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import ffdd.opsconsole.risk.domain.RiskOpsRepository;
import ffdd.opsconsole.risk.domain.RiskScoreModelView;
import ffdd.opsconsole.risk.domain.RiskScoreRawInput;
import ffdd.opsconsole.risk.domain.RiskScoreUserView;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

/** Rebuilds legacy K4 score projections before the application reports startup complete. */
@Component
@PrimaryOnly
@Order(20)
@Slf4j
@RequiredArgsConstructor
public class K4ScoreBackfillInitializer implements ApplicationRunner {
    public static final int CHUNK_SIZE = 200;

    private final RiskOpsRepository riskRepository;
    private final K4RiskScorer scorer;
    private final EventOutboxService eventOutboxService;
    private final K4ScoreBackfillTransactionExecutor transactionExecutor;
    private volatile boolean closing;

    @EventListener(ContextClosedEvent.class)
    public void contextClosed() { closing = true; }

    @Override
    public void run(ApplicationArguments args) {
        backfillCanonicalScores();
    }

    public synchronized void backfillCanonicalScores() {
        refreshScores(true);
    }

    private void refreshScores(boolean reconcile) {
        if (closing) return;
        if (reconcile) transactionExecutor.execute(() -> {
            riskRepository.synchronizeScoringUsers();
            return null;
        });
        java.util.List<String> users = transactionExecutor.execute(() -> {
            RiskScoreModelView model = riskRepository.activeScoringModel()
                    .orElseThrow(() -> new BizException(500, "K4_ACTIVE_MODEL_REQUIRED"));
            if (!K4RiskScorer.isCurrentModelSnapshot(model)) {
                return java.util.List.of();
            }
            return riskRepository.pendingScoreUsers(model.version(), CHUNK_SIZE, reconcile);
        });
        for (String userNo : users) {
            if (closing) break;
            try {
                executeProjectionWithBoundedRetry(userNo);
            } catch (RuntimeException failure) {
                // Each user owns a physical transaction. Its rollback keeps the work for the next poll.
                log.error("K4 projection rolled back, queued for retry userNo={} cause={}",
                        userNo, failure.getClass().getSimpleName());
            }
        }
    }

    private void executeProjectionWithBoundedRetry(String userNo) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                transactionExecutor.execute(() -> {
                    projectOneUser(userNo);
                    return null;
                });
                return;
            } catch (PessimisticLockingFailureException transientLockFailure) {
                if (attempt == 2) {
                    throw transientLockFailure;
                }
            }
        }
    }

    private void projectOneUser(String userNo) {
        RiskScoreUserView current = riskRepository.beginScoreProjection(userNo).orElse(null);
        if (current == null) return; // Retired or already handled by a concurrent command.
        // Publishing a model can supersede the one that was active when the batch was selected.
        RiskScoreModelView model = riskRepository.activeScoringModel()
                .filter(K4RiskScorer::isCurrentModelSnapshot)
                .orElseThrow(() -> new BizException(500, "K4_ACTIVE_MODEL_REQUIRED"));
        RiskScoreRawInput input = riskRepository.scoringInput(userNo)
                .orElseThrow(() -> new BizException(500, "K4_SCORE_INPUT_MISSING_DURING_BACKFILL"));
        K4RiskScorer.ScoreResult result = scorer.score(input, model);
        RiskScoreUserView updated = riskRepository.refreshScoreProjection(
                userNo, current.rowVersion(), model, result.score(), result.contributions()).orElse(null);
        if (updated == null) {
            throw new BizException(409, "K4_SCORE_CONCURRENT_UPDATE_DURING_BACKFILL");
        }
        K4ScoreEventPublisher.publishScoreUpdated(eventOutboxService, current, updated);
    }

    /** Keeps newly registered and retired users aligned without requiring a service restart. */
    @Scheduled(fixedDelayString = "${nexion.risk.k4.sync-delay-ms:5000}", scheduler = "k4ScoreTaskScheduler")
    public synchronized void synchronizeRuntimeUsers() {
        refreshScores(false);
    }

    @Scheduled(cron = "${nexion.risk.k4.reconcile-cron:0 5 3 * * *}", scheduler = "k4ScoreTaskScheduler")
    public void reconcileDaily() {
        backfillCanonicalScores();
    }

}
