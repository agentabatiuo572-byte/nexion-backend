package ffdd.opsconsole.team.dto;

/** Server-side F5 export query. Pagination is deliberately controlled by the server. */
public record F5CommissionExportRequest(
        String kind,
        String currency,
        String userId,
        String status,
        String cohort,
        String reason,
        Boolean masked) {
    public F5CommissionExportRequest(String kind, String currency, String userId, String status,
                                     String cohort, String reason) {
        this(kind, currency, userId, status, cohort, reason, null);
    }
}
