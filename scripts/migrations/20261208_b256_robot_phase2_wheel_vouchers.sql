CREATE TABLE IF NOT EXISTS nx_robot_reward_voucher (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  voucher_id VARCHAR(80) NOT NULL,
  grant_id VARCHAR(64) NOT NULL,
  source_type VARCHAR(32) NOT NULL,
  source_ref VARCHAR(96) NOT NULL,
  grant_status VARCHAR(12) NOT NULL DEFAULT 'AVAILABLE',
  used_order_no VARCHAR(96) NULL,
  redeemed_amount_usdt DECIMAL(24,8) NULL,
  granted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_robot_reward_voucher_id(grant_id),
  UNIQUE KEY uk_robot_reward_voucher_source(user_id,voucher_id,source_type,source_ref),
  UNIQUE KEY uk_robot_reward_voucher_order(used_order_no),
  KEY idx_robot_reward_voucher_wallet(user_id,voucher_id,grant_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_wheel_spin (
  spin_no VARCHAR(64) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  event_id BIGINT NOT NULL,
  event_code VARCHAR(64) NOT NULL,
  spin_date DATE NOT NULL,
  source_type VARCHAR(12) NOT NULL,
  source_ref VARCHAR(96) NOT NULL,
  initial_tier_id BIGINT NOT NULL,
  initial_tier_name VARCHAR(128) NOT NULL,
  tier_id BIGINT NOT NULL,
  tier_name VARCHAR(128) NOT NULL,
  reward_type VARCHAR(12) NOT NULL,
  reward_name VARCHAR(160) NOT NULL,
  reward_amount DECIMAL(24,8) NOT NULL,
  downgrade_reason VARCHAR(64) NOT NULL,
  stamped_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_robot_wheel_source(user_id,event_id,source_type,source_ref),
  KEY idx_robot_wheel_history(user_id,event_code,stamped_at,spin_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @robot_voucher_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_robot_voucher' AND COLUMN_NAME='granted_at'),
  'SELECT 1','ALTER TABLE nx_robot_voucher ADD COLUMN granted_at DATETIME(6) NULL');
PREPARE robot_voucher_stmt FROM @robot_voucher_ddl;
EXECUTE robot_voucher_stmt;
DEALLOCATE PREPARE robot_voucher_stmt;

SET @robot_voucher_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_robot_purchase' AND COLUMN_NAME='voucher_grant_id'),
  'SELECT 1','ALTER TABLE nx_robot_purchase ADD COLUMN voucher_grant_id VARCHAR(64) NULL');
PREPARE robot_voucher_stmt FROM @robot_voucher_ddl;
EXECUTE robot_voucher_stmt;
DEALLOCATE PREPARE robot_voucher_stmt;

SET @robot_voucher_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_robot_purchase' AND COLUMN_NAME='voucher_source'),
  'SELECT 1','ALTER TABLE nx_robot_purchase ADD COLUMN voucher_source VARCHAR(32) NULL');
PREPARE robot_voucher_stmt FROM @robot_voucher_ddl;
EXECUTE robot_voucher_stmt;
DEALLOCATE PREPARE robot_voucher_stmt;

SET @robot_voucher_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_robot_purchase' AND COLUMN_NAME='voucher_id_snapshot'),
  'SELECT 1','ALTER TABLE nx_robot_purchase ADD COLUMN voucher_id_snapshot VARCHAR(80) NULL, ADD COLUMN voucher_discount_usdt DECIMAL(24,8) NULL');
PREPARE robot_voucher_stmt FROM @robot_voucher_ddl;
EXECUTE robot_voucher_stmt;
DEALLOCATE PREPARE robot_voucher_stmt;

UPDATE nx_robot_purchase p JOIN nx_robot_voucher v ON v.used_order_no=p.order_no
SET p.voucher_grant_id=v.grant_id,p.voucher_source='ORDINARY',p.voucher_id_snapshot=v.voucher_id,
  p.voucher_discount_usdt=v.redeemed_amount_usdt
WHERE p.voucher_id_snapshot IS NULL AND v.grant_id IS NOT NULL;

SET @robot_voucher_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_robot_voucher' AND COLUMN_NAME='voucher_id' AND CHARACTER_MAXIMUM_LENGTH>=80),
  'SELECT 1','ALTER TABLE nx_robot_voucher MODIFY COLUMN voucher_id VARCHAR(80) NOT NULL');
PREPARE robot_voucher_stmt FROM @robot_voucher_ddl;
EXECUTE robot_voucher_stmt;
DEALLOCATE PREPARE robot_voucher_stmt;