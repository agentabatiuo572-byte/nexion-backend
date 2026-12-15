package ffdd.opsconsole.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.infrastructure.ImportantNoticeEntity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Committed business facts only. Robot accounts and their transactions live in separate tables. */
@Mapper
public interface ImportantNoticeEventMapper extends BaseMapper<ImportantNoticeEntity> {
    int PAGE_SIZE = 100;

    record Window(String kind, LocalDateTime since) {}
    record Event(long userId, String eventKey, long sourceId, String sourceKey, LocalDateTime occurredAt) {}

    @Select("""
            SELECT IF(event_key LIKE 'VRANK%', 'VRANK', event_key) kind, MIN(enabled_at) since
              FROM nx_important_notice_template
             WHERE enabled=1 AND enabled_at IS NOT NULL
             GROUP BY kind
            """)
    List<Window> enabledWindows();

    // The previous high includes BOTH sides of earlier changes, including downgrades and legacy V9–V12.
    @Select("""
            SELECT l.user_id userId, t.event_key eventKey, l.id sourceId,
                   COALESCE(NULLIF(l.audit_no,''),CAST(l.id AS CHAR)) sourceKey, l.created_at occurredAt
              FROM nx_user_level_log l
              JOIN nx_user u ON u.id=l.user_id AND u.is_deleted=0 AND u.sandbox=0
              JOIN nx_important_notice_template t ON t.event_key=CONCAT('VRANK_',UPPER(TRIM(l.to_code)))
                   AND t.enabled=1 AND l.created_at>=t.enabled_at
             WHERE l.level_type='VRANK' AND l.is_deleted=0 AND l.created_at>=#{since} AND l.id>#{after}
               AND (#{userId} IS NULL OR l.user_id=#{userId})
               AND UPPER(TRIM(l.to_code)) REGEXP '^V[1-8]$'
               AND (l.from_code IS NULL OR TRIM(l.from_code)='' OR
                    (UPPER(TRIM(l.from_code)) REGEXP '^V[0-7]$'
                     AND UPPER(TRIM(l.from_code)) < UPPER(TRIM(l.to_code))))
               AND NOT EXISTS (
                   SELECT 1 FROM nx_user_level_log p
                    WHERE p.user_id=l.user_id AND p.level_type='VRANK' AND p.is_deleted=0
                      AND (p.created_at,p.id)<(l.created_at,l.id)
                      AND ((UPPER(TRIM(p.from_code)) REGEXP '^V([0-9]|1[0-2])$'
                            AND CAST(SUBSTRING(TRIM(p.from_code),2) AS UNSIGNED)>=CAST(SUBSTRING(TRIM(l.to_code),2) AS UNSIGNED))
                        OR (UPPER(TRIM(p.to_code)) REGEXP '^V([0-9]|1[0-2])$'
                            AND CAST(SUBSTRING(TRIM(p.to_code),2) AS UNSIGNED)>=CAST(SUBSTRING(TRIM(l.to_code),2) AS UNSIGNED))))
               AND NOT EXISTS (SELECT 1 FROM nx_important_notice n
                                WHERE n.user_id=l.user_id AND n.event_key=t.event_key AND n.source_id=l.id)
             ORDER BY l.id LIMIT
            """ + PAGE_SIZE)
    List<Event> promotions(@Param("since") LocalDateTime since, @Param("userId") Long userId, @Param("after") long after);

