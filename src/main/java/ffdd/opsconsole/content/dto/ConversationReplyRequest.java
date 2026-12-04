package ffdd.opsconsole.content.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

public record ConversationReplyRequest(
        String body,
        String expectedStatus,
        Long expectedVersion,
        String reason,
        String operator, java.util.List<ReplyTarget> replyTargets, Long replyThroughMessageId,
        String kind, String attachmentId, String intent, String clientMessageId,
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=SupportBindingRequest.StrictId.class) Long expectedAssignmentId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String skuId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) SupportLinkTarget linkTarget,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        @JsonDeserialize(using=SupportMaintenancePreferenceRequest.StrictBoolean.class) Boolean strongReminder) {
    public ConversationReplyRequest {
        strongReminder = Boolean.TRUE.equals(strongReminder);
    }
    public ConversationReplyRequest(String body,String expectedStatus,Long expectedVersion,String reason,String operator,
            java.util.List<ReplyTarget> replyTargets,Long replyThroughMessageId,String kind,String attachmentId,String intent,
            String clientMessageId,Long expectedAssignmentId,String skuId,SupportLinkTarget linkTarget) {
        this(body,expectedStatus,expectedVersion,reason,operator,replyTargets,replyThroughMessageId,kind,attachmentId,intent,
                clientMessageId,expectedAssignmentId,skuId,linkTarget,false);
    }
    public ConversationReplyRequest(String body,String expectedStatus,Long expectedVersion,String reason,String operator,
            java.util.List<ReplyTarget> replyTargets,Long replyThroughMessageId,String kind,String attachmentId,String intent,String clientMessageId,Long expectedAssignmentId) {
        this(body,expectedStatus,expectedVersion,reason,operator,replyTargets,replyThroughMessageId,kind,attachmentId,intent,clientMessageId,expectedAssignmentId,null,null);
    }
    public record ReplyTarget(String conversationNo, Long throughMessageId) {}
    // Retained S3 command digests used record text. Preserve it for unchanged legacy requests.
    @Override public String toString() {
        if(strongReminder || kind!=null || attachmentId!=null || intent!=null || clientMessageId!=null || expectedAssignmentId!=null || skuId!=null || linkTarget!=null)
            return SupportMessagePayload.encode(this);
        String base="ConversationReplyRequest[body="+body+", expectedStatus="+expectedStatus+", expectedVersion="+expectedVersion
            +", reason="+reason+", operator="+operator+", replyTargets="+replyTargets+", replyThroughMessageId="+replyThroughMessageId;
        return base+(kind==null && attachmentId==null && intent==null && clientMessageId==null && expectedAssignmentId==null ? "]"
            : ", kind="+kind+", attachmentId="+attachmentId+", intent="+intent+", clientMessageId="+clientMessageId+", expectedAssignmentId="+expectedAssignmentId+"]");
    }
    public ConversationReplyRequest(String body,String expectedStatus,Long expectedVersion,String reason,String operator) {
        this(body,expectedStatus,expectedVersion,reason,operator,null,null);
    }
    public ConversationReplyRequest(String body,String expectedStatus,Long expectedVersion,String reason,String operator,
            java.util.List<ReplyTarget> replyTargets,Long replyThroughMessageId) {
        this(body,expectedStatus,expectedVersion,reason,operator,replyTargets,replyThroughMessageId,null,null,null,null,null);
    }
    public ConversationReplyRequest(String body, String reason, String operator) {
        this(body, "OPEN", 0L, reason, operator);
    }
}
