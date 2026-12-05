SET @b252_sql = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
                        AND TABLE_NAME='nx_cregis_exception_refund' AND COLUMN_NAME='dispatch_hold_reasons'),
  'SELECT 1',
  'ALTER TABLE nx_cregis_exception_refund ADD COLUMN dispatch_hold_reasons VARCHAR(255) NULL');
PREPARE b252_stmt FROM @b252_sql;
EXECUTE b252_stmt;
DEALLOCATE PREPARE b252_stmt;
