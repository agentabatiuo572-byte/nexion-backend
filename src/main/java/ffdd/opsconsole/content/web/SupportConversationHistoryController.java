package ffdd.opsconsole.content.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.SupportConversationHistoryService;
import ffdd.opsconsole.content.domain.ContentConversationMessagePage;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX+"/content/conversations")
@RequiredArgsConstructor
public class SupportConversationHistoryController {
    private final SupportConversationHistoryService history;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.content.application.RobotSupportService robotSupport;
    @GetMapping("/{conversationNo}/messages")
    @PreAuthorize("hasAuthority('service_m3_read')")
    @CustomerPhoneView("customerIdentity:customerId")
    public ApiResult<ContentConversationMessagePage> messages(@PathVariable String conversationNo,@RequestParam(required=false) Long beforeMessageId) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            var robots = robotSupport;
            if (robots == null) return ApiResult.fail(404, "CONVERSATION_NOT_FOUND");
            return ApiResult.ok(robots.history(conversationNo, beforeMessageId));
        }
        return ApiResult.ok(history.page(conversationNo,beforeMessageId));
    }
}
