package ffdd.opsconsole.commerce.mapper;

import ffdd.opsconsole.commerce.facade.SupportPayableOrderReadFacade;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Read-only order projection. Keep blockers aligned with AppOrderCommandMapper's direct and HDPay checks. */
@SuppressWarnings("MybatisPlusBaseMapper")
public interface PayableOrderReadMapper {
    record TrialCandidate(long customerId, String orderNo) {}

    // Only send pending single-device orders with a live trial to the App's conversion rule.
    @Select("""
        SELECT o.user_id customerId, o.order_no orderNo
          FROM JSON_TABLE(#{customerIds}, '$[*]' COLUMNS(user_id BIGINT PATH '$')) authorized
          JOIN nx_order o ON o.user_id=authorized.user_id
          LEFT JOIN nx_promotion_order_receipt pr ON pr.order_no=o.order_no
         WHERE
        """ + SupportPayableOrderReadFacade.PENDING + """
           AND o.quantity=1 AND EXISTS (
             SELECT 1 FROM nx_trial_claim t WHERE t.user_id=o.user_id AND t.is_deleted=0
               AND UPPER(TRIM(t.status)) IN ('CLAIMED','ACTIVE','GRACE','EXTENDED'))
           AND
        """ + AppOrderCommandMapper.WALLET_PAYMENT_DEADLINE + " > #{evaluatedAt}")
    List<TrialCandidate> trialCandidates(@Param("customerIds") String customerIds,
            @Param("evaluatedAt") LocalDateTime evaluatedAt, @Param("ttlMinutes") int ttlMinutes);

    @Select("""
        <script>
        WITH payable AS (
          SELECT o.user_id, o.order_no, o.product_id, o.amount_usdt, o.created_at,
        """ + AppOrderCommandMapper.WALLET_PAYMENT_DEADLINE + """
                 AS deadline_at,
                 ROW_NUMBER() OVER (PARTITION BY o.user_id ORDER BY o.created_at DESC, o.order_no DESC) AS position_no,
                 COUNT(*) OVER (PARTITION BY o.user_id) - 1 AS other_count
            FROM JSON_TABLE(#{customerIds}, '$[*]' COLUMNS(user_id BIGINT PATH '$')) authorized
            JOIN nx_order o ON o.user_id=authorized.user_id
            JOIN nx_user u ON u.id=o.user_id AND u.sandbox=0 AND u.status='ACTIVE' AND u.is_deleted=0
            JOIN nx_user_wallet w ON w.user_id=u.id AND w.is_deleted=0 AND w.usdt_available IS NOT NULL
            LEFT JOIN nx_promotion_order_receipt pr ON pr.order_no=o.order_no
           WHERE
        """ + SupportPayableOrderReadFacade.PENDING + """
             AND o.amount_usdt >= 0 AND o.quantity BETWEEN 1 AND 100
             <if test="!conversionRequired.isEmpty()">
               AND o.order_no NOT IN
               <foreach collection="conversionRequired" item="orderNo" open="(" separator="," close=")">#{orderNo}</foreach>
             </if>
             AND
        """ + AppOrderCommandMapper.WALLET_PAYMENT_DEADLINE + """
                 > #{evaluatedAt}
             AND NOT EXISTS (
               SELECT 1 FROM nx_purchase_payment_intent p
                WHERE p.kind='ORDER_PAY' AND p.status NOT IN ('DELIVERED','EXPIRED')
                  AND p.refund_receipt_json IS NULL
                  AND o.order_no=JSON_UNQUOTE(JSON_EXTRACT(p.payload_json,'$.orderNo')))
             AND NOT EXISTS (
               SELECT 1 FROM nx_vietqr_intent i
               LEFT JOIN nx_hdpay_payin_order h ON h.merchant_order_id=i.intent_no
                WHERE i.target_order_no=o.order_no AND i.settlement_target_type='COMMERCE_ORDER' AND i.is_deleted=0
                  AND ((i.status='AWAITING_PAYMENT' AND i.expires_at > DATE_FORMAT(#{evaluatedAt},'%Y-%m-%d %H:%i:%s'))
                    OR (h.submission_status IN ('PENDING','CREATED','SUBMIT_UNKNOWN')
                       AND h.settlement_status IN ('UNSETTLED','MANUAL_REVIEW'))))
        )
        SELECT b.user_id customerId, b.order_no orderNo,
               COALESCE((SELECT GROUP_CONCAT(oi.product_name ORDER BY oi.sort_order,oi.id SEPARATOR ' + ')
                           FROM nx_order_item oi WHERE oi.order_no=b.order_no AND oi.is_deleted=0
                             AND NULLIF(TRIM(oi.product_name),'') IS NOT NULL),
                        NULLIF(TRIM(p.name),'')) productName,
               b.amount_usdt amountUsdt, b.created_at createdAt, b.deadline_at deadlineAt, b.other_count otherCount
          FROM payable b LEFT JOIN nx_product p ON p.id=b.product_id
         WHERE b.position_no=1 ORDER BY b.created_at DESC, b.order_no DESC
        </script>
        """)
    List<SupportPayableOrderReadFacade.Order> latest(@Param("customerIds") String customerIds,
            @Param("evaluatedAt") LocalDateTime evaluatedAt, @Param("ttlMinutes") int ttlMinutes,
            @Param("conversionRequired") List<String> conversionRequired);
}
