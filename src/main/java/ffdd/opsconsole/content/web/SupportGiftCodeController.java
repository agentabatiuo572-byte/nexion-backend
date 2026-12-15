package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.SupportGiftCodeQueries;
import ffdd.opsconsole.shared.api.ApiResult;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-workbench/customers/{customerId}")
@RequiredArgsConstructor
@PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
public class SupportGiftCodeController {
    private final SupportGiftCodeQueries gifts;

    @GetMapping("/gift-codes")
    public ApiResult<SupportGiftCodeQueries.Claims> claims(@PathVariable long customerId,
            @RequestParam(defaultValue = "1") long pageNum, @RequestParam(defaultValue = "20") int pageSize,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return ApiResult.ok(gifts.claims(customerId, pageNum, pageSize));
    }

    @GetMapping("/gift-code-attempts")
    public ApiResult<SupportGiftCodeQueries.Attempts> attempts(@PathVariable long customerId,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return ApiResult.ok(gifts.attempts(customerId));
    }
}
