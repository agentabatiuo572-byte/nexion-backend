package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.AdvisorRoutingDecision;
import ffdd.opsconsole.content.domain.SupportAgentAssignmentView;
import ffdd.opsconsole.content.domain.SupportAgentOverview;
import ffdd.opsconsole.content.domain.SupportAgentPageView;
import ffdd.opsconsole.content.domain.SupportAgentProfileRecord;
import ffdd.opsconsole.content.domain.SupportAgentProfileView;
import ffdd.opsconsole.content.domain.SupportAgentRepository;
import ffdd.opsconsole.content.domain.SupportAgentRepository.SupportOperatorRecord;
import ffdd.opsconsole.content.domain.SupportAgentRepository.SupportOperatorScope;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.dto.SupportAgentAssignmentRequest;
import ffdd.opsconsole.content.dto.SupportAgentBatchAssignmentRequest;
import ffdd.opsconsole.content.dto.SupportAgentProfileUpdateRequest;
import ffdd.opsconsole.content.dto.SupportAgentQueryRequest;
import ffdd.opsconsole.content.dto.SupportAgentSeatAssignmentRequest;
import ffdd.opsconsole.platform.application.OpsAdminAccountService;
import ffdd.opsconsole.platform.dto.AdminAccountOverview;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class OpsSupportAgentService {
    private static final String POSITION_MANAGER = "客服主管";
    private static final String POSITION_DEDICATED = "专属客服";
    private static final String POSITION_GENERAL = "通用客服";
    private static final String SEAT_MANAGER = "MANAGER";
    private static final String SEAT_DEDICATED = "DEDICATED";
    private static final String SEAT_GENERAL = "GENERAL";
    private static final List<String> POSITIONS = List.of(POSITION_MANAGER, POSITION_DEDICATED, POSITION_GENERAL);
    /**
     * M-56: nx_support_agent_profile.service_types is the legacy transfer-routing flag ("support" = may receive
     * conversation transfers). The views report the canonical role ("advisor") instead; the two are different
     * facts and are intentionally not kept equal.
     */
    private static final List<String> SERVICE_TYPES = List.of("support", "advisor");
    private static final List<String> DEFAULT_TAGS = List.of("账户", "提现", "设备");
    private static final Set<String> SUPPORT_OPERATOR_ROLES = Set.of("support");

    private final SupportAgentRepository repository;
    private final OpsAdminAccountService accountService;
    private final AuditLogService auditLogService;
    private final AdminIdempotencyService idempotencyService;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final Clock clock;
    private final SupportOwnershipService ownership;
    private final SupportBindingService binding;
    private final SupportGroupService groups;

    @Transactional
    public ApiResult<SupportAgentOverview> overview() {
        ReadScope scope=ownership.defaultQueryScope(null,null);
        repository.ensureSchema();
        List<SupportAgentProfileView> agents = pageProfileViews(directoryOperators(scope),scope);
        List<Long> agentIds = agents.stream().map(SupportAgentProfileView::adminId).toList();
        List<SupportAgentAssignmentView> assignments = repository.listActiveAssignments(agentIds,scope);
        return ApiResult.ok(new SupportAgentOverview(
                agents,
                assignments,
                transferTargets(agents),
                publicPositions(),
                List.of("advisor"),
                List.of("nx_admin", "nx_support_agent_profile", "nx_support_agent_user_assignment")));
    }

    public record RosterPage(long total, long pageNum, int pageSize, List<SupportAgentProfileView> agents,
                             List<Map<String,Object>> transferTargets) {}

    @Transactional
    public ApiResult<RosterPage> roster(long pageNum, int pageSize) {
        SupportWorkbenchService.validatePage(pageNum,pageSize);
        ReadScope scope=ownership.defaultQueryScope(null,null);
        repository.ensureSchema();
        var operators=repository.scopedSupportOperators(scope);
        long total=repository.countSupportOperators(operators);
        long offset=(pageNum-1)*pageSize;
        // Keep assignedUserCount on each agent. The legacy overview and /page provide assignment details.
        List<SupportAgentProfileView> agents=offset>=total ? List.of()
                : pageProfileViews(repository.pageSupportOperators(operators,pageSize,offset),scope);
        return ApiResult.ok(new RosterPage(total,pageNum,pageSize,agents,transferTargets(agents)));
    }

    @Transactional
    public ApiResult<SupportAgentPageView> agents(SupportAgentQueryRequest request) {
        ReadScope scope=ownership.defaultQueryScope(request==null?null:request.groupId(),null);
        repository.ensureSchema();
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        SupportOperatorScope operatorScope = repository.scopedSupportOperators(scope);
        long total = repository.countSupportOperators(operatorScope);
        List<SupportAgentProfileView> agents = List.of();
        // Prove the page is in range before multiplying, including Long.MAX_VALUE requests.
        if (total > 0 && pageNum - 1 <= (total - 1) / pageSize) {
            agents = pageProfileViews(repository.pageSupportOperators(operatorScope, pageSize, (pageNum - 1) * pageSize),scope);
        }
        List<Long> agentIds = agents.stream().map(SupportAgentProfileView::adminId).toList();
        return ApiResult.ok(new SupportAgentPageView(
                total,
                pageNum,
                pageSize,
                agents,
                agentIds.isEmpty() ? List.of() : repository.listActiveAssignments(agentIds,scope),
                publicPositions(),
                List.of("advisor"),
                List.of("nx_admin", "nx_support_agent_profile", "nx_support_agent_user_assignment")));
    }

    @Transactional
    public List<Map<String, Object>> transferTargets() {
        repository.ensureSchema();
        ReadScope scope=ownership.defaultQueryScope(null,null);
        return transferTargets(pageProfileViews(directoryOperators(scope),scope));
    }

    /** Shared M1/M5 availability projection; legacy load-config flags are not routing authority. */
    @Transactional
    public Map<String, Map<String, Object>> availabilityStates() {
        Map<String, Map<String, Object>> states = new LinkedHashMap<>();
        List<Long> ids = directoryOperators(ownership.defaultQueryScope(null,null)).stream().map(SupportOperatorRecord::adminId).toList();
        if (ids.isEmpty()) return states;
        repository.listProfiles(ids).forEach(profile -> states.put(String.valueOf(profile.adminId()),
                Map.of("busy", Boolean.TRUE.equals(profile.busy()), "profileVersion", profile.version())));
        return states;
    }

    /** Runs inside the M1 command transaction; a conflict must roll back the whole batch. */
    @Transactional(rollbackFor = Exception.class)
    public List<Map<String, Object>> updateAvailabilityForLoad(Map<String, ffdd.opsconsole.content.dto.SupportAgentLoadStateRequest> states) {
        if (states == null || states.values().stream().noneMatch(state -> state != null && state.busy() != null)) return List.of();
        if (!canManageSupportSeats()) {
            throw new ffdd.opsconsole.shared.exception.BizException(403, "SUPPORT_LOAD_MANAGEMENT_FORBIDDEN");
        }
        Map<Long, ffdd.opsconsole.content.dto.SupportAgentLoadStateRequest> changes = new java.util.TreeMap<>();
        Map<Long, SupportAgentProfileRecord> snapshots = new LinkedHashMap<>();
        states.forEach((key, state) -> {
            if (state == null || state.busy() == null) return;
            Long id = parseAdminId(key).orElseThrow(() -> new ffdd.opsconsole.shared.exception.BizException(422, "SUPPORT_LOAD_AGENT_ID_INVALID"));
            if (state.expectedProfileVersion() == null || state.expectedProfileVersion() < 1) {
                throw new ffdd.opsconsole.shared.exception.BizException(422, "SUPPORT_AGENT_PROFILE_EXPECTED_VERSION_REQUIRED");
            }
            if (supportOperator(id).isEmpty()) {
                throw new ffdd.opsconsole.shared.exception.BizException(404, "SUPPORT_AGENT_NOT_FOUND");
            }
            SupportAgentProfileRecord profile = repository.findProfile(id)
                    .orElseThrow(() -> new ffdd.opsconsole.shared.exception.BizException(404, "SUPPORT_AGENT_NOT_FOUND"));
            if (!state.expectedProfileVersion().equals(profile.version())) {
                throw new ffdd.opsconsole.shared.exception.BizException(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
            }
            if (changes.put(id, state) != null) {
                throw new ffdd.opsconsole.shared.exception.BizException(422, "SUPPORT_LOAD_AGENT_ID_DUPLICATE");
            }
            snapshots.put(id, profile);
        });
        for (var entry : changes.entrySet()) {
            var profile = snapshots.get(entry.getKey());
            if (!repository.updateProfileCas(profile.adminId(), profile.seatType(), profile.position(),
                    profile.serviceTypes(), profile.tags(), profile.maxConcurrent(),
                    Boolean.TRUE.equals(profile.enabled()), Boolean.TRUE.equals(profile.transferable()),
                    Boolean.TRUE.equals(entry.getValue().busy()), profile.version(), LocalDateTime.now(clock))) {
                throw new ffdd.opsconsole.shared.exception.BizException(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
            }
        }
        List<Map<String, Object>> receipt = new ArrayList<>();
        changes.forEach((id, state) -> receipt.add(Map.of("adminId", id,
                "beforeBusy", Boolean.TRUE.equals(snapshots.get(id).busy()), "afterBusy", state.busy(),
                "expectedProfileVersion", state.expectedProfileVersion(),
                "resultingProfileVersion", state.expectedProfileVersion() + 1)));
        return receipt;
    }

    public boolean canManageSupportSeats() {
        return ownership.defaultQueryScope(null,null).mode()!=ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.PERSONAL;
    }

    /**
     * M5 content is separate from M1 seat administration.  A CONTENT operator
     * with the endpoint's service_m5_write authority may manage scripts and
     * reply templates; SUPPORT retains its supervisor second gate.  Every
     * other role deliberately fails closed.
     */
    public boolean canManageM5Content() {
        AdminAccountOverview.OperatorRecord actor = accountService.currentOperator().orElse(null);
        if (actor == null) {
            return false;
        }
        String actorRole = normalizedRole(actor.role());
        return "super".equals(actorRole)
                || "superadmin".equals(actorRole)
                || "content".equals(actorRole)
                || ("support".equals(actorRole) && supportSeatSupervisor(actor));
    }

    @Transactional
    public Optional<SupportAgentProfileView> assignableSupportAgent(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return Optional.empty();
        }
        try {
            return assignableSupportAgent(Long.parseLong(agentId.trim()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    @Transactional
    public Optional<SupportAgentProfileView> assignableSupportAgent(Long adminId) {
        repository.ensureSchema();
        AdminAccountOverview.OperatorRecord operator = supportOperator(adminId).orElse(null);
        if (operator == null) {
            return Optional.empty();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        repository.ensureDefaultProfile(
                adminId,
                defaultSeatType(),
                defaultPosition(),
                defaultServiceTypes(),
                DEFAULT_TAGS,
                null,
                now);
        return repository.findProfile(adminId)
                // Canonical display types cannot grant legacy routing capability.
                .filter(profile -> profile.serviceTypes() != null && profile.serviceTypes().contains("support"))
                .map(profile -> profileView(operator, profile))
                .filter(agent -> Boolean.TRUE.equals(agent.enabled()))
                .filter(agent -> Boolean.TRUE.equals(agent.transferable()))
                .filter(agent -> !Boolean.TRUE.equals(agent.busy()));
    }

    @Transactional
    public Optional<SupportAgentProfileView> currentAssignableSupportAgent() {
        AdminAccountOverview.OperatorRecord actor = accountService.currentOperator().orElse(null);
        if (actor == null) return Optional.empty();
        return parseAdminId(actor.id()).flatMap(this::assignableSupportAgent);
    }

    public AdvisorRoutingDecision routeAdvisorForUser(Long userId) {
        var advisor=repository.findActiveDedicatedAdvisor(userId).orElse(null);
        return advisor==null
                ? new AdvisorRoutingDecision("unassigned", "binding-pool", "待分配", null, false, "UNBOUND")
                : new AdvisorRoutingDecision("agent", String.valueOf(advisor.adminId()), advisor.name(), advisor.adminId(), true, "CURRENT_ASSIGNMENT");
    }

    @Transactional
    public ApiResult<SupportAgentProfileView> updateProfile(
            Long adminId,
            String idempotencyKey,
            SupportAgentProfileUpdateRequest request) {
        repository.ensureSchema();
        ApiResult<SupportAgentProfileView> guard = requireProfileCommand(adminId, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        new java.util.TreeSet<>(java.util.List.of(ownership.actorId(), adminId)).forEach(ownership::lockAgent);
        SupportAgentProfileRecord currentProfile = repository.findProfile(adminId).orElse(null);
        if (request.includesIm()) {
            ReadScope scope = ownership.defaultQueryScope(null, null);
            if (!groups.imEditableAgentIds(List.of(adminId), scope).contains(adminId)) {
                return ApiResult.fail(403, "SUPPORT_AGENT_IM_FORBIDDEN");
            }
            var tool = request.imTool();
            var link = request.imLink();
            if (tool == null || link == null || (!tool.isTextual() && !tool.isNull()) || (!link.isTextual() && !link.isNull())
                    || !SupportAgentIm.valid(tool.textValue(), link.textValue())) {
                return ApiResult.fail(422, "SUPPORT_AGENT_IM_LINK_INVALID");
            }
        }
        if (!request.imOnly()) {
            String currentSeat = currentProfile == null ? defaultSeatType()
                    : normalizeSeatType(currentProfile.seatType(), currentProfile.position());
            ApiResult<SupportAgentProfileView> authorization = requireSeatMutationAuthorization(adminId, currentSeat);
            if (authorization != null) return authorization;
        }
        AdminAccountOverview.OperatorRecord operator = profileOperator(adminId).orElse(null);
        if (operator == null) {
            return ApiResult.fail(404, "SUPPORT_AGENT_NOT_FOUND");
        }
        return idempotentCommand(
                "M5_SUPPORT_AGENT_PROFILE_UPDATE",
                idempotencyKey,
                requestHash(String.valueOf(adminId), request.idempotencyInput()),
                () -> updateProfileOnce(adminId, idempotencyKey, request, operator));
    }

    private ApiResult<SupportAgentProfileView> updateProfileOnce(
            Long adminId,
            String idempotencyKey,
            SupportAgentProfileUpdateRequest request,
            AdminAccountOverview.OperatorRecord operator) {
        SupportAgentProfileRecord currentProfile = repository.findProfile(adminId).orElse(null);
        if (currentProfile != null && !currentProfile.version().equals(request.expectedVersion())
                || currentProfile == null && request.includesIm() && request.expectedVersion() != 1L) {
            return ApiResult.fail(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
        }
        String seatType = currentProfile == null
                ? defaultSeatType()
                : normalizeSeatType(currentProfile.seatType(), currentProfile.position());
        String position = positionForSeatType(seatType);
        if (!request.imOnly()) {
            groups.validateLegacySeat(adminId,seatType);
            ApiResult<SupportAgentProfileView> authorization = requireSeatMutationAuthorization(adminId, seatType);
            if (authorization != null) return authorization;
        }
        if (invalidServiceTypes(request.serviceTypes())) {
            return ApiResult.fail(422, "SUPPORT_SERVICE_TYPE_INVALID");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<String> serviceTypes = normalizeSeatServiceTypes(seatType, request.serviceTypes());
        if (currentProfile != null) {
            // Public category aliases cannot remove existing routing capabilities.
            LinkedHashSet<String> preserved = new LinkedHashSet<>(normalizeServiceTypes(currentProfile.serviceTypes()));
            preserved.addAll(serviceTypes);
            serviceTypes = new ArrayList<>(preserved);
        }
        boolean preserveOmitted = request.includesIm() && currentProfile != null;
        List<String> tags = preserveOmitted && request.tags() == null ? currentProfile.tags() : normalizeTags(request.tags());
        Integer maxConcurrent = resolveMaxConcurrent(request.maxConcurrent(), request.maxConcurrentUnlimited(), currentProfile);
        repository.ensureDefaultProfile(adminId, seatType, position, serviceTypes, tags, maxConcurrent, now);
        long version = currentProfile == null ? 1L : currentProfile.version();
        boolean enabled = preserveOmitted && request.enabled() == null
                ? currentProfile.enabled() : !Boolean.FALSE.equals(request.enabled());
        boolean transferable = preserveOmitted && request.transferable() == null
                ? currentProfile.transferable() : !Boolean.FALSE.equals(request.transferable());
        boolean busy = preserveOmitted && request.busy() == null
                ? currentProfile.busy() : Boolean.TRUE.equals(request.busy());
        boolean changed = request.includesIm()
                ? repository.updateProfileWithImCas(new SupportAgentProfileRecord(adminId, seatType, position, serviceTypes, tags,
                        maxConcurrent, enabled, transferable, busy, version, null, request.imTool().textValue(), request.imLink().textValue()),
                        request.imOnly(), now)
                : repository.updateProfileCas(adminId, seatType, position, serviceTypes, tags, maxConcurrent,
                        enabled, transferable, busy, version, now);
        if (!changed) {
            return ApiResult.fail(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
        }
        SupportAgentProfileView view = profileView(operator, repository.findProfile(adminId).orElseThrow());
        Map<String, Object> detail = new LinkedHashMap<>(Map.of(
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim(),
                "position", view.position(),
                "serviceTypes", view.serviceTypes(),
                "maxConcurrent", maxConcurrent == null ? "不限制" : maxConcurrent));
        if (request.includesIm()) {
            detail.put("beforeImTool", currentProfile == null ? null : currentProfile.imTool());
            detail.put("beforeImLink", currentProfile == null ? null : currentProfile.imLink());
            detail.put("afterImTool", view.imTool());
            detail.put("afterImLink", view.imLink());
        }
        audit("M5_SUPPORT_AGENT_PROFILE_CHANGED", "SUPPORT_AGENT_PROFILE", String.valueOf(adminId), request.operator(), detail);
        return ApiResult.ok(view);
    }

    @Transactional
    public ApiResult<SupportAgentProfileView> assignSeat(
            Long adminId,
            String idempotencyKey,
            SupportAgentSeatAssignmentRequest request) {
        repository.ensureSchema();
        ApiResult<SupportAgentProfileView> guard = requireSeatAssignmentCommand(adminId, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        ownership.requireSupervisorSnapshot();
        var selected=normalizeUserIds(request.userIds());
        if(!selected.isEmpty()) {
            if(request.customers()==null || !selected.equals(request.customers().stream().map(ffdd.opsconsole.content.dto.SupportBindingRequest.Customer::id).toList()))
                throw new ffdd.opsconsole.shared.exception.BizException(422,"SUPPORT_BINDING_EXPECTATION_REQUIRED");
            selected.stream().sorted().forEach(ownership::lockCustomer);
            binding.prepareTransferLocks(new ffdd.opsconsole.content.dto.SupportBindingRequest(
                    adminId,request.customers(),request.reason()));
        }
        new java.util.TreeSet<>(java.util.List.of(ownership.actorId(),adminId)).forEach(ownership::lockAgent);
        ownership.requireSupervisor();
        ApiResult<SupportAgentProfileView> seatAuthorization=requireSeatMutationAuthorization(adminId,seatTypeForPosition(canonicalPosition(request.position())));
        if(seatAuthorization!=null) return seatAuthorization;
        selected.forEach(ownership::requireManagingCustomer);
        if(!ownership.canReadAgent(ownership.actorId(),adminId))
            throw new ffdd.opsconsole.shared.exception.BizException(404,"SUPPORT_AGENT_NOT_FOUND");
        return idempotentCommand(
                "M1_SUPPORT_SEAT_ASSIGN",
                idempotencyKey,
                requestHash(String.valueOf(adminId), String.valueOf(request)),
                () -> assignSeatOnce(adminId, idempotencyKey, request));
    }

    private ApiResult<SupportAgentProfileView> assignSeatOnce(
            Long adminId,
            String idempotencyKey,
            SupportAgentSeatAssignmentRequest request) {
        AdminAccountOverview.OperatorRecord operator = supportOperator(adminId).orElse(null);
        if (operator == null) {
            return ApiResult.fail(404, "SUPPORT_AGENT_NOT_FOUND");
        }
        String position = canonicalPosition(request.position());
        String seatType = seatTypeForPosition(position);
        groups.validateLegacySeat(adminId,seatType);
        ApiResult<SupportAgentProfileView> authorization = requireSeatMutationAuthorization(adminId, seatType);
        if (authorization != null) {
            return authorization;
        }
        List<Long> userIds = normalizeUserIds(request.userIds());
        if (SEAT_DEDICATED.equals(seatType) && userIds.isEmpty()) {
            return ApiResult.fail(422, "SUPPORT_SEAT_DEDICATED_USERS_REQUIRED");
        }
        for (Long userId : userIds) {
            if (!repository.userExists(userId)) {
                return ApiResult.fail(404, "SUPPORT_ADVISOR_USER_NOT_FOUND");
            }
        }

        // M1 owns seat assignment only.  Profile fields omitted by a caller must not
        // be interpreted as a request to reset the M5-owned configuration.
        SupportAgentProfileRecord currentProfile = repository.findProfile(adminId).orElse(null);
        if (currentProfile != null && !currentProfile.version().equals(request.expectedVersion())) {
            return ApiResult.fail(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
        }
        if (invalidServiceTypes(request.serviceTypes())) {
            return ApiResult.fail(422, "SUPPORT_SERVICE_TYPE_INVALID");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<String> serviceTypes = request.serviceTypes() == null && currentProfile != null
                ? (seatType.equals(normalizeSeatType(currentProfile.seatType(), currentProfile.position()))
                    ? currentProfile.serviceTypes()
                    : normalizeSeatServiceTypes(seatType, currentProfile.serviceTypes()))
                : normalizeSeatServiceTypes(seatType, request.serviceTypes());
        List<String> tags = request.tags() == null && currentProfile != null
                ? currentProfile.tags()
                : normalizeTags(request.tags());
        Integer maxConcurrent = resolveMaxConcurrent(request.maxConcurrent(), request.maxConcurrentUnlimited(), currentProfile);
        boolean enabled = request.enabled() == null && currentProfile != null
                ? Boolean.TRUE.equals(currentProfile.enabled())
                : !Boolean.FALSE.equals(request.enabled());
        boolean transferable = request.transferable() == null && currentProfile != null
                ? Boolean.TRUE.equals(currentProfile.transferable())
                : !Boolean.FALSE.equals(request.transferable());
        boolean busy = request.busy() == null && currentProfile != null
                ? Boolean.TRUE.equals(currentProfile.busy())
                : Boolean.TRUE.equals(request.busy());
        repository.ensureDefaultProfile(adminId, seatType, position, serviceTypes, tags, maxConcurrent, now);
        if (!repository.updateProfileCas(
                adminId,
                seatType,
                position,
                serviceTypes,
                tags,
                maxConcurrent,
                enabled,
                transferable,
                busy,
                currentProfile == null ? 1L : currentProfile.version(),
                now)) {
            return ApiResult.fail(409, "SUPPORT_AGENT_PROFILE_VERSION_CONFLICT");
        }
        List<Long> boundUserIds = new ArrayList<>();
        if (!userIds.isEmpty()) {
            if(request.customers()==null || !userIds.equals(request.customers().stream().map(ffdd.opsconsole.content.dto.SupportBindingRequest.Customer::id).toList()))
                throw new ffdd.opsconsole.shared.exception.BizException(422,"SUPPORT_BINDING_EXPECTATION_REQUIRED");
            binding.transferInTransaction(idempotencyKey,new ffdd.opsconsole.content.dto.SupportBindingRequest(adminId,request.customers(),request.reason()));
            boundUserIds.addAll(userIds);
        }
        SupportAgentProfileView view = profileView(operator, repository.findProfile(adminId).orElseThrow());
        audit("M1_SUPPORT_SEAT_ASSIGNED", "SUPPORT_AGENT_PROFILE", String.valueOf(adminId), request.operator(), Map.of(
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim(),
                "seatType", view.seatType(),
                "position", view.position(),
                "serviceTypes", view.serviceTypes(),
                "boundUserIds", boundUserIds,
                "maxConcurrent", maxConcurrent == null ? "不限制" : maxConcurrent));
        return ApiResult.ok(view);
    }

    public ApiResult<SupportAgentAssignmentView> assignAdvisorUser(
            Long adminId,
            String idempotencyKey,
            SupportAgentAssignmentRequest request) {
        if(request==null) return ApiResult.fail(422,"SUPPORT_BINDING_REQUEST_INVALID");
        return binding.transferLegacySingle(idempotencyKey,new ffdd.opsconsole.content.dto.SupportBindingRequest(adminId,
                List.of(new ffdd.opsconsole.content.dto.SupportBindingRequest.Customer(request.userId(),request.expectedAssignmentId(),request.expectedVersion())),request.reason()));
    }


    public ApiResult<List<SupportAgentAssignmentView>> assignAdvisorUsers(
            Long adminId,
            String idempotencyKey,
            SupportAgentBatchAssignmentRequest request) {
        if(request==null || request.customers()==null || request.userIds()==null
                || !request.userIds().equals(request.customers().stream().map(ffdd.opsconsole.content.dto.SupportBindingRequest.Customer::id).toList()))
            return ApiResult.fail(422,"SUPPORT_BINDING_EXPECTATION_REQUIRED");
        return binding.transferLegacy(idempotencyKey,new ffdd.opsconsole.content.dto.SupportBindingRequest(adminId,request.customers(),request.reason()));
    }


    @Transactional
    public ApiResult<SupportAgentAssignmentView> deactivateAdvisorAssignment(
            Long adminId,
            Long assignmentId,
            String idempotencyKey,
            SupportAgentAssignmentRequest request) {
        ownership.requireSupervisor();
        return ApiResult.fail(409,"SUPPORT_FORMAL_TRANSFER_REQUIRED");
    }


    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> idempotentCommand(
            String scope,
            String idempotencyKey,
            String requestHash,
            java.util.function.Supplier<ApiResult<T>> action) {
        return (ApiResult<T>) idempotencyService.executeRetained(
                scope + ":" + ownership.actorId(),
                idempotencyKey.trim(),
                requestHash,
                ApiResult.class,
                (java.util.function.Supplier) action);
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

    private List<SupportAgentProfileView> profileViews(List<AdminAccountOverview.OperatorRecord> operators) {
        List<Long> adminIds = operators.stream()
                .map(AdminAccountOverview.OperatorRecord::id)
                .map(this::parseAdminId)
                .flatMap(Optional::stream)
                .toList();
        Map<Long, SupportAgentProfileRecord> profiles = repository.listProfiles(adminIds).stream()
                .collect(Collectors.toMap(
                        SupportAgentProfileRecord::adminId,
                        Function.identity(),
                        (left, right) -> left,
                        LinkedHashMap::new));
        List<SupportAgentProfileView> views = new ArrayList<>();
        for (AdminAccountOverview.OperatorRecord operator : operators) {
            Long adminId = parseAdminId(operator.id()).orElse(null);
            if (adminId == null) {
                continue;
            }
            SupportAgentProfileRecord profile = profiles.get(adminId);
            if (profile != null) {
                views.add(profileView(operator, profile));
            }
        }
        return views;
    }

    private List<SupportOperatorRecord> directoryOperators(ReadScope scope) {
        SupportOperatorScope operators=repository.scopedSupportOperators(scope);
        long count=repository.countSupportOperators(operators);
        return count==0 ? List.of() : repository.pageSupportOperators(operators,count,0);
    }

    private List<SupportAgentProfileView> pageProfileViews(List<SupportOperatorRecord> operators,ReadScope scope) {
        if (operators.isEmpty()) return List.of();
        List<Long> adminIds = operators.stream().map(SupportOperatorRecord::adminId).toList();
        Map<Long, SupportAgentProfileRecord> profiles = repository.listProfiles(adminIds).stream()
                .collect(Collectors.toMap(SupportAgentProfileRecord::adminId, Function.identity()));
        List<Long> missingIds = adminIds.stream().filter(id -> !profiles.containsKey(id)).toList();
        LocalDateTime now = LocalDateTime.now(clock);
        for (Long adminId : missingIds) {
            repository.ensureDefaultProfile(adminId, defaultSeatType(), defaultPosition(), defaultServiceTypes(),
                    DEFAULT_TAGS, null, now);
        }
        if (!missingIds.isEmpty()) {
            repository.listProfiles(missingIds).forEach(profile -> profiles.put(profile.adminId(), profile));
        }
        Set<Long> assignmentEligibleIds = Set.copyOf(repository.listAssignmentEligibleAgentIds(adminIds, scope));
        Set<Long> imEditableIds = groups.imEditableAgentIds(adminIds, scope);
        return operators.stream().filter(operator -> profiles.containsKey(operator.adminId()))
                .map(operator -> profileView(operator, profiles.get(operator.adminId()), "support", operator.status(),scope,
                        assignmentEligibleIds.contains(operator.adminId()), imEditableIds.contains(operator.adminId())))
                .toList();
    }

    private void ensureDefaultProfiles(List<AdminAccountOverview.OperatorRecord> operators) {
        LocalDateTime now = LocalDateTime.now(clock);
        for (AdminAccountOverview.OperatorRecord operator : operators) {
            parseAdminId(operator.id()).ifPresent(adminId -> repository.ensureDefaultProfile(
                    adminId,
                    defaultSeatType(),
                    defaultPosition(),
                    defaultServiceTypes(),
                    DEFAULT_TAGS,
                    null,
                    now));
        }
    }

    private SupportAgentProfileView profileView(
            AdminAccountOverview.OperatorRecord operator,
            SupportAgentProfileRecord profile) {
        return profileView(new SupportOperatorRecord(profile.adminId(), operator.name(), operator.email(),
                operator.avatarAssetId(), operator.avatarVersion()), profile, operator.role(), operator.status());
    }

    private SupportAgentProfileView profileView(
            SupportOperatorRecord operator, SupportAgentProfileRecord profile, String role, String status) {
        return profileView(operator,profile,role,status,ownership.defaultQueryScope(null,null));
    }

    private SupportAgentProfileView profileView(
            SupportOperatorRecord operator, SupportAgentProfileRecord profile, String role, String status,ReadScope scope) {
        return profileView(operator, profile, role, status, scope,
                repository.listAssignmentEligibleAgentIds(List.of(profile.adminId()), scope).contains(profile.adminId()),
                groups.imEditableAgentIds(List.of(profile.adminId()), scope).contains(profile.adminId()));
    }

    private SupportAgentProfileView profileView(
            SupportOperatorRecord operator, SupportAgentProfileRecord profile, String role, String status,ReadScope scope,
            boolean assignmentEligible, boolean imEditable) {
        Long adminId = profile.adminId();
        String seatType = SEAT_MANAGER.equals(normalizeSeatType(profile.seatType(), profile.position())) ? SEAT_MANAGER : SEAT_DEDICATED;
        return new SupportAgentProfileView(
                String.valueOf(adminId),
                adminId,
                operator.name(),
                operator.email(),
                role,
                status,
                seatType,
                SEAT_MANAGER.equals(seatType) ? POSITION_MANAGER : POSITION_DEDICATED,
                List.of("advisor"),
                profile.tags(),
                profile.maxConcurrent(),
                profile.enabled(),
                profile.transferable(),
                profile.busy(),
                repository.countActiveAssignments(adminId,scope),
                profile.version(),
                profile.updatedAt(),operator.avatarAssetId(),operator.avatarVersion(),
                assignmentEligible && "enabled".equals(status) && Boolean.TRUE.equals(profile.enabled()),
                profile.imTool(), profile.imLink(), imEditable, operator.agentAccount());
    }

    private List<Map<String, Object>> transferTargets(List<SupportAgentProfileView> agents) {
        List<Map<String, Object>> targets = new ArrayList<>();
        agents.stream()
                .filter(agent -> Boolean.TRUE.equals(agent.assignmentEligible()))
                .filter(agent -> Boolean.TRUE.equals(agent.enabled()))
                .filter(agent -> Boolean.TRUE.equals(agent.transferable()))
                .filter(agent -> !Boolean.TRUE.equals(agent.busy()))
                .forEach(agent -> targets.add(target(
                        "agent",
                        String.valueOf(agent.adminId()),
                        agent.name(),
                        agent.position(),
                        agent.serviceTypes())));
        return targets;
    }

    private Map<String, Object> target(String type, String id, String name, String position, List<String> serviceTypes) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("targetType", type);
        target.put("targetId", id);
        target.put("targetName", name);
        target.put("position", position);
        target.put("serviceTypes", serviceTypes);
        return target;
    }

    private List<AdminAccountOverview.OperatorRecord> supportOperators() {
        return accountService.operatorsForSupport().stream()
                .filter(operator -> SUPPORT_OPERATOR_ROLES.contains(normalizedRole(operator.role())))
                .filter(operator -> "enabled".equalsIgnoreCase(operator.status()))
                .filter(operator -> parseAdminId(operator.id()).isPresent())
                .filter(operator -> ownership.canReadAgent(ownership.actorId(),parseAdminId(operator.id()).orElseThrow()))
                .toList();
    }

    private Optional<AdminAccountOverview.OperatorRecord> supportOperator(Long adminId) {
        if (adminId == null) {
            return Optional.empty();
        }
        return supportOperators().stream()
                .filter(operator -> operator.id().equals(String.valueOf(adminId)))
                .findFirst();
    }

    /** Profile configuration also accepts explicitly qualified admins from the current directory. */
    private Optional<AdminAccountOverview.OperatorRecord> profileOperator(Long adminId) {
        Optional<AdminAccountOverview.OperatorRecord> support = supportOperator(adminId);
        if (support.isPresent()) {
            return support;
        }
        Optional<AdminAccountOverview.OperatorRecord> admin = accountService.operatorsForSupport().stream()
                .filter(operator -> String.valueOf(adminId).equals(operator.id()))
                .filter(operator -> Set.of("super", "superadmin").contains(normalizedRole(operator.role())))
                .filter(operator -> "enabled".equalsIgnoreCase(operator.status()))
                .findFirst();
        if (admin.isEmpty()) {
            return Optional.empty();
        }
        ReadScope scope = ownership.defaultQueryScope(null, null);
        ReadScope targetScope = new ReadScope(scope.actorId(), scope.mode(), scope.requestedGroupId(), adminId);
        // The shared directory requires a unique active SERVICE fact and excludes deleted profiles.
        return repository.countSupportOperators(repository.scopedSupportOperators(targetScope)) == 1
                ? admin : Optional.empty();
    }

    private ApiResult<SupportAgentAssignmentView> requireAdvisorAssignmentAuthorization(Long targetAdminId) {
        AdminAccountOverview.OperatorRecord actor = accountService.currentOperator().orElse(null);
        if (actor == null) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_ADVISOR_ASSIGNMENT_FORBIDDEN");
        }
        String actorRole = normalizedRole(actor.role());
        if ("super".equals(actorRole) || "superadmin".equals(actorRole)) {
            return null;
        }
        if (supportSeatSupervisor(actor) && !String.valueOf(targetAdminId).equals(actor.id())) {
            return null;
        }
        return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_ADVISOR_ASSIGNMENT_FORBIDDEN");
    }

    private ApiResult<SupportAgentProfileView> requireSeatMutationAuthorization(Long targetAdminId, String seatType) {
        var scope=ownership.defaultQueryScope(null,null);
        if(scope.mode()==ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode.PERSONAL
                || !ownership.canReadAgent(scope.actorId(),targetAdminId))
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_ASSIGNMENT_FORBIDDEN");
        AdminAccountOverview.OperatorRecord actor = accountService.currentOperator().orElse(null);
        if (actor == null) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_ASSIGNMENT_FORBIDDEN");
        }
        String actorRole = normalizedRole(actor.role());
        if ("super".equals(actorRole) || "superadmin".equals(actorRole)) {
            return null;
        }
        if (!"support".equals(actorRole) || !supportSeatSupervisor(actor)) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_ASSIGNMENT_FORBIDDEN");
        }
        if (String.valueOf(targetAdminId).equals(actor.id())) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_ASSIGNMENT_SELF_FORBIDDEN");
        }
        if (SEAT_MANAGER.equals(seatType)) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGER_ASSIGNMENT_SUPER_ONLY");
        }
        return null;
    }

    private boolean supportSeatSupervisor(AdminAccountOverview.OperatorRecord actor) {
        Long actorAdminId = parseAdminId(actor.id()).orElse(null);
        if (actorAdminId == null) {
            return false;
        }
        return ownership.supervisor(actorAdminId);
    }

    private String defaultSeatType() {
        return SEAT_GENERAL;
    }

    private String defaultPosition() {
        return POSITION_GENERAL;
    }

    private List<String> defaultServiceTypes() {
        return List.of("support");
    }

    private List<String> publicPositions() {
        return POSITIONS.stream().filter(position -> !POSITION_GENERAL.equals(position)).toList();
    }

    private boolean dedicatedSupportSeat(String seatType) {
        return SEAT_DEDICATED.equals(normalizeSeatType(seatType, null));
    }

    private String seatTypeForPosition(String position) {
        return switch (canonicalPosition(position)) {
            case POSITION_MANAGER -> SEAT_MANAGER;
            case POSITION_DEDICATED -> SEAT_DEDICATED;
            default -> SEAT_GENERAL;
        };
    }

    private String positionForSeatType(String seatType) {
        return switch (normalizeSeatType(seatType, null)) {
            case SEAT_MANAGER -> POSITION_MANAGER;
            case SEAT_DEDICATED -> POSITION_DEDICATED;
            default -> POSITION_GENERAL;
        };
    }

    private String normalizeSeatType(String seatType, String position) {
        if (StringUtils.hasText(seatType)) {
            String normalized = seatType.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            if (List.of(SEAT_MANAGER, SEAT_DEDICATED, SEAT_GENERAL).contains(normalized)) {
                return normalized;
            }
        }
        return seatTypeForPosition(position);
    }

    private String canonicalPosition(String position) {
        if (!StringUtils.hasText(position)) {
            return POSITION_GENERAL;
        }
        String raw = position.trim();
        if (POSITIONS.contains(raw)) {
            return raw;
        }
        if (raw.contains("主管")) {
            return POSITION_MANAGER;
        }
        if (raw.contains("专属") || raw.contains("顾问")) {
            return POSITION_DEDICATED;
        }
        return POSITION_GENERAL;
    }

    private String normalizedRole(String role) {
        return StringUtils.hasText(role) ? role.trim().toLowerCase(Locale.ROOT).replace('-', '_') : "";
    }

    private Optional<Long> parseAdminId(String value) {
        if (!StringUtils.hasText(value)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(value.trim()));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private ApiResult<SupportAgentProfileView> requireProfileCommand(
            Long adminId,
            String idempotencyKey,
            SupportAgentProfileUpdateRequest request) {
        if (adminId == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_REQUIRED");
        }
        if (Boolean.TRUE.equals(request.maxConcurrentUnlimited()) && request.maxConcurrent() != null) {
            return ApiResult.fail(422, "SUPPORT_AGENT_MAX_CONCURRENT_CONFLICT");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_EXPECTED_VERSION_REQUIRED");
        }
        if (StringUtils.hasText(request.position()) && request.position().trim().length() > 64) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_POSITION_TOO_LONG");
        }
        if (!StringUtils.hasText(request.reason()) || request.reason().trim().length() < 8) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        if (request.reason().trim().length() > 200) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REASON_TOO_LONG");
        }
        if (!StringUtils.hasText(request.operator())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "OPERATOR_REQUIRED");
        }
        return null;
    }

    private ApiResult<SupportAgentProfileView> requireSeatAssignmentCommand(
            Long adminId,
            String idempotencyKey,
            SupportAgentSeatAssignmentRequest request) {
        if (adminId == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || !StringUtils.hasText(request.position())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_POSITION_REQUIRED");
        }
        if (Boolean.TRUE.equals(request.maxConcurrentUnlimited()) && request.maxConcurrent() != null) {
            return ApiResult.fail(422, "SUPPORT_AGENT_MAX_CONCURRENT_CONFLICT");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_EXPECTED_VERSION_REQUIRED");
        }
        if (request.position().trim().length() > 64) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_AGENT_POSITION_TOO_LONG");
        }
        if (!StringUtils.hasText(request.reason()) || request.reason().trim().length() < 8) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        if (request.reason().trim().length() > 200) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REASON_TOO_LONG");
        }
        if (!StringUtils.hasText(request.operator())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "OPERATOR_REQUIRED");
        }
        return null;
    }

    private ApiResult<SupportAgentAssignmentView> requireAssignmentCommand(
            Long adminId,
            String idempotencyKey,
            SupportAgentAssignmentRequest request) {
        if (adminId == null || request == null || request.userId() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SUPPORT_ADVISOR_USER_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(request.reason()) || request.reason().trim().length() < 8) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        if (request.reason().trim().length() > 200) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REASON_TOO_LONG");
        }
        if (!StringUtils.hasText(request.operator())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "OPERATOR_REQUIRED");
        }
        return null;
    }

    /** M-7: unknown values used to be dropped silently; they are now rejected (allowed: support, advisor). */
    private static boolean invalidServiceTypes(List<String> serviceTypes) {
        return serviceTypes != null && serviceTypes.stream()
                .anyMatch(value -> !StringUtils.hasText(value) || !SERVICE_TYPES.contains(value.trim().toLowerCase(Locale.ROOT)));
    }

    private List<String> normalizeServiceTypes(List<String> serviceTypes) {
        if (serviceTypes == null) {
            return List.of();
        }
        LinkedHashSet<String> result = serviceTypes.stream()
                .filter(StringUtils::hasText)
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(SERVICE_TYPES::contains)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return new ArrayList<>(result);
    }

    private List<String> normalizeSeatServiceTypes(String seatType, List<String> serviceTypes) {
        List<String> normalized = normalizeServiceTypes(serviceTypes);
        if (SEAT_DEDICATED.equals(seatType)) {
            LinkedHashSet<String> result = new LinkedHashSet<>(normalized);
            result.add("advisor");
            return new ArrayList<>(result);
        }
        return List.of("support");
    }

    private List<Long> normalizeUserIds(List<Long> userIds) {
        if (userIds == null) {
            return List.of();
        }
        return userIds.stream()
                .filter(userId -> userId != null && userId > 0)
                .distinct()
                .toList();
    }

    private List<String> normalizeTags(List<String> tags) {
        if (tags == null) {
            return List.of();
        }
        return tags.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .filter(value -> value.length() <= 24)
                .distinct()
                .limit(10)
                .toList();
    }

    private Integer resolveMaxConcurrent(Integer requested, Boolean unlimited, SupportAgentProfileRecord current) {
        if (Boolean.TRUE.equals(unlimited)) return null;
        if (requested != null) return Math.max(0, Math.min(40, requested));
        return current == null ? null : current.maxConcurrent();
    }

    private long normalizePage(Long pageNum) {
        return pageNum == null || pageNum < 1 ? 1 : pageNum;
    }

    private long normalizeSize(Long pageSize) {
        if (pageSize == null || pageSize < 1) {
            return 10;
        }
        return Math.min(pageSize, 100);
    }

    private String operator(String operator) {
        return StringUtils.hasText(operator) ? operator.trim() : "system";
    }

    private void audit(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(operator(operator))
                .result("SUCCESS")
                .riskLevel("MEDIUM")
                .detail(detail)
                .build());
    }
}
