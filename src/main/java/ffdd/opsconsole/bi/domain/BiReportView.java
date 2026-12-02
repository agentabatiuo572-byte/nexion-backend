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
    public static final String ORIGINAL_SNAPSHOT_MISSING = "BI_REPORT_ORIGINAL_SNAPSHOT_MISSING";
    public static final String AUTO_RELEASE_ACTION = "AUTO_RELEASE_B173";
    public static final String SNAPSHOT_MISSING_ACTION = "B173_SNAPSHOT_MISSING";
    public static final String SNAPSHOT_RETIRED_ACTION = "B173_SNAPSHOT_RETIRED";

    public BiReportView {
        // Earlier L3 snapshots used the same masking function under both names.
        if ("FINANCE_AGG".equalsIgnoreCase(type) && Boolean.TRUE.equals(containsPii)
                && "PARTIAL".equalsIgnoreCase(maskingPolicy)) {
            maskingPolicy = "MASKED";
        }
        if (snapshotFailure(status, lastAction, reason) != null
                || isLegacySnapshotRetired(type, containsPii, maskingPolicy, status)) {
            snapshotAvailable = false;
        }
    }

    public boolean hasMaskedSnapshotPolicy() {
        return isMasked(maskingPolicy);
    }

    public boolean hasCompleteSnapshotPolicy() {
        return isComplete(type, containsPii, maskingPolicy);
    }

    public boolean legacySnapshotRetired() {
        return LEGACY_SNAPSHOT_RETIRED.equals(snapshotFailure(status, lastAction, reason))
                || isLegacySnapshotRetired(type, containsPii, maskingPolicy, status);
    }

    private static String snapshotFailure(String status, String lastAction, String reason) {
        if (SNAPSHOT_MISSING_ACTION.equals(lastAction)) return ORIGINAL_SNAPSHOT_MISSING;
        if (SNAPSHOT_RETIRED_ACTION.equals(lastAction)) return LEGACY_SNAPSHOT_RETIRED;
        if (AUTO_RELEASE_ACTION.equals(lastAction) && "FAILED".equalsIgnoreCase(status)) {
            // Earlier B173 conversions used the same action for both failure outcomes.
            return ORIGINAL_SNAPSHOT_MISSING.equals(reason) ? ORIGINAL_SNAPSHOT_MISSING : LEGACY_SNAPSHOT_RETIRED;
        }
        return null;
    }

    private static boolean isLegacySnapshotRetired(
            String type, Boolean containsPii, String maskingPolicy, String status) {
        if ("PENDING_SPLIT_CONFIRM".equalsIgnoreCase(status)) return true;
        String policy = maskingPolicy == null ? "" : maskingPolicy.trim().toUpperCase(Locale.ROOT);
        if (policy.contains("DECRYPTED") || policy.contains("RAW") || policy.contains("UNMASKED")
                || policy.startsWith("PLAIN") || policy.contains("明文") || policy.contains("解密")) return true;
        return (Boolean.TRUE.equals(containsPii) || "NETWORK_TREE".equalsIgnoreCase(type))
                && !isMasked(maskingPolicy) && !isComplete(type, containsPii, maskingPolicy);
    }

    private static boolean isComplete(String type, Boolean containsPii, String policy) {
        return "NONE".equals(policy) && Boolean.TRUE.equals(containsPii)
                && ("FINANCE_AGG".equalsIgnoreCase(type) || "NETWORK_TREE".equalsIgnoreCase(type));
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
