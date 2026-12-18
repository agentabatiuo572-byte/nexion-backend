package ffdd.opsconsole.content.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.content.application.SupportMaintenanceService;
import ffdd.opsconsole.content.application.SupportWorkbenchService;
import ffdd.opsconsole.content.application.SupportCustomerSelection;
import org.springframework.util.MultiValueMap;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.dto.SupportMaintenancePreferenceRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.TeamStatistics;
import ffdd.opsconsole.user.application.TeamListing;
import ffdd.opsconsole.user.application.TeamMemberReadService;
import jakarta.servlet.http.HttpServletResponse;
import ffdd.opsconsole.user.application.OpsUser360Service;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-workbench")
public class SupportWorkbenchController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.content.application.RobotSupportService> robotSupport;
    @org.springframework.beans.factory.annotation.Autowired
    private TeamStatistics teamStatistics;
    @org.springframework.beans.factory.annotation.Autowired
    private TeamMemberReadService teamMembers;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.content.application.SupportPerformanceReadService performance;
    private final SupportWorkbenchService workbench;
    private final SupportMaintenanceService maintenance;
    private final ProductionSupportPathGuard productionPathGuard;
    private final ffdd.opsconsole.content.application.SupportCustomerProfileService profiles;
    private final ffdd.opsconsole.content.application.SupportAnalyticsPrivateQueryService analytics;
    private final SupportOwnershipService ownership;
    private final OpsUser360Service user360;

    public SupportWorkbenchController(SupportWorkbenchService workbench,SupportMaintenanceService maintenance,
            ProductionSupportPathGuard productionPathGuard,ffdd.opsconsole.content.application.SupportCustomerProfileService profiles,
            ffdd.opsconsole.content.application.SupportAnalyticsPrivateQueryService analytics,
            SupportOwnershipService ownership,OpsUser360Service user360) {
        this.workbench=workbench;this.maintenance=maintenance;this.productionPathGuard=productionPathGuard;
        this.profiles=profiles;this.analytics=analytics;this.ownership=ownership;this.user360=user360;
    }

    @GetMapping("/analytics/team-stats")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> teamAnalytics(@RequestParam org.springframework.util.MultiValueMap<String,String> parameters,
            HttpServletResponse response) {
        productionPathGuard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        var raw = new org.springframework.util.LinkedMultiValueMap<>(parameters);
        for (String name : List.of("teamSort", "teamDirection", "expectedTeamVersion", "includeTeamGrowth", "teamWindow", "opportunity")) {
            if (raw.containsKey(name) && raw.remove(name).size() != 1) throw new BizException(400, "TEAM_SORT_INVALID");
        }
        var listing = TeamListing.open(teamStatistics, SupportOwnershipService.hasAuthority("service_customer_team_read"),
                parameters.getFirst("teamSort"), parameters.getFirst("teamDirection"), parameters.getFirst("expectedTeamVersion"),
                SupportCustomerSelection.flag(parameters,"includeTeamGrowth"), SupportCustomerSelection.single(parameters,"teamWindow"),
                SupportCustomerSelection.single(parameters,"opportunity"));
        return ApiResult.ok(raw.containsKey("metricVersion")
                ? performance.analytics(raw, listing) : analytics.teamQuery(raw, listing));
    }

    @GetMapping("/customers/{customerId}/team-analysis")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> teamAnalysis(@PathVariable long customerId,
            @RequestParam(required = false) String includeTeamGrowth,
            @RequestParam(required = false) String expectedTeamVersion, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!"true".equals(includeTeamGrowth)) return ApiResult.fail(404, "RESOURCE_NOT_FOUND");
        productionPathGuard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customerId);
        return ApiResult.ok(teamMembers.supportAnalysis(customerId, expectedTeamVersion));
    }

    @GetMapping("/customers/{customerId}/team-members")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> teamMembers(@PathVariable long customerId,
            @ModelAttribute TeamMemberReadService.Query query, HttpServletResponse response) {
        productionPathGuard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        SupportWorkbenchService.requireSafeId(customerId);
        return ApiResult.ok(teamMembers.support(customerId, query));
    }

    @SuppressWarnings("unchecked")
    @GetMapping("/customers/team-stats")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> teamCustomers(@RequestParam(required=false) Long agentId,
            @RequestParam(defaultValue="ALL") String filter,@RequestParam(required=false) String keyword,
            @RequestParam(defaultValue="1") long pageNum,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,
            @RequestParam(required=false) ReadMode mode,@RequestParam(required=false) Long groupId,
            @RequestParam(defaultValue="false") boolean includeFunds,
            @RequestParam(required=false) String teamSort,@RequestParam(required=false) String teamDirection,
            @RequestParam(required=false) String expectedTeamVersion, @RequestParam MultiValueMap<String,String> parameters,
            HttpServletResponse response) {
        productionPathGuard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        var listing = TeamListing.open(teamStatistics, SupportOwnershipService.hasAuthority("service_customer_team_read"),
                teamSort, teamDirection, expectedTeamVersion, SupportCustomerSelection.flag(parameters,"includeTeamGrowth"),
                SupportCustomerSelection.single(parameters,"teamWindow"), SupportCustomerSelection.single(parameters,"opportunity"));
        listing.requireVersion(pageNum);
        var options = SupportCustomerSelection.Options.read(parameters);
        var result = workbench.teamSnapshot(mode,groupId,agentId,filter,keyword,pageNum,pageSize,from,to,includeFunds,listing,options);
        boolean onlyCustomers = options.filters() || listing.opportunity()!=null || "SEVERE_OVERDUE".equals(filter);
        var robots = onlyCustomers ? null : robotSupport.getIfAvailable();
        var order = listing.order();
        if (robots != null && order != null) robots.appendCustomersLast(result,agentId,filter,keyword,mode,groupId);
        if (robots != null && order == null) robots.includeCustomers(result,agentId,filter,keyword,mode,groupId,
                p -> workbench.teamSnapshot(mode,groupId,agentId,filter,keyword,p,pageSize,from,to,includeFunds,listing,options));
        listing.metadata(result);
        if (!listing.available()) return ApiResult.ok(withInvitationCounts(result));
        var customers = (Map<String,Object>) result.get("customers");
        for (var row : (List<Map<String,Object>>) customers.get("records")) {
            if (!Boolean.TRUE.equals(row.get("robot"))) listing.project(row, ((Number) row.get("customerId")).longValue());
        }
        return ApiResult.ok(result);
    }

    @GetMapping("/analytics")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> analytics(@RequestParam org.springframework.util.MultiValueMap<String,String> parameters) {
        productionPathGuard.requireOpsWriteAllowed();
        if(analytics==null)throw new BizException(503,"SUPPORT_ANALYTICS_READER_UNAVAILABLE");
        return ApiResult.ok(analytics.query(parameters));
    }

    @GetMapping("/analytics/months")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> analyticsMonths() {
        productionPathGuard.requireOpsWriteAllowed();
        return ApiResult.ok(Map.of("months",SupportWorkbenchService.analyticsMonths(
                ffdd.opsconsole.shared.config.BusinessCalendar.legacy(),java.time.Instant.now(),24)));
    }

    @GetMapping("/customers/counts")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> customerCounts(@RequestParam(required=false) ReadMode mode,
            @RequestParam(required=false) Long groupId, @RequestParam(required=false) Long agentId,
            @RequestParam(required=false) String keyword) {
        productionPathGuard.requireOpsWriteAllowed();
        return ApiResult.ok(workbench.customerCounts(mode,groupId,agentId,keyword,robotSupport.getIfAvailable()));
    }

    @GetMapping("/customers")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> customers(@RequestParam(required=false) Long agentId,
            @RequestParam(defaultValue="ALL") String filter,@RequestParam(required=false) String keyword,
            @RequestParam(defaultValue="1") long pageNum,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,
            @RequestParam(required=false) ReadMode mode,@RequestParam(required=false) Long groupId,
            @RequestParam(defaultValue="false") boolean includeFunds) {
        productionPathGuard.requireOpsWriteAllowed();
        var result = workbench.snapshot(mode,groupId,agentId,filter,keyword,pageNum,pageSize,from,to,includeFunds);
        var robots = "SEVERE_OVERDUE".equals(filter) ? null : robotSupport.getIfAvailable();
        if (robots != null) robots.includeCustomers(result, agentId, filter, keyword, mode, groupId,
                p -> workbench.snapshot(mode,groupId,agentId,filter,keyword,p,pageSize,from,to,includeFunds));
        return ApiResult.ok(withInvitationCounts(result));
    }

    @GetMapping("/overview")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> snapshot(@RequestParam(required=false) Long agentId,
            @RequestParam(defaultValue="ALL") String filter,@RequestParam(required=false) String keyword,
            @RequestParam(defaultValue="1") long pageNum,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,
            @RequestParam(required=false) ReadMode mode,@RequestParam(required=false) Long groupId) {
        productionPathGuard.requireOpsWriteAllowed();
        return ApiResult.ok(withInvitationCounts(workbench.snapshot(mode,groupId,agentId,filter,keyword,pageNum,pageSize,from,to)));
    }

    // Robot insertion can splice two real pages. Read only the final page's real roots, once.
    @SuppressWarnings("unchecked")
    private Map<String,Object> withInvitationCounts(Map<String,Object> result) {
        var customers = (Map<String,Object>) result.get("customers");
        var records = (List<Map<String,Object>>) customers.get("records");
        var real = records.stream().filter(row -> !Boolean.TRUE.equals(row.get("robot"))).toList();
        var counts = user360.invitationCounts(real.stream().map(row -> ((Number) row.get("customerId")).longValue()).toList());
        for (var row : real) {
            row.put("invitationCounts", counts.get(((Number) row.get("customerId")).longValue()));
        }
        return result;
    }

    @GetMapping("/performance/details")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> performanceDetails(@RequestParam(required=false) String metric,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,@RequestParam(required=false) String evaluatedAt,
            @RequestParam(required=false) String scopeVersion,@RequestParam(required=false) Long expectedTotal,@RequestParam(required=false) String day,
            @RequestParam(required=false) ReadMode mode,@RequestParam(required=false) Long groupId,
            @RequestParam(required=false) Long agentId,@RequestParam(defaultValue="1") long pageNum,
            @RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String expectedQueryVersion) {
        productionPathGuard.requireOpsWriteAllowed();
        if(metric==null || from==null || to==null || evaluatedAt==null || scopeVersion==null || expectedTotal==null)
            throw new BizException(400,"REQUEST_PARAMETER_REQUIRED");
        return ApiResult.ok(workbench.performanceDetails(mode,groupId,agentId,metric,from,to,evaluatedAt,
                scopeVersion,expectedTotal,day,pageNum,pageSize,expectedQueryVersion));
    }

    @GetMapping({"/customers/{customerId}","/customers/{customerId}/360"})
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    @CustomerPhoneView("profile.identity.data:customerId")
    public ApiResult<Map<String,Object>> detail(@PathVariable Long customerId) {
        productionPathGuard.requireOpsWriteAllowed();
        if (isRobotCustomer(customerId)) return ApiResult.ok(robotSupport.getObject().customerDetail(customerId));
        return ApiResult.ok(workbench.detail(customerId));
    }
    @GetMapping("/customers/{customerId}/full-profile/team-stats")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    @CustomerPhoneView("profile:id")
    public ApiResult<Map<String,Object>> teamProfile(@PathVariable Long customerId,
            @RequestParam(required=false) String expectedTeamVersion, @RequestParam MultiValueMap<String,String> parameters,
            HttpServletResponse response) {
        productionPathGuard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        SupportWorkbenchService.requireSafeId(customerId);
        if (isRobotCustomer(customerId)) return ApiResult.ok(robotSupport.getObject().fullProfile(customerId));
        ownership.requireRead(customerId);
        var listing = TeamListing.open(teamStatistics, SupportOwnershipService.hasAuthority("service_customer_team_read"),
                null, null, expectedTeamVersion, SupportCustomerSelection.flag(parameters,"includeTeamGrowth"), null, null);
        return user360.teamDetail(customerId, true, listing);
    }

    @GetMapping("/customers/{customerId}/full-profile")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    @CustomerPhoneView("profile:id")
    public ApiResult<Map<String,Object>> fullProfile(@PathVariable Long customerId) {
        productionPathGuard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customerId);
        if (isRobotCustomer(customerId)) return ApiResult.ok(robotSupport.getObject().fullProfile(customerId));
        ownership.requireRead(customerId);
        return user360.detail(customerId, true);
    }

    @GetMapping(value = "/customers/{customerId}/full-profile", params = "ledgerView")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    @CustomerPhoneView(value = "profile:id", profileOnly = true)
    public ApiResult<Map<String,Object>> ledgerProfile(@PathVariable Long customerId,
            @RequestParam String ledgerView, @RequestParam(required=false) Long throughId,
            @RequestParam(required=false) Integer pageNum, @RequestParam(required=false) Integer pageSize,
            HttpServletResponse response) {
        return readLedgerProfile(customerId, ledgerView, throughId, pageNum, pageSize, null, null, response);
    }

    @GetMapping(value = "/customers/{customerId}/full-profile/team-stats", params = "ledgerView")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    @CustomerPhoneView(value = "profile:id", profileOnly = true)
    public ApiResult<Map<String,Object>> teamLedgerProfile(@PathVariable Long customerId,
            @RequestParam String ledgerView, @RequestParam(required=false) Long throughId,
            @RequestParam(required=false) Integer pageNum, @RequestParam(required=false) Integer pageSize,
            @RequestParam(required=false) String expectedTeamVersion, @RequestParam MultiValueMap<String,String> parameters,
            HttpServletResponse response) {
        return readLedgerProfile(customerId, ledgerView, throughId, pageNum, pageSize, expectedTeamVersion, parameters, response);
    }

    private ApiResult<Map<String,Object>> readLedgerProfile(Long customerId, String ledgerView, Long throughId,
            Integer pageNum, Integer pageSize, String expectedTeamVersion, MultiValueMap<String,String> teamParameters,
            HttpServletResponse response) {
        productionPathGuard.requireOpsWriteAllowed();
        response.setHeader("Cache-Control", "no-store");
        SupportWorkbenchService.requireSafeId(customerId);
        var ledger = new OpsUser360Service.LedgerRequest(ledgerView, throughId, pageNum, pageSize);
        if (isRobotCustomer(customerId)) {
            var profile = robotSupport.getObject().fullProfile(customerId);
            if (ledger.page()) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
            return ApiResult.ok(profile);
        }
        ownership.requireRead(customerId);
        var listing = teamParameters == null ? null : TeamListing.open(teamStatistics,
                SupportOwnershipService.hasAuthority("service_customer_team_read"), null, null, expectedTeamVersion,
                SupportCustomerSelection.flag(teamParameters, "includeTeamGrowth"), null, null);
        return user360.supportLedgerDetail(customerId, listing, ledger);
    }

    @GetMapping("/customers/{customerId}/invitees")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> invitees(@PathVariable Long customerId,
            @RequestParam(required=false) String relation, @RequestParam(defaultValue="1") int pageNum,
            @RequestParam(required=false) String pageSize) {
        productionPathGuard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customerId);
        return ApiResult.ok(user360.supportInvitees(customerId,relation,pageNum,pageSize));
    }

    @GetMapping("/customers/{customerId}/fund-summary")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> fundSummary(@PathVariable Long customerId) {
        productionPathGuard.requireOpsWriteAllowed();
        return ApiResult.ok(profiles.fundSummary(customerId));
    }

    @GetMapping("/customers/{customerId}/flows")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> flows(@PathVariable Long customerId,@RequestParam(defaultValue="1") long pageNum,
            @RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String currency,@RequestParam(required=false) String status,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,
            @RequestParam(required=false) String kind,@RequestParam(required=false) String group) {
        productionPathGuard.requireOpsWriteAllowed();
        return ApiResult.ok(profiles.flows(customerId,pageNum,pageSize,currency,status,from,to,kind,group));
    }
    @GetMapping("/customers/{customerId}/avatar")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public org.springframework.http.ResponseEntity<byte[]> avatar(@PathVariable Long customerId) {
        productionPathGuard.requireOpsWriteAllowed();return OpsSupportAdminAvatarController.image(profiles.avatar(customerId));
    }
    @GetMapping("/customers/{customerId}/devices")
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> devices(@PathVariable Long customerId,@RequestParam(defaultValue="1") long pageNum,
            @RequestParam(defaultValue="20") int pageSize) {
        productionPathGuard.requireOpsWriteAllowed();return ApiResult.ok(profiles.devices(customerId,pageNum,pageSize));
    }

    @GetMapping({"/customers/{customerId}/maintenance","/customers/{customerId}/maintenance/history"})
    @PreAuthorize("hasAnyAuthority('service_m1_read','service_m3_read')")
    public ApiResult<Map<String,Object>> history(@PathVariable Long customerId,
            @RequestParam(defaultValue="1") long pageNum,@RequestParam(defaultValue="20") int pageSize) {
        productionPathGuard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customerId); SupportWorkbenchService.validatePage(pageNum,pageSize);
        return ApiResult.ok(maintenance.history(customerId,pageNum,pageSize));
    }

    @PatchMapping("/customers/{customerId}/maintenance")
    @PreAuthorize("hasAuthority('service_m3_write')")
    public ApiResult<Map<String,Object>> change(@PathVariable Long customerId,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestBody SupportMaintenancePreferenceRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        SupportWorkbenchService.requireSafeId(customerId);
        if(request==null || request.enabled()==null) throw new BizException(422,"SUPPORT_MAINTENANCE_REQUEST_REQUIRED");
        return maintenance.change(customerId,request.enabled(),request.reason(),request.expectedAssignmentId(),request.expectedVersion(),key);
    }
    private boolean isRobotCustomer(Long customerId) {
        var robots = robotSupport.getIfAvailable();
        return customerId != null && robots != null && robots.handlesCustomer(customerId);
    }
}
