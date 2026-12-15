package ffdd.opsconsole.team.application;

import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.application.EarningsReleaseService;
import ffdd.opsconsole.finance.mapper.EarningsReleaseMapper;
import ffdd.opsconsole.risk.application.RiskReleaseParamsService;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventConsumerDeliveryService;
import ffdd.opsconsole.shared.outbox.EventOutboxMessage;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.team.domain.DirectReferralPolicy;
import ffdd.opsconsole.team.mapper.DirectReferralMapper;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor(onConstructor_=@org.springframework.beans.factory.annotation.Autowired)
public class DirectReferralService {
    public static final Set<String> KINDS=Set.of("direct_purchase","direct_device_earning");
    private static final Set<String> CLOSED_GROUP_STATES=Set.of("REJECTED","RECOVERY_PENDING","REVERSED");
    private static final String ACCOUNT_PAUSE = "SPONSOR_FROZEN";
    private static final String UNPRICED_PAUSE = "SPONSOR_FROZEN_PRICE_PENDING";
    private static final int NEW_REJECTED_EARNING=-1;
    private final DirectReferralMapper mapper;
    private final DirectReferralPolicyService policies;
    private final EarningsReleaseService earnings;
    private final EarningsReleaseMapper releaseMapper;
    private final RiskReleaseParamsService risk;
    private final TreasuryLedgerPostingFacade ledger;
    private final EventOutboxService outbox;
    private final ObjectMapper json;
    private final Clock clock;
    private final UnilevelCommissionService unilevel;
    private final org.springframework.beans.factory.ObjectProvider<DirectReferralService> self;
    private final SupportDirectReferralFundAdapter supportFund;
    private final EventConsumerDeliveryService delivery;
    public DirectReferralService(DirectReferralMapper mapper,DirectReferralPolicyService policies,EarningsReleaseService earnings,
            EarningsReleaseMapper releaseMapper,RiskReleaseParamsService risk,TreasuryLedgerPostingFacade ledger,EventOutboxService outbox,ObjectMapper json,Clock clock,
            UnilevelCommissionService unilevel,org.springframework.beans.factory.ObjectProvider<DirectReferralService> self){
        this(mapper,policies,earnings,releaseMapper,risk,ledger,outbox,json,clock,unilevel,self,null,null);
    }
    public DirectReferralService(DirectReferralMapper mapper,DirectReferralPolicyService policies,EarningsReleaseService earnings,
            EarningsReleaseMapper releaseMapper,RiskReleaseParamsService risk,TreasuryLedgerPostingFacade ledger,EventOutboxService outbox,ObjectMapper json,Clock clock){
        this(mapper,policies,earnings,releaseMapper,risk,ledger,outbox,json,clock,null,null);
    }

    public String groupForEvent(Long id){return mapper.groupForEvent(id);}

    public Long pairedOperationEventId(Long eventId) {
        String no = groupForEvent(eventId);
        if (no == null) return null;
        var group = mapper.group(no);
        if (group == null || "network".equals(text(group, "source_type"))) return null;
        return eventId.equals(number(group, "usdt_event_id"))
                ? number(group, "nex_event_id") : number(group, "usdt_event_id");
    }

    public int settle(String kind,String ref,Long claimedUserId) {
        var target=self==null?this:self.getObject();
        int prepared=target.prepareSettlement(kind,ref,claimedUserId);
        if(prepared==NEW_REJECTED_EARNING)return 0;
        target.resumeSource(kind,ref);return prepared;
    }

    /** Keeps the earning claim and preparation in one transaction; later release phases stay separate. */
    @Transactional(rollbackFor=Exception.class)
    public EarningDeliveryPreparation claimAndPrepareEarning(EventOutboxMessage message,String ref,Long claimedUserId) {
        var claim=delivery.claim(message,DirectReferralConsumer.GROUP,"spring-direct-referral",message.getEventId(),0);
        if(!claim.claimed())return new EarningDeliveryPreparation(claim,0,false);
        int prepared=prepareSettlement("direct_device_earning",ref,claimedUserId);
        if(prepared==NEW_REJECTED_EARNING){
            delivery.markSuccess(DirectReferralConsumer.GROUP,claim.eventId(),0);
            return new EarningDeliveryPreparation(claim,0,true);
        }
        return new EarningDeliveryPreparation(claim,prepared,false);
    }

    public record EarningDeliveryPreparation(EventConsumerDeliveryService.ConsumerClaim claim,int prepared,boolean finished) {}
    @Transactional(rollbackFor=Exception.class)
    public boolean release(String no){return releaseSelected(no,null,false);}
    @Transactional(rollbackFor=Exception.class)
    public void reverse(String no,BigDecimal ratio){
        if(ratio==null||ratio.compareTo(BigDecimal.ONE)!=0)throw new BizException(422,"DIRECT_REFERRAL_REFUND_RATIO_INVALID");
        lockPurchaseSource(no);var row=lock(no);recoverTargets(no,row,money(row,"amount_usdt"),money(row,"amount_nex"));
    }
    @Transactional(rollbackFor=Exception.class)
    public void retryRecovery(String no){
        lockPurchaseSource(no);var row=lock(no);recoverTargets(no,row,money(row,"cancelled_usdt"),money(row,"cancelled_nex"));
    }
    private void recoverTargets(String no,Map<String,Object> row,BigDecimal targetUsdt,BigDecimal targetNex){
        scope(row);targetUsdt=targetUsdt.max(money(row,"cancelled_usdt"));targetNex=targetNex.max(money(row,"cancelled_nex"));
        BigDecimal recoveredUsdt=money(row,"recovered_usdt"),recoveredNex=money(row,"recovered_nex");
        Long id=number(row,"beneficiary_user_id");int sandbox=scope(row);
        BigDecimal dueUsdt=assetCredited(row,"usdt")?targetUsdt.subtract(recoveredUsdt).max(BigDecimal.ZERO):BigDecimal.ZERO;
        BigDecimal dueNex=assetCredited(row,"nex")?targetNex.subtract(recoveredNex).max(BigDecimal.ZERO):BigDecimal.ZERO;
        var wallet=mapper.lockWallet(id,sandbox);if(wallet==null)wallet=new DirectReferralMapper.Wallet(BigDecimal.ZERO,BigDecimal.ZERO);
        var capture=sandbox==0&&supportFund!=null?supportFund.begin("S:"+no):null;
        BigDecimal takeUsdt=dueUsdt.min(zero(wallet.usdt()).max(BigDecimal.ZERO)),takeNex=dueNex.min(zero(wallet.nex()).max(BigDecimal.ZERO));
        if(takeUsdt.signum()>0||takeNex.signum()>0){
            if(mapper.debit(id,sandbox,takeUsdt,takeNex)!=1)throw conflict();
            if(takeUsdt.signum()>0)ledger.postLedgerEntry(no+"-RECOVER-USDT-"+recoveredUsdt.add(takeUsdt).toPlainString(),id,"TEAM_COMMISSION","USDT","OUT",takeUsdt,"SUCCESS","Direct referral recovery | "+no);
            if(takeNex.signum()>0)ledger.postLedgerEntry(no+"-RECOVER-NEX-"+recoveredNex.add(takeNex).toPlainString(),id,"TEAM_COMMISSION","UVT","OUT",takeNex,"SUCCESS","Direct referral recovery | "+no);
        }
        recoveredUsdt=recoveredUsdt.add(takeUsdt);recoveredNex=recoveredNex.add(takeNex);
        BigDecimal pendingUsdt=dueUsdt.subtract(takeUsdt),pendingNex=dueNex.subtract(takeNex);
        boolean complete=targetUsdt.compareTo(money(row,"amount_usdt"))>=0&&targetNex.compareTo(money(row,"amount_nex"))>=0;
        String status=complete?(pendingUsdt.signum()>0||pendingNex.signum()>0?"RECOVERY_PENDING":"REVERSED"):text(row,"status");
        mapper.assetRecovery(no,targetUsdt,targetNex,complete?1:0,complete?BigDecimal.ONE:BigDecimal.ZERO,recoveredUsdt,recoveredNex,pendingUsdt,pendingNex,status);
        if(targetUsdt.signum()>0&&row.get("usdt_event_id")!=null)mapper.recoveredEventStatus(number(row,"usdt_event_id"),pendingUsdt.signum()>0?"RECOVERY_PENDING":"REVERSED");
        if(targetNex.signum()>0&&row.get("nex_event_id")!=null)mapper.recoveredEventStatus(number(row,"nex_event_id"),pendingNex.signum()>0?"RECOVERY_PENDING":"REVERSED");
        if (ACCOUNT_PAUSE.equals(text(row,"reason"))) mapper.clearFinishedSponsorPause(no);
        mapper.reverseReleaseEntries(id,targetUsdt.signum()>0?no+":USDT":no+":NONE",targetNex.signum()>0?no+":NEX":no+":NONE");
        if(capture!=null)supportFund.recorded(capture);
    }
    @Transactional(rollbackFor=Exception.class)
    public boolean releaseEvent(Long eventId){
        String no=mapper.groupForEvent(eventId);if(no==null)throw new BizException(404,"DIRECT_REFERRAL_GROUP_NOT_FOUND");
        var row=mapper.group(no);return releaseSelected(no,"network".equals(text(row,"source_type"))?eventId:null,false);
    }

