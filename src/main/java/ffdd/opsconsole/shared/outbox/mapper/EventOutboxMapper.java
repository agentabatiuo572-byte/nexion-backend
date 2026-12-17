package ffdd.opsconsole.shared.outbox.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.shared.outbox.EventOutboxMessage;
import ffdd.opsconsole.shared.outbox.infrastructure.EventOutboxEntity;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface EventOutboxMapper extends BaseMapper<EventOutboxEntity> {
    String DISPATCH_LOCK_NAMESPACE = "nx:outbox:";
    String DISPATCH_LOCK_PREFIX = "CONCAT('" + DISPATCH_LOCK_NAMESPACE + "', LEFT(SHA2(DATABASE(), 256), 32), ':', ";
    String DISPATCH_OWNED = " AND IS_USED_LOCK(" + DISPATCH_LOCK_PREFIX + "#{id})) = #{ownerId}";

    String MESSAGE_COLUMNS = """
            id,
            event_id AS eventId,
            aggregate_type AS aggregateType,
            aggregate_id AS aggregateId,
            event_type AS eventType,
            event_name AS eventName,
            family_key AS familyKey,
            event_ts AS eventTs,
            phase,
            account_age_months AS accountAgeMonths,
            cohort,
            is_server_authoritative AS serverAuthoritative,
            schema_revision AS schemaRevision,
            schema_registered AS schemaRegistered,
            analytics_event AS analyticsEvent,
            payload,
            status,
            retry_count AS retryCount,
            next_retry_at AS nextRetryAt,
            published_at AS publishedAt,
            last_error AS lastError,
            created_at AS createdAt,
            updated_at AS updatedAt
            """;

    @Insert("""
            <script>
            INSERT INTO nx_event_outbox (
              event_id, aggregate_type, aggregate_id, event_type,
              event_name, family_key, event_ts, phase, account_age_months, cohort,
              is_server_authoritative, schema_revision, schema_registered, analytics_event, payload,
              status, retry_count, next_retry_at, created_at, updated_at, is_deleted
            ) VALUES (
              #{eventId}, #{aggregateType}, #{aggregateId}, #{eventType},
              #{eventName}, #{familyKey}, NOW(3), #{phase}, #{accountAgeMonths}, #{cohort},
              #{serverAuthoritative}, #{schemaRevision}, #{schemaRegistered}, #{analyticsEvent}, #{payload},
              <choose>
                <when test='eventType == "admin.trust_content_published"'>
                  'RECORDED', 0, NULL
                </when>
                <otherwise>
                  'PENDING', 0, NOW()
                </otherwise>
              </choose>,
              NOW(), NOW(), 0
            )
            </script>
            """)
    int insertEvent(@Param("eventId") String eventId, @Param("aggregateType") String aggregateType,
                    @Param("aggregateId") String aggregateId, @Param("eventType") String eventType,
                    @Param("eventName") String eventName, @Param("familyKey") String familyKey,
                    @Param("phase") String phase, @Param("accountAgeMonths") int accountAgeMonths,
                    @Param("cohort") String cohort,
                    @Param("serverAuthoritative") boolean serverAuthoritative,
                    @Param("schemaRevision") Integer schemaRevision,
                    @Param("schemaRegistered") boolean schemaRegistered,
                    @Param("analyticsEvent") boolean analyticsEvent,
                    @Param("payload") String payload);

    /** Writes only a server-re-read occurrence time; generic producers retain NOW(3). */
    @Insert("""
            INSERT INTO nx_event_outbox (
              event_id, aggregate_type, aggregate_id, event_type,
              event_name, family_key, event_ts, phase, account_age_months, cohort,
              is_server_authoritative, schema_revision, schema_registered, analytics_event, payload,
              status, retry_count, next_retry_at, created_at, updated_at, is_deleted
            ) VALUES (
              #{eventId}, #{aggregateType}, #{aggregateId}, #{eventType},
              #{eventName}, #{familyKey}, #{eventTs}, #{phase}, #{accountAgeMonths}, #{cohort},
              #{serverAuthoritative}, #{schemaRevision}, #{schemaRegistered}, #{analyticsEvent}, #{payload},
              'PENDING', 0, NOW(), NOW(), NOW(), 0
            )
            """)
    int insertEventAt(@Param("eventId") String eventId, @Param("aggregateType") String aggregateType,
                      @Param("aggregateId") String aggregateId, @Param("eventType") String eventType,
                      @Param("eventName") String eventName, @Param("familyKey") String familyKey,
                      @Param("eventTs") java.time.LocalDateTime eventTs, @Param("phase") String phase,
                      @Param("accountAgeMonths") int accountAgeMonths, @Param("cohort") String cohort,
                      @Param("serverAuthoritative") boolean serverAuthoritative,
                      @Param("schemaRevision") Integer schemaRevision,
                      @Param("schemaRegistered") boolean schemaRegistered,
                      @Param("analyticsEvent") boolean analyticsEvent,
                      @Param("payload") String payload);

    @Select("""
            SELECT family_key AS familyKey, current_revision AS revision,
                   is_server_authoritative AS serverAuthoritative
              FROM nx_event_schema_registry
             WHERE event_name=#{eventName} AND status='ACTIVE' AND is_deleted=0
             LIMIT 1
            """)
    SchemaGateRow findActiveSchema(@Param("eventName") String eventName);

    @Select("""
            SELECT lifecycle_state
              FROM nx_admin_event_lifecycle
             WHERE event_name=#{eventName} AND is_deleted=0
             LIMIT 1
            """)
    String findLifecycleState(@Param("eventName") String eventName);

    @Select("""
            SELECT p.property_name AS propertyName, p.property_type AS propertyType,
                   p.required_field AS requiredField
             FROM nx_event_schema_property p
              JOIN nx_event_schema_registry s ON s.id=p.schema_id
             WHERE s.event_name=#{eventName} AND s.status='ACTIVE' AND s.is_deleted=0
               AND p.is_deleted=0
               AND p.registry_revision = s.current_revision
             ORDER BY p.id
            """)
    List<SchemaPropertyGateRow> listActiveProperties(@Param("eventName") String eventName);

    @Select("""
            <script>
            SELECT
            """ + MESSAGE_COLUMNS + """
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND status IN ('PENDING', 'FAILED')
              AND (next_retry_at IS NULL OR next_retry_at &lt;= NOW())
             ORDER BY id ASC
             LIMIT #{limit}
            </script>
            """)
    List<EventOutboxMessage> listPending(@Param("limit") int limit);

    // A negative result skips the payload unions for this tick only. Use the same
    // indexed keys and retry clock as the readers, including canonical aliases.
    String DUE_FILTER = """
            IN <foreach collection="types" item="type" open="(" separator="," close=")">LOWER(#{type})</foreach>
            AND is_deleted = 0 AND status IN ('PENDING', 'FAILED')
            AND (next_retry_at IS NULL OR next_retry_at &lt;= NOW())
            <if test="laneCount > 0">AND MOD(id DIV 2, #{laneCount}) = #{lane}</if>
            """;

    @Select("""
            <script>
            SELECT NOT EXISTS (SELECT 1 FROM nx_event_outbox FORCE INDEX (idx_outbox_canonical_type)
                                WHERE canonical_event_type
            """ + DUE_FILTER + """
            )
            <if test="includeNames">
              AND NOT EXISTS (SELECT 1 FROM nx_event_outbox FORCE INDEX (idx_outbox_canonical_name)
                               WHERE canonical_event_name
            """ + DUE_FILTER + """
              )
            </if>
            </script>
            """)
    boolean noDueEvents(@Param("types") List<String> types, @Param("includeNames") boolean includeNames,
                        @Param("laneCount") int laneCount, @Param("lane") int lane);

    @Select("""
            <script>
            SELECT
            """ + MESSAGE_COLUMNS + """
              FROM nx_event_outbox
             WHERE id IN (
               SELECT candidate.id FROM (
                 <foreach collection="{'PENDING', 'FAILED'}" item="dispatchStatus" separator="UNION ALL">
                 (SELECT id FROM nx_event_outbox FORCE INDEX (idx_outbox_canonical_type)
                   WHERE canonical_event_type = LOWER(#{eventType})
                     AND event_type = #{eventType}
                     AND is_deleted = 0 AND status = #{dispatchStatus}
                     AND (next_retry_at IS NULL OR next_retry_at &lt;= NOW())
                     AND (event_type != 'ADMIN_USER_PROFILE_VIEWED' OR EXISTS (
                         SELECT 1 FROM nx_audit_log a
                          WHERE a.biz_no = CONCAT('C1-VIEW-', nx_event_outbox.event_id)
                            AND a.is_deleted = 0))
                   ORDER BY id ASC LIMIT #{limit})
                 </foreach>
               ) candidate
             )
             ORDER BY id ASC
             LIMIT #{limit}
            </script>
            """)
    List<EventOutboxMessage> listPendingByEventType(@Param("eventType") String eventType, @Param("limit") int limit);

    String CANONICAL_DISPATCH_ORDER = """
            ORDER BY id <choose><when test="newestFirst">DESC</when><otherwise>ASC</otherwise></choose>
            LIMIT #{limit}
            """;

    String CANONICAL_DISPATCH_LANE = """
            <if test="laneCount > 0">
                AND MOD(id DIV 2, #{laneCount}) = #{lane}
                AND IS_FREE_LOCK(
            """ + DISPATCH_LOCK_PREFIX + "id)) = 1 </if>";

    // Each index branch fixes its status so it can read either end without sorting a backlog.
    // Merge bounded ID sets before loading messages, including rows matching both aliases only once.
    String CANONICAL_PENDING_SQL = """
            SELECT
            """ + MESSAGE_COLUMNS + """
              FROM nx_event_outbox
             WHERE id IN (
               SELECT candidate.id FROM (
                 <foreach collection="{'PENDING', 'FAILED'}" item="dispatchStatus" separator="UNION DISTINCT">
                 (SELECT id FROM nx_event_outbox FORCE INDEX (idx_outbox_canonical_type)
                   WHERE canonical_event_type = LOWER(#{canonicalType})
                     AND is_deleted = 0 AND status = #{dispatchStatus}
                     AND (next_retry_at IS NULL OR next_retry_at &lt;= NOW())
                     AND id &gt; #{afterId}
            """ + CANONICAL_DISPATCH_LANE + CANONICAL_DISPATCH_ORDER + """
                 )
                 UNION DISTINCT
                 (SELECT id FROM nx_event_outbox FORCE INDEX (idx_outbox_canonical_name)
                   WHERE canonical_event_name = LOWER(#{canonicalType})
                     AND is_deleted = 0 AND status = #{dispatchStatus}
                     AND (next_retry_at IS NULL OR next_retry_at &lt;= NOW())
                     AND id &gt; #{afterId}
            """ + CANONICAL_DISPATCH_LANE + CANONICAL_DISPATCH_ORDER + """
                 )
                 </foreach>
               ) candidate
             )
            """ + CANONICAL_DISPATCH_ORDER;

    @Select("<script><bind name='newestFirst' value='false'/><bind name='laneCount' value='0'/>"
            + CANONICAL_PENDING_SQL + "</script>")
    List<EventOutboxMessage> listPendingByCanonicalType(@Param("canonicalType") String canonicalType,
                                                        @Param("afterId") long afterId,
                                                        @Param("limit") int limit);

    @Select("<script><bind name='newestFirst' value='true'/><bind name='afterId' value='0L'/><bind name='laneCount' value='0'/>"
            + CANONICAL_PENDING_SQL + "</script>")
    List<EventOutboxMessage> listNewestPendingByCanonicalType(@Param("canonicalType") String canonicalType,
                                                              @Param("limit") int limit);

    @Select("<script><bind name='afterId' value='0L'/>" + CANONICAL_PENDING_SQL + "</script>")
    List<EventOutboxMessage> listPendingByCanonicalLane(@Param("canonicalType") String canonicalType,
                                                        @Param("laneCount") int laneCount, @Param("lane") int lane,
                                                        @Param("newestFirst") boolean newestFirst, @Param("limit") int limit);

    @Select("""
            SELECT
            """ + MESSAGE_COLUMNS + """
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND aggregate_type = #{aggregateType}
               AND aggregate_id = #{aggregateId}
             ORDER BY id DESC
             LIMIT #{limit}
            """)
    List<EventOutboxMessage> listByAggregate(@Param("aggregateType") String aggregateType,
                                             @Param("aggregateId") String aggregateId,
                                             @Param("limit") int limit);

    @Select("""
            SELECT
            """ + MESSAGE_COLUMNS + """
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND status = #{status}
             ORDER BY updated_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<EventOutboxMessage> listByStatus(@Param("status") String status, @Param("limit") int limit);

    @Select("""
            SELECT o.id, (
                SELECT TIMESTAMPADD(SECOND, #{processingTimeoutSeconds} + 1, MAX(d.updated_at))
                  FROM nx_event_consumer_delivery d
                 WHERE d.event_id = o.event_id
                   AND d.is_deleted = 0
                   AND d.status = 'PROCESSING'
                   AND d.topic LIKE 'spring-%'
                   AND d.updated_at >= TIMESTAMPADD(SECOND, -#{processingTimeoutSeconds}, NOW())
            ) AS activeClaimUntil
              FROM nx_event_outbox o
             WHERE o.id = #{id}
               AND o.is_deleted = 0
               AND o.status IN ('PENDING', 'FAILED')
               AND (o.next_retry_at IS NULL OR o.next_retry_at <= NOW())
            """ + DISPATCH_OWNED)
    DispatchState findDispatchState(@Param("id") long id, @Param("processingTimeoutSeconds") int processingTimeoutSeconds,
                                    @Param("ownerId") long ownerId);

    record DispatchState(long id, LocalDateTime activeClaimUntil) {}

    @Update("""
            UPDATE nx_event_outbox
               SET next_retry_at = #{nextRetryAt}, updated_at = NOW()
             WHERE id = #{id}
               AND is_deleted = 0
               AND status IN ('PENDING', 'FAILED')
               AND (next_retry_at IS NULL OR next_retry_at <= NOW())
            """ + DISPATCH_OWNED)
    void deferDispatchUntil(@Param("id") long id, @Param("nextRetryAt") LocalDateTime nextRetryAt,
                            @Param("ownerId") long ownerId);

    @Update("""
            UPDATE nx_event_outbox
               SET status = #{publishedStatus},
                   published_at = NOW(),
                   updated_at = NOW(),
                   last_error = NULL
            WHERE id = #{id}
              AND is_deleted = 0
              AND status IN ('PENDING', 'FAILED')
            """ + DISPATCH_OWNED)
    int markPublished(@Param("id") long id, @Param("publishedStatus") String publishedStatus,
                      @Param("ownerId") long ownerId);

    // Map each record-only operation to its producer. Other sources may still need delivery.
    Map<String, String> RECORD_ONLY_SOURCES = Map.ofEntries(
            Map.entry("trial.cancelled", "TRIAL"),
            Map.entry("trial.extended", "TRIAL"),
            Map.entry("voucher.redeemed", "ORDER"),
            Map.entry("admin.device_paused", "E5_DEVICE_BATCH"),
            Map.entry("admin.device_resumed", "E5_DEVICE_BATCH"),
            Map.entry("admin.exchange_caps_changed", "EXCHANGE_CONFIG"),
            Map.entry("admin.exchange_fee_changed", "EXCHANGE_CONFIG"),
            Map.entry("admin.market_paused", "NEX_MARKET"),
            Map.entry("admin.nex_price_overridden", "NEX_MARKET"),
            Map.entry("admin.nex_market_override_changed", "NEX_MARKET"),
            Map.entry("admin.repurchase_config_changed", "REPURCHASE_CONFIG"),
            Map.entry("admin.repurchase_lottery_changed", "REPURCHASE_CONFIG"),
            Map.entry("admin.repurchase_params_changed", "REPURCHASE_CONFIG"),
            Map.entry("admin.trust_content_rolledback", "TRUST_SECTION"),
            Map.entry("compute.param_changed", "E6_COMPUTE_CONFIG"),
            Map.entry("disclosure.gated_action_blocked", "DISCLOSURE_GATE"),
            Map.entry("risk.arbitrage_suspected", "RISK_ARBITRAGE_ROW"));

    String RETIREMENT_ELIGIBILITY = """
               o.is_deleted = 0
               AND o.status IN (#{pendingStatus}, #{failedStatus})
               AND o.event_type IN
               <foreach item="eventType" collection="eventTypes" open="(" separator="," close=")">
                   #{eventType}
               </foreach>
               AND o.created_at &lt; DATE_SUB(NOW(), INTERVAL #{graceMinutes} MINUTE)
               <if test="!sources.isEmpty()">
                 AND CASE
                   WHEN o.event_type = 'admin.exchange_caps_changed' AND o.aggregate_type = 'EXCHANGE_CONFIG'
                        AND o.aggregate_id IN ('queueEtaHours', 'queueEtaCopy', 'queueEtaCopyZh', 'queueEtaCopyVi')
                     THEN TRUE
                   WHEN o.event_type IN
                     <foreach collection="sources" index="name" item="source" open="(" separator="," close=")">
                       #{name}
                     </foreach>
                     THEN o.status = #{pendingStatus} AND o.retry_count = 0
                      AND o.last_error IS NULL AND o.published_at IS NULL
                      AND BINARY o.event_type = BINARY o.event_name
                      AND (BINARY o.event_type, BINARY o.aggregate_type) IN
                        <foreach collection="sources" index="name" item="source" open="(" separator="," close=")">
                          (#{name}, #{source})
                        </foreach>
                      AND NOT EXISTS (SELECT 1 FROM nx_event_consumer_delivery d WHERE d.event_id = o.event_id)
                      AND CASE o.event_type
                        WHEN 'admin.exchange_caps_changed' THEN BINARY o.aggregate_id IN ('userDailyCap','platformDailyCap','queueMode')
                        WHEN 'admin.exchange_fee_changed' THEN BINARY o.aggregate_id IN ('fee','feeMin')
                        WHEN 'admin.market_paused' THEN BINARY o.aggregate_id = 'weekly'
                        WHEN 'admin.nex_price_overridden' THEN BINARY o.aggregate_id = 'weekly'
                        WHEN 'admin.nex_market_override_changed' THEN BINARY o.aggregate_id = 'weekly'
                             AND JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.field')) = 'costBasis'
                        WHEN 'admin.repurchase_config_changed' THEN BINARY o.aggregate_id IN ('apy','lockDays','nurture')
                        WHEN 'admin.repurchase_lottery_changed' THEN BINARY o.aggregate_id = 'lottery'
                        WHEN 'admin.repurchase_params_changed' THEN BINARY o.aggregate_id IN ('penalty','presets')
                        WHEN 'compute.param_changed' THEN BINARY o.aggregate_id IN ('E.compute.yieldEstimate.topsBaseline',
                             'E.compute.yieldEstimate.dailyUsdtPerBaseline','E.compute.yieldEstimate.nexPerUsdt')
                        ELSE TRUE
                      END
                   ELSE TRUE
                 END
               </if>
               <if test="unlinkedC1Type != null">
                 AND BINARY o.event_type = BINARY #{unlinkedC1Type}
                 AND NOT EXISTS (
                     SELECT 1 FROM nx_audit_log a
                      WHERE a.biz_no = CONCAT('C1-VIEW-', o.event_id)
                        AND BINARY a.biz_no = BINARY CONCAT('C1-VIEW-', o.event_id)
                        AND a.is_deleted = 0)
               </if>
            """;

    // A separate consistent read keeps scans of ineligible rows out of the locking UPDATE.
    @Select("""
            <script>
            SELECT o.id FROM nx_event_outbox o
            <if test="unlinkedC1Type == null">FORCE INDEX (idx_outbox_canonical_type)</if>
             WHERE
            """ + RETIREMENT_ELIGIBILITY + """
             <if test="unlinkedC1Type == null">
               AND o.canonical_event_type IN
               <foreach item="eventType" collection="eventTypes" open="(" separator="," close=")">
                   LOWER(#{eventType})
               </foreach>
             </if>
             ORDER BY o.id
             LIMIT #{limit}
            </script>
            """)
    List<Long> listRetirementCandidates(@Param("eventTypes") List<String> eventTypes,
                                         @Param("sources") Map<String, String> sources,
                                         @Param("unlinkedC1Type") String unlinkedC1Type,
                                         @Param("graceMinutes") int graceMinutes, @Param("limit") int limit,
                                         @Param("pendingStatus") String pendingStatus, @Param("failedStatus") String failedStatus);

    @Update("""
            <script>
            UPDATE nx_event_outbox o FORCE INDEX (PRIMARY)
               SET status = #{recordedStatus}, next_retry_at = NULL, last_error = #{reason}, updated_at = NOW()
             WHERE o.id IN
               <foreach item="id" collection="ids" open="(" separator="," close=")">#{id}</foreach>
               AND
            """ + RETIREMENT_ELIGIBILITY + """
            </script>
            """)
    int retireCandidatesById(@Param("ids") List<Long> ids, @Param("eventTypes") List<String> eventTypes,
                             @Param("sources") Map<String, String> sources,
                             @Param("unlinkedC1Type") String unlinkedC1Type, @Param("graceMinutes") int graceMinutes,
                             @Param("reason") String reason, @Param("recordedStatus") String recordedStatus,
                             @Param("pendingStatus") String pendingStatus, @Param("failedStatus") String failedStatus);

    private int retirePending(List<String> eventTypes, String unlinkedC1Type, int graceMinutes, int limit,
                              String reason, String recordedStatus, String pendingStatus, String failedStatus) {
        Map<String, String> sources = Collections.disjoint(eventTypes, RECORD_ONLY_SOURCES.keySet())
                ? Map.of() : RECORD_ONLY_SOURCES;
        List<Long> ids = listRetirementCandidates(eventTypes, sources, unlinkedC1Type, graceMinutes, limit, pendingStatus, failedStatus);
        return ids.isEmpty() ? 0 : retireCandidatesById(ids, eventTypes, sources, unlinkedC1Type, graceMinutes,
                reason, recordedStatus, pendingStatus, failedStatus);
    }

    default int retireRecordOnlyPending(List<String> eventTypes, int graceMinutes, int limit, String reason,
                                        String recordedStatus, String pendingStatus, String failedStatus) {
        return retirePending(eventTypes, null, graceMinutes, limit, reason, recordedStatus, pendingStatus, failedStatus);
    }

    /**
     * Terminal sweep for legacy C1 profile-view facts whose audit row carries no
     * {@code C1-VIEW-<eventId>} link. {@link #listPendingByEventType} refuses to
     * select them (the consumer would reject an unlinked fact), and the type has
     * a real bus consumer so it cannot join the record-only set — without this
     * sweep they stay PENDING forever: neither deliverable nor retryable, which
     * is what kept A3 reporting a permanently growing oldest-wait.
     *
     * <p>New writes are linked in the same transaction as their audit row, so
     * only historical rows can match. BINARY keeps the comparison byte-exact, the
     * same rule the A4 diagnostics use, so an alias row cannot mask a real gap.
     */
    default int retireUnlinkedC1ProfileEvidence(String eventType, int graceMinutes, int limit, String reason,
                                                String recordedStatus, String pendingStatus, String failedStatus) {
        return retirePending(List.of(eventType), eventType, graceMinutes, limit, reason, recordedStatus, pendingStatus, failedStatus);
    }

    /**
     * Revives only a published H3 event whose one H3 consumer is explicitly
     * waiting for an active binding or its eligible frozen S1 ROI item.
     * Expired weekly waits get one more dispatch so their consumer can skip them without a reward.
     * user_id / inviter_user_id / instanceKey / sourceOccurredAt are top-level canonical-envelope
     * fields. Stored DATETIME windows and source local times remain +08; this
     * query selects the frozen account window, never derives an ISO week key.
     */
    @Update("""
            UPDATE nx_event_outbox o
              JOIN nx_event_consumer_delivery d
                ON d.event_id = o.event_id
               AND d.consumer_group = #{consumerGroup}
               AND d.status = #{pendingBindingStatus}
               AND d.is_deleted = 0
              LEFT JOIN nx_growth_quest_event_binding b
                ON b.event_type = o.event_type
               AND b.status = 1
               AND b.is_deleted = 0
               AND (o.event_type NOT IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                                        'H3_GENESIS_SECONDARY_MARKET_VIEWED',
                                        'H3_COMPUTE_COMPLETED_50',
                                        'H3_REFERRAL_REGISTERED','H3_EXCHANGE_COMPLETED')
                    OR (b.producer='SYSTEM' AND b.user_id_field='user_id'
                        AND b.quest_code=CASE o.event_type
                          WHEN 'H3_STOREFRONT_THREE_PRODUCTS_VIEWED' THEN 'weekly_t2_browse_store'
                          WHEN 'H3_GENESIS_SECONDARY_MARKET_VIEWED' THEN 'weekly_t2_genesis_browse'
                          WHEN 'H3_COMPUTE_COMPLETED_50' THEN 'weekly_t2_ai_jobs_50'
                          WHEN 'H3_REFERRAL_REGISTERED' THEN 'weekly_t2_invite_friend'
                          WHEN 'H3_EXCHANGE_COMPLETED' THEN 'weekly_t2_nex_swap' END))
              LEFT JOIN nx_mission m
                ON m.mission_code = b.quest_code
               AND m.status = 1
               AND m.is_deleted = 0
               SET o.status = #{pendingStatus},
                   o.next_retry_at = NOW(),
                   o.published_at = NULL,
                   o.last_error = NULL,
                   o.updated_at = NOW()
             WHERE o.event_type = #{eventType}
               AND o.status = #{publishedStatus}
               AND o.is_deleted = 0
               AND ((m.id IS NOT NULL AND o.event_type NOT IN (
                       'H3_STOREFRONT_THREE_PRODUCTS_VIEWED','H3_GENESIS_SECONDARY_MARKET_VIEWED',
                       'H3_COMPUTE_COMPLETED_50','H3_REFERRAL_REGISTERED','H3_EXCHANGE_COMPLETED'))
                 OR (BINARY o.event_type='H3_DAY_ONE_S1_ROI_VIEWED'
                     AND o.is_server_authoritative=1
                     AND BINARY o.aggregate_type='H3_DAY_ONE_PAGE'
                     AND BINARY JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.surface'))='s1-roi'
                     AND EXISTS (
                         SELECT 1 FROM nx_growth_day_one_instance i
                          WHERE i.id=(
                              SELECT snapshot.id FROM nx_growth_day_one_instance snapshot
                                JOIN nx_growth_day_one_instance_item item ON item.instance_id=snapshot.id
                                 AND item.quest_code='view_product_roi' AND item.is_deleted=0
                               WHERE snapshot.user_id=CASE WHEN JSON_TYPE(JSON_EXTRACT(o.payload,'$.user_id'))='INTEGER'
                                           THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.user_id')) AS SIGNED) END
                                 AND snapshot.snapshot_status='SNAPSHOT' AND snapshot.is_deleted=0
                                 AND o.event_ts>=snapshot.entered_at AND o.event_ts<snapshot.eligible_until
                               ORDER BY snapshot.id DESC LIMIT 1)
                            AND BINARY i.instance_key=BINARY JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.instanceKey'))
                            AND BINARY o.aggregate_id=BINARY CONCAT(i.user_id,':',i.instance_key,':s1-roi')
                            AND NOW()<i.eligible_until))
                 OR (o.is_server_authoritative=1 AND EXISTS (
                     SELECT 1 FROM nx_growth_weekly_definition w
                       LEFT JOIN nx_growth_weekly_definition_binding wb
                         ON wb.instance_key=w.instance_key AND wb.event_type=o.event_type
                        AND (o.event_type NOT IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                                  'H3_GENESIS_SECONDARY_MARKET_VIEWED','H3_COMPUTE_COMPLETED_50',
                                  'H3_REFERRAL_REGISTERED','H3_EXCHANGE_COMPLETED')
                             OR wb.user_id_field='user_id')
                       LEFT JOIN nx_growth_account_weekly_period a
                         ON a.instance_key=w.instance_key
                        AND a.user_id=CASE
                              WHEN o.event_type IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                                   'H3_GENESIS_SECONDARY_MARKET_VIEWED','H3_COMPUTE_COMPLETED_50',
                                   'H3_REFERRAL_REGISTERED','H3_EXCHANGE_COMPLETED')
                                THEN JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.user_id'))
                              WHEN wb.user_id_field='user_id'
                                THEN JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.user_id'))
                              WHEN wb.user_id_field='inviter_user_id'
                                THEN JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.inviter_user_id'))
                              ELSE NULL END
                      WHERE (a.user_id IS NOT NULL OR (w.calendar_version IS NULL
                             AND w.instance_key REGEXP '^WEEK:[0-9]{4}-W[0-9]{2}$'))
                        AND (BINARY w.instance_key=BINARY COALESCE(
                               NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.instanceKey')),'null'),
                               NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.instance_key')),'null'))
                          OR (COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.instanceKey')),'null'),
                                           NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.instance_key')),'null')) IS NULL
                              AND o.event_ts>=w.eligible_from AND o.event_ts<w.eligible_until))
                        AND ((w.eligible_until<=NOW()
                              AND o.event_type IN ('H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                                   'H3_GENESIS_SECONDARY_MARKET_VIEWED','H3_COMPUTE_COMPLETED_50',
                                   'H3_REFERRAL_REGISTERED','H3_EXCHANGE_COMPLETED'))
                          OR (o.event_ts>=w.eligible_from AND o.event_ts<w.eligible_until
                              AND NOW()>=w.eligible_from
                              AND NOW()<w.eligible_until
                              AND (COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.sourceOccurredAt')),'null'),
                                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.source_occurred_at')),'null')) IS NULL
                                OR CAST(REPLACE(LEFT(COALESCE(
                                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.sourceOccurredAt')),'null'),
                                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.source_occurred_at')),'null')),23),
                                     'T',' ') AS DATETIME(3))>=w.eligible_from
                                   AND CAST(REPLACE(LEFT(COALESCE(
                                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.sourceOccurredAt')),'null'),
                                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(o.payload,'$.source_occurred_at')),'null')),23),
                                     'T',' ') AS DATETIME(3))<w.eligible_until)
                              AND wb.instance_key IS NOT NULL
                              AND wb.user_id_field IN ('user_id','inviter_user_id')))
                   )))
            """)
    int requeuePublishedPendingBinding(@Param("eventType") String eventType,
                                       @Param("consumerGroup") String consumerGroup,
                                       @Param("pendingBindingStatus") String pendingBindingStatus,
                                       @Param("pendingStatus") String pendingStatus,
                                       @Param("publishedStatus") String publishedStatus);
    @Update("""
            UPDATE nx_event_outbox
               SET status = CASE WHEN retry_count + 1 >= #{maxRetries} THEN #{deadStatus} ELSE #{failedStatus} END,
                   next_retry_at = CASE
                     WHEN retry_count + 1 >= #{maxRetries} THEN NULL
                     ELSE DATE_ADD(NOW(), INTERVAL LEAST(300, POW(2, LEAST(retry_count + 1, 8))) SECOND)
                   END,
                   retry_count = retry_count + 1,
                   last_error = #{errorMessage},
                   updated_at = NOW()
             WHERE id = #{id}
               AND is_deleted = 0
               AND status IN (#{pendingStatus}, #{failedStatus})
            """ + DISPATCH_OWNED)
    int markFailed(@Param("id") long id, @Param("errorMessage") String errorMessage,
                   @Param("maxRetries") int maxRetries, @Param("deadStatus") String deadStatus,
                   @Param("failedStatus") String failedStatus, @Param("pendingStatus") String pendingStatus,
                   @Param("ownerId") long ownerId);

    @Select("""
            SELECT event_id AS eventId, event_type AS eventType, retry_count AS retryCount
              FROM nx_event_outbox WHERE id=#{id} AND status='DEAD' AND is_deleted=0
            """)
    DeadEvent newlyDead(@Param("id") long id);

    record DeadEvent(String eventId, String eventType, int retryCount) { }

    /**
     * The redrive boundary intentionally selects only the five governed H3
     * threshold facts. It never exposes payload/source data to the admin API.
     */
    @Select("""
            SELECT event_id AS eventId,
                   event_type AS eventType,
                   retry_count AS retryCount,
                   last_error AS lastError,
                   CASE WHEN is_server_authoritative = 1
                         AND JSON_VALID(payload)
                         AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user_id')) REGEXP '^[1-9][0-9]{0,18}$'
                        THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user_id')) AS UNSIGNED)
                        ELSE NULL END AS userId
             FROM nx_event_outbox
             WHERE event_id = #{eventId}
               AND status = 'DEAD'
               AND is_deleted = 0
               AND event_type IN (
                   'H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                   'H3_GENESIS_SECONDARY_MARKET_VIEWED',
                   'H3_COMPUTE_COMPLETED_50',
                   'H3_REFERRAL_REGISTERED',
                   'H3_EXCHANGE_COMPLETED')
             LIMIT 1
             FOR UPDATE
            """)
    H3DeadLetterRow lockDeadH3ThresholdEvent(@Param("eventId") String eventId);

    /** Safe preview for the same governed DEAD-only recovery boundary. */
    @Select("""
            SELECT event_id AS eventId,
                   event_type AS eventType,
                   retry_count AS retryCount,
                   last_error AS lastError,
                   CASE WHEN is_server_authoritative = 1
                         AND JSON_VALID(payload)
                         AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user_id')) REGEXP '^[1-9][0-9]{0,18}$'
                        THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user_id')) AS UNSIGNED)
                        ELSE NULL END AS userId
              FROM nx_event_outbox
             WHERE event_id = #{eventId}
               AND status = 'DEAD'
               AND is_deleted = 0
               AND event_type IN (
                   'H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                   'H3_GENESIS_SECONDARY_MARKET_VIEWED',
                   'H3_COMPUTE_COMPLETED_50',
                   'H3_REFERRAL_REGISTERED',
                   'H3_EXCHANGE_COMPLETED')
             LIMIT 1
            """)
    H3DeadLetterRow findDeadH3ThresholdEvent(@Param("eventId") String eventId);

    /**
     * Preserve immutable source/payload fields and failed-delivery evidence.
     * The dispatcher performs the next attempt using the original event id.
     */
    @Update("""
            UPDATE nx_event_outbox
               SET status = 'PENDING',
                   next_retry_at = NOW(),
                   updated_at = NOW()
             WHERE event_id = #{eventId}
               AND status = 'DEAD'
               AND retry_count = #{expectedRetryCount}
               AND is_deleted = 0
               AND event_type IN (
                   'H3_STOREFRONT_THREE_PRODUCTS_VIEWED',
                   'H3_GENESIS_SECONDARY_MARKET_VIEWED',
                   'H3_COMPUTE_COMPLETED_50',
                   'H3_REFERRAL_REGISTERED',
                   'H3_EXCHANGE_COMPLETED')
            """)
    int redriveDeadH3ThresholdEvent(@Param("eventId") String eventId,
                                    @Param("expectedRetryCount") int expectedRetryCount);

    String DEAD_H8_REFERRAL_INSTANCE_MISS = """
               AND BINARY event_id = BINARY #{eventId}
               AND BINARY event_type = 'H8_REFERRAL_REWARD_SETTLED'
               AND BINARY aggregate_type = 'REFERRAL_REWARD_SETTLEMENT'
               AND BINARY last_error = 'QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE'
               AND is_server_authoritative = 1
               AND published_at IS NULL
            """;

    @Select("""
            <script>
            SELECT event_id AS eventId, event_type AS eventType, retry_count AS retryCount,
                   last_error AS lastError, NULL AS userId
              FROM nx_event_outbox
             WHERE event_id = #{eventId} AND status = 'DEAD' AND is_deleted = 0
            """ + DEAD_H8_REFERRAL_INSTANCE_MISS + """
             <if test="forUpdate">FOR UPDATE</if>
            </script>
            """)
    H3DeadLetterRow findDeadH8ReferralEvent(@Param("eventId") String eventId, @Param("forUpdate") boolean forUpdate);

    @Update("UPDATE nx_event_outbox SET status = 'PENDING', next_retry_at = NOW(), updated_at = NOW()"
            + " WHERE event_id = #{eventId} AND status = 'DEAD' AND is_deleted = 0"
            + " AND retry_count = #{expectedRetryCount}" + DEAD_H8_REFERRAL_INSTANCE_MISS)
    int redriveDeadH8ReferralEvent(@Param("eventId") String eventId, @Param("expectedRetryCount") int expectedRetryCount);

    record SchemaGateRow(String familyKey, int revision, boolean serverAuthoritative) {}

    record SchemaPropertyGateRow(String propertyName, String propertyType, boolean requiredField) {
    }

    record H3DeadLetterRow(String eventId, String eventType, int retryCount, String lastError, Long userId) {
        /** Compatibility constructor for callers without the optional source user. */
        public H3DeadLetterRow(String eventId, String eventType, int retryCount, String lastError) {
            this(eventId, eventType, retryCount, lastError, null);
        }
    }

    /** Latest server-produced FAQ event whose payload version exactly matches the current FAQ version. */
    @Select("""
            <script>
            SELECT faqId, operator
              FROM (
                SELECT aggregate_id AS faqId,
                       JSON_UNQUOTE(JSON_EXTRACT(payload,'$.operator')) AS operator,
                       ROW_NUMBER() OVER (PARTITION BY aggregate_id ORDER BY id DESC) AS rn
                  FROM nx_event_outbox
                 WHERE is_deleted=0
                   AND aggregate_type='SUPPORT_FAQ'
                   AND event_type='admin.support_faq_updated'
                   AND (aggregate_id, JSON_UNQUOTE(JSON_EXTRACT(payload,'$.version'))) IN
                   <foreach collection="refs" item="ref" open="(" separator="," close=")">
                     (#{ref.faqId}, CAST(#{ref.version} AS CHAR))
                   </foreach>
              ) ranked
             WHERE rn=1
            </script>
            """)
    List<SupportFaqEventOperator> findLatestSupportFaqEventOperators(
            @Param("refs") java.util.Collection<SupportFaqVersion> refs);

    record SupportFaqVersion(String faqId, Integer version) {
        public String getFaqId() { return faqId; }
        public Integer getVersion() { return version; }
    }

    record SupportFaqEventOperator(String faqId, String operator) { }
}
