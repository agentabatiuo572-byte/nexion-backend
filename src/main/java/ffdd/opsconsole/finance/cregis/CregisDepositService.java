package ffdd.opsconsole.finance.cregis;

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
    private long poolPrecheckAfterId;
    private long poolPrecheckRetryId;
    private int poolPrecheckRetries;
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
        boolean held = Boolean.TRUE.equals(transactions.execute(ignored -> {
            db.lockProvisionGate();
            if (db.holdPoolAddress(config.getProjectId(),network.chainId(),address)==0) return false;
            db.blockProvisionGateAny();
            return true;
        }));
        if (held) throw new BizException(409,"CREGIS_ADDRESS_REQUIRES_REVIEW");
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
                            if (closing) return;
                            registerErc20Sibling(number(row,"userId"));
                        }
                    }
                    erc20BackfillAfterId = rows.size()<8 ? 0 : number(rows.get(rows.size()-1),"id");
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
        if (!router.provider().addressBelongs(network.chainId(),address)
                || !router.provider().zeroAddressBalance(network.currency(),address)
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
        var candidate = db.unpairedPoolCandidate(projectId,poolPrecheckAfterId);
        if (candidate == null) {
            poolPrecheckAfterId = 0;
            return;
        }
        long id = number(candidate,"id");
        if (poolPrecheckRetryId != id) {
            poolPrecheckRetryId = id;
            poolPrecheckRetries = 0;
        }
        var source = CregisNetwork.fromChainId((String) candidate.get("chainId"));
        var sibling = source.otherEvmNetwork();
        String address = (String) candidate.get("address");
        try {
            // Prove the missing chain without taking the foreground allocation scan lock.
            allocationProof(sibling,address,number(candidate,"createdSecond"),false);
        } catch (RuntimeException failure) {
            if (allocationProofPending(failure) && ++poolPrecheckRetries < 4) return;
            log.warn("Cregis {} shared pool precheck deferred: {}",sibling,safeReason(failure));
        }
        poolPrecheckAfterId = id;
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
            int available=db.availableAddressCount(config.getProjectId(),network.chainId());
            boolean active=on(raw,"refillActive") || available<policy.lowWatermark();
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
        if (config.getMode() != CregisProperties.Mode.PROVIDER) return Map.ofEntries(
                Map.entry("mode", "DISABLED"), Map.entry("depositEnabled", false),
                Map.entry("depositCreditEnabled", false),
                Map.entry("providerPayout", payouts.capability()),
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
        status.put("providerPayout", payouts.capability());
        status.put("networkCapabilities",payouts.networkCapabilities());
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
        BigDecimal acceptedAmount = accepted ? CregisAmount.parsePositive((String) callback.get("amount")) : null;
        if (accepted && CregisAmount.validReconciliationAmount(acceptedNetwork, acceptedAmount)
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
                var policy = policies.discover(acceptedNetwork, config.getProjectId(), normalizedTxid);
                if ("1".equals(String.valueOf(parsed.get("status")))
                        && dustReason(acceptedNetwork, acceptedAmount, policy) != null) {
                    var owners = db.addressOwner(config.getProjectId(), acceptedNetwork.chainId(), address);
                    if (owners.size() == 1 && !beforeAllocation(owners.get(0), height)) {
                        dustStatus = db.hasDepositEvidence(config.getProjectId(), acceptedNetwork.chainId(), cid, normalizedTxid)
                                ? db.dustReplayStatus(config.getProjectId(), acceptedNetwork.chainId(), cid,
                                        normalizedTxid, address, height, acceptedAmount)
                                : "DUST_PENDING";
                    }
                }
            }
            // Only widen callback acceptance for an assigned dust transfer. Preserve the original
            // signed amount in JSON instead of rounding it into the inbox DECIMAL.
            boolean keep = accepted && (!oversized || dustStatus != null);
            db.insertDelivery(sha256(payload), payload, keep ? cid : null,
                    keep ? normalizedTxid : null, keep ? address : null, oversized ? null : acceptedAmount,
                    keep ? 1 : 0, dustStatus != null ? dustStatus : (oversized ? "INVALID_FIELDS" : reason),
                    peer, verifiedSignature ? 1 : 0, timestampValid ? 1 : 0, ipValid ? 1 : 0,
                    keep ? config.getProjectId() : null, keep ? height : null);
            return keep;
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
        BigDecimal parsed = CregisAmount.parsePositive(amount);
        if (parsed == null || (requireFresh && parsed.scale() > network.decimals())) return false;
        try { return signer.verify(config.getApiKey(), c, String.valueOf(c.get("sign"))); }
        catch (IllegalArgumentException invalid) { return false; }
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
            } catch(RuntimeException failure) { scanFailure=failure;log.warn("Cregis {} scan deferred: {}",network,safeReason(failure)); }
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
        // Keep the gate closed even if a downstream audit or wallet freeze fails.
        db.blockProvisionGateAny();
        transactions.executeWithoutResult(ignored -> {
            List<Map<String, Object>> locked = db.lockEvent(network,config.getProjectId(), cid);
            if (locked.size() != 1) throw new IllegalStateException("CREGIS_INCIDENT_EVENT_MISSING");
            freezeLockedCreditedEvent(locked.get(0), cid, kind);
        });
    }

    private void freezeLockedCreditedEvent(Map<String, Object> current, long cid, String kind) {
        if (!"CREDITED".equals(current.get("status"))) return;
        db.blockProvisionGateAny();
        long id = ((Number) current.get("id")).longValue();
        long userId = ((Number) current.get("userId")).longValue();
        var holdBefore = reorgResolutions.beforeIncident(userId);
        if (db.markCreditedIncident(id, kind) != 1)
            throw new IllegalStateException("CREGIS_INCIDENT_EVENT_CONFLICT");
        db.freezeUser(userId, "CR-" + cid, kind);
        db.revokeUserSessions(userId);
        withdrawalControl.freezePendingWithdrawalsForUser(userId, kind, "cregis-reconciler");
        BigDecimal held = BigDecimal.ZERO;
        Map<String, Object> wallet = db.lockWallet(userId);
        if (wallet != null) {
            BigDecimal available = (BigDecimal) wallet.get("usdtAvailable");
            held = available.min((BigDecimal) current.get("netAmount"));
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

    void scanTrackedAddresses(CregisNetwork network,long finalized) {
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
        long to = Math.min(cursor + (long) config.getChainScanBlocks() - 101, finalized);
        if (to >= from) {
            long afterId = 0;
            while (afterId < maxId) {
                List<Map<String,Object>> allocations = db.allocations(config.getProjectId(), network.chainId(), afterId, maxId);
                if (allocations.isEmpty()) throw new IllegalStateException("CREGIS_ADDRESS_SCAN_PAGE_MISSING");
                List<String> addresses = allocations.stream().map(row -> (String) row.get("address")).toList();
                for (BscDepositProof.Observation log : chain.scan(network,from, to, addresses)) {
                    if (addresses.stream().noneMatch(address -> network.addressEquals(log.address(), address)))
                        throw new IllegalStateException("CREGIS_CHAIN_SCAN_ADDRESS_MISMATCH");
                    observePoolLog(network,log);
                }
                afterId = ((Number) allocations.get(allocations.size()-1).get("id")).longValue();
            }
            db.advanceCursor(network,Math.max(cursor, to + 1), cursor);
        }
        verifyPoolCandidate(network,finalized);
    }

    private void observePoolLog(CregisNetwork network,BscDepositProof.Observation log) {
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
                if (!network.addressEquals(log.address(),(String) observed.get("address"))
                        || new BigDecimal((String) observed.get("rawAmount")).compareTo(log.amount()) != 0
                        || ((Number) observed.get("blockNumber")).longValue() != log.blockNumber()) {
                    db.blockProvisionGateAny();
                    return "CREGIS_CHAIN_OBSERVATION_CONFLICT";
                }
            } else {
                if (db.insertObservation(network, config.getProjectId(), log.txid(), log.logIndex(),
                        log.address(), log.amount().toPlainString(), log.blockNumber(), "PROVIDER_MISSING") != 1)
                    throw new IllegalStateException("CREGIS_CHAIN_OBSERVATION_INSERT_FAILED");
                observed = db.observationByLog(network, config.getProjectId(), log.txid(), log.logIndex());
            }
            if (assigned && "PROVIDER_MISSING".equals(observed.get("status"))) {
                String reason = dustReason(network, log.amount(), policy);
                if (reason != null) db.holdDustObservation(number(observed, "id"), reason);
            }
            if (!assigned && db.finishObservation(number(observed, "id"), "UNATTRIBUTED_HOLD",
                    currentOwners.size() == 1 ? "BEFORE_ALLOCATION" : "ADDRESS_UNATTRIBUTED") == 1) {
                db.holdPoolAddress(config.getProjectId(), network.chainId(), log.address());
                db.blockProvisionGateAny();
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
        long to = Math.min(checkpoint + (long) config.getChainScanBlocks() - 101, finalized);
        String address = (String) candidate.get("address");
        if (to >= from) {
            for (var observation : chain.scan(network,from, to, List.of(address))) {
                if (!network.addressEquals(address,observation.address()))
                    throw new IllegalStateException("CREGIS_CANDIDATE_SCAN_ADDRESS_MISMATCH");
                observePoolLog(network,observation);
            }
            long next = Math.max(checkpoint, to + 1);
            if (db.advanceCandidateVerification(((Number) candidate.get("id")).longValue(), checkpoint, next) != 1) return;
            checkpoint = next;
        }
        if (checkpoint <= finalized) return;
        if (db.addressObservationCount(network,config.getProjectId(), address, finalized) != 0
                || !router.provider().addressBelongs(network.chainId(), address)
                || !router.provider().zeroAddressBalance(network.currency(), address)
                || !chain.zeroUsdtBalance(network,address)) {
            db.holdPoolAddress(config.getProjectId(), network.chainId(), address);
            db.blockProvisionGateAny();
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
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (owners.size() != 1) {
            holdUnattributedObservation(network, observationId, address, number(observation, "blockNumber"), "ADDRESS_UNATTRIBUTED");
            return;
        }
        Map<String, Object> owner = owners.get(0);
        long height = ((Number) observation.get("blockNumber")).longValue();
        if (beforeAllocation(owner, height)) {
            holdUnattributedObservation(network, observationId, address, height, "BEFORE_ALLOCATION");
            return;
        }
        var policy = policies.snapshot(network, config.getProjectId(), txid);
        String dust = dustReason(network, amount, policy);
        if (dust != null) {
            db.holdDustObservation(observationId, dust);
            return;
        }
        var providerTrades = router.provider().depositsByTxid(network, txid);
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
            db.holdChainMismatch(((Number) observation.get("id")).longValue());
            db.blockProvisionGateAny();
            return;
        }
        if (proof == null) {
            db.touchObservation(observationId, "AWAITING_CONFIRMATIONS");
            return;
        }
        if (proof.logIndex() != ((Number) observation.get("logIndex")).intValue()) {
            db.holdChainMismatch(observationId);
            db.blockProvisionGateAny();
            return;
        }
        long cid = confirmed.get(0).cid();
        long userId = number(owner, "userId");
        if (proof.confirmations() < policy.confirmations()) {
            db.touchObservation(observationId, "AWAITING_CONFIRMATIONS");
            return;
        }
        if (amount.scale() > 6) {
            holdMatchedPrecision(network, 0, userId, cid, txid, address, amount, proof);
            return;
        }
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        transactions.executeWithoutResult(ignored -> {
            if (settleOrHold(network, 0, owner, cid, txid, address, amount, proof, anchorMismatch)) {
                db.matchObservation(observationId);
            } else if (db.disputedDeliveryCount(config.getProjectId(), cid) != 0) {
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
        BigDecimal amount = CregisAmount.parsePositive((String) c.get("amount"));
        long cid = ((Number) c.get("cid")).longValue();
        String address = network.normalizeAddress(String.valueOf(c.get("address")));
        String txid = network.normalizeTxid(String.valueOf(c.get("txid")));
        long blockHeight = Long.parseLong(String.valueOf(c.get("block_height")));
        if ("DUST_PENDING".equals(delivery.get("reason")) && "1".equals(String.valueOf(c.get("status")))) {
            // Keep the existing 6-place, below-minimum event review. Other dust has no wallet event.
            var rows = db.transferObservations(network, config.getProjectId(), txid, address, blockHeight, amount);
            if (!rows.isEmpty() && rows.stream().allMatch(row -> "DUST_CLOSED".equals(row.get("status")))) {
                db.finishDelivery(deliveryId, "DUST_CLOSED");
                return;
            }
            if (amount.scale() > 6 || !CregisAmount.validReconciliationAmount(network, amount)) {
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
            List<Map<String, Object>> existing = db.lockEvent(network,config.getProjectId(), cid);
            if (!existing.isEmpty() && "CREDITED".equals(existing.get(0).get("status"))) {
                creditedIncident(network,Map.of("cid", cid), "PROVIDER_CONFLICT_HOLD");
                db.finishDelivery(deliveryId, "PROVIDER_CONFLICT_HOLD");
            } else transactions.executeWithoutResult(ignored -> {
                db.blockProvisionGateAny();
                db.finishDelivery(deliveryId, "PROVIDER_FAILED_HOLD");
            });
            return;
        }
        if (db.disputedDeliveryCount(config.getProjectId(), cid) != 0) {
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
        List<CregisGateway.DepositTrade> trades = router.provider().depositsByTxid(network,txid);
        boolean providerConfirmed = trades.size() == 1 && network.chainId().equals(trades.get(0).chainId()) && network.tokenMatches(trades.get(0).tokenId()) && trades.get(0).cid() == cid
                && trades.get(0).status() == 1 && network.addressEquals(trades.get(0).address(),address)
                && trades.get(0).amount().compareTo(amount) == 0;
        if (!providerConfirmed) {
            if (!trades.isEmpty()) {
                List<Map<String, Object>> credited = db.lockEvent(network,config.getProjectId(), cid);
                if (!credited.isEmpty() && "CREDITED".equals(credited.get(0).get("status")))
                    creditedIncident(network,Map.of("cid", cid), "PROVIDER_CONFLICT_HOLD");
                db.blockProvisionGateAny();
                db.finishDelivery(deliveryId, "PROVIDER_MISMATCH_HOLD");
                return;
            }
            throw new IllegalStateException("CREGIS_TRADE_NOT_CONFIRMED");
        }
        BscDepositProof.Proof proof;
        try { proof = chain.verify(network,txid, address, amount, blockHeight).orElse(null); }
        catch (IllegalStateException failure) {
            if (java.util.Set.of("CREGIS_BSC_PROOF_UNAVAILABLE","CREGIS_TRON_PROOF_UNAVAILABLE").contains(String.valueOf(failure.getMessage()))) throw failure;
            List<Map<String, Object>> credited = db.lockEvent(network,config.getProjectId(), cid);
            if (!credited.isEmpty() && "CREDITED".equals(credited.get(0).get("status")))
                creditedIncident(network,Map.of("cid", cid), "REORG_INVESTIGATING");
            db.blockProvisionGateAny();
            db.finishDelivery(deliveryId, "CHAIN_MISMATCH_HOLD");
            return;
        }
        if (proof == null || proof.confirmations() < policies.snapshot(network, config.getProjectId(), txid).confirmations()) {
            db.waitForDeliveryConfirmations(deliveryId);
            return;
        }
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        long userId = number(owner, "userId");
        if (amount.scale() > 6) {
            if (anchorMismatch) {
                db.blockProvisionGateAny();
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

    private void holdUnattributedObservation(CregisNetwork network, long id, String address, long height, String reason) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            var owners = db.addressOwner(config.getProjectId(), network.chainId(), address);
            if (owners.size() == 1 && !beforeAllocation(owners.get(0), height)) return;
            if (db.finishObservation(id, "UNATTRIBUTED_HOLD", reason) == 1) db.blockProvisionGateAny();
        });
    }

    private void holdConflictingObservation(long id, String reason) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            if (db.finishObservation(id, "CHAIN_MISMATCH_HOLD", reason) == 1) db.blockProvisionGateAny();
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
            if (currentOwners.size() == 1 && !beforeAllocation(currentOwners.get(0), height)) {
                db.markDeliveryRetry(id, "CREGIS_ADDRESS_OWNER_CHANGED");
                return;
            }
            if (proof != null) {
                Map<String, Object> observed = db.observationByLog(network, projectId, txid, proof.logIndex());
                if (observed == null) {
                    db.insertObservation(network, projectId, txid, proof.logIndex(), address, amount.toPlainString(),
                            proof.blockNumber(), "PROVIDER_MISSING");
                    observed = db.observationByLog(network, projectId, txid, proof.logIndex());
                }
                if (network.addressEquals(address, (String) observed.get("address"))
                        && amount.compareTo(new BigDecimal((String) observed.get("rawAmount"))) == 0
                        && proof.blockNumber() == number(observed, "blockNumber")) {
                    if (db.finishObservation(number(observed, "id"), "UNATTRIBUTED_HOLD", reason) == 1) {
                        db.holdPoolAddress(projectId, network.chainId(), address);
                        db.blockProvisionGateAny();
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
        if(directPurchases!=null&&directPurchases.getObject().ownsCregisAddress(network,row.address()))return;
        policies.discover(network,config.getProjectId(),row.txid());
    }

    void holdAmbiguousTransfer(CregisNetwork network, CregisGateway.DepositRow row) {
        transactions.executeWithoutResult(ignored -> {
            lockDepositGate();
            for (var observation : db.transferObservations(network, config.getProjectId(), row.txid(),
                    row.address(), row.blockHeight(), row.amount()))
                db.holdAmbiguousObservation(number(observation, "id"));
            db.blockProvisionGateAny();
        });
    }

    private void requireEventCid(CregisNetwork network, CregisGateway.DepositRow row, Map<String, Object> observation) {
        if (observation.get("eventCid") instanceof Number cid && cid.longValue() != row.cid()) {
            holdAmbiguousTransfer(network, row);
            throw new IllegalStateException("TRADE_AMBIGUOUS");
        }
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
        if(directPurchases!=null){Boolean handled=directPurchases.getObject().materializeCregisProviderRow(row);if(handled!=null)return handled;}
        if (row.status() == 2) return true;
        var policy = policies.discover(network,config.getProjectId(), row.txid());
        String dust = dustReason(network, row.amount(), policy);
        if (row.status() == 0 && dust == null) return false;
        List<Map<String, Object>> owners = db.addressOwner(config.getProjectId(), network.chainId(), row.address());
        if (dust != null) {
            var observations = db.transferObservations(network, config.getProjectId(), row.txid(),
                    row.address(), row.blockHeight(), row.amount());
            for (var observation : observations) requireEventCid(network, row, observation);
            if (owners.size() == 1 && !beforeAllocation(owners.get(0), row.blockHeight()))
                return resolveDust(observations, dust);
            if (!observations.isEmpty() && observations.stream().allMatch(o ->
                    "DUST_CLOSED".equals(o.get("status")) || "DUST_HOLD".equals(o.get("status")))) return true;
        }
        if (row.status() == 0) return false;
        if (owners.size() != 1) {
            if (awaitingErc20Binding(network, row.address())) return false;
            db.insertChainRiskAlert(config.getProjectId(), "orphan-cid-" + row.cid(), "P0",
                    "PROVIDER_ORPHAN", "cid=" + row.cid() + ",txid=" + row.txid(),
                    row.txid(), row.address(), network.network());
            db.blockProvisionGateAny();
            return false;
        }
        Map<String, Object> owner = owners.get(0);
        if (beforeAllocation(owner, row.blockHeight())) {
            db.blockProvisionGateAny();
            return false;
        }
        List<CregisGateway.DepositTrade> fresh = router.provider().depositsByTxid(network,row.txid());
        if (fresh.size() != 1 || !network.chainId().equals(fresh.get(0).chainId()) || !network.tokenMatches(fresh.get(0).tokenId()) || fresh.get(0).cid() != row.cid()
                || fresh.get(0).status() != 1 || !fresh.get(0).address().equals(row.address())
                || fresh.get(0).amount().compareTo(row.amount()) != 0) {
            db.blockProvisionGateAny();
            return false;
        }
        BscDepositProof.Proof proof = chain.verify(network,row.txid(), row.address(), row.amount(),
                row.blockHeight()).orElse(null);
        if (proof == null) return false;
        Map<String, Object> observed = db.observationByLog(network,config.getProjectId(),
                row.txid(), proof.logIndex());
        if (observed == null || !network.addressEquals(row.address(),(String) observed.get("address"))
                || row.amount().compareTo(new BigDecimal((String) observed.get("rawAmount"))) != 0
                || row.blockHeight() != ((Number) observed.get("blockNumber")).longValue()) return false;
        requireEventCid(network, row, observed);
        String observationStatus = (String) observed.get("status");
        if (row.amount().stripTrailingZeros().scale() > 6
                && !"MATCHED".equals(observationStatus) && !"CREDITED".equals(observationStatus))
            return holdMatchedPrecision(network, 0, ((Number) owner.get("userId")).longValue(), row.cid(), row.txid(), row.address(), row.amount(), proof);
        if (!"PROVIDER_MISSING".equals(observationStatus)
                && !"MATCHED".equals(observationStatus) && !"CREDITED".equals(observationStatus)) return false;
        if (db.disputedDeliveryCount(config.getProjectId(), row.cid()) != 0) return false;
        boolean anchorMismatch = !allocationAnchorMatches(network, owner);
        return Boolean.TRUE.equals(transactions.execute(ignored -> {
            if (!settleOrHold(network, 0, owner, row.cid(), row.txid(), row.address(), row.amount(), proof, anchorMismatch))
                return false;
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
            if (db.disputedDeliveryCount(config.getProjectId(), cid) != 0) {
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
                if (!network.addressEquals(address, (String) observation.get("address"))
                        || amount.compareTo(new BigDecimal((String) observation.get("rawAmount"))) != 0
                        || proof.blockNumber() != ((Number) observation.get("blockNumber")).longValue()) {
                    db.holdChainMismatch(observationId);
                    db.blockProvisionGateAny();
                    if (deliveryId > 0) db.finishDelivery(deliveryId, "CHAIN_MISMATCH_HOLD");
                    return false;
                }
                // A retry can already be queued when the scanner or the first callback finishes.
                if (deliveryId > 0 && ("DUST_HOLD".equals(observation.get("status"))
                        || "DUST_CLOSED".equals(observation.get("status")))) {
                    String replay = db.dustReplayStatus(projectId, network.chainId(), cid, txid, address,
                            proof.blockNumber(), amount);
                    if (replay == null) {
                        db.blockProvisionGateAny();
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
            List<CregisGateway.DepositTrade> trades = router.provider().depositsByTxid(network,txid);
            boolean exact = trades.size() == 1 && network.chainId().equals(trades.get(0).chainId()) && network.tokenMatches(trades.get(0).tokenId()) && trades.get(0).cid() == cid
                    && trades.get(0).status() == 1
                    && network.addressEquals(trades.get(0).address(),(String) event.get("address"))
                    && trades.get(0).amount().compareTo((BigDecimal) event.get("grossAmount")) == 0;
            if (exact) { afterId = eventId; remaining--; continue; }
            String key = "credited-provider-missing-" + cid;
            if (db.insertChainRiskAlert(config.getProjectId(), key, "P0", "PLATFORM_ORPHAN",
                    "cid=" + cid + ",txid=" + txid, txid, (String) event.get("address"), network.network()) == 0) {
                Long age = db.riskAlertAgeSeconds(config.getProjectId(), key);
                if (age != null && age >= 300) creditedIncident(network,Map.of("cid", cid), "PROVIDER_CONFLICT_HOLD");
            }
            throw new IllegalStateException("CREGIS_CREDITED_PROVIDER_MISMATCH");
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
        List<CregisGateway.DepositTrade> trades = router.provider().depositsByTxid(network,txid);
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
                && (amount.compareTo(policy.minDepositUsdt()) >= 0 || amount.compareTo(policy.feeUsdt()) <= 0))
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
                || db.disputedDeliveryCount(config.getProjectId(), cid) != 0
                || db.disputedDeliveryCountForProject(config.getProjectId()) != 0
                || db.pendingAcceptedDeliveryCount(config.getProjectId(), 0) != 0
                || hasBlockingPendingDelivery(network, 0, cid, proof.txid(), proof.address(), proof.amount(), proof.blockNumber())
                || db.openNonExposureCriticalAlertCount(config.getProjectId()) != 0
                || db.criticalHeldDepositCount(config.getProjectId()) != 0
                || !db.providerMissing(config.getProjectId()).isEmpty()
                || !db.unattributedObservations(config.getProjectId()).isEmpty())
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
        if (lowAmount && amount.compareTo(policy.minDepositUsdt()) >= 0)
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

    private boolean settleOrHold(CregisNetwork network,long deliveryId, Map<String, Object> owner, long cid, String txid, String address,
                                 BigDecimal amount, BscDepositProof.Proof proof, boolean anchorMismatch) {
        // Lock first: an earlier consistent read would pin a stale REPEATABLE READ
        // snapshot and miss a callback committed while waiting for this gate.
        Map<String, Object> gate = lockDepositGate();
        long userId = number(owner, "userId");
        var currentOwners = db.addressOwner(config.getProjectId(), network.chainId(), address);
        if (currentOwners.size() != 1 || !currentOwners.get(0).equals(owner))
            throw new IllegalStateException("CREGIS_ADDRESS_OWNER_CHANGED");
        if (db.disputedDeliveryCount(config.getProjectId(), cid) != 0) {
            if (deliveryId > 0) db.finishDelivery(deliveryId, "DISPUTED_RECEIPT");
            return false;
        }
        List<Map<String, Object>> existing = db.lockEvent(network,config.getProjectId(), cid);
        if (!existing.isEmpty())
            return settleExisting(network, deliveryId, userId, cid, txid, address, amount, proof, existing.get(0));
        if (amount.stripTrailingZeros().scale() > 6) return false;
        var policy = policies.snapshot(network,config.getProjectId(), txid);
        if (proof.confirmations() < policy.confirmations()) {
            if (deliveryId > 0) db.waitForDeliveryConfirmations(deliveryId);
            return false;
        }
        if (deliveryId > 0 && amount.compareTo(policy.minDepositUsdt()) < 0) {
            var observed = db.observationByLog(network, config.getProjectId(), txid, proof.logIndex());
            if (observed != null && "DUST_CLOSED".equals(observed.get("status"))) {
                db.finishDelivery(deliveryId, "DUST_CLOSED");
                return true;
            }
            if (observed != null && "DUST_HOLD".equals(observed.get("status"))
                    && db.matchDustCallback(number(observed, "id")) != 1)
                throw new IllegalStateException("CREGIS_DUST_OBSERVATION_CHANGED");
        }
        String holdReason;
        if (anchorMismatch) {
            db.blockProvisionGateAny();
            holdReason = "ALLOCATION_ANCHOR_MISMATCH";
        } else if (!Long.valueOf(userId).equals(db.lockActiveUser(userId))) {
            holdReason = "USER_NOT_ACTIVE";
        } else if (!db.walletExists(userId)) {
            holdReason = "WALLET_MISSING";
        } else if (amount.compareTo(policy.minDepositUsdt()) < 0) {
            holdReason = "BELOW_MINIMUM";
        } else if (!depositEnabledLocked(network)) {
            holdReason = "NETWORK_DEPOSIT_OFF";
        } else if (!"IDLE".equals(gate.get("state"))) {
            holdReason = "RISK_GATE_BLOCKED";
        } else if (!config.isDepositCreditEnabled() || !on(gate, "creditEnabled")) {
            holdReason = "AUTO_CREDIT_OFF";
        } else if (hasBlockingPendingDelivery(network, deliveryId, cid, txid, address, amount, proof.blockNumber())) {
            holdReason = "CONFLICTING_RECEIPT";
        } else if (policies.integerPrincipalRequired(network, config.getProjectId(), txid)
                && amount.stripTrailingZeros().scale() > 0) {
            holdReason = "INTEGER_PRINCIPAL_REQUIRED";
        } else {
            holdReason = null;
        }
        String status = holdReason == null ? "CREDITED" : "BELOW_MINIMUM".equals(holdReason) ? "DUST_HOLD" : "REVIEW_HOLD";
        boolean credit = "CREDITED".equals(status);
        var exceptionSource = new CregisExceptionSourceService.Source(config.getProjectId(), cid, txid,
                proof.logIndex(), address, amount,network);
        if (credit) exceptionSources.reserve(exceptionSource, "AUTO", "CR-" + cid);
        var prepared = credit
                ? paymentAttribution.prepare(userId, Source.DEPOSIT_ORDER, "CR-" + cid,
                        String.valueOf(config.getProjectId())) : null;
        BigDecimal fee = credit ? policy.feeUsdt() : BigDecimal.ZERO;
        BigDecimal net = credit ? amount.subtract(fee) : BigDecimal.ZERO;
        if (db.insertEvent(network,userId, config.getProjectId(), cid, txid, proof.logIndex(), address, amount, fee, net,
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
        boolean conflict = number(row, "userId") != userId || !txid.equalsIgnoreCase((String) row.get("txid"))
                || !network.addressEquals(address, (String) row.get("address")) || number(row, "logIndex") != proof.logIndex()
                || ((BigDecimal) row.get("grossAmount")).compareTo(amount) != 0;
        if (conflict) {
            freezeLockedCreditedEvent(row, cid, "PROVIDER_CONFLICT_HOLD");
            db.blockProvisionGateAny();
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
        for (Map<String, Object> receipt : db.pendingAcceptedDeliveryEvidence(config.getProjectId(), deliveryId)) {
            try {
                Map<String, Object> callback = json.readValue((String) receipt.get("rawJson"), new TypeReference<>() { });
                if (!valid(callback, false) || !"1".equals(String.valueOf(callback.get("status")))) return true;
                CregisNetwork receiptNetwork=CregisNetwork.fromAsset(String.valueOf(callback.get("chain_id")),String.valueOf(callback.get("token_id")));
                if(receiptNetwork!=network) continue;
                boolean sameCid = ((Number) callback.get("cid")).longValue() == cid;
                boolean sameTx = txid.replaceFirst("(?i)^0x", "").equalsIgnoreCase(
                        String.valueOf(callback.get("txid")).replaceFirst("(?i)^0x", ""));
                if (!sameCid && !sameTx) continue;
                if (!sameCid || !sameTx
                        || !network.addressEquals(address,String.valueOf(callback.get("address")))
                        || amount.compareTo(CregisAmount.parsePositive((String) callback.get("amount"))) != 0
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
            if (blockOnMismatch) db.blockProvisionGateAny();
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
