package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.AppSupportAdvisorView;
import ffdd.opsconsole.content.domain.ContentConversationDetail;
import ffdd.opsconsole.content.domain.ContentConversationMessageView;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.ConversationCustomerProfile;
import ffdd.opsconsole.content.domain.ConversationCustomerProfile.CustomerNote;
import ffdd.opsconsole.content.domain.ConversationUserClear;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.dto.ConversationQueryRequest;
import ffdd.opsconsole.content.dto.ConversationReplyRequest;
import ffdd.opsconsole.content.mapper.AppConversationInboxMapper.Dismissal;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotSupportService {
    private static final String SELECT = """
            SELECT r.id AS user_id,r.nickname,r.rank_code,r.registered_at,r.support_agent_id,r.support_assignment_version,
                COALESCE(NULLIF(a.nickname,''),a.username) AS adviser,
                c.id,c.conversation_no,c.last_message_id,c.user_read_through,c.cleared_peer_key,c.clear_through,c.dismissed_through,
                m.body,m.created_at,m.attachment_id
            FROM nx_robot_account r JOIN nx_admin a ON a.id=r.support_agent_id
            LEFT JOIN nx_robot_conversation c ON r.id=c.user_id
            LEFT JOIN nx_robot_support_message m ON m.id=c.last_message_id
            """;
    private static final int HISTORY = 50;
    private static final String CLEAR_SCOPE = "CONVERSATION_USER_CLEAR";
    private final JdbcTemplate db;
    private final RobotSupportAttachmentService attachments;
    private final Clock clock;
    private final org.springframework.context.ApplicationEventPublisher events;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotAppCommandStore commands;

    public record RobotMessage(long customer, ConversationMessageEvent message) {}

    // Account type is independent of the current agent's access and the account's enabled state.
    public boolean handlesCustomer(long customer) {
        return attachments.handlesCustomer(customer);
    }

    @Transactional(readOnly=true, propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public boolean canReadEvent(long customer, long agent) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=? AND support_agent_id=? AND enabled=1)",
                Boolean.class, customer, agent);
    }
    private final SupportOwnershipService ownership;
    private final ffdd.opsconsole.platform.facade.PlatformConfigFacade config;

    public boolean canReadConversation(String no, long actor) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_account r JOIN nx_robot_conversation c ON c.user_id=r.id
                              WHERE c.conversation_no=? AND r.support_agent_id=? AND r.enabled=1)
                """, Boolean.class, no, actor);
    }

    public static boolean robotConversation(String no) {
        return no != null && no.matches("RC-[A-F0-9-]{36}");
    }

    public static boolean applicable(ReadMode mode, Long groupId) {
        return groupId == null && (mode == null || mode == ReadMode.PERSONAL || mode == ReadMode.ALL);
    }

    public AppSupportAdvisorView advisor(long user) {
        var row = customer(user);
        return new AppSupportAdvisorView(row.assignment(), row.agent(), row.adviser(), "ASSIGNED", "UNKNOWN");
    }

    public List<AppSupportService.ConversationCategoryAvailability> categories() {
        return List.of(new AppSupportService.ConversationCategoryAvailability("advisor", ConversationCategoryPolicy.enabled(config, "advisor")),
                new AppSupportService.ConversationCategoryAvailability("support", false),
                new AppSupportService.ConversationCategoryAvailability("ai", false));
    }

    @Transactional(readOnly = true)
    public PageResult<ContentConversationView> appList(long user, String status, Long page, Long size, Long before) {
        var row = customer(user);
        var found = row.id() != null && (before == null || row.id() < before)
                && row.hasVisibleHistory()
                && (status == null || status.isBlank() || "OPEN".equalsIgnoreCase(status));
        long p = page == null ? 1 : page;
        long s = size == null ? 20 : size;
        return new PageResult<>(found ? 1 : 0, p, s, found && p == 1 ? List.of(view(row, true)) : List.of());
    }

    public ApiResult<AppConversationManagementService.Management> management(long user) {
        if (commands == null) return ApiResult.ok(new AppConversationManagementService.Management(false, List.of()));
        var row = customer(user);
        var cleared = row.clearThrough() == null ? List.<ConversationUserClear>of()
                : List.of(new ConversationUserClear(row.clearedPeer(), row.clearThrough(), List.of(row.no())));
        return ApiResult.ok(new AppConversationManagementService.Management(true, cleared));
    }

    @Transactional
    public ApiResult<ConversationUserClear> clear(long user, String no, String key,
            AppConversationManagementService.ClearRequest request) {
        if (commands == null) return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
        if (key == null || !key.trim().matches("[A-Za-z0-9._:-]{8,128}")) {
            return ApiResult.fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (!AppConversationManagementService.valid(no, request)) {
            return ApiResult.fail(422, "CONVERSATION_USER_CLEAR_INVALID");
        }
        String commandKey = key.trim();
        String fingerprint = List.of(no, request.scope(), request.peerKey(), new TreeMap<>(request.expectedVersions())).toString();
        var row = lockCustomer(user);
        var replay = commands.replay(user, CLEAR_SCOPE, commandKey, fingerprint, ConversationUserClear.class);
        if (replay != null) return replay;
        if (db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_support_message
                WHERE conversation_id=? AND sender_id=? AND sender_type='user' AND command_key=?)
                """, Boolean.class, row.id(), user, commandKey)) {
            return ApiResult.fail(409, "SUPPORT_COMMAND_AMBIGUOUS");
        }
        ApiResult<ConversationUserClear> result;
        if (!no.equals(row.no()) || !("agent:" + row.agent()).equals(request.peerKey())
                || !request.conversationIds().equals(List.of(no))) {
            result = ApiResult.fail(404, "CONVERSATION_NOT_FOUND");
        } else if (!Objects.equals(row.lastId(), request.expectedVersions().get(no))) {
            result = ApiResult.fail(409, "CONVERSATION_USER_CLEAR_CONFLICT");
        } else {
            long through = Math.max(row.lastId(), row.clearBoundary());
            db.update("UPDATE nx_robot_conversation SET cleared_peer_key=?,clear_through=? WHERE id=?",
                    request.peerKey(), through, row.id());
            result = ApiResult.ok(new ConversationUserClear(request.peerKey(), through, List.of(no)));
        }
        commands.record(user, CLEAR_SCOPE, commandKey, fingerprint, result);
        return result;
    }

    public ApiResult<List<Dismissal>> dismissals(long user) {
        if (commands == null) return ApiResult.fail(404, "RESOURCE_NOT_FOUND");
        var row = customer(user);
        return ApiResult.ok(row.dismissedThrough() == null
                ? List.of() : List.of(new Dismissal(row.no(), row.dismissedThrough())));
    }

    @Transactional
    public ApiResult<Dismissal> dismiss(long user, String no, Long through) {
        if (commands == null) return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
        if (no == null || no.isBlank() || no.length() > 40 || through == null || through <= 0) {
            return ApiResult.fail(400, "CONVERSATION_DISMISSAL_INVALID");
        }
        var row = lockCustomer(user);
        if (!no.equals(row.no()) || !visibleMessage(row, through)) {
            return ApiResult.fail(404, "CONVERSATION_MESSAGE_NOT_FOUND");
        }
        long updated = row.dismissedThrough() == null ? through : Math.max(row.dismissedThrough(), through);
        db.update("UPDATE nx_robot_conversation SET dismissed_through=? WHERE id=?", updated, row.id());
        return ApiResult.ok(new Dismissal(no, updated));
    }

    private boolean visibleMessage(Row row, long id) {
        return id > row.clearBoundary() && db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM nx_robot_support_message WHERE conversation_id=? AND id=?)",
                Boolean.class, row.id(), id);
    }

    public List<ContentConversationView> inboxRows(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        String slots = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<>(ids);
        args.add(ownership.actorId());
        return db.query(SELECT + " WHERE c.id IN (" + slots + ") AND r.enabled=1 AND r.support_agent_id=?",
                this::row, args.toArray()).stream().map(r->view(r,false)).toList();
    }

    public PageResult<ContentConversationView> inbox(ConversationQueryRequest q,
            PageResult<ContentConversationView> real, java.util.function.LongFunction<PageResult<ContentConversationView>> realPage) {
        long actor = ownership.actorId();
        if (!applicable(q.readMode(), q.groupId()) || Boolean.TRUE.equals(q.archived())
                || Boolean.TRUE.equals(q.unreadOnly())
                || (q.ownerAgentId() != null && !q.ownerAgentId().isBlank()
                    && !Long.toString(actor).equals(q.ownerAgentId().trim()))
                || (q.status() != null && !q.status().isBlank() && !"OPEN".equalsIgnoreCase(q.status()))
                || (q.type() != null && !q.type().isBlank() && !"advisor".equalsIgnoreCase(q.type()))) return real;
        var own = db.query(SELECT + " WHERE r.enabled=1 AND r.support_agent_id=? AND c.id IS NOT NULL",
                this::row, actor).stream()
                .filter(r -> (q.userId() == null || q.userId().equals(r.user())) && matches(r, q.keyword()))
                .map(r -> view(r, false)).toList();
        if (own.isEmpty()) return real;
        long page = real.getPageNum(), size = real.getPageSize();
        var rows = new ArrayList<>(own);
        for (long p = 1; p <= page && (p - 1) * size < real.getTotal(); p++) {
            rows.addAll((p == page ? real : realPage.apply(p)).getRecords());
        }
        rows.sort(Comparator.comparing(ContentConversationView::lastMessageAt,
                Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(ContentConversationView::id, Comparator.reverseOrder()));
        return new PageResult<>(real.getTotal() + own.size(), page, size,
                rows.stream().skip((page - 1) * size).limit(size).toList());
    }

    @Transactional(readOnly = true)
    public ContentConversationDetail appDetail(long user, String no, Long before) {
        var row = customer(user);
        if (!no.equals(row.no())) throw missing();
        return detail(row, before, true, false);
    }

    public ContentConversationDetail adminDetail(String no, boolean includeProfile) {
        return detail(owned(no), null, false, includeProfile);
    }

    public ffdd.opsconsole.content.domain.ContentConversationMessagePage history(String no, Long before) {
        var row = owned(no);
        var detail = detail(row, before, false, false, 10);
        var identity = new ffdd.opsconsole.content.domain.ContentConversationMessagePage.CustomerIdentity(
                row.user(), "U" + row.user(), row.nickname(), null, "en-US");
        return new ffdd.opsconsole.content.domain.ContentConversationMessagePage(
                detail.conversation(), detail.messages(), detail.historyTruncated(), detail.nextCursor(), identity,
                new ffdd.opsconsole.content.domain.ContentConversationMessagePage.ReplyContext(true, List.of()), List.of());
    }

    @Transactional
    public ContentConversationDetail start(long user, String key, AppSupportService.StartConversationRequest request) {
        if (request == null || !"advisor".equalsIgnoreCase(request.conversationType())) throw new BizException(422, "CONVERSATION_CATEGORY_UNSUPPORTED");
        if (!ConversationCategoryPolicy.enabled(config, "advisor")) throw new BizException(409, "CONVERSATION_CATEGORY_DISABLED");
        var row = lockCustomer(user);
        if (row.no() == null) {
            db.update("INSERT INTO nx_robot_conversation(user_id,conversation_no) VALUES (?,?)",
                    user, "RC-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT));
            row = customer(user);
        }
        append(row, true, key, request.clientMessageId(), request.openingText(), request.kind(), request.attachmentId(),
                request.expectedAssignmentId(), null, null);
        return appDetail(user, row.no(), null);
    }

    @Transactional
    public ContentConversationDetail appReply(long user, String no, String key, AppSupportService.ReplyRequest request) {
        var row = lockCustomer(user);
        if (!no.equals(row.no())) throw missing();
        if (request == null) throw new BizException(422, "MESSAGE_REQUIRED");
        append(row, true, key, request.clientMessageId(), request.body(), request.kind(), request.attachmentId(),
                request.expectedAssignmentId(), request.expectedStatus(), request.expectedVersion());
        return appDetail(user, no, null);
    }

    @Transactional
    public OpsConversationService.MessageCommandResult reply(String no, String key, ConversationReplyRequest request) {
        var row = lockOwned(no);
        if (request == null || Boolean.TRUE.equals(request.strongReminder()) || request.skuId() != null
                || request.linkTarget() != null || (request.replyTargets() != null && !request.replyTargets().isEmpty())) {
            throw new BizException(422, "SUPPORT_MESSAGE_KIND_UNSUPPORTED");
        }
        long id = append(row, false, key, request.clientMessageId(), request.body(), request.kind(), request.attachmentId(),
                request.expectedAssignmentId(), request.expectedStatus(), request.expectedVersion());
        return new OpsConversationService.MessageCommandResult(ApiResult.ok(view(owned(no), false)),
                new OpsConversationService.SentMessage(id, request.clientMessageId(), false));
    }

    @Transactional
    public ContentConversationDetail markRead(long user, String no, Long through) {
        var row = lockCustomer(user);
        if (!no.equals(row.no())) throw missing();
        if (through != null && visibleMessage(row, through)) {
            db.update("UPDATE nx_robot_conversation SET user_read_through=GREATEST(user_read_through,?) WHERE id=?", through, row.id());
        }
        return appDetail(user, no, null);
    }

    @Transactional
    public List<String> tag(String no, String value, boolean add) {
        var row = lockOwned(no);
        String tag = required(value, 64, "SUPPORT_CUSTOMER_TAG_INVALID");
        if (add) db.update("INSERT IGNORE INTO nx_robot_support_tag(user_id,tag) VALUES (?,?)", row.user(), tag);
        else db.update("DELETE FROM nx_robot_support_tag WHERE user_id=? AND tag=?", row.user(), tag);
        return tags(row.user());
    }

    @Transactional
    public CustomerNote addNote(String no, String body, String key) {
        var row = lockOwned(no);
        String content = required(body, 1000, "SUPPORT_CUSTOMER_NOTE_INVALID");
        String command = required(key, 128, "IDEMPOTENCY_KEY_REQUIRED");
        db.update("""
                INSERT INTO nx_robot_support_note(user_id,author_id,author_name,body,command_key,created_at)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                """, row.user(), row.agent(), row.adviser(), content, command, LocalDateTime.now(clock));
        var note = db.queryForObject("""
                SELECT * FROM nx_robot_support_note WHERE user_id=? AND author_id=? AND command_key=?
                """, this::note, row.user(), row.agent(), command);
        if (!content.equals(note.text())) throw new BizException(409, "IDEMPOTENCY_CONFLICT");
        return note;
    }

    @Transactional
    public void removeNote(String no, long id) {
        var row = lockOwned(no);
        if (db.update("UPDATE nx_robot_support_note SET deleted=1 WHERE id=? AND user_id=?", id, row.user()) != 1) {
            throw new BizException(404, "SUPPORT_CUSTOMER_NOTE_NOT_FOUND");
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> customerDetail(long user) {
        if (!ownership.authorizeRobotIfPresent(user)) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
        var row = customer(user);
        String evaluatedAt = clock.instant().toString();
        var customer = workbenchRow(row, evaluatedAt);
        customer.put("effectiveLanguage", "en-US");
        if (row.agent() != ownership.actorId()) {
            customer.put("conversationNo", null);
            customer.put("lastMessageAt", null);
        }
        var annotations = profile(row);
        var unknown = map("status", "UNKNOWN", "data", null, "evaluatedAt", evaluatedAt);
        var identity = map("customerId", row.user(), "userNo", "U" + row.user(), "nickname", row.nickname(),
                "vlevel", row.rank(), "vRank", row.rank(), "robot", true, "registeredAt",
                row.registeredAt().atZone(StorageTime.ZONE).toInstant().toString());
        var groups = map(
                "identity", map("status", "READY", "evaluatedAt", evaluatedAt, "data", identity),
                "annotations", map("status", "READY", "evaluatedAt", evaluatedAt, "data", map(
                        "systemTags", annotations.systemTags(), "customTags", annotations.customTags(), "notes", annotations.notes())),
                "service", map("status", "READY", "evaluatedAt", evaluatedAt, "data", map(
                        "agentName", row.adviser(), "agentAdminId", row.agent(), "assignmentSource", "ROBOT_ADMIN")),
                "devices", unknown, "finance", unknown, "risk", unknown, "actions", Map.of());
        return map("customer", customer, "evaluatedAt", evaluatedAt, "robot", true, "profile", groups);
    }

    public List<ffdd.opsconsole.user.domain.UserProfileListView> users(ffdd.opsconsole.user.dto.UserQueryRequest q) {
        if (q == null || q.riskMin() != null || q.riskBand() != null || q.phoneMasked() != null || q.phoneHash() != null
                || q.tier() != null || q.referralCode() != null || q.depositMin() != null || q.depositMax() != null
                || q.walletUsdtMin() != null || q.walletUsdtMax() != null || q.walletNexMin() != null || q.walletNexMax() != null
                || q.joinedFrom() != null || q.joinedTo() != null
                || (q.status() != null && !"ACTIVE".equalsIgnoreCase(q.status()))) return List.of();
        return db.query(SELECT + " WHERE r.enabled=1 AND r.support_agent_id=? ORDER BY r.id DESC", this::row, ownership.actorId())
                .stream().filter(row -> (q.userId() == null || q.userId().equals(row.user())) && matches(row, q.keyword()))
                .filter(row -> q.vRank() == null || q.vRank().equalsIgnoreCase(row.rank()))
                .map(row -> new ffdd.opsconsole.user.domain.UserProfileListView("U" + row.user(), row.nickname(), null, "+84",
                        "ACTIVE", null, row.rank(), null, null, null, null, null, null, null,
                        row.registeredAt(), null, null, map("id", row.agent(), "name", row.adviser()), null,
                        Map.of("robot", true))).toList();
    }

    public Map<String, Object> fullProfile(long user) {
        var row = customer(user);
        if (row.agent() != ownership.actorId()) throw missing();
        return map("robot", true, "profile", map("id", row.user(), "userId", row.user(),
                "userNo", "U" + row.user(), "nickname", row.nickname(), "vRank", row.rank(), "robot", true,
                "registeredAt", row.registeredAt().toString()));
    }

    public long customerCount(Long agentId, String keyword, ReadMode mode, Long groupId) {
        if (!applicable(mode, groupId)) return 0;
        long actor = ownership.actorId();
        if (agentId != null && agentId != actor) return 0;
        if (keyword == null || keyword.isBlank()) {
            return db.queryForObject("""
                    SELECT COUNT(*) FROM nx_robot_account r JOIN nx_admin a ON a.id=r.support_agent_id
                    WHERE r.enabled=1 AND r.support_agent_id=?
                    """, Long.class, actor);
        }
        return db.query(SELECT + " WHERE r.enabled=1 AND r.support_agent_id=?", this::row, actor)
                .stream().filter(row -> matches(row, keyword)).count();
    }

    public void appendCustomersLast(Map<String, Object> result, Long agentId, String filter, String keyword,
                                    ReadMode mode, Long groupId) {
        includeCustomers(result, agentId, filter, keyword, mode, groupId, null, true);
    }

    public void includeCustomers(Map<String, Object> result, Long agentId, String filter, String keyword,
                                 ReadMode mode, Long groupId, java.util.function.LongFunction<Map<String, Object>> realPageAt) {
        includeCustomers(result, agentId, filter, keyword, mode, groupId, realPageAt, false);
    }

    @SuppressWarnings("unchecked")
    private void includeCustomers(Map<String, Object> result, Long agentId, String filter, String keyword,
                                  ReadMode mode, Long groupId, java.util.function.LongFunction<Map<String, Object>> realPageAt,
                                  boolean robotsLast) {
        if (!"ALL".equalsIgnoreCase(filter) || !applicable(mode, groupId)) return;
        long actor = ownership.actorId();
        if (agentId != null && agentId != actor) return;
        var rows = db.query(SELECT + " WHERE r.enabled=1 AND r.support_agent_id=? ORDER BY r.id DESC",
                this::row, actor).stream().filter(r -> matches(r, keyword)).map(r -> workbenchRow(r, result.get("evaluatedAt"))).toList();
        if (rows.isEmpty()) return;
        var page = (Map<String, Object>) result.get("customers");
        var total = (Number) page.get("total");
        if (total == null) return;
        long offset = (((Number) page.get("pageNum")).longValue() - 1) * ((Number) page.get("pageSize")).longValue();
        int size = ((Number) page.get("pageSize")).intValue();
        var records = new ArrayList<>((List<Map<String, Object>>) page.get("records"));
        if (robotsLast) {
            long first = Math.max(0, offset - total.longValue());
            records.addAll(rows.stream().skip(first).limit(size - records.size()).toList());
            page.put("records", records);
            page.put("total", total.longValue() + rows.size());
            return;
        }
        if (offset < rows.size()) {
            records = new ArrayList<>(rows.stream().skip(offset).limit(size).toList());
        } else {
            records.clear();
        }
        if (records.size() < size && offset < total.longValue() + rows.size()) {
            long realStart = Math.max(0, offset - rows.size());
            long realPage = realStart / size + 1;
            long skip = realStart % size;
            for (int i = 0; i < 2 && records.size() < size; i++) {
                var real = realPage + i == ((Number) page.get("pageNum")).longValue()
                        ? page : (Map<String, Object>) realPageAt.apply(realPage + i).get("customers");
                var realRows = (List<Map<String, Object>>) real.get("records");
                records.addAll(realRows.stream().skip(i == 0 ? skip : 0).limit(size - records.size()).toList());
                if (realRows.size() < size) break;
            }
        }
        page.put("records", records);
        page.put("total", total.longValue() + rows.size());
    }

    private long append(Row row, boolean app, String key, String client, String value, String kind, String attachment,
                        Long assignment, String expectedStatus, Long expectedVersion) {
        boolean image = "IMAGE".equalsIgnoreCase(kind);
        if (image != (attachment != null) || (kind != null && !image && !"TEXT".equalsIgnoreCase(kind))) {
            throw new BizException(422, "SUPPORT_MESSAGE_KIND_UNSUPPORTED");
        }
        String body = image && (value == null || value.isBlank()) ? "" : required(value, 4000, "MESSAGE_REQUIRED");
        String command = required(key, 128, "IDEMPOTENCY_KEY_REQUIRED");
        if (app && commands != null && commands.result(row.user(), CLEAR_SCOPE, command, ConversationUserClear.class) != null) {
            throw new BizException(409, "SUPPORT_COMMAND_AMBIGUOUS");
        }
        long sender = app ? row.user() : row.agent();
        var old = db.query("SELECT id,body,client_message_id,attachment_id FROM nx_robot_support_message WHERE conversation_id=? AND sender_id=? AND command_key=?",
                (rs, i) -> map("id", rs.getLong(1), "body", rs.getString(2), "client", rs.getString(3), "attachment", rs.getString(4)), row.id(), sender, command);
        if (!old.isEmpty()) {
            if (!body.equals(old.get(0).get("body")) || !java.util.Objects.equals(client, old.get(0).get("client"))
                    || !java.util.Objects.equals(attachment, old.get(0).get("attachment"))) {
                throw new BizException(409, "IDEMPOTENCY_CONFLICT");
            }
            return (Long) old.get(0).get("id");
        }
        if (assignment != null && !assignment.equals(row.assignment())) throw new BizException(409, "SUPPORT_ASSIGNMENT_CHANGED");
        if ((expectedStatus != null && !"OPEN".equalsIgnoreCase(expectedStatus))
                || (expectedVersion != null && !expectedVersion.equals(row.lastId()))) {
            throw new BizException(409, "CONVERSATION_VERSION_CONFLICT");
        }
        var now = LocalDateTime.now(clock);
        db.update("""
                INSERT INTO nx_robot_support_message(conversation_id,sender_id,sender_type,sender_name,body,command_key,
                    client_message_id,attachment_id,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, row.id(), sender, app ? "user" : "agent", app ? row.nickname() : row.adviser(), body, command, client, attachment, now);
        long id = db.queryForObject("SELECT id FROM nx_robot_support_message WHERE conversation_id=? AND sender_id=? AND command_key=?",
                Long.class, row.id(), sender, command);
        if (image) attachments.attach(row.user(), sender, !app, attachment, id);
        db.update("UPDATE nx_robot_conversation SET last_message_id=? WHERE id=?", id, row.id());
        var message = ConversationMessageEvent.builder().conversationNo(row.no()).messageId(id)
                .eventType(ConversationMessageEvent.EventType.MESSAGE).senderType(app ? "USER" : "AGENT")
                .senderName(app ? row.nickname() : row.adviser()).body(body).ts(now)
                .ownerAgentId(Long.toString(row.agent())).ownerAgentName(row.adviser()).build();
        events.publishEvent(new RobotMessage(row.user(), message));
        return id;
    }

    public Map<String, Object> command(long actor, String key, boolean admin) {
        if (!admin && commands != null && key.length() >= 8 && key.length() <= 128) {
            var cleared = commands.result(actor, CLEAR_SCOPE, key, ConversationUserClear.class);
            if (cleared != null) {
                if (cleared.getCode() != 0) throw new BizException(cleared.getCode(), cleared.getMessage());
                return map("resultType", CLEAR_SCOPE, "result", cleared.getData());
            }
        }
        SupportAttachmentService.token(key);
        var replies = db.query("""
                SELECT c.conversation_no,m.id,m.client_message_id
                FROM nx_robot_support_message m JOIN nx_robot_conversation c ON c.id=m.conversation_id
                JOIN nx_robot_account r ON r.id=c.user_id
                WHERE m.sender_type=? AND m.sender_id=? AND m.command_key=? AND r.enabled=1
                  AND ((? AND r.support_agent_id=?) OR (NOT ? AND r.id=?))
                """, (rs, i) -> new SendReceipt(rs.getString(1), rs.getLong(2), rs.getString(3)),
                admin ? "agent" : "user", actor, key, admin, actor, admin, actor);
        if (replies.isEmpty()) return null;
        if (replies.size() != 1) throw new BizException(409, "SUPPORT_COMMAND_AMBIGUOUS");
        var sent = replies.get(0);
        if (!admin) return map("resultType", "conversation", "result", appDetail(actor, sent.no(), null));
        var data = new SendResult(view(owned(sent.no()), false),
                new OpsConversationService.SentMessage(sent.message(), sent.client(), false));
        return map("status", "SUCCEEDED", "resultType", "M3_CONVERSATION_REPLY", "result", ApiResult.ok(data));
    }

    private record SendReceipt(String no, Long message, String client) {}
    private record SendResult(@com.fasterxml.jackson.annotation.JsonUnwrapped ContentConversationView conversation,
                              OpsConversationService.SentMessage sentMessage) {}

    private ContentConversationDetail detail(Row row, Long before, boolean app, boolean includeProfile) {
        return detail(row, before, app, includeProfile, HISTORY);
    }

    private ContentConversationDetail detail(Row row, Long before, boolean app, boolean includeProfile, int limit) {
        var messages = db.query("""
                SELECT m.*,avatar.avatar_asset_id,avatar.avatar_version
                FROM nx_robot_support_message m
                LEFT JOIN nx_admin_account_state avatar ON ? AND m.sender_type='agent' AND m.sender_id=?
                    AND avatar.admin_id=m.sender_id AND avatar.is_deleted=0
                WHERE m.conversation_id=? AND m.id>? AND m.id<? ORDER BY m.id DESC LIMIT ?
                """, (rs, i) -> new ContentConversationMessageView(rs.getLong("id"), row.id(), row.no(),
                rs.getLong("sender_id"), rs.getString("sender_type"), rs.getString("sender_name"), rs.getString("body"),
                "sent", rs.getObject("created_at", LocalDateTime.class), row.assignment(), rs.getString("attachment_id") == null ? "TEXT" : "IMAGE", null,
                rs.getString("client_message_id"), rs.getString("attachment_id"), "VERIFIED", rs.getString("created_at"),
                null, null, null, rs.getString("avatar_asset_id"), rs.getObject("avatar_version", Long.class), null),
                app, row.agent(), row.id(), app ? row.clearBoundary() : 0, before == null ? Long.MAX_VALUE : before, limit + 1);
        boolean truncated = messages.size() > limit;
        if (truncated) messages.remove(limit);
        Collections.reverse(messages);
        var cursor = truncated ? messages.get(0).id() : null;
        return new ContentConversationDetail(view(row, app), messages, includeProfile ? profile(row) : null,
                truncated, cursor, app ? new ContentConversationDetail.AppWriteState(true, row.no())
                        : new ffdd.opsconsole.content.domain.ConversationWriteState(Long.toString(row.agent()), row.adviser(),
                        Long.toString(row.agent()), row.adviser(), row.no(), true));
    }

    private ContentConversationView view(Row row, boolean app) {
        int unread = app ? db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_support_message WHERE conversation_id=? AND sender_type='agent' AND id>?
                """, Integer.class, row.id(), Math.max(row.readThrough(), row.clearBoundary())) : 0;
        boolean showLast = !app || row.hasVisibleHistory();
        LocalDateTime lastAt = showLast ? row.lastAt() : null;
        return new ContentConversationView(row.id(), row.no(), row.user(), "advisor", "OPEN",
                Long.toString(row.agent()), row.adviser(), unread, showLast ? row.lastBody() : null, lastAt,
                null, null, null, null, null, null, null, app && lastAt == null ? row.registeredAt() : lastAt, row.lastId(),
                showLast ? row.lastId() : null, showLast ? (row.lastAttachment() == null ? "TEXT" : "IMAGE") : null,
                false, 0L, null, app ? row.clearThrough() : null, lastAt, row.nickname(), null);
    }

    private ConversationCustomerProfile profile(Row row) {
        return new ConversationCustomerProfile("U" + row.user(), row.nickname(), null, row.rank(),
                List.of("机器人"), tags(row.user()), null, null, null, null, null, null, null, null,
                null, null, row.registeredAt().toString(), null, List.of(),
                db.query("SELECT * FROM nx_robot_support_note WHERE user_id=? AND deleted=0 ORDER BY id DESC LIMIT 50",
                        this::note, row.user()));
    }

    private List<String> tags(long user) {
        return db.queryForList("SELECT tag FROM nx_robot_support_tag WHERE user_id=? ORDER BY tag", String.class, user);
    }

    private CustomerNote note(ResultSet rs, int i) throws SQLException {
        var created = rs.getObject("created_at", LocalDateTime.class).atZone(StorageTime.ZONE).toInstant();
        return new CustomerNote(rs.getString("id"), created.toEpochMilli(), rs.getString("author_name"),
                rs.getString("body"), rs.getLong("author_id"), rs.getString("author_name"), created.toString());
    }

    private Map<String, Object> workbenchRow(Row row, Object evaluatedAt) {
        return map("robot", true, "customerId", row.user(), "customerNo", "U" + row.user(),
                "nickname", row.nickname(), "agentId", row.agent(), "agentAdminId", row.agent(),
                "agentName", row.adviser(), "assignmentId", row.assignment(), "assignmentVersion", row.assignment(), "source", "ROBOT_ADMIN",
                "preferenceVersion", 0, "vlevel", row.rank(), "conversationNo", row.no(), "lastMessageAt", row.lastAt(),
                "registeredAt", row.registeredAt().toString(), "phone", null, "enabled", false, "due", false,
                "openCycleId", null, "waitingReply", false, "firstContact", false, "pendingReplyCount", 0,
                "waitingReplySinceAt", null, "firstContactSinceAt", null, "maintenanceDueAt", null,
                "lastEffectiveAt", null, "nextDueAt", null, "pendingConversationNo", null,
                "pendingThroughMessageId", null, "activityStatus", "UNKNOWN", "windowStatus", "UNKNOWN", "evaluatedAt", evaluatedAt);
    }

    private boolean matches(Row row, String keyword) {
        if (keyword == null || keyword.isBlank()) return true;
        String value = keyword.trim().toLowerCase(Locale.ROOT);
        return row.nickname().toLowerCase(Locale.ROOT).contains(value) || Long.toString(row.user()).equals(value)
                || ("u" + row.user()).equals(value)
                || (row.no() != null && row.no().toLowerCase(Locale.ROOT).contains(value));
    }

    private Row lockCustomer(long user) {
        db.queryForList("SELECT id FROM nx_robot_account WHERE id=? AND enabled=1 FOR UPDATE", user);
        return customer(user);
    }

    private Row lockOwned(String no) {
        return db.query(SELECT + " WHERE c.conversation_no=? AND r.support_agent_id=? AND r.enabled=1 FOR UPDATE OF r",
                this::row, no, ownership.actorId()).stream().findFirst().orElseThrow(RobotSupportService::missing);
    }

    private Row customer(long user) {
        return db.query(SELECT + " WHERE r.id=? AND r.enabled=1", this::row, user)
                .stream().findFirst().orElseThrow(RobotSupportService::missing);
    }

    private Row owned(String no) {
        return db.query(SELECT + " WHERE c.conversation_no=? AND r.support_agent_id=? AND r.enabled=1",
                this::row, no, ownership.actorId()).stream().findFirst().orElseThrow(RobotSupportService::missing);
    }

    private Row row(ResultSet rs, int i) throws SQLException {
        return new Row(rs.getLong("user_id"), rs.getString("nickname"), rs.getString("rank_code"),
                rs.getObject("registered_at", LocalDateTime.class), rs.getLong("support_agent_id"), rs.getString("adviser"),
                rs.getLong("support_assignment_version"),
                rs.getObject("id", Long.class), rs.getString("conversation_no"), rs.getLong("last_message_id"),
                rs.getLong("user_read_through"), rs.getString("body"), rs.getObject("created_at", LocalDateTime.class),
                rs.getString("attachment_id"), rs.getString("cleared_peer_key"),
                rs.getObject("clear_through", Long.class), rs.getObject("dismissed_through", Long.class));
    }

    private String required(String value, int max, String error) {
        if (value == null || value.isBlank() || value.trim().length() > max) throw new BizException(422, error);
        return value.trim();
    }

    private static BizException missing() { return new BizException(404, "CONVERSATION_NOT_FOUND"); }

    private record Row(Long user, String nickname, String rank, LocalDateTime registeredAt, long agent, String adviser, Long assignment,
                       Long id, String no, Long lastId, long readThrough, String lastBody, LocalDateTime lastAt,
                       String lastAttachment, String clearedPeer, Long clearThrough, Long dismissedThrough) {
        long clearBoundary() { return clearThrough == null ? 0 : clearThrough; }
        boolean hasVisibleHistory() { return clearThrough == null || lastId > clearThrough; }
    }
}
