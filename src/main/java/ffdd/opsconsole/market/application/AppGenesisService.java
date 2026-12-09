package ffdd.opsconsole.market.application;

import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.content.facade.SupportPaymentAttributionFacade;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import ffdd.opsconsole.market.mapper.AppGenesisMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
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
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** G4 user boundary. Every displayed entitlement and every mutation is server authoritative. */
@Service
@RequiredArgsConstructor(onConstructor_=@org.springframework.beans.factory.annotation.Autowired)
public class AppGenesisService {
    private static final String KILL_KEY = "killswitch.genesis";
    private static final String LEGACY_KILL_KEY = "J.killswitch.genesis";
    private static final String KILL_REVISION_KEY = "emergency.killswitch.genesis.lastChange";
    private static final String DISCLOSURE_KEY = "disclosure.gate.genesis";
    private static final String EMISSION_GATE_KEY = "growth.phase.genesis_emissions_open";
    private static final String SALE_PREFIX = "market.genesis.ops.";
    private static final String SHOWCASE_ENABLED_KEY = SALE_PREFIX + "showcase_enabled";
    private static final String HOLDER_PREFIX = SALE_PREFIX + "holder.";

    private final AppGenesisMapper mapper;
    private final PlatformConfigFacade config;
    private final AdminIdempotencyService idempotency;
    private final EventOutboxService outbox;
    private final AuditLogService audit;
    private final Clock clock;
    private final GenesisCatalogService catalogService;
    private final Environment environment;

    /** Separate sandbox rail; production mapper is never reused for sandbox mutations. */
    private final Optional<AppMarketSandboxService> sandbox;
    private final SupportPaymentAttributionFacade paymentAttribution;

    /** Read-only/retained-command construction compatibility; successful production payments require attribution. */
    public AppGenesisService(AppGenesisMapper mapper,PlatformConfigFacade config,AdminIdempotencyService idempotency,
            EventOutboxService outbox,AuditLogService audit,Clock clock,GenesisCatalogService catalogService,
            Environment environment,Optional<AppMarketSandboxService> sandbox) {
        this(mapper,config,idempotency,outbox,audit,clock,catalogService,environment,sandbox,null);
    }

    public ApiResult<Map<String, Object>> state() {
        RuntimeMode mode = runtimeMode();
        boolean developmentPublicRead = environment != null
                && FundsSandboxProfileGuard.isStrictDevelopmentProfile(environment.getActiveProfiles());
        if (mode == RuntimeMode.SANDBOX && !developmentPublicRead) {
            return sandbox.isEmpty() ? ApiResult.ok(sandboxPublicState()) : sandbox.get().genesisState();
        }
        if (mode != RuntimeMode.PRODUCTION && !developmentPublicRead) {
            throw new BizException(503, "GENESIS_RUNTIME_PROFILE_UNSUPPORTED");
        }
        AppGenesisMapper.SeriesRow series = requireSeries();
        long sold = mapper.holdingCount(series.seriesCode());
        KillSwitchProjection killSwitch = killSwitchProjection();
        Map<String,Object> catalogState = catalogState();
        boolean catalogAvailable = Boolean.TRUE.equals(catalogState.get("catalogAvailable"));
        boolean marketEnabled = marketEnabled(killSwitch.enabled(), catalogState);
        SalePolicy salePolicy = salePolicy(series);
        Map<String,Object> result=linked(
                "series", seriesView(series, sold),
                "market", linked("enabled", marketEnabled, "restoreOwner", "J1", "internalP2POnly", true),
                "emission", linked("open", emissionOpen(), "owner", "H1", "dailyRatePct", nz(series.dailyEmissionRatePct())),
                "sale", salePolicy.publicView(clock.instant()),
                "listings", mapper.listings().stream().map(this::listingView).toList(),
                "transactions", mapper.transactions().stream().map(this::transactionView).toList(),
                "marketStats", statsView(),
                "showcaseEnabled", showcaseEnabled(),
                "serverCanonical", true,
                "halted", killSwitch.halted(),
                "revision", killSwitch.revision(),
                "source", killSwitch.source(), "sourceEnvironment", "PRODUCTION", "runId", "",
                "sources", List.of("nx_genesis_series", "nx_genesis_holding", "nx_genesis_order",
                        "nx_genesis_emission_batch", "nx_genesis_emission_item", "nx_wallet_ledger",
                        "nx_config_item:market.genesis.ops.*"));
        result.putAll(catalogState);
        result.put("serverCanonical", true);
        result.put("secondaryCommandProtocol", 2);
        result.put("sourceEnvironment", "PRODUCTION");
        result.put("runId", "");
        boolean tradeAvailable = marketEnabled && salePolicy.available() && catalogAvailable;
        result.put("tradeAvailable", tradeAvailable);
        if (!tradeAvailable) {
            String existingReason = String.valueOf(result.getOrDefault("tradeBlockedReason", ""));
            result.put("tradeBlockedReason", !salePolicy.available()
                    ? "GENESIS_SALE_POLICY_UNAVAILABLE"
                    : StringUtils.hasText(existingReason) ? existingReason : "GENESIS_MARKET_PAUSED");
        }
        return ApiResult.ok(result);
    }

    public ApiResult<Map<String, Object>> account(Long userId) {
        if (runtimeMode() == RuntimeMode.SANDBOX) {
            if (sandbox.isEmpty()) {
                requireSandboxReadSubject(userId);
                return ApiResult.ok(sandboxAccountState());
            }
            return sandbox.get().genesisAccount(userId);
        }
        requireGenesisSubject(userId);
        // BUG 174/#54: 持仓、订单历史、发行明细与钱包余额**不依赖** ACTIVE 系列存在。
        // 此前这里无条件 requireSeries(),没有系列时整个账号投影 503,App 订单页
        // 于是把「Genesis 未开放」升级成「订单目录同步失败」并把已经读到的订单清空
        // —— 用户无法判断订单历史到底读没读到。系列缺失只该让**市场/报价**相关字段
        // 降级为不可用,账号自己的事实照常下发。
        AppGenesisMapper.SeriesRow series = mapper.activeSeries();
        return ApiResult.ok(series == null ? accountViewWithoutSeries(userId) : accountView(userId, series));
    }

