package ffdd.opsconsole.bi.dto;

public record BiReportCreateRequest(
        String reason,
        String operator,
        String exportType,
        String timeRange,
        String fields,
        String piiLevel,
        String maskPolicy,
        String recipient,
        String ticket,
        String cohort,
        String phase,
        String locale,
        String ref,
        String window,
        String from,
        String to,
        String granularity,
        String asOf,
        Boolean masked) {

    public BiReportCreateRequest(
            String reason, String operator, String exportType, String timeRange,
            String fields, String piiLevel, String maskPolicy, String recipient, String ticket,
            String cohort, String phase, String locale, String ref, String window, String from, String to,
            String granularity, String asOf) {
        this(reason, operator, exportType, timeRange, fields, piiLevel, maskPolicy, recipient, ticket,
                cohort, phase, locale, ref, window, from, to, granularity, asOf, null);
    }

    public BiReportCreateRequest(
            String reason, String operator, String exportType, String timeRange,
            String fields, String piiLevel, String maskPolicy, String recipient, String ticket,
            String cohort, String phase, String locale, String ref, String window, String from, String to) {
        this(reason, operator, exportType, timeRange, fields, piiLevel, maskPolicy, recipient, ticket,
                cohort, phase, locale, ref, window, from, to, null, null);
    }

    public BiReportCreateRequest(
            String reason, String operator, String exportType, String timeRange,
            String fields, String piiLevel, String maskPolicy, String recipient, String ticket,
            String cohort, String phase, String locale, String ref) {
        this(reason, operator, exportType, timeRange, fields, piiLevel, maskPolicy, recipient, ticket,
                cohort, phase, locale, ref, null, null, null);
    }

    public BiReportCreateRequest(
            String reason,
            String operator,
            String exportType,
            String timeRange,
            String fields,
            String piiLevel,
            String maskPolicy,
            String recipient,
            String ticket) {
        this(reason, operator, exportType, timeRange, fields, piiLevel, maskPolicy, recipient, ticket,
                null, null, null, null);
    }
}
