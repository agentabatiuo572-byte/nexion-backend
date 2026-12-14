package ffdd.opsconsole.finance.cregis;

import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** One outbound capability shared by policy, operator status and the sender. Reads never send money. */
@Service
@RequiredArgsConstructor
public class CregisPayoutControl {
    private final CregisProperties config;
    private final CregisDepositMapper db;
    private final CregisGatewayRouter router;
    private final BscDepositProof chain;

    public boolean configured() {
        return config.getMode() == CregisProperties.Mode.PROVIDER && config.isPayoutEnabled()
                && config.getProjectId() > 0 && config.getDepositConfirmations() >= 15
                && StringUtils.hasText(config.getBaseUrl()) && StringUtils.hasText(config.getApiKey())
                && StringUtils.hasText(config.getCallbackBaseUrl())
                && (StringUtils.hasText(config.getBscRpcUrl()) || StringUtils.hasText(config.getEthereumRpcUrl()) || StringUtils.hasText(config.getTronRpcUrl()))
                && config.getCallbackSourceIps() != null
                && Arrays.stream(config.getCallbackSourceIps().split(",")).anyMatch(StringUtils::hasText);
    }

    /** The existing reconciliation/risk qualifications apply before reopening any real-money switch. */
    public String recoveryReason() {
        String reason = platformRiskReason();
        if (reason != null) return reason;
        return db.recentCompleteReconcileCount(config.getProjectId()) == 1
                ? null : "RECONCILIATION_REQUIRED";
    }

    /** First reconciliation needs the same risk checks without requiring its own prior success. */
    String riskReason() {
        if (platformRiskReason() != null) return "RISK_HOLD";
        if (db.criticalHeldDepositCount(config.getProjectId()) != 0
                || db.disputedDeliveryCountForProject(config.getProjectId()) != 0
                || db.pendingAcceptedDeliveryCount(0) != 0
                || db.openCriticalAlertCountExceptManual(config.getProjectId()) != 0
                || db.openAutoForwardUnknownAlertCount(config.getProjectId()) != 0
                || !db.uncertainAddresses(config.getProjectId()).isEmpty()
                || !db.providerMissing(config.getProjectId()).isEmpty()
                || !db.failedDeliveries(config.getProjectId()).isEmpty()) return "RISK_HOLD";
        return null;
    }

    private String platformRiskReason() {
        long project = config.getProjectId();
        return db.hasPlatformDepositRisk(project) || db.openAutoForwardUnknownAlertCount(project) != 0
                ? "RISK_HOLD" : null;
    }

    public java.math.BigDecimal uncoveredWithdrawalRisk(long userId) {
        return db.uncoveredWithdrawalRisk(userId);
    }

    public Map<String, Object> capability() {
        return capability(false);
    }

