package ffdd.opsconsole.team.application;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(0)
@RequiredArgsConstructor
class RankHowRevisionInitializer implements ApplicationRunner {
    private final PublishedRankHowPolicyService policy;

    @Override
    public void run(ApplicationArguments arguments) {
        policy.publishRevisedDefaultOnce();
    }
}
