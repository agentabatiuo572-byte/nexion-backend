package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportAssignment;
import ffdd.opsconsole.content.domain.SupportGroupFacts.*;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.content.mapper.SupportGroupMapper;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.annotation.Transactional;

/** Shared object authorization for HTTP, replay, sockets, streams and private attachments. */
@ApplicationService
@RequiredArgsConstructor
public class SupportOwnershipService {
    private final SupportBindingMapper mapper;
    private final SupportGroupMapper groups;

    @org.springframework.beans.factory.annotation.Value("${nexion.robot.enabled:false}")
    private boolean robotEnabled;

    /** Only the customer read endpoints that support both account types may use this selector.
     * The caller keeps the assignment locked until the data has been read. */
    public boolean authorizeRobotIfPresent(long customer) {
        return readableRobotAgent(customer) != null;
    }

    Long readableRobotAgent(long customer) {
        if (!robotEnabled) return null;
        var assignment = mapper.robotAssignment(customer);
        if (assignment == null) return null;
        if (assignment.enabled()) {
            Long actor = actorId();
            for (ReadMode mode : List.of(ReadMode.PERSONAL, ReadMode.MANAGED, ReadMode.ALL)) {
                if (groups.readableAgent(new ReadScope(actor, mode, null, null), assignment.agentId()) == 1) return assignment.agentId();
            }
        }
        throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
    }

    /** Support customer reads narrow this domain only; other domains retain their existing RBAC. */
    @Transactional(readOnly = true)
    public boolean currentSupportReader() {
        return TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? currentSupportReaderSnapshot() : supportReader(actorId());
    }

    @Transactional
    public boolean supportReader(Long actor) {
        return supportReaderRoles(mapper.roles(actor));
    }

    @Transactional(readOnly = true)
    public boolean currentSupportReaderSnapshot() {
        return supportReaderRoles(mapper.rolesSnapshot(actorId()));
    }

    @Transactional(readOnly = true)
    public boolean supportScopedSession(Long actor) {
        return hasSupportWithoutSuperRole(mapper.rolesSnapshot(actor));
    }

    @Transactional(readOnly = true)
    public ReadScope currentCustomerOrderScope() {
        Long actor = actorId();
        if (!currentSupportReader()) return null;
        ReadMode mode = qualification(actor, "SUPERVISOR") == null
                ? ReadMode.PERSONAL : ReadMode.MANAGED;
        return new ReadScope(actor, mode, null, null);
    }

    @Transactional
    public boolean canReadCustomerOrder(ReadScope scope, Long customerId) {
        return scope == null || (validScopeId(customerId) && mapper.readableCustomerOrder(scope, customerId) == 1);
    }

