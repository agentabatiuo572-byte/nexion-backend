package ffdd.opsconsole.device.domain;

import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.device.dto.DeviceOrderQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceSkuQueryRequest;
import ffdd.opsconsole.device.dto.DeviceSkuUpsertRequest;
import ffdd.opsconsole.device.dto.DevicePhoneTierRewardUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceTaskQueryRequest;
import ffdd.opsconsole.device.dto.DeviceTaskUpsertRequest;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import ffdd.opsconsole.device.domain.OnboardingYieldComparisonView;

public interface DeviceCatalogRepository {
    PageResult<DeviceSkuView> pageSkus(DeviceSkuQueryRequest request);

    PageResult<DeviceSkuView> pageRecommendableSkus(DeviceSkuQueryRequest request);

    Optional<DeviceSkuView> findSku(String skuId);

    List<DeviceSkuView> findSkusByAiUnlocks(String taskId);

    DeviceSkuView createSku(String skuId, DeviceSkuUpsertRequest request, LocalDateTime now);

    Optional<DeviceSkuView> updateSku(
            String skuId, DeviceSkuUpsertRequest request, LocalDateTime expectedUpdatedAt, LocalDateTime now);

    default Optional<DeviceSkuView> updateSku(String skuId, DeviceSkuUpsertRequest request,
            LocalDateTime expectedUpdatedAt, LocalDateTime now, String catalogSeriesCode) {
        return updateSku(skuId, request, expectedUpdatedAt, now);
    }
    Optional<DeviceSkuView> updateSkuStatus(
            String skuId, String status, LocalDateTime expectedUpdatedAt, LocalDateTime now);

    boolean softDeleteSku(String skuId, LocalDateTime expectedUpdatedAt, LocalDateTime now);

    PageResult<DeviceReviewView> pageReviews(DeviceReviewQueryRequest request);

    Optional<DeviceReviewView> findReview(String reviewId);

    DeviceReviewView createReview(String reviewId, DeviceReviewUpsertRequest request, LocalDateTime now);

    Optional<DeviceReviewView> updateReview(String reviewId, DeviceReviewUpsertRequest request, LocalDateTime now);

    Optional<DeviceReviewView> updateReviewStatus(String reviewId, String status, LocalDateTime now);

    boolean softDeleteReview(String reviewId, LocalDateTime now);

    PageResult<DeviceTaskView> pageTasks(DeviceTaskQueryRequest request);

    default List<DeviceTaskView> lockTaskCatalog() {
        return pageTasks(new DeviceTaskQueryRequest(null, null, null, 1L, 100L)).getRecords();
    }

    Optional<DeviceTaskView> findTask(String taskId);

    Optional<DeviceTaskView> findTaskForUpdate(String taskId);

    DeviceTaskView createTask(String taskId, DeviceTaskUpsertRequest request, LocalDateTime now);

    Optional<DeviceTaskView> updateTask(String taskId, DeviceTaskUpsertRequest request, LocalDateTime now);

    Optional<DeviceTaskView> updateTaskPrice(String taskId, java.math.BigDecimal price, LocalDateTime now);

    Optional<DeviceTaskView> updateTaskStatus(String taskId, String status, LocalDateTime now);

    boolean softDeleteTask(String taskId, LocalDateTime now);

    List<DevicePhoneTierRewardView> listPhoneTierRewards();

    Optional<DevicePhoneTierRewardView> findPhoneTierReward(Integer tier);

    DevicePhoneTierRewardView createPhoneTierReward(
            Integer tier,
            String name,
            String note,
            java.math.BigDecimal dailyUsdt,
            java.math.BigDecimal dailyNex,
            String status,
            LocalDateTime now);

    Optional<DevicePhoneTierRewardView> updatePhoneTierReward(
            Integer tier,
            DevicePhoneTierRewardUpdateRequest request,
            LocalDateTime now);

    default List<OnboardingYieldComparisonView> listOnboardingYieldComparisons() {
        return List.of();
    }

