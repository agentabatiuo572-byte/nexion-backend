package ffdd.opsconsole.device.web;


import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.device.application.OpsDeviceService;
import ffdd.opsconsole.device.domain.ComputeConfigView;
import ffdd.opsconsole.device.domain.DeviceOrderDetailView;
import ffdd.opsconsole.device.domain.DeviceOrderView;
import ffdd.opsconsole.device.domain.DeviceOpsView;
import ffdd.opsconsole.device.domain.StoreDeviceView;
import ffdd.opsconsole.device.domain.DevicePhoneTierRewardView;
import ffdd.opsconsole.device.domain.DeviceReviewView;
import ffdd.opsconsole.device.domain.DeviceSkuView;
import ffdd.opsconsole.device.domain.DeviceTaskView;
import ffdd.opsconsole.device.domain.DeviceTradeinOverviewView;
import ffdd.opsconsole.device.dto.ComputeConfigParamResponse;
import ffdd.opsconsole.device.dto.ComputeConfigParamUpdateRequest;
import ffdd.opsconsole.device.dto.ComputeConfigBatchResponse;
import ffdd.opsconsole.device.dto.ComputeConfigBatchUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceBundleDiscountUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceE5ActionRequest;
import ffdd.opsconsole.device.dto.DeviceE5BatchRequest;
import ffdd.opsconsole.device.dto.DeviceEarlyAccessUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceGenerationGateArchiveRequest;
import ffdd.opsconsole.device.dto.DeviceGenerationGatePatchRequest;
import ffdd.opsconsole.device.dto.DeviceGenerationGateUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceOrderActionRequest;
import ffdd.opsconsole.device.dto.DeviceOrderQueryRequest;
import ffdd.opsconsole.device.dto.DeviceOrderStateRequest;
import ffdd.opsconsole.device.dto.DevicePhaseArchiveRequest;
import ffdd.opsconsole.device.dto.DevicePhaseUpsertRequest;
import ffdd.opsconsole.device.dto.DevicePhoneTierRewardUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceOpsQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewStatusRequest;
import ffdd.opsconsole.device.dto.DeviceReviewUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceRestoreRequest;
import ffdd.opsconsole.device.dto.DeviceSkuQueryRequest;
import ffdd.opsconsole.device.dto.DeviceSkuStatusRequest;
import ffdd.opsconsole.device.dto.DeviceSkuUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceTaskPriceRequest;
import ffdd.opsconsole.device.dto.DeviceTaskQueryRequest;
import ffdd.opsconsole.device.dto.DeviceTaskStatusRequest;
import ffdd.opsconsole.device.dto.DeviceTaskUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceTradeinActionRequest;
import ffdd.opsconsole.device.dto.E3ConfigUpdateRequest;
import ffdd.opsconsole.platform.application.PendingApprovalProjection;
import ffdd.opsconsole.platform.application.PendingApprovalProjection.PendingApproval;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/devices")
@RequiredArgsConstructor
public class OpsDeviceController {
    private final OpsDeviceService deviceService;
    @Autowired
    private PendingApprovalProjection pendingApprovals;
    @Autowired(required = false)
    private ffdd.opsconsole.user.application.RobotOpsReadService robotReads;

    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('device_e5_read')")
    public ApiResult<Map<String, Object>> overview() {
        return deviceService.overview();
    }

