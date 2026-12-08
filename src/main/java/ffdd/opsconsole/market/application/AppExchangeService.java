package ffdd.opsconsole.market.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.market.dto.NexMarketCurveFrame;
import ffdd.opsconsole.market.mapper.AppExchangeMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.util.StringUtils;
import org.springframework.core.env.Environment;

@Service
@RequiredArgsConstructor
@Slf4j
public class AppExchangeService {
    private static final long MARKET_MAX_AGE_MINUTES = 5;
    private static final long MARKET_MAX_FUTURE_SKEW_MINUTES = 1;
    private static final long MARKET_ACTIVITY_CACHE_MS = 60_000;
    private static final String USER_CAP = "wallet.exchange.user_daily_cap_usdt";
    private static final String PLATFORM_CAP = "wallet.exchange.platform_daily_cap_usdt";
    private static final String FEE_PCT = "wallet.exchange.fee_pct";
    private static final String FEE_MIN = "wallet.exchange.fee_min_usdt";
    private static final String MIN_USDT = "wallet.exchange.min_usdt";
    private static final String MIN_NEX = "wallet.exchange.min_nex";
    private static final String QUEUE_MODE = "wallet.exchange.queue_mode";
    private static final String CURRENT_PRICE = "wallet.exchange.nex_usdt_price";
    private static final String CURVE = "wallet.nex_market.weekly_curve";
    private static final String COST_BASIS = "wallet.nex_market.cost_basis";
    private static final String EXCHANGE_KILL = "killswitch.exchange";
    private static final String EXCHANGE_KILL_LEGACY = "emergency.killswitch.exchange";
    private static final String DISCLOSURE_GATE_EXCHANGE = "disclosure.gate.exchange";
    private static final String EXCHANGE_EXECUTION_MUTEX = "G2_EXCHANGE_EXECUTION";
    private static final Map<String, ExternalAsset> EXTERNAL_ASSETS = Map.of(
            "EXT_RNDR_USDT", new ExternalAsset("RNDR", "Render", "ai"),
            "EXT_TAO_USDT", new ExternalAsset("TAO", "Bittensor", "ai"),
            "EXT_AKT_USDT", new ExternalAsset("AKT", "Akash Network", "depin"),
            "EXT_FIL_USDT", new ExternalAsset("FIL", "Filecoin", "depin"),
            "EXT_GRT_USDT", new ExternalAsset("GRT", "The Graph", "infra"));
    private static final Set<String> EXTERNAL_SYMBOLS = Set.of("RNDR", "TAO", "AKT", "FIL", "GRT");

    private final AppExchangeMapper mapper;
    private final PlatformConfigFacade config;
    private final AdminIdempotencyService idempotency;
    private final EventOutboxService outbox;
    private final AuditLogService audit;
    private final G2ExchangeFeeAllocationService feeAllocationService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Environment environment;

    /** The sandbox ledger is absent from production-only deployments. */
    private final Optional<AppMarketSandboxService> sandbox;
    private final SupportExchangeFundAdapter exchangeFunds;
    private final Object marketActivityCacheLock = new Object();
    private final AtomicReference<CachedMarketActivity> marketActivityCache = new AtomicReference<>();

    public ApiResult<Map<String, Object>> caps() {
        if (isStrictIsolatedRuntime() && !isDevelopmentRuntime()) return ApiResult.ok(sandboxCaps());
        requireCanonicalReadRuntime();
        return ApiResult.ok(caps(true));
    }

    Map<String, Object> caps(boolean includeQueue) {
        BigDecimal price = requirePublicPrice();
        return linked(
                "asset", "UVT", "currency", "USDT", "currentPrice", price,
                "userDailyCapUsdt", number(USER_CAP, "50"),
                "platformDailyCapUsdt", number(PLATFORM_CAP, "20000"),
                "feePct", number(FEE_PCT, "0"), "feeMinUsdt", number(FEE_MIN, "0.50"),
                "minUsdt", number(MIN_USDT, "1"), "minNex", number(MIN_NEX, "10"),
                "queueMode", text(QUEUE_MODE, "QUEUE"), "queueEstimate", includeQueue ? queueEstimate() : null,
                "swapEnabled", swapEnabled(), "serverCanonical", true,
                "source", "G2/G3 server configuration", "sourceEnvironment", "PRODUCTION", "runId", "");
    }

    public ApiResult<Map<String, Object>> market() {
        if (isStrictIsolatedRuntime() && !isDevelopmentRuntime()) return ApiResult.ok(sandboxMarket());
        requireCanonicalReadRuntime();
        List<NexMarketCurveFrame> frames = curveFrames();
        BigDecimal price = requirePublicPrice();
        CachedMarketActivity activity = marketActivity();
        LocalDateTime now = LocalDateTime.now(clock);
        List<AppExchangeMapper.MarketPoint> verifiedHistory = activity.points().stream()
                .filter(point -> point != null && point.priceUsdt() != null
                        && point.priceUsdt().compareTo(BigDecimal.ZERO) > 0 && point.sampledAt() != null
                        && !point.sampledAt().isAfter(now.plusMinutes(MARKET_MAX_FUTURE_SKEW_MINUTES)))
                .toList();
        List<Map<String,Object>> history = verifiedHistory.stream()
                .map(this::marketHistoryPoint)
                .toList();
        List<Map<String,Object>> history24h = verifiedHistory.stream()
                .filter(point -> !point.sampledAt().isBefore(now.minusHours(24)))
                .map(this::marketHistoryPoint)
                .toList();
        return ApiResult.ok(linked(
                "asset", "UVT", "currency", "USDT", "currentPrice", price,
                "costBasis", number(COST_BASIS, "0.085"), "volume24hUsdt", activity.volume24hUsdt(),
                "frames", frames, "sparkline", frames.stream().map(NexMarketCurveFrame::targetPrice).toList(),
                "history", history, "history24h", history24h, "historyMaxDays", 365,
                "sampledAt", LocalDateTime.now(clock), "serverCanonical", true,
                "source", "G3 weekly_curve + nx_price_index sampled history",
                "sourceEnvironment", "PRODUCTION", "runId", ""));
    }

