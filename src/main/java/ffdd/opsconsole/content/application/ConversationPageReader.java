package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.ContentConversationView;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.dto.ConversationQueryRequest;
import ffdd.opsconsole.content.mapper.ConversationInboxMapper;
import ffdd.opsconsole.content.mapper.ConversationInboxMapper.PageKey;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;

@ApplicationService
@RequiredArgsConstructor
public class ConversationPageReader {
    private final ConversationInboxMapper inbox;
    private final ObjectProvider<RobotSupportService> robots;

    public PageResult<ContentConversationView> read(List<ReadScope> scopes, ConversationQueryRequest request,
                                                    LocalDateTime updatedAfter, String afterConversationNo) {
        long page=request.pageNum(), size=request.pageSize();
        if (size>100) throw new BizException(422,"SUPPORT_PAGE_INVALID");
        SupportWorkbenchService.validatePage(page,(int)size);
        var primary=scopes.get(0);
        var robotService=robots.getIfAvailable();
        boolean robotScope=updatedAfter==null
                ? scopes.stream().anyMatch(scope->RobotSupportService.applicable(scope.mode(),scope.requestedGroupId()))
                : RobotSupportService.applicable(request.readMode(),request.groupId());
        boolean includeRobots=robotService!=null && robotScope
                && (request.ownerAgentId()==null || request.ownerAgentId().isBlank()
                    || primary.actorId().toString().equals(request.ownerAgentId().trim()))
                && !Boolean.TRUE.equals(request.archived()) && !Boolean.TRUE.equals(request.unreadOnly())
                && (request.status()==null || request.status().isBlank() || "OPEN".equalsIgnoreCase(request.status()))
                && (request.type()==null || request.type().isBlank() || "advisor".equalsIgnoreCase(request.type()));
        Map<String,Object> q=new HashMap<>();
        q.put("scope",primary);
        q.put("includePersonal",scopes.size()>1);
        q.put("includeRobots",includeRobots);
        q.put("userId",request.userId());
        q.put("status",request.status()==null?null:request.status().trim());
        q.put("type",request.type()==null?null:request.type().trim());
        q.put("keyword",request.keyword()==null?null:request.keyword().trim());
        q.put("archived",request.archived());
        q.put("unreadOnly",request.unreadOnly());
        q.put("updatedAfter",updatedAfter);
        q.put("afterConversationNo",afterConversationNo);
        q.put("pageSize",size);
        long offset=(page-1)*size;
        q.put("offset",offset);
        long total=inbox.pageCount(q);
        if (offset>=total) return new PageResult<>(total,page,size,List.of());
        var keys=inbox.pageKeys(q);
        var real=keys.stream().filter(k->!k.robot()).map(PageKey::id).toList();
        var rows=new HashMap<PageKey,ContentConversationView>();
        if (!real.isEmpty()) {
            q.put("ids",real);
            q.put("offset",0);
            for (var row:inbox.pageDetails(q)) rows.put(new PageKey(row.id(),false),row);
        }
        if (includeRobots) {
            var ids=keys.stream().filter(PageKey::robot).map(PageKey::id).toList();
            for (var row:robotService.inboxRows(ids)) rows.put(new PageKey(row.id(),true),row);
        }
        if (rows.size()!=keys.size()) throw new BizException(409,"M3_CONVERSATION_SNAPSHOT_UNSTABLE");
        return new PageResult<>(total,page,size,keys.stream().map(rows::get).toList());
    }
}
