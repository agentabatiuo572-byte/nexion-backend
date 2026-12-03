package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.SupportOwnershipService.CustomerOrderAdvisorOptions;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class CustomerOrderAdvisorOptionsController {
    private final SupportOwnershipService supportOwnership;

    @GetMapping(OpsAdminApi.ADMIN_PREFIX + "/support-advisor-options")
    @PreAuthorize("hasAnyAuthority('finance_d1_read', 'finance_d2_read', 'device_e4_read')")
    public ApiResult<CustomerOrderAdvisorOptions> options() {
        return ApiResult.ok(supportOwnership.customerOrderAdvisors());
    }
}