    // Restrict the candidate buyers, never their purchase history. Wallet and external deliveries both write
    // checkout.completed. Order history and delivered devices survive later refunds and outbox retention.
    @Select("""
            WITH buyers AS (
                SELECT o.user_id
                  FROM nx_event_outbox e JOIN nx_order o ON o.order_no=e.aggregate_id
                 WHERE e.aggregate_type='ORDER' AND e.event_type='checkout.completed'
                   AND e.is_server_authoritative=1 AND e.is_deleted=0 AND e.created_at>=DATE(#{since})
                   AND COALESCE(e.event_ts,e.created_at)>=#{since} AND o.user_id>#{after}
                UNION
                SELECT o.user_id
                  FROM nx_order_state_history h JOIN nx_order o ON o.order_no=h.order_no
                 WHERE h.to_state IN ('activated','inventory') AND h.created_at>=#{since} AND o.user_id>#{after}
            ), deliveries AS (
                SELECT o.user_id, o.order_no, COALESCE(e.id,h.id,o.id) source_id,
                       COALESCE(e.event_ts,e.created_at,h.created_at,
                           (SELECT MIN(d.purchased_at) FROM nx_user_device d
                             WHERE d.user_id=o.user_id AND d.source_order_no=o.order_no
                               AND d.source_channel IN ('ORDER','TRADE_IN','TRIAL')
                               AND d.source_environment='PRODUCTION' AND d.run_id='')) delivered_at
                  FROM buyers b JOIN nx_user u ON u.id=b.user_id AND u.is_deleted=0 AND u.sandbox=0
                  JOIN nx_order o ON o.user_id=b.user_id AND o.is_deleted=0 AND o.amount_usdt>0
                       AND o.order_type IN ('SINGLE','BUNDLE','TRIAL_CONVERT','TRADE_IN','CAPACITY_KEEP')
                  LEFT JOIN nx_event_outbox e ON e.aggregate_type='ORDER' AND e.aggregate_id=o.order_no
                       AND e.event_type='checkout.completed' AND e.is_server_authoritative=1 AND e.is_deleted=0
                  LEFT JOIN nx_order_state_history h ON h.order_no=o.order_no AND e.id IS NULL
                       AND h.to_state IN ('activated','inventory')
                 WHERE NOT EXISTS (SELECT 1 FROM nx_important_notice n
                                    WHERE n.user_id=b.user_id AND n.event_key='FIRST_PURCHASE')
            ), ranked AS (
                SELECT d.*, ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY delivered_at,source_id) seq
                  FROM deliveries d WHERE delivered_at IS NOT NULL
            )
            SELECT user_id userId, 'FIRST_PURCHASE' eventKey, source_id sourceId, order_no sourceKey, delivered_at occurredAt
              FROM ranked WHERE seq=1 AND delivered_at>=#{since} ORDER BY user_id LIMIT
            """ + PAGE_SIZE)
    List<Event> purchases(@Param("since") LocalDateTime since, @Param("after") long after);

    @Select("""
            SELECT w.user_id userId, 'FIRST_WITHDRAWAL' eventKey, w.id sourceId,
                   w.withdrawal_no sourceKey, w.completed_at occurredAt
              FROM nx_withdrawal_order w JOIN nx_user u ON u.id=w.user_id AND u.is_deleted=0 AND u.sandbox=0
             WHERE w.status IN ('CONFIRMED','SUCCESS') AND w.is_deleted=0 AND w.completed_at>=#{since} AND w.id>#{after}
               AND NOT EXISTS (SELECT 1 FROM nx_withdrawal_order p
                                WHERE p.user_id=w.user_id AND p.status IN ('CONFIRMED','SUCCESS') AND p.is_deleted=0
                                  AND (p.completed_at IS NULL OR (p.completed_at,p.id)<(w.completed_at,w.id)))
               AND NOT EXISTS (SELECT 1 FROM nx_important_notice n
                                WHERE n.user_id=w.user_id AND n.event_key='FIRST_WITHDRAWAL')
             ORDER BY w.id LIMIT
            """ + PAGE_SIZE)
    List<Event> withdrawals(@Param("since") LocalDateTime since, @Param("after") long after);

