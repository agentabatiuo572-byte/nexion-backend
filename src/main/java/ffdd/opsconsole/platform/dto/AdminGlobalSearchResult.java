package ffdd.opsconsole.platform.dto;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import java.util.Collections;
import java.util.Map;

public record AdminGlobalSearchResult(
        String kind,
        String id,
        String title,
        String subtitle,
        String href,
        @JsonIgnore AdminIdentities.Identity ownerAgentIdentity) {
    @JsonAnyGetter
    public Map<String, AdminIdentities.Identity> conversationFields() {
        return "conversation".equals(kind) ? Collections.singletonMap("ownerAgentIdentity", ownerAgentIdentity) : Map.of();
    }
}
