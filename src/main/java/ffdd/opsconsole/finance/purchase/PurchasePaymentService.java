package ffdd.opsconsole.finance.purchase;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import org.springframework.transaction.annotation.Transactional;
import com.zaxxer.hikari.HikariDataSource;
import ffdd.opsconsole.device.application.HostingCenterService;
import ffdd.opsconsole.device.application.TestCloudActivationAdmission;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.commerce.application.AppOrderCommandService;
import ffdd.opsconsole.device.application.AppTradeinService;
import ffdd.opsconsole.device.dto.*;
import ffdd.opsconsole.growth.application.AppTrialLifecycleService;
import ffdd.opsconsole.growth.application.TrialPurchaseConflict;
import ffdd.opsconsole.growth.application.TrialPurchaseOptions;
import ffdd.opsconsole.finance.application.AppWalletBillsService;
import ffdd.opsconsole.finance.application.VietnamPaymentPolicy;
import ffdd.opsconsole.finance.application.SupportPurchaseRefundFundSource;
import ffdd.opsconsole.finance.facade.SupportFundJournalFacade;
import ffdd.opsconsole.finance.cregis.*;
import ffdd.opsconsole.finance.application.BankChannelOperatorPolicy;
import ffdd.opsconsole.finance.hdpay.*;
import ffdd.opsconsole.finance.mapper.VietnamPaymentMapper;
import ffdd.opsconsole.finance.mapper.PurchasePaymentMapper;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.*;
import ffdd.opsconsole.shared.canonical.HardwareQuotaPurchaseGuard;
import java.time.temporal.ChronoUnit;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import java.math.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.JdbcUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static ffdd.opsconsole.promotion.domain.PromotionValues.*;
import static ffdd.opsconsole.finance.purchase.PurchasePaymentPolicyService.money;
import static ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE;

/** Durable direct purchase intents and their refund closeout. */
@Service @RequiredArgsConstructor @Slf4j
public class PurchasePaymentService {
    @org.springframework.beans.factory.annotation.Autowired
    private HostingCenterService hostingCenters;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.finance.cregis.CregisDepositService depositService;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.finance.mapper.CregisDepositMapper deposits;

    @Value("${PURCHASE_QUOTA_HOLD_ENABLED:false}")
    private boolean quotaHoldEnabled;

    @Value("${NEXION_ORDER_USDT_TOPUP_ENABLED:false}")
    private boolean orderUsdtTopupEnabled;

    @Value("${NEXION_PURCHASE_USDT_TOPUP_ENABLED:false}")
    private boolean purchaseUsdtTopupEnabled;

    private static final Map<String, String> PURCHASE_USDT_ROUTES = Map.of(
            "TRIAL_CONVERT", "WALLET_TOPUP",
            "TRADE_IN", "WALLET_TOPUP",
            "CAPACITY_KEEP", "WALLET_TOPUP");

    public boolean orderUsdtTopupEnabled() {
        return orderUsdtTopupEnabled;
    }

    public boolean purchaseUsdtTopupEnabled() {
        return purchaseUsdtTopupEnabled;
    }

    public Map<String, String> purchaseUsdtRoutes() {
        return purchaseUsdtTopupEnabled ? PURCHASE_USDT_ROUTES : Map.of();
    }

    private void requireDirectMethod(String kind, String method) {
        if (!"CREGIS_USDT_BSC".equals(method) && !"CREGIS_USDT_ERC20".equals(method)) return;
        if (orderUsdtTopupEnabled && "ORDER_PAY".equals(kind)) {
            throw new BizException(409, "ORDER_USDT_USE_TOPUP");
        }
        if (requiresPurchaseTopup(kind, method)) {
            throw new BizException(409, "PURCHASE_USDT_USE_TOPUP");
        }
    }

    private boolean requiresPurchaseTopup(String kind, String method) {
        return purchaseUsdtTopupEnabled && PURCHASE_USDT_ROUTES.containsKey(kind)
                && ("CREGIS_USDT_BSC".equals(method) || "CREGIS_USDT_ERC20".equals(method));
    }

    private final PurchasePaymentMapper db;
    private final PurchaseQuotaHolds quotaHolds;
    private final PurchasePaymentPolicyService policy;
    private final BankChannelOperatorPolicy operators;
    private final AppOrderCommandService orders;
    private final AppTradeinService tradeins;
    private final AppTrialLifecycleService trials;
    private final HdPayProperties hd;
    private final HdPayGateway hdGateway;
    private AllPayPayInGateway allPay;

    @org.springframework.beans.factory.annotation.Autowired
    void useAllPay(AllPayPayInGateway allPay) {
        this.allPay = allPay;
    }

    private boolean allPaySelected() {
        return allPay != null && allPay.selected();
    }

    public String bankPayInProvider() {
        if (allPay == null) throw new BizException(503, "BANK_PAY_IN_PROVIDER_UNAVAILABLE");
        return allPaySelected() ? AllPayPayInGateway.PROVIDER : "HDPAY";
    }

    private static boolean allPayOrder(Map<String, Object> row) {
        return AllPayPayInGateway.PROVIDER.equals(row.get("bank_provider"));
    }

    private static boolean allPayBankPayment(Map<String, Object> row) {
        return "HDPAY_BANK".equals(row.get("payment_method")) && allPayOrder(row);
    }

    private void requirePurchaseBankProvider() {
        if (allPaySelected()) {
            if (!allPay.ready()) throw new BizException(503, "ALLPAY_CONFIGURATION_INCOMPLETE");
        } else {
            bankProviderServerIp();
        }
    }
    private final CregisProperties cr;
    private final CregisGatewayRouter crGateway;
    private final BscDepositProof chain;
    private final VietnamPaymentMapper fx;
    private final PlatformTransactionManager transactions;
    private final ObjectMapper jsonMapper;
    private final AuditLogService audit;
    private final AdminIdempotencyService commands;
    @org.springframework.beans.factory.annotation.Autowired
    private AuditObjectLockMapper objectLocks;
    @org.springframework.beans.factory.annotation.Autowired
    private TreasuryLedgerPostingFacade walletLedger;
    @org.springframework.beans.factory.annotation.Autowired
    private TreasuryLedgerRepository treasury;
    @org.springframework.beans.factory.annotation.Autowired
    private SupportPurchaseRefundFundSource refundFunds;
    @lombok.NonNull
    private final TestCloudActivationAdmission testCloudAdmission;
    private final Clock clock;
    private static final Set<String> KINDS=Set.of("ORDER_PAY","TRIAL_CONVERT","TRADE_IN","CAPACITY_REPLACE","CAPACITY_KEEP");
    private static final String TRIAL_CLAIM_SNAPSHOT = "trialClaimNo";
    private static final String TRIAL_CHECKOUT_TIMEOUT = "TRIAL_CHECKOUT_TIMEOUT";
    private static final String TRADEIN_PRICE_BASIS = "tradeinPricingBasis";
    private static final String CATALOG_PRICE = "CATALOG_PRICE_V1";
    private static final String BANK_READ_FAILED = "PURCHASE_PAYMENT_BANK_READ_FAILED";
    private static final Set<String> NON_DELIVERABLE_FUNDS = Set.of("PAYMENT_AMOUNT_MISMATCH",
            "PAYMENT_LATE_REVIEW", "PAYMENT_MULTIPLE_ARRIVALS", "PAYMENT_BEFORE_ALLOCATION",
            "PAYMENT_TIME_UNVERIFIED", "PAYMENT_REFUNDED_REVIEW");
    private Instant now(){return clock.instant();}
    private static final String SELECT="SELECT * FROM nx_purchase_payment_intent WHERE intent_no=?";
    // Match the purchase command unique index's case- and accent-insensitive key comparison.
    private static final String COMMAND_WEIGHT = "HEX(WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci))";
    private static final String CREATE_LOCK = "SHA2(CONCAT(DATABASE(), ':purchase-intent:', ?, ':', "
            + COMMAND_WEIGHT + ", ':', " + COMMAND_WEIGHT + "), 256)";
    /** 报价、建单、超时和订单找回共用。已交付的付款可以进入财务核对，仍属于已完成的购买。 */
    private static final String IN_PROGRESS="p.receipt_json IS NULL AND p.refund_receipt_json IS NULL AND p.status NOT IN ('DELIVERED','EXPIRED')";

    private <T> T tx(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(status -> work.get());
    }

    private <T> T writeTx(java.util.function.Supplier<T> work) {
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction.execute(status -> work.get());
    }
    private void user(long owner,boolean lock){
        var row=db.one("SELECT id,status,CAST(sandbox AS UNSIGNED) sandbox FROM nx_user WHERE id=? AND is_deleted=0"+(lock?" FOR UPDATE":""),owner);
        if(row==null||!"ACTIVE".equals(row.get("status"))||number(row.get("sandbox"))!=0)
            throw new BizException(403,"PURCHASE_PAYMENT_USER_UNAVAILABLE");
    }
    private static boolean cregis(Object method){return Set.of("CREGIS_USDT_BSC","CREGIS_USDT_ERC20","CREGIS_USDT_TRC20").contains(method);}
    private static CregisNetwork network(Object method){
        return switch(text(method)){
            case "CREGIS_USDT_BSC" -> CregisNetwork.BEP20;
            case "CREGIS_USDT_ERC20" -> CregisNetwork.ERC20;
            case "CREGIS_USDT_TRC20" -> CregisNetwork.TRC20;
            default -> throw new BizException(422,"PURCHASE_PAYMENT_METHOD_INVALID");
        };
    }
    private static String method(CregisNetwork network){return network==CregisNetwork.BEP20?"CREGIS_USDT_BSC":"CREGIS_USDT_"+network.network();}

