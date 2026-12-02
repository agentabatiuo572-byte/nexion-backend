package ffdd.opsconsole.platform.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

public record AuditExportRequest(String reason, Map<String, Object> filter,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) Boolean masked) {
    public AuditExportRequest {
        filter = filter == null ? Map.of() : Map.copyOf(filter);
    }

    public AuditExportRequest(String reason, Map<String, Object> filter) {
        this(reason, filter, null);
    }
}
