package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.ContentConversationDetail;
import ffdd.opsconsole.content.domain.ContentConversationDetail.AppWriteState;
import ffdd.opsconsole.content.domain.ContentConversationMessageView;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.ConversationRepository;
import ffdd.opsconsole.content.domain.SupportFaqView;
import ffdd.opsconsole.content.domain.SupportKnowledgeRepository;
import ffdd.opsconsole.content.domain.SupportStrongReminderView;
import ffdd.opsconsole.content.domain.SupportAgentRepository;
import ffdd.opsconsole.content.domain.DedicatedAdvisorBindingView;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyRecordEntity;
import ffdd.opsconsole.shared.idempotency.mapper.AdminIdempotencyRecordMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import org.springframework.util.StringUtils;
import org.springframework.context.ApplicationEventPublisher;

@ApplicationService
@RequiredArgsConstructor
public class AppSupportService {
    private static final Set<String> CONVERSATION_STATUSES = Set.of("OPEN", "TRANSFERRED", "RESOLVED", "CLOSED");
    private static final Set<String> CONVERSATION_TYPES = Set.of("SUPPORT", "ADVISOR");
    private static final Set<String> FAQ_SURFACES = Set.of("Help Center");
    private static final DateTimeFormatter NUMBER_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final int APP_MESSAGE_WINDOW = 100;
    private static final String REPLY_SCOPE_PREFIX = "APP_CONVERSATION_REPLY:";
    public static final String REPLY_REJECTION_RECEIPT = "APP_SUPPORT_REPLY_PREFLIGHT_REJECTED_V1";
    private static final String REPLY_OPERATION = "APP_CONVERSATION_REPLY";

    private final ConversationRepository conversationRepository;
    private final SupportKnowledgeRepository knowledgeRepository;
    private final AdminIdempotencyService idempotencyService;
    private final AuditLogService auditLogService;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final ProductionSupportPathGuard productionPathGuard;
    private final AdminIdempotencyRecordMapper idempotencyRecordMapper;
    private final ObjectMapper objectMapper;
    private final SupportAgentRepository supportAgentRepository;
    private final PlatformConfigFacade configFacade;
    private final SupportOwnershipService ownership;
    private final SupportHumanMessageService humanMessages;
    private final AppConversationVisibilityService visibility;
    private final SupportUnboundReceipt unboundReceipt;

