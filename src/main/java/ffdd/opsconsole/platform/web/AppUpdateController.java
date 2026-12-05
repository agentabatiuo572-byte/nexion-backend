package ffdd.opsconsole.platform.web;

import ffdd.opsconsole.platform.application.AppUpdateService;
import ffdd.opsconsole.platform.application.AppUpdateApkService;
import ffdd.opsconsole.platform.application.AppUpdateService.Command;
import ffdd.opsconsole.platform.application.AppUpdateService.AdminView;
import ffdd.opsconsole.platform.application.AppUpdateService.PublicView;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequiredArgsConstructor
public class AppUpdateController {
    private final AppUpdateService updates;
    private final AppUpdateApkService apks;

    @GetMapping("/api/app/updates/current")
    public ApiResult<PublicView> current(@RequestParam String platform, @RequestParam int build,
            @RequestParam(required = false) Integer resourceBuild, @RequestParam(required = false) String appId,
            @RequestParam(required = false) String hostPackage, @RequestParam(defaultValue = "false") boolean managedApk,
            @RequestParam(defaultValue = "false") boolean signingInstaller) {
        return ApiResult.ok(updates.current(platform, build, resourceBuild, appId, hostPackage, managedApk, signingInstaller));
    }

    @GetMapping("/api/admin/platform/app-updates")
    @PreAuthorize("hasAuthority('platform_a3_read')")
    public ApiResult<AdminView> overview(@RequestParam String platform, Authentication admin) {
        return ApiResult.ok(updates.overview(platform, admin));
    }

    @PostMapping(value = "/api/admin/platform/app-updates/android/apk", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('platform_a3_read') and hasAuthority('platform_a3_write')")
    public ApiResult<AppUpdateApkService.Registered> uploadApk(@RequestPart("apk") MultipartFile file) {
        return ApiResult.ok(apks.upload(file));
    }

    @RequestMapping(value = AppUpdateApkService.DOWNLOAD_PATH + "{hash}.apk", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<StreamingResponseBody> apk(@PathVariable String hash, HttpServletRequest request) {
        return downloadApk(hash, request);
    }

    @RequestMapping(value = AppUpdateApkService.PRODUCTION_DOWNLOAD_PATH + "{hash}.apk", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<StreamingResponseBody> productionApk(@PathVariable String hash, HttpServletRequest request) {
        return apks.production() ? downloadApk(hash, request) : ResponseEntity.notFound().build();
    }

    private ResponseEntity<StreamingResponseBody> downloadApk(String hash, HttpServletRequest request) {
        if (!apks.published(hash)) return ResponseEntity.notFound().build();
        var headers = ResponseEntity.ok().contentType(MediaType.parseMediaType(AppUpdateApkService.MIME))
                .header("Cache-Control", "private, no-store").header("Content-Disposition", "attachment; filename=UVEL.apk");
        if ("HEAD".equals(request.getMethod())) return headers.build();
        return headers.body(output -> {
            try (var body = apks.open(hash)) { body.transferTo(output); }
        });
    }

    @PostMapping("/api/admin/platform/app-updates/{platform}/{action}")
    @PreAuthorize("hasAuthority('platform_a3_read') and hasAnyAuthority('platform_a3_write','platform_a2_operation_approve')")
    public ApiResult<AdminView> change(@PathVariable String platform, @PathVariable String action,
            @RequestBody Command request, Authentication admin) {
        return ApiResult.ok(updates.change(platform, action, request, admin));
    }
}
