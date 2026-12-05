package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.OpsWebsiteConsoleService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequiredArgsConstructor
public class OpsWebsiteConsoleController {
    private final OpsWebsiteConsoleService service;

    @GetMapping("/api/content/website/config")
    public ResponseEntity<ApiResult<Map<String, Object>>> publicConfig() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .body(service.publicConfig());
    }

    @GetMapping("/api/content/website/media")
    public ResponseEntity<byte[]> publicMedia(@RequestParam("objectKey") String objectKey) throws IOException {
        Optional<OpsWebsiteConsoleService.MediaStream> media = service.loadPublicMedia(objectKey);
        if (media.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        try (var stream = media.get().stream()) {
            byte[] bytes = stream.readAllBytes();
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic())
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.parseMediaType(media.get().contentType()))
                    .body(bytes);
        }
    }

    @GetMapping(OpsAdminApi.ADMIN_PREFIX + "/content/website/overview")
    @PreAuthorize("hasAuthority('content_i8_read')")
    public ApiResult<Map<String, Object>> overview() {
        return service.adminOverview();
    }

    @PutMapping(OpsAdminApi.ADMIN_PREFIX + "/content/website/config")
    @PreAuthorize("hasAuthority('content_i8_write')")
    public ApiResult<Map<String, Object>> saveAndPublish(@RequestBody(required = false) SaveRequest request) {
        if (request == null) {
            return ApiResult.fail(422, "WEBSITE_CONFIG_REQUIRED");
        }
        return service.saveAndPublish(request.config(), request.reason(), AdminActorResolver.resolve(null));
    }

    @PostMapping(OpsAdminApi.ADMIN_PREFIX + "/content/website/rollback")
    @PreAuthorize("hasAuthority('content_i8_write')")
    public ApiResult<Map<String, Object>> rollback(@RequestBody(required = false) RollbackRequest request) {
        if (request == null) {
            return ApiResult.fail(422, "TARGET_VERSION_REQUIRED");
        }
        return service.rollback(request.targetVersion(), request.reason(), AdminActorResolver.resolve(null));
    }

    @GetMapping(OpsAdminApi.ADMIN_PREFIX + "/content/website/media")
    @PreAuthorize("hasAuthority('content_i8_read')")
    public ResponseEntity<byte[]> adminPreviewMedia(@RequestParam("objectKey") String objectKey) throws IOException {
        return publicMedia(objectKey);
    }

    @PostMapping(value = OpsAdminApi.ADMIN_PREFIX + "/content/website/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('content_i8_write')")
    public ApiResult<Map<String, Object>> uploadSkuImage(
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String skuId,
            @RequestParam(required = false) String locale,
            @RequestParam(required = false) String slot,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey) {
        return service.uploadSkuImage(file, skuId, locale, slot, idempotencyKey, AdminActorResolver.resolve(null));
    }

    public record SaveRequest(Map<String, Object> config, String reason) { }

    public record RollbackRequest(Integer targetVersion, String reason) { }
}
