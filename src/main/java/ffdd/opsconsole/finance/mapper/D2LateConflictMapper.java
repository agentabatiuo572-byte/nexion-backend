package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.finance.dto.D2LateConflict;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Both the paged queue and the row projection choose the same current-round evidence. */
public interface D2LateConflictMapper {
    String LATEST_EVIDENCE = """
            LEFT JOIN LATERAL (
                SELECT l.event_no ref,
                       IF(l.source='allpay','BANK','CREGIS') channel,
                       IF(l.source='provider' AND i.provider_status=7,'FAILED','PAID') kind,
                       COALESCE(i.created_at,l.created_at) receivedAt
                  FROM nx_withdrawal_payout_ledger l
                  LEFT JOIN nx_withdrawal_payout_callback_inbox i ON l.source='provider'
                   AND i.event_no=l.event_no AND i.withdrawal_no=l.withdrawal_no AND i.provider_cid=l.provider_cid
                   AND i.payload_hash=l.payload_hash AND i.status='PROCESSED'
                   AND (i.payout_attempt_no=w.d5_payout_attempt_no OR (i.payout_attempt_no IS NULL AND w.d5_payout_attempt_no=1))
                 WHERE w.status='REFUNDED' AND l.withdrawal_no=w.withdrawal_no AND l.provider_cid=w.d5_provider_cid
                   AND l.source=w.d5_payout_source AND l.amount_usdt=w.d2_net_receive AND (
                    (w.chain='BANK-VND' AND l.source='allpay' AND l.event_type='LATE_TERMINAL_CONFLICT' AND l.status='CONFIRMED')
                    OR (w.chain IN ('USDT-BEP20','USDT-ERC20','USDT-TRC20') AND l.source='provider'
                        AND l.event_type='CLOSED_RECEIPT_CONFLICT' AND l.status='REFUNDED'
                        AND (i.provider_status IN (6,7) OR NULLIF(TRIM(l.txid),'') IS NOT NULL AND i.provider_status!=7)))
                 ORDER BY l.id DESC LIMIT 1
            ) late ON TRUE
            """;
    String FILTER_JOIN = "<if test='lateConflictNeedsReview'>" + LATEST_EVIDENCE + "</if>";
    String PAGE_FILTER = """
            <if test='lateConflictNeedsReview'>
               AND late.kind='PAID' AND NOT EXISTS (
                   SELECT 1 FROM nx_d2_late_conflict_review r
                    WHERE r.withdrawal_no=w.withdrawal_no AND r.conflict_ref=late.ref)
            </if>
            <if test='chain != null'>AND w.chain=#{chain}</if>
            """;

    @Select("""
            <script>
            SELECT w.withdrawal_no withdrawalNo,late.ref,late.channel,late.kind,late.receivedAt,
                   GREATEST(COALESCE(a.createdAt,r.rechecked_at),COALESCE(r.rechecked_at,a.createdAt)) recheckedAt,
                   COALESCE(a.auditId,r.recheck_audit_id) recheckAuditId,
                   r.conclusion,r.reason,r.operator,r.reviewed_at reviewedAt
              FROM nx_withdrawal_order w
            """ + LATEST_EVIDENCE + """
              LEFT JOIN nx_d2_late_conflict_review r ON r.withdrawal_no=w.withdrawal_no AND r.conflict_ref=late.ref
              LEFT JOIN LATERAL (
                SELECT a.id auditId,a.created_at createdAt FROM nx_audit_log a
                 WHERE a.resource_type='WITHDRAWAL' AND a.resource_id=w.withdrawal_no AND a.user_id=w.user_id
                   AND a.is_deleted=0 AND a.result='SUCCESS'
                   AND a.action=IF(late.channel='BANK','BANK_PAYOUT_QUERY_RECOVERY','D2_CREGIS_PAYOUT_CLOSED_RECEIPT_RECONCILED')
                   AND a.created_at &gt;= late.receivedAt AND (
                       JSON_UNQUOTE(JSON_EXTRACT(a.detail_json,IF(late.channel='BANK','$.latePayoutEvidenceRef','$.lateReceiptEventNo')))=late.ref
                       OR (late.channel='BANK' AND a.created_at &gt; late.receivedAt
                           AND JSON_EXTRACT(a.detail_json,'$.latePayoutEvidenceRef') IS NULL))
                 ORDER BY a.created_at DESC,a.id DESC LIMIT 1
              ) a ON TRUE
             WHERE w.is_deleted=0 AND late.ref IS NOT NULL AND w.withdrawal_no IN
            """ + WithdrawalPayoutMapper.WITHDRAWAL_NOS + "</script>")
    List<Facts> conflicts(@Param("withdrawalNos") List<String> withdrawalNos);

    @Insert("""
            INSERT INTO nx_d2_late_conflict_review
                (withdrawal_no,conflict_ref,conclusion,reason,operator,rechecked_at,recheck_audit_id,reviewed_at)
            VALUES(#{withdrawalNo},#{ref},#{conclusion},#{reason},#{operator},#{recheckedAt},#{recheckAuditId},#{reviewedAt})
            """)
    int recordReview(@Param("withdrawalNo") String withdrawalNo, @Param("ref") String ref,
                     @Param("conclusion") String conclusion, @Param("reason") String reason,
                     @Param("operator") String operator, @Param("recheckedAt") LocalDateTime recheckedAt,
                     @Param("recheckAuditId") long recheckAuditId, @Param("reviewedAt") LocalDateTime reviewedAt);

    record Facts(String withdrawalNo, String ref, String channel, String kind, LocalDateTime receivedAt,
                 LocalDateTime recheckedAt, Long recheckAuditId, String conclusion, String reason,
                 String operator, LocalDateTime reviewedAt) {
        public D2LateConflict view() {
            var review = conclusion == null ? null : new D2LateConflict.Review(conclusion, reason, operator, reviewedAt);
            return new D2LateConflict(ref, channel, kind, receivedAt, recheckedAt, "PAID".equals(kind) && review == null, review);
        }
    }
}
