package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.finance.application.OpsFinanceChannelsService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class OpsFinanceChannelsController {
    private final OpsFinanceChannelsService channels;

    @GetMapping("/api/admin/finance/channels/overview")
    @PreAuthorize("hasAnyAuthority('finance_d1_read','finance_d5_read','finance_d7_read','emergency_j1_read')")
    public ApiResult<Map<String,Object>> overview(Authentication authentication) {
        return ApiResult.ok(channels.overview(authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).collect(Collectors.toSet())));
    }
}
