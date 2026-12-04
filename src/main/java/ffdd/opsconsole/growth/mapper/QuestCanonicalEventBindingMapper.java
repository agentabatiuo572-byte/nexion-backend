package ffdd.opsconsole.growth.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Data-owned routing from canonical cross-domain facts to H3 mission codes. */
@Mapper
// Statement-only canonical-event routing projection with no mutable CRUD entity.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface QuestCanonicalEventBindingMapper {

    @Select("""
            SELECT CASE WHEN EXISTS (
                SELECT 1 FROM nx_audit_log
                 WHERE biz_no=#{eventId} AND BINARY biz_no=BINARY #{eventId}
                   AND resource_id=#{eventId} AND resource_type='EVENT_OUTBOX'
                   AND action='A4_H3_OUTBOX_REDRIVEN' AND result='SUCCESS' AND is_deleted=0
                   AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.eventType'))='H8_REFERRAL_REWARD_SETTLED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.lastErrorBefore'))='QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE'
                   AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.deliveryLastErrorBefore'))='QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE'
            ) THEN TRUE
            WHEN #{eventCreatedAt} <= DATE_SUB(NOW(), INTERVAL 13 MONTH) THEN EXISTS (
                SELECT 1 FROM nx_audit_log_archive
                 WHERE expire_at >= TIMESTAMPADD(MONTH, 13, #{eventCreatedAt})
                   AND original_created_at >= #{eventCreatedAt}
                   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.bizNo'))=BINARY #{eventId}
                   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId'))=BINARY #{eventId}
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='EVENT_OUTBOX'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='A4_H3_OUTBOX_REDRIVEN'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail.eventType'))='H8_REFERRAL_REWARD_SETTLED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail.lastErrorBefore'))='QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail.deliveryLastErrorBefore'))='QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE'
            ) ELSE FALSE END
            """)
    boolean hasH8ReferralInstanceMissRedrive(@Param("eventId") String eventId,
                                             @Param("eventCreatedAt") LocalDateTime eventCreatedAt);

    @Select("""
            SELECT COUNT(*)
              FROM nx_growth_quest_event_binding b
              JOIN nx_mission m ON m.mission_code=b.quest_code AND m.status=1 AND m.is_deleted=0
             WHERE b.event_type=#{eventType} AND b.status=1 AND b.is_deleted=0
               AND (b.event_type NOT IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED','H3_REFERRAL_REGISTERED',
                                         'H3_EXCHANGE_COMPLETED','H3_COMPUTE_COMPLETED_50',
                                         'H3_GENESIS_SECONDARY_MARKET_VIEWED')
                    OR (b.producer='SYSTEM' AND b.user_id_field='user_id'
                        AND b.quest_code=CASE b.event_type
                          WHEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED' THEN 'weekly_t2_browse_store'
                          WHEN 'H3_REFERRAL_REGISTERED' THEN 'weekly_t2_invite_friend'
                          WHEN 'H3_EXCHANGE_COMPLETED' THEN 'weekly_t2_nex_swap'
                          WHEN 'H3_COMPUTE_COMPLETED_50' THEN 'weekly_t2_ai_jobs_50'
                          WHEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' THEN 'weekly_t2_genesis_browse' END))
            """)
    int countActiveBindings(@Param("eventType") String eventType);

    @Select("""
            SELECT binding_code bindingCode,producer,event_type eventType,
                   quest_code questCode,user_id_field userIdField,m.mission_type missionType
              FROM nx_growth_quest_event_binding b
              JOIN nx_mission m ON m.mission_code=b.quest_code AND m.status=1 AND m.is_deleted=0
             WHERE b.event_type=#{eventType} AND b.status=1 AND b.is_deleted=0
               AND (b.event_type NOT IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED','H3_REFERRAL_REGISTERED',
                                         'H3_EXCHANGE_COMPLETED','H3_COMPUTE_COMPLETED_50',
                                         'H3_GENESIS_SECONDARY_MARKET_VIEWED')
                    OR (b.producer='SYSTEM' AND b.user_id_field='user_id'
                        AND b.quest_code=CASE b.event_type
                          WHEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED' THEN 'weekly_t2_browse_store'
                          WHEN 'H3_REFERRAL_REGISTERED' THEN 'weekly_t2_invite_friend'
                          WHEN 'H3_EXCHANGE_COMPLETED' THEN 'weekly_t2_nex_swap'
                          WHEN 'H3_COMPUTE_COMPLETED_50' THEN 'weekly_t2_ai_jobs_50'
                          WHEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' THEN 'weekly_t2_genesis_browse' END))
             ORDER BY b.id
            """)
    List<CanonicalQuestEventBinding> listActiveBindings(@Param("eventType") String eventType);

    record CanonicalQuestEventBinding(
            String bindingCode,
            String producer,
            String eventType,
            String questCode,
            String userIdField,
            String missionType) {
        public CanonicalQuestEventBinding(
                String bindingCode,
                String producer,
                String eventType,
                String questCode,
                String userIdField) {
            this(bindingCode, producer, eventType, questCode, userIdField, null);
        }
    }
}
