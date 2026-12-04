-- Existing withdrawal rows and new applications begin with their first payout attempt.
SET @b235_attempt_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_withdrawal_order' AND COLUMN_NAME='d5_payout_attempt_no'),
  'SELECT 1', 'ALTER TABLE nx_withdrawal_order ADD COLUMN d5_payout_attempt_no INT NOT NULL DEFAULT 1');
PREPARE b235_attempt_stmt FROM @b235_attempt_ddl;
EXECUTE b235_attempt_stmt;
DEALLOCATE PREPARE b235_attempt_stmt;
