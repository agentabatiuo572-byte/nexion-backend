package ffdd.opsconsole.finance.cregis;

import static ffdd.opsconsole.finance.cregis.DepositProofMismatch.masked;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.audit.AuditTraceContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Read-only receipt proof router. EVM proofs remain here; TRON uses native solidified reads. */
@Component
public final class BscDepositProof {
    private static final Logger log = LoggerFactory.getLogger(BscDepositProof.class);
    private static final String TRANSFER_TOPIC =
            "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    private static final int HISTORY_REQUESTS_PER_ATTEMPT = 32;
    private static final int ERC20_PRECHECK_REQUESTS = 8;
    private static final long ERC20_PRECHECK_INTERVAL = Duration.ofMillis(250).toNanos();
    private static final int ERC20_MAX_COOLDOWN_SECONDS = 300;
    private static final int ERC20_LOG_BLOCKS = 1_000;
    private static final int BEP20_MAX_LOG_REQUESTS = 7;
    private static final long RPC_TIMEOUT_NANOS = Duration.ofSeconds(8).toNanos();
    private static final long ERC20_HISTORY_MIN_REMAINING = Duration.ofMillis(550).toNanos();
    private static final int MAX_RPC_RESPONSE_BYTES = 1_048_576;
    private final ThreadLocal<Long> erc20PrecheckNext = new ThreadLocal<>();
    private final AtomicInteger erc20PriorityReads = new AtomicInteger();
    private final AtomicInteger bep20DepositReads = new AtomicInteger();
    private record Bep20Range(int blocks, long until) { }
    private volatile Bep20Range bep20Range;
    private volatile Bep20Range purchaseRange;
    private volatile long erc20HistoryResume = System.nanoTime();
    private int erc20BackoffSeconds;
    private final Map<HistoryKey, HistoryProgress> historyProgress = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<HistoryKey, HistoryProgress> eldest) {
                    return size() > 512;
                }
            });
    private final CregisProperties properties;
    private final ObjectMapper json;
    private final HttpClient http;
    private final Predicate<URI> loopbackAllowed;
    private TronDepositProof tron;

    @Autowired
    public BscDepositProof(CregisProperties properties, ObjectMapper json, TronDepositProof tron) {
        this(properties,json); this.tron=tron;
    }

    public BscDepositProof(CregisProperties properties, ObjectMapper json) {
        this(properties, json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(), false);
    }

    BscDepositProof(CregisProperties properties, ObjectMapper json, HttpClient http, boolean allowLoopbackForTests) {
        this.properties = properties;
        this.json = json;
        this.http = http;
        this.loopbackAllowed = allowLoopbackForTests
                ? uri -> "http".equalsIgnoreCase(uri.getScheme())
                        && ("localhost".equalsIgnoreCase(uri.getHost())
                            || "127.0.0.1".equals(uri.getHost()))
                : uri -> false;
    }

    public record Head(long number, String hash) { }
    public record Proof(int logIndex, long blockNumber, String blockHash, int confirmations,String fromAddress) {
        public Proof(int logIndex,long blockNumber,String blockHash,int confirmations) {
            this(logIndex,blockNumber,blockHash,confirmations,null);
        }
    }
    public record Observation(String txid, int logIndex, String address, BigDecimal amount, long blockNumber) { }
    public record TransferProof(int logIndex,long blockNumber,String blockHash,int confirmations,
                                String fromAddress,String toAddress,BigDecimal amount,boolean senderEoa) { }
    public record ReorgProof(boolean positivelyVerifiedAbsent,TransferProof canonical,
                             long checkedHead,String originalCanonicalHash) { }

    /** Exact log identity; transaction.from is deliberately never used as token ownership. */
    public TransferProof verifyExact(CregisNetwork network,String txid,int logIndex,String address,BigDecimal amount,Long expectedBlock) {
        return verifyExact(network,txid,logIndex,address,amount,expectedBlock,"");
    }

    public TransferProof verifyRefundSource(CregisNetwork network,String txid,int logIndex,String address,BigDecimal amount,Long expectedBlock) {
        String archiveUrl=network==CregisNetwork.BEP20?properties.getBscRefundArchiveRpcUrl():"";
        return verifyExact(network,txid,logIndex,address,amount,expectedBlock,archiveUrl);
    }

    private TransferProof verifyExact(CregisNetwork network,String txid,int logIndex,String address,BigDecimal amount,
                                      Long expectedBlock,String archiveUrl) {
        if(network==CregisNetwork.TRC20)return tron.verifyExact(txid,logIndex,address,amount,expectedBlock);
        String normalized=hash(txid);
        if(logIndex<0 || address==null || !address.matches("(?i)0x[0-9a-f]{40}")
                || amount==null || !CregisAmount.validReconciliationAmount(network, amount.stripTrailingZeros())
                || properties.getDepositConfirmations()<15) throw invalid();
        JsonNode receipt=readWithBep20Fallback(network,"eth_getTransactionReceipt","[\""+normalized+"\"]",archiveUrl,"refund-archive");
        return verifyReceipt(network,normalized,logIndex,address,amount,expectedBlock,receipt,archiveUrl);
    }

    private TransferProof verifyReceipt(CregisNetwork network,String normalized,int logIndex,String address,BigDecimal amount,
                                         Long expectedBlock,JsonNode receipt,String archiveUrl) {
        if(receipt.isNull()) return null;
        if(!receipt.isObject() || !"0x1".equalsIgnoreCase(receipt.path("status").asText())
                || !normalized.equalsIgnoreCase(receipt.path("transactionHash").asText())) throw invalid();
        long height=hexLong(receipt.path("blockNumber").asText());
        String blockHash=hash(receipt.path("blockHash").asText());
        if(expectedBlock!=null && expectedBlock!=height) throw invalid();
        Head head=head(network);
        int required=Math.max(15,properties.getDepositConfirmations());
        if(head.number()<height || head.number()-height+1<required) return null;
        if(!blockHash.equalsIgnoreCase(blockHash(network,height))) throw invalid();
        if(!hexBigInteger(call(network,"eth_call","[{\"to\":\""+network.tokenId()
                +"\",\"data\":\"0x313ce567\"},\"latest\"]").asText()).equals(BigInteger.valueOf(network.decimals()))) throw invalid();
        JsonNode logs=receipt.path("logs");
        if(!logs.isArray()) throw invalid();
        JsonNode selected=null;
        for(JsonNode entry:logs) if(hexLong(entry.path("logIndex").asText())==logIndex) {
            if(selected!=null) throw invalid(); selected=entry;
        }
        if(selected==null || selected.path("removed").asBoolean(false)
                || !network.tokenId().equalsIgnoreCase(selected.path("address").asText())
                || !normalized.equalsIgnoreCase(selected.path("transactionHash").asText())
                || height!=hexLong(selected.path("blockNumber").asText())
                || !blockHash.equalsIgnoreCase(selected.path("blockHash").asText())) throw invalid();
        JsonNode topics=selected.path("topics");
        if(!topics.isArray() || topics.size()!=3 || !TRANSFER_TOPIC.equalsIgnoreCase(topics.get(0).asText())
                || !topics.get(1).asText().matches("(?i)0x0{24}[0-9a-f]{40}")
                || !topics.get(2).asText().matches("(?i)0x0{24}[0-9a-f]{40}")) throw invalid();
        String sender="0x"+topics.get(1).asText().substring(26).toLowerCase(Locale.ROOT);
        String recipient="0x"+topics.get(2).asText().substring(26).toLowerCase(Locale.ROOT);
        String raw=selected.path("data").asText();
        if(!raw.matches("(?i)0x[0-9a-f]{64}") || !recipient.equalsIgnoreCase(address)
                || new BigDecimal(new BigInteger(raw.substring(2),16),network.decimals()).compareTo(amount)!=0) throw invalid();
        JsonNode code=readWithBep20Fallback(network,"eth_getCode","[\""+sender+"\",\""+hex(height)+"\"]",archiveUrl,"refund-archive");
        if(!code.isTextual() || !code.asText().matches("(?i)0x(?:[0-9a-f]{2})*")) throw invalid();
        boolean eoa="0x".equalsIgnoreCase(code.asText()) && !sender.equals("0x"+"0".repeat(40));
        return new TransferProof(logIndex,height,blockHash,
                Math.toIntExact(Math.min(Integer.MAX_VALUE,head.number()-height+1)),sender,recipient,amount,eoa);
    }

    /** A missing receipt or unavailable RPC alone is never evidence that an existing credit disappeared. */
    public ReorgProof inspectCanonical(CregisNetwork network,String txid,int logIndex,String address,BigDecimal amount,
                                       long originalBlock,String originalHash) {
        return inspectCanonical(network,txid,logIndex,address,amount,originalBlock,originalHash,null);
    }

    /** A relocated index needs the original token sender and exactly one matching Transfer. */
    public ReorgProof inspectCanonical(CregisNetwork network,String txid,int logIndex,String address,BigDecimal amount,
                                       long originalBlock,String originalHash,String expectedFrom) {
        if(network==CregisNetwork.TRC20)return tron.inspectCanonical(txid,logIndex,address,amount,originalBlock,originalHash,expectedFrom);
        if(originalBlock<0 || originalHash==null || logIndex<0 || address==null
                || !address.matches("(?i)0x[0-9a-f]{40}") || amount==null || amount.signum()<=0) throw invalid();
        String normalized=hash(txid), oldHash=hash(originalHash);
        Head head=head(network);
        int required=Math.max(15,properties.getDepositConfirmations());
        if(properties.getDepositConfirmations()<15 || head.number()<originalBlock
                || head.number()-originalBlock+1<required) return new ReorgProof(false,null,head.number(),null);
        String canonicalHash=blockHash(network,originalBlock);
        JsonNode first=call(network,"eth_getTransactionReceipt","[\""+normalized+"\"]");
        if(!first.isNull()) {
            int selectedIndex=logIndex;
            if(expectedFrom!=null) {
                if(!expectedFrom.matches("(?i)0x[0-9a-f]{40}")) throw invalid();
                Integer match=null;
                JsonNode entries=first.path("logs");
                if(!entries.isArray()) throw invalid();
                for(JsonNode entry:entries) {
                    JsonNode topics=entry.path("topics");
                    if(!network.tokenId().equalsIgnoreCase(entry.path("address").asText())
                            || !topics.isArray() || topics.size()!=3
                            || !TRANSFER_TOPIC.equalsIgnoreCase(topics.get(0).asText())) continue;
                    String sender=topics.get(1).asText(),recipient=topics.get(2).asText(),raw=entry.path("data").asText();
                    if(!sender.matches("(?i)0x0{24}[0-9a-f]{40}") || !recipient.matches("(?i)0x0{24}[0-9a-f]{40}")
                            || !raw.matches("(?i)0x[0-9a-f]{64}")) throw invalid();
                    if(!sender.substring(26).equalsIgnoreCase(expectedFrom.substring(2))
                            || address==null || !recipient.substring(26).equalsIgnoreCase(address.substring(2))
                            || new BigDecimal(new BigInteger(raw.substring(2),16),network.decimals()).compareTo(amount)!=0) continue;
                    long index=hexLong(entry.path("logIndex").asText());
                    if(match!=null || index>Integer.MAX_VALUE) throw invalid();
                    match=(int)index;
                }
                if(match==null) throw invalid();
                selectedIndex=match;
            }
            TransferProof canonical=verifyReceipt(network,normalized,selectedIndex,address,amount,null,first,"");
            if(canonical!=null && expectedFrom!=null && !expectedFrom.equalsIgnoreCase(canonical.fromAddress())) throw invalid();
            // Legacy rows without a persisted sender cannot authenticate a relocated source.
            if(canonical!=null && expectedFrom==null && (canonical.blockNumber()!=originalBlock
                    || !canonical.blockHash().equalsIgnoreCase(oldHash))) throw invalid();
            return new ReorgProof(false,canonical,head.number(),canonicalHash);
        }
        if(oldHash.equalsIgnoreCase(canonicalHash)) return new ReorgProof(false,null,head.number(),canonicalHash);
        JsonNode second=call(network,"eth_getTransactionReceipt","[\""+normalized+"\"]");
        String secondHash=blockHash(network,originalBlock);
        Head latest=head(network);
        boolean absent=second.isNull() && canonicalHash.equalsIgnoreCase(secondHash)
                && latest.number()>=head.number();
        return new ReorgProof(absent,null,latest.number(),secondHash);
    }

    // Remember explicit range rejections across pages and rounds. Reserve room for retries
    // and the existing 100-block overlap, then try the configured size again after five minutes.
    private int bep20LogSpan() {
        Bep20Range limit = bep20Range;
        return limit != null && limit.until() - System.nanoTime() > 0
                ? limit.blocks() : properties.getChainScanBlocks();
    }

    public int bep20ScanWindow() {
        return (int) Math.min(properties.getChainScanBlocks(), 4L * bep20LogSpan());
    }

    public int bep20PurchaseWindow() {
        if (properties.getBscPurchaseHistoryRpcUrl().isBlank()) return bep20ScanWindow();
        var hint=purchaseRange;
        return hint!=null && hint.until()>System.nanoTime() ? Math.min(hint.blocks(),bep20LogSpan()) : bep20LogSpan();
    }

    /** Return the entire requested batch or fail before the caller advances its cursor. */
    public List<Observation> scan(CregisNetwork network,long from, long to, List<String> addresses) {
        return scan(network,from,to,addresses,false);
    }

    public List<Observation> scanBep20PurchaseHistory(long from,long to,String address) {
        return scan(CregisNetwork.BEP20,from,to,List.of(address),!properties.getBscPurchaseHistoryRpcUrl().isBlank());
    }

    private List<Observation> scan(CregisNetwork network,long from,long to,List<String> addresses,boolean purchaseHistory) {
        if(network==CregisNetwork.TRC20)return tron.scan(from,to,addresses);
        if (from < 0 || to < from || to - from >= properties.getChainScanBlocks() || addresses == null
                || addresses.isEmpty() || addresses.size() > 60) throw invalid();
        // BEP20 starts with the requested range. Validation and all retries share its 16s budget.
        boolean bep20 = network == CregisNetwork.BEP20;
        long deadline = bep20 ? System.nanoTime() + 2 * RPC_TIMEOUT_NANOS : 0;
        validateNetwork(network,deadline);
        if (!bep20) deadline = System.nanoTime() + 2 * RPC_TIMEOUT_NANOS;
        int span = purchaseHistory ? (int)(to-from+1) : bep20 ? bep20LogSpan() : ERC20_LOG_BLOCKS;
        var batchRequests = bep20 ? new AtomicInteger() : null;
        List<Observation> found = new ArrayList<>();
        while (true) {
            long end = from + Math.min(to - from, span - 1L);
            try {
                found.addAll(scanEvm(network,from,end,addresses,deadline,false,batchRequests,purchaseHistory));
                if (end == to) return bep20 ? List.copyOf(found) : found;
                from = end + 1;
            } catch (LogRangeRejected rejected) {
                if (from == end) throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE",rejected);
                span = (int) ((end - from + 1) / 2);
                if (purchaseHistory) {
                    // Multiple pruned segments could exhaust the batch's seven log requests.
                    // Retry a shorter complete window next round without changing live deposits.
                    purchaseRange=new Bep20Range(span,System.nanoTime()+TimeUnit.MINUTES.toNanos(30));
                    throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE",rejected);
                }
                // Don't let a single dense block exhaust the next 400-block live order's budget.
                if (bep20) bep20Range = new Bep20Range(Math.max(100,span), System.nanoTime() + TimeUnit.MINUTES.toNanos(5));
            }
        }
    }

    private record HistoryKey(CregisNetwork network, String address, long createdSecond, Long creationBlock) { }
    private record HistoryProgress(Head anchor, long next, long searchEnd, long lookback, int span) { }
    private record BlockQuery(long from, long to, int addressCount, boolean latest, AtomicInteger batchRequests) { }
    private static final class LogRangeRejected extends IllegalStateException { }

    // A newer head alone does not mean the history check made progress.
    record Erc20HistoryPosition(long next, long searchEnd, long lookback, int span) { }

    Erc20HistoryPosition erc20PoolHistoryPosition(String address,long createdSecond) {
        var progress = historyProgress.get(new HistoryKey(CregisNetwork.ERC20,address,createdSecond,null));
        return progress == null ? null
                : new Erc20HistoryPosition(progress.next(),progress.searchEnd(),progress.lookback(),progress.span());
    }

    boolean erc20HistoryCoolingDown() {
        return erc20HistoryResume - System.nanoTime() > 0;
    }

    private boolean erc20HistoryShouldYield() {
        return erc20PriorityReads.get() > 0 || erc20PrecheckNext.get() != null && erc20HistoryCoolingDown();
    }

    public boolean bep20BackgroundShouldYield() {
        return bep20DepositReads.get() > 0;
    }

    private boolean historyShouldYield(CregisNetwork network) {
        return network == CregisNetwork.BEP20 ? bep20BackgroundShouldYield()
                : network == CregisNetwork.ERC20 && erc20HistoryShouldYield();
    }

    private synchronized void coolDownErc20History(HttpHeaders headers) {
        long now = System.nanoTime();
        if (now - erc20HistoryResume >= TimeUnit.MINUTES.toNanos(5)) erc20BackoffSeconds = 0;
        String value = headers.firstValue("Retry-After").orElse("").trim();
        int retryAfter = value.matches("[0-9]+")
                ? new BigInteger(value).min(BigInteger.valueOf(ERC20_MAX_COOLDOWN_SECONDS)).intValue() : 0;
        erc20BackoffSeconds = Math.min(ERC20_MAX_COOLDOWN_SECONDS,
                Math.max(Math.max(60,retryAfter),erc20BackoffSeconds * 2));
        erc20HistoryResume = now + TimeUnit.SECONDS.toNanos(erc20BackoffSeconds);
        log.info("Cregis ERC20 background history paused cooldownSeconds={}",erc20BackoffSeconds);
    }

    // Only the idle pool worker waits. Never hold a lock across an RPC or a sleep.
    void precheckErc20PoolAddress(Runnable task) {
        erc20PrecheckNext.set(System.nanoTime());
        try {
            task.run();
        } finally {
            erc20PrecheckNext.remove();
        }
    }

    private void awaitErc20Precheck(long deadline) {
        try {
            TimeUnit.NANOSECONDS.sleep(erc20PrecheckNext.get() - System.nanoTime());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING",interrupted);
        }
        long now = System.nanoTime();
        if (erc20HistoryShouldYield() || deadline != 0 && deadline - now < ERC20_HISTORY_MIN_REMAINING)
            throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
        erc20PrecheckNext.set(now + ERC20_PRECHECK_INTERVAL);
    }

    String addressesWithCheckedHistory() {
        synchronized (historyProgress) {
            var addresses = historyProgress.entrySet().stream()
                    .filter(entry -> entry.getKey().creationBlock() == null)
                    .filter(entry -> {
                        var progress = entry.getValue();
                        return progress.lookback() == 0 && progress.next() >= progress.searchEnd()
                                && progress.next() > progress.anchor().number();
                    })
                    .map(entry -> entry.getKey().address()).distinct().toList();
            // Keep three of the five candidate slots available to the ordinary pool selection.
            return String.join(",",addresses.subList(Math.max(0,addresses.size()-2),addresses.size()));
        }
    }

    /** Legacy addresses without a watch row resume their timestamp search and contiguous log scan. */
    boolean noUsdtHistorySince(CregisNetwork network,String address,long createdSecond,Long creationBlock,Head head,
                               boolean background) {
        if (creationBlock == null ? createdSecond <= 0 : creationBlock < 0)
            throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
        if (creationBlock != null && creationBlock > head.number())
            throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
        boolean ethereum = network == CregisNetwork.ERC20;
        if (background && historyShouldYield(network))
            throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
        int requestLimit = ethereum && erc20PrecheckNext.get() != null
                ? ERC20_PRECHECK_REQUESTS : HISTORY_REQUESTS_PER_ATTEMPT;
        long deadline = System.nanoTime() + Duration.ofSeconds(ethereum && background ? 10 : 3).toNanos();
        var key = new HistoryKey(network,address,createdSecond,creationBlock);
        var progress = historyProgress.get(key);
        boolean useArchive = ethereum && !properties.getEthereumHistoryRpcUrl().isBlank();
        if (useArchive) {
            JsonNode chainId = callHistory(network,"eth_chainId","[]",deadline);
            if (hexLong(chainId.asText()) != hexLong(network.rpcChainId())) throw invalid();
            verifyHistoryAnchor(network,head,deadline);
        }
        // Leave the archive time to recheck its anchor before publishing any progress.
        long scanDeadline = useArchive ? deadline - Duration.ofMillis(650).toNanos() : deadline;
        long latestStart = ethereum ? scanDeadline - ERC20_HISTORY_MIN_REMAINING : scanDeadline;
        if (progress != null && !progress.anchor().equals(head)) {
            var anchor = progress.anchor();
            if (anchor.number() > head.number()) throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
            if (!anchor.hash().equals(hash(historyBlock(network,anchor.number(),deadline).path("hash").asText()))) {
                historyProgress.remove(key,progress);
                throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
            }
        }
        long next = creationBlock == null ? 0 : creationBlock;
        long searchEnd = creationBlock == null ? head.number() : creationBlock;
        int span = progress == null ? properties.getChainScanBlocks() : progress.span();
        long lookback = creationBlock == null && network == CregisNetwork.ERC20 ? span : 0;
        if (ethereum) span = Math.min(span, ERC20_LOG_BLOCKS);
        if (progress != null) {
            next = progress.next();
            searchEnd = progress.searchEnd();
            lookback = progress.lookback();
        }
        List<String> recipients = List.of(address);
        try {
            for (int requests=0; requests<requestLimit && System.nanoTime()<latestStart; requests++) {
                if (background && historyShouldYield(network))
                    throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
                if (lookback > 0) {
                    // Bracket creation from recent blocks before asking the node for older data.
                    long probe = Math.max(0,searchEnd-lookback);
                    long timestamp = hexLong(historyBlock(network,probe,scanDeadline).path("timestamp").asText());
                    if (timestamp < createdSecond || probe == 0) {
                        next = timestamp < createdSecond ? probe+1 : 0;
                        lookback = 0;
                    } else {
                        searchEnd = probe;
                        lookback = Math.min(head.number(),lookback*2);
                    }
                } else if (next < searchEnd) {
                    long middle = next + (searchEnd-next)/2;
                    JsonNode block = historyBlock(network,middle,scanDeadline);
                    if (hexLong(block.path("timestamp").asText()) < createdSecond) next = middle+1;
                    else searchEnd = middle;
                } else if (next <= head.number()) {
                    long end = Math.min(next + span - 1,head.number());
                    try {
                        if (!scanEvm(network,next,end,recipients,scanDeadline,true,null,false).isEmpty()) {
                            if (useArchive) verifyHistoryAnchor(network,head,deadline);
                            historyProgress.remove(key);
                            return false;
                        }
                        next = end+1;
                    } catch (LogRangeRejected failure) {
                        if (end == next) throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
                        span = (int) Math.max(1,(end-next+1)/2);
                    }
                } else {
                    break;
                }
                if (!useArchive) historyProgress.put(key,new HistoryProgress(head,next,searchEnd,lookback,span));
            }
        } catch (IllegalStateException failure) {
            // The failing range has not advanced next. Only retain earlier ranges after a canonical recheck.
            if (useArchive && !erc20HistoryCoolingDown() && "CREGIS_BSC_PROOF_UNAVAILABLE".equals(failure.getMessage())
                    && deadline - System.nanoTime() >= ERC20_HISTORY_MIN_REMAINING) {
                verifyHistoryAnchor(network,head,deadline);
                historyProgress.put(key,new HistoryProgress(head,next,searchEnd,lookback,span));
            }
            throw failure;
        }
        if (useArchive) {
            verifyHistoryAnchor(network,head,deadline);
            historyProgress.put(key,new HistoryProgress(head,next,searchEnd,lookback,span));
        }
        if (lookback == 0 && next >= searchEnd && next > head.number()) return true;
        throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
    }

    private void verifyHistoryAnchor(CregisNetwork network,Head head,long deadline) {
        if (!head.hash().equals(hash(historyBlock(network,head.number(),deadline).path("hash").asText())))
            throw new IllegalStateException("CREGIS_ALLOCATION_HEAD_CHANGED");
    }

    private JsonNode historyBlock(CregisNetwork network,long number,long deadline) {
        JsonNode block = callHistory(network,"eth_getBlockByNumber",
                "[\"" + hex(number) + "\",false]",deadline);
        if (!block.isObject() || hexLong(block.path("number").asText())!=number) throw invalid();
        return block;
    }

    private static final class PrunedPurchaseLogs extends IllegalStateException {
        PrunedPurchaseLogs() { super("CREGIS_BSC_PROOF_UNAVAILABLE"); }
    }

    private String purchaseBlockHash(String url,String node,long height,long deadline) {
        JsonNode block=call(CregisNetwork.BEP20,url,node,"eth_getBlockByNumber",
                "[\"" + hex(height) + "\",false]",deadline);
        if (!block.isObject() || hexLong(block.path("number").asText())!=height) throw invalid();
        return hash(block.path("hash").asText());
    }

    // Dust and precision checks can have effects before the normal purchase proof check.
    // Require an independent, matching primary receipt for every archived observation.
    private void verifyArchivedLog(String primary,JsonNode event,long height,long index,long deadline) {
        if (bep20BackgroundShouldYield()) throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE");
        String tx=hash(event.path("transactionHash").asText());
        String block=purchaseBlockHash(primary,"primary",height,deadline);
        if (!block.equals(hash(event.path("blockHash").asText()))) throw invalid();
        JsonNode receipt=call(CregisNetwork.BEP20,primary,"primary","eth_getTransactionReceipt","[\""+tx+"\"]",deadline);
        if (!receipt.isObject()) throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE");
        if (hexLong(receipt.path("status").asText())!=1 || !tx.equals(hash(receipt.path("transactionHash").asText()))
                || hexLong(receipt.path("blockNumber").asText())!=height
                || !block.equals(hash(receipt.path("blockHash").asText())) || !receipt.path("logs").isArray()) throw invalid();
        boolean matched=false;
        for (JsonNode entry : receipt.path("logs")) {
            if (hexLong(entry.path("logIndex").asText())!=index) continue;
            if (matched || entry.path("removed").asBoolean(false) || entry.path("topics").size()!=3
                    || !tx.equals(hash(entry.path("transactionHash").asText()))
                    || hexLong(entry.path("blockNumber").asText())!=height
                    || !block.equals(hash(entry.path("blockHash").asText()))
                    || !event.path("address").asText().equalsIgnoreCase(entry.path("address").asText())
                    || !event.path("data").asText().equalsIgnoreCase(entry.path("data").asText())) throw invalid();
            for (int i=0;i<3;i++)
                if (!event.path("topics").path(i).asText().equalsIgnoreCase(entry.path("topics").path(i).asText())) throw invalid();
            matched=true;
        }
        if (!matched) throw invalid();
    }

    private List<Observation> scanEvm(CregisNetwork network,long from,long to,List<String> addresses,long deadline,
                                      boolean historyOnly,AtomicInteger batchRequests,boolean purchaseHistory) {
        StringBuilder recipients = new StringBuilder();
        for (String address : addresses) {
            if (address == null || !address.matches("(?i)0x[0-9a-f]{40}")) throw invalid();
            if (!recipients.isEmpty()) recipients.append(',');
            recipients.append('"').append("0x000000000000000000000000")
                    .append(address.substring(2).toLowerCase(Locale.ROOT)).append('"');
        }
        String params = "[{\"fromBlock\":\"" + hex(from) + "\",\"toBlock\":\"" + hex(to)
                + "\",\"address\":\"" + network.tokenId()
                + "\",\"topics\":[\"" + TRANSFER_TOPIC + "\",null,[" + recipients + "]]}]";
        var query = new BlockQuery(from,to,addresses.size(),false,batchRequests);
        JsonNode logs;
        boolean archived=false;
        String primary=properties.rpcUrl(network);
        try {
            logs = historyOnly ? callHistory(network,"eth_getLogs",params,deadline,query)
                    : call(network,primary,purchaseHistory ? "purchase-primary" : "primary","eth_getLogs",params,deadline,2,query);
        } catch (PrunedPurchaseLogs pruned) {
            String archive=properties.getBscPurchaseHistoryRpcUrl();
            if (bep20BackgroundShouldYield() || archive.equals(primary)) throw pruned;
            if (hexLong(call(network,archive,"purchase-archive","eth_chainId","[]",deadline).asText())
                    !=hexLong(network.rpcChainId())) throw invalid();
            // Even an empty result must cover the same canonical range on both nodes.
            for (long height : from==to ? new long[]{from} : new long[]{from,to}) {
                if (!purchaseBlockHash(primary,"primary",height,deadline)
                        .equals(purchaseBlockHash(archive,"purchase-archive",height,deadline))) throw invalid();
            }
            if (bep20BackgroundShouldYield()) throw pruned;
            logs=call(network,archive,"purchase-archive","eth_getLogs",params,deadline,1,query);
            archived=true;
        }
        if (!logs.isArray()) throw invalid();
        List<Observation> found = new ArrayList<>();
        for (JsonNode log : logs) {
            if (log.path("removed").asBoolean(false)
                    || !network.tokenId().equalsIgnoreCase(log.path("address").asText()))
                throw invalid();
            JsonNode topics = log.path("topics");
            if (!topics.isArray() || topics.size() != 3
                    || !TRANSFER_TOPIC.equalsIgnoreCase(topics.get(0).asText())) throw invalid();
            String recipient = topics.get(2).asText();
            String data = log.path("data").asText();
            if (!topics.get(1).asText().matches("(?i)0x0{24}[0-9a-f]{40}")
                    || !recipient.matches("(?i)0x0{24}[0-9a-f]{40}") || !data.matches("(?i)0x[0-9a-f]{64}"))
                throw invalid();
            String address = "0x" + recipient.substring(26).toLowerCase(Locale.ROOT);
            if (addresses.stream().noneMatch(address::equalsIgnoreCase)) throw invalid();
            long index = hexLong(log.path("logIndex").asText());
            long height = hexLong(log.path("blockNumber").asText());
            if (index > Integer.MAX_VALUE || height < from || height > to) throw invalid();
            if (archived) verifyArchivedLog(primary,log,height,index,deadline);
            if (historyOnly && !hash(log.path("blockHash").asText())
                    .equals(hash(historyBlock(network,height,deadline).path("hash").asText()))) throw invalid();
            found.add(new Observation(hash(log.path("transactionHash").asText()), (int) index,
                    address,
                    new BigDecimal(new BigInteger(data.substring(2), 16), network.decimals()).stripTrailingZeros(), height));
            if (historyOnly) break;
        }
        if (archived) log.info("BEP20 purchase archive verified from={} to={} events={}",from,to,found.size());
        return List.copyOf(found);
    }

    public long finalizedHeight(CregisNetwork network,int confirmations) {
        return network==CregisNetwork.TRC20 ? tron.finalizedHeight(confirmations) : head(network).number()-confirmations+1;
    }

    public Head allocationHead(CregisNetwork network) {
        return network==CregisNetwork.TRC20 ? tron.allocationHead() : head(network);
    }

    public Head head(CregisNetwork network) {
        return head(network, null);
    }

    Head head(CregisNetwork network, Duration timeout) {
        if(network==CregisNetwork.TRC20)return tron.head();
        long deadline = timeout == null ? 0 : System.nanoTime() + timeout.toNanos();
        long chainId = hexLong(call(network,"eth_chainId", "[]", deadline).asText(), "节点网络编号");
        long expected = hexLong(network.rpcChainId(), "配置的网络编号");
        if (chainId != expected) throw invalid("网络编号不一致。系统配置为 " + expected + "，节点返回 " + chainId + "。");
        long height = hexLong(call(network,"eth_blockNumber", "[]", deadline).asText(), "链上最新区块高度");
        JsonNode block = call(network,properties.rpcUrl(network),"primary","eth_getBlockByNumber",
                "[\"" + hex(height) + "\",false]",deadline,network == CregisNetwork.BEP20 || deadline == 0 ? 2 : 1,
                new BlockQuery(height,height,0,true,null));
        if (!block.isObject()) throw invalid("链上节点未返回高度为 " + height + " 的最新区块。");
        if (network == CregisNetwork.BEP20 && hexLong(block.path("number").asText(),"最新区块高度") != height)
            throw invalid("节点返回的最新区块与请求高度不一致。");
        return new Head(height, hash(block.path("hash").asText(), "最新区块哈希"));
    }

    public String blockHash(CregisNetwork network,long number) {
        if(network==CregisNetwork.TRC20)return tron.blockHash(number);
        if (number < 0) throw invalid();
        JsonNode block = call(network,"eth_getBlockByNumber", "[\"" + hex(number) + "\",false]");
        if (!block.isObject() || hexLong(block.path("number").asText()) != number) throw invalid();
        return hash(block.path("hash").asText());
    }

    /** Canonical block timestamp is payment evidence; local query time is not. */
    public java.time.Instant blockTime(CregisNetwork network,long number,String expectedHash) {
        if(network==CregisNetwork.TRC20)return tron.blockTime(number,expectedHash);
        JsonNode block=call(network,"eth_getBlockByNumber","[\""+hex(number)+"\",false]");
        if(!block.isObject()||hexLong(block.path("number").asText())!=number||!hash(block.path("hash").asText()).equalsIgnoreCase(expectedHash))throw invalid();
        return java.time.Instant.ofEpochSecond(hexLong(block.path("timestamp").asText()));
    }

    public boolean zeroUsdtBalance(CregisNetwork network,String address) {
        if(network==CregisNetwork.TRC20)return tron.zeroUsdtBalance(address);
        if (address == null || !address.matches("(?i)0x[0-9a-f]{40}")) throw invalid();
        validateNetwork(network,0);
        String data = "0x70a08231" + "0".repeat(24) + address.substring(2).toLowerCase(Locale.ROOT);
        JsonNode result = call(network,"eth_call", "[{\"to\":\"" + network.tokenId()
                + "\",\"data\":\"" + data + "\"},\"latest\"]");
        return hexBigInteger(result.asText()).signum() == 0;
    }

    /** Read-only preparation facts. A positive BNB balance is not a gas estimate or a send permit. */
    public record PreparationBalance(String usdt, String bnb, long blockNumber, String blockHash) {
        public String nativeBalance() { return bnb; }
    }

    public PreparationBalance preparationBalance(CregisNetwork network,String address) {
        if(network==CregisNetwork.TRC20)return tron.preparationBalance(address);
        if (address == null || !address.matches("(?i)0x[0-9a-f]{40}")) throw invalid();
        Head at = head(network);
        String tag = hex(at.number());
        JsonNode decimals = call(network,"eth_call", "[{\"to\":\"" + network.tokenId()
                + "\",\"data\":\"0x313ce567\"},\"" + tag + "\"]");
        if (!hexBigInteger(decimals.asText()).equals(BigInteger.valueOf(network.decimals()))) throw invalid();
        String data = "0x70a08231" + "0".repeat(24) + address.substring(2).toLowerCase(Locale.ROOT);
        JsonNode token = call(network,"eth_call", "[{\"to\":\"" + network.tokenId()
                + "\",\"data\":\"" + data + "\"},\"" + tag + "\"]");
        JsonNode nativeCoin = call(network,"eth_getBalance", "[\"" + address.toLowerCase(Locale.ROOT) + "\",\"" + tag + "\"]");
        if (!at.hash().equalsIgnoreCase(blockHash(network,at.number()))) throw invalid();
        return new PreparationBalance(new BigDecimal(hexBigInteger(token.asText()), network.decimals()).toPlainString(),
                new BigDecimal(hexBigInteger(nativeCoin.asText()), 18).toPlainString(), at.number(), at.hash());
    }

    public Optional<Proof> verify(CregisNetwork network,String txid, String address, BigDecimal amount, long callbackHeight) {
        if(network==CregisNetwork.TRC20)return tron.verify(txid,address,amount,callbackHeight);
        if (network == CregisNetwork.BEP20) return verifyBep20Deposit(txid,address,amount,callbackHeight,"");
        return verifyTransfer(network,txid, address, amount, callbackHeight, true, "");
    }

    public Optional<Proof> verifyLowAmountDeposit(CregisNetwork network, String txid, String address,
                                                  BigDecimal amount, long callbackHeight) {
        if (network != CregisNetwork.BEP20) return verify(network, txid, address, amount, callbackHeight);
        return verifyBep20Deposit(txid,address,amount,callbackHeight,properties.getBscReviewReceiptRpcUrl());
    }

    private Optional<Proof> verifyBep20Deposit(String txid,String address,BigDecimal amount,long height,String fallbackUrl) {
        bep20DepositReads.incrementAndGet();
        try {
            return verifyTransfer(CregisNetwork.BEP20,txid,address,amount,height,true,fallbackUrl);
        } finally {
            bep20DepositReads.decrementAndGet();
        }
    }

    /** A payout height comes from the real receipt; pending canonical confirmations remain observable. */
    public Optional<Proof> verifyPayout(CregisNetwork network,String txid, String address, BigDecimal amount) {
        if(network==CregisNetwork.TRC20)return tron.verify(txid,address,amount,null);
        String normalized = txid != null && txid.matches("(?i)[0-9a-f]{64}") ? "0x" + txid : txid;
        return verifyTransfer(network,normalized, address, amount, null, false, "");
    }

    private Optional<Proof> verifyTransfer(CregisNetwork network,String txid, String address, BigDecimal amount,
                                           Long callbackHeight, boolean requireFinality, String receiptFallbackUrl) {
        if (properties.getDepositConfirmations() < 15) throw invalid("充值确认数配置不足 15 次。");
        int amountScale = requireFinality ? CregisAmount.reconciliationScale(network) : 6;
        if (txid == null || !txid.matches("(?i)0x[0-9a-f]{64}")) throw invalid("待核验的交易哈希格式无效。");
        if (address == null || !address.matches("(?i)0x[0-9a-f]{40}")) throw invalid("待核验的收款地址格式无效。");
        if (amount == null || amount.signum() <= 0) throw invalid("待核验的充值金额缺失或不大于零。");
        int scale = amount.stripTrailingZeros().scale();
        if (scale > amountScale) throw invalid("充值金额精度超限。最多支持 " + amountScale + " 位小数，本次为 " + scale + " 位。");
        JsonNode receipt = transferReceipt(network, txid, receiptFallbackUrl);
        if (receipt.isNull()) return Optional.empty();
        if (!receipt.isObject()) throw invalid("链上交易回执格式无效。");
        if (!"0x1".equalsIgnoreCase(receipt.path("status").asText()))
            throw invalid("交易状态不一致。收款服务显示成功，链上回执" +
                    ("0x0".equalsIgnoreCase(receipt.path("status").asText()) ? "显示失败。" : "未返回有效的成功状态。"));
        String receiptTx = receipt.path("transactionHash").asText();
        if (!txid.equalsIgnoreCase(receiptTx)) throw invalid("交易哈希不一致。收款服务记录为 " + masked(txid)
                + "，链上回执为 " + masked(receiptTx) + "。");
        long blockNumber = hexLong(receipt.path("blockNumber").asText(), "回执区块高度");
        String blockHash = hash(receipt.path("blockHash").asText(), "回执区块哈希");
        if (callbackHeight != null && blockNumber != callbackHeight) throw invalid("区块高度不一致。收款服务记录为 "
                + callbackHeight + "，链上回执为 " + blockNumber + "。");
        Head head = head(network);
        if (head.number() < blockNumber || (requireFinality
                && head.number() - blockNumber + 1 < properties.getDepositConfirmations()))
            return Optional.empty();
        JsonNode block = call(network,"eth_getBlockByNumber", "[\"" + hex(blockNumber) + "\",false]");
        if (!block.isObject()) throw invalid("链上节点未返回回执对应的区块，高度为 " + blockNumber + "。");
        long height = hexLong(block.path("number").asText(), "节点返回的区块高度");
        if (height != blockNumber) throw invalid("区块高度不一致。回执为 " + blockNumber + "，节点返回 " + height + "。");
        String canonical = hash(block.path("hash").asText(), "节点返回的区块哈希");
        if (!blockHash.equalsIgnoreCase(canonical)) throw invalid("区块哈希不一致。回执为 " + masked(blockHash)
                + "，当前链上为 " + masked(canonical) + "。");
        JsonNode decimals = call(network,"eth_call", "[{\"to\":\"" + network.tokenId()
                + "\",\"data\":\"0x313ce567\"},\"latest\"]");
        BigInteger tokenScale = hexBigInteger(decimals.asText(), "代币合约精度");
        if (!tokenScale.equals(BigInteger.valueOf(network.decimals()))) throw invalid("代币精度不一致。系统配置为 "
                + network.decimals() + " 位小数，合约返回 " + tokenScale + " 位。");
        JsonNode logs = receipt.path("logs");
        if (!logs.isArray()) throw invalid("链上回执缺少有效的转账日志列表。");
        var transfers = new DepositProofMismatch.Transfers();
        Integer found = null;
        String sender = null;
        for (JsonNode log : logs) {
            if (!network.tokenId().equalsIgnoreCase(log.path("address").asText())) continue;
            JsonNode topics = log.path("topics");
            if (!topics.isArray() || topics.size() != 3
                    || !TRANSFER_TOPIC.equalsIgnoreCase(topics.get(0).asText())) continue;
            String recipient = topics.get(2).asText();
            boolean validRecipient = recipient.matches("(?i)0x[0-9a-f]{64}");
            boolean sameRecipient = validRecipient && recipient.substring(26).equalsIgnoreCase(address.substring(2));
            transfers.observe(validRecipient ? "0x" + recipient.substring(26) : null, sameRecipient);
            if (!sameRecipient) continue;
            String raw = log.path("data").asText();
            if (!raw.matches("(?i)0x[0-9a-f]{64}")) throw invalid("链上转账日志的金额格式无效。");
            BigDecimal transferred = new BigDecimal(new BigInteger(raw.substring(2), 16), network.decimals());
            if (transferred.compareTo(amount) != 0) {
                transfers.wrongAmount(transferred);
                continue;
            }
            if (log.path("removed").asBoolean(false)) throw invalid("链上转账日志已被移除。");
            String logHash = log.path("blockHash").asText();
            if (!blockHash.equalsIgnoreCase(logHash)) throw invalid("区块哈希不一致。回执为 " + masked(blockHash)
                    + "，转账日志为 " + masked(logHash) + "。");
            String logTx = log.path("transactionHash").asText();
            if (!txid.equalsIgnoreCase(logTx)) throw invalid("交易哈希不一致。回执为 " + masked(txid)
                    + "，转账日志为 " + masked(logTx) + "。");
            long logHeight = hexLong(log.path("blockNumber").asText(), "转账日志区块高度");
            if (logHeight != blockNumber) throw invalid("区块高度不一致。回执为 " + blockNumber + "，转账日志为 " + logHeight + "。");
            if (!topics.get(1).asText().matches("(?i)0x0{24}[0-9a-f]{40}")) throw invalid("转账日志的付款地址格式无效。");
            if (!recipient.matches("(?i)0x0{24}[0-9a-f]{40}")) throw invalid("转账日志的收款地址格式无效。");
            long index = hexLong(log.path("logIndex").asText(), "转账日志序号");
            if (index > Integer.MAX_VALUE) throw invalid("转账日志序号超出支持范围。");
            if (found != null) throw invalid("转账记录不唯一。链上有多条收款地址和金额相同的转账日志。");
            found = (int) index;
            sender = "0x" + topics.get(1).asText().substring(26).toLowerCase(Locale.ROOT);
        }
        if (found == null) throw invalid(transfers.missing(address, amount));
        return Optional.of(new Proof(found, blockNumber, blockHash,
                Math.toIntExact(Math.min(Integer.MAX_VALUE, head.number() - blockNumber + 1)),sender));
    }

    private JsonNode transferReceipt(CregisNetwork network, String txid, String fallbackUrl) {
        return readWithBep20Fallback(network,"eth_getTransactionReceipt","[\"" + txid + "\"]",fallbackUrl,"review-receipt");
    }

    private JsonNode readWithBep20Fallback(CregisNetwork network, String method, String params, String fallbackUrl, String node) {
        try {
            return call(network, method, params);
        } catch (IllegalStateException failure) {
            if (network != CregisNetwork.BEP20 || fallbackUrl.isBlank()
                    || !"CREGIS_BSC_PROOF_UNAVAILABLE".equals(failure.getMessage())) throw failure;
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        if (!network.rpcChainId().equalsIgnoreCase(call(network, fallbackUrl, node, "eth_chainId", "[]", deadline).asText()))
            throw invalid();
        return call(network, fallbackUrl, node, method, params, deadline);
    }

    private JsonNode call(CregisNetwork network,String method, String params) {
        return call(network, method, params, 0);
    }

    private JsonNode call(CregisNetwork network,String method, String params, long deadline) {
        return call(network,properties.rpcUrl(network),"primary",method,params,deadline);
    }

    private JsonNode callHistory(CregisNetwork network,String method,String params,long deadline) {
        return callHistory(network,method,params,deadline,null);
    }

    private JsonNode callHistory(CregisNetwork network,String method,String params,long deadline,BlockQuery query) {
        // Anchor checks and a block lookup after eth_getLogs can also occur outside the loop's time check.
        if (network == CregisNetwork.ERC20 && deadline - System.nanoTime() < ERC20_HISTORY_MIN_REMAINING)
            throw new IllegalStateException("CREGIS_ADDRESS_HISTORY_PENDING");
        String configured = properties.historyRpcUrl(network);
        String node = Objects.equals(configured,properties.rpcUrl(network)) ? "primary" : "history";
        return call(network,configured,node,method,params,deadline,1,query);
    }

    private JsonNode call(CregisNetwork network,String configured,String node,String method,String params,long deadline) {
        return call(network,configured,node,method,params,deadline,deadline == 0 ? 2 : 1,null);
    }

    private JsonNode call(CregisNetwork network,String configured,String node,String method,String params,long deadline,
                          int attempts,BlockQuery query) {
        if (configured == null || configured.isBlank()) throw invalid("未配置链上核验节点。");
        URI uri;
        try { uri = URI.create(configured); }
        catch (IllegalArgumentException ex) { throw invalid("链上核验节点地址格式无效。"); }
        boolean testLoopback = loopbackAllowed.test(uri);
        if (!("https".equalsIgnoreCase(uri.getScheme()) || testLoopback) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null) throw invalid("链上核验节点地址不符合要求。");
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method
                + "\",\"params\":" + params + "}";
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("User-Agent", "NexGrid-Cregis-ReadOnly/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (network == CregisNetwork.ERC20) requestBuilder.header("Accept-Encoding", "gzip");
        String traceId = AuditTraceContext.currentTraceId();
        long started = System.nanoTime();
        String lastCause = "UNKNOWN";
        String lastStage = "UNKNOWN";
        int lastStatus = 0;
        int attemptsMade = 0;
        boolean bep20 = network == CregisNetwork.BEP20;
        if (bep20 && deadline == 0) deadline = started + 2 * RPC_TIMEOUT_NANOS;
        AtomicInteger batchRequests = query == null ? null : query.batchRequests();
        Integer rpcCode = null;
        boolean precheck = network == CregisNetwork.ERC20 && erc20PrecheckNext.get() != null;
        boolean priority = network == CregisNetwork.ERC20 && !precheck;
        for (int attempt = 0; attempt < attempts; attempt++) {
            if (precheck) awaitErc20Precheck(deadline);
            if (batchRequests != null && batchRequests.get() >= BEP20_MAX_LOG_REQUESTS) {
                lastStage = "LOG_REQUEST_LIMIT";
                break;
            }
            long attemptStarted = System.nanoTime();
            long remaining = deadline == 0 ? RPC_TIMEOUT_NANOS : deadline - attemptStarted;
            if (remaining <= 0) {
                if (attempts == 1) throw invalid("链上核验节点请求已超时。");
                lastStage = "REQUEST_TIMEOUT";
                break;
            }
            long timeout = attempts == 1 ? remaining : Math.min(remaining, RPC_TIMEOUT_NANOS);
            HttpRequest request = requestBuilder.timeout(Duration.ofNanos(timeout)).build();
            if (batchRequests != null) batchRequests.incrementAndGet();
            attemptsMade++;
            AtomicInteger httpStatus = new AtomicInteger();
            boolean bodyRead = false;
            boolean rpcError = false;
            String category = null;
            rpcCode = null;
            boolean retryAfter = false;
            if (priority) erc20PriorityReads.incrementAndGet();
            try {
                // Bound the body read too. HttpRequest.timeout alone ends when a response stream is handed out.
                long responseDeadline = attemptStarted + timeout;
                HttpResponse<byte[]> response = http.send(request, info -> {
                    httpStatus.set(info.statusCode());
                    if (network == CregisNetwork.ERC20 && info.statusCode() == 429)
                        coolDownErc20History(info.headers());
                    return new HttpCregisGateway.BoundedBodySubscriber(
                            MAX_RPC_RESPONSE_BYTES, (int) Math.max(1, Duration.ofNanos(responseDeadline - System.nanoTime()).toMillis()));
                });
                int status = response.statusCode();
                httpStatus.set(status);
                HttpHeaders headers = response.headers();
                byte[] bytes = response.body();
                bodyRead = true;
                boolean getLogs = "eth_getLogs".equals(method);
                // Preserve history and ERC20 handling. HTTP 413 alone says nothing about a BEP20 scan's block span.
                if (status == 413 && getLogs && batchRequests == null) throw new LogRangeRejected();
                if (bep20 && (status == 429 || status == 503)) retryAfter = headers.firstValue("Retry-After").isPresent();
                if (network == CregisNetwork.ERC20 && status == 429) throw invalid();
                if (network == CregisNetwork.ERC20 && bytes.length <= MAX_RPC_RESPONSE_BYTES) {
                    bytes = decodeRpcBody(bytes, headers);
                }
                if (bytes.length > MAX_RPC_RESPONSE_BYTES) {
                    if (status == 200 && getLogs) throw new LogRangeRejected();
                    throw invalid();
                }
                JsonNode root = json.readTree(new String(bytes, StandardCharsets.UTF_8));
                rpcError = root != null && root.hasNonNull("error");
                if (rpcError) {
                    JsonNode error = root.path("error");
                    boolean matchingResponse = status == 200 && root.path("id").asInt(-1) == 1;
                    if (bep20) {
                        JsonNode code = error.path("code");
                        if (code.isIntegralNumber() && code.canConvertToInt()) rpcCode = code.intValue();
                        if (matchingResponse && !root.hasNonNull("result")) {
                            category = bep20RpcCategory(error);
                            if (getLogs && "LOG_RANGE_LIMIT".equals(category)) throw new LogRangeRejected();
                        }
                    } else if (matchingResponse && getLogs && (logRangeRejected(error.path("message").asText())
                            || logRangeRejected(error.path("data").asText()))) {
                        throw new LogRangeRejected();
                    }
                }
                if (status != 200 || root == null || rpcError || root.path("id").asInt(-1) != 1
                        || !root.has("result")) throw invalid();
                // A missing block provides no evidence of a mismatch. Malformed or conflicting blocks
                // still go through the caller's height, hash and receipt checks.
                if (bep20 && "eth_getBlockByNumber".equals(method) && root.get("result").isNull()) {
                    category = query != null && query.latest() ? "HEAD_EMPTY" : "BLOCK_EMPTY";
                    throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE");
                }
                log.debug("Cregis RPC read completed traceId={} network={} node={} method={} attempt={} elapsedMs={}",
                        traceId,network,node,method,attemptsMade,elapsedMs(attemptStarted));
                return root.get("result");
            } catch (LogRangeRejected rejected) {
                if (bep20) log.info("Cregis BEP20 log range rejected method={} stage={} rpcCode={} httpStatus={} query={}",
                        method,category == null ? "SIZE_LIMIT" : category,rpcCode,httpStatus.get(),query);
                log.debug("Cregis RPC log range rejected traceId={} network={} node={} method={} httpStatus={} elapsedMs={}",
                        traceId,network,node,method,httpStatus.get(),elapsedMs(attemptStarted));
                throw rejected;
            } catch (Exception unavailable) {
                lastCause = unavailable.getClass().getSimpleName();
                lastStatus = httpStatus.get();
                lastStage = lastStatus == 200 && rpcError ? "RPC_ERROR" : failureStage(unavailable,lastStatus,bodyRead);
                if (category != null) lastStage = category;
                if (bep20 && lastStatus == 429) lastStage = "RATE_LIMIT";
                log.debug("Cregis RPC attempt failed traceId={} network={} node={} method={} attempt={} stage={} cause={} httpStatus={} elapsedMs={}",
                        traceId,network,node,method,attemptsMade,lastStage,lastCause,lastStatus,elapsedMs(attemptStarted));
                if (unavailable instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (network == CregisNetwork.ERC20 && lastStatus == 429) break;
                if (bep20 && attemptsMade < attempts) {
                    if (batchRequests != null && batchRequests.get() >= BEP20_MAX_LOG_REQUESTS) break;
                    long delayMs = "RATE_LIMIT".equals(lastStage) ? 1000 : 250;
                    if (retryAfter || deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(delayMs)) break;
                    log.info("Cregis BEP20 RPC retry method={} stage={} rpcCode={} httpStatus={} query={} delayMs={}",
                            method,lastStage,rpcCode,lastStatus,query,delayMs);
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        lastStage = "INTERRUPTED";
                        break;
                    }
                }
            } finally {
                if (priority) erc20PriorityReads.decrementAndGet();
            }
        }
        if ("purchase-primary".equals(node) && "eth_getLogs".equals(method)
                && "HISTORY_UNAVAILABLE".equals(lastStage) && Integer.valueOf(4444).equals(rpcCode)) {
            log.info("BEP20 purchase logs pruned rpcCode=4444 query={}",query);
            throw new PrunedPurchaseLogs();
        }
        log.warn("BSC RPC read unavailable method={} cause={} traceId={} network={} node={} stage={} httpStatus={} attempts={} elapsedMs={}{}",
                method,lastCause,traceId,network,node,lastStage,lastStatus,attemptsMade,elapsedMs(started),
                bep20 ? " rpcCode=" + rpcCode + " query=" + query : "");
        throw new IllegalStateException("CREGIS_BSC_PROOF_UNAVAILABLE");
    }

    // Return only fixed categories. Node text can contain the original request or provider credentials.
    private static String bep20RpcCategory(JsonNode error) {
        String text = (error.path("message").asText() + " " + error.path("data").asText()).toLowerCase(Locale.ROOT);
        if (text.contains("rate limit") || text.contains("too many requests") || text.contains("quota")
                || text.contains("requests per second") || text.contains("request limit")
                || error.path("code").asInt() == 429) return "RATE_LIMIT";
        if (text.contains("timeout") || text.contains("timed out")) return "RPC_TIMEOUT";
        if (text.contains("missing trie node") || text.contains("pruned") || text.contains("historical state"))
            return "HISTORY_UNAVAILABLE";
        if (logRangeRejected(text) || text.contains("block range") && text.contains("exceed")
                || text.contains("too many results")) return "LOG_RANGE_LIMIT";
        return "RPC_ERROR";
    }

    private static boolean logRangeRejected(String text) {
        String message = text.toLowerCase(Locale.ROOT);
        return message.contains("range") && (message.contains("limit") || message.contains("max")
                || message.contains("too wide") || message.contains("too large") || message.contains("ranges over"))
                || message.contains("query returned more than") || message.contains("response size");
    }

    private static byte[] decodeRpcBody(byte[] bytes, HttpHeaders headers) throws IOException {
        String encoding = headers.firstValue("Content-Encoding").orElse("identity");
        if ("identity".equalsIgnoreCase(encoding)) return bytes;
        if (!"gzip".equalsIgnoreCase(encoding)) throw new IOException("Unsupported RPC content encoding");
        try (GZIPInputStream decoded = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return decoded.readNBytes(MAX_RPC_RESPONSE_BYTES + 1);
        }
    }

    private static String failureStage(Exception failure,int httpStatus,boolean bodyRead) {
        if (failure instanceof InterruptedException) return "INTERRUPTED";
        if (httpStatus != 0 && httpStatus != 200) return "HTTP_STATUS";
        if (bodyRead) return "INVALID_RESPONSE";
        boolean connectionFailed = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpConnectTimeoutException) return "CONNECT_TIMEOUT";
            if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) return "DNS";
            if (cause instanceof SSLException) return "TLS";
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException
                    || "CREGIS_RESPONSE_READ_TIMEOUT".equals(cause.getMessage()))
                return httpStatus == 0 ? "REQUEST_TIMEOUT" : "RESPONSE_BODY_TIMEOUT";
            if (cause instanceof ConnectException) connectionFailed = true;
        }
        if (connectionFailed) return "CONNECT";
        if (httpStatus != 0) return "RESPONSE_BODY";
        return failure instanceof IOException ? "REQUEST_IO" : "REQUEST_FAILED";
    }

    private static long elapsedMs(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
    }

    private static long hexLong(String value) { return hexLong(value, "链上数值"); }
    private static long hexLong(String value, String label) {
        if (value == null || !value.matches("(?i)0x[0-9a-f]{1,16}")) throw invalid(label + "缺失或格式无效。");
        try { return Long.parseLong(value.substring(2), 16); }
        catch (NumberFormatException ex) { throw invalid(label + "超出支持范围。"); }
    }

    private static BigInteger hexBigInteger(String value) { return hexBigInteger(value, "链上数值"); }
    private static BigInteger hexBigInteger(String value, String label) {
        if (value == null || !value.matches("(?i)0x[0-9a-f]{1,64}")) throw invalid(label + "缺失或格式无效。");
        return new BigInteger(value.substring(2), 16);
    }

    private static String hex(long value) { return "0x" + Long.toHexString(value); }
    private static String hash(String value) { return hash(value, "区块哈希"); }
    private static String hash(String value, String label) {
        if (value == null || !value.matches("(?i)0x[0-9a-f]{64}")) throw invalid(label + "缺失或格式无效。");
        return value.toLowerCase(Locale.ROOT);
    }
    private static IllegalStateException invalid() { return new IllegalStateException("CREGIS_BSC_PROOF_INVALID"); }
    private static DepositProofMismatch invalid(String detail) {
        return new DepositProofMismatch("CREGIS_BSC_PROOF_INVALID", detail);
    }

    private void validateNetwork(CregisNetwork network,long deadline) {
        String url = properties.rpcUrl(network);
        if (hexLong(call(network,url,"primary","eth_chainId","[]",deadline,2,null).asText()) != hexLong(network.rpcChainId())
                || !hexBigInteger(call(network,url,"primary","eth_call","[{\"to\":\""+network.tokenId()
                        +"\",\"data\":\"0x313ce567\"},\"latest\"]",deadline,2,null).asText())
                    .equals(BigInteger.valueOf(network.decimals()))) throw invalid();
    }
    public TransferProof verifyExact(String txid,int index,String address,BigDecimal amount,Long block) { return verifyExact(CregisNetwork.BEP20,txid,index,address,amount,block); }
    public ReorgProof inspectCanonical(String txid,int index,String address,BigDecimal amount,long block,String hash) { return inspectCanonical(CregisNetwork.BEP20,txid,index,address,amount,block,hash); }
    public ReorgProof inspectCanonical(String txid,int index,String address,BigDecimal amount,long block,String hash,String from) { return inspectCanonical(CregisNetwork.BEP20,txid,index,address,amount,block,hash,from); }
    public List<Observation> scan(long from,long to,List<String> addresses) { return scan(CregisNetwork.BEP20,from,to,addresses); }
    public Head head() { return head(CregisNetwork.BEP20); }
    public String blockHash(long block) { return blockHash(CregisNetwork.BEP20,block); }
    public boolean zeroUsdtBalance(String address) { return zeroUsdtBalance(CregisNetwork.BEP20,address); }
    public PreparationBalance preparationBalance(String address) { return preparationBalance(CregisNetwork.BEP20,address); }
    public Optional<Proof> verify(String txid,String address,BigDecimal amount,long height) { return verify(CregisNetwork.BEP20,txid,address,amount,height); }
    public Optional<Proof> verifyPayout(String txid,String address,BigDecimal amount) { return verifyPayout(CregisNetwork.BEP20,txid,address,amount); }
}
