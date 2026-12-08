package ffdd.opsconsole.content.domain;

import java.util.Locale;
import org.springframework.util.StringUtils;

public record NotificationCapRuleView(
        String tier,
        String cap,
        String policy,
        boolean locked) {
    public Integer retentionLimit() {
        if (locked || "critical".equalsIgnoreCase(tier)) return null;
        return parseCap(tier, cap);
    }

    public static int parseCap(String tier, String cap) {
        int fallback = switch (tier.toLowerCase(Locale.ROOT)) {
            case "high" -> 50;
            case "low" -> 30;
            default -> 200;
        };
        if (!StringUtils.hasText(cap)) return fallback;
        try {
            return Math.max(1, Math.min(Integer.parseInt(cap.replaceFirst("^\\D*(\\d+).*$", "$1")), 10000));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
