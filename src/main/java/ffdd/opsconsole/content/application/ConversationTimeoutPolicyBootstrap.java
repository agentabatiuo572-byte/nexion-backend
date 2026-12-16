package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.mapper.ConversationTimeoutPolicyMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly
@RequiredArgsConstructor
public class ConversationTimeoutPolicyBootstrap {
    private final ConversationTimeoutPolicyMapper mapper;
    private final ProductionSupportPathGuard productionPathGuard;

    @PostConstruct
    public void initialize() {
        if (!productionPathGuard.productionSupportAutomationAllowed()) return;
        mapper.ensurePolicyTable();
        mapper.ensureEventTable();
        mapper.insertDefaultPolicy();
        mapper.upgradeLegacyDefaultPolicy();
    }
}
