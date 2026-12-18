package ffdd.opsconsole.finance.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import java.time.LocalDateTime;

public record D2LateConflict(
        String ref, String channel, String kind, LocalDateTime receivedAt,
        @JsonInclude(JsonInclude.Include.ALWAYS) LocalDateTime recheckedAt, boolean needsReview,
        @JsonInclude(JsonInclude.Include.ALWAYS) Review review) {
    public record Review(String conclusion, String reason, String operator, LocalDateTime reviewedAt,
                         @JsonInclude(JsonInclude.Include.ALWAYS) AdminIdentities.Identity operatorIdentity) {
        public Review(String conclusion, String reason, String operator, LocalDateTime reviewedAt) {
            this(conclusion, reason, operator, reviewedAt, null);
        }
    }

    public D2LateConflict withOperator(AdminIdentities.Directory directory) {
        if (review == null) return this;
        var identity = directory.resolveActor(null, review.operator(), review.reviewedAt());
        return new D2LateConflict(ref, channel, kind, receivedAt, recheckedAt, needsReview,
                new Review(review.conclusion(), review.reason(), review.operator(), review.reviewedAt(), identity));
    }
    public record ReviewRequest(String ref, String conclusion, String reason) { }
}
