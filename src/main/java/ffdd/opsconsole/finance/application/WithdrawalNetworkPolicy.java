package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.cregis.*;
import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** Shared effective network facts for App, payout-address writes and D5. Reads never dispatch. */
@Service @RequiredArgsConstructor
public class WithdrawalNetworkPolicy {
    private final PlatformConfigFacade config;
    private final CregisProperties cregis;
    private final CregisPayoutControl payouts;
    private final CregisDepositMapper db;
    private final AppWithdrawalMapper withdrawals;

    public KillSwitchState.Status withdrawalGateStatus() {
        try {
            String primary = withdrawals.emergencyValue("killswitch.withdraw");
            return KillSwitchState.status(primary == null ? withdrawals.emergencyValue("emergency.killswitch.withdraw") : primary);
        } catch (DataAccessException unavailable) {
            return KillSwitchState.Status.UNKNOWN;
        }
    }

    public List<Map<String,Object>> statuses() {
        return statuses(key -> config.activeValue(key).orElse(""),
                network -> (String)payouts.capability(network).get("disabledReason"));
    }
    private List<Map<String,Object>> statuses(java.util.function.Function<String,String> readConfig,
                                              java.util.function.Function<CregisNetwork,String> capabilityReason) {
        var rows=new ArrayList<Map<String,Object>>();
        var gate = withdrawalGateStatus();
        for(String network:List.of("TRC20","BEP20","ERC20")) {
            Boolean configured = configured(readConfig.apply(networkKey(network)));
            if (configured == null) throw new BizException(503,"D5_NETWORK_CONFIG_UNAVAILABLE");
            rows.add(statusRow(network, configured, disabledReason(configured, gate, network, capabilityReason)));
        }
        return rows;
    }

    public List<Map<String,Object>> clientStatuses(Map<String,String> values, List<Map<String,Object>> capabilities,
                                                   KillSwitchState.Status gate) {
        var reasons = new HashMap<String,String>();
        for (var capability : capabilities) {
            reasons.put((String) capability.get("network"), (String) capability.get("disabledReason"));
        }
        var rows = new ArrayList<Map<String,Object>>();
        for (String network : List.of("TRC20", "BEP20", "ERC20")) {
            Boolean configured = configured(values.get(networkKey(network)));
            String reason = disabledReason(configured, gate, network,
                    selected -> reasons.getOrDefault(selected.network(), "PROVIDER_CAPABILITY_UNAVAILABLE"));
            rows.add(projectStatus(statusRow(network, configured, reason)));
        }
        return rows;
    }

    public List<Map<String, Object>> simulatedClientStatuses(Map<String, String> values, KillSwitchState.Status gate) {
        var rows = new ArrayList<Map<String, Object>>();
        for (String network : List.of("TRC20", "BEP20", "ERC20")) {
            Boolean route = "TRC20".equals(network) ? Boolean.FALSE : configured(values.get(networkKey(network)));
            String reason = route == null ? "NETWORK_STATUS_UNAVAILABLE" : !route ? "NETWORK_SWITCH_OFF"
                    : switch (gate) {
                        case ENABLED -> null;
                        case DISABLED -> "WITHDRAWAL_KILL_SWITCH_DISABLED";
                        case UNKNOWN -> "WITHDRAWAL_KILL_SWITCH_UNAVAILABLE";
                    };
            rows.add(projectStatus(statusRow(network, route, reason)));
        }
        return rows;
    }

    private String disabledReason(Boolean configured, KillSwitchState.Status gate, String network,
                                  java.util.function.Function<CregisNetwork,String> capabilityReason) {
        if (configured == null) return "NETWORK_STATUS_UNAVAILABLE";
        if (!configured) return "NETWORK_SWITCH_OFF";
        if (gate == KillSwitchState.Status.UNKNOWN) return "WITHDRAWAL_KILL_SWITCH_UNAVAILABLE";
        if (gate == KillSwitchState.Status.DISABLED) return "WITHDRAWAL_KILL_SWITCH_DISABLED";
        if (cregis.getMode() == CregisProperties.Mode.DISABLED) return "NOT_CONFIGURED";
        return cregis.getMode() == CregisProperties.Mode.PROVIDER
                ? capabilityReason.apply(CregisNetwork.fromNetwork(network)) : null;
    }

    private static String networkKey(String network) {
        return "withdrawal." + network.toLowerCase(Locale.ROOT) + ".enabled";
    }

