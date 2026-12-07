package ffdd.opsconsole.promotion.application;

import ffdd.opsconsole.promotion.domain.PromotionRules;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.promotion.mapper.PromotionMapper;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import static ffdd.opsconsole.promotion.domain.PromotionValues.*;

@Service
@RequiredArgsConstructor
public class PromotionPublicService {
    private static final Set<String> FIRST_PURCHASE_MODES=Set.of("FIRST_ELIGIBLE_ORDER","FIRST_ELIGIBLE_UNIT");
    private final PromotionMapper db;
    private final PromotionEvaluationService evaluator;
    private final PromotionRewardService rewards;
    private final PromotionBannerService banners;
    public Map<String,Object> page(Long user,String cursor,int limit,String activity,String placement){
        return page(user,cursor,limit,activity,placement,null);
    }

    @FunctionalInterface
    public interface AccountFacts {
        PromotionRules.Account read(long user, Map<String,Object> audience, Map<String,Object> policies);
    }

    public Map<String,Object> page(Long user,String cursor,int limit,String activity,String placement,AccountFacts accountFacts){
        require(text(placement).isEmpty()||"home.purchase-promotion".equals(placement),"PROMOTION_PLACEMENT_INVALID");
        int size=Math.min(100,Math.max(1,limit));
        boolean home="home.purchase-promotion".equals(placement);
        List<Map<String,Object>> items=new ArrayList<>();
        String after=text(cursor);
        while(items.size()<=size){
            var rows=db.list("""
                SELECT p.*,v.contract_json,v.resolved_policies_json,v.content_hash AS published_content_hash FROM nx_promotion p
                JOIN nx_promotion_version v ON v.activity_id=p.activity_id AND v.version=p.active_version
                WHERE p.deleted_at IS NULL AND p.status IN ('ACTIVE','SCHEDULED') AND v.status='PUBLISHED' AND v.starts_at<=NOW(6) AND v.ends_at>NOW(6)
                  AND p.activity_id>? AND (?='' OR p.activity_id=?)
                  AND (?='' OR JSON_UNQUOTE(JSON_EXTRACT(v.contract_json,'$.placement'))=?)
                ORDER BY p.activity_id LIMIT ?
                """,after,text(activity),text(activity),text(placement),text(placement),size+1);
            for(var row:rows){
                var item=view(row,user,true,home,accountFacts);
                if(item!=null)items.add(item);
                if(items.size()>size)break;
            }
            if(rows.size()<=size)break;
            after=text(rows.get(rows.size()-1).get("activity_id"));
        }
        boolean more=items.size()>size;
        if(more)items.remove(size);
        return values("items",items,"nextCursor",more?items.get(size-1).get("activityId"):null,"hasMore",more);
    }
    public Map<String,Object> get(Long user,String activity){
        return get(user,activity,null);
    }

