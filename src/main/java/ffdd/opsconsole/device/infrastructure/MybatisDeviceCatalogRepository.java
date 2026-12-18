package ffdd.opsconsole.device.infrastructure;


import lombok.RequiredArgsConstructor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.device.domain.DeviceCatalogRepository;
import ffdd.opsconsole.device.domain.DeviceGenerationGateView;
import ffdd.opsconsole.device.domain.DeviceOrderFacts;
import ffdd.opsconsole.device.domain.DeviceOrderDetailView.OrderDevice;
import ffdd.opsconsole.device.domain.DeviceOrderFundingView;
import ffdd.opsconsole.device.domain.DeviceOrderHistoryView;
import ffdd.opsconsole.device.domain.DeviceOrderView;
import ffdd.opsconsole.device.domain.DevicePhaseView;
import ffdd.opsconsole.device.domain.DevicePhoneTierRewardView;
import ffdd.opsconsole.device.domain.OnboardingYieldComparisonView;
import ffdd.opsconsole.device.domain.DevicePurchaseGateView;
import ffdd.opsconsole.device.domain.DeviceReviewView;
import ffdd.opsconsole.device.domain.DeviceSkuView;
import ffdd.opsconsole.device.domain.ProductInventoryMode;
import ffdd.opsconsole.device.domain.DeviceTaskView;
import ffdd.opsconsole.device.dto.DeviceOrderQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewQueryRequest;
import ffdd.opsconsole.device.dto.DeviceReviewUpsertRequest;
import ffdd.opsconsole.device.dto.DevicePhoneTierRewardUpdateRequest;
import ffdd.opsconsole.device.dto.DeviceSkuQueryRequest;
import ffdd.opsconsole.device.dto.DeviceSkuUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceTaskQueryRequest;
import ffdd.opsconsole.device.dto.DeviceTaskUpsertRequest;
import ffdd.opsconsole.device.mapper.DeviceCatalogMapper;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.shared.i18n.ProductTaglines;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

@Repository
public class MybatisDeviceCatalogRepository implements DeviceCatalogRepository {
    private static final Pattern FIRST_DECIMAL = Pattern.compile("[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?");
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    private final DeviceCatalogMapper mapper;
    private final ObjectMapper objectMapper;
    private final ffdd.opsconsole.device.mapper.TaskSchedulingPolicyMapper taskScheduling;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.device.application.SimulatedTaskPolicyService simulationPolicies;

