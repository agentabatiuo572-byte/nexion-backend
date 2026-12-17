package ffdd.opsconsole.user.web;


import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.user.application.TeamStatistics;
import ffdd.opsconsole.user.application.TeamListing;
import ffdd.opsconsole.user.application.TeamMemberReadService;
import ffdd.opsconsole.finance.application.SupportListFundsReadService;
import jakarta.servlet.http.HttpServletResponse;
import ffdd.opsconsole.user.application.OpsUser360Service;
import ffdd.opsconsole.user.application.OpsUserService;
import ffdd.opsconsole.user.application.RobotOpsReadService;
import ffdd.opsconsole.user.domain.UserAccountActionOverview;
import ffdd.opsconsole.user.domain.UserAccountActionContext;
import ffdd.opsconsole.user.domain.UserAccountListEntryView;
import ffdd.opsconsole.user.domain.UserAccountView;
import ffdd.opsconsole.user.domain.UserAssetAdjustmentDetail;
import ffdd.opsconsole.user.domain.UserAssetAdjustmentView;
import ffdd.opsconsole.user.domain.UserCredentialParamView;
import ffdd.opsconsole.user.domain.UserImpersonationSessionView;
import ffdd.opsconsole.user.domain.UserProfileExportFile;
import ffdd.opsconsole.user.domain.UserInviterView;
import ffdd.opsconsole.user.domain.UserPresenceView;
import ffdd.opsconsole.user.domain.UserProfileListView;
import ffdd.opsconsole.user.domain.UserRegistrationRiskOverview;
import ffdd.opsconsole.user.domain.UserRegistrationRiskParamView;
import ffdd.opsconsole.user.domain.UserSecurityOverview;
import ffdd.opsconsole.user.domain.UserSecurityStatusView;
import ffdd.opsconsole.user.domain.UserSessionView;
import ffdd.opsconsole.user.dto.UserAccountListRemoveRequest;
import ffdd.opsconsole.user.dto.UserAccountListUpsertRequest;
import ffdd.opsconsole.user.dto.UserAssetAdjustmentRequest;
import ffdd.opsconsole.user.dto.UserAssetAdjustmentQueryRequest;
import ffdd.opsconsole.user.dto.UserAssetAdjustmentReviewRequest;
import ffdd.opsconsole.user.dto.UserCredentialParamUpdateRequest;
import ffdd.opsconsole.user.dto.UserImpersonationRequest;
import ffdd.opsconsole.user.dto.UserImpersonationTerminateRequest;
import ffdd.opsconsole.user.dto.UserProfileExportRequest;
import ffdd.opsconsole.user.dto.UserQueryRequest;
import ffdd.opsconsole.user.dto.UserRegistrationRiskParamUpdateRequest;
import ffdd.opsconsole.user.dto.UserSecurityActionRequest;
import ffdd.opsconsole.user.dto.UserSessionRevokeAllRequest;
import ffdd.opsconsole.user.dto.UserSessionRevokeRequest;
import ffdd.opsconsole.user.dto.UserStatusUpdateRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/users")
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class OpsUserController {
    @org.springframework.beans.factory.annotation.Autowired
    private SupportListFundsReadService pageFunds;
    @org.springframework.beans.factory.annotation.Autowired
    private TeamStatistics teamStatistics;
    @org.springframework.beans.factory.annotation.Autowired
    private TeamMemberReadService teamMembers;
    private final OpsUserService userService;
    private final OpsUser360Service user360Service;
    private final AdminOperatorRoleResolver roleResolver;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotOpsReadService robotReads;
    @org.springframework.beans.factory.annotation.Value("${nexion.deployment.trusted-proxy-forwarding:false}")
    private boolean trustedLoginIp;

    @GetMapping("/active-summary")
    @PreAuthorize("hasAuthority('user_c1_read')")
    public ApiResult<Map<String, Object>> activeSummary() {
        return userService.activeSummary();
    }

    @GetMapping("/presence-summary")
    @PreAuthorize("hasAuthority('user_c1_read')")
    public ApiResult<UserPresenceView.Summary> presenceSummary() {
        return ApiResult.ok(userService.presenceSummary());
    }

    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('user_c1_read')")
    public ApiResult<Map<String, Object>> overview(Authentication authentication) {
        ApiResult<Map<String, Object>> result = userService.overview();
        if (result.getData() == null) return result;
        boolean canReadK4 = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "risk_k4_read".equals(authority.getAuthority())
                        || "ROLE_SUPER_ADMIN".equals(authority.getAuthority()));
        if (!canReadK4) {
            Map<String, Object> projected = new java.util.LinkedHashMap<>(result.getData());
            projected.remove("riskAuthorityAvailable");
            projected.remove("highRiskUsers");
            projected.remove("highRiskThreshold");
            return ApiResult.ok(projected);
        }
        return result;
    }

    ApiResult<Map<String, Object>> overview() {
        return overview(SecurityContextHolder.getContext().getAuthentication());
    }

    @GetMapping("/team-stats/capabilities")
    @PreAuthorize("hasAnyAuthority('user_c1_read','user_c1hub_read')")
    public ApiResult<Map<String, String>> teamCapabilities() {
        return ApiResult.ok(Map.of("B316", "supported"));
    }

    @GetMapping("/profiles/{userKey}/team-analysis")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    public ApiResult<Map<String, Object>> teamAnalysis(@PathVariable String userKey,
            @RequestParam(required = false) String includeTeamGrowth,
            @RequestParam(required = false) String expectedTeamVersion, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        // Existing B307 clients probe this path before deciding whether to open the analysis page.
        if (!"true".equals(includeTeamGrowth)) return ApiResult.fail(404, "RESOURCE_NOT_FOUND");
        return ApiResult.ok(teamMembers.profileAnalysis(userKey, expectedTeamVersion));
    }

    @GetMapping("/profiles/{userKey}/team-members")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    public ApiResult<Map<String, Object>> teamMembers(@PathVariable String userKey,
            @ModelAttribute TeamMemberReadService.Query query, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return ApiResult.ok(teamMembers.profile(userKey, query));
    }

    @GetMapping("/team-stats/profiles")
    @org.springframework.transaction.annotation.Transactional(
            isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    @PreAuthorize("hasAuthority('user_c1_read')")
    @CustomerPhoneView(value = "records.*:userNo", search = CustomerPhoneView.Search.KEYWORD)
    public ApiResult<PageResult<UserProfileListView>> teamProfiles(
            @ModelAttribute UserQueryRequest request, Authentication authentication,
            @RequestParam(defaultValue = "false") boolean includeRobots,
            @RequestParam(required = false) String presence, @RequestParam(required = false) String teamSort,
            @RequestParam(required = false) String teamDirection, @RequestParam(required = false) String expectedTeamVersion,
            @RequestParam(defaultValue = "false") boolean includeTeamGrowth,
            @RequestParam(required = false) String teamWindow,
            @RequestAttribute(name = C1ProfileTiming.ATTRIBUTE, required = false) C1ProfileTiming.Marks timing,
            HttpServletResponse response) {
        if (timing != null) timing.entered = System.nanoTime();
        response.setHeader("Cache-Control", "no-store");
        var listing = TeamListing.open(teamStatistics, teamMembers.canReadTeam(), teamSort, teamDirection, expectedTeamVersion,
                includeTeamGrowth, teamWindow, null);
        listing.requireVersion(request.pageNum() == null ? 1 : request.pageNum());
        var result = profiles(request, authentication, includeRobots, presence, listing);
        if (timing != null) timing.returned = System.nanoTime();
        return result;
    }

    @GetMapping("/profiles")
    @org.springframework.transaction.annotation.Transactional(
            isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    @PreAuthorize("hasAuthority('user_c1_read')")
    @CustomerPhoneView(value = "records.*:userNo", search = CustomerPhoneView.Search.KEYWORD)
    public ApiResult<PageResult<UserProfileListView>> profiles(
            @ModelAttribute UserQueryRequest request, Authentication authentication,
            @RequestParam(defaultValue = "false") boolean includeRobots,
            @RequestParam(required = false) String presence) {
        return profiles(request, authentication, includeRobots, presence, null);
    }

    private ApiResult<PageResult<UserProfileListView>> profiles(UserQueryRequest request, Authentication authentication,
            boolean includeRobots, String presence, TeamListing listing) {
        if (riskFilterForbidden(request == null ? null : request.riskMin(),
                request == null ? null : request.riskBand(), authentication)) {
            return ApiResult.fail(403, "C1_RISK_FILTER_FORBIDDEN");
        }
        long started = System.nanoTime();
        var presenceWindow = userService.presenceWindow();
        ApiResult<PageResult<UserAccountView>> result = listing != null
                ? userService.teamProfilePage(request, presence, presenceWindow, listing.order())
                : presence == null ? userService.profilePage(request)
                : userService.profilePage(request, presence, presenceWindow);
        if (result.getCode() != 0 || result.getData() == null) {
            return ApiResult.fail(result.getCode(), result.getMessage());
        }
        PageResult<UserAccountView> page = result.getData();
        long usersDone = System.nanoTime();
        String roleCode = roleResolver.resolveCode();
        List<UserAccountView> rows = page.getRecords() == null ? List.of() : page.getRecords();
        List<Long> ids = rows.stream().map(UserAccountView::id).toList();
        Map<Long, UserInviterView> inviters = ids.isEmpty() ? Map.of() : userService.navigableInviters(ids);
        var advisors = user360Service.profileAdvisors(ids);
        long fundsStarted = System.nanoTime();
        var funds = !UserProfileListView.canReadFunds(roleCode) ? Map.<Long, Map<String, Object>>of()
                : listing != null ? pageFunds.c1PageFunds(ids) : user360Service.profileFunds(ids);
        long fundsDone = System.nanoTime();
        var online = userService.profilePresence(ids, presenceWindow);
        long presenceDone = System.nanoTime();
        var invitationCounts = listing != null && (listing.available() || listing.snapshot() == null)
                ? Map.<Long, Map<String, Object>>of() : user360Service.profileInvitationCounts(ids, roleCode);
        List<UserProfileListView> records = rows.stream()
                .map(record -> UserProfileListView.from(record, roleCode, inviters.getOrDefault(record.id(),
                        UserInviterView.unknown(UserInviterView.Reason.SOURCE_READ_FAILED).withNavigation(false)),
                        advisors.get(record.id()), funds.get(record.id()), trustedLoginIp, online.get(record.id()),
                        invitationCounts.get(record.id()), listing == null ? Map.of() : listing.fields(record.id())))
                .toList();
        var exportOptions = userService.profileExportOptions();
        PageResult<UserProfileListView> projected = new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), records);
        if (presence == null && includeRobots && robotReads != null) projected = robotReads.profiles(projected, request, roleCode);
        if (listing == null && exportOptions == null) return ApiResult.ok(projected);
        var payload = new UserProfilePage(projected, exportOptions);
        if (listing != null) {
            listing.metadata(payload.teamMetadata);
            long done = System.nanoTime();
            if (done - started >= 50_000_000L) {
                log.info("c1_profiles rows={} queryMs={} relationsMs={} fundsMs={} presenceMs={} projectMs={} totalMs={}",
                        rows.size(), (usersDone - started) / 1_000_000, (fundsStarted - usersDone) / 1_000_000,
                        (fundsDone - fundsStarted) / 1_000_000, (presenceDone - fundsDone) / 1_000_000,
                        (done - presenceDone) / 1_000_000, (done - started) / 1_000_000);
            }
        }
        return ApiResult.ok(payload);
    }

    public static final class UserProfilePage extends PageResult<UserProfileListView> {
        private final Map<String, Boolean> exportOptions;
        private final Map<String, Object> teamMetadata = new java.util.LinkedHashMap<>();

        @com.fasterxml.jackson.annotation.JsonAnyGetter
        public Map<String, Object> teamMetadata() {
            return teamMetadata;
        }

        private UserProfilePage(PageResult<UserProfileListView> page, Map<String, Boolean> exportOptions) {
            super(page.getTotal(), page.getPageNum(), page.getPageSize(), page.getRecords());
            this.exportOptions = exportOptions;
        }

        public Map<String, Boolean> getExportOptions() {
            return exportOptions;
        }
    }

    ApiResult<PageResult<UserProfileListView>> profiles(UserQueryRequest request) {
        return profiles(request, SecurityContextHolder.getContext().getAuthentication(), false, null);
    }

    @PostMapping("/profiles/export")
    @PreAuthorize("hasAuthority('user_c1_export')")
    public ResponseEntity<?> exportProfiles(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) UserProfileExportRequest request) {
        if (riskFilterForbidden(request == null ? null : request.riskMin(),
                request == null ? null : request.riskBand(), SecurityContextHolder.getContext().getAuthentication())) {
            return ResponseEntity.status(403)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResult.fail(403, "C1_RISK_FILTER_FORBIDDEN"));
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return jsonFailure(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED);
        }
        try {
            UserProfileExportFile file = userService.exportProfileExcel(idempotencyKey, request);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                    .contentLength(file.body().length)
                    .header("X-Export-Masking", Boolean.FALSE.equals(file.masked()) ? "NONE" : "MASKED")
                    .header("X-Export-Row-Count", Integer.toString(file.rowCount()))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                    .body(file.body());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(OpsErrorCode.VALIDATION_FAILED.httpStatus())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage()));
        }
    }

    @GetMapping("/account-actions/overview")
    @PreAuthorize("hasAuthority('user_c2_read')")
    @CustomerPhoneView({"accounts.*:id", "accountLists.*:userId"})
    public ApiResult<UserAccountActionOverview> accountActionOverview() {
        return userService.accountActionOverview();
    }

    @GetMapping("/account-actions/accounts/{userKey}")
    @PreAuthorize("hasAuthority('user_c2_read')")
    @CustomerPhoneView(":id")
    public ApiResult<UserAccountView> accountActionAccount(@PathVariable String userKey) {
        return userService.accountActionAccount(userKey);
    }

    @GetMapping("/account-actions/accounts")
    @PreAuthorize("hasAuthority('user_c2_read')")
    @CustomerPhoneView(value = "records.*:id", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<ffdd.opsconsole.user.domain.UserAccountActionListView>> accountActionAccounts(
            @RequestParam(defaultValue = "FROZEN") String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize) {
        return userService.accountActionAccounts(status, pageNum, pageSize);
    }

    @GetMapping("/account-actions/accounts/{userKey}/context")
    @PreAuthorize("hasAuthority('user_c2_read')")
    @CustomerPhoneView({"account:id", "accountList:userId"})
    public ApiResult<UserAccountActionContext> accountActionContext(@PathVariable String userKey) {
        return userService.accountActionContext(userKey);
    }

    @PostMapping("/account-lists")
    @PreAuthorize("hasAuthority('user_c2_blocklist_add')")
    public ApiResult<UserAccountListEntryView> upsertAccountList(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAccountListUpsertRequest request) {
        return userService.upsertAccountList(idempotencyKey, request);
    }

    @PostMapping("/account-lists/{userId}/remove")
    @PreAuthorize("hasAuthority('user_c2_blocklist_add')")
    public ApiResult<UserAccountListEntryView> removeAccountList(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAccountListRemoveRequest request) {
        return userService.removeAccountList(userId, idempotencyKey, request);
    }

    @GetMapping("/profiles/{userKey}/360/team-stats")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    @CustomerPhoneView(value = "profile:id", profileOnly = true)
    public ApiResult<Map<String, Object>> teamProfile(@PathVariable String userKey,
            @RequestParam(defaultValue = "false") boolean includeTeamGrowth,
            @RequestParam(required = false) String ledgerView, @RequestParam(required = false) Long throughId,
            @RequestParam(required = false) Integer pageNum, @RequestParam(required = false) Integer pageSize,
            @RequestAttribute(name = C1ProfileTiming.ATTRIBUTE, required = false) C1ProfileTiming.Marks timing,
            @RequestParam(required = false) String expectedTeamVersion, HttpServletResponse response) {
        if (timing != null) timing.entered = System.nanoTime();
        response.setHeader("Cache-Control", "no-store");
        var listing = TeamListing.open(teamStatistics, teamMembers.canReadTeam(), null, null, expectedTeamVersion,
                includeTeamGrowth, null, null);
        var ledger = ledgerView == null ? null : new OpsUser360Service.LedgerRequest(ledgerView, throughId, pageNum, pageSize);
        var result = user360Service.teamDetail(userKey, listing, ledger);
        if (ledger == null || !ledger.page()) result = profileResult(userKey, result);
        if (timing != null) timing.returned = System.nanoTime();
        return result;
    }

    @GetMapping("/profiles/{userKey}/360")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    @CustomerPhoneView("profile:id")
    public ApiResult<Map<String, Object>> profile360(@PathVariable String userKey) {
        return profileResult(userKey, user360Service.detail(userKey));
    }

    private ApiResult<Map<String, Object>> profileResult(String userKey, ApiResult<Map<String, Object>> result) {
        if (result.getCode() == 404 && robotReads != null) {
            var robot = robotReads.profile(userKey, roleResolver.resolveCode());
            if (robot != null) return ApiResult.ok(robot);
        }
        if (result.getData() == null) return result;
        Map<String, Object> view = new java.util.LinkedHashMap<>(result.getData());
        view.put("robot", false);
        return ApiResult.ok(view);
    }

    @GetMapping("/profiles/{userKey}/invitees")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    public ApiResult<Map<String, Object>> invitees(
            @PathVariable String userKey, @RequestParam(required = false) String relation,
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(required = false) String pageSize) {
        return user360Service.profileInvitees(userKey, relation, pageNum, pageSize);
    }

    @GetMapping("/profiles/{userKey}/login-devices")
    @PreAuthorize("hasAuthority('user_c1hub_read')")
    public ApiResult<PageResult<UserPresenceView.LoginDevice>> loginDevices(
            @PathVariable String userKey, @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        int page = Math.max(1, pageNum);
        int size = Math.max(1, Math.min(50, pageSize));
        var result = user360Service.loginDevices(userKey, page, size);
        if (result.getCode() == 404 && robotReads != null && robotReads.profile(userKey, roleResolver.resolveCode()) != null) {
            return ApiResult.ok(new PageResult<>(0, page, size, List.of()));
        }
        return result;
    }

    @GetMapping("/security/overview")
    @PreAuthorize("hasAuthority('user_c5_read')")
    @CustomerPhoneView({"selectedUser:userId", "lockedUsers.*:userId"})
    public ApiResult<UserSecurityOverview> securityOverview(
            @RequestParam(required = false) String userKey,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) Integer limit) {
        return userService.securityOverview(userKey, userId, pageNum, pageSize, limit);
    }

    @PatchMapping("/profiles/{userId}/status")
    @PreAuthorize("hasAnyAuthority('user_c2_account_freeze','user_c2_account_unfreeze')")
    public ApiResult<UserAccountView> updateStatus(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserStatusUpdateRequest request) {
        return userService.updateStatus(userId, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/impersonations")
    @PreAuthorize("hasAuthority('user_c2_impersonate_start')")
    public ApiResult<Map<String, Object>> startImpersonation(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserImpersonationRequest request) {
        return userService.startImpersonation(userId, idempotencyKey, request);
    }

    @PostMapping("/impersonations/{sessionNo}/terminate")
    @PreAuthorize("hasAuthority('user_c2_impersonate_terminate')")
    public ApiResult<UserImpersonationSessionView> terminateImpersonation(
            @PathVariable String sessionNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserImpersonationTerminateRequest request) {
        return userService.terminateImpersonation(sessionNo, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/sessions/revoke-all")
    @PreAuthorize("hasAuthority('user_c2_session_revoke_all')")
    public ApiResult<Map<String, Object>> revokeUserSessions(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSessionRevokeAllRequest request) {
        return userService.revokeUserSessions(userId, idempotencyKey, request);
    }

    @PostMapping({"/profiles/{userId}/asset-adjustments", "/profiles/{userId}/adjust"})
    @PreAuthorize("hasAuthority('user_c3_adjust_create')")
    public ApiResult<Map<String, Object>> createAssetAdjustment(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentRequest request) {
        return userService.createAssetAdjustment(userId, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/asset-adjustment-requests")
    @PreAuthorize("hasAuthority('user_c3_adjust_create')")
    public ApiResult<Map<String, Object>> requestLargeAssetAdjustment(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentRequest request) {
        return userService.requestLargeAssetAdjustment(userId, idempotencyKey, request);
    }

    @GetMapping("/asset-adjustments/overview")
    @PreAuthorize("hasAuthority('user_c3_read')")
    public ApiResult<Map<String, Object>> assetAdjustmentOverview() {
        return userService.assetAdjustmentOverview();
    }

    @GetMapping("/assets/overview")
    @PreAuthorize("hasAuthority('user_c3_read')")
    public ApiResult<Map<String, Object>> assetsOverview() {
        return userService.assetAdjustmentOverview();
    }

    @GetMapping("/profiles/{userId}/asset-adjustment-context")
    @PreAuthorize("hasAuthority('user_c3_read')")
    @CustomerPhoneView("account:id")
    public ApiResult<Map<String, Object>> assetAdjustmentContext(@PathVariable Long userId) {
        return userService.assetAdjustmentContext(userId);
    }

    @GetMapping("/asset-adjustments")
    @PreAuthorize("hasAuthority('user_c3_read')")
    @CustomerPhoneView("records.*:userId")
    public ApiResult<PageResult<UserAssetAdjustmentView>> assetAdjustments(@ModelAttribute UserAssetAdjustmentQueryRequest request) {
        return userService.assetAdjustments(request);
    }

    @GetMapping("/asset-adjustments/accounts")
    @PreAuthorize("hasAuthority('user_c3_read')")
    @CustomerPhoneView(value = "records.*:id", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<UserAccountView>> assetAdjustmentAccounts(@ModelAttribute UserQueryRequest request) {
        return userService.assetAdjustmentAccounts(request);
    }

    @GetMapping("/asset-adjustments/{adjustmentNo}")
    @PreAuthorize("hasAuthority('user_c3_read')")
    @CustomerPhoneView({"user:id", "adjustment:userId"})
    public ApiResult<UserAssetAdjustmentDetail> assetAdjustmentDetail(@PathVariable String adjustmentNo) {
        return userService.assetAdjustmentDetail(adjustmentNo);
    }

    @PostMapping("/asset-adjustments/{adjustmentNo}/approve")
    @PreAuthorize("hasAuthority('user_c3_adjust_approve')")
    public ApiResult<UserAssetAdjustmentDetail> approveAssetAdjustment(
            @PathVariable String adjustmentNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentReviewRequest request) {
        return userService.approveAssetAdjustment(adjustmentNo, idempotencyKey, request);
    }

    @PostMapping("/asset-adjustments/{adjustmentNo}/reject")
    @PreAuthorize("hasAuthority('user_c3_adjust_approve')")
    public ApiResult<UserAssetAdjustmentDetail> rejectAssetAdjustment(
            @PathVariable String adjustmentNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentReviewRequest request) {
        return userService.rejectAssetAdjustment(adjustmentNo, idempotencyKey, request);
    }

    @PostMapping("/asset-adjustments/{adjustmentNo}/withdraw")
    @PreAuthorize("hasAuthority('user_c3_adjust_create')")
    public ApiResult<UserAssetAdjustmentDetail> withdrawAssetAdjustment(
            @PathVariable String adjustmentNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentReviewRequest request) {
        return userService.withdrawAssetAdjustment(adjustmentNo, idempotencyKey, request);
    }

    @PostMapping("/asset-adjustments/{adjustmentNo}/reverse")
    @PreAuthorize("hasAuthority('user_c3_adjust_reverse')")
    public ApiResult<Map<String, Object>> reverseAssetAdjustment(
            @PathVariable String adjustmentNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserAssetAdjustmentReviewRequest request) {
        return userService.reverseAssetAdjustment(adjustmentNo, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/security/disable-2fa")
    @PreAuthorize("hasAuthority('user_c5_2fa_disable')")
    public ApiResult<UserSecurityStatusView> disableTwoFactor(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSecurityActionRequest request) {
        return userService.disableTwoFactor(userId, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/security/password-reset")
    @PreAuthorize("hasAuthority('user_c5_password_reset')")
    public ApiResult<UserSecurityStatusView> requestPasswordReset(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSecurityActionRequest request) {
        return userService.requestPasswordReset(userId, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/security/unlock")
    @PreAuthorize("hasAnyAuthority('user_c5_unlock_short','user_c5_unlock_long')")
    public ApiResult<UserSecurityStatusView> unlockSecurity(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSecurityActionRequest request) {
        return userService.unlockSecurity(userId, idempotencyKey, request);
    }

    @PostMapping("/profiles/{userId}/security/sessions/revoke-all")
    @PreAuthorize("hasAuthority('user_c5_session_revoke_all')")
    public ApiResult<Map<String, Object>> revokeAllSecuritySessions(
            @PathVariable Long userId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSessionRevokeAllRequest request) {
        return userService.revokeAllSecuritySessions(userId, idempotencyKey, request);
    }

    @GetMapping("/security/credential-params")
    @PreAuthorize("hasAuthority('user_c5_read')")
    public ApiResult<List<UserCredentialParamView>> credentialParams() {
        return userService.credentialParams();
    }

    @PatchMapping("/security/credential-params/{paramKey}")
    @PreAuthorize("hasAuthority('user_c5_write')")
    public ApiResult<UserCredentialParamView> updateCredentialParam(
            @PathVariable String paramKey,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserCredentialParamUpdateRequest request) {
        return userService.updateCredentialParam(paramKey, idempotencyKey, request);
    }

    @GetMapping("/registration-risk/overview")
    @PreAuthorize("hasAuthority('user_c6_read')")
    public ApiResult<UserRegistrationRiskOverview> registrationRiskOverview() {
        return userService.registrationRiskOverview();
    }

    @PatchMapping("/registration-risk/params/{paramKey}")
    @PreAuthorize("hasAuthority('user_c6_write')")
    public ApiResult<UserRegistrationRiskParamView> updateRegistrationRiskParam(
            @PathVariable String paramKey,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserRegistrationRiskParamUpdateRequest request) {
        return userService.updateRegistrationRiskParam(paramKey, idempotencyKey, request);
    }

    @GetMapping("/sessions")
    @PreAuthorize("hasAuthority('user_c5_read')")
    public ApiResult<PageResult<UserSessionView>> sessions(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) Integer limit) {
        return userService.sessionPage(userId, pageNum, pageSize, limit);
    }

    @PostMapping("/sessions/{refreshTokenId}/revoke")
    @PreAuthorize("hasAuthority('user_c5_session_revoke_one')")
    public ApiResult<UserSessionView> revokeSession(
            @PathVariable String refreshTokenId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody UserSessionRevokeRequest request) {
        return userService.revokeSession(refreshTokenId, idempotencyKey, request);
    }

    private boolean riskFilterForbidden(Integer riskMin, String riskBand, Authentication authentication) {
        boolean riskFilter = riskMin != null || StringUtils.hasText(riskBand);
        boolean canReadK4 = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "risk_k4_read".equals(authority.getAuthority())
                        || "ROLE_SUPER_ADMIN".equals(authority.getAuthority()));
        return riskFilter && !canReadK4;
    }

    private ResponseEntity<ApiResult<Map<String, Object>>> jsonFailure(OpsErrorCode errorCode) {
        return ResponseEntity.status(errorCode.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResult.fail(errorCode.httpStatus(), errorCode.name()));
    }
}
