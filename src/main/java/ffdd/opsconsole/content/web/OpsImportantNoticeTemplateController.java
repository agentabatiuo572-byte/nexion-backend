package ffdd.opsconsole.content.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.OpsImportantNoticeTemplateService;
import ffdd.opsconsole.content.application.OpsImportantNoticeTemplateService.Overview;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/important-notices/templates")
public class OpsImportantNoticeTemplateController {
    private final OpsImportantNoticeTemplateService templates;

    @GetMapping
    @PreAuthorize("hasAuthority('content_i9_read')")
    public ApiResult<Overview> list() {
        return templates.list();
    }

    @PutMapping("/{eventKey}")
    @PreAuthorize("hasAuthority('content_i9_write')")
    public ApiResult<?> save(@PathVariable String eventKey,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String key,
            @RequestBody ObjectNode request) {
        return templates.save(eventKey, key, request);
    }
}