    @Transactional
    public Long customerOrderAdvisorFilter(ReadScope scope, String value) {
        if (value == null || value.isBlank()) return null;
        if ("NONE".equals(value)) {
            if (scope != null) throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
            return 0L;
        }
        Long advisorId;
        try {
            advisorId = Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
        if (!validScopeId(advisorId)) throw new BizException(422, "VALIDATION_FAILED");
        if (scope != null && !scope.actorId().equals(advisorId)
                && (scope.mode() != ReadMode.MANAGED || groups.readableAgent(scope, advisorId) != 1)) {
            throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
        }
        return advisorId;
    }

    public record CustomerOrderAdvisorOptions(List<SupportBindingMapper.OrderAdvisorOption> items,
                                              boolean allowUnbound) {}

    @Transactional
    public CustomerOrderAdvisorOptions customerOrderAdvisors() {
        ReadScope scope = currentCustomerOrderScope();
        return new CustomerOrderAdvisorOptions(mapper.customerOrderAdvisors(scope), scope == null);
    }

    private static boolean supportReaderRoles(List<String> roles) {
        if(roles.isEmpty()) throw new BizException(403,"SUPPORT_ACCOUNT_UNAVAILABLE");
        return hasSupportWithoutSuperRole(roles);
    }

    private static boolean hasSupportWithoutSuperRole(List<String> roles) {
        return roles.stream().anyMatch("SUPPORT"::equalsIgnoreCase)
                && roles.stream().noneMatch(SupportOwnershipService::superRole);
    }

    /** Collection mode never grants access by itself; each SQL statement rechecks current facts. */
    @Transactional(readOnly = true)
    public ReadScope queryScope(ReadMode mode, Long groupId, Long agentId) {
        Long actor=actorId();
        ReadScope scope;
        try { scope=new ReadScope(actor,mode,groupId,agentId); }
        catch (IllegalArgumentException ex) { throw new BizException(422,"SUPPORT_READ_SCOPE_INVALID"); }
        if(!allowsMode(actor,mode)) throw new BizException(403,"SUPPORT_SCOPE_FORBIDDEN");
        boolean snapshot = TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        if(groupId!=null && (snapshot ? groups.readableGroupSnapshot(scope,groupId) : groups.readableGroup(scope,groupId))==null)
            throw new BizException(404,"SUPPORT_GROUP_NOT_FOUND");
        if(agentId!=null && (snapshot ? groups.readableAgentSnapshot(scope,agentId) : groups.readableAgent(scope,agentId))!=1)
            throw new BizException(404,"SUPPORT_AGENT_NOT_FOUND");
        // No owned groups is a valid empty MANAGED set, never a fallback to ALL or PERSONAL.
        return scope;
    }

    @Transactional(readOnly = true)
    public List<ReadMode> availableReadModes() {
        return availableReadModes(actorId());
    }

    @Transactional(readOnly = true)
    public List<ReadMode> availableReadModes(Long actor) {
        if(!validScopeId(actor)) throw new BizException(422,"SUPPORT_ACCOUNT_INVALID");
        List<String> roles=readRoles(actor);
        if(roles.stream().noneMatch(role->"SUPPORT".equalsIgnoreCase(role) || superRole(role))) return List.of();
        return List.of(ReadMode.ALL,ReadMode.MANAGED,ReadMode.PERSONAL).stream()
                .filter(mode -> mode == ReadMode.ALL
                        ? roles.stream().anyMatch(SupportOwnershipService::superRole) : allowsMode(actor,mode)).toList();
    }

    // Joined write transactions retain the locking checks used before a mutation.
    private List<String> readRoles(Long actor) {
        return TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? mapper.rolesSnapshot(actor) : mapper.roles(actor);
    }

    private Qualification qualification(Long actor, String kind) {
        return TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? groups.qualificationSnapshot(actor, kind) : groups.qualificationCurrent(actor, kind);
    }

    private boolean allowsMode(Long actor,ReadMode mode) {
        return switch(mode) {
            case PERSONAL -> qualification(actor,"SERVICE") != null &&
                    (TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                            ? mapper.eligibleAgentSnapshot(actor) : mapper.eligibleAgent(actor)) == 1;
            case MANAGED -> qualification(actor,"SUPERVISOR") != null;
            case ALL -> readRoles(actor).stream().anyMatch(SupportOwnershipService::superRole);
        };
    }

    @Transactional
    public ReadScope analyticsScope(boolean personal, Long groupId, Long agentId) {
        return personal ? queryScope(ReadMode.PERSONAL, groupId, agentId) : defaultQueryScope(groupId, agentId);
    }

    @Transactional(readOnly = true)
    public ReadScope defaultQueryScope(Long groupId, Long agentId) {
        return queryScope(defaultReadMode(actorId()),groupId,agentId);
    }

    @Transactional
    public ReadScope defaultQueryScopeForActor(Long actor) {
        ReadMode mode = defaultReadMode(actor);
        if (!allowsMode(actor, mode)) throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
        return new ReadScope(actor, mode, null, null);
    }

    private ReadMode defaultReadMode(Long actor) {
        return readRoles(actor).stream().anyMatch(SupportOwnershipService::superRole) ? ReadMode.ALL
                : qualification(actor,"SUPERVISOR") != null ? ReadMode.MANAGED : ReadMode.PERSONAL;
    }

    @Transactional
    public boolean canReadInScope(ReadScope scope, Long customer) {
        return validScopeId(customer) && mapper.readableCustomer(scope, customer) == 1;
    }

    /** Mutating callers invoke this after their ordered customer/admin/group locks. */
    @Transactional
    public void requireManagingCustomer(Long customer) {
        Long actor=actorId();
        ReadMode mode=mapper.roles(actor).stream().anyMatch(SupportOwnershipService::superRole)?ReadMode.ALL:ReadMode.MANAGED;
        ReadScope scope=queryScope(mode,null,null);
        if(!validScopeId(customer) || mapper.readableCustomer(scope,customer)!=1)
            throw new BizException(404,"SUPPORT_CUSTOMER_NOT_FOUND");
    }

    /** Allocation target, not a directory read; null means a proven ungrouped member only for ALL. */
    @Transactional
    public void requireTargetMember(Long agent, Long group) {
        if(!validScopeId(agent) || (group!=null && !validScopeId(group)))
            throw new BizException(422,"SUPPORT_AGENT_UNAVAILABLE");
        Long actor=actorId();
        ReadMode mode=mapper.roles(actor).stream().anyMatch(SupportOwnershipService::superRole)?ReadMode.ALL:ReadMode.MANAGED;
        ReadScope scope=queryScope(mode,group,agent);
        Member member=groups.memberCurrent(agent);
        if(member==null || !java.util.Objects.equals(group,member.groupId())
                || groups.qualificationCurrent(agent,"SERVICE")==null || mapper.eligibleAgent(agent)!=1)
            throw new BizException(422,"SUPPORT_AGENT_UNAVAILABLE");
        if(group==null) {
            if(mode!=ReadMode.ALL) throw new BizException(403,"SUPPORT_GROUP_FORBIDDEN");
            return;
        }
        Group target=groups.readableGroup(scope,group);
        if(target==null || !"ENABLED".equals(target.status())
                || groups.readableGroup(new ReadScope(target.supervisorAdminId(),ReadMode.MANAGED,group,null),group)==null)
            throw new BizException(422,"SUPPORT_GROUP_TARGET_UNAVAILABLE");
    }

    @Transactional
    public boolean canReadAgent(Long actor, Long agent) {
        if(!validScopeId(actor) || !validScopeId(agent)) return false;
        if(actor.equals(agent) && (groups.qualificationCurrent(actor,"SERVICE")!=null
                || groups.qualificationCurrent(actor,"SUPERVISOR")!=null)) return true;
        return groups.readableAgent(new ReadScope(actor,ReadMode.ALL,null,null),agent)==1
                || groups.readableAgent(new ReadScope(actor,ReadMode.MANAGED,null,null),agent)==1;
    }

    /** One actually permitted object mode; it does not change a collection's chosen mode. */
    @Transactional
    public ReadScope customerQueryScope(Long customer) {
        ReadScope scope=currentCustomerScope(actorId(),customer);
        if(scope==null) throw new BizException(404,"SUPPORT_CUSTOMER_NOT_FOUND");
        return scope;
    }

    /**
     * Batch form of the same per-customer scope. Returns only ids readable under
     * one of the actor's existing modes; callers must not use it as a new grant.
     */
    @Transactional
    public Set<Long> readableCustomerIds(Collection<Long> customerIds) {
        if (customerIds == null || customerIds.isEmpty()) return Set.of();
        return customerReadAccess(customerIds).readable();
    }

    /** Personal assignments are a subset of readable customers, excluding managed or global access alone. */
    public record CustomerReadAccess(Set<Long> readable, List<Long> personal, boolean hasPersonalMode) {}

    @Transactional
    public CustomerReadAccess customerReadAccess(Collection<Long> customerIds) {
        List<Long> ids = customerIds == null ? List.of() : customerIds.stream()
                .filter(SupportOwnershipService::validScopeId)
                .distinct()
                .toList();
        // The account's mode determines column visibility even on an empty page.
        var modes = availableReadModes();
        boolean hasPersonalMode = modes.contains(ReadMode.PERSONAL);
        if (ids.isEmpty()) return new CustomerReadAccess(Set.of(), List.of(), hasPersonalMode);
        Set<Long> readable = new HashSet<>();
        List<Long> personal = List.of();
        for (ReadMode mode : modes) {
            var matches = mapper.readableCustomers(queryScope(mode, null, null), ids);
            readable.addAll(matches);
            if (mode == ReadMode.PERSONAL) personal = matches;
        }
        return new CustomerReadAccess(readable, personal, hasPersonalMode);
    }

    @Transactional
    public Map<Long, Map<String, Object>> profileAdvisors(Collection<Long> customerIds) {
        if (customerIds.isEmpty()) return Map.of();
        Long actor = actorId();
        boolean superAdmin = mapper.roles(actor).stream().anyMatch(SupportOwnershipService::superRole);
        if (!superAdmin && groups.qualificationCurrent(actor, "SUPERVISOR") == null) return Map.of();

        ReadScope scope = new ReadScope(actor, superAdmin ? ReadMode.ALL : ReadMode.MANAGED, null, null);
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        for (var row : mapper.profileAdvisors(scope, customerIds)) {
            Long id = ((Number) row.get("customerId")).longValue();
            Object advisor = row.get("agentAdminId");
            if (advisor == null) {
                result.put(id, Map.of("state", "UNBOUND"));
            } else {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("state", "BOUND");
                view.put("agentAdminId", advisor);
                view.put("agentName", row.get("agentName"));
                view.put("agentAccount", row.get("agentAccount"));
                view.put("agentAlias", row.get("agentAlias"));
                view.put("source", row.get("source"));
                result.put(id, view);
            }
        }
        return result;
    }

    @Transactional
    public Set<Long> sponsorAssignmentAuditCustomers(Long actor, Collection<Long> customerIds) {
        if (actor == null || customerIds.isEmpty() || groups.qualificationCurrent(actor, "SUPERVISOR") == null) {
            return Set.of();
        }
        return Set.copyOf(mapper.readableCustomers(new ReadScope(actor, ReadMode.MANAGED, null, null), customerIds));
    }

    /** Recheck frozen IDs only within the scope that authorized their disclosure. */
    @Transactional(readOnly = true)
    public boolean canReadCustomers(List<ReadScope> scopes, Collection<Long> ids) {
        if (ids.isEmpty()) return true;
        Set<Long> remaining = new HashSet<>(ids);
        for (ReadScope scope : scopes) {
            remaining.removeAll(mapper.readableCustomers(scope, remaining));
            if (remaining.isEmpty()) return true;
        }
        return false;
    }

    private boolean canReadCurrent(Long actor, Long customer) {
        return currentCustomerScope(actor,customer)!=null;
    }

    private ReadScope currentCustomerScope(Long actor,Long customer) {
        if(!validScopeId(actor) || !validScopeId(customer)) return null;
        for(ReadMode mode:List.of(ReadMode.ALL,ReadMode.MANAGED,ReadMode.PERSONAL)) {
            ReadScope scope=new ReadScope(actor,mode,null,null);
            if(mapper.readableCustomer(scope,customer)==1) return scope;
        }
        return null;
    }

    private static boolean validScopeId(Long id) { return id!=null && id>0 && id<=9007199254740991L; }

    public static boolean hasAuthority(String permission) {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        return auth!=null && auth.isAuthenticated() && auth.getAuthorities().stream().anyMatch(a->permission.equals(a.getAuthority()));
    }

    public Long actorId() { return actorId(SecurityContextHolder.getContext().getAuthentication()); }

    public Long actorId(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) throw new BizException(401, "LOGIN_REQUIRED");
        try { return Long.valueOf(auth.getName()); }
        catch (NumberFormatException ex) { throw new BizException(401, "LOGIN_REQUIRED"); }
    }

