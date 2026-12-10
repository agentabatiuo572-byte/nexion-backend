package ffdd.opsconsole.device.web;

import ffdd.opsconsole.device.application.OpsDeviceService;
import ffdd.opsconsole.device.domain.PlatformComputeConfigView;
import ffdd.opsconsole.growth.application.GrowthPublicStatsService;
import ffdd.opsconsole.growth.application.OpsGrowthService;
import ffdd.opsconsole.platform.application.PlatformExperienceConfigService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class PlatformComputeConfigController {
    private final OpsDeviceService deviceService;
    private final GrowthPublicStatsService publicStatsService;
    private final OpsGrowthService growthService;
    private final PlatformExperienceConfigService experienceConfigService;
    private final PlatformConfigFacade platformConfig;
    @org.springframework.beans.factory.annotation.Value("${nexion.client-reporting.heartbeat-seconds:-1}")
    private int heartbeatSeconds;
    @org.springframework.beans.factory.annotation.Value("${nexion.deployment.public-test:false}")
    private boolean publicTest;

    @GetMapping("/api/config/platform")
    public ApiResult<PlatformComputeConfigView> platformConfig(
            @RequestParam(name = "officialLinkFragments", defaultValue = "false") boolean officialLinkFragments) {
        ApiResult<PlatformComputeConfigView> computeResult = deviceService.platformComputeConfig();
        if (computeResult.getCode() != 0 || computeResult.getData() == null) {
            return computeResult;
        }
        ApiResult<java.util.Map<String, Object>> publicStats = publicStatsService.publicProjection();
        if (publicStats.getCode() != 0) {
            return ApiResult.fail(publicStats.getCode(), publicStats.getMessage());
        }
        ApiResult<OpsGrowthService.HomeFeatureFlags> homeFlags = growthService.platformHomeFeatureFlags();
        if (homeFlags.getCode() != 0 || homeFlags.getData() == null) {
            return ApiResult.fail(homeFlags.getCode(), homeFlags.getMessage());
        }
        ApiResult<PlatformComputeConfigView.ShareConfig> experience = experienceConfigService.publicConfig(officialLinkFragments);
        if (experience.getCode() != 0 || experience.getData() == null) {
            return ApiResult.fail(experience.getCode(), experience.getMessage());
        }
        PlatformComputeConfigView compute = computeResult.getData();
        OpsGrowthService.HomeFeatureFlags flags = homeFlags.getData();
        PlatformComputeConfigView.FeatureFlags featureFlags = new PlatformComputeConfigView.FeatureFlags(
                compute.featureFlags().computeShareEnabled(), flags.homeNewcomerTasksEnabled(), flags.homeWeeklyPromoEnabled(),
                false, // 质押 App 可见开关已退役
                !"off".equalsIgnoreCase(platformConfig.activeValue(PlatformConfigFacade.IOS_NATIVE_CHROME_CONFIG_KEY).orElse("on")));
        int interval = heartbeatSeconds == -1 && publicTest ? 60 : heartbeatSeconds;
        return ApiResult.ok(new PlatformComputeConfigView(
                featureFlags, publicStats.getData(), compute.onlineBonus(),
                compute.computerCompute(), compute.phoneBinding(), experience.getData(), compute.updatedAt(),
                experienceConfigService.interfaceLanguages(), platformConfig.registrationInviteCodeRequired(),
                interval >= 30 && interval <= 60 ? new PlatformComputeConfigView.Presence(interval) : null));
    }
}