    default boolean onboardingYieldSkuAvailable(String sku) {
        return false;
    }

    default boolean bindOnboardingYieldSku(String key, String productNo, long version, LocalDateTime now) {
        return false;
    }

    default Optional<OnboardingYieldComparisonView> findOnboardingYieldComparison(String configKey) {
        return Optional.empty();
    }

    default Optional<OnboardingYieldComparisonView> updateOnboardingYieldComparison(
            String configKey, String label, BigDecimal dailyUsdt, BigDecimal dailyNex,
            Long expectedRevision, LocalDateTime now) {
        return Optional.empty();
    }

    PageResult<DeviceOrderView> pageOrders(DeviceOrderQueryRequest request);

    record OrderStateCount(String stateKey, long quantity) {}

    default List<OrderStateCount> orderCounts(String keyword, Long userId,
            ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, Long advisorAdminId,
            ffdd.opsconsole.shared.config.BusinessDateWindow window) {
        throw new UnsupportedOperationException("Device order counts are unavailable");
    }

    default PageResult<DeviceOrderView> pageOrders(DeviceOrderQueryRequest request, Long userId,
            ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, Long advisorAdminId,
            ffdd.opsconsole.shared.config.BusinessDateWindow window) {
        if (scope != null || userId != null || advisorAdminId != null
                || window.fromInclusive() != null || window.toExclusive() != null)
            throw new UnsupportedOperationException("Filtered device orders are unavailable");
        return pageOrders(request);
    }

    Optional<DeviceOrderView> findOrder(String orderNo);

    Optional<DeviceOrderFacts> findOrderFacts(String orderNo);

    default List<DeviceOrderDetailView.OrderDevice> listOrderDevices(String orderNo) {
        return List.of();
    }

    List<DeviceOrderHistoryView> listOrderHistory(String orderNo);

    List<DeviceOrderFundingView> listOrderFunding(String orderNo);

    Optional<DeviceOrderView> updateOrderState(
            String orderNo, String expectedState, String state, LocalDateTime now);

    void recordOrderRefundReason(String orderNo, String refundReasonCode);

    void recordOrderRefundAmount(String orderNo, BigDecimal refundAmountUsdt);

    void recordOrderCloseReason(String orderNo, String closeReasonCode);

    void recordOrderHistory(
            String orderNo,
            String fromState,
            String toState,
            String reason,
            String operator,
            String idempotencyKey,
            LocalDateTime now);

    boolean rollbackOrderAssets(String orderNo, LocalDateTime now);

    default List<Long> lockRefundReplacementDeviceIds(String orderNo) {
        return List.of();
    }

    default boolean rollbackRefundedOrderAssets(String orderNo, LocalDateTime now) {
        return rollbackOrderAssets(orderNo, now);
    }

    List<DevicePhaseView> listPhases(String scope, boolean includeArchived);

    Optional<DevicePhaseView> findPhase(String scope, String phaseId);

    Optional<DevicePhaseView> findPhaseByLabel(String scope, String label);

    DevicePhaseView savePhase(
            String scope,
            String currentPhaseId,
            String label,
            String meta,
            String skus,
            Integer sortOrder,
            String status,
            LocalDateTime now);

    boolean archivePhase(String scope, String phaseId, LocalDateTime now);

    void backfillPhaseReferences(String scope, LocalDateTime now);

    int countSkusByUnlockPhase(String phaseId);

    int countGenerationGatesByPhase(String phaseId);

    List<DeviceGenerationGateView> listGenerationGates(boolean includeArchived);

    Optional<DeviceGenerationGateView> findGenerationGate(String skuId);

    DeviceGenerationGateView saveGenerationGate(
            String skuId,
            String name,
            Integer releaseMonth,
            String phase,
            BigDecimal discount,
            Boolean eligibility,
            Integer phaseOffset,
            Boolean forceUnlock,
            String status,
            LocalDateTime now);

    boolean archiveGenerationGate(String skuId, LocalDateTime now);
}
