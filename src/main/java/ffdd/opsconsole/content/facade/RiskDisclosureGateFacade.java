package ffdd.opsconsole.content.facade;

import ffdd.opsconsole.shared.api.ApiResult;

/** Server-side compliance gate for real business operations. */
public interface RiskDisclosureGateFacade {
    ApiResult<Void> checkUserGate(Long userId, String actionKey, String businessFlowId);

    /** Performs the same disclosure decision without recording a blocked action. */
    default ApiResult<Void> previewUserGate(Long userId, String actionKey) {
        return ApiResult.fail(503, "DISCLOSURE_GATE_DECISION_UNAVAILABLE");
    }
}
