package ffdd.opsconsole.shared.customer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.customer.mapper.CustomerPhoneMapper;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

@RestControllerAdvice
public class CustomerPhoneWeb implements WebMvcConfigurer, HandlerInterceptor, ResponseBodyAdvice<ApiResult<?>> {
    private final ObjectMapper treeJson;
    private final CustomerPhoneMapper mapper;

    public CustomerPhoneWeb(ObjectMapper json, CustomerPhoneMapper mapper) {
        this.treeJson = json.copy().configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false);
        this.mapper = mapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method) {
            var view = method.getMethodAnnotation(CustomerPhoneView.class);
            if (view != null && view.search() != CustomerPhoneView.Search.NONE) {
                boolean keyword = view.search() == CustomerPhoneView.Search.KEYWORD;
                CustomerPhoneFilter.bind(request.getParameter(keyword ? "keyword" : "customer"), keyword);
            }
        }
        return true;
    }

    @Override
    public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
        return ApiResult.class.isAssignableFrom(type.getParameterType())
                && type.hasMethodAnnotation(CustomerPhoneView.class);
    }

    @Override
    public ApiResult<?> beforeBodyWrite(ApiResult<?> body, MethodParameter type, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (body == null || body.getCode() != 0 || body.getData() == null) return body;
        var view = type.getMethodAnnotation(CustomerPhoneView.class);
        JsonNode data;
        Map<Object, Object> detail = null;
        String[] projections = view.value();
        // Keep the original projection for any other shape or additional phone targets.
        if (view.profileOnly() && projections.length == 1 && "profile:id".equals(projections[0])
                && body.getData() instanceof Map<?, ?> fields && fields.get("profile") != null) {
            detail = new LinkedHashMap<>(fields);
            data = treeJson.valueToTree(Map.of("profile", fields.get("profile")));
        } else {
            data = treeJson.valueToTree(body.getData());
        }
        List<Target> rows = new ArrayList<>();
        for (String projection : projections) {
            String[] parts = projection.split(":", 2);
            String[] path = parts[0].isEmpty() ? new String[0] : parts[0].split("\\.");
            collect(data, path, 0, parts[1], rows);
        }
        var ids = rows.stream().map(Target::id).filter(Objects::nonNull).distinct().toList();
        var customers = new HashMap<Long, CustomerPhoneMapper.Customer>();
        if (!ids.isEmpty()) {
            for (var customer : mapper.customers(ids)) customers.put(customer.id(), customer);
        }
        boolean full = !view.maskOnly() && CustomerPhoneFilter.canReadFull();
        for (var row : rows) enrich(row, customers.get(row.id()), full, view.identity());
        response.getHeaders().set(HttpHeaders.CACHE_CONTROL, "no-store");
        if (detail != null) detail.put("profile", data.get("profile"));
        return new ApiResult<>(body.getCode(), body.getMessage(), detail == null ? data : detail);
    }

    private static void collect(JsonNode node, String[] path, int index, String idField, List<Target> rows) {
        if (index == path.length) {
            if (node instanceof ObjectNode object) rows.add(new Target(object, customerId(object.get(idField))));
        } else if (path[index].equals("*") && node.isArray()) {
            for (var value : node) collect(value, path, index + 1, idField, rows);
        } else {
            collect(node.path(path[index]), path, index + 1, idField, rows);
        }
    }

    private static Long customerId(JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return Long.valueOf(node.asText().replaceFirst("^[Uu]", ""));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void enrich(Target row, CustomerPhoneMapper.Customer customer, boolean full, boolean identity) {
        if (row.node().path("robot").asBoolean(false)) {
            row.node().putNull("phoneFull");
            return;
        }
        String masked = null;
        String complete = null;
        if (customer != null && !customer.sandbox() && customer.phone() != null
                && customer.phone().matches("[0-9]{8,15}")) {
            String phone = customer.phone();
            masked = phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
            if (full) complete = SupportedUserPhonePolicy.displayNumber(customer.countryCode(), phone);
        }
        row.node().put("phoneMasked", masked);
        row.node().put("phoneFull", complete);
        if (identity) {
            row.node().put("nickname", customer == null ? null : customer.nickname());
            if (row.id() != null) {
                String id = row.id().toString();
                row.node().put("userNo", "U" + "0".repeat(Math.max(0, 8 - id.length())) + id);
            }
        }
    }

    private record Target(ObjectNode node, Long id) {}

    @RestController
    static class Access {
        @GetMapping("/api/admin/customer-phone/access")
        public ApiResult<Map<String, Object>> access(HttpServletResponse response) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            return ApiResult.ok(Map.of("full", CustomerPhoneFilter.canReadFull(), "search", List.of(
                    "C1_PROFILES", "C1_EXPORT", "C1_ACCOUNT_DELETIONS", "C2_ACCOUNTS", "C3_ACCOUNTS",
                    "D1_PAYMENTS", "D1_BANK_ORDERS", "D1_USDT_DEPOSITS", "D1_TOPUP_FLOWS",
                    "D2_WITHDRAWALS", "E4_ORDERS", "E5_DEVICES", "K1_PROTECTED_EARNINGS")));
        }
    }
}
