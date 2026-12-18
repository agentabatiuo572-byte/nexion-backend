package ffdd.opsconsole.content.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.content.application.OpsSupportAgentService;
import ffdd.opsconsole.content.application.ProductionSupportPathGuard;
import ffdd.opsconsole.content.domain.SupportAgentAssignmentView;
import ffdd.opsconsole.content.domain.SupportAgentOverview;
import ffdd.opsconsole.content.domain.SupportAgentPageView;
import ffdd.opsconsole.content.domain.SupportAgentProfileView;
import ffdd.opsconsole.content.dto.SupportAgentAssignmentRequest;
import ffdd.opsconsole.content.dto.SupportAgentBatchAssignmentRequest;
import ffdd.opsconsole.content.dto.SupportAgentProfileUpdateRequest;
import ffdd.opsconsole.content.dto.SupportAgentQueryRequest;
import ffdd.opsconsole.content.dto.SupportAgentSeatAssignmentRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/content/support-agents")
@RequiredArgsConstructor
public class OpsSupportAgentController {
    private final OpsSupportAgentService supportAgentService;
    private final ProductionSupportPathGuard productionPathGuard;
    private final ffdd.opsconsole.content.application.SupportGroupService groups;

    @PreAuthorize("hasAuthority('platform_a1_read')")
    @GetMapping("/{adminId}/qualifications")
    public Object qualifications(@PathVariable Long adminId) {
        return ApiResult.ok(groups.accountQualifications(adminId));
    }

    @PreAuthorize("hasAuthority('platform_a1_write')")
    @PatchMapping("/{adminId}/qualification")
    public Object qualification(@PathVariable Long adminId,
            @RequestHeader(OpsAdminApi.IDEMPOTENCY_KEY_HEADER) String key,
            @RequestBody ffdd.opsconsole.content.dto.SupportGroupRequests.Qualification request) {
        productionPathGuard.requireOpsWriteAllowed();
        return groups.qualification(adminId,key,request);
    }

    // 坐席总览（4KPI/坐席负载） — M1 客服总览 读
    @PreAuthorize("hasAuthority('service_m1_read')")
    @GetMapping
    public ApiResult<SupportAgentOverview> overview() {
        return supportAgentService.overview();
    }

    @PreAuthorize("hasAuthority('service_m1_read')")
    @GetMapping(params="pageSize")
    public ApiResult<OpsSupportAgentService.RosterPage> roster(@RequestParam(defaultValue="1") long pageNum,
            @RequestParam int pageSize) {
        return supportAgentService.roster(pageNum,pageSize);
    }

    @PreAuthorize("hasAuthority('service_m1_read')")
    @GetMapping(params={"pageNum","!pageSize"})
    public ApiResult<OpsSupportAgentService.RosterPage> roster(@RequestParam long pageNum) {
        return supportAgentService.roster(pageNum,20);
    }

    // 坐席分页列表 — M1 客服总览 读
    @PreAuthorize("hasAuthority('service_m1_read')")
    @GetMapping("/page")
    public ApiResult<SupportAgentPageView> agents(@RequestParam(required = false) Long pageNum,
            @RequestParam(required = false) Long pageSize, @RequestParam(required = false) Long groupId) {
        return supportAgentService.agents(new SupportAgentQueryRequest(pageNum, pageSize, groupId));
    }

    // 更新坐席资料 — M1 客服总览 写
    @PreAuthorize("hasAuthority('service_m1_write')")
    @PatchMapping("/{adminId}/profile")
    public ApiResult<SupportAgentProfileView> updateProfile(
            @PathVariable Long adminId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody SupportAgentProfileUpdateRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        if (!supportAgentService.canManageSupportSeats()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGEMENT_FORBIDDEN");
        }
        return supportAgentService.updateProfile(adminId, idempotencyKey, request);
    }

    // 坐席上限/接派单分配 — M1 客服总览 写
    @PreAuthorize("hasAuthority('service_m1_write')")
    @PatchMapping("/{adminId}/seat-assignment")
    public ApiResult<SupportAgentProfileView> assignSeat(
            @PathVariable Long adminId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody SupportAgentSeatAssignmentRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        if (!supportAgentService.canManageSupportSeats()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGEMENT_FORBIDDEN");
        }
        return supportAgentService.assignSeat(adminId, idempotencyKey, request);
    }

    // 指派顾问用户 — M1 客服总览 写
    @PreAuthorize("hasAuthority('service_m1_write')")
    @PostMapping("/{adminId}/assignments")
    public ApiResult<SupportAgentAssignmentView> assignAdvisorUser(
            @PathVariable Long adminId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody SupportAgentAssignmentRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        if (!supportAgentService.canManageSupportSeats()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGEMENT_FORBIDDEN");
        }
        return supportAgentService.assignAdvisorUser(adminId, idempotencyKey, request);
    }

    @PreAuthorize("hasAuthority('service_m1_write')")
    @PostMapping("/{adminId}/assignments/batch")
    public ApiResult<java.util.List<SupportAgentAssignmentView>> assignAdvisorUsers(
            @PathVariable Long adminId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody SupportAgentBatchAssignmentRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        if (!supportAgentService.canManageSupportSeats()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGEMENT_FORBIDDEN");
        }
        return supportAgentService.assignAdvisorUsers(adminId, idempotencyKey, request);
    }

    // 停用顾问指派 — M1 客服总览 写
    @PreAuthorize("hasAuthority('service_m1_write')")
    @DeleteMapping("/{adminId}/assignments/{assignmentId}")
    public ApiResult<SupportAgentAssignmentView> deactivateAdvisorAssignment(
            @PathVariable Long adminId,
            @PathVariable Long assignmentId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody SupportAgentAssignmentRequest request) {
        productionPathGuard.requireOpsWriteAllowed();
        if (!supportAgentService.canManageSupportSeats()) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "SUPPORT_SEAT_MANAGEMENT_FORBIDDEN");
        }
        return supportAgentService.deactivateAdvisorAssignment(adminId, assignmentId, idempotencyKey, request);
    }
}
