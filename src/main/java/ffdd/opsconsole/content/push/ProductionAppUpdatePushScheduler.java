package ffdd.opsconsole.content.push;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
@ConditionalOnProperty(prefix = "native-push", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ProductionAppUpdatePushScheduler {
    private final NativePushDispatcher dispatcher;
    private final Environment environment;

    @Scheduled(fixedDelayString = "${native-push.dispatch-delay-ms:15000}")
    public void dispatch() {
        if (!environment.getProperty("native-push.scheduler-enabled", Boolean.class, false)) {
            dispatcher.tickProductionAppUpdates();
        }
    }
}
