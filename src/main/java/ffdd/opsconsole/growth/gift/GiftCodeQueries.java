package ffdd.opsconsole.growth.gift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class GiftCodeQueries {
    static final String READ = "growth_h6_gift_read";
    private static final String STATES = """
            (SELECT b.*,CASE WHEN state='ACTIVE' AND ends_at<=NOW(6) THEN 'EXPIRED' ELSE state END AS current_state
             FROM nx_gift_code_batch b) b
            """;
    private static final Map<String,List<String>> GROUPS = Map.of(
            "PENDING",List.of("PENDING","APPROVED","GENERATING"),"FAILED",List.of("FAILED"),
            "ACTIVE",List.of("ACTIVE"),"ENDED",List.of("REJECTED","WITHDRAWN","EXPIRED","VOIDED"));
    private static final String BATCH = """
            SELECT b.batch_no AS batchId,b.current_state AS state,b.total,b.generated_count AS `generated`,b.per_user AS perUser,
                b.valid_days AS validDays,b.amount_usdt AS usdt,b.amount_uvt AS uvt,b.tickets,
                b.product_no AS productNo,b.product_name AS productName,b.trial_days AS trialDays,b.proposal_no AS proposalId,
                b.maker_id AS makerId,COALESCE(NULLIF(m.nickname,''),m.username) AS maker,
                b.created_at AS submittedAt,b.checker_id AS checkerId,COALESCE(NULLIF(a.nickname,''),a.username) AS checker,
                b.approved_at AS approvedAt,b.starts_at AS startsAt,b.ends_at AS endsAt,b.check_result AS checkResult,
                CAST(b.submitted_value AS CHAR) AS submittedValue,CAST(b.checked_value AS CHAR) AS checkedValue,
                (SELECT COUNT(*) FROM nx_gift_code_claim h WHERE h.batch_id=b.id) AS claimed,
                (SELECT COUNT(*) FROM nx_gift_code c WHERE c.batch_id=b.id AND c.voided_at IS NOT NULL) AS voided
            FROM
            """ + STATES + """
            LEFT JOIN nx_admin m ON m.id=b.maker_id LEFT JOIN nx_admin a ON a.id=b.checker_id
            """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final SuperAdminAuthorization admins;

    private long offset(int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new BizException(422,"GIFT_CODE_PAGE_INVALID");
        return (long)(page-1)*size;
    }

    private Set<String> grants() {
        GiftCodeBatches.require(READ);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return admins.isSuperAdmin(auth) ? auth.getAuthorities().stream().map(a -> a.getAuthority())
                .collect(java.util.stream.Collectors.toSet()) : Set.of();
    }

    private void describe(Map<String,Object> item, Set<String> grants) {
        format(item);
        long generated = ((Number)item.get("generated")).longValue();
        long total = ((Number)item.get("total")).longValue();
        long remaining = generated - ((Number)item.get("claimed")).longValue();
        String state = item.get("state").toString();
        long voided = "VOIDED".equals(state) ? remaining : ((Number)item.get("voided")).longValue();
        long expired = "EXPIRED".equals(state) ? remaining-voided : 0;
        item.put("voided",voided);
        item.put("expired",expired);
        item.put("unclaimed",remaining-voided-expired);
        item.put("stopped","VOIDED".equals(state) ? total-generated : 0);
        var actions = new ArrayList<String>();
        if (Set.of("ACTIVE","GENERATING","FAILED").contains(state) && grants.contains("gift_h6_void"))
            actions.add("VOID");
        if ("FAILED".equals(state) && grants.contains("gift_h6_retry")) actions.add("RETRY");
        if (generated == total && grants.contains("gift_h6_export")) actions.add("EXPORT");
        item.put("actions",actions);
        for (var field : List.of("submittedValue","checkedValue")) {
            if (item.get(field) == null) continue;
            try {
                item.put(field,json.readTree(item.get(field).toString()));
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Gift valuation is invalid",ex);
            }
        }
    }

    private void format(Map<String,Object> item) {
        item.replaceAll((key,value) -> {
            if (value instanceof java.math.BigDecimal amount) return amount.toPlainString();
            if (value instanceof java.sql.Timestamp ts) value = ts.toLocalDateTime();
            if (value instanceof java.time.LocalDateTime date) return date.atZone(StorageTime.ZONE).toOffsetDateTime().toString();
            return value;
        });
    }

    public Map<String,Object> proposal(String id) {
        var rows = db.queryForList(BATCH + " WHERE b.proposal_no=?",id);
        if (rows.isEmpty()) throw new BizException(404,"GIFT_CODE_PROPOSAL_NOT_FOUND");
        var snapshot = rows.get(0);
        describe(snapshot,Set.of());
        snapshot.remove("actions");
        return snapshot;
    }

    public Map<String,Object> batches(String group, String state, String batch, int page, int size) {
        var grants = grants();
        long start = offset(page,size);
        if (group != null && (state != null || !GROUPS.containsKey(group))
                || state != null && GROUPS.values().stream().noneMatch(states -> states.contains(state)))
            throw new BizException(422,"GIFT_CODE_FILTER_INVALID");
        var counts = new LinkedHashMap<String,Long>();
        GROUPS.keySet().forEach(g -> counts.put(g,0L));
        var all = db.queryForList("SELECT current_state,COUNT(*) AS qty FROM " + STATES + " GROUP BY current_state");
        for (var row : all) GROUPS.forEach((name,states) -> {
            if (states.contains(row.get("current_state"))) counts.merge(name,((Number)row.get("qty")).longValue(),Long::sum);
        });
        var args = new ArrayList<Object>();
        String where = " WHERE 1=1";
        if (group != null || state != null) {
            var states = state == null ? GROUPS.get(group) : List.of(state);
            where += " AND b.current_state IN (" + String.join(",",java.util.Collections.nCopies(states.size(),"?")) + ")";
            args.addAll(states);
        }
        if (batch != null) {
            where += " AND b.batch_no=?";
            args.add(batch);
        }
        long total = db.queryForObject("SELECT COUNT(*) FROM " + STATES + where,Long.class,args.toArray());
        args.add(size);
        args.add(start);
        var rows = db.queryForList(BATCH + where + " ORDER BY b.id DESC LIMIT ? OFFSET ?",args.toArray());
        rows.forEach(row -> describe(row,grants));
        return Map.of("items",rows,"groups",counts,"total",total,"pageNum",page,"pageSize",size);
    }

    public Map<String,Object> batch(String batch) {
        var grants = grants();
        var rows = db.queryForList(BATCH + " WHERE b.batch_no=?",batch);
        if (rows.isEmpty()) throw new BizException(404,"GIFT_CODE_BATCH_NOT_FOUND");
        describe(rows.get(0),grants);
        return rows.get(0);
    }

    public List<Map<String,Object>> codes(String batch, long start, int size) {
        var grants = grants();
        if (start < 1 || size < 1 || size > 100) throw new BizException(422,"GIFT_CODE_PAGE_INVALID");
        var rows = db.queryForList("SELECT " + GiftCodeOperations.CODE_STATE + """
                AS state,c.serial_no AS serial,c.masked_code AS maskedCode,h.claimed_at AS claimedAt,
                CONCAT('U',LPAD(h.user_id,GREATEST(8,LENGTH(h.user_id)),'0')) AS userCode,
                b.generated_count=b.total AS complete
                FROM nx_gift_code_batch b JOIN nx_gift_code c ON c.batch_id=b.id
                LEFT JOIN nx_gift_code_claim h ON h.claim_no=c.claim_no
                WHERE b.batch_no=? AND c.serial_no>=? ORDER BY c.serial_no LIMIT ?
                """,batch,start,size);
        for (var row : rows) {
            format(row);
            var actions = new ArrayList<String>();
            if ("1".equals(String.valueOf(row.remove("complete")))) {
                if (grants.contains("gift_h6_view")) actions.add("VIEW");
                if (grants.contains("gift_h6_copy")) actions.add("COPY");
                if (grants.contains("gift_h6_void") && "UNCLAIMED".equals(row.get("state"))) actions.add("VOID");
            }
            row.put("actions",actions);
        }
        return rows;
    }

    public Map<String,Object> claims(String batch, String userKey, int page, int size) {
        GiftCodeBatches.require(READ);
        long start = offset(page,size);
        var args = new ArrayList<Object>();
        String from = """
                FROM nx_gift_code_claim h JOIN nx_gift_code_batch b ON b.id=h.batch_id
                JOIN nx_gift_code c ON c.claim_no=h.claim_no
                LEFT JOIN nx_user_device d ON d.id=h.device_id AND d.user_id=h.user_id WHERE 1=1
                """;
        if (batch != null) {
            from += " AND b.batch_no=?";
            args.add(batch);
        }
        if (userKey != null) {
            if (!userKey.matches("[Uu]?[0-9]{1,19}")) throw new BizException(422,"GIFT_CODE_USER_INVALID");
            from += " AND h.user_id=CAST(? AS UNSIGNED)";
            args.add(userKey.replaceFirst("^[Uu]",""));
        }
        long total = db.queryForObject("SELECT COUNT(*) " + from,Long.class,args.toArray());
        args.add(size);
        args.add(start);
        var items = db.queryForList("""
                SELECT h.claim_no AS claimId,h.claimed_at AS claimedAt,
                  CONCAT('U',LPAD(h.user_id,GREATEST(8,LENGTH(h.user_id)),'0')) AS userCode,
                  b.batch_no AS batchId,c.serial_no AS serial,c.masked_code AS maskedCode,
                  b.amount_usdt AS usdt,h.usdt_status AS usdtStatus,b.amount_uvt AS uvt,b.tickets,
                  b.product_no AS productNo,b.product_name AS productName,b.trial_days AS trialDays,d.instance_no AS instanceNo,
                  CASE WHEN h.device_id IS NULL THEN NULL
                       WHEN h.ended_at IS NULL AND h.trial_ends_at>NOW(6) THEN 'ACTIVE' ELSE 'ENDED' END AS deviceState,
                  COALESCE(h.end_reason,IF(h.trial_ends_at<=NOW(6),'EXPIRED',NULL)) AS endReason,
                  COALESCE(h.ended_at,IF(h.trial_ends_at<=NOW(6),h.trial_ends_at,NULL)) AS endedAt,
                  h.trial_ends_at AS endsAt
                """ + from + " ORDER BY h.claimed_at DESC,h.claim_no DESC LIMIT ? OFFSET ?",args.toArray());
        items.forEach(this::format);
        return Map.of("items",items,"total",total,"pageNum",page,"pageSize",size);
    }
}
