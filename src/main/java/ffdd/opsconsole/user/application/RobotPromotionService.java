package ffdd.opsconsole.user.application;

import ffdd.opsconsole.promotion.application.PromotionContractValidator;
import ffdd.opsconsole.promotion.application.PromotionEvaluationService;
import ffdd.opsconsole.promotion.application.PromotionPolicyResolver;
import ffdd.opsconsole.promotion.application.PromotionQuoteService;
import ffdd.opsconsole.promotion.application.PromotionRewardService;
import ffdd.opsconsole.promotion.domain.PromotionLegacyAssetView;
import ffdd.opsconsole.promotion.domain.PromotionRules;
import ffdd.opsconsole.promotion.mapper.PromotionMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static ffdd.opsconsole.promotion.domain.PromotionValues.*;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotPromotionService {
    private final JdbcTemplate db;
    private final PromotionMapper live;
    private final PromotionPolicyResolver policies;
    private final PromotionContractValidator validator;
    private final RobotAccountService accounts;
    private final RobotDeviceService devices;
    private final Clock clock;
    private final ffdd.opsconsole.platform.facade.PlatformConfigFacade config;

    @Transactional(readOnly = true)
    public Map<String, Object> referral(long owner, String activity) {
        var root = live.activity(activity, false);
        if (root.get("deleted_at") != null) throw new BizException(404, "PROMOTION_RESOURCE_NOT_FOUND");
        require("DIRECT_REFERRAL".equals(root.get("template")), "PROMOTION_NOT_REFERRAL");
        long orders = db.queryForObject("""
                SELECT COUNT(DISTINCT q.order_no) FROM nx_robot_promotion_quote q
                JOIN nx_robot_order o ON o.order_no=q.order_no
                JOIN nx_robot_purchase p ON p.order_no=o.order_no
                JOIN JSON_TABLE(q.snapshot,'$.awards[*]' COLUMNS (
                    beneficiary_id BIGINT PATH '$.beneficiaryId',beneficiary_role VARCHAR(32) PATH '$.beneficiaryRole'
                )) award ON award.beneficiary_id=? AND award.beneficiary_role='DIRECT_INVITER'
                WHERE q.activity_id=? AND q.status='ISSUED' AND o.status='PAID'
                  AND p.paid_at IS NOT NULL AND p.refunded_at IS NULL
                """, Long.class, owner, activity);
        return values("activityId", activity, "qualifyingOrders", orders,
                "ownRewards", rewardPage(owner, null, 100, activity, null, null).get("items"),
                "serverTime", clock.instant().toString());
    }

    private static final String REWARD_ROWS = """
            WITH robot_rewards AS (
                SELECT CONCAT('R',q.quote_id,'-',LPAD(a.position,6,'0')) AS obligation_id,
                    q.order_no,q.activity_id,q.snapshot,q.status,p.paid_at,p.refunded_at,a.position
                FROM nx_robot_promotion_quote q JOIN nx_robot_purchase p ON p.order_no=q.order_no
                JOIN JSON_TABLE(q.snapshot,'$.awards[*]' COLUMNS (
                    position FOR ORDINALITY, beneficiary_id BIGINT PATH '$.beneficiaryId',
                    asset VARCHAR(16) PATH '$.reward.type'
                )) a ON a.beneficiary_id=? AND a.asset<>'DISCOUNT_USDT'
                WHERE q.status IN ('ISSUED','REVERSED')
            )
            SELECT * FROM robot_rewards WHERE
            """;

    @Transactional(readOnly = true)
    public Map<String, Object> rewardPage(long owner, String cursor, int limit, String activity, String state, String order) {
        PromotionRewardService.requireRewardStateFilter(state);
        int size = Math.max(1, Math.min(limit, 100));
        var rows = db.queryForList(REWARD_ROWS + """
                (?='' OR activity_id=?) AND (?='' OR status=?)
                AND (?='' OR order_no=?) AND (?='' OR obligation_id>?)
                ORDER BY obligation_id LIMIT ?
                """, owner, text(activity), text(activity), text(state), text(state), text(order), text(order),
                text(cursor), text(cursor), size + 1);
        boolean more = rows.size() > size;
        var items = rows.stream().limit(size).map(this::rewardView).toList();
        return values("items", items, "nextCursor", more ? items.get(size - 1).get("obligationId") : null, "hasMore", more);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> reward(long owner, String obligationId) {
        var rows = db.queryForList(REWARD_ROWS + " obligation_id=?", owner, obligationId);
        if (rows.isEmpty()) throw new BizException(404, "PROMOTION_RESOURCE_NOT_FOUND");
        return rewardView(rows.get(0));
    }

    private Map<String, Object> rewardView(Map<String, Object> row) {
        var snapshot = parse(row.get("snapshot"));
        var quote = map(snapshot.get("public"));
        var awards = maps(snapshot.get("awards"));
        int index = Math.toIntExact(number(row.get("position"))) - 1;
        var award = awards.get(index);
        var reward = PromotionLegacyAssetView.reward(map(award.get("reward")));
        String rewardType = text(reward.get("type"));
        int effectIndex = Math.toIntExact(awards.subList(0, index).stream()
                .filter(a -> !"DISCOUNT_USDT".equals(map(a.get("reward")).get("type"))).count());
        var effect = maps(snapshot.get("effects")).get(effectIndex);
        String order = text(row.get("order_no"));
        var giftIds = effect.get("gift") instanceof String gift
                ? db.queryForList("SELECT id FROM nx_robot_device WHERE order_no=? ORDER BY id", Long.class, gift)
                : List.<Long>of();
        boolean reversed = "REVERSED".equals(row.get("status"));
        String ledgerNo = effect.get("ref") instanceof String ref ? ref + ":" + rewardType : null;
        BigDecimal recovered = null;
        BigDecimal outstanding = null;
        Object updatedAt = reversed ? row.get("refunded_at") : row.get("paid_at");
        if (reversed && ledgerNo != null) {
            BigDecimal total = PromotionQuoteService.rewardAmount(reward);
            var due = db.queryForList("""
                    SELECT remaining,updated_at FROM nx_robot_clawback_item
                    WHERE user_id=? AND asset=? AND reference_no=?
                    """, effect.get("beneficiary"), rewardType, effect.get("ref"));
            if (due.isEmpty()) {
                BigDecimal immediate = db.queryForObject("SELECT COALESCE(SUM(-amount),0) FROM nx_robot_wallet_entry WHERE bill_no=?",
                        BigDecimal.class, effect.get("ref") + ":COMMISSION:" + rewardType);
                outstanding = total.subtract(immediate);
            } else {
                outstanding = (BigDecimal) due.get(0).get("remaining");
                updatedAt = due.get(0).get("updated_at");
            }
            recovered = total.subtract(outstanding).setScale(6, java.math.RoundingMode.DOWN);
            outstanding = total.subtract(recovered);
        }
        var receipt = values("ledgerBizNo", ledgerNo, "earningsEntryNo", null, "deviceIds", giftIds,
                "instanceNos", giftIds.stream().map(id -> "RD-" + id).toList(),
                "source", "DEVICE".equals(rewardType) ? "PROMOTION_GIFT" : "PROMOTION_REWARD",
                "issuedAt", instant(row.get("paid_at")).toString());
        var disclosure = maps(quote.get("expectedRewards")).stream()
                .filter(r -> award.get("rewardRuleId").equals(r.get("rewardRuleId"))
                        && award.get("productNo").equals(r.get("lineId")))
                .findFirst().orElseThrow().get("disclosure");
        return values("obligationId", row.get("obligation_id"), "activityId", row.get("activity_id"),
                "version", quote.get("activityVersion"), "orderNo", order, "orderLineId", award.get("productNo"),
                "ruleId", award.get("ruleId"), "rewardRuleId", award.get("rewardRuleId"), "unitSeq", award.get("unitSeq"),
                "beneficiaryRole", award.get("beneficiaryRole"), "reward", reward, "state", row.get("status"),
                "revision", reversed ? 2 : 1, "refundHold", false, "refundRequestIds", List.of(), "assetReceipt", receipt,
                "recoveredAmount", recovered == null ? null : money(recovered),
                "recoveryOutstanding", outstanding == null ? null : money(outstanding), "commandId", null,
                "updatedAt", instant(updatedAt).toString(), "disclosure", disclosure);
    }

    Map<String, Object> prices(List<Map<String, Object>> items, BigDecimal voucherDiscount) {
        var subtotal = items.stream().map(line -> decimal(line.get("subtotalUsdt"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        long version = 1;
        BigDecimal discount = voucherDiscount;
        if (items.size() > 1) {
            var policy = ffdd.opsconsole.shared.canonical.BundleDiscountPolicy.require(config::activeValue);
            version = config.activeValue(ffdd.opsconsole.shared.canonical.BundleDiscountPolicy.VERSION_KEY)
                    .filter(value -> value.matches("[1-9][0-9]{0,17}")).map(Long::parseLong)
                    .orElseThrow(() -> new BizException(503, "BUNDLE_DISCOUNT_POLICY_UNAVAILABLE"));
            discount = subtotal.multiply(policy.rateFor(items.size())).setScale(6, java.math.RoundingMode.HALF_UP);
        }
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < items.size(); i++) {
            var line = items.get(i);
            var lineSubtotal = decimal(line.get("subtotalUsdt"));
            var share = i == items.size() - 1 ? discount.subtract(allocated)
                    : discount.multiply(lineSubtotal).divide(subtotal, 6, java.math.RoundingMode.DOWN);
            line.put("discountUsdt", money(share));
            line.put("payableUsdt", money(lineSubtotal.subtract(share)));
            line.put("promotionDiscountUsdt", money(BigDecimal.ZERO));
            allocated = allocated.add(share);
        }
        return values("items", items, "subtotalUsdt", money(subtotal), "discountUsdt", money(discount),
                "amountUsdt", money(subtotal.subtract(discount)), "bundlePolicyVersion", version,
                "promotionDiscountUsdt", money(BigDecimal.ZERO), "discountRate",
                discount.divide(subtotal, 8, java.math.RoundingMode.HALF_UP));
    }

    Map<String, Object> quote(long user, Map<String, Object> request, List<PromotionRules.Selection> selections,
                              Map<String, Object> basePrice) {
        validator.validate("QuoteInput", request);
        var now = clock.instant();
        String selected = text(request.get("activityId"));
        String activity = null;
        Long version = null;
        List<Map<String, Object>> awards = List.of();
        Map<String, Object> firstPurchase = null;
        Map<String, Object> chosenContract = Map.of();
        Map<String, Object> chosenPolicies = Map.of();
        long ttl = 60;
        for (var row : live.list("""
                SELECT p.activity_id,p.active_version,v.content_hash,v.contract_json FROM nx_promotion p
                JOIN nx_promotion_version v ON v.activity_id=p.activity_id AND v.version=p.active_version
                WHERE p.deleted_at IS NULL AND p.status IN ('ACTIVE','SCHEDULED') AND v.status='PUBLISHED'
                  AND v.starts_at<=? AND v.ends_at>? ORDER BY p.activity_id
                """, timestamp(now), timestamp(now))) {
            String id = text(row.get("activity_id"));
            if (selected.isEmpty() && Boolean.FALSE.equals(request.get("autoSelectPromotion"))) break;
            if (!selected.isEmpty() && !selected.equals(id)) continue;
            var contract = parse(row.get("contract_json"));
            require(hash(contract).equals(row.get("content_hash")), "PROMOTION_VERSION_INVALID");
            validator.validateRecorded("PromotionContract", contract);
            require(((List<?>) request.get("clientCapabilities")).containsAll((List<?>) contract.get("minimumClientCapabilities")),
                    "PROMOTION_CLIENT_UPDATE_REQUIRED");
            var policy = policies.resolve(contract, false);
            if (!text(request.get("voucherId")).isEmpty() && (!"ALLOW".equals(PromotionPolicyResolver.content(policy, "stacking").get("voucher"))
                    || !db.queryForObject("SELECT stack_with_others FROM nx_growth_voucher WHERE voucher_id=?", Boolean.class, request.get("voucherId")))) continue;
            if (selections.size() > 1 && !"ALLOW".equals(PromotionPolicyResolver.content(policy, "stacking").get("bundleDiscount"))) continue;
            var first = PromotionPolicyResolver.content(policy, "firstPurchase");
            var proposed = evaluate(id, contract, policy, selections, user);
            if (proposed.isEmpty()) continue;
            checkGifts(proposed, selections, false);
            require(activity == null, "PROMOTION_EXCLUSIVE_ACTIVITY_CONFLICT");
            activity = id;
            version = number(row.get("active_version"));
            awards = proposed;
            firstPurchase = first;
            chosenContract = contract;
            chosenPolicies = policy;
            ttl = Math.min(number(PromotionPolicyResolver.content(policy, "quote").get("ttlSeconds")),
                    Math.max(1, java.time.Duration.between(now, instant(contract.get("endsAt"))).toSeconds()));
        }
        require(selected.isEmpty() || activity != null, "PROMOTION_NOT_ELIGIBLE_OR_UNAVAILABLE");
        String id = id("PQ");
        var price = PromotionQuoteService.applyDiscounts(basePrice, awards);
        var rewards = PromotionQuoteService.expected(awards, activity, version);
        for (var item : rewards) {
            item.put("disclosure", ffdd.opsconsole.promotion.application.PromotionPublicService.disclosure(
                    live, chosenContract, chosenPolicies, map(item.get("reward"))));
        }
        var projected = values("quoteId", id, "quoteHash", "0".repeat(64), "expiresAt", now.plusSeconds(ttl).toString(),
                "serverTime", now.toString(), "itemCount", selections.size(),
                "quantity", selections.stream().mapToInt(PromotionRules.Selection::quantity).sum(), "items", price.get("items"),
                "subtotalUsdt", price.get("subtotalUsdt"), "discountUsdt", price.get("discountUsdt"),
                "promotionDiscountUsdt", price.get("promotionDiscountUsdt"), "amountUsdt", price.get("amountUsdt"),
                "bundlePolicyVersion", price.get("bundlePolicyVersion"), "activityId", activity, "activityVersion", version, "eligibility", "ELIGIBLE",
                "expectedRewards", rewards, "warnings", List.of(),
                "reserved", false);
        var snapshot = values("public", projected, "voucherId", request.get("voucherId"),
                "awards", awards, "activityEndsAt", chosenContract.get("endsAt"), "contractHash", chosenContract.isEmpty() ? null : hash(chosenContract), "restore", firstPurchase != null && Boolean.TRUE.equals(firstPurchase.get("restoreAfterRefund")),
                "firstBuyer", !chosenContract.isEmpty() && (Set.of("FIRST_PURCHASE", "DIRECT_REFERRAL").contains(chosenContract.get("template"))
                        || PromotionRules.requiresFirstPurchase(map(chosenContract.get("buyerAudience")))),
                "firstInviter", chosenContract.get("inviterAudience") != null
                        && PromotionRules.requiresFirstPurchase(map(chosenContract.get("inviterAudience"))));
        projected.put("quoteHash", hash(snapshot));
        validator.validate("Quote", projected);
        db.update("""
                INSERT INTO nx_robot_promotion_quote(quote_id,buyer_id,activity_id,snapshot,expires_at,status)
                VALUES (?,?,?,?,?,'QUOTED')
                """, id, user, activity, json(snapshot), LocalDateTime.ofInstant(now.plusSeconds(ttl), StorageTime.ZONE));
        return projected;
    }

    record Placement(Map<String, Object> quote, LocalDateTime endsAt) {}

    Placement reserve(long user, String quote, String voucher, Map<String, Object> current) {
        if (quote == null) return new Placement(Map.of(), null);
        var rows = db.queryForList("""
                SELECT snapshot FROM nx_robot_promotion_quote WHERE quote_id=? AND buyer_id=? AND status='QUOTED' AND expires_at>?
                FOR UPDATE
                """, String.class, quote, user, LocalDateTime.now(clock));
        require(!rows.isEmpty(), "PROMOTION_QUOTE_EXPIRED_OR_UNAVAILABLE");
        var snapshot = parse(rows.get(0));
        var projected = map(snapshot.get("public"));
        var originalLines = maps(projected.get("items"));
        var currentLines = maps(current.get("items"));
        require(new HashSet<>(PromotionQuoteService.selections(current)).equals(new HashSet<>(PromotionQuoteService.selections(projected)))
                && text(voucher).equals(text(snapshot.get("voucherId"))), "PROMOTION_ORDER_ITEMS_MISMATCH");
        require(number(current.get("bundlePolicyVersion")) == number(projected.get("bundlePolicyVersion"))
                && decimal(current.get("subtotalUsdt")).compareTo(decimal(projected.get("subtotalUsdt"))) == 0
                && decimal(current.get("discountUsdt")).compareTo(decimal(projected.get("discountUsdt"))
                    .subtract(decimal(projected.get("promotionDiscountUsdt")))) == 0
                && currentLines.stream().allMatch(currentLine -> originalLines.stream().anyMatch(line ->
                    currentLine.get("productNo").equals(line.get("productNo"))
                    && decimal(currentLine.get("unitPriceUsdt")).compareTo(decimal(line.get("unitPriceUsdt"))) == 0)),
                "ORDER_AMOUNT_CHANGED");
        LocalDateTime endsAt = null;
        if (projected.get("activityId") instanceof String activity) {
            var root = live.activity(activity, false);
            require(root.get("deleted_at") == null && Set.of("ACTIVE", "SCHEDULED").contains(text(root.get("status")))
                    && root.get("active_version") != null && number(root.get("active_version")) == number(projected.get("activityVersion")),
                    "PROMOTION_QUOTE_VERSION_CHANGED");
            var version = live.version(activity, number(projected.get("activityVersion")), false);
            var contract = parse(version.get("contract_json"));
            require("PUBLISHED".equals(version.get("status")) && hash(contract).equals(version.get("content_hash"))
                    && (snapshot.get("contractHash") == null || snapshot.get("contractHash").equals(version.get("content_hash"))),
                    "PROMOTION_QUOTE_VERSION_CHANGED");
            var until = instant(snapshot.get("activityEndsAt"));
            require(until.isAfter(clock.instant()), "PROMOTION_ACTIVITY_CLOSED");
            var currentAwards = evaluate(activity, contract, policies.resolve(contract, false),
                    PromotionQuoteService.selections(projected), user).stream().map(a -> hash(a)).collect(java.util.stream.Collectors.toSet());
            require(maps(snapshot.get("awards")).stream().allMatch(award -> currentAwards.contains(hash(award))),
                    "PROMOTION_ELIGIBILITY_CHANGED");
            endsAt = LocalDateTime.ofInstant(until, StorageTime.ZONE);
        }
        return new Placement(projected, endsAt);
    }

    void link(String quote, String order) {
        if (quote != null) changed(db.update("""
                UPDATE nx_robot_promotion_quote SET order_no=?,status='RESERVED' WHERE quote_id=? AND status='QUOTED'
                """, order, quote));
    }

    BigDecimal discount(String order) {
        var projected = projection(order);
        return projected.isEmpty() ? BigDecimal.ZERO : decimal(projected.get("promotionDiscountUsdt"));
    }

    Map<String, Object> projection(String order) {
        var rows = db.queryForList("SELECT snapshot FROM nx_robot_promotion_quote WHERE order_no=?", String.class, order);
        return rows.isEmpty() ? Map.of() : map(parse(rows.get(0)).get("public"));
    }

    void issue(String order, List<PromotionRules.Selection> selections) {
        var rows = db.queryForList("""
                SELECT snapshot FROM nx_robot_promotion_quote WHERE order_no=? AND status='RESERVED' FOR UPDATE
                """, String.class, order);
        if (rows.isEmpty()) return;
        var snapshot = parse(rows.get(0));
        var awards = maps(snapshot.get("awards"));
        var priorBuyers = new HashSet<Long>();
        for (var award : awards) {
            String role = text(award.get("beneficiaryRole"));
            if (Boolean.TRUE.equals(snapshot.get("BUYER".equals(role) ? "firstBuyer" : "firstInviter"))) {
                priorBuyers.add(number(award.get("beneficiaryId")));
            }
        }
        for (long buyer : priorBuyers) {
            boolean restore = Boolean.TRUE.equals(snapshot.get("restore"));
            boolean paid = db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                    LEFT JOIN nx_robot_promotion_quote q ON q.order_no=o.order_no
                    WHERE o.user_id=? AND p.paid_at IS NOT NULL AND o.order_no<>? AND
                      (NOT ? OR o.status='PAID' OR (q.status='REVERSED' AND JSON_UNQUOTE(JSON_EXTRACT(q.snapshot,'$.restore'))='false')))
                    """, Boolean.class, buyer, order, restore);
            require(!paid, "PROMOTION_PAYMENT_ELIGIBILITY_LOST");
        }
        checkGifts(awards, selections, true);
        var effects = new ArrayList<Map<String, Object>>();
        for (int index = 0; index < awards.size(); index++) {
            var award = awards.get(index);
            long beneficiary = number(award.get("beneficiaryId"));
            accounts.lockActiveAccount(beneficiary);
            var reward = map(award.get("reward"));
            String asset = text(reward.get("type"));
            String ref = order + ":H4:" + index;
            switch (asset) {
                case "DISCOUNT_USDT" -> { }
                case "USDT", "UVT", "NEX" -> {
                    BigDecimal credit = PromotionQuoteService.rewardAmount(reward);
                    var usdt = "USDT".equals(asset) ? credit : BigDecimal.ZERO;
                    var uvt = "USDT".equals(asset) ? BigDecimal.ZERO : credit;
                    accounts.credit(beneficiary, usdt, uvt, "promotion", ref);
                    effects.add(values("beneficiary", beneficiary, "usdt", usdt, "uvt", uvt, "ref", ref));
                }
                case "DEVICE" -> {
                    String gift = devices.grantPromotionGift(beneficiary, text(reward.get("giftProductNo")),
                            Math.toIntExact(number(reward.get("quantity"))));
                    effects.add(values("gift", gift));
                }
                default -> throw new BizException(409, "PROMOTION_REWARD_TYPE_UNSUPPORTED");
            }
        }
        snapshot.put("effects", effects);
        db.update("UPDATE nx_robot_promotion_quote SET snapshot=?,status='ISSUED' WHERE order_no=?", json(snapshot), order);
    }

    void refund(String order) {
        var rows = db.queryForList("""
                SELECT snapshot FROM nx_robot_promotion_quote WHERE order_no=? AND status='ISSUED' FOR UPDATE
                """, String.class, order);
        if (rows.isEmpty()) return;
        var snapshot = parse(rows.get(0));
        for (var effect : maps(snapshot.get("effects"))) {
            if (effect.get("gift") instanceof String gift) {
                db.update("UPDATE nx_robot_device SET slot_state='STOPPED' WHERE order_no=?", gift);
                db.update("UPDATE nx_robot_order SET status='REFUNDED' WHERE order_no=?", gift);
            } else {
                long beneficiary = number(effect.get("beneficiary"));
                accounts.lockAccount(beneficiary);
                accounts.reverseCommission(beneficiary, text(effect.get("ref")), decimal(effect.get("usdt")), decimal(effect.get("uvt")));
            }
        }
        db.update("UPDATE nx_robot_promotion_quote SET status='REVERSED' WHERE order_no=?", order);
    }

    private void checkGifts(List<Map<String, Object>> awards, List<PromotionRules.Selection> selections, boolean lock) {
        var gifts = new java.util.TreeMap<String, Integer>();
        for (var award : awards) {
            var reward = map(award.get("reward"));
            if ("DEVICE".equals(reward.get("type"))) {
                gifts.merge(text(reward.get("giftProductNo")), Math.toIntExact(number(reward.get("quantity"))), Integer::sum);
            }
        }
        for (var selected : selections) {
            gifts.computeIfPresent(selected.productNo(), (sku, count) -> count + selected.quantity());
        }
        gifts.forEach((sku, quantity) -> {
            var product = live.product(sku, lock);
            var catalog = live.requiredRow("SELECT * FROM nx_admin_device_sku WHERE sku_id=? AND is_deleted=0", sku);
            require(ffdd.opsconsole.promotion.application.PromotionNativeContractResolver.giftFailure(product, catalog) == null,
                    "PROMOTION_DEVICE_RIGHTS_EXECUTOR_UNSUPPORTED");
            require("UNLIMITED".equals(product.get("inventory_mode")) || (product.get("stock") != null
                    && number(product.get("stock")) >= quantity), "PRODUCT_OUT_OF_STOCK");
        });
    }

    private List<Map<String, Object>> evaluate(String activity, Map<String, Object> contract, Map<String, Object> policy,
                                               List<PromotionRules.Selection> selections, long user) {
        var buyer = account(user, map(contract.get("buyerAudience")), policy);
        var inviter = buyer.sponsorId() == null || contract.get("inviterAudience") == null ? null
                : account(buyer.sponsorId(), map(contract.get("inviterAudience")), policy);
        var groups = new HashMap<String, Long>();
        var orders = new HashMap<String, Long>();
        for (String saved : db.queryForList("""
                SELECT q.snapshot FROM nx_robot_promotion_quote q LEFT JOIN nx_robot_purchase p ON p.order_no=q.order_no
                WHERE q.activity_id=? AND (q.status='ISSUED' OR (q.status='RESERVED' AND p.expires_at>?))
                """, String.class, activity, LocalDateTime.now(clock))) {
            var seen = new HashSet<String>();
            for (var award : maps(parse(saved).get("awards"))) {
                String key = number(award.get("beneficiaryId")) + ":" + award.get("beneficiaryRole");
                groups.merge(key + ":" + award.get("ruleId"), 1L, Long::sum);
                if (seen.add(key)) orders.merge(key, 1L, Long::sum);
            }
        }
        return PromotionRules.evaluate(contract, selections, buyer, inviter, PromotionPolicyResolver.content(policy, "firstPurchase"),
                clock.instant(), groups, orders).stream().map(PromotionEvaluationService::award).toList();
    }

    public PromotionRules.Account account(long id, Map<String, Object> audience, Map<String, Object> policy) {
        var user = db.queryForMap("SELECT registered_at,rank_code,sponsor_id,enabled FROM nx_robot_account WHERE id=?", id);
        var facts = db.queryForMap("""
                SELECT COUNT(*) AS ever,SUM(o.status='PAID') AS valid,
                    SUM(o.status='PAID' OR (q.order_no IS NOT NULL AND q.status='REVERSED'
                      AND JSON_UNQUOTE(JSON_EXTRACT(q.snapshot,'$.restore'))='false')) AS first_paid,
                    MAX(CASE WHEN o.status='PAID' THEN p.paid_at END) AS last_paid
                FROM nx_robot_order o JOIN nx_robot_purchase p ON o.order_no=p.order_no
                LEFT JOIN nx_robot_promotion_quote q ON q.order_no=o.order_no
                WHERE o.user_id=? AND p.paid_at IS NOT NULL
                """, id);
        long owned = 0;
        if (!"ANY".equals(audience.get("devicePresence")) && audience.get("deviceAudiencePolicy") != null) {
            var devicesPolicy = map(PromotionPolicyResolver.resolveReference(policy, map(audience.get("deviceAudiencePolicy"))).get("content"));
            owned = db.queryForList("""
                    SELECT d.slot_state,o.source FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                    WHERE d.user_id=? AND d.phone_device=0 AND d.slot_state<>'STOPPED'
                    """, id).stream().filter(d -> ((List<?>) devicesPolicy.get("sources")).contains(d.get("source"))
                    && ((List<?>) devicesPolicy.get("states")).contains(d.get("slot_state"))).count();
        }
        return new PromotionRules.Account(id, instant(user.get("registered_at")), text(user.get("rank_code")), "VN",
                user.get("sponsor_id") == null ? null : number(user.get("sponsor_id")),
                Boolean.TRUE.equals(user.get("enabled")), number(facts.get("ever")),
                facts.get("valid") == null ? 0 : number(facts.get("valid")),
                facts.get("last_paid") == null ? null : instant(facts.get("last_paid")), owned,
                facts.get("first_paid") == null ? 0 : number(facts.get("first_paid")));
    }
}