    // Only the withdrawal lifecycle produces these transitions. Account freezes change the order
    // in place without such an event. A second freeze may be the first one since the template opened.
    @Select("""
            WITH freezes AS (
                SELECT w.user_id, w.withdrawal_no, e.id, COALESCE(e.event_ts,e.created_at) frozen_at,
                       ROW_NUMBER() OVER (PARTITION BY w.withdrawal_no ORDER BY COALESCE(e.event_ts,e.created_at),e.id) seq
                  FROM nx_event_outbox e
                  JOIN nx_withdrawal_order w ON w.withdrawal_no=e.aggregate_id AND w.is_deleted=0
                  JOIN nx_user u ON u.id=w.user_id AND u.is_deleted=0 AND u.sandbox=0
                 WHERE e.aggregate_type='WITHDRAWAL' AND e.is_server_authoritative=1 AND e.is_deleted=0
                   AND e.created_at>=DATE(#{since}) AND COALESCE(e.event_ts,e.created_at)>=#{since}
                   AND (e.event_type='withdraw.frozen' OR (e.event_type='withdraw.submitted'
                        AND JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.risk_route'))='freeze'))
                   AND NOT EXISTS (SELECT 1 FROM nx_important_notice n
                                    WHERE n.user_id=w.user_id AND n.event_key='WITHDRAWAL_FROZEN'
                                      AND n.source_key=w.withdrawal_no)
            )
            SELECT user_id userId, 'WITHDRAWAL_FROZEN' eventKey, id sourceId,
                   withdrawal_no sourceKey, frozen_at occurredAt
              FROM freezes WHERE seq=1 AND id>#{after} ORDER BY id LIMIT
            """ + PAGE_SIZE)
    List<Event> freezes(@Param("since") LocalDateTime since, @Param("after") long after);

    // The first manual-review transition is written in the intent transaction. Neither this receipt nor
    // the intent has a numeric id. The intent number is stable even if an order has never been created.
    @Select("""
            SELECT p.user_id userId, 'PURCHASE_REVIEW' eventKey, 0 sourceId,
                   p.intent_no sourceKey, r.created_at occurredAt
              FROM nx_purchase_payment_result r
              JOIN nx_purchase_payment_intent p ON p.intent_no=r.intent_no AND p.user_id=r.user_id
              JOIN nx_user u ON u.id=p.user_id AND u.is_deleted=0 AND u.sandbox=0
             WHERE r.outcome='MANUAL_REVIEW' AND r.created_at>=#{since} AND r.intent_no>#{after}
               AND NOT EXISTS (SELECT 1 FROM nx_important_notice n
                                WHERE n.user_id=p.user_id AND n.event_key='PURCHASE_REVIEW' AND n.source_key=p.intent_no)
             ORDER BY r.intent_no LIMIT
            """ + PAGE_SIZE)
    List<Event> reviews(@Param("since") LocalDateTime since, @Param("after") String after);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_withdrawal_order
                           WHERE user_id=#{userId} AND withdrawal_no=#{sourceKey} AND is_deleted=0
                             AND status='FROZEN' AND c2_frozen_by_user_status=0)
            """)
    boolean frozen(@Param("userId") long userId, @Param("sourceKey") String sourceKey);

    // A confirmed payment can still require review, even after the commerce order has timed out.
    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_purchase_payment_intent p
                           WHERE p.user_id=#{userId} AND p.intent_no=#{sourceKey} AND p.status='MANUAL_REVIEW'
                             AND p.receipt_json IS NULL AND p.refund_receipt_json IS NULL
                             AND p.reconciliation_status<>'REFUNDED'
                             AND p.reason NOT IN ('PAYMENT_REFUNDED_REVIEW','PAYMENT_AFTER_REFUND_REVIEW')
                             AND NOT EXISTS (SELECT 1 FROM nx_order o
                                              WHERE o.order_no=JSON_UNQUOTE(JSON_EXTRACT(p.payload_json,'$.orderNo'))
                                                AND o.user_id=p.user_id AND o.is_deleted=0
                                                AND (o.order_status='CANCELLED' OR o.payment_status='CANCELLED')))
            """)
    boolean inReview(@Param("userId") long userId, @Param("sourceKey") String sourceKey);
}
