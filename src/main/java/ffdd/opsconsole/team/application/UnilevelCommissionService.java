package ffdd.opsconsole.team.application;

import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.mapper.TeamCommissionMapper;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * F2 unilevel 网络佣金结算引擎。
 *
 * <p>订单支付(checkout.completed)→ buyerUserId 的 L1-L7 上级链 × nx_commission_rule:UNILEVEL 费率
 * → commission_event(network, source=buyer, layer_no=L1-L7, order_no) + D4 台账 IN/PENDING(cooling)。
 *
 * <p>PRD(落地规格 line231):UNILEVEL_USDT L1-L7=[10/5/3/2/1/0.5/0.5%](和≤25%)+UNILEVEL_NEX+PartnerStatus
 * (不改费率,直推恒 10%)+InfluenceScore clamp(1.0,5.0)+coolingDays(30)。
 *
 * <p><b>已实现</b>:上级链×usdtPct→commission_event(network/USDT,layer_no+order_no)+D4;幂等(同 orderNo+ancestor+network 防重);
 * PartnerStatus(直推恒10%,unilevelRates L1 配置);paused 层开关(F.unilevel.L{n}.paused);
 * depthGate(L4+ 上级需 ≥ depthGateRank V2,否则跳过);UNILEVEL_NEX 派发(nex_per_usd × USDT 佣金);coolingDays 配置化(commission/cooling-days);
 * InfluenceScore clamp(PRD line1400/1529):L2-L7 扩展层佣金乘 ancestor 的 InfluenceScore,L1 直推不乘(恒10%)。
 *
 * <p><b>InfluenceScore</b>:score = clamp(1 + log10(monthlyNetworkVolume / 100), clampMin, clampMax);
 * monthlyNetworkVolume = ancestor 的 L1-L7 下级子树本月 PAID 订单 subtotal 之和(不含自己);
 * clampMin/Max 读 F.commission.influenceScore.clampMin/clampMax(默认 1.0/5.0),容错回退默认;精度 6 位 HALF_UP。
 *
 * <p><b>命名澄清(P2,非 bug)</b>:commission_event.commission_type='network' 是事件 kind(PRD line233
 * kind enum {network|binary|peer|cultivation|leadership|genesis}),表示"网络佣金事件";
 * nx_commission_rule.commission_type='unilevel' 是费率配置类型,表示"unilevel 费率档"。
 * 两者语义不同、均正确:network 是派发事件的分类,unilevel 是费率档配置的分类,不可混为一谈。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UnilevelCommissionService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(6);
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final int MAX_DEPTH = 7;
    private static final String COMMISSION_NETWORK = "network";
    private static final String CURRENCY_USDT = "USDT";
    private static final String CURRENCY_NEX = "UVT";
    private static final String STATUS_COOLING = "COOLING";

    /**
     * F2 operator config is persisted by OpsTeamService below the team.ui namespace.
     * Keep settlement reads on the same canonical keys so an approved operator
     * change cannot become a display-only value.
     */
    private static final String CONFIG_KEY_DEPTH_GATE_LAYER = "team.ui.F.unilevel.depthGate";
    private static final String CONFIG_KEY_DEPTH_GATE_RANK = "team.ui.F.unilevel.depthGateRank";

    /** F5 coolingDays 配置 key(PRD line231 默认30;读 commission/cooling-days)。 */
    private static final String CONFIG_KEY_COOLING_DAYS = "commission/cooling-days";
    private static final int DEFAULT_COOLING_DAYS = 30;

    /** F2 InfluenceScore clamp 边界配置 key(PRD line1400/1529 默认 1.0/5.0)。 */
    private static final String CONFIG_KEY_INFLUENCE_CLAMP_MIN = "team.ui.F.influence.clampMin";
    private static final String CONFIG_KEY_INFLUENCE_CLAMP_MAX = "team.ui.F.influence.clampMax";
    private static final String CONFIG_KEY_PROMO_WEEK_MULTIPLIER = "team.ui.F.promo.weekMultiplier";
    private static final String CONFIG_KEY_MERGE_EXIT_MAX_PCT = "team.ui.F.unilevel.mergeExitMaxPct";
    private static final double DEFAULT_INFLUENCE_CLAMP_MIN = 1.0;
    private static final double DEFAULT_INFLUENCE_CLAMP_MAX = 5.0;

    private final TeamCommissionMapper teamCommissionMapper;
    private final TeamCommissionRepository commissionRepository;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final PlatformConfigFacade configFacade;
    private final EventOutboxService eventOutboxService;

    /**
     * 结算一笔订单的 unilevel 网络佣金:给 buyer 的 L1-L7 上级按对应层费率派发 USDT 佣金。
     *
     * @param buyerUserId       下单用户(佣金 source)
     * @param orderSubtotalUsdt 订单 USDT 小计(佣金基数,PAID/排除退款口径由调用方保证)
     * @param orderNo           订单号(审计 + 幂等键)
     * @return 实际派发的上级人数
     */
    @Transactional(rollbackFor = Exception.class)
    public int settle(Long buyerUserId, BigDecimal orderSubtotalUsdt, String orderNo) {
        if (buyerUserId == null || orderSubtotalUsdt == null || orderSubtotalUsdt.signum() <= 0
                || orderNo == null || orderNo.isBlank()) {
            return 0;
        }
        // One paid order emits both USDT and UVT rows. Concurrent replay workers
        // can otherwise interleave those unique-key inserts in opposite lock order
        // and deadlock before the idempotency check becomes visible. The canonical
        // buyer row is the stable transaction-scoped serialization fence.
        teamCommissionMapper.lockUnilevelSettlementBuyer(buyerUserId);
        List<Map<String, Object>> upline = teamCommissionMapper.listUplineChain(buyerUserId, MAX_DEPTH);
        if (upline == null || upline.isEmpty()) {
            log.debug("F2 unilevel settle: no upline for buyer {}", buyerUserId);
            return 0;
        }
        Map<String, BigDecimal> usdtPctByLevel = loadUsdtPctByLevel();
        if (usdtPctByLevel.isEmpty()) {
            log.warn("F2 unilevel settle: no UNILEVEL rates configured, skip buyer {}", buyerUserId);
            return 0;
        }
        Map<String, BigDecimal> nexPerUsdByLevel = loadNexPerUsdByLevel();
        int coolingDays = resolveCoolingDays();
        int depthGateLayer = resolveDepthGateLayer();
        int depthGateRankNum = resolveDepthGateRankNum();
        BigDecimal promoMultiplier = resolvePromoMultiplier();
        BigDecimal mergeExitMaxPct = configDecimal(CONFIG_KEY_MERGE_EXIT_MAX_PCT, new BigDecimal("25"));
        BigDecimal mergeExitCap = orderSubtotalUsdt.multiply(mergeExitMaxPct)
                .divide(HUNDRED, 6, RoundingMode.DOWN);
        BigDecimal allocatedUsdt = BigDecimal.ZERO;
        int settled = 0;
        int skippedIdempotent = 0;
        int skippedDepthGate = 0;
        for (Map<String, Object> row : upline) {
            Long ancestor = asLong(row.get("userId"));
            Integer layer = asInt(row.get("layer"));
            String vRank = asString(row.get("vRank"));
            if (ancestor == null || layer == null || layer < 1 || layer > MAX_DEPTH) {
                continue;
            }
            BigDecimal usdtPct = usdtPctByLevel.get("L" + layer);
            if (usdtPct == null || usdtPct.signum() <= 0) {
                continue;
            }
            // F2 paused 层开关(F.unilevel.L{n}.paused):运营暂停的层不派佣金
            if (isLayerPaused(layer)) {
                log.debug("F2 layer {} paused, skip order={}", layer, orderNo);
                continue;
            }
            // F2 depthGate(L4+ 上级需 ≥ depthGateRank V2):layer >= depthGateLayer 时,
            // 上级自循环行 v_rank < depthGateRank 则跳过(vRank null 视为 V0,在 depthGate 层被跳过)。
            if (layer >= depthGateLayer) {
                int ancestorRankNum = parseRankNum(vRank);
                if (ancestorRankNum < depthGateRankNum) {
                    skippedDepthGate++;
                    log.info("F2 depthGate skip: order={} ancestor={} layer={} vRank={} rankNum={} < gateRank={}",
                            orderNo, ancestor, layer, vRank, ancestorRankNum, depthGateRankNum);
                    continue;
                }
            }
            BigDecimal usdtAmount = orderSubtotalUsdt.multiply(usdtPct)
                    .divide(HUNDRED, 6, RoundingMode.HALF_UP);
            if (usdtAmount.signum() <= 0) {
                continue;
            }
            // F2 InfluenceScore(PRD line1400/1529):L2-L7 扩展层乘 ancestor 的 InfluenceScore;L1 直推不乘(恒10%)
            BigDecimal influenceScore = (layer >= 2) ? resolveInfluenceScore(ancestor) : null;
            BigDecimal finalUsdt = (influenceScore == null)
                    ? usdtAmount
                    : usdtAmount.multiply(influenceScore).setScale(6, RoundingMode.HALF_UP);
            finalUsdt = finalUsdt.multiply(promoMultiplier).setScale(6, RoundingMode.HALF_UP);
            // 合并出口保护：Influence/promo 放大后，整条 L1-L7 出口仍不得超过订单小计的运营上限。
            BigDecimal remainingExit = mergeExitCap.subtract(allocatedUsdt).max(BigDecimal.ZERO);
            finalUsdt = finalUsdt.min(remainingExit).setScale(6, RoundingMode.DOWN);
            if (finalUsdt.signum() <= 0) {
                log.info("F2 mergeExitMaxPct exhausted: order={} capPct={} allocated={}",
                        orderNo, mergeExitMaxPct, allocatedUsdt);
                continue;
            }
            allocatedUsdt = allocatedUsdt.add(finalUsdt);
            if (commissionRepository.countNetworkCommissionByOrder(ancestor, orderNo) > 0) {
                skippedIdempotent++;
                continue;
            }
            if (layer >= 2) {
                log.info("F2 InfluenceScore applied: order={} ancestor={} layer={} score={} finalUsdt={}",
                        orderNo, ancestor, layer, influenceScore, finalUsdt);
            }
            String remark = "F2 unilevel L" + layer + " | order=" + orderNo + " buyer=" + buyerUserId;
            // ① USDT commission_event(network, source=buyer, layer_no, order_no, USDT, COOLING) + D4 IN/PENDING
            Long usdtEventId = commissionRepository.insertNetworkCommissionEvent(
                    ancestor, COMMISSION_NETWORK, buyerUserId, layer, orderNo, orderSubtotalUsdt,
                    CURRENCY_USDT, finalUsdt, ZERO, STATUS_COOLING, coolingDays, remark);
            if (usdtEventId == null) {
                log.warn("F2 unilevel USDT commission_event insert failed: ancestor={} layer={} order={}",
                        ancestor, layer, orderNo);
                throw new BizException(409, "UNILEVEL_COMMISSION_WRITE_CONFLICT");
            }
            ledgerPostingFacade.postLedgerEntry(
                    "F2-NETWORK-" + usdtEventId, ancestor, "TEAM_COMMISSION", CURRENCY_USDT,
                    "IN", finalUsdt, "PENDING", "F2 unilevel commission | " + remark);
            eventOutboxService.publish(
                    "NETWORK_COMMISSION",
                    String.valueOf(usdtEventId),
                    "commission.paid",
                    Map.of(
                            "userId", ancestor,
                            "kind", COMMISSION_NETWORK,
                            "currency", CURRENCY_USDT,
                            "amount", finalUsdt,
                            "sourceUserId", buyerUserId,
                            "layer", layer,
                            "orderNo", orderNo,
                            "commissionEventId", usdtEventId));

            // ② UVT commission_event(nex_per_usd × finalUsdt 佣金;nexAmount>0 才派发,L2-L7 经 finalUsdt 隐式乘 InfluenceScore)+ D4 IN/PENDING
            BigDecimal nexPerUsd = nexPerUsdByLevel.get("L" + layer);
            if (nexPerUsd != null && nexPerUsd.signum() > 0) {
                BigDecimal nexAmount = finalUsdt.multiply(nexPerUsd).setScale(6, RoundingMode.HALF_UP);
                if (nexAmount.signum() > 0) {
                    Long nexEventId = commissionRepository.insertNetworkCommissionEvent(
                            ancestor, COMMISSION_NETWORK, buyerUserId, layer, orderNo, orderSubtotalUsdt,
                            CURRENCY_NEX, ZERO, nexAmount, STATUS_COOLING, coolingDays, remark + " UVT");
                    if (nexEventId != null) {
                        ledgerPostingFacade.postLedgerEntry(
                                "F2-NETWORK-NEX-" + nexEventId, ancestor, "TEAM_COMMISSION", CURRENCY_NEX,
                                "IN", nexAmount, "PENDING", "F2 unilevel UVT commission | " + remark);
                    } else {
                        throw new BizException(409, "UNILEVEL_COMMISSION_WRITE_CONFLICT");
                    }
                }
            }
            settled++;
        }
        log.info("F2 unilevel settled: buyer={} order={} subtotal={} settled={}/{} idempotentSkip={} depthGateSkip={}",
                buyerUserId, orderNo, orderSubtotalUsdt, settled, upline.size(), skippedIdempotent, skippedDepthGate);
        return settled;
    }

    /** Freeze every layer decision, including zero/paused/capped layers, before any asset is written. */
    public Map<String, Object> prepareBudget(Long buyer, Long sponsor, BigDecimal paidUsdt) {
        return prepareBudget(buyer, sponsor, paidUsdt, false);
    }

    public Map<String, Object> prepareBudget(Long buyer, Long sponsor, BigDecimal paidUsdt, boolean rankBased) {
        if(paidUsdt==null||paidUsdt.signum()<0||paidUsdt.stripTrailingZeros().scale()>6||paidUsdt.precision()-paidUsdt.scale()>12)throw new BizException(422,"UNILEVEL_ORDER_AMOUNT_INVALID");
        boolean purchaseRankActive = PurchaseRankPolicy.cutover(configFacade, true) != null;
        var layerRates = requireCompleteLayerRates(teamCommissionMapper.unilevelRatesForUpdate(), !purchaseRankActive && !rankBased);
        var rankRates = rankBased ? teamCommissionMapper.purchaseRankRates() : List.<Map<String, Object>>of();
        var rates = layerRates.usdtPct();
        var nexRates = layerRates.nexPerUsd();
        int gate = resolveDepthGateLayer(true), rank = resolveDepthGateRankNum(true), cooling = resolveCoolingDays(true);
        BigDecimal promo = resolvePromoMultiplier(true), capPct = configDecimal(CONFIG_KEY_MERGE_EXIT_MAX_PCT, new BigDecimal("25"),true);
        BigDecimal cap = paidUsdt.multiply(capPct).divide(HUNDRED, 6, RoundingMode.DOWN), allocated = ZERO;
        List<Map<String,Object>> chain = teamCommissionMapper.listUplineChain(buyer, MAX_DEPTH);
        if (chain == null) chain = List.of();
        var members = new java.util.HashSet<Long>();
        var byLayer = new java.util.TreeMap<Integer, Map<String,Object>>();
        for (var row : chain) {
            Long id = asLong(row.get("userId")); Integer layer = asInt(row.get("layer"));
            if (id == null || layer == null || layer < 1 || layer > 7 || id.equals(buyer) || !members.add(id) || byLayer.put(layer,row) != null)
                throw new BizException(409, "UNILEVEL_RELATIONSHIP_INVALID");
        }
        Long actualSponsor = byLayer.containsKey(1) ? asLong(byLayer.get(1).get("userId")) : null;
        if (!java.util.Objects.equals(sponsor, actualSponsor)) throw new BizException(409, "UNILEVEL_DIRECT_SPONSOR_MISMATCH");
        var decisions = new java.util.ArrayList<Map<String,Object>>();
        for (int layer=1; layer<=MAX_DEPTH; layer++) {
            var member=byLayer.get(layer); Long id=member==null?null:asLong(member.get("userId"));
            String memberRank = member == null ? null : "V" + parseRankNum(asString(member.get("vRank")));
            BigDecimal pct = rankBased && layer <= 2
                    ? (memberRank == null ? ZERO : purchaseRankPct(rankRates, memberRank, layer))
                    : (purchaseRankActive && layer == 1 ? BigDecimal.TEN : rates.get("L"+layer));
            BigDecimal coefficient=nexRates.get("L"+layer);
            String reason=id==null?"NO_UPLINE":isLayerPaused(layer,true)?"LAYER_PAUSED":
                    layer>=gate&&parseRankNum(asString(member.get("vRank")))<rank?"DEPTH_GATE_NOT_MET":"";
            BigDecimal influence=id!=null&&layer>=2?resolveInfluenceScore(id,true):BigDecimal.ONE;
            BigDecimal original=paidUsdt.multiply(pct).divide(HUNDRED,6,RoundingMode.HALF_UP)
                    .multiply(influence).setScale(6,RoundingMode.HALF_UP).multiply(promo).setScale(6,RoundingMode.HALF_UP);
            BigDecimal budget=reason.isEmpty()?original.min(cap.subtract(allocated).max(ZERO)).setScale(6,RoundingMode.DOWN):ZERO;
            if (budget.signum()==0&&reason.isEmpty()) reason=original.signum()==0?"ZERO_PAID_SOURCE":"CHAIN_CAP_EXHAUSTED";
            allocated=allocated.add(budget);
            var item=new LinkedHashMap<String,Object>();
            item.put("layer",layer);item.put("beneficiaryUserId",id);item.put("vRank",rankBased ? memberRank : member==null?null:member.get("vRank"));
            item.put("usdtPct",pct);item.put("nexPerUsd",coefficient);item.put("influence",influence);
            item.put("originalBudgetUsdt",original);item.put("budgetUsdt",budget);
            item.put("legacyNex",budget.multiply(coefficient).setScale(6,RoundingMode.HALF_UP));item.put("reason",reason);
            decisions.add(item);
        }
        var result=new LinkedHashMap<String,Object>();result.put("formulaVersion",rankBased ? "UNILEVEL_PURCHASE_RANK_2" : "UNILEVEL_ORIGINAL_1");
        result.put("layers",decisions);result.put("orderBasisUsdt",paidUsdt);result.put("allocatedBudgetUsdt",allocated);result.put("mergeExitCap",cap);
        result.put("promoMultiplier",promo);result.put("depthGate",gate);result.put("depthGateRank",rank);result.put("coolingDays",cooling);
        return result;
    }

    private java.util.Optional<String> configValue(String key,boolean currentRead){return currentRead?configFacade.activeValueForUpdate(key):configFacade.activeValue(key);}
    private BigDecimal configDecimal(String key,BigDecimal fallback){return configDecimal(key,fallback,false);}
    private BigDecimal configDecimal(String key, BigDecimal fallback,boolean currentRead) {
        return configValue(key,currentRead)
                .map(value -> {
                    try { return new BigDecimal(value.trim().replace("%", "")); }
                    catch (NumberFormatException ignored) { return null; }
                })
                .filter(value -> value.signum() >= 0 && value.compareTo(HUNDRED) <= 0)
                .orElse(fallback);
    }

    /** 加载 nx_commission_rule:UNILEVEL 的 level("L1"-"L7") → usdtPct 映射。 */
    private Map<String, BigDecimal> loadUsdtPctByLevel() {
        return ratesByLevel(teamCommissionMapper.unilevelRates(), "usdtPct");
    }

    /** 加载 nx_commission_rule:UNILEVEL 的 level("L1"-"L7") → nexPerUsd 映射(nexReward 字段)。 */
    private Map<String, BigDecimal> loadNexPerUsdByLevel() {
        return ratesByLevel(teamCommissionMapper.unilevelRates(), "nexReward");
    }

    private static Map<String, BigDecimal> ratesByLevel(List<Map<String, Object>> rows, String column) {
        Map<String, BigDecimal> map = new LinkedHashMap<>();
        for (var row : rows) {
            Object level = row.get("level");
            BigDecimal rate = asBigDecimal(row.get(column));
            if (level != null && rate != null) {
                map.put(level.toString(), rate);
            }
        }
        return map;
    }

    private static BigDecimal purchaseRankPct(List<Map<String, Object>> rates, String rank, int layer) {
        return rates.stream().filter(row -> rank.equals(row.get("rankCode")))
                .map(row -> asBigDecimal(row.get("purchaseL" + layer + "Rate")).movePointRight(2))
                .findFirst().orElseThrow(() -> new BizException(503, "VRANK_PURCHASE_RATE_NOT_CONFIGURED"));
    }

    static LayerRates requireCompleteLayerRates(List<Map<String, Object>> rows) {
        return requireCompleteLayerRates(rows, true);
    }

    static LayerRates requireCompleteLayerRates(List<Map<String, Object>> rows, boolean fixedL1) {
        var usdtRates = ratesByLevel(rows, "usdtPct");
        var nexRates = ratesByLevel(rows, "nexReward");
        for (int layer = 1; layer <= MAX_DEPTH; layer++) {
            BigDecimal rate = usdtRates.get("L" + layer), nex = nexRates.get("L" + layer);
            if (rate == null || rate.signum() < 0 || rate.compareTo(HUNDRED) > 0 || nex == null || nex.signum() < 0) {
                throw new BizException(503, "UNILEVEL_RULES_NOT_CONFIGURED");
            }
        }
        if (fixedL1 && usdtRates.get("L1").compareTo(BigDecimal.TEN) != 0) {
            throw new BizException(503, "F2_L1_DIRECT_RATE_FIXED_AT_10_PERCENT");
        }
        return new LayerRates(usdtRates, nexRates);
    }

    record LayerRates(Map<String, BigDecimal> usdtPct, Map<String, BigDecimal> nexPerUsd) {}

    /** Read-only sandbox preview result; never writes a settlement or wallet. */
    public record PreviewLayer(int layer, BigDecimal budgetUsdt, BigDecimal legacyNex, String reason) { }
    public record PreviewBudget(boolean available, String reason, List<PreviewLayer> layers) { }

    /**
     * Reuses the settlement's complete-rate, pause, depth-gate, promo and merge-exit rules
     * without a real upline chain or any write. Sandbox beneficiaries have no real rank;
     * callers pass a synthetic rank per layer and a neutral influence score.
     */
    public PreviewBudget previewBudget(BigDecimal subtotal, List<Integer> memberRanks, boolean splitFirstLayer) {
        return previewBudget(subtotal, memberRanks, splitFirstLayer, null);
    }

    public PreviewBudget previewRobotBudget(BigDecimal subtotal, List<Integer> ranks, List<BigDecimal> robotVolume) {
        return previewBudget(subtotal, ranks, false, robotVolume);
    }

    public int robotCoolingDays() {
        return resolveCoolingDays(false);
    }

    private PreviewBudget previewBudget(BigDecimal subtotal, List<Integer> memberRanks, boolean splitFirstLayer,
                                        List<BigDecimal> volumeByLayer) {
        if (subtotal == null || subtotal.signum() < 0 || subtotal.stripTrailingZeros().scale() > 6
                || subtotal.precision() - subtotal.scale() > 12) {
            return new PreviewBudget(false, "UNILEVEL_ORDER_AMOUNT_INVALID", List.of());
        }
        try {
            String paused = configValue(DirectReferralPolicyService.PAUSED_KEY, false).orElse("false");
            if (!Set.of("true", "false").contains(paused)) {
                return new PreviewBudget(false, "SEVEN_LAYER_PAUSE_CONFIG_INVALID", List.of());
            }
            if (Boolean.parseBoolean(paused)) {
                return new PreviewBudget(false, DirectReferralPolicyService.PAUSED_ERROR, List.of());
            }
            boolean rankBased = PurchaseRankPolicy.active(configFacade);
            var rankRates = rankBased ? teamCommissionMapper.purchaseRankRates() : List.<Map<String, Object>>of();
            var layerRates = requireCompleteLayerRates(teamCommissionMapper.unilevelRates(), !rankBased);
            var rates = layerRates.usdtPct();
            var nexRates = layerRates.nexPerUsd();
            int gate = resolveDepthGateLayer(false);
            int rank = resolveDepthGateRankNum(false);
            BigDecimal promo = resolvePromoMultiplier(false);
            BigDecimal capPct = configDecimal(CONFIG_KEY_MERGE_EXIT_MAX_PCT, new BigDecimal("25"), false);
            BigDecimal cap = subtotal.multiply(capPct).divide(HUNDRED, 6, RoundingMode.DOWN);
            BigDecimal allocated = ZERO;
            var layers = new java.util.ArrayList<PreviewLayer>();
            for (int layer = 1; layer <= MAX_DEPTH; layer++) {
                Integer memberRank = memberRanks != null && memberRanks.size() >= layer
                        ? memberRanks.get(layer - 1) : null;
                String reason = memberRank == null ? "NO_UPLINE"
                        : isLayerPaused(layer, false) ? "LAYER_PAUSED"
                        : layer >= gate && memberRank < rank ? "DEPTH_GATE_NOT_MET" : "";
                BigDecimal pct = rankBased && layer <= 2
                        ? (memberRank == null ? ZERO : purchaseRankPct(rankRates, "V" + memberRank, layer))
                        : rates.get("L" + layer);
                BigDecimal coefficient = nexRates.get("L" + layer);
                BigDecimal original = subtotal.multiply(pct).divide(HUNDRED, 6, RoundingMode.HALF_UP);
                if (volumeByLayer != null && layer > 1 && layer <= volumeByLayer.size() && memberRank != null) {
                    original = original.multiply(influenceScore(volumeByLayer.get(layer - 1), false))
                            .setScale(6, RoundingMode.HALF_UP);
                }
                original = original
                        .multiply(promo).setScale(6, RoundingMode.HALF_UP);
                BigDecimal budget = reason.isEmpty()
                        ? original.min(cap.subtract(allocated).max(ZERO)).setScale(6, RoundingMode.DOWN)
                        : ZERO;
                if (budget.signum() == 0 && reason.isEmpty()) {
                    reason = original.signum() == 0 ? "ZERO_PAID_SOURCE" : "CHAIN_CAP_EXHAUSTED";
                }
                allocated = allocated.add(budget);
                BigDecimal legacyNex = budget.multiply(coefficient).setScale(6, RoundingMode.HALF_UP);
                if (layer == 1 && splitFirstLayer) legacyNex = ZERO;
                layers.add(new PreviewLayer(layer, budget, legacyNex, reason));
            }
            return new PreviewBudget(true, "", List.copyOf(layers));
        } catch (BizException ex) {
            return new PreviewBudget(false, ex.getMessage(), List.of());
        }
    }

    /** F2 层暂停开关:读 operator canonical team.ui.F.unilevel.L{n}.paused。 */
    private boolean isLayerPaused(int layer) {
        return isLayerPaused(layer,false);
    }
    private boolean isLayerPaused(int layer,boolean currentRead) {
        String value = configValue("team.ui.F.unilevel.L" + layer + ".paused",currentRead).orElse("off");
        return "true".equalsIgnoreCase(value)
                || "on".equalsIgnoreCase(value)
                || "1".equals(value.trim());
    }

    /** F2 depthGate 层必须来自有效配置，缺失和非法值都阻断结算。 */
    private int resolveDepthGateLayer() {
        return resolveDepthGateLayer(false);
    }
    private int resolveDepthGateLayer(boolean currentRead) {
        String raw = configValue(CONFIG_KEY_DEPTH_GATE_LAYER,currentRead).orElse("");
        String normalized = raw == null ? "" : raw.trim().toUpperCase();
        if (!normalized.matches("L?[1-7]")) {
            throw new BizException(503, "F_TEAM_DEPTH_GATE_CONFIG_INVALID");
        }
        String digits = normalized.replaceAll("[^0-9]", "");
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            throw new BizException(503, "F_TEAM_DEPTH_GATE_CONFIG_INVALID");
        }
    }

    /** F2 depthGate 阶位必须来自有效配置，缺失和非法值都阻断结算。 */
    private int resolveDepthGateRankNum() {
        return resolveDepthGateRankNum(false);
    }
    private int resolveDepthGateRankNum(boolean currentRead) {
        String raw = configValue(CONFIG_KEY_DEPTH_GATE_RANK,currentRead).orElse("");
        String normalized = raw == null ? "" : raw.trim().toUpperCase();
        if (!normalized.matches("V[0-8]")) {
            throw new BizException(503, "F_TEAM_DEPTH_GATE_CONFIG_INVALID");
        }
        return Integer.parseInt(normalized.substring(1));
    }

    /** F5 coolingDays(读 commission/cooling-days,默认30;PRD line231)。 */
    private int resolveCoolingDays() {
        return resolveCoolingDays(false);
    }
    private int resolveCoolingDays(boolean currentRead) {
        return configValue(CONFIG_KEY_COOLING_DAYS,currentRead)
                .map(v -> {
                    try { return Integer.parseInt(v.trim()); }
                    catch (NumberFormatException e) { return null; }
                })
                .filter(d -> d >= 0)
                .orElse(DEFAULT_COOLING_DAYS);
    }

    /**
     * Approved promo multiplier. Missing/invalid/out-of-range values fail closed
     * to 1.0; the admin write side constrains the normal range to 1.0-3.0.
     */
    private BigDecimal resolvePromoMultiplier() {
        return resolvePromoMultiplier(false);
    }
    private BigDecimal resolvePromoMultiplier(boolean currentRead) {
        return configValue(CONFIG_KEY_PROMO_WEEK_MULTIPLIER,currentRead)
                .map(value -> {
                    try {
                        return new BigDecimal(value.trim().replace("×", ""));
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                })
                .filter(value -> value.compareTo(BigDecimal.ONE) >= 0
                        && value.compareTo(BigDecimal.valueOf(3)) <= 0)
                .orElse(BigDecimal.ONE);
    }

    /**
     * F2 InfluenceScore(PRD line1400/1529):score = clamp(1 + log10(monthlyNetworkVolume / 100), clampMin, clampMax)。
     * <p>monthlyNetworkVolume = userId 的 L1-L7 下级子树本月 PAID 订单 subtotal 之和(不含自己);
     * volume<=0 直接返回 clampMin;clampMin/Max 读配置(默认 1.0/5.0),非法值容错回退默认;精度 6 位 HALF_UP。
     */
    private BigDecimal resolveInfluenceScore(Long userId) {
        return resolveInfluenceScore(userId,false);
    }
    private BigDecimal resolveInfluenceScore(Long userId,boolean currentRead) {
        return influenceScore(teamCommissionMapper.monthlyNetworkVolume(userId), currentRead);
    }

    private BigDecimal influenceScore(BigDecimal volume, boolean currentRead) {
        double clampMin = parseInfluenceClamp(CONFIG_KEY_INFLUENCE_CLAMP_MIN, DEFAULT_INFLUENCE_CLAMP_MIN,currentRead);
        double clampMax = parseInfluenceClamp(CONFIG_KEY_INFLUENCE_CLAMP_MAX, DEFAULT_INFLUENCE_CLAMP_MAX,currentRead);
        if (volume == null || volume.signum() <= 0) {
            return BigDecimal.valueOf(clampMin).setScale(6, RoundingMode.HALF_UP);
        }
        double raw = 1.0 + Math.log10(Math.max(volume.doubleValue(), 1.0) / 100.0);
        double score = Math.max(clampMin, Math.min(clampMax, raw));
        return BigDecimal.valueOf(score).setScale(6, RoundingMode.HALF_UP);
    }

    /** 解析 InfluenceScore clamp 边界配置(容错:空/非法值回退 defaultValue)。 */
    private double parseInfluenceClamp(String key, double defaultValue,boolean currentRead) {
        String raw = configValue(key,currentRead).orElse(null);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 解析阶位代码为数字用于比较:"V2"→2, null/""→0(V0), "V8"→8, 非法→0。 */
    private static int parseRankNum(String rank) {
        if (rank == null || rank.isBlank()) {
            return 0;
        }
        String digits = rank.trim().replaceAll("[^0-9]", "");
        try {
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String asString(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Long asLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.valueOf(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    private static Integer asInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.valueOf(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    private static BigDecimal asBigDecimal(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal b) return b;
        if (v instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try { return new BigDecimal(v.toString()); } catch (NumberFormatException e) { return null; }
    }
}
