package ffdd.opsconsole.device.application;

import ffdd.opsconsole.content.facade.SupportPaymentAttributionFacade;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.capacity.E3CapacityCurve;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import ffdd.opsconsole.shared.i18n.AuthoringWhitespace;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.device.domain.ComputeConfigRegistry;
import ffdd.opsconsole.device.domain.ComputeConfigView;
import ffdd.opsconsole.device.domain.PlatformComputeConfigView;
import ffdd.opsconsole.device.domain.DeviceCatalogRepository;
import ffdd.opsconsole.device.domain.DeviceGenerationGateView;
import ffdd.opsconsole.device.domain.DeviceOrderDetailView;
import ffdd.opsconsole.device.domain.DeviceOrderFacts;
import ffdd.opsconsole.device.domain.DeviceOrderFundingView;
import ffdd.opsconsole.device.domain.DeviceOrderView;
import ffdd.opsconsole.device.domain.OrderCloseReason;
import ffdd.opsconsole.device.domain.OrderRefundReason;
import ffdd.opsconsole.device.domain.DeviceOpsRepository;
import ffdd.opsconsole.device.domain.DeviceOpsRepository.E5RestoreState;
import ffdd.opsconsole.device.domain.DeviceOpsView;
import ffdd.opsconsole.device.domain.StoreDeviceView;
import ffdd.opsconsole.device.domain.DevicePhaseView;
import ffdd.opsconsole.device.domain.DevicePhoneTierRewardView;
import ffdd.opsconsole.device.domain.OnboardingYieldComparisonView;
import ffdd.opsconsole.device.domain.DevicePurchaseGateView;
import ffdd.opsconsole.device.domain.DeviceReviewView;
import ffdd.opsconsole.device.domain.DeviceSkuView;
import ffdd.opsconsole.device.domain.ProductInventoryMode;
import ffdd.opsconsole.device.domain.DeviceSkuSpecifications;
import ffdd.opsconsole.device.domain.DeviceTaskView;
import ffdd.opsconsole.device.domain.TaskSchedulingSettings;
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
import ffdd.opsconsole.shared.capacity.MonthlyTargetProjection;
import ffdd.opsconsole.shared.capacity.ProductSeries;
import ffdd.opsconsole.device.dto.DeviceTaskPriceRequest;
import ffdd.opsconsole.device.dto.DeviceTaskQueryRequest;
import ffdd.opsconsole.device.dto.DeviceTaskStatusRequest;
import ffdd.opsconsole.device.dto.DeviceTaskUpsertRequest;
import ffdd.opsconsole.device.dto.DeviceTradeinActionRequest;
import ffdd.opsconsole.device.dto.E2PhoneTierConfigUpdateRequest;
import ffdd.opsconsole.device.dto.E2YieldComparisonUpdateRequest;
import ffdd.opsconsole.device.dto.E2TaskPricingUpdateRequest;
import ffdd.opsconsole.device.dto.E3ConfigUpdateRequest;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.finance.facade.E4OrderRefundSettlementFacade;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.canonical.BundleDiscountPolicy;
import ffdd.opsconsole.shared.canonical.ManagedSkuMediaIdentity;
import ffdd.opsconsole.shared.canonical.RetiredBrandGate;
import ffdd.opsconsole.shared.canonical.StorefrontProductPublishGate;
import ffdd.opsconsole.shared.canonical.StorefrontSeriesRepresentatives;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ffdd.opsconsole.promotion.application.PromotionOrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@Slf4j
public class OpsDeviceService implements ffdd.opsconsole.platform.domain.AuditReplayable {
    @org.springframework.beans.factory.annotation.Autowired
    private HostingCenterService hostingCenters;
    @org.springframework.beans.factory.annotation.Autowired
    private CatalogProductSeriesService catalogSeries;

    private static final ObjectMapper E1_AUDIT_JSON = new ObjectMapper();
    private static final Set<String> SKU_STATUSES = Set.of("on", "off", "pending");
    private static final Set<String> SKU_TIERS = Set.of("Entry", "Pro", "Flagship", "Share");
    private static final Set<String> SKU_LIFECYCLES = Set.of("active", "legacy");
    private static final Set<String> REVIEW_STATUSES = Set.of("published", "hidden");
    private static final Set<String> TASK_STATUSES = Set.of("active", "paused", "inactive");
    private static final Set<String> TASK_UNITS = Set.of("/job", "/1k", "/min");
    private static final Set<String> TASK_REQUIREMENTS = Set.of("手机+", "S1+", "需 UVELBox Pro", "需 UVELRack");
    private static final List<String> E2_TASK_CLASS_ORDER = SimulatedTaskPolicyService.TASK_CLASSES;
    private static final Set<String> TASK_CLASSES = Set.copyOf(E2_TASK_CLASS_ORDER);
    static final Map<String, String> E2_CANONICAL_TASK_ID = Map.of(
            "LL", "TK-1", "SP", "TK-2", "IG", "TK-3",
            "VG", "TK-4", "FT", "TK-5", "EM", "TK-6");
    private static final Set<String> TASK_KILL_INIT_STATES = Set.of("派发中", "已 kill", "限流中");
    private static final String E2_QUEUE_SATURATION_KEY = "E.task.queueSaturation";
    private static final String E2_PRICING_LOCK_TYPE = "e2_task_pricing";
    private static final AuditLockTarget E2_QUEUE_PRICING_TARGET = new AuditLockTarget("E", E2_PRICING_LOCK_TYPE, "queue_saturation");
    private static final Set<String> ORDER_TERMINAL_STATES = Set.of(
            "payment_failed", "expired", "provisioning_failed", "chargeback");
    private static final Set<String> ORDER_STOCK_RELEASE_STATES = Set.of("payment_failed", "expired", "cancelled");
    private static final Set<String> ORDER_REFUNDABLE_STATES = Set.of(
            "paid", "provisioning", "provisioning_failed", "activated", "inventory");
    private static final Set<String> ORDER_MAIN_STATES = Set.of("placed", "paid", "provisioning", "activated");
    private static final Map<String, Set<String>> ORDER_TRANSITIONS = Map.of(
            "placed", Set.of("paid", "payment_failed", "expired", "cancelled"),
            "paid", Set.of("provisioning", "refunded", "chargeback"),
            "provisioning", Set.of("activated", "provisioning_failed", "refunded"),
            "provisioning_failed", Set.of("refunded"),
            "activated", Set.of("refunded"),
            "inventory", Set.of("refunded"));
    private static final Set<String> TRADEIN_OPERATIONS = Set.of("recycle", "replace", "deactivate");
    private static final String CURRENT_MONTH_KEY = "growth.phase.current_month";
    /** Server-side release configuration; the E6 operator API cannot change this allow-list. */
    private static final String DOWNLOAD_ALLOWED_TARGETS_CONFIG_KEY = "platform.compute.download.allowedTargets";
    private static final String E1_PHASE_SCOPE = "E1";
    private static final int SKU_NAME_MAX_LENGTH = 128;
    private static final int SKU_BADGE_MAX_LENGTH = 64;
    private static final int SKU_IMAGE_ASSET_ID_MAX_LENGTH = 512;
    private static final int SKU_IMAGE_OBJECT_KEY_MAX_LENGTH = 255;
    private static final int SKU_IMAGE_PREVIEW_URL_MAX_LENGTH = 4096;
    private static final Pattern E1_GENERATION_ID = Pattern.compile("^[a-z0-9-]{1,80}$");
    private static final Set<String> E1_GATE_FIELDS = Set.of(
            "releaseMonth",
            "phase",
            "eligibility",
            "phaseOffset",
            "forceUnlock");
    private static final Set<String> E1_GATE_STATUSES = Set.of("active", "archived");
    private static final Set<String> E1_PHASE_STATUSES = Set.of("active", "archived");
    private static final Set<String> E3_CONFIG_KEYS = Set.of(
            "stageEarlyEnd",
            "stageMidEnd",
            "cycleMonths",
            "eligibility",
            "promoMult",
            "promoCooldownDays",
            "promoMaxPerSession",
            "promoDelaySeconds",
            "promoMinAgeDays",
            "promoRoutes",
            "inventorySoftMax",
            "capacityBand1DeltaPct",
            "capacityBand2DeltaPct",
            "capacityBand3DeltaPct",
            "capacityFloorPct",
            "capacitySubsidyDays",
            "capacityApplyToPhone",
            "capacityApplyToCloudShare",
            "capacityApplyToPcGpu",
            "capacityApplyToS1",
            "capacityApplyToPro",
            "capacityApplyToProV2",
            "capacityApplyToRackP1",
            "capacityApplyToRackP2",
            "tradeinEnabled",
            "tradeinLadderCut1",
            "tradeinLadderCut2",
            "tradeinLadderCut3",
            "tradeinLadderCut4",
            "tradeinLadderCredit1",
            "tradeinLadderCredit2",
            "tradeinLadderCredit3",
            "tradeinLadderCredit4",
            "tradeinLadderCredit5",
            "tradeinRequireHigherPrice",
            "tradeinMaxDevicesPerOrder",
            "earlyAccessEnabled",
            "earlyAccessLeadDays");
    private static final Set<String> E3_RETIRED_CONFIG_KEYS = Set.of(
            "degradeEarly", "degradeMid", "degradeLate", "minEfficiency", "salvagePct", "minHoldingMonths",
            "taskLockS1", "taskLockPro", "taskLockRack");
    private static final Set<String> E3_RETIRED_HINT_KEYS = Set.of(
            "taskLockS1", "taskLockPro", "taskLockRack");
    @lombok.NonNull
    private final SupportPaymentAttributionFacade paymentAttribution;
    private final DeviceOpsRepository deviceRepository;
    private final DeviceCatalogRepository catalogRepository;
    private final PlatformConfigFacade configFacade;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final E4OrderRefundSettlementFacade refundSettlementFacade;
    private final TreasuryCoverageFacade coverageFacade;
    private final AuditLogService auditLogService;
    private final AdminIdempotencyService idempotencyService;
    private final EventOutboxService outboxService;
    private final E2TaskPriceHistoryService taskPriceHistoryService;
    private final Clock clock;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper;
    private final ObjectStorageService storageService;
    private final PromotionOrderService promotions;
    private final PhoneReplacementPolicyPublicationService phonePolicies;
    @lombok.NonNull
    private final TestCloudActivationAdmission testCloudAdmission;
    private final LegacyUnknownZeroCreditService legacyUnknownZeroCredit;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.onboarding.mapper.OnboardingCalibrationMapper calibrationMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private SimulatedTaskPolicyService simulationPolicies;
    @Autowired
    private SkuCreateRequests skuCreateRequests;
    @org.springframework.beans.factory.annotation.Autowired
    private DeviceOrderRefundImpactService refundImpacts;
    @org.springframework.beans.factory.annotation.Autowired
    private DeviceSlotReplacementCompletion slotReplacement;
    @org.springframework.beans.factory.annotation.Autowired
    private SimulatedTaskWakeService simulationWakes;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.platform.mapper.AuditOperationTicketMapper auditTickets;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.finance.application.D1CustomerIdentityService customerIdentities;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.content.application.SupportOwnershipService supportOwnership;

    public OpsDeviceService(SupportPaymentAttributionFacade paymentAttribution,
            DeviceOpsRepository deviceRepository, DeviceCatalogRepository catalogRepository,
            PlatformConfigFacade configFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            E4OrderRefundSettlementFacade refundSettlementFacade, TreasuryCoverageFacade coverageFacade,
            AuditLogService auditLogService, AdminIdempotencyService idempotencyService,
            EventOutboxService outboxService, E2TaskPriceHistoryService taskPriceHistoryService,
            Clock clock, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper, ObjectStorageService storageService,
            PromotionOrderService promotions, PhoneReplacementPolicyPublicationService phonePolicies,
            TestCloudActivationAdmission testCloudAdmission) {
        this(paymentAttribution,deviceRepository,catalogRepository,configFacade,ledgerPostingFacade,refundSettlementFacade,
                coverageFacade,auditLogService,idempotencyService,outboxService,taskPriceHistoryService,clock,
                readTimeSeedPolicy,lockMapper,storageService,promotions,phonePolicies,testCloudAdmission,null);
    }

    public OpsDeviceService(SupportPaymentAttributionFacade paymentAttribution,
            DeviceOpsRepository deviceRepository, DeviceCatalogRepository catalogRepository,
            PlatformConfigFacade configFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            E4OrderRefundSettlementFacade refundSettlementFacade, TreasuryCoverageFacade coverageFacade,
            AuditLogService auditLogService, AdminIdempotencyService idempotencyService,
            EventOutboxService outboxService, E2TaskPriceHistoryService taskPriceHistoryService,
            Clock clock, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper, ObjectStorageService storageService,
            PromotionOrderService promotions, TestCloudActivationAdmission testCloudAdmission) {
        this(paymentAttribution, deviceRepository, catalogRepository, configFacade, ledgerPostingFacade, refundSettlementFacade,
                coverageFacade, auditLogService, idempotencyService, outboxService, taskPriceHistoryService,
                clock, readTimeSeedPolicy, lockMapper, storageService, promotions, null, testCloudAdmission);
    }

    public OpsDeviceService(SupportPaymentAttributionFacade paymentAttribution,
            DeviceOpsRepository deviceRepository, DeviceCatalogRepository catalogRepository,
            PlatformConfigFacade configFacade, TreasuryLedgerPostingFacade ledgerPostingFacade,
            E4OrderRefundSettlementFacade refundSettlementFacade, TreasuryCoverageFacade coverageFacade,
            AuditLogService auditLogService, AdminIdempotencyService idempotencyService,
            EventOutboxService outboxService, E2TaskPriceHistoryService taskPriceHistoryService,
            Clock clock, OpsReadTimeSeedPolicy readTimeSeedPolicy,
            ffdd.opsconsole.platform.mapper.AuditObjectLockMapper lockMapper, ObjectStorageService storageService,
            TestCloudActivationAdmission testCloudAdmission) {
        this(paymentAttribution, deviceRepository, catalogRepository, configFacade, ledgerPostingFacade, refundSettlementFacade,
                coverageFacade, auditLogService, idempotencyService, outboxService, taskPriceHistoryService,
                clock, readTimeSeedPolicy, lockMapper, storageService, null, testCloudAdmission);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private DeviceMonthlyTargetReadService monthlyTargetReads;
    @Autowired
    private StorefrontSeriesRepresentatives seriesRepresentatives;
    @Autowired
    private ffdd.opsconsole.shared.admin.AdminIdentities adminIdentities;

    @org.springframework.beans.factory.annotation.Value("${nexion.simulated-tasks.enabled:false}")
    private boolean simulatedTasksEnabled;

    @Transactional
    public ApiResult<Map<String, Object>> overview() {
        return ApiResult.ok(deviceRepository.overviewCounters(supportOwnership.currentCustomerOrderScope()));
    }

    @Transactional
    public ApiResult<PageResult<StoreDeviceView>> devices(DeviceOpsQueryRequest request) {
        var page = deviceRepository.pageDevices(request, false, supportOwnership.currentCustomerOrderScope());
        Set<Long> legacyPending = simulatedTasksEnabled
                ? deviceRepository.legacyPendingDeviceIds(page.getRecords().stream()
                    .filter(device -> "WAITING_INIT".equals(device.simState())).map(DeviceOpsView::id).toList())
                : Set.of();
        var records = monthlyTargetReads.enrich(page.getRecords()).stream()
                .map(device -> StoreDeviceView.from(device, simulatedTasksEnabled, legacyPending.contains(device.id()))).toList();
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), records));
    }

    @Transactional
    public ApiResult<PageResult<DeviceOpsView>> phones(DeviceOpsQueryRequest request) {
        var page = deviceRepository.pageDevices(request, true, supportOwnership.currentCustomerOrderScope());
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(),
                monthlyTargetReads.enrich(page.getRecords())));
    }

    private int e5MaxDevicesPerUser() {
        return 6;
    }


    public ApiResult<PageResult<DeviceOpsView>> userDevicePage(Long userId, long pageNum, long pageSize) {
        var page = deviceRepository.pageUserDevices(userId, pageNum, pageSize);
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(),
                monthlyTargetReads.enrich(page.getRecords())));
    }

    public ApiResult<List<DeviceOpsView>> userDevices(Long userId, int limit) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        return ApiResult.ok(monthlyTargetReads.enrich(deviceRepository.listUserDevices(userId, Math.max(1, Math.min(200, limit)))));
    }

    @Transactional
    public ApiResult<PageResult<DeviceSkuView>> skus(DeviceSkuQueryRequest request) {
        PageResult<DeviceSkuView> page = catalogRepository.pageSkus(request);
        return ApiResult.ok(page);
    }

    public ApiResult<PageResult<DeviceSkuView>> recommendableSkus(DeviceSkuQueryRequest request) {
        return ApiResult.ok(catalogRepository.pageRecommendableSkus(request));
    }

    public ApiResult<DeviceSkuView> sku(String skuId) {
        String normalized = normalizeId(skuId);
        if (!StringUtils.hasText(normalized)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_ID_REQUIRED");
        }
        return catalogRepository.findSku(normalized)
                .map(ApiResult::ok)
                .orElseGet(() -> ApiResult.fail(404, "SKU_NOT_FOUND"));
    }

    public ApiResult<Map<String,Object>> phoneTaskPolicy(boolean classesOnly) {
        var policy=simulationPolicies.productView("phone");
        var result=detail("productKey","phone","policy",policy,"taskClasses",E2_TASK_CLASS_ORDER);
        if(!classesOnly)result.put("taskTypes",simulationPolicies.currentTypes());
        return ApiResult.ok(result);
    }

    @Transactional
    public ApiResult<Map<String,Object>> updatePhoneTaskPolicy(String idempotencyKey,
            ffdd.opsconsole.device.dto.PhoneTaskPolicyUpdateRequest request) {
        var guard=requireE1Command(idempotencyKey,request==null?null:request.reason());
        if(guard!=null)return guard;
        if(!A2ReplayContext.isReplaying())return ApiResult.fail(409,"A2_CONFIRMATION_REQUIRED");
        if(request.expectedVersion()==null||request.expectedVersion()<0)return ApiResult.fail(422,"SIMULATED_POLICY_VERSION_REQUIRED");
        return e1Idempotent("E1_PHONE_TASK_POLICY",idempotencyKey,"phone",request,()->{
            var before=simulationPolicies.productView("phone");
            var classes=simulationPolicies.writePools("phone",request.allowedPoolCodes(),before.allowedPoolCodes());
            var after=simulationPolicies.publishProduct("phone",classes,request.expectedVersion(),LocalDateTime.now(clock));
            auditRequired("E1_PHONE_TASK_POLICY_PUBLISHED","DEVICE_SKU","phone",operator(request.operator()),
                    detail("before",before,"after",after,"reason",request.reason(),"idempotencyKey",idempotencyKey));
            return phoneTaskPolicy(false);
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<DeviceSkuView> createSku(String idempotencyKey, DeviceSkuUpsertRequest request) {
        return createSku(idempotencyKey, request, null);
    }

    private ApiResult<DeviceSkuView> createSku(String idempotencyKey, DeviceSkuUpsertRequest request, String catalogCode) {
        String scope = "E1_SKU_CREATE";
        if (request != null) request.validateStoreDisplayControls();
        if (request == null || request.createRequestId() == null) {
            // Existing clients can still recover a successful old operation key.
            SkuWriteReplay replay = skuWriteReplay(scope, idempotencyKey, "", request, null, catalogCode);
            if (replay.response() != null) return replay.response();
            if (request == null || A2ReplayContext.operationId() == null) {
                return ApiResult.fail(422, "SKU_CREATE_REQUEST_ID_REQUIRED");
            }
            // An old frozen A2 ticket retains the actual SKU identity it reviewed.
            return e1IdempotentHashed(scope, idempotencyKey, replay.requestHash(),
                    () -> createSkuOnce(idempotencyKey, request, null, catalogCode));
        }
        SkuCreateDraft input = skuCreateDraft(request, catalogCode);
        if (A2ReplayContext.isReplaying()) {
            var draft = skuCreateRequests.claimForReplay(input.createRequestId(), input.businessHash(),
                    A2ReplayContext.operationId());
            return draft.resultSkuId() == null
                    ? createSkuOnce(idempotencyKey, request, draft.requestId(), catalogCode)
                    : ApiResult.ok(skuCreateRequests.result(draft));
        }
        var command = requireE1Command(idempotencyKey, request.reason());
        if (command != null) return ApiResult.fail(command.getCode(), command.getMessage());
        String actor = AdminActorResolver.subjectId();
        if (actor == null) return ApiResult.fail(403, "FORBIDDEN");
        String requestHash = e1RequestHashStructured(scope, input.createRequestId(), List.of(actor, input.businessHash()));
        return e1IdempotentHashed(scope, idempotencyKey, requestHash, () -> {
            var draft = skuCreateRequests.claim(Long.parseLong(actor), input.createRequestId(), input.businessHash());
            if (draft.resultSkuId() != null) return ApiResult.ok(skuCreateRequests.result(draft));
            if (draft.operationId() != null) {
                if (lockMapper.countActiveByTarget("E", "device_sku_create", draft.requestId()) > 0) {
                    throw new BizException(409, "OBJECT_LOCKED_BY_A2");
                }
                throw new BizException(409, "SKU_CREATE_REQUEST_ALREADY_PROPOSED");
            }
            return createSkuOnce(idempotencyKey, request, draft.requestId(), catalogCode);
        });
    }

    private ApiResult<DeviceSkuView> createSkuOnce(
            String idempotencyKey, DeviceSkuUpsertRequest incomingRequest, String createRequestId, String catalogCode) {
        DeviceSkuUpsertRequest request = monthlyTargetRequest(incomingRequest, null, true, createRequestId, catalogCode);
        ApiResult<DeviceSkuView> guard = requireSkuCommand(idempotencyKey, request);
        if (guard != null) return guard;
        ApiResult<DeviceSkuView> mediaObjectGuard = requireSkuMediaObject(request);
        if (mediaObjectGuard != null) return mediaObjectGuard;
        // Sales are maintained by orders. A new SKU always starts at zero.
        DeviceSkuUpsertRequest writeRequest = normalizeSkuPhaseRequest(request, 0L);
        catalogRepository.backfillPhaseReferences(E1_PHASE_SCOPE, LocalDateTime.now(clock));
        requireSkuDisplayText(incomingRequest);
        requireSkuTaglineTranslations(incomingRequest.taglineTranslations());
        if (RetiredBrandGate.carriesRetiredBrand(writeRequest.name())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), RetiredBrandGate.REASON);
        }
        var classes = simulationPolicies.writePools(createRequestId, writeRequest.allowedPoolCodes(), List.of());
        if ((!classes.isEmpty() || writeRequest.monthlyTargetUsdt() != null
                || storeDisplayControlsChanged(writeRequest, 0, true, 0)) && !A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        var number = createRequestId == null ? null
                : skuCreateRequests.nextNumber(normalizeExact(writeRequest.tier()), writeRequest.seriesCode());
        String skuId = number == null ? normalizeSkuId(writeRequest.skuId(), writeRequest.name()) : number.skuId();
        if (number == null && catalogRepository.findSku(skuId).isPresent()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_ALREADY_EXISTS");
        }
        if ("on".equals(normalizeSkuStatus(writeRequest.status()))) {
            ApiResult<DeviceSkuView> publishGuard = requireE1SkuPublishable(skuId, writeRequest);
            if (publishGuard != null) {
                return publishGuard;
            }
            ApiResult<DeviceSkuView> listingGuard = requireE1SkuListingAllowed(skuId, writeRequest.unlockPhase());
            if (listingGuard != null) {
                return listingGuard;
            }
        }
        LocalDateTime changedAt = LocalDateTime.now(clock);
        DeviceSkuView created = catalogRepository.createSku(skuId, writeRequest, changedAt);
        if (catalogCode != null && !catalogCode.equals(writeRequest.seriesCode()))
            catalogSeries.bind(skuId, new CatalogProductSeriesService.Selection(catalogCode, writeRequest.seriesCode(), true));
        simulationPolicies.saveProduct(skuId,classes,"on".equals(created.status()),changedAt);
        created=created.withTaskPolicy(simulationPolicies.productView(skuId));
        if (number != null) skuCreateRequests.finish(createRequestId, number, created);
        if ("on".equals(created.status())) {
            publishE1SkuLifecycleEvent(created.skuId(), "admin.product_listed", e1SkuStatusEvent(
                    created.skuId(), "absent", created.status(), writeRequest.operator(), writeRequest.reason()));
        }
        auditRequired("E1_SKU_CREATED", "DEVICE_SKU", created.skuId(), writeRequest.operator(), detail(
                "skuId", created.skuId(),
                "name", created.name(),
                "seriesCode", created.seriesCode(),
                "status", created.status(),
                "reason", writeRequest.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(created);
    }

    @Transactional
    public ApiResult<DeviceSkuView> updateSku(
            String skuId, String expectedUpdatedAt, String idempotencyKey, DeviceSkuUpsertRequest request) {
        return updateSku(skuId, expectedUpdatedAt, idempotencyKey, request, null);
    }

    private ApiResult<DeviceSkuView> updateSku(
            String skuId, String expectedUpdatedAt, String idempotencyKey, DeviceSkuUpsertRequest request, String catalogCode) {
        String scope = "E1_SKU_UPDATE";
        if (request != null) request.validateStoreDisplayControls();
        SkuRevision revision = parseSkuRevision(expectedUpdatedAt);
        String revisionText = revision.value() == null ? expectedUpdatedAt : revision.value().toString();
        SkuWriteReplay replay = skuWriteReplay(scope, idempotencyKey, skuId, request, revisionText, catalogCode);
        if (replay.response() != null) {
            return replay.response();
        }
        DeviceSkuUpsertRequest incomingRequest=request;
        request = monthlyTargetRequest(request, catalogRepository.findSku(normalizeId(skuId)).orElse(null), true, null, catalogCode);
        ApiResult<DeviceSkuView> guard = requireSkuCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        if (revision.error() != null) {
            return ApiResult.fail(409, revision.error());
        }
        LocalDateTime expectedRevision = revision.value();
        DeviceSkuUpsertRequest writeRequest = normalizeSkuPhaseRequest(request, 0L);
        return e1IdempotentHashed(scope, idempotencyKey, replay.requestHash(), () -> {
        catalogRepository.backfillPhaseReferences(E1_PHASE_SCOPE, LocalDateTime.now(clock));
        requireSkuDisplayText(incomingRequest);
        requireSkuTaglineTranslations(incomingRequest == null ? null : incomingRequest.taglineTranslations());
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_sku", skuId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String normalized = normalizeId(skuId);
        if (!StringUtils.hasText(normalized)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_ID_REQUIRED");
        }
        requireHardwarePolicyKey(normalized);
        DeviceSkuView before = catalogRepository.findSku(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "SKU_NOT_FOUND");
        }
        long currentSold = before.sold() == null ? 0L : before.sold();
        // Older E1 clients still round-trip sold. Ignore that input and retain
        // the live order-managed count; the mapper also never updates it.
        DeviceSkuUpsertRequest orderManagedWriteRequest = normalizeSkuPhaseRequest(writeRequest, currentSold);
        if (before.updatedAt() == null || !before.updatedAt().equals(expectedRevision)) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if (!Objects.equals(before.imageAssetId(), writeRequest.imageAssetId())
                || !Objects.equals(before.imageObjectKey(), writeRequest.imageObjectKey())) {
            ApiResult<DeviceSkuView> mediaObjectGuard = requireSkuMediaObject(writeRequest);
            if (mediaObjectGuard != null) {
                return mediaObjectGuard;
            }
        }
        if (!Objects.equals(before.unlockPhase(), orderManagedWriteRequest.unlockPhase())) {
            DeviceGenerationGateView gate = catalogRepository.findGenerationGate(normalized).orElse(null);
            if (gate != null && "active".equals(gate.status())
                    && !Objects.equals(matchConfiguredE1PhaseId(gate.phase(), false),
                            orderManagedWriteRequest.unlockPhase())) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_GATE_PHASE_MISMATCH");
            }
        }
        DeviceSkuUpsertRequest effectiveWriteRequest = orderManagedWriteRequest.trialEligible() == null
                ? withTrialEligible(orderManagedWriteRequest, Boolean.TRUE.equals(before.trialEligible()))
                : orderManagedWriteRequest;
        if (!Objects.equals(before.name(), effectiveWriteRequest.name())
                && RetiredBrandGate.carriesRetiredBrand(effectiveWriteRequest.name())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), RetiredBrandGate.REASON);
        }
        String nextStatus = normalizeSkuStatus(writeRequest.status());
        var classes=simulationPolicies.writePools(normalized,effectiveWriteRequest.allowedPoolCodes(),before.allowedPoolCodes());
        boolean scopeChanged=!new java.util.HashSet<>(classes).equals(new java.util.HashSet<>(before.allowedPoolCodes()));
        boolean newlyListed=!"on".equals(before.status()) && "on".equals(nextStatus);
        boolean targetChanged=!sameAmount(before.monthlyTargetUsdt(),effectiveWriteRequest.monthlyTargetUsdt())
                ||!sameAmount(before.monthlyTargetBandPct(),effectiveWriteRequest.monthlyTargetBandPct());
        var selection = catalogSelection(incomingRequest, before, catalogCode, true);
        boolean seriesChanged = selection.changed();
        if (seriesChanged && before.seriesLocked()) return ApiResult.fail(409, "SKU_SERIES_LOCKED");
        if ((scopeChanged || newlyListed || targetChanged || seriesChanged || storeDisplayControlsChanged(
                effectiveWriteRequest, before.displaySoldBase(), before.liveActivityVisible(), before.storeSortOrder())) && !A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        if (!"on".equals(before.status()) && "on".equals(nextStatus)) {
            ApiResult<DeviceSkuView> publishGuard = requireE1SkuPublishable(normalized, effectiveWriteRequest);
            if (publishGuard != null) {
                return publishGuard;
            }
            ApiResult<DeviceSkuView> listingGuard = requireE1SkuListingAllowed(normalized, writeRequest.unlockPhase());
            if (listingGuard != null) {
                return listingGuard;
            }
            if (effectiveWriteRequest.monthlyTargetUsdt() != null && firstPublishedTargetListingBelowRedline(before)) {
                return ApiResult.fail(409, "COVERAGE_BELOW_REDLINE");
            }
        }
        boolean legacyOnSaleMaintenance="on".equals(before.status()) && !newlyListed && !targetChanged && !scopeChanged
                && !ProductSeries.valid(effectiveWriteRequest.seriesCode());
        simulationPolicies.validateProductScope(normalized,effectiveWriteRequest.seriesCode(),classes,!scopeChanged && !newlyListed,
                effectiveWriteRequest.monthlyTargetUsdt(),effectiveWriteRequest.monthlyTargetBandPct(),
                "on".equals(nextStatus) && !legacyOnSaleMaintenance,
                Boolean.TRUE.equals(effectiveWriteRequest.clearMonthlyTarget()));
        LocalDateTime changedAt = LocalDateTime.now(clock);
        DeviceSkuView updated = (selection.changed()
                ? catalogRepository.updateSku(normalized, effectiveWriteRequest, expectedRevision, changedAt, selection.code())
                : catalogRepository.updateSku(normalized, effectiveWriteRequest, expectedRevision, changedAt)).orElse(null);
        if (updated == null) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if(scopeChanged || newlyListed || targetChanged)
            simulationPolicies.saveProduct(normalized,classes,"on".equals(updated.status()) || (targetChanged || effectiveWriteRequest.monthlyTargetUsdt()!=null) && simulationPolicies.hasPublishedProduct(normalized),
                    changedAt,scopeChanged || newlyListed);
        updated=updated.withTaskPolicy(simulationPolicies.productView(normalized));
        if (!"on".equals(before.status()) && "on".equals(updated.status())) {
            publishE1SkuLifecycleEvent(normalized, "admin.product_listed", e1SkuStatusEvent(
                    normalized, before.status(), updated.status(), effectiveWriteRequest.operator(), effectiveWriteRequest.reason()));
        } else if ("on".equals(before.status()) && !"on".equals(updated.status())) {
            publishE1SkuLifecycleEvent(normalized, "admin.product_unlisted", e1SkuStatusEvent(
                    normalized, before.status(), updated.status(), effectiveWriteRequest.operator(), effectiveWriteRequest.reason()));
        }
        if (before.price() != null && updated.price() != null && before.price().compareTo(updated.price()) != 0) {
            publishE1SkuLifecycleEvent(normalized, "admin.product_price_changed", detail(
                    "sku_key", normalized,
                    "scope", "price",
                    "field", "price",
                    "before", before.price(),
                    "after", updated.price(),
                    "effective_at", changedAt.toString(),
                    "operator", effectiveWriteRequest.operator(),
                    "reason", effectiveWriteRequest.reason().trim()));
        }
        auditRequired("E1_SKU_UPDATED", "DEVICE_SKU", normalized, writeRequest.operator(), detail(
                "skuId", normalized,
                "beforeName", before.name(),
                "afterName", updated.name(),
                "beforePrice", before.price(),
                "afterPrice", updated.price(),
                "reason", effectiveWriteRequest.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    @Transactional
    ApiResult<DeviceSkuView> updateSkuStatus(
            String skuId, String idempotencyKey, DeviceSkuStatusRequest request) {
        String revision = catalogRepository.findSku(normalizeId(skuId))
                .map(DeviceSkuView::updatedAt)
                .map(LocalDateTime::toString)
                .orElse("");
        return updateSkuStatus(skuId, revision, idempotencyKey, request);
    }

    @Transactional
    public ApiResult<DeviceSkuView> updateSkuStatus(
            String skuId, String expectedUpdatedAt, String idempotencyKey, DeviceSkuStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return ApiResult.fail(guard.getCode(), guard.getMessage());
        }
        SkuRevision revision = parseSkuRevision(expectedUpdatedAt);
        if (revision.error() != null) {
            return ApiResult.fail(409, revision.error());
        }
        LocalDateTime expectedRevision = revision.value();
        DeviceSkuStatusRequest trustedRequest = new DeviceSkuStatusRequest(
                request.status(), request.reason(), operator(request.operator()));
        return e1Idempotent("E1_SKU_STATUS", idempotencyKey, skuId,
                Map.of("request", trustedRequest, "expectedUpdatedAt", expectedRevision.toString()), () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_sku", skuId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String status = normalizeSkuStatus(trustedRequest.status());
        if (status == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_STATUS_INVALID");
        }
        String normalized = normalizeId(skuId);
        requireHardwarePolicyKey(normalized);
        DeviceSkuView before = catalogRepository.findSku(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "SKU_NOT_FOUND");
        }
        if (before.updatedAt() == null || !before.updatedAt().equals(expectedRevision)) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if ("on".equals(status) && !"on".equals(before.status())) requireStoreSkuSeries(before.seriesCode(),before.productType());
        simulationPolicies.validateProductScope(normalized,before.seriesCode(),before.allowedPoolCodes(),false,before.monthlyTargetUsdt(),before.monthlyTargetBandPct(),"on".equals(status),false);
        if (status.equals(before.status())) {
            return ApiResult.ok(before);
        }
        if ("on".equals(status)) {
            if(!A2ReplayContext.isReplaying())return ApiResult.fail(409,"A2_CONFIRMATION_REQUIRED");
            ApiResult<DeviceSkuView> publishGuard = requireE1SkuPublishable(normalized, null);
            if (publishGuard != null) {
                return publishGuard;
            }
            ApiResult<DeviceSkuView> listingGuard = requireE1SkuListingAllowed(normalized);
            if (listingGuard != null) {
                return listingGuard;
            }
            if (firstPublishedTargetListingBelowRedline(before)) {
                return ApiResult.fail(409, "COVERAGE_BELOW_REDLINE");
            }
        }
        DeviceSkuView updated = catalogRepository.updateSkuStatus(
                normalized, status, expectedRevision, LocalDateTime.now(clock)).orElse(null);
        if (updated == null) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if ("on".equals(status)) {
            simulationPolicies.publishProduct(normalized,before.allowedPoolCodes(),null,LocalDateTime.now(clock));
            updated=updated.withTaskPolicy(simulationPolicies.productView(normalized));
            publishE1SkuLifecycleEvent(normalized, "admin.product_listed", e1SkuStatusEvent(
                    normalized, before.status(), updated.status(), trustedRequest.operator(), trustedRequest.reason()));
        } else if ("on".equals(before.status())) {
            publishE1SkuLifecycleEvent(normalized, "admin.product_unlisted", e1SkuStatusEvent(
                    normalized, before.status(), updated.status(), trustedRequest.operator(), trustedRequest.reason()));
        }
        auditRequired("E1_SKU_STATUS_CHANGED", "DEVICE_SKU", normalized, trustedRequest.operator(), detail(
                "skuId", normalized,
                "fromStatus", before.status(),
                "toStatus", status,
                "reason", trustedRequest.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> deleteSku(
            String skuId, String expectedUpdatedAt, String idempotencyKey, DeviceSkuStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        SkuRevision revision = parseSkuRevision(expectedUpdatedAt);
        if (revision.error() != null) {
            return ApiResult.fail(409, revision.error());
        }
        LocalDateTime expectedRevision = revision.value();
        DeviceSkuStatusRequest trustedRequest = new DeviceSkuStatusRequest(
                request.status(), request.reason(), operator(request.operator()));
        return e1Idempotent("E1_SKU_DELETE", idempotencyKey, skuId,
                Map.of("request", trustedRequest, "expectedUpdatedAt", expectedRevision.toString()), () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_sku", skuId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String normalized = normalizeId(skuId);
        DeviceSkuView before = catalogRepository.findSku(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "SKU_NOT_FOUND");
        }
        if (before.updatedAt() == null || !before.updatedAt().equals(expectedRevision)) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if (!catalogRepository.softDeleteSku(normalized, expectedRevision, LocalDateTime.now(clock))) {
            return ApiResult.fail(409, "SKU_VERSION_CONFLICT");
        }
        if ("on".equals(before.status())) {
            publishE1SkuLifecycleEvent(normalized, "admin.product_unlisted", e1SkuStatusEvent(
                    normalized, before.status(), "deleted", trustedRequest.operator(), trustedRequest.reason()));
        }
        auditRequired("E1_SKU_DELETED", "DEVICE_SKU", normalized, trustedRequest.operator(), detail(
                "skuId", normalized,
                "name", before.name(),
                "reason", trustedRequest.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(detail("skuId", normalized, "deleted", true));
        });
    }

    @Transactional
    public ApiResult<PageResult<DeviceReviewView>> reviews(DeviceReviewQueryRequest request) {
        PageResult<DeviceReviewView> page = catalogRepository.pageReviews(request);
        return ApiResult.ok(page);
    }

    public ApiResult<DeviceReviewView> createReview(String idempotencyKey, DeviceReviewUpsertRequest request) {
        ApiResult<DeviceReviewView> guard = requireReviewCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        return e1Idempotent("E1_REVIEW_CREATE", idempotencyKey, "", request, () -> {
        String reviewId = nextReviewId();
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_review", reviewId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        DeviceReviewView created = catalogRepository.createReview(reviewId, request, LocalDateTime.now(clock));
        auditRequired("E1_REVIEW_CREATED", "DEVICE_REVIEW", created.reviewId(), request.operator(), detail(
                "reviewId", created.reviewId(),
                "skuId", created.skuId(),
                "status", created.status(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(created);
        });
    }

    public ApiResult<DeviceReviewView> updateReview(String reviewId, String idempotencyKey, DeviceReviewUpsertRequest request) {
        ApiResult<DeviceReviewView> guard = requireReviewCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        return e1Idempotent("E1_REVIEW_UPDATE", idempotencyKey, reviewId, request, () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_review", reviewId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String normalized = normalizeId(reviewId);
        DeviceReviewView before = catalogRepository.findReview(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "REVIEW_NOT_FOUND");
        }
        DeviceReviewView updated = catalogRepository.updateReview(normalized, request, LocalDateTime.now(clock)).orElse(before);
        auditRequired("E1_REVIEW_UPDATED", "DEVICE_REVIEW", normalized, request.operator(), detail(
                "reviewId", normalized,
                "skuId", updated.skuId(),
                "beforeStatus", before.status(),
                "afterStatus", updated.status(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    public ApiResult<DeviceReviewView> updateReviewStatus(String reviewId, String idempotencyKey, DeviceReviewStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return ApiResult.fail(guard.getCode(), guard.getMessage());
        }
        return e1Idempotent("E1_REVIEW_STATUS", idempotencyKey, reviewId, request, () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_review", reviewId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String status = normalizeReviewStatus(request.status());
        if (status == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_STATUS_INVALID");
        }
        String normalized = normalizeId(reviewId);
        DeviceReviewView before = catalogRepository.findReview(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "REVIEW_NOT_FOUND");
        }
        if (status.equals(before.status())) {
            return ApiResult.ok(before);
        }
        DeviceReviewView updated = catalogRepository.updateReviewStatus(normalized, status, LocalDateTime.now(clock)).orElse(before);
        auditRequired("E1_REVIEW_STATUS_CHANGED", "DEVICE_REVIEW", normalized, request.operator(), detail(
                "reviewId", normalized,
                "fromStatus", before.status(),
                "toStatus", status,
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    public ApiResult<Map<String, Object>> deleteReview(String reviewId, String idempotencyKey, DeviceReviewStatusRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        return e1Idempotent("E1_REVIEW_DELETE", idempotencyKey, reviewId, request, () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_review", reviewId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String normalized = normalizeId(reviewId);
        DeviceReviewView before = catalogRepository.findReview(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "REVIEW_NOT_FOUND");
        }
        catalogRepository.softDeleteReview(normalized, LocalDateTime.now(clock));
        auditRequired("E1_REVIEW_DELETED", "DEVICE_REVIEW", normalized, request.operator(), detail(
                "reviewId", normalized,
                "skuId", before.skuId(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(detail("reviewId", normalized, "deleted", true));
        });
    }

    @Transactional
    public ApiResult<PageResult<DeviceTaskView>> tasks(DeviceTaskQueryRequest request) {
        PageResult<DeviceTaskView> page = catalogRepository.pageTasks(request);
        return ApiResult.ok(page);
    }

    /** E6 算力与设备配置只读聚合:从 nx_config_item 读取覆盖值,缺失或非法时回落到注册表默认。 */
    public ApiResult<ComputeConfigView> computeConfig() {
        var flags = ComputeConfigRegistry.FLAGS.stream()
                .map(f -> new ComputeConfigView.FlagView(f.key(), f.label(), f.desc(), readFlag(f), f.frontendEffect())).toList();
        var coeffs = ComputeConfigRegistry.COEFFICIENTS.stream()
                .map(c -> new ComputeConfigView.CoeffView(c.key(), c.label(),
                        readComputeVal(ComputeConfigRegistry.coeffKey(c.key()), c.defaultVal()), c.unit(), c.desc(), c.frontendEffect())).toList();
        var yields = ComputeConfigRegistry.YIELD_ESTIMATE.stream()
                .map(y -> new ComputeConfigView.YieldView(y.key(), y.label(),
                        readComputeVal(ComputeConfigRegistry.yieldKey(y.key()), y.defaultVal()), y.unit())).toList();
        var tiers = ComputeConfigRegistry.GPU_TIERS.stream()
                .map(t -> new ComputeConfigView.GpuTierView(t.id(),
                        readComputeVal(ComputeConfigRegistry.gpuTierKey(t.id(), "label"), t.label()),
                        t.desc(), t.defaultModel(),
                        readComputeVal(ComputeConfigRegistry.gpuTierKey(t.id(), "tops"), t.defaultTops()),
                        readKeywords(t))).toList();
        // Keep the response shape for older clients without publishing a retired installer.
        var dl = new ComputeConfigView.DownloadView("", "", "", "", "");
        return ApiResult.ok(new ComputeConfigView("E6", flags, coeffs, yields, tiers, dl, readPhoneBinding(), List.of("nx_config_item:E.compute.*")));
    }

    /** App/H5 登录前可读的唯一 E6 服务端配置投影。 */
    public ApiResult<PlatformComputeConfigView> platformComputeConfig() {
        ComputeConfigView compute = computeConfig().getData();
        boolean enabled = false;
        List<ComputeConfigView.FlagView> publicFlags = List.of(new ComputeConfigView.FlagView(
                "computeShareEnabled", "已停止使用", "已停止使用", false, "已停止使用"));
        var legacyTiers = ComputeConfigRegistry.LEGACY_WIRE_GPU_TIERS.stream()
                .map(t -> new ComputeConfigView.GpuTierView(t.id(), t.label(), t.desc(), t.defaultModel(), t.defaultTops(),
                        java.util.stream.IntStream.range(0,t.keywords().size())
                                .mapToObj(i -> new ComputeConfigView.KeywordView("keyword"+(i+1),t.keywords().get(i))).toList()))
                .toList();
        ComputeConfigView publicCompute = new ComputeConfigView(
                compute.domain(), publicFlags, compute.coefficients(), compute.yieldEstimate(),
                legacyTiers, compute.download(), compute.phoneBinding(), compute.sources());
        return ApiResult.ok(new PlatformComputeConfigView(
                new PlatformComputeConfigView.FeatureFlags(enabled, false, false, false),
                null,
                new PlatformComputeConfigView.OnlineBonus(
                        BigDecimal.ZERO,
                        coefficientValue(compute, "continuityFullHours", "2")),
                publicCompute,
                compute.phoneBinding(),
                null,
                LocalDateTime.now(clock).toString()));
    }

    /** E6 单参数写只允许由 A2 批准后的 replay 调用。 */
    @Transactional
    public ApiResult<ComputeConfigParamResponse> updateComputeConfigParam(
            String paramKey, String idempotencyKey, ComputeConfigParamUpdateRequest request) {
        ApiResult<Map<String, Object>> command = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (paramKey != null && paramKey.startsWith(PhoneReplacementPolicyPublicationService.PREFIX)) {
            var values = new LinkedHashMap<String,String>();
            values.put(paramKey, request.value());
            var result = phonePolicies.publish(values, request.expectedPolicyVersion(), request.reason(), idempotencyKey, true);
            var data = result.getData();
            return new ApiResult<>(result.getCode(), result.getMessage(), data == null ? null
                    : ComputeConfigParamResponse.phone(paramKey, request.value(), null, data.receipt(), data.fieldErrors()));
        }
        if (!ComputeConfigRegistry.isComputeParamKey(paramKey)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "COMPUTE_PARAM_KEY_INVALID");
        }
        String value = normalizeText(request.value());
        String error = validateComputeValue(paramKey, value);
        if (error != null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), error);
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String publicationError = verifyComputeDownloadPublication(paramKey, value);
        if (publicationError != null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), publicationError);
        }
        String trustedOperator = operator(request.operator());
        ComputeConfigParamUpdateRequest trusted = new ComputeConfigParamUpdateRequest(
                value, request.reason().trim(), trustedOperator);
        return deviceIdempotent("E6_COMPUTE_CONFIG_UPDATE", idempotencyKey, paramKey, trusted, () -> {
            LockedComputeSnapshot locked = lockComputeSnapshot();
            String before = locked.effective().get(paramKey);
            if (before.equals(value)) {
                return ApiResult.fail(409, "E6_VALUE_UNCHANGED");
            }
            Map<String, String> candidate = new LinkedHashMap<>(locked.effective());
            candidate.put(paramKey, value);
            String invariantError = validateComputeInvariants(candidate, Set.of(paramKey));
            if (invariantError != null) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), invariantError);
            }
            if (e6AmplifiesFinancialOutflow(locked.effective(), candidate, Set.of(paramKey))
                    && coverageBelowRedline()) {
                return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            configFacade.upsertAdminValue(paramKey, value, "STRING", ComputeConfigRegistry.CONFIG_GROUP, "E6 compute config");
            String eventType = computeEventType(paramKey);
            outboxService.publish("E6_COMPUTE_CONFIG", paramKey, eventType, detail(
                    "param_key", paramKey, "before", before, "after", value,
                    "operator", trustedOperator, "reason", trusted.reason(), "ts", clock.millis()));
            auditRequired(eventType, "E6_COMPUTE_CONFIG", paramKey, trustedOperator, detail(
                    "paramKey", paramKey, "before", before, "after", value,
                    "reason", trusted.reason(), "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.ok(new ComputeConfigParamResponse(paramKey, value, LocalDateTime.now(clock).toString()));
        });
    }

    /** E6 多参数变更先完整校验，再在一个幂等事务内提交，禁止半成功。 */
    @Transactional
    public ApiResult<ComputeConfigBatchResponse> updateComputeConfigBatch(
            String idempotencyKey, ComputeConfigBatchUpdateRequest request) {
        ApiResult<Map<String, Object>> command = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (request.values() == null || request.values().isEmpty() || request.values().size() > 32) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "COMPUTE_BATCH_SIZE_INVALID");
        }
        if (request.values().keySet().stream().anyMatch(key -> key != null && key.startsWith(PhoneReplacementPolicyPublicationService.PREFIX))) {
            // A phone policy is its own versioned group. Reject mixed groups before any write.
            var result = phonePolicies.publish(request.values(), request.expectedPolicyVersion(), request.reason(), idempotencyKey, false);
            var data = result.getData();
            return new ApiResult<>(result.getCode(), result.getMessage(), data == null ? null
                    : ComputeConfigBatchResponse.phone(request.values(), null, data.receipt(), data.fieldErrors()));
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : request.values().entrySet()) {
            String key = normalizeText(entry.getKey());
            String value = normalizeText(entry.getValue());
            if (!ComputeConfigRegistry.isComputeParamKey(key)) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "COMPUTE_PARAM_KEY_INVALID");
            }
            String error = validateComputeValue(key, value);
            if (error != null) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), error);
            }
            normalized.put(key, value);
        }
        if (!A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        for (Map.Entry<String, String> entry : normalized.entrySet()) {
            String publicationError = verifyComputeDownloadPublication(entry.getKey(), entry.getValue());
            if (publicationError != null) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), publicationError);
            }
        }
        String trustedOperator = operator(request.operator());
        ComputeConfigBatchUpdateRequest trusted = new ComputeConfigBatchUpdateRequest(
                Map.copyOf(normalized), request.reason().trim(), trustedOperator);
        return deviceIdempotent("E6_COMPUTE_CONFIG_BATCH", idempotencyKey, "batch", trusted, () -> {
            LockedComputeSnapshot locked = lockComputeSnapshot();
            Map<String, String> before = new LinkedHashMap<>();
            Map<String, String> changed = new LinkedHashMap<>();
            normalized.forEach((key, value) -> {
                String current = locked.effective().get(key);
                before.put(key, current);
                if (!current.equals(value)) {
                    changed.put(key, value);
                }
            });
            if (changed.isEmpty()) {
                return ApiResult.fail(409, "E6_VALUE_UNCHANGED");
            }
            Map<String, String> candidate = new LinkedHashMap<>(locked.effective());
            candidate.putAll(changed);
            String invariantError = validateComputeInvariants(candidate, changed.keySet());
            if (invariantError != null) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), invariantError);
            }
            if (e6AmplifiesFinancialOutflow(locked.effective(), candidate, changed.keySet())
                    && coverageBelowRedline()) {
                return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            changed.forEach((key, value) -> configFacade.upsertAdminValue(
                    key, value, "STRING", ComputeConfigRegistry.CONFIG_GROUP, "E6 compute config batch"));
            outboxService.publish("E6_COMPUTE_CONFIG", "batch", "compute.config_changed", detail(
                    "keys", List.copyOf(changed.keySet()), "before", before, "after", changed,
                    "operator", trustedOperator, "reason", trusted.reason(), "ts", clock.millis()));
            auditRequired("compute.config_changed", "E6_COMPUTE_CONFIG", "batch", trustedOperator, detail(
                    "keys", List.copyOf(changed.keySet()), "before", before, "after", changed,
                    "reason", trusted.reason(), "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.ok(new ComputeConfigBatchResponse(
                    Map.copyOf(changed), LocalDateTime.now(clock).toString()));
        });
    }

    private String validateComputeValue(String paramKey, String value) {
        if (paramKey.equals(ComputeConfigRegistry.flagKey("computeShareEnabled"))
                || paramKey.equals(ComputeConfigRegistry.phoneBindingKey("allowReplacement"))) {
            return Set.of("on", "off").contains(value) ? null : "COMPUTE_FLAG_INVALID";
        }
        if (paramKey.equals(ComputeConfigRegistry.coeffKey("h5BaseFactor"))) {
            return "COMPUTE_PARAM_RETIRED";
        }
        if (paramKey.equals(ComputeConfigRegistry.phoneBindingKey("minReplacementIntervalDays"))) {
            return validReplacementDays(value) ? null : "COMPUTE_PHONE_INTERVAL_INVALID";
        }
        if (paramKey.equals(ComputeConfigRegistry.coeffKey("continuityFullHours"))) {
            BigDecimal v = parseComputeNumber(value);
            return (v != null && v.signum() > 0) ? null : "COMPUTE_COEFF_INVALID";
        }
        if (paramKey.startsWith(ComputeConfigRegistry.PARAM_PREFIX + "yieldEstimate.")) {
            BigDecimal v = parseComputeNumber(value);
            return (v != null && v.signum() > 0) ? null : "COMPUTE_YIELD_INVALID";
        }
        if (paramKey.startsWith(ComputeConfigRegistry.PARAM_PREFIX + "gpuTier.")) {
            String tail = paramKey.substring((ComputeConfigRegistry.PARAM_PREFIX + "gpuTier.").length());
            if (tail.endsWith(".tops")) {
                BigDecimal v = parseComputeNumber(value);
                return (v != null && v.signum() > 0) ? null : "COMPUTE_TOPS_INVALID";
            }
            if (tail.endsWith(".label")) {
                return (value.isBlank() || value.length() > 24) ? "COMPUTE_LABEL_INVALID" : null;
            }
            return value.length() > 48 ? "COMPUTE_KEYWORD_INVALID" : null;
        }
        if (paramKey.equals(ComputeConfigRegistry.downloadKey("url"))) {
            if (value.isBlank()) {
                return null;
            }
            return computeDownloadUrlValidationError(value);
        }
        if (paramKey.startsWith(ComputeConfigRegistry.PARAM_PREFIX + "download.")) {
            // 与 PC 侧 lib/admin/installer-url.ts 的 E6_DOWNLOAD_COPY_PATTERN 同一口径:
            // 只校验长度会让「！！！Download the desktop client...」这类测试标点写进库并
            // 下发给用户端(zentao #45)。文案质量必须在服务端也拦一次 —— 前端门禁挡不住
            // 直接调 API 的写入,也拦不住早已存在于库里的脏值。
            return value.isBlank() || value.length() > COMPUTE_DOWNLOAD_TEXT_MAX_LENGTH
                    || TEST_PUNCTUATION.matcher(value).find()
                    ? "COMPUTE_DOWNLOAD_TEXT_INVALID" : null;
        }
        return "COMPUTE_PARAM_KEY_INVALID";
    }

    @Transactional
    public ApiResult<Map<String, Object>> e5Observability() {
        return ApiResult.ok(deviceRepository.e5Observability(supportOwnership.currentCustomerOrderScope()));
    }

    private String sanitizeComputeDownloadUrl(String value) {
        String candidate = value == null ? "" : value.trim();
        return isApprovedComputeDownloadUrl(candidate) ? candidate : "";
    }

    /** Only a concrete installer under a server-configured HTTPS release target may be projected. */
    private boolean isApprovedComputeDownloadUrl(String value) {
        return computeDownloadUrlValidationError(value) == null;
    }

    /** 与 PC 侧一致的长度门。 */
    private static final int COMPUTE_DOWNLOAD_TEXT_MAX_LENGTH = 320;

    /**
     * 连续测试标点(2 个及以上)。与 PC 侧 E6_DOWNLOAD_COPY_PATTERN 的正则同义:
     * 单行正式文案里出现「！！」或「??」是未审内容,不是正式文案。
     */
    private static final Pattern TEST_PUNCTUATION = Pattern.compile("[!?\uFF01\uFF1F]{2,}");

    private String computeDownloadUrlValidationError(String value) {
        if (value == null || value.length() > 300 || value.isBlank()) {
            return "COMPUTE_URL_INVALID";
        }
        try {
            URI uri = URI.create(value.trim());
            String host = uri.getHost();
            String path = uri.getPath();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || path == null
                    || uri.getUserInfo() != null || uri.getFragment() != null) {
                return "COMPUTE_URL_INVALID";
            }
            String normalizedHost = host.toLowerCase(Locale.ROOT);
            if (normalizedHost.equals("baidu.com") || normalizedHost.endsWith(".baidu.com")
                    || normalizedHost.equals("example.com") || normalizedHost.endsWith(".example.com")
                    || normalizedHost.equals("localhost") || normalizedHost.equals("127.0.0.1")) {
                return "COMPUTE_URL_HOST_NOT_ALLOWED";
            }
            if (!path.matches("(?i).+\\.(exe|msi|msix|dmg|pkg|zip)$")) {
                return "COMPUTE_URL_INVALID";
            }
            return isAllowedComputeDownloadTarget(uri) ? null : "COMPUTE_URL_HOST_NOT_ALLOWED";
        } catch (IllegalArgumentException ignored) {
            return "COMPUTE_URL_INVALID";
        }
    }

    private List<URI> configuredDownloadTargets() {
        String raw = configFacade.activeValue(DOWNLOAD_ALLOWED_TARGETS_CONFIG_KEY).orElse("");
        return Arrays.stream(raw.split("[,\\n\\r]+"))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .map(this::parseConfiguredDownloadTarget)
                .filter(Objects::nonNull)
                .toList();
    }

    private URI parseConfiguredDownloadTarget(String value) {
        try {
            URI target = URI.create(value);
            return "https".equalsIgnoreCase(target.getScheme())
                    && target.getHost() != null
                    && target.getUserInfo() == null
                    && target.getQuery() == null
                    && target.getFragment() == null
                    && target.getPath() != null
                    && target.getPath().startsWith("/")
                    ? target : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private boolean isAllowedComputeDownloadTarget(URI candidate) {
        return configuredDownloadTargets().stream().anyMatch(allowed -> {
            if (!allowed.getHost().equalsIgnoreCase(candidate.getHost()) || allowed.getPort() != candidate.getPort()) {
                return false;
            }
            String prefix = allowed.getPath().endsWith("/") ? allowed.getPath() : allowed.getPath() + "/";
            return candidate.getPath().startsWith(prefix);
        });
    }

    /** Validate the final release response; redirects are rejected rather than followed. */
    protected String verifyComputeDownloadPublication(String paramKey, String value) {
        if (!ComputeConfigRegistry.downloadKey("url").equals(paramKey) || value.isBlank()) {
            return null;
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(value))
                    .timeout(Duration.ofSeconds(5))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 300 && status < 400) {
                return "COMPUTE_URL_REDIRECT_FORBIDDEN";
            }
            return status >= 200 && status < 300 ? null : "COMPUTE_URL_UNREACHABLE";
        } catch (Exception ignored) {
            return "COMPUTE_URL_UNREACHABLE";
        }
    }

    /**
     * E6 是一个整体配置，不允许只验证当前输入框。事务内按稳定顺序锁住完整快照，
     * 缺失或已损坏的存量值回落到与只读投影完全相同的注册表默认值。
     */
    private LockedComputeSnapshot lockComputeSnapshot() {
        Map<String, String> raw = new LinkedHashMap<>();
        Map<String, String> effective = new LinkedHashMap<>();
        for (String key : ComputeConfigRegistry.allParamKeys()) {
            var stored = configFacade.activeValueForUpdate(key);
            String rawValue = stored.orElse("");
            String effectiveValue = stored
                    .map(String::trim)
                    .filter(value -> validateComputeValue(key, value) == null)
                    .orElseGet(() -> ComputeConfigRegistry.defaultValue(key));
            if (key.equals(ComputeConfigRegistry.phoneBindingKey("minReplacementIntervalDays")) && stored.isPresent()) {
                effectiveValue = rawValue.trim();
            }
            raw.put(key, rawValue);
            effective.put(key, effectiveValue);
        }
        return new LockedComputeSnapshot(Map.copyOf(raw), Map.copyOf(effective));
    }

    /** 跨字段结构不变量：显卡档位算力严格递增，识别词在全部档位中不产生歧义。 */
    private String validateComputeInvariants(Map<String, String> values, Set<String> changedKeys) {
        // Phone policy has its own invariant below. An unchanged, unavailable
        // computer installer must not prevent disabling or correcting phone binding.
        if (!changedKeys.isEmpty() && changedKeys.stream().allMatch(key -> key.startsWith("E.compute.phoneBinding."))) {
            return null;
        }
        String shareFlag = values.getOrDefault(ComputeConfigRegistry.flagKey("computeShareEnabled"), "off");
        String installer = values.getOrDefault(ComputeConfigRegistry.downloadKey("url"), "");
        if ("on".equals(shareFlag) && sanitizeComputeDownloadUrl(installer).isBlank()) {
            return "COMPUTE_SHARE_INSTALLER_REQUIRED";
        }
        BigDecimal previousTops = null;
        Set<String> keywords = new java.util.HashSet<>();
        for (String tierId : ComputeConfigRegistry.GPU_TIER_IDS) {
            BigDecimal tops = parseComputeNumber(values.get(ComputeConfigRegistry.gpuTierKey(tierId, "tops")));
            if (tops == null || (previousTops != null && tops.compareTo(previousTops) <= 0)) {
                return "COMPUTE_GPU_TOPS_ORDER_INVALID";
            }
            previousTops = tops;
            for (String slot : ComputeConfigRegistry.KEYWORD_SLOTS) {
                String keyword = values.getOrDefault(ComputeConfigRegistry.gpuTierKey(tierId, slot), "").trim();
                if (!keyword.isBlank() && !keywords.add(keyword.toLowerCase(Locale.ROOT))) {
                    return "COMPUTE_GPU_KEYWORD_DUPLICATE";
                }
            }
        }
        return null;
    }

    /**
     * B1 资金安全方向：打开入口、提高收益/折算/TOPS、提高 H5 系数或缩短满额时长
     * 都会扩大潜在支出；收紧方向在红线下仍保持可用，便于止损和回滚。
     */
    private boolean e6AmplifiesFinancialOutflow(
            Map<String, String> before,
            Map<String, String> candidate,
            Set<String> changedKeys) {
        String shareKey = ComputeConfigRegistry.flagKey("computeShareEnabled");
        if (changedKeys.contains(shareKey)
                && "off".equals(before.get(shareKey))
                && "on".equals(candidate.get(shareKey))) {
            return true;
        }
        String continuityKey = ComputeConfigRegistry.coeffKey("continuityFullHours");
        if (changedKeys.contains(continuityKey) && computeDecreases(before, candidate, continuityKey)) {
            return true;
        }
        String topsBaselineKey = ComputeConfigRegistry.yieldKey("topsBaseline");
        if (changedKeys.contains(topsBaselineKey) && computeDecreases(before, candidate, topsBaselineKey)) {
            return true;
        }
        for (String yieldKey : List.of("dailyUsdtPerBaseline", "nexPerUsdt")) {
            String key = ComputeConfigRegistry.yieldKey(yieldKey);
            if (changedKeys.contains(key) && computeIncreases(before, candidate, key)) {
                return true;
            }
        }
        for (String tierId : ComputeConfigRegistry.GPU_TIER_IDS) {
            String key = ComputeConfigRegistry.gpuTierKey(tierId, "tops");
            if (changedKeys.contains(key) && computeIncreases(before, candidate, key)) {
                return true;
            }
        }
        return false;
    }

    private boolean computeIncreases(Map<String, String> before, Map<String, String> candidate, String key) {
        return parseComputeNumber(candidate.get(key)).compareTo(parseComputeNumber(before.get(key))) > 0;
    }

    private boolean computeDecreases(Map<String, String> before, Map<String, String> candidate, String key) {
        return parseComputeNumber(candidate.get(key)).compareTo(parseComputeNumber(before.get(key))) < 0;
    }

    private record LockedComputeSnapshot(Map<String, String> raw, Map<String, String> effective) {}

    private BigDecimal parseComputeNumber(String v) {
        try {
            return new BigDecimal(v.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Transactional
    public ApiResult<List<DevicePhoneTierRewardView>> phoneTierRewards() {
        List<DevicePhoneTierRewardView> rewards = catalogRepository.listPhoneTierRewards();
        return ApiResult.ok(rewards);
    }

    @Transactional
    public ApiResult<DevicePhoneTierRewardView> updatePhoneTierReward(
            Integer tier,
            String idempotencyKey,
            DevicePhoneTierRewardUpdateRequest request) {
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (tier == null || tier < 1 || tier > 5) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PHONE_TIER_INVALID");
        }
        if (request == null || request.expectedRevision() == null || request.expectedRevision() < 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PHONE_TIER_REVISION_REQUIRED");
        }
        if ((request.dailyUsdt() == null || request.dailyUsdt().compareTo(BigDecimal.ZERO) <= 0)
                && (request.dailyNex() == null || request.dailyNex().compareTo(BigDecimal.ZERO) <= 0)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PHONE_TIER_REWARD_REQUIRED");
        }
        if (request.dailyUsdt() != null && !validPositiveDecimal18x6(request.dailyUsdt())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PHONE_TIER_USDT_INVALID");
        }
        if (request.dailyNex() != null && !validPositiveDecimal18x6(request.dailyNex())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "PHONE_TIER_NEX_INVALID");
        }
        if (!A2ReplayContext.isReplaying()
                && (request.dailyUsdt() != null && !hasAuthority("device_e2_phone_tier_usdt")
                    || request.dailyNex() != null && !hasAuthority("device_e2_phone_tier_nex"))) {
            return ApiResult.fail(403, "PHONE_TIER_ASSET_PERMISSION_REQUIRED");
        }
        DevicePhoneTierRewardUpdateRequest trusted = new DevicePhoneTierRewardUpdateRequest(
                request.dailyUsdt(), request.dailyNex(), request.expectedRevision(),
                request.reason().trim(), operator(request.operator()));
        return deviceIdempotent("E2_PHONE_TIER_UPDATE", idempotencyKey, String.valueOf(tier), trusted, () -> {
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "phone_tier", String.valueOf(tier)) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            DevicePhoneTierRewardView before = catalogRepository.findPhoneTierReward(tier).orElse(null);
            if (before == null) {
                return ApiResult.fail(404, "PHONE_TIER_NOT_FOUND");
            }
            boolean reviewedTier = holdsE2ApprovalLock(new AuditLockTarget("E", "phone_tier", String.valueOf(tier)));
            if (reviewedTier && before.revision() != null && before.revision() > trusted.expectedRevision()) {
                throw new E2TaskPricingApproval.ConfirmedPricingRecheck(409, "PHONE_TIER_VERSION_CONFLICT");
            }
            BigDecimal nextUsdt = trusted.dailyUsdt() == null ? before.dailyUsdt() : trusted.dailyUsdt();
            BigDecimal nextNex = trusted.dailyNex() == null ? before.dailyNex() : trusted.dailyNex();
            List<DevicePhoneTierRewardView> tiers = catalogRepository.listPhoneTierRewards();
            if (!isMonotonicPhoneTier(tiers, tier, nextUsdt, DevicePhoneTierRewardView::dailyUsdt)
                    || !isMonotonicPhoneTier(tiers, tier, nextNex, DevicePhoneTierRewardView::dailyNex)) {
                return ApiResult.fail(400, "PHONE_TIER_MONOTONICITY_INVALID");
            }
            if (nextUsdt.compareTo(before.dailyUsdt()) > 0 || nextNex.compareTo(before.dailyNex()) > 0) {
                if (!reviewedTier) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
                TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
                boolean unavailable = e2CoverageUnavailable(coverage);
                if (unavailable || coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0) {
                    var failure = OpsErrorCode.COVERAGE_BELOW_REDLINE;
                    if (!unavailable && reviewedTier && trusted.expectedRevision().equals(before.revision())) {
                        throw new E2TaskPricingApproval.ConfirmedPricingRecheck(failure.httpStatus(), failure.name());
                    }
                    return ApiResult.fail(failure.httpStatus(), failure.name());
                }
            }
            DevicePhoneTierRewardView updated = catalogRepository
                    .updatePhoneTierReward(tier, trusted, LocalDateTime.now(clock))
                    .orElse(null);
            if (updated == null) return ApiResult.fail(409, "PHONE_TIER_VERSION_CONFLICT");
            auditRequired("E2_PHONE_TIER_REWARD_CHANGED", "PHONE_TIER_REWARD", String.valueOf(tier),
                    trusted.operator(), detail(
                            "tier", tier,
                            "beforeDailyUsdt", before.dailyUsdt(),
                            "afterDailyUsdt", updated.dailyUsdt(),
                            "beforeDailyNex", before.dailyNex(),
                            "afterDailyNex", updated.dailyNex(),
                            "reason", trusted.reason(),
                            "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.ok(updated);
        });
    }

    public ApiResult<DeviceTaskView> createTask(String idempotencyKey, DeviceTaskUpsertRequest request) {
        return createTask(idempotencyKey, request, null);
    }

    private ApiResult<DeviceTaskView> createTask(String idempotencyKey, DeviceTaskUpsertRequest request,
                                                String reviewedRevision) {
        ApiResult<DeviceTaskView> guard = requireTaskCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        DeviceTaskUpsertRequest trusted = trustedTaskRequest(request);
        Supplier<ApiResult<DeviceTaskView>> action = () -> {
            simulationPolicies.lockE3Configuration();
            LocalDateTime now = LocalDateTime.now(clock);
            LocalDateTime catalogTime = now.truncatedTo(ChronoUnit.SECONDS);
            if (trusted.simulation() == null) {
                ApiResult<DeviceTaskView> pricingGuard = guardTaskLifecycle(
                        catalogRepository.lockTaskCatalog(), null, trusted, catalogTime, reviewedRevision);
                if (pricingGuard != null) return pricingGuard;
            }
            boolean enabled = "active".equals(trusted.status()) && trusted.simulation().enabled();
            if (enabled && simulationPolicies.phonePoolEmptyForUpdate() && coverageBelowRedline()) {
                return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            String taskId = nextTaskId();
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device_task", taskId) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            DeviceTaskView created = catalogRepository.createTask(taskId, trusted, catalogTime);
            if(trusted.simulation()!=null) {
                publishTaskSimulation(created,trusted.simulation(),now);
                created=created.withSimulation(simulationPolicies.typeView(taskId));
            } else taskPriceHistoryService.recordCurrentPrice(
                    created.taskId(), E2TaskPriceHistoryService.SOURCE_PC_CREATE, now);
            auditRequired("E2_TASK_CREATED", "DEVICE_TASK", created.taskId(), trusted.operator(), detail(
                    "taskId", created.taskId(), "name", created.name(), "price", created.price(),
                    "taskClass", created.taskClass(), "model", created.model(),
                    "minReward", created.minReward(), "maxReward", created.maxReward(),
                    "minVram", created.minVram(), "killInit", created.killInit(),
                    "scheduling", created.scheduling(),
                    "simulation", created.simulation(),
                    "reason", trusted.reason(), "idempotencyKey", idempotencyKey.trim(),
                    "operationId", A2ReplayContext.operationId()));
            return ApiResult.ok(created);
        };
        return reviewedRevision == null ? deviceIdempotent("E2_TASK_CREATE", idempotencyKey, "", trusted, action)
                : action.get();
    }

    public ApiResult<DeviceTaskView> updateTask(String taskId, String idempotencyKey, DeviceTaskUpsertRequest request) {
        return updateTask(taskId, idempotencyKey, request, null);
    }

    private ApiResult<DeviceTaskView> updateTask(String taskId, String idempotencyKey, DeviceTaskUpsertRequest request,
                                                String reviewedRevision) {
        simulationPolicies.requirePhoneType(taskId);
        ApiResult<DeviceTaskView> guard = requireTaskCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        DeviceTaskUpsertRequest input = trustedTaskRequest(request);
        Supplier<ApiResult<DeviceTaskView>> action = () -> {
            simulationPolicies.lockE3Configuration();
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device_task", taskId) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            String normalized = normalizeId(taskId);
            List<DeviceTaskView> catalog = catalogRepository.lockTaskCatalog();
            DeviceTaskView before = catalogRepository.findTaskForUpdate(normalized).orElse(null);
            if (before == null) {
                return reviewedRevision == null ? ApiResult.fail(404, "TASK_NOT_FOUND")
                        : ApiResult.fail(409, "E2_TASK_PRICING_STALE");
            }
            if (before.simulation() == null) return ApiResult.fail(409, "SIMULATED_TASK_POLICY_VERSION_CONFLICT");
            boolean beforeEnabled = before.simulation().enabled();
            if (request.simulation().enabled() != null && request.simulation().enabled() != beforeEnabled)
                return ApiResult.fail(422, "TASK_STATUS_REQUIRES_LIFECYCLE_ACTION");
            DeviceTaskUpsertRequest trusted = trustedTaskRequest(request, before.status(), beforeEnabled);
            LocalDateTime now = LocalDateTime.now(clock);
            LocalDateTime catalogTime = now.truncatedTo(ChronoUnit.SECONDS);
            if (reviewedRevision != null) {
                ApiResult<DeviceTaskView> pricingGuard = guardTaskLifecycle(
                        catalog, before, trusted, catalogTime, reviewedRevision);
                if (pricingGuard != null) return pricingGuard;
            }
            if(before.simulation()!=null&&trusted.simulation()==null)
                return ApiResult.fail(422,"SIMULATED_TASK_SETTINGS_REQUIRED");
            try { before.scheduling().merge(trusted); }
            catch (IllegalArgumentException invalid) { return ApiResult.fail(422, invalid.getMessage()); }
            if (!before.status().equals(trusted.status())) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        "TASK_STATUS_REQUIRES_LIFECYCLE_ACTION");
            }
            if (reviewedRevision == null && before.simulation() == null) {
                ApiResult<DeviceTaskView> pricingGuard = guardTaskLifecycle(catalog, before, trusted, catalogTime, null);
                if (pricingGuard != null) return pricingGuard;
            }
            DeviceTaskView updated = catalogRepository.updateTask(normalized, trusted, catalogTime).orElse(before);
            if(trusted.simulation()!=null) {
                publishTaskSimulation(updated,trusted.simulation(),now);
                updated=updated.withSimulation(simulationPolicies.typeView(normalized));
            }
            if (trusted.simulation()==null && before.price() != null && updated.price() != null
                    && before.price().compareTo(updated.price()) != 0) {
                taskPriceHistoryService.recordCurrentPrice(
                        normalized, E2TaskPriceHistoryService.SOURCE_PC_UPDATE, now);
            }
            auditRequired("E2_TASK_UPDATED", "DEVICE_TASK", normalized, trusted.operator(), detail(
                "taskId", normalized,
                "beforeName", before.name(),
                "afterName", updated.name(),
                "beforePrice", before.price(),
                "afterPrice", updated.price(),
                "beforeRequirement", before.requirement(),
                "afterRequirement", updated.requirement(),
                "beforeTaskClass", before.taskClass(),
                "afterTaskClass", updated.taskClass(),
                "beforeModel", before.model(),
                "afterModel", updated.model(),
                "beforeMinReward", before.minReward(),
                "afterMinReward", updated.minReward(),
                "beforeMaxReward", before.maxReward(),
                "afterMaxReward", updated.maxReward(),
                "beforeMinVram", before.minVram(),
                "afterMinVram", updated.minVram(),
                "beforeKillInit", before.killInit(),
                "afterKillInit", updated.killInit(),
                "beforeScheduling", before.scheduling(),
                "afterScheduling", updated.scheduling(),
                "simulation", updated.simulation(),
                "reason", trusted.reason(),
                "idempotencyKey", idempotencyKey.trim(),
                "operationId", A2ReplayContext.operationId()));
            return ApiResult.ok(updated);
        };
        return reviewedRevision == null ? deviceIdempotent("E2_TASK_UPDATE", idempotencyKey, taskId, input, action)
                : action.get();
    }

    public ApiResult<DeviceTaskView> updateTaskPrice(String taskId, String idempotencyKey, DeviceTaskPriceRequest request) {
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        DeviceTaskPriceRequest trusted = new DeviceTaskPriceRequest(
                request.price(), request.reason().trim(), operator(request.operator()));
        return deviceIdempotent("E2_TASK_PRICE", idempotencyKey, taskId, trusted, () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_task", taskId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (trusted.price() == null || trusted.price().compareTo(BigDecimal.ZERO) <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_PRICE_INVALID");
        }
        String normalized = normalizeId(taskId);
        DeviceTaskView before = catalogRepository.findTaskForUpdate(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "TASK_NOT_FOUND");
        }
        if(before.simulation()!=null)return ApiResult.fail(422,"SIMULATED_TASK_FIXED_REWARD_REQUIRES_EDIT");
        LocalDateTime now = LocalDateTime.now(clock);
        DeviceTaskView updated = catalogRepository.updateTaskPrice(normalized, trusted.price(), now).orElse(before);
        if (before.price() != null && updated.price() != null
                && before.price().compareTo(updated.price()) != 0) {
            taskPriceHistoryService.recordCurrentPrice(
                    normalized, E2TaskPriceHistoryService.SOURCE_PC_PRICE, now);
        }
        auditRequired("E2_TASK_PRICE_CHANGED", "DEVICE_TASK", normalized, trusted.operator(), detail(
                "taskId", normalized,
                "beforePrice", before.price(),
                "afterPrice", updated.price(),
                "reason", trusted.reason(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    public ApiResult<DeviceTaskView> updateTaskStatus(String taskId, String idempotencyKey, DeviceTaskStatusRequest request) {
        return updateTaskStatus(taskId,idempotencyKey,request,null);
    }
    private ApiResult<DeviceTaskView> updateTaskStatus(String taskId,String idempotencyKey,DeviceTaskStatusRequest request,Long reviewedVersion) {
        if(request==null || !"PHONE".equals(request.poolCode()))throw new BizException(422,"TASK_POOL_FORMAT_RETIRED");
        simulationPolicies.requirePhoneType(taskId);
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        DeviceTaskStatusRequest trusted = new DeviceTaskStatusRequest(
                request.status(), request.reason().trim(), operator(request.operator()),request.poolCode());
        return deviceIdempotent("E2_TASK_STATUS", idempotencyKey, taskId, trusted, () -> {
        simulationPolicies.lockE3Configuration();
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_task", taskId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String status = normalizeTaskStatus(trusted.status());
        if (status == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_STATUS_INVALID");
        }
        String normalized = normalizeId(taskId);
        DeviceTaskView before = catalogRepository.findTaskForUpdate(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "TASK_NOT_FOUND");
        }
        if(before.simulation()!=null && !A2ReplayContext.isReplaying())
            return ApiResult.fail(409,"A2_CONFIRMATION_REQUIRED");
        if(!Objects.equals(reviewedVersion,before.simulation()==null?null:before.simulation().version()))
            return ApiResult.fail(409,"SIMULATED_TASK_POLICY_VERSION_CONFLICT");
        // PHONE status belongs to the immutable SIM policy; the legacy kill flag may reflect a disabled creation.
        boolean beforeEnabled = before.simulation().enabled();
        boolean nextEnabled = "active".equals(status);
        if (nextEnabled && !beforeEnabled && simulationPolicies.phonePoolEmptyForUpdate() && coverageBelowRedline()) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
        ApiResult<DeviceTaskView> inUseGuard = requireTaskNotReferencedBySku(normalized, status);
        if (inUseGuard != null) {
            return inUseGuard;
        }
        DeviceTaskView updated = catalogRepository.updateTaskStatus(normalized, status, LocalDateTime.now(clock)).orElse(before);
        if(before.simulation()!=null) {
            var type=before.simulation();
            publishTaskSimulation(updated,new ffdd.opsconsole.device.dto.TaskSimulationSettings(type.durationSeconds(),
                    nextEnabled,type.version()),LocalDateTime.now(clock));
            updated=updated.withSimulation(simulationPolicies.typeView(normalized));
        }
        auditRequired("E2_TASK_STATUS_CHANGED", "DEVICE_TASK", normalized, trusted.operator(), detail(
                "taskId", normalized,
                "fromStatus", before.status(),
                "toStatus", updated.status(),
                "reason", trusted.reason(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(updated);
        });
    }

    public ApiResult<Map<String, Object>> deleteTask(String taskId, String idempotencyKey, DeviceTaskStatusRequest request) {
        return deleteTask(taskId, idempotencyKey, request, null);
    }

    private ApiResult<Map<String, Object>> deleteTask(String taskId, String idempotencyKey, DeviceTaskStatusRequest request,
                                                    String reviewedRevision) {
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return command;
        }
        DeviceTaskStatusRequest trusted = new DeviceTaskStatusRequest(
                request.status(), request.reason().trim(), operator(request.operator()));
        Supplier<ApiResult<Map<String, Object>>> action = () -> {
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_task", taskId) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        String normalized = normalizeId(taskId);
        List<DeviceTaskView> catalog = catalogRepository.lockTaskCatalog();
        DeviceTaskView before = catalogRepository.findTaskForUpdate(normalized).orElse(null);
        if (before == null) {
            return reviewedRevision == null ? ApiResult.fail(404, "TASK_NOT_FOUND")
                    : ApiResult.fail(409, "E2_TASK_PRICING_STALE");
        }
        return ApiResult.fail(422, before.simulation() == null ? "TASK_POOL_FORMAT_RETIRED"
                : "SIMULATED_TASK_DISABLE_IN_SETTINGS");
        };
        return reviewedRevision == null ? deviceIdempotent("E2_TASK_DELETE", idempotencyKey, taskId, trusted, action)
                : action.get();
    }

    record E2TaskLifecycleReview(AuditLockTarget target, String revision, String before, String after) {}

    ApiResult<E2TaskLifecycleReview> previewTaskLifecycleApproval(Map<String, Object> values, String reason) {
        String action = str(values, "action");
        boolean create = "create".equals(action);
        boolean delete = "delete".equals(action);
        DeviceTaskUpsertRequest request = delete ? null : buildTaskUpsertRequest(values, reason, null);
        ApiResult<?> guard = delete ? requireE1Command("review", reason) : requireTaskCommand("review", request, true);
        if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        DeviceTaskUpsertRequest trusted = delete ? null : trustedTaskRequest(request);
        List<DeviceTaskView> catalog = catalogRepository.lockTaskCatalog();
        DeviceTaskView before = create ? null
                : catalogRepository.findTaskForUpdate(normalizeId(str(values, "taskId"))).orElse(null);
        if (!create && before == null) return ApiResult.fail(404, "TASK_NOT_FOUND");
        if (delete && before.simulation() == null) return ApiResult.fail(422, "TASK_POOL_FORMAT_RETIRED");
        if (create && trusted.simulation() != null || before != null && before.simulation() != null) {
            return ApiResult.fail(422, "E2_TASK_PRICING_APPROVAL_NOT_REQUIRED");
        }
        if (delete) {
            guard = requireTaskNotReferencedBySku(before.taskId());
            if (guard != null) return ApiResult.fail(guard.getCode(), guard.getMessage());
        } else if (before != null && !before.status().equals(trusted.status())) {
            return ApiResult.fail(409, "TASK_STATUS_REQUIRES_LIFECYCLE_ACTION");
        }
        if (trusted != null && trusted.simulation() != null && trusted.simulation().expectedVersion() != 0) {
            return ApiResult.fail(409, "SIMULATED_TASK_POLICY_VERSION_CONFLICT");
        }
        if (trusted != null) {
            try {
                TaskSchedulingSettings scheduling = create
                        ? TaskSchedulingSettings.defaults(trusted.taskClass(), trusted.model()) : before.scheduling();
                scheduling.merge(trusted);
            } catch (IllegalArgumentException invalid) {
                return ApiResult.fail(422, invalid.getMessage());
            }
        }
        var impact = E2TaskLifecycleImpact.compare(
                catalog, before, trusted, taskCatalogWriteTime(), testCloudAdmission.legacyTaskConfig());
        if (!impact.widens()) {
            return ApiResult.fail(422, "E2_TASK_PRICING_APPROVAL_NOT_REQUIRED");
        }
        if (e2TaskPricingCoverageBelowRedline()) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
        String targetId = create ? "new-" + trusted.taskClass() : before.taskId();
        return ApiResult.ok(new E2TaskLifecycleReview(new AuditLockTarget("E", E2TaskPricingApproval.LIFECYCLE_LOCK, targetId),
                taskLifecycleRevision(impact, before), impact.describe(false), impact.describe(true)));
    }

    ApiResult<?> executeApprovedTaskLifecycle(String idempotencyKey, Map<String, Object> values, String reason,
                                              String reviewedRevision, AuditLockTarget target) {
        if (!holdsE2ApprovalLock(target) || !StringUtils.hasText(reviewedRevision)) {
            return ApiResult.fail(403, "E2_TASK_PRICING_APPROVAL_FORBIDDEN");
        }
        String taskId = str(values, "taskId");
        return switch (str(values, "action")) {
            case "create" -> createTask(idempotencyKey, buildTaskUpsertRequest(values, reason, null), reviewedRevision);
            case "update" -> updateTask(taskId, idempotencyKey, buildTaskUpsertRequest(values, reason, null), reviewedRevision);
            case "delete" -> deleteTask(taskId, idempotencyKey, new DeviceTaskStatusRequest(null, reason, null), reviewedRevision);
            default -> ApiResult.fail(422, "E2_TASK_PRICING_PROPOSAL_INVALID");
        };
    }

    private <T> ApiResult<T> guardTaskLifecycle(List<DeviceTaskView> catalog, DeviceTaskView before,
                                               DeviceTaskUpsertRequest request, LocalDateTime now, String reviewedRevision) {
        var impact = E2TaskLifecycleImpact.compare(catalog, before, request, now, testCloudAdmission.legacyTaskConfig());
        if (reviewedRevision != null && !reviewedRevision.equals(taskLifecycleRevision(impact, before))) {
            return ApiResult.fail(409, "E2_TASK_PRICING_STALE");
        }
        if (!impact.widens()) return null;
        if (reviewedRevision == null) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        return e2TaskPricingCoverageBelowRedline()
                ? ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(), OpsErrorCode.COVERAGE_BELOW_REDLINE.name())
                : null;
    }

    private String taskLifecycleRevision(E2TaskLifecycleImpact.Impact impact, DeviceTaskView before) {
        return e1RequestHash("E2_TASK_LIFECYCLE_REVISION", before == null ? "" : before.taskId(),
                detail("impact", impact, "currentTask", before));
    }

    private LocalDateTime taskCatalogWriteTime() {
        // The catalog stores timestamps in whole seconds and uses the row id to break ties.
        return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
    }

    private ApiResult<DeviceTaskView> requireTaskNotReferencedBySku(String taskId, String nextStatus) {
        if (!"inactive".equals(nextStatus)) {
            return null;
        }
        List<DeviceSkuView> refs = catalogRepository.findSkusByAiUnlocks(taskId);
        if (refs.isEmpty()) {
            return null;
        }
        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), taskInUseBySkuMessage(refs));
    }

    private ApiResult<Map<String, Object>> requireTaskNotReferencedBySku(String taskId) {
        List<DeviceSkuView> refs = catalogRepository.findSkusByAiUnlocks(taskId);
        if (refs.isEmpty()) {
            return null;
        }
        return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), taskInUseBySkuMessage(refs));
    }

    private String taskInUseBySkuMessage(List<DeviceSkuView> refs) {
        List<String> labels = refs.stream()
                .map(sku -> String.format("%s(%s)", sku.name(), sku.skuId()))
                .toList();
        return "任务正在被 E1 SKU 使用,请先到 E1 修改这些 SKU 的解锁算力池:" + String.join("、", labels);
    }

    public ApiResult<PageResult<DeviceOrderView>> orders(DeviceOrderQueryRequest request) {
        return ApiResult.ok(catalogRepository.pageOrders(request));
    }

    @Transactional
    public Map<String, Long> orderCounts(String keyword, Long userId, String createdFrom,
            String createdTo, String supportAdminId) {
        var scope = supportOwnership.currentCustomerOrderScope();
        Long advisorAdminId = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var window = ffdd.opsconsole.shared.config.BusinessDateWindow.parse(createdFrom, createdTo);
        var counts = new LinkedHashMap<String, Long>();
        for (String state : List.of("placed", "paid", "provisioning", "activated", "inventory", "refunded",
                "cancelled", "expired", "payment_failed", "provisioning_failed", "chargeback")) {
            counts.put(state, 0L);
        }
        for (var row : catalogRepository.orderCounts(keyword, userId, scope, advisorAdminId, window)) {
            counts.put(row.stateKey(), row.quantity());
        }
        return counts;
    }

    @Transactional
    public ApiResult<PageResult<DeviceOrderView>> ordersWithCustomers(DeviceOrderQueryRequest request, Long userId,
            String createdFrom, String createdTo, String supportAdminId) {
        var scope = supportOwnership.currentCustomerOrderScope();
        Long advisorAdminId = supportOwnership.customerOrderAdvisorFilter(scope, supportAdminId);
        var window = ffdd.opsconsole.shared.config.BusinessDateWindow.parse(createdFrom, createdTo);
        var page = catalogRepository.pageOrders(request, userId, scope, advisorAdminId, window);
        var ids = page.getRecords().stream().map(row -> Long.valueOf(row.userNo().substring(1))).toList();
        var customers = customerIdentities.customers(ids);
        var records = new java.util.ArrayList<DeviceOrderView>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            records.add(orderCustomer(page.getRecords().get(i), customers.get(ids.get(i))));
        }
        return ApiResult.ok(new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), records));
    }

    public ApiResult<DeviceOrderDetailView> order(String orderNo) {
        return orderDetails(orderNo, false);
    }

    @Transactional
    public ApiResult<DeviceOrderDetailView> orderWithCustomer(String orderNo) {
        return orderDetails(orderNo, true);
    }

    private ApiResult<DeviceOrderDetailView> orderDetails(String orderNo, boolean includeCustomer) {
        String normalizedOrderNo = normalizeId(orderNo);
        DeviceOrderView order = catalogRepository.findOrder(normalizedOrderNo).orElse(null);
        DeviceOrderFacts facts = catalogRepository.findOrderFacts(normalizedOrderNo).orElse(null);
        if (order == null || facts == null || (includeCustomer
                && !supportOwnership.canReadCustomerOrder(supportOwnership.currentCustomerOrderScope(), facts.userId()))) {
            return ApiResult.fail(404, "ORDER_NOT_FOUND");
        }
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        BigDecimal current = coverage == null ? null : coverage.coverageRatio();
        BigDecimal redline = coverage == null ? null : coverage.redlinePct();
        BigDecimal projected = projectedCoverage(coverage, facts.amountUsdt());
        boolean refundAllowed = ORDER_REFUNDABLE_STATES.contains(normalizeOrderState(order.state()))
                && !refundCoverageBlocked(coverage, facts.amountUsdt());
        // 仅暴露当前真正可执行的渠道。原支付渠道需要 PSP 退款适配器，未接通前必须失败关闭，
        // 也不能在控制台给运营一个注定失败的选项。
        List<String> channels = List.of("WALLET");
        var devices=catalogRepository.listOrderDevices(normalizedOrderNo);
        return ApiResult.ok(new DeviceOrderDetailView(
                includeCustomer
                        ? orderCustomer(order, customerIdentities.customers(List.of(facts.userId())).get(facts.userId()))
                        : order,
                facts.userId(),
                facts.quantity(),
                facts.orderType(),
                facts.subtotalUsdt(),
                facts.discountUsdt(),
                facts.paymentNo(),
                facts.paymentMethod(),
                facts.paymentStatus(),
                facts.orderStatus(),
                facts.activationStatus(),
                facts.deviceId(),
                facts.deviceInstanceNo(),
                facts.activatedAt(),
                catalogRepository.listOrderHistory(normalizedOrderNo),
                catalogRepository.listOrderFunding(normalizedOrderNo),
                current,
                redline,
                projected,
                refundAllowed,
                channels,
                devices,
                refundImpacts.read(normalizedOrderNo,facts.userId(),facts.orderType(),devices)));
    }

    private static DeviceOrderView orderCustomer(DeviceOrderView order,
            ffdd.opsconsole.finance.mapper.D1CustomerIdentityMapper.Customer customer) {
        return customer == null ? order.withCustomerIdentity(null, null, null, null)
                : order.withCustomerIdentity(StringUtils.hasText(customer.nickname()) ? customer.nickname() : null,
                        customer.supportAdvisorName(),
                        customer.supportAdvisorAccount(), customer.supportAdvisorAlias());
    }

    private ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope deviceReadScope() {
        return supportOwnership.currentSupportReader() ? supportOwnership.defaultQueryScope(null, null) : null;
    }

    private void requireDeviceCustomer(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope,
            Long customerId, String missingCode) {
        if (scope != null && !supportOwnership.canReadInScope(scope, customerId)) {
            throw new BizException(404, missingCode);
        }
    }

    private void requireOrderScope(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, String orderNo) {
        if (scope == null) return;
        var facts = catalogRepository.findOrderFacts(normalizeId(orderNo)).orElse(null);
        requireDeviceCustomer(scope, facts == null ? null : facts.userId(), "ORDER_NOT_FOUND");
    }

    private void requireDeviceScope(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope, Long deviceId) {
        if (scope == null) return;
        var device = deviceRepository.findDevice(deviceId).orElse(null);
        requireDeviceCustomer(scope, device == null ? null : device.userId(), "DEVICE_NOT_FOUND");
    }

    public void requireScopedCommandTarget(AuditReplayCommand command, Long actorId) {
        if (command == null || actorId == null || !"E".equalsIgnoreCase(command.domain())) return;
        String operation = command.op();
        if (operation == null) return;
        if (!Set.of("e4_order_refund", "e4_order_cancel", "e4_order_terminal", "e4_order_state",
                "e3_restore", "e5_device_activate", "e5_device_force_activate", "e5_device_deactivate",
                "e5_device_unbind", "e5_device_batch_pause", "e5_device_batch_resume",
                LegacyUnknownZeroCreditCases.OP).contains(operation)
                || !supportOwnership.supportReader(actorId)) return;
        if (Set.of("e3_restore", "e5_device_activate", "e5_device_force_activate",
                LegacyUnknownZeroCreditCases.OP).contains(operation)) testCloudAdmission.lock();
        var scope = supportOwnership.defaultQueryScopeForActor(actorId);
        if (operation.startsWith("e4_order_")) {
            requireOrderScope(scope, str(command.params(), "orderNo"));
        } else if (operation.startsWith("e5_device_batch_")) {
            requireDeviceCustomer(scope, longVal(command.params(), "userId"), "DEVICE_NOT_FOUND");
        } else {
            requireDeviceScope(scope, longVal(command.params(), "deviceId"));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOrderView> refundOrder(String orderNo, String idempotencyKey, DeviceOrderActionRequest request) {
        requireOrderScope(deviceReadScope(), orderNo);
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
            return ApiResult.fail(409, "E4_REFUND_APPROVAL_REQUIRED");
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_order", orderNo) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        ApiResult<Map<String, Object>> command = requireE1Command(
                idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        String actor = operator(request.operator());
        // Optional for A2 tickets proposed before reasons existed; a supplied code must be known.
        String refundReasonCode = null;
        if (StringUtils.hasText(request.refundReasonCode())) {
            OrderRefundReason reason = OrderRefundReason.parse(request.refundReasonCode()).orElse(null);
            if (reason == null) return ApiResult.fail(422, "E4_REFUND_REASON_INVALID");
            refundReasonCode = reason.name();
        }
        DeviceOrderActionRequest trusted = new DeviceOrderActionRequest(
                request.terminalState(), request.refundChannel(), request.reason().trim(), actor, refundReasonCode, null,
                request.refundAmountUsdt() == null ? null : request.refundAmountUsdt().stripTrailingZeros());
        return deviceIdempotent("E4_ORDER_REFUND", idempotencyKey, normalizeId(orderNo), trusted,
                () -> transitionOrder(orderNo, idempotencyKey, trusted, "refunded", "E4_ORDER_REFUNDED"));
    }

    public record OrderRefundReview(String state, BigDecimal originalAmountUsdt, BigDecimal refundAmountUsdt) {}

    /** The same refundable ceiling and amount validation serve A2 review and execution. */
    public OrderRefundReview refundProposalReview(AuditReplayCommand command, String reason) {
        String orderNo = normalizeId(str(command.params(), "orderNo"));
        var order = catalogRepository.findOrder(orderNo).orElseThrow(() -> new BizException(404, "ORDER_NOT_FOUND"));
        var facts = catalogRepository.findOrderFacts(orderNo).orElseThrow(() -> new BizException(404, "ORDER_NOT_FOUND"));
        if (!ORDER_REFUNDABLE_STATES.contains(normalizeOrderState(order.state()))) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        return new OrderRefundReview(order.state(), facts.amountUsdt(),
                refundAmount(facts, refundAmountParam(command.params()), reason));
    }

    private static BigDecimal refundAmountParam(Map<String, Object> params) {
        BigDecimal amount = decimal(params, "refundAmountUsdt");
        if (params.get("refundAmountUsdt") != null && amount == null) {
            throw new BizException(422, "E4_REFUND_AMOUNT_INVALID");
        }
        return amount;
    }

    private static BigDecimal refundAmount(DeviceOrderFacts facts, BigDecimal requested, String reason) {
        BigDecimal full = facts.amountUsdt();
        BigDecimal amount = requested == null ? full : requested;
        if (full == null || amount == null || amount.signum() <= 0 || amount.compareTo(full) > 0
                || amount.stripTrailingZeros().scale() > 6) {
            throw new BizException(422, "E4_REFUND_AMOUNT_INVALID");
        }
        if (amount.compareTo(full) < 0 && !StringUtils.hasText(reason)) {
            throw new BizException(422, "E4_REFUND_REASON_REQUIRED");
        }
        return amount.setScale(6);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOrderView> cancelOrder(String orderNo, String idempotencyKey, DeviceOrderActionRequest request) {
        requireOrderScope(deviceReadScope(), orderNo);
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_order", normalizeId(orderNo)) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        ApiResult<Map<String, Object>> command = requireE1Command(
                idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        String actor = operator(request.operator());
        ApiResult<String> closeReason = closeReasonCode("cancelled", request.closeReasonCode());
        if (closeReason.getCode() != 0) return ApiResult.fail(closeReason.getCode(), closeReason.getMessage());
        DeviceOrderActionRequest trusted = new DeviceOrderActionRequest(
                request.terminalState(), request.refundChannel(), request.reason().trim(), actor, null, closeReason.getData());
        return deviceIdempotent("E4_ORDER_CANCEL", idempotencyKey, normalizeId(orderNo), trusted,
                () -> transitionOrder(orderNo, idempotencyKey, trusted, "cancelled", "E4_ORDER_CANCELLED"));
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOrderView> terminalOrder(String orderNo, String idempotencyKey, DeviceOrderActionRequest request) {
        requireOrderScope(deviceReadScope(), orderNo);
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_order", normalizeId(orderNo)) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        String terminal = normalizeOrderState(request.terminalState());
        if (!ORDER_TERMINAL_STATES.contains(terminal)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "ORDER_TERMINAL_STATE_INVALID");
        }
        String actor = operator(request.operator());
        ApiResult<String> closeReason = closeReasonCode(terminal, request.closeReasonCode());
        if (closeReason.getCode() != 0) return ApiResult.fail(closeReason.getCode(), closeReason.getMessage());
        DeviceOrderActionRequest trusted = new DeviceOrderActionRequest(
                request.terminalState(), request.refundChannel(), request.reason().trim(), actor, null, closeReason.getData());
        return deviceIdempotent("E4_ORDER_TERMINAL", idempotencyKey, normalizeId(orderNo), trusted,
                () -> transitionOrder(orderNo, idempotencyKey, trusted, terminal, "E4_ORDER_TERMINALIZED"));
    }

    /**
     * Optional for A2 tickets proposed before reasons existed; a supplied code must fit the target state.
     * A state with a single possible reason (expired, chargeback) records it without one being supplied.
     */
    private static ApiResult<String> closeReasonCode(String state, String supplied) {
        if (!StringUtils.hasText(supplied)) {
            return ApiResult.ok(OrderCloseReason.implied(state).map(Enum::name).orElse(null));
        }
        OrderCloseReason reason = OrderCloseReason.parse(supplied).orElse(null);
        if (reason == null || !OrderCloseReason.operatorMayChoose(state, reason)) {
            return ApiResult.fail(422, "E4_CLOSE_REASON_INVALID");
        }
        return ApiResult.ok(reason.name());
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOrderView> updateOrderState(String orderNo, String idempotencyKey, DeviceOrderStateRequest request) {
        requireOrderScope(deviceReadScope(), orderNo);
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (!A2ReplayContext.isReplaying()
                && lockMapper.countActiveByTarget("E", "device_order", normalizeId(orderNo)) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        String toState = normalizeOrderState(request.state());
        if (!ORDER_MAIN_STATES.contains(toState)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "ORDER_STATE_INVALID");
        }
        String actor = operator(request.operator());
        DeviceOrderStateRequest trusted = new DeviceOrderStateRequest(toState, request.reason().trim(), actor);
        return deviceIdempotent("E4_ORDER_STATE", idempotencyKey, normalizeId(orderNo), trusted,
                () -> updateOrderStateInternal(orderNo, idempotencyKey, trusted));
    }

    private ApiResult<DeviceOrderView> updateOrderStateInternal(
            String orderNo, String idempotencyKey, DeviceOrderStateRequest request) {
        String toState = normalizeOrderState(request.state());
        String normalizedOrderNo = normalizeId(orderNo);
        DeviceOrderView before = catalogRepository.findOrder(normalizedOrderNo).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "ORDER_NOT_FOUND");
        }
        String fromState = normalizeOrderState(before.state());
        if (toState.equals(fromState)) {
            return ApiResult.ok(before);
        }
        if (!canMoveOrderMainState(fromState, toState)) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        String evidenceError = orderProgressEvidenceError(normalizedOrderNo, fromState, toState);
        if (evidenceError != null) {
            return ApiResult.fail(409, evidenceError);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        DeviceOrderView updated = catalogRepository.updateOrderState(normalizedOrderNo, fromState, toState, now).orElse(null);
        if (updated == null) {
            return ApiResult.fail(409, "ORDER_STATE_CONFLICT");
        }
        catalogRepository.recordOrderHistory(normalizedOrderNo, fromState, toState, request.reason().trim(),
                request.operator(), idempotencyKey.trim(), now);
        auditRequired("E4_ORDER_STATE_CHANGED", "DEVICE_ORDER", normalizedOrderNo, request.operator(), detail(
                "orderNo", normalizedOrderNo,
                "fromState", fromState,
                "toState", toState,
                "amount", before.amount(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        publishOrderEvent("E4_ORDER_STATE_CHANGED", normalizedOrderNo, before, updated, request.operator());
        return ApiResult.ok(updated);
    }

    /**
     * E4 is a projection of real payment and E5 fulfilment facts, not an
     * independent state editor. Manual progress may only acknowledge facts
     * already written by D1/D4 or E5; it must never mint those facts itself.
     */
    private String orderProgressEvidenceError(String orderNo, String fromState, String toState) {
        if ("placed".equals(fromState) && "paid".equals(toState)) {
            return "ORDER_PAYMENT_CONFIRMATION_REQUIRED";
        }
        if ("paid".equals(fromState) && "provisioning".equals(toState)) {
            DeviceOrderFacts facts = catalogRepository.findOrderFacts(orderNo).orElse(null);
            boolean allocated = facts != null
                    && "PAID".equalsIgnoreCase(facts.paymentStatus())
                    && facts.deviceId() != null
                    && StringUtils.hasText(facts.deviceInstanceNo())
                    && StringUtils.hasText(facts.dcLocation());
            boolean settled = catalogRepository.listOrderFunding(orderNo).stream()
                    .anyMatch(this::isSettledOrderFunding);
            if (!allocated || !settled) {
                return "ORDER_PROVISIONING_EVIDENCE_REQUIRED";
            }
        }
        if ("provisioning".equals(fromState) && "activated".equals(toState)) {
            DeviceOrderFacts facts = catalogRepository.findOrderFacts(orderNo).orElse(null);
            boolean activatedByE5 = facts != null
                    && facts.deviceId() != null
                    && StringUtils.hasText(facts.deviceInstanceNo())
                    && StringUtils.hasText(facts.dcLocation())
                    && facts.activatedAt() != null;
            if (!activatedByE5) {
                return "ORDER_DEVICE_ACTIVATION_REQUIRED";
            }
        }
        return null;
    }

    private boolean isSettledOrderFunding(DeviceOrderFundingView funding) {
        if (funding == null || !StringUtils.hasText(funding.source())
                || !StringUtils.hasText(funding.status())) {
            return false;
        }
        String source = funding.source().trim().toUpperCase(Locale.ROOT);
        String status = funding.status().trim().toUpperCase(Locale.ROOT);
        boolean settledStatus = Set.of("PAID", "SUCCESS", "POSTED", "COMPLETED").contains(status);
        if (!settledStatus) {
            return false;
        }
        if ("D1_PAYMENT".equals(source)) {
            return true;
        }
        return ("D4_LEDGER".equals(source) || "D4_BILL".equals(source))
                && "OUT".equalsIgnoreCase(funding.direction());
    }

    public ApiResult<Map<String, Object>> e1GenerationGates() {
        GrowthRhythmSnapshot rhythm = GrowthRhythmSnapshot.from(configFacade, readTimeSeedPolicy);
        int platformMonth = rhythm.currentMonth() >= 1 ? Math.min(rhythm.currentMonth(), 12) : 0;
        List<DeviceGenerationGateView> gates = catalogRepository.listGenerationGates(false);
        Map<String, String> configValues = e1GateConfigValues(gates);
        List<DevicePhaseView> phases = e1PhaseDefs();
        // E1-BE-08: 读回复用写入实际使用的目录解析；H1 原阶段与写入阶段分开返回。
        String h1CurrentPhase = rhythm.currentPhase();
        String currentPhase = currentE1PhaseId(rhythm, platformMonth, phases);
        Map<String, Object> h1Rhythm = new LinkedHashMap<>(rhythm.summary());
        List<String> phaseOrder = phases.stream().map(DevicePhaseView::p).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "E1");
        response.put("skuReviewContractVersion", 1);
        response.put("taskClassPolicySupported", true);
        response.put("storeDisplayControlsSupported", true);
        response.put("storeSortOrderSupported", true);
        response.put("phaseOrder", phaseOrder);
        response.put("phases", phases.stream()
                .map(phase -> new DevicePhaseView(
                        phase.p(), phase.label(),
                        phase.meta() == null ? "" : phase.meta(),
                        phase.skus() == null ? "" : phase.skus(),
                        phase.sortOrder(), phase.status(), phase.createdAt(), phase.updatedAt()))
                .toList());
        response.put("platformMonth", platformMonth);
        response.put("phaseCurrent", currentPhase);
        response.put("h1Rhythm", h1Rhythm);
        response.put("h1PhaseSource", rhythm.summary());
        Map<String, Object> phaseComparison = new LinkedHashMap<>();
        phaseComparison.put("e1CurrentPhase", currentPhase);
        phaseComparison.put("h1CurrentPhase", h1CurrentPhase);
        // E1 目录项与 H1 原阶段分别返回：e1CurrentPhase 是实际写入/读取共用的目录项，
        // h1CurrentPhase 保留 H1 运营阶段原值；H1 缺目录项时 e1CurrentPhase 为月份回退结果。
        String e1PhaseToken = normalizeE1PhaseToken(currentPhase);
        String h1PhaseToken = normalizeE1PhaseToken(h1CurrentPhase);
        phaseComparison.put("same", java.util.Objects.equals(e1PhaseToken, h1PhaseToken));
        phaseComparison.put("gateSource", "E1_CONFIGURED_RELEASE_PHASE");
        phaseComparison.put("h1PhaseCatalog", GrowthRhythmSnapshot.phaseNames());
        boolean mapped = rhythm.reliable() && h1PhaseToken != null
                && phaseOrder.stream().map(OpsDeviceService::normalizeE1PhaseToken).anyMatch(h1PhaseToken::equals);
        phaseComparison.put("mappingStatus", mapped ? "EXACT_ID_PRESENT" : "UNMAPPED");
        phaseComparison.put("mappedH1Phase", mapped ? h1CurrentPhase : null);
        // E1-BE-07: 写入校验实际使用的阶段与权威口径,PC 可直接对目录显示。
        phaseComparison.put("writePhaseSource", mapped ? "H1_GROWTH_RHYTHM" : "MONTH_PROPORTIONAL_FALLBACK");
        phaseComparison.put("phaseGateAuthority", "phaseCurrent");
        phaseComparison.put("archiveGuardAuthority", "phaseCurrent");
        phaseComparison.put("phaseReachedAuthority", "phaseCurrent");
        response.put("phaseComparison", phaseComparison);
        response.put("releases", e1GenerationReleases(gates));
        response.put("configValues", configValues);
        response.put("allowedFields", List.of("releaseMonth", "phase", "eligibility", "phaseOffset", "forceUnlock"));
        response.put("sources", List.of(
                "nx_admin_phase_config",
                "nx_admin_device_generation_gate",
                "nx_config_item:" + CURRENT_MONTH_KEY,
                "H1 growth rhythm facade",
                "E5 eligibility"));
        return ApiResult.ok(response);
    }

    public ApiResult<Map<String, Object>> e1BundleDiscount() {
        BundleDiscountPolicy policy = BundleDiscountPolicy.require(configFacade::activeValue);
        long version = bundleDiscountVersion(configFacade.activeValue(BundleDiscountPolicy.VERSION_KEY));
        return ApiResult.ok(detail(
                "domain", "E1",
                "version", version,
                "twoItemsPct", policy.twoItems().movePointRight(2),
                "threeItemsPct", policy.threeItems().movePointRight(2),
                "fourPlusItemsPct", policy.fourPlusItems().movePointRight(2),
                "source", "nx_config_item"));
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateE1BundleDiscount(
            String idempotencyKey, DeviceBundleDiscountUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        BundleDiscountPolicy proposed;
        try {
            proposed = validateBundleDiscount(request);
        } catch (BizException invalid) {
            return ApiResult.fail(invalid.getCode(), invalid.getMessage());
        }
        String trustedOperator = operator(request.operator());
        DeviceBundleDiscountUpdateRequest trusted = new DeviceBundleDiscountUpdateRequest(
                proposed.twoItems().movePointRight(2),
                proposed.threeItems().movePointRight(2),
                proposed.fourPlusItems().movePointRight(2),
                request.expectedVersion(), request.reason().trim(), trustedOperator);
        return e1Idempotent("E1_BUNDLE_DISCOUNT_UPDATE", idempotencyKey, "store-bundle-discount", trusted, () -> {
            Map<String, java.util.Optional<String>> locked = new LinkedHashMap<>();
            for (String key : BundleDiscountPolicy.RATE_KEYS) {
                locked.put(key, configFacade.activeValueForUpdate(key));
            }
            java.util.Optional<String> lockedVersion = configFacade.activeValueForUpdate(BundleDiscountPolicy.VERSION_KEY);
            BundleDiscountPolicy before = BundleDiscountPolicy.require(locked::get);
            long currentVersion = bundleDiscountVersion(lockedVersion);
            if (currentVersion != trusted.expectedVersion()) {
                return ApiResult.fail(409, "BUNDLE_DISCOUNT_VERSION_CONFLICT");
            }
            if (before.equals(proposed)) {
                return ApiResult.fail(409, "BUNDLE_DISCOUNT_VALUE_UNCHANGED");
            }
            configFacade.upsertAdminValue(BundleDiscountPolicy.TWO_ITEMS_KEY,
                    proposed.twoItems().toPlainString(), "NUMBER", "store", "E1 App bundle discount policy");
            configFacade.upsertAdminValue(BundleDiscountPolicy.THREE_ITEMS_KEY,
                    proposed.threeItems().toPlainString(), "NUMBER", "store", "E1 App bundle discount policy");
            configFacade.upsertAdminValue(BundleDiscountPolicy.FOUR_PLUS_ITEMS_KEY,
                    proposed.fourPlusItems().toPlainString(), "NUMBER", "store", "E1 App bundle discount policy");
            long nextVersion = currentVersion + 1;
            configFacade.upsertAdminValue(BundleDiscountPolicy.VERSION_KEY,
                    String.valueOf(nextVersion), "NUMBER", "store", "E1 bundle discount policy CAS version");
            auditRequired("E1_BUNDLE_DISCOUNT_CHANGED", "STORE_BUNDLE_DISCOUNT", "store-bundle-discount",
                    trustedOperator, detail(
                            "before", before,
                            "after", proposed,
                            "versionBefore", currentVersion,
                            "versionAfter", nextVersion,
                            "reason", trusted.reason(),
                            "idempotencyKey", idempotencyKey.trim()));
            return e1BundleDiscount();
        });
    }

    public static ApiResult<Void> validateBundleDiscountProposal(Map<String, Object> params) {
        try {
            validateBundleDiscount(bundleDiscountRequest(params, null, null));
            return ApiResult.ok();
        } catch (BizException invalid) {
            return ApiResult.fail(invalid.getCode(), invalid.getMessage());
        }
    }

    private static BundleDiscountPolicy validateBundleDiscount(DeviceBundleDiscountUpdateRequest request) {
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 1
                || request.twoItemsPct() == null || request.threeItemsPct() == null
                || request.fourPlusItemsPct() == null) {
            throw new BizException(422, "BUNDLE_DISCOUNT_REQUEST_INVALID");
        }
        if (request.twoItemsPct().compareTo(new BigDecimal("0.01")) < 0
                || request.fourPlusItemsPct().compareTo(BigDecimal.valueOf(30)) > 0) {
            throw new BizException(422, "BUNDLE_DISCOUNT_POLICY_INVALID");
        }
        try {
            return new BundleDiscountPolicy(
                    request.twoItemsPct().movePointLeft(2),
                    request.threeItemsPct().movePointLeft(2),
                    request.fourPlusItemsPct().movePointLeft(2));
        } catch (IllegalArgumentException invalid) {
            throw new BizException(422, "BUNDLE_DISCOUNT_POLICY_INVALID");
        }
    }

    private static DeviceBundleDiscountUpdateRequest bundleDiscountRequest(
            Map<String, Object> params, String reason, String operator) {
        return new DeviceBundleDiscountUpdateRequest(
                decimal(params, "twoItemsPct"), decimal(params, "threeItemsPct"),
                decimal(params, "fourPlusItemsPct"), longVal(params, "expectedVersion"), reason, operator);
    }

    private long bundleDiscountVersion(java.util.Optional<String> raw) {
        try {
            long version = Long.parseLong(raw.filter(StringUtils::hasText).orElseThrow().trim());
            if (version < 1) throw new NumberFormatException("non-positive version");
            return version;
        } catch (RuntimeException ex) {
            throw new BizException(503, "BUNDLE_DISCOUNT_POLICY_UNAVAILABLE");
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> createE1Phase(String idempotencyKey, DevicePhaseUpsertRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_REQUEST_REQUIRED");
        }
        guard = requireE1ReleaseApproval("device_phase", request.label(), () -> normalizePhaseLabel(request.label()));
        if (guard != null) return guard;
        return e1Idempotent("E1_PHASE_CREATE", idempotencyKey, "", request, () -> {
        String label = normalizePhaseLabel(request.label());
        if (catalogRepository.findPhaseByLabel(E1_PHASE_SCOPE, label).isPresent()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_NAME_EXISTS");
        }
        DevicePhaseView created = catalogRepository.savePhase(
                E1_PHASE_SCOPE,
                "",
                label,
                normalizeText(request.meta()),
                normalizeText(request.skus()),
                request.sortOrder() == null ? nextPhaseSortOrder() : normalizePhaseSortOrder(request.sortOrder()),
                normalizePhaseStatus(request.status()),
                LocalDateTime.now(clock));
        auditRequired("E1_PHASE_CREATED", "DEVICE_PHASE", created.p(), request.operator(), detail(
                "id", created.p(),
                "label", created.label(),
                "meta", created.meta(),
                "skus", created.skus(),
                "sortOrder", created.sortOrder(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    public ApiResult<Map<String, Object>> e2TaskPricing() {
        return e2TaskPricing(false);
    }

    public ApiResult<Map<String, Object>> e2TaskPricingForAdmin() {
        return e2TaskPricing(true);
    }

    private ApiResult<Map<String, Object>> e2TaskPricing(boolean includeRevisions) {
        String queueConfig = configFacade.activeValue(E2_QUEUE_SATURATION_KEY).orElse(null);
        BigDecimal queueSaturation = e2QueueSaturation(queueConfig);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String taskClass : E2_TASK_CLASS_ORDER) {
            DeviceTaskView task = findE2TaskByClass(taskClass);
            if (task == null) {
                return ApiResult.fail(503, "E2_TASK_PRICING_CLASS_MISSING", Map.of("taskClass", taskClass));
            }
            BigDecimal averageReward = task.minReward().add(task.maxReward())
                    .divide(BigDecimal.valueOf(2), 8, RoundingMode.HALF_UP);
            BigDecimal avgSec = e2AverageSeconds(taskClass);
            BigDecimal dailyPotential = BigDecimal.valueOf(86400)
                    .divide(avgSec, 8, RoundingMode.HALF_UP)
                    .multiply(queueSaturation)
                    .multiply(averageReward)
                    .setScale(4, RoundingMode.HALF_UP);
            Map<String, Object> row = detail(
                    "taskId", task.taskId(),
                    "taskClass", task.taskClass(),
                    "taskName", task.name(),
                    "models", csv(task.model()),
                    "minReward", task.minReward(),
                    "maxReward", task.maxReward(),
                    "minVRAM", parseVram(task.minVram()),
                    "enabled", e2TaskEnabled(task),
                    "activeAssignments", 0,
                    "avgSec", avgSec,
                    "dailyPotential", dailyPotential,
                    "effectiveAt", task.updatedAt());
            if (includeRevisions) {
                row.put("pricingRevision", e2TaskPricingRevision(task));
            }
            rows.add(row);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("taskClasses", rows);
        response.put("queueSaturation", queueSaturation);
        if (includeRevisions) {
            response.put("queueSaturationRevision", e2QueueSaturationRevision(queueConfig));
        }
        response.put("teaser", e2Teaser(rows));
        response.put("effectiveAt", rows.stream()
                .map(row -> row.get("effectiveAt"))
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(LocalDateTime.now(clock)));
        response.put("sources", List.of("nx_admin_device_task", "nx_admin_device_sku", "nx_config_item:" + E2_QUEUE_SATURATION_KEY));
        return ApiResult.ok(response);
    }

    /**
     * Runtime router projection. The dispatcher and App call this boundary so
     * operator E2 reward/VRAM/enabled changes affect the next route decision.
     */
    public ApiResult<Map<String, Object>> routeE2Task(Integer deviceVramGb) {
        if (deviceVramGb == null || deviceVramGb < 0) {
            return ApiResult.fail(400, "DEVICE_VRAM_INVALID");
        }
        ApiResult<Map<String, Object>> pricing = e2TaskPricing();
        Object rawRows = pricing.getData() == null ? null : pricing.getData().get("taskClasses");
        if (!(rawRows instanceof List<?> rows)) {
            return ApiResult.fail(503, "E2_TASK_ROUTER_CONFIG_UNAVAILABLE");
        }
        List<Map<String, Object>> eligible = rows.stream()
                .filter(Map.class::isInstance)
                .map(row -> (Map<String, Object>) row)
                .filter(row -> Boolean.TRUE.equals(row.get("enabled")))
                .filter(row -> row.get("minVRAM") instanceof Number number && number.intValue() <= deviceVramGb)
                .sorted((left, right) -> {
                    BigDecimal leftPotential = new BigDecimal(String.valueOf(left.getOrDefault("dailyPotential", "0")));
                    BigDecimal rightPotential = new BigDecimal(String.valueOf(right.getOrDefault("dailyPotential", "0")));
                    int byPotential = rightPotential.compareTo(leftPotential);
                    return byPotential != 0 ? byPotential
                            : String.valueOf(left.get("taskClass")).compareTo(String.valueOf(right.get("taskClass")));
                })
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("routable", !eligible.isEmpty());
        response.put("deviceVramGb", deviceVramGb);
        response.put("selectedTask", eligible.isEmpty() ? null : eligible.get(0));
        response.put("eligibleTaskClasses", eligible.stream().map(row -> row.get("taskClass")).toList());
        response.put("queueSaturation", pricing.getData().get("queueSaturation"));
        response.put("effectiveAt", pricing.getData().get("effectiveAt"));
        response.put("sources", List.of("nx_admin_device_task", "nx_config_item:" + E2_QUEUE_SATURATION_KEY));
        return ApiResult.ok(response);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> updateE2TaskPricing(
            String idempotencyKey, E2TaskPricingUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        E2TaskPricingUpdateRequest trusted = trustedE2TaskPricingRequest(request);
        return deviceIdempotent("E2_TASK_PRICING_UPDATE", idempotencyKey, trusted.taskClass(), trusted, () -> {
            var prepared = prepareE2TaskPricing(trusted, null, null);
            if (prepared.getCode() != 0) {
                return ApiResult.fail(prepared.getCode(), prepared.getMessage());
            }
            E2TaskPricingChange change = prepared.getData();
            if (change.requiresApproval()) {
                return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
            }
            if (change.resumesDispatch() && e2TaskPricingCoverageBelowRedline()) {
                return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            return applyE2TaskPricing(change, trusted, idempotencyKey);
        });
    }

    public record E2TaskPricingReview(AuditLockTarget target, String before, String after, String materialRevision) {}

    private record E2TaskPricingChange(
            AuditLockTarget target, String taskClass, Map<String, Object> before, Map<String, Object> after,
            DeviceTaskUpsertRequest taskWrite, boolean requiresApproval, boolean resumesDispatch,
            boolean queueWasUnconfigured, String materialRevision) {}

    public ApiResult<E2TaskPricingReview> previewTaskPricingApproval(E2TaskPricingUpdateRequest request) {
        var prepared = prepareE2TaskPricingApproval(request, null, null);
        if (prepared.getCode() != 0) {
            return ApiResult.fail(prepared.getCode(), prepared.getMessage());
        }
        E2TaskPricingChange change = prepared.getData();
        String before = change.before().toString();
        String after = change.after().toString();
        if (before.length() > 128 || after.length() > 128) {
            return ApiResult.fail(422, "E2_TASK_PRICING_PROPOSAL_INVALID");
        }
        return ApiResult.ok(new E2TaskPricingReview(change.target(), before, after, change.materialRevision()));
    }

    public ApiResult<Map<String, Object>> executeApprovedTaskPricing(
            String idempotencyKey, E2TaskPricingUpdateRequest request, AuditLockTarget expectedTarget,
            String expectedMaterialRevision) {
        if (!holdsE2ApprovalLock(expectedTarget)) {
            return ApiResult.fail(403, "E2_TASK_PRICING_APPROVAL_FORBIDDEN");
        }
        var prepared = prepareE2TaskPricingApproval(request, expectedTarget, expectedMaterialRevision);
        if (prepared.getCode() != 0) {
            return ApiResult.fail(prepared.getCode(), prepared.getMessage());
        }
        return applyE2TaskPricing(prepared.getData(), trustedE2TaskPricingRequest(request), idempotencyKey);
    }

    private boolean holdsE2ApprovalLock(AuditLockTarget expectedTarget) {
        String operationId = A2ReplayContext.operationId();
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(operationId) || expectedTarget == null) return false;
        var locks = lockMapper.selectActiveByTicketId(operationId);
        return locks.size() == 1 && expectedTarget.equals(new AuditLockTarget(
                locks.get(0).getTargetDomain(), locks.get(0).getTargetType(), locks.get(0).getTargetId()));
    }

    private ApiResult<E2TaskPricingChange> prepareE2TaskPricingApproval(
            E2TaskPricingUpdateRequest request, AuditLockTarget expectedTarget, String expectedMaterialRevision) {
        if (request == null || !StringUtils.hasText(request.expectedRevision())) {
            return ApiResult.fail(422, "E2_TASK_PRICING_REVISION_REQUIRED");
        }
        var prepared = prepareE2TaskPricing(trustedE2TaskPricingRequest(request), expectedTarget, expectedMaterialRevision);
        if (prepared.getCode() != 0) {
            return prepared;
        }
        if (!prepared.getData().requiresApproval()) {
            return ApiResult.fail(422, "E2_TASK_PRICING_APPROVAL_NOT_REQUIRED");
        }
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        boolean unavailable = e2CoverageUnavailable(coverage);
        if (unavailable || coverage.redlineBreached()) {
            var failure = OpsErrorCode.COVERAGE_BELOW_REDLINE;
            if (!unavailable && expectedTarget != null) {
                throw new E2TaskPricingApproval.ConfirmedPricingRecheck(failure.httpStatus(), failure.name());
            }
            return ApiResult.fail(failure.httpStatus(), failure.name());
        }
        return prepared;
    }

    private E2TaskPricingUpdateRequest trustedE2TaskPricingRequest(E2TaskPricingUpdateRequest request) {
        return new E2TaskPricingUpdateRequest(
                normalizeUpper(request.taskClass()), request.minReward(), request.maxReward(), request.minVram(),
                request.enabled(), request.queueSaturation(), normalizeText(request.reason()), operator(request.operator()),
                request.expectedRevision());
    }

    private ApiResult<E2TaskPricingChange> prepareE2TaskPricing(
            E2TaskPricingUpdateRequest request, AuditLockTarget expectedTarget, String expectedMaterialRevision) {
        if (request.queueSaturation() != null) {
            if (StringUtils.hasText(request.taskClass()) || request.minReward() != null || request.maxReward() != null
                    || request.minVram() != null || request.enabled() != null) {
                return ApiResult.fail(400, "E2_SINGLE_ACTION_REQUIRED");
            }
            BigDecimal next = request.queueSaturation().stripTrailingZeros();
            if (next.signum() < 0 || next.compareTo(BigDecimal.ONE) > 0) {
                return ApiResult.fail(400, "QUEUE_SATURATION_INVALID");
            }
            String queueConfig = configFacade.activeValueForUpdate(E2_QUEUE_SATURATION_KEY).orElse(null);
            if (e2TaskPricingStale(request, expectedTarget, E2_QUEUE_PRICING_TARGET, e2QueueSaturationRevision(queueConfig))) {
                return ApiResult.fail(409, "E2_TASK_PRICING_STALE");
            }
            BigDecimal before = e2QueueSaturation(queueConfig);
            int direction = next.compareTo(before);
            if (direction == 0) {
                return ApiResult.fail(409, "E2_VALUE_UNCHANGED");
            }
            return ApiResult.ok(new E2TaskPricingChange(E2_QUEUE_PRICING_TARGET, "GLOBAL",
                    Map.of("QUEUE_SATURATION", before.stripTrailingZeros()), Map.of("QUEUE_SATURATION", next), null,
                    direction > 0, false, queueConfig == null, null));
        }

        if (!TASK_CLASSES.contains(request.taskClass())) {
            return ApiResult.fail(400, "TASK_CLASS_INVALID");
        }
        int pricingFields = (request.minReward() == null ? 0 : 1)
                + (request.maxReward() == null ? 0 : 1) + (request.minVram() == null ? 0 : 1);
        if ((request.enabled() == null && pricingFields == 0) || (request.enabled() != null && pricingFields > 0)) {
            return ApiResult.fail(400, "E2_SINGLE_ACTION_REQUIRED");
        }
        DeviceTaskView candidate = findE2TaskByClass(request.taskClass());
        if (candidate == null) {
            if (expectedTarget != null) {
                return ApiResult.fail(409, "E2_TASK_PRICING_STALE");
            }
            boolean simulatedClass = catalogRepository.pageTasks(new DeviceTaskQueryRequest(null, null, request.taskClass(), 1L, 500L))
                    .getRecords().stream().anyMatch(task -> task.simulation() != null);
            return ApiResult.fail(simulatedClass ? 422 : 404,
                    simulatedClass ? "SIMULATED_TASK_FIXED_REWARD_REQUIRES_EDIT" : "TASK_CLASS_NOT_FOUND");
        }
        DeviceTaskView before = catalogRepository.findTaskForUpdate(candidate.taskId()).orElse(null);
        if (before == null || !request.taskClass().equals(before.taskClass())) {
            return ApiResult.fail(409, expectedTarget == null ? "TASK_CLASS_CHANGED" : "E2_TASK_PRICING_STALE");
        }
        if (before.simulation() != null) {
            return expectedTarget == null ? ApiResult.fail(422, "SIMULATED_TASK_FIXED_REWARD_REQUIRES_EDIT")
                    : ApiResult.fail(409, "E2_TASK_PRICING_STALE");
        }
        AuditLockTarget target = new AuditLockTarget("E", E2_PRICING_LOCK_TYPE, before.taskId());
        String materialRevision = e2TaskPricingMaterialRevision(before);
        if (e2TaskPricingStale(request, expectedTarget, target, e2TaskPricingRevision(before))) {
            if (target.equals(expectedTarget) && request.expectedRevision().matches("[0-9a-f]{64}")
                    && expectedMaterialRevision != null && expectedMaterialRevision.matches("[0-9a-f]{64}")
                    && materialRevision != null && !materialRevision.equals(expectedMaterialRevision)) {
                throw new E2TaskPricingApproval.ConfirmedPricingRecheck(409, "E2_TASK_PRICING_STALE");
            }
            return ApiResult.fail(409, "E2_TASK_PRICING_STALE");
        }
        if (lockMapper.countActiveByTarget("E", "device_task", before.taskId()) > 0) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }

        int beforeVram = parseVram(before.minVram());
        boolean beforeEnabled = e2TaskEnabled(before);
        BigDecimal nextMin = request.minReward() == null ? before.minReward() : request.minReward();
        BigDecimal nextMax = request.maxReward() == null ? before.maxReward() : request.maxReward();
        int nextVram = request.minVram() == null ? beforeVram : request.minVram();
        boolean nextEnabled = request.enabled() == null ? beforeEnabled : request.enabled();
        if (nextMin == null || nextMax == null || nextMin.signum() < 0 || nextMax.signum() < 0 || nextMin.compareTo(nextMax) > 0) {
            return ApiResult.fail(400, "TASK_REWARD_RANGE_INVALID");
        }
        if (!taskRewardPrecisionValid(nextMin) || !taskRewardPrecisionValid(nextMax)) {
            return ApiResult.fail(422, "TASK_REWARD_PRECISION_INVALID");
        }
        if (nextVram < 0 || nextVram > 9999) {
            return ApiResult.fail(400, "TASK_MIN_VRAM_INVALID");
        }
        Map<String, Object> beforeValues = e2TaskPricingValues(before);
        Map<String, Object> afterValues = detail("minReward", nextMin.stripTrailingZeros(), "maxReward",
                nextMax.stripTrailingZeros(), "minVRAM", nextVram, "enabled", nextEnabled);
        beforeValues.entrySet().removeIf(entry -> e2PricingValueEquals(entry.getValue(), afterValues.get(entry.getKey())));
        afterValues.keySet().retainAll(beforeValues.keySet());
        if (afterValues.isEmpty()) {
            return ApiResult.fail(409, "E2_VALUE_UNCHANGED");
        }
        boolean resumesDispatch = !beforeEnabled && nextEnabled;
        boolean requiresApproval = !resumesDispatch && e2TaskPricingAmplifiesFinancialOutflow(
                before.minReward(), before.maxReward(), beforeVram, beforeEnabled, nextMin, nextMax, nextVram, nextEnabled);
        String nextStatus = request.enabled() == null ? before.status() : (nextEnabled ? "active" : "paused");
        String nextKillInit = request.enabled() == null ? before.killInit() : (nextEnabled ? "派发中" : "已 kill");
        DeviceTaskUpsertRequest write = new DeviceTaskUpsertRequest(
                before.name(), before.price(), before.unit(), before.requirement(), before.saturation(), nextStatus,
                before.taskClass(), before.model(), nextMin, nextMax, request.minVram() == null ? before.minVram() : nextVram + "GB",
                nextKillInit, request.reason(), request.operator(),null,null,null,null,null,null,null,null,null);
        return ApiResult.ok(new E2TaskPricingChange(target, request.taskClass(), beforeValues, afterValues,
                write, requiresApproval, resumesDispatch, false, materialRevision));
    }

    private ApiResult<Map<String, Object>> applyE2TaskPricing(
            E2TaskPricingChange change, E2TaskPricingUpdateRequest request, String idempotencyKey) {
        LocalDateTime effectiveAt = LocalDateTime.now(clock);
        if (change.taskWrite() == null) {
            BigDecimal next = request.queueSaturation();
            String value = next.stripTrailingZeros().toString();
            String remark = "E2 locked teaser global saturation";
            if (change.queueWasUnconfigured()) {
                // A missing active row cannot be fenced by SELECT FOR UPDATE at READ_COMMITTED.
                if (!configFacade.upsertAdminValueIfUnconfigured(E2_QUEUE_SATURATION_KEY, value, "DECIMAL", "E2", remark)) {
                    throw new BizException(409, "E2_TASK_PRICING_STALE");
                }
            } else {
                configFacade.upsertAdminValue(E2_QUEUE_SATURATION_KEY, value, "DECIMAL", "E2", remark);
            }
            BigDecimal saved = configFacade.activeValueForUpdate(E2_QUEUE_SATURATION_KEY).map(this::parseDecimalOrNull).orElse(null);
            if (!e2PricingValueEquals(next, saved)) {
                throw new BizException(409, "E2_TASK_PRICING_WRITE_CONFLICT");
            }
        } else {
            DeviceTaskView saved = catalogRepository.updateTask(change.target().id(), change.taskWrite(), effectiveAt)
                    .orElseThrow(() -> new BizException(409, "E2_TASK_PRICING_WRITE_CONFLICT"));
            Map<String, Object> savedValues = e2TaskPricingValues(saved);
            if (change.after().entrySet().stream().anyMatch(entry -> !e2PricingValueEquals(entry.getValue(), savedValues.get(entry.getKey())))) {
                throw new BizException(409, "E2_TASK_PRICING_WRITE_CONFLICT");
            }
        }
        recordE2TaskPricingChange(change, effectiveAt, request, idempotencyKey);
        return ApiResult.ok(detail("effectiveAt", effectiveAt, "taskPricing", e2TaskPricingForAdmin().getData()));
    }

    private Map<String, Object> e2TaskPricingValues(DeviceTaskView task) {
        return detail("minReward", task.minReward(), "maxReward", task.maxReward(),
                "minVRAM", parseVram(task.minVram()), "enabled", e2TaskEnabled(task));
    }

    static boolean e2TaskEnabled(DeviceTaskView task) {
        return "active".equals(task.status()) && !"已 kill".equals(task.killInit());
    }

    private boolean e2PricingValueEquals(Object left, Object right) {
        return left instanceof BigDecimal a && right instanceof BigDecimal b ? a.compareTo(b) == 0 : Objects.equals(left, right);
    }

    private BigDecimal e2QueueSaturation(String raw) {
        BigDecimal value = parseDecimalOrNull(raw);
        return value != null && value.signum() >= 0 && value.compareTo(BigDecimal.ONE) <= 0 ? value : new BigDecimal("0.35");
    }

    private boolean e2TaskPricingStale(E2TaskPricingUpdateRequest request, AuditLockTarget expectedTarget,
            AuditLockTarget currentTarget, String currentRevision) {
        return (expectedTarget != null && !expectedTarget.equals(currentTarget))
                || (request.expectedRevision() != null && !request.expectedRevision().equals(currentRevision));
    }

    private String e2TaskPricingRevision(DeviceTaskView task) {
        return e1RequestHash("E2_TASK_PRICING_REVISION", task.taskId(), detail(
                "taskClass", task.taskClass(), "minReward", task.minReward(), "maxReward", task.maxReward(),
                "minVram", task.minVram(), "status", task.status(), "killInit", task.killInit(), "updatedAt", task.updatedAt()));
    }

    private String e2TaskPricingMaterialRevision(DeviceTaskView task) {
        BigDecimal min = task.minReward();
        BigDecimal max = task.maxReward();
        int vram = parseVram(task.minVram());
        if (min == null || max == null || min.signum() < 0 || min.compareTo(max) > 0 || vram < 0
                || !taskRewardPrecisionValid(min) || !taskRewardPrecisionValid(max)) {
            return null;
        }
        return e1RequestHash("E2_TASK_PRICING_MATERIAL_REVISION", task.taskId(), detail(
                "minReward", min.stripTrailingZeros(), "maxReward", max.stripTrailingZeros(),
                "minVRAM", vram, "enabled", e2TaskEnabled(task)));
    }

    private String e2QueueSaturationRevision(String raw) {
        return e1RequestHash("E2_TASK_PRICING_REVISION", E2_QUEUE_PRICING_TARGET.id(), detail("configuredValue", raw));
    }

    private boolean e2TaskPricingCoverageBelowRedline() {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        return e2CoverageUnavailable(coverage) || coverage.redlineBreached();
    }

    private boolean e2CoverageUnavailable(TreasuryCoverageSnapshot coverage) {
        return coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                || coverage.redlinePct() == null;
    }

    public ApiResult<Map<String, Object>> e2PhoneTiers() {
        return e2PhoneTiers(true);
    }

    public ApiResult<Map<String, Object>> e2PhoneTiers(boolean includeBindingDetails) {
        List<DevicePhoneTierRewardView> phoneTiers = catalogRepository.listPhoneTierRewards();
        List<OnboardingYieldComparisonView> yieldComparisons = catalogRepository.listOnboardingYieldComparisons();
        List<Map<String, Object>> rows = phoneTiers.stream()
                .map(tier -> detail("tier", tier.tier(), "name", tier.name(),
                        "baseRateUsdt", tier.dailyUsdt(), "baseRateNex", tier.dailyNex(),
                        "revision", tier.revision(), "effectiveAt", tier.updatedAt()))
                .toList();
        List<Map<String, Object>> comparisons = yieldComparisons.stream()
                .filter(row -> includeBindingDetails || row.dailyUsdt() != null)
                .map(row -> {
                    var fields = detail("configKey", row.configKey(), "label", row.label(),
                            "dailyUsdt", row.dailyUsdt(), "dailyNex", row.dailyNex(),
                            "sortOrder", row.sortOrder(), "revision", row.revision(), "updatedAt", row.updatedAt());
                    if (includeBindingDetails) {
                        fields.put("productNo", row.productNo());
                        fields.put("boundProductName", row.boundProductName());
                        fields.put("bindingRevision", row.bindingRevision());
                    }
                    return fields;
                }).toList();
        long configRevision = yieldComparisons.stream()
                .map(OnboardingYieldComparisonView::revision)
                .filter(java.util.Objects::nonNull)
                .mapToLong(Long::longValue).max().orElse(0L);
        configRevision = Math.max(configRevision, phoneTiers.stream()
                .map(DevicePhoneTierRewardView::revision).filter(java.util.Objects::nonNull)
                .mapToLong(Long::longValue).max().orElse(0L));
        return ApiResult.ok(detail("tiers", rows, "comparisons", comparisons, "configRevision", configRevision,
                "sources", List.of("nx_onboarding_phone_tier_config", "nx_product")));
    }

    public ApiResult<Map<String, Object>> updateE2PhoneTier(
            String idempotencyKey, E2PhoneTierConfigUpdateRequest request) {
        if (request == null || request.tier() == null) {
            return ApiResult.fail(400, "PHONE_TIER_INVALID");
        }
        ApiResult<DevicePhoneTierRewardView> result = updatePhoneTierReward(request.tier(), idempotencyKey,
                new DevicePhoneTierRewardUpdateRequest(request.baseRateUsdt(), request.baseRateNex(),
                        request.expectedRevision(), request.reason(), request.operator()));
        if (result.getCode() != 0) {
            return ApiResult.fail(result.getCode(), result.getMessage());
        }
        return ApiResult.ok(detail("effectiveAt", result.getData().updatedAt(), "phoneTiers", e2PhoneTiers().getData()));
    }

    public ApiResult<Map<String, Object>> updateE2YieldComparison(
            String idempotencyKey, E2YieldComparisonUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) return guard;
        // Comparison values now come from E1 products and the phone T3 configuration.
        // Keep the legacy route explicit for older clients rather than accepting no-op writes.
        return ApiResult.fail(409, "ONBOARDING_COMPARISON_DERIVED_FROM_SOURCE");
    }

    public record YieldSkuReview(String key, long revision, String previousSku, DeviceSkuView product,
                                 String beforeValue, String afterValue) {}

    public YieldSkuReview reviewOnboardingYieldSku(Map<String, Object> params) {
        String key = str(params,"configKey");
        Long revision = longVal(params,"expectedRevision");
        String sku = str(params,"productNo");
        if (key == null || !Set.of("s1","pro","rack").contains(key) || revision == null || revision < 1
                || sku == null || !sku.matches("[A-Za-z0-9._-]{2,64}"))
            throw new BizException(422,"ONBOARDING_COMPARISON_SKU_INVALID");
        var existing = catalogRepository.findOnboardingYieldComparison(key)
                .orElseThrow(() -> new BizException(404,"ONBOARDING_COMPARISON_NOT_FOUND"));
        if (!Objects.equals(revision, existing.bindingRevision()))
            throw new BizException(409,"ONBOARDING_COMPARISON_VERSION_CONFLICT");
        if (sku.equals(existing.productNo()))
            throw new BizException(422,"ONBOARDING_COMPARISON_SKU_UNCHANGED");
        DeviceSkuView product = catalogRepository.findSku(sku)
                .orElseThrow(() -> new BizException(422,"ONBOARDING_COMPARISON_SKU_UNAVAILABLE"));
        if (!catalogRepository.onboardingYieldSkuAvailable(sku))
            throw new BizException(422,"ONBOARDING_COMPARISON_SKU_UNAVAILABLE");
        String previousSku = existing.productNo() == null || existing.productNo().isBlank()
                ? null : existing.productNo().trim();
        DeviceSkuView previousProduct = previousSku == null ? null
                : catalogRepository.findSku(previousSku).orElse(null);
        boolean previousAvailable = previousProduct != null
                && catalogRepository.onboardingYieldSkuAvailable(previousSku);
        String beforeValue = previousSku == null ? "未绑定"
                : previousProduct == null ? "原绑定记录缺失 · " + previousSku
                : onboardingYieldSnapshot(previousProduct) + (previousAvailable ? "" : " · 已不可用");
        return new YieldSkuReview(key,revision,previousSku,product,
                beforeValue,onboardingYieldSnapshot(product));
    }

    private String onboardingYieldSnapshot(DeviceSkuView product) {
        String name = product.name() == null || product.name().isBlank() ? "未提供" : product.name().trim();
        String sku = product.skuId() == null || product.skuId().isBlank() ? "未提供" : product.skuId().trim();
        String usdt = product.dailyEarn() == null ? "未提供"
                : product.dailyEarn().stripTrailingZeros().toPlainString();
        String nex = product.dailyEarnNex() == null ? "未提供"
                : product.dailyEarnNex().stripTrailingZeros().toPlainString();
        return name + " · " + sku + " · " + usdt + " USDT/天 · " + nex + " UVT/天";
    }

    private ApiResult<Map<String, Object>> bindOnboardingYieldSku(Map<String, Object> params,
            String idem, String reason, String operator) {
        if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409,"A2_CONFIRMATION_REQUIRED");
        return e1Idempotent("E6_ONBOARDING_YIELD_SKU",idem,str(params,"configKey"),params,() -> {
            var review = reviewOnboardingYieldSku(params);
            if (!catalogRepository.bindOnboardingYieldSku(review.key(),review.product().skuId(),review.revision(),LocalDateTime.now(clock)))
                return ApiResult.fail(409,"ONBOARDING_COMPARISON_VERSION_CONFLICT");
            auditRequired("E6_ONBOARDING_YIELD_SKU_CHANGED","ONBOARDING_YIELD_COMPARISON",review.key(),operator,
                    detail("before",review.previousSku(),"after",review.product().skuId(),
                            "beforeSnapshot",review.beforeValue(),"afterSnapshot",review.afterValue(),
                            "reason",reason,"idempotencyKey",idem));
            return ApiResult.ok(detail("configKey",review.key(),"productNo",review.product().skuId(),"bindingRevision",review.revision()+1));
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> patchE1Phase(String phaseId, String idempotencyKey, DevicePhaseUpsertRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_REQUEST_REQUIRED");
        }
        guard = requireE1ReleaseApproval("device_phase", phaseId, () -> matchConfiguredE1PhaseId(phaseId, true));
        if (guard != null) return guard;
        return e1Idempotent("E1_PHASE_PATCH", idempotencyKey, phaseId, request, () -> {
        String currentPhaseId = matchConfiguredE1PhaseId(phaseId, true);
        DevicePhaseView before = catalogRepository.findPhase(E1_PHASE_SCOPE, currentPhaseId).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "E1_PHASE_NOT_FOUND");
        }
        String nextLabel = StringUtils.hasText(request.label()) ? normalizePhaseLabel(request.label()) : before.label();
        if (catalogRepository.findPhaseByLabel(E1_PHASE_SCOPE, nextLabel)
                .filter(phase -> !currentPhaseId.equals(phase.p()))
                .isPresent()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_NAME_EXISTS");
        }
        String nextStatus = request.status() == null ? before.status() : normalizePhaseStatus(request.status());
        if ("archived".equals(nextStatus) && !"archived".equals(before.status())) {
            ApiResult<Map<String, Object>> archiveGuard = requireE1PhaseArchivable(currentPhaseId);
            if (archiveGuard != null) {
                return archiveGuard;
            }
        }
        LocalDateTime now = LocalDateTime.now(clock);
        DevicePhaseView updated = catalogRepository.savePhase(
                E1_PHASE_SCOPE,
                currentPhaseId,
                nextLabel,
                request.meta() == null ? before.meta() : normalizeText(request.meta()),
                request.skus() == null ? before.skus() : normalizeText(request.skus()),
                request.sortOrder() == null ? before.sortOrder() : normalizePhaseSortOrder(request.sortOrder()),
                nextStatus,
                now);
        auditRequired("E1_PHASE_UPDATED", "DEVICE_PHASE", updated.p(), request.operator(), detail(
                "before", phaseSnapshot(before),
                "after", phaseSnapshot(updated),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> archiveE1Phase(String phaseId, String idempotencyKey, DevicePhaseArchiveRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        guard = requireE1ReleaseApproval("device_phase", phaseId, () -> matchConfiguredE1PhaseId(phaseId, true));
        if (guard != null) return guard;
        return e1Idempotent("E1_PHASE_ARCHIVE", idempotencyKey, phaseId, request, () -> {
        String normalized = matchConfiguredE1PhaseId(phaseId, true);
        DevicePhaseView before = catalogRepository.findPhase(E1_PHASE_SCOPE, normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "E1_PHASE_NOT_FOUND");
        }
        ApiResult<Map<String, Object>> archiveGuard = requireE1PhaseArchivable(normalized);
        if (archiveGuard != null) {
            return archiveGuard;
        }
        catalogRepository.archivePhase(E1_PHASE_SCOPE, normalized, LocalDateTime.now(clock));
        auditRequired("E1_PHASE_ARCHIVED", "DEVICE_PHASE", normalized, request.operator(), detail(
                "phase", phaseSnapshot(before),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> createE1GenerationGate(String idempotencyKey, DeviceGenerationGateUpsertRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_REQUEST_REQUIRED");
        }
        guard = requireE1ReleaseApproval("device_generation_gate", request.skuId(),
                () -> normalizeGenerationId(request.skuId()));
        if (guard != null) return guard;
        return e1Idempotent("E1_GATE_CREATE", idempotencyKey, request.skuId(), request, () -> {
        catalogRepository.backfillPhaseReferences(E1_PHASE_SCOPE, LocalDateTime.now(clock));
        String skuId = normalizeGenerationId(request.skuId());
        if (!StringUtils.hasText(skuId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_SKU_ID_INVALID");
        }
        DeviceGenerationGateView existing = catalogRepository.findGenerationGate(skuId).orElse(null);
        if (existing != null && "active".equals(existing.status())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_ALREADY_EXISTS");
        }
        DeviceSkuView sku = catalogRepository.findSku(skuId).orElse(null);
        if (sku == null) {
            return ApiResult.fail(404, "SKU_NOT_FOUND");
        }
        String name = StringUtils.hasText(request.name()) ? request.name().trim() : sku.name();
        String phase = normalizeE1Phase(request.phase());
        boolean eligibility = Boolean.TRUE.equals(request.eligibility());
        boolean forceUnlock = Boolean.TRUE.equals(request.forceUnlock());
        ApiResult<Map<String, Object>> forceUnlockGuard =
                requireE1ForceUnlockTransition(clearsArchivedForceUnlock(existing, forceUnlock), forceUnlock, eligibility, phase);
        if (forceUnlockGuard != null) {
            return forceUnlockGuard;
        }
        if (!phase.equals(matchConfiguredE1PhaseId(sku.unlockPhase(), false))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_SKU_PHASE_MISMATCH");
        }
        DeviceGenerationGateView created = catalogRepository.saveGenerationGate(
                skuId,
                name,
                normalizeReleaseMonth(request.releaseMonth()),
                phase,
                BigDecimal.ZERO,
                eligibility,
                normalizePhaseOffset(request.phaseOffset() == null ? 0 : request.phaseOffset()),
                forceUnlock,
                normalizeGenerationGateStatus(request.status()),
                LocalDateTime.now(clock));
        auditRequired("E1_GENERATION_GATE_CREATED", "DEVICE_GENERATION_GATE", skuId, request.operator(), detail(
                "generationId", skuId,
                "name", created.name(),
                "releaseMonth", created.releaseMonth(),
                "phase", created.phase(),
                "eligibility", created.eligibility(),
                "forceUnlock", created.forceUnlock(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> patchE1GenerationGate(String skuId, String idempotencyKey, DeviceGenerationGatePatchRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_REQUEST_REQUIRED");
        }
        guard = requireE1ReleaseApproval("device_generation_gate", skuId, () -> normalizeGenerationId(skuId));
        if (guard != null) return guard;
        return e1Idempotent("E1_GATE_PATCH", idempotencyKey, skuId, request, () -> {
        String normalized = normalizeGenerationId(skuId);
        catalogRepository.backfillPhaseReferences(E1_PHASE_SCOPE, LocalDateTime.now(clock));
        DeviceGenerationGateView before = catalogRepository.findGenerationGate(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "E1_GATE_NOT_FOUND");
        }
        String requestedPhase = request.phase() == null ? before.phase() : request.phase();
        if (!isConfiguredE1PhaseId(requestedPhase)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_PHASE_INVALID");
        }
        String phase = normalizeE1Phase(requestedPhase);
        boolean eligibility = request.eligibility() == null ? Boolean.TRUE.equals(before.eligibility()) : request.eligibility();
        boolean forceUnlock = request.forceUnlock() == null ? Boolean.TRUE.equals(before.forceUnlock()) : request.forceUnlock();
        if ((request.phase() != null || (!Boolean.TRUE.equals(before.forceUnlock()) && forceUnlock))
                && !phase.equals(matchConfiguredE1PhaseId(
                        catalogRepository.findSku(normalized).map(DeviceSkuView::unlockPhase).orElse(null), false))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_SKU_PHASE_MISMATCH");
        }
        ApiResult<Map<String, Object>> forceUnlockGuard = requireE1ForceUnlockTransition(
                Boolean.TRUE.equals(before.forceUnlock()), forceUnlock, eligibility, phase);
        if (forceUnlockGuard != null) {
            return forceUnlockGuard;
        }
        DeviceGenerationGateView updated = catalogRepository.saveGenerationGate(
                normalized,
                StringUtils.hasText(request.name()) ? request.name().trim() : before.name(),
                request.releaseMonth() == null ? before.releaseMonth() : normalizeReleaseMonth(request.releaseMonth()),
                phase,
                before.discount(),
                eligibility,
                request.phaseOffset() == null ? before.phaseOffset() : normalizePhaseOffset(request.phaseOffset()),
                forceUnlock,
                request.status() == null ? before.status() : normalizeGenerationGateStatus(request.status()),
                LocalDateTime.now(clock));
        auditRequired("E1_GENERATION_GATE_UPDATED", "DEVICE_GENERATION_GATE", normalized, request.operator(), detail(
                "generationId", normalized,
                "before", generationGateSnapshot(before),
                "after", generationGateSnapshot(updated),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> archiveE1GenerationGate(String skuId, String idempotencyKey, DeviceGenerationGateArchiveRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        guard = requireE1ReleaseApproval("device_generation_gate", skuId, () -> normalizeGenerationId(skuId));
        if (guard != null) return guard;
        return e1Idempotent("E1_GATE_ARCHIVE", idempotencyKey, skuId, request, () -> {
        String normalized = normalizeGenerationId(skuId);
        DeviceGenerationGateView before = catalogRepository.findGenerationGate(normalized).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "E1_GATE_NOT_FOUND");
        }
        catalogRepository.archiveGenerationGate(normalized, LocalDateTime.now(clock));
        auditRequired("E1_GENERATION_GATE_ARCHIVED", "DEVICE_GENERATION_GATE", normalized, request.operator(), detail(
                "generationId", normalized,
                "name", before.name(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    public ApiResult<Map<String, Object>> updateE1GenerationGate(String idempotencyKey, E3ConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (!A2ReplayContext.isReplaying()) {
            try {
                String skuId = normalizeE1GateKey(request.key())[0];
                return requireE1ReleaseApproval("device_generation_gate", request.key(), () -> skuId);
            } catch (IllegalArgumentException ex) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
            }
        }
        return e1Idempotent("E1_GATE_FIELD_UPDATE", idempotencyKey, request.key(), request, () -> {
        catalogRepository.backfillPhaseReferences(E1_PHASE_SCOPE, LocalDateTime.now(clock));
        String[] key;
        String value;
        try {
            key = normalizeE1GateKey(request.key());
            value = normalizeE1GateValue(key[1], request.value());
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        DeviceGenerationGateView before = catalogRepository.findGenerationGate(key[0]).orElse(null);
        if (before == null) {
            return ApiResult.fail(404, "E1_GATE_NOT_FOUND");
        }
        String requestedPhase = "phase".equals(key[1]) ? value : before.phase();
        if (!isConfiguredE1PhaseId(requestedPhase)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_PHASE_INVALID");
        }
        String nextPhase = normalizeE1Phase(requestedPhase);
        boolean nextEligibility = "eligibility".equals(key[1])
                ? Boolean.parseBoolean(value)
                : Boolean.TRUE.equals(before.eligibility());
        boolean nextForceUnlock = "forceUnlock".equals(key[1])
                ? Boolean.parseBoolean(value)
                : Boolean.TRUE.equals(before.forceUnlock());
        if (("phase".equals(key[1]) || (!Boolean.TRUE.equals(before.forceUnlock()) && nextForceUnlock))
                && !nextPhase.equals(matchConfiguredE1PhaseId(
                        catalogRepository.findSku(key[0]).map(DeviceSkuView::unlockPhase).orElse(null), false))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_GATE_SKU_PHASE_MISMATCH");
        }
        ApiResult<Map<String, Object>> forceUnlockGuard = requireE1ForceUnlockTransition(
                Boolean.TRUE.equals(before.forceUnlock()), nextForceUnlock, nextEligibility, nextPhase);
        if (forceUnlockGuard != null) {
            return forceUnlockGuard;
        }
        String oldValue = generationGateFieldValue(before, key[1]);
        DeviceGenerationGateView updated = saveGenerationGateField(before, key[1], value);
        auditRequired("E1_GENERATION_GATE_CHANGED", "DEVICE_GENERATION_GATE", key[0], request.operator(), detail(
                "generationId", key[0],
                "field", key[1],
                "oldValue", oldValue,
                "newValue", generationGateFieldValue(updated, key[1]),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return e1GenerationGates();
        });
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateE1EarlyAccess(
            String idempotencyKey, DeviceEarlyAccessUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireE1Command(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request.enabled() == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_EARLY_ACCESS_ENABLED_REQUIRED");
        }
        if (request.leadDays() == null || !Set.of(7, 14, 30, 60, 90).contains(request.leadDays())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_EARLY_ACCESS_LEAD_DAYS_INVALID");
        }
        return e1Idempotent("E1_EARLY_ACCESS_UPDATE", idempotencyKey, "trade-in", request, () -> {
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device_release_early_access", "trade-in") > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            simulationPolicies.lockE3Configuration();
            Map<String, String> before = new LinkedHashMap<>(deviceRepository.e3Config());
            String actor = operator(request.operator());
            deviceRepository.upsertE3Config(
                    "earlyAccessEnabled", String.valueOf(request.enabled()), "BOOLEAN", actor);
            deviceRepository.upsertE3Config(
                    "earlyAccessLeadDays", String.valueOf(request.leadDays()), "INTEGER", actor);
            simulationPolicies.recordE3(LocalDateTime.now(clock));
            auditRequired("E1_EARLY_ACCESS_CHANGED", "DEVICE_RELEASE_EARLY_ACCESS", "trade-in", request.operator(), detail(
                    "beforeEnabled", before.get("earlyAccessEnabled"),
                    "beforeLeadDays", before.get("earlyAccessLeadDays"),
                    "enabled", request.enabled(),
                    "leadDays", request.leadDays(),
                    "reason", request.reason().trim(),
                    "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.ok(detail(
                    "domain", "E1",
                    "targetId", "trade-in",
                    "enabled", request.enabled(),
                    "leadDays", request.leadDays()));
        });
    }

    public ApiResult<Map<String, Object>> e3Overview() {
        Map<String, Object> response = new LinkedHashMap<>();
        Map<String, String> visibleConfig = new LinkedHashMap<>(deviceRepository.e3Config());
        visibleConfig.keySet().removeAll(E3_RETIRED_CONFIG_KEYS);
        // BUG-522: 存储是稳定代码，后台沿用既有六档中文名（PC 下拉与展示不变）。
        visibleConfig.computeIfPresent("eligibility",
                (key, value) -> ffdd.opsconsole.device.domain.TradeinEligibility.labelOf(value));
        response.put("domain", "E3");
        response.put("config", visibleConfig);
        response.put("restoreEndpoint", "POST /api/admin/devices/{id}/restore");
        response.put("sources", List.of("nx_compute_e3_config", "nx_tradein_application", "nx_trade_in_order", "nx_user_device"));
        return ApiResult.ok(response);
    }

    /** A2 displays the same snapshot used to classify the proposal, never a client-supplied value. */
    public record E3ConfigReview(String beforeValue, boolean amplifies) {}

    public E3ConfigReview reviewE3ConfigBatch(Map<String, Object> rawValues) {
        try {
            Map<String, String> before = deviceRepository.e3Config();
            Map<String, String> beforeDisplay = displayE3Values(before);
            Map<String, String> candidate = new LinkedHashMap<>(before);
            Map<String, String> normalized = new LinkedHashMap<>();
            var original = new java.util.StringJoiner(" / ");
            for (Map.Entry<String, Object> entry : rawValues.entrySet()) {
                String key = normalizeE3Key(entry.getKey());
                String value = normalizeE3Value(key, entry.getValue() == null ? null : String.valueOf(entry.getValue())).value();
                original.add(entry.getKey() + "=" + beforeDisplay.getOrDefault(key, "—"));
                normalized.put(key, value);
                candidate.put(key, value);
            }
            validateE3Candidate(candidate);
            Set<String> changedKeys = new java.util.LinkedHashSet<>();
            normalized.forEach((key, value) -> {
                if (!value.equals(before.get(key))) changedKeys.add(key);
            });
            return new E3ConfigReview(original.toString(), e3AmplifiesFinancialOutflow(before, candidate, changedKeys));
        } catch (IllegalArgumentException invalid) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, invalid.getMessage());
        }
    }

    /** A2 classifies the same normalized candidate that the E3 writer checks at execution. */
    public E3ConfigReview reviewE3Config(String rawKey, String rawValue) {
        try {
            String key = normalizeE3Key(rawKey);
            Map<String, String> before = deviceRepository.e3Config();
            Map<String, String> candidate = new LinkedHashMap<>(before);
            candidate.put(key, normalizeE3Value(key, rawValue).value());
            validateE3Candidate(candidate);
            return new E3ConfigReview(displayE3Values(before).getOrDefault(key, "—"),
                    e3AmplifiesFinancialOutflow(before, candidate, Set.of(key)));
        } catch (IllegalArgumentException invalid) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, invalid.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> updateE3Config(String idempotencyKey, E3ConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String key;
        try {
            key = normalizeE3KeyForIdentity(request.key());
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        String trustedOperator = operator(request.operator());
        E3ConfigUpdateRequest trusted = new E3ConfigUpdateRequest(
                key, request.value(), request.reason().trim(), trustedOperator);
        return deviceIdempotent("E3_CONFIG_UPDATE", idempotencyKey, key, trusted, () -> {
            if (E3_RETIRED_CONFIG_KEYS.contains(key)) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E3_CONFIG_KEY_RETIRED");
            }
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device_e3_config", key) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            simulationPolicies.lockE3Configuration();
            Map<String, String> before = deviceRepository.e3Config();
            E3ConfigValue value;
            try {
                value = normalizeE3Value(key, trusted.value());
                validateE3Invariants(before, key, value.value());
            } catch (IllegalArgumentException ex) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
            }
            if (value.value().equals(before.get(key))) {
                return ApiResult.fail(409, "E3_VALUE_UNCHANGED");
            }
            Map<String, String> candidate = new LinkedHashMap<>(before);
            candidate.put(key, value.value());
            if (e3AmplifiesFinancialOutflow(before, candidate, Set.of(key)) && coverageBelowRedline()) {
                return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            simulationPolicies.validateTargetRewards(before,candidate);
            deviceRepository.upsertE3Config(key, value.value(), value.valueType(), trustedOperator);
            simulationPolicies.recordE3(LocalDateTime.now(clock));
            Map<String, String> oldValues = new LinkedHashMap<>();
            oldValues.put(key, before.get(key));
            Map<String, String> newValues = new LinkedHashMap<>();
            newValues.put(key, value.value());
            recordE3ConfigChange(
                    key,
                    oldValues,
                    newValues,
                    trustedOperator,
                    trusted.reason(),
                    idempotencyKey,
                    A2ReplayContext.isReplaying() ? "a2" : "direct");
            return e3Overview();
        });
    }

    private ApiResult<Map<String, Object>> updateE3ConfigBatch(
            String idempotencyKey,
            Map<String, Object> rawValues,
            String reason,
            String operator) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, reason);
        if (guard != null) {
            return guard;
        }
        if (rawValues == null || rawValues.isEmpty()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E3_CONFIG_VALUES_REQUIRED");
        }
        simulationPolicies.lockE3Configuration();
        Map<String, String> before = new LinkedHashMap<>(deviceRepository.e3Config());
        Map<String, E3ConfigValue> normalized = new LinkedHashMap<>();
        Map<String, String> candidate = new LinkedHashMap<>(before);
        try {
            for (Map.Entry<String, Object> entry : rawValues.entrySet()) {
                String key = normalizeE3Key(entry.getKey());
                E3ConfigValue value = normalizeE3Value(key, entry.getValue() == null ? null : String.valueOf(entry.getValue()));
                normalized.put(key, value);
                candidate.put(key, value.value());
            }
            validateE3Candidate(candidate);
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        Map<String, E3ConfigValue> changed = new LinkedHashMap<>();
        normalized.forEach((key, value) -> {
            if (!value.value().equals(before.get(key))) {
                changed.put(key, value);
            }
        });
        if (changed.isEmpty()) {
            return ApiResult.fail(409, "E3_VALUE_UNCHANGED");
        }
        if (e3AmplifiesFinancialOutflow(before, candidate, changed.keySet()) && coverageBelowRedline()) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                    OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
        simulationPolicies.validateTargetRewards(before,candidate);
        String actor = operator(operator);
        changed.forEach((key, value) -> deviceRepository.upsertE3Config(key, value.value(), value.valueType(), actor));
        simulationPolicies.recordE3(LocalDateTime.now(clock));
        Map<String, String> oldValues = new LinkedHashMap<>();
        Map<String, String> newValues = new LinkedHashMap<>();
        changed.forEach((key, value) -> {
            oldValues.put(key, before.get(key));
            newValues.put(key, value.value());
        });
        recordE3ConfigChange(
                String.join(",", changed.keySet()), oldValues, newValues, actor, reason.trim(), idempotencyKey, "a2");
        return e3Overview();
    }

    public ApiResult<DeviceTradeinOverviewView> e3TradeinOverview() {
        Map<String, String> config = deviceRepository.e3Config();
        int earlyEnd = parsePositiveInt(config.get("stageEarlyEnd"), 0);
        int midEnd = parsePositiveInt(config.get("stageMidEnd"), 0);
        LocalDateTime now = LocalDateTime.now(clock);
        return ApiResult.ok(deviceRepository.e3TradeinOverview(
                now.minusHours(24),
                ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now).withDayOfMonth(1)),
                earlyEnd,
                midEnd));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> executeTradeinAction(
            String operation,
            String idempotencyKey,
            DeviceTradeinActionRequest request) {
        return executeTradeinAction(operation, idempotencyKey, request, null, null);
    }

    /** Direct E3 controller entry: bind the receipt to the E3 reader without changing the writer scope. */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> executeTradeinActionBound(
            String operation,
            String idempotencyKey,
            DeviceTradeinActionRequest request) {
        return executeTradeinAction(operation, idempotencyKey, request, "device_e3_read", null);
    }

    private ApiResult<DeviceOpsView> executeTradeinAction(
            String operation,
            String idempotencyKey,
            DeviceTradeinActionRequest request,
            String readAuthority,
            Long expectedUserId) {
        ApiResult<DeviceOpsView> guard = requireTradeinCommand(operation, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        String normalizedOperation = normalizeTradeinOperation(operation);
        String trustedOperator = operator(request.operator());
        DeviceTradeinActionRequest trusted = new DeviceTradeinActionRequest(
                request.deviceId(), request.reason().trim(), trustedOperator);
        String scope = "E3_TRADEIN_" + normalizedOperation.toUpperCase(Locale.ROOT);
        java.util.function.Supplier<TradeinActionResult> action = () -> {
                    if (!A2ReplayContext.isReplaying()
                            && lockMapper.countActiveByTarget("E", "device", String.valueOf(trusted.deviceId())) > 0) {
                        return new TradeinActionResult(409, "OBJECT_LOCKED_BY_A2", null);
                    }
                    DeviceOpsView before = deviceRepository.findDevice(trusted.deviceId()).orElse(null);
                    if (before == null) {
                        return new TradeinActionResult(404, "DEVICE_NOT_FOUND", null);
                    }
                    if (expectedUserId != null && !expectedUserId.equals(before.userId())) {
                        return new TradeinActionResult(403, "C2_DEVICE_USER_MISMATCH", null);
                    }
                    if ("GIFT_CODE_TRIAL".equals(before.sourceChannel())) {
                        return new TradeinActionResult(409, "GIFT_TRIAL_ACTION_FORBIDDEN", null);
                    }
                    if ("recycle".equals(normalizedOperation) || "replace".equals(normalizedOperation)) {
                        testCloudAdmission.lock();
                    }
                    if (lockAndCheckPendingSlotReplacement(before)) {
                        return new TradeinActionResult(409, "DEVICE_SLOT_REPLACEMENT_PENDING", null);
                    }
                    LocalDateTime now = LocalDateTime.now(clock);
                    String tradeInNo = "TI-" + now.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                            + "-" + trusted.deviceId();
                    DeviceOpsView updated = deviceRepository
                            .executeTradeinAction(normalizedOperation, trusted.deviceId(), tradeInNo, now)
                            .orElse(null);
                    if (updated == null) {
                        return new TradeinActionResult(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                                OpsErrorCode.INVALID_STATE_TRANSITION.name(), null);
                    }
                    if (!Objects.equals(before.userId(), updated.userId())) {
                        throw new BizException(409, "DEVICE_OWNERSHIP_CHANGED");
                    }
                    Map<String, Object> event = detail(
                            "operation", normalizedOperation,
                            "device_id", trusted.deviceId(),
                            "instance_no", updated.instanceNo(),
                            "before_status", before.status(),
                            "after_status", updated.status(),
                            "trade_in_no", "replace".equals(normalizedOperation) ? tradeInNo : "",
                            "operator", trustedOperator,
                            "reason", trusted.reason(),
                            "ts", clock.millis());
                    outboxService.publish("E3_TRADEIN", String.valueOf(trusted.deviceId()),
                            "admin.tradein_action_executed", event);
                    auditRequired("admin.tradein_action_executed", "DEVICE", String.valueOf(trusted.deviceId()),
                            trustedOperator, detail(
                                    "operation", normalizedOperation,
                                    "deviceId", trusted.deviceId(),
                                    "instanceNo", updated.instanceNo(),
                                    "fromStatus", before.status(),
                                    "toStatus", updated.status(),
                                    "tradeInNo", "replace".equals(normalizedOperation) ? tradeInNo : null,
                                    "reason", trusted.reason(),
                                    "idempotencyKey", idempotencyKey.trim()));
                    return new TradeinActionResult(0, "success", updated);
                };
        if (readAuthority == null) {
            return idempotencyService.execute(
                    scope,
                    idempotencyKey.trim(),
                    e1RequestHash(scope, String.valueOf(request.deviceId()), trusted),
                    TradeinActionResult.class,
                    action);
        }
        return idempotencyService.executeBound(
                scope,
                idempotencyKey.trim(),
                e1RequestHash(scope, String.valueOf(request.deviceId()), trusted),
                TradeinActionResult.class,
                readAuthority,
                String.valueOf(request.deviceId()),
                action);
    }

    /** Keeps the existing receipt JSON while giving Jackson the data type needed by the C2 ownership check. */
    private static final class TradeinActionResult extends ApiResult<DeviceOpsView> {
        private TradeinActionResult() {
        }

        private TradeinActionResult(int code, String message, DeviceOpsView data) {
            super(code, message, data);
        }
    }

    /** C2 user-detail alias. The user path is an authorization boundary, not a display hint. */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> executeUserTradeinAction(
            Long userId,
            String operation,
            String idempotencyKey,
            DeviceTradeinActionRequest request) {
        if (userId == null || userId <= 0 || request == null || request.deviceId() == null) {
            return ApiResult.fail(422, "C2_DEVICE_COMMAND_INVALID");
        }
        DeviceOpsView owned = deviceRepository.findDevice(request.deviceId()).orElse(null);
        if (owned == null) {
            return ApiResult.fail(404, "DEVICE_NOT_FOUND");
        }
        if (!userId.equals(owned.userId())) {
            return ApiResult.fail(403, "C2_DEVICE_USER_MISMATCH");
        }
        ApiResult<DeviceOpsView> result = executeTradeinAction(operation, idempotencyKey, request, "user_c2_read", userId);
        if (result.getCode() == 0 && result.getData() != null && !userId.equals(result.getData().userId())) {
            throw new IllegalStateException("C2_DEVICE_OWNERSHIP_CHANGED");
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> restoreDevice(Long deviceId, String idempotencyKey, DeviceRestoreRequest request) {
        return restoreDevice(deviceId, idempotencyKey, request, Map.of());
    }

    private ApiResult<DeviceOpsView> restoreDevice(Long deviceId, String idempotencyKey, DeviceRestoreRequest request,
            Map<String, Object> approval) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(A2ReplayContext.operationId())) {
            return ApiResult.fail(409, "DEVICE_RESTORE_REQUIRES_A2");
        }
        Long expectedUser = longVal(approval, "restoreExpectedUserId");
        String expectedBefore = str(approval, "restoreExpectedBeforeStatus");
        String expectedPause = str(approval, "restoreExpectedBeforePauseSource");
        String expectedAfter = str(approval, "restoreExpectedAfterStatus");
        String expectedAfterDisplay = str(approval, "restoreExpectedAfterDisplay");
        if (expectedUser == null || expectedBefore == null || expectedPause == null || expectedAfter == null
                || expectedAfterDisplay == null) {
            return ApiResult.fail(409, "DEVICE_RESTORE_APPROVAL_SNAPSHOT_REQUIRED");
        }
        testCloudAdmission.lock();
        ApiResult<DeviceOpsView> guard = requireDeviceCommand(deviceId, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        var scope = deviceReadScope();
        DeviceOpsView device = deviceRepository.findDevice(deviceId).orElse(null);
        requireDeviceCustomer(scope, device == null ? null : device.userId(), "DEVICE_NOT_FOUND");
        if (device == null) {
            return ApiResult.fail(404, "DEVICE_NOT_FOUND");
        }
        if (!expectedUser.equals(device.userId())) {
            return ApiResult.fail(409, "DEVICE_RESTORE_APPROVAL_STALE");
        }
        if (lockAndCheckPendingSlotReplacement(device)) {
            return ApiResult.fail(409, "DEVICE_SLOT_REPLACEMENT_PENDING");
        }
        E5RestoreState current = readE5RestoreState(deviceId, true);
        E5RestoreProposalSnapshot snapshot = restoreProposalSnapshot(current);
        if (!expectedUser.equals(current.userId()) || !expectedBefore.equals(current.beforeStatus())
                || !expectedBefore.equals(device.status()) || !expectedPause.equals(snapshot.beforePauseSource())
                || !expectedAfter.equals(snapshot.afterStatus()) || !expectedAfterDisplay.equals(snapshot.afterDisplay())) {
            return ApiResult.fail(409, "DEVICE_RESTORE_APPROVAL_STALE");
        }
        requireE5Restorable(current);
        if (deviceRepository.restoreOccupiesProductionSlot(deviceId)
                && deviceRepository.countOccupiedSlotsForE5Activation(current.userId()) >= e5MaxDevicesPerUser()) {
            return ApiResult.fail(409, "MAX_DEVICES_PER_USER_EXCEEDED");
        }
        testCloudAdmission.requireRestoreCapacity(deviceId);
        requireE5RestoreCoverage();
        Optional<DeviceOpsView> updated = deviceRepository.restoreDevice(device, LocalDateTime.now(clock));
        if (updated.isEmpty()) {
            return ApiResult.fail(409, "INVALID_STATE_TRANSITION");
        }
        DeviceOpsView restored = updated.get();
        audit("E3B_DEVICE_RESTORE", "DEVICE", String.valueOf(deviceId), request.operator(), Map.of(
                "fromStatus", device.status(),
                "toStatus", restored.status(),
                "instanceNo", snapshot.serialNumber(),
                "reason", request.reason().trim(),
                "idempotencyKey", idempotencyKey.trim()));
        return ApiResult.ok(restored);
    }






    public E5RestoreProposalSnapshot e5RestoreProposalSnapshot(Long deviceId) {
        if (deviceId == null || deviceId <= 0) {
            throw new BizException(422, "DEVICE_ID_REQUIRED");
        }
        E5RestoreState current = readE5RestoreState(deviceId, false);
        requireDeviceCustomer(deviceReadScope(), current.userId(), "DEVICE_NOT_FOUND");
        requireE5Restorable(current);
        requireE5RestoreCoverage();
        return restoreProposalSnapshot(current);
    }

    public boolean canReadE5RestoreProposal(long deviceId, long actorId) {
        if (!supportOwnership.supportReader(actorId)) return true;
        var scope = supportOwnership.defaultQueryScopeForActor(actorId);
        return deviceRepository.findDevice(deviceId)
                .map(device -> supportOwnership.canReadInScope(scope, device.userId())).orElse(false);
    }

    private E5RestoreState readE5RestoreState(Long deviceId, boolean lock) {
        return deviceRepository.e5RestoreState(deviceId, lock)
                .orElseThrow(() -> new BizException(404, "DEVICE_NOT_FOUND"));
    }

    private void requireE5Restorable(E5RestoreState state) {
        // Recycle can leave its old device row behind after ownership has passed to a trade-in.
        if (state.userId() == null || state.userId() <= 0 || !"OWNED".equals(state.ownershipStatus())) {
            throw new BizException(409, "DEVICE_OWNERSHIP_NOT_OWNED");
        }
        if (!state.restorable()) {
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
    }

    private E5RestoreProposalSnapshot restoreProposalSnapshot(E5RestoreState state) {
        String pause = normalizeExact(state.beforePauseReason());
        if (state.opsPaused()) {
            String opsPause = "运营暂停 " + normalizeExact(state.opsPauseReason());
            pause = pause.isEmpty() ? opsPause.trim() : (pause + " · " + opsPause).trim();
        }
        String before = "RECYCLED".equals(state.beforeStatus()) ? "已回收" : "离线";
        if (!pause.isEmpty()) before += "（" + pause + "）";
        String after;
        if (!state.activated()) {
            after = "待激活";
        } else if (state.opsPaused() || StringUtils.hasText(state.afterPauseReason())) {
            after = "已激活，保留暂停";
        } else if (state.hardware() && "ACTIVE".equals(state.afterStatus())) {
            after = "已激活，恢复派单";
        } else {
            after = "已激活，等待上线";
        }
        return new E5RestoreProposalSnapshot(state.deviceId(), state.userId(), state.userNo(),
                Objects.toString(state.instanceNo(), ""), state.name(), state.beforeStatus(), pause,
                state.afterStatus(), before, after);
    }

    private void requireE5RestoreCoverage() {
        TreasuryCoverageSnapshot coverage;
        try {
            coverage = coverageFacade.snapshotIsolated();
        } catch (DataAccessException | CannotCreateTransactionException unavailable) {
            throw new BizException(503, OpsErrorCode.COVERAGE_UNAVAILABLE.name());
        }
        if (e2CoverageUnavailable(coverage) || coverage.redlinePct().signum() <= 0) {
            throw new BizException(503, OpsErrorCode.COVERAGE_UNAVAILABLE.name());
        }
        if (coverage.redlineBreached()) {
            throw new BizException(409, OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
        }
    }

    public record E5RestoreProposalSnapshot(Long deviceId, Long userId, String userNo, String serialNumber,
            String name, String beforeStatus, String beforePauseSource, String afterStatus,
            String beforeDisplay, String afterDisplay) { }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason)) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    /** Server-read snapshot for E5 proposal display; no client-supplied before value is trusted. */
    public E5ProposalSnapshot e5ProposalSnapshot(String operation, Long deviceId) {
        if (deviceId == null || deviceId <= 0) {
            throw new BizException(422, "DEVICE_ID_REQUIRED");
        }
        DeviceOpsView device = deviceRepository.findDevice(deviceId).orElse(null);
        if (device == null) {
            throw new BizException(404, "DEVICE_NOT_FOUND");
        }
        if ("GIFT_CODE_TRIAL".equals(device.sourceChannel())) throw new BizException(409, "GIFT_TRIAL_ACTION_FORBIDDEN");
        String after;
        if ("e5_device_unbind".equals(operation)) {
            after = "UNBOUND";
        } else if ("e5_device_force_activate".equals(operation)) {
            after = deviceRepository.e5ActivationTargetStatus(deviceId);
        } else {
            throw new BizException(422, "E5_PROPOSAL_OPERATION_INVALID");
        }
        if (after == null) {
            throw new BizException(404, "DEVICE_NOT_FOUND");
        }
        return new E5ProposalSnapshot(device.status(), after);
    }

    public record E5ProposalSnapshot(String beforeStatus, String afterStatus) { }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> activateE5Device(
            Long deviceId, boolean force, String idempotencyKey, DeviceE5ActionRequest request) {
        testCloudAdmission.lock();
        requireDeviceScope(deviceReadScope(), deviceId);
        ApiResult<DeviceOpsView> guard = requireE5DeviceCommand(deviceId, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        if (force && !A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String trustedOperator = operator(request.operator());
        DeviceE5ActionRequest trusted = new DeviceE5ActionRequest(request.reason().trim(), trustedOperator);
        String scope = force ? "E5_DEVICE_FORCE_ACTIVATE" : "E5_DEVICE_ACTIVATE";
        return deviceIdempotent(scope, idempotencyKey, String.valueOf(deviceId), trusted, () -> {
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device", String.valueOf(deviceId)) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            DeviceOpsView before = deviceRepository.findDevice(deviceId).orElse(null);
            if (before == null) {
                return ApiResult.fail(404, "DEVICE_NOT_FOUND");
            }
            if ("GIFT_CODE_TRIAL".equals(before.sourceChannel())) return ApiResult.fail(409, "GIFT_TRIAL_ACTION_FORBIDDEN");
            // A trade-in/recycle writes ownership RECYCLED and an unbind writes UNBOUND; such a device
            // is no longer this user's, so putting it back into service would hand back what was given up.
            if (!"OWNED".equals(deviceRepository.ownershipStatus(deviceId).orElse(""))) {
                return ApiResult.fail(409, "DEVICE_OWNERSHIP_NOT_OWNED");
            }
            String status = normalizeExact(before.status()).toUpperCase(Locale.ROOT);
            Set<String> allowed = force
                    ? Set.of("INVENTORY", "DEACTIVATED", "INACTIVE", "UNBOUND")
                    : Set.of("INVENTORY");
            if (!allowed.contains(status)) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        OpsErrorCode.INVALID_STATE_TRANSITION.name());
            }
            if (before.userId() == null || before.userId() <= 0) {
                return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "DEVICE_USER_REQUIRED");
            }
            int slotCap = e5MaxDevicesPerUser();
            // The count is meaningful only while this owner's activation gate is locked:
            // two E5 requests for different inventory rows must not both see the last slot.
            if (!deviceRepository.lockUserForE5Activation(before.userId())) {
                return ApiResult.fail(409, "DEVICE_ACTIVATION_LOCK_UNAVAILABLE");
            }
            if (deviceRepository.deviceHasPendingReplacement(before.userId(), deviceId)) {
                return ApiResult.fail(409, "DEVICE_SLOT_REPLACEMENT_PENDING");
            }
            if (deviceRepository.countOccupiedSlotsForE5Activation(before.userId()) >= slotCap) {
                return ApiResult.fail(409, "MAX_DEVICES_PER_USER_EXCEEDED");
            }
            testCloudAdmission.requireActivationCapacity(deviceId);
            DeviceOpsView updated = deviceRepository.activateDevice(deviceId, LocalDateTime.now(clock)).orElse(null);
            if (updated == null) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        OpsErrorCode.INVALID_STATE_TRANSITION.name());
            }
            recordE5DeviceEvent("admin.device_activated", updated, before.status(), updated.status(),
                    force ? "force" : "manual", trustedOperator, trusted.reason(), idempotencyKey);
            return ApiResult.ok(updated);
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<DeviceOpsView> deactivateE5Device(
            Long deviceId, boolean unbind, String idempotencyKey, DeviceE5ActionRequest request) {
        requireDeviceScope(deviceReadScope(), deviceId);
        ApiResult<DeviceOpsView> guard = requireE5DeviceCommand(deviceId, idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        if (unbind && !A2ReplayContext.isReplaying()) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        String trustedOperator = operator(request.operator());
        DeviceE5ActionRequest trusted = new DeviceE5ActionRequest(request.reason().trim(), trustedOperator);
        String scope = unbind ? "E5_DEVICE_UNBIND" : "E5_DEVICE_DEACTIVATE";
        return deviceIdempotent(scope, idempotencyKey, String.valueOf(deviceId), trusted, () -> {
            if (!A2ReplayContext.isReplaying()
                    && lockMapper.countActiveByTarget("E", "device", String.valueOf(deviceId)) > 0) {
                return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
            }
            DeviceOpsView before = deviceRepository.findDevice(deviceId).orElse(null);
            if (before == null) {
                return ApiResult.fail(404, "DEVICE_NOT_FOUND");
            }
            if ("GIFT_CODE_TRIAL".equals(before.sourceChannel())) return ApiResult.fail(409, "GIFT_TRIAL_ACTION_FORBIDDEN");
            if (lockAndCheckPendingSlotReplacement(before)) {
                return ApiResult.fail(409, "DEVICE_SLOT_REPLACEMENT_PENDING");
            }
            DeviceOpsView updated = deviceRepository
                    .deactivateE5Device(deviceId, unbind, LocalDateTime.now(clock)).orElse(null);
            if (updated == null) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        OpsErrorCode.INVALID_STATE_TRANSITION.name());
            }
            boolean deferred = Integer.valueOf(1).equals(updated.pendingDeactivate());
            recordE5DeviceEvent(deferred ? "admin.device_deactivation_requested" : "admin.device_deactivated",
                    updated, before.status(), updated.status(),
                    deferred ? "deferred_until_task_settlement" : unbind ? "unbind" : "manual",
                    trustedOperator, trusted.reason(), idempotencyKey);
            return ApiResult.ok(updated);
        });
    }

    private boolean lockAndCheckPendingSlotReplacement(DeviceOpsView device) {
        if (device.userId() == null || device.userId() <= 0) return false;
        deviceRepository.lockUserForE5Activation(device.userId());
        return deviceRepository.deviceHasPendingReplacement(device.userId(), device.id());
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> batchE5Devices(
            boolean pause, String idempotencyKey, DeviceE5BatchRequest request) {
        ApiResult<Map<String, Object>> guard = requireE5BatchCommand(idempotencyKey, request);
        if (guard != null) {
            return guard;
        }
        requireDeviceCustomer(deviceReadScope(), request.userId(),
                pause ? "ACTIVE_USER_DEVICES_NOT_FOUND" : "PAUSED_USER_DEVICES_NOT_FOUND");
        String trustedOperator = operator(request.operator());
        DeviceE5BatchRequest trusted = new DeviceE5BatchRequest(
                request.userId(), request.reason().trim(), trustedOperator);
        String scope = pause ? "E5_DEVICE_BATCH_PAUSE" : "E5_DEVICE_BATCH_RESUME";
        return deviceIdempotent(scope, idempotencyKey, String.valueOf(request.userId()), trusted, () -> {
            List<Long> deviceIds = deviceRepository.lockE5BatchCandidateIds(trusted.userId(), pause, 200).stream()
                    .filter(Objects::nonNull)
                    .toList();
            if (deviceIds.isEmpty()) {
                return ApiResult.fail(404, pause ? "ACTIVE_USER_DEVICES_NOT_FOUND" : "PAUSED_USER_DEVICES_NOT_FOUND");
            }
            int affectedRows = pause
                    ? deviceRepository.pauseDevicesByUser(trusted.userId(), trusted.reason(), LocalDateTime.now(clock))
                    : deviceRepository.resumeDevicesByUser(trusted.userId(), deviceIds, LocalDateTime.now(clock));
            if(pause)simulationWakes.pause(trusted.userId(),null,LocalDateTime.now(clock));
            else simulationWakes.resume(trusted.userId(),null,LocalDateTime.now(clock));
            if (affectedRows <= 0) {
                throw new BizException(409, "E5_BATCH_STATE_CHANGED");
            }
            deviceRepository.syncSimulatedPause(trusted.userId(), deviceIds, pause, LocalDateTime.now(clock));
            // The resume candidate list excludes system pauses, so affected rows are exactly the
            // operator pauses this command cleared; pause keeps its existing candidate count.
            int changed = pause ? deviceIds.size() : affectedRows;
            String eventType = pause ? "admin.device_paused" : "admin.device_resumed";
            Map<String, Object> payload = detail(
                    "user_id", trusted.userId(), "device_ids", deviceIds, "scope", "batch",
                    "changed_count", changed,
                    "operator", trustedOperator, "reason", trusted.reason(), "ts", clock.millis());
            outboxService.publish("E5_DEVICE_BATCH", String.valueOf(trusted.userId()), eventType, payload);
            auditRequired(eventType, "USER_DEVICE_BATCH", String.valueOf(trusted.userId()), trustedOperator,
                    detail("userId", trusted.userId(), "changedCount", changed,
                            "reason", trusted.reason(), "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.ok(detail("userId", trusted.userId(), "changedCount", changed,
                    "paused", pause));
        });
    }

    private void recordE5DeviceEvent(
            String eventType, DeviceOpsView device, String beforeStatus, String afterStatus,
            String mode, String trustedOperator, String reason, String idempotencyKey) {
        Map<String, Object> payload = detail(
                "device_id", device.id(), "user_id", device.userId(), "instance_no", device.instanceNo(),
                "before_status", beforeStatus, "after_status", afterStatus, "mode", mode,
                "operator", trustedOperator, "reason", reason, "ts", clock.millis());
        outboxService.publish("E5_DEVICE", String.valueOf(device.id()), eventType, payload);
        auditRequired(eventType, "DEVICE", String.valueOf(device.id()), trustedOperator,
                detail("deviceId", device.id(), "userId", device.userId(), "instanceNo", device.instanceNo(),
                        "beforeStatus", beforeStatus, "afterStatus", afterStatus, "mode", mode,
                        "reason", reason, "idempotencyKey", idempotencyKey.trim()));
    }


    private ApiResult<DeviceOpsView> requireE5DeviceCommand(
            Long deviceId, String idempotencyKey, DeviceE5ActionRequest request) {
        ApiResult<Map<String, Object>> command = requireE5Command(
                idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (deviceId == null || deviceId <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "DEVICE_ID_REQUIRED");
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireE5BatchCommand(
            String idempotencyKey, DeviceE5BatchRequest request) {
        ApiResult<Map<String, Object>> command = requireE5Command(
                idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return command;
        }
        if (request.userId() == null || request.userId() <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireE5Command(String idempotencyKey, String reason) {
        ApiResult<Map<String, Object>> command = requireCommand(idempotencyKey, reason);
        if (command != null) {
            return command;
        }
        int length = reason.trim().codePointCount(0, reason.trim().length());
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REASON_LENGTH_INVALID");
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireE1Command(String idempotencyKey, String reason) {
        ApiResult<Map<String, Object>> command = requireCommand(idempotencyKey, reason);
        if (command != null) {
            return command;
        }
        String normalized = reason.trim();
        int length = normalized.codePointCount(0, normalized.length());
        if (length < 8 || length > 200) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REASON_LENGTH_INVALID");
        }
        return null;
    }

    private ApiResult<Map<String, Object>> requireE1ReleaseApproval(
            String type, String requestedId, Supplier<String> canonicalId) {
        if (A2ReplayContext.isReplaying()) return null;
        if (e1ReleaseTargetLocked(type, requestedId, canonicalId.get())) {
            return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
        }
        return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
    }

    private boolean e1ReleaseTargetLocked(String type, String requestedId, String canonicalId) {
        return !A2ReplayContext.isReplaying() && (lockMapper.countActiveByTarget("E", type, requestedId) > 0
                || (!canonicalId.isEmpty() && !canonicalId.equals(requestedId)
                    && lockMapper.countActiveByTarget("E", type, canonicalId) > 0));
    }


    private SkuRevision parseSkuRevision(String raw) {
        if (!StringUtils.hasText(raw)) {
            return new SkuRevision(null, "SKU_VERSION_REQUIRED");
        }
        try {
            return new SkuRevision(LocalDateTime.parse(
                    raw.trim().replace(' ', 'T'),
                    java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME), null);
        } catch (RuntimeException ex) {
            return new SkuRevision(null, "SKU_VERSION_INVALID");
        }
    }

    private record SkuRevision(LocalDateTime value, String error) { }

    private static void requireStoreSkuSeries(String seriesCode, String productType) {
        if (!StringUtils.hasText(seriesCode)) throw new BizException(422, "SKU_SERIES_REQUIRED");
        if (!ProductSeries.valid(seriesCode)) throw new BizException(422, "SKU_SERIES_INVALID");
        boolean share = "SHARE".equals(productType) || "CLOUD_SHARE".equals(productType);
        if (share != "CLOUD_SHARE".equals(seriesCode)) throw new BizException(422, "SKU_SERIES_TYPE_MISMATCH");
    }

    private static boolean sameAmount(BigDecimal a,BigDecimal b) { return a==null?b==null:b!=null && a.compareTo(b)==0; }
    private CatalogProductSeriesService.Selection catalogSelection(DeviceSkuUpsertRequest request, DeviceSkuView before,
                                                                   String catalogCode, boolean forUpdate) {
        boolean share = before == null ? "Share".equals(normalizeExact(request.tier()))
                : "SHARE".equals(before.productType()) || "CLOUD_SHARE".equals(before.productType());
        String family = before == null ? null : before.seriesCode();
        // Keep the legacy field on its existing fixed-rule contract.
        if (catalogCode == null) requireStoreSkuSeries(request.seriesCode() == null ? family : request.seriesCode(),
                share ? "SHARE" : "DEVICE");
        String requested = catalogCode != null ? catalogCode
                : Objects.equals(request.seriesCode(), family) ? null : request.seriesCode();
        return catalogSeries.selection(requested, before == null ? null : before.skuId(), family,
                before != null && before.seriesLocked(), share, forUpdate);
    }

    private DeviceSkuUpsertRequest monthlyTargetRequest(
            DeviceSkuUpsertRequest request, DeviceSkuView before, boolean approval, String createRequestId, String catalogCode) {
        if(request==null)return null;
        String key = before != null ? before.skuId() : createRequestId != null ? createRequestId
                : normalizeSkuId(request.skuId(), request.name());
        boolean listing="on".equals(normalizeSkuStatus(request.status())) && (before==null || !"on".equals(before.status()));
        String series = catalogSelection(request, before, catalogCode, approval).ruleFamily();
        boolean clear=Boolean.TRUE.equals(request.clearMonthlyTarget());
        BigDecimal target=clear?null:request.monthlyTargetUsdt()!=null?request.monthlyTargetUsdt():before==null?null:before.monthlyTargetUsdt();
        BigDecimal band=clear?null:request.monthlyTargetBandPct()!=null?request.monthlyTargetBandPct():before==null?null:before.monthlyTargetBandPct();
        // Legacy models can round-trip their stored target during ordinary maintenance.
        boolean targetChanged=before==null || !sameAmount(before.monthlyTargetUsdt(),target)
                || !sameAmount(before.monthlyTargetBandPct(),band);
        MonthlyTargetProjection.validate(series,request.monthlyTargetUsdt(),request.monthlyTargetBandPct(),request.clearMonthlyTarget(),listing || targetChanged);
        if((target==null)!=(band==null))throw new BizException(422,"MONTHLY_TARGET_PAIR_REQUIRED");
        var pools=simulationPolicies.writePools(key,request.allowedPoolCodes(),before==null?List.of():before.allowedPoolCodes());
        boolean scopeChanged=before==null || !new java.util.HashSet<>(pools).equals(new java.util.HashSet<>(before.allowedPoolCodes()));
        boolean legacyOnSaleMaintenance=before!=null && "on".equals(before.status())
                && !listing && !targetChanged && !scopeChanged
                && !ProductSeries.valid(series);
        boolean publishing="on".equals(normalizeSkuStatus(request.status())) && !legacyOnSaleMaintenance;
        try {
            simulationPolicies.validateProductScope(key,series,pools,!scopeChanged && !listing,target,band,publishing,clear);
        } catch (MonthlyTargetPoolException ex) {
            if (createRequestId == null) throw ex;
            throw new MonthlyTargetPoolException(List.of(), createRequestId);
        } catch (MonthlyTargetRewardOutOfRangeException ex) {
            if (createRequestId == null) throw ex;
            throw new MonthlyTargetRewardOutOfRangeException(List.of(), createRequestId);
        }
        if (request.datacenter() != null && request.datacenter().length() > 128) {
            throw new BizException(422, "SKU_DATACENTER_INVALID");
        }
        if(clear && ("Share".equals(request.tier())
                ?request.shareYieldMin()==null || request.shareYieldMax()==null || request.shareYieldMin().signum()<0 || request.shareYieldMax().compareTo(request.shareYieldMin())<0
                :request.dailyEarn()==null || request.dailyEarn().signum()<0 || request.dailyEarn().stripTrailingZeros().scale()>6))
            throw new BizException(422,"MONTHLY_TARGET_MANUAL_EARNING_REQUIRED");
        // R8 runs before command validation/backfill/idempotency or any catalog write.
        if(approval && A2ReplayContext.isReplaying() && MonthlyTargetProjection.amplifies(before==null?null:before.monthlyTargetUsdt(),
                before==null?null:before.monthlyTargetBandPct(),target,band) && coverageBelowRedline())
            throw new BizException(409,"COVERAGE_BELOW_REDLINE");
        if(target!=null && (request.price()==null || request.price().signum()<=0))throw new BizException(422,"SKU_PRICE_REQUIRED");
        return request.withMonthlyTarget(target,band,series);
    }

    private static void requireSkuDisplayText(DeviceSkuUpsertRequest request) {
        if (request == null) return;
        if (request.name() != null && request.name().codePointCount(0, request.name().length()) > SKU_NAME_MAX_LENGTH)
            throw new BizException(422, "SKU_NAME_TOO_LONG");
        AppDisplayText.requireNoHan("name", request.name());
        if (StringUtils.hasText(request.badge())) {
            String storedBadge = request.badge().trim();
            if (storedBadge.codePointCount(0, storedBadge.length()) > SKU_BADGE_MAX_LENGTH)
                throw new BizException(422, "SKU_BADGE_TOO_LONG");
        }
        AppDisplayText.requireNoHan("badge", request.badge());
        AppDisplayText.requireNoHan("tagline", request.tagline());
        AppDisplayText.requireNoHan("gpu", request.gpu());
        AppDisplayText.requireNoHan("power", request.power());
        AppDisplayText.requireNoHan("datacenter", request.datacenter());
        AppDisplayText.requireNoHan("uptime", request.uptime());
        AppDisplayText.requireNoHan("warranty", request.warranty());
        AppDisplayText.requireNoHan("specDocumentTitle", request.specDocumentTitle());
    }

    private static void requireSkuTaglineTranslations(JsonNode translations) {
        if (translations == null) return;
        if (!translations.isObject()) throw new BizException(422, "SKU_TAGLINE_TRANSLATIONS_INVALID");
        var fields = translations.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String code = entry.getKey();
            if (!StringUtils.hasText(code) || !InterfaceLanguages.CODES.contains(code) || "en".equals(code)) {
                throw new BizException(422, "SKU_TAGLINE_TRANSLATIONS_INVALID");
            }
            JsonNode raw = entry.getValue();
            if (!raw.isTextual()) throw new BizException(422, "SKU_TAGLINE_TRANSLATIONS_INVALID");
            String value = AuthoringWhitespace.trim(raw.textValue());
            if (AuthoringWhitespace.isBlank(value)) continue;
            if (value.codePointCount(0, value.length()) > 255) {
                throw new BizException(422, "SKU_TAGLINE_TRANSLATION_TOO_LONG");
            }
            if (!"zh".equals(code)) AppDisplayText.requireNoHan("taglineTranslations." + code, value);
        }
    }

    private ApiResult<DeviceSkuView> requireSkuCommand(String idempotencyKey, DeviceSkuUpsertRequest request) {
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (request == null || !StringUtils.hasText(request.name())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_NAME_REQUIRED");
        }
        if (request.price() == null || request.price().compareTo(BigDecimal.ZERO) <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_PRICE_REQUIRED");
        }
        if (request.computePoints() != null && request.computePoints() < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_COMPUTE_POINTS_INVALID");
        }
        if (request.phoneDailyEarn() != null) {
            String error = DeviceSkuSpecifications.validatePhoneDailyEarn(request.phoneDailyEarn());
            if (error != null) return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), error);
        }
        if (request.phoneDailyEarnNex() != null) {
            String error = DeviceSkuSpecifications.validatePhoneDailyEarn(request.phoneDailyEarnNex());
            if (error != null) return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_PHONE_DAILY_EARN_NEX_INVALID");
        }
        if (request.uptime() != null && request.uptime().length() > 64) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_UPTIME_INVALID");
        }
        if (request.warranty() != null && request.warranty().length() > 128) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_WARRANTY_INVALID");
        }
        String tier = normalizeExact(request.tier());
        if (!SKU_TIERS.contains(tier)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_TIER_INVALID");
        }
        String inventoryError = skuInventoryError(request);
        if (inventoryError != null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), inventoryError);
        }
        ApiResult<DeviceSkuView> gateValidation = validatePurchaseGate(request.purchaseGate());
        if (gateValidation != null) return gateValidation;
        if (request.generation() != null && (request.generation() < 1 || request.generation() > 3)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_GENERATION_INVALID");
        }
        if (!allows(request.lifecycle(), SKU_LIFECYCLES)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_LIFECYCLE_INVALID");
        }
        if (!"Share".equals(tier) && !isConfiguredE1PhaseId(request.unlockPhase())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_UNLOCK_PHASE_INVALID");
        }
        if (normalizeSkuStatus(request.status()) == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_STATUS_INVALID");
        }
        ApiResult<DeviceSkuView> mediaGuard = requireSkuMediaFields(request);
        if (mediaGuard != null) {
            return mediaGuard;
        }
        return null;
    }

    private String skuInventoryError(DeviceSkuUpsertRequest request) {
        ProductInventoryMode inventoryMode = inventoryMode(request.inventoryMode());
        if (inventoryMode == null) {
            return "SKU_INVENTORY_MODE_INVALID";
        }
        if (inventoryMode == ProductInventoryMode.UNLIMITED && !"Share".equals(normalizeExact(request.tier()))) {
            return "SKU_UNLIMITED_INVENTORY_NOT_ALLOWED";
        }
        if (inventoryMode == ProductInventoryMode.FINITE) {
            if (!StringUtils.hasText(request.stock())) {
                return "SKU_STOCK_INVALID";
            }
            String stock = request.stock().trim();
            if (!stock.matches("^[0-9]+$") || stock.length() > 10) {
                return "SKU_STOCK_INVALID";
            }
            try {
                long stockValue = Long.parseLong(stock);
                if (stockValue > Integer.MAX_VALUE) {
                    return "SKU_STOCK_INVALID";
                }
            } catch (NumberFormatException ex) {
                return "SKU_STOCK_INVALID";
            }
        } else if (StringUtils.hasText(request.stock())) {
            return "SKU_UNLIMITED_STOCK_MUST_BE_EMPTY";
        }
        return null;
    }

    private ApiResult<DeviceSkuView> validatePurchaseGate(DevicePurchaseGateView gate) {
        if (gate == null) return null;
        if (!"all".equals(gate.mode()) && !"either".equals(gate.mode())) {
            return ApiResult.fail(422, "SKU_PURCHASE_GATE_MODE_INVALID");
        }
        if (gate.enforce() == null || (gate.rankMin() != null && (gate.rankMin() < 0 || gate.rankMin() > 8))
                || (gate.activeDirectMin() != null
                && (gate.activeDirectMin() < 0 || gate.activeDirectMin() > 1_000_000))
                || (gate.teamComputePointsMin() != null && gate.teamComputePointsMin().signum() < 0)
                || (gate.quotaCap() != null && gate.quotaCap() < 1)
                || (gate.quotaSold() != null && gate.quotaSold() < 0)
                || (gate.quotaCap() == null) != (gate.quotaSold() == null)
                || (gate.quotaCap() != null && gate.quotaSold() != null && gate.quotaSold() > gate.quotaCap())) {
            return ApiResult.fail(422, "SKU_PURCHASE_GATE_INVALID");
        }
        // Monthly usage has no authoritative period-keyed counter yet.  Do
        // not accept it as lifetime quota under a different label.
        if (gate.quotaPeriod() != null && !Set.of("lifetime").contains(gate.quotaPeriod())) {
            return ApiResult.fail(422, "SKU_PURCHASE_GATE_PERIOD_INVALID");
        }
        return null;
    }

    private ApiResult<DeviceSkuView> requireSkuMediaFields(DeviceSkuUpsertRequest request) {
        if (!validMediaAssetId(request.imageAssetId())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_IMAGE_ASSET_ID_INVALID");
        }
        String documentError = DeviceSkuSpecifications.validateDocument(request.specDocumentTitle(), request.specDocumentUrl());
        if (documentError != null) return ApiResult.fail(422, documentError);
        if (!validMediaObjectKey(request.imageObjectKey())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_IMAGE_OBJECT_KEY_INVALID");
        }
        if (!validMediaPreviewUrl(request.imagePreviewUrl())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_IMAGE_PREVIEW_URL_INVALID");
        }
        if (!ManagedSkuMediaIdentity.isCanonicalPair(request.imageAssetId(), request.imageObjectKey())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_MEDIA_IDENTITY_MISMATCH");
        }
        return null;
    }

    private ApiResult<DeviceSkuView> requireSkuMediaObject(DeviceSkuUpsertRequest request) {
        if (StringUtils.hasText(request.imageObjectKey())
                && !storageService.exists(request.imageObjectKey().trim())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "SKU_MEDIA_OBJECT_NOT_FOUND");
        }
        return null;
    }

    private DeviceSkuUpsertRequest normalizeSkuPhaseRequest(DeviceSkuUpsertRequest request, Long runtimeSold) {
        String tier = normalizeExact(request.tier());
        String unlockPhase = "Share".equals(tier) ? "" : normalizeE1Phase(request.unlockPhase());
        return skuRequestWithPhaseId(request, runtimeSold, unlockPhase);
    }

    private static boolean storeDisplayControlsChanged(DeviceSkuUpsertRequest request, int base, boolean visible, int sortOrder) {
        Integer proposedBase = request.proposedDisplaySoldBase();
        Boolean proposedVisibility = request.proposedLiveActivityVisible();
        Integer proposedSortOrder = request.proposedStoreSortOrder();
        return (proposedBase != null && proposedBase != base)
                || (proposedVisibility != null && proposedVisibility != visible)
                || (proposedSortOrder != null && proposedSortOrder != sortOrder);
    }

    private DeviceSkuUpsertRequest skuRequestWithPhaseId(
            DeviceSkuUpsertRequest request, Long runtimeSold, String unlockPhase) {
        ProductInventoryMode inventoryMode = inventoryMode(request.inventoryMode());
        return new DeviceSkuUpsertRequest(
                request.skuId(),
                request.name(),
                request.tier(),
                request.tagline(),
                request.badge(),
                request.gpu(),
                request.vram(),
                request.hashRate(),
                request.power(),
                request.datacenter(),
                request.uptime(),
                request.warranty(),
                request.phoneDailyEarn(),
                request.phoneDailyEarnNex(),
                request.price(),
                request.dailyEarn(),
                request.dailyEarnNex(),
                request.shareYieldMin(),
                request.shareYieldMax(),
                request.baseRate(),
                runtimeSold,
                inventoryMode == ProductInventoryMode.UNLIMITED ? null : request.stock(),
                request.rating(),
                request.reviews(),
                request.aiImageGenPerMin(),
                request.aiLlmTokensPerSec(),
                request.aiVideoMinPerHour(),
                request.aiFineTuneMins(),
                request.aiUnlocks(),
                request.features(),
                request.generation() == null ? 1 : request.generation(),
                request.lifecycle(),
                request.supersededBy(),
                request.tradeinDiscount(),
                unlockPhase,
                request.purchaseGate(),
                request.imageAssetId(),
                request.imageObjectKey(),
                null,
                request.tag(),
                request.status(),
                request.reason(),
                operator(request.operator()),
                inventoryMode.name(),
                request.trialEligible(), request.specDocumentTitle(), request.specDocumentUrl(), request.computePoints(), request.allowedPoolCodes(), request.monthlyTargetUsdt(), request.monthlyTargetBandPct(), request.clearMonthlyTarget(), request.seriesCode(), request.taglineTranslations(),
                request.displaySoldBase(), request.liveActivityVisible(), request.storeSortOrder(), request.createRequestId());
    }

    private DeviceSkuUpsertRequest withTrialEligible(DeviceSkuUpsertRequest request, boolean trialEligible) {
        return new DeviceSkuUpsertRequest(
                request.skuId(), request.name(), request.tier(), request.tagline(), request.badge(), request.gpu(),
                request.vram(), request.hashRate(), request.power(), request.datacenter(), request.uptime(),
                request.warranty(), request.phoneDailyEarn(), request.phoneDailyEarnNex(), request.price(),
                request.dailyEarn(), request.dailyEarnNex(), request.shareYieldMin(), request.shareYieldMax(),
                request.baseRate(), request.sold(), request.stock(), request.rating(), request.reviews(),
                request.aiImageGenPerMin(), request.aiLlmTokensPerSec(), request.aiVideoMinPerHour(),
                request.aiFineTuneMins(), request.aiUnlocks(), request.features(), request.generation(),
                request.lifecycle(), request.supersededBy(), request.tradeinDiscount(), request.unlockPhase(),
                request.purchaseGate(), request.imageAssetId(), request.imageObjectKey(), request.imagePreviewUrl(),
                request.tag(), request.status(), request.reason(), request.operator(), request.inventoryMode(),
                trialEligible, request.specDocumentTitle(), request.specDocumentUrl(), request.computePoints(), request.allowedPoolCodes(), request.monthlyTargetUsdt(), request.monthlyTargetBandPct(), request.clearMonthlyTarget(), request.seriesCode(), request.taglineTranslations(),
                request.displaySoldBase(), request.liveActivityVisible(), request.storeSortOrder(), request.createRequestId());
    }

    private ProductInventoryMode inventoryMode(String raw) {
        if (!StringUtils.hasText(raw)) return ProductInventoryMode.FINITE;
        return ProductInventoryMode.parse(raw);
    }

    private ApiResult<DeviceReviewView> requireReviewCommand(String idempotencyKey, DeviceReviewUpsertRequest request) {
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (request == null || !StringUtils.hasText(request.skuId())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_SKU_REQUIRED");
        }
        if (catalogRepository.findSku(request.skuId().trim()).isEmpty()) {
            return ApiResult.fail(404, "SKU_NOT_FOUND");
        }
        if (!StringUtils.hasText(request.author())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_AUTHOR_REQUIRED");
        }
        if (!StringUtils.hasText(request.content())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_CONTENT_REQUIRED");
        }
        if (request.rating() == null || request.rating() < 1 || request.rating() > 5) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_RATING_INVALID");
        }
        if (normalizeReviewStatus(request.status()) == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "REVIEW_STATUS_INVALID");
        }
        return null;
    }

    private ApiResult<DeviceTaskView> requireTaskCommand(String idempotencyKey, DeviceTaskUpsertRequest request) {
        return requireTaskCommand(idempotencyKey, request, false);
    }

    private ApiResult<DeviceTaskView> requireTaskCommand(String idempotencyKey, DeviceTaskUpsertRequest request, boolean review) {
        if(request==null || !"PHONE".equals(request.poolCode()) || request.simulation()==null)
            throw new BizException(422,"TASK_POOL_FORMAT_RETIRED");
        ApiResult<Map<String, Object>> command = requireE1Command(idempotencyKey, request == null ? null : request.reason());
        if (command != null) {
            return ApiResult.fail(command.getCode(), command.getMessage());
        }
        if (request == null || !StringUtils.hasText(request.name())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_NAME_REQUIRED");
        }
        AppDisplayText.requireNoHan("name", request.name());
        if(request.simulation()!=null) {
            if (!review && !A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
            simulationPolicies.validateType(request.simulation());
            if(StringUtils.hasText(request.taskClass())&&!allows(request.taskClass(),TASK_CLASSES))
                return ApiResult.fail(422,"TASK_CLASS_INVALID");
            if(StringUtils.hasText(request.status())&&normalizeTaskStatus(request.status())==null)
                return ApiResult.fail(422,"TASK_STATUS_INVALID");
            return null;
        }
        if (request.price() == null || request.price().compareTo(BigDecimal.ZERO) <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_PRICE_INVALID");
        }
        if (!allows(request.unit(), TASK_UNITS)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_UNIT_INVALID");
        }
        if (!allows(request.requirement(), TASK_REQUIREMENTS)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_REQUIREMENT_INVALID");
        }
        if (request.saturation() != null
                && (request.saturation().compareTo(BigDecimal.ZERO) < 0 || request.saturation().compareTo(BigDecimal.ONE) > 0)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_SATURATION_INVALID");
        }
        if (normalizeTaskStatus(request.status()) == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_STATUS_INVALID");
        }
        if (!allows(request.taskClass(), TASK_CLASSES)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_CLASS_INVALID");
        }
        if (!StringUtils.hasText(request.model())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_MODEL_REQUIRED");
        }
        if (request.minReward() == null
                || request.maxReward() == null
                || request.minReward().compareTo(BigDecimal.ZERO) < 0
                || request.maxReward().compareTo(request.minReward()) < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_REWARD_RANGE_INVALID");
        }
        if (parseVram(request.minVram()) < 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_MIN_VRAM_INVALID");
        }
        if (!allows(request.killInit(), TASK_KILL_INIT_STATES)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TASK_KILL_INIT_INVALID");
        }
        if (!taskRewardPrecisionValid(request.minReward()) || !taskRewardPrecisionValid(request.maxReward()))
            return ApiResult.fail(422, "TASK_REWARD_PRECISION_INVALID");
        try {
            TaskSchedulingSettings.validateSupplied(request);
        } catch (IllegalArgumentException invalid) {
            return ApiResult.fail(422, invalid.getMessage());
        }
        return null;
    }

    private static boolean taskRewardPrecisionValid(BigDecimal reward) {
        if (reward == null || reward.signum() < 0 || reward.compareTo(new BigDecimal("999999999999.999999")) > 0) return false;
        try { reward.setScale(6, java.math.RoundingMode.UNNECESSARY); return true; }
        catch (ArithmeticException invalid) { return false; }
    }

    private ApiResult<DeviceOrderView> transitionOrder(
            String orderNo,
            String idempotencyKey,
            DeviceOrderActionRequest request,
            String toState,
            String auditAction) {
        String normalizedOrderNo = normalizeId(orderNo);
        if (promotions != null) promotions.lockOrderParticipants(normalizedOrderNo);
        DeviceOrderView before = catalogRepository.findOrder(normalizedOrderNo).orElse(null);
        DeviceOrderFacts facts = catalogRepository.findOrderFacts(normalizedOrderNo).orElse(null);
        if (before == null || facts == null) {
            return ApiResult.fail(404, "ORDER_NOT_FOUND");
        }
        BigDecimal refundAmount = "refunded".equals(toState)
                ? refundAmount(facts, request.refundAmountUsdt(), request.reason()) : null;
        String fromState = normalizeOrderState(before.state());
        if (toState.equals(fromState)) {
            return ApiResult.ok(before);
        }
        if (!canMoveOrder(fromState, toState)) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    OpsErrorCode.INVALID_STATE_TRANSITION.name());
        }
        if ("refunded".equals(toState)) {
            TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
            if (refundCoverageBlocked(coverage, refundAmount)) {
                return ApiResult.fail(
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                        OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
            }
            String channel = StringUtils.hasText(request.refundChannel())
                    ? request.refundChannel().trim().toUpperCase(Locale.ROOT)
                    : "WALLET";
            if (!StringUtils.hasText(facts.paymentNo()) && !"WALLET".equals(channel)) {
                return ApiResult.fail(409, "ORDER_REFUND_CHANNEL_UNAVAILABLE");
            }
        }

        var prepared = "E4_ORDER_REFUNDED".equals(auditAction)
                ? paymentAttribution.prepare(facts.userId(), Source.ORDER_REFUND, "E4-REFUND-" + normalizedOrderNo)
                : null;
        LocalDateTime now = LocalDateTime.now(clock);
        DeviceOrderView updated = catalogRepository.updateOrderState(normalizedOrderNo, fromState, toState, now).orElse(null);
        if (updated == null) {
            return ApiResult.fail(409, "ORDER_STATE_CONFLICT");
        }
        E4OrderRefundSettlementFacade.Settlement settlement = null;
        List<Long> replacementDeviceIds = List.of();
        if ("E4_ORDER_REFUNDED".equals(auditAction)) {
            replacementDeviceIds = catalogRepository.lockRefundReplacementDeviceIds(normalizedOrderNo);
            // Keep the same lock order as payment (catalog assets before wallet) so
            // concurrent pay/refund transactions cannot deadlock by taking the two
            // resource families in opposite order. Any later failure rolls both
            // changes back with this service transaction.
            if (!catalogRepository.rollbackRefundedOrderAssets(normalizedOrderNo, now)) {
                throw new BizException(409, "SKU_STOCK_RESTORE_CONFLICT");
            }
            catalogRepository.recordOrderRefundAmount(normalizedOrderNo, refundAmount);
            settlement = refundSettlementFacade.settle(
                    normalizedOrderNo,
                    facts.userId(),
                    refundAmount,
                    StringUtils.hasText(request.refundChannel()) ? request.refundChannel() : "WALLET",
                    request.reason().trim(),
                    request.operator(),
                    idempotencyKey.trim(), prepared);
            updated = catalogRepository.findOrder(normalizedOrderNo).orElseThrow(() -> new BizException(409, "ORDER_STATE_CONFLICT"));
            if (StringUtils.hasText(request.refundReasonCode())) {
                catalogRepository.recordOrderRefundReason(normalizedOrderNo, request.refundReasonCode());
            }
        } else if (ORDER_STOCK_RELEASE_STATES.contains(toState)) {
            if (!catalogRepository.rollbackOrderAssets(normalizedOrderNo, now)) {
                throw new BizException(409, "SKU_STOCK_RESTORE_CONFLICT");
            }
        }
        if (StringUtils.hasText(request.closeReasonCode())) {
            catalogRepository.recordOrderCloseReason(normalizedOrderNo, request.closeReasonCode());
        }
        catalogRepository.recordOrderHistory(normalizedOrderNo, fromState, toState, request.reason().trim(),
                request.operator(), idempotencyKey.trim(), now);
        auditRequired(auditAction, "DEVICE_ORDER", normalizedOrderNo, request.operator(), detail(
                "orderNo", normalizedOrderNo,
                "fromState", fromState,
                "toState", toState,
                "amount", before.amount(),
                "originalAmountUsdt", settlement == null ? null : facts.amountUsdt(),
                "refundAmountUsdt", refundAmount,
                "refundChannel", settlement == null ? null : settlement.channel(),
                "walletBefore", settlement == null ? null : settlement.walletBefore(),
                "walletAfter", settlement == null ? null : settlement.walletAfter(),
                "cumulativeDepositBefore", settlement == null ? null : settlement.cumulativeDepositBefore(),
                "cumulativeDepositAfter", settlement == null ? null : settlement.cumulativeDepositAfter(),
                "reason", request.reason().trim(),
                "refundReasonCode", settlement == null ? null : request.refundReasonCode(),
                "closeReasonCode", request.closeReasonCode(),
                "idempotencyKey", idempotencyKey.trim()));
        if (settlement != null) {
            if (promotions != null) promotions.confirmE4Refund(normalizedOrderNo, settlement.ledgerBizNo());
            if (!replacementDeviceIds.isEmpty()) slotReplacement.afterOwnershipLoss(replacementDeviceIds);
            publishRefundEvents(normalizedOrderNo, facts, before, updated, request, settlement);
        } else {
            if (promotions != null && ORDER_STOCK_RELEASE_STATES.contains(toState)) {
                promotions.releaseUnpaid(normalizedOrderNo, "payment_failed".equals(toState) ? "FAILED" : toState.toUpperCase(Locale.ROOT));
            }
            publishOrderEvent(auditAction, normalizedOrderNo, before, updated, request.operator());
        }
        return ApiResult.ok(updated);
    }

    private boolean canMoveOrder(String fromState, String toState) {
        return ORDER_TRANSITIONS.getOrDefault(fromState, Set.of()).contains(toState);
    }

    private boolean canMoveOrderMainState(String fromState, String toState) {
        return ORDER_MAIN_STATES.contains(toState)
                && ORDER_TRANSITIONS.getOrDefault(fromState, Set.of()).contains(toState);
    }

    private void publishOrderEvent(
            String eventType,
            String orderNo,
            DeviceOrderView before,
            DeviceOrderView after,
            String operator) {
        outboxService.publish("E4_ORDER", orderNo, eventType, detail(
                "orderNo", orderNo,
                "userNo", before.userNo(),
                "fromState", before.state(),
                "toState", after.state(),
                "amount", before.amount(),
                "operator", operator,
                "ts", clock.millis()));
    }

    private void publishRefundEvents(
            String orderNo,
            DeviceOrderFacts facts,
            DeviceOrderView before,
            DeviceOrderView after,
            DeviceOrderActionRequest request,
            E4OrderRefundSettlementFacade.Settlement settlement) {
        BigDecimal cumulativeAdjusted = settlement.cumulativeDepositBefore()
                .subtract(settlement.cumulativeDepositAfter())
                .max(BigDecimal.ZERO);
        Map<String, Object> payload = detail(
                "orderId", orderNo,
                "userId", facts.userId(),
                "amount", after.refundAmountUsdt(),
                "refundChannel", settlement.channel(),
                "cumulativeDepositAdjusted", cumulativeAdjusted,
                "operator", request.operator(),
                "reason", request.reason().trim(),
                "fromState", before.state(),
                "toState", after.state(),
                "walletBefore", settlement.walletBefore(),
                "walletAfter", settlement.walletAfter(),
                "ledgerBizNo", settlement.ledgerBizNo(),
                "billNo", settlement.billNo());
        outboxService.publish("E4_ORDER", orderNo, "order.refunded", payload);
        outboxService.publish("E4_ORDER", orderNo, "admin.order_refunded", payload);
    }

    private BigDecimal projectedCoverage(TreasuryCoverageSnapshot coverage, BigDecimal refundAmount) {
        if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null) {
            return null;
        }
        BigDecimal liabilities = coverage.liabilitiesUsd();
        BigDecimal reserve = coverage.reserveUsd();
        BigDecimal amount = refundAmount == null ? BigDecimal.ZERO : refundAmount.max(BigDecimal.ZERO);
        if (liabilities == null || reserve == null || liabilities.signum() <= 0) {
            return coverage.coverageRatio();
        }
        return reserve.multiply(new BigDecimal("100"))
                .divide(liabilities.add(amount), 4, RoundingMode.HALF_UP);
    }

    private boolean refundCoverageBlocked(TreasuryCoverageSnapshot coverage, BigDecimal refundAmount) {
        if (coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                || coverage.redlinePct() == null) {
            return true;
        }
        BigDecimal projected = projectedCoverage(coverage, refundAmount);
        return coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0
                || projected == null
                || projected.compareTo(coverage.redlinePct()) < 0;
    }

    private ApiResult<DeviceOpsView> requireDeviceCommand(Long deviceId, String idempotencyKey, DeviceRestoreRequest request) {
        if (deviceId == null || deviceId < 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "DEVICE_ID_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (request == null || !StringUtils.hasText(request.reason())) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private ApiResult<DeviceOpsView> requireTradeinCommand(String operation, String idempotencyKey, DeviceTradeinActionRequest request) {
        if (normalizeTradeinOperation(operation) == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "TRADEIN_OPERATION_INVALID");
        }
        if (request == null || request.deviceId() == null || request.deviceId() < 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "DEVICE_ID_REQUIRED");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(request.reason())) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        return null;
    }

    private Map<String, String> e1GateConfigValues(List<DeviceGenerationGateView> gates) {
        Map<String, String> response = new LinkedHashMap<>();
        for (DeviceGenerationGateView gate : gates) {
            response.put("E.gen." + gate.id() + ".releaseMonth", String.valueOf(gate.releaseMonth()));
            response.put("E.gen." + gate.id() + ".phase", gate.phase());
            response.put("E.gen." + gate.id() + ".eligibility", String.valueOf(Boolean.TRUE.equals(gate.eligibility())));
            response.put("E.gen." + gate.id() + ".phaseOffset", String.valueOf(gate.phaseOffset()));
            response.put("E.gen." + gate.id() + ".forceUnlock", String.valueOf(Boolean.TRUE.equals(gate.forceUnlock())));
        }
        return response;
    }

    private List<DevicePhaseView> e1PhaseDefs() {
        return catalogRepository.listPhases(E1_PHASE_SCOPE, false);
    }

    private List<Map<String, Object>> e1GenerationReleases(List<DeviceGenerationGateView> gates) {
        List<Map<String, Object>> response = new ArrayList<>();
        // 简报 #38:强制提前开放(forceUnlock)绕过了平台月龄门,属于放大开放范围的动作。
        // 验收要求页面能显示「批准人与审计编号」—— 数据一直在审计日志里
        // (E1_GENERATION_GATE_UPDATED 记了 operator / reason / before-after),
        // 只是此前没有投影到门视图,页面 tooltip 只能写「后端未返回批准人与审计编号」。
        // 这里按门 id 批量取最近一次变更记录,把溯源一并下发;取不到就留空,
        // 前端据此显示「未记录」而不是编造。
        Map<String, Map<String, Object>> forceUnlockProvenance = forceUnlockProvenance(gates);
        for (DeviceGenerationGateView gate : gates) {
            int releaseMonth = gate.releaseMonth() == null ? 0 : gate.releaseMonth();
            int phaseOffset = gate.phaseOffset() == null ? 0 : gate.phaseOffset();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", gate.id());
            row.put("name", gate.name());
            row.put("releaseMonth", releaseMonth);
            row.put("phase", gate.phase());
            row.put("eligibility", Boolean.TRUE.equals(gate.eligibility()));
            row.put("phaseOffset", phaseOffset);
            row.put("forceUnlock", Boolean.TRUE.equals(gate.forceUnlock()));
            row.put("status", gate.status());
            row.put("effectiveReleaseMonth", releaseMonth + phaseOffset);
            Map<String, Object> provenance = forceUnlockProvenance.get(gate.id());
            row.put("forceUnlockApprovedBy", provenance == null ? "" : provenance.get("operator"));
            row.put("forceUnlockApprovedByIdentity", provenance == null ? null : provenance.get("operatorIdentity"));
            row.put("forceUnlockAuditId", provenance == null ? "" : provenance.get("auditId"));
            row.put("forceUnlockApprovedAt", provenance == null ? "" : provenance.get("approvedAt"));
            response.add(row);
        }
        return response;
    }

    /** Only the audit that enabled the current force unlock may identify its approver. */
    private Map<String, Map<String, Object>> forceUnlockProvenance(List<DeviceGenerationGateView> gates) {
        Map<String, Map<String, Object>> provenance = new LinkedHashMap<>();
        ffdd.opsconsole.shared.admin.AdminIdentities.Directory directory = null;
        for (DeviceGenerationGateView gate : gates) {
            if (!Boolean.TRUE.equals(gate.forceUnlock())) continue;
            try {
                AuditLogQueryRequest query = new AuditLogQueryRequest();
                query.setResourceType("DEVICE_GENERATION_GATE");
                query.setResourceId(gate.id());
                query.setResult("SUCCESS");
                List<AuditLogRecord> records = auditLogService.list(query);
                if (records == null || records.isEmpty()) continue;
                AuditLogRecord latest = records.stream().filter(this::enabledForceUnlock).findFirst().orElse(null);
                if (latest == null) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("operator", latest.getActorUsername() == null ? "" : latest.getActorUsername());
                if ("ADMIN".equals(latest.getActorType())) {
                    if (directory == null) directory = adminIdentities.load();
                    row.put("operatorIdentity", directory.resolveActor(
                            latest.getActorId(), latest.getActorUsername(), latest.getCreatedAt()));
                }
                row.put("auditId", latest.getId() == null ? "" : String.valueOf(latest.getId()));
                row.put("approvedAt", latest.getCreatedAt() == null ? "" : latest.getCreatedAt().toString());
                provenance.put(gate.id(), row);
            } catch (RuntimeException error) {
                // 溯源取不到不能让整页失败:页面会显示「未记录」,而不是伪造一个批准人。
                log.warn("Generation gate audit unavailable for {}, {}", gate.id(), error.getClass().getSimpleName());
            }
        }
        return provenance;
    }

    private boolean enabledForceUnlock(AuditLogRecord record) {
        if (record == null || !StringUtils.hasText(record.getAction())
                || !StringUtils.hasText(record.getDetailJson())) return false;
        try {
            JsonNode detail = E1_AUDIT_JSON.readTree(record.getDetailJson());
            return switch (record.getAction()) {
                case "E1_GENERATION_GATE_CREATED" -> detail.path("forceUnlock").isBoolean()
                        && detail.path("forceUnlock").booleanValue();
                case "E1_GENERATION_GATE_UPDATED" -> detail.path("before").path("forceUnlock").isBoolean()
                        && detail.path("after").path("forceUnlock").isBoolean()
                        && !detail.path("before").path("forceUnlock").booleanValue()
                        && detail.path("after").path("forceUnlock").booleanValue();
                case "E1_GENERATION_GATE_CHANGED" -> "forceUnlock".equals(detail.path("field").asText())
                        && "false".equalsIgnoreCase(detail.path("oldValue").asText())
                        && "true".equalsIgnoreCase(detail.path("newValue").asText());
                default -> false;
            };
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return false;
        }
    }

    private int currentPlatformMonth() {
        int month = GrowthRhythmSnapshot.from(configFacade, readTimeSeedPolicy).currentMonth();
        return month >= 1 ? Math.min(month, 12) : 0;
    }

    private String phaseForMonth(int month, List<DevicePhaseView> phases) {
        if (month < 1 || phases.isEmpty()) {
            return "";
        }
        int index = Math.min(phases.size() - 1, Math.max(0, ((month - 1) * phases.size()) / 12));
        return phases.get(index).p();
    }

    private String currentE1PhaseId(int platformMonth, List<DevicePhaseView> phases) {
        return currentE1PhaseId(GrowthRhythmSnapshot.from(configFacade, readTimeSeedPolicy), platformMonth, phases);
    }

    private String currentE1PhaseId(GrowthRhythmSnapshot rhythm, int platformMonth, List<DevicePhaseView> phases) {
        // E1-BE-07: 商品门/归档保护/已达阶段等写入校验与读取回包统一使用 H1 运营阶段;
        // H1 不可靠或未映射到目录时才回退到月份等分。
        String h1Token = normalizeE1PhaseToken(rhythm.currentPhase());
        if (rhythm.reliable() && h1Token != null && !h1Token.isEmpty()
                && phases.stream().map(p -> normalizeE1PhaseToken(p.p())).anyMatch(h1Token::equals)) {
            return phases.stream()
                    .filter(p -> normalizeE1PhaseToken(p.p()).equals(h1Token))
                    .findFirst().orElseThrow().p();
        }
        return phaseForMonth(platformMonth, phases);
    }

    private static String normalizeE1PhaseToken(String raw) {
        if (raw == null) return null;
        String token = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (token.isEmpty()) return token;
        if (token.matches("[1-9]")) return "P" + token;
        return token;
    }

    private ApiResult<Map<String, Object>> requireE1PhaseArchivable(String phaseId) {
        if (catalogRepository.listPhases(E1_PHASE_SCOPE, false).size() <= 1) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_MIN_ONE_REQUIRED");
        }
        if (phaseId.equals(currentE1PhaseId(currentPlatformMonth(), e1PhaseDefs()))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_IS_CURRENT");
        }
        if (catalogRepository.countSkusByUnlockPhase(phaseId) > 0
                || catalogRepository.countGenerationGatesByPhase(phaseId) > 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_PHASE_IN_USE");
        }
        return null;
    }

    private DeviceTaskUpsertRequest trustedTaskRequest(DeviceTaskUpsertRequest request) {
        return trustedTaskRequest(request, "active", true);
    }

    private DeviceTaskUpsertRequest trustedTaskRequest(DeviceTaskUpsertRequest request, String defaultStatus, boolean defaultEnabled) {
        if(request.simulation()!=null) {
            var requested=request.simulation();
            int seconds=requested.durationSeconds();
            boolean enabled=requested.enabled()==null?defaultEnabled:requested.enabled();
            var simulation=new ffdd.opsconsole.device.dto.TaskSimulationSettings(seconds,enabled,requested.expectedVersion());
            return new DeviceTaskUpsertRequest(request.name().trim(),BigDecimal.ZERO,"/job","手机+",BigDecimal.ZERO,
                    StringUtils.hasText(request.status())?normalizeTaskStatus(request.status()):defaultStatus,
                    StringUtils.hasText(request.taskClass())?normalizeUpper(request.taskClass()):"EM","",
                    BigDecimal.ZERO,BigDecimal.ZERO,"0GB",enabled?"派发中":"已 kill",
                    request.reason().trim(),operator(request.operator()),1,seconds,seconds,Math.max(300,seconds),"","","{}",simulation,request.poolCode());
        }
        return new DeviceTaskUpsertRequest(
                request.name().trim(), request.price(), request.unit().trim(), request.requirement().trim(),
                request.saturation(), normalizeTaskStatus(request.status()), normalizeUpper(request.taskClass()),
                request.model().trim(), request.minReward(), request.maxReward(), parseVram(request.minVram()) + "GB",
                request.killInit().trim(), request.reason().trim(), operator(request.operator()),
                request.selectionWeight(), request.expectedDurationMinSec(), request.expectedDurationMaxSec(),
                request.executionTimeoutSec(), request.runtimeKey(), request.validatorKey(), request.workloadConfigJson(), request.simulation(),request.poolCode());
    }

    private void publishTaskSimulation(DeviceTaskView task,ffdd.opsconsole.device.dto.TaskSimulationSettings value,LocalDateTime at) {
        var effective=new ffdd.opsconsole.device.dto.TaskSimulationSettings(value.durationSeconds(),
                value.enabled()&&"active".equals(task.status()),value.expectedVersion());
        simulationPolicies.publishType(task.taskId(),task.name(),task.taskClass(),effective,at);
    }

    private ApiResult<Map<String, Object>> requireE1ForceUnlockTransition(
            boolean beforeForceUnlock, boolean forceUnlock, boolean eligibility, String phaseId) {
        if (forceUnlock && !eligibility) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_FORCE_UNLOCK_ELIGIBILITY_REQUIRED");
        }
        if (forceUnlock && !isE1PhaseReached(phaseId)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_FORCE_UNLOCK_PHASE_NOT_REACHED");
        }
        return requireE1ForceUnlockPermission(beforeForceUnlock, forceUnlock);
    }

    private ApiResult<Map<String, Object>> requireE1ForceUnlockPermission(boolean beforeForceUnlock, boolean forceUnlock) {
        if (!beforeForceUnlock && forceUnlock && !hasAuthority("device_e1_generation_gate_force_unlock"))
            return ApiResult.fail(403, "E1_FORCE_UNLOCK_FORBIDDEN");
        if (beforeForceUnlock && !forceUnlock && !hasAuthority("device_e1_generation_gate_force_lock"))
            return ApiResult.fail(403, "E1_FORCE_LOCK_FORBIDDEN");
        return null;
    }

    private boolean clearsArchivedForceUnlock(DeviceGenerationGateView existing, boolean forceUnlock) {
        // A create that turns forced opening on still requires the unlock grant, even for a reopened gate.
        return !forceUnlock && existing != null && "archived".equals(existing.status())
                && Boolean.TRUE.equals(existing.forceUnlock());
    }

    private ApiResult<DeviceSkuView> requireE1SkuListingAllowed(String skuId) {
        return requireE1SkuListingAllowed(skuId, null, false);
    }

    private ApiResult<DeviceSkuView> requireE1SkuListingAllowed(String skuId, String nextUnlockPhase) {
        return requireE1SkuListingAllowed(skuId, nextUnlockPhase, true);
    }

    /**
     * The storefront publish gate applied on the E1 write path. {@code on}
     * writes {@code store_visible=1}, so listing is the moment an operator
     * decides a row may reach users: a test/mock identity or a row with no
     * configured yield must be refused here instead of silently reaching the App
     * catalogue and the App home statistics.
     *
     * <p>Values are taken from the incoming write when present so an update that
     * fixes the yield is judged on its new state rather than the stored one.
     */
    private ApiResult<DeviceSkuView> requireE1SkuPublishable(String skuId, DeviceSkuUpsertRequest next) {
        String productNo = StringUtils.hasText(skuId) ? skuId : null;
        String name = null;
        BigDecimal dailyEarn = null;
        BigDecimal dailyEarnNex = null;
        if (next != null) {
            if (productNo == null) productNo = next.skuId();
            name = next.name();
            dailyEarn = next.dailyEarn();
            dailyEarnNex = next.dailyEarnNex();
        }
        if (!StringUtils.hasText(name) || dailyEarn == null || dailyEarnNex == null) {
            DeviceSkuView stored = catalogRepository.findSku(skuId).orElse(null);
            if (stored == null) return null;
            if (!StringUtils.hasText(name)) name = stored.name();
            if (dailyEarn == null) dailyEarn = stored.dailyEarn();
            if (dailyEarnNex == null) dailyEarnNex = stored.dailyEarnNex();
        }
        if (RetiredBrandGate.carriesRetiredBrand(name)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), RetiredBrandGate.REASON);
        }
        StorefrontProductPublishGate.Decision decision =
                StorefrontProductPublishGate.evaluate(productNo, name, dailyEarn, dailyEarnNex);
        return decision.publishable()
                ? null
                : ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_" + decision.reason());
    }

    private ApiResult<DeviceSkuView> requireE1SkuListingAllowed(
            String skuId, String nextUnlockPhase, boolean useNextUnlockPhase) {
        DeviceSkuView sku = catalogRepository.findSku(skuId).orElse(null);
        String unlockPhase = useNextUnlockPhase
                ? nextUnlockPhase
                : (sku == null ? null : sku.unlockPhase());
        DeviceGenerationGateView gate = catalogRepository.findGenerationGate(skuId).orElse(null);
        if (gate == null || !"active".equals(gate.status())) {
            if (!StringUtils.hasText(unlockPhase)) {
                return null;
            }
            String configuredUnlockPhase = matchConfiguredE1PhaseId(unlockPhase, false);
            if (!StringUtils.hasText(configuredUnlockPhase)) {
                return ApiResult.fail(
                        OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_UNLOCK_PHASE_INVALID");
            }
            if (!isE1PhaseReached(configuredUnlockPhase)) {
                return ApiResult.fail(
                        OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_H1_PHASE_NOT_REACHED");
            }
            return null;
        }
        if (!StringUtils.hasText(unlockPhase)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_UNLOCK_PHASE_REQUIRED");
        }
        if (!Boolean.TRUE.equals(gate.eligibility())) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_E5_ELIGIBILITY_REQUIRED");
        }
        String configuredGatePhase = matchConfiguredE1PhaseId(gate.phase(), false);
        if (!StringUtils.hasText(configuredGatePhase) || !isE1PhaseReached(configuredGatePhase)) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_H1_PHASE_NOT_REACHED");
        }
        String configuredUnlockPhase = matchConfiguredE1PhaseId(unlockPhase, false);
        if (!StringUtils.hasText(configuredUnlockPhase)) {
            return ApiResult.fail(
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_UNLOCK_PHASE_INVALID");
        }
        if (!configuredGatePhase.equals(configuredUnlockPhase)) {
            return ApiResult.fail(
                    OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_GATE_PHASE_MISMATCH");
        }
        int releaseMonth = gate.releaseMonth() == null ? 0 : gate.releaseMonth();
        int phaseOffset = gate.phaseOffset() == null ? 0 : gate.phaseOffset();
        if (!Boolean.TRUE.equals(gate.forceUnlock()) && currentPlatformMonth() < releaseMonth + phaseOffset) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E1_SKU_RELEASE_MONTH_NOT_REACHED");
        }
        return null;
    }

    private void publishE1SkuLifecycleEvent(String skuId, String eventType, Map<String, Object> payload) {
        Map<String, Object> trustedPayload = new LinkedHashMap<>(payload);
        Object proposedOperator = trustedPayload.get("operator");
        trustedPayload.put("operator", operator(proposedOperator == null ? null : String.valueOf(proposedOperator)));
        outboxService.publish("DEVICE_SKU", skuId, eventType, trustedPayload);
    }

    private Map<String, Object> e1SkuStatusEvent(
            String skuId, String beforeStatus, String afterStatus, String operator, String reason) {
        return detail(
                "sku_key", skuId,
                "before_status", beforeStatus,
                "after_status", afterStatus,
                "operator", operator(operator),
                "reason", reason.trim());
    }

    private boolean isE1PhaseReached(String phaseId) {
        List<DevicePhaseView> phases = e1PhaseDefs();
        String currentPhaseId = currentE1PhaseId(currentPlatformMonth(), phases);
        int currentIndex = -1;
        int targetIndex = -1;
        for (int i = 0; i < phases.size(); i++) {
            if (phases.get(i).p().equals(currentPhaseId)) {
                currentIndex = i;
            }
            if (phases.get(i).p().equals(phaseId)) {
                targetIndex = i;
            }
        }
        return currentIndex >= 0 && targetIndex >= 0 && targetIndex <= currentIndex;
    }

    private boolean hasAuthority(String authority) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null
                && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                        .anyMatch(granted -> authority.equals(granted.getAuthority()));
    }

    private boolean validReplacementDays(String value) {
        if (!value.matches("[0-9]{1,16}")) return false;
        return new BigDecimal(value).compareTo(new BigDecimal("9007199254740991")) <= 0;
    }

    private ComputeConfigView.PhoneBindingView readPhoneBinding() {
        var policy = phonePolicies.currentPolicy();
        return new ComputeConfigView.PhoneBindingView(policy.allowReplacement(), policy.minReplacementIntervalDays(),
                policy.replacementWindowDays(), policy.maxReplacementsInWindow(), policy.policyVersion(), policy.available());
    }

    private boolean readFlag(ComputeConfigRegistry.FlagDef f) {
        return configFacade.activeValue(ComputeConfigRegistry.flagKey(f.key()))
                .map(String::trim)
                .filter(value -> Set.of("on", "off").contains(value))
                .map("on"::equals)
                .orElse(f.defaultOn());
    }

    private String readVal(String key, String fallback) {
        return configFacade.activeValue(key).filter(s -> !s.isBlank()).orElse(fallback);
    }

    private String readComputeVal(String key, String fallback) {
        return configFacade.activeValue(key)
                .map(String::trim)
                .filter(value -> validateComputeValue(key, value) == null)
                .orElse(fallback);
    }

    private List<ComputeConfigView.KeywordView> readKeywords(ComputeConfigRegistry.GpuTierDef t) {
        List<ComputeConfigView.KeywordView> out = new ArrayList<>();
        for (int i = 0; i < ComputeConfigRegistry.KEYWORD_SLOTS.size(); i++) {
            String slot = ComputeConfigRegistry.KEYWORD_SLOTS.get(i);
            String fallback = i < t.keywords().size() ? t.keywords().get(i) : "";
            String key = ComputeConfigRegistry.gpuTierKey(t.id(), slot);
            String v = configFacade.activeValue(key)
                    .map(String::trim)
                    .filter(value -> validateComputeValue(key, value) == null)
                    .orElse(fallback);
            if (!v.isBlank()) {
                out.add(new ComputeConfigView.KeywordView(slot, v));
            }
        }
        return out;
    }

    private BigDecimal coefficientValue(ComputeConfigView compute, String key, String fallback) {
        String value = compute.coefficients().stream()
                .filter(item -> key.equals(item.key()))
                .map(ComputeConfigView.CoeffView::value)
                .findFirst().orElse(fallback);
        return new BigDecimal(value);
    }

    private String computeEventType(String paramKey) {
        if (ComputeConfigRegistry.isFlagParamKey(paramKey)) {
            return "compute.flag_toggled";
        }
        if (ComputeConfigRegistry.isCoefficientParamKey(paramKey)) {
            return "compute.coefficient_changed";
        }
        return "compute.param_changed";
    }

    private int readInt(String configKey, int fallback) {
        return parseInt(configFacade.activeValue(configKey).orElse(null), fallback);
    }

    private Integer readOptionalPositiveInt(String configKey) {
        return configFacade.activeValue(configKey)
                .map(value -> parseInt(value, 0))
                .filter(value -> value > 0)
                .orElse(null);
    }

    private int parseInt(String value, int fallback) {
        if (!StringUtils.hasText(value)) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim().replace("M", ""));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private boolean readBoolean(String configKey, boolean fallback) {
        return parseBoolean(configFacade.activeValue(configKey).orElse(null), fallback);
    }

    private boolean parseBoolean(String value, boolean fallback) {
        if (!StringUtils.hasText(value)) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized)) {
            return true;
        }
        if ("false".equals(normalized)) {
            return false;
        }
        return fallback;
    }

    private List<String> csv(String value) {
        List<String> items = new ArrayList<>();
        if (!StringUtils.hasText(value)) {
            return items;
        }
        for (String item : value.split(",")) {
            String normalized = item.trim();
            if (StringUtils.hasText(normalized)) {
                items.add(normalized);
            }
        }
        return items;
    }

    private String text(Map<String, String> values, String key) {
        String value = values.get(key);
        return StringUtils.hasText(value) ? value.trim() : "";
    }

    private String normalizeGenerationId(String raw) {
        String normalized = normalizeId(raw).toLowerCase(Locale.ROOT);
        return E1_GENERATION_ID.matcher(normalized).matches() ? normalized : "";
    }

    private int normalizeReleaseMonth(Integer month) {
        if (month == null || month < 1 || month > 12) {
            throw new IllegalArgumentException("E1_GATE_RELEASE_MONTH_INVALID");
        }
        return month;
    }

    private String normalizeE1Phase(String phase) {
        String normalized = matchConfiguredE1PhaseId(phase, false);
        if (!StringUtils.hasText(normalized)) {
            throw new IllegalArgumentException("E1_GATE_PHASE_INVALID");
        }
        return normalized;
    }

    private String matchConfiguredE1PhaseId(String phase, boolean allowArchived) {
        return matchE1PhaseId(phase, catalogRepository.listPhases(E1_PHASE_SCOPE, allowArchived));
    }

    private String matchE1PhaseId(String phase, List<DevicePhaseView> phases) {
        String requested = normalizeText(phase);
        if (!StringUtils.hasText(requested)) {
            return "";
        }
        return phases.stream()
                .filter(candidate -> requested.equals(candidate.p()))
                .map(DevicePhaseView::p)
                .findFirst()
                .orElseGet(() -> phases.stream()
                .filter(candidate -> requested.equals(candidate.label()))
                .map(DevicePhaseView::p)
                .findFirst()
                .orElse(""));
    }

    private boolean isConfiguredE1PhaseId(String phase) {
        try {
            return StringUtils.hasText(matchConfiguredE1PhaseId(phase, false));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private String normalizePhaseLabel(String label) {
        String normalized = normalizeText(label);
        if (!StringUtils.hasText(normalized) || normalized.length() > 128) {
            throw new IllegalArgumentException("E1_PHASE_LABEL_INVALID");
        }
        return normalized;
    }

    private String normalizeText(String value) {
        return StringUtils.hasText(value) ? value.trim() : "";
    }

    private int normalizePhaseSortOrder(Integer sortOrder) {
        if (sortOrder == null || sortOrder < 0 || sortOrder > 9999) {
            throw new IllegalArgumentException("E1_PHASE_SORT_INVALID");
        }
        return sortOrder;
    }

    private String normalizePhaseStatus(String status) {
        String normalized = StringUtils.hasText(status) ? status.trim().toLowerCase(Locale.ROOT) : "active";
        if (!E1_PHASE_STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("E1_PHASE_STATUS_INVALID");
        }
        return normalized;
    }

    private int nextPhaseSortOrder() {
        return catalogRepository.listPhases(E1_PHASE_SCOPE, true).stream()
                .map(DevicePhaseView::sortOrder)
                .filter(java.util.Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(0) + 10;
    }

    private int normalizePhaseOffset(Integer offset) {
        if (offset == null || offset < -12 || offset > 12) {
            throw new IllegalArgumentException("E1_GATE_PHASE_OFFSET_OUT_OF_RANGE");
        }
        return offset;
    }

    private String normalizeGenerationGateStatus(String status) {
        String normalized = StringUtils.hasText(status) ? status.trim().toLowerCase(Locale.ROOT) : "active";
        if (!E1_GATE_STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("E1_GATE_STATUS_INVALID");
        }
        return normalized;
    }

    private String decimalText(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private Map<String, Object> generationGateSnapshot(DeviceGenerationGateView gate) {
        return detail(
                "id", gate.id(),
                "name", gate.name(),
                "releaseMonth", gate.releaseMonth(),
                "phase", gate.phase(),
                "eligibility", gate.eligibility(),
                "phaseOffset", gate.phaseOffset(),
                "forceUnlock", gate.forceUnlock(),
                "status", gate.status());
    }

    private Map<String, Object> phaseSnapshot(DevicePhaseView phase) {
        return detail(
                "id", phase.p(),
                "label", phase.label(),
                "meta", phase.meta(),
                "skus", phase.skus(),
                "sortOrder", phase.sortOrder(),
                "status", phase.status());
    }

    private String generationGateFieldValue(DeviceGenerationGateView gate, String field) {
        return switch (field) {
            case "releaseMonth" -> String.valueOf(gate.releaseMonth());
            case "phase" -> gate.phase();
            case "eligibility" -> String.valueOf(Boolean.TRUE.equals(gate.eligibility()));
            case "phaseOffset" -> String.valueOf(gate.phaseOffset());
            case "forceUnlock" -> String.valueOf(Boolean.TRUE.equals(gate.forceUnlock()));
            default -> "";
        };
    }

    private DeviceGenerationGateView saveGenerationGateField(DeviceGenerationGateView before, String field, String value) {
        Integer releaseMonth = before.releaseMonth();
        String phase = before.phase();
        Boolean eligibility = before.eligibility();
        Integer phaseOffset = before.phaseOffset();
        Boolean forceUnlock = before.forceUnlock();
        if ("releaseMonth".equals(field)) {
            releaseMonth = normalizeReleaseMonth(Integer.parseInt(value));
        } else if ("phase".equals(field)) {
            phase = normalizeE1Phase(value);
        } else if ("eligibility".equals(field)) {
            eligibility = Boolean.parseBoolean(value);
        } else if ("phaseOffset".equals(field)) {
            phaseOffset = normalizePhaseOffset(Integer.parseInt(value));
        } else if ("forceUnlock".equals(field)) {
            forceUnlock = Boolean.parseBoolean(value);
        }
        return catalogRepository.saveGenerationGate(
                before.id(),
                before.name(),
                releaseMonth,
                phase,
                before.discount(),
                eligibility,
                phaseOffset,
                forceUnlock,
                before.status(),
                LocalDateTime.now(clock));
    }

    private String[] normalizeE1GateKey(String rawKey) {
        String key = normalizeId(rawKey);
        if (key.startsWith("E.gen.")) {
            key = key.substring("E.gen.".length());
        }
        int split = key.lastIndexOf('.');
        if (split <= 0 || split >= key.length() - 1) {
            throw new IllegalArgumentException("E1_GATE_KEY_INVALID");
        }
        String generationId = key.substring(0, split);
        String field = key.substring(split + 1);
        if (!E1_GENERATION_ID.matcher(generationId).matches() || !E1_GATE_FIELDS.contains(field)) {
            throw new IllegalArgumentException("E1_GATE_KEY_INVALID");
        }
        return new String[] { generationId, field };
    }

    private String normalizeE1GateValue(String field, String rawValue) {
        if ("phaseOffset".equals(field)) {
            int offset = parsePositiveOrNegativeInt(rawValue);
            if (offset < -12 || offset > 12) {
                throw new IllegalArgumentException("E1_GATE_PHASE_OFFSET_OUT_OF_RANGE");
            }
            return String.valueOf(offset);
        }
        if ("releaseMonth".equals(field)) {
            int month = parsePositiveOrNegativeInt(rawValue);
            return String.valueOf(normalizeReleaseMonth(month));
        }
        if ("phase".equals(field)) {
            return normalizeE1Phase(rawValue);
        }
        if (!StringUtils.hasText(rawValue)) {
            throw new IllegalArgumentException("E1_GATE_VALUE_REQUIRED");
        }
        String value = rawValue.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("true", "false").contains(value)) {
            throw new IllegalArgumentException("E1_GATE_BOOLEAN_INVALID");
        }
        return value;
    }

    private String normalizeE3Key(String key) {
        return normalizeE3Key(key, false);
    }

    /** Identity-only normalization for the three retired hint keys; never used by a new write. */
    private String normalizeE3KeyForIdentity(String key) {
        return normalizeE3Key(key, true);
    }

    private String normalizeE3Key(String key, boolean allowRetiredHintKey) {
        String normalized = key == null ? "" : key.trim();
        if (normalized.startsWith("E.device.")) {
            normalized = normalized.substring("E.device.".length());
        } else if (normalized.startsWith("E.tradein.")) {
            normalized = normalized.substring("E.tradein.".length());
        } else if (normalized.startsWith("E.release.earlyAccess.")) {
            normalized = "earlyAccess." + normalized.substring("E.release.earlyAccess.".length());
        }
        normalized = switch (normalized) {
            case "taskLock.s1" -> "taskLockS1";
            case "taskLock.pro" -> "taskLockPro";
            case "taskLock.rack" -> "taskLockRack";
            case "promo.cooldownDays", "promoCooldownDays" -> "promoCooldownDays";
            case "promo.maxPerSession", "promoMaxPerSession" -> "promoMaxPerSession";
            case "promo.delaySec", "promoDelaySec", "promo.delaySeconds", "promoDelaySeconds" -> "promoDelaySeconds";
            case "promo.minAgeDays", "promoMinAgeDays" -> "promoMinAgeDays";
            case "promo.routes", "promoRoutes" -> "promoRoutes";
            case "capacity.band1DeltaPct" -> "capacityBand1DeltaPct";
            case "capacity.band2DeltaPct" -> "capacityBand2DeltaPct";
            case "capacity.band3DeltaPct" -> "capacityBand3DeltaPct";
            case "capacity.floorPct" -> "capacityFloorPct";
            case "capacity.subsidyDays" -> "capacitySubsidyDays";
            case "capacity.applyTo.phone" -> "capacityApplyToPhone";
            case "capacity.applyTo.cloud-share" -> "capacityApplyToCloudShare";
            case "capacity.applyTo.pc-gpu" -> "capacityApplyToPcGpu";
            case "capacity.applyTo.stellarbox-s1" -> "capacityApplyToS1";
            case "capacity.applyTo.stellarbox-pro" -> "capacityApplyToPro";
            case "capacity.applyTo.stellarbox-pro-v2" -> "capacityApplyToProV2";
            case "capacity.applyTo.stellarrack-p1" -> "capacityApplyToRackP1";
            case "capacity.applyTo.stellarrack-p2" -> "capacityApplyToRackP2";
            case "enabled" -> "tradeinEnabled";
            case "ladder.cut1" -> "tradeinLadderCut1";
            case "ladder.cut2" -> "tradeinLadderCut2";
            case "ladder.cut3" -> "tradeinLadderCut3";
            case "ladder.cut4" -> "tradeinLadderCut4";
            case "ladder.credit1" -> "tradeinLadderCredit1";
            case "ladder.credit2" -> "tradeinLadderCredit2";
            case "ladder.credit3" -> "tradeinLadderCredit3";
            case "ladder.credit4" -> "tradeinLadderCredit4";
            case "ladder.credit5" -> "tradeinLadderCredit5";
            case "requireHigherPrice" -> "tradeinRequireHigherPrice";
            case "maxDevicesPerOrder" -> "tradeinMaxDevicesPerOrder";
            case "earlyAccess.enabled" -> "earlyAccessEnabled";
            case "earlyAccess.leadDays" -> "earlyAccessLeadDays";
            default -> normalized;
        };
        if (E3_RETIRED_CONFIG_KEYS.contains(normalized)) {
            if (!allowRetiredHintKey || !E3_RETIRED_HINT_KEYS.contains(normalized)) {
                throw new IllegalArgumentException("E3_CONFIG_KEY_RETIRED");
            }
        }
        if (!E3_CONFIG_KEYS.contains(normalized)
                && !(allowRetiredHintKey && E3_RETIRED_HINT_KEYS.contains(normalized))) {
            throw new IllegalArgumentException("Unsupported E3 config key");
        }
        return normalized;
    }

    private E3ConfigValue normalizeE3Value(String key, String raw) {
        if ("eligibility".equals(key)) {
            // BUG-522: 统一存稳定代码；PC 既有的六档中文值照旧接受，映射到同一代码。
            String code = ffdd.opsconsole.device.domain.TradeinEligibility.codeOf(normalizeText(raw));
            if (code == null) {
                throw new IllegalArgumentException("eligibility config is invalid");
            }
            return new E3ConfigValue(code, "STRING");
        }
        if ("promoRoutes".equals(key)) {
            String value = normalizeText(raw);
            if (!Set.of("/me/devices", "/me", "/store", "/earn", "全部页面").contains(value)) {
                throw new IllegalArgumentException("promo routes config is invalid");
            }
            return new E3ConfigValue(value, "STRING");
        }
        if (key.startsWith("capacityApplyTo") || Set.of(
                "tradeinEnabled", "tradeinRequireHigherPrice", "earlyAccessEnabled").contains(key)) {
            String value = normalizeText(raw).toLowerCase(Locale.ROOT);
            if (Set.of("true", "1", "on", "是").contains(value)) {
                return new E3ConfigValue("true", "BOOLEAN");
            }
            if (Set.of("false", "0", "off", "否").contains(value)) {
                return new E3ConfigValue("false", "BOOLEAN");
            }
            throw new IllegalArgumentException("boolean config is invalid");
        }
        BigDecimal value = parseDecimal(raw);
        if ("tradeinMaxDevicesPerOrder".equals(key) && value.compareTo(BigDecimal.ONE) != 0) {
            throw new IllegalArgumentException("E3_TRADEIN_SINGLE_DEVICE_ONLY");
        }
        if (key.startsWith("capacityBand") && key.endsWith("DeltaPct")) {
            if (value.compareTo(BigDecimal.valueOf(-100)) < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw new IllegalArgumentException("capacity delta config must be -100-100");
            }
            return numberConfig(value.setScale(2, RoundingMode.HALF_UP));
        }
        if ("capacityFloorPct".equals(key) || key.startsWith("tradeinLadderCut") || key.startsWith("tradeinLadderCredit")) {
            if (value.compareTo(BigDecimal.ZERO) < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw new IllegalArgumentException("percent config must be 0-100");
            }
            return numberConfig(value.setScale(2, RoundingMode.HALF_UP));
        }
        if (key.endsWith("Days") || key.endsWith("Seconds") || key.endsWith("Max") || key.endsWith("Months")
                || "stageEarlyEnd".equals(key) || "stageMidEnd".equals(key) || "cycleMonths".equals(key)
                || "inventorySoftMax".equals(key) || "promoMaxPerSession".equals(key) || key.startsWith("taskLock")
                || "tradeinMaxDevicesPerOrder".equals(key)) {
            if (value.compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("numeric config must be positive");
            }
            if (value.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("numeric config must be an integer");
            }
            return numberConfig(new BigDecimal(value.toBigIntegerExact()));
        }
        return numberConfig(value.setScale(4, RoundingMode.HALF_UP));
    }

    private void validateE3Invariants(Map<String, String> current, String changedKey, String changedValue) {
        Map<String, String> candidate = new LinkedHashMap<>(current);
        candidate.put(changedKey, changedValue);
        validateE3Candidate(candidate);
    }

    private void validateE3Candidate(Map<String, String> candidate) {
        if (candidate.keySet().stream().anyMatch(Set.of("stageEarlyEnd", "stageMidEnd", "cycleMonths")::contains)) {
            BigDecimal early = e3Decimal(candidate, "stageEarlyEnd", "3");
            BigDecimal mid = e3Decimal(candidate, "stageMidEnd", "8");
            BigDecimal cycle = e3Decimal(candidate, "cycleMonths", "12");
            if (!(early.compareTo(mid) < 0 && mid.compareTo(cycle) < 0)) {
                throw new IllegalArgumentException("capacity stages must satisfy early < mid < cycle");
            }
        }
        if (candidate.keySet().stream().anyMatch(key -> key.startsWith("tradeinLadderCut"))) {
            List<BigDecimal> cuts = List.of(
                    e3Decimal(candidate, "tradeinLadderCut1", "25"),
                    e3Decimal(candidate, "tradeinLadderCut2", "50"),
                    e3Decimal(candidate, "tradeinLadderCut3", "75"),
                    e3Decimal(candidate, "tradeinLadderCut4", "100"));
            for (int i = 1; i < cuts.size(); i++) {
                if (cuts.get(i - 1).compareTo(cuts.get(i)) >= 0) {
                    throw new IllegalArgumentException("trade-in ladder cuts must be strictly increasing");
                }
            }
        }
        if (candidate.keySet().stream().anyMatch(key -> key.startsWith("tradeinLadderCredit"))) {
            List<BigDecimal> credits = List.of(
                    e3Decimal(candidate, "tradeinLadderCredit1", "75"),
                    e3Decimal(candidate, "tradeinLadderCredit2", "60"),
                    e3Decimal(candidate, "tradeinLadderCredit3", "45"),
                    e3Decimal(candidate, "tradeinLadderCredit4", "30"),
                    e3Decimal(candidate, "tradeinLadderCredit5", "15"));
            for (int i = 1; i < credits.size(); i++) {
                if (credits.get(i - 1).compareTo(credits.get(i)) <= 0) {
                    throw new IllegalArgumentException("trade-in ladder credits must be strictly decreasing");
                }
            }
        }
    }

    private BigDecimal e3Decimal(Map<String, String> config, String key, String fallback) {
        return new BigDecimal(config.getOrDefault(key, fallback));
    }

    private E3ConfigValue numberConfig(BigDecimal value) {
        return new E3ConfigValue(value.stripTrailingZeros().toPlainString(), "NUMBER");
    }

    private BigDecimal parseDecimal(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("value is required");
        }
        try {
            return new BigDecimal(raw.trim().replace("%", "").replace(",", ""));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("value is invalid", ex);
        }
    }





    private String normalizeSkuId(String skuId, String name) {
        String candidate = StringUtils.hasText(skuId) ? skuId : name;
        String normalized = candidate == null ? "" : candidate.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        if (!StringUtils.hasText(normalized)) {
            throw new IllegalArgumentException("skuId is required");
        }
        requireHardwarePolicyKey(normalized);
        return normalized;
    }

    private void requireHardwarePolicyKey(String key) {
        if("phone".equalsIgnoreCase(key))throw new BizException(422,"SKU_PHONE_KEY_RESERVED");
    }

    public String hardwarePolicyTarget(String id) {
        String key=normalizeId(id);
        if(key.isEmpty())throw new BizException(422,"SKU_ID_REQUIRED");
        requireHardwarePolicyKey(key);
        return key;
    }

    private String normalizeId(String id) {
        return StringUtils.hasText(id) ? id.trim() : "";
    }

    private String normalizeSkuStatus(String status) {
        String normalized = status == null ? "pending" : status.trim().toLowerCase(Locale.ROOT);
        return SKU_STATUSES.contains(normalized) ? normalized : null;
    }

    private boolean validMediaAssetId(String assetId) {
        if (!StringUtils.hasText(assetId)) {
            return true;
        }
        String trimmed = assetId.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return trimmed.length() <= SKU_IMAGE_ASSET_ID_MAX_LENGTH
                && !lower.startsWith("http://")
                && !lower.startsWith("https://")
                && trimmed.indexOf('/') < 0
                && trimmed.indexOf('\\') < 0
                && trimmed.indexOf('\n') < 0
                && trimmed.indexOf('\r') < 0
                && trimmed.indexOf('\t') < 0;
    }

    private boolean validMediaObjectKey(String objectKey) {
        if (!StringUtils.hasText(objectKey)) {
            return true;
        }
        String trimmed = objectKey.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return trimmed.length() <= SKU_IMAGE_OBJECT_KEY_MAX_LENGTH
                && !trimmed.startsWith("/")
                && !trimmed.endsWith("/")
                && !lower.startsWith("http://")
                && !lower.startsWith("https://")
                && !lower.contains("..")
                && trimmed.indexOf('\\') < 0
                && trimmed.indexOf('\n') < 0
                && trimmed.indexOf('\r') < 0
                && trimmed.indexOf('\t') < 0;
    }

    private boolean validMediaPreviewUrl(String previewUrl) {
        if (!StringUtils.hasText(previewUrl)) {
            return true;
        }
        String trimmed = previewUrl.trim();
        return trimmed.length() <= SKU_IMAGE_PREVIEW_URL_MAX_LENGTH
                && trimmed.indexOf('\n') < 0
                && trimmed.indexOf('\r') < 0
                && trimmed.indexOf('\t') < 0;
    }

    private String normalizeReviewStatus(String status) {
        String normalized = status == null ? "published" : status.trim().toLowerCase(Locale.ROOT);
        return REVIEW_STATUSES.contains(normalized) ? normalized : null;
    }

    private String normalizeTaskStatus(String status) {
        String normalized = status == null ? "active" : status.trim().toLowerCase(Locale.ROOT);
        return TASK_STATUSES.contains(normalized) ? normalized : null;
    }

    private boolean allows(String value, Set<String> allowed) {
        return StringUtils.hasText(value) && allowed.contains(value.trim());
    }

    private String normalizeExact(String value) {
        return StringUtils.hasText(value) ? value.trim() : "";
    }

    private String normalizeOrderState(String state) {
        return StringUtils.hasText(state) ? state.trim().toLowerCase(Locale.ROOT) : "";
    }

    private String normalizeTradeinOperation(String operation) {
        String normalized = StringUtils.hasText(operation) ? operation.trim().toLowerCase(Locale.ROOT) : "";
        return TRADEIN_OPERATIONS.contains(normalized) ? normalized : null;
    }

    private int parsePositiveInt(String raw, int fallback) {
        if (!StringUtils.hasText(raw)) {
            return fallback;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim().replaceAll("[^0-9-]", "")));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private int parsePositiveOrNegativeInt(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("numeric config is required");
        }
        try {
            return Integer.parseInt(raw.trim().replace("M", ""));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("numeric config is invalid", ex);
        }
    }

    private String nextTaskId() {
        String base = "TK-" + clock.millis();
        String candidate = base;
        int i = 1;
        while (catalogRepository.findTask(candidate).isPresent()) {
            candidate = base + "-" + i++;
        }
        return candidate;
    }

    private String nextReviewId() {
        String base = "rv-" + clock.millis();
        String candidate = base;
        int i = 1;
        while (catalogRepository.findReview(candidate).isPresent()) {
            candidate = base + "-" + i++;
        }
        return candidate;
    }

    private String operator(String operator) {
        String fallback = StringUtils.hasText(operator) ? operator.trim() : "system";
        return AdminActorResolver.resolve(fallback);
    }

    private DeviceTaskView findE2TaskByClass(String taskClass) {
        DeviceTaskView canonical = catalogRepository.findTask(E2_CANONICAL_TASK_ID.get(taskClass)).orElse(null);
        if (isFormalTaskOfClass(canonical, taskClass)) {
            return canonical;
        }
        return catalogRepository.pageTasks(new DeviceTaskQueryRequest(
                        null, null, taskClass, 1L, E2TaskLifecycleImpact.PRICING_FALLBACK_LIMIT))
                .getRecords().stream()
                .filter(task -> isFormalTaskOfClass(task, taskClass))
                .findFirst().orElse(null);
    }

    static boolean isFormalTaskOfClass(DeviceTaskView task, String taskClass) {
        return task != null && task.simulation() == null && taskClass.equals(task.taskClass());
    }

    private BigDecimal e2AverageSeconds(String taskClass) {
        return switch (taskClass) {
            case "IG" -> BigDecimal.valueOf(18);
            case "VG" -> BigDecimal.valueOf(900);
            case "LL" -> BigDecimal.valueOf(12);
            case "FT" -> BigDecimal.valueOf(1800);
            case "EM" -> BigDecimal.valueOf(5);
            case "SP" -> BigDecimal.valueOf(30);
            default -> BigDecimal.valueOf(60);
        };
    }

    private List<Map<String, Object>> e2Teaser(List<Map<String, Object>> rows) {
        Map<String, Integer> deviceVram = new LinkedHashMap<>();
        deviceVram.put("cloud-share", 8);
        deviceVram.put("phone", 8);
        Map<String, Integer> vramBySeries = e2RepresentativeVramGb();
        Map.of("S1", "S1", "Pro", "PRO", "Rack", "RACK_P1").forEach((deviceClass, seriesCode) -> {
            Integer vram = vramBySeries.get(seriesCode);
            if (vram != null) deviceVram.put(deviceClass, vram);
        });
        List<Map<String, Object>> teaser = new ArrayList<>();
        deviceVram.forEach((deviceClass, vram) -> {
            List<String> locked = new ArrayList<>();
            BigDecimal dailyPotential = BigDecimal.ZERO;
            for (Map<String, Object> row : rows) {
                boolean enabled = Boolean.TRUE.equals(row.get("enabled"));
                int minVram = ((Number) row.get("minVRAM")).intValue();
                if (enabled && minVram > vram) {
                    locked.add(String.valueOf(row.get("taskClass")));
                    dailyPotential = dailyPotential.add((BigDecimal) row.get("dailyPotential"));
                }
            }
            teaser.add(detail("deviceClass", deviceClass, "vram", vram, "lockedTasks", locked,
                    "dailyPotential", dailyPotential.setScale(4, RoundingMode.HALF_UP)));
        });
        return teaser;
    }

    private Map<String, Integer> e2RepresentativeVramGb() {
        if (seriesRepresentatives == null) return Map.of();
        try {
            return seriesRepresentatives.currentVramGb();
        } catch (DataAccessException ex) {
            log.warn("E2 series representative samples unavailable: {}", ex.getClass().getSimpleName());
            return Map.of();
        }
    }

    static int parseVram(String raw) {
        if (!StringUtils.hasText(raw)) {
            return -1;
        }
        if (!raw.equals(raw.trim())) {
            return -1;
        }
        String normalized = raw.toUpperCase(Locale.ROOT);
        if (!normalized.matches("^(0|[1-9][0-9]{0,3})(GB)?$")) {
            return -1;
        }
        String digits = normalized.endsWith("GB")
                ? normalized.substring(0, normalized.length() - 2)
                : normalized;
        try {
            return Integer.parseInt(digits);
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    private BigDecimal parseDecimalOrNull(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String normalizeUpper(String raw) {
        return StringUtils.hasText(raw) ? raw.trim().toUpperCase(Locale.ROOT) : "";
    }

    private boolean isMonotonicPhoneTier(
            List<DevicePhoneTierRewardView> tiers,
            int changedTier,
            BigDecimal changedValue,
            Function<DevicePhoneTierRewardView, BigDecimal> getter) {
        BigDecimal previous = null;
        for (DevicePhoneTierRewardView row : tiers.stream()
                .sorted(java.util.Comparator.comparingInt(DevicePhoneTierRewardView::tier)).toList()) {
            BigDecimal current = row.tier() == changedTier ? changedValue : getter.apply(row);
            if (current == null || current.compareTo(BigDecimal.ZERO) <= 0
                    || (previous != null && current.compareTo(previous) < 0)) {
                return false;
            }
            previous = current;
        }
        return true;
    }

    private boolean validPositiveDecimal18x6(BigDecimal value) {
        if (value == null || value.signum() <= 0) return false;
        BigDecimal normalized = value.stripTrailingZeros();
        int scale = Math.max(0, normalized.scale());
        int integerDigits = normalized.precision() - normalized.scale();
        return scale <= 6 && integerDigits <= 12;
    }

    private boolean coverageBelowRedline() {
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        return coverage == null || !coverage.reliable() || coverage.coverageRatio() == null
                || coverage.redlinePct() == null
                || coverage.coverageRatio().compareTo(coverage.redlinePct()) < 0;
    }

    private boolean firstPublishedTargetListingBelowRedline(DeviceSkuView sku) {
        // An ordinary off-sale E1 draft has no published policy. Launch seeds already
        // carry one, so check coverage before their first successful listing.
        return sku.monthlyTargetUsdt() != null && sku.productTaskPolicyVersion() > 0
                && !auditTickets.hasApprovedSkuListing(sku.skuId()) && coverageBelowRedline();
    }

    static boolean e2TaskPricingAmplifiesFinancialOutflow(
            BigDecimal beforeMin,
            BigDecimal beforeMax,
            int beforeVram,
            boolean beforeEnabled,
            BigDecimal nextMin,
            BigDecimal nextMax,
            int nextVram,
            boolean nextEnabled) {
        return nextMin.compareTo(beforeMin) > 0
                || nextMax.compareTo(beforeMax) > 0
                || nextVram < beforeVram
                || (!beforeEnabled && nextEnabled);
    }

    private boolean e3AmplifiesFinancialOutflow(
            Map<String, String> before,
            Map<String, String> candidate,
            Set<String> changedKeys) {
        Set<String> higherMeansMoreOutflow = Set.of(
                "capacityBand1DeltaPct", "capacityBand2DeltaPct", "capacityBand3DeltaPct",
                "capacityFloorPct",
                "promoMult", "promoMaxPerSession", "tradeinMaxDevicesPerOrder");
        Set<String> lowerMeansMoreOutflow = Set.of(
                "promoCooldownDays", "promoDelaySeconds", "promoMinAgeDays");
        Set<String> enablingMeansMoreOutflow = Set.of(
                "tradeinEnabled");
        for (String key : changedKeys) {
            if (higherMeansMoreOutflow.contains(key)
                    && e3Decimal(candidate, key, "0").compareTo(e3Decimal(before, key, "0")) > 0) {
                return true;
            }
            if (lowerMeansMoreOutflow.contains(key)
                    && e3Decimal(candidate, key, "0").compareTo(e3Decimal(before, key, "0")) < 0) {
                return true;
            }
            if (enablingMeansMoreOutflow.contains(key)
                    && !Boolean.parseBoolean(before.getOrDefault(key, "false"))
                    && Boolean.parseBoolean(candidate.getOrDefault(key, "false"))) {
                return true;
            }
            if ("tradeinRequireHigherPrice".equals(key)
                    && Boolean.parseBoolean(before.getOrDefault(key, "true"))
                    && !Boolean.parseBoolean(candidate.getOrDefault(key, "true"))) {
                return true;
            }
            if ("eligibility".equals(key)
                    && e3EligibilityRank(candidate.get(key)) < e3EligibilityRank(before.get(key))) {
                return true;
            }
            if ("promoRoutes".equals(key)
                    && !"全部页面".equals(before.get(key))
                    && "全部页面".equals(candidate.get(key))) {
                return true;
            }
        }
        if (changedKeys.stream().anyMatch(Set.of("stageEarlyEnd", "stageMidEnd")::contains)
                && E3CapacityCurve.amplifiesAtAnyFutureMonth(before, candidate)) {
            return true;
        }
        Set<String> participationKeys = Set.of(
                "capacityApplyToPhone", "capacityApplyToCloudShare", "capacityApplyToPcGpu",
                "capacityApplyToS1", "capacityApplyToPro", "capacityApplyToProV2",
                "capacityApplyToRackP1", "capacityApplyToRackP2");
        if (changedKeys.stream().anyMatch(key -> participationKeys.contains(key)
                || key.startsWith("capacityBand") || "capacityFloorPct".equals(key)
                || "stageEarlyEnd".equals(key) || "stageMidEnd".equals(key))) {
            for (String key : participationKeys) {
                boolean beforeParticipates = Boolean.parseBoolean(before.getOrDefault(key, "false"));
                boolean candidateParticipates = Boolean.parseBoolean(candidate.getOrDefault(key, "false"));
                if (E3CapacityCurve.participationChangeAmplifies(
                        before, candidate, beforeParticipates, candidateParticipates)) {
                    return true;
                }
            }
        }
        if (changedKeys.stream().anyMatch(key -> key.startsWith("tradeinLadderCut")
                || key.startsWith("tradeinLadderCredit"))
                && e3TradeinLadderAmplifies(before, candidate)) {
            return true;
        }
        return false;
    }

    private boolean e3TradeinLadderAmplifies(
            Map<String, String> before, Map<String, String> candidate) {
        java.util.SortedSet<BigDecimal> boundaries = new java.util.TreeSet<>();
        boundaries.add(BigDecimal.ZERO);
        boundaries.add(BigDecimal.valueOf(101));
        for (int i = 1; i <= 4; i++) {
            boundaries.add(e3Decimal(before, "tradeinLadderCut" + i, String.valueOf(i * 25)));
            boundaries.add(e3Decimal(candidate, "tradeinLadderCut" + i, String.valueOf(i * 25)));
        }
        List<BigDecimal> ordered = List.copyOf(boundaries);
        java.util.SortedSet<BigDecimal> probes = new java.util.TreeSet<>(boundaries);
        for (int i = 1; i < ordered.size(); i++) {
            probes.add(ordered.get(i - 1).add(ordered.get(i))
                    .divide(BigDecimal.valueOf(2), 6, RoundingMode.HALF_UP));
        }
        return probes.stream().anyMatch(ratio ->
                e3TradeinCredit(candidate, ratio).compareTo(e3TradeinCredit(before, ratio)) > 0);
    }

    private BigDecimal e3TradeinCredit(Map<String, String> config, BigDecimal ratio) {
        for (int i = 1; i <= 4; i++) {
            BigDecimal cut = e3Decimal(config, "tradeinLadderCut" + i, String.valueOf(i * 25));
            // FEAT-DEV02 defines left-closed/right-open bands:
            // [0, cut1), [cut1, cut2) ... [cut4, +inf).
            if (ratio.compareTo(cut) < 0) {
                return e3Decimal(config, "tradeinLadderCredit" + i, String.valueOf(90 - i * 15));
            }
        }
        return e3Decimal(config, "tradeinLadderCredit5", "15");
    }

    /** BUG-522: 资格档位排序；稳定代码与历史中文值同一口径，全部用户=0（任何用户都够资格）。 */
    private int e3EligibilityRank(String value) {
        String code = ffdd.opsconsole.device.domain.TradeinEligibility.codeOf(value);
        if (code == null) return 0;
        if (ffdd.opsconsole.device.domain.TradeinEligibility.ALL.equals(code)) return 0;
        return ffdd.opsconsole.device.domain.TradeinEligibility.minLevelOf(code);
    }

    /** BUG-522: 资格档位在审计/事件里回显既有中文名；其它键原样。 */
    private static Map<String, String> displayE3Values(Map<String, String> values) {
        Map<String, String> display = new LinkedHashMap<>(values);
        display.computeIfPresent("eligibility",
                (key, value) -> ffdd.opsconsole.device.domain.TradeinEligibility.labelOf(value));
        return display;
    }

    private void recordE3ConfigChange(
            String aggregateId,
            Map<String, String> before,
            Map<String, String> after,
            String trustedOperator,
            String reason,
            String idempotencyKey,
            String source) {
        LocalDateTime effectiveAt = LocalDateTime.now(clock);
        // BUG-522: 审计与事件里沿用既有中文档位名，运营核对不受存储代码影响。
        Map<String, String> beforeDisplay = displayE3Values(before);
        Map<String, String> afterDisplay = displayE3Values(after);
        Map<String, Object> payload = detail(
                "keys", List.copyOf(after.keySet()),
                "before", beforeDisplay,
                "after", afterDisplay,
                "effective_at", effectiveAt.toString(),
                "operator", trustedOperator,
                "reason", reason,
                "source", source,
                "ts", clock.millis());
        outboxService.publish("E3_CONFIG", aggregateId, "admin.tradein_config_changed", payload);
        auditRequired("admin.tradein_config_changed", "DEVICE_E3_CONFIG", aggregateId, trustedOperator,
                detail("keys", List.copyOf(after.keySet()), "before", beforeDisplay,
                        "after", afterDisplay, "effectiveAt", effectiveAt,
                        "reason", reason, "source", source, "idempotencyKey", idempotencyKey.trim()));
    }

    private void recordE2TaskPricingChange(E2TaskPricingChange change, LocalDateTime effectiveAt,
            E2TaskPricingUpdateRequest request, String idempotencyKey) {
        long timestamp = clock.millis();
        change.after().forEach((field, value) -> outboxService.publish(
                "E2_TASK_PRICING", change.taskClass(), "admin.task_pricing_changed", detail(
                        "taskClass", change.taskClass(), "field", field, "before", change.before().get(field), "after", value,
                        "effective_at", effectiveAt.toString(), "operator", request.operator(),
                        "reason", request.reason(), "ts", timestamp)));
        String field = change.after().size() == 1 ? change.after().keySet().iterator().next() : null;
        auditRequired("admin.task_pricing_changed", "E2_TASK_PRICING", change.taskClass(), request.operator(),
                detail("taskClass", change.taskClass(), "field", field,
                        "before", field == null ? change.before() : change.before().get(field),
                        "after", field == null ? change.after() : change.after().get(field),
                        "effectiveAt", effectiveAt, "reason", request.reason(), "idempotencyKey", idempotencyKey.trim(),
                        "operationId", A2ReplayContext.operationId()));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> deviceIdempotent(
            String scope, String idempotencyKey, String resourceId, Object request, Supplier<ApiResult<T>> action) {
        if (scope.startsWith("E4_")) {
            var original = catalogRepository.findOrder(resourceId).orElse(null);
            return (ApiResult<T>) (ApiResult) idempotencyService.executeBoundTargets(
                    scope, idempotencyKey.trim(), e1RequestHash(scope, resourceId, request), ApiResult.class, "device_e4_read",
                    List.of(new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                            scope, "E4", "device_order", original == null ? resourceId : original.orderNo())), (Supplier) action);
        }
        if (scope.startsWith("E5_DEVICE_BATCH_")) {
            return (ApiResult<T>) (ApiResult) idempotencyService.executeBoundTargets(
                    scope, idempotencyKey.trim(), e1RequestHash(scope, resourceId, request), ApiResult.class, "device_e5_read",
                    List.of(new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                            scope, "E5", "user_device_batch", resourceId)), (Supplier) action);
        }
        return (ApiResult<T>) (ApiResult) idempotencyService.execute(
                scope,
                idempotencyKey.trim(),
                e1RequestHash(scope, resourceId, request),
                ApiResult.class,
                (Supplier) action);
    }

    private <T> ApiResult<T> e1Idempotent(
            String scope, String idempotencyKey, String resourceId, Object request, Supplier<ApiResult<T>> action) {
        return e1IdempotentHashed(scope, idempotencyKey,
                e1RequestHashCompatible(scope, idempotencyKey, resourceId, request), action);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private <T> ApiResult<T> e1IdempotentHashed(
            String scope, String idempotencyKey, String requestHash, Supplier<ApiResult<T>> action) {
        return (ApiResult<T>) (ApiResult) idempotencyService.execute(
                scope, idempotencyKey.trim(), requestHash, ApiResult.class, (Supplier) action);
    }

    private record SkuWriteReplay(String requestHash, ApiResult<DeviceSkuView> response) {}

    @SuppressWarnings("unchecked")
    private SkuWriteReplay skuWriteReplay(String scope, String key, String skuId,
            DeviceSkuUpsertRequest request, String revision, String catalogCode) {
        // The wrapper distinguishes raw hashes from old normalized hashes and preserves actor binding.
        var body = detail("rawRequest", request, "operator", operator(request == null ? null : request.operator()),
                "expectedUpdatedAt", revision);
        if (catalogCode != null) body.put("catalogSeriesCode", catalogCode);
        String requestHash = e1RequestHashStructured(scope, skuId, body);
        var active = idempotencyService.activeRequest(scope, key);
        if (active == null) {
            return new SkuWriteReplay(requestHash, null);
        }
        String storedHash = active.requestHash();
        if (!storedHash.equals(requestHash) && (catalogCode != null || !matchesLegacySkuHash(scope, skuId, request, revision, active))) {
            throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        if (!active.hasReceipt()) {
            return new SkuWriteReplay(storedHash, null);
        }
        var recovery = idempotencyService.recoveryResult(scope, key, storedHash, ApiResult.class);
        if (recovery.response() == null) {
            throw new BizException(500, "IDEMPOTENCY_RESPONSE_DESERIALIZE_FAILED");
        }
        return new SkuWriteReplay(storedHash, recovery.response());
    }

    private boolean matchesLegacySkuHash(String scope, String skuId, DeviceSkuUpsertRequest request,
            String revision, AdminIdempotencyService.ActiveRequest active) {
        if (request == null || request.createRequestId() != null || request.displaySoldBase() != null || request.liveActivityVisible() != null
                || request.storeSortOrder() != null || inventoryMode(request.inventoryMode()) == null) return false;
        boolean share = "Share".equals(normalizeExact(request.tier()));
        String phase = share ? "" : normalizeText(request.unlockPhase());
        if (matchesLegacySkuHash(scope, skuId, request, revision, phase, active.requestHash())) return true;
        if (!StringUtils.hasText(phase)) return false;
        for (String historicalId : auditLogService.findE1PhaseIdsByHistoricalLabel(phase, active.updatedAt())) {
            if (matchesLegacySkuHash(scope, skuId, request, revision, historicalId, active.requestHash())) return true;
        }
        return false;
    }

    private boolean matchesLegacySkuHash(String scope, String skuId, DeviceSkuUpsertRequest request,
            String revision, String phaseId, String storedHash) {
        DeviceSkuUpsertRequest normalized = skuRequestWithPhaseId(request, 0L, phaseId);
        // Restore the tail of the old record representation for pre-JSON fingerprints.
        String suffix = normalized.taglineTranslations() == null ? ", taglineTranslations=null" : "";
        suffix += ", displaySoldBase=null, liveActivityVisible=null, storeSortOrder=null, createRequestId=null]";
        String legacy = normalized.toString();
        legacy = legacy.substring(0, legacy.length() - suffix.length()) + "]";
        if (revision == null) {
            return storedHash.equals(e1RequestHashStructured(scope, skuId, normalized))
                    || storedHash.equals(e1Hash(scope, skuId, legacy));
        }
        var fingerprint = detail("expectedUpdatedAt", revision, "request", normalized);
        // Earlier edit hashes used Map.of, which could emit either order.
        var reverse = detail("request", normalized, "expectedUpdatedAt", revision);
        return storedHash.equals(e1RequestHashStructured(scope, skuId, fingerprint))
                || storedHash.equals(e1Hash(scope, skuId, detail("expectedUpdatedAt", revision, "request", legacy).toString()))
                || storedHash.equals(e1RequestHashStructured(scope, skuId, reverse))
                || storedHash.equals(e1Hash(scope, skuId, detail("request", legacy, "expectedUpdatedAt", revision).toString()));
    }

    /** Chooses the legacy hash when a receipt for that key already exists, otherwise uses a structured JSON hash. */
    private String e1RequestHashCompatible(String scope, String idempotencyKey, String resourceId, Object request) {
        String legacyHash = e1RequestHash(scope, resourceId, request);
        var legacyStatus = idempotencyService.recoveryStatus(scope, idempotencyKey, legacyHash);
        if (legacyStatus != AdminIdempotencyService.RecoveryStatus.NOT_FOUND
                && legacyStatus != AdminIdempotencyService.RecoveryStatus.MISMATCH) {
            return legacyHash;
        }
        return e1RequestHashStructured(scope, resourceId, request);
    }

    private String e1RequestHashStructured(String scope, String resourceId, Object request) {
        String payload;
        try {
            payload = E1_AUDIT_JSON.writeValueAsString(request);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            payload = String.valueOf(request);
        }
        if (containsSkuWithNullTranslations(request)) {
            // Receipts created before B70 have no such property; rebuild only the
            // compatibility payload and leave new-field hashes untouched.
            payload = payload.replace(",\"taglineTranslations\":null", "");
        }
        return e1Hash(scope, resourceId, payload);
    }

    private String e1RequestHash(String scope, String resourceId, Object request) {
        String payload=String.valueOf(request);
        if (request instanceof DeviceOrderActionRequest order && order.refundAmountUsdt() == null) {
            // Tickets/receipts created before B37 must retain their original hash when amount is omitted.
            payload = payload.substring(0, payload.length() - ", refundAmountUsdt=null]".length()) + "]";
        }
        if (request instanceof E2TaskPricingUpdateRequest pricing && pricing.expectedRevision() == null) {
            // The existing PUT receipt must remain recoverable when older clients omit the new revision.
            payload = payload.substring(0, payload.length() - ", expectedRevision=null]".length()) + "]";
        }
        return e1Hash(scope, resourceId, payload);
    }

    private static boolean containsSkuWithNullTranslations(Object value) {
        if (value instanceof DeviceSkuUpsertRequest sku) return sku.taglineTranslations() == null;
        if (value instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(OpsDeviceService::containsSkuWithNullTranslations);
        }
        if (value instanceof Iterable<?> values) {
            for (Object item : values) if (containsSkuWithNullTranslations(item)) return true;
        }
        return false;
    }

    private String e1Hash(String scope, String resourceId, String payload) {
        String canonical = scope + "\n" + normalizeText(resourceId) + "\n" + payload;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void auditRequired(
            String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(operator(operator))
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private void audit(String action, String resourceType, String resourceId, String operator, Map<String, Object> detail) {
        auditLogService.record(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .bizNo(resourceId)
                .actorType("ADMIN")
                .actorUsername(operator(operator))
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    private Map<String, Object> detail(Object... values) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < values.length; i += 2) {
            if (values[i] != null) {
                detail.put(String.valueOf(values[i]), values[i + 1]);
            }
        }
        return detail;
    }

    private record E3ConfigValue(String value, String valueType) {
    }

    // ===== A2 命令模式回放(批 6 E 域,复用批 0-5 AuditReplayable 框架) =====

    @Override
    public String domain() {
        return "E";
    }

    public record E1ReleaseProposalReview(AuditLockTarget target, String objectId, String action,
            String before, String after, String operationType, boolean amplifies) {
        public E1ReleaseProposalReview {
            before = boundedReleaseReviewText(before);
            after = boundedReleaseReviewText(after);
        }
    }

    public E1ReleaseProposalReview e1ReleaseProposalReview(AuditReplayCommand command) {
        Map<String, Object> params = command.params() == null ? Map.of() : command.params();
        boolean canReadE1 = hasAuthority("device_e1_read");
        return switch (command.op()) {
            case "e1_phase_create", "e1_phase_patch", "e1_phase_archive" -> {
                boolean create = "e1_phase_create".equals(command.op());
                boolean archive = "e1_phase_archive".equals(command.op());
                String label = str(params, "label");
                String phaseId = str(params, "phaseId");
                String targetId;
                try {
                    targetId = create ? normalizePhaseLabel(label) : matchConfiguredE1PhaseId(phaseId, true);
                } catch (IllegalArgumentException invalid) {
                    throw new BizException(422, invalid.getMessage());
                }
                if (targetId.isEmpty()) throw new BizException(404, "E1_PHASE_NOT_FOUND");
                if (!create && !targetId.equals(phaseId)) throw new BizException(403, "A2_BUSINESS_CONTEXT_MISMATCH");
                String before = "当前值需商品管理读取权限查看";
                if (canReadE1) {
                    var current = create ? catalogRepository.findPhaseByLabel(E1_PHASE_SCOPE, targetId)
                            : catalogRepository.findPhase(E1_PHASE_SCOPE, targetId);
                    before = current.map(phase -> releaseProposalSummary(phaseSnapshot(phase),
                            "status", "sortOrder", "label", "meta", "skus")).orElse("未创建");
                }
                String after = archive ? "已归档" : e1PhaseProposalAfter(params, create);
                yield new E1ReleaseProposalReview(new AuditLockTarget("E", "device_phase", targetId), targetId,
                        create ? "新建生命周期阶段" : archive ? "归档生命周期阶段" : "更新生命周期阶段",
                        before, after, archive ? "sos" : "param", false);
            }
            case "e1_gate_create", "e1_gate_patch", "e1_gate_archive", "e1_gate_field" -> {
                boolean create = "e1_gate_create".equals(command.op());
                boolean archive = "e1_gate_archive".equals(command.op());
                boolean field = "e1_gate_field".equals(command.op());
                String[] gateField = field ? normalizeE1GateKey(str(params, "key")) : null;
                String skuId = field ? gateField[0] : normalizeGenerationId(str(params, "skuId"));
                if (skuId.isEmpty()) throw new BizException(422, "E1_GATE_SKU_ID_INVALID");
                String before = "当前值需商品管理读取权限查看";
                if (canReadE1) {
                    var current = catalogRepository.findGenerationGate(skuId);
                    before = current.map(gate -> field ? gateField[1] + " = " + generationGateFieldValue(gate, gateField[1])
                            : releaseProposalSummary(generationGateSnapshot(gate), "forceUnlock", "eligibility", "phase",
                                    "releaseMonth", "phaseOffset", "status", "name")).orElse("未创建");
                }
                String after;
                if (archive) {
                    after = "已归档";
                } else if (field) {
                    String value = str(params, "value");
                    String normalized = "phase".equals(gateField[1]) ? e1GateProposalPhase(value)
                            : normalizeE1GateValue(gateField[1], value);
                    after = gateField[1] + " = " + normalized;
                } else {
                    after = e1GateProposalAfter(params, create);
                }
                boolean amplifies = !archive && (field
                        ? "forceUnlock".equals(gateField[1]) && Boolean.TRUE.equals(boolVal(params, "value"))
                        : Boolean.TRUE.equals(boolVal(params, "forceUnlock")));
                String action = switch (command.op()) {
                    case "e1_gate_create" -> "新建上架门";
                    case "e1_gate_patch" -> "更新上架门";
                    case "e1_gate_archive" -> "归档上架门";
                    default -> "调整上架门字段";
                };
                yield new E1ReleaseProposalReview(new AuditLockTarget("E", "device_generation_gate", skuId), skuId,
                        action, before, after, archive ? "sos" : "param", amplifies);
            }
            case "e1_bundle_discount" -> {
                DeviceBundleDiscountUpdateRequest proposed = bundleDiscountRequest(params, null, null);
                validateBundleDiscount(proposed);
                String before = "当前值需商品管理读取权限查看";
                if (canReadE1) {
                    var current = e1BundleDiscount().getData();
                    before = "版本 " + current.get("version") + " · " + bundleReleaseReviewText(current);
                }
                yield new E1ReleaseProposalReview(new AuditLockTarget("E", "store_bundle_discount", "canonical"),
                        "App 组合购阶梯折扣", "调整 App 组合购阶梯折扣", before,
                        bundleReleaseReviewText(params), "fund", true);
            }
            case "e1_early_access_update" -> {
                String before = "当前值需 E3 读取权限查看";
                if (hasAuthority("device_e3_read")) {
                    before = releaseProposalSummary(deviceRepository.e3Config(), "earlyAccessEnabled", "earlyAccessLeadDays");
                    if (before.isEmpty()) before = "尚未配置";
                }
                yield new E1ReleaseProposalReview(new AuditLockTarget("E", "device_release_early_access", "trade-in"),
                        "置换侧抢先购", "调整置换侧抢先购", before, releaseProposalSummary(
                                detail("enabled", boolVal(params, "enabled"), "leadDays", intVal(params, "leadDays")),
                                "enabled", "leadDays"), "param", false);
            }
            default -> throw new IllegalArgumentException("Not an E1 release proposal");
        };
    }

    private String e1PhaseProposalAfter(Map<String, Object> params, boolean create) {
        String label = str(params, "label");
        String status = str(params, "status");
        return releaseProposalSummary(detail("label", StringUtils.hasText(label) ? label : null,
                "sortOrder", intVal(params, "sortOrder"), "status", create || status != null ? normalizePhaseStatus(status) : null,
                "meta", str(params, "meta"), "skus", str(params, "skus")), "label", "sortOrder", "status", "meta", "skus");
    }

    private String e1GateProposalAfter(Map<String, Object> params, boolean create) {
        String phase = str(params, "phase");
        String status = str(params, "status");
        String name = str(params, "name");
        Boolean forceUnlock = boolVal(params, "forceUnlock");
        Boolean eligibility = boolVal(params, "eligibility");
        Integer offset = intVal(params, "phaseOffset");
        return releaseProposalSummary(detail("forceUnlock", create ? Boolean.valueOf(Boolean.TRUE.equals(forceUnlock)) : forceUnlock,
                "eligibility", create ? Boolean.valueOf(Boolean.TRUE.equals(eligibility)) : eligibility,
                "phase", phase == null ? null : e1GateProposalPhase(phase), "releaseMonth", intVal(params, "releaseMonth"),
                "phaseOffset", create && offset == null ? Integer.valueOf(0) : offset,
                "status", create || status != null ? normalizeGenerationGateStatus(status) : null,
                "name", StringUtils.hasText(name) ? name : null),
                "forceUnlock", "eligibility", "phase", "releaseMonth", "phaseOffset", "status", "name");
    }

    private String e1GateProposalPhase(String phase) {
        String phaseId = normalizeE1Phase(phase);
        if (!phaseId.equals(normalizeText(phase))) {
            throw new IllegalArgumentException("E1_GATE_PHASE_INVALID");
        }
        return phaseId;
    }

    private static String bundleReleaseReviewText(Map<String, Object> params) {
        return "2 件 " + decimal(params, "twoItemsPct").stripTrailingZeros().toPlainString()
                + "% · 3 件 " + decimal(params, "threeItemsPct").stripTrailingZeros().toPlainString()
                + "% · 4+ 件 " + decimal(params, "fourPlusItemsPct").stripTrailingZeros().toPlainString() + "%";
    }

    private static String releaseProposalSummary(Map<String, ?> params, String... fields) {
        return java.util.Arrays.stream(fields).filter(key -> params.get(key) != null)
                .map(key -> key + " = " + params.get(key).toString().trim()).collect(java.util.stream.Collectors.joining(" · "));
    }

    private static String boundedReleaseReviewText(String summary) {
        return summary.codePointCount(0, summary.length()) <= 128 ? summary
                : summary.substring(0, summary.offsetByCodePoints(0, 127)) + "…";
    }

    @Override
    public ApiResult<Void> validateReplayPermission(AuditReplayCommand cmd) {
        Map<String, Object> params = cmd.params() == null ? Map.of() : cmd.params();
        if ("e3_restore".equals(cmd.op()) && !hasAuthority("device_e5_write")) {
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e5_write");
        }
        if ("e6_compute_config".equals(cmd.op())) {
            String key = str(params, "paramKey");
            if (!key.startsWith(PhoneReplacementPolicyPublicationService.PREFIX) && !ComputeConfigRegistry.isComputeParamKey(key))
                return ApiResult.fail(422, "COMPUTE_PARAM_KEY_INVALID");
        }
        if ("e6_compute_config_batch".equals(cmd.op()) && params.get("values") instanceof Map<?, ?> values
                && values.keySet().stream().anyMatch(key -> key instanceof String name && ComputeConfigRegistry.isCoefficientParamKey(name)))
            return ApiResult.fail(422, "COMPUTE_PARAM_KEY_INVALID");
        boolean beforeForceUnlock;
        boolean forceUnlock;
        if ("e1_gate_create".equals(cmd.op())) {
            forceUnlock = Boolean.TRUE.equals(boolVal(params, "forceUnlock"));
            var existing = catalogRepository.findGenerationGate(normalizeGenerationId(str(params, "skuId"))).orElse(null);
            beforeForceUnlock = clearsArchivedForceUnlock(existing, forceUnlock);
        } else if ("e1_gate_patch".equals(cmd.op())) {
            var gate = catalogRepository.findGenerationGate(normalizeId(str(params, "skuId"))).orElse(null);
            if (gate == null) return ApiResult.fail(404, "E1_GATE_NOT_FOUND");
            beforeForceUnlock = Boolean.TRUE.equals(gate.forceUnlock());
            Boolean requested = boolVal(params, "forceUnlock");
            forceUnlock = requested == null ? beforeForceUnlock : requested;
        } else if ("e1_gate_field".equals(cmd.op())) {
            String[] key;
            String value;
            try {
                key = normalizeE1GateKey(str(params, "key"));
                value = normalizeE1GateValue(key[1], str(params, "value"));
            } catch (IllegalArgumentException invalid) {
                return ApiResult.fail(422, invalid.getMessage());
            }
            var gate = catalogRepository.findGenerationGate(key[0]).orElse(null);
            if (gate == null) return ApiResult.fail(404, "E1_GATE_NOT_FOUND");
            beforeForceUnlock = Boolean.TRUE.equals(gate.forceUnlock());
            forceUnlock = "forceUnlock".equals(key[1]) ? Boolean.parseBoolean(value) : beforeForceUnlock;
        } else return ApiResult.ok();
        var permission = requireE1ForceUnlockPermission(beforeForceUnlock, forceUnlock);
        return permission == null ? ApiResult.ok() : ApiResult.fail(permission.getCode(), permission.getMessage());
    }

    @Override
    public ApiResult<?> replay(AuditReplayCommand cmd, AuditReplayContext ctx) {
        // replay 本身不带 @Transactional（与 G 域 replay 一致）：A2 命令经
        // AdminIdempotencyService.execute() 的 @Transactional(REQUIRED) 包裹，回放、票据、锁与审计同事务。
        Map<String, Object> p = cmd.params() == null ? Map.of() : cmd.params();
        String operator = ctx.operator();
        String reason = ctx.reason();
        String idem = ctx.idempotencyKey();
        switch (cmd.op()) {
            case "e1_legacy_unknown_zero_credit_cancel" -> {
                if (legacyUnknownZeroCredit==null) return ApiResult.fail(503,"LEGACY_UNKNOWN_RESOLUTION_UNAVAILABLE");
                return ApiResult.ok(legacyUnknownZeroCredit.approve(LegacyUnknownZeroCreditService.command(p)));
            }
            case "e1_bundle_discount" -> {
                return updateE1BundleDiscount(idem, bundleDiscountRequest(p, reason, operator));
            }
            case "e1_phone_task_policy" -> {
                return updatePhoneTaskPolicy(idem,new ffdd.opsconsole.device.dto.PhoneTaskPolicyUpdateRequest(
                        poolCodesParam(p),strictPolicyVersion(p.get("expectedVersion")),reason,operator));
            }
            case "e6_phone_calibration" -> {
                if (!A2ReplayContext.isReplaying()) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
                ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.Proposal proposal;
                try {
                    proposal = E1_AUDIT_JSON.convertValue(p,
                            ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.Proposal.class);
                } catch (IllegalArgumentException invalid) {
                    return ApiResult.fail(422, "PHONE_CALIBRATION_POLICY_INVALID");
                }
                ApiResult<Map<String, Object>> guard = requireCommand(idem, reason);
                if (guard != null) return guard;
                return deviceIdempotent("E6_PHONE_CALIBRATION", idem, "phone-calibration", proposal, () -> {
                    var config = new ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService(configFacade, clock);
                    var before = config.read();
                    var candidate = config.candidate(proposal, before);
                    if (config.amplifies(before, candidate, calibrationMapper.activeTiers()) && coverageBelowRedline())
                        return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(),
                            OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
                    var after = config.publish(proposal);
                    auditRequired("phone.calibration_policy_published", "PHONE_CALIBRATION_POLICY", "phone-calibration",
                            operator, detail("before", before, "after", after, "reason", reason, "idempotencyKey", idem));
                    outboxService.publish("E6_COMPUTE_CONFIG", "phone-calibration",
                            "compute.config_changed", detail("param_key", ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.KEY,
                                    "before", before, "after", after, "operator", operator, "reason", reason));
                    return ApiResult.ok(after);
                });
            }
            case "e1_sku_create" -> {
                return createSku(idem, buildSkuUpsertRequest(p, reason, operator), str(p, "catalogSeriesCode"));
            }
            case "e1_sku_update" -> {
                return updateSku(str(p, "skuId"), str(p, "expectedUpdatedAt"), idem,
                        buildSkuUpsertRequest(p, reason, operator), str(p, "catalogSeriesCode"));
            }
            case "e1_sku_status" -> {
                DeviceSkuStatusRequest req = new DeviceSkuStatusRequest(str(p, "status"), reason, operator);
                return updateSkuStatus(str(p, "skuId"), str(p, "expectedUpdatedAt"), idem, req);
            }
            case "e1_sku_delete" -> {
                // deleteSku 复用 DeviceSkuStatusRequest(仅消费 reason/operator,status 不读)
                DeviceSkuStatusRequest req = new DeviceSkuStatusRequest(str(p, "status"), reason, operator);
                return deleteSku(str(p, "skuId"), str(p, "expectedUpdatedAt"), idem, req);
            }
            case "e1_review_create" -> {
                DeviceReviewUpsertRequest req = new DeviceReviewUpsertRequest(
                        str(p, "skuId"), str(p, "author"), intVal(p, "rating"), str(p, "content"),
                        str(p, "dateText"), str(p, "status"), reason, operator);
                return createReview(idem, req);
            }
            case "e1_review_update" -> {
                DeviceReviewUpsertRequest req = new DeviceReviewUpsertRequest(
                        str(p, "skuId"), str(p, "author"), intVal(p, "rating"), str(p, "content"),
                        str(p, "dateText"), str(p, "status"), reason, operator);
                return updateReview(str(p, "reviewId"), idem, req);
            }
            case "e1_review_status" -> {
                DeviceReviewStatusRequest req = new DeviceReviewStatusRequest(str(p, "status"), reason, operator);
                return updateReviewStatus(str(p, "reviewId"), idem, req);
            }
            case "e1_review_delete" -> {
                // deleteReview 复用 DeviceReviewStatusRequest(仅消费 reason/operator,status 不读)
                DeviceReviewStatusRequest req = new DeviceReviewStatusRequest(str(p, "status"), reason, operator);
                return deleteReview(str(p, "reviewId"), idem, req);
            }
            case "e1_phase_create" -> {
                DevicePhaseUpsertRequest req = buildPhaseUpsertRequest(p, reason, operator);
                return createE1Phase(idem, req);
            }
            case "e1_phase_patch" -> {
                DevicePhaseUpsertRequest req = buildPhaseUpsertRequest(p, reason, operator);
                return patchE1Phase(str(p, "phaseId"), idem, req);
            }
            case "e1_phase_archive" -> {
                DevicePhaseArchiveRequest req = new DevicePhaseArchiveRequest(reason, operator);
                return archiveE1Phase(str(p, "phaseId"), idem, req);
            }
            case "e1_gate_create" -> {
                DeviceGenerationGateUpsertRequest req = new DeviceGenerationGateUpsertRequest(
                        str(p, "skuId"), str(p, "name"), intVal(p, "releaseMonth"), str(p, "phase"),
                        boolVal(p, "eligibility"), intVal(p, "phaseOffset"),
                        boolVal(p, "forceUnlock"), str(p, "status"), reason, operator);
                return createE1GenerationGate(idem, req);
            }
            case "e1_gate_patch" -> {
                DeviceGenerationGatePatchRequest req = new DeviceGenerationGatePatchRequest(
                        str(p, "name"), intVal(p, "releaseMonth"), str(p, "phase"),
                        boolVal(p, "eligibility"), intVal(p, "phaseOffset"), boolVal(p, "forceUnlock"),
                        str(p, "status"), reason, operator);
                return patchE1GenerationGate(str(p, "skuId"), idem, req);
            }
            case "e1_gate_archive" -> {
                DeviceGenerationGateArchiveRequest req = new DeviceGenerationGateArchiveRequest(reason, operator);
                return archiveE1GenerationGate(str(p, "skuId"), idem, req);
            }
            case "e1_gate_field" -> {
                // updateE1GenerationGate 复用 E3ConfigUpdateRequest(key,value,reason,operator)
                E3ConfigUpdateRequest req = new E3ConfigUpdateRequest(str(p, "key"), str(p, "value"), reason, operator);
                return updateE1GenerationGate(idem, req);
            }
            case HostingCenterService.OPERATION -> {
                return ApiResult.ok(hostingCenters.apply(p, operator, reason));
            }
            case CatalogProductSeriesService.OPERATION -> {
                catalogSeries.apply(p, operator, reason);
                return ApiResult.ok(null);
            }
            case "e1_early_access_update" -> {
                DeviceEarlyAccessUpdateRequest req = new DeviceEarlyAccessUpdateRequest(
                        boolVal(p, "enabled"), intVal(p, "leadDays"), reason, operator);
                return updateE1EarlyAccess(idem, req);
            }
            case "e6_onboarding_yield_sku" -> {
                return bindOnboardingYieldSku(p,idem,reason,operator);
            }
            case "e2_phone_tier" -> {
                if (StringUtils.hasText(str(p, "configKey"))) {
                    E2YieldComparisonUpdateRequest req = new E2YieldComparisonUpdateRequest(
                            str(p, "configKey"), str(p, "label"), decimal(p, "dailyUsdt"), decimal(p, "dailyNex"),
                            longVal(p, "expectedRevision"), reason, operator);
                    return updateE2YieldComparison(idem, req);
                }
                DevicePhoneTierRewardUpdateRequest req = new DevicePhoneTierRewardUpdateRequest(
                        decimal(p, "dailyUsdt"), decimal(p, "dailyNex"),
                        longVal(p, "expectedRevision"), reason, operator);
                return updatePhoneTierReward(intVal(p, "tier"), idem, req);
            }
            case "e2_task_create" -> {
                DeviceTaskUpsertRequest req = buildTaskUpsertRequest(p, reason, operator);
                return createTask(idem, req);
            }
            case "e2_task_update" -> {
                DeviceTaskUpsertRequest req = buildTaskUpsertRequest(p, reason, operator);
                return updateTask(str(p, "taskId"), idem, req);
            }
            case "e2_task_price" -> {
                DeviceTaskPriceRequest req = new DeviceTaskPriceRequest(decimal(p, "price"), reason, operator);
                return updateTaskPrice(str(p, "taskId"), idem, req);
            }
            case "e2_task_status" -> {
                DeviceTaskStatusRequest req = new DeviceTaskStatusRequest(str(p, "status"), reason, operator,str(p,"poolCode"));
                return updateTaskStatus(str(p, "taskId"),idem,req,longVal(p,"reviewedRuleVersion"));
            }
            case "e2_task_delete" -> {
                // deleteTask 复用 DeviceTaskStatusRequest(仅消费 reason/operator,status 不读)
                DeviceTaskStatusRequest req = new DeviceTaskStatusRequest(str(p, "status"), reason, operator);
                return deleteTask(str(p, "taskId"), idem, req);
            }
            case "e3_config" -> {
                E3ConfigUpdateRequest req = new E3ConfigUpdateRequest(str(p, "key"), str(p, "value"), reason, operator);
                return updateE3Config(idem, req);
            }
            case "e3_config_batch" -> {
                Object values = p.get("values");
                if (!(values instanceof Map<?, ?> rawValues)) {
                    return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "E3_CONFIG_VALUES_REQUIRED");
                }
                Map<String, Object> batch = new LinkedHashMap<>();
                rawValues.forEach((key, value) -> batch.put(String.valueOf(key), value));
                return updateE3ConfigBatch(idem, batch, reason, operator);
            }
            case "e3_tradein" -> {
                // @Transactional(rollbackFor=Exception.class) 自调用陷阱:replay 本身不带 @Transactional(与 G 域 op7 一致),
                // 此处 this.executeTradeinAction(...) 是直接自调用,Spring 代理被绕过,
                // @Transactional(含显式 rollbackFor=Exception.class 配置)不生效。原子性回退由外层
                // AdminIdempotencyService.execute() 的 @Transactional(REQUIRED) 兜底：该方法业务失败走
                // ApiResult.fail 会由 A2 requireSuccess 转为 BizException；并发/状态冲突本身也抛 BizException，
                // 两者都会让 AdminIdempotencyService 的事务回滚。
                DeviceTradeinActionRequest req = new DeviceTradeinActionRequest(longVal(p, "deviceId"), reason, operator);
                return executeTradeinAction(str(p, "operation"), idem, req);
            }
            case "e3_restore" -> {
                DeviceRestoreRequest req = new DeviceRestoreRequest(reason, operator);
                return restoreDevice(longVal(p, "deviceId"), idem, req, p);
            }
            case "e5_device_activate" -> {
                return activateE5Device(longVal(p, "deviceId"), false, idem,
                        new DeviceE5ActionRequest(reason, operator));
            }
            case "e5_device_force_activate" -> {
                return activateE5Device(longVal(p, "deviceId"), true, idem,
                        new DeviceE5ActionRequest(reason, operator));
            }
            case "e5_device_deactivate" -> {
                return deactivateE5Device(longVal(p, "deviceId"), false, idem,
                        new DeviceE5ActionRequest(reason, operator));
            }
            case "e5_device_unbind" -> {
                return deactivateE5Device(longVal(p, "deviceId"), true, idem,
                        new DeviceE5ActionRequest(reason, operator));
            }
            case "e5_device_batch_pause" -> {
                return batchE5Devices(true, idem,
                        new DeviceE5BatchRequest(longVal(p, "userId"), reason, operator));
            }
            case "e5_device_batch_resume" -> {
                return batchE5Devices(false, idem,
                        new DeviceE5BatchRequest(longVal(p, "userId"), reason, operator));
            }
            case "e4_order_refund" -> {
                DeviceOrderActionRequest req = new DeviceOrderActionRequest(
                        str(p, "terminalState"), str(p, "refundChannel"), reason, operator, str(p, "refundReasonCode"), null,
                        refundAmountParam(p));
                return refundOrder(str(p, "orderNo"), idem, req);
            }
            case "e4_order_cancel" -> {
                // cancelOrder 复用 DeviceOrderActionRequest(忽略 terminalState,内部硬编码 "cancelled")
                DeviceOrderActionRequest req = new DeviceOrderActionRequest(
                        str(p, "terminalState"), null, reason, operator, null, str(p, "closeReasonCode"));
                return cancelOrder(str(p, "orderNo"), idem, req);
            }
            case "e4_order_terminal" -> {
                DeviceOrderActionRequest req = new DeviceOrderActionRequest(
                        str(p, "terminalState"), null, reason, operator, null, str(p, "closeReasonCode"));
                return terminalOrder(str(p, "orderNo"), idem, req);
            }
            case "e4_order_state" -> {
                DeviceOrderStateRequest req = new DeviceOrderStateRequest(str(p, "state"), reason, operator);
                return updateOrderState(str(p, "orderNo"), idem, req);
            }
            case "e6_compute_config" -> {
                ComputeConfigParamUpdateRequest req = new ComputeConfigParamUpdateRequest(str(p, "value"), reason, operator, phonePolicyVersion(p));
                return updateComputeConfigParam(str(p, "paramKey"), idem, req);
            }
            case "e6_compute_config_batch" -> {
                return updateComputeConfigBatch(idem,
                        new ComputeConfigBatchUpdateRequest(stringMap(p, "values"), reason, operator, phonePolicyVersion(p)));
            }
            default -> {
                return ApiResult.fail(422, "UNKNOWN_REPLAY_OP:" + cmd.op());
            }
        }
    }

    public record SkuCreateDraft(String createRequestId, String businessHash, String name, String tier,
                                 String seriesCode) { }

    /** Resolves the draft identity before reading current business state, so retries can recover an existing result. */
    public SkuCreateDraft skuCreateDraft(AuditReplayCommand command) {
        return skuCreateDraft(buildSkuUpsertRequest(command.params(), null, null), str(command.params(), "catalogSeriesCode"));
    }

    private SkuCreateDraft skuCreateDraft(DeviceSkuUpsertRequest request, String catalogCode) {
        String createRequestId = SkuCreateRequests.requestId(request.createRequestId());
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) E1_AUDIT_JSON.valueToTree(request);
        payload.remove(List.of("skuId", "createRequestId", "reason", "operator", "sold", "imagePreviewUrl"));
        payload.fields().forEachRemaining(field -> {
            if (field.getValue().isTextual()) payload.put(field.getKey(), field.getValue().textValue().trim());
        });
        if (request.features() == null) payload.putArray("features");
        if (request.allowedPoolCodes() == null) payload.putArray("allowedPoolCodes");
        else payload.set("allowedPoolCodes", E1_AUDIT_JSON.valueToTree(request.allowedPoolCodes().stream()
                .distinct().sorted(java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())).toList()));
        if (payload.path("taglineTranslations").isObject()) {
            Map<String, JsonNode> translations = new java.util.TreeMap<>();
            payload.get("taglineTranslations").fields().forEachRemaining(field -> translations.put(field.getKey(), field.getValue()));
            payload.set("taglineTranslations", E1_AUDIT_JSON.valueToTree(translations));
        }
        if (catalogCode != null) payload.put("catalogSeriesCode", catalogCode);
        return new SkuCreateDraft(createRequestId, e1RequestHashStructured("E1_SKU_CREATE_DRAFT", createRequestId, payload),
                normalizeText(request.name()), normalizeExact(request.tier()), request.seriesCode());
    }

    /** Read-only review of the same typed inputs used by SKU replay; never trust client summary text. */
    public SkuProposalReview skuProposalReview(AuditReplayCommand command) {
        Map<String, Object> params = command.params();
        boolean create = "e1_sku_create".equals(command.op());
        DeviceSkuUpsertRequest input = buildSkuUpsertRequest(params, null, null);
        input.validateStoreDisplayControls();
        requireSkuDisplayText(input);
        requireSkuTaglineTranslations(input.taglineTranslations());
        String createRequestId = create && input.createRequestId() != null
                ? SkuCreateRequests.requestId(input.createRequestId()) : null;
        String skuId = !create ? hardwarePolicyTarget(input.skuId()) : createRequestId != null
                ? null : normalizeSkuId(input.skuId(), input.name());
        DeviceSkuView before = skuId == null ? null : catalogRepository.findSku(skuId).orElse(null);
        if (create && before != null) throw new BizException(422, "SKU_ALREADY_EXISTS");
        if (!create) {
            if (before == null) throw new BizException(404, "SKU_NOT_FOUND");
            SkuRevision revision = parseSkuRevision(str(params, "expectedUpdatedAt"));
            if (revision.error() != null) throw new BizException(409, revision.error());
            if (!Objects.equals(before.updatedAt(), revision.value()))
                throw new BizException(409, "SKU_VERSION_CONFLICT");
        }
        input=monthlyTargetRequest(input,before,false,createRequestId,str(params,"catalogSeriesCode"));
        String inventoryError = skuInventoryError(input);
        if (inventoryError != null) throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), inventoryError);
        DeviceSkuUpsertRequest after = normalizeSkuPhaseRequest(input,
                before == null || before.sold() == null ? 0L : before.sold());
        if (after.trialEligible() == null)
            after = withTrialEligible(after, before != null && Boolean.TRUE.equals(before.trialEligible()));
        var classes=simulationPolicies.writePools(skuId,after.allowedPoolCodes(),before==null?List.of():before.allowedPoolCodes());
        return new SkuProposalReview(skuId,before,after,classes,createRequestId);
    }

    public CatalogProductSeriesService.Review reviewCatalogSeries(Map<String,Object> params) {
        return catalogSeries.review(params);
    }

    public record SkuCatalogSeriesReview(String beforeCode, String beforeName, String afterCode, String afterName) {}

    public SkuCatalogSeriesReview skuCatalogSeriesReview(AuditReplayCommand command, SkuProposalReview review) {
        var before = review.before();
        var prior = before == null ? null : catalogSeries.selectedCode(before.skuId(), before.seriesCode());
        var next = catalogSelection(buildSkuUpsertRequest(command.params(), null, null), before,
                str(command.params(), "catalogSeriesCode"), false).code();
        return new SkuCatalogSeriesReview(prior, catalogSeries.label(prior), next, catalogSeries.label(next));
    }

    public void skuStatusReview(Map<String,Object> params) {
        poolCodesParam(params); // refuse retired class/ID scope params
        var before=catalogRepository.findSku(hardwarePolicyTarget(str(params,"skuId"))).orElseThrow(()->new BizException(404,"SKU_NOT_FOUND"));
        validateSkuStatusReview(before, normalizeSkuStatus(str(params, "status")));
    }

    public SkuLifecycleReview skuLifecycleReview(AuditReplayCommand command) {
        Map<String, Object> params = command.params();
        if (!(params.get("skuId") instanceof String skuId)) throw new BizException(422, "SKU_ID_REQUIRED");
        var revision = parseSkuRevision(str(params, "expectedUpdatedAt"));
        if (revision.error() != null) throw new BizException(409, revision.error());
        var before = catalogRepository.findSku(hardwarePolicyTarget(skuId))
                .orElseThrow(() -> new BizException(404, "SKU_NOT_FOUND"));
        if (!Objects.equals(before.updatedAt(), revision.value())) throw new BizException(409, "SKU_VERSION_CONFLICT");
        if ("e1_sku_delete".equals(command.op())) return new SkuLifecycleReview(before, "deleted");

        if (!(params.get("status") instanceof String rawStatus)) throw new BizException(422, "SKU_STATUS_INVALID");
        String status = normalizeSkuStatus(rawStatus);
        if (status == null) throw new BizException(422, "SKU_STATUS_INVALID");
        poolCodesParam(params); // refuse retired class/ID scope params
        validateSkuStatusReview(before, status);
        return new SkuLifecycleReview(before, status);
    }

    private void validateSkuStatusReview(DeviceSkuView before, String status) {
        boolean listing = "on".equals(status);
        if (listing && !"on".equals(before.status())) requireStoreSkuSeries(before.seriesCode(),before.productType());
        simulationPolicies.validateProductScope(before.skuId(),before.seriesCode(),before.allowedPoolCodes(),false,before.monthlyTargetUsdt(),before.monthlyTargetBandPct(),listing,false);
    }

    public record SkuLifecycleReview(DeviceSkuView before, String status) { }

    public record SkuProposalReview(String skuId, DeviceSkuView before, DeviceSkuUpsertRequest after,
                                    List<String> classes, String createRequestId) {
        public boolean amplifies() { return MonthlyTargetProjection.amplifies(before==null?null:before.monthlyTargetUsdt(),
                before==null?null:before.monthlyTargetBandPct(),after.monthlyTargetUsdt(),after.monthlyTargetBandPct()); }
    }

    public record PhoneTierReview(AuditLockTarget target,String before,String after,boolean amplifies) { }

    public PhoneTierReview reviewPhoneTierReward(Map<String,Object> params) {
        Integer tier=intVal(params,"tier");
        if (tier==null || tier<1 || tier>5) throw new BizException(422,"PHONE_TIER_INVALID");
        var tiers=catalogRepository.listPhoneTierRewards();
        var before=tiers.stream().filter(row->tier.equals(row.tier())).findFirst()
                .orElseThrow(()->new BizException(404,"PHONE_TIER_NOT_FOUND"));
        if (!Objects.equals(before.revision(),longVal(params,"expectedRevision")))
            throw new BizException(409,"PHONE_TIER_VERSION_CONFLICT");
        BigDecimal usdt=decimal(params,"dailyUsdt"), nex=decimal(params,"dailyNex");
        if (usdt==null && nex==null) throw new BizException(422,"PHONE_TIER_REWARD_REQUIRED");
        if (usdt!=null && !validPositiveDecimal18x6(usdt)) throw new BizException(422,"PHONE_TIER_USDT_INVALID");
        if (nex!=null && !validPositiveDecimal18x6(nex)) throw new BizException(422,"PHONE_TIER_NEX_INVALID");
        BigDecimal nextUsdt=usdt==null?before.dailyUsdt():usdt, nextNex=nex==null?before.dailyNex():nex;
        if (!isMonotonicPhoneTier(tiers,tier,nextUsdt,DevicePhoneTierRewardView::dailyUsdt)
                || !isMonotonicPhoneTier(tiers,tier,nextNex,DevicePhoneTierRewardView::dailyNex))
            throw new BizException(422,"PHONE_TIER_MONOTONICITY_INVALID");
        return new PhoneTierReview(new AuditLockTarget("E","phone_tier",String.valueOf(tier)),
                before.dailyUsdt().toPlainString()+" USDT · "+before.dailyNex().toPlainString()+" UVT",
                nextUsdt.toPlainString()+" USDT · "+nextNex.toPlainString()+" UVT",
                nextUsdt.compareTo(before.dailyUsdt())>0 || nextNex.compareTo(before.dailyNex())>0);
    }

    public record PhoneClassReview(String before,String after) { }
    /** 规则任务审批单动作:仅由原始回放命令推出(新增/编辑/启用/停用),不按实时库或前后值推断;null 表示非规则任务或旧单无 simulation。 */
    public record RuleTaskReview(String target,String name,String before,String after,Long statusVersion, boolean amplifies,String action) { }

    public RuleTaskReview ruleTaskReview(AuditReplayCommand command) {
        boolean create="e2_task_create".equals(command.op()),statusOnly="e2_task_status".equals(command.op());
        var params=command.params();
        if(!"PHONE".equals(params.get("poolCode")) || !statusOnly && params.get("simulation")==null)
            throw new BizException(422,"TASK_POOL_FORMAT_RETIRED");
        if(!create)simulationPolicies.requirePhoneType(str(params,"taskId"));
        String id=str(params,"taskId");
        var old=create?null:catalogRepository.findTask(normalizeId(id)).orElseThrow(()->new BizException(404,"TASK_NOT_FOUND"));
        var current=old==null?null:old.simulation();
        String before=current==null?"未配置":ruleDescription(old.name(),old.taskClass(),current.enabled(),current.durationSeconds());
        if(statusOnly) {
            String status=normalizeTaskStatus(str(params,"status"));
            if(status==null)throw new BizException(422,"TASK_STATUS_INVALID");
            // 旧任务未配置模拟设置:沿用 legacy 语义(不产出审批单),不在审批单动作上扩展旧提议行为。
            if(current==null)return null;
            boolean enabled="active".equals(status);
            boolean amplifies=enabled && !current.enabled() && phonePoolEmpty();
            return new RuleTaskReview(old.taskId(),old.name(),before,ruleDescription(old.name(),old.taskClass(),enabled,current.durationSeconds()),current.version(),amplifies,enabled?"ENABLE":"DISABLE");
        }
        var raw=buildTaskUpsertRequest(params,"规则任务审批","A2");
        var settings=raw.simulation();
        simulationPolicies.validateType(settings);
        if(!StringUtils.hasText(raw.name()))throw new BizException(422,"TASK_NAME_REQUIRED");
        AppDisplayText.requireNoHan("name", raw.name());
        if(StringUtils.hasText(raw.status()) && normalizeTaskStatus(raw.status())==null)throw new BizException(422,"TASK_STATUS_INVALID");
        if(settings.expectedVersion()!=(current==null?0:current.version()))throw new BizException(409,"SIMULATED_TASK_POLICY_VERSION_CONFLICT");
        if(!create && settings.enabled()!=null && settings.enabled()!=current.enabled())
            throw new BizException(422,"TASK_STATUS_REQUIRES_LIFECYCLE_ACTION");
        var next=trustedTaskRequest(raw,create?"active":old.status(),create || current.enabled());
        if(!create && !old.status().equals(next.status()))
            throw new BizException(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),"TASK_STATUS_REQUIRES_LIFECYCLE_ACTION");
        if(!TASK_CLASSES.contains(next.taskClass()))throw new BizException(422,"TASK_CLASS_INVALID");
        String lock=create?"new-"+java.util.UUID.nameUUIDFromBytes(next.name().getBytes(java.nio.charset.StandardCharsets.UTF_8)):old.taskId();
        boolean nextEnabled=next.simulation().enabled() && "active".equals(next.status());
        boolean amplifies=create && nextEnabled && phonePoolEmpty();
        // 只看原始命令:新增一律 CREATE,编辑一律 UPDATE(即使 enabled=false 或前后值相同),不看实时库状态。
        String action=create?"CREATE":"UPDATE";
        return new RuleTaskReview(lock,next.name(),before,ruleDescription(next.name(),next.taskClass(),
                nextEnabled,settings.durationSeconds()),null, amplifies, action);
    }
    private boolean phonePoolEmpty() {
        return simulationPolicies.currentTypes().stream().noneMatch(SimulatedTaskPolicyService.TaskTypeSnapshot::enabled);
    }
    private String ruleDescription(String name,String taskClass,boolean enabled,int seconds) {
        return name+" · "+classSummary(List.of(taskClass))+" · "+(enabled?"启用":"停用")+" · "+seconds+" 秒";
    }

    public PhoneClassReview phoneClassReview(AuditReplayCommand command) {
        var policy=simulationPolicies.productView("phone");
        var params=command.params();
        if(params.containsKey("monthlyTargetUsdt") || params.containsKey("monthlyTargetBandPct") || params.containsKey("clearMonthlyTarget"))
            throw new BizException(422,"MONTHLY_TARGET_DEVICE_INELIGIBLE");
        if(!Objects.equals(strictPolicyVersion(params.get("expectedVersion")),policy.productTaskPolicyVersion()))
            throw new BizException(409,"SIMULATED_PRODUCT_POLICY_VERSION_CONFLICT");
        var pools=simulationPolicies.writePools("phone",poolCodesParam(params),policy.allowedPoolCodes());
        return new PhoneClassReview(String.join(",",policy.allowedPoolCodes()),String.join(",",pools));
    }
    private String classSummary(List<String> classes) {
        var names=Map.of("EM","向量计算","SP","语音处理","IG","图像生成","LL","大模型推理","FT","模型微调","VG","视频生成");
        return classes.isEmpty()?"未选择":classes.stream().map(names::get).collect(java.util.stream.Collectors.joining("、"));
    }

    /** 从 replay params 重建 DeviceSkuUpsertRequest(e1_sku_create/update 复用)。 */
    private static DeviceSkuUpsertRequest buildSkuUpsertRequest(Map<String, Object> p, String reason, String operator) {
        Object createRequestId = p.get("createRequestId");
        if (createRequestId != null && !(createRequestId instanceof String)) {
            throw new BizException(422, "SKU_CREATE_REQUEST_ID_INVALID");
        }
        return new DeviceSkuUpsertRequest(
                str(p, "skuId"), str(p, "name"), str(p, "tier"), str(p, "tagline"), str(p, "badge"),
                str(p, "gpu"), str(p, "vram"), str(p, "hashRate"), str(p, "power"), str(p, "datacenter"),
                str(p, "uptime"), str(p, "warranty"), decimal(p, "phoneDailyEarn"), decimal(p, "phoneDailyEarnNex"),
                decimal(p, "price"), decimal(p, "dailyEarn"), decimal(p, "dailyEarnNex"),
                decimal(p, "shareYieldMin"), decimal(p, "shareYieldMax"), str(p, "baseRate"),
                longVal(p, "sold"), str(p, "stock"), decimal(p, "rating"), longVal(p, "reviews"),
                longVal(p, "aiImageGenPerMin"), longVal(p, "aiLlmTokensPerSec"),
                longVal(p, "aiVideoMinPerHour"), longVal(p, "aiFineTuneMins"),
                str(p, "aiUnlocks"), strList(p, "features"), intVal(p, "generation"),
                str(p, "lifecycle"), str(p, "supersededBy"), decimal(p, "tradeinDiscount"),
                str(p, "unlockPhase"), buildPurchaseGate(p), str(p, "imageAssetId"),
                str(p, "imageObjectKey"), str(p, "imagePreviewUrl"), str(p, "tag"),
                str(p, "status"), reason, operator, str(p, "inventoryMode"),
                boolVal(p, "trialEligible"), str(p, "specDocumentTitle"), str(p, "specDocumentUrl"), longVal(p, "computePoints"), poolCodesParam(p),decimal(p,"monthlyTargetUsdt"),decimal(p,"monthlyTargetBandPct"),boolVal(p,"clearMonthlyTarget"),str(p,"seriesCode"),
                skuJsonParam(p, "taglineTranslations"), skuJsonParam(p, "displaySoldBase"), skuJsonParam(p, "liveActivityVisible"),
                skuJsonParam(p, "storeSortOrder"), (String) createRequestId);
    }

    private static JsonNode skuJsonParam(Map<String, Object> params, String key) {
        return params.containsKey(key) ? E1_AUDIT_JSON.valueToTree(params.get(key)) : null;
    }

    private static List<String> poolCodesParam(Map<String,Object> params) {
        if(params.containsKey("allowedTaskClasses") || params.containsKey("allowedTaskTypeIds"))
            throw new BizException(422,"TASK_POOL_FORMAT_RETIRED");
        if(!params.containsKey("allowedPoolCodes"))return null;
        if(!(params.get("allowedPoolCodes") instanceof List<?> values) || values.stream().anyMatch(v->!(v instanceof String)))
            throw new BizException(422,"SKU_POOL_KIND_INVALID");
        return values.stream().map(String.class::cast).toList();
    }

    /** 从 replay params 的 purchaseGate 子 map 重建 DevicePurchaseGateView;缺失返回 null。 */
    private static DevicePurchaseGateView buildPurchaseGate(Map<String, Object> p) {
        Object raw = p.get("purchaseGate");
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        map.forEach((k, v) -> m.put(String.valueOf(k), v));
        return new DevicePurchaseGateView(
                intVal(m, "rankMin"), intVal(m, "activeDirectMin"), decimal(m, "teamComputePointsMin"),
                str(m, "mode"), intVal(m, "quotaCap"), intVal(m, "quotaSold"),
                str(m, "quotaPeriod"), boolVal(m, "enforce"));
    }

    /** 从 replay params 重建 DevicePhaseUpsertRequest(e1_phase_create/patch 复用)。 */
    private static DevicePhaseUpsertRequest buildPhaseUpsertRequest(Map<String, Object> p, String reason, String operator) {
        return new DevicePhaseUpsertRequest(
                str(p, "phaseId"), str(p, "label"), str(p, "meta"), str(p, "skus"),
                intVal(p, "sortOrder"), str(p, "status"), reason, operator);
    }

    /** 从 replay params 重建 DeviceTaskUpsertRequest(e2_task_create/update 复用)。 */
    private static DeviceTaskUpsertRequest buildTaskUpsertRequest(Map<String, Object> p, String reason, String operator) {
        if ("PHONE".equals(p.get("poolCode")) && (p.containsKey("baseReward") || p.containsKey("asset")))
            throw new BizException(422,"PHONE_TASK_REWARD_FIELDS_FORBIDDEN");
        return new DeviceTaskUpsertRequest(
                str(p, "name"), decimal(p, "price"), str(p, "unit"), str(p, "requirement"),
                decimal(p, "saturation"), str(p, "status"), str(p, "taskClass"), str(p, "model"),
                decimal(p, "minReward"), decimal(p, "maxReward"), str(p, "minVram"), str(p, "killInit"),
                reason, operator, schedulingInt(p, "selectionWeight"), schedulingInt(p, "expectedDurationMinSec"),
                schedulingInt(p, "expectedDurationMaxSec"), schedulingInt(p, "executionTimeoutSec"),
                str(p, "runtimeKey"), str(p, "validatorKey"), str(p, "workloadConfigJson"),simulationSettings(p),str(p,"poolCode"));
    }

    private static ffdd.opsconsole.device.dto.TaskSimulationSettings simulationSettings(Map<String,Object> params) {
        Object raw=params.get("simulation");
        if(raw==null)return null;
        if(!(raw instanceof Map<?,?> source))throw new ffdd.opsconsole.shared.exception.BizException(422,"SIMULATED_TASK_SETTINGS_INVALID");
        Map<String,Object> value=new LinkedHashMap<>();source.forEach((k,v)->value.put(String.valueOf(k),v));
        if(value.containsKey("baseReward") || value.containsKey("asset"))
            throw new BizException(422,"PHONE_TASK_REWARD_FIELDS_FORBIDDEN");
        return new ffdd.opsconsole.device.dto.TaskSimulationSettings(schedulingInt(value,"durationSeconds"),
                boolVal(value,"enabled"),strictPolicyVersion(value.get("expectedVersion")));
    }
    private static Long strictPolicyVersion(Object value) {
        if(value==null)return null;
        if(!(value instanceof Byte||value instanceof Short||value instanceof Integer||value instanceof Long||value instanceof java.math.BigInteger))
            throw new ffdd.opsconsole.shared.exception.BizException(422,"SIMULATED_POLICY_VERSION_REQUIRED");
        try{return new java.math.BigInteger(value.toString()).longValueExact();}
        catch(ArithmeticException invalid){throw new ffdd.opsconsole.shared.exception.BizException(422,"SIMULATED_POLICY_VERSION_REQUIRED");}
    }

    private static Integer schedulingInt(Map<String, Object> params, String key) {
        Object value = params.get(key);
        if (value == null) return null;
        try { return new BigDecimal(value.toString()).intValueExact(); }
        catch (NumberFormatException | ArithmeticException invalid) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "TASK_SCHEDULING_VALUE_INVALID");
        }
    }


    /** 从 replay params 取字符串,null 安全。 */
    private static String str(Map<String, Object> params, String key) {
        Object v = params.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Map<String, String> stringMap(Map<String, Object> params, String key) {
        Object raw = params.get(key);
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        map.forEach((k, v) -> values.put(String.valueOf(k).trim(), v == null ? "" : String.valueOf(v).trim()));
        return values;
    }

    /** 从 replay params 取 List<String>,null 安全(支持 List 与逗号分隔字符串)。 */
    private static List<String> strList(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> list) {
            return list.stream()
                    .map(item -> item == null ? "" : String.valueOf(item).trim())
                    .filter(StringUtils::hasText)
                    .toList();
        }
        String raw = String.valueOf(v).trim();
        if (raw.isEmpty()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split("[,\\s]+"))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .toList();
    }

    /** 从 replay params 取 Boolean,null 安全。 */
    private static Boolean boolVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

    /** 从 replay params 取 Integer,null 安全(缺失返回 null,由 DTO 默认逻辑兜底)。 */
    private static Integer intVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 从 replay params 取 Long,null 安全(E 域 sku/task 含 Long 计数字段,deviceId 为 Long)。 */
    private static Long longVal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long phonePolicyVersion(Map<String,Object> params) {
        Object raw=params.get("expectedPolicyVersion");
        if(raw==null)return null;
        if(!(raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long || raw instanceof java.math.BigInteger))
            throw new ffdd.opsconsole.shared.exception.PhoneReplacementException(422,"INVALID_POLICY",Map.of("policyVersion","策略版本必须为整数"));
        try {
            long version=new java.math.BigInteger(raw.toString()).longValueExact();
            if(version<1 || version>9_007_199_254_740_991L)throw new ArithmeticException();
            return version;
        } catch(ArithmeticException invalid) {
            throw new ffdd.opsconsole.shared.exception.PhoneReplacementException(422,"INVALID_POLICY",Map.of("policyVersion","策略版本超出范围"));
        }
    }

    /** 从 replay params 取 BigDecimal,null 安全(E 域 price/reward/discount 等大量 BigDecimal 字段)。 */
    private static BigDecimal decimal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Number n) return new BigDecimal(n.toString());
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

}
