package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.device.facade.SupportDeviceReadFacade.FundEarnings;
import ffdd.opsconsole.device.application.PhoneTaskRewards;
import ffdd.opsconsole.device.mapper.SimulatedTaskMapper.TaskRow;
import ffdd.opsconsole.finance.domain.SupportFundAllocation.*;
import ffdd.opsconsole.finance.domain.SupportFundReplay.*;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Device originals only; receipt signatures and complete journal closure remain Reader responsibilities. */
@Service @RequiredArgsConstructor
public class SupportFundDeviceEvidence {
    private final SupportFundJournalBindingService codec;
    private final ObjectMapper json;
    public record Inputs(FundEarnings sources,List<Map<String,Object>> raw,List<Map<String,Object>> operations,
        List<Map<String,Object>> parties,List<Map<String,Object>> legs,Map<String,Integer> precisions,Index index) {
        public Inputs(FundEarnings sources,List<Map<String,Object>> raw,List<Map<String,Object>> operations,
                      List<Map<String,Object>> parties,List<Map<String,Object>> legs,Map<String,Integer> precisions) {
            this(sources,raw,operations,parties,legs,precisions,new Index(sources,raw,operations,parties,legs));
        }
    }
    private static final class Index {
        final SupportFundEvidenceRows receipts,tasks,ledgers,earnings,operations,parties,legs,revisions;

        Index(FundEarnings source,List<Map<String,Object>> raw,List<Map<String,Object>> operations,
              List<Map<String,Object>> parties,List<Map<String,Object>> legs) {
            receipts=new SupportFundEvidenceRows(source.receipts(), r -> r.get("receiptNo"));
            tasks=new SupportFundEvidenceRows(source.tasks(), r -> r.get("taskNo"));
            ledgers=new SupportFundEvidenceRows(source.ledgers(), r -> r.get("bizNo"));
            earnings=new SupportFundEvidenceRows(source.earningEvents(), r -> r.get("receiptNo"));
            this.operations=new SupportFundEvidenceRows(operations, r -> r.get("operationKey"));
            this.parties=new SupportFundEvidenceRows(parties, r -> number(r.get("operationId")));
            this.legs=new SupportFundEvidenceRows(legs, r -> number(r.get("operationId")));
            revisions=new SupportFundEvidenceRows(raw, r -> new SupportFundEvidenceRows.Revision(
                (String)r.get("incarnation"),number(r.get("revision"))));
        }

