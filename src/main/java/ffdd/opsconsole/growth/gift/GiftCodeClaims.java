package ffdd.opsconsole.growth.gift;

import ffdd.opsconsole.device.application.TestCloudActivationAdmission;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.finance.application.EarningsReleaseService;
import ffdd.opsconsole.finance.mapper.EarningsReleaseMapper;
import ffdd.opsconsole.risk.application.RiskReleaseParamsService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GiftCodeClaims {
    private static final String REWARD = "GIFT_CODE_REWARD";
    private final JdbcTemplate db;
    private final EarningsReleaseMapper risk;
    private final RiskReleaseParamsService thresholds;
    private final EarningsReleaseService earnings;
    private final TreasuryLedgerPostingFacade ledger;
    private final GiftTrialProducts trials;
    private final TestCloudActivationAdmission capacity;

    private record Attempt(String claim, String rejection, LocalDateTime lockedUntil) {}
    private record Code(long batch, long serial, boolean trial) {}
    private record Batch(String state, LocalDateTime end, Long limit, BigDecimal usdt, BigDecimal uvt,
                         Integer tickets, String product, Integer days) {}
    private record Ownership(boolean voided, Long owner) {}

    // Business refusals commit their receipt. A failed delivery raises and rolls back the entire transaction.
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public ApiResult<Map<String,Object>> claim(long userId, String requestKey, String raw) {
        byte[] request = GiftCodes.request(requestKey);
        var previous = previousResult(userId,request);
        if (previous != null) return previous;
        byte[] digest = GiftCodes.lookup(raw);
        // The code-to-batch mapping is immutable. Match the other device flows' capacity-before-user lock order.
        var matches = digest == null ? List.<Code>of() : db.query("""
                SELECT c.batch_id,c.serial_no,b.product_no IS NOT NULL
                FROM nx_gift_code c JOIN nx_gift_code_batch b ON b.id=c.batch_id WHERE c.code_hash=?
                """,(rs,n) -> new Code(rs.getLong(1),rs.getLong(2),rs.getBoolean(3)),digest);
        Code code = matches.isEmpty() ? null : matches.get(0);
        if (code != null && code.trial()) capacity.lock();
        List<Boolean> users = db.query("""
                SELECT status='ACTIVE' AND is_deleted=0 AND sandbox=0 FROM nx_user WHERE id=? FOR UPDATE
                """, (rs, n) -> rs.getBoolean(1), userId);
        if (users.isEmpty()) throw new BizException(409, "GIFT_CODE_ACCOUNT_INELIGIBLE");
        previous = previousResult(userId,request);
        if (previous != null) return previous;
        var gate = db.queryForList("""
                SELECT setting_value FROM nx_emergency_control_setting
                WHERE setting_key='killswitch.gift_code' AND is_deleted=0 FOR SHARE
                """,String.class);
        Batch batch = code == null ? null : db.queryForObject("""
                SELECT state,ends_at,per_user,amount_usdt,amount_uvt,tickets,product_no,trial_days
                FROM nx_gift_code_batch WHERE id=? FOR SHARE
                """, (rs,n) -> new Batch(rs.getString(1),rs.getObject(2,LocalDateTime.class),
                rs.getObject(3,Long.class),rs.getBigDecimal(4),rs.getBigDecimal(5),rs.getObject(6,Integer.class),
                rs.getString(7),rs.getObject(8,Integer.class)),code.batch());
        Ownership ownership = code == null ? null : db.queryForObject("""
                SELECT c.voided_at IS NOT NULL,h.user_id FROM nx_gift_code c
                LEFT JOIN nx_gift_code_claim h ON h.claim_no=c.claim_no
                WHERE c.batch_id=? AND c.serial_no=? FOR UPDATE
                """, (rs,n) -> new Ownership(rs.getBoolean(1),rs.getObject(2,Long.class)),code.batch(),code.serial());
        // Decide once with the current risk group after acquiring the gate, batch and code locks.
        var cluster = risk.lockRiskCluster(userId);
        LocalDateTime now = db.queryForObject("SELECT NOW(6)",LocalDateTime.class);
        if (!users.get(0)) return reject(userId,request,now,"GIFT_CODE_ACCOUNT_INELIGIBLE",false,null);
        int accounts = cluster == null || cluster.accountCount() == null ? 1 : cluster.accountCount();
        if ((cluster != null && Set.of("detected","flagged","frozen").contains(
                String.valueOf(cluster.status()).toLowerCase(java.util.Locale.ROOT))) || accounts >= thresholds.freezeFrom())
            return reject(userId,request,now,"GIFT_CODE_RISK_RESTRICTED",false,null);
        boolean pending = accounts >= thresholds.pendingFrom();
        String clusterId = cluster == null || cluster.clusterId() == null || cluster.clusterId().isBlank()
                ? "USER:" + userId : cluster.clusterId();
        LocalDateTime locked = db.queryForObject("""
                SELECT MAX(locked_until) FROM nx_gift_code_attempt WHERE user_id=?
                """,LocalDateTime.class,userId);
        if (locked != null && now.isBefore(locked))
            return reject(userId,request,now,"GIFT_CODE_LOCKED",false,locked);
        if (gate.isEmpty() || !KillSwitchState.parse(gate.get(0)))
            return reject(userId,request,now,"GIFT_CODE_PAUSED",false,null);
        if (digest == null) return reject(userId,request,now,"GIFT_CODE_INVALID_FORMAT",true,null);
        if (code == null) return reject(userId,request,now,"GIFT_CODE_NOT_FOUND",true,null);
        if (ownership.owner() != null) {
            boolean self = ownership.owner() == userId;
            return reject(userId,request,now,self ? "GIFT_CODE_ALREADY_CLAIMED_BY_SELF"
                    : "GIFT_CODE_ALREADY_CLAIMED",!self,null);
        }
        if (ownership.voided() || "VOIDED".equals(batch.state()))
            return reject(userId,request,now,"GIFT_CODE_VOIDED",true,null);
        if (batch.end() != null && !now.isBefore(batch.end()))
            return reject(userId,request,now,"GIFT_CODE_EXPIRED",true,null);
        if (!"ACTIVE".equals(batch.state()) || batch.end() == null)
            return reject(userId,request,now,"GIFT_CODE_NOT_ACTIVE",true,null);
        if (batch.limit() != null && db.queryForObject("""
                SELECT COUNT(*) FROM nx_gift_code_claim WHERE user_id=? AND batch_id=?
                """,Long.class,userId,code.batch()) >= batch.limit())
            return reject(userId,request,now,"GIFT_CODE_LIMIT_REACHED",false,null);
        String id = "GC-" + UUID.randomUUID().toString().replace("-","");
        Long device = null;
        BigDecimal dailyUvt = null;
        LocalDateTime end = null;
        if (batch.product() != null) {
            var allocation = trials.reserve(userId,batch.product(),id,now);
            if (allocation.refusal() != null) return reject(userId,request,now,allocation.refusal(),false,null);
            device = trials.deliver(userId,allocation,now);
            dailyUvt = allocation.product().dailyUvt();
            end = now.plusDays(batch.days());
        }
        if (db.update("""
                UPDATE nx_gift_code SET claim_no=? WHERE batch_id=? AND serial_no=?
                  AND claim_no IS NULL AND voided_at IS NULL
                """,id,code.batch(),code.serial()) != 1)
            throw new BizException(409,"GIFT_CODE_CLAIM_CONFLICT");
        db.update("""
                INSERT INTO nx_gift_code_claim(claim_no,user_id,batch_id,serial_no,claimed_at,usdt_status,
                  device_id,trial_ends_at,daily_uvt) VALUES (?,?,?,?,?,?,?,?,?)
                """,id,userId,code.batch(),code.serial(),now,
                batch.usdt() == null ? null : pending ? "PENDING_REVIEW" : "AVAILABLE",device,end,dailyUvt);
        if (batch.usdt() != null) credit(userId,clusterId,id,"USDT",batch.usdt(),pending);
        if (batch.uvt() != null) credit(userId,clusterId,id,"UVT",batch.uvt(),pending);
        if (batch.tickets() != null) {
            for (long serial = 1; serial <= batch.tickets(); serial++) {
                String ticket = id + ":" + serial;
                db.update("""
                        INSERT INTO nx_growth_spin_ticket(ticket_id,user_id,source_type,source_id)
                        VALUES (?,?,?,?)
                        """,ticket,userId,REWARD,ticket);
            }
        }
        db.update("""
                INSERT INTO nx_gift_code_attempt(user_id,request_hash,attempted_at,claim_no) VALUES(?,?,?,?)
                """,userId,request,now,id);
        return ApiResult.ok(receipt(userId,id,false));
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String,Object>> lookup(long userId, String key) {
        var previous = previousResult(userId,GiftCodes.request(key));
        return previous == null ? ApiResult.fail(404,"GIFT_CODE_ATTEMPT_NOT_FOUND") : previous;
    }

    private ApiResult<Map<String,Object>> previousResult(long userId, byte[] request) {
        var rows = db.query("""
                SELECT claim_no,rejection,locked_until FROM nx_gift_code_attempt
                WHERE user_id=? AND request_hash=?
                """, (rs,n) -> new Attempt(rs.getString(1),rs.getString(2),
                rs.getObject(3,LocalDateTime.class)),userId,request);
        if (rows.isEmpty()) return null;
        Attempt result = rows.get(0);
        return result.claim() == null ? refusal(result.rejection(),result.lockedUntil())
                : ApiResult.ok(receipt(userId,result.claim(),true));
    }

    private void credit(long user, String cluster, String claim, String asset, BigDecimal amount, boolean pending) {
        String ref = claim + ":" + asset;
        earnings.credit(user,cluster,REWARD,ref,asset,amount,pending ? "pending_review" : "withdrawable",ref);
        ledger.postLedgerEntryWithActualBalance(ref,user,REWARD,asset,"IN",amount,"SUCCESS","Gift code reward");
    }

    private ApiResult<Map<String,Object>> reject(long user, byte[] key, LocalDateTime now, String reason,
                                                boolean counted, LocalDateTime until) {
        if (counted && db.queryForObject("""
                SELECT COUNT(*) FROM nx_gift_code_attempt WHERE user_id=? AND counts_as_error=1 AND attempted_at>?
                """,Integer.class,user,now.minusHours(1)) >= 9) until = now.plusHours(1);
        db.update("""
                INSERT INTO nx_gift_code_attempt(user_id,request_hash,attempted_at,rejection,counts_as_error,locked_until)
                VALUES(?,?,?,?,?,?)
                """,user,key,now,reason,counted,until);
        return refusal(reason,until);
    }

    private ApiResult<Map<String,Object>> refusal(String reason, LocalDateTime until) {
        return ApiResult.fail(409,reason,until == null ? Map.of() : Map.of("lockedUntil",iso(until)));
    }

    private static String iso(LocalDateTime value) {
        return value.atZone(StorageTime.ZONE).toOffsetDateTime().toString();
    }

    private static final String CLAIMS = """
            SELECT h.claim_no,h.claimed_at,h.usdt_status,h.device_id,h.trial_ends_at,
              COALESCE(h.ended_at,IF(h.trial_ends_at<=NOW(6),h.trial_ends_at,NULL)) AS ended_at,
              b.amount_usdt,b.amount_uvt,b.tickets,b.product_no,b.trial_days,c.masked_code,
              d.name AS device_name,h.daily_uvt
            FROM nx_gift_code_claim h
            JOIN nx_gift_code_batch b ON b.id=h.batch_id
            JOIN nx_gift_code c ON c.batch_id=h.batch_id AND c.serial_no=h.serial_no
            LEFT JOIN nx_user_device d ON d.id=h.device_id AND d.user_id=h.user_id
            WHERE h.user_id=?
            """;

    private Map<String,Object> receipt(long user, String id, boolean replayed) {
        return db.queryForObject(CLAIMS + " AND h.claim_no=?",row(false,replayed),user,id);
    }

    public record Page(List<Map<String,Object>> items, String nextCursor) {}

    @Transactional(readOnly = true)
    public Page history(long user, String cursor, int limit) {
        if (limit < 1 || limit > 100) throw new BizException(422,"GIFT_CODE_PAGE_INVALID");
        var args = new java.util.ArrayList<Object>();
        args.add(user);
        String query = CLAIMS;
        if (cursor != null && !cursor.isEmpty()) {
            var dates = db.queryForList("SELECT claimed_at FROM nx_gift_code_claim WHERE user_id=? AND claim_no=?",
                    LocalDateTime.class,user,cursor);
            if (dates.isEmpty()) throw new BizException(422,"GIFT_CODE_CURSOR_INVALID");
            query += " AND (h.claimed_at,h.claim_no)<(?,?)";
            args.add(dates.get(0));
            args.add(cursor);
        }
        args.add(limit+1);
        var list = db.query(query + " ORDER BY h.claimed_at DESC,h.claim_no DESC LIMIT ?",row(true,false),args.toArray());
        if (list.size() <= limit) return new Page(list,null);
        return new Page(list.subList(0,limit),list.get(limit-1).get("claimId").toString());
    }

    private org.springframework.jdbc.core.RowMapper<Map<String,Object>> row(boolean history, boolean replayed) {
        boolean open = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_event_quest q
                  WHERE LOWER(q.target_type)='wheel' AND q.status=1 AND q.is_deleted=0
                    AND (q.starts_at IS NULL OR q.starts_at<=UTC_TIMESTAMP())
                    AND (q.ends_at IS NULL OR q.ends_at>UTC_TIMESTAMP())
                    AND NOT EXISTS(SELECT 1 FROM nx_growth_event_rule r WHERE r.event_code=q.quest_code AND r.enabled=0))
                """,Boolean.class);
        return (rs,n) -> {
            var rewards = new LinkedHashMap<String,Object>();
            var usdt = rs.getBigDecimal("amount_usdt");
            var uvt = rs.getBigDecimal("amount_uvt");
            var count = rs.getObject("tickets",Integer.class);
            rewards.put("usdt",usdt == null ? null : history ? Map.of("amount",usdt.toPlainString())
                    : Map.of("amount",usdt.toPlainString(),"status",rs.getString("usdt_status")));
            rewards.put("uvt",uvt == null ? null : Map.of("amount",uvt.toPlainString()));
            rewards.put("spinTickets",count == null ? null : Map.of("count",count,"usableNow",open));
            Map<String,Object> device = null;
            if (rs.getObject("device_id") != null) {
                device = new LinkedHashMap<>();
                device.put("deviceId",rs.getLong("device_id"));
                device.put("productNo",rs.getString("product_no"));
                device.put("productName",rs.getString("device_name"));
                device.put("trialDays",rs.getInt("trial_days"));
                device.put("endsAt",iso(rs.getObject("trial_ends_at",LocalDateTime.class)));
                device.put("dailyUvt",rs.getBigDecimal("daily_uvt").toPlainString());
                if (history) device.put("state",rs.getObject("ended_at") == null ? "ACTIVE" : "ENDED");
            }
            rewards.put("device",device);
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("claimId",rs.getString("claim_no"));
            response.put("claimedAt",iso(rs.getObject("claimed_at",LocalDateTime.class)));
            response.put("maskedCode",rs.getString("masked_code"));
            response.put("rewards",rewards);
            if (!history) response.put("replayed",replayed);
            return response;
        };
    }
}