    public ApiResult<Map<String, Object>> accountWithoutHoldings(BigDecimal walletBalance) {
        var series = mapper.activeSeries();
        Map<String, Object> publicSeries = null;
        Map<String, Object> sale = null;
        Map<String, Object> eligibility = null;
        if (series != null) {
            Instant now = clock.instant();
            SalePolicy policy = salePolicy(series);
            publicSeries = seriesView(series, mapper.holdingCount(series.seriesCode()));
            sale = policy.publicView(now);
            String reason = "GENESIS_PRODUCTION_USER_REQUIRED";
            eligibility = linked("eligible", false, "reasons", List.of(reason), "ownedCount", 0,
                    "maxPerUser", policy.effectiveMaxPerUser(), "remainingCap", 0,
                    "minAccountAgeDays", policy.eligibilityEnabled() ? policy.minAccountAgeDays() : 0,
                    "accountAgeDays", 0, "halted", true, "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", "",
                    "reservedAllocation", null, "reservedAllocationUnit", "UVT", "priorityRank", null, "priorityTier", "NONE",
                    "qualificationReasonCodes", List.of(reason, "NO_ACTIVE_HOLDINGS"), "policyVersion", null,
                    "effectiveAt", null, "asOf", now.toString(), "serverTime", now.toString(), "status", "NOT_ELIGIBLE",
                    "provenance", linked("source", "nx_genesis_series", "environment", "PRODUCTION", "runId", ""));
        }
        return ApiResult.ok(linked("series", publicSeries, "holdings", List.of(), "emissions", List.of(),
                "emissionTotals", Map.of("paidUsdt", BigDecimal.ZERO, "pendingUsdt", BigDecimal.ZERO), "orders", List.of(),
                "walletBalanceUsdt", money(walletBalance), "marketEnabled", false,
                "emissionOpen", emissionOpen(), "sale", sale, "eligibility", eligibility, "serverCanonical", true,
                "sourceEnvironment", "PRODUCTION", "runId", ""));
    }

    public ApiResult<Map<String, Object>> eligibility(Long userId) {
        if (runtimeMode() == RuntimeMode.SANDBOX) {
            if (sandbox.isPresent()) return sandbox.get().genesisEligibility(userId);
            requireSandboxReadSubject(userId);
            return ApiResult.ok(sandboxEligibility());
        }
        requireGenesisSubject(userId);
        AppGenesisMapper.SeriesRow series = requireSeries();
        return ApiResult.ok(eligibilityView(userId, series, salePolicy(series), marketEnabled()));
    }

    /** Only an actor's exact command status is exposed; historical account snapshots stay private. */
    public ApiResult<Map<String, Object>> commandStatus(Long userId, String operation, String holdingNo,
                                                        String idempotencyKey, BigDecimal priceUsdt) {
        final String no = normalizeHoldingNo(holdingNo);
        final String key = requireIdempotencyKey(idempotencyKey);
        final String command = switch (String.valueOf(operation)) {
            case "list" -> "LIST:" + no;
            case "cancel" -> "CANCEL_LIST:" + no;
            case "buy" -> "SECONDARY_BUY:" + no;
            default -> throw new BizException(422, "GENESIS_COMMAND_OPERATION_INVALID");
        };
        // Before the quoted-buy contract, secondary buy fingerprinted only holdingNo.
        // Null price is allowed only for read-only lookup of those historical receipts.
        Object request = "cancel".equals(operation) || ("buy".equals(operation) && priceUsdt == null)
                ? no : expectedPurchasePrice(new BuyRequest(priceUsdt));
        if (runtimeMode() == RuntimeMode.SANDBOX && sandbox.isPresent()) {
            return sandbox.get().genesisCommandStatus(userId, operation, no, key, priceUsdt);
        }
        requireGenesisSubject(userId);
        CommandIdentity identity = commandIdentity(command, userId, request);
        return ApiResult.ok(linked("status", idempotency.recoveryStatus(identity.scope(), key, identity.hash()).name(),
                "secondaryCommandProtocol", 2));
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public ApiResult<Map<String, Object>> purchase(Long userId, String idempotencyKey, PurchaseRequest request) {
        if (runtimeMode() == RuntimeMode.SANDBOX && sandbox.isPresent()) return sandbox.get().genesisPurchase(userId, idempotencyKey, request);
        requireGenesisSubject(userId);
        final String requestKey = requireIdempotencyKey(idempotencyKey);
        int quantity = request == null || request.quantity() == null ? 0 : request.quantity();
        if (quantity < 1) throw new BizException(422, "GENESIS_QUANTITY_INVALID");
        if (request.expectedPriceUsdt() == null) {
            // Quantity-only requests can recover their exact historical success receipt.
            CommandIdentity legacy = commandIdentity("PRIMARY_PURCHASE", userId, quantity);
            var recovery = idempotency.recoveryResult(legacy.scope(), requestKey, legacy.hash(), ApiResult.class);
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.SUCCEEDED) return recovery.response();
        }
        BigDecimal expectedPrice = expectedPrimaryPurchasePrice(request.expectedPriceUsdt());
        return once("PRIMARY_PURCHASE", userId, requestKey, quantity + ":" + expectedPrice.toPlainString(),
                () -> purchaseInternal(userId, requestKey, quantity, expectedPrice));
    }