    public Map<String,Object> get(Long user,String activity,AccountFacts accountFacts){
        Map<String,Object> row=db.requiredRow("""
            SELECT p.*,v.contract_json,v.resolved_policies_json,v.content_hash AS published_content_hash FROM nx_promotion p
            JOIN nx_promotion_version v ON v.activity_id=p.activity_id AND v.version=p.active_version
            WHERE p.deleted_at IS NULL AND p.activity_id=? AND v.status='PUBLISHED' AND p.status<>'ARCHIVED'
            """,activity);
        return view(row,user,false,false,accountFacts);
    }
    private Map<String,Object> view(Map<String,Object> row,Long user,boolean listing,boolean home,AccountFacts accountFacts){
        Map<String,Object> contract=parse(row.get("contract_json"));
        require(hash(contract).equals(row.get("published_content_hash")),"PROMOTION_VERSION_INVALID");
        Instant now=Instant.now();
        String state=effectiveLifecycle(row.get("status"),contract,now);
        var publishedRules=maps(contract.get("rules"));
        String eligibility=user==null?"SIGN_IN_REQUIRED":"UNKNOWN";
        var policies=parse(row.get("resolved_policies_json"));
        var first=PromotionPolicyResolver.content(policies,"firstPurchase");
        PromotionRules.Account capacityBuyer=null;
        boolean repurchase="REPURCHASE".equals(contract.get("template"));
        Map<String,Object> audience=map(contract.get("buyerAudience"));
        Map<String,Object> interval=repurchase?map(audience.get("lastValidPurchaseAge")):null;
        String lastValidPurchaseAt=null;
        if(user!=null){
            var account=accountFacts == null ? evaluator.account(user,audience,policies,null)
                    : accountFacts.read(user,audience,policies);
            boolean restores=first!=null&&Boolean.TRUE.equals(first.get("restoreAfterRefund"));
            boolean matches=PromotionRules.eligible(audience,account,now,restores);
            if(Set.of("FIRST_PURCHASE","DIRECT_REFERRAL").contains(text(contract.get("template"))))
                matches=matches&&first!=null&&(restores?account.firstPurchasePaid():account.everPaid())==0;
            if(repurchase){
                matches=matches&&account.validPaid()>0;
                if(account.lastValidPaid()!=null)lastValidPurchaseAt=account.lastValidPaid().toString();
            }
            if("DIRECT_REFERRAL".equals(contract.get("template")))matches=matches&&account.sponsorId()!=null&&account.sponsorId()!=account.id();
            eligibility="ACTIVE".equals(state)&&matches?"ESTIMATE_ELIGIBLE":"INELIGIBLE";
            if(matches)capacityBuyer=account;
        }
        var availableRules=publishedRules;
        boolean checksCapacity=accountFacts == null && "ACTIVE".equals(state)&&"RULE_STOP".equals(contract.get("shortagePolicy"));
        boolean all="ALL".equals(contract.get("combinationMatch"));
        if(checksCapacity)availableRules=availableRules(row,contract,publishedRules,policies,capacityBuyer,now,all);
        boolean exhausted=checksCapacity&&availableRules.isEmpty();
        // Team uses the general feed to discover the campaigns whose progress it can read.
        if(exhausted&&listing&&(home||!"DIRECT_REFERRAL".equals(contract.get("template"))))return null;
        if(exhausted)eligibility="INELIGIBLE";
        var rules=exhausted?publishedRules:availableRules;
        List<Map<String,Object>> publicRules=new ArrayList<>();
        for(Map<String,Object> rule:rules){
            Map<String,Object> visible=new LinkedHashMap<>();
            for(String key:List.of("ruleId","productNo","minBuyQty","repeatMode","maxGroups","maxGroupsPerPerson"))visible.put(key,rule.get(key));
            for(String role:List.of("buyerReward","inviterReward")){
                if(rule.get(role)==null){visible.put(role,null);continue;}
                Map<String,Object> spec=map(rule.get(role)),reward=ffdd.opsconsole.promotion.domain.PromotionLegacyAssetView.reward(spec);
                reward.put("disclosure",disclosure(db,contract,policies,spec));
                reward.remove("deviceRightsProfile");reward.remove("assetPolicy");visible.put(role,reward);
            }
            publicRules.add(visible);
        }
        // B69: the invitation page needs the published first-purchase mode that qualifies the
        // inviter reward. Only the whitelisted mode/restore pair is public; policy ids, executor
        // codes and the rest of the snapshot stay internal, and a promotion without an inviter
        // reward keeps its original payload (null).
        // text() never returns null, so a published snapshot without $firstPurchase yields an
        // empty mode that fails the whitelist instead of probing an immutable set with null.
        Map<String,Object> firstPurchaseCondition=null;
        String firstMode=text(first==null?null:first.get("mode"));
        if("DIRECT_REFERRAL".equals(contract.get("template"))
                &&publishedRules.stream().anyMatch(rule->rule.get("inviterReward")!=null)
                &&firstMode!=null&&FIRST_PURCHASE_MODES.contains(firstMode))
            firstPurchaseCondition=values("mode",firstMode,"restoreAfterRefund",Boolean.TRUE.equals(first.get("restoreAfterRefund")));
        return values("activityId",row.get("activity_id"),"version",number(row.get("active_version")),"template",contract.get("template"),"state",state,
            "startsAt",contract.get("startsAt"),"endsAt",contract.get("endsAt"),"serverTime",now.toString(),"title",publicText(contract.get("title")),"terms",publicText(contract.get("terms")),
            "placement",contract.get("placement"),"bannerImageUrl","ACTIVE".equals(state)&&!exhausted?banners.issueUrl(text(row.get("activity_id")),number(row.get("active_version")),contract.get("bannerAssetId")):null,"target","STORE","productNos",(all?publishedRules:rules).stream().map(r->r.get("productNo")).distinct().toList(),
            "minimumClientCapabilities",contract.get("minimumClientCapabilities"),"eligibility",eligibility,"eligibilityMessage",exhausted?publicText(values("zh","当前没有可新增领取的活动奖励。","en","This promotion’s rewards are currently unavailable.","vi","Ưu đãi này hiện không có phần thưởng khả dụng.")):null,
            "repurchaseWindow",repurchase?values("minDays",interval.get("minDays"),"maxDays",interval.get("maxDays")):null,
            "lastValidPurchaseAt",lastValidPurchaseAt,"firstPurchaseCondition",firstPurchaseCondition,"rewardRules",publicRules);
    }
    private List<Map<String,Object>> availableRules(Map<String,Object> row,Map<String,Object> contract,
            List<Map<String,Object>> rules,Map<String,Object> policies,PromotionRules.Account buyer,Instant now,boolean all){
        var baskets=(all?List.of(rules):rules.stream().map(List::of).toList()).stream()
            .filter(b->b.size()<=8&&b.stream().mapToLong(r->number(r.get("minBuyQty"))).sum()<=100).toList();
        List<List<Map<String,Object>>> proposals;
        if(buyer==null){
            // Without an account, test the buyer's published reward for one qualifying group.
            proposals=baskets.stream().map(basket->basket.stream()
                .sorted(Comparator.comparingLong((Map<String,Object> r)->number(r.get("priority"))).thenComparing(r->text(r.get("ruleId"))))
                .limit(PromotionRules.limit(contract.get("maxRewardUnitsPerOrder")))
                .map(r->values("ruleId",r.get("ruleId"),"reward",r.get("buyerReward")==null?r.get("inviterReward"):r.get("buyerReward"))).toList()).toList();
        }else{
            var selections=baskets.stream().map(basket->basket.stream().map(r->new PromotionRules.Selection(
                text(r.get("productNo")),Math.toIntExact(number(r.get("minBuyQty"))))).toList()).toList();
            proposals=evaluator.evaluateBaskets(text(row.get("activity_id")),contract,policies,buyer,selections,now).stream()
                .map(awards->awards.stream().map(PromotionEvaluationService::award).toList()).toList();
        }
        Set<String> offerable=new HashSet<>();
        for(var awards:proposals){
            for(var award:PromotionQuoteService.applyShortage(db,row,contract,awards))offerable.add(text(award.get("ruleId")));
        }
        return rules.stream().filter(r->offerable.contains(text(r.get("ruleId")))).toList();
    }
    private static Map<String,Object> publicText(Object source) {
        Map<String,Object> text = new LinkedHashMap<>(map(source));
        if (text.get("en") != null) for (String code : InterfaceLanguages.CODES) {
            if (InterfaceLanguages.isAdditional(code) && (text.get(code) == null || text.get(code).toString().isBlank()))
                text.put(code, text.get("en"));
        }
        return text;
    }

