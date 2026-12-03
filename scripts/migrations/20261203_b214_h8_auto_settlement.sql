-- Keep the new switch off for new installations and preserve subsequent operator decisions.
INSERT IGNORE INTO nx_config_item
  (config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES
  ('K.rewards.referral.autoSettle.enabled','false','BOOLEAN','GROWTH_REFERRAL','ADMIN','H8 automatic referral reward settlement',1,0);

SET @h8_auto_ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'trigger') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN `trigger` VARCHAR(8) NOT NULL DEFAULT ''MANUAL''',
  'SELECT 1');
PREPARE h8_auto_stmt FROM @h8_auto_ddl;
EXECUTE h8_auto_stmt;
DEALLOCATE PREPARE h8_auto_stmt;

CREATE TABLE IF NOT EXISTS nx_h8_auto_settlement_state (
  id TINYINT PRIMARY KEY,
  last_started_slot BIGINT NULL,
  finished_at DATETIME(6) NULL,
  reason VARCHAR(64) NULL,
  settled BIGINT NOT NULL DEFAULT 0,
  skipped BIGINT NOT NULL DEFAULT 0,
  coverage_blocked BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO nx_h8_auto_settlement_state (id) VALUES (1);
