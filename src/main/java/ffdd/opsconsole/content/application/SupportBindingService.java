package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportAssignment;
import ffdd.opsconsole.content.domain.SupportRules;
import ffdd.opsconsole.content.domain.SupportGroupFacts.*;
import ffdd.opsconsole.content.domain.SupportRandom.*;
import ffdd.opsconsole.content.dto.SupportBindingRequest;
import ffdd.opsconsole.content.dto.SupportRulesRequest;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.content.mapper.SupportGroupMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
public class SupportBindingService {
    private final SupportBindingMapper mapper;
    private final SupportOwnershipService ownership;
    private final AdminIdempotencyService idempotency;
    private final AuditLogService audit;
    private final ApplicationEventPublisher events;
    private final ffdd.opsconsole.content.domain.SupportAgentRepository agents;
    private final ProductionSupportPathGuard production;
    private final SupportGroupMapper groups;
    private final SupportUnboundPolicyService unboundPolicy;

    @Transactional
    public SupportRules rules() { managementScope(null,null);return mapper.rules(); }

    @Transactional
    public ffdd.opsconsole.shared.api.PageResult<Map<String,Object>> pool(String keyword, String reason, long page, int size) {
        return pool(keyword,reason,null,page,size);
    }
    @Transactional
    public ffdd.opsconsole.shared.api.PageResult<Map<String,Object>> pool(String keyword,String reason,Long group,long page,int size) {
        ReadScope scope=managementScope(group,null);
        if(page<1 || size<1 || size>100 || page>Long.MAX_VALUE/size) throw new BizException(422,"SUPPORT_PAGE_INVALID");
        long total=mapper.scopedPoolCount(scope,blank(reason),blank(keyword));
        List<Map<String,Object>> rows=new ArrayList<>();
        for(var row:mapper.scopedPool(scope,blank(reason),blank(keyword),(page-1)*size,size)) {
            Map<String,Object> projected=new LinkedHashMap<>(row);
            for(String field:List.of("routeId","routeGroupId","routeVersion"))projected.putIfAbsent(field,null);
            rows.add(projected);
        }
        return new ffdd.opsconsole.shared.api.PageResult<>(total,page,size,rows);
    }

    @Transactional
    public ffdd.opsconsole.shared.api.PageResult<Map<String,Object>> handover(Long agent,boolean unavailable,long page,int size) {
        return handover(agent,null,unavailable,page,size);
    }
    @Transactional
    public ffdd.opsconsole.shared.api.PageResult<Map<String,Object>> handover(Long agent,Long group,boolean unavailable,long page,int size) {
        ReadScope scope=managementScope(group,agent);
        if(page<1 || size<1 || size>100 || page>Long.MAX_VALUE/size) throw new BizException(422,"SUPPORT_PAGE_INVALID");
        return new ffdd.opsconsole.shared.api.PageResult<>(mapper.scopedHandoverCount(scope,unavailable),page,size,mapper.scopedHandover(scope,unavailable,(page-1)*size,size));
    }

    public ApiResult<SupportRules> updateRules(String key, SupportRulesRequest r) {
        ownership.requireSuperAdminSnapshot();
        if(mapper.rulesWriteGrantSnapshot(ownership.actorId()).isEmpty())throw new BizException(403,"SUPPORT_RULES_FORBIDDEN");
        if (r == null) throw new BizException(422,"SUPPORT_RULES_REQUIRED");
        validateCommand(key,r.reason());
        if (r.expectedVersion() == null || r.expectedVersion() < 1
                || !Set.of("LIMITED","UNLIMITED","UNCONFIGURED").contains(String.valueOf(r.inheritanceMode()))
                || ("LIMITED".equals(r.inheritanceMode()) ? r.maxInheritanceDepth()==null || r.maxInheritanceDepth()<0 : r.maxInheritanceDepth()!=null)
                || invalidDays(r.dormantDays()) || invalidDays(r.maintenanceDays()) || invalidDays(r.activityWindowDays())
                || (r.dormantDays()!=null && r.activityWindowDays()!=null && r.activityWindowDays()>r.dormantDays()))
            throw new BizException(422,"SUPPORT_RULES_INVALID");
        if(r.unboundAssignmentMode()!=null && !Set.of("AUTO_RANDOM","SUPERVISOR").contains(r.unboundAssignmentMode()))
            throw new BizException(422,"SUPPORT_RULES_INVALID");
        return command("RULES",key,r,()-> {
            mapper.lockRules();ownership.lockAgent(ownership.actorId());
            ownership.requireSuperAdmin();
            if(mapper.rulesWriteGrant(ownership.actorId()).isEmpty())throw new BizException(403,"SUPPORT_RULES_FORBIDDEN");
            SupportRules before=mapper.rules();
            if("UNCONFIGURED".equals(r.inheritanceMode())) {
                if(before==null || !Objects.equals(before.version(),r.expectedVersion()))
                    throw new BizException(409,"SUPPORT_RULES_VERSION_CONFLICT");
                if(!"UNCONFIGURED".equals(before.inheritanceMode()))
                    throw new BizException(422,"SUPPORT_RULES_INVALID");
            }
            if(mapper.updateRules(r.dormantDays(),r.maintenanceDays(),r.activityWindowDays(),r.inheritanceMode(),r.maxInheritanceDepth(),r.expectedVersion(),ownership.actorId(),r.reason().trim(),r.unboundAssignmentMode())!=1)
                throw new BizException(409,"SUPPORT_RULES_VERSION_CONFLICT");
            SupportRules after=mapper.rules();
            record("SUPPORT_RULES_CHANGED","1",key,r.reason(),Map.of("before",before,"after",after,"request",r));
            return ApiResult.ok(after);
        });
    }