    public List<DirectReferralMapper.SponsorChange> sponsorChanges(long cursor) {
        var scope = policies.scope();
        return mapper.sponsorChanges(scope.sourceEnvironment(), scope.runId(), scope.sandbox(), cursor);
    }

    @Transactional(rollbackFor=Exception.class)
    public void syncSponsor(DirectReferralMapper.SponsorChange change) {
        var row = change.settlementNo() == null ? null : lock(change.settlementNo());
        if (row != null && !Set.of("COOLING","FROZEN").contains(text(row,"status"))) return;
        String account = mapper.lockSponsorStatus(change.userId(), policies.scope().sandbox());
        if (row == null) {
            var event = mapper.lockLegacyEvent(change.eventId());
            if (event == null || event.settlementNo() != null || !change.userId().equals(event.userId())
                    || !change.kind().equals(event.kind())) return;
        }
        if ("FROZEN".equals(account)) {
            if (row == null) mapper.pauseForSponsor(change.eventId(), null);
            else pauseGroup(row);
        } else if ("ACTIVE".equals(account) && !held(change.userId(), change.kind())) {
            if (row == null) mapper.resumeForSponsor(change.eventId(), null, null);
            else resumePausedGroup(row);
        }
    }

    private void pauseGroup(Map<String,Object> row) {
        if ("COOLING".equals(text(row,"status"))) {
            mapper.groupStatus(text(row,"settlement_no"), "FROZEN", ACCOUNT_PAUSE);
        }
        mapper.pauseForSponsor(number(row,"usdt_event_id"), number(row,"nex_event_id"));
    }

    private void resumePausedGroup(Map<String,Object> row) {
        mapper.resumeForSponsor(number(row,"usdt_event_id"), number(row,"nex_event_id"), time(row,"release_at"));
        if (ACCOUNT_PAUSE.equals(text(row,"reason"))) mapper.clearFinishedSponsorPause(text(row,"settlement_no"));
    }