    @Transactional
    public boolean supervisor(Long actor) {
        if(!validScopeId(actor))return false;
        List<String> roles = mapper.roles(actor);
        return roles.stream().anyMatch(SupportOwnershipService::superRole)
                || groups.qualificationCurrent(actor,"SUPERVISOR")!=null;
    }

    @Transactional
    public void requireSupervisor() {
        if (!supervisor(actorId())) throw new BizException(403, "SUPPORT_MANAGEMENT_FORBIDDEN");
    }
    /** Preflight only; mutating callers recheck after their ordered customer/rules/admin locks. */
    public void requireSupervisorSnapshot() {
        Long actor=actorId();List<String> roles=mapper.rolesSnapshot(actor);
        if(roles.stream().noneMatch(SupportOwnershipService::superRole)
                && groups.qualificationSnapshot(actor,"SUPERVISOR")==null)
            throw new BizException(403,"SUPPORT_MANAGEMENT_FORBIDDEN");
    }
    public void requireSuperAdminSnapshot() {
        if(mapper.rolesSnapshot(actorId()).stream().noneMatch(SupportOwnershipService::superRole))
            throw new BizException(403,"SUPPORT_RULES_FORBIDDEN");
    }
    private static boolean superRole(String role) {return "SUPER".equalsIgnoreCase(role) || "SUPERADMIN".equalsIgnoreCase(role) || "SUPER_ADMIN".equalsIgnoreCase(role);}

