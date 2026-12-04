package ffdd.opsconsole.finance.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import ffdd.opsconsole.shared.api.StrictVersionDeserializer;

public record WithdrawalReviewRequest(
        String action,
        String operator,
        String reason,
        String reasonCode,
        Integer holdDays,
        String period,
        String owner,
        String reviewAt,
        Boolean fundsVerified,
        Boolean addressVerified,
        @JsonDeserialize(using = StrictVersionDeserializer.class) Long payoutAttemptNo) {

    public WithdrawalReviewRequest(String action, String operator, String reason, String reasonCode, Integer holdDays,
                                   String period, String owner, String reviewAt, Boolean fundsVerified, Boolean addressVerified) {
        this(action, operator, reason, reasonCode, holdDays, period, owner, reviewAt, fundsVerified, addressVerified, null);
    }

    public WithdrawalReviewRequest(String action, String operator, String reason) {
        this(
                action,
                operator,
                reason,
                "REJECT".equalsIgnoreCase(action) ? "OTHER" : null,
                "DELAY".equalsIgnoreCase(action) ? 7 : null,
                "FREEZE".equalsIgnoreCase(action) ? "7d" : null,
                ("DELAY".equalsIgnoreCase(action) || "FREEZE".equalsIgnoreCase(action)) ? operator : null,
                ("DELAY".equalsIgnoreCase(action) || "FREEZE".equalsIgnoreCase(action))
                        ? ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(java.time.Instant.now()).plusDays(7).toString() : null,
                "REFUND".equalsIgnoreCase(action) ? Boolean.TRUE : null,
                Boolean.TRUE);
    }
}
