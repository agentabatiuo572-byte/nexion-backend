package ffdd.opsconsole.device.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Public, server-canonical E6 projection consumed by App/H5 before login. */
public record PlatformComputeConfigView(
        FeatureFlags featureFlags,
        Map<String, Object> publicStats,
        OnlineBonus onlineBonus,
        ComputeConfigView computerCompute,
        ComputeConfigView.PhoneBindingView phoneBinding,
        ShareConfig share,
        String updatedAt,
        List<String> interfaceLanguages,
        boolean inviteCodeRequired,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Presence presence) {
    public PlatformComputeConfigView(FeatureFlags featureFlags, Map<String, Object> publicStats, OnlineBonus onlineBonus,
            ComputeConfigView computerCompute, ComputeConfigView.PhoneBindingView phoneBinding, ShareConfig share,
            String updatedAt, List<String> interfaceLanguages, boolean inviteCodeRequired) {
        this(featureFlags, publicStats, onlineBonus, computerCompute, phoneBinding, share, updatedAt,
                interfaceLanguages, inviteCodeRequired, null);
    }

    public PlatformComputeConfigView(FeatureFlags featureFlags, Map<String, Object> publicStats, OnlineBonus onlineBonus,
            ComputeConfigView computerCompute, ComputeConfigView.PhoneBindingView phoneBinding, ShareConfig share,
            String updatedAt) {
        this(featureFlags, publicStats, onlineBonus, computerCompute, phoneBinding, share, updatedAt, null, true);
    }
    public record FeatureFlags(
            boolean computeShareEnabled,
            boolean homeNewcomerTasksEnabled,
            boolean homeWeeklyPromoEnabled,
            boolean stakingVisible,
            boolean iosNativeChrome) {
        public FeatureFlags(boolean computeShareEnabled, boolean homeNewcomerTasksEnabled,
                boolean homeWeeklyPromoEnabled, boolean stakingVisible) {
            this(computeShareEnabled, homeNewcomerTasksEnabled, homeWeeklyPromoEnabled, stakingVisible, true);
        }
    }

    @com.fasterxml.jackson.annotation.JsonProperty
    public String version() {
        return Integer.toUnsignedString(Objects.hash(featureFlags, publicStats, onlineBonus, computerCompute,
                phoneBinding, share, interfaceLanguages, inviteCodeRequired, presence), 16);
    }

    public record OnlineBonus(BigDecimal h5BaseFactor, BigDecimal continuityFullHours) {
    }

    public record Presence(int heartbeatSeconds) {
    }

    public record ShareConfig(String baseUrl, List<ShareChannel> channels, AppDownload appDownload) {
    }

    public record ShareChannel(
            String key,
            String intentType,
            String textTemplate,
            String urlTemplate,
            String androidPackage,
            String iosScheme,
            boolean enabled) {
    }

    public record AppDownload(
            String officialUrl,
            String iosUrl,
            String androidUrl,
            String apkUrl,
            String version,
            Map<String, String> releaseNotes,
            String source) {
    }
}
