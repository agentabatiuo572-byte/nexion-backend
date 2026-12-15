package ffdd.opsconsole.shared.canonical;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotOrderService;
import ffdd.opsconsole.user.application.RobotDeviceService;
import ffdd.opsconsole.user.application.RobotTrialService;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import ffdd.opsconsole.promotion.web.PromotionItemImages;
import ffdd.opsconsole.commerce.application.CommerceSandboxTrialService;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.growth.application.AppTrialLifecycleService;
import ffdd.opsconsole.growth.application.H3WeeklyParticipationObservationService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.access.prepost.PreAuthorize;

@RestController
@RequiredArgsConstructor
public class AppCanonicalBoundaryController {
    private final AppCanonicalBoundaryService service;
    @Autowired
    private ffdd.opsconsole.device.application.GiftTrialDeviceService giftTrials;
    private final AppTrialLifecycleService trialLifecycleService;
    private RobotTrialService robotTrials;
    private final H3WeeklyParticipationObservationService h3WeeklyParticipationObservationService;
    private final AppBundleOrderService bundleOrderService;
    private final CommerceSandboxTrialService sandboxTrialService;
    private final FundsSandboxProfileGuard profileGuard;
    private RobotOrderService robotOrders;
    private RobotDeviceService robotDevices;
    @Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotQuestService robotQuests;

    @Autowired(required = false)
    void setRobotTrials(RobotTrialService robotTrials) {
        this.robotTrials = robotTrials;
    }

    @Autowired(required = false)
    void setRobotOrders(RobotOrderService robotOrders) {
        this.robotOrders = robotOrders;
    }

    @Autowired(required = false)
    void setRobotDevices(RobotDeviceService robotDevices) {
        this.robotDevices = robotDevices;
    }

