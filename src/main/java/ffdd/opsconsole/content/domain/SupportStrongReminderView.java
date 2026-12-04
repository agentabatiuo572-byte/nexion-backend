package ffdd.opsconsole.content.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDateTime;
import java.util.Map;

public record SupportStrongReminderView(@JsonInclude(JsonInclude.Include.ALWAYS) Pending pending) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Pending(
            Long messageId, String conversationNo, String content, LocalDateTime createdAt, Long senderId,
            String senderName, String authorConfidence, @JsonIgnore String senderAvatarAssetId,
            @JsonIgnore Long senderAvatarVersion) {
        public Map<String, Object> getSenderAvatar() {
            return "VERIFIED".equals(authorConfidence)
                    ? ContentConversationMessageView.senderAvatar(senderAvatarAssetId, senderAvatarVersion) : null;
        }
    }
}
