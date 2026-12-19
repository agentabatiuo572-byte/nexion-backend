package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.dto.SupportAnalyticsQueryRequest;
import ffdd.opsconsole.content.mapper.SupportAnalyticsFactMapper;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.*;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.*;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Snapshot;
import ffdd.opsconsole.finance.facade.SupportPaymentSnapshotProjection;
import java.time.Instant;
import java.util.*;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;

/** The two background readers share verified source rows, never a viewer's authorized response.
 * The caller owns the repeatable read. Only a successful publication advances the checkpoint. */
final class SupportSamplingSource {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(SupportSamplingSource.class);
    private final SupportAnalyticsFactMapper mapper;
    private final FinanceSupportPaymentFactsFacade payments;
    private final SupportFundsReadFacade funds;
    private volatile Checkpoint latest;

    SupportSamplingSource(SupportAnalyticsFactMapper mapper,FinanceSupportPaymentFactsFacade payments,SupportFundsReadFacade funds) {
        this.mapper=mapper;
        this.payments=payments;
        this.funds=funds;
    }

    record Checkpoint(SupportAnalyticsFactSnapshot facts, Map<Long,List<SourceRevision>> directory,
                      SupportPerformanceSampler.Cash cash,long auditedThrough) { }
    record Batch(SupportAnalyticsFactSnapshot raw,SupportPerformanceSampler.Capture capture,
                 Map<Long,List<SourceRevision>> directory,Set<Long> changed,long auditedThrough,
                 SupportAnalyticsCompiledFacts prior) { }

    void published(Batch batch,SupportAnalyticsFactSnapshot completed) {
        latest=new Checkpoint(completed,batch.directory(),batch.capture()==null?null:batch.capture().cash(),batch.auditedThrough());
    }

    Batch read(Instant asOf,Runnable onBatch,boolean reconcile,SupportPerformanceSampler performance) {
        long started=System.nanoTime();
        var previous=latest;
        var subjects=mapper.productionDirectory();
        var ids=subjects.stream().map(SourceRevision::customerId).toList();
        var index=funds.samplingDirectory();
        var directory=index.revisions().stream().collect(Collectors.groupingBy(SourceRevision::customerId));
        subjects.forEach(row->directory.computeIfAbsent(row.customerId(),ignored->new ArrayList<>()).add(row));
        var changed=new HashSet<Long>();
        if (previous==null || previous.facts().asOf().isAfter(asOf)) {
            changed.addAll(ids);
        } else {
            directory.forEach((id,rows)->{if (!rows.equals(previous.directory().get(id))) changed.add(id);});
            previous.directory().keySet().stream().filter(id->!directory.containsKey(id)).forEach(changed::add);
            // A joint operation affects proof of every wallet in its connected component.
            var links=new HashMap<Long,List<Long>>();
            for (var pair:index.peers()) {
                links.computeIfAbsent(pair.customerId(),ignored->new ArrayList<>()).add(pair.relatedId());
                links.computeIfAbsent(pair.relatedId(),ignored->new ArrayList<>()).add(pair.customerId());
            }
            var queue=new ArrayDeque<>(changed);
            while (!queue.isEmpty()) {
                for (long peer:links.getOrDefault(queue.removeFirst(),List.of()))
                    if (changed.add(peer)) queue.addLast(peer);
            }
            changed.retainAll(new HashSet<>(ids));
        }
        long cursor=0;
        var audit=new HashSet<Long>();
        if (reconcile && previous!=null && !ids.isEmpty()) {
            // Sweep all customers in bounded slices so a reconciliation never stalls minute publications.
            var slice=ids.stream().filter(id->id>previous.auditedThrough()).limit(32).toList();
            if (!slice.isEmpty()) cursor=slice.get(slice.size()-1);
            if (cursor==ids.get(ids.size()-1)) cursor=0;
            audit.addAll(slice);
            audit.removeAll(changed);
            changed.addAll(audit);
        }
        var retained=new HashSet<>(ids);
        retained.removeAll(changed);
        var old=previous==null?null:previous.facts();
        long paymentStart=System.nanoTime();
        Snapshot payment;
        if (ids.isEmpty()) {
            payment=new Snapshot(List.of(),List.of(),List.of(),SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId(),asOf);
        } else if (retained.isEmpty() || old.payments().issues().stream().anyMatch(i->i.customerId()==null)
                || old.payments().excludedRows().stream().anyMatch(r->r.customerId()<=0)) {
            payment=payments.readHistory(ids);
            changed.addAll(ids);
            retained.clear();
        } else if (changed.isEmpty() && ids.equals(old.subjects())) {
            payment=old.payments();
        } else {
            var delta=changed.isEmpty()?null:payments.readHistory(new TreeSet<>(changed));
            payment=mergePayments(old.payments(),delta,retained,ids,asOf);
            if (payment==null) {
                // An unscoped problem or a duplicate key must be resolved by the original global reader.
                payment=payments.readHistory(ids);
                changed.addAll(ids);
                retained.clear();
            }
        }
        onBatch.run();
        long prepareStart=System.nanoTime();
        var capture=performance==null?null:performance.prepare(asOf,ids,payment);
        var cashScope=capture==null?null:capture.cashScope();
        if (cashScope!=null && !retained.isEmpty()) {
            if (previous.cash()!=null && previous.cash().from().equals(cashScope.from())) {
                capture.retain(previous.cash(),retained);
            } else {
                changed.addAll(ids);
                retained.clear();
            }
        }
        var roots=new TreeSet<>(changed);
        long fundsStart=System.nanoTime();
        NetSnapshot net=roots.isEmpty()?new NetSnapshot(List.of(),List.of(),List.of()):
                cashScope==null?funds.readNetContributions(roots,onBatch):funds.readNetContributions(roots,onBatch,cashScope);
        long fundsEnd=System.nanoTime();
        if (!retained.isEmpty()) {
            var prior=old.contributions();
            if (roots.isEmpty() && ids.equals(old.subjects())) net=prior;
            else net=new NetSnapshot(merge(prior.customers(),net.customers(),retained,NetCustomer::customerId),
                    merge(prior.origins(),net.origins(),retained,ContributionOrigin::customerId),
                    merge(prior.changes(),net.changes(),retained,ContributionChange::originCustomerId));
        }
        boolean reuse=old!=null && changed.isEmpty() && ids.equals(old.subjects());
        var raw=new SupportAnalyticsFactSnapshot(asOf,ids,payment,net,
                reuse?old.attributions():mapper.attributions(),reuse?old.proofs():mapper.attributionProofs());
        if (!audit.isEmpty()) {
            var before=old.payments(audit);
            var now=raw.payments(audit);
            var cash=capture==null?null:capture.cash();
            boolean mismatch=!before.facts().equals(now.facts()) || !before.firstHistory().equals(now.firstHistory())
                    || !before.customerCoverage().equals(now.customerCoverage())
                    || !old.contributions(audit).equals(raw.contributions(audit))
                    || cash!=null && previous.cash()!=null && (
                        !observations(previous.cash().withdrawals(),audit,ConfirmedWithdrawal::customerId)
                                .equals(observations(cash.withdrawals(),audit,ConfirmedWithdrawal::customerId))
                        || !observations(previous.cash().corrections(),audit,ConfirmedDepositCorrection::customerId)
                                .equals(observations(cash.corrections(),audit,ConfirmedDepositCorrection::customerId))
                        || !observations(previous.cash().references(),audit,WithdrawalReference::customerId)
                                .equals(observations(cash.references(),audit,WithdrawalReference::customerId)));
            if (mismatch) LOG.warn("Support reconciliation replaced differing evidence checked={} through={}",audit.size(),cursor);
        }
        LOG.info("Support source sampling statistics={} subjects={} retained={} refreshed={} audited={} through={} " +
                        "hasCheckpoint={} directoryMs={} paymentsMs={} prepareMs={} fundsMs={} durationMs={}",
                reconcile,ids.size(),retained.size(),changed.size(),audit.size(),cursor,previous!=null,
                (paymentStart-started)/1_000_000,(prepareStart-paymentStart)/1_000_000,
                (fundsStart-prepareStart)/1_000_000,(fundsEnd-fundsStart)/1_000_000,(System.nanoTime()-started)/1_000_000);
        return new Batch(raw,capture,directory,changed,cursor,old==null?null:old.compiled());
    }

