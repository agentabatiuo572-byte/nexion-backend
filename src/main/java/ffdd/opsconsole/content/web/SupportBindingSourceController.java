package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.SupportBindingSourceService;
import ffdd.opsconsole.shared.api.ApiResult;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-workbench/binding-sources")
@RequiredArgsConstructor
public class SupportBindingSourceController {
    private final ProductionSupportPathGuard guard;
    private final SupportBindingSourceService sources;

    @GetMapping
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, Object>> current(@RequestParam MultiValueMap<String, String> parameters,
                                                   HttpServletResponse response) {
        guard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        return ApiResult.ok(sources.read(parameters, false));
    }

    @GetMapping("/daily")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String, Object>> daily(@RequestParam MultiValueMap<String, String> parameters,
                                                 HttpServletResponse response) {
        guard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        return ApiResult.ok(sources.read(parameters, true));
    }
}
