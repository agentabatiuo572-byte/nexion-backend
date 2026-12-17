package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.commerce.facade.SupportPayableOrderReadFacade;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper;
import ffdd.opsconsole.content.mapper.SupportPayableCustomerMapper;
import ffdd.opsconsole.content.mapper.SupportPayableCustomerMapper.Customer;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.exception.BizException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class SupportPayableOrderService {
    private final SupportOwnershipService ownership;
    private final SupportAnalyticsMapper permissions;
    private final SupportPayableCustomerMapper customers;
    private final SupportPayableOrderReadFacade orders;
    private final ObjectMapper json;

    public record Ordered(List<Long> customerIds, String queryVersion, String evaluatedAt) {}
    public record Row(long customerId, String customerNo, String nickname, Long agentAdminId, String agentName,
                      String orderNo, String productName, String amountUsdt, String createdAt, String deadlineAt,
                      long otherCount) {}
    private record Snapshot(List<Row> rows, String queryVersion, String evaluatedAt) {}

    public Map<String,Object> customers(ReadMode mode, Long groupId, Long agentId, String keyword, long pageNum,
                                        int pageSize, String expectedQueryVersion) {
        SupportWorkbenchService.validatePage(pageNum, pageSize);
        var scope = scope(mode, groupId, agentId);
        var snapshot = read(scope, keyword, null, pageNum, expectedQueryVersion, false);
        var page = snapshot.rows().stream().skip((pageNum - 1) * pageSize).limit(pageSize).toList();
        return Map.of("mode", scope.mode(), "evaluatedAt", snapshot.evaluatedAt(), "queryVersion", snapshot.queryVersion(),
                "pageNum", pageNum, "pageSize", pageSize, "total", snapshot.rows().size(), "records", page);
    }

    public Map<String,Object> marker(ReadMode mode, Long groupId, Long agentId, long customerId) {
        SupportWorkbenchService.requireSafeId(customerId);
        var scope = scope(mode, groupId, agentId);
        var snapshot = read(scope, null, customerId, 1, null, false);
        return Map.of("mode", scope.mode(), "customerId", customerId, "hasPayableOrder", !snapshot.rows().isEmpty(),
                "evaluatedAt", snapshot.evaluatedAt());
    }

    /** Both customer tables intersect this full order with their own business filters before paging. */
    public Ordered ordered(ReadScope scope, String keyword, long pageNum, String expectedQueryVersion) {
        if (!scope.actorId().equals(ownership.actorId())) throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
        var snapshot = read(scope, keyword, null, pageNum, expectedQueryVersion, true);
        return new Ordered(snapshot.rows().stream().map(Row::customerId).toList(),
                snapshot.queryVersion(), snapshot.evaluatedAt());
    }

    private Snapshot read(ReadScope scope, String keyword, Long customerId, long pageNum, String expected,
                          boolean tableAppliesKeyword) {
        if (keyword != null && keyword.length() > 200) throw new BizException(422, "SUPPORT_KEYWORD_TOO_LONG");
        String term = keyword == null || keyword.isBlank() ? null : keyword.trim();
        var grants = grants(scope);
        var groups = groups(scope);
        LocalDateTime evaluatedAt = customers.evaluatedAt();
        // Personal and management tables each apply their existing search rules. Still bind their term to the version.
        var buyers = customers.customers(scope, tableAppliesKeyword ? null : term, customerId).stream()
                .collect(Collectors.toMap(Customer::customerId, Function.identity()));
        if (customerId != null && buyers.isEmpty()) throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
        var rows = orders.latest(buyers.keySet(), evaluatedAt).stream().map(order -> {
            var buyer = buyers.get(order.customerId());
            return new Row(buyer.customerId(), buyer.customerNo(), buyer.nickname(), buyer.agentAdminId(), buyer.agentName(),
                    order.orderNo(), order.productName(), order.amountUsdt().toPlainString(),
                    utc(order.createdAt()), utc(order.deadlineAt()), order.otherCount());
        }).toList();

        var current = ownership.queryScope(scope.mode(), scope.requestedGroupId(), scope.requestedAgentId());
        if (!current.equals(scope) || !grants.equals(grants(current)) || !groups.equals(groups(current)))
            throw new BizException(409, "SUPPORT_PAYABLE_VERSION_CHANGED");
        // The read clock moves on every request. Only changes to the result or its scope invalidate the next page.
        String version = version(scope, grants, groups, term, rows);
        if ((pageNum > 1 && expected == null) || (expected != null && !expected.equals(version)))
            throw new BizException(409, "SUPPORT_PAYABLE_VERSION_CHANGED");
        return new Snapshot(rows, version, utc(evaluatedAt));
    }

    private ReadScope scope(ReadMode mode, Long groupId, Long agentId) {
        return mode == null ? ownership.defaultQueryScope(groupId, agentId) : ownership.queryScope(mode, groupId, agentId);
    }

    private List<Long> groups(ReadScope scope) {
        return scope.mode() == ReadMode.MANAGED ? permissions.currentGrantedGroupIds(scope) : List.of();
    }

    private List<SupportAnalyticsMapper.PermissionStamp> grants(ReadScope scope) {
        var active = permissions.currentReadGrants(scope.actorId()).stream()
                .filter(p -> "service_m1_read".equals(p.permissionCode()) || "service_m3_read".equals(p.permissionCode()))
                .filter(p -> SupportOwnershipService.hasAuthority(p.permissionCode())).toList();
        if (active.isEmpty()) throw new BizException(403, "SUPPORT_SCOPE_FORBIDDEN");
        return active;
    }

    private String version(Object... evidence) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(evidence)));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SUPPORT_PAYABLE_VERSION_FAILED", ex);
        }
    }

    private static String utc(LocalDateTime time) {
        return time.atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toString();
    }
}
