package ffdd.opsconsole.finance.hdpay;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.exception.BizException;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;

@Component
public class AllPayPayInGateway {
    public static final String CALLBACK_PATH = "/openapi/v1/payments/allpay/pay-in/callback";
    public static final String PROVIDER = "ALLPAY";
    private static final URI ENDPOINT = URI.create("https://payment.allapay.com/pay/web");
    private static final String CHECKOUT_HOST = "s.xpay.pw";
    private static final Set<String> CALLBACK_FIELDS = Set.of("mchId", "mchOrderNo", "orderNo", "orderDate",
            "tradeResult", "oriAmount", "amount", "merRetMsg", "signType", "sign");
    private static final DateTimeFormatter ORDER_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final ObjectMapper json;
    private final Clock clock;
    private final boolean selected;
    private final boolean testMerchantOnly;
    private final String merchantId;
    private final String key;
    private final String callbackUrl;
    private final String bankCode;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public AllPayPayInGateway(ObjectMapper json, Clock clock,
            @Value("${nexion.finance.allpay.enabled:false}") boolean selected,
            @Value("${nexion.finance.allpay.test-merchant-only:false}") boolean testMerchantOnly,
            @Value("${nexion.finance.allpay.merchant-id:}") String merchantId,
            @Value("${nexion.finance.allpay.key:}") String key,
            @Value("${nexion.finance.allpay.callback-url:}") String callbackUrl,
            @Value("${nexion.finance.allpay.bank-code:ACB}") String bankCode) {
        this.json = json;
        this.clock = clock;
        this.selected = selected;
        this.testMerchantOnly = testMerchantOnly;
        this.merchantId = merchantId;
        this.key = key;
        this.callbackUrl = callbackUrl;
        this.bankCode = bankCode;
    }

    public boolean selected() {
        return selected;
    }

    public boolean callbackConfigured() {
        return merchantId.matches("[0-9]{9}") && !key.isBlank()
                && (!testMerchantOnly || AllPayPayoutGateway.TEST_MERCHANT.equals(merchantId));
    }

    public boolean ready() {
        URI callback = httpsUri(callbackUrl);
        return selected && callbackConfigured() && callback != null && CALLBACK_PATH.equals(callback.getPath())
                && callback.getRawQuery() == null && callbackUrl.length() <= 200
                && bankCode.matches("ACB|VCB|BIDV");
    }

    public boolean trustsCheckout(String url) {
        URI checkout = httpsUri(url);
        return checkout != null && CHECKOUT_HOST.equalsIgnoreCase(checkout.getHost());
    }

    public Checkout create(String orderNo, BigDecimal amount) {
        return create(orderNo, amount, "UVEL Wallet Top-up");
    }

    public Checkout createPurchase(String orderNo, BigDecimal amount) {
        return create(orderNo, amount, "UVEL Purchase");
    }

