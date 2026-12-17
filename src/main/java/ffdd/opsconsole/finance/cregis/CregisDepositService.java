package ffdd.opsconsole.finance.cregis;

import static ffdd.opsconsole.finance.cregis.DepositProofMismatch.amount;
import static ffdd.opsconsole.finance.cregis.DepositProofMismatch.masked;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.config.BusinessDateWindow;
import ffdd.opsconsole.content.facade.SupportPaymentAttributionFacade;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Source;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import ffdd.opsconsole.finance.facade.FinanceWithdrawalControlFacade;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CregisDepositService {
    private final org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.finance.purchase.PurchasePaymentService> directPurchases;
    private final java.util.concurrent.ExecutorService poolWorkers = java.util.concurrent.Executors.newFixedThreadPool(10, r -> {
        Thread thread = new Thread(r,"cregis-address-pool"); thread.setDaemon(true); return thread;
    });
    private final Map<CregisNetwork,Object> allocationScanLocks = Map.of(
            CregisNetwork.BEP20,new Object(),CregisNetwork.ERC20,new Object(),CregisNetwork.TRC20,new Object());
    private final java.util.concurrent.atomic.AtomicBoolean poolMaintenanceRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean erc20BackfillRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean poolPrecheckRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private long erc20BackfillAfterId;
    private final Map<CregisNetwork,Long> creditAuditAfterId = new java.util.concurrent.ConcurrentHashMap<>();
    private record IdlePool(long projectId, CregisAddressPoolPolicy policy, Instant checkAfter) {}
    private final Map<CregisNetwork,IdlePool> idlePools = new java.util.concurrent.ConcurrentHashMap<>();
    // The single pool precheck worker owns both cursors. Ethereum cooldown must not stall BSC.
    private static final class PoolPrecheck {
        long afterId;
        long retryId;
        int retries;
    }
    private final PoolPrecheck bep20Precheck = new PoolPrecheck();
    private final PoolPrecheck erc20Precheck = new PoolPrecheck();
    private Instant nextErc20Precheck = Instant.MIN;
    private int erc20PrecheckDeferrals;
    private volatile boolean erc20ScanBehind;
    private volatile boolean bep20ScanBehind;
    private volatile boolean closing;
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    public void stopPoolMaintenance() {closing=true;}
    @jakarta.annotation.PreDestroy public void closePoolWorkers() {closing=true;poolWorkers.shutdown();}
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CregisDepositService.class);
    private final CregisProperties config;
    private final CregisGatewayRouter router;
    private final BscDepositProof chain;
    private final CregisSigner signer;
    private final ObjectMapper json;
    private final CregisDepositMapper db;
    private final TransactionTemplate transactions;
    private final TreasuryLedgerRepository treasury;
    private final FinanceWithdrawalControlFacade withdrawalControl;
    private final SupportPaymentAttributionFacade paymentAttribution;
    private final CregisPayoutControl payouts;
    private final CregisExceptionSourceService exceptionSources;
    private final CregisReorgResolutionService reorgResolutions;
    private final CregisDepositPolicyService policies;

    public CregisDepositService(CregisProperties config, CregisGatewayRouter router,
                                BscDepositProof chain, CregisSigner signer, ObjectMapper json,
                                CregisDepositMapper db, PlatformTransactionManager txManager,
                                TreasuryLedgerRepository treasury,
                                FinanceWithdrawalControlFacade withdrawalControl,
                                SupportPaymentAttributionFacade paymentAttribution, CregisPayoutControl payouts,
                                CregisExceptionSourceService exceptionSources, CregisReorgResolutionService reorgResolutions,
                                CregisDepositPolicyService policies) {
        this(config,router,chain,signer,json,db,txManager,treasury,withdrawalControl,paymentAttribution,payouts,exceptionSources,reorgResolutions,policies,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public CregisDepositService(CregisProperties config, CregisGatewayRouter router,
                                BscDepositProof chain, CregisSigner signer, ObjectMapper json,
                                CregisDepositMapper db, PlatformTransactionManager txManager,
                                TreasuryLedgerRepository treasury,
                                FinanceWithdrawalControlFacade withdrawalControl,
                                SupportPaymentAttributionFacade paymentAttribution, CregisPayoutControl payouts,
                                CregisExceptionSourceService exceptionSources, CregisReorgResolutionService reorgResolutions,
                                CregisDepositPolicyService policies,org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.finance.purchase.PurchasePaymentService> directPurchases) {
        this.directPurchases=directPurchases;
        this.config = config;
        this.router = router;
        this.chain = chain;
        this.signer = signer;
        this.json = json;
        this.db = db;
        this.transactions = new TransactionTemplate(txManager);
        this.treasury = treasury;
        this.withdrawalControl = withdrawalControl;
        this.paymentAttribution = java.util.Objects.requireNonNull(paymentAttribution);
        this.payouts = payouts;
        this.exceptionSources = exceptionSources;
        this.reorgResolutions = reorgResolutions;
        this.policies = policies;
    }

    public Map<String, Object> address(CregisNetwork network,long userId) {
        if (userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        if (config.getMode()!=CregisProperties.Mode.PROVIDER || !config.isDepositEnabled() || !config.isDepositCreditEnabled()
                || !config.networkConfigured(network) || !depositEnabled(network))
            return Map.of("enabled", false, "creditEnabled", false,
                    "network", network.network(), "reason", "CREGIS_DEPOSIT_PAUSED");
        if(network!=CregisNetwork.BEP20) {
            try {
                boolean available=router.provider().projectCoins().stream().anyMatch(coin->coin.addressEnabled()
                        && network.chainId().equals(coin.chainId()) && network.tokenMatches(coin.tokenId()));
                if(!available) return Map.of("enabled",false,"creditEnabled",false,"network",network.network(),"reason","CREGIS_DEPOSIT_NETWORK_UNAVAILABLE");
                chain.head(network);
            } catch (RuntimeException failure) {
                if (network.sharesEvmAddress() && allocationProofPending(failure)) return preparingAddress(network);
                throw failure;
            }
        }
        if (config.getDepositConfirmations() < 15) throw new BizException(503, "CREGIS_CONFIRMATIONS_INVALID");
        var currentPolicy = policies.current();
        List<Map<String, Object>> rows = db.addressForUser(userId, network.chainId());
        if (!rows.isEmpty()) {
            Map<String, Object> row = rows.get(0);
            if (((Number) row.get("projectId")).longValue() != config.getProjectId())
                throw new BizException(409, "CREGIS_PROJECT_ADDRESS_CONFLICT");
            Map<String, Object> gate = db.provisionGate();
            if (gate == null || !"IDLE".equals(gate.get("state")) || !on(gate, "assignEnabled") || !depositEnabled(network))
                return Map.of("enabled", false, "creditEnabled", false,
                        "network", network.network(), "reason", "CREGIS_DEPOSIT_PAUSED");
            if ("READY".equals(row.get("state"))) return Map.of(
                    "enabled", true, "creditEnabled", config.isDepositCreditEnabled() && on(gate, "creditEnabled"),
                    "network", network.network(), "address", row.get("address"),
                    "confirmations", currentPolicy.confirmations(), "feeUsdt", currentPolicy.feeUsdt(),
                    "minDepositUsdt", currentPolicy.minDepositUsdt(),
                    "feeUsdtExact", currentPolicy.feeUsdt().toPlainString(),
                    "minDepositUsdtExact", currentPolicy.minDepositUsdt().toPlainString());
            throw new BizException(409, "CREGIS_ADDRESS_REQUIRES_REVIEW");
        }
        Map<String, Object> visibleGate = db.provisionGate();
        if (visibleGate == null || !"IDLE".equals(visibleGate.get("state"))
                || !on(visibleGate, "assignEnabled"))
            return Map.of("enabled", false, "creditEnabled", false,
                    "network", network.network(), "reason", "CREGIS_DEPOSIT_PAUSED");
        Map<String,Object> assigned;
        try {
            assigned = allocateDepositAddress(network,userId);
        } catch (RuntimeException failure) {
            if (network.sharesEvmAddress() && allocationProofPending(failure)) return preparingAddress(network);
            throw failure;
        }
        if (assigned == null) assigned = userAddress(network,userId);
        if (assigned == null) return preparingAddress(network);
        if (!"READY".equals(assigned.get("state")) || number(assigned,"projectId") != config.getProjectId())
            throw new BizException(409, "CREGIS_ADDRESS_REQUIRES_REVIEW");
        Map<String, Object> currentGate = db.provisionGate();
        if (currentGate == null || !"IDLE".equals(currentGate.get("state")) || !on(currentGate,"assignEnabled")
                || !depositEnabled(network))
            return Map.of("enabled",false,"creditEnabled",false,"network",network.network(),"reason","CREGIS_DEPOSIT_PAUSED");
        boolean creditEnabled = config.isDepositCreditEnabled() && on(currentGate,"creditEnabled");
        return Map.of("enabled", true, "creditEnabled", creditEnabled,
                "network", network.network(), "address", assigned.get("address"),
                "confirmations", currentPolicy.confirmations(), "feeUsdt", currentPolicy.feeUsdt(), "minDepositUsdt", currentPolicy.minDepositUsdt(),
                "feeUsdtExact", currentPolicy.feeUsdt().toPlainString(), "minDepositUsdtExact", currentPolicy.minDepositUsdt().toPlainString());
    }

    private Map<String,Object> allocateDepositAddress(CregisNetwork network,long userId) {
        CregisNetwork other = network.sharesEvmAddress() ? network.otherEvmNetwork() : null;
        Map<String,Object> existing = other == null ? null : userAddress(other,userId);
        if (existing != null && "READY".equals(existing.get("state")) && number(existing,"projectId") == config.getProjectId()) {
            String address = (String) existing.get("address");
            AllocationProof reuse = allocationProof(network,address,number(existing,"createdSecond"));
            if (reuse != null) {
                return commitDepositAddress(network,userId,number(existing,"id"),true,existing,address,reuse,null,null);
            }
        }
        // BEP20 reserves the shared address first. backfillErc20Bindings verifies Ethereum independently.
        Boolean siblingWasOpen = network == CregisNetwork.ERC20 && existing == null ? canUseNetwork(other) : null;
        boolean requireSibling = Boolean.TRUE.equals(siblingWasOpen)
                && addressAssetAvailable(other,router.provider().projectCoins());
        var candidates = poolCandidates(network);
        boolean crossNetworkRejected = false;
        boolean pending = false;
        for (var candidate : candidates) {
            String address = (String) candidate.get("address");
            long createdSecond = number(candidate,"createdSecond");
            AllocationProof proof;
            AllocationProof siblingProof = null;
            try {
                proof = poolAllocationProof(network,candidate);
                if (proof != null && requireSibling) {
                    siblingProof = allocationProof(other,address,createdSecond);
                    boolean networkFallback = network.chainId().equals(candidate.get("chainId"))
                            && String.valueOf(candidate.get("requestId")).startsWith("evm-fallback-");
                    if (siblingProof == null && !networkFallback) {
                        crossNetworkRejected = true;
                        continue;
                    }
                    if (siblingProof != null && !Instant.now().isBefore(proof.expiresAt()))
                        proof = poolAllocationProof(network,candidate);
                }
            } catch (RuntimeException failure) {
                if (other == null || !allocationProofPending(failure)) throw failure;
                pending = true;
                continue;
            }
            if (proof == null) {
                crossNetworkRejected |= !network.chainId().equals(candidate.get("chainId"));
                continue;
            }
            var assigned = commitDepositAddress(network,userId,number(candidate,"id"),false,existing,address,
                    proof,siblingProof,siblingWasOpen);
            if (assigned != null) return assigned;
            pending = true;
            if (other != null && !java.util.Objects.equals(existing,userAddress(other,userId))) return null;
        }
        if (crossNetworkRejected && !pending) enqueueFallbackAddress(network,userId,existing);
        return null;
    }

    private Map<String,Object> commitDepositAddress(CregisNetwork network,long userId,long sourceId,boolean reuse,
            Map<String,Object> expectedSibling,String address,AllocationProof proof,AllocationProof siblingProof,
            Boolean siblingWasOpen) {
        CommittedAddress committed = transactions.execute(transaction -> {
            var gate = db.lockProvisionGate();
            if (gate == null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled") || !depositEnabledLocked(network))
                throw new BizException(503,"CREGIS_ADDRESS_POOL_PAUSED");
            var current = userAddress(network,userId);
            if (current != null) return new CommittedAddress(current,false);
            if (network.sharesEvmAddress()) {
                var currentSibling = userAddress(network.otherEvmNetwork(),userId);
                if (!java.util.Objects.equals(currentSibling,expectedSibling)) return null;
            }
            if ((network == CregisNetwork.BEP20 || reuse || siblingProof != null) && !on(gate,"creditEnabled")) return null;
            if (siblingWasOpen != null) {
                var other = network.otherEvmNetwork();
                if ((config.networkConfigured(other) && depositEnabledLocked(other)) != siblingWasOpen) return null;
            }
            if (!reuse && db.lockPoolCandidate(config.getProjectId(),network.chainId(),sourceId)==null) return null;
            Long id = provenAddressId(address,proof);
            if (id == null) return null;
            if (siblingProof != null) {
                Long siblingId = provenAddressId(address,siblingProof);
                if (siblingId == null) {
                    transaction.setRollbackOnly();
                    return null;
                }
                assignProvenAddress(siblingId,userId,siblingProof);
            }
            assignProvenAddress(id,userId,proof);
            return new CommittedAddress(Map.of("address",address,"state","READY","projectId",config.getProjectId()),true);
        });
        if (committed == null) return null;
        if (committed.newBinding()) {
            idlePools.remove(poolPolicyNetwork(network));
            log.info("Cregis deposit address binding committed traceId={} network={} siblingBound={}",
                    ffdd.opsconsole.shared.audit.AuditTraceContext.currentTraceId(),network,siblingProof != null);
        }
        return committed.row();
    }

    private record CommittedAddress(Map<String,Object> row,boolean newBinding) {}

    private Map<String,Object> userAddress(CregisNetwork network,long userId) {
        var rows = db.addressForUser(userId,network.chainId());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long number(Map<String,Object> row,String key) {
        return ((Number) row.get(key)).longValue();
    }

    private List<Map<String,Object>> poolCandidates(CregisNetwork network) {
        if (network.sharesEvmAddress()) {
            String checked = chain.addressesWithCheckedHistory();
            if (org.springframework.util.StringUtils.hasText(checked))
                return db.prioritizedSharedPoolCandidates(config.getProjectId(),network.chainId(),checked);
            return db.sharedPoolCandidates(config.getProjectId(),network.chainId());
        }
        int available = db.availableAddressCount(config.getProjectId(),network.chainId());
        if (available == 0) return List.of();
        var candidate = db.peekUnassignedAddress(config.getProjectId(),network.chainId(),
                java.util.concurrent.ThreadLocalRandom.current().nextInt(available));
        return candidate == null ? List.of() : List.of(candidate);
    }

    private AllocationProof poolAllocationProof(CregisNetwork network,Map<String,Object> candidate) {
        String address = (String) candidate.get("address");
        if (!network.chainId().equals(candidate.get("chainId"))) {
            return allocationProof(network,address,number(candidate,"createdSecond"));
        }
        var proof = allocationProof(network,address,number(candidate,"createdSecond"));
        if (proof != null) return proof;
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            db.holdPoolAddress(config.getProjectId(),network.chainId(),address);
        });
        return null;
    }

    private boolean canUseNetwork(CregisNetwork network) {
        return config.networkConfigured(network) && depositEnabled(network);
    }

    private CregisNetwork evmProvisioningNetwork(List<CregisGateway.Coin> coins) {
        for (var network : List.of(CregisNetwork.BEP20,CregisNetwork.ERC20)) {
            if (canUseNetwork(network) && addressAssetAvailable(network,coins) && optionalCreationBlock(network)!=null)
                return network;
        }
        return null;
    }

    private CregisNetwork poolPolicyNetwork(CregisNetwork network) {
        return network.sharesEvmAddress() ? CregisNetwork.BEP20 : network;
    }

    private static boolean allocationProofPending(RuntimeException failure) {
        return failure instanceof CregisGatewayException || failure instanceof org.springframework.dao.TransientDataAccessException
                || failure instanceof IllegalStateException
                && java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_BSC_PROOF_INVALID",
                            "CREGIS_ALLOCATION_HEAD_CHANGED","CREGIS_ADDRESS_HISTORY_PENDING",
                            "CREGIS_ADDRESS_SCAN_PAGE_MISSING","CREGIS_CHAIN_OBSERVATION_INSERT_FAILED")
                        .contains(String.valueOf(failure.getMessage()));
    }

    @Scheduled(fixedDelayString = "${NEXION_CREGIS_POOL_MAINTENANCE_MS:10000}")
    public void backfillErc20Bindings() {
        if (closing || config.getMode()!=CregisProperties.Mode.PROVIDER || !config.isDepositEnabled()
                || !config.isDepositCreditEnabled() || config.getDepositConfirmations()<15
                || !erc20BackfillRunning.compareAndSet(false,true)) return;
        try {
            poolWorkers.execute(() -> {
                try {
                    var gate = db.provisionGate();
                    if (gate == null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled")
                            || !on(gate,"creditEnabled") || !canUseNetwork(CregisNetwork.ERC20)) return;
                    var rows = db.missingErc20Bindings(config.getProjectId(),erc20BackfillAfterId,8);
                    if (!rows.isEmpty() && addressAssetAvailable(CregisNetwork.ERC20,router.provider().projectCoins())) {
                        for (var row : rows) {
                            // A signed callback may be waiting on the binding before its block is visible.
                            if (closing || chain.erc20HistoryCoolingDown() && !db.pendingErc20Delivery(config.getProjectId())) return;
                            registerErc20Sibling(number(row,"userId"));
                            erc20BackfillAfterId = number(row,"id");
                        }
                    }
                    if (rows.size()<8) erc20BackfillAfterId = 0;
                } catch (RuntimeException failure) {
                    log.warn("Cregis ERC20 address backfill deferred: {}",safeReason(failure));
                } finally {
                    erc20BackfillRunning.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            erc20BackfillRunning.set(false);
        }
    }

    private void registerErc20Sibling(long userId) {
        try {
            var primary = userAddress(CregisNetwork.BEP20,userId);
            if (primary == null || !"READY".equals(primary.get("state"))
                    || number(primary,"projectId") != config.getProjectId()
                    || userAddress(CregisNetwork.ERC20,userId) != null) return;
            String address = (String) primary.get("address");
            var proof = allocationProof(CregisNetwork.ERC20, address, number(primary, "createdSecond"), true, true);
            if (proof != null) commitDepositAddress(CregisNetwork.ERC20,userId,number(primary,"id"),
                    true,primary,address,proof,null,null);
        } catch (RuntimeException failure) {
            log.warn("Cregis ERC20 address backfill candidate deferred: {}",safeReason(failure));
        }
    }

    private AllocationProof allocationProof(CregisNetwork network,String address,long createdSecond) {
        return allocationProof(network,address,createdSecond,true);
    }

    private AllocationProof allocationProof(CregisNetwork network,String address,long createdSecond,boolean scanTracked) {
        return allocationProof(network, address, createdSecond, scanTracked, false);
    }

    private AllocationProof allocationProof(CregisNetwork network, String address, long createdSecond,
                                            boolean scanTracked, boolean erc20Backfill) {
        long projectId = config.getProjectId();
        var row = db.addressOnNetwork(projectId,network.chainId(),address);
        boolean verifying = row != null && "VERIFYING".equals(row.get("state"));
        if (row != null && !verifying && !"UNASSIGNED".equals(row.get("state"))) return null;
        if (network.sharesEvmAddress() && !erc20Backfill && db.hasAddressActivity(network,projectId,address)) return null;
        long finalized = chain.finalizedHeight(network,config.getDepositConfirmations());
        if (finalized < 0) throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
        if (scanTracked) {
            synchronized (allocationScanLocks.get(network)) {
                Long cursor = db.cursor(network);
                if (cursor == null || cursor <= finalized) scanTrackedAddresses(network,finalized);
            }
        }
        if (!router.provider().addressBelongs(network.chainId(),address)) {
            if (row != null) db.blockAddressIntegrity(projectId, "ADDRESS_NOT_OWNED", network + "/" + address);
            return null;
        }
        if (!router.provider().zeroAddressBalance(network.currency(),address)
                || !chain.zeroUsdtBalance(network,address)) return null;
        var head = chain.allocationHead(network);
        // During backfill a signed callback may arrive before the independent node sees that block.
        // Only allow those future receipts. All on-chain history through the allocation anchor must still be empty.
        if (erc20Backfill && db.hasAddressActivityAt(network, projectId, address, head.number())) return null;
        boolean noHistory = true;
        if (network.sharesEvmAddress() && (row == null || verifying)) {
            Long start = verifying ? number(row,"creationBlock") : null;
            // Only pool prechecks (no tracked scan) and sibling backfills run off the request path.
            noHistory = chain.noUsdtHistorySince(network,address,createdSecond,start,head,!scanTracked || erc20Backfill);
        } else if (network.sharesEvmAddress()) {
            int span = config.getChainScanBlocks();
            for (long start=finalized+1; noHistory && start<=head.number(); start+=span) {
                noHistory = chain.scan(network,start,Math.min(start+span-1,head.number()),List.of(address)).isEmpty();
            }
        } else if (verifying) {
            long start = number(row,"creationBlock");
            noHistory = start <= head.number() && chain.scan(network,start,head.number(),List.of(address)).isEmpty();
        }
        if (head.number()<finalized || !head.hash().equalsIgnoreCase(chain.blockHash(network,head.number())))
            throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
        return noHistory ? new AllocationProof(network, finalized, head, Instant.now().plusSeconds(5), verifying, erc20Backfill) : null;
    }

    private Long provenAddressId(String address,AllocationProof proof) {
        CregisNetwork network = proof.network();
        long projectId = config.getProjectId();
        Long cursor = db.lockCursor(network);
        if (cursor == null || cursor <= proof.finalized() || !Instant.now().isBefore(proof.expiresAt())
                || db.addressObservationCount(network,projectId,address,proof.finalized()) != 0
                || network.sharesEvmAddress() && db.hasAddressActivityAt(network, projectId, address,
                        proof.erc20Backfill() ? proof.head().number() : null)) return null;
        var row = db.addressOnNetwork(projectId,network.chainId(),address);
        if (row == null) {
            if (db.addProvenPoolAddress(projectId,network.chainId(),address,UUID.randomUUID().toString(),proof.head().number())!=1)
                throw new IllegalStateException("CREGIS_ADDRESS_ALIAS_INSERT_FAILED");
            row = db.addressOnNetwork(projectId,network.chainId(),address);
        }
        if (row.get("userId")!=null || !"WALLET_TOPUP".equals(row.get("purpose"))) return null;
        long id = number(row,"id");
        if ("UNASSIGNED".equals(row.get("state"))) return id;
        return proof.verifying() && "VERIFYING".equals(row.get("state")) && db.readyPoolCandidate(id)==1 ? id : null;
    }

    private void assignProvenAddress(long id,long userId,AllocationProof proof) {
        if (db.assignPoolAddress(id,userId,proof.head().number(),proof.head().hash())!=1)
            throw new IllegalStateException("CREGIS_ADDRESS_ASSIGN_CONFLICT");
    }

    private record AllocationProof(CregisNetwork network,long finalized,BscDepositProof.Head head,Instant expiresAt,
                                   boolean verifying, boolean erc20Backfill) {}

    public record DedicatedAddress(long poolId,String address,CregisNetwork network,long finalized,
                                   BscDepositProof.Head head,Instant expiresAt,boolean verifying) {}

    public DedicatedAddress prepareDedicatedAddress(CregisNetwork network) {
        if (!network.sharesEvmAddress()) {
            var candidate = db.peekUnassignedAddress(config.getProjectId(),network.chainId(),0);
            if (candidate != null) {
                String address = (String) candidate.get("address");
                if (!router.provider().addressBelongs(network.chainId(),address)
                        || !router.provider().zeroAddressBalance(network.currency(),address)
                        || !chain.zeroUsdtBalance(network,address))
                    throw new BizException(409,"CREGIS_DIRECT_ADDRESS_REQUIRES_REVIEW");
                var head = chain.allocationHead(network);
                if (!head.hash().equalsIgnoreCase(chain.blockHash(network,head.number())))
                    throw new BizException(503,"CREGIS_DIRECT_ALLOCATION_ANCHOR_INVALID");
                return new DedicatedAddress(number(candidate,"id"),address,network,-1,head,Instant.now().plusSeconds(5),false);
            }
            throw new BizException(503,"CREGIS_DIRECT_ADDRESS_POOL_UNAVAILABLE");
        }
        var candidates = poolCandidates(network);
        boolean pending = false;
        for (var candidate : candidates) {
            String address = (String) candidate.get("address");
            AllocationProof proof;
            try {
                proof = allocationProof(network,address,number(candidate,"createdSecond"));
            } catch (RuntimeException failure) {
                if (!allocationProofPending(failure)) throw failure;
                pending = true;
                continue;
            }
            if (proof != null) return new DedicatedAddress(number(candidate,"id"),address,network,
                    proof.finalized(),proof.head(),proof.expiresAt(),proof.verifying());
        }
        if (pending) throw new BizException(503,"CREGIS_DIRECT_ADDRESS_POOL_UNAVAILABLE");
        if (!candidates.isEmpty()) {
            if (candidates.stream().noneMatch(row -> network.chainId().equals(row.get("chainId"))))
                enqueueFallbackAddress(network,0,null);
            throw new BizException(409,"CREGIS_DIRECT_ADDRESS_REQUIRES_REVIEW");
        }
        throw new BizException(503,"CREGIS_DIRECT_ADDRESS_POOL_UNAVAILABLE");
    }

    /** Called inside the purchase transaction after locking the same provisioning gate as a wallet allocation. */
    public void dedicateAddress(DedicatedAddress candidate,String intent) {
        var proof = new AllocationProof(candidate.network(),candidate.finalized(),candidate.head(),candidate.expiresAt(),candidate.verifying(),false);
        var locked = db.lockPoolCandidate(config.getProjectId(),candidate.network().chainId(),candidate.poolId());
        Long id = null;
        if (locked != null && candidate.address().equals(locked.get("address")) && Instant.now().isBefore(candidate.expiresAt())) {
            id = candidate.network().sharesEvmAddress() ? provenAddressId(candidate.address(),proof) : candidate.poolId();
        }
        if (id == null || db.dedicatePoolAddress(id,intent,proof.head().number(),proof.head().hash())!=1)
            throw new BizException(409,"CREGIS_DIRECT_ADDRESS_ALLOCATION_RETRY");
    }

    /** Read-only metadata: does not call address(), allocation, pool maintenance or risk mutations. */
    public Map<String,Object> networkPolicy() {
        var policy = readableDepositPolicy();
        var rows = new ArrayList<Map<String,Object>>();
        for (var status : depositNetworkStatuses(policy, false)) {
            var row = new LinkedHashMap<String,Object>();
            row.put("network", status.network());
            row.put("enabled", "AVAILABLE".equals(status.state()));
            row.put("state", status.state());
            row.put("disabledReason", status.reason());
            row.put("confirmations", policy == null ? null : policy.confirmations());
            row.put("feeUsdt", policy == null ? null : policy.feeUsdt());
            row.put("minDepositUsdt", policy == null ? null : policy.minDepositUsdt());
            row.put("feeUsdtExact", policy == null ? null : policy.feeUsdt().toPlainString());
            row.put("minDepositUsdtExact", policy == null ? null : policy.minDepositUsdt().toPlainString());
            rows.add(row);
        }
        return Map.of("networks", rows);
    }

    public record DepositNetworkStatus(String network, Map<String,Object> operatorSwitch, String state, String reason) {}

    public List<DepositNetworkStatus> operatorNetworkStatuses() {
        return depositNetworkStatuses(readableDepositPolicy(), true);
    }

    private CregisDepositPolicy readableDepositPolicy() {
        try {
            return policies.current();
        } catch (DataAccessException | BizException unavailable) {
            return null;
        }
    }

    private List<DepositNetworkStatus> depositNetworkStatuses(CregisDepositPolicy policy, boolean operator) {
        boolean providerMode = config.getMode() == CregisProperties.Mode.PROVIDER;
        Map<String,Object> gate = null;
        if (providerMode) {
            try {
                gate = db.provisionGate();
            } catch (DataAccessException unavailable) {
                // The missing gate and a failed gate read both leave the client state unknown.
            }
        }
        var rows = new ArrayList<DepositNetworkStatus>();
        for (CregisNetwork network : CregisNetwork.values()) {
            Map<String,Object> business = null;
            boolean switchReadFailed = false;
            if (operator || providerMode) {
                try {
                    business = db.networkSwitch(network);
                } catch (DataAccessException unavailable) {
                    switchReadFailed = true;
                }
            }
            String reason = depositDisabledReason(network, business, gate, network != CregisNetwork.BEP20);
            if ("NETWORK_SWITCH_MISSING".equals(reason) && switchReadFailed) reason = "NETWORK_STATUS_UNAVAILABLE";
            if ("RISK_HOLD".equals(reason) && gate == null) reason = "DEPOSIT_GATE_UNAVAILABLE";
            if (reason == null && policy == null) reason = "CREGIS_DEPOSIT_POLICY_UNAVAILABLE";
            boolean unknown = reason != null && Set.of("NETWORK_SWITCH_MISSING", "NETWORK_STATUS_UNAVAILABLE",
                    "DEPOSIT_GATE_UNAVAILABLE", "CHAIN_PROOF_UNAVAILABLE", "CREGIS_DEPOSIT_POLICY_UNAVAILABLE").contains(reason);
            Map<String,Object> operatorSwitch = Map.of("state", switchReadFailed ? "READ_FAILED" : "NOT_PROVIDED");
            if (operator && business != null) {
                var value = business.get("depositEnabled");
                var version = business.get("version");
                operatorSwitch = value == null || version == null ? Map.of("state", "READ_FAILED")
                        : Map.of("state", "KNOWN", "value", on(business,"depositEnabled"), "version", version);
                if (value != null && version != null && business.get("emergencyReason") != null) {
                    operatorSwitch = new LinkedHashMap<>(operatorSwitch);
                    operatorSwitch.put("emergencyReason", business.get("emergencyReason"));
                }
            }
            rows.add(new DepositNetworkStatus(network.network(), operatorSwitch,
                    unknown ? "UNKNOWN" : reason == null ? "AVAILABLE" : "UNAVAILABLE", reason));
        }
        return rows;
    }
    private String depositDisabledReason(CregisNetwork network,Map<String,Object> business,Map<String,Object> gate,
                                         boolean checkAddressAvailability) {
        if(config.getMode()!=CregisProperties.Mode.PROVIDER || !config.isDepositEnabled() || !config.isDepositCreditEnabled()
                || !config.depositNetworkEnabled(network) || !config.networkConfigured(network))return "NOT_CONFIGURED";
        if(business==null)return "NETWORK_SWITCH_MISSING";
        if(!on(business,"depositEnabled"))return "NETWORK_SWITCH_OFF";
        if(gate==null || !"IDLE".equals(gate.get("state")))return "RISK_HOLD";
        if(!on(gate,"assignEnabled") || !on(gate,"creditEnabled"))return "GLOBAL_SWITCH_OFF";
        if(checkAddressAvailability) {
            try {
                if(router.provider().projectCoins().stream().noneMatch(coin->coin.addressEnabled()
                        && network.chainId().equals(coin.chainId()) && network.tokenMatches(coin.tokenId())))return "ADDRESS_ASSET_UNAVAILABLE";
                if (network == CregisNetwork.ERC20) chain.head(network, Duration.ofSeconds(3));
                else chain.head(network);
            } catch(RuntimeException unavailable) { return "CHAIN_PROOF_UNAVAILABLE"; }
        }
        return null;
    }

    private boolean depositEnabled(CregisNetwork network) {
        return config.depositNetworkEnabled(network) && db.networkDepositEnabled(network);
    }

    private boolean depositEnabledLocked(CregisNetwork network) {
        return config.depositNetworkEnabled(network) && db.networkDepositEnabledLocked(network);
    }

    private Map<String,Object> preparingAddress(CregisNetwork network) {
        return Map.of("enabled", false, "creditEnabled", false, "network", network.network(),
                "reason", "CREGIS_ADDRESS_PREPARING");
    }

    /** Bounded batches; the database gate coordinates creators across backend instances. */
    @Scheduled(fixedDelayString = "${NEXION_CREGIS_POOL_MAINTENANCE_MS:10000}")
    public void maintainAddressPool() {
        if(closing || !poolMaintenanceRunning.compareAndSet(false,true)) return;
        try {
            if (config.getMode()!=CregisProperties.Mode.PROVIDER || !config.isDepositEnabled()
                    || !config.isDepositCreditEnabled() || config.getDepositConfirmations()<15) return;
            CregisNetwork evm = null;
            boolean precheckShared = false;
            var gate = db.provisionGate();
            if (gate != null && "IDLE".equals(gate.get("state")) && on(gate,"assignEnabled") && on(gate,"creditEnabled")
                    && (canUseNetwork(CregisNetwork.BEP20) || canUseNetwork(CregisNetwork.ERC20))) {
                try {
                    var coins = router.provider().projectCoins();
                    evm = evmProvisioningNetwork(coins);
                    precheckShared = evm != null && canUseNetwork(evm.otherEvmNetwork())
                            && addressAssetAvailable(evm.otherEvmNetwork(),coins);
                }
                catch (CregisGatewayException unavailable) {
                    log.warn("Cregis shared pool submission deferred: {}",safeReason(unavailable));
                }
            }
            for (var network : CregisNetwork.values()) {
                if (!closing && config.networkConfigured(network))
                    maintainAddressPool(network,!network.sharesEvmAddress() || network==evm,depositEnabled(network));
            }
            if (precheckShared && !closing && poolPrecheckRunning.compareAndSet(false,true)) {
                try {
                    poolWorkers.execute(() -> {
                        try { precheckSharedPoolAddress(); }
                        finally { poolPrecheckRunning.set(false); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    poolPrecheckRunning.set(false);
                }
            }
        }
        finally { poolMaintenanceRunning.set(false); }
    }

    private void precheckSharedPoolAddress() {
        long projectId = config.getProjectId();
        var gate = db.provisionGate();
        if (closing || gate == null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled")
                || !on(gate,"creditEnabled") || !canUseNetwork(CregisNetwork.BEP20) || !canUseNetwork(CregisNetwork.ERC20)) return;
        if (!bep20ScanBehind && !chain.bep20BackgroundShouldYield())
            precheckSharedPoolAddress(projectId,CregisNetwork.BEP20,bep20Precheck);
        if (closing || erc20ScanBehind || Instant.now().isBefore(nextErc20Precheck)
                || chain.erc20HistoryCoolingDown()) return;
        nextErc20Precheck = Instant.now().plusSeconds(60);
        // Unresolved bindings can remain in the queue indefinitely. Still allow one idle slice
        // every fifth opportunity, subject to the same per-request priority and cooldown checks.
        if ((db.pendingErc20Delivery(projectId) || !db.missingErc20Bindings(projectId,0,1).isEmpty())
                && ++erc20PrecheckDeferrals < 5) return;
        erc20PrecheckDeferrals = 0;
        precheckSharedPoolAddress(projectId,CregisNetwork.ERC20,erc20Precheck);
    }

    private void precheckSharedPoolAddress(long projectId, CregisNetwork sibling, PoolPrecheck progress) {
        var candidate = db.unpairedPoolCandidate(projectId,sibling.otherEvmNetwork().chainId(),progress.afterId);
        if (candidate == null) {
            progress.afterId = 0;
            return;
        }
        long id = number(candidate,"id");
        if (progress.retryId != id) {
            progress.retryId = id;
            progress.retries = 0;
        }
        String address = (String) candidate.get("address");
        long created = number(candidate,"createdSecond");
        boolean ethereum = sibling == CregisNetwork.ERC20;
        var before = ethereum ? chain.erc20PoolHistoryPosition(address,created) : null;
        try {
            // Prove the missing chain without taking the foreground allocation scan lock.
            if (ethereum) chain.precheckErc20PoolAddress(() -> allocationProof(sibling,address,created,false));
            else allocationProof(sibling,address,created,false);
        } catch (RuntimeException failure) {
            if (ethereum && allocationProofPending(failure)) {
                var after = chain.erc20PoolHistoryPosition(address,created);
                // A completed slice is progress, not one of the four failed attempts.
                if (after != null && !after.equals(before)) {
                    progress.retries = 0;
                    log.info("Cregis ERC20 pool history progress nextBlock={} searchEnd={}",after.next(),after.searchEnd());
                    return;
                }
                if (chain.erc20HistoryCoolingDown()) return;
            }
            if (allocationProofPending(failure) && ++progress.retries < 4) return;
            log.warn("Cregis {} shared pool precheck deferred: {}",sibling,safeReason(failure));
        }
        progress.afterId = id;
    }
    private void maintainAddressPool(CregisNetwork network,boolean refill,boolean networkEnabled) {
        if (closing) return;
        try {
            if (networkEnabled) {
                transactions.executeWithoutResult(ignored -> {
                    if (db.lockProvisionGate() == null) return;
                    if (db.expireProvisioning(config.getProjectId(), network.chainId()) > 0
                            || db.unknownAddressCount(config.getProjectId(), network.chainId()) > 0) db.blockProvisionGateAny();
                });
            }
            Map<String,Object> gate = db.provisionGate();
            if (gate == null) return;
            boolean acceptingDeposits = networkEnabled && on(gate,"assignEnabled") && on(gate,"creditEnabled")
                    && java.util.Set.of("IDLE","BUSY").contains(String.valueOf(gate.get("state")));
            var policy=CregisAddressPoolPolicy.from(db.poolPolicy(poolPolicyNetwork(network)));
            var rows = acceptingDeposits ? db.verifyingCandidates(config.getProjectId(),network.chainId(),policy.batchSize())
                    : db.approvedVerifyingAddresses(config.getProjectId(),network.chainId(),policy.batchSize());
            if (!acceptingDeposits && rows.isEmpty()) return;
            if (network == CregisNetwork.ERC20 && !refill && rows.isEmpty()
                    && db.queuedAddressCount(config.getProjectId(),network.chainId()) == 0) return;
            long finalized=chain.finalizedHeight(network,config.getDepositConfirmations());
            var candidates=new java.util.concurrent.ConcurrentLinkedQueue<>(rows);
            parallelPoolWork(policy.concurrency(),()->{
                Map<String,Object> candidate;
                while(!closing && (candidate=candidates.poll())!=null) {
                    try {verifyPoolCandidate(network,candidate,finalized,!acceptingDeposits);}
                    catch(RuntimeException failure) {log.warn("Cregis candidate verification deferred: {}",safeReason(failure));}
                }
            });
            if(closing || !acceptingDeposits) return;
            if (refill) enqueuePoolAddresses(network,true);
            dispatchQueuedAddresses(network,policy,!refill);
        } catch (RuntimeException failure) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
            String reason = cause instanceof java.sql.SQLException sql ? "SQL_" + sql.getErrorCode() : safeReason(failure);
            log.warn("Cregis address pool maintenance deferred: network={} reason={} cause={}",
                    network, reason, cause.getClass().getSimpleName());
        }
    }

    private void parallelPoolWork(int concurrency,Runnable worker) {
        var work=new java.util.ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        for(int i=0;i<concurrency && !closing;i++) work.add(java.util.concurrent.CompletableFuture.runAsync(worker,poolWorkers));
        java.util.concurrent.CompletableFuture.allOf(work.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
    }

    public Map<String, Object> provisionPoolAddress(CregisNetwork network) {
        if (config.getMode()!=CregisProperties.Mode.PROVIDER || !canUseNetwork(network))
            throw new BizException(503,"CREGIS_PROVISION_NOT_CONFIGURED");
        var gate = db.provisionGate();
        if (gate == null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled") || !on(gate,"creditEnabled"))
            throw new BizException(409,"CREGIS_PROVISION_GATE_BLOCKED");
        CregisNetwork source = network.sharesEvmAddress() ? evmProvisioningNetwork(router.provider().projectCoins()) : network;
        if (source == null) throw new BizException(503,"CREGIS_PROVISION_NOT_CONFIGURED");
        int added=enqueuePoolAddresses(source,false);
        if(added==0) throw new BizException(409,"CREGIS_PROVISION_GATE_BLOCKED");
        return Map.of("state","QUEUED","count",added);
    }

    private int enqueuePoolAddresses(CregisNetwork network,boolean automatic) {
        if (!depositEnabled(network) || !config.networkConfigured(network) || config.getMode() != CregisProperties.Mode.PROVIDER || config.getProjectId() <= 0
                || config.getDepositConfirmations() < 15) throw new BizException(503,"CREGIS_PROVISION_NOT_CONFIGURED");
        return transactions.execute(ignored -> {
            Map<String,Object> gate=db.lockProvisionGate();
            if(gate==null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled") || !on(gate,"creditEnabled")
                    || !depositEnabledLocked(network)) return 0;
            var policyNetwork = poolPolicyNetwork(network);
            var raw=db.poolPolicy(policyNetwork);
            if(poolSubmissionPaused(raw)) return 0;
            if (network.sharesEvmAddress()) {
                db.cancelNetworkQueue(config.getProjectId(),network.otherEvmNetwork().chainId());
                db.cancelLegacyErc20Queue(config.getProjectId());
            }
            var policy=CregisAddressPoolPolicy.from(raw);
            if(automatic && !policy.enabled()) return 0;
            // Only defer an idle automatic poll. Allocation, manual requests and dispatch always read live stock.
            var idle = idlePools.get(policyNetwork);
            if (automatic && !on(raw,"refillActive") && idle != null && idle.projectId()==config.getProjectId()
                    && policy.equals(idle.policy()) && Instant.now().isBefore(idle.checkAfter())) return 0;
            idlePools.remove(policyNetwork);
            int available=db.availableAddressCount(config.getProjectId(),network.chainId());
            boolean active=on(raw,"refillActive") || available<policy.lowWatermark();
            if (automatic && !active) {
                idlePools.put(policyNetwork,new IdlePool(config.getProjectId(),policy,Instant.now().plusSeconds(30)));
            }
            if(available>=policy.target()) {db.setPoolRefillActive(policyNetwork,false);return 0;}
            if(automatic && !active) return 0;
            int count=Math.min(automatic?policy.batchSize():1,Math.max(0,policy.target()-available-db.outstandingAddressCount(config.getProjectId(),network.chainId())));
            if(active) db.setPoolRefillActive(policyNetwork,true);
            for (int i=0;i<count;i++) {
                String requestId = (network.sharesEvmAddress() ? "evm-" : "") + UUID.randomUUID();
                if (db.enqueuePoolAddress(config.getProjectId(),network.chainId(),requestId)!=1)
                    throw new IllegalStateException("CREGIS_ADDRESS_QUEUE_INSERT_FAILED");
            }
            return count;
        });
    }

    private void enqueueFallbackAddress(CregisNetwork network,long userId,Map<String,Object> expectedSibling) {
        // The physical pool may be full even though none of its addresses can be proven on this chain.
        transactions.executeWithoutResult(ignored -> {
            var gate = db.lockProvisionGate();
            if (gate==null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled") || !on(gate,"creditEnabled")
                    || !depositEnabledLocked(network)) return;
            if (userId>0 && (userAddress(network,userId)!=null
                    || !java.util.Objects.equals(expectedSibling,userAddress(network.otherEvmNetwork(),userId)))) return;
            var raw = db.poolPolicy(poolPolicyNetwork(network));
            if (!CregisAddressPoolPolicy.from(raw).enabled() || poolSubmissionPaused(raw)
                    || db.fallbackAddressPending(config.getProjectId(),network.chainId())>0) return;
            if (db.enqueuePoolAddress(config.getProjectId(),network.chainId(),"evm-fallback-"+UUID.randomUUID())!=1)
                throw new IllegalStateException("CREGIS_ADDRESS_QUEUE_INSERT_FAILED");
        });
    }

    private void dispatchQueuedAddresses(CregisNetwork network,CregisAddressPoolPolicy batchPolicy,boolean fallbackOnly) {
        var remaining=new java.util.concurrent.atomic.AtomicInteger(batchPolicy.batchSize());
        parallelPoolWork(batchPolicy.concurrency(),()->{
            while(!closing && remaining.getAndDecrement()>0) {
                try {if(!submitQueuedAddress(network,fallbackOnly)) return;}
                catch(RuntimeException failure) {log.warn("Cregis address submission deferred: {}",safeReason(failure));return;}
            }
        });
    }

    private boolean submitQueuedAddress(CregisNetwork network,boolean fallbackOnly) {
        var policyNetwork = poolPolicyNetwork(network);
        if(poolSubmissionPaused(db.poolPolicy(policyNetwork))) return false;
        if(db.queuedAddressCount(config.getProjectId(),network.chainId())==0) return false;
        var coins = router.provider().projectCoins();
        if(!addressAssetAvailable(network,coins)) throw new BizException(503,"CREGIS_PROJECT_COIN_UNAVAILABLE");
        long creationBlock=chain.head(network).number();
        CregisNetwork other = network.sharesEvmAddress() ? network.otherEvmNetwork() : null;
        Long otherBlock = other != null && canUseNetwork(other) && addressAssetAvailable(other,coins)
                ? optionalCreationBlock(other) : null;
        Map<String,Object> request=transactions.execute(ignored->{
            var gate=db.lockProvisionGate();
            if(gate==null || !"IDLE".equals(gate.get("state")) || !on(gate,"assignEnabled") || !on(gate,"creditEnabled") || !depositEnabledLocked(network)) return null;
            var raw=db.poolPolicy(policyNetwork);var policy=CregisAddressPoolPolicy.from(raw);
            if(poolSubmissionPaused(raw) || db.submittingAddressCount(config.getProjectId(),network.chainId())>=policy.concurrency()) return null;
            var row=fallbackOnly ? db.lockFallbackQueuedAddress(config.getProjectId(),network.chainId())
                    : db.lockQueuedAddress(config.getProjectId(),network.chainId());
            if(row==null || row.isEmpty()) return null;
            if(!((String) row.get("requestId")).startsWith("evm-fallback-")
                    && db.availableAddressCount(config.getProjectId(),network.chainId())+db.pendingAddressCount(config.getProjectId(),network.chainId())>=policy.target()) {
                db.cancelQueuedAddress(((Number)row.get("id")).longValue());return null;
            }
            if(db.claimQueuedAddress(((Number)row.get("id")).longValue(),creationBlock)!=1)
                throw new IllegalStateException("CREGIS_ADDRESS_QUEUE_CLAIM_FAILED");
            return row;
        });
        if(request==null) return false;
        String requestId=(String)request.get("requestId");
        try {
            var created=router.provider().createAddress(network.chainId(),
                    "UVEL USDT "+(network.sharesEvmAddress() ? "EVM" : network.network()),router.depositCallbackUrl(),requestId);
            if(!network.chainId().equals(created.chainId()) || created.address()==null || !network.validAddress(created.address()))
                throw new IllegalStateException("CREGIS_ADDRESS_CREATE_INVALID");
            String address = network.normalizeAddress(created.address());
            Long verifiedOtherBlock = otherBlock != null && optionalAddressOwnership(other,address) ? otherBlock : null;
            transactions.executeWithoutResult(ignored -> {
                db.lockProvisionGate();
                if ((other != null && db.addressOnNetwork(config.getProjectId(),other.chainId(),address)!=null)
                        || db.recordPoolCandidate(requestId,address)!=1)
                    throw new IllegalStateException("CREGIS_ADDRESS_CANDIDATE_CONFLICT");
                if (verifiedOtherBlock != null && db.trackSharedPoolAddress(config.getProjectId(),other.chainId(),address,
                        UUID.randomUUID().toString(),verifiedOtherBlock)!=1)
                    throw new IllegalStateException("CREGIS_ADDRESS_ALIAS_INSERT_FAILED");
            });
            return true;
        } catch(RuntimeException failure) {
            transactions.executeWithoutResult(ignored->{
                db.lockProvisionGate();
                if(failure instanceof CregisGatewayException rejected && rejected.kind()==CregisGatewayException.Kind.REJECTED) {
                    db.rejectPoolAttempt(requestId);
                    db.pausePoolSubmission(policyNetwork,safeReason(failure),"CREGIS_ADDRESS_RATE_LIMITED".equals(failure.getMessage())?60:900);
                } else {db.unknownPoolAttempt(requestId);db.blockProvisionGateAny();}
            });
            throw failure;
        }
    }

    private boolean addressAssetAvailable(CregisNetwork network,List<CregisGateway.Coin> coins) {
        return coins.stream().anyMatch(coin -> coin.addressEnabled()
                && network.chainId().equals(coin.chainId()) && network.tokenMatches(coin.tokenId()));
    }

    private Long optionalCreationBlock(CregisNetwork network) {
        try {
            return chain.head(network,Duration.ofSeconds(3)).number();
        } catch (IllegalStateException unavailable) {
            if (java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_BSC_PROOF_INVALID")
                    .contains(String.valueOf(unavailable.getMessage()))) return null;
            throw unavailable;
        }
    }

    private boolean optionalAddressOwnership(CregisNetwork network,String address) {
        try {
            return router.provider().addressBelongs(network.chainId(),address);
        } catch (CregisGatewayException unavailable) {
            return false;
        }
    }

    private boolean poolSubmissionPaused(Map<String,Object> raw) {
        return raw != null && ("CREGIS_ADDRESS_QUOTA_EXCEEDED".equals(raw.get("lastError"))
                || raw.get("retryAfter") instanceof Number until && until.longValue() > System.currentTimeMillis());
    }

    public List<Map<String, Object>> deposits(long userId) {
        if (userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return List.of();
        if (config.getDepositConfirmations() < 15) throw new BizException(503, "CREGIS_CONFIRMATIONS_INVALID");
        return db.deposits(userId, config.getProjectId(), config.getDepositConfirmations()).stream().map(row -> {
            Map<String, Object> result = new java.util.LinkedHashMap<>(row);
            result.put("grossAmountUsdtExact", ((BigDecimal) row.get("grossAmountUsdt")).toPlainString());
            result.put("creditedUsdtExact", ((BigDecimal) row.get("creditedUsdt")).toPlainString());
            return result;
        }).toList();
    }

    public Map<String,Object> dustRecords(String network, BusinessDateWindow date, long cursor, ReadScope scope) {
        if (cursor < 0) throw new BizException(400, "CREGIS_DEPOSIT_PAGE_INVALID");
        String chainId = null;
        if (network != null && !network.isBlank()) {
            try { chainId = CregisNetwork.fromNetwork(network.trim()).chainId(); }
            catch (IllegalArgumentException invalid) { throw new BizException(422, "CREGIS_NETWORK_UNSUPPORTED"); }
        }
        var rows = db.dustRecords(config.getProjectId(), chainId, date, cursor, scope, null);
        var items = rows.size() > 50 ? rows.subList(0, 50) : rows;
        for (var item : items) {
            item.putIfAbsent("userId", null);
            item.putIfAbsent("fromAddress", null);
        }
        var page = new LinkedHashMap<String,Object>();
        page.put("items", items);
        page.put("nextCursor", rows.size() > 50 ? items.get(49).get("observationId") : null);
        return page;
    }

    public Map<String, Object> adminDeposits(long beforeId, int limit) {
        return adminDeposits(beforeId, limit, null, null, null, BusinessDateWindow.parse(null, null), null, null);
    }

    public Map<String, Object> adminDeposits(long beforeId, int limit, Long userId, String status, String keyword,
            BusinessDateWindow date, ReadScope scope, Long advisorAdminId) {
        if (beforeId < 0 || limit < 1 || limit > 50)
            throw new BizException(400, "CREGIS_DEPOSIT_PAGE_INVALID");
        if (config.getMode() != CregisProperties.Mode.PROVIDER)
            return Map.of("available", false, "items", List.of(), "hasMore", false, "nextBeforeId", "0");
        List<Map<String, Object>> rows = db.adminDeposits(config.getProjectId(), beforeId, limit + 1,
                userId, status == null || status.isBlank() ? null : status.trim(),
                keyword == null || keyword.isBlank() ? null : keyword.trim(), date, scope, advisorAdminId);
        boolean hasMore = rows.size() > limit;
        List<Map<String, Object>> items = hasMore ? rows.subList(0, limit) : rows;
        items.forEach(CregisDepositService::includeHoldReason);
        String nextBeforeId = items.isEmpty() ? "0" : String.valueOf(items.get(items.size() - 1).get("id"));
        return Map.of("available", true, "items", items, "hasMore", hasMore, "nextBeforeId", nextBeforeId);
    }

    public Map<String, Object> exceptions() {
        return exceptions(0);
    }

    public Map<String, Object> exceptions(long heldBeforeId) {
        if (heldBeforeId < 0) throw new BizException(400, "CREGIS_DEPOSIT_PAGE_INVALID");
        var payout=payouts.readPolicyCapability();
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return Map.ofEntries(
                Map.entry("mode", "DISABLED"), Map.entry("depositEnabled", false),
                Map.entry("depositCreditEnabled", false),
                Map.entry("providerPayout", payout),
                Map.entry("addressPool", Map.of("available", false, "total", 0, "unassigned", 0,
                        "assigned", 0, "verifying", 0, "unknown", 0, "limit", 0)),
                Map.entry("provisionGate", Map.of("state", "DISABLED")),
                Map.entry("uncertainAddresses", List.of()), Map.entry("heldDeposits", List.of()),
                Map.entry("dustObservations", List.of()),
                Map.entry("heldDeliveries", List.of()), Map.entry("heldDeliveriesHasMore", false),
                Map.entry("heldDeliveriesNextBeforeId", "0"),
                Map.entry("failedDeliveries", List.of()), Map.entry("pendingAcceptedDeliveries", 0),
                Map.entry("pendingDeliveries", List.of()), Map.entry("openReviewCaseCount", 0),
                Map.entry("openRiskAlertCount", 0),
                Map.entry("unattributed", List.of()), Map.entry("providerMissing", List.of()));
        Map<String, Object> gate = db.provisionGate();
        Map<String, Object> status = new java.util.LinkedHashMap<>();
        status.put("mode", "PROVIDER");
        status.put("depositEnabled", config.isDepositEnabled());
        status.put("depositCreditEnabled", config.isDepositCreditEnabled());
        status.put("providerPayout", payout);
        status.put("networkCapabilities",payouts.networkCapabilities(payout));
        var networkSwitches=new java.util.ArrayList<Map<String,Object>>();
        for(var network:CregisNetwork.values()) {
            var raw=db.networkSwitch(network);
            if(raw==null)throw new IllegalStateException("CREGIS_NETWORK_SWITCH_MISSING");
            var row=new java.util.LinkedHashMap<String,Object>(raw);row.put("depositEnabled",on(raw,"depositEnabled"));
            String reason=depositDisabledReason(network,raw,gate,network==CregisNetwork.TRC20);
            row.put("depositAvailable",reason==null);row.put("depositDisabledReason",reason);
            row.put("addressAvailable",db.availableAddressCount(config.getProjectId(),network.chainId())>0);
            networkSwitches.add(row);
        }
        status.put("networkSwitches",networkSwitches);
        Map<String, Object> addressPool = new java.util.LinkedHashMap<>(db.addressPool(config.getProjectId(), CregisNetwork.BEP20.chainId()));
        addressPool.put("unassigned",db.availableAddressCount(config.getProjectId(),CregisNetwork.BEP20.chainId()));
        addressPool.put("sharedPool","EVM");
        addressPool.put("available", true);
        addressPool.put("limit", 0); // Zero means no account/address-count cap.
        var poolRaw=db.poolPolicy(CregisNetwork.BEP20);
        var poolPolicy=CregisAddressPoolPolicy.from(poolRaw);
        addressPool.put("reserveTarget",poolPolicy.target());
        addressPool.put("lowWatermark",poolPolicy.lowWatermark());
        addressPool.put("batchSize",poolPolicy.batchSize());
        addressPool.put("concurrency",poolPolicy.concurrency());
        addressPool.put("lastError",poolRaw.get("lastError"));
        addressPool.put("retryAfter",poolRaw.get("retryAfter"));
        addressPool.put("automatic",poolPolicy.enabled() && config.isDepositEnabled() && config.isDepositCreditEnabled());
        status.put("addressPool", addressPool);
        var addressPools=new java.util.LinkedHashMap<String,Object>();
        for(var network:CregisNetwork.values()) {
            var pool=new java.util.LinkedHashMap<>(network.sharesEvmAddress()?addressPool:db.addressPool(config.getProjectId(),network.chainId()));
            if (!network.sharesEvmAddress()) pool.put("unassigned",db.availableAddressCount(config.getProjectId(),network.chainId()));
            pool.put("network",network.network()); pool.put("configured",config.networkConfigured(network));
            var raw=db.poolPolicy(poolPolicyNetwork(network));
            if(raw==null || raw.isEmpty()) {pool.put("available",false);addressPools.put(network.network(),pool);continue;}
            var policy=CregisAddressPoolPolicy.from(raw);
            pool.put("reserveTarget",policy.target());pool.put("lowWatermark",policy.lowWatermark());
            pool.put("batchSize",policy.batchSize());pool.put("concurrency",policy.concurrency());
            pool.put("lastError",raw.get("lastError"));pool.put("retryAfter",raw.get("retryAfter"));
            pool.put("available",config.networkConfigured(network) && depositEnabled(network));pool.put("limit",0);
            pool.put("automatic",policy.enabled() && config.isDepositEnabled() && config.isDepositCreditEnabled() && depositEnabled(network));
            addressPools.put(network.network(),pool);
        }
        status.put("addressPools",addressPools);
        status.put("provisionGate", gate == null ? Map.of("state", "MISSING") : gate);
        status.put("unresolvedExposureUsdt", db.unresolvedExposure(config.getProjectId()));
        status.put("riskAlerts", withRiskAlertChainFields(db.riskAlerts(config.getProjectId())));
        status.put("openRiskAlertCount", db.openRiskAlertCount(config.getProjectId()));
        status.put("reconcileRuns", db.reconcileRuns(config.getProjectId()));
        status.put("reviewCases", db.reviewCases(config.getProjectId(), 0));
        status.put("openReviewCaseCount", db.openReviewCaseCount(config.getProjectId()));
        status.put("switchCases", db.switchCases(config.getProjectId()));
        status.put("uncertainAddresses", db.uncertainAddresses(config.getProjectId()));
        status.put("dustObservations", db.dustObservations(config.getProjectId()));
        status.put("heldDeposits", java.util.stream.Stream.concat(db.heldDeposits(config.getProjectId()).stream(),
                db.matchedPrecisionHolds(config.getProjectId()).stream())
                .peek(CregisDepositService::includeHoldReason)
                .sorted(java.util.Comparator.comparing(row -> String.valueOf(row.get("createdAt")),
                        java.util.Comparator.reverseOrder()))
                .limit(50).toList());
        var heldDeliveries = db.heldDeliveries(config.getProjectId(), heldBeforeId);
        boolean heldHasMore = heldDeliveries.size() > 50;
        heldDeliveries.forEach(row -> row.putIfAbsent("observationId", null));
        status.put("heldDeliveries", heldHasMore ? heldDeliveries.subList(0, 50) : heldDeliveries);
        status.put("heldDeliveriesHasMore", heldHasMore);
        status.put("heldDeliveriesNextBeforeId", heldHasMore ? String.valueOf(heldDeliveries.get(49).get("id")) : "0");
        var failures = db.failedDeliveries(config.getProjectId());
        failures.forEach(row -> {
            row.putIfAbsent("firstFailedAt", null);
            row.putIfAbsent("lastAttemptAt", null);
        });
        status.put("failedDeliveries", failures);
        status.put("pendingAcceptedDeliveries", db.pendingAcceptedDeliveryCount(config.getProjectId(), 0));
        var pending = db.pendingAcceptedDeliveries(config.getProjectId());
        pending.forEach(row -> row.putIfAbsent("waitReason", null));
        status.put("pendingDeliveries", pending);
        status.put("unattributed", db.unattributedObservations(config.getProjectId()));
        status.put("providerMissing", db.providerMissing(config.getProjectId()));
        return status;
    }

    private static void includeHoldReason(Map<String, Object> row) {
        row.putIfAbsent("holdReason", null);
        if ("USER_NOT_ACTIVE".equals(row.get("holdReason"))) row.putIfAbsent("userStatus", null);
    }

    public List<Map<String, Object>> riskAlertsBefore(long beforeId) {
        if (beforeId <= 0) throw new BizException(400, "CREGIS_ALERT_CURSOR_INVALID");
        return config.getMode() == CregisProperties.Mode.PROVIDER
                ? withRiskAlertChainFields(db.riskAlertsBefore(config.getProjectId(), beforeId)) : List.of();
    }

    private static List<Map<String, Object>> withRiskAlertChainFields(List<Map<String, Object>> alerts) {
        for (var alert : alerts) {
            alert.putIfAbsent("txid", null);
            alert.putIfAbsent("address", null);
            alert.putIfAbsent("network", null);
        }
        return alerts;
    }

    /** Return the provider's literal acknowledgement only after a durable signed delivery. */
    public String receive(String raw) {
        return receive(raw, "127.0.0.1");
    }

    public String receive(String raw, String sourceIp) {
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return "rejected";
        String payload = raw == null ? "" : raw;
        if (payload.getBytes(StandardCharsets.UTF_8).length > 16_384) return "rejected";
        Map<String, Object> callback;
        try {
            callback = json.readValue(payload, new TypeReference<>() { });
            if (callback == null) callback = Map.of();
        } catch (Exception invalid) {
            callback = Map.of();
        }
        long now = Instant.now().toEpochMilli();
        boolean timestampValid = callback.get("timestamp") instanceof Number stamp
                && stamp.longValue() >= now - 300_000 && stamp.longValue() <= now + 300_000;
        boolean signatureValid = false;
        try {
            signatureValid = config.getApiKey() != null && !config.getApiKey().isBlank()
                    && signer.verify(config.getApiKey(), callback, String.valueOf(callback.get("sign")));
        } catch (IllegalArgumentException invalid) { /* preserve rejected delivery */ }
        boolean ipValid = config.allowsCallbackSourceIp(sourceIp);
        boolean accepted = timestampValid && signatureValid && ipValid && valid(callback, true);
        CregisNetwork acceptedNetwork=accepted ? CregisNetwork.fromAsset(String.valueOf(callback.get("chain_id")),String.valueOf(callback.get("token_id"))) : null;
        BigDecimal acceptedAmount = accepted ? CregisAmount.parseDeposit((String) callback.get("amount")) : null;
        if (accepted && !CregisAmount.isDust(acceptedAmount) && CregisAmount.validReconciliationAmount(acceptedNetwork, acceptedAmount)
                && acceptedAmount.scale() <= acceptedNetwork.decimals()
                && directPurchases != null && directPurchases.getObject().observeCregisCallback(callback)) return "success";
        String reason = accepted ? "OK" : !signatureValid ? "INVALID_SIGNATURE"
                : !ipValid ? "INVALID_SOURCE_IP" : !timestampValid ? "INVALID_TIMESTAMP" : "INVALID_FIELDS";
        String txid = accepted ? acceptedNetwork.normalizeTxid(String.valueOf(callback.get("txid"))) : null;
        String peer = sourceIp != null && sourceIp.length() <= 45
                && sourceIp.matches("[0-9a-fA-F:.]+") ? sourceIp : null;
        Map<String, Object> parsed = callback;
        String normalizedTxid = txid;
        boolean verifiedSignature = signatureValid;
        // Serialize the accepted inbox write with checker decisions and wallet credit.
        // Invalid evidence is retained without taking the financial gate lock.
        boolean stored = Boolean.TRUE.equals(transactions.execute(ignored -> {
            if (accepted && db.lockProvisionGate() == null)
                throw new IllegalStateException("CREGIS_DEPOSIT_RISK_GATE_MISSING");
            String address = accepted ? acceptedNetwork.normalizeAddress(String.valueOf(parsed.get("address"))) : null;
            Long height = accepted ? Long.parseLong(String.valueOf(parsed.get("block_height"))) : null;
            Long cid = accepted ? ((Number) parsed.get("cid")).longValue() : null;
            boolean oversized = accepted && !CregisAmount.validReconciliationAmount(acceptedNetwork, acceptedAmount);
            String dustStatus = null;
            if (accepted) {
                policies.discover(acceptedNetwork, config.getProjectId(), normalizedTxid);
                if (CregisAmount.isDust(acceptedAmount) || oversized) dustStatus = "DUST_PENDING";
            }
            // Keep the signed JSON when the inbox DECIMAL cannot represent the transfer.
            db.insertDelivery(sha256(payload), payload, cid, normalizedTxid, address, oversized ? null : acceptedAmount,
                    accepted ? 1 : 0, dustStatus != null ? dustStatus : reason,
                    peer, verifiedSignature ? 1 : 0, timestampValid ? 1 : 0, ipValid ? 1 : 0,
                    accepted ? config.getProjectId() : null, height);
            return accepted;
        }));
        return stored ? "success" : "rejected";
    }

    private boolean valid(Map<String, Object> c, boolean requireFresh) {
        if (c == null || config.getProjectId() <= 0 || config.getApiKey() == null
                || config.getApiKey().isBlank()) return false;
        CregisNetwork network;
        try { network=CregisNetwork.fromAsset(String.valueOf(c.get("chain_id")),String.valueOf(c.get("token_id"))); }
        catch(IllegalArgumentException unsupported) { return false; }
        Object pid = c.get("pid"), cid = c.get("cid"), timestamp = c.get("timestamp");
        if (!(pid instanceof Long || pid instanceof Integer) || ((Number) pid).longValue() != config.getProjectId()
                || !(cid instanceof Long || cid instanceof Integer) || ((Number) cid).longValue() <= 0
                || !(timestamp instanceof Long || timestamp instanceof Integer)
                || (requireFresh && ((Number) timestamp).longValue() < Instant.now().toEpochMilli() - 300_000)
                || (requireFresh && ((Number) timestamp).longValue() > Instant.now().toEpochMilli() + 300_000)
                || !network.chainId().equals(c.get("chain_id"))
                || !network.tokenMatches(String.valueOf(c.get("token_id")))
                || !("USDT".equalsIgnoreCase(String.valueOf(c.get("currency")))
                    || network.policyTokenId().equalsIgnoreCase(String.valueOf(c.get("currency")))
                    || network.currencyMatches(String.valueOf(c.get("currency"))))
                || !network.validAddress(String.valueOf(c.get("address")))
                || !network.validTxid(String.valueOf(c.get("txid")))
                || !(c.get("amount") instanceof String amount)
                || !String.valueOf(c.get("block_height")).matches("[0-9]{1,16}")
                || !("1".equals(String.valueOf(c.get("status"))) || "2".equals(String.valueOf(c.get("status"))))
                || !String.valueOf(c.get("nonce")).matches("[A-Za-z0-9]{6}")) return false;
        BigDecimal parsed = CregisAmount.parseDeposit(amount);
        if (parsed == null || (requireFresh && parsed.scale() > network.decimals())) return false;
        try { return signer.verify(config.getApiKey(), c, String.valueOf(c.get("sign"))); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private long pendingProviderAfterId;
    private long formerHoldAfterId;
    private long formerObservationAfterId;

    private void processFormerHolds() {
        long project = config.getProjectId();
        for (var event : db.formerMinimumHolds(project, formerHoldAfterId)) {
            formerHoldAfterId = number(event, "id");
            CregisNetwork network = networkOf(event);
            BigDecimal amount = ((BigDecimal) event.get("grossAmount")).stripTrailingZeros();
            String txid = (String) event.get("txid"), address = (String) event.get("address");
            long cid = number(event, "cid"), height = number(event, "blockNumber");
            try {
                if (CregisAmount.isDust(amount)) {
                    transactions.executeWithoutResult(ignored -> {
                        lockDepositGate();
                        if (db.pendingReviewCaseCount(project, number(event, "id")) != 0) return;
                        if (db.closeFormerDustEvent(number(event, "id")) == 1)
                            recordDust(network, new BscDepositProof.Observation(txid, (int)number(event, "logIndex"), address, amount, height));
                    });
                    continue;
                }
                var owners = db.addressOwner(project, network.chainId(), address);
                if (owners.size()!=1 || beforeAllocation(owners.get(0),height)) continue;
                var trades = relatedTrades(network, txid, address, cid);
                if (trades.size()!=1 || trades.get(0).status()!=1 || trades.get(0).cid()!=cid
                        || !network.chainId().equals(trades.get(0).chainId()) || !network.tokenMatches(trades.get(0).tokenId())
                        || !network.addressEquals(address,trades.get(0).address()) || amount.compareTo(trades.get(0).amount())!=0)
                    continue;
                var proof = chain.verifyLowAmountDeposit(network, txid, address, amount, height).orElse(null);
                if (proof == null || proof.logIndex()!=number(event,"logIndex")
                        || !proof.blockHash().equalsIgnoreCase((String)event.get("blockHash"))) continue;
                boolean mismatch = !allocationAnchorMatches(network, owners.get(0));
                transactions.execute(ignored -> settleOrHold(network,0,owners.get(0),cid,txid,address,amount,proof,mismatch));
            } catch (RuntimeException failure) {
                log.warn("Cregis previous minimum review {} deferred: {}", cid, safeReason(failure));
            }
        }
        for (var row : db.formerSmallObservations(project, formerObservationAfterId)) {
            formerObservationAfterId = number(row, "id");
            try {
                reconcileObservation(row);
            } catch (RuntimeException failure) {
                log.warn("Cregis small transfer {} deferred: {}", formerObservationAfterId, safeReason(failure));
            }
        }
        for (var row : db.historicalDust(project)) {
            transactions.executeWithoutResult(ignored -> {
                lockDepositGate();
                db.autoCloseDust(project, number(row, "id"));
            });
        }
    }

    // The full scan may advance only once the original row is durably queued for its own retry.
    void deferProviderRow(CregisNetwork network, CregisGateway.DepositRow row) {
        try {
            String evidence = json.writeValueAsString(row);
            db.insertChainRiskAlert(config.getProjectId(), "pending-" + sha256(evidence), "P2", "DEPOSIT_PENDING",
                    evidence, row.txid(), row.address(), network.network());
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("CREGIS_PENDING_ROW_INVALID", failure);
        }
    }

    @Scheduled(fixedDelayString = "${NEXION_CREGIS_DEPOSIT_RECONCILE_MS:30000}")
    public void reconcile() {
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return;
        if (config.getDepositConfirmations() < 15) return;
        List<Map<String, Object>> pending = db.pendingDeliveries(config.getProjectId());
        for (Map<String, Object> delivery : pending) {
            long id = ((Number) delivery.get("id")).longValue();
            try { process(id, delivery); }
            catch (RuntimeException unresolved) { db.markDeliveryRetry(id, safeReason(unresolved)); }
        }
        processFormerHolds();
        for (var pendingRow : db.pendingProviderRows(config.getProjectId(), pendingProviderAfterId)) {
            pendingProviderAfterId = number(pendingRow, "id");
            try {
                var row = json.readValue((String) pendingRow.get("evidence"), CregisGateway.DepositRow.class);
                var network = CregisNetwork.fromAsset(row.chainId(), row.tokenId());
                if (row.status() == 0 && !CregisAmount.isDust(row.amount())) {
                    var trades = router.provider().depositsByTxid(network, row.txid());
                    var current = trades.stream().filter(t -> t.cid() == row.cid()).findFirst().orElse(null);
                    if (current == null || current.status() == 0) continue;
                    if (materializeProviderRow(new CregisGateway.DepositRow(row.cid(), row.chainId(), row.tokenId(),
                            row.address(), row.amount(), row.txid(), current.status(), row.blockHeight(), row.blockTime())))
                        db.resolveProviderRow(config.getProjectId(), pendingProviderAfterId);
                } else if (materializeProviderRow(row)) db.resolveProviderRow(config.getProjectId(), pendingProviderAfterId);
            } catch (com.fasterxml.jackson.core.JsonProcessingException | RuntimeException unavailable) {
                log.warn("Cregis pending provider row {} deferred: {}", pendingProviderAfterId, unavailable.getMessage());
            }
        }
    }

    @Scheduled(fixedDelayString = "${NEXION_CREGIS_CHAIN_SCAN_MS:300000}")
    public void scanChain() {
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return;
        if (config.getDepositConfirmations() < 15) return;
        RuntimeException scanFailure=null;
        for(var network:CregisNetwork.values()) {
            if(!config.networkConfigured(network) && !db.hasNetworkActivity(network,config.getProjectId())) continue;
            try { long finalized=chain.finalizedHeight(network,config.getDepositConfirmations());
                scanTrackedAddresses(network,finalized);
                if (network == CregisNetwork.ERC20 || network == CregisNetwork.BEP20) {
                    Long next = db.cursor(network);
                    boolean behind = next == null || next <= finalized;
                    boolean wasBehind = network == CregisNetwork.BEP20 ? bep20ScanBehind : erc20ScanBehind;
                    if (behind) log.warn("Cregis {} scan lag nextBlock={} finalized={}",network,next,finalized);
                    else if (wasBehind) log.info("Cregis {} scan recovered nextBlock={} finalized={}",network,next,finalized);
                    if (network == CregisNetwork.BEP20) bep20ScanBehind = behind;
                    else erc20ScanBehind = behind;
                }
            } catch(RuntimeException failure) {
                if (network == CregisNetwork.ERC20) erc20ScanBehind = true;
                if (network == CregisNetwork.BEP20) bep20ScanBehind = true;
                scanFailure=failure;
                log.warn("Cregis {} scan deferred: {}",network,safeReason(failure));
            }
        }
        for (Map<String, Object> observation : db.missingObservations(config.getProjectId())) {
            try { reconcileObservation(observation); }
            catch (RuntimeException unresolved) {
                db.touchObservation(((Number) observation.get("id")).longValue(), safeReason(unresolved));
            }
        }
        if(scanFailure!=null) throw scanFailure;
    }

    @Scheduled(fixedDelayString = "${NEXION_CREGIS_CANONICAL_RECHECK_MS:30000}")
    public void recheckCanonical() {
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return;
        for (Map<String, Object> event : db.canonicalPending(config.getProjectId())) {
            CregisNetwork network=networkOf(event);
            if(!config.networkConfigured(network) && !db.hasNetworkActivity(network,config.getProjectId())) continue;
            try {
            long finalized=chain.finalizedHeight(network,config.getDepositConfirmations());
            long last = ((Number) event.get("lastCheckedBlock")).longValue();
            long next = Math.min(Math.min(last + 20, ((Number) event.get("canonicalUntil")).longValue()), finalized);
            if (next <= last) continue;
                BscDepositProof.Proof proof = chain.verify(network,(String) event.get("txid"),
                        (String) event.get("address"), (BigDecimal) event.get("grossAmount"),
                        ((Number) event.get("blockNumber")).longValue()).orElse(null);
                if(network==CregisNetwork.TRC20 && proof==null)continue;
                // An empty receipt or a lagging head cannot overturn a verified transfer in the same block.
                // Keep the checkpoint pending. A different canonical hash still triggers the original hold.
                if (network == CregisNetwork.BEP20 && proof == null
                        && chain.blockHash(network, number(event, "blockNumber")).equalsIgnoreCase((String) event.get("blockHash"))) {
                    log.warn("Cregis BEP20 canonical check deferred block={} reason=PROOF_PENDING",event.get("blockNumber"));
                    continue;
                }
                if (proof == null || proof.logIndex() != ((Number) event.get("logIndex")).intValue()
                        || !proof.blockHash().equalsIgnoreCase((String) event.get("blockHash"))) {
                    creditedIncident(network,event, "REORG_INVESTIGATING");
                    continue;
                }
                db.advanceCanonical(((Number) event.get("id")).longValue(), last, next, chain.blockHash(network,next));
            } catch (IllegalStateException failure) {
                if (!java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_TRON_PROOF_UNAVAILABLE").contains(String.valueOf(failure.getMessage())))
                    creditedIncident(network,event, "REORG_INVESTIGATING");
            }
        }
    }

    private void creditedIncident(CregisNetwork network,Map<String, Object> event, String kind) {
        long cid = ((Number) event.get("cid")).longValue();
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            List<Map<String, Object>> locked = db.lockEvent(network,config.getProjectId(), cid);
            if (locked.size() != 1) throw new IllegalStateException("CREGIS_INCIDENT_EVENT_MISSING");
            freezeLockedCreditedEvent(locked.get(0), cid, kind);
        });
    }

    private void freezeLockedCreditedEvent(Map<String, Object> current, long cid, String kind) {
        if (!"CREDITED".equals(current.get("status"))) return;
        long id = ((Number) current.get("id")).longValue();
        long userId = ((Number) current.get("userId")).longValue();
        var holdBefore = reorgResolutions.beforeIncident(userId);
        if (db.markCreditedIncident(id, kind) != 1)
            throw new IllegalStateException("CREGIS_INCIDENT_EVENT_CONFLICT");
        BigDecimal held = BigDecimal.ZERO;
        Map<String, Object> wallet = db.lockWallet(userId);
        if (wallet != null) {
            BigDecimal available = (BigDecimal) wallet.get("usdtAvailable");
            held = available.max(BigDecimal.ZERO).min((BigDecimal) current.get("netAmount"));
            if (held.signum() > 0) {
                if (db.reserveRiskAmount(userId, ((Number) wallet.get("version")).longValue(), held) != 1)
                    throw new IllegalStateException("CREGIS_INCIDENT_WALLET_CONFLICT");
            }
        }
        if (db.insertIncident(id, config.getProjectId(), cid, userId, kind, held) != 1)
            throw new IllegalStateException("CREGIS_INCIDENT_RECORD_FAILED");
        if (held.signum() > 0) {
            Long incidentId=db.latestIncidentId(id,kind);
            if (incidentId==null || incidentId<=0 || db.insertRiskHoldLedger("CR-" + cid + ":RISK:" + incidentId,
                    userId,held,((BigDecimal)wallet.get("usdtAvailable")).subtract(held),kind)!=1)
                throw new IllegalStateException("CREGIS_INCIDENT_LEDGER_FAILED");
        }
        reorgResolutions.recordIncident(id, kind, held, holdBefore);
    }

    void holdLateRefundCredit(CregisExceptionSourceService.Source source) {
        var events = db.lockEvent(source.network(), source.projectId(), source.cid());
        if (events.isEmpty()) return;
        var event = events.get(0);
        if (source.txid().equalsIgnoreCase((String)event.get("txid")) && number(event, "logIndex")==source.logIndex())
            freezeLockedCreditedEvent(event, source.cid(), "PROVIDER_CONFLICT_HOLD");
    }

    private void holdRelatedCredit(CregisNetwork network, long cid, String kind) {
        var events = db.lockEvent(network, config.getProjectId(), cid);
        if (!events.isEmpty()) freezeLockedCreditedEvent(events.get(0), cid, kind);
    }

    private void holdTransferCredit(CregisNetwork network, long cid, String txid, String address,
                                    BigDecimal amount, long height, String kind) {
        holdRelatedCredit(network, cid, kind);
        // A conflicting receipt can have a different CID. Never match a recipient by txid alone.
        var credits = db.creditedTransferCids(config.getProjectId(), network, txid, address, amount, height);
        if (credits.size() == 1) holdRelatedCredit(network, credits.get(0), kind);
    }

    private void holdDelivery(CregisNetwork network, long id, long cid, String txid, String address,
                              BigDecimal amount, long height, String reason) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            holdTransferCredit(network, cid, txid, address, amount, height, "CHAIN_MISMATCH_HOLD".equals(reason)
                    ? "REORG_INVESTIGATING" : "PROVIDER_CONFLICT_HOLD");
            db.finishDelivery(id, reason);
        });
    }

    private IllegalStateException stopScan(CregisNetwork network, String reason, String evidence) {
        db.blockAddressIntegrity(config.getProjectId(), reason, network + "/" + evidence);
        return new IllegalStateException(reason);
    }

    void scanTrackedAddresses(CregisNetwork network,long finalized) {
        if (network != CregisNetwork.BEP20) {
            scanAddressPages(network,finalized);
            return;
        }
        // Allocation, scheduled scan and reconciliation can request the same range concurrently.
        // Reuse only work completed while waiting. Independent passes still recheck 100 blocks.
        Long before = db.cursor(network);
        synchronized (allocationScanLocks.get(network)) {
            if (before == null || before <= finalized) {
                Long next = db.cursor(network);
                if (next != null && next > finalized) return;
            }
            scanAddressPages(network,finalized);
        }
    }

    private void scanAddressPages(CregisNetwork network,long finalized) {
        Map<String,Object> bounds = db.allocationBounds(config.getProjectId(), network.chainId());
        if (bounds == null || bounds.get("maxId") == null) {
            // An empty topup scan set is complete even when all proven pool addresses now belong to direct purchases.
            db.ensureCursor(network,finalized+1);Long cursor=db.cursor(network);
            if(cursor!=null&&cursor<=finalized)db.advanceCursor(network,finalized+1,cursor);
            return;
        }
        if (((Number) bounds.get("missingBlocks")).longValue() > 0) {
            db.blockProvisionGateAny();
            throw new IllegalStateException("CREGIS_ADDRESS_CREATION_BLOCK_MISSING");
        }
        long first = ((Number) bounds.get("firstBlock")).longValue();
        long maxId = ((Number) bounds.get("maxId")).longValue();
        db.ensureCursor(network,first);
        long cursor = db.cursor(network);
        long from = Math.max(first, cursor - 100);
        int window = network == CregisNetwork.BEP20 ? chain.bep20ScanWindow() : config.getChainScanBlocks();
        long to = Math.min(cursor + (long) window - 101, finalized);
        if (to >= from) {
            long afterId = 0;
            while (afterId < maxId) {
                List<Map<String,Object>> allocations = db.allocations(config.getProjectId(), network.chainId(), afterId, maxId);
                if (allocations.isEmpty()) throw stopScan(network, "CREGIS_ADDRESS_SCAN_PAGE_MISSING", "after=" + afterId);
                List<String> addresses = allocations.stream().map(row -> (String) row.get("address")).toList();
                for (BscDepositProof.Observation log : chain.scan(network,from, to, addresses)) {
                    if (addresses.stream().noneMatch(address -> network.addressEquals(log.address(), address)))
                        throw stopScan(network, "CREGIS_CHAIN_SCAN_ADDRESS_MISMATCH", log.address());
                    observePoolLog(network,log);
                }
                afterId = ((Number) allocations.get(allocations.size()-1).get("id")).longValue();
            }
            db.advanceCursor(network,Math.max(cursor, to + 1), cursor);
        }
        verifyPoolCandidate(network,finalized);
    }

    // All three inputs use the finalized log index. Neither a callback nor a provider row can invent a log.
    private boolean closeDustTransfer(CregisNetwork network, String txid, String address, BigDecimal amount,
                                      long height, Long successfulCid) {
        long project = config.getProjectId();
        // Scanners commit logs one at a time, then advance their cursor. Read progress before counting logs.
        boolean scanned = successfulCid != null && db.dustAddressScanned(project, network, address, height);
        var known = db.transferObservations(network, project, txid, address, height, amount);
        if (known.isEmpty() || known.stream().anyMatch(o -> !"DUST_CLOSED".equals(o.get("status")))) {
            if (height > chain.finalizedHeight(network, config.getDepositConfirmations())) return false;
            boolean found = false;
            for (var log : chain.scan(network, height, height, List.of(address))) {
                if (!network.addressEquals(address, log.address()))
                    throw stopScan(network, "CREGIS_CHAIN_SCAN_ADDRESS_MISMATCH", txid);
                if (txid.equalsIgnoreCase(log.txid()) && log.blockNumber()==height && log.amount().compareTo(amount)==0) {
                    recordDust(network, log);
                    found = true;
                }
            }
            if (!found) return false;
            if (successfulCid == null) return true;
            scanned = true;
            known = db.transferObservations(network, project, txid, address, height, amount);
        }
        // The provider supplies no log index. Never assign one CID to several identical logs.
        if (successfulCid != null && known.size() == 1)
            db.recordDustCid(project, number(known.get(0), "id"), successfulCid, scanned);
        return true;
    }

    public void recordDust(CregisNetwork network, BscDepositProof.Observation log) {
        if (!CregisAmount.isDust(log.amount())) throw new IllegalArgumentException("CREGIS_NOT_DUST");
        long project = config.getProjectId();
        boolean conflict = Boolean.TRUE.equals(transactions.execute(ignored -> {
            lockDepositGate();
            policies.discover(network, project, log.txid());
            var old = db.observationByLog(network, project, log.txid(), log.logIndex());
            if (old == null) {
                db.insertObservation(network, project, log.txid(), log.logIndex(), log.address(),
                        log.amount().toPlainString(), log.blockNumber(), "PROVIDER_MISSING");
                old = db.observationByLog(network, project, log.txid(), log.logIndex());
            } else if (observationChanged(network, old, log.address(), log.amount(), log.blockNumber())) {
                db.blockAddressIntegrity(project, "CREGIS_CHAIN_OBSERVATION_CONFLICT", network + "/" + log.txid());
                return true;
            }
            if (!"DUST_CLOSED".equals(old.get("status"))) db.autoCloseDust(project, number(old,"id"));
            db.holdPoolAddress(project, network.chainId(), log.address());
            return false;
        }));
        if (conflict) throw new IllegalStateException("CREGIS_CHAIN_OBSERVATION_CONFLICT");
    }

    private void observePoolLog(CregisNetwork network,BscDepositProof.Observation log) {
        if (CregisAmount.isDust(log.amount())) {
            recordDust(network, log);
            return;
        }
        String issue = transactions.execute(ignored -> {
            if (db.lockProvisionGate() == null)
                throw new IllegalStateException("CREGIS_RISK_GATE_MISSING");
            // A scan page may predate the atomic direct-purpose allocation of this previously unassigned address.
            if(directPurchases!=null&&directPurchases.getObject().ownsCregisAddress(network,log.address()))return null;
            var currentOwners = db.addressOwner(config.getProjectId(), network.chainId(), log.address());
            boolean assigned = currentOwners.size() == 1 && !beforeAllocation(currentOwners.get(0), log.blockNumber());
            var policy = policies.discover(network,config.getProjectId(), log.txid());
            Map<String, Object> observed = db.observationByLog(network,config.getProjectId(),
                    log.txid(), log.logIndex());
            if (observed != null) {
                if (observationChanged(network, observed, log.address(), log.amount(), log.blockNumber())) {
                    db.blockAddressIntegrity(config.getProjectId(), "CREGIS_CHAIN_OBSERVATION_CONFLICT", network + "/" + log.txid());
                    return "CREGIS_CHAIN_OBSERVATION_CONFLICT";
                }
            } else {
                if (db.insertObservation(network, config.getProjectId(), log.txid(), log.logIndex(),
                        log.address(), log.amount().toPlainString(), log.blockNumber(), "PROVIDER_MISSING") != 1)
                    throw new IllegalStateException("CREGIS_CHAIN_OBSERVATION_INSERT_FAILED");
                observed = db.observationByLog(network, config.getProjectId(), log.txid(), log.logIndex());
            }
            if (currentOwners.size() > 1)
                db.blockAddressIntegrity(config.getProjectId(), "MULTIPLE_OWNERS", network + "/" + log.address());
            if (assigned && "PROVIDER_MISSING".equals(observed.get("status"))) {
                String reason = dustReason(network, log.amount(), policy);
                if (reason != null) db.holdDustObservation(number(observed, "id"), reason);
            }
            if (!assigned && db.finishObservation(number(observed, "id"), "UNATTRIBUTED_HOLD",
                    currentOwners.size() == 1 ? "BEFORE_ALLOCATION" : "ADDRESS_UNATTRIBUTED") == 1) {
                alertUnattributed(network, log.txid(), log.address(), number(observed, "id"));
                db.holdPoolAddress(config.getProjectId(), network.chainId(), log.address());
            }
            return null;
        });
        if (issue != null) throw new IllegalStateException(issue);
    }

    private void verifyPoolCandidate(CregisNetwork network,long finalized) {
        Map<String, Object> candidate = db.verifyingCandidate(config.getProjectId(), network.chainId());
        if (candidate == null || candidate.isEmpty()) return;
        verifyPoolCandidate(network,candidate,finalized,false);
    }

    private void verifyPoolCandidate(CregisNetwork network,Map<String,Object> candidate,long finalized,
                                     boolean approvedResolution) {
        long creation = ((Number) candidate.get("creationBlock")).longValue();
        long checkpoint = ((Number) candidate.get("verificationBlock")).longValue();
        if (finalized < creation) return;
        long from = Math.max(creation, checkpoint - 100);
        int window = network == CregisNetwork.BEP20 ? chain.bep20ScanWindow() : config.getChainScanBlocks();
        long to = Math.min(checkpoint + (long) window - 101, finalized);
        String address = (String) candidate.get("address");
        if (to >= from) {
            for (var observation : chain.scan(network,from, to, List.of(address))) {
                if (!network.addressEquals(address,observation.address()))
                    throw stopScan(network, "CREGIS_CANDIDATE_SCAN_ADDRESS_MISMATCH", observation.address());
                observePoolLog(network,observation);
            }
            long next = Math.max(checkpoint, to + 1);
            if (db.advanceCandidateVerification(((Number) candidate.get("id")).longValue(), checkpoint, next) != 1) return;
            checkpoint = next;
        }
        if (checkpoint <= finalized) return;
        if (!router.provider().addressBelongs(network.chainId(), address)) {
            db.blockAddressIntegrity(config.getProjectId(), "ADDRESS_NOT_OWNED", network + "/" + address);
            db.holdPoolAddress(config.getProjectId(), network.chainId(), address);
            return;
        }
        if (db.addressObservationCount(network,config.getProjectId(), address, finalized) != 0
                || !router.provider().zeroAddressBalance(network.currency(), address)
                || !chain.zeroUsdtBalance(network,address)) {
            db.holdPoolAddress(config.getProjectId(), network.chainId(), address);
            return;
        }
        transactions.executeWithoutResult(ignored -> {
            Map<String,Object> gate = db.lockProvisionGate();
            if (gate == null) return;
            if (approvedResolution) {
                db.readyPoolCandidate(((Number) candidate.get("id")).longValue());
                return;
            }
            if (!java.util.Set.of("IDLE","BUSY").contains(String.valueOf(gate.get("state")))
                    || !on(gate,"assignEnabled")) return;
            db.readyPoolCandidate(((Number) candidate.get("id")).longValue());
            // Complete a legacy in-flight candidate after upgrading from the old BUSY workflow.
            if ("BUSY".equals(gate.get("state"))) db.releaseProvisionGate();
        });
    }

    private void alertUnattributed(CregisNetwork network, String txid, String address, long id) {
        db.insertChainRiskAlert(config.getProjectId(), "orphan-log-" + id, "P0", "PROVIDER_ORPHAN",
                "observation=" + id, txid, address, network.network());
    }

    private boolean needsPrecisionReview(BigDecimal amount) {
        return amount.stripTrailingZeros().scale() > 6 && !db.supportsEightDecimalDeposits();
    }

    private static String dustReason(CregisNetwork network, BigDecimal amount, CregisDepositPolicy policy) {
        if (!CregisAmount.validReconciliationAmount(network, amount.stripTrailingZeros()))
            return "AMOUNT_PRECISION_EXCEEDED";
        return amount.compareTo(policy.minDepositUsdt()) < 0 ? "BELOW_MINIMUM" : null;
    }

    private void reconcileObservation(Map<String, Object> observation) {
        CregisNetwork network=networkOf(observation);
        long observationId = number(observation, "id");
        String txid = (String) observation.get("txid");
        String address = (String) observation.get("address");
        BigDecimal amount = new BigDecimal((String) observation.get("rawAmount"));
        if (CregisAmount.isDust(amount)) {
            recordDust(network, new BscDepositProof.Observation(txid, (int)number(observation,"logIndex"), address,
                    amount, number(observation,"blockNumber")));
            return;
        }
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (owners.size() != 1) {
            holdUnattributedObservation(network, observationId, txid, address, number(observation, "blockNumber"), "ADDRESS_UNATTRIBUTED");
            return;
        }
        Map<String, Object> owner = owners.get(0);
        long height = ((Number) observation.get("blockNumber")).longValue();
        if (beforeAllocation(owner, height)) {
            holdUnattributedObservation(network, observationId, txid, address, height, "BEFORE_ALLOCATION");
            return;
        }
        var policy = policies.snapshot(network, config.getProjectId(), txid);
        String dust = dustReason(network, amount, policy);
        if (dust != null) {
            db.holdDustObservation(observationId, dust);
            return;
        }
        var providerTrades = relatedTrades(network, txid, address, 0);
        var matching = providerTrades.stream().filter(t -> network.chainId().equals(t.chainId())
                && network.tokenMatches(t.tokenId()) && network.addressEquals(t.address(), address)
                && t.amount().compareTo(amount) == 0).toList();
        var confirmed = matching.stream().filter(t -> t.status() == 1).toList();
        if (confirmed.size() != 1) {
            if (confirmed.size() > 1) {
                holdConflictingObservation(observationId, "TRADE_AMBIGUOUS");
            } else if (providerTrades.isEmpty() || matching.stream().anyMatch(t -> t.status() == 0)) {
                db.touchObservation(observationId, "CREGIS_TRADE_NOT_CONFIRMED");
            } else {
                String reason = matching.size() == 1 && matching.get(0).status() == 2
                        ? "PROVIDER_FAILED_HOLD" : "PROVIDER_MISMATCH_HOLD";
                holdConflictingObservation(observationId, reason);
            }
            return;
        }
        BscDepositProof.Proof proof;
        try { proof = chain.verify(network,txid, address, amount, height).orElse(null); }
        catch (IllegalStateException failure) {
            if (java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_TRON_PROOF_UNAVAILABLE").contains(String.valueOf(failure.getMessage()))) throw failure;
            holdConflictingObservation(observationId, "CHAIN_MISMATCH_HOLD");
            return;
        }
        if (proof == null) {
            db.touchObservation(observationId, "AWAITING_CONFIRMATIONS");
            return;
        }
        if (proof.logIndex() != ((Number) observation.get("logIndex")).intValue()) {
            holdConflictingObservation(observationId, "CHAIN_MISMATCH_HOLD");
            return;
        }
        long cid = confirmed.get(0).cid();
        long userId = number(owner, "userId");
        if (proof.confirmations() < policy.confirmations()) {
            db.touchObservation(observationId, "AWAITING_CONFIRMATIONS");
            return;
        }
        if (needsPrecisionReview(amount)) {
            holdMatchedPrecision(network, 0, userId, cid, txid, address, amount, proof);
            return;
        }
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        transactions.executeWithoutResult(ignored -> {
            if (settleOrHold(network, 0, owner, cid, txid, address, amount, proof, anchorMismatch)) {
                db.matchObservation(observationId);
            } else if (db.disputedTransfer(config.getProjectId(), network, cid, txid, address)) {
                db.finishObservation(observationId, "CHAIN_MISMATCH_HOLD", "DISPUTED_RECEIPT");
            }
        });
    }

    private void process(long deliveryId, Map<String, Object> delivery) {
        String raw = (String) delivery.get("rawJson");
        if (!sha256(raw).equalsIgnoreCase((String) delivery.get("payloadHash"))) {
            finishInvalidDelivery(deliveryId, delivery);
            return;
        }
        Map<String, Object> c;
        try { c = json.readValue(raw, new TypeReference<>() { }); }
        catch (Exception invalid) { c = null; }
        if (!valid(c, false)) {
            finishInvalidDelivery(deliveryId, delivery);
            return;
        }
        CregisNetwork network=CregisNetwork.fromAsset(String.valueOf(c.get("chain_id")),String.valueOf(c.get("token_id")));
        BigDecimal amount = CregisAmount.parseDeposit((String) c.get("amount"));
        long cid = ((Number) c.get("cid")).longValue();
        String address = network.normalizeAddress(String.valueOf(c.get("address")));
        String txid = network.normalizeTxid(String.valueOf(c.get("txid")));
        long blockHeight = Long.parseLong(String.valueOf(c.get("block_height")));
        if (CregisAmount.isDust(amount)) {
            Long successfulCid = "1".equals(String.valueOf(c.get("status"))) ? cid : null;
            if (closeDustTransfer(network, txid, address, amount, blockHeight, successfulCid))
                db.finishDelivery(deliveryId, "DUST_CLOSED");
            else db.waitForDeliveryConfirmations(deliveryId);
            return;
        }
        if ("DUST_PENDING".equals(delivery.get("reason")) && "1".equals(String.valueOf(c.get("status")))) {
            var rows = db.transferObservations(network, config.getProjectId(), txid, address, blockHeight, amount);
            if (!CregisAmount.validReconciliationAmount(network, amount)) {
                String reason = dustReason(network, amount, policies.snapshot(network, config.getProjectId(), txid));
                if (resolveDust(rows, reason)) {
                    db.finishDelivery(deliveryId, "DUST_HOLD");
                } else {
                    db.waitForDeliveryConfirmations(deliveryId);
                }
                return;
            }
        }
        if (amount.scale() > network.decimals() && finishUnrepresentableDelivery(network, deliveryId, cid)) return;
        if (!"1".equals(String.valueOf(c.get("status")))) {
            holdDelivery(network, deliveryId, cid, txid, address, amount, blockHeight, "PROVIDER_FAILED_HOLD");
            return;
        }
        if (db.disputedTransfer(config.getProjectId(), network, cid, txid, address)) {
            db.finishDelivery(deliveryId, "DISPUTED_RECEIPT");
            return;
        }
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (owners.size() != 1) {
            finishUnattributedDelivery(network, deliveryId, txid, address, amount, blockHeight, "ADDRESS_UNATTRIBUTED");
            return;
        }
        Map<String, Object> owner = owners.get(0);
        if (beforeAllocation(owner, blockHeight)) {
            finishUnattributedDelivery(network, deliveryId, txid, address, amount, blockHeight, "BEFORE_ALLOCATION");
            return;
        }
        var trades = relatedTrades(network, txid, address, cid);
        boolean providerConfirmed = trades.size() == 1 && network.chainId().equals(trades.get(0).chainId()) && network.tokenMatches(trades.get(0).tokenId()) && trades.get(0).cid() == cid
                && trades.get(0).status() == 1 && network.addressEquals(trades.get(0).address(),address)
                && trades.get(0).amount().compareTo(amount) == 0;
        if (!providerConfirmed) {
            if (!trades.isEmpty()) {
                holdDelivery(network, deliveryId, cid, txid, address, amount, blockHeight, "PROVIDER_MISMATCH_HOLD");
                return;
            }
            throw new IllegalStateException("CREGIS_TRADE_NOT_CONFIRMED");
        }
        BscDepositProof.Proof proof;
        try { proof = chain.verify(network,txid, address, amount, blockHeight).orElse(null); }
        catch (IllegalStateException failure) {
            if (java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_TRON_PROOF_UNAVAILABLE").contains(String.valueOf(failure.getMessage()))) throw failure;
            holdDelivery(network, deliveryId, cid, txid, address, amount, blockHeight, "CHAIN_MISMATCH_HOLD");
            return;
        }
        if (proof == null || proof.confirmations() < policies.snapshot(network, config.getProjectId(), txid).confirmations()) {
            db.waitForDeliveryConfirmations(deliveryId);
            return;
        }
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        long userId = number(owner, "userId");
        if (needsPrecisionReview(amount)) {
            if (anchorMismatch) {
                db.blockAddressIntegrity(config.getProjectId(), "ALLOCATION_ANCHOR_MISMATCH", network + "/" + address);
                db.finishDelivery(deliveryId, "CHAIN_MISMATCH_HOLD");
                return;
            }
            holdMatchedPrecision(network, deliveryId, userId, cid, txid, address, amount, proof);
            return;
        }
        transactions.execute(ignored -> settleOrHold(network, deliveryId, owner, cid, txid, address, amount, proof, anchorMismatch));
    }

    private static boolean beforeAllocation(Map<String, Object> owner, long height) {
        return owner.get("allocationBlock") instanceof Number block && height <= block.longValue();
    }

    private boolean awaitingErc20Binding(CregisNetwork network, String address) {
        return network == CregisNetwork.ERC20 && config.networkConfigured(network)
                && db.awaitingSharedErc20Binding(config.getProjectId(), address);
    }

    private void finishInvalidDelivery(long id, Map<String, Object> delivery) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            boolean handled = delivery.get("cid") instanceof Number
                    && db.hasProcessedTransfer(config.getProjectId(), networkOf(delivery),
                            (String) delivery.get("txid"), (String) delivery.get("address"),
                            (BigDecimal) delivery.get("grossAmount"),
                            delivery.get("blockNumber") instanceof Number height ? height.longValue() : null);
            db.finishDelivery(id, handled ? "ALREADY_PROCESSED" : "RECEIPT_INVALID");
        });
    }

    private void holdUnattributedObservation(CregisNetwork network, long id, String txid, String address, long height, String reason) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            var owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
            if (owners.size() == 1 && !beforeAllocation(owners.get(0), height)) return;
            if (owners.size() > 1) db.blockAddressIntegrity(config.getProjectId(), "MULTIPLE_OWNERS", network + "/" + address);
            if (db.finishObservation(id, "UNATTRIBUTED_HOLD", reason) == 1)
                alertUnattributed(network, txid, address, id);
        });
    }

    private void holdConflictingObservation(long id, String reason) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            db.finishObservation(id, "CHAIN_MISMATCH_HOLD", reason);
        });
    }

    private void finishUnattributedDelivery(CregisNetwork network, long id, String txid, String address,
                                             BigDecimal amount, long height, String reason) {
        boolean bindingMayRecover = "ADDRESS_UNATTRIBUTED".equals(reason) && awaitingErc20Binding(network, address);
        BscDepositProof.Proof confirmed;
        try { confirmed = chain.verify(network, txid, address, amount, height).orElse(null); }
        catch (IllegalStateException unproven) {
            if (java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE", "CREGIS_TRON_PROOF_UNAVAILABLE")
                    .contains(unproven.getMessage())) throw unproven;
            confirmed = null;
        }
        if (bindingMayRecover && confirmed == null
                && chain.allocationHead(network).number() < height) {
            db.markDeliveryRetry(id, "CREGIS_ERC20_BINDING_PENDING");
            return;
        }
        if (confirmed == null && height > chain.finalizedHeight(network, config.getDepositConfirmations())) {
            db.waitForDeliveryConfirmations(id);
            return;
        }
        BscDepositProof.Proof proof = confirmed;
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            long projectId = config.getProjectId();
            if (db.hasProcessedTransfer(projectId, network, txid, address, amount, height)) {
                db.finishDelivery(id, "ALREADY_PROCESSED");
                return;
            }
            var currentOwners = db.addressOwner(projectId, network.chainId(), address);
            if (currentOwners.size() > 1) db.blockAddressIntegrity(projectId, "MULTIPLE_OWNERS", network + "/" + address);
            if (currentOwners.size() == 1 && !beforeAllocation(currentOwners.get(0), height)) {
                db.markDeliveryRetry(id, "CREGIS_ADDRESS_OWNER_CHANGED");
                return;
            }
            if (proof != null) {
                Map<String, Object> observed = db.observationByLog(network, projectId, txid, proof.logIndex());
                if (observationChanged(network, observed, address, amount, proof.blockNumber()))
                    db.blockAddressIntegrity(projectId, "CREGIS_CHAIN_OBSERVATION_CONFLICT", network + "/" + txid);
                if (observed == null) {
                    db.insertObservation(network, projectId, txid, proof.logIndex(), address, amount.toPlainString(),
                            proof.blockNumber(), "PROVIDER_MISSING");
                    observed = db.observationByLog(network, projectId, txid, proof.logIndex());
                }
                if (network.addressEquals(address, (String) observed.get("address"))
                        && amount.compareTo(new BigDecimal((String) observed.get("rawAmount"))) == 0
                        && proof.blockNumber() == number(observed, "blockNumber")) {
                    if (db.finishObservation(number(observed, "id"), "UNATTRIBUTED_HOLD", reason) == 1) {
                        alertUnattributed(network, txid, address, number(observed, "id"));
                        db.holdPoolAddress(projectId, network.chainId(), address);
                    }
                }
            }
            db.finishDelivery(id, reason);
        });
    }

    private boolean finishUnrepresentableDelivery(CregisNetwork network, long deliveryId, long cid) {
        return Boolean.TRUE.equals(transactions.execute(ignored -> {
            if (db.lockProvisionGate() == null) throw new IllegalStateException("CREGIS_DEPOSIT_RISK_GATE_MISSING");
            // An existing wallet event must still go through the provider and chain conflict checks.
            if (!db.lockEvent(network, config.getProjectId(), cid).isEmpty()) return false;
            return db.finishDelivery(deliveryId, "CHAIN_AMOUNT_PRECISION_MISMATCH") == 1;
        }));
    }

    void discoverProviderRow(CregisGateway.DepositRow row) {
        CregisNetwork network=CregisNetwork.fromAsset(row.chainId(),row.tokenId());
        if (CregisAmount.isDust(row.amount())) return;
        if(directPurchases!=null&&directPurchases.getObject().ownsCregisAddress(network,row.address()))return;
        policies.discover(network,config.getProjectId(),row.txid());
    }

    void holdAmbiguousTransfer(CregisNetwork network, CregisGateway.DepositRow row) {
        if (directPurchases != null && directPurchases.getObject().holdAmbiguousPayment(network, row)) return;
        holdProviderConflict(network, row, "TRADE_AMBIGUOUS", "充值编号冲突。收款服务将同一笔转账记在了多个充值编号下。");
    }

    private boolean holdProviderConflict(CregisNetwork network, CregisGateway.DepositRow row, String reason, String detail) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            long project = config.getProjectId();
            holdTransferCredit(network, row.cid(), row.txid(), row.address(), row.amount(),
                    row.blockHeight(), "PROVIDER_CONFLICT_HOLD");
            for (var observation : db.transferObservations(network, project, row.txid(),
                    row.address(), row.blockHeight(), row.amount())) {
                if (observation.get("eventCid") instanceof Number cid && cid.longValue() != row.cid())
                    holdRelatedCredit(network, cid.longValue(), "PROVIDER_CONFLICT_HOLD");
                db.holdAmbiguousObservation(number(observation, "id"));
            }
            db.insertChainRiskAlert(project, "conflict-cid-" + row.cid(), "P1", "DEPOSIT_CONFLICT",
                    reason + ",cid=" + row.cid() + ",detail=" + detail, row.txid(), row.address(), network.network());
        });
        return true;
    }

    private boolean conflictingCid(CregisGateway.DepositRow row, Map<String, Object> observation) {
        return observation.get("eventCid") instanceof Number cid && cid.longValue() != row.cid();
    }

    // The window checks successful CIDs before materialization. Only a finalized scan
    // supplies the log index and full raw amount, never the callback itself.
    private boolean resolveDust(List<Map<String, Object>> rows, String reason) {
        if (rows.isEmpty() || reason == null) return false;
        for (var row : rows) {
            String status = (String) row.get("status");
            if ("PROVIDER_MISSING".equals(status)) {
                if (db.holdDustObservation(number(row, "id"), reason) != 1) return false;
            } else if (!Set.of("DUST_HOLD", "DUST_CLOSED", "MATCHED", "MATCHED_PRECISION_HOLD", "REFUNDED").contains(status)) {
                return false;
            }
        }
        return true;
    }

    /** Reuses the same provider, allocation and BSC proof path for a missed callback. */
    boolean materializeProviderRow(CregisGateway.DepositRow row) {
        CregisNetwork network=CregisNetwork.fromAsset(row.chainId(),row.tokenId());
        if (CregisAmount.isDust(row.amount()))
            return closeDustTransfer(network, row.txid(), row.address(), row.amount(), row.blockHeight(),
                    row.status() == 1 ? row.cid() : null);
        if(directPurchases!=null){Boolean handled=directPurchases.getObject().materializeCregisProviderRow(row);if(handled!=null)return handled;}
        if (row.status() == 2) return holdProviderConflict(network, row, "PROVIDER_FAILED_HOLD",
                "交易状态异常。收款服务的对账记录显示交易失败。");
        var policy = policies.discover(network,config.getProjectId(), row.txid());
        String dust = dustReason(network, row.amount(), policy);
        if (row.status() == 0 && dust == null) return false;
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), row.address());
        if (dust != null) {
            var observations = db.transferObservations(network, config.getProjectId(), row.txid(),
                    row.address(), row.blockHeight(), row.amount());
            for (var observation : observations) {
                if (conflictingCid(row, observation)) return holdProviderConflict(network, row, "TRADE_AMBIGUOUS",
                        "充值编号不一致。该笔链上转账已关联充值编号 " + number(observation, "eventCid") + "。");
            }
            if (owners.size() == 1 && !beforeAllocation(owners.get(0), row.blockHeight()))
                return resolveDust(observations, dust);
            if (!observations.isEmpty() && observations.stream().allMatch(o ->
                    "DUST_CLOSED".equals(o.get("status")) || "DUST_HOLD".equals(o.get("status")))) return true;
        }
        if (row.status() == 0) return false;
        if (owners.size() > 1) throw stopScan(network, "MULTIPLE_OWNERS", row.address());
        if (owners.isEmpty() || beforeAllocation(owners.get(0), row.blockHeight())) {
            if (owners.isEmpty() && awaitingErc20Binding(network, row.address())) return false;
            db.insertChainRiskAlert(config.getProjectId(), "orphan-cid-" + row.cid(), "P0",
                    "PROVIDER_ORPHAN", "cid=" + row.cid() + ",txid=" + row.txid(),
                    row.txid(), row.address(), network.network());
            db.holdPoolAddress(config.getProjectId(), network.chainId(), row.address());
            return true;
        }
        Map<String, Object> owner = owners.get(0);
        var fresh = relatedTrades(network, row.txid(), row.address(), row.cid());
        if (fresh.size() != 1) return holdProviderConflict(network, row, "PROVIDER_MISMATCH_HOLD",
                "交易记录数量不符。收款服务应返回 1 条对应记录，实际返回 " + fresh.size() + " 条。");
        var trade = fresh.get(0);
        var differences = new ArrayList<String>();
        if (!network.chainId().equals(trade.chainId())) differences.add("充值网络不一致。");
        if (!network.tokenMatches(trade.tokenId())) differences.add("代币合约不一致。对账记录为 "
                + masked(row.tokenId()) + "，复查为 " + masked(trade.tokenId()) + "。");
        if (trade.cid() != row.cid()) differences.add("充值编号不一致。复查为 " + trade.cid() + "。");
        if (trade.status() != 1) differences.add("交易状态不一致。对账记录为成功，复查为"
                + (trade.status() == 2 ? "失败" : trade.status() == 0 ? "处理中" : "未知状态") + "。");
        if (!network.addressEquals(trade.address(), row.address())) differences.add("收款地址不一致。对账记录为 "
                + masked(row.address()) + "，复查为 " + masked(trade.address()) + "。");
        if (trade.amount().compareTo(row.amount()) != 0) differences.add("充值金额不一致。对账记录为 "
                + amount(row.amount()) + "，复查为 " + amount(trade.amount()) + "。");
        if (!differences.isEmpty()) return holdProviderConflict(network, row, "PROVIDER_MISMATCH_HOLD",
                String.join("", differences));
        BscDepositProof.Proof proof;
        try {
            proof = chain.verify(network,row.txid(), row.address(), row.amount(), row.blockHeight()).orElse(null);
        } catch (IllegalStateException failure) {
            if (!Set.of("CREGIS_BSC_PROOF_INVALID","CREGIS_TRON_PROOF_INVALID").contains(String.valueOf(failure.getMessage())))
                throw failure;
            return holdProviderConflict(network, row, "CHAIN_MISMATCH_HOLD", failure instanceof DepositProofMismatch mismatch
                    ? mismatch.detail() : "链上凭证未通过核验，未取得可比较的明细。");
        }
        if (proof == null) return false;
        Map<String, Object> observed = db.observationByLog(network,config.getProjectId(),
                row.txid(), proof.logIndex());
        if (observed == null) return false;
        if (!network.addressEquals(row.address(),(String) observed.get("address")))
            throw stopScan(network, "CREGIS_CHAIN_SCAN_ADDRESS_MISMATCH", row.txid());
        if (row.amount().compareTo(new BigDecimal((String) observed.get("rawAmount"))) != 0
                || row.blockHeight() != number(observed, "blockNumber"))
            throw stopScan(network, "CREGIS_CHAIN_OBSERVATION_CONFLICT", row.txid());
        if (conflictingCid(row, observed)) return holdProviderConflict(network, row, "TRADE_AMBIGUOUS",
                "充值编号不一致。该笔链上转账已关联充值编号 " + number(observed, "eventCid") + "。");
        if (db.disputedTransfer(config.getProjectId(), network, row.cid(), row.txid(), row.address())
                || Set.of("CHAIN_MISMATCH_HOLD","UNATTRIBUTED_HOLD","REFUNDED").contains(observed.get("status"))) return true;
        String observationStatus = (String) observed.get("status");
        if (needsPrecisionReview(row.amount())
                && !"MATCHED".equals(observationStatus) && !"CREDITED".equals(observationStatus))
            return holdMatchedPrecision(network, 0, ((Number) owner.get("userId")).longValue(), row.cid(), row.txid(), row.address(), row.amount(), proof);
        if (!"PROVIDER_MISSING".equals(observationStatus) && !"MATCHED_PRECISION_HOLD".equals(observationStatus)
                && !"DUST_HOLD".equals(observationStatus)
                && !"MATCHED".equals(observationStatus) && !"CREDITED".equals(observationStatus)) return false;
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        return Boolean.TRUE.equals(transactions.execute(ignored -> {
            if (!settleOrHold(network, 0, owner, row.cid(), row.txid(), row.address(), row.amount(), proof, anchorMismatch))
                return db.disputedTransfer(config.getProjectId(), network, row.cid(), row.txid(), row.address());
            db.matchObservation(number(observed, "id"));
            return true;
        }));
    }

    // A verified high-precision callback and a reconciled observation share the same review queue.
    private boolean holdMatchedPrecision(CregisNetwork network, long deliveryId, long userId, long cid,
                                         String txid, String address, BigDecimal amount, BscDepositProof.Proof proof) {
        long projectId = config.getProjectId();
        if (proof.confirmations() < policies.snapshot(network, projectId, txid).confirmations()) return false;
        return Boolean.TRUE.equals(transactions.execute(ignored -> {
            if (db.lockProvisionGate() == null) throw new IllegalStateException("CREGIS_DEPOSIT_RISK_GATE_MISSING");
            if (db.disputedTransfer(projectId, network, cid, txid, address)) {
                if (deliveryId > 0) db.finishDelivery(deliveryId, "DISPUTED_RECEIPT");
                return false;
            }
            var existing = db.lockEvent(network, projectId, cid);
            if (!existing.isEmpty())
                return settleExisting(network, deliveryId, userId, cid, txid, address, amount, proof, existing.get(0));
            if (hasBlockingPendingDelivery(network, deliveryId, cid, txid, address, amount, proof.blockNumber())) {
                if (deliveryId > 0) db.markDeliveryRetry(deliveryId, "CREGIS_CONFLICTING_RECEIPT_PENDING");
                return false;
            }

            var observation = db.observationByLog(network, projectId, txid, proof.logIndex());
            String status = "MATCHED_PRECISION_HOLD";
            if (observation == null) {
                if (db.insertObservation(network, projectId, txid, proof.logIndex(), address, amount.toPlainString(),
                        proof.blockNumber(), status) != 1) throw new IllegalStateException("CREGIS_CHAIN_OBSERVATION_INSERT_FAILED");
            } else {
                long observationId = ((Number) observation.get("id")).longValue();
                if (observationChanged(network, observation, address, amount, proof.blockNumber())) {
                    db.holdChainMismatch(observationId);
                    db.blockAddressIntegrity(projectId, "CREGIS_CHAIN_OBSERVATION_CONFLICT", network + "/" + txid);
                    if (deliveryId > 0) db.finishDelivery(deliveryId, "CHAIN_MISMATCH_HOLD");
                    return false;
                }
                // A retry can already be queued when the scanner or the first callback finishes.
                if (deliveryId > 0 && ("DUST_HOLD".equals(observation.get("status"))
                        || "DUST_CLOSED".equals(observation.get("status")))) {
                    String replay = db.dustReplayStatus(projectId, network.chainId(), cid, txid, address,
                            proof.blockNumber(), amount);
                    if (replay == null) {
                        db.finishDelivery(deliveryId, "PROVIDER_MISMATCH_HOLD");
                        return false;
                    }
                    db.finishDelivery(deliveryId, replay);
                    return true;
                }
                if ("REFUNDED".equals(observation.get("status"))) status = "REFUNDED";
                else if (!status.equals(observation.get("status")) && db.holdMatchedPrecision(observationId) != 1) return false;
            }
            if (deliveryId > 0) db.finishDelivery(deliveryId, status);
            return true;
        }));
    }

    // The in-memory cursor is only the current run's working copy. Reload after any rollback or restart.
    long loadCreditAuditCursor(CregisNetwork network) {
        long afterId = db.creditAuditAfterId(network);
        creditAuditAfterId.put(network, afterId);
        return afterId;
    }

    void saveCreditAuditCursor(CregisNetwork network, long previousId) {
        long afterId = creditAuditAfterId.get(network);
        if (afterId != previousId && db.saveCreditAuditAfterId(network, afterId) != 1)
            throw new IllegalStateException("CREGIS_CREDIT_AUDIT_CURSOR_UPDATE_FAILED");
    }

    /** A second, independent query detects locally credited rows missing at Cregis; each run re-checks a rotating batch so provider calls stay bounded as deposits grow. */
    void auditCreditedProviderRows(CregisNetwork auditedNetwork) {
        long afterId = creditAuditAfterId.getOrDefault(auditedNetwork, 0L);
        int remaining = config.getCreditAuditBatch();
        while (remaining > 0) {
            List<Map<String, Object>> page = db.creditedEventsForAudit(config.getProjectId(), afterId);
            if (page.isEmpty()) { creditAuditAfterId.put(auditedNetwork, 0L); return; }
            for (Map<String, Object> event : page) {
                if (remaining == 0) break;
                CregisNetwork network=networkOf(event);
            long eventId = ((Number) event.get("id")).longValue();
            if(network!=auditedNetwork || !"CREDITED".equals(event.get("status"))) { afterId = eventId; continue; }
            long cid = ((Number) event.get("cid")).longValue();
            String txid = (String) event.get("txid");
            var trades = relatedTrades(network, txid, (String)event.get("address"), cid);
            boolean exact = trades.size() == 1 && network.chainId().equals(trades.get(0).chainId()) && network.tokenMatches(trades.get(0).tokenId()) && trades.get(0).cid() == cid
                    && trades.get(0).status() == 1
                    && network.addressEquals(trades.get(0).address(),(String) event.get("address"))
                    && trades.get(0).amount().compareTo((BigDecimal) event.get("grossAmount")) == 0;
            if (exact) { afterId = eventId; remaining--; continue; }
            String key = "credited-provider-missing-" + cid;
            creditedIncident(network, event, "PROVIDER_CONFLICT_HOLD");
            db.insertChainRiskAlert(config.getProjectId(), key, "P0", "PLATFORM_ORPHAN",
                    "cid=" + cid + ",txid=" + txid, txid, (String) event.get("address"), network.network());
            afterId = eventId;
            remaining--;
            }
        }
        creditAuditAfterId.put(auditedNetwork, afterId);
    }

    enum ReviewAction {
        CREDIT_REVIEW_HOLD("REVIEW_HOLD"), CREDIT_DUST_HOLD("DUST_HOLD"),
        CREDIT_OBSERVED_DEPOSIT("REVIEW_HOLD");

        final String holdStatus;

        ReviewAction(String holdStatus) {
            this.holdStatus = holdStatus;
        }

        boolean accepts(Map<String, Object> event) {
            return holdStatus.equals(event.get("status")) || this == CREDIT_DUST_HOLD
                    && "REVIEW_HOLD".equals(event.get("status")) && isAccountOrAllocationHold(event.get("holdReason"));
        }

        boolean reservesAtProposal(Map<String, Object> event) {
            return this == CREDIT_DUST_HOLD || isAccountOrAllocationHold(event.get("holdReason"));
        }
    }

    static boolean isAccountOrAllocationHold(Object reason) {
        return "USER_NOT_ACTIVE".equals(reason) || "WALLET_MISSING".equals(reason)
                || "ALLOCATION_ANCHOR_MISMATCH".equals(reason);
    }

    record ReviewProof(long eventId, long cid, long userId, String txid, String address,
                       BigDecimal amount, long blockNumber, String blockHash, int logIndex,
                       int confirmations, long allocationBlock, String allocationHash,
                       Instant checkedAt, long policyVersion, BigDecimal feeAmount, int requiredConfirmations,
                       CregisNetwork network, String fromAddress) {
        ReviewProof(long eventId,long cid,long userId,String txid,String address,BigDecimal amount,long blockNumber,String blockHash,int logIndex,int confirmations,long allocationBlock,String allocationHash,Instant checkedAt) {
            this(eventId,cid,userId,txid,address,amount,blockNumber,blockHash,logIndex,confirmations,allocationBlock,allocationHash,checkedAt,0,BigDecimal.ONE,15,CregisNetwork.BEP20,null);
        }
        ReviewProof(long eventId,long cid,long userId,String txid,String address,BigDecimal amount,long blockNumber,String blockHash,int logIndex,int confirmations,long allocationBlock,String allocationHash,Instant checkedAt,long policyVersion,BigDecimal feeAmount,int requiredConfirmations) {
            this(eventId,cid,userId,txid,address,amount,blockNumber,blockHash,logIndex,confirmations,allocationBlock,allocationHash,checkedAt,policyVersion,feeAmount,requiredConfirmations,CregisNetwork.BEP20,null);
        }
        String evidenceHash() {
            return evidenceHash(ReviewAction.CREDIT_REVIEW_HOLD);
        }
        String evidenceHash(ReviewAction action) {
            return evidenceHash(action, eventId);
        }
        String evidenceHash(ReviewAction action, long recordId) {
            String domain = action == ReviewAction.CREDIT_DUST_HOLD ? "CREGIS_DUST_REVIEW_V1" : "CREGIS_REVIEW_V2";
            return sha256(String.join("|", domain, network.network(),Long.toString(recordId),
                    Long.toString(cid), Long.toString(userId), txid.toLowerCase(Locale.ROOT),
                    network.normalizeAddress(address), amount.stripTrailingZeros().toPlainString(),
                    Long.toString(blockNumber), blockHash.toLowerCase(Locale.ROOT),
                    Integer.toString(logIndex), Long.toString(allocationBlock),
                    allocationHash.toLowerCase(Locale.ROOT), Long.toString(policyVersion), feeAmount.stripTrailingZeros().toPlainString(), Integer.toString(requiredConfirmations)));
        }

        Map<String, Object> summary(ReviewAction action) {
            return Map.ofEntries(Map.entry("network",network.network()),Map.entry("eventId", eventId), Map.entry("cid", Long.toString(cid)),
                    Map.entry("userId", userId), Map.entry("txid", txid),
                    Map.entry("address", address), Map.entry("grossAmount", amount),
                    Map.entry("feeAmount", feeAmount), Map.entry("policyVersion",policyVersion),
                    Map.entry("proposedNetAmount", amount.subtract(feeAmount)),
                    Map.entry("blockNumber", blockNumber), Map.entry("blockHash", blockHash),
                    Map.entry("logIndex", logIndex), Map.entry("confirmations", confirmations),
                    Map.entry("allocationBlock", allocationBlock),
                    Map.entry("allocationHash", allocationHash),
                    Map.entry("providerMatched", true), Map.entry("chainMatched", true),
                    Map.entry("action", action.name()), Map.entry("evidenceHash", evidenceHash(action)),
                    Map.entry("checkedAt", checkedAt));
        }
    }

    void requireReviewProofFresh(ReviewProof proof) {
        if (proof == null || !Instant.now().isBefore(proof.checkedAt().plusSeconds(5)))
            throw new BizException(409, "CREGIS_REVIEW_PROOF_EXPIRED");
    }

    /** Network checks run before taking the global risk gate and wallet locks. */
    ReviewProof preflightReviewedHold(long eventId) {
        return preflightReviewedHold(eventId, ReviewAction.CREDIT_REVIEW_HOLD, false);
    }

    ReviewProof preflightReviewedHold(long eventId, ReviewAction action, boolean readOnly) {
        Map<String, Object> event = db.reviewEventSnapshot(eventId);
        if (event == null || !action.accepts(event))
            throw new IllegalStateException("CREGIS_REVIEW_EVENT_CHANGED");
        return preflightReviewDeposit(eventId, event, action, readOnly);
    }

    ReviewProof preflightObservedDeposit(long observationId) {
        var observation = db.observationForReview(CregisNetwork.BEP20, config.getProjectId(), observationId);
        if (observation == null) throw new BizException(409, "CREGIS_REVIEW_EVENT_CHANGED");
        return preflightReviewDeposit(0, observation, ReviewAction.CREDIT_REVIEW_HOLD, true);
    }

    private ReviewProof preflightReviewDeposit(long eventId, Map<String, Object> event, ReviewAction action, boolean readOnly) {
        boolean observed = eventId == 0;
        CregisNetwork network = networkOf(event);
        String txid = (String) event.get("txid"), address = (String) event.get("address");
        BigDecimal amount = (observed ? new BigDecimal((String) event.get("rawAmount"))
                : (BigDecimal) event.get("grossAmount")).stripTrailingZeros();
        if (CregisAmount.isDust(amount)) throw new BizException(409,"CREGIS_LOW_AMOUNT_REVIEW_INELIGIBLE");
        if (observed && !CregisAmount.validReconciliationAmount(network, amount))
            throw new BizException(409, "CREGIS_REVIEW_PRECISION_UNAVAILABLE");
        if (observed && directPurchases != null && directPurchases.getObject().ownsCregisAddress(network, address))
            throw new BizException(409, "CREGIS_REVIEW_OWNER_MISMATCH");
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (owners.size() != 1 || (!observed && ((Number) owners.get(0).get("userId")).longValue()
                != ((Number) event.get("userId")).longValue()))
            throw new BizException(409, "CREGIS_REVIEW_OWNER_MISMATCH");
        Map<String, Object> owner = owners.get(0);
        long userId = ((Number) owner.get("userId")).longValue();
        if (!readOnly && !db.userIsActive(userId)) throw new BizException(409, "CREGIS_DEPOSIT_USER_FROZEN");
        if ("WALLET_MISSING".equals(event.get("holdReason")) && !db.walletExists(userId))
            throw new BizException(409, "CREGIS_WALLET_MISSING");
        requireAllocationAnchor(network, owner, !readOnly);
        long allocationBlock = ((Number) owner.get("allocationBlock")).longValue();
        long blockNumber = ((Number) event.get("blockNumber")).longValue();
        if (observed && blockNumber <= allocationBlock)
            throw new BizException(409, "CREGIS_REVIEW_OWNER_MISMATCH");
        var trades = relatedTrades(network, txid, address, observed ? 0 : number(event,"cid"));
        if (trades.size() != 1 || !network.chainId().equals(trades.get(0).chainId()) || !network.tokenMatches(trades.get(0).tokenId())
                || trades.get(0).cid() <= 0 || (!observed && trades.get(0).cid() != ((Number) event.get("cid")).longValue()) || trades.get(0).status() != 1
                || !network.addressEquals(trades.get(0).address(),address)
                || trades.get(0).amount().compareTo(amount) != 0)
            throw new IllegalStateException("CREGIS_REVIEW_PROVIDER_MISMATCH");
        long cid = trades.get(0).cid();
        BscDepositProof.Proof chainProof = (action == ReviewAction.CREDIT_DUST_HOLD
                ? chain.verifyLowAmountDeposit(network, txid, address, amount, blockNumber)
                : chain.verify(network, txid, address, amount, blockNumber)).orElse(null);
        if (chainProof == null || chainProof.logIndex() != ((Number) event.get("logIndex")).intValue()
                || (!observed && !chainProof.blockHash().equalsIgnoreCase((String) event.get("blockHash"))))
            throw new IllegalStateException("CREGIS_REVIEW_CHAIN_MISMATCH");
        var policy = policies.snapshot(network,config.getProjectId(),txid);
        if (chainProof.confirmations() < policy.confirmations()) throw new IllegalStateException("CREGIS_REVIEW_CHAIN_NOT_FINAL");
        if (action == ReviewAction.CREDIT_DUST_HOLD
                && (amount.compareTo(BigDecimal.valueOf(5)) >= 0 || amount.compareTo(policy.feeUsdt()) <= 0))
            throw new BizException(409, "CREGIS_LOW_AMOUNT_REVIEW_INELIGIBLE");
        if (observed && (amount.compareTo(policy.minDepositUsdt()) < 0 || amount.compareTo(policy.feeUsdt()) <= 0))
            throw new BizException(409, "CREGIS_TOPUP_PRINCIPAL_REQUIRES_EXCEPTION");
        return new ReviewProof(eventId, cid, userId, txid, address, amount, blockNumber,
                chainProof.blockHash(), chainProof.logIndex(), chainProof.confirmations(),
                allocationBlock, (String) owner.get("allocationHash"),
                Instant.now(),policy.version(),policy.feeUsdt(),policy.confirmations(),network,chainProof.fromAddress());
    }

    long stageObservedDepositForReview(long observationId, ReviewProof proof) {
        CregisNetwork network = proof.network();
        long projectId = config.getProjectId();
        long cid = proof.cid();
        requireReviewProofFresh(proof);
        if (!db.lockEvent(network, projectId, cid).isEmpty()
                || db.disputedDeliveryCount(config.getProjectId(), cid) != 0
                || hasBlockingPendingDelivery(network, 0, cid, proof.txid(), proof.address(), proof.amount(), proof.blockNumber())
                || db.matchReviewedObservation(network, projectId, observationId, proof.txid(), proof.logIndex()) != 1)
            throw new BizException(409, "CREGIS_REVIEW_EVENT_CHANGED");
        if (db.insertEvent(network, proof.userId(), projectId, cid, proof.txid(), proof.logIndex(), proof.address(),
                proof.amount(), BigDecimal.ZERO, BigDecimal.ZERO, proof.blockNumber(), proof.blockHash(),
                proof.confirmations(), ReviewAction.CREDIT_REVIEW_HOLD.holdStatus, null) != 1)
            throw new IllegalStateException("CREGIS_REVIEW_EVENT_INSERT_FAILED");
        Long eventId = db.eventId(network, projectId, cid);
        var event = eventId == null ? null : db.reviewEventSnapshot(eventId);
        if (event == null || proof.amount().compareTo((BigDecimal) event.get("grossAmount")) != 0)
            throw new BizException(409, "CREGIS_REVIEW_PRECISION_UNAVAILABLE");
        if (proof.fromAddress() != null && db.recordTransferSender(network,projectId,cid,proof.fromAddress()) != 1)
            throw new IllegalStateException("CREGIS_TRANSFER_SENDER_SNAPSHOT_FAILED");
        return eventId;
    }

    /** Called only inside a checked review-case transaction with a fresh external proof. */
    void creditReviewedHold(long cid, ReviewProof proof) {
        creditReviewedHold(cid, proof, ReviewAction.CREDIT_REVIEW_HOLD);
    }

    void reserveHeldReview(Map<String, Object> event) {
        var source = reviewSource(event);
        exceptionSources.reserve(source, "REVIEW", reviewSourceRef(source.cid()));
    }

    void releaseHeldReview(Map<String, Object> event) {
        var source = reviewSource(event);
        exceptionSources.release(source, "REVIEW", reviewSourceRef(source.cid()));
    }

    private CregisExceptionSourceService.Source reviewSource(Map<String, Object> event) {
        return new CregisExceptionSourceService.Source(config.getProjectId(), ((Number) event.get("cid")).longValue(),
                (String) event.get("txid"), ((Number) event.get("logIndex")).intValue(),
                (String) event.get("address"), (BigDecimal) event.get("grossAmount"), networkOf(event));
    }

    private static String reviewSourceRef(long cid) {
        return "CR-" + cid + ":REVIEW";
    }

    void creditReviewedHold(long cid, ReviewProof proof, ReviewAction action) {
        boolean lowAmount = action == ReviewAction.CREDIT_DUST_HOLD;
        if (config.getMode() != CregisProperties.Mode.PROVIDER || !config.isDepositCreditEnabled())
            throw new BizException(409, "CREGIS_CREDIT_DISABLED");
        requireReviewProofFresh(proof);
        CregisNetwork network=proof.network();
        if(!depositEnabledLocked(network)) throw new BizException(409, "CREGIS_CREDIT_DISABLED");
        List<Map<String, Object>> matches = db.lockEvent(network,config.getProjectId(), cid);
        if (matches.size() != 1 || !action.accepts(matches.get(0)))
            throw new IllegalStateException("CREGIS_REVIEW_EVENT_CHANGED");
        Map<String, Object> event = matches.get(0);
        if (proof.cid() != cid || ((Number) event.get("id")).longValue() != proof.eventId()
                || ((Number) event.get("userId")).longValue() != proof.userId()
                || !proof.txid().equalsIgnoreCase((String) event.get("txid"))
                || !network.addressEquals(proof.address(),(String) event.get("address"))
                || proof.amount().compareTo((BigDecimal) event.get("grossAmount")) != 0
                || proof.blockNumber() != ((Number) event.get("blockNumber")).longValue()
                || !proof.blockHash().equalsIgnoreCase((String) event.get("blockHash"))
                || proof.logIndex() != ((Number) event.get("logIndex")).intValue())
            throw new IllegalStateException("CREGIS_REVIEW_EVENT_CHANGED");
        Map<String, Object> gate = db.lockProvisionGate();
        if (gate == null || !"IDLE".equals(gate.get("state")) || !on(gate, "creditEnabled")
                || db.disputedTransfer(config.getProjectId(), network, cid, proof.txid(), proof.address())
                || isolatedObservation(network, proof.txid(), proof.logIndex())
                || hasBlockingPendingDelivery(network, 0, cid, proof.txid(), proof.address(), proof.amount(), proof.blockNumber())
                || db.hasPlatformDepositRisk(config.getProjectId()))
            throw new BizException(409, "CREGIS_DEPOSIT_RISK_GATE_BLOCKED");
        var exceptionSource = new CregisExceptionSourceService.Source(config.getProjectId(), cid,
                (String) event.get("txid"), ((Number) event.get("logIndex")).intValue(),
                (String) event.get("address"), (BigDecimal) event.get("grossAmount"), network);
        if (action.reservesAtProposal(event)) exceptionSources.ensureReserved(exceptionSource, "REVIEW", reviewSourceRef(cid));
        else exceptionSources.reserve(exceptionSource, "REVIEW", reviewSourceRef(cid));
        long userId = ((Number) event.get("userId")).longValue();
        if (!Long.valueOf(userId).equals(db.lockActiveUser(userId)))
            throw new BizException(409, "CREGIS_DEPOSIT_USER_FROZEN");
        String txid = (String) event.get("txid"), address = (String) event.get("address");
        BigDecimal amount = (BigDecimal) event.get("grossAmount");
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (owners.size() != 1 || ((Number) owners.get(0).get("userId")).longValue() != userId)
            throw new BizException(409, "CREGIS_REVIEW_OWNER_MISMATCH");
        if (!(owners.get(0).get("allocationBlock") instanceof Number allocationBlock)
                || allocationBlock.longValue() != proof.allocationBlock()
                || !proof.allocationHash().equalsIgnoreCase((String) owners.get(0).get("allocationHash")))
            throw new IllegalStateException("CREGIS_ALLOCATION_ANCHOR_MISMATCH");
        requireReviewProofFresh(proof);
        var policy = policies.snapshot(network,config.getProjectId(),txid);
        if (policy.version()!=proof.policyVersion() || policy.feeUsdt().compareTo(proof.feeAmount()) != 0
                || proof.confirmations() < policy.confirmations()) throw new BizException(409, "CREGIS_REVIEW_POLICY_CHANGED");
        if (CregisAmount.isDust(amount)) throw new BizException(409,"CREGIS_LOW_AMOUNT_REVIEW_INELIGIBLE");
        if (lowAmount && amount.compareTo(BigDecimal.valueOf(5)) >= 0)
            throw new BizException(409, "CREGIS_LOW_AMOUNT_REVIEW_INELIGIBLE");
        if (!lowAmount && amount.compareTo(policy.minDepositUsdt()) < 0)
            throw new BizException(409,"CREGIS_TOPUP_PRINCIPAL_REQUIRES_EXCEPTION");
        BigDecimal net = amount.subtract(policy.feeUsdt());
        if (net.signum()<=0) throw new BizException(409, "CREGIS_REVIEW_NET_INVALID");
        long eventId = ((Number) event.get("id")).longValue();
        var prepared = paymentAttribution.prepare(userId, Source.DEPOSIT_ORDER, "CR-" + cid,
                String.valueOf(config.getProjectId()));
        int released = lowAmount
                ? db.releaseHeldEvent(eventId, (String) event.get("status"), policy.feeUsdt(), net, proof.confirmations())
                : db.releaseReviewedEvent(eventId, policy.feeUsdt(), net, proof.confirmations());
        if (released != 1)
            throw new IllegalStateException("CREGIS_REVIEW_EVENT_CONFLICT");
        Map<String, Object> wallet = db.lockWallet(userId);
        if (wallet == null) throw new BizException(409, "CREGIS_WALLET_MISSING");
        requireReviewProofFresh(proof);
        BigDecimal after = ((BigDecimal) wallet.get("usdtAvailable")).add(net);
        paymentAttribution.beforeCash(prepared);
        if (db.creditWallet(net, userId, ((Number) wallet.get("version")).longValue()) != 1)
            throw new IllegalStateException("CREGIS_WALLET_CONFLICT");
        String bizNo = "CR-" + cid;
        if (paymentAttribution.insertLedger(prepared, net, after, "Reviewed Cregis USDT-"+network.network()+" deposit " + txid) != 1)
            throw new IllegalStateException("CREGIS_LEDGER_INSERT_FAILED");
        treasury.recordTopupReserve(bizNo, net, "CREGIS:" + cid);
        Long ledgerId = db.ledgerId(bizNo);
        if (ledgerId == null || db.linkLedger(ledgerId, eventId) != 1
                || db.insertDepositOrder(network,userId, bizNo, txid, proof.logIndex(), net,
                        proof.confirmations(), ledgerId) != 1)
            throw new IllegalStateException("CREGIS_REVIEW_LEDGER_LINK_FAILED");
        paymentAttribution.record(prepared);
        exceptionSources.complete(exceptionSource, "REVIEW", reviewSourceRef(cid), "CREDITED");
    }

    private List<CregisGateway.DepositTrade> relatedTrades(CregisNetwork network, String txid, String address, long cid) {
        return router.provider().depositsByTxid(network, txid).stream()
                .filter(t -> !CregisAmount.isDust(t.amount()))
                .filter(t -> t.cid() == cid || network.addressEquals(address,t.address())).toList();
    }

    private boolean observationChanged(CregisNetwork network, Map<String,Object> observed,
                                       String address, BigDecimal amount, long block) {
        return observed != null && (!network.addressEquals(address, (String)observed.get("address"))
                || amount.compareTo(new BigDecimal((String)observed.get("rawAmount"))) != 0
                || block != number(observed, "blockNumber"));
    }

    private boolean isolatedObservation(CregisNetwork network, String txid, int logIndex) {
        var row = db.observationByLog(network, config.getProjectId(), txid, logIndex);
        return row != null && Set.of("CHAIN_MISMATCH_HOLD","UNATTRIBUTED_HOLD","REFUNDED").contains(row.get("status"));
    }

    private boolean settleOrHold(CregisNetwork network,long deliveryId, Map<String, Object> owner, long cid, String txid, String address,
                                 BigDecimal amount, BscDepositProof.Proof proof, boolean anchorMismatch) {
        // Lock first: an earlier consistent read would pin a stale REPEATABLE READ
        // snapshot and miss a callback committed while waiting for this gate.
        Map<String, Object> gate = lockDepositGate();
        long userId = number(owner, "userId");
        var currentOwners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (currentOwners.size() != 1 || !currentOwners.get(0).equals(owner))
            throw new IllegalStateException("CREGIS_ADDRESS_OWNER_CHANGED");
        var observed = db.observationByLog(network, config.getProjectId(), txid, proof.logIndex());
        if (observationChanged(network, observed, address, amount, proof.blockNumber())) {
            db.blockAddressIntegrity(config.getProjectId(), "CREGIS_CHAIN_OBSERVATION_CONFLICT", network + "/" + txid);
            if (deliveryId > 0) db.finishDelivery(deliveryId, "CHAIN_MISMATCH_HOLD");
            return false;
        }
        if (db.disputedTransfer(config.getProjectId(), network, cid, txid, address)
                || isolatedObservation(network, txid, proof.logIndex())) {
            if (deliveryId > 0) db.finishDelivery(deliveryId, "DISPUTED_RECEIPT");
            return false;
        }
        List<Map<String, Object>> existing = db.lockEvent(network,config.getProjectId(), cid);
        var prior = existing.isEmpty() ? null : existing.get(0);
        boolean formerMinimum = prior != null && "DUST_HOLD".equals(prior.get("status"))
                && ("BELOW_MINIMUM".equals(prior.get("holdReason")) || prior.get("holdReason")==null && amount.compareTo(BigDecimal.valueOf(5))<0)
                && number(prior,"userId")==userId
                && txid.equalsIgnoreCase((String)prior.get("txid")) && network.addressEquals(address,(String)prior.get("address"))
                && amount.compareTo((BigDecimal)prior.get("grossAmount"))==0 && proof.logIndex()==number(prior,"logIndex")
                && proof.blockNumber()==number(prior,"blockNumber") && proof.blockHash().equalsIgnoreCase((String)prior.get("blockHash"));
        if (prior != null && !formerMinimum)
            return settleExisting(network, deliveryId, userId, cid, txid, address, amount, proof, prior);
        if (CregisAmount.isDust(amount) || !CregisAmount.validReconciliationAmount(network,amount.stripTrailingZeros())) return false;
        var policy = policies.snapshot(network,config.getProjectId(), txid);
        if (proof.confirmations() < policy.confirmations()) {
            if (deliveryId > 0) db.waitForDeliveryConfirmations(deliveryId);
            return false;
        }
        String holdReason;
        if (anchorMismatch) {
            db.blockAddressIntegrity(config.getProjectId(), "ALLOCATION_ANCHOR_MISMATCH", network + "/" + address);
            holdReason = "ALLOCATION_ANCHOR_MISMATCH";
        } else if (!Long.valueOf(userId).equals(db.lockActiveUser(userId))) {
            holdReason = "USER_NOT_ACTIVE";
        } else if (!db.walletExists(userId)) {
            holdReason = "WALLET_MISSING";
        } else if (amount.compareTo(policy.feeUsdt()) <= 0) {
            holdReason = "FEE_EXCEEDS_DEPOSIT";
        } else if (!depositEnabledLocked(network)) {
            holdReason = "NETWORK_DEPOSIT_OFF";
        } else if (!"IDLE".equals(gate.get("state"))) {
            holdReason = "RISK_GATE_BLOCKED";
        } else if (!config.isDepositCreditEnabled() || !on(gate, "creditEnabled")) {
            holdReason = "AUTO_CREDIT_OFF";
        } else if (hasBlockingPendingDelivery(network, deliveryId, cid, txid, address, amount, proof.blockNumber())) {
            holdReason = "CONFLICTING_RECEIPT";
        } else if (amount.compareTo(BigDecimal.valueOf(5)) >= 0 && policies.integerPrincipalRequired(network, config.getProjectId(), txid)
                && amount.stripTrailingZeros().scale() > 0) {
            holdReason = "INTEGER_PRINCIPAL_REQUIRED";
        } else {
            holdReason = null;
        }
        if (formerMinimum && (holdReason != null || db.pendingReviewCaseCount(config.getProjectId(),number(prior,"id"))!=0))
            return false;
        String status = holdReason == null ? "CREDITED" : "REVIEW_HOLD";
        boolean credit = "CREDITED".equals(status);
        var exceptionSource = new CregisExceptionSourceService.Source(config.getProjectId(), cid, txid,
                proof.logIndex(), address, amount,network);
        if (credit) exceptionSources.reserve(exceptionSource, "AUTO", "CR-" + cid);
        var prepared = credit
                ? paymentAttribution.prepare(userId, Source.DEPOSIT_ORDER, "CR-" + cid,
                        String.valueOf(config.getProjectId())) : null;
        BigDecimal fee = credit ? policy.feeUsdt() : BigDecimal.ZERO;
        BigDecimal net = credit ? amount.subtract(fee) : BigDecimal.ZERO;
        if (formerMinimum) {
            if (db.releaseHeldEvent(number(prior,"id"), "DUST_HOLD", fee, net, proof.confirmations()) != 1)
                throw new IllegalStateException("CREGIS_EVENT_RELEASE_FAILED");
        } else if (db.insertEvent(network,userId, config.getProjectId(), cid, txid, proof.logIndex(), address, amount, fee, net,
                proof.blockNumber(), proof.blockHash(), proof.confirmations(), status, holdReason) != 1)
            throw new IllegalStateException("CREGIS_EVENT_INSERT_FAILED");
        recordTransferSender(network,cid,proof);
        if (credit) {
            Map<String, Object> wallet = db.lockWallet(userId);
            if (wallet == null) throw new IllegalStateException("CREGIS_WALLET_MISSING");
            BigDecimal after = ((BigDecimal) wallet.get("usdtAvailable")).add(net);
            paymentAttribution.beforeCash(prepared);
            if (db.creditWallet(net, userId, ((Number) wallet.get("version")).longValue()) != 1)
                throw new IllegalStateException("CREGIS_WALLET_CONFLICT");
            String bizNo = "CR-" + cid;
            if (paymentAttribution.insertLedger(prepared, net, after, "Cregis USDT-"+network.network()+" deposit " + txid) != 1)
                throw new IllegalStateException("CREGIS_LEDGER_INSERT_FAILED");
            treasury.recordTopupReserve(bizNo, net, "CREGIS:" + cid);
            Long ledgerId = db.ledgerId(bizNo), eventId = db.eventId(network,config.getProjectId(), cid);
            if (ledgerId == null || eventId == null || db.linkLedger(ledgerId, eventId) != 1)
                throw new IllegalStateException("CREGIS_LEDGER_LINK_FAILED");
            if (db.insertDepositOrder(network,userId, bizNo, txid, proof.logIndex(), net, proof.confirmations(), ledgerId) != 1)
                throw new IllegalStateException("CREGIS_DEPOSIT_ORDER_FAILED");
            paymentAttribution.record(prepared);
            exceptionSources.complete(exceptionSource, "AUTO", "CR-" + cid, "CREDITED");
        }
        if (deliveryId > 0) db.finishDelivery(deliveryId, status);
        return true;
    }

    private Map<String, Object> lockDepositGate() {
        Map<String, Object> gate = db.lockProvisionGate();
        if (gate == null) throw new IllegalStateException("CREGIS_DEPOSIT_RISK_GATE_MISSING");
        return gate;
    }

    private boolean settleExisting(CregisNetwork network, long deliveryId, long userId, long cid, String txid,
                                   String address, BigDecimal amount, BscDepositProof.Proof proof, Map<String, Object> row) {
        var differences = new ArrayList<String>();
        if (number(row, "userId") != userId) differences.add("收款地址所属用户与原充值用户不一致。");
        if (!txid.equalsIgnoreCase((String) row.get("txid"))) differences.add("交易哈希不一致。原记录为 "
                + masked((String) row.get("txid")) + "，本次为 " + masked(txid) + "。");
        if (!network.addressEquals(address, (String) row.get("address"))) differences.add("收款地址不一致。原记录为 "
                + masked((String) row.get("address")) + "，本次为 " + masked(address) + "。");
        if (number(row, "logIndex") != proof.logIndex()) differences.add("转账日志序号不一致。原记录为 "
                + number(row, "logIndex") + "，本次为 " + proof.logIndex() + "。");
        BigDecimal original = (BigDecimal) row.get("grossAmount");
        if (original.compareTo(amount) != 0) differences.add("充值金额不一致。原记录为 "
                + amount(original) + "，本次为 " + amount(amount) + "。");
        if (!differences.isEmpty()) {
            freezeLockedCreditedEvent(row, cid, "PROVIDER_CONFLICT_HOLD");
            db.insertChainRiskAlert(config.getProjectId(), "conflict-cid-" + cid, "P1", "DEPOSIT_CONFLICT",
                    "PROVIDER_CONFLICT_HOLD,cid=" + cid + ",detail=" + String.join("", differences),
                    txid, address, network.network());
            if (deliveryId > 0) db.finishDelivery(deliveryId, "PROVIDER_CONFLICT_HOLD");
            return false;
        }
        if (deliveryId > 0) db.finishDelivery(deliveryId, String.valueOf(row.get("status")));
        return true;
    }

    private void recordTransferSender(CregisNetwork network,long cid,BscDepositProof.Proof proof) {
        if(proof.fromAddress()!=null && db.recordTransferSender(network,config.getProjectId(),cid,proof.fromAddress())!=1)
            throw new IllegalStateException("CREGIS_TRANSFER_SENDER_SNAPSHOT_FAILED");
    }

    /** Independent verified successes proceed; receipts sharing CID or transaction must match this credit. */
    private boolean hasBlockingPendingDelivery(CregisNetwork network,long deliveryId, long cid, String txid, String address,
                                               BigDecimal amount, long blockNumber) {
        for (Map<String, Object> receipt : db.pendingTransferEvidence(config.getProjectId(), network, deliveryId, cid, txid, address)) {
            try {
                Map<String, Object> callback = json.readValue((String) receipt.get("rawJson"), new TypeReference<>() { });
                if (!valid(callback, false)) return true;
                BigDecimal pendingAmount = CregisAmount.parseDeposit((String) callback.get("amount"));
                if (CregisAmount.isDust(pendingAmount)) continue;
                if (!"1".equals(String.valueOf(callback.get("status")))) return true;
                CregisNetwork receiptNetwork=CregisNetwork.fromAsset(String.valueOf(callback.get("chain_id")),String.valueOf(callback.get("token_id")));
                if(receiptNetwork!=network) continue;
                boolean sameCid = ((Number) callback.get("cid")).longValue() == cid;
                boolean sameTx = txid.replaceFirst("(?i)^0x", "").equalsIgnoreCase(
                        String.valueOf(callback.get("txid")).replaceFirst("(?i)^0x", ""));
                if (!sameCid && !sameTx) continue;
                if (!sameCid || !sameTx
                        || !network.addressEquals(address,String.valueOf(callback.get("address")))
                        || amount.compareTo(pendingAmount) != 0
                        || Long.parseLong(String.valueOf(callback.get("block_height"))) != blockNumber) return true;
            } catch (Exception unverified) {
                return true;
            }
        }
        return false;
    }

    private void requireAllocationAnchor(CregisNetwork network,Map<String, Object> owner) {
        requireAllocationAnchor(network, owner, true);
    }

    private void requireAllocationAnchor(CregisNetwork network, Map<String, Object> owner, boolean blockOnMismatch) {
        if (!allocationAnchorMatches(network, owner)) {
            if (blockOnMismatch) db.blockAddressIntegrity(config.getProjectId(), "ALLOCATION_ANCHOR_MISMATCH",
                    network + "/block=" + owner.get("allocationBlock"));
            throw new IllegalStateException("CREGIS_ALLOCATION_ANCHOR_MISMATCH");
        }
    }

    private boolean allocationAnchorMatches(CregisNetwork network, Map<String, Object> owner) {
        return owner.get("allocationBlock") instanceof Number block && owner.get("allocationHash") instanceof String hash
                && hash.equalsIgnoreCase(chain.blockHash(network, block.longValue()));
    }

    private static boolean on(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return Boolean.TRUE.equals(value) || (value instanceof Number n && n.intValue() == 1);
    }

    private static String sha256(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static String safeReason(RuntimeException failure) {
        String message = failure.getMessage();
        return message != null && message.length() <= 64 && message.matches("[A-Z0-9_]+")
                ? message : "CREGIS_RECONCILIATION_UNAVAILABLE";
    }
    public Map<String,Object> address(long userId) { return address(CregisNetwork.BEP20,userId); }
    public Map<String,Object> provisionPoolAddress() { return provisionPoolAddress(CregisNetwork.BEP20); }
    void scanTrackedAddresses(long finalized) { scanTrackedAddresses(CregisNetwork.BEP20,finalized); }
    private static CregisNetwork networkOf(Map<String,Object> row) {
        Object value=row.get("chainId");
        return value==null ? CregisNetwork.BEP20 : CregisNetwork.fromChainId(String.valueOf(value));
    }
}
