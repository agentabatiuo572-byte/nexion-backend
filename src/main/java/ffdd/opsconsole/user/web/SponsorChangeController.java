package ffdd.opsconsole.user.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.user.application.SponsorChangeService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/users/profiles/{userKey}/sponsor-change")
@PreAuthorize("@superAdminAuthorization.isSuperAdmin(authentication)")
@RequiredArgsConstructor
public class SponsorChangeController {
    private final SponsorChangeService changes;

    @GetMapping("/candidate")
    public ApiResult<ObjectNode> candidate(@PathVariable String userKey, @RequestParam String type,
            @RequestParam String value, @RequestParam(required = false) String countryCode) {
        return ApiResult.ok(changes.candidate(userKey, type, value, countryCode));
    }

    @GetMapping("/preview")
    public ApiResult<ObjectNode> preview(@PathVariable String userKey, @RequestParam String newSponsor) {
        return ApiResult.ok(changes.preview(userKey, newSponsor));
    }
}
