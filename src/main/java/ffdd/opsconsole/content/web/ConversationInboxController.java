package ffdd.opsconsole.content.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.RobotSupportService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.SupportSessionService;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.dto.ConversationQueryRequest;
import ffdd.opsconsole.content.mapper.ConversationInboxMapper;
import ffdd.opsconsole.content.mapper.ConversationInboxMapper.Fact;
import ffdd.opsconsole.content.mapper.ConversationInboxMapper.Preview;
import ffdd.opsconsole.content.web.OpsConversationController.InboxRow;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/conversations/inbox")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('service_m3_read')")
@Transactional(isolation=Isolation.REPEATABLE_READ)
public class ConversationInboxController {
    private final ProductionSupportPathGuard guard;
    private final SupportOwnershipService ownership;
    private final SupportSessionService sessions;
    private final ObjectProvider<RobotSupportService> robots;
    private final ConversationInboxMapper inbox;
    private final ObjectMapper json;
    private final ffdd.opsconsole.shared.admin.AdminIdentities adminIdentities;

    // Hash only actors already present in this response, so an unrelated rename changes no page.
    private Map<Long, ffdd.opsconsole.shared.admin.AdminIdentities.Identity> inboxActors(
            java.util.Collection<Fact> facts, List<InboxRow> records) {
        var ids = new java.util.TreeSet<Long>();
        for (var fact : facts) {
            if (fact.ownerAgentId() != null && fact.ownerAgentId().matches("[0-9]+"))
                ids.add(Long.valueOf(fact.ownerAgentId()));
        }
        for (var record : records) {
            String agent = record.conversation().ownerAgentId();
            if (agent != null && agent.matches("[0-9]+")) ids.add(Long.valueOf(agent));
            if (record.holder() != null && record.holder().adminId() != null) ids.add(record.holder().adminId());
        }
        if (ids.isEmpty()) return Map.of();
        var directory = adminIdentities.load();
        var visible = new LinkedHashMap<Long, ffdd.opsconsole.shared.admin.AdminIdentities.Identity>();
        for (var id : ids) visible.put(id, directory.byId(id));
        return visible;
    }

    // The client cannot request a broader read mode. Supervisors who also serve customers see the union.
    private List<ReadScope> scopes() {
        guard.requireOpsWriteAllowed();
        var primary = ownership.defaultQueryScope(null, null);
        if (primary.mode() == ReadMode.MANAGED && ownership.availableReadModes().contains(ReadMode.PERSONAL)) {
            return List.of(primary, ownership.queryScope(ReadMode.PERSONAL, null, null));
        }
        return List.of(primary);
    }

    @GetMapping("/scope")
    public ApiResult<ReadScope> scope() {
        return ApiResult.ok(scopes().get(0));
    }

    public record Summary(int waiting, int unassigned, LocalDateTime oldest) {}
    public record Snapshot(Long actorId, ReadMode mode, String version, boolean unchanged,
                           Summary summary, List<Fact> history, List<InboxRow> records, List<Preview> previews) {}

