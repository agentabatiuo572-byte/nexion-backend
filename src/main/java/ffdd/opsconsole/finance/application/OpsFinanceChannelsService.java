package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.finance.cregis.CregisDepositService;
import ffdd.opsconsole.finance.cregis.CregisDepositSwitchService;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.finance.cregis.CregisPayoutControl;
import ffdd.opsconsole.finance.cregis.CregisProperties;
import ffdd.opsconsole.finance.hdpay.HdPayHostedDepositService;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutReadiness;
import ffdd.opsconsole.finance.hdpay.HdPayProperties;
import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import ffdd.opsconsole.finance.purchase.PurchasePaymentPolicyService;
import ffdd.opsconsole.finance.purchase.PurchasePaymentService;
import ffdd.opsconsole.platform.application.OpsAuditCenterService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** Read-only D8 projection. Each source is queried only for its authorized business fields. */
@Service
@RequiredArgsConstructor
public class OpsFinanceChannelsService {
    private static final Map<String,Object> NO_ACCESS = Map.of("state", "NO_ACCESS");
    private static final Map<String,Object> NOT_PROVIDED = Map.of("state", "NOT_PROVIDED");
    private static final Map<String,Object> READ_FAILED = Map.of("state", "READ_FAILED");
    private static final Map<String,Object> NONE = Map.of("state", "NONE");
    private static final Map<String,Object> AVAILABLE = Map.of("state", "AVAILABLE");
    private static final Map<String,Object> CLIENT_UNAVAILABLE = conclusion("UNAVAILABLE", "CLIENT_CHANNEL_NOT_OPEN");

    private final AppVietQrIntentService vietQr;
    private final HdPayHostedDepositService hostedDeposit;
    private final CregisDepositService deposits;
    private final CregisDepositSwitchService cregisSwitches;
    private final CregisPayoutControl cregisPayout;
    private final CregisDepositMapper cregisMapper;
    private final CregisProperties cregis;
    private final HdPayProperties hdPay;
    private final HdPayPayoutReadiness payoutReadiness;
    private final BankAccountRoutingGate bankRouting;
    private final PayoutVndConfigService payoutConfig;
    private final BankChannelOperatorPolicy operators;
    private final PurchasePaymentPolicyService purchasePolicy;
    private final PurchasePaymentService purchase;
    private final WithdrawalNetworkPolicy withdrawal;
    private final OpsAuditCenterService audit;
    private final PlatformConfigFacade config;

