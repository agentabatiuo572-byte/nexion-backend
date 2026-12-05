package ffdd.opsconsole.media.web;


import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.media.application.OpsMediaUploadService;
import ffdd.opsconsole.media.dto.UploadedAsset;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/media")
@RequiredArgsConstructor
public class OpsMediaController {
    private final OpsMediaUploadService uploadService;

    @PostMapping(value = "/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    // The H4 reward disposition needs its own evidence images, and the console uploads them as
    // domain=growth / usage=promotion-evidence. Only the reward disposition authorities may use that
    // purpose; every other purpose keeps its existing rule, so this grants no E1, banner or general
    // media write and the plain H4 read authority still cannot upload.
    @PreAuthorize("hasAuthority('device_e1_write')"
            + " or (hasAuthority('content_i8_write') and #domain == 'content' and #usage == 'website-sku-image')"
            + " or (hasAuthority('growth_promotion_edit') and #domain == 'growth' and #usage == 'promotion-banner')"
            + " or (#domain == 'growth' and #usage == 'promotion-evidence'"
            + " and hasAnyAuthority('growth_promotion_reward_cancel', 'growth_promotion_reward_reverse', 'growth_promotion_reward_resolve'))")
    public ApiResult<UploadedAsset> upload(
            @RequestPart("file") MultipartFile file,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String usage,
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String entityId,
            @RequestParam(required = false) String operator) {
        return ApiResult.ok(uploadService.upload(
                file, idempotencyKey, domain, usage, entityType, entityId,
                AdminActorResolver.resolve(null)));
    }

    @GetMapping("/uploads/{assetId}/preview-url")
    @PreAuthorize("(hasAuthority('device_e1_read') and @opsMediaUploadService.isSkuAsset(#assetId)) or (hasAnyAuthority('growth_promotion_read', 'growth_promotion_edit') and @opsMediaUploadService.isPromotionBannerAsset(#assetId))")
    public ApiResult<UploadedAsset> previewUrl(@PathVariable String assetId) {
        return ApiResult.ok(uploadService.refreshPreviewUrl(assetId));
    }
}