    public ApiResult<List<SupportAssignment>> transfer(String key, SupportBindingRequest r) {
        validateTransfer(key,r);
        ApiResult<List<SupportAssignment>> result=command("TRANSFER",key,r,()->transferOnce(key,r));
        r.customers().forEach(c->ownership.customerQueryScope(c.id()));return result;
    }

    public ApiResult<List<ffdd.opsconsole.content.domain.SupportAgentAssignmentView>> transferLegacy(String key,SupportBindingRequest r) {
        validateTransfer(key,r);
        ApiResult<List<ffdd.opsconsole.content.domain.SupportAgentAssignmentView>> result=command("LEGACY_TRANSFER",key,r,()-> {
            transferOnce(key,r);
            Set<Long> ids=r.customers().stream().map(SupportBindingRequest.Customer::id).collect(java.util.stream.Collectors.toSet());
            return ApiResult.ok(agents.listActiveAssignments(List.of(r.targetAgentAdminId())).stream().filter(a->ids.contains(a.userId())).toList());
        });
        r.customers().forEach(c->ownership.customerQueryScope(c.id()));return result;
    }

    public ApiResult<ffdd.opsconsole.content.domain.SupportAgentAssignmentView> transferLegacySingle(String key,SupportBindingRequest r) {
        validateTransfer(key,r);
        if(r.customers().size()!=1)throw new BizException(422,"SUPPORT_BINDING_REQUEST_INVALID");
        ApiResult<ffdd.opsconsole.content.domain.SupportAgentAssignmentView> result=command("LEGACY_SINGLE",key,r,()-> {
            transferOnce(key,r);
            return ApiResult.ok(agents.listActiveAssignments(List.of(r.targetAgentAdminId())).stream()
                .filter(a->a.userId().equals(r.customers().get(0).id())).findFirst().orElseThrow());
        });
        r.customers().forEach(c->ownership.customerQueryScope(c.id()));return result;
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ApiResult<List<SupportAssignment>> transferInTransaction(String key,SupportBindingRequest r) {
        validateTransferInput(key,r);
        return transferOnce(key,r);
    }

    private void validateTransfer(String key,SupportBindingRequest r) {
        managementScope(null,null);
        validateTransferInput(key,r);
    }
    private void validateTransferInput(String key,SupportBindingRequest r) {
        if(r==null || r.targetAgentAdminId()==null || r.targetAgentAdminId()<1 || r.customers()==null || r.customers().isEmpty() || r.customers().size()>100)
            throw new BizException(422,"SUPPORT_BINDING_REQUEST_INVALID");
        validateCommand(key,r.reason());
        Set<Long> ids=new HashSet<>();
        for(var c:r.customers()) if(c==null || c.id()==null || c.id()<1 || !ids.add(c.id()) || c.expectedVersion()==null || c.expectedVersion()<1
                || (c.expectedAssignmentId()!=null && c.expectedAssignmentId()<1)) throw new BizException(422,"SUPPORT_BINDING_EXPECTATION_REQUIRED");
    }

    /** Legacy profile+binding callers use this before their first admin lock or profile CAS. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void prepareTransferLocks(SupportBindingRequest request) {
        if(request==null || request.customers()==null || request.customers().isEmpty() || request.targetAgentAdminId()==null)
            throw new BizException(422,"SUPPORT_BINDING_REQUEST_INVALID");
        transferLocks(request);
    }
    private Member transferLocks(SupportBindingRequest r) {
        return transferLocks(r, false);
    }

    private Member transferLocks(SupportBindingRequest r, boolean sponsorChange) {
        List<SupportBindingRequest.Customer> customers=r.customers().stream().sorted(Comparator.comparing(SupportBindingRequest.Customer::id)).toList();
        customers.forEach(c->ownership.lockCustomer(c.id()));
        Member target=groups.memberSnapshot(r.targetAgentAdminId());
        if(target==null && !sponsorChange) throw new BizException(422,"SUPPORT_GROUP_MEMBER_UNPROVEN");
        TreeSet<Long> groupLocks=new TreeSet<>();if(target!=null && target.groupId()!=null)groupLocks.add(target.groupId());
        TreeSet<Long> accounts=new TreeSet<>(List.of(ownership.actorId(),r.targetAgentAdminId()));
        Map<Long,Member> plannedMembers=new HashMap<>();plannedMembers.put(r.targetAgentAdminId(),target);
        for(var c:customers) {
            var assignment=mapper.current(c.id());
            if(assignment!=null) {
                accounts.add(assignment.agentAdminId());
                Member source=groups.memberSnapshot(assignment.agentAdminId());plannedMembers.put(assignment.agentAdminId(),source);
                if(source!=null && source.groupId()!=null)groupLocks.add(source.groupId());
            } else {var route=groups.routeCurrent(c.id());if(route!=null && route.groupId()!=null)groupLocks.add(route.groupId());}
        }
        lockGroups(groupLocks,accounts);
        for(var planned:plannedMembers.entrySet()) {
            if(!Objects.equals(planned.getValue(),groups.memberCurrent(planned.getKey())))
                throw new BizException(409,"SUPPORT_GROUP_SCOPE_CHANGED");
        }
        return target;
    }
    private ApiResult<List<SupportAssignment>> transferOnce(String key, SupportBindingRequest r) {
        List<SupportBindingRequest.Customer> customers=r.customers().stream().sorted(Comparator.comparing(SupportBindingRequest.Customer::id)).toList();
        Member target=transferLocks(r);
        Map<Long,SupportAssignment> previous=new HashMap<>();
        ReadScope scope=managementScope(null,null);
        if(mapper.lockAgent(r.targetAgentAdminId())==null || mapper.eligibleAgent(r.targetAgentAdminId())!=1)
            throw new BizException(422,"SUPPORT_AGENT_UNAVAILABLE");
        ownership.requireTargetMember(r.targetAgentAdminId(),target.groupId());
        for(var c:customers) {
            ownership.requireManagingCustomer(c.id());
            var old=mapper.current(c.id());
            if(scope.mode()!=ReadMode.ALL) {
                Long sourceGroup;
                if(old!=null) {Member source=groups.memberCurrent(old.agentAdminId());sourceGroup=source==null?null:source.groupId();}
                else {var route=groups.routeCurrent(c.id());sourceGroup=route==null?null:route.groupId();}
                if(sourceGroup==null || !sourceGroup.equals(target.groupId())) throw new BizException(403,"SUPPORT_GROUP_TRANSFER_FORBIDDEN");
            }
            Long version=old==null?mapper.poolVersion(c.id()):old.version();
            if(!Objects.equals(c.expectedAssignmentId(),old==null?null:old.id()) || !Objects.equals(c.expectedVersion(),version))
                throw new BizException(409,"SUPPORT_BINDING_VERSION_CONFLICT");
            previous.put(c.id(),old);
        }
        boolean hasNewAssignment = customers.stream().anyMatch(c -> {
            var old = previous.get(c.id());
            return old == null || !old.agentAdminId().equals(r.targetAgentAdminId());
        });
        if (hasNewAssignment && Integer.valueOf(1).equals(mapper.targetBusyForUpdate(r.targetAgentAdminId()))) {
            throw new BizException(422, "SUPPORT_AGENT_UNAVAILABLE");
        }
        List<SupportAssignment> result=new ArrayList<>();
        for(var c:customers) {
            var old=previous.get(c.id());
            if(old!=null && old.agentAdminId().equals(r.targetAgentAdminId())) {result.add(old);continue;}
            if(old!=null && mapper.endAssignment(old.id(),old.version())!=1) throw new BizException(409,"SUPPORT_BINDING_VERSION_CONFLICT");
            mapper.insertAssignment(r.targetAgentAdminId(),c.id(),String.valueOf(ownership.actorId()),r.reason().trim(),"MANUAL",c.id(),0,null,null,key.trim());
            mapper.leavePool(c.id());
            closeQueueRoute(c.id());
            var current=mapper.current(c.id());
            // S4 must handle this synchronous event in the same transaction (never AFTER_COMMIT).
            // Exceptions roll back assignment/history/audit together; no maintenance completion is claimed by S3.
            events.publishEvent(new SupportAssignmentChanged(c.id(),old,current));
            record("SUPPORT_ASSIGNMENT_CHANGED",String.valueOf(c.id()),key,r.reason(),Map.of("before",old==null?"UNBOUND":old,"after",current));
            result.add(current);
        }
        return ApiResult.ok(result);
    }

    public boolean trustedSponsorAssignment(SupportAssignment assignment) {
        return assignment != null && trustedSegment(null, assignment);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockSponsorChangeBindings(long agentId, List<Long> customers) {
        var requested = customers.stream().map(id -> new SupportBindingRequest.Customer(id, null, null)).toList();
        transferLocks(new SupportBindingRequest(agentId, requested, "Sponsor change"), true);
        if (mapper.lockAgent(agentId) == null || mapper.eligibleAgent(agentId) != 1) {
            throw new BizException(409, "SUPPORT_AGENT_UNAVAILABLE");
        }
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public SupportAssignment inheritForSponsorChange(long customer, long agent, SupportAssignment old,
            SupportAssignment parent, String operation, String reason) {
        if (!ffdd.opsconsole.platform.application.A2ReplayContext.isReplaying()) {
            throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
        }
        production.requireAllowed(customer);
        if (!Objects.equals(old, mapper.current(customer))
                || old != null && mapper.endAssignment(old.id(), old.version()) != 1) {
            throw new BizException(409, "SUPPORT_BINDING_VERSION_CONFLICT");
        }
        var rules = mapper.rules();
        if (rules == null) throw new IllegalStateException("SUPPORT_RULES_MISSING");
        long root = parent == null ? customer : parent.segmentRootId();
        int depth = parent == null ? 0 : Math.addExact(parent.depth(), 1);
        if (mapper.insertAssignment(agent, customer, String.valueOf(ownership.actorId()), reason.trim(),
                "INHERITED", root, depth, parent == null ? null : parent.id(), rules.version(), operation) != 1) {
            throw new BizException(409, "SUPPORT_BINDING_VERSION_CONFLICT");
        }
        mapper.leavePool(customer);
        closeQueueRoute(customer);
        var current = mapper.current(customer);
        if (current == null) throw new IllegalStateException("SUPPORT_ASSIGNMENT_NOT_RECORDED");
        events.publishEvent(new SupportAssignmentChanged(customer, old, current));
        record("SUPPORT_ASSIGNMENT_CHANGED", String.valueOf(customer), operation, reason,
                Map.of("before", old == null ? "UNBOUND" : old, "after", current, "sponsorChange", true));
        return current;
    }

    /** Caller is the registration transaction, already holding the direct inviter's nx_user lock. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void register(Long customer, Long inviter) {
        register(customer,inviter,null);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void register(Long customer, Long inviter, String advisorCode) {
        ownership.lockCustomer(customer);
        if(mapper.current(customer)!=null || mapper.poolVersion(customer)!=null) throw new BizException(409,"SUPPORT_REGISTRATION_ALREADY_BOUND");
        if(advisorCode!=null) {
            var advisor=mapper.advisorByCode(advisorCode);
            if(advisor==null || mapper.lockAgent(advisor.adminId())==null
                    || !advisor.adminId().equals(mapper.currentCodeOwner(advisorCode)) || mapper.eligibleAgent(advisor.adminId())!=1)
                throw new BizException(422,"USER_REGISTRATION_SPONSOR_NOT_FOUND");
            mapper.insertAssignment(advisor.adminId(),customer,"registration","Registered with advisor invite code",
                    "ADVISOR_CODE",customer,0,null,null,"registration:"+customer);
            return;
        }
        if(inviter!=null) ownership.lockCustomer(inviter);
        SupportRules rules=mapper.rules();
        String reason;
        SupportAssignment parent=inviter==null?null:mapper.current(inviter);
        if(!trustedInvitation(customer,inviter) || parent!=null && !trustedSegment(customer,parent)) reason="MIGRATION_REVIEW";
        else if(rules==null || "UNCONFIGURED".equals(rules.inheritanceMode())) reason="RULE_UNCONFIGURED";
        else if(inviter==null) reason="NO_INVITER";
        else if(parent==null) reason="INVITER_UNBOUND";
        else if("LIMITED".equals(rules.inheritanceMode()) && parent.depth()+1>rules.maxInheritanceDepth()) reason="DEPTH_LIMIT";
        else if(mapper.eligibleAgentSnapshot(parent.agentAdminId())!=1) reason="AGENT_UNAVAILABLE";
        else {
            if(mapper.lockAgent(parent.agentAdminId())==null || mapper.eligibleAgent(parent.agentAdminId())!=1) {
                mapper.enterPool(customer,"AGENT_UNAVAILABLE");
                if("AUTO_RANDOM".equals(rules.unboundAssignmentMode()) && production.productionSupportAutomationAllowed() && mapper.canonicalCustomer(customer)==1) {
                    mapper.eligiblePool(customer,rules.version(),"registration:"+customer);
                    mapper.attemptPool(customer,"WAITING_CANDIDATE","CANDIDATE_CHANGED");
                }
                return;
            }
            mapper.insertAssignment(parent.agentAdminId(),customer,"registration","Registration invitation inheritance","INHERITED",parent.segmentRootId(),parent.depth()+1,parent.id(),rules.version(),"registration:"+customer);
            return;
        }
        if ("DEPTH_LIMIT".equals(reason)) mapper.enterDepthLimitedPool(customer,parent.agentAdminId());
        else mapper.enterPool(customer,reason);
        if(!"MIGRATION_REVIEW".equals(reason) && rules!=null && "AUTO_RANDOM".equals(rules.unboundAssignmentMode())
                && production.productionSupportAutomationAllowed() && mapper.canonicalCustomer(customer)==1) {
            // Assignment waits for the customer's first inquiry (SupportBindingRetry), so silent sign-ups don't load advisors.
            mapper.eligiblePool(customer,rules.version(),"registration:"+customer);
        }
    }

    /** Read immutable ancestry without acquiring ancestor customer locks in reverse order. */
    private boolean trustedInvitation(Long customer,Long inviter) {
        Set<Long> visited=new HashSet<>();visited.add(customer);
        for(Long current=inviter;current!=null;) {
            if(!visited.add(current)) return false;
            var row=mapper.invitationSnapshot(current);
            if(row==null) return false;
            current=row.get("sponsorUserId") instanceof Number value?value.longValue():null;
        }
        return true;
    }

    private boolean trustedSegment(Long customer,SupportAssignment parent) {
        Long root=parent.segmentRootId();
        if(root==null || root.equals(customer) || mapper.invitationSnapshot(root)==null) return false;
        Set<Long> visited=new HashSet<>();
        for(SupportAssignment row=parent;row!=null;) {
            if(row.id()==null || !visited.add(row.id()) || row.depth()==null || row.depth()<0
                    || row.depth()==Integer.MAX_VALUE || !Objects.equals(root,row.segmentRootId())
                    || row.source()==null || !Set.of("MANUAL","RANDOM","INHERITED","MIGRATED","ADVISOR_CODE").contains(row.source())) return false;
            if(row.depth()==0) return root.equals(row.customerId()) && row.parentAssignmentId()==null;
            if(row.parentAssignmentId()==null) return false;
            var ancestor=mapper.inheritanceSnapshot(row.parentAssignmentId());
            if(ancestor==null || ancestor.depth()==null || ancestor.depth()!=row.depth()-1
                    || !Objects.equals(row.agentAdminId(),ancestor.agentAdminId())) return false;
            row=ancestor;
        }
        return false;
    }

    /** The caller holds customer then rules locks. Supervisor-confirmed batches pick at random; automatic assignment picks the least-loaded candidate. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public SupportAssignment randomUnbound(Long customer,SupportRules rules,String operation,String actor,String reason,Long supervisor) {
        return randomUnbound(customer,rules,operation,actor,reason,supervisor,null);
    }
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public SupportAssignment randomUnbound(Long customer,SupportRules rules,String operation,String actor,String reason,Long supervisor,FrozenCustomer frozen) {
        production.requireAllowed(customer);
        ownership.lockCustomer(customer);
        if(mapper.current(customer)!=null) throw new BizException(409,"SUPPORT_BINDING_VERSION_CONFLICT");
        prepareRandomLocks(List.of(new Customer(customer,mapper.poolVersion(customer))),supervisor);
        Route route=groups.routeCurrent(customer);
        if(route==null || route.groupId()==null) {mapper.attemptPool(customer,"WAITING_ROUTE","GROUP_ROUTE_REQUIRED");return null;}
        Group group=groups.group(route.groupId());Owner owner=groups.ownerCurrent(route.groupId());
        if(group==null || !"ENABLED".equals(group.status()) || owner==null
                || groups.qualificationCurrent(owner.supervisorAdminId(),"SUPERVISOR")==null) {
            mapper.attemptPool(customer,"WAITING_ROUTE","GROUP_SCOPE_CHANGED");return null;
        }
        if(supervisor!=null)ownership.requireManagingCustomer(customer);
        List<Candidate> facts=randomCandidates(customer,group.id(),supervisor==null && frozen==null);
        if(frozen!=null) {
            ReadScope scope=managementScope(null,null);
            FrozenCustomer current=freezeRandomScope(frozen.customer(),scope);
            if(!frozen.equals(current)) throw new BizException(409,"SUPPORT_RANDOM_SCOPE_CHANGED");
        }
        List<Long> candidates=facts.stream().map(Candidate::agentId).toList();
        Long candidate=candidates.isEmpty()?null:supervisor==null && frozen==null?leastLoaded(candidates)
                :candidates.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(candidates.size()));
        if(!candidates.isEmpty()) {
            if(mapper.eligibleAgent(candidate)!=1) {
                mapper.attemptPool(customer,"WAITING_CANDIDATE","CANDIDATE_CHANGED");return null;
            }
            mapper.insertAssignment(candidate,customer,actor,reason,"RANDOM",customer,0,null,rules.version(),operation);
            mapper.attemptPool(customer,"ASSIGNED","ASSIGNED");
            var attempt=mapper.poolAttempt(customer);
            audit.recordRequired(AuditLogWriteRequest.builder().action("SUPPORT_RANDOM_ASSIGNMENT_COMMITTED")
                .resourceType("SUPPORT_ASSIGNMENT").resourceId(String.valueOf(customer)).bizNo(String.valueOf(customer))
                .actorType(supervisor==null?"SYSTEM":"ADMIN").actorUsername(actor).result("SUCCESS").riskLevel("HIGH")
                .detail(Map.of("customerId",customer,"pool",attempt,"operationId",operation,"agentAdminId",candidate)).build());
            mapper.leavePool(customer);
            closeQueueRoute(customer);
            var current=mapper.current(customer);
            events.publishEvent(new SupportAssignmentChanged(customer,null,current));
            return current;
        }
        mapper.attemptPool(customer,"WAITING_CANDIDATE","NO_CANDIDATE");
        return null;
    }

    /**
     * Automatic mode assigns at the customer's first inquiry. Supervisor mode leaves it to a supervisor and
     * only falls back to automatic assignment after the inquiry has waited the policy's fallback minutes.
     * Customers that were never routed go to the policy's default group first (M-18).
     */
    @Transactional
    public void retryAutomatic(Long customer) {
        production.requireAllowed(customer);
        ownership.lockCustomer(customer);
        if(mapper.current(customer)!=null || mapper.poolVersion(customer)==null || "MIGRATION_REVIEW".equals(mapper.poolReason(customer))) return;
        Long waited=mapper.inquiryWaitMinutes(customer);
        if(waited==null) return;
        SupportRules rules=mapper.rules();
        var policy=Objects.requireNonNullElse(unboundPolicy.current(),new SupportUnboundPolicyService.Policy(5,15,null));
        if(rules!=null && "AUTO_RANDOM".equals(rules.unboundAssignmentMode())) {
            if(!Boolean.TRUE.equals(mapper.autoEligible(customer))) mapper.eligiblePool(customer,rules.version(),"inquiry:"+customer);
            routeToDefaultGroup(customer,policy.defaultGroupId());
            randomUnbound(customer,rules,"auto:"+customer,"automatic","客户首次咨询，按负载自动分配",null);
            return;
        }
        if(rules==null || waited<policy.fallbackMinutes()) return;
        routeToDefaultGroup(customer,policy.defaultGroupId());
        randomUnbound(customer,rules,"fallback:"+customer,"automatic","待分配已等待 "+waited+" 分钟，按负载自动兜底分配",null);
    }

    /** Runs after the customer's message commits, in its own transaction; failures are retried by SupportBindingRetry. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void assignOnInquiry(Long customer) {
        retryAutomatic(customer);
    }

    /** Only a customer with no route history at all is routed; an explicit supervisor decision is never overridden. */
    private void routeToDefaultGroup(Long customer,Long group) {
        if(group==null || groups.routeCurrent(customer)!=null || groups.routeHistoryCount(customer)!=0 || groups.openRouteCount(customer)!=0) return;
        Group locked=groups.lockGroup(group);
        if(locked==null || !"ENABLED".equals(locked.status()) || groups.ownerCurrent(group)==null) return;
        var at=groups.now();
        if(groups.insertRoute(customer,group,at,1L,null,"未分组新客户进入默认接收组","default-group:"+customer)!=1
                || groups.touch(group,locked.version(),at)!=1) throw new BizException(409,"SUPPORT_GROUP_ROUTE_CONFLICT");
    }

    private Long leastLoaded(List<Long> candidates) {
        // Same load as SupportBindingMapper.agentLoad, read for every candidate in two grouped queries.
        Map<Long,Long> load=new HashMap<>();
        for(var row:mapper.boundCounts(candidates)) load.merge(((Number)row.get("agentId")).longValue(),((Number)row.get("n")).longValue(),Long::sum);
        for(var row:mapper.pendingCounts(candidates)) load.merge(((Number)row.get("agentId")).longValue(),2*((Number)row.get("n")).longValue(),Long::sum);
        long best=Long.MAX_VALUE;List<Long> ties=new ArrayList<>();
        for(Long id:candidates) {
            long current=load.getOrDefault(id,0L);
            if(current<best) {best=current;ties.clear();}
            if(current==best) ties.add(id);
        }
        return ties.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(ties.size()));
    }

