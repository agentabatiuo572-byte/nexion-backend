package ffdd.opsconsole.finance.cregis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.util.StringUtils;

public final class HttpCregisGateway implements CregisGateway {
    private static final String SUCCESS_CODE = "00000";
    private static final String NONCE_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private static final byte[] OVERSIZED_RESPONSE = new byte[MAX_RESPONSE_BYTES + 1];
    private static final ScheduledExecutorService RESPONSE_DEADLINES = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "cregis-response-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private static final Pattern EVM_ADDRESS = Pattern.compile("(?i)^0x[0-9a-f]{40}$");
    private static final Pattern BSC_TXID = Pattern.compile("(?i)^(?:0x)?[0-9a-f]{64}$");

    private final CregisProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Clock clock;
    private final Supplier<String> nonceSupplier;
    private final boolean allowInsecureLoopbackForTests;
    private final CregisSigner signer = new CregisSigner();

    public HttpCregisGateway(CregisProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(Math.max(1, properties.getConnectTimeoutMs())))
                        .build(),
                Clock.systemUTC(),
                HttpCregisGateway::secureNonce,
                false);
    }

    HttpCregisGateway(
            CregisProperties properties,
            ObjectMapper objectMapper,
            HttpClient httpClient,
            Clock clock,
            Supplier<String> nonceSupplier,
            boolean allowInsecureLoopbackForTests) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.clock = clock;
        this.nonceSupplier = nonceSupplier;
        this.allowInsecureLoopbackForTests = allowInsecureLoopbackForTests;
    }

    @Override
    public List<Coin> projectCoins() {
        JsonNode data = postRead("/api/v1/coins", Map.of());
        JsonNode payout = data.get("payout_coins");
        JsonNode address = data.get("address_coins");
        if (payout == null || !payout.isArray() || address == null || !address.isArray()) throw invalidResponse();
        Map<String, MutableCoin> merged = new LinkedHashMap<>();
        mergeCoins(merged, payout, true);
        mergeCoins(merged, address, false);
        List<Coin> result = new ArrayList<>();
        for (MutableCoin coin : merged.values()) {
            result.add(new Coin(coin.currency(), coin.coinName(), coin.chainId(), coin.tokenId(),
                    coin.payoutEnabled, coin.addressEnabled));
        }
        return List.copyOf(result);
    }

    @Override
    public Address createAddress(String chainId, String alias, String callbackUrl, String requestId) {
        requireNetwork(chainId);
        CregisNetwork network=CregisNetwork.fromChainId(chainId);
        requireText(requestId, 128);
        requireOptionalText(alias, 40);
        requireProviderCallback(callbackUrl, "/deposit");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("chain_id", chainId);
        if (StringUtils.hasText(alias)) fields.put("alias", alias.trim());
        fields.put("callback_url", callbackUrl.trim());
        JsonNode data = postWrite("/api/v1/address/create", fields);
        JsonNode addressNode = data.get("address");
        if (addressNode == null || !addressNode.isTextual() || addressNode.textValue().isBlank()
                || !network.validAddress(addressNode.textValue())) {
            throw submissionUnknown();
        }
        String address = addressNode.textValue();
        return new Address(chainId, network.normalizeAddress(address), requestId.trim());
    }

    @Override
    public boolean addressBelongs(String chainId, String address) {
        return addressCheck("/api/v1/address/inner", chainId, address);
    }

    @Override
    public boolean addressLegal(String chainId, String address) {
        return addressCheck("/api/v1/address/legal", chainId, address);
    }

    @Override
    public boolean zeroAddressBalance(String currency, String address) {
        CregisNetwork network = payoutNetwork(currency);
        if (!network.validAddress(address)) throw requestInvalid();
        JsonNode data = postRead("/api/v1/sub_address_balance", Map.of(
                "currency", network.currency(),
                "address", address, "page_num", 1, "page_size", 10));
        JsonNode rows = data.get("rows"), total = data.get("total");
        if (rows == null || !rows.isArray() || total == null || !total.canConvertToLong()
                || total.longValue() != rows.size() || rows.size() > 1)
            throw invalidResponse();
        // Cregis omits a newly created address until it has a balance row.
        // Callers must verify project ownership before treating this as zero.
        if (rows.isEmpty()) return true;
        JsonNode row = rows.get(0), pid = row.get("pid");
        if (pid == null || !pid.canConvertToLong() || pid.longValue() != properties.getProjectId()
                || !network.addressEquals(address,requiredText(row, "address"))
                || !network.currencyMatches(requiredText(row, "currency"))) throw invalidResponse();
        for (String field : List.of("total", "available", "processing")) {
            JsonNode value = row.get(field);
            if (value == null || !value.isTextual() || !value.textValue().matches("[0-9]+(\\.[0-9]+)?"))
                throw invalidResponse();
            if (new BigDecimal(value.textValue()).signum() != 0) return false;
        }
        return true;
    }

    @Override
    public List<DepositTrade> depositsByTxid(String txid) {
        return depositsByTxid(CregisNetwork.BEP20, txid);
    }

    @Override
    public List<DepositTrade> depositsByTxid(CregisNetwork network, String txid) {
        if (network == null) throw requestInvalid();
        if (!network.validTxid(txid)) throw requestInvalid();
        JsonNode data = postRead("/api/v1/trade/page", Map.of(
                "tx_id", txid, "trade_type", 1, "business_type", 3,
                "chain_id", network.chainId(),
                "token_id", network.tokenId(),
                "page_num", 1, "page_size", 100));
        JsonNode rows = data.get("rows");
        JsonNode total = data.get("total");
        if (rows == null || !rows.isArray() || total == null || !total.canConvertToLong()
                || total.longValue() > 100 || total.longValue() < 0) throw invalidResponse();
        List<DepositTrade> trades = new ArrayList<>();
        for (JsonNode row : rows) {
            JsonNode pid = row.get("pid");
            JsonNode cid = row.get("cid");
            JsonNode status = row.get("status");
            String chainId = requiredText(row, "chain_id");
            String tokenId = requiredText(row, "token_id");
            String address = requiredText(row, "to_address");
            String hash = requiredText(row, "txid");
            BigDecimal amount = depositAmount(row.get("amount"));
            if (pid == null || !pid.canConvertToLong() || pid.longValue() != properties.getProjectId()
                    || cid == null || !cid.canConvertToLong() || cid.longValue() <= 0
                    || status == null || !status.canConvertToInt()
                    || !network.chainId().equals(chainId)
                    || !network.tokenMatches(tokenId)
                    || !network.validAddress(address)
                    || !network.validTxid(hash) || !network.normalizeTxid(hash).equals(network.normalizeTxid(txid))) throw invalidResponse();
            trades.add(new DepositTrade(cid.longValue(), chainId, tokenId,
                    network.normalizeAddress(address), amount, network.normalizeTxid(hash), status.intValue()));
        }
        if (trades.size() != total.longValue()) throw invalidResponse();
        return List.copyOf(trades);
    }

    @Override
    public DepositPage depositPage(long startSecond, long endSecond, int page, int size) {
        return depositPage(CregisNetwork.BEP20, startSecond, endSecond, page, size);
    }

    @Override
    public DepositPage depositPage(CregisNetwork network, long startSecond, long endSecond, int page, int size) {
        if (network == null) throw requestInvalid();
        if (startSecond <= 0 || endSecond < startSecond || endSecond >= clock.instant().getEpochSecond()
                || page < 1 || size < 1 || size > 100) throw requestInvalid();
        JsonNode data = postRead("/api/v1/trade/page", Map.of(
                "blocktime_start", startSecond, "blocktime_end", endSecond,
                "trade_type", 1, "business_type", 3,
                "chain_id", network.chainId(),
                "token_id", network.tokenId(),
                "page_num", page, "page_size", size));
        JsonNode total = data.get("total"), rows = data.get("rows");
        if (total == null || !total.isIntegralNumber() || !total.canConvertToLong()
                || total.longValue() < 0 || total.longValue() > 10_000
                || rows == null || !rows.isArray() || rows.size() > size
                || (total.longValue() == 0 && rows.size() != 0)
                || (total.longValue() > 0 && page == 1 && rows.size() == 0)) throw invalidResponse();
        List<DepositRow> parsed = new ArrayList<>();
        for (JsonNode row : rows) {
            JsonNode pid = row.get("pid"), cid = row.get("cid"), status = row.get("status");
            JsonNode height = row.get("block_height"), time = row.get("block_time");
            String chainId = requiredText(row, "chain_id");
            String tokenId = requiredText(row, "token_id");
            String address = requiredText(row, "to_address");
            String txid = requiredText(row, "txid");
            BigDecimal amount = depositAmount(row.get("amount"));
            if (pid == null || !pid.isIntegralNumber() || pid.longValue() != properties.getProjectId()
                    || cid == null || !cid.isIntegralNumber() || !cid.canConvertToLong() || cid.longValue() <= 0
                    || status == null || !status.isIntegralNumber() || !status.canConvertToInt()
                    || status.intValue() < 0 || status.intValue() > 2
                    || !network.chainId().equals(chainId)
                    || !network.tokenMatches(tokenId)
                    || !network.validAddress(address) || !network.validTxid(txid)
                    || height == null || !height.asText().matches("[0-9]{1,16}")
                    || time == null || !time.isIntegralNumber() || time.longValue() < startSecond
                    || time.longValue() > endSecond)
                throw invalidResponse();
            parsed.add(new DepositRow(cid.longValue(), chainId, network.tokenId(),
                    network.normalizeAddress(address), amount, network.normalizeTxid(txid),
                    status.intValue(), Long.parseLong(height.asText()), time.longValue()));
        }
        return new DepositPage(total.longValue(), List.copyOf(parsed));
    }

    @Override
    public PayoutSubmission createPayout(PayoutRequest request) {
        PayoutRequest normalized = normalizePayout(request);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("currency", normalized.currency());
        fields.put("address", normalized.address());
        fields.put("amount", normalized.amount().toPlainString());
        fields.put("third_party_id", normalized.thirdPartyId());
        fields.put("callback_url", normalized.callbackUrl());
        if (StringUtils.hasText(normalized.remark())) fields.put("remark", normalized.remark());
        JsonNode data = postWrite("/api/v1/payout", fields);
        JsonNode cidNode = data.get("cid");
        if (cidNode == null || !cidNode.isIntegralNumber() || !cidNode.canConvertToLong()
                || cidNode.longValue() <= 0) {
            throw submissionUnknown();
        }
        return new PayoutSubmission(cidNode.longValue(), normalized.thirdPartyId());
    }

    @Override
    public PayoutOrder queryPayout(PayoutQuery expected) {
        BigDecimal expectedAmount = expected == null ? null : CregisAmount.normalizePositive(expected.amount());
        CregisNetwork network = expected == null ? null : payoutNetwork(expected.currency());
        if (expected == null || expected.cid() <= 0
                || !StringUtils.hasText(expected.thirdPartyId()) || expected.thirdPartyId().trim().length() > 128
                || !StringUtils.hasText(expected.address())
                || !network.validAddress(expected.address().trim())
                || expectedAmount == null) {
            throw requestInvalid();
        }
        long cid = expected.cid();
        JsonNode data = postRead("/api/v1/payout/query", Map.of("cid", cid));
        JsonNode pidNode = data.get("pid");
        // The documented response may omit CID; when supplied it must agree with the requested identity.
        JsonNode cidNode = data.get("cid");
        if (cidNode != null && (!cidNode.isIntegralNumber() || !cidNode.canConvertToLong() || cidNode.longValue() != cid))
            throw invalidResponse();
        String chainId = requiredText(data, "chain_id");
        String tokenId = requiredText(data, "token_id");
        String providerCurrency = requiredText(data, "currency");
        String address = requiredText(data, "address");
        String thirdPartyId = requiredText(data, "third_party_id");
        BigDecimal amount = positiveAmount(data.get("amount"));
        JsonNode statusNode = data.get("status");
        if (!network.chainId().equals(chainId)
                || !network.tokenMatches(tokenId)
                || !network.currencyMatches(providerCurrency)
                || !network.validAddress(address)
                || pidNode == null || !pidNode.isIntegralNumber() || !pidNode.canConvertToLong()
                || pidNode.longValue() != properties.getProjectId()
                || statusNode == null || !statusNode.isIntegralNumber() || !statusNode.canConvertToInt()) {
            throw invalidResponse();
        }
        if (!thirdPartyId.equals(expected.thirdPartyId().trim())
                || !network.addressEquals(address,expected.address().trim())
                || amount.compareTo(expectedAmount) != 0) {
            throw new CregisGatewayException(
                    CregisGatewayException.Kind.INVALID_RESPONSE, "CREGIS_PAYOUT_SNAPSHOT_MISMATCH");
        }
        String txid = nullableText(data.get("txid"));
        PayoutStatus status = PayoutStatus.fromProviderCode(statusNode.intValue());
        if ((txid != null && !network.validTxid(txid))
                || (status == PayoutStatus.SUCCEEDED && txid == null)) {
            throw invalidResponse();
        }
        return new PayoutOrder(cid, network.currency(), chainId, tokenId,
                network.normalizeAddress(address), amount, thirdPartyId,
                status, txid==null?null:network.normalizeTxid(txid));
    }

    private boolean addressCheck(String path, String chainId, String address) {
        requireNetwork(chainId);
        CregisNetwork network=CregisNetwork.fromChainId(chainId);
        if (!StringUtils.hasText(address) || !network.validAddress(address.trim())) throw requestInvalid();
        JsonNode data = postRead(path, Map.of("chain_id", chainId, "address", network.normalizeAddress(address.trim())));
        JsonNode result = data.get("result");
        if (result == null || !result.isBoolean()) throw invalidResponse();
        return result.booleanValue();
    }

    @Override public long createCollection(CollectionRequest request) {
        requireAutoForward(request==null?null:request.network());
        requireCollection(request);
        JsonNode data=postWrite("/api/v1/collection",Map.of("currency",request.network().currency(),
                "from_address",request.fromAddress(),"to_address",request.toAddress(),"amount",request.amount().toPlainString()));
        JsonNode cid=data.get("cid");
        if(cid==null||!cid.isIntegralNumber()||!cid.canConvertToLong()||cid.longValue()<=0)throw submissionUnknown();
        return cid.longValue();
    }

    @Override public java.util.Optional<CollectionOrder> queryCollection(long cid,CollectionRequest expected) {
        if(cid<=0)throw requestInvalid();
        requireCollection(expected);
        var network=expected.network();
        JsonNode data=postRead("/api/v1/trade/page",Map.of("cid",cid,"business_type",5,"trade_type",2,
                "chain_id",network.chainId(),"token_id",network.tokenId(),"page_num",1,"page_size",10));
        JsonNode rows=data.get("rows"),total=data.get("total");
        if(rows==null||!rows.isArray()||total==null||!total.isIntegralNumber()||!total.canConvertToLong()
                ||total.longValue()!=rows.size()||rows.size()>1)throw invalidResponse();
        if(rows.isEmpty())return java.util.Optional.empty();
        JsonNode row=rows.get(0);
        if(!row.path("pid").isIntegralNumber()||!row.path("pid").canConvertToLong()||row.path("pid").longValue()!=properties.getProjectId()
                ||!row.path("cid").isIntegralNumber()||!row.path("cid").canConvertToLong()||row.path("cid").longValue()!=cid
                ||!"5".equals(row.path("business_type").asText())||!"2".equals(row.path("trade_type").asText())
                ||!network.chainId().equals(requiredText(row,"chain_id"))
                ||!network.tokenMatches(requiredText(row,"token_id"))
                ||!network.currencyMatches(requiredText(row,"currency"))
                ||!network.addressEquals(expected.fromAddress(),requiredText(row,"from_address"))
                ||!network.addressEquals(expected.toAddress(),requiredText(row,"to_address"))
                ||expected.amount().compareTo(positiveAmount(row.get("amount")))!=0
                ||!row.path("status").isIntegralNumber()||!row.path("status").canConvertToInt())throw invalidResponse();
        int status=row.path("status").intValue();String txid=row.path("txid").asText("");
        if(status<0||status>2||(!txid.isBlank()&&!network.validTxid(txid))||status==1&&txid.isBlank())throw invalidResponse();
        return java.util.Optional.of(new CollectionOrder(cid,status,txid.isBlank()?null:network.normalizeTxid(txid)));
    }

    @Override public PayoutSubmission createAutoForwardPayout(PayoutRequest request) {
        if(request==null)throw requestInvalid();
        var network=payoutNetwork(request.currency());
        requireAutoForward(network);
        if(!network.addressEquals(properties.autoForwardCounterparty(network),request.address())
                ||request.thirdPartyId()==null||!request.thirdPartyId().matches(network==CregisNetwork.BEP20
                    ?"CA-P-[1-9][0-9]{0,18}-[1-9][0-9]{0,18}":"CA-P-"+network.network()+"-[1-9][0-9]{0,18}-[1-9][0-9]{0,18}"))throw requestInvalid();
        PayoutRequest normalized=normalizePayout(request);
        JsonNode data=postWrite("/api/v2/payout",Map.of("currency",normalized.currency(),
                "from_address",network.normalizeAddress(properties.autoForwardPlatform(network)),"to_address",normalized.address(),
                "amount",normalized.amount().toPlainString(),"third_party_id",normalized.thirdPartyId(),
                "callback_url",normalized.callbackUrl(),"remark",normalized.remark()));
        JsonNode cid=data.get("cid");
        if(cid==null||!cid.isIntegralNumber()||!cid.canConvertToLong()||cid.longValue()<=0)throw submissionUnknown();
        return new PayoutSubmission(cid.longValue(),normalized.thirdPartyId());
    }
    private void requireAutoForward(CregisNetwork network) {
        if(network==null||properties.getMode()!=CregisProperties.Mode.PROVIDER||!properties.autoForwardNetworkEnabled(network)
                ||!properties.isPayoutEnabled()||!properties.payoutNetworkEnabled(network)||!properties.autoForwardAddressesConfigured(network))throw configurationInvalid();
    }
    private void requireCollection(CollectionRequest request) {
        if(request==null||request.network()==null||!request.network().validAddress(request.fromAddress())
                ||!request.network().addressEquals(properties.autoForwardPlatform(request.network()),request.toAddress())
                ||request.network().addressEquals(request.fromAddress(),request.toAddress())||CregisAmount.normalizePositive(request.amount())==null)throw requestInvalid();
    }

    private JsonNode postRead(String path, Map<String, ?> functional) {
        return post(path, functional, false);
    }

    private JsonNode postWrite(String path, Map<String, ?> functional) {
        return post(path, functional, true);
    }

    private JsonNode post(String path, Map<String, ?> functional, boolean ambiguousSubmission) {
        URI endpoint = endpoint(path);
        Map<String, Object> requestFields = new LinkedHashMap<>();
        requestFields.put("pid", properties.getProjectId());
        requestFields.putAll(functional);
        String nonce = nonceSupplier.get();
        if (nonce == null || !nonce.matches("[A-Za-z0-9]{6}")) throw configurationInvalid();
        requestFields.put("nonce", nonce);
        requestFields.put("timestamp", clock.millis());
        requestFields.put("sign", signer.sign(properties.getApiKey(), requestFields));
        try {
            String body = objectMapper.writeValueAsString(requestFields);
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMillis(properties.getReadTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request,
                    ignored -> new BoundedBodySubscriber(
                            MAX_RESPONSE_BYTES, Math.max(1, properties.getReadTimeoutMs())));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (ambiguousSubmission && (response.statusCode() >= 500
                        || response.statusCode() == 408 || response.statusCode() == 409
                        || response.statusCode() == 429)) {
                    throw submissionUnknown();
                }
                throw unavailableOrRejected(ambiguousSubmission);
            }
            byte[] responseBytes = response.body();
            if (responseBytes == null || responseBytes.length > MAX_RESPONSE_BYTES) {
                throw ambiguousSubmission ? submissionUnknown() : invalidResponse();
            }
            JsonNode root = objectMapper.readTree(new String(responseBytes, StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) throw ambiguousSubmission ? submissionUnknown() : invalidResponse();
            JsonNode code = root.get("code");
            if (code == null || !code.isTextual()) throw ambiguousSubmission ? submissionUnknown() : invalidResponse();
            if (!SUCCESS_CODE.equals(code.textValue())) {
                if (ambiguousSubmission && ("E0009".equals(code.textValue()) || "E0018".equals(code.textValue()))) {
                    throw new CregisGatewayException(
                            CregisGatewayException.Kind.SUBMISSION_UNKNOWN,
                            "CREGIS_DUPLICATE_BUSINESS_ID_UNKNOWN");
                }
                if ("/api/v1/address/create".equals(path)) {
                    String safeCode = switch(code.textValue()) {
                        case "E0033", "T0062" -> "CREGIS_ADDRESS_QUOTA_EXCEEDED";
                        case "Z0004" -> "CREGIS_ADDRESS_RATE_LIMITED";
                        default -> "CREGIS_PROVIDER_REJECTED";
                    };
                    throw new CregisGatewayException(CregisGatewayException.Kind.REJECTED,safeCode);
                }
                throw new CregisGatewayException(CregisGatewayException.Kind.REJECTED, "CREGIS_PROVIDER_REJECTED");
            }
            JsonNode data = root.get("data");
            if (data == null || !data.isObject()) throw ambiguousSubmission ? submissionUnknown() : invalidResponse();
            return data;
        } catch (CregisGatewayException known) {
            throw known;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ambiguousSubmission ? submissionUnknown() : unavailable();
        } catch (IOException | RuntimeException failure) {
            throw ambiguousSubmission ? submissionUnknown() : unavailable();
        }
    }

    private URI endpoint(String path) {
        validateConfiguration();
        try {
            URI base = URI.create(properties.getBaseUrl());
            return URI.create(base.toString().replaceAll("/+$", "") + path);
        } catch (IllegalArgumentException invalid) {
            throw configurationInvalid();
        }
    }

    private void validateConfiguration() {
        if (properties.getMode() != CregisProperties.Mode.PROVIDER
                || properties.getProjectId() <= 0
                || !StringUtils.hasText(properties.getBaseUrl())
                || !StringUtils.hasText(properties.getApiKey())
                || !StringUtils.hasText(properties.getCallbackBaseUrl())
                || !properties.getApiKey().equals(properties.getApiKey().trim())
                || properties.getApiKey().length() < 16
                || properties.getConnectTimeoutMs() <= 0
                || properties.getReadTimeoutMs() <= 0) {
            throw configurationInvalid();
        }
        try {
            URI base = URI.create(properties.getBaseUrl());
            URI callbackBase = URI.create(properties.getCallbackBaseUrl());
            String callbackPath = callbackBase.getPath() == null
                    ? "" : callbackBase.getPath().replaceAll("/+$", "");
            boolean secure = "https".equalsIgnoreCase(base.getScheme());
            boolean testLoopback = allowInsecureLoopbackForTests
                    && "http".equalsIgnoreCase(base.getScheme())
                    && ("127.0.0.1".equals(base.getHost()) || "localhost".equalsIgnoreCase(base.getHost()));
            if ((!secure && !testLoopback) || !StringUtils.hasText(base.getHost())
                    || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null) {
                throw configurationInvalid();
            }
            if (!"https".equalsIgnoreCase(callbackBase.getScheme())
                    || !StringUtils.hasText(callbackBase.getHost())
                    || callbackBase.getUserInfo() != null || callbackBase.getQuery() != null
                    || callbackBase.getFragment() != null
                    || callbackPath.isBlank() || "/".equals(callbackPath)
                    || !callbackBase.getRawPath().equals(callbackBase.getPath())
                    || callbackPath.contains("\\")) {
                throw configurationInvalid();
            }
        } catch (IllegalArgumentException invalid) {
            throw configurationInvalid();
        }
    }

    private void mergeCoins(Map<String, MutableCoin> merged, JsonNode array, boolean payout) {
        for (JsonNode item : array) {
            if (!item.isObject()) throw invalidResponse();
            String coinName = requiredText(item, "coin_name");
            String chainId = requiredText(item, "chain_id");
            String tokenId = coinTokenId(item.get("token_id"));
            String currency = chainId + "@" + tokenId;
            MutableCoin existing = merged.get("195".equals(chainId)?currency:currency.toLowerCase(Locale.ROOT));
            if (existing == null) {
                existing = new MutableCoin(currency, coinName, chainId, tokenId);
                merged.put("195".equals(chainId)?currency:currency.toLowerCase(Locale.ROOT), existing);
            } else if (!existing.coinName().equals(coinName)) {
                throw invalidResponse();
            }
            if (payout) existing.payoutEnabled = true;
            else existing.addressEnabled = true;
        }
    }

    private String coinTokenId(JsonNode value) {
        if (value != null && value.isIntegralNumber() && value.canConvertToLong()
                && value.longValue() >= 0) return value.asText();
        if (value == null || !value.isTextual() || value.textValue().isBlank()) throw invalidResponse();
        return value.textValue();
    }

    private PayoutRequest normalizePayout(PayoutRequest request) {
        CregisNetwork network = request == null ? null : payoutNetwork(request.currency());
        if (network != null && !properties.payoutNetworkEnabled(network)) throw configurationInvalid();
        if (request == null || !StringUtils.hasText(request.address()) || !network.validAddress(request.address().trim())) {
            throw requestInvalid();
        }
        BigDecimal amount = CregisAmount.normalizePositive(request.amount());
        if (amount == null) throw requestInvalid();
        requireText(request.thirdPartyId(), 128);
        requireProviderCallback(request.callbackUrl(), "/payout");
        requireOptionalText(request.remark(), 255);
        return new PayoutRequest(network.currency(),
                network.normalizeAddress(request.address().trim()), amount.stripTrailingZeros(),
                request.thirdPartyId().trim(), request.callbackUrl().trim(),
                request.remark() == null ? "" : request.remark().trim());
    }

    private BigDecimal depositAmount(JsonNode node) {
        if (node == null || !node.isTextual()) throw invalidResponse();
        BigDecimal amount = CregisAmount.parseDeposit(node.textValue());
        if (amount == null) throw invalidResponse();
        return amount;
    }

    private BigDecimal positiveAmount(JsonNode node) {
        if (node == null || !node.isTextual()) throw invalidResponse();
        BigDecimal amount = CregisAmount.parsePositive(node.textValue());
        if (amount == null) throw invalidResponse();
        return amount;
    }

    private String requiredText(JsonNode parent, String field) {
        String value = optionalText(parent == null ? null : parent.get(field));
        if (value == null) throw invalidResponse();
        return value;
    }

    private String optionalText(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual() || node.textValue().isBlank()) throw invalidResponse();
        return node.textValue();
    }

    private String nullableText(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) throw invalidResponse();
        return node.textValue().isBlank() ? null : node.textValue();
    }

    private void requireNetwork(String chainId) {
        try { CregisNetwork.fromChainId(chainId); }
        catch (IllegalArgumentException invalid) { throw requestInvalid(); }
    }

    private CregisNetwork payoutNetwork(String currency) {
        for (var network : CregisNetwork.values())
            if (network.currencyMatches(currency)) return network;
        throw requestInvalid();
    }

    private void requireHttps(String value) {
        requireText(value, 2048);
        try {
            URI uri = URI.create(value.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !StringUtils.hasText(uri.getHost())) throw requestInvalid();
        } catch (IllegalArgumentException invalid) {
            throw requestInvalid();
        }
    }

    private void requireProviderCallback(String value, String expectedSuffix) {
        requireHttps(value);
        validateConfiguration();
        try {
            URI allowed = URI.create(properties.getCallbackBaseUrl()).normalize();
            URI candidate = URI.create(value.trim()).normalize();
            String allowedPath = allowed.getPath() == null ? "" : allowed.getPath().replaceAll("/+$", "");
            String candidatePath = candidate.getPath() == null ? "" : candidate.getPath();
            boolean encodedPath = !allowed.getRawPath().equals(allowed.getPath())
                    || !candidate.getRawPath().equals(candidate.getPath())
                    || allowedPath.contains("\\") || candidatePath.contains("\\");
            boolean sameOrigin = "https".equalsIgnoreCase(allowed.getScheme())
                    && allowed.getScheme().equalsIgnoreCase(candidate.getScheme())
                    && allowed.getHost().equalsIgnoreCase(candidate.getHost())
                    && effectivePort(allowed) == effectivePort(candidate);
            boolean pathBound = !allowedPath.isBlank() && !"/".equals(allowedPath)
                    && candidatePath.equals(allowedPath + expectedSuffix)
                    && candidate.getUserInfo() == null && candidate.getQuery() == null
                    && candidate.getFragment() == null;
            if (encodedPath || !sameOrigin || !pathBound) throw requestInvalid();
        } catch (IllegalArgumentException invalid) {
            throw requestInvalid();
        }
    }

    private int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    private void requireText(String value, int maxLength) {
        if (!StringUtils.hasText(value) || value.trim().length() > maxLength) throw requestInvalid();
    }

    private void requireOptionalText(String value, int maxLength) {
        if (value != null && value.trim().length() > maxLength) throw requestInvalid();
    }

    private CregisGatewayException unavailableOrRejected(boolean submission) {
        if (submission) {
            return new CregisGatewayException(CregisGatewayException.Kind.REJECTED, "CREGIS_PROVIDER_REJECTED");
        }
        return unavailable();
    }

    private CregisGatewayException configurationInvalid() {
        return new CregisGatewayException(CregisGatewayException.Kind.CONFIGURATION, "CREGIS_CONFIGURATION_INVALID");
    }

    private CregisGatewayException requestInvalid() {
        return new CregisGatewayException(CregisGatewayException.Kind.REJECTED, "CREGIS_REQUEST_INVALID");
    }

    private CregisGatewayException unavailable() {
        return new CregisGatewayException(CregisGatewayException.Kind.UNAVAILABLE, "CREGIS_PROVIDER_UNAVAILABLE");
    }

    private CregisGatewayException invalidResponse() {
        return new CregisGatewayException(CregisGatewayException.Kind.INVALID_RESPONSE, "CREGIS_RESPONSE_INVALID");
    }

    private CregisGatewayException submissionUnknown() {
        return new CregisGatewayException(CregisGatewayException.Kind.SUBMISSION_UNKNOWN, "CREGIS_SUBMISSION_UNKNOWN");
    }

    private static String secureNonce() {
        SecureRandom random = SecureRandomHolder.INSTANCE;
        StringBuilder value = new StringBuilder(6);
        for (int index = 0; index < 6; index++) {
            value.append(NONCE_ALPHABET.charAt(random.nextInt(NONCE_ALPHABET.length())));
        }
        return value.toString();
    }

    private static final class SecureRandomHolder {
        private static final SecureRandom INSTANCE = new SecureRandom();
    }

    static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream output;
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ScheduledFuture<?> deadline;
        private volatile Flow.Subscription subscription;
        private int received;

        BoundedBodySubscriber(int maxBytes, int timeoutMs) {
            this.maxBytes = maxBytes;
            this.output = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            this.deadline = RESPONSE_DEADLINES.schedule(this::timeOut, timeoutMs, TimeUnit.MILLISECONDS);
            body.whenComplete((ignored, failure) -> deadline.cancel(false));
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription incoming) {
            if (subscription != null || body.isDone()) {
                incoming.cancel();
                return;
            }
            subscription = incoming;
            incoming.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                if (length > maxBytes - received) {
                    Flow.Subscription active = subscription;
                    if (active != null) active.cancel();
                    body.complete(OVERSIZED_RESPONSE);
                    return;
                }
                byte[] chunk = new byte[length];
                buffer.get(chunk);
                output.writeBytes(chunk);
                received += length;
            }
            Flow.Subscription active = subscription;
            if (active != null) active.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            body.complete(output.toByteArray());
        }

        private void timeOut() {
            Flow.Subscription active = subscription;
            if (active != null) active.cancel();
            body.completeExceptionally(new IOException("CREGIS_RESPONSE_READ_TIMEOUT"));
        }
    }

    private static final class MutableCoin {
        private final String currency;
        private final String coinName;
        private final String chainId;
        private final String tokenId;
        private boolean payoutEnabled;
        private boolean addressEnabled;

        private MutableCoin(String currency, String coinName, String chainId, String tokenId) {
            this.currency = currency;
            this.coinName = coinName;
            this.chainId = chainId;
            this.tokenId = tokenId;
        }

        private String currency() { return currency; }
        private String coinName() { return coinName; }
        private String chainId() { return chainId; }
        private String tokenId() { return tokenId; }
    }
}
