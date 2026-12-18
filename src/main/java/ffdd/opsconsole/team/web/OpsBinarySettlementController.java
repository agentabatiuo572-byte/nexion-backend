package ffdd.opsconsole.team.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.team.application.BinaryCommissionSettlementService;
import ffdd.opsconsole.team.application.BinaryCommissionSettlementService.AssignmentResult;
import ffdd.opsconsole.team.application.BinaryCommissionSettlementService.SettlementResult;
import ffdd.opsconsole.team.application.BinaryCurrentPeriodService;
import ffdd.opsconsole.team.dto.BinaryLegAssignmentRequest;
import ffdd.opsconsole.team.dto.BinarySettlementRequest;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Protected assignment reads and explicit F3 operation writers. */
@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/teams/binary")
@RequiredArgsConstructor
public class OpsBinarySettlementController {
    private final BinaryCommissionSettlementService service;
    private final BinaryCurrentPeriodService currentPeriodService;
    @org.springframework.beans.factory.annotation.Autowired private AdminIdentities adminIdentities;

    @GetMapping("/current-period")
    @PreAuthorize("hasAuthority('network_f3_read')")
    public ApiResult<Map<String, Object>> currentPeriod(Authentication authentication) {
        authenticatedAdmin(authentication);
        return ApiResult.ok(currentPeriodService.currentPeriod());
    }

    @GetMapping("/assignments")
    @PreAuthorize("hasAuthority('network_f3_read')")
    public ApiResult<BinaryCommissionSettlementService.AssignmentPage> assignments(
            @RequestParam Long ownerUserId,
            @RequestParam(required = false) Long memberUserId,
            @RequestParam(defaultValue = "ALL") String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Authentication authentication) {
        authenticatedAdmin(authentication);
        var result = service.assignments(ownerUserId, memberUserId, status, page, pageSize);
        if (result.records().stream().noneMatch(row -> "MANUAL".equals(row.assignmentSource()))) return ApiResult.ok(result);
        var directory = adminIdentities.load();
        return ApiResult.ok(new BinaryCommissionSettlementService.AssignmentPage(result.ownerUserId(), result.status(),
                result.page(), result.pageSize(), result.total(), result.records().stream().map(row -> row.withAssigner(directory)).toList()));
    }

    @PostMapping("/assignments")
    @PreAuthorize("hasAuthority('network_f3_write')")
    public ApiResult<AssignmentResult> assign(
            @Valid @RequestBody BinaryLegAssignmentRequest request,
            Authentication authentication) {
        AdminActor actor = authenticatedAdmin(authentication);
        return ApiResult.ok(service.assignLeg(
                request.ownerUserId(), request.memberUserId(), request.leg(), actor.id(), actor.username()));
    }

    /** Compatibility route for recovering an existing settlement. New manual settlements start in A2. */
    @PostMapping("/settlements")
    @PreAuthorize("hasAuthority('network_f3_write')")
    public ApiResult<SettlementResult> settle(
            @RequestHeader(OpsAdminApi.IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody BinarySettlementRequest request,
            Authentication authentication) {
        AdminActor actor = authenticatedAdmin(authentication);
        return ApiResult.ok(service.settleAsAdmin(
                request.ownerUserId(), request.settlementDate(), request.reason(),
                actor.id(), actor.username(), idempotencyKey));
    }

    private AdminActor authenticatedAdmin(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getPrincipal() == null) {
            throw new AccessDeniedException("AUTHENTICATED_ADMIN_REQUIRED");
        }
        Long adminId;
        try {
            adminId = Long.valueOf(String.valueOf(authentication.getPrincipal()));
        } catch (NumberFormatException ex) {
            throw new AccessDeniedException("AUTHENTICATED_ADMIN_REQUIRED", ex);
        }
        if (adminId <= 0 || !"ADMIN".equals(detail(authentication, "subjectType"))) {
            throw new AccessDeniedException("AUTHENTICATED_ADMIN_REQUIRED");
        }
        String username = detail(authentication, "username");
        return new AdminActor(adminId, StringUtils.hasText(username) ? username : "admin:" + adminId);
    }

    private String detail(Authentication authentication, String key) {
        if (!(authentication.getDetails() instanceof Map<?, ?> details)) return "";
        Object value = details.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private record AdminActor(Long id, String username) { }
}
