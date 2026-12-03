package ffdd.opsconsole.finance.hdpay;

import static ffdd.opsconsole.finance.hdpay.HdPayGatewayException.EXPLICIT_CREATE_REJECTION;
import static ffdd.opsconsole.finance.hdpay.HdPayOrderMapper.CONFIRMED_QUERY_FAILURE;
import static ffdd.opsconsole.finance.hdpay.HdPayOrderMapper.PRE_SUBMISSION_EXPIRY;
import static ffdd.opsconsole.finance.hdpay.HdPayOrderMapper.isSubmissionUnknown;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.application.AppVietQrIntentService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class HdPayHostedDepositService {
    static final String SUBMISSION_RESERVED_MARKER = "_hdpaySubmissionReserved";
    private static final String CREATE_REJECTION_ACTION = "HDPAY_CREATE_REJECTED";
    private static final String CREATE_REJECTION_RESOURCE = "HDPAY_ORDER";
    private final AppVietQrIntentService legacy;
    private final HdPayProperties properties;
    private final HdPayGateway gateway;
    private final HdPayOrderMapper mapper;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private AllPayPayInGateway allPay;

    @Autowired
    void useAllPay(AllPayPayInGateway allPay) {
        this.allPay = allPay;
    }

    private boolean allPaySelected() {
        return allPay != null && allPay.selected();
    }

    public boolean newOrderProviderReady() {
        return allPaySelected() ? allPay.ready() : properties.ready();
    }

    private boolean hostedOrdersEnabled() {
        return properties.providerMode() || (allPay != null && allPay.callbackConfigured());
    }

    public ApiResult<Map<String, Object>> paymentConfig() {
        ApiResult<Map<String, Object>> result = legacy.hostedPaymentConfig();
        Map<String, Object> root = copy(result.getData());
        Map<String, Object> vietQr = copy(map(root.get("vietQr")));
        vietQr.put("paymentMode", "hosted");
        vietQr.put("enabled", Boolean.TRUE.equals(vietQr.get("enabled")) && newOrderProviderReady());
        root.put("vietQr", vietQr);
        return ApiResult.ok(root);
    }

    public ApiResult<Map<String, Object>> fxQuote(String fiat, String asset) {
        return legacy.fxQuote(fiat, asset);
    }

    public ApiResult<Map<String, Object>> create(
            Long userId, String idempotencyKey, BigDecimal amount, String clientIp) {
        requireReady();
        ApiResult<Map<String, Object>> canonical = legacy.createHosted(userId, idempotencyKey, amount);
        return submitPrepared(canonical.getData(), clientIp);
    }

    public ApiResult<Map<String, Object>> submitPrepared(
            Map<String, Object> canonical, String clientIp) {
        requireReady();
        Map<String, Object> view = copy(canonical);
        if ("COMMERCE_ORDER".equalsIgnoreCase(text(view.get("settlementTargetType")))
                || "COMMERCE_ORDER".equalsIgnoreCase(text(view.get("settlement_target_type")))
                || !text(view.get("targetOrderNo")).isEmpty()
                || !text(view.get("target_order_no")).isEmpty()) {
            // HDPay is a wallet top-up rail only. Fail before reading provider
            // state or making a network call so no internal caller can revive
            // the retired direct-commerce path.
            throw new BizException(409, "HDPAY_COMMERCE_DIRECT_PAYMENT_RETIRED");
        }
        if (!"hosted".equals(text(view.get("paymentMode")))) {
            throw new BizException(409, "VIETQR_PAYMENT_RAIL_CONFLICT");
        }
        boolean reservedByCommerceTransaction = Boolean.TRUE.equals(
                view.remove(SUBMISSION_RESERVED_MARKER));
        String merchantOrderId = text(view.get("intentNo"));
        BigDecimal amountVnd = decimal(view.get("vndAmount"));
        view = hostedView(view);
        Map<String, Object> existing = mapper.findByMerchantOrderId(merchantOrderId);
        if (reservedByCommerceTransaction) {
            if (existing == null || !"SUBMIT_UNKNOWN".equals(text(existing.get("submissionStatus")))) {
                throw new BizException(503, "HDPAY_ORDER_RESERVATION_LOST");
            }
            if (!futureInstant(view.get("expiresAt"))) {
                if (mapper.markRejected(merchantOrderId, PRE_SUBMISSION_EXPIRY) != 1) {
                    throw new BizException(503, "HDPAY_ORDER_STATE_CONFLICT");
                }
                throw new BizException(409, "HDPAY_ORDER_NOT_PAYABLE");
            }
            return submitPending(view, merchantOrderId, amountVnd, clientIp, false);
        }
        if (existing != null) {
            boolean waitingToSubmit = AllPayPayInGateway.PROVIDER.equals(existing.get("paymentProvider"))
                    && "PENDING".equals(existing.get("submissionStatus"));
            if (waitingToSubmit && allPay != null && allPay.ready()
                    && mapper.authorizeSubmissionIfIntentPayable(merchantOrderId) == 1) {
                return submitPending(view, merchantOrderId, amountVnd, clientIp, true);
            }
            return ApiResult.ok(resolveOrOverlay(view, existing));
        }

        boolean useAllPay = allPaySelected();
        String requestHash = submissionRequestHash(merchantOrderId, amountVnd);
        int inserted = useAllPay
                ? mapper.insertAllPayPending(merchantOrderId, amountVnd, requestHash)
                : mapper.insertPending(merchantOrderId, amountVnd, requestHash);
        if (inserted != 1) {
            Map<String, Object> concurrent = mapper.findByMerchantOrderId(merchantOrderId);
            if (concurrent == null) throw new BizException(503, "HDPAY_ORDER_READ_AFTER_WRITE_FAILED");
            return ApiResult.ok(resolveOrOverlay(view, concurrent));
        }
        if (mapper.authorizeSubmissionIfIntentPayable(merchantOrderId) != 1) {
            Map<String, Object> refreshed = refreshCredited(view, merchantOrderId);
            if ("credited".equals(text(refreshed.get("status")))) return ApiResult.ok(refreshed);
            throw new BizException(503, "HDPAY_ORDER_SUBMISSION_STATE_CONFLICT");
        }
        return submitPending(view, merchantOrderId, amountVnd, clientIp, useAllPay);
    }

    private ApiResult<Map<String, Object>> submitPending(
            Map<String, Object> view,
            String merchantOrderId,
            BigDecimal amountVnd,
            String clientIp, boolean useAllPay) {
        try {
            int saved;
            if (useAllPay) {
                var checkout = allPay.create(merchantOrderId, amountVnd);
                saved = mapper.markAllPayCreated(merchantOrderId, checkout.url(), checkout.orderNo());
            } else {
                var checkout = gateway.createPayOrder(new HdPayGateway.CreatePayOrder(merchantOrderId, amountVnd, clientIp));
                saved = mapper.markCreated(merchantOrderId, checkout.url());
            }
            if (saved != 1) {
                Map<String, Object> refreshed = refreshCredited(view, merchantOrderId);
                if ("credited".equals(text(refreshed.get("status")))) return ApiResult.ok(refreshed);
                throw new BizException(503, "HDPAY_ORDER_STATE_CONFLICT");
            }
            Map<String, Object> provider = mapper.findByMerchantOrderId(merchantOrderId);
            if (provider == null) throw new BizException(503, "HDPAY_ORDER_READ_AFTER_WRITE_FAILED");
            return ApiResult.ok(overlay(view, provider, true));
        } catch (HdPayGatewayException ex) {
            String error = safeError(ex.getMessage());
            if (ex.ambiguous() || !EXPLICIT_CREATE_REJECTION.equals(error)) {
                mapper.markSubmitUnknown(merchantOrderId, error);
                Map<String, Object> refreshed = refreshCredited(view, merchantOrderId);
                if ("credited".equals(text(refreshed.get("status")))) return ApiResult.ok(refreshed);
                throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
            }
            int rejected = mapper.markRejected(merchantOrderId, error);
            Map<String, Object> refreshed = refreshCredited(view, merchantOrderId);
            if ("credited".equals(text(refreshed.get("status")))) return ApiResult.ok(refreshed);
            if (rejected != 1) throw new BizException(503, "HDPAY_ORDER_STATE_CONFLICT");
            String reason = HttpHdPayGateway.publicBusinessReason(ex.providerReason());
            if (!reason.isEmpty()) {
                try {
                    Map<String, Object> provider = mapper.findByMerchantOrderId(merchantOrderId);
                    recordCreateRejection(merchantOrderId, reason, provider);
                    String savedReason = readCreateRejectionReason(audit, json, merchantOrderId, provider);
                    reason = reason.equals(savedReason) ? savedReason : "";
                } catch (RuntimeException unavailable) {
                    log.warn("HDPay create rejection reason could not be confirmed");
                    reason = "";
                }
            }
            throw createRejected(reason);
        }
    }

    private Map<String, Object> refreshCredited(Map<String, Object> view, String intentNo) {
        Map<String, Object> settled = mapper.findCreditedIntentForHostedResponse(intentNo);
        if (settled == null || settled.isEmpty()) return view;
        Map<String, Object> result = copy(view);
        result.put("status", "credited");
        result.put("creditedUsdt", settled.get("creditedUsdt"));
        result.put("receivedVnd", settled.get("receivedVnd"));
        result.put("version", settled.get("version"));
        Object matchedAt = settled.get("matchedAt");
        if (matchedAt instanceof java.sql.Timestamp || matchedAt instanceof java.time.LocalDateTime) {
            result.put("matchedAt", legacy.isoInstant(matchedAt));
        }
        result.remove("paymentUrl");
        return result;
    }

    public ApiResult<Map<String, Object>> get(Long userId, String intentNo) {
        ApiResult<Map<String, Object>> result = legacy.get(userId, intentNo);
        return hostedOrdersEnabled() && "hosted".equals(text(result.getData().get("paymentMode")))
                ? ApiResult.ok(overlay(result.getData(), mapper.findByMerchantOrderId(intentNo), false))
                : result;
    }

    public ApiResult<Map<String, Object>> list(Long userId, Integer limit) {
        ApiResult<Map<String, Object>> result = legacy.list(userId, limit);
        if (!hostedOrdersEnabled()) return result;
        Map<String, Object> root = copy(result.getData());
        Object rawItems = root.get("items");
        if (rawItems instanceof List<?> rows) {
            List<Map<String, Object>> items = new java.util.ArrayList<>();
            for (Object raw : rows) {
                Map<String, Object> item = copy(map(raw));
                items.add("hosted".equals(text(item.get("paymentMode")))
                        ? overlay(item, mapper.findByMerchantOrderId(text(item.get("intentNo"))), false) : item);
            }
            root.put("items", items);
        }
        return ApiResult.ok(root);
    }

    public ApiResult<Map<String, Object>> receipts(Long userId, Integer limit, Integer offset) {
        return legacy.receipts(userId, limit, offset);
    }

    public ApiResult<Map<String, Object>> cancel(
            Long userId, String intentNo, String idempotencyKey, Long expectedVersion) {
        if (hostedOrdersEnabled()) {
            String targetOrderNo = legacy.hostedCancellationTarget(userId, intentNo);
            Map<String, Object> provider = mapper.findByMerchantOrderId(intentNo);
            if (provider != null && (isSubmissionUnknown(provider)
                    || "PENDING".equals(provider.get("submissionStatus"))
                    || "CREATED".equals(provider.get("submissionStatus")))) {
                // HDPay exposes no order-close/refund endpoint. A locally-cancelled
                // order could still be paid on the provider page, so keep it open
                // for reconciliation instead of creating split-brain state.
                throw new BizException(409, "HDPAY_PROVIDER_ORDER_NOT_CANCELLABLE");
            }
            if (!targetOrderNo.isEmpty()) {
                throw new BizException(409, "HDPAY_COMMERCE_INTENT_NOT_CANCELLABLE");
            }
        }
        return legacy.cancel(userId, intentNo, idempotencyKey, expectedVersion);
    }

    private Map<String, Object> overlay(
            Map<String, Object> canonical, Map<String, Object> provider, boolean failOnUnusable) {
        Map<String, Object> result = hostedView(canonical);
        result.put("paymentMode", "hosted");
        if (provider == null) {
            result.put("providerStatus", "not_submitted");
            return result;
        }
        String status = isSubmissionUnknown(provider) ? "SUBMIT_UNKNOWN" : text(provider.get("submissionStatus"));
        String error = text(provider.get("lastErrorCode"));
        boolean expiredBeforeSubmission = "REJECTED".equals(status) && PRE_SUBMISSION_EXPIRY.equals(error);
        result.put("providerStatus", expiredBeforeSubmission ? "not_submitted" : status.toLowerCase(Locale.ROOT));
        String reason = "REJECTED".equals(status) && EXPLICIT_CREATE_REJECTION.equals(error)
                ? readCreateRejectionReason(audit, json, text(canonical.get("intentNo")), provider) : "";
        if (!reason.isEmpty()) result.put("providerReason", reason);
        if ("CREDITED".equals(text(provider.get("settlementStatus")))) {
            Map<String, Object> refreshed = refreshCredited(result, text(canonical.get("intentNo")));
            refreshed.remove("paymentUrl");
            return refreshed;
        }
        if ("CREATED".equals(status)) {
            String intentStatus = text(canonical.get("status"));
            boolean awaitingPayment = "awaiting_payment".equals(intentStatus);
            boolean beforeExpiry = futureInstant(canonical.get("expiresAt"));
            String providerStatus = text(provider.get("providerStatus"));
            String url = text(provider.get("paymentUrl"));
            if (awaitingPayment && beforeExpiry
                    && "UNSETTLED".equals(provider.get("settlementStatus"))
                    && (provider.get("providerStatus") == null || "1".equals(providerStatus))
                    && (AllPayPayInGateway.PROVIDER.equals(provider.get("paymentProvider"))
                            ? allPay != null && allPay.trustsCheckout(url)
                            : properties.isTrustedPaymentPage(url))) {
                result.put("paymentUrl", url);
                return result;
            }
            if (!failOnUnusable) return result;
            boolean providerEnded = "HDPAY_ORDER_QUERY_TERMINAL_REVIEW".equals(error)
                    && ("4".equals(providerStatus) || "5".equals(providerStatus));
            if (providerEnded || (awaitingPayment && !beforeExpiry) || "expired".equals(intentStatus)
                    || "cancelled".equals(intentStatus) || "returned".equals(intentStatus)) {
                throw new BizException(409, "HDPAY_ORDER_NOT_PAYABLE");
            }
        }
        if (!failOnUnusable && ("SUBMIT_UNKNOWN".equals(status)
                || "PENDING".equals(status)
                || "REJECTED".equals(status))) {
            return result;
        }
        if ("SUBMIT_UNKNOWN".equals(status)) {
            throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
        }
        if ("PENDING".equals(status)) {
            throw new BizException(409, "HDPAY_ORDER_SUBMISSION_IN_PROGRESS");
        }
        if ("REJECTED".equals(status)) {
            // A trusted rejection is settled immediately. A later callback or
            // settlement observation must not be hidden by the earlier marker.
            if (EXPLICIT_CREATE_REJECTION.equals(error)) {
                if (!"UNSETTLED".equals(text(provider.get("settlementStatus")))
                        || provider.get("providerOrderId") != null || provider.get("providerStatus") != null) {
                    throw new BizException(503, "HDPAY_ORDER_STATE_CONFLICT");
                }
                throw createRejected(reason);
            }
            if (expiredBeforeSubmission || CONFIRMED_QUERY_FAILURE.equals(error)) {
                throw new BizException(409, "HDPAY_ORDER_NOT_PAYABLE");
            }
        }
        throw new BizException(503, "HDPAY_ORDER_STATE_INVALID");
    }

    private Map<String, Object> resolveOrOverlay(
            Map<String, Object> canonical, Map<String, Object> provider) {
        if ("CREDITED".equals(text(provider.get("settlementStatus")))) {
            Map<String,Object> refreshed = refreshCredited(canonical, text(canonical.get("intentNo")));
            if (!"credited".equals(text(refreshed.get("status")))) throw new BizException(503, "HDPAY_ORDER_STATE_CONFLICT");
            return overlay(refreshed, provider, false);
        }
        if (!isSubmissionUnknown(provider) || AllPayPayInGateway.PROVIDER.equals(provider.get("paymentProvider"))) {
            return overlay(canonical, provider, true);
        }
        if (!"UNSETTLED".equals(text(provider.get("settlementStatus")))) {
            throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
        }
        try {
            String merchantOrderId = text(canonical.get("intentNo"));
            if (!merchantOrderId.equals(text(provider.get("merchantOrderId")))) {
                throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
            }
            HdPayGateway.PayOrder resolved = gateway.queryPayOrder(merchantOrderId);
            Map<String,Object> refreshed = refreshCredited(canonical, merchantOrderId);
            if ("credited".equals(text(refreshed.get("status")))) return overlay(refreshed,
                    mapper.findByMerchantOrderId(merchantOrderId), false);
            BigDecimal expected = decimal(provider.get("amountVnd"));
            String observedProviderId = text(provider.get("providerOrderId"));
            if (resolved == null || resolved.transAmt() == null
                    || !merchantOrderId.equals(resolved.merchantOrderId())
                    || text(resolved.providerOrderId()).isEmpty()
                    || !properties.getPayType().equalsIgnoreCase(resolved.payType())
                    || (!observedProviderId.isEmpty() && !observedProviderId.equals(resolved.providerOrderId()))
                    || expected.compareTo(decimal(canonical.get("vndAmount"))) != 0
                    || resolved.transAmt().compareTo(expected) != 0) {
                throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
            }
            long version = ((Number) provider.get("version")).longValue();
            if (resolved.orderStatus() == 5) {
                if (mapper.rejectUnknownOrderByQuery(merchantOrderId, version, expected,
                        resolved.providerOrderId(), CONFIRMED_QUERY_FAILURE) == 1) {
                    throw new BizException(409, "HDPAY_ORDER_NOT_PAYABLE");
                }
            } else if (resolved.orderStatus() == 1 && properties.isTrustedPaymentPage(resolved.appLink())) {
                mapper.resolvePayableOrderQuery(provider, resolved, version);
            } else if (resolved.orderStatus() == HdPayCallbackService.PAID_STATUS || resolved.orderStatus() == 4) {
                mapper.observeSubmitUnknownTerminal(merchantOrderId, resolved.providerOrderId(),
                        resolved.orderStatus(), "HDPAY_QUERY_STATUS_" + resolved.orderStatus());
            }
            // A concurrent callback or query can change whether this link remains usable.
            Map<String, Object> current = mapper.findByMerchantOrderId(merchantOrderId);
            if (current != null) {
                int outcome = resolved.orderStatus();
                if ((outcome == HdPayCallbackService.PAID_STATUS || outcome == 4 || outcome == 5)
                        && "CREATED".equals(current.get("submissionStatus"))
                        && !"CREDITED".equals(current.get("settlementStatus"))) {
                    throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
                }
                return overlay(canonical, current, true);
            }
            throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
        } catch (HdPayGatewayException ex) {
            Map<String,Object> settled = refreshCredited(canonical, text(canonical.get("intentNo")));
            if ("credited".equals(text(settled.get("status")))) return settled;
            throw new BizException(503, "HDPAY_ORDER_SUBMISSION_UNKNOWN");
        }
    }

    private void requireReady() {
        if (!newOrderProviderReady()) throw new BizException(503, "HDPAY_CONFIGURATION_INCOMPLETE");
    }

    private void recordCreateRejection(String intentNo, String reason, Map<String, Object> provider) {
        String createdAt = explicitRejectionCreatedAt(intentNo, provider);
        if (createdAt.isEmpty()) return;
        try {
            audit.record(AuditLogWriteRequest.builder()
                    .action(CREATE_REJECTION_ACTION).resourceType(CREATE_REJECTION_RESOURCE)
                    .resourceId(intentNo).bizNo(intentNo).actorType("USER").result("REJECTED")
                    .detail(Map.of("providerReason", reason, "rejectionCode", EXPLICIT_CREATE_REJECTION,
                            "providerCreatedAt", createdAt)).build());
        } catch (RuntimeException ex) {
            // Optional diagnostics must not change the already recorded provider outcome.
            log.warn("HDPay create rejection reason could not be recorded");
        }
    }

    public static String readCreateRejectionReason(
            AuditLogService audit, ObjectMapper json, String intentNo, Map<String, Object> provider) {
        String createdAt = explicitRejectionCreatedAt(intentNo, provider);
        if (createdAt.isEmpty()) return "";
        AuditLogQueryRequest query = new AuditLogQueryRequest();
        query.setAction(CREATE_REJECTION_ACTION);
        query.setResourceType(CREATE_REJECTION_RESOURCE);
        query.setResourceId(intentNo);
        query.setBizNo(intentNo);
        query.setResult("REJECTED");
        query.setLimit(1);
        try {
            var records = audit.list(query);
            if (records == null || records.isEmpty()) return "";
            var record = records.get(0);
            if (!CREATE_REJECTION_ACTION.equals(record.getAction())
                    || !CREATE_REJECTION_RESOURCE.equals(record.getResourceType())
                    || !intentNo.equals(record.getResourceId()) || !intentNo.equals(record.getBizNo())
                    || !"REJECTED".equals(record.getResult())) return "";
            var detail = json.readTree(record.getDetailJson());
            return detail != null && EXPLICIT_CREATE_REJECTION.equals(detail.path("rejectionCode").asText(""))
                    && createdAt.equals(detail.path("providerCreatedAt").asText(""))
                    && detail.path("providerReason").isTextual()
                    ? HttpHdPayGateway.publicBusinessReason(detail.path("providerReason").textValue()) : "";
        } catch (Exception ex) {
            log.warn("HDPay create rejection reason could not be read");
            return "";
        }
    }

    private static String explicitRejectionCreatedAt(String intentNo, Map<String, Object> provider) {
        if (intentNo == null || intentNo.isBlank() || provider == null
                || !intentNo.equals(provider.get("merchantOrderId"))
                || !"REJECTED".equals(provider.get("submissionStatus"))
                || !EXPLICIT_CREATE_REJECTION.equals(provider.get("lastErrorCode"))) return "";
        Object createdAt = provider.get("createdAt");
        return createdAt == null ? "" : createdAt.toString().trim();
    }

    private BizException createRejected(String reason) {
        return reason.isEmpty() ? new BizException(422, "HDPAY_ORDER_CREATE_REJECTED")
                : new HdPayCreateRejectedException(reason);
    }

    private Map<String, Object> copy(Map<String, Object> value) {
        return value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
    }

    private Map<String, Object> hostedView(Map<String, Object> canonical) {
        Map<String, Object> result = copy(canonical);
        result.remove(SUBMISSION_RESERVED_MARKER);
        // The provider page owns transfer instructions. Do not expose the
        // compatibility rail's internal account allocation or matching memo.
        result.remove("bankAccount");
        result.remove("memoCode");
        result.remove("qrPayload");
        result.remove("providerReason");
        result.remove("paymentUrl");
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) return decimal;
        try {
            return new BigDecimal(text(value));
        } catch (NumberFormatException ex) {
            throw new BizException(503, "HDPAY_ORDER_AMOUNT_INVALID");
        }
    }

    private boolean futureInstant(Object value) {
        try {
            return java.time.Instant.parse(text(value)).isAfter(java.time.Instant.now());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private String safeError(String value) {
        String candidate = text(value);
        return candidate.matches("[A-Z0-9_]{1,64}") ? candidate : "HDPAY_PROVIDER_ERROR";
    }

    static String submissionRequestHash(String merchantOrderId, BigDecimal amountVnd) {
        return sha256Static(merchantOrderId + "|" + amountVnd.toPlainString() + "|BANKQR|VN");
    }

    private static String sha256Static(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("HDPAY_HASH_ALGORITHM_MISSING", ex);
        }
    }
}
