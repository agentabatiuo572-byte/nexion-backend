package ffdd.opsconsole.shared.audit.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditStatsBucket;
import ffdd.opsconsole.shared.audit.A2AuditAggregate;
import ffdd.opsconsole.shared.audit.infrastructure.AuditLogEntity;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface AuditLogMapper extends BaseMapper<AuditLogEntity> {
    // A later change's before-image records the prior label, including for seeded phases.
    // The phase row itself is evidence only if it had not changed since the receipt.
    @Select("""
            WITH later_phase_changes AS (
                SELECT resource_id, created_at,
                       COALESCE(detail_json->>'$.before.label', detail_json->>'$.phase.label') AS old_label,
                       COALESCE(detail_json->>'$.before.status', detail_json->>'$.phase.status') AS old_status,
                       ROW_NUMBER() OVER (PARTITION BY resource_id ORDER BY created_at, id) AS change_order
                  FROM nx_audit_log
                 WHERE resource_type = 'DEVICE_PHASE' AND result = 'SUCCESS' AND is_deleted = 0
                   AND action IN ('E1_PHASE_UPDATED', 'E1_PHASE_ARCHIVED')
                   AND created_at >= #{receiptTime}
            )
            SELECT CAST(id AS CHAR) FROM nx_admin_phase_config
             WHERE scope = 'E1' AND is_deleted = 0 AND status = 'active'
               AND updated_at <= #{receiptTime} AND BINARY label = BINARY #{label}
            UNION
            SELECT resource_id FROM later_phase_changes
             WHERE (change_order = 1 OR created_at = #{receiptTime})
               AND old_status = 'active' AND BINARY old_label = BINARY #{label}
            """)
    List<String> findE1PhaseIdsByHistoricalLabel(@Param("label") String label,
                                                @Param("receiptTime") LocalDateTime receiptTime);

    @Select("""
            SELECT EXISTS(
                SELECT 1 FROM nx_audit_log
                 WHERE resource_type='COMMISSION_EXPORT' AND resource_id=#{exportId}
                   AND action='F5_COMMISSION_CSV_EXPORTED' AND result='SUCCESS'
                   AND is_deleted=0 AND actor_type='ADMIN' AND actor_id=#{actorId}
                   AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.scope'))='F5_COMMISSION_EXPORT'
                   AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.recordId'))=CAST(#{recordId} AS CHAR)
            )
            """)
    boolean hasF5ExportAudit(@Param("recordId") long recordId, @Param("exportId") String exportId,
                             @Param("actorId") long actorId);

    @Select("""
            SELECT DISTINCT actor_id FROM nx_audit_log
             WHERE is_deleted=0 AND actor_type='ADMIN' AND result='SUCCESS'
               AND action='K4_SCORE_BATCH_RECOMPUTED'
               AND BINARY JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.recordId'))=CAST(#{recordId} AS CHAR)
               AND BINARY JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.scope'))=BINARY #{scope}
               AND BINARY JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.commandKey'))=BINARY #{key}
               AND BINARY JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$._adminCommand.requestHash'))=BINARY #{hash}
             LIMIT 2
            """)
    List<Long> findK4BatchRecomputeOwners(@Param("recordId") long recordId, @Param("scope") String scope,
                                           @Param("key") String key, @Param("hash") String hash);

    /** A truncated legacy audit may still carry the command identity injected by AuditLogService. */
    @Select("""
            WITH receipts AS (
              SELECT resource_id AS operationId, actor_username AS actorUsername,
                     CAST(detail_json AS CHAR CHARACTER SET utf8mb4) AS receiptDetail
                FROM nx_audit_log
               WHERE is_deleted=0 AND actor_type='ADMIN' AND actor_id=#{actorId}
                 AND (action=#{action} OR (#{action}='A2_OPERATION_PROPOSED' AND action='A2_OPERATION_PROPOSAL_REUSED'))
                 AND resource_type='A2_OPERATION' AND result='SUCCESS'
              UNION ALL
              SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS operationId,
                     NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')), 'null') AS actorUsername,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')) AS receiptDetail
                FROM nx_audit_log_archive
               WHERE content_sha256 IS NOT NULL
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId'))=CAST(#{actorId} AS CHAR)
                 AND (JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))=#{action}
                   OR (#{action}='A2_OPERATION_PROPOSED'
                     AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='A2_OPERATION_PROPOSAL_REUSED'))
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A2_OPERATION'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
            )
            SELECT operationId,
                   IF(COUNT(DISTINCT BINARY actorUsername)=1, MIN(actorUsername), NULL) AS actorUsername
              FROM receipts
             WHERE (#{operationId} IS NULL OR operationId=#{operationId})
               AND (BINARY JSON_UNQUOTE(JSON_EXTRACT(receiptDetail,'$.idempotencyKey'))=BINARY #{key}
                 OR (JSON_CONTAINS_PATH(receiptDetail,'one','$.idempotencyKey')=0
                 AND JSON_EXTRACT(receiptDetail,'$.truncated')=CAST('true' AS JSON)
                 AND BINARY JSON_UNQUOTE(JSON_EXTRACT(receiptDetail,'$._adminCommand.scope'))=BINARY 'A2_COMMAND'
                 AND JSON_TYPE(JSON_EXTRACT(receiptDetail,'$._adminCommand.commandKey'))='STRING'
                 AND BINARY JSON_UNQUOTE(JSON_EXTRACT(receiptDetail,'$._adminCommand.commandKey'))=BINARY #{key}
                 AND JSON_TYPE(JSON_EXTRACT(receiptDetail,'$._adminCommand.recordId')) IN ('INTEGER','UNSIGNED INTEGER')
                 AND JSON_EXTRACT(receiptDetail,'$._adminCommand.recordId') > 0
                 AND REGEXP_LIKE(JSON_UNQUOTE(JSON_EXTRACT(receiptDetail,'$._adminCommand.requestHash')),
                                 '^[0-9a-f]{64}$','c')))
             GROUP BY operationId
             LIMIT 2
            """)
    List<A2CommandAudit> findA2CommandAudits(@Param("actorId") long actorId, @Param("key") String key,
                                           @Param("action") String action, @Param("operationId") String operationId);

    record A2CommandAudit(String operationId, String actorUsername) {}

    @Select("""
            <script>
            SELECT reportId, IF(MIN(actorId)=MAX(actorId),MIN(actorId),-1) AS makerId
              FROM (
                SELECT resource_id AS reportId, actor_id AS actorId
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='BI_REPORT'
                   AND action='L_BI_REPORT_CREATE' AND result='SUCCESS' AND actor_type='ADMIN' AND actor_id &gt; 0
                   AND resource_id IN
                   <foreach collection="reportIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS reportId,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')) AS SIGNED) AS actorId
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='BI_REPORT'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='L_BI_REPORT_CREATE'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                   AND JSON_TYPE(JSON_EXTRACT(cold_payload,'$.actorId')) IN ('INTEGER','UNSIGNED INTEGER')
                   AND CAST(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')) AS SIGNED) &gt; 0
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                   <foreach collection="reportIds" item="id" open="(" separator="," close=")">#{id}</foreach>
              ) origins
             GROUP BY reportId
            </script>
            """)
    List<BiReportMaker> findBiReportMakers(@Param("reportIds") Collection<String> reportIds);

    record BiReportMaker(String reportId, Long makerId) {}

    @Select("SELECT GET_LOCK('nexion:a2:audit-retention',0)")
    Integer tryAcquireRetentionLock();

    @Select("SELECT RELEASE_LOCK('nexion:a2:audit-retention')")
    Integer releaseRetentionLock();

    @Select("""
            SELECT id
              FROM nx_audit_log
             WHERE is_deleted=0
               AND expire_at IS NOT NULL
               AND expire_at <= #{now}
               AND action NOT LIKE 'A2_AUDIT_RETENTION_%'
               AND NOT EXISTS (
                   SELECT 1 FROM nx_audit_log_archive archive
                    WHERE archive.original_audit_id=nx_audit_log.id)
             ORDER BY expire_at,id
             LIMIT #{limit}
             FOR UPDATE SKIP LOCKED
            """)
    List<Long> lockExpiredForArchive(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * 与 {@link #lockExpiredForArchive} 完全同口径的计数,只是不加锁、不取行。
     * 「立即清理」按钮在操作前必须能说清本次会动多少行,所以预览与执行必须共用同一组谓词;
     * 任何一边单独改条件都会让预览数字与真实删除量分叉。
     */
    @Select("""
            SELECT COUNT(*)
              FROM nx_audit_log
             WHERE is_deleted=0
               AND expire_at IS NOT NULL
               AND expire_at <= #{now}
               AND action NOT LIKE 'A2_AUDIT_RETENTION_%'
               AND NOT EXISTS (
                   SELECT 1 FROM nx_audit_log_archive archive
                    WHERE archive.original_audit_id=nx_audit_log.id)
            """)
    long countEligibleForArchive(@Param("now") LocalDateTime now);

    /** 同口径下最早的一条 expire_at:操作前展示「最早可清理日期」用。 */
    @Select("""
            SELECT MIN(expire_at)
              FROM nx_audit_log
             WHERE is_deleted=0
               AND expire_at IS NOT NULL
               AND expire_at <= #{now}
               AND action NOT LIKE 'A2_AUDIT_RETENTION_%'
               AND NOT EXISTS (
                   SELECT 1 FROM nx_audit_log_archive archive
                    WHERE archive.original_audit_id=nx_audit_log.id)
            """)
    LocalDateTime earliestEligibleExpireAt(@Param("now") LocalDateTime now);

    /** 已带 expire_at 但尚未到期:清理不会触及,用来证明「未满足保留期的数据无法被清理」。 */
    @Select("""
            SELECT COUNT(*)
              FROM nx_audit_log
             WHERE is_deleted=0
               AND expire_at IS NOT NULL
               AND expire_at > #{now}
               AND action NOT LIKE 'A2_AUDIT_RETENTION_%'
            """)
    long countNotYetExpired(@Param("now") LocalDateTime now);

    /** 政策上线前的历史行(无 expire_at):永远不参与归档。 */
    @Select("SELECT COUNT(*) FROM nx_audit_log WHERE is_deleted=0 AND expire_at IS NULL")
    long countLegacyWithoutExpireAt();

    @Insert("""
            INSERT IGNORE INTO nx_audit_log_archive
              (original_audit_id,retention_policy_months,expire_at,original_created_at,
               cold_payload,content_sha256,archived_at)
            SELECT id,retention_policy_months,expire_at,created_at,
                   JSON_OBJECT(
                     'id',id,'traceId',trace_id,'serviceName',service_name,'action',action,
                     'resourceType',resource_type,'resourceId',resource_id,'bizNo',biz_no,
                     'userId',user_id,'actorId',actor_id,'actorType',actor_type,
                     'actorUsername',actor_username,'clientIp',client_ip,'method',method,'path',path,
                     'result',result,'riskLevel',risk_level,'detail',detail_json,
                     'retentionPolicyMonths',retention_policy_months,'expireAt',expire_at,'createdAt',created_at),
                   SHA2(CAST(JSON_OBJECT(
                     'id',id,'traceId',trace_id,'serviceName',service_name,'action',action,
                     'resourceType',resource_type,'resourceId',resource_id,'bizNo',biz_no,
                     'userId',user_id,'actorId',actor_id,'actorType',actor_type,
                     'actorUsername',actor_username,'clientIp',client_ip,'method',method,'path',path,
                     'result',result,'riskLevel',risk_level,'detail',detail_json,
                     'retentionPolicyMonths',retention_policy_months,'expireAt',expire_at,'createdAt',created_at)
                     AS CHAR),256),NOW(3)
              FROM nx_audit_log
             WHERE id=#{id} AND is_deleted=0 AND expire_at IS NOT NULL
               AND action NOT LIKE 'A2_AUDIT_RETENTION_%'
            """)
    int insertArchiveFromHot(@Param("id") long id);

    @Delete("""
            DELETE hot FROM nx_audit_log hot
             JOIN nx_audit_log_archive archive ON archive.original_audit_id=hot.id
             WHERE hot.id=#{id} AND hot.expire_at IS NOT NULL
               AND hot.action NOT LIKE 'A2_AUDIT_RETENTION_%'
               AND archive.content_sha256 IS NOT NULL
            """)
    int deleteHotAfterArchive(@Param("id") long id);

    @Select("""
            SELECT COUNT(*)
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND action = #{action}
               AND resource_type = #{resourceType}
            """)
    long countByActionAndResourceType(@Param("action") String action,
                                      @Param("resourceType") String resourceType);

    /**
     * A2 history outcome projection: only an immutable successful terminal-outcome record
     * may identify an approver or executor. It intentionally uses exact action matching
     * rather than the fuzzy audit-center search predicate.
     */
    @Select("""
            <script>
            SELECT id,
                   action,
                   resource_id AS resourceId,
                   actor_type AS actorType,
                   actor_id AS actorId,
                   created_at AS createdAt,
                   actor_username AS actorUsername
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND resource_type = 'A2_OPERATION'
               AND result = 'SUCCESS'
               AND action IN ('A2_OPERATION_APPROVED', 'A2_OPERATION_REJECTED',
                              'A2_OPERATION_WITHDRAWN', 'A2_OPERATION_EXECUTED')
               AND resource_id IN
                 <foreach collection='operationIds' item='operationId' open='(' separator=',' close=')'>
                   #{operationId}
                 </foreach>
             UNION ALL
             SELECT original_audit_id, JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action')),
                    JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')), 'ADMIN',
                    CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')), 'null') AS SIGNED),
                    original_created_at, NULL
               FROM nx_audit_log_archive
              WHERE content_sha256 IS NOT NULL
                AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A2_OPERATION'
                AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action')) IN
                    ('A2_OPERATION_APPROVED','A2_OPERATION_REJECTED','A2_OPERATION_WITHDRAWN','A2_OPERATION_EXECUTED')
                AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                <foreach collection='operationIds' item='operationId' open='(' separator=',' close=')'>
                  #{operationId}
                </foreach>
             ORDER BY id DESC
            </script>
            """)
    List<AuditLogRecord> listSuccessfulA2OutcomeRecords(@Param("operationIds") Collection<String> operationIds);

    @Insert("""
            INSERT INTO nx_audit_log (
              trace_id, service_name, action, resource_type, resource_id, biz_no,
              user_id, actor_id, actor_type, actor_username, client_ip, method, path,
              result, risk_level, detail_json, created_at, is_deleted
              , retention_policy_months, expire_at
            ) VALUES (
              #{log.traceId}, #{log.serviceName}, #{log.action}, #{log.resourceType}, #{log.resourceId}, #{log.bizNo},
              #{log.userId}, #{log.actorId}, #{log.actorType}, #{log.actorUsername}, #{log.clientIp}, #{log.method}, #{log.path},
              #{log.result}, #{log.riskLevel}, #{log.detailJson}, NOW(), 0
              , #{log.retentionPolicyMonths}, #{log.expireAt}
            )
            """)
    int insertAuditLog(@Param("log") AuditLogWrite log);

    // Match the trusted subject on the log, never the actor text inside detail_json.
    String LOG_ADMIN = """
            SELECT 1 FROM nx_admin person
             WHERE person.is_deleted=0 AND CAST(nx_audit_log.actor_type AS BINARY)='ADMIN'
               AND CAST(COALESCE(nx_audit_log.actor_username,'') AS BINARY) NOT LIKE 'user:%'
               AND person.id=COALESCE(nx_audit_log.actor_id, (
                   SELECT legacy.id FROM nx_admin legacy
                    WHERE CAST(legacy.username AS BINARY)=CAST(nx_audit_log.actor_username AS BINARY)
                      AND legacy.created_at &lt;= nx_audit_log.created_at
                      AND (legacy.username_since IS NULL OR legacy.username_since &lt; nx_audit_log.created_at)
                      AND legacy.username NOT LIKE '%*%'
                      AND LOWER(legacy.username) NOT IN
                          ('system','system_migration','migration','scheduler','unassigned','anonymous','unknown')))
            """;
    String LOG_OPERATOR_FILTER = """
             <if test='logOperator != null and logOperator.adminId != null'>
               AND EXISTS (
            """ + LOG_ADMIN + """
                   AND person.id=#{logOperator.adminId})
             </if>
             <if test='logOperator != null and logOperator.keyword != null'>
               AND (actor_username LIKE CONCAT('%', #{logOperator.keyword}, '%') OR EXISTS (
            """ + LOG_ADMIN + """
                   AND (nx_audit_log.actor_id IS NOT NULL OR COALESCE(nx_audit_log.actor_username,'') NOT LIKE '%*%')
                   AND person.active_alias LIKE CONCAT('%',LOWER(#{logOperator.keyword}),'%')))
             </if>
            """;

    @Select("""
            <script>
            SELECT id,
                   trace_id AS traceId,
                   service_name AS serviceName,
                   action,
                   resource_type AS resourceType,
                   resource_id AS resourceId,
                   biz_no AS bizNo,
                   user_id AS userId,
                   actor_id AS actorId,
                   actor_type AS actorType,
                   actor_username AS actorUsername,
                   client_ip AS clientIp,
                   method,
                   path,
                   result,
                   risk_level AS riskLevel,
                   detail_json AS detailJson,
                   JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.schemaVersion')) AS schemaVersion,
                   created_at AS createdAt
              FROM nx_audit_log
             WHERE is_deleted = 0
             <if test='traceId != null and traceId != ""'>AND trace_id = #{traceId}</if>
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action LIKE CONCAT('%', #{action}, '%')</if>
             <if test='resourceType != null and resourceType != ""'>AND resource_type = #{resourceType}</if>
             <if test='resourceId != null and resourceId != ""'>AND resource_id = #{resourceId}</if>
             <if test='bizNo != null and bizNo != ""'>AND biz_no = #{bizNo}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
            """ + LOG_OPERATOR_FILTER + """
             <if test='operatorExact != null and operatorExact != ""'>AND actor_username = #{operatorExact}</if>
             <if test='object != null and object != ""'>
               AND (resource_type LIKE CONCAT('%', #{object}, '%')
                 OR resource_id LIKE CONCAT('%', #{object}, '%')
                 OR biz_no LIKE CONCAT('%', #{object}, '%')
                 OR ((action IS NULL OR action!='SUPPORT_ASSIGNMENT_CHANGED'
                       OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.sponsorChange')),'false')!='true')
                    AND detail_json LIKE CONCAT('%', #{object}, '%')))
             </if>
             <if test='startTime != null'>AND created_at &gt;= #{startTime}</if>
             <if test='endTime != null'>AND created_at &lt;= #{endTime}</if>
             <if test='domain != null and domain != ""'>AND (CASE
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
               WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
               WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
               ELSE 'A' END) = UPPER(#{domain})</if>
             <if test='allowedDomains != null'>
               AND (CASE
                 WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
                 WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
                 WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
                 WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
                 ELSE 'A' END) IN
                 (<foreach collection='allowedDomains' item='allowedDomain' separator=','>UPPER(#{allowedDomain})</foreach>)
             </if>
             ORDER BY id DESC
             LIMIT #{limit}
            </script>
            """)
    List<AuditLogRecord> list(@Param("traceId") String traceId,
                              @Param("serviceName") String serviceName,
                              @Param("action") String action,
                              @Param("resourceType") String resourceType,
                              @Param("resourceId") String resourceId,
                              @Param("bizNo") String bizNo,
                              @Param("userId") Long userId,
                              @Param("actorId") Long actorId,
                              @Param("result") String result,
                              @Param("riskLevel") String riskLevel,
                              @Param("domain") String domain,
                              @Param("logOperator") AuditLogQueryRequest.LogOperator logOperator,
                              @Param("operatorExact") String operatorExact,
                              @Param("object") String object,
                              @Param("startTime") LocalDateTime startTime,
                              @Param("endTime") LocalDateTime endTime,
                              @Param("allowedDomains") List<String> allowedDomains,
                              @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_audit_log
             WHERE is_deleted = 0
             <if test='q.traceId != null and q.traceId != ""'>AND trace_id = #{q.traceId}</if>
             <if test='q.serviceName != null and q.serviceName != ""'>AND service_name = #{q.serviceName}</if>
             <if test='q.action != null and q.action != ""'>AND action LIKE CONCAT('%', #{q.action}, '%')</if>
             <if test='q.resourceType != null and q.resourceType != ""'>AND resource_type = #{q.resourceType}</if>
             <if test='q.resourceId != null and q.resourceId != ""'>AND resource_id = #{q.resourceId}</if>
             <if test='q.bizNo != null and q.bizNo != ""'>AND biz_no = #{q.bizNo}</if>
             <if test='q.userId != null'>AND user_id = #{q.userId}</if>
             <if test='q.actorId != null'>AND actor_id = #{q.actorId}</if>
             <if test='q.result != null and q.result != ""'>AND result = #{q.result}</if>
             <if test='q.riskLevel != null and q.riskLevel != ""'>AND risk_level = #{q.riskLevel}</if>
             <bind name="logOperator" value="q.logOperator"/>
            """ + LOG_OPERATOR_FILTER + """
             <if test='q.operatorExact != null and q.operatorExact != ""'>AND actor_username = #{q.operatorExact}</if>
             <if test='q.object != null and q.object != ""'>
               AND (resource_type LIKE CONCAT('%', #{q.object}, '%') OR resource_id LIKE CONCAT('%', #{q.object}, '%')
                 OR biz_no LIKE CONCAT('%', #{q.object}, '%') OR ((action IS NULL OR action!='SUPPORT_ASSIGNMENT_CHANGED'
                       OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.sponsorChange')),'false')!='true')
                    AND detail_json LIKE CONCAT('%', #{q.object}, '%')))
             </if>
             <if test='q.startTime != null'>AND created_at &gt;= #{q.startTime}</if>
             <if test='q.endTime != null'>AND created_at &lt;= #{q.endTime}</if>
             <if test='q.domain != null and q.domain != ""'>AND (CASE
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
               WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
               WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
               ELSE 'A' END) = UPPER(#{q.domain})</if>
             <if test='q.allowedDomains != null'>
               AND (CASE
                 WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
                 WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
                 WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
                 WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
                 WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
                 ELSE 'A' END) IN
                 (<foreach collection='q.allowedDomains' item='d' separator=','>UPPER(#{d})</foreach>)
             </if>
            </script>
            """)
    long countFiltered(@Param("q") ffdd.opsconsole.shared.audit.AuditLogQueryRequest query);

    @Select("""
            <script>
            SELECT COALESCE(result,'UNKNOWN') result, COALESCE(risk_level,'UNKNOWN') riskLevel,
                   COALESCE(action,'UNKNOWN') action, COUNT(*) count
              FROM nx_audit_log WHERE is_deleted=0
             <if test='q.traceId != null and q.traceId != ""'>AND trace_id = #{q.traceId}</if>
             <if test='q.serviceName != null and q.serviceName != ""'>AND service_name = #{q.serviceName}</if>
             <if test='q.action != null and q.action != ""'>AND action LIKE CONCAT('%', #{q.action}, '%')</if>
             <if test='q.resourceType != null and q.resourceType != ""'>AND resource_type = #{q.resourceType}</if>
             <if test='q.resourceId != null and q.resourceId != ""'>AND resource_id = #{q.resourceId}</if>
             <if test='q.bizNo != null and q.bizNo != ""'>AND biz_no = #{q.bizNo}</if>
             <if test='q.userId != null'>AND user_id = #{q.userId}</if>
             <if test='q.actorId != null'>AND actor_id = #{q.actorId}</if>
             <if test='q.result != null and q.result != ""'>AND result = #{q.result}</if>
             <if test='q.riskLevel != null and q.riskLevel != ""'>AND risk_level = #{q.riskLevel}</if>
             <bind name="logOperator" value="q.logOperator"/>
            """ + LOG_OPERATOR_FILTER + """
             <if test='q.operatorExact != null and q.operatorExact != ""'>AND actor_username = #{q.operatorExact}</if>
             <if test='q.object != null and q.object != ""'>
               AND (resource_type LIKE CONCAT('%', #{q.object}, '%') OR resource_id LIKE CONCAT('%', #{q.object}, '%')
                 OR biz_no LIKE CONCAT('%', #{q.object}, '%') OR ((action IS NULL OR action!='SUPPORT_ASSIGNMENT_CHANGED'
                       OR COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.sponsorChange')),'false')!='true')
                    AND detail_json LIKE CONCAT('%', #{q.object}, '%')))
             </if>
             <if test='q.startTime != null'>AND created_at &gt;= #{q.startTime}</if>
             <if test='q.endTime != null'>AND created_at &lt;= #{q.endTime}</if>
             <if test='q.domain != null and q.domain != ""'>AND (CASE
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
               WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
               WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
               ELSE 'A' END) = UPPER(#{q.domain})</if>
             <if test='q.allowedDomains != null'>AND (CASE
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.sourceDomain'))), 1)
               WHEN UPPER(COALESCE(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain')), '')) REGEXP '^[A-M]([0-9]|_|$)' THEN LEFT(UPPER(JSON_UNQUOTE(JSON_EXTRACT(detail_json, '$.domain'))), 1)
               WHEN UPPER(COALESCE(action, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(action), 1)
               WHEN UPPER(COALESCE(resource_type, '')) REGEXP '^[A-M]([0-9]|_)' THEN LEFT(UPPER(resource_type), 1)
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'WITHDRAW|提现|账单' THEN 'D'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'USER|账户|余额' THEN 'C'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) LIKE '%PHASE%' THEN 'H'
               WHEN UPPER(CONCAT(COALESCE(action, ''), ' ', COALESCE(resource_type, ''))) REGEXP 'CONTENT|披露' THEN 'I'
               ELSE 'A' END) IN
               (<foreach collection='q.allowedDomains' item='d' separator=','>UPPER(#{d})</foreach>)</if>
             GROUP BY COALESCE(result,'UNKNOWN'), COALESCE(risk_level,'UNKNOWN'), COALESCE(action,'UNKNOWN')
            </script>
            """)
    List<A2AuditAggregate> aggregateFiltered(@Param("q") ffdd.opsconsole.shared.audit.AuditLogQueryRequest query);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
            </script>
            """)
    long countStats(@Param("startAt") LocalDateTime startAt,
                    @Param("endAt") LocalDateTime endAt,
                    @Param("serviceName") String serviceName,
                    @Param("action") String action,
                    @Param("riskLevel") String riskLevel,
                    @Param("result") String result,
                    @Param("userId") Long userId,
                    @Param("actorId") Long actorId);

    @Select("""
            <script>
            SELECT COALESCE(result, 'UNKNOWN') AS `key`, COUNT(*) AS count
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             GROUP BY COALESCE(result, 'UNKNOWN')
             ORDER BY count DESC, `key` ASC
             LIMIT #{limit}
            </script>
            """)
    List<AuditStatsBucket> groupByResult(@Param("startAt") LocalDateTime startAt,
                                         @Param("endAt") LocalDateTime endAt,
                                         @Param("serviceName") String serviceName,
                                         @Param("action") String action,
                                         @Param("riskLevel") String riskLevel,
                                         @Param("result") String result,
                                         @Param("userId") Long userId,
                                         @Param("actorId") Long actorId,
                                         @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COALESCE(risk_level, 'UNKNOWN') AS `key`, COUNT(*) AS count
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             GROUP BY COALESCE(risk_level, 'UNKNOWN')
             ORDER BY count DESC, `key` ASC
             LIMIT #{limit}
            </script>
            """)
    List<AuditStatsBucket> groupByRiskLevel(@Param("startAt") LocalDateTime startAt,
                                            @Param("endAt") LocalDateTime endAt,
                                            @Param("serviceName") String serviceName,
                                            @Param("action") String action,
                                            @Param("riskLevel") String riskLevel,
                                            @Param("result") String result,
                                            @Param("userId") Long userId,
                                            @Param("actorId") Long actorId,
                                            @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COALESCE(action, 'UNKNOWN') AS `key`, COUNT(*) AS count
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             GROUP BY COALESCE(action, 'UNKNOWN')
             ORDER BY count DESC, `key` ASC
             LIMIT #{limit}
            </script>
            """)
    List<AuditStatsBucket> topActions(@Param("startAt") LocalDateTime startAt,
                                      @Param("endAt") LocalDateTime endAt,
                                      @Param("serviceName") String serviceName,
                                      @Param("action") String action,
                                      @Param("riskLevel") String riskLevel,
                                      @Param("result") String result,
                                      @Param("userId") Long userId,
                                      @Param("actorId") Long actorId,
                                      @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COALESCE(service_name, 'UNKNOWN') AS `key`, COUNT(*) AS count
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             GROUP BY COALESCE(service_name, 'UNKNOWN')
             ORDER BY count DESC, `key` ASC
             LIMIT #{limit}
            </script>
            """)
    List<AuditStatsBucket> topServices(@Param("startAt") LocalDateTime startAt,
                                       @Param("endAt") LocalDateTime endAt,
                                       @Param("serviceName") String serviceName,
                                       @Param("action") String action,
                                       @Param("riskLevel") String riskLevel,
                                       @Param("result") String result,
                                       @Param("userId") Long userId,
                                       @Param("actorId") Long actorId,
                                       @Param("limit") int limit);

    @Select("""
            <script>
            SELECT CAST(user_id AS CHAR) AS `key`, COUNT(*) AS count
              FROM nx_audit_log
             WHERE is_deleted = 0
               AND user_id IS NOT NULL
               AND created_at &gt;= #{startAt}
               AND created_at &lt; #{endAt}
             <if test='serviceName != null and serviceName != ""'>AND service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND result = #{result}</if>
             <if test='userId != null'>AND user_id = #{userId}</if>
             <if test='actorId != null'>AND actor_id = #{actorId}</if>
             GROUP BY CAST(user_id AS CHAR)
             ORDER BY count DESC, `key` ASC
             LIMIT #{limit}
            </script>
            """)
    List<AuditStatsBucket> topUsers(@Param("startAt") LocalDateTime startAt,
                                    @Param("endAt") LocalDateTime endAt,
                                    @Param("serviceName") String serviceName,
                                    @Param("action") String action,
                                    @Param("riskLevel") String riskLevel,
                                    @Param("result") String result,
                                    @Param("userId") Long userId,
                                    @Param("actorId") Long actorId,
                                    @Param("limit") int limit);

    @Select("""
            <script>
            SELECT prefixes.prefix AS `key`,
                   COUNT(logs.id) AS count
              FROM (
                <foreach collection='prefixes' item='prefix' separator=' UNION ALL '>
                SELECT #{prefix} AS prefix
                </foreach>
              ) prefixes
              LEFT JOIN nx_audit_log logs
                ON logs.is_deleted = 0
               AND logs.created_at &gt;= #{startAt}
               AND logs.created_at &lt; #{endAt}
               AND (
                    UPPER(COALESCE(logs.action, '')) LIKE CONCAT(prefixes.prefix, '%')
                 OR UPPER(COALESCE(logs.resource_type, '')) LIKE CONCAT(prefixes.prefix, '%')
               )
             <if test='serviceName != null and serviceName != ""'>AND logs.service_name = #{serviceName}</if>
             <if test='action != null and action != ""'>AND logs.action = #{action}</if>
             <if test='riskLevel != null and riskLevel != ""'>AND logs.risk_level = #{riskLevel}</if>
             <if test='result != null and result != ""'>AND logs.result = #{result}</if>
             <if test='userId != null'>AND logs.user_id = #{userId}</if>
             <if test='actorId != null'>AND logs.actor_id = #{actorId}</if>
             GROUP BY prefixes.prefix
            </script>
            """)
    List<AuditStatsBucket> countActionsByPrefixes(@Param("startAt") LocalDateTime startAt,
                                                  @Param("endAt") LocalDateTime endAt,
                                                  @Param("serviceName") String serviceName,
                                                  @Param("action") String action,
                                                  @Param("riskLevel") String riskLevel,
                                                  @Param("result") String result,
                                                  @Param("userId") Long userId,
                                                  @Param("actorId") Long actorId,
                                                  @Param("prefixes") List<String> prefixes);

    record AuditLogWrite(
            String traceId,
            String serviceName,
            String action,
            String resourceType,
            String resourceId,
            String bizNo,
            Long userId,
            Long actorId,
            String actorType,
            String actorUsername,
            String clientIp,
            String method,
            String path,
            String result,
            String riskLevel,
            String detailJson,
            Integer retentionPolicyMonths,
            LocalDateTime expireAt) {
    }

    /** Latest actual F4 leadership-pool settlement audit; aggregate only, no per-rank snapshot exists. */
    @Select("""
            SELECT weekKey, poolAmountUsdt, totalVotes, settledUsers
              FROM (
                SELECT resource_id AS weekKey,
                       JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.poolAmountUsdt')) AS poolAmountUsdt,
                       JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.totalVotes')) AS totalVotes,
                       JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.settledUsers')) AS settledUsers,
                       id AS seq
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='LEADERSHIP_POOL_SETTLEMENT'
                   AND action='F4_LEADERSHIP_POOL_SETTLED' AND result='SUCCESS'
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS weekKey,
                       JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.poolAmountUsdt')) AS poolAmountUsdt,
                       JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.totalVotes')) AS totalVotes,
                       JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.settledUsers')) AS settledUsers,
                       original_audit_id AS seq
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='LEADERSHIP_POOL_SETTLEMENT'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='F4_LEADERSHIP_POOL_SETTLED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
              ) settlement_rows
             ORDER BY seq DESC
             LIMIT 1
            """)
    LeadershipPoolSettlementAudit findLatestLeadershipPoolSettlement();

    record LeadershipPoolSettlementAudit(String weekKey, String poolAmountUsdt,
                                         String totalVotes, String settledUsers) { }

    /** Per-settlement H8 audits, linked to their own trace; no raw command-key grouping. */
    @Select("""
            <script>
            SELECT settlementNo, traceId, actorUsername
              FROM (
                SELECT resource_id AS settlementNo, trace_id AS traceId, actor_username AS actorUsername
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='REFERRAL_REWARD'
                   AND action='REFERRAL_REWARD_SETTLED' AND result='SUCCESS'
                   AND resource_id IN
                   <foreach collection="settlementNos" item="no" open="(" separator="," close=")">#{no}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS settlementNo,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) AS traceId,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='REFERRAL_REWARD'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='REFERRAL_REWARD_SETTLED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                   <foreach collection="settlementNos" item="no" open="(" separator="," close=")">#{no}</foreach>
              ) h8_rows
            </script>
            """)
    List<H8SettlementAudit> findH8SettlementAuditsBySettlementNos(
            @Param("settlementNos") Collection<String> settlementNos);

    /** All per-settlement H8 audits for exact traces; count must match the batch audit settled count. */
    @Select("""
            <script>
            SELECT settlementNo, traceId, actorUsername
              FROM (
                SELECT resource_id AS settlementNo, trace_id AS traceId, actor_username AS actorUsername
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='REFERRAL_REWARD'
                   AND action='REFERRAL_REWARD_SETTLED' AND result='SUCCESS'
                   AND trace_id IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS settlementNo,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) AS traceId,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='REFERRAL_REWARD'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='REFERRAL_REWARD_SETTLED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
              ) h8_rows
            </script>
            """)
    List<H8SettlementAudit> findH8SettlementAuditsByTraces(
            @Param("traceIds") Collection<String> traceIds);

    /** Batch audit carries the settled count for the same audit correlation trace. */
    @Select("""
            <script>
            SELECT traceId, settled
              FROM (
                SELECT trace_id AS traceId,
                       JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.settled')) AS settled
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='REFERRAL_REWARD'
                   AND action IN ('REFERRAL_REWARD_SETTLEMENT_RUN','REFERRAL_REWARD_AUTO_SETTLEMENT_RUN')
                   AND result='SUCCESS'
                   AND resource_id='batch'
                   AND trace_id IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) AS traceId,
                       JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.settled')) AS settled
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='REFERRAL_REWARD'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))
                       IN ('REFERRAL_REWARD_SETTLEMENT_RUN','REFERRAL_REWARD_AUTO_SETTLEMENT_RUN')
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId'))='batch'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
              ) h8_rows
            </script>
            """)
    List<H8SettlementBatchAudit> findH8SettlementBatchAuditsByTraces(
            @Param("traceIds") Collection<String> traceIds);

    /** Approval rows only for the H8 settlement's own trace; no raw key join. */
    @Select("""
            <script>
            SELECT traceId, operationId, actorUsername
              FROM (
                SELECT trace_id AS traceId, resource_id AS operationId, actor_username AS actorUsername
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='A2_OPERATION'
                   AND action='A2_OPERATION_APPROVED' AND result='SUCCESS' AND actor_type='ADMIN'
                   AND trace_id IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) AS traceId,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS operationId,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A2_OPERATION'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='A2_OPERATION_APPROVED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.traceId')) IN
                   <foreach collection="traceIds" item="trace" open="(" separator="," close=")">#{trace}</foreach>
              ) h8_rows
            </script>
            """)
    List<H8A2Approval> findH8A2ApprovalsByTraces(@Param("traceIds") Collection<String> traceIds);

    /** Proposal actors by the approved operation id; keeps proposer separate from approver. */
    @Select("""
            <script>
            SELECT operationId, actorUsername, actorId, createdAt
              FROM (
                SELECT resource_id AS operationId, actor_username AS actorUsername,
                       actor_id AS actorId, created_at AS createdAt, id AS seq
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='A2_OPERATION'
                   AND action='A2_OPERATION_PROPOSED' AND result='SUCCESS' AND actor_type='ADMIN'
                   AND resource_id IN
                   <foreach collection="operationIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS operationId,
                       JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername,
                       CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')), 'null') AS SIGNED) AS actorId,
                       original_created_at AS createdAt,
                       original_audit_id AS seq
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A2_OPERATION'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='A2_OPERATION_PROPOSED'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                   <foreach collection="operationIds" item="id" open="(" separator="," close=")">#{id}</foreach>
              ) h8_rows
             ORDER BY seq DESC
            </script>
            """)
    List<A2SettlementProposal> findA2SettlementProposals(@Param("operationIds") Collection<String> operationIds);

    @Select("""
            <script>
            SELECT operation_id AS operationId, operator_name AS actorUsername,
                   CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(command_json,'$.params.makerAdminId')),'null') AS SIGNED) AS actorId,
                   created_at AS createdAt
              FROM nx_audit_operation_ticket
             WHERE is_deleted=0 AND operation_id IN
               <foreach collection="operationIds" item="id" open="(" separator="," close=")">#{id}</foreach>
               AND CASE WHEN JSON_VALID(command_json)
                     THEN JSON_UNQUOTE(JSON_EXTRACT(command_json,'$.op'))='f3_binary_settle' ELSE FALSE END
            </script>
            """)
    List<A2SettlementProposal> findF3SettlementMakers(@Param("operationIds") Collection<String> operationIds);

    @Select("""
            <script>
            SELECT settlementNo, actorType, actorUsername, actorId, detailJson, recordedAt FROM (
              SELECT resource_id AS settlementNo, actor_type AS actorType, actor_username AS actorUsername, actor_id AS actorId,
                     detail_json AS detailJson, DATE_FORMAT(created_at,'%Y-%m-%dT%H:%i:%s.%f') AS recordedAt, id AS seq
                FROM nx_audit_log
               WHERE is_deleted=0 AND resource_type='BINARY_SETTLEMENT'
                 AND action='F3_BINARY_SETTLED' AND result='SUCCESS' AND resource_id IN
                 <foreach collection="settlementNos" item="no" open="(" separator="," close=")">#{no}</foreach>
              UNION ALL
              SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS settlementNo,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType')) AS actorType,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername,
                     CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')), 'null') AS SIGNED) AS actorId,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')) AS detailJson,
                     DATE_FORMAT(original_created_at,'%Y-%m-%dT%H:%i:%s.%f') AS recordedAt, original_audit_id AS seq
                FROM nx_audit_log_archive
               WHERE content_sha256 IS NOT NULL
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='BINARY_SETTLEMENT'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='F3_BINARY_SETTLED'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                 <foreach collection="settlementNos" item="no" open="(" separator="," close=")">#{no}</foreach>
            ) f3_rows ORDER BY seq DESC
            </script>
            """)
    List<F3SettlementAudit> findF3SettlementAudits(@Param("settlementNos") Collection<String> settlementNos);

    @Select("""
            SELECT settlementNo, actorType, actorUsername, actorId, detailJson, recordedAt FROM (
              SELECT resource_id AS settlementNo, actor_type AS actorType, actor_username AS actorUsername, actor_id AS actorId,
                     detail_json AS detailJson, DATE_FORMAT(created_at,'%Y-%m-%dT%H:%i:%s.%f') AS recordedAt, id AS seq
                FROM nx_audit_log
               WHERE is_deleted=0 AND resource_type='BINARY_SETTLEMENT'
                 AND action='F3_BINARY_SETTLED' AND result='BLOCKED'
              UNION ALL
              SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS settlementNo,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType')) AS actorType,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorUsername')) AS actorUsername,
                     CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')), 'null') AS SIGNED) AS actorId,
                     JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')) AS detailJson,
                     DATE_FORMAT(original_created_at,'%Y-%m-%dT%H:%i:%s.%f') AS recordedAt, original_audit_id AS seq
                FROM nx_audit_log_archive
               WHERE content_sha256 IS NOT NULL
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='BINARY_SETTLEMENT'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='F3_BINARY_SETTLED'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='BLOCKED'
            ) f3_rows ORDER BY seq DESC LIMIT #{limit}
            """)
    List<F3SettlementAudit> findF3BlockedSettlementAttempts(@Param("limit") int limit);

    @Select("""
            <script>SELECT id AS userId,
                   CONCAT('U', LPAD(id, GREATEST(8, CHAR_LENGTH(CAST(id AS CHAR))), '0')) AS user
              FROM nx_user
             WHERE is_deleted = 0
               AND id IN
               <foreach collection="userIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<UserCode> findUserCodes(@Param("userIds") Collection<Long> userIds);

    record F3SettlementAudit(String settlementNo, String actorType, String actorUsername, Long actorId,
                             String detailJson, String recordedAt) { }
    record UserCode(Long userId, String user) { }

    record H8SettlementAudit(String settlementNo, String traceId, String actorUsername) { }
    record H8SettlementBatchAudit(String traceId, String settled) { }
    record H8A2Approval(String traceId, String operationId, String actorUsername) { }
    record A2SettlementProposal(String operationId, String actorUsername, Long actorId, LocalDateTime createdAt) { }
}
