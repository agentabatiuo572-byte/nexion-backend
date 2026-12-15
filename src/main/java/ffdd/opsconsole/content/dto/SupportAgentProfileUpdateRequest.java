package ffdd.opsconsole.content.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

public record SupportAgentProfileUpdateRequest(
        String position,
        List<String> serviceTypes,
        List<String> tags,
        Integer maxConcurrent,
        Boolean enabled,
        Boolean transferable,
        Boolean busy,
        Long expectedVersion,
        String operator,
        String reason,
        Boolean maxConcurrentUnlimited,
        @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode imTool,
        @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode imLink) {
    public SupportAgentProfileUpdateRequest(
            String position, List<String> serviceTypes, List<String> tags, Integer maxConcurrent,
            Boolean enabled, Boolean transferable, Boolean busy, Long expectedVersion, String operator, String reason,
            Boolean maxConcurrentUnlimited) {
        this(position, serviceTypes, tags, maxConcurrent, enabled, transferable, busy,
                expectedVersion, operator, reason, maxConcurrentUnlimited, null, null);
    }

    // Jackson uses Java null for an omitted property and NullNode for an explicit clear.
    public boolean includesIm() {
        return imTool != null || imLink != null;
    }

    public boolean imOnly() {
        return includesIm() && position == null && serviceTypes == null && tags == null && maxConcurrent == null
                && enabled == null && transferable == null && busy == null && maxConcurrentUnlimited == null;
    }

    public String idempotencyInput() {
        if (includesIm()) return toString();
        // Preserve the exact record representation used by existing M5 command receipts.
        return "SupportAgentProfileUpdateRequest[position=" + position + ", serviceTypes=" + serviceTypes
                + ", tags=" + tags + ", maxConcurrent=" + maxConcurrent + ", enabled=" + enabled
                + ", transferable=" + transferable + ", busy=" + busy + ", expectedVersion=" + expectedVersion
                + ", operator=" + operator + ", reason=" + reason + ", maxConcurrentUnlimited=" + maxConcurrentUnlimited + "]";
    }

    public SupportAgentProfileUpdateRequest(
            String position, List<String> serviceTypes, List<String> tags, Integer maxConcurrent,
            Boolean enabled, Boolean transferable, Boolean busy, Long expectedVersion, String operator, String reason) {
        this(position, serviceTypes, tags, maxConcurrent, enabled, transferable, busy,
                expectedVersion, operator, reason, null);
    }

    public SupportAgentProfileUpdateRequest(
            String position, List<String> serviceTypes, List<String> tags, Integer maxConcurrent,
            Boolean enabled, Boolean transferable, Boolean busy, String operator, String reason) {
        this(position, serviceTypes, tags, maxConcurrent, enabled, transferable, busy, 1L, operator, reason);
    }
}
