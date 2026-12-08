package ffdd.opsconsole.auth.web;

import ffdd.opsconsole.auth.application.AppUserProfileService;
import ffdd.opsconsole.auth.application.AppUserAvatarImageService;
import ffdd.opsconsole.auth.application.AppUserProfileService.UpdateNicknameRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotAccountService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/app/profile")
@RequiredArgsConstructor
public class AppUserProfileController {
    private final AppUserProfileService profileService;
    private final AppUserAvatarImageService avatarImages;
    @Autowired(required = false)
    private RobotAccountService robots;

    @GetMapping
    public ApiResult<Map<String, Object>> profile(Authentication authentication) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robots.appProfile(Long.parseLong(authentication.getName())));
        }
        return ApiResult.ok(profileService.profile(requireUser(authentication)));
    }

    @GetMapping("/nickname-candidates")
    public ApiResult<Map<String, List<String>>> nicknameCandidates(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(Map.of("candidates", requireRobots().nicknameCandidates(Long.parseLong(authentication.getName()))));
        }
        return ApiResult.ok(Map.of("candidates", profileService.nicknameCandidates(requireUser(authentication))));
    }

    @PutMapping
    public ApiResult<Map<String, Object>> updateNickname(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) UpdateNicknameRequest request) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobots().updateOwnNickname(Long.parseLong(authentication.getName()), idempotencyKey, request));
        }
        return ApiResult.ok(profileService.updateNickname(requireUser(authentication), idempotencyKey, request));
    }

    @PutMapping("/language")
    public ApiResult<Map<String, Object>> updateLanguage(
            Authentication authentication,
            @RequestBody(required = false) UpdateLanguageRequest request) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(requireRobots().updateOwnLanguage(Long.parseLong(authentication.getName()),
                    profileService.effectiveLanguage(request == null ? null : request.language())));
        }
        return ApiResult.ok(profileService.updateLanguage(
                requireUser(authentication), request == null ? null : request.language()));
    }

    private RobotAccountService requireRobots() {
        if (robots == null) throw new BizException(403, "ROBOT_OPERATION_FORBIDDEN");
        return robots;
    }

    @PostMapping(value = "/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResult<Map<String, Object>> uploadAvatar(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestPart("file") MultipartFile file) {
        if (robots != null && RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robots.changeOwnAvatar(Long.parseLong(authentication.getName()), idempotencyKey,
                    AppUserAvatarImageService.validateRobotUpload(file)));
        }
        return ApiResult.ok(profileService.uploadAvatar(requireUser(authentication), idempotencyKey, file));
    }

    @GetMapping("/avatar/image/{userId}/{revision}")
    public ResponseEntity<byte[]> avatarImage(
            HttpServletRequest request,
            @PathVariable String userId, @PathVariable String revision,
            @RequestParam(required = false) String asset,
            @RequestParam(required = false) String expires,
            @RequestParam(required = false) String signature) {
        if (!"GET".equals(request.getMethod())) {
            throw new BizException(405, "METHOD_NOT_ALLOWED");
        }
        var image = avatarImages.read(userId, revision, asset, expires, signature);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.contentType()))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(image.bytes());
    }

    private Long requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        try {
            long userId = Long.parseLong(authentication.getName());
            if (userId <= 0) throw new NumberFormatException("non-positive");
            return userId;
        } catch (RuntimeException ex) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
    }

    public record UpdateLanguageRequest(String language) { }
}