    public record SupportAssignmentChanged(Long customerId, SupportAssignment previous, SupportAssignment current) {}

    @Transactional
    public ReadScope managementScope(Long group,Long agent) {
        ReadScope scope=ownership.defaultQueryScope(group,agent);
        if(scope.mode()==ReadMode.PERSONAL) throw new BizException(403,"SUPPORT_MANAGEMENT_FORBIDDEN");
        return scope;
    }

    /** Customer/rules -> all relevant accounts by ID -> all groups by ID; snapshots only plan these locks. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void prepareRandomLocks(Collection<Customer> customers,Long actor) {
        customers.stream().map(Customer::id).distinct().sorted().forEach(ownership::lockCustomer);
        mapper.rules();
        TreeSet<Long> groupIds=new TreeSet<>();TreeSet<Long> accounts=new TreeSet<>();if(actor!=null)accounts.add(actor);
        for(Customer customer:customers) {var route=groups.routeSnapshot(customer.id());if(route!=null && route.groupId()!=null)groupIds.add(route.groupId());}
        for(Long group:groupIds)accounts.addAll(groups.candidateIdsSnapshot(group));
        lockGroups(groupIds,accounts);
    }

    private void lockGroups(SortedSet<Long> ids,SortedSet<Long> accounts) {
        Map<Long,Group> seen=new HashMap<>();
        for(Long id:ids) {Group g=groups.group(id);if(g==null)throw new BizException(409,"SUPPORT_GROUP_SCOPE_CHANGED");seen.put(id,g);accounts.add(g.supervisorAdminId());}
        for(Long account:accounts) {if(groups.lockAccount(account)==null)throw new BizException(409,"SUPPORT_GROUP_SCOPE_CHANGED");}
        for(Long id:ids) {
            Group current=groups.lockGroup(id),previous=seen.get(id);
            if(current==null || !Objects.equals(current.version(),previous.version())
                    || !Objects.equals(current.supervisorAdminId(),previous.supervisorAdminId()))
                throw new BizException(409,"SUPPORT_GROUP_SCOPE_CHANGED");
        }
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public FrozenCustomer freezeRandomScope(Customer customer,ReadScope scope) {
        ownership.requireManagingCustomer(customer.id());
        Route route=groups.routeCurrent(customer.id());
        if(route==null || route.groupId()==null)throw new BizException(409,"SUPPORT_GROUP_ROUTE_REQUIRED");
        Group group=groups.readableGroup(scope,route.groupId());Owner owner=groups.ownerCurrent(route.groupId());
        if(group==null || !"ENABLED".equals(group.status()) || owner==null
                || groups.qualificationCurrent(group.supervisorAdminId(),"SUPERVISOR")==null)
            throw new BizException(409,"SUPPORT_GROUP_SCOPE_CHANGED");
        Qualification actor=scope.mode()==ReadMode.MANAGED?groups.qualificationCurrent(scope.actorId(),"SUPERVISOR"):null;
        if(scope.mode()==ReadMode.MANAGED && actor==null)throw new BizException(403,"SUPPORT_MANAGEMENT_FORBIDDEN");
        return new FrozenCustomer(customer,route.id(),route.version(),group.id(),group.version(),owner.supervisorAdminId(),
                owner.id(),owner.version(),actor==null?null:actor.id(),actor==null?null:actor.version(),randomCandidates(customer.id(),group.id()));
    }

    /** The exclusion belongs to the original depth-limit decision, not the inviter's later binding. */
    private List<Candidate> randomCandidates(Long customer,Long group) {
        return randomCandidates(customer,group,false);
    }

