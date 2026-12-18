package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportBindingService;
import ffdd.opsconsole.content.domain.SupportAssignment;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import ffdd.opsconsole.user.infrastructure.SponsorChangeRepository;
import ffdd.opsconsole.user.infrastructure.SponsorChangeRepository.DirectEdge;
import ffdd.opsconsole.user.infrastructure.SponsorChangeRepository.Member;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
public class SponsorChangeService {
    public static final String OPERATION = "c1_user_sponsor_change";
    public static final String LOCK_TYPE = "sponsor_change";
    public static final String EVALUATE_EVENT = "SPONSOR_CHANGE_RANK_EVALUATE";
    private static final int MAX_BINARY_DEPTH = 64;
    private static final List<String> SOURCES = List.of("MANUAL", "ADVISOR_CODE", "INHERITED", "RANDOM", "MIGRATED");

    private final SponsorChangeRepository repository;
    private final SupportBindingMapper assignments;
    private final SupportBindingService bindings;
    private final SuperAdminAuthorization superAdmins;
    private final AuditLogService audit;
    private final EventOutboxService outbox;
    private final ObjectMapper json;
    private final AdminIdentities adminIdentities;

    public static boolean supports(AuditReplayCommand command) {
        return command != null && "C".equalsIgnoreCase(command.domain()) && OPERATION.equalsIgnoreCase(command.op());
    }