    @Transactional
    public boolean currentSuperAdmin() {
        return mapper.roles(actorId()).stream().anyMatch(SupportOwnershipService::superRole);
    }

    @Transactional
    public void requireSuperAdmin() {
        if (!currentSuperAdmin())
            throw new BizException(403, "SUPPORT_RULES_FORBIDDEN");
    }

    public void requireUnboundPolicyWriter() {
        requireSuperAdmin();
        if (!hasAuthority("service_m1_write") || mapper.rulesWriteGrant(actorId()).isEmpty())
            throw new BizException(403, "SUPPORT_RULES_FORBIDDEN");
    }

    @Transactional
    public boolean canRead(Long actor, Long customer) {
        return canReadCurrent(actor,customer);
    }

    @Transactional
    public void requireRead(Long customer) {
        if (!canRead(actorId(), customer)) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
    }

    public void requireCanonicalCustomer(Long customer) {
        if (mapper.canonicalCustomer(customer) != 1) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
    }

    public void requireEligibleAgent() {
        if (mapper.eligibleAgent(actorId()) != 1) throw new BizException(403,"SUPPORT_AGENT_UNAVAILABLE");
    }

    public void lockAgent(Long actor) {
        if (mapper.lockAgent(actor)==null) throw new BizException(422,"SUPPORT_AGENT_UNAVAILABLE");
    }

