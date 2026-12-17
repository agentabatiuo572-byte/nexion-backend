package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.SupportPayableOrderService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-workbench/customers")
@RequiredArgsConstructor
public class SupportPayableOrderController {
    private static final Set<String> SCOPE = Set.of("mode", "groupId", "agentId");
    private static final Set<String> LIST = Set.of("mode", "groupId", "agentId", "keyword", "pageNum", "pageSize",
            "expectedQueryVersion");
    private final ProductionSupportPathGuard guard;
    private final SupportPayableOrderService orders;

    @GetMapping("/payable-orders")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> customers(@RequestParam(required=false) ReadMode mode,
            @RequestParam(required=false) Long groupId, @RequestParam(required=false) Long agentId,
            @RequestParam(required=false) String keyword, @RequestParam(defaultValue="1") long pageNum,
            @RequestParam(defaultValue="20") int pageSize, @RequestParam(required=false) String expectedQueryVersion,
            @RequestParam MultiValueMap<String,String> parameters, HttpServletResponse response) {
        prepare(parameters, LIST, response);
        return ApiResult.ok(orders.customers(mode, groupId, agentId, keyword, pageNum, pageSize, expectedQueryVersion));
    }

    @GetMapping("/{customerId}/payable-orders")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> marker(@PathVariable long customerId, @RequestParam(required=false) ReadMode mode,
            @RequestParam(required=false) Long groupId, @RequestParam(required=false) Long agentId,
            @RequestParam MultiValueMap<String,String> parameters, HttpServletResponse response) {
        prepare(parameters, SCOPE, response);
        return ApiResult.ok(orders.marker(mode, groupId, agentId, customerId));
    }

    private void prepare(MultiValueMap<String,String> parameters, Set<String> allowed, HttpServletResponse response) {
        guard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        parameters.forEach((key, values) -> {
            if (!allowed.contains(key) || values.size() != 1 || (!"keyword".equals(key) && values.get(0).isBlank()))
                throw new BizException(422, "SUPPORT_PAYABLE_QUERY_INVALID");
        });
    }
}