    @GetMapping
    public ApiResult<Snapshot> snapshot(@RequestParam(defaultValue="false") boolean summaryOnly,
            @RequestParam(required=false) String dock, @RequestParam(required=false) String knownVersion,
            @RequestParam org.springframework.util.MultiValueMap<String,String> parameters)
            throws IOException, NoSuchAlgorithmException {
        boolean routing = ffdd.opsconsole.content.application.SupportCustomerSelection.flag(parameters,"includeRouting");
        if (routing && !summaryOnly) throw new BizException(422,"M3_INBOX_ROUTING_REQUIRES_SUMMARY");
        var scopes = scopes();
        var primary = scopes.get(0);
        var rows = new LinkedHashMap<String,ContentConversationView>();
        var facts = new LinkedHashMap<String,Fact>();
        var robotService = robots.getIfAvailable();
        for (var scope : scopes) {
            if (summaryOnly) {
                for (var fact : inbox.facts(scope,routing)) {
                    var previous = facts.putIfAbsent(fact.conversationNo(), fact);
                    if (previous != null && !previous.equals(fact)) throw new BizException(409,"M3_CONVERSATION_SNAPSHOT_UNSTABLE");
                }
            }
            var query = new HashMap<String,Object>();
            query.put("scope", scope);
            query.put("pageSize", Integer.MAX_VALUE);
            query.put("offset", 0);
            if (summaryOnly && dock != null && !dock.isBlank()) query.put("dock", dock);
            List<ContentConversationView> index = summaryOnly && !query.containsKey("dock") ? List.of() : inbox.index(query);
            if (robotService != null && RobotSupportService.applicable(scope.mode(), null)) {
                var request = new ConversationQueryRequest(null,null,null,null,null,null,1L,
                        (long) Integer.MAX_VALUE,null,scope.mode(),null);
                var real = new PageResult<ContentConversationView>(index.size(),1,Integer.MAX_VALUE,index);
                index = robotService.inbox(request, real, page -> {
                    throw new IllegalStateException("Inbox is already complete");
                }).getRecords();
            }
            for (var row : index) {
                if (summaryOnly && !row.robot() && !row.conversationNo().equals(dock)) continue;
                var previous = rows.putIfAbsent(row.conversationNo(), row);
                if (previous != null && !previous.equals(row)) throw new BizException(409,"M3_CONVERSATION_SNAPSHOT_UNSTABLE");
            }
        }
        var waiting = new HashSet<Long>();
        var unassigned = new HashSet<Long>();
        LocalDateTime oldest = null;
        if (summaryOnly) for (var row : facts.values()) {
            if (row.archived() || row.pendingReplyCount() == 0 || RobotSupportService.robotConversation(row.conversationNo())) continue;
            (row.ownerAgentId() == null ? unassigned : waiting).add(row.userId());
            if (row.pendingReplySince() != null && (oldest == null || row.pendingReplySince().isBefore(oldest))) oldest = row.pendingReplySince();
        }
        var summary = summaryOnly ? new Summary(waiting.size(), unassigned.size(), oldest) : null;
        var customers = rows.values().stream().filter(r -> !r.robot()).map(ContentConversationView::userId)
                .filter(Objects::nonNull).distinct().toList();
        var holders = new HashMap<Long,SupportSessionService.Holder>();
        for (int i=0; i<customers.size(); i+=1000) {
            holders.putAll(sessions.holders(customers.subList(i, Math.min(customers.size(), i+1000))));
        }
        var records = rows.values().stream().map(r -> new InboxRow(r, holders.get(r.userId()))).toList();

        // A digest is a transfer hint only. Re-run all live authorization and data reads before comparing.
        var digest = MessageDigest.getInstance("SHA-256");
        json.writeValue(new DigestOutputStream(OutputStream.nullOutputStream(), digest),
                List.of(scopes, summaryOnly, facts.values(), records, inboxActors(facts.values(), records)));
        String version = HexFormat.of().formatHex(digest.digest());
        boolean unchanged = version.equals(knownVersion);
        List<Preview> previews = List.of();
        if (!summaryOnly && !unchanged) {
            // Prioritize the oldest waiting customers, then recent conversations. The UI fetches other visible texts on demand.
            var first = rows.values().stream().filter(r -> !r.robot() && !r.archived())
                    .sorted(Comparator.comparing(ContentConversationView::pendingReplySince, Comparator.nullsLast(Comparator.naturalOrder())))
                    .limit(100).map(ContentConversationView::id).toList();
            previews = texts(scopes, first);
        }
        if (!scopes.equals(scopes())) throw new BizException(409,"M3_CONVERSATION_SCOPE_CHANGED");
        return ApiResult.ok(new Snapshot(primary.actorId(), primary.mode(), version, unchanged, summary,
                unchanged ? List.of() : List.copyOf(facts.values()),
                unchanged ? List.of() : records, previews));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.content.application.ConversationPageReader pages;

    public record Page(long total, long pageNum, long pageSize,
                       @com.fasterxml.jackson.annotation.JsonUnwrapped Snapshot snapshot) {}

    @GetMapping(params={"pageNum","!pageSize"})
    public ApiResult<?> snapshotPage(@RequestParam long pageNum,
            @RequestParam(defaultValue="false") boolean summaryOnly,
            @RequestParam org.springframework.util.MultiValueMap<String,String> parameters)
            throws IOException, NoSuchAlgorithmException {
        return snapshotPage(pageNum,20,summaryOnly,parameters);
    }

    @GetMapping(params="pageSize")
    public ApiResult<?> snapshotPage(@RequestParam(defaultValue="1") long pageNum, @RequestParam int pageSize,
            @RequestParam(defaultValue="false") boolean summaryOnly,
            @RequestParam org.springframework.util.MultiValueMap<String,String> parameters)
            throws IOException, NoSuchAlgorithmException {
        String knownVersion=parameters.getFirst("knownVersion");
        if (summaryOnly) return snapshot(true,parameters.getFirst("dock"),knownVersion,parameters);
        if (ffdd.opsconsole.content.application.SupportCustomerSelection.flag(parameters,"includeRouting"))
            throw new BizException(422,"M3_INBOX_ROUTING_REQUIRES_SUMMARY");
        var scopes=scopes();
        var primary=scopes.get(0);
        var page=pages.read(scopes,new ConversationQueryRequest(null,null,null,null,null,null,
                pageNum,(long)pageSize,null,primary.mode(),null),null,null);
        var holders=sessions.holders(page.getRecords().stream().filter(row->!row.robot())
                .map(ContentConversationView::userId).filter(Objects::nonNull).distinct().toList());
        var records=page.getRecords().stream().map(row->new InboxRow(row,holders.get(row.userId()))).toList();
        var digest=MessageDigest.getInstance("SHA-256");
        json.writeValue(new DigestOutputStream(OutputStream.nullOutputStream(),digest),
                List.of(scopes,pageNum,pageSize,page.getTotal(),records,inboxActors(List.of(), records)));
        String version=HexFormat.of().formatHex(digest.digest());
        boolean unchanged=version.equals(knownVersion);
        var previews=unchanged ? List.<Preview>of() : texts(scopes,page.getRecords().stream()
                .filter(row->!row.robot() && !row.archived()).map(ContentConversationView::id).toList());
        if (!scopes.equals(scopes())) throw new BizException(409,"M3_CONVERSATION_SCOPE_CHANGED");
        return ApiResult.ok(new Page(page.getTotal(),pageNum,pageSize,new Snapshot(primary.actorId(),primary.mode(),
                version,unchanged,null,List.of(),unchanged?List.of():records,previews)));
    }

    @GetMapping("/previews")
    public ApiResult<List<Preview>> previews(@RequestParam List<Long> ids) {
        if (ids.isEmpty() || ids.size()>100) throw new BizException(422,"M3_PREVIEW_SIZE_INVALID");
        return ApiResult.ok(texts(scopes(), ids));
    }

    private List<Preview> texts(List<ReadScope> scopes, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        var result = new LinkedHashMap<Long,Preview>();
        for (var scope : scopes) {
            for (var row : inbox.previews(scope, ids)) result.putIfAbsent(row.id(), row);
        }
        return List.copyOf(result.values());
    }
}
