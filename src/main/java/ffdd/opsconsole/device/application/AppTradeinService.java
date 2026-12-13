package ffdd.opsconsole.device.application;

import ffdd.opsconsole.device.application.TestCloudActivationAdmission;
import ffdd.opsconsole.content.facade.SupportPaymentAttributionFacade;
import ffdd.opsconsole.finance.purchase.VerifiedPurchasePayment;
import ffdd.opsconsole.finance.purchase.PurchaseQuotaReservation;
import ffdd.opsconsole.shared.canonical.mapper.PurchaseGateQuotaMapper.GateQuota;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import ffdd.opsconsole.device.dto.AppTradeinConfigResponse;
import ffdd.opsconsole.device.dto.AppCapacityReplaceQuoteRequest;
import ffdd.opsconsole.device.dto.AppCapacityReplaceQuoteResponse;
import ffdd.opsconsole.device.dto.AppCapacityReplaceSubmitRequest;
import ffdd.opsconsole.device.dto.AppCapacityKeepSubmitRequest;
import ffdd.opsconsole.device.dto.AppCapacityKeepSubmitResponse;
import ffdd.opsconsole.device.dto.AppTradeinEligibilityRequest;
import ffdd.opsconsole.device.dto.AppTradeinEligibilityResponse;
import ffdd.opsconsole.device.dto.AppTradeinQuoteRequest;
import ffdd.opsconsole.device.dto.AppTradeinQuoteResponse;
import ffdd.opsconsole.device.dto.AppTradeinSubmitRequest;
import ffdd.opsconsole.device.dto.AppTradeinSubmitResponse;
import ffdd.opsconsole.device.mapper.AppTradeinMapper;
import ffdd.opsconsole.device.mapper.SimulatedTaskMapper.RuntimeRow;
import ffdd.opsconsole.device.domain.ProductInventoryMode;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.StorefrontProductReleasePolicy;
import ffdd.opsconsole.shared.canonical.StorefrontPurchaseGatePolicy;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import ffdd.opsconsole.shared.canonical.HardwareQuotaPurchaseGuard;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AppTradeinService {
    @org.springframework.beans.factory.annotation.Autowired
    private HostingCenterService hostingCenters;

    @org.springframework.beans.factory.annotation.Autowired
    private DeviceMonthlyTargetReadService monthlyTargetReads;
    private final ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade paymentAuthorization;

    // Compatibility constructor for existing isolated domain tests; runtime uses the full constructor.
    public AppTradeinService(
            SupportPaymentAttributionFacade paymentAttribution,
            AppTradeinMapper mapper,
            AdminIdempotencyService idempotencyService,
            EventOutboxService outboxService,
            AuditLogService auditLogService,
            StorefrontProductReleasePolicy productReleasePolicy,
            FundsSandboxProfileGuard fundsSandboxProfileGuard,
            ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper deviceLifecycle, TestCloudActivationAdmission testCloudAdmission) {
        this(null,paymentAttribution,mapper,idempotencyService,outboxService,auditLogService,productReleasePolicy,fundsSandboxProfileGuard,deviceLifecycle,testCloudAdmission,null);
    }
    public AppTradeinService(ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade paymentAuthorization,
            SupportPaymentAttributionFacade paymentAttribution,AppTradeinMapper mapper,AdminIdempotencyService idempotencyService,
            EventOutboxService outboxService,AuditLogService auditLogService,StorefrontProductReleasePolicy productReleasePolicy,
            FundsSandboxProfileGuard fundsSandboxProfileGuard,ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper deviceLifecycle,
            TestCloudActivationAdmission testCloudAdmission) {
        this(paymentAuthorization,paymentAttribution,mapper,idempotencyService,outboxService,auditLogService,
                productReleasePolicy,fundsSandboxProfileGuard,deviceLifecycle,testCloudAdmission,null);
    }
    private static final Set<String> REQUIRED_CONFIG = Set.of(
            "tradeinEnabled", "eligibility",
            "tradeinLadderCut1", "tradeinLadderCut2", "tradeinLadderCut3", "tradeinLadderCut4",
            "tradeinLadderCredit1", "tradeinLadderCredit2", "tradeinLadderCredit3",
            "tradeinLadderCredit4", "tradeinLadderCredit5",
            "tradeinRequireHigherPrice",
            "earlyAccessEnabled", "earlyAccessLeadDays");
    private static final int MAX_DEVICES_PER_ORDER = 1;
    private static final Set<Integer> EARLY_ACCESS_LEAD_DAY_OPTIONS = Set.of(7, 14, 30, 60, 90);

    @lombok.NonNull
    private final SupportPaymentAttributionFacade paymentAttribution;
    private final AppTradeinMapper mapper;
    private final AdminIdempotencyService idempotencyService;
    private final EventOutboxService outboxService;
    private final AuditLogService auditLogService;
    private final StorefrontProductReleasePolicy productReleasePolicy;
    private final FundsSandboxProfileGuard fundsSandboxProfileGuard;
    private final ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper deviceLifecycle;
    @lombok.NonNull
    private final TestCloudActivationAdmission testCloudAdmission;
    private final ComputeV2DeviceLifecycleService computeV2Lifecycle;
    private final StorefrontPurchaseGatePolicy purchaseGatePolicy = new StorefrontPurchaseGatePolicy();

    @Transactional(readOnly = true)
    public ApiResult<AppTradeinConfigResponse> config(Long userId) {
        requireCanonicalTradeinUser(userId);
        if (!StringUtils.hasText(mapper.userLevel(userId))) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }
        TradeinPolicy policy = policy();
        return ApiResult.ok(new AppTradeinConfigResponse(
                policy.enabled(), policy.eligibility(), policy.cuts(), policy.credits(),
                policy.requireHigherPrice(), MAX_DEVICES_PER_ORDER,
                policy.earlyAccessEnabled(), policy.earlyAccessLeadDays(), "nx_compute_e3_config"));
    }

    @Transactional(readOnly = true)
    public ApiResult<AppTradeinEligibilityResponse> eligibility(
            Long userId, AppTradeinEligibilityRequest request) {
        requireCanonicalTradeinUser(userId);
        String targetProductNo = requireEligibilityTargetNo(request == null ? null : request.targetProductNo());
        String userLevel = mapper.userLevel(userId);
        if (!StringUtils.hasText(userLevel)) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }

        TradeinPolicy policy = policy();
        if (!policy.enabled()) {
            return ApiResult.ok(eligibilityResponse(policy, false, "TRADEIN_DISABLED", null,
                    targetProductNo, List.of()));
        }
        if (!isEligible(userLevel, policy.eligibility())) {
            return ApiResult.ok(eligibilityResponse(policy, false, "TRADEIN_ELIGIBILITY_NOT_MET", null,
                    targetProductNo, List.of()));
        }

        AppTradeinMapper.TargetProduct target = mapper.findTargetProduct(null, targetProductNo);
        if (target == null || target.priceUsdt() == null || target.priceUsdt().signum() <= 0) {
            return ApiResult.ok(eligibilityResponse(policy, false, "TARGET_NOT_ACTIVE", null,
                    targetProductNo, List.of()));
        }
        if (!finiteTarget(target) || target.stock() == null || target.stock() < 1) {
            return ApiResult.ok(eligibilityResponse(policy, false, "TARGET_OUT_OF_STOCK", target,
                    targetProductNo, List.of()));
        }
        StorefrontPurchaseGatePolicy.Decision purchaseDecision = purchaseDecision(userId, mapper.findGateQuota(target.productNo()));
        if (!purchaseDecision.allowed()) {
            return ApiResult.ok(eligibilityResponse(policy, false, purchaseDecision.code(), target,
                    targetProductNo, List.of()));
        }
        StorefrontProductReleasePolicy.Decision release =
                productReleasePolicy.evaluateTradein(target.productNo(), target.unlockPhase(),
                        policy.earlyAccessEnabled(), policy.earlyAccessLeadDays());
        if (release == null || !release.available()) {
            return ApiResult.ok(eligibilityResponse(policy, false, "TARGET_NOT_RELEASED", target,
                    targetProductNo, List.of()));
        }

        List<AppTradeinMapper.SourceDevice> candidates = mapper.listTradeinSourceCandidates(userId);
        List<AppTradeinEligibilityResponse.Source> sources = List.of();
        if (candidates != null && !candidates.isEmpty()) {
            var outputByDevice = mapper.cumulativeTradeinOutputs(candidates.stream()
                            .map(AppTradeinMapper.SourceDevice::id).toList()).stream()
                    .collect(Collectors.toMap(AppTradeinMapper.DeviceOutput::deviceId,
                            AppTradeinMapper.DeviceOutput::outputUsdt));
            BigDecimal targetPrice = money(target.priceUsdt());
            sources = candidates.stream()
                    .map(source -> {
                        var eligibility = eligibilitySource(source, target, policy);
                        BigDecimal discount = eligibility.eligible()
                                ? tradeinCredit(policy, money(source.currentPriceUsdt()), targetPrice,
                                        money(outputByDevice.get(source.id()))).discount()
                                : null;
                        return new RankedSource(eligibility, discount);
                    })
                    .sorted(Comparator.comparing(RankedSource::discount, Comparator.nullsLast(Comparator.reverseOrder()))
                            .thenComparing(candidate -> candidate.source().sourceDeviceId()))
                    .map(RankedSource::source)
                    .toList();
        }
        boolean eligible = sources.stream().anyMatch(AppTradeinEligibilityResponse.Source::eligible);
        return ApiResult.ok(eligibilityResponse(policy, eligible, eligible ? "ELIGIBLE" : "NO_ELIGIBLE_SOURCE",
                target, targetProductNo, sources));
    }

    @Transactional(readOnly = true)
    public ApiResult<AppTradeinQuoteResponse> quote(Long userId, AppTradeinQuoteRequest request) {
        return externalPaymentQuote(userId, request, false, null, false);
    }

    public ApiResult<AppTradeinQuoteResponse> externalPaymentQuote(
            Long userId, AppTradeinQuoteRequest request, boolean locked, PurchaseQuotaReservation reservation,
            boolean legacyTradeinPricing) {
        requireCanonicalTradeinUser(userId);
        requireRequest(request == null ? null : request.sourceDeviceId(),
                request == null ? null : request.targetProductId(), request == null ? null : request.targetProductNo());
        Evaluation evaluation = evaluate(userId, request.sourceDeviceId(), request.targetProductId(),
                request.targetProductNo(), locked, reservation, legacyTradeinPricing);
        return ApiResult.ok(evaluation.response());
    }

    @Transactional(readOnly = true)
    public ApiResult<AppCapacityReplaceQuoteResponse> capacityQuote(
            Long userId, AppCapacityReplaceQuoteRequest request) {
        return externalCapacityQuote(userId, request, false, false, null);
    }

    public ApiResult<AppCapacityReplaceQuoteResponse> externalCapacityQuote(
            Long userId, AppCapacityReplaceQuoteRequest request, boolean locked, boolean legacyReplacement,
            PurchaseQuotaReservation reservation) {
        requireCanonicalTradeinUser(userId);
        String targetProductNo = requireTargetProductNo(request == null ? null : request.targetProductNo());
        if (!StringUtils.hasText(mapper.userLevel(userId))) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }
        return ApiResult.ok(evaluateCapacity(userId, targetProductNo, locked, legacyReplacement, reservation));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public ApiResult<AppTradeinSubmitResponse> capacityReplace(
            Long userId, String idempotencyKey, AppCapacityReplaceSubmitRequest request) {
        if (paymentAuthorization==null) return ApiResult.fail(503,"PAYMENT_PASSWORD_UNAVAILABLE");
        Object summary=request==null ? null : new AppCapacityReplaceSubmitRequest(request.sourceDeviceId(),
                request.targetProductNo()==null ? null : request.targetProductNo().trim(),request.expectedPayableUsdt());
        return paymentAuthorization.execute(userId,"capacity-replace",idempotencyKey,summary,
                request==null ? null : new ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization(
                        request.paymentPassword(),request.credentialVersion(),request.attemptNo()),
                () -> capacityReplaceAuthorized(userId,idempotencyKey,request));
    }

    private ApiResult<AppTradeinSubmitResponse> capacityReplaceAuthorized(
            Long userId,String idempotencyKey,AppCapacityReplaceSubmitRequest request) {
        testCloudAdmission.lock();
        requireProductionTradeinAvailable();
        requireProductionTradeinUser(userId);
        if (request == null || request.sourceDeviceId() == null || request.sourceDeviceId() <= 0) {
            throw new BizException(422, "CAPACITY_REPLACEMENT_SOURCE_REQUIRED");
        }
        String targetProductNo = requireTargetProductNo(request.targetProductNo());
        if (mapper.lockActiveUser(userId) == null) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }
        AppCapacityReplaceSubmitRequest normalized = new AppCapacityReplaceSubmitRequest(
                request.sourceDeviceId(), targetProductNo, request.expectedPayableUsdt());
        return executeCapacityOnce(userId, idempotencyKey, normalized,
                () -> capacityReplaceInternal(userId, idempotencyKey, normalized, null));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public ApiResult<AppCapacityKeepSubmitResponse> capacityKeep(
            Long userId, String idempotencyKey, AppCapacityKeepSubmitRequest request) {
        if (paymentAuthorization==null) return ApiResult.fail(503,"PAYMENT_PASSWORD_UNAVAILABLE");
        Object summary=request==null ? null : new AppCapacityKeepSubmitRequest(
                request.targetProductNo()==null ? null : request.targetProductNo().trim(),
                request.expectedPayableUsdt()==null ? null : money(request.expectedPayableUsdt()));
        return paymentAuthorization.execute(userId,"capacity-keep",idempotencyKey,summary,
                request==null ? null : new ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization(
                        request.paymentPassword(),request.credentialVersion(),request.attemptNo()),
                () -> capacityKeepAuthorized(userId,idempotencyKey,request));
    }

    private ApiResult<AppCapacityKeepSubmitResponse> capacityKeepAuthorized(
            Long userId,String idempotencyKey,AppCapacityKeepSubmitRequest request) {
        testCloudAdmission.lock();
        requireProductionTradeinAvailable();
        requireProductionTradeinUser(userId);
        String targetProductNo = requireTargetProductNo(request == null ? null : request.targetProductNo());
        if (request.expectedPayableUsdt() == null || request.expectedPayableUsdt().signum() < 0) {
            throw new BizException(422, "CAPACITY_KEEP_EXPECTED_PAYABLE_REQUIRED");
        }
        if (mapper.lockActiveUser(userId) == null) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }
        AppCapacityKeepSubmitRequest normalized = new AppCapacityKeepSubmitRequest(
                targetProductNo, money(request.expectedPayableUsdt()));
        return executeCapacityKeepOnce(userId, idempotencyKey, normalized,
                () -> capacityKeepInternal(userId, idempotencyKey, normalized, null));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public ApiResult<AppTradeinSubmitResponse> submit(
            Long userId, String idempotencyKey, AppTradeinSubmitRequest request) {
        if (paymentAuthorization==null) return ApiResult.fail(503,"PAYMENT_PASSWORD_UNAVAILABLE");
        return paymentAuthorization.execute(userId,"trade-in",idempotencyKey,request,
                request==null ? null : new ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization(
                        request.paymentPassword(),request.credentialVersion(),request.attemptNo()),
                () -> submitAuthorized(userId,idempotencyKey,request));
    }

    private ApiResult<AppTradeinSubmitResponse> submitAuthorized(
            Long userId,String idempotencyKey,AppTradeinSubmitRequest request) {
        testCloudAdmission.lock();
        requireProductionTradeinAvailable();
        requireProductionTradeinUser(userId);
        requireRequest(request == null ? null : request.sourceDeviceId(),
                request == null ? null : request.targetProductId(), request == null ? null : request.targetProductNo());
        if (request.expectedSourceVersion() == null || request.expectedSourceVersion() < 0) {
            throw new BizException(422, "TRADEIN_SOURCE_VERSION_REQUIRED");
        }
        if (mapper.lockActiveUser(userId) == null) {
            throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        }
        return executeOnce(userId, idempotencyKey, request,
                () -> submitInternal(userId, idempotencyKey, request, null, false));
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public ApiResult<?> settleVerifiedExternal(Long owner,String kind,String key,AppTradeinSubmitRequest tradein,
            AppCapacityReplaceSubmitRequest replace, AppCapacityKeepSubmitRequest keep, PurchaseQuotaReservation reservation) {
        return settleVerifiedExternal(owner, kind, key, tradein, replace, keep, reservation, false);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public ApiResult<?> settleVerifiedExternal(Long owner,String kind,String key,AppTradeinSubmitRequest tradein,
            AppCapacityReplaceSubmitRequest replace, AppCapacityKeepSubmitRequest keep, PurchaseQuotaReservation reservation,
            boolean legacyTradeinPricing) {
        if (!VerifiedPurchasePayment.active()) throw new BizException(403,"PURCHASE_PAYMENT_SCOPE_REQUIRED");
        testCloudAdmission.lock();
        requireProductionTradeinAvailable(); requireProductionTradeinUser(owner);
        if (mapper.lockActiveUser(owner)==null) throw new BizException(404,"TRADEIN_USER_NOT_FOUND");
        return switch(kind) {
            case "TRADE_IN" -> submitInternal(owner,key,tradein,reservation,legacyTradeinPricing);
            case "CAPACITY_REPLACE" -> capacityReplaceInternal(owner,key,replace,reservation);
            case "CAPACITY_KEEP" -> capacityKeepInternal(owner,key,keep,reservation);
            default -> throw new BizException(422,"PURCHASE_PAYMENT_KIND_INVALID");
        };
    }

    private ApiResult<AppTradeinSubmitResponse> submitInternal(
            Long userId, String idempotencyKey, AppTradeinSubmitRequest request, PurchaseQuotaReservation reservation,
            boolean legacyTradeinPricing) {
        String nonce = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        String tradeinNo = "TIN-" + nonce;
        String orderNo = "TIO-" + nonce;
        String instanceNo = "DEV-TI-" + nonce;
        var prepared = VerifiedPurchasePayment.active() ? null : paymentAttribution.prepare(userId, Source.TRADE_IN, orderNo);
        Evaluation evaluation = evaluate(userId, request.sourceDeviceId(), request.targetProductId(),
                request.targetProductNo(), true, reservation, legacyTradeinPricing);
        if (evaluation.source().rowVersion() == null
                || !request.expectedSourceVersion().equals(evaluation.source().rowVersion())) {
            throw new BizException(409, "TRADEIN_SOURCE_VERSION_CONFLICT");
        }
        AppTradeinQuoteResponse quote = evaluation.response();
        requireExpectedAmounts(request.expectedPayableUsdt(), request.expectedDiscountUsdt(), quote);
        if (VerifiedPurchasePayment.active()) VerifiedPurchasePayment.require(userId,quote.payableUsdt());
        if (!VerifiedPurchasePayment.active() && !quote.sufficientFunds()) {
            throw new BizException(409, "TRADEIN_INSUFFICIENT_FUNDS");
        }
        AppTradeinMapper.UserEventAttribution attribution = mapper.userEventAttribution(userId);
        if (attribution == null || attribution.accountAgeMonths() == null || !StringUtils.hasText(attribution.cohort())) {
            throw new BizException(409, "TRADEIN_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        RuntimeRow simulatedRuntime = lockReplacementRuntime(userId, evaluation.source());
        String hostingCenter = hostingCenters.requirePool().assign(instanceNo);
        testCloudAdmission.requireReplacementCapacity(evaluation.source().id(),evaluation.source().activated()?1:0);
        if (reservation == null) reservePurchaseQuotaAtSettlement(userId, evaluation.target().productNo());
        var hardwareQuota = reservation == null ? HardwareQuotaPurchaseGuard.reserve(mapper, userId, evaluation.target().productNo(),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)) : null;

        retireTradeinSource(userId, evaluation.source(), simulatedRuntime);

        BigDecimal balanceAfter = walletBalanceAfterPayment(quote.walletBalanceUsdt(), quote.payableUsdt());

        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) {
            paymentAttribution.beforeCash(prepared);
            if (mapper.debitWalletUsdt(userId, quote.payableUsdt()) != 1) {
                throw new BizException(409, "TRADEIN_WALLET_CONFLICT");
            }
        }
        if ((!VerifiedPurchasePayment.active() && (quote.payableUsdt().signum() > 0
                ? paymentAttribution.insertLedger(prepared, quote.payableUsdt(), balanceAfter,
                        "E3 trade-in upgrade wallet payment")
                : mapper.insertWalletLedger(orderNo, userId, quote.payableUsdt(), balanceAfter)) != 1)) {
            throw new BizException(409, "TRADEIN_D4_LEDGER_CONFLICT");
        }
        if (mapper.decrementTargetStock(evaluation.target().id()) != 1) {
            throw new BizException(409, "TRADEIN_TARGET_STOCK_CONFLICT");
        }

        AppTradeinMapper.PaidOrderWrite order = new AppTradeinMapper.PaidOrderWrite(
                userId, orderNo, evaluation.target().id(), evaluation.target().productNo(),
                evaluation.target().name(), quote.targetPriceUsdt(), quote.discountUsdt(), quote.payableUsdt(),
                evaluation.source().productId(), evaluation.source().activated());
        if (mapper.insertPaidOrder(order) != 1 || mapper.insertPaidOrderItem(order) != 1) {
            throw new BizException(409, "TRADEIN_ORDER_CREATE_CONFLICT");
        }
        if (hardwareQuota != null) HardwareQuotaPurchaseGuard.record(mapper, hardwareQuota, userId, orderNo);

        AppTradeinMapper.DeliveredDeviceWrite delivered = new AppTradeinMapper.DeliveredDeviceWrite(
                userId, orderNo, evaluation.target().id(), evaluation.target().productNo(),
                evaluation.target().tier(), instanceNo, evaluation.target().name(), evaluation.target().deviceType(),
                evaluation.target().generation(), evaluation.target().gpuModel(), evaluation.target().vramTotalGb(),
                nz(evaluation.target().hashrate()), nz(evaluation.target().dailyUsdt()), nz(evaluation.target().dailyNex()),
                quote.targetPriceUsdt(), evaluation.source().activated());
        if (mapper.insertTargetDevice(delivered, hostingCenter) != 1) {
            throw new BizException(409, "TRADEIN_TARGET_DELIVERY_CONFLICT");
        }
        Long targetDeviceId = mapper.findDeviceIdByInstanceNo(instanceNo);
        if (targetDeviceId == null || targetDeviceId <= 0) {
            throw new BizException(409, "TRADEIN_TARGET_DELIVERY_NOT_FOUND");
        }

        AppTradeinMapper.TradeinApplicationWrite application = new AppTradeinMapper.TradeinApplicationWrite(
                tradeinNo, idempotencyKey.trim(), userId, evaluation.source().id(), evaluation.source().instanceNo(),
                evaluation.source().productId(), evaluation.source().productName(), evaluation.source().productTier(),
                evaluation.target().id(), evaluation.target().name(), evaluation.target().tier(),
                quote.sourceActualPaidUsdt(), quote.targetPriceUsdt(), quote.cumulativeOutputUsdt(),
                quote.outputRatioPct(), quote.creditRatePct(), quote.discountUsdt(), quote.payableUsdt(),
                orderNo, targetDeviceId);
        if (mapper.insertTradeinApplication(application) != 1
                || mapper.insertTradeinCompatibilityOrder(application) != 1) {
            throw new BizException(409, "TRADEIN_APPLICATION_CREATE_CONFLICT");
        }

        Map<String, Object> event = linked(
                "tradeinNo", tradeinNo,
                "sourceDeviceId", evaluation.source().id(),
                "targetProductId", evaluation.target().id(),
                "targetDeviceId", targetDeviceId,
                "orderNo", orderNo,
                "outputRatioPct", quote.outputRatioPct(),
                "creditRatePct", quote.creditRatePct(),
                "discountUsdt", quote.discountUsdt(),
                "walletDebitUsdt", VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt());
        if (quote.sourceCurrentPriceUsdt() != null) {
            event.put("sourceCurrentPriceUsdt", quote.sourceCurrentPriceUsdt());
        }
        outboxService.publishUserEvent(
                "TRADEIN", tradeinNo, "tradein.completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), event);
        Map<String, Object> completedOrder = linked(
                "orderId", orderNo,
                "orderNo", orderNo,
                "orderSubtotalUsdt", quote.payableUsdt());
        outboxService.publishUserEvent(
                "ORDER", orderNo, "checkout.completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), completedOrder);
        outboxService.publishUserEvent(
                "DEVICE_ORDER", orderNo, "device.purchase_completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), linked("orderId", orderNo));
        auditLogService.recordRequiredForTrustedActor(AuditLogWriteRequest.builder()
                .action("USER_TRADEIN_COMPLETED")
                .resourceType("TRADEIN_APPLICATION")
                .resourceId(tradeinNo)
                .bizNo(orderNo)
                .userId(userId)
                .actorId(userId)
                .actorType("USER")
                .actorUsername("user:" + userId)
                .method("POST")
                .path("/api/app/trade-in/submit")
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(linked(
                        "idempotencyKey", idempotencyKey.trim(),
                        "before", linked("sourceDeviceId", evaluation.source().id(), "status", evaluation.source().status()),
                        "after", linked("targetDeviceId", targetDeviceId, "status", quote.targetDeviceStatus()),
                        "pricing", event,
                        "discountCreditedToWallet", false))
                .build());

        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) paymentAttribution.record(prepared);
        return ApiResult.ok(new AppTradeinSubmitResponse(
                tradeinNo, orderNo, evaluation.source().id(), targetDeviceId,
                "COMPLETED", "COMPLETED", quote.discountUsdt(), VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt(), balanceAfter,
                quote.targetDeviceStatus()));
    }

    /** Checks source runtime state without changing it. */
    public void requireRecyclableSource(long userId, long sourceDeviceId) {
        if (computeV2Lifecycle != null) {
            computeV2Lifecycle.requireDrainedForReplacement(userId, sourceDeviceId);
        }
    }

    private RuntimeRow lockReplacementRuntime(long userId, AppTradeinMapper.SourceDevice source) {
        return computeV2Lifecycle == null ? null : computeV2Lifecycle.lockAppReplacementRuntime(
                userId, source.id(), source.instanceNo(), source.activated());
    }

    private void retireTradeinSource(Long userId, AppTradeinMapper.SourceDevice source, RuntimeRow simulatedRuntime) {
        if (simulatedRuntime != null) computeV2Lifecycle.cancelSimulatedForReplacement(simulatedRuntime);
        long version = source.rowVersion();
        if (source.activated()) {
            if (deviceLifecycle.deactivateOwnedDeviceCas(userId, source.id(), version) != 1) {
                throw new BizException(409, "TRADEIN_SOURCE_VERSION_CONFLICT");
            }
            deviceLifecycle.cancelActiveDeviceTasks(userId, source.id());
            deviceLifecycle.markDeviceRuntimeDeactivated(source.id());
            version++;
        }
        if (mapper.recycleTradeinSourceDevice(userId, source.id(), source.instanceNo(), version) != 1) {
            throw new BizException(409, "TRADEIN_SOURCE_STATE_CONFLICT");
        }
    }

    private ApiResult<AppTradeinSubmitResponse> capacityReplaceInternal(
            Long userId, String idempotencyKey, AppCapacityReplaceSubmitRequest request, PurchaseQuotaReservation reservation) {
        String nonce = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        String tradeinNo = "CPR-" + nonce;
        String orderNo = "CPO-" + nonce;
        String instanceNo = "DEV-CPR-" + nonce;
        var prepared = VerifiedPurchasePayment.active() ? null : paymentAttribution.prepare(userId, Source.TRADE_IN, orderNo);
        AppCapacityReplaceQuoteResponse quote = evaluateCapacity(userId, request.targetProductNo(), true, true, reservation);
        if (!"REPLACE_REQUIRED".equals(quote.decision()) || quote.sourceDeviceId() == null) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_NOT_REQUIRED");
        }
        if (!quote.sourceDeviceId().equals(request.sourceDeviceId())) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_SOURCE_CHANGED");
        }
        if (request.expectedPayableUsdt() == null
                || money(request.expectedPayableUsdt()).compareTo(quote.payableUsdt()) != 0) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_QUOTE_CHANGED");
        }
        if (VerifiedPurchasePayment.active()) VerifiedPurchasePayment.require(userId,quote.payableUsdt());
        if (!VerifiedPurchasePayment.active() && !quote.sufficientFunds()) throw new BizException(409, "TRADEIN_INSUFFICIENT_FUNDS");

        AppTradeinMapper.UserEventAttribution attribution = mapper.userEventAttribution(userId);
        if (attribution == null || attribution.accountAgeMonths() == null || !StringUtils.hasText(attribution.cohort())) {
            throw new BizException(409, "TRADEIN_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        AppTradeinMapper.SourceDevice source = currentReplacementSource(mapper.lockCapacityReplacementSources(userId));
        if (source == null || !source.id().equals(request.sourceDeviceId())) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_SOURCE_CHANGED");
        }
        RuntimeRow simulatedRuntime = lockReplacementRuntime(userId, source);
        AppTradeinMapper.TargetProduct target = mapper.lockTargetProduct(null, request.targetProductNo());
        if (target == null || !finiteTarget(target) || target.stock() == null || target.stock() < 1) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_ACTIVE");
        }
        String hostingCenter = hostingCenters.requirePool().assign(instanceNo);
        testCloudAdmission.requireReplacementCapacity(source.id(),1);
        if (reservation == null) reservePurchaseQuotaAtSettlement(userId, target.productNo());
        var hardwareQuota = reservation == null ? HardwareQuotaPurchaseGuard.reserve(mapper, userId, target.productNo(),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)) : null;

        if (simulatedRuntime != null) computeV2Lifecycle.cancelSimulatedForReplacement(simulatedRuntime);

        BigDecimal balanceAfter = walletBalanceAfterPayment(quote.walletBalanceUsdt(), quote.payableUsdt());
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) paymentAttribution.beforeCash(prepared);
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0 && mapper.debitWalletUsdt(userId, quote.payableUsdt()) != 1) {
            throw new BizException(409, "TRADEIN_WALLET_CONFLICT");
        }
        if ((!VerifiedPurchasePayment.active() && (quote.payableUsdt().signum() > 0
                ? paymentAttribution.insertLedger(prepared, quote.payableUsdt(), balanceAfter,
                        "E3 trade-in upgrade wallet payment")
                : mapper.insertWalletLedger(orderNo, userId, quote.payableUsdt(), balanceAfter)) != 1)
                || mapper.decrementTargetStock(target.id()) != 1) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_PAYMENT_CONFLICT");
        }

        AppTradeinMapper.PaidOrderWrite order = new AppTradeinMapper.PaidOrderWrite(
                userId, orderNo, target.id(), target.productNo(), target.name(),
                quote.targetPriceUsdt(), BigDecimal.ZERO.setScale(6), quote.payableUsdt(), source.productId());
        if (mapper.insertPaidOrder(order) != 1 || mapper.insertPaidOrderItem(order) != 1) {
            throw new BizException(409, "TRADEIN_ORDER_CREATE_CONFLICT");
        }
        if (hardwareQuota != null) HardwareQuotaPurchaseGuard.record(mapper, hardwareQuota, userId, orderNo);
        if (mapper.moveSourceDeviceToInventory(userId, source.id()) != 1) {
            throw new BizException(409, "CAPACITY_REPLACEMENT_SOURCE_CONFLICT");
        }
        AppTradeinMapper.DeliveredDeviceWrite delivered = new AppTradeinMapper.DeliveredDeviceWrite(
                userId, orderNo, target.id(), target.productNo(), target.tier(), instanceNo, target.name(),
                target.deviceType(), target.generation(), target.gpuModel(), target.vramTotalGb(),
                nz(target.hashrate()), nz(target.dailyUsdt()), nz(target.dailyNex()), quote.targetPriceUsdt());
        if (mapper.insertTargetDevice(delivered, hostingCenter) != 1) {
            throw new BizException(409, "TRADEIN_TARGET_DELIVERY_CONFLICT");
        }
        Long targetDeviceId = mapper.findDeviceIdByInstanceNo(instanceNo);
        if (targetDeviceId == null || targetDeviceId <= 0) {
            throw new BizException(409, "TRADEIN_TARGET_DELIVERY_NOT_FOUND");
        }
        AppTradeinMapper.TradeinApplicationWrite application = new AppTradeinMapper.TradeinApplicationWrite(
                tradeinNo, idempotencyKey.trim(), userId, source.id(), source.instanceNo(), source.productId(),
                source.productName(), source.productTier(), target.id(), target.name(), target.tier(),
                money(nz(source.actualPaidUsdt())), quote.targetPriceUsdt(), BigDecimal.ZERO.setScale(6),
                BigDecimal.ZERO.setScale(6), BigDecimal.ZERO.setScale(6), BigDecimal.ZERO.setScale(6),
                quote.payableUsdt(), orderNo, targetDeviceId);
        if (mapper.insertTradeinApplication(application) != 1
                || mapper.insertTradeinCompatibilityOrder(application) != 1) {
            throw new BizException(409, "TRADEIN_APPLICATION_CREATE_CONFLICT");
        }

        Map<String, Object> event = linked(
                "tradeinNo", tradeinNo, "sourceDeviceId", source.id(), "targetDeviceId", targetDeviceId,
                "orderNo", orderNo, "walletDebitUsdt", VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt(), "operation", "CAPACITY_REPLACE");
        outboxService.publishUserEvent(
                "TRADEIN", tradeinNo, "capacity_replacement.completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), event);
        outboxService.publishUserEvent(
                "ORDER", orderNo, "checkout.completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), linked(
                        "orderId", orderNo, "orderNo", orderNo, "orderSubtotalUsdt", quote.payableUsdt()));
        outboxService.publishUserEvent(
                "DEVICE_ORDER", orderNo, "device.purchase_completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), linked("orderId", orderNo));
        auditLogService.recordRequiredForTrustedActor(AuditLogWriteRequest.builder()
                .action("USER_CAPACITY_REPLACEMENT_COMPLETED")
                .resourceType("TRADEIN_APPLICATION").resourceId(tradeinNo).bizNo(orderNo)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .method("POST").path("/api/app/trade-in/capacity-replace")
                .result("SUCCESS").riskLevel("HIGH")
                .detail(linked("idempotencyScope", "USER_SCOPED", "decisionSource", "server",
                        "before", linked("sourceDeviceId", source.id(), "status", source.status()),
                        "after", linked("targetDeviceId", targetDeviceId, "status", "ACTIVE")))
                .build());
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) paymentAttribution.record(prepared);
        return ApiResult.ok(new AppTradeinSubmitResponse(
                tradeinNo, orderNo, source.id(), targetDeviceId, "COMPLETED", "COMPLETED",
                BigDecimal.ZERO.setScale(6), VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt(), balanceAfter));
    }

    private ApiResult<AppCapacityKeepSubmitResponse> capacityKeepInternal(
            Long userId, String idempotencyKey, AppCapacityKeepSubmitRequest request, PurchaseQuotaReservation reservation) {
        String nonce = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        String operationNo = "CPK-" + nonce;
        String orderNo = "CKO-" + nonce;
        String instanceNo = "DEV-CPK-" + nonce;
        var prepared = VerifiedPurchasePayment.active() ? null : paymentAttribution.prepare(userId, Source.CAPACITY_KEEP, orderNo);
        AppCapacityReplaceQuoteResponse quote = evaluateCapacity(userId, request.targetProductNo(), true, false, reservation);
        boolean activate = "CAPACITY_AVAILABLE".equals(quote.decision());
        if (money(request.expectedPayableUsdt()).compareTo(quote.payableUsdt()) != 0) {
            throw new BizException(409, "CAPACITY_KEEP_QUOTE_CHANGED");
        }
        if (VerifiedPurchasePayment.active()) VerifiedPurchasePayment.require(userId,quote.payableUsdt());
        if (!VerifiedPurchasePayment.active() && !quote.sufficientFunds()) throw new BizException(409, "TRADEIN_INSUFFICIENT_FUNDS");

        AppTradeinMapper.UserEventAttribution attribution = mapper.userEventAttribution(userId);
        if (attribution == null || attribution.accountAgeMonths() == null || !StringUtils.hasText(attribution.cohort())) {
            throw new BizException(409, "TRADEIN_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        AppTradeinMapper.TargetProduct target = mapper.lockTargetProduct(null, request.targetProductNo());
        if (target == null || !finiteTarget(target) || target.stock() == null || target.stock() < 1) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_ACTIVE");
        }
        requireTradeinReleased(target, policy());
        requirePurchaseEligibility(userId, target, true, reservation);
        if (money(target.priceUsdt()).compareTo(quote.targetPriceUsdt()) != 0) {
            throw new BizException(409, "CAPACITY_KEEP_QUOTE_CHANGED");
        }
        String hostingCenter = hostingCenters.requirePool().assign(instanceNo);
        testCloudAdmission.requireCapacity(activate ? 1 : 0);
        if (reservation == null) reservePurchaseQuotaAtSettlement(userId, target.productNo());
        var hardwareQuota = reservation == null ? HardwareQuotaPurchaseGuard.reserve(mapper, userId, target.productNo(),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)) : null;

        BigDecimal balanceAfter = walletBalanceAfterPayment(quote.walletBalanceUsdt(), quote.payableUsdt());
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) paymentAttribution.beforeCash(prepared);
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0 && mapper.debitWalletUsdt(userId, quote.payableUsdt()) != 1) {
            throw new BizException(409, "TRADEIN_WALLET_CONFLICT");
        }
        if ((!VerifiedPurchasePayment.active() && (quote.payableUsdt().signum() > 0
                ? paymentAttribution.insertLedger(prepared, quote.payableUsdt(), balanceAfter,
                        "E3 capacity keep purchase wallet payment")
                : mapper.insertCapacityKeepWalletLedger(orderNo, userId, quote.payableUsdt(), balanceAfter)) != 1)
                || mapper.decrementTargetStock(target.id()) != 1) {
            throw new BizException(409, "CAPACITY_KEEP_PAYMENT_CONFLICT");
        }

        AppTradeinMapper.PaidOrderWrite order = new AppTradeinMapper.PaidOrderWrite(
                userId, orderNo, target.id(), target.productNo(), target.name(),
                quote.targetPriceUsdt(), BigDecimal.ZERO.setScale(6), quote.payableUsdt(), null, activate);
        if (mapper.insertCapacityKeepOrder(order) != 1 || mapper.insertPaidOrderItem(order) != 1) {
            throw new BizException(409, "CAPACITY_KEEP_ORDER_CREATE_CONFLICT");
        }
        if (hardwareQuota != null) HardwareQuotaPurchaseGuard.record(mapper, hardwareQuota, userId, orderNo);
        AppTradeinMapper.DeliveredDeviceWrite delivered = new AppTradeinMapper.DeliveredDeviceWrite(
                userId, orderNo, target.id(), target.productNo(), target.tier(), instanceNo, target.name(),
                target.deviceType(), target.generation(), target.gpuModel(), target.vramTotalGb(),
                nz(target.hashrate()), nz(target.dailyUsdt()), nz(target.dailyNex()), quote.targetPriceUsdt(), activate);
        if (mapper.insertCapacityKeepTargetDevice(delivered, hostingCenter) != 1) {
            throw new BizException(409, "CAPACITY_KEEP_TARGET_DELIVERY_CONFLICT");
        }
        Long targetDeviceId = mapper.findDeviceIdByInstanceNo(instanceNo);
        if (targetDeviceId == null || targetDeviceId <= 0) {
            throw new BizException(409, "CAPACITY_KEEP_TARGET_DELIVERY_NOT_FOUND");
        }

        String deviceStatus = activate ? "ACTIVE" : "INACTIVE";
        Map<String, Object> event = linked(
                "operationNo", operationNo, "orderNo", orderNo, "targetDeviceId", targetDeviceId,
                "targetProductNo", target.productNo(), "walletDebitUsdt", VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt(),
                "deviceStatus", deviceStatus);
        outboxService.publishUserEvent(
                "ORDER", orderNo, "checkout.completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), linked(
                        "orderId", orderNo, "orderNo", orderNo, "orderSubtotalUsdt", quote.payableUsdt()));
        outboxService.publishUserEvent(
                "DEVICE_ORDER", orderNo, "device.purchase_completed", userId, normalizePhase(attribution.phase()),
                attribution.accountAgeMonths(), attribution.cohort(), linked("orderId", orderNo));
        auditLogService.recordRequiredForTrustedActor(AuditLogWriteRequest.builder()
                .action("USER_CAPACITY_KEEP_PURCHASE_COMPLETED")
                .resourceType("DEVICE_ORDER").resourceId(operationNo).bizNo(orderNo)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .method("POST").path("/api/app/trade-in/capacity-keep")
                .result("SUCCESS").riskLevel("HIGH")
                .detail(linked("idempotencyKey", idempotencyKey.trim(), "decisionSource", "server", "after", event))
                .build());
        if (!VerifiedPurchasePayment.active() && quote.payableUsdt().signum() > 0) paymentAttribution.record(prepared);
        return ApiResult.ok(new AppCapacityKeepSubmitResponse(
                operationNo, orderNo, targetDeviceId, deviceStatus, "COMPLETED",
                VerifiedPurchasePayment.active() ? BigDecimal.ZERO : quote.payableUsdt(), balanceAfter));
    }

    private AppCapacityReplaceQuoteResponse evaluateCapacity(
            Long userId, String targetProductNo, boolean locked, boolean legacyReplacement,
            PurchaseQuotaReservation reservation) {
        int activeDevices = Math.max(0, locked ? mapper.lockActiveDeviceCount(userId) : mapper.countActiveDevices(userId));
        int slotCap = Math.max(1, locked ? mapper.lockDeviceSlotCap() : mapper.deviceSlotCap());
        AppTradeinMapper.TargetProduct target = locked
                ? mapper.lockTargetProduct(null, targetProductNo)
                : mapper.findTargetProduct(null, targetProductNo);
        if (target == null || !finiteTarget(target) || target.priceUsdt() == null || target.priceUsdt().signum() <= 0
                || target.stock() == null || target.stock() < 1) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_ACTIVE");
        }
        requireTradeinReleased(target, policy());
        requirePurchaseEligibility(userId, target, locked, reservation);
        BigDecimal targetPrice = money(target.priceUsdt());
        BigDecimal wallet = nz(locked ? mapper.lockWalletBalanceUsdt(userId) : mapper.walletBalanceUsdt(userId));
        AppTradeinMapper.SourceDevice source = null;
        int trial = locked ? mapper.lockReservedTrialSlotCount(userId) : mapper.reservedTrialSlotCount(userId);
        int reserved = Math.max(0, locked ? mapper.lockReservedDeviceOrderCount(userId) : mapper.reservedDeviceOrderCount(userId));
        int assignableSlots = (int) Math.max(0, slotCap - (long) activeDevices - reserved - trial);
        String decision = assignableSlots == 0 ? "INVENTORY_ONLY" : "CAPACITY_AVAILABLE";
        if (assignableSlots == 0 && legacyReplacement) {
            source = locked ? currentReplacementSource(mapper.lockCapacityReplacementSources(userId)) : currentReplacementSource(mapper.findCapacityReplacementSources(userId));
            decision = source == null ? "NO_ACTIVE_DEVICE" : "REPLACE_REQUIRED";
        }
        return new AppCapacityReplaceQuoteResponse(
                decision, activeDevices, slotCap, assignableSlots,
                source == null ? null : source.id(), source == null ? null : source.productName(),
                target.id(), target.productNo(), target.name(), targetPrice, targetPrice, wallet,
                wallet.compareTo(targetPrice) >= 0, "server");
    }

    private Evaluation evaluate(
            Long userId, Long sourceDeviceId, Long targetProductId, String targetProductNo, boolean locked,
            PurchaseQuotaReservation reservation, boolean legacyTradeinPricing) {
        TradeinPolicy policy = policy();
        if (!policy.enabled()) throw new BizException(409, "TRADEIN_DISABLED");
        requireEligibility(mapper.userLevel(userId), policy.eligibility());

        AppTradeinMapper.SourceDevice source = locked
                ? mapper.lockSourceDevice(userId, sourceDeviceId)
                : mapper.findSourceDevice(userId, sourceDeviceId);
        if (source == null) throw new BizException(409, "TRADEIN_SOURCE_NOT_ACTIVE_OR_NOT_OWNED");
        if (source.productId() == null || source.productId() <= 0
                || source.actualPaidUsdt() == null || source.actualPaidUsdt().signum() <= 0) {
            throw new BizException(409, "TRADEIN_SOURCE_PAID_PRICE_UNAVAILABLE");
        }
        String productNo = normalizeProductNo(targetProductNo);
        AppTradeinMapper.TargetProduct target = locked
                ? mapper.lockTargetProduct(targetProductId, productNo)
                : mapper.findTargetProduct(targetProductId, productNo);
        if (target == null || target.priceUsdt() == null || target.priceUsdt().signum() <= 0) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_ACTIVE");
        }
        if (target.id().equals(source.productId())) {
            throw new BizException(409, "TRADEIN_TARGET_MUST_DIFFER");
        }
        if (!finiteTarget(target) || target.stock() == null || target.stock() < 1) {
            throw new BizException(409, "TRADEIN_TARGET_OUT_OF_STOCK");
        }
        requireTradeinReleased(target, policy);
        requirePurchaseEligibility(userId, target, locked, reservation);

        BigDecimal sourcePaid = money(source.actualPaidUsdt());
        BigDecimal sourceCurrentPrice = legacyTradeinPricing ? null
                : money(locked ? mapper.lockSourceCurrentPrice(source.productId()) : source.currentPriceUsdt());
        BigDecimal creditBase = legacyTradeinPricing ? sourcePaid : sourceCurrentPrice;
        BigDecimal targetPrice = money(target.priceUsdt());
        String priceFailure = tradeinPriceFailure(policy, creditBase, targetPrice);
        if (priceFailure != null) {
            throw new BizException(409, "TRADEIN_" + priceFailure);
        }
        BigDecimal output = money(nz(mapper.cumulativeDeviceOutputUsdt(source.id())));
        TradeinCredit credit = tradeinCredit(policy, creditBase, targetPrice, output);
        BigDecimal payable = targetPrice.subtract(credit.discount()).setScale(6, RoundingMode.HALF_UP);
        BigDecimal wallet = nz(locked ? mapper.lockWalletBalanceUsdt(userId) : mapper.walletBalanceUsdt(userId));
        BigDecimal shortfall = payable.subtract(wallet).max(BigDecimal.ZERO);
        AppTradeinQuoteResponse response = new AppTradeinQuoteResponse(
                source.id(), source.productName(), target.id(), target.productNo(), target.name(), sourcePaid,
                sourceCurrentPrice, output,
                credit.ratio(), credit.rate(), credit.discount(), targetPrice, payable, wallet, shortfall,
                shortfall.signum() == 0, false, legacyTradeinPricing
                        ? "nx_compute_receipt + source paid price + nx_compute_e3_config"
                        : "nx_compute_receipt + nx_product.price_usdt + nx_compute_e3_config",
                source.rowVersion(), source.activated() ? "ACTIVE" : "INACTIVE");
        return new Evaluation(source, target, response);
    }

    private void requireReleased(AppTradeinMapper.TargetProduct target) {
        StorefrontProductReleasePolicy.Decision release =
                productReleasePolicy.evaluate(target.productNo(), target.unlockPhase());
        if (release == null || !release.available()) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_RELEASED");
        }
    }

    private void requireTradeinReleased(AppTradeinMapper.TargetProduct target, TradeinPolicy policy) {
        StorefrontProductReleasePolicy.Decision release =
                productReleasePolicy.evaluateTradein(target.productNo(), target.unlockPhase(),
                        policy.earlyAccessEnabled(), policy.earlyAccessLeadDays());
        if (release == null || !release.available()) {
            throw new BizException(409, "TRADEIN_TARGET_NOT_RELEASED");
        }
    }

    private void requirePurchaseEligibility(Long userId, AppTradeinMapper.TargetProduct target,
                                            boolean locked, PurchaseQuotaReservation reservation) {
        if (reservation != null) {
            reservation.requireSingle(target.id(), target.productNo());
            return;
        }
        GateQuota gate = locked ? mapper.lockGateQuota(target.productNo()) : mapper.findGateQuota(target.productNo());
        StorefrontPurchaseGatePolicy.Decision decision = purchaseDecision(userId, gate);
        if (!decision.allowed()) throw new BizException(403, decision.code());
    }

    private void reservePurchaseQuotaAtSettlement(Long userId, String productNo) {
        GateQuota gate = mapper.lockGateQuota(productNo);
        if (gate == null || !StringUtils.hasText(gate.gateJson())) return;
        StorefrontPurchaseGatePolicy.Decision decision = purchaseDecision(userId, gate);
        if (!decision.allowed()) throw new BizException(403, decision.code());
        if (purchaseGatePolicy.hasQuota(gate.gateJson())
                && mapper.consumePurchaseQuota(gate.skuId(), 1, gate.generation()) != 1) {
            throw new BizException(409, "PURCHASE_GATE_SOLD_OUT");
        }
    }

    private StorefrontPurchaseGatePolicy.Decision purchaseDecision(Long userId, GateQuota gate) {
        if (gate == null || !StringUtils.hasText(gate.gateJson())) return StorefrontPurchaseGatePolicy.Decision.open();
        AppTradeinMapper.PurchaseGateFacts facts = mapper.purchaseGateFacts(userId);
        try {
            return purchaseGatePolicy.evaluate(gate.gateJson(), facts == null ? null : new StorefrontPurchaseGatePolicy.Facts(
                    facts.rank() == null ? 0 : facts.rank(),
                    facts.activeDirect() == null ? 0 : facts.activeDirect(),
                    facts.teamComputePoints() == null ? BigDecimal.ZERO : facts.teamComputePoints()), gate.held());
        } catch (IllegalArgumentException ex) {
            return StorefrontPurchaseGatePolicy.Decision.closed("PURCHASE_GATE_FACTS_INVALID");
        }
    }

    private TradeinPolicy policy() {
        List<AppTradeinMapper.ConfigRow> rows = mapper.listTradeinConfig();
        Map<String, String> values = new LinkedHashMap<>();
        if (rows != null) {
            for (AppTradeinMapper.ConfigRow row : rows) {
                if (row != null && StringUtils.hasText(row.configKey()) && row.configValue() != null) {
                    values.put(row.configKey(), row.configValue().trim());
                }
            }
        }
        if (!values.keySet().containsAll(REQUIRED_CONFIG)) {
            throw new BizException(503, "E3_TRADEIN_CONFIG_INCOMPLETE");
        }
        List<BigDecimal> cuts = List.of(
                decimal(values, "tradeinLadderCut1"), decimal(values, "tradeinLadderCut2"),
                decimal(values, "tradeinLadderCut3"), decimal(values, "tradeinLadderCut4"));
        List<BigDecimal> credits = List.of(
                decimal(values, "tradeinLadderCredit1"), decimal(values, "tradeinLadderCredit2"),
                decimal(values, "tradeinLadderCredit3"), decimal(values, "tradeinLadderCredit4"),
                decimal(values, "tradeinLadderCredit5"));
        if (!strictlyIncreasing(cuts) || !strictlyDecreasing(credits)
                || cuts.get(0).signum() < 0 || cuts.get(3).compareTo(BigDecimal.valueOf(100)) > 0
                || credits.stream().anyMatch(value -> value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0)) {
            throw new BizException(503, "E3_TRADEIN_LADDER_INVALID");
        }
        int earlyAccessLeadDays;
        try {
            earlyAccessLeadDays = Integer.parseInt(values.get("earlyAccessLeadDays"));
        } catch (RuntimeException ex) {
            throw new BizException(503, "E3_TRADEIN_MAX_DEVICES_INVALID");
        }
        if (!EARLY_ACCESS_LEAD_DAY_OPTIONS.contains(earlyAccessLeadDays)) {
            throw new BizException(503, "E3_EARLY_ACCESS_LEAD_DAYS_INVALID");
        }
        // BUG-522: 资格档位按稳定代码读取；历史存量中文值映射到同一代码，未知值仍按原口径拒绝。
        String eligibility = ffdd.opsconsole.device.domain.TradeinEligibility.codeOf(values.get("eligibility"));
        if (eligibility == null) {
            throw new BizException(503, "E3_TRADEIN_ELIGIBILITY_INVALID");
        }
        return new TradeinPolicy(
                bool(values.get("tradeinEnabled"), "E3_TRADEIN_ENABLED_INVALID"), eligibility,
                cuts, credits, bool(values.get("tradeinRequireHigherPrice"), "E3_TRADEIN_PRICE_GATE_INVALID"),
                bool(values.get("earlyAccessEnabled"), "E3_EARLY_ACCESS_ENABLED_INVALID"),
                earlyAccessLeadDays);
    }

    public static void requireExpectedAmounts(BigDecimal expectedPayable, BigDecimal expectedDiscount,
                                              AppTradeinQuoteResponse quote) {
        if ((expectedPayable != null && expectedPayable.setScale(6, RoundingMode.HALF_UP).compareTo(quote.payableUsdt()) != 0)
                || (expectedDiscount != null && expectedDiscount.setScale(6, RoundingMode.HALF_UP).compareTo(quote.discountUsdt()) != 0)) {
            throw new BizException(409, "TRADEIN_QUOTE_CHANGED");
        }
    }

    private String tradeinPriceFailure(TradeinPolicy policy, BigDecimal sourceCurrentPrice, BigDecimal targetPrice) {
        if (sourceCurrentPrice.signum() <= 0) return "SOURCE_CURRENT_PRICE_UNAVAILABLE";
        if (policy.requireHigherPrice() && targetPrice.compareTo(sourceCurrentPrice) <= 0) {
            return "HIGHER_PRICE_REQUIRED";
        }
        return null;
    }

    private TradeinCredit tradeinCredit(
            TradeinPolicy policy, BigDecimal sourceCurrentPrice, BigDecimal targetPrice, BigDecimal output) {
        BigDecimal ratio = output.multiply(BigDecimal.valueOf(100))
                .divide(sourceCurrentPrice, 6, RoundingMode.HALF_UP);
        BigDecimal rate = creditRate(policy, ratio);
        BigDecimal discount = sourceCurrentPrice.multiply(rate)
                .divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP)
                .min(targetPrice);
        return new TradeinCredit(ratio, rate, discount);
    }

    private record TradeinCredit(BigDecimal ratio, BigDecimal rate, BigDecimal discount) { }

    private record RankedSource(AppTradeinEligibilityResponse.Source source, BigDecimal discount) { }

    private BigDecimal creditRate(TradeinPolicy policy, BigDecimal ratio) {
        for (int i = 0; i < policy.cuts().size(); i++) {
            // Admin/App wording defines [0, cut1), [cut1, cut2) ... [cut4, +inf).
            // Equality therefore belongs to the next band, not the previous one.
            if (ratio.compareTo(policy.cuts().get(i)) < 0) return policy.credits().get(i);
        }
        return policy.credits().get(policy.credits().size() - 1);
    }

    private void requireEligibility(String userLevel, String eligibility) {
        if (!isEligible(userLevel, eligibility)) {
            throw new BizException(403, "TRADEIN_ELIGIBILITY_NOT_MET");
        }
    }

    private boolean isEligible(String userLevel, String eligibility) {
        String code = ffdd.opsconsole.device.domain.TradeinEligibility.codeOf(eligibility);
        // 全部用户：任何用户都通过（保持原语义，不看等级是否可解析）。
        if (ffdd.opsconsole.device.domain.TradeinEligibility.ALL.equals(code)) return true;
        Integer minLevel = ffdd.opsconsole.device.domain.TradeinEligibility.minLevelOf(code);
        Matcher actual = Pattern.compile("^L([1-9][0-9]*)$").matcher(StringUtils.hasText(userLevel) ? userLevel.trim() : "");
        return minLevel != null && actual.matches() && Integer.parseInt(actual.group(1)) >= minLevel;
    }

    private String requireEligibilityTargetNo(String targetProductNo) {
        String normalized = normalizeProductNo(targetProductNo);
        if (normalized == null || !normalized.matches("[A-Za-z0-9._:-]{1,64}")) {
            throw new BizException(422, "TRADEIN_TARGET_REQUIRED");
        }
        return normalized;
    }

    private AppTradeinEligibilityResponse eligibilityResponse(
            TradeinPolicy policy,
            boolean eligible,
            String decisionCode,
            AppTradeinMapper.TargetProduct target,
            String targetProductNo,
            List<AppTradeinEligibilityResponse.Source> sources) {
        return new AppTradeinEligibilityResponse(
                policy.enabled(), eligible, decisionCode,
                target == null ? null : target.id(),
                target == null ? targetProductNo : target.productNo(),
                target == null ? null : target.name(),
                target == null ? null : money(target.priceUsdt()),
                policy.requireHigherPrice(), MAX_DEVICES_PER_ORDER, sources, "server");
    }

    private AppTradeinEligibilityResponse.Source eligibilitySource(
            AppTradeinMapper.SourceDevice source,
            AppTradeinMapper.TargetProduct target,
            TradeinPolicy policy) {
        String reasonCode;
        if (source == null || source.productId() == null || source.productId() <= 0
                || source.actualPaidUsdt() == null || source.actualPaidUsdt().signum() <= 0) {
            reasonCode = "SOURCE_PAID_PRICE_UNAVAILABLE";
        } else if (target.id().equals(source.productId())) {
            reasonCode = "TARGET_MUST_DIFFER";
        } else {
            reasonCode = tradeinPriceFailure(policy, money(source.currentPriceUsdt()), money(target.priceUsdt()));
        }
        return new AppTradeinEligibilityResponse.Source(
                source == null ? null : source.id(), source == null ? null : source.productName(),
                reasonCode == null, reasonCode == null ? "OK" : reasonCode);
    }

    private BigDecimal decimal(Map<String, String> values, String key) {
        try {
            return new BigDecimal(values.get(key));
        } catch (RuntimeException ex) {
            throw new BizException(503, "E3_TRADEIN_CONFIG_VALUE_INVALID");
        }
    }

    private boolean bool(String value, String error) {
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) return true;
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) return false;
        throw new BizException(503, error);
    }

    private boolean strictlyIncreasing(List<BigDecimal> values) {
        for (int i = 1; i < values.size(); i++) if (values.get(i - 1).compareTo(values.get(i)) >= 0) return false;
        return true;
    }

    private boolean strictlyDecreasing(List<BigDecimal> values) {
        for (int i = 1; i < values.size(); i++) if (values.get(i - 1).compareTo(values.get(i)) <= 0) return false;
        return true;
    }

    private void requireCanonicalTradeinUser(Long userId) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        int expectedEnvironment = expectedUserEnvironment();
        Integer sandbox = mapper.activeUserEnvironment(userId);
        if (sandbox == null) throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        if (sandbox != expectedEnvironment) {
            throw new BizException(403, expectedEnvironment == 1
                    ? "TRADEIN_DEVELOPMENT_USER_REQUIRED"
                    : "TRADEIN_PRODUCTION_USER_REQUIRED");
        }
    }

    private boolean finiteTarget(AppTradeinMapper.TargetProduct target) {
        return target != null
                && ProductInventoryMode.FINITE == ProductInventoryMode.parse(target.inventoryMode())
                && StringUtils.hasText(target.deviceType())
                && !"SHARE".equalsIgnoreCase(target.deviceType());
    }

    /**
     * Development and production both use the canonical wallet, stock and order rail.
     */
    private int expectedUserEnvironment() {
        if (fundsSandboxProfileGuard != null && fundsSandboxProfileGuard.isStrictProductionRuntime()) return 0;
        throw new BizException(503, "TRADEIN_RUNTIME_UNAVAILABLE");
    }

    private void requireProductionTradeinUser(Long userId) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        Integer sandbox = mapper.activeUserEnvironment(userId);
        if (sandbox == null) throw new BizException(404, "TRADEIN_USER_NOT_FOUND");
        if (sandbox != 0) throw new BizException(409, "TRADEIN_SANDBOX_UNAVAILABLE");
    }

    private void requireProductionTradeinAvailable() {
        if (fundsSandboxProfileGuard == null || fundsSandboxProfileGuard.isLocalSandboxEnabled()) {
            throw new BizException(409, "TRADEIN_LOCAL_SANDBOX_UNAVAILABLE");
        }
        if (!fundsSandboxProfileGuard.isStrictProductionRuntime()) {
            throw new BizException(503, "TRADEIN_RUNTIME_UNAVAILABLE");
        }
    }

    private void requireRequest(Long sourceDeviceId, Long targetProductId, String targetProductNo) {
        boolean validId = targetProductId != null && targetProductId > 0;
        boolean validNo = StringUtils.hasText(targetProductNo)
                && targetProductNo.trim().matches("[A-Za-z0-9._:-]{1,64}");
        if (sourceDeviceId == null || sourceDeviceId <= 0 || (!validId && !validNo)
                || (targetProductId != null && !validId)
                || (StringUtils.hasText(targetProductNo) && !validNo)) {
            throw new BizException(422, "TRADEIN_SOURCE_AND_TARGET_REQUIRED");
        }
    }

    private String normalizeProductNo(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String requireTargetProductNo(String value) {
        String normalized = normalizeProductNo(value);
        if (normalized == null || !normalized.matches("[A-Za-z0-9._:-]{1,64}")) {
            throw new BizException(422, "CAPACITY_REPLACEMENT_TARGET_REQUIRED");
        }
        return normalized;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<AppTradeinSubmitResponse> executeOnce(
            Long userId, String idempotencyKey, AppTradeinSubmitRequest request,
            Supplier<ApiResult<AppTradeinSubmitResponse>> action) {
        return (ApiResult<AppTradeinSubmitResponse>) (ApiResult) idempotencyService.execute(
                "APP:E3_TRADEIN_SUBMIT:USER:" + userId, idempotencyKey,
                sha256(String.valueOf(request)), ApiResult.class, (Supplier) action);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<AppTradeinSubmitResponse> executeCapacityOnce(
            Long userId, String idempotencyKey, AppCapacityReplaceSubmitRequest request,
            Supplier<ApiResult<AppTradeinSubmitResponse>> action) {
        return (ApiResult<AppTradeinSubmitResponse>) (ApiResult) idempotencyService.execute(
                "APP:E3_CAPACITY_REPLACE:USER:" + userId, idempotencyKey,
                sha256(String.valueOf(request)), ApiResult.class, (Supplier) action);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<AppCapacityKeepSubmitResponse> executeCapacityKeepOnce(
            Long userId, String idempotencyKey, AppCapacityKeepSubmitRequest request,
            Supplier<ApiResult<AppCapacityKeepSubmitResponse>> action) {
        return (ApiResult<AppCapacityKeepSubmitResponse>) (ApiResult) idempotencyService.executeRetained(
                "APP:E3_CAPACITY_KEEP:USER:" + userId, idempotencyKey,
                sha256(String.valueOf(request)), ApiResult.class, (Supplier) action);
    }

    private String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String normalizePhase(String value) {
        String normalized = StringUtils.hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : "P1";
        if (normalized.matches("[1-6]")) normalized = "P" + normalized;
        return normalized.matches("P[1-6]") ? normalized : "P1";
    }

    private BigDecimal walletBalanceAfterPayment(BigDecimal wallet, BigDecimal payable) {
        // External receipts retain their six-decimal format. Wallet ledgers must match the exact debit.
        return VerifiedPurchasePayment.active() ? money(wallet) : wallet.subtract(payable);
    }

    private BigDecimal money(BigDecimal value) {
        return nz(value).setScale(6, RoundingMode.HALF_UP);
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    private record TradeinPolicy(
            boolean enabled, String eligibility, List<BigDecimal> cuts, List<BigDecimal> credits,
            boolean requireHigherPrice,
            boolean earlyAccessEnabled, int earlyAccessLeadDays) {
    }

    private record Evaluation(
            AppTradeinMapper.SourceDevice source,
            AppTradeinMapper.TargetProduct target,
            AppTradeinQuoteResponse response) {
    }
    private AppTradeinMapper.SourceDevice currentReplacementSource(List<AppTradeinMapper.SourceDevice> candidates) {
        var current=monthlyTargetReads.projections(candidates.stream().map(AppTradeinMapper.SourceDevice::id).toList());
        return candidates.stream().min(java.util.Comparator
            .comparing((AppTradeinMapper.SourceDevice d)->current.get(d.id()).daily()==null?BigDecimal.ZERO:current.get(d.id()).daily())
            .thenComparing(AppTradeinMapper.SourceDevice::id)).orElse(null);
    }
}
