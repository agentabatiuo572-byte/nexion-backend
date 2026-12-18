package ffdd.opsconsole.content.web;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.content.application.ConversationMessageEvent;
import ffdd.opsconsole.content.application.OpsConversationService;
import ffdd.opsconsole.content.application.OpsConversationService.StrongReminderNotAllowed;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.SupportSessionService;
import ffdd.opsconsole.content.domain.ContentConversationDetail;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.ConversationCustomerProfile;
import ffdd.opsconsole.content.dto.ConversationArchiveRequest;
import ffdd.opsconsole.content.dto.ConversationArchiveBatchRequest;
import ffdd.opsconsole.content.dto.ConversationInitiateRequest;
import ffdd.opsconsole.content.dto.ConversationQueryRequest;
import ffdd.opsconsole.content.dto.ConversationReplyRequest;
import ffdd.opsconsole.content.dto.ConversationStatusRequest;
import ffdd.opsconsole.content.dto.ConversationTransferDecisionRequest;
import ffdd.opsconsole.content.dto.ConversationTransferRequest;
import ffdd.opsconsole.content.dto.CustomerNoteRemoveRequest;
import ffdd.opsconsole.content.dto.CustomerNoteRequest;
import ffdd.opsconsole.content.dto.CustomerTagRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@org.springframework.transaction.annotation.Transactional(rollbackFor=Exception.class)
@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/conversations")
@RequiredArgsConstructor
public class OpsConversationController {
    static final String CHANGE_REJECTION_TYPE = "M3_CONVERSATION_CHANGE_REJECTED";

    private final OpsConversationService conversationService;
    private final org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.content.application.RobotSupportService> robotSupport;
    private final ffdd.opsconsole.content.application.SupportSessionService sessions;
    private final ffdd.opsconsole.content.application.SupportOwnershipService ownership;
    private final ProductionSupportPathGuard productionPathGuard;
    /**
     * 服务内事件总线：各写端点调完 service 后用它发布 ConversationMessageEvent，
     * OpsConversationStreamController 通过 @EventListener 接收并 SSE 推送给在线坐席。
     * 跨进程（app 端用户发消息）未来走 RocketMQ（shared/rocketmq outbox），不在此处处理。
     */
    private final ApplicationEventPublisher eventPublisher;
    private final AdminIdempotencyService idempotencyService;

