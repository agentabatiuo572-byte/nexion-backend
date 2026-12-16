package ffdd.opsconsole.team.application;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@PrimaryOnly
@Order(0)
@RequiredArgsConstructor
class RankHowRevisionInitializer implements ApplicationRunner {
    private final PublishedRankHowPolicyService policy;

    @Override
    public void run(ApplicationArguments arguments) {
        policy.publishRevisedDefaultOnce();
    }
}