    @GetMapping("/api/store/purchase-eligibility")
    public ApiResult<Map<String, Object>> purchaseEligibility(
            @RequestParam String productNo, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robotOrders.eligibility(Long.parseLong(authentication.getName()), productNo));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.purchaseEligibility(userId, productNo);
    }

    @PostMapping("/api/store/products/{productNo}/detail-observation")
    public ApiResult<Map<String, Object>> observeStorefrontProductDetail(
            @PathVariable String productNo, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotQuests != null) {
            return robotQuests.observeStoreDetail(Long.parseLong(authentication.getName()), productNo);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : h3WeeklyParticipationObservationService.observeStorefrontProductDetail(userId, productNo);
    }
    @GetMapping("/api/trial/eligibility")
    public ApiResult<Map<String, Object>> trialEligibility(
            @RequestParam(required = false) String clientStatus, Authentication authentication) {
        if (ffdd.opsconsole.auth.application.RobotAppSessionService.isRobot(authentication)) {
            return robotTrials.state(Long.parseLong(authentication.getName()));
        }
        Long userId = userId(authentication);
        if (userId == null) return forbidden();
        ApiResult<Map<String, Object>> result = trialLifecycleService.state(userId);
        if (clientStatus != null && result.getData() != null) {
            String serverState = String.valueOf(result.getData().get("state"));
            if (!serverState.equalsIgnoreCase(clientStatus.trim())) {
                String reason = String.valueOf(result.getData().get("eligibilityReason"));
                return switch (reason) {
                    case "in-progress", "converted", "used" -> service.rejectTrialStateTamper(userId, true);
                    default -> service.rejectTrialStateTamper(userId);
                };
            }
        }
        return result;
    }

    @GetMapping("/api/security/state")
    public ApiResult<Map<String, Object>> securityState(
            @RequestParam(required = false) Boolean clientTwoFactorEnabled, Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.securityState(userId, clientTwoFactorEnabled);
    }

    @GetMapping("/api/product/phase")
    public ApiResult<Map<String, Object>> productPhase(
            @RequestParam(required = false) String clientPinned,
            @RequestParam(name = "dev", defaultValue = "false") String dev,
            Authentication authentication) {
        boolean devMode = "1".equals(dev) || "true".equalsIgnoreCase(dev);
        if (RobotAppSessionService.isRobot(authentication)) {
            return service.robotProductPhase(clientPinned, devMode);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.productPhase(userId, clientPinned, devMode);
    }

    @GetMapping("/api/devices/gift-trials/{deviceId}")
    public ApiResult<Map<String, Object>> giftTrial(@PathVariable Long deviceId, Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : ApiResult.ok(giftTrials.detail(userId, deviceId));
    }

    @PostMapping("/api/devices/activate")
    public ApiResult<Map<String, Object>> activateDevice(
            @RequestBody DeviceActivateRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.activateDevice(userId, request.deviceId(), request.expectedVersion(), request.clientMaxDevices(), idempotencyKey);
    }

    @PostMapping("/api/device/{deviceId}/deactivate")
    public ApiResult<Map<String, Object>> deactivateDevice(
            @PathVariable Long deviceId,
            @RequestBody DeviceDeactivateRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.deactivateDevice(userId, deviceId, request.expectedVersion(), idempotencyKey);
    }

    @PostMapping("/api/devices/slot-replacement")
    public ApiResult<Map<String, Object>> replaceDevice(
            @RequestBody DeviceReplacementRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.replaceDevice(userId, request.oldDeviceId(),
                request.newDeviceId(), request.oldExpectedVersion(), request.newExpectedVersion(), key, false);
    }

    @PostMapping("/api/devices/slot-replacement/cancel")
    public ApiResult<Map<String, Object>> cancelDeviceReplacement(
            @RequestBody DeviceReplacementRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.replaceDevice(userId, request.oldDeviceId(),
                request.newDeviceId(), request.oldExpectedVersion(), request.newExpectedVersion(), key, true);
    }

    @PostMapping("/api/device/{deviceId}/deactivate-after-task")
    public ApiResult<Map<String, Object>> deactivateAfterTask(
            @PathVariable Long deviceId,
            @RequestBody DeviceDeactivateRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.deactivateAfterTask(userId, deviceId, request.expectedVersion(), idempotencyKey);
    }

    @GetMapping("/api/devices/earnings")
    public ApiResult<Map<String, Object>> deviceEarnings(
            @RequestParam(name = "_devSeedLegacyDevice", defaultValue = "false") boolean seedLegacyDevice,
            @RequestParam(name = "_devFastForwardAll", defaultValue = "false") boolean fastForwardAll,
            @RequestParam(name = "_devBumpEarningsTotal", required = false) BigDecimal bumpedEarningsTotal,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            if (seedLegacyDevice || fastForwardAll || bumpedEarningsTotal != null) return ApiResult.fail(403, "DEV_SEED_STATE_REJECTED");
            String session = (String) ((Map<?, ?>) authentication.getDetails()).get("sessionId");
            return ApiResult.ok(robotDevices.appFleet(Long.parseLong(authentication.getName()), session));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.deviceEarnings(userId, seedLegacyDevice, fastForwardAll, bumpedEarningsTotal);
    }

    @PostMapping("/api/auth/otp/verify")
    public ApiResult<Map<String, Object>> verifyOtp(
            @RequestBody OtpVerifyRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.verifyOtp(userId, request.challengeNo(), request.code(), request.clientRegexAccepted(), idempotencyKey);
    }

    @PostMapping("/api/wallet/bills")
    public ApiResult<Map<String, Object>> pushClientBill(
            @RequestBody Map<String, Object> request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.pushClientBill(userId, request, idempotencyKey);
    }

    @PostMapping("/api/orders")
    @PromotionItemImages
    public ApiResult<Map<String, Object>> createOrder(
            @RequestBody OrderCreateRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotOrders.create(Long.parseLong(authentication.getName()), request, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.createOrder(userId, request.orderNo(), request.productId(), request.productNo(),
                        request.quantity(), request.voucherId(), request.promotionQuoteId(),
                        request.expectedAmountUsdt(), idempotencyKey);
    }

    /** Owner-only read of an ordinary create command; never creates or charges an order. */
    @GetMapping("/api/orders/commands")
    public ApiResult<Map<String, Object>> orderCreateCommand(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotOrders.readCreate(Long.parseLong(authentication.getName()), idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.orderCreateCommand(userId, idempotencyKey);
    }

    @PostMapping("/api/orders/bundle")
    @PromotionItemImages
    public ApiResult<Map<String, Object>> createBundleOrder(
            @RequestBody BundleOrderCreateRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotOrders.createBundle(Long.parseLong(authentication.getName()), request, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : bundleOrderService.create(
                userId,
                request == null ? null : request.productNos(),
                request == null ? null : request.items(),
                request == null ? null : request.policyVersion(),
                request == null ? null : request.expectedAmountUsdt(),
                request == null ? null : request.promotionQuoteId(),
                idempotencyKey);
    }

    @GetMapping("/api/store/bundle-discount")
    public ApiResult<Map<String, Object>> bundleDiscountPolicy() {
        return bundleOrderService.discountPolicy();
    }

    @GetMapping("/api/orders")
    public ApiResult<Map<String, Object>> orders(
            @RequestParam(required = false) String beforeOrderNo,
            @RequestParam(required = false) Integer pageSize,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robotOrders.list(Long.parseLong(authentication.getName()), beforeOrderNo, pageSize));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.orders(userId, beforeOrderNo, pageSize);
    }

    // Preserve the direct-call contract used by narrow controller tests and internal callers.
    ApiResult<Map<String, Object>> orders(Authentication authentication) {
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.orders(userId);
    }

    @PostMapping("/api/trial/charge")
    public ApiResult<Map<String, Object>> chargeTrial(
            @RequestBody(required = false) TrialChargeRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        if (userId == null) return forbidden();
        if (sandboxTrialService != null && sandboxTrialService.enabled()) {
            return ApiResult.fail(503, "TRIAL_CHARGE_SANDBOX_UNAVAILABLE");
        }
        if (!profileGuard.isStrictProductionRuntime()) {
            return ApiResult.fail(503, "TRIAL_RUNTIME_UNAVAILABLE");
        }
        TrialChargeRequest body = request == null ? new TrialChargeRequest(null, null) : request;
        if (body.chargeSucceeded() != null || body.chargeFailRate() != null) {
            // Keep the canonical rejection behind the same persistent idempotency scope as the
            // previous endpoint implementation. A lost 409 response retried with the same key
            // must not create a second J3/K4/B5 tamper event.
            return service.chargeTrial(
                    userId, body.chargeSucceeded(), body.chargeFailRate(), idempotencyKey);
        }
        return trialLifecycleService.charge(userId, idempotencyKey);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long value = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private ApiResult<Map<String, Object>> forbidden() {
        return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
    }

    public record DeviceActivateRequest(Long deviceId, Long expectedVersion, Integer clientMaxDevices) {
    }

    public record DeviceDeactivateRequest(Long expectedVersion) {
    }

    public record DeviceReplacementRequest(
            Long oldDeviceId, Long newDeviceId, Long oldExpectedVersion, Long newExpectedVersion) {}

    public record OtpVerifyRequest(String challengeNo, String code, Boolean clientRegexAccepted) {
    }

    public record OrderCreateRequest(
            String orderNo, Long productId, String productNo, Integer quantity, String voucherId, String promotionQuoteId,
            @JsonDeserialize(using = OrderAmountDeserializer.class) BigDecimal expectedAmountUsdt) {
        public OrderCreateRequest(String orderNo, Long productId, String productNo, Integer quantity, String voucherId,
                String promotionQuoteId) {
            this(orderNo, productId, productNo, quantity, voucherId, promotionQuoteId, null);
        }

        public OrderCreateRequest(String orderNo, Long productId, String productNo, Integer quantity, String voucherId) {
            this(orderNo, productId, productNo, quantity, voucherId, null);
        }
    }

    public static class OrderAmountDeserializer extends JsonDeserializer<BigDecimal> {
        private static final BigDecimal INVALID = BigDecimal.valueOf(-1);

        @Override
        public BigDecimal deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            String value = parser.getValueAsString();
            if (value == null) {
                parser.skipChildren();
                return INVALID;
            }
            try {
                return new BigDecimal(value.trim());
            } catch (NumberFormatException invalidAmount) {
                return INVALID;
            }
        }

        @Override
        public BigDecimal getNullValue(DeserializationContext context) {
            return INVALID;
        }

        @Override
        public BigDecimal getAbsentValue(DeserializationContext context) {
            // Older App builds omit the amount, while explicit null is invalid.
            return null;
        }
    }

    public record BundleOrderCreateRequest(java.util.List<String> productNos, Long policyVersion,
            BigDecimal expectedAmountUsdt, java.util.List<AppBundleOrderService.BundleItem> items, String promotionQuoteId) {
        public BundleOrderCreateRequest(java.util.List<String> productNos, Long policyVersion, BigDecimal expectedAmountUsdt) {
            this(productNos, policyVersion, expectedAmountUsdt, null, null);
        }
    }

    public record TrialChargeRequest(Boolean chargeSucceeded, BigDecimal chargeFailRate) {
    }
}
