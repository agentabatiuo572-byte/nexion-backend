package ffdd.opsconsole.content.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.application.OpsConversationService.StrongReminderNotAllowed;
import ffdd.opsconsole.content.application.SupportBulkService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.SupportUnboundPolicyService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.idempotency.mapper.AdminIdempotencyRecordMapper;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class OpsSupportCommandController {
    private final AdminIdempotencyRecordMapper records;
    private final SupportOwnershipService ownership;
    private final ObjectMapper json;
    private final ffdd.opsconsole.content.application.SupportBindingRandomService random;
    private final SupportBulkService bulk;
    private final ffdd.opsconsole.content.mapper.ConversationTimeoutPolicyMapper timeoutPolicy;
    @org.springframework.beans.factory.annotation.Autowired private ffdd.opsconsole.content.application.SupportInviteCodeService invites;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.content.application.RobotSupportService robotSupport;
    private static final List<String> SCOPES=List.of("SUPPORT_TRANSFER","SUPPORT_LEGACY_TRANSFER","SUPPORT_LEGACY_SINGLE","SUPPORT_RULES","SUPPORT_RANDOM",
            "SUPPORT_WELCOME","M3_SESSION_END","M3_MAINTENANCE","M3_CONVERSATION_INITIATE","M3_CONVERSATION_REPLY","M3_CONVERSATION_STATUS","M3_CONVERSATION_ARCHIVE",
            "M3_CONVERSATION_ARCHIVE_BATCH","M3_CONVERSATION_TO_TICKET","M3_CUSTOMER_TAG_ADD","M3_CUSTOMER_TAG_REMOVE",
            "M3_CUSTOMER_NOTE_ADD","M3_CUSTOMER_NOTE_REMOVE","M2_SUPPORT_TICKET_CREATE","M2_SUPPORT_TICKET_REPLY","M2_SUPPORT_TICKET_ESCALATE",
            SupportBulkService.CREATE_COMMAND_SCOPE,"M3_SUPPORT_BULK_CANCEL","M3_SUPPORT_BULK_RETRY",
            "SUPPORT_GROUP_CREATE","SUPPORT_GROUP_RENAME","SUPPORT_GROUP_STATUS","SUPPORT_GROUP_OWNER",
            "SUPPORT_GROUP_MEMBER","SUPPORT_GROUP_QUALIFICATION","SUPPORT_GROUP_ROUTE","SUPPORT_INVITE_SELF","SUPPORT_INVITE_REVOKE");

    @GetMapping("/api/admin/content/support-workbench/commands/{key}")
    @PreAuthorize("isAuthenticated()")
    @Transactional
    public ApiResult<Map<String,Object>> recover(@PathVariable String key) throws com.fasterxml.jackson.core.JsonProcessingException {
        if(key==null || key.isBlank() || key.length()>128) throw new BizException(422,"IDEMPOTENCY_KEY_INVALID");
        long actor=ownership.actorId();
        boolean supportRead=List.of("service_m1_read","service_m3_read").stream().anyMatch(SupportOwnershipService::hasAuthority);
        List<String> scopes=new ArrayList<>(SCOPES.stream().filter(s->supportRead || s.equals("SUPPORT_INVITE_SELF") || (s.equals("SUPPORT_GROUP_QUALIFICATION") && SupportOwnershipService.hasAuthority("platform_a1_read")))
                .map(s->s+":"+actor).toList());
        String unboundPolicyScope = SupportUnboundPolicyService.COMMAND_SCOPE + ":" + actor;
        if (SupportOwnershipService.hasAuthority("service_m1_write")) scopes.add(unboundPolicyScope);
        // Legacy timeout keys are global; only their existing configuration writers may recover them.
        if(supportRead && ownership.currentSuperAdmin() && !timeoutPolicy.timeoutManageGrant(actor).isEmpty())
            scopes.add("M3_CONVERSATION_TIMEOUT_POLICY");
        var found=records.selectSupportCommand(scopes,key.trim());
        if(found.isEmpty()) {
            if (robotSupport != null && key.trim().length() >= 8 && SupportOwnershipService.hasAuthority("service_m3_read")) {
                var result = robotSupport.command(actor, key.trim(), true);
                if (result != null) return ApiResult.ok(result);
            }
            if(!supportRead || key.trim().length()<8) throw new BizException(404,"SUPPORT_COMMAND_NOT_FOUND");
            var restored=bulk.recover(key);
            if("SUCCEEDED".equals(restored.get("status"))) return ApiResult.ok(restored);
            throw new BizException(404,"SUPPORT_COMMAND_NOT_FOUND");
        }
        if(found.size()!=1) throw new BizException(409,"SUPPORT_COMMAND_AMBIGUOUS");
        var receipt=found.get(0);
        if(!scopes.contains(receipt.getScope())) throw new BizException(404,"SUPPORT_COMMAND_NOT_FOUND");
        if (unboundPolicyScope.equals(receipt.getScope())) {
            ownership.requireUnboundPolicyWriter();
            if (!"SUCCEEDED".equals(receipt.getStatus())) return ApiResult.ok(Map.of("status", receipt.getStatus()));
            return ApiResult.ok(Map.of("status", "SUCCEEDED", "resultType", SupportUnboundPolicyService.COMMAND_SCOPE,
                    "result", json.readTree(receipt.getResponseJson())));
        }
        // Ticket workflows are retired; their historical receipts (M2_*, M3_CONVERSATION_TO_TICKET) stay listed in
        // SCOPES only so a lost response resolves to 410 instead of being replayed or reported as missing.
        if(receipt.getScope().contains("TICKET")) throw new BizException(410,"SUPPORT_TICKETS_RETIRED");
        if(receipt.getScope().startsWith("SUPPORT_INVITE_")) {
            boolean self=receipt.getScope().equals("SUPPORT_INVITE_SELF:"+actor);
            invites.authorizeRecovery(self,key.trim());
            if(!"SUCCEEDED".equals(receipt.getStatus())) return ApiResult.ok(Map.of("status",receipt.getStatus()));
            return ApiResult.ok(Map.of("status","SUCCEEDED","resultType",self?"SUPPORT_INVITE_SELF":"SUPPORT_INVITE_REVOKE",
                    "result",json.readTree(receipt.getResponseJson())));
        }
        if(receipt.getScope().startsWith("SUPPORT_WELCOME:")) {
            if(!SupportOwnershipService.hasAuthority("service_m1_read")) throw new BizException(403,"SUPPORT_COMMAND_READ_FORBIDDEN");
            ownership.requireSuperAdmin();
            if(!"SUCCEEDED".equals(receipt.getStatus())) return ApiResult.ok(Map.of("status",receipt.getStatus()));
            return ApiResult.ok(Map.of("status","SUCCEEDED","resultType","SUPPORT_WELCOME","result",json.readTree(receipt.getResponseJson())));
        }
        if(receipt.getScope().startsWith("SUPPORT_GROUP_")) {
            if(key.length()>96)throw new BizException(422,"IDEMPOTENCY_KEY_INVALID");
            if(receipt.getScope().equals("SUPPORT_GROUP_QUALIFICATION:"+actor)) {
                if(!SupportOwnershipService.hasAuthority("platform_a1_read"))throw new BizException(403,"SUPPORT_COMMAND_READ_FORBIDDEN");
                ownership.requireSuperAdmin();
            } else {
                if(!SupportOwnershipService.hasAuthority("service_m1_read"))throw new BizException(403,"SUPPORT_COMMAND_READ_FORBIDDEN");
                if(ownership.defaultQueryScope(null,null).mode()==ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.PERSONAL)
                    throw new BizException(403,"SUPPORT_COMMAND_READ_FORBIDDEN");
                if(receipt.getScope().equals("SUPPORT_GROUP_OWNER:"+actor)||receipt.getScope().equals("SUPPORT_GROUP_ROUTE:"+actor))
                    ownership.requireSuperAdmin();
            }
            // The original body may name objects now outside scope; fresh authorized GETs recover current facts.
            return ApiResult.ok(Map.of("status",receipt.getStatus()));
        }
        if(key.trim().length()<8)throw new BizException(422,"IDEMPOTENCY_KEY_INVALID");
        if("M3_CONVERSATION_TIMEOUT_POLICY".equals(receipt.getScope())) {
            if(!ownership.currentSuperAdmin() || timeoutPolicy.timeoutManageGrant(actor).isEmpty())
                throw new BizException(403,"M3_TIMEOUT_POLICY_FORBIDDEN");
            Integer businessCode = null;
            String businessReason = null;
            if ("SUCCEEDED".equals(receipt.getStatus()) && receipt.getResponseJson() != null) {
                try {
                    JsonNode response = json.readTree(receipt.getResponseJson());
                    JsonNode code = response == null ? null : response.get("code");
                    if (code != null && code.isIntegralNumber() && code.canConvertToInt()) businessCode = code.intValue();
                    JsonNode message = response == null ? null : response.get("message");
                    if (message != null && message.isTextual()
                            && Set.of("M3_TIMEOUT_POLICY_STALE", "M3_TIMEOUT_POLICY_UNCHANGED").contains(message.textValue())) {
                        businessReason = message.textValue();
                    }
                } catch (com.fasterxml.jackson.core.JsonProcessingException invalidReceipt) {
                    // A missing or unreadable original reply proves no business outcome.
                }
            }
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("status", receipt.getStatus());
            result.put("businessCode", businessCode);
            result.put("businessReason", businessReason);
            return ApiResult.ok(result);
        }
        if(receipt.getScope().equals(SupportBulkService.CREATE_COMMAND_SCOPE+":"+actor)) return ApiResult.ok(bulk.recover(key,receipt));
        if(receipt.getScope().startsWith("M3_SUPPORT_BULK_CANCEL:") || receipt.getScope().startsWith("M3_SUPPORT_BULK_RETRY:")) {
            if(!"SUCCEEDED".equals(receipt.getStatus())) return ApiResult.ok(Map.of("status",receipt.getStatus()));
            JsonNode result=json.readTree(receipt.getResponseJson()).path("data");
            if(!result.path("batchId").isTextual()) throw new BizException(409,"SUPPORT_COMMAND_RESULT_INVALID");
            return ApiResult.ok(Map.of("status","SUCCEEDED","resultType",receipt.getScope().split(":")[0],
                    "result",bulk.detail(result.path("batchId").asText())));
        }
        String permission=receipt.getScope().startsWith("M3_")?"service_m3_read":"service_m1_read";
        if(!SupportOwnershipService.hasAuthority(permission)) throw new BizException(403,"SUPPORT_COMMAND_READ_FORBIDDEN");
        if(receipt.getScope().startsWith("SUPPORT_RANDOM:")) return ApiResult.ok(random.recover(key));
        boolean send = receipt.getScope().equals("M3_CONVERSATION_REPLY:"+actor)
                || receipt.getScope().equals("M3_CONVERSATION_INITIATE:"+actor);
        boolean conversationChange = AdminIdempotencyService.m3ChangeReceiptScope(receipt.getScope());
        boolean retainedFailure = (send || conversationChange) && "FAILED".equals(receipt.getStatus())
                && receipt.getResponseJson() != null;
        if (!"SUCCEEDED".equals(receipt.getStatus()) && !retainedFailure) {
            return ApiResult.ok(Map.of("status", receipt.getStatus()));
        }
        JsonNode response=json.readTree(receipt.getResponseJson());
        JsonNode rejection=response.path("data");
        if(send && ffdd.opsconsole.content.application.SupportSessionService.SEND_REJECTION_RECEIPT
                    .equals(rejection.path("receiptType").asText())) {
            JsonNode code=response.path("code");
            long customer=rejection.path("customerId").asLong();
            String operation=rejection.path("operation").asText();
            if(!code.isIntegralNumber() || !code.canConvertToInt() || code.intValue()<400 || code.intValue()>=500
                    || !response.path("message").isTextual() || !rejection.path("customerId").isIntegralNumber() || customer<=0
                    || !rejection.path("actorId").isIntegralNumber() || rejection.path("actorId").asLong()!=actor
                    || !receipt.getScope().equals(operation+":"+actor)
                    || !key.trim().equals(rejection.path("idempotencyKey").asText())
                    || !Objects.equals(receipt.getRequestHash(),rejection.path("requestHash").asText())
                    || !rejection.path("clientMessageId").asText().matches("[A-Za-z0-9_-]{8,128}")
                    || !rejection.path("sent").isBoolean() || rejection.path("sent").booleanValue()) {
                throw new BizException(409,"SUPPORT_COMMAND_RESULT_INVALID");
            }
            // The original sender reads their own rejected send. The receipt already proves who acted and
            // which request it was, so the current holder of the customer is deliberately not consulted:
            // a customer that moved away must not hide the fact that nothing was sent. No message body,
            // attachment, customer profile or current holder is returned here.
            var result = new LinkedHashMap<String, Object>(Map.of("status","REJECTED","sent",false,"customerId",customer,
                    "operation",operation,"idempotencyKey",key.trim(),
                    "clientMessageId",rejection.path("clientMessageId").textValue(),
                    "businessCode",code.intValue(),"businessReason",response.path("message").textValue()));
            if (StrongReminderNotAllowed.CODE.equals(response.path("message").textValue())) {
                String reason = rejection.path("reason").asText();
                if (code.intValue() != 422 || !Set.of("NOT_TEXT", "NOT_BOUND_ADVISOR").contains(reason)) {
                    throw new BizException(409,"SUPPORT_COMMAND_RESULT_INVALID");
                }
                result.put("reason", reason);
            }
            return ApiResult.ok(result);
        }
        if (conversationChange) {
            if (OpsConversationController.CHANGE_REJECTION_TYPE.equals(rejection.path("receiptType").asText())) {
                JsonNode code = response.path("code");
                JsonNode reason = response.path("message");
                JsonNode targetCustomers = rejection.path("customerIds");
                if (!code.isIntegralNumber() || !code.canConvertToInt()
                        || code.intValue() < 400 || code.intValue() >= 500 || !reason.isTextual()
                        || !targetCustomers.isArray() || targetCustomers.isEmpty()) {
                    throw new BizException(409, "SUPPORT_COMMAND_RESULT_INVALID");
                }
                Set<Long> customers = new TreeSet<>();
                for (JsonNode customer : targetCustomers) {
                    if (!customer.isIntegralNumber() || !customer.canConvertToLong() || customer.longValue() <= 0) {
                        throw new BizException(409, "SUPPORT_COMMAND_RESULT_INVALID");
                    }
                    customers.add(customer.longValue());
                }
                customers.forEach(ownership::lockCustomer);
                customers.forEach(ownership::requireRead);
                return ApiResult.ok(Map.of("status", "FAILED", "resultType", receipt.getScope().split(":")[0],
                        "rejection", Map.of("executed", false, "code", code.intValue(), "reason", reason.textValue())));
            }
            // Legacy failure envelopes contain no target linking the refusal to the current read scope.
            if (response.path("code").asInt() != 0) return ApiResult.ok(Map.of("status", "UNKNOWN"));
        }
        if (retainedFailure) return ApiResult.ok(Map.of("status", receipt.getStatus()));
        Set<Long> customers=new TreeSet<>();
        collect(response.path("data"),customers);
        customers.forEach(ownership::lockCustomer);
        if(receipt.getScope().startsWith("SUPPORT_")) customers.forEach(ownership::requireManagingCustomer);
        else customers.forEach(ownership::requireRead);
        if(receipt.getScope().startsWith("SUPPORT_")) ownership.requireSupervisor();
        // Never project opaque successful content whose customer cannot be derived from the stored result.
        if(customers.isEmpty() && !receipt.getScope().startsWith("SUPPORT_RULES:"))
            return ApiResult.ok(Map.of("status","SUCCEEDED"));
        return ApiResult.ok(Map.of("status","SUCCEEDED","resultType",receipt.getScope().split(":")[0],"result",response));
    }

    private void collect(JsonNode node,Set<Long> customers) {
        if(node.isArray()){node.forEach(n->collect(n,customers));return;}
        if(!node.isObject())return;
        for(String field:List.of("customerId","userId")) if(node.path(field).canConvertToLong() && node.path(field).asLong()>0) customers.add(node.path(field).asLong());
        if(node.path("conversationNo").isTextual()) customers.add(ownership.conversationCustomer(node.path("conversationNo").asText()));
        node.elements().forEachRemaining(n->collect(n,customers));
    }
}