    private boolean releaseSelected(String no,Long selectedEvent,boolean manual){
        lockPurchaseSource(no);var row=lock(no);String status=text(row,"status");
        boolean networkAsset=selectedEvent!=null&&"network".equals(text(row,"source_type"));
        if (!manual && !networkAsset && "FROZEN".equals(status) && ACCOUNT_PAUSE.equals(text(row,"reason"))) return false;
        if(flag(row,"reversal_recorded")||CLOSED_GROUP_STATES.contains(status)||(!networkAsset&&"FROZEN".equals(status)))
            throw new LockedStatusConflict("DIRECT_REFERRAL_RELEASE_STATE_CONFLICT");
        if(!Set.of("COOLING","FROZEN","UNLOCKED").contains(status))throw new BizException(409,"DIRECT_REFERRAL_RELEASE_STATE_CONFLICT");
        if(time(row,"release_at").isAfter(now()))throw new BizException(409,"DIRECT_REFERRAL_COOLING_ACTIVE");
        if(Set.of("direct_purchase","network").contains(text(row,"source_type"))){
            var source=purchaseSource(text(row,"source_ref"));
            if(source==null)throw new BizException(409,"DIRECT_REFERRAL_SOURCE_REFUNDED");
            if(Integer.valueOf(1).equals(source.refunded()))throw new LockedStatusConflict("DIRECT_REFERRAL_SOURCE_REFUNDED");
            var scope=policies.scope();var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),text(row,"source_ref"));
            if(order!=null&&"CONFLICT".equals(text(order,"settlement_mode")))throw new BizException(409,"UNILEVEL_SOURCE_REQUIRES_REVIEW");
        }
        Long id=number(row,"beneficiary_user_id");int sandbox=scope(row);
        String account = mapper.lockSponsorStatus(id,sandbox);
        if ("FROZEN".equals(account)) {
            if (manual) throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_FROZEN");
            pauseGroup(row);
            return false;
        }
        if(!"ACTIVE".equals(account)||mapper.lockWallet(id,sandbox)==null)throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_UNAVAILABLE");
        if (held(id,text(row,"source_type"))) {
            if (!manual && networkAsset) return false;
            throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_FROZEN");
        }
        var events=mapper.lockEvents(number(row,"usdt_event_id"),number(row,"nex_event_id"));
        int expected=(money(row,"amount_usdt").signum()>0?1:0)+(money(row,"amount_nex").signum()>0?1:0);
        if(events.size()!=expected)throw new BizException(409,"DIRECT_REFERRAL_GROUP_STATE_CONFLICT");
        record ReleasableAsset(Long eventId, String currency, BigDecimal amount) {}
        List<ReleasableAsset> releasable=new ArrayList<>();
        for(var event:events){
            Long eventId=number(event,"id");
            if(selectedEvent!=null&&!selectedEvent.equals(eventId))continue;
            String asset=text(event,"currency"),suffix=("USDT".equals(asset)?"usdt":"nex");BigDecimal amount=money(row,"amount_"+suffix);
            if(amount.signum()<=0||money(row,"cancelled_"+suffix).compareTo(amount)>=0||assetCredited(row,suffix))continue;
            String eventStatus=text(event,"status");
            // Network siblings can be frozen, resumed or reversed independently.
            if (!manual && networkAsset && "FROZEN".equals(eventStatus)
                    && text(event,"frozenFromStatus").startsWith("SPONSOR:")) return false;
            if(!Set.of("COOLING","PENDING","UNLOCKED").contains(eventStatus))
                throw groupStateConflict(CLOSED_GROUP_STATES.contains(eventStatus)||Set.of("FROZEN","SETTLED","PAID","WITHDRAWN").contains(eventStatus));
            releasable.add(new ReleasableAsset(eventId,asset,amount));
        }
        String type=sandbox==1?"MOCK_DIRECT_REFERRAL":"DIRECT_REFERRAL";boolean changed=false,newUsdt=false;
        for(var entry:releasable){
            String asset=entry.currency();BigDecimal amount=entry.amount();
            earnings.creditReward(id,type,no+":"+("USDT".equals(asset)?"USDT":"NEX"),asset,amount,text(row,"source_environment"),no+":"+("USDT".equals(asset)?"USDT":"NEX"));
            if ("USDT".equals(asset)) {
                ledger.postLedgerEntryWithActualBalance(no+"-RELEASE",id,"TEAM_COMMISSION",asset,"IN",amount,"SUCCESS","Direct referral wallet release | "+no);
            } else {
                ledger.postLedgerEntry(no+"-RELEASE",id,"TEAM_COMMISSION",asset,"IN",amount,"SUCCESS","Direct referral wallet release | "+no);
            }
            mapper.creditedAsset(no,asset);mapper.recoveredEventStatus(entry.eventId(),"UNLOCKED");changed=true;if("USDT".equals(asset))newUsdt=true;
        }
        var after=mapper.group(no);int credited=0;boolean all=true;
        for(String suffix:List.of("usdt","nex")){
            BigDecimal amount=money(after,"amount_"+suffix);if(amount.signum()<=0||money(after,"cancelled_"+suffix).compareTo(amount)>=0)continue;
            if(assetCredited(after,suffix))credited++;else all=false;
        }
        if(mapper.withdrawableReleaseCount(id,no+":USDT",no+":NEX")!=credited)throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_FROZEN");
        if(all&&row.get("credited_at")==null)mapper.credited(no);
        if(newUsdt)outbox.publish("DIRECT_REFERRAL",no,"commission.paid",Map.of("userId",id,"kind",text(row,"source_type"),
                "currency","USDT","amount",money(row,"amount_usdt"),"sourceUserId",number(row,"source_user_id"),
                "layer",row.getOrDefault("layer_no",1),"orderNo",text(row,"source_ref"),"commissionEventId",number(row,"usdt_event_id")));
        return changed;
    }
    private boolean assetCredited(Map<String,Object> row,String asset){return row.get("credited_"+asset+"_at")!=null||(row.get("credited_at")!=null&&row.get("credited_usdt_at")==null&&row.get("credited_nex_at")==null);}
    @Transactional(rollbackFor=Exception.class)
    public int prepareSettlement(String kind,String ref,Long claimedUserId) {
        if(!KINDS.contains(kind)||ref==null||ref.isBlank()||ref.length()>96)throw new BizException(422,"DIRECT_REFERRAL_SOURCE_INVALID");
        var scope=policies.scope();
        // The immutable business row serializes all envelopes, including new event IDs and changed sponsors.
        var source="direct_purchase".equals(kind)?purchaseSource(ref):mapper.earning(ref);
        if(source==null)throw new BizException(409,"DIRECT_REFERRAL_SOURCE_NOT_FOUND");
        if(claimedUserId==null||!claimedUserId.equals(source.userId()))throw new BizException(409,"DIRECT_REFERRAL_SOURCE_USER_MISMATCH");
        if(!Integer.valueOf(scope.sandbox()).equals(source.sandbox()))throw new BizException(409,"DIRECT_REFERRAL_SOURCE_ENVIRONMENT_MISMATCH");
        if(source.sourceOccurredAt()==null)throw new BizException(409,"DIRECT_REFERRAL_SOURCE_NOT_CONFIRMED");
        // The same revision lock serializes first-generation selection with activation and pause approvals.
        if("direct_purchase".equals(kind))policies.lockSevenLayerRevision();
        boolean sevenLayerActive=policies.sevenLayerActiveForUpdate(source.sourceOccurredAt());
        if("direct_purchase".equals(kind)&&(sevenLayerActive||mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),ref)!=null||mapper.historicalNetwork(ref)>0||mapper.historicalDirect(ref)>0))return settleSeven(ref,source,scope);
        String existing=mapper.existing(scope.sourceEnvironment(),scope.runId(),kind,ref);
        if(existing!=null)return 0;
        boolean purchase="direct_purchase".equals(kind);
        var policy=purchase?policies.atForUpdate(source.sourceOccurredAt()):policies.atForShare(source.sourceOccurredAt());
        var rule=purchase?policy.purchase():policy.deviceEarning();
        String reason="";
        if(!Integer.valueOf(1).equals(source.valid()))reason="SOURCE_NOT_ELIGIBLE";
        else if(Integer.valueOf(1).equals(source.refunded()))reason="SOURCE_REFUNDED";
        // Before the immutable seven-layer cutover, the legacy direct policy must not create new rewards.
        // Existing settlements above are retained; a rejected snapshot keeps the source auditable.
        else if(!sevenLayerActive&&policy.policyVersion()>0)reason="SEVEN_LAYER_NOT_ACTIVE";
        else if(!rule.enabled())reason="POLICY_DISABLED_OR_NOT_EFFECTIVE";
        else if(source.sponsorUserId()==null||source.sponsorUserId().equals(source.userId()))reason="NO_ELIGIBLE_DIRECT_SPONSOR";
        else if(zero(source.amountUsdt()).signum()<=0&&zero(source.amountNex()).signum()<=0)reason="ZERO_PAID_SOURCE";
        boolean mayPaySecond = reason.isEmpty() && !purchase && rule.level2RatePct().signum() > 0;
        if (reason.isEmpty() && (mapper.lockSponsorStatus(source.sponsorUserId(), scope.sandbox()) == null
                || mapper.lockWallet(source.sponsorUserId(), scope.sandbox()) == null)) reason = "SPONSOR_UNAVAILABLE";
        BigDecimal basis = zero(source.amountUsdt());
        String status=reason.isEmpty()?"WAITING_CALCULATION":"REJECTED";
        String no="DR-"+UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
        LocalDateTime releaseAt=source.sourceOccurredAt().plusDays(rule.coolingDays());
        var row=new LinkedHashMap<String,Object>();
        row.put("settlementNo",no);row.put("sourceEnvironment",scope.sourceEnvironment());row.put("runId",scope.runId());
        row.put("sourceType",kind);row.put("sourceRef",ref);row.put("sourceUserId",source.userId());row.put("beneficiaryUserId",source.sponsorUserId());
        row.put("sourceUserName",mask(source.sourceUserName()));row.put("sourceDeviceId",source.sourceDeviceId());row.put("sourceOccurredAt",source.sourceOccurredAt());
        row.put("policyVersion",policy.policyVersion());row.put("policySnapshot",encode(Map.of("policy",policy,"sourceAmountNex",zero(source.amountNex()),"orderBudget",false)));row.put("basisUsdt",basis);row.put("nexUsdtPrice",null);
        row.put("layerNo",1);row.put("priceLockedAt",null);
        row.put("amountUsdt",BigDecimal.ZERO);row.put("amountNex",BigDecimal.ZERO);row.put("status",status);row.put("releaseAt",releaseAt);row.put("reason",reason);
        if(mapper.insertSettlement(row)!=1)throw new BizException(409,"DIRECT_REFERRAL_INSERT_CONFLICT");
        int prepared = reason.isEmpty() ? 1 : 0;
        if (mayPaySecond) {
            Long second = mapper.earningUpline(source.sponsorUserId(), scope.sandbox());
            if (second != null && !second.equals(source.userId()) && !second.equals(source.sponsorUserId())
                    && mapper.lockSponsorStatus(second, scope.sandbox()) != null && mapper.lockWallet(second, scope.sandbox()) != null) {
                row.put("settlementNo", "DR-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT));
                row.put("beneficiaryUserId", second);
                row.put("layerNo", 2);
                row.put("status", "WAITING_CALCULATION");
                row.put("reason", "");
                if (mapper.insertSettlement(row) != 1) throw conflict();
                prepared++;
            }
        }
        return !purchase && prepared == 0 ? NEW_REJECTED_EARNING : prepared;
    }

    @SuppressWarnings("unchecked")
    private int settleSeven(String ref,DirectReferralMapper.Source source,DirectReferralPolicyService.Scope scope) {
        if(!Integer.valueOf(1).equals(source.valid()))throw new BizException(409,"UNILEVEL_ORDER_NOT_PAID");
        var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),ref);
        if(order==null){
            long revision=policies.lockSevenLayerRevision();
            int network=mapper.historicalNetwork(ref),direct=mapper.historicalDirect(ref);
            String mode=network>0&&direct>0?"CONFLICT":network>0?"LEGACY_7":direct>0?"DIRECT_ONLY_V1":"SEVEN_V2";
            boolean sevenV2="SEVEN_V2".equals(mode);
            if(sevenV2&&policies.sevenLayerPausedForUpdate())throw new BizException(409,DirectReferralPolicyService.PAUSED_ERROR);
            var policy=policies.atForUpdate(source.sourceOccurredAt());
            BigDecimal paidUsdt=source.amountUsdt();
            var plan=sevenV2?requireUnilevel().prepareBudget(source.userId(),source.sponsorUserId(),
                    paidUsdt, policies.rankPurchaseForUpdate(source.sourceOccurredAt())):Map.<String,Object>of();
            if(sevenV2)for(var item:(List<Map<String,Object>>)plan.get("layers")){
                Long id=(Long)item.get("beneficiaryUserId");if(id!=null&&mapper.sourceMember(id,scope.sandbox())==null)throw new BizException(409,"UNILEVEL_CHAIN_ENVIRONMENT_MISMATCH");
            }
            var value=new LinkedHashMap<String,Object>();value.put("sourceEnvironment",scope.sourceEnvironment());value.put("runId",scope.runId());value.put("orderNo",ref);
            value.put("sourceUserId",source.userId());value.put("sourceOccurredAt",source.sourceOccurredAt());value.put("preparedAt",now());value.put("settlementMode",mode);
            value.put("splitEnabled",policy.schemaVersion()==2&&policy.purchase().enabled());value.put("policyVersion",policy.policyVersion());value.put("sevenLayerRevision",revision);
            value.put("policySnapshot",encode(policy));value.put("chainAndRules",encode(plan));value.put("allocatedBudgetUsdt",plan.getOrDefault("allocatedBudgetUsdt",BigDecimal.ZERO));
            value.put("status","CONFLICT".equals(mode)?"REQUIRES_REVIEW":"PREPARED");
            value.put("reason","CONFLICT".equals(mode)?"MIXED_HISTORICAL_MODES":sevenV2&&paidUsdt.signum()==0?"ZERO_PAID_SOURCE":"");
            if(mapper.insertOrder(value)!=1)throw conflict();order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),ref);
        }
        if(!"SEVEN_V2".equals(text(order,"settlement_mode")))return 0;
        if(flag(order,"refund_confirmed")||Integer.valueOf(1).equals(source.refunded())) {mapper.orderStatus(number(order,"id"),"REFUNDED",1);return 0;}
        var groups=mapper.orderGroups(scope.sourceEnvironment(),scope.runId(),ref);
        if(!groups.isEmpty())return 0;
        try{
            var plan=json.readTree(text(order,"chain_and_rules"));var policy=json.readValue(text(order,"policy_snapshot"),DirectReferralPolicy.class);
            LocalDateTime releaseAt=time(order,"prepared_at").plusDays(plan.path("coolingDays").asInt());int emitted=0;
            for(var item:plan.path("layers")) {
                if(item.path("budgetUsdt").decimalValue().signum()<=0)continue;
                int layer=item.path("layer").asInt();Long beneficiary=item.path("beneficiaryUserId").longValue();
                boolean split=layer==1&&flag(order,"split_enabled");String kind=split?"direct_purchase":"network";
                var row=new LinkedHashMap<String,Object>();String no="DR-"+UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
                row.put("settlementNo",no);row.put("sourceEnvironment",scope.sourceEnvironment());row.put("runId",scope.runId());row.put("sourceType",kind);row.put("sourceRef",ref);row.put("layerNo",layer);
                row.put("sourceUserId",source.userId());row.put("beneficiaryUserId",beneficiary);row.put("sourceUserName",mask(source.sourceUserName()));row.put("sourceDeviceId",null);
                row.put("sourceOccurredAt",time(order,"source_occurred_at"));row.put("policyVersion",number(order,"policy_version"));row.put("policySnapshot",encode(Map.of("policy",policy,"orderBudget",true,"orderBasisUsdt",plan.path("orderBasisUsdt").decimalValue(),"sourceAmountNex",BigDecimal.ZERO)));
                row.put("basisUsdt",item.path("budgetUsdt").decimalValue());row.put("nexUsdtPrice",null);row.put("priceLockedAt",null);
                row.put("amountUsdt",split?BigDecimal.ZERO:item.path("budgetUsdt").decimalValue());row.put("amountNex",split?BigDecimal.ZERO:item.path("legacyNex").decimalValue());
                boolean accountFrozen = !split && "FROZEN".equals(mapper.lockSponsorStatus(beneficiary,scope.sandbox()));
                row.put("status",split?"WAITING_CALCULATION":accountFrozen||held(beneficiary,kind)?"FROZEN":"COOLING");
                row.put("releaseAt",releaseAt);row.put("reason",split?"PRICE_PENDING":accountFrozen?ACCOUNT_PAUSE:"");
                if(mapper.insertSettlement(row)!=1)throw conflict();
                emitted++;
            }
            return emitted;
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("UNILEVEL_SNAPSHOT_INVALID",e);}
    }
    private UnilevelCommissionService requireUnilevel(){if(unilevel==null)throw new BizException(503,"UNILEVEL_ENGINE_UNAVAILABLE");return unilevel;}

    public void resumeSource(String kind,String ref) {
        var scope=policies.scope();var target=self==null?this:self.getObject();
        if("direct_purchase".equals(kind)){
            var source=target.purchaseSource(ref);var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),ref);
            if(order!=null&&"CONFLICT".equals(text(order,"settlement_mode")))throw new BizException(409,"UNILEVEL_SOURCE_REQUIRES_REVIEW");
            if(source!=null&&Integer.valueOf(1).equals(source.refunded())){target.refund(ref);return;}
        }
        if ("direct_device_earning".equals(kind)) {
            if (!target.resumeEarning(ref)) throw new BizException(503, "DIRECT_REFERRAL_PRICE_UNAVAILABLE");
            return;
        }
        var groups = mapper.orderGroups(scope.sourceEnvironment(),scope.runId(),ref);
        RuntimeException failed=null;
        for(String no:groups)try{target.resumeGroup(no);}catch(RuntimeException failure){failed=failure;}
        // Deep layers remain independently recoverable when the L1 price/asset write fails.
        if(failed!=null)throw failed;
    }
    public void resumeGroup(String no) {
        var target=self==null?this:self.getObject();
        var row=mapper.group(no);
        if (row != null && "direct_device_earning".equals(text(row,"source_type"))) {
            scope(row);
            target.resumeEarning(text(row,"source_ref"));
            return;
        }
        target.calculateWaiting(no);
        target.materializeGroup(no);
    }

    @Transactional(rollbackFor=Exception.class)
    public boolean resumeEarning(String ref) {
        var scope = policies.scope();
        mapper.lockEarningReceipt(ref);
        var groups = mapper.lockEarningGroups(scope.sourceEnvironment(), scope.runId(), ref);
        var waiting = new ArrayList<Map<String,Object>>();
        for (var row : groups) {
            if (prepareCalculation(row)) waiting.add(row);
        }
        if (!waiting.isEmpty()) {
            var priced = groups.stream().filter(row -> row.get("nex_usdt_price") != null).findFirst();
            BigDecimal price = priced.isPresent() ? money(priced.get(), "nex_usdt_price") : policies.price();
            if (price == null) {
                boolean allPaused = true;
                for (var row : waiting) allPaused &= pauseUnpriced(row);
                if (!allPaused) return false;
            } else {
                LocalDateTime lockedAt = priced.isPresent() ? time(priced.get(), "price_locked_at") : now();
                for (var row : waiting) calculate(row, price, lockedAt);
            }
        }
        for (var row : groups) {
            if (row.get("usdt_event_id") == null) {
                materializeGroup(text(row, "settlement_no"));
            }
        }
        return true;
    }
    @Transactional(rollbackFor=Exception.class)
    public void materializeGroup(String no){
        lockPurchaseSource(no);var row=lock(no);
        if(Set.of("COOLING","FROZEN").contains(text(row,"status"))&&row.get("usdt_event_id")==null
                && !UNPRICED_PAUSE.equals(text(row,"reason")))materialize(no);
    }

    /** Must precede an event/wallet lock, including F5 reissues whose order_no was changed. */
    public void lockEventSource(Long eventId,boolean requirePaid) {
        String order=mapper.sourceOrderForEvent(eventId);if(order==null)return;
        var source=purchaseSource(order);
        if(requirePaid&&(source==null||Integer.valueOf(1).equals(source.refunded())))throw new BizException(409,"COMMISSION_SOURCE_REFUNDED");
    }
    /** All batches acquire original orders in the same order before any event or wallet lock. */
    public void lockEventSources(Collection<Long> eventIds,boolean requirePaid) {
        var orders=new TreeSet<String>();
        for(Long eventId:eventIds){String order=mapper.sourceOrderForEvent(eventId);if(order!=null)orders.add(order);}
        for(String order:orders){var source=purchaseSource(order);if(requirePaid&&(source==null||Integer.valueOf(1).equals(source.refunded())))throw new BizException(409,"COMMISSION_SOURCE_REFUNDED");}
    }
    private void recoverReissues(String order,DirectReferralPolicyService.Scope scope) {
        for(var event:mapper.reissueDescendants(order)) {
            Long id=number(event,"id"),user=number(event,"user_id");String asset=text(event,"currency");
            var prior=mapper.eventRecovery(id);BigDecimal target=flag(event,"credited")&&!flag(event,"reversed")?money(event,"amount"):BigDecimal.ZERO;
            BigDecimal recovered=money(prior==null?Map.of():prior,"recovered_amount"),due=target.subtract(recovered).max(BigDecimal.ZERO);
            var wallet=mapper.lockWallet(user,scope.sandbox());BigDecimal balance=wallet==null?BigDecimal.ZERO:"USDT".equals(asset)?wallet.usdt():wallet.nex();
            var capture=scope.sandbox()==0&&supportFund!=null?supportFund.begin("R:"+id):null;
            BigDecimal take=due.min(zero(balance).max(BigDecimal.ZERO));
            if(take.signum()>0){
                if(mapper.debit(user,scope.sandbox(),"USDT".equals(asset)?take:BigDecimal.ZERO,"UVT".equals(asset)?take:BigDecimal.ZERO)!=1)throw conflict();
                recovered=recovered.add(take);ledger.postLedgerEntry("DR-REISSUE-"+id+"-RECOVER-"+recovered.toPlainString(),user,"TEAM_COMMISSION",asset,"OUT",take,"SUCCESS","Seven layer reissue recovery | "+order);
            }
            BigDecimal pending=target.subtract(recovered).max(BigDecimal.ZERO);
            mapper.saveEventRecovery(id,order,scope.sourceEnvironment(),scope.runId(),user,asset,target,recovered,pending);
            mapper.recoveredEventStatus(id,pending.signum()>0?"RECOVERY_PENDING":"REVERSED");
            if(capture!=null)supportFund.recorded(capture);
        }
    }

    /** The source, sponsor, rules and deadline are already durable; a missing price is a recoverable fact. */
    @Transactional(rollbackFor=Exception.class)
    public boolean calculateWaiting(String no) {
        lockPurchaseSource(no);var row=lock(no);
        if(!prepareCalculation(row))return false;
        if("direct_purchase".equals(text(row,"source_type"))){var source=purchaseSource(text(row,"source_ref"));if(source==null||Integer.valueOf(1).equals(source.refunded())){reverse(no,BigDecimal.ONE);return false;}}
        BigDecimal price=policies.price();if(price==null){pauseUnpriced(row);return false;}
        return calculate(row, price, now());
    }

    // A missing quote must not create zero-value events or keep a frozen sponsor in the retry queue.
    private boolean pauseUnpriced(Map<String,Object> row) {
        if (!"FROZEN".equals(mapper.lockSponsorStatus(number(row,"beneficiary_user_id"),scope(row)))) return false;
        mapper.groupStatus(text(row,"settlement_no"), "FROZEN", UNPRICED_PAUSE);
        return true;
    }

    private boolean prepareCalculation(Map<String,Object> row) {
        if ("WAITING_CALCULATION".equals(text(row,"status"))) return true;
        if (!"FROZEN".equals(text(row,"status")) || !UNPRICED_PAUSE.equals(text(row,"reason"))) return false;
        Long id = number(row,"beneficiary_user_id");
        if (!"ACTIVE".equals(mapper.lockSponsorStatus(id,scope(row))) || held(id,text(row,"source_type"))) return false;
        mapper.groupStatus(text(row,"settlement_no"), "WAITING_CALCULATION", "PRICE_PENDING");
        return true;
    }

    private boolean calculate(Map<String,Object> row, BigDecimal price, LocalDateTime lockedAt) {
        String no = text(row, "settlement_no");
        try{
            var snapshot=json.readTree(text(row,"policy_snapshot"));var policy=json.treeToValue(snapshot.has("policy")?snapshot.get("policy"):snapshot,DirectReferralPolicy.class);
            boolean budget=snapshot.path("orderBudget").asBoolean();String kind=text(row,"source_type");var rule="direct_device_earning".equals(kind)?policy.deviceEarning():policy.purchase();
            BigDecimal basis=money(row,"basis_usdt");
            if ("direct_device_earning".equals(kind)) {
                basis = basis.add(snapshot.path("sourceAmountNex").decimalValue().multiply(price));
                if (number(row, "layer_no") != null && number(row, "layer_no") == 2) {
                    rule = new DirectReferralPolicy.Rule(true, rule.level2RatePct(), rule.usdtSharePct(), rule.coolingDays());
                }
            }
            var amounts=(budget?new DirectReferralPolicy.Rule(true,new BigDecimal("100"),rule.usdtSharePct(),rule.coolingDays()):rule).calculate(basis,price);
            Long id = number(row,"beneficiary_user_id");
            boolean accountFrozen = amounts.payable() && "FROZEN".equals(mapper.lockSponsorStatus(id,scope(row)));
            String status=!amounts.payable()?"REJECTED":accountFrozen||held(id,kind)?"FROZEN":"COOLING";
            String reason=!amounts.payable()?"BELOW_DUAL_ASSET_PRECISION":accountFrozen?ACCOUNT_PAUSE:"";
            if(mapper.calculated(no,price,lockedAt,basis,amounts.payable()?amounts.usdt():BigDecimal.ZERO,amounts.payable()?amounts.nex():BigDecimal.ZERO,status,reason)!=1)throw conflict();
            return true;
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("DIRECT_REFERRAL_SNAPSHOT_INVALID",e);}
    }
    private void materialize(String no) {
        var row=lock(no);if(row.get("usdt_event_id")!=null)return;
        Long usdtId=null,nexId=null;int layer=row.get("layer_no") instanceof Number n?n.intValue():1;
        BigDecimal orderBasis=money(row,"basis_usdt");
        try{var snapshot=json.readTree(text(row,"policy_snapshot"));if(snapshot.path("orderBudget").asBoolean()){
            if(snapshot.has("orderBasisUsdt"))orderBasis=snapshot.path("orderBasisUsdt").decimalValue();
            else {var scope=policies.scope();var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),text(row,"source_ref"));var plan=json.readTree(text(order,"chain_and_rules"));if(!plan.has("orderBasisUsdt"))throw new BizException(503,"UNILEVEL_SNAPSHOT_BASIS_MISSING");orderBasis=plan.path("orderBasisUsdt").decimalValue();}
        }}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("UNILEVEL_SNAPSHOT_INVALID",e);}
        for(String asset:List.of("USDT","UVT")){
            BigDecimal amount=money(row,"amount_"+("USDT".equals(asset)?"usdt":"nex"));if(amount.signum()<=0)continue;
            if(mapper.insertLayerCommission(number(row,"beneficiary_user_id"),text(row,"source_type"),number(row,"source_user_id"),text(row,"source_user_name"),layer,text(row,"source_ref"),orderBasis,"USDT".equals(asset)?amount:BigDecimal.ZERO,"UVT".equals(asset)?amount:BigDecimal.ZERO,asset,text(row,"status"),time(row,"release_at"),no,ACCOUNT_PAUSE.equals(text(row,"reason")))!=1)throw conflict();
            if("USDT".equals(asset))usdtId=mapper.lastId();else nexId=mapper.lastId();
        }
        if(mapper.linkEvents(no,usdtId,nexId)!=1)throw conflict();
        if (!"direct_device_earning".equals(text(row, "source_type"))
                && "COOLING".equals(text(row, "status")) && !time(row, "release_at").isAfter(now())) release(no);
    }

    private boolean held(Long id,String kind){
        if(mapper.suspended(id,kind)>0)return true;
        var cluster=releaseMapper.riskCluster(id);
        return cluster!=null&&(Set.of("detected","flagged","frozen").contains(String.valueOf(cluster.status()).toLowerCase(Locale.ROOT))
                ||(cluster.accountCount()!=null&&cluster.accountCount()>=risk.pendingFrom()));
    }

    String legacySponsorBlockReason(Long eventId, String target, boolean automatic) {
        Long userId = mapper.eventSponsorId(eventId);
        if (userId == null) return null; // Other commission kinds retain their own release rules.
        // Match syncSponsor. The event must still be ungrouped and owned by the locked user.
        String account = mapper.lockLegacySponsorStatus(userId);
        var event = mapper.lockLegacyEvent(eventId);
        if (event == null || event.settlementNo() != null || !userId.equals(event.userId())) throw conflict();
        if ("FROZEN".equals(account)) {
            if (automatic) mapper.pauseForSponsor(eventId, null);
            return "DIRECT_REFERRAL_SPONSOR_FROZEN";
        }
        // Resuming cooling removes the marker. Recheck all holds at the actual payout.
        if ("UNLOCKED".equals(target) || event.frozenFrom() != null && event.frozenFrom().startsWith("SPONSOR:")) {
            if (!"ACTIVE".equals(account)) return "DIRECT_REFERRAL_SPONSOR_UNAVAILABLE";
            if (held(userId, event.kind())) return "DIRECT_REFERRAL_SPONSOR_FROZEN";
        }
        return null;
    }

    @Transactional(rollbackFor=Exception.class)
    public void changeStatus(Long eventId,String target,Long expectedVersion){
        String no=mapper.groupForEvent(eventId);if(no==null)throw new BizException(404,"DIRECT_REFERRAL_GROUP_NOT_FOUND");
        lockPurchaseSource(no);
        var row=lock(no);var events=mapper.lockEvents(number(row,"usdt_event_id"),number(row,"nex_event_id"));
        var requested=events.stream().filter(e->eventId.equals(number(e,"id"))).findFirst().orElseThrow(DirectReferralService::conflict);
        if(expectedVersion==null||!expectedVersion.equals(number(requested,"version")))throw new BizException(409,"F5_COMMISSION_VERSION_CONFLICT");
        String current=text(row,"status");
        if ("COOLING".equals(target) && "FROZEN".equals(text(requested,"status"))) {
            Long id = number(row,"beneficiary_user_id");
            String account = mapper.lockSponsorStatus(id,scope(row));
            if ("FROZEN".equals(account) || held(id,text(row,"source_type")))
                throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_FROZEN");
            if (text(requested,"frozenFromStatus").startsWith("SPONSOR:")) {
                if (!"ACTIVE".equals(account)) throw new BizException(409,"DIRECT_REFERRAL_SPONSOR_UNAVAILABLE");
                if ("network".equals(text(row,"source_type"))) {
                    mapper.resumeForSponsor(eventId,null,time(row,"release_at"));
                    if (ACCOUNT_PAUSE.equals(text(row,"reason"))) mapper.clearFinishedSponsorPause(no);
                } else resumePausedGroup(row);
                return;
            }
        }
        if("network".equals(text(row,"source_type"))){
            String from=text(requested,"status");
            if("UNLOCKED".equals(target)){releaseSelected(no,eventId,true);return;}
            if(("FROZEN".equals(target)&&Set.of("COOLING","PENDING").contains(from))||("COOLING".equals(target)&&"FROZEN".equals(from))){
                String unfreezeBlocked=OpsTeamService.commissionUnfreezeBlockedReason(from,target,requested.get("unlockAt"));
                if(unfreezeBlocked!=null)throw new BizException(409,unfreezeBlocked);
                mapper.recoveredEventStatus(eventId,target);
                if ("COOLING".equals(target) && ACCOUNT_PAUSE.equals(text(row,"reason"))) mapper.clearFinishedSponsorPause(no);
                return;
            }
            throw groupStateConflict(Set.of("FROZEN","COOLING").contains(target)
                    &&(CLOSED_GROUP_STATES.contains(from)||Set.of("COOLING","PENDING","FROZEN","UNLOCKED").contains(from)));
        }
        if("UNLOCKED".equals(target)){releaseSelected(no,null,true);return;}
        if("REJECTED".equals(target))throw new BizException(409,"DIRECT_REFERRAL_REVERSE_REQUIRES_F5_COMMAND");
        if(("FROZEN".equals(target)&&"COOLING".equals(current))||("COOLING".equals(target)&&"FROZEN".equals(current))){
            mapper.groupStatus(no,target,"F5_GROUP_STATUS");mapper.eventStatus(number(row,"usdt_event_id"),number(row,"nex_event_id"),target);return;
        }
        throw groupStateConflict(Set.of("FROZEN","COOLING").contains(target)
                &&(CLOSED_GROUP_STATES.contains(current)||Set.of("COOLING","FROZEN","UNLOCKED").contains(current)));
    }

    public void refund(String orderNo){
        var target=self==null?this:self.getObject();var groups=target.confirmRefund(orderNo);
        RuntimeException failed=null;
        for(String no:groups)try{target.reverse(no,BigDecimal.ONE);}catch(RuntimeException failure){target.markRecoveryFailure(no);failed=failure;}
        try{target.recoverOrderReissues(orderNo);}catch(RuntimeException failure){failed=failure;}
        if(failed!=null)throw failed;
    }
    @Transactional(rollbackFor=Exception.class)
    public List<String> confirmRefund(String orderNo){
        var source=purchaseSource(orderNo);
        if(source==null||!Integer.valueOf(1).equals(source.refunded()))throw new BizException(409,"DIRECT_REFERRAL_REFUND_NOT_CONFIRMED");
        var scope=policies.scope();var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),orderNo);
        if(order!=null&&"SEVEN_V2".equals(text(order,"settlement_mode"))){
            mapper.orderStatus(number(order,"id"),"REFUNDED",1);
            return mapper.orderGroups(scope.sourceEnvironment(),scope.runId(),orderNo);
        }else return mapper.purchaseGroups(orderNo);
    }
    @Transactional(rollbackFor=Exception.class)
    public void recoverOrderReissues(String orderNo){var scope=policies.scope();var source=purchaseSource(orderNo);var order=mapper.lockOrder(scope.sourceEnvironment(),scope.runId(),orderNo);
        if(source==null||!Integer.valueOf(1).equals(source.refunded())||order==null||!"SEVEN_V2".equals(text(order,"settlement_mode")))return;
        recoverReissues(orderNo,scope);
    }
    @Transactional(rollbackFor=Exception.class)
    public void markRecoveryFailure(String no){lockPurchaseSource(no);var row=lock(no);
        var capture=scope(row)==0&&supportFund!=null?supportFund.beginFailure("S:"+no):null;
        BigDecimal usdt=money(row,"recovered_usdt"),nex=money(row,"recovered_nex");
        BigDecimal pendingUsdt=assetCredited(row,"usdt")?money(row,"amount_usdt").subtract(usdt).max(BigDecimal.ZERO):BigDecimal.ZERO;
        BigDecimal pendingNex=assetCredited(row,"nex")?money(row,"amount_nex").subtract(nex).max(BigDecimal.ZERO):BigDecimal.ZERO;
        mapper.assetRecovery(no,money(row,"amount_usdt"),money(row,"amount_nex"),1,BigDecimal.ONE,usdt,nex,pendingUsdt,pendingNex,pendingUsdt.signum()>0||pendingNex.signum()>0?"RECOVERY_PENDING":"REVERSED");
        if(row.get("usdt_event_id")!=null)mapper.recoveredEventStatus(number(row,"usdt_event_id"),pendingUsdt.signum()>0?"RECOVERY_PENDING":"REVERSED");
        if(row.get("nex_event_id")!=null)mapper.recoveredEventStatus(number(row,"nex_event_id"),pendingNex.signum()>0?"RECOVERY_PENDING":"REVERSED");
        if (ACCOUNT_PAUSE.equals(text(row,"reason"))) mapper.clearFinishedSponsorPause(no);
        if(capture!=null)supportFund.recorded(capture);
    }


    public record ReversedAsset(Long eventId, String currency, BigDecimal amount) {}
    public record GroupReversal(Map<String,Object> detail, List<ReversedAsset> directAssets) {}

    @Transactional(rollbackFor=Exception.class)
    public Map<String,Object> reverseEvent(Long eventId){
        return reverseEventWithAssets(eventId).detail();
    }

    @Transactional(rollbackFor=Exception.class)
    public GroupReversal reverseEventWithAssets(Long eventId){
        String no=mapper.groupForEvent(eventId);if(no==null)throw new BizException(404,"DIRECT_REFERRAL_GROUP_NOT_FOUND");
        lockPurchaseSource(no);
        var row=lock(no);
        if(!Set.of("COOLING","FROZEN","UNLOCKED").contains(text(row,"status"))||flag(row,"reversal_recorded"))
            throw new BizException(409,"COMMISSION_REVERSE_STATE_CONFLICT");
        if("network".equals(text(row,"source_type"))){
            var event=mapper.lockEvents(number(row,"usdt_event_id"),number(row,"nex_event_id")).stream().filter(item->eventId.equals(number(item,"id"))).findFirst().orElseThrow(DirectReferralService::conflict);
            if(!Set.of("COOLING","PENDING","FROZEN","UNLOCKED","AVAILABLE").contains(text(event,"status")))throw new BizException(409,"COMMISSION_REVERSE_STATE_CONFLICT");
            boolean usdt="USDT".equals(text(event,"currency"));recoverTargets(no,row,usdt?money(row,"amount_usdt"):money(row,"cancelled_usdt"),usdt?money(row,"cancelled_nex"):money(row,"amount_nex"));
        }else reverse(no,BigDecimal.ONE);
        var result=eventSnapshot(eventId);
        Long userId=number(row,"beneficiary_user_id");
        result.put("userId",userId);
        result.put("ledgerBizNos",mapper.recoveryLedgerRefs(no,userId));
        List<ReversedAsset> assets = new ArrayList<>(2);
        if (KINDS.contains(text(row, "source_type"))) {
            // Report newly cancelled entitlement, independent of how much the wallet could repay.
            for (String key : List.of("usdt", "nex")) {
                BigDecimal amount = money(result, "cancelled" + key.toUpperCase(Locale.ROOT))
                        .subtract(money(row, "cancelled_" + key));
                if (amount.signum() > 0) {
                    assets.add(new ReversedAsset(number(row, key + "_event_id"),
                            "usdt".equals(key) ? "USDT" : "UVT", amount));
                }
            }
        }
        return new GroupReversal(result, assets);
    }

    record SuspensionBatch(Long userId, boolean suspended, boolean accountFrozen,
                           Map<String, List<Map<String, Object>>> groups) {}

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    SuspensionBatch lockSuspensionBatch(Long id, List<String> directKinds, boolean suspended) {
        var expected = policies.scope();
        var groups = new HashMap<String, List<Map<String, Object>>>();
        // Match syncSponsor's group-before-user order across the entire approval.
        // openGroups returns settlement id order within each kind.
        for (String kind : directKinds.stream().sorted().toList()) {
            var rows = new ArrayList<Map<String, Object>>();
            for (String no : mapper.openGroups(id, kind, expected.sourceEnvironment(), expected.runId())) {
                var row = lock(no);
                if (!id.equals(number(row, "beneficiary_user_id")) || !kind.equals(text(row, "source_type"))) throw conflict();
                if (!Set.of("COOLING", "FROZEN").contains(text(row, "status"))) continue;
                // Keep account ownership of the pause until the last blocking condition clears.
                if (ACCOUNT_PAUSE.equals(text(row, "reason")) || UNPRICED_PAUSE.equals(text(row, "reason"))) continue;
                rows.add(row);
            }
            if (!rows.isEmpty()) groups.put(kind, rows);
        }
        boolean accountFrozen = !suspended && !groups.isEmpty()
                && "FROZEN".equals(mapper.lockSponsorStatus(id, expected.sandbox()));
        return new SuspensionBatch(id, suspended, accountFrozen, groups);
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    int suspend(SuspensionBatch batch, String kind) {
        boolean suspended = batch.suspended();
        String status = suspended ? "FROZEN" : "COOLING";
        int changed = 0;
        for (var row : batch.groups().getOrDefault(kind, List.of())) {
            String no = text(row, "settlement_no");
            if (!suspended && held(batch.userId(), kind)) continue;
            if (batch.accountFrozen()) {
                if ("COOLING".equals(text(row,"status"))) pauseGroup(row);
                else {
                    mapper.groupStatus(no,"FROZEN",ACCOUNT_PAUSE);
                    mapper.retainSponsorPause(number(row,"usdt_event_id"),number(row,"nex_event_id"));
                }
                continue;
            }
            mapper.groupStatus(no,status,suspended?"F5_GROUP_SUSPENDED":"F5_GROUP_RESUMED");
            changed+=mapper.eventStatus(number(row,"usdt_event_id"),number(row,"nex_event_id"),status);
        }
        return changed;
    }

    public Map<String,Object> eventSnapshot(Long eventId){String no=mapper.groupForEvent(eventId);if(no==null)return Map.of();var value=view(mapper.group(no));value.put("groupStatus",text(value,"status"));if("network".equals(value.get("kind"))){var event=mapper.eventView(eventId);value.put("status",text(event,"status").toLowerCase(Locale.ROOT));value.put("operationScope","single_event");}else value.put("operationScope","dual_asset_group");return value;}
    public List<Map<String,Object>> pendingForOps(String kind,Long user,String cohort){var scope=policies.scope();return mapper.pendingForOps(scope.sourceEnvironment(),scope.runId(),kind,user,cohort).stream().map(this::view).toList();}

    public List<Map<String,Object>> pricePendingPauses(String kind, Long userId, String cohort, Long cursor, int limit) {
        var scope = policies.scope();
        return mapper.pricePendingPauses(scope.sourceEnvironment(), scope.runId(), scope.sandbox(),
                kind, userId, cohort, cursor, limit);
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> insightsV2(Long userId,String period,long page,long pageSize,String rawSnapshot,String filter){
        if(!Set.of("all","purchase","device_earning","direct_device_earning").contains(filter))throw new BizException(422,"DIRECT_REFERRAL_QUERY_INVALID");
        var result=insights(userId,period,page,pageSize,rawSnapshot);var scope=policies.scope();Instant snapshot=Instant.parse((String)result.get("snapshotAt"));
        LocalDate day=VietnamBusinessPeriod.dateAt(snapshot);LocalDate first=switch(period){case "today"->day;case "week"->day.minusDays(day.getDayOfWeek().getValue()-1);case "month"->day.withDayOfMonth(1);default->null;};
        LocalDateTime from=first==null?null:VietnamBusinessPeriod.storageBoundary(first);
        LocalDateTime at=LocalDateTime.ofInstant(snapshot,DateTimeFormatConfig.BUSINESS_ZONE);String kind="all".equals(filter)?null:"purchase".equals(filter)?"direct_purchase":"direct_device_earning";
        var sums=mapper.filteredSums(userId,scope.sourceEnvironment(),scope.runId(),at,from,kind);var summary=new LinkedHashMap<String,Object>();long count=0;
        for(String key:List.of("amountUSDT","amountNEX","creditedUSDT","creditedNEX","pendingUSDT","pendingNEX"))summary.put(key,sums.stream().map(row->money(row,key)).reduce(BigDecimal.ZERO,BigDecimal::add));
        var split=new LinkedHashMap<String,Object>();for(String sourceKind:List.of("direct_purchase","direct_device_earning")){
            var sum=sums.stream().filter(row->sourceKind.equals(text(row,"kind"))).findFirst().orElse(Map.of());long n=sum.get("count") instanceof Number number?number.longValue():0;count+=n;
            split.put("direct_purchase".equals(sourceKind)?"purchase":"deviceEarning",Map.of("amountUSDT",money(sum,"amountUSDT"),"amountNEX",money(sum,"amountNEX"),"count",n));
        }
        summary.put("count",count);result.put("schemaVersion",2);result.put("kind",filter);result.put("summary",summary);result.put("split",split);result.put("totalRows",count);
        result.put("events",mapper.filteredEvents(userId,scope.sourceEnvironment(),scope.runId(),at,from,kind,(page-1)*pageSize,pageSize).stream().map(this::view).toList());return result;
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> insights(Long userId,String period,long page,long pageSize,String rawSnapshot){
        if(!Set.of("today","week","month","all").contains(period)||page<1||pageSize<1||pageSize>100||page>Integer.MAX_VALUE)throw new BizException(422,"DIRECT_REFERRAL_QUERY_INVALID");
        var scope=policies.scope();if(mapper.activeUser(userId,scope.sandbox())==null)throw new BizException(403,"USER_AUTH_REQUIRED");
        Instant snapshot;
        try{snapshot=rawSnapshot==null||rawSnapshot.isBlank()?clock.instant():Instant.parse(rawSnapshot);}catch(RuntimeException e){throw new BizException(422,"TEAM_SNAPSHOT_INVALID");}
        if(snapshot.isAfter(clock.instant().plusSeconds(5)))throw new BizException(422,"TEAM_SNAPSHOT_INVALID");
        LocalDate day=VietnamBusinessPeriod.dateAt(snapshot);
        LocalDate first=switch(period){case "today"->day;case "week"->day.minusDays(day.getDayOfWeek().getValue()-1);case "month"->day.withDayOfMonth(1);default->null;};
        LocalDateTime from=first==null?null:VietnamBusinessPeriod.storageBoundary(first);
        LocalDateTime boundary=LocalDateTime.ofInstant(snapshot,DateTimeFormatConfig.BUSINESS_ZONE);
        var sums=mapper.sums(userId,scope.sourceEnvironment(),scope.runId(),boundary,from);
        Map<String,Object> split=new LinkedHashMap<>();long total=0;
        for(String kind:List.of("direct_purchase","direct_device_earning")){
            var sum=sums.stream().filter(s->kind.equals(text(s,"kind"))).findFirst().orElse(Map.of());
            long count=sum.get("count") instanceof Number n?n.longValue():0;total+=count;
            split.put("direct_purchase".equals(kind)?"purchase":"deviceEarning",Map.of("amountUSDT",money(sum,"amountUSDT"),"amountNEX",money(sum,"amountNEX"),"count",count));
        }
        var result=new LinkedHashMap<String,Object>();result.put("source","server");result.put("serverCanonical",true);result.put("sourceEnvironment",scope.sourceEnvironment());result.put("runId",scope.runId());
        result.put("period",period);result.put("page",page);result.put("pageSize",pageSize);result.put("totalRows",total);result.put("snapshotAt",snapshot.toString());result.put("generatedAt",clock.instant().toString());result.put("split",split);
        result.put("events",mapper.events(userId,scope.sourceEnvironment(),scope.runId(),boundary,from,(page-1)*pageSize,pageSize).stream().map(this::view).toList());return result;
    }

    private Map<String,Object> view(Map<String,Object> row){
        Map<String,Object> value=new LinkedHashMap<>();String no=text(row,"settlement_no");
        value.put("id",no);value.put("settlementNo",no);value.put("kind",text(row,"source_type"));value.put("sourceUserName",text(row,"source_user_name"));
        value.put("sourceRef",text(row,"source_ref"));value.put("sourceDeviceId",row.get("source_device_id")==null?null:String.valueOf(row.get("source_device_id")));
        value.put("policyVersion",number(row,"policy_version"));value.put("basisUsdt",money(row,"basis_usdt"));value.put("nexUsdtPrice",row.get("nex_usdt_price"));
        value.put("layer",row.getOrDefault("layer_no",1));value.put("creditedAt",row.get("credited_at"));value.put("priceLockedAt",row.get("price_locked_at"));value.put("reason",text(row,"reason"));
        value.put("creditedUSDTAt",row.get("credited_usdt_at"));value.put("creditedNEXAt",row.get("credited_nex_at"));value.put("cancelledUSDT",money(row,"cancelled_usdt"));value.put("cancelledNEX",money(row,"cancelled_nex"));
        value.put("amountUSDT",money(row,"amount_usdt"));value.put("amountNEX",money(row,"amount_nex"));value.put("status",text(row,"status").toLowerCase(Locale.ROOT));
        value.put("recoveryPendingUSDT",money(row,"recovery_pending_usdt"));value.put("recoveryPendingNEX",money(row,"recovery_pending_nex"));value.put("reversalRecorded",flag(row,"reversal_recorded"));
        value.put("ts",time(row,"created_at").atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toEpochMilli());
        value.put("unlockAt",time(row,"release_at").atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toEpochMilli());return value;
    }
    @Transactional(rollbackFor=Exception.class)
    public DirectReferralMapper.Source purchaseSource(String ref){
        Long userId=mapper.purchaseOwner(ref);
        if(userId==null||mapper.lockSourceUser(userId)==null)return null;
        // Purchase and activation hold the buyer before reading reserved order slots.
        return mapper.purchase(ref,userId);
    }
    private void lockPurchaseSource(String no){var row=mapper.group(no);if(row!=null&&Set.of("direct_purchase","network").contains(text(row,"source_type")))purchaseSource(text(row,"source_ref"));}
    private Map<String,Object> lock(String no){var row=mapper.lockGroup(no);if(row==null)throw new BizException(404,"DIRECT_REFERRAL_GROUP_NOT_FOUND");scope(row);return row;}
    private int scope(Map<String,Object> row){var expected=policies.scope();if(!expected.sourceEnvironment().equals(text(row,"source_environment"))||!expected.runId().equals(text(row,"run_id")))throw new BizException(409,"DIRECT_REFERRAL_ENVIRONMENT_MISMATCH");return expected.sandbox();}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),DateTimeFormatConfig.BUSINESS_ZONE);}
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private String mask(String name){return name==null||name.isBlank()?"Member***":name.substring(0,Math.min(3,name.length()))+"***";}
    private static BigDecimal zero(BigDecimal n){return n==null?BigDecimal.ZERO:n;}
    private static BigDecimal money(Map<String,Object> row,String key){Object n=row.get(key);return n==null?BigDecimal.ZERO:new BigDecimal(n.toString());}
    private static String text(Map<String,Object> row,String key){return row.get(key)==null?"":row.get(key).toString();}
    private static Long number(Map<String,Object> row,String key){Object n=row.get(key);return n==null?null:((Number)n).longValue();}
    private static boolean flag(Map<String,Object> row,String key){Object n=row.get(key);return Boolean.TRUE.equals(n)||(n instanceof Number v&&v.intValue()!=0);}
    private static LocalDateTime time(Map<String,Object> row,String key){Object t=row.get(key);return t instanceof java.sql.Timestamp ts?ts.toLocalDateTime():(LocalDateTime)t;}
    private static BizException conflict(){return new BizException(409,"DIRECT_REFERRAL_WRITE_CONFLICT");}

    private static BizException groupStateConflict(boolean confirmed) {
        String reason = "DIRECT_REFERRAL_GROUP_STATE_CONFLICT";
        return confirmed ? new LockedStatusConflict(reason) : new BizException(409, reason);
    }

    /** Positive evidence from a locked row before any commission writes. */
    public static final class LockedStatusConflict extends BizException {
        private LockedStatusConflict(String reason) { super(409, reason); }
    }
}
