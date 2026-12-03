package ffdd.opsconsole.shared.security;

import ffdd.opsconsole.content.performanceexport.SupportPerformanceExportService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ExportMaskingOptionsController {
    private final ExportMaskingAuthorization maskingAuthorization;
    private final SupportPerformanceExportService performanceExports;

    @GetMapping("/api/admin/exports/masking-options")
    public ApiResult<Map<String, List<String>>> maskingOptions(Authentication authentication) {
        if (!maskingAuthorization.canComplete(authentication)) {
            return ApiResult.ok(Map.of("selectable", List.of()));
        }

        Set<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
        List<String> selectable = new ArrayList<>();
        if (authorities.contains("platform_a2_export")) selectable.add("A2_AUDIT");
        if (authorities.contains("finance_d4_export") && hasDomainRead(authorities, "finance_d4_")) {
            selectable.add("D4_BILLS");
        }
        if (authorities.contains("network_f5_export")) selectable.add("F5_COMMISSIONS");
        if (authorities.contains("emergency_j3_export")) selectable.add("J3_TAMPER_REPORT");
        if (authorities.contains("bi_l3_export_detail")) selectable.add("L3_FINANCE_DETAIL");
        if (authorities.contains("bi_l4_export_tree") && hasDomainRead(authorities, "bi_")) {
            selectable.add("L4_NETWORK_TREE");
        }
        if (performanceExports.canSelectCompleteCustomerDetail()) selectable.add("M_PERFORMANCE_CUSTOMER_DETAIL");
        return ApiResult.ok(Map.of("selectable", List.copyOf(selectable)));
    }

    private static boolean hasDomainRead(Set<String> authorities, String domain) {
        return authorities.stream().anyMatch(authority -> authority.startsWith(domain) && authority.endsWith("_read"));
    }
}
