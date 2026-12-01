package ffdd.opsconsole.finance.cregis;

import ffdd.opsconsole.auth.mapper.AdminMapper;
import ffdd.opsconsole.finance.mapper.CregisAddressResolutionMapper;
import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import ffdd.opsconsole.finance.purchase.PurchasePaymentService;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CregisAddressResolutionService {
    private static final String NO_ADDRESS = "NO_ADDRESS";
    private static final String ADDRESS_CREATED = "ADDRESS_CREATED";
    private static final Set<String> MANAGE = Set.of("finance_d1_read", "finance_d1_channel_manage");

    private final CregisProperties config;
    private final CregisAddressResolutionMapper resolutions;
    private final CregisDepositMapper deposits;
    private final AdminMapper admins;
    private final AdminPermissionCache permissions;
    private final AuditLogService audit;
    private final ObjectProvider<PurchasePaymentService> purchases;

    public Map<String,Object> latest(long actor, long addressId) {
        long projectId = requireProject(addressId);
        Map<String,Object> result = resolutions.latestCase(projectId, addressId);
        if (result != null && !permissions.getPermissionCodes(actor).containsAll(MANAGE))
            result = Map.of("caseId", result.get("caseId"), "status", result.get("status"),
                    "outcome", result.get("outcome"));
        return Map.of("eligible", isUnknown(resolutions.address(projectId, addressId)),
                "proposal", result == null ? Map.of() : result);
    }

    @Transactional
    public Map<String,Object> propose(long actor, long addressId, String outcome, String confirmedAddress,
                                      String evidenceReference, String reason) {
        long projectId = requireProject(addressId);
        String evidence = requireText(evidenceReference, 1, "CREGIS_ADDRESS_RESOLUTION_EVIDENCE_REQUIRED");
        String note = requireText(reason, 10, "CREGIS_ADDRESS_RESOLUTION_REASON_REQUIRED");
        if (!NO_ADDRESS.equals(outcome) && !ADDRESS_CREATED.equals(outcome))
            throw new BizException(400, "CREGIS_ADDRESS_RESOLUTION_OUTCOME_INVALID");

        Map<String,Object> address = requireUnknown(resolutions.lockAddress(projectId, addressId));
        CregisNetwork network = CregisNetwork.fromChainId((String) address.get("chainId"));
        Map<String,Object> previous = resolutions.lockLatestCase(projectId, addressId);
        if (previous != null && "MAKER_DONE".equals(previous.get("status")))
            throw conflict("CREGIS_ADDRESS_RESOLUTION_PENDING");
        String candidate = null;
        if (ADDRESS_CREATED.equals(outcome)) {
            requireVerificationConfigured(network);
            if (address.get("creationBlock") == null || confirmedAddress == null
                    || !network.validAddress(confirmedAddress.trim()))
                throw new BizException(400, "CREGIS_ADDRESS_RESOLUTION_CANDIDATE_INVALID");
            candidate = network.normalizeAddress(confirmedAddress.trim());
        } else if (confirmedAddress != null && !confirmedAddress.isBlank()) {
            throw new BizException(400, "CREGIS_ADDRESS_RESOLUTION_OUTCOME_INVALID");
        }
        if (resolutions.insertCase(projectId, addressId, network.chainId(), outcome, candidate, evidence, note, actor) != 1)
            throw new IllegalStateException("CREGIS_ADDRESS_RESOLUTION_CASE_INSERT_FAILED");
        Map<String,Object> result = resolutions.lockLatestCase(projectId, addressId);
        record("CREGIS_ADDRESS_RESOLUTION_PROPOSED", actor, addressId, result, note);
        return result;
    }

    @Transactional
    public Map<String,Object> decide(long actor, long addressId, long caseId, String decision, String reason) {
        long projectId = requireProject(addressId);
        String note = requireText(reason, 10, "CREGIS_ADDRESS_RESOLUTION_REASON_REQUIRED");
        boolean approve = "APPROVE".equals(decision);
        if (caseId <= 0 || !approve && !"REJECT".equals(decision))
            throw new BizException(400, "CREGIS_ADDRESS_RESOLUTION_DECISION_INVALID");

        // Address creation and assignment also lock the provision gate before touching an address.
        if (deposits.lockProvisionGate() == null) throw conflict("CREGIS_DEPOSIT_RISK_GATE_MISSING");
        Map<String,Object> address = resolutions.lockAddress(projectId, addressId);
        Map<String,Object> proposal = resolutions.lockLatestCase(projectId, addressId);
        if (address == null || proposal == null || !Long.toString(caseId).equals(proposal.get("caseId"))
                || !"MAKER_DONE".equals(proposal.get("status"))) throw conflict("CREGIS_ADDRESS_RESOLUTION_CASE_CHANGED");
        long maker = Long.parseLong((String) proposal.get("makerId"));
        if (maker == actor) throw new BizException(403, "CREGIS_ADDRESS_RESOLUTION_DIFFERENT_CHECKER_REQUIRED");

        if (approve) {
            var account = admins.selectActiveForUpdate(maker);
            if (account == null || !Integer.valueOf(1).equals(account.getStatus())
                    || !Integer.valueOf(0).equals(account.getIsDeleted())
                    || !permissions.getPermissionCodes(maker).containsAll(MANAGE))
                throw new BizException(403, "CREGIS_ADDRESS_RESOLUTION_MAKER_INACTIVE");
            requireUnknown(address);
            if (!proposal.get("chainId").equals(address.get("chainId")))
                throw conflict("CREGIS_ADDRESS_RESOLUTION_ADDRESS_CHANGED");
            int updated;
            if (NO_ADDRESS.equals(proposal.get("outcome"))) {
                updated = resolutions.closeWithoutAddress(projectId, addressId);
            } else {
                CregisNetwork network = CregisNetwork.fromChainId((String) address.get("chainId"));
                requireVerificationConfigured(network);
                String confirmedAddress = (String) proposal.get("confirmedAddress");
                if (deposits.addressOnNetwork(projectId, network.chainId(), confirmedAddress) != null
                        || network.sharesEvmAddress() && deposits.addressOnNetwork(
                                projectId, network.otherEvmNetwork().chainId(), confirmedAddress) != null)
                    throw conflict("CREGIS_ADDRESS_RESOLUTION_DUPLICATE_ADDRESS");
                PurchasePaymentService purchasePayments = purchases.getIfAvailable();
                if (purchasePayments != null && (purchasePayments.ownsCregisAddress(network, confirmedAddress)
                        || network.sharesEvmAddress() && purchasePayments.ownsCregisAddress(
                                network.otherEvmNetwork(), confirmedAddress)))
                    throw conflict("CREGIS_ADDRESS_RESOLUTION_DUPLICATE_ADDRESS");
                updated = resolutions.queueVerifiedAddress(projectId, addressId, confirmedAddress);
            }
            if (updated != 1) throw conflict("CREGIS_ADDRESS_RESOLUTION_ADDRESS_CHANGED");
        }
        String status = approve ? "RESOLVED" : "REJECTED";
        if (resolutions.decideCase(projectId, addressId, caseId, status, actor, note) != 1)
            throw conflict("CREGIS_ADDRESS_RESOLUTION_CASE_CHANGED");
        Map<String,Object> result = resolutions.lockLatestCase(projectId, addressId);
        record("CREGIS_ADDRESS_RESOLUTION_" + decision, actor, addressId, result, note);
        return result;
    }

    private long requireProject(long addressId) {
        if (addressId <= 0) throw new BizException(400, "CREGIS_ADDRESS_RESOLUTION_ADDRESS_INVALID");
        if (config.getMode() != CregisProperties.Mode.PROVIDER || config.getProjectId() <= 0)
            throw new BizException(503, "CREGIS_PROVIDER_DISABLED");
        return config.getProjectId();
    }

    private void requireVerificationConfigured(CregisNetwork network) {
        if (!config.isDepositEnabled() || !config.isDepositCreditEnabled()
                || config.getDepositConfirmations() < 15 || !config.networkConfigured(network))
            throw new BizException(503, "CREGIS_ADDRESS_RESOLUTION_VERIFICATION_UNAVAILABLE");
    }

    private static Map<String,Object> requireUnknown(Map<String,Object> address) {
        if (!isUnknown(address))
            throw conflict("CREGIS_ADDRESS_RESOLUTION_ADDRESS_CHANGED");
        return address;
    }

    private static boolean isUnknown(Map<String,Object> address) {
        return address != null && "UNKNOWN".equals(address.get("state")) && address.get("userId") == null
                && (address.get("address") == null || "".equals(address.get("address")));
    }

    private static String requireText(String text, int minimum, String error) {
        if (text == null || text.trim().length() < minimum || text.trim().length() > 255)
            throw new BizException(400, error);
        return text.trim();
    }

    private void record(String action, long actor, long addressId, Map<String,Object> result, String reason) {
        audit.recordRequired(AuditLogWriteRequest.builder().action(action)
                .resourceType("CREGIS_ADDRESS_RESOLUTION").resourceId(result.get("caseId").toString())
                .actorId(actor).actorType("ADMIN").actorUsername(AdminActorResolver.resolve("admin:" + actor))
                .result("SUCCESS").riskLevel("HIGH")
                .detail(Map.of("addressId", addressId, "chainId", result.get("chainId"),
                        "outcome", result.get("outcome"), "status", result.get("status"), "reason", reason))
                .build());
    }

    private static BizException conflict(String code) {
        return new BizException(409, code);
    }
}
