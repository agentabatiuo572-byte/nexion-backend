SET @b284_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_cregis_reconcile_watermark' AND COLUMN_NAME='credit_audit_after_id'),
    'SELECT 1', 'ALTER TABLE nx_cregis_reconcile_watermark ADD COLUMN credit_audit_after_id BIGINT NOT NULL DEFAULT 0');
PREPARE b284_stmt FROM @b284_ddl;
EXECUTE b284_stmt;
DEALLOCATE PREPARE b284_stmt;