    /**
     * Supervisor preview/confirm keeps the original candidate set so a frozen ticket is compared with
     * the same facts. Automatic first-inquiry and fallback assignment skip paused agents
     * and enforce numeric caps. Agents with a null cap have unlimited capacity.
     */
    private List<Candidate> randomCandidates(Long customer,Long group,boolean automatic) {
        Map<String,Object> pool=mapper.poolAttempt(customer);
        List<Candidate> facts=automatic?groups.automaticCandidates(group):groups.candidates(group);
        if(pool!=null && "DEPTH_LIMIT".equals(pool.get("reason"))) {
            Object original=pool.get("excludedAgentAdminId");
            // Legacy rows carry no proven exclusion identity. Keep them pending rather than guess.
            if(!(original instanceof Number id) || id.longValue()<1) return List.of();
            return facts.stream().filter(candidate->!Objects.equals(candidate.agentId(),id.longValue())).toList();
        }
        return facts;
    }

    private void closeQueueRoute(Long customer) {
        Route route=groups.routeCurrent(customer);
        if(route==null && groups.openRouteCount(customer)!=0)throw new BizException(409,"SUPPORT_GROUP_ROUTE_CONFLICT");
        if(route!=null && groups.closeRoute(route.id(),route.version(),groups.now())!=1)
            throw new BizException(409,"SUPPORT_GROUP_ROUTE_CONFLICT");
    }

