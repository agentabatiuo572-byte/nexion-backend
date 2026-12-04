package ffdd.opsconsole.shared.outbox.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.shared.outbox.EventConsumerDelivery;
import ffdd.opsconsole.shared.outbox.infrastructure.EventConsumerDeliveryEntity;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface EventConsumerDeliveryMapper extends BaseMapper<EventConsumerDeliveryEntity> {
    String DELIVERY_COLUMNS = """
            id,
            event_id AS eventId,
            consumer_group AS consumerGroup,
            topic,
            msg_id AS msgId,
            event_type AS eventType,
            aggregate_type AS aggregateType,
            aggregate_id AS aggregateId,
            status,
            attempt_count AS attemptCount,
            rocketmq_reconsume_times AS rocketmqReconsumeTimes,
            next_retry_at AS nextRetryAt,
            processed_at AS processedAt,
            dead_at AS deadAt,
            created_commissions AS createdCommissions,
            last_error AS lastError,
            first_seen_at AS firstSeenAt,
            last_seen_at AS lastSeenAt,
            created_at AS createdAt,
            updated_at AS updatedAt
            """;

    // The duplicate branch takes an exclusive lock before the guarded claim update.
    @Insert("""
            INSERT INTO nx_event_consumer_delivery (
              event_id, consumer_group, topic, msg_id, event_type, aggregate_type, aggregate_id,
              status, attempt_count, rocketmq_reconsume_times, first_seen_at, last_seen_at,
              created_at, updated_at, is_deleted
            ) VALUES (
              #{eventId}, #{consumerGroup}, #{topic}, #{msgId}, #{eventType}, #{aggregateType}, #{aggregateId},
              #{claimingStatus}, 0, #{rocketmqReconsumeTimes}, NOW(), NOW(), NOW(), NOW(), 0
            )
            ON DUPLICATE KEY UPDATE id = id
            """)
    void ensureClaimRow(@Param("eventId") String eventId, @Param("consumerGroup") String consumerGroup,
                        @Param("topic") String topic, @Param("msgId") String msgId,
                        @Param("eventType") String eventType, @Param("aggregateType") String aggregateType,
                        @Param("aggregateId") String aggregateId, @Param("claimingStatus") String claimingStatus,
                        @Param("rocketmqReconsumeTimes") int rocketmqReconsumeTimes);

    @Update("""
            <script>
            UPDATE nx_event_consumer_delivery
               SET status = #{processingStatus},
                   topic = #{topic},
                   msg_id = #{msgId},
                   event_type = #{eventType},
                   aggregate_type = #{aggregateType},
                   aggregate_id = #{aggregateId},
                   attempt_count = attempt_count + 1,
                   rocketmq_reconsume_times = #{rocketmqReconsumeTimes},
                   next_retry_at = NULL,
                   last_error = NULL,
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
               AND (
                    status IN (#{claimingStatus}, #{failedStatus})
                   OR (status = #{processingStatus}
                       AND updated_at &lt; TIMESTAMPADD(SECOND, -#{processingTimeoutSeconds}, NOW()))
               )
            </script>
            """)
    int claimEligible(@Param("eventId") String eventId, @Param("consumerGroup") String consumerGroup,
                      @Param("topic") String topic, @Param("msgId") String msgId,
                      @Param("eventType") String eventType, @Param("aggregateType") String aggregateType,
                      @Param("aggregateId") String aggregateId, @Param("claimingStatus") String claimingStatus,
                      @Param("processingStatus") String processingStatus, @Param("failedStatus") String failedStatus,
                      @Param("rocketmqReconsumeTimes") int rocketmqReconsumeTimes,
                      @Param("processingTimeoutSeconds") int processingTimeoutSeconds);

    @Select("""
            SELECT status, attempt_count AS attemptCount
              FROM nx_event_consumer_delivery
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
             FOR UPDATE
            """)
    EventConsumerDelivery lockClaimState(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId);

    @Select("""
            SELECT
            """ + DELIVERY_COLUMNS + """
              FROM nx_event_consumer_delivery
             WHERE is_deleted = 0
               AND consumer_group = #{consumerGroup}
               AND event_id = #{eventId}
             LIMIT 1
            """)
    EventConsumerDelivery getByEvent(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId);

    /**
     * The governed H3 redrive may reopen only the canonical completion consumer.
     * Attempt/error evidence and source columns remain immutable.
     */
    @Select("""
            SELECT event_id AS eventId,
                   consumer_group AS consumerGroup,
                   status,
                   attempt_count AS attemptCount,
                   last_error AS lastError,
                   event_type AS eventType
              FROM nx_event_consumer_delivery
             WHERE event_id = #{eventId}
               AND consumer_group = 'h3-quest-completion'
               AND status = 'DEAD'
               AND is_deleted = 0
             LIMIT 1
             FOR UPDATE
            """)
    H3DeadLetterDeliveryRow lockDeadH3QuestCompletionDelivery(@Param("eventId") String eventId);

    @Select("""
            SELECT event_id AS eventId,
                   consumer_group AS consumerGroup,
                   status,
                   attempt_count AS attemptCount,
                   last_error AS lastError,
                   event_type AS eventType
              FROM nx_event_consumer_delivery
             WHERE event_id = #{eventId}
               AND consumer_group = 'h3-quest-completion'
               AND status = 'DEAD'
               AND is_deleted = 0
             LIMIT 1
            """)
    H3DeadLetterDeliveryRow findDeadH3QuestCompletionDelivery(@Param("eventId") String eventId);

    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = 'FAILED',
                   next_retry_at = NOW(),
                   dead_at = NULL,
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = 'h3-quest-completion'
               AND status = 'DEAD'
               AND attempt_count = #{expectedAttemptCount}
               AND is_deleted = 0
            """)
    int redriveDeadH3QuestCompletionDelivery(@Param("eventId") String eventId,
                                             @Param("expectedAttemptCount") int expectedAttemptCount);
    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = #{status},
                   next_retry_at = CASE WHEN #{dead} THEN NULL
                                        ELSE DATE_ADD(NOW(), INTERVAL LEAST(300, POW(2, LEAST(attempt_count, 8))) SECOND)
                                   END,
                   dead_at = CASE WHEN #{dead} THEN NOW() ELSE dead_at END,
                   last_error = #{lastError},
                   rocketmq_reconsume_times = #{rocketmqReconsumeTimes},
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
            """)
    int markFailure(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId,
                    @Param("status") String status, @Param("dead") boolean dead,
                    @Param("rocketmqReconsumeTimes") int rocketmqReconsumeTimes,
                    @Param("lastError") String lastError);

    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = #{pendingBindingStatus},
                   next_retry_at = NULL,
                   dead_at = NULL,
                   last_error = 'H3_BINDING_UNAVAILABLE',
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
               AND status = 'PROCESSING'
            """)
    int markPendingBinding(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId,
                           @Param("pendingBindingStatus") String pendingBindingStatus);

    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = #{processingStatus},
                   next_retry_at = NULL,
                   dead_at = NULL,
                   last_error = NULL,
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
               AND status = #{pendingBindingStatus}
            """)
    int resumePendingBinding(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId,
                             @Param("processingStatus") String processingStatus,
                             @Param("pendingBindingStatus") String pendingBindingStatus);

    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = #{status},
                   processed_at = NOW(),
                   next_retry_at = NULL,
                   dead_at = NULL,
                   created_commissions = #{processedCount},
                   last_error = NULL,
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
            """)
    int markSuccess(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId,
                    @Param("status") String status, @Param("processedCount") int processedCount);

    @Update("""
            UPDATE nx_event_consumer_delivery
               SET status = #{status},
                   processed_at = NOW(),
                   next_retry_at = NULL,
                   dead_at = NULL,
                   last_error = #{reason},
                   last_seen_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND consumer_group = #{consumerGroup}
               AND is_deleted = 0
            """)
    int markSkipped(@Param("consumerGroup") String consumerGroup, @Param("eventId") String eventId,
                    @Param("status") String status, @Param("reason") String reason);

    @Select("""
            <script>
            SELECT
            """ + DELIVERY_COLUMNS + """
              FROM nx_event_consumer_delivery
             WHERE is_deleted = 0
             <if test='consumerGroup != null and consumerGroup != ""'>AND consumer_group = #{consumerGroup}</if>
               AND status = #{status}
             ORDER BY updated_at DESC, id DESC
             LIMIT #{limit}
            </script>
            """)
    List<EventConsumerDelivery> listByStatus(@Param("consumerGroup") String consumerGroup,
                                             @Param("status") String status,
                                             @Param("limit") int limit);

    @Select("""
            <script>
            SELECT event_id AS eventId,
                   JSON_UNQUOTE(JSON_EXTRACT(payload, '$.targetUserId')) AS targetUserId,
                   JSON_UNQUOTE(JSON_EXTRACT(payload, '$.userId')) AS userId,
                   COALESCE(
                       NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.occurredAt')), 'null'),
                       CASE event_type
                           WHEN 'auth.refresh_token_reuse_detected' THEN JSON_UNQUOTE(JSON_EXTRACT(payload, '$.detectedAt'))
                           WHEN 'admin.user_impersonation_started' THEN JSON_UNQUOTE(JSON_EXTRACT(payload, '$.sessionStart'))
                           WHEN 'admin.user_impersonation_ended' THEN JSON_UNQUOTE(JSON_EXTRACT(payload, '$.sessionEnd'))
                       END
                   ) AS occurredAt,
                   COALESCE(event_ts, created_at) AS originalTimestamp
              FROM nx_event_outbox
             WHERE is_deleted = 0 AND event_id IN
             <foreach collection="eventIds" item="eventId" open="(" separator="," close=")">
                 #{eventId}
             </foreach>
            </script>
            """)
    List<OriginalAlertEvent> listOriginalAlertEvents(@Param("eventIds") List<String> eventIds);

    record OriginalAlertEvent(String eventId, String targetUserId, String userId,
                              String occurredAt, LocalDateTime originalTimestamp) {
    }

    @Select("""
            SELECT
            """ + DELIVERY_COLUMNS + """
              FROM nx_event_consumer_delivery
             WHERE is_deleted = 0
               AND aggregate_type = #{aggregateType}
               AND aggregate_id = #{aggregateId}
             ORDER BY updated_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<EventConsumerDelivery> listByAggregate(@Param("aggregateType") String aggregateType,
                                                @Param("aggregateId") String aggregateId,
                                                @Param("limit") int limit);

    @Select("""
            <script>
            SELECT consumer_group AS consumerGroup,
                   topic,
                   status,
                   COUNT(*) AS total,
                   COALESCE(SUM(attempt_count), 0) AS attempts,
                   MAX(updated_at) AS lastUpdatedAt
              FROM nx_event_consumer_delivery
             WHERE is_deleted = 0
             <if test='consumerGroup != null and consumerGroup != ""'>AND consumer_group = #{consumerGroup}</if>
             GROUP BY consumer_group, topic, status
             ORDER BY consumer_group ASC, topic ASC, status ASC
            </script>
            """)
    List<Map<String, Object>> summary(@Param("consumerGroup") String consumerGroup);

    record H3DeadLetterDeliveryRow(
            String eventId, String consumerGroup, String status, int attemptCount, String lastError, String eventType) {
        public H3DeadLetterDeliveryRow(String eventId, String consumerGroup, String status, int attemptCount,
                                      String lastError) {
            this(eventId, consumerGroup, status, attemptCount, lastError, null);
        }
    }
}
