package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.dto.SupportAnalyticsQueryRequest;
import ffdd.opsconsole.content.mapper.SupportAnalyticsFactMapper;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;

/** Computes one complete generation each minute. HTTP reads the last committed Redis generation. */
@Service
public class SupportAnalyticsFactSampler implements SmartInitializingSingleton {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(SupportAnalyticsFactSampler.class);
    private static final Set<String> LOG_REASONS=Set.of("SUPPORT_ANALYTICS_NET_READ_FAILED","SUPPORT_ANALYTICS_RULES_NOT_READY",
            "SUPPORT_ANALYTICS_CACHE_INVALID","SUPPORT_ANALYTICS_CACHE_UNAVAILABLE","SUPPORT_ANALYTICS_CACHE_LEASE_LOST","SUPPORT_ANALYTICS_COMPUTATION_FAILED");
    @org.springframework.beans.factory.annotation.Value("${nexion.support.background-sampling.enabled:true}")
    private boolean backgroundSamplingEnabled=true;
    @org.springframework.beans.factory.annotation.Value("${nexion.deployment.test-http-only:false}")
    private boolean testHttpOnly;
    private final SupportAnalyticsFactMapper mapper;
    private final FinanceSupportPaymentFactsFacade payments;
    private final SupportFundsReadFacade funds;
    private final ProductionSupportPathGuard guard;
    private final TransactionTemplate reads;
    private final SupportAnalyticsRedisStore store;
    private final SupportBackgroundLeaseHeartbeat heartbeats;
    private final ObjectProvider<SupportAnalyticsService> compiler;
    private final SupportPerformanceSampler performance;
    private final SupportAnalyticsCacheCodec codec=new SupportAnalyticsCacheCodec();
    private final AtomicReference<Decoded> decoded=new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean started=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean closing;
    private static final class SamplingStopped extends RuntimeException { }