    @GetMapping
    @PreAuthorize("hasAuthority('device_e5_read')")
    @CustomerPhoneView(value = "records.*:userId", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<Object>> devices(DeviceOpsQueryRequest request,
            @RequestParam(defaultValue = "false") boolean includeRobots) {
        var result = devices(request);
        if (result.getCode() != 0) return ApiResult.fail(result.getCode(), result.getMessage());
        var real = result.getData();
        var projected = new PageResult<>(real.getTotal(), real.getPageNum(), real.getPageSize(),
                real.getRecords().stream().<Object>map(DeviceWithRobotFlag::new).toList());
        return ApiResult.ok(includeRobots && robotReads != null ? robotReads.devices(projected, request) : projected);
    }

    public record DeviceWithRobotFlag(@JsonUnwrapped StoreDeviceView device) {
        @com.fasterxml.jackson.annotation.JsonProperty("robot")
        public boolean robot() { return false; }
    }

    public ApiResult<PageResult<StoreDeviceView>> devices(DeviceOpsQueryRequest request) {
        return deviceService.devices(request);
    }

    @GetMapping("/phones")
    @PreAuthorize("hasAuthority('device_e5_read')")
    public ApiResult<PageResult<DeviceOpsView>> phones(DeviceOpsQueryRequest request) {
        return deviceService.phones(request);
    }

    @GetMapping("/skus")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<PageResult<DeviceSkuView>> skus(DeviceSkuQueryRequest request) {
        return deviceService.skus(request);
    }

    @GetMapping("/bundle-discount")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<Map<String, Object>> bundleDiscount() {
        return deviceService.e1BundleDiscount();
    }

    @PutMapping("/bundle-discount")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> updateBundleDiscount(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceBundleDiscountUpdateRequest request) {
        return deviceService.updateE1BundleDiscount(idempotencyKey, request);
    }

    @GetMapping("/skus/{skuId}")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<DeviceSkuView> sku(@PathVariable String skuId) {
        return deviceService.sku(skuId);
    }

    @GetMapping("/skus/phone/task-policy")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<Map<String,Object>> phoneTaskPolicy(@RequestParam(defaultValue="false") boolean classesOnly) {
        return deviceService.phoneTaskPolicy(classesOnly);
    }

    @PutMapping("/skus/phone/task-policy")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String,Object>> updatePhoneTaskPolicy(
            @RequestHeader(value=OpsAdminApi.IDEMPOTENCY_KEY_HEADER,required=false)String idempotencyKey,
            @RequestBody ffdd.opsconsole.device.dto.PhoneTaskPolicyUpdateRequest request) {
        return deviceService.updatePhoneTaskPolicy(idempotencyKey,request);
    }

    @PostMapping("/skus")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceSkuView> createSku(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceSkuUpsertRequest request) {
        return deviceService.createSku(idempotencyKey, request);
    }

    @PutMapping("/skus/{skuId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceSkuView> updateSku(
            @PathVariable String skuId,
            @RequestHeader(value = OpsAdminApi.PRODUCT_REVISION_HEADER, required = false) String expectedUpdatedAt,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceSkuUpsertRequest request) {
        return deviceService.updateSku(skuId, expectedUpdatedAt, idempotencyKey, request);
    }

    @PatchMapping("/skus/{skuId}/status")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceSkuView> updateSkuStatus(
            @PathVariable String skuId,
            @RequestHeader(value = OpsAdminApi.PRODUCT_REVISION_HEADER, required = false) String expectedUpdatedAt,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceSkuStatusRequest request) {
        return deviceService.updateSkuStatus(skuId, expectedUpdatedAt, idempotencyKey, request);
    }

    @DeleteMapping("/skus/{skuId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> deleteSku(
            @PathVariable String skuId,
            @RequestHeader(value = OpsAdminApi.PRODUCT_REVISION_HEADER, required = false) String expectedUpdatedAt,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceSkuStatusRequest request) {
        return deviceService.deleteSku(skuId, expectedUpdatedAt, idempotencyKey, request);
    }

    @GetMapping("/reviews")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<PageResult<DeviceReviewView>> reviews(DeviceReviewQueryRequest request) {
        return deviceService.reviews(request);
    }

    @PostMapping("/reviews")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceReviewView> createReview(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceReviewUpsertRequest request) {
        return deviceService.createReview(idempotencyKey, request);
    }

    @PutMapping("/reviews/{reviewId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceReviewView> updateReview(
            @PathVariable String reviewId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceReviewUpsertRequest request) {
        return deviceService.updateReview(reviewId, idempotencyKey, request);
    }

    @PatchMapping("/reviews/{reviewId}/status")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<DeviceReviewView> updateReviewStatus(
            @PathVariable String reviewId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceReviewStatusRequest request) {
        return deviceService.updateReviewStatus(reviewId, idempotencyKey, request);
    }

    @DeleteMapping("/reviews/{reviewId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> deleteReview(
            @PathVariable String reviewId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceReviewStatusRequest request) {
        return deviceService.deleteReview(reviewId, idempotencyKey, request);
    }

    @GetMapping("/tasks")
    @PreAuthorize("hasAuthority('device_e2_read')")
    public ApiResult<PageResult<DeviceTaskView>> tasks(DeviceTaskQueryRequest request) {
        return deviceService.tasks(request);
    }

    @GetMapping("/phone-tiers")
    @PreAuthorize("hasAuthority('device_e2_read')")
    public ApiResult<List<DevicePhoneTierRewardView>> phoneTierRewards() {
        return deviceService.phoneTierRewards();
    }

    @PatchMapping("/phone-tiers/{tier}")
    @PreAuthorize("hasAnyAuthority('device_e2_phone_tier_usdt','device_e2_phone_tier_nex')")
    public ApiResult<DevicePhoneTierRewardView> updatePhoneTierReward(
            @PathVariable Integer tier,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DevicePhoneTierRewardUpdateRequest request) {
        return deviceService.updatePhoneTierReward(tier, idempotencyKey, request);
    }

    @GetMapping("/compute-config")
    @PreAuthorize("hasAuthority('device_e6_read')")
    public ApiResult<ComputeConfigView> computeConfig() {
        return deviceService.computeConfig();
    }

    @PatchMapping("/compute-config/params/{paramKey}")
    @PreAuthorize("hasAnyAuthority('device_e6_write','device_e6_flag_toggle')")
    public ApiResult<ComputeConfigParamResponse> updateComputeConfigParam(
            @PathVariable String paramKey,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ComputeConfigParamUpdateRequest request) {
        return deviceService.updateComputeConfigParam(paramKey, idempotencyKey, request);
    }

    @PatchMapping("/compute-config/params")
    @PreAuthorize("hasAuthority('device_e6_write')")
    public ApiResult<ComputeConfigBatchResponse> updateComputeConfigBatch(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody ComputeConfigBatchUpdateRequest request) {
        return deviceService.updateComputeConfigBatch(idempotencyKey, request);
    }

    @PostMapping("/tasks")
    @PreAuthorize("hasAuthority('device_e2_write')")
    public ApiResult<DeviceTaskView> createTask(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTaskUpsertRequest request) {
        return deviceService.createTask(idempotencyKey, request);
    }

    @PutMapping("/tasks/{taskId}")
    @PreAuthorize("hasAuthority('device_e2_write')")
    public ApiResult<DeviceTaskView> updateTask(
            @PathVariable String taskId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTaskUpsertRequest request) {
        return deviceService.updateTask(taskId, idempotencyKey, request);
    }

    @PatchMapping("/tasks/{taskId}/price")
    @PreAuthorize("hasAuthority('device_e2_write')")
    public ApiResult<DeviceTaskView> updateTaskPrice(
            @PathVariable String taskId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTaskPriceRequest request) {
        return deviceService.updateTaskPrice(taskId, idempotencyKey, request);
    }

    @PatchMapping("/tasks/{taskId}/status")
    @PreAuthorize("hasAuthority('device_e2_write')")
    public ApiResult<DeviceTaskView> updateTaskStatus(
            @PathVariable String taskId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTaskStatusRequest request) {
        return deviceService.updateTaskStatus(taskId, idempotencyKey, request);
    }

    @DeleteMapping("/tasks/{taskId}")
    @PreAuthorize("hasAuthority('device_e2_write')")
    public ApiResult<Map<String, Object>> deleteTask(
            @PathVariable String taskId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTaskStatusRequest request) {
        return deviceService.deleteTask(taskId, idempotencyKey, request);
    }

    @GetMapping("/orders/counts")
    @PreAuthorize("hasAuthority('device_e4_read')")
    @CustomerPhoneView(value = {}, search = CustomerPhoneView.Search.CUSTOMER)
    @org.springframework.transaction.annotation.Transactional
    public ApiResult<Map<String, Object>> orderCounts(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId,
            @RequestParam(defaultValue = "false") boolean includeRobots) {
        var asOf = java.time.Instant.now().toString();
        var counts = deviceService.orderCounts(keyword, userId, createdFrom, createdTo, supportAdminId);
        if (includeRobots && robotReads != null) {
            robotReads.orderCounts(keyword, userId, createdFrom, createdTo, supportAdminId)
                    .forEach((state, quantity) -> counts.merge(state, quantity, Long::sum));
        }
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return ApiResult.ok(Map.of("asOf", asOf, "counts", counts, "total", total));
    }

    @GetMapping("/orders")
    @PreAuthorize("hasAuthority('device_e4_read')")
    @CustomerPhoneView(value = "records.*:userNo", search = CustomerPhoneView.Search.CUSTOMER)
    public ApiResult<PageResult<Object>> orders(DeviceOrderQueryRequest request,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String createdFrom,
            @RequestParam(required = false) String createdTo,
            @RequestParam(required = false) String supportAdminId,
            @RequestParam(defaultValue = "false") boolean includeRobots) {
        var result = withPendingOrderApprovals(deviceService.ordersWithCustomers(
                request, userId, createdFrom, createdTo, supportAdminId));
        if (result.getCode() != 0) return ApiResult.fail(result.getCode(), result.getMessage());
        var real = result.getData();
        var projected = new PageResult<>(real.getTotal(), real.getPageNum(), real.getPageSize(),
                real.getRecords().stream().<Object>map(row -> row).toList());
        return ApiResult.ok(includeRobots && robotReads != null
                ? robotReads.orders(projected, request, userId, createdFrom, createdTo, supportAdminId)
                : projected);
    }

    ApiResult<PageResult<PendingOrderView>> orders(DeviceOrderQueryRequest request) {
        return withPendingOrderApprovals(deviceService.orders(request));
    }

    private ApiResult<PageResult<PendingOrderView>> withPendingOrderApprovals(ApiResult<PageResult<DeviceOrderView>> result) {
        if (result.getCode() != 0) return ApiResult.fail(result.getCode(), result.getMessage());
        PageResult<DeviceOrderView> page = result.getData();
        var approvals = page.getRecords().isEmpty() ? Map.<String, PendingApproval>of()
                : pendingApprovals.read("E", "device_order", page.getRecords().stream().map(DeviceOrderView::orderNo).toList());
        var records = page.getRecords().stream()
                .map(order -> new PendingOrderView(order, approvals.get(order.orderNo())))
                .toList();
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), records));
    }

    @GetMapping("/orders/{orderNo}")
    @PreAuthorize("hasAuthority('device_e4_read')")
    @CustomerPhoneView({":userId", "order:userNo"})
    public ApiResult<?> order(@PathVariable String orderNo) {
        var result = deviceService.orderWithCustomer(orderNo);
        if (result.getCode() == 404 && robotReads != null) {
            var robot = robotReads.order(orderNo);
            if (robot != null) return ApiResult.ok(robot);
        }
        if (result.getCode() != 0) return ApiResult.fail(result.getCode(), result.getMessage());
        var detail = result.getData();
        String targetId = detail.order().orderNo();
        var approval = pendingApprovals.read("E", "device_order", List.of(targetId)).get(targetId);
        return ApiResult.ok(new PendingOrderDetailView(detail, approval));
    }

    public record PendingOrderView(@JsonUnwrapped DeviceOrderView order, PendingApproval pendingApproval) {
        @com.fasterxml.jackson.annotation.JsonProperty("robot")
        public boolean robot() { return false; }
    }

    public record PendingOrderDetailView(@JsonUnwrapped DeviceOrderDetailView detail, PendingApproval pendingApproval) {
        @com.fasterxml.jackson.annotation.JsonProperty("robot")
        public boolean robot() { return false; }
    }

    @PatchMapping("/orders/{orderNo}/refund")
    @PreAuthorize("hasAuthority('device_e4_order_refund')")
    public ApiResult<DeviceOrderView> refundOrder(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderActionRequest request) {
        return ApiResult.fail(409, "E4_REFUND_APPROVAL_REQUIRED");
    }

    @PostMapping("/orders/{orderNo}/refund")
    @PreAuthorize("hasAuthority('device_e4_order_refund')")
    public ApiResult<DeviceOrderView> refundOrderPost(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderActionRequest request) {
        return ApiResult.fail(409, "E4_REFUND_APPROVAL_REQUIRED");
    }

    @PatchMapping("/orders/{orderNo}/cancel")
    @PreAuthorize("hasAuthority('device_e4_write')")
    public ApiResult<DeviceOrderView> cancelOrder(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderActionRequest request) {
        return deviceService.cancelOrder(orderNo, idempotencyKey, request);
    }

    @PostMapping("/orders/{orderNo}/cancel")
    @PreAuthorize("hasAuthority('device_e4_write')")
    public ApiResult<DeviceOrderView> cancelOrderPost(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderActionRequest request) {
        return deviceService.cancelOrder(orderNo, idempotencyKey, request);
    }

    @PatchMapping("/orders/{orderNo}/terminal")
    @PreAuthorize("hasAuthority('device_e4_write')")
    public ApiResult<DeviceOrderView> terminalOrder(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderActionRequest request) {
        return deviceService.terminalOrder(orderNo, idempotencyKey, request);
    }

    @PatchMapping("/orders/{orderNo}/state")
    @PreAuthorize("hasAuthority('device_e4_write')")
    public ApiResult<DeviceOrderView> updateOrderState(
            @PathVariable String orderNo,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceOrderStateRequest request) {
        return deviceService.updateOrderState(orderNo, idempotencyKey, request);
    }

    @GetMapping("/e1/generation-gates")
    @PreAuthorize("hasAuthority('device_e1_read')")
    public ApiResult<Map<String, Object>> e1GenerationGates() {
        return deviceService.e1GenerationGates();
    }

    @PostMapping("/e1/phases")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> createE1Phase(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DevicePhaseUpsertRequest request) {
        return deviceService.createE1Phase(idempotencyKey, request);
    }

    @PatchMapping("/e1/phases/{phaseId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> patchE1Phase(
            @PathVariable String phaseId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DevicePhaseUpsertRequest request) {
        return deviceService.patchE1Phase(phaseId, idempotencyKey, request);
    }

    @DeleteMapping("/e1/phases/{phaseId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> archiveE1Phase(
            @PathVariable String phaseId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DevicePhaseArchiveRequest request) {
        return deviceService.archiveE1Phase(phaseId, idempotencyKey, request);
    }

    @PatchMapping("/e1/generation-gates")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> updateE1GenerationGate(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody E3ConfigUpdateRequest request) {
        return deviceService.updateE1GenerationGate(idempotencyKey, request);
    }

    @PostMapping("/e1/generation-gates")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> createE1GenerationGate(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceGenerationGateUpsertRequest request) {
        return deviceService.createE1GenerationGate(idempotencyKey, request);
    }

    @PatchMapping("/e1/generation-gates/{skuId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> patchE1GenerationGate(
            @PathVariable String skuId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceGenerationGatePatchRequest request) {
        return deviceService.patchE1GenerationGate(skuId, idempotencyKey, request);
    }

    @DeleteMapping("/e1/generation-gates/{skuId}")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> archiveE1GenerationGate(
            @PathVariable String skuId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceGenerationGateArchiveRequest request) {
        return deviceService.archiveE1GenerationGate(skuId, idempotencyKey, request);
    }

    @PatchMapping("/e1/early-access")
    @PreAuthorize("hasAuthority('device_e1_write')")
    public ApiResult<Map<String, Object>> updateE1EarlyAccess(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceEarlyAccessUpdateRequest request) {
        return deviceService.updateE1EarlyAccess(idempotencyKey, request);
    }

    @GetMapping("/e3/overview")
    @PreAuthorize("hasAuthority('device_e3_read')")
    public ApiResult<Map<String, Object>> e3Overview() {
        return deviceService.e3Overview();
    }

    @PatchMapping("/e3/config")
    @PreAuthorize("hasAuthority('device_e3_write')")
    public ApiResult<Map<String, Object>> updateE3Config(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody E3ConfigUpdateRequest request) {
        return deviceService.updateE3Config(idempotencyKey, request);
    }

    @GetMapping("/e3/tradein/overview")
    @PreAuthorize("hasAuthority('device_e3_read')")
    public ApiResult<DeviceTradeinOverviewView> e3TradeinOverview() {
        return deviceService.e3TradeinOverview();
    }

    @PostMapping("/e3/tradein/{operation}")
    @PreAuthorize("hasAuthority('device_e3_write')")
    public ApiResult<DeviceOpsView> executeTradeinAction(
            @PathVariable String operation,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTradeinActionRequest request) {
        return deviceService.executeTradeinActionBound(operation, idempotencyKey, request);
    }

    @PostMapping("/users/{userId}/tradein/{operation}")
    @PreAuthorize("hasAuthority('user_c2_write')")
    public ApiResult<DeviceOpsView> executeUserTradeinAction(
            @PathVariable Long userId,
            @PathVariable String operation,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceTradeinActionRequest request) {
        return deviceService.executeUserTradeinAction(userId, operation, idempotencyKey, request);
    }

    @PostMapping("/{deviceId}/restore")
    @PreAuthorize("hasAuthority('device_e5_write')")
    public ApiResult<DeviceOpsView> restoreDevice(
            @PathVariable Long deviceId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceRestoreRequest request) {
        return deviceService.restoreDevice(deviceId, idempotencyKey, request);
    }

    @PostMapping("/{deviceId}/activate")
    @PreAuthorize("hasAuthority('device_e5_write')")
    public ApiResult<DeviceOpsView> activateDevice(
            @PathVariable Long deviceId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5ActionRequest request) {
        return deviceService.activateE5Device(deviceId, false, idempotencyKey, request);
    }

    @PostMapping("/{deviceId}/force-activate")
    @PreAuthorize("hasAuthority('device_e5_device_force_activate')")
    public ApiResult<DeviceOpsView> forceActivateDevice(
            @PathVariable Long deviceId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5ActionRequest request) {
        return deviceService.activateE5Device(deviceId, true, idempotencyKey, request);
    }

    @PostMapping("/{deviceId}/deactivate")
    @PreAuthorize("hasAuthority('device_e5_write')")
    public ApiResult<DeviceOpsView> deactivateDevice(
            @PathVariable Long deviceId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5ActionRequest request) {
        return deviceService.deactivateE5Device(deviceId, false, idempotencyKey, request);
    }

    @PostMapping("/{deviceId}/unbind")
    @PreAuthorize("hasAuthority('device_e5_device_unbind')")
    public ApiResult<DeviceOpsView> unbindDevice(
            @PathVariable Long deviceId,
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5ActionRequest request) {
        return deviceService.deactivateE5Device(deviceId, true, idempotencyKey, request);
    }

    @PostMapping("/batch/pause")
    @PreAuthorize("hasAuthority('device_e5_write')")
    public ApiResult<Map<String, Object>> pauseDevices(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5BatchRequest request) {
        return deviceService.batchE5Devices(true, idempotencyKey, request);
    }

    @PostMapping("/batch/resume")
    @PreAuthorize("hasAuthority('device_e5_write')")
    public ApiResult<Map<String, Object>> resumeDevices(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody DeviceE5BatchRequest request) {
        return deviceService.batchE5Devices(false, idempotencyKey, request);
    }


    @GetMapping("/observability")
    @PreAuthorize("hasAuthority('device_e5_read')")
    public ApiResult<Map<String, Object>> observability() {
        return deviceService.e5Observability();
    }






}