    private Checkout create(String orderNo, BigDecimal amount, String description) {
        if (!ready()) throw new HdPayGatewayException("ALLPAY_CONFIGURATION_INCOMPLETE", true);
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("version", "1.0");
        fields.put("mch_id", merchantId);
        fields.put("notify_url", callbackUrl);
        fields.put("mch_order_no", orderNo);
        fields.put("pay_type", "020");
        fields.put("trade_amount", amount.stripTrailingZeros().toPlainString());
        fields.put("order_date", ORDER_DATE.format(clock.instant()));
        fields.put("bank_code", bankCode);
        fields.put("goods_name", description);
        fields.put("sign_type", "MD5");
        fields.put("sign", signature(fields, key));
        String form = fields.entrySet().stream()
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(ENDPOINT).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();

        Map<String, String> result;
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new HdPayGatewayException("ALLPAY_CREATE_HTTP_ERROR", true);
            }
            result = json.readValue(response.body(), new TypeReference<>() {});
        } catch (IOException ex) {
            throw new HdPayGatewayException("ALLPAY_CREATE_RESPONSE_UNAVAILABLE", true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HdPayGatewayException("ALLPAY_CREATE_INTERRUPTED", true);
        }
        if (result == null || !"SUCCESS".equals(result.get("respCode")) || !"1".equals(result.get("tradeResult"))) {
            // Failure replies are unsigned. A bank-side timeout can leave an order outstanding.
            throw new HdPayGatewayException("ALLPAY_CREATE_UNCONFIRMED", true);
        }
        String paymentUrl = result.get("payInfo");
        String providerOrderNo = result.get("orderNo");
        if (!signed(result, key) || !merchantId.equals(result.get("mchId"))
                || !orderNo.equals(result.get("mchOrderNo")) || !orderToken(providerOrderNo)
                || !sameAmount(amount, result.get("oriAmount")) || !sameAmount(amount, result.get("tradeAmount"))
                || !trustsCheckout(paymentUrl)) {
            throw new HdPayGatewayException("ALLPAY_CREATE_RESPONSE_INVALID", true);
        }
        return new Checkout(paymentUrl, providerOrderNo);
    }

    public Payment verifyCallback(MultiValueMap<String, String> form) {
        if (!callbackConfigured()) throw new BizException(503, "ALLPAY_CALLBACK_DISABLED");
        if (!CALLBACK_FIELDS.containsAll(form.keySet()) || form.values().stream().anyMatch(values -> values.size() != 1)) {
            throw new BizException(400, "ALLPAY_CALLBACK_FIELD_INVALID");
        }
        Map<String, String> fields = form.toSingleValueMap();
        if (!merchantId.equals(fields.get("mchId")) || !"1".equals(fields.get("tradeResult"))
                || !orderToken(fields.get("mchOrderNo")) || !orderToken(fields.get("orderNo"))
                || !fields.getOrDefault("orderDate", "").matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
                || !fields.getOrDefault("merRetMsg", "").isEmpty()) {
            throw new BizException(400, "ALLPAY_CALLBACK_INVALID");
        }
        BigDecimal originalAmount = decimal(fields.get("oriAmount"));
        BigDecimal paidAmount = decimal(fields.get("amount"));
        if (originalAmount == null || paidAmount == null) {
            throw new BizException(400, "ALLPAY_CALLBACK_AMOUNT_INVALID");
        }
        if (!signed(fields, key)) throw new BizException(400, "ALLPAY_CALLBACK_INVALID");
        return new Payment(fields.get("mchOrderNo"), fields.get("orderNo"), originalAmount, paidAmount,
                fields.get("sign").toLowerCase(java.util.Locale.ROOT));
    }

    public record Checkout(String url, String orderNo) {}
    public record Payment(String merchantOrderNo, String orderNo, BigDecimal originalAmount,
            BigDecimal paidAmount, String signature) {}

    static boolean signed(Map<String, String> fields, String key) {
        String sign = fields.get("sign");
        return "MD5".equals(fields.get("signType")) && sign != null && sign.matches("[a-fA-F0-9]{32}")
                && MessageDigest.isEqual(HexFormat.of().parseHex(sign), HexFormat.of().parseHex(signature(fields, key)));
    }

    static String signature(Map<String, String> fields, String key) {
        String sorted = new TreeMap<>(fields).entrySet().stream()
                .filter(entry -> !entry.getKey().equals("sign") && !entry.getKey().equals("sign_type")
                        && !entry.getKey().equals("signType") && entry.getValue() != null && !entry.getValue().isEmpty())
                .map(entry -> entry.getKey() + "=" + entry.getValue()).collect(Collectors.joining("&"));
        try {
            byte[] bytes = (sorted + "&key=" + key).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("AllPay MD5 signature unavailable", ex);
        }
    }

    static URI httpsUri(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            URI uri = URI.create(raw);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && uri.getRawFragment() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443) ? uri : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean orderToken(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,64}");
    }

    private static boolean sameAmount(BigDecimal expected, String value) {
        BigDecimal observed = decimal(value);
        return observed != null && expected.compareTo(observed) == 0;
    }

    static BigDecimal decimal(String value) {
        if (value == null || !value.matches("[0-9]{1,18}(\\.[0-9]{1,2})?")) return null;
        BigDecimal amount = new BigDecimal(value);
        return amount.signum() > 0 ? amount : null;
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