    private ApiResult<Map<String, Object>> purchaseInternal(Long userId, String idempotencyKey, int quantity,
                                                           BigDecimal expectedPrice) {
        if (!marketEnabled()) throw new BizException(409, "GENESIS_MARKET_PAUSED");
        AppGenesisMapper.SeriesRow series = mapper.lockActiveSeries();
        if (series == null) throw new BizException(409, "GENESIS_SERIES_UNAVAILABLE");
        SalePolicy salePolicy = salePolicy(series);
        requireEligibleUser(userId, series, salePolicy, quantity);
        long sold = mapper.lockHoldingCount(series.seriesCode());
        Integer totalSupply = series.totalSupply();
        if (totalSupply == null || totalSupply < 0) throw new BizException(503, "GENESIS_SERIES_INVALID");
        if (sold + quantity > (long) totalSupply) throw new BizException(409, "GENESIS_SOLD_OUT");
        BigDecimal unitPrice = catalogService == null
                ? salePolicy.purchasePrice(clock.instant(), money(series.priceUsdt()))
                : catalogService.priceForSold(sold);
        if (unitPrice.compareTo(expectedPrice) != 0) throw new BizException(409, "GENESIS_PRICE_CHANGED");
        if (mapper.updateSoldSupply(series.id(), sold + quantity) != 1) {
            throw new BizException(409, "GENESIS_SUPPLY_CONFLICT");
        }
        BigDecimal amount = money(unitPrice.multiply(BigDecimal.valueOf(quantity)));
        BigDecimal beforeBalance = requireWallet(userId);
        String orderNo = randomNo("G4P");
        var prepared = requirePaymentAttribution().prepare(userId, Source.GENESIS_PRIMARY, orderNo);
        paymentAttribution.beforeGenesisCash(prepared, List.of(userId), null);
        if (beforeBalance.compareTo(amount) < 0 || mapper.debitWallet(userId, amount) != 1) {
            throw new BizException(409, "GENESIS_WALLET_INSUFFICIENT");
        }
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        AppGenesisMapper.OrderWrite order = new AppGenesisMapper.OrderWrite(
                orderNo, idempotencyKey.trim(), userId, series.seriesCode(), quantity,
                unitPrice, amount, "PRIMARY", null, null, BigDecimal.ZERO, now);
        if (mapper.insertOrder(order) != 1) throw new BizException(409, "GENESIS_ORDER_CONFLICT");
        for (int i = 1; i <= quantity; i++) {
            String holdingNo = orderNo + "-" + String.format(Locale.ROOT, "%02d", i);
            if (mapper.insertHolding(new AppGenesisMapper.HoldingWrite(
                    holdingNo, userId, orderNo, series.seriesCode(), unitPrice, now)) != 1) {
                throw new BizException(409, "GENESIS_HOLDING_CONFLICT");
            }
        }
        BigDecimal balanceAfter = money(beforeBalance.subtract(amount));
        if (paymentAttribution.insertLedger(prepared, amount, balanceAfter,
                "G4 Genesis primary purchase") != 1) throw new BizException(409, "GENESIS_LEDGER_CONFLICT");
        paymentAttribution.record(prepared);
        AppGenesisMapper.UserPolicyRow policy = requirePolicy(userId);
        Map<String, Object> event = linked("orderNo", orderNo, "seriesCode", series.seriesCode(),
                "quantity", quantity, "unitPriceUsdt", unitPrice, "amountUsdt", amount,
                "walletBalanceUsdt", balanceAfter);
        String receiptId = publishUser("GENESIS_ORDER", orderNo, "genesis.purchased", policy, event);
        recordAudit("USER_GENESIS_PURCHASED", "GENESIS_ORDER", orderNo, userId, idempotencyKey,
                orderNo, "/api/genesis/purchase", event);
        Map<String, Object> response = accountView(userId, series);
        response.put("order", event);
        response.put("billNo", orderNo);
        response.put("receiptId", receiptId);
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> list(Long userId, String holdingNo, String idempotencyKey, ListingRequest request) {
        if (runtimeMode() == RuntimeMode.SANDBOX && sandbox.isPresent()) return sandbox.get().genesisList(userId, holdingNo, idempotencyKey, request);
        requireGenesisSubject(userId);
        final String requestKey = requireIdempotencyKey(idempotencyKey);
        String no = normalizeHoldingNo(holdingNo);
        BigDecimal price = request == null ? null : request.askPriceUsdt();
        if (price == null || price.signum() <= 0 || price.scale() > 6
                || price.compareTo(new BigDecimal("100000000")) > 0) {
            throw new BizException(422, "GENESIS_LISTING_PRICE_INVALID");
        }
        BigDecimal normalizedPrice = money(price);
        return once("LIST:" + no, userId, requestKey, normalizedPrice,
                () -> listInternal(userId, no, requestKey, normalizedPrice));
    }

    private ApiResult<Map<String, Object>> listInternal(Long userId, String holdingNo, String key, BigDecimal price) {
        if (!marketEnabled()) throw new BizException(409, "GENESIS_MARKET_PAUSED");
        if (mapper.lockActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        AppGenesisMapper.HoldingRow holding = requireHolding(holdingNo);
        if (!userId.equals(holding.userId())) throw new BizException(403, "GENESIS_HOLDING_OWNER_REQUIRED");
        AppGenesisMapper.SeriesRow series = requireSeries();
        requireEligibleLockedUser(userId, series, salePolicy(series), 0);
        if (!"ACTIVE".equals(holding.status()) || mapper.listHolding(holding.id(), userId, price, LocalDateTime.now(clock)) != 1) {
            throw new BizException(409, "GENESIS_HOLDING_NOT_LISTABLE");
        }
        AppGenesisMapper.UserPolicyRow policy = requirePolicy(userId);
        Map<String, Object> event = linked("holdingNo", holdingNo, "askPriceUsdt", price);
        String receipt = publishUser("GENESIS_HOLDING", holdingNo, "genesis.listed", policy, event);
        recordAudit("USER_GENESIS_LISTED", "GENESIS_HOLDING", holdingNo, userId, key,
                holdingNo + "-LIST", "/api/genesis/holdings/" + holdingNo + "/listing", event);
        Map<String, Object> response = accountView(userId, requireSeries());
        response.put("receiptId", receipt);
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> cancel(Long userId, String holdingNo, String idempotencyKey) {
        if (runtimeMode() == RuntimeMode.SANDBOX && sandbox.isPresent()) return sandbox.get().genesisCancel(userId, holdingNo, idempotencyKey);
        requireGenesisSubject(userId);
        final String requestKey = requireIdempotencyKey(idempotencyKey);
        String no = normalizeHoldingNo(holdingNo);
        return once("CANCEL_LIST:" + no, userId, requestKey, no,
                () -> cancelInternal(userId, no, requestKey));
    }

    private ApiResult<Map<String, Object>> cancelInternal(Long userId, String holdingNo, String key) {
        AppGenesisMapper.HoldingRow holding = requireHolding(holdingNo);
        if (!userId.equals(holding.userId())) throw new BizException(403, "GENESIS_HOLDING_OWNER_REQUIRED");
        if (mapper.cancelListing(holding.id(), userId) != 1) throw new BizException(409, "GENESIS_LISTING_NOT_ACTIVE");
        AppGenesisMapper.UserPolicyRow policy = requirePolicy(userId);
        Map<String, Object> event = linked("holdingNo", holdingNo, "status", "CANCELLED");
        String receipt = publishUser("GENESIS_HOLDING", holdingNo, "genesis.listing_cancelled", policy, event);
        recordAudit("USER_GENESIS_LISTING_CANCELLED", "GENESIS_HOLDING", holdingNo, userId, key,
                holdingNo + "-CANCEL", "/api/genesis/holdings/" + holdingNo + "/listing/cancel", event);
        Map<String, Object> response = accountView(userId, requireSeries());
        response.put("receiptId", receipt);
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> buyListing(Long userId, String holdingNo, String idempotencyKey, BuyRequest request) {
        BigDecimal expectedPrice = expectedPurchasePrice(request);
        if (runtimeMode() == RuntimeMode.SANDBOX && sandbox.isPresent()) return sandbox.get().genesisBuy(userId, holdingNo, idempotencyKey, request);
        requireGenesisSubject(userId);
        final String requestKey = requireIdempotencyKey(idempotencyKey);
        String no = normalizeHoldingNo(holdingNo);
        return once("SECONDARY_BUY:" + no, userId, requestKey, expectedPrice,
                () -> buyListingInternal(userId, no, requestKey, expectedPrice));
    }

    private ApiResult<Map<String, Object>> buyListingInternal(Long userId, String holdingNo, String key, BigDecimal expectedPrice) {
        if (!marketEnabled()) throw new BizException(409, "GENESIS_MARKET_PAUSED");
        AppGenesisMapper.HoldingRow route = mapper.routeHolding(holdingNo);
        if (route == null) throw new BizException(404, "GENESIS_HOLDING_NOT_FOUND");
        AppGenesisMapper.HoldingRow holding = route;
        if (!"LISTED".equals(holding.status()) || holding.listingPriceUsdt() == null) {
            throw new BizException(409, "GENESIS_LISTING_NOT_ACTIVE");
        }
        if (holding.listingPriceUsdt().compareTo(expectedPrice) != 0) {
            throw new BizException(409, "GENESIS_LISTING_PRICE_CHANGED");
        }
        if (userId.equals(holding.userId())) throw new BizException(409, "GENESIS_SELF_TRADE_FORBIDDEN");
        if (!Integer.valueOf(0).equals(mapper.userSandbox(holding.userId()))) {
            throw new BizException(403, "GENESIS_SELLER_ENVIRONMENT_MISMATCH");
        }
        AppGenesisMapper.SeriesRow series = mapper.lockActiveSeries();
        if (series == null || !series.seriesCode().equals(holding.seriesCode())) {
            throw new BizException(409, "GENESIS_SERIES_UNAVAILABLE");
        }
        var parties = java.util.stream.Stream.of(userId, holding.userId()).sorted().toList();
        for (Long party : parties) if (mapper.lockActiveUser(party) == null) throw new BizException(404, "USER_NOT_FOUND");
        requireEligibleLockedUser(userId, series, salePolicy(series), 1);
        var balances = new java.util.LinkedHashMap<Long,BigDecimal>();
        for (Long party : parties) balances.put(party, requireWallet(party));
        holding = requireHolding(holdingNo);
        if (!java.util.Objects.equals(route.id(), holding.id()) || !java.util.Objects.equals(route.userId(), holding.userId())
                || !java.util.Objects.equals(route.orderNo(), holding.orderNo()) || !java.util.Objects.equals(route.seriesCode(), holding.seriesCode())
                || !"LISTED".equals(holding.status()) || holding.listingPriceUsdt() == null
                || holding.listingPriceUsdt().compareTo(expectedPrice) != 0) {
            throw new BizException(409, "GENESIS_LISTING_CONFLICT");
        }
        BigDecimal price = money(holding.listingPriceUsdt());
        BigDecimal royalty = price.multiply(BigDecimal.valueOf(series.royaltyBps()))
                .divide(BigDecimal.valueOf(10_000), 6, RoundingMode.HALF_UP);
        BigDecimal sellerNet = money(price.subtract(royalty));
        BigDecimal buyerBefore = balances.get(userId);
        BigDecimal sellerBefore = balances.get(holding.userId());
        String orderNo = randomNo("G4S");
        var prepared = requirePaymentAttribution().prepare(userId, Source.GENESIS_SECONDARY, orderNo);
        paymentAttribution.beforeGenesisCash(prepared, parties, holdingNo);
        if (buyerBefore.compareTo(price) < 0 || mapper.debitWallet(userId, price) != 1) {
            throw new BizException(409, "GENESIS_WALLET_INSUFFICIENT");
        }
        if (mapper.creditWallet(holding.userId(), sellerNet) != 1) throw new BizException(409, "GENESIS_SELLER_WALLET_CONFLICT");
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        if (mapper.insertOrder(new AppGenesisMapper.OrderWrite(orderNo, key.trim(), userId, series.seriesCode(),
                1, price, price, "SECONDARY", holding.userId(), holdingNo, royalty, now)) != 1) {
            throw new BizException(409, "GENESIS_ORDER_CONFLICT");
        }
        if (mapper.transferHolding(holding.id(), holding.userId(), userId, orderNo, price, now) != 1) {
            throw new BizException(409, "GENESIS_LISTING_CONFLICT");
        }
        BigDecimal buyerAfter = money(buyerBefore.subtract(price));
        BigDecimal sellerAfter = money(sellerBefore.add(sellerNet));
        if (paymentAttribution.insertLedger(prepared, price, buyerAfter, "G4 internal P2P purchase") != 1
                || mapper.insertLedger(new AppGenesisMapper.LedgerWrite(holding.userId(), orderNo + "-SELL",
                "GENESIS_SECONDARY_SELL", "IN", sellerNet, sellerAfter,
                "G4 internal P2P sale net of royalty")) != 1) {
            throw new BizException(409, "GENESIS_LEDGER_CONFLICT");
        }
        paymentAttribution.record(prepared);
        AppGenesisMapper.UserPolicyRow buyerPolicy = requirePolicy(userId);
        Map<String, Object> event = linked("orderNo", orderNo, "holdingNo", holdingNo,
                "priceUsdt", price,
                "royaltyUsdt", royalty, "sellerNetUsdt", sellerNet);
        Map<String, Object> outboxEvent = new java.util.LinkedHashMap<>(event);
        outboxEvent.put("buyerUserId", userId);
        outboxEvent.put("sellerUserId", holding.userId());
        String receipt = publishUser("GENESIS_ORDER", orderNo, "genesis.secondary_traded", buyerPolicy, outboxEvent);
        recordAudit("USER_GENESIS_SECONDARY_PURCHASED", "GENESIS_ORDER", orderNo, userId, key,
                orderNo, "/api/genesis/listings/" + holdingNo + "/buy", event);
        Map<String, Object> response = accountView(userId, series);
        response.put("trade", event);
        response.put("receiptId", receipt);
        return ApiResult.ok(response);
    }

    private SupportPaymentAttributionFacade requirePaymentAttribution() {
        if (paymentAttribution == null) throw new BizException(503, "GENESIS_PAYMENT_CAPTURE_UNAVAILABLE");
        return paymentAttribution;
    }

    private Map<String, Object> accountView(Long userId, AppGenesisMapper.SeriesRow series) {
        SalePolicy policy = salePolicy(series);
        boolean marketEnabled = marketEnabled();
        return linked("series", seriesView(series, mapper.holdingCount(series.seriesCode())),
                "holdings", mapper.holdings(userId).stream().map(this::holdingView).toList(),
                "emissions", mapper.emissions(userId).stream().map(this::emissionView).toList(),
                "emissionTotals", mapper.emissionTotals(userId),
                "orders", mapper.userTransactions(userId).stream().map(this::transactionView).toList(),
                "walletBalanceUsdt", money(mapper.wallet(userId)), "marketEnabled", marketEnabled,
                "emissionOpen", emissionOpen(), "sale", policy.publicView(clock.instant()),
                "eligibility", eligibilityView(userId, series, policy, marketEnabled), "serverCanonical", true,
                "sourceEnvironment", "PRODUCTION", "runId", "");
    }

    /**
     * 没有 ACTIVE 系列时的账号投影:账号自己的事实(持仓/订单/发行/钱包)照常下发,
     * 只有依赖系列的市场与报价字段降级为「未开放」。契约形状与 {@link #accountView}
     * 完全一致(同键、同类型),App 侧无需分支解析。
     */
    private Map<String, Object> accountViewWithoutSeries(Long userId) {
        return linked("series", null,
                "holdings", mapper.holdings(userId).stream().map(this::holdingView).toList(),
                "emissions", mapper.emissions(userId).stream().map(this::emissionView).toList(),
                "emissionTotals", mapper.emissionTotals(userId),
                "orders", mapper.userTransactions(userId).stream().map(this::transactionView).toList(),
                "walletBalanceUsdt", money(mapper.wallet(userId)), "marketEnabled", false,
                "emissionOpen", emissionOpen(), "sale", null, "eligibility", null, "serverCanonical", true,
                "sourceEnvironment", "PRODUCTION", "runId", "");
    }

    private Map<String, Object> seriesView(AppGenesisMapper.SeriesRow series, long sold) {
        long total = Math.max(0, series.totalSupply() == null ? 0 : series.totalSupply());
        return linked("seriesCode", series.seriesCode(), "name", series.name(), "totalSupply", total,
                "soldSupply", sold, "remainingSupply", Math.max(0, total - sold),
                "priceUsdt", money(series.priceUsdt()),
                "royaltyPct", BigDecimal.valueOf(series.royaltyBps() == null ? 0 : series.royaltyBps())
                        .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP),
                "dailyEmissionRatePct", nz(series.dailyEmissionRatePct()));
    }

    private Map<String, Object> statsView() {
        AppGenesisMapper.SecondaryStatsRow stats = mapper.secondaryStats();
        if (stats == null) {
            return linked("floorUsdt", null, "volume24hUsdt", null, "owners", null,
                    "floorDeltaPct", null, "lastSaleUsdt", null);
        }
        BigDecimal floor = stats.floorUsdt();
        BigDecimal prior = stats.floor7dUsdt();
        BigDecimal delta = floor == null || prior == null || prior.signum() == 0
                ? null : floor.subtract(prior).multiply(BigDecimal.valueOf(100))
                        .divide(prior, 4, RoundingMode.HALF_UP);
        return linked("floorUsdt", floor == null ? null : money(floor),
                "volume24hUsdt", stats.volume24hUsdt() == null ? null : money(stats.volume24hUsdt()),
                "owners", stats.owners(), "floorDeltaPct", delta,
                "lastSaleUsdt", stats.lastSaleUsdt() == null ? null : money(stats.lastSaleUsdt()));
    }

    private Map<String,Object> holdingView(AppGenesisMapper.HoldingRow row) {
        return linked("holdingNo",row.holdingNo(),"seriesCode",row.seriesCode(),
                "acquiredPriceUsdt",money(row.acquiredPriceUsdt()),"status",row.status(),
                "listingPriceUsdt",row.listingPriceUsdt()==null?null:money(row.listingPriceUsdt()),
                "acquiredAt",apiTime(row.acquiredAt()),"listedAt",apiTime(row.listedAt()));
    }

    private Map<String,Object> listingView(AppGenesisMapper.ListingRow row) {
        return linked("holdingNo",row.holdingNo(),"seriesCode",row.seriesCode(),
                "askPriceUsdt",money(row.askPriceUsdt()),"listedAt",apiTime(row.listedAt()),"seller",row.seller());
    }

    private Map<String,Object> transactionView(AppGenesisMapper.TransactionRow row) {
        return linked("orderNo",row.orderNo(),"orderType",row.orderType(),"quantity",row.quantity(),
                "unitPriceUsdt",money(row.unitPriceUsdt()),"amountUsdt",money(row.amountUsdt()),
                "royaltyUsdt",money(row.royaltyUsdt()),"completedAt",apiTime(row.completedAt()));
    }

    private Map<String,Object> emissionView(AppGenesisMapper.EmissionRow row) {
        return linked("batchNo",row.batchNo(),"holdingNo",row.holdingNo(),"amountUsdt",money(row.amountUsdt()),
                "status",row.status(),"paidAt",apiTime(row.paidAt()));
    }

    private String apiTime(LocalDateTime value) {
        return value == null ? null : value.atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toString();
    }

    private void requireEligibleUser(Long userId, AppGenesisMapper.SeriesRow series, SalePolicy salePolicy,
                                     int acquiringQuantity) {
        if (!salePolicy.available()) throw new BizException(503, "GENESIS_SALE_POLICY_UNAVAILABLE");
        if (mapper.lockActiveUser(userId) == null) throw new BizException(404, "USER_NOT_FOUND");
        requireEligibleLockedUser(userId,series,salePolicy,acquiringQuantity);
    }
    private void requireEligibleLockedUser(Long userId, AppGenesisMapper.SeriesRow series, SalePolicy salePolicy,
                                     int acquiringQuantity) {
        if (!salePolicy.available()) throw new BizException(503, "GENESIS_SALE_POLICY_UNAVAILABLE");
        AppGenesisMapper.UserPolicyRow policy = requirePolicy(userId);
        int ageDays = policy.accountAgeDays() == null ? 0 : Math.max(0, policy.accountAgeDays());
        if (salePolicy.eligibilityEnabled() && ageDays < salePolicy.minAccountAgeDays()) {
            throw new BizException(403, "GENESIS_ACCOUNT_AGE_REQUIRED");
        }
        if (policy.countryCode() == null || policy.countryCode().length() != 2
                || (acquiringQuantity > 0 && "--".equals(policy.countryCode()))) {
            throw new BizException(403, "GENESIS_COUNTRY_REQUIRED");
        }
        if (mapper.geoBlocked(policy.countryCode()) > 0) throw new BizException(403, "GENESIS_GEO_BLOCKED");
        if (acquiringQuantity > 0) {
            salePolicy.requireSaleOpen(clock.instant());
            long owned = mapper.userHoldingCount(userId, series.seriesCode());
            if (owned + acquiringQuantity > salePolicy.effectiveMaxPerUser()) {
                throw new BizException(409, "GENESIS_USER_CAP_REACHED");
            }
        }
    }

    private Map<String, Object> eligibilityView(Long userId, AppGenesisMapper.SeriesRow series, SalePolicy policy,
                                                boolean marketEnabled) {
        AppGenesisMapper.UserPolicyRow user = requirePolicy(userId);
        long owned = mapper.userHoldingCount(userId, series.seriesCode());
        List<String> reasons = new java.util.ArrayList<>();
        int ageDays = user.accountAgeDays() == null ? 0 : Math.max(0, user.accountAgeDays());
        if (!policy.available()) reasons.add("SALE_POLICY_UNAVAILABLE");
        if (policy.eligibilityEnabled() && ageDays < policy.minAccountAgeDays()) reasons.add("ACCOUNT_AGE_REQUIRED");
        if (user.countryCode() == null || user.countryCode().length() != 2 || "--".equals(user.countryCode())) {
            reasons.add("COUNTRY_REQUIRED");
        }
        else if (mapper.geoBlocked(user.countryCode()) > 0) reasons.add("GEO_BLOCKED");
        if (!policy.saleOpen(clock.instant())) reasons.add("PRESALE_NOT_OPEN");
        int max = policy.effectiveMaxPerUser();
        if (owned >= max) reasons.add("USER_CAP_REACHED");
        if (!marketEnabled) reasons.add("MARKET_DISABLED");
        Map<String, Object> result = linked("eligible", reasons.isEmpty() && marketEnabled, "reasons", reasons,
                "ownedCount", owned, "maxPerUser", max,
                "remainingCap", Math.max(0L, (long) max - owned),
                "minAccountAgeDays", policy.eligibilityEnabled() ? policy.minAccountAgeDays() : 0,
                "accountAgeDays", ageDays, "halted", !marketEnabled,
                "serverCanonical", true, "sourceEnvironment", "PRODUCTION", "runId", "");
        result.putAll(holderProjection(userId, series.seriesCode(), owned, reasons));
        return result;
    }

    /**
     * Holder facts are a projection of the same holding/eligibility tables used by
     * the purchase gate. The app must never calculate an allocation or rank locally.
     */
    private Map<String, Object> holderProjection(Long userId, String seriesCode, long owned, List<String> baseReasons) {
        Instant now = clock.instant();
        List<String> qualificationCodes = new java.util.ArrayList<>(baseReasons);
        if (owned > 0) qualificationCodes.add("HOLDINGS_CONFIRMED");
        else qualificationCodes.add("NO_ACTIVE_HOLDINGS");
        Map<String, Object> result = linked(
                "reservedAllocation", null, "reservedAllocationUnit", "UVT",
                "priorityRank", null, "priorityTier", "NONE",
                "qualificationReasonCodes", qualificationCodes,
                "policyVersion", null, "effectiveAt", null, "asOf", now.toString(),
                "serverTime", now.toString(), "status", "CONFIG_UNAVAILABLE",
                "provenance", linked("source", "nx_genesis_holding+nx_config_item",
                        "environment", "PRODUCTION", "runId", ""));
        try {
            BigDecimal perHolding = requiredHolderDecimal("allocationNexPerHolding");
            int top1 = requiredHolderInteger("priorityTop1Percent");
            int top3 = requiredHolderInteger("priorityTop3Percent");
            int top5 = requiredHolderInteger("priorityTop5Percent");
            String version = requiredHolderText("policyVersion");
            Instant effectiveAt = Instant.parse(requiredHolderText("effectiveAt"));
            if (perHolding.signum() <= 0 || top1 <= 0 || top1 > top3 || top3 > top5 || top5 > 100) {
                throw new IllegalArgumentException("holder policy bounds");
            }
            qualificationCodes.add(effectiveAt.isAfter(now) ? "POLICY_NOT_EFFECTIVE" : "POLICY_CONFIRMED");
            Integer rank = mapper.currentPriorityRank(userId, seriesCode);
            long holderCount = Math.max(0L, mapper.activeHolderCount(seriesCode));
            String tier = priorityTier(rank, holderCount, top1, top3, top5);
            String status = effectiveAt.isAfter(now) ? "NOT_EFFECTIVE"
                    : baseReasons.isEmpty() && owned > 0 ? "READY" : "NOT_ELIGIBLE";
            result.put("reservedAllocation", nexQuantity(perHolding.multiply(BigDecimal.valueOf(owned))));
            result.put("priorityRank", rank == null || rank < 1 ? null : rank);
            result.put("priorityTier", tier);
            result.put("policyVersion", version);
            result.put("effectiveAt", effectiveAt.toString());
            result.put("status", status);
        } catch (RuntimeException ignored) {
            // Missing/withdrawn/malformed operator config is explicit, never a local fallback.
        }
        return result;
    }

    private String priorityTier(Integer rank, long holderCount, int top1, int top3, int top5) {
        if (rank == null || rank < 1 || holderCount <= 0) return "NONE";
        long one = Math.max(1L, (holderCount * top1 + 99L) / 100L);
        long three = Math.max(one, (holderCount * top3 + 99L) / 100L);
        long five = Math.max(three, (holderCount * top5 + 99L) / 100L);
        if (rank <= one) return "TOP_1";
        if (rank <= three) return "TOP_3";
        if (rank <= five) return "TOP_5";
        return "STANDARD";
    }

    private BigDecimal requiredHolderDecimal(String key) {
        return config.activeValue(HOLDER_PREFIX + key).map(raw -> new BigDecimal(raw.trim())).orElseThrow();
    }

    private int requiredHolderInteger(String key) {
        return config.activeValue(HOLDER_PREFIX + key).map(raw -> Integer.parseInt(raw.trim())).orElseThrow();
    }

    private String requiredHolderText(String key) {
        return config.activeValue(HOLDER_PREFIX + key).filter(StringUtils::hasText).map(String::trim).orElseThrow();
    }

    /** UVT allocation is a user-facing token quantity; the public contract uses two decimals. */
    private BigDecimal nexQuantity(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private SalePolicy salePolicy(AppGenesisMapper.SeriesRow series) {
        try {
            boolean eligibilityEnabled = requiredConfigBoolean("eligibility.enabled");
            int eligibilityMax = requiredConfigInteger("eligibility.maxPerUser");
            int minAccountAgeDays = requiredConfigInteger("eligibility.minAccountAgeDays");
            boolean presaleEnabled = requiredConfigBoolean("presale.enabled");
            boolean showCountdown = requiredConfigBoolean("presale.showCountdown");
            BigDecimal presalePrice = requiredConfigDecimal("presale.unitPrice");
            int presaleMax = requiredConfigInteger("presale.maxPerUser");
            Instant startAt = configInstant("presale.startAt");
            Instant endAt = configInstant("presale.endAt");
            if (eligibilityMax < 0 || minAccountAgeDays < 0 || presaleMax < 0 || presalePrice.signum() <= 0) {
                throw new IllegalArgumentException();
            }
            if (presaleEnabled && (startAt == null || endAt == null || !startAt.isBefore(endAt))) {
                throw new IllegalArgumentException();
            }
            return new SalePolicy(true, eligibilityEnabled, eligibilityMax, minAccountAgeDays,
                    presaleEnabled, showCountdown, money(presalePrice), presaleMax, startAt, endAt);
        } catch (RuntimeException ex) {
            return new SalePolicy(false, true, 0, 0, false, false,
                    money(series.priceUsdt()), 0, null, null);
        }
    }

    private boolean requiredConfigBoolean(String key) {
        return config.activeValue(SALE_PREFIX + key).map(raw -> {
            if ("true".equalsIgnoreCase(raw.trim())) return true;
            if ("false".equalsIgnoreCase(raw.trim())) return false;
            throw new IllegalArgumentException();
        }).orElseThrow();
    }

    private int requiredConfigInteger(String key) {
        return config.activeValue(SALE_PREFIX + key).map(raw -> Integer.parseInt(raw.trim())).orElseThrow();
    }

    private BigDecimal requiredConfigDecimal(String key) {
        return config.activeValue(SALE_PREFIX + key).map(raw -> new BigDecimal(raw.trim())).orElseThrow();
    }

    private Instant configInstant(String key) {
        return config.activeValue(SALE_PREFIX + key).map(raw -> Instant.parse(raw.trim())).orElse(null);
    }

    private AppGenesisMapper.UserPolicyRow requirePolicy(Long userId) {
        AppGenesisMapper.UserPolicyRow row = mapper.userPolicy(userId);
        if (row == null) throw new BizException(404, "USER_NOT_FOUND");
        return row;
    }

    private AppGenesisMapper.SeriesRow requireSeries() {
        AppGenesisMapper.SeriesRow row = mapper.activeSeries();
        if (row == null) throw new BizException(503, "GENESIS_SERIES_UNAVAILABLE");
        return row;
    }

    private AppGenesisMapper.HoldingRow requireHolding(String holdingNo) {
        AppGenesisMapper.HoldingRow row = mapper.lockHolding(holdingNo);
        if (row == null) throw new BizException(404, "GENESIS_HOLDING_NOT_FOUND");
        return row;
    }

    private BigDecimal requireWallet(Long userId) {
        BigDecimal balance = mapper.lockWallet(userId);
        if (balance == null) throw new BizException(409, "GENESIS_WALLET_NOT_FOUND");
        return money(balance);
    }

    private boolean marketEnabled() {
        return marketEnabled(killSwitchProjection().enabled(), catalogState());
    }

    private Map<String, Object> catalogState() {
        return catalogService == null ? Map.of() : catalogService.publicState();
    }

    private boolean marketEnabled(boolean killSwitchEnabled, Map<String, Object> catalogState) {
        boolean disclosure = config.activeValue(DISCLOSURE_KEY).map(this::switchOn).orElse(false);
        // Use the validated catalog for both read projections and command admission.
        // The raw switch alone can remain open while tier validation has closed trading.
        return Boolean.TRUE.equals(catalogState.get("catalogAvailable"))
                && "open".equals(catalogState.get("marketOpenState")) && !disclosure && killSwitchEnabled;
    }

    private KillSwitchProjection killSwitchProjection() {
        String primary = mapper.controlValue(KILL_KEY);
        String legacy = mapper.controlValue(LEGACY_KILL_KEY);
        boolean enabled = KillSwitchState.enabled(
                java.util.Optional.ofNullable(primary), java.util.Optional.ofNullable(legacy));
        String revision = mapper.controlValue(KILL_REVISION_KEY);
        return new KillSwitchProjection(!enabled,
                StringUtils.hasText(revision) ? revision.trim() : "default",
                "nx_emergency_control_setting:" + KILL_KEY, enabled);
    }

    private boolean emissionOpen() {
        return config.activeValue(EMISSION_GATE_KEY).map(this::switchOn).orElse(false);
    }

    private boolean switchOn(String value) {
        return value != null && List.of("1", "true", "on", "enabled", "open")
                .contains(value.trim().toLowerCase(Locale.ROOT));
    }

    private String publishUser(String aggregateType, String aggregateId, String eventType,
                               AppGenesisMapper.UserPolicyRow policy, Map<String, Object> payload) {
        return outbox.publishUserEvent(aggregateType, aggregateId, eventType, policy.userId(),
                normalizePhase(policy.phase()), policy.accountAgeMonths(), policy.cohort(), payload);
    }

    private void recordAudit(String action, String resourceType, String resourceId, Long userId,
                             String idempotencyKey, String bizNo, String path, Map<String, Object> detail) {
        audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder()
                .action(action).resourceType(resourceType).resourceId(resourceId).bizNo(bizNo)
                .userId(userId).actorId(userId).actorType("USER").actorUsername("user:" + userId)
                .method("POST").path(path).result("SUCCESS").riskLevel("HIGH")
                .detail(linked("idempotencyKey", idempotencyKey.trim(), "state", detail)).build());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ApiResult<Map<String, Object>> once(String operation, Long userId, String key, Object request,
                                                 Supplier<ApiResult<Map<String, Object>>> action) {
        CommandIdentity identity = commandIdentity(operation, userId, request);
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotency.executeRetained(
                identity.scope(), key, identity.hash(),
                ApiResult.class, (Supplier) action);
    }

    private record CommandIdentity(String scope, String hash) { }

    private CommandIdentity commandIdentity(String operation, Long userId, Object request) {
        String scope = "APP:G4_GENESIS_" + operation + ":USER:" + userId;
        // Existing valid scopes and fingerprints must stay byte-compatible with retained receipts.
        if (scope.length() <= 96) return new CommandIdentity(scope, sha256(String.valueOf(request)));
        // Oversize scopes have never been accepted by the shared guard. Bind the complete
        // holding into the fingerprint while shortening only this formerly invalid namespace.
        int delimiter = operation.indexOf(':');
        String kind = delimiter < 0 ? operation : operation.substring(0, delimiter);
        String holding = delimiter < 0 ? "" : operation.substring(delimiter + 1);
        return new CommandIdentity("APP:G4_GENESIS_" + kind + ":H:" + sha256(holding).substring(0, 32)
                + ":USER:" + userId, sha256(operation + "|" + request));
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void requireGenesisSubject(Long userId) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        RuntimeMode mode = runtimeMode();
        if (mode == RuntimeMode.SANDBOX) {
            if (!Integer.valueOf(1).equals(mapper.userSandbox(userId))) {
                throw new BizException(403, "GENESIS_SANDBOX_USER_REQUIRED");
            }
            // There are no Genesis sandbox tables. Never let an isolated user
            // read or mutate the production wallet/holding/order rail.
            throw new BizException(503, "GENESIS_SANDBOX_ISOLATED_TABLE_UNAVAILABLE");
        }
        if (mode != RuntimeMode.PRODUCTION) throw new BizException(503, "GENESIS_RUNTIME_PROFILE_UNSUPPORTED");
        if (!Integer.valueOf(0).equals(mapper.userSandbox(userId))) {
            throw new BizException(403, "GENESIS_PRODUCTION_USER_REQUIRED");
        }
    }

    private void requireSandboxReadSubject(Long userId) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        if (!Integer.valueOf(1).equals(mapper.userSandbox(userId))) {
            throw new BizException(403, "GENESIS_SANDBOX_USER_REQUIRED");
        }
        sandboxRunId();
    }

    /**
     * The local acceptance runtime intentionally has no Genesis wallet or
     * holding rail.  Reads still return a complete server-owned projection so
     * the App can render an honest HOLD state without inventing local catalog,
     * market or eligibility facts.  Mutations remain fail-closed above.
     */
    private Map<String, Object> sandboxPublicState() {
        String runId = sandboxRunId();
        return linked(
                "series", sandboxSeries(),
                "market", linked("enabled", false, "restoreOwner", "J1", "internalP2POnly", true),
                "emission", linked("open", false, "owner", "H1", "dailyRatePct", BigDecimal.ZERO),
                "sale", sandboxSale(),
                "listings", List.of(), "transactions", List.of(),
                "marketStats", linked("floorUsdt", null, "volume24hUsdt", null,
                        "owners", null, "floorDeltaPct", null, "lastSaleUsdt", null),
                "serverCanonical", true, "halted", true,
                "revision", "sandbox:" + runId,
                "source", "mock:server-genesis-sandbox-hold",
                "sourceEnvironment", "SANDBOX", "runId", runId,
                "sources", List.of("server-sandbox-run:" + runId),
                "tiers", List.of(), "tiersVersion", 1L,
                "marketOpenState", "closed", "marketOpenStateVersion", 1L,
                "closedNoticeKey", "GENESIS_SANDBOX_HOLD",
                "showcaseEnabled", false,
                "catalogAvailable", false, "tradeAvailable", false,
                "tradeBlockedReason", "GENESIS_SANDBOX_HOLD");
    }

    private boolean showcaseEnabled() {
        return Optional.ofNullable(config.activeValue(SHOWCASE_ENABLED_KEY)).orElse(Optional.empty())
                .map(String::trim)
                .map("true"::equalsIgnoreCase)
                .orElse(false);
    }

    private Map<String, Object> sandboxAccountState() {
        String runId = sandboxRunId();
        return linked("series", sandboxSeries(), "holdings", List.of(), "emissions", List.of(),
                "walletBalanceUsdt", BigDecimal.ZERO, "marketEnabled", false,
                "emissionOpen", false, "sale", sandboxSale(),
                "eligibility", sandboxEligibility(), "serverCanonical", true,
                "source", "mock:server-genesis-sandbox-hold",
                "sourceEnvironment", "SANDBOX", "runId", runId);
    }

    private Map<String, Object> sandboxEligibility() {
        String runId = sandboxRunId();
        return linked("eligible", false, "reasons", List.of("SANDBOX_HOLD"),
                "ownedCount", 0L, "maxPerUser", 0, "remainingCap", 0L,
                "minAccountAgeDays", 0, "accountAgeDays", 0,
                "halted", true, "serverCanonical", true,
                "sourceEnvironment", "SANDBOX", "runId", runId);
    }

    private Map<String, Object> sandboxSeries() {
        return linked("seriesCode", "GENESIS-SANDBOX-HOLD", "name", "Genesis Sandbox (HOLD)",
                "totalSupply", 0L, "soldSupply", 0L, "remainingSupply", 0L,
                "priceUsdt", BigDecimal.ONE.setScale(6), "royaltyPct", BigDecimal.ZERO,
                "dailyEmissionRatePct", BigDecimal.ZERO);
    }

    private Map<String, Object> sandboxSale() {
        return new SalePolicy(false, true, 0, 0, false, false,
                BigDecimal.ONE.setScale(6), 0, null, null).publicView(clock.instant());
    }

    private String sandboxRunId() {
        String runId = environment == null ? "" : environment.getProperty("NEXION_ACCEPTANCE_RUN_ID", "").trim();
        if (!runId.matches("[A-Za-z0-9][A-Za-z0-9._-]{7,95}")) {
            throw new BizException(503, "GENESIS_SANDBOX_RUN_ID_REQUIRED");
        }
        return runId;
    }

    private void requireProductionRuntime() {
        RuntimeMode mode = runtimeMode();
        if (mode == RuntimeMode.SANDBOX) {
            throw new BizException(503, "GENESIS_SANDBOX_ISOLATED_TABLE_UNAVAILABLE");
        }
        if (mode != RuntimeMode.PRODUCTION) {
            throw new BizException(503, "GENESIS_RUNTIME_PROFILE_UNSUPPORTED");
        }
    }

    private RuntimeMode runtimeMode() {
        String[] profiles = environment == null ? new String[0] : environment.getActiveProfiles();
        if (FundsSandboxProfileGuard.isStrictTestProfile(profiles)) return RuntimeMode.SANDBOX;
        if (FundsSandboxProfileGuard.isStrictDevelopmentProfile(profiles)) return RuntimeMode.PRODUCTION;
        if (profiles == null || profiles.length == 0
                || (profiles.length == 1 && "prod".equals(profiles[0]))) {
            return RuntimeMode.PRODUCTION;
        }
        return RuntimeMode.UNKNOWN;
    }

    private enum RuntimeMode { PRODUCTION, SANDBOX, UNKNOWN }

    private String requireIdempotencyKey(String value) {
        if (!StringUtils.hasText(value) || value.trim().length() > 200) {
            throw new BizException(422, "GENESIS_IDEMPOTENCY_KEY_REQUIRED");
        }
        return value.trim();
    }

    private String normalizeHoldingNo(String value) {
        if (!StringUtils.hasText(value) || !value.trim().matches("[A-Za-z0-9-]{3,128}")) {
            throw new BizException(422, "GENESIS_HOLDING_NO_INVALID");
        }
        return value.trim();
    }

    private String normalizePhase(String value) {
        String phase = StringUtils.hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : "P1";
        if (phase.matches("[1-6]")) phase = "P" + phase;
        return phase.matches("P[1-6]") ? phase : "P1";
    }

    private String randomNo(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
    }

    private BigDecimal money(BigDecimal value) {
        return nz(value).setScale(6, RoundingMode.HALF_UP);
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    private record SalePolicy(boolean available, boolean eligibilityEnabled, int eligibilityMaxPerUser,
                              int minAccountAgeDays, boolean presaleEnabled, boolean showCountdown,
                              BigDecimal presaleUnitPrice, int presaleMaxPerUser,
                              Instant presaleStartAt, Instant presaleEndAt) {
        int effectiveMaxPerUser() {
            if (!available) return 0;
            int eligibilityMax = eligibilityEnabled ? eligibilityMaxPerUser : Integer.MAX_VALUE;
            return presaleEnabled ? Math.min(eligibilityMax, presaleMaxPerUser) : eligibilityMax;
        }

        boolean saleOpen(Instant now) {
            if (!available) return false;
            return !presaleEnabled || (presaleStartAt != null && presaleEndAt != null
                    && !now.isBefore(presaleStartAt) && now.isBefore(presaleEndAt));
        }

        void requireSaleOpen(Instant now) {
            if (!saleOpen(now)) throw new BizException(409, "GENESIS_PRESALE_NOT_OPEN");
        }

        BigDecimal purchasePrice(Instant now, BigDecimal regularUnitPrice) {
            requireSaleOpen(now);
            return presaleEnabled ? presaleUnitPrice : regularUnitPrice;
        }

        Map<String, Object> publicView(Instant now) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("eligibilityEnabled", eligibilityEnabled);
            view.put("available", available);
            view.put("maxPerUser", effectiveMaxPerUser());
            view.put("minAccountAgeDays", eligibilityEnabled ? minAccountAgeDays : 0);
            view.put("presaleEnabled", presaleEnabled);
            view.put("showCountdown", presaleEnabled && showCountdown);
            view.put("unitPriceUsdt", presaleUnitPrice);
            view.put("startAt", presaleStartAt);
            view.put("endAt", presaleEndAt);
            view.put("open", saleOpen(now));
            view.put("serverCanonical", true);
            return view;
        }
    }

    private record KillSwitchProjection(boolean halted, String revision, String source, boolean enabled) { }

    public record PurchaseRequest(Integer quantity, BigDecimal expectedPriceUsdt) {
        public PurchaseRequest(Integer quantity) {
            this(quantity, null);
        }
    }
    public record ListingRequest(BigDecimal askPriceUsdt) {}
    public record BuyRequest(BigDecimal expectedPriceUsdt) {}

    static BigDecimal expectedPrimaryPurchasePrice(BigDecimal price) {
        return expectedPurchasePrice(price, GenesisCatalogService.TIER_PRICE_LIMIT);
    }

    static BigDecimal expectedPurchasePrice(BuyRequest request) {
        return expectedPurchasePrice(request == null ? null : request.expectedPriceUsdt(), new BigDecimal("100000000"));
    }

    private static BigDecimal expectedPurchasePrice(BigDecimal price, BigDecimal maxPrice) {
        if (price == null || price.signum() <= 0 || price.scale() > 6
                || price.compareTo(maxPrice) > 0) {
            throw new BizException(422, "GENESIS_EXPECTED_PRICE_INVALID");
        }
        return price.setScale(6, RoundingMode.UNNECESSARY);
    }
}