    private <T> ApiResult<T> executeCommand(String scope, String idempotencyKey, String requestHash, java.util.function.Supplier<ApiResult<T>> action) {
        productionPathGuard.requireOpsWriteAllowed();
        if (idempotencyKey == null || idempotencyKey.trim().length()<8 || idempotencyKey.trim().length()>128)
            return ApiResult.fail(422,"IDEMPOTENCY_KEY_INVALID");
        return executeRegisteredCommand(scope,idempotencyKey,requestHash,action);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> executeRegisteredCommand(String scope,String idempotencyKey,String requestHash,
            java.util.function.Supplier<ApiResult<T>> action) {
        try {
            return (ApiResult<T>) idempotencyService.executeRetained(scope + ":" + ownership.actorId(), idempotencyKey.trim(), requestHash, ApiResult.class, (java.util.function.Supplier) action);
        } catch (OpsConversationService.ConversationStateConflictException ignored) {
            return ApiResult.fail(ffdd.opsconsole.common.api.OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    ffdd.opsconsole.common.api.OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
    }

    private <T> ApiResult<T> executeConversationChange(String scope, String conversationNo, String key, String hash,
                                                       Supplier<ApiResult<T>> action) {
        long customer = ownership.conversationCustomer(conversationNo);
        ownership.requireWriter(customer, true);
        return executeConversationChange(scope, List.of(customer), key, hash, action);
    }

    private <T> ApiResult<T> executeConversationChange(String scope, List<Long> customers, String key, String hash,
                                                       Supplier<ApiResult<T>> action) {
        ApiResult<T> result = executeCommand(scope, key, hash, () -> {
            ApiResult<T> reply;
            try {
                reply = action.get();
            } catch (OpsConversationService.ConversationStateConflictException conflict) {
                throw new ConversationChangeRejected(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        OpsErrorCode.INVALID_STATE_TRANSITION.name(), customers, false);
            } catch (BizException rejected) {
                if (!customers.isEmpty() && rejected.getCode() >= 400 && rejected.getCode() < 500
                        && rejected.errorData() == null) {
                    throw new ConversationChangeRejected(rejected.getCode(), rejected.getMessage(), customers, true);
                }
                throw rejected;
            }
            if (!customers.isEmpty() && reply.getCode() >= 400 && reply.getCode() < 500) {
                throw new ConversationChangeRejected(reply.getCode(), reply.getMessage(), customers, false);
            }
            return reply;
        });
        if (result.getData() instanceof Map<?, ?> receipt
                && CHANGE_REJECTION_TYPE.equals(receipt.get("receiptType"))) {
            if (Boolean.TRUE.equals(receipt.get("httpFailure"))) {
                throw new BizException(result.getCode(), result.getMessage());
            }
            return ApiResult.fail(result.getCode(), result.getMessage());
        }
        return result;
    }

    @ExceptionHandler(ConversationChangeRejected.class)
    public ApiResult<Void> handleConversationChangeRejected(ConversationChangeRejected rejected,
                                                            HttpServletResponse response) {
        if (rejected.httpFailure) response.setStatus(rejected.getCode());
        return ApiResult.fail(rejected.getCode(), rejected.getMessage());
    }

    static final class ConversationChangeRejected extends AdminCommandBusinessRejection {
        private final boolean httpFailure;

        ConversationChangeRejected(int code, String reason, List<Long> customers, boolean httpFailure) {
            super(code, reason, ApiResult.fail(code, reason, Map.of("receiptType", CHANGE_REJECTION_TYPE,
                    "customerIds", customers, "httpFailure", httpFailure)));
            this.httpFailure = httpFailure;
        }
    }

    private ApiResult<?> sendCommand(Long customer,String scope,String key,String hash,
            String clientMessageId,jakarta.servlet.http.HttpServletResponse response,
            java.util.function.Supplier<OpsConversationService.MessageCommandResult> action) {
        try {
            ownership.requireMessageWriter(customer);
            productionPathGuard.requireOpsWriteAllowed();
        } catch (ffdd.opsconsole.shared.exception.BizException rejected) {
            if(customer!=null && customer>0 && key!=null && key.trim().length()>=8 && key.trim().length()<=128
                    && clientMessageId!=null && clientMessageId.matches("[A-Za-z0-9_-]{8,128}")
                    && rejected.getCode()>=400 && rejected.getCode()<500) {
                sessions.rejectedSend(customer,scope,key.trim(),clientMessageId,hash,rejected);
            } else {
                sessions.rejected(customer,scope,rejected.getMessage());
            }
            throw rejected;
        }
        if(key==null || key.trim().length()<8 || key.trim().length()>128) {
            sessions.rejected(customer,scope,"IDEMPOTENCY_KEY_INVALID");
            return ApiResult.fail(422,"IDEMPOTENCY_KEY_INVALID");
        }
        try {
            var result=this.<Object>executeRegisteredCommand(scope,key,hash,() -> {
                OpsConversationService.MessageCommandResult command;
                try {
                    command=action.get();
                } catch (StrongReminderNotAllowed rejected) {
                    var receipt = SupportSessionService.sendRejectionDetails(ownership.actorId(), customer, scope,
                            key.trim(), rejected.clientMessageId(), hash);
                    receipt.put("reason", rejected.reason());
                    throw new StrongReminderSendRejected(rejected, receipt);
                } catch (ffdd.opsconsole.shared.exception.BizException rejected) {
                    if (customer != null && customer > 0 && clientMessageId != null
                            && clientMessageId.matches("[A-Za-z0-9_-]{8,128}")
                            && rejected.getCode() == 409
                            && java.util.Set.of("SUPPORT_SKU_UNAVAILABLE", "CONVERSATION_CATEGORY_DISABLED",
                                    "SUPPORT_ASSIGNMENT_CHANGED", "SUPPORT_RECEPTION_ASSIGNMENT_STALE").contains(rejected.getMessage())) {
                        var detail = ffdd.opsconsole.content.application.SupportSessionService.sendRejectionDetails(
                                ownership.actorId(), customer, scope, key.trim(), clientMessageId, hash);
                        throw new ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection(
                                rejected.getCode(), rejected.getMessage(), ApiResult.fail(rejected.getCode(), rejected.getMessage(), detail));
                    }
                    throw rejected;
                }
                var reply=command.result();
                if (command.messageId()==null && reply.getCode()>=400 && reply.getCode()<500
                        && customer!=null && customer>0 && clientMessageId!=null
                        && clientMessageId.matches("[A-Za-z0-9_-]{8,128}")) {
                    sessions.rejected(customer,scope,reply.getMessage());
                    return ApiResult.fail(reply.getCode(),reply.getMessage(),
                            ffdd.opsconsole.content.application.SupportSessionService.sendRejectionDetails(
                                    ownership.actorId(),customer,scope,key.trim(),clientMessageId,hash));
                }
                Object data = command.sentMessage() == null ? reply.getData() : new SendResult(reply.getData(), command.sentMessage());
                return new ApiResult<>(reply.getCode(), reply.getMessage(), data);
            });
            Object data=result.getData();
            if(data instanceof Map<?,?> receipt
                    && ffdd.opsconsole.content.application.SupportSessionService.SEND_REJECTION_RECEIPT.equals(receipt.get("receiptType"))) {
                if(response!=null) response.setStatus(result.getCode());
                if (StrongReminderNotAllowed.CODE.equals(result.getMessage()) && receipt.get("reason") instanceof String reason) {
                    return strongReminderRejection(result.getCode(), result.getMessage(), reason);
                }
            } else if(result.getCode()!=0) sessions.rejected(customer,scope,result.getMessage());
            return result;
        } catch (ffdd.opsconsole.shared.exception.BizException rejected) {
            sessions.rejected(customer,scope,rejected.getMessage());
            throw rejected;
        }
    }

    private record SendResult(@JsonUnwrapped ContentConversationView conversation,
                              OpsConversationService.SentMessage sentMessage) {}

    @ExceptionHandler(StrongReminderSendRejected.class)
    public ApiResult<?> handleStrongReminderSendRejected(StrongReminderSendRejected rejected, HttpServletResponse response) {
        response.setStatus(rejected.getCode());
        return rejected.reply();
    }

    private static ApiResult<?> strongReminderRejection(int code, String message, String reason) {
        return ApiResult.fail(code, message, Map.of("sent", false, "reason", reason));
    }

    public static final class StrongReminderSendRejected extends AdminCommandBusinessRejection {
        private final String reason;

        private StrongReminderSendRejected(StrongReminderNotAllowed rejected, Map<String, Object> receipt) {
            super(rejected.getCode(), rejected.getMessage(), ApiResult.fail(rejected.getCode(), rejected.getMessage(), receipt));
            reason = rejected.reason();
        }

        public ApiResult<?> reply() {
            return strongReminderRejection(getCode(), getMessage(), reason);
        }
    }

    public record InboxRow(@com.fasterxml.jackson.annotation.JsonUnwrapped ContentConversationView conversation,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
            ffdd.opsconsole.content.application.SupportSessionService.Holder holder) {}

    @org.springframework.web.bind.annotation.ExceptionHandler(ffdd.opsconsole.content.application.SupportSessionService.Busy.class)
    public ApiResult<?> handleSupportBusy(ffdd.opsconsole.content.application.SupportSessionService.Busy ex,jakarta.servlet.http.HttpServletResponse response) {
        response.setStatus(409);
        return ApiResult.fail(409,ex.getMessage(),ex.state());
    }

    private String requestHash(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                digest.update((value == null ? "<null>" : value).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    // 会话总览 — M3 即时会话台 读
    @PreAuthorize("hasAuthority('service_m3_read')")
    public ApiResult<Map<String, Object>> overview() {
        return conversationService.overview();
    }

    @PreAuthorize("hasAuthority('service_m3_read')")
    @GetMapping("/overview")
    public ApiResult<Map<String,Object>> overviewQuery(
            @RequestParam(required=false) ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode readMode,
            @RequestParam(required=false) Long groupId) {
        return conversationService.overview(readMode,groupId);
    }

    // 收件箱/会话列表 — M3 即时会话台 读
    @PreAuthorize("hasAuthority('service_m3_read')")
    @GetMapping
    public ApiResult<PageResult<InboxRow>> conversationsQuery(
            @RequestParam(required=false) String status,@RequestParam(required=false) String type,
            @RequestParam(required=false) String ownerAgentId,@RequestParam(required=false) Long userId,
            @RequestParam(required=false) String keyword,@RequestParam(required=false) Boolean unreadOnly,
            @RequestParam(required=false) Long pageNum,@RequestParam(required=false) Long pageSize,@RequestParam(required=false) Boolean archived,
            @RequestParam(required=false) ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode readMode,@RequestParam(required=false) Long groupId) {
        var page=conversations(new ConversationQueryRequest(status,type,ownerAgentId,userId,keyword,unreadOnly,pageNum,pageSize,archived,readMode,groupId)).getData();
        var holders=sessions.holders(page.getRecords().stream().filter(row -> !row.robot()).map(ContentConversationView::userId).filter(java.util.Objects::nonNull).distinct().toList());
        return ApiResult.ok(new PageResult<>(page.getTotal(),page.getPageNum(),page.getPageSize(),page.getRecords().stream()
                .map(row->new InboxRow(row,holders.get(row.userId()))).toList()));
    }
    public ApiResult<PageResult<ContentConversationView>> conversations(ConversationQueryRequest request) {
        var result = conversationService.conversations(request);
        var robots = robotSupport.getIfAvailable();
        if (robots == null || result.getData() == null || request == null) return result;
        return ApiResult.ok(robots.inbox(request, result.getData(), p -> conversationService.conversations(
                new ConversationQueryRequest(request.status(), request.type(), request.ownerAgentId(), request.userId(),
                request.keyword(), request.unreadOnly(), p, result.getData().getPageSize(), request.archived(),
                request.readMode(), request.groupId())).getData()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.content.application.ConversationPageReader conversationPages;

    public record Changes(long total, long pageNum, int pageSize, List<InboxRow> records,
                          String nextUpdatedAfter, String nextAfterConversationNo) {}

    @GetMapping(params="updatedAfter")
    @PreAuthorize("hasAuthority('service_m3_read')")
    @org.springframework.transaction.annotation.Transactional(rollbackFor=Exception.class,
            isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Changes> conversationChanges(@RequestParam LocalDateTime updatedAfter,
            @RequestParam(required=false) String afterConversationNo,
            @RequestParam(required=false) String status,@RequestParam(required=false) String type,
            @RequestParam(required=false) String ownerAgentId,@RequestParam(required=false) Long userId,
            @RequestParam(required=false) String keyword,@RequestParam(required=false) Boolean unreadOnly,
            @RequestParam(defaultValue="1") long pageNum,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) Boolean archived,
            @RequestParam(required=false) ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode readMode,
            @RequestParam(required=false) Long groupId) {
        productionPathGuard.requireOpsWriteAllowed();
        if (afterConversationNo!=null && (afterConversationNo.isBlank() || afterConversationNo.length()>48))
            throw new BizException(422,"M3_CONVERSATION_CURSOR_INVALID");
        Long agent=null;
        if (ownerAgentId!=null && !ownerAgentId.isBlank()) {
            try {
                agent=Long.valueOf(ownerAgentId.trim());
            } catch (NumberFormatException ex) {
                throw new BizException(422,"SUPPORT_AGENT_FILTER_INVALID");
            }
            ffdd.opsconsole.content.application.SupportWorkbenchService.requireSafeId(agent);
        }
        var scope=readMode==null?ownership.defaultQueryScope(groupId,agent):ownership.queryScope(readMode,groupId,agent);
        var request=new ConversationQueryRequest(status,type,ownerAgentId,userId,keyword,unreadOnly,pageNum,
                (long)pageSize,archived,readMode,groupId);
        var page=conversationPages.read(List.of(scope),request,updatedAfter,afterConversationNo);
        var rows=page.getRecords();
        var holders=sessions.holders(rows.stream().filter(row->!row.robot()).map(ContentConversationView::userId)
                .filter(java.util.Objects::nonNull).distinct().toList());
        var records=rows.stream().map(row->new InboxRow(row,holders.get(row.userId()))).toList();
        var last=rows.isEmpty()?null:rows.get(rows.size()-1);
        return ApiResult.ok(new Changes(page.getTotal(),pageNum,pageSize,records,
                last==null?null:last.updatedAt().toString(),last==null?null:last.conversationNo()));
    }

    // 主动发起会话 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping
    public ApiResult<?> initiate(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationInitiateRequest request,jakarta.servlet.http.HttpServletResponse response) {
        Long customer=request==null ? null : request.userId();
        return sendCommand(customer,"M3_CONVERSATION_INITIATE", idempotencyKey, requestHash(String.valueOf(request)),
                request==null?null:request.clientMessageId(),response, () -> {
            OpsConversationService.MessageCommandResult command = conversationService.initiateWithMessageId(idempotencyKey, request);
            publishMessage(command, ConversationMessageEvent.EventType.INITIATE);
            return command;
        });
    }

    // 转交目标列表 — M3 即时会话台 读
    @PreAuthorize("hasAuthority('service_m3_read')")
    @GetMapping("/transfer-targets")
    public ApiResult<List<Map<String, Object>>> transferTargets() {
        return conversationService.transferTargets();
    }

    // 会话详情/客户档案 — M3 即时会话台 读
    @PreAuthorize("hasAuthority('service_m3_read')")
    @GetMapping("/{conversationNo}")
    public ApiResult<ContentConversationDetail> detail(@PathVariable String conversationNo,
            @RequestParam(defaultValue="true") boolean includeCustomerProfile) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            return ApiResult.ok(requireRobotSupport().adminDetail(conversationNo, includeCustomerProfile));
        }
        return conversationService.detail(conversationNo,includeCustomerProfile);
    }

    @PreAuthorize("hasAuthority('service_m3_write')")
    @PatchMapping("/archive/batch")
    public ApiResult<List<ContentConversationView>> archiveBatch(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationArchiveBatchRequest request) {
        List<Long> customers = request == null || request.conversationNos() == null ? List.of()
                : request.conversationNos().stream().map(ownership::conversationCustomer).distinct().sorted().toList();
        ownership.lockWriters(customers.stream());
        return executeConversationChange("M3_CONVERSATION_ARCHIVE_BATCH", customers, idempotencyKey,
                requestHash(String.valueOf(request)), () -> {
            ApiResult<List<ContentConversationView>> result = conversationService.archiveBatch(idempotencyKey, request);
            if (result.getData() != null) result.getData().forEach(view -> publishStatus(view, "ARCHIVED"));
            return result;
        });
    }

    // 转交会话 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/transfer")
    public ApiResult<ContentConversationView> transfer(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationTransferRequest request) {
        ownership.writeConversation(conversationNo,true);
        return executeCommand("M3_CONVERSATION_TRANSFER", idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.transfer(conversationNo, idempotencyKey, request);
            publishTransfer(result.getData(), "TRANSFER");
            return result;
        });
    }

    // 会话回复 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/replies")
    public ApiResult<?> reply(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationReplyRequest request,jakarta.servlet.http.HttpServletResponse response) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            var reply = requireRobotSupport().reply(conversationNo, idempotencyKey, request);
            return ApiResult.ok(new SendResult(reply.result().getData(), reply.sentMessage()));
        }
        return sendCommand(ownership.conversationCustomer(conversationNo),"M3_CONVERSATION_REPLY", idempotencyKey, requestHash(conversationNo, String.valueOf(request)),
                request==null?null:request.clientMessageId(),response, () -> {
            OpsConversationService.MessageCommandResult command = conversationService.replyWithMessageId(conversationNo, idempotencyKey, request);
            publishMessage(command, ConversationMessageEvent.EventType.MESSAGE);
            return command;
        });
    }

    // 会话状态变更 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PatchMapping("/{conversationNo}/status")
    public ApiResult<ContentConversationView> updateStatus(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationStatusRequest request) {
        return executeConversationChange("M3_CONVERSATION_STATUS", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.updateStatus(conversationNo, idempotencyKey, request);
            publishStatus(result.getData(), "STATUS_UPDATE");
            return result;
        });
    }

    // 会话归档 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PatchMapping("/{conversationNo}/archive")
    public ApiResult<ContentConversationView> archive(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationArchiveRequest request) {
        return executeConversationChange("M3_CONVERSATION_ARCHIVE", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.archive(conversationNo, idempotencyKey, request);
            publishStatus(result.getData(), "ARCHIVED");
            return result;
        });
    }

    // 接收转交 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/transfer/accept")
    public ApiResult<ContentConversationView> acceptTransfer(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationTransferDecisionRequest request) {
        ownership.writeConversation(conversationNo,true);
        return executeCommand("M3_CONVERSATION_TRANSFER_ACCEPT", idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.acceptTransfer(conversationNo, idempotencyKey, request);
            publishTransfer(result.getData(), "TRANSFER_ACCEPTED");
            return result;
        });
    }