    private void record(String action,String id,String key,String reason,Map<String,Object> detail) {
        Map<String,Object> values=new LinkedHashMap<>(detail);values.put("reason",reason.trim());values.put("commandKey",key.trim());
        audit.recordRequired(AuditLogWriteRequest.builder().action(action).resourceType("SUPPORT_ASSIGNMENT").resourceId(id).bizNo(id)
                .actorType("ADMIN").actorUsername(String.valueOf(ownership.actorId())).result("SUCCESS").riskLevel("HIGH").detail(values).build());
    }
    @SuppressWarnings({"rawtypes","unchecked"})
    private <T> ApiResult<T> command(String op,String key,Object request,java.util.function.Supplier<ApiResult<T>> action) {
        return (ApiResult<T>)idempotency.executeRetained("SUPPORT_"+op+":"+ownership.actorId(),key,hash(request),ApiResult.class,(java.util.function.Supplier)action);
    }
    private static String hash(Object r) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((r instanceof SupportRulesRequest request?request.commandFingerprint():String.valueOf(r)).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public static void validateCommand(String key,String reason) {
        validateCommandKey(key);
        if(reason==null || reason.trim().length()<8 || reason.trim().length()>200) throw new BizException(422,"REASON_LENGTH_INVALID");
    }
    static void validateCommandKey(String key) {
        if(key==null || key.trim().length()<8 || key.trim().length()>128) throw new BizException(422,"IDEMPOTENCY_KEY_INVALID");
    }
    private static boolean invalidDays(Integer d) {return d!=null && d<=0;}
    private static String blank(String s) {return s==null || s.isBlank()?null:s.trim();}
}
