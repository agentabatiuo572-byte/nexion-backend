-- Reverse lookup starts at the address, then checks network, visibility and exact case.
SET @sql = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_user_payout_address' AND INDEX_NAME='idx_payout_address_lookup'), 'SELECT 1',
  'ALTER TABLE nx_user_payout_address ADD INDEX idx_payout_address_lookup (address), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_user_payout_address_history' AND INDEX_NAME='idx_payout_previous_address'),
  'SELECT 1', 'ALTER TABLE nx_user_payout_address_history ADD INDEX idx_payout_previous_address (previous_address), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_user_payout_address_history' AND INDEX_NAME='idx_payout_new_address'),
  'SELECT 1', 'ALTER TABLE nx_user_payout_address_history ADD INDEX idx_payout_new_address (new_address), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_withdrawal_order' AND INDEX_NAME='idx_withdrawal_target_address'),
  'SELECT 1', 'ALTER TABLE nx_withdrawal_order ADD INDEX idx_withdrawal_target_address (target_address), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
