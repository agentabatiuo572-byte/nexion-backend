package ffdd.opsconsole.platform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.platform.infrastructure.AuditOperationTicketEntity;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface AuditOperationTicketMapper extends BaseMapper<AuditOperationTicketEntity> {
    String PENDING_RETIRED_BI_APPROVAL = """
            status = 'pending' AND is_deleted = 0
              AND CASE WHEN JSON_VALID(command_json) THEN
                    UPPER(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.domain'))) = 'L'
                    AND LOWER(TRIM(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.op')))) = 'l5_task_approve'
                  ELSE FALSE END
            """;

    @Update("""
            CREATE TABLE IF NOT EXISTS nx_audit_operation_ticket (
              id BIGINT AUTO_INCREMENT PRIMARY KEY,
              operation_id VARCHAR(64) NOT NULL,
              action VARCHAR(160) NOT NULL,
              object_text VARCHAR(255) NOT NULL,
              before_value VARCHAR(128) NOT NULL,
              after_value VARCHAR(128) NOT NULL,
              operator_name VARCHAR(128) NOT NULL,
              operator_role VARCHAR(80) NOT NULL,
              operation_type VARCHAR(32) NOT NULL,
              amplifies TINYINT NOT NULL DEFAULT 0,
              sos TINYINT NOT NULL DEFAULT 0,
              time_label VARCHAR(32) NOT NULL,
              mine TINYINT NOT NULL DEFAULT 0,
              role_gate VARCHAR(255) NOT NULL,
              reason VARCHAR(512) NOT NULL,
              status VARCHAR(32) NOT NULL DEFAULT 'pending',
              decision_reason VARCHAR(512) NULL,
              decided_at DATETIME NULL,
              command_json MEDIUMTEXT NULL COMMENT '结构化回放指令 {domain,op,params}',
              source_domain VARCHAR(8) NOT NULL DEFAULT 'A',
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
              is_deleted TINYINT NOT NULL DEFAULT 0,
              UNIQUE KEY uk_audit_operation_ticket_no (operation_id),
              KEY idx_audit_operation_ticket_status (status, created_at),
              KEY idx_audit_operation_ticket_type (operation_type, status),
              KEY idx_audit_operation_ticket_domain (source_domain, status, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """)
    void createTicketTable();

    @Select("""
            SELECT *
            FROM nx_audit_operation_ticket
            WHERE operation_id = #{operationId}
              AND is_deleted = 0
            LIMIT 1
            """)
    AuditOperationTicketEntity selectActiveByOperationId(@Param("operationId") String operationId);

    record RetiredBiApprovalTicket(long id, String operationId) {}

    @Select("SELECT id, operation_id AS operationId FROM nx_audit_operation_ticket WHERE id > #{afterId} AND "
            + PENDING_RETIRED_BI_APPROVAL + " ORDER BY id LIMIT #{limit}")
    List<RetiredBiApprovalTicket> pendingRetiredBiApprovals(@Param("afterId") long afterId, @Param("limit") int limit);

    @Update("""
            UPDATE nx_audit_operation_ticket
               SET status = 'rejected', decision_reason = #{reason}, decided_at = NOW()
             WHERE id = #{id} AND
            """ + PENDING_RETIRED_BI_APPROVAL)
    int rejectRetiredBiApproval(@Param("id") long id, @Param("reason") String reason);

    // A2 marks the ticket approved only after the listing command succeeds.
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM nx_audit_operation_ticket
                 WHERE status = 'approved'
                   AND decided_at IS NOT NULL AND is_deleted = 0
                   AND CASE WHEN JSON_VALID(command_json) THEN
                       JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.domain')) = 'E'
                       AND CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.op')) = 'e1_sku_create'
                           AND JSON_CONTAINS_PATH(command_json, 'one', '$.skuReview.createRequestId') THEN
                             JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.resultSkuId')) = #{skuId}
                             AND JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.resultSkuStatus')) = 'on'
                           ELSE object_text = #{skuId}
                             AND JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.op')) IN ('e1_sku_create', 'e1_sku_update', 'e1_sku_status')
                             AND LOWER(TRIM(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.params.status')))) = 'on'
                       END
                   END
            )
            """)
    boolean hasApprovedSkuListing(@Param("skuId") String skuId);

    /** Canonical A1 pending proposals; source_domain is normalized to A, so command_json is the discriminator. */
    @Select("""
            SELECT COUNT(*)
              FROM nx_audit_operation_ticket
             WHERE is_deleted = 0
               AND status = 'pending'
               AND command_json IS NOT NULL
               AND JSON_VALID(command_json)
               AND UPPER(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.domain'))) = 'A'
               AND LOWER(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.op'))) IN (
                   'a1_account_create',
                   'a1_account_update_profile',
                   'a1_account_change_role',
                   'a1_account_status_update',
                   'a1_account_reset_2fa',
                   'a1_account_force_logout',
                   'a1_security_baseline_update'
               )
            """)
    int countPendingA1Commands();

    @Select("""
            <script>
            WITH pending_commands AS (
                SELECT created_at, CASE WHEN JSON_VALID(command_json) THEN command_json END AS payload
                  FROM nx_audit_operation_ticket
                 WHERE status = 'pending' AND is_deleted = 0
            ), v8_promotions AS (
                SELECT TRIM(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.params.userId'))) AS userId, created_at
                  FROM pending_commands
                 WHERE BINARY JSON_UNQUOTE(JSON_EXTRACT(payload, '$.domain')) = 'F'
                   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(payload, '$.op')) = 'f_vrank_override'
                   AND UPPER(TRIM(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.params.targetV')))) = 'V8'
                   AND LOWER(TRIM(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.params.direction')))) = 'promote'
            )
            SELECT userId, MIN(created_at) AS createdAt FROM v8_promotions
             WHERE userId IN
             <foreach collection="userIds" item="userId" open="(" separator="," close=")">#{userId}</foreach>
             GROUP BY userId
            </script>
            """)
    List<PendingV8Promotion> findPendingV8Promotions(@Param("userIds") Collection<String> userIds);

    record PendingV8Promotion(String userId, LocalDateTime createdAt) {}

    /** Serializes terminal decisions and clears pre-lock reads before rechecking authorization. */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT *
            FROM nx_audit_operation_ticket
            WHERE operation_id = #{operationId}
              AND is_deleted = 0
            LIMIT 1
            FOR UPDATE
            """)
    AuditOperationTicketEntity selectActiveByOperationIdForUpdate(@Param("operationId") String operationId);

    /** A negative maker ID signals conflicting authenticated origins across the hot and cold audit. */
    @Select("""
            <script>
            SELECT operationId, IF(MIN(actorId)=MAX(actorId), MIN(actorId), -1) AS makerId
              FROM (
                SELECT resource_id AS operationId, actor_id AS actorId
                  FROM nx_audit_log
                 WHERE is_deleted=0 AND resource_type='A2_OPERATION' AND result='SUCCESS'
                   AND actor_type='ADMIN' AND actor_id &gt; 0
                   AND action IN ('A2_OPERATION_PROPOSED','A2_OPERATION_EXECUTED')
                   AND resource_id IN
                   <foreach collection="operationIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                UNION ALL
                SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) AS operationId,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')) AS SIGNED) AS actorId
                  FROM nx_audit_log_archive
                 WHERE content_sha256 IS NOT NULL
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A2_OPERATION'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                   AND JSON_TYPE(JSON_EXTRACT(cold_payload,'$.actorId')) IN ('INTEGER','UNSIGNED INTEGER')
                   AND CAST(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorId')) AS SIGNED) &gt; 0
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action')) IN ('A2_OPERATION_PROPOSED','A2_OPERATION_EXECUTED')
                   AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN
                   <foreach collection="operationIds" item="id" open="(" separator="," close=")">#{id}</foreach>
              ) origins
             GROUP BY operationId
            </script>
            """)
    List<MakerAudit> selectMakerAudits(@Param("operationIds") Collection<String> operationIds);

    record MakerAudit(String operationId, Long makerId) {}
}
