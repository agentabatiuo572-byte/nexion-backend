-- The normalized key reserves an alias for enabled and disabled accounts only.
-- Keep only the start of the current login. No historical login -> account mapping.
SET @b320_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='nx_admin' AND column_name='username_since'
), 'SELECT 1', 'ALTER TABLE nx_admin ADD COLUMN username_since DATETIME(6) NULL');
PREPARE b320_stmt FROM @b320_ddl;
EXECUTE b320_stmt;
DEALLOCATE PREPARE b320_stmt;

UPDATE nx_admin a
JOIN (
    SELECT admin_id, MAX(changed_at) AS changed_at
      FROM (
        SELECT resource_id AS admin_id, created_at AS changed_at, detail_json AS details
          FROM nx_audit_log
         WHERE action='A1_OPERATOR_PROFILE_UPDATED' AND resource_type='A1_ADMIN_ACCOUNT'
           AND result='SUCCESS' AND is_deleted=0
        UNION ALL
        SELECT JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')), original_created_at,
               JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail'))
          FROM nx_audit_log_archive
         WHERE content_sha256 IS NOT NULL
           AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='A1_OPERATOR_PROFILE_UPDATED'
           AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='A1_ADMIN_ACCOUNT'
           AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.result'))='SUCCESS'
      ) changeset
     WHERE IF(JSON_VALID(details), JSON_EXTRACT(details,'$.fromUsername') <>
                                  JSON_EXTRACT(details,'$.toUsername'), FALSE)
     GROUP BY admin_id
) history ON history.admin_id=CAST(a.id AS CHAR)
SET a.username_since=history.changed_at, a.updated_at=a.updated_at
WHERE a.username_since IS NULL AND a.is_deleted=0;

SET @b320_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='nx_admin' AND column_name='alias'
), 'SELECT 1',
   'ALTER TABLE nx_admin ADD COLUMN `alias` VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL');
PREPARE b320_stmt FROM @b320_ddl;
EXECUTE b320_stmt;
DEALLOCATE PREPARE b320_stmt;

SET @b320_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='nx_admin' AND column_name='active_alias'
), 'SELECT 1',
   'ALTER TABLE nx_admin ADD COLUMN active_alias VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin
    GENERATED ALWAYS AS (IF(is_deleted = 0, LOWER(`alias`), NULL)) VIRTUAL');
PREPARE b320_stmt FROM @b320_ddl;
EXECUTE b320_stmt;
DEALLOCATE PREPARE b320_stmt;

SET @b320_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_admin' AND index_name='uk_admin_active_alias'
), 'SELECT 1',
   'ALTER TABLE nx_admin ADD UNIQUE KEY uk_admin_active_alias (active_alias)');
PREPARE b320_stmt FROM @b320_ddl;
EXECUTE b320_stmt;
DEALLOCATE PREPARE b320_stmt;
