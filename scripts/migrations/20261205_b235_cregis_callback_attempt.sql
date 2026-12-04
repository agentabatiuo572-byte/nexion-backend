-- New verified receipts retain the immutable Cregis request identity used for verification.
SET @b235_callback_attempt_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_withdrawal_payout_callback_inbox' AND COLUMN_NAME='payout_attempt_no'),
  'SELECT 1', 'ALTER TABLE nx_withdrawal_payout_callback_inbox ADD COLUMN payout_attempt_no INT NULL');
PREPARE b235_callback_attempt_stmt FROM @b235_callback_attempt_ddl;
EXECUTE b235_callback_attempt_stmt;
DEALLOCATE PREPARE b235_callback_attempt_stmt;

SET @b235_callback_key_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_withdrawal_payout_callback_inbox' AND COLUMN_NAME='provider_request_key'),
  'SELECT 1', 'ALTER TABLE nx_withdrawal_payout_callback_inbox ADD COLUMN provider_request_key VARCHAR(128) COLLATE utf8mb4_0900_bin NULL');
PREPARE b235_callback_key_stmt FROM @b235_callback_key_ddl;
EXECUTE b235_callback_key_stmt;
DEALLOCATE PREPARE b235_callback_key_stmt;

-- The registry provides a unique attempt for each independently established CID within a withdrawal.
UPDATE nx_withdrawal_payout_callback_inbox i
  JOIN nx_withdrawal_cregis_attempt a ON a.withdrawal_no=i.withdrawal_no AND a.provider_cid=i.provider_cid
   SET i.payout_attempt_no=a.payout_attempt_no,i.provider_request_key=a.provider_request_key
 WHERE i.payout_attempt_no IS NULL AND i.provider_request_key IS NULL;
