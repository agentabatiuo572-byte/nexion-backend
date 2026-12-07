package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.finance.cregis.CregisDepositService;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditTraceContext;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/deposits")
@RequiredArgsConstructor
@Slf4j
public class CregisDepositController {
    private final CregisDepositService service;

    @GetMapping("/policy")
    public ApiResult<Map<String,Object>> policy(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) {
            var networks = java.util.Arrays.stream(CregisNetwork.values()).map(network -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("network", network.network());
                row.put("enabled", false);
                row.put("state", "UNAVAILABLE");
                row.put("disabledReason", "ROBOT_OPERATION_FORBIDDEN");
                for (String field : List.of("confirmations", "feeUsdt", "minDepositUsdt", "feeUsdtExact", "minDepositUsdtExact")) {
                    row.put(field, null);
                }
                return row;
            }).toList();
            return ApiResult.ok(Map.of("networks", networks));
        }
        user(auth);
        return ApiResult.ok(service.networkPolicy());
    }

    @GetMapping("/address")
    public ApiResult<Map<String, Object>> address(@RequestParam String network, Authentication auth) {
        String traceId = AuditTraceContext.currentTraceId();
        long started = System.nanoTime();
        CregisNetwork selected;
        try { selected=CregisNetwork.fromNetwork(network); }
        catch(IllegalArgumentException unsupported) {
            log.info("Cregis deposit address result traceId={} outcome=FAILED apiCode=422 reason=DEPOSIT_NETWORK_UNAVAILABLE elapsedMs={}",
                    traceId,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            return ApiResult.fail(422,"DEPOSIT_NETWORK_UNAVAILABLE");
        }
        try {
            var result = service.address(selected,user(auth));
            String outcome = result.containsKey("address") ? "ADDRESS_READY" : "NO_ADDRESS";
            log.info("Cregis deposit address result traceId={} network={} outcome={} reason={} elapsedMs={}",
                    traceId,selected,outcome,result.get("reason"),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            return ApiResult.ok(result);
        } catch (RuntimeException failure) {
            int code = failure instanceof BizException rejected ? rejected.getCode() : 500;
            log.warn("Cregis deposit address result traceId={} network={} outcome=FAILED apiCode={} cause={} elapsedMs={}",
                    traceId,selected,code,failure.getClass().getSimpleName(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            throw failure;
        }
    }

    @GetMapping
    public ApiResult<List<Map<String, Object>>> deposits(Authentication auth) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(List.of());
        return ApiResult.ok(service.deposits(user(auth)));
    }

    private long user(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(details.get("subjectType"))) throw new BizException(401, "USER_AUTH_REQUIRED");
        try { long id = Long.parseLong(String.valueOf(auth.getPrincipal())); if (id > 0) return id; }
        catch (NumberFormatException ignored) { }
        throw new BizException(401, "USER_AUTH_REQUIRED");
    }
}