    public Map<String,Object> overview(Set<String> grants) {
        boolean d1 = grants.contains("finance_d1_read");
        boolean d5 = grants.contains("finance_d5_read");
        boolean d7 = grants.contains("finance_d7_read");
        boolean readJ1 = grants.contains("emergency_j1_read");
        boolean readA2 = grants.contains("platform_a2_read");
        var withdrawalGate = !(readJ1 || d5 || d7) ? NO_ACCESS : switch (withdrawal.withdrawalGateStatus()) {
            case ENABLED -> known(true);
            case DISABLED -> known(false);
            case UNKNOWN -> READ_FAILED;
        };
        var payout = d1 ? cregisPayout.readSharedCapability() : Map.<String,Object>of();
        var payoutCapabilities = d5 ? cregisPayout.networkCapabilities(cregisPayout.readPolicyCapability())
                : List.<Map<String,Object>>of();
        var depositStates = d1 ? deposits.operatorNetworkStatuses() : List.<CregisDepositService.DepositNetworkStatus>of();
        var cregisProposals = d1 ? cregisProposals() : Map.<String,Map<String,Object>>of();
        var auditProposals = readA2 && (d5 || d7) ? auditProposals() : Map.<String,Map<String,Object>>of();
        Map<String,Object> auditDefault = !readA2 ? NO_ACCESS : auditProposals.getOrDefault("*", NONE);
        boolean orderTopup = d1 && purchase.orderUsdtTopupEnabled();
        boolean purchaseTopup = d1 && purchase.purchaseUsdtTopupEnabled();
        var directUsdt = d1 && !(orderTopup && purchaseTopup) ? purchase.directUsdtStatuses()
                : Map.<CregisNetwork, PurchasePaymentService.DirectUsdtStatus>of();

        var rows = new ArrayList<Map<String,Object>>();
        rows.add(row("BANK", d1 ? bankDeposit() : hiddenCell(),
                d7 ? bankWithdrawal(withdrawalGate, auditProposals.getOrDefault("BANK", auditDefault)) : hiddenCell(),
                d1 ? bankOrder() : hiddenCell()));
        for (CregisNetwork network : CregisNetwork.values()) {
            String name = network.network();
            boolean trc20 = network == CregisNetwork.TRC20;
            var deposit = depositStates.stream().filter(item -> name.equals(item.network())).findFirst().orElse(null);
            var depositConclusion = deposit == null ? NO_ACCESS : conclusion(deposit.state(), deposit.reason());
            var depositCell = deposit == null ? hiddenCell() : cell(deposit.operatorSwitch(), depositConclusion,
                    trc20 ? CLIENT_UNAVAILABLE : depositConclusion, pending(cregisProposals, name));
            var direct = directUsdt.get(network);
            var directConclusion = direct == null ? NOT_PROVIDED : conclusion(direct.state(), direct.reason());
            var orderCell = d1 ? usdtOrderPayment(trc20, orderTopup, purchaseTopup,
                    deposit == null ? NOT_PROVIDED : depositConclusion, directConclusion) : hiddenCell();
            var withdrawCell = d5 ? tokenWithdrawal(network, payoutCapabilities, d1, withdrawalGate,
                    auditProposals.getOrDefault(name, auditDefault)) : hiddenCell();
            rows.add(row(name, depositCell, withdrawCell, orderCell));
        }
        var cregisGate = d1 ? read(() -> {
            var gate = cregisMapper.provisionGate();
            return gate == null ? NOT_PROVIDED : gate;
        }) : NO_ACCESS;
        var payoutSwitch = cregisGate.containsKey("version") || cregisGate.containsKey("payoutEnabled")
                ? knownSwitch(cregisGate.get("payoutEnabled"), cregisGate.get("version")) : cregisGate;
        var publicPayout = d1 ? cell(payoutSwitch, payoutCapability(payout), payoutCapability(payout),
                pending(cregisProposals, "GLOBAL_PAYOUT")) : hiddenCell();
        var deployment = Map.of("orderUsdtTopupEnabled", d1 ? known(orderTopup) : NO_ACCESS,
                "purchaseUsdtTopupEnabled", d1 ? known(purchaseTopup) : NO_ACCESS,
                "publicPayoutEnabled", d1 ? known(cregis.isPayoutEnabled()) : NO_ACCESS,
                "cregisMode", d1 ? known(cregis.getMode().name()) : NO_ACCESS,
                "bankPayInProvider", d1 ? read(() -> known(purchase.bankPayInProvider())) : NO_ACCESS,
                "hdPayMode", d1 ? known(hdPay.getMode().name()) : NO_ACCESS);
        return Map.of("rows", rows, "j1", readJ1 ? withdrawalGate : NO_ACCESS, "publicPayout", publicPayout, "deployment", deployment,
                "cregisProvisionGate", cregisGate,
                "usdtOrderPaymentBasis", d1 ? known(orderTopup && purchaseTopup ? "FOLLOWS_USDT_DEPOSIT" : "BY_ORDER_KIND") : NO_ACCESS);
    }

    private static Map<String,Object> usdtOrderPayment(boolean trc20, boolean orderTopup, boolean purchaseTopup,
                                                        Map<String,Object> topup, Map<String,Object> direct) {
        var order = trc20 ? CLIENT_UNAVAILABLE : orderTopup ? topup : direct;
        var purchase = trc20 ? CLIENT_UNAVAILABLE : purchaseTopup ? topup : direct;
        var common = order.equals(purchase) ? order : NOT_PROVIDED;
        var result = new HashMap<>(cell(NOT_PROVIDED, trc20 ? topup : common, common, NOT_PROVIDED));
        result.put("routes", Map.of(
                "orderPay", Map.of("route", orderTopup && !trc20 ? "WALLET_TOPUP" : "CREGIS_DIRECT", "conclusion", order),
                "purchase", Map.of("route", purchaseTopup && !trc20 ? "WALLET_TOPUP" : "CREGIS_DIRECT", "conclusion", purchase)));
        return result;
    }

