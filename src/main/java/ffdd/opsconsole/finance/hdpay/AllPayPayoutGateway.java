package ffdd.opsconsole.finance.hdpay;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;

@Component
public class AllPayPayoutGateway {
    public static final String CALLBACK_PATH = "/openapi/v1/payments/allpay/payout/callback";
    public static final String SOURCE = "allpay";
    public static final String TEST_MERCHANT = "300900002";
    public static final String BANK_CODE = "ACB";
    private static final URI CREATE = URI.create("https://payment.allapay.com/pay/transfer");
    private static final URI QUERY = URI.create("https://payment.allapay.com/query/transfer");
    private static final Set<String> CALLBACK_FIELDS = Set.of("tradeResult", "merTransferId", "merNo",
            "tradeNo", "transferAmount", "applyDate", "version", "respCode", "sign", "signType");
    private static final DateTimeFormatter APPLY_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final Clock clock;
    private final boolean selected;
    private final String merchantId;
    private final String key;
    private final String callbackUrl;
    private final Environment environment;

    public AllPayPayoutGateway(ObjectMapper json, Clock clock, Environment environment,
            @Value("${nexion.finance.allpay-payout.enabled:false}") boolean selected,
            @Value("${nexion.finance.allpay-payout.merchant-id:}") String merchantId,
            @Value("${nexion.finance.allpay-payout.key:}") String key,
            @Value("${nexion.finance.allpay-payout.callback-url:}") String callbackUrl) {
        this.json = json;
        this.clock = clock;
        this.selected = selected;
        this.merchantId = merchantId;
        this.key = key;
        this.callbackUrl = callbackUrl;
        this.environment = environment;
    }

    public boolean selected() {
        return selected;
    }

    public boolean configured() {
        if (key.isBlank() || !merchantId.matches("[0-9]{9}")) {
            return false;
        }
        String[] profiles = environment.getActiveProfiles();
        if (FundsSandboxProfileGuard.isStrictDevelopmentProfile(profiles)) {
            return TEST_MERCHANT.equals(merchantId);
        }
        return FundsSandboxProfileGuard.isStrictProductionProfile(profiles) && !TEST_MERCHANT.equals(merchantId);
    }

    public boolean ready() {
        URI callback = AllPayPayInGateway.httpsUri(callbackUrl);
        return selected && configured() && callback != null && CALLBACK_PATH.equals(callback.getPath())
                && callback.getRawQuery() == null && callbackUrl.length() <= 200;
    }

    public Order create(HdPayPayoutGateway.Request payout) {
        if (!ready()) throw failure("ALLPAY_PAYOUT_DISABLED");
        var fields = requestFields(payout.merchantOrderId());
        fields.put("transfer_amount", payout.amount().toBigIntegerExact().toString());
        fields.put("apply_date", APPLY_DATE.format(clock.instant()));
        if (!AllPayPayoutBank.supported(payout.bankCode())) throw failure("ALLPAY_PAYOUT_BANK_CODE_INVALID");
        fields.put("bank_code", payout.bankCode());
        fields.put("receive_name", payout.holder());
        fields.put("receive_account", payout.account());
        fields.put("back_url", callbackUrl);
        var order = parse(post(CREATE, fields), "mchId", "merTransferId", payout.merchantOrderId());
        if (order.amount().compareTo(payout.amount()) != 0)
            throw failure("ALLPAY_PAYOUT_AMOUNT_MISMATCH");
        return order;
    }

    public Order query(String orderNo) {
        if (!configured()) throw failure("ALLPAY_PAYOUT_DISABLED");
        return parse(post(QUERY, requestFields(orderNo)), "mchId", "mchTransferId", orderNo);
    }

    public Notice verifyCallback(MultiValueMap<String, String> form) {
        if (!configured()) throw new BizException(503, "ALLPAY_PAYOUT_CALLBACK_DISABLED");
        if (!CALLBACK_FIELDS.containsAll(form.keySet()) || form.values().stream().anyMatch(values -> values.size() != 1))
            throw new BizException(400, "ALLPAY_PAYOUT_CALLBACK_INVALID");
        var fields = form.toSingleValueMap();
        try {
            var order = parse(fields, "merNo", "merTransferId", fields.get("merTransferId"));
            if ((order.status() != 1 && order.status() != 2) || !"1.0".equals(fields.get("version")))
                throw failure("ALLPAY_PAYOUT_CALLBACK_INVALID");
            return new Notice(order, callbackHash(order.merchantOrderId(), order.providerOrderId(), order.status(), order.amount()));
        } catch (HdPayGatewayException invalid) {
            throw new BizException(400, "ALLPAY_PAYOUT_CALLBACK_INVALID");
        }
    }

