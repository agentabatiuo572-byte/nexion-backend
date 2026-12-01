SET @b170_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema = DATABASE() AND table_name = 'nx_disclosure_draft' AND column_name = 'published_at'
), 'SELECT 1', 'ALTER TABLE nx_disclosure_draft ADD COLUMN published_at DATETIME NULL');
PREPARE b170_stmt FROM @b170_ddl;
EXECUTE b170_stmt;
DEALLOCATE PREPARE b170_stmt;

-- The provisioning migration inserted v1 already published, then updated its hash.
-- Otherwise prefer a publication receipt. Current versions normally retain the
-- transition time, except for the old SBV and demo scripts which refreshed updated_at.
UPDATE nx_disclosure_draft d
LEFT JOIN (
    SELECT resource_id, MIN(published_at) AS published_at
      FROM (
          SELECT CAST(resource_id AS BINARY) AS resource_id, created_at AS published_at
            FROM nx_audit_log
           WHERE action = 'I5_DISCLOSURE_PUBLISHED' AND resource_type = 'DISCLOSURE_VERSION'
             AND result = 'SUCCESS' AND is_deleted = 0
          UNION ALL
          SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(cold_payload, '$.resourceId')) AS BINARY), original_created_at
            FROM nx_audit_log_archive
           WHERE JSON_UNQUOTE(JSON_EXTRACT(cold_payload, '$.action')) = 'I5_DISCLOSURE_PUBLISHED'
             AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload, '$.resourceType')) = 'DISCLOSURE_VERSION'
             AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload, '$.result')) = 'SUCCESS'
      ) receipts
     GROUP BY resource_id
) receipt ON receipt.resource_id = CAST(CONCAT(d.jurisdiction_code, ':', d.version_label) AS BINARY)
   SET d.published_at = CASE
       WHEN d.last_operator = 'migration:i5-published-provisioning' THEN d.created_at
       WHEN receipt.published_at IS NOT NULL THEN receipt.published_at
       ELSE d.updated_at
   END,
       d.updated_at = d.updated_at
 WHERE d.is_deleted = 0 AND d.published_at IS NULL
   AND d.status IN ('PUBLISHED', 'SUPERSEDED')
   AND (receipt.published_at IS NOT NULL OR d.last_operator = 'migration:i5-published-provisioning'
        OR (d.status = 'PUBLISHED' AND COALESCE(d.last_operator, '') NOT IN ('migration:g7-i5-vietnam', 'fixture:i5-demo')));
