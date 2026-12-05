package ffdd.opsconsole.finance.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDateTime;

public record D2LateConflict(
        String ref, String channel, String kind, LocalDateTime receivedAt,
        @JsonInclude(JsonInclude.Include.ALWAYS) LocalDateTime recheckedAt, boolean needsReview,
        @JsonInclude(JsonInclude.Include.ALWAYS) Review review) {
    public record Review(String conclusion, String reason, String operator, LocalDateTime reviewedAt) { }
    public record ReviewRequest(String ref, String conclusion, String reason) { }
}
