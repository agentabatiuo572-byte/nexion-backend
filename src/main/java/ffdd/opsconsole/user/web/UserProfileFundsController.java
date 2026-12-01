package ffdd.opsconsole.user.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.user.application.UserProfileFundsService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/users/profiles/{userKey}")
@PreAuthorize("hasAnyAuthority('user_c1_read','user_c1hub_read')")
@RequiredArgsConstructor
public class UserProfileFundsController {
    private final UserProfileFundsService funds;

    @GetMapping("/fund-summary")
    public ApiResult<Map<String, Object>> summary(@PathVariable String userKey) {
        return ApiResult.ok(funds.summary(userKey));
    }

    @GetMapping("/flows")
    public ApiResult<Map<String, Object>> flows(@PathVariable String userKey,
            @RequestParam(defaultValue = "1") long pageNum, @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String currency, @RequestParam(required = false) String status,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String kind, @RequestParam(required = false) String group) {
        return ApiResult.ok(funds.flows(userKey, pageNum, pageSize, currency, status, from, to, kind, group));
    }
}
