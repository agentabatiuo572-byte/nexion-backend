package ffdd.opsconsole.platform.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.auth.infrastructure.AdminEntity;
import ffdd.opsconsole.auth.mapper.AdminMapper;
import ffdd.opsconsole.auth.mapper.AdminRoleRelationMapper;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.dto.AdminAccountActionRequest;
import ffdd.opsconsole.platform.dto.AdminAccountCreateRequest;
import ffdd.opsconsole.platform.dto.AdminAccountOverview;
import ffdd.opsconsole.platform.dto.AdminAccountPasswordResetResponse;
import ffdd.opsconsole.platform.dto.AdminAccountProfileUpdateRequest;
import ffdd.opsconsole.platform.dto.AdminAccountRoleUpdateRequest;
import ffdd.opsconsole.platform.dto.AdminAccountSecurityBaselineUpdateRequest;
import ffdd.opsconsole.platform.dto.AdminAccountStatusUpdateRequest;
import ffdd.opsconsole.platform.dto.AdminRbacActionCreateRequest;
import ffdd.opsconsole.platform.dto.AdminRbacGrantUpdateRequest;
import ffdd.opsconsole.platform.dto.PlatformRoleGrantsUpdateRequest;
import ffdd.opsconsole.platform.dto.PlatformRoleUpdateRequest;
import ffdd.opsconsole.platform.dto.AuditCenterOverview;
import ffdd.opsconsole.platform.dto.AuditOperationProposalRequest;
import ffdd.opsconsole.platform.infrastructure.AdminAccountStateEntity;
import ffdd.opsconsole.platform.infrastructure.AdminRbacActionEntity;
import ffdd.opsconsole.platform.infrastructure.AdminRbacGrantEntity;
import ffdd.opsconsole.platform.infrastructure.AdminRoleOptionEntity;
import ffdd.opsconsole.platform.infrastructure.AdminSecurityBaselineEntity;
import ffdd.opsconsole.platform.mapper.AdminAccountOverviewMapper;
import ffdd.opsconsole.platform.mapper.AdminAccountStateMapper;
import ffdd.opsconsole.platform.mapper.AdminRbacActionMapper;
import ffdd.opsconsole.platform.mapper.AdminRbacGrantMapper;
import ffdd.opsconsole.platform.mapper.AdminSecurityBaselineMapper;
import ffdd.opsconsole.platform.mapper.OpsOptionsMapper;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import ffdd.opsconsole.shared.security.AdminSessionRegistry;
import ffdd.opsconsole.shared.security.AdminSessionPolicy;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor
public class OpsAdminAccountService implements ffdd.opsconsole.platform.domain.AuditReplayable {
    private static final List<String> GRANT_OPTIONS = List.of("-", "R", "M", "C");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Logger log = LoggerFactory.getLogger(OpsAdminAccountService.class);
    private static final Pattern ACTION_CODE_PATTERN = Pattern.compile("\\(([A-Za-z][A-Za-z0-9_-]*)\\)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern ADMIN_USERNAME_PATTERN = Pattern.compile("^[a-z0-9._-]{3,32}$");
    private static final Pattern ADMIN_ALIAS_PATTERN = Pattern.compile("[\\p{IsHan}A-Za-z0-9]{1,8}");
    private static final Pattern AUDIT_FROM_ROLE_PATTERN = Pattern.compile("\\\"fromRole\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern AUDIT_TO_ROLE_PATTERN = Pattern.compile("\\\"toRole\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final String PASSWORD_CHANGE_REQUIRED = "PASSWORD_CHANGE_REQUIRED";
    private static final String PASSWORD_ACTIVE = "ACTIVE";
    private static final String TEMP_PASSWORD_CHARS =
            "23456789abcdefghjkmnpqrstuvwxyz";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> SESSION_REVOKE_ROLES = Set.of("super");
    /**
     * 登录锁定基线是 C6 登录风控(auth.risk.*)的只读投影,不是第二套可调阈值。
     *
     * <p>此前 A1 把 "5次 / 15min" 固化进 nx_admin_security_baseline,而 C6 与真实登录拦截
     * (AppUserAuthService.recordFailure)读 auth.risk.* —— 同一件事两个真相:A1 显示
     * 5/15min+15/24h,C6 显示 5/30min+10/24h,运营无法判断哪套在生效。现在 A1 实时派生,
     * 与 C6、与拦截同源;该行恒为只读,改阈值只能去 C6。</p>
     */
    private static final String LOCK_BASELINE_KEY = "lock";
    private static final String LOCK_SHORT_COUNT_KEY = "auth.risk.login_lock_threshold";
    private static final String LOCK_SHORT_MINUTES_KEY = "auth.risk.lock_duration_minutes";
    private static final String LOCK_LONG_COUNT_KEY = "auth.risk.login_long_lock_threshold";
    private static final String LOCK_LONG_HOURS_KEY = "auth.risk.long_lock_duration_hours";
    private static final Map<String, String> ROLE_CODE_TO_KEY = Map.ofEntries(
            Map.entry("SUPER_ADMIN", "super"),
            Map.entry("CONFIG_ADMIN", "config"),
            Map.entry("FINANCE", "finance"),
            Map.entry("RISK", "risk"),
            Map.entry("CONTENT", "content"),
            Map.entry("GROWTH", "growth"),
            Map.entry("SUPPORT", "support"),
            Map.entry("AUDITOR", "audit"));
    private static final Map<String, String> ROLE_KEY_TO_CODE = Map.ofEntries(
            Map.entry("super", "SUPER_ADMIN"),
            Map.entry("config", "CONFIG_ADMIN"),
            Map.entry("finance", "FINANCE"),
            Map.entry("risk", "RISK"),
            Map.entry("content", "CONTENT"),
            Map.entry("growth", "GROWTH"),
            Map.entry("support", "SUPPORT"),
            Map.entry("audit", "AUDITOR"));
    private final AuditLogService auditLogService;
    private final AdminMapper adminMapper;
    private final AdminRoleRelationMapper roleRelationMapper;
    private final OpsOptionsMapper roleMapper;
    private final AdminAccountStateMapper accountStateMapper;
    private final AdminRbacActionMapper rbacActionMapper;
    private final AdminRbacGrantMapper rbacGrantMapper;
    private final AdminSecurityBaselineMapper securityBaselineMapper;
    private final PasswordEncoder passwordEncoder;
    private final AdminSessionRegistry adminSessionRegistry;
    private final AdminPermissionCache permissionCache;
    private final OpsAuditCenterService auditCenterService;
    private final ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper;
    private final OpsPlatformRoleService platformRoleService;
    /** C6 登录风控阈值(auth.risk.*)的唯一权威读取口;A1 锁定基线只是它的只读投影。 */
    private final ffdd.opsconsole.platform.facade.PlatformConfigFacade configFacade;
    private final ffdd.opsconsole.content.application.SupportAdminAvatarService avatars;
    private final ffdd.opsconsole.content.application.SupportGroupService supportGroups;

    @org.springframework.beans.factory.annotation.Autowired
    private AdminAccountOverviewMapper overviewMapper;

    public ApiResult<AdminAccountOverview> overview() {
        var baselines = overviewSecurityBaselines();
        var roles = roleDefinitions();
        var roleKeys = roles.stream().map(AdminAccountOverview.RoleDefinition::key).toList();
        List<AdminAccountOverview.OperatorRecord> operators = overviewOperators(roleKeys);
        int active = (int) operators.stream().filter(operator -> "enabled".equals(operator.status())).count();
        int activeSessions = operators.stream().mapToInt(AdminAccountOverview.OperatorRecord::sessions).sum();
        AdminAccountOverview.AdminAccountStats stats = new AdminAccountOverview.AdminAccountStats(
                operators.size(),
                active,
                operators.size() - active,
                activeSessions,
                effectiveSupers(operators),
                pendingA1OperationTickets());

        return ApiResult.ok(new AdminAccountOverview(
                stats,
                roles,
                operators,
                rbacActions(roleKeys),
                baselines));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> createAccount(
            String idempotencyKey, AdminAccountCreateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "ROLE_ASSIGNMENT_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        String username = normalizeUsername(request.username());
        if (!StringUtils.hasText(username)) {
            return ApiResult.fail(422, StringUtils.hasText(request.username()) ? "USERNAME_INVALID" : "USERNAME_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", username) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (adminByUsername(username).isPresent()) {
            return ApiResult.fail(409, "ADMIN_USERNAME_EXISTS");
        }
        String displayName = normalizeText(request.displayName(), "DISPLAY_NAME_REQUIRED");
        AppDisplayText.requireNoHan("displayName", displayName);
        String email = normalizeOptionalEmail(request.email());
        if (StringUtils.hasText(request.email()) && email == null) {
            return ApiResult.fail(422, "EMAIL_FORMAT_INVALID");
        }
        if (email != null && adminByEmail(email).isPresent()) {
            return ApiResult.fail(409, "ADMIN_EMAIL_EXISTS");
        }
        String role = normalizeRole(request.role() == null ? "support" : request.role());
        if (role == null) {
            return ApiResult.fail(422, "ROLE_INVALID");
        }
        if (governanceRecoveryRequired()) {
            if (!"super".equals(role)) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
            }
            if (!A2ReplayContext.isReplaying()) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_REQUIRES_APPROVAL");
            }
        }
        ffdd.opsconsole.content.application.SupportDefaultAvatarCatalog.gender(request.avatarGender());
        if(Boolean.TRUE.equals(request.useDefaultAvatar()) && (request.avatarAssetId()!=null || !"support".equals(role)))
            return ApiResult.fail(422,"AVATAR_DEFAULT_INTENT_INVALID");
        if (request.alias() != null) {
            var error = checkNewAlias(request.alias());
            if (error != null) return failLike(error);
        }
        String initialPassword = generateTemporaryPassword();
        AdminEntity admin = new AdminEntity();
        admin.setUsername(username);
        admin.setPasswordHash(passwordEncoder.encode(initialPassword));
        admin.setNickname(displayName);
        admin.setAlias((String) request.alias());
        admin.setEmail(email);
        admin.setSuperAdmin("super".equals(role) ? 1 : 0);
        admin.setStatus(1);
        admin.setIsDeleted(0);
        int inserted;
        try {
            inserted = adminMapper.insert(admin);
        } catch (DuplicateKeyException duplicate) {
            return aliasConflict(duplicate);
        }
        if(Boolean.TRUE.equals(request.useDefaultAvatar()) && (inserted!=1 || admin.getId()==null))
            throw new ffdd.opsconsole.shared.exception.BizException(500,"ADMIN_ID_MISSING");
        if (A2ReplayContext.isReplaying() && request.avatarAssetId() != null && (inserted != 1 || admin.getId() == null))
            throw new ffdd.opsconsole.shared.exception.BizException(500, "ADMIN_ID_MISSING");
        Long adminId = admin.getId();
        if (adminId == null) {
            adminId = adminByUsername(admin.getUsername()).map(AdminEntity::getId).orElse(null);
        }
        if (adminId == null) {
            return ApiResult.fail(500, "ADMIN_ID_MISSING");
        }
        syncPrimaryRoleRelation(adminId, role);
        if ("support".equals(role)) {
            supportGroups.accountCreatedService(adminId, idempotencyKey, request.reason());
        }

        String credentialStatus = PASSWORD_CHANGE_REQUIRED;
        accountStateMapper.upsertCreatedState(adminId, credentialStatus);
        if(request.avatarGender()!=null)persistAvatarGender(adminId,request.avatarGender());
        java.util.Map<String,Object> defaultAvatarAudit=java.util.Map.of();
        if(Boolean.TRUE.equals(request.useDefaultAvatar())) {
            if(A2ReplayContext.isReplaying())A2ReplayContext.bindDefaultAvatarTarget(adminId);
            defaultAvatarAudit=avatars.attachDefaultCreated(adminId,request.avatarGender());
        }
        if(request.avatarAssetId()!=null) {
            if(A2ReplayContext.isReplaying()) A2ReplayContext.bindAvatarTarget(adminId,request.avatarAssetId(),true);
            avatars.attach(adminId,request.avatarAssetId());
        }
        String accountId = String.valueOf(adminId);

        AdminAccountOverview.OperatorRecord created = requireOperator(accountId);
        var creationAudit=new java.util.LinkedHashMap<String,Object>(Map.of("username",username,"role",role,"credentialDeliveryStatus",credentialStatus));
        if(created.avatarAssetId()!=null){creationAudit.put("avatarAssetId",created.avatarAssetId());creationAudit.put("avatarVersion",created.avatarVersion());}
        creationAudit.putAll(defaultAvatarAudit);
        if(request.avatarGender()!=null)creationAudit.put("avatarGender",request.avatarGender());
        audit("A1_OPERATOR_CREATED", "A1_ADMIN_ACCOUNT", accountId, request.operator(), request.reason(), idempotencyKey,creationAudit,Boolean.TRUE.equals(request.useDefaultAvatar()));
        return ApiResult.ok(new AdminAccountOverview.OperatorRecord(
                created.id(),
                created.name(),
                created.username(),
                created.email(),
                created.role(),
                created.tfa(),
                created.status(),
                created.lastLogin(),
                created.sessions(),
                created.tfaResetAt(),
                created.credentialDeliveryStatus(),
                created.sessionDetails(),
                created.roleHistory(),
                created.version(),
                initialPassword,created.avatarAssetId(),created.avatarVersion(),created.avatarGender(),created.alias()));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> changeAlias(
            String idempotencyKey, String accountId, ObjectNode fields) {
        Long actorId = A2ReplayContext.authenticatedAdminId();
        if (actorId == null || !A2ReplayContext.hasAuthority("platform_a1_write")
                || !"super".equals(authorizationRole(actorId.toString()))) {
            return ApiResult.fail(403, "ACCOUNT_COMMAND_FORBIDDEN");
        }
        var target = parseAccountId(accountId).map(adminMapper::selectActiveForUpdate).orElse(null);
        if (target == null) return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        String id = target.getId().toString();
        if (lockMapper.countActiveByTarget("A", "account", id) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        var alias = fields.path("alias");
        var expected = fields.path("expectedAlias");
        if (alias.isMissingNode() || alias.isNull() || alias.isTextual() && alias.textValue().isEmpty()) {
            return ApiResult.fail(422, "ADMIN_ALIAS_REQUIRED");
        }
        if (!alias.isTextual() || !ADMIN_ALIAS_PATTERN.matcher(alias.textValue()).matches()
                || !expected.isNull() && (!expected.isTextual() || !ADMIN_ALIAS_PATTERN.matcher(expected.textValue()).matches())) {
            return ApiResult.fail(422, "ADMIN_ALIAS_INVALID");
        }
        if (!Objects.equals(expected.textValue(), target.getAlias())) {
            return ApiResult.fail(409, "ADMIN_ALIAS_STALE");
        }
        String after = alias.textValue();
        if (after.equals(target.getAlias())) return ApiResult.ok(requireOperator(id));
        Long owner = adminMapper.findActiveAliasOwner(after);
        if (owner != null && !target.getId().equals(owner)) return ApiResult.fail(409, "ADMIN_ALIAS_TAKEN");
        try {
            if (adminMapper.updateAlias(target.getId(), after) != 1) return ApiResult.fail(409, "ADMIN_ALIAS_STALE");
        } catch (DuplicateKeyException duplicate) {
            return aliasConflict(duplicate);
        }
        var detail = new LinkedHashMap<String, Object>();
        detail.put("before", target.getAlias());
        detail.put("after", after);
        detail.put("idempotencyKey", idempotencyKey.trim());
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("A1_ACCOUNT_ALIAS_UPDATED").resourceType("A1_ADMIN_ACCOUNT").resourceId(id)
                .actorType("ADMIN").actorId(actorId).result("SUCCESS").riskLevel("HIGH").detail(detail).build());
        return ApiResult.ok(requireOperator(id));
    }

    private ApiResult<Void> checkNewAlias(Object value) {
        if (!(value instanceof String alias) || !ADMIN_ALIAS_PATTERN.matcher(alias).matches()) {
            return ApiResult.fail(422, "ADMIN_ALIAS_INVALID");
        }
        return adminMapper.findActiveAliasOwner(alias) != null ? ApiResult.fail(409, "ADMIN_ALIAS_TAKEN") : null;
    }

    private ApiResult<AdminAccountOverview.OperatorRecord> aliasConflict(DuplicateKeyException duplicate) {
        // Only the alias index can close a pending approval. Other unique keys retain their original handling.
        String message = duplicate.getMostSpecificCause().getMessage();
        if (message != null && (message.endsWith(".uk_admin_active_alias'") || message.endsWith("'uk_admin_active_alias'"))) {
            return ApiResult.fail(409, "ADMIN_ALIAS_TAKEN");
        }
        throw duplicate;
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> updateProfile(
            String idempotencyKey, String accountId, AdminAccountProfileUpdateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "ACCOUNT_PROFILE_UPDATE_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        if (governanceRecoveryRequired()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
        }
        lockAccount(accountId);
        AdminAccountOverview.OperatorRecord current = findOperator(accountId).orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> profileVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (profileVersionCheck != null) {
            return failLike(profileVersionCheck);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", current.id()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }

        String username = normalizeUsername(request.username());
        if (!StringUtils.hasText(username)) {
            return ApiResult.fail(422, StringUtils.hasText(request.username()) ? "USERNAME_INVALID" : "USERNAME_REQUIRED");
        }
        Optional<AdminEntity> usernameOwner = adminByUsername(username);
        if (usernameOwner.isPresent() && !String.valueOf(usernameOwner.get().getId()).equals(current.id())) {
            return ApiResult.fail(409, "ADMIN_USERNAME_EXISTS");
        }
        String displayName = firstText(request.displayName());
        if (!StringUtils.hasText(displayName)) {
            return ApiResult.fail(422, "DISPLAY_NAME_REQUIRED");
        }
        String email = normalizeOptionalEmail(request.email());
        if (StringUtils.hasText(request.email()) && email == null) {
            return ApiResult.fail(422, "EMAIL_FORMAT_INVALID");
        }
        if (email != null) {
            Optional<AdminEntity> emailOwner = adminByEmail(email);
            if (emailOwner.isPresent() && !String.valueOf(emailOwner.get().getId()).equals(current.id())) {
                return ApiResult.fail(409, "ADMIN_EMAIL_EXISTS");
            }
        }

        boolean usernameChanged = !username.equals(current.username());
        boolean displayNameChanged = !displayName.equals(current.name());
        if (displayNameChanged) AppDisplayText.requireNoHan("displayName", displayName);
        boolean emailChanged = !firstText(email).equals(firstText(current.email()));
        ffdd.opsconsole.content.application.SupportDefaultAvatarCatalog.gender(request.avatarGender());
        boolean genderChanged=request.avatarGender()!=null && !request.avatarGender().equals(current.avatarGender());
        boolean avatarChanged = request.avatarAssetId()!=null && !request.avatarAssetId().equals(current.avatarAssetId());
        if (!usernameChanged && !displayNameChanged && !emailChanged && !avatarChanged && !genderChanged) {
            return ApiResult.ok(current);
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }

        Long adminId = parseAccountId(current.id()).orElseThrow();
        if (adminMapper.updateProfileIfVersion(adminId, accountVersionNumber(current.version()), username, displayName, firstText(email)) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        if(genderChanged)persistAvatarGender(adminId,request.avatarGender());
        if(avatarChanged) {
            if(A2ReplayContext.isReplaying()) A2ReplayContext.bindAvatarTarget(adminId,request.avatarAssetId(),false);
            avatars.attach(adminId,request.avatarAssetId());
        }
        if (usernameChanged) {
            adminSessionRegistry.revokeSessions(adminId);
            accountStateMapper.upsertSessionsRevokedAt(adminId, LocalDateTime.now());
        }

        var profileAudit=new java.util.LinkedHashMap<String,Object>(Map.of(
                        "fromUsername", current.username(),
                        "toUsername", username,
                        "fromDisplayName", current.name(),
                        "toDisplayName", displayName,
                        "fromEmail", firstText(current.email()),
                        "toEmail", firstText(email)));
        AdminAccountOverview.OperatorRecord updated = requireOperator(current.id());
        if(genderChanged){profileAudit.put("fromAvatarGender",current.avatarGender());profileAudit.put("toAvatarGender",updated.avatarGender());}
        if(avatarChanged) {
            profileAudit.put("fromAvatarAssetId",current.avatarAssetId());profileAudit.put("toAvatarAssetId",updated.avatarAssetId());
            profileAudit.put("fromAvatarVersion",current.avatarVersion());profileAudit.put("toAvatarVersion",updated.avatarVersion());
        }
        audit("A1_OPERATOR_PROFILE_UPDATED", "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(),idempotencyKey,profileAudit,avatarChanged || genderChanged);
        return ApiResult.ok(updated);
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> changeRole(
            String idempotencyKey, String accountId, AdminAccountRoleUpdateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "ROLE_ASSIGNMENT_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        String nextRole = normalizeRole(request.role());
        if (nextRole == null) {
            return ApiResult.fail(422, "ROLE_INVALID");
        }
        if (governanceRecoveryRequired()) {
            if (!"super".equals(nextRole)) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
            }
            if (!A2ReplayContext.isReplaying()) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_REQUIRES_APPROVAL");
            }
        }
        lockAccount(accountId);
        AdminAccountOverview.OperatorRecord current = findOperator(accountId).orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> roleVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (roleVersionCheck != null) {
            return failLike(roleVersionCheck);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", current.id()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (AdminAccountGovernance.effectiveSuper(current.role(), current.status(), current.tfa())
                && !"super".equals(nextRole)
                && effectiveSupers(operators()) - 1 < minEffectiveSupers()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "MIN_EFFECTIVE_SUPER_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }

        Long adminId = parseAccountId(current.id()).orElseThrow();
        supportGroups.accountChanging(adminId,nextRole,false,idempotencyKey,request.reason());
        if (adminMapper.updateRoleIfVersion(adminId, accountVersionNumber(current.version()), "super".equals(nextRole) ? 1 : 0) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        syncPrimaryRoleRelation(adminId, nextRole);
        supportGroups.accountChanged(adminId,nextRole,false,idempotencyKey,request.reason());
        // 改角色后立即失效该 admin 的 Redis 权限缓存，避免 30min TTL 窗口内仍用旧角色权限
        permissionCache.evict(adminId);

        audit("A1_OPERATOR_ROLE_CHANGED", "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(), idempotencyKey,
                Map.of("fromRole", current.role(), "toRole", nextRole));
        return ApiResult.ok(requireOperator(current.id()));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> updateStatus(
            String idempotencyKey, String accountId, AdminAccountStatusUpdateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "ACCOUNT_STATUS_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        String normalizedAccountId = StringUtils.hasText(accountId) ? accountId.trim() : accountId;
        lockAccount(normalizedAccountId);
        AdminAccountOverview.OperatorRecord current = operators().stream()
                .filter(operator -> operator.id().equals(normalizedAccountId))
                .findFirst()
                .orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> statusVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (statusVersionCheck != null) {
            return failLike(statusVersionCheck);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", current.id()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String nextStatus = normalizeStatus(request.status());
        if (nextStatus == null) {
            return ApiResult.fail(422, "STATUS_INVALID");
        }
        if (governanceRecoveryRequired()) {
            if (!("enabled".equals(nextStatus) && "super".equals(current.role()) && current.tfa())) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
            }
            if (!A2ReplayContext.isReplaying()) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_REQUIRES_APPROVAL");
            }
        }
        if ("disabled".equals(nextStatus)
                && AdminAccountGovernance.effectiveSuper(current.role(), current.status(), current.tfa())
                && effectiveSupers(operators()) - 1 < minEffectiveSupers()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "MIN_EFFECTIVE_SUPER_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }

        Long adminId = parseAccountId(current.id()).orElseThrow();
        long expectedVersion = accountVersionNumber(current.version());
        supportGroups.accountChanging(adminId,null,"disabled".equals(nextStatus),idempotencyKey,request.reason());
        if (adminMapper.updateStatusIfVersion(adminId, expectedVersion, "enabled".equals(nextStatus) ? 1 : 0) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        supportGroups.accountChanged(adminId,null,"disabled".equals(nextStatus),idempotencyKey,request.reason());

        if ("disabled".equals(nextStatus)) {
            adminSessionRegistry.revokeSessions(adminId);
            accountStateMapper.upsertSessionsRevokedAt(adminId, LocalDateTime.now());
        }
        audit("enabled".equals(nextStatus) ? "A1_OPERATOR_ENABLED" : "A1_OPERATOR_DISABLED",
                "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(), idempotencyKey,
                Map.of("fromStatus", current.status(), "toStatus", nextStatus));
        return ApiResult.ok(requireOperator(current.id()));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> deleteAccount(
            String idempotencyKey, String accountId, AdminAccountActionRequest request) {
        return ApiResult.fail(405, "ACCOUNT_DELETE_DISABLED_USE_DISABLE");
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> reset2fa(
            String idempotencyKey, String accountId, AdminAccountActionRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        List<AdminAccountOverview.OperatorRecord> currentOperators = operators();
        ApiResult<Void> authorization = requireSuperAuthorization(currentOperators, "ACCOUNT_2FA_RESET_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        if (governanceRecoveryRequired()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
        }
        lockAccount(accountId);
        AdminAccountOverview.OperatorRecord current = findOperator(accountId).orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> mfaVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (mfaVersionCheck != null) {
            return failLike(mfaVersionCheck);
        }
        if (!current.tfa()) {
            return ApiResult.fail(409, "ADMIN_MFA_NOT_BOUND");
        }
        if (AdminAccountGovernance.effectiveSuper(current.role(), current.status(), current.tfa())
                && effectiveSupers(currentOperators) - 1 < minEffectiveSupers()) {
            return ApiResult.fail(403, "MIN_EFFECTIVE_SUPER_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", current.id()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        Long adminId = parseAccountId(current.id()).orElseThrow();
        if (adminMapper.incrementVersionIfVersion(adminId, accountVersionNumber(current.version())) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        accountStateMapper.upsertTfaResetAt(adminId, LocalDateTime.now());
        adminSessionRegistry.revokeSessions(adminId);
        accountStateMapper.upsertSessionsRevokedAt(adminId, LocalDateTime.now());
        audit("A1_OPERATOR_2FA_RESET", "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(), idempotencyKey,
                Map.of("tfaRequired", true, "sessionsRevoked", true));
        return ApiResult.ok(requireOperator(current.id()));
    }

    @Transactional
    public ApiResult<AdminAccountPasswordResetResponse> resetPassword(
            String idempotencyKey, String accountId, AdminAccountActionRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "ACCOUNT_PASSWORD_RESET_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        if (governanceRecoveryRequired()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
        }
        lockAccount(accountId);
        AdminAccountOverview.OperatorRecord current = findOperator(accountId).orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> passwordVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (passwordVersionCheck != null) {
            return failLike(passwordVersionCheck);
        }

        Long adminId = parseAccountId(current.id()).orElseThrow();
        String temporaryPassword = generateTemporaryPassword();
        if (adminMapper.updatePasswordIfVersion(adminId, accountVersionNumber(current.version()), passwordEncoder.encode(temporaryPassword)) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        adminSessionRegistry.revokeSessions(adminId);
        accountStateMapper.upsertCredentialStatus(adminId, PASSWORD_CHANGE_REQUIRED);

        audit("A1_OPERATOR_PASSWORD_RESET", "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(),
                idempotencyKey, Map.of("credentialDeliveryStatus", PASSWORD_CHANGE_REQUIRED));
        linkA2Proposal(idempotencyKey, "运营账号重置密码(A1)", operatorLabel(current), "已设置",
                "临时密码已生成 / 首登强制改密", request.operator(), currentOperatorRole(), "acct",
                false, false, "超管", request.reason());
        return ApiResult.ok(new AdminAccountPasswordResetResponse(requireOperator(current.id()), temporaryPassword));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> revokeSessions(
            String idempotencyKey, String accountId, AdminAccountActionRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        String normalizedAccountId = StringUtils.hasText(accountId) ? accountId.trim() : accountId;
        lockAccount(normalizedAccountId);
        List<AdminAccountOverview.OperatorRecord> operators = operators();
        AdminAccountOverview.OperatorRecord current = operators.stream()
                .filter(operator -> operator.id().equals(normalizedAccountId))
                .findFirst()
                .orElse(null);
        if (current == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> sessionsVersionCheck = requireAccountVersion(request.expectedVersion(), current.version());
        if (sessionsVersionCheck != null) {
            return failLike(sessionsVersionCheck);
        }
        AdminAccountOverview.OperatorRecord actor = authenticatedOperator(operators).orElse(null);
        ApiResult<Void> authorization = requireSessionRevokeAuthorization(actor, current);
        if (authorization != null) {
            return failLike(authorization);
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "account", current.id()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        LocalDateTime revokedAt = LocalDateTime.now();
        String now = revokedAt.format(ISO);
        Long adminId = parseAccountId(current.id()).orElseThrow();
        if (adminMapper.incrementVersionIfVersion(adminId, accountVersionNumber(current.version())) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        int revoked = adminSessionRegistry.revokeSessions(adminId);
        accountStateMapper.upsertSessionsRevokedAt(adminId, revokedAt);
        audit("A1_OPERATOR_SESSION_REVOKED", "A1_ADMIN_ACCOUNT", current.id(), request.operator(), request.reason(), idempotencyKey,
                Map.of("killedAt", now, "revokedSessions", revoked));
        return ApiResult.ok(requireOperator(current.id()));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.OperatorRecord> revokeSession(
            String idempotencyKey,
            String accountId,
            String sessionId,
            AdminAccountActionRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        if (!StringUtils.hasText(sessionId)) {
            return ApiResult.fail(422, "ADMIN_SESSION_ID_REQUIRED");
        }
        lockAccount(accountId);
        List<AdminAccountOverview.OperatorRecord> operators = operators();
        AdminAccountOverview.OperatorRecord target = operators.stream()
                .filter(operator -> operator.id().equals(accountId))
                .findFirst()
                .orElse(null);
        if (target == null) {
            return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
        }
        ApiResult<Void> sessionVersionCheck = requireAccountVersion(request.expectedVersion(), target.version());
        if (sessionVersionCheck != null) {
            return failLike(sessionVersionCheck);
        }
        ApiResult<Void> authorization = requireSessionRevokeAuthorization(
                authenticatedOperator(operators).orElse(null), target);
        if (authorization != null) {
            return failLike(authorization);
        }
        if (target.sessionDetails().stream().noneMatch(session -> sessionId.trim().equals(session.sessionId()))) {
            return ApiResult.fail(404, "ADMIN_SESSION_NOT_FOUND");
        }
        Long adminId = parseAccountId(target.id()).orElseThrow();
        if (adminMapper.incrementVersionIfVersion(adminId, accountVersionNumber(target.version())) != 1) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        int revoked = adminSessionRegistry.revokeSession(adminId, sessionId.trim());
        if (revoked == 0) {
            // The version increment is a DB write. A vanished Redis session must roll it back,
            // otherwise a failed request would still consume the client's CAS token.
            throw new ffdd.opsconsole.shared.exception.BizException(404, "ADMIN_SESSION_NOT_FOUND");
        }
        LocalDateTime revokedAt = LocalDateTime.now();
        accountStateMapper.upsertSessionsRevokedAt(adminId, revokedAt);
        audit("A1_OPERATOR_SESSION_REVOKED", "A1_ADMIN_ACCOUNT", target.id(), request.operator(), request.reason(),
                idempotencyKey, Map.of("sessionId", sessionId.trim(), "revokedSessions", 1));
        return ApiResult.ok(requireOperator(target.id()));
    }

    @Transactional
    public ApiResult<AdminAccountOverview.SecurityBaseline> updateSecurityBaseline(
            String idempotencyKey, String baselineKey, AdminAccountSecurityBaselineUpdateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "SECURITY_BASELINE_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        if (governanceRecoveryRequired()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ADMIN_GOVERNANCE_RECOVERY_ONLY");
        }
        seedSecurityBaselines();
        String key = normalizeText(baselineKey, "BASELINE_KEY_REQUIRED").toLowerCase(Locale.ROOT);
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("A", "baseline", key) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String value = normalizeText(request.value(), "BASELINE_VALUE_REQUIRED");
        AdminAccountOverview.SecurityBaseline baseline = securityBaseline(key).orElse(null);
        if (baseline == null) {
            return ApiResult.fail(404, "SECURITY_BASELINE_NOT_FOUND");
        }
        if (!StringUtils.hasText(request.expectedValue())) {
            return ApiResult.fail(422, "SECURITY_BASELINE_EXPECTED_VALUE_REQUIRED");
        }
        if (!baseline.value().equals(request.expectedValue().trim())) {
            return ApiResult.fail(409, "SECURITY_BASELINE_STALE");
        }
        if ("session".equals(key)) {
            return ApiResult.fail(422, "SESSION_LIMIT_POLICY_FIXED");
        }
        if (baseline.locked()) {
            return ApiResult.fail(OpsErrorCode.PHASE_PARAM_READONLY.httpStatus(), "SECURITY_BASELINE_LOCKED");
        }
        // lock 行不可达:它恒为派生只读(见 LOCK_BASELINE_KEY),上面已按 SECURITY_BASELINE_LOCKED
        // 拒绝。登录阈值只能改 C6 的 auth.risk.*,这里不再保留第二套校验。
        securityBaselineMapper.upsertValue(key, value);
        audit("A1_SECURITY_BASELINE_CHANGED", "A1_SECURITY_BASELINE", key, request.operator(), request.reason(), idempotencyKey,
                Map.of("value", value));
        return ApiResult.ok(securityBaseline(key).orElseThrow());
    }

    @Transactional
    public ApiResult<AdminAccountOverview.RbacAction> updateRbacGrants(
            String idempotencyKey, String actionId, AdminRbacGrantUpdateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        return ApiResult.fail(409, "RBAC_AUTHORITY_MOVED_TO_A6");
        /* legacy A1 matrix intentionally unreachable; A6 role grants are the sole authority.
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "RBAC_GRANT_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        seedSecurityBaselines();
        AdminAccountOverview.RbacAction action = rbacActions().stream()
                .filter(item -> item.id().equals(actionId))
                .findFirst()
                .orElse(null);
        if (action == null) {
            return ApiResult.fail(404, "RBAC_ACTION_NOT_FOUND");
        }
        List<String> grants = request.grants() == null ? List.of() : request.grants().stream()
                .map(grant -> grant == null ? "" : grant.trim().toUpperCase(Locale.ROOT))
                .toList();
        List<String> roleKeys = roleKeys();
        if (grants.size() != roleKeys.size() || grants.stream().anyMatch(grant -> !GRANT_OPTIONS.contains(grant))) {
            return ApiResult.fail(422, "RBAC_GRANT_INVALID");
        }
        int auditIndex = roleKeys.indexOf("audit");
        if (auditIndex >= 0 && !"audit_export".equals(action.id()) && List.of("M", "C").contains(grants.get(auditIndex))) {
            return ApiResult.fail(422, "AUDIT_ROLE_WRITE_FORBIDDEN");
        }
        int superIndex = roleKeys.indexOf("super");
        if ("operator_governance".equals(action.id()) && (superIndex < 0 || !"M".equals(grants.get(superIndex)))) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "OPERATOR_GOVERNANCE_SUPER_GRANT_REQUIRED");
        }
        if ("资金".equals(action.domainGroup()) && writes(grants, roleKeys, "growth", "content", "support")) {
            return ApiResult.fail(422, "FUND_DOMAIN_WRITE_FORBIDDEN");
        }
        if ("用户/风控".equals(action.domainGroup()) && writes(grants, roleKeys, "finance", "growth", "content")) {
            return ApiResult.fail(422, "RISK_DOMAIN_WRITE_FORBIDDEN");
        }

        for (int index = 0; index < roleKeys.size(); index++) {
            rbacGrantMapper.upsertGrant(action.id(), roleKeys.get(index), grants.get(index));
        }
        audit("A1_RBAC_GRANT_CHANGED", "A1_RBAC_ACTION", action.id(), request.operator(), request.reason(), idempotencyKey,
                Map.of("grants", grants));
        linkA2Proposal(idempotencyKey, "RBAC 授权调整(A1)", action.action(), String.join("/", action.grants()),
                String.join("/", grants), request.operator(), currentOperatorRole(), "param", false, false,
                "超管", request.reason());
        return ApiResult.ok(rbacAction(action.id()).orElseThrow());
        */
    }

    @Transactional
    public ApiResult<AdminAccountOverview.RbacAction> registerRbacAction(
            String idempotencyKey, AdminRbacActionCreateRequest request) {
        ApiResult<Void> mutation = requireMutation(
                idempotencyKey,
                request == null ? null : request.reason(),
                request == null ? null : request.operator());
        if (mutation != null) {
            return failLike(mutation);
        }
        return ApiResult.fail(409, "RBAC_AUTHORITY_MOVED_TO_A6");
        /* legacy action registration intentionally unreachable; permissions come from the A8 dictionary.
        ApiResult<Void> authorization = requireSuperAuthorization(operators(), "RBAC_ACTION_FORBIDDEN");
        if (authorization != null) {
            return failLike(authorization);
        }
        seedSecurityBaselines();
        String action = normalizeText(request.action(), "RBAC_ACTION_REQUIRED");
        String domainGroup = normalizeDomainGroup(request.domainGroup());
        String actionId = uniqueActionId(slugFor(action));
        rbacActionMapper.upsertAction(actionId, action, domainGroup, (rbacActions().size() + 1) * 10);
        for (String role : roleKeys()) {
            rbacGrantMapper.upsertGrant(actionId, role, defaultGrant(role));
        }
        audit("A1_RBAC_ACTION_REGISTERED", "A1_RBAC_ACTION", actionId, request.operator(), request.reason(), idempotencyKey,
                Map.of("action", action, "domainGroup", domainGroup));
        AdminAccountOverview.RbacAction created = rbacAction(actionId).orElseThrow();
        linkA2Proposal(idempotencyKey, "RBAC 动作登记(A1)", created.action(), "—", domainGroup,
                request.operator(), currentOperatorRole(), "param", false, false, "超管", request.reason());
        return ApiResult.ok(created);
        */
    }

    private int pendingA1OperationTickets() {
        return auditCenterService.pendingA1OperationCount();
    }

    /**
     * 幂等 seed 安全基线默认值:仅当行缺席时插入,绝不覆盖管理员已调整的阈值。
     *
     * <p>值字符串格式对齐前端 a1-accounts.tsx 的正则提取:
     * session 行 "60min / unlimited"，有效操作滑动续期，无绝对上限。
     * lock 行只 seed 一个占位壳,真实值由 {@link #securityBaseline(AdminSecurityBaselineEntity)}
     * 从 auth.risk.* 实时派生 —— 见 {@link #LOCK_BASELINE_KEY} 的说明。</p>
     */
    private void seedSecurityBaselines() {
        seedSessionBaseline();
        seedDerivedLockBaseline(lockSettings());
    }

    private void seedSessionBaseline() {
        seedBaselineIfAbsent("session", "会话基线",
                AdminSessionPolicy.BASELINE_DESCRIPTION,
                AdminSessionPolicy.BASELINE_VALUE, 1, 10);
    }

    /**
     * 锁定基线是派生行:存量里那条历史固定串("5次 / 15min")会与 C6 漂移,必须收敛到
     * auth.risk.* 的当前值。该行恒 locked,运营改不了,所以重写不会覆盖任何人工调整。
     */
    private void seedDerivedLockBaseline(Map<String, String> settings) {
        String value = lockBaselineValue(settings);
        String description = lockBaselineDescription(settings);
        AdminSecurityBaselineEntity row = securityBaselineMapper.selectActiveByKey(LOCK_BASELINE_KEY);
        if (row == null) {
            securityBaselineMapper.upsertBaseline(LOCK_BASELINE_KEY, "登录锁定基线", description, value, 1, 20);
            return;
        }
        if (!value.equals(row.getBaselineValue()) || !description.equals(row.getDescription())) {
            securityBaselineMapper.upsertBaseline(LOCK_BASELINE_KEY, "登录锁定基线", description, value, 1, 20);
        }
    }

    /**
     * A1 锁定基线值 = 短锁(次数/时长) + 长锁(次数/时长),全部取自 C6 现网生效值。
     *
     * <p>格式必须是 {@code 5次 / 15min + 10次 / 24h}:前端 a1-accounts.tsx:232-240 用
     * /(\d+)\s*(?:times|次)/、/\/\s*(\d+)\s*min/、/\+\s*(\d+)\s*(?:times|次)/、
     * /\+\s*\d+\s*(?:times|次)\s*\/\s*(\d+)\s*h/ 四个正则分别提取四个数字,
     * 少任何一段都会让对应行显示为 "—"。</p>
     */
    private String lockBaselineValue(Map<String, String> settings) {
        return lockBaselineCount(settings, LOCK_SHORT_COUNT_KEY, 5) + "次 / "
                + lockBaselineCount(settings, LOCK_SHORT_MINUTES_KEY, 15) + "min + "
                + lockBaselineCount(settings, LOCK_LONG_COUNT_KEY, 10) + "次 / "
                + lockBaselineCount(settings, LOCK_LONG_HOURS_KEY, 24) + "h";
    }

    private String lockBaselineDescription(Map<String, String> settings) {
        return "登录失败 " + lockBaselineCount(settings, LOCK_SHORT_COUNT_KEY, 5) + " 次短锁 "
                + lockBaselineCount(settings, LOCK_SHORT_MINUTES_KEY, 15) + " 分钟;累计失败 "
                + lockBaselineCount(settings, LOCK_LONG_COUNT_KEY, 10) + " 次升级长锁 "
                + lockBaselineCount(settings, LOCK_LONG_HOURS_KEY, 24) + " 小时。"
                + "阈值由 C6 登录风控(auth.risk.*)统一配置,此处仅展示当前生效值。";
    }

    private Map<String, String> lockSettings() {
        if (configFacade == null) return Map.of();
        try {
            return configFacade.activeValuesByKeys(List.of(
                    LOCK_SHORT_COUNT_KEY, LOCK_SHORT_MINUTES_KEY, LOCK_LONG_COUNT_KEY, LOCK_LONG_HOURS_KEY));
        } catch (RuntimeException unavailable) {
            log.warn("A1 login lock thresholds unavailable, using existing defaults", unavailable);
            return Map.of();
        }
    }

    private int lockBaselineCount(Map<String, String> settings, String configKey, int fallback) {
        try {
            return Optional.ofNullable(settings.get(configKey))
                    .filter(StringUtils::hasText)
                    .map(String::trim)
                    .map(Integer::parseInt)
                    .filter(value -> value > 0)
                    .orElse(fallback);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private void seedBaselineIfAbsent(String key, String label, String description, String value, int locked, int sortOrder) {
        if (securityBaselineMapper.selectActiveByKey(key) == null) {
            securityBaselineMapper.upsertBaseline(key, label, description, value, locked, sortOrder);
        }
    }

    private void linkA2Proposal(
            String idempotencyKey,
            String action,
            String objectText,
            String beforeValue,
            String afterValue,
            String operator,
            String operatorRole,
            String type,
            boolean amplifies,
            boolean sos,
            String roleGate,
            String reason) {
        // 事后台账:主操作已即时执行(单人确认,CLAUDE.md 双签已取消),
        // A2 仅作"已执行留痕"(approved 票);留痕失败不回滚主操作(降级为日志,
        // 避免事后记录反噬已生效的业务变更)。
        try {
            ApiResult<AuditCenterOverview.AuditOperationTicket> result = auditCenterService.recordExecuted(
                    idempotencyKey.trim() + "-a2",
                    new AuditOperationProposalRequest(
                            action,
                            objectText,
                            beforeValue,
                            afterValue,
                            operator,
                            operatorRole,
                            type,
                            amplifies,
                            sos,
                            roleGate,
                            reason,
                            "A1",
                            null,
                            null,
                            null));
            if (result == null || result.getCode() != 0) {
                String message = result == null ? "null result" : result.getMessage();
                log.warn("A2 executed-ticket recording failed for [{}] (main op already committed): {}", action, message);
            }
        } catch (RuntimeException ex) {
            log.warn("A2 executed-ticket recording threw for [{}] (main op already committed): {}", action, ex.getMessage());
        }
    }

    private String currentOperatorRole() {
        return currentOperator()
                .map(AdminAccountOverview.OperatorRecord::role)
                .orElse("super");
    }

    public Optional<AdminAccountOverview.OperatorRecord> currentOperator() {
        return authenticatedOperator(operators());
    }

    // Support identity reads must not initialize unrelated account-management tables.
    public List<AdminAccountOverview.OperatorRecord> operatorsForSupport() {
        return operators();
    }

    /** Replay is a read of privileged command results, so current authorization still applies. */
    public String commandActor(String scope,String target,Object request) {
        var actor=currentOperator().orElseThrow(()->new ffdd.opsconsole.shared.exception.BizException(403,"ACCOUNT_COMMAND_FORBIDDEN"));
        if(!"enabled".equals(actor.status()))throw new ffdd.opsconsole.shared.exception.BizException(403,"ACCOUNT_COMMAND_FORBIDDEN");
        if(java.util.Set.of("ACCOUNT_SESSIONS_REVOKE","ACCOUNT_SESSION_REVOKE").contains(scope)) {
            String accountId=target.split(":",2)[0];var account=findOperator(accountId).orElseThrow(()->new ffdd.opsconsole.shared.exception.BizException(404,"ACCOUNT_NOT_FOUND"));
            var denied=requireSessionRevokeAuthorization(actor,account);
            if(denied!=null)throw new ffdd.opsconsole.shared.exception.BizException(denied.getCode(),denied.getMessage());
        }else if(!"super".equals(actor.role()))throw new ffdd.opsconsole.shared.exception.BizException(403,"ACCOUNT_COMMAND_FORBIDDEN");
        if ("ACCOUNT_ALIAS".equals(scope)) return actor.id();
        if(java.util.Set.of("ACCOUNT_PROFILE","ACCOUNT_2FA_RESET","ACCOUNT_PASSWORD_RESET","SECURITY_BASELINE").contains(scope) && governanceRecoveryRequired())
            throw new ffdd.opsconsole.shared.exception.BizException(403,"ADMIN_GOVERNANCE_RECOVERY_ONLY");
        if(governanceRecoveryRequired()) {
            boolean denied=request instanceof AdminAccountCreateRequest create && !"super".equals(normalizeRole(create.role()))
                || request instanceof AdminAccountRoleUpdateRequest role && !"super".equals(normalizeRole(role.role()));
            if(request instanceof AdminAccountStatusUpdateRequest status) {
                var account=findOperator(target).orElseThrow(()->new ffdd.opsconsole.shared.exception.BizException(404,"ACCOUNT_NOT_FOUND"));
                denied=!"enabled".equals(normalizeStatus(status.status())) || !"super".equals(account.role()) || !account.tfa();
            }
            if(denied)throw new ffdd.opsconsole.shared.exception.BizException(403,"ADMIN_GOVERNANCE_RECOVERY_ONLY");
        }
        return actor.id();
    }

    private String operatorLabel(AdminAccountOverview.OperatorRecord operator) {
        String name = firstText(operator.name(), operator.username(), operator.email(), "管理员");
        if (StringUtils.hasText(operator.username()) && !operator.username().equals(name)) {
            return name + " · " + operator.username();
        }
        return name;
    }

    private List<AdminAccountOverview.RoleDefinition> roleDefinitions() {
        return roleRows().stream()
                .map(this::roleDefinition)
                .toList();
    }

    private AdminAccountOverview.RoleDefinition roleDefinition(AdminRoleOptionEntity row) {
        String role = roleKey(row.getRoleCode());
        return new AdminAccountOverview.RoleDefinition(
                role,
                firstText(row.getRoleName(), role),
                defaultRoleAvatar(role),
                defaultRoleColor(role),
                defaultRoleDescription(role),
                defaultRoleScope(role));
    }

    private List<AdminRoleOptionEntity> roleRows() {
        List<AdminRoleOptionEntity> rows = roleMapper.selectList(new LambdaQueryWrapper<AdminRoleOptionEntity>()
                .eq(AdminRoleOptionEntity::getStatus, 1)
                .eq(AdminRoleOptionEntity::getIsDeleted, 0)
                .orderByAsc(AdminRoleOptionEntity::getId));
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(row -> row != null && StringUtils.hasText(row.getRoleCode()))
                .toList();
    }

    private List<AdminAccountOverview.OperatorRecord> overviewOperators(List<String> roles) {
        if (overviewMapper == null) return operators();
        var accounts = overviewMapper.accounts();
        if (accounts.isEmpty()) return List.of();
        Map<String, List<AuditLogRecord>> histories = overviewRoleHistory(accounts);
        var directory = AdminIdentities.fromAccounts(accounts);
        return accounts.stream().map(admin -> {
            String role = Optional.ofNullable(admin.getRoleCode()).map(this::roleKey)
                    .filter(roles::contains).orElseGet(() -> defaultRole(admin, roles));
            var history = histories.getOrDefault(String.valueOf(admin.getId()), List.of());
            return operatorRecord(admin, admin.getState(), role, roleHistory(history, role, directory));
        }).toList();
    }

    private Map<String, List<AuditLogRecord>> overviewRoleHistory(List<AdminAccountOverviewMapper.AccountRow> accounts) {
        try {
            return overviewMapper.roleHistory(accounts.stream().map(admin -> String.valueOf(admin.getId())).toList())
                    .stream().collect(Collectors.groupingBy(AuditLogRecord::getResourceId));
        } catch (RuntimeException unavailable) {
            log.warn("A1 role history unavailable for account overview", unavailable);
            return Map.of();
        }
    }

    private List<AdminAccountOverview.OperatorRecord> operators() {
        List<AdminEntity> admins = adminRows();
        var directory = AdminIdentities.fromAccounts(admins);
        return admins.stream()
                .map(admin -> operatorRecord(admin, directory))
                .sorted(Comparator.comparing(record -> parseAccountId(record.id()).orElse(Long.MAX_VALUE)))
                .toList();
    }

    private AdminAccountOverview.OperatorRecord operatorRecord(AdminEntity admin, AdminIdentities.Directory directory) {
        String id = String.valueOf(admin.getId());
        AdminAccountStateEntity state = accountStateMapper.selectActiveByAdminId(admin.getId());
        String role = roleFromRelation(admin.getId()).orElseGet(() -> defaultRole(admin));
        return operatorRecord(admin, state, role, roleHistory(id, role, directory));
    }

    private AdminAccountOverview.OperatorRecord operatorRecord(AdminEntity admin, AdminAccountStateEntity state,
            String role, List<AdminAccountOverview.RoleHistoryRecord> history) {
        String id = String.valueOf(admin.getId());
        boolean enabled = Integer.valueOf(1).equals(admin.getStatus());
        List<AdminSessionRegistry.SessionView> activeSessionRows = enabled
                ? Optional.ofNullable(adminSessionRegistry.activeSessions(admin.getId())).orElse(List.of())
                : List.of();
        int sessions = enabled ? adminSessionRegistry.countActiveSessions(admin.getId()) : 0;
        return new AdminAccountOverview.OperatorRecord(
                id,
                firstText(admin.getNickname(), admin.getUsername(), id),
                firstText(admin.getUsername()),
                StringUtils.hasText(admin.getEmail()) ? admin.getEmail().trim() : "",
                role,
                AdminAccountGovernance.mfaBound(state),
                enabled ? "enabled" : "disabled",
                state != null && state.getLastLoginAt() != null
                        ? state.getLastLoginAt().format(ISO)
                        : "",
                sessions,
                state != null && state.getTfaResetAt() != null ? state.getTfaResetAt().format(ISO) : null,
                firstText(state == null ? null : state.getCredentialDeliveryStatus(), "ACTIVE"),
                activeSessionRows.stream().map(session -> new AdminAccountOverview.SessionRecord(
                        session.sessionId(), session.ipAddress(), session.device(), session.issuedAt(), session.lastSeenAt()))
                        .toList(),
                history,
                accountVersion(admin, state),
                null,state==null?null:state.getAvatarAssetId(),state==null || state.getAvatarVersion()==null?0L:state.getAvatarVersion(),
                state==null?null:state.getAvatarGender(), admin.getAlias());
    }

    private String accountVersion(AdminEntity admin, AdminAccountStateEntity state) {
        return String.valueOf(admin.getVersion() == null ? 0L : admin.getVersion());
    }

    private long accountVersionNumber(String version) {
        try {
            return Long.parseLong(version);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("ACCOUNT_VERSION_CORRUPT", ex);
        }
    }

    private void lockAccount(String accountId) {
        parseAccountId(accountId).ifPresent(adminMapper::selectActiveForUpdate);
    }

    private ApiResult<Void> requireAccountVersion(String expectedVersion, String currentVersion) {
        if (!StringUtils.hasText(expectedVersion)) {
            return ApiResult.fail(422, "ACCOUNT_EXPECTED_VERSION_REQUIRED");
        }
        if (!expectedVersion.trim().equals(currentVersion)) {
            return ApiResult.fail(409, "ACCOUNT_VERSION_STALE");
        }
        return null;
    }

    private List<AdminAccountOverview.RoleHistoryRecord> roleHistory(String accountId, String currentRole,
            AdminIdentities.Directory directory) {
        try {
            AuditLogQueryRequest query = new AuditLogQueryRequest();
            query.setAction("A1_OPERATOR_ROLE_CHANGED");
            query.setResourceType("A1_ADMIN_ACCOUNT");
            query.setResourceId(accountId);
            query.setLimit(20);
            return roleHistory(auditLogService.list(query), currentRole, directory);
        } catch (RuntimeException ex) {
            log.warn("A1 role history unavailable for accountId={}", accountId, ex);
            return roleHistory(List.of(), currentRole, directory);
        }
    }

    private List<AdminAccountOverview.RoleHistoryRecord> roleHistory(List<AuditLogRecord> records, String currentRole,
            AdminIdentities.Directory directory) {
        List<AdminAccountOverview.RoleHistoryRecord> history = (records == null ? List.<AuditLogRecord>of() : records)
                .stream()
                .map(record -> new AdminAccountOverview.RoleHistoryRecord(
                        auditRole(record.getDetailJson(), AUDIT_FROM_ROLE_PATTERN),
                        auditRole(record.getDetailJson(), AUDIT_TO_ROLE_PATTERN),
                        record.getCreatedAt() == null ? "" : record.getCreatedAt().format(ISO),
                        firstText(record.getActorUsername(), record.getActorId() == null ? null : String.valueOf(record.getActorId()), "system"),
                        "AUDIT", "ADMIN".equals(record.getActorType())
                                ? directory.resolveActor(record.getActorId(), record.getActorUsername(), record.getCreatedAt()) : null))
                .filter(record -> StringUtils.hasText(record.toRole()))
                .toList();
        if (!history.isEmpty()) {
            return history;
        }
        return List.of(new AdminAccountOverview.RoleHistoryRecord(
                "", currentRole, "", "system", "CURRENT_ASSIGNMENT"));
    }

    private String auditRole(String detailJson, Pattern pattern) {
        if (!StringUtils.hasText(detailJson)) {
            return "";
        }
        Matcher matcher = pattern.matcher(detailJson);
        return matcher.find() ? roleKey(matcher.group(1)) : "";
    }

    private List<AdminAccountOverview.RbacAction> rbacActions() {
        return rbacActions(roleKeys());
    }

    private List<AdminAccountOverview.RbacAction> rbacActions(List<String> roles) {
        List<AdminRbacActionEntity> actionRows = rbacActionMapper.selectList(new LambdaQueryWrapper<AdminRbacActionEntity>()
                .eq(AdminRbacActionEntity::getStatus, 1)
                .eq(AdminRbacActionEntity::getIsDeleted, 0)
                .orderByAsc(AdminRbacActionEntity::getSortOrder)
                .orderByAsc(AdminRbacActionEntity::getId));
        if (actionRows == null || actionRows.isEmpty()) {
            return List.of();
        }
        actionRows = actionRows.stream()
                .filter(row -> row != null && StringUtils.hasText(row.getActionId()))
                .toList();
        if (actionRows.isEmpty()) {
            return List.of();
        }
        List<String> actionIds = actionRows.stream()
                .map(AdminRbacActionEntity::getActionId)
                .toList();
        List<AdminRbacGrantEntity> grantRows = rbacGrantMapper.selectList(new LambdaQueryWrapper<AdminRbacGrantEntity>()
                .in(AdminRbacGrantEntity::getActionId, actionIds)
                .eq(AdminRbacGrantEntity::getStatus, 1)
                .eq(AdminRbacGrantEntity::getIsDeleted, 0));
        Map<String, Map<String, String>> grantMap = (grantRows == null ? List.<AdminRbacGrantEntity>of() : grantRows).stream()
                .filter(row -> StringUtils.hasText(row.getActionId())
                        && StringUtils.hasText(row.getRoleKey())
                        && StringUtils.hasText(row.getGrantValue()))
                .collect(Collectors.groupingBy(
                        AdminRbacGrantEntity::getActionId,
                        LinkedHashMap::new,
                        Collectors.toMap(
                                row -> roleKey(row.getRoleKey()),
                                AdminRbacGrantEntity::getGrantValue,
                                (left, right) -> right,
                                LinkedHashMap::new)));
        return actionRows.stream()
                .map(row -> rbacAction(row, roles, grantMap.getOrDefault(row.getActionId(), Map.of())))
                .toList();
    }

    private Optional<AdminAccountOverview.RbacAction> rbacAction(String actionId) {
        return rbacActions().stream().filter(action -> action.id().equals(actionId)).findFirst();
    }

    private AdminAccountOverview.RbacAction rbacAction(
            AdminRbacActionEntity action,
            List<String> roleKeys,
            Map<String, String> grantsByRole) {
        List<String> grants = roleKeys.stream()
                .map(role -> normalizedGrant(grantsByRole.get(role), defaultGrant(role)))
                .toList();
        return new AdminAccountOverview.RbacAction(
                action.getActionId(),
                action.getActionName(),
                action.getDomainGroup(),
                grants);
    }

    private String normalizedGrant(String grant, String fallback) {
        String normalized = StringUtils.hasText(grant) ? grant.trim().toUpperCase(Locale.ROOT) : fallback;
        return GRANT_OPTIONS.contains(normalized) ? normalized : fallback;
    }

    private List<AdminSecurityBaselineEntity> activeSecurityBaselines() {
        return securityBaselineMapper.selectList(
                new LambdaQueryWrapper<AdminSecurityBaselineEntity>()
                        .eq(AdminSecurityBaselineEntity::getStatus, 1)
                        .eq(AdminSecurityBaselineEntity::getIsDeleted, 0)
                        .orderByAsc(AdminSecurityBaselineEntity::getSortOrder)
                        .orderByAsc(AdminSecurityBaselineEntity::getId));
    }

    private List<AdminAccountOverview.SecurityBaseline> overviewSecurityBaselines() {
        var rows = activeSecurityBaselines();
        boolean sessionPresent = rows.stream().anyMatch(row -> "session".equals(row.getBaselineKey()));
        if (!sessionPresent) seedSessionBaseline();
        var lockSettings = lockSettings();
        boolean lockCurrent = rows.stream().anyMatch(row -> LOCK_BASELINE_KEY.equals(row.getBaselineKey())
                && lockBaselineValue(lockSettings).equals(row.getBaselineValue())
                && lockBaselineDescription(lockSettings).equals(row.getDescription()));
        if (!lockCurrent) seedDerivedLockBaseline(lockSettings);
        if (!sessionPresent || !lockCurrent) rows = activeSecurityBaselines();
        return rows.stream()
                .filter(row -> row != null && StringUtils.hasText(row.getBaselineKey()))
                .map(row -> securityBaseline(row, lockSettings))
                .toList();
    }

    private Optional<AdminAccountOverview.SecurityBaseline> securityBaseline(String key) {
        if (!StringUtils.hasText(key)) {
            return Optional.empty();
        }
        return Optional.ofNullable(securityBaselineMapper.selectActiveByKey(key.trim().toLowerCase(Locale.ROOT)))
                .map(this::securityBaseline);
    }

    private AdminAccountOverview.SecurityBaseline securityBaseline(AdminSecurityBaselineEntity row) {
        return securityBaseline(row, LOCK_BASELINE_KEY.equals(roleKey(row.getBaselineKey())) ? lockSettings() : Map.of());
    }

    private AdminAccountOverview.SecurityBaseline securityBaseline(AdminSecurityBaselineEntity row, Map<String, String> settings) {
        boolean derivedLock = LOCK_BASELINE_KEY.equals(roleKey(row.getBaselineKey()));
        boolean session = "session".equals(roleKey(row.getBaselineKey()));
        boolean idleDisabled = session && adminSessionRegistry.isIdleDisabled();
        return new AdminAccountOverview.SecurityBaseline(
                roleKey(row.getBaselineKey()),
                firstText(row.getLabel(), row.getBaselineKey()),
                derivedLock ? lockBaselineDescription(settings) : idleDisabled
                        ? "后台闲置自动登出已停用；会话由主动登出或撤销结束，无绝对登录时限。"
                        : session ? AdminSessionPolicy.BASELINE_DESCRIPTION : firstText(row.getDescription()),
                derivedLock ? lockBaselineValue(settings) : idleDisabled ? "disabled / unlimited"
                        : session ? AdminSessionPolicy.BASELINE_VALUE : firstText(row.getBaselineValue()),
                derivedLock || session || Integer.valueOf(1).equals(row.getLocked()));
    }

    private AdminAccountOverview.OperatorRecord requireOperator(String accountId) {
        return findOperator(accountId).orElseThrow();
    }

    private Optional<AdminAccountOverview.OperatorRecord> findOperator(String accountId) {
        if (!StringUtils.hasText(accountId)) {
            return Optional.empty();
        }
        String normalized = accountId.trim();
        if (parseAccountId(normalized).isEmpty()) {
            return Optional.empty();
        }
        return operators().stream()
                .filter(operator -> operator.id().equals(normalized))
                .findFirst();
    }

    private Optional<AdminAccountOverview.OperatorRecord> authenticatedOperator(
            List<AdminAccountOverview.OperatorRecord> operators) {
        return authenticatedAdminId()
                .flatMap(adminId -> operators.stream()
                        .filter(operator -> operator.id().equals(String.valueOf(adminId)))
                        .findFirst());
    }

    private Optional<Long> authenticatedAdminId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null) {
            return Optional.empty();
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof Long adminId) {
            return Optional.of(adminId);
        }
        return parseAccountId(String.valueOf(principal));
    }

    private ApiResult<Void> requireSessionRevokeAuthorization(
            AdminAccountOverview.OperatorRecord actor, AdminAccountOverview.OperatorRecord target) {
        return requireSessionRevokeAuthorization(actor == null ? null : actor.id(), actor == null ? null : actor.role(),
                target.id(), target.role());
    }

    private ApiResult<Void> requireSessionRevokeAuthorization(String actorId, String actorRole, String targetId, String targetRole) {
        if (actorId == null) return ApiResult.fail(403, "FORCE_LOGOUT_ROLE_FORBIDDEN");
        if (actorId.equals(targetId)) return ApiResult.fail(403, "FORCE_LOGOUT_SELF_FORBIDDEN");
        if (!SESSION_REVOKE_ROLES.contains(actorRole)) return ApiResult.fail(403, "FORCE_LOGOUT_ROLE_FORBIDDEN");
        if ("super".equals(targetRole)) return ApiResult.fail(403, "FORCE_LOGOUT_SUPER_TARGET_FORBIDDEN");
        return null;
    }

    private ApiResult<Void> requireRoleAssignmentAuthorization(
            String targetRole,
            List<AdminAccountOverview.OperatorRecord> operators) {
        return requireRoleAssignmentAuthorization(targetRole, null, operators);
    }

    private ApiResult<Void> requireRoleAssignmentAuthorization(
            String targetRole,
            AdminAccountOverview.OperatorRecord target,
            List<AdminAccountOverview.OperatorRecord> operators) {
        AdminAccountOverview.OperatorRecord actor = authenticatedOperator(operators).orElse(null);
        if (actor == null) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ROLE_ASSIGNMENT_FORBIDDEN");
        }
        if ("super".equals(actor.role())) {
            return null;
        }
        return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "ROLE_ASSIGNMENT_FORBIDDEN");
    }

    private ApiResult<Void> requireSuperAuthorization(
            List<AdminAccountOverview.OperatorRecord> operators,
            String message) {
        return requireSuperAuthorization(authenticatedOperator(operators).map(AdminAccountOverview.OperatorRecord::role).orElse(null), message);
    }

    private ApiResult<Void> requireSuperAuthorization(String actorRole, String message) {
        return "super".equals(actorRole) ? null : ApiResult.fail(403, message);
    }

    private void persistAvatarGender(Long adminId,String gender) {
        int initialized=accountStateMapper.initializeMissingAvatarState(adminId);
        if(initialized<0 || initialized>1 || accountStateMapper.updateAvatarGender(adminId,gender)!=1)
            throw new ffdd.opsconsole.shared.exception.BizException(500,"AVATAR_GENDER_WRITE_FAILED");
    }

    private void audit(String action,String resourceType,String resourceId,String operator,
            String reason,String idempotencyKey,Map<String,Object> extraDetail) {
        audit(action,resourceType,resourceId,operator,reason,idempotencyKey,extraDetail,false);
    }

    private void audit(
            String action,
            String resourceType,
            String resourceId,
            String operator,
            String reason,
            String idempotencyKey,
            Map<String, Object> extraDetail,boolean required) {
        Map<String, Object> detail = new LinkedHashMap<>(extraDetail);
        detail.put("reason", reason.trim());
        detail.put("idempotencyKey", idempotencyKey.trim());
        var write=AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .actorType("ADMIN")
                .actorUsername(operator.trim())
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build();
        if(required)auditLogService.recordRequired(write);else auditLogService.record(write);
    }

    private ApiResult<Void> requireMutation(String idempotencyKey, String reason, String operator) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(
                    OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(),
                    OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason)) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        if (!StringUtils.hasText(operator)) {
            return ApiResult.fail(422, "OPERATOR_REQUIRED");
        }
        return null;
    }

    private <T> ApiResult<T> failLike(ApiResult<Void> result) {
        return ApiResult.fail(result.getCode(), result.getMessage());
    }

    private List<AdminEntity> adminRows() {
        List<AdminEntity> rows = adminMapper.selectList(new LambdaQueryWrapper<AdminEntity>()
                .eq(AdminEntity::getIsDeleted, 0)
                .orderByAsc(AdminEntity::getId));
        return rows == null ? List.of() : rows;
    }

    private Optional<AdminEntity> adminByEmail(String email) {
        return Optional.ofNullable(adminMapper.selectOne(new LambdaQueryWrapper<AdminEntity>()
                .eq(AdminEntity::getEmail, email)
                .eq(AdminEntity::getIsDeleted, 0)
                .last("LIMIT 1")));
    }

    private Optional<AdminEntity> adminByUsername(String username) {
        return Optional.ofNullable(adminMapper.selectOne(new LambdaQueryWrapper<AdminEntity>()
                .eq(AdminEntity::getUsername, username)
                .eq(AdminEntity::getIsDeleted, 0)
                .last("LIMIT 1")));
    }

    private String normalizeUsername(String username) {
        if (!StringUtils.hasText(username)) {
            return null;
        }
        String normalized = username.trim().toLowerCase(Locale.ROOT);
        return ADMIN_USERNAME_PATTERN.matcher(normalized).matches() ? normalized : null;
    }

    private String normalizeOptionalEmail(String email) {
        if (!StringUtils.hasText(email)) {
            return null;
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        return validEmail(normalized) ? normalized : null;
    }

    private boolean validEmail(String email) {
        return StringUtils.hasText(email) && EMAIL_PATTERN.matcher(email).matches();
    }

    private void syncPrimaryRoleRelation(Long adminId, String role) {
        if ("unassigned".equals(role)) {
            roleRelationMapper.disableAllPrimaryRoles(adminId);
            return;
        }
        String roleCode = roleCode(role);
        if (roleRelationMapper.lockActiveRoleIdByCode(roleCode) == null) {
            throw new ffdd.opsconsole.shared.exception.BizException(409, "ROLE_NO_LONGER_AVAILABLE");
        }
        roleRelationMapper.disableOtherPrimaryRoles(adminId, roleCode);
        roleRelationMapper.ensurePrimaryRole(adminId, roleCode);
    }

    private Optional<Long> parseAccountId(String accountId) {
        if (!StringUtils.hasText(accountId)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(accountId.trim()));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private List<String> roleKeys() {
        return roleDefinitions().stream()
                .map(AdminAccountOverview.RoleDefinition::key)
                .toList();
    }

    private Optional<String> roleFromRelation(Long adminId) {
        if (adminId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(roleRelationMapper.activeRoleCode(adminId))
                .map(this::roleKey)
                .filter(role -> roleKeys().contains(role));
    }

    private String defaultRole(AdminEntity admin) {
        return defaultRole(admin, roleKeys());
    }

    private String defaultRole(AdminEntity admin, List<String> keys) {
        if (Integer.valueOf(1).equals(admin.getSuperAdmin())) {
            return keys.contains("super") || keys.isEmpty() ? "super" : keys.get(0);
        }
        return "unassigned";
    }

    private String firstText(String... values) {
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                return value.trim();
            }
        }
        return "";
    }

    private String normalizeText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String normalizeRole(String role) {
        if (!StringUtils.hasText(role)) {
            return "unassigned";
        }
        String normalized = roleKey(role);
        if ("unassigned".equals(normalized)) {
            return normalized;
        }
        return roleKeys().contains(normalized) ? normalized : null;
    }

    private String roleKey(String roleOrCode) {
        if (!StringUtils.hasText(roleOrCode)) {
            return "";
        }
        String normalized = roleOrCode.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        String mapped = ROLE_CODE_TO_KEY.get(normalized);
        if (StringUtils.hasText(mapped)) {
            return mapped;
        }
        return roleOrCode.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
    }

    private String roleCode(String roleKey) {
        String normalized = roleKey(roleKey);
        return ROLE_KEY_TO_CODE.getOrDefault(normalized, normalized.toUpperCase(Locale.ROOT).replace('-', '_'));
    }

    private String defaultRoleAvatar(String role) {
        return switch (role) {
            case "super" -> "SA";
            case "config" -> "OA";
            case "finance" -> "FI";
            case "risk" -> "RK";
            case "content" -> "CT";
            case "growth" -> "GR";
            case "support" -> "CS";
            case "audit" -> "AU";
            default -> role.length() <= 2 ? role.toUpperCase(Locale.ROOT) : role.substring(0, 2).toUpperCase(Locale.ROOT);
        };
    }

    private String defaultRoleColor(String role) {
        return switch (role) {
            case "super" -> "red";
            case "config" -> "blue";
            case "finance" -> "green";
            case "risk" -> "orange";
            case "content" -> "purple";
            case "growth" -> "cyan";
            case "support" -> "indigo";
            case "audit" -> "gray";
            default -> "";
        };
    }

    private String defaultRoleDescription(String role) {
        return switch (role) {
            case "super" -> "平台 Owner，保留所有危急操作。";
            case "config" -> "维护已授权的运营配置，不默认拥有跨域变更权限。";
            case "finance" -> "资金、账务、提现与覆盖率。";
            case "risk" -> "风控模型、账户限制与熔断。";
            case "content" -> "文案、课程、风险披露与公告。";
            case "growth" -> "活动、节奏、权益与触达。";
            case "support" -> "默认开通专属客服资格，仅服务本人绑定客户；主管资格另行授予。";
            case "audit" -> "审计与合规观察，禁止写操作。";
            default -> "";
        };
    }

    private String defaultRoleScope(String role) {
        return switch (role) {
            case "super" -> "全域：资金、风控、内容、配置、审计";
            case "config" -> "仅限此角色实际获授的菜单与配置权限";
            case "finance" -> "B/D/C 资金域";
            case "risk" -> "C/K/J 风控域";
            case "content" -> "I/公告/课程";
            case "growth" -> "E/F/G/H 增长与收益";
            case "support" -> "本人客户服务、工单与会话、公开业绩；知识库与话术只读";
            case "audit" -> "A2/L 报表与审计";
            default -> "";
        };
    }

    private String normalizeStatus(String status) {
        if (!StringUtils.hasText(status)) {
            return null;
        }
        String normalized = status.trim().toLowerCase(Locale.ROOT);
        return List.of("enabled", "disabled").contains(normalized) ? normalized : null;
    }

    private String generateTemporaryPassword() {
        StringBuilder password = new StringBuilder("Aa1!");
        for (int i = 0; i < 16; i++) {
            password.append(TEMP_PASSWORD_CHARS.charAt(SECURE_RANDOM.nextInt(TEMP_PASSWORD_CHARS.length())));
        }
        return password.toString();
    }

    private String normalizeDomainGroup(String domainGroup) {
        if (!StringUtils.hasText(domainGroup)) {
            return "基座/应急";
        }
        String normalized = domainGroup.trim();
        return List.of("资金", "用户/风控", "增长/内容", "基座/应急").contains(normalized) ? normalized : "基座/应急";
    }

    private int effectiveSupers(List<AdminAccountOverview.OperatorRecord> operators) {
        return (int) operators.stream()
                .filter(operator -> AdminAccountGovernance.effectiveSuper(
                        operator.role(), operator.status(), operator.tfa()))
                .count();
    }

    private boolean governanceRecoveryRequired() {
        return effectiveSupers(operators()) < minEffectiveSupers();
    }

    private int minEffectiveSupers() {
        return AdminAccountGovernance.MIN_EFFECTIVE_SUPERS;
    }

    private boolean writes(List<String> grants, List<String> roleKeys, String... roles) {
        for (String role : roles) {
            int index = roleKeys.indexOf(role);
            if (index >= 0 && List.of("M", "C").contains(grants.get(index))) {
                return true;
            }
        }
        return false;
    }

    private String defaultGrant(String role) {
        return "audit".equals(role) ? "R" : "-";
    }

    private String uniqueActionId(String base) {
        Set<String> existing = rbacActions().stream().map(AdminAccountOverview.RbacAction::id).collect(Collectors.toSet());
        if (!existing.contains(base)) {
            return base;
        }
        int index = 2;
        while (existing.contains(base + "_" + index)) {
            index++;
        }
        return base + "_" + index;
    }

    private String slugFor(String action) {
        Matcher code = ACTION_CODE_PATTERN.matcher(action);
        if (code.find()) {
            return code.group(1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
        }
        String slug = action.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
        return StringUtils.hasText(slug) ? slug : "action_" + System.currentTimeMillis();
    }

    @Override
    public String domain() {
        return "A";
    }

    private String authorizationRole(String accountId) {
        Long id = parseAccountId(accountId).orElse(null);
        AdminEntity admin = id == null ? null : adminMapper.selectById(id);
        return admin == null || !Integer.valueOf(0).equals(admin.getIsDeleted()) ? null
                : roleFromRelation(id).orElseGet(() -> defaultRole(admin));
    }

    ApiResult<Void> reviewDisplayNameProposal(AuditReplayCommand command) {
        Map<String, Object> params = command.params() == null ? Map.of() : command.params();
        if ("a1_account_create".equals(command.op()) && params.get("alias") != null) {
            if (governanceRecoveryRequired() && !"super".equals(normalizeRole(str(params, "role")))) {
                return ApiResult.fail(403, "ADMIN_GOVERNANCE_RECOVERY_ONLY");
            }
            var error = checkNewAlias(params.get("alias"));
            if (error != null) return error;
        }
        String displayName = firstText(str(params, "displayName"));
        if ("a1_account_update_profile".equals(command.op())) {
            var current = findOperator(str(params, "accountId")).orElse(null);
            if (current == null) return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
            var versionError = requireAccountVersion(str(params, "expectedVersion"), current.version());
            if (versionError != null) return versionError;
            if (displayName.equals(current.name())) return ApiResult.ok();
        }
        AppDisplayText.requireNoHan("displayName", displayName);
        return ApiResult.ok();
    }

    @Override
    public ApiResult<Void> validateReplayPermission(AuditReplayCommand cmd) {
        String actorId = authenticatedAdminId().map(String::valueOf).orElse(null);
        String actorRole = authorizationRole(actorId);
        if ("a1_account_force_logout".equals(cmd.op())) {
            String targetId = str(cmd.params() == null ? Map.of() : cmd.params(), "accountId");
            String targetRole = authorizationRole(targetId);
            if (targetRole == null) return ApiResult.fail(404, "ACCOUNT_NOT_FOUND");
            var denied = requireSessionRevokeAuthorization(actorId, actorRole, targetId, targetRole);
            return denied == null ? ApiResult.ok() : denied;
        }
        String reason = switch (cmd.op()) {
            case "a1_account_create", "a1_account_change_role" -> "ROLE_ASSIGNMENT_FORBIDDEN";
            case "a1_account_update_profile" -> "ACCOUNT_PROFILE_UPDATE_FORBIDDEN";
            case "a1_account_status_update" -> "ACCOUNT_STATUS_FORBIDDEN";
            case "a1_account_reset_2fa" -> "ACCOUNT_2FA_RESET_FORBIDDEN";
            case "a1_security_baseline_update" -> "SECURITY_BASELINE_FORBIDDEN";
            default -> null;
        };
        var denied = reason == null ? null : requireSuperAuthorization(actorRole, reason);
        return denied == null ? ApiResult.ok() : denied;
    }

    @Override
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        if(A2ReplayContext.hasAvatarApproval() || A2ReplayContext.isAvatarCommand(cmd)) A2ReplayContext.requireAvatarCommand(cmd);
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        String operator = ctx.operator();
        String reason = ctx.reason();
        String idem = ctx.idempotencyKey();
        switch (cmd.op()) {
            case "a1_account_create" -> {
                AdminAccountCreateRequest req = new AdminAccountCreateRequest(
                        str(p, "username"),
                        str(p, "displayName"),
                        str(p, "email"),
                        str(p, "role"),
                        null,                       // ignoredCredentialDelivery
                        reason, operator,
                        str(p, "initialPassword"),str(p,"avatarAssetId"),str(p,"avatarGender"),
                        p.get("useDefaultAvatar")==null?null:Boolean.valueOf(str(p,"useDefaultAvatar")), p.get("alias"));
                return createAccount(idem, req);
            }
            case "a1_account_update_profile" -> {
                AdminAccountProfileUpdateRequest req = new AdminAccountProfileUpdateRequest(
                        str(p, "username"),
                        str(p, "displayName"),
                        str(p, "email"),
                        reason, operator, str(p, "expectedVersion"),str(p,"avatarAssetId"),str(p,"avatarGender"));
                return updateProfile(idem, str(p, "accountId"), req);
            }
            case "a1_account_change_role" -> {
                AdminAccountRoleUpdateRequest req = new AdminAccountRoleUpdateRequest(
                        str(p, "role"), reason, operator, str(p, "expectedVersion"));
                return changeRole(idem, str(p, "accountId"), req);
            }
            case "a1_account_status_update" -> {
                AdminAccountStatusUpdateRequest req = new AdminAccountStatusUpdateRequest(
                        str(p, "status"), reason, operator, str(p, "expectedVersion"));
                return updateStatus(idem, str(p, "accountId"), req);
            }
            case "a1_account_reset_2fa" -> {
                AdminAccountActionRequest req = new AdminAccountActionRequest(
                        reason, operator, str(p, "expectedVersion"));
                return reset2fa(idem, str(p, "accountId"), req);
            }
            case "a1_account_force_logout" -> {
                AdminAccountActionRequest req = new AdminAccountActionRequest(
                        reason, operator, str(p, "expectedVersion"));
                return revokeSessions(idem, str(p, "accountId"), req);
            }
            case "a1_security_baseline_update" -> {
                AdminAccountSecurityBaselineUpdateRequest req = new AdminAccountSecurityBaselineUpdateRequest(
                        str(p, "value"), reason, operator, str(p, "expectedValue"));
                return updateSecurityBaseline(idem, str(p, "baselineKey"), req);
            }
            case "a6_role_grants_update" -> {
                // The snapshotted set travels with the command so the approval re-checks it instead of
                // trusting the current grants; tickets proposed before the snapshot existed carry none
                // and are refused rather than approved over an unknown base.
                PlatformRoleGrantsUpdateRequest req = new PlatformRoleGrantsUpdateRequest(
                        strings(p.get("permissionCodes")), longs(p.get("menuIds")), reason, operator,
                        p.containsKey("expectedPermissionCodes") ? strings(p.get("expectedPermissionCodes")) : null,
                        p.containsKey("expectedMenuIds") ? longs(p.get("expectedMenuIds")) : null);
                return platformRoleService.updateRoleGrants(Long.valueOf(str(p, "roleId")), idem, req);
            }
            case "a6_role_disable" -> {
                PlatformRoleUpdateRequest req = new PlatformRoleUpdateRequest(
                        null, null, 0, reason, operator);
                return platformRoleService.updateRole(Long.valueOf(str(p, "roleId")), idem, req);
            }
            case "a6_role_status_update" -> {
                PlatformRoleUpdateRequest req = new PlatformRoleUpdateRequest(
                        null, null, Integer.valueOf(str(p, "status")), reason, operator);
                return platformRoleService.updateRole(Long.valueOf(str(p, "roleId")), idem, req);
            }
            case "a6_role_delete" -> {
                return platformRoleService.deleteRole(Long.valueOf(str(p, "roleId")), idem,
                        new AdminAccountActionRequest(reason, operator));
            }
            default -> {
                return ApiResult.fail(422, "UNKNOWN_REPLAY_OP:" + cmd.op());
            }
        }
    }

    /** 从 replay params 取字符串,null 安全。 */
    private static String str(Map<String, Object> params, String key) {
        Object v = params.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().map(String::valueOf).toList();
    }

    private static List<Long> longs(Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().map(item -> Long.valueOf(String.valueOf(item))).toList();
    }

}
