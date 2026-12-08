SET @b256_quest_ddl=IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='actual_created_at'
), 'SELECT 1','ALTER TABLE nx_robot_account ADD actual_created_at DATETIME(6) NULL');
PREPARE b256_quest_stmt FROM @b256_quest_ddl;
EXECUTE b256_quest_stmt;
DEALLOCATE PREPARE b256_quest_stmt;

SET @b256_quest_ddl=IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='original_sponsor_id'
), 'SELECT 1','ALTER TABLE nx_robot_account ADD original_sponsor_id BIGINT NULL');
PREPARE b256_quest_stmt FROM @b256_quest_ddl;
EXECUTE b256_quest_stmt;
DEALLOCATE PREPARE b256_quest_stmt;

SET @b256_quest_ddl=IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='freeze_welcome_until_paid'
), 'SELECT 1','ALTER TABLE nx_robot_account ADD freeze_welcome_until_paid BOOLEAN NULL');
PREPARE b256_quest_stmt FROM @b256_quest_ddl;
EXECUTE b256_quest_stmt;
DEALLOCATE PREPARE b256_quest_stmt;

SET @b256_quest_ddl=IF(EXISTS(
  SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='nx_robot_account' AND INDEX_NAME='idx_robot_origin_sponsor'
), 'SELECT 1','ALTER TABLE nx_robot_account ADD INDEX idx_robot_origin_sponsor(original_sponsor_id,actual_created_at,id)');
PREPARE b256_quest_stmt FROM @b256_quest_ddl;
EXECUTE b256_quest_stmt;
DEALLOCATE PREPARE b256_quest_stmt;

CREATE TABLE IF NOT EXISTS nx_robot_quest_instance (
  user_id BIGINT NOT NULL,
  instance_key VARCHAR(64) NOT NULL,
  kind VARCHAR(8) NOT NULL,
  period_key VARCHAR(32) NOT NULL,
  snapshot_status VARCHAR(18) NOT NULL,
  eligible_from DATETIME(6) NOT NULL,
  eligible_until DATETIME(6) NOT NULL,
  business_timezone VARCHAR(64) NULL,
  calendar_version VARCHAR(40) NULL,
  policy_version BIGINT NULL,
  rhythm_month INT NULL,
  bonus_multiplier DECIMAL(18,8) NULL,
  phase_multiplier DECIMAL(18,8) NULL,
  full_reward_hours INT UNSIGNED NULL,
  tri_reward VARCHAR(128) NULL,
  required_task_count INT UNSIGNED NULL,
  definition JSON NOT NULL,
  group_claimed_at DATETIME(6) NULL,
  group_reward_uvt DECIMAL(24,8) NULL,
  PRIMARY KEY (user_id,instance_key),
  UNIQUE KEY uk_robot_quest_period (user_id,kind,period_key),
  KEY ix_robot_quest_window (user_id,kind,eligible_from,eligible_until),
  CONSTRAINT fk_robot_quest_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_quest_fact (
  user_id BIGINT NOT NULL,
  instance_key VARCHAR(64) NOT NULL,
  fact_type VARCHAR(64) NOT NULL,
  subject_key VARCHAR(128) NOT NULL,
  occurred_at DATETIME(6) NOT NULL,
  detail JSON NULL,
  PRIMARY KEY (user_id,instance_key,fact_type,subject_key),
  CONSTRAINT fk_robot_quest_fact FOREIGN KEY (user_id,instance_key)
    REFERENCES nx_robot_quest_instance(user_id,instance_key)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_quest_progress (
  user_id BIGINT NOT NULL,
  instance_key VARCHAR(64) NOT NULL,
  quest_code VARCHAR(64) NOT NULL,
  completed_at DATETIME(6) NULL,
  claimed_at DATETIME(6) NULL,
  credited_uvt DECIMAL(24,8) NULL,
  PRIMARY KEY (user_id,instance_key,quest_code),
  CONSTRAINT fk_robot_quest_progress FOREIGN KEY (user_id,instance_key)
    REFERENCES nx_robot_quest_instance(user_id,instance_key)
) ENGINE=InnoDB;