    /** Only public benefits are projected; the supplied policy map is the original approved snapshot. */
    public static Map<String,Object> disclosure(PromotionMapper db,Map<String,Object> contract,Map<String,Object> policies,Map<String,Object> spec){
        if("DISCOUNT_USDT".equals(spec.get("type"))){
            var refund=PromotionPolicyResolver.content(policies,"refund");require(refund!=null,"PROMOTION_POLICY_SNAPSHOT_MISSING");
            return values("title",publicText(contract.get("title")),"terms",publicText(contract.get("terms")),"refundTerms",publicText(refund.get("terms")),
                "benefitDescription",publicText(values("zh","下单立减，不另发钱包奖励；退款按实际支付金额。","en","Deducted at checkout, with no wallet reward. Refunds use the amount paid.","vi","Giảm trực tiếp khi đặt hàng, không thưởng thêm vào ví. Hoàn tiền theo số tiền thực trả.")),"deviceName",null,"deviceRights",null);
        }
        boolean device="DEVICE".equals(spec.get("type"));
        var policy=PromotionPolicyResolver.resolveReference(policies,map(spec.get(device?"deviceRightsProfile":"assetPolicy")));
        var content=map(policy.get("content"));var refund=PromotionPolicyResolver.content(policies,"refund");
        require(refund!=null,"PROMOTION_POLICY_SNAPSHOT_MISSING");
        Map<String,Object> rights=null;String deviceName=null;
        if(device){
            var source=map(policy.get("resolvedDeviceRights"));rights=new LinkedHashMap<>();
            for(String field:List.of("activationMode","effectiveOn","durationDays","taskEnabled","countsAsDeviceHolding","countsForRank","transferable","exchangeable","revocationMode"))rights.put(field,source.get(field));
            var evidence=db.requiredRow("SELECT evidence_json FROM nx_promotion_policy WHERE policy_id=? AND version=? AND content_hash=?",policy.get("policyId"),policy.get("version"),policy.get("contentHash"));
            var reference=map(content.get("productContract"));
            var nativeProduct=maps(parse(evidence.get("evidence_json")).get("nativeContracts")).stream().filter(p->"E1_PRODUCT".equals(p.get("system"))&&spec.get("giftProductNo").equals(p.get("resourceId"))&&number(reference.get("revision"))==number(p.get("revision"))&&reference.get("contentHash").equals(p.get("contentHash"))).findFirst();
            require(nativeProduct.isPresent(),"PROMOTION_POLICY_SNAPSHOT_MISSING");var frozen=map(nativeProduct.orElseThrow().get("content"));
            // This is the approved evidence, not a fresh JDBC projection whose numeric JSON encoding may differ.
            require(spec.get("giftProductNo").equals(map(frozen.get("product")).get("product_no")),"PROMOTION_POLICY_SNAPSHOT_MISSING");
            deviceName=required(map(frozen.get("product")).get("name"),"deviceName");
        }
        return values("title",publicText(contract.get("title")),"terms",publicText(contract.get("terms")),"refundTerms",publicText(refund.get("terms")),
            "benefitDescription",publicText(content.get(device?"rightsDescription":"availabilityDescription")),"deviceName",deviceName,"deviceRights",rights);
    }
    public Map<String,Object> referral(long owner,String activity){
        Map<String,Object> root=db.activity(activity,false);if(root.get("deleted_at")!=null)throw new ffdd.opsconsole.shared.exception.BizException(404,"PROMOTION_RESOURCE_NOT_FOUND");require("DIRECT_REFERRAL".equals(root.get("template")),"PROMOTION_NOT_REFERRAL");
        long orders=db.count("""
            SELECT COUNT(DISTINCT r.order_no) FROM nx_promotion_reward r JOIN nx_order o ON o.order_no=r.order_no
            WHERE r.activity_id=? AND r.beneficiary_id=? AND r.beneficiary_role='DIRECT_INVITER'
              AND o.payment_status='PAID' AND o.order_status<>'REFUNDED' AND o.is_deleted=0
            """,activity,owner);
        return values("activityId",activity,"qualifyingOrders",orders,"ownRewards",rewards.page(owner,false,null,100,activity,null,null).get("items"),"serverTime",Instant.now().toString());
    }
}
