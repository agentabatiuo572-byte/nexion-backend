package ffdd.opsconsole.emergency.dto;

public record TamperReportRequest(String window, String reason, String operator, Boolean masked) {
    public TamperReportRequest(String window, String reason, String operator) {
        this(window, reason, operator, null);
    }
}
