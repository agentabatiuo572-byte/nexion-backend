package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.mapper.SupportAgentMapper;
import lombok.RequiredArgsConstructor;

@ApplicationService
@RequiredArgsConstructor
public class SupportAdvisorLinks {
    private final SupportAgentMapper agents;

    public record Advisor(long advisorId, String imTool, String imLink) {}

    public int missingCount() {
        return agents.countMissingImLinks();
    }

    public Advisor current(long userId) {
        var row = agents.currentAdvisorIm(userId);
        if (row == null || row.imLink() == null || !SupportAgentIm.valid(row.imTool(), row.imLink())) return null;
        return new Advisor(row.advisorId(), row.imTool(), row.imLink());
    }
}
