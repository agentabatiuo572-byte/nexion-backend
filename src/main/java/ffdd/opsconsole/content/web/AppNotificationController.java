package ffdd.opsconsole.content.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.content.application.AppNotificationService;
import ffdd.opsconsole.content.domain.AppNotificationPage;
import ffdd.opsconsole.content.domain.NotificationActionResult;
import ffdd.opsconsole.content.dto.NotificationActionRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
public class AppNotificationController {
    private final AppNotificationService service;

    @GetMapping
    public ApiResult<AppNotificationPage> page(
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String category,
            Authentication authentication) {
        return RobotAppSessionService.isRobot(authentication)
                ? service.page(Long.valueOf(authentication.getName()), cursor, priority, limit, category, true)
                : service.page(authenticatedUserId(authentication), cursor, priority, limit, category);
    }

    @PostMapping("/{notificationId}/read")
    public ApiResult<Void> markRead(@PathVariable Long notificationId, Authentication authentication) {
        return RobotAppSessionService.isRobot(authentication)
                ? service.markRead(Long.valueOf(authentication.getName()), notificationId, true)
                : service.markRead(authenticatedUserId(authentication), notificationId);
    }

    @PostMapping("/{notificationId}/actions")
    public ApiResult<NotificationActionResult> recordAction(
            @PathVariable Long notificationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody NotificationActionRequest request,
            Authentication authentication) {
        String action = request == null ? null : request.action();
        return RobotAppSessionService.isRobot(authentication)
                ? service.recordAction(Long.valueOf(authentication.getName()), notificationId, action, idempotencyKey, true)
                : service.recordAction(authenticatedUserId(authentication), notificationId, action, idempotencyKey);
    }

    @PostMapping("/read-all")
    public ApiResult<Integer> markAllRead(Authentication authentication) {
        return RobotAppSessionService.isRobot(authentication)
                ? service.markAllRead(Long.valueOf(authentication.getName()), true)
                : service.markAllRead(authenticatedUserId(authentication));
    }

    @DeleteMapping("/read")
    public ApiResult<Integer> clearRead(Authentication authentication) {
        return RobotAppSessionService.isRobot(authentication)
                ? service.clearRead(Long.valueOf(authentication.getName()), true)
                : service.clearRead(authenticatedUserId(authentication));
    }

    @DeleteMapping("/{notificationId}")
    public ApiResult<Void> delete(@PathVariable String notificationId, Authentication authentication) {
        boolean robot = RobotAppSessionService.isRobot(authentication);
        Long userId = robot ? Long.valueOf(authentication.getName()) : authenticatedUserId(authentication);
        Long id;
        try {
            id = Long.valueOf(notificationId);
        } catch (NumberFormatException ex) {
            id = null;
        }
        return service.delete(userId, id, robot);
    }

    private Long authenticatedUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null) {
            return null;
        }
        if (!(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) {
            return null;
        }
        try {
            long userId = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return userId > 0 ? userId : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