    private Map<String,Object> bankDeposit() {
        var toggle = read(vietQr::operatorChannelSwitch);
        var readiness = read(() -> {
            var response = hostedDeposit.paymentConfig();
            if (response.getCode() != 0 || !(response.getData().get("vietQr") instanceof Map<?,?> deposit)
                    || !(deposit.get("minDepositUsdt") instanceof BigDecimal minimum)
                    || !(deposit.get("maxDepositUsdt") instanceof BigDecimal maximum) || minimum.compareTo(maximum) > 0) {
                return READ_FAILED;
            }
            return known(hostedDeposit.newOrderProviderReady());
        });
        var result = switchResult(toggle, "VIETQR_CHANNEL_UNAVAILABLE");
        if (result == null) result = readinessResult(readiness, "HDPAY_CONFIGURATION_INCOMPLETE");
        return cell(toggle, readiness, result, NOT_PROVIDED);
    }

    private Map<String,Object> bankWithdrawal(Map<String,Object> j1, Map<String,Object> proposal) {
        var toggle = operatorSwitch(operators::withdrawal);
        var readiness = read(() -> known(payoutReadiness.read()));
        var result = operatorResult(toggle, "BANK_WITHDRAWAL_CHANNEL_UNAVAILABLE");
        if (result == null && !bankRouting.contractConfirmed()) {
            result = conclusion("UNAVAILABLE", "BANK_ROUTING_IDENTITY_UNVERIFIED");
        }
        if (result == null) {
            var configStatus = read(() -> payoutConfig.overview().getCode() == 0 ? known(true) : READ_FAILED);
            result = READ_FAILED.equals(configStatus) ? conclusion("READ_FAILED", "BANK_WITHDRAWAL_CONFIG_UNAVAILABLE") : AVAILABLE;
            if (AVAILABLE.equals(result)) result = readinessResult(readiness, "BANK_WITHDRAWAL_CHANNEL_UNAVAILABLE");
            if (AVAILABLE.equals(result)) result = j1Result(j1);
        }
        return cell(toggle, readiness, result, proposal);
    }

    private Map<String,Object> bankOrder() {
        var toggle = operatorSwitch(operators::purchase);
        var result = operatorResult(toggle, "PURCHASE_PAYMENT_FEES_NOT_CONFIGURED");
        String reason = purchase.bankPaymentUnavailableReason();
        var readiness = reason == null ? known(true) : readFailure(reason) ? READ_FAILED : known(false);
        if (result == null) {
            var configured = read(() -> known(Boolean.TRUE.equals(purchasePolicy.channel("HDPAY_BANK").get("configured"))));
            result = readinessResult(configured, "PURCHASE_PAYMENT_FEES_NOT_CONFIGURED");
            if (AVAILABLE.equals(result) && reason != null) {
                result = conclusion(readFailure(reason) ? "READ_FAILED" : "UNAVAILABLE", reason);
            }
        }
        return cell(toggle, readiness, result, NOT_PROVIDED);
    }

