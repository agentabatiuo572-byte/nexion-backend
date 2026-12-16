package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import ffdd.opsconsole.shared.outbox.EventOutboxMessage;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@PrimaryOnly
@RequiredArgsConstructor
@Slf4j
public class ReferralRewardRegistrationListener {
    private final OpsReferralRewardService rewards;
    // The next scheduled round covers backpressure or a failed immediate attempt.
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100), task -> {
                Thread thread = new Thread(task, "h8-registration-reward");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    @EventListener
    public void registered(EventOutboxMessage message) {
        if (!"auth.register_completed".equals(message.getEventType())
                || !"USER_REGISTRATION".equals(message.getAggregateType())
                || !Boolean.TRUE.equals(message.getServerAuthoritative()) || !rewards.automaticSettlementRuntime()) return;
        executor.execute(() -> {
            try {
                rewards.settleImmediateReward(Long.parseLong(message.getAggregateId()));
            } catch (RuntimeException failed) {
                log.debug("H8 immediate registration reward deferred: {}", failed.getMessage());
            }
        });
    }

    @PreDestroy
    void close() {
        executor.shutdown();
    }
}