    @Transactional(readOnly = true)
    public ApiResult<ffdd.opsconsole.content.domain.AppSupportAdvisorView> advisor(Long userId) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        return ApiResult.ok(supportAgentRepository.findAppAdvisor(userId)
                .orElseGet(ffdd.opsconsole.content.domain.AppSupportAdvisorView::unbound));
    }

    public record StrongReminderOpened(Long userId, String conversationNo) {}

    @Transactional(readOnly = true)
    public ApiResult<SupportStrongReminderView> strongReminder(Long userId) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        return ApiResult.ok(new SupportStrongReminderView(conversationRepository.pendingStrongReminder(userId)));
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ApiResult<SupportStrongReminderView> openStrongReminder(Long userId, long messageId) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (messageId <= 0) return hiddenNotFound("SUPPORT_STRONG_REMINDER_NOT_FOUND");
        ownership.lockCustomer(userId);
        var target = conversationRepository.strongReminderOpenTarget(userId, messageId);
        if (target == null) return hiddenNotFound("SUPPORT_STRONG_REMINDER_NOT_FOUND");
        if (messageId > target.lastSeenMessageId()) {
            conversationRepository.advanceStrongReminder(userId, messageId);
            eventPublisher.publishEvent(new StrongReminderOpened(userId, target.conversationNo()));
        }
        return ApiResult.ok(new SupportStrongReminderView(conversationRepository.pendingStrongReminder(userId)));
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<ContentConversationView>> conversations(
            Long userId, String status, Long pageNum, Long pageSize) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        String normalizedStatus = normalizeUpper(status);
        if (StringUtils.hasText(normalizedStatus) && !CONVERSATION_STATUSES.contains(normalizedStatus)) {
            return validation("CONVERSATION_STATUS_UNSUPPORTED");
        }
        return ApiResult.ok(visibility.page(userId, normalizedStatus, bounded(pageNum, 1, 100000, 1),
                bounded(pageSize, 1, 100, 50), null, false));
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<ContentConversationView>> conversationCursor(
            Long userId, String status, Long beforeId, Long pageSize) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (!validHistoryCursor(beforeId)) return validation("SUPPORT_LIST_CURSOR_INVALID");
        String normalizedStatus = normalizeUpper(status);
        if (StringUtils.hasText(normalizedStatus) && !CONVERSATION_STATUSES.contains(normalizedStatus)) {
            return validation("CONVERSATION_STATUS_UNSUPPORTED");
        }
        return ApiResult.ok(visibility.page(userId, normalizedStatus, 1L,
                bounded(pageSize, 1, 100, 50), beforeId, true));
    }

    @Transactional(readOnly = true)
    public ApiResult<ContentConversationDetail> conversation(Long userId, String conversationNo) {
        return conversation(userId, conversationNo, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<ContentConversationDetail> conversation(Long userId, String conversationNo, Long beforeMessageId) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (!validHistoryCursor(beforeMessageId)) return validation("SUPPORT_HISTORY_CURSOR_INVALID");
        ContentConversationView conversation = ownedConversation(userId, conversationNo);
        if (conversation == null) return hiddenNotFound("CONVERSATION_NOT_FOUND");
        return ApiResult.ok(conversationDetail(conversation, beforeMessageId));
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ApiResult<ContentConversationDetail> markConversationRead(
            Long userId, String conversationNo, Long lastSeenMessageId, String expectedStatus, Long expectedVersion) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        ownership.lockCustomerConversation(userId,safeNo(conversationNo));
        ContentConversationView conversation = conversationRepository
                .findByConversationNoForUpdate(safeNo(conversationNo)).orElse(null);
        if (conversation == null || !userId.equals(conversation.userId())) return hiddenNotFound("CONVERSATION_NOT_FOUND");
        if (!validExpectation(expectedStatus, expectedVersion)) return validation("CONVERSATION_READ_EXPECTATION_INVALID");
        if (!matches(conversation.status(), conversation.version(), expectedStatus, expectedVersion)) return conversationConflict();
        if (lastSeenMessageId == null || lastSeenMessageId <= 0) return validation("LAST_SEEN_MESSAGE_ID_REQUIRED");
        List<ContentConversationMessageView> messages = conversationRepository
                .recentUserVisibleMessages(conversation.conversationNo(), APP_MESSAGE_WINDOW + 1);
        boolean targetVisibleAgentMessage = messages.stream().anyMatch(message -> lastSeenMessageId.equals(message.id())
                && "agent".equalsIgnoreCase(message.senderType()));
        if (!targetVisibleAgentMessage) return hiddenNotFound("CONVERSATION_AGENT_MESSAGE_NOT_FOUND");
        boolean changed = conversationRepository.markAgentMessagesReadThrough(
                conversation.conversationNo(), lastSeenMessageId, "user:" + userId, LocalDateTime.now(clock),
                expectedStatus, expectedVersion);
        ApiResult<ContentConversationDetail> result = conversation(userId, conversation.conversationNo(), null);
        if (changed) {
            publishAfterCommit(ConversationMessageEvent.builder()
                    .conversationNo(conversation.conversationNo()).messageId(lastSeenMessageId)
                    .eventType(ConversationMessageEvent.EventType.RECEIPT).senderType("USER")
                    .senderName("user:" + userId).body("read").ts(LocalDateTime.now(clock)).build());
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ApiResult<ContentConversationDetail> startConversation(
            Long userId, String idempotencyKey, StartConversationRequest request) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (!validKey(idempotencyKey)) return idempotencyRequired();
        if (request == null || !CONVERSATION_TYPES.contains(normalizeUpper(request.conversationType()))
                || !SupportHumanMessageService.validContent(request.kind(),request.openingText())) {
            return validation("CONVERSATION_INPUT_INVALID");
        }
        ApiResult<ContentConversationDetail> retained = idempotent("APP_CONVERSATION_CREATE:" + userId, idempotencyKey, hash(request), () -> {
            LocalDateTime now = LocalDateTime.now(clock);
            String type = "advisor";
            ownership.lockCustomer(userId);
            var prepared=humanMessages.prepare(userId,"USER",userId,idempotencyKey,"CREATE",request,
                    request.clientMessageId(),request.kind(),"SERVICE",request.attachmentId(),request.expectedAssignmentId());
            if(prepared.previousMessageId()!=null) return replayConversation(userId,prepared.previousConversationNo());
            // Original payload/hash and durable legacy messages replay before the new-entry gate.
            if (!conversationCategoryEnabled("advisor")) {
                throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "CONVERSATION_CATEGORY_DISABLED");
            }
            DedicatedAdvisorBindingView advisor = supportAgentRepository.findActiveDedicatedAdvisor(userId).orElse(null);
            String ownerId = advisor == null ? null : String.valueOf(advisor.adminId());
            String ownerName = advisor == null ? null : advisor.name();
            ContentConversationView created = conversationRepository.createUserConversation(
                    uniqueNo("CV-APP-", now), userId, type, SupportHumanMessageService.text(request.openingText()),
                    ownerId, ownerName, now);
            humanMessages.committed(prepared,humanMessages.latest(created.conversationNo()),idempotencyKey);
            if (advisor == null) unboundReceipt.sendIfUnbound(userId, created.conversationNo());
            audit("APP_CONVERSATION_CREATED", "CONVERSATION", created.conversationNo(), userId,
                    Map.of("type", created.conversationType(), "idempotencyKey", idempotencyKey.trim()));
            ApiResult<ContentConversationDetail> result = conversation(userId, created.conversationNo());
            publish(result.getData(), ConversationMessageEvent.EventType.INITIATE, SupportHumanMessageService.text(request.openingText()));
            return result;
        });
        return currentConversationResult(userId, retained);
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ApiResult<ContentConversationDetail> replyConversation(
            Long userId, String conversationNo, String idempotencyKey, ReplyRequest request) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (!validKey(idempotencyKey)) return idempotencyRequired();
        if (request == null || !SupportHumanMessageService.validContent(request.kind(),request.body()) || !validExpectation(request.expectedStatus(), request.expectedVersion())) {
            return validation("CONVERSATION_REPLY_INVALID");
        }
        String requestHash = hash(conversationNo, request);
        ApiResult<ContentConversationDetail> retained = idempotent(REPLY_SCOPE_PREFIX + userId, idempotencyKey, requestHash, () -> {
            ownership.lockCustomer(userId);
            ContentConversationView conversation = ownedConversation(userId, conversationNo);
            if (conversation == null) return replyRejection(404, "CONVERSATION_NOT_FOUND", userId, conversationNo,
                    idempotencyKey, requestHash, request);
            var prepared=humanMessages.prepare(userId,"USER",userId,idempotencyKey,"REPLY:"+conversationNo,request,
                    request.clientMessageId(),request.kind(),"SERVICE",request.attachmentId(),request.expectedAssignmentId());
            if(prepared.previousMessageId()!=null) return replayConversation(userId,conversationNo);
            var advisor = supportAgentRepository.findActiveDedicatedAdvisor(userId).orElse(null);
            if (!matches(conversation.status(), conversation.version(), request.expectedStatus(), request.expectedVersion())) {
                return replyRejection(409, "CONVERSATION_CONFLICT", userId, conversationNo, idempotencyKey, requestHash, request);
            }
            if (!Set.of("OPEN", "RESOLVED", "CLOSED").contains(normalizeUpper(conversation.status()))) {
                return replyRejection(409, "CONVERSATION_INVALID_STATE", userId, conversationNo, idempotencyKey, requestHash, request);
            }
            String peer = advisor == null ? null : String.valueOf(advisor.adminId());
            boolean claimed = conversationRepository.claimUnassignedPeerForWrite(conversation.conversationNo(), peer);
            try {
                conversationRepository.requirePeerForWrite(conversation.conversationNo(), peer);
            } catch (BizException failure) {
                // The peer changed before any message write: retain the exact business rejection for the
                // original sender, while still rolling back any peer claim made above.
                if (failure.getCode() >= 400 && failure.getCode() < 500
                        && replyReceiptEligible(idempotencyKey, request.clientMessageId(), conversationNo)) {
                    throw new AdminCommandBusinessRejection(failure.getCode(), failure.getMessage(),
                            replyRejectionResponse(failure.getCode(), failure.getMessage(), userId, conversationNo,
                                    idempotencyKey, requestHash, request.clientMessageId()));
                }
                throw failure;
            }
            if (!conversationRepository.replyAsUser(conversation, userId, SupportHumanMessageService.text(request.body()), LocalDateTime.now(clock))) {
                // The CAS returned 0 before the message insert. When this request claimed the peer, keep
                // the rejection receipt while throwing to roll that claim back.
                if (claimed) {
                    if (replyReceiptEligible(idempotencyKey, request.clientMessageId(), conversationNo)) {
                        throw new AdminCommandBusinessRejection(409, "CONVERSATION_CONFLICT",
                                replyRejectionResponse(409, "CONVERSATION_CONFLICT", userId, conversationNo,
                                        idempotencyKey, requestHash, request.clientMessageId()));
                    }
                    throw new BizException(409, "CONVERSATION_CONFLICT");
                }
                return replyRejection(409, "CONVERSATION_CONFLICT", userId, conversationNo, idempotencyKey, requestHash, request);
            }
            humanMessages.committed(prepared,humanMessages.latest(conversationNo),idempotencyKey);
            unboundReceipt.sendIfUnbound(userId, conversation.conversationNo());
            audit("APP_CONVERSATION_REPLIED", "CONVERSATION", conversation.conversationNo(), userId,
                    Map.of("bodyLength", SupportHumanMessageService.text(request.body()).length(), "claimedUnassignedPeer", claimed, "idempotencyKey", idempotencyKey.trim()));
            ApiResult<ContentConversationDetail> result = conversation(userId, conversation.conversationNo());
            publish(result.getData(), ConversationMessageEvent.EventType.MESSAGE, SupportHumanMessageService.text(request.body()));
            return result;
        });
        return currentConversationResult(userId, retained);
    }

    private ApiResult<ContentConversationDetail> replayConversation(Long userId,String no) {
        // The customer mutex serializes sends, but cannot refresh an older RR consistent-read snapshot.
        var conversation=conversationRepository.findByConversationNoForUpdate(no).orElse(null);
        if(conversation==null || !userId.equals(conversation.userId())) return hiddenNotFound("CONVERSATION_NOT_FOUND");
        var fetched=conversationRepository.currentRecentUserVisibleMessages(no,APP_MESSAGE_WINDOW+1);
        return ApiResult.ok(conversationDetail(conversation, fetched, true));
    }

    private ContentConversationDetail conversationDetail(ContentConversationView conversation, Long beforeMessageId) {
        List<ContentConversationMessageView> fetched = beforeMessageId == null
                ? conversationRepository.recentUserVisibleMessages(conversation.conversationNo(), APP_MESSAGE_WINDOW + 1)
                : conversationRepository.recentUserVisibleMessagesBefore(
                        conversation.conversationNo(), beforeMessageId, APP_MESSAGE_WINDOW + 1);
        return conversationDetail(conversation, fetched, false);
    }

    private ContentConversationDetail conversationDetail(ContentConversationView conversation,
            List<ContentConversationMessageView> fetched, boolean currentRead) {
        boolean truncated = fetched.size() > APP_MESSAGE_WINDOW;
        List<ContentConversationMessageView> page = fetched.stream().skip(truncated ? 1 : 0).toList();
        Long nextCursor = truncated && !page.isEmpty() ? page.get(0).id() : null;
        // App projection carries the stored peer. The original row carries the active assignment.
        ContentConversationView projected = visibility.project(conversation, currentRead);
        return new ContentConversationDetail(projected, page, null, truncated, nextCursor,
                appWriteState(projected, conversation.ownerAgentId()));
    }

    private AppWriteState appWriteState(ContentConversationView conversation, String currentAdvisorId) {
        if (!CONVERSATION_TYPES.contains(normalizeUpper(conversation.conversationType()))) return null;
        String storedAdvisorId = conversation.ownerAgentId();
        boolean canReply = Objects.equals(storedAdvisorId, currentAdvisorId)
                || (storedAdvisorId == null && conversationRepository.canClaimUnassignedPeerForRead(
                        conversation.conversationNo(), currentAdvisorId));
        String writableConversationNo = canReply ? conversation.conversationNo()
                : conversationRepository.currentCustomerConversationForRead(conversation.userId(), currentAdvisorId);
        return new AppWriteState(canReply, writableConversationNo);
    }

    public ApiResult<List<SupportFaqView>> faqs(Long userId, String language, String category) {
        return faqs(userId, language, category, "Help Center");
    }

    public ApiResult<List<ConversationCategoryAvailability>> conversationCategories(Long userId) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        return ApiResult.ok(List.of(
                new ConversationCategoryAvailability("advisor", conversationCategoryEnabled("advisor")),
                new ConversationCategoryAvailability("support", false),
                new ConversationCategoryAvailability("ai", false)));
    }

    private boolean conversationCategoryEnabled(String type) {
        return ConversationCategoryPolicy.enabled(configFacade, type);
    }

    public ApiResult<List<SupportFaqView>> faqs(Long userId, String language, String category, String surface) {
        ApiResult<PageResult<SupportFaqView>> page = faqPage(userId, language, category, surface, 1L, 50L);
        if (page.getCode() != 0) return ApiResult.fail(page.getCode(), page.getMessage());
        if (page.getData().getTotal() > page.getData().getRecords().size()) {
            return ApiResult.fail(409, "SUPPORT_FAQ_PAGE_REQUIRED");
        }
        return ApiResult.ok(page.getData().getRecords());
    }

    public ApiResult<PageResult<SupportFaqView>> faqPage(Long userId, String language, String category, String surface,
                                                         Long pageNum, Long pageSize) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        return publishedFaqPage(language, category, surface, pageNum, pageSize);
    }

    public ApiResult<PageResult<SupportFaqView>> publishedFaqPage(String language, String category, String surface,
                                                                  Long pageNum, Long pageSize) {
        String normalizedLanguage = normalizeLanguage(language);
        String normalizedCategory = normalizeLower(category);
        String normalizedSurface = FAQ_SURFACES.stream()
                .filter(value -> value.equalsIgnoreCase(surface == null ? "Help Center" : surface.trim()))
                .findFirst().orElse(null);
        if (normalizedSurface == null) return validation("SUPPORT_FAQ_SURFACE_UNSUPPORTED");
        long safePage = Math.max(1L, pageNum == null ? 1L : pageNum);
        long safeSize = Math.max(1L, Math.min(50L, pageSize == null ? 20L : pageSize));
        long requestedCount = knowledgeRepository.countPublishedFaqs(
                normalizedLanguage, normalizedSurface, normalizedCategory);
        String effectiveLanguage = normalizedLanguage;
        long total = requestedCount;
        if (requestedCount == 0L && "vi-VN".equals(normalizedLanguage)) {
            effectiveLanguage = "en-US";
            total = knowledgeRepository.countPublishedFaqs(effectiveLanguage, normalizedSurface, normalizedCategory);
        }
        long offset;
        try {
            offset = Math.multiplyExact(safePage - 1L, safeSize);
        } catch (ArithmeticException overflow) {
            return validation("SUPPORT_FAQ_PAGE_INVALID");
        }
        if (offset > Integer.MAX_VALUE) return validation("SUPPORT_FAQ_PAGE_INVALID");
        List<SupportFaqView> records = knowledgeRepository.listPublishedFaqPage(
                effectiveLanguage, normalizedSurface, normalizedCategory, offset, (int) safeSize)
                .stream().map(faq -> faq.forLanguage(normalizedLanguage)).toList();
        return ApiResult.ok(new PageResult<>(total, safePage, safeSize, records));
    }

    /**
     * Read-only recovery for App support commands.  The opaque key is scoped to
     * the authenticated user by the only command scopes the production API writes.
     * A missing command is the only case returned as 404; in-flight, failed and
     * unknown rows remain explicit so the client never treats them as safe to replay.
     * A retained pre-write reply rejection returns REJECTED/sent=false with its
     * original business code and never returns the message body.
     */
    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> commandResult(Long userId, String idempotencyKey) {
        productionPathGuard.requireAllowed(userId);
        if (!validUser(userId)) return forbidden();
        if (!validKey(idempotencyKey) || idempotencyKey.trim().length() < 8) {
            return validation("SUPPORT_COMMAND_KEY_INVALID");
        }
        List<AdminIdempotencyRecordEntity> records = idempotencyRecordMapper.selectSupportCommand(
                commandScopes(userId), idempotencyKey.trim());
        if (records.isEmpty()) return hiddenNotFound("SUPPORT_COMMAND_NOT_FOUND");
        if (records.size() != 1) return conflict("SUPPORT_COMMAND_AMBIGUOUS");
        AdminIdempotencyRecordEntity record = records.get(0);
        // Ticket workflows are retired; their historical receipts must never be replayed.
        if (record.getScope().contains("TICKET")) return ApiResult.fail(410, "SUPPORT_TICKETS_RETIRED");
        return switch (normalizeUpper(record.getStatus())) {
            case "SUCCEEDED" -> recoverSucceededCommand(userId, record);
            case "PROCESSING" -> conflict("SUPPORT_COMMAND_IN_PROGRESS");
            case "FAILED" -> recoverFailedCommand(userId, record);
            case "UNKNOWN" -> conflict("SUPPORT_COMMAND_RESULT_UNKNOWN");
            default -> conflict("SUPPORT_COMMAND_STATE_INVALID");
        };
    }

    private ApiResult<Map<String, Object>> recoverSucceededCommand(Long userId, AdminIdempotencyRecordEntity record) {
        if (!StringUtils.hasText(record.getResponseJson())) return conflict("SUPPORT_COMMAND_RESULT_MISSING");
        try {
            JsonNode envelope = objectMapper.readTree(record.getResponseJson());
            // SUCCEEDED records can retain a refusal returned before any clear watermark was written.
            // Preserve only these exact terminal reasons so a lost response can release its failed intent.
            if (envelope != null && ("APP_CONVERSATION_USER_CLEAR:" + userId).equals(record.getScope())
                    && envelope.path("code").asInt() == 409) {
                String reason = envelope.path("message").asText();
                if ("CONVERSATION_USER_CLEAR_CONFLICT".equals(reason)
                        || "CONVERSATION_USER_CLEAR_MEMBERS_CHANGED".equals(reason)) return conflict(reason);
            }
            if (envelope != null && isReplyScope(record.getScope())) {
                ApiResult<Map<String, Object>> rejection = recoverReplyRejection(userId, record, envelope);
                if (rejection != null) return rejection;
            }
            if (envelope == null || envelope.path("code").asInt(Integer.MIN_VALUE) != 0 || !envelope.hasNonNull("data")) {
                return conflict("SUPPORT_COMMAND_NOT_COMMITTED");
            }
            String resultType = commandResultType(record.getScope());
            if (resultType == null) return conflict("SUPPORT_COMMAND_SCOPE_INVALID");
            if ("conversation".equals(resultType)) {
                var current = conversation(userId, envelope.path("data").path("conversation").path("conversationNo").asText());
                if (current.getCode() != 0) return ApiResult.fail(current.getCode(), current.getMessage());
                return ApiResult.ok(Map.of("resultType", resultType, "result", current.getData()));
            }
            return ApiResult.ok(Map.of("resultType", resultType, "result", objectMapper.convertValue(envelope.get("data"), Object.class)));
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            return conflict("SUPPORT_COMMAND_RESULT_INVALID");
        }
    }

    private ApiResult<Map<String, Object>> recoverFailedCommand(Long userId, AdminIdempotencyRecordEntity record) {
        if (StringUtils.hasText(record.getResponseJson())) {
            try {
                JsonNode envelope = objectMapper.readTree(record.getResponseJson());
                ApiResult<Map<String, Object>> rejection = recoverReplyRejection(userId, record, envelope);
                if (rejection != null) return rejection;
            } catch (JsonProcessingException | IllegalArgumentException ignored) {
                // A FAILED row without a trusted receipt stays retryable; never infer that nothing was sent.
            }
        }
        return conflict("SUPPORT_COMMAND_FAILED_RETRYABLE");
    }

    /**
     * Validates the retained pre-write reply rejection. It is scoped to the original sender and the
     * exact command key/hash; it never returns message content, attachments or customer profile.
     */
    private ApiResult<Map<String, Object>> recoverReplyRejection(Long userId, AdminIdempotencyRecordEntity record,
                                                                  JsonNode envelope) {
        if (!isReplyScope(record.getScope()) || !(REPLY_SCOPE_PREFIX + userId).equals(record.getScope())) return null;
        JsonNode detail = envelope == null ? null : envelope.path("data");
        if (detail == null || !REPLY_REJECTION_RECEIPT.equals(detail.path("receiptType").asText())) return null;
        JsonNode code = envelope.path("code");
        JsonNode message = envelope.path("message");
        JsonNode detailUserId = detail.path("userId");
        JsonNode conversationNo = detail.path("conversationNo");
        JsonNode operation = detail.path("operation");
        JsonNode idempotencyKey = detail.path("idempotencyKey");
        JsonNode clientMessageId = detail.path("clientMessageId");
        JsonNode requestHash = detail.path("requestHash");
        JsonNode sent = detail.path("sent");
        if (!code.isIntegralNumber() || !code.canConvertToInt() || code.intValue() < 400 || code.intValue() >= 500
                || !message.isTextual()
                || !detailUserId.isIntegralNumber() || detailUserId.asLong() != userId
                || !REPLY_OPERATION.equals(operation.asText())
                || !conversationNo.isTextual() || conversationNo.asText().isBlank()
                || !StringUtils.hasText(record.getIdempotencyKey())
                || !record.getIdempotencyKey().equals(idempotencyKey.asText())
                || !StringUtils.hasText(record.getRequestHash())
                || !record.getRequestHash().equals(requestHash.asText())
                || !clientMessageId.isTextual() || !clientMessageId.asText().matches("[A-Za-z0-9_-]{8,128}")
                || !sent.isBoolean() || sent.booleanValue()) return null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "REJECTED");
        result.put("sent", false);
        result.put("conversationNo", conversationNo.asText());
        result.put("operation", REPLY_OPERATION);
        result.put("idempotencyKey", record.getIdempotencyKey());
        result.put("clientMessageId", clientMessageId.asText());
        result.put("businessCode", code.intValue());
        result.put("businessReason", message.asText());
        return ApiResult.ok(result);
    }

    private boolean isReplyScope(String scope) {
        return scope != null && scope.startsWith(REPLY_SCOPE_PREFIX);
    }

    // Retired ticket scopes stay listed so their historical receipts resolve to 410 instead of 404.
    private List<String> commandScopes(Long userId) {
        return List.of(
                "APP_SUPPORT_TICKET_CREATE:" + userId,
                "APP_SUPPORT_TICKET_REPLY:" + userId,
                "APP_SUPPORT_TICKET_CLOSE:" + userId,
                "APP_CONVERSATION_CREATE:" + userId,
                REPLY_SCOPE_PREFIX + userId,
                "APP_CONVERSATION_USER_CLEAR:" + userId,
                "APP_CONVERSATION_TO_TICKET:" + userId);
    }

    private String commandResultType(String scope) {
        if (scope == null) return null;
        if (scope.startsWith("APP_CONVERSATION_USER_CLEAR:")) return "CONVERSATION_USER_CLEAR";
        if (scope.startsWith("APP_CONVERSATION_")) return "conversation";
        return null;
    }

    private static boolean replyReceiptEligible(String idempotencyKey, String clientMessageId, String conversationNo) {
        return StringUtils.hasText(idempotencyKey) && idempotencyKey.trim().length() >= 8
                && idempotencyKey.trim().length() <= 128 && StringUtils.hasText(conversationNo)
                && clientMessageId != null && clientMessageId.matches("[A-Za-z0-9_-]{8,128}");
    }

    private ApiResult<ContentConversationDetail> replyRejection(int code, String message, Long userId, String conversationNo,
                                                                 String idempotencyKey, String requestHash, ReplyRequest request) {
        if (!replyReceiptEligible(idempotencyKey, request == null ? null : request.clientMessageId(), conversationNo)) {
            return ApiResult.fail(code, message);
        }
        return replyRejectionResponse(code, message, userId, conversationNo, idempotencyKey, requestHash,
                request.clientMessageId());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<ContentConversationDetail> replyRejectionResponse(int code, String message, Long userId,
                                                                         String conversationNo, String idempotencyKey,
                                                                         String requestHash, String clientMessageId) {
        Map<String, Object> detail = replyRejectionDetails(userId, conversationNo, idempotencyKey, requestHash, clientMessageId);
        return (ApiResult<ContentConversationDetail>) (ApiResult) ApiResult.fail(code, message, detail);
    }

    public static Map<String, Object> replyRejectionDetails(Long userId, String conversationNo, String idempotencyKey,
                                                             String requestHash, String clientMessageId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("receiptType", REPLY_REJECTION_RECEIPT);
        detail.put("userId", userId);
        detail.put("conversationNo", conversationNo);
        detail.put("operation", REPLY_OPERATION);
        detail.put("idempotencyKey", idempotencyKey == null ? null : idempotencyKey.trim());
        detail.put("clientMessageId", clientMessageId);
        detail.put("requestHash", requestHash);
        detail.put("sent", false);
        return detail;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> idempotent(String scope, String key, String requestHash, Supplier<ApiResult<T>> action) {
        return (ApiResult<T>) idempotencyService.executeRetained(scope, key.trim(), requestHash, ApiResult.class, (Supplier) action);
    }

    private ContentConversationView ownedConversation(Long userId, String conversationNo) {
        if (!StringUtils.hasText(conversationNo)) return null;
        return conversationRepository.findByConversationNo(conversationNo.trim())
                .filter(row -> userId.equals(row.userId())).orElse(null);
    }

    private ApiResult<ContentConversationDetail> currentConversationResult(Long userId, ApiResult<?> retained) {
        if (retained.getCode() != 0) return ApiResult.fail(retained.getCode(), retained.getMessage());
        // Cached acknowledgements establish commitment, not permission to replay an old transcript.
        String no = objectMapper.valueToTree(retained.getData()).path("conversation").path("conversationNo").asText();
        ownership.lockCustomer(userId);
        return replayConversation(userId, no);
    }

    private boolean validHistoryCursor(Long cursor) {
        return cursor == null || cursor > 0;
    }

    private void publish(ContentConversationDetail detail, ConversationMessageEvent.EventType type, String body) {
        if (detail == null || detail.conversation() == null) return;
        ContentConversationView conversation = detail.conversation();
        var message = detail.messages().stream()
                .filter(row -> "user".equalsIgnoreCase(row.senderType()) && body.equals(row.content()))
                .reduce((left, right) -> right).orElse(null);
        publishAfterCommit(ConversationMessageEvent.builder()
                .conversationNo(conversation.conversationNo()).messageId(message == null ? null : message.id())
                .eventType(type).senderType("USER").senderName("User").body(body)
                .ts(message == null ? LocalDateTime.now(clock) : message.createdAt())
                .ownerAgentId(conversation.ownerAgentId()).ownerAgentName(conversation.ownerAgentName()).build());
    }

    /** SSE is an observation of a durable commit, never a preview of an in-flight command. */
    private void publishAfterCommit(ConversationMessageEvent event) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            eventPublisher.publishEvent(event);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                eventPublisher.publishEvent(event);
            }
        });
    }

    private void audit(String action, String resourceType, String resourceId, Long userId, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action).resourceType(resourceType).resourceId(resourceId).bizNo(resourceId)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .result("SUCCESS").riskLevel("MEDIUM").detail(detail).build());
    }

    private String uniqueNo(String prefix, LocalDateTime now) {
        return prefix + now.format(NUMBER_TIME) + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private String hash(Object... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Object value : values) {
                digest.update(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String normalizeLanguage(String value) {
        String base = InterfaceLanguages.baseCode(value);
        return switch (base) {
            case "zh" -> "zh-CN";
            case "vi" -> "vi-VN";
            case "en" -> "en-US";
            default -> base;
        };
    }

    private long bounded(Long value, long min, long max, long fallback) {
        long candidate = value == null ? fallback : value;
        return Math.max(min, Math.min(max, candidate));
    }

    private boolean validUser(Long userId) { return userId != null && userId > 0; }
    private boolean validKey(String value) { return StringUtils.hasText(value) && value.trim().length() <= 128; }
    private boolean validExpectation(String status, Long version) {
        return StringUtils.hasText(status) && version != null && version >= 0;
    }
    private boolean matches(String currentStatus, Long currentVersion, String expectedStatus, Long expectedVersion) {
        return normalizeUpper(currentStatus).equals(normalizeUpper(expectedStatus))
                && (currentVersion == null ? 0L : currentVersion.longValue()) == expectedVersion.longValue();
    }
    private String normalizeUpper(String value) {
        return StringUtils.hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : "";
    }
    private String normalizeLower(String value) {
        return StringUtils.hasText(value) ? value.trim().toLowerCase(Locale.ROOT) : "";
    }
    private String safeNo(String value) { return StringUtils.hasText(value) ? value.trim() : ""; }
    private <T> ApiResult<T> forbidden() { return ApiResult.fail(403, "USER_SUBJECT_REQUIRED"); }
    private <T> ApiResult<T> hiddenNotFound(String code) { return ApiResult.fail(404, code); }
    private <T> ApiResult<T> validation(String code) { return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), code); }
    private <T> ApiResult<T> idempotencyRequired() { return ApiResult.fail(400, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name()); }
    private <T> ApiResult<T> conflict(String code) { return ApiResult.fail(409, code); }
    private <T> ApiResult<T> conversationConflict() { return ApiResult.fail(409, "CONVERSATION_CONFLICT"); }
    private <T> ApiResult<T> invalidConversationState() { return ApiResult.fail(409, "CONVERSATION_INVALID_STATE"); }

    public record ReplyRequest(String body, String expectedStatus, Long expectedVersion,
            String kind,String attachmentId,String clientMessageId,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=ffdd.opsconsole.content.dto.SupportBindingRequest.StrictId.class) Long expectedAssignmentId) {
        public ReplyRequest(String body,String expectedStatus,Long expectedVersion){this(body,expectedStatus,expectedVersion,null,null,null,null);}
        @Override public String toString() {
            if(kind!=null || attachmentId!=null || clientMessageId!=null || expectedAssignmentId!=null)
                return ffdd.opsconsole.content.dto.SupportMessagePayload.encode(this);
            String base="ReplyRequest[body="+body+", expectedStatus="+expectedStatus+", expectedVersion="+expectedVersion;
            return base+(kind==null && attachmentId==null && clientMessageId==null && expectedAssignmentId==null ? "]"
                : ", kind="+kind+", attachmentId="+attachmentId+", clientMessageId="+clientMessageId+", expectedAssignmentId="+expectedAssignmentId+"]");
        }
    }
    public record StartConversationRequest(String conversationType, String openingText,
            String kind,String attachmentId,String clientMessageId,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=ffdd.opsconsole.content.dto.SupportBindingRequest.StrictId.class) Long expectedAssignmentId) {
        public StartConversationRequest(String conversationType,String openingText){this(conversationType,openingText,null,null,null,null);}
        @Override public String toString() {
            if(kind!=null || attachmentId!=null || clientMessageId!=null || expectedAssignmentId!=null)
                return ffdd.opsconsole.content.dto.SupportMessagePayload.encode(this);
            String base="StartConversationRequest[conversationType="+conversationType+", openingText="+openingText;
            return base+(kind==null && attachmentId==null && clientMessageId==null && expectedAssignmentId==null ? "]"
                : ", kind="+kind+", attachmentId="+attachmentId+", clientMessageId="+clientMessageId+", expectedAssignmentId="+expectedAssignmentId+"]");
        }
    }
    public record ConversationCategoryAvailability(String type, boolean enabled) {}
}