    private Map<String, Object> marketHistoryPoint(AppExchangeMapper.MarketPoint point) {
        return linked("price", point.priceUsdt(), "sampledAt", point.sampledAt(),
                "sampledAtEpochMs", point.sampledAt().atZone(DateTimeFormatConfig.BUSINESS_ZONE)
                        .toInstant().toEpochMilli());
    }

    private CachedMarketActivity marketActivity() {
        long now = clock.millis();
        CachedMarketActivity cached = marketActivityCache.get();
        if (cached != null && now - cached.loadedAtMillis() < MARKET_ACTIVITY_CACHE_MS) return cached;
        synchronized (marketActivityCacheLock) {
            cached = marketActivityCache.get();
            if (cached != null && now - cached.loadedAtMillis() < MARKET_ACTIVITY_CACHE_MS) return cached;
            List<AppExchangeMapper.MarketPoint> loaded = mapper.marketHistoryPoints();
            List<AppExchangeMapper.MarketPoint> points = loaded == null ? List.of() : List.copyOf(loaded);
            BigDecimal volume24hUsdt = null;
            try {
                volume24hUsdt = mapper.marketVolume24hUsdt();
            } catch (DataAccessException ex) {
                log.warn("UVT market volume temporarily unavailable", ex);
            }
            CachedMarketActivity activity = new CachedMarketActivity(now, points, volume24hUsdt);
            marketActivityCache.set(activity);
            return activity;
        }
    }

    public ApiResult<Map<String, Object>> externalMarket() {
        if (isStrictIsolatedRuntime()) return ApiResult.ok(sandboxExternalMarket());
        requireProductionRuntime();
        List<AppExchangeMapper.ExternalMarketPoint> points = mapper.latestExternalMarketPoints();
        List<Map<String, Object>> quotes = (points == null
                ? List.<AppExchangeMapper.ExternalMarketPoint>of() : points).stream()
                .map(this::externalQuote)
                .filter(java.util.Objects::nonNull)
                .toList();
        boolean completeSnapshot = quotes.size() == EXTERNAL_SYMBOLS.size()
                && quotes.stream().map(quote -> String.valueOf(quote.get("symbol"))).collect(java.util.stream.Collectors.toSet())
                .equals(EXTERNAL_SYMBOLS);
        List<Map<String, Object>> publishedQuotes = completeSnapshot ? quotes : List.of();
        LocalDateTime actualSampledAt = publishedQuotes.stream()
                .map(quote -> quote.get("sampledAt"))
                .filter(LocalDateTime.class::isInstance)
                .map(LocalDateTime.class::cast)
                .max(LocalDateTime::compareTo)
                .orElse(LocalDateTime.now(clock));
        return ApiResult.ok(linked(
                "serverCanonical", true,
                "source", "nx_price_index:external-market",
                "sourceEnvironment", "PRODUCTION",
                "runId", "",
                "availability", completeSnapshot ? "AVAILABLE" : "UNAVAILABLE",
                "sampledAt", actualSampledAt,
                "quotes", publishedQuotes));
    }

    private Map<String, Object> externalQuote(AppExchangeMapper.ExternalMarketPoint row) {
        ExternalAsset asset = row == null ? null : EXTERNAL_ASSETS.get(row.metricCode());
        if (asset == null || row.priceUsdt() == null || row.priceUsdt().compareTo(BigDecimal.ZERO) <= 0
                || row.deltaPercent() == null || row.volume24hUsdt() == null
                || row.volume24hUsdt().compareTo(BigDecimal.ZERO) < 0 || row.sampledAt() == null) return null;
        LocalDateTime now = LocalDateTime.now(clock);
        if (row.sampledAt().isBefore(now.minusMinutes(MARKET_MAX_AGE_MINUTES))
                || row.sampledAt().isAfter(now.plusMinutes(MARKET_MAX_FUTURE_SKEW_MINUTES))) return null;
        List<BigDecimal> sparkline = externalSparkline(row.sparkline());
        if (sparkline == null) return null;
        return externalQuote(asset, row.priceUsdt(), row.deltaPercent(), row.volume24hUsdt(), sparkline, row.sampledAt());
    }

