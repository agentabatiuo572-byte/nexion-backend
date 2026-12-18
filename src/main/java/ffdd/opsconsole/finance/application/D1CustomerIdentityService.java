package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.application.SupportAttachmentService;
import ffdd.opsconsole.content.domain.SupportCustomerAvatar;
import ffdd.opsconsole.content.mapper.SupportCustomerProfileMapper;
import ffdd.opsconsole.finance.domain.D1CustomerIdentity;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.dto.D2LateConflict;
import ffdd.opsconsole.finance.dto.WithdrawalReviewView;
import ffdd.opsconsole.finance.mapper.D1CustomerIdentityMapper;
import ffdd.opsconsole.finance.mapper.D1CustomerIdentityMapper.Customer;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class D1CustomerIdentityService {
    private final D1CustomerIdentityMapper mapper;
    private final SupportCustomerProfileMapper profiles;
    private final ObjectStorageService storage;
    private final AdminIdentities admins;
    private final ObjectMapper json;

    public Map<String, Object> page(Map<String, Object> page, String... rowsKeys) {
        return pageBy(page, "userId", rowsKeys);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> pageBy(Map<String, Object> page, String userIdKey, String... rowsKeys) {
        var sections = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (String key : rowsKeys) {
            List<Map<String, Object>> rows = (List<Map<String, Object>>) page.get(key);
            if (rows != null && !rows.isEmpty()) sections.put(key, rows);
        }
        if (sections.isEmpty()) return page;
        var customers = customers(sections.values().stream().flatMap(List::stream)
                .map(row -> userId(row, userIdKey)).toList());
        var result = new LinkedHashMap<>(page);
        sections.forEach((key, rows) -> result.put(key, withIdentities(rows, userIdKey, customers)));
        return result;
    }

    public List<Map<String, Object>> rows(List<Map<String, Object>> rows) {
        var customers = customers(rows.stream().map(row -> userId(row, "userId")).toList());
        return withIdentities(rows, "userId", customers);
    }

    public Map<String, Object> detail(Map<String, Object> row) {
        return detail(row, "userId");
    }

    public Map<String, Object> purchaseDetail(Map<String, Object> row) {
        var result = detail(row);
        if (row.get("refundReceipt") instanceof Map<?, ?> receipt) {
            var proof = new LinkedHashMap<Object, Object>(receipt);
            String id = Objects.toString(receipt.get("adminId"), "");
            proof.put("adminIdentity", id.matches("[1-9][0-9]{0,15}") ? admins.load().byId(Long.valueOf(id)) : null);
            result.put("refundReceipt", proof);
        }
        return result;
    }

    public Map<String, Object> detail(Map<String, Object> row, String userIdKey) {
        Long id = userId(row, userIdKey);
        return withIdentity(row, identity(id, id == null ? Map.of() : customers(List.of(id))));
    }

    public PageResult<DepositFlowView> flows(PageResult<DepositFlowView> page) {
        var rows = page.getRecords();
        if (rows.isEmpty()) return page;
        var customers = customers(rows.stream().map(DepositFlowView::userId).toList());
        var enriched = rows.stream().map(row -> row.withD1Identity(identity(row.userId(), customers))).toList();
        return new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), enriched);
    }

    public PageResult<WithdrawalReviewView> withdrawals(PageResult<WithdrawalReviewView> page) {
        var rows = page.getRecords();
        if (rows.isEmpty()) return page;
        var customers = customers(rows.stream().map(row -> row.order().userId()).toList());
        var directory = rows.stream().anyMatch(D1CustomerIdentityService::hasReview) ? admins.load() : null;
        var enriched = rows.stream().map(row -> withAdvisor(row, customers.get(row.order().userId()), directory)).toList();
        return new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), enriched);
    }

    public WithdrawalReviewView withdrawal(WithdrawalReviewView row) {
        return withAdvisor(row, customers(List.of(row.order().userId())).get(row.order().userId()),
                hasReview(row) ? admins.load() : null);
    }

    public ApiResult<D2LateConflict> reviewedConflict(ApiResult<D2LateConflict> result) {
        if (result.getCode() != 0 || result.getData() == null) return result;
        // Raw ApiResult receipts deserialize their data as maps. Enrich only the response, after replay.
        Object data = result.getData();
        var conflict = data instanceof D2LateConflict typed ? typed : json.convertValue(data, D2LateConflict.class);
        return new ApiResult<>(result.getCode(), result.getMessage(), conflict.withOperator(admins.load()));
    }

    private static boolean hasReview(WithdrawalReviewView row) {
        return row.lateConflict() != null && row.lateConflict().review() != null;
    }

    private static WithdrawalReviewView withAdvisor(WithdrawalReviewView row, Customer customer,
                                                    AdminIdentities.Directory directory) {
        if (hasReview(row)) row = row.withLateConflict(row.lateConflict().withOperator(directory));
        return row.withAdvisor(customer == null ? null : customer.supportAdvisorName(),
                customer == null ? null : customer.supportAdvisorAccount(),
                customer == null ? null : customer.supportAdvisorAlias());
    }

    public SupportAttachmentService.Content avatar(Long userId) {
        return SupportAttachmentService.readCustomerAvatar(storage, userId, profiles.avatar(userId));
    }

    public Map<Long, Customer> customers(List<Long> ids) {
        var uniqueIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        var result = new HashMap<Long, Customer>();
        if (!uniqueIds.isEmpty()) {
            for (var customer : mapper.customers(uniqueIds)) result.put(customer.userId(), customer);
        }
        return result;
    }

    private static List<Map<String, Object>> withIdentities(List<Map<String, Object>> rows,
            String userIdKey, Map<Long, Customer> customers) {
        return rows.stream().map(row -> withIdentity(row, identity(userId(row, userIdKey), customers))).toList();
    }

    private static Map<String, Object> withIdentity(Map<String, Object> row, D1CustomerIdentity identity) {
        var result = new LinkedHashMap<>(row);
        result.put("userNo", identity.userNo());
        result.put("nickname", identity.nickname());
        result.put("avatarRef", identity.avatarRef());
        result.put("supportAdvisorName", identity.supportAdvisorName());
        result.put("supportAdvisorAccount", identity.supportAdvisorAccount());
        result.put("supportAdvisorAlias", identity.supportAdvisorAlias());
        return result;
    }

    private static D1CustomerIdentity identity(Long userId, Map<Long, Customer> customers) {
        if (userId == null) return new D1CustomerIdentity(null, null, null, null, null, null);
        String id = userId.toString();
        String userNo = "U" + "0".repeat(Math.max(0, 8 - id.length())) + id;
        var customer = customers.get(userId);
        if (customer == null) return new D1CustomerIdentity(userNo, null, null, null, null, null);
        String avatarRef = SupportCustomerAvatar.owned(userId, customer.avatarObjectKey())
                ? "/api/admin/finance/users/" + userId + "/avatar" : null;
        String nickname = StringUtils.hasText(customer.nickname()) ? customer.nickname() : null;
        return new D1CustomerIdentity(userNo, nickname, avatarRef, customer.supportAdvisorName(),
                customer.supportAdvisorAccount(), customer.supportAdvisorAlias());
    }

    private static Long userId(Map<String, Object> row, String userIdKey) {
        Object value = row.get(userIdKey);
        return value == null || value.toString().isEmpty() ? null : Long.valueOf(value.toString());
    }
}