    // 退回转交 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/transfer/return")
    public ApiResult<ContentConversationView> returnTransfer(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationTransferDecisionRequest request) {
        ownership.writeConversation(conversationNo,true);
        return executeCommand("M3_CONVERSATION_TRANSFER_RETURN", idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.returnTransfer(conversationNo, idempotencyKey, request);
            publishTransfer(result.getData(), "TRANSFER_RETURNED");
            return result;
        });
    }

    // 转交等待 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/transfer/wait")
    public ApiResult<ContentConversationView> waitTransfer(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ConversationTransferDecisionRequest request) {
        ownership.writeConversation(conversationNo,true);
        return executeCommand("M3_CONVERSATION_TRANSFER_WAIT", idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> {
            ApiResult<ContentConversationView> result = conversationService.waitTransfer(conversationNo, idempotencyKey, request);
            publishTransfer(result.getData(), "TRANSFER_WAITED");
            return result;
        });
    }

    // 添加客户标签 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/customer-tags")
    public ApiResult<List<String>> addCustomTag(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody CustomerTagRequest request) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            return ApiResult.ok(requireRobotSupport().tag(conversationNo, request == null ? null : request.tag(), true));
        }
        return executeConversationChange("M3_CUSTOMER_TAG_ADD", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> conversationService.addCustomTag(conversationNo, idempotencyKey, request));
    }

    // 移除客户标签 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @DeleteMapping("/{conversationNo}/customer-tags")
    public ApiResult<List<String>> removeCustomTag(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody CustomerTagRequest request) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            return ApiResult.ok(requireRobotSupport().tag(conversationNo, request == null ? null : request.tag(), false));
        }
        return executeConversationChange("M3_CUSTOMER_TAG_REMOVE", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> conversationService.removeCustomTag(conversationNo, idempotencyKey, request));
    }

    // 添加客户备注 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @PostMapping("/{conversationNo}/customer-notes")
    public ApiResult<ConversationCustomerProfile.CustomerNote> addNote(
            @PathVariable String conversationNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody CustomerNoteRequest request) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            return ApiResult.ok(requireRobotSupport().addNote(conversationNo, request == null ? null : request.text(), idempotencyKey));
        }
        return executeConversationChange("M3_CUSTOMER_NOTE_ADD", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(request)), () -> conversationService.addNote(conversationNo, idempotencyKey, request));
    }

    // 移除客户备注 — M3 即时会话台 写
    @PreAuthorize("hasAuthority('service_m3_write')")
    @DeleteMapping("/{conversationNo}/customer-notes/{noteId}")
    public ApiResult<Void> removeNote(
            @PathVariable String conversationNo,
            @PathVariable Long noteId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody CustomerNoteRemoveRequest request) {
        if (ffdd.opsconsole.content.application.RobotSupportService.robotConversation(conversationNo)) {
            requireRobotSupport().removeNote(conversationNo, noteId);
            return ApiResult.ok(null);
        }
        return executeConversationChange("M3_CUSTOMER_NOTE_REMOVE", conversationNo, idempotencyKey, requestHash(conversationNo, String.valueOf(noteId), String.valueOf(request)), () -> conversationService.removeNote(conversationNo, noteId, idempotencyKey, request));
    }

    private ffdd.opsconsole.content.application.RobotSupportService requireRobotSupport() {
        var robots = robotSupport.getIfAvailable();
        if (robots == null) throw new ffdd.opsconsole.shared.exception.BizException(404, "CONVERSATION_NOT_FOUND");
        return robots;
    }

    /* ============ ConversationMessageEvent 发布辅助 ============ */

    /** 发送事件使用消息正文，会话列表使用 lastMessage 摘要。 */
    private void publishMessage(OpsConversationService.MessageCommandResult command, ConversationMessageEvent.EventType type) {
        ContentConversationView view = command.result().getData();
        if (view == null || view.conversationNo() == null) {
            return;
        }
        publishAfterCommit(ConversationMessageEvent.builder()
                .conversationNo(view.conversationNo())
                .messageId(command.messageId())
                .eventType(type)
                .senderType("AGENT")
                .senderName(ffdd.opsconsole.shared.security.AdminActorResolver.resolve("system"))
                .body(command.eventBody())
                .ts(view.lastMessageAt() != null ? view.lastMessageAt() : LocalDateTime.now())
                .ownerAgentId(view.ownerAgentId())
                .ownerAgentName(view.ownerAgentName())
                .build());
    }

    /** 转交类：senderType=SYSTEM，body 写转交摘要（前端据此重渲 transfer 态）。 */
    private void publishTransfer(ContentConversationView view, String summary) {
        if (view == null || view.conversationNo() == null) {
            return;
        }
        publishAfterCommit(ConversationMessageEvent.builder()
                .conversationNo(view.conversationNo())
                .eventType(ConversationMessageEvent.EventType.TRANSFER)
                .senderType("SYSTEM")
                .senderName("系统")
                .body(summary)
                .ts(view.transferredAt() != null ? view.transferredAt() : LocalDateTime.now())
                .ownerAgentId(view.ownerAgentId())
                .ownerAgentName(view.ownerAgentName())
                .build());
    }

    /** 状态变更（含归档）：senderType=SYSTEM，body 写状态摘要。 */
    private void publishStatus(ContentConversationView view, String summary) {
        if (view == null || view.conversationNo() == null) {
            return;
        }
        publishAfterCommit(ConversationMessageEvent.builder()
                .conversationNo(view.conversationNo())
                .eventType(ConversationMessageEvent.EventType.STATUS)
                .senderType("SYSTEM")
                .senderName("系统")
                .body(summary)
                .ts(view.updatedAt() != null ? view.updatedAt() : LocalDateTime.now())
                .ownerAgentId(view.ownerAgentId())
                .ownerAgentName(view.ownerAgentName())
                .build());
    }

    /** A socket invalidation must only describe a durable conversation projection. */
    private void publishAfterCommit(ConversationMessageEvent event) {
        ffdd.opsconsole.content.application.OpsConversationAfterCommitPublisher.publish(eventPublisher,event);
    }
}
