package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.dto.SupportAnalyticsQueryRequest;
import ffdd.opsconsole.content.domain.SupportAnalyticsStats.*;
import static ffdd.opsconsole.content.domain.SupportAnalyticsStats.*;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadMode;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper.AttributionRow;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper.AttributionProof;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.*;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Fact;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Kind;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts.Snapshot;
import ffdd.opsconsole.team.facade.SupportInvitationReadFacade;
import ffdd.opsconsole.device.facade.SupportDeviceReadFacade;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;

/** Internal statistics only. Authorization is current; event attribution never comes from current membership. */
@ApplicationService
public class SupportAnalyticsService {
    private static final com.fasterxml.jackson.databind.ObjectReader NET_PROOF_READER=new ObjectMapper().reader()
        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final SupportOwnershipService ownership;
    private final FinanceSupportPaymentFactsFacade finance;
    private final SupportAnalyticsMapper mapper;
    private final SupportInvitationReadFacade invitations;
    private final SupportDeviceReadFacade devices;
    private final SupportFundsReadFacade funds;
    private final SupportAnalyticsFactSampler factSampler;
    private final ffdd.opsconsole.content.mapper.SupportAnalyticsFactMapper factMapper;

    /** Legacy callers do not gain newly requested metrics from absent dependencies. */
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper) {
        this(ownership,finance,mapper,(SupportFundsReadFacade)null);
    }
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper,SupportFundsReadFacade funds) {
        this.ownership=Objects.requireNonNull(ownership);this.finance=Objects.requireNonNull(finance);this.mapper=Objects.requireNonNull(mapper);
        this.invitations=null;this.devices=null;this.funds=funds;this.factSampler=null;this.factMapper=null;
    }
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper,
            SupportInvitationReadFacade invitations,SupportDeviceReadFacade devices) {
        this(ownership,finance,mapper,invitations,devices,null);
    }
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper,
            SupportInvitationReadFacade invitations,SupportDeviceReadFacade devices,SupportFundsReadFacade funds) {
        this(ownership,finance,mapper,invitations,devices,funds,null);
    }
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper,
            SupportInvitationReadFacade invitations,SupportDeviceReadFacade devices,SupportFundsReadFacade funds,SupportAnalyticsFactSampler factSampler) {
        this(ownership,finance,mapper,invitations,devices,funds,factSampler,null);
    }
    @Autowired
    public SupportAnalyticsService(SupportOwnershipService ownership,FinanceSupportPaymentFactsFacade finance,SupportAnalyticsMapper mapper,
            SupportInvitationReadFacade invitations,SupportDeviceReadFacade devices,SupportFundsReadFacade funds,SupportAnalyticsFactSampler factSampler,
            ffdd.opsconsole.content.mapper.SupportAnalyticsFactMapper factMapper) {
        this.ownership=Objects.requireNonNull(ownership);this.finance=Objects.requireNonNull(finance);this.mapper=Objects.requireNonNull(mapper);
        this.invitations=Objects.requireNonNull(invitations);this.devices=Objects.requireNonNull(devices);this.funds=funds;this.factSampler=factSampler;this.factMapper=factMapper;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Result summarize(Query query) {
        var capture=funds==null?null:new QueryCapture();
        var result=evaluate(query,resolveScope(query),capture);
        return capture==null?result:withNet(result,capture);
    }

    private ReadScope resolveScope(Query query) {
        if(query==null)throw new IllegalArgumentException("SUPPORT_ANALYTICS_QUERY_INVALID");
        ReadScope scope=query.mode()==null?ownership.defaultQueryScope(query.groupId(),query.agentId())
            :ownership.queryScope(query.mode(),query.groupId(),query.agentId());
        if(scope==null || query.mode()!=null && scope.mode()!=query.mode()
                || !Objects.equals(query.groupId(),scope.requestedGroupId()) || !Objects.equals(query.agentId(),scope.requestedAgentId()))
            throw invalid("SUPPORT_ANALYTICS_SCOPE_INVALID");
        return scope;
    }

    /** Private caller owns the one RR transaction; this method never re-reads a separate card response. */
    @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public QueryEvaluation evaluateForQuery(Query query,ReadScope authorizedScope,boolean supervisorDirectory) {
        if(invitations==null || devices==null)throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_READER_UNAVAILABLE");
        if(query==null || authorizedScope==null || query.mode()!=authorizedScope.mode() || !Objects.equals(query.groupId(),authorizedScope.requestedGroupId())
                || !Objects.equals(query.agentId(),authorizedScope.requestedAgentId()))throw invalid("SUPPORT_ANALYTICS_SCOPE_INVALID");
        var capture=new QueryCapture();capture.supervisorDirectory=supervisorDirectory;
        if(factSampler!=null) {
            capture.sampledFacts=factSampler.current();
            capture.sampledGroups=Set.copyOf(mapper.currentGrantedGroupIds(authorizedScope));
        }
        var result=evaluate(query,authorizedScope,capture);
        return new QueryEvaluation(withNet(result,capture),capture);
    }
    public void requireFresh(QueryEvaluation evaluation) {
        if(evaluation.evidence().sampledFacts!=null)factSampler.requireFresh(evaluation.evidence().sampledFacts);
    }

    /** Profile owns the RR transaction and has already authorized this exact current root. */
    @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,noRollbackFor=RuntimeException.class)
    public Map<String,Object> statisticsForCustomer(Long customerId,ReadScope authorizedScope) {
        if(customerId==null || customerId<=0 || authorizedScope==null)throw invalid("SUPPORT_ANALYTICS_SCOPE_INVALID");
        if(invitations==null || devices==null)throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_READER_UNAVAILABLE");
        var query=new Query(authorizedScope.mode(),authorizedScope.requestedGroupId(),authorizedScope.requestedAgentId(),
            Basis.CURRENT_CUSTOMER_HISTORY,null,null,SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId(),null);
        var capture=new QueryCapture();capture.singleCustomer=true;
        if(factSampler!=null){capture.sampledFacts=factSampler.current();capture.sampledGroups=Set.copyOf(mapper.currentGrantedGroupIds(authorizedScope));}
        var result=withNet(evaluate(query,authorizedScope,capture,customerId),capture);
        if(result.currentCustomers().size()!=1 || result.currentCustomers().get(0).customerId()!=customerId)
            throw invalid("SUPPORT_ANALYTICS_CURRENT_INVALID");
        return SupportAnalyticsPrivateQueryService.customerStatistics(result.currentCustomers().get(0));
    }
    NetSnapshot cachedNetForCustomer(long customerId){return factSampler.current().contributions(List.of(customerId));}
    Map<Long,SupportDeviceReadFacade.Display> pageDeviceDisplay(List<SupportDeviceReadFacade.DisplayKey> page) {
        return devices.readDisplay(page).stream().collect(java.util.stream.Collectors.toMap(
                SupportDeviceReadFacade.Display::deviceId, row -> row));
    }

    SupportDeviceReadFacade.Snapshot cachedPageDevices(Set<Long> ids) {
        var compiled = factSampler.current().compiled();
        var ready = compiled.customers().getOrDefault("HISTORY:*",List.of()).stream()
                .map(Customer::customerId).collect(Collectors.toSet());
        // A customer added since the last publication must not silently appear to have no devices.
        return ready.containsAll(ids) ? cachedDevices(compiled, ids) : devices.readCurrent(List.copyOf(ids));
    }

    SupportDeviceReadFacade.Snapshot cachedDevicesForCustomer(long customerId){
        var compiled=factSampler.current().compiled();
        if(compiled.customers().getOrDefault("HISTORY:*",List.of()).stream().noneMatch(c->c.customerId()==customerId))throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_CACHE_SUBJECT_NOT_READY");
        return cachedDevices(compiled,Set.of(customerId));
    }

    public record QueryEvaluation(Result result,QueryCapture evidence) { }
    /** Internal data, never HTTP serialized; filled only by the actual evaluation paths below. */
    public static final class QueryCapture {
        SupportAnalyticsFactSnapshot sampledFacts;
        Set<Long> sampledGroups=Set.of();
        boolean internalSampling;
        boolean unobservedSubjects;
        public ReadScope scope;
        public Map<Long,SupportAnalyticsMapper.CurrentCustomer> current=Map.of();
        public Map<String,Long> eventIds=Map.of();
        public Set<Long> financialIds=Set.of(),legacyIds=Set.of();
        public List<Fact> selected=List.of();
        public Snapshot snapshot,teamSnapshot;
        public Map<String,Fact> facts=Map.of(),teamFacts=Map.of();
        public Map<Long,Fact> first=Map.of();
        public Map<Long,SupportPaymentFacts.FirstHistory> firstHistory=Map.of();
        public List<AttributionRow> rawAttributions=List.of();
        public Map<String,AttributionRow> validAttributions=Map.of();
        public Map<Long,SupportInvitationReadFacade.Invitation> trees=Map.of();
        public SupportDeviceReadFacade.Snapshot stock;
        public ActivityWindow activityWindow;
        public SupportAnalyticsMapper.ActivityCoverage activityCoverage;
        public Map<Long,CustomerActivity> activities=Map.of();
        public List<AccountRow> accounts=List.of();
        public boolean currentFailed,eventFailed,attributionFailed,deviceFailed,supervisorDirectory,singleCustomer;
        public Status rosterStatus=Status.UNKNOWN;
        public NetSnapshot net;
        public List<AttributionProof> netAttributionProofs=List.of();
        NetRead netRead;
    }

    /** Reuses evaluated facts for the filtered current-root aggregate; performs no reader call. */
    public CurrentMetrics selectedCurrent(QueryEvaluation evaluation,List<Customer> selected) {
        var c=evaluation.evidence();
        if(selected.stream().anyMatch(row->!c.current.containsKey(row.customerId())))throw invalid("SUPPORT_ANALYTICS_SCOPE_INVALID");
        var metric=currentMetrics(evaluation.result().query(),selected,c.facts.values(),c.snapshot,c.stock,
            new ActivityRead(c.activityWindow,c.activities),c.currentFailed);
        return c.netRead==null?metric:withNet(metric,selected.stream().map(Customer::customerId).collect(java.util.stream.Collectors.toSet()),evaluation.result().query(),c.netRead);
    }

    /** Read once inside the caller's RR capture; no money business algorithm is reproduced here. */
    private Result withNet(Result base,QueryCapture c) {
        Query q=base.query();
        if(funds==null || q.basis()==Basis.CURRENT_ASSET)return base;
        try {
            c.net=c.sampledFacts==null?funds.readNetContributions(new TreeSet<>(c.financialIds).stream().toList()):c.sampledFacts.contributions(c.financialIds);
            if(c.net!=null && !c.net.origins().isEmpty()) {
                var ids=c.net.origins().stream().filter(Objects::nonNull).map(ContributionOrigin::paymentFactId)
                    .filter(Objects::nonNull).filter(c.facts::containsKey).distinct().sorted().toList();
                if(!ids.isEmpty()) {
                    var proofs=c.sampledFacts==null?mapper.attributionProofs(c.scope,ids):c.sampledFacts.proofs(ids,c.scope,c.sampledGroups,c.current.keySet());
                    if(proofs==null || proofs.stream().anyMatch(Objects::isNull))throw invalid("SUPPORT_ANALYTICS_NET_PROOF_INVALID");
                    c.netAttributionProofs=List.copyOf(proofs);
                }
            }
            c.netRead=c.sampledFacts!=null&&c.sampledFacts.compiled()!=null?mergeCompiledNet(c):NetRead.observe(c,base.asOf());
            if(c.currentFailed || c.attributionFailed || q.basis()==Basis.PERIOD_EVENT && c.eventFailed)c.netRead=NetRead.unknown(c.financialIds);
        }catch(DataAccessException | IllegalArgumentException | IllegalStateException ex) {
            c.netRead=NetRead.unknown(c.financialIds);
        }
        var customers=base.currentCustomers().stream().map(old->{
            var m=old.metrics();
            var metric=new CustomerMetrics(m.lifetimeBasis(),m.lifetimeStatus(),withNet(m.lifetime(),Set.of(old.customerId()),q,c.netRead),m.invitations(),m.devices(),m.activity());
            return new Customer(old.customerId(),old.category(),old.placement(),old.handoverRequired(),old.first(),old.owner(),metric);
        }).toList();
        Set<Long> current=customers.stream().map(Customer::customerId).collect(java.util.stream.Collectors.toSet());
        Set<Long> approvedGroups=base.groups().stream().map(GroupAggregate::groupId).collect(java.util.stream.Collectors.toSet());
        var groups=base.groups().stream().map(g->{
            Set<Long> roots=customers.stream().filter(x->Objects.equals(x.owner().groupId(),g.groupId())).map(Customer::customerId).collect(java.util.stream.Collectors.toSet());
            return new GroupAggregate(g.groupId(),g.customers(),withNet(g.current(),roots,q,c.netRead),
                q.basis()==Basis.PERIOD_EVENT?withNet(g.period(),c.financialIds,q,c.netRead,c.scope,Set.of(g.groupId()),g.groupId()):g.period(),g.personnel());
        }).toList();
        var financial=withNet(base.financialSummary(),q.basis()==Basis.PERIOD_EVENT?c.financialIds:current,q,c.netRead,c.scope,approvedGroups,null);
        return new Result(q,base.currentScope(),customers,financial,base.restrictedSummary(),base.coverage(),base.asOf(),base.reasons(),
            withNet(base.currentMetrics(),current,q,c.netRead),base.personnel(),groups);
    }
    static SupportAnalyticsQueryVersion.ReadState capturedNetState(QueryCapture c) {
        if(c.netRead==null)return c.net==null?SupportAnalyticsQueryVersion.ReadState.NOT_REQUESTED:SupportAnalyticsQueryVersion.netObservation(c.net,c.financialIds,c.netAttributionProofs);
        return c.netRead.complete(c.financialIds)?SupportAnalyticsQueryVersion.ReadState.COMPLETE:SupportAnalyticsQueryVersion.ReadState.UNKNOWN;
    }
    private static CurrentMetrics withNet(CurrentMetrics old,Set<Long> roots,Query q,NetRead net) {
        return new CurrentMetrics(old.lifetimeBasis(),old.status(),withNet(old.ownLifetime(),roots,q,net),old.firstConfirmed(),old.firstNone(),old.firstUnknown(),old.devices(),old.activity());
    }
    private static List<CustomerCurrencyTotals> withNet(List<CustomerCurrencyTotals> old,Set<Long> roots,Query q,NetRead net) {
        var byCurrency=new TreeMap<String,CustomerCurrencyTotals>();old.forEach(x->byCurrency.put(x.currency(),x));
        Set<String> currencies=q.currency()==null?Set.of("USDT","UVT"):Set.of(q.currency());
        for(String currency:currencies){var x=byCurrency.get(currency);
            Money absent=new Money(null,null,null,null,null,Status.UNAVAILABLE,List.of("HISTORY_NOT_REQUESTED"));
            byCurrency.put(currency,new CustomerCurrencyTotals(currency,x==null?absent:x.deposits(),x==null?absent:x.purchases(),net.money(roots,currency,null,null,null,null)));}
        return List.copyOf(byCurrency.values());
    }
    private static FinancialSummary withNet(FinancialSummary old,Set<Long> roots,Query q,NetRead net,ReadScope scope,Set<Long> groups,Long group) {
        if(old.status()==Status.UNAVAILABLE)return old;
        var byCurrency=new TreeMap<String,CurrencyTotals>();old.currencies().forEach(x->byCurrency.put(x.currency(),x));
        Set<String> currencies=q.currency()==null?Set.of("USDT","UVT"):Set.of(q.currency());
        Money absent=new Money(null,null,null,null,null,Status.UNKNOWN,List.of("COMPLETE_HISTORY_NOT_PROVEN"));
        for(String currency:currencies){var x=byCurrency.get(currency);var amount=net.money(roots,currency,q.basis()==Basis.PERIOD_EVENT?q:null,scope,groups,group);
            byCurrency.put(currency,new CurrencyTotals(currency,x==null?absent:x.deposits(),x==null?absent:x.purchases(),x==null?absent:x.purchaseRefunds(),amount));}
        return new FinancialSummary(old.status(),List.copyOf(byCurrency.values()),old.firstCandidates(),old.attribution(),old.reasons(),old.firstSources());
    }
    public record NetRead(NetSnapshot snapshot,Map<Long,NetCustomer> customers,Map<String,ContributionOrigin> origins,
                           Map<String,AttributionRow> attributions,Set<Long> gaps,boolean structureGap) {
        static NetRead unknown(Set<Long> roots){return new NetRead(null,Map.of(),Map.of(),Map.of(),Set.copyOf(roots),true);}
        boolean complete(Set<Long> roots){return !structureGap && customers.keySet().containsAll(roots) && roots.stream().noneMatch(gaps::contains);}
        static NetRead observe(QueryCapture c,Instant asOf) {
            if(c.net==null)return unknown(c.financialIds);
            var customers=new HashMap<Long,NetCustomer>();var gaps=new HashSet<Long>();
            for(var row:c.net.customers()) {
                if(row==null || !c.financialIds.contains(row.customerId()) || row.state()==null || customers.putIfAbsent(row.customerId(),row)!=null)return unknown(c.financialIds);
                if(row.state()!=EvidenceState.READY || !row.reasons().isEmpty() || row.usdt()==null || row.nex()==null)gaps.add(row.customerId());
            }
            if(!customers.keySet().equals(c.financialIds))return unknown(c.financialIds);
            var proofs=new HashMap<String,AttributionProof>();
            Set<String> requested=c.net.origins().stream().map(ContributionOrigin::paymentFactId).filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
            for(var p:c.netAttributionProofs)if(p==null || p.factId()==null || !requested.contains(p.factId()) || proofs.putIfAbsent(p.factId(),p)!=null)return unknown(c.financialIds);
            var origins=new HashMap<String,ContributionOrigin>();
            for(var o:c.net.origins()) {
                if(o==null || !customers.containsKey(o.customerId()) || !netToken(o.contributionId()) || !netToken(o.paymentFactId()) || origins.putIfAbsent(o.contributionId(),o)!=null
                        || !netStamp(o.formedAt(),o.businessZone(),o.fractionalSecondDigits(),o.sourceReference(),asOf))return unknown(c.financialIds);
                Fact f=c.facts.get(o.paymentFactId());var a=c.validAttributions.get(o.paymentFactId());
                if(f==null || f.customerId()!=o.customerId() || f.kind()==Kind.DEVICE_PURCHASE_REFUND || c.snapshot==null
                        || !c.snapshot.businessZone().equals(o.businessZone()) || !f.succeededAt().equals(o.formedAt()) || f.fractionalSecondDigits()!=o.fractionalSecondDigits()
                        || a==null || !netProof(proofs.get(o.paymentFactId()),a,f)
                        || "UNKNOWN".equals(a.agentStatus()) || "UNKNOWN".equals(a.groupStatus()) || "UNKNOWN".equals(a.ownerStatus()))gaps.add(o.customerId());
            }
            var totals=new HashMap<String,BigDecimal>();var formations=new HashMap<String,BigDecimal>();
            for(var change:c.net.changes()) {
                var o=change==null?null:origins.get(change.contributionId());
                if(o==null || o.customerId()!=change.originCustomerId() || change.amount()==null || change.currency()==null || !Set.of("USDT","UVT").contains(change.currency())
                        || !netStamp(change.succeededAt(),change.businessZone(),change.fractionalSecondDigits(),change.sourceReference(),asOf)
                        || !change.businessZone().equals(o.businessZone()) || change.succeededAt().isBefore(o.formedAt()))return unknown(c.financialIds);
                totals.merge(change.originCustomerId()+":"+change.currency(),change.amount(),BigDecimal::add);
                Fact f=c.facts.get(o.paymentFactId());
                if(f==null || !f.currency().equals(change.currency())){gaps.add(o.customerId());continue;}
                if(change.amount().signum()>0) {
                    if(change.succeededAt().equals(o.formedAt()) && change.fractionalSecondDigits()==o.fractionalSecondDigits() && change.sourceReference().equals(o.sourceReference()))formations.merge(o.contributionId(),change.amount(),BigDecimal::add);
                    else gaps.add(o.customerId());
                }
            }
            for(var row:customers.values())if(row.state()==EvidenceState.READY)
                if(row.usdt()==null || row.nex()==null || totals.getOrDefault(row.customerId()+":USDT",BigDecimal.ZERO).compareTo(row.usdt())!=0
                        || totals.getOrDefault(row.customerId()+":UVT",BigDecimal.ZERO).compareTo(row.nex())!=0)gaps.add(row.customerId());
            for(var o:origins.values()) {
                var formed=formations.get(o.contributionId());var f=c.facts.get(o.paymentFactId());
                if(f==null || formed==null || formed.signum()<=0 || formed.compareTo(f.amount())>0
                        || f.kind()==Kind.DEPOSIT && formed.compareTo(f.amount())!=0)gaps.add(o.customerId());
            }
            return new NetRead(c.net,Map.copyOf(customers),Map.copyOf(origins),c.validAttributions,Set.copyOf(gaps),false);
        }
        Money money(Set<Long> roots,String currency,Query period,ReadScope scope,Set<Long> groups,Long group) {
            if(!Set.of("USDT","UVT").contains(currency) || !complete(roots) || period!=null && scope.mode()==ReadMode.MANAGED && groups.isEmpty() && !roots.isEmpty())
                return new Money(null,null,null,null,null,Status.UNKNOWN,List.of("NET_SOURCE_UNVERIFIED"));
            BigDecimal amount=BigDecimal.ZERO;
            if(period==null)for(long id:roots)amount=amount.add("USDT".equals(currency)?customers.get(id).usdt():"UVT".equals(currency)?customers.get(id).nex():BigDecimal.ZERO);
            else for(var change:periodChanges(roots,currency,period,scope,groups,group))amount=amount.add(change.amount());
            return new Money(amount,amount,null,null,null,Status.AVAILABLE,List.of());
        }
        List<ContributionChange> periodChanges(Set<Long> roots,String currency,Query period,ReadScope scope,Set<Long> groups,Long group) {
            var selected=new ArrayList<ContributionChange>();
            for(var change:snapshot.changes()) {
                if(!roots.contains(change.originCustomerId()) || !currency.equals(change.currency()))continue;
                var at=change.succeededAt().atZone(ZoneId.of(change.businessZone())).withZoneSameInstant(ZoneId.of(period.businessZone())).toLocalDateTime();
                if(at.isBefore(period.fromInclusive()) || !at.isBefore(period.toExclusive()))continue;
                var a=attributions.get(origins.get(change.contributionId()).paymentFactId());
                if(group!=null && !Objects.equals(group,a.groupId()) || scope.requestedGroupId()!=null && !Objects.equals(scope.requestedGroupId(),a.groupId())
                        || scope.requestedAgentId()!=null && !Objects.equals(scope.requestedAgentId(),a.agentAdminId())
                        || scope.mode()==ReadMode.PERSONAL && !Objects.equals(scope.actorId(),a.agentAdminId())
                        || scope.mode()==ReadMode.MANAGED && !groups.contains(a.groupId()))continue;
                selected.add(change);
            }
            return selected;
        }
    }
    private static boolean netToken(String value){return value!=null && !value.isBlank() && value.length()<=512;}
    private static boolean netStamp(LocalDateTime at,String zone,int digits,String source,Instant asOf){
        return at!=null && SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId().equals(zone) && digits>=0 && digits<=9
            && at.getNano()%(int)Math.pow(10,9-digits)==0 && netToken(source) && !at.atZone(ZoneId.of(zone)).toInstant().isAfter(asOf);
    }
    static boolean originalQueueProof(AttributionProof proof) {
        try {
            var evidence=NET_PROOF_READER.readTree(proof.attributionEvidenceJson());
            return netText(evidence.path("agent"),"reason","NO_CURRENT_BINDING")
                && netText(evidence.path("group"),"reason","GROUP_HISTORY_MISSING")
                && evidence.path("bindingHistory").isArray() && evidence.path("bindingHistory").isEmpty()
                && evidence.path("routeHistory").isArray() && evidence.path("routeHistory").isEmpty();
        } catch(java.io.IOException invalid) {
            return false;
        }
    }
    static boolean netProof(AttributionProof proof,AttributionRow attribution,Fact fact) {
        if(proof==null || proof.captureDbUtc()==null || proof.sourceFactJson()==null || proof.attributionEvidenceJson()==null)return false;
        try {
            JsonNode source=NET_PROOF_READER.readTree(proof.sourceFactJson()),evidence=NET_PROOF_READER.readTree(proof.attributionEvidenceJson());
            return source.isObject() && evidence.isObject() && netText(source,"factId",fact.factId()) && netId(source,"customerId",fact.customerId())
                && netId(source,"ledgerId",fact.ledgerId()) && netText(source,"kind",fact.kind().name()) && netText(source,"source",fact.source().name())
                && netText(source,"currency",fact.currency()) && source.path("amount").isNumber() && source.path("amount").decimalValue().compareTo(fact.amount())==0
                && LocalDateTime.parse(source.path("succeededAt").textValue()).equals(fact.succeededAt()) && netText(source,"businessZone",attribution.sourceBusinessZone())
                && netId(source,"fractionalSecondDigits",(long)fact.fractionalSecondDigits()) && netText(evidence,"schemaVersion",attribution.captureSchemaVersion())
                && netText(evidence,"captureMode",attribution.captureMode()) && netText(evidence,"captureZone","UTC")
                && LocalDateTime.parse(evidence.path("captureDbUtc").textValue()).equals(proof.captureDbUtc()) && netText(evidence,"sourcePartition",proof.sourcePartition())
                && netLayer(evidence.path("agent"),attribution.agentStatus(),attribution.agentAdminId())
                && netLayer(evidence.path("group"),attribution.groupStatus(),attribution.groupId()) && netLayer(evidence.path("owner"),attribution.ownerStatus(),attribution.ownerAdminId());
        }catch(java.io.IOException | IllegalArgumentException | java.time.DateTimeException | NullPointerException ex){return false;}
    }
    private static boolean netText(JsonNode node,String field,String expected){var v=node.get(field);return v!=null && (expected==null?v.isNull():v.isTextual()
        && ("currency".equals(field)?ffdd.opsconsole.common.domain.LegacyUvtProof.matches(v.textValue(),expected):expected.equals(v.textValue())));}
    private static boolean netId(JsonNode node,String field,Long expected){var v=node.get(field);return v!=null && (expected==null?v.isNull():v.isIntegralNumber() && v.canConvertToLong() && v.longValue()==expected);}
    private static boolean netLayer(JsonNode node,String status,Long id){return node.isObject() && netText(node,"status",status) && netId(node,"id",id);}
    private Result evaluate(Query query,ReadScope scope,QueryCapture capture) {
        return evaluate(query,scope,capture,null);
    }
    private Result evaluate(Query query,ReadScope scope,QueryCapture capture,Long customerId) {
        var reasons=new TreeSet<String>();
        var current=new TreeMap<Long,SupportAnalyticsMapper.CurrentCustomer>();
        boolean currentFailed=false;
        try {
            var rows=capture!=null&&capture.internalSampling?factMapper.currentCustomers():customerId==null?mapper.currentCustomers(scope):mapper.currentCustomer(scope,customerId);
            if(rows==null)throw invalid("SUPPORT_ANALYTICS_CURRENT_INVALID");
            if(customerId!=null && (rows.size()!=1 || rows.get(0)==null || !customerId.equals(rows.get(0).customerId())))
                throw invalid("SUPPORT_ANALYTICS_SCOPE_INVALID");
            for(var row:rows) {
                if(row==null || row.customerId()==null || row.customerId()<=0 || row.handoverRequired()==null
                        || row.handoverRequired()<0 || row.handoverRequired()>1)
                    throw invalid("SUPPORT_ANALYTICS_CURRENT_INVALID");
                try { Category.valueOf(row.category());Placement.valueOf(row.placement()); }
                catch(RuntimeException ex) { throw invalid("SUPPORT_ANALYTICS_CURRENT_INVALID"); }
                if(invitations!=null)validateCurrentOwner(row,scope);
                if("UNKNOWN".equals(row.placement()))reasons.add("CURRENT_PLACEMENT_UNVERIFIED");
                var previous=current.putIfAbsent(row.customerId(),row);
                if(previous!=null && !previous.equals(row))throw invalid("SUPPORT_ANALYTICS_CURRENT_CONFLICT");
            }
        } catch(DataAccessException ex) { currentFailed=true;reasons.add("CURRENT_SOURCE_READ_FAILED"); }
        var currentScope=currentScope(scope,current.values(),currentFailed);
        if(capture!=null){capture.scope=scope;capture.current=Map.copyOf(current);capture.currentFailed=currentFailed;}
        if(query.basis()==Basis.CURRENT_ASSET && invitations==null) {
            var customers=new ArrayList<Customer>();
            for(var row:current.values())customers.add(customer(row,new FirstSelection(null,Status.UNKNOWN,List.of("HISTORY_NOT_REQUESTED"))));
            return new Result(query,currentScope,customers,unavailableFinancial(),restricted(0,0,Status.UNAVAILABLE),
                List.of(),Instant.now(),List.copyOf(reasons));
        }
        var eventIds=new TreeMap<String,Long>();
        var legacyIds=new TreeSet<Long>();
        boolean eventFailed=false;
        if(query.basis()==Basis.PERIOD_EVENT) {
            try {
                var rows=capture==null || capture.sampledFacts==null?mapper.eventCandidates(scope):capture.sampledFacts.eventCandidates(scope,capture.sampledGroups);
                if(rows==null)throw invalid("SUPPORT_ANALYTICS_EVENT_INVALID");
                for(var row:rows) {
                    if(row==null || row.factId()==null || row.factId().isBlank() || row.customerId()==null || row.customerId()<=0)
                        throw invalid("SUPPORT_ANALYTICS_EVENT_INVALID");
                    Long prior=eventIds.putIfAbsent(row.factId(),row.customerId());
                    if(prior!=null && !prior.equals(row.customerId()))throw invalid("SUPPORT_ANALYTICS_EVENT_CONFLICT");
                }
                if(global(scope)) {
                    var ids=capture!=null&&capture.internalSampling?capture.sampledFacts.subjects():mapper.legacyProductionCustomers(scope);
                    if(ids==null || ids.stream().anyMatch(id -> id==null || id<=0))throw invalid("SUPPORT_ANALYTICS_LEGACY_SCOPE_INVALID");
                    legacyIds.addAll(ids);
                }
            } catch(DataAccessException ex) { eventFailed=true;reasons.add("EVENT_SOURCE_READ_FAILED"); }
        }
        var ids=new TreeSet<Long>(current.keySet());ids.addAll(eventIds.values());ids.addAll(legacyIds);
        if(capture!=null){capture.eventIds=Map.copyOf(eventIds);capture.financialIds=Set.copyOf(ids);capture.legacyIds=Set.copyOf(legacyIds);capture.eventFailed=eventFailed;}
        // The finance façade owns source eligibility, logical-payment dedup and refund lineage/caps.
        // Unexpected façade exceptions propagate; catching a transactional proxy could conceal rollback-only.
        Snapshot snapshot=ids.isEmpty()?null:readPaymentHistory(ids,capture);
        if(!ids.isEmpty() && snapshot==null)throw invalid("SUPPORT_ANALYTICS_FINANCIAL_RESPONSE_MISSING");
        var facts=new TreeMap<String,Fact>();
        var first=new TreeMap<Long,Fact>();
        var firstHistory=new TreeMap<Long,SupportPaymentFacts.FirstHistory>();
        ZoneId sourceZone=null;
        if(snapshot!=null) {
            try { sourceZone=ZoneId.of(snapshot.businessZone()); }
            catch(RuntimeException ex) { throw invalid("SUPPORT_ANALYTICS_FINANCIAL_INVALID"); }
            for(var history:snapshot.firstHistory()) {
                if(history==null || !ids.contains(history.customerId()) || history.status()==null
                        || history.reasons().stream().anyMatch(r -> r==null || r.isBlank())
                        || history.status()==SupportPaymentFacts.Status.READY && !history.reasons().isEmpty()
                        || history.status()==SupportPaymentFacts.Status.UNKNOWN && history.reasons().isEmpty()
                        || firstHistory.putIfAbsent(history.customerId(),history)!=null)
                    throw invalid("SUPPORT_ANALYTICS_FIRST_HISTORY_INVALID");
            }
            for(Fact fact:snapshot.facts()) {
                if(fact==null || !ids.contains(fact.customerId()))throw invalid("SUPPORT_ANALYTICS_FINANCIAL_SCOPE_INVALID");
                if(SupportPaymentFacts.validateCanonical(fact,snapshot.businessZone())!=null)throw invalid("SUPPORT_ANALYTICS_FINANCIAL_INVALID");
                Fact previous=facts.putIfAbsent(fact.factId(),fact);
                if(previous!=null && !sameFinancial(previous,fact))throw invalid("SUPPORT_ANALYTICS_FINANCIAL_CONFLICT");
            }
            first.putAll(selectFirstFacts(facts.values()));
            for(var issue:snapshot.issues())reasons.add("FINANCIAL_SOURCE_UNVERIFIED");
        } else reasons.add("NO_OBSERVED_FINANCIAL_SCOPE");
        if(invitations!=null)validateSnapshotBoundary(snapshot,ids);else validateCustomerCoverage(snapshot,ids);
        if(capture!=null){capture.snapshot=snapshot;capture.facts=Map.copyOf(facts);capture.first=Map.copyOf(first);capture.firstHistory=Map.copyOf(firstHistory);}
        if(query.basis()==Basis.CURRENT_ASSET && capture==null) {
            var customers=current.values().stream().map(row->customer(row,new FirstSelection(null,Status.UNKNOWN,List.of("HISTORY_NOT_REQUESTED")))).toList();
            var extra=enrich(query,scope,current,customers,snapshot,facts,ids,currentFailed,List.of(),List.of(),List.of(),Map.of(),Map.of(),false,null);
            return new Result(query,currentScope,extra.customers(),unavailableFinancial(),restricted(0,0,Status.UNAVAILABLE),List.of(),
                evaluatedAt(capture,snapshot),List.copyOf(reasons),extra.current(),extra.personnel(),extra.groups());
        }
        var attribution=new HashMap<String,Attribution>();
        var validAttribution=new HashMap<String,AttributionRow>();
        boolean attributionFailed=false;
        if(!facts.isEmpty()) {
            try {
                var rows=capture==null || capture.sampledFacts==null?mapper.attributions(scope,List.copyOf(facts.keySet()))
                    :capture.sampledFacts.attributions(facts.keySet(),scope,capture.sampledGroups,current.keySet());
                if(rows==null)throw invalid("SUPPORT_ANALYTICS_ATTRIBUTION_INVALID");
                if(capture!=null)capture.rawAttributions=List.copyOf(rows);
                var seen=new HashSet<String>();
                for(var row:rows) {
                    if(row==null || !facts.containsKey(row.factId()) || row.customerId()==null || !ids.contains(row.customerId()))
                        throw invalid("SUPPORT_ANALYTICS_ATTRIBUTION_SCOPE_INVALID");
                    Fact fact=facts.get(row.factId());
                    if(!seen.add(row.factId()) || !aligned(row,fact,snapshot.businessZone()) || proofRejected(snapshot,fact)
                            || !validLayers(row)) {
                        attribution.put(row.factId(),unknownAttribution());validAttribution.remove(row.factId());
                        reasons.add("EVENT_ATTRIBUTION_UNVERIFIED");continue;
                    }
                    attribution.put(row.factId(),new Attribution(AttributionStatus.valueOf(row.agentStatus()),
                        AttributionStatus.valueOf(row.groupStatus()),AttributionStatus.valueOf(row.ownerStatus())));
                    validAttribution.put(row.factId(),row);
                }
            } catch(DataAccessException ex) { attributionFailed=true;reasons.add("ATTRIBUTION_SOURCE_READ_FAILED"); }
        }
        if(capture!=null){capture.validAttributions=Map.copyOf(validAttribution);capture.attributionFailed=attributionFailed;}
        if(query.basis()==Basis.CURRENT_ASSET) {
            var currentCustomers=current.values().stream().map(row->customer(row,new FirstSelection(null,Status.UNKNOWN,List.of("HISTORY_NOT_REQUESTED")))).toList();
            var extra=enrich(query,scope,current,currentCustomers,snapshot,facts,ids,currentFailed,List.of(),List.of(),List.of(),validAttribution,attribution,false,capture);
            return new Result(query,currentScope,extra.customers(),unavailableFinancial(),restricted(0,0,Status.UNAVAILABLE),List.of(),
                evaluatedAt(capture,snapshot),List.copyOf(reasons),extra.current(),extra.personnel(),extra.groups());
        }
        var customers=new ArrayList<Customer>();
        for(var row:current.values()) {
            Fact candidate=first.get(row.customerId());
            FirstCandidate observed=candidate==null?null:new FirstCandidate(candidate.kind().name(),candidate.source().name(),
                candidate.succeededAt().atZone(sourceZone).withZoneSameInstant(ZoneId.of(query.businessZone())).toLocalDateTime(),
                candidate.fractionalSecondDigits(),candidate.amount(),candidate.currency(),
                attribution.getOrDefault(candidate.factId(),unknownAttribution()));
            var history=firstHistory.get(row.customerId());
            boolean ready=firstReady(firstHistory,row.customerId());
            customers.add(customer(row,new FirstSelection(observed,ready?Status.AVAILABLE:Status.UNKNOWN,
                ready?List.of():history==null?List.of(candidate==null?"HISTORY_UNVERIFIED":"COMPLETE_HISTORY_NOT_PROVEN"):history.reasons(),
                ready?candidate==null?FirstState.NONE:FirstState.CONFIRMED:FirstState.UNKNOWN)));
        }
        if (capture!=null && capture.internalSampling) {
            // The cache stores per-customer views. No all-platform or viewer totals are published here.
            enrich(query,scope,current,customers,snapshot,facts,ids,currentFailed,List.of(),List.of(),List.of(),
                    validAttribution,attribution,false,capture);
            return new Result(query,currentScope,customers,unavailableFinancial(),restricted(0,0,Status.UNAVAILABLE),
                    List.of(),capture.sampledFacts.asOf(),List.copyOf(reasons));
        }
        var selected=new ArrayList<Fact>();
        var selectedFirst=new ArrayList<Fact>();
        var confirmedSelectedFirst=new ArrayList<Fact>();
        boolean periodGap=eventFailed || query.basis()==Basis.PERIOD_EVENT && !global(scope) && attributionFailed;
        if(query.basis()==Basis.PERIOD_EVENT && !global(scope))
            for(var entry:eventIds.entrySet()) {
                Fact fact=facts.get(entry.getKey());
                if(fact==null || !authorizedEvent(fact,scope,eventIds,validAttribution))periodGap=true;
            }
        for(Fact fact:facts.values()) {
            boolean eligible=query.basis()==Basis.CURRENT_CUSTOMER_HISTORY?current.containsKey(fact.customerId())
                :global(scope)?legacyIds.contains(fact.customerId()) || current.containsKey(fact.customerId()) || authorizedEvent(fact,scope,eventIds,validAttribution)
                    :authorizedEvent(fact,scope,eventIds,validAttribution);
            if(!eligible || !matches(query,fact,sourceZone))continue;
            selected.add(fact);
            if(first.get(fact.customerId())==fact) {
                selectedFirst.add(fact);
                if(firstReady(firstHistory,fact.customerId()))confirmedSelectedFirst.add(fact);
            }
        }
        if(periodGap)reasons.add("PERIOD_EVENT_COVERAGE_UNVERIFIED");
        boolean unavailable=(query.basis()==Basis.CURRENT_CUSTOMER_HISTORY?currentFailed:eventFailed) && selected.isEmpty();
        Status financialStatus=unavailable?Status.FAILED:snapshot==null || periodGap && selected.isEmpty()?Status.UNKNOWN:Status.PARTIAL;
        var currencies=new TreeSet<String>();
        if(query.currency()!=null)currencies.add(query.currency());
        else for(Fact fact:facts.values())currencies.add(fact.currency());
        var totals=new ArrayList<CurrencyTotals>();
        for(String currency:currencies)totals.add(new CurrencyTotals(currency,
            money(selected,snapshot,Kind.DEPOSIT,currency,unavailable,periodGap,ids),
            money(selected,snapshot,Kind.DEVICE_PURCHASE,currency,unavailable,periodGap,ids),
            money(selected,snapshot,Kind.DEVICE_PURCHASE_REFUND,currency,unavailable,periodGap,ids),
            new Money(null,null,null,null,null,Status.UNKNOWN,List.of("COMPLETE_NET_NOT_PROVEN"))));
        long restrictedCustomers=selected.stream().map(Fact::customerId).filter(id -> !current.containsKey(id)).distinct().count();
        long restrictedFirst=selectedFirst.stream().filter(f -> !current.containsKey(f.customerId())).count();
        long restrictedConfirmedFirst=confirmedSelectedFirst.stream().filter(f -> !current.containsKey(f.customerId())).count();
        boolean historyGap=ids.stream().anyMatch(id -> !firstReady(firstHistory,id));
        boolean hasConfirmedHistory=ids.stream().anyMatch(id -> firstReady(firstHistory,id));
        boolean firstFailed=!hasConfirmedHistory && (unavailable || selectedFirst.isEmpty() && snapshot!=null && snapshot.issues().stream().anyMatch(i ->
            "SOURCE_READ_FAILED".equals(i.reason()) && i.source()!=SupportPaymentFacts.Source.ORDER_REFUND
                && i.source()!=SupportPaymentFacts.Source.FREE_TRIAL));
        Status firstStatus=firstFailed?Status.FAILED:snapshot==null?Status.UNKNOWN:
            periodGap || currentFailed || historyGap?(hasConfirmedHistory?Status.PARTIAL:Status.UNKNOWN):Status.AVAILABLE;
        var firstTotals=new ArrayList<FirstCurrencyTotals>();
        for(String currency:currencies)firstTotals.add(new FirstCurrencyTotals(currency,
            firstMoney(selectedFirst,confirmedSelectedFirst,Kind.DEPOSIT,currency,firstStatus,hasConfirmedHistory),
            firstMoney(selectedFirst,confirmedSelectedFirst,Kind.DEVICE_PURCHASE,currency,firstStatus,hasConfirmedHistory)));
        var coverage=new ArrayList<SourceCoverage>();
        if(snapshot!=null)for(var c:snapshot.coverage())coverage.add(new SourceCoverage(c.source().name(),c.observedStatus().name(),
            c.historyStatus().name(),c.refundStatus().name(),c.historicalEnvironmentStatus().name(),c.supportedFrom(),c.adapterVersion()));
        if(historyGap || snapshot==null)reasons.add("COMPLETE_HISTORY_NOT_PROVEN");
        var summary=new FinancialSummary(financialStatus,totals,
            new Count(firstFailed?null:(long)selectedFirst.size(),firstFailed || !hasConfirmedHistory?null:(long)confirmedSelectedFirst.size(),firstStatus),
            partitions(selected,attribution),List.copyOf(reasons),firstTotals);
        var restricted=new RestrictedSummary(new Count(financialStatus==Status.FAILED?null:restrictedCustomers,null,financialStatus),
            new Count(firstFailed?null:restrictedFirst,firstFailed || !hasConfirmedHistory?null:restrictedConfirmedFirst,firstStatus));
        if(invitations==null)return new Result(query,currentScope,customers,summary,restricted,
            coverage,evaluatedAt(capture,snapshot),List.copyOf(reasons));
        if(capture!=null)capture.selected=List.copyOf(selected);
        var extra=enrich(query,scope,current,customers,snapshot,facts,ids,currentFailed,selected,selectedFirst,confirmedSelectedFirst,
            validAttribution,attribution,periodGap,capture);
        return new Result(query,currentScope,extra.customers(),summary,restricted,coverage,
            evaluatedAt(capture,snapshot),List.copyOf(reasons),extra.current(),extra.personnel(),extra.groups());
    }

    private record Enrichment(List<Customer> customers,CurrentMetrics current,PersonnelSummary personnel,List<GroupAggregate> groups) { }
    private record ActivityRead(ActivityWindow window,Map<Long,CustomerActivity> customers) { }
    private record RosterRead(List<AccountRow> accounts,List<SupportAnalyticsMapper.GroupRow> groups,Status status,boolean supervisorDirectory) { }

    private Enrichment enrich(Query query,ReadScope scope,Map<Long,SupportAnalyticsMapper.CurrentCustomer> current,List<Customer> base,
            Snapshot snapshot,Map<String,Fact> ownFacts,Set<Long> financialIds,boolean currentFailed,List<Fact> selected,
            List<Fact> selectedFirst,List<Fact> confirmedFirst,Map<String,AttributionRow> saved,Map<String,Attribution> attribution,boolean periodGap,QueryCapture capture) {
        var roots=new TreeSet<>(current.keySet());
        var compiled=capture!=null && capture.sampledFacts!=null?capture.sampledFacts.compiled():null;
        var trees=new TreeMap<Long,SupportInvitationReadFacade.Invitation>();
        if(!roots.isEmpty()) {
            var rows=compiled!=null
                ?compiled.invitations().values().stream().filter(t->roots.contains(t.rootCustomerId())).toList():invitations.readInvitations(List.copyOf(roots));
            if(rows==null)throw invalid("SUPPORT_ANALYTICS_INVITATION_INVALID");
            for(var row:rows) {
                if(row==null || !roots.contains(row.rootCustomerId()))throw invalid("SUPPORT_ANALYTICS_INVITATION_SCOPE_INVALID");
                if(row.completeness()==null || row.rootSandbox()!=null && row.rootSandbox()!=0
                        || row.completeness()==SupportInvitationReadFacade.Completeness.COMPLETE && row.rootSandbox()==null
                        || row.rootSandbox()==null && !row.descendantCustomerIds().isEmpty()
                        || row.completeness()==SupportInvitationReadFacade.Completeness.COMPLETE && !row.reasons().isEmpty()
                        || row.directCustomerIds().stream().anyMatch(id->id==null || id<=0 || id==row.rootCustomerId())
                        || row.descendantCustomerIds().stream().anyMatch(id->id==null || id<=0 || id==row.rootCustomerId())
                        || row.withinRewardRange()<0 || row.beyondRewardRange()<0
                        || (long)row.withinRewardRange()+row.beyondRewardRange()!=row.descendantCustomerIds().size()
                        || row.directCustomerIds().size()>row.withinRewardRange()
                        || !new HashSet<>(row.descendantCustomerIds()).containsAll(row.directCustomerIds())
                        || new HashSet<>(row.directCustomerIds()).size()!=row.directCustomerIds().size()
                        || new HashSet<>(row.descendantCustomerIds()).size()!=row.descendantCustomerIds().size()
                        || trees.putIfAbsent(row.rootCustomerId(),row)!=null)
                    throw invalid("SUPPORT_ANALYTICS_INVITATION_INVALID");
            }
        }
        // Descendant finance stays in a separate map and never enters first, attribution, current identities or group money.
        var teamFacts=new TreeMap<>(ownFacts);var extraIds=new TreeSet<Long>();
        for(var tree:trees.values())extraIds.addAll(tree.descendantCustomerIds());
        extraIds.removeAll(financialIds);
        Snapshot teamSnapshot=null;
        if(query.basis()!=Basis.CURRENT_ASSET && !extraIds.isEmpty()) {
            try {teamSnapshot=readPaymentHistory(extraIds,capture);}
            catch(DataAccessException ex) {throw new IllegalStateException("SUPPORT_ANALYTICS_DESCENDANT_SOURCE_READ_FAILED",ex);}
            if(teamSnapshot==null)throw invalid("SUPPORT_ANALYTICS_FINANCIAL_RESPONSE_MISSING");
            validateSnapshotBoundary(teamSnapshot,extraIds);
            for(var f:teamSnapshot.facts()) {
                if(SupportPaymentFacts.validateCanonical(f,teamSnapshot.businessZone())!=null)throw invalid("SUPPORT_ANALYTICS_FINANCIAL_INVALID");
                var prior=teamFacts.putIfAbsent(f.factId(),f);
                if(prior!=null && !sameFinancial(prior,f))throw invalid("SUPPORT_ANALYTICS_FINANCIAL_CONFLICT");
            }
        }
        SupportDeviceReadFacade.Snapshot stock=null;boolean deviceFailed=false;
        try {stock=roots.isEmpty()?new SupportDeviceReadFacade.Snapshot(List.of(),List.of(),null)
            :compiled!=null?cachedDevices(compiled,roots):devices.readCurrent(List.copyOf(roots));}
        catch(DataAccessException ex) {deviceFailed=true;}
        if(!deviceFailed) {
            if(stock==null)throw invalid("SUPPORT_ANALYTICS_DEVICE_RESPONSE_MISSING");
            var observedRoots=new TreeSet<>(roots);
            if(compiled!=null) {
                var known=compiled.customers().get("HISTORY:*").stream().map(Customer::customerId).collect(java.util.stream.Collectors.toSet());
                observedRoots.retainAll(known);
                capture.unobservedSubjects=!observedRoots.equals(roots);
            }
            validateDevices(stock,observedRoots);
        }
        var activity=readActivity(scope,roots,currentFailed,capture);
        var roster=capture!=null && capture.singleCustomer?new RosterRead(List.of(),List.of(),Status.UNAVAILABLE,false):readRoster(scope,capture);
        if(capture!=null){capture.trees=Map.copyOf(trees);capture.teamSnapshot=teamSnapshot;capture.teamFacts=Map.copyOf(teamFacts);
            capture.stock=stock;capture.deviceFailed=deviceFailed;capture.activityWindow=activity.window();capture.activities=Map.copyOf(activity.customers());
            capture.accounts=List.copyOf(roster.accounts());capture.rosterStatus=roster.status();}
        if (capture!=null && capture.internalSampling) return new Enrichment(base,null,null,List.of());
        if(scope.mode()==ReadMode.MANAGED && roster.status()==Status.AVAILABLE
                && current.values().stream().anyMatch(r->roster.groups().stream().noneMatch(g->Objects.equals(g.id(),r.currentGroupId()))))
            throw invalid("SUPPORT_ANALYTICS_CURRENT_OWNER_INVALID");
        var customers=new ArrayList<Customer>();
        // Index only this request's authorized roots. The current assignment still comes from the live read.
        var metricsById=new HashMap<Long,CustomerMetrics>();
        if(compiled!=null) {
            String view=(query.basis()==Basis.CURRENT_ASSET?"ASSET:":"HISTORY:")+(query.currency()==null?"*":query.currency());
            for(var cached:compiled.customers().getOrDefault(view,List.of())) {
                if(current.containsKey(cached.customerId()))metricsById.putIfAbsent(cached.customerId(),cached.metrics());
            }
        }
        for(var old:base) {
            long root=old.customerId();var row=current.get(root);var tree=trees.get(root);
            if(compiled!=null) {
                var metrics=metricsById.get(root);
                if(metrics==null)capture.unobservedSubjects=true;
                customers.add(new Customer(root,old.category(),old.placement(),old.handoverRequired(),old.first(),new CurrentOwner(row.ownerAgentId(),row.currentGroupId()),metrics==null?unavailableCustomerMetrics():metrics));
                continue;
            }
            var money=lifetime(ownFacts.values(),Set.of(root),query.currency(),snapshot,currentFailed,query.basis()==Basis.CURRENT_ASSET);
            Status lifetimeStatus=query.basis()==Basis.CURRENT_ASSET?Status.UNAVAILABLE:money.stream().anyMatch(c->c.deposits().status()==Status.FAILED || c.purchases().status()==Status.FAILED)?Status.FAILED:
                !money.isEmpty() && money.stream().allMatch(c->c.deposits().status()==Status.AVAILABLE && c.purchases().status()==Status.AVAILABLE)?Status.AVAILABLE:
                money.stream().anyMatch(c->c.deposits().status()==Status.PARTIAL || c.purchases().status()==Status.PARTIAL || c.deposits().status()==Status.AVAILABLE || c.purchases().status()==Status.AVAILABLE)?Status.PARTIAL:Status.UNKNOWN;
            var metric=new CustomerMetrics(Basis.CURRENT_CUSTOMER_HISTORY,lifetimeStatus,money,
                invitationSummary(tree,query,teamFacts.values(),snapshot,teamSnapshot,financialIds),
                deviceSummary(stock,Set.of(root),ownFacts.values(),snapshot,false),activity.customers().get(root));
            customers.add(new Customer(root,old.category(),old.placement(),old.handoverRequired(),old.first(),
                new CurrentOwner(row.ownerAgentId(),row.currentGroupId()),metric));
        }
        var aggregate=currentMetrics(query,customers,ownFacts.values(),snapshot,stock,activity,currentFailed);
        var groups=new ArrayList<GroupAggregate>();
        for(var group:roster.groups()) {
            var groupCustomers=customers.stream().filter(c->Objects.equals(c.owner().groupId(),group.id())).toList();
            var groupRows=current.values().stream().filter(c->Objects.equals(c.currentGroupId(),group.id())).toList();
            var groupScope=new ReadScope(scope.actorId(),scope.mode(),group.id(),scope.requestedAgentId());
            FinancialSummary period=query.basis()==Basis.PERIOD_EVENT?
                groupPeriod(query,group.id(),ownFacts.values(),selected,selectedFirst,confirmedFirst,snapshot,saved,attribution,periodGap):
                new FinancialSummary(Status.UNAVAILABLE,List.of(),unavailableCount(),List.of(),List.of("PERIOD_EVENT_NOT_REQUESTED"));
            groups.add(new GroupAggregate(group.id(),currentScope(groupScope,groupRows,currentFailed),
                currentMetrics(query,groupCustomers,ownFacts.values(),snapshot,stock,activity,currentFailed),period,
                personnel(roster,group.id(),scope)));
        }
        return new Enrichment(customers,aggregate,personnel(roster,scope.requestedGroupId(),scope),groups);
    }

    private Snapshot readPaymentHistory(Collection<Long> ids,QueryCapture capture) {
        return capture==null || capture.sampledFacts==null?finance.readHistory(List.copyOf(ids)):capture.sampledFacts.payments(ids);
    }
    private static SupportDeviceReadFacade.Snapshot cachedDevices(SupportAnalyticsCompiledFacts compiled,Set<Long> ids) {
        var all=compiled.devices();
        return new SupportDeviceReadFacade.Snapshot(all.devices().stream().filter(d->ids.contains(d.customerId())).toList(),
            all.unknownHoldingDevices().stream().filter(d->ids.contains(d.customerId())).toList(),all.evaluatedDbAt());
    }
    private static NetRead mergeCompiledNet(QueryCapture c) {
        var customers=new HashMap<Long,NetCustomer>();var origins=new HashMap<String,ContributionOrigin>();var attributions=new HashMap<String,AttributionRow>();var gaps=new HashSet<Long>();boolean structureGap=false;
        for(long id:c.financialIds) {
            var read=c.sampledFacts.compiled().verifiedNet().get(id);
            if(read==null)read=NetRead.unknown(Set.of(id));
            customers.putAll(read.customers());gaps.addAll(read.gaps());structureGap|=read.structureGap();attributions.putAll(read.attributions());
            for(var origin:read.origins().entrySet())if(origins.putIfAbsent(origin.getKey(),origin.getValue())!=null)return NetRead.unknown(c.financialIds);
        }
        return new NetRead(c.net,Map.copyOf(customers),Map.copyOf(origins),Map.copyOf(attributions),Set.copyOf(gaps),structureGap);
    }

    /** The sampler owns the RR transaction. This system-only source path never installs an Authentication. */
    SupportAnalyticsFactSnapshot compileForCache(SupportAnalyticsFactSnapshot raw) {
        return compileForCache(raw,null,Set.copyOf(raw.subjects()));
    }
    SupportAnalyticsFactSnapshot compileForCache(SupportAnalyticsFactSnapshot raw,SupportAnalyticsCompiledFacts prior,
                                                 Set<Long> changed) {
        // Type-only identity for pure projection: internalSampling routes every source read to FactMapper.
        // No Authentication is installed, and this identity is never serialized into a generation or HTTP version.
        var scope=new ReadScope(9_007_199_254_740_991L,ReadMode.ALL,null,null);
        var query=new Query(ReadMode.ALL,null,null,Basis.PERIOD_EVENT,LocalDateTime.of(1000,1,1,0,0),LocalDateTime.of(9999,1,1,0,0),SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId(),null);
        var c=new QueryCapture();c.internalSampling=true;c.singleCustomer=true;c.sampledFacts=raw;
        var result=evaluate(query,scope,c);
        if(raw.contributions().customers().stream().anyMatch(r->r.reasons().contains("READ_FAILED")))
            throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_NET_READ_FAILED");
        if(c.currentFailed || c.eventFailed || c.attributionFailed || c.deviceFailed || c.activityWindow.status()==Status.FAILED
            || raw.payments().issues().stream().anyMatch(i->i.reason().contains("READ_FAILED")))
            throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_COMPUTATION_FAILED");
        // Index this capture only. Each customer still has an independent proof and gap status.
        var paymentsByCustomer=raw.payments().facts().stream().collect(Collectors.groupingBy(
            Fact::customerId,Collectors.toMap(Fact::factId,f->f)));
        var customers=raw.contributions().customers().stream().collect(Collectors.toMap(NetCustomer::customerId,row->row));
        var origins=raw.contributions().origins().stream().collect(Collectors.groupingBy(ContributionOrigin::customerId));
        var changes=raw.contributions().changes().stream().collect(Collectors.groupingBy(ContributionChange::originCustomerId));
        var attributions=c.validAttributions.entrySet().stream().collect(Collectors.groupingBy(
            entry->entry.getValue().customerId(),Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue)));
        var originIds=raw.contributions().origins().stream().map(ContributionOrigin::paymentFactId)
            .filter(Objects::nonNull).collect(Collectors.toSet());
        // The sampler's ALL scope admits the same attributions for every root. Keep duplicate proofs for validation.
        var proofs=raw.proofs(originIds,scope,Set.of(),Set.of()).stream().collect(Collectors.groupingBy(AttributionProof::factId));
        var perRootNet=new TreeMap<Long,NetRead>();
        for(long id:raw.subjects()) {
            var previous=prior==null?null:prior.verifiedNet().get(id);
            if (previous!=null && !changed.contains(id) && !previous.structureGap()) {
                perRootNet.put(id,previous);
                continue;
            }
            var proof=new QueryCapture();proof.financialIds=Set.of(id);
            proof.snapshot=raw.payments(); // NetRead.observe reads only the shared business zone from this snapshot.
            proof.facts=paymentsByCustomer.getOrDefault(id,Map.of());
            proof.net=new NetSnapshot(List.of(customers.get(id)),origins.getOrDefault(id,List.of()),changes.getOrDefault(id,List.of()));
            proof.validAttributions=attributions.getOrDefault(id,Map.of());
            proof.netAttributionProofs=proof.net.origins().stream().map(ContributionOrigin::paymentFactId)
                .filter(Objects::nonNull).filter(proof.facts::containsKey).distinct().sorted()
                .flatMap(key->proofs.getOrDefault(key,List.of()).stream()).toList();
            perRootNet.put(id,NetRead.observe(proof,raw.asOf()));
        }
        var currentFacts=c.facts.values().stream().collect(Collectors.groupingBy(Fact::customerId));
        var coverageByCustomer=c.snapshot==null ? Map.<Long,List<SupportPaymentFacts.CustomerCoverage>>of()
                : c.snapshot.customerCoverage().stream().collect(Collectors.groupingBy(SupportPaymentFacts.CustomerCoverage::customerId));
        var held=c.stock.devices().stream().collect(Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var unknown=c.stock.unknownHoldingDevices().stream().collect(Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var priorHeld=prior==null?Map.of():prior.devices().devices().stream()
                .collect(Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var priorUnknown=prior==null?Map.of():prior.devices().unknownHoldingDevices().stream()
                .collect(Collectors.groupingBy(SupportDeviceReadFacade.DeviceEvidence::customerId));
        var priorDevices=new HashMap<Long,DeviceSummary>();
        if (prior!=null) prior.customers().get("HISTORY:*").forEach(row->priorDevices.put(row.customerId(),row.metrics().devices()));
        var devicesById=new HashMap<Long,DeviceSummary>();
        var recalculate=new HashSet<>(changed);
        for (var customer:result.currentCustomers()) {
            long id=customer.customerId();
            var before=priorDevices.get(id);
            if (before!=null && !changed.contains(id) && Objects.equals(held.get(id),priorHeld.get(id))
                    && Objects.equals(unknown.get(id),priorUnknown.get(id))) {
                devicesById.put(id,new DeviceSummary(before.held(),before.unknownHolding(),before.partitions(),
                        c.stock.evaluatedDbAt(),before.status(),before.reasons()));
            } else {
                var stock=new SupportDeviceReadFacade.Snapshot(held.getOrDefault(id,List.of()),unknown.getOrDefault(id,List.of()),
                        c.stock.evaluatedDbAt());
                devicesById.put(id,deviceSummary(stock,Set.of(id),currentFacts.getOrDefault(id,List.of()),c.snapshot,false));
            }
            var tree=c.trees.get(id);
            if (prior==null || !Objects.equals(tree,prior.invitations().get(id))
                    || tree!=null && tree.descendantCustomerIds().stream().anyMatch(changed::contains)
                    || perRootNet.get(id)!=prior.verifiedNet().get(id)) recalculate.add(id);
        }
        var views=new TreeMap<String,List<Customer>>();
        for(String currency:List.of("*","USDT","UVT"))for(boolean asset:List.of(false,true)) {
            var q=new Query(ReadMode.ALL,null,null,asset?Basis.CURRENT_ASSET:Basis.CURRENT_CUSTOMER_HISTORY,null,null,SupportAnalyticsQueryRequest.BUSINESS_ZONE.getId(),currency.equals("*")?null:currency);
            String view=(asset?"ASSET:":"HISTORY:")+currency;
            var previous=new HashMap<Long,CustomerMetrics>();
            if (prior!=null) for (var row:prior.customers().get(view))
                if (!recalculate.contains(row.customerId())) previous.put(row.customerId(),row.metrics());
            views.put(view,result.currentCustomers().stream().map(old->{
                long id=old.customerId();
                var row=c.current.get(id);
                var cached=previous.get(id);
                var metrics=cached==null ? compileMetrics(old,q,c,perRootNet.get(id),currentFacts.getOrDefault(id,List.of()),devicesById.get(id),coverageByCustomer)
                        : new CustomerMetrics(cached.lifetimeBasis(),cached.lifetimeStatus(),cached.lifetime(),
                                cached.invitations(),devicesById.get(id),c.activities.get(id));
                return new Customer(id,old.category(),old.placement(),old.handoverRequired(),
                        asset?new FirstSelection(null,Status.UNKNOWN,List.of("HISTORY_NOT_REQUESTED")):old.first(),
                        new CurrentOwner(row.ownerAgentId(),row.currentGroupId()),metrics);
            }).toList());
        }
        var roots=c.current.keySet();var rules=factMapper.queryRules();
        if(rules==null)throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_RULES_NOT_READY");
        var profiles=factMapper.rootDisplayRows(roots);var tags=factMapper.customerTagRows(roots);
        var wallet=funds.readCurrent(roots);
        if(wallet.wallets().state()==ReadState.FAILED || wallet.withdrawals().state()==ReadState.FAILED)
            throw new ffdd.opsconsole.shared.exception.BizException(503,"SUPPORT_ANALYTICS_COMPUTATION_FAILED");
        List<SupportAnalyticsMapper.ActivityIdentityRow> identities=List.of();List<SupportAnalyticsMapper.TaskRow> tasks=List.of();List<SupportAnalyticsMapper.PendingReplyRow> pending=List.of();
        if(c.activityCoverage!=null && c.activityCoverage.observedThroughAt()!=null && c.activityCoverage.coverageStartAt()!=null) {
            var w=c.activityCoverage.observedThroughAt();
            if(c.activityWindow.fromInclusive()!=null)identities=factMapper.activityIdentityRows(roots,w);
            var parameters=new HashMap<String,Object>();
            parameters.put("ids",c.current.values().stream().filter(r->"BOUND".equals(r.category())).map(SupportAnalyticsMapper.CurrentCustomer::customerId).toList());
            parameters.put("evaluatedAt",w);parameters.put("coverageStartAt",c.activityCoverage.coverageStartAt());
            parameters.put("dormantCutoff",rules.dormantDays()==null?null:w.minusDays(rules.dormantDays()));
            parameters.put("windowCutoff",c.activityWindow.fromInclusive());parameters.put("maintenanceDays",rules.maintenanceDays());
            parameters.put("customerId",null);parameters.put("evaluatedDbAt",c.activityCoverage.evaluatedDbAt());
            tasks=factMapper.taskRows(parameters);pending=factMapper.pendingReplyRows((Collection<Long>)parameters.get("ids"));
        }
        var compiled=new SupportAnalyticsCompiledFacts(views,c.stock,c.trees,c.activityWindow,c.activityCoverage,c.activities,perRootNet,
            profiles,tags,wallet,rules,identities,tasks,pending);
        return new SupportAnalyticsFactSnapshot(raw.asOf(),raw.subjects(),raw.payments(),raw.contributions(),raw.attributions(),raw.proofs(),0L,compiled);
    }
    private static CustomerMetrics compileMetrics(Customer old,Query q,QueryCapture c,NetRead net,List<Fact> ownFacts,DeviceSummary stock,
            Map<Long,List<SupportPaymentFacts.CustomerCoverage>> coverageByCustomer) {
        boolean asset=q.basis()==Basis.CURRENT_ASSET;
        // Only lifetime coverage is local to this customer. Keep global and per-customer issues for the same checks.
        var proof=asset || c.snapshot==null ? null : new Snapshot(ownFacts,c.snapshot.issues(),c.snapshot.coverage(),
                c.snapshot.businessZone(),c.snapshot.evaluatedAt(),List.of(),coverageByCustomer.getOrDefault(old.customerId(),List.of()));
        var money=lifetime(ownFacts,Set.of(old.customerId()),q.currency(),proof,false,asset);
        Status state=asset?Status.UNAVAILABLE:money.stream().anyMatch(x->x.deposits().status()==Status.FAILED||x.purchases().status()==Status.FAILED)?Status.FAILED:
            !money.isEmpty()&&money.stream().allMatch(x->x.deposits().status()==Status.AVAILABLE&&x.purchases().status()==Status.AVAILABLE)?Status.AVAILABLE:
            money.stream().anyMatch(x->Set.of(Status.AVAILABLE,Status.PARTIAL).contains(x.deposits().status())||Set.of(Status.AVAILABLE,Status.PARTIAL).contains(x.purchases().status()))?Status.PARTIAL:Status.UNKNOWN;
        if(!asset)money=withNet(money,Set.of(old.customerId()),q,net);
        return new CustomerMetrics(Basis.CURRENT_CUSTOMER_HISTORY,state,money,
            invitationSummary(c.trees.get(old.customerId()),q,c.teamFacts.values(),c.snapshot,c.teamSnapshot,c.financialIds),
            stock,c.activities.get(old.customerId()));
    }
    private static Instant evaluatedAt(QueryCapture capture,Snapshot snapshot) {
        return capture!=null && capture.sampledFacts!=null?capture.sampledFacts.asOf():snapshot==null?Instant.now():snapshot.evaluatedAt();
    }

    private static void validateCurrentOwner(SupportAnalyticsMapper.CurrentCustomer row,ReadScope scope) {
        boolean bound="BOUND".equals(row.category()),grouped=Set.of("GROUPED","GROUP_QUEUE").contains(row.placement());
        if(row.ownerAgentId()!=null && (!bound || row.ownerAgentId()<=0)
                || row.currentGroupId()!=null && (!grouped || row.currentGroupId()<=0)
                || bound && row.ownerAgentId()==null || grouped && row.currentGroupId()==null
                || scope.mode()==ReadMode.PERSONAL && (!bound || !scope.actorId().equals(row.ownerAgentId()))
                || scope.mode()==ReadMode.MANAGED && !grouped
                || scope.requestedGroupId()!=null && !scope.requestedGroupId().equals(row.currentGroupId())
                || scope.requestedAgentId()!=null && !scope.requestedAgentId().equals(row.ownerAgentId()))
            throw invalid("SUPPORT_ANALYTICS_CURRENT_OWNER_INVALID");
    }
    static void validateSnapshotBoundary(Snapshot snapshot,Set<Long> ids) {
        if(snapshot==null)return;
        try {ZoneId.of(snapshot.businessZone());}catch(RuntimeException ex){throw invalid("SUPPORT_ANALYTICS_FINANCIAL_INVALID");}
        if(snapshot.evaluatedAt()==null || snapshot.facts().stream().anyMatch(f->f==null || !ids.contains(f.customerId()))
                || snapshot.firstHistory().stream().anyMatch(h->h==null || !ids.contains(h.customerId()) || h.status()==null)
                || snapshot.issues().stream().anyMatch(i->i==null || i.customerId()!=null && !ids.contains(i.customerId())))
            throw invalid("SUPPORT_ANALYTICS_FINANCIAL_SCOPE_INVALID");
        validateCustomerCoverage(snapshot,ids);
    }
    private static void validateCustomerCoverage(Snapshot snapshot,Set<Long> ids) {
        if(snapshot==null)return;
        var seen=new HashSet<String>();
        for(var row:snapshot.customerCoverage()) {
            if(row==null || !ids.contains(row.customerId()))throw invalid("SUPPORT_ANALYTICS_FINANCIAL_SCOPE_INVALID");
            if(row.customerId()<=0 || row.source()==null || row.historyStatus()==null || row.refundStatus()==null
                || row.historicalEnvironmentStatus()==null || row.reasons().stream().anyMatch(r->r==null || r.isBlank())
                || !seen.add(row.customerId()+":"+row.source()))throw invalid("SUPPORT_ANALYTICS_FINANCIAL_COVERAGE_INVALID");
        }
    }
    private static List<CustomerCurrencyTotals> lifetime(Collection<Fact> facts,Set<Long> roots,String selectedCurrency,
            Snapshot snapshot,boolean failed,boolean notRequested) {
        var own=facts.stream().filter(f->roots.contains(f.customerId())).toList();
        var currencies=new TreeSet<String>();
        if(selectedCurrency!=null)currencies.add(selectedCurrency);else own.forEach(f->currencies.add(f.currency()));
        var result=new ArrayList<CustomerCurrencyTotals>();
        for(String currency:currencies)result.add(new CustomerCurrencyTotals(currency,
            lifetimeMoney(own,snapshot,Kind.DEPOSIT,currency,roots,failed,notRequested),
            lifetimeMoney(own,snapshot,Kind.DEVICE_PURCHASE,currency,roots,failed,notRequested)));
        return result;
    }
    private static Money lifetimeMoney(List<Fact> facts,Snapshot snapshot,Kind kind,String currency,Set<Long> subjects,boolean failed,boolean notRequested) {
        if(notRequested)return new Money(null,null,null,null,null,Status.UNAVAILABLE,List.of("HISTORY_NOT_REQUESTED"));
        return money(facts,snapshot,kind,currency,failed,false,subjects);
    }
    private static InvitationSummary invitationSummary(SupportInvitationReadFacade.Invitation tree,Query query,Collection<Fact> facts,
            Snapshot rootSnapshot,Snapshot extraSnapshot,Set<Long> rootFinancialIds) {
        if(tree==null)return new InvitationSummary(new Count(null,null,Status.UNKNOWN),new Count(null,null,Status.UNKNOWN),
                new Count(null,null,Status.UNKNOWN),new Count(null,null,Status.UNKNOWN),List.of(),Status.UNKNOWN,List.of("INVITATION_SOURCE_UNVERIFIED"));
        Status state=switch(tree.completeness()){case COMPLETE->Status.AVAILABLE;case PARTIAL->Status.PARTIAL;case UNKNOWN->Status.UNKNOWN;case FAILED->Status.FAILED;};
        var descendants=new HashSet<>(tree.descendantCustomerIds());
        var rows=descendants.isEmpty()?List.<Fact>of():facts.stream().filter(f->descendants.contains(f.customerId()) && f.kind()==Kind.DEPOSIT).toList();
        var currencies=new TreeSet<String>();if(query.currency()!=null)currencies.add(query.currency());else rows.forEach(f->currencies.add(f.currency()));
        var totals=new ArrayList<InvitationCurrencyTotal>();
        var proofs=new ArrayList<SupportPaymentFacts.CustomerCoverage>();var issues=new ArrayList<SupportPaymentFacts.Issue>();
        var coverage=new ArrayList<SupportPaymentFacts.Coverage>();
        for(var source:Arrays.asList(rootSnapshot,extraSnapshot))if(source!=null && !descendants.isEmpty() && query.basis()!=Basis.CURRENT_ASSET) {
            var subjects=descendants.stream().filter(id->source==rootSnapshot?rootFinancialIds.contains(id):!rootFinancialIds.contains(id)).collect(java.util.stream.Collectors.toSet());
            proofs.addAll(source.customerCoverage().stream().filter(c->descendants.contains(c.customerId())).toList());
            for(var issue:source.issues()) {
                if(issue.customerId()==null)for(long id:subjects)issues.add(new SupportPaymentFacts.Issue(issue.source(),issue.sourceId(),issue.reason(),id));
                else if(subjects.contains(issue.customerId()))issues.add(issue);
            }
            coverage.addAll(source.coverage());
        }
        Snapshot proof=rootSnapshot==null && extraSnapshot==null?null:new Snapshot(rows,issues,coverage,query.businessZone(),Instant.now(),List.of(),proofs);
        for(String currency:currencies) {
            Money value=query.basis()==Basis.CURRENT_ASSET?new Money(null,null,null,null,null,Status.UNAVAILABLE,List.of("HISTORY_NOT_REQUESTED")):
                money(rows,proof,Kind.DEPOSIT,currency,state==Status.FAILED,state!=Status.AVAILABLE,descendants);
            boolean extraFailed=extraSnapshot!=null && extraSnapshot.issues().stream().anyMatch(i->"SOURCE_READ_FAILED".equals(i.reason()) && (i.source()==null || family(i.source())==Kind.DEPOSIT)
                && (i.customerId()==null?descendants.stream().anyMatch(id->!rootFinancialIds.contains(id)):descendants.contains(i.customerId())));
            if(extraFailed && value.observedAmount()==null)value=new Money(null,null,null,null,null,Status.FAILED,List.of("SOURCE_READ_FAILED"));
            if(state==Status.UNKNOWN && value.status()!=Status.UNAVAILABLE && value.status()!=Status.FAILED)
                value=new Money(value.observedAmount(),null,value.observedEvents(),null,value.observedCustomers(),Status.UNKNOWN,List.of("INVITATION_SOURCE_UNVERIFIED"));
            totals.add(new InvitationCurrencyTotal(currency,value));
        }
        return new InvitationSummary(invitationCount(tree.directCustomerIds().size(),state),
            invitationCount(tree.withinRewardRange(),state),invitationCount(tree.beyondRewardRange(),state),
            invitationCount(tree.total(),state),totals,state,tree.reasons().stream().map(Enum::name).sorted().toList());
    }
    private static Count invitationCount(long value,Status state) {
        return new Count(state==Status.FAILED?null:value,state==Status.AVAILABLE?value:null,state);
    }
    private static void validateDevices(SupportDeviceReadFacade.Snapshot stock,Set<Long> roots) {
        var all=new ArrayList<>(stock.devices());all.addAll(stock.unknownHoldingDevices());var seen=new HashMap<Long,SupportDeviceReadFacade.DeviceEvidence>();
        for(var device:all) {
            if(device==null || !roots.contains(device.customerId()))throw invalid("SUPPORT_ANALYTICS_DEVICE_SCOPE_INVALID");
            if(device.deviceId()<=0 || device.connectionStatus()==null || device.hashrate()==null || device.hashrate().signum()<0
                    || device.pendingDeactivate()<0 || device.pendingDeactivate()>1)
                throw invalid("SUPPORT_ANALYTICS_DEVICE_INVALID");
            var prior=seen.putIfAbsent(device.deviceId(),device);
            if(prior!=null && !prior.equals(device))throw invalid("SUPPORT_ANALYTICS_DEVICE_CONFLICT");
        }
        var heldIds=new HashSet<Long>();stock.devices().forEach(d->heldIds.add(d.deviceId()));
        if(stock.unknownHoldingDevices().stream().anyMatch(d->heldIds.contains(d.deviceId()))
                || !roots.isEmpty() && stock.evaluatedDbAt()==null)throw invalid("SUPPORT_ANALYTICS_DEVICE_INVALID");
    }
    public static int productionDevice(SupportDeviceReadFacade.DeviceEvidence device) {
        String environment=device.sourceEnvironment();
        if(environment==null || environment.isBlank())return 0;
        if(!"PRODUCTION".equalsIgnoreCase(environment))return -1;
        return device.runId()==null || device.runId().isBlank()?1:0;
    }
    /** Same existing canonical acquisition rule for the internal query adapter and aggregate. */
    public static boolean paidDeviceFact(SupportDeviceReadFacade.DeviceEvidence device,Fact fact,Snapshot snapshot) {
        return !"PROMOTION_GIFT".equalsIgnoreCase(device.sourceChannel())
            && device.sourceOrderNo()!=null && !device.sourceOrderNo().isBlank() && fact.customerId()==device.customerId()
            && fact.kind()==Kind.DEVICE_PURCHASE && Objects.equals(fact.orderNo(),device.sourceOrderNo())
            && snapshot!=null && !proofRejected(snapshot,fact);
    }
    private static DeviceSummary deviceSummary(SupportDeviceReadFacade.Snapshot stock,Set<Long> roots,Collection<Fact> facts,Snapshot snapshot,boolean failed) {
        if(failed || stock==null)return new DeviceSummary(new Count(null,null,Status.FAILED),new Count(null,null,Status.FAILED),List.of(),stock==null?null:stock.evaluatedDbAt(),Status.FAILED,List.of(stock==null?"DEVICE_SOURCE_READ_FAILED":"CURRENT_SOURCE_READ_FAILED"));
        var held=new TreeMap<Long,SupportDeviceReadFacade.DeviceEvidence>();var unknown=new TreeMap<Long,SupportDeviceReadFacade.DeviceEvidence>();
        for(var d:stock.devices())if(roots.contains(d.customerId()) && productionDevice(d)>=0) {
            if(productionDevice(d)==1)held.put(d.deviceId(),d);else unknown.put(d.deviceId(),d);
        }
        for(var d:stock.unknownHoldingDevices())if(roots.contains(d.customerId()) && productionDevice(d)>=0)unknown.put(d.deviceId(),d);
        var partitions=new ArrayList<DevicePartition>();
        for(var state:SupportDeviceReadFacade.ConnectionStatus.values())partitions.add(new DevicePartition("CONNECTION",state.name(),exact(held.values().stream().filter(d->d.connectionStatus()==state).count())));
        // Facts already passed the canonical positive-payment check; history coverage is independent of current acquisition.
        Map<Long,List<Fact>> purchases=held.isEmpty()?Map.of():facts.stream()
                .filter(f->f.kind()==Kind.DEVICE_PURCHASE && roots.contains(f.customerId()))
                .collect(Collectors.groupingBy(Fact::customerId));
        long paid=held.values().stream().filter(d->purchases.getOrDefault(d.customerId(),List.of()).stream()
                .anyMatch(f->paidDeviceFact(d,f,snapshot))).count();
        partitions.add(new DevicePartition("ACQUISITION",Acquisition.PAID_PURCHASE.name(),exact(paid)));
        partitions.add(new DevicePartition("ACQUISITION",Acquisition.UNKNOWN.name(),exact(held.size()-paid)));
        long unknownEnvironment=unknown.values().stream().filter(d->productionDevice(d)==0).count();
        partitions.add(new DevicePartition("ENVIRONMENT","UNKNOWN",exact(unknownEnvironment)));
        Status state=unknown.isEmpty()?Status.AVAILABLE:Status.PARTIAL;
        return new DeviceSummary(new Count((long)held.size(),unknown.isEmpty()?(long)held.size():null,state),exact(unknown.size()),partitions,
            stock.evaluatedDbAt(),state,held.size()>paid?List.of("ACQUISITION_NOT_PROVEN"):List.of());
    }
    private ActivityRead readActivity(ReadScope scope,Set<Long> roots,boolean currentFailed,QueryCapture capture) {
        if(capture!=null&&capture.sampledFacts!=null&&capture.sampledFacts.compiled()!=null){
            var compiled=capture.sampledFacts.compiled();capture.activityCoverage=compiled.activityCoverage();
            var rows=new TreeMap<Long,CustomerActivity>();for(long root:roots)rows.put(root,compiled.activities().getOrDefault(root,new CustomerActivity(null,WindowState.UNKNOWN,Status.UNKNOWN,List.of("SOURCE_SNAPSHOT_SUBJECT_NOT_OBSERVED"))));
            return new ActivityRead(compiled.activityWindow(),rows);
        }
        ActivityWindow window=unavailableWindow();Status state=Status.UNKNOWN;var latest=new HashMap<Long,LocalDateTime>();
        try {
            var coverage=capture!=null&&capture.internalSampling?factMapper.activityCoverage():mapper.activityCoverage(scope);
            var rules=capture!=null&&capture.internalSampling?factMapper.activityRules():mapper.activityRules(scope);
            if(capture!=null)capture.activityCoverage=coverage;
            if(coverage!=null && rules!=null && rules.version()!=null && rules.version()>0 && rules.activityWindowDays()!=null && rules.activityWindowDays()>0
                    && coverage.coverageStartAt()!=null && coverage.observedThroughAt()!=null && coverage.evaluatedDbAt()!=null
                    && !coverage.coverageStartAt().isAfter(coverage.observedThroughAt()) && !coverage.observedThroughAt().isAfter(coverage.evaluatedDbAt())) {
                var from=coverage.observedThroughAt().minusDays(rules.activityWindowDays());
                window=new ActivityWindow(rules.activityWindowDays(),from,coverage.observedThroughAt(),coverage.coverageStartAt(),rules.version(),"INTERACTIVE_LOGIN",
                    coverage.coverageStartAt().isAfter(from)?Status.PARTIAL:Status.AVAILABLE);state=window.status();
                if(!roots.isEmpty()) {
                    var rows=capture!=null&&capture.internalSampling?factMapper.activityEvents(List.copyOf(roots),coverage.observedThroughAt()):mapper.activityEvents(scope,List.copyOf(roots),coverage.observedThroughAt());
                    if(rows==null)throw invalid("SUPPORT_ANALYTICS_ACTIVITY_INVALID");
                    for(var row:rows) {
                        if(row==null || !roots.contains(row.customerId()))throw invalid("SUPPORT_ANALYTICS_ACTIVITY_SCOPE_INVALID");
                        if(row.lastEffectiveAt()==null || row.lastEffectiveAt().isAfter(coverage.observedThroughAt())
                                || latest.putIfAbsent(row.customerId(),row.lastEffectiveAt())!=null)throw invalid("SUPPORT_ANALYTICS_ACTIVITY_INVALID");
                    }
                }
            } else if(rules!=null)window=new ActivityWindow(rules.activityWindowDays(),null,coverage==null?null:coverage.observedThroughAt(),
                coverage==null?null:coverage.coverageStartAt(),rules.version(),"INTERACTIVE_LOGIN",Status.UNKNOWN);
        }catch(DataAccessException ex){state=Status.FAILED;window=new ActivityWindow(null,null,null,null,null,"INTERACTIVE_LOGIN",state);}
        var rows=new TreeMap<Long,CustomerActivity>();
        for(long root:roots) {
            LocalDateTime at=latest.get(root);WindowState classification=window.fromInclusive()==null?WindowState.UNKNOWN:
                at!=null && !at.isBefore(window.fromInclusive())?WindowState.ACTIVE:window.status()==Status.AVAILABLE?WindowState.INACTIVE:WindowState.UNKNOWN;
            Status status=currentFailed || state==Status.FAILED?Status.FAILED:classification==WindowState.UNKNOWN?Status.UNKNOWN:Status.AVAILABLE;
            rows.put(root,new CustomerActivity(at,classification,status,status==Status.AVAILABLE?List.of():List.of(status==Status.FAILED?"ACTIVITY_SOURCE_READ_FAILED":"ACTIVITY_COVERAGE_UNVERIFIED")));
        }
        return new ActivityRead(window,rows);
    }
    private static ActivitySummary activitySummary(List<Customer> customers,ActivityWindow window,boolean failed) {
        if(failed)return new ActivitySummary(new Count(null,null,Status.FAILED),new Count(null,null,Status.FAILED),new Count(null,null,Status.FAILED),window,Status.FAILED,List.of("CURRENT_SOURCE_READ_FAILED"));
        long active=customers.stream().filter(c->c.metrics().activity().state()==WindowState.ACTIVE).count();
        long inactive=customers.stream().filter(c->c.metrics().activity().state()==WindowState.INACTIVE).count();
        long unknown=customers.size()-active-inactive;
        boolean sourceFailed=window.status()==Status.FAILED;
        boolean coverageIncomplete=window.status()!=Status.AVAILABLE;
        Status status=sourceFailed?Status.FAILED:unknown>0 || coverageIncomplete?Status.PARTIAL:Status.AVAILABLE;
        var partitions=new ArrayList<ActivityPartition>();
        for(var category:Category.values()) {
            var rows=customers.stream().filter(c->c.category()==category).toList();
            long categoryActive=rows.stream().filter(c->c.metrics().activity().state()==WindowState.ACTIVE).count();
            long categoryInactive=rows.stream().filter(c->c.metrics().activity().state()==WindowState.INACTIVE).count();
            long categoryUnknown=rows.size()-categoryActive-categoryInactive;
            Status categoryStatus=sourceFailed?Status.FAILED:categoryUnknown>0 || coverageIncomplete?Status.PARTIAL:Status.AVAILABLE;
            partitions.add(new ActivityPartition(category,new Count(sourceFailed?null:categoryActive,categoryStatus==Status.AVAILABLE?categoryActive:null,categoryStatus),
                new Count(sourceFailed?null:categoryInactive,categoryStatus==Status.AVAILABLE?categoryInactive:null,categoryStatus),sourceFailed?new Count(null,null,Status.FAILED):exact(categoryUnknown)));
        }
        return new ActivitySummary(new Count(sourceFailed?null:active,status==Status.AVAILABLE?active:null,status),
            new Count(sourceFailed?null:inactive,status==Status.AVAILABLE?inactive:null,status),sourceFailed?new Count(null,null,Status.FAILED):exact(unknown),
            window,status,status==Status.AVAILABLE?List.of():List.of(sourceFailed?"ACTIVITY_SOURCE_READ_FAILED":"ACTIVITY_COVERAGE_UNVERIFIED"),partitions);
    }
    private static CurrentMetrics currentMetrics(Query query,List<Customer> customers,Collection<Fact> facts,Snapshot snapshot,
            SupportDeviceReadFacade.Snapshot stock,ActivityRead activity,boolean failed) {
        var roots=new TreeSet<Long>();customers.forEach(c->roots.add(c.customerId()));
        boolean asset=query.basis()==Basis.CURRENT_ASSET;
        Count confirmed=asset?unavailableCount():failed?new Count(null,null,Status.FAILED):exact(customers.stream().filter(c->c.first().state()==FirstState.CONFIRMED).count());
        Count none=asset?unavailableCount():failed?new Count(null,null,Status.FAILED):exact(customers.stream().filter(c->c.first().state()==FirstState.NONE).count());
        Count unknown=asset?unavailableCount():failed?new Count(null,null,Status.FAILED):exact(customers.stream().filter(c->c.first().state()==FirstState.UNKNOWN).count());
        var stockSummary=deviceSummary(stock,roots,facts,snapshot,failed);var activitySummary=activitySummary(customers,activity.window(),failed);
        if(customers.stream().anyMatch(c->c.metrics().devices().status()==Status.UNAVAILABLE))
            stockSummary=new DeviceSummary(new Count(stockSummary.held().observedValue(),null,Status.UNKNOWN),new Count(null,null,Status.UNKNOWN),List.of(),stockSummary.evaluatedDbAt(),Status.UNKNOWN,List.of("SOURCE_SNAPSHOT_SUBJECT_NOT_OBSERVED"));
        return new CurrentMetrics(Basis.CURRENT_CUSTOMER_HISTORY,failed?Status.FAILED:asset && stockSummary.status()==Status.AVAILABLE && activitySummary.status()==Status.AVAILABLE?Status.AVAILABLE:Status.PARTIAL,
            lifetime(facts,roots,query.currency(),snapshot,failed,asset),confirmed,none,unknown,stockSummary,activitySummary);
    }
    private static FinancialSummary groupPeriod(Query query,long group,Collection<Fact> historyFacts,List<Fact> selected,List<Fact> first,List<Fact> confirmed,
            Snapshot snapshot,Map<String,AttributionRow> saved,Map<String,Attribution> attribution,boolean gap) {
        var rows=selected.stream().filter(f->saved.containsKey(f.factId()) && "KNOWN".equals(saved.get(f.factId()).groupStatus()) && Objects.equals(saved.get(f.factId()).groupId(),group)).toList();
        var firstRows=first.stream().filter(rows::contains).toList();var confirmedRows=confirmed.stream().filter(rows::contains).toList();
        var currencies=new TreeSet<String>();if(query.currency()!=null)currencies.add(query.currency());else rows.forEach(f->currencies.add(f.currency()));
        var totals=new ArrayList<CurrencyTotals>();var firstTotals=new ArrayList<FirstCurrencyTotals>();
        var readyCustomers=snapshot==null?Set.<Long>of():snapshot.firstHistory().stream()
            .filter(h->h.status()==SupportPaymentFacts.Status.READY).map(SupportPaymentFacts.FirstHistory::customerId).collect(java.util.stream.Collectors.toSet());
        boolean hasHistory=historyFacts.stream().anyMatch(f->readyCustomers.contains(f.customerId()) && saved.containsKey(f.factId())
            && "KNOWN".equals(saved.get(f.factId()).groupStatus()) && Objects.equals(saved.get(f.factId()).groupId(),group));
        Status status=snapshot==null || gap && rows.isEmpty()?Status.UNKNOWN:Status.PARTIAL;
        Status firstState=hasHistory?Status.PARTIAL:Status.UNKNOWN;
        var subjects=historyFacts.stream().filter(f->saved.containsKey(f.factId()) && "KNOWN".equals(saved.get(f.factId()).groupStatus())
            && Objects.equals(saved.get(f.factId()).groupId(),group)).map(Fact::customerId).collect(java.util.stream.Collectors.toSet());
        boolean groupGap=gap || historyFacts.stream().anyMatch(f->!saved.containsKey(f.factId()) || "UNKNOWN".equals(saved.get(f.factId()).groupStatus()));
        for(String currency:currencies) {
            totals.add(new CurrencyTotals(currency,money(rows,snapshot,Kind.DEPOSIT,currency,false,groupGap,subjects),money(rows,snapshot,Kind.DEVICE_PURCHASE,currency,false,groupGap,subjects),
                money(rows,snapshot,Kind.DEVICE_PURCHASE_REFUND,currency,false,groupGap,subjects),new Money(null,null,null,null,null,Status.UNKNOWN,List.of("COMPLETE_NET_NOT_PROVEN"))));
            firstTotals.add(new FirstCurrencyTotals(currency,firstMoney(firstRows,confirmedRows,Kind.DEPOSIT,currency,firstState,hasHistory),firstMoney(firstRows,confirmedRows,Kind.DEVICE_PURCHASE,currency,firstState,hasHistory)));
        }
        return new FinancialSummary(status,totals,new Count((long)firstRows.size(),hasHistory?(long)confirmedRows.size():null,firstState),partitions(rows,attribution),
            List.of("COMPLETE_HISTORY_NOT_PROVEN"),firstTotals);
    }
    private static Count coveredCount(long value,boolean incomplete) {return new Count(value,incomplete?null:value,incomplete?Status.PARTIAL:Status.AVAILABLE);}
    private static Count exact(long value) {return new Count(value,value,Status.AVAILABLE);}

    private RosterRead readRoster(ReadScope scope,QueryCapture capture) {
        if(scope.mode()==ReadMode.PERSONAL)return new RosterRead(List.of(),List.of(),Status.UNAVAILABLE,false);
        boolean directory=scope.mode()==ReadMode.MANAGED || (capture==null?SupportOwnershipService.hasAuthority("platform_a1_read"):capture.supervisorDirectory);
        var groups=new TreeMap<Long,SupportAnalyticsMapper.GroupRow>();var raw=new TreeMap<Long,List<SupportAnalyticsMapper.RosterRow>>();
        try {
            var rows=mapper.scopedGroupRows(scope);
            if(rows==null)throw invalid("SUPPORT_ANALYTICS_GROUP_INVALID");
            for(var g:rows) {
                if(g==null || g.id()==null || g.id()<=0 || g.supervisorAdminId()==null || g.supervisorAdminId()<=0
                        || g.status()==null || !Set.of("ENABLED","DISABLED","ARCHIVED").contains(g.status()) || g.ownerVerified()==null || g.ownerVerified()<0 || g.ownerVerified()>1
                        || scope.mode()==ReadMode.MANAGED && (!scope.actorId().equals(g.supervisorAdminId()) || g.ownerVerified()!=1)
                        || scope.requestedGroupId()!=null && !scope.requestedGroupId().equals(g.id()))throw invalid("SUPPORT_ANALYTICS_GROUP_SCOPE_INVALID");
                if(groups.putIfAbsent(g.id(),g)!=null)throw invalid("SUPPORT_ANALYTICS_GROUP_CONFLICT");
            }
            addRosterRows(raw,mapper.serviceAccountRows(scope),"SERVICE",scope,groups.keySet());
            if(directory)addRosterRows(raw,mapper.supervisorAccountRows(scope),"SUPERVISOR",scope,groups.keySet());
        }catch(DataAccessException ex){return new RosterRead(List.of(),List.copyOf(groups.values()),Status.FAILED,directory);}
        var accounts=new ArrayList<AccountRow>();
        for(var entry:raw.entrySet())accounts.add(account(entry.getKey(),entry.getValue(),groups));
        return new RosterRead(accounts,List.copyOf(groups.values()),Status.AVAILABLE,directory);
    }
    private static void addRosterRows(Map<Long,List<SupportAnalyticsMapper.RosterRow>> raw,List<SupportAnalyticsMapper.RosterRow> rows,
            String kind,ReadScope scope,Set<Long> groups) {
        if(rows==null)throw invalid("SUPPORT_ANALYTICS_PERSONNEL_INVALID");
        for(var row:rows) {
            if(row==null || row.accountId()==null || row.accountId()<=0 || row.accountStatus()==null || row.evaluatedDbAt()==null
                    || row.compatibleRole()==null || row.compatibleRole()<0 || row.compatibleRole()>1
                    || row.profileEnabled()!=null && row.profileEnabled()!=0 && row.profileEnabled()!=1
                    || row.profileDeleted()!=null && row.profileDeleted()!=0 && row.profileDeleted()!=1
                    || row.qualificationId()!=null && (row.qualificationId()<=0 || !kind.equals(row.qualificationKind())
                        || row.qualificationState()==null || !Set.of("ENABLED","DISABLED","REMOVED").contains(row.qualificationState())
                        || !activeInterval(row.qualificationStartsAt(),row.qualificationEndsAt(),row.evaluatedDbAt()))
                    || row.memberId()!=null && (row.memberId()<=0 || row.groupId()!=null && row.groupId()<=0
                        || !activeInterval(row.memberStartsAt(),row.memberEndsAt(),row.evaluatedDbAt())))
                throw invalid("SUPPORT_ANALYTICS_PERSONNEL_INVALID");
            if(scope.mode()==ReadMode.MANAGED && ("SUPERVISOR".equals(kind)?!scope.actorId().equals(row.accountId()):!groups.contains(row.groupId()))
                    || "SERVICE".equals(kind) && scope.requestedAgentId()!=null && !scope.requestedAgentId().equals(row.accountId()))
                throw invalid("SUPPORT_ANALYTICS_PERSONNEL_SCOPE_INVALID");
            // Keep the requested qualification family even when no qualification exists.
            var typed=new SupportAnalyticsMapper.RosterRow(row.accountId(),row.accountStatus(),row.profileEnabled(),row.profileDeleted(),row.profileSeatType(),
                row.qualificationId(),kind,row.qualificationState(),row.qualificationStartsAt(),row.qualificationEndsAt(),row.memberId(),row.groupId(),
                row.memberStartsAt(),row.memberEndsAt(),row.evaluatedDbAt(),row.compatibleRole());
            raw.computeIfAbsent(row.accountId(),ignored->new ArrayList<>()).add(typed);
        }
    }
    private static boolean activeInterval(LocalDateTime start,LocalDateTime end,LocalDateTime at) {
        return start!=null && !start.isAfter(at) && (end==null || end.isAfter(at));
    }
    private static AccountRow account(long id,List<SupportAnalyticsMapper.RosterRow> rows,Map<Long,SupportAnalyticsMapper.GroupRow> groups) {
        var first=rows.get(0);var qualifications=new HashMap<String,Map<Long,SupportAnalyticsMapper.RosterRow>>();
        var members=new TreeMap<Long,SupportAnalyticsMapper.RosterRow>();
        for(var row:rows) {
            if(!Objects.equals(first.accountStatus(),row.accountStatus()) || !Objects.equals(first.profileEnabled(),row.profileEnabled())
                    || !Objects.equals(first.profileDeleted(),row.profileDeleted()) || !Objects.equals(first.profileSeatType(),row.profileSeatType())
                    || !Objects.equals(first.compatibleRole(),row.compatibleRole()))throw invalid("SUPPORT_ANALYTICS_PERSONNEL_CONFLICT");
            if(row.qualificationId()!=null) {
                var previous=qualifications.computeIfAbsent(row.qualificationKind(),ignored->new TreeMap<>()).putIfAbsent(row.qualificationId(),row);
                if(previous!=null && (!Objects.equals(previous.qualificationState(),row.qualificationState())
                        || !Objects.equals(previous.qualificationStartsAt(),row.qualificationStartsAt()) || !Objects.equals(previous.qualificationEndsAt(),row.qualificationEndsAt())))
                    throw invalid("SUPPORT_ANALYTICS_PERSONNEL_CONFLICT");
            }
            if(row.memberId()!=null) {
                var previous=members.putIfAbsent(row.memberId(),row);
                if(previous!=null && (!Objects.equals(previous.groupId(),row.groupId()) || !Objects.equals(previous.memberStartsAt(),row.memberStartsAt())
                        || !Objects.equals(previous.memberEndsAt(),row.memberEndsAt())))throw invalid("SUPPORT_ANALYTICS_PERSONNEL_CONFLICT");
            }
        }
        QualificationState service=qualificationState(qualifications.get("SERVICE")),supervisor=qualificationState(qualifications.get("SUPERVISOR"));
        boolean role=first.compatibleRole()==1,profile=Objects.equals(first.profileDeleted(),0);
        boolean hasServiceFamily=rows.stream().anyMatch(r->"SERVICE".equals(r.qualificationKind()));
        boolean hasSupervisorFamily=rows.stream().anyMatch(r->"SUPERVISOR".equals(r.qualificationKind()));
        boolean serviceAccount=hasServiceFamily && role && (service==QualificationState.ENABLED || service==QualificationState.DISABLED
            || !qualifications.containsKey("SERVICE") && profile && ("GENERAL".equals(first.profileSeatType()) || "DEDICATED".equals(first.profileSeatType())));
        boolean supervisorAccount=hasSupervisorFamily && role && (supervisor==QualificationState.ENABLED || supervisor==QualificationState.DISABLED
            || !qualifications.containsKey("SUPERVISOR") && profile && "MANAGER".equals(first.profileSeatType()));
        AccountState accountState=first.accountStatus()==1?AccountState.ENABLED:first.accountStatus()==0?AccountState.DISABLED:AccountState.UNKNOWN;
        AccountState reception=!role || accountState==AccountState.DISABLED || service==QualificationState.DISABLED || service==QualificationState.REMOVED
            || Objects.equals(first.profileEnabled(),0) || Objects.equals(first.profileDeleted(),1)?AccountState.DISABLED:
            accountState==AccountState.ENABLED && service==QualificationState.ENABLED && profile && Objects.equals(first.profileEnabled(),1)?AccountState.ENABLED:AccountState.UNKNOWN;
        MemberState memberState=MemberState.UNKNOWN;Long group=null;
        if(members.size()==1) {
            var member=members.values().iterator().next();
            if(member.memberEndsAt()==null) {
                if(member.groupId()==null)memberState=MemberState.UNGROUPED;
                else if(groups.containsKey(member.groupId()) && groups.get(member.groupId()).ownerVerified()==1) {memberState=MemberState.GROUPED;group=member.groupId();}
            }
        }
        boolean anomaly=(!serviceAccount && !supervisorAccount) || hasServiceFamily && service==QualificationState.UNKNOWN
            || hasSupervisorFamily && supervisor==QualificationState.UNKNOWN || members.size()>1 || accountState==AccountState.UNKNOWN;
        Status serviceCategory=hasServiceFamily && !serviceAccount && !(service==QualificationState.REMOVED || !qualifications.containsKey("SERVICE") && profile && "MANAGER".equals(first.profileSeatType()))?Status.UNKNOWN:Status.AVAILABLE;
        Status supervisorCategory=hasSupervisorFamily && !supervisorAccount && !(supervisor==QualificationState.REMOVED || !qualifications.containsKey("SUPERVISOR") && profile && ("GENERAL".equals(first.profileSeatType()) || "DEDICATED".equals(first.profileSeatType())))?Status.UNKNOWN:Status.AVAILABLE;
        return new AccountRow(id,serviceAccount,supervisorAccount,serviceCategory,supervisorCategory,accountState,service,supervisor,reception,memberState,group,
            hasServiceFamily && (reception!=AccountState.ENABLED || memberState==MemberState.UNKNOWN),anomaly?Status.UNKNOWN:Status.AVAILABLE);
    }
    private static QualificationState qualificationState(Map<Long,SupportAnalyticsMapper.RosterRow> rows) {
        if(rows==null || rows.size()!=1)return QualificationState.UNKNOWN;
        var row=rows.values().iterator().next();
        // Reception follows the existing current qualification contract, which requires an open interval.
        return row.qualificationEndsAt()==null?QualificationState.valueOf(row.qualificationState()):QualificationState.UNKNOWN;
    }
    private static PersonnelSummary personnel(RosterRead roster,Long group,ReadScope scope) {
        if(roster.status()==Status.UNAVAILABLE)return unavailablePersonnel();
        var groupRows=roster.groups().stream().filter(g->group==null || group.equals(g.id())).toList();
        var accounts=roster.accounts().stream().filter(a->group==null || group.equals(a.groupId())
            || a.supervisorAccount() && groupRows.stream().anyMatch(g->g.ownerVerified()==1 && Objects.equals(g.supervisorAdminId(),a.accountId()))).toList();
        if(roster.status()==Status.FAILED) {
            var failed=new Count(null,null,Status.FAILED);
            return new PersonnelSummary(List.of(),failed,failed,failed,failed,failed,List.of(),Status.FAILED,List.of("PERSONNEL_SOURCE_READ_FAILED"));
        }
        long services=accounts.stream().filter(AccountRow::serviceAccount).count(),supervisors=accounts.stream().filter(AccountRow::supervisorAccount).count();
        long members=accounts.stream().filter(a->a.serviceAccount() && a.memberState()==MemberState.GROUPED).count();
        long people=accounts.stream().filter(a->a.serviceAccount() || a.supervisorAccount()).count();
        boolean serviceGap=accounts.stream().anyMatch(a->a.serviceCategoryStatus()==Status.UNKNOWN),supervisorGap=accounts.stream().anyMatch(a->a.supervisorCategoryStatus()==Status.UNKNOWN);
        boolean categoryGap=serviceGap || supervisorGap;
        boolean memberGap=roster.accounts().stream().anyMatch(a->a.serviceCategoryStatus()==Status.UNKNOWN
            || a.serviceAccount() && a.memberState()==MemberState.UNKNOWN);
        var partitions=new ArrayList<PersonnelPartition>();
        for(var state:AccountState.values()) {
            partitions.add(new PersonnelPartition("SERVICE_ACCOUNT",state.name(),coveredCount(accounts.stream().filter(a->a.serviceAccount() && a.accountState()==state).count(),serviceGap)));
            if(roster.supervisorDirectory())partitions.add(new PersonnelPartition("SUPERVISOR_ACCOUNT",state.name(),coveredCount(accounts.stream().filter(a->a.supervisorAccount() && a.accountState()==state).count(),supervisorGap)));
            partitions.add(new PersonnelPartition("RECEPTION",state.name(),coveredCount(accounts.stream().filter(a->a.serviceAccount() && a.receptionState()==state).count(),serviceGap)));
            long memberAccounts=accounts.stream().filter(a->a.serviceAccount() && a.memberState()==MemberState.GROUPED && a.accountState()==state).count();
            partitions.add(new PersonnelPartition("GROUP_MEMBER_ACCOUNT",state.name(),coveredCount(memberAccounts,memberGap)));
        }
        for(var state:QualificationState.values()) {
            partitions.add(new PersonnelPartition("SERVICE_QUALIFICATION",state.name(),coveredCount(accounts.stream().filter(a->a.serviceAccount() && a.serviceQualification()==state).count(),serviceGap)));
            if(roster.supervisorDirectory())partitions.add(new PersonnelPartition("SUPERVISOR_QUALIFICATION",state.name(),coveredCount(accounts.stream().filter(a->a.supervisorAccount() && a.supervisorQualification()==state).count(),supervisorGap)));
        }
        for(var state:MemberState.values()) {
            long membership=accounts.stream().filter(a->a.serviceAccount() && a.memberState()==state).count();
            partitions.add(new PersonnelPartition("MEMBERSHIP",state.name(),coveredCount(membership,memberGap)));
        }
        for(String state:List.of("ENABLED","DISABLED","ARCHIVED"))partitions.add(new PersonnelPartition("GROUP",state,exact(groupRows.stream().filter(g->state.equals(g.status())).count())));
        partitions.add(new PersonnelPartition("HANDOVER","REQUIRED",coveredCount(accounts.stream().filter(AccountRow::handoverRequired).count(),
            categoryGap || memberGap || accounts.stream().anyMatch(a->a.status()==Status.UNKNOWN))));
        Status status=categoryGap || memberGap || !roster.supervisorDirectory()?Status.PARTIAL:Status.AVAILABLE;
        boolean groupCategoryGap=serviceGap || group!=null && memberGap;
        Count serviceCount=new Count(services,groupCategoryGap?null:services,groupCategoryGap?Status.PARTIAL:Status.AVAILABLE);
        Count supervisorCount=roster.supervisorDirectory()?new Count(supervisors,supervisorGap?null:supervisors,supervisorGap?Status.PARTIAL:Status.AVAILABLE):unavailableCount();
        boolean peopleGap=categoryGap || (scope.mode()==ReadMode.MANAGED || group!=null) && memberGap;
        Count peopleCount=roster.supervisorDirectory()?new Count(people,peopleGap?null:people,peopleGap?Status.PARTIAL:Status.AVAILABLE):new Count(people,null,Status.PARTIAL);
        return new PersonnelSummary(accounts,serviceCount,new Count(members,memberGap?null:members,memberGap?Status.PARTIAL:Status.AVAILABLE),supervisorCount,peopleCount,exact(groupRows.size()),partitions,status,
            status==Status.AVAILABLE?List.of():List.of(categoryGap?"ACCOUNT_CATEGORY_UNVERIFIED":memberGap?"MEMBER_HISTORY_UNVERIFIED":"SUPERVISOR_DIRECTORY_NOT_AUTHORIZED"));
    }

    private static Customer customer(SupportAnalyticsMapper.CurrentCustomer row,FirstSelection first) {
        return new Customer(row.customerId(),Category.valueOf(row.category()),Placement.valueOf(row.placement()),row.handoverRequired()!=0,first);
    }
    private static CurrentScope currentScope(ReadScope scope,Collection<SupportAnalyticsMapper.CurrentCustomer> rows,boolean failed) {
        var placements=new ArrayList<PlacementCount>();
        for(Placement p:Placement.values())placements.add(new PlacementCount(p,rows.stream().filter(r -> p.name().equals(r.placement())).count()));
        return new CurrentScope(scope.mode(),scope.requestedGroupId(),scope.requestedAgentId(),failed?Status.FAILED:Status.AVAILABLE,
            failed?null:(long)rows.size(),failed?null:rows.stream().filter(r -> "BOUND".equals(r.category())).count(),
            failed?null:rows.stream().filter(r -> "PENDING".equals(r.category())).count(),
            failed?null:rows.stream().filter(r -> "ANOMALY".equals(r.category())).count(),failed?List.of():placements);
    }
    private static boolean global(ReadScope scope) {return scope.mode()==ReadMode.ALL && scope.requestedGroupId()==null && scope.requestedAgentId()==null;}
    private static Attribution unknownAttribution() {return new Attribution(AttributionStatus.UNKNOWN,AttributionStatus.UNKNOWN,AttributionStatus.UNKNOWN);}
    private static boolean matches(Query query,Fact fact,ZoneId sourceZone) {
        if(query.currency()!=null && !query.currency().equals(fact.currency()))return false;
        if(query.basis()!=Basis.PERIOD_EVENT)return true;
        Instant at=fact.succeededAt().atZone(sourceZone).toInstant();ZoneId zone=ZoneId.of(query.businessZone());
        return !at.isBefore(query.fromInclusive().atZone(zone).toInstant()) && at.isBefore(query.toExclusive().atZone(zone).toInstant());
    }
    private static boolean authorizedEvent(Fact fact,ReadScope scope,Map<String,Long> events,Map<String,AttributionRow> rows) {
        AttributionRow row=rows.get(fact.factId());
        if(row==null || !Objects.equals(events.get(fact.factId()),fact.customerId()))return false;
        if(scope.requestedAgentId()!=null && !("KNOWN".equals(row.agentStatus()) && scope.requestedAgentId().equals(row.agentAdminId())))return false;
        if(scope.requestedGroupId()!=null && !("KNOWN".equals(row.groupStatus()) && scope.requestedGroupId().equals(row.groupId())))return false;
        return switch(scope.mode()) {
            case PERSONAL -> "KNOWN".equals(row.agentStatus()) && scope.actorId().equals(row.agentAdminId());
            case MANAGED -> "KNOWN".equals(row.groupStatus()); // The event SQL independently rechecks the current group owner.
            case ALL -> true;
        };
    }
    static boolean aligned(AttributionRow r,Fact f,String sourceZone) {
        return Objects.equals(r.customerId(),f.customerId()) && Objects.equals(r.kind(),f.kind().name()) && Objects.equals(r.source(),f.source().name())
            && Objects.equals(r.ledgerId(),f.ledgerId()) && Objects.equals(r.sourceBusinessId(),f.sourceBusinessId())
            && Objects.equals(r.orderNo(),f.orderNo()) && Objects.equals(r.orderType(),f.orderType()) && Objects.equals(r.originalFactId(),f.originalFactId())
            && Objects.equals(r.currency(),f.currency()) && r.amount()!=null && r.amount().compareTo(f.amount())==0
            && Objects.equals(r.succeededAt(),f.succeededAt()) && Objects.equals(r.sourceBusinessZone(),sourceZone)
            && Objects.equals(r.successTimeField(),f.successTimeField()) && Objects.equals(r.fractionalSecondDigits(),f.fractionalSecondDigits());
    }
    static boolean validLayers(AttributionRow row) {
        if(!"support-payment-attribution-v1".equals(row.captureSchemaVersion())
                || !("NEW_SUCCESS".equals(row.captureMode()) || "OLD_SOURCE".equals(row.captureMode())))return false;
        if(!layer(row.agentStatus(),row.agentAdminId()) || !layer(row.groupStatus(),row.groupId()) || !layer(row.ownerStatus(),row.ownerAdminId()))return false;
        if("KNOWN".equals(row.ownerStatus()) && !"KNOWN".equals(row.groupStatus()))return false;
        return !"OLD_SOURCE".equals(row.captureMode()) || "UNKNOWN".equals(row.agentStatus()) && "UNKNOWN".equals(row.groupStatus()) && "UNKNOWN".equals(row.ownerStatus());
    }
    private static boolean layer(String status,Long id) {
        return "KNOWN".equals(status)?id!=null && id>0:("UNASSIGNED".equals(status) || "UNKNOWN".equals(status)) && id==null;
    }
    static boolean proofRejected(Snapshot snapshot,Fact fact) {
        // Capture readers identify a canonical fact; legacy reconciliation identifies an original
        // source row. A null ID reports a failure of this source for the whole requested scope.
        return snapshot.issues().stream().anyMatch(i -> (i.source()==null || i.source()==fact.source())
            && (i.customerId()==null || i.customerId()==fact.customerId())
            && (i.sourceId()==null || Objects.equals(i.sourceId(),fact.factId()) || fact.sourceIds().contains(i.sourceId()))
            && SupportPaymentFacts.rejectsAttributionProof(i.reason()));
    }
    static boolean sameFinancial(Fact a,Fact b) {
        return a.customerId()==b.customerId() && a.kind()==b.kind() && a.source()==b.source() && a.ledgerId()==b.ledgerId()
            && Objects.equals(a.sourceBusinessId(),b.sourceBusinessId()) && Objects.equals(a.orderNo(),b.orderNo())
            && Objects.equals(a.orderType(),b.orderType()) && Objects.equals(a.originalFactId(),b.originalFactId())
            && Objects.equals(a.currency(),b.currency()) && a.amount().compareTo(b.amount())==0 && Objects.equals(a.succeededAt(),b.succeededAt())
            && Objects.equals(a.successTimeField(),b.successTimeField()) && a.fractionalSecondDigits()==b.fractionalSecondDigits();
    }
    private static Money money(List<Fact> selected,Snapshot snapshot,Kind kind,String currency,boolean unavailable,boolean periodGap) {
        var subjects=new HashSet<Long>();selected.forEach(f->subjects.add(f.customerId()));
        if(snapshot!=null){snapshot.customerCoverage().forEach(c->subjects.add(c.customerId()));snapshot.firstHistory().forEach(h->subjects.add(h.customerId()));}
        return money(selected,snapshot,kind,currency,unavailable,periodGap,subjects);
    }
    private static Money money(List<Fact> selected,Snapshot snapshot,Kind kind,String currency,boolean unavailable,boolean periodGap,Set<Long> subjects) {
        var rows=selected.stream().filter(f->subjects.contains(f.customerId()) && f.kind()==kind && f.currency().equals(currency)).toList();
        boolean readFailed=snapshot!=null && snapshot.issues().stream().anyMatch(i->"SOURCE_READ_FAILED".equals(i.reason())
            && (i.source()==null || family(i.source())==kind) && (i.customerId()==null || subjects.contains(i.customerId())));
        if(unavailable || readFailed && rows.isEmpty())return new Money(null,null,null,null,null,Status.FAILED,List.of("SOURCE_READ_FAILED"));
        if(snapshot==null)return new Money(null,null,null,null,null,Status.UNKNOWN,List.of("SOURCE_COVERAGE_UNVERIFIED"));
        var sources=Arrays.stream(SupportPaymentFacts.Source.values()).filter(s->family(s)==kind).toList();
        Map<Long,List<SupportPaymentFacts.CustomerCoverage>> coverage=subjects.isEmpty()?Map.of():snapshot.customerCoverage().stream()
                .filter(row->family(row.source())==kind && subjects.contains(row.customerId()))
                .collect(Collectors.groupingBy(SupportPaymentFacts.CustomerCoverage::customerId));
        var ready=subjects.stream().filter(id->moneyReady(snapshot,id,kind,sources,coverage.getOrDefault(id,List.of())))
                .collect(Collectors.toSet());
        boolean complete=!subjects.isEmpty() && ready.containsAll(subjects) && !periodGap;
        var proved=rows.stream().filter(f->ready.contains(f.customerId())).toList();
        BigDecimal amount=rows.stream().map(Fact::amount).reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal confirmed=proved.stream().map(Fact::amount).reduce(BigDecimal.ZERO,BigDecimal::add);
        boolean subtotal=complete || confirmed.signum()>0;
        boolean observed=complete || !rows.isEmpty();
        var reasons=new ArrayList<String>();
        if(!complete){reasons.add("COMPLETE_HISTORY_NOT_PROVEN");reasons.add("HISTORICAL_ENVIRONMENT_UNVERIFIED");
            if(kind==Kind.DEVICE_PURCHASE_REFUND)reasons.add("COMPLETE_REFUNDS_NOT_PROVEN");if(periodGap)reasons.add("PERIOD_EVENT_COVERAGE_UNVERIFIED");}
        return new Money(observed?amount:null,subtotal?confirmed:null,observed?(long)rows.size():null,subtotal?(long)proved.size():null,
            observed?rows.stream().map(Fact::customerId).distinct().count():null,complete?Status.AVAILABLE:observed || subtotal?Status.PARTIAL:Status.UNKNOWN,reasons);
    }
    private static boolean moneyReady(Snapshot snapshot,long customer,Kind kind,List<SupportPaymentFacts.Source> sources,
            List<SupportPaymentFacts.CustomerCoverage> coverage) {
        for(var source:sources) {
            var row=coverage.stream().filter(c->c.source()==source).findFirst().orElse(null);
            if(row==null || row.supportedFrom()==null || row.historyStatus()!=SupportPaymentFacts.Status.READY
                || row.historicalEnvironmentStatus()!=SupportPaymentFacts.Status.READY
                || kind==Kind.DEVICE_PURCHASE_REFUND && row.refundStatus()!=SupportPaymentFacts.Status.READY
                || snapshot.coverage().stream().noneMatch(c->c.source()==source))return false;
        }
        return snapshot.issues().stream().noneMatch(i->(i.customerId()==null || i.customerId()==customer)
            && (i.source()==null || family(i.source())==kind));
    }
    static Map<Long,Fact> selectFirstFacts(Collection<Fact> facts) {
        var first=new TreeMap<Long,Fact>();
        var order=Comparator.comparing(Fact::succeededAt).thenComparingInt(f -> f.kind()==Kind.DEPOSIT?0:1).thenComparing(Fact::factId);
        for(Fact fact:facts)if(SupportPaymentFacts.firstEligible(fact.kind(), fact.amount()))
            first.merge(fact.customerId(),fact,(left,right) -> order.compare(left,right)<=0?left:right);
        return first;
    }
    static boolean firstReady(Map<Long,SupportPaymentFacts.FirstHistory> histories,long customer) {
        var history=histories.get(customer);
        return history!=null && history.status()==SupportPaymentFacts.Status.READY;
    }
    private static Money firstMoney(List<Fact> observed,List<Fact> confirmed,Kind kind,String currency,Status status,boolean hasConfirmedHistory) {
        if(status==Status.FAILED)return new Money(null,null,null,null,null,status,List.of("SOURCE_READ_FAILED"));
        var rows=observed.stream().filter(f -> f.kind()==kind && currency.equals(f.currency())).toList();
        var proved=confirmed.stream().filter(f -> f.kind()==kind && currency.equals(f.currency())).toList();
        return new Money(rows.stream().map(Fact::amount).reduce(BigDecimal.ZERO,BigDecimal::add),
            hasConfirmedHistory?proved.stream().map(Fact::amount).reduce(BigDecimal.ZERO,BigDecimal::add):null,
            (long)rows.size(),hasConfirmedHistory?(long)proved.size():null,
            rows.stream().map(Fact::customerId).distinct().count(),status,
            status==Status.AVAILABLE?List.of():List.of("FIRST_HISTORY_OR_SCOPE_UNVERIFIED"));
    }
    private static Kind family(SupportPaymentFacts.Source source) {
        if(source==null)return null;
        return switch(source) {
            case DEPOSIT_ORDER,CARD_TOPUP,VIETQR,HDPAY -> Kind.DEPOSIT;
            case WALLET_ORDER,TRADE_IN,CAPACITY_KEEP,TRIAL_CONVERT -> Kind.DEVICE_PURCHASE;
            case ORDER_REFUND -> Kind.DEVICE_PURCHASE_REFUND;
            case GENESIS_PRIMARY,GENESIS_SECONDARY -> Kind.CONSUMPTION;default -> null;
        };
    }
    private static List<AttributionPartition> partitions(List<Fact> facts,Map<String,Attribution> attributions) {
        var result=new ArrayList<AttributionPartition>();
        for(String layer:List.of("AGENT","GROUP","OWNER"))for(AttributionStatus status:AttributionStatus.values()) {
            long count=0;
            for(Fact f:facts) {
                Attribution a=attributions.getOrDefault(f.factId(),unknownAttribution());
                AttributionStatus actual=switch(layer) {case "AGENT" -> a.agent();case "GROUP" -> a.group();default -> a.owner();};
                if(actual==status)count++;
            }
            result.add(new AttributionPartition(layer,status,count));
        }
        return result;
    }
    private static RestrictedSummary restricted(long customers,long first,Status status) {
        return new RestrictedSummary(new Count(status==Status.FAILED?null:customers,null,status),new Count(status==Status.FAILED?null:first,null,Status.UNKNOWN));
    }
    private static FinancialSummary unavailableFinancial() {
        return new FinancialSummary(Status.UNAVAILABLE,List.of(),new Count(null,null,Status.UNAVAILABLE),List.of(),List.of("CURRENT_ASSET_FINANCE_NOT_REQUESTED"));
    }
    private static IllegalStateException invalid(String code) {return new IllegalStateException(code);}
}
