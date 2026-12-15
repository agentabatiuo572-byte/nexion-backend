package ffdd.opsconsole.content.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import java.util.List;

public final class SupportBulkRequest {
    private SupportBulkRequest() {}
    public record Filters(String accountState, String maintenanceState, String level, List<String> tagIds,
            String registeredFrom, String registeredTo, String activityFrom, String activityTo,
            String depositMin, String depositMax, String withdrawalMin, String withdrawalMax,
            String currency, Boolean includeUnknown, String keyword) {}
    public record Candidates(Filters filters, Long pageNum,
            @JsonDeserialize(using=CandidatePageSize.class) Integer pageSize) {}
    public static final class CandidatePageSize extends JsonDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT))
                return context.reportInputMismatch(Integer.class,"Expected an integer page size");
            return parser.getIntValue();
        }
        @Override public Integer getAbsentValue(DeserializationContext context) { return null; }
        @Override public Integer getNullValue(DeserializationContext context) throws JsonMappingException {
            return context.reportInputMismatch(Integer.class,"Expected an integer page size");
        }
    }
    public record Preview(Filters filters,
            @JsonDeserialize(contentUsing=SupportBindingRequest.StrictId.class) List<Long> customerIds,
            @JsonDeserialize(contentUsing=SupportBindingRequest.StrictId.class) List<Long> excludedIds,
            String selectionMode) {}
    public record Create(String selectionId, String intent, String kind, String content, String skuId,
            SupportLinkTarget linkTarget, String assetId, String reason,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT)
            @JsonDeserialize(using=ReminderFlag.class) boolean strongReminder) {
        public Create(String selectionId, String intent, String kind, String content, String skuId,
                SupportLinkTarget linkTarget, String assetId, String reason) {
            this(selectionId,intent,kind,content,skuId,linkTarget,assetId,reason,false);
        }
    }
    // An absent flag is an ordinary legacy batch. Explicit null is not a boolean.
    public static final class ReminderFlag extends JsonDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_TRUE) && !parser.hasToken(JsonToken.VALUE_FALSE))
                return context.reportInputMismatch(Boolean.class,"Expected a JSON boolean");
            return parser.getBooleanValue();
        }
        @Override public Boolean getAbsentValue(DeserializationContext context) { return false; }
        @Override public Boolean getNullValue(DeserializationContext context) throws JsonMappingException {
            return context.reportInputMismatch(Boolean.class,"Expected a JSON boolean");
        }
    }
    public record Mutation(@JsonDeserialize(using=SupportBindingRequest.StrictId.class) Long expectedVersion,
            String reason) {}
}
