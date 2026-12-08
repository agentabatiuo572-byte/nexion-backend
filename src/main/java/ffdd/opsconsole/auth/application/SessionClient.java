package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.onboarding.application.IosModelPresetCatalog;
import java.util.Locale;

public final class SessionClient {
    public static final String PLATFORM_HEADER = "X-NexGrid-Client-Platform";
    public static final String REGISTRATION_PLATFORM_SQL = """
            CASE WHEN o.surface='H5' THEN 'h5'
                 WHEN o.surface='APP' AND o.client_platform='IOS' THEN 'ios'
                 WHEN o.surface='APP' AND o.client_platform='ANDROID' THEN 'android'
                 WHEN o.surface='APP' THEN 'appUnknown'
                 ELSE 'unknown' END
            """;

    private SessionClient() {
    }

    public static String platform(String group, String reportedPlatform, String deviceName) {
        if ("H5".equals(group)) return "H5";
        if (!"APP".equals(group)) return null;
        if (reportedPlatform != null) {
            String normalized = reportedPlatform.strip().toUpperCase(Locale.ROOT);
            if ("IOS".equals(normalized) || "ANDROID".equals(normalized)) return normalized;
        }
        if (deviceName != null) {
            for (String part : deviceName.split(" · ")) {
                if (part.startsWith("iOS")) return "IOS";
                if (part.startsWith("Android")) return "ANDROID";
            }
        }
        return "APP_UNKNOWN";
    }

    public static String model(String client, String deviceName) {
        if (client == null || "H5".equals(client) || deviceName == null || deviceName.isBlank()) return null;
        for (String part : deviceName.split(" · ")) {
            String name = part.strip();
            if (name.isEmpty() || name.startsWith("iOS") || name.startsWith("Android")
                    || "UVEL Phone App".equals(name)) continue;
            if (!"IOS".equals(client)) return name;
            String apple = name.startsWith("Apple ") ? name.substring(6) : name;
            return IosModelPresetCatalog.load().models().stream()
                    .filter(rule -> rule.id().equalsIgnoreCase(apple)
                            || rule.aliases().stream().anyMatch(apple::equalsIgnoreCase))
                    .findFirst().map(rule -> rule.model()).orElse(apple);
        }
        return null;
    }
}