    @EventListener(ContextClosedEvent.class)
    public void contextClosed() { closing=true; }
    private record Decoded(SupportSnapshotRedis.Revision revision,String legacyJson,
                           SupportAnalyticsFactSnapshot snapshot) { }
    private record Sampled(SupportAnalyticsFactSnapshot legacy,
                           SupportPerformanceCache.DaySnapshot performance) { }
    public SupportAnalyticsFactSampler(SupportAnalyticsFactMapper mapper,FinanceSupportPaymentFactsFacade payments,
            SupportFundsReadFacade funds,ProductionSupportPathGuard guard,PlatformTransactionManager transactions,
            SupportAnalyticsRedisStore store,ObjectProvider<SupportAnalyticsService> compiler) {
        this(mapper,payments,funds,guard,transactions,store,compiler,null,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public SupportAnalyticsFactSampler(SupportAnalyticsFactMapper mapper,FinanceSupportPaymentFactsFacade payments,
            SupportFundsReadFacade funds,ProductionSupportPathGuard guard,PlatformTransactionManager transactions,
            SupportAnalyticsRedisStore store,ObjectProvider<SupportAnalyticsService> compiler,
            SupportBackgroundLeaseHeartbeat heartbeats,SupportPerformanceSampler performance) {
        this.mapper=mapper;this.payments=payments;this.funds=funds;this.guard=guard;this.store=store;this.compiler=compiler;
        this.heartbeats=heartbeats;this.performance=performance;
        reads=new TransactionTemplate(transactions);reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);reads.setReadOnly(true);
    }
    @Override public void afterSingletonsInstantiated() {
        if (testHttpOnly) return;
        if(!backgroundSamplingEnabled || !guard.productionSupportAutomationAllowed())return;
        try {
            boolean ready=false;
            try {current();ready=true;}
            catch(BizException failure){if(!Set.of("SUPPORT_ANALYTICS_CACHE_NOT_READY","SUPPORT_ANALYTICS_CACHE_INVALID").contains(failure.getMessage()))throw failure;}
            if(!ready)refresh();
        } catch(RuntimeException failure) {
            LOG.warn("Support analytics startup generation unavailable reason={}; minute retry enabled",failureReason(failure));
        } finally {started.set(true);}
    }
    @Scheduled(cron="0 * * * * *",scheduler="supportAnalyticsFactTaskScheduler")
    public void poll() {
        if(!backgroundSamplingEnabled || !started.get() || !guard.productionSupportAutomationAllowed())return;
        try {refresh();}
        catch(RuntimeException failure){LOG.warn("Support analytics minute computation failed reason={}; previous generation retained",failureReason(failure));}
    }
    private static String failureReason(RuntimeException failure) {
        String reason=failure.getMessage();
        return failure instanceof BizException && reason!=null && LOG_REASONS.contains(reason)
                ? reason : failure.getClass().getSimpleName();
    }
    void refresh() {
        if(closing)return;
        String token=store.tryLock();if(token==null)return;
        long startedAt=System.nanoTime();
        var sourceCutoff = new AtomicReference<>(Instant.now());
        try(var lease=heartbeats==null?SupportBackgroundLeaseHeartbeat.foreground(()->store.renew(token)):heartbeats.start(()->store.renew(token))) {
            var sampled=Objects.requireNonNull(reads.execute(status->{
                Instant asOf=Objects.requireNonNull(mapper.nowUtc()).toInstant(ZoneOffset.UTC);
                sourceCutoff.set(asOf);
                var ids=List.copyOf(mapper.productionCustomers());
                var payment=ids.isEmpty()?new SupportPaymentFacts.Snapshot(List.of(),List.of(),List.of(),SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId(),asOf):payments.readHistory(ids);
                lease.renew();
                var performanceCapture=performance==null?null:performance.prepare(asOf,ids,payment);
                var cashScope=performanceCapture==null?null:performanceCapture.cashScope();
                Runnable onBatch=()->{
                    // The read-only generation has not been published. Keep the previous complete
                    // generation and stop at the reader's existing wallet-history batch checkpoints.
                    if(closing)throw new SamplingStopped();
                    lease.renew();
                };
                var contributions=cashScope==null?funds.readNetContributions(ids,onBatch):funds.readNetContributions(ids,onBatch,cashScope);
                var raw=new SupportAnalyticsFactSnapshot(asOf,ids,payment,contributions,mapper.attributions(),mapper.attributionProofs());
                var nextPerformance = performanceCapture == null ? null : performance.freeze(performanceCapture, raw);
                return new Sampled(compiler.getObject().compileForCache(raw),nextPerformance);
            }));
            var next=sampled.legacy();
            lease.renew();
            String json=codec.encode(Objects.requireNonNull(next));
            lease.finish();
            store.renew(token);
            boolean published=store.publish(token,json);
            LOG.info("Support analytics minute generation published={} subjects={} durationMs={} asOf={}",published,next.subjects().size(),(System.nanoTime()-startedAt)/1_000_000,next.asOf());
            if(published && sampled.performance()!=null)performance.publish(sampled.performance());
        } catch(SamplingStopped stopped) {
            // The read transaction rolled back and the lease heartbeat closed; there is no partial generation.
        } catch(RuntimeException failure) {
            if (performance != null) performance.markSourceFailed(sourceCutoff.get());
            throw failure;
        } finally {store.release(token);}
    }
    public synchronized SupportAnalyticsFactSnapshot current() {
        String version=store.version();
        var previous=decoded.get();
        if(previous!=null && previous.revision().matches(version))return previous.snapshot();
        String json=store.read();
        if(json==null)throw new BizException(503,"SUPPORT_ANALYTICS_CACHE_NOT_READY");
        if(version==null && previous!=null && json.equals(previous.legacyJson()))return previous.snapshot();
        var snapshot=codec.decode(json);
        // A concurrent publication can replace the value between the version probe and GET.
        if(version==null || version.equals(store.version()))
            decoded.set(new Decoded(new SupportSnapshotRedis.Revision(version),version==null?json:null,snapshot));
        return snapshot;
    }
    public void requireFresh(SupportAnalyticsFactSnapshot snapshot) { /* Stale completed data keeps its true asOf. */ }
}
