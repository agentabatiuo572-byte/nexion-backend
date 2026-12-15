package ffdd.opsconsole.growth.gift;

import ffdd.opsconsole.device.application.GiftTrialDeviceService;
import ffdd.opsconsole.device.application.HostingCenterService;
import ffdd.opsconsole.device.application.HardwareDailyUvtService;
import ffdd.opsconsole.device.application.TestCloudActivationAdmission;
import ffdd.opsconsole.promotion.application.PromotionNativeContractResolver;
import ffdd.opsconsole.promotion.mapper.PromotionMapper;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class GiftTrialProducts {
    private final HardwareDailyUvtService dailyUvt;
    private final JdbcTemplate db;
    private final PromotionMapper slots;
    private final HostingCenterService hosting;
    private final TestCloudActivationAdmission capacity;
    private final GiftTrialDeviceService expiry;

    // Read stock and outstanding returns in one snapshot, so a scheduled close cannot count twice.
    private static final String RETURNS = """
             FROM nx_gift_code_claim c
             JOIN nx_user_device d ON d.id=c.device_id AND d.user_id=c.user_id
            WHERE d.product_id=p.id AND d.source_channel='GIFT_CODE_TRIAL'
              AND d.ownership_status='OWNED' AND d.is_deleted=0
              AND c.ended_at IS NULL AND c.trial_ends_at<=
            """;

    record Product(String productNo, String name, String productType, int stock, int onHand,
                   BigDecimal dailyUvt, BigDecimal monthlyTarget, BigDecimal power) {
        BigDecimal dailyEstimate() { return monthlyTarget.divide(BigDecimal.valueOf(30), 12, RoundingMode.HALF_UP); }
    }

    Product inspect(String productNo, boolean lock) {
        return inspect(productNo, lock, null);
    }

    private Product inspect(String productNo, boolean lock, LocalDateTime cutoff) {
        String suffix = lock ? " FOR UPDATE" : "";
        List<Map<String,Object>> rows = db.queryForList("""
                SELECT p.*,s.power_text,s.name AS sku_name,p.stock+(SELECT COUNT(*)
                """ + RETURNS + """
                COALESCE(?,NOW(6))) AS available_stock FROM nx_product p
                JOIN nx_admin_device_sku s ON s.sku_id=p.product_no AND s.is_deleted=0
                WHERE p.product_no=? AND p.is_deleted=0 AND p.inventory_mode='FINITE'
                """ + suffix, cutoff, productNo);
        if (rows.isEmpty()) return null;
        var p = rows.get(0);
        var sku = Map.<String,Object>of("name", String.valueOf(p.get("sku_name")),
                "power_text", String.valueOf(p.get("power_text")));
        // E3 requires a GPU model on every physical instance, including gifts.
        if (!dailyUvt.appliesTo((String)p.get("series_code"))
                || !org.springframework.util.StringUtils.hasText((String)p.get("gpu_model"))
                || PromotionNativeContractResolver.giftFailure(p, sku) != null) return null;
        var targets = db.queryForList("""
                SELECT monthly_target_usdt FROM nx_sim_product_task_policy_version
                WHERE product_key=? AND effective_at<=NOW(6)
                ORDER BY effective_at DESC,version DESC LIMIT 1
                """ + suffix, BigDecimal.class, productNo);
        if (targets.isEmpty() || targets.get(0) == null || targets.get(0).signum() <= 0) return null;
        return new Product(productNo, (String)p.get("name"), (String)p.get("product_type"),
                ((Number)p.get("available_stock")).intValue(), ((Number)p.get("stock")).intValue(),
                (BigDecimal)p.get("daily_nex"), targets.get(0),
                PromotionNativeContractResolver.powerWatts(sku.get("power_text")));
    }

    List<Product> available() {
        return db.queryForList("""
                SELECT product_no FROM nx_product p WHERE is_deleted=0 AND product_type IN ('DEVICE','SERVER')
                AND inventory_mode='FINITE' AND (stock>0 OR EXISTS (SELECT 1
                """ + RETURNS + "NOW(6))) ORDER BY product_no", String.class).stream().map(no -> inspect(no, false))
                .filter(p -> p != null && p.stock() > 0).toList();
    }

    record Allocation(Product product, String center, String instance, String refusal) {}

    Allocation reserve(long userId, String productNo, String claimNo, LocalDateTime now) {
        expiry.expireForAccount(userId, now);
        if (slots.occupiedDeviceSlots(userId) >= slots.deviceSlotCap())
            return new Allocation(null, null, null, "GIFT_CODE_SLOT_FULL");
        expiry.expireForStock(productNo, now);
        Product product = inspect(productNo, true, now);
        if (product == null) return new Allocation(null, null, null, "GIFT_CODE_PRODUCT_UNAVAILABLE");
        if (product.stock() < 1) return new Allocation(null, null, null, "GIFT_CODE_OUT_OF_STOCK");
        // A return is still locked by its owner. Roll back without recording a false stock refusal.
        if (product.onHand() < 1) throw new BizException(503, "GIFT_TRIAL_CLOSE_CONFLICT");
        String instance = "GCT-" + claimNo;
        try {
            String center = hosting.requirePool().assign(instance);
            capacity.requireCapacity(1);
            return new Allocation(product, center, instance, null);
        } catch (BizException failure) {
            if (!Set.of("HOSTING_CENTERS_UNAVAILABLE", "TEST_CLOUD_RESOURCE_CAPACITY_UNAVAILABLE")
                    .contains(failure.getMessage())) throw failure;
            return new Allocation(null, null, null, "GIFT_CODE_NO_CAPACITY");
        }
    }

    long deliver(long userId, Allocation allocation, LocalDateTime at) {
        var p = allocation.product();
        int deducted = db.update("""
                UPDATE nx_product SET stock=stock-1,updated_at=NOW(6)
                WHERE product_no=? AND stock>0 AND inventory_mode='FINITE' AND is_deleted=0
                """, p.productNo());
        if (deducted != 1) throw new BizException(409, "GIFT_CODE_OUT_OF_STOCK");
        // MySQL rounds DATETIME(0) up at 500 ms, which can put an immediately read device in the future.
        LocalDateTime deviceTime = at.withNano(0);
        int inserted = db.update("""
                INSERT INTO nx_user_device(user_id,product_id,product_code,product_tier,series_code,instance_no,
                    name,device_type,generation,gpu_model,vram_total_gb,base_power_w,dc_location,
                    price_usdt_snapshot,ownership_status,source_channel,source_environment,run_id,status,
                    hashrate,daily_usdt,daily_nex,last_seen_at,purchased_at,activated_at,pending_deactivate,row_version,is_deleted)
                SELECT ?,id,product_no,tier,series_code,?,name,product_type,generation,gpu_model,vram_total_gb,?,?,
                    0,'OWNED','GIFT_CODE_TRIAL','PRODUCTION','','ACTIVE',hashrate,estimated_daily_usdt,daily_nex,?,?,?,0,0,0
                FROM nx_product WHERE product_no=? AND is_deleted=0
                """, userId, allocation.instance(), p.power(), allocation.center(), deviceTime, deviceTime, deviceTime, p.productNo());
        if (inserted != 1) throw new BizException(409, "GIFT_CODE_PRODUCT_UNAVAILABLE");
        return db.queryForObject("SELECT id FROM nx_user_device WHERE user_id=? AND instance_no=?",
                Long.class, userId, allocation.instance());
    }
}