    public boolean canView() {
        return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication());
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public ObjectNode candidate(String userKey, String type, String value, String countryCode) {
        requireSuperAdmin();
        Member subject = requiredSubject(userKey);
        String search = Objects.toString(value, "").trim();
        Member target = switch (Objects.toString(type, "")) {
            case "USER_NO" -> member(search);
            case "REFERRAL_CODE" -> {
                String code = search.toUpperCase(Locale.ROOT).replace("-", "");
                if (code.startsWith("CS")) throw problem(422, "SPONSOR_CS_CODE_NOT_ALLOWED");
                if (!code.matches("[A-Z0-9]{4,32}")) throw problem(422, "SPONSOR_CANDIDATE_NOT_FOUND");
                var matches = repository.byCode(code);
                if (matches.size() > 1) throw problem(409, "SPONSOR_CANDIDATE_AMBIGUOUS");
                yield matches.isEmpty() ? null : matches.get(0);
            }
            case "PHONE" -> {
                String country = Objects.toString(countryCode, "").trim();
                if (!country.startsWith("+")) country = "+" + country;
                if (!country.matches("\\+[0-9]{1,4}") || !search.matches("[0-9]{7,15}")) {
                    throw problem(422, "SPONSOR_CANDIDATE_NOT_FOUND");
                }
                var matches = repository.byPhone(country, search, subject.sandbox());
                if (matches.size() > 1) throw problem(409, "SPONSOR_PHONE_AMBIGUOUS");
                yield matches.isEmpty() ? null : matches.get(0);
            }
            default -> throw problem(422, "SPONSOR_CANDIDATE_TYPE_INVALID");
        };
        validateTarget(subject, target);
        var tree = tree(subject);
        if (tree.members().stream().anyMatch(row -> row.member().id() == target.id())) {
            throw problem(422, "SPONSOR_DESCENDANT_CYCLE");
        }
        ObjectNode response = json.valueToTree(fields("candidate", identity(target, false)));
        fillAdvisorIdentities(response, adminIdentities.load());
        return response;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public ObjectNode preview(String userKey, String newSponsor) {
        requireSuperAdmin();
        Member subject = requiredSubject(userKey);
        Member target = member(newSponsor);
        validateTarget(subject, target);
        var parties = fields("subject", basicIdentity(subject, true), "oldSponsor", null,
                "newSponsor", basicIdentity(target, false));
        Advisor advisor = null;
        AdminIdentities.Directory directory = null;
        Map<String, Object> review;
        try {
            Member old = oldSponsor(subject);
            parties.put("oldSponsor", basicIdentity(old, false));
            directory = adminIdentities.load();
            advisor = targetAdvisor(subject, target);
            parties.put("subject", identity(subject, true));
            parties.put("oldSponsor", identity(old, false));
            parties.put("newSponsor", identity(target, false));
            review = projection(plan(subject, target, old, advisor), parties);
        } catch (DataAccessException unavailable) {
            review = incomplete(parties, advisor, List.of("READ_FAILED"));
        }
        ObjectNode response = json.valueToTree(review);
        if (directory != null) fillAdvisorIdentities(response, directory);
        return response;
    }

    /** Called on the authorized response only. A2 keeps the original names and administrator IDs in its snapshot. */
    public void fillAdvisorIdentities(ObjectNode snapshot, AdminIdentities.Directory directory) {
        var view = snapshot.get("preview") instanceof ObjectNode preview ? preview : snapshot;
        for (String key : List.of("candidate", "subject", "oldSponsor", "newSponsor")) {
            if (view.get(key) instanceof ObjectNode party) {
                var savedId = party.remove("supportAdvisorAdminId");
                var identity = savedId == null ? null : directory.byId(savedId.numberValue());
                party.set("supportAdvisorIdentity", json.valueToTree(identity));
            }
        }
        var advisor = view.path("advisor");
        if (advisor.get("target") instanceof ObjectNode target) {
            var identity = directory.byId(target.path("agentAdminId").numberValue());
            target.put("username", identity == null ? null : identity.account());
            target.put("alias", identity == null ? null : identity.alias());
        }
        for (var change : advisor.path("changes")) {
            if (change instanceof ObjectNode group) {
                var identity = directory.byId(group.path("fromAgentAdminId").numberValue());
                group.set("fromAgentIdentity", json.valueToTree(identity));
            }
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Proposal prepare(AuditReplayCommand command) {
        requireSuperAdmin();
        if (!supports(command) || command.params() == null
                || !command.params().keySet().equals(Set.of("subjectUserNo", "newSponsorUserNo", "previewVersion"))) {
            throw problem(422, "SPONSOR_PROPOSAL_INVALID");
        }
        Member subject = requiredSubject(Objects.toString(command.params().get("subjectUserNo"), ""));
        Member target = member(Objects.toString(command.params().get("newSponsorUserNo"), ""));
        validateTarget(subject, target);
        Plan plan = plan(subject, target);
        if (!plan.incomplete().isEmpty()) throw problem(409, "SPONSOR_PREVIEW_INCOMPLETE");
        var review = projection(plan, fields("subject", identity(plan.subject(), true),
                "oldSponsor", identity(plan.oldSponsor(), false), "newSponsor", identity(plan.target(), false)));
        review.put("deletedTraversed", plan.tree().deletedCount());
        Freeze freeze = freeze(plan);
        String version = previewVersion(plan);
        if (!version.equals(command.params().get("previewVersion"))) throw problem(409, "SPONSOR_PREVIEW_STALE");
        var params = fields("subjectUserNo", subject.userNo(), "newSponsorUserNo", target.userNo(),
                "previewVersion", version, "frozenVersion", digest(freeze), "freeze", freeze, "sponsorChangeSnapshot", review);
        return new Proposal(new AuditReplayCommand("C", OPERATION, params),
                locks(subject.userNo(), target.userNo()), subject.userNo(),
                plan.oldSponsor() == null ? "无邀请人" : plan.oldSponsor().userNo(), target.userNo(), plan.total());
    }

    public static List<AuditLockTarget> locks(String subject, String target) {
        return java.util.stream.Stream.of(subject, target).sorted()
                .map(id -> new AuditLockTarget("C", LOCK_TYPE, id)).toList();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> approve(AuditReplayCommand command, AuditReplayContext context) {
        requireSuperAdmin();
        if (!supports(command) || !A2ReplayContext.isReplaying() || A2ReplayContext.operationId() == null) {
            throw problem(409, "A2_CONFIRMATION_REQUIRED");
        }
        String ticket = A2ReplayContext.operationId();
        var before = json.convertValue(command.params().get("freeze"), Freeze.class);
        if (!Objects.equals(command.params().get("frozenVersion"), digest(before))) {
            throw new IllegalStateException("SPONSOR_SNAPSHOT_INVALID");
        }
        repository.lockGraph();
        Member subject = member(Objects.toString(command.params().get("subjectUserNo"), ""));
        Member target = member(Objects.toString(command.params().get("newSponsorUserNo"), ""));
        requireStillEligible(subject, target, before);
        TreeSet<Long> lockIds = new TreeSet<>();
        lockIds.add(target.id());
        tree(subject).members().forEach(row -> lockIds.add(row.member().id()));
        var ancestryIssues = new LinkedHashSet<String>();
        ancestry(subject, ancestryIssues).forEach(row -> lockIds.add(row.owner().id()));
        ancestry(target, ancestryIssues).forEach(row -> lockIds.add(row.owner().id()));
        repository.lockMembers(lockIds);
        subject = repository.member(subject.id());
        target = repository.member(target.id());
        Plan current = recheckSubjects(subject, target, before);
        assertFrozen(current, before);
        var agent = current.advisor().agent();
        if (current.advisor().available()) {
            try {
                bindings.lockSponsorChangeBindings(agent.agentAdminId(), current.members().stream()
                        .filter(row -> row.kind() == Kind.REBIND).map(row -> row.node().member().id()).toList());
            } catch (BizException ex) {
                if ("SUPPORT_AGENT_UNAVAILABLE".equals(ex.getMessage())) {
                    throw new Stale(List.of("TARGET_ADVISOR_CHANGED"));
                }
                throw ex;
            }
        } else if (agent != null) {
            repository.lockAdvisor(agent.agentAdminId());
        }
        current = recheckSubjects(subject, target, before);
        assertFrozen(current, before);

        if (Integer.valueOf(0).equals(subject.sandbox())) keepBinaryHistory(current);
        repository.keepRegistrationSponsor(subject.id(), subject.parent());
        repository.move(subject, target);
        updateClosure(current);
        try {
            applyBindings(current, ticket, context.reason());
        } catch (BizException ex) {
            if ("SUPPORT_BINDING_VERSION_CONFLICT".equals(ex.getMessage())) {
                throw new Stale(List.of("INCOMPLETE"));
            }
            throw ex;
        }

        var ancestors = new LinkedHashSet<Long>();
        for (int depth = 0; depth < 7; depth++) {
            if (depth < current.oldPath().size() && !current.oldPath().get(depth).owner().deleted()) {
                ancestors.add(current.oldPath().get(depth).owner().id());
            }
            if (depth < current.newPath().size() && !current.newPath().get(depth).owner().deleted()) {
                ancestors.add(current.newPath().get(depth).owner().id());
            }
        }
        if (!ancestors.isEmpty()) {
            outbox.publish("SPONSOR_CHANGE", ticket, EVALUATE_EVENT, Map.of("userIds", List.copyOf(ancestors)));
        }
        var frozenIds = before.members().stream().map(MemberFact::id).collect(java.util.stream.Collectors.toSet());
        long added = current.members().stream().filter(row -> row.kind() != Kind.DELETED
                && !frozenIds.contains(row.node().member().id())).count();
        var result = fields("actualTotal", current.total(),
                "actualRebound", current.count(Kind.REBIND), "actualKeptSameAdvisor", current.count(Kind.KEEP_SAME),
                "actualKeptAll", current.count(Kind.KEEP_ALL), "actualFromPool", current.fromPool(),
                "actualSkipped", fields("deregistered", current.count(Kind.DEREGISTERED)),
                "actualDeletedTraversed", current.tree().deletedCount(),
                "newMembersSinceSnapshot", added, "vRankEvaluationQueued", !ancestors.isEmpty());
        audit.recordRequired(AuditLogWriteRequest.builder().action("USER_SPONSOR_CHANGED").resourceType("A2_OPERATION")
                .resourceId(ticket).bizNo(ticket).actorType("ADMIN").actorUsername(context.operator())
                .result("SUCCESS").riskLevel("HIGH").detail(fields("subjectUserNo", subject.userNo(),
                        "oldSponsorUserNo", current.oldSponsor() == null ? null : current.oldSponsor().userNo(),
                        "newSponsorUserNo", target.userNo(), "affectedTotal", current.total())).build());
        return result;
    }

    private Plan recheckSubjects(Member subject, Member target, Freeze before) {
        requireStillEligible(subject, target, before);
        return plan(subject, target);
    }

    private void requireStillEligible(Member subject, Member target, Freeze before) {
        if (subject == null || subject.deleted() || subject.deregistered()) {
            throw new Stale(List.of("SUBJECT_NOT_CHANGEABLE"));
        }
        if (!Objects.equals(subject.parent(), before.oldSponsor())) throw new Stale(List.of("OLD_SPONSOR_CHANGED"));
        if (target == null || !target.active() || target.deregistered()) throw new Stale(List.of("NEW_SPONSOR_NOT_ELIGIBLE"));
        if (!Objects.equals(subject.sandbox(), target.sandbox()) || !Objects.equals(subject.sandbox(), before.sandbox())) {
            throw new Stale(List.of("ENVIRONMENT_CHANGED"));
        }
        if (subject.id() == target.id()) throw new Stale(List.of("CYCLE"));
    }

    private void assertFrozen(Plan plan, Freeze before) {
        if (!plan.incomplete().isEmpty()) throw new Stale(plan.incomplete().stream()
                .map(reason -> switch (reason) {
                    case "CYCLE" -> "CYCLE";
                    case "ENVIRONMENT_CONFLICT" -> "ENVIRONMENT_CHANGED";
                    default -> "INCOMPLETE";
                }).distinct().toList());
        Freeze now = freeze(plan);
        if (!Objects.equals(before.targetAdvisor(), now.targetAdvisor())
                || !Objects.equals(before.targetAssignment(), now.targetAssignment())
                || !Objects.equals(before.targetState(), now.targetState())) {
            throw new Stale(List.of("TARGET_ADVISOR_CHANGED"));
        }
        var latest = new HashMap<Long, MemberFact>();
        now.members().forEach(row -> latest.put(row.id(), row));
        var reasons = new LinkedHashSet<String>();
        for (var original : before.members()) {
            var current = latest.get(original.id());
            if (current == null || !Objects.equals(original.parent(), current.parent())) reasons.add("MEMBER_PARENT_CHANGED");
            else if (original.kind() != current.kind()) reasons.add("MEMBER_DISPOSITION_CHANGED");
        }
        if (!reasons.isEmpty()) throw new Stale(List.copyOf(reasons));
    }

    private Plan plan(Member subject, Member target) {
        return plan(subject, target, oldSponsor(subject), targetAdvisor(subject, target));
    }

    private Member oldSponsor(Member subject) {
        return subject.parent() == null ? null : repository.member(subject.parent());
    }

    private Plan plan(Member subject, Member target, Member old, Advisor advisor) {
        Tree tree = tree(subject);
        var incomplete = new LinkedHashSet<>(tree.incomplete());
        if (tree.members().stream().anyMatch(node -> node.member().id() == target.id())) {
            incomplete.add("CYCLE");
        }
        var oldPath = ancestry(subject, incomplete);
        var newPath = new ArrayList<Ancestor>();
        newPath.add(new Ancestor(target, subject.id(), 1));
        for (var step : ancestry(target, incomplete)) {
            newPath.add(new Ancestor(step.owner(), step.root(), step.level() + 1));
        }
        var rows = new ArrayList<PlannedMember>();
        if (incomplete.isEmpty()) {
            for (var node : tree.members()) {
                var person = node.member();
                var current = advisor.available() && !person.deleted() && !person.deregistered() ? assignments.current(person.id()) : null;
                Kind kind = person.deleted() ? Kind.DELETED : person.deregistered() ? Kind.DEREGISTERED
                        : !advisor.available() ? Kind.KEEP_ALL
                        : current != null && advisor.agent().agentAdminId().equals(current.agentAdminId())
                              && bindings.trustedSponsorAssignment(current) ? Kind.KEEP_SAME : Kind.REBIND;
                rows.add(new PlannedMember(node, kind, current, kind == Kind.REBIND && current == null
                        && assignments.poolVersion(person.id()) != null));
            }
        }
        return new Plan(subject, old, target, tree, oldPath, newPath, advisor, rows, List.copyOf(incomplete));
    }

    private Tree tree(Member subject) {
        var seen = new LinkedHashMap<Long, Node>();
        var parentKeys = new ArrayList<>(List.of(subject.id()));
        seen.put(subject.id(), new Node(subject, 0, true));
        var incomplete = new LinkedHashSet<String>();
        while (!parentKeys.isEmpty()) {
            var children = new ArrayList<Long>();
            for (var member : repository.children(parentKeys)) {
                if (seen.containsKey(member.id())) {
                    incomplete.add("CYCLE");
                    continue;
                }
                if (!Objects.equals(member.sandbox(), subject.sandbox())) incomplete.add("ENVIRONMENT_CONFLICT");
                var parent = seen.get(member.parent());
                seen.put(member.id(), new Node(member, parent.depth() + 1, parent.activePath() && parent.member().active()));
                children.add(member.id());
            }
            parentKeys = children;
        }
        return new Tree(List.copyOf(seen.values()), List.copyOf(incomplete));
    }

    private List<Ancestor> ancestry(Member seed, Set<String> incomplete) {
        var result = new ArrayList<Ancestor>();
        var seen = new HashSet<Long>();
        seen.add(seed.id());
        Member child = seed;
        while (child.parent() != null) {
            if (!seen.add(child.parent())) {
                incomplete.add("CYCLE");
                break;
            }
            var owner = repository.member(child.parent());
            if (owner == null) break;
            if (!Objects.equals(owner.sandbox(), seed.sandbox())) {
                incomplete.add("ENVIRONMENT_CONFLICT");
                break;
            }
            result.add(new Ancestor(owner, child.id(), result.size() + 1));
            child = owner;
        }
        return result;
    }

    private Advisor targetAdvisor(Member subject, Member target) {
        if (!Integer.valueOf(0).equals(subject.sandbox())) return new Advisor("NONE", null, null, null);
        var assignment = assignments.current(target.id());
        if (assignment == null) return new Advisor("NONE", null, null, null);
        var account = repository.advisor(assignment.agentAdminId());
        String reason = account == null || !account.active() ? "AGENT_DISABLED"
                : assignments.eligibleAgentSnapshot(assignment.agentAdminId()) != 1 ? "QUALIFICATION_REVOKED" : null;
        return new Advisor(reason == null ? "AVAILABLE" : "UNAVAILABLE", assignment, reason,
                fields("agentAdminId", assignment.agentAdminId(), "name", account == null ? null : account.name(),
                        "paused", account != null && account.paused(), "boundCount", account == null ? null : account.boundCount(),
                        "unavailableReason", reason));
    }

    private void updateClosure(Plan plan) {
        var oldEdges = new ArrayList<Object[]>();
        var newEdges = new ArrayList<Object[]>();
        var self = new LinkedHashSet<Long>();
        plan.oldPath().stream().limit(7).filter(step -> !step.owner().deleted()).forEach(step -> self.add(step.owner().id()));
        plan.newPath().stream().limit(7).filter(step -> !step.owner().deleted()).forEach(step -> self.add(step.owner().id()));
        for (var node : plan.tree().members()) {
            if (!node.member().deleted()) self.add(node.member().id());
            for (var step : plan.oldPath()) {
                if (node.depth() + step.level() > 7) break;
                oldEdges.add(new Object[] { step.owner().id(), node.member().id() });
            }
            if (node.member().deleted() || !node.activePath()) continue;
            for (var step : plan.newPath()) {
                if (node.depth() + step.level() > 7 || !step.owner().active()) break;
                newEdges.add(new Object[] { step.owner().id(), node.depth() + step.level(), node.member().id() });
            }
        }
        repository.replaceClosure(oldEdges, newEdges, self.stream().map(id -> new Object[] {id, 0, id}).toList());
    }

    private void keepBinaryHistory(Plan plan) {
        var children = new LinkedHashSet<Long>();
        plan.tree().members().forEach(node -> children.add(node.member().id()));
        plan.oldPath().forEach(step -> children.add(step.root()));
        plan.newPath().forEach(step -> children.add(step.root()));
        var direct = new HashSet<>(repository.currentDirectEdges(children));
        var reachable = new HashSet<Long>();
        reachable.add(plan.subject().id());
        var before = new LinkedHashMap<Long, PriorLeg>();
        var after = new LinkedHashMap<Long, Integer>();
        for (var step : plan.oldPath()) {
            if (step.level() > MAX_BINARY_DEPTH || !direct.contains(new DirectEdge(step.owner().id(), step.root()))) break;
            var leg = repository.binaryLeg(step.owner().id(), step.root());
            before.put(step.owner().id(), new PriorLeg(step.root(), leg, step.level()));
        }
        for (var step : plan.newPath()) {
            if (step.level() > MAX_BINARY_DEPTH
                    || step.level() > 1 && !direct.contains(new DirectEdge(step.owner().id(), step.root()))) break;
            after.put(step.owner().id(), step.level());
        }
        var owners = new TreeSet<>(before.keySet());
        owners.addAll(after.keySet());
        var effective = repository.effectiveTime();
        var boundaries = new ArrayList<Object[]>();
        for (var node : plan.tree().members()) {
            long buyer = node.member().id();
            if (node.depth() > 0 && reachable.contains(node.member().parent())
                    && direct.contains(new DirectEdge(node.member().parent(), buyer))) reachable.add(buyer);
            if (!reachable.contains(buyer)) continue;
            for (long owner : owners) {
                var prior = before.get(owner);
                boolean wasInRange = prior != null && node.depth() + prior.depth() <= MAX_BINARY_DEPTH;
                Integer nextDepth = after.get(owner);
                boolean mayEnter = nextDepth != null && node.depth() + nextDepth <= MAX_BINARY_DEPTH;
                if (!wasInRange && !mayEnter) continue;
                boundaries.add(new Object[] { owner, buyer, effective,
                        wasInRange ? prior.root() : null, wasInRange ? prior.leg() : null });
            }
        }
        repository.freezeBinaryHistory(boundaries);
    }

    private void applyBindings(Plan plan, String ticket, String reason) {
        if (!plan.advisor().available()) return;
        var parents = new HashMap<Long, SupportAssignment>();
        var target = plan.advisor().agent();
        parents.put(plan.target().id(), bindings.trustedSponsorAssignment(target) ? target : null);
        for (var row : plan.members()) {
            var member = row.node().member();
            Long parentId = row.node().depth() == 0 ? plan.target().id() : member.parent();
            var parent = parents.get(parentId);
            var current = switch (row.kind()) {
                case REBIND -> bindings.inheritForSponsorChange(member.id(), target.agentAdminId(),
                        row.assignment(), parent, ticket, reason);
                case KEEP_SAME -> row.assignment();
                default -> parent;
            };
            parents.put(member.id(), current);
        }
    }

    private Map<String, Object> projection(Plan plan, Map<String, Object> parties) {
        if (!plan.incomplete().isEmpty()) return incomplete(parties, plan.advisor(), plan.incomplete());
        var changes = new LinkedHashMap<Long, List<PlannedMember>>();
        plan.members().stream().filter(row -> row.kind() == Kind.REBIND).forEach(row ->
                changes.computeIfAbsent(row.assignment() == null ? null : row.assignment().agentAdminId(), id -> new ArrayList<>()).add(row));
        var groups = changes.entrySet().stream().sorted(Comparator.<Map.Entry<Long,List<PlannedMember>>>comparingInt(e -> e.getValue().size())
                .reversed().thenComparing(Map.Entry::getKey, Comparator.nullsFirst(Comparator.naturalOrder()))).map(group -> {
            var sources = new LinkedHashMap<String, Long>();
            for (var source : SOURCES) {
                sources.put(source, group.getValue().stream().filter(row -> row.assignment() != null
                        && source.equals(row.assignment().source())).count());
            }
            var account = group.getKey() == null ? null : repository.advisor(group.getKey());
            return fields("fromAgentAdminId", group.getKey(), "fromAgentName", account == null ? null : account.name(),
                    "count", group.getValue().size(), "bySource", sources);
        }).toList();
        parties.putAll(fields("affected", fields("total", plan.total(), "descendants", plan.total() - 1),
                "advisor", fields("targetState", plan.advisor().state(), "target", plan.advisor().wire(),
                    "rebindTotal", plan.count(Kind.REBIND), "changes", groups, "keptSameAdvisor", plan.count(Kind.KEEP_SAME),
                    "keptAll", plan.count(Kind.KEEP_ALL), "fromPool", plan.fromPool(),
                    "skipped", fields("deleted", plan.tree().deletedCount(), "deregistered", plan.count(Kind.DEREGISTERED))),
                "completeness", "COMPLETE", "incompleteReasons", List.of(), "previewVersion", previewVersion(plan)));
        return parties;
    }

    private Map<String, Object> incomplete(Map<String, Object> parties, Advisor advisor, List<String> reasons) {
        var target = advisor == null || advisor.wire() == null ? null : new LinkedHashMap<>(advisor.wire());
        if (target != null) target.put("boundCount", null);
        parties.putAll(fields("affected", fields("total", null, "descendants", null), "advisor",
                fields("targetState", advisor == null ? null : advisor.state(), "target", target,
                        "rebindTotal", null, "changes", List.of(), "keptSameAdvisor", null, "keptAll", null,
                        "fromPool", null, "skipped", fields("deleted", null, "deregistered", null)),
                "completeness", "INCOMPLETE", "incompleteReasons", reasons, "previewVersion", null));
        return parties;
    }

    private Map<String, Object> identity(Member member, boolean includeSource) {
        if (member == null) return null;
        var binding = Integer.valueOf(0).equals(member.sandbox()) && !member.deleted() ? assignments.current(member.id()) : null;
        var advisor = binding == null ? null : repository.advisor(binding.agentAdminId());
        var result = basicIdentity(member, includeSource);
        result.put("supportAdvisorName", advisor == null ? null : advisor.name());
        result.put("supportAdvisorAdminId", binding == null ? null : binding.agentAdminId());
        if (includeSource) result.put("supportBindingSource", binding == null ? null : binding.source());
        return result;
    }

    private Map<String, Object> basicIdentity(Member member, boolean includeSource) {
        if (member == null) return null;
        String phone = member.phone();
        String masked = phone != null && phone.matches("[0-9]{7,15}")
                ? phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4) : null;
        var result = fields("userNo", member.userNo(), "nickname", member.nickname(), "phoneMasked", masked,
                "referralCode", member.referralCode(), "status", member.status(), "vRank", member.rank(),
                "sandbox", Integer.valueOf(1).equals(member.sandbox()), "supportAdvisorName", null);
        if (includeSource) result.put("supportBindingSource", null);
        return result;
    }

    private Freeze freeze(Plan plan) {
        var agent = plan.advisor().agent();
        return new Freeze(plan.subject().parent(), plan.subject().sandbox(), plan.advisor().state(),
                agent == null ? null : agent.agentAdminId(), agent == null ? null : agent.id(),
                plan.members().stream().map(row -> new MemberFact(row.node().member().id(), row.node().member().parent(), row.kind())).toList());
    }

    private String previewVersion(Plan plan) {
        var reviewed = plan.members().stream()
                .map(row -> fields("id", row.node().member().id(), "assignment", row.assignment(), "fromPool", row.fromPool()))
                .toList();
        return digest(List.of(freeze(plan), reviewed));
    }

    private static String digest(Object state) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(state.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Member member(String key) {
        String digits = Objects.toString(key, "").trim().replaceFirst("^[Uu]", "");
        if (!digits.matches("[0-9]{1,16}")) return null;
        long id = Long.parseLong(digits);
        return id > 0 && id <= 9_007_199_254_740_991L ? repository.member(id) : null;
    }

    private Member requiredSubject(String key) {
        Member member = member(key);
        if (member == null || member.deleted() || member.deregistered()
                || !Set.of(0, 1).contains(Objects.requireNonNullElse(member.sandbox(), -1))) {
            throw problem(422, "SPONSOR_SUBJECT_NOT_CHANGEABLE");
        }
        return member;
    }

    private void validateTarget(Member subject, Member target) {
        if (target == null) throw problem(404, "SPONSOR_CANDIDATE_NOT_FOUND");
        if (!Objects.equals(subject.sandbox(), target.sandbox())) throw problem(422, "SPONSOR_CROSS_ENVIRONMENT");
        if (!target.active() || target.deregistered()) throw problem(422, "SPONSOR_TARGET_NOT_ACTIVE");
        if (subject.id() == target.id()) throw problem(422, "SPONSOR_SELF");
        if (Objects.equals(subject.parent(), target.id())) throw problem(422, "SPONSOR_SAME_AS_CURRENT");
    }

    private void requireSuperAdmin() {
        if (!canView()) throw problem(403, "SPONSOR_CHANGE_SUPER_ADMIN_REQUIRED");
    }

    private static BizException problem(int code, String reason) {
        return new BizException(code, reason);
    }

    private static Map<String, Object> fields(Object... values) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }

    public record Proposal(AuditReplayCommand command, List<AuditLockTarget> locks, String subject, String oldSponsor,
                           String newSponsor, long affected) { }
    public record Freeze(Long oldSponsor, Integer sandbox, String targetState, Long targetAdvisor, Long targetAssignment,
                         List<MemberFact> members) { }
    public record MemberFact(long id, Long parent, Kind kind) { }
    public enum Kind { REBIND, KEEP_SAME, KEEP_ALL, DEREGISTERED, DELETED }
    private record Node(Member member, int depth, boolean activePath) { }
    private record Ancestor(Member owner, long root, int level) { }
    private record PriorLeg(long root, String leg, int depth) { }
    private record Tree(List<Node> members, List<String> incomplete) {
        long deletedCount() { return members.stream().filter(row -> row.member().deleted()).count(); }
    }
    private record Advisor(String state, SupportAssignment agent, String reason, Map<String, Object> wire) {
        boolean available() { return "AVAILABLE".equals(state); }
    }
    private record PlannedMember(Node node, Kind kind, SupportAssignment assignment, boolean fromPool) { }
    private record Plan(Member subject, Member oldSponsor, Member target, Tree tree, List<Ancestor> oldPath,
                        List<Ancestor> newPath, Advisor advisor, List<PlannedMember> members, List<String> incomplete) {
        long count(Kind kind) { return members.stream().filter(row -> row.kind() == kind).count(); }
        long total() { return members.size() - count(Kind.DELETED); }
        long fromPool() { return members.stream().filter(PlannedMember::fromPool).count(); }
    }

    private static final class Stale extends BizException {
        private final List<String> reasons;
        Stale(List<String> reasons) {
            super(409, "SPONSOR_CHANGE_STALE");
            this.reasons = reasons;
        }
        @Override public Object errorData() { return Map.of("staleReasons", reasons); }
    }
}
