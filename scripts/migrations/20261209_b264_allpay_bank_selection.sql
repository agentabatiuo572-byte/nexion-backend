SET @b264_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_payout_destination' AND COLUMN_NAME='bank_code'),
    'SELECT 1', 'ALTER TABLE nx_robot_payout_destination ADD COLUMN bank_code VARCHAR(16) NOT NULL DEFAULT ''''');
PREPARE b264_stmt FROM @b264_ddl;
EXECUTE b264_stmt;
DEALLOCATE PREPARE b264_stmt;

SET @b264_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_bank_quote' AND COLUMN_NAME='bank_code'),
    'SELECT 1', 'ALTER TABLE nx_robot_bank_quote ADD COLUMN bank_code VARCHAR(16) NOT NULL DEFAULT ''''');
PREPARE b264_stmt FROM @b264_ddl;
EXECUTE b264_stmt;
DEALLOCATE PREPARE b264_stmt;
