package ffdd.opsconsole.growth.gift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class GiftCodeOperations {
    enum Action {
        VIEW("gift_h6_view"), COPY("gift_h6_copy"), EXPORT("gift_h6_export"),
        VOID("gift_h6_void"), RETRY("gift_h6_retry");
        final String permission;
        Action(String permission) { this.permission = permission; }
    }

    static final String CODE_STATE = """
            CASE WHEN c.claim_no IS NOT NULL THEN 'CLAIMED'
              WHEN c.voided_at IS NOT NULL OR b.state='VOIDED' THEN 'VOIDED'
              WHEN b.ends_at<=NOW(6) THEN 'EXPIRED' ELSE 'UNCLAIMED' END
            """;
    private final JdbcTemplate db;
    private final GiftCodeBatches batches;
    private final GiftCodes codes;
    private final ObjectMapper json;
    private final AuditLogService audit;

    record Result(Map<String,Object> data, byte[] csv, String range) {
        ApiResult<?> outcome() {
            return data.get("rejection") instanceof String reason
                    ? ApiResult.fail(((Number)data.get("status")).intValue(),reason) : ApiResult.ok(data);
        }
    }
    record Request(Action action, String batch, Long serial, Long segment, String mode, String reason) {}
    private record Row(long id, String state, long generated, GiftCodeBatches.Spec spec) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result execute(Request r, String key) {
        var detail = new LinkedHashMap<String,Object>();
        detail.put("mode",r.mode());
        detail.put("serial",r.serial());
        detail.put("segment",r.segment());
        detail.put("rows",0);
        try {
            long actor = batches.requireSuper(r.action().permission);
            if (r.reason() == null || r.reason().isBlank() || r.reason().length() > 512)
                throw new BizException(422,"GIFT_CODE_REASON_REQUIRED");
            detail.put("reason",r.reason());
            detail.put("range",r.serial() != null ? r.serial() : r.segment() != null ? "SEGMENT " + r.segment() : "BATCH");
            var rows = db.query("""
                    SELECT id,state,generated_count,total,per_user,valid_days,amount_usdt,amount_uvt,tickets,product_no,trial_days
                    FROM nx_gift_code_batch WHERE batch_no=? FOR UPDATE
                    """,(rs,n) -> new Row(rs.getLong(1),rs.getString(2),rs.getLong(3),
                    new GiftCodeBatches.Spec(rs.getLong(4),rs.getObject(5,Long.class),rs.getInt(6),
                            rs.getBigDecimal(7),rs.getBigDecimal(8),rs.getObject(9,Integer.class),
                            rs.getString(10),rs.getObject(11,Integer.class))),r.batch());
            if (rows.isEmpty()) throw new BizException(404,"GIFT_CODE_BATCH_NOT_FOUND");
            Row row = rows.get(0);
            // A disclosure always authorizes, reads current states and audits anew.
            if (r.action() != Action.RETRY && r.action() != Action.VOID) {
                var result = deliver(r,row,detail,recordedAt());
                record(r,true,detail);
                return result;
            }
            byte[] hash = GiftCodes.request(key);
            byte[] payload = GiftCodes.digest(batches.encode(r));
            var previous = db.query("""
                    SELECT payload_hash,receipt FROM nx_gift_code_operation WHERE admin_id=? AND request_hash=?
                    """,(rs,n) -> {
                if (!Arrays.equals(rs.getBytes(1),payload)) throw new BizException(409,"GIFT_CODE_REQUEST_CONFLICT");
                try {
                    return json.readValue(rs.getString(2),new TypeReference<Map<String,Object>>(){});
                } catch (JsonProcessingException invalid) {
                    throw new IllegalStateException("Gift operation receipt is invalid",invalid);
                }
            },actor,hash);
            detail.put("replayed",!previous.isEmpty());
            var saved = previous.isEmpty() ? new LinkedHashMap<String,Object>() : previous.get(0);
            if (previous.isEmpty()) {
                saved.put("recordedAt",recordedAt());
                try {
                    saved.putAll(mutate(r,row));
                } catch (BizException refusal) {
                    // These decisions precede any successful write. A lost refusal must not become a later void.
                    if (!"GIFT_CODE_NOT_VOIDABLE".equals(refusal.getMessage())
                            && !"GIFT_CODE_BATCH_NOT_FAILED".equals(refusal.getMessage())
                            && !GiftCodeBatches.recheck(refusal.getCode(),refusal.getMessage())) throw refusal;
                    saved.put("rows",0);
                    saved.put("status",refusal.getCode());
                    saved.put("rejection",refusal.getMessage());
                }
                db.update("""
                        INSERT INTO nx_gift_code_operation(admin_id,request_hash,payload_hash,operation,batch_id,receipt)
                        VALUES(?,?,?,?,?,?)
                        """,actor,hash,payload,r.action().name(),row.id(),batches.encode(saved));
            }
            detail.put("rows",saved.get("rows"));
            if (saved.containsKey("rejection")) detail.put("failure",saved.get("rejection"));
            record(r,!saved.containsKey("rejection"),detail);
            return new Result(saved,null,null);
        } catch (RuntimeException failure) {
            detail.put("failure",failure instanceof BizException ex ? ex.getMessage() : "DELIVERY_FAILED");
            record(r,false,detail);
            throw failure;
        }
    }

    private void record(Request r, boolean success, Map<String,Object> detail) {
        var entry = AuditLogWriteRequest.builder().action("GIFT_CODE_" + r.action()).resourceType("GIFT_CODE_BATCH")
                .resourceId(r.batch()).result(success ? "SUCCESS" : "FAILED").riskLevel("HIGH").detail(detail).build();
        try {
            if (success) audit.recordRequired(entry);
            else audit.recordRequiredInNewTransaction(entry);
        } catch (RuntimeException unavailable) {
            throw new BizException(503,"GIFT_CODE_AUDIT_UNAVAILABLE");
        }
    }

    private Map<String,Object> mutate(Request r, Row row) {
        long total = row.spec().total();
        if (r.action() == Action.RETRY) {
            if (!"FAILED".equals(row.state())) throw new BizException(409,"GIFT_CODE_BATCH_NOT_FAILED");
            batches.estimate(row.spec(),true);
            db.update("UPDATE nx_gift_code_batch SET state='GENERATING',version=version+1 WHERE id=?",row.id());
            return Map.of("state","GENERATING","rows",total-row.generated(),"generated",row.generated());
        }
        if (r.serial() != null) {
            if (!"ACTIVE".equals(row.state()) || db.update("""
                    UPDATE nx_gift_code c JOIN nx_gift_code_batch b ON b.id=c.batch_id
                    SET c.voided_at=NOW(6) WHERE c.batch_id=? AND c.serial_no=? AND c.claim_no IS NULL
                      AND c.voided_at IS NULL AND b.ends_at>NOW(6)
                    """,row.id(),r.serial()) != 1) throw new BizException(409,"GIFT_CODE_NOT_VOIDABLE");
            return Map.of("serial",r.serial(),"state","VOIDED","rows",1);
        }
        // Claims are excluded by the batch lock. Unclaimed rows inherit the batch terminal state.
        if (db.update("""
                UPDATE nx_gift_code_batch SET state='VOIDED',voided_at=NOW(6),version=version+1
                WHERE id=? AND (state IN ('GENERATING','FAILED') OR (state='ACTIVE' AND ends_at>NOW(6)))
                """,row.id()) != 1) throw new BizException(409,"GIFT_CODE_NOT_VOIDABLE");
        long changed = db.queryForObject("""
                SELECT COUNT(*) FROM nx_gift_code WHERE batch_id=? AND claim_no IS NULL AND voided_at IS NULL
                """,Long.class,row.id());
        return Map.of("state","VOIDED","rows",changed,"voided",changed,"stopped",total-row.generated());
    }

    private String recordedAt() {
        var now = db.queryForObject("SELECT NOW(6)",java.time.LocalDateTime.class);
        return now.atZone(StorageTime.ZONE).toOffsetDateTime().toString();
    }

    private Result deliver(Request r, Row row, Map<String,Object> detail, String recordedAt) {
        if (row.generated() != row.spec().total()) throw new BizException(409,"GIFT_CODE_BATCH_INCOMPLETE");
        if (r.action() != Action.EXPORT) {
            if (r.serial() == null || r.serial() < 1 || r.serial() > row.generated())
                throw new BizException(404,"GIFT_CODE_SERIAL_NOT_FOUND");
            String encrypted = db.queryForObject("""
                    SELECT encrypted_code FROM nx_gift_code WHERE batch_id=? AND serial_no=?
                    """,String.class,row.id(),r.serial());
            detail.put("rows",1);
            detail.put("range",r.serial());
            return new Result(Map.of("serial",r.serial(),"code",codes.reveal(row.id(),r.serial(),encrypted),
                    "recordedAt",recordedAt),
                    null,r.serial().toString());
        }
        if (!("MASKED".equals(r.mode()) || "FULL".equals(r.mode())) || r.segment() == null
                || r.segment() < 1 || r.segment() > (row.generated()-1)/100000+1)
            throw new BizException(422,"GIFT_CODE_EXPORT_INVALID");
        long from = (r.segment()-1)*100000 + 1;
        long to = from + Math.min(99999,row.generated()-from);
        String range = from + "-" + to;
        detail.put("range",range);
        boolean full = "FULL".equals(r.mode());
        StringBuilder csv = new StringBuilder("serial,code,state\r\n");
        String column = full ? "c.encrypted_code" : "c.masked_code";
        String query = "SELECT c.serial_no," + column + "," + CODE_STATE + """
                FROM nx_gift_code c JOIN nx_gift_code_batch b ON b.id=c.batch_id
                WHERE c.batch_id=? AND c.serial_no BETWEEN ? AND ? ORDER BY c.serial_no
                """;
        db.query(query,(RowCallbackHandler)rs -> {
            long serial = rs.getLong(1);
            if (serial != from + ((Number)detail.get("rows")).longValue())
                throw new BizException(409,"GIFT_CODE_EXPORT_INCOMPLETE");
            String value = full ? codes.reveal(row.id(),serial,rs.getString(2)) : rs.getString(2);
            // Only generated alphanumerics, mask stars and server-owned statuses are CSV fields.
            if (!value.matches("[A-Z2-9*]{24}")) throw new BizException(503,"GIFT_CODE_CIPHERTEXT_INVALID");
            csv.append(serial).append(',').append(value).append(',').append(rs.getString(3)).append("\r\n");
            detail.put("rows",serial-from+1);
        },row.id(),from,to);
        if (!Objects.equals(detail.get("rows"),to-from+1)) throw new BizException(409,"GIFT_CODE_EXPORT_INCOMPLETE");
        return new Result(Map.of("recordedAt",recordedAt),csv.toString().getBytes(StandardCharsets.UTF_8),range);
    }
}