    public static String successCallbackHash(String orderNo, long providerOrderId, BigDecimal amount) {
        return callbackHash(orderNo, providerOrderId, 1, amount);
    }

    private static String callbackHash(String orderNo, long providerOrderId, int status, BigDecimal amount) {
        return HdPayPayoutDigest.sha(SOURCE + "|" + orderNo + "|" + providerOrderId + "|" + status + "|"
                + amount.stripTrailingZeros().toPlainString());
    }

    private Map<String, String> requestFields(String orderNo) {
        if (!validOrderNo(orderNo)) throw failure("ALLPAY_PAYOUT_ORDER_INVALID");
        var fields = new LinkedHashMap<String, String>();
        fields.put("mch_id", merchantId);
        fields.put("mch_transferId", orderNo);
        return fields;
    }

    private Map<String, String> post(URI endpoint, Map<String, String> fields) {
        fields.put("sign_type", "MD5");
        fields.put("sign", AllPayPayInGateway.signature(fields, key));
        String body = fields.entrySet().stream()
                .map(entry -> AllPayPayInGateway.encode(entry.getKey()) + "=" + AllPayPayInGateway.encode(entry.getValue()))
                .collect(Collectors.joining("&"));
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw failure("ALLPAY_PAYOUT_HTTP_ERROR");
            try (JsonParser parser = json.getFactory().createParser(response.body())) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                Map<String, String> result = json.readValue(parser, new TypeReference<>() {});
                if (parser.nextToken() != null) throw failure("ALLPAY_PAYOUT_RESPONSE_INVALID");
                return result;
            }
        } catch (IOException ex) {
            throw failure("ALLPAY_PAYOUT_RESPONSE_UNAVAILABLE");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw failure("ALLPAY_PAYOUT_INTERRUPTED");
        }
    }

    private Order parse(Map<String, String> fields, String merchantField, String orderField, String orderNo) {
        if (fields == null || !"SUCCESS".equals(fields.get("respCode")))
            throw failure("ALLPAY_PAYOUT_UNCONFIRMED");
        String status = fields.getOrDefault("tradeResult", "");
        String providerId = fields.getOrDefault("tradeNo", "");
        String date = fields.getOrDefault("applyDate", "");
        BigDecimal amount = AllPayPayInGateway.decimal(fields.get("transferAmount"));
        if (!AllPayPayInGateway.signed(fields, key) || !merchantId.equals(fields.get(merchantField))
                || !validOrderNo(orderNo) || !orderNo.equals(fields.get(orderField)) || amount == null
                || amount.stripTrailingZeros().scale() > 0 || !status.matches("[0-4]")
                || !providerId.matches("[1-9][0-9]{0,17}") || date.isBlank()) {
            throw failure("ALLPAY_PAYOUT_RESPONSE_INVALID");
        }
        return new Order(orderNo, Long.parseLong(providerId), Integer.parseInt(status), amount);
    }

    private static boolean validOrderNo(String value) {
        return value != null && value.matches("WD-[A-Za-z0-9]{1,60}");
    }

    private static HdPayGatewayException failure(String code) {
        return new HdPayGatewayException(code, true);
    }

    public record Order(String merchantOrderId, long providerOrderId, int status, BigDecimal amount) {
        // The bank ledger uses the existing internal status codes for submitted, paid, returned and failed.
        public HdPayPayoutGateway.Order ledgerOrder() {
            int internalStatus = switch (status) {
                case 0 -> 1;
                case 4 -> 2;
                case 1 -> 3;
                case 2 -> 5;
                case 3 -> 4;
                default -> throw failure("ALLPAY_PAYOUT_STATUS_INVALID");
            };
            return new HdPayPayoutGateway.Order(merchantOrderId, providerOrderId, internalStatus, amount, null, null, "2");
        }
    }
    public record Notice(Order order, String hash) {}
}
