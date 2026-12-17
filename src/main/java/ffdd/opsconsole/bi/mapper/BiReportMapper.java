package ffdd.opsconsole.bi.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.bi.domain.BiReportView;
import ffdd.opsconsole.bi.infrastructure.BiReportEntity;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface BiReportMapper extends BaseMapper<BiReportEntity> {
    String INLINE_SNAPSHOT_AVAILABLE = """
            CASE
                WHEN snapshot_csv IS NULL
                  OR CAST(LEFT(snapshot_csv, 7) AS BINARY) = CAST('@MINIO:' AS BINARY) THEN FALSE
                ELSE REGEXP_LIKE(snapshot_csv, '[^[:space:]]')
            END
            """;
    String SNAPSHOT_REGISTERED = """
            (EXISTS (SELECT 1 FROM nx_bi_report_artifact artifact
                      WHERE artifact.report_id = nx_admin_fourth_batch_report.report_id)
             OR (""" + INLINE_SNAPSHOT_AVAILABLE + """
            ))
            """;

    @Update("""
            CREATE TABLE IF NOT EXISTS nx_admin_fourth_batch_report (
              id BIGINT PRIMARY KEY AUTO_INCREMENT,
              module_code VARCHAR(16) NOT NULL,
              report_id VARCHAR(64) NOT NULL,
              report_name VARCHAR(128) NOT NULL,
              report_type VARCHAR(64) NOT NULL,
              cycle VARCHAR(32) NOT NULL,
              file_format VARCHAR(16) NOT NULL,
              scope_text VARCHAR(255) NOT NULL,
              field_text VARCHAR(255) NOT NULL,
              row_count BIGINT NOT NULL DEFAULT 0,
              contains_pii TINYINT NOT NULL DEFAULT 0,
              masking_policy VARCHAR(32) NOT NULL,
              status VARCHAR(32) NOT NULL,
              note VARCHAR(255) DEFAULT NULL,
              snapshot_csv LONGTEXT DEFAULT NULL,
              download_token_hash CHAR(64) DEFAULT NULL,
              download_token_expires_at DATETIME DEFAULT NULL,
              last_action VARCHAR(32) DEFAULT NULL,
              last_action_at DATETIME DEFAULT NULL,
              reason VARCHAR(255) DEFAULT NULL,
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
              is_deleted TINYINT NOT NULL DEFAULT 0,
              UNIQUE KEY uk_fourth_report (module_code, report_id),
              KEY idx_fourth_report_module_status (module_code, status)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """)
    void createReportTable();

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_fourth_batch_report' AND COLUMN_NAME = 'snapshot_csv'")
    int countSnapshotCsvColumn();

    @Update("ALTER TABLE nx_admin_fourth_batch_report ADD COLUMN snapshot_csv LONGTEXT NULL AFTER note")
    void addSnapshotCsvColumn();

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_fourth_batch_report' AND COLUMN_NAME = 'download_token_hash'")
    int countDownloadTokenHashColumn();

    @Update("ALTER TABLE nx_admin_fourth_batch_report ADD COLUMN download_token_hash CHAR(64) NULL AFTER snapshot_csv")
    void addDownloadTokenHashColumn();

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_fourth_batch_report' AND COLUMN_NAME = 'download_token_expires_at'")
    int countDownloadTokenExpiresAtColumn();

    @Update("ALTER TABLE nx_admin_fourth_batch_report ADD COLUMN download_token_expires_at DATETIME NULL AFTER download_token_hash")
    void addDownloadTokenExpiresAtColumn();

    @Insert("""
            INSERT INTO nx_admin_fourth_batch_report (
              module_code, report_id, report_name, report_type, cycle, file_format,
              scope_text, field_text, row_count, contains_pii, masking_policy, status, note, last_action_at, is_deleted
            ) VALUES (
              #{moduleCode}, #{reportId}, #{reportName}, #{reportType}, #{cycle}, #{fileFormat},
              #{scopeText}, #{fieldText}, #{rowCount}, #{containsPii}, #{maskingPolicy}, #{status}, #{note}, NOW(), 0
            )
            ON DUPLICATE KEY UPDATE
              report_name = VALUES(report_name),
              report_type = VALUES(report_type),
              cycle = VALUES(cycle),
              file_format = VALUES(file_format),
              scope_text = VALUES(scope_text),
              field_text = VALUES(field_text),
              row_count = VALUES(row_count),
              contains_pii = VALUES(contains_pii),
              masking_policy = VALUES(masking_policy),
              status = IF(last_action IS NULL, VALUES(status), status),
              note = VALUES(note),
              updated_at = NOW(),
              is_deleted = 0
            """)
    int upsertReportSeed(ReportSeed seed);

    @Update("UPDATE nx_admin_fourth_batch_report SET snapshot_csv = #{snapshotCsv}, updated_at = NOW() WHERE module_code = 'L5' AND report_id = #{reportId} AND is_deleted = 0")
    int updateSnapshotCsv(@Param("reportId") String reportId, @Param("snapshotCsv") String snapshotCsv);

    @Select("SELECT snapshot_csv FROM nx_admin_fourth_batch_report WHERE module_code = 'L5' AND report_id = #{reportId} AND is_deleted = 0 LIMIT 1")
    String findSnapshotCsv(@Param("reportId") String reportId);

    @Select("SELECT " + INLINE_SNAPSHOT_AVAILABLE
            + " FROM nx_admin_fourth_batch_report WHERE module_code = 'L5' AND report_id = #{reportId} AND is_deleted = 0")
    Boolean hasInlineSnapshot(@Param("reportId") String reportId);

    @Update("UPDATE nx_admin_fourth_batch_report SET download_token_hash = #{tokenHash}, download_token_expires_at = #{expiresAt}, updated_at = NOW() WHERE module_code = 'L5' AND report_id = #{reportId} AND status = 'READY' AND is_deleted = 0")
    int updateDownloadToken(@Param("reportId") String reportId, @Param("tokenHash") String tokenHash,
                            @Param("expiresAt") java.time.LocalDateTime expiresAt);

    @Select("SELECT COUNT(*) FROM nx_admin_fourth_batch_report WHERE module_code = 'L5' AND report_id = #{reportId} AND status = 'READY' AND download_token_hash = #{tokenHash} AND download_token_expires_at > #{now} AND is_deleted = 0")
    int countValidDownloadToken(@Param("reportId") String reportId, @Param("tokenHash") String tokenHash,
                                @Param("now") java.time.LocalDateTime now);

    @Select("""
            SELECT COUNT(*) FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
               AND is_deleted = 0
            """)
    long countTotalReports();

    @Select("""
            SELECT COUNT(*) FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
               AND contains_pii = 1 AND is_deleted = 0
            """)
    long countSensitiveReports();

    @Select("""
            SELECT COUNT(*) FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
               AND status IN ('PENDING_CONFIRM', 'PENDING_SPLIT_CONFIRM') AND is_deleted = 0
            """)
    long countPendingConfirm();

    @Select("""
            SELECT COUNT(*) FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5' AND status = 'READY'
               AND snapshot_csv IS NOT NULL AND LENGTH(snapshot_csv) > 0
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
               AND is_deleted = 0
            """)
    long countReadyReports();

    @Select("""
            SELECT COUNT(*) FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5' AND status = 'READY'
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
               AND (snapshot_csv IS NULL OR LENGTH(snapshot_csv) = 0)
               AND is_deleted = 0
            """)
    long countReadyReportsWithoutSnapshot();

    @Select("""
            SELECT COUNT(*) FROM nx_event_outbox
             WHERE is_deleted=0 AND analytics_event=1 AND schema_registered=1
               AND is_server_authoritative=1 AND event_name=#{eventName}
            """)
    long countA4Events(@Param("eventName") String eventName);

    @Select("""
            SELECT COUNT(DISTINCT COALESCE(
                     NULLIF(bi_user_id, ''),
                     NULLIF(bi_anon_id, ''),
                     event_id))
              FROM nx_event_outbox
             WHERE is_deleted=0 AND analytics_event=1 AND schema_registered=1
               AND is_server_authoritative=1 AND event_name=#{eventName}
            """)
    long countA4DistinctActors(@Param("eventName") String eventName);

    @Select("""
            SELECT COUNT(*) FROM nx_event_outbox
             WHERE is_deleted=0 AND analytics_event=1 AND schema_registered=1
               AND is_server_authoritative=1 AND family_key=#{familyKey}
            """)
    long countA4FamilyEvents(@Param("familyKey") String familyKey);

    String L1_FACT_FIELDS = """
                   event_id AS eventId,
                   event_name AS eventName,
                   bi_at AS eventTs,
                   COALESCE(
                     NULLIF(bi_user_id, ''),
                     NULLIF(bi_user_camel, ''),
                     NULLIF(bi_anon_id, ''),
                     NULLIF(bi_anon_camel, '')
                   ) AS actorId,
                   bi_source_actor AS sourceActorId,
                   bi_kind AS commissionKind,
                   bi_cohort AS cohort,
                   bi_phase AS phase,
                   bi_locale AS locale,
                   bi_ref_code AS refCode,
                   bi_latency AS latencySec,
                   bi_quantity AS quantity
            """;

    String L1_FACT_FILTER = """
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND analytics_event = 1
               AND schema_registered = 1
               AND event_name IN (
                 'auth.register_completed', 'device.first_yield_received', 'app.dau',
                 'store.viewed', 'checkout.completed', 'device.purchase_completed',
                 'referral.invite_sent',
                 'referral.bound', 'commission.paid', 'genesis.purchased'
               )
               AND (
                 is_server_authoritative = 1
                 OR event_name = 'store.viewed'
               )
            """;

    // Full history remains available to callers without a dashboard window.
    @Select("SELECT /*+ INDEX(nx_event_outbox idx_event_outbox_a4_name) */ " + L1_FACT_FIELDS + L1_FACT_FILTER + """
               AND bi_at >= DATE_SUB(NOW(), INTERVAL 13 MONTH)
             ORDER BY bi_at ASC, id ASC
            """)
    List<Map<String, Object>> selectL1EventFacts();

    // Non-network device payouts never enter the conversion numerator. For phase changes the earliest
    // matching point per day and dimension is sufficient, even when the window starts in mid-day.
    // Other facts retain their exact order, including follow-up actions across dimension changes.
    @Select("""
            WITH phase_groups AS (
                SELECT DISTINCT bi_phase_day,bi_phase_dimensions
                  FROM nx_event_outbox
                 WHERE bi_phase_day BETWEEN DATE(#{currentFrom}) AND DATE(#{end})
            ), selected AS (
                SELECT id AS factOrder,
            """ + L1_FACT_FIELDS + """
                  FROM nx_event_outbox
                 WHERE bi_metric IN ('auth.register_completed','device.first_yield_received','app.dau',
                         'store.viewed','checkout.completed','device.purchase_completed','referral.invite_sent',
                         'referral.bound','commission.paid','genesis.purchased')
                   AND bi_at >= GREATEST(#{registrationFrom}, DATE_SUB(NOW(), INTERVAL 13 MONTH))
                   AND bi_at <= #{end}
                   AND (bi_metric='auth.register_completed' OR bi_at>=#{previousFrom}
                        OR (bi_metric='app.dau' AND bi_at>=#{activityFrom}))
                UNION ALL
                SELECT id AS factOrder,
            """ + L1_FACT_FIELDS + """
                  FROM phase_groups g
                  JOIN nx_event_outbox e ON e.id=(
                      SELECT p.id FROM nx_event_outbox p
                       WHERE p.bi_phase_day=g.bi_phase_day AND p.bi_phase_dimensions=g.bi_phase_dimensions
                         AND p.bi_at >= GREATEST(#{currentFrom}, DATE_SUB(NOW(), INTERVAL 13 MONTH))
                         AND p.bi_at <= #{end}
                       ORDER BY p.bi_at,p.id LIMIT 1)
            )
            SELECT * FROM selected ORDER BY eventTs,factOrder
            """)
    List<Map<String,Object>> selectL1WindowFacts(@Param("registrationFrom") LocalDateTime registrationFrom,
            @Param("activityFrom") LocalDateTime activityFrom,@Param("previousFrom") LocalDateTime previousFrom,
            @Param("currentFrom") LocalDateTime currentFrom,@Param("end") LocalDateTime end);

    @Select("""
            SELECT MIN(event_ts) FROM nx_event_outbox
             WHERE event_name='app.dau' AND is_deleted=0 AND analytics_event=1
               AND schema_registered=1 AND is_server_authoritative=1
            """)
    LocalDateTime selectFirstDauEventAt();

    String L1_REGISTRATION_WINDOW = """
             WHERE sandbox = 0 AND created_at >= #{registrationFrom} AND created_at < #{registrationToExclusive}
            """;

    @Select("SELECT id AS userId, created_at AS registeredAt FROM nx_user " + L1_REGISTRATION_WINDOW)
    List<Map<String, Object>> selectL1Registrations(
            @Param("registrationFrom") LocalDateTime registrationFrom,
            @Param("registrationToExclusive") LocalDateTime registrationToExclusive);

    @Select("""
            WITH members AS (
                SELECT id FROM nx_user
            """ + L1_REGISTRATION_WINDOW + """
            ), facts AS (
            SELECT
            """ + L1_FACT_FIELDS + """
                   , id AS factOrder,
                   COALESCE(NULLIF(bi_user_id, ''),
                            NULLIF(bi_user_camel, '')) AS registeredActorId
            """ + L1_FACT_FILTER + """
               AND bi_metric IN ('auth.register_completed','device.first_yield_received','app.dau','store.viewed',
                   'checkout.completed','device.purchase_completed','referral.invite_sent','referral.bound','commission.paid')
               AND bi_at BETWEEN #{registrationFrom} AND #{observationEnd}
            )
            SELECT f.* FROM facts f
              LEFT JOIN members actor ON actor.id =
                CASE WHEN f.registeredActorId REGEXP '^[1-9][0-9]{0,18}$' THEN CAST(f.registeredActorId AS UNSIGNED) END
              LEFT JOIN members related ON f.eventName = 'commission.paid' AND related.id =
                CASE WHEN f.sourceActorId REGEXP '^[1-9][0-9]{0,18}$' THEN CAST(f.sourceActorId AS UNSIGNED) END
             WHERE actor.id IS NOT NULL OR related.id IS NOT NULL
             ORDER BY f.eventTs, f.factOrder
            """)
    List<Map<String, Object>> selectL1RegistrationEventFacts(
            @Param("registrationFrom") LocalDateTime registrationFrom,
            @Param("registrationToExclusive") LocalDateTime registrationToExclusive,
            @Param("observationEnd") LocalDateTime observationEnd);

    String EVENT_PHASE_WITH_REGISTRATION_SNAPSHOT = """
            CASE
              WHEN event_name='auth.register_completed'
                   AND bi_registration_phase REGEXP '^P[1-6]$'
              THEN bi_registration_phase
              ELSE bi_phase
            END
            """;

    @Select("""
            SELECT event_name AS eventName,
                   event_ts AS eventTs,
                   bi_user_id AS actorId,
                   aggregate_type AS trialAggregateType,
                   aggregate_id AS trialId,
                   bi_cohort AS cohort,
                   """ + EVENT_PHASE_WITH_REGISTRATION_SNAPSHOT + """
                   AS phase,
                   bi_locale AS locale,
                   COALESCE(bi_ref, 'direct') AS refCode
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND analytics_event = 1
               AND schema_registered = 1
               AND event_ts >= DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
               , INTERVAL 400 DAY)
               AND event_name IN (
                 'auth.register_completed', 'checkout.completed',
                 'wallet.reinvest', 'withdraw.submitted', 'app.dau',
                 'trial.started', 'trial.redeemed'
               )
               AND is_server_authoritative = 1
             ORDER BY event_ts ASC, id ASC
            """)
    List<Map<String, Object>> selectL2EventFacts();

    @Select("""
            SELECT event_name AS eventName,
                   bi_at AS eventTs,
                   COALESCE(
                     NULLIF(bi_user_id, ''),
                     NULLIF(bi_anon_id, '')
                   ) AS actorId,
                   bi_cohort AS cohort,
                   bi_phase AS phase,
                   bi_ref_code AS refCode,
                   bi_latency AS latencySec
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND analytics_event = 1
               AND schema_registered = 1
               AND event_name IN (
                 'auth.register_completed', 'checkout.completed',
                 'wallet.reinvest', 'withdraw.submitted', 'device.first_yield_received',
                 'app.dau', 'store.viewed'
               )
               AND (is_server_authoritative = 1 OR event_name = 'store.viewed')
               AND bi_at >= DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
               , INTERVAL 13 MONTH)
             ORDER BY bi_at ASC, id ASC
            """)
    List<Map<String, Object>> selectB3EventFacts();

    @Select("""
            SELECT event_id AS eventId,
                   event_name AS eventName,
                   COALESCE(event_ts, created_at) AS eventTs,
                   COALESCE(
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.user_id')), ''),
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.userId')), ''),
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.anon_id')), ''),
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.anonId')), '')
                   ) AS actorId,
                   COALESCE(
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.source_user_id')), ''),
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.sourceUserId')), '')
                   ) AS sourceActorId,
                   """ + EVENT_PHASE_WITH_REGISTRATION_SNAPSHOT + """
                   AS phase,
                   COALESCE(NULLIF(cohort, ''), JSON_UNQUOTE(JSON_EXTRACT(payload, '$.cohort'))) AS cohort,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.locale')), 'und') AS locale,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.ref')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.source')), ''), 'direct') AS refCode,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.device_id')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.deviceId')), '')) AS deviceId,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.model')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.device_model')), '')) AS model,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.generation')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.device_generation')), '')) AS generation,
                   JSON_UNQUOTE(JSON_EXTRACT(payload, '$.status')) AS status,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.tier')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.layer')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.commission_type')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.kind')), '')) AS tier,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.quest_id')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.questId')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.task_id')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.taskId')), '')) AS questKey,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.relationship_id')), ''),
                            CONCAT_WS(':',
                              COALESCE(
                                NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.parent_id')), ''),
                                NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.parentId')), '')),
                              COALESCE(
                                NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.user_id')), ''),
                                NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.userId')), '')))) AS relationshipKey,
                   COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.v_rank')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.vrank')), ''),
                            NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.vRank')), '')) AS vRank,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.team_size')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.teamSize'))) AS teamSize,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amount_usdt')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amountUsdt')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amount')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.gmv_usdt')), '0') AS amountUsdt,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amount_nex')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.amountNex')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.nex_amount')), '0') AS amountNex,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.baseline_usdt')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.baselineUsdt')), '0') AS baselineUsdt,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.degradation_rate')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.degradationRate'))) AS degradationRate,
                   COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.queue_saturation')),
                            JSON_UNQUOTE(JSON_EXTRACT(payload, '$.queueSaturation'))) AS queueSaturation
              FROM nx_event_outbox
             WHERE is_deleted = 0
               AND analytics_event = 1
               AND schema_registered = 1
               AND event_name IN (
                 'device.purchase_completed', 'device.first_yield_received', 'device.locked', 'device.retired',
                 'earnings.credited', 'quest.dispatched', 'quest.completed', 'daily.checkin',
                 'referral.bound', 'referral.invite_sent', 'commission.paid', 'checkout.completed',
                 'auth.register_completed', 'store.viewed', 'app.dau', 'phase.transitioned', 'phase.dial_changed'
               )
               AND is_server_authoritative = 1
               AND COALESCE(event_ts, created_at) >= DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
               , INTERVAL 400 DAY)
             ORDER BY COALESCE(event_ts, created_at) ASC, id ASC
            """)
    List<Map<String, Object>> selectL4EventFacts();

    /**
     * 产品 2026-11-19 L4 任务承接率分母改用真实任务派发表 nx_user_event_quest:
     * 每行代表一次派发给真实用户的任务实例(JOINED),eventTs 取 created_at。
     * phase 不取查询时全站当前阶段(L4-BE-10):派发记录自身无可证阶段,缺值进「未归属」,非 sandbox 用户。
     */
    @Select("""
            SELECT CONCAT('QUEST_DISPATCH:EVENT:', ue.id) AS eventId,
                   'quest.dispatched' AS eventName,
                   COALESCE(ue.created_at, ue.updated_at) AS eventTs,
                   ue.user_id AS actorId,
                   NULL AS phase,
                   ue.quest_code AS questKey,
                   '0' AS amountUsdt,
                   '0' AS amountNex,
                   '0' AS baselineUsdt
              FROM nx_user_event_quest ue
              JOIN nx_user u ON u.id = ue.user_id AND u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0
             WHERE ue.is_deleted = 0
               AND COALESCE(ue.created_at, ue.updated_at) >= DATE_SUB(""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
               , INTERVAL 400 DAY)
             ORDER BY COALESCE(ue.created_at, ue.updated_at) ASC, ue.id ASC
            """)
    List<Map<String, Object>> selectL4QuestDispatchFacts();

    @Select("""
            WITH RECURSIVE tree_edges AS (
                SELECT m.user_id AS root_user_id,
                       m.member_user_id,
                       1 AS tree_depth,
                       m.v_rank,
                       m.volume,
                       m.created_at AS joined_at,
                       m.id AS edge_id,
                       CAST(CONCAT(',', CAST(m.user_id AS CHAR), ',', CAST(m.member_user_id AS CHAR), ',') AS CHAR(4096)) AS visited_path
                 FROM nx_team_member m
                 WHERE m.is_deleted = 0
                   AND m.level = 1
                   AND m.user_id <> m.member_user_id
                UNION ALL
                SELECT t.root_user_id,
                       c.member_user_id,
                       t.tree_depth + 1,
                       c.v_rank,
                       c.volume,
                       c.created_at,
                       c.id,
                       CONCAT(t.visited_path, CAST(c.member_user_id AS CHAR), ',')
                  FROM tree_edges t
                  JOIN nx_team_member c
                    ON c.user_id = t.member_user_id
                   AND c.level = 1
                   AND c.is_deleted = 0
                   AND c.user_id <> c.member_user_id
                 WHERE t.tree_depth < #{depth}
                   AND LOCATE(CONCAT(',', CAST(c.member_user_id AS CHAR), ','), t.visited_path) = 0
            ),
            ranked_edges AS (
                SELECT root_user_id,
                       member_user_id,
                       tree_depth,
                       v_rank,
                       volume,
                       joined_at,
                       ROW_NUMBER() OVER (
                         PARTITION BY root_user_id, member_user_id
                         ORDER BY tree_depth ASC, joined_at ASC, edge_id ASC
                       ) AS edge_rank
                  FROM tree_edges
            )
            SELECT CONCAT('U', LPAD(edge.member_user_id, GREATEST(8, LENGTH(CAST(edge.member_user_id AS CHAR))), '0')) AS memberUserNo,
                   CONCAT('U', LPAD(edge.root_user_id, GREATEST(8, LENGTH(CAST(edge.root_user_id AS CHAR))), '0')) AS rootUserNo,
                   edge.tree_depth AS treeDepth,
                   COALESCE(NULLIF(edge.v_rank, ''), 'UNRANKED') AS vRank,
                   COALESCE(edge.volume, 0) AS teamVolumeUsdt,
                   edge.joined_at AS joinedAt
              FROM ranked_edges edge
             WHERE edge.edge_rank = 1
               AND edge.joined_at >= CASE LOWER(#{period})
                 WHEN 'day' THEN DATE_SUB(NOW(), INTERVAL 1 DAY)
                 WHEN 'month' THEN DATE_SUB(NOW(), INTERVAL 30 DAY)
                 ELSE DATE_SUB(NOW(), INTERVAL 7 DAY)
               END
             ORDER BY edge.root_user_id ASC, edge.tree_depth ASC, edge.member_user_id ASC
             LIMIT #{limit}
            """)
    List<Map<String, Object>> selectL4NetworkTreeRows(
            @Param("period") String period, @Param("depth") int depth, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM nx_user u WHERE u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0")
    long countUsers();

    @Select("SELECT COUNT(*) FROM nx_user u WHERE u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0 "
            + "AND u.created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countUsersSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_user u WHERE u.is_deleted = 0 AND COALESCE(u.sandbox,0)=0 "
            + "AND u.status = #{status}")
    long countUsersByStatus(@Param("status") String status);

    @Select("SELECT COUNT(*) FROM nx_user_profile p "
            + "JOIN nx_user u ON u.id=p.user_id AND COALESCE(u.sandbox,0)=0 "
            + "WHERE p.is_deleted = 0 AND u.is_deleted = 0")
    long countUserProfiles();

    @Select("SELECT COUNT(*) FROM nx_order WHERE is_deleted = 0")
    long countOrders();

    @Select("SELECT COUNT(*) FROM nx_order WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countOrdersSince(@Param("days") int days);

    // B-2: nx_order is the single order source (20260721_e4_order_state_machine.sql); the legacy
    // nx_admin_device_order and nx_device tables have no DDL in the startup chain and are no longer read.
    @Select("SELECT COUNT(*) FROM nx_admin_device_sku WHERE is_deleted = 0")
    long countDeviceCatalogItems();

    @Select("SELECT COUNT(*) FROM nx_user_device d "
            + "JOIN nx_user u ON u.id=d.user_id AND COALESCE(u.sandbox,0)=0 "
            + "WHERE d.is_deleted = 0 AND u.is_deleted = 0")
    long countUserDevices();

    @Select("SELECT COUNT(*) FROM nx_user_device d "
            + "JOIN nx_user u ON u.id=d.user_id AND COALESCE(u.sandbox,0)=0 "
            + "WHERE d.is_deleted = 0 AND u.is_deleted = 0 "
            + "AND d.status IN ('ONLINE','BUSY','ACTIVE','RUNNING')")
    long countActiveUserDevices();

    @Select("SELECT COUNT(*) FROM nx_visible_compute_task t JOIN nx_user u ON u.id=t.user_id AND COALESCE(u.sandbox,0)=0 "
            + "WHERE t.is_deleted = 0 AND t.source_environment = 'PRODUCTION'")
    long countComputeTasks();

    @Select("SELECT COUNT(*) FROM nx_visible_compute_task t JOIN nx_user u ON u.id=t.user_id AND COALESCE(u.sandbox,0)=0 "
            + "WHERE t.is_deleted = 0 AND t.status = 'COMPLETED' AND t.source_environment = 'PRODUCTION'")
    long countCompletedComputeTasks();

    @Select("SELECT COUNT(*) FROM nx_admin_device_task WHERE is_deleted = 0")
    long countDeviceTaskCatalogItems();

    @Select("SELECT COUNT(*) FROM nx_team_member WHERE is_deleted = 0")
    long countTeamRelationships();

    @Select("SELECT COUNT(*) FROM nx_commission_event WHERE is_deleted = 0")
    long countCommissionEvents();

    @Select("SELECT COUNT(*) FROM nx_admin_phase_config WHERE is_deleted = 0 AND status = 'active'")
    long countConfiguredPhases();

    @Select("SELECT COUNT(*) FROM nx_tradein_application WHERE is_deleted = 0")
    long countTradeinApplications();

    @Select("SELECT COUNT(*) FROM nx_tradein_application WHERE is_deleted = 0 AND UPPER(status) = 'COMPLETED'")
    long countCompletedTradeins();

    @Select("SELECT COUNT(*) FROM nx_withdrawal_order WHERE is_deleted = 0")
    long countWithdrawals();

    @Select("SELECT COUNT(*) FROM nx_withdrawal_order WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countWithdrawalsSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_withdrawal_order WHERE is_deleted = 0 AND status = #{status}")
    long countWithdrawalsByStatus(@Param("status") String status);

    @Select("SELECT COUNT(*) FROM nx_exchange_order WHERE is_deleted = 0")
    long countExchanges();

    @Select("SELECT COUNT(*) FROM nx_exchange_order WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countExchangesSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_staking_position WHERE is_deleted = 0")
    long countStakingPositions();

    @Select("SELECT COUNT(*) FROM nx_visible_wallet_ledger WHERE is_deleted = 0")
    long countWalletLedgers();

    @Select("SELECT COUNT(*) FROM nx_visible_wallet_ledger WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countWalletLedgersSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_wallet_bill WHERE deleted = 0")
    long countWalletBills();

    @Select("SELECT COUNT(*) FROM nx_support_ticket WHERE is_deleted = 0")
    long countSupportTickets();

    @Select("SELECT COUNT(*) FROM nx_support_ticket WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countSupportTicketsSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_support_ticket WHERE is_deleted = 0 AND status = #{status}")
    long countSupportTicketsByStatus(@Param("status") String status);

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted = 0")
    long countConversations();

    @Select("SELECT COUNT(*) FROM nx_conversation WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countConversationsSince(@Param("days") int days);

    @Select("SELECT COUNT(*) FROM nx_audit_log WHERE is_deleted = 0")
    long countAuditLogs();

    @Select("SELECT COUNT(*) FROM nx_audit_log WHERE is_deleted = 0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    long countAuditLogsSince(@Param("days") int days);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND is_deleted = 0
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
             <if test='type != null and type != ""'>AND report_type = #{type}</if>
             <if test='statuses != null and statuses.size() > 0'>
               AND status IN
               <foreach collection='statuses' item='status' open='(' separator=',' close=')'>
                 #{status}
               </foreach>
             </if>
            </script>
            """)
    long countReports(@Param("type") String type, @Param("statuses") List<String> statuses);

    @Select("""
            <script>
            SELECT report_id AS reportId,
                   report_name AS name,
                   report_type AS type,
                   cycle,
                   file_format AS format,
                   scope_text AS scope,
                   field_text AS fields,
                   row_count AS rowCount,
                   contains_pii AS containsPii,
                   masking_policy AS maskingPolicy,
                   status,
                   note,
                   last_action AS lastAction,
                   last_action_at AS lastActionAt,
                   reason,
                   """ + SNAPSHOT_REGISTERED + """
                   AS snapshotAvailable,
                   created_at AS requestedAt
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND is_deleted = 0
               AND UPPER(report_type) IN ('KPI_SERIES', 'FUNNEL_COHORT', 'FINANCE_AGG', 'OPERATIONS_AGG', 'NETWORK_TREE', 'REGULATORY', 'CLIENT_DOWNLOADS')
             <if test='type != null and type != ""'>AND report_type = #{type}</if>
             <if test='statuses != null and statuses.size() > 0'>
               AND status IN
               <foreach collection='statuses' item='status' open='(' separator=',' close=')'>
                 #{status}
               </foreach>
             </if>
             ORDER BY FIELD(status, 'PENDING_SPLIT_CONFIRM', 'PENDING_CONFIRM', 'GENERATING', 'READY', 'EXPIRED', 'FAILED'),
                      updated_at DESC, id DESC
             LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<BiReportView> reports(@Param("type") String type, @Param("statuses") List<String> statuses,
                                @Param("pageSize") int pageSize, @Param("offset") int offset);

    @Select("""
            SELECT report_id AS reportId,
                   report_name AS name,
                   report_type AS type,
                   cycle,
                   file_format AS format,
                   scope_text AS scope,
                   field_text AS fields,
                   status,
                   row_count AS rowCount,
                   contains_pii AS containsPii,
                   masking_policy AS maskingPolicy
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND is_deleted = 0
               AND UPPER(report_type) IN ('REGULATORY', 'REGULATORY_TEMPLATE', 'REGULATORY_EXPORT')
             ORDER BY updated_at DESC, id DESC
            """)
    List<Map<String, Object>> regulatoryTemplates();

    @Select("""
            SELECT report_id AS reportId,
                   report_name AS name,
                   report_type AS type,
                   cycle,
                   file_format AS format,
                   scope_text AS scope,
                   field_text AS fields,
                   row_count AS rowCount,
                   contains_pii AS containsPii,
                   masking_policy AS maskingPolicy,
                   status,
                   note,
                   last_action AS lastAction,
                   last_action_at AS lastActionAt,
                   reason,
                   """ + SNAPSHOT_REGISTERED + """
                   AS snapshotAvailable,
                   created_at AS requestedAt
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5'
               AND report_id = #{reportId}
               AND is_deleted = 0
             LIMIT 1
            """)
    BiReportView findReport(@Param("reportId") String reportId);

    record PendingConfirmation(long id, String reportId) {}

    @Select("""
            SELECT id, report_id AS reportId
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5' AND status = #{status} AND id > #{afterId} AND is_deleted = 0
             ORDER BY id LIMIT #{limit}
            """)
    List<PendingConfirmation> pendingConfirmations(@Param("status") String status,
                                                    @Param("afterId") long afterId, @Param("limit") int limit);

    @Update("""
            UPDATE nx_admin_fourth_batch_report
               SET status = #{nextStatus}, last_action = #{action}, last_action_at = NOW(),
                   reason = COALESCE(#{failureReason}, reason)
             WHERE id = #{id} AND module_code = 'L5' AND status = #{expectedStatus} AND is_deleted = 0
            """)
    int retirePendingConfirmation(@Param("id") long id, @Param("expectedStatus") String expectedStatus,
                                  @Param("nextStatus") String nextStatus, @Param("action") String action,
                                  @Param("failureReason") String failureReason);

    record NetworkTreeNoteCandidate(long id, String reportId, boolean needsReplacement) {}

    @Select("""
            SELECT id, report_id AS reportId,
                   CASE WHEN report_type = 'NETWORK_TREE' AND is_deleted = 0 AND note = #{oldNote}
                        THEN TRUE ELSE FALSE END AS needsReplacement
              FROM nx_admin_fourth_batch_report
             WHERE module_code = 'L5' AND report_id > #{afterReportId}
             ORDER BY report_id LIMIT #{limit}
            """)
    List<NetworkTreeNoteCandidate> networkTreeNoteCandidates(@Param("afterReportId") String afterReportId,
                                                            @Param("oldNote") String oldNote, @Param("limit") int limit);

    @Update("""
            <script>
            UPDATE nx_admin_fourth_batch_report SET note = #{replacement}, updated_at = updated_at
             WHERE id IN
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
               AND module_code = 'L5' AND report_type = 'NETWORK_TREE' AND is_deleted = 0 AND note = #{oldNote}
            </script>
            """)
    void replaceRetiredNetworkTreeNotes(@Param("ids") List<Long> ids, @Param("oldNote") String oldNote,
                                        @Param("replacement") String replacement);

    @Update("""
            UPDATE nx_admin_fourth_batch_report
               SET status = #{nextStatus},
                   last_action = #{action},
                   last_action_at = NOW(),
                   reason = #{reason},
                   updated_at = NOW()
             WHERE module_code = 'L5' AND report_id = #{reportId} AND status = #{expectedStatus} AND is_deleted = 0
            """)
    int updateActionIfStatus(@Param("reportId") String reportId, @Param("action") String action,
                             @Param("expectedStatus") String expectedStatus,
                             @Param("nextStatus") String nextStatus, @Param("reason") String reason);

    @Select("""
            SELECT id,
                   view_name AS name,
                   cohort,
                   phase,
                   ref_code AS ref,
                   granularity,
                   comparison,
                   updated_at AS updatedAt
              FROM nx_admin_funnel_view
             WHERE admin_id = #{adminId} AND view_name = #{name} AND is_deleted = 0
             LIMIT 1
            """)
    Map<String, Object> findB3View(@Param("adminId") long adminId, @Param("name") String name);

    @Select("""
            SELECT view_name AS name,
                   cohort,
                   phase,
                   ref_code AS ref,
                   granularity,
                   comparison,
                   updated_at AS updatedAt
              FROM nx_admin_funnel_view
             WHERE admin_id = #{adminId} AND is_deleted = 0
             ORDER BY updated_at DESC, id DESC
             LIMIT 20
            """)
    List<Map<String, Object>> selectB3Views(@Param("adminId") long adminId);

    @Insert("""
            INSERT INTO nx_admin_funnel_view(
              admin_id, view_name, cohort, phase, ref_code, granularity, comparison,
              created_at, updated_at, is_deleted
            ) VALUES (
              #{adminId}, #{name}, #{cohort}, #{phase}, #{ref}, #{granularity}, #{comparison},
              NOW(), NOW(), 0
            )
            """)
    int insertB3View(
            @Param("adminId") long adminId,
            @Param("name") String name,
            @Param("cohort") String cohort,
            @Param("phase") String phase,
            @Param("ref") String ref,
            @Param("granularity") String granularity,
            @Param("comparison") String comparison);

    record ReportSeed(
            String moduleCode,
            String reportId,
            String reportName,
            String reportType,
            String cycle,
            String fileFormat,
            String scopeText,
            String fieldText,
            Long rowCount,
            Boolean containsPii,
            String maskingPolicy,
            String status,
            String note) {
    }

}