    private Map<String, Object> capability(boolean withdrawal) {
        String reason = "NOT_CONFIGURED";
        boolean configured = configured();
        if (configured) {
            Map<String, Object> gate = db.provisionGate();
            reason = gate == null ? "PROVIDER_CAPABILITY_UNAVAILABLE"
                    : !"IDLE".equals(gate.get("state")) ? "RISK_HOLD"
                    : !on(gate.get("payoutEnabled")) ? "SWITCH_OFF"
                    : !withdrawal ? recoveryReason()
                    : db.hasPlatformDepositRisk(config.getProjectId()) ? "RISK_HOLD" : null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", configured);
        result.put("enabled", reason == null);
        result.put("disabledReason", reason);
        return result;
    }

    /** A single collection with an unknown result still locks its source, not unrelated withdrawals. */
    public Map<String,Object> readPolicyCapability() {
        return readCapability(true);
    }

    public Map<String,Object> readSharedCapability() {
        return readCapability(false);
    }

    private Map<String,Object> readCapability(boolean withdrawal) {
        try {
            return capability(withdrawal);
        } catch (DataAccessException unavailable) {
            return Map.of("configured", configured(), "enabled", false, "disabledReason", "PROVIDER_CAPABILITY_UNAVAILABLE");
        }
    }

    public String recoveryReason(CregisNetwork network) {
        String reason=recoveryReason();
        return reason!=null?reason:db.recentCompleteReconcileCountForNetwork(network,config.getProjectId())==1?null:"RECONCILIATION_REQUIRED";
    }
    public boolean enabled() { return Boolean.TRUE.equals(capability(true).get("enabled")); }
    public boolean configured(CregisNetwork network) {
        return network != null && configured() && StringUtils.hasText(config.rpcUrl(network))
                && config.payoutNetworkEnabled(network);
    }
    /** Address support and payout support are distinct Cregis project permissions. */
    public Map<String,Object> capability(CregisNetwork network) {
        return capability(network, true);
    }

    public Map<String,Object> sharedCapability(CregisNetwork network) {
        if (configured(network) && riskReason() != null)
            return capability(network, true, "RISK_HOLD", false);
        return capability(network, false);
    }

    private Map<String,Object> capability(CregisNetwork network, boolean withdrawal) {
        boolean configured = configured(network);
        return capability(network, configured,
                configured ? (String) capability(withdrawal).get("disabledReason") : "NOT_CONFIGURED", withdrawal);
    }

    private Map<String,Object> capability(CregisNetwork network, boolean configured, String reason, boolean withdrawal) {
        var result = new LinkedHashMap<String,Object>();
        if (configured && reason == null && (!withdrawal || network == CregisNetwork.TRC20)
                && ((withdrawal && db.recentCompleteReconcileCount(config.getProjectId()) != 1)
                    || db.recentCompleteReconcileCountForNetwork(network, config.getProjectId()) != 1))
            reason = "RECONCILIATION_REQUIRED";
        if (configured && reason == null) {
            try {
                if (router.provider().projectCoins().stream().noneMatch(coin -> coin.payoutEnabled()
                        && network.chainId().equals(coin.chainId()) && network.tokenMatches(coin.tokenId())))
                    reason = "PAYOUT_ASSET_UNAVAILABLE";
            } catch (RuntimeException unavailable) { reason = "PROVIDER_CAPABILITY_UNAVAILABLE"; }
        }
        if(configured && reason==null && network==CregisNetwork.TRC20) {
            try { chain.head(network); }
            catch(RuntimeException unavailable) { reason="CHAIN_PROOF_UNAVAILABLE"; }
        }
        result.put("network", network.network()); result.put("configured", configured);
        result.put("enabled", reason == null); result.put("disabledReason", reason);
        return result;
    }
    public boolean enabled(CregisNetwork network) { return Boolean.TRUE.equals(capability(network).get("enabled")); }
    public java.util.List<Map<String,Object>> networkCapabilities() {
        return java.util.Arrays.stream(CregisNetwork.values()).map(this::sharedCapability).toList();
    }
    /** Reuses only the global result supplied by the current policy response. */
    public java.util.List<Map<String,Object>> networkCapabilities(Map<String,Object> globalCapability) {
        return java.util.Arrays.stream(CregisNetwork.values()).map(network -> {
            boolean configured = configured(network);
            try {
                return capability(network, configured,
                        configured ? (String) globalCapability.get("disabledReason") : "NOT_CONFIGURED", true);
            } catch (DataAccessException unavailable) {
                return Map.<String,Object>of("network", network.network(), "configured", configured, "enabled", false,
                        "disabledReason", "PROVIDER_CAPABILITY_UNAVAILABLE");
            }
        }).toList();
    }
    public int requiredConfirmations() { return Math.max(15, config.getDepositConfirmations()); }
    /** 闸位/开关的既有语义：布尔真或数值 1 视为打开。异常退款派发复用同一判断。 */
    static boolean on(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() == 1;
    }
}
