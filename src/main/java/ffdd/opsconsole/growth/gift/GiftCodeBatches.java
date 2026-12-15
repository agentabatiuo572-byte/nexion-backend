package ffdd.opsconsole.growth.gift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.dto.AuditOperationProposalRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GiftCodeBatches {
    public static final String SUBMIT = "growth_h6_gift_submit";
    public static final String UNAVAILABLE = "GIFT_CODE_COVERAGE_UNAVAILABLE";
    private static final String OP = "h6_gift_code_batch";
    private static final String LOW = "GIFT_CODE_COVERAGE_BELOW_REDLINE";
    private static final String PRODUCT = "GIFT_CODE_PRODUCT_UNAVAILABLE";
    private static final String STOCK = "GIFT_CODE_OUT_OF_STOCK";
    private static final BigDecimal MONTH = BigDecimal.valueOf(30);
    private final GiftTrialProducts products;
    private final SuperAdminAuthorization admins;
    private final TreasuryCoverageFacade treasury;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public static boolean supports(AuditReplayCommand cmd) {
        return cmd != null && "H".equals(cmd.domain()) && OP.equals(cmd.op());
    }

    public static boolean recheck(int status, String message) {
        return status == 503 && UNAVAILABLE.equals(message)
                || status == 409 && message != null && Set.of(LOW,PRODUCT,STOCK).contains(message);
    }

    static long require(String authority) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getDetails() instanceof Map<?,?> details)
                || !"ADMIN".equals(details.get("subjectType"))
                || auth.getAuthorities().stream().noneMatch(a -> authority.equals(a.getAuthority()))
                || !auth.getName().matches("[1-9][0-9]{0,17}"))
            throw new BizException(403,"GIFT_CODE_FORBIDDEN");
        return Long.parseLong(auth.getName());
    }

    long requireSuper(String authority) {
        long actor = require(authority);
        if (!admins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication()))
            throw new BizException(403,"GIFT_CODE_SUPER_ADMIN_REQUIRED");
        return actor;
    }

    record Spec(long total, Long perUser, int validDays, BigDecimal usdt, BigDecimal uvt,
                Integer tickets, String productNo, Integer trialDays) {
        static Spec read(Map<?,?> data) {
            if (data == null || !Set.of("total","perUser","validDays","usdt","uvt","tickets","productNo","trialDays")
                    .containsAll(data.keySet())) throw invalid();
            String product = Objects.toString(data.get("productNo"),null);
            try {
                long total = Long.parseLong(String.valueOf(data.get("total")));
                int days = Integer.parseInt(String.valueOf(data.get("validDays")));
                Long perUser = data.get("perUser") == null ? null : Long.valueOf(data.get("perUser").toString());
                Integer tickets = data.get("tickets") == null ? null : Integer.valueOf(data.get("tickets").toString());
                Integer trial = data.get("trialDays") == null ? null : Integer.valueOf(data.get("trialDays").toString());
                var usdt = amount(data.get("usdt"));
                var uvt = amount(data.get("uvt"));
                if (total < 1 || days < 1 || perUser != null && perUser < 1 || tickets != null && tickets < 1
                        || (product == null) != (trial == null) || trial != null && trial < 1
                        || product != null && (product.isBlank() || product.length() > 64)
                        || usdt == null && uvt == null && tickets == null && trial == null) throw invalid();
                return new Spec(total,perUser,days,usdt,uvt,tickets,product,trial);
            } catch (NumberFormatException invalidNumber) {
                throw invalid();
            }
        }

        private static BigDecimal amount(Object value) {
            if (value == null) return null;
            String text = value.toString();
            if (!text.matches("[0-9]{1,12}(\\.[0-9]{1,6})?")) throw invalid();
            BigDecimal amount = new BigDecimal(text);
            if (amount.signum() <= 0) throw invalid();
            return amount;
        }

        private static BizException invalid() { return new BizException(422,"GIFT_CODE_BATCH_INVALID"); }

        Map<String,Object> fields() {
            var data = new LinkedHashMap<String,Object>();
            data.put("total",total);
            data.put("validDays",validDays);
            if (perUser != null) data.put("perUser",perUser);
            if (usdt != null) data.put("usdt",usdt.toPlainString());
            if (uvt != null) data.put("uvt",uvt.toPlainString());
            if (tickets != null) data.put("tickets",tickets);
            if (productNo != null) {
                data.put("productNo",productNo);
                data.put("trialDays",trialDays);
            }
            return data;
        }
    }

    private static String batchNo(long maker, String key) {
        GiftCodes.request(key);
        return "GC-" + HexFormat.of().formatHex(GiftCodes.digest(maker + ":" + key),0,16);
    }

    static AuditOperationProposalRequest proposal(String key, Map<String,Object> values, String reason) {
        long maker = require(SUBMIT);
        String no = batchNo(maker,key);
        var cmd = new AuditReplayCommand("H",OP,Map.of("batchId",no,"values",Spec.read(values).fields()));
        return new AuditOperationProposalRequest("生成礼品码",no,null,null,null,null,"fund",true,false,
                "超管",reason,"H6",cmd,target(cmd),List.of());
    }

    public static AuditLockTarget target(AuditReplayCommand cmd) {
        String no = cmd.params() == null ? "" : Objects.toString(cmd.params().get("batchId"),"");
        if (!no.matches("GC-[a-f0-9]{32}")) throw Spec.invalid();
        return new AuditLockTarget("H",OP,no);
    }

    private static Spec spec(AuditReplayCommand cmd) {
        if (cmd.params() == null || !(cmd.params().get("values") instanceof Map<?,?> fields)) throw Spec.invalid();
        return Spec.read(fields);
    }

    public AuditReplayCommand bindMaker(AuditReplayCommand cmd) {
        long maker = require(SUBMIT);
        require("platform_a2_proposal_create");
        String no = target(cmd).id();
        Spec spec = spec(cmd);
        var estimate = estimate(spec,false);
        var params = new LinkedHashMap<String,Object>();
        params.put("batchId",no);
        params.put("makerAdminId",maker);
        params.put("values",spec.fields());
        params.put("version",1);
        if (spec.productNo() != null) params.put("productName",estimate.remove("productName"));
        params.put("submittedValue",estimate);
        return new AuditReplayCommand("H",OP,params);
    }

    public String summary(AuditReplayCommand cmd) {
        var values = spec(cmd);
        return values.total() + " 张，有效 " + values.validDays() + " 天，预计新增 "
                + ((Map<?,?>)cmd.params().get("submittedValue")).get("coverageIncrementUsdt") + " USDT";
    }

    Map<String,Object> estimate(Spec spec, boolean checkFunds) {
        BigDecimal quantity = BigDecimal.valueOf(spec.total());
        BigDecimal direct = Objects.requireNonNullElse(spec.usdt(),BigDecimal.ZERO).multiply(quantity);
        BigDecimal deviceTimes30 = BigDecimal.ZERO;
        BigDecimal daily = BigDecimal.ZERO;
        var result = new LinkedHashMap<String,Object>();
        if (spec.productNo() != null) {
            var trial = products.inspect(spec.productNo(),checkFunds);
            if (trial == null) throw new BizException(409,PRODUCT);
            if (trial.stock() <= 0) throw new BizException(409,STOCK);
            if (!checkFunds) result.put("productName", trial.name());
            daily = trial.dailyEstimate();
            deviceTimes30 = trial.monthlyTarget().multiply(BigDecimal.valueOf(spec.trialDays())).multiply(quantity);
        }
        // Compare the full incremental liability without rounding monthly targets to daily amounts.
        if (checkFunds) {
            TreasuryCoverageSnapshot snapshot;
            try {
                // A failed funds read must not roll back a retry refusal kept for this request key.
                snapshot = treasury.snapshotIsolated();
            } catch (org.springframework.dao.DataAccessException unavailable) {
                throw new BizException(503,UNAVAILABLE);
            }
            if (snapshot == null || !snapshot.reliable() || snapshot.ratioReserveUsd() == null
                    || snapshot.coverageRatio() == null || snapshot.ratioReserveUsd().signum() < 0
                    || snapshot.ratioLiabilitiesUsd() == null || snapshot.redlinePct() == null)
                throw new BizException(503,UNAVAILABLE);
            BigDecimal need = snapshot.ratioLiabilitiesUsd().add(direct).multiply(MONTH).add(deviceTimes30);
            if (snapshot.redlineBreached() || snapshot.ratioReserveUsd().multiply(BigDecimal.valueOf(3000))
                    .compareTo(need.multiply(snapshot.redlinePct())) < 0) throw new BizException(409,LOW);
        }
        BigDecimal devices = deviceTimes30.divide(MONTH,12,RoundingMode.HALF_UP);
        result.putAll(Map.of("directUsdt",direct.toPlainString(),"dailyEstimateUsdt",daily.toPlainString(),
                "deviceEstimateUsdt",devices.toPlainString(),"coverageIncrementUsdt",direct.add(devices).toPlainString(),
                "uvt",Objects.requireNonNullElse(spec.uvt(),BigDecimal.ZERO).multiply(quantity).toPlainString(),
                "tickets",BigDecimal.valueOf(Objects.requireNonNullElse(spec.tickets(),0)).multiply(quantity).toPlainString()));
        return result;
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Gift batch snapshot serialization failed",ex);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void submitted(AuditReplayCommand cmd, String key, String proposal) {
        long maker = require(SUBMIT);
        String no = batchNo(maker,key);
        if (!no.equals(target(cmd).id())) throw new BizException(403,"A2_BUSINESS_CONTEXT_MISMATCH");
        Spec s = spec(cmd);
        if (!db.queryForObject("SELECT DATEDIFF('9999-12-31',CURRENT_DATE) >= ?",Boolean.class,
                Math.max(s.validDays(),Objects.requireNonNullElse(s.trialDays(),0)))) throw Spec.invalid();
        db.update("""
                INSERT INTO nx_gift_code_batch(batch_no,maker_id,request_hash,payload_hash,proposal_no,state,
                  total,per_user,valid_days,amount_usdt,amount_uvt,tickets,product_no,trial_days,product_name,submitted_value)
                VALUES(?,?,?,?,?,'PENDING',?,?,?,?,?,?,?,?,?,?)
                """,no,maker,GiftCodes.request(key),GiftCodes.digest(encode(s.fields())),proposal,
                s.total(),s.perUser(),s.validDays(),s.usdt(),s.uvt(),s.tickets(),s.productNo(),s.trialDays(),
                cmd.params().get("productName"),encode(cmd.params().get("submittedValue")));
    }

    public ApiResult<Void> checker(AuditReplayCommand cmd) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!admins.isSuperAdmin(auth) || auth.getAuthorities().stream()
                .noneMatch(a -> "platform_a2_operation_approve".equals(a.getAuthority())))
            return ApiResult.fail(403,"GIFT_CODE_SUPER_ADMIN_REQUIRED");
        long actor = Long.parseLong(auth.getName());
        if (cmd.params() == null || !(cmd.params().get("makerAdminId") instanceof Number maker)
                || maker.longValue() == actor) return ApiResult.fail(403,"A2_MAKER_CHECKER_REQUIRED");
        return ApiResult.ok();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ApiResult<?> approve(AuditReplayCommand cmd) {
        var allowed = checker(cmd);
        if (allowed.getCode() != 0) return allowed;
        long checker = require("platform_a2_operation_approve");
        String op = A2ReplayContext.operationId();
        Spec s = spec(cmd);
        String no = target(cmd).id();
        if (op == null || !"1".equals(String.valueOf(cmd.params().get("version")))
                || db.queryForList("""
                SELECT id FROM nx_gift_code_batch WHERE batch_no=? AND proposal_no=? AND maker_id=?
                  AND state='PENDING' AND version=1 AND payload_hash=? FOR UPDATE
                """,Long.class,no,op,cmd.params().get("makerAdminId"),GiftCodes.digest(encode(s.fields()))).isEmpty())
            throw new BizException(409,"GIFT_CODE_PROPOSAL_STALE");
        var checked = estimate(s,true);
        if (db.update("""
                UPDATE nx_gift_code_batch SET state='APPROVED',version=version+1,checked_value=?,
                  checker_id=?,approved_at=NOW(6),check_result='APPROVED' WHERE batch_no=? AND state='PENDING'
                """,encode(checked),checker,no) != 1) throw new BizException(409,"GIFT_CODE_PROPOSAL_STALE");
        return ApiResult.ok(Map.of("batchId",no,"state","APPROVED","checkedValue",checked));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void decision(AuditReplayCommand cmd, String operation, String state, String reason) {
        if (db.update("""
                UPDATE nx_gift_code_batch SET state=?,check_result=?,version=version+?
                WHERE proposal_no=? AND batch_no=? AND state='PENDING' AND version=1
                """,state,reason,"PENDING".equals(state) ? 0 : 1,operation,target(cmd).id()) != 1)
            throw new BizException(409,"GIFT_CODE_PROPOSAL_STALE");
    }
}