    public MybatisDeviceCatalogRepository(DeviceCatalogMapper mapper, ObjectMapper objectMapper) {
        this(mapper, objectMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MybatisDeviceCatalogRepository(DeviceCatalogMapper mapper, ObjectMapper objectMapper,
            ffdd.opsconsole.device.mapper.TaskSchedulingPolicyMapper taskScheduling) {
        this.mapper = mapper; this.objectMapper = objectMapper; this.taskScheduling = taskScheduling;
    }

    @ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.HttpOnly
    private boolean httpOnly;

    @PostConstruct
    void ensureSchema() {
        if (httpOnly) {
            if (mapper.taskRewardScale() < 6) {
                throw new IllegalStateException("TASK_REWARD_SCALE_MIGRATION_REQUIRED");
            }
            return;
        }
        mapper.createSkuTable();
        if (mapper.countSkuDocumentTitleColumn() == 0) mapper.addSkuDocumentTitleColumn();
        if (mapper.countSkuDocumentUrlColumn() == 0) mapper.addSkuDocumentUrlColumn();
        if (mapper.countSkuTaglineTranslationsColumn() == 0) mapper.addSkuTaglineTranslationsColumn();
        if (mapper.countProductTaglineTranslationsColumn() == 0) mapper.addProductTaglineTranslationsColumn();
        if (mapper.productUpdatedAtPrecision() < 6) {
            mapper.widenProductUpdatedAtPrecision();
        }
        if (mapper.countSkuPurchaseGateColumn() == 0) {
            mapper.addSkuPurchaseGateColumn();
            // Only the legacy schema migration needs defaults; existing null is an approved no-gate value.
            mapper.seedGen2PurchaseGatesIfMissing();
        }
        mapper.widenSkuUnlockPhaseColumn();
        if (mapper.countSkuUnlockPhaseIdColumn() == 0) {
            mapper.addSkuUnlockPhaseIdColumn();
        }
        if (mapper.countSkuImageAssetIdColumn() == 0) {
            mapper.addSkuImageAssetIdColumn();
        }
        mapper.widenSkuImageAssetIdColumn();
        if (mapper.countSkuImageObjectKeyColumn() == 0) {
            mapper.addSkuImageObjectKeyColumn();
        }
        mapper.widenSkuImageObjectKeyColumn();
        if (mapper.countSkuImagePreviewUrlColumn() == 0) {
            mapper.addSkuImagePreviewUrlColumn();
        }
        mapper.widenSkuImagePreviewUrlColumn();
        mapper.backfillProductUnlockPhasesFromSkuMetadata();
        mapper.createReviewTable();
        mapper.createTaskTable();
        if (mapper.countTaskExtensionColumn() == 0) {
            mapper.addTaskExtensionColumns();
        }
        if (mapper.taskRewardScale() < 6) {
            if (mapper.oversizedTaskRewardCount() > 0) throw new IllegalStateException("TASK_REWARD_SCALE_MIGRATION_OVERFLOW");
            mapper.widenTaskRewardScale();
        }
        if (taskScheduling != null) taskScheduling.ensureSchema();
        mapper.backfillDefaultTaskExtensions();
        mapper.normalizeLegacyTaskClasses();
        mapper.createPhoneTierRewardTable();
        mapper.createOrderStateHistoryTable();
        mapper.createGenerationGateTable();
        mapper.widenGenerationGatePhaseColumn();
        if (mapper.countGenerationGatePhaseIdColumn() == 0) {
            mapper.addGenerationGatePhaseIdColumn();
        }
        mapper.createPhaseTable();
        if (mapper.countPhaseIdColumn() > 0) {
            mapper.makeLegacyPhaseIdNullable();
        }
        if (mapper.countPhaseLabelIndex() == 0) {
            mapper.addPhaseLabelIndex();
        }
    }

    @Override
    public PageResult<DeviceSkuView> pageSkus(DeviceSkuQueryRequest request) {
        String status = request == null ? null : normalizeLower(request.status());
        String keyword = request == null ? null : normalize(request.keyword());
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        long offset = (pageNum - 1) * pageSize;
        long total = mapper.countSkus(status, keyword);
        List<DeviceSkuView> records = skuViews(mapper.pageSkus(status, keyword, pageSize, offset));
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public PageResult<DeviceSkuView> pageRecommendableSkus(DeviceSkuQueryRequest request) {
        String keyword = request == null ? null : normalize(request.keyword());
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        long total = mapper.countRecommendableSkus(keyword);
        List<DeviceSkuView> records = skuViews(mapper.pageRecommendableSkus(keyword, pageSize, (pageNum - 1) * pageSize));
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public Optional<DeviceSkuView> findSku(String skuId) {
        return Optional.ofNullable(mapper.findSku(skuId)).map(this::skuView);
    }

    @Override
    public List<DeviceSkuView> findSkusByAiUnlocks(String taskId) {
        return skuViews(mapper.findSkusByAiUnlocks(taskId));
    }

    @Override
    public DeviceSkuView createSku(String skuId, DeviceSkuUpsertRequest request, LocalDateTime now) {
        DeviceCatalogMapper.SkuWrite write = skuWrite(skuId, request, now, now);
        mapper.insertSku(write);
        mapper.insertSkuMetadata(write);
        persistTaglineTranslations(skuId, request.taglineTranslations());
        return findSku(skuId).orElseThrow();
    }

    @Override
    public Optional<DeviceSkuView> updateSku(
            String skuId, DeviceSkuUpsertRequest request, LocalDateTime expectedUpdatedAt, LocalDateTime now) {
        return updateSku(skuId, request, expectedUpdatedAt, now, null);
    }

    @Override
    public Optional<DeviceSkuView> updateSku(String skuId, DeviceSkuUpsertRequest request,
            LocalDateTime expectedUpdatedAt, LocalDateTime now, String catalogSeriesCode) {
        DeviceCatalogMapper.SkuWrite write = skuWrite(skuId, request, null, now);
        int updated = mapper.updateSku(write, expectedUpdatedAt, catalogSeriesCode);
        if (updated > 0) {
            mapper.upsertSkuMetadata(write);
            persistTaglineTranslations(skuId, request.taglineTranslations());
        }
        return updated == 0 ? Optional.empty() : findSku(skuId);
    }

    @Override
    public Optional<DeviceSkuView> updateSkuStatus(
            String skuId, String status, LocalDateTime expectedUpdatedAt, LocalDateTime now) {
        int updated = mapper.updateSkuStatus(skuId, status, expectedUpdatedAt, now);
        if (updated > 0) {
            mapper.updateSkuMetadataStatus(skuId, status, now);
        }
        return updated == 0 ? Optional.empty() : findSku(skuId);
    }

    @Override
    public boolean softDeleteSku(String skuId, LocalDateTime expectedUpdatedAt, LocalDateTime now) {
        int deleted = mapper.softDeleteSku(skuId, expectedUpdatedAt, now);
        if (deleted > 0) {
            mapper.softDeleteSkuMetadata(skuId, now);
        }
        return deleted > 0;
    }

    @Override
    public PageResult<DeviceReviewView> pageReviews(DeviceReviewQueryRequest request) {
        String skuId = request == null ? null : normalize(request.skuId());
        String status = request == null ? null : normalizeLower(request.status());
        Integer rating = request == null ? null : request.rating();
        String keyword = request == null ? null : normalize(request.keyword());
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        long offset = (pageNum - 1) * pageSize;
        long total = mapper.countReviews(skuId, status, rating, keyword);
        List<DeviceReviewView> records = mapper.pageReviews(skuId, status, rating, keyword, pageSize, offset);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public Optional<DeviceReviewView> findReview(String reviewId) {
        return Optional.ofNullable(mapper.findReview(reviewId));
    }

    @Override
    public DeviceReviewView createReview(String reviewId, DeviceReviewUpsertRequest request, LocalDateTime now) {
        mapper.insertReview(reviewWrite(reviewId, request, now, now));
        return findReview(reviewId).orElseThrow();
    }

    @Override
    public Optional<DeviceReviewView> updateReview(String reviewId, DeviceReviewUpsertRequest request, LocalDateTime now) {
        int updated = mapper.updateReview(reviewWrite(reviewId, request, null, now));
        return updated == 0 ? Optional.empty() : findReview(reviewId);
    }

    @Override
    public Optional<DeviceReviewView> updateReviewStatus(String reviewId, String status, LocalDateTime now) {
        int updated = mapper.updateReviewStatus(reviewId, status, now);
        return updated == 0 ? Optional.empty() : findReview(reviewId);
    }

    @Override
    public boolean softDeleteReview(String reviewId, LocalDateTime now) {
        return mapper.softDeleteReview(reviewId, now) > 0;
    }

    @Override
    public PageResult<DeviceTaskView> pageTasks(DeviceTaskQueryRequest request) {
        String status = request == null ? null : normalizeLower(request.status());
        String keyword = request == null ? null : normalize(request.keyword());
        String taskClass = request == null ? null : normalize(request.taskClass());
        if (StringUtils.hasText(taskClass)) {
            taskClass = taskClass.toUpperCase(java.util.Locale.ROOT);
        }
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        long offset = (pageNum - 1) * pageSize;
        long total = mapper.countTasks(status, keyword, taskClass);
        return new PageResult<>(total, pageNum, pageSize,
                withTaskPolicies(mapper.pageTasks(status, keyword, taskClass, pageSize, offset)));
    }

    @Override
    public List<DeviceTaskView> lockTaskCatalog() {
        return withTaskPolicies(mapper.lockTaskCatalog());
    }

    private List<DeviceTaskView> withTaskPolicies(List<DeviceTaskView> records) {
        if (taskScheduling != null && records != null && !records.isEmpty()) {
            var policies = taskScheduling.findMany(records.stream().map(DeviceTaskView::taskId).toList()).stream()
                    .collect(java.util.stream.Collectors.toMap(
                            ffdd.opsconsole.device.mapper.TaskSchedulingPolicyMapper.Policy::taskId,
                            ffdd.opsconsole.device.mapper.TaskSchedulingPolicyMapper.Policy::settings));
            records = records.stream().map(task -> policies.containsKey(task.taskId())
                    ? task.withScheduling(policies.get(task.taskId())) : task).toList();
        }
        var simulations=simulationPolicies.typeViews(records.stream().map(DeviceTaskView::taskId).toList());
        return records.stream().map(task -> task.withSimulation(simulations.get(task.taskId()))).toList();
    }

    @Override
    public Optional<DeviceTaskView> findTask(String taskId) {
        return Optional.ofNullable(withTaskScheduling(mapper.findTask(taskId)));
    }

    @Override
    public Optional<DeviceTaskView> findTaskForUpdate(String taskId) {
        return Optional.ofNullable(withTaskScheduling(mapper.findTaskForUpdate(taskId)));
    }

    @Override
    public DeviceTaskView createTask(String taskId, DeviceTaskUpsertRequest request, LocalDateTime now) {
        var settings = ffdd.opsconsole.device.domain.TaskSchedulingSettings.defaults(request.taskClass(), request.model()).merge(request);
        mapper.insertTask(taskWrite(taskId, request, now, now));
        if (request.hasSchedulingSettings()) saveTaskScheduling(taskId, settings);
        return findTask(taskId).orElseThrow();
    }

    @Override
    public Optional<DeviceTaskView> updateTask(String taskId, DeviceTaskUpsertRequest request, LocalDateTime now) {
        var before = findTask(taskId);
        if (before.isEmpty()) return Optional.empty();
        var settings = before.get().scheduling().merge(request);
        int updated = mapper.updateTask(taskWrite(taskId, request, now, now));
        if (updated != 0 && request.hasSchedulingSettings()) saveTaskScheduling(taskId, settings);
        return updated == 0 ? Optional.empty() : findTask(taskId);
    }

    private DeviceTaskView withTaskScheduling(DeviceTaskView task) {
        if (task == null || taskScheduling == null) return task;
        var policy = taskScheduling.find(task.taskId());
        var result=policy == null ? task : task.withScheduling(policy.settings());
        return result.withSimulation(simulationPolicies.typeView(task.taskId()));
    }

    private void saveTaskScheduling(String taskId, ffdd.opsconsole.device.domain.TaskSchedulingSettings settings) {
        if (taskScheduling == null) throw new IllegalStateException("TASK_SCHEDULING_REPOSITORY_REQUIRED");
        taskScheduling.save(taskId, settings);
    }

    @Override
    public Optional<DeviceTaskView> updateTaskPrice(String taskId, BigDecimal price, LocalDateTime now) {
        int updated = mapper.updateTaskPrice(taskId, valueOrZero(price), now);
        return updated == 0 ? Optional.empty() : findTask(taskId);
    }

    @Override
    public Optional<DeviceTaskView> updateTaskStatus(String taskId, String status, LocalDateTime now) {
        int updated = mapper.updateTaskStatus(taskId, taskStatus(status), now);
        return updated == 0 ? Optional.empty() : findTask(taskId);
    }

    @Override
    public boolean softDeleteTask(String taskId, LocalDateTime now) {
        return mapper.softDeleteTask(taskId, now) > 0;
    }

    @Override
    public List<DevicePhoneTierRewardView> listPhoneTierRewards() {
        return mapper.listPhoneTierRewards();
    }

    @Override
    public Optional<DevicePhoneTierRewardView> findPhoneTierReward(Integer tier) {
        return Optional.ofNullable(mapper.findPhoneTierReward(tier));
    }

    @Override
    public DevicePhoneTierRewardView createPhoneTierReward(
            Integer tier,
            String name,
            String note,
            BigDecimal dailyUsdt,
            BigDecimal dailyNex,
            String status,
            LocalDateTime now) {
        mapper.insertPhoneTierReward(phoneTierRewardWrite(tier, name, note, dailyUsdt, dailyNex, status, now, now));
        return findPhoneTierReward(tier).orElseThrow();
    }

    @Override
    public Optional<DevicePhoneTierRewardView> updatePhoneTierReward(
            Integer tier,
            DevicePhoneTierRewardUpdateRequest request,
            LocalDateTime now) {
        DevicePhoneTierRewardView before = findPhoneTierReward(tier).orElse(null);
        if (before == null) {
            return Optional.empty();
        }
        BigDecimal dailyUsdt = request.dailyUsdt() == null ? before.dailyUsdt() : valueOrZero(request.dailyUsdt());
        BigDecimal dailyNex = request.dailyNex() == null ? before.dailyNex() : valueOrZero(request.dailyNex());
        int updated = mapper.updatePhoneTierReward(phoneTierRewardWrite(
                before.tier(),
                before.name(),
                before.note(),
                dailyUsdt,
                dailyNex,
                before.status(),
                before.createdAt(),
                now), request.expectedRevision());
        return updated == 0 ? Optional.empty() : findPhoneTierReward(tier);
    }

    @Override
    public List<OnboardingYieldComparisonView> listOnboardingYieldComparisons() {
        return mapper.listOnboardingYieldComparisons();
    }

    @Override
    public boolean onboardingYieldSkuAvailable(String sku) {
        return mapper.onboardingYieldSkuAvailable(sku);
    }

    @Override
    public boolean bindOnboardingYieldSku(String key, String productNo, long version, LocalDateTime now) {
        return mapper.bindOnboardingYieldSku(key,productNo,version,now) == 1;
    }

    @Override
    public Optional<OnboardingYieldComparisonView> findOnboardingYieldComparison(String configKey) {
        return Optional.ofNullable(mapper.findOnboardingYieldComparison(configKey));
    }

    @Override
    public Optional<OnboardingYieldComparisonView> updateOnboardingYieldComparison(
            String configKey, String label, BigDecimal dailyUsdt, BigDecimal dailyNex,
            Long expectedRevision, LocalDateTime now) {
        int updated = mapper.updateOnboardingYieldComparison(
                configKey, label, dailyUsdt, dailyNex, expectedRevision, now);
        return updated == 0 ? Optional.empty() : findOnboardingYieldComparison(configKey);
    }

    @Override
    public List<OrderStateCount> orderCounts(String keyword, Long userId,
            ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, Long advisorAdminId,
            BusinessDateWindow window) {
        if (userId != null && userId <= 0)
            throw new ffdd.opsconsole.shared.exception.BizException(422, "E4_USER_ID_INVALID");
        return mapper.orderCounts(normalize(keyword), userId, scope, advisorAdminId, window);
    }

    @Override
    public PageResult<DeviceOrderView> pageOrders(DeviceOrderQueryRequest request) {
        return pageOrders(request, null, null, null, BusinessDateWindow.parse(null, null));
    }

    @Override
    public PageResult<DeviceOrderView> pageOrders(DeviceOrderQueryRequest request, Long userId,
            ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, Long advisorAdminId,
            BusinessDateWindow window) {
        String state = request == null ? null : normalizeLower(request.state());
        String keyword = request == null ? null : normalize(request.keyword());
        if (userId != null && userId <= 0)
            throw new ffdd.opsconsole.shared.exception.BizException(422, "E4_USER_ID_INVALID");
        long pageNum = normalizePage(request == null ? null : request.pageNum());
        long pageSize = normalizeSize(request == null ? null : request.pageSize());
        long offset = (pageNum - 1) * pageSize;
        long total = mapper.countOrders(state, keyword, userId, scope, advisorAdminId, window);
        List<DeviceOrderView> records = mapper.pageOrders(state, keyword, userId, scope, advisorAdminId,
                window, pageSize, offset);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public Optional<DeviceOrderView> findOrder(String orderNo) {
        return Optional.ofNullable(mapper.findOrder(orderNo));
    }

    @Override
    public Optional<DeviceOrderFacts> findOrderFacts(String orderNo) {
        return Optional.ofNullable(mapper.findOrderFacts(orderNo));
    }

    @Override
    public List<OrderDevice> listOrderDevices(String orderNo) {
        return mapper.listOrderDevices(orderNo);
    }

    @Override
    public List<DeviceOrderHistoryView> listOrderHistory(String orderNo) {
        return mapper.listOrderHistory(orderNo);
    }

    @Override
    public List<DeviceOrderFundingView> listOrderFunding(String orderNo) {
        return mapper.listOrderFunding(orderNo);
    }

    @Override
    public Optional<DeviceOrderView> updateOrderState(
            String orderNo, String expectedState, String state, LocalDateTime now) {
        int updated = mapper.updateOrderState(orderNo, expectedState, state, now);
        return updated == 0 ? Optional.empty() : findOrder(orderNo);
    }

    @Override
    public void recordOrderRefundReason(String orderNo, String refundReasonCode) {
        mapper.updateOrderRefundReason(orderNo, refundReasonCode);
    }

    @Override
    public void recordOrderRefundAmount(String orderNo, BigDecimal refundAmountUsdt) {
        if (mapper.updateOrderRefundAmount(orderNo, refundAmountUsdt) != 1) {
            throw new ffdd.opsconsole.shared.exception.BizException(409, "ORDER_REFUND_AMOUNT_CONFLICT");
        }
    }

    @Override
    public void recordOrderCloseReason(String orderNo, String closeReasonCode) {
        mapper.updateOrderCloseReason(orderNo, closeReasonCode);
    }

    @Override
    public void recordOrderHistory(
            String orderNo,
            String fromState,
            String toState,
            String reason,
            String operator,
            String idempotencyKey,
            LocalDateTime now) {
        mapper.insertOrderHistory(orderNo, fromState, toState, reason, operator, idempotencyKey, now);
    }

    @Override
    public boolean rollbackOrderAssets(String orderNo, LocalDateTime now) {
        return rollbackOrderAssets(orderNo, now, false);
    }

    @Override
    public List<Long> lockRefundReplacementDeviceIds(String orderNo) {
        return mapper.lockRefundReplacementDeviceIds(orderNo);
    }

    @Override
    public boolean rollbackRefundedOrderAssets(String orderNo, LocalDateTime now) {
        return rollbackOrderAssets(orderNo, now, true);
    }

    private boolean rollbackOrderAssets(String orderNo, LocalDateTime now, boolean refunded) {
        DeviceCatalogMapper.OrderRestockPlan plan = mapper.orderRestockPlan(orderNo);
        if (plan == null || plan.orderQuantity() == null || plan.orderQuantity() <= 0) {
            return false;
        }
        boolean restock = !Boolean.FALSE.equals(plan.inventoryReserved());
        if (!refunded && !restock) return true;
        mapper.rollbackOrderDevices(orderNo, now);
        if (refunded) mapper.stopRefundedOrderTasks(orderNo, now);
        if (!restock) return true;
        String orderType = plan.orderType() == null
                ? ""
                : plan.orderType().trim().toUpperCase(java.util.Locale.ROOT);
        long itemRows = plan.itemRows() == null ? 0L : plan.itemRows();
        if (itemRows == 0L) {
            return "SINGLE".equals(orderType) && mapper.restockOrderProduct(orderNo, now) == 1;
        }
        if (!java.util.Set.of("SINGLE", "BUNDLE", "TRADE_IN", "CAPACITY_KEEP", "TRIAL_CONVERT").contains(orderType)) {
            return false;
        }
        long validItemQuantity = plan.validItemQuantity() == null ? 0L : plan.validItemQuantity();
        long invalidItemRows = plan.invalidItemRows() == null ? 0L : plan.invalidItemRows();
        long productGroups = plan.productGroups() == null ? 0L : plan.productGroups();
        boolean complete = invalidItemRows == 0L
                && validItemQuantity == plan.orderQuantity().longValue()
                && productGroups > 0L;
        if ("BUNDLE".equals(orderType)) {
            complete = complete && plan.itemCount() != null
                    && plan.itemCount() >= 2 && plan.itemCount() <= 8 && plan.orderQuantity() <= 100
                    && itemRows == plan.itemCount().longValue() && productGroups == itemRows;
        } else if ("TRADE_IN".equals(orderType) || "CAPACITY_KEEP".equals(orderType)) {
            complete = complete
                    && plan.itemCount() != null
                    && plan.itemCount().longValue() == plan.orderQuantity().longValue()
                    && itemRows == plan.itemCount().longValue();
        }
        return complete && mapper.restockOrderItemProducts(orderNo, now) == productGroups;
    }

    @Override
    public List<DevicePhaseView> listPhases(String scope, boolean includeArchived) {
        return mapper.listPhases(scope, includeArchived);
    }

    @Override
    public Optional<DevicePhaseView> findPhase(String scope, String phaseId) {
        return Optional.ofNullable(mapper.findPhase(scope, phaseId));
    }

    @Override
    public Optional<DevicePhaseView> findPhaseByLabel(String scope, String label) {
        return Optional.ofNullable(mapper.findPhaseByLabel(scope, label));
    }

    @Override
    public DevicePhaseView savePhase(
            String scope,
            String currentPhaseId,
            String label,
            String meta,
            String skus,
            Integer sortOrder,
            String status,
            LocalDateTime now) {
        String current = normalize(currentPhaseId);
        LocalDateTime createdAt = StringUtils.hasText(current)
                ? findPhase(scope, current).map(DevicePhaseView::createdAt).orElse(now)
                : now;
        DeviceCatalogMapper.PhaseWrite write = new DeviceCatalogMapper.PhaseWrite(
                scope,
                label,
                blankToNull(meta),
                blankToNull(skus),
                sortOrder == null ? 0 : sortOrder,
                status,
                createdAt,
                now);
        if (StringUtils.hasText(current)) {
            mapper.updatePhase(current, write);
            return findPhase(scope, current).orElseThrow();
        } else {
            mapper.upsertPhase(write);
            return findPhaseByLabel(scope, label).orElseThrow();
        }
    }

    @Override
    public boolean archivePhase(String scope, String phaseId, LocalDateTime now) {
        return mapper.archivePhase(scope, phaseId, now) > 0;
    }

    @Override
    public void backfillPhaseReferences(String scope, LocalDateTime now) {
        if (mapper.countPhaseIdColumn() > 0) {
            mapper.backfillSkuUnlockPhaseIdsByLegacyPhaseId(scope, now);
            mapper.backfillProductUnlockPhasesByLegacyId(scope, now);
            mapper.backfillGenerationGatePhaseIdsByLegacyPhaseId(scope, now);
        }
        mapper.backfillSkuUnlockPhaseIdsByLabel(scope, now);
        mapper.backfillProductUnlockPhasesByLabel(scope, now);
        mapper.backfillGenerationGatePhaseIdsByLabel(scope, now);
    }

    @Override
    public int countSkusByUnlockPhase(String phaseId) {
        return mapper.countSkusByUnlockPhase(phaseId);
    }

    @Override
    public int countGenerationGatesByPhase(String phaseId) {
        return mapper.countGenerationGatesByPhase(phaseId);
    }

    @Override
    public List<DeviceGenerationGateView> listGenerationGates(boolean includeArchived) {
        return mapper.listGenerationGates(includeArchived);
    }

    @Override
    public Optional<DeviceGenerationGateView> findGenerationGate(String skuId) {
        return Optional.ofNullable(mapper.findGenerationGate(skuId));
    }

    @Override
    public DeviceGenerationGateView saveGenerationGate(
            String skuId,
            String name,
            Integer releaseMonth,
            String phase,
            BigDecimal discount,
            Boolean eligibility,
            Integer phaseOffset,
            Boolean forceUnlock,
            String status,
            LocalDateTime now) {
        LocalDateTime createdAt = findGenerationGate(skuId).map(DeviceGenerationGateView::createdAt).orElse(now);
        mapper.upsertGenerationGate(new DeviceCatalogMapper.GenerationGateWrite(
                skuId,
                name,
                releaseMonth,
                phaseIdOrNull(phase),
                valueOrZero(discount),
                Boolean.TRUE.equals(eligibility),
                phaseOffset == null ? 0 : phaseOffset,
                Boolean.TRUE.equals(forceUnlock),
                status,
                createdAt,
                now));
        return findGenerationGate(skuId).orElseThrow();
    }

    @Override
    public boolean archiveGenerationGate(String skuId, LocalDateTime now) {
        return mapper.archiveGenerationGate(skuId, now) > 0;
    }

    private List<DeviceSkuView> skuViews(List<DeviceCatalogMapper.SkuRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        Map<String, String> translations = new java.util.HashMap<>();
        List<DeviceCatalogMapper.SkuTaglineTranslations> stored = mapper.findTaglineTranslationsBySkus(
                rows.stream().map(DeviceCatalogMapper.SkuRow::skuId).toList());
        if (stored != null) {
            for (DeviceCatalogMapper.SkuTaglineTranslations row : stored) {
                translations.put(row.skuId(), row.taglineTranslationsJson());
            }
        }
        return rows.stream().map(row -> skuView(row, translations.get(row.skuId()))).toList();
    }

    private DeviceSkuView skuView(DeviceCatalogMapper.SkuRow row) {
        return skuView(row, mapper.findTaglineTranslations(row.skuId()));
    }

    private void persistTaglineTranslations(String skuId, JsonNode translations) {
        if (translations == null) return;
        String json = ProductTaglines.jsonFromNode(translations);
        mapper.updateProductTaglineTranslations(skuId, json);
        mapper.updateSkuTaglineTranslations(skuId, json);
    }

    private DeviceSkuView skuView(DeviceCatalogMapper.SkuRow row, String taglineTranslationsJson) {
        var gate = purchaseGate(row.purchaseGateJson());
        Long held = gate != null && gate.quotaCap() != null && gate.quotaSold() != null ? row.purchaseQuotaHeld() : null;
        Long remaining = held == null ? null : Math.max(0, gate.quotaCap() - gate.quotaSold() - held);
        return new DeviceSkuView(
                row.skuId(),
                row.name(),
                row.tier(),
                row.tagline(),
                row.badge(),
                row.gpu(),
                row.vram(),
                row.hashRate(),
                row.power(),
                row.datacenter(),
                row.uptime(),
                row.warranty(),
                row.phoneDailyEarn(),
                row.phoneDailyEarnNex(),
                row.price(),
                row.dailyEarn(),
                row.dailyEarnNex(),
                row.shareYieldMin(),
                row.shareYieldMax(),
                row.baseRate(),
                row.sold(),
                ProductInventoryMode.isUnlimited(row.inventoryMode()) ? null : row.stock(),
                row.rating(),
                row.reviews(),
                row.aiImageGenPerMin(),
                row.aiLlmTokensPerSec(),
                row.aiVideoMinPerHour(),
                row.aiFineTuneMins(),
                row.aiUnlocks(),
                features(row.featuresJson()),
                row.generation(),
                row.lifecycle(),
                row.supersededBy(),
                row.tradeinDiscount(),
                row.unlockPhase(),
                gate,
                row.imageAssetId(),
                row.imageObjectKey(),
                row.imagePreviewUrl(),
                row.tag(),
                row.status(),
                row.publishBlocked(),
                row.publishBlockReason(),
                row.createdAt(),
                row.updatedAt(),
                row.productType(),
                row.inventoryMode(),
                Boolean.TRUE.equals(row.trialEligible()), row.specDocumentTitle(), row.specDocumentUrl(), row.computePoints(),null,0,null,
                row.monthlyTargetUsdt(),row.monthlyTargetBandPct(),
                row.monthlyTargetUsdt()==null?null:ffdd.opsconsole.shared.capacity.MonthlyTargetProjection.daily(row.monthlyTargetUsdt()),
                row.monthlyTargetUsdt()==null||!"Share".equals(row.tier())?null:row.shareYieldMin(),
                row.monthlyTargetUsdt()==null||!"Share".equals(row.tier())?null:row.shareYieldMax(), row.seriesCode(), row.seriesLocked(), held, remaining,
                StringUtils.hasText(taglineTranslationsJson) ? ProductTaglines.read(taglineTranslationsJson) : null,
                row.displaySoldBase(), row.liveActivityVisible(), row.storeSortOrder()).withTaskPolicy(simulationPolicies.productView(row.skuId()));
    }

    private DeviceCatalogMapper.SkuWrite skuWrite(String skuId, DeviceSkuUpsertRequest request,
                                                  LocalDateTime createdAt, LocalDateTime updatedAt) {
        return new DeviceCatalogMapper.SkuWrite(
                skuId,
                request.name().trim(),
                blankToNull(request.tier()),
                blankToNull(request.tagline()),
                blankToNull(request.badge()),
                blankToNull(request.gpu()),
                blankToNull(request.vram()),
                blankToNull(request.hashRate()),
                blankToNull(request.power()),
                blankToNull(request.datacenter()),
                blankToNull(request.uptime()),
                blankToNull(request.warranty()),
                request.phoneDailyEarn(),
                request.phoneDailyEarnNex(),
                valueOrZero(request.price()),
                valueOrZero(request.dailyEarn()),
                valueOrZero(request.dailyEarnNex()),
                request.shareYieldMin(),
                request.shareYieldMax(),
                blankToNull(request.baseRate()),
                request.sold(),
                StringUtils.hasText(request.stock()) ? request.stock().trim() : "0",
                request.rating(),
                request.reviews(),
                request.aiImageGenPerMin(),
                request.aiLlmTokensPerSec(),
                request.aiVideoMinPerHour(),
                request.aiFineTuneMins(),
                blankToNull(request.aiUnlocks()),
                featuresJson(request.features()),
                request.generation(),
                blankToNull(request.lifecycle()),
                blankToNull(request.supersededBy()),
                request.tradeinDiscount(),
                phaseIdOrNull(request.unlockPhase()),
                purchaseGateJson(request.purchaseGate()),
                blankToNull(request.imageAssetId()),
                blankToNull(request.imageObjectKey()),
                blankToNull(request.imagePreviewUrl()),
                blankToNull(request.tag()),
                skuStatus(request.status()),
                firstDecimal(request.hashRate()),
                firstInteger(request.vram()),
                ProductInventoryMode.isUnlimited(request.inventoryMode()) ? 0 : stockQuantity(request.stock()),
                request.inventoryMode().trim().toUpperCase(java.util.Locale.ROOT),
                Boolean.TRUE.equals(request.trialEligible()),
                createdAt,
                updatedAt, blankToNull(request.specDocumentTitle()), blankToNull(request.specDocumentUrl()),
                request.computePoints(), request.monthlyTargetUsdt(), request.monthlyTargetBandPct(), request.seriesCode(),
                request.proposedDisplaySoldBase(), request.proposedLiveActivityVisible(), request.proposedStoreSortOrder());
    }

    private BigDecimal firstDecimal(String value) {
        if (!StringUtils.hasText(value)) {
            return BigDecimal.ZERO;
        }
        Matcher matcher = FIRST_DECIMAL.matcher(value.trim());
        return matcher.find() ? new BigDecimal(matcher.group().replace(",", "")) : BigDecimal.ZERO;
    }

    private Integer firstInteger(String value) {
        BigDecimal parsed = firstDecimal(value);
        if (parsed.signum() <= 0 || parsed.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            return null;
        }
        return parsed.intValue();
    }

    private Integer stockQuantity(String value) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException("SKU_STOCK_REQUIRED");
        }
        return Integer.valueOf(value.trim());
    }

    private DeviceCatalogMapper.ReviewWrite reviewWrite(String reviewId, DeviceReviewUpsertRequest request,
                                                        LocalDateTime createdAt, LocalDateTime updatedAt) {
        return new DeviceCatalogMapper.ReviewWrite(
                reviewId,
                request.skuId().trim(),
                request.author().trim(),
                request.rating(),
                request.content().trim(),
                dateText(request.dateText()),
                reviewStatus(request.status()),
                createdAt,
                updatedAt);
    }

    private DeviceCatalogMapper.TaskWrite taskWrite(String taskId, DeviceTaskUpsertRequest request,
                                                    LocalDateTime createdAt, LocalDateTime updatedAt) {
        return new DeviceCatalogMapper.TaskWrite(
                taskId,
                request.name().trim(),
                valueOrZero(request.price()),
                StringUtils.hasText(request.unit()) ? request.unit().trim() : "/job",
                StringUtils.hasText(request.requirement()) ? request.requirement().trim() : "S1+",
                valueOrZero(request.saturation()),
                taskStatus(request.status()),
                StringUtils.hasText(request.taskClass()) ? request.taskClass().trim() : "LL",
                StringUtils.hasText(request.model()) ? request.model().trim() : "",
                valueOrZero(request.minReward()),
                valueOrZero(request.maxReward()),
                StringUtils.hasText(request.minVram()) ? request.minVram().trim() : "",
                StringUtils.hasText(request.killInit()) ? request.killInit().trim() : "派发中",
                createdAt,
                updatedAt);
    }

    private DeviceCatalogMapper.PhoneTierRewardWrite phoneTierRewardWrite(
            Integer tier,
            String name,
            String note,
            BigDecimal dailyUsdt,
            BigDecimal dailyNex,
            String status,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {
        return new DeviceCatalogMapper.PhoneTierRewardWrite(
                tier,
                StringUtils.hasText(name) ? name.trim() : "",
                StringUtils.hasText(note) ? note.trim() : "",
                valueOrZero(dailyUsdt),
                valueOrZero(dailyNex),
                StringUtils.hasText(status) ? status.trim() : "active",
                createdAt,
                updatedAt);
    }

    private List<String> features(String raw) {
        if (!StringUtils.hasText(raw)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(raw, STRING_LIST);
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    private String featuresJson(List<String> features) {
        try {
            return objectMapper.writeValueAsString(features == null ? List.of() : features);
        } catch (JsonProcessingException ex) {
            return "[]";
        }
    }

    private DevicePurchaseGateView purchaseGate(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, DevicePurchaseGateView.class);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private String purchaseGateJson(DevicePurchaseGateView purchaseGate) {
        if (purchaseGate == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(purchaseGate);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private BigDecimal valueOrZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private Long phaseIdOrNull(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return Long.valueOf(value.trim());
    }

    private String skuStatus(String status) {
        return StringUtils.hasText(status) ? status.trim().toLowerCase() : "pending";
    }

    private String reviewStatus(String status) {
        return StringUtils.hasText(status) ? status.trim().toLowerCase() : "published";
    }

    private String taskStatus(String status) {
        return StringUtils.hasText(status) ? status.trim().toLowerCase() : "active";
    }

    private String dateText(String value) {
        return StringUtils.hasText(value) ? value.trim() : "刚刚";
    }

    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String normalize(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String normalizeLower(String value) {
        return StringUtils.hasText(value) ? value.trim().toLowerCase() : null;
    }

    private long normalizePage(Long pageNum) {
        return Math.max(1L, pageNum == null ? 1L : pageNum);
    }

    private long normalizeSize(Long pageSize) {
        return Math.max(1L, Math.min(100L, pageSize == null ? 20L : pageSize));
    }
}
