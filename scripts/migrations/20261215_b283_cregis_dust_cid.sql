-- Eventless dust only. Do not infer CIDs from historical scans or change closure times.
SET @b283_ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_cregis_chain_observation'
      AND COLUMN_NAME IN ('dust_first_cid','dust_changed_cid','dust_cid_changed_at')) = 3,
    'SELECT 1', 'ALTER TABLE nx_cregis_chain_observation
        ADD COLUMN dust_first_cid BIGINT NULL,
        ADD COLUMN dust_changed_cid BIGINT NULL,
        ADD COLUMN dust_cid_changed_at DATETIME(3) NULL');
PREPARE b283_stmt FROM @b283_ddl;
EXECUTE b283_stmt;
DEALLOCATE PREPARE b283_stmt;
