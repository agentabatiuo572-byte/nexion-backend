package ffdd.opsconsole.platform.dto;

import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import java.util.LinkedHashMap;
import java.util.List;

public record AuditOperationProposalRequest(
        String action,
        String obj,
        String beforeValue,
        String afterValue,
        String operator,
        String operatorRole,
        String type,
        Boolean amplifies,
        Boolean sos,
        String roleGate,
        String reason,
        String sourceDomain,
        AuditReplayCommand command,
        AuditLockTarget target,
        List<AuditLockTarget> targets) {
    public AuditOperationProposalRequest {
        // Normalize before both the A2 fingerprint and the saved proposal snapshot are built.
        if (command != null && "A".equalsIgnoreCase(command.domain()) && "a1_account_create".equals(command.op())
                && command.params() != null && command.params().get("alias") instanceof String alias) {
            var params = new LinkedHashMap<>(command.params());
            params.put("alias", alias.strip());
            command = new AuditReplayCommand(command.domain(), command.op(), params);
        }
    }
}
