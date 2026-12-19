package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.auth.facade.SupportFundBirthReadFacade;
import ffdd.opsconsole.device.facade.SupportDeviceReadFacade;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.finance.domain.SupportFundAllocation.*;
import ffdd.opsconsole.finance.domain.SupportFundReplay;
import ffdd.opsconsole.finance.domain.SupportFundReplay.*;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.*;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper;
import ffdd.opsconsole.finance.mapper.AppWithdrawalMapper.WithdrawalRefundFact;
import ffdd.opsconsole.finance.mapper.SupportFundReadMapper;
import ffdd.opsconsole.finance.mapper.SupportFundReadMapper.BankSettlementEvent;
import ffdd.opsconsole.finance.mapper.ComputeV2SettlementMapper;
import ffdd.opsconsole.finance.compute.v2.ComputeV2FundEvidence;
import ffdd.opsconsole.market.facade.SupportGenesisReadFacade;
import ffdd.opsconsole.market.facade.SupportExchangeReadFacade;
import ffdd.opsconsole.market.facade.SupportStakingReadFacade;
import ffdd.opsconsole.treasury.facade.SupportCommissionReadFacade;
import ffdd.opsconsole.team.facade.SupportDirectReferralReadFacade;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Complete component readback, inside the caller's physical read-only RR snapshot. */
@ApplicationService
public class SupportFundReadService {
    private static final int MAX_COMPONENT_CUSTOMERS=4096;
    private static final int OPERATION_DIRECTORY_BATCH=256;
    private static final int OPERATION_JSON_BATCH=128;
    private static final int OPERATION_JSON_CACHE_PAGES=8;
    private static final long OPERATION_JSON_CACHE_BYTES=8L*1024*1024;
    private static final String RAW_SHA=sha("SUPPORT_WALLET_JOURNAL_V1");
    private static final ObjectMapper PROOF_JSON=new ObjectMapper();
    private static final Set<String> CHAIN_WITHDRAWAL_NETWORKS=Set.of("USDT-BEP20","USDT-ERC20","USDT-TRC20");
    private static final Set<String> WITHDRAWAL_RETURN_STATES=Set.of("FAILED","TX_FAILED","REFUNDED","REVIEW_REJECTED");
    private final SupportFundReadMapper mapper;
    private final SupportFundBirthReadFacade auth;
    private final FinanceSupportPaymentFactsFacade payments;
    private final SupportFundJournalBindingService codec;
    private final DataSource dataSource;
    private final SupportFundEarningsEvidence earningsEvidence;
    private final SupportGenesisReadFacade genesis;
    private final SupportExchangeReadFacade exchanges;
    private final SupportFundGenesisEvidence genesisEvidence;
    private final SupportFundExchangeEvidence exchangeEvidence;
    private final SupportDeviceReadFacade devices;
    private final SupportStakingReadFacade staking;
    private final SupportFundDeviceEvidence deviceEvidence;
    private final SupportFundStakingEvidence stakingEvidence;
    private final SupportCommissionReadFacade commissions;
    private final SupportDirectReferralReadFacade direct;
    private final SupportFundCommissionEvidence commissionEvidence;
    private final SupportFundDirectReferralEvidence directEvidence;
    private final ComputeV2FundEvidence computeV2;
    @Autowired private AppWithdrawalMapper appWithdrawals;
    private record TrialRefundInputs(SupportPaymentFacts.Snapshot history,List<Map<String,Object>> orders,
                                     Map<String,SupportFundEarningsEvidence.TrialRecovery> recoveries) { }
    public SupportFundReadService(SupportFundReadMapper mapper,SupportFundBirthReadFacade auth,
            FinanceSupportPaymentFactsFacade payments,SupportFundJournalBindingService codec,DataSource dataSource) {
        this(mapper,auth,payments,codec,dataSource,new SupportFundEarningsEvidence(codec,new ObjectMapper()),null,null,
            new SupportFundGenesisEvidence(new ObjectMapper(),codec),new SupportFundExchangeEvidence(codec,new ObjectMapper(),null));
    }
    public SupportFundReadService(SupportFundReadMapper mapper,SupportFundBirthReadFacade auth,
            FinanceSupportPaymentFactsFacade payments,SupportFundJournalBindingService codec,DataSource dataSource,
            SupportFundEarningsEvidence earningsEvidence,SupportGenesisReadFacade genesis,SupportExchangeReadFacade exchanges,
            SupportFundGenesisEvidence genesisEvidence,SupportFundExchangeEvidence exchangeEvidence) {
        this(mapper,auth,payments,codec,dataSource,earningsEvidence,genesis,exchanges,genesisEvidence,exchangeEvidence,
            null,null,new SupportFundDeviceEvidence(codec,new ObjectMapper()),new SupportFundStakingEvidence(codec,new ObjectMapper(),earningsEvidence));
    }
    public SupportFundReadService(SupportFundReadMapper mapper,SupportFundBirthReadFacade auth,
            FinanceSupportPaymentFactsFacade payments,SupportFundJournalBindingService codec,DataSource dataSource,
            SupportFundEarningsEvidence earningsEvidence,SupportGenesisReadFacade genesis,SupportExchangeReadFacade exchanges,
            SupportFundGenesisEvidence genesisEvidence,SupportFundExchangeEvidence exchangeEvidence,
            SupportDeviceReadFacade devices,SupportStakingReadFacade staking,SupportFundDeviceEvidence deviceEvidence,SupportFundStakingEvidence stakingEvidence) {
        this(mapper,auth,payments,codec,dataSource,earningsEvidence,genesis,exchanges,genesisEvidence,exchangeEvidence,devices,staking,deviceEvidence,stakingEvidence,
            null,null,new SupportFundCommissionEvidence(codec,new ObjectMapper()),new SupportFundDirectReferralEvidence(codec,new ObjectMapper()));
    }
    public SupportFundReadService(SupportFundReadMapper mapper,SupportFundBirthReadFacade auth,
            FinanceSupportPaymentFactsFacade payments,SupportFundJournalBindingService codec,DataSource dataSource,
            SupportFundEarningsEvidence earningsEvidence,SupportGenesisReadFacade genesis,SupportExchangeReadFacade exchanges,
            SupportFundGenesisEvidence genesisEvidence,SupportFundExchangeEvidence exchangeEvidence,
            SupportDeviceReadFacade devices,SupportStakingReadFacade staking,SupportFundDeviceEvidence deviceEvidence,SupportFundStakingEvidence stakingEvidence,
            SupportCommissionReadFacade commissions,SupportDirectReferralReadFacade direct,SupportFundCommissionEvidence commissionEvidence,SupportFundDirectReferralEvidence directEvidence) {
        this(mapper,auth,payments,codec,dataSource,earningsEvidence,genesis,exchanges,genesisEvidence,exchangeEvidence,
                devices,staking,deviceEvidence,stakingEvidence,commissions,direct,commissionEvidence,directEvidence,null);
    }
    @Autowired
    public SupportFundReadService(SupportFundReadMapper mapper,SupportFundBirthReadFacade auth,
            FinanceSupportPaymentFactsFacade payments,SupportFundJournalBindingService codec,DataSource dataSource,
            SupportFundEarningsEvidence earningsEvidence,SupportGenesisReadFacade genesis,SupportExchangeReadFacade exchanges,
            SupportFundGenesisEvidence genesisEvidence,SupportFundExchangeEvidence exchangeEvidence,
            SupportDeviceReadFacade devices,SupportStakingReadFacade staking,SupportFundDeviceEvidence deviceEvidence,SupportFundStakingEvidence stakingEvidence,
            SupportCommissionReadFacade commissions,SupportDirectReferralReadFacade direct,SupportFundCommissionEvidence commissionEvidence,
            SupportFundDirectReferralEvidence directEvidence,ComputeV2SettlementMapper computeV2Mapper) {
        this.mapper=mapper;this.auth=auth;this.payments=payments;this.codec=codec;this.dataSource=dataSource;
        this.earningsEvidence=earningsEvidence;this.genesis=genesis;this.exchanges=exchanges;
        this.genesisEvidence=genesisEvidence;this.exchangeEvidence=exchangeEvidence;
        this.devices=devices;this.staking=staking;this.deviceEvidence=deviceEvidence;this.stakingEvidence=stakingEvidence;
        this.commissions=commissions;this.direct=direct;this.commissionEvidence=commissionEvidence;this.directEvidence=directEvidence;
        this.computeV2=new ComputeV2FundEvidence(computeV2Mapper,new ObjectMapper().findAndRegisterModules());
    }
    // A successful migration check is not permanent. Recheck inside each physical RR read,
    // then share the result with its wallet batches until the transaction completes.
    private record SchemaCheck(boolean ready) implements TransactionSynchronization { }
    private boolean schemaReady() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return Boolean.TRUE.equals(mapper.schemaReady());
        for (var sync : TransactionSynchronizationManager.getSynchronizations())
            if (sync instanceof SchemaCheck check) return check.ready();
        var check = new SchemaCheck(Boolean.TRUE.equals(mapper.schemaReady()));
        TransactionSynchronizationManager.registerSynchronization(check);
        return check.ready();
    }
    Directory samplingDirectory() {
        snapshot();
        if (!schemaReady()) throw new IllegalStateException("SUPPORT_FUND_SCHEMA_NOT_READY");
        return new Directory(mapper.sourceRevisions(),mapper.relatedCustomers());
    }
    public NetSnapshot read(Collection<Long> requested) {
        return read(requested,()->{});
    }
    public NetSnapshot read(Collection<Long> requested,Runnable batchRead) {
        return read(requested,batchRead,null);
    }

    NetSnapshot read(Collection<Long> requested,Runnable batchRead,PerformanceCapture performance) {
        if(requested==null || requested.stream().anyMatch(id->id==null || id<=0))throw new IllegalArgumentException("Explicit positive customer scope required");
        var roots=List.copyOf(new TreeSet<>(requested));
        if(roots.isEmpty())return new NetSnapshot(List.of(),List.of(),List.of());
        Connection connection=snapshot();
        try {
            if (performance != null) {
                for (int offset = 0; offset < roots.size(); offset += OPERATION_DIRECTORY_BATCH) {
                    var rows = mapper.withdrawals(roots.subList(offset, Math.min(offset + OPERATION_DIRECTORY_BATCH, roots.size())));
                    for (var row : rows) {
                        String status = D2WithdrawalStateMachine.canonical(text(row, "status"));
                        observeWithdrawalReference(performance, row, status);
                    }
                }
            }
            if(!schemaReady())return unknown(roots,List.of(Gap.RAW_HISTORY));
            var scope=new TreeSet<Long>(roots);List<Long> opIds;Set<Long> opIdSet;List<Map<String,Object>> partyRows;
            do {
                int previous=scope.size();opIds=mapper.operationIds(List.copyOf(scope));
                if(opIds==null || opIds.stream().anyMatch(id->id==null || id<=0))throw bad(Gap.RECEIPT);
                opIdSet=new HashSet<>(opIds);
                partyRows=new ArrayList<>();
                for(int from=0;from<opIds.size();from+=OPERATION_DIRECTORY_BATCH) {
                    var page=mapper.parties(opIds.subList(from,Math.min(from+OPERATION_DIRECTORY_BATCH,opIds.size())));
                    partyRows.addAll(page);
                    batchRead.run();
                }
                for(var row:partyRows) {require(opIdSet.contains(number(row,"operationId")) &&number(row,"customerId")>0,Gap.RECEIPT);scope.add(number(row,"customerId"));}
                if(scope.size()>MAX_COMPONENT_CUSTOMERS)return unknown(roots,List.of(Gap.CLOSURE_LIMIT));
                if(previous==scope.size())break;
            }while(true);
            var ids=List.copyOf(scope);
            final var partyIndex=indexParties(partyRows);
            var components=components(scope,partyRows);
            var operations=new OperationRows(opIds,components,partyIndex,connection,batchRead);
            var ops=operations.rows;
            var legs=new ArrayList<Map<String,Object>>();
            for(int from=0;from<opIds.size();from+=OPERATION_DIRECTORY_BATCH) {
                var page=mapper.legs(opIds.subList(from,Math.min(from+OPERATION_DIRECTORY_BATCH,opIds.size())));
                legs.addAll(page);
                batchRead.run();
            }
            require(ops.stream().map(row->number(row,"id")).toList().equals(opIds),Gap.RECEIPT);
            var legIndex=new HashMap<Long,List<Map<String,Object>>>();
            for(var leg:legs){
                long operationId=number(leg,"operationId");require(opIdSet.contains(operationId),Gap.RAW_BINDING);
                legIndex.computeIfAbsent(operationId,id->new ArrayList<>()).add(leg);
            }
            legIndex.replaceAll((id,rows)->List.copyOf(rows));
            var wallets=mapper.wallets(ids);var walletIds=wallets.stream().map(row->number(row,"id")).toList();
            for(var wallet:wallets)require(scope.contains(number(wallet,"userId")),Gap.WALLET);
            var raw=mapper.raw(ids,walletIds.isEmpty()?List.of(-1L):walletIds);
            var birth=auth.read(ids);var paymentHistory=payments.readHistory(ids);
            if (performance != null && paymentHistory.issues().stream().anyMatch(issue -> issue.reason().endsWith("SOURCE_READ_FAILED"))) {
                performance.readFailed().run();
            }
            var withdrawalRows=mapper.withdrawals(ids);var ledgers=mapper.ledgers(ids);
            var purchaseRefunds=mapper.purchaseWalletRefunds(ids);
            var roundRefunds=withdrawalRoundRefunds(withdrawalRows);
            Integer withdrawalPrecision=withdrawalRows.isEmpty()?Integer.valueOf(0):mapper.withdrawalSuccessPrecision();
            var audits=mapper.withdrawalAudits(ids);var banks=mapper.bankReservations(ids);var attempts=mapper.withdrawalAttempts(ids);
            var bankEvents=performance!=null && withdrawalRows.stream().anyMatch(row->
                    "BANK-VND".equals(row.get("chain")) && "CONFIRMED".equals(row.get("status")))
                    ?bankSettlementEvents(roots,performance):Map.<String,List<BankSettlementEvent>>of();
            var paymentLedgers=mapper.paymentLedgers(ids);var earnings=mapper.earningsSources(ids);
            var earningsRecoveries=mapper.earningsRecoveries(ids);
            var earningsInput=new SupportFundEarningsEvidence.Inputs(earnings,earningsRecoveries,mapper.earningsAppliedProofs(ids),
                mapper.earningsAudits(ids),raw,earnings.isEmpty() &&earningsRecoveries.isEmpty()?Map.of():earningsPrecisions());
            var paymentSources=new HashMap<SupportPaymentFacts.Source,List<Map<String,Object>>>();
            for(var source:SupportPaymentFacts.Source.values())if(source!=SupportPaymentFacts.Source.FREE_TRIAL &&source!=SupportPaymentFacts.Source.UNMATCHED_LEDGER
                    &&source!=SupportPaymentFacts.Source.GENESIS_PRIMARY &&source!=SupportPaymentFacts.Source.GENESIS_SECONDARY)
                paymentSources.put(source,mapper.paymentSources(source,ids));
            var paymentAudits=mapper.paymentAudits(ids);
            var trials=mapper.trialSources(ids);
            var trialRefundOrders=mapper.trialRefundOrders(ids);
            var genesisInput=new SupportFundGenesisEvidence.Inputs(paymentHistory,genesis==null?List.of():genesis.readByCustomers(ids),raw,ops,partyRows,legs);
            var exchangeSources=exchanges==null?List.<SupportExchangeReadFacade.Source>of():exchanges.readByCustomers(ids);
            var exchangeInput=new SupportFundExchangeEvidence.Inputs(exchangeSources,raw,ops,partyRows,legs,
                exchangeSources.isEmpty()?Map.of():exchanges.timePrecisions());
            var deviceSources=devices==null?new SupportDeviceReadFacade.FundEarnings(List.of(),List.of(),List.of(),List.of()):devices.readFundEarnings(ids);
            require(deviceSources!=null,Gap.SOURCE);
            boolean hasDeviceSources=!deviceSources.receipts().isEmpty() ||!deviceSources.tasks().isEmpty()
                ||!deviceSources.ledgers().isEmpty() ||!deviceSources.earningEvents().isEmpty();
            var deviceInput=new SupportFundDeviceEvidence.Inputs(deviceSources,raw,ops,partyRows,legs,hasDeviceSources?devices.timePrecisions():Map.of());
            var stakingSources=staking==null?List.<SupportStakingReadFacade.Source>of():staking.readByCustomers(ids);
            require(stakingSources!=null,Gap.SOURCE);
            var stakingInput=new SupportFundStakingEvidence.Inputs(stakingSources,raw,ops,partyRows,legs,
                stakingSources.isEmpty()?Map.of():staking.timePrecisions(),earningsInput);
            var commissionSources=commissions==null?new SupportCommissionReadFacade.Sources(List.of(),List.of()):commissions.readFundCommissions(ids);
            require(commissionSources!=null,Gap.SOURCE);
            var commissionInput=new SupportFundCommissionEvidence.Inputs(commissionSources,raw,ops,partyRows,legs,
                commissionSources.events().isEmpty() &&commissionSources.ledgers().isEmpty()?Map.of():commissions.timePrecisions());
            var directSources=direct==null?List.<SupportDirectReferralReadFacade.Source>of():direct.readByCustomers(ids);
            require(directSources!=null,Gap.SOURCE);
            var directInput=new SupportFundDirectReferralEvidence.Inputs(directSources,ops,partyRows,legs,raw,
                directSources.isEmpty()?Map.of():direct.timePrecisions()).indexed();
            require(snapshot()==connection,Gap.READ_FAILED);
            var result=new ArrayList<NetCustomer>();
            var publicOrigins=new ArrayList<ContributionOrigin>();var publicChanges=new ArrayList<ContributionChange>();
            var confirmedWithdrawals=performance==null?null:new ArrayList<ConfirmedWithdrawal>();
            var confirmedCorrections=performance==null?null:new ArrayList<ConfirmedDepositCorrection>();
            var unresolvedWithdrawals=new HashSet<Long>();
            var journalByComponent=operations.groupJournal(raw);
            // Validate peers internally. Only the caller's roots and their original contributions leave this service.
            for(int group=0;group<components.size();group++) {
                var component=components.get(group);
                var componentRoots=roots.stream().filter(component::contains).toList();if(componentRoots.isEmpty())continue;
                var gaps=new ArrayList<Gap>();var tail=new HashMap<Long,Cash>();var verified=new ArrayList<Operation>();
                var originFacts=new HashMap<String,String>();var holdings=new ArrayList<Holding>();
                var componentWithdrawals=performance==null?null:new ArrayList<ConfirmedWithdrawal>();
                var componentCorrections=performance==null?null:new ArrayList<ConfirmedDepositCorrection>();
                var capture=performance==null?null:new PerformanceCapture(performance.from(),performance.to(),
                        componentWithdrawals::add,componentCorrections::add,performance.readFailed());
                try {
                    var componentOps=operations.byComponent.get(group);
                    var componentRaw=journalByComponent!=null?journalByComponent.get(group):
                        raw.stream().filter(row->component.contains(number(row,"newUserId"))
                            ||row.get("oldUserId")!=null && component.contains(number(row,"oldUserId"))).toList();
                    var decodedReceipts=validateRaw(component,wallets,componentRaw,componentOps,partyIndex,legIndex,birth,tail);
                    var journalIndex=journalIndex(componentRaw);
                    var verifiedDevices=Collections.newSetFromMap(new IdentityHashMap<Map<String,Object>,Boolean>());
                    var trialRefunds=new TrialRefundInputs(paymentHistory,trialRefundOrders,new HashMap<>());
                    SupportFundDirectReferralEvidence.ValidatedReversals directReversals;
                    try {directReversals=directEvidence.validate(component,directInput);}
                    catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                    var componentEarnings=earningsInput.withReversals(directReversals);
                    var represented=new HashSet<String>();var withdrawalPhases=new HashSet<String>();
                    var representedEarnings=new HashSet<String>();var earningsPhases=new HashSet<String>();var exchangePhases=new HashSet<String>();
                    var devicePhases=new HashSet<String>();var stakingPhases=new HashSet<String>();var linkedEarnings=new HashSet<String>();
                    var commissionPhases=new HashSet<String>();var directPhases=new HashSet<String>();
                    var refundIntents=new HashSet<String>();
                    var computeV2Operations=new ArrayList<ComputeV2FundEvidence.Verified>();
                    for(var row:componentOps) {
                        long id=number(row,"id");var parties=parties(id,partyIndex);var opLegs=legs(id,legIndex);
                        var events=decodedReceipts.get(row);var source=codec.readCurrentProof(text(row,"sourceSnapshotJson"));
                        var proof=codec.readCurrentProof(text(row,"sourceProofJson"));
                        if("AUTH_FUND_BIRTH".equals(row.get("businessType"))) {
                            require(events.isEmpty(),Gap.AUTH_BIRTH);continue;
                        }
                        Stamp stamp;List<Checkpoint> checkpoints=List.of();List<Point> sourcePoints=null;
                        switch(text(row,"businessType")) {
                            case "SUPPORT_CREGIS_REORG" -> {
                                try {stamp=SupportFundCregisReorgEvidence.verify(codec,row,source,proof,events,mapper.cregisReorgOperations(parties));}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                if(capture!=null)observeDepositCorrection(capture,stamp,source);
                            }
                            case "SUPPORT_PAYMENT" -> stamp=payment(row,source,proof,events,paymentHistory,paymentLedgers,paymentSources,paymentAudits,trials,earnings,representedEarnings,originFacts,represented,trialRefunds);
                            case SupportPurchaseRefundFundSource.BUSINESS_TYPE -> {
                                var refund=verifyPurchaseWalletRefund(row,source,proof,events,parties,opLegs,
                                        componentRaw,purchaseRefunds,ledgers,refundIntents);
                                stamp=refund.stamp();
                                sourcePoints=List.of(refund.point());
                            }
                            case "SUPPORT_WITHDRAWAL" -> stamp=withdrawal(row,source,proof,events,withdrawalRows,ledgers,audits,banks,attempts,withdrawalPhases,withdrawalPrecision,componentOps,capture,bankEvents,roundRefunds);
                            case "SUPPORT_WITHDRAWAL_ROUND" -> stamp=withdrawalRound(row,source,proof,events,withdrawalRows,ledgers,
                                    withdrawalPhases,withdrawalPrecision,componentOps,capture,roundRefunds);
                            case "SUPPORT_EARNINGS" -> {
                                SupportFundEarningsEvidence.Verified earning;
                                try {earning=earningsEvidence.verify(row,source,proof,events,componentEarnings,trialRefunds.recoveries().get(source.path("entry").path("entryNo").asText()));}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(earningsPhases.add(earning.coveredPhase()) &&parties.equals(List.of(source.path("entry").path("userId").longValue())),Gap.SOURCE);
                                stamp=earning.stamp();checkpoints=earning.checkpoints();
                            }
                            case B140TestWalletResetEvidence.BUSINESS_TYPE -> {
                                String entryNo=text(row,"sourceKey");
                                var reset=mapper.b140ResetSource(entryNo);
                                require(reset!=null,Gap.SOURCE);
                                long creditId=number(reset,"originalOperationId");
                                var credit=componentOps.stream().filter(op->number(op,"id")==creditId).findFirst().orElseThrow(()->bad(Gap.SOURCE));
                                var entry=earnings.stream().filter(e->entryNo.equals(e.get("entryNo"))).findFirst().orElseThrow(()->bad(Gap.SOURCE));
                                require(earningsRecoveries.stream().noneMatch(r->entryNo.equals(r.get("entryNo"))),Gap.SOURCE);
                                sourcePoints=points(opLegs,proof,journalIndex,events);
                                try {
                                    stamp=B140TestWalletResetEvidence.verify(codec,row,source,proof,events,sourcePoints,reset,
                                            credit,decodedReceipts.get(credit),entry,parties,parties(creditId,partyIndex),legs(creditId,legIndex));
                                } catch(IllegalArgumentException ex) {throw bad(Gap.SOURCE);}
                            }
                            case "SUPPORT_GENESIS" -> {
                                SupportFundGenesisEvidence.Verified consumption;
                                try {consumption=genesisEvidence.verify(row,source,proof,events,genesisInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(represented.add(consumption.factId()),Gap.SOURCE);
                                originFacts.put("CONSUME:"+consumption.factId(),consumption.factId());
                                stamp=consumption.stamp();sourcePoints=consumption.points();
                            }
                            case "SUPPORT_EXCHANGE" -> {
                                SupportFundExchangeEvidence.Verified exchange;
                                try {exchange=exchangeEvidence.verify(row,source,proof,events,exchangeInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(exchangePhases.add(exchange.coveredPhase()),Gap.SOURCE);
                                stamp=exchange.stamp();sourcePoints=exchange.points();
                            }
                            case "SUPPORT_DEVICE_EARNING" -> {
                                SupportFundDeviceEvidence.Verified device;
                                try {device=deviceEvidence.verify(row,source,proof,events,deviceInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(devicePhases.add(device.coveredPhase()),Gap.SOURCE);
                                verifiedDevices.add(row);
                                // Signed zero SIM receipts remain in source coverage without a cash replay movement.
                                if(Set.of("SUPPORT_DEVICE_EARNING_V2","SUPPORT_DEVICE_EARNING_V3").contains(source.path("schemaVersion").asText())
                                        &&events.isEmpty()&&device.points().isEmpty())continue;
                                stamp=device.stamp();sourcePoints=device.points();
                            }
                            case "SUPPORT_COMPUTE_V2_BATCH" -> {
                                ComputeV2FundEvidence.Verified batch;
                                try {batch=computeV2.verify(row,source,proof,events,deviceInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                computeV2Operations.add(batch);stamp=batch.stamp();sourcePoints=batch.points();
                            }
                            case "SUPPORT_STAKING" -> {
                                SupportFundStakingEvidence.Verified position;
                                try {position=stakingEvidence.verify(row,source,proof,events,stakingInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(stakingPhases.add(position.coveredPhase()),Gap.SOURCE);
                                for(String no:position.representedEarnings())require(linkedEarnings.add(no),Gap.SOURCE);
                                stamp=position.stamp();sourcePoints=position.points();
                            }
                            case "SUPPORT_COMMISSION" -> {
                                SupportFundCommissionEvidence.Verified commission;
                                try {commission=commissionEvidence.verify(row,source,proof,events,commissionInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(commissionPhases.add(commission.coveredPhase()),Gap.SOURCE);
                                stamp=commission.stamp();sourcePoints=commission.points();
                            }
                            case "SUPPORT_DIRECT_REFERRAL" -> {
                                SupportFundDirectReferralEvidence.Verified recovery;
                                try {recovery=directEvidence.verify(row,source,proof,events,directInput);}
                                catch(IllegalArgumentException ex){throw bad(Gap.SOURCE);}
                                require(directPhases.add(recovery.coveredPhase()),Gap.SOURCE);
                                stamp=recovery.stamp();sourcePoints=recovery.points();checkpoints=recovery.checkpoints();
                            }
                            default -> throw bad(Gap.UNSUPPORTED_SOURCE);
                        }
                        require(checkpoints.isEmpty() ||opLegs.isEmpty(),Gap.CASH_TRACE);
                        verified.add(new Operation(id,text(row,"operationKey"),parties,events,
                            sourcePoints!=null?sourcePoints:checkpoints.isEmpty()?points(opLegs,proof,journalIndex,events):List.of(),stamp,checkpoints));
                    }
                    // Source enumeration is independent of receipt enumeration; zero-cash omissions cannot hide here.
                    if(ops.stream().anyMatch(op->"SUPPORT_CREGIS_REORG".equals(op.get("businessType")))) {
                        for(var held:mapper.cregisReorgHoldings(component.stream().sorted().toList()))
                            holdings.add(new Holding(new Account(number(held,"userId"),"USDT","risk:CR-"+number(held,"incidentId")),
                                decimal(held.get("heldAmount")),"nx_cregis_reorg_resolution:"+number(held,"incidentId")));
                    }
                    for(var fact:paymentHistory.facts())if(component.contains(fact.customerId()))
                        require(represented.contains(fact.factId()),Gap.SOURCE_COVERAGE);
                    for(var entry:paymentSources.entrySet())for(var sourceRow:entry.getValue())if(component.contains(number(sourceRow,"customerId"))) {
                        if(sourceRow.containsKey("excludedEnvironment") &&flag(sourceRow.get("excludedEnvironment"))==1)continue;
                        if(!entry.getKey().name().equals(sourceRow.get("source")))continue;
                        if(decimal(sourceRow.get("amount")).signum()==0)continue;
                        String factId=switch(text(sourceRow,"kind")) {
                            case "DEPOSIT"->"DEPOSIT:"+number(sourceRow,"ledgerId");
                            case "DEVICE_PURCHASE"->"PURCHASE:"+text(sourceRow,"orderNo");
                            case "DEVICE_PURCHASE_REFUND"->"ORDER_REFUND:"+number(sourceRow,"ledgerId");
                            default->throw bad(Gap.UNSUPPORTED_SOURCE);
                        };
                        require(represented.contains(factId),Gap.SOURCE_COVERAGE);
                    }
                    for(var issue:paymentHistory.issues())if(issue.customerId()==null || component.contains(issue.customerId()))throw bad(Gap.SOURCE_COVERAGE);
                    require(purchaseRefunds.stream().filter(refund->component.contains(number(refund,"userId")))
                            .allMatch(refund->refundIntents.contains(text(refund,"intentNo"))),Gap.SOURCE_COVERAGE);
                    require(ledgers.stream().filter(ledger->component.contains(number(ledger,"userId"))
                                    && SupportPurchaseRefundFundSource.BUSINESS_TYPE.equals(ledger.get("bizType")))
                            .allMatch(ledger->refundIntents.contains(text(ledger,"bizNo"))),Gap.SOURCE_COVERAGE);
                    representedEarnings.forEach(no->require(earningsPhases.add(no+":CREDIT"),Gap.SOURCE_COVERAGE));
                    linkedEarnings.forEach(no->require(earningsPhases.contains(no+":CREDIT") &&!representedEarnings.contains(no),Gap.SOURCE_COVERAGE));
                    try {earningsEvidence.verifyCoverage(component,componentEarnings,earningsPhases);}
                    catch(IllegalArgumentException ex){throw bad(Gap.SOURCE_COVERAGE);}
                    try {
                        genesisEvidence.verifyCoverage(component,genesisInput,represented);
                        holdings.addAll(exchangeEvidence.verifyCoverage(component,exchangeInput,exchangePhases));
                        var legacyDeviceInput=computeV2Operations.isEmpty()?deviceInput:
                            new SupportFundDeviceEvidence.Inputs(computeV2.legacySources(component,deviceInput,computeV2Operations),
                                raw,ops,partyRows,legs,deviceInput.precisions());
                        deviceEvidence.verifyCoverage(component,legacyDeviceInput,devicePhases,
                            legacyDeviceInput==deviceInput?verifiedDevices:Set.of());
                        holdings.addAll(stakingEvidence.verifyCoverage(component,stakingInput,stakingPhases));
                        commissionEvidence.verifyCoverage(component,commissionInput,commissionPhases);
                        directEvidence.verifyCoverage(component,directInput,directPhases);
                    }catch(IllegalArgumentException ex){throw bad(Gap.SOURCE_COVERAGE);}
                    for(var order:withdrawalRows)if(component.contains(number(order,"userId")))
                        verifyWithdrawalCoverage(order,withdrawalPhases);
                }catch(EvidenceFailure ex) {gaps.add(ex.gap);}
                catch(IllegalArgumentException | IllegalStateException ex) {gaps.add(Gap.RECEIPT);}
                var replay=new SupportFundReplay().replay(component,verified,tail,originFacts,gaps,holdings);
                if(performance!=null && replay.state()==State.READY) {
                    componentWithdrawals.stream().filter(fact->componentRoots.contains(fact.customerId())).forEach(confirmedWithdrawals::add);
                    componentCorrections.stream().filter(fact->componentRoots.contains(fact.customerId())).forEach(confirmedCorrections::add);
                }else if(performance!=null && !replay.reasons().contains(Gap.READ_FAILED)) {
                    unresolvedWithdrawals.addAll(componentRoots);
                }
                for(long root:componentRoots) {
                    var total=replay.totals().get(root);boolean ready=replay.state()==State.READY;
                    result.add(new NetCustomer(root,ready?EvidenceState.READY:EvidenceState.UNKNOWN,
                        replay.reasons().stream().map(Enum::name).toList(),ready?total.get("USDT"):null,ready?total.get("UVT"):null));
                }
                for(var origin:replay.origins().values())if(componentRoots.contains(origin.customerId())) {
                    var at=origin.formedAt();publicOrigins.add(new ContributionOrigin(origin.contributionId(),origin.customerId(),origin.paymentFactId(),
                        at.succeededAt(),at.businessZone(),at.fractionalSecondDigits(),at.sourceReference()));
                }
                for(var change:replay.changes())if(componentRoots.contains(change.originCustomerId())) {
                    var at=change.occurredAt();publicChanges.add(new ContributionChange(change.contributionId(),change.originCustomerId(),change.currency(),change.amount(),
                        at.succeededAt(),at.businessZone(),at.fractionalSecondDigits(),at.sourceReference()));
                }
            }
            result.sort(Comparator.comparingLong(NetCustomer::customerId));
            var snapshot=new NetSnapshot(result,publicOrigins,publicChanges);
            if(performance!=null) {
                if(!unresolvedWithdrawals.isEmpty())captureSettledWithdrawals(unresolvedWithdrawals,performance,confirmedWithdrawals,
                        withdrawalRows,ops,partyIndex,legIndex,wallets,raw,ledgers,audits,banks,attempts,withdrawalPrecision,bankEvents,roundRefunds);
                confirmedWithdrawals.forEach(performance.withdrawals());
                confirmedCorrections.forEach(performance.depositCorrections());
            }
            return snapshot;
        }catch(EvidenceFailure ex) {
            if (performance != null && ex.gap == Gap.READ_FAILED) performance.readFailed().run();
            return unknown(roots,List.of(ex.gap));
        } catch(org.springframework.dao.DataAccessException | IllegalArgumentException | IllegalStateException | ArithmeticException ex) {
            if (performance != null) performance.readFailed().run();
            return unknown(roots,List.of(Gap.READ_FAILED));
        }
    }

    private static void observeWithdrawalReference(PerformanceCapture performance, Map<String, Object> row, String status) {
        if (!"USDT".equals(row.get("asset")) || flag(row.get("isDeleted")) != 0
                || !Set.of("CONFIRMED", "SUBMITTED", "REVIEW_PENDING", "EXTENDED_HOLD", "REVIEW_PASSED", "PROCESSING", "SENT",
                        "FROZEN", "REVIEW_REJECTED", "ADDRESS_INVALID", "TX_FAILED", "TX_ORPHANED", "REFUNDED").contains(status)) return;
        String rail = text(row, "chain");
        if (!CHAIN_WITHDRAWAL_NETWORKS.contains(rail) && !"BANK-VND".equals(rail)) return;
        Instant requestedAt = row.get("createdAt") == null ? null
                : time(row.get("createdAt")).atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
        Instant effectiveAt = requestedAt;
        if ("CONFIRMED".equals(status)) {
            effectiveAt = row.get("completedAt") == null ? null
                    : time(row.get("completedAt")).atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
        }
        if (effectiveAt != null && !performance.contains(effectiveAt)) return;
        BigDecimal requestedAmount = row.get("amount") == null ? null : decimal(row.get("amount"));
        performance.withdrawalReferences().accept(new WithdrawalReference(text(row, "withdrawalNo"), number(row, "userId"),
                rail, status, requestedAt, effectiveAt, requestedAmount != null && requestedAmount.signum() > 0 ? requestedAmount : null,
                row.get("actualFee") == null ? null : decimal(row.get("actualFee")),
                row.get("networkFee") == null ? null : decimal(row.get("networkFee")),
                row.get("netReceive") == null ? null : decimal(row.get("netReceive"))));
    }
    /** Keeps global directory order while grouping bounded JSON pages by component in the caller's physical snapshot. */
    private final class OperationRows {
        private final List<Long> jsonIds;
        private final int[] jsonPositions;
        private final Connection connection;
        private final Runnable batchRead;
        private final List<Map<String,Object>> rows=new ArrayList<>();
        private final Map<Long,Integer> componentByCustomer=new HashMap<>();
        private final List<List<Map<String,Object>>> byComponent=new ArrayList<>();
        private int pageStart=-1;
        private List<Map<String,Object>> page=List.of();
        private final LinkedHashMap<Integer,OperationPage> recentPages=new LinkedHashMap<>(8,0.75f,true);
        private long recentPageBytes;
        private OperationRows(List<Long> ids,List<Set<Long>> components,Map<Long,List<Long>> partyIndex,
                Connection connection,Runnable batchRead) {
            this.connection=connection;this.batchRead=batchRead;
            for(int component=0;component<components.size();component++) {
                byComponent.add(new ArrayList<>());
                for(long customer:components.get(component))componentByCustomer.put(customer,component);
            }
            var groupedIds=new TreeMap<Integer,List<Long>>();
            var groupByRow=new int[ids.size()];
            for(int i=0;i<ids.size();i++) {
                var id=ids.get(i);
                var owners=parties(id,partyIndex);
                int component=owners.isEmpty()?components.size():componentByCustomer.get(owners.get(0));
                groupByRow[i]=component;
                groupedIds.computeIfAbsent(component,key->new ArrayList<>()).add(id);
            }
            jsonIds=new ArrayList<>(ids.size());
            for(var group:groupedIds.values())jsonIds.addAll(group);
            jsonPositions=new int[ids.size()];
            for(int from=0;from<jsonIds.size();from+=OPERATION_JSON_BATCH) {
                int end=Math.min(from+OPERATION_JSON_BATCH,jsonIds.size());
                jsonIds.subList(from,end).sort(Long::compareTo);
                for(int position=from;position<end;position++)
                    jsonPositions[Collections.binarySearch(ids,jsonIds.get(position))]=position;
            }
            for(int from=0;from<ids.size();from+=OPERATION_DIRECTORY_BATCH) {
                var pageIds=ids.subList(from,Math.min(from+OPERATION_DIRECTORY_BATCH,ids.size()));
                var directory=mapper.operationDirectory(pageIds);
                require(directory.stream().map(row->number(row,"id")).toList().equals(pageIds),Gap.RECEIPT);
                for(var header:directory) {
                    int index=rows.size();
                    rows.add(new AbstractMap<>() {
                        @Override public Object get(Object key) {
                            return jsonField(key)?full(index).get(key):header.get(key);
                        }
                        @Override public boolean containsKey(Object key) {
                            return jsonField(key)?full(index).containsKey(key):header.containsKey(key);
                        }
                        @Override public Set<Entry<String,Object>> entrySet() {
                            return Collections.unmodifiableMap(full(index)).entrySet();
                        }
                    });
                    // All participants of an operation share one component. Keep directory order, not JSON page order.
                    int group=groupByRow[index];
                    if(group<byComponent.size())byComponent.get(group).add(rows.get(index));
                }
                batchRead.run();
            }
        }
        private List<List<Map<String,Object>>> groupJournal(List<Map<String,Object>> raw) {
            var groups=new ArrayList<List<Map<String,Object>>>(byComponent.size());
            for(int i=0;i<byComponent.size();i++)groups.add(new ArrayList<>());
            for(var row:raw) {
                Object next=row.get("newUserId"),prior=row.get("oldUserId");
                // Non-BIGINT or missing IDs must still go through the original per-component
                // short-circuit and error handling, including old IDs on rows owned by this component.
                if(!(next instanceof Long) || prior!=null && !(prior instanceof Long))return null;
                var current=componentByCustomer.get(next);
                var previous=componentByCustomer.get(prior);
                if(current!=null)groups.get(current).add(row);
                if(previous!=null && !previous.equals(current))groups.get(previous).add(row);
            }
            return groups;
        }
        private Map<String,Object> full(int index) {
            int position=jsonPositions[index];
            int start=position/OPERATION_JSON_BATCH*OPERATION_JSON_BATCH;
            if(start!=pageStart) {
                require(snapshot()==connection,Gap.READ_FAILED);
                var cached=recentPages.get(start);
                if(cached!=null) {
                    page=cached.rows();pageStart=start;
                    batchRead.run();
                    return page.get(position-pageStart);
                }
                var pageIds=jsonIds.subList(start,Math.min(start+OPERATION_JSON_BATCH,jsonIds.size()));
                // Each mapper query flushes MyBatis local rows before loading the next page.
                page=List.of();pageStart=-1;
                var fetched=mapper.operations(pageIds);
                require(snapshot()==connection,Gap.READ_FAILED);
                require(fetched.stream().map(row->number(row,"id")).toList().equals(pageIds),Gap.RECEIPT);
                long bytes=256L;
                for(var row:fetched) {
                    bytes+=2048L;
                    for(var value:row.values())if(value instanceof String text)bytes+=4L*text.length();
                }
                if(bytes>OPERATION_JSON_CACHE_BYTES) {
                    recentPages.clear();recentPageBytes=0;
                }else {
                    while(recentPages.size()>=OPERATION_JSON_CACHE_PAGES ||recentPageBytes+bytes>OPERATION_JSON_CACHE_BYTES) {
                        var oldest=recentPages.entrySet().iterator();var entry=oldest.next();
                        recentPageBytes-=entry.getValue().bytes();oldest.remove();
                    }
                    recentPages.put(start,new OperationPage(fetched,bytes));recentPageBytes+=bytes;
                }
                page=fetched;pageStart=start;
                batchRead.run();
            }
            return page.get(position-pageStart);
        }
        private record OperationPage(List<Map<String,Object>> rows,long bytes) { }
        private boolean jsonField(Object key) {
            return "orderedEventsJson".equals(key)||"sourceSnapshotJson".equals(key)||"sourceProofJson".equals(key);
        }
    }
    private Map<String,Integer> earningsPrecisions() {
        var precisions=new HashMap<String,Integer>();
        for(var row:mapper.earningsTimePrecisions()) {
            String key=text(row,"tableName")+"."+text(row,"columnName");long precision=number(row,"precision");
            require(precision>=0 &&precision<=6 &&precisions.put(key,(int)precision)==null,Gap.SOURCE);
        }
        return Map.copyOf(precisions);
    }
    private Map<Map<String,Object>,List<Event>> validateRaw(Set<Long> component,List<Map<String,Object>> wallets,List<Map<String,Object>> raw,
            List<Map<String,Object>> ops,Map<Long,List<Long>> partyIndex,Map<Long,List<Map<String,Object>>> legIndex,
            SupportFundBirthReadFacade.Evidence births,Map<Long,Cash> tails) {
        var covered=new HashSet<String>();
        var decoded=new IdentityHashMap<Map<String,Object>,List<Event>>();
        for(var op:ops) {
            var parties=parties(number(op,"id"),partyIndex);require(component.containsAll(parties),Gap.RAW_BINDING);
            var opLegs=legs(number(op,"id"),legIndex);
            decoded.put(op,codec.decodeReceipt(op,parties,opLegs));
            for(var leg:opLegs)require(covered.add(legKey(leg)),Gap.RAW_BINDING);
        }
        for(long customer:component) {
            var current=wallets.stream().filter(row->number(row,"userId")==customer).toList();require(current.size()==1,Gap.WALLET);
            var wallet=current.get(0);var tuple=SupportFundJournalBindingService.tuple(wallet,"");
            require(tuple.sandbox()==0 && tuple.isDeleted()==0,Gap.WALLET);
            String incarnation=text(wallet,"incarnation");long revision=number(wallet,"revision");
            var history=raw.stream().filter(row->number(row,"newUserId")==customer || row.get("oldUserId")!=null && number(row,"oldUserId")==customer
                || number(row,"newId")==tuple.id() ||row.get("oldId")!=null && number(row,"oldId")==tuple.id()).toList();
            require(history.size()==revision+1,Gap.RAW_HISTORY);
            SupportFundJournalBindingService.Tuple previous=null;
            for(int index=0;index<history.size();index++) {
                var row=history.get(index);require(incarnation.equals(row.get("incarnation")) && number(row,"revision")==index
                    && RAW_SHA.equals(row.get("protocolSha256")),Gap.RAW_HISTORY);
                require(covered.remove(legKey(row)),Gap.RAW_BINDING);
                var next=SupportFundJournalBindingService.tuple(row,"new");
                require(next.id()==tuple.id() && next.userId()==customer && next.sandbox()==0 && next.isDeleted()==0
                    && next.createdAt().equals(tuple.createdAt()),Gap.RAW_HISTORY);
                if(index==0) {
                    require("NEW_ZERO".equals(row.get("observation")) && next.version()==0 && zero(next),Gap.AUTH_BIRTH);
                    for(String field:List.of("Id","UserId","UsdtAvailable","NexAvailable","PendingWithdraw","CregisRiskHeld","Version","Sandbox","IsDeleted","CreatedAt"))
                        require(row.get("old"+field)==null,Gap.AUTH_BIRTH);
                    authBirth(customer,incarnation,row,ops,partyIndex,legIndex,births);
                }else require("CHANGE".equals(row.get("observation")) && previous.equals(SupportFundJournalBindingService.tuple(row,"old"))
                    && !previous.equals(next),Gap.RAW_HISTORY);
                previous=next;
            }
            require(tuple.equals(previous),Gap.RAW_HISTORY);tails.put(customer,cash(tuple));
        }
        require(covered.isEmpty(),Gap.RAW_BINDING);
        return decoded;
    }
    private void authBirth(long customer,String incarnation,Map<String,Object> raw,List<Map<String,Object>> ops,
            Map<Long,List<Long>> partyIndex,Map<Long,List<Map<String,Object>>> legIndex,SupportFundBirthReadFacade.Evidence births) {
        var candidates=ops.stream().filter(op->"AUTH_FUND_BIRTH".equals(op.get("businessType"))
            &&parties(number(op,"id"),partyIndex).contains(customer)).toList();require(candidates.size()==1,Gap.AUTH_BIRTH);
        var op=candidates.get(0);var source=codec.read(text(op,"sourceSnapshotJson"));var proof=codec.read(text(op,"sourceProofJson"));
        require("REGISTERED".equals(op.get("phase")) && "nx_event_outbox".equals(op.get("sourceTable"))
            &&("AUTH_FUND_BIRTH:"+customer).equals(op.get("operationKey"))
            &&parties(number(op,"id"),partyIndex).equals(List.of(customer)),Gap.AUTH_BIRTH);
        keys(source,Set.of("creator","customerId","customerCreatedAt","sandbox","isDeleted","eventId","outboxId","eventTs","aggregateType","eventName","schemaRevision","actualUserInsert","expectedWalletIncarnation","wallet","birthJournal"));
        keys(proof,Set.of("protocol","sourceEnvironment","actualAuthInsertTokenVerified","registrationOutboxReadbackVerified","customerIds"));
        require(number(source.path("sandbox"),Gap.AUTH_BIRTH)==0
            &&number(source.path("isDeleted"),Gap.AUTH_BIRTH)==0
            &&number(source.path("actualUserInsert"),Gap.AUTH_BIRTH)==1
            &&"USER_REGISTRATION".equals(source.path("aggregateType").asText()) &&"auth.register_completed".equals(source.path("eventName").asText())
            &&"PRODUCTION".equals(proof.path("sourceEnvironment").asText()) &&proof.path("customerIds").isArray()
            &&proof.path("customerIds").size()==1
            &&number(proof.path("customerIds").get(0),Gap.AUTH_BIRTH)==customer,Gap.AUTH_BIRTH);
        for(String field:List.of("id","userId","usdtAvailable","nexAvailable","pendingWithdraw","cregisRiskHeld","version","sandbox","isDeleted","createdAt")) {
            String cap=Character.toUpperCase(field.charAt(0))+field.substring(1);
            require(walletFieldEquals(field,source.path("wallet").path(field),raw.get("new"+cap)),Gap.AUTH_BIRTH);
        }
        require(incarnation.equals(source.path("wallet").path("incarnation").asText())
            &&number(source.path("wallet").path("revision"),Gap.AUTH_BIRTH)==0,Gap.AUTH_BIRTH);
        var legs=legs(number(op,"id"),legIndex);require(legs.size()==1 && incarnation.equals(legs.get(0).get("incarnation")) && number(legs.get(0),"revision")==0,Gap.AUTH_BIRTH);
        var identities=births.customers().stream().filter(row->number(row,"id")==customer).toList();require(identities.size()==1,Gap.AUTH_BIRTH);
        var identity=identities.get(0);
        require(flag(identity.get("sandbox"))==0 && flag(identity.get("isDeleted"))==0 && "ACTIVE".equals(identity.get("status"))
            && time(identity.get("createdAt")).equals(parseTime(source.path("customerCreatedAt")))
            &&number(source.path("customerId"),Gap.AUTH_BIRTH)==customer
            &&incarnation.equals(source.path("expectedWalletIncarnation").asText())
            &&"AUTH_NEW_ACCOUNT_REGISTRATION".equals(source.path("creator").asText())
            &&"AUTH_FUND_BIRTH_V1".equals(proof.path("protocol").asText()),Gap.AUTH_BIRTH);
        String eventId=source.path("eventId").asText();require(eventId.equals(op.get("sourceKey")),Gap.AUTH_BIRTH);
        var events=births.registrationEvents().stream().filter(row->String.valueOf(customer).equals(row.get("aggregateId"))).toList();
        require(events.size()==1,Gap.AUTH_BIRTH);var event=events.get(0);
        require(eventId.equals(event.get("eventId")) &&number(event,"id")==number(source.path("outboxId"),Gap.AUTH_BIRTH)
            &&number(event,"schemaRevision")==number(source.path("schemaRevision"),Gap.AUTH_BIRTH) &&number(event,"schemaRevision")>0
            &&"USER_REGISTRATION".equals(event.get("aggregateType"))
            &&"auth.register_completed".equals(event.get("eventType")) &&"auth.register_completed".equals(event.get("eventName"))
            &&truth(event.get("serverAuthoritative")) &&truth(event.get("schemaRegistered")) &&truth(event.get("analyticsEvent"))
            &&flag(event.get("isDeleted"))==0 &&time(event.get("eventTs")).equals(parseTime(source.path("eventTs"))),Gap.AUTH_BIRTH);
        var payload=codec.read(text(event,"payload"));require(number(payload.path("userId"),Gap.AUTH_BIRTH)==customer
            &&number(payload.path("user_id"),Gap.AUTH_BIRTH)==customer
            &&eventId.equals(payload.path("event_id").asText()) &&"auth.register_completed".equals(payload.path("event_name").asText())
            &&payload.path("is_server_authoritative").isBoolean() &&payload.path("is_server_authoritative").booleanValue()
            &&number(payload.path("schema_revision"),Gap.AUTH_BIRTH)==number(event,"schemaRevision"),Gap.AUTH_BIRTH);
        require(codec.canonical(source).path("birthJournal").equals(tree(raw)),Gap.AUTH_BIRTH);
    }
    private Stamp payment(Map<String,Object> op,JsonNode source,JsonNode proof,List<Event> events,SupportPaymentFacts.Snapshot history,
            List<Map<String,Object>> ledgers,
            Map<SupportPaymentFacts.Source,List<Map<String,Object>>> sources,List<Map<String,Object>> audits,
            List<Map<String,Object>> trials,List<Map<String,Object>> earnings,Set<String> representedEarnings,
            Map<String,String> origins,Set<String> represented,TrialRefundInputs trialRefunds) {
        require("SETTLED".equals(op.get("phase")) && "SUPPORT_PAYMENT_FUND_V1".equals(source.path("schemaVersion").asText()),Gap.SOURCE);
        var sourceKeys=new HashSet<>(Set.of("schemaVersion","customerId","factId","source","stableBusinessKey","sourcePartition","orderNo","amount","currency","succeededAt","settledSource","freshLedger","rewards","rewardLedgers","trialSource"));
        if("ORDER_REFUND".equals(source.path("source").asText()))sourceKeys.add("originalPurchase");keys(source,sourceKeys);
        keys(proof,Set.of("schemaVersion","sourceAuthority","cashBefore","cashAfter","cashTrace","originalConsume","originalFundEvidence"));
        String factId=source.path("factId").asText();long customer=source.path("customerId").longValue();
        boolean trial="TRIAL_CONVERT".equals(source.path("source").asText());
        if(trial &&source.path("amount").isNumber() &&source.path("amount").decimalValue().signum()==0)
            return zeroTrial(op,source,proof,events,sources,audits,trials,earnings,ledgers,representedEarnings,represented,trialRefunds);
        var facts=history.facts().stream().filter(f->f.customerId()==customer &&factId.equals(f.factId())).toList();require(facts.size()==1,Gap.SOURCE);
        var fact=facts.get(0);require(represented.add(factId),Gap.SOURCE);
        require(fact.source().name().equals(source.path("source").asText()) &&fact.sourceBusinessId().equals(source.path("stableBusinessKey").asText())
            &&fact.currency().equals(source.path("currency").asText()) &&source.path("amount").isNumber()
            &&fact.amount().compareTo(source.path("amount").decimalValue())==0 &&fact.succeededAt().equals(parseTime(source.path("succeededAt"))),Gap.SOURCE);
        if(!trial)require(source.path("rewards").isArray() &&source.path("rewards").isEmpty()
            &&source.path("rewardLedgers").isArray() &&source.path("rewardLedgers").isEmpty()
            &&source.path("trialSource").isNull(),Gap.UNSUPPORTED_SOURCE);
        require(!events.isEmpty(),Gap.SOURCE);Event event=events.get(0);
        String key="PAYMENT:"+fact.source()+":"+sha(fact.source()+"|"+(source.path("sourcePartition").isNull()?"":source.path("sourcePartition").asText())+"|"+factId);
        require(key.equals(op.get("operationKey")),Gap.SOURCE);
        String table=switch(fact.source()) {
            case DEPOSIT_ORDER->"nx_deposit_order";case CARD_TOPUP->"nx_payment_record";case VIETQR->"nx_vietqr_reconciliation";
            case HDPAY->"nx_hdpay_payin_order";case TRIAL_CONVERT->"nx_trial_claim";
            case WALLET_ORDER,TRADE_IN,CAPACITY_KEEP,ORDER_REFUND->"nx_order";default->throw bad(Gap.UNSUPPORTED_SOURCE);
        };
        require(table.equals(op.get("sourceTable")) &&(fact.source()+":"+sha(fact.sourceBusinessId()+"|"
            +(source.path("sourcePartition").isNull()?"":source.path("sourcePartition").asText()))).equals(op.get("sourceKey")),Gap.SOURCE);
        var matchingLedgers=ledgers.stream().filter(row->number(row,"id")==fact.ledgerId()).toList();
        require(matchingLedgers.size()==1 &&nodeEquals(source.path("freshLedger"),matchingLedgers.get(0)),Gap.SOURCE);
        var actualSources=sources.getOrDefault(fact.source(),List.of()).stream().filter(row->number(row,"customerId")==customer
            &&number(row,"ledgerId")==fact.ledgerId()).toList();
        require(actualSources.size()==1 &&nodeEquals(source.path("settledSource"),actualSources.get(0)),Gap.SOURCE);
        if(fact.kind()==SupportPaymentFacts.Kind.DEVICE_PURCHASE) {
            var sourceAudits=audits.stream().filter(row->auditIdentity(row,"customerId")==customer &&Objects.equals(fact.orderNo(),row.get("orderNo"))
                &&number(row,"validDigest")==1 &&auditIdentity(row,"actorId")==customer &&"USER".equals(row.get("actorType"))
                &&"SUCCESS".equals(row.get("result")) &&nodeEquals(proof.path("sourceAuthority"),row)).toList();
            require(sourceAudits.size()==1,Gap.SOURCE);
        }else require(nodeEquals(proof.path("sourceAuthority"),actualSources.get(0)),Gap.SOURCE);
        require("SUPPORT_PAYMENT_FUND_V1".equals(proof.path("schemaVersion").asText()),Gap.SOURCE);
        Action action=switch(fact.kind()) {case DEPOSIT->Action.DEPOSIT;case DEVICE_PURCHASE->Action.CONSUME;case DEVICE_PURCHASE_REFUND->Action.REFUND;case CONSUMPTION->throw bad(Gap.UNSUPPORTED_SOURCE);};
        String id=action==Action.CONSUME?"CONSUME:"+factId:action+":"+key;
        var account=new Account(customer,fact.currency(),"available");
        var expected=new Event(id,action,action==Action.CONSUME?account:null,action==Action.DEPOSIT?account:null,
            action==Action.REFUND?"CONSUME:"+fact.originalFactId():null,fact.amount(),null);
        require(expected.equals(event),Gap.SOURCE);origins.put(id,factId);
        require(proof.path("cashTrace").isArray() &&proof.path("cashTrace").size()>0
            &&("nx_wallet_ledger:"+fact.ledgerId()).equals(proof.path("cashTrace").get(0).path("sourceId").asText()),Gap.SOURCE);
        if(action==Action.REFUND) {
            var original=history.facts().stream().filter(f->f.customerId()==customer &&fact.originalFactId().equals(f.factId())).toList();
            require(original.size()==1 &&("CONSUME:"+fact.originalFactId()).equals(proof.path("originalConsume").asText()),Gap.ORIGIN);
            var purchase=original.get(0);var originalSnapshot=new LinkedHashMap<String,Object>();
            originalSnapshot.put("factId",purchase.factId());originalSnapshot.put("customerId",purchase.customerId());originalSnapshot.put("source",purchase.source().name());
            originalSnapshot.put("stableBusinessKey",purchase.sourceBusinessId());originalSnapshot.put("orderNo",purchase.orderNo());originalSnapshot.put("currency",purchase.currency());
            originalSnapshot.put("amount",purchase.amount());originalSnapshot.put("ledgerId",purchase.ledgerId());originalSnapshot.put("succeededAt",purchase.succeededAt());
            require(nodeEquals(source.path("originalPurchase"),originalSnapshot),Gap.ORIGIN);
        }else require(proof.path("originalConsume").isNull() &&proof.path("originalFundEvidence").isNull(),Gap.SOURCE);
        if(trial) {
            var expectedEvents=new ArrayList<Event>();expectedEvents.add(expected);
            expectedEvents.addAll(trialRewards(source,trials,earnings,ledgers,representedEarnings,proof.path("cashBefore").path("id").longValue(),proof.path("sourceAuthority"),trialRefunds));
            require(expectedEvents.equals(events),Gap.SOURCE);
        }else require(events.size()==1,Gap.SOURCE);
        require(history.issues().stream().noneMatch(issue->issue.customerId()==null ||issue.customerId()==customer),Gap.SOURCE);
        return new Stamp(factId,fact.succeededAt(),history.businessZone(),fact.fractionalSecondDigits());
    }
    private Stamp zeroTrial(Map<String,Object> op,JsonNode source,JsonNode proof,List<Event> events,
            Map<SupportPaymentFacts.Source,List<Map<String,Object>>> sources,List<Map<String,Object>> audits,
            List<Map<String,Object>> trials,List<Map<String,Object>> earnings,List<Map<String,Object>> ledgers,
            Set<String> representedEarnings,Set<String> represented,TrialRefundInputs trialRefunds) {
        long customer=source.path("customerId").longValue();String factId=source.path("factId").asText();String order=source.path("orderNo").asText();
        String key=source.path("stableBusinessKey").asText(),partition=source.path("sourcePartition").isNull()?"":source.path("sourcePartition").asText();
        require(("PURCHASE:"+order).equals(factId) &&represented.add(factId) &&source.path("freshLedger").isNull()
            &&"USDT".equals(source.path("currency").asText()) &&"nx_trial_claim".equals(op.get("sourceTable"))
            &&("PAYMENT:TRIAL_CONVERT:"+sha("TRIAL_CONVERT|"+partition+"|"+factId)).equals(op.get("operationKey"))
            &&("TRIAL_CONVERT:"+sha(key+"|"+partition)).equals(op.get("sourceKey")),Gap.SOURCE);
        require(proof.path("cashTrace").isArray() &&proof.path("cashTrace").size()>0
            &&("nx_trial_claim:"+source.path("trialSource").path("claimId").longValue()).equals(proof.path("cashTrace").get(0).path("sourceId").asText())
            &&proof.path("originalConsume").isNull() &&proof.path("originalFundEvidence").isNull(),Gap.SOURCE);
        var actual=sources.getOrDefault(SupportPaymentFacts.Source.TRIAL_CONVERT,List.of()).stream().filter(row->number(row,"customerId")==customer
            &&order.equals(row.get("orderNo"))).toList();require(actual.size()==1 &&nodeEquals(source.path("settledSource"),actual.get(0)),Gap.SOURCE);
        require(decimal(actual.get(0).get("amount")).signum()==0 &&source.path("succeededAt").isTextual(),Gap.SOURCE);
        var authority=audits.stream().filter(row->auditIdentity(row,"customerId")==customer &&order.equals(row.get("orderNo"))
            &&number(row,"validDigest")==1 &&auditIdentity(row,"actorId")==customer &&"USER".equals(row.get("actorType"))
            &&"SUCCESS".equals(row.get("result")) &&nodeEquals(proof.path("sourceAuthority"),row)).toList();require(authority.size()==1,Gap.SOURCE);
        require(trialRewards(source,trials,earnings,ledgers,representedEarnings,proof.path("cashBefore").path("id").longValue(),proof.path("sourceAuthority"),trialRefunds).equals(events),Gap.SOURCE);
        return null;
    }
    private List<Event> trialRewards(JsonNode source,List<Map<String,Object>> trials,List<Map<String,Object>> earnings,
            List<Map<String,Object>> ledgers,Set<String> represented,long walletId,JsonNode authority,TrialRefundInputs refunds) {
        long customer=source.path("customerId").longValue();String key=source.path("stableBusinessKey").asText();
        require(key.endsWith(":CHARGE"),Gap.SOURCE);String claim=key.substring(0,key.length()-7);
        var candidates=trials.stream().filter(row->number(row,"customerId")==customer &&claim.equals(row.get("claimNo"))).toList();
        require(candidates.size()==1,Gap.SOURCE);var trial=candidates.get(0);
        SupportPaymentFacts.Fact refund=null;
        if(!nodeEquals(source.path("trialSource"),trial)) {
            refund=trialRefund(source,trial,refunds);
            trial=new LinkedHashMap<>(trial);trial.put("paymentStatus","PAID");trial.put("deviceStatus","ACTIVE");trial.put("ownershipStatus","OWNED");
        }
        require(nodeEquals(source.path("trialSource"),trial),Gap.SOURCE);
        require("REDEEMED".equals(trial.get("claimStatus")) &&"TRIAL_CONVERT".equals(trial.get("orderType"))
            &&"PAID".equals(trial.get("paymentStatus")) &&"PRODUCTION".equals(trial.get("deviceEnvironment"))
            &&"TRIAL".equals(trial.get("sourceChannel")) &&"ACTIVE".equals(trial.get("deviceStatus"))
            &&"OWNED".equals(trial.get("ownershipStatus")) &&"ACTIVE".equals(trial.get("userStatus"))
            &&decimal(trial.get("chargeUsdt")).compareTo(source.path("amount").decimalValue())==0
            &&decimal(trial.get("amountUsdt")).compareTo(source.path("amount").decimalValue())==0
            &&time(trial.get("paidAt")).equals(parseTime(source.path("succeededAt"))) &&trial.get("settledAt")!=null,Gap.SOURCE);
        for(String flag:List.of("userSandbox","userDeleted","claimDeleted","deviceDeleted","orderDeleted"))require(flag(trial.get(flag))==0,Gap.SOURCE);
        require(source.path("rewards").isArray() &&source.path("rewardLedgers").isArray()
            &&source.path("rewards").size()==source.path("rewardLedgers").size(),Gap.SOURCE);
        var events=new ArrayList<Event>();var assets=new HashSet<String>();int index=0;
        for(var reward:source.path("rewards")) {
            keys(reward,Set.of("entryNo","customerId","sourceType","sourceRef","currency","amount","bucket","status","sourceEnvironment","isDeleted","recoveredAmount","sourceWalletId","debitBaseline"));
            String no=reward.path("entryNo").asText(),asset=reward.path("currency").asText();require(assets.add(asset) &&represented.add(no),Gap.SOURCE);
            var entries=earnings.stream().filter(row->no.equals(row.get("entryNo")) &&number(row,"userId")==customer).toList();require(entries.size()==1,Gap.SOURCE);var entry=entries.get(0);
            for(String field:List.of("entryNo","sourceType","sourceRef","amount","status","sourceEnvironment","isDeleted","sourceWalletId","debitBaseline")) {
                if("isDeleted".equals(field))require(number(reward.path(field),Gap.SOURCE)==flag(entry.get(field)),Gap.SOURCE);
                else require(nodeEquals(reward.path(field),entry.get(field)),Gap.SOURCE);
            }
            String originalBucket=reward.path("bucket").asText();
            require(reward.path("recoveredAmount").isNumber() &&reward.path("recoveredAmount").decimalValue().signum()==0
                &&Set.of("withdrawable","pending_review","bonus_locked").contains(originalBucket),Gap.SOURCE);
            require(nodeEquals(reward.path("customerId"),entry.get("userId")) &&asset.equals(entry.get("asset"))
                &&"ACTIVE".equals(entry.get("status")) &&"PRODUCTION".equals(entry.get("sourceEnvironment")) &&flag(entry.get("isDeleted"))==0
                &&number(entry,"sourceWalletId")==walletId
                &&decimal(entry.get("recoveredAmount")).signum()>=0
                &&decimal(entry.get("recoveredAmount")).compareTo(decimal(entry.get("amount")))<=0,Gap.SOURCE);
            if(entry.get("releasedAt")==null)require(originalBucket.equals(entry.get("bucket")) &&entry.get("releaseSource")==null,Gap.SOURCE);
            else require(Set.of("pending_review","bonus_locked").contains(originalBucket) &&"withdrawable".equals(entry.get("bucket"))
                &&Set.of("manual","attest").contains(entry.get("releaseSource")),Gap.SOURCE);
            String suffix=asset.equals("USDT")?":REMAINDER":":NEX",type=asset.equals("USDT")?"H2_TRIAL_REMAINDER":"H2_TRIAL_BONUS";
            require(Set.of("USDT","UVT").contains(asset) &&(claim+suffix).equals(entry.get("sourceRef")) &&type.equals(entry.get("sourceType")),Gap.SOURCE);
            BigDecimal amount=decimal(entry.get("amount"));require(amount.signum()>0
                &&amount.compareTo(decimal(trial.get(asset.equals("USDT")?"remainderUsdt":"shadowNex")))==0,Gap.SOURCE);
            var sourceLedger=ledgers.stream().filter(row->(claim+suffix).equals(row.get("businessId")) &&number(row,"customerId")==customer).toList();
            require(sourceLedger.size()==1 &&nodeEquals(source.path("rewardLedgers").get(index++),sourceLedger.get(0)),Gap.SOURCE);var ledger=sourceLedger.get(0);
            require("TRIAL_BONUS".equals(ledger.get("ledgerType")) &&"POSTED".equals(ledger.get("status")) &&"IN".equals(ledger.get("direction"))
                &&asset.equals(ledger.get("currency")) &&flag(ledger.get("deleted"))==0 &&amount.compareTo(decimal(ledger.get("amount")))==0,Gap.SOURCE);
            events.add(new Event("EARNINGS:"+no,"withdrawable".equals(originalBucket)?Action.EARNINGS:Action.PROTECTED_EARNINGS,
                null,new Account(customer,asset,"available"),null,amount,null));
        }
        for(String asset:List.of("USDT","UVT"))require(decimal(trial.get(asset.equals("USDT")?"remainderUsdt":"shadowNex")).signum()==0?!assets.contains(asset):assets.contains(asset),Gap.SOURCE);
        if(refund!=null &&"FULL_TERM_ON_CONVERSION".equals(codec.readCurrentProof(authority.path("detail").asText()).path("settlementPolicy").asText()))
            for(var reward:source.path("rewards"))require(refunds.recoveries().put(reward.path("entryNo").asText(),
                new SupportFundEarningsEvidence.TrialRecovery(source,authority,reward,refund))==null,Gap.SOURCE);
        return List.copyOf(events);
    }
    private SupportPaymentFacts.Fact trialRefund(JsonNode source,Map<String,Object> trial,TrialRefundInputs input) {
        long customer=source.path("customerId").longValue();String order=source.path("orderNo").asText();var frozen=source.path("trialSource");
        require("PAID".equals(frozen.path("paymentStatus").asText()) &&"ACTIVE".equals(frozen.path("deviceStatus").asText())
            &&"OWNED".equals(frozen.path("ownershipStatus").asText()) &&"REFUNDED".equals(trial.get("paymentStatus"))
            &&"DEACTIVATED".equals(trial.get("deviceStatus")) &&"REFUNDED".equals(trial.get("ownershipStatus")),Gap.SOURCE);
        var coverage=input.history().customerCoverage().stream().filter(row->row.customerId()==customer &&row.source()==SupportPaymentFacts.Source.ORDER_REFUND).toList();
        require(coverage.size()==1 &&coverage.get(0).historyStatus()==SupportPaymentFacts.Status.READY
            &&coverage.get(0).refundStatus()==SupportPaymentFacts.Status.READY &&coverage.get(0).historicalEnvironmentStatus()==SupportPaymentFacts.Status.READY
            &&coverage.get(0).supportedFrom()!=null &&coverage.get(0).reasons().isEmpty()
            &&input.history().issues().stream().noneMatch(issue->issue.customerId()==null ||issue.customerId()==customer),Gap.SOURCE);
        var orders=input.orders().stream().filter(row->number(row,"customerId")==customer &&order.equals(row.get("orderNo"))).toList();
        require(orders.size()==1 &&number(orders.get(0),"orderId")==number(trial,"orderId") &&flag(orders.get(0).get("isDeleted"))==0
            &&"TRIAL_CONVERT".equals(orders.get(0).get("orderType")) &&"REFUNDED".equals(orders.get(0).get("paymentStatus"))
            &&"REFUNDED".equals(orders.get(0).get("orderStatus")),Gap.SOURCE);
        var facts=input.history().facts().stream().filter(fact->fact.customerId()==customer &&fact.source()==SupportPaymentFacts.Source.ORDER_REFUND
            &&order.equals(fact.orderNo())).toList();
        require(facts.size()==1,Gap.SOURCE);var refund=facts.get(0);
        require(refund.kind()==SupportPaymentFacts.Kind.DEVICE_PURCHASE_REFUND &&refund.ledgerId()>0
            &&source.path("factId").asText().equals(refund.originalFactId()) &&"USDT".equals(refund.currency())
            &&source.path("amount").isNumber() &&source.path("amount").decimalValue().signum()>0
            &&refund.amount().signum()>0 &&source.path("amount").decimalValue().compareTo(refund.amount())>=0
            &&!refund.succeededAt().withNano(0).isBefore(parseTime(source.path("succeededAt")).withNano(0)),Gap.SOURCE);
        return refund;
    }
    private Map<String,WithdrawalRefundFact> withdrawalRoundRefunds(List<Map<String,Object>> orders) {
        var byCustomer=new HashMap<Long,List<String>>();
        for(var order:orders)if(withdrawalAttempt(order)>1)
            byCustomer.computeIfAbsent(number(order,"userId"),key->new ArrayList<>()).add(text(order,"withdrawalNo"));
        var facts=new HashMap<String,WithdrawalRefundFact>();
        for(var entry:byCustomer.entrySet())for(var fact:appWithdrawals.withdrawalRefundFacts(entry.getKey(),entry.getValue())) {
            String key=SupportWithdrawalFundSourceService.roundKey(fact.withdrawalNo(),fact.payoutAttemptNo());
            require(facts.putIfAbsent(key,fact)==null,Gap.SOURCE);
        }
        return facts;
    }

    // Net contribution needs the entire component's allocation history. Performance needs the
    // actual wallet debit and settlement of this order. Never publish a partially checked attempt.
    private void captureSettledWithdrawals(Set<Long> roots,PerformanceCapture performance,List<ConfirmedWithdrawal> confirmed,
            List<Map<String,Object>> orders,List<Map<String,Object>> ops,Map<Long,List<Long>> partyIndex,
            Map<Long,List<Map<String,Object>>> legIndex,List<Map<String,Object>> wallets,List<Map<String,Object>> raw,
            List<Map<String,Object>> ledgers,List<Map<String,Object>> audits,List<Map<String,Object>> banks,
            List<Map<String,Object>> attempts,Integer precision,Map<String,List<BankSettlementEvent>> bankEvents,
            Map<String,WithdrawalRefundFact> roundRefunds) {
        var candidates=orders.stream().filter(order->roots.contains(number(order,"userId"))
                && "CONFIRMED".equals(order.get("status")) && "USDT".equals(order.get("asset")) && flag(order.get("isDeleted"))==0
                && order.get("completedAt")!=null && performance.contains(time(order.get("completedAt"))
                        .atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant())).toList();
        if(candidates.isEmpty())return;
        var owners=new HashSet<Long>();
        var byOrder=new HashMap<String,List<Map<String,Object>>>();
        for(var order:candidates) {
            owners.add(number(order,"userId"));
            byOrder.put(text(order,"withdrawalNo"),new ArrayList<>());
        }
        for(var op:ops) {
            var matches=byOrder.get(op.get("sourceKey"));
            if(matches!=null && "nx_withdrawal_order".equals(op.get("sourceTable")))matches.add(op);
        }
        var journal=raw.stream().filter(row->owners.contains(number(row,"newUserId")))
                .collect(java.util.stream.Collectors.groupingBy(SupportFundReadService::legKey));
        var refundsByCustomer=new HashMap<Long,Set<String>>();
        for(var row:ledgers)if("IN".equals(row.get("direction")) && row.get("bizNo") instanceof String biz
                && (biz.startsWith("D2-") || biz.endsWith(":REFUND")) && owners.contains(number(row,"userId"))
                && ("POSTED".equals(row.get("status")) || "SUCCESS".equals(row.get("status"))) && flag(row.get("isDeleted"))==0)
            refundsByCustomer.computeIfAbsent(number(row,"userId"),id->new HashSet<>()).add(biz);
        var missing=new EnumMap<Gap,Integer>(Gap.class);
        for(var order:candidates) {
            String no=text(order,"withdrawalNo");
            long customer=number(order,"userId");
            // Materialize the lazy JSON pages outside the per-order validation boundary. Read and
            // lease failures must still abort the sample, not become a missing settlement.
            var operations=byOrder.get(no).stream()
                    .<Map<String,Object>>map(LinkedHashMap::new).toList();
            try {
                int current=withdrawalAttempt(order);
                require(operations.size()==2L*current && !time(order.get("createdAt")).isAfter(time(order.get("completedAt"))),Gap.SOURCE_COVERAGE);
                // A posted payout or review refund conflicts with success for this round only.
                var refunds=refundsByCustomer.getOrDefault(customer,Set.of());
                String key=SupportWithdrawalFundSourceService.roundKey(no,current);
                String review=(current==1?"":"R"+current+"-")+no.trim().replaceAll("[^A-Za-z0-9_.-]","-");
                require(!roundRefunds.containsKey(key) && !refunds.contains(key+":PAYOUT:USDT:REFUND")
                        && !refunds.contains(key+":PAYOUT:NEX:REFUND") && !refunds.contains("D2-REFUND-"+(review.length()>86?sha(review):review))
                        && !refunds.contains("D2-NEX-REFUND-"+(review.length()>82?sha(review):review)),Gap.SOURCE);
                List<WithdrawalStep> steps;
                try {steps=withdrawalDebits(order,operations,wallets,partyIndex,legIndex,journal);}
                catch(IllegalStateException invalidReceipt) {
                    missing.merge(Gap.RECEIPT,1,Integer::sum);
                    continue;
                }
                var phases=new HashSet<String>();
                var settled=new ArrayList<ConfirmedWithdrawal>(1);
                var capture=new PerformanceCapture(performance.from(),performance.to(),settled::add,
                        performance.depositCorrections(),performance.readFailed());
                for(var step:steps) {
                    if("SUPPORT_WITHDRAWAL".equals(step.operation().get("businessType")))
                        withdrawal(step.operation(),step.source(),step.proof(),step.events(),orders,ledgers,audits,banks,attempts,
                                phases,precision,operations,capture,bankEvents,roundRefunds);
                    else withdrawalRound(step.operation(),step.source(),step.proof(),step.events(),orders,ledgers,phases,
                            precision,operations,capture,roundRefunds);
                }
                verifyWithdrawalCoverage(order,phases);
                require(settled.size()==1 && !Objects.toString(settled.get(0).settlementEventId(),"").isBlank(),Gap.SOURCE);
                confirmed.add(settled.get(0));
            }catch(EvidenceFailure ex) {
                if(ex.gap==Gap.READ_FAILED)throw ex;
                missing.merge(ex.gap,1,Integer::sum);
            }catch(IllegalArgumentException malformed) {
                missing.merge(Gap.RECEIPT,1,Integer::sum);
            }
        }
        // The original withdrawal references stay unverified for every rejected order.
        if(!missing.isEmpty())org.slf4j.LoggerFactory.getLogger(SupportFundReadService.class)
                .debug("Support withdrawal evidence incomplete by reason: {}",missing);
    }

    private record WithdrawalStep(Map<String,Object> operation,JsonNode source,JsonNode proof,List<Event> events) { }

    // Pure verification of the immutable receipts and wallet journal, before any settlement reads.
    private List<WithdrawalStep> withdrawalDebits(Map<String,Object> order,List<Map<String,Object>> operations,
            List<Map<String,Object>> wallets,Map<Long,List<Long>> partyIndex,Map<Long,List<Map<String,Object>>> legIndex,
            Map<String,List<Map<String,Object>>> journal) {
        long customer=number(order,"userId");
        String no=text(order,"withdrawalNo");
        int current=withdrawalAttempt(order);
        var steps=new ArrayList<WithdrawalStep>();
        var gross=decimal(order.get("amount"));
        var nex=decimal(order.get("nexBurned"));
        var accounts=wallets.stream().filter(row->number(row,"userId")==customer).toList();
        require(accounts.size()==1,Gap.WALLET);
        var wallet=accounts.get(0);
        var identity=SupportFundJournalBindingService.tuple(wallet,"");
        require(identity.sandbox()==0 && identity.isDeleted()==0,Gap.WALLET);
        long previous=0;
        SupportFundJournalBindingService.Tuple priorBalance=null;
        for(int index=0;index<operations.size();index++) {
            var op=operations.get(index);
            long id=number(op,"id");
            int round=index/2+1;
            String phase=index%2==0?"RESERVE":round<current?"RETURN":"CONFIRM";
            var participants=parties(id,partyIndex);
            var links=legs(id,legIndex);
            require(participants.equals(List.of(customer)) && links.size()==1 && phase.equals(op.get("phase"))
                    && (round==1?"SUPPORT_WITHDRAWAL":"SUPPORT_WITHDRAWAL_ROUND").equals(op.get("businessType")),Gap.RECEIPT);
            var events=codec.decodeReceipt(op,participants,links);
            var source=codec.readCurrentProof(text(op,"sourceSnapshotJson"));
            var proof=codec.readCurrentProof(text(op,"sourceProofJson"));
            require(no.equals(source.path("order").path("withdrawalNo").asText()),Gap.SOURCE);
            require(jsonFlag(source.path("order").path("userSandbox"))==0
                    && jsonFlag(source.path("order").path("userDeleted"))==0,Gap.SOURCE);
            require(round==1 || number(source.path("payoutAttemptNo"),Gap.SOURCE)==round,Gap.SOURCE);
            require("VERIFIED_CASH_SOURCE".equals(proof.path("reservationSource").asText())
                    && ("RESERVE".equals(phase) || "PRESENT".equals(proof.path("originalFundEvidence").asText())),Gap.ORIGIN);
            var rows=journal.getOrDefault(legKey(links.get(0)),List.of());
            require(rows.size()==1 && RAW_SHA.equals(rows.get(0).get("protocolSha256")),Gap.RAW_BINDING);
            var point=points(links,proof,journalIndex(rows),events).get(0);
            require(point.incarnation().equals(wallet.get("incarnation")) && point.revision()>previous
                    && point.revision()<=number(wallet,"revision") && point.eventIds().equals(events.stream().map(Event::id).toList()),Gap.CASH_TRACE);
            if(point.revision()==number(wallet,"revision"))require(walletEquals(proof.path("cashAfter"),wallet),Gap.CASH_TRACE);
            if(priorBalance!=null && point.revision()==previous+1)
                require(priorBalance.equals(SupportFundJournalBindingService.tuple(rows.get(0),"old")),Gap.RAW_HISTORY);
            priorBalance=SupportFundJournalBindingService.tuple(rows.get(0),"new");
            previous=point.revision();
            var before=walletSnapshot(rows.get(0),"old",previous-1);
            var after=walletSnapshot(rows.get(0),"new",previous);
            require(number(before,"id")==identity.id() && number(after,"id")==identity.id()
                    && flag(before.get("sandbox"))==0 && flag(before.get("isDeleted"))==0
                    && time(before.get("createdAt")).equals(identity.createdAt()) && time(after.get("createdAt")).equals(identity.createdAt()),Gap.WALLET);
            boolean reserve="RESERVE".equals(phase),returned="RETURN".equals(phase);
            SupportWithdrawalFundSourceService.cashTrace(before,after,customer,
                    reserve?gross.negate():returned?gross:BigDecimal.ZERO,reserve?nex.negate():returned?nex:BigDecimal.ZERO,
                    reserve?gross:gross.negate(),rows);
            if("CONFIRM".equals(phase)) {
                var recorded=source.path("order");
                for(String field:List.of("status","completedAt","providerCid","payoutSource"))
                    require(order.get(field)!=null && nodeEquals(recorded.path(field),order.get(field)),Gap.SOURCE);
                if(!"BANK-VND".equals(order.get("chain")))
                    require(nodeEquals(recorded.path("chainTxHash"),order.get("chainTxHash")),Gap.SOURCE);
            }
            steps.add(new WithdrawalStep(op,source,proof,events));
        }
        return steps;
    }

    private static void verifyWithdrawalCoverage(Map<String,Object> order,Set<String> represented) {
        String no=text(order,"withdrawalNo"),status=text(order,"status");
        int current=withdrawalAttempt(order);
        for(int round=1;round<current;round++) {
            String key=SupportWithdrawalFundSourceService.roundKey(no,round);
            require(represented.contains(key+":RESERVE") && represented.contains(key+":RETURN"),Gap.SOURCE_COVERAGE);
        }
        String currentKey=SupportWithdrawalFundSourceService.roundKey(no,current);
        require(represented.contains(currentKey+":RESERVE"),Gap.SOURCE_COVERAGE);
        if("CONFIRMED".equals(status))require(represented.contains(currentKey+":CONFIRM"),Gap.SOURCE_COVERAGE);
        if(WITHDRAWAL_RETURN_STATES.contains(status))require(represented.contains(currentKey+":RETURN"),Gap.SOURCE_COVERAGE);
    }

    private static int withdrawalAttempt(Map<String,Object> order) {
        if(order.get("payoutAttemptNo")==null)return 1;
        long attempt=number(order,"payoutAttemptNo");
        require(attempt>=1 && attempt<=Integer.MAX_VALUE,Gap.SOURCE);
        return (int)attempt;
    }

    private static List<Map<String,Object>> withdrawalReserveLedgers(List<Map<String,Object>> ledgers,String key) {
        var numbers=Set.of(key+":USDT:PRINCIPAL",key+":USDT:NETWORK_FEE",key+":USDT:PENALTY_FEE",key+":USDT:BANK_FEE",key+":NEX:OFFSET");
        return ledgers.stream().filter(row->numbers.contains(text(row,"bizNo"))).toList();
    }

    private static void verifyWithdrawalRefund(WithdrawalRefundFact fact,Map<String,Object> order) {
        require(fact!=null && fact.refundedAt()!=null && decimal(order.get("amount")).compareTo(fact.usdtRefunded())==0
                && decimal(order.get("nexBurned")).compareTo(fact.nexRefunded())==0,Gap.SOURCE);
    }

    private Stamp withdrawalRound(Map<String,Object> op,JsonNode source,JsonNode proof,List<Event> events,
            List<Map<String,Object>> orders,List<Map<String,Object>> allLedgers,Set<String> represented,Integer precision,
            List<Map<String,Object>> operations,PerformanceCapture capture,Map<String,WithdrawalRefundFact> roundRefunds) {
        keys(source,Set.of("schemaVersion","customerId","withdrawalNo","phase","order","reservationLedgers","gross",
                "netReceive","actualFee","nexBurned","succeededAt","bankReservation","submissionAudits","payoutAttemptNo","roundKey"));
        keys(proof,Set.of("schemaVersion","cashBefore","cashAfter","cashTrace","reservationSource","originalReserve",
                "originalFundEvidence","originalReserveOperation","payoutAttemptNo","roundKey"));
        String no=source.path("withdrawalNo").asText(),phase=text(op,"phase"),schema="SUPPORT_WITHDRAWAL_ROUND_FUND_V1";
        var order=orders.stream().filter(row->no.equals(row.get("withdrawalNo"))).findFirst().orElseThrow(()->bad(Gap.SOURCE));
        long customer=number(order,"userId"),round=number(source.path("payoutAttemptNo"),Gap.SOURCE);
        require(round>=2 && round<=withdrawalAttempt(order) && "USDT".equals(order.get("asset"))
                && flag(order.get("isDeleted"))==0 && CHAIN_WITHDRAWAL_NETWORKS.contains(order.get("chain")),Gap.SOURCE);
        String key=SupportWithdrawalFundSourceService.roundKey(no,(int)round);
        require(schema.equals(source.path("schemaVersion").asText()) && schema.equals(proof.path("schemaVersion").asText())
                && "nx_withdrawal_order".equals(op.get("sourceTable")) && no.equals(op.get("sourceKey"))
                && phase.equals(source.path("phase").asText()) && source.path("customerId").asLong()==customer
                && key.equals(source.path("roundKey").asText()) && key.equals(proof.path("roundKey").asText())
                && number(proof.path("payoutAttemptNo"),Gap.SOURCE)==round && source.path("bankReservation").isNull()
                && source.path("submissionAudits").isArray() && source.path("submissionAudits").isEmpty()
                && SupportWithdrawalFundSourceService.operationKey(key,phase).equals(op.get("operationKey"))
                && "VERIFIED_CASH_SOURCE".equals(proof.path("reservationSource").asText()) && represented.add(key+":"+phase),Gap.SOURCE);
        var recorded=source.path("order");
        for(String field:List.of("id","userId","asset","chain","amount","netReceive","actualFee","networkFee","nexBurned","idempotencyKey","createdAt")) {
            require(order.containsKey(field)==recorded.has(field),Gap.SOURCE);
            if(order.containsKey(field))require(nodeEquals(recorded.path(field),order.get(field)),Gap.SOURCE);
        }
        require(number(recorded.path("payoutAttemptNo"),Gap.SOURCE)==round && nodeEquals(source.path("gross"),order.get("amount")),Gap.SOURCE);
        for(String field:List.of("netReceive","actualFee","nexBurned"))require(nodeEquals(source.path(field),order.get(field)),Gap.SOURCE);
        var debits=withdrawalReserveLedgers(allLedgers,key);
        var reserveOrder=new HashMap<>(order);reserveOrder.put("withdrawalNo",key);
        BigDecimal gross=decimal(order.get("amount")),nex=decimal(order.get("nexBurned"));
        var trace=proof.path("cashTrace");
        require(SupportWithdrawalFundSourceService.reservationLedgers(reserveOrder,debits)
                && nodeEquals(source.path("reservationLedgers"),debits)
                && SupportWithdrawalFundSourceService.events(customer,key,phase,gross,nex).equals(events)
                && trace.isArray() && trace.size()==1 && ("nx_withdrawal_order:"+key).equals(trace.get(0).path("sourceId").asText())
                && nodeEquals(trace.get(0).path("eventIds"),events.stream().map(Event::id).toList()),Gap.SOURCE);
        if("RESERVE".equals(phase)) {
            require("REVIEW_PASSED".equals(recorded.path("status").asText()) && source.path("succeededAt").isNull()
                    && proof.path("originalReserve").isNull() && proof.path("originalFundEvidence").isNull()
                    && proof.path("originalReserveOperation").isNull(),Gap.SOURCE);
            return null;
        }
        String originalKey=SupportWithdrawalFundSourceService.operationKey(key,"RESERVE");
        var original=operations.stream().filter(row->originalKey.equals(row.get("operationKey"))).toList();
        require(original.size()==1 && originalKey.equals(proof.path("originalReserve").asText())
                && "PRESENT".equals(proof.path("originalFundEvidence").asText())
                && nodeEquals(proof.path("originalReserveOperation"),original.get(0)),Gap.ORIGIN);
        if("RETURN".equals(phase)) {
            require(WITHDRAWAL_RETURN_STATES.contains(recorded.path("status").asText()) && source.path("succeededAt").isNull()
                    && (round<withdrawalAttempt(order) || WITHDRAWAL_RETURN_STATES.contains(order.get("status"))),Gap.SOURCE);
            verifyWithdrawalRefund(roundRefunds.get(key),order);
            return null;
        }
        require("CONFIRM".equals(phase) && round==withdrawalAttempt(order) && "CONFIRMED".equals(order.get("status"))
                && "CONFIRMED".equals(recorded.path("status").asText()) && "provider".equals(order.get("payoutSource"))
                && nodeEquals(recorded.path("providerCid"),order.get("providerCid"))
                && nodeEquals(recorded.path("chainTxHash"),order.get("chainTxHash"))
                && nodeEquals(recorded.path("completedAt"),order.get("completedAt"))
                && precision!=null && precision>=0 && precision<=6,Gap.SOURCE);
        LocalDateTime at=time(order.get("completedAt"));
        require(at.equals(parseTime(source.path("succeededAt"))),Gap.SOURCE);
        long cid=auditIdentity(order,"providerCid");
        String txid=text(order,"chainTxHash"),chain=text(order,"chain");
        BigDecimal net=decimal(order.get("netReceive"));
        var settlements=mapper.chainSettlementEvents(no,customer,cid,txid,net,at);
        require(cid>0 && !txid.isBlank() && settlements.size()==1 && mapper.registeredCregisRound(no,(int)round),Gap.SOURCE);
        var completedAt=at.atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
        if(capture!=null && capture.contains(completedAt)) {
            var appliedAt=time(order.get("createdAt")).atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
            var networkFee=debits.stream().filter(row->"WITHDRAW_NETWORK_FEE".equals(row.get("bizType")))
                    .map(row->decimal(row.get("amount"))).reduce(BigDecimal.ZERO,BigDecimal::add);
            capture.withdrawals().accept(new ConfirmedWithdrawal(no,customer,chain,appliedAt,completedAt,gross,
                    decimal(order.get("actualFee")),networkFee,net,null,text(op,"operationKey"),settlements.get(0)));
        }
        return new Stamp(no,at,DateTimeFormatConfig.BUSINESS_ZONE.getId(),precision);
    }

    private Stamp withdrawal(Map<String,Object> op,JsonNode source,JsonNode proof,List<Event> events,List<Map<String,Object>> orders,
            List<Map<String,Object>> allLedgers,List<Map<String,Object>> audits,List<Map<String,Object>> banks,
            List<Map<String,Object>> attempts,Set<String> represented,Integer precision,List<Map<String,Object>> operations,
            PerformanceCapture capture,Map<String,List<BankSettlementEvent>> bankEvents,Map<String,WithdrawalRefundFact> roundRefunds) {
        require("SUPPORT_WITHDRAWAL_FUND_V1".equals(source.path("schemaVersion").asText()) &&"nx_withdrawal_order".equals(op.get("sourceTable")),Gap.SOURCE);
        String no=source.path("withdrawalNo").asText(),phase=text(op,"phase");
        keys(source,Set.of("schemaVersion","customerId","withdrawalNo","phase","order","reservationLedgers","gross","netReceive","actualFee","nexBurned","succeededAt","bankReservation","submissionAudits"));
        keys(proof,Set.of("schemaVersion","cashBefore","cashAfter","cashTrace","reservationSource","originalReserve","originalFundEvidence","originalReserveOperation"));
        require("SUPPORT_WITHDRAWAL_FUND_V1".equals(proof.path("schemaVersion").asText()),Gap.SOURCE);
        require(no.equals(op.get("sourceKey")) &&phase.equals(source.path("phase").asText())
            &&SupportWithdrawalFundSourceService.operationKey(no,phase).equals(op.get("operationKey")) &&represented.add(no+":"+phase),Gap.SOURCE);
        require(proof.path("cashTrace").isArray() &&proof.path("cashTrace").size()==1
            &&("nx_withdrawal_order:"+no).equals(proof.path("cashTrace").get(0).path("sourceId").asText()),Gap.SOURCE);
        var candidates=orders.stream().filter(row->no.equals(row.get("withdrawalNo"))).toList();require(candidates.size()==1,Gap.SOURCE);var order=candidates.get(0);
        long customer=number(order,"userId");require(source.path("customerId").longValue()==customer &&flag(order.get("isDeleted"))==0 &&"USDT".equals(order.get("asset")),Gap.SOURCE);
        var recorded=source.path("order");
        for(String field:List.of("netReceive","actualFee","nexBurned"))require(nodeEquals(source.path(field),order.get(field)),Gap.SOURCE);
        require(nodeEquals(source.path("gross"),order.get("amount")),Gap.SOURCE);
        for(String field:List.of("id","userId","asset","chain","amount","netReceive","actualFee","nexBurned","idempotencyKey","createdAt"))
            require(nodeEquals(recorded.path(field),order.get(field)),Gap.SOURCE);
        var reserveLedgers=withdrawalReserveLedgers(allLedgers,no);
        require(SupportWithdrawalFundSourceService.reservationLedgers(order,reserveLedgers),Gap.SOURCE);
        require(nodeEquals(source.path("reservationLedgers"),reserveLedgers),Gap.SOURCE);
        boolean reservation=false;
        for(var attempt:attempts)if(no.equals(attempt.get("withdrawalNo")) &&number(attempt,"userId")==customer
            &&Objects.equals(order.get("idempotencyKey"),attempt.get("idempotencyKey")) &&"COMMITTED".equals(attempt.get("status")))reservation=true;
        if("BANK-VND".equals(order.get("chain"))) {
            var matches=banks.stream().filter(row->no.equals(row.get("withdrawalNo")) &&number(row,"userId")==customer).toList();
            require(matches.size()==1,Gap.SOURCE);var bank=matches.get(0);
            reservation=matchesBankReservation(source.path("bankReservation"),bank,text(order,"status"))
                &&decimal(bank.get("amount")).compareTo(decimal(order.get("amount")))==0
                &&decimal(bank.get("fee")).compareTo(decimal(order.get("actualFee")))==0
                &&decimal(bank.get("net")).compareTo(decimal(order.get("netReceive")))==0;
        }else if(!reservation) {
            var matches=audits.stream().filter(row->no.equals(row.get("resourceId")) &&no.equals(row.get("bizNo"))).toList();
            if(matches.size()==1) {
                var audit=matches.get(0);var detail=codec.read(text(audit,"detailJson"));
                reservation=number(audit,"userId")==customer &&number(audit,"actorId")==customer &&flag(audit.get("isDeleted"))==0
                    &&"USER".equals(audit.get("actorType")) &&"SUCCESS".equals(audit.get("result"))
                    &&no.equals(detail.path("withdrawal_id").asText()) &&nodeEquals(detail.path("chain"),order.get("chain"));
                for(var entry:Map.of("amount_usdt","amount","net_receive","netReceive","actual_fee","actualFee","nex_burned","nexBurned").entrySet())
                    reservation &= nodeEquals(detail.path(entry.getKey()),order.get(entry.getValue()));
            }
        }
        require(reservation,Gap.SOURCE);
        require(SupportWithdrawalFundSourceService.events(customer,no,phase,decimal(order.get("amount")),decimal(order.get("nexBurned"))).equals(events),Gap.SOURCE);
        if(!"RESERVE".equals(phase)) {
            String originalKey=SupportWithdrawalFundSourceService.operationKey(no,"RESERVE");
            var original=operations.stream().filter(row->originalKey.equals(row.get("operationKey"))).toList();
            require(original.size()==1 &&originalKey.equals(proof.path("originalReserve").asText())
                &&nodeEquals(proof.path("originalReserveOperation"),original.get(0)),Gap.ORIGIN);
        }else require(proof.path("originalReserve").isNull() &&proof.path("originalFundEvidence").isNull() &&proof.path("originalReserveOperation").isNull(),Gap.SOURCE);
        String status=text(order,"status");
        LocalDateTime at;
        if("CONFIRM".equals(phase)) {
            require(withdrawalAttempt(order)==1 && "CONFIRMED".equals(status),Gap.SOURCE);at=time(order.get("completedAt"));
            require(at.equals(parseTime(source.path("succeededAt"))),Gap.SOURCE);
        }else if("RETURN".equals(phase)) {
            if(withdrawalAttempt(order)>1) {
                require(WITHDRAWAL_RETURN_STATES.contains(recorded.path("status").asText()),Gap.SOURCE);
                verifyWithdrawalRefund(roundRefunds.get(no),order);
            } else require(WITHDRAWAL_RETURN_STATES.contains(status),Gap.SOURCE);
            // Return changes no contribution; its causal reference, not guessed success time, orders it.
            return null;
        }else {require("RESERVE".equals(phase),Gap.UNSUPPORTED_SOURCE);return null;}
        require(precision!=null &&precision>=0 &&precision<=6,Gap.SOURCE);
        if(capture!=null && order.get("chain") instanceof String chain) {
            var completedAt=at.atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
            if(capture.contains(completedAt)) {
                var requestedAt=time(order.get("createdAt")).atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant();
                var gross=decimal(order.get("amount"));
                var fee=decimal(order.get("actualFee"));
                var net=decimal(order.get("netReceive"));
                var evidence=text(op,"operationKey");
                if(CHAIN_WITHDRAWAL_NETWORKS.contains(chain) && "provider".equals(recorded.path("payoutSource").asText())
                        && !recorded.path("chainTxHash").asText("").isBlank()) {
                    var settlements=mapper.chainSettlementEvents(no,customer,recorded.path("providerCid").asLong(),
                            recorded.path("chainTxHash").asText(),net,at);
                    var networkFee=reserveLedgers.stream().filter(row->"WITHDRAW_NETWORK_FEE".equals(row.get("bizType")))
                            .map(row->decimal(row.get("amount"))).reduce(BigDecimal.ZERO,BigDecimal::add);
                    if(settlements.size()==1)capture.withdrawals().accept(new ConfirmedWithdrawal(no,customer,chain,requestedAt,completedAt,
                            gross,fee,networkFee,net,null,evidence,settlements.get(0)));
                }else if("BANK-VND".equals(chain) && Set.of("hdpay","allpay").contains(recorded.path("payoutSource").asText())) {
                    var settlement=verifiedBankSettlement(no,customer,at,gross,recorded.path("providerCid").asText(),
                            recorded.path("payoutSource").asText().toUpperCase(java.util.Locale.ROOT),
                            bankEvents.getOrDefault(no,List.of()));
                    if(settlement!=null)capture.withdrawals().accept(new ConfirmedWithdrawal(no,customer,chain,requestedAt,completedAt,
                            gross,fee,null,net,settlement.receivedVnd(),evidence,settlement.eventId()));
                }
            }
        }
        return new Stamp(no,at,DateTimeFormatConfig.BUSINESS_ZONE.getId(),precision);
    }

    private static void observeDepositCorrection(PerformanceCapture capture,Stamp stamp,JsonNode source) {
        String phase=source.path("phase").asText();
        if(!"REVERSE".equals(phase) && !"RESTORE".equals(phase))return;
        var effectiveAt=stamp.succeededAt().atZone(ZoneId.of(stamp.businessZone())).toInstant();
        if(!capture.contains(effectiveAt))return;
        var original=source.path("row");
        long ledgerId=original.path("ledgerId").longValue();
        if(ledgerId<=0)return;
        var net=original.path("netAmount").decimalValue();
        capture.depositCorrections().accept(new ConfirmedDepositCorrection(stamp.sourceReference(),
                original.path("userId").longValue(),"DEPOSIT:"+ledgerId,phase,effectiveAt,
                "REVERSE".equals(phase)?net.negate():net));
    }

    private Map<String,List<BankSettlementEvent>> bankSettlementEvents(List<Long> ids,PerformanceCapture capture) {
        var zone=DateTimeFormatConfig.BUSINESS_ZONE;
        try {
            return mapper.bankSettlementEvents(ids,LocalDateTime.ofInstant(capture.from(),zone),LocalDateTime.ofInstant(capture.to(),zone))
                    .stream().collect(java.util.stream.Collectors.groupingBy(BankSettlementEvent::withdrawalNo));
        } catch(org.springframework.dao.DataAccessException failure) {
            capture.readFailed().run();
            return Map.of();
        }
    }

    private record VerifiedBankSettlement(BigDecimal receivedVnd,String eventId) { }

    private VerifiedBankSettlement verifiedBankSettlement(String no,long customer,LocalDateTime completedAt,BigDecimal gross,
            String recordedProvider,String recordedSource,List<BankSettlementEvent> events) {
        if(events.size()!=1)return null;
        var event=events.get(0);
        String provider=Long.toString(event.providerOrderId());
        if(!provider.equals(recordedProvider))return null;
        final JsonNode payload;
        try {payload=codec.read(event.payload());}
        catch(IllegalArgumentException invalidEvent) {return null;}
        var amount=payload.path("amount");
        var vnd=payload.path("amount_vnd");
        if(!event.eventId().equals(payload.path("event_id").asText()) || !no.equals(payload.path("withdrawal_id").asText())
                || !Long.toString(customer).equals(payload.path("user_id").asText())
                || !"BANK-VND".equals(payload.path("rail").asText()) || !recordedSource.equals(payload.path("provider").asText())
                || !provider.equals(payload.path("provider_order_id").asText()) || !"CONFIRMED".equals(payload.path("state").asText())
                || !(recordedSource + "_PAYOUT_CONFIRMED").equals(payload.path("reason").asText())
                || !completedAt.toString().equals(payload.path("confirmed_at").asText()) || !"USDT".equals(payload.path("currency").asText())
                || !amount.isNumber() || amount.decimalValue().compareTo(gross)!=0 || !vnd.isNumber()
                || vnd.decimalValue().signum()<=0 || vnd.decimalValue().compareTo(event.quotedVnd())!=0)return null;
        return new VerifiedBankSettlement(vnd.decimalValue(),event.eventId());
    }
    private record PurchaseRefundEvidence(Stamp stamp, Point point) {}

    private PurchaseRefundEvidence verifyPurchaseWalletRefund(Map<String,Object> operation,JsonNode source,JsonNode proof,
            List<Event> events,List<Long> parties,List<Map<String,Object>> legs,List<Map<String,Object>> raw,
            List<Map<String,Object>> refunds,List<Map<String,Object>> ledgers,Set<String> represented) {
        String intentNo=text(operation,"sourceKey");
        String key=SupportPurchaseRefundFundSource.key(intentNo);
        require(key.equals(operation.get("operationKey")) && "CREDIT".equals(operation.get("phase"))
                && "nx_purchase_payment_intent".equals(operation.get("sourceTable"))
                && "PRODUCTION".equals(operation.get("sourceEnvironment")) && represented.add(intentNo),Gap.SOURCE);
        var candidates=refunds.stream().filter(row->intentNo.equals(row.get("intentNo"))).toList();
        require(candidates.size()==1 && legs.size()==1,Gap.SOURCE);
        var refund=candidates.get(0);
        long owner=number(refund,"userId");
        BigDecimal amount=new BigDecimal(text(refund,"quotedUsdt"));
        BigDecimal quotedVnd=new BigDecimal(text(refund,"quotedVnd"));
        require(parties.equals(List.of(owner)) && "ALLPAY".equals(refund.get("bankProvider"))
                && "HDPAY_BANK".equals(refund.get("paymentMethod")) && "REFUNDED".equals(refund.get("status"))
                && refund.get("confirmedAt") != null && refund.get("deliveryReceipt") == null
                && !text(refund,"providerReference").isBlank() && quotedVnd.signum()>0
                && quotedVnd.compareTo(decimal(refund.get("receivedVnd")))==0
                && number(refund,"auditCount")==1 && number(refund,"reserveCount")==1,Gap.SOURCE);
        require(source.equals(codec.readCurrentProof(text(refund,"refundReceipt"))) && "WALLET".equals(source.path("method").asText())
                && "WALLET".equals(source.path("channel").asText()) && "ALLPAY".equals(source.path("provider").asText())
                && "USDT".equals(source.path("currency").asText())
                && amount.compareTo(new BigDecimal(source.path("amount").asText()))==0
                && intentNo.equals(source.path("walletLedgerNo").asText())
                && events.equals(List.of(SupportPurchaseRefundFundSource.event(intentNo,owner,amount))),Gap.SOURCE);
        keys(proof,Set.of("walletLedgerId"));
        String ledgerId=source.path("walletLedgerId").asText();
        var linked=ledgers.stream().filter(row->intentNo.equals(row.get("bizNo"))
                && SupportPurchaseRefundFundSource.BUSINESS_TYPE.equals(row.get("bizType"))).toList();
        require(ledgerId.equals(proof.path("walletLedgerId").asText()) && linked.size()==1,Gap.SOURCE);
        var ledger=linked.get(0);
        var leg=legs.get(0);
        String incarnation=text(leg,"incarnation");
        long revision=number(leg,"revision");
        var journal=raw.stream().filter(row->incarnation.equals(row.get("incarnation")) && revision==number(row,"revision"))
                .findFirst().orElseThrow(()->bad(Gap.CASH_TRACE));
        Cash before=cash(SupportFundJournalBindingService.tuple(journal,"old"));
        Cash after=cash(SupportFundJournalBindingService.tuple(journal,"new"));
        long ledgerRowId=number(ledger,"id");
        require(ledgerId.equals(Long.toString(ledgerRowId)) && number(ledger,"userId")==owner
                && AppWalletBillsService.billNo(ledgerRowId).equals(source.path("billNo").asText())
                && "USDT".equals(ledger.get("asset")) && "IN".equals(ledger.get("direction"))
                && "SUCCESS".equals(ledger.get("status")) && flag(ledger.get("isDeleted"))==0
                && amount.compareTo(decimal(ledger.get("amount")))==0
                && after.usdt().compareTo(decimal(ledger.get("balanceAfter")))==0,Gap.SOURCE);
        require(number(journal,"oldUserId")==owner && number(journal,"newUserId")==owner
                && amount.compareTo(after.usdt().subtract(before.usdt()))==0
                && before.nex().compareTo(after.nex())==0 && before.pending().compareTo(after.pending())==0
                && before.risk().compareTo(after.risk())==0,Gap.CASH_TRACE);
        var stamp=new Stamp("nx_wallet_ledger:"+ledgerId,time(ledger.get("createdAt")),DateTimeFormatConfig.BUSINESS_ZONE.getId(),6);
        return new PurchaseRefundEvidence(stamp,new Point(incarnation,revision,owner,before,after,List.of(key)));
    }

    private static SupportFundEvidenceRows journalIndex(List<Map<String,Object>> rows) {
        return new SupportFundEvidenceRows(rows,row->new SupportFundEvidenceRows.Revision(text(row,"incarnation"),number(row,"revision")));
    }
    private List<Point> points(List<Map<String,Object>> legs,JsonNode proof,SupportFundEvidenceRows raw,List<Event> events) {
        var trace=proof.path("cashTrace");require(trace.isArray() &&trace.size()==legs.size(),Gap.CASH_TRACE);
        var result=new ArrayList<Point>();var seen=new HashSet<String>();Map<String,Object> first=null,last=null;
        for(var item:trace) {
            keys(item,item.has("eventIds")?Set.of("sourceId","eventIds","journal"):Set.of("sourceId","eventId","journal"));
            var snapshot=item.path("journal");String incarnation=snapshot.path("incarnation").asText();long revision=snapshot.path("revision").longValue();
            var matches=raw.matching(new SupportFundEvidenceRows.Revision(incarnation,revision));require(matches.size()==1,Gap.CASH_TRACE);
            var row=matches.get(0);require(nodeEquals(snapshot,row) &&seen.add(incarnation+":"+revision)
                &&legs.stream().anyMatch(leg->incarnation.equals(leg.get("incarnation")) &&number(leg,"revision")==revision),Gap.CASH_TRACE);
            if(first==null)first=row;
            else require(incarnation.equals(last.get("incarnation")) &&revision==number(last,"revision")+1,Gap.CASH_TRACE);
            last=row;
            var ids=new ArrayList<String>();if(item.has("eventIds")) {require(item.path("eventIds").isArray(),Gap.CASH_TRACE);item.path("eventIds").forEach(id->{require(id.isTextual(),Gap.CASH_TRACE);ids.add(id.textValue());});}
            else {require(item.has("eventId"),Gap.CASH_TRACE);if(!item.path("eventId").isNull()) {require(item.path("eventId").isTextual(),Gap.CASH_TRACE);ids.add(item.path("eventId").textValue());}}
            for(String id:ids)require(events.stream().anyMatch(event->event.id().equals(id)),Gap.CASH_TRACE);
            require(number(row,"newVersion")==number(row,"oldVersion")+1,Gap.CASH_TRACE);
            result.add(new Point(incarnation,revision,number(row,"newUserId"),cash(SupportFundJournalBindingService.tuple(row,"old")),cash(SupportFundJournalBindingService.tuple(row,"new")),ids));
        }
        require(!result.isEmpty(),Gap.CASH_TRACE);
        require(walletEquals(proof.path("cashBefore"),walletSnapshot(first,"old",number(first,"revision")-1))
            &&walletEquals(proof.path("cashAfter"),walletSnapshot(last,"new",number(last,"revision"))),Gap.CASH_TRACE);
        return List.copyOf(result);
    }
    static Map<String,Object> walletSnapshot(Map<String,Object> row,String prefix,long revision) {
        var wallet=new LinkedHashMap<String,Object>();
        for(String field:List.of("id","userId","usdtAvailable","nexAvailable","pendingWithdraw","cregisRiskHeld","version","sandbox","isDeleted","createdAt"))
            wallet.put(field,row.get(prefix+Character.toUpperCase(field.charAt(0))+field.substring(1)));
        wallet.put("incarnation",row.get("incarnation"));wallet.put("revision",revision);return wallet;
    }
    private Connection snapshot() {
        return codec.readSnapshot(dataSource);
    }
    private static List<Set<Long>> components(Set<Long> ids,List<Map<String,Object>> rows) {
        var partiesByOperation=indexParties(rows);var operationsByCustomer=new HashMap<Long,List<Long>>();
        partiesByOperation.forEach((operation,customers)->customers.forEach(customer->
            operationsByCustomer.computeIfAbsent(customer,id->new ArrayList<>()).add(operation)));
        var remaining=new TreeSet<>(ids);var result=new ArrayList<Set<Long>>();
        var visitedOperations=new HashSet<Long>();
        while(!remaining.isEmpty()) {
            var found=new HashSet<Long>();var pending=new ArrayDeque<Long>();
            found.add(remaining.first());pending.add(remaining.first());
            while(!pending.isEmpty()) {
                for(var operation:operationsByCustomer.getOrDefault(pending.removeFirst(),List.of())) {
                    if(!visitedOperations.add(operation))continue;
                    for(var customer:parties(operation,partiesByOperation))
                        if(found.add(customer))pending.addLast(customer);
                }
            }
            remaining.removeAll(found);result.add(Set.copyOf(found));
        }
        return result;
    }
    private static Map<Long,List<Long>> indexParties(List<Map<String,Object>> rows) {
        var index=new HashMap<Long,List<Long>>();
        for(var row:rows)index.computeIfAbsent(number(row,"operationId"),id->new ArrayList<>()).add(number(row,"customerId"));
        index.replaceAll((id,parties)->List.copyOf(parties));return Map.copyOf(index);
    }
    private static List<Long> parties(long id,Map<Long,List<Long>> index) {return index.getOrDefault(id,List.of());}
    private static List<Map<String,Object>> legs(long id,Map<Long,List<Map<String,Object>>> index) {return index.getOrDefault(id,List.of());}
    private static String legKey(Map<String,Object> row) {return text(row,"incarnation")+":"+number(row,"revision");}
    private static Cash cash(SupportFundJournalBindingService.Tuple t) {return new Cash(t.usdt(),t.nex(),t.pending(),t.risk());}
    private static boolean zero(SupportFundJournalBindingService.Tuple t) {return t.usdt().signum()==0 &&t.nex().signum()==0 &&t.pending().signum()==0 &&t.risk().signum()==0;}
    private JsonNode tree(Object value) {return codec.canonical(codec.read(encode(value)));}
    private String encode(Object value) {
        try {return PROOF_JSON.writeValueAsString(normalize(value));}
        catch(com.fasterxml.jackson.core.JsonProcessingException ex) {throw bad(Gap.RECEIPT);}
    }
    private static Object normalize(Object value) {
        if(value instanceof Timestamp t)return t.toLocalDateTime().toString();if(value instanceof LocalDateTime t)return t.toString();
        if(value instanceof Map<?,?> map) {var sorted=new TreeMap<String,Object>();map.forEach((k,v)->sorted.put(k.toString(),normalize(v)));return sorted;}
        if(value instanceof Collection<?> list)return list.stream().map(SupportFundReadService::normalize).toList();return value;
    }
    private boolean matchesBankReservation(JsonNode receipt,Map<String,Object> bank,String withdrawalStatus) {
        if(nodeEquals(receipt,bank))return true;
        String recorded=receipt.path("state").asText(""),current=text(bank,"state");
        // Finalization writes the wallet receipt before HDPay advances the payout state.
        boolean progressed=switch(current) {
            case "DISPATCHING" -> "READY".equals(recorded);
            case "PENDING" -> Set.of("READY","DISPATCHING","MANUAL_REVIEW").contains(recorded);
            case "PAID" -> "CONFIRMED".equals(withdrawalStatus);
            case "FAILED" -> Set.of("FAILED","REFUNDED").contains(withdrawalStatus);
            default -> false;
        };
        if(!progressed || !Set.of("READY","DISPATCHING","PENDING","MANUAL_REVIEW").contains(recorded))return false;
        var reservationAtCapture=new HashMap<>(bank);
        reservationAtCapture.put("state",recorded);
        return nodeEquals(receipt,reservationAtCapture);
    }
    private boolean nodeEquals(JsonNode node,Object value) {return codec.canonical(node).equals(tree(value));}
    // Only these wallet columns differ in native JDBC representation across wallet and journal tables.
    // This comparison never changes stored source/raw JSON or the receipt's canonical digest.
    private boolean walletFieldEquals(String field,JsonNode node,Object value) {
        if(!Set.of("sandbox","isDeleted").contains(field))return nodeEquals(node,value);
        return jsonFlag(node)==flag(value);
    }
    private boolean walletEquals(JsonNode node,Map<String,Object> wallet) {
        keys(node,wallet.keySet());
        for(var field:wallet.entrySet())if(!walletFieldEquals(field.getKey(),node.path(field.getKey()),field.getValue()))return false;
        return true;
    }
    private static long jsonFlag(JsonNode node) {
        if(node.isBoolean())return node.booleanValue()?1:0;
        if(node.isNumber())return flag(node.numberValue());
        throw bad(Gap.SOURCE);
    }
    private static void keys(JsonNode node,Set<String> expected) {
        require(node.isObject(),Gap.SOURCE);var actual=new HashSet<String>();node.fieldNames().forEachRemaining(actual::add);require(actual.equals(expected),Gap.SOURCE);
    }
    private static LocalDateTime parseTime(JsonNode node) {require(node.isTextual(),Gap.SOURCE);try{return LocalDateTime.parse(node.textValue());}catch(java.time.DateTimeException ex){throw bad(Gap.SOURCE);}}
    private static LocalDateTime time(Object value) {if(value instanceof LocalDateTime at)return at;if(value instanceof Timestamp at)return at.toLocalDateTime();throw bad(Gap.SOURCE);}
    private static BigDecimal decimal(Object value) {if(!(value instanceof Number))throw bad(Gap.SOURCE);return new BigDecimal(value.toString());}
    private static long number(Map<String,Object> row,String key) {
        Object value=row.get(key);
        if(!(value instanceof Number n))throw bad(Gap.RECEIPT);
        if(n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte)return n.longValue();
        try{return n instanceof BigDecimal decimal?decimal.longValueExact():new BigDecimal(n.toString()).longValueExact();}
        catch(ArithmeticException ex){throw bad(Gap.RECEIPT);}
    }
    // The hot/archive audit UNION exposes only these identity columns as numeric strings.
    private static long auditIdentity(Map<String,Object> row,String key) {
        Object value=row.get(key);
        if(value instanceof String text &&text.matches("[1-9][0-9]{0,18}")) {
            try {return Long.parseLong(text);}catch(NumberFormatException ex){throw bad(Gap.RECEIPT);}
        }
        long id=number(row,key);require(id>0,Gap.RECEIPT);return id;
    }
    private static long number(JsonNode value,Gap gap) {require(value.isNumber(),gap);try{return value.decimalValue().longValueExact();}catch(ArithmeticException ex){throw bad(gap);}}
    private static String text(Map<String,Object> row,String key) {if(!(row.get(key) instanceof String text))throw bad(Gap.RECEIPT);return text;}
    private static boolean truth(Object value) {return Boolean.TRUE.equals(value) ||value instanceof Number n &&n.intValue()==1;}
    private static long flag(Object value) {if(value instanceof Boolean bit)return bit?1:0;if(value instanceof Number n) {
        try {long v=new BigDecimal(n.toString()).longValueExact();if(v==0 ||v==1)return v;}
        catch(ArithmeticException | NumberFormatException ex) {throw bad(Gap.SOURCE);}}throw bad(Gap.SOURCE);}
    private static String sha(String value) {try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}}
    private static NetSnapshot unknown(List<Long> roots,List<Gap> gaps) {return new NetSnapshot(roots.stream().map(id->new NetCustomer(id,EvidenceState.UNKNOWN,gaps.stream().map(Enum::name).toList(),null,null)).toList(),List.of(),List.of());}
    private static void require(boolean valid,Gap gap) {if(!valid)throw bad(gap);}
    private static EvidenceFailure bad(Gap gap) {return new EvidenceFailure(gap);}
    private static final class EvidenceFailure extends RuntimeException {final Gap gap;EvidenceFailure(Gap gap){this.gap=gap;}}
}
