package ffdd.opsconsole.content.domain;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public record AppNotificationView(
        Long id,
        String kind,
        String priority,
        String title,
        String body,
        String ctaLabel,
        String ctaHref,
        LocalDateTime createdAt,
        LocalDateTime readAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Map<String,Object> earning,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String noticeNo) {
    public AppNotificationView(Long id,String kind,String priority,String title,String body,String ctaLabel,
            String ctaHref,LocalDateTime createdAt,LocalDateTime readAt,Map<String,Object> earning) {
        this(id,kind,priority,title,body,ctaLabel,ctaHref,createdAt,readAt,earning,null);
    }

    private static final Set<String> PROTECTED_KINDS = Set.of(
            "earning_first", "earning_realtime", "earning_daily", "earning_half_hourly");
    private static final String APP_TRIM_CHARACTERS = "[\\x{0009}-\\x{000D}\\x{0020}\\x{00A0}\\x{1680}\\x{2000}-\\x{200A}"
            + "\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}]";
    public static final String APP_TEXT_TRIM_REGEX = "^" + APP_TRIM_CHARACTERS + "+|" + APP_TRIM_CHARACTERS + "+$";
    private static final Pattern APP_TRIM = Pattern.compile(APP_TEXT_TRIM_REGEX);

    @com.fasterxml.jackson.annotation.JsonProperty
    public boolean deletable() {
        return isDeletable(kind, priority);
    }

    public static boolean isDeletable(String kind, String priority) {
        return (priority == null || !"critical".equalsIgnoreCase(APP_TRIM.matcher(priority).replaceAll("")))
                && (kind == null || !PROTECTED_KINDS.contains(APP_TRIM.matcher(kind).replaceAll("").toLowerCase(Locale.ROOT)));
    }

    public AppNotificationView {
        ctaHref = withoutRetiredStakingHref(ctaHref);
    }

    /** Existing callers keep the nine-argument shape; only earning rows carry the map. */
    public AppNotificationView(Long id,String kind,String priority,String title,String body,String ctaLabel,
            String ctaHref,LocalDateTime createdAt,LocalDateTime readAt) {
        this(id,kind,priority,title,body,ctaLabel,ctaHref,createdAt,readAt,null);
    }

    public static String withoutRetiredStakingHref(String href) {
        String target = href == null ? "" : href.trim();
        return "/pages/staking/staking".equals(target) || "/staking".equals(target) ? "" : href;
    }
}