    /** Channel availability for the original trial SKU, independent of its price and eligibility. */
    public List<String> availableTrialPaymentMethods() {
        List<String> methods = new ArrayList<>();
        methods.add("WALLET");
        if (purchaseUsdtTopupEnabled) {
            try {
                for (var row : maps(depositService.networkPolicy().get("networks"))) {
                    if (!Boolean.TRUE.equals(row.get("enabled"))) continue;
                    String network = text(row.get("network"));
                    if ("BEP20".equals(network)) methods.add("CREGIS_USDT_BSC");
                    if ("ERC20".equals(network)) methods.add("CREGIS_USDT_ERC20");
                }
            } catch (org.springframework.dao.DataAccessException | BizException unavailable) {
                log.warn("Could not read trial wallet top-up networks", unavailable);
            }
        }
        Set<String> configured = new HashSet<>();
        try {
            for (var channel : maps(policy.current().get("channels"))) {
                if (Boolean.TRUE.equals(channel.get("configured"))) {
                    configured.add(text(channel.get("paymentMethod")));
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("Could not read trial purchase payment policy", unavailable);
            return methods;
        }

        List<CregisNetwork> openNetworks = new ArrayList<>();
        for (var network : CregisNetwork.values()) {
            if (requiresPurchaseTopup("TRIAL_CONVERT", method(network))
                    || !configured.contains(method(network)) || !cregisDirectConfigured(network)) continue;
            try {
                cregisGate(network, true, false);
                openNetworks.add(network);
            } catch (BizException closed) {
                // The provision gate or network switch is closed.
            } catch (org.springframework.dao.DataAccessException unavailable) {
                log.warn("Could not read trial purchase payment switch for {}", network, unavailable);
            }
        }
        if (!openNetworks.isEmpty()) {
            try {
                var coins = crGateway.provider().projectCoins();
                for (var network : openNetworks) {
                    if (cregisAssetEnabled(network, coins)) methods.add(method(network));
                }
            } catch (CregisGatewayException unavailable) {
                log.warn("Could not read Cregis purchase assets for trial: {}", unavailable.getMessage());
            }
        }
        if (configured.contains("HDPAY_BANK") && bankPaymentAvailable()) methods.add("HDPAY_BANK");
        return methods;
    }

    private boolean cregisDirectConfigured(CregisNetwork network) {
        return cr.getMode() == CregisProperties.Mode.PROVIDER && cr.isDepositEnabled()
                && cr.isDepositCreditEnabled() && cr.getProjectId() > 0 && cr.confirmations(network) >= 15
                && cr.networkConfigured(network) && cr.depositNetworkEnabled(network);
    }

    private static boolean cregisAssetEnabled(CregisNetwork network, List<CregisGateway.Coin> coins) {
        return coins.stream().anyMatch(coin -> coin.addressEnabled() && network.chainId().equals(coin.chainId())
                && network.tokenMatches(coin.tokenId()));
    }

    public record DirectUsdtStatus(String state, String reason) {}

    /** D8 reads the direct rail without allocating an address or testing an individual order. */
    public Map<CregisNetwork, DirectUsdtStatus> directUsdtStatuses() {
        var result = new EnumMap<CregisNetwork, DirectUsdtStatus>(CregisNetwork.class);
        var eligible = new ArrayList<CregisNetwork>();
        for (var network : List.of(CregisNetwork.BEP20, CregisNetwork.ERC20)) {
            if (!cregisDirectConfigured(network)) {
                result.put(network, new DirectUsdtStatus("UNAVAILABLE", "CREGIS_DIRECT_PAYMENT_UNAVAILABLE"));
                continue;
            }
            try {
                switch (readCregisGate(network, true, false)) {
                    case OPEN -> eligible.add(network);
                    case CLOSED -> result.put(network, new DirectUsdtStatus("UNAVAILABLE", "CREGIS_DIRECT_PAYMENT_PAUSED"));
                    case MISSING -> result.put(network, new DirectUsdtStatus("NOT_PROVIDED", null));
                }
            } catch (DataAccessException unavailable) {
                result.put(network, new DirectUsdtStatus("READ_FAILED", "CREGIS_DIRECT_PAYMENT_STATUS_UNAVAILABLE"));
            }
        }
        if (eligible.isEmpty()) return result;

        List<Map<String,Object>> channels;
        try {
            channels = maps(policy.current().get("channels"));
        } catch (BizException | DataAccessException | IllegalStateException unavailable) {
            var status = "PURCHASE_PAYMENT_POLICY_MISSING".equals(unavailable.getMessage())
                    ? new DirectUsdtStatus("NOT_PROVIDED", null)
                    : new DirectUsdtStatus("READ_FAILED", "PURCHASE_PAYMENT_POLICY_UNAVAILABLE");
            eligible.forEach(network -> result.put(network, status));
            return result;
        }
        eligible.removeIf(network -> {
            var fee = channels.stream().filter(row -> method(network).equals(row.get("paymentMethod"))).findFirst();
            if (fee.isEmpty()) result.put(network, new DirectUsdtStatus("NOT_PROVIDED", null));
            else if (!Boolean.TRUE.equals(fee.get().get("configured"))) {
                result.put(network, new DirectUsdtStatus("UNAVAILABLE", "PURCHASE_PAYMENT_FEES_NOT_CONFIGURED"));
            }
            return result.containsKey(network);
        });
        if (eligible.isEmpty()) return result;

        try {
            var coins = crGateway.provider().projectCoins();
            for (var network : eligible) {
                result.put(network, cregisAssetEnabled(network, coins) ? new DirectUsdtStatus("AVAILABLE", null)
                        : new DirectUsdtStatus("UNAVAILABLE", "CREGIS_DIRECT_PAYMENT_ASSET_UNAVAILABLE"));
            }
        } catch (CregisGatewayException unavailable) {
            var status = new DirectUsdtStatus("READ_FAILED", "CREGIS_DIRECT_PAYMENT_ASSET_STATUS_UNAVAILABLE");
            eligible.forEach(network -> result.put(network, status));
        }
        return result;
    }

    public boolean bankPaymentAvailable() {
        return bankPaymentOperatorOpen(false) && bankPaymentReady();
    }

    public boolean bankPaymentReady() {
        String reason = bankPaymentUnavailableReason();
        if (BANK_READ_FAILED.equals(reason)) throw new BizException(503, reason);
        return reason == null;
    }

    public String bankPaymentUnavailableReason() {
        try {
            requirePurchaseBankProvider();
            bankQuoteRate(readBankQuoteConfig());
            return null;
        } catch (BizException unavailable) {
            return unavailable.getMessage();
        } catch (DataAccessException unavailable) {
            return BANK_READ_FAILED;
        }
    }

    private Map<String, Object> readBankQuoteConfig() {
        try {
            return fx.findFxQuoteConfig();
        } catch (DataAccessException unavailable) {
            throw new BizException(503, BANK_READ_FAILED);
        }
    }

    private boolean bankPaymentOperatorOpen(boolean admission) {
        try {
            return (admission ? operators.purchaseForAdmission() : operators.purchase()).enabled();
        } catch (BizException unavailable) {
            if ("BANK_CHANNEL_OPERATOR_CONFIG_MISSING".equals(unavailable.getMessage())) return false;
            throw new BizException(503, BANK_READ_FAILED);
        } catch (DataAccessException unavailable) {
            throw new BizException(503, BANK_READ_FAILED);
        }
    }

    private void requireBankPaymentOpen(String method, boolean admission) {
        if ("HDPAY_BANK".equals(method) && !bankPaymentOperatorOpen(admission)) {
            throw new BizException(503, "PURCHASE_PAYMENT_FEES_NOT_CONFIGURED");
        }
    }

    private String bankProviderServerIp() {
        if (hd.ready()) {
            try {
                return HdPayServerIp.requirePublicIpv4(hd.getServerIp());
            } catch (HdPayGatewayException invalidIp) {
                throw new BizException(503, "HDPAY_CONFIGURATION_INCOMPLETE");
            }
        }
        throw new BizException(503, "HDPAY_CONFIGURATION_INCOMPLETE");
    }

    private void ready(String method){
        if("HDPAY_BANK".equals(method)){
            requirePurchaseBankProvider();
        }else if(cregis(method)){
            var network=network(method);
            if(!cregisDirectConfigured(network))
                throw new BizException(503,"CREGIS_DIRECT_PAYMENT_UNAVAILABLE");
            if(!cregisAssetEnabled(network, crGateway.provider().projectCoins()))
                throw new BizException(503,"CREGIS_DIRECT_PAYMENT_ASSET_UNAVAILABLE");
            cregisGate(network,true,false);
        }else throw new BizException(422,"PURCHASE_PAYMENT_METHOD_INVALID");
    }
    private enum DirectGate { OPEN, CLOSED, MISSING }

    private void cregisGate(CregisNetwork network,boolean assignment,boolean lock){
        if (readCregisGate(network, assignment, lock) != DirectGate.OPEN)
            throw new BizException(409, "CREGIS_DIRECT_PAYMENT_PAUSED");
    }

    private DirectGate readCregisGate(CregisNetwork network, boolean assignment, boolean lock) {
        if (!cr.isDepositCreditEnabled() || !cr.depositNetworkEnabled(network)) return DirectGate.CLOSED;
        var gate=db.one("SELECT state,CAST(assign_enabled AS UNSIGNED) assign_enabled,CAST(credit_enabled AS UNSIGNED) credit_enabled FROM nx_cregis_provision_gate WHERE id=1"+(lock?" FOR UPDATE":""));
        if (gate == null) return DirectGate.MISSING;
        if (!"IDLE".equals(gate.get("state")) || number(gate.get("credit_enabled")) != 1
                || assignment && number(gate.get("assign_enabled")) != 1) return DirectGate.CLOSED;
        var networkGate=db.one("SELECT CAST(deposit_enabled AS UNSIGNED) deposit_enabled FROM nx_cregis_network_switch WHERE network=?"+(lock?" FOR UPDATE":""),network.network());
        if (networkGate == null) return DirectGate.MISSING;
        return number(networkGate.get("deposit_enabled")) == 1 ? DirectGate.OPEN : DirectGate.CLOSED;
    }
    public Map<String,Object> quote(long owner,Map<String,Object> input){
        String kind=text(input.get("kind")),method=text(input.get("paymentMethod"));
        if(!KINDS.contains(kind))throw new BizException(422,"PURCHASE_PAYMENT_KIND_INVALID");
        Map<String,Object> payload=map(input.get("payload"));
        // Credential material is rejected before serialisation, hashing, logging or persistence.
        if(payload.containsKey("paymentPassword")||payload.containsKey("credentialVersion")||payload.containsKey("attemptNo"))
            throw new BizException(422,"EXTERNAL_PAYMENT_CREDENTIAL_FORBIDDEN");
        user(owner,false);
        if (!"TRIAL_CONVERT".equals(kind)) {
            requireNoActiveIntent(owner, kind, payload, Map.of());
            if (!"CAPACITY_REPLACE".equals(kind)) requireBankPaymentOpen(method, false);
            requireDirectMethod(kind, method);
        }
        if ("CAPACITY_REPLACE".equals(kind)) throw new BizException(409,"CAPACITY_REPLACEMENT_PURCHASE_RETIRED");
        return writeTx(()->{
            user(owner,true);
            requireNoActiveIntent(owner, kind, payload, Map.of());
            requireBankPaymentOpen(method, true);
            requireDirectMethod(kind, method);
            Instant trialDeadline = "TRIAL_CONVERT".equals(kind) ? trials.requireExternalPaymentConversion(owner) : null;
            Instant pricingAt=now();
            var target=new ReplacementTarget();
            var pricing=pricing(owner,kind,payload,pricingAt,false,false,true,target,false,null,Map.of(),true,false);
            if ("ORDER_PAY".equals(kind)) {
                payload.put("orderNo", pricing.get("orderNo"));
                requireOrdinaryOrderPayment(owner, payload);
            }
            if ("TRIAL_CONVERT".equals(kind)) trials.requireExternalPaymentProduct(owner, text(payload.get("productNo")));
            ready(method);
            BigDecimal subtotal=money(pricing.get("subtotalUsdt"));
            if(subtotal.signum()<=0)throw new BizException(409,"ZERO_PAYMENT_REQUIRES_WALLET");
            checkPurchaseQuota(owner,kind,payload,pricing,target);
            var current=policy.current();var channel=maps(current.get("channels")).stream()
                    .filter(c->method.equals(c.get("paymentMethod"))).findFirst().orElseThrow();
            if(!Boolean.TRUE.equals(channel.get("configured")))throw new BizException(503,"PURCHASE_PAYMENT_FEES_NOT_CONFIGURED");
            BigDecimal rate=money(channel.get("channelFeeRatePct")),fixed=money(channel.get("channelFeeFixed")),network=money(channel.get("networkConfirmFeeUsdt"));
            BigDecimal fee=subtotal.multiply(rate).divide(new BigDecimal("100")).add(fixed).setScale(2,RoundingMode.HALF_UP);
            BigDecimal total=subtotal.add(fee).add(network).setScale(2,RoundingMode.HALF_UP);
            String id=id("PPQ-");Instant deadline=deadline(kind,payload,pricingAt,trialDeadline);
            requireOpenPaymentWindow(deadline, trialDeadline);
            Instant expires=pricingAt.plusSeconds(900);if(expires.isAfter(deadline))expires=deadline;
            var quote=values("paymentQuoteId",id,"kind",kind,"paymentMethod",method,"network","HDPAY_BANK".equals(method)?"VND_BANK":network(method)==CregisNetwork.BEP20?"BSC":network(method).network(),
                    "subtotalUsdt",subtotal.toPlainString(),"businessAmountUsdt",pricing.get("businessAmountUsdt"),
                    "roundingAdjustmentUsdt",subtotal.subtract(new BigDecimal(text(pricing.get("businessAmountUsdt")))).setScale(6,RoundingMode.UNNECESSARY).toPlainString(),"channelFeeRatePct",rate.toPlainString(),"channelFeeFixed",fixed.toPlainString(),
                    "channelFeeUsdt",fee.toPlainString(),"networkConfirmFeeUsdt",network.toPlainString(),"totalUsdt",total.toPlainString(),
                    "feePolicyVersion",current.get("version"),"paymentFeesConfigured",true,"pricingAsOf",pricingAt.toString(),"expiresAt",expires.toString(),"deadlineAt",deadline.toString(),"confirmationGraceEndsAt",graceEnd(method,deadline).toString(),"currency","HDPAY_BANK".equals(method)?"VND":"USDT");
            if ("TRIAL_CONVERT".equals(kind)) quote.put("trialOffsetBasis", "ACCRUED_B90");
            if("HDPAY_BANK".equals(method)){
                var config=readBankQuoteConfig();
                BigDecimal quoted=bankQuoteRate(config);
                quote.put("fxRateVndPerUsdt",quoted.toPlainString());quote.put("fxVersion",config.get("version"));
                quote.put("amountVnd",total.multiply(quoted).setScale(0,RoundingMode.HALF_UP).toPlainString());
            }
            var snapshot = quote;
            if ("TRADE_IN".equals(kind)) {
                snapshot = new LinkedHashMap<>(quote);
                snapshot.put(TRADEIN_PRICE_BASIS, CATALOG_PRICE);
            } else if ("TRIAL_CONVERT".equals(kind)) {
                var trialPricing = map(pricing.get("trial"));
                snapshot = new LinkedHashMap<>(quote);
                snapshot.put(TRIAL_CLAIM_SNAPSHOT, trialPricing.get("claimNo"));
                snapshot.putAll(trials.externalDeviceSnapshot(owner, text(payload.get("productNo")), trialPricing));
                snapshot.put("trialPricingPolicy", trialPricing.get("trialPricingPolicy"));
                var breakdown = new LinkedHashMap<>(map(snapshot.get("trialPurchaseBreakdown")));
                exposeTrialQuoteTerms(breakdown, trialPricing);
                quote.put("trialPurchaseBreakdown", breakdown);
            }
            db.write("INSERT INTO nx_purchase_payment_quote(quote_id,user_id,kind,payment_method,payload_json,quote_json,pricing_hash,expires_at) VALUES(?,?,?,?,?,?,?,?)",
                    id,owner,kind,method,json(payload),json(snapshot),hash(pricing),timestamp(expires));
            return quote;
        });
    }
    private BigDecimal bankQuoteRate(Map<String, Object> config) {
        if (config == null) throw new BizException(503, "FX_QUOTE_UNAVAILABLE");
        try {
            BigDecimal rate = VietnamPaymentPolicy.quoteRate(new BigDecimal(text(config.get("baseRateVndPerUsdt"))),
                    new BigDecimal(text(config.get("buySpreadPct"))));
            if (rate.signum() > 0) return rate;
        } catch (NumberFormatException invalidRate) {
            throw new BizException(503, "FX_QUOTE_UNAVAILABLE");
        }
        throw new BizException(503, "FX_QUOTE_UNAVAILABLE");
    }

    private List<Map<String,Object>> activeIntents(Object owner,Object kind,String payload,String excluding){
        // Resolve legacy aliases with the actual order column's collation, not JSON/string equality.
        return db.rows("SELECT p.intent_no,p.kind,p.status,p.reason,p.confirmed_at,p.receipt_json FROM nx_purchase_payment_intent p WHERE p.user_id=? AND p.kind=? AND p.intent_no<>? AND "+IN_PROGRESS+" AND ((p.kind='ORDER_PAY' AND EXISTS(SELECT 1 FROM nx_order o WHERE o.order_no=JSON_UNQUOTE(JSON_EXTRACT(p.payload_json,'$.orderNo')) AND o.order_no=?)) OR (p.kind<>'ORDER_PAY' AND p.payload_json=CAST(? AS JSON)))",owner,kind,excluding,text(parse(payload).get("orderNo")),payload);
    }

    /**
     * B58-BE-01: 同一本人、同一业务身份已有在途付款单时，仍按既有 409
     * PURCHASE_PAYMENT_EXISTING_INTENT_REQUIRED 拒绝，但把**已核对**的原付款单号放进回包 data，
     * 客户端可凭它读回原单。写入路径不变，不新建单据、不扣款。
     */
    private void requireNoActiveIntent(long owner, String kind, Map<String,Object> payload, Map<String,Object> quote) {
        if ("TRIAL_CONVERT".equals(kind)) {
            trials.requireNoOriginalPurchase(owner, true);
            return;
        }
        String intentNo = hasActiveBusinessIntent(owner, kind, payload);
        if (intentNo == null) return;
        // 覆盖置换、换容量、保留全部设备与试用转购；普通订单(ORDER_PAY)保持原回包不变。
        if ("ORDER_PAY".equals(kind)) throw new BizException(409, "PURCHASE_PAYMENT_EXISTING_INTENT_REQUIRED");
        throw new ExistingPurchasePaymentIntentException(intentNo);
    }

    /** 已核对（owner + kind + 同一业务身份）且仍在途的原付款单号；不打单时返回 null。 */
    private String hasActiveBusinessIntent(long owner, String kind, Map<String,Object> payload) {
        if ("ORDER_PAY".equals(kind)) {
            var active = activeIntents(owner, kind, json(payload), "");
            return active.isEmpty() ? null : text(active.get(0).get("intent_no"));
        }

        var active = db.rows("SELECT p.intent_no,p.payload_json,p.quote_json FROM nx_purchase_payment_intent p"
                + " WHERE p.user_id=? AND p.kind=? AND " + IN_PROGRESS, owner, kind);
        if (active.isEmpty()) return null;
        var identity = replacementIdentity(kind, payload);
        if (identity == null) return null;
        return active.stream()
                .filter(intent -> identity.equals(replacementIdentity(kind, parse(intent.get("payload_json")))))
                .map(intent -> text(intent.get("intent_no")))
                .findFirst().orElse(null);
    }

    private String trialClaimNo(Map<String,Object> quote, AppTrialLifecycleService.ExternalPaymentClaim currentClaim) {
        if (quote.get(TRIAL_CLAIM_SNAPSHOT) instanceof String claimNo) return claimNo;
        return currentClaim != null && (quote.isEmpty() || currentClaim.matches(null, text(quote.get("pricingAsOf"))))
                ? currentClaim.claimNo() : null;
    }

    private record ReplacementIdentity(Long sourceDeviceId, String targetProductNo) { }

    private ReplacementIdentity replacementIdentity(String kind, Map<String,Object> payload) {
        Long source = switch (kind) {
            case "TRADE_IN" -> optionalLong(payload.get("sourceDeviceId"));
            case "CAPACITY_REPLACE" -> capacitySourceId(payload);
            default -> null;
        };
        if (!"CAPACITY_KEEP".equals(kind) && (source == null || source <= 0)) return null;

        Long targetId = "TRADE_IN".equals(kind) ? optionalLong(payload.get("targetProductId")) : null;
        String requestedNo = text(payload.get("targetProductNo")).trim();
        if (targetId == null && requestedNo.isEmpty()) return null;
        // Resolve the same catalog row even after the product becomes ineligible for a new purchase.
        var target = targetId == null
                ? db.one("SELECT product_no FROM nx_product WHERE product_no=?", requestedNo)
                : db.one("SELECT product_no FROM nx_product WHERE id=? AND (?='' OR product_no=?)",
                        targetId, requestedNo, requestedNo);
        return target == null ? null : new ReplacementIdentity(source, text(target.get("product_no")));
    }

    private static Long capacitySourceId(Map<String,Object> payload) {
        try {
            return Long.valueOf(text(payload.get("sourceDeviceId")).trim());
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
    private Instant deadline(String kind,Map<String,Object> payload,Instant pricingAt,Instant trialDeadline){
        if(!"ORDER_PAY".equals(kind))return capAtTrialDeadline(pricingAt.plusSeconds(1800),trialDeadline);
        return orderDeadline(db.one("SELECT created_at,order_no FROM nx_order WHERE order_no=?",text(payload.get("orderNo"))));
    }
    private Instant orderDeadline(Map<String,Object> order){
        Instant deadline=instant(order.get("created_at")).plusSeconds(1800);
        var promotion=db.one("SELECT pay_by FROM nx_promotion_order_receipt WHERE order_no=?",order.get("order_no"));
        return promotion!=null&&instant(promotion.get("pay_by")).isBefore(deadline)?instant(promotion.get("pay_by")):deadline;
    }
    private Instant quoteDeadline(Map<String,Object> snapshot, Instant calculatedDeadline, Instant trialDeadline){
        Instant frozenDeadline = snapshot.get("deadlineAt") == null
                ? calculatedDeadline : Instant.parse(text(snapshot.get("deadlineAt")));
        return capAtTrialDeadline(frozenDeadline, trialDeadline);
    }
    private static Instant capAtTrialDeadline(Instant deadline, Instant trialDeadline) {
        return trialDeadline != null && trialDeadline.isBefore(deadline) ? trialDeadline : deadline;
    }
    private void requireOpenPaymentWindow(Instant deadline, Instant trialDeadline) {
        Instant current = now();
        if (trialDeadline != null && !trialDeadline.isAfter(current)) throw new BizException(409, "TRIAL_NOT_CONVERTIBLE");
        if (!deadline.isAfter(current)) throw new BizException(409, "ORDER_PAYMENT_EXPIRED");
    }
    static Instant graceEnd(Object method,Instant deadline){return deadline.plusSeconds("CREGIS_USDT_BSC".equals(method)?180:300);}
    public boolean lateTrialPaymentCanReselect(String intentNo, String method, Instant deadline, Instant providerDeadline,
            String reason, String status, Instant paidAt, Instant confirmedAt, Instant now) {
        return "MANUAL_REVIEW".equals(status) && "PAYMENT_LATE_REVIEW".equals(reason)
                && confirmedAt != null && paidAt != null && !paidAt.isAfter(confirmedAt)
                && !paidAt.isBefore(effectivePaymentDeadline(deadline, providerDeadline))
                && !now.isBefore(graceEnd(method, deadline))
                && verifiedLateTrialArrival(intentNo, method);
    }

    // Old quota-release processing could label any arrival as late. Check the persisted payment evidence.
    private boolean verifiedLateTrialArrival(String intentNo, String method) {
        if ("HDPAY_BANK".equals(method)) {
            return db.one("""
                    SELECT 1 FROM nx_purchase_payment_intent
                     WHERE intent_no=? AND paid_at>=created_at AND confirmed_bank_amount_vnd>0
                       AND (bank_provider IS NULL OR bank_provider <> 'ALLPAY')
                       AND confirmed_bank_amount_vnd=CAST(JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.amountVnd')) AS DECIMAL(20,0))
                    """, intentNo) != null;
        }
        if (!cregis(method)) return false;
        return db.one("""
                SELECT 1 FROM nx_purchase_payment_arrival a
                  JOIN nx_purchase_payment_intent p ON p.intent_no=a.intent_no AND p.provider_project=a.provider_project
                  JOIN nx_cregis_deposit_address d ON d.purchase_intent_no=a.intent_no AND d.chain_id=a.chain_id
                   AND d.purpose='PURCHASE_DIRECT' AND d.state='DIRECT_PURCHASE'
                 WHERE a.intent_no=? AND a.chain_id=?
                   AND a.block_number>d.allocation_block AND a.amount>0
                   AND a.amount=CAST(JSON_UNQUOTE(JSON_EXTRACT(p.quote_json,'$.totalUsdt')) AS DECIMAL(38,18))
                   AND NOT EXISTS (SELECT 1 FROM nx_purchase_payment_arrival other
                                   WHERE other.intent_no=a.intent_no AND other.id<>a.id)
                """, intentNo, network(method).chainId()) != null;
    }

    public static Instant effectivePaymentDeadline(Instant deadline, Instant providerDeadline) {
        return providerDeadline != null && providerDeadline.isBefore(deadline) ? providerDeadline : deadline;
    }

    private Instant deadline(Map<String,Object> row){return instant(row.get("expires_at"));}
    private Instant paymentDeadline(Map<String,Object> row){
        return effectivePaymentDeadline(deadline(row),
                row.get("provider_expires_at") == null ? null : instant(row.get("provider_expires_at")));
    }
    static String arrivalReason(Instant deadline,Instant graceEndsAt,Instant paidAt,Instant observedAt){
        if(!observedAt.isBefore(graceEndsAt))return "PAYMENT_LATE_REVIEW";
        if(paidAt==null)return observedAt.isBefore(deadline)?"":"PAYMENT_TIME_UNVERIFIED";
        return paidAt.isBefore(deadline)&&!paidAt.isAfter(observedAt)?"":"PAYMENT_LATE_REVIEW";
    }
    private void outcome(Map<String,Object> row,String status){
        String orderNo=row.get("receipt_json")==null?text(parse(row.get("payload_json")).get("orderNo")):text(parse(row.get("receipt_json")).get("orderNo"));
        String key="PAYMENT_TIMEOUT".equals(status)&&!orderNo.isBlank()?"ORDER:"+orderNo:"INTENT:"+text(row.get("intent_no"));
        db.write("INSERT IGNORE INTO nx_purchase_payment_result(notification_key,intent_no,outcome,user_id,order_no) VALUES(?,?,?,?,?)",key,row.get("intent_no"),status,row.get("user_id"),orderNo);
    }
    private Map<String,Object> pricing(long owner,String kind,Map<String,Object> payload,Instant pricingAt,
                                      boolean legacyTrialQuote, boolean legacyTrialVersion, boolean checkReplacementSource, ReplacementTarget target,
                                      boolean lockReplacement, PurchaseQuotaReservation reservation, Map<String, String> trialPolicy,
                                      boolean newQuote, boolean legacyTradeinPricing){
        hostingCenters.requirePool();
        switch(kind){
            case "ORDER_PAY":{
                var order=db.one("SELECT * FROM nx_order WHERE order_no=? AND user_id=? AND is_deleted=0 FOR UPDATE",text(payload.get("orderNo")),owner);
                if(order==null)throw new BizException(404,"ORDER_NOT_FOUND");
                if(!"PENDING".equals(order.get("payment_status"))||!"PENDING_PAYMENT".equals(order.get("order_status")))throw new BizException(409,"ORDER_NOT_PAYABLE");
                return values("businessAmountUsdt",new BigDecimal(text(order.get("amount_usdt"))).toPlainString(),"subtotalUsdt",money(order.get("amount_usdt")).toPlainString(),"orderNo",order.get("order_no"),
                        "subtotal",text(order.get("subtotal_usdt")),"discount",text(order.get("discount_usdt")),
                        "lines",db.rows("SELECT product_id,product_no,quantity,unit_price_usdt FROM nx_order_item WHERE order_no=? AND is_deleted=0 ORDER BY id",order.get("order_no")));
            }
            case "TRADE_IN":{
                var q = require(tradeins.externalPaymentQuote(owner,
                        new AppTradeinQuoteRequest(optionalLong(payload.get("sourceDeviceId")),
                                optionalLong(payload.get("targetProductId")), text(payload.get("targetProductNo"))),
                        lockReplacement, reservation, legacyTradeinPricing));
                if(payload.get("expectedSourceVersion")==null||number(payload.get("expectedSourceVersion"))!=q.sourceRowVersion())
                    throw new BizException(409,"TRADEIN_SOURCE_VERSION_CONFLICT");
                if (newQuote) {
                    var reviewed = jsonMapper.convertValue(payload, AppTradeinSubmitRequest.class);
                    if (reviewed.expectedPayableUsdt() == null || reviewed.expectedDiscountUsdt() == null) {
                        throw new BizException(409, "TRADEIN_QUOTE_CHANGED");
                    }
                    AppTradeinService.requireExpectedAmounts(reviewed.expectedPayableUsdt(), reviewed.expectedDiscountUsdt(), q);
                }
                if(checkReplacementSource)tradeins.requireRecyclableSource(owner,q.sourceDeviceId());
                if(target!=null)target.productNo=q.targetProductNo();
                return values("businessAmountUsdt",q.payableUsdt().toPlainString(),"subtotalUsdt",money(q.payableUsdt()).toPlainString(),"sourceVersion",q.sourceRowVersion(),"sourceDeviceId",q.sourceDeviceId(),
                        "targetProductId",q.targetProductId(),"targetPrice",q.targetPriceUsdt().toPlainString(),"discount",q.discountUsdt().toPlainString());
            }
            case "CAPACITY_REPLACE":case "CAPACITY_KEEP":{
                boolean replace = "CAPACITY_REPLACE".equals(kind);
                var q = require(tradeins.externalCapacityQuote(owner,
                        new AppCapacityReplaceQuoteRequest(text(payload.get("targetProductNo"))), lockReplacement, replace, reservation));
                if (replace && !"REPLACE_REQUIRED".equals(q.decision()))
                    throw new BizException(409, "CAPACITY_REPLACEMENT_SOURCE_CHANGED");
                if (checkReplacementSource && replace) {
                    Long requestedSourceId = capacitySourceId(payload);
                    if (requestedSourceId == null || !requestedSourceId.equals(q.sourceDeviceId())) {
                        throw new BizException(409, "CAPACITY_REPLACEMENT_SOURCE_CHANGED");
                    }
                    tradeins.requireRecyclableSource(owner, q.sourceDeviceId());
                }
                var source=replace&&q.sourceDeviceId()!=null?db.one("SELECT id,row_version,status,ownership_status FROM nx_user_device WHERE id=? AND user_id=?",q.sourceDeviceId(),owner):null;
                if(target!=null)target.productNo=q.targetProductNo();
                return values("businessAmountUsdt",q.payableUsdt().toPlainString(),"subtotalUsdt",money(q.payableUsdt()).toPlainString(),"targetProductId",q.targetProductId(),"source",source);
            }
            case "TRIAL_CONVERT":{
                var q = require(trials.externalPaymentPricing(owner, pricingAt, legacyTrialQuote, legacyTrialVersion, trialPolicy));
                if (!legacyTrialVersion) {
                    trials.requireExternalPaymentProduct(text(payload.get("productNo")), text(q.get("productNo")));
                }
                if ((!legacyTrialVersion || payload.get("quoteVersion") != null)
                        && !text(payload.get("quoteVersion")).equals(text(q.get("quoteVersion")))) {
                    throw trialQuoteConflict("TRIAL_QUOTE_CHANGED", payload, q);
                }
                String expected = text(payload.get("expectedAmountUsdt"));
                if (!legacyTrialQuote && (!expected.matches("[0-9]{1,7}(\\.[0-9]{1,2})?")
                        || new BigDecimal(expected).compareTo(new BigDecimal("1000000")) > 0)) {
                    throw new BizException(409, "TRIAL_AMOUNT_INVALID");
                }
                Object businessAmount = q.get("amountUsdt");
                if (newQuote) requireExternalTrialAmount(businessAmount);
                BigDecimal subtotal = money(businessAmount);
                if (!legacyTrialQuote && subtotal.compareTo(new BigDecimal(expected)) > 0) {
                    throw trialQuoteConflict("TRIAL_AMOUNT_MISMATCH", payload, q);
                }
                return values("businessAmountUsdt",text(businessAmount),"subtotalUsdt",subtotal.toPlainString(),"quoteVersion",q.get("quoteVersion"),"productNo",payload.get("productNo"),"trial",q);
            }
            default:throw new BizException(422,"PURCHASE_PAYMENT_KIND_INVALID");
        }
    }

    private String reservationBusiness(String kind, Map<String, Object> pricing) {
        return switch (kind) {
            case "ORDER_PAY" -> text(pricing.get("orderNo"));
            case "TRIAL_CONVERT" -> text(map(pricing.get("trial")).get("claimNo"));
            case "TRADE_IN" -> text(pricing.get("sourceDeviceId")) + ":" + text(pricing.get("targetProductId"));
            case "CAPACITY_REPLACE" -> text(map(pricing.get("source")).get("id")) + ":" + text(pricing.get("targetProductId"));
            case "CAPACITY_KEEP" -> text(pricing.get("targetProductId"));
            default -> throw new BizException(422, "PURCHASE_PAYMENT_KIND_INVALID");
        };
    }

    private List<PurchaseQuotaHolds.Item> reservationItems(long owner, String kind, Map<String, Object> payload,
                                                          Map<String, Object> pricing, ReplacementTarget target) {
        return switch (kind) {
            case "ORDER_PAY" -> quotaHolds.orderItems(owner, text(pricing.get("orderNo")));
            case "TRADE_IN", "CAPACITY_REPLACE", "CAPACITY_KEEP" -> List.of(new PurchaseQuotaHolds.Item(
                    number(pricing.get("targetProductId")), target.productNo, 1, false, false, null));
            case "TRIAL_CONVERT" -> {
                var product = trials.lockExternalPaymentProduct(owner, text(payload.get("productNo")));
                yield List.of(new PurchaseQuotaHolds.Item(product.id(), product.productNo(), 1, false, false, null));
            }
            default -> throw new BizException(422, "PURCHASE_PAYMENT_KIND_INVALID");
        };
    }

    // Carries the canonical replacement target outside the hashed pricing map.
    private static final class ReplacementTarget {
        private String productNo;
    }

    private void checkPurchaseQuota(long owner, String kind, Map<String,Object> payload,
                                    Map<String,Object> pricing, ReplacementTarget target) {
        var occurredAtUtc = LocalDateTime.ofInstant(now(), ZoneOffset.UTC);
        switch (kind) {
            case "ORDER_PAY" -> orders.checkExternalPaymentQuota(owner, text(pricing.get("orderNo")), occurredAtUtc);
            case "TRADE_IN", "CAPACITY_REPLACE", "CAPACITY_KEEP" ->
                    HardwareQuotaPurchaseGuard.check(db, owner, target.productNo, 1, occurredAtUtc);
            case "TRIAL_CONVERT" -> trials.checkExternalPaymentQuota(owner, text(payload.get("productNo")), occurredAtUtc);
            default -> throw new BizException(422, "PURCHASE_PAYMENT_KIND_INVALID");
        }
    }

    private static <T> T require(ApiResult<T> response){if(response==null||response.getCode()!=0)throw new BizException(response==null?503:response.getCode(),response==null?"PURCHASE_PAYMENT_UNAVAILABLE":response.getMessage());return response.getData();}
    private static Long optionalLong(Object value){return value==null?null:number(value);}

    private static void requireExternalTrialAmount(Object amount) {
        if (amount != null && TrialPurchaseOptions.isPositiveSubcent(new BigDecimal(text(amount)))) {
            throw new BizException(409, "TRIAL_PAYMENT_AMOUNT_REQUIRES_WALLET");
        }
    }

    private void requireUnusedQuote(String quoteId) {
        if (db.one("SELECT intent_no FROM nx_purchase_payment_intent WHERE quote_id=?", quoteId) != null) {
            throw new BizException(409, "PURCHASE_PAYMENT_QUOTE_ALREADY_USED");
        }
    }

    private TrialPurchaseConflict trialQuoteConflict(String code, Map<String, Object> payload, Map<String, Object> current) {
        var quote = new LinkedHashMap<>(current);
        exposeTrialQuoteTerms(quote, current);
        quote.remove("trialPricingPolicy");
        quote.replaceAll((key, value) -> value instanceof BigDecimal amount ? TrialPurchaseOptions.amount(amount) : value);
        return new TrialPurchaseConflict(code, values("claimNo", quote.get("claimNo"), "productNo", payload.get("productNo"),
                "quoteVersion", quote.get("quoteVersion"), "quote", quote));
    }

    private void exposeTrialQuoteTerms(Map<String, Object> view, Map<String, Object> pricing) {
        var terms = map(pricing.get("trialPricingPolicy"));
        if (terms.isEmpty()) return;
        view.put("discountRate", new BigDecimal(text(terms.get("discountRate"))).stripTrailingZeros().toPlainString());
        view.put("discountCapUsdt", TrialPurchaseOptions.amount(new BigDecimal(text(terms.get("discountCapUSD")))));
        view.put("earlyDiscountConfiguredUsdt", TrialPurchaseOptions.amount((BigDecimal) pricing.get("earlyDiscountConfiguredUsdt")));
    }

    private Map<String, String> frozenTrialPolicy(Map<String, Object> quote) {
        if (quote.get("trialPricingPolicy")==null) return Map.of();
        var policy = new LinkedHashMap<String, String>();
        map(quote.get("trialPricingPolicy")).forEach((key, value) -> policy.put(key, text(value)));
        return policy;
    }

    private record CreatePreflight(Map<String,Object> quote, Map<String,Object> replay, TrialPurchaseConflict rejection) { }

    private void requireOrdinaryOrderPayment(long owner, Map<String, Object> payload) {
        if (orders.requiresTrialConversionForPendingOrder(owner, text(payload.get("orderNo")))) {
            throw new BizException(409, AppTrialLifecycleService.ORDER_TRIAL_DEVICE_REQUIRES_CONVERSION);
        }
    }

    private CreatePreflight createPreflight(long owner, String key, String quoteId) {
        var originalQuote=db.one("SELECT * FROM nx_purchase_payment_quote WHERE quote_id=? AND user_id=?",quoteId,owner);
        if(originalQuote==null)throw new BizException(404,"PURCHASE_PAYMENT_QUOTE_NOT_FOUND");
        String kind = text(originalQuote.get("kind"));
        boolean trial = "TRIAL_CONVERT".equals(kind);
        boolean order = "ORDER_PAY".equals(kind);
        if (trial) user(owner, true);
        var existing=db.one("SELECT * FROM nx_purchase_payment_intent WHERE user_id=? AND kind=? AND command_key=?",owner,originalQuote.get("kind"),key);
        if(existing!=null){
            if(!quoteId.equals(existing.get("quote_id")))throw new BizException(409,"IDEMPOTENCY_KEY_CONFLICT");
            return new CreatePreflight(originalQuote, existing, null);
        }
        if (trial) {
            var prior = externalRejection(owner, key, quoteId);
            if (prior != null) return new CreatePreflight(originalQuote, null, prior);
        }
        if (order) user(owner, true);
        // New replacement quotes are retired. The owner's original stored quote
        // can still proceed through the existing one-use, expiry and pricing checks.
        var payload = parse(originalQuote.get("payload_json"));
        String method = text(originalQuote.get("payment_method"));
        boolean purchaseTopup = requiresPurchaseTopup(kind, method);
        if (purchaseTopup) requireUnusedQuote(quoteId);
        requireNoActiveIntent(owner, kind, payload, parse(originalQuote.get("quote_json")));
        if (!purchaseTopup) requireUnusedQuote(quoteId);
        requireBankPaymentOpen(method, false);
        requireDirectMethod(kind, method);
        if (order) requireOrdinaryOrderPayment(owner, payload);
        return new CreatePreflight(originalQuote, null, trial ? checkTrialConfirmation(owner, key, originalQuote) : null);
    }

    private TrialPurchaseConflict externalRejection(long owner, String key, String quoteId) {
        var prior = db.one("SELECT quote_id,receipt_json FROM nx_trial_external_rejection WHERE user_id=? AND command_key=?", owner, key);
        if (prior == null) return null;
        if (quoteId != null && !quoteId.equals(prior.get("quote_id"))) throw new BizException(409, "IDEMPOTENCY_KEY_CONFLICT");
        var receipt = parse(prior.get("receipt_json"));
        return new TrialPurchaseConflict(text(receipt.get("message")), map(receipt.get("data")));
    }

    private TrialPurchaseConflict checkTrialConfirmation(long owner, String key, Map<String, Object> storedQuote) {
        trials.requireExternalPaymentConversion(owner);
        var frozen = parse(storedQuote.get("quote_json"));
        var payload = parse(storedQuote.get("payload_json"));
        var current = require(trials.externalPaymentPricing(owner, now(), false, false, Map.of()));
        if (frozen.get(TRIAL_CLAIM_SNAPSHOT) instanceof String claim && !claim.equals(current.get("claimNo"))) {
            throw new BizException(409, "TRIAL_NOT_CONVERTIBLE");
        }
        if ("ACCRUED_B90".equals(frozen.get("trialOffsetBasis"))
                && text(payload.get("quoteVersion")).equals(text(current.get("quoteVersion")))) {
            var currentAmount = (BigDecimal) current.get("amountUsdt");
            if (currentAmount.signum() == 0) {
                throw new BizException(409, "ZERO_PAYMENT_REQUIRES_WALLET");
            }
            requireExternalTrialAmount(currentAmount);
            requireExternalTrialAmount(frozen.get("businessAmountUsdt"));
            return null;
        }
        var rejection = trialQuoteConflict("TRIAL_QUOTE_CHANGED", payload, current);
        db.write("INSERT INTO nx_trial_external_rejection(user_id,command_key,quote_id,receipt_json) VALUES(?,?,?,?)",
                owner, key, storedQuote.get("quote_id"), json(values("message", rejection.getMessage(), "data", rejection.errorData())));
        return rejection;
    }

    public Map<String,Object> create(long owner,String key,String quoteId){
        if(key==null||key.isBlank()||key.length()>128)throw new BizException(422,"IDEMPOTENCY_KEY_REQUIRED");
        var quote = db.one("SELECT kind FROM nx_purchase_payment_quote WHERE quote_id=? AND user_id=?", quoteId, owner);
        if (quote == null) throw new BizException(404, "PURCHASE_PAYMENT_QUOTE_NOT_FOUND");
        var reservation = reserveWithCreationLock(owner, text(quote.get("kind")), key, quoteId);
        if (reservation.get("rejection") instanceof TrialPurchaseConflict rejection) throw rejection;
        var intent = map(reservation.get("intent"));
        if (Boolean.TRUE.equals(reservation.get("winner"))) submit(intent);
        return get(owner, text(intent.get("intent_no")));
    }

    private Map<String, Object> reserveWithCreationLock(long owner, String kind, String key, String quoteId) {
        var source = Objects.requireNonNull(((DataSourceTransactionManager) transactions).getDataSource());
        // A session lock keeps the existing preflight and reservation transactions independent.
        Connection connection = null;
        try {
            connection = source.getConnection();
            if (creationLockCommand(connection, "SELECT GET_LOCK(" + CREATE_LOCK + ", 0)", owner, kind, key) == 0) {
                throw new BizException(409, "PURCHASE_PAYMENT_INTENT_PROCESSING");
            }
            try {
                return reserveIntent(owner, key, quoteId);
            } finally {
                try {
                    if (creationLockCommand(connection, "SELECT RELEASE_LOCK(" + CREATE_LOCK + ")", owner, kind, key) != 1) {
                        throw new SQLException("Purchase creation lock was lost");
                    }
                } catch (SQLException failure) {
                    // The reservation or rejection may already be committed. Preserve its original outcome.
                    if (source instanceof HikariDataSource pooled) pooled.evictConnection(connection);
                    log.warn("Purchase creation lock release failed; discarded lock session");
                }
            }
        } catch (SQLException failure) {
            if (connection != null && source instanceof HikariDataSource pooled) pooled.evictConnection(connection);
            throw new BizException(503, "PURCHASE_PAYMENT_CREATE_UNAVAILABLE");
        } finally {
            JdbcUtils.closeConnection(connection);
        }
    }

    private int creationLockCommand(Connection connection, String statement, long owner, String kind, String key)
            throws SQLException {
        try (var command = connection.prepareStatement(statement)) {
            command.setLong(1, owner);
            command.setString(2, kind);
            command.setString(3, key);
            try (var row = command.executeQuery()) {
                if (row.next()) {
                    int value = row.getInt(1);
                    if (!row.wasNull()) return value;
                }
                throw new SQLException("Purchase creation lock result is unavailable");
            }
        }
    }

    private Map<String, Object> reserveIntent(long owner, String key, String quoteId) {
        var preflight=writeTx(()->createPreflight(owner,key,quoteId));
        if (preflight.rejection() != null) throw preflight.rejection();
        if (preflight.replay() != null) return values("intent", preflight.replay(), "winner", false);
        var originalQuote=preflight.quote();
        if ("TRADE_IN".equals(originalQuote.get("kind"))
                && !CATALOG_PRICE.equals(parse(originalQuote.get("quote_json")).get(TRADEIN_PRICE_BASIS))) {
            throw new BizException(409, "PURCHASE_PAYMENT_PRICING_CHANGED");
        }
        boolean bsc=cregis(originalQuote.get("payment_method"));
        CregisNetwork network=bsc?network(originalQuote.get("payment_method")):null;
        ready(text(originalQuote.get("payment_method")));
        var candidate=bsc?depositService.prepareDedicatedAddress(network):null;
        // HDPay commits the immutable intent before create; BSC atomically dedicates an existing proven pool address.
        return writeTx(()->{
            if(bsc)cregisGate(network,true,true);
            if ("ORDER_PAY".equals(originalQuote.get("kind"))) {
                String orderNo = text(parse(originalQuote.get("payload_json")).get("orderNo"));
                if (db.one("SELECT id FROM nx_order WHERE order_no=? AND user_id=? AND is_deleted=0", orderNo, owner) == null) {
                    throw new BizException(404, "ORDER_NOT_FOUND");
                }
                orders.lockDirectPaymentOrderParticipants(orderNo);
            }
            user(owner,true);var quote=db.one("SELECT * FROM nx_purchase_payment_quote WHERE quote_id=? AND user_id=? FOR UPDATE",quoteId,owner);
            if(quote==null)throw new BizException(404,"PURCHASE_PAYMENT_QUOTE_NOT_FOUND");
            var prior=db.one("SELECT * FROM nx_purchase_payment_intent WHERE user_id=? AND kind=? AND command_key=?",owner,quote.get("kind"),key);
            if(prior!=null){if(!quoteId.equals(prior.get("quote_id")))throw new BizException(409,"IDEMPOTENCY_KEY_CONFLICT");return values("intent",prior,"winner",false);}
            var frozenQuote=parse(quote.get("quote_json"));
            String kind=text(quote.get("kind"));
            var payload=parse(quote.get("payload_json"));
            if ("TRIAL_CONVERT".equals(kind)) {
                var rejection = externalRejection(owner, key, quoteId);
                if (rejection != null) return values("rejection", rejection);
            }
            requireNoActiveIntent(owner, kind, payload, frozenQuote);
            requireUnusedQuote(quoteId);
            requireBankPaymentOpen(text(quote.get("payment_method")), true);
            if ("ORDER_PAY".equals(kind)) requireOrdinaryOrderPayment(owner, payload);
            if ("TRIAL_CONVERT".equals(kind)) {
                var rejection = checkTrialConfirmation(owner, key, quote);
                if (rejection != null) return values("rejection", rejection);
                trials.lockExternalPaymentProduct(owner, text(payload.get("productNo")));
            }
            Instant trialDeadline = "TRIAL_CONVERT".equals(kind) ? trials.requireExternalPaymentConversion(owner) : null;
            Instant pricingAt = Instant.parse(text(frozenQuote.get("pricingAsOf")));
            Instant calculatedDeadline = deadline(kind, payload, pricingAt, trialDeadline);
            requireOpenPaymentWindow(calculatedDeadline, trialDeadline);
            if(!instant(quote.get("expires_at")).isAfter(now()))throw new BizException(409,"PURCHASE_PAYMENT_QUOTE_EXPIRED");
            if(!Boolean.TRUE.equals(frozenQuote.get("paymentFeesConfigured")))throw new BizException(503,"PURCHASE_PAYMENT_FEES_NOT_CONFIGURED");
            // Share the policy mutex with D1 publication until this intent commits its immutable fee snapshot.
            var feeVersion=db.one("SELECT version FROM nx_purchase_payment_policy WHERE id=1 FOR SHARE");
            if(feeVersion==null||number(feeVersion.get("version"))!=number(frozenQuote.get("feePolicyVersion")))
                throw new BizException(409,"PURCHASE_PAYMENT_FEE_POLICY_CHANGED");
            var target=new ReplacementTarget();
            var pricing=pricing(owner, kind, payload, pricingAt, !frozenQuote.containsKey("trialOffsetBasis"),
                    !"ACCRUED_B90".equals(frozenQuote.get("trialOffsetBasis")), true, target, quotaHoldEnabled, null,
                    frozenTrialPolicy(frozenQuote), false, false);
            if(!hash(pricing).equals(quote.get("pricing_hash")))throw new BizException(409,"PURCHASE_PAYMENT_PRICING_CHANGED");
            if ("TRIAL_CONVERT".equals(kind) && frozenQuote.get("businessAmountUsdt") == null) {
                // Legacy quotes without an exact amount rely on the revalidated original business pricing.
                requireExternalTrialAmount(pricing.get("businessAmountUsdt"));
            }
            ready(text(quote.get("payment_method")));
            if ("HDPAY_BANK".equals(quote.get("payment_method"))) bankQuoteRate(readBankQuoteConfig());
            if (!quotaHoldEnabled) {
                checkPurchaseQuota(owner,kind,payload,pricing,target);
            } else if ("ORDER_PAY".equals(kind)) {
                orders.checkExternalPaymentE1(owner, text(pricing.get("orderNo")));
            }
            Instant intentDeadline = quoteDeadline(frozenQuote, calculatedDeadline, trialDeadline);
            requireOpenPaymentWindow(intentDeadline, trialDeadline);
            String no=id("PPI-");
            String quotaJson = quotaHoldEnabled ? quotaHolds.reserve(no, owner, kind, reservationBusiness(kind, pricing),
                    LocalDateTime.ofInstant(now(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS),
                    reservationItems(owner, kind, payload, pricing, target)) : null;
            String bankProvider = "HDPAY_BANK".equals(quote.get("payment_method")) && allPaySelected()
                    ? AllPayPayInGateway.PROVIDER : null;
            db.write("INSERT INTO nx_purchase_payment_intent(intent_no,quote_id,user_id,kind,payment_method,command_key,payload_json,quote_json,pricing_hash,status,expires_at,provider_project,quota_reservation_json,bank_provider) VALUES(?,?,?,?,?,?,?,?,?,'CREATING',?,?,?,?)",
                    no,quoteId,owner,quote.get("kind"),quote.get("payment_method"),key,quote.get("payload_json"),quote.get("quote_json"),quote.get("pricing_hash"),timestamp(intentDeadline),cr.getProjectId(),quotaJson,bankProvider);
            if(bsc){
                depositService.dedicateAddress(candidate,no);
                db.write("UPDATE nx_purchase_payment_intent SET address=?,scan_block=?,status='AWAITING_PAYMENT',version=version+1 WHERE intent_no=?",
                        candidate.address(),candidate.head().number()+1,no);
            }
            return values("intent",db.one(SELECT,no),"winner",!bsc);
        });
    }
    private void submit(Map<String,Object> intent){
        String no=text(intent.get("intent_no"));String method=text(intent.get("payment_method"));
        if(!deadline(intent).isAfter(now())){
            db.write("UPDATE nx_purchase_payment_intent SET status='AWAITING_PAYMENT',reason='PAYMENT_NOT_SUBMITTED',version=version+1,updated_at=NOW(6) WHERE intent_no=? AND status='CREATING'",no);
            return;
        }
        String serverIp = "HDPAY_BANK".equals(method) && !allPayOrder(intent) ? bankProviderServerIp() : null;
        // A crash anywhere after this CAS is an unknown submission; never create another identity.
        if(db.write("UPDATE nx_purchase_payment_intent SET status='SUBMIT_UNKNOWN',version=version+1,updated_at=NOW(6) WHERE intent_no=? AND status='CREATING'",no)!=1)return;
        try{
            if (allPayOrder(intent)) {
                var checkout = allPay.createPurchase(no, purchaseBankAmount(intent));
                db.write("""
                        UPDATE nx_purchase_payment_intent
                           SET payment_url=?,provider_reference=?,status='AWAITING_PAYMENT',version=version+1,updated_at=NOW(6)
                         WHERE intent_no=? AND status='SUBMIT_UNKNOWN'
                        """, checkout.url(), checkout.orderNo(), no);
            } else if("HDPAY_BANK".equals(method)){
                var page=hdGateway.createPayOrder(new HdPayGateway.CreatePayOrder(no,purchaseBankAmount(intent),serverIp));
                if(page==null||!hd.isTrustedPaymentPage(page.url()))throw new BizException(503,"HDPAY_PAYMENT_PAGE_INVALID");
                db.write("UPDATE nx_purchase_payment_intent SET payment_url=?,status='AWAITING_PAYMENT',version=version+1,updated_at=NOW(6) WHERE intent_no=? AND status='SUBMIT_UNKNOWN'",page.url(),no);
            }
        }catch(RuntimeException failure){
            db.write("UPDATE nx_purchase_payment_intent SET reason='PROVIDER_CREATE_OUTCOME_UNKNOWN',updated_at=NOW(6) WHERE intent_no=? AND status='SUBMIT_UNKNOWN'",no);
        }
    }
    public Map<String,Object> lookup(long owner,String kind,String key){
        String intent = intentNoByCommand(owner, kind, key);
        if (intent != null) return get(owner, intent);
        var attempt = db.one("SELECT CAST(IS_USED_LOCK(" + CREATE_LOCK + ") IS NOT NULL AS UNSIGNED) held",
                owner, kind, key);
        // A creation that finished during the read may already have committed its result.
        intent = intentNoByCommand(owner, kind, key);
        if (intent != null) return get(owner, intent);
        if ("TRIAL_CONVERT".equals(kind)) {
            var rejection = externalRejection(owner, key, null);
            if (rejection != null) throw rejection;
        }
        if (number(attempt.get("held")) == 1) throw new BizException(409, "PURCHASE_PAYMENT_INTENT_PROCESSING");
        throw new BizException(404,"PURCHASE_PAYMENT_INTENT_NOT_FOUND");
    }

    private String intentNoByCommand(long owner, String kind, String key) {
        var row = db.one("SELECT intent_no FROM nx_purchase_payment_intent WHERE user_id=? AND kind=? AND command_key=?", owner, kind, key);
        return row == null ? null : text(row.get("intent_no"));
    }

    /**
     * 按本人订单号找回进行中的外部付款单:只读,不改任何付款单/订单状态,也不需要客户端留着原命令键。
     * 订单归属沿用 ORDER_PAY 报价分支的同一判据(他人订单与不存在的订单一样只有 404);
     * 进行中沿用 {@link #activeIntents} 的同一谓词 {@link #IN_PROGRESS}。
     * 回包三态可分:有单回 intentNo + state=IN_PROGRESS;确定没有回 state=NONE 且 intentNo=null;
     * 读取本身失败(非归属 404 的异常)统一 503 PURCHASE_PAYMENT_LOOKUP_UNAVAILABLE,不与「确定没有」混淆。
     */
    public Map<String,Object> activeByOrder(long owner,String orderNo){
        String no=orderNo==null?"":orderNo.trim();
        try{
            if(db.one("SELECT order_no FROM nx_order WHERE order_no=? AND user_id=? AND is_deleted=0",no,owner)==null)
                throw new BizException(404,"ORDER_NOT_FOUND");
            var intent=db.one("SELECT p.intent_no FROM nx_purchase_payment_intent p WHERE p.user_id=? AND p.kind='ORDER_PAY' AND "+IN_PROGRESS
                    +" AND EXISTS(SELECT 1 FROM nx_order o WHERE o.order_no=JSON_UNQUOTE(JSON_EXTRACT(p.payload_json,'$.orderNo')) AND o.order_no=?)"
                    +" ORDER BY p.created_at DESC,p.intent_no DESC LIMIT 1",owner,no);
            return values("orderNo",no,"state",intent==null?"NONE":"IN_PROGRESS","intentNo",intent==null?null:intent.get("intent_no"));
        }catch(BizException refused){throw refused;}
        catch(RuntimeException unavailable){throw new BizException(503,"PURCHASE_PAYMENT_LOOKUP_UNAVAILABLE");}
    }
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> orderTopupFacts(long owner, String orderNo, CregisNetwork network) {
        if (!orderUsdtTopupEnabled) throw new BizException(409, "ORDER_USDT_TOPUP_DISABLED");
        var facts = orders.orderTopupFacts(owner, orderNo.trim());
        Object intentNo = facts.remove("intentNo");
        Map<String,Object> openIntent = null;
        if (intentNo != null) {
            var intent = db.one(SELECT+" AND user_id=?", intentNo, owner);
            if (intent == null) throw new BizException(503, "ORDER_TOPUP_READ_FAILED");
            openIntent = Map.of("intentNo", intentNo, "paymentMethod", intent.get("payment_method"),
                    "paymentAllowed", view(intent, false).get("paymentAllowed"));
        }
        var recharge = policy.rechargePolicy();
        BigDecimal shortfall = new BigDecimal((String) facts.get("shortfallUsdt"));
        BigDecimal suggested = shortfall.signum() == 0 ? BigDecimal.ZERO
                : shortfall.add(recharge.feeUsdt()).max(recharge.minDepositUsdt());
        facts.put("openIntent", openIntent);
        facts.put("network", network.network());
        facts.put("minDepositUsdt", recharge.minDepositUsdt().toPlainString());
        facts.put("depositFeeUsdt", recharge.feeUsdt().toPlainString());
        facts.put("suggestedTransferUsdt", suggested.toPlainString());
        return facts;
    }

    /** Called only after the existing callback verifier accepted the provider signature. */
    public boolean observeHdCallback(HdPayCallbackVerifier.VerifiedCallback callback){
        var row=db.one(SELECT,callback.merchantOrderId());if(row==null)return false;
        if(!"HDPAY_BANK".equals(row.get("payment_method")) || allPayOrder(row))
            throw new BizException(409,"PURCHASE_PAYMENT_CALLBACK_RAIL_CONFLICT");
        refresh(row);return true;
    }
    public String settleAllPay(AllPayPayInGateway.Payment payment) {
        String no = payment.merchantOrderNo();
        Instant observedAt = now();
        tx(() -> {
            var row = db.one(SELECT + " FOR UPDATE", no);
            if (row == null) throw new BizException(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
            if (!"HDPAY_BANK".equals(row.get("payment_method")) || !allPayOrder(row)
                    || "CREATING".equals(row.get("status")) || "PAYMENT_NOT_SUBMITTED".equals(row.get("reason"))) {
                throw new BizException(409, "PURCHASE_PAYMENT_CALLBACK_RAIL_CONFLICT");
            }
            String existingReference = text(row.get("provider_reference"));
            if (!existingReference.isBlank() && !existingReference.equals(payment.orderNo())) {
                throw new BizException(409, "PURCHASE_PAYMENT_PROVIDER_REFERENCE_CONFLICT");
            }
            BigDecimal expected = purchaseBankAmount(row);
            boolean amountMatches = expected.compareTo(payment.originalAmount()) == 0
                    && expected.compareTo(payment.paidAmount()) == 0;
            if (row.get("confirmed_at") != null) {
                var previous = parse(row.get("bank_callback_json"));
                if (payment.originalAmount().compareTo(new BigDecimal(text(previous.get("originalAmount")))) != 0
                        || payment.paidAmount().compareTo(new BigDecimal(text(previous.get("paidAmount")))) != 0) {
                    throw new BizException(409, "PURCHASE_PAYMENT_CALLBACK_AMOUNT_CONFLICT");
                }
                return null;
            }
            // An on-time notification proves payment occurred by the deadline without supplying its exact time.
            boolean receivedBeforeDeadline = observedAt.isBefore(paymentDeadline(row));
            String reason = "PAYMENT_AMOUNT_MISMATCH";
            if (amountMatches) {
                reason = receivedBeforeDeadline ? "" : "PAYMENT_TIME_UNVERIFIED";
            }
            var proof = values("originalAmount", payment.originalAmount().toPlainString(),
                    "paidAmount", payment.paidAmount().toPlainString(), "receivedAt", observedAt.toString(),
                    "signatureHash", hash(payment.signature()));
            db.write("UPDATE nx_purchase_payment_intent SET bank_callback_json=?,confirmed_bank_amount_vnd=? WHERE intent_no=?",
                    json(proof), amountMatches ? payment.paidAmount() : null, no);
            // Preserve the accounting timestamp for on-time confirmations only.
            confirm(no, payment.orderNo(), arrivalReasonAfterQuotaRelease(row, reason),
                    receivedBeforeDeadline ? observedAt : null, observedAt);
            return null;
        });
        var current = db.one(SELECT, no);
        if ("FUNDS_CONFIRMED".equals(current.get("status"))) deliver(no, false);
        return "success";
    }

    private BigDecimal purchaseBankAmount(Map<String, Object> intent) {
        return new BigDecimal(text(parse(intent.get("quote_json")).get("amountVnd")));
    }

    /** Callback ownership is resolved against the dedicated intent address, never the topup pool. */
    public boolean observeBscCallback(Map<String,Object> callback){return observeCregisCallback(callback);}
    public boolean observeCregisCallback(Map<String,Object> callback){
        var network=CregisNetwork.fromAsset(text(callback.get("chain_id")),text(callback.get("token_id")));
        var row=db.one("SELECT * FROM nx_purchase_payment_intent WHERE address=? AND payment_method=? AND provider_project=?",network.normalizeAddress(text(callback.get("address"))),method(network),cr.getProjectId());
        if (row == null) return false;
        if (trialErc20(row) && "1".equals(text(callback.get("status")))) {
            // A verified direct callback bypasses the wallet inbox. Hold until the chain proof is available.
            db.write("""
                    UPDATE nx_purchase_payment_intent
                       SET reason=IF(status='EXPIRED','PAYMENT_TIME_UNVERIFIED',reason),
                           reconciliation_status=IF(status='EXPIRED','QUERY_UNKNOWN','REVIEW'),updated_at=NOW(6)
                     WHERE intent_no=? AND (status='AWAITING_PAYMENT'
                            OR (status='EXPIRED' AND reason='PAYMENT_TIMEOUT' AND reconciliation_status='QUERY_UNKNOWN'))
                       AND confirmed_at IS NULL
                       AND receipt_json IS NULL AND refund_receipt_json IS NULL
                       AND reconciliation_status IN ('PENDING','QUERY_UNKNOWN','OBSERVED_PENDING')
                    """, row.get("intent_no"));
        }
        if ("2".equals(text(callback.get("status")))) {
            holdDirectConflict(network, row, network.normalizeTxid(text(callback.get("txid"))), "PROVIDER_FAILED_HOLD");
        } else refresh(row);
        return true;
    }
    public boolean ownsBscAddress(String address){return ownsCregisAddress(CregisNetwork.BEP20,address);}
    public boolean ownsCregisAddress(CregisNetwork network,String address){
        return db.one("SELECT intent_no FROM nx_purchase_payment_intent WHERE address=? AND payment_method=? AND provider_project=?",network.normalizeAddress(address),method(network),cr.getProjectId())!=null;
    }
    public boolean holdAmbiguousPayment(CregisNetwork network, CregisGateway.DepositRow row) {
        var intent = db.one("SELECT * FROM nx_purchase_payment_intent WHERE address=? AND payment_method=? AND provider_project=?",
                row.address(), method(network), cr.getProjectId());
        return intent != null && holdDirectConflict(network, intent, row.txid(), "TRADE_AMBIGUOUS");
    }

    public Boolean materializeBscProviderRow(CregisGateway.DepositRow incoming){return materializeCregisProviderRow(incoming);}
    /** The provider asset selects the intent rail; the same hex address on another chain is a different owner. */
    public Boolean materializeCregisProviderRow(CregisGateway.DepositRow incoming){
        var network=CregisNetwork.fromAsset(incoming.chainId(),incoming.tokenId());
        var intent=db.one("SELECT * FROM nx_purchase_payment_intent WHERE address=? AND payment_method=? AND provider_project=?",incoming.address(),method(network),cr.getProjectId());
        if (intent == null) return null;
        if (CregisAmount.isDust(incoming.amount())) {
            if (incoming.blockHeight() > chain.finalizedHeight(network, Math.max(15, cr.confirmations(network)))) return false;
            for (var log : chain.scan(network, incoming.blockHeight(), incoming.blockHeight(), List.of(incoming.address()))) {
                if (network.addressEquals(log.address(), incoming.address()) && log.txid().equalsIgnoreCase(incoming.txid())
                        && log.amount().compareTo(incoming.amount())==0) depositService.recordDust(network, log);
            }
            return true;
        }
        if (incoming.status() == 0) return false;
        if (incoming.status() == 2)
            return holdDirectConflict(network, intent, incoming.txid(), "PROVIDER_FAILED_HOLD");
        var matching=chain.scan(network,incoming.blockHeight(),incoming.blockHeight(),List.of(incoming.address())).stream()
                .filter(log->log.txid().equalsIgnoreCase(incoming.txid())&&log.amount().compareTo(incoming.amount())==0).toList();
        if (matching.size()!=1) {
            if (incoming.blockHeight() > chain.finalizedHeight(network, Math.max(15, cr.confirmations(network)))) return false;
            return holdDirectConflict(network, intent, incoming.txid(), "CHAIN_MISMATCH_HOLD");
        }
        var log=matching.get(0);
        if (network == CregisNetwork.BEP20 && log.amount().scale() > CregisAmount.reconciliationScale(network)) {
            // A finalized dust log is evidence for operations only. Do not record a purchase arrival.
            if (log.blockNumber() > chain.finalizedHeight(network, Math.max(15, cr.confirmations(network)))) return false;
            String no = text(intent.get("intent_no"));
            String cid = Long.toString(incoming.cid());
            if (db.one("SELECT id FROM nx_audit_log WHERE action='PURCHASE_PAYMENT_DUST_HOLD' "
                    + "AND resource_type='PURCHASE_PAYMENT_INTENT' AND resource_id=? AND biz_no=? LIMIT 1", no, cid) == null) {
                audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action("PURCHASE_PAYMENT_DUST_HOLD")
                        .resourceType("PURCHASE_PAYMENT_INTENT").resourceId(no).bizNo(cid).userId(number(intent.get("user_id")))
                        .actorType("SYSTEM").actorUsername("system:purchase-payment").result("MANUAL_REVIEW").riskLevel("HIGH")
                        .detail(values("network", network.network(), "txid", log.txid(), "logIndex", log.logIndex(),
                                "address", log.address(), "blockNumber", log.blockNumber(), "rawAmount", log.amount().toPlainString(),
                                "cid", cid, "reason", "AMOUNT_PRECISION_EXCEEDED")).build());
            }
            return true;
        }
        var proof=verifiedArrival(network,intent,log);
        if(proof==null)return directConflict(network, log.txid());
        var fresh=crGateway.provider().depositsByTxid(network,incoming.txid()).stream().filter(row->row.cid()==incoming.cid()&&row.status()==1
                &&network.addressEquals(row.address(),incoming.address())&&row.amount().compareTo(incoming.amount())==0
                &&network.chainId().equals(row.chainId())&&network.tokenMatches(row.tokenId())).toList();
        if(fresh.size()!=1)return holdDirectConflict(network, intent, incoming.txid(), "PROVIDER_MISMATCH_HOLD");
        recordBscArrival(intent,log,proof);refresh(db.one(SELECT,intent.get("intent_no")));return true;
    }
    public Map<String,Object> get(long owner,String no){
        var row=db.one(SELECT+" AND user_id=?",no,owner);if(row==null)throw new BizException(404,"PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        refresh(row);return view(db.one(SELECT,no),false);
    }
    /**
     * B58-BE-01: 本人凭原 intentNo 的只读快照。只按实际 owner 取行并做纯 view 投影：
     * 不调用 refresh（不查供应商、不写 QUERY_UNKNOWN、不关单、不 deliver），因此不建单、不扣款。
     * 既有的 GET /{intentNo} 仍保留主动查单与交付路径，合同不变。
     */
    public Map<String,Object> snapshot(long owner,String no){
        var row=db.one(SELECT+" AND user_id=?",no,owner);
        if(row==null)throw new BizException(404,"PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return view(row,false);
    }
    private void refresh(Map<String,Object> row){
        refresh(row, false);
    }
    private void refresh(Map<String,Object> row, boolean bep20History){
        if(row.get("receipt_json")!=null||row.get("refund_receipt_json")!=null){
            try {
                if(cregis(row.get("payment_method"))){
                    if(row.get("receipt_json")!=null)auditCanonical(row);
                    if (bep20History && chain.bep20BackgroundShouldYield()) return;
                    observeBsc(row, bep20History);
                }else if(row.get("refund_receipt_json")==null && !allPayOrder(row))observeHd(row);
            } catch (RuntimeException unavailable) {
                log.warn("Purchase payment recheck deferred for {}", row.get("intent_no"), unavailable);
            }
            return;
        }
        if (trialCheckoutTimedOut(row) && allPayBankPayment(row)) return;
        Map<String,Object> coveredTrial = null;
        try{
            boolean observed="PAYMENT_NOT_SUBMITTED".equals(row.get("reason"));
            if (!observed) {
                if (allPayOrder(row)) {
                    // An open cashier is usable before the deadline. Only a verified notification proves funds.
                    observed = !"SUBMIT_UNKNOWN".equals(row.get("status")) && now().isBefore(deadline(row));
                }
                else if ("HDPAY_BANK".equals(row.get("payment_method"))) observed = observeHd(row);
                else {
                    if (bep20History && chain.bep20BackgroundShouldYield()) return;
                    observeBsc(row, bep20History);
                    observed = true;
                    if (trialErc20(row) && ("AWAITING_PAYMENT".equals(row.get("status")) || expiredTrialScanPending(row))
                            && !now().isBefore(graceEnd(row.get("payment_method"), deadline(row)))) {
                        var scanned = db.one(SELECT, row.get("intent_no"));
                        observed = trialScanCoveredDeadline(scanned);
                        if (observed) coveredTrial = scanned;
                    }
                }
            }
            if(!observed)reconciliationUnknown(row);
        }catch(RuntimeException unavailable){reconciliationUnknown(row);}

        var current = coveredTrial != null ? coveredTrial : db.one(SELECT,row.get("intent_no"));
        if (trialCheckoutTimedOut(current)) return;
        if(isLateOrderReview(current)||current.get("confirmed_at")==null&&!now().isBefore(graceEnd(current.get("payment_method"),deadline(current)))) {
            if (!trialErc20(current) || coveredTrial != null) expire(current);
        }
        else if(current.get("confirmed_at")!=null&&Set.of("FUNDS_CONFIRMED","MANUAL_REVIEW").contains(text(current.get("status"))))deliver(text(row.get("intent_no")),false);
    }
    private static boolean isLateOrderReview(Map<String,Object> row){
        return "ORDER_PAY".equals(row.get("kind"))&&"MANUAL_REVIEW".equals(row.get("status"))
                &&"PAYMENT_LATE_REVIEW".equals(row.get("reason"))&&row.get("confirmed_at")!=null&&row.get("receipt_json")==null;
    }
    private void reconciliationUnknown(Map<String,Object> row){
        // Ending a commerce order never declares unresolved provider funds settled.
        if (trialErc20(row) || ("TRIAL_CONVERT".equals(row.get("kind")) && allPayBankPayment(row))) {
            db.write("""
                    UPDATE nx_purchase_payment_intent SET reconciliation_status='QUERY_UNKNOWN',updated_at=NOW(6)
                     WHERE intent_no=? AND confirmed_at IS NULL AND receipt_json IS NULL AND refund_receipt_json IS NULL
                       AND status<>'EXPIRED' AND reconciliation_status IN ('PENDING','OBSERVED_PENDING')
                    """, row.get("intent_no"));
            return;
        }
        db.write("UPDATE nx_purchase_payment_intent SET reconciliation_status='QUERY_UNKNOWN',updated_at=NOW(6) WHERE intent_no=? AND confirmed_at IS NULL AND receipt_json IS NULL",row.get("intent_no"));
    }
    private static boolean trialErc20(Map<String,Object> row) {
        return "TRIAL_CONVERT".equals(row.get("kind")) && "CREGIS_USDT_ERC20".equals(row.get("payment_method"));
    }
    private static boolean expiredTrialScanPending(Map<String,Object> row) {
        return trialErc20(row) && "EXPIRED".equals(row.get("status")) && "PAYMENT_TIMEOUT".equals(row.get("reason"))
                && "QUERY_UNKNOWN".equals(row.get("reconciliation_status")) && row.get("quota_reservation_json") == null;
    }
    private static boolean trialCheckoutTimedOut(Map<String,Object> row) {
        return "TRIAL_CONVERT".equals(row.get("kind")) && "EXPIRED".equals(row.get("status"))
                && TRIAL_CHECKOUT_TIMEOUT.equals(row.get("reason"));
    }
    // RPCs stay outside the intent and buyer locks. scan_block is the next unscanned block.
    private boolean trialScanCoveredDeadline(Map<String,Object> row) {
        var network = CregisNetwork.ERC20;
        String address = text(row.get("address"));
        if (!("AWAITING_PAYMENT".equals(row.get("status")) || expiredTrialScanPending(row)) || "REVIEW".equals(row.get("reconciliation_status"))
                || cr.getMode() != CregisProperties.Mode.PROVIDER || number(row.get("provider_project")) != cr.getProjectId()
                || !network.validAddress(address) || row.get("scan_block") == null) return false;
        var allocation = db.one("""
                SELECT allocation_block,allocation_hash FROM nx_cregis_deposit_address
                 WHERE purchase_intent_no=? AND project_id=? AND chain_id=? AND address=?
                   AND purpose='PURCHASE_DIRECT' AND state='DIRECT_PURCHASE'
                """, row.get("intent_no"), cr.getProjectId(), network.chainId(), address);
        if (allocation == null || allocation.get("allocation_block") == null) return false;
        long start = number(allocation.get("allocation_block"));
        long scanned = number(row.get("scan_block")) - 1;
        return scanned > start && scanned == chain.finalizedHeight(network, Math.max(15, cr.confirmations(network)))
                && !chain.blockTime(network, scanned, chain.blockHash(network, scanned)).isBefore(deadline(row))
                && text(allocation.get("allocation_hash")).equalsIgnoreCase(chain.blockHash(network, start))
                && chain.zeroUsdtBalance(network, address);
    }
    private void expire(Map<String,Object> snapshot){
        var expiration=new TransactionTemplate(transactions);
        expiration.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        // Participant discovery may read before waiting for the buyer; later successor checks must be current.
        expiration.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        expiration.execute(status->{
            var row=db.one(SELECT+" FOR UPDATE",snapshot.get("intent_no"));
            if(row==null||row.get("receipt_json")!=null||row.get("refund_receipt_json")!=null)return null;
            boolean lateReview=isLateOrderReview(row);
            if(!lateReview&&(row.get("confirmed_at")!=null||"MANUAL_REVIEW".equals(row.get("status"))))return null;
            String orderNo="ORDER_PAY".equals(row.get("kind"))?text(parse(row.get("payload_json")).get("orderNo")):null;
            // Match issuer/pay/cancel: every ordered participant precedes the buyer mutex.
            if(orderNo!=null)orders.lockDirectPaymentOrderParticipants(orderNo);
            db.one("SELECT id FROM nx_user WHERE id=? FOR UPDATE",row.get("user_id"));
            Instant cutoff=deadline(row);
            if(orderNo!=null){
                // The user mutex makes this a current business-state check without reversing promotion -> order locks.
                var order=db.one("SELECT order_no,created_at,payment_status,order_status FROM nx_order WHERE order_no=? AND user_id=?",orderNo,row.get("user_id"));
                if(order==null)throw new BizException(409,"PURCHASE_PAYMENT_TIMEOUT_ORDER_CONFLICT");
                if(lateReview && "EXPIRED".equals(order.get("payment_status")) && "EXPIRED".equals(order.get("order_status"))){
                    releaseLateOrderQuota(row);
                    return null;
                }
                if(!"PENDING".equals(order.get("payment_status"))||!"PENDING_PAYMENT".equals(order.get("order_status")))return null;
                cutoff=orderDeadline(order);
            }
            if(now().isBefore(lateReview?cutoff:graceEnd(row.get("payment_method"),cutoff)))return null;
            boolean trialCheckout = trialErc20(row) || ("TRIAL_CONVERT".equals(row.get("kind"))
                    && allPayBankPayment(row) && !"PAYMENT_NOT_SUBMITTED".equals(row.get("reason")));
            if (trialCheckout) {
                boolean historical = expiredTrialScanPending(row);
                if ((!historical && (!"AWAITING_PAYMENT".equals(row.get("status")) || !text(row.get("reason")).isBlank()))
                        || !Set.of("PENDING","QUERY_UNKNOWN","OBSERVED_PENDING").contains(text(row.get("reconciliation_status")))
                        || row.get("paid_at") != null || row.get("confirmed_bank_amount_vnd") != null
                        || row.get("bank_callback_json") != null || row.get("refund_transfer_key") != null
                        || db.one("SELECT id FROM nx_purchase_payment_arrival WHERE intent_no=? LIMIT 1", row.get("intent_no")) != null)
                    return null;
                if (allPayBankPayment(row)) {
                    // AllPay has no pull query. Only the issued checkout expires. Funds stay unresolved.
                    if (text(row.get("provider_reference")).isBlank() || allPay == null
                            || !allPay.trustsCheckout(text(row.get("payment_url")))) return null;
                } else {
                    String address = text(row.get("address"));
                    if (row.get("provider_reference") != null || number(row.get("provider_project")) != cr.getProjectId()
                            || !address.equals(snapshot.get("address")) || !Objects.equals(row.get("scan_block"), snapshot.get("scan_block"))
                            || !cutoff.equals(deadline(snapshot))
                            || deposits.hasAddressActivity(CregisNetwork.ERC20, cr.getProjectId(), address)
                            || db.one("""
                                SELECT id FROM nx_cregis_risk_alert WHERE project_id=? AND network='ERC20'
                                   AND address=? AND resolved_at IS NULL LIMIT 1
                                """, cr.getProjectId(), address) != null) return null;
                    if (historical) {
                        // The original timeout already released quota and notified the buyer.
                        db.write("""
                                UPDATE nx_purchase_payment_intent SET reason=?,reconciliation_status='OBSERVED_PENDING',
                                       version=version+1,updated_at=NOW(6)
                                 WHERE intent_no=? AND status='EXPIRED' AND reconciliation_status='QUERY_UNKNOWN'
                                """, TRIAL_CHECKOUT_TIMEOUT, row.get("intent_no"));
                        return null;
                    }
                }
            } else if ("TRIAL_CONVERT".equals(row.get("kind")) && "QUERY_UNKNOWN".equals(row.get("reconciliation_status"))) return null;
            // Trial timeout releases only this intent's quota. Its claim has a separate, claim-scoped payment hold.
            if (!"TRIAL_CONVERT".equals(row.get("kind"))) {
                var active=activeIntents(row.get("user_id"),row.get("kind"),text(row.get("payload_json")),text(row.get("intent_no")));
                if(active.stream().anyMatch(intent->!isLateOrderReview(intent)))return null;
            }
            if (!lateReview && !"EXPIRED".equals(row.get("status"))) {
                int changed = trialCheckout ? db.write("""
                        UPDATE nx_purchase_payment_intent SET status='EXPIRED',reason=?,reconciliation_status=?,
                               version=version+1,updated_at=NOW(6)
                         WHERE intent_no=? AND status='AWAITING_PAYMENT' AND confirmed_at IS NULL
                           AND receipt_json IS NULL AND refund_receipt_json IS NULL
                        """, TRIAL_CHECKOUT_TIMEOUT, trialErc20(row) ? "OBSERVED_PENDING" : "QUERY_UNKNOWN", row.get("intent_no"))
                        : db.write("UPDATE nx_purchase_payment_intent SET status='EXPIRED',reason='PAYMENT_TIMEOUT',expires_at=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND confirmed_at IS NULL AND receipt_json IS NULL AND status IN ('CREATING','SUBMIT_UNKNOWN','AWAITING_PAYMENT')",
                        timestamp(cutoff), row.get("intent_no"));
                if (changed != 1) return null;
                quotaHolds.finish(quotaHolds.read(row), PurchaseQuotaReservation.State.RELEASED, null, "PAYMENT_TIMEOUT");
            }
            if(lateReview)releaseLateOrderQuota(row);
            if(orderNo!=null&&!orders.expireDirectPaymentOrder(number(row.get("user_id")),orderNo))throw new BizException(409,"PURCHASE_PAYMENT_TIMEOUT_ORDER_CONFLICT");
            // A confirmed late payment keeps its evidence and review notification.
            if (!lateReview && (orderNo != null || !"EXPIRED".equals(row.get("status")))) outcome(row,"PAYMENT_TIMEOUT");
            return null;
        });
    }
    private void releaseLateOrderQuota(Map<String,Object> row){
        var reservation=quotaHolds.read(row);
        if(reservation!=null && reservation.state()==PurchaseQuotaReservation.State.HELD)
            quotaHolds.finish(reservation,PurchaseQuotaReservation.State.RELEASED,null,"PAYMENT_LATE_REVIEW");
    }
    private boolean observeHd(Map<String,Object> row){
        if(!hd.ready())return false;String no=text(row.get("intent_no"));var observed=hdGateway.queryPayOrder(no);
        if(observed==null||!no.equals(observed.merchantOrderId())||observed.providerOrderId()==null||!"BANKQR".equalsIgnoreCase(observed.payType()))return false;
        Instant observedAt=now();
        return writeTx(()->{
            var locked=db.one(SELECT+" FOR UPDATE",no);
            if(locked.get("refund_receipt_json")!=null)return true;
            db.write("UPDATE nx_purchase_payment_intent SET reconciliation_status=? WHERE intent_no=? AND confirmed_at IS NULL AND receipt_json IS NULL",observed.orderStatus()==5?"PROVIDER_FAILED":"OBSERVED_PENDING",no);
            if(observed.expirationTime()!=null){
                db.write("UPDATE nx_purchase_payment_intent SET provider_expires_at=? WHERE intent_no=?",timestamp(observed.expirationTime()),no);
                locked.put("provider_expires_at",timestamp(observed.expirationTime()));
            }
            if(observed.orderStatus()==4){
                if(locked.get("provider_reference")!=null&&!observed.providerOrderId().equals(locked.get("provider_reference")))return false;
                if(!"PAYMENT_REFUNDED_REVIEW".equals(locked.get("reason")))
                    confirm(no,observed.providerOrderId(),"PAYMENT_REFUNDED_REVIEW",null,observedAt);
            }
            else if(observed.orderStatus()==3){
                boolean verifiedAmount = observed.paidAt() != null && observed.transAmt() != null
                        && new BigDecimal(text(parse(locked.get("quote_json")).get("amountVnd"))).compareTo(observed.transAmt()) == 0;
                if(locked.get("confirmed_at")!=null){
                    if (verifiedAmount && observed.providerOrderId().equals(locked.get("provider_reference"))
                            && locked.get("paid_at") != null && observed.paidAt().equals(instant(locked.get("paid_at")))) {
                        db.write("UPDATE nx_purchase_payment_intent SET confirmed_bank_amount_vnd=? WHERE intent_no=? AND confirmed_bank_amount_vnd IS NULL",
                                observed.transAmt(), no);
                    }
                    return true;
                }
                String reason=observed.paidAt()!=null&&observed.paidAt().isBefore(instant(locked.get("created_at")))?"PAYMENT_BEFORE_ALLOCATION":
                        observed.transAmt()==null||new BigDecimal(text(parse(locked.get("quote_json")).get("amountVnd"))).compareTo(observed.transAmt())!=0?"PAYMENT_AMOUNT_MISMATCH":arrivalReason(paymentDeadline(locked),graceEnd(locked.get("payment_method"),deadline(locked)),observed.paidAt(),observedAt);
                confirm(no, observed.providerOrderId(), arrivalReasonAfterQuotaRelease(locked, reason),
                        observed.paidAt(), observedAt);
                if (verifiedAmount) {
                    db.write("UPDATE nx_purchase_payment_intent SET confirmed_bank_amount_vnd=? WHERE intent_no=? AND provider_reference=?",
                            observed.transAmt(), no, observed.providerOrderId());
                }
            }else if(observed.orderStatus()==5){
                int changed = db.write("UPDATE nx_purchase_payment_intent SET status='EXPIRED',reason='PAYMENT_FAILED',provider_reference=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND confirmed_at IS NULL AND receipt_json IS NULL AND status IN ('CREATING','SUBMIT_UNKNOWN','AWAITING_PAYMENT')",observed.providerOrderId(),no);
                if (changed == 1) {
                    quotaHolds.finish(quotaHolds.read(locked), PurchaseQuotaReservation.State.RELEASED, null, "PAYMENT_FAILED");
                }
            }else if(observed.orderStatus()==1&&hd.isTrustedPaymentPage(observed.appLink())){
                db.write("UPDATE nx_purchase_payment_intent SET status='AWAITING_PAYMENT',payment_url=?,provider_reference=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND status IN ('CREATING','SUBMIT_UNKNOWN','AWAITING_PAYMENT')",observed.appLink(),observed.providerOrderId(),no);
            }
            return true;
        });
    }
    private void observeBsc(Map<String,Object> row, boolean bep20History){
        var network=network(row.get("payment_method"));
        String address=text(row.get("address"));if(address.isBlank()||cr.getMode()!=CregisProperties.Mode.PROVIDER||number(row.get("provider_project"))!=cr.getProjectId())return;
        long from=number(row.get("scan_block")),head=chain.finalizedHeight(network,Math.max(15,cr.confirmations(network)));
        if(head<from)return;
        // One contiguous range per order. Only finished BEP20 purchases use the larger background window.
        boolean finishedBep20 = bep20History && network == CregisNetwork.BEP20
                && Set.of("DELIVERED","REFUNDED","EXPIRED").contains(text(row.get("status")));
        int blocks = bep20History ? Math.min(finishedBep20 ? chain.bep20PurchaseWindow() : chain.bep20ScanWindow(), 2_000)
                : Math.min(cr.getChainScanBlocks(), 400);
        long to = Math.min(head, from + blocks - 1);
        var transfers = finishedBep20
                ? chain.scanBep20PurchaseHistory(from,to,address)
                : chain.scan(network,from,to,List.of(address));
        for(var incoming:transfers){
            if (!network.addressEquals(address, incoming.address())) {
                deposits.blockAddressIntegrity(cr.getProjectId(), "CREGIS_DIRECT_SCAN_MISMATCH", network + "/" + address);
                throw new IllegalStateException("CREGIS_DIRECT_SCAN_MISMATCH");
            }
            if (CregisAmount.isDust(incoming.amount())) {
                depositService.recordDust(network, incoming);
                continue;
            }
            if (incoming.amount().stripTrailingZeros().scale() > CregisAmount.reconciliationScale(network)) {
                holdDirectConflict(network, row, incoming.txid(), "AMOUNT_PRECISION_EXCEEDED");
                continue;
            }
            var proof = verifiedArrival(network, row, incoming);
            if (proof == null) {
                if (directConflict(network, incoming.txid())) continue;
                return;
            }
            var trades=crGateway.provider().depositsByTxid(network,incoming.txid()).stream().filter(t->t.status()==1&&network.chainId().equals(t.chainId())
                    &&network.tokenMatches(t.tokenId())&&network.addressEquals(address,t.address())&&incoming.amount().compareTo(t.amount())==0).toList();
            if (trades.isEmpty()) return;
            if (trades.size()!=1) {
                holdDirectConflict(network, row, incoming.txid(), "TRADE_AMBIGUOUS");
                continue;
            }
            recordBscArrival(row,incoming,proof);
        }
        db.write("UPDATE nx_purchase_payment_intent SET scan_block=GREATEST(scan_block,?),updated_at=NOW(6) WHERE intent_no=?",to+1,row.get("intent_no"));
    }
    private BscDepositProof.TransferProof verifiedArrival(CregisNetwork network, Map<String,Object> intent,
                                                           BscDepositProof.Observation incoming) {
        if (!network.addressEquals(text(intent.get("address")), incoming.address())) {
            deposits.blockAddressIntegrity(cr.getProjectId(), "CREGIS_DIRECT_SCAN_MISMATCH", network + "/" + incoming.txid());
            throw new IllegalStateException("CREGIS_DIRECT_SCAN_MISMATCH");
        }
        try {
            return chain.verifyExact(network, incoming.txid(), incoming.logIndex(), incoming.address(),
                    incoming.amount(), incoming.blockNumber());
        } catch (IllegalStateException failure) {
            if (!Set.of("CREGIS_BSC_PROOF_INVALID", "CREGIS_TRON_PROOF_INVALID").contains(String.valueOf(failure.getMessage())))
                throw failure;
            holdDirectConflict(network, intent, incoming.txid(), "CHAIN_MISMATCH_HOLD");
            return null;
        }
    }

    private void recordBscArrival(Map<String,Object> intent,BscDepositProof.Observation incoming,BscDepositProof.TransferProof proof){
        var network=network(intent.get("payment_method"));
        String no=text(intent.get("intent_no"));
        var allocation=db.one("SELECT allocation_block,allocation_hash FROM nx_cregis_deposit_address WHERE purchase_intent_no=? AND chain_id=? AND purpose='PURCHASE_DIRECT' AND state='DIRECT_PURCHASE'",no,network.chainId());
        if (allocation==null || !text(allocation.get("allocation_hash")).equalsIgnoreCase(chain.blockHash(network,number(allocation.get("allocation_block"))))) {
            deposits.blockAddressIntegrity(cr.getProjectId(), "CREGIS_DIRECT_ALLOCATION_ANCHOR_INVALID", no);
            throw new BizException(409,"CREGIS_DIRECT_ALLOCATION_ANCHOR_INVALID");
        }
        if (incoming.blockNumber() <= number(allocation.get("allocation_block"))) {
            deposits.insertChainRiskAlert(cr.getProjectId(), "direct-before-" + network.network() + "-" + incoming.txid()
                    + "-" + incoming.logIndex(), "P0", "PROVIDER_ORPHAN", "BEFORE_ALLOCATION,intent=" + no,
                    incoming.txid(), incoming.address(), network.network());
            return;
        }
        tx(()->{
            var locked=db.one(SELECT+" FOR UPDATE",no);
            if (directConflict(network, incoming.txid())) return null;
            int inserted=db.write("INSERT IGNORE INTO nx_purchase_payment_arrival(intent_no,provider_project,chain_id,txid,log_index,amount,block_number,block_hash,confirmations,from_address,status) VALUES(?,?,?,?,?,?,?,?,?,?,'CONFIRMED')",no,cr.getProjectId(),network.chainId(),incoming.txid(),incoming.logIndex(),incoming.amount(),proof.blockNumber(),proof.blockHash(),proof.confirmations(),proof.fromAddress());
            if(inserted==1){
                if ("PAYMENT_REORG_REVIEW".equals(locked.get("reason"))) {
                    db.write("UPDATE nx_purchase_payment_arrival SET status='MANUAL_REVIEW' WHERE provider_project=? AND chain_id=? AND txid=? AND log_index=?",cr.getProjectId(),network.chainId(),incoming.txid(),incoming.logIndex());
                    return null;
                }
                if(locked.get("refund_receipt_json")!=null){
                    db.write("UPDATE nx_purchase_payment_arrival SET status='MANUAL_REVIEW' WHERE provider_project=? AND chain_id=? AND txid=? AND log_index=?",cr.getProjectId(),network.chainId(),incoming.txid(),incoming.logIndex());
                    db.write("UPDATE nx_purchase_payment_intent SET status='MANUAL_REVIEW',reason='PAYMENT_AFTER_REFUND_REVIEW',reconciliation_status='REVIEW',version=version+1,updated_at=NOW(6) WHERE intent_no=?",no);
                    outcome(locked,"MANUAL_REVIEW");
                    return null;
                }
                Instant paidAt=chain.blockTime(network,proof.blockNumber(),proof.blockHash()),observedAt=now();
                BigDecimal expected=new BigDecimal(text(parse(locked.get("quote_json")).get("totalUsdt")));
                String reason=incoming.amount().compareTo(expected)!=0?"PAYMENT_AMOUNT_MISMATCH":arrivalReason(paymentDeadline(locked),graceEnd(locked.get("payment_method"),deadline(locked)),paidAt,observedAt);
                if(locked.get("confirmed_at")!=null)reason="PAYMENT_MULTIPLE_ARRIVALS";
                reason = arrivalReasonAfterQuotaRelease(locked, reason);
                if(!reason.isBlank())db.write("UPDATE nx_purchase_payment_arrival SET status='MANUAL_REVIEW' WHERE provider_project=? AND chain_id=? AND txid=? AND log_index=?",cr.getProjectId(),network.chainId(),incoming.txid(),incoming.logIndex());
                confirm(no,incoming.txid()+":"+incoming.logIndex(),reason,paidAt,observedAt);
            }return null;
        });
    }
    private boolean directConflict(CregisNetwork network, String txid) {
        return db.one("SELECT id FROM nx_cregis_risk_alert WHERE project_id=? AND network=? AND txid=? "
                + "AND kind IN ('DIRECT_CONFLICT','DEPOSIT_CONFLICT') AND resolved_at IS NULL LIMIT 1",
                cr.getProjectId(),network.network(),txid) != null;
    }

    private boolean holdDirectConflict(CregisNetwork network, Map<String,Object> intent, String txid, String reason) {
        tx(() -> {
            deposits.lockProvisionGate();
            db.one("SELECT id FROM nx_user WHERE id=? FOR UPDATE",intent.get("user_id"));
            var locked = db.one(SELECT + " FOR UPDATE",intent.get("intent_no"));
            deposits.insertChainRiskAlert(cr.getProjectId(), "direct-" + network.network() + "-" + txid, "P1",
                    "DIRECT_CONFLICT", reason + ",intent=" + intent.get("intent_no"), txid, text(intent.get("address")), network.network());
            db.write("UPDATE nx_purchase_payment_arrival SET status='MANUAL_REVIEW' WHERE intent_no=? AND txid=?",intent.get("intent_no"),txid);
            if (locked.get("receipt_json") != null && !"PAYMENT_REORG_REVIEW".equals(locked.get("reason"))
                    && text(locked.get("provider_reference")).startsWith(txid + ":")) {
                db.write("UPDATE nx_purchase_payment_intent SET status='MANUAL_REVIEW',reason='PAYMENT_REORG_REVIEW',version=version+1,updated_at=NOW(6) WHERE intent_no=?",intent.get("intent_no"));
                outcome(locked,"MANUAL_REVIEW");
                audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action("PURCHASE_PAYMENT_REORG_REVIEW").resourceType("PURCHASE_PAYMENT_INTENT")
                        .resourceId(text(intent.get("intent_no"))).userId(number(intent.get("user_id"))).actorType("SYSTEM").actorUsername("system:purchase-payment")
                        .result("MANUAL_REVIEW").riskLevel("HIGH").detail(values("txid",txid,"reason",reason,"providerReference",locked.get("provider_reference"))).build());
            }
            return null;
        });
        return true;
    }

    private void auditCanonical(Map<String,Object> intent){
        var network=network(intent.get("payment_method"));
        if("PAYMENT_REORG_REVIEW".equals(intent.get("reason")))return;
        for(var arrival:db.rows("SELECT * FROM nx_purchase_payment_arrival WHERE intent_no=?",intent.get("intent_no"))){
            if (!text(intent.get("provider_reference")).equals(arrival.get("txid") + ":" + arrival.get("log_index"))) continue;
            var proof=chain.inspectCanonical(network,text(arrival.get("txid")),(int)number(arrival.get("log_index")),text(intent.get("address")),
                    new BigDecimal(text(arrival.get("amount"))),number(arrival.get("block_number")),text(arrival.get("block_hash")),
                    arrival.get("from_address")==null?null:text(arrival.get("from_address")));
            if(proof==null)continue;
            var current=proof.canonical();
            boolean changed=proof.positivelyVerifiedAbsent()||current!=null&&(current.logIndex()!=number(arrival.get("log_index"))
                    ||current.blockNumber()!=number(arrival.get("block_number"))||!current.blockHash().equalsIgnoreCase(text(arrival.get("block_hash"))));
            if(!changed)continue;
            holdDirectConflict(network, intent, text(arrival.get("txid")), "CHAIN_REORG@" + proof.checkedHead());
        }
    }
    private String arrivalReasonAfterQuotaRelease(Map<String, Object> locked, String reason) {
        if (trialCheckoutTimedOut(locked) && reason.isBlank()) return "PAYMENT_LATE_REVIEW";
        var reservation = quotaHolds.read(locked);
        // Release prevents delivery without replacing specific review reasons on trials and ordinary AllPay orders.
        Object kind = locked.get("kind");
        boolean keepSpecificReason = "TRIAL_CONVERT".equals(kind) || ("ORDER_PAY".equals(kind) && allPayOrder(locked));
        return reservation != null && reservation.state() == PurchaseQuotaReservation.State.RELEASED
                && (!keepSpecificReason || reason.isBlank())
                ? "PAYMENT_LATE_REVIEW" : reason;
    }

    private void confirm(String no,String reference,String reason,Instant paidAt,Instant observedAt){
        db.write("UPDATE nx_purchase_payment_intent SET provider_reference=COALESCE(provider_reference,?),reconciliation_status=?,paid_at=COALESCE(paid_at,?),confirmed_at=COALESCE(confirmed_at,?),status=?,reason=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND (receipt_json IS NULL OR ?<>'')",reference,reason.isBlank()?"CONFIRMED":"REVIEW",paidAt==null?null:timestamp(paidAt),timestamp(observedAt),reason.isBlank()?"FUNDS_CONFIRMED":"MANUAL_REVIEW",reason,no,reason);
        if(!reason.isBlank())outcome(db.one(SELECT,no),"MANUAL_REVIEW");
    }
    private void deliver(String no,boolean explicit){
        var before=db.one(SELECT,no);
        if(before==null||before.get("refund_receipt_json")!=null||!verifyFunds(before))return;
        boolean joined=org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        var delivery=new TransactionTemplate(transactions);delivery.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        delivery.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        try{delivery.execute(status->{
            testCloudAdmission.lock();
            if(cregis(before.get("payment_method")))cregisGate(network(before.get("payment_method")),false,true);
            var intent=db.one(SELECT+" FOR UPDATE",no);
            if(intent==null||intent.get("receipt_json")!=null||intent.get("refund_receipt_json")!=null||intent.get("confirmed_at")==null)return null;
            if(NON_DELIVERABLE_FUNDS.contains(text(intent.get("reason"))))return null;
            if(!explicit&&"MANUAL_REVIEW".equals(intent.get("status")))return null;
            var reservation = quotaHolds.read(intent);
            if (reservation != null && reservation.state() == PurchaseQuotaReservation.State.RELEASED) return null;
            if (reservation != null && reservation.state() != PurchaseQuotaReservation.State.HELD) {
                throw PurchaseQuotaReservation.conflict();
            }
            long owner=number(intent.get("user_id"));String kind=text(intent.get("kind"));var payload=parse(intent.get("payload_json"));
            if("ORDER_PAY".equals(kind))orders.lockDirectPaymentOrderParticipants(text(payload.get("orderNo")));
            user(owner,true);var quote=parse(intent.get("quote_json"));
            boolean legacyTrialQuote=!quote.containsKey("trialOffsetBasis");
            boolean legacyTrialVersion = !"ACCRUED_B90".equals(quote.get("trialOffsetBasis"));
            boolean legacyTradeinPricing = !CATALOG_PRICE.equals(quote.get(TRADEIN_PRICE_BASIS));
            var trialPolicy = frozenTrialPolicy(quote);
            Instant pricingAt = Instant.parse(text(quote.get("pricingAsOf")));
            String trialClaimNo;
            if ("TRIAL_CONVERT".equals(kind)) {
                var currentClaim = trials.currentExternalPaymentClaim(owner);
                trialClaimNo = trialClaimNo(quote, currentClaim);
                if (currentClaim == null || !currentClaim.claimNo().equals(trialClaimNo)) {
                    throw new BizException(409, "TRIAL_NOT_CONVERTIBLE");
                }
            } else {
                trialClaimNo = null;
            }
            // Fulfilment checks the replacement source under the existing submission rules.
            var pricing = pricing(owner, kind, payload, pricingAt, legacyTrialQuote, legacyTrialVersion,
                    false, null, false, reservation, trialPolicy, false, legacyTradeinPricing);
            if (!hash(pricing).equals(intent.get("pricing_hash"))) throw new BizException(409,"PURCHASE_PAYMENT_PRICING_CHANGED");
            if (reservation != null) {
                if (!reservation.businessId().equals(reservationBusiness(kind, pricing))) throw PurchaseQuotaReservation.conflict();
                if ("ORDER_PAY".equals(kind)) quotaHolds.requireOrder(reservation, owner, text(pricing.get("orderNo")));
            }
            Instant paidAt = instant(intent.get("paid_at") == null ? intent.get("confirmed_at") : intent.get("paid_at"));
            var result = VerifiedPurchasePayment.settle(owner, text(intent.get("payment_method")), no,
                    money(quote.get("subtotalUsdt")), pricingAt, paidAt,
                    () -> fulfil(owner, kind, payload, no, legacyTrialQuote, legacyTrialVersion, reservation,
                            trialClaimNo, trialPolicy, legacyTradeinPricing));
            Object receipt=require(result);
            Map<String,Object> canonical=jsonMapper.convertValue(receipt,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
            canonical.put("walletDebitUsdt","0.00");canonical.put("amountUsdt",quote.get("businessAmountUsdt"));
            canonical.put("paidTotalUsdt",quote.get("totalUsdt"));
            canonical.put("paymentSubtotalUsdt",quote.get("subtotalUsdt"));canonical.put("roundingAdjustmentUsdt",quote.get("roundingAdjustmentUsdt"));
            canonical.put("paymentMethod",intent.get("payment_method"));canonical.put("paymentRail",intent.get("payment_method"));
            String orderNo=text(canonical.get("orderNo"));
            if(orderNo.isBlank())throw new BizException(409,"PURCHASE_PAYMENT_RECEIPT_INVALID");
            quotaHolds.finish(reservation, PurchaseQuotaReservation.State.CONSUMED, orderNo, "External purchase settlement");
            LocalDateTime bookedPaidAt = LocalDateTime.ofInstant(paidAt, BUSINESS_ZONE);
            if(db.write("UPDATE nx_order SET payment_no=?,paid_at=CASE WHEN order_type='TRIAL_CONVERT' THEN ? ELSE paid_at END,updated_at=NOW(6) WHERE order_no=? AND user_id=? AND payment_status='PAID'",
                    no,bookedPaidAt,orderNo,owner)!=1)
                throw new BizException(409,"PURCHASE_PAYMENT_ORDER_LINK_CONFLICT");
            if(db.write("INSERT INTO nx_payment_record(payment_no,order_no,user_id,provider,provider_payment_id,amount_usdt,currency,payment_status,signature_status,raw_callback,paid_at,created_at,updated_at,is_deleted) VALUES(?,?,?,?,?,?,'USDT','PAID','VERIFIED',?,?,NOW(6),NOW(6),0)",
                    no,orderNo,owner,allPayOrder(intent) ? AllPayPayInGateway.PROVIDER : intent.get("payment_method"),intent.get("provider_reference"),quote.get("businessAmountUsdt"),
                    json(values("intentNo",no,"quoteId",intent.get("quote_id"),"paymentMethod",intent.get("payment_method"))),
                    bookedPaidAt.truncatedTo(ChronoUnit.SECONDS))!=1)
                throw new BizException(409,"PURCHASE_PAYMENT_RECORD_CONFLICT");
            if(db.write("UPDATE nx_purchase_payment_intent SET status='DELIVERED',reason='',receipt_json=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND status IN ('FUNDS_CONFIRMED','MANUAL_REVIEW')",json(canonical),no)!=1)throw new BizException(409,"PURCHASE_PAYMENT_DELIVERY_CONFLICT");
            outcome(db.one(SELECT,no),"DELIVERED");
            audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action("PURCHASE_PAYMENT_DELIVERED").resourceType("PURCHASE_PAYMENT_INTENT")
                    .resourceId(no).bizNo(no).userId(owner).actorType("SYSTEM").actorUsername("system:purchase-payment")
                    .result("SUCCESS").riskLevel("HIGH").detail(values("paymentMethod",intent.get("payment_method"),"quote",quote,"providerReference",intent.get("provider_reference"))).build());
            return null;
        });}catch(RuntimeException failure){
            if(joined)throw failure;
            String code=failure.getMessage();if(code==null||!code.matches("[A-Z0-9_:]{1,128}"))code="PURCHASE_PAYMENT_DELIVERY_BLOCKED";
            String reason=code;
            tx(()->{int changed=db.write("UPDATE nx_purchase_payment_intent SET status='MANUAL_REVIEW',reconciliation_status='REVIEW',reason=?,version=version+1,updated_at=NOW(6) WHERE intent_no=? AND confirmed_at IS NOT NULL AND status<>'DELIVERED' AND refund_receipt_json IS NULL",reason,no);if(changed==1)outcome(db.one(SELECT,no),"MANUAL_REVIEW");return null;});
        }
    }
    private boolean verifyFunds(Map<String,Object> intent){
        if(intent.get("confirmed_at")==null)return false;
        try{
            if (allPayOrder(intent)) {
                return intent.get("paid_at") != null && !text(intent.get("provider_reference")).isBlank()
                        && intent.get("confirmed_bank_amount_vnd") != null
                        && purchaseBankAmount(intent).compareTo(new BigDecimal(text(intent.get("confirmed_bank_amount_vnd")))) == 0;
            }
            if("HDPAY_BANK".equals(intent.get("payment_method"))){
                var fresh=hdGateway.queryPayOrder(text(intent.get("intent_no")));
                return fresh!=null&&fresh.orderStatus()==3&&text(intent.get("intent_no")).equals(fresh.merchantOrderId())
                        &&text(intent.get("provider_reference")).equals(fresh.providerOrderId())&&"BANKQR".equalsIgnoreCase(fresh.payType())
                        &&fresh.transAmt()!=null&&new BigDecimal(text(parse(intent.get("quote_json")).get("amountVnd"))).compareTo(fresh.transAmt())==0;
            }
            var network=network(intent.get("payment_method"));
            var arrivals=db.rows("SELECT * FROM nx_purchase_payment_arrival WHERE intent_no=? AND chain_id=?",intent.get("intent_no"),network.chainId());
            if(arrivals.size()!=1||number(intent.get("provider_project"))!=cr.getProjectId())return false;
            var incoming=arrivals.get(0);String txid=text(incoming.get("txid"));BigDecimal amount=new BigDecimal(text(incoming.get("amount")));
            if (directConflict(network, txid)) return false;
            var proof=chain.verifyExact(network,txid,(int)number(incoming.get("log_index")),text(intent.get("address")),amount,number(incoming.get("block_number")));
            if(proof==null||!proof.blockHash().equalsIgnoreCase(text(incoming.get("block_hash"))))return false;
            var trades=crGateway.provider().depositsByTxid(network,txid).stream().filter(t->t.status()==1&&network.chainId().equals(t.chainId())
                    &&network.tokenMatches(t.tokenId())&&network.addressEquals(text(intent.get("address")),t.address())&&amount.compareTo(t.amount())==0).toList();
            return trades.size()==1&&amount.compareTo(new BigDecimal(text(parse(intent.get("quote_json")).get("totalUsdt"))))==0;
        }catch(RuntimeException unavailable){return false;}
    }
    private ApiResult<?> fulfil(long owner,String kind,Map<String,Object> payload,String no,boolean legacyTrialQuote, boolean legacyTrialVersion, PurchaseQuotaReservation reservation,
            String trialClaimNo, Map<String, String> trialPolicy, boolean legacyTradeinPricing){
        return switch(kind){
            case "ORDER_PAY"->orders.settleVerifiedExternal(owner,text(payload.get("orderNo")),reservation);
            case "TRADE_IN"->tradeins.settleVerifiedExternal(owner,"TRADE_IN",no,jsonMapper.convertValue(payload,AppTradeinSubmitRequest.class),null,null,reservation,legacyTradeinPricing);
            case "CAPACITY_REPLACE"->tradeins.settleVerifiedExternal(owner,"CAPACITY_REPLACE",no,null,jsonMapper.convertValue(payload,AppCapacityReplaceSubmitRequest.class),null,reservation);
            case "CAPACITY_KEEP"->tradeins.settleVerifiedExternal(owner,"CAPACITY_KEEP",no,null,null,jsonMapper.convertValue(payload,AppCapacityKeepSubmitRequest.class),reservation);
            case "TRIAL_CONVERT"->trials.settleVerifiedExternal(owner,text(payload.get("productNo")),new BigDecimal(text(payload.get("expectedAmountUsdt"))),text(payload.get("quoteVersion")),legacyTrialQuote,legacyTrialVersion,reservation,trialClaimNo,trialPolicy);
            default->throw new BizException(422,"PURCHASE_PAYMENT_KIND_INVALID");
        };
    }
    @Scheduled(fixedDelayString="${nexion.finance.purchase-payment-observe-ms:30000}")
    public void scheduled(){
        // Failed and confirmed-late intents can still own a live commerce deadline.
        String live="""
                p.status IN ('CREATING','SUBMIT_UNKNOWN','AWAITING_PAYMENT','FUNDS_CONFIRMED') OR (
                    p.kind='ORDER_PAY' AND p.receipt_json IS NULL
                    AND ((p.status='EXPIRED' AND p.confirmed_at IS NULL)
                         OR (p.status='MANUAL_REVIEW' AND p.reason='PAYMENT_LATE_REVIEW' AND p.confirmed_at IS NOT NULL))
                    AND EXISTS(SELECT 1 FROM nx_order o WHERE o.order_no=JSON_UNQUOTE(JSON_EXTRACT(p.payload_json,'$.orderNo'))
                        AND o.user_id=p.user_id AND o.is_deleted=0 AND o.payment_status='PENDING' AND o.order_status='PENDING_PAYMENT')
                )
                """;
        observeBatch(db.rows("SELECT p.* FROM nx_purchase_payment_intent p WHERE "+live+" ORDER BY COALESCE(p.observed_at,p.created_at),p.intent_no LIMIT 50"), false);
        // Only finished commerce results use the separate historical financial-reconciliation quota.
        // Filter before LIMIT so busy BEP20 addresses cannot occupy the other networks' entire batch.
        String yieldBep20 = chain.bep20BackgroundShouldYield()
                ? " AND NOT (p.payment_method='CREGIS_USDT_BSC' AND (p.receipt_json IS NOT NULL OR p.refund_receipt_json IS NOT NULL OR p.status='EXPIRED'))"
                : "";
        observeBatch(db.rows("SELECT p.* FROM nx_purchase_payment_intent p WHERE NOT ("+live+")"+yieldBep20
                +" ORDER BY COALESCE(p.observed_at,p.created_at),p.intent_no LIMIT 10"), true);
    }
    private void observeBatch(List<Map<String,Object>> rows, boolean historical){
        for(var row:rows){
            boolean bep20History = historical && "CREGIS_USDT_BSC".equals(row.get("payment_method"))
                    && (row.get("receipt_json") != null || row.get("refund_receipt_json") != null
                        || "EXPIRED".equals(row.get("status")));
            // Yield before refresh so an unattempted check changes neither the order nor its queue position.
            if (bep20History && chain.bep20BackgroundShouldYield()) continue;
            try {
                refresh(row, bep20History);
            } catch (RuntimeException unavailable) {
                log.warn("Purchase payment observation deferred type={}", unavailable.getClass().getSimpleName());
            } finally {
                db.write("UPDATE nx_purchase_payment_intent SET observed_at=NOW(6) WHERE intent_no=?",row.get("intent_no"));
            }
        }
    }
    @Transactional(readOnly = true)
    public Map<String,Object> records(String status, String method, Long userId, String keyword, int page, int size,
            BusinessDateWindow date, ReadScope scope, Long advisorAdminId) {
        int limit = Math.min(100, Math.max(1, size));
        int number = Math.max(1, page);
        String state = "".equals(status) ? null : status;
        String rail = "".equals(method) ? null : method;
        String search = keyword == null || keyword.isBlank() ? null : keyword.trim();
        long total = db.countRecords(state, rail, userId, search, date, scope, advisorAdminId);
        var rows = db.records(state, rail, userId, search, date, scope, advisorAdminId, limit, (long) (number - 1) * limit);
        Map<String, List<Map<String,Object>>> arrivals = new HashMap<>();
        if (!rows.isEmpty()) {
            for (var arrival : db.recordArrivals(rows.stream().map(row -> text(row.get("intent_no"))).toList())) {
                var detail = new LinkedHashMap<>(arrival);
                arrivals.computeIfAbsent(text(detail.remove("intent_no")), key -> new ArrayList<>()).add(detail);
            }
        }
        Set<String> enabledNetworks = rows.stream().anyMatch(row -> cregis(row.get("payment_method")))
                ? enabledPurchaseNetworks() : Set.of();
        var items = rows.stream().map(row -> view(row, true, networkOpen(row.get("payment_method"), enabledNetworks),
                arrivals.getOrDefault(text(row.get("intent_no")), List.of()))).toList();
        return values("items", items, "total", total, "pageNum", number, "pageSize", limit);
    }

    public Map<String,Object> detail(String no) {
        return detail(no, null, null);
    }

    @Transactional(readOnly = true)
    public Map<String,Object> detail(String no, ReadScope scope, SupportOwnershipService ownership) {
        var row = requireIntent(no, true);
        if (scope != null && !ownership.canReadCustomerOrder(scope, ((Number) row.get("user_id")).longValue()))
            throw new BizException(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return view(row, true);
    }

    private Map<String,Object> requireIntent(String no) {
        return requireIntent(no, false);
    }

    private Map<String,Object> requireIntent(String no, boolean admin) {
        var row = admin ? db.adminRecord(no) : db.one(SELECT, no);
        if (row == null) throw new BizException(404, "PURCHASE_PAYMENT_INTENT_NOT_FOUND");
        return row;
    }

    private boolean isRefundCloseoutCandidate(Map<String,Object> row) {
        return row.get("confirmed_at") != null
                && row.get("receipt_json") == null
                && row.get("refund_receipt_json") == null
                && Set.of("FUNDS_CONFIRMED", "MANUAL_REVIEW").contains(text(row.get("status")));
    }

    private String refundMethod(Map<String,Object> row) {
        if (!isRefundCloseoutCandidate(row)) return null;
        if (!allPayBankPayment(row)) return "EXTERNAL_PROOF";
        // A signed amount-mismatch callback also sets confirmed_at, but does not prove the quoted funds.
        if (!(row.get("confirmed_bank_amount_vnd") instanceof BigDecimal received) || received.signum() <= 0
                || row.get("bank_callback_json")==null || text(row.get("provider_reference")).isBlank()) return null;
        var quote = parse(row.get("quote_json"));
        String total = text(quote.get("totalUsdt"));
        String vnd = text(quote.get("amountVnd"));
        return total.matches("[0-9]{1,12}(\\.[0-9]{1,6})?") && new BigDecimal(total).signum() > 0
                && vnd.matches("[0-9]{1,18}") && received.compareTo(new BigDecimal(vnd)) == 0 ? "WALLET" : null;
    }

    /** Close a wallet refund or record proof of an already completed external refund. */
    public Map<String,Object> closeRefunded(String no, String key, Map<String,Object> request) {
        return recordRefund(no, key, request, false);
    }

    /** Record proof for reporting while preserving an already fulfilled purchase and its receipt. */
    public Map<String,Object> recordDeliveredRefund(String no, String key, Map<String,Object> request) {
        return recordRefund(no, key, request, true);
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> recordRefund(String no, String key, Map<String,Object> request, boolean delivered) {
        PurchasePaymentPolicyService.reason(request);
        String reason=text(request.get("reason")).trim();
        String actorId=AdminActorResolver.subjectId();
        if(actorId==null)throw new BizException(401,"ADMIN_AUTH_REQUIRED");
        Object version=request.get("expectedVersion");
        if(!(version instanceof Integer || version instanceof Long)||number(version)<0)
            throw new BizException(422,"PURCHASE_PAYMENT_REFUND_VERSION_REQUIRED");
        String actor=AdminActorResolver.resolve("admin:"+actorId);
        String commandScope = delivered ? "D1:PURCHASE_REFUND_EVIDENCE:" : "D1:PURCHASE_REFUND_CLOSEOUT:";
        // The original rail is immutable. Ignore external proof and amount fields for its wallet refund.
        var commandRequest = !delivered && allPayBankPayment(requireIntent(no))
                ? values("expectedVersion",version,"reason",reason) : request;
        return commands.executeRetained(commandScope+actorId,key,
                hash(values("intentNo",no,"request",commandRequest)),Map.class,()->{
            var row=db.one(SELECT+" FOR UPDATE",no);
            if(row==null)throw new BizException(404,"PURCHASE_PAYMENT_INTENT_NOT_FOUND");
            if(row.get("refund_receipt_json")!=null)throw new BizException(409,"PURCHASE_PAYMENT_REFUND_ALREADY_CLOSED");
            if(number(row.get("version"))!=number(version))throw new BizException(409,"PURCHASE_PAYMENT_REFUND_VERSION_CONFLICT");
            String method = refundMethod(row);
            boolean eligible = delivered
                    ? row.get("receipt_json") != null && row.get("paid_at") != null && row.get("confirmed_at") != null
                    : method != null;
            if(!eligible)
                throw new BizException(409,"PURCHASE_PAYMENT_REFUND_NOT_ELIGIBLE");
            boolean walletRefund = "WALLET".equals(method);
            String auditNo = walletRefund ? text(row.get("intent_no")) : no;
            var proof = walletRefund ? null : refundProof(row,request,delivered);
            SupportFundJournalFacade.Before before = null;
            long owner=number(row.get("user_id"));
            String orderNo="ORDER_PAY".equals(row.get("kind"))?text(parse(row.get("payload_json")).get("orderNo")):null;
            if(!delivered) {
                if (orderNo != null) {
                    try {
                        orders.lockDirectPaymentOrderParticipants(orderNo);
                    } catch (BizException unavailable) {
                        if (walletRefund && "PROMOTION_RESOURCE_NOT_FOUND".equals(unavailable.getMessage())
                                && db.lockRefundWalletOwner(owner) == null) {
                            throw new BizException(409, PurchasePaymentMapper.REFUND_OWNER_UNAVAILABLE);
                        }
                        throw unavailable;
                    }
                }
                if (walletRefund) {
                    if (db.lockRefundWalletOwner(owner) == null)
                        throw new BizException(409, PurchasePaymentMapper.REFUND_OWNER_UNAVAILABLE);
                    if (objectLocks.countActiveByTarget("C","user",Long.toString(owner)) > 0
                            || orderNo != null && objectLocks.countActiveByTarget("E","device_order",orderNo) > 0)
                        throw new BizException(409,"OBJECT_LOCKED_BY_A2");
                    var wallet = fx.findUsdtWalletForUpdate(owner);
                    if (wallet == null) throw new BizException(409, PurchasePaymentMapper.REFUND_WALLET_UNAVAILABLE);
                    before = refundFunds.begin(owner);
                    proof = creditWalletRefund(row, owner, orderNo, actor, number(wallet.get("version")));
                } else {
                    db.one("SELECT id FROM nx_user WHERE id=? FOR UPDATE",owner);
                }
            }
            String refundKey=proof.containsKey("txid")?proof.get("chainId")+":"+proof.get("txid")+":"+proof.get("logIndex"):null;
            proof.putAll(values("closedAt",now().toString(),"reason",reason,"adminId",actorId));
            try {
                int changed=delivered ? db.write("""
                        UPDATE nx_purchase_payment_intent SET refund_receipt_json=?,refund_transfer_key=?,
                            version=version+1,updated_at=NOW(6)
                        WHERE intent_no=? AND version=? AND confirmed_at IS NOT NULL
                          AND receipt_json IS NOT NULL AND refund_receipt_json IS NULL
                        """,json(proof),refundKey,no,number(version)) : db.write("""
                        UPDATE nx_purchase_payment_intent SET status='REFUNDED',reason='PAYMENT_REFUNDED',
                            reconciliation_status='REFUNDED',refund_receipt_json=?,refund_transfer_key=?,
                            version=version+1,updated_at=NOW(6)
                        WHERE intent_no=? AND version=? AND confirmed_at IS NOT NULL
                          AND receipt_json IS NULL AND refund_receipt_json IS NULL
                        """,json(proof),refundKey,no,number(version));
                if(changed!=1)throw new BizException(409,"PURCHASE_PAYMENT_REFUND_VERSION_CONFLICT");
            } catch(org.springframework.dao.DuplicateKeyException used) {
                throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_ALREADY_USED");
            }
            if(!delivered) {
                quotaHolds.finish(quotaHolds.read(row),PurchaseQuotaReservation.State.RELEASED,null,"PAYMENT_REFUNDED");
                if(orderNo!=null && activeIntents(owner,row.get("kind"),text(row.get("payload_json")),no).isEmpty())
                    orders.closeRefundedDirectPaymentOrder(owner,orderNo);
            }
            audit.recordRequired(AuditLogWriteRequest.builder().action(delivered
                            ? "PURCHASE_PAYMENT_REFUND_EVIDENCE_RECORDED" : "PURCHASE_PAYMENT_REFUND_CLOSED")
                    .resourceType("PURCHASE_PAYMENT_INTENT").resourceId(auditNo).bizNo(auditNo).userId(owner)
                    .actorType("ADMIN").actorId(Long.parseLong(actorId)).actorUsername(actor)
                    .riskLevel("HIGH").result("SUCCESS").detail(proof).build());
            if (walletRefund) refundFunds.record(before, auditNo, owner, proof);
            return view(requireIntent(no, true), true);
        });
    }

    private Map<String,Object> creditWalletRefund(Map<String,Object> row, long owner, String orderNo, String actor, long walletVersion) {
        String no = text(row.get("intent_no"));
        BigDecimal amount = new BigDecimal(text(parse(row.get("quote_json")).get("totalUsdt")));
        if (db.write("""
                UPDATE nx_user_wallet SET usdt_available=usdt_available+?,version=version+1,updated_at=NOW()
                 WHERE user_id=? AND version=? AND is_deleted=0
                """,amount,owner,walletVersion) != 1)
            throw new BizException(409,"PURCHASE_PAYMENT_REFUND_WALLET_CONFLICT");
        walletLedger.postLedgerEntryWithActualBalance(no,owner,SupportPurchaseRefundFundSource.BUSINESS_TYPE,"USDT","IN",
                amount,"SUCCESS","AllPay purchase payment refunded to wallet");
        treasury.recordPurchaseRefundReserve(no,amount,actor);
        var ledger = db.one("""
                SELECT id FROM nx_wallet_ledger WHERE user_id=? AND biz_no=? AND biz_type='PURCHASE_PAYMENT_REFUND'
                  AND asset='USDT' AND direction='IN' AND status='SUCCESS' AND is_deleted=0
                """,owner,no);
        if (ledger == null) throw new IllegalStateException("PURCHASE_PAYMENT_REFUND_LEDGER_MISSING");
        long ledgerId = number(ledger.get("id"));
        return values("method","WALLET","channel","WALLET","provider",AllPayPayInGateway.PROVIDER,
                "currency","USDT","amount",amount.toPlainString(),"billNo",AppWalletBillsService.billNo(ledgerId),
                "walletLedgerId",Long.toString(ledgerId),"walletLedgerNo",no,"orderNo",orderNo);
    }

    private Map<String,Object> refundProof(Map<String,Object> row, Map<String,Object> request, boolean delivered) {
        if ("HDPAY_BANK".equals(row.get("payment_method"))) {
            if (delivered || allPayOrder(row)) throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_UNAVAILABLE");
            HdPayGateway.PayOrder observed;
            try { observed=hdGateway.queryPayOrder(text(row.get("intent_no"))); }
            catch(HdPayGatewayException unavailable) { throw new BizException(503,"PURCHASE_PAYMENT_REFUND_PROOF_UNAVAILABLE"); }
            if(observed==null||observed.orderStatus()!=4||!text(row.get("intent_no")).equals(observed.merchantOrderId())
                    ||text(row.get("provider_reference")).isBlank()||!text(row.get("provider_reference")).equals(observed.providerOrderId())
                    ||!"BANKQR".equalsIgnoreCase(observed.payType())||observed.transAmt()==null
                    ||new BigDecimal(text(parse(row.get("quote_json")).get("amountVnd"))).compareTo(observed.transAmt())!=0)
                throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
            return values("channel","HDPAY","currency","VND","amount",observed.transAmt().toPlainString(),
                    "providerOrderId",observed.providerOrderId(),"providerStatus",observed.orderStatus());
        }
        var network=network(row.get("payment_method"));
        String txid=text(request.get("refundTxid")).trim();
        Object logIndex=request.get("refundLogIndex");
        if(!network.validTxid(txid)||!(logIndex instanceof Integer index)||index<0)
            throw new BizException(422,"PURCHASE_PAYMENT_REFUND_TRANSFER_REQUIRED");
        txid=network.normalizeTxid(txid);
        var arrivals=db.rows("SELECT * FROM nx_purchase_payment_arrival WHERE intent_no=?",row.get("intent_no"));
        if(arrivals.size()!=1||cr.getProjectId()<=0||number(row.get("provider_project"))!=cr.getProjectId())
            throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
        var arrival=arrivals.get(0);
        String paymentAddress=text(row.get("address"));
        String payer=text(arrival.get("from_address"));
        var amount=new BigDecimal(text(arrival.get("amount")));
        BigDecimal returned = amount;
        if (delivered && request.get("refundAmountUsdt") != null) {
            String rawAmount = text(request.get("refundAmountUsdt"));
            if (!rawAmount.matches("[0-9]{1,12}(\\.[0-9]{1,6})?")) {
                throw new BizException(422,"PURCHASE_PAYMENT_REFUND_AMOUNT_INVALID");
            }
            returned = new BigDecimal(rawAmount);
            if (returned.signum() <= 0 || returned.compareTo(amount) > 0) {
                throw new BizException(422,"PURCHASE_PAYMENT_REFUND_AMOUNT_INVALID");
            }
            BigDecimal principal = new BigDecimal(text(parse(row.get("quote_json")).get("businessAmountUsdt")));
            if (returned.compareTo(amount) < 0 && returned.compareTo(principal) > 0) {
                throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
            }
        }
        if(!network.chainId().equals(text(arrival.get("chain_id")))||number(arrival.get("provider_project"))!=cr.getProjectId()
                ||!network.validAddress(payer)||!network.validAddress(paymentAddress)
                ||db.one("""
                        SELECT id FROM nx_cregis_deposit_address
                         WHERE project_id=? AND chain_id=? AND purchase_intent_no=? AND address=?
                           AND purpose='PURCHASE_DIRECT' AND state='DIRECT_PURCHASE'
                        """,cr.getProjectId(),network.chainId(),row.get("intent_no"),paymentAddress)==null)
            throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
        BscDepositProof.TransferProof incoming;
        BscDepositProof.TransferProof refund;
        try {
            incoming=chain.verifyExact(network,text(arrival.get("txid")),(int)number(arrival.get("log_index")),
                    paymentAddress,amount,number(arrival.get("block_number")));
            refund=chain.verifyExact(network,txid,index,payer,returned,null);
        } catch(IllegalStateException invalid) {
            throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
        }
        if(incoming==null||refund==null||!incoming.blockHash().equalsIgnoreCase(text(arrival.get("block_hash")))
                ||!network.addressEquals(payer,incoming.fromAddress())||refund.blockNumber()<=incoming.blockNumber()
                ||network.addressEquals(payer,paymentAddress)||!network.addressEquals(paymentAddress,refund.fromAddress()))
            throw new BizException(409,"PURCHASE_PAYMENT_REFUND_PROOF_MISMATCH");
        return values("channel","CREGIS","currency","USDT","amount",returned.toPlainString(),
                "chainId",network.chainId(),"txid",txid,"logIndex",index,"blockNumber",refund.blockNumber(),
                "blockHash",refund.blockHash(),"fromAddress",refund.fromAddress(),"toAddress",payer,
                "arrivalTxid",arrival.get("txid"),"arrivalLogIndex",arrival.get("log_index"));
    }
    @SuppressWarnings("unchecked")
    public Map<String,Object> revalidate(String no,String key,Map<String,Object> request){
        PurchasePaymentPolicyService.reason(request);String actor=AdminActorResolver.resolve("admin");
        return commands.executeRetained("D1:PURCHASE_REVALIDATE:"+actor,key,hash(values("intentNo",no,"request",request)),Map.class,()->{
            testCloudAdmission.lock();
            var snapshot=db.one(SELECT,no);
            if(snapshot!=null&&cregis(snapshot.get("payment_method")))cregisGate(network(snapshot.get("payment_method")),false,true);
            var row=db.one(SELECT+" FOR UPDATE",no);if(row==null)throw new BizException(404,"PURCHASE_PAYMENT_INTENT_NOT_FOUND");
            if(row.get("refund_receipt_json")!=null)throw new BizException(409,"PURCHASE_PAYMENT_REFUND_ALREADY_CLOSED");
            if(number(row.get("version"))!=number(request.get("expectedVersion")))throw new BizException(409,"PURCHASE_PAYMENT_REVALIDATE_VERSION_CONFLICT");
            refresh(row);deliver(no,true);var result=view(requireIntent(no, true),true);
            audit.recordRequired(AuditLogWriteRequest.builder().action("PURCHASE_PAYMENT_REVALIDATE").resourceType("PURCHASE_PAYMENT_INTENT").resourceId(no)
                    .actorType("ADMIN").actorUsername(actor).riskLevel("HIGH").result("SUCCESS").detail(values("reason",request.get("reason"),"result",result)).build());
            return result;
        });
    }
    private Set<String> enabledPurchaseNetworks() {
        if (cr.getMode() != CregisProperties.Mode.PROVIDER || !cr.isDepositEnabled() || !cr.isDepositCreditEnabled())
            return Set.of();
        return new HashSet<>(db.rows("""
                SELECT n.network FROM nx_cregis_network_switch n JOIN nx_cregis_provision_gate g ON g.id=1
                WHERE n.deposit_enabled=1 AND g.state='IDLE' AND g.assign_enabled=1 AND g.credit_enabled=1
                """).stream().map(row -> text(row.get("network"))).toList());
    }

    private boolean networkOpen(Object method, Set<String> enabledNetworks) {
        if (!cregis(method)) return true;
        var network = network(method);
        return cr.depositNetworkEnabled(network) && enabledNetworks.contains(network.network());
    }

    private Map<String,Object> view(Map<String,Object> row, boolean admin) {
        Object method = row.get("payment_method");
        boolean networkOpen = !cregis(method) || networkOpen(method, enabledPurchaseNetworks());
        var arrivals = admin ? db.rows(
                "SELECT txid,log_index,CAST(amount AS CHAR) amount,block_number,block_hash,confirmations,status FROM nx_purchase_payment_arrival WHERE intent_no=? ORDER BY id",
                row.get("intent_no")) : List.<Map<String,Object>>of();
        return view(row, admin, networkOpen, arrivals);
    }

    private Map<String,Object> view(Map<String,Object> row, boolean admin, boolean networkOpen,
            List<Map<String,Object>> arrivals) {
        var result=parse(row.get("quote_json"));result.putAll(values("intentNo",row.get("intent_no"),"commandKey",row.get("command_key"),"status",row.get("status"),
                "reason",row.get("reason"),"version",row.get("version"),"expiresAt",deadline(row).toString(),"deadlineAt",deadline(row).toString(),"confirmationGraceEndsAt",graceEnd(row.get("payment_method"),deadline(row)).toString()));
        result.remove(TRIAL_CLAIM_SNAPSHOT);
        result.remove(TRADEIN_PRICE_BASIS);
        result.remove("trialPricingPolicy");
        result.remove("trialDeviceName");
        result.remove("trialImageSku");
        result.remove("trialImageAssetId");
        result.remove("trialImageObjectKey");
        if ("TRIAL_CONVERT".equals(row.get("kind"))) {
            result.put("claimNo", parse(row.get("quote_json")).get(TRIAL_CLAIM_SNAPSHOT));
            if (trialCheckoutTimedOut(row)) result.put("reason", "PAYMENT_TIMEOUT");
            if ("EXPIRED".equals(row.get("status")) && row.get("confirmed_at") == null
                    && (trialCheckoutTimedOut(row) || !"QUERY_UNKNOWN".equals(row.get("reconciliation_status")))) {
                result.put("trialPurchaseOutcome", "UNPAID_TERMINAL");
            } else if (lateTrialPaymentCanReselect(text(row.get("intent_no")), text(row.get("payment_method")), deadline(row), paymentDeadline(row),
                    text(row.get("reason")), text(row.get("status")), row.get("paid_at") == null ? null : instant(row.get("paid_at")),
                    row.get("confirmed_at") == null ? null : instant(row.get("confirmed_at")), now())) {
                result.put("trialPurchaseOutcome", "LATE_PAYMENT_REVIEW");
            }
        }
        if(row.get("provider_expires_at")!=null)result.put("expirationTime",instant(row.get("provider_expires_at")).toString());
        if(row.get("payment_url")!=null&&"AWAITING_PAYMENT".equals(row.get("status"))&&now().isBefore(paymentDeadline(row)))result.put("paymentUrl",row.get("payment_url"));
        if(row.get("address")!=null&&(admin||row.get("refund_receipt_json")==null&&networkOpen&&now().isBefore(paymentDeadline(row))))result.put("address",row.get("address"));
        result.put("paymentAllowed",networkOpen&&"AWAITING_PAYMENT".equals(row.get("status"))&&now().isBefore(paymentDeadline(row)));
        result.put("fulfilmentStatus",row.get("receipt_json")==null?"NOT_DELIVERED":"DELIVERED");
        if(row.get("receipt_json")!=null){
            var receipt=parse(row.get("receipt_json"));
            receipt.put("paidTotalUsdt",result.get("totalUsdt"));
            result.put("receipt",receipt);
        }
        result.put("reconciliationStatus",row.get("reconciliation_status"));
        if(row.get("refund_receipt_json")!=null && row.get("receipt_json")==null) {
            result.put("refundStatus","REFUNDED");
            // Installed App and PC clients only accept their existing payment status enum.
            if(!admin||"REFUNDED".equals(row.get("status")))
                result.putAll(values("status","MANUAL_REVIEW","reason","PAYMENT_REFUNDED_REVIEW","reconciliationStatus","REFUNDED"));
            if(admin)result.put("refundReceipt",parse(row.get("refund_receipt_json")));
        }
        if(admin && row.get("receipt_json")!=null && row.get("refund_receipt_json")!=null)
            result.put("refundReceipt",parse(row.get("refund_receipt_json")));
        if(admin)result.putAll(values("userId",text(row.get("user_id")),"request",parse(row.get("payload_json")),"providerReference",row.get("provider_reference"),
                "providerActualFeeUsdt",row.get("provider_actual_fee_usdt")==null?null:new BigDecimal(text(row.get("provider_actual_fee_usdt"))).toPlainString(),
                "createdAt",row.get("created_at")==null?null:instant(row.get("created_at")).toString(),"updatedAt",row.get("updated_at")==null?null:instant(row.get("updated_at")).toString()));
        if (admin && allPayOrder(row)) {
            result.put("bankProvider", AllPayPayInGateway.PROVIDER);
            if (row.get("bank_callback_json") != null) result.put("bankCallback", parse(row.get("bank_callback_json")));
        }
        if(admin) {
            String method = refundMethod(row);
            String blocked = "WALLET".equals(method) ? (String) row.get("refund_wallet_block_reason") : null;
            result.put("refundCloseoutEligible", method != null && blocked == null);
            result.put("refundMethod", blocked == null ? method : null);
            result.put("refundCloseoutBlockedReason", blocked);
            result.put("arrivals",arrivals);
        }
        return result;
    }
}