    public void lockWriters(java.util.stream.Stream<Long> customers) {
        var ids=customers.distinct().sorted().toList();
        ids.forEach(this::lockCustomer);
        ids.forEach(id->requireWriter(id,true));
    }

    public void requireHandled(String conversationNo) {
        if (mapper.pendingReplies(conversationNo) > 0) throw new BizException(409,"SUPPORT_REPLY_REQUIRED");
    }

    public Long conversationCustomer(String no) {
        Long id = mapper.conversationCustomer(no);
        if (id == null) throw new BizException(404, "CONVERSATION_NOT_FOUND");
        return id;
    }

    @Transactional
    public void readConversation(String no) { requireRead(conversationCustomer(no)); }
    @Transactional
    public boolean canReadConversation(Long actor, String no) { return canRead(actor, mapper.conversationCustomer(no)); }

    /** Customer lock must precede conversation/message/cycle locks; S4 uses this same entry point. */
    public void lockCustomer(Long customer) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SUPPORT_CUSTOMER_TRANSACTION_REQUIRED");
        if (customer == null || mapper.lockCustomer(customer) == null) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
    }

    /** Authorize the immutable customer key before taking any conversation/header locks. */
    public void lockCustomerConversation(Long customer,String no) {
        if(customer==null || !customer.equals(conversationCustomer(no))) throw new BizException(404,"CONVERSATION_NOT_FOUND");
        lockCustomer(customer);
    }

    public SupportAssignment requireWriter(Long customer, boolean lock) {
        if (lock) lockCustomer(customer);
        Long actor = actorId();
        if (lock && mapper.lockAgent(actor) == null) throw new BizException(403,"SUPPORT_AGENT_UNAVAILABLE");
        SupportAssignment assignment = mapper.current(customer);
        if (assignment == null || !actor.equals(assignment.agentAdminId()) || mapper.eligibleAgent(actor) != 1)
            throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
        return assignment;
    }

    /** Only human message/receipt paths allow a manager to speak in their own identity. */
    public SupportAssignment requireMessageWriter(Long customer) {
        lockCustomer(customer);
        requireCanonicalCustomer(customer);
        Long actor=actorId();
        lockAgent(actor);
        if (!hasAuthority("service_m3_write") || mapper.writerGrant(actor).isEmpty())
            throw new BizException(403,"SUPPORT_WRITE_FORBIDDEN");
        SupportAssignment assignment=mapper.current(customer);
        if (messageRole(actor,assignment)==null) throw new BizException(404,"SUPPORT_CUSTOMER_NOT_FOUND");
        return assignment;
    }

    public String messageRole(Long actor,SupportAssignment assignment) {
        if (assignment==null) return null;
        if (actor.equals(assignment.agentAdminId()))
            return mapper.eligibleAgent(actor)==1 ? "ADVISOR" : null;
        ReadScope scope=currentCustomerScope(actor,assignment.customerId());
        return scope==null ? null : switch(scope.mode()) {
            case ALL -> "ADMIN";
            case MANAGED -> "SUPERVISOR";
            case PERSONAL -> null;
        };
    }

    /** Internal persisted-actor authorization; never derives permission from an ambient session. */
    public void requireSendingActor(Long actor) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SUPPORT_WRITER_TRANSACTION_REQUIRED");
        if (actor == null || actor <= 0 || actor > 9007199254740991L
                || mapper.lockAgent(actor) == null || mapper.eligibleAgent(actor) != 1)
            throw new BizException(403,"SUPPORT_AGENT_UNAVAILABLE");
        if (mapper.writerGrant(actor).isEmpty()) throw new BizException(403,"SUPPORT_WRITE_FORBIDDEN");
    }

    public SupportAssignment requireWriterForActor(Long actor, Long customer, boolean lock) {
        if (lock) lockCustomer(customer);
        requireSendingActor(actor);
        SupportAssignment assignment = mapper.current(customer);
        if (assignment == null || !actor.equals(assignment.agentAdminId()))
            throw new BizException(404,"SUPPORT_CUSTOMER_NOT_FOUND");
        return assignment;
    }

    public void writeConversation(String no, boolean lock) { requireWriter(conversationCustomer(no), lock); }
}
