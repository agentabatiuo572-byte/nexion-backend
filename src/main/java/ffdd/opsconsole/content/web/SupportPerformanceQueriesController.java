package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.SupportLeaderboardService;
import ffdd.opsconsole.content.application.SupportPerformanceReadService;
import ffdd.opsconsole.content.application.SupportWorkbenchService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-workbench")
@RequiredArgsConstructor
public class SupportPerformanceQueriesController {
    private final ProductionSupportPathGuard guard;
    private final SupportPerformanceReadService performance;
    private final SupportLeaderboardService leaderboard;
    private final SupportWorkbenchService workbench;
    private final org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.content.application.RobotSupportService> robotSupport;

    @GetMapping("/capabilities")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, String>> capabilities() {
        guard.requireOpsWriteAllowed();
        return ApiResult.ok(Map.of("B310","supported", "B311","supported", "B312","supported",
                "B313","supported", "B314","supported", "B315","supported", "B316","supported", "B317","supported"));
    }

    @GetMapping(value = "/analytics", params = "metricVersion")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, Object>> analytics(@RequestParam MultiValueMap<String, String> parameters) {
        guard.requireOpsWriteAllowed();
        return ApiResult.ok(performance.analytics(parameters));
    }

    @GetMapping(value = {"/leaderboard", "/leaderboard/{agentId}"}, params = "metricVersion")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, Object>> leaderboard(@RequestParam MultiValueMap<String, String> parameters,
            @PathVariable(required = false) Long agentId) {
        guard.requireOpsWriteAllowed();
        return ApiResult.ok(leaderboard.performance(parameters, agentId));
    }

    @GetMapping(value = {"/customers/{customerId}", "/customers/{customerId}/360"}, params = "metricVersion")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, Object>> customer(@PathVariable long customerId,
            @RequestParam MultiValueMap<String, String> parameters) {
        guard.requireOpsWriteAllowed();
        var robots = robotSupport.getIfAvailable();
        if (robots != null && robots.handlesCustomer(customerId)) {
            return ApiResult.ok(robots.customerDetail(customerId));
        }
        return ApiResult.ok(performance.customer(customerId, parameters, () -> workbench.detail(customerId)));
    }
}
