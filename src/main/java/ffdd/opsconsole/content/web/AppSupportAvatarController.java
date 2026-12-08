package ffdd.opsconsole.content.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;

import ffdd.opsconsole.content.application.SupportAdminAvatarService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/app/support/advisor/avatar")
@RequiredArgsConstructor
public class AppSupportAvatarController {
    private final SupportAdminAvatarService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.content.application.RobotSupportService robots;
    @GetMapping("/{adminId}")
    public ResponseEntity<byte[]> content(@PathVariable Long adminId,
            org.springframework.security.core.Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (robots == null || !robots.canReadEvent(Long.parseLong(authentication.getName()), adminId)) {
                throw new ffdd.opsconsole.shared.exception.BizException(404, "AVATAR_NOT_FOUND");
            }
            return OpsSupportAdminAvatarController.image(service.assignedAdvisorContent(adminId));
        }
        return OpsSupportAdminAvatarController.image(service.content(adminId, true));
    }
}