    private List<BigDecimal> externalSparkline(String json) {
        if (!StringUtils.hasText(json)) return null;
        try {
            List<BigDecimal> values = objectMapper.readValue(json, new TypeReference<>() {});
            if (values.size() < 2 || values.size() > 60
                    || values.stream().anyMatch(value -> value == null || value.compareTo(BigDecimal.ZERO) <= 0)) return null;
            return values;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Map<String, Object> externalQuote(ExternalAsset asset, BigDecimal price, BigDecimal delta,
            BigDecimal volume, List<BigDecimal> sparkline, LocalDateTime sampledAt) {
        return linked("symbol", asset.symbol(), "name", asset.name(), "category", asset.category(),
                "priceUsd", price, "change24hPct", delta, "volume24hUsd", volume,
                "sparkline", sparkline, "sampledAt", sampledAt);
    }

    public ApiResult<Map<String, Object>> state(Long userId) {
        return state(userId, 1, 50);
    }

    public ApiResult<Map<String, Object>> state(Long userId, int requestedPageNum, int requestedPageSize) {
        return state(userId, requestedPageNum, requestedPageSize, null);
    }

    public ApiResult<Map<String, Object>> state(Long userId, int requestedPageNum, int requestedPageSize,
            String snapshotId) {
        if (sandboxRuntime()) return sandbox.orElseThrow().exchangeState(userId, requestedPageNum, requestedPageSize);
        requireExchangeSubject(userId);
        AppExchangeMapper.WalletGateRow wallet = mapper.lockWalletGate(userId);
        if (wallet == null) throw new BizException(409, "EXCHANGE_WALLET_NOT_FOUND");
        long boundary = ffdd.opsconsole.shared.api.HistorySnapshotId.resolve(snapshotId,
                () -> mapper.maxIssuedHistoryId(userId));
        return ApiResult.ok(stateMap(userId, wallet, requestedPageNum, requestedPageSize, boundary));
    }

    // The pre-lock subject read must not pin an RR snapshot for later daily-cap sums.
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> swap(Long userId, String idempotencyKey, SwapRequest request) {
        if (sandboxRuntime()) return sandbox.orElseThrow().swap(userId, idempotencyKey, request);
        requireExchangeSubject(userId);
        NormalizedSwap normalized = normalize(request);
        return executeOnce("SWAP:USER:" + userId, idempotencyKey, normalized,
                () -> swapInternal(userId, idempotencyKey, normalized));
    }

    private ApiResult<Map<String, Object>> swapInternal(Long userId, String idempotencyKey, NormalizedSwap request) {
        if (!EXCHANGE_EXECUTION_MUTEX.equals(mapper.lockExchangeExecutionMutex())) {
            throw new BizException(503, "G2_EXECUTION_MUTEX_UNAVAILABLE");
        }
        String userNo = mapper.lockActiveUserNo(userId);
        if (!StringUtils.hasText(userNo)) throw new BizException(404, "USER_NOT_FOUND");
        AppExchangeMapper.WalletGateRow wallet = mapper.lockWalletGate(userId);
        if (wallet == null) throw new BizException(409, "EXCHANGE_WALLET_NOT_FOUND");
        if (!swapEnabled()) throw new BizException(409, "EXCHANGE_SWAP_PAUSED");

        BigDecimal price = requirePrice();
        BigDecimal grossUsdt = grossUsdt(request, price);
        String gate = gate(userId, wallet, grossUsdt);
        if (gate != null) return gatedOrder(userId, userNo, idempotencyKey, request, price, grossUsdt,
                gate);

        BigDecimal fee = swapFee(grossUsdt);
        BigDecimal toAmount = request.toAmount(money(grossUsdt.subtract(fee)), price);
        String toAsset = request.toAsset();
        BigDecimal usdtDelta = "USDT".equals(request.fromAsset()) ? request.fromAmount().negate() : toAmount;
        BigDecimal nexDelta = "UVT".equals(request.fromAsset()) ? request.fromAmount().negate() : toAmount;
        var fundBefore=exchangeFunds.begin(userId);
        if (mapper.applyWalletDelta(userId, usdtDelta, nexDelta) != 1) {
            throw new BizException(409, "EXCHANGE_WALLET_INSUFFICIENT_OR_CONFLICT");
        }
        String exchangeNo = exchangeNo();
        AppExchangeMapper.ExchangeWrite write = new AppExchangeMapper.ExchangeWrite(
                userId, exchangeNo, request.fromAsset(), toAsset, request.fromAmount(), toAmount, price, "COMPLETED");
        if (mapper.insertOrder(write) != 1) throw new BizException(409, "EXCHANGE_ORDER_CONFLICT");
        BigDecimal fromAfter = "USDT".equals(request.fromAsset())
                ? wallet.usdtAvailable().subtract(request.fromAmount()) : wallet.nexAvailable().subtract(request.fromAmount());
        BigDecimal toAfter = "USDT".equals(toAsset)
                ? wallet.usdtAvailable().add(toAmount) : wallet.nexAvailable().add(toAmount);
        if (mapper.insertLedger(new AppExchangeMapper.LedgerWrite(userId, exchangeNo + "-OUT", request.fromAsset(),
                "OUT", request.fromAmount(), walletBalanceForAsset(request.fromAsset(), fromAfter), "G2 canonical swap debit")) != 1
                || mapper.insertLedger(new AppExchangeMapper.LedgerWrite(userId, exchangeNo + "-IN", toAsset,
                "IN", toAmount, walletBalanceForAsset(toAsset, toAfter), "G2 canonical swap credit; fee allocated server-side")) != 1) {
            throw new BizException(409, "EXCHANGE_LEDGER_CONFLICT");
        }
        G2ExchangeFeeAllocationService.Allocation allocation =
                feeAllocationService.allocate(exchangeNo, fee, price);
        AppExchangeMapper.UserAttribution attribution = requireAttribution(userId);
        Map<String, Object> event = linked(
                "exchangeNo", exchangeNo, "fromAsset", request.fromAsset(), "toAsset", toAsset,
                "fromAmount", request.fromAmount(), "toAmount", toAmount, "rate", price,
                "grossUsdt", grossUsdt, "feeUsdt", fee, "status", "COMPLETED");
        String receiptId = outbox.publishUserEvent("EXCHANGE_ORDER", exchangeNo, "exchange.swapped", userId,
                normalizePhase(attribution.phase()), attribution.accountAgeMonths(), attribution.cohort(), event);
        recordUserAudit(userId, exchangeNo, idempotencyKey, event, "/api/exchange");
        exchangeFunds.recorded(fundBefore,exchangeNo,"IMMEDIATE",fee);
        Map<String, Object> result = stateMap(userId, mapper.lockWalletGate(userId));
        result.put("order", orderMap(write));
        result.put("feeUsdt", fee);
        result.put("feeAllocation", linked(
                "burnPoolUsdt", allocation.burnPoolUsdt(),
                "feeBufferUsdt", allocation.feeBufferUsdt()));
        result.put("receiptId", receiptId);
        return ApiResult.ok(result);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String, Object>> cancel(Long userId, String exchangeNo, String idempotencyKey) {
        if (sandboxRuntime()) return sandbox.orElseThrow().cancelExchange(userId, exchangeNo, idempotencyKey);
        requireExchangeSubject(userId);
        String normalized = StringUtils.hasText(exchangeNo) ? exchangeNo.trim() : "";
        if (!normalized.matches("EX-[A-Za-z0-9-]{8,90}")) throw new BizException(422, "EXCHANGE_NO_INVALID");
        return executeOnce("CANCEL:" + normalized + ":USER:" + userId, idempotencyKey, normalized, () -> {
            AppExchangeMapper.QueuedRow queued = mapper.lockOwnQueued(userId, normalized);
            if (queued == null) throw new BizException(409, "EXCHANGE_NOT_CANCELLABLE");
            var fundBefore=exchangeFunds.begin(userId,normalized);
            if (mapper.cancelOwnQueued(userId, normalized) != 1) throw new BizException(409, "EXCHANGE_NOT_CANCELLABLE");
            refundReservedSource(queued);
            Map<String, Object> event = linked("exchangeNo", normalized, "status", "CANCELLED", "cancelledBy", "USER");
            String receiptId = outbox.publish("EXCHANGE_ORDER", normalized, "exchange.queue_cancelled", event);
            recordUserAudit(userId, normalized, idempotencyKey, event, "/api/exchange/" + normalized + "/cancel");
            exchangeFunds.recorded(fundBefore,normalized,"CANCEL",BigDecimal.ZERO);
            Map<String, Object> result = stateMap(userId, mapper.lockWalletGate(userId));
            result.put("receiptId", receiptId);
            return ApiResult.ok(result);
        });
    }

    private ApiResult<Map<String, Object>> gatedOrder(
            Long userId, String userNo, String idempotencyKey, NormalizedSwap request,
            BigDecimal price, BigDecimal grossUsdt, String gate) {
        boolean queueable = ("USER_CAP".equals(gate) || "PLATFORM_CAP".equals(gate))
                && "QUEUE".equalsIgnoreCase(text(QUEUE_MODE, "QUEUE")) && request.queueIfCapped();
        String status = queueable ? "QUEUED" : gate;
        BigDecimal toAmount = request.toAmount(grossUsdt, price);
        String exchangeNo = exchangeNo();
        AppExchangeMapper.ExchangeWrite write = new AppExchangeMapper.ExchangeWrite(userId, exchangeNo,
                request.fromAsset(), request.toAsset(),
                request.fromAmount(), toAmount, price, status);
        var fundBefore=queueable?exchangeFunds.begin(userId):null;
        if (queueable) {
            BigDecimal usdtHold = "USDT".equals(request.fromAsset()) ? request.fromAmount().negate() : BigDecimal.ZERO;
            BigDecimal nexHold = "UVT".equals(request.fromAsset()) ? request.fromAmount().negate() : BigDecimal.ZERO;
            if (mapper.applyWalletDelta(userId, usdtHold, nexHold) != 1) {
                throw new BizException(409, "EXCHANGE_WALLET_INSUFFICIENT_OR_CONFLICT");
            }
        }
        if (mapper.insertOrder(write) != 1) throw new BizException(409, "EXCHANGE_ORDER_CONFLICT");
        if (queueable) {
            BigDecimal fromAfter = "USDT".equals(request.fromAsset())
                    ? walletBalance(userId, true) : walletBalance(userId, false);
            if (mapper.insertLedger(new AppExchangeMapper.LedgerWrite(userId, exchangeNo + "-HOLD",
                    request.fromAsset(), "OUT", request.fromAmount(), fromAfter,
                    "G2 queued swap source reservation")) != 1) {
                throw new BizException(409, "EXCHANGE_LEDGER_CONFLICT");
            }
        }
        Map<String, Object> event = linked("exchangeNo", exchangeNo, "gate", gate, "status", status,
                "grossUsdt", grossUsdt);
        String receiptId = outbox.publish("EXCHANGE_ORDER", exchangeNo, "exchange.gated", event);
        recordUserAudit(userId, exchangeNo, idempotencyKey, event, "/api/exchange");
        if(queueable)exchangeFunds.recorded(fundBefore,exchangeNo,"HOLD",BigDecimal.ZERO);
        Map<String, Object> result = stateMap(userId, mapper.lockWalletGate(userId));
        result.put("order", orderMap(write));
        result.put("gate", gate);
        result.put("receiptId", receiptId);
        return ApiResult.ok(result);
    }

    private BigDecimal walletBalance(Long userId, boolean usdt) {
        AppExchangeMapper.WalletGateRow current = mapper.lockWalletGate(userId);
        if (current == null) throw new BizException(409, "EXCHANGE_WALLET_NOT_FOUND");
        return usdt ? usdtBalance(current.usdtAvailable()) : money(current.nexAvailable());
    }

    private void refundReservedSource(AppExchangeMapper.QueuedRow queued) {
        if (mapper.sourceReservationExists(queued.exchangeNo()) <= 0) return;
        BigDecimal usdtRefund = "USDT".equals(queued.fromAsset()) ? queued.fromAmount() : BigDecimal.ZERO;
        BigDecimal nexRefund = "UVT".equals(queued.fromAsset()) ? queued.fromAmount() : BigDecimal.ZERO;
        if (mapper.applyWalletDelta(queued.userId(), usdtRefund, nexRefund) != 1) {
            throw new BizException(409, "EXCHANGE_QUEUE_REFUND_CONFLICT");
        }
        BigDecimal after = walletBalance(queued.userId(), "USDT".equals(queued.fromAsset()));
        if (mapper.insertLedger(new AppExchangeMapper.LedgerWrite(queued.userId(), queued.exchangeNo() + "-REFUND",
                queued.fromAsset(), "IN", queued.fromAmount(), after,
                "G2 queued swap source reservation refund")) != 1) {
            throw new BizException(409, "EXCHANGE_LEDGER_CONFLICT");
        }
    }

    private String gate(
            Long userId, AppExchangeMapper.WalletGateRow wallet, BigDecimal grossUsdt) {
        if (mapper.geoBlocked(wallet.countryCode()) > 0) return "GEO_BLOCKED";
        if (nz(mapper.userTodayUsdt(userId)).add(grossUsdt).compareTo(number(USER_CAP, "50")) > 0) return "USER_CAP";
        if (nz(mapper.platformTodayUsdt()).add(grossUsdt).compareTo(number(PLATFORM_CAP, "20000")) > 0) return "PLATFORM_CAP";
        return null;
    }

    private Map<String, Object> stateMap(Long userId, AppExchangeMapper.WalletGateRow wallet) {
        return stateMap(userId, wallet, 1, 50);
    }

    private Map<String, Object> stateMap(
            Long userId, AppExchangeMapper.WalletGateRow wallet, int requestedPageNum, int requestedPageSize) {
        long boundary = ffdd.opsconsole.shared.api.HistorySnapshotId.resolve(null, () -> mapper.maxIssuedHistoryId(userId));
        return stateMap(userId, wallet, requestedPageNum, requestedPageSize, boundary);
    }

    private Map<String, Object> stateMap(
            Long userId, AppExchangeMapper.WalletGateRow wallet, int requestedPageNum, int requestedPageSize,
            long snapshotId) {
        int pageNum = Math.max(1, requestedPageNum);
        int pageSize = Math.max(1, Math.min(requestedPageSize, 100));
        long total = Math.max(0L, mapper.countUserOrdersAt(userId, snapshotId));
        long offset = (long) (pageNum - 1) * pageSize;
        Map<String, Object> estimate = queueEstimate(userId);
        return linked("caps", caps().getData(), "wallet", linked("usdtAvailable", usdtBalance(wallet.usdtAvailable()),
                        "nexAvailable", money(wallet.nexAvailable())),
                "todayUserUsedUsdt", money(mapper.userTodayUsdt(userId)),
                "todayPlatformUsedUsdt", money(mapper.platformTodayUsdt()),
                "lifetimeExchangedUsdt", money(mapper.userLifetimeUsdt(userId)),
                "orders", mapper.userOrdersAt(userId, offset, pageSize, snapshotId).stream().map(row ->
                        row.withQueueEstimate("QUEUED".equalsIgnoreCase(row.status()) ? estimate : null)).toList(),
                "ordersPage", linked("total", total, "pageNum", pageNum, "pageSize", pageSize,
                        "snapshotId", Long.toString(snapshotId)),
                "serverCanonical", true,
                "sourceEnvironment", "PRODUCTION", "runId", "");
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> recovery(Long userId, String idempotencyKey, SwapRequest request) {
        if (sandboxRuntime()) return sandbox.orElseThrow().exchangeRecovery(userId, idempotencyKey, request);
        requireExchangeSubject(userId);
        NormalizedSwap normalized = normalize(request);
        var receipt = idempotency.recoveryResult("APP:G2_SWAP:USER:" + userId, idempotencyKey,
                sha256(normalized.retainedFingerprint()), ApiResult.class);
        Map<String, Object> result = linked("status", receipt.status().name(),
                "sourceEnvironment", "PRODUCTION", "runId", "");
        if (receipt.status() != AdminIdempotencyService.RecoveryStatus.SUCCEEDED) return ApiResult.ok(result);
        // The saved response identifies the order; balances and order status must never be replayed from it.
        ApiResult<?> response = receipt.response();
        if (response == null || response.getCode() != 0 || !(response.getData() instanceof Map<?, ?> data)
                || !(data.get("order") instanceof Map<?, ?> order)
                || !(order.get("exchangeNo") instanceof String exchangeNo) || exchangeNo.isBlank()) {
            result.put("status", "UNKNOWN");
            return ApiResult.ok(result);
        }
        AppExchangeMapper.ExchangeRow current = mapper.recoveryOrder(userId, exchangeNo);
        if (current == null) result.put("status", "UNKNOWN");
        else result.put("order", current);
        return ApiResult.ok(result);
    }

    private Map<String, Object> orderMap(AppExchangeMapper.ExchangeWrite row) {
        return linked("exchangeNo", row.exchangeNo(), "fromAsset", row.fromAsset(), "toAsset", row.toAsset(),
                "fromAmount", row.fromAmount(), "toAmount", row.toAmount(), "rate", row.rate(), "status", row.status(),
                "queueEstimate", "QUEUED".equals(row.status()) ? queueEstimate(row.userId()) : null);
    }

    private Map<String, Object> queueEstimate() {
        return queueEstimate(null);
    }

    private Map<String, Object> queueEstimate(Long userId) {
        String hours = text("wallet.exchange.queue_eta_hours", "");
        String english = text("wallet.exchange.queue_eta_copy", "");
        if (!hours.matches("[1-9][0-9]{0,2}") || !OpsNexMarketService.validQueueEtaCopy(english)) return null;
        String locale = ffdd.opsconsole.shared.i18n.InterfaceLanguages.baseCode(
                resolveQueueEstimateLocale(userId));
        try {
            var configured = objectMapper.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(text("platform.experience.operating_languages", "[\"en\"]"));
            if (configured == null || !configured.isArray()) return null;
            Set<String> enabled = new java.util.HashSet<>();
            for (var code : configured) {
                if (!code.isTextual() || !Set.of("en", "zh", "vi").contains(code.asText()) || !enabled.add(code.asText())) return null;
            }
            if (!enabled.contains("en")) return null;
            String copy = english;
            for (String language : enabled) {
                if ("en".equals(language)) continue;
                String translation = text("wallet.exchange.queue_eta_copy_" + language, "");
                if (!OpsNexMarketService.validQueueEtaCopy(translation)) return null;
                if (language.equals(locale)) copy = translation;
            }
            return linked("hours", Integer.parseInt(hours), "copy", copy.replace("{hours}", hours));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

    private String resolveQueueEstimateLocale(Long userId) {
        if (userId != null) {
            String language = mapper.userLanguage(userId);
            if (StringUtils.hasText(language)) return language.trim();
        }
        return org.springframework.context.i18n.LocaleContextHolder.getLocale().toLanguageTag();
    }

    static NormalizedSwap normalize(SwapRequest request) {
        if (request == null || !StringUtils.hasText(request.direction()) || request.fromAmount() == null
                || request.fromAmount().compareTo(BigDecimal.ZERO) <= 0) throw new BizException(422, "EXCHANGE_REQUEST_INVALID");
        String direction = request.direction().trim().toUpperCase(Locale.ROOT).replace("-", "_");
        String from = switch (direction) {
            case "USDT_TO_UVT", "USDT2UVT" -> "USDT";
            case "UVT_TO_USDT", "UVT2USDT" -> "UVT";
            default -> throw new BizException(422, "EXCHANGE_DIRECTION_INVALID");
        };
        BigDecimal amount = request.fromAmount().setScale(6, RoundingMode.DOWN);
        return new NormalizedSwap(from, amount, Boolean.TRUE.equals(request.queueIfCapped()));
    }

    BigDecimal grossUsdt(NormalizedSwap request, BigDecimal price) {
        boolean fromUsdt = "USDT".equals(request.fromAsset());
        if (request.fromAmount().compareTo(fromUsdt ? number(MIN_USDT, "1") : number(MIN_NEX, "10")) < 0) {
            throw new BizException(422, "EXCHANGE_AMOUNT_BELOW_MINIMUM");
        }
        return money(fromUsdt ? request.fromAmount() : request.fromAmount().multiply(price));
    }

    BigDecimal swapFee(BigDecimal grossUsdt) {
        BigDecimal feeRate = number(FEE_PCT, "0");
        BigDecimal fee = feeRate.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : money(grossUsdt.multiply(feeRate)
                .divide(BigDecimal.valueOf(100), 12, RoundingMode.HALF_UP))
                .max(money(number(FEE_MIN, "0.50")));
        if (fee.compareTo(grossUsdt) >= 0) throw new BizException(422, "EXCHANGE_AMOUNT_BELOW_FEE");
        return fee;
    }

    private List<NexMarketCurveFrame> curveFrames() {
        String json = config.activeValue(CURVE).orElseThrow(() -> new BizException(503, "G3_WEEKLY_CURVE_NOT_CONFIGURED"));
        try {
            List<NexMarketCurveFrame> frames = objectMapper.readValue(json, new TypeReference<>() {});
            if (frames.size() != 7 || frames.stream().anyMatch(f -> f.dayIndex() < 0 || f.dayIndex() > 6
                    || f.targetPrice() == null || f.targetPrice().compareTo(BigDecimal.ZERO) <= 0
                    || f.pumpProbability() == null || f.volatilityPct() == null || f.volatilityPct().compareTo(BigDecimal.ZERO) < 0)
                    || frames.stream().map(NexMarketCurveFrame::dayIndex).distinct().count() != 7) {
                throw new BizException(503, "G3_WEEKLY_CURVE_INVALID");
            }
            return frames.stream().sorted(java.util.Comparator.comparingInt(NexMarketCurveFrame::dayIndex)).toList();
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(503, "G3_WEEKLY_CURVE_INVALID");
        }
    }

    BigDecimal requirePrice() {
        BigDecimal value = mapper.currentPrice();
        if (value == null || value.compareTo(BigDecimal.ZERO) <= 0) throw new BizException(503, "G3_PRICE_UNAVAILABLE");
        return value.stripTrailingZeros();
    }

    private BigDecimal requirePublicPrice() {
        BigDecimal fresh = mapper.currentPrice();
        if (fresh != null && fresh.compareTo(BigDecimal.ZERO) > 0) return fresh.stripTrailingZeros();
        try {
            BigDecimal configured = config.activeValue(CURRENT_PRICE)
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .map(BigDecimal::new)
                    .orElse(null);
            if (configured != null && configured.compareTo(BigDecimal.ZERO) > 0) {
                return configured.stripTrailingZeros();
            }
        } catch (RuntimeException ignored) {
            // Fall through to the stable public error contract below.
        }
        throw new BizException(503, "G3_PRICE_UNAVAILABLE");
    }

    boolean swapEnabled() {
        String current = mapper.emergencyValue(EXCHANGE_KILL);
        String legacy = mapper.emergencyValue(EXCHANGE_KILL_LEGACY);
        return !disclosureGateActive() && KillSwitchState.enabled(
                Optional.ofNullable(current), Optional.ofNullable(legacy));
    }

    private boolean disclosureGateActive() {
        return config.activeValue(DISCLOSURE_GATE_EXCHANGE)
                .or(() -> Optional.ofNullable(mapper.emergencyValue(DISCLOSURE_GATE_EXCHANGE)))
                .map(this::parseDisclosureGateActive)
                .orElse(false);
    }

    private boolean parseDisclosureGateActive(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "enabled", "enable", "on", "true", "1", "blocked", "required" -> true;
            default -> false;
        };
    }

    private BigDecimal number(String key, String fallback) {
        try { return new BigDecimal(config.activeValue(key).orElse(fallback).trim()); }
        catch (RuntimeException ex) { throw new BizException(503, "EXCHANGE_CONFIG_INVALID:" + key); }
    }

    private String text(String key, String fallback) { return config.activeValue(key).orElse(fallback).trim(); }
    BigDecimal money(BigDecimal value) { return nz(value).setScale(6, RoundingMode.HALF_UP); }
    BigDecimal usdtBalance(BigDecimal value) {
        BigDecimal raw = nz(value);
        int scale = Math.max(6, raw.stripTrailingZeros().scale());
        return scale <= 8 ? raw.setScale(scale, RoundingMode.UNNECESSARY) : raw.setScale(8, RoundingMode.HALF_UP);
    }
    private BigDecimal walletBalanceForAsset(String asset, BigDecimal value) {
        return "USDT".equals(asset) ? usdtBalance(value) : money(value);
    }
    private BigDecimal nz(BigDecimal value) { return value == null ? BigDecimal.ZERO : value; }
    static String exchangeNo() { return "EX-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT); }
    private void requireExchangeSubject(Long userId) {
        requireUser(userId);
        requireProductionRuntime();
        Integer sandbox = mapper.userSandbox(userId);
        if (sandbox == null) throw new BizException(404, "USER_NOT_FOUND");
        if (!Integer.valueOf(0).equals(sandbox)) throw new BizException(403, "EXCHANGE_PRODUCTION_USER_REQUIRED");
    }

    private void requireProductionRuntime() {
        String[] normalized = normalizedProfiles();
        if (FundsSandboxProfileGuard.isStrictIsolatedProfile(normalized)) {
            throw new BizException(503, "EXCHANGE_SANDBOX_ISOLATED_TABLE_UNAVAILABLE");
        }
        if (normalized.length != 0 && !(normalized.length == 1
                && Set.of("dev", "prod").contains(normalized[0]))) {
            throw new BizException(503, "EXCHANGE_RUNTIME_PROFILE_UNSUPPORTED");
        }
    }

    private void requireCanonicalReadRuntime() {
        if (isDevelopmentRuntime()) return;
        requireProductionRuntime();
    }

    private boolean isStrictIsolatedRuntime() {
        return FundsSandboxProfileGuard.isStrictIsolatedProfile(normalizedProfiles());
    }

    private String[] normalizedProfiles() {
        String[] profiles = environment == null ? new String[0] : environment.getActiveProfiles();
        return profiles == null ? new String[0] : java.util.Arrays.stream(profiles)
                .map(value -> value == null ? "" : value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isBlank()).toArray(String[]::new);
    }

    private boolean sandboxRuntime() {
        return sandbox.isPresent() && FundsSandboxProfileGuard.isStrictIsolatedProfile(normalizedProfiles());
    }

    private boolean isDevelopmentRuntime() {
        return FundsSandboxProfileGuard.isStrictDevelopmentProfile(normalizedProfiles());
    }

    /**
     * Public market configuration is a backend-owned acceptance projection.
     * It intentionally reads neither production price/config tables nor an App
     * fixture. Exchange state and every mutation remain fail-closed until a
     * run-scoped sandbox wallet/order ledger exists.
     */
    private Map<String, Object> sandboxCaps() {
        return linked(
                "asset", "UVT", "currency", "USDT",
                "currentPrice", sandboxNumber("nexion.exchange.sandbox.current-price", "0.125"),
                "userDailyCapUsdt", sandboxNumber("nexion.exchange.sandbox.user-daily-cap-usdt", "50"),
                "platformDailyCapUsdt", sandboxNumber("nexion.exchange.sandbox.platform-daily-cap-usdt", "20000"),
                "feePct", sandboxNumber("nexion.exchange.sandbox.fee-pct", "0"),
                "feeMinUsdt", sandboxNumber("nexion.exchange.sandbox.fee-min-usdt", "0.50"),
                "minUsdt", sandboxNumber("nexion.exchange.sandbox.min-usdt", "1"),
                "minNex", sandboxNumber("nexion.exchange.sandbox.min-nex", "10"),
                "queueMode", "QUEUE", "swapEnabled", true, "serverCanonical", true,
                "source", "mock", "sourceEnvironment", "SANDBOX",
                "runId", sandboxRunId());
    }

    private Map<String, Object> sandboxMarket() {
        List<BigDecimal> sparkline = sandboxSparkline();
        List<NexMarketCurveFrame> frames = java.util.stream.IntStream.range(0, sparkline.size())
                .mapToObj(index -> new NexMarketCurveFrame(index, sparkline.get(index), BigDecimal.ZERO,
                        new BigDecimal("0.01")))
                .toList();
        return linked(
                "asset", "UVT", "currency", "USDT",
                "currentPrice", sandboxNumber("nexion.exchange.sandbox.current-price", "0.125"),
                "costBasis", sandboxNumber("nexion.exchange.sandbox.cost-basis", "0.085"),
                "frames", frames, "sparkline", sparkline, "history", List.of(), "history24h", List.of(), "historyMaxDays", 365,
                "sampledAt", LocalDateTime.now(clock), "serverCanonical", true,
                "source", "mock",
                "sourceEnvironment", "SANDBOX", "runId", sandboxRunId());
    }

    private Map<String, Object> sandboxExternalMarket() {
        LocalDateTime sampledAt = LocalDateTime.now(clock);
        List<Map<String, Object>> quotes = List.of(
                externalQuote(EXTERNAL_ASSETS.get("EXT_RNDR_USDT"), new BigDecimal("7.84"), new BigDecimal("3.2"),
                        new BigDecimal("184500000"), decimals("7.50", "7.58", "7.55", "7.70", "7.84"), sampledAt),
                externalQuote(EXTERNAL_ASSETS.get("EXT_TAO_USDT"), new BigDecimal("412.5"), new BigDecimal("-2.1"),
                        new BigDecimal("92300000"), decimals("421", "418", "415", "417", "412.5"), sampledAt),
                externalQuote(EXTERNAL_ASSETS.get("EXT_AKT_USDT"), new BigDecimal("3.24"), new BigDecimal("8.1"),
                        new BigDecimal("48700000"), decimals("2.98", "3.02", "3.10", "3.18", "3.24"), sampledAt),
                externalQuote(EXTERNAL_ASSETS.get("EXT_FIL_USDT"), new BigDecimal("5.18"), new BigDecimal("2.7"),
                        new BigDecimal("187500000"), decimals("5.04", "5.08", "5.06", "5.12", "5.18"), sampledAt),
                externalQuote(EXTERNAL_ASSETS.get("EXT_GRT_USDT"), new BigDecimal("0.243"), new BigDecimal("1.1"),
                        new BigDecimal("28300000"), decimals("0.240", "0.241", "0.239", "0.242", "0.243"), sampledAt));
        return linked("serverCanonical", true, "source", "mock", "sourceEnvironment", "SANDBOX",
                "runId", sandboxRunId(), "availability", "AVAILABLE", "sampledAt", sampledAt, "quotes", quotes);
    }

    private List<BigDecimal> decimals(String... values) {
        return java.util.Arrays.stream(values).map(BigDecimal::new).toList();
    }

    private List<BigDecimal> sandboxSparkline() {
        String raw = property("nexion.exchange.sandbox.sparkline", "0.113,0.117,0.121,0.125,0.129,0.126,0.125");
        try {
            List<BigDecimal> values = java.util.Arrays.stream(raw.split(","))
                    .map(String::trim).map(BigDecimal::new).toList();
            if (values.size() != 7 || values.stream().anyMatch(value -> value.compareTo(BigDecimal.ZERO) <= 0)) {
                throw new IllegalArgumentException("invalid sandbox sparkline");
            }
            return values;
        } catch (RuntimeException ex) {
            throw new BizException(503, "EXCHANGE_SANDBOX_MARKET_CONFIG_INVALID");
        }
    }

    private BigDecimal sandboxNumber(String key, String fallback) {
        try {
            BigDecimal value = new BigDecimal(property(key, fallback).trim());
            if (value.compareTo(BigDecimal.ZERO) < 0) throw new NumberFormatException("negative");
            return value;
        } catch (RuntimeException ex) {
            throw new BizException(503, "EXCHANGE_SANDBOX_MARKET_CONFIG_INVALID");
        }
    }

    private String property(String key, String fallback) {
        if (environment == null) return fallback;
        String value = environment.getProperty(key);
        return StringUtils.hasText(value) ? value : fallback;
    }

    private String sandboxRunId() {
        String runId = property("NEXION_ACCEPTANCE_RUN_ID", "").trim();
        if (!runId.matches("[A-Za-z0-9][A-Za-z0-9._-]{7,95}")) {
            throw new BizException(503, "EXCHANGE_SANDBOX_RUN_ID_REQUIRED");
        }
        return runId;
    }

    private void requireUser(Long userId) { if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED"); }

    private AppExchangeMapper.UserAttribution requireAttribution(Long userId) {
        AppExchangeMapper.UserAttribution row = mapper.userAttribution(userId);
        if (row == null || row.accountAgeMonths() == null || !StringUtils.hasText(row.cohort()))
            throw new BizException(409, "USER_EVENT_ATTRIBUTION_UNAVAILABLE");
        return row;
    }
    private String normalizePhase(String phase) {
        String value = StringUtils.hasText(phase) ? phase.trim().toUpperCase(Locale.ROOT) : "P1";
        if (value.matches("[1-6]")) value = "P" + value;
        return value.matches("P[1-6]") ? value : "P1";
    }

    private void recordUserAudit(Long userId,String exchangeNo,String key,Map<String,Object> detail,String path) {
        audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action("USER_EXCHANGE_MUTATION")
                .resourceType("EXCHANGE_ORDER").resourceId(exchangeNo).bizNo(exchangeNo).userId(userId)
                .actorId(userId).actorType("USER").actorUsername("user:" + userId).method("POST").path(path)
                .result("SUCCESS").riskLevel("HIGH").detail(linked("idempotencyKey", key.trim(), "state", detail)).build());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<Map<String, Object>> executeOnce(String scope,String key,Object request,Supplier<ApiResult<Map<String,Object>>> action) {
        return (ApiResult<Map<String,Object>>) (ApiResult) idempotency.executeRetained("APP:G2_" + scope,key,sha256(request instanceof NormalizedSwap swap ? swap.retainedFingerprint() : String.valueOf(request)),
                ApiResult.class,(Supplier) action);
    }
    private String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private Map<String,Object> linked(Object... values) {
        Map<String,Object> map = new LinkedHashMap<>();
        for (int i=0;i<values.length;i+=2) map.put(String.valueOf(values[i]),values[i+1]);
        return map;
    }

    public record SwapRequest(String direction,BigDecimal fromAmount,Boolean queueIfCapped) {}
    record NormalizedSwap(String fromAsset,BigDecimal fromAmount,boolean queueIfCapped) {
        String toAsset() {
            return "USDT".equals(fromAsset) ? "UVT" : "USDT";
        }

        BigDecimal toAmount(BigDecimal netUsdt, BigDecimal price) {
            return "USDT".equals(fromAsset) ? netUsdt.divide(price, 6, RoundingMode.DOWN) : netUsdt;
        }

        // Keep retained request hashes stable across the token rename; request validation accepts UVT only.
        String retainedFingerprint() {
            return "NormalizedSwap[fromAsset=" + ("UVT".equals(fromAsset) ? "NEX" : fromAsset)
                    + ", fromAmount=" + fromAmount + ", queueIfCapped=" + queueIfCapped + "]";
        }
    }
    private record ExternalAsset(String symbol,String name,String category) {}
    private record CachedMarketActivity(long loadedAtMillis, List<AppExchangeMapper.MarketPoint> points,
            BigDecimal volume24hUsdt) {}
}
