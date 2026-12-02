-- Existing alerts retain their original evidence and NULL chain fields.
SET @b189_sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
                     AND TABLE_NAME='nx_cregis_risk_alert' AND COLUMN_NAME IN ('txid','address','network')) = 3,
  'SELECT 1',
  'ALTER TABLE nx_cregis_risk_alert ADD COLUMN txid VARCHAR(66) NULL, ADD COLUMN address VARCHAR(64) NULL, ADD COLUMN network VARCHAR(8) NULL');
PREPARE b189_stmt FROM @b189_sql;
EXECUTE b189_stmt;
DEALLOCATE PREPARE b189_stmt;