    private static Boolean configured(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "true", "1", "on" -> true;
            case "false", "0", "off" -> false;
            default -> null;
        };
    }

    private static Map<String,Object> statusRow(String network, Boolean configured, String reason) {
        var row = new LinkedHashMap<String,Object>();
        row.put("network", "USDT-" + network);
        row.put("configured", configured);
        row.put("enabled", reason == null);
        row.put("disabledReason", reason);
        return row;
    }

    private static Map<String,Object> projectStatus(Map<String,Object> row) {
        String reason = (String) row.get("disabledReason");
        boolean unknown = reason != null && Set.of("PROVIDER_CAPABILITY_UNAVAILABLE", "CHAIN_PROOF_UNAVAILABLE",
                "NETWORK_STATUS_UNAVAILABLE", "WITHDRAWAL_KILL_SWITCH_UNAVAILABLE").contains(reason);
        if (unknown) row.put("enabled", null);
        row.put("state", unknown ? "UNKNOWN" : Boolean.TRUE.equals(row.get("enabled")) ? "AVAILABLE" : "UNAVAILABLE");
        return row;
    }
    /** Operator projection preserves uncertainty instead of labelling a failed capability read as disabled. */
    public List<Map<String,Object>> operatorStatuses(Map<String,Boolean> configuredNetworks) {
        List<Map<String,Object>> facts;
        try {
            facts = statuses();
        } catch (RuntimeException unavailable) {
            facts = new ArrayList<>();
            for (String network : List.of("TRC20", "BEP20", "ERC20")) {
                var row = new LinkedHashMap<String,Object>();
                row.put("network", "USDT-" + network);
                row.put("configured", configuredNetworks.get(network.toLowerCase(Locale.ROOT)));
                row.put("enabled", null);
                row.put("disabledReason", "NETWORK_STATUS_UNAVAILABLE");
                facts.add(row);
            }
        }
        return facts.stream().map(WithdrawalNetworkPolicy::projectStatus).toList();
    }
    public List<String> enabledNetworks() {
        return statuses().stream().filter(row->Boolean.TRUE.equals(row.get("enabled"))).map(row->(String)row.get("network")).toList();
    }
    public List<String> enabledNetworks(Map<String,String> configValues) {
        return statuses(key -> configValues.getOrDefault(key,""),
                network -> (String)payouts.capability(network).get("disabledReason")).stream()
                .filter(row -> Boolean.TRUE.equals(row.get("enabled")))
                .map(row -> (String)row.get("network")).toList();
    }
    /** Lock ordering only: closed channels must still allow a successful receipt to replay. */
    public void lockBeforeUser() {
        if(cregis.getMode()==CregisProperties.Mode.PROVIDER)db.lockProvisionGate();
    }
    public void requireSimulatedEnabledForWrite(String chain) {
        if (!Set.of("USDT-BEP20", "USDT-ERC20").contains(chain)) throw new BizException(409, "WITHDRAWAL_NETWORK_DISABLED");
        requireWithdrawalGate();
        if (!Boolean.TRUE.equals(configured(db.lockWithdrawalNetworkPermission(networkKey(chain.substring(5)))))) {
            throw new BizException(409, "WITHDRAWAL_NETWORK_DISABLED");
        }
    }

    public void requireEnabledForWrite(String chain) {
        if(!Set.of("USDT-TRC20","USDT-BEP20","USDT-ERC20").contains(chain))throw new BizException(409,"WITHDRAWAL_NETWORK_DISABLED");
        if(cregis.getMode()==CregisProperties.Mode.PROVIDER) {
            var gate=db.lockProvisionGate();
            if(gate==null || !"IDLE".equals(gate.get("state")) || !(Boolean.TRUE.equals(gate.get("payoutEnabled"))
                    || gate.get("payoutEnabled") instanceof Number n && n.intValue()==1))throw new BizException(409,"WITHDRAWAL_NETWORK_DISABLED");
        }
        requireWithdrawalGate();
        String value=db.lockWithdrawalNetworkPermission("withdrawal."+chain.substring(5).toLowerCase(Locale.ROOT)+".enabled");
        if(value==null || !Set.of("true","1","on").contains(value.trim().toLowerCase(Locale.ROOT)) || !enabledNetworks().contains(chain))
            throw new BizException(409,"WITHDRAWAL_NETWORK_DISABLED");
    }

    private void requireWithdrawalGate() {
        String primary = db.lockWithdrawalEmergency("killswitch.withdraw");
        if (!KillSwitchState.parse(primary == null ? db.lockWithdrawalEmergency("emergency.killswitch.withdraw") : primary)) {
            throw new BizException(409, "WITHDRAWAL_KILL_SWITCH_DISABLED");
        }
    }
}
