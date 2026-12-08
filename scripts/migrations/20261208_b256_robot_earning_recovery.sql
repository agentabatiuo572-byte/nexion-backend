CREATE TABLE IF NOT EXISTS nx_robot_earnings_backfill (
  command_id BIGINT NOT NULL PRIMARY KEY,
  from_day DATE NOT NULL,
  through_day DATE NOT NULL,
  completed_through DATE NOT NULL,
  rejection_code SMALLINT NULL,
  rejection_message VARCHAR(128) NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_device_rate_change (
  device_id BIGINT NOT NULL,
  effective_day DATE NOT NULL,
  prior_usdt DECIMAL(24,8) NOT NULL,
  prior_uvt DECIMAL(24,8) NOT NULL,
  PRIMARY KEY (device_id,effective_day),
  CONSTRAINT fk_robot_rate_change_device FOREIGN KEY (device_id) REFERENCES nx_robot_device(id)
) ENGINE=InnoDB;

SET @b256_earning_recovery_ddl = IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='nx_robot_device_earning' AND COLUMN_NAME='backfill_id'
), 'SELECT 1', 'ALTER TABLE nx_robot_device_earning
  ADD COLUMN backfill_id BIGINT NULL,
  ADD KEY idx_robot_earning_backfill(backfill_id,business_day)');
PREPARE b256_earning_recovery_stmt FROM @b256_earning_recovery_ddl;
EXECUTE b256_earning_recovery_stmt;
DEALLOCATE PREPARE b256_earning_recovery_stmt;

SET @b256_earning_recovery_ddl = IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='nx_robot_earning_referral' AND COLUMN_NAME='forfeiture_reason'
), 'SELECT 1', 'ALTER TABLE nx_robot_earning_referral
  ADD COLUMN forfeiture_reason VARCHAR(48) NULL,
  ADD KEY idx_robot_referral_due(forfeiture_reason,released_at,release_at,id),
  ADD KEY idx_robot_referral_pending_price(forfeiture_reason,released_at,price_usdt,device_id,business_day)');
PREPARE b256_earning_recovery_stmt FROM @b256_earning_recovery_ddl;
EXECUTE b256_earning_recovery_stmt;
DEALLOCATE PREPARE b256_earning_recovery_stmt;