    private Map<String,Object> tokenWithdrawal(CregisNetwork network, List<Map<String,Object>> capabilities, boolean readPublicPayout,
                                               Map<String,Object> j1, Map<String,Object> proposal) {
        String name = network.network();
        var toggle = read(() -> config.activeValue("withdrawal." + name.toLowerCase(Locale.ROOT) + ".enabled")
                .map(value -> switch (value.trim().toLowerCase(Locale.ROOT)) {
                    case "true", "1", "on" -> known(true);
                    case "false", "0", "off" -> known(false);
                    default -> READ_FAILED;
                }).orElse(NOT_PROVIDED));
        var readiness = capabilities.stream().filter(item -> name.equals(item.get("network")))
                .findFirst().map(OpsFinanceChannelsService::payoutCapability).orElse(READ_FAILED);
        if (!readPublicPayout && "SWITCH_OFF".equals(readiness.get("reason"))) {
            readiness = conclusion("UNAVAILABLE", "PROVIDER_PAYOUT_UNAVAILABLE");
        }
        var result = operatorResult(toggle, "NETWORK_SWITCH_OFF");
        if (result == null) {
            result = j1Result(j1);
            if (AVAILABLE.equals(result)) result = readiness;
        }
        if (network == CregisNetwork.TRC20) result = CLIENT_UNAVAILABLE;
        return cell(toggle, readiness, result, proposal);
    }

    private Map<String,Map<String,Object>> cregisProposals() {
        try {
            var result = new HashMap<String,Map<String,Object>>();
            for (var proposal : cregisSwitches.cases()) {
                if (!"MAKER_DONE".equals(proposal.get("status"))) continue;
                String name = (String) proposal.get("network");
                Object value = proposal.get(name == null ? "payoutEnabled" : "creditEnabled");
                if (value != null) result.putIfAbsent(name == null ? "GLOBAL_PAYOUT" : name,
                        proposal("CREGIS", String.valueOf(proposal.get("id")), enabled(value)));
            }
            return result;
        } catch (DataAccessException unavailable) {
            return Map.of("*", READ_FAILED);
        }
    }

    private Map<String,Map<String,Object>> auditProposals() {
        try {
            var result = new HashMap<String,Map<String,Object>>();
            for (var ticket : audit.visiblePendingFinanceProposals()) {
                var command = ticket.command();
                if (command == null || !"D".equals(command.domain()) || command.params() == null
                        || !(command.params().get("values") instanceof Map<?,?> values)) continue;
                if ("d7_payout_vnd_channel_enable".equals(command.op()) && values.get("enabled") instanceof Boolean next) {
                    result.putIfAbsent("BANK", proposal("A2", ticket.operationId(), next));
                }
                if ("d5_withdrawal_limits".equals(command.op()) && values.get("networkEnabled") instanceof Map<?,?> networks) {
                    var changes = ticket.withdrawalConfigChanges();
                    com.fasterxml.jackson.databind.JsonNode before = null;
                    if (changes != null) {
                        for (var change : changes) {
                            if ("networkEnabled".equals(change.path("field").asText())) before = change.path("before");
                        }
                    }
                    for (var network : CregisNetwork.values()) {
                        String key = network.network().toLowerCase(Locale.ROOT);
                        if (networks.get(key) instanceof Boolean next && (before == null || before.path(key).asBoolean() != next)) {
                            result.putIfAbsent(network.network(), proposal("A2", ticket.operationId(), next));
                        }
                    }
                }
            }
            return result;
        } catch (DataAccessException unavailable) {
            return Map.of("*", READ_FAILED);
        }
    }

    private static Map<String,Object> payoutCapability(Map<String,Object> capability) {
        if (Boolean.TRUE.equals(capability.get("enabled"))) return AVAILABLE;
        String reason = (String) capability.get("disabledReason");
        return conclusion(readFailure(reason) ? "READ_FAILED" : "UNAVAILABLE", reason);
    }

    private static boolean readFailure(String reason) {
        return reason != null && Set.of("CHAIN_PROOF_UNAVAILABLE", "PROVIDER_CAPABILITY_UNAVAILABLE",
                "PURCHASE_PAYMENT_BANK_READ_FAILED").contains(reason);
    }

    private static Map<String,Object> j1Result(Map<String,Object> field) {
        if (NO_ACCESS.equals(field)) return NO_ACCESS;
        if (READ_FAILED.equals(field)) return conclusion("READ_FAILED", "WITHDRAWAL_KILL_SWITCH_UNAVAILABLE");
        return Boolean.TRUE.equals(field.get("value")) ? AVAILABLE : conclusion("UNAVAILABLE", "WITHDRAWAL_KILL_SWITCH_DISABLED");
    }