    private static Snapshot mergePayments(Snapshot old,Snapshot delta,Set<Long> retained,List<Long> ids,Instant asOf) {
        if (delta==null) return SupportPaymentSnapshotProjection.subset(old,ids,asOf);
        if (delta.issues().stream().anyMatch(issue->issue.customerId()==null)
                || delta.excludedRows().stream().anyMatch(r->r.customerId()<=0)) return null;
        var facts=merge(old.facts(),delta.facts(),retained,Fact::customerId).stream()
                .sorted(Comparator.comparing(Fact::succeededAt).thenComparing(Fact::factId)).toList();
        var ledgerIds=new HashSet<Long>();
        var factIds=new HashSet<String>();
        for (var fact:facts) if (!ledgerIds.add(fact.ledgerId()) || !factIds.add(fact.factId())) return null;
        var combined=new Snapshot(facts,merge(old.issues(),delta.issues(),retained,Issue::customerId),
                delta.coverage(),delta.businessZone(),asOf,
                merge(old.firstHistory(),delta.firstHistory(),retained,FirstHistory::customerId),
                merge(old.customerCoverage(),delta.customerCoverage(),retained,CustomerCoverage::customerId),
                merge(old.excludedRows(),delta.excludedRows(),retained,ExcludedRows::customerId));
        return SupportPaymentSnapshotProjection.subset(combined,ids,asOf);
    }

    private static <T> List<T> observations(List<T> rows,Set<Long> audit,ToLongFunction<T> customer) {
        return rows.stream().filter(row->audit.contains(customer.applyAsLong(row)))
                .sorted(Comparator.comparing(Object::toString)).toList();
    }

    private static <T> List<T> merge(List<T> previous,List<T> updated,Set<Long> retained,ToLongFunction<T> customer) {
        var rows=new ArrayList<T>(previous.size()+updated.size());
        for (var row:previous) if (retained.contains(customer.applyAsLong(row))) rows.add(row);
        rows.addAll(updated);
        rows.sort(Comparator.comparingLong(customer));
        return rows;
    }
}
