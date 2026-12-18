package ffdd.opsconsole.user.application;

import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.mapper.SupportGroupMapper;
import ffdd.opsconsole.device.dto.DeviceOpsQueryRequest;
import ffdd.opsconsole.device.dto.DeviceOrderQueryRequest;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.shared.customer.CustomerPhoneFilter;
import ffdd.opsconsole.user.domain.UserProfileListView;
import ffdd.opsconsole.user.dto.UserQueryRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/** Read-only projections for the four admin lists. The standard statistics and exports use their original sources. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@org.springframework.transaction.annotation.Transactional
public class RobotOpsReadService {
    private static final String ACCOUNTS = """
            FROM nx_robot_account r JOIN nx_robot_wallet w ON w.user_id=r.id
            JOIN nx_admin a ON a.id=r.support_agent_id
            """;
    private static final String ORDER_TIME = "COALESCE(p.placed_at,CONVERT_TZ(CAST(o.purchase_day AS DATETIME),'+07:00',@@session.time_zone))";
    private static final String ORDER_STATE = """
            CASE o.status WHEN 'PAID' THEN CASE WHEN EXISTS (
                SELECT 1 FROM nx_robot_device ad WHERE ad.order_no=o.order_no AND ad.slot_state='ACTIVE'
            ) THEN 'activated' ELSE 'inventory' END
            WHEN 'PENDING' THEN IF(p.expires_at<=NOW(),'expired','placed') ELSE LOWER(o.status) END
            """;
    private static final String ORDERS = """
            FROM nx_robot_order o JOIN nx_robot_account r ON r.id=o.user_id
            JOIN nx_admin a ON a.id=r.support_agent_id
            LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
            """;
    private static final String DEVICES = """
            FROM nx_robot_device d JOIN nx_robot_account r ON r.id=d.user_id
            JOIN nx_robot_order o ON o.order_no=d.order_no
            LEFT JOIN nx_robot_purchase p ON p.order_no=o.order_no
            LEFT JOIN nx_robot_purchase_item i ON i.order_no=o.order_no AND i.sku_id=d.purchase_sku
            """;
    private static final String PROFILE_COLUMNS = """
            SELECT r.id,r.nickname,r.phone,r.enabled,r.rank_code,r.registered_at,r.support_agent_id,
                w.usdt,w.uvt,a.nickname advisor_name,a.username advisor_account,
                IF(a.is_deleted=0,a.`alias`,NULL) advisor_alias,
                (SELECT COUNT(*) FROM nx_robot_device d WHERE d.user_id=r.id) device_count,
                (SELECT COUNT(*) FROM nx_robot_device d WHERE d.user_id=r.id AND d.slot_state='ACTIVE') active_count
            """;
    private static final String ORDER_COLUMNS = "SELECT o.*,r.nickname,r.phone,a.nickname advisor_name,a.username advisor_account,"
            + "IF(a.is_deleted=0,a.`alias`,NULL) advisor_alias,"
            + "p.paid_at,p.refunded_at," + ORDER_TIME + " ordered_at," + ORDER_STATE + " order_state ";

    private final JdbcTemplate db;
    private final SupportOwnershipService ownership;
    private final SupportGroupMapper groups;

    public PageResult<UserProfileListView> profiles(PageResult<UserProfileListView> real, UserQueryRequest request,
                                                    String role) {
        var scope = ownership.currentSupportReader() ? ownership.defaultQueryScope(null, null) : null;
        var query = scope(ACCOUNTS, scope, false);
        if (request != null) {
            query.equal("r.id", request.userId());
            query.equal("r.rank_code", upper(request.vRank()));
            query.equal("r.invite_code", clean(request.referralCode()));
            var statuses = clean(request.status());
            if (statuses != null) {
                var matching = Arrays.asList(statuses.toUpperCase(Locale.ROOT).split("\\s*,\\s*"));
                query.add(" AND ((r.enabled AND ?) OR (NOT r.enabled AND ?))",
                        matching.contains("ACTIVE"), matching.contains("FROZEN") || matching.contains("DISABLED"));
            }
            var tier = upper(request.tier());
            if (tier != null && !"L1".equals(tier) || request.riskMin() != null || clean(request.riskBand()) != null
                    || clean(request.phoneHash()) != null) return real;
            query.compare("w.usdt", ">=", request.walletUsdtMin());
            query.compare("w.usdt", "<=", request.walletUsdtMax());
            query.compare("w.uvt", ">=", request.walletNexMin());
            query.compare("w.uvt", "<=", request.walletNexMax());
            query.compare("0", ">=", request.depositMin());
            query.compare("0", "<=", request.depositMax());
            query.compare("r.registered_at", ">=", profileDate(request.joinedFrom(), 0));
            query.compare("r.registered_at", "<", profileDate(request.joinedTo(), 1));
            query.equal("CONCAT(LEFT(r.phone,3),'****',RIGHT(r.phone,4))", clean(request.phoneMasked()));
            String keyword = clean(request.keyword());
            if (CustomerPhoneFilter.current() != null) customer(query);
            else if (keyword != null) {
                query.add(" AND (CAST(r.id AS CHAR)=? OR r.nickname LIKE ? OR r.invite_code=?)",
                        keyword, "%" + keyword + "%", keyword);
            }
        }
        boolean showAdvisor = showAdvisor(role);
        return append(real, PROFILE_COLUMNS, query, " ORDER BY r.registered_at DESC,r.id DESC",
                (row, index) -> profile(row, role, showAdvisor));
    }

    public Map<String, Object> profile(String userKey, String role) {
        if (userKey == null || !userKey.matches("[Uu]?0*[1-9][0-9]{0,17}")) return null;
        long id = Long.parseLong(userKey.replaceFirst("^[Uu]", ""));
        var query = scope(ACCOUNTS, ownership.currentCustomerOrderScope(), true);
        query.equal("r.id", id);
        boolean showAdvisor = showAdvisor(role);
        return db.query(PROFILE_COLUMNS + query.sql, (row, index) -> {
            var view = profile(row, role, showAdvisor);
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("id", id);
            profile.put("robot", true);
            profile.put("userNo", view.userNo());
            profile.put("nickname", view.nickname());
            profile.put("phoneMasked", view.phoneMasked());
            profile.put("status", view.status());
            profile.put("countryCode", view.countryCode());
            profile.put("registeredAt", view.registeredAt());
            profile.put("userLevel", view.userLevel());
            profile.put("vRank", view.vRank());
            if (view.authorizedProperties().containsKey("walletUsdt")) {
                profile.put("walletUsdt", view.authorizedProperties().get("walletUsdt"));
                profile.put("walletNex", view.authorizedProperties().get("walletNex"));
            }
            profile.put("deviceCount", view.deviceCount());
            if (view.supportAdvisor() != null) profile.put("supportAdvisor", view.supportAdvisor());
            return Map.<String, Object>of("robot", true, "profile", profile, "hub", Map.of());
        }, query.args.toArray()).stream().findFirst().orElse(null);
    }

    public Map<String, Long> orderCounts(String keyword, Long userId, String createdFrom,
                                          String createdTo, String supportAdminId) {
        var query = orderQuery(new DeviceOrderQueryRequest(null, keyword, null, null),
                userId, createdFrom, createdTo, supportAdminId);
        var counts = new LinkedHashMap<String, Long>();
        db.query("SELECT " + ORDER_STATE + " AS state_key, COUNT(*) AS quantity " + query.sql
                + " GROUP BY state_key", row -> { counts.put(row.getString(1), row.getLong(2)); }, query.args.toArray());
        return counts;
    }

    public PageResult<Object> orders(PageResult<Object> real, DeviceOrderQueryRequest request, Long userId,
                                     String createdFrom, String createdTo, String supportAdminId) {
        var query = orderQuery(request, userId, createdFrom, createdTo, supportAdminId);
        return append(real, ORDER_COLUMNS, query, " ORDER BY ordered_at DESC,o.order_no DESC", (row, index) -> orderRow(row));
    }

    private Query orderQuery(DeviceOrderQueryRequest request, Long userId,
                             String createdFrom, String createdTo, String supportAdminId) {
        var scope = ownership.currentCustomerOrderScope();
        var query = scope(ORDERS, scope, true);
        query.add(" AND COALESCE(p.hidden,0)=0");
        query.equal("r.id", userId);
        query.equal("r.support_agent_id", ownership.customerOrderAdvisorFilter(scope, supportAdminId));
        var window = BusinessDateWindow.parse(createdFrom, createdTo);
        query.compare(ORDER_TIME, ">=", window.fromInclusive());
        query.compare(ORDER_TIME, "<", window.toExclusive());
        if (request != null) {
            String state = clean(request.state());
            query.equal("(" + ORDER_STATE + ")", state == null ? null : state.toLowerCase(Locale.ROOT));
            String keyword = clean(request.keyword());
            if (keyword != null) query.add(" AND (o.order_no LIKE ? OR o.product_name LIKE ? OR o.sku_id LIKE ? OR CONCAT('U',r.id)=?)",
                    "%" + keyword + "%", "%" + keyword + "%", "%" + keyword + "%", keyword);
        }
        customer(query);
        return query;
    }

    public Map<String, Object> order(String orderNo) {
        var query = scope(ORDERS, ownership.currentCustomerOrderScope(), true);
        query.equal("o.order_no", orderNo);
        query.add(" AND COALESCE(p.hidden,0)=0");
        return db.query(ORDER_COLUMNS + query.sql, (row, index) -> {
            var order = orderRow(row);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("robot", true);
            result.put("order", order);
            result.put("userId", row.getLong("user_id"));
            result.put("quantity", row.getInt("quantity"));
            result.put("orderType", row.getString("source"));
            result.put("subtotalUsdt", row.getBigDecimal("amount_usdt"));
            String status = "expired".equals(order.get("state")) ? "EXPIRED" : row.getString("status");
            result.put("paymentStatus", status);
            result.put("orderStatus", status);
            result.put("refundAllowed", false);
            result.put("refundChannels", List.of());
            result.put("history", List.of());
            result.put("funding", List.of());
            result.put("devices", db.queryForList("""
                    SELECT id+? deviceId,CONCAT('RD-',id) deviceInstanceNo,
                        IF(phone_device,'PHONE','DEVICE') kind,slot_state status
                    FROM nx_robot_device WHERE order_no=? ORDER BY id
                    """, UserIds.FIRST_ROBOT_ID, orderNo));
            return result;
        }, query.args.toArray()).stream().findFirst().orElse(null);
    }

    public PageResult<Object> devices(PageResult<Object> real, DeviceOpsQueryRequest request) {
        var query = scope(DEVICES, ownership.currentCustomerOrderScope(), true);
        query.add(" AND d.phone_device=0");
        query.equal("r.id", request.userId());
        query.equal("COALESCE(d.purchase_sku,o.sku_id)", clean(request.productCode()));
        String state = upper(request.simState());
        if (state != null && !"SIM_OFF".equals(state)) return real;
        String source = "CASE WHEN o.source='PROMOTION_GIFT' THEN 'PROMOTION_GIFT' WHEN o.source='TRIAL' THEN 'TRIAL' ELSE 'ORDER' END";
        query.equal(source, upper(request.source()));
        String keyword = clean(request.keyword());
        if (keyword != null) query.add(" AND (CONCAT('RD-',d.id) LIKE ? OR COALESCE(i.product_name,o.product_name) LIKE ? OR CONCAT('U',r.id)=?)",
                "%" + keyword + "%", "%" + keyword + "%", keyword);
        customer(query);
        return append(real, "SELECT d.*,r.nickname,r.phone," + source + " source_channel,"
                + "COALESCE(d.purchase_sku,o.sku_id) sku,COALESCE(i.product_name,o.product_name) device_name,"
                + "(SELECT COUNT(*) FROM nx_robot_device ad WHERE ad.user_id=r.id AND ad.slot_state='ACTIVE') active_count,"
                + ORDER_TIME + " purchased_at ", query, " ORDER BY d.id DESC", (row, index) -> {
            var view = new LinkedHashMap<String, Object>();
            long id = row.getLong("id");
            long userId = row.getLong("user_id");
            String status = row.getString("slot_state");
            // E5 write endpoints address real devices by numeric id.
            view.put("id", UserIds.FIRST_ROBOT_ID + id);
            view.put("robot", true);
            view.put("userId", userId);
            view.put("userNo", userNo(userId));
            view.put("nickname", row.getString("nickname"));
            view.put("phoneMasked", mask(row.getString("phone")));
            view.put("instanceNo", "RD-" + id);
            view.put("name", row.getString("device_name"));
            view.put("productCode", row.getString("sku"));
            view.put("sourceChannel", row.getString("source_channel"));
            view.put("status", status);
            view.put("dailyUsdt", row.getBigDecimal("daily_usdt"));
            view.put("dailyNex", row.getBigDecimal("daily_uvt"));
            view.put("purchasedAt", row.getObject("purchased_at", LocalDateTime.class));
            view.put("simState", "SIM_OFF");
            view.put("hostingLabel", null);
            view.put("activeDevicesForUser", row.getLong("active_count"));
            view.put("maxDevicesPerUser", RobotDeviceService.ACTIVE_SLOTS);
            return view;
        });
    }

    private static Map<String, Object> orderRow(ResultSet row) throws SQLException {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("robot", true);
        view.put("orderNo", row.getString("order_no"));
        view.put("userNo", userNo(row.getLong("user_id")));
        view.put("nickname", row.getString("nickname"));
        view.put("phoneMasked", mask(row.getString("phone")));
        view.put("skuId", row.getString("sku_id"));
        view.put("skuName", row.getString("product_name"));
        view.put("skuSource", row.getString("source"));
        view.put("state", row.getString("order_state"));
        view.put("amount", row.getBigDecimal("amount_usdt").setScale(6, java.math.RoundingMode.HALF_UP));
        view.put("orderedAt", row.getObject("ordered_at", LocalDateTime.class));
        view.put("updatedAt", row.getObject("refunded_at", LocalDateTime.class));
        String advisor = clean(row.getString("advisor_name"));
        String account = clean(row.getString("advisor_account"));
        view.put("supportAdvisorName", advisor == null ? account : advisor);
        view.put("supportAdvisorAccount", account);
        view.put("supportAdvisorAlias", row.getString("advisor_alias"));
        view.put("pendingApproval", null);
        return view;
    }

    private boolean showAdvisor(String role) {
        return "SUPER_ADMIN".equals(upper(role)) || groups.qualificationCurrent(ownership.actorId(), "SUPERVISOR") != null;
    }

    private static UserProfileListView profile(ResultSet row, String role, boolean showAdvisor) throws SQLException {
        boolean funds = UserProfileListView.canReadFunds(role);
        boolean devices = role != null && List.of("SUPER_ADMIN", "RISK", "AUDITOR", "SUPPORT").contains(upper(role));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("robot", true);
        if (funds) {
            fields.put("walletUsdt", row.getBigDecimal("usdt").toPlainString());
            fields.put("walletNex", row.getBigDecimal("uvt").toPlainString());
        }
        Map<String, Object> advisor = null;
        if (showAdvisor) {
            advisor = new LinkedHashMap<>();
            advisor.put("state", "BOUND");
            advisor.put("agentAdminId", row.getLong("support_agent_id"));
            String name = clean(row.getString("advisor_name"));
            String account = row.getString("advisor_account");
            advisor.put("agentName", name == null ? account : name);
            advisor.put("agentAccount", account);
            advisor.put("agentAlias", row.getString("advisor_alias"));
            advisor.put("source", "ROBOT_ADMIN");
        }
        return new UserProfileListView(userNo(row.getLong("id")), row.getString("nickname"), mask(row.getString("phone")),
                "+84", row.getBoolean("enabled") ? "ACTIVE" : "FROZEN", "L1", row.getString("rank_code"), null,
                null, null,
                null, null, devices ? row.getLong("device_count") : null, devices ? row.getLong("active_count") : null,
                row.getObject("registered_at", LocalDateTime.class), null, null, advisor, null, fields);
    }

    private Query scope(String from, ReadScope scope, boolean includePersonal) {
        var query = new Query(from);
        if (scope == null) return query;
        var personal = new ReadScope(scope.actorId(), ReadMode.PERSONAL, null, null);
        var agents = db.queryForList("SELECT DISTINCT support_agent_id FROM nx_robot_account", Long.class)
                .stream().filter(agent -> groups.readableAgent(scope, agent) == 1
                        || (includePersonal && scope.mode() == ReadMode.MANAGED && scope.actorId().equals(agent)
                            && groups.readableAgent(personal, agent) == 1))
                .toList();
        if (agents.isEmpty()) query.add(" AND 1=0");
        else query.add(" AND r.support_agent_id IN (" + String.join(",", java.util.Collections.nCopies(agents.size(), "?")) + ")",
                agents.toArray());
        return query;
    }

    // Keep the existing real-user order and append the independently sorted robot rows.
    private <T> PageResult<T> append(PageResult<T> real, String select, Query query, String order,
                                     RowMapper<T> mapper) {
        long count = db.queryForObject("SELECT COUNT(*) " + query.sql, Long.class, query.args.toArray());
        long space = real.getPageSize() - real.getRecords().size();
        if (count == 0 || space == 0) {
            return new PageResult<>(real.getTotal() + count, real.getPageNum(), real.getPageSize(), real.getRecords());
        }
        long offset = Math.max(0, (real.getPageNum() - 1) * real.getPageSize() - real.getTotal());
        var records = new ArrayList<>(real.getRecords());
        query.args.add(space);
        query.args.add(offset);
        records.addAll(db.query(select + " " + query.sql + order + " LIMIT ? OFFSET ?", mapper, query.args.toArray()));
        return new PageResult<>(real.getTotal() + count, real.getPageNum(), real.getPageSize(), records);
    }

    private static void customer(Query query) {
        CustomerPhoneFilter filter = CustomerPhoneFilter.current();
        if (filter == null) return;
        String digits = filter.digits();
        String legacy = filter.legacyName() == null ? null : "%" + filter.legacyName() + "%";
        query.add(" AND (r.id=? OR r.nickname LIKE ? OR r.phone=? OR CONCAT('0',r.phone)=? OR CONCAT('84',r.phone)=?"
                        + " OR (CHAR_LENGTH(?) BETWEEN 4 AND 9 AND RIGHT(r.phone,CHAR_LENGTH(?))=?))",
                filter.id(), legacy, digits, digits, digits, digits, digits, digits);
    }

    private static String userNo(long id) {
        return "U" + String.format(Locale.ROOT, "%08d", id);
    }

    private static String mask(String phone) {
        return phone == null ? null : phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    private static String clean(String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static String upper(String text) {
        String normalized = clean(text);
        return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
    }

    private static LocalDateTime profileDate(String date, int days) {
        return clean(date) == null ? null : BusinessCalendar.legacy().storageStart(LocalDate.parse(date.trim()).plusDays(days));
    }

    private static final class Query {
        final StringBuilder sql;
        final List<Object> args = new ArrayList<>();

        Query(String from) {
            sql = new StringBuilder(from).append(" WHERE 1=1");
        }

        void add(String filter, Object... values) {
            sql.append(filter);
            args.addAll(Arrays.asList(values));
        }

        void equal(String column, Object value) {
            compare(column, "=", value);
        }

        void compare(String column, String operator, Object value) {
            if (value != null) add(" AND " + column + " " + operator + " ?", value);
        }
    }
}
