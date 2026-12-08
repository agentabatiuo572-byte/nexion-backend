package ffdd.opsconsole.user.application;

import ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade.Authorization;
import ffdd.opsconsole.commerce.application.AppOrderCommandService;
import ffdd.opsconsole.commerce.mapper.AppOrderCommandMapper;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.AppCanonicalBoundaryController.OrderCreateRequest;
import ffdd.opsconsole.shared.canonical.AppCanonicalBoundaryController.BundleOrderCreateRequest;
import ffdd.opsconsole.promotion.application.PromotionQuoteService;
import ffdd.opsconsole.promotion.domain.PromotionRules;
import ffdd.opsconsole.shared.canonical.AppCanonicalBoundaryService;
import ffdd.opsconsole.shared.canonical.HardwareQuotaPurchaseGuard;
import ffdd.opsconsole.shared.canonical.StorefrontPurchaseGatePolicy;
import ffdd.opsconsole.shared.canonical.StorefrontProductReleasePolicy;
import ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper;
import ffdd.opsconsole.shared.canonical.mapper.HardwareQuotaPurchaseMapper;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.config.HardwareQuotaPeriod;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;
import static ffdd.opsconsole.promotion.domain.PromotionValues.decimal;
import static ffdd.opsconsole.promotion.domain.PromotionValues.maps;
import static ffdd.opsconsole.promotion.domain.PromotionValues.money;
import static ffdd.opsconsole.promotion.domain.PromotionValues.number;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotOrderService {
    private static final String ORDER = """
            SELECT o.*,p.product_id,p.placed_at,p.expires_at,p.paid_at,p.refunded_at,p.hidden,
                COALESCE(p.voucher_discount_usdt,v.redeemed_amount_usdt,r.redeemed_amount_usdt,0) AS voucher_discount,
                COALESCE(p.voucher_id_snapshot,v.voucher_id,r.voucher_id) AS voucher_id,p.voucher_grant_id,p.voucher_source
            FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
            LEFT JOIN nx_robot_voucher v ON v.used_order_no=o.order_no AND v.user_id=o.user_id
            LEFT JOIN nx_robot_reward_voucher r ON r.used_order_no=o.order_no AND r.user_id=o.user_id
            """;
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final RobotPaymentPasswordService pins;
    private final RobotDeviceService devices;
    private final RobotSalesService sales;
    private final AppOrderCommandMapper inventory;
    private final CanonicalStateMapper catalog;
    private final StorefrontPurchaseGatePolicy gates;
    private final StorefrontProductReleasePolicy releases;
    private final AppOrderCommandService payments;
    private final AppCanonicalBoundaryService commerce;
    private final AdminIdempotencyService idempotency;
    private final RobotVoucherService vouchers;
    private final RobotPromotionService promotions;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotPromotionCommands promotionCommands;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotReferralRewardService referralRewards;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotEventService events;

    public ApiResult<Map<String, Object>> quote(long userId, Map<String, Object> request, String key) {
        var selections = PromotionQuoteService.selections(request);
        PromotionRules.selections(selections);
        if (selections.size() > 8) throw new BizException(422, "BUNDLE_PRODUCTS_INVALID");
        String voucherId = (String) request.get("voucherId");
        if (selections.size() > 1 && voucherId != null && !voucherId.isBlank()) {
            throw new BizException(422, "BUNDLE_VOUCHER_UNSUPPORTED");
        }
        String body = ffdd.opsconsole.promotion.domain.PromotionValues.hash(request);
        bindPromotion(userId, "quote", key, null, body);
        return command(userId, "QUOTE", key, body, () -> {
            accounts.lockActiveAccount(userId);
            var items = basket(userId, selections);
            BigDecimal discount = voucherId == null || voucherId.isBlank() ? BigDecimal.ZERO
                    : vouchers.prepare(userId, voucherId, items.get(0).product().sku(), items.get(0).subtotal()).discountUsdt();
            var result = promotions.quote(userId, request, selections, promotions.prices(lines(items), discount));
            int freeSlots = (int) Math.max(0, RobotDeviceService.ACTIVE_SLOTS - devices.usedSlots(userId));
            result.put("assignableSlots", freeSlots);
            long buyerGifts = maps(result.get("expectedRewards")).stream().filter(reward ->
                    "BUYER".equals(reward.get("beneficiaryRole")) && reward.get("reward") instanceof Map<?, ?> spec
                            && "DEVICE".equals(spec.get("type")))
                    .mapToLong(reward -> number(reward.get("groups"))
                            * number(((Map<?, ?>) reward.get("reward")).get("quantity"))).sum();
            result.put("inventoryQuantity", Math.max(0, items.stream().mapToInt(BasketItem::quantity).sum() + buyerGifts - freeSlots));
            return ApiResult.ok(result);
        });
    }

    public ApiResult<Map<String, Object>> create(long userId, OrderCreateRequest request, String key) {
        int quantity = request.quantity() == null ? 1 : request.quantity();
        if (quantity < 1 || quantity > 100) throw new BizException(422, "ORDER_QUANTITY_INVALID");
        String body = String.valueOf(request);
        bindPromotion(userId, "createOrder", key, request.promotionQuoteId(), body);
        return command(userId, "CREATE", key, body, () -> {
            accounts.lockTopology();
            accounts.lockActiveAccount(userId);
            var product = product(request.productId(), request.productNo(), false);
            checkAvailable(userId, product, quantity, false);
            checkNoActiveTrial(userId, product.sku());
            return createPurchase(userId, List.of(new BasketItem(product, quantity)), request.voucherId(),
                    request.promotionQuoteId(), null, request.expectedAmountUsdt(), key);
        });
    }

    public ApiResult<Map<String, Object>> createBundle(long userId, BundleOrderCreateRequest request, String key) {
        if (request == null || (request.productNos() == null) == (request.items() == null)) {
            throw new BizException(422, "BUNDLE_PRODUCTS_INVALID");
        }
        var selections = request.items() == null
                ? request.productNos().stream().map(sku -> new PromotionRules.Selection(sku, 1)).toList()
                : request.items().stream().map(item -> item == null || item.quantity() == null
                  ? new PromotionRules.Selection(null, 0) : new PromotionRules.Selection(item.productNo(), item.quantity())).toList();
        if (selections.size() < 2 || selections.size() > 8 || selections.stream().anyMatch(item ->
                item.productNo() == null || !item.productNo().trim().matches("[A-Za-z0-9._-]{2,64}"))) {
            throw new BizException(422, "BUNDLE_PRODUCTS_INVALID");
        }
        var normalized = selections.stream().map(item -> new PromotionRules.Selection(item.productNo().trim(), item.quantity())).toList();
        PromotionRules.selections(normalized);
        if (request.expectedAmountUsdt() == null) throw new BizException(422, "BUNDLE_QUOTE_REQUIRED");
        if (request.expectedAmountUsdt().signum() < 0 || request.expectedAmountUsdt().scale() > 6) {
            throw new BizException(422, "BUNDLE_QUOTE_INVALID");
        }
        String body = String.valueOf(request);
        bindPromotion(userId, "createBundle", key, request.promotionQuoteId(), body);
        return command(userId, "CREATE", key, body, () -> {
            accounts.lockTopology();
            accounts.lockActiveAccount(userId);
            return createPurchase(userId, basket(userId, normalized), null, request.promotionQuoteId(),
                    request.policyVersion(), request.expectedAmountUsdt(), key);
        });
    }

    private List<BasketItem> basket(long userId, List<PromotionRules.Selection> selections) {
        return selections.stream().map(line -> {
            var product = product(null, line.productNo(), false);
            checkAvailable(userId, product, line.quantity(), false);
            checkNoActiveTrial(userId, product.sku());
            return new BasketItem(product, line.quantity());
        }).toList();
    }

    private List<Map<String, Object>> lines(List<BasketItem> items) {
        return items.stream().map(line -> map("lineId", line.product().sku(), "productNo", line.product().sku(),
                "quantity", line.quantity(), "unitPriceUsdt", money(line.product().price()),
                "subtotalUsdt", money(line.subtotal()))).toList();
    }

    private ApiResult<Map<String, Object>> createPurchase(long userId, List<BasketItem> items, String voucherId,
            String quoteId, Long policyVersion, BigDecimal expectedAmount, String key) {
        boolean bundle = items.size() > 1;
        var head = items.get(0);
        var voucher = vouchers.prepare(userId, voucherId, head.product().sku(), head.subtotal());
        var basePrice = promotions.prices(lines(items), voucher.discountUsdt());
        long version = number(basePrice.get("bundlePolicyVersion"));
        if (bundle && (policyVersion == null || policyVersion != version)) {
            return ApiResult.fail(409, "BUNDLE_DISCOUNT_POLICY_STALE");
        }
        var placement = promotions.reserve(userId, quoteId, voucherId, basePrice);
        var promotion = placement.quote();
        var price = promotion.isEmpty() ? basePrice : promotion;
        var amount = decimal(price.get("amountUsdt"));
        var subtotal = decimal(price.get("subtotalUsdt"));
        if (expectedAmount != null && expectedAmount.compareTo(amount) != 0) {
            return ApiResult.fail(409, bundle ? "BUNDLE_QUOTE_STALE" : "ORDER_AMOUNT_CHANGED", map("amountUsdt", amount));
        }
        String no = "RO-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        LocalDateTime placed = LocalDateTime.now(clock);
        LocalDateTime expires = placed.plusMinutes(commerce.pendingOrderTtlMinutes());
        if (placement.endsAt() != null && placement.endsAt().isBefore(expires)) expires = placement.endsAt();
        int quantity = items.stream().mapToInt(BasketItem::quantity).sum();
        db.update("""
                INSERT INTO nx_robot_order(order_no,user_id,sku_id,product_name,quantity,amount_usdt,source,purchase_day,status)
                VALUES (?,?,?,?,?,?,'PURCHASE',?,'PENDING')
                """, no, userId, head.product().sku(), head.product().name(), quantity, amount, day());
        db.update("INSERT INTO nx_robot_purchase(order_no,product_id,create_key,placed_at,expires_at) VALUES (?,?,?,?,?)",
                no, head.product().id(), key.trim(), placed, expires);
        if (bundle) {
            var quoted = maps(price.get("items"));
            for (int position = 0; position < items.size(); position++) {
                var line = items.get(position);
                var product = line.product();
                var priced = quoted.stream().filter(item -> product.sku().equals(item.get("productNo"))).findFirst().orElseThrow();
                db.update("""
                        INSERT INTO nx_robot_purchase_item(order_no,sku_id,product_id,product_name,quantity,unit_price_usdt,
                            discount_usdt,promotion_discount_usdt,line_position)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, no, product.sku(), product.id(), product.name(), line.quantity(), product.price(),
                        decimal(priced.get("discountUsdt")), decimal(priced.get("promotionDiscountUsdt")), position);
            }
        }
        vouchers.redeem(userId, no, voucher);
        promotions.link(quoteId, no);
        var receipt = map("orderNo", no, "subtotalUsdt", subtotal, "discountUsdt", subtotal.subtract(amount),
                "amountUsdt", amount, "voucherId", voucher.voucherId(), "voucherRedemption", voucher.applied()
                        ? map("voucherId", voucher.voucherId(), "grantId", voucher.grantId(), "status", "REDEEMED",
                            "discountUsdt", voucher.discountUsdt()) : null,
                "paymentStatus", "PENDING", "orderStatus", "PENDING_PAYMENT",
                "activationStatus", "WAITING_PAYMENT", "idSource", "server", "canonicalStatus", "placed",
                "expiresAt", millis(expires));
        if (bundle) {
            receipt.put("policyVersion", version);
            receipt.put("discountRate", basePrice.get("discountRate"));
        }
        includePurchase(receipt, no, promotion, head.product().name(), expires);
        return ApiResult.ok(receipt);
    }

    public ApiResult<Map<String, Object>> readCreate(long userId, String key) {
        if (key == null || key.isBlank()) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        var rows = db.query("""
                SELECT o.order_no FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE o.user_id=? AND p.create_key=?
                """, (rs, index) -> rs.getString(1), userId, key.trim());
        if (rows.isEmpty()) return ApiResult.fail(404, "ORDER_CREATE_COMMAND_NOT_FOUND",
                map("idempotencyKey", key.trim(), "status", "NOT_FOUND", "canRetrySameKey", true));
        return ApiResult.ok(map("status", "SUCCEEDED", "operation", "ORDER_CREATE", "idempotencyKey", key.trim(),
                "error", null, "canRetrySameKey", false,
                "order", history(userId, owned(userId, rows.get(0)))));
    }

    public ApiResult<Map<String, Object>> pay(long userId, String no, String key, Authorization authorization) {
        bindPromotion(userId, "payOrder", key, no, no);
        return walletCommand(userId, "PAY", key, no, authorization, () -> {
            var order = owned(userId, no);
            boolean requiresPin = "PENDING".equals(effectiveStatus(order)) && ((BigDecimal) order.get("amount_usdt")).signum() > 0;
            return new WalletAdmission(requiresPin, Map.of(), null);
        }, verifiedVersion -> {
            accounts.lockTopology();
            accounts.lockActiveAccount(userId);
            var order = owned(userId, no);
            if ("PAID".equals(order.get("status"))) return ApiResult.ok(receipt(userId, no, order, true));
            if (!"PENDING".equals(effectiveStatus(order))) throw new BizException(409, "ORDER_NOT_PAYABLE");
            BigDecimal amount = (BigDecimal) order.get("amount_usdt");
            requireWalletPayment(userId, verifiedVersion, amount.signum() > 0);
            vouchers.requireReserved(userId, no, (String) order.get("voucher_grant_id"));
            var bundle = orderItems(no);
            String sku = order.get("sku_id").toString();
            int quantity = ((Number) order.get("quantity")).intValue();
            var selections = new java.util.ArrayList<PromotionRules.Selection>();
            if (bundle.isEmpty()) {
                var product = product(((Number) order.get("product_id")).longValue(), sku, true);
                checkAvailable(userId, product, quantity, true);
                checkNoActiveTrial(userId, sku);
                var subtotal = amount.add((BigDecimal) order.get("voucher_discount")).add(promotions.discount(no));
                if (product.price().multiply(BigDecimal.valueOf(quantity)).compareTo(subtotal) != 0) {
                    throw new BizException(409, "ORDER_AMOUNT_CHANGED");
                }
                selections.add(new PromotionRules.Selection(sku, quantity));
            } else {
                for (var item : bundle.stream().sorted(java.util.Comparator.comparing(line -> line.get("sku_id").toString())).toList()) {
                    String code = item.get("sku_id").toString();
                    int count = ((Number) item.get("quantity")).intValue();
                    var product = product(((Number) item.get("product_id")).longValue(), code, true);
                    checkAvailable(userId, product, count, true);
                    checkNoActiveTrial(userId, code);
                    if (product.price().compareTo((BigDecimal) item.get("unit_price_usdt")) != 0) {
                        throw new BizException(409, "ORDER_AMOUNT_CHANGED");
                    }
                }
                bundle.forEach(line -> selections.add(new PromotionRules.Selection(line.get("sku_id").toString(),
                        ((Number) line.get("quantity")).intValue())));
            }
            if (amount.signum() > 0) accounts.debitPurchase(userId, no, amount);
            var paid = clock.instant();
            LocalDate purchaseDay = VietnamBusinessPeriod.dateAt(paid);
            LocalDateTime paidAt = LocalDateTime.ofInstant(paid, clock.getZone());
            db.update("UPDATE nx_robot_order SET status='PAID',purchase_day=? WHERE order_no=?", purchaseDay, no);
            db.update("UPDATE nx_robot_purchase SET paid_at=? WHERE order_no=?", paidAt, no);
            for (var item : selections) {
                devices.deliverPurchase(userId, no, item.productNo(), item.quantity(), !bundle.isEmpty());
            }
            promotions.issue(no, selections);
            if (events != null) events.purchaseCompleted(userId, no, paidAt, amount);
            sales.record(userId, no, amount, purchaseDay, paidAt, true);
            if (referralRewards != null && amount.signum() > 0) referralRewards.releasePurchased(userId);
            return ApiResult.ok(receipt(userId, no, order, false));
        });
    }

    public Map<String, Object> noExternalPaymentForOrder(long userId, String orderNo) {
        String number = orderNo.trim();
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_order WHERE user_id=? AND order_no=?)
                """, Boolean.class, userId, number))) {
            throw new BizException(404, "ORDER_NOT_FOUND");
        }
        return map("orderNo", number, "state", "NONE", "intentNo", null);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    ApiResult<Map<String, Object>> walletCommand(long userId, String operation, String key, String body,
            Authorization authorization, Supplier<WalletAdmission> prepare,
            java.util.function.Function<Long, ApiResult<Map<String, Object>>> settle) {
        String commandKey = requireOrderKey(key);
        String scope = "ROBOT_ORDER_" + operation + ":" + userId;
        String hash = HdPayPayoutDigest.sha(body);
        String existingHash = idempotency.retainedRequestHash(scope, commandKey);
        if (existingHash != null) {
            if (!hash.equals(existingHash)) throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
            var recovery = idempotency.recoveryResult(scope, commandKey, hash, ApiResult.class);
            if (recovery.response() != null) return (ApiResult<Map<String, Object>>) recovery.response();
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.PROCESSING) {
                throw new BizException(409, "IDEMPOTENCY_REQUEST_IN_PROGRESS");
            }
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.UNKNOWN) {
                throw new BizException(409, "IDEMPOTENCY_RESULT_UNKNOWN");
            }
        }

        // Bind the order or quote across PIN retries. This reservation never represents a payment result.
        idempotency.executeRetained("ROBOT_WALLET_REQUEST_" + operation + ":" + userId, commandKey, hash,
                Boolean.class, () -> true);
        WalletAdmission admission;
        try {
            admission = prepare.get();
        } catch (BizException rejection) {
            if (rejection.getCode() < 400 || rejection.getCode() >= 500) throw rejection;
            return command(userId, operation, commandKey, body, () -> { throw rejection; });
        }
        if (admission.rejection() != null) {
            return command(userId, operation, commandKey, body, admission::rejection);
        }
        Long verifiedVersion = null;
        if (admission.pinRequired()) {
            var verification = pins.verifyWalletPin(userId, operation, commandKey, authorization);
            if (verification.getCode() != 0) {
                var rejection = RobotPaymentPasswordService.failure(verification);
                rejection.getData().putAll(admission.failureIdentity());
                return rejection;
            }
            verifiedVersion = authorization.credentialVersion();
        }
        Long acceptedVersion = verifiedVersion;
        return command(userId, operation, commandKey, body, () -> settle.apply(acceptedVersion));
    }

    void requireWalletPayment(long userId, Long verifiedVersion, boolean requiresPin) {
        if (requiresPin) pins.requireWalletPinVersion(userId, verifiedVersion);
        if (payments.commercePaymentEmergencyStopped()) throw new BizException(409, "COMMERCE_PAYMENT_EMERGENCY_STOPPED");
    }

    record WalletAdmission(boolean pinRequired, Map<String, Object> failureIdentity,
                           ApiResult<Map<String, Object>> rejection) {}

    private void checkNoActiveTrial(long userId, String sku) {
        if (db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_trial
                    WHERE user_id=? AND sku=? AND status='ACTIVE' AND TIMESTAMPADD(DAY,grace_days,expires_at)>?)
                """, Boolean.class, userId, sku, LocalDateTime.now(clock))) {
            throw new BizException(409, "ORDER_TRIAL_DEVICE_REQUIRES_CONVERSION");
        }
    }

    void checkTrialProduct(long userId, String sku) {
        checkAvailable(userId, product(null, sku, false), 1, false);
    }

    Map<String, Object> convertTrial(long userId, String key,
                                     ffdd.opsconsole.growth.application.AppTrialLifecycleService.RobotQuote quote) {
        var product = product(null, quote.productNo(), true);
        checkAvailable(userId, product, 1, true);
        String no = "TRC-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        var paid = clock.instant();
        LocalDate purchaseDay = VietnamBusinessPeriod.dateAt(paid);
        LocalDateTime now = LocalDateTime.ofInstant(paid, clock.getZone());
        db.update("""
                INSERT INTO nx_robot_order(order_no,user_id,sku_id,product_name,quantity,amount_usdt,source,purchase_day,status)
                VALUES (?,?,?,?,1,?,'PURCHASE',?,'PAID')
                """, no, userId, product.sku(), product.name(), quote.amount(), purchaseDay);
        db.update("INSERT INTO nx_robot_purchase(order_no,product_id,create_key,placed_at,expires_at,paid_at) VALUES (?,?,?,?,?,?)",
                no, product.id(), "T:" + HdPayPayoutDigest.sha(key), now, now, now);
        if (quote.amount().signum() > 0) accounts.debitPurchase(userId, no, quote.amount(), "TRIAL_WALLET_INSUFFICIENT");
        devices.deliverPurchase(userId, no, product.sku(), 1);
        sales.record(userId, no, quote.amount(), purchaseDay, now, true);
        if (referralRewards != null && quote.amount().signum() > 0) referralRewards.releasePurchased(userId);
        var response = receipt(userId, no, owned(userId, no), false);
        response.put("productNo", product.sku());
        return response;
    }

    public ApiResult<Map<String, Object>> close(long userId, String no, String key, boolean hide) {
        if (!hide) bindPromotion(userId, "cancelOrder", key, no, no);
        return command(userId, hide ? "HIDE" : "CANCEL", key, no, () -> {
            accounts.lockActiveAccount(userId);
            var order = owned(userId, no);
            String status = effectiveStatus(order);
            if (hide) {
                if (!List.of("CANCELLED", "EXPIRED", "REFUNDED").contains(status)) {
                    throw new BizException(409, "ORDER_NOT_HIDEABLE");
                }
                db.update("UPDATE nx_robot_purchase SET hidden=1 WHERE order_no=?", no);
                return ApiResult.ok(map("orderNo", no, "hidden", true));
            }
            if (!List.of("PENDING", "CANCELLED").contains(status)) throw new BizException(409, "ORDER_NOT_CANCELLABLE");
            db.update("UPDATE nx_robot_order SET status='CANCELLED' WHERE order_no=?", no);
            vouchers.releasePending(userId, no);
            db.update("UPDATE nx_robot_promotion_quote SET status='CANCELLED' WHERE order_no=? AND status='RESERVED'", no);
            return ApiResult.ok(map("orderNo", no, "orderStatus", "CANCELLED", "paymentStatus", "CANCELLED",
                    "activationStatus", "WAITING_PAYMENT", "canonicalStatus", "cancelled", "serverCanonical", true,
                    "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "", "idempotent", "CANCELLED".equals(status)));
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> refund(long userId, String no, String note, String key) {
        accounts.lockTopology();
        accounts.lockAccount(userId);
        var order = owned(userId, no);
        if (!"PAID".equals(order.get("status"))) throw new BizException(409, "ROBOT_ORDER_NOT_REFUNDABLE");
        BigDecimal amount = (BigDecimal) order.get("amount_usdt");
        var trialRewards = db.query("SELECT reward_usdt,reward_uvt,policy FROM nx_robot_trial WHERE user_id=? AND order_no=?",
                (rs, i) -> map("usdt", rs.getBigDecimal(1), "uvt", rs.getBigDecimal(2), "policy", rs.getString(3)), userId, no);
        if (amount.signum() <= 0 && trialRewards.isEmpty()) throw new BizException(409, "ROBOT_ORDER_NOT_REFUNDABLE");
        if (amount.signum() > 0) accounts.credit(userId, amount, BigDecimal.ZERO, "refund", no + ":REFUND");
        sales.refund(no);
        promotions.refund(no);
        if (!trialRewards.isEmpty()) {
            var reward = trialRewards.get(0);
            if ("FULL_TERM_ON_CONVERSION".equals(reward.get("policy"))) {
                accounts.reverseCommission(userId, no + ":TRIAL", (BigDecimal) reward.get("usdt"), (BigDecimal) reward.get("uvt"));
            }
        }
        db.update("UPDATE nx_robot_device SET slot_state='STOPPED' WHERE order_no=?", no);
        db.update("UPDATE nx_robot_order SET status='REFUNDED' WHERE order_no=?", no);
        db.update("UPDATE nx_robot_purchase SET refunded_at=? WHERE order_no=?", LocalDateTime.now(clock), no);
        accounts.record(userId, "ORDER_REFUND", Map.of("orderNo", no, "status", "PAID"),
                Map.of("orderNo", no, "status", "REFUNDED", "amountUsdt", RobotAccountService.decimal(amount)),
                RobotAccountService.optional(note, 200), key);
        return map("orderNo", no, "status", "REFUNDED", "refundable", false, "source", "PURCHASE",
                "amountUsdt", RobotAccountService.decimal(amount), "quantity", order.get("quantity"),
                "productName", order.get("product_name"), "purchasedAt", order.get("purchase_day").toString());
    }

    public Map<String, Object> list(long userId, String before, Integer requestedPageSize) {
        int pageSize = requestedPageSize == null ? 50 : Math.min(100, Math.max(1, requestedPageSize));
        var beforeDate = before == null ? null : owned(userId, before).get("placed_at");
        var orders = db.queryForList(ORDER + """
                WHERE o.user_id=? AND p.hidden=0
                  AND (? IS NULL OR p.placed_at<? OR (p.placed_at=? AND o.order_no<?))
                ORDER BY p.placed_at DESC,o.order_no DESC LIMIT ?
                """, userId, beforeDate, beforeDate, beforeDate, before, pageSize + 1);
        var items = orders.stream().limit(pageSize).map(o -> history(userId, o)).toList();
        return map("orders", items, "nextCursor", orders.size() > pageSize ? items.get(pageSize - 1).get("orderNo") : null,
                "serverCanonical", true, "source", "server", "sourceEnvironment", "PRODUCTION", "runId", null);
    }

    public Map<String, Object> eligibility(long userId, String sku) {
        var product = product(null, sku, false);
        checkStock(product, 1);
        var facts = eligibilityFacts(userId);
        var decision = commerce.robotPurchaseDecision(sku,
                new CanonicalStateMapper.PurchaseFacts(facts.rank(), facts.directs(), facts.allPoints()),
                facts.directs(), facts.monthlyPoints());
        return map("productNo", sku, "eligible", decision.eligible(), "decisionCode", decision.decisionCode(), "policies", decision.policies(),
                "evaluatedAt", clock.millis(), "source", "nx_product + nx_admin_device_sku + nx_user",
                "sourceEnvironment", "PRODUCTION", "runId", null, "serverCanonical", true);
    }

    public void checkGoalPurchase(long userId, String sku) {
        checkAvailable(userId, product(null, sku, false), 1, false);
        checkNoActiveTrial(userId, sku);
    }

    private void checkAvailable(long userId, Product product, int quantity, boolean lock) {
        checkStock(product, quantity);
        var facts = eligibilityFacts(userId);
        var gate = lock ? catalog.lockGateQuota(product.sku()) : catalog.findGateQuota(product.sku());
        if (gate != null) {
            var gateFacts = new StorefrontPurchaseGatePolicy.Facts(facts.rank(), facts.directs(), facts.allPoints());
            var decision = gates.evaluate(gate.gateJson(), gateFacts, gate.held());
            if (!decision.allowed()) throw new BizException(409, decision.code());
            if (gates.lifetimeQuotaExhausted(gate.gateJson(), quantity, gate.held())) {
                throw new BizException(409, "PURCHASE_GATE_SOLD_OUT");
            }
        }
        HardwareQuotaPurchaseGuard.checkRobot(inventory, product.sku(), quantity, facts.utc(),
                new HardwareQuotaPurchaseMapper.Facts((long) facts.directs(), facts.monthlyPoints()), lock);
    }

    private void checkStock(Product product, int quantity) {
        if (!"UNLIMITED".equals(product.inventory()) && (!"FINITE".equals(product.inventory()) || product.stock() < quantity)) {
            throw new BizException(409, "PRODUCT_OUT_OF_STOCK");
        }
        var catalogProduct = catalog.findPurchasableProduct(product.id(), product.sku());
        if (catalogProduct == null) throw new BizException(404, "PRODUCT_NOT_AVAILABLE");
        String configurationBlock = AppCanonicalBoundaryService.storefrontConfigurationBlock(catalogProduct.productType(),
                catalogProduct.inventoryMode(), catalogProduct.gpuModel(), catalogProduct.vramTotalGb(), catalogProduct.power());
        if (configurationBlock != null) throw new BizException(409, configurationBlock);
        if (!releases.evaluate(product.sku(), catalogProduct.unlockPhase()).available()) {
            throw new BizException(409, "PRODUCT_NOT_RELEASED");
        }
    }

    EligibilityFacts eligibilityFacts(long userId) {
        var utc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        var month = HardwareQuotaPeriod.atUtc(utc);
        int directs = db.queryForObject("SELECT COUNT(*) FROM nx_robot_account WHERE sponsor_id=? AND enabled=1",
                Integer.class, userId);
        int rank = db.queryForObject("SELECT CAST(SUBSTRING(rank_code,2) AS UNSIGNED) FROM nx_robot_account WHERE id=?",
                Integer.class, userId);
        var allPoints = db.queryForObject("""
                SELECT COALESCE(SUM(v.compute_points),0)
                FROM nx_robot_sale_volume v
                JOIN nx_robot_sale_upline u ON u.order_no=v.order_no AND u.layer_no<=7
                JOIN nx_robot_order o ON o.order_no=v.order_no AND o.status='PAID'
                WHERE u.beneficiary_id=?
                """, BigDecimal.class, userId);
        // The original L1 row proves a grant settled with an upline, even if the reward amount was zero.
        String performanceAt = "COALESCE(p.paid_at," + BusinessPeriodSql.storageStart(BusinessCalendar.GROWTH_TEAM, "o.purchase_day") + ")";
        var monthlyPoints = db.queryForObject(RobotTeamReadService.ACTIVE_TREE + """
                SELECT COALESCE(SUM(v.compute_points),0)
                FROM members m JOIN nx_robot_order o ON o.user_id=m.id AND o.status='PAID'
                LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
                JOIN nx_robot_sale_volume v ON v.order_no=o.order_no
                WHERE p.refunded_at IS NULL
                  AND CASE WHEN o.source='GRANT' THEN EXISTS (
                      SELECT 1 FROM nx_robot_sale_upline u WHERE u.order_no=o.order_no AND u.layer_no=1
                  ) ELSE p.paid_at IS NOT NULL END
                  AND %1$s>=? AND %1$s<?
                """.formatted(performanceAt), BigDecimal.class, userId, month.fromOrderStorage(), month.untilOrderStorage());
        return new EligibilityFacts(rank, directs, allPoints, monthlyPoints, utc);
    }

    private Product product(Long id, String sku, boolean lock) {
        if (id == null && (sku == null || sku.isBlank())) throw new BizException(422, "ORDER_PRODUCT_REQUIRED");
        var products = db.query("""
                SELECT id,product_no,name,price_usdt,inventory_mode,COALESCE(stock,0)
                FROM nx_product WHERE is_deleted=0 AND status IN ('ACTIVE','ON_SALE')
                  AND COALESCE(store_visible,1)=1 AND price_usdt>0 AND ((? IS NULL OR id=?) AND (? IS NULL OR product_no=?))
                """ + (lock ? " FOR UPDATE" : ""),
                (rs, index) -> new Product(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
                        rs.getString(5), rs.getInt(6)), id, id, sku, sku);
        if (products.size() != 1) throw new BizException(404, "PRODUCT_NOT_AVAILABLE");
        return products.get(0);
    }

    private Map<String, Object> receipt(long userId, String no, Map<String, Object> order, boolean replay) {
        BigDecimal amount = (BigDecimal) order.get("amount_usdt");
        boolean free = amount.signum() == 0;
        var payload = map("orderNo", no, "paymentNo", no + "-PAY", "paymentStatus", "PAID",
                "orderStatus", "COMPLETED", "amountUsdt", amount,
                "walletBalanceAfterUsdt", free ? null : db.queryForObject("""
                        SELECT balance_after FROM nx_robot_wallet_entry WHERE user_id=? AND bill_no=?
                        """, BigDecimal.class, userId, no + ":PAY"), "paymentMethod", free ? "VOUCHER" : "WALLET", "idempotent", replay,
                "source", "server", "sourceEnvironment", "PRODUCTION", "runId", "", "serverCanonical", true);
        delivery(payload, userId, no);
        includePurchase(payload, no, promotions.projection(no), (String) order.get("product_name"),
                java.time.Instant.ofEpochMilli(millis(order.get("expires_at"))).atZone(StorageTime.ZONE).toLocalDateTime());
        return payload;
    }

    private Map<String, Object> history(long userId, Map<String, Object> order) {
        String no = (String) order.get("order_no");
        String status = effectiveStatus(order);
        boolean refunded = "REFUNDED".equals(status);
        boolean paid = "PAID".equals(status) || refunded;
        var amount = (BigDecimal) order.get("amount_usdt");
        var discount = (BigDecimal) order.get("voucher_discount");
        var subtotal = amount.add(discount);
        int quantity = ((Number) order.get("quantity")).intValue();
        boolean closed = List.of("EXPIRED", "CANCELLED").contains(status);
        var item = map("orderNo", no, "orderType", "SINGLE", "productId", order.get("product_id"),
                "productNo", order.get("sku_id"), "productName", order.get("product_name"), "quantity", quantity,
                "subtotalUsdt", subtotal, "amountUsdt", amount, "discountUsdt", discount,
                "unitPriceUsdt", subtotal.divide(BigDecimal.valueOf(quantity), 6, java.math.RoundingMode.HALF_UP),
                "paymentMethod", paid ? amount.signum() == 0 ? "VOUCHER" : "WALLET" : null, "paymentNo", paid ? no + "-PAY" : null,
                "paymentStatus", refunded ? "REFUNDED" : paid ? "PAID" : closed ? status : "PENDING",
                "orderStatus", refunded ? "REFUNDED" : paid ? "COMPLETED" : closed ? status : "PENDING_PAYMENT",
                "activationStatus", refunded ? "REFUNDED" : "WAITING_PAYMENT",
                "canonicalStatus", refunded ? "refunded" : closed ? status.toLowerCase(Locale.ROOT) : "placed",
                "placedAt", millis(order.get("placed_at")), "expiresAt", millis(order.get("expires_at")),
                "paidAt", millis(order.get("paid_at")),
                "refundedAt", amount.signum() == 0 ? null : millis(order.get("refunded_at")));
        if (paid && !refunded) delivery(item, userId, no);
        includePurchase(item, no, promotions.projection(no), (String) order.get("product_name"),
                java.time.Instant.ofEpochMilli(millis(order.get("expires_at"))).atZone(StorageTime.ZONE).toLocalDateTime());
        if (refunded && amount.signum() > 0) {
            item.put("refundAmountUsdt", amount);
            item.put("refundChannel", "WALLET");
            item.put("refundBillNo", no + ":REFUND:USDT");
            item.put("refundReasonCode", "MANUAL_REFUND");
        }
        return item;
    }

    private List<Map<String, Object>> orderItems(String order) {
        return db.queryForList("SELECT * FROM nx_robot_purchase_item WHERE order_no=? ORDER BY line_position", order);
    }

    private void includePurchase(Map<String, Object> target, String order, Map<String, Object> quote,
                                 String name, LocalDateTime expires) {
        var bundle = orderItems(order);
        if (!bundle.isEmpty()) {
            var items = bundle.stream().map(row -> {
                var sku = row.get("sku_id");
                var quantity = (Number) row.get("quantity");
                var unit = (BigDecimal) row.get("unit_price_usdt");
                var subtotal = unit.multiply(BigDecimal.valueOf(quantity.longValue()));
                var discount = (BigDecimal) row.get("discount_usdt");
                return map("lineId", sku, "productNo", sku, "productId", row.get("product_id"),
                        "productName", row.get("product_name"), "quantity", quantity, "unitPriceUsdt", money(unit),
                        "subtotalUsdt", money(subtotal), "discountUsdt", money(discount),
                        "promotionDiscountUsdt", money((BigDecimal) row.get("promotion_discount_usdt")),
                        "payableUsdt", money(subtotal.subtract(discount)));
            }).toList();
            var subtotal = items.stream().map(item -> decimal(item.get("subtotalUsdt"))).reduce(BigDecimal.ZERO, BigDecimal::add);
            var discount = items.stream().map(item -> decimal(item.get("discountUsdt"))).reduce(BigDecimal.ZERO, BigDecimal::add);
            var lineItems = bundle.stream().map(row -> {
                var unit = (BigDecimal) row.get("unit_price_usdt");
                return map("sku", row.get("sku_id"), "name", row.get("product_name"), "quantity", row.get("quantity"),
                        "unitPriceUsdt", unit, "lineAmountUsdt", unit.multiply(BigDecimal.valueOf(number(row.get("quantity")))));
            }).toList();
            target.putAll(map("orderType", "BUNDLE", "itemCount", items.size(), "items", items, "lineItems", lineItems,
                    "productNos", items.stream().map(item -> item.get("productNo")).toList(),
                    "quantity", items.stream().mapToLong(item -> number(item.get("quantity"))).sum(),
                    "subtotalUsdt", subtotal, "discountUsdt", discount, "amountUsdt", subtotal.subtract(discount)));
        }
        if (!quote.isEmpty()) {
            var items = bundle.isEmpty() ? maps(quote.get("items")) : maps(target.get("items"));
            if (bundle.isEmpty()) items.forEach(line -> line.put("productName", name));
            target.putAll(map("promotionQuoteId", quote.get("quoteId"), "hasPromotionActivity", quote.get("activityId") != null,
                    "payBy", expires.atZone(StorageTime.ZONE).toOffsetDateTime().toString(), "items", items,
                    "itemCount", quote.get("itemCount"), "quantity", quote.get("quantity"),
                    "amountUsdt", quote.get("amountUsdt"), "subtotalUsdt", quote.get("subtotalUsdt"),
                    "discountUsdt", quote.get("discountUsdt"), "promotionDiscountUsdt", quote.get("promotionDiscountUsdt"),
                    "rewards", quote.get("expectedRewards")));
        }
    }

    private void delivery(Map<String, Object> target, long userId, String no) {
        var states = db.queryForList("SELECT id,slot_state FROM nx_robot_device WHERE user_id=? AND order_no=? ORDER BY id", userId, no);
        var active = states.stream().filter(row -> "ACTIVE".equals(row.get("slot_state"))).map(row -> row.get("id")).toList();
        var stock = states.stream().filter(row -> "INVENTORY".equals(row.get("slot_state"))).map(row -> row.get("id")).toList();
        target.put("activatedDeviceIds", active);
        target.put("inventoryDeviceIds", stock);
        target.put("activatedQuantity", active.size());
        target.put("inventoryQuantity", stock.size());
        target.put("activationStatus", stock.isEmpty() ? "ACTIVATED" : "INVENTORY");
        target.put("canonicalStatus", stock.isEmpty() ? "activated" : "inventory");
    }

    private Map<String, Object> owned(long user, String no) {
        var rows = db.queryForList(ORDER + " WHERE o.user_id=? AND o.order_no=?", user, no);
        if (rows.isEmpty()) throw new BizException(404, "ORDER_NOT_FOUND");
        return rows.get(0);
    }

    private String effectiveStatus(Map<String, Object> order) {
        String status = (String) order.get("status");
        return "PENDING".equals(status) && millis(order.get("expires_at")) <= clock.millis() ? "EXPIRED" : status;
    }

    private Long millis(Object time) {
        if (time == null) return null;
        var timeValue = time instanceof LocalDateTime value ? value : ((java.sql.Timestamp) time).toLocalDateTime();
        return timeValue.atZone(clock.getZone()).toInstant().toEpochMilli();
    }

    private LocalDate day() {
        return VietnamBusinessPeriod.dateAt(clock.instant());
    }

    public Map<String, Object> paymentCommand(long userId, String kind, String key) {
        String operation = switch (kind) {
            case "trial-convert" -> "TRIAL_CONVERT";
            case "order-pay" -> "PAY";
            default -> throw new BizException(422, "PAYMENT_COMMAND_KIND_INVALID");
        };
        if (key == null || key.isBlank() || key.trim().length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        String scope = "ROBOT_ORDER_" + operation + ":" + userId;
        String requestHash = idempotency.retainedRequestHash(scope, key.trim());
        var answer = map("kind", kind, "commandKey", key, "status", "NOT_SEEN", "canResumeSameKey", true);
        if ("trial-convert".equals(kind)) {
            var claim = db.queryForList("SELECT claim_no FROM nx_robot_trial WHERE user_id=?", String.class, userId);
            answer.put("claimNo", claim.isEmpty() ? "" : claim.get(0));
            answer.put("paymentMethod", "WALLET");
        }
        if (requestHash == null) return answer;
        var result = idempotency.recoveryResult(scope, key.trim(), requestHash, ApiResult.class);
        if (result.status() == AdminIdempotencyService.RecoveryStatus.NOT_FOUND) return answer;
        var receipt = result.response();
        answer.put("canResumeSameKey", false);
        if (receipt != null && receipt.getCode() == 0) {
            answer.put("status", "SUCCEEDED");
            answer.put("receipt", receipt.getData());
            if (receipt.getData() instanceof Map<?, ?> data) {
                if (data.containsKey("productNo")) answer.put("productNo", data.get("productNo"));
                if (data.containsKey("claimNo")) answer.put("claimNo", data.get("claimNo"));
            }
        } else if (receipt != null && receipt.getCode() >= 400 && receipt.getCode() < 500) {
            answer.put("status", "REJECTED");
            answer.put("code", receipt.getCode());
            answer.put("message", receipt.getMessage());
            answer.put("receipt", receipt.getData());
        } else answer.put("status", result.status() == AdminIdempotencyService.RecoveryStatus.PROCESSING
                ? "PROCESSING" : "INDETERMINATE");
        return answer;
    }

    ApiResult<Map<String, Object>> trialCommand(long userId, String kind, String key) {
        String operation = switch (kind) {
            case "start" -> "TRIAL_START";
            case "cancel" -> "TRIAL_CANCEL";
            default -> throw new BizException(422, "TRIAL_COMMAND_KIND_INVALID");
        };
        if (key == null || key.isBlank() || key.trim().length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        String scope = "ROBOT_ORDER_" + operation + ":" + userId;
        var result = map("kind", kind, "commandKey", key.trim(), "status", "NOT_SEEN");
        String hash = idempotency.retainedRequestHash(scope, key.trim());
        if (hash == null) return ApiResult.ok(result);
        var receipt = idempotency.recoveryResult(scope, key.trim(), hash, ApiResult.class);
        if (receipt.response() != null && receipt.response().getCode() == 0
                && receipt.response().getData() instanceof Map<?, ?> data && data.get("claimNo") instanceof String claim) {
            result.put("status", "SUCCEEDED");
            result.put("claimNo", claim);
        } else if (receipt.response() != null && receipt.response().getCode() >= 400 && receipt.response().getCode() < 500) {
            result.put("status", "REJECTED");
            result.put("code", receipt.response().getCode());
            result.put("message", receipt.response().getMessage());
        } else result.put("status", receipt.status() == AdminIdempotencyService.RecoveryStatus.PROCESSING
                ? "PROCESSING" : "INDETERMINATE");
        return ApiResult.ok(result);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    ApiResult<Map<String, Object>> command(long user, String operation, String key, String body,
                                                   Supplier<ApiResult<Map<String, Object>>> callback) {
        String commandKey = requireOrderKey(key);
        boolean retainFailure = promotionCommands != null && promotionCommands.retainsRejection(user, operation, commandKey);
        ApiResult<Map<String, Object>> result = (ApiResult) idempotency.executeRetained("ROBOT_ORDER_" + operation + ":" + user, commandKey,
                HdPayPayoutDigest.sha(body), ApiResult.class, () -> {
                    try {
                        var response = callback.get();
                        if (promotionCommands != null) promotionCommands.completed(user, operation, commandKey, response);
                        return response;
                    } catch (BizException rejection) {
                        String reason = rejection.getMessage();
                        if (retainFailure && rejection.getCode() >= 400 && rejection.getCode() < 500
                                && reason != null && reason.matches("[A-Z][A-Z0-9_]{0,127}")) {
                            throw new ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection(
                                    rejection.getCode(), reason, RobotPromotionCommands.rejected(rejection));
                        }
                        throw rejection;
                    }
                });
        if (RobotPromotionCommands.retainedRejection(result)) {
            throw new BizException(result.getCode(), result.getMessage());
        }
        return result;
    }

    private void bindPromotion(long user, String operation, String key, String target, String body) {
        if (promotionCommands != null) promotionCommands.bind(user, operation, requireOrderKey(key), target, body);
    }

    public Map<String, Object> promotionCommand(long user, String operation, String target, String key) {
        if (promotionCommands == null) throw new BizException(403, "ROBOT_OPERATION_FORBIDDEN");
        return promotionCommands.own(user, operation, target, key, no -> history(user, owned(user, no)));
    }

    private String requireOrderKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        return key.trim();
    }

    private record BasketItem(Product product, int quantity) {
        BigDecimal subtotal() { return product.price().multiply(BigDecimal.valueOf(quantity)); }
    }

    private record Product(long id, String sku, String name, BigDecimal price, String inventory, int stock) {}
    record EligibilityFacts(int rank, int directs, BigDecimal allPoints, BigDecimal monthlyPoints, LocalDateTime utc) {}
}