        List<Map<String,Object>> ledgers(String taskNo,String daily,boolean includeDaily) {
            var taskRows=ledgers.matching(taskNo);
            if(!includeDaily || daily.equals(taskNo))return taskRows;
            // fundLedgers orders both kinds of ledger by id. Preserve that order for proof comparison.
            var combined=new ArrayList<>(taskRows);
            combined.addAll(ledgers.matching(daily));
            combined.sort(Comparator.comparingLong(row -> number(row.get("id"))));
            return combined;
        }
    }
    public record Verified(Stamp stamp,List<Point> points,String coveredPhase){public Verified{points=List.copyOf(points);}}
    public Verified verify(Map<String,Object> op,JsonNode originalSource,JsonNode originalProof,List<Event> events,Inputs input){
        JsonNode source=ffdd.opsconsole.common.domain.LegacyUvtProof.current(originalSource);
        JsonNode proof=ffdd.opsconsole.common.domain.LegacyUvtProof.current(originalProof);
        require("SUPPORT_DEVICE_EARNING".equals(op.get("businessType"))&&"CREDIT".equals(op.get("phase"))&&"PRODUCTION".equals(op.get("sourceEnvironment"))&&"nx_compute_receipt".equals(op.get("sourceTable")));
        String no=text(op.get("sourceKey"));long id=number(op.get("id"));require(id>0&&key(no).equals(op.get("operationKey"))&&number(one(input.index().operations.matching(key(no)),"operationKey",key(no)).get("id"))==id);
        keys(source,Set.of("schemaVersion","receipt","tasks","ledgers","earningEvents"));keys(proof,Set.of("schemaVersion","walletStages","eventIds"));require(Set.of("SUPPORT_DEVICE_EARNING_V1","SUPPORT_DEVICE_EARNING_V2","SUPPORT_DEVICE_EARNING_V3").contains(text(source.path("schemaVersion")))&&text(source.path("schemaVersion")).equals(text(proof.path("schemaVersion"))));
        require(equal(codec.readCurrentProof(text(op.get("sourceSnapshotJson"))),source)&&equal(codec.readCurrentProof(text(op.get("sourceProofJson"))),proof));
        var originals=source(input.index(),no);require((originals.simulation==null?"SUPPORT_DEVICE_EARNING_V1":originals.simulation.targetSnapshotJson()==null?"SUPPORT_DEVICE_EARNING_V2":"SUPPORT_DEVICE_EARNING_V3").equals(text(source.path("schemaVersion")))&&equal(source.path("receipt"),originals.receipt)&&equal(source.path("tasks"),List.of(originals.task))&&equal(source.path("ledgers"),originals.ledgers)&&equal(source.path("earningEvents"),originals.earnings));
        var completed=time(originals.receipt.get("completedAt"));stored(time(originals.task.get("completedAt")),completed,"nx_compute_task.completed_at",input);
        if(originals.simulation==null)stored(time(originals.task.get("proofConsumedAt")),completed,"nx_compute_task.proof_consumed_at",input);
        var posted=originals.simulation==null?completed:originals.simulation.postedAt();
        for(var l:originals.ledgers)stored(time(l.get("createdAt")),posted,"nx_wallet_ledger.created_at",input);for(var e:originals.earnings){stored(time(e.get("walletPostedAt")),posted,"nx_earning_event.wallet_posted_at",input);stored(time(e.get("createdAt")),posted,"nx_earning_event.created_at",input);}
        var expected=originals.events;require(expected.equals(events)&&equal(codec.readCurrentProof(text(op.get("orderedEventsJson"))),json.valueToTree(events))&&equal(proof.path("eventIds"),events.stream().map(Event::id).toList()));
        long customer=number(originals.receipt.get("customerId"));var parties=input.index().parties.matching(id);require(parties.size()==1&&number(parties.get(0).get("customerId"))==customer);
        var assets=originals.simulation==null?(money(originals.receipt.get("rewardNex")).signum()>0?List.of("USDT","UVT"):List.of("USDT"))
            :originals.events.stream().map(event->event.to().currency()).toList();
        var legs=new ArrayList<>(input.index().legs.matching(id));require(legs.size()==assets.size());legs.sort(Comparator.comparingLong(l->number(l.get("revision"))));
        var stages=proof.path("walletStages");require(stages.isArray()&&stages.size()==legs.size()+1);var points=new ArrayList<Point>();String incarnation=null;long prior=-1;
        if(originals.simulation!=null && legs.isEmpty()){
            var stage=stages.get(0);String inc=text(stage.path("incarnation"));long revision=number(stage.path("revision"));
            require(inc.equals(originals.simulation.walletIncarnation())&&number(stage.path("id"))==originals.simulation.walletId()&&number(stage.path("customerId"))==customer&&revision>=0);
            var raws=input.index().revisions.matching(new SupportFundEvidenceRows.Revision(inc,revision));require(raws.size()==1);
            wallet(stage,raws.get(0),"new",inc,revision);
        }
        for(int i=0;i<legs.size();i++){
            var leg=legs.get(i);String inc=text(leg.get("incarnation"));long revision=number(leg.get("revision"));require(inc.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")&&revision>0&&(i==0||inc.equals(incarnation)&&revision==prior+1));incarnation=inc;prior=revision;
            var raws=input.index().revisions.matching(new SupportFundEvidenceRows.Revision(inc,revision));require(raws.size()==1);var raw=raws.get(0);require("CHANGE".equals(raw.get("observation"))&&number(raw.get("oldUserId"))==customer&&number(raw.get("newUserId"))==customer&&number(raw.get("oldId"))>0&&number(raw.get("oldId"))==number(raw.get("newId"))&&number(raw.get("newVersion"))==number(raw.get("oldVersion"))+1&&time(raw.get("oldCreatedAt")).equals(time(raw.get("newCreatedAt"))));
            if(originals.simulation!=null)require(inc.equals(originals.simulation.walletIncarnation())&&number(raw.get("oldId"))==originals.simulation.walletId());
            wallet(stages.get(i),raw,"old",inc,revision-1);wallet(stages.get(i+1),raw,"new",inc,revision);
            Cash before=cash(raw,"old"),after=cash(raw,"new");String asset=assets.get(i);var amount=money(originals.receipt.get("USDT".equals(asset)?"rewardUsdt":"rewardNex"));require(before.pending().compareTo(after.pending())==0&&before.risk().compareTo(after.risk())==0);
            require(after.usdt().subtract(before.usdt()).compareTo(asset.equals("USDT")?amount:BigDecimal.ZERO)==0&&after.nex().subtract(before.nex()).compareTo(asset.equals("UVT")?amount:BigDecimal.ZERO)==0);
            boolean usdt=asset.equals("USDT");
            for(var ledger:originals.ledgers.stream().filter(l->asset.equals(l.get("asset"))).toList())
                require(money(ledger.get("balanceAfter"),usdt?8:6).compareTo(usdt?after.usdt():after.nex())==0);
            points.add(new Point(inc,revision,customer,before,after,amount.signum()==0?List.of():List.of(key(no)+":"+("USDT".equals(asset)?"USDT":"NEX"))));
        }
        Integer precision=input.precisions().get("nx_compute_receipt.completed_at");require(precision!=null);return new Verified(new Stamp(no,time(originals.receipt.get("completedAt")),DateTimeFormatConfig.BUSINESS_ZONE.getId(),precision),points,no+":CREDIT");
    }
    public void verifyCoverage(Set<Long> component,Inputs input,Set<String> covered){
        verifyCoverage(component,input,covered,Set.of());
    }
    void verifyCoverage(Set<Long> component,Inputs input,Set<String> covered,Set<Map<String,Object>> verified){
        var expected=new HashSet<String>();var receipts=new HashSet<String>();var taskNos=new HashSet<String>();var ledgerIds=new HashSet<Long>();var earningIds=new HashSet<Long>();
        for(var r:input.sources().receipts())if(component.contains(number(r.get("customerId")))){
            String no=text(r.get("receiptNo"));
            require(receipts.add(no)&&expected.add(no+":CREDIT"));
            var original=source(input.index(),no);
            require(taskNos.add(text(original.task.get("taskNo"))));
            for(var l:original.ledgers)require(ledgerIds.add(number(l.get("id"))));
            for(var e:original.earnings)require(earningIds.add(number(e.get("id"))));
            var op=one(input.index().operations.matching(key(no)),"operationKey",key(no));
            // Identity is scoped to this component and this exact input, never a receipt number alone.
            if(!verified.contains(op))verify(op,codec.readCurrentProof(text(op.get("sourceSnapshotJson"))),
                    codec.readCurrentProof(text(op.get("sourceProofJson"))),original.events,input);
        }
        for(var t:input.sources().tasks())if(component.contains(number(t.get("customerId")))&&"COMPLETED".equals(t.get("status")))require(taskNos.contains(text(t.get("taskNo"))));
        for(var l:input.sources().ledgers())if(component.contains(number(l.get("customerId"))))require(ledgerIds.contains(number(l.get("id"))));
        for(var e:input.sources().earningEvents())if(component.contains(number(e.get("customerId"))))require(earningIds.contains(number(e.get("id"))));
        var componentOperations=new HashSet<Long>();
        for(var party:input.parties())if(component.contains(number(party.get("customerId"))))componentOperations.add(number(party.get("operationId")));
        var opKeys=new HashSet<String>();for(var op:input.operations())if("SUPPORT_DEVICE_EARNING".equals(op.get("businessType"))){long id=number(op.get("id"));if(componentOperations.contains(id))require(opKeys.add(text(op.get("sourceKey")))&&receipts.contains(text(op.get("sourceKey")))&&"CREDIT".equals(op.get("phase")));}
        require(expected.equals(covered));
    }
    private record Original(Map<String,Object> receipt,Map<String,Object> task,List<Map<String,Object>> ledgers,List<Map<String,Object>> earnings,List<Event> events,TaskRow simulation){}
    private Original source(Index sources,String no){
        var receipt=one(sources.receipts.matching(no),"receiptNo",no);var task=one(sources.tasks.matching(text(receipt.get("taskNo"))),"taskNo",text(receipt.get("taskNo")));
        if("SIMULATED".equals(task.get("executionMode")) || task.containsKey("simulation") || text(task.get("taskNo")).startsWith("SIM-"))return simulatedSource(sources,no,receipt,task);
        return modelSource(sources,no,receipt,task);
    }
    private Original modelSource(Index sources,String no,Map<String,Object> r,Map<String,Object> t){
        long customer=number(r.get("customerId")),device=number(r.get("deviceId"));require(number(r.get("id"))>0&&customer>0&&device>0&&zero(r.get("deleted"))&&zero(r.get("userDeleted"))&&zero(r.get("userSandbox"))&&"PRODUCTION".equals(r.get("sourceEnvironment"))&&"CREDITED".equals(r.get("earningStatus"))&&text(r.get("proofHash")).matches("[A-Fa-f0-9]{64,128}"));
        String taskNo=text(r.get("taskNo"));require(number(t.get("id"))>0&&number(t.get("customerId"))==customer&&number(t.get("deviceId"))==device&&zero(t.get("deleted"))&&"PRODUCTION".equals(t.get("sourceEnvironment"))&&"COMPLETED".equals(t.get("status"))&&text(t.get("clientName")).equals(text(r.get("clientName")))&&time(t.get("completedAt")).equals(time(r.get("completedAt")))&&!time(t.get("completedAt")).isBefore(time(t.get("startedAt")))&&close(time(t.get("proofConsumedAt")),time(r.get("completedAt"))));
        require(text(t.get("taskType")).equals(text(r.get("taskType"))));
        var usd=money(r.get("rewardUsdt"));var nex=money(r.get("rewardNex"));require(usd.signum()>=0&&nex.signum()>=0&&usd.compareTo(money(t.get("rewardUsdt")))==0);String daily="CLOUD_SHARE_DAILY:"+device+":"+time(r.get("completedAt")).atZone(DateTimeFormatConfig.BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        var ledgers=sources.ledgers(taskNo,daily,nex.signum()>0);var earnings=sources.earnings.matching(no);int size=nex.signum()>0?2:1;require(ledgers.size()==size&&earnings.size()==size);var events=new ArrayList<Event>();var seenLedger=new HashSet<Long>();var seenEarning=new HashSet<Long>();
        for(String asset:nex.signum()>0?List.of("USDT","UVT"):List.of("USDT")){
            var amount=asset.equals("USDT")?usd:nex;var l=one(ledgers,"asset",asset);var e=one(earnings,"asset",asset);require(seenLedger.add(number(l.get("id")))&&number(l.get("id"))>0&&seenEarning.add(number(e.get("id")))&&number(e.get("id"))>0);
            require(number(l.get("customerId"))==customer&&"COMPUTE_TASK_REWARD".equals(l.get("bizType"))&&"IN".equals(l.get("direction"))&&"SUCCESS".equals(l.get("status"))&&zero(l.get("deleted"))&&amount.compareTo(money(l.get("amount")))==0&&(asset.equals("USDT")||money(l.get("balanceAfter")).signum()>=0)&&(asset.equals("USDT")?taskNo:daily).equals(l.get("bizNo"))&&close(time(l.get("createdAt")),time(r.get("completedAt")))&&!time(l.get("updatedAt")).isBefore(time(l.get("createdAt"))));
            require(number(e.get("customerId"))==customer&&number(e.get("deviceId"))==device&&"POSTED".equals(e.get("status"))&&zero(e.get("deleted"))&&amount.compareTo(money(e.get("amount")))==0&&(asset.equals("USDT")?"EARN-"+taskNo:"EARN-NEX-"+no).equals(e.get("eventNo"))&&close(time(e.get("walletPostedAt")),time(r.get("completedAt")))&&close(time(e.get("createdAt")),time(r.get("completedAt")))&&!time(e.get("updatedAt")).isBefore(time(e.get("createdAt"))));
            if(amount.signum()>0)events.add(new Event(key(no)+":"+("USDT".equals(asset)?"USDT":"NEX"),Action.EARNINGS,null,new Account(customer,asset,"available"),null,amount,null));
        }return new Original(r,t,ledgers,earnings,List.copyOf(events),null);
    }
    private Original simulatedSource(Index sources,String no,Map<String,Object> r,Map<String,Object> t){
        require("SIMULATED".equals(t.get("executionMode"))&&t.get("simulation") instanceof TaskRow);
        var simulation=(TaskRow)t.get("simulation");String taskNo=text(r.get("taskNo"));long customer=number(r.get("customerId")),device=number(r.get("deviceId"));
        require(taskNo.matches("SIM-[A-F0-9]{32}")&&taskNo.equals(simulation.taskNo())&&no.equals(simulation.receiptNo())&&no.equals("CTR-"+taskNo.substring(4))
            &&number(r.get("id"))>0&&customer>0&&device>0&&simulation.userId()==customer&&simulation.deviceId()==device&&simulation.generation()>0
            &&number(t.get("id"))>0&&number(t.get("customerId"))==customer&&number(t.get("deviceId"))==device&&taskNo.equals(t.get("taskNo"))
            &&zero(r.get("deleted"))&&zero(r.get("userDeleted"))&&zero(r.get("userSandbox"))&&zero(t.get("deleted"))
            &&"PRODUCTION".equals(r.get("sourceEnvironment"))&&"PRODUCTION".equals(t.get("sourceEnvironment"))
            &&"CREDITED".equals(r.get("earningStatus"))&&"COMPLETED".equals(t.get("status"))&&"COMPLETED".equals(simulation.status())
            &&r.get("proofHash")==null&&t.get("proofConsumedAt")==null&&simulation.cancelReason()==null
            &&text(t.get("clientName")).equals(text(r.get("clientName")))&&text(t.get("taskType")).equals(text(r.get("taskType")))
            &&simulation.taskClass().equals(t.get("taskType"))&&simulation.taskTypeId().equals(t.get("taskId"))
            &&simulation.taskTypeVersion()>0&&simulation.productPolicyVersion()>0&&simulation.e3Version()>0
            &&simulation.durationSeconds()>=60&&simulation.durationSeconds()<=86400&&simulation.startedAt()!=null&&simulation.dueAt()!=null
            &&simulation.completedAt()!=null&&simulation.postedAt()!=null&&simulation.startedAt().plusSeconds(simulation.durationSeconds()).equals(simulation.dueAt())
            &&simulation.completedAt().equals(simulation.dueAt())&&!simulation.postedAt().isBefore(simulation.dueAt())
            &&time(t.get("startedAt")).equals(simulation.startedAt())&&time(t.get("completedAt")).equals(simulation.dueAt())
            &&time(r.get("completedAt")).equals(simulation.dueAt())&&close(time(r.get("createdAt")),simulation.postedAt())&&close(time(r.get("updatedAt")),simulation.postedAt())
            &&simulation.walletId()>0&&text(simulation.walletIncarnation()).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
            &&Set.of("USDT","UVT").contains(simulation.asset()));
        var base=money(simulation.baseReward());var reward=money(simulation.rewardAmount());var frozenDaily=money(simulation.cloudDailyNex());
        require(base.signum()>=0&&reward.signum()>=0&&frozenDaily.signum()>=0&&simulation.e3Multiplier().signum()>=0);
        if(simulation.phoneRewardNex()!=null) {
            var dailyUsdt=money(simulation.phoneDailyUsdt());var dailyNex=money(simulation.phoneDailyNex());
            require("USDT".equals(simulation.asset())
                && ("PHONE".equalsIgnoreCase(simulation.deviceType()) || "MOBILE".equalsIgnoreCase(simulation.deviceType()))
                && text(simulation.productTier()).matches("TIER-[1-5]")
                && simulation.targetCycleStart()==null && simulation.targetSnapshotJson()==null
                && simulation.e3Multiplier().compareTo(BigDecimal.ONE)==0 && frozenDaily.signum()==0
                && dailyUsdt.signum()>0 && dailyNex.signum()>0
                && base.compareTo(reward)==0
                && PhoneTaskRewards.perTask(dailyUsdt,simulation.durationSeconds()).compareTo(reward)==0
                && PhoneTaskRewards.perTask(dailyNex,simulation.durationSeconds()).compareTo(simulation.phoneRewardNex())==0);
        } else if(simulation.targetSnapshotJson()==null) {
            require(simulation.targetCycleStart()==null && base.multiply(simulation.e3Multiplier()).setScale(6,java.math.RoundingMode.HALF_UP).compareTo(reward)==0);
        } else {
            var snapshot=targetSnapshot(simulation.targetSnapshotJson());
            require("USDT".equals(simulation.asset()) && base.signum()>0
                &&simulation.durationSeconds()<=ffdd.opsconsole.device.application.DeviceMonthlyTargetPacing.D_CAP
                &&simulation.targetCycleStart()!=null && !simulation.dueAt().isBefore(simulation.targetCycleStart())
                &&snapshot.cycleSeconds()>=28*86400 && snapshot.cycleSeconds()<=31*86400
                &&simulation.dueAt().isBefore(simulation.targetCycleStart().plusSeconds(snapshot.cycleSeconds()))
                &&ffdd.opsconsole.device.application.DeviceMonthlyTargetPacing.recompute(snapshot,base,simulation.durationSeconds()).compareTo(reward)==0);
        }
        var usd=money(r.get("rewardUsdt"));var nex=money(r.get("rewardNex"));
        var baseNex=simulation.baseRewardNex();var dailyNex=nex.subtract(baseNex);
        require(usd.signum()>=0&&nex.signum()>=0&&usd.compareTo("USDT".equals(simulation.asset())?reward:BigDecimal.ZERO)==0
            &&usd.compareTo(money(t.get("rewardUsdt")))==0&&dailyNex.signum()>=0&&(dailyNex.signum()==0||dailyNex.compareTo(frozenDaily)==0));
        String daily="CLOUD_SHARE_DAILY:"+device+":"+simulation.dueAt().atZone(DateTimeFormatConfig.BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        var ledgers=sources.ledgers(taskNo,daily,dailyNex.signum()>0);
        var earnings=sources.earnings.matching(no);
        var assets=new ArrayList<String>();if(usd.signum()>0)assets.add("USDT");if(nex.signum()>0)assets.add("UVT");
        require(ledgers.size()==(usd.signum()>0?1:0)+(baseNex.signum()>0?1:0)+(dailyNex.signum()>0?1:0)&&earnings.size()==assets.size());
        var events=new ArrayList<Event>();var seenLedger=new HashSet<Long>();var seenEarning=new HashSet<Long>();
        for(String asset:assets){
            var amount="USDT".equals(asset)?usd:nex;var assetLedgers=ledgers.stream().filter(l->asset.equals(l.get("asset"))).toList();
            require(assetLedgers.size()==("USDT".equals(asset)?1:(baseNex.signum()>0?1:0)+(dailyNex.signum()>0?1:0)));
            var ledgerKeys=new HashSet<String>();BigDecimal total=BigDecimal.ZERO;
            for(var l:assetLedgers){
                String biz=text(l.get("bizNo"));var expected="USDT".equals(asset)?usd:taskNo.equals(biz)?baseNex:dailyNex;
                require(seenLedger.add(number(l.get("id")))&&number(l.get("id"))>0&&ledgerKeys.add(biz)&&number(l.get("customerId"))==customer
                    &&"COMPUTE_TASK_REWARD".equals(l.get("bizType"))&&"IN".equals(l.get("direction"))&&"SUCCESS".equals(l.get("status"))&&zero(l.get("deleted"))
                    &&("USDT".equals(asset)?taskNo.equals(biz):taskNo.equals(biz)&&baseNex.signum()>0||daily.equals(biz)&&dailyNex.signum()>0)
                    &&expected.compareTo(money(l.get("amount")))==0&&(asset.equals("USDT")||money(l.get("balanceAfter")).signum()>=0)
                    &&close(time(l.get("createdAt")),simulation.postedAt())&&!time(l.get("updatedAt")).isBefore(time(l.get("createdAt"))));
                total=total.add(money(l.get("amount")));
            }
            require(total.compareTo(amount)==0);var e=one(earnings,"asset",asset);
            require(seenEarning.add(number(e.get("id")))&&number(e.get("id"))>0&&number(e.get("customerId"))==customer&&number(e.get("deviceId"))==device
                &&"POSTED".equals(e.get("status"))&&zero(e.get("deleted"))&&amount.compareTo(money(e.get("amount")))==0
                &&("USDT".equals(asset)?"EARN-"+taskNo:"EARN-NEX-"+no).equals(e.get("eventNo"))
                &&close(time(e.get("walletPostedAt")),simulation.postedAt())&&close(time(e.get("createdAt")),simulation.postedAt())
                &&!time(e.get("updatedAt")).isBefore(time(e.get("createdAt"))));
            if(amount.signum()>0)events.add(new Event(key(no)+":"+("USDT".equals(asset)?"USDT":"NEX"),Action.EARNINGS,null,new Account(customer,asset,"available"),null,amount,null));
        }
        return new Original(r,t,ledgers,earnings,List.copyOf(events),simulation);
    }
    private ffdd.opsconsole.device.application.DeviceMonthlyTargetPacing.Evidence targetSnapshot(String value) {
        try {return ffdd.opsconsole.device.application.DeviceMonthlyTargetPacing.evidence(json.readValue(value,String.class));}
        catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw failure();}
    }
    private void wallet(JsonNode w,Map<String,Object> raw,String side,String incarnation,long revision){keys(w,Set.of("id","customerId","incarnation","revision","version","usdtAvailable","nexAvailable","cregisRiskHeld","pendingWithdraw","sandbox","deleted","createdAt"));require(incarnation.equals(text(w.path("incarnation")))&&number(w.path("revision"))==revision);
        for(var pair:Map.of("id","Id","customerId","UserId","version","Version","usdtAvailable","UsdtAvailable","nexAvailable","NexAvailable","cregisRiskHeld","CregisRiskHeld","pendingWithdraw","PendingWithdraw","createdAt","CreatedAt").entrySet())require(equal(w.path(pair.getKey()),raw.get(side+pair.getValue())));require(zero(w.path("sandbox"))&&zero(w.path("deleted"))&&zero(raw.get(side+"Sandbox"))&&zero(raw.get(side+"IsDeleted")));}
    private static Cash cash(Map<String,Object> r,String side){return new Cash(money(r.get(side+"UsdtAvailable"),8),money(r.get(side+"NexAvailable")),money(r.get(side+"PendingWithdraw")),money(r.get(side+"CregisRiskHeld"),8));}
    private static Map<String,Object> one(List<Map<String,Object>> rows,String field,String value){var matches=rows.stream().filter(r->value.equals(r.get(field))).toList();require(matches.size()==1);return matches.get(0);}
    private static boolean close(LocalDateTime a,LocalDateTime b){return Duration.between(a,b).abs().compareTo(Duration.ofSeconds(1))<0;}
    private static void stored(LocalDateTime actual,LocalDateTime original,String key,Inputs input){Integer p=input.precisions().get(key);require(p!=null&&p>=0&&p<=6);int unit=(int)Math.pow(10,9-p);require(actual.getNano()%unit==0);LocalDateTime floor=original.withNano(original.getNano()/unit*unit);require(actual.equals(floor)||!original.equals(floor)&&actual.equals(floor.plusNanos(unit)));}
    private boolean equal(JsonNode a,Object b){
        var actual=codec.canonical(a);
        if(b instanceof JsonNode n)return actual.equals(codec.canonical(n));
        return actual.equals(codec.canonical(json.valueToTree(normalize(b,true))))
                || actual.equals(codec.canonical(json.valueToTree(normalize(b,false))));
    }
    private static Object normalize(Object v,boolean exactDecimals){
        if(exactDecimals && v instanceof BigDecimal amount && amount.stripTrailingZeros().scale()>6)
            return amount.stripTrailingZeros().toPlainString();
        if(v instanceof LocalDateTime t)return t.toString();if(v instanceof Timestamp t)return t.toLocalDateTime().toString();if(v instanceof Map<?,?> m){var r=new LinkedHashMap<String,Object>();m.forEach((k,x)->r.put(k.toString(),normalize(x,exactDecimals)));return r;}if(v instanceof Collection<?> c)return c.stream().map(x->normalize(x,exactDecimals)).toList();return v;}
    private static String key(String no){try{return "DEVICE-EARNING:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(no.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    private static BigDecimal money(Object v){return money(v,6);}
    private static BigDecimal money(Object v,int scale){require(v instanceof Number);var n=new BigDecimal(v.toString());require(n.stripTrailingZeros().scale()<=scale);return n;}
    private static long number(Object v){
        require(v instanceof Number);
        if(v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte)return ((Number)v).longValue();
        try{return v instanceof BigDecimal n?n.longValueExact():new BigDecimal(v.toString()).longValueExact();}
        catch(ArithmeticException e){throw failure();}
    }
    private static long number(JsonNode v){require(v.isNumber());return number(v.numberValue());}
    private static boolean zero(Object v){if(v instanceof Boolean b)return !b;return number(v)==0;}
    private static boolean zero(JsonNode v){if(v.isBoolean())return !v.booleanValue();return number(v)==0;}
    private static String text(Object v){require(v instanceof String&&!((String)v).isBlank());return (String)v;}
    private static String text(JsonNode v){require(v.isTextual());return text(v.textValue());}
    private static LocalDateTime time(Object v){if(v instanceof Timestamp t)return t.toLocalDateTime();if(v instanceof LocalDateTime t)return t;if(v instanceof String s){try{return LocalDateTime.parse(s);}catch(java.time.format.DateTimeParseException e){try{return LocalDateTime.parse(s,DateTimeFormatConfig.DATE_TIME_FORMATTER);}catch(java.time.format.DateTimeParseException x){throw failure();}}}throw failure();}
    private static void keys(JsonNode v,Set<String> expected){require(v.isObject());var fields=new HashSet<String>();v.fieldNames().forEachRemaining(fields::add);require(fields.equals(expected));}
    private static void require(boolean v){if(!v)throw failure();}
    private static IllegalArgumentException failure(){return new IllegalArgumentException("Unproven device earning source");}
}