    private static Map<String,Object> switchResult(Map<String,Object> toggle, String disabledReason) {
        if (READ_FAILED.equals(toggle)) return conclusion("READ_FAILED", "OPERATOR_SWITCH_UNAVAILABLE");
        return Boolean.FALSE.equals(toggle.get("value")) ? conclusion("UNAVAILABLE", disabledReason) : null;
    }

    private static Map<String,Object> operatorResult(Map<String,Object> toggle, String disabledReason) {
        return NOT_PROVIDED.equals(toggle) ? conclusion("READ_FAILED", "OPERATOR_SWITCH_NOT_PROVIDED")
                : switchResult(toggle, disabledReason);
    }

    private static Map<String,Object> readinessResult(Map<String,Object> readiness, String disabledReason) {
        if (READ_FAILED.equals(readiness)) return conclusion("READ_FAILED", "CHANNEL_CONFIGURATION_UNAVAILABLE");
        return Boolean.TRUE.equals(readiness.get("value")) ? AVAILABLE : conclusion("UNAVAILABLE", disabledReason);
    }

    private static Map<String,Object> operatorSwitch(Supplier<BankChannelOperatorPolicy.State> reader) {
        try {
            var toggle = reader.get();
            return Map.of("state", "KNOWN", "value", toggle.enabled(), "version", toggle.version());
        } catch (BizException unavailable) {
            return "BANK_CHANNEL_OPERATOR_CONFIG_MISSING".equals(unavailable.getMessage()) ? NOT_PROVIDED : READ_FAILED;
        } catch (DataAccessException unavailable) {
            return READ_FAILED;
        }
    }

    private static Map<String,Object> knownSwitch(Object value, Object version) {
        if (value == null) return READ_FAILED;
        return version == null ? known(enabled(value)) : Map.of("state", "KNOWN", "value", enabled(value), "version", version);
    }

    private static boolean enabled(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() == 1;
    }

    private static Map<String,Object> read(Supplier<Map<String,Object>> supplier) {
        try {
            return supplier.get();
        } catch (BizException | DataAccessException unavailable) {
            return READ_FAILED;
        } catch (IllegalStateException invalidSource) {
            if ("FINANCE_DATA_ENCRYPTION_KEY_REQUIRED".equals(invalidSource.getMessage())
                    || "PURCHASE_PAYMENT_POLICY_CORRUPT".equals(invalidSource.getMessage())) return READ_FAILED;
            throw invalidSource;
        }
    }

    private static Map<String,Object> known(Object value) { return Map.of("state", "KNOWN", "value", value); }

    private static Map<String,Object> conclusion(String state, String reason) {
        if ("UNKNOWN".equals(state)) state = "READ_FAILED";
        return reason == null ? Map.of("state", state) : Map.of("state", state, "reason", reason);
    }

    private static Map<String,Object> proposal(String source, String id, boolean value) {
        return Map.of("state", "PENDING", "source", source, "id", id, "value", value);
    }

    private static Map<String,Object> pending(Map<String,Map<String,Object>> proposals, String key) {
        return proposals.getOrDefault(key, proposals.getOrDefault("*", NONE));
    }

    private static Map<String,Object> row(String channel, Map<String,Object> deposit,
                                          Map<String,Object> withdrawal, Map<String,Object> orderPayment) {
        return Map.of("channel", channel, "deposit", deposit, "withdrawal", withdrawal, "orderPayment", orderPayment);
    }

    private static Map<String,Object> hiddenCell() { return cell(NO_ACCESS, NO_ACCESS, NO_ACCESS, NO_ACCESS); }

    private static Map<String,Object> cell(Map<String,Object> toggle, Map<String,Object> readiness,
                                           Map<String,Object> conclusion, Map<String,Object> pending) {
        return Map.of("operatorSwitch", toggle, "readiness", readiness, "conclusion", conclusion, "pendingProposal", pending);
    }
}
