package ffdd.opsconsole.bi.domain;

import java.time.LocalDateTime;
import java.util.Locale;

public record BiReportView(
        String reportId,
        String name,
        String type,
        String cycle,
        String format,
        String scope,
        String fields,
        Long rowCount,
        Boolean containsPii,
        String maskingPolicy,
        String status,
        String note,
        String lastAction,
        LocalDateTime lastActionAt,
        String reason,
        Boolean snapshotAvailable,
        LocalDateTime requestedAt) {
    public static final String LEGACY_SNAPSHOT_RETIRED = "BI_REPORT_LEGACY_SNAPSHOT_RETIRED";
    public static final String LEGACY_SNAPSHOT_RETIREMENT_REASON = "历史明文导出不再提供下载";

    public BiReportView {
        if (isLegacySnapshotRetired(type, containsPii, maskingPolicy, status, reason)) {
            snapshotAvailable = false;
        }
    }

    public boolean hasMaskedSnapshotPolicy() {
        return isMasked(maskingPolicy);
    }

    public boolean legacySnapshotRetired() {
        return isLegacySnapshotRetired(type, containsPii, maskingPolicy, status, reason);
    }

    private static boolean isLegacySnapshotRetired(
            String type, Boolean containsPii, String maskingPolicy, String status, String reason) {
        if ("PENDING_SPLIT_CONFIRM".equalsIgnoreCase(status) || LEGACY_SNAPSHOT_RETIREMENT_REASON.equals(reason)) {
            return true;
        }
        String policy = maskingPolicy == null ? "" : maskingPolicy.trim().toUpperCase(Locale.ROOT);
        if (policy.contains("DECRYPTED") || policy.contains("RAW") || policy.contains("UNMASKED")
                || policy.startsWith("PLAIN") || policy.contains("明文") || policy.contains("解密")) return true;
        return (Boolean.TRUE.equals(containsPii) || "NETWORK_TREE".equalsIgnoreCase(type)) && !isMasked(maskingPolicy);
    }

    private static boolean isMasked(String policy) {
        String value = policy == null ? "" : policy.trim();
        return "MASKED".equalsIgnoreCase(value) || "PARTIAL".equalsIgnoreCase(value);
    }

    public BiReportView(
            String reportId,
            String name,
            String type,
            String cycle,
            String format,
            String scope,
            String fields,
            Long rowCount,
            Boolean containsPii,
            String maskingPolicy,
            String status,
            String note,
            String lastAction,
            LocalDateTime lastActionAt,
            String reason,
            Boolean snapshotAvailable) {
        this(reportId, name, type, cycle, format, scope, fields, rowCount, containsPii, maskingPolicy,
                status, note, lastAction, lastActionAt, reason, snapshotAvailable, null);
    }

    public BiReportView(
            String reportId,
            String name,
            String type,
            String cycle,
            String format,
            String scope,
            String fields,
            Long rowCount,
            Boolean containsPii,
            String maskingPolicy,
            String status,
            String note,
            String lastAction,
            LocalDateTime lastActionAt,
            String reason) {
        this(reportId, name, type, cycle, format, scope, fields, rowCount, containsPii, maskingPolicy,
                status, note, lastAction, lastActionAt, reason, false, null);
    }
}
