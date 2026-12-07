package ffdd.opsconsole.user.application;

import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.capacity.E3DeviceCapacityPolicy;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.application.DirectReferralPolicyService;
import ffdd.opsconsole.team.domain.DirectReferralPolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotDeviceService {
    static final int ACTIVE_SLOTS = 6;
    private static final String PRODUCT = """
            SELECT product_no,name,product_type,price_usdt,estimated_daily_usdt,daily_nex
            FROM nx_product WHERE is_deleted=0 AND status IN ('ACTIVE','ON_SALE')
            """;
    private static final String DEVICES = """
            SELECT d.id,d.phone_device,d.slot_state,d.daily_usdt,d.daily_uvt,
              COALESCE(i.sku_id,o.sku_id) AS sku_id,COALESCE(i.product_name,o.product_name) AS product_name,o.purchase_day,
              (SELECT COALESCE(SUM(e.usdt),0) FROM nx_robot_device_earning e WHERE e.device_id=d.id) AS total_usdt,
              (SELECT COALESCE(SUM(e.uvt),0) FROM nx_robot_device_earning e WHERE e.device_id=d.id) AS total_uvt
            FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
            LEFT JOIN nx_robot_purchase_item i ON i.order_no=d.order_no AND i.sku_id=d.purchase_sku
            """;

    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final SupportBindingMapper support;
    private final DirectReferralPolicyService referralPolicy;
    private final RobotSalesService sales;
    private final CanonicalStateMapper canonical;

    public record Grant(String skuId, int quantity, LocalDate purchasedAt, Boolean settleUpline, String operationNote) {}
    public record DailyEarning(String dailyUsdt, String dailyUvt, String operationNote) {}
    public record Backfill(int days, String operationNote) {}
    private record Product(String sku, String name, boolean phone, BigDecimal price, BigDecimal usdt, BigDecimal uvt) {}

    public Map<String, Object> options() {
        List<Map<String, String>> agents = support.customerOrderAdvisors(null).stream()
                .filter(agent -> support.eligibleAgent(agent.adminId()) == 1)
                .map(agent -> Map.of("id", agent.adminId().toString(), "name", agent.name())).toList();
        return Map.of("supportAgents", agents, "tags", List.of("DEMO", "TRAINING", "TEST"),
                "products", db.query(PRODUCT + " ORDER BY product_no", this::product).stream().map(p -> Map.of(
                        "skuId", p.sku(), "name", p.name(), "phoneDevice", p.phone(),
                        "priceUsdt", money(p.price()), "dailyUsdt", money(p.usdt()), "dailyUvt", money(p.uvt()))).toList(),
                "payoutNetworks", List.of("USDT-BEP20", "USDT-ERC20"));
    }

    public Map<String, Object> devices(long userId, int pageNum, int pageSize) {
        RobotAccountService.checkPage(pageNum, pageSize);
        requireAccount(userId);
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_device WHERE user_id=?", Long.class, userId);
        var records = db.query(DEVICES + " WHERE d.user_id=? ORDER BY d.id DESC LIMIT ? OFFSET ?", this::device,
                userId, pageSize, (pageNum - 1L) * pageSize);
        return Map.of("slots", Map.of("used", usedSlots(userId), "cap", ACTIVE_SLOTS),
                "page", new PageResult<>(total, pageNum, pageSize, records));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> appFleet(long userId, String sessionId) {
        var profile = db.queryForObject("""
                SELECT r.registered_at,w.usdt,w.uvt,s.surface FROM nx_robot_account r
                JOIN nx_robot_wallet w ON w.user_id=r.id JOIN nx_robot_session s ON s.user_id=r.id
                WHERE r.id=? AND s.session_id=?
                """, (rs, i) -> new FleetProfile(rs.getObject(1, LocalDateTime.class), rs.getBigDecimal(2),
                rs.getBigDecimal(3), "APP".equals(rs.getString(4))), userId, sessionId);
        var devices = db.query("""
                SELECT d.id,d.slot_state,d.phone_device,d.daily_usdt,d.daily_uvt,
                    COALESCE(i.product_name,o.product_name) AS product_name,COALESCE(i.sku_id,o.sku_id) AS sku_id,o.purchase_day,
                    COALESCE(i.unit_price_usdt-i.discount_usdt/i.quantity,o.amount_usdt/o.quantity),
                    COALESCE(p.gpu_model,i.product_name,o.product_name) AS gpu,COALESCE(p.vram_total_gb,0) AS vram,p.cover_url,p.series_code,p.product_type,
                    COALESCE(SUM(e.usdt),0) AS cumulative,COALESCE(SUM(CASE WHEN e.business_day=? THEN e.usdt END),0) AS today_usdt,
                    COALESCE(SUM(CASE WHEN e.business_day=? THEN e.uvt END),0) AS today_uvt
                FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                LEFT JOIN nx_robot_purchase_item i ON i.order_no=d.order_no AND i.sku_id=d.purchase_sku
                LEFT JOIN nx_product p ON p.product_no=COALESCE(i.sku_id,o.sku_id) AND p.is_deleted=0
                LEFT JOIN nx_robot_device_earning e ON e.device_id=d.id
                WHERE d.user_id=? AND d.slot_state<>'STOPPED' AND (? OR d.phone_device=0)
                GROUP BY d.id,d.slot_state,d.phone_device,d.daily_usdt,d.daily_uvt,o.product_name,o.sku_id,o.purchase_day,
                    o.amount_usdt,o.quantity,i.product_name,i.sku_id,i.unit_price_usdt,i.discount_usdt,i.quantity,
                    p.gpu_model,p.vram_total_gb,p.cover_url,p.series_code,p.product_type ORDER BY d.id
                """, (rs, i) -> {
                    String status = rs.getString("slot_state");
                    long purchased = VietnamBusinessPeriod.storageBoundary(rs.getObject("purchase_day", LocalDate.class))
                            .atZone(clock.getZone()).toInstant().toEpochMilli();
                    return map("id", rs.getLong("id"), "rowVersion", 0, "instanceNo", "RD-" + rs.getLong("id"),
                            "name", rs.getString("product_name"), "deviceType", rs.getBoolean("phone_device") ? "PHONE" : "DEVICE",
                            "productCode", rs.getString("sku_id"), "imageUrl", rs.getString("cover_url"), "status", status,
                            "pendingDeactivate", false, "activatedAt", "ACTIVE".equals(status) ? purchased : null,
                            "deactivatedAt", null, "purchasedAt", purchased, "dailyUsdt", rs.getBigDecimal("daily_usdt"),
                            "dailyNex", rs.getBigDecimal("daily_uvt"), "todayEarningsUsdt", rs.getBigDecimal("today_usdt"),
                            "todayEarningsNex", rs.getBigDecimal("today_uvt"), "gpuModel", rs.getString("gpu"), "vramTotalGb", rs.getInt("vram"),
                            "basePowerW", 0, "location", "—", "capacityPct", 100, "capacityAgeMonths", 0,
                            "capacityConfigKey", capacityKey(rs.getString("series_code"), rs.getString("product_type"), rs.getBoolean("phone_device")), "capacitySubsidized", false, "capacitySubsidyDays", 0,
                            "capacitySubsidyRemainingDays", 0, "capacitySubsidyEndsAt", null,
                            "actualPaidUsdt", rs.getBigDecimal(9), "cumulativeOutputUsdt", rs.getBigDecimal("cumulative"));
                }, today(), today(), userId, profile.app());
        SlotUsage slots = slotUsage(userId);
        var active = devices.stream().filter(device -> "ACTIVE".equals(device.get("status"))).toList();
        // The App installs the device lifecycle from this schedule, so robots get the same E3 config as real users.
        var schedule = new LinkedHashMap<String, String>();
        canonical.e3CapacityConfig().forEach(row -> schedule.put(row.configKey(), row.configValue()));
        if (!devices.isEmpty() && !E3DeviceCapacityPolicy.validConfig(schedule)) throw new BizException(409, "E3_CAPACITY_CONFIG_INCOMPLETE");
        return map("devices", devices, "dailyUsdt", sum(active, "dailyUsdt"), "dailyNex", sum(active, "dailyNex"),
                "realizedTodayUsdt", sum(devices, "todayEarningsUsdt"), "realizedTodayNex", sum(devices, "todayEarningsNex"),
                "walletUsdt", profile.usdt(), "walletNex", profile.uvt(), "serverNow", clock.millis(),
                "userJoinedAt", profile.joined().atZone(clock.getZone()).toInstant().toEpochMilli(), "timezone", clock.getZone().getId(),
                "slotCap", ACTIVE_SLOTS, "slotsUsed", slots.used(), "reservedSlotCount", slots.reservedOrders(),
                "trialSlotCount", slots.trials(), "capacitySchedule", schedule,
                "source", "nx_user_device + nx_compute_receipt + nx_compute_e3_config", "sourceEnvironment", "PRODUCTION",
                "runId", "", "serverCanonical", true,
                // Robots see their devices but cannot operate them in the App (PRD 第 5 节「设备操作」).
                "restrictedFeatures", List.of("DEVICE_CONTROL"));
    }

    /** Same E3 classification as real devices; a product without a known series keeps the unclassified key. */
    private static String capacityKey(String seriesCode, String productType, boolean phone) {
        String type = productType == null || productType.isBlank() ? (phone ? "PHONE" : "DEVICE") : productType;
        String key = E3DeviceCapacityPolicy.classify(seriesCode, type);
        return key == null ? "FLEET" : key;
    }

    private BigDecimal sum(List<Map<String, Object>> devices, String field) {
        return devices.stream().map(device -> (BigDecimal) device.get(field)).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private record FleetProfile(LocalDateTime joined, BigDecimal usdt, BigDecimal uvt, boolean app) {}

    public PageResult<Map<String, Object>> orders(long userId, int pageNum, int pageSize) {
        RobotAccountService.checkPage(pageNum, pageSize);
        requireAccount(userId);
        String visible = """
                FROM nx_robot_order WHERE user_id=? AND status IN ('PAID','REFUNDED')
                """;
        long total = db.queryForObject("SELECT COUNT(*) " + visible, Long.class, userId);
        return new PageResult<>(total, pageNum, pageSize, db.query("""
                SELECT order_no,product_name,quantity,amount_usdt,
                    CASE source WHEN 'TRIAL_CONVERT' THEN 'PURCHASE' WHEN 'PROMOTION_GIFT' THEN 'GRANT' ELSE source END,
                    purchase_day, CASE WHEN status='PAID' AND source IN ('GRANT','RANK_REWARD','PROMOTION_GIFT')
                        THEN 'GRANTED' ELSE status END
                """ + visible + " ORDER BY purchase_day DESC,order_no DESC LIMIT ? OFFSET ?",
                (rs, i) -> Map.of("orderNo", rs.getString(1), "productName", rs.getString(2),
                    "quantity", rs.getInt(3), "amountUsdt", money(rs.getBigDecimal(4)), "source", rs.getString(5),
                    "purchasedAt", rs.getDate(6).toString(), "status", rs.getString(7),
                    "refundable", "PURCHASE".equals(rs.getString(5)) && "PAID".equals(rs.getString(7))),
                userId, pageSize, (pageNum - 1L) * pageSize));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> grant(long userId, Grant request, String key) {
        accounts.lockTopology();
        accounts.lockAccount(userId);
        String note = RobotAccountService.optional(request.operationNote(), 200);
        if (request.quantity() < 1 || request.quantity() > 20) throw new BizException(422, "ROBOT_QUANTITY_INVALID");
        LocalDate bought = request.purchasedAt();
        if (bought == null || bought.isAfter(today())) throw new BizException(422, "ROBOT_DATE_IN_FUTURE");
        LocalDateTime registered = db.queryForObject("SELECT registered_at FROM nx_robot_account WHERE id=?",
                LocalDateTime.class, userId);
        if (bought.isBefore(VietnamBusinessPeriod.dateAt(registered.atZone(clock.getZone()).toInstant()))) {
            throw new BizException(422, "ROBOT_PURCHASE_BEFORE_REGISTERED");
        }
        var products = db.query(PRODUCT + " AND product_no=?", this::product, request.skuId());
        if (products.isEmpty()) throw new BizException(422, "ROBOT_PRODUCT_INVALID");
        Product product = products.get(0);
        String order = "RO-" + UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT);
        BigDecimal amount = product.price().multiply(BigDecimal.valueOf(request.quantity()));
        db.update("""
                INSERT INTO nx_robot_order(order_no,user_id,sku_id,product_name,quantity,amount_usdt,source,purchase_day,status)
                VALUES (?,?,?,?,?,?,'GRANT',?,'PAID')
                """, order, userId, product.sku(), product.name(), request.quantity(), amount, bought);
        List<String> devices = deliver(userId, order, product, request.quantity());
        if (!Boolean.FALSE.equals(request.settleUpline())
                && db.queryForObject("SELECT sponsor_id FROM nx_robot_account WHERE id=?", Long.class, userId) != null) {
            sales.record(userId, order, amount, bought);
        }
        var result = Map.<String, Object>of("orderNo", order, "deviceIds", devices);
        accounts.record(userId, "DEVICES_GRANT", null, result, note, key);
        return result;
    }

    List<String> deliverPurchase(long userId, String orderNo, String sku, int quantity) {
        return deliverPurchase(userId, orderNo, sku, quantity, false);
    }

    List<String> deliverPurchase(long userId, String orderNo, String sku, int quantity, boolean bundle) {
        var products = db.query(PRODUCT + " AND product_no=?", this::product, sku);
        if (products.isEmpty()) throw new BizException(409, "ORDER_PRODUCT_UNAVAILABLE");
        return deliver(userId, orderNo, products.get(0), quantity, bundle ? sku : null);
    }

    String grantPromotionGift(long userId, String sku, int quantity) {
        String order = "RO-" + UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT);
        var products = db.query(PRODUCT + " AND product_no=?", this::product, sku);
        if (products.isEmpty()) throw new BizException(409, "ORDER_PRODUCT_UNAVAILABLE");
        var product = products.get(0);
        db.update("""
                INSERT INTO nx_robot_order(order_no,user_id,sku_id,product_name,quantity,amount_usdt,source,purchase_day,status)
                VALUES (?,?,?,?,?,0,'PROMOTION_GIFT',?,'PAID')
                """, order, userId, sku, product.name(), quantity, today());
        deliver(userId, order, product, quantity);
        return order;
    }

    String grantRankReward(long userId, String sku, int quantity) {
        var products = db.query(PRODUCT + " AND product_no=?", this::product, sku);
        String order = "RO-" + UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT);
        var product = products.isEmpty() ? null : products.get(0);
        db.update("""
                INSERT INTO nx_robot_order(order_no,user_id,sku_id,product_name,quantity,amount_usdt,source,purchase_day,status)
                VALUES (?,?,?,?,?,0,'RANK_REWARD',?,'PAID')
                """, order, userId, sku, product == null ? sku : product.name(), quantity, today());
        if (product != null) {
            String type = db.queryForObject("SELECT product_type FROM nx_product WHERE product_no=? AND is_deleted=0",
                    String.class, sku);
            if (List.of("DEVICE", "PHONE", "MOBILE", "SHARE").contains(type)) deliver(userId, order, product, quantity);
        }
        return order;
    }

    private List<String> deliver(long userId, String order, Product product, int quantity) {
        return deliver(userId, order, product, quantity, null);
    }

    private List<String> deliver(long userId, String order, Product product, int quantity, String purchaseSku) {
        SlotUsage slots = slotUsage(userId);
        boolean canActivate = !product.phone() || slots.phoneAllowed();
        List<String> devices = new ArrayList<>();
        for (int i = 0; i < quantity; i++) {
            var holder = new org.springframework.jdbc.support.GeneratedKeyHolder();
            String state = canActivate && slots.used() + i < ACTIVE_SLOTS ? "ACTIVE" : "INVENTORY";
            db.update(connection -> {
                var st = connection.prepareStatement("""
                        INSERT INTO nx_robot_device(user_id,order_no,phone_device,slot_state,daily_usdt,daily_uvt,purchase_sku)
                        VALUES (?,?,?,?,?,?,?)
                        """, java.sql.Statement.RETURN_GENERATED_KEYS);
                st.setLong(1, userId);
                st.setString(2, order);
                st.setBoolean(3, product.phone());
                st.setString(4, state);
                st.setBigDecimal(5, product.usdt());
                st.setBigDecimal(6, product.uvt());
                st.setString(7, purchaseSku);
                return st;
            }, holder);
            devices.add(holder.getKey().toString());
        }
        return devices;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> dailyEarning(long deviceId, DailyEarning request, String key) {
        var owners = db.query("SELECT user_id FROM nx_robot_device WHERE id=?", (rs, i) -> rs.getLong(1), deviceId);
        if (owners.isEmpty()) throw new BizException(404, "ROBOT_NOT_FOUND");
        long owner = owners.get(0);
        accounts.lockAccount(owner);
        String note = RobotAccountService.optional(request.operationNote(), 200);
        BigDecimal usdt = RobotAccountService.amount(request.dailyUsdt());
        BigDecimal uvt = RobotAccountService.amount(request.dailyUvt());
        Map<String, Object> before = db.queryForObject(DEVICES + " WHERE d.id=?", this::device, deviceId);
        db.update("UPDATE nx_robot_device SET daily_usdt=?,daily_uvt=? WHERE id=?", usdt, uvt, deviceId);
        Map<String, Object> after = db.queryForObject(DEVICES + " WHERE d.id=?", this::device, deviceId);
        accounts.record(owner, "DEVICE_DAILY_EARNING", before, after, note, key);
        return after;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> backfill(long userId, Backfill request, String key) {
        accounts.lockAccount(userId);
        String note = RobotAccountService.optional(request.operationNote(), 200);
        if (request.days() < 1 || request.days() > 90) throw new BizException(422, "ROBOT_BACKFILL_DAYS_INVALID");
        LocalDate to = today();
        LocalDate from = to.minusDays(request.days());
        var devices = db.query("""
                SELECT d.id,d.daily_usdt,d.daily_uvt,o.purchase_day
                FROM nx_robot_device d JOIN nx_robot_order o ON o.order_no=d.order_no
                WHERE d.user_id=? AND d.slot_state='ACTIVE' AND (d.phone_device=0 OR ?)
                ORDER BY d.id
                """, (rs, row) -> new EarningDevice(rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                rs.getDate(4).toLocalDate()), userId, slotUsage(userId).phoneAllowed());
        BigDecimal usdt = BigDecimal.ZERO;
        BigDecimal uvt = BigDecimal.ZERO;
        BigDecimal referralUsdt = BigDecimal.ZERO;
        BigDecimal referralUvt = BigDecimal.ZERO;
        int credited = 0;
        int skipped = 0;
        for (LocalDate day = from; day.isBefore(to); day = day.plusDays(1)) {
            boolean earned = false;
            if (earningEnabled(userId, day)) {
                for (EarningDevice device : devices) {
                    if (day.isBefore(device.bought())) continue;
                    if (db.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM nx_robot_device_earning WHERE device_id=? AND business_day=?)
                            """, Boolean.class, device.id(), day)) continue;
                    db.update("INSERT INTO nx_robot_device_earning(device_id,business_day,usdt,uvt) VALUES (?,?,?,?)",
                            device.id(), day, device.usdt(), device.uvt());
                    accounts.credit(userId, device.usdt(), device.uvt(), "earnings", "RE:" + device.id() + ":" + day);
                    usdt = usdt.add(device.usdt());
                    uvt = uvt.add(device.uvt());
                    Amounts referral = referral(userId, device, day);
                    referralUsdt = referralUsdt.add(referral.usdt());
                    referralUvt = referralUvt.add(referral.uvt());
                    earned = true;
                }
            }
            if (earned) credited++;
            else skipped++;
        }
        var result = Map.<String, Object>of("creditedDays", credited, "skippedDays", skipped, "usdt", money(usdt),
                "uvt", money(uvt), "referralUsdt", money(referralUsdt), "referralUvt", money(referralUvt));
        accounts.record(userId, "EARNINGS_BACKFILL", null, result, note, key);
        return result;
    }

    private Amounts referral(long userId, EarningDevice device, LocalDate day) {
        Long sponsor = sponsor(userId);
        if (sponsor == null || device.usdt().signum() == 0 && device.uvt().signum() == 0) return Amounts.ZERO;
        LocalDateTime time = VietnamBusinessPeriod.storageBoundary(day);
        DirectReferralPolicy policy = referralPolicy.atForShare(time);
        if (!policy.deviceEarning().enabled() || policy.policyVersion() > 0 && !referralPolicy.sevenLayerActive(time)) {
            return Amounts.ZERO;
        }
        BigDecimal price = referralPolicy.price();
        if (price == null) throw new BizException(503, "DIRECT_REFERRAL_PRICE_UNAVAILABLE");
        BigDecimal basis = device.usdt().add(device.uvt().multiply(price));
        var rule = policy.deviceEarning();
        Amounts first = settleReferral(sponsor, device, day, time, 1, policy.policyVersion(), rule, basis, price);
        Long second = sponsor(sponsor);
        if (second == null || rule.level2RatePct().signum() <= 0) return first;
        Amounts next = settleReferral(second, device, day, time, 2, policy.policyVersion(),
                new DirectReferralPolicy.Rule(true, rule.level2RatePct(), rule.usdtSharePct(), rule.coolingDays()), basis, price);
        return new Amounts(first.usdt().add(next.usdt()), first.uvt().add(next.uvt()));
    }

    private Amounts settleReferral(long beneficiary, EarningDevice device, LocalDate day, LocalDateTime time, int layer,
                                   long version, DirectReferralPolicy.Rule rule, BigDecimal basis, BigDecimal price) {
        var amounts = rule.calculate(basis, price);
        if (!amounts.payable() || !earningEnabled(beneficiary, day)) return Amounts.ZERO;
        LocalDateTime releaseAt = time.plusDays(rule.coolingDays());
        LocalDateTime now = LocalDateTime.now(clock);
        boolean payableNow = !releaseAt.isAfter(now) && earningEnabled(beneficiary, today());
        db.update("""
                INSERT INTO nx_robot_earning_referral
                   (device_id,business_day,layer_no,beneficiary_id,policy_version,price_usdt,usdt,uvt,release_at,released_at)
                   VALUES (?,?,?,?,?,?,?,?,?,?)
                """, device.id(), day, layer, beneficiary, version, price, amounts.usdt(), amounts.nex(),
                Timestamp.valueOf(releaseAt), payableNow ? Timestamp.valueOf(now) : null);
        if (payableNow) accounts.credit(beneficiary, amounts.usdt(), amounts.nex(), "commission",
                "RR:" + device.id() + ":" + day + ":" + layer);
        return new Amounts(amounts.usdt(), amounts.nex());
    }

    private Long sponsor(long userId) {
        return db.queryForObject("SELECT sponsor_id FROM nx_robot_account WHERE id=?", Long.class, userId);
    }

    private boolean earningEnabled(long userId, LocalDate day) {
        LocalDateTime start = VietnamBusinessPeriod.storageBoundary(day);
        LocalDateTime end = VietnamBusinessPeriod.storageBoundary(day.plusDays(1));
        return db.queryForObject("""
                SELECT COALESCE((SELECT enabled FROM nx_robot_status_history
                  WHERE user_id=? AND changed_at<=? ORDER BY changed_at DESC,id DESC LIMIT 1),1)=1
                  AND NOT EXISTS(SELECT 1 FROM nx_robot_status_history
                  WHERE user_id=? AND changed_at>? AND changed_at<? AND enabled=0)
                """, Boolean.class, userId, start, userId, start, end);
    }

    private LocalDate today() {
        return VietnamBusinessPeriod.dateAt(clock.instant());
    }

    long usedSlots(long userId) {
        return slotUsage(userId).used();
    }

    SlotUsage slotUsage(long userId) {
        var now = LocalDateTime.now(clock);
        return db.queryForObject("""
                SELECT (SELECT COUNT(*) FROM nx_robot_device d WHERE d.user_id=? AND d.slot_state='ACTIVE'
                        AND (d.phone_device=0 OR phone.allowed)),
                       EXISTS(SELECT 1 FROM nx_robot_trial WHERE user_id=? AND status='ACTIVE'
                              AND TIMESTAMPADD(DAY,grace_days,expires_at)>?),
                       phone.allowed
                FROM (SELECT NOT EXISTS(
                    SELECT 1 FROM nx_robot_session WHERE user_id=? AND surface<>'APP' AND revoked=0 AND expires_at>?
                ) allowed) phone
                """, (rs, i) -> new SlotUsage(rs.getLong(1), rs.getInt(2), rs.getBoolean(3)),
                userId, userId, now, userId, now);
    }

    record SlotUsage(long active, int trials, boolean phoneAllowed) {
        // A robot order reserves nothing before payment. Balance payment delivers in the same transaction.
        int reservedOrders() { return 0; }
        long used() { return active + trials; }
    }

    private void requireAccount(long userId) {
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, userId)) {
            throw new BizException(404, "ROBOT_NOT_FOUND");
        }
    }

    private Product product(ResultSet rs, int i) throws SQLException {
        return new Product(rs.getString(1), rs.getString(2), "PHONE".equalsIgnoreCase(rs.getString(3)),
                rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6));
    }

    private Map<String, Object> device(ResultSet rs, int i) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("deviceId", rs.getLong("id"));
        row.put("instanceNo", "RD-" + rs.getLong("id"));
        row.put("skuId", rs.getString("sku_id"));
        row.put("productName", rs.getString("product_name"));
        row.put("phoneDevice", rs.getBoolean("phone_device"));
        row.put("purchasedAt", rs.getDate("purchase_day").toString());
        row.put("status", rs.getString("slot_state"));
        row.put("slotState", rs.getString("slot_state"));
        row.put("dailyUsdt", money(rs.getBigDecimal("daily_usdt")));
        row.put("dailyUvt", money(rs.getBigDecimal("daily_uvt")));
        row.put("totalUsdt", money(rs.getBigDecimal("total_usdt")));
        row.put("totalUvt", money(rs.getBigDecimal("total_uvt")));
        return row;
    }

    private static String money(BigDecimal amount) {
        return RobotAccountService.decimal(amount);
    }

    private record EarningDevice(long id, BigDecimal usdt, BigDecimal uvt, LocalDate bought) {}
    private record Amounts(BigDecimal usdt, BigDecimal uvt) {
        static final Amounts ZERO = new Amounts(BigDecimal.ZERO, BigDecimal.ZERO);
    }
}
