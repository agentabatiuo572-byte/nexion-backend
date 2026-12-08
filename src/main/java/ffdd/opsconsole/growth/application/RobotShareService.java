package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.application.AppGrowthEngagementService.ShareEventRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotShareService {
    private static final String SCOPE = "SHARE_EVENT:PRODUCTION";
    private static final String FACT = "SHARE_EVENT_FACT";
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;

    @Transactional(noRollbackFor = RetainedShareRejection.class)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> record(long user, ShareEventRequest request, String rawKey) {
        var share = AppGrowthEngagementService.normalizeShare(request);
        if (!"PRODUCTION".equals(share.sourceEnvironment()) || !share.runId().isEmpty()) {
            throw new BizException(409, "SHARE_EVENT_SCOPE_MISMATCH");
        }
        String key = AppGrowthEngagementService.reference(rawKey, "SHARE_IDEMPOTENCY_KEY_REQUIRED");
        accounts.lockActiveAccount(user);
        String factHash = share.channel() + "|" + share.surface() + "|PRODUCTION|";
        String requestHash = share.eventId() + "|" + factHash;
        ApiResult<Map> previous = commands.replay(user, SCOPE, key, requestHash, Map.class);
        if (previous != null) {
            if (previous.getCode() != 0) throw new RetainedShareRejection(previous.getCode(), previous.getMessage());
            return (ApiResult) previous;
        }
        boolean replay;
        try {
            replay = commands.replay(user, FACT, share.eventId(), factHash, Map.class) != null;
        } catch (BizException conflict) {
            if (!"IDEMPOTENCY_KEY_PAYLOAD_MISMATCH".equals(conflict.getMessage())) throw conflict;
            commands.record(user, SCOPE, key, requestHash, ApiResult.fail(conflict.getCode(), conflict.getMessage()));
            throw new RetainedShareRejection(conflict.getCode(), conflict.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverCanonical", true);
        body.put("source", "ROBOT_LEDGER");
        body.put("sourceEnvironment", "PRODUCTION");
        body.put("runId", "");
        body.put("eventId", share.eventId());
        body.put("questCode", null);
        body.put("status", "RECORDED");
        body.put("replay", replay);
        var result = ApiResult.ok(body);
        if (!replay) commands.record(user, FACT, share.eventId(), factHash, result);
        commands.record(user, SCOPE, key, requestHash, result);
        return result;
    }

    private static class RetainedShareRejection extends BizException {
        RetainedShareRejection(int code, String message) {
            super(code, message);
        }
    }
}
