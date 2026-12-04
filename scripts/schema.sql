CREATE DATABASE IF NOT EXISTS nexion DEFAULT CHARACTER SET utf8mb4 DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE nexion;

SET NAMES utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- Record a fresh installation before any baseline tables or seeds are written.
SET @lc2_tz_empty = NOT EXISTS (
  SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()
);
CREATE TABLE IF NOT EXISTS nx_schema_migration_state (
  migration_key VARCHAR(128) PRIMARY KEY,
  phase VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT IGNORE INTO nx_schema_migration_state (migration_key, phase)
SELECT '20261121_lc2_storage_timezone', 'FRESH'
 WHERE @lc2_tz_empty;

CREATE TABLE IF NOT EXISTS nx_user (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  country_code VARCHAR(8) NULL,
  phone VARCHAR(32) NULL,
  client_ip VARCHAR(64) NOT NULL,
  password_hash VARCHAR(128) NOT NULL,
  nickname VARCHAR(64) NOT NULL,
  avatar_url VARCHAR(512) NULL,
  referral_code VARCHAR(32) NOT NULL,
  sponsor_user_id BIGINT NULL,
  sponsor_code VARCHAR(32) NULL,
  user_level VARCHAR(16) NOT NULL DEFAULT 'L1',
  v_rank VARCHAR(16) NOT NULL DEFAULT 'V0',
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  sandbox TINYINT(1) NOT NULL DEFAULT 0,
  c2_freeze_source VARCHAR(64) NULL,
  c2_freeze_source_ref VARCHAR(128) NULL,
  c2_freeze_reason VARCHAR(500) NULL,
  c2_freeze_operator VARCHAR(128) NULL,
  c2_frozen_at DATETIME NULL,
  language VARCHAR(16) NOT NULL DEFAULT 'en-US',
  region VARCHAR(32) NULL,
  bio VARCHAR(512) NULL,
  timezone VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_phone (country_code, phone),
  UNIQUE KEY uk_user_referral_code (referral_code),
  KEY idx_user_sponsor (sponsor_user_id),
  KEY idx_user_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- K6 Janus C2 authoritative business tables.
-- No demo rows are inserted: devices/evaluations are written by the Janus reporting pipeline.

CREATE TABLE IF NOT EXISTS nx_janus_device (
  sid VARCHAR(96) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  first_seen_at DATETIME(3) NOT NULL,
  last_seen_at DATETIME(3) NOT NULL,
  install_at DATETIME(3) NOT NULL,
  invite_code VARCHAR(96) DEFAULT NULL,
  channel VARCHAR(64) DEFAULT NULL,
  cohort_id VARCHAR(96) DEFAULT NULL,
  reported_status VARCHAR(32) NOT NULL DEFAULT 'NEW',
  desired_status VARCHAR(32) DEFAULT NULL,
  desired_revision BIGINT NOT NULL DEFAULT 0,
  acked_revision BIGINT NOT NULL DEFAULT 0,
  command_state VARCHAR(24) DEFAULT NULL,
  status_source VARCHAR(24) NOT NULL DEFAULT 'system',
  activated TINYINT NOT NULL DEFAULT 0,
  remote_url_key VARCHAR(64) DEFAULT NULL,
  maturity_score INT NOT NULL DEFAULT 0,
  recommendation_score INT NOT NULL DEFAULT 0,
  environment_risk_score INT NOT NULL DEFAULT 0,
  priority_score INT NOT NULL DEFAULT 0,
  ua VARCHAR(1000) DEFAULT NULL,
  platform VARCHAR(64) DEFAULT NULL,
  model VARCHAR(128) DEFAULT NULL,
  os_name VARCHAR(128) DEFAULT NULL,
  browser VARCHAR(128) DEFAULT NULL,
  maturity_json JSON NOT NULL,
  environment_json JSON NOT NULL,
  hit_strategy VARCHAR(96) DEFAULT NULL,
  hit_strategy_version INT DEFAULT NULL,
  latest_decision_json JSON DEFAULT NULL,
  latest_session_json JSON DEFAULT NULL,
  manual_override_json JSON DEFAULT NULL,
  last_operator_id VARCHAR(96) DEFAULT NULL,
  last_operation_reason VARCHAR(500) DEFAULT NULL,
  activation_kind VARCHAR(48) DEFAULT NULL,
  tags_json JSON NOT NULL,
  lock_version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT ck_janus_device_reported_status CHECK (reported_status IN ('NEW','OBSERVING','RECOMMENDED','HIT','ACTIVATED','ENV_FILTERED','MANUAL_HOLD','MANUAL_FORCED','BLOCKED','STALE','RESET','ERROR')),
  CONSTRAINT ck_janus_device_desired_status CHECK (desired_status IS NULL OR desired_status IN ('NEW','OBSERVING','RECOMMENDED','HIT','ACTIVATED','ENV_FILTERED','MANUAL_HOLD','MANUAL_FORCED','BLOCKED','STALE','RESET','ERROR')),
  UNIQUE KEY uk_janus_device_owner (user_id, device_id),
  KEY idx_janus_device_queue (reported_status, priority_score, last_seen_at),
  KEY idx_janus_device_channel (channel, reported_status),
  KEY idx_janus_device_strategy (hit_strategy),
  KEY idx_janus_device_risk (environment_risk_score)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_janus_strategy (
  strategy_id VARCHAR(96) PRIMARY KEY,
  name VARCHAR(160) NOT NULL,
  description VARCHAR(1000) DEFAULT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'draft',
  version INT NOT NULL DEFAULT 1,
  priority INT NOT NULL DEFAULT 0,
  owner VARCHAR(96) NOT NULL,
  scope_json JSON NOT NULL,
  rule_tree_json JSON NOT NULL,
  action_json JSON NOT NULL,
  safeguards_json JSON NOT NULL,
  rollout_json JSON NOT NULL,
  health_config_json JSON NOT NULL,
  template_key VARCHAR(64) DEFAULT NULL,
  published_at DATETIME(3) DEFAULT NULL,
  lock_version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT ck_janus_strategy_status CHECK (status IN ('draft','active','paused','archived')),
  KEY idx_janus_strategy_state (status, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_janus_strategy_version (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  strategy_id VARCHAR(96) NOT NULL,
  version INT NOT NULL,
  note VARCHAR(500) NOT NULL,
  actor_id VARCHAR(96) NOT NULL,
  snapshot_json JSON NOT NULL,
  config_hash CHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_janus_strategy_version (strategy_id, version),
  KEY idx_janus_strategy_version_time (strategy_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_janus_evaluation (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  report_id VARCHAR(128) NOT NULL,
  sid VARCHAR(96) NOT NULL,
  session_id VARCHAR(128) DEFAULT NULL,
  strategy_id VARCHAR(96) DEFAULT NULL,
  strategy_version INT DEFAULT NULL,
  input_snapshot_json JSON NOT NULL,
  rule_results_json JSON NOT NULL,
  action VARCHAR(48) DEFAULT NULL,
  recommended_status VARCHAR(32) DEFAULT NULL,
  error_code VARCHAR(96) DEFAULT NULL,
  elapsed_ms INT DEFAULT NULL,
  engine_version VARCHAR(64) NOT NULL,
  evaluated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_janus_evaluation_report (sid, report_id),
  KEY idx_janus_evaluation_strategy (strategy_id, strategy_version, evaluated_at),
  KEY idx_janus_evaluation_time (evaluated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_janus_daily_quota (
  strategy_id VARCHAR(96) NOT NULL,
  quota_day DATE NOT NULL,
  action VARCHAR(48) NOT NULL,
  used_count INT NOT NULL DEFAULT 0,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (strategy_id, quota_day, action)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_janus_daily_quota(strategy_id,quota_day,action,used_count)
SELECT strategy_id,CURRENT_DATE,action,COUNT(*) FROM nx_janus_evaluation
WHERE strategy_id IS NOT NULL AND action IS NOT NULL AND evaluated_at>=CURRENT_DATE
GROUP BY strategy_id,action
ON DUPLICATE KEY UPDATE used_count=GREATEST(used_count,VALUES(used_count));

CREATE TABLE IF NOT EXISTS nx_janus_dry_run (
  dry_run_id VARCHAR(96) PRIMARY KEY,
  strategy_id VARCHAR(96) NOT NULL,
  expected_version BIGINT NOT NULL,
  config_hash CHAR(64) NOT NULL,
  result_json JSON NOT NULL,
  actor_id VARCHAR(96) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  expires_at DATETIME(3) NOT NULL,
  KEY idx_janus_dry_run_strategy (strategy_id, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_janus_command (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  idempotency_key VARCHAR(128) NOT NULL,
  command_type VARCHAR(64) NOT NULL,
  target_id VARCHAR(96) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  actor_id VARCHAR(96) NOT NULL,
  state VARCHAR(24) NOT NULL,
  payload_json JSON NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  expires_at DATETIME(3) DEFAULT NULL,
  UNIQUE KEY uk_janus_command_idem (idempotency_key),
  KEY idx_janus_command_target (target_id, created_at),
  KEY idx_janus_command_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Commands are also written to the existing nx_event_outbox in the same Spring transaction.

CREATE TABLE IF NOT EXISTS nx_developer_access_request (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_no VARCHAR(32) NOT NULL,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  company VARCHAR(120) NOT NULL,
  email VARCHAR(254) NOT NULL,
  use_case TEXT NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(64) NOT NULL DEFAULT '',
  reviewer VARCHAR(128) NULL,
  review_reason VARCHAR(500) NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_developer_access_request_no (request_no),
  UNIQUE KEY uk_developer_access_user_run_key (user_id,run_id,idempotency_key),
  KEY idx_developer_access_user_time (user_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_login_guard (
  login_key CHAR(64) PRIMARY KEY,
  user_id BIGINT NULL,
  failed_count INT NOT NULL DEFAULT 0,
  lock_kind VARCHAR(16) DEFAULT NULL,
  window_started_at DATETIME(3) NOT NULL,
  locked_until DATETIME(3) DEFAULT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_user_login_guard_lock (locked_until),
  KEY idx_user_login_guard_user (user_id),
  KEY idx_user_login_guard_updated (updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'sponsor_user_id') = 0,
  'ALTER TABLE nx_user ADD COLUMN sponsor_user_id BIGINT NULL AFTER referral_code',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'id') NOT LIKE '%auto_increment%',
  'ALTER TABLE nx_user MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'deleted') > 0
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'is_deleted') = 0,
  'ALTER TABLE nx_user CHANGE COLUMN deleted is_deleted TINYINT NOT NULL DEFAULT 0',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'is_deleted') = 0,
  'ALTER TABLE nx_user ADD COLUMN is_deleted TINYINT NOT NULL DEFAULT 0',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'language') = 0,
  'ALTER TABLE nx_user ADD COLUMN language VARCHAR(16) NOT NULL DEFAULT ''en-US'' AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'region') = 0,
  'ALTER TABLE nx_user ADD COLUMN region VARCHAR(32) NULL AFTER language',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_product_review (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  user_id BIGINT NULL,
  order_id BIGINT NULL,
  active_order_id BIGINT GENERATED ALWAYS AS (CASE WHEN is_deleted = 0 THEN order_id ELSE NULL END) STORED,
  rating DECIMAL(3,2) NOT NULL,
  title VARCHAR(128) NULL,
  content VARCHAR(1000) NULL,
  media_object_keys JSON NULL,
  avatar_object_key VARCHAR(512) NULL,
  avatar_color VARCHAR(32) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'VISIBLE',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_product_review_product (product_id, status, sort_order),
  KEY idx_product_review_user (user_id, created_at),
  UNIQUE KEY uk_product_review_active_order_user (active_order_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_review' AND COLUMN_NAME = 'avatar_object_key') = 0,
  'ALTER TABLE nx_product_review ADD COLUMN avatar_object_key VARCHAR(512) NULL AFTER media_object_keys',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_review' AND COLUMN_NAME = 'avatar_color') = 0,
  'ALTER TABLE nx_product_review ADD COLUMN avatar_color VARCHAR(32) NULL AFTER avatar_object_key',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_review' AND COLUMN_NAME = 'active_order_id') = 0,
  'ALTER TABLE nx_product_review ADD COLUMN active_order_id BIGINT GENERATED ALWAYS AS (CASE WHEN is_deleted = 0 THEN order_id ELSE NULL END) STORED AFTER order_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_review' AND INDEX_NAME = 'uk_product_review_active_order_user') = 0,
  'ALTER TABLE nx_product_review ADD UNIQUE KEY uk_product_review_active_order_user (active_order_id, user_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_product_waitlist (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  active_product_id BIGINT GENERATED ALWAYS AS (CASE WHEN is_deleted = 0 AND status = 'ACTIVE' THEN product_id ELSE NULL END) STORED,
  product_no VARCHAR(64) NULL,
  product_name VARCHAR(128) NULL,
  user_id BIGINT NOT NULL,
  unlock_phase VARCHAR(32) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  notified_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_product_waitlist_product (product_id, status, created_at),
  KEY idx_product_waitlist_user (user_id, created_at),
  UNIQUE KEY uk_product_waitlist_active_product_user (active_product_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_waitlist' AND COLUMN_NAME = 'active_product_id') = 0,
  'ALTER TABLE nx_product_waitlist ADD COLUMN active_product_id BIGINT GENERATED ALWAYS AS (CASE WHEN is_deleted = 0 AND status = ''ACTIVE'' THEN product_id ELSE NULL END) STORED AFTER product_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product_waitlist' AND INDEX_NAME = 'uk_product_waitlist_active_product_user') = 0,
  'ALTER TABLE nx_product_waitlist ADD UNIQUE KEY uk_product_waitlist_active_product_user (active_product_id, user_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_product_faq (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  question VARCHAR(255) NOT NULL,
  answer VARCHAR(1200) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'VISIBLE',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_product_faq_product (product_id, status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_product_spec (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  spec_group VARCHAR(64) NOT NULL DEFAULT 'GENERAL',
  spec_key VARCHAR(96) NOT NULL,
  spec_value VARCHAR(512) NOT NULL,
  unit VARCHAR(32) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'VISIBLE',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_product_spec_product (product_id, status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_price_index (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  metric_code VARCHAR(96) NOT NULL,
  metric_label VARCHAR(128) NOT NULL,
  unit_label VARCHAR(64) NOT NULL,
  price_usdt DECIMAL(18,8) NOT NULL DEFAULT 0,
  delta_percent DECIMAL(9,4) NOT NULL DEFAULT 0,
  volume_24h_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  sparkline JSON NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  sampled_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_price_index_metric (metric_code, status, sampled_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_treasury_reserve_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  reserve_no VARCHAR(64) NOT NULL,
  voucher_no VARCHAR(96) NOT NULL,
  direction VARCHAR(16) NOT NULL,
  amount_usd DECIMAL(24,6) NOT NULL DEFAULT 0,
  reason VARCHAR(512) NULL,
  operator VARCHAR(64) NULL,
  idempotency_key VARCHAR(128) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'CONFIRMED',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_treasury_reserve_no (reserve_no),
  UNIQUE KEY uk_treasury_reserve_voucher (voucher_no),
  KEY idx_treasury_reserve_status (status, direction, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_price_index' AND COLUMN_NAME = 'volume_24h_usdt') = 0,
  'ALTER TABLE nx_price_index ADD COLUMN volume_24h_usdt DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER delta_percent',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_page_snapshot (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  page_code VARCHAR(128) NOT NULL,
  locale VARCHAR(16) NOT NULL DEFAULT 'en',
  snapshot_key VARCHAR(128) NOT NULL,
  snapshot_value JSON NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  published_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_page_snapshot_key (page_code, locale, snapshot_key),
  KEY idx_page_snapshot_status (page_code, status, published_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'bio') = 0,
  'ALTER TABLE nx_user ADD COLUMN bio VARCHAR(512) NULL AFTER region',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND COLUMN_NAME = 'timezone') = 0,
  'ALTER TABLE nx_user ADD COLUMN timezone VARCHAR(64) NULL AFTER bio',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND INDEX_NAME = 'idx_user_sponsor') = 0,
  'ALTER TABLE nx_user ADD INDEX idx_user_sponsor (sponsor_user_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND INDEX_NAME = 'idx_user_status') = 0,
  'ALTER TABLE nx_user ADD INDEX idx_user_status (status)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_profile (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  display_name VARCHAR(96) NULL,
  email VARCHAR(128) NULL,
  wallet_address VARCHAR(128) NULL,
  bio VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_profile_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_preference (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  sound_enabled TINYINT NOT NULL DEFAULT 1,
  haptics_enabled TINYINT NOT NULL DEFAULT 1,
  notify_commission TINYINT NOT NULL DEFAULT 1,
  notify_team TINYINT NOT NULL DEFAULT 1,
  notify_staking TINYINT NOT NULL DEFAULT 1,
  notify_market TINYINT NOT NULL DEFAULT 1,
  notify_genesis TINYINT NOT NULL DEFAULT 1,
  notify_system TINYINT NOT NULL DEFAULT 1,
  earning_push VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'DAILY',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_preference_user (user_id),
  KEY idx_user_preference_updated (updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_security (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  two_factor_enabled TINYINT NOT NULL DEFAULT 0,
  login_fail_count INT NOT NULL DEFAULT 0,
  password_reset_required TINYINT NOT NULL DEFAULT 0,
  password_changed_at DATETIME NULL,
  last_login_at DATETIME NULL,
  last_login_ip VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_security_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_session (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  refresh_token_id VARCHAR(96) NOT NULL,
  session_chain_id VARCHAR(64) NULL,
  rotated_to_id VARCHAR(96) NULL,
  rotation_redeemed_at DATETIME NULL,
  device_name VARCHAR(128) NULL,
  client_ip VARCHAR(64) NULL,
  expires_at DATETIME NOT NULL,
  revoked_at DATETIME NULL,
  last_active_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_session_token (refresh_token_id),
  KEY idx_user_session_user (user_id, expires_at)
  ,KEY idx_user_session_chain (session_chain_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_impersonation_session (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  ttl_minutes INT NOT NULL,
  operator VARCHAR(64) NOT NULL,
  reason VARCHAR(500) NOT NULL,
  expires_at DATETIME NOT NULL,
  terminated_by VARCHAR(64) NULL,
  terminate_reason VARCHAR(255) NULL,
  terminated_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_impersonation_session_no (session_no),
  KEY idx_user_impersonation_user (user_id, status, expires_at),
  KEY idx_user_impersonation_operator (operator, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_impersonation_session' AND COLUMN_NAME = 'terminated_by') = 0,
  'ALTER TABLE nx_user_impersonation_session ADD COLUMN terminated_by VARCHAR(64) NULL AFTER expires_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_impersonation_session' AND COLUMN_NAME = 'terminate_reason') = 0,
  'ALTER TABLE nx_user_impersonation_session ADD COLUMN terminate_reason VARCHAR(255) NULL AFTER terminated_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_impersonation_session' AND COLUMN_NAME = 'terminated_at') = 0,
  'ALTER TABLE nx_user_impersonation_session ADD COLUMN terminated_at DATETIME NULL AFTER terminate_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_sponsorship (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  sponsor_user_id BIGINT NOT NULL,
  sponsor_code VARCHAR(32) NOT NULL,
  bound_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_sponsorship_user (user_id),
  KEY idx_sponsorship_sponsor (sponsor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  username VARCHAR(64) NOT NULL,
  password_hash VARCHAR(128) NOT NULL,
  nickname VARCHAR(64) NULL,
  email VARCHAR(128) NULL,
  phone VARCHAR(32) NULL,
  super_admin TINYINT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  version BIGINT UNSIGNED NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_role (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  role_code VARCHAR(64) NOT NULL,
  role_name VARCHAR(64) NOT NULL,
  remark VARCHAR(255) NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_role_code (role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_permission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  permission_code VARCHAR(96) NOT NULL,
  permission_name VARCHAR(96) NOT NULL,
  resource_type VARCHAR(32) NOT NULL,
  perm_type VARCHAR(16) NULL,
  amplifies TINYINT NOT NULL DEFAULT 0,
  resource_path VARCHAR(255) NULL,
  menu_id BIGINT NULL,
  remark VARCHAR(255) NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_permission_code (permission_code),
  KEY idx_admin_permission_menu (menu_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_admin_role (role_code, role_name, remark, status, is_deleted) VALUES
('SUPER_ADMIN', '超级管理员', '平台全域管理员', 1, 0),
('CONFIG_ADMIN', '配置运营', '查看运营总览的部分页面', 1, 0),
('FINANCE', '财务', '资金、账务与提现审核', 1, 0),
('RISK', '风控', '风控与紧急处置', 1, 0),
('CONTENT', '内容运营', '内容、公告与披露管理', 1, 0),
('GROWTH', '增长运营', '增长、设备与网络运营', 1, 0),
('SUPPORT', '客服', '客服中心全局后台角色', 1, 0),
('AUDITOR', '只读审计', '全域只读，可导出脱敏文件', 1, 0)
ON DUPLICATE KEY UPDATE role_name=VALUES(role_name), remark=VALUES(remark),
 status=1, is_deleted=0, updated_at=NOW();

CREATE TABLE IF NOT EXISTS nx_admin_menu (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  menu_code VARCHAR(96) NOT NULL,
  menu_name VARCHAR(96) NOT NULL,
  menu_name_zh VARCHAR(96) NULL,
  menu_name_en VARCHAR(96) NULL,
  parent_id BIGINT NULL,
  route_path VARCHAR(255) NOT NULL,
  icon VARCHAR(64) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  remark VARCHAR(255) NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_menu_code (menu_code),
  KEY idx_admin_menu_parent (parent_id),
  KEY idx_admin_menu_sort (sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_role_relation (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  admin_id BIGINT NOT NULL,
  role_id BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_role_relation (admin_id, role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_account_state (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  admin_id BIGINT NOT NULL,
  tfa_required TINYINT NOT NULL DEFAULT 1,
  last_login_at DATETIME NULL,
  tfa_reset_at DATETIME NULL,
  sessions_revoked_at DATETIME NULL,
  credential_delivery_status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_account_state_admin (admin_id),
  KEY idx_admin_account_state_delivery (credential_delivery_status),
  CONSTRAINT fk_admin_account_state_admin
    FOREIGN KEY (admin_id) REFERENCES nx_admin(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_rbac_action (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  action_id VARCHAR(96) NOT NULL,
  action_name VARCHAR(160) NOT NULL,
  domain_group VARCHAR(64) NOT NULL,
  sort_order INT NOT NULL DEFAULT 9999,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_rbac_action_code (action_id),
  KEY idx_admin_rbac_action_status_sort (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_rbac_grant (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  action_id VARCHAR(96) NOT NULL,
  role_key VARCHAR(64) NOT NULL,
  grant_value VARCHAR(8) NOT NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_rbac_grant_action_role (action_id, role_key),
  KEY idx_admin_rbac_grant_role (role_key, status),
  CONSTRAINT fk_admin_rbac_grant_action
    FOREIGN KEY (action_id) REFERENCES nx_admin_rbac_action(action_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_security_baseline (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  baseline_key VARCHAR(64) NOT NULL,
  label VARCHAR(128) NOT NULL,
  description VARCHAR(512) NOT NULL DEFAULT '',
  baseline_value VARCHAR(128) NOT NULL,
  locked TINYINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 9999,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_security_baseline_key (baseline_key),
  KEY idx_admin_security_baseline_status_sort (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_role_permission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  role_id BIGINT NOT NULL,
  permission_id BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_role_permission (role_id, permission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_role_menu (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  role_id BIGINT NOT NULL,
  menu_id BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_role_menu (role_id, menu_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_device_generation_gate (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  sku_id VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  release_month INT NOT NULL,
  phase VARCHAR(32) NOT NULL DEFAULT '',
  phase_id BIGINT NULL,
  tradein_discount DECIMAL(18,4) NOT NULL DEFAULT 0,
  eligibility TINYINT NOT NULL DEFAULT 0,
  phase_offset INT NOT NULL DEFAULT 0,
  force_unlock TINYINT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'active',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_device_generation_gate_sku (sku_id),
  KEY idx_admin_device_generation_gate_status (status, is_deleted),
  KEY idx_admin_device_generation_gate_phase (phase, release_month),
  KEY idx_admin_device_generation_gate_phase_id (phase_id, release_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_device_generation_gate' AND COLUMN_NAME = 'phase') < 32,
  'ALTER TABLE nx_admin_device_generation_gate MODIFY COLUMN phase VARCHAR(32) NOT NULL DEFAULT ''''',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_device_generation_gate' AND COLUMN_NAME = 'phase_id') = 0,
  'ALTER TABLE nx_admin_device_generation_gate ADD COLUMN phase_id BIGINT NULL AFTER phase',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_device_generation_gate' AND INDEX_NAME = 'idx_admin_device_generation_gate_phase_id') = 0,
  'ALTER TABLE nx_admin_device_generation_gate ADD INDEX idx_admin_device_generation_gate_phase_id (phase_id, release_month)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_admin_phase_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  scope VARCHAR(32) NOT NULL DEFAULT 'E1',
  label VARCHAR(128) NOT NULL,
  meta VARCHAR(128) DEFAULT NULL,
  sku_label VARCHAR(255) DEFAULT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'active',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_phase_scope_label (scope, label),
  KEY idx_admin_phase_scope_sort (scope, status, is_deleted, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_phase_config' AND COLUMN_NAME = 'phase_id') > 0,
  'ALTER TABLE nx_admin_phase_config MODIFY COLUMN phase_id VARCHAR(32) NULL DEFAULT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_phase_config' AND INDEX_NAME = 'uk_admin_phase_scope_label') = 0,
  'ALTER TABLE nx_admin_phase_config ADD UNIQUE KEY uk_admin_phase_scope_label (scope, label)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_wallet (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  usdt_available DECIMAL(18,6) NOT NULL DEFAULT 0,
  nex_available DECIMAL(18,6) NOT NULL DEFAULT 0,
  pending_withdraw DECIMAL(18,6) NOT NULL DEFAULT 0,
  lifetime_earned DECIMAL(18,6) NOT NULL DEFAULT 0,
  cumulative_deposit_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_wallet_user (user_id),
  CONSTRAINT chk_user_wallet_non_negative CHECK (
    nex_available >= 0
    AND pending_withdraw >= 0
    AND lifetime_earned >= 0
    AND cumulative_deposit_usdt >= 0
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_wallet' AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE nx_user_wallet ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER lifetime_earned',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_wallet' AND COLUMN_NAME = 'is_deleted') = 0,
  'ALTER TABLE nx_user_wallet ADD COLUMN is_deleted TINYINT NOT NULL DEFAULT 0',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_user_wallet_non_negative') = 0,
  IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_wallet' AND COLUMN_NAME = 'cumulative_deposit_usdt') = 0,
    'ALTER TABLE nx_user_wallet ADD CONSTRAINT chk_user_wallet_non_negative CHECK (nex_available >= 0 AND pending_withdraw >= 0 AND lifetime_earned >= 0)',
    'ALTER TABLE nx_user_wallet ADD CONSTRAINT chk_user_wallet_non_negative CHECK (nex_available >= 0 AND pending_withdraw >= 0 AND lifetime_earned >= 0 AND cumulative_deposit_usdt >= 0)'),
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_wallet_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  biz_no VARCHAR(96) NOT NULL,
  biz_type VARCHAR(64) NOT NULL,
  asset VARCHAR(16) NOT NULL,
  direction VARCHAR(16) NOT NULL,
  amount DECIMAL(18,6) NOT NULL,
  balance_after DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL,
  remark VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_wallet_ledger_biz (biz_no, asset, direction),
  KEY idx_wallet_ledger_user_time (user_id, created_at),
  CONSTRAINT chk_wallet_ledger_positive_amount CHECK (
    amount > 0 OR (
      amount = 0 AND biz_type = 'TRADE_IN_PURCHASE'
      AND asset = 'USDT' AND direction = 'OUT' AND status = 'SUCCESS'
    )
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_learning_progress (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(32) NOT NULL,
  progress_pct INT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  last_score INT NOT NULL DEFAULT 0,
  started_at DATETIME NULL,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_progress_user_course_version (user_id, course_id, course_version),
  KEY idx_learning_progress_user (user_id, updated_at),
  CONSTRAINT chk_learning_progress_pct CHECK (progress_pct BETWEEN 0 AND 100),
  CONSTRAINT chk_learning_progress_score CHECK (last_score BETWEEN 0 AND 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_learning_course_version (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  course_id VARCHAR(96) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  payload_json JSON NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_course_version (course_id, version_label),
  KEY idx_learning_course_version_status (course_id, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_learning_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(32) NOT NULL,
  event_type VARCHAR(64) NOT NULL,
  event_payload JSON NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_event_once (user_id, course_id, course_version, event_type),
  KEY idx_learning_event_type_time (event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_learning_reward_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  reward_no VARCHAR(160) NOT NULL,
  user_id BIGINT NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(32) NOT NULL,
  amount_nex DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_reward_user_course_version (user_id, course_id, course_version),
  UNIQUE KEY uk_learning_reward_no (reward_no),
  KEY idx_learning_reward_user (user_id, created_at),
  CONSTRAINT chk_learning_reward_positive CHECK (amount_nex > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_wallet_asset_adjustment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  adjustment_no VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  asset VARCHAR(16) NOT NULL,
  direction VARCHAR(16) NOT NULL,
  amount DECIMAL(18,6) NOT NULL,
  amount_usd DECIMAL(24,8) NOT NULL,
  reason_code VARCHAR(64) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  evidence_ref VARCHAR(255) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  reversal_of VARCHAR(64) NULL,
  maker VARCHAR(64) NOT NULL,
  checker VARCHAR(64) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  ledger_id BIGINT NULL,
  review_reason VARCHAR(255) NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_wallet_asset_adjustment_no (adjustment_no),
  UNIQUE KEY uk_wallet_asset_adjustment_idempotency (idempotency_key),
  UNIQUE KEY uk_wallet_asset_adjustment_reversal (reversal_of),
  KEY idx_wallet_asset_adjustment_user_time (user_id, created_at),
  KEY idx_wallet_asset_adjustment_status_time (status, created_at),
  CONSTRAINT chk_wallet_asset_adjustment_amount CHECK (amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_ledger' AND INDEX_NAME = 'uk_wallet_ledger_biz') = 0,
  'ALTER TABLE nx_wallet_ledger ADD UNIQUE KEY uk_wallet_ledger_biz (biz_no, asset, direction)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE()
                  AND CONSTRAINT_NAME = 'chk_wallet_ledger_positive_amount'
                  AND LOCATE('TRADE_IN_PURCHASE', UPPER(CHECK_CLAUSE)) = 0) > 0,
  'ALTER TABLE nx_wallet_ledger DROP CHECK chk_wallet_ledger_positive_amount',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_wallet_ledger_positive_amount') = 0,
  'ALTER TABLE nx_wallet_ledger ADD CONSTRAINT chk_wallet_ledger_positive_amount CHECK (amount > 0 OR (amount = 0 AND biz_type = ''TRADE_IN_PURCHASE'' AND asset = ''USDT'' AND direction = ''OUT'' AND status = ''SUCCESS''))',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_wallet_bank_card (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  card_token VARCHAR(96) NOT NULL,
  cardholder_name VARCHAR(80) NOT NULL,
  brand VARCHAR(32) NOT NULL,
  last4 VARCHAR(4) NOT NULL,
  expiry_label VARCHAR(5) NULL,
  country_code VARCHAR(8) NULL,
  status VARCHAR(32) NOT NULL,
  is_default TINYINT NOT NULL DEFAULT 0,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(64) NOT NULL DEFAULT '',
  psp_revoke_status VARCHAR(24) NULL,
  unbound_reason VARCHAR(500) NULL,
  unbound_by VARCHAR(96) NULL,
  unbound_at DATETIME NULL,
  last_rebind_notified_at DATETIME NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_wallet_card_scope_token (source_environment, run_id, card_token),
  KEY idx_wallet_card_user (user_id, status, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_nex_lock_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  lock_no VARCHAR(96) NOT NULL,
  amount_nex DECIMAL(18,6) NOT NULL,
  apy_bps DECIMAL(18,6) NOT NULL,
  term_months INT NOT NULL,
  locked_at DATETIME NOT NULL,
  unlock_at DATETIME NOT NULL,
  estimated_reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nex_lock_no (lock_no),
  KEY idx_nex_lock_user_status (user_id, status, unlock_at),
  CONSTRAINT chk_nex_lock_positive_amount CHECK (amount_nex > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_staking_product (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_code VARCHAR(64) NOT NULL,
  name VARCHAR(120) NOT NULL,
  asset VARCHAR(16) NOT NULL DEFAULT 'USDT',
  term_days INT NOT NULL,
  apy_bps DECIMAL(18,6) NOT NULL,
  early_penalty_bps DECIMAL(18,6) NOT NULL DEFAULT 0,
  min_amount DECIMAL(18,6) NOT NULL,
  reward_multiplier DECIMAL(18,6) NOT NULL DEFAULT 0,
  ticket_per_order INT NOT NULL DEFAULT 0,
  preset_amounts VARCHAR(255) NOT NULL DEFAULT '',
  sort_order INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_staking_product_code (product_code),
  KEY idx_staking_product_status (asset, status, sort_order),
  CONSTRAINT chk_staking_product_positive_term CHECK (term_days > 0),
  CONSTRAINT chk_staking_product_positive_apy CHECK (apy_bps > 0),
  CONSTRAINT chk_staking_product_positive_min CHECK (min_amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_staking_product' AND COLUMN_NAME = 'reward_multiplier') = 0,
  'ALTER TABLE nx_staking_product ADD COLUMN reward_multiplier DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER min_amount',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_staking_product' AND COLUMN_NAME = 'ticket_per_order') = 0,
  'ALTER TABLE nx_staking_product ADD COLUMN ticket_per_order INT NOT NULL DEFAULT 0 AFTER reward_multiplier',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_staking_product' AND COLUMN_NAME = 'preset_amounts') = 0,
  'ALTER TABLE nx_staking_product ADD COLUMN preset_amounts VARCHAR(255) NOT NULL DEFAULT '''' AFTER ticket_per_order',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_staking_position (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  position_no VARCHAR(96) NOT NULL,
  product_id BIGINT NOT NULL,
  product_code VARCHAR(64) NOT NULL,
  product_name VARCHAR(120) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  apy_bps DECIMAL(18,6) NOT NULL,
  early_penalty_bps DECIMAL(18,6) NOT NULL DEFAULT 0,
  term_days INT NOT NULL,
  locked_at DATETIME NOT NULL,
  unlock_at DATETIME NOT NULL,
  estimated_interest_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  claimed_at DATETIME NULL,
  early_withdrawn_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_staking_position_no (position_no),
  KEY idx_staking_position_user_status (user_id, status, unlock_at),
  KEY idx_staking_position_product (product_id, status),
  CONSTRAINT chk_staking_position_positive_amount CHECK (amount_usdt > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_deposit_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  deposit_no VARCHAR(96) NOT NULL,
  chain_name VARCHAR(32) NOT NULL,
  chain_tx_hash VARCHAR(128) NOT NULL,
  chain_log_index INT NOT NULL DEFAULT 0,
  asset VARCHAR(16) NOT NULL,
  amount DECIMAL(18,6) NOT NULL,
  confirmations INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  ledger_id BIGINT NULL,
  confirmed_at DATETIME NULL,
  credited_at DATETIME NULL,
  failed_at DATETIME NULL,
  failure_reason VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_deposit_no (deposit_no),
  UNIQUE KEY uk_deposit_chain_tx_asset_log (chain_tx_hash, asset, chain_log_index),
  KEY idx_deposit_user_time (user_id, created_at),
  KEY idx_deposit_status_time (status, created_at),
  CONSTRAINT chk_deposit_positive_amount CHECK (amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_deposit_reconciliation_writeoff (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  channel_code VARCHAR(64) NOT NULL,
              reconcile_date DATE NOT NULL,
  method VARCHAR(32) NOT NULL DEFAULT 'CONFIRM_EXCEPTION',
  evidence_ref VARCHAR(128) NOT NULL DEFAULT 'LEGACY',
  operator VARCHAR(64) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'RECONCILED',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_deposit_reconcile_writeoff (channel_code, reconcile_date),
  UNIQUE KEY uk_deposit_reconcile_idem (idempotency_key),
  KEY idx_deposit_reconcile_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_deposit_order' AND COLUMN_NAME = 'chain_log_index') = 0,
  'ALTER TABLE nx_deposit_order ADD COLUMN chain_log_index INT NOT NULL DEFAULT 0 AFTER chain_tx_hash',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_deposit_order' AND INDEX_NAME = 'uk_deposit_chain_tx_asset_log') = 0,
  'ALTER TABLE nx_deposit_order ADD UNIQUE KEY uk_deposit_chain_tx_asset_log (chain_tx_hash, asset, chain_log_index)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_deposit_order' AND INDEX_NAME = 'uk_deposit_chain_tx_asset') > 0,
  'ALTER TABLE nx_deposit_order DROP INDEX uk_deposit_chain_tx_asset',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_deposit_order' AND INDEX_NAME = 'idx_deposit_status_time') = 0,
  'ALTER TABLE nx_deposit_order ADD INDEX idx_deposit_status_time (status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_deposit_positive_amount') = 0,
  'ALTER TABLE nx_deposit_order ADD CONSTRAINT chk_deposit_positive_amount CHECK (amount > 0)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_withdrawal_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  withdrawal_no VARCHAR(96) NOT NULL,
  asset VARCHAR(16) NOT NULL,
  chain VARCHAR(32) NOT NULL DEFAULT 'USDT-TRC20',
  amount DECIMAL(18,6) NOT NULL,
  fee DECIMAL(18,6) NOT NULL DEFAULT 0,
  target_address VARCHAR(128) NOT NULL,
  d2_idempotency_key VARCHAR(128) NULL,
  risk_decision_id BIGINT NULL,
  chain_tx_hash VARCHAR(128) NULL,
  status VARCHAR(32) NOT NULL,
  chain_submitted_at DATETIME NULL,
  completed_at DATETIME NULL,
  failed_at DATETIME NULL,
  failure_reason VARCHAR(255) NULL,
  terminal_reason VARCHAR(64) NULL,
  retriable TINYINT(1) NULL,
  nex_refunded DECIMAL(18,6) NOT NULL DEFAULT 0,
  nex_refunded_at DATETIME NULL,
  c2_previous_status VARCHAR(32) NULL,
  c2_frozen_by_user_status TINYINT NOT NULL DEFAULT 0,
  chain_broadcast_attempts INT NOT NULL DEFAULT 0,
  next_broadcast_at DATETIME NULL,
  last_broadcast_error VARCHAR(512) NULL,
  broadcast_dead_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_withdrawal_no (withdrawal_no),
  UNIQUE KEY uk_withdrawal_chain_tx (chain_tx_hash),
  KEY idx_withdrawal_user_time (user_id, created_at),
  KEY idx_withdrawal_status (status, created_at),
  KEY idx_withdrawal_broadcast_due (status, next_broadcast_at),
  CONSTRAINT chk_withdrawal_positive_amount CHECK (amount > 0 AND fee >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'chain_tx_hash') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN chain_tx_hash VARCHAR(128) NULL AFTER risk_decision_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'chain') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN chain VARCHAR(32) NOT NULL DEFAULT ''USDT-TRC20'' AFTER asset',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'chain_submitted_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN chain_submitted_at DATETIME NULL AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'completed_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN completed_at DATETIME NULL AFTER chain_submitted_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'failed_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN failed_at DATETIME NULL AFTER completed_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'failure_reason') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN failure_reason VARCHAR(255) NULL AFTER failed_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'd2_idempotency_key') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN d2_idempotency_key VARCHAR(128) NULL AFTER target_address',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND INDEX_NAME = 'uk_withdrawal_d2_idempotency') = 0,
  'ALTER TABLE nx_withdrawal_order ADD UNIQUE KEY uk_withdrawal_d2_idempotency (user_id,d2_idempotency_key)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'terminal_reason') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN terminal_reason VARCHAR(64) NULL AFTER failure_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'retriable') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN retriable TINYINT(1) NULL AFTER terminal_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'nex_refunded') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN nex_refunded DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER retriable',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'nex_refunded_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN nex_refunded_at DATETIME NULL AFTER nex_refunded',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'chain_broadcast_attempts') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN chain_broadcast_attempts INT NOT NULL DEFAULT 0 AFTER failure_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'next_broadcast_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN next_broadcast_at DATETIME NULL AFTER chain_broadcast_attempts',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'last_broadcast_error') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN last_broadcast_error VARCHAR(512) NULL AFTER next_broadcast_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND COLUMN_NAME = 'broadcast_dead_at') = 0,
  'ALTER TABLE nx_withdrawal_order ADD COLUMN broadcast_dead_at DATETIME NULL AFTER last_broadcast_error',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND INDEX_NAME = 'uk_withdrawal_chain_tx') = 0,
  'ALTER TABLE nx_withdrawal_order ADD UNIQUE KEY uk_withdrawal_chain_tx (chain_tx_hash)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND INDEX_NAME = 'idx_withdrawal_status') = 0,
  'ALTER TABLE nx_withdrawal_order ADD INDEX idx_withdrawal_status (status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND INDEX_NAME = 'idx_withdrawal_broadcast_due') = 0,
  'ALTER TABLE nx_withdrawal_order ADD INDEX idx_withdrawal_broadcast_due (status, next_broadcast_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_withdrawal_positive_amount') = 0,
  'ALTER TABLE nx_withdrawal_order ADD CONSTRAINT chk_withdrawal_positive_amount CHECK (amount > 0 AND fee >= 0)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_exchange_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  exchange_no VARCHAR(96) NOT NULL,
  from_asset VARCHAR(16) NOT NULL,
  to_asset VARCHAR(16) NOT NULL,
  from_amount DECIMAL(18,6) NOT NULL,
  to_amount DECIMAL(18,6) NOT NULL,
  rate DECIMAL(18,8) NOT NULL,
  status VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_exchange_no (exchange_no),
  KEY idx_exchange_user_time (user_id, created_at),
  CONSTRAINT chk_exchange_positive_amount CHECK (from_amount > 0 AND to_amount > 0 AND rate > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_exchange_positive_amount') = 0,
  'ALTER TABLE nx_exchange_order ADD CONSTRAINT chk_exchange_positive_amount CHECK (from_amount > 0 AND to_amount > 0 AND rate > 0)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_product (
  monthly_target_usdt DECIMAL(12,2) NULL,
  monthly_target_band_pct DECIMAL(4,1) NULL,
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_no VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  product_type VARCHAR(32) NOT NULL,
  tier VARCHAR(32) NULL,
  status VARCHAR(32) NOT NULL,
  price_usdt DECIMAL(18,2) NOT NULL DEFAULT 0,
  compute_points BIGINT NOT NULL DEFAULT 0,
  hashrate DECIMAL(18,6) NOT NULL DEFAULT 0,
  estimated_daily_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
    stock INT NOT NULL DEFAULT 0,
    inventory_mode VARCHAR(16) NOT NULL DEFAULT 'FINITE',
    trial_eligible TINYINT NOT NULL DEFAULT 0,
  cover_url VARCHAR(512) NULL,
  detail_image_urls TEXT NULL,
  badge VARCHAR(64) NULL,
  tagline VARCHAR(255) NULL,
  tagline_translations_json JSON NULL,
  store_status VARCHAR(32) NULL,
  store_visible TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  generation INT NOT NULL DEFAULT 1,
  gpu_model VARCHAR(128) NULL,
  vram_total_gb INT NULL,
  ai_performance_json VARCHAR(2048) NULL,
  detail_metrics_json TEXT NULL,
  hardware_specs_json TEXT NULL,
  review_summary_json TEXT NULL,
  reviews_json TEXT NULL,
  trust_json TEXT NULL,
  faq_json TEXT NULL,
  phone_compare_json TEXT NULL,
  share_yield_min DECIMAL(24,4) NULL,
  share_yield_max DECIMAL(24,4) NULL,
  superseded_by_product_no VARCHAR(64) NULL,
  unlock_phase VARCHAR(32) NULL,
  sold_count INT NOT NULL DEFAULT 0,
  rating_value DECIMAL(3,2) NOT NULL DEFAULT 0,
  review_count INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_product_no (product_no),
  KEY idx_product_sale (status),
  KEY idx_product_store (store_visible, store_status, sort_order),
  CONSTRAINT chk_product_inventory_mode CHECK (inventory_mode IN ('FINITE','UNLIMITED')),
  CONSTRAINT chk_product_unlimited_share CHECK (inventory_mode = 'FINITE' OR UPPER(product_type) = 'SHARE')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'detail_image_urls') = 0,
  'ALTER TABLE nx_product ADD COLUMN detail_image_urls TEXT NULL AFTER cover_url',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'badge') = 0,
  'ALTER TABLE nx_product ADD COLUMN badge VARCHAR(64) NULL AFTER detail_image_urls',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'tagline') = 0,
  'ALTER TABLE nx_product ADD COLUMN tagline VARCHAR(255) NULL AFTER badge',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'tagline_translations_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN tagline_translations_json JSON NULL AFTER tagline',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'store_status') = 0,
  'ALTER TABLE nx_product ADD COLUMN store_status VARCHAR(32) NULL AFTER tagline',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'store_visible') = 0,
  'ALTER TABLE nx_product ADD COLUMN store_visible TINYINT NOT NULL DEFAULT 1 AFTER store_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'store_featured') = 0,
  'ALTER TABLE nx_product ADD COLUMN store_featured TINYINT NOT NULL DEFAULT 0 AFTER store_visible',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'sort_order') = 0,
  'ALTER TABLE nx_product ADD COLUMN sort_order INT NOT NULL DEFAULT 0 AFTER store_featured',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'generation') = 0,
  'ALTER TABLE nx_product ADD COLUMN generation INT NOT NULL DEFAULT 1 AFTER sort_order',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'gpu_model') = 0,
  'ALTER TABLE nx_product ADD COLUMN gpu_model VARCHAR(128) NULL AFTER generation',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'vram_total_gb') = 0,
  'ALTER TABLE nx_product ADD COLUMN vram_total_gb INT NULL AFTER gpu_model',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'ai_performance_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN ai_performance_json VARCHAR(2048) NULL AFTER vram_total_gb',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'detail_metrics_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN detail_metrics_json TEXT NULL AFTER ai_performance_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'hardware_specs_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN hardware_specs_json TEXT NULL AFTER detail_metrics_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'review_summary_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN review_summary_json TEXT NULL AFTER hardware_specs_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'reviews_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN reviews_json TEXT NULL AFTER review_summary_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'trust_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN trust_json TEXT NULL AFTER reviews_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'faq_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN faq_json TEXT NULL AFTER trust_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'phone_compare_json') = 0,
  'ALTER TABLE nx_product ADD COLUMN phone_compare_json TEXT NULL AFTER faq_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'share_yield_min') = 0,
  'ALTER TABLE nx_product ADD COLUMN share_yield_min DECIMAL(24,4) NULL AFTER phone_compare_json',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'share_yield_max') = 0,
  'ALTER TABLE nx_product ADD COLUMN share_yield_max DECIMAL(24,4) NULL AFTER share_yield_min',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'superseded_by_product_no') = 0,
  'ALTER TABLE nx_product ADD COLUMN superseded_by_product_no VARCHAR(64) NULL AFTER share_yield_max',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'unlock_phase') = 0,
  'ALTER TABLE nx_product ADD COLUMN unlock_phase VARCHAR(32) NULL AFTER superseded_by_product_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'unlock_phase') < 32,
  'ALTER TABLE nx_product MODIFY COLUMN unlock_phase VARCHAR(32) NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
UPDATE nx_product
SET unlock_phase = CONCAT('P', GREATEST(COALESCE(generation, 1), 1))
WHERE unlock_phase IS NULL OR unlock_phase = '';
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'sold_count') = 0,
  'ALTER TABLE nx_product ADD COLUMN sold_count INT NOT NULL DEFAULT 0 AFTER unlock_phase',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'rating_value') = 0,
  'ALTER TABLE nx_product ADD COLUMN rating_value DECIMAL(3,2) NOT NULL DEFAULT 0 AFTER sold_count',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'review_count') = 0,
  'ALTER TABLE nx_product ADD COLUMN review_count INT NOT NULL DEFAULT 0 AFTER rating_value',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  product_id BIGINT NOT NULL,
  quantity INT NOT NULL DEFAULT 1,
  order_type VARCHAR(32) NOT NULL DEFAULT 'SINGLE',
  item_count INT NOT NULL DEFAULT 1,
  subtotal_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  discount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  amount_usdt DECIMAL(18,6) NOT NULL,
  compute_points BIGINT NOT NULL DEFAULT 0,
  payment_no VARCHAR(96) NULL,
  payment_status VARCHAR(32) NOT NULL,
  order_status VARCHAR(32) NOT NULL,
  activation_status VARCHAR(32) NOT NULL DEFAULT 'WAITING_PAYMENT',
  inventory_reserved TINYINT NOT NULL DEFAULT 1 COMMENT '1=stock already consumed, 0=consume atomically on payment',
  paid_at DATETIME(6) NULL,
  user_hidden_at DATETIME(6) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_order_no (order_no),
  KEY idx_order_user_time (user_id, created_at),
  KEY idx_order_status (order_status, payment_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_order_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_no VARCHAR(96) NOT NULL,
  product_id BIGINT NOT NULL,
  product_no VARCHAR(64) NULL,
  product_name VARCHAR(128) NOT NULL,
  quantity INT NOT NULL DEFAULT 1,
  unit_price_usdt DECIMAL(18,6) NOT NULL,
  line_amount_usdt DECIMAL(18,6) NOT NULL,
  lifetime_quota_reserved TINYINT NOT NULL DEFAULT 0,
  lifetime_quota_gate_generation BIGINT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_order_item_order (order_no, sort_order),
  KEY idx_order_item_product (product_id, created_at),
  CONSTRAINT chk_order_item_positive CHECK (quantity > 0 AND unit_price_usdt > 0 AND line_amount_usdt > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_payment_record (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  payment_no VARCHAR(96) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  provider VARCHAR(32) NOT NULL,
  provider_payment_id VARCHAR(128) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  currency VARCHAR(16) NOT NULL DEFAULT 'USDT',
  payment_status VARCHAR(32) NOT NULL,
  checkout_url VARCHAR(1024) NULL,
  expires_at DATETIME NULL,
  callback_event_id VARCHAR(128) NULL,
  signature_status VARCHAR(32) NULL,
  card_bin VARCHAR(16) NULL,
  client_ip VARCHAR(64) NULL,
  device_fingerprint VARCHAR(128) NULL,
  fee_amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  fee_rate_pct DECIMAL(9,6) NOT NULL DEFAULT 0,
  wallet_ledger_id BIGINT NULL,
  raw_callback TEXT NULL,
  paid_at DATETIME NULL,
  failed_at DATETIME NULL,
  failure_reason VARCHAR(255) NULL,
  reconcile_attempts INT NOT NULL DEFAULT 0,
  last_reconcile_at DATETIME NULL,
  next_reconcile_at DATETIME NULL,
  last_reconcile_error VARCHAR(512) NULL,
  expired_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_payment_no (payment_no),
  UNIQUE KEY uk_payment_provider_id (provider, provider_payment_id),
  KEY idx_payment_order (order_no),
  KEY idx_payment_user_status (user_id, payment_status, created_at),
  KEY idx_payment_status_time (payment_status, created_at),
  KEY idx_payment_reconcile_due (payment_status, next_reconcile_at, created_at),
  KEY idx_payment_wallet_ledger (wallet_ledger_id),
  CONSTRAINT chk_payment_record_positive_amount CHECK (amount_usdt > 0 OR (amount_usdt = 0 AND provider = 'VOUCHER' AND currency = 'USDT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_payment_callback_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  provider VARCHAR(32) NOT NULL,
  provider_event_id VARCHAR(128) NOT NULL,
  payment_no VARCHAR(96) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  event_status VARCHAR(32) NOT NULL,
  processing_status VARCHAR(32) NOT NULL,
  signature_status VARCHAR(32) NULL,
  raw_payload TEXT NULL,
  failure_reason VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_payment_callback_event (provider, provider_event_id),
  KEY idx_payment_callback_payment (payment_no, created_at),
  KEY idx_payment_callback_status (processing_status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_tradein_application (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tradein_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  source_device_id BIGINT NOT NULL,
  source_instance_no VARCHAR(96) NULL,
  source_product_id BIGINT NOT NULL,
  source_product_name VARCHAR(128) NOT NULL,
  source_product_tier VARCHAR(32) NULL,
  target_product_id BIGINT NOT NULL,
  target_product_name VARCHAR(128) NOT NULL,
  target_product_tier VARCHAR(32) NULL,
  months_owned INT NOT NULL DEFAULT 0,
  current_efficiency DECIMAL(10,6) NOT NULL DEFAULT 1,
  source_price_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  target_price_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  salvage_value_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  tradein_discount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  net_upgrade_cost_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  review_note VARCHAR(512) NULL,
  reviewer VARCHAR(96) NULL,
  submitted_at DATETIME NOT NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_tradein_no (tradein_no),
  KEY idx_tradein_user_time (user_id, created_at),
  KEY idx_tradein_status (status, created_at),
  KEY idx_tradein_source_device (source_device_id),
  CONSTRAINT chk_tradein_amounts CHECK (
    months_owned >= 0
    AND current_efficiency >= 0
    AND source_price_usdt >= 0
    AND target_price_usdt >= 0
    AND salvage_value_usdt >= 0
    AND tradein_discount_usdt >= 0
    AND net_upgrade_cost_usdt >= 0
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_tradein_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  source_product_no VARCHAR(64) NULL,
  source_tier VARCHAR(32) NULL,
  target_tier VARCHAR(32) NOT NULL,
  discount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  salvage_rate DECIMAL(10,6) NOT NULL DEFAULT 0.30,
  min_holding_months INT NOT NULL DEFAULT 1,
  status TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_tradein_rule_source_product (source_product_no, status),
  KEY idx_tradein_rule_source_tier (source_tier, status),
  CONSTRAINT chk_tradein_rule_amounts CHECK (
    discount_usdt >= 0
    AND salvage_rate >= 0
    AND salvage_rate <= 1
    AND min_holding_months >= 0
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_genesis_series (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  series_code VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  total_supply INT NOT NULL,
  sold_supply INT NOT NULL DEFAULT 0,
  price_usdt DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  sale_start_at DATETIME NULL,
  sale_end_at DATETIME NULL,
  royalty_bps INT NOT NULL DEFAULT 0,
  daily_dividend_rate_pct DECIMAL(10,6) NOT NULL DEFAULT 0,
  dividend_base_formula VARCHAR(255) NOT NULL DEFAULT '',
  cover_url VARCHAR(512) NULL,
  metadata_json VARCHAR(2048) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_series_code (series_code),
  KEY idx_genesis_series_status (status, created_at),
  CONSTRAINT chk_genesis_series_supply CHECK (total_supply > 0 AND sold_supply >= 0 AND sold_supply <= total_supply),
  CONSTRAINT chk_genesis_series_price CHECK (price_usdt > 0 AND royalty_bps >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_genesis_series' AND COLUMN_NAME = 'daily_dividend_rate_pct') = 0,
  'ALTER TABLE nx_genesis_series ADD COLUMN daily_dividend_rate_pct DECIMAL(10,6) NOT NULL DEFAULT 0 AFTER royalty_bps',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_genesis_series' AND COLUMN_NAME = 'dividend_base_formula') = 0,
  'ALTER TABLE nx_genesis_series ADD COLUMN dividend_base_formula VARCHAR(255) NOT NULL DEFAULT '''' AFTER daily_dividend_rate_pct',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_genesis_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_no VARCHAR(96) NOT NULL,
  client_request_no VARCHAR(96) NULL,
  user_id BIGINT NOT NULL,
  series_code VARCHAR(64) NOT NULL,
  quantity INT NOT NULL,
  unit_price_usdt DECIMAL(18,6) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  payment_asset VARCHAR(16) NOT NULL DEFAULT 'USDT',
  status VARCHAR(32) NOT NULL,
  order_type VARCHAR(16) NOT NULL DEFAULT 'PRIMARY',
  seller_user_id BIGINT NULL,
  holding_no VARCHAR(128) NULL,
  royalty_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  risk_decision_id BIGINT NULL,
  wallet_ledger_id BIGINT NULL,
  failure_reason VARCHAR(255) NULL,
  paid_at DATETIME NULL,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_order_no (order_no),
  UNIQUE KEY uk_genesis_order_client_request (user_id, client_request_no),
  KEY idx_genesis_order_user_time (user_id, created_at),
  KEY idx_genesis_order_status_time (status, created_at),
  CONSTRAINT chk_genesis_order_positive_amount CHECK (quantity > 0 AND unit_price_usdt > 0 AND amount_usdt > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_genesis_holding (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  holding_no VARCHAR(128) NOT NULL,
  user_id BIGINT NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  series_code VARCHAR(64) NOT NULL,
  acquired_price_usdt DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  listing_price_usdt DECIMAL(18,6) NULL,
  listed_at DATETIME NULL,
  acquired_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_holding_no (holding_no),
  KEY idx_genesis_holding_user_time (user_id, created_at),
  KEY idx_genesis_holding_order (order_no),
  KEY idx_genesis_holding_series (series_code, status),
  CONSTRAINT chk_genesis_holding_positive_price CHECK (acquired_price_usdt > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'id') NOT LIKE '%auto_increment%',
  'ALTER TABLE nx_order MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'status') > 0,
  'ALTER TABLE nx_order MODIFY COLUMN status VARCHAR(32) NULL DEFAULT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'pay_token') > 0,
  'ALTER TABLE nx_order MODIFY COLUMN pay_token VARCHAR(16) NULL DEFAULT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'network') > 0,
  'ALTER TABLE nx_order MODIFY COLUMN network VARCHAR(32) NULL DEFAULT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'product_id') = 0,
  'ALTER TABLE nx_order ADD COLUMN product_id BIGINT NULL AFTER order_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'quantity') = 0,
  'ALTER TABLE nx_order ADD COLUMN quantity INT NOT NULL DEFAULT 1 AFTER product_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'order_type') = 0,
  'ALTER TABLE nx_order ADD COLUMN order_type VARCHAR(32) NOT NULL DEFAULT ''SINGLE'' AFTER quantity',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'item_count') = 0,
  'ALTER TABLE nx_order ADD COLUMN item_count INT NOT NULL DEFAULT 1 AFTER order_type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'subtotal_usdt') = 0,
  'ALTER TABLE nx_order ADD COLUMN subtotal_usdt DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER item_count',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'discount_usdt') = 0,
  'ALTER TABLE nx_order ADD COLUMN discount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER subtotal_usdt',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'payment_no') = 0,
  'ALTER TABLE nx_order ADD COLUMN payment_no VARCHAR(96) NULL AFTER amount_usdt',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'payment_status') = 0,
  'ALTER TABLE nx_order ADD COLUMN payment_status VARCHAR(32) NOT NULL DEFAULT ''PENDING'' AFTER payment_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'order_status') = 0,
  'ALTER TABLE nx_order ADD COLUMN order_status VARCHAR(32) NOT NULL DEFAULT ''CREATED'' AFTER payment_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'activation_status') = 0,
  'ALTER TABLE nx_order ADD COLUMN activation_status VARCHAR(32) NOT NULL DEFAULT ''WAITING_PAYMENT'' AFTER order_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'paid_at') = 0,
  'ALTER TABLE nx_order ADD COLUMN paid_at DATETIME(6) NULL AFTER activation_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'deleted') > 0
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'is_deleted') = 0,
  'ALTER TABLE nx_order CHANGE COLUMN deleted is_deleted TINYINT NOT NULL DEFAULT 0',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND COLUMN_NAME = 'is_deleted') = 0,
  'ALTER TABLE nx_order ADD COLUMN is_deleted TINYINT NOT NULL DEFAULT 0',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_order' AND INDEX_NAME = 'idx_order_status') = 0,
  'ALTER TABLE nx_order ADD INDEX idx_order_status (order_status, payment_status)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND INDEX_NAME = 'uk_payment_no') = 0,
  'ALTER TABLE nx_payment_record ADD UNIQUE KEY uk_payment_no (payment_no)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND INDEX_NAME = 'uk_payment_provider_id') = 0,
  'ALTER TABLE nx_payment_record ADD UNIQUE KEY uk_payment_provider_id (provider, provider_payment_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND INDEX_NAME = 'idx_payment_user_status') = 0,
  'ALTER TABLE nx_payment_record ADD INDEX idx_payment_user_status (user_id, payment_status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND COLUMN_NAME = 'reconcile_attempts') = 0,
  'ALTER TABLE nx_payment_record ADD COLUMN reconcile_attempts INT NOT NULL DEFAULT 0 AFTER failure_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND COLUMN_NAME = 'last_reconcile_at') = 0,
  'ALTER TABLE nx_payment_record ADD COLUMN last_reconcile_at DATETIME NULL AFTER reconcile_attempts',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND COLUMN_NAME = 'next_reconcile_at') = 0,
  'ALTER TABLE nx_payment_record ADD COLUMN next_reconcile_at DATETIME NULL AFTER last_reconcile_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND COLUMN_NAME = 'last_reconcile_error') = 0,
  'ALTER TABLE nx_payment_record ADD COLUMN last_reconcile_error VARCHAR(512) NULL AFTER next_reconcile_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND COLUMN_NAME = 'expired_at') = 0,
  'ALTER TABLE nx_payment_record ADD COLUMN expired_at DATETIME NULL AFTER last_reconcile_error',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_record' AND INDEX_NAME = 'idx_payment_reconcile_due') = 0,
  'ALTER TABLE nx_payment_record ADD INDEX idx_payment_reconcile_due (payment_status, next_reconcile_at, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_payment_record_positive_amount') = 0,
  'ALTER TABLE nx_payment_record ADD CONSTRAINT chk_payment_record_positive_amount CHECK (amount_usdt > 0 OR (amount_usdt = 0 AND provider = ''VOUCHER'' AND currency = ''USDT''))',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_payment_callback_event' AND INDEX_NAME = 'uk_payment_callback_event') = 0,
  'ALTER TABLE nx_payment_callback_event ADD UNIQUE KEY uk_payment_callback_event (provider, provider_event_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_trade_in_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  trade_in_no VARCHAR(96) NOT NULL,
  source_device_id BIGINT NOT NULL,
  target_product_id BIGINT NOT NULL,
  valuation_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_trade_in_no (trade_in_no),
  KEY idx_trade_in_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_behavior_page_catalog (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  route VARCHAR(160) NOT NULL,
  title_zh VARCHAR(80) NOT NULL,
  page_level TINYINT NOT NULL,
  parent_l1 VARCHAR(160) NOT NULL,
  parent_l2 VARCHAR(160) NOT NULL,
  tracked TINYINT NOT NULL DEFAULT 1,
  source_revision VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_behavior_page_route(route),
  KEY idx_behavior_page_level(page_level,tracked,is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_behavior_event_fact (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_id VARCHAR(64) NOT NULL,
  client_event_id CHAR(32) NOT NULL,
  dedupe_key CHAR(64) NOT NULL,
  fingerprint CHAR(64) NOT NULL,
  event_name VARCHAR(64) NOT NULL,
  session_hash CHAR(64) NOT NULL,
  actor_hash CHAR(64) NOT NULL,
  route VARCHAR(160) NOT NULL,
  page_level TINYINT NOT NULL,
  parent_l1 VARCHAR(160) NOT NULL,
  parent_l2 VARCHAR(160) NOT NULL,
  dwell_ms BIGINT NULL,
  x_norm DECIMAL(6,4) NULL,
  y_norm DECIMAL(6,4) NULL,
  zone VARCHAR(16) NULL,
  element_id VARCHAR(64) NULL,
  device_type VARCHAR(16) NOT NULL,
  locale VARCHAR(16) NOT NULL,
  occurred_at DATETIME(3) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_behavior_event_id(event_id),
  UNIQUE KEY uk_behavior_client_event_id(client_event_id),
  UNIQUE KEY uk_behavior_event_dedupe(dedupe_key),
  KEY idx_behavior_event_window(event_name,occurred_at,device_type,locale),
  KEY idx_behavior_event_route(route,occurred_at),
  KEY idx_behavior_event_session(session_hash,occurred_at),
  KEY idx_behavior_retention_batch(occurred_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_outbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_id VARCHAR(64) NOT NULL,
  aggregate_type VARCHAR(64) NOT NULL,
  aggregate_id VARCHAR(128) NOT NULL,
  event_type VARCHAR(96) NOT NULL,
  event_name VARCHAR(128) NULL,
  family_key VARCHAR(32) NULL,
  event_ts DATETIME(3) NULL,
  phase VARCHAR(32) NULL,
  account_age_months INT NOT NULL DEFAULT 0,
  cohort VARCHAR(16) NULL,
  is_server_authoritative TINYINT NOT NULL DEFAULT 0,
  schema_revision INT NULL,
  schema_registered TINYINT NOT NULL DEFAULT 0,
  analytics_event TINYINT NOT NULL DEFAULT 0,
  payload JSON NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  retry_count INT NOT NULL DEFAULT 0,
  next_retry_at DATETIME NULL,
  published_at DATETIME NULL,
  last_error VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_outbox_event_id (event_id),
  KEY idx_event_outbox_status_next (status, next_retry_at, id),
  KEY idx_event_outbox_aggregate (aggregate_type, aggregate_id),
  KEY idx_event_outbox_type_time (event_type, created_at),
  KEY idx_event_outbox_a4_time (analytics_event, schema_registered, event_ts),
  KEY idx_event_outbox_a4_family (family_key, event_ts),
  KEY idx_event_outbox_a4_name (event_name, event_ts),
  KEY idx_event_outbox_retention_batch (analytics_event,status,event_ts,is_deleted,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_genesis_emission_batch (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  batch_no VARCHAR(64) NOT NULL,
  snapshot_at DATETIME NOT NULL,
  daily_rate_pct DECIMAL(10,6) NULL DEFAULT NULL,
  holder_count INT NOT NULL DEFAULT 0,
  total_amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(24) NOT NULL DEFAULT 'PROCESSING',
  operator VARCHAR(96) NOT NULL,
  reason VARCHAR(200) NOT NULL,
  decision_ref VARCHAR(128) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_emission_batch (batch_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_genesis_emission_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  batch_no VARCHAR(64) NOT NULL,
  holding_no VARCHAR(128) NOT NULL,
  user_id BIGINT NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  rate_applied_pct DECIMAL(10,6) NULL DEFAULT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
  wallet_ledger_id BIGINT NULL,
  paid_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_emission_item (batch_no,holding_no),
  KEY idx_genesis_emission_user (user_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_treasury_legacy_lock_liability (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  liability_no VARCHAR(64) NOT NULL,
  source_ref VARCHAR(128) NOT NULL,
  principal_usdt DECIMAL(24,6) NOT NULL DEFAULT 0,
  accrued_interest_usdt DECIMAL(24,6) NOT NULL DEFAULT 0,
  maturity_at DATETIME NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  source_note VARCHAR(512) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_d3_legacy_lock_liability_no (liability_no),
  UNIQUE KEY uk_d3_legacy_lock_source_ref (source_ref),
  KEY idx_d3_legacy_lock_status_maturity (status, maturity_at, is_deleted),
  CONSTRAINT chk_d3_legacy_lock_amount CHECK (principal_usdt >= 0 AND accrued_interest_usdt >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D1 使用支付商独立流水与平台钱包账本对账；不得再从同一订单表同时派生两侧金额。
CREATE TABLE IF NOT EXISTS nx_topup_provider_statement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ingestion_event_id VARCHAR(128) NULL,
  payload_hash CHAR(64) NULL,
  statement_no VARCHAR(96) NOT NULL,
  provider VARCHAR(32) NOT NULL,
  channel_code VARCHAR(64) NOT NULL,
  provider_reference VARCHAR(128) NOT NULL,
  user_id BIGINT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  statement_status VARCHAR(32) NOT NULL,
  evidence_ref VARCHAR(128) NULL,
  observed_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_provider_statement_no (statement_no),
  UNIQUE KEY uk_topup_provider_reference (provider, provider_reference),
  UNIQUE KEY uk_topup_provider_ingestion_event (ingestion_event_id),
  KEY idx_topup_provider_channel_time (channel_code, observed_at),
  CONSTRAINT chk_topup_provider_amount CHECK (amount_usdt > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_card_admission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  admission_event_id VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  card_bin VARCHAR(16) NOT NULL,
  client_ip VARCHAR(64) NOT NULL,
  device_fingerprint VARCHAR(128) NOT NULL,
  provider VARCHAR(32) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  fee_amount_usdt DECIMAL(18,6) NOT NULL,
  fee_rate_pct DECIMAL(9,6) NOT NULL,
  three_ds_status VARCHAR(16) NOT NULL,
  decision VARCHAR(16) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  expires_at DATETIME NOT NULL,
  settlement_event_id VARCHAR(128) NULL,
  failure_event_id VARCHAR(128) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_card_admission_event (admission_event_id),
  UNIQUE KEY uk_topup_card_admission_order (order_no),
  UNIQUE KEY uk_topup_card_admission_settlement (settlement_event_id),
  UNIQUE KEY uk_topup_card_admission_failure (failure_event_id),
  KEY idx_topup_card_admission_order (order_no, user_id, decision, expires_at),
  CONSTRAINT chk_topup_card_admission_decision CHECK (decision IN ('ALLOWED','DENIED')),
  CONSTRAINT chk_topup_card_admission_amounts CHECK (
    amount_usdt > 0 AND fee_amount_usdt >= 0 AND fee_rate_pct >= 0),
  CONSTRAINT chk_topup_card_admission_3ds CHECK (three_ds_status IN ('AUTHENTICATED','EXEMPTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_card_settlement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  settlement_event_id VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  admission_event_id VARCHAR(128) NOT NULL,
  payment_no VARCHAR(96) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  provider VARCHAR(32) NOT NULL,
  provider_payment_id VARCHAR(128) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  fee_amount_usdt DECIMAL(18,6) NOT NULL,
  fee_rate_pct DECIMAL(9,6) NOT NULL,
  status VARCHAR(16) NOT NULL,
  wallet_balance_after DECIMAL(18,6) NULL,
  cumulative_deposit_after DECIMAL(18,6) NULL,
  fee_buffer_balance_after DECIMAL(18,6) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_card_settlement_event (settlement_event_id),
  UNIQUE KEY uk_topup_card_settlement_payment (payment_no),
  UNIQUE KEY uk_topup_card_settlement_order (order_no),
  UNIQUE KEY uk_topup_card_settlement_provider (provider, provider_payment_id),
  KEY idx_topup_card_settlement_order (order_no, user_id, status),
  CONSTRAINT chk_topup_card_settlement_amounts CHECK (
    amount_usdt > 0 AND fee_amount_usdt >= 0 AND fee_rate_pct >= 0),
  CONSTRAINT chk_topup_card_settlement_status CHECK (status IN ('PROCESSING','SETTLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_card_failure_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  failure_event_id VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  admission_event_id VARCHAR(128) NOT NULL,
  payment_no VARCHAR(96) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  provider VARCHAR(32) NOT NULL,
  provider_payment_id VARCHAR(128) NOT NULL,
  failure_status VARCHAR(16) NOT NULL,
  failure_reason VARCHAR(255) NOT NULL,
  occurred_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_card_failure_event (failure_event_id),
  UNIQUE KEY uk_topup_card_failure_payment (payment_no),
  UNIQUE KEY uk_topup_card_failure_order (order_no),
  UNIQUE KEY uk_topup_card_failure_provider (provider, provider_payment_id),
  KEY idx_topup_card_failure_risk (failure_status, occurred_at),
  CONSTRAINT chk_topup_card_failure_status CHECK (failure_status IN ('FAILED','DECLINED','EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_card_chargeback_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  chargeback_event_id VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  payment_no VARCHAR(96) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  provider VARCHAR(32) NOT NULL,
  provider_payment_id VARCHAR(128) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  chargeback_status VARCHAR(32) NOT NULL,
  chargeback_reason VARCHAR(255) NOT NULL,
  evidence_ref VARCHAR(128) NOT NULL,
  occurred_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_chargeback_event (chargeback_event_id),
  KEY idx_topup_chargeback_payment (payment_no, occurred_at),
  KEY idx_topup_chargeback_provider (provider, provider_payment_id, occurred_at),
  CONSTRAINT chk_topup_chargeback_event_amount CHECK (amount_usdt > 0),
  CONSTRAINT chk_topup_chargeback_event_status CHECK (
    chargeback_status IN ('CHARGEBACK','DISPUTED','CHARGEBACK_REVIEW'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_fee_buffer_account (
  id TINYINT PRIMARY KEY,
  balance_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  CONSTRAINT chk_topup_fee_buffer_balance CHECK (balance_usdt >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO nx_topup_fee_buffer_account(id, balance_usdt, version)
VALUES (1, 0, 0) ON DUPLICATE KEY UPDATE id=VALUES(id);

CREATE TABLE IF NOT EXISTS nx_topup_fee_buffer_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  entry_no VARCHAR(96) NOT NULL,
  biz_no VARCHAR(96) NOT NULL,
  direction VARCHAR(8) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  balance_after_usdt DECIMAL(18,6) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  operator VARCHAR(96) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_fee_buffer_entry (entry_no),
  UNIQUE KEY uk_topup_fee_buffer_idem (idempotency_key),
  KEY idx_topup_fee_buffer_biz (biz_no, created_at),
  CONSTRAINT chk_topup_fee_buffer_amount CHECK (amount_usdt > 0 AND balance_after_usdt >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_chargeback_recovery (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  recovery_no VARCHAR(96) NOT NULL,
  case_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL,
  recovered_usdt DECIMAL(18,6) NOT NULL,
  wallet_shortfall_usdt DECIMAL(18,6) NOT NULL,
  fee_buffer_required_usdt DECIMAL(18,6) NOT NULL,
  fee_buffer_deducted_usdt DECIMAL(18,6) NOT NULL,
  fee_buffer_shortfall_usdt DECIMAL(18,6) NOT NULL,
  cumulative_before_usdt DECIMAL(18,6) NOT NULL,
  cumulative_after_usdt DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL,
  evidence_ref VARCHAR(128) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  operator VARCHAR(96) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  ledger_biz_no VARCHAR(96) NULL,
  risk_signal_no VARCHAR(96) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_chargeback_recovery_no (recovery_no),
  UNIQUE KEY uk_topup_chargeback_case (case_no),
  UNIQUE KEY uk_topup_chargeback_idem (idempotency_key),
  KEY idx_topup_chargeback_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_topup_risk_lock (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  target_type VARCHAR(16) NOT NULL,
  target_value VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL,
  source VARCHAR(16) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  locked_until DATETIME NOT NULL,
  created_by VARCHAR(96) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_topup_risk_target (target_type, target_value),
  KEY idx_topup_risk_active (status, locked_until),
  CONSTRAINT chk_topup_risk_target_type CHECK (target_type IN ('BIN','IP','DEVICE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- C5 会话撤销及短锁/长锁使用独立权限；客服只获得会话撤销和短锁处置能力。
INSERT INTO nx_admin_permission
  (permission_code,permission_name,resource_type,resource_path,perm_type,amplifies,status,is_deleted)
VALUES
  ('user_c5_session_revoke_one','C5 踢线(单会话)','API','/users/security','HIGH',0,1,0),
  ('user_c5_session_revoke_all','C5 全部踢线','API','/users/security','HIGH',0,1,0),
  ('user_c5_unlock_short','C5 解除短锁','API','/users/security','HIGH',0,1,0),
  ('user_c5_unlock_long','C5 解除长锁','API','/users/security','HIGH',0,1,0)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),resource_path=VALUES(resource_path),
  perm_type=VALUES(perm_type),amplifies=VALUES(amplifies),status=1,is_deleted=0;

INSERT IGNORE INTO nx_admin_role_permission (role_id,permission_id)
SELECT r.id,p.id FROM nx_admin_role r JOIN nx_admin_permission p
 WHERE r.role_code IN ('SUPER_ADMIN','RISK','SUPPORT')
   AND p.permission_code IN ('user_c5_session_revoke_one','user_c5_session_revoke_all')
   AND r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0;

INSERT IGNORE INTO nx_admin_role_permission (role_id,permission_id)
SELECT r.id,p.id FROM nx_admin_role r JOIN nx_admin_permission p
 WHERE r.role_code IN ('SUPER_ADMIN','RISK','SUPPORT')
   AND p.permission_code='user_c5_unlock_short'
   AND r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0;

INSERT IGNORE INTO nx_admin_role_permission (role_id,permission_id)
SELECT r.id,p.id FROM nx_admin_role r JOIN nx_admin_permission p
 WHERE r.role_code IN ('SUPER_ADMIN','RISK')
   AND p.permission_code='user_c5_unlock_long'
   AND r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0;

CREATE TABLE IF NOT EXISTS nx_event_schema_revision (
  id TINYINT PRIMARY KEY,
  current_revision INT NOT NULL,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_schema_registry (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_name VARCHAR(128) NOT NULL,
  owner_domain VARCHAR(32) NOT NULL,
  family_key VARCHAR(32) NOT NULL,
  producer VARCHAR(32) NOT NULL,
  consumers VARCHAR(255) NOT NULL DEFAULT '',
  is_server_authoritative TINYINT NOT NULL,
  sampling_policy VARCHAR(96) NOT NULL,
  current_revision INT NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_by VARCHAR(128) NOT NULL,
  updated_by VARCHAR(128) NULL,
  reason VARCHAR(200) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_schema_name (event_name),
  KEY idx_event_schema_domain_status (owner_domain, status, is_deleted),
  KEY idx_event_schema_family_status (family_key, status, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_schema_property (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  schema_id BIGINT NOT NULL,
  property_name VARCHAR(64) NOT NULL,
  property_type VARCHAR(32) NOT NULL,
  pii TINYINT NOT NULL DEFAULT 0,
  required_field TINYINT NOT NULL DEFAULT 1,
  registry_revision INT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_schema_property (schema_id, property_name),
  KEY idx_event_schema_property_revision (registry_revision),
  CONSTRAINT fk_event_schema_property_schema FOREIGN KEY (schema_id) REFERENCES nx_event_schema_registry(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_domain_extension (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  domain_name VARCHAR(32) NOT NULL,
  event_name VARCHAR(128) NOT NULL,
  producer VARCHAR(128) NOT NULL,
  consumer VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'REGISTERED',
  created_by VARCHAR(128) NOT NULL,
  reason VARCHAR(200) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_domain_extension (domain_name, event_name),
  KEY idx_event_domain_extension_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_consumer_delivery (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_id VARCHAR(64) NOT NULL,
  consumer_group VARCHAR(128) NOT NULL,
  topic VARCHAR(128) NOT NULL,
  msg_id VARCHAR(128) NULL,
  event_type VARCHAR(96) NOT NULL DEFAULT 'UNKNOWN',
  aggregate_type VARCHAR(64) NULL,
  aggregate_id VARCHAR(128) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PROCESSING',
  attempt_count INT NOT NULL DEFAULT 0,
  rocketmq_reconsume_times INT NOT NULL DEFAULT 0,
  next_retry_at DATETIME NULL,
  processed_at DATETIME NULL,
  dead_at DATETIME NULL,
  created_commissions INT NOT NULL DEFAULT 0,
  last_error VARCHAR(512) NULL,
  first_seen_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  last_seen_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_consumer_event_group (event_id, consumer_group),
  KEY idx_event_consumer_status_time (consumer_group, status, updated_at),
  KEY idx_event_consumer_topic_status (topic, status, updated_at),
  KEY idx_event_consumer_aggregate (aggregate_type, aggregate_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_idempotency_record (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  scope VARCHAR(96) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PROCESSING',
  origin_admin_id BIGINT NULL,
  origin_method VARCHAR(12) NULL,
  origin_path VARCHAR(512) NULL,
  origin_target VARCHAR(512) NULL,
  origin_targets JSON NULL,
  origin_read_authority VARCHAR(96) NULL,
  rollback_confirmed TINYINT NOT NULL DEFAULT 0,
  response_json JSON NULL,
  error_message VARCHAR(512) NULL,
  expires_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_idem_scope_key (scope, idempotency_key),
  KEY idx_admin_idem_origin_state (scope, origin_method, origin_path(128), status, is_deleted),
  KEY idx_admin_idem_expires (expires_at),
  KEY idx_admin_idem_status (status, updated_at),
  KEY idx_admin_idem_status_expires_deleted (status, expires_at, is_deleted),
  KEY idx_admin_idem_expiry_claim (status, is_deleted, expires_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_command_investigation (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  original_record_id BIGINT NOT NULL,
  scope VARCHAR(96) NOT NULL,
  command_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  original_method VARCHAR(12) NOT NULL,
  original_path VARCHAR(512) NOT NULL,
  original_target VARCHAR(512) NULL,
  original_targets JSON NULL,
  original_admin_id BIGINT NOT NULL,
  investigator_id BIGINT NOT NULL,
  investigated_at DATETIME NOT NULL,
  requested_conclusion VARCHAR(32) NOT NULL,
  conclusion VARCHAR(32) NOT NULL,
  evidence_reference VARCHAR(512) NOT NULL,
  evidence_type VARCHAR(96) NOT NULL,
  fact_type VARCHAR(96) NULL,
  fact_id VARCHAR(255) NULL,
  fact_action VARCHAR(160) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_command_investigation_original (original_record_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_audit_log (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  trace_id VARCHAR(128) NULL,
  service_name VARCHAR(96) NOT NULL,
  action VARCHAR(96) NOT NULL,
  resource_type VARCHAR(64) NOT NULL,
  resource_id VARCHAR(128) NULL,
  biz_no VARCHAR(128) NULL,
  user_id BIGINT NULL,
  actor_id BIGINT NULL,
  actor_type VARCHAR(32) NULL,
  actor_username VARCHAR(128) NULL,
  client_ip VARCHAR(64) NULL,
  method VARCHAR(16) NULL,
  path VARCHAR(255) NULL,
  result VARCHAR(32) NOT NULL DEFAULT 'SUCCESS',
  risk_level VARCHAR(32) NOT NULL DEFAULT 'INFO',
  detail_json JSON NULL,
  retention_policy_months INT NULL COMMENT 'Null for legacy or retention-executor audit rows',
  expire_at DATETIME(3) NULL COMMENT 'Assigned only when the audit row is newly written',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_audit_trace (trace_id, created_at),
  KEY idx_audit_action_time (action, created_at),
  KEY idx_audit_resource (resource_type, resource_id, created_at),
  KEY idx_audit_biz_no (biz_no, created_at),
  KEY idx_audit_user_time (user_id, created_at),
  KEY idx_audit_actor_time (actor_id, created_at),
  KEY idx_audit_expiry_batch (expire_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_audit_log_archive (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  original_audit_id BIGINT NOT NULL,
  retention_policy_months INT NOT NULL,
  expire_at DATETIME(3) NOT NULL,
  original_created_at DATETIME(3) NOT NULL,
  cold_payload JSON NOT NULL,
  content_sha256 CHAR(64) NOT NULL,
  archived_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_audit_archive_original (original_audit_id),
  KEY idx_audit_archive_expiry (expire_at, original_audit_id),
  KEY idx_audit_archive_digest (content_sha256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Append-only A2 cold archive; no update/delete application API';

CREATE TABLE IF NOT EXISTS nx_audit_operation_ticket (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  operation_id VARCHAR(64) NOT NULL,
  action VARCHAR(160) NOT NULL,
  object_text VARCHAR(255) NOT NULL,
  before_value VARCHAR(1024) NOT NULL,
  after_value VARCHAR(1024) NOT NULL,
  operator_name VARCHAR(128) NOT NULL,
  operator_role VARCHAR(80) NOT NULL,
  operation_type VARCHAR(32) NOT NULL,
  amplifies TINYINT NOT NULL DEFAULT 0,
  sos TINYINT NOT NULL DEFAULT 0,
  time_label VARCHAR(32) NOT NULL,
  mine TINYINT NOT NULL DEFAULT 0,
  role_gate VARCHAR(255) NOT NULL,
  reason VARCHAR(512) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'pending',
  decision_reason VARCHAR(512) NULL,
  decided_at DATETIME NULL,
  command_json MEDIUMTEXT NULL COMMENT '结构化回放指令 {domain,op,params}',
  source_domain VARCHAR(8) NOT NULL DEFAULT 'A' COMMENT 'A2 row-level visibility domain',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_audit_operation_ticket_no (operation_id),
  KEY idx_audit_operation_ticket_status (status, created_at),
  KEY idx_audit_operation_ticket_type (operation_type, status),
  KEY idx_audit_operation_ticket_domain (source_domain, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_audit_operation_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  operation_id VARCHAR(64) NOT NULL,
  action VARCHAR(160) NOT NULL,
  status VARCHAR(32) NOT NULL,
  chain_text VARCHAR(255) NOT NULL,
  time_label VARCHAR(32) NOT NULL,
  note VARCHAR(512) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_audit_operation_history_no (operation_id),
  KEY idx_audit_operation_history_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_audit_confirm_category (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  category_name VARCHAR(80) NOT NULL,
  examples VARCHAR(512) NOT NULL,
  role_gate VARCHAR(255) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_audit_confirm_category_name (category_name),
  KEY idx_audit_confirm_category_order (sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_maker_checker_task (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  action_type VARCHAR(64) NOT NULL,
  resource_type VARCHAR(64) NOT NULL,
  resource_id VARCHAR(128) NULL,
  title VARCHAR(160) NOT NULL,
  detail VARCHAR(512) NULL,
  payload_json JSON NULL,
  maker VARCHAR(128) NOT NULL,
  checker VARCHAR(128) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  reason VARCHAR(512) NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_mc_status_time (status, created_at),
  KEY idx_mc_resource (resource_type, resource_id, created_at),
  KEY idx_mc_maker_time (maker, created_at),
  KEY idx_mc_checker_time (checker, reviewed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_device (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  source_order_no VARCHAR(96) NULL,
  product_id BIGINT NULL,
  product_code VARCHAR(64) NULL,
  product_tier VARCHAR(32) NULL,
  instance_no VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  device_type VARCHAR(32) NOT NULL,
  generation INT NOT NULL DEFAULT 1,
  gpu_model VARCHAR(128) NULL,
  vram_total_gb INT NULL,
  base_power_w DECIMAL(18,6) NOT NULL DEFAULT 0,
  dc_location VARCHAR(128) NULL,
  price_usdt_snapshot DECIMAL(18,6) NOT NULL DEFAULT 0,
  ownership_status VARCHAR(32) NOT NULL DEFAULT 'OWNED',
  source_channel VARCHAR(32) NOT NULL DEFAULT 'ORDER',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(96) NOT NULL DEFAULT '',
  status VARCHAR(32) NOT NULL,
  hashrate DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  last_seen_at DATETIME NULL,
  purchased_at DATETIME NULL,
  activated_at DATETIME NULL,
  deactivated_at DATETIME NULL,
  pending_deactivate TINYINT NOT NULL DEFAULT 0,
  row_version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_device_instance_no (instance_no),
  KEY idx_user_device_user (user_id),
  KEY idx_user_device_scope (user_id, source_environment, run_id, is_deleted),
  KEY idx_user_device_product_code (product_code),
  KEY idx_user_device_ownership (ownership_status, created_at),
  KEY idx_user_device_order (source_order_no),
  KEY idx_user_device_status (status, last_seen_at),
  KEY idx_user_device_active (user_id, activated_at, status),
  CONSTRAINT chk_user_device_environment CHECK (source_environment IN ('PRODUCTION','SANDBOX')),
  CONSTRAINT chk_user_device_scope CHECK (
    (source_environment='PRODUCTION' AND run_id='') OR
    (source_environment='SANDBOX' AND CHAR_LENGTH(run_id) BETWEEN 8 AND 96)
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_withdrawal_attempt_control (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL,
  withdrawal_no VARCHAR(96) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_withdrawal_attempt_user_key (user_id,idempotency_key),
  KEY idx_withdrawal_attempt_status (status,updated_at),
  CONSTRAINT chk_withdrawal_attempt_status CHECK (status IN ('ACTIVE','COMMITTED','ABANDONED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_compute_share_enrollment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  enrollment_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  requested_gpu_model VARCHAR(128) NOT NULL,
  pairing_code_hash CHAR(64) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  device_instance_no VARCHAR(64) NULL,
  user_device_id BIGINT NULL,
  expires_at DATETIME(6) NOT NULL,
  claimed_at DATETIME(6) NULL,
  row_version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_compute_share_enrollment_no (enrollment_no),
  UNIQUE KEY uk_compute_share_enrollment_device (device_instance_no),
  KEY idx_compute_share_enrollment_user (user_id, status, expires_at),
  KEY idx_compute_share_enrollment_device_id (user_device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_trial_claim (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  claim_no VARCHAR(96) NOT NULL,
  client_request_no VARCHAR(96) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'CLAIMED',
  user_device_id BIGINT NULL,
  payment_method_id BIGINT NULL,
  device_name VARCHAR(128) NOT NULL,
  duration_days INT NOT NULL DEFAULT 3,
  daily_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  seats_left_today INT NOT NULL DEFAULT 0,
  offset_cap_usdt DECIMAL(18,6) NULL DEFAULT NULL,
  price_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  claimed_at DATETIME NOT NULL,
  expires_at DATETIME NOT NULL,
  quota_snapshot VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_trial_claim_user_once (user_id),
  UNIQUE KEY uk_trial_claim_no (claim_no),
  KEY idx_trial_claim_user (user_id, status, created_at),
  KEY idx_trial_claim_device (user_device_id),
  KEY idx_trial_claim_payment_method (payment_method_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_trial_claim' AND COLUMN_NAME = 'payment_method_id') = 0,
  'ALTER TABLE nx_trial_claim ADD COLUMN payment_method_id BIGINT NULL AFTER user_device_id', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'row_version') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN row_version BIGINT NOT NULL DEFAULT 0 AFTER pending_deactivate',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_trial_claim' AND INDEX_NAME = 'idx_trial_claim_payment_method') = 0,
  'ALTER TABLE nx_trial_claim ADD INDEX idx_trial_claim_payment_method (payment_method_id, status)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Existing active trials are conservatively attached to the default bound card.
-- If older data has no explicit relation, only that default card is guarded.
UPDATE nx_trial_claim trial
LEFT JOIN nx_wallet_bank_card linked_card
  ON linked_card.id = trial.payment_method_id
 AND linked_card.user_id = trial.user_id
 AND linked_card.status IN ('BOUND','ACTIVE')
 AND linked_card.is_deleted = 0
SET trial.payment_method_id = NULL, trial.updated_at = NOW()
WHERE trial.payment_method_id IS NOT NULL AND linked_card.id IS NULL
  AND trial.is_deleted = 0
  AND UPPER(trial.status) IN ('CLAIMED','ACTIVE','GRACE','EXTENDED');

UPDATE nx_trial_claim trial
JOIN nx_wallet_bank_card card ON card.id = (
  SELECT candidate.id FROM nx_wallet_bank_card candidate
   WHERE candidate.user_id = trial.user_id
     AND candidate.status IN ('BOUND','ACTIVE') AND candidate.is_deleted = 0
   ORDER BY candidate.is_default DESC, candidate.created_at ASC, candidate.id ASC
   LIMIT 1
)
SET trial.payment_method_id = card.id, trial.updated_at = NOW()
WHERE trial.payment_method_id IS NULL AND trial.is_deleted = 0
  AND UPPER(trial.status) IN ('CLAIMED','ACTIVE','GRACE','EXTENDED');

-- Writers outside this module may create trial claims directly. Capture the exact
-- card chosen at claim time in the database boundary instead of recomputing it later.
DROP TRIGGER IF EXISTS trg_trial_claim_bind_payment_method;
CREATE TRIGGER trg_trial_claim_bind_payment_method
BEFORE INSERT ON nx_trial_claim
FOR EACH ROW
SET NEW.payment_method_id = COALESCE((
  SELECT explicit_card.id FROM nx_wallet_bank_card explicit_card
   WHERE explicit_card.id = NEW.payment_method_id
     AND explicit_card.user_id = NEW.user_id
     AND explicit_card.status IN ('BOUND','ACTIVE')
     AND explicit_card.is_deleted = 0
   LIMIT 1
), (
  SELECT card.id FROM nx_wallet_bank_card card
   WHERE card.user_id = NEW.user_id
     AND card.status IN ('BOUND','ACTIVE') AND card.is_deleted = 0
   ORDER BY card.is_default DESC, card.created_at ASC, card.id ASC
   LIMIT 1
));

CREATE TABLE IF NOT EXISTS nx_growth_trial_policy (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  policy_key VARCHAR(64) NOT NULL,
  policy_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  current_value VARCHAR(128) NOT NULL DEFAULT '',
  value_type VARCHAR(32) NOT NULL DEFAULT 'STRING',
  hot TINYINT NOT NULL DEFAULT 0,
  section VARCHAR(32) NOT NULL DEFAULT 'live',
  server_only TINYINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_trial_policy_key (policy_key),
  KEY idx_growth_trial_policy_order (is_deleted, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_trial_gate (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  gate_key VARCHAR(64) NOT NULL,
  gate_name VARCHAR(128) NOT NULL,
  note VARCHAR(512) NULL,
  sort_order INT NOT NULL DEFAULT 100,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_trial_gate_key (gate_key),
  KEY idx_growth_trial_gate_order (status, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_checkin_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  rule_key VARCHAR(64) NOT NULL,
  rule_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  current_value VARCHAR(128) NOT NULL DEFAULT '',
  value_type VARCHAR(32) NOT NULL DEFAULT 'STRING',
  hot TINYINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_checkin_rule_key (rule_key),
  KEY idx_growth_checkin_rule_order (is_deleted, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_wheel_tier (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tier_name VARCHAR(128) NOT NULL,
  reward_name VARCHAR(128) NOT NULL,
  probability_pct DECIMAL(8,4) NOT NULL DEFAULT 0,
  real_outflow TINYINT NOT NULL DEFAULT 0,
  reward_kind VARCHAR(64) NOT NULL DEFAULT '',
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  voucher_id VARCHAR(80) NULL,
  daily_stock INT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 100,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_wheel_tier_name (tier_name),
  KEY idx_growth_wheel_tier_order (status, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_wheel_guard (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  guard_key VARCHAR(64) NOT NULL,
  guard_label VARCHAR(128) NOT NULL,
  guard_value VARCHAR(255) NOT NULL DEFAULT '',
  note VARCHAR(512) NULL,
  sort_order INT NOT NULL DEFAULT 100,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_wheel_guard_key (guard_key),
  KEY idx_growth_wheel_guard_order (status, sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_promo_banner (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  banner_code VARCHAR(64) NOT NULL,
  base_reward VARCHAR(64) NULL,
  multiplier VARCHAR(32) NULL,
  countdown_days INT NULL,
  countdown_hours INT NULL,
  target_device VARCHAR(128) NULL,
  target_daily VARCHAR(64) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'active',
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_promo_banner_code (banner_code),
  KEY idx_growth_promo_banner_status (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_growth_promo_banner
  (banner_code, base_reward, multiplier, countdown_days, countdown_hours,
   target_device, target_daily, status, sort_order, created_at, updated_at, is_deleted)
VALUES
  ('HOME_WEEKLY_UPSELL', '800', '1.5', 4, 12, 'UVELBox Pro', '1.50',
   'paused', 10, NOW(), NOW(), 0)
ON DUPLICATE KEY UPDATE banner_code = VALUES(banner_code);

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'source_order_no') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN source_order_no VARCHAR(96) NULL AFTER user_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'product_id') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN product_id BIGINT NULL AFTER source_order_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'product_code') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN product_code VARCHAR(64) NULL AFTER product_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'product_tier') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN product_tier VARCHAR(32) NULL AFTER product_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'device_type') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN device_type VARCHAR(32) NOT NULL DEFAULT ''MOBILE'' AFTER name',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'generation') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN generation INT NOT NULL DEFAULT 1 AFTER device_type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'gpu_model') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN gpu_model VARCHAR(128) NULL AFTER generation',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'vram_total_gb') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN vram_total_gb INT NULL AFTER gpu_model',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'base_power_w') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN base_power_w DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER vram_total_gb',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'dc_location') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN dc_location VARCHAR(128) NULL AFTER base_power_w',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'price_usdt_snapshot') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN price_usdt_snapshot DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER dc_location',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'ownership_status') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN ownership_status VARCHAR(32) NOT NULL DEFAULT ''OWNED'' AFTER price_usdt_snapshot',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'source_channel') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN source_channel VARCHAR(32) NOT NULL DEFAULT ''ORDER'' AFTER ownership_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'hashrate') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN hashrate DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'purchased_at') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN purchased_at DATETIME NULL AFTER last_seen_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'pending_deactivate') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN pending_deactivate TINYINT NOT NULL DEFAULT 0 AFTER activated_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'deactivated_at') = 0,
  'ALTER TABLE nx_user_device ADD COLUMN deactivated_at DATETIME NULL AFTER activated_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND COLUMN_NAME = 'device_id') > 0,
  'ALTER TABLE nx_user_device MODIFY COLUMN device_id BIGINT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND INDEX_NAME = 'idx_user_device_product_code') = 0,
  'ALTER TABLE nx_user_device ADD INDEX idx_user_device_product_code (product_code)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND INDEX_NAME = 'idx_user_device_ownership') = 0,
  'ALTER TABLE nx_user_device ADD INDEX idx_user_device_ownership (ownership_status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_device_runtime (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_device_id BIGINT NOT NULL,
  online_status VARCHAR(32) NOT NULL,
  region VARCHAR(64) NULL,
  country VARCHAR(64) NULL,
  city VARCHAR(64) NULL,
  latitude DECIMAL(10,6) NULL,
  longitude DECIMAL(10,6) NULL,
  gpu_usage DECIMAL(10,6) NULL,
  gpu_temp_c DECIMAL(10,6) NULL,
  gpu_power_w DECIMAL(18,6) NULL,
  vram_used_gb DECIMAL(10,3) NULL,
  battery_level INT NULL,
  is_charging TINYINT NULL,
  network_reachable TINYINT NULL,
  thermal_state VARCHAR(32) NULL,
  paused_reason VARCHAR(64) NULL,
  active_task_no VARCHAR(96) NULL,
  client_name VARCHAR(96) NULL,
  heartbeat_at DATETIME NOT NULL,
  agent_version VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_device_runtime_device (user_device_id),
  KEY idx_device_runtime_status_time (online_status, heartbeat_at),
  KEY idx_device_runtime_geo (country, city),
  KEY idx_device_runtime_heartbeat (heartbeat_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_device_lifecycle_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  scope_type VARCHAR(32) NOT NULL,
  scope_value VARCHAR(64) NULL,
  start_month INT NOT NULL DEFAULT 0,
  end_month INT NULL,
  monthly_decay_rate DECIMAL(10,6) NOT NULL DEFAULT 0,
  floor_efficiency DECIMAL(10,6) NOT NULL DEFAULT 0.22,
  exempt TINYINT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_device_lifecycle_scope (scope_type, scope_value, status),
  KEY idx_device_lifecycle_status (status, sort_order),
  CONSTRAINT chk_device_lifecycle_month CHECK (start_month >= 0 AND (end_month IS NULL OR end_month >= start_month)),
  CONSTRAINT chk_device_lifecycle_rates CHECK (
    monthly_decay_rate >= 0 AND monthly_decay_rate <= 1
    AND floor_efficiency >= 0 AND floor_efficiency <= 1
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_compute_e3_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  config_key VARCHAR(96) NOT NULL,
  config_value VARCHAR(255) NOT NULL,
  value_type VARCHAR(16) NOT NULL DEFAULT 'NUMBER',
  updated_by VARCHAR(96) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_compute_e3_config_key (config_key),
  KEY idx_compute_e3_config_sort (sort_order, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND INDEX_NAME = 'idx_user_device_status') = 0,
  'ALTER TABLE nx_user_device ADD INDEX idx_user_device_status (status, last_seen_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND INDEX_NAME = 'idx_user_device_active') = 0,
  'ALTER TABLE nx_user_device ADD INDEX idx_user_device_active (user_id, activated_at, status)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_device' AND INDEX_NAME = 'idx_user_device_order') = 0,
  'ALTER TABLE nx_user_device ADD INDEX idx_user_device_order (source_order_no)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_compute_task (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NOT NULL,
  task_type VARCHAR(64) NOT NULL,
  task_config_id VARCHAR(64) NULL,
  task_name VARCHAR(128) NULL,
  model_name VARCHAR(128) NULL,
  reward_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  required_seconds INT NOT NULL DEFAULT 60,
  task_lock_minutes INT NOT NULL DEFAULT 0,
  completion_nonce CHAR(64) NULL,
  proof_expires_at DATETIME NULL,
  proof_consumed_at DATETIME NULL,
  paused_at DATETIME NULL,
  paused_seconds BIGINT NOT NULL DEFAULT 0,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  client_name VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL,
  started_at DATETIME(6) NULL,
  worker_ack_at DATETIME NULL,
  lease_expires_at DATETIME NULL,
  attempt_count INT NOT NULL DEFAULT 1,
  max_attempts INT NOT NULL DEFAULT 3,
  next_retry_at DATETIME NULL,
  last_error VARCHAR(512) NULL,
  completed_at DATETIME(6) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_compute_task_no (task_no),
  KEY idx_compute_task_device_time (user_device_id, created_at),
  KEY idx_compute_task_user_status (user_id, status, created_at),
  KEY idx_compute_task_lease (status, lease_expires_at, created_at),
  KEY idx_compute_task_retry (status, next_retry_at, created_at),
  KEY idx_compute_task_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'worker_ack_at') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN worker_ack_at DATETIME NULL AFTER started_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'lease_expires_at') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN lease_expires_at DATETIME NULL AFTER worker_ack_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'attempt_count') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN attempt_count INT NOT NULL DEFAULT 1 AFTER lease_expires_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'max_attempts') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN max_attempts INT NOT NULL DEFAULT 3 AFTER attempt_count',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'next_retry_at') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN next_retry_at DATETIME NULL AFTER max_attempts',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND COLUMN_NAME = 'last_error') = 0,
  'ALTER TABLE nx_compute_task ADD COLUMN last_error VARCHAR(512) NULL AFTER next_retry_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND INDEX_NAME = 'idx_compute_task_user_status') = 0,
  'ALTER TABLE nx_compute_task ADD INDEX idx_compute_task_user_status (user_id, status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND INDEX_NAME = 'idx_compute_task_lease') = 0,
  'ALTER TABLE nx_compute_task ADD INDEX idx_compute_task_lease (status, lease_expires_at, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_task' AND INDEX_NAME = 'idx_compute_task_retry') = 0,
  'ALTER TABLE nx_compute_task ADD INDEX idx_compute_task_retry (status, next_retry_at, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_compute_receipt (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NULL,
  task_no VARCHAR(96) NULL,
  receipt_no VARCHAR(96) NOT NULL,
  task_type VARCHAR(64) NOT NULL,
  client_name VARCHAR(128) NOT NULL,
  reward_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  earning_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  proof_hash VARCHAR(128) NULL,
  completed_at DATETIME(6) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_receipt_no (receipt_no),
  UNIQUE KEY uk_receipt_task_no (task_no),
  KEY idx_receipt_user_time (user_id, completed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_compute_device_task_lock (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NOT NULL,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  lock_until DATETIME NOT NULL,
  last_task_no VARCHAR(96) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_compute_device_task_lock_device_env (user_device_id, source_environment),
  KEY idx_compute_device_task_lock_user (user_id, lock_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_compute_sandbox_reward (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NOT NULL,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  run_id VARCHAR(96) NOT NULL,
  receipt_no VARCHAR(96) NOT NULL,
  simulated_reward_usdt DECIMAL(18,6) NOT NULL,
  proof_hash CHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_compute_sandbox_reward_task (task_no),
  UNIQUE KEY uk_compute_sandbox_reward_receipt (receipt_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_receipt' AND COLUMN_NAME = 'id') NOT LIKE '%auto_increment%',
  'ALTER TABLE nx_compute_receipt MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_receipt' AND COLUMN_NAME = 'task_no') = 0,
  'ALTER TABLE nx_compute_receipt ADD COLUMN task_no VARCHAR(96) NULL AFTER user_device_id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_receipt' AND COLUMN_NAME = 'earning_status') = 0,
  'ALTER TABLE nx_compute_receipt ADD COLUMN earning_status VARCHAR(32) NOT NULL DEFAULT ''PENDING'' AFTER reward_nex',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_compute_receipt' AND INDEX_NAME = 'uk_receipt_task_no') = 0,
  'ALTER TABLE nx_compute_receipt ADD UNIQUE KEY uk_receipt_task_no (task_no)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_earning_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NULL,
  receipt_no VARCHAR(96) NULL,
  asset VARCHAR(16) NOT NULL,
  amount DECIMAL(18,6) NOT NULL,
  status VARCHAR(32) NOT NULL,
  wallet_posted_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_earning_event_no (event_no),
  UNIQUE KEY uk_earning_receipt_asset (receipt_no, asset),
  KEY idx_earning_user_time (user_id, created_at),
  KEY idx_earning_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_earning_event' AND INDEX_NAME = 'uk_earning_receipt_asset') = 0,
  'ALTER TABLE nx_earning_event ADD UNIQUE KEY uk_earning_receipt_asset (receipt_no, asset)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_earning_summary (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  summary_date DATE NOT NULL,
  usdt_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  nex_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_earning_summary_user_date (user_id, summary_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_earning_milestone_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  milestone_id VARCHAR(64) NOT NULL,
  label VARCHAR(128) NOT NULL,
  threshold_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 100,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_earning_milestone_rule_id (milestone_id),
  KEY idx_earning_milestone_rule_status (status, threshold_usdt, sort_order),
  CONSTRAINT chk_earning_milestone_rule_amount CHECK (threshold_usdt >= 0 AND reward_nex >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_earning_milestone (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  milestone_id VARCHAR(64) NOT NULL,
  threshold_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  event_no VARCHAR(96) NOT NULL,
  achieved_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_earning_milestone_user (user_id, milestone_id),
  KEY idx_earning_milestone_status (status, achieved_at),
  CONSTRAINT chk_earning_milestone_amount CHECK (threshold_usdt >= 0 AND reward_nex >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_earning_goal (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  target_usdt DECIMAL(18,6) NOT NULL,
  deadline_at DATETIME NOT NULL,
  achieved TINYINT NOT NULL DEFAULT 0,
  achieved_at DATETIME NULL,
  deleted_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_earning_goal_user (user_id, is_deleted, achieved, deadline_at),
  KEY idx_earning_goal_deadline (deadline_at, achieved),
  CONSTRAINT chk_earning_goal_target CHECK (target_usdt >= 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_earning_milestone' AND INDEX_NAME = 'uk_earning_milestone_user') = 0,
  'ALTER TABLE nx_earning_milestone ADD UNIQUE KEY uk_earning_milestone_user (user_id, milestone_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_team_member (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  member_user_id BIGINT NOT NULL,
  member_no VARCHAR(64) NOT NULL,
  nickname VARCHAR(64) NOT NULL,
  v_rank VARCHAR(16) NOT NULL DEFAULT 'V0',
  level INT NOT NULL,
  volume DECIMAL(18,2) NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_team_user_member (user_id, member_user_id),
  KEY idx_team_user_level (user_id, level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_member' AND INDEX_NAME = 'idx_team_user_rank') = 0,
  'ALTER TABLE nx_team_member ADD INDEX idx_team_user_rank (user_id, v_rank)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_team_ambassador_application (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  applicant_name VARCHAR(64) NOT NULL,
  region VARCHAR(64) NOT NULL,
  city VARCHAR(64) NULL,
  event_date DATE NULL,
  contact_method VARCHAR(128) NULL,
  application_reason VARCHAR(255) NULL,
  event_plan TEXT NULL,
  expected_attendees INT NOT NULL DEFAULT 0,
  current_rank VARCHAR(16) NOT NULL DEFAULT 'V0',
  requested_budget_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  kol_budget_pct DECIMAL(8,4) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(64) NOT NULL DEFAULT '',
  reviewer VARCHAR(64) NULL,
  review_reason VARCHAR(255) NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_ambassador_app_idempotency (user_id, source_environment, run_id, idempotency_key),
  KEY idx_ambassador_status_time (status, created_at),
  KEY idx_ambassador_user (user_id, status),
  KEY idx_ambassador_user_scope (user_id, source_environment, run_id, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_e1_sku_create_request (
  request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  maker_id BIGINT NOT NULL,
  business_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  operation_id VARCHAR(64) NULL,
  result_sku_id VARCHAR(64) NULL,
  result_json JSON NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_e1_sku_number_sequence (
  prefix VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  last_number SMALLINT UNSIGNED NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_b140_test_wallet_reset (
  entry_no VARCHAR(64) COLLATE utf8mb4_bin PRIMARY KEY,
  customer_id BIGINT NOT NULL UNIQUE,
  wallet_id BIGINT NOT NULL,
  original_operation_id BIGINT NOT NULL UNIQUE,
  original_receipt_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  server_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  amount DECIMAL(24,6) NOT NULL CHECK (amount > 0),
  recorded_db_utc DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_admin_device_sku (
  monthly_target_usdt DECIMAL(12,2) NULL,
  monthly_target_band_pct DECIMAL(4,1) NULL,
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  sku_id VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  tier VARCHAR(32) NULL,
  tagline VARCHAR(255) NULL,
  tagline_translations_json JSON NULL,
  badge VARCHAR(64) NULL,
  gpu VARCHAR(128) NULL,
  vram VARCHAR(64) NULL,
  hash_rate VARCHAR(64) NULL,
  power_text VARCHAR(64) NULL,
  datacenter VARCHAR(128) NULL,
  uptime VARCHAR(64) NULL,
  warranty VARCHAR(128) NULL,
  phone_daily_earn DECIMAL(18,6) NULL,
  phone_daily_earn_nex DECIMAL(18,6) NULL,
  price DECIMAL(18,4) NOT NULL DEFAULT 0,
  daily_earn DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_earn_nex DECIMAL(18,4) NOT NULL DEFAULT 0,
  share_yield_min DECIMAL(24,4) NULL,
  share_yield_max DECIMAL(24,4) NULL,
  base_rate VARCHAR(128) NULL,
  sold BIGINT NULL,
  stock_text VARCHAR(32) NOT NULL DEFAULT '0',
  rating DECIMAL(4,2) NULL,
  reviews BIGINT NULL,
  ai_image_gen_per_min BIGINT NULL,
  ai_llm_tokens_per_sec BIGINT NULL,
  ai_video_min_per_hour BIGINT NULL,
  ai_fine_tune_mins BIGINT NULL,
  ai_unlocks VARCHAR(255) NULL,
  spec_document_title VARCHAR(200) NULL,
  spec_document_url VARCHAR(2048) NULL,
  features_json TEXT NULL,
  allowed_task_type_ids_json JSON NULL,
  allowed_task_classes_json JSON NULL,
  generation INT NULL,
  lifecycle VARCHAR(32) NULL,
  superseded_by VARCHAR(64) NULL,
  tradein_discount DECIMAL(18,4) NULL,
  unlock_phase VARCHAR(32) NOT NULL DEFAULT '',
  unlock_phase_id BIGINT NULL,
  purchase_gate_json TEXT NULL,
  purchase_gate_generation BIGINT NOT NULL DEFAULT 1,
  image_asset_id VARCHAR(512) NULL,
  image_object_key VARCHAR(255) NULL,
  image_preview_url TEXT NULL,
  tag VARCHAR(32) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'pending',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_device_sku (sku_id),
  KEY idx_admin_device_sku_status (status,is_deleted),
  KEY idx_admin_device_sku_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_admin_device_sku' AND COLUMN_NAME = 'tagline_translations_json') = 0,
  'ALTER TABLE nx_admin_device_sku ADD COLUMN tagline_translations_json JSON NULL AFTER tagline',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Gen-2 uses the same server-owned structured gate in read, quote and every
-- order/replace command. Preserve any rule already edited in E1.
UPDATE nx_admin_device_sku
   SET purchase_gate_json = CASE sku_id
         WHEN 'stellarbox-pro-v2' THEN '{"rankMin":2,"mode":"all","enforce":true}'
         WHEN 'stellarrack-p2' THEN '{"rankMin":4,"mode":"all","enforce":true}'
         ELSE purchase_gate_json END,
       updated_at = NOW()
 WHERE sku_id IN ('stellarbox-pro-v2','stellarrack-p2')
   AND is_deleted=0 AND (purchase_gate_json IS NULL OR TRIM(purchase_gate_json)='');

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'city') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN city VARCHAR(64) NULL AFTER region',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'event_date') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN event_date DATE NULL AFTER city',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'contact_method') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN contact_method VARCHAR(128) NULL AFTER event_date',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'application_reason') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN application_reason VARCHAR(255) NULL AFTER contact_method',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'event_plan') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN event_plan TEXT NULL AFTER application_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_team_ambassador_application' AND COLUMN_NAME = 'expected_attendees') = 0,
  'ALTER TABLE nx_team_ambassador_application ADD COLUMN expected_attendees INT NOT NULL DEFAULT 0 AFTER event_plan',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_team_hardware_quota_tier (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  quota_code VARCHAR(32) NOT NULL,
  product_no VARCHAR(64) NOT NULL,
  display_name VARCHAR(128) NULL,
  note VARCHAR(255) NULL,
  direct_refs INT NOT NULL DEFAULT 0,
  month_compute_points BIGINT NOT NULL DEFAULT 0,
  monthly_quota INT NOT NULL DEFAULT 0,
  unlock_mode VARCHAR(16) NOT NULL DEFAULT 'ALL',
  status TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_team_hardware_quota_code (quota_code),
  KEY idx_team_hardware_quota_product (product_no, status),
  KEY idx_team_hardware_quota_sort (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_team_ambassador_budget_grant (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  application_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  budget_type VARCHAR(32) NOT NULL,
  amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_ambassador_budget_grant (application_id, budget_type),
  KEY idx_ambassador_budget_user (user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_team_hardware_quota_usage (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  quota_tier_id BIGINT NOT NULL,
  quota_code VARCHAR(32) NOT NULL,
  product_no VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  order_no VARCHAR(64) NULL,
  purchase_intent_no VARCHAR(48) NULL,
  usage_type VARCHAR(32) NOT NULL DEFAULT 'RESERVED',
  quantity INT NOT NULL DEFAULT 1,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  remark VARCHAR(255) NULL,
  occurred_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_hardware_usage_intent_tier (purchase_intent_no,quota_tier_id),
  KEY idx_team_hardware_quota_usage_tier (quota_tier_id, status, occurred_at),
  KEY idx_team_hardware_quota_usage_user (user_id, occurred_at),
  KEY idx_team_hardware_quota_usage_order (order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_purchase_payment_intent (
 intent_no VARCHAR(48) PRIMARY KEY,quote_id VARCHAR(48) NOT NULL,user_id BIGINT NOT NULL,kind VARCHAR(24) NOT NULL,
 payment_method VARCHAR(24) NOT NULL,command_key VARCHAR(128) NOT NULL,payload_json JSON NOT NULL,quote_json JSON NOT NULL,
 pricing_hash CHAR(64) NOT NULL,status VARCHAR(24) NOT NULL,reason VARCHAR(128) NOT NULL DEFAULT '',
 bank_provider VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,bank_callback_json JSON NULL,
 provider_reference VARCHAR(128) NULL,provider_actual_fee_usdt DECIMAL(24,6) NULL,payment_url VARCHAR(2048) NULL,
 address VARCHAR(64) NULL,scan_block BIGINT NULL,provider_project BIGINT NULL,receipt_json JSON NULL,quota_reservation_json JSON NULL,
 provider_expires_at DATETIME(6) NULL,paid_at DATETIME(6) NULL,reconciliation_status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
 expires_at DATETIME(6) NOT NULL,confirmed_at DATETIME(6) NULL,observed_at DATETIME(6) NULL,version BIGINT NOT NULL DEFAULT 0,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_purchase_quote(quote_id),UNIQUE KEY uk_purchase_command(user_id,kind,command_key),UNIQUE KEY uk_purchase_address(address),
 UNIQUE KEY uk_purchase_bank_provider_reference(bank_provider,provider_reference),
 KEY idx_purchase_status(status,updated_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_purchase_e1_hold (
  intent_no VARCHAR(48) NOT NULL,
  line_no INT NOT NULL,
  product_no VARCHAR(64) NOT NULL,
  sku_id VARCHAR(64) NOT NULL,
  gate_generation BIGINT NOT NULL,
  quantity INT NOT NULL,
  status VARCHAR(24) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (intent_no,line_no),
  UNIQUE KEY uk_purchase_e1_hold_intent_sku (intent_no,sku_id),
  KEY idx_purchase_e1_hold_sku_generation (sku_id,gate_generation,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_team_leaderboard_action (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  period VARCHAR(32) NOT NULL DEFAULT 'week',
  user_id BIGINT NOT NULL,
  member_user_id BIGINT NOT NULL,
  member_no VARCHAR(64) NULL,
  nickname VARCHAR(64) NULL,
  action_type VARCHAR(32) NOT NULL,
  reason VARCHAR(255) NULL,
  operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_leaderboard_action_member (period, user_id, member_user_id, action_type),
  KEY idx_leaderboard_action_period (period, action_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_level_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  level_code VARCHAR(16) NOT NULL,
  level_name VARCHAR(64) NOT NULL,
  entry_condition VARCHAR(255) NOT NULL,
  core_goal VARCHAR(255) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_level_code (level_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_v_rank_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  rank_code VARCHAR(16) NOT NULL,
  title_en VARCHAR(64) NOT NULL,
  title_cn VARCHAR(64) NOT NULL,
  self_compute_points BIGINT NOT NULL DEFAULT 0,
  direct_refs INT NOT NULL DEFAULT 0,
  team_compute_points BIGINT NOT NULL DEFAULT 0,
  required_downline_rank VARCHAR(16) NULL,
  required_downline_count INT NOT NULL DEFAULT 0,
  downline_requirement VARCHAR(255) NULL,
  unilevel_depth VARCHAR(32) NULL,
  peer_bonus_rate DECIMAL(8,4) NOT NULL DEFAULT 0,
  leadership_votes INT NOT NULL DEFAULT 0,
  physical_reward VARCHAR(128) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_v_rank_code (rank_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_v_rank_reward_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  reward_id VARCHAR(64) NOT NULL,
  rank_code VARCHAR(16) NOT NULL,
  reward_type VARCHAR(32) NOT NULL,
  amount DECIMAL(18,6) NULL,
  voucher_id VARCHAR(64) NULL,
  sku_id VARCHAR(64) NULL,
  custom_label VARCHAR(255) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_v_rank_reward_rule_id (reward_id),
  KEY idx_v_rank_reward_rule_rank (rank_code, status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_v_rank_reward_fulfillment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  rank_code VARCHAR(16) NOT NULL,
  reward_name VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  logistics_provider VARCHAR(64) NULL,
  tracking_no VARCHAR(96) NULL,
  encrypted_address_ref VARCHAR(128) NULL,
  reason VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  fulfilled_at DATETIME NULL,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_v_rank_fulfillment_status (status, created_at),
  KEY idx_v_rank_fulfillment_user (user_id, rank_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_sku_entitlement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  fulfillment_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  sku_id VARCHAR(64) NOT NULL,
  rank_code VARCHAR(16) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'GRANTED',
  source VARCHAR(32) NOT NULL DEFAULT 'VRANK_REWARD',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_sku_entitlement_fulfillment (fulfillment_id),
  KEY idx_user_sku_entitlement_user (user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_level_log (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  level_type VARCHAR(16) NOT NULL,
  from_code VARCHAR(16) NULL,
  to_code VARCHAR(16) NOT NULL,
  reason VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_user_level_log_user (user_id, level_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_level_log' AND INDEX_NAME = 'idx_user_level_log_type_time') = 0,
  'ALTER TABLE nx_user_level_log ADD INDEX idx_user_level_log_type_time (level_type, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_commission_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  commission_type VARCHAR(32) NOT NULL,
  layer_no INT NULL,
  rank_code VARCHAR(16) NULL,
  usdt_rate DECIMAL(10,6) NOT NULL DEFAULT 0,
  nex_per_usd DECIMAL(18,6) NOT NULL DEFAULT 0,
  fixed_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_cap_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  cooldown_days INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commission_rule_layer (commission_type, layer_no),
  KEY idx_commission_rule_rank (commission_type, rank_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_team_f2_admin_config (
  config_key VARCHAR(64) PRIMARY KEY,
  config_value VARCHAR(255) NOT NULL,
  value_type VARCHAR(16) NOT NULL DEFAULT 'STRING',
  description VARCHAR(255) NULL,
  updated_reason VARCHAR(255) NULL,
  updated_by VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_team_f4_admin_config (
  config_key VARCHAR(64) PRIMARY KEY,
  config_value VARCHAR(255) NOT NULL,
  value_type VARCHAR(16) NOT NULL DEFAULT 'STRING',
  description VARCHAR(255) NULL,
  updated_reason VARCHAR(255) NULL,
  updated_by VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commission_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  commission_type VARCHAR(32) NOT NULL,
  source_user_id BIGINT NULL,
  source_user_name VARCHAR(64) NULL,
  layer_no INT NULL,
  order_no VARCHAR(64) NULL,
  order_amount_usd DECIMAL(18,6) NULL,
  amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  amount_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  currency VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  unlock_at DATETIME NULL,
  remark VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_commission_user_time (user_id, created_at),
  KEY idx_commission_status (status, unlock_at),
  KEY idx_commission_order (order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_commission_event' AND INDEX_NAME = 'uk_commission_order_user_layer') = 0,
  'ALTER TABLE nx_commission_event ADD UNIQUE KEY uk_commission_order_user_layer (commission_type, order_no, user_id, layer_no, currency)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_commission_operation (
  id BIGINT NOT NULL AUTO_INCREMENT,
  operation_no VARCHAR(64) NOT NULL,
  operation_type VARCHAR(32) NOT NULL,
  source_commission_id BIGINT NULL,
  result_commission_id BIGINT NULL,
  user_id BIGINT NULL,
  kinds VARCHAR(255) NULL,
  amount DECIMAL(18,6) NULL,
  currency VARCHAR(16) NULL,
  evidence_ref VARCHAR(128) NULL,
  reason VARCHAR(255) NOT NULL,
  operator VARCHAR(64) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'SUCCESS',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_commission_operation_no (operation_no),
  KEY idx_commission_operation_source (source_commission_id, operation_type),
  KEY idx_commission_operation_user (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- H4 local-sandbox wheel facts. Production wheel tables and ledgers are not
-- used by the local-sandbox profile.
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_scope (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_growth_wheel_sandbox_scope (run_id,user_id),
  CONSTRAINT chk_growth_wheel_sandbox_scope_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_tier (
  tier_id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL,
  tier_name VARCHAR(128) NOT NULL, reward_name VARCHAR(128) NOT NULL,
  probability_pct DECIMAL(8,4) NOT NULL DEFAULT 0, reward_kind VARCHAR(32) NOT NULL, reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  real_outflow TINYINT NOT NULL DEFAULT 0, daily_stock INT NOT NULL DEFAULT 0, sort_order INT NOT NULL DEFAULT 100,
  status TINYINT NOT NULL DEFAULT 1, is_deleted TINYINT NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_growth_wheel_sandbox_tier (run_id,user_id,tier_name),
  KEY idx_growth_wheel_sandbox_tier_scope (run_id,user_id,status,is_deleted),
  CONSTRAINT chk_growth_wheel_sandbox_tier_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_guard (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL, guard_key VARCHAR(64) NOT NULL,
  guard_value VARCHAR(255) NOT NULL DEFAULT '', status TINYINT NOT NULL DEFAULT 1, is_deleted TINYINT NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_growth_wheel_sandbox_guard (run_id,user_id,guard_key),
  KEY idx_growth_wheel_sandbox_guard_scope (run_id,user_id,status,is_deleted),
  CONSTRAINT chk_growth_wheel_sandbox_guard_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_ticket (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL, ticket_id VARCHAR(96) NOT NULL,
  source_type VARCHAR(32) NOT NULL, source_id VARCHAR(96) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
  used_event_code VARCHAR(64) NULL, spin_date DATE NULL, used_at DATETIME NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0, UNIQUE KEY uk_growth_wheel_sandbox_ticket_id (ticket_id),
  UNIQUE KEY uk_growth_wheel_sandbox_ticket_source (run_id,user_id,source_type,source_id),
  KEY idx_growth_wheel_sandbox_ticket_scope (run_id,user_id,status,created_at),
  CONSTRAINT chk_growth_wheel_sandbox_ticket_source CHECK (source='mock' AND source_environment='SANDBOX'),
  CONSTRAINT chk_growth_wheel_sandbox_ticket_kind CHECK (source_type='DAILY_MILESTONE')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_spin (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL, spin_no VARCHAR(96) NOT NULL,
  event_code VARCHAR(64) NOT NULL, spin_date DATE NOT NULL, source_type VARCHAR(16) NOT NULL, source_id VARCHAR(96) NOT NULL,
  tier_id BIGINT NOT NULL, tier_name VARCHAR(128) NOT NULL, reward_name VARCHAR(128) NOT NULL, reward_kind VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL, real_outflow TINYINT NOT NULL DEFAULT 0, downgraded TINYINT NOT NULL DEFAULT 0,
  downgrade_reason VARCHAR(64) NOT NULL DEFAULT 'NONE', source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0, UNIQUE KEY uk_growth_wheel_sandbox_spin_no (spin_no),
  UNIQUE KEY uk_growth_wheel_sandbox_spin_source (run_id,user_id,event_code,spin_date,source_type,source_id),
  KEY idx_growth_wheel_sandbox_spin_scope (run_id,user_id,event_code,created_at),
  CONSTRAINT chk_growth_wheel_sandbox_spin_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_reward_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL, biz_no VARCHAR(128) NOT NULL,
  asset VARCHAR(32) NOT NULL, amount DECIMAL(24,8) NOT NULL, balance_after DECIMAL(24,8) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'POSTED',
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0, UNIQUE KEY uk_growth_wheel_sandbox_reward (run_id,user_id,biz_no,asset),
  KEY idx_growth_wheel_sandbox_reward_scope (run_id,user_id,asset,created_at),
  CONSTRAINT chk_growth_wheel_sandbox_reward_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE IF NOT EXISTS nx_growth_wheel_sandbox_command (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(96) NOT NULL, user_id BIGINT NOT NULL, operation VARCHAR(48) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL, request_hash CHAR(64) NOT NULL, spin_no VARCHAR(96) NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0, UNIQUE KEY uk_growth_wheel_sandbox_command (run_id,user_id,operation,idempotency_key),
  KEY idx_growth_wheel_sandbox_command_scope (run_id,user_id,created_at),
  CONSTRAINT chk_growth_wheel_sandbox_command_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_commission_user_suspension (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  kind VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'SUSPENDED',
  reason VARCHAR(255) NOT NULL,
  operator VARCHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_commission_user_kind (user_id, kind),
  KEY idx_commission_suspension_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

DROP TRIGGER IF EXISTS trg_nx_commission_event_suspension;
DELIMITER $$
CREATE TRIGGER trg_nx_commission_event_suspension
BEFORE INSERT ON nx_commission_event
FOR EACH ROW
BEGIN
  IF EXISTS (
    SELECT 1
      FROM nx_commission_user_suspension s
     WHERE s.user_id = NEW.user_id
       AND s.kind = LOWER(NEW.commission_type) COLLATE utf8mb4_0900_ai_ci
       AND s.status = 'SUSPENDED'
  ) THEN
    SET NEW.status = 'FROZEN';
    SET NEW.unlock_at = NULL;
    SET NEW.remark = CONCAT(
      COALESCE(NEW.remark, ''),
      CASE WHEN COALESCE(NEW.remark, '') = '' THEN '' ELSE ' | ' END,
      'F5 user-kind suspension'
    );
  END IF;
END$$
DELIMITER ;

CREATE TABLE IF NOT EXISTS nx_binary_commission_settlement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  settlement_date DATE NOT NULL,
  left_user_id BIGINT NOT NULL,
  right_user_id BIGINT NOT NULL,
  left_volume DECIMAL(18,6) NOT NULL DEFAULT 0,
  right_volume DECIMAL(18,6) NOT NULL DEFAULT 0,
  matched_volume DECIMAL(18,6) NOT NULL DEFAULT 0,
  amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  daily_cap_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  commission_event_id BIGINT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_binary_settlement_user_date (user_id, settlement_date),
  KEY idx_binary_settlement_date (settlement_date, status),
  KEY idx_binary_settlement_event (commission_event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_mission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  mission_code VARCHAR(64) NOT NULL,
  mission_name VARCHAR(128) NOT NULL,
  mission_type VARCHAR(32) NOT NULL,
  mission_category VARCHAR(32) NOT NULL DEFAULT 'EXPLORE',
  action_route VARCHAR(255) NOT NULL DEFAULT '/pages/missions/missions',
  reward_points INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_mission_code (mission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_ops_compute_task_catalog (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_code VARCHAR(64) NOT NULL,
  task_name VARCHAR(128) NOT NULL,
  task_kind VARCHAR(16) NOT NULL,
  unit_price_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  billing_unit VARCHAR(16) NOT NULL DEFAULT '/job',
  requirement_label VARCHAR(96) NOT NULL,
  saturation_pct DECIMAL(6,2) NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_ops_compute_task_code (task_code),
  KEY idx_ops_compute_task_status (status, sort_order),
  CONSTRAINT chk_ops_compute_task_price CHECK (unit_price_usdt >= 0),
  CONSTRAINT chk_ops_compute_task_saturation CHECK (saturation_pct >= 0 AND saturation_pct <= 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_mission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  mission_id BIGINT NOT NULL,
  instance_key VARCHAR(48) NOT NULL DEFAULT 'LEGACY',
  mission_status VARCHAR(32) NOT NULL,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_mission (user_id, mission_id, instance_key),
  KEY idx_user_mission_current (user_id, instance_key, is_deleted, mission_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_daily_check_in (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  mission_id BIGINT NOT NULL,
  check_in_date DATE NOT NULL,
  base_points INT NOT NULL DEFAULT 0,
  reward_multiplier DECIMAL(4,2) NOT NULL DEFAULT 1.00,
  bonus_points INT NOT NULL DEFAULT 0,
  streak_bonus_points INT NOT NULL DEFAULT 0,
  reward_points INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_daily_check_in_user_date (user_id, check_in_date),
  KEY idx_daily_check_in_date (check_in_date, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_daily_check_in' AND COLUMN_NAME = 'base_points') = 0,
  'ALTER TABLE nx_daily_check_in ADD COLUMN base_points INT NOT NULL DEFAULT 0 AFTER check_in_date',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_daily_check_in' AND COLUMN_NAME = 'reward_multiplier') = 0,
  'ALTER TABLE nx_daily_check_in ADD COLUMN reward_multiplier DECIMAL(4,2) NOT NULL DEFAULT 1.00 AFTER base_points',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_daily_check_in' AND COLUMN_NAME = 'bonus_points') = 0,
  'ALTER TABLE nx_daily_check_in ADD COLUMN bonus_points INT NOT NULL DEFAULT 0 AFTER reward_multiplier',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_daily_check_in' AND COLUMN_NAME = 'streak_bonus_points') = 0,
  'ALTER TABLE nx_daily_check_in ADD COLUMN streak_bonus_points INT NOT NULL DEFAULT 0 AFTER bonus_points',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_streak (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  current_streak INT NOT NULL DEFAULT 0,
  longest_streak INT NOT NULL DEFAULT 0,
  streak_savers INT NOT NULL DEFAULT 1,
  last_check_in_date DATE NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_streak_user (user_id),
  KEY idx_user_streak_last_check_in (last_check_in_date),
  KEY idx_user_streak_rank (is_deleted, last_check_in_date, current_streak, longest_streak, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_streak' AND INDEX_NAME = 'idx_user_streak_rank') = 0,
  'ALTER TABLE nx_user_streak ADD KEY idx_user_streak_rank (is_deleted, last_check_in_date, current_streak, longest_streak, id)',
  'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_achievement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  achievement_code VARCHAR(64) NOT NULL,
  achievement_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  category VARCHAR(32) NOT NULL,
  icon_key VARCHAR(64) NULL,
  accent_color VARCHAR(32) NULL,
  trigger_type VARCHAR(32) NOT NULL,
  trigger_value INT NOT NULL DEFAULT 0,
  reward_points INT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_achievement_code (achievement_code),
  KEY idx_achievement_display (category, sort_order),
  KEY idx_achievement_trigger (trigger_type, trigger_value)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_achievement' AND COLUMN_NAME = 'description') = 0,
  'ALTER TABLE nx_achievement ADD COLUMN description VARCHAR(512) NULL AFTER achievement_name',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_achievement' AND COLUMN_NAME = 'icon_key') = 0,
  'ALTER TABLE nx_achievement ADD COLUMN icon_key VARCHAR(64) NULL AFTER category',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_achievement' AND COLUMN_NAME = 'accent_color') = 0,
  'ALTER TABLE nx_achievement ADD COLUMN accent_color VARCHAR(32) NULL AFTER icon_key',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_achievement' AND COLUMN_NAME = 'sort_order') = 0,
  'ALTER TABLE nx_achievement ADD COLUMN sort_order INT NOT NULL DEFAULT 0 AFTER reward_points',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_achievement' AND INDEX_NAME = 'idx_achievement_display') = 0,
  'ALTER TABLE nx_achievement ADD KEY idx_achievement_display (category, sort_order)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_achievement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  achievement_id BIGINT NOT NULL,
  achievement_code VARCHAR(64) NOT NULL,
  achievement_status VARCHAR(32) NOT NULL,
  unlocked_at DATETIME NULL,
  claimed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_achievement (user_id, achievement_code),
  KEY idx_user_achievement_status (achievement_status, unlocked_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_streak_power_up (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  power_up_code VARCHAR(64) NOT NULL,
  power_up_name VARCHAR(128) NOT NULL,
  i18n_key VARCHAR(96) NOT NULL,
  target_path VARCHAR(255) NOT NULL,
  badge_achievement_code VARCHAR(64) NOT NULL,
  unlock_streak_days INT NOT NULL,
  effect_type VARCHAR(32) NOT NULL,
  effect_value VARCHAR(128) NULL,
  duration_days INT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_streak_power_up_code (power_up_code),
  KEY idx_streak_power_up_threshold (unlock_streak_days, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_streak_power_up (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  power_up_id BIGINT NOT NULL,
  power_up_code VARCHAR(64) NOT NULL,
  power_up_status VARCHAR(32) NOT NULL,
  unlocked_at DATETIME NULL,
  activated_at DATETIME NULL,
  expires_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_streak_power_up (user_id, power_up_code),
  KEY idx_user_streak_power_up_status (power_up_status, activated_at),
  KEY idx_user_streak_power_up_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_streak_milestone (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  milestone_day INT NOT NULL,
  milestone_name VARCHAR(128) NOT NULL,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_name VARCHAR(128) NOT NULL,
  badge_achievement_code VARCHAR(64) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_streak_milestone_day (milestone_day),
  KEY idx_streak_milestone_status (status, sort_order, milestone_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_streak_milestone (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  milestone_id BIGINT NOT NULL,
  milestone_day INT NOT NULL,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  claim_status VARCHAR(32) NOT NULL,
  claimed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_streak_milestone (user_id, milestone_day),
  KEY idx_user_streak_milestone_status (claim_status, claimed_at),
  KEY idx_user_streak_milestone_day (milestone_day, claimed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_monthly_challenge (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  challenge_code VARCHAR(64) NOT NULL,
  challenge_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  theme VARCHAR(64) NULL,
  months_from INT NOT NULL DEFAULT 0,
  months_to INT NOT NULL DEFAULT 999,
  target_type VARCHAR(64) NOT NULL,
  target_value INT NOT NULL DEFAULT 1,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_name VARCHAR(128) NOT NULL,
  badge_achievement_code VARCHAR(64) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_monthly_challenge_code (challenge_code),
  KEY idx_monthly_challenge_status (status, sort_order, id),
  KEY idx_monthly_challenge_months (months_from, months_to, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_monthly_challenge (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  challenge_id BIGINT NOT NULL,
  challenge_code VARCHAR(64) NOT NULL,
  progress_value INT NOT NULL DEFAULT 0,
  claim_status VARCHAR(32) NOT NULL,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  claimed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_monthly_challenge (user_id, challenge_code),
  KEY idx_user_monthly_status (claim_status, updated_at),
  KEY idx_user_monthly_challenge_id (challenge_id, claim_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_event_quest (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  quest_code VARCHAR(64) NOT NULL,
  quest_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  geo_scope VARCHAR(64) NOT NULL DEFAULT '',
  cta_href VARCHAR(255) NOT NULL DEFAULT '',
  starts_at DATETIME NULL,
  ends_at DATETIME NULL,
  target_type VARCHAR(64) NOT NULL,
  target_value INT NOT NULL DEFAULT 1,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  reward_name VARCHAR(128) NOT NULL,
  badge_achievement_code VARCHAR(64) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_event_quest_code (quest_code),
  KEY idx_event_quest_status (status, sort_order, id),
  KEY idx_event_quest_window (starts_at, ends_at, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_event_quest (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  quest_id BIGINT NOT NULL,
  quest_code VARCHAR(64) NOT NULL,
  progress_value INT NOT NULL DEFAULT 0,
  claim_status VARCHAR(32) NOT NULL,
  reward_type VARCHAR(32) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
  claimed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_event_quest (user_id, quest_code),
  KEY idx_user_event_status (claim_status, updated_at),
  KEY idx_user_event_quest_id (quest_id, claim_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_points_ledger (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  biz_no VARCHAR(96) NOT NULL,
  biz_type VARCHAR(64) NOT NULL,
  points INT NOT NULL,
  balance_after INT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_points_ledger_biz (biz_no),
  KEY idx_points_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_earning_push_task (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  task_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT NOT NULL,
  kind VARCHAR(24) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  reason VARCHAR(64) NULL,
  receipt_no VARCHAR(96) NULL,
  window_start DATETIME(6) NULL,
  window_end DATETIME(6) NULL,
  business_zone VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  event_count INT NOT NULL DEFAULT 0,
  device_count INT NOT NULL DEFAULT 0,
  usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  uvt DECIMAL(18,6) NOT NULL DEFAULT 0,
  title VARCHAR(160) NULL,
  body VARCHAR(512) NULL,
  cta_href VARCHAR(255) NULL,
  notification_id BIGINT NULL,
  expires_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_earning_push_task_key (task_key),
  KEY ix_earning_push_task_user (user_id, created_at),
  KEY ix_earning_push_task_window (user_id, kind, window_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_notification (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  biz_no VARCHAR(128) NULL,
  user_id BIGINT NOT NULL,
  type VARCHAR(32) NOT NULL,
  priority VARCHAR(16) NOT NULL DEFAULT 'normal',
  title VARCHAR(128) NOT NULL,
  body VARCHAR(512) NOT NULL,
  cta_label VARCHAR(64) NULL,
  cta_href VARCHAR(255) NULL,
  read_flag TINYINT NOT NULL DEFAULT 0,
  read_at DATETIME NULL,
  push_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  push_attempts INT NOT NULL DEFAULT 0,
  next_push_at DATETIME NULL,
  last_push_error VARCHAR(512) NULL,
  pushed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_notification_biz_user (biz_no, user_id),
  KEY idx_notification_user_time (user_id, created_at),
  KEY idx_notification_push (push_status, created_at),
  KEY idx_notification_push_due (push_status, next_push_at, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'id' AND EXTRA LIKE '%auto_increment%') = 0,
  'ALTER TABLE nx_notification MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'biz_no') = 0,
  'ALTER TABLE nx_notification ADD COLUMN biz_no VARCHAR(128) NULL AFTER id',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'priority') = 0,
  'ALTER TABLE nx_notification ADD COLUMN priority VARCHAR(16) NOT NULL DEFAULT ''normal'' AFTER type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'cta_label') = 0,
  'ALTER TABLE nx_notification ADD COLUMN cta_label VARCHAR(64) NULL AFTER body',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'cta_href') = 0,
  'ALTER TABLE nx_notification ADD COLUMN cta_href VARCHAR(255) NULL AFTER cta_label',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'read_at') = 0,
  'ALTER TABLE nx_notification ADD COLUMN read_at DATETIME NULL AFTER read_flag',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'push_status') = 0,
  'ALTER TABLE nx_notification ADD COLUMN push_status VARCHAR(32) NOT NULL DEFAULT ''PENDING'' AFTER read_flag',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'push_attempts') = 0,
  'ALTER TABLE nx_notification ADD COLUMN push_attempts INT NOT NULL DEFAULT 0 AFTER push_status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'next_push_at') = 0,
  'ALTER TABLE nx_notification ADD COLUMN next_push_at DATETIME NULL AFTER push_attempts',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'last_push_error') = 0,
  'ALTER TABLE nx_notification ADD COLUMN last_push_error VARCHAR(512) NULL AFTER next_push_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND COLUMN_NAME = 'pushed_at') = 0,
  'ALTER TABLE nx_notification ADD COLUMN pushed_at DATETIME NULL AFTER last_push_error',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND INDEX_NAME = 'uk_notification_biz') > 0,
  'ALTER TABLE nx_notification DROP INDEX uk_notification_biz',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND INDEX_NAME = 'uk_notification_biz_user') = 0,
  'ALTER TABLE nx_notification ADD UNIQUE KEY uk_notification_biz_user (biz_no, user_id)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND INDEX_NAME = 'idx_notification_push') = 0,
  'ALTER TABLE nx_notification ADD INDEX idx_notification_push (push_status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification' AND INDEX_NAME = 'idx_notification_push_due') = 0,
  'ALTER TABLE nx_notification ADD INDEX idx_notification_push_due (push_status, next_push_at, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_payout_address (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  network VARCHAR(32) NOT NULL,
  address VARCHAR(255) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  effective_at DATETIME NOT NULL,
  next_change_allowed_at DATETIME NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_payout_address_network (user_id, network),
  KEY idx_user_payout_address_effective (user_id, effective_at, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_payout_address_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  network VARCHAR(32) NOT NULL,
  previous_address VARCHAR(255) NULL,
  new_address VARCHAR(255) NOT NULL,
  change_type VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_user_payout_address_history (user_id, network, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Explicit local-sandbox payout-address facts. Production remains isolated in
-- nx_user_payout_address / nx_user_payout_address_history above.
CREATE TABLE IF NOT EXISTS nx_user_payout_address_sandbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  network VARCHAR(32) NOT NULL,
  address VARCHAR(255) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  effective_at DATETIME NOT NULL,
  next_change_allowed_at DATETIME NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_payout_address_sandbox_scope (run_id,user_id,network),
  KEY idx_user_payout_address_sandbox_scope (run_id,user_id,status,is_deleted),
  CONSTRAINT chk_user_payout_address_sandbox_network CHECK (network IN ('USDT-TRC20','USDT-BEP20','USDT-ERC20')),
  CONSTRAINT chk_user_payout_address_sandbox_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_user_payout_address_sandbox_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  network VARCHAR(32) NOT NULL,
  previous_address VARCHAR(255) NULL,
  new_address VARCHAR(255) NOT NULL,
  change_type VARCHAR(16) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_user_payout_address_sandbox_history_scope (run_id,user_id,network,created_at),
  CONSTRAINT chk_user_payout_address_sandbox_history_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_user_payout_address_sandbox_otp (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  challenge_no VARCHAR(96) NOT NULL,
  code_hash CHAR(64) NOT NULL,
  expires_at DATETIME NOT NULL,
  consumed_at DATETIME NULL,
  attempts INT NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_payout_address_sandbox_otp (run_id,user_id,challenge_no),
  KEY idx_user_payout_address_sandbox_otp_scope (run_id,user_id,created_at),
  CONSTRAINT chk_user_payout_address_sandbox_otp_no CHECK (challenge_no LIKE 'PAYOUT-%'),
  CONSTRAINT chk_user_payout_address_sandbox_otp_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_risk_decision (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  decision_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  biz_type VARCHAR(64) NOT NULL,
  biz_no VARCHAR(96) NOT NULL,
  region VARCHAR(32) NULL,
  user_level VARCHAR(16) NULL,
  client_ip VARCHAR(64) NULL,
  device_fingerprint VARCHAR(128) NULL,
  decision VARCHAR(32) NOT NULL,
  reason VARCHAR(255) NULL,
  risk_score INT NOT NULL DEFAULT 0,
  rule_codes VARCHAR(512) NULL,
  rule_snapshot TEXT NULL,
  reviewed_by VARCHAR(64) NULL,
  reviewed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_risk_decision_no (decision_no),
  KEY idx_risk_biz (biz_type, biz_no),
  KEY idx_risk_user_time (user_id, created_at),
  KEY idx_risk_decision_review (decision, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'region') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN region VARCHAR(32) NULL AFTER biz_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'user_level') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN user_level VARCHAR(16) NULL AFTER region',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'client_ip') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN client_ip VARCHAR(64) NULL AFTER user_level',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'device_fingerprint') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN device_fingerprint VARCHAR(128) NULL AFTER client_ip',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'reviewed_by') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN reviewed_by VARCHAR(64) NULL AFTER reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'risk_score') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN risk_score INT NOT NULL DEFAULT 0 AFTER reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'rule_codes') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN rule_codes VARCHAR(512) NULL AFTER risk_score',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'rule_snapshot') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN rule_snapshot TEXT NULL AFTER rule_codes',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND COLUMN_NAME = 'reviewed_at') = 0,
  'ALTER TABLE nx_risk_decision ADD COLUMN reviewed_at DATETIME NULL AFTER reviewed_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND INDEX_NAME = 'idx_risk_decision_review') = 0,
  'ALTER TABLE nx_risk_decision ADD INDEX idx_risk_decision_review (decision, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND INDEX_NAME = 'idx_risk_decision_user_decision_time') = 0,
  'ALTER TABLE nx_risk_decision ADD INDEX idx_risk_decision_user_decision_time (user_id, decision, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND INDEX_NAME = 'idx_risk_decision_region_time') = 0,
  'ALTER TABLE nx_risk_decision ADD INDEX idx_risk_decision_region_time (region, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND INDEX_NAME = 'idx_risk_decision_ip_time') = 0,
  'ALTER TABLE nx_risk_decision ADD INDEX idx_risk_decision_ip_time (client_ip, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_decision' AND INDEX_NAME = 'idx_risk_decision_device_time') = 0,
  'ALTER TABLE nx_risk_decision ADD INDEX idx_risk_decision_device_time (device_fingerprint, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_risk_signal (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  signal_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  signal_type VARCHAR(64) NOT NULL,
  severity VARCHAR(32) NOT NULL,
  evidence VARCHAR(1000) NOT NULL,
  created_by VARCHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_risk_signal_no (signal_no),
  KEY idx_risk_signal_user_time (user_id, created_at),
  KEY idx_risk_signal_type_time (signal_type, created_at),
  KEY idx_risk_signal_severity_time (severity, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_risk_blacklist (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  reason VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  source VARCHAR(64) NULL,
  risk_level VARCHAR(32) NULL,
  expires_at DATETIME NULL,
  created_by VARCHAR(64) NULL,
  released_by VARCHAR(64) NULL,
  release_reason VARCHAR(255) NULL,
  released_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_risk_blacklist_user (user_id),
  KEY idx_risk_blacklist_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'source') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN source VARCHAR(64) NULL AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'risk_level') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN risk_level VARCHAR(32) NULL AFTER source',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'expires_at') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN expires_at DATETIME NULL AFTER risk_level',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'created_by') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN created_by VARCHAR(64) NULL AFTER expires_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'released_by') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN released_by VARCHAR(64) NULL AFTER created_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'release_reason') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN release_reason VARCHAR(255) NULL AFTER released_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND COLUMN_NAME = 'released_at') = 0,
  'ALTER TABLE nx_risk_blacklist ADD COLUMN released_at DATETIME NULL AFTER release_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_risk_blacklist' AND INDEX_NAME = 'idx_risk_blacklist_active_expiry') = 0,
  'ALTER TABLE nx_risk_blacklist ADD INDEX idx_risk_blacklist_active_expiry (status, expires_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_account_list (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  kind VARCHAR(16) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  expires_at DATETIME NULL,
  created_by VARCHAR(64) NOT NULL,
  released_by VARCHAR(64) NULL,
  release_reason VARCHAR(255) NULL,
  released_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_account_list_user (user_id),
  KEY idx_account_list_kind_status (kind, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_account_list' AND COLUMN_NAME = 'released_by') = 0,
  'ALTER TABLE nx_account_list ADD COLUMN released_by VARCHAR(64) NULL AFTER created_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_account_list' AND COLUMN_NAME = 'release_reason') = 0,
  'ALTER TABLE nx_account_list ADD COLUMN release_reason VARCHAR(255) NULL AFTER released_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_account_list' AND COLUMN_NAME = 'released_at') = 0,
  'ALTER TABLE nx_account_list ADD COLUMN released_at DATETIME NULL AFTER release_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_proof_asset (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  proof_no VARCHAR(96) NOT NULL,
  proof_type VARCHAR(64) NOT NULL,
  object_key VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL,
  file_name VARCHAR(255) NULL,
  content_type VARCHAR(128) NULL,
  size_bytes BIGINT NULL,
  checksum VARCHAR(128) NULL,
  related_biz_type VARCHAR(64) NULL,
  related_biz_no VARCHAR(96) NULL,
  submitted_by VARCHAR(64) NULL,
  reviewed_by VARCHAR(64) NULL,
  reviewed_at DATETIME NULL,
  reject_reason VARCHAR(255) NULL,
  review_note VARCHAR(255) NULL,
  metadata_json VARCHAR(2048) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_proof_no (proof_no),
  KEY idx_proof_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'file_name') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN file_name VARCHAR(255) NULL AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'content_type') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN content_type VARCHAR(128) NULL AFTER file_name',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'size_bytes') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN size_bytes BIGINT NULL AFTER content_type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'checksum') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN checksum VARCHAR(128) NULL AFTER size_bytes',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'related_biz_type') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN related_biz_type VARCHAR(64) NULL AFTER checksum',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'related_biz_no') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN related_biz_no VARCHAR(96) NULL AFTER related_biz_type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'submitted_by') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN submitted_by VARCHAR(64) NULL AFTER related_biz_no',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'reviewed_by') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN reviewed_by VARCHAR(64) NULL AFTER submitted_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'reviewed_at') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN reviewed_at DATETIME NULL AFTER reviewed_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'reject_reason') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN reject_reason VARCHAR(255) NULL AFTER reviewed_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'metadata_json') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN metadata_json VARCHAR(2048) NULL AFTER reject_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND COLUMN_NAME = 'review_note') = 0,
  'ALTER TABLE nx_proof_asset ADD COLUMN review_note VARCHAR(255) NULL AFTER reject_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_proof_asset' AND INDEX_NAME = 'idx_proof_status_time') = 0,
  'ALTER TABLE nx_proof_asset ADD INDEX idx_proof_status_time (status, created_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_config_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  config_key VARCHAR(128) NOT NULL,
  config_value TEXT NOT NULL,
  value_type VARCHAR(32) NOT NULL DEFAULT 'STRING',
  config_group VARCHAR(64) NOT NULL DEFAULT 'general',
  visibility VARCHAR(16) NOT NULL DEFAULT 'ADMIN',
  remark VARCHAR(255) NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_config_key (config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Clean-install bootstrap only. INSERT IGNORE never overwrites an operator-managed value.
INSERT IGNORE INTO nx_config_item
  (config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES
  ('device.max_active_slots','6','INTEGER','device','ADMIN','Six physical activation slots per account',1,0);

INSERT IGNORE INTO nx_config_item
  (config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES
  ('admin.a2.reason_min_chars','8 字','STRING','admin_a2','ADMIN','A2 authoritative reason minimum',1,0),
  ('admin.a2.retention_months','13 个月','STRING','admin_a2','ADMIN','A2 audit retention policy',1,0),
  ('admin.a2.schema_version','v3','STRING','admin_a2','ADMIN','A2 audit schema version',1,0),
  ('admin.a4.event.kpi.day0','90 秒','STRING','admin_a4_event','ADMIN','A4 PRD default',1,0),
  ('admin.a4.event.kpi.event_retention','13 个月','STRING','admin_a4_event','ADMIN','A4 PRD minimum',1,0),
  ('admin.a4.event.kpi.sampling','浏览/会话 10% · 资金/风控/转化 100%','STRING','admin_a4_event','ADMIN','A4 authoritative runtime sampling',1,0);

INSERT IGNORE INTO nx_config_item
  (config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES
  ('market.genesis.ops.eligibility.enabled','true','BOOLEAN','MARKET_GENESIS_OPS','ADMIN','G4 server-authoritative Genesis eligibility switch',1,0),
  ('market.genesis.ops.eligibility.maxPerUser','5','INTEGER','MARKET_GENESIS_OPS','ADMIN','G4 server-authoritative Genesis holding cap per user',1,0),
  ('market.genesis.ops.eligibility.minAccountAgeDays','0','INTEGER','MARKET_GENESIS_OPS','ADMIN','G4 server-authoritative minimum account age in days',1,0),
  ('market.genesis.ops.presale.enabled','false','BOOLEAN','MARKET_GENESIS_OPS','ADMIN','G4 Genesis presale switch',1,0),
  ('market.genesis.ops.presale.showCountdown','true','BOOLEAN','MARKET_GENESIS_OPS','ADMIN','G4 Genesis presale countdown visibility',1,0),
  ('market.genesis.ops.presale.unitPrice','9999','NUMBER','MARKET_GENESIS_OPS','ADMIN','G4 Genesis presale unit price',1,0),
  ('market.genesis.ops.presale.maxPerUser','5','INTEGER','MARKET_GENESIS_OPS','ADMIN','G4 Genesis presale purchase cap per user',1,0),
  ('market.genesis.ops.holder.allocationNexPerHolding','80000','NUMBER','MARKET_GENESIS_OPS','ADMIN','G4 holder reserved allocation per active Genesis holding',1,0),
  ('market.genesis.ops.holder.priorityTop1Percent','1','NUMBER','MARKET_GENESIS_OPS','ADMIN','G4 holder priority top one percent threshold',1,0),
  ('market.genesis.ops.holder.priorityTop3Percent','3','NUMBER','MARKET_GENESIS_OPS','ADMIN','G4 holder priority top three percent threshold',1,0),
  ('market.genesis.ops.holder.priorityTop5Percent','5','NUMBER','MARKET_GENESIS_OPS','ADMIN','G4 holder priority top five percent threshold',1,0),
  ('market.genesis.ops.holder.policyVersion','genesis-holder-v1','STRING','MARKET_GENESIS_OPS','ADMIN','G4 holder projection policy version',1,0),
  ('market.genesis.ops.holder.effectiveAt','2026-08-17T00:00:00Z','STRING','MARKET_GENESIS_OPS','ADMIN','G4 holder projection policy UTC effective time',1,0);

CREATE TABLE IF NOT EXISTS nx_admin_third_batch_record (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  module_code VARCHAR(8) NOT NULL,
  record_type VARCHAR(48) NOT NULL,
  record_key VARCHAR(96) NOT NULL,
  title VARCHAR(180) NOT NULL,
  status VARCHAR(32) NOT NULL,
  category VARCHAR(64) DEFAULT NULL,
  owner VARCHAR(64) DEFAULT NULL,
  priority VARCHAR(16) DEFAULT NULL,
  numeric_value DECIMAL(20,6) NOT NULL DEFAULT 0,
  text_value VARCHAR(1024) DEFAULT NULL,
  impact_scope VARCHAR(512) DEFAULT NULL,
  related_object VARCHAR(160) DEFAULT NULL,
  detail_json TEXT,
  reason VARCHAR(512) DEFAULT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_third_module_key (module_code, record_key, is_deleted),
  KEY idx_admin_third_module_status (module_code, status, updated_at),
  KEY idx_admin_third_related (related_object)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_fourth_batch_report (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  module_code VARCHAR(16) NOT NULL,
  report_id VARCHAR(64) NOT NULL,
  report_name VARCHAR(128) NOT NULL,
  report_type VARCHAR(64) NOT NULL,
  cycle VARCHAR(32) NOT NULL,
  file_format VARCHAR(16) NOT NULL,
  scope_text VARCHAR(255) NOT NULL,
  field_text VARCHAR(255) NOT NULL,
  row_count BIGINT NOT NULL DEFAULT 0,
  contains_pii TINYINT NOT NULL DEFAULT 0,
  masking_policy VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  note VARCHAR(255) DEFAULT NULL,
  snapshot_csv LONGTEXT DEFAULT NULL,
  download_token_hash CHAR(64) DEFAULT NULL,
  download_token_expires_at DATETIME DEFAULT NULL,
  last_action VARCHAR(32) DEFAULT NULL,
  last_action_at DATETIME DEFAULT NULL,
  reason VARCHAR(255) DEFAULT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_fourth_report (module_code, report_id),
  KEY idx_fourth_report_module_status (module_code, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_config_item' AND COLUMN_NAME = 'config_value') NOT IN ('text','mediumtext','longtext'),
  'ALTER TABLE nx_config_item MODIFY COLUMN config_value TEXT NOT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_config_item' AND COLUMN_NAME = 'config_group') = 0,
  'ALTER TABLE nx_config_item ADD COLUMN config_group VARCHAR(64) NOT NULL DEFAULT ''general'' AFTER value_type',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_config_item' AND COLUMN_NAME = 'visibility') = 0,
  'ALTER TABLE nx_config_item ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT ''ADMIN'' AFTER config_group',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_i18n_message (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  message_key VARCHAR(128) NOT NULL,
  locale VARCHAR(16) NOT NULL,
  message_value VARCHAR(1024) NOT NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_i18n_key_locale (message_key, locale)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_i18n_namespace (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  namespace_code VARCHAR(64) NOT NULL,
  key_count INT NOT NULL DEFAULT 0,
  coverage_pct INT NOT NULL DEFAULT 100,
  variants VARCHAR(64) NOT NULL DEFAULT '-',
  last_change VARCHAR(32) NOT NULL DEFAULT '-',
  status TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_i18n_namespace_code (namespace_code),
  KEY idx_i18n_namespace_active (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_i18n_integrity_issue (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  issue_code VARCHAR(64) NOT NULL,
  issue_kind VARCHAR(64) NOT NULL,
  issue_count INT NOT NULL DEFAULT 0,
  samples_text TEXT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'open',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_i18n_integrity_issue_code (issue_code),
  KEY idx_i18n_integrity_status (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_i18n_hardcoded_finding (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  location VARCHAR(128) NOT NULL,
  raw_copy VARCHAR(256) NOT NULL,
  suggested_key VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'open',
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_i18n_hardcoded_location (location),
  KEY idx_i18n_hardcoded_status (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_content_page (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  page_code VARCHAR(96) NOT NULL,
  title VARCHAR(128) NOT NULL,
  content MEDIUMTEXT NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_page_code (page_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_notification_campaign (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  campaign_no VARCHAR(64) NOT NULL,
  name VARCHAR(160) NOT NULL,
  kind VARCHAR(32) NOT NULL DEFAULT 'system',
  tier VARCHAR(16) NOT NULL,
  audience VARCHAR(160) NOT NULL,
  reach_label VARCHAR(32) NOT NULL DEFAULT '-',
  status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  schedule_text VARCHAR(64) NOT NULL DEFAULT '-',
  sent_label VARCHAR(32) NOT NULL DEFAULT '-',
  read_label VARCHAR(32) NOT NULL DEFAULT '-',
  body_en TEXT NOT NULL,
  body_zh TEXT NOT NULL,
  body_vi TEXT NOT NULL,
  swipe_to VARCHAR(128) NOT NULL DEFAULT '-',
  cta_label VARCHAR(64) NULL,
  cta_href VARCHAR(255) NULL,
  budget_usd DECIMAL(18,2) NULL,
  created_by VARCHAR(64) NULL,
  last_operator VARCHAR(64) NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_notification_campaign_no (campaign_no),
  KEY idx_notification_campaign_status (status, tier, updated_at),
  KEY idx_notification_campaign_audience (audience, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_notification_cap_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tier VARCHAR(16) NOT NULL,
  cap_label VARCHAR(32) NOT NULL,
  policy VARCHAR(512) NOT NULL,
  locked TINYINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_notification_cap_tier (tier),
  KEY idx_notification_cap_status (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_help_article (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  article_code VARCHAR(96) NOT NULL,
  title VARCHAR(128) NOT NULL,
  content MEDIUMTEXT NULL,
  category VARCHAR(32) NOT NULL DEFAULT 'help',
  level VARCHAR(32) NOT NULL DEFAULT 'beginner',
  format VARCHAR(32) NOT NULL DEFAULT 'article',
  surface VARCHAR(32) NOT NULL DEFAULT 'Help Center',
  duration_min INT NOT NULL DEFAULT 5,
  reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0.000000,
  progress_pct INT NOT NULL DEFAULT 0,
  featured TINYINT NOT NULL DEFAULT 0,
  emoji VARCHAR(16) NOT NULL DEFAULT '📘',
  tint VARCHAR(32) NOT NULL DEFAULT '#c6ff3a',
  quiz_json MEDIUMTEXT NULL,
  quiz_pass_score INT NULL,
  quiz_retry_limit INT NULL,
  completion_condition VARCHAR(255) NULL,
  reward_event VARCHAR(32) NULL,
  version_no INT NOT NULL DEFAULT 1,
  revision BIGINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_help_article_code (article_code),
  KEY idx_help_article_category (category, status, sort_order),
  KEY idx_help_article_featured (featured, status),
  KEY idx_help_article_sort (sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'category') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN category VARCHAR(32) NOT NULL DEFAULT ''help'' AFTER content',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'quiz_json') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN quiz_json MEDIUMTEXT NULL AFTER tint', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'quiz_pass_score') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN quiz_pass_score INT NULL AFTER quiz_json', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'quiz_retry_limit') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN quiz_retry_limit INT NULL AFTER quiz_pass_score', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'completion_condition') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN completion_condition VARCHAR(255) NULL AFTER quiz_retry_limit', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'reward_event') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN reward_event VARCHAR(32) NULL AFTER completion_condition', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'version_no') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN version_no INT NOT NULL DEFAULT 1 AFTER reward_event', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'revision') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN revision BIGINT NOT NULL DEFAULT 0 AFTER version_no', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'level') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN level VARCHAR(32) NOT NULL DEFAULT ''beginner'' AFTER category',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'format') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN format VARCHAR(32) NOT NULL DEFAULT ''article'' AFTER level',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'surface') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN surface VARCHAR(32) NOT NULL DEFAULT ''Help Center'' AFTER format',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'duration_min') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN duration_min INT NOT NULL DEFAULT 5 AFTER surface',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'reward_nex') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN reward_nex DECIMAL(18,6) NOT NULL DEFAULT 0.000000 AFTER duration_min',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'progress_pct') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN progress_pct INT NOT NULL DEFAULT 0 AFTER reward_nex',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'featured') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN featured TINYINT NOT NULL DEFAULT 0 AFTER progress_pct',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'emoji') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN emoji VARCHAR(16) NOT NULL DEFAULT ''📘'' AFTER featured',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_help_article' AND COLUMN_NAME = 'tint') = 0,
  'ALTER TABLE nx_help_article ADD COLUMN tint VARCHAR(32) NOT NULL DEFAULT ''#c6ff3a'' AFTER emoji',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_support_sla_rule (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  category VARCHAR(32) NOT NULL,
  first_response_mins INT NOT NULL,
  resolution_hours INT NOT NULL,
  queue VARCHAR(64) NOT NULL,
  escalation VARCHAR(128) NOT NULL,
  version BIGINT NOT NULL DEFAULT 1,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_support_sla_category (category),
  KEY idx_support_sla_status (status, category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_support_sla_rule' AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE nx_support_sla_rule ADD COLUMN version BIGINT NOT NULL DEFAULT 1 AFTER escalation',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- M4 authoritative SLA baseline: add missing categories without overwriting
-- values already configured by operations.
INSERT IGNORE INTO nx_support_sla_rule
  (category, first_response_mins, resolution_hours, queue, escalation,
   version, status, created_at, updated_at, is_deleted)
VALUES
  ('account',    30, 24, '账户台',     'C5 security',                1, 1, NOW(), NOW(), 0),
  ('withdrawal', 15, 12, '支付台',     'D2 withdrawal review',      1, 1, NOW(), NOW(), 0),
  ('deposit',    15, 12, '支付台',     'D1 deposit reconciliation', 1, 1, NOW(), NOW(), 0),
  ('hardware',   45, 48, '设备运维台', 'E5 device ops',             1, 1, NOW(), NOW(), 0),
  ('earnings',   30, 24, '收益台',     'F3/E6 earnings ledger',     1, 1, NOW(), NOW(), 0),
  ('genesis',    20, 18, '创世节点台', 'G4 Genesis economy',        1, 1, NOW(), NOW(), 0),
  ('technical',  60, 72, '技术支持台', 'A3 system config',          1, 1, NOW(), NOW(), 0),
  ('other',      60, 72, '综合支持台', 'M2 manual triage',          1, 1, NOW(), NOW(), 0);

CREATE TABLE IF NOT EXISTS nx_conversation (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  conversation_no VARCHAR(40) NOT NULL,
  user_id BIGINT NULL,
  conversation_type VARCHAR(32) NOT NULL DEFAULT 'support',
  status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
  owner_agent_id VARCHAR(64) NULL,
  owner_agent_name VARCHAR(64) NULL,
  unread_count INT NOT NULL DEFAULT 0,
  last_message VARCHAR(512) NULL,
  last_message_at DATETIME NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_conversation_no (conversation_no),
  KEY idx_conversation_status_time (status, last_message_at),
  KEY idx_conversation_owner (owner_agent_id, status),
  KEY idx_conversation_user_time (user_id, last_message_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_conversation' AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE nx_conversation ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER last_message_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_conversation_transfer (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  conversation_no VARCHAR(40) NOT NULL,
  from_agent_id VARCHAR(64) NULL,
  from_agent_name VARCHAR(64) NULL,
  to_type VARCHAR(32) NOT NULL,
  to_id VARCHAR(64) NOT NULL,
  to_name VARCHAR(64) NOT NULL,
  reason VARCHAR(500) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  operator VARCHAR(64) NULL,
  transferred_at DATETIME NOT NULL,
  accepted_by VARCHAR(64) NULL,
  accepted_at DATETIME NULL,
  return_reason VARCHAR(500) NULL,
  returned_by VARCHAR(64) NULL,
  returned_at DATETIME NULL,
  fallback_reason VARCHAR(500) NULL,
  fallback_by VARCHAR(64) NULL,
  fallback_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_conversation_transfer_no_status (conversation_no, status),
  KEY idx_conversation_transfer_target (to_type, to_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_conversation_transfer' AND COLUMN_NAME = 'fallback_by') = 0,
  'ALTER TABLE nx_conversation_transfer ADD COLUMN fallback_by VARCHAR(64) NULL AFTER fallback_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_conversation_message (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  conversation_no VARCHAR(40) NOT NULL,
  sender_id BIGINT NULL,
  sender_type VARCHAR(16) NOT NULL,
  sender_name VARCHAR(64) NULL,
  content TEXT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_conversation_message_id_time (conversation_id, created_at),
  KEY idx_conversation_message_no_time (conversation_no, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_conversation_message_receipt (
  message_id BIGINT PRIMARY KEY,
  conversation_no VARCHAR(40) NOT NULL,
  receipt_status VARCHAR(16) NOT NULL DEFAULT 'sent',
  read_by VARCHAR(64) NULL,
  read_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_conversation_receipt_no (conversation_no, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_support_ticket (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ticket_no VARCHAR(40) NOT NULL,
  user_id BIGINT NOT NULL,
  category VARCHAR(32) NOT NULL,
  priority VARCHAR(32) NOT NULL DEFAULT 'NORMAL',
  status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
  title VARCHAR(160) NOT NULL,
  last_message VARCHAR(512) NULL,
  assigned_admin_id BIGINT NULL,
  assigned_admin_name VARCHAR(64) NULL,
  user_unread_count INT NOT NULL DEFAULT 0,
  ops_unread_count INT NOT NULL DEFAULT 0,
  message_count INT NOT NULL DEFAULT 0,
  last_message_at DATETIME NULL,
  closed_at DATETIME NULL,
  archived TINYINT NOT NULL DEFAULT 0,
  archived_at DATETIME NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_support_ticket_no (ticket_no),
  KEY idx_support_ticket_user_time (user_id, last_message_at),
  KEY idx_support_ticket_creation_window (user_id, created_at, id),
  KEY idx_support_ticket_creation_active (user_id, is_deleted, status, created_at, id),
  KEY idx_support_ticket_ops (status, priority, last_message_at),
  KEY idx_support_ticket_archive (archived, archived_at, status),
  KEY idx_support_ticket_assignee (assigned_admin_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_support_ticket_message (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ticket_id BIGINT NOT NULL,
  ticket_no VARCHAR(40) NOT NULL,
  sender_id BIGINT NULL,
  sender_type VARCHAR(16) NOT NULL,
  sender_name VARCHAR(64) NULL,
  content TEXT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_support_message_ticket (ticket_id, created_at),
  KEY idx_support_message_ticket_no (ticket_no, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_support_ticket_attachment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ticket_id BIGINT NOT NULL,
  message_id BIGINT NOT NULL,
  object_key VARCHAR(512) NOT NULL,
  file_name VARCHAR(255) NULL,
  content_type VARCHAR(96) NULL,
  file_size BIGINT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_support_attachment_ticket (ticket_id),
  KEY idx_support_attachment_message (message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_nova_channel (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  channel_key VARCHAR(64) NOT NULL,
  channel_name VARCHAR(128) NOT NULL,
  trigger_rule VARCHAR(255) NOT NULL,
  tick_rule VARCHAR(64) NOT NULL,
  cooldown_rule VARCHAR(64) NOT NULL,
  phase_keyed VARCHAR(128) NOT NULL DEFAULT '',
  ctr_pct DECIMAL(8,4) NOT NULL DEFAULT 0,
  target_ctr_pct DECIMAL(8,4) NOT NULL DEFAULT 0,
  enabled TINYINT NOT NULL DEFAULT 1,
  sort_order INT NOT NULL DEFAULT 1000,
  operator VARCHAR(128) NULL,
  reason VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nova_channel_key (channel_key),
  KEY idx_nova_channel_order (is_deleted, sort_order, channel_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_nova_channel' AND COLUMN_NAME = 'target_ctr_pct') = 0,
  'ALTER TABLE nx_nova_channel ADD COLUMN target_ctr_pct DECIMAL(8,4) NOT NULL DEFAULT 0 AFTER ctr_pct',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_nova_template (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  channel_key VARCHAR(64) NOT NULL,
  template_name VARCHAR(128) NOT NULL,
  cta VARCHAR(255) NOT NULL,
  version VARCHAR(32) NOT NULL,
  title_zh VARCHAR(255) NOT NULL DEFAULT '',
  body_zh TEXT NOT NULL,
  title_vi VARCHAR(255) NOT NULL DEFAULT '',
  body_vi TEXT NOT NULL,
  title_en VARCHAR(255) NOT NULL DEFAULT '',
  body_en TEXT NOT NULL,
  status VARCHAR(32) NOT NULL,
  operator VARCHAR(128) NULL,
  reason VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nova_template_channel (channel_key),
  KEY idx_nova_template_status (is_deleted, status, channel_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_nova_social_distribution (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  dist_key VARCHAR(64) NOT NULL,
  dist_name VARCHAR(128) NOT NULL,
  pct INT NOT NULL DEFAULT 0,
  color VARCHAR(64) NOT NULL DEFAULT '',
  operator VARCHAR(128) NULL,
  reason VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nova_social_dist_key (dist_key),
  KEY idx_nova_social_dist_order (is_deleted, dist_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_nova_social_pool (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  pool_key VARCHAR(64) NOT NULL,
  pool_name VARCHAR(128) NOT NULL,
  description VARCHAR(512) NOT NULL DEFAULT '',
  item_count INT NOT NULL DEFAULT 0,
  operator VARCHAR(128) NULL,
  reason VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nova_social_pool_key (pool_key),
  KEY idx_nova_social_pool_order (is_deleted, pool_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_nova_social_distribution
  (dist_key, dist_name, pct, color, operator, reason, created_at, updated_at, is_deleted)
VALUES
  ('withdrawal', '提现到账', 30, 'var(--admin-cat-3)', 'system', 'I2 默认真实事件权重', NOW(), NOW(), 0),
  ('vrank', 'V 等级晋升', 25, 'var(--admin-cat-5)', 'system', 'I2 默认真实事件权重', NOW(), NOW(), 0),
  ('genesis', '创世节点成交', 25, 'var(--admin-cat-7)', 'system', 'I2 默认真实事件权重', NOW(), NOW(), 0),
  ('aiClient', 'AI 客户消费', 0, 'var(--admin-cat-2)', 'system', '真实数据源未接入，默认不参与抽样', NOW(), NOW(), 0),
  ('newUsers', '每小时新增用户', 20, 'var(--admin-cat-4)', 'system', 'I2 默认真实事件权重', NOW(), NOW(), 0)
ON DUPLICATE KEY UPDATE dist_key = VALUES(dist_key);

CREATE TABLE IF NOT EXISTS nx_nova_social_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_type VARCHAR(32) NOT NULL,
  source_event_id VARCHAR(160) NOT NULL,
  source_system VARCHAR(64) NOT NULL,
  source_table VARCHAR(64) NOT NULL,
  actor_display VARCHAR(64) NOT NULL DEFAULT '',
  city_display VARCHAR(64) NOT NULL DEFAULT '',
  amount_display VARCHAR(64) NOT NULL DEFAULT '',
  source_note VARCHAR(512) NOT NULL DEFAULT '',
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  occurred_at DATETIME NOT NULL,
  expires_at DATETIME NOT NULL,
  verified_at DATETIME NOT NULL,
  last_dispatched_at DATETIME NULL,
  dispatch_count BIGINT NOT NULL DEFAULT 0,
  operator VARCHAR(128) NULL,
  reason VARCHAR(512) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_nova_social_source_event (event_type, source_system, source_event_id),
  KEY idx_nova_social_event_runtime (is_deleted, status, expires_at, event_type),
  KEY idx_nova_social_event_type_runtime (is_deleted, status, event_type, expires_at, occurred_at, id),
  KEY idx_nova_social_event_occurred (occurred_at),
  CONSTRAINT chk_nova_social_event_status CHECK (status IN ('ACTIVE', 'DISABLED', 'EXPIRED')),
  CONSTRAINT chk_nova_social_event_type CHECK (event_type IN ('withdrawal', 'vrank', 'genesis', 'aiClient', 'newUsers')),
  CONSTRAINT chk_nova_social_event_expiry CHECK (expires_at > occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_nova_social_event' AND INDEX_NAME = 'idx_nova_social_event_type_runtime') = 0,
  'ALTER TABLE nx_nova_social_event ADD INDEX idx_nova_social_event_type_runtime (is_deleted, status, event_type, expires_at, occurred_at, id)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_nova_social_runtime_slot (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  slot_key VARCHAR(128) NOT NULL,
  lease_owner VARCHAR(128) NOT NULL,
  lease_until DATETIME NOT NULL,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_nova_social_runtime_slot (slot_key),
  KEY idx_nova_social_runtime_lease (completed_at, lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_withdrawal_order' AND INDEX_NAME = 'idx_withdrawal_nova_terminal') = 0,
  'ALTER TABLE nx_withdrawal_order ADD INDEX idx_withdrawal_nova_terminal (status, completed_at, id)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_genesis_order' AND INDEX_NAME = 'idx_genesis_nova_terminal') = 0,
  'ALTER TABLE nx_genesis_order ADD INDEX idx_genesis_nova_terminal (status, completed_at, paid_at, id)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_level_log' AND INDEX_NAME = 'idx_user_level_nova_event') = 0,
  'ALTER TABLE nx_user_level_log ADD INDEX idx_user_level_nova_event (level_type, created_at, id)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user' AND INDEX_NAME = 'idx_user_nova_created') = 0,
  'ALTER TABLE nx_user ADD INDEX idx_user_nova_created (is_deleted, created_at, id)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_emergency_control_setting (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  setting_key VARCHAR(96) NOT NULL,
  setting_value VARCHAR(512) NOT NULL,
  value_type VARCHAR(32) NOT NULL DEFAULT 'STRING',
  group_code VARCHAR(64) NOT NULL DEFAULT 'emergency',
  remark VARCHAR(512) NULL,
  operator VARCHAR(64) NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_control_setting_key (setting_key),
  KEY idx_emergency_control_setting_group (group_code, status, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_geo_country_policy (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  country_code VARCHAR(2) NOT NULL,
  country_name VARCHAR(128) NULL,
  policy_status VARCHAR(32) NOT NULL,
  reason VARCHAR(500) NULL,
  operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_geo_country_policy (country_code),
  KEY idx_geo_country_policy_status (policy_status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_geo_endpoint_catalog (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  endpoint_key VARCHAR(64) NOT NULL,
  endpoint_path VARCHAR(255) NOT NULL,
  label VARCHAR(128) NOT NULL,
  biz VARCHAR(128) NOT NULL,
  domain_code VARCHAR(16) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  sort_order INT NOT NULL DEFAULT 100,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_geo_endpoint_catalog_key (endpoint_key),
  KEY idx_geo_endpoint_catalog_status (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_geo_endpoint_policy (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  endpoint_key VARCHAR(64) NOT NULL,
  endpoint_path VARCHAR(255) NOT NULL,
  label VARCHAR(128) NOT NULL,
  biz VARCHAR(128) NOT NULL,
  domain_code VARCHAR(16) NOT NULL,
  country_code VARCHAR(2) NOT NULL,
  policy_source VARCHAR(32) NOT NULL,
  reason VARCHAR(500) NULL,
  operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_geo_endpoint_country (endpoint_key, country_code),
  KEY idx_geo_endpoint_policy_endpoint (endpoint_key, is_deleted),
  KEY idx_geo_endpoint_policy_country (country_code, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_geo_block_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  country_code VARCHAR(2) NOT NULL,
  country_name VARCHAR(128) NULL,
  endpoint_key VARCHAR(64) NULL,
  source VARCHAR(64) NULL,
  event_count INT NOT NULL DEFAULT 1,
  recorded_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_geo_event_country_time (country_code, recorded_at),
  KEY idx_geo_event_endpoint_time (endpoint_key, recorded_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_tamper_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_no VARCHAR(96) NULL,
  user_id BIGINT NULL,
  user_no VARCHAR(32) NULL,
  path_key VARCHAR(64) NOT NULL,
  path_name VARCHAR(128) NOT NULL,
  description VARCHAR(500) NULL,
  cluster_code VARCHAR(64) NULL,
  k4_accepted TINYINT NOT NULL DEFAULT 0,
  k4_delta INT NOT NULL DEFAULT 0,
  b5_accepted TINYINT NOT NULL DEFAULT 0,
  event_count INT NOT NULL DEFAULT 1,
  occurred_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_tamper_event_path_time (path_key, occurred_at),
  KEY idx_tamper_event_user_time (user_id, user_no, occurred_at),
  KEY idx_tamper_event_cluster (cluster_code, occurred_at),
  UNIQUE KEY uk_emergency_tamper_event_no (event_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_config_item(
  config_key,config_value,value_type,config_group,visibility,remark,status,created_at,updated_at,is_deleted)
VALUES
  ('auth.risk.c6.version','0','NUMBER','auth','ADMIN','C6 optimistic concurrency version',1,NOW(),NOW(),0),
  ('auth.risk.captcha_off_window','','STRING','auth','ADMIN','C6 absolute CAPTCHA restore deadline',1,NOW(),NOW(),0)
ON DUPLICATE KEY UPDATE is_deleted=0,status=1;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'psp_revoke_status') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN psp_revoke_status VARCHAR(24) NULL AFTER is_default', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'unbound_reason') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN unbound_reason VARCHAR(500) NULL AFTER psp_revoke_status', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'unbound_by') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN unbound_by VARCHAR(96) NULL AFTER unbound_reason', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'unbound_at') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN unbound_at DATETIME NULL AFTER unbound_by', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'last_rebind_notified_at') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN last_rebind_notified_at DATETIME NULL AFTER unbound_at', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_wallet_bank_card' AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE nx_wallet_bank_card ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER last_rebind_notified_at', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- H8 settlement is sourced from nx_user.sponsor_user_id and is idempotent per invited user.
CREATE TABLE IF NOT EXISTS nx_referral_reward_settlement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  settlement_no VARCHAR(96) NOT NULL,
  invited_user_id BIGINT NOT NULL,
  inviter_user_id BIGINT NULL,
  legs VARCHAR(12) NOT NULL DEFAULT 'LEGACY',
  newcomer_occupied_user_id BIGINT GENERATED ALWAYS AS
    (CASE WHEN legs IN ('LEGACY','BOTH','NEWCOMER') THEN invited_user_id END) STORED,
  inviter_occupied_user_id BIGINT GENERATED ALWAYS AS
    (CASE WHEN legs IN ('BOTH','INVITER') OR (legs='LEGACY' AND inviter_user_id IS NOT NULL) THEN invited_user_id END) STORED,
  newcomer_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  newcomer_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  inviter_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  lock_mode VARCHAR(24) NOT NULL DEFAULT 'risk_bucket',
  config_snapshot VARCHAR(500) NOT NULL DEFAULT '',
  operator VARCHAR(96) NOT NULL DEFAULT 'system',
  reason VARCHAR(500) NOT NULL DEFAULT 'legacy settlement',
  idempotency_key VARCHAR(160) NOT NULL DEFAULT '',
  status VARCHAR(24) NOT NULL DEFAULT 'SETTLED',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_h8_reward_newcomer (newcomer_occupied_user_id),
  UNIQUE KEY uk_h8_reward_inviter (inviter_occupied_user_id),
  KEY idx_h8_reward_invited (invited_user_id),
  UNIQUE KEY uk_referral_reward_no (settlement_no),
  KEY idx_referral_reward_inviter (inviter_user_id, created_at),
  CONSTRAINT chk_h8_reward_legs CHECK (legs = 'LEGACY'
    OR (legs = 'NEWCOMER' AND inviter_user_id IS NULL AND inviter_nex = 0)
    OR (legs = 'BOTH' AND inviter_user_id IS NOT NULL)
    OR (legs = 'INVITER' AND inviter_user_id IS NOT NULL AND newcomer_usdt = 0 AND newcomer_nex = 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'lock_mode') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN lock_mode VARCHAR(24) NOT NULL DEFAULT ''risk_bucket'' AFTER inviter_nex', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'config_snapshot') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN config_snapshot VARCHAR(500) NOT NULL DEFAULT '''' AFTER lock_mode', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'operator') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN operator VARCHAR(96) NOT NULL DEFAULT ''system'' AFTER config_snapshot', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'reason') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN reason VARCHAR(500) NOT NULL DEFAULT ''legacy settlement'' AFTER operator', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_referral_reward_settlement' AND COLUMN_NAME = 'idempotency_key') = 0,
  'ALTER TABLE nx_referral_reward_settlement ADD COLUMN idempotency_key VARCHAR(160) NOT NULL DEFAULT '''' AFTER reason', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Acceptance-only H8 proof facts stay out of nx_wallet_ledger so production
-- BI, regulatory and wallet-bill consumers cannot aggregate MOCK_REFERRAL.
-- Acceptance-only H8 settlement facts. They are deliberately separate from
-- nx_referral_reward_settlement so production risk, BI and outbox consumers
-- cannot ingest sandbox runs.
CREATE TABLE IF NOT EXISTS nx_h8_sandbox_referral_settlement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  settlement_no VARCHAR(96) NOT NULL,
  invited_user_id BIGINT NOT NULL,
  inviter_user_id BIGINT NULL,
  newcomer_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  newcomer_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  inviter_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  lock_mode VARCHAR(24) NOT NULL DEFAULT 'risk_bucket',
  config_snapshot VARCHAR(500) NOT NULL DEFAULT '',
  operator VARCHAR(96) NOT NULL DEFAULT 'system',
  reason VARCHAR(500) NOT NULL DEFAULT 'acceptance sandbox settlement',
  idempotency_key VARCHAR(160) NOT NULL,
  run_id VARCHAR(64) NOT NULL DEFAULT 'legacy-run',
  status VARCHAR(24) NOT NULL DEFAULT 'SETTLED',
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_h8_sandbox_referral_run_invited (run_id, invited_user_id),
  UNIQUE KEY uk_h8_sandbox_referral_no (settlement_no),
  UNIQUE KEY uk_h8_sandbox_referral_run_idempotency (run_id, idempotency_key),
  KEY idx_h8_sandbox_referral_inviter (inviter_user_id, created_at),
  KEY idx_h8_sandbox_referral_run_created (run_id, created_at),
  CONSTRAINT chk_h8_sandbox_referral_amounts
    CHECK (newcomer_usdt >= 0 AND newcomer_nex >= 0 AND inviter_nex >= 0),
  CONSTRAINT chk_h8_sandbox_referral_source
    CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


CREATE TABLE IF NOT EXISTS nx_h8_sandbox_referral_ledger (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  settlement_no VARCHAR(64) NOT NULL,
  run_id VARCHAR(64) NOT NULL DEFAULT 'legacy-run',
  user_id BIGINT NOT NULL,
  asset VARCHAR(16) NOT NULL,
  amount DECIMAL(18,6) NOT NULL,
  balance_after DECIMAL(18,6) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS',
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  remark VARCHAR(255) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_h8_sandbox_referral_ledger_fact (run_id, settlement_no, user_id, asset),
  KEY idx_h8_sandbox_referral_ledger_user_time (user_id, created_at),
  KEY idx_h8_sandbox_referral_ledger_run_user_time (run_id, user_id, created_at),
  CONSTRAINT chk_h8_sandbox_referral_ledger_amount CHECK (amount > 0),
  CONSTRAINT chk_h8_sandbox_referral_ledger_source
    CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- G4 local simulations are admin-only and are excluded from real wallets, ledgers and market statistics.
CREATE TABLE IF NOT EXISTS nx_admin_operation_mutex (
  lock_key VARCHAR(64) PRIMARY KEY,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO nx_admin_operation_mutex (lock_key) VALUES
('G2_EXCHANGE_EXECUTION'), ('G4_CONFIG'), ('H1_RHYTHM'), ('H3_CONFIG'), ('H4_EVENT'), ('H4_WHEEL'), ('H5_MILESTONE'), ('H8_REWARD');

CREATE TABLE IF NOT EXISTS nx_genesis_admin_simulation (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  simulation_no VARCHAR(96) NOT NULL,
  side VARCHAR(8) NOT NULL,
  quantity DECIMAL(18,6) NOT NULL,
  unit_price DECIMAL(18,6) NOT NULL,
  reason VARCHAR(500) NOT NULL,
  operator VARCHAR(96) NOT NULL,
  record_type VARCHAR(24) NOT NULL DEFAULT 'SIMULATED',
  status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_genesis_admin_simulation_no (simulation_no),
  KEY idx_genesis_admin_simulation_time (created_at, status),
  CONSTRAINT chk_genesis_admin_simulation_side CHECK (side IN ('BUY','SELL')),
  CONSTRAINT chk_genesis_admin_simulation_positive CHECK (quantity > 0 AND unit_price > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_otp_challenge (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  challenge_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  code_hash CHAR(64) NOT NULL,
  expires_at DATETIME NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  consumed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_otp_challenge_no (challenge_no),
  KEY idx_user_otp_active (user_id, expires_at, consumed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_user_account_deletion_request (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_no VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(160) NOT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'REQUESTED',
  requested_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  reason VARCHAR(255) NULL,
  block_reason VARCHAR(255) NULL,
  reviewed_by BIGINT NULL,
  reviewed_at DATETIME NULL,
  cancelled_at DATETIME NULL,
  UNIQUE KEY uk_user_account_deletion_no (request_no),
  UNIQUE KEY uk_user_account_deletion_user (user_id),
  UNIQUE KEY uk_user_account_deletion_idempotency (user_id,idempotency_key),
  KEY idx_user_account_deletion_status (user_id,status,requested_at),
  CONSTRAINT chk_user_account_deletion_status
    CHECK (status IN ('REQUESTED','IN_REVIEW','BLOCKED','COMPLETED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'version') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER is_deleted',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'reason') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN reason VARCHAR(255) NULL AFTER version',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'block_reason') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN block_reason VARCHAR(255) NULL AFTER reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'reviewed_by') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN reviewed_by BIGINT NULL AFTER block_reason',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'reviewed_at') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN reviewed_at DATETIME NULL AFTER reviewed_by',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND COLUMN_NAME = 'cancelled_at') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD COLUMN cancelled_at DATETIME NULL AFTER reviewed_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND INDEX_NAME = 'uk_user_account_deletion_user') > 0,
  'ALTER TABLE nx_user_account_deletion_request DROP INDEX uk_user_account_deletion_user',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_user_account_deletion_request' AND INDEX_NAME = 'idx_user_account_deletion_user_status') = 0,
  'ALTER TABLE nx_user_account_deletion_request ADD KEY idx_user_account_deletion_user_status (user_id,status,requested_at)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_user_registration_otp (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  challenge_no VARCHAR(96) NOT NULL,
  country_code VARCHAR(8) NOT NULL,
  phone VARCHAR(32) NOT NULL,
  client_ip VARCHAR(64) NOT NULL,
  auth_environment VARCHAR(16) NOT NULL,
  code_hash CHAR(64) NOT NULL,
  expires_at DATETIME NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  consumed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_user_registration_otp_no (challenge_no),
  KEY idx_user_registration_otp_phone (country_code,phone,auth_environment,expires_at,consumed_at),
  KEY idx_user_registration_otp_ip (client_ip,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_tamper_report (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  report_id VARCHAR(96) NOT NULL,
  window_label VARCHAR(32) NOT NULL,
  masked TINYINT NOT NULL DEFAULT 1,
  status VARCHAR(32) NOT NULL DEFAULT 'READY',
  payload_json JSON NULL,
  operator VARCHAR(64) NULL,
  reason VARCHAR(500) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_tamper_report_id (report_id),
  KEY idx_emergency_tamper_report_time (created_at, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_tamper_gate (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  gate_key VARCHAR(64) NOT NULL,
  gate_name VARCHAR(128) NOT NULL,
  event_count_24h INT NOT NULL DEFAULT 0,
  verdict VARCHAR(32) NULL,
  review_reason VARCHAR(500) NULL,
  reviewed_by VARCHAR(64) NULL,
  reviewed_at DATETIME NULL,
  status TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_tamper_gate (gate_key),
  KEY idx_emergency_tamper_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_sop_playbook (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  code VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  scene VARCHAR(64) NOT NULL,
  emergency_track TINYINT NOT NULL DEFAULT 0,
  sla VARCHAR(64) NOT NULL,
  state VARCHAR(32) NOT NULL DEFAULT 'todo',
  owner VARCHAR(64) NOT NULL,
  last_drill_at DATETIME NULL,
  last_drill_execution_id VARCHAR(96) NULL,
  notify_campaign_no VARCHAR(96) NULL,
  notify_template VARCHAR(255) NULL,
  rollback_plan VARCHAR(500) NULL,
  drill_required TINYINT NOT NULL DEFAULT 1,
  draft TINYINT NOT NULL DEFAULT 1,
  summary VARCHAR(500) NULL,
  created_by VARCHAR(64) NULL,
  updated_by VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_sop_playbook_code (code),
  KEY idx_emergency_sop_playbook_state (state, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_sop_action (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  playbook_code VARCHAR(64) NOT NULL,
  step_order INT NOT NULL,
  domain_code VARCHAR(16) NOT NULL,
  action_text VARCHAR(500) NOT NULL,
  approve_required TINYINT NOT NULL DEFAULT 0,
  ref_code VARCHAR(96) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_sop_action_step (playbook_code, step_order),
  KEY idx_emergency_sop_action_code (playbook_code, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_sop_execution (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  execution_id VARCHAR(96) NOT NULL,
  playbook_code VARCHAR(64) NOT NULL,
  playbook_name VARCHAR(128) NOT NULL,
  trigger_reason VARCHAR(500) NOT NULL,
  execution_mode VARCHAR(32) NOT NULL,
  execution_generation BIGINT NOT NULL DEFAULT 0,
  step_status_json JSON NULL,
  operator VARCHAR(64) NULL,
  role_gate VARCHAR(64) NULL,
  idempotency_key VARCHAR(128) NULL,
  notification_json JSON NULL,
  domain_action_json JSON NULL,
  rollback_plan VARCHAR(500) NULL,
  rollback_status VARCHAR(32) NULL,
  rollback_at DATETIME NULL,
  rollback_reason VARCHAR(500) NULL,
  rollback_action_json JSON NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_sop_execution_id (execution_id),
  UNIQUE KEY uk_emergency_sop_execution_idem (playbook_code, idempotency_key),
  KEY idx_emergency_sop_execution_code_time (playbook_code, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_emergency_sop_step (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  sop_id VARCHAR(64) NOT NULL,
  step_order INT NOT NULL,
  step_title VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  status_reason VARCHAR(500) NULL,
  operator VARCHAR(64) NULL,
  operated_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_emergency_sop_id (sop_id),
  KEY idx_emergency_sop_order (step_order),
  KEY idx_emergency_sop_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_openapi_app (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  owner_user_id BIGINT NOT NULL,
  app_name VARCHAR(128) NOT NULL,
  app_key VARCHAR(96) NOT NULL,
  app_secret VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  qps_limit INT NOT NULL DEFAULT 20,
  daily_limit INT NOT NULL DEFAULT 10000,
  remark VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_openapi_app_key (app_key),
  KEY idx_openapi_owner (owner_user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_openapi_call_audit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  app_id BIGINT NOT NULL,
  app_key VARCHAR(96) NOT NULL,
  api_path VARCHAR(255) NOT NULL,
  http_method VARCHAR(16) NOT NULL,
  nonce VARCHAR(128) NOT NULL,
  request_hash VARCHAR(128) NOT NULL,
  response_code INT NULL,
  response_message VARCHAR(255) NULL,
  cost_ms BIGINT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_openapi_app_nonce (app_key, nonce),
  KEY idx_openapi_audit_app_time (app_id, created_at),
  KEY idx_openapi_audit_path_time (api_path, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_openapi_nonce (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  app_key VARCHAR(96) NOT NULL,
  nonce VARCHAR(128) NOT NULL,
  expires_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_openapi_nonce (app_key, nonce),
  KEY idx_openapi_nonce_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_webhook_subscription (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  app_id BIGINT NOT NULL,
  event_type VARCHAR(96) NOT NULL,
  callback_url VARCHAR(512) NOT NULL,
  secret VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_webhook_app_event (app_id, event_type, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_webhook_delivery (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  subscription_id BIGINT NOT NULL,
  app_id BIGINT NOT NULL,
  event_type VARCHAR(96) NOT NULL,
  payload JSON NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  retry_count INT NOT NULL DEFAULT 0,
  last_status_code INT NULL,
  last_error VARCHAR(512) NULL,
  next_retry_at DATETIME NULL,
  delivered_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_webhook_delivery_status (status, next_retry_at, created_at),
  KEY idx_webhook_delivery_app_event (app_id, event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_openapi_app' AND COLUMN_NAME = 'qps_limit') = 0,
  'ALTER TABLE nx_openapi_app ADD COLUMN qps_limit INT NOT NULL DEFAULT 20 AFTER status',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_openapi_app' AND COLUMN_NAME = 'daily_limit') = 0,
  'ALTER TABLE nx_openapi_app ADD COLUMN daily_limit INT NOT NULL DEFAULT 10000 AFTER qps_limit',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_openapi_call_audit' AND INDEX_NAME = 'uk_openapi_app_nonce') > 0,
  'ALTER TABLE nx_openapi_call_audit DROP INDEX uk_openapi_app_nonce',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_openapi_call_audit' AND INDEX_NAME = 'idx_openapi_app_nonce') = 0,
  'CREATE INDEX idx_openapi_app_nonce ON nx_openapi_call_audit (app_key, nonce)',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_webhook_delivery' AND COLUMN_NAME = 'last_status_code') = 0,
  'ALTER TABLE nx_webhook_delivery ADD COLUMN last_status_code INT NULL AFTER retry_count',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_webhook_delivery' AND COLUMN_NAME = 'next_retry_at') = 0,
  'ALTER TABLE nx_webhook_delivery ADD COLUMN next_retry_at DATETIME NULL AFTER last_error',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_webhook_delivery' AND COLUMN_NAME = 'delivered_at') = 0,
  'ALTER TABLE nx_webhook_delivery ADD COLUMN delivered_at DATETIME NULL AFTER next_retry_at',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS nx_content_copy (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  copy_key VARCHAR(96) NOT NULL,
  description VARCHAR(255) NOT NULL,
  surface VARCHAR(32) NOT NULL,
  current_version VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PUBLISHED',
  i18n_key VARCHAR(128) NOT NULL,
  experiment_id VARCHAR(64) NULL,
  last_change VARCHAR(32) NULL,
  draft_version VARCHAR(32) NULL,
  draft_zh TEXT NULL,
  draft_en TEXT NULL,
  draft_vi TEXT NULL,
  copy_position VARCHAR(96) NULL,
  draft_copy_position VARCHAR(96) NULL,
  draft_surface VARCHAR(32) NULL,
  draft_audience VARCHAR(96) NULL,
  draft_audience_json JSON NULL,
  draft_traffic_split VARCHAR(32) NULL,
  draft_note VARCHAR(255) NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_copy_key (copy_key),
  KEY idx_content_copy_surface_status (surface, status),
  KEY idx_content_copy_position (copy_position),
  KEY idx_content_copy_draft_position (draft_copy_position)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_content_copy_version (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  copy_key VARCHAR(96) NOT NULL,
  version VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  chain VARCHAR(128) NULL,
  ts_label VARCHAR(32) NULL,
  zh_text TEXT NOT NULL,
  en_text TEXT NOT NULL,
  vi_text TEXT NULL,
  copy_position VARCHAR(96) NULL,
  surface VARCHAR(32) NOT NULL,
  audience VARCHAR(96) NOT NULL,
  audience_json JSON NULL,
  traffic_split VARCHAR(32) NOT NULL,
  version_note VARCHAR(255) NULL,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_copy_version (copy_key, version),
  KEY idx_content_copy_version_status (copy_key, status),
  KEY idx_content_copy_version_position (copy_position)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_i18n_message_version (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  message_key VARCHAR(128) NOT NULL,
  version_no INT NOT NULL,
  zh_value VARCHAR(1024) NOT NULL,
  en_value VARCHAR(1024) NOT NULL,
  vi_value VARCHAR(1024) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_i18n_message_version (message_key, version_no),
  KEY idx_i18n_message_version_status (message_key, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification_campaign' AND COLUMN_NAME = 'body_vi') = 0,
  'ALTER TABLE nx_notification_campaign ADD COLUMN body_vi TEXT NULL AFTER body_zh',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
UPDATE nx_notification_campaign SET body_vi = body_zh WHERE body_vi IS NULL;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification_campaign' AND COLUMN_NAME = 'body_vi' AND IS_NULLABLE = 'YES') > 0,
  'ALTER TABLE nx_notification_campaign MODIFY COLUMN body_vi TEXT NOT NULL',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification_campaign' AND COLUMN_NAME = 'cta_label') = 0,
  'ALTER TABLE nx_notification_campaign ADD COLUMN cta_label VARCHAR(64) NULL AFTER swipe_to',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_notification_campaign' AND COLUMN_NAME = 'cta_href') = 0,
  'ALTER TABLE nx_notification_campaign ADD COLUMN cta_href VARCHAR(255) NULL AFTER cta_label',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
UPDATE nx_notification_campaign
   SET status = 'FAILED', schedule_text = '旧排期格式无效，请重新创建', updated_at = NOW()
 WHERE status = 'SCHEDULED'
   AND schedule_text NOT REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?$';

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_nova_template' AND COLUMN_NAME = 'title_zh') = 0,
  'ALTER TABLE nx_nova_template ADD COLUMN title_zh VARCHAR(255) NOT NULL DEFAULT '''' AFTER version, ADD COLUMN body_zh TEXT NOT NULL AFTER title_zh, ADD COLUMN title_vi VARCHAR(255) NOT NULL DEFAULT '''' AFTER body_zh, ADD COLUMN body_vi TEXT NOT NULL AFTER title_vi, ADD COLUMN title_en VARCHAR(255) NOT NULL DEFAULT '''' AFTER body_vi, ADD COLUMN body_en TEXT NOT NULL AFTER title_en',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

UPDATE nx_nova_template t
LEFT JOIN nx_nova_channel c ON c.channel_key = t.channel_key AND c.is_deleted = 0
SET t.status = 'DRAFT', c.enabled = 0, t.updated_at = NOW(), c.updated_at = NOW()
WHERE t.is_deleted = 0
  AND (TRIM(t.title_zh) = '' OR TRIM(t.body_zh) = '' OR TRIM(t.title_vi) = '' OR TRIM(t.body_vi) = '')
  AND (UPPER(t.status) <> 'DRAFT' OR COALESCE(c.enabled, 0) <> 0);

CREATE TABLE IF NOT EXISTS nx_content_copy_version_option (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  version_key VARCHAR(32) NOT NULL,
  name VARCHAR(128) NOT NULL,
  description VARCHAR(255) NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  sort_order INT NOT NULL DEFAULT 0,
  revision BIGINT NOT NULL DEFAULT 1,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_copy_version_option_key (version_key),
  KEY idx_content_copy_version_option_list (is_deleted, status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO nx_content_copy_version_option
  (version_key, name, description, status, sort_order, revision, last_operator, created_at, updated_at, is_deleted)
VALUES
  ('v1', CONVERT(0xE78988E69CAC207631 USING utf8mb4), CONVERT(0xE5889DE5A78BE69687E6A188E78988E69CAC USING utf8mb4), 'ACTIVE', 10, 1, 'schema', NOW(), NOW(), 0),
  ('v2', CONVERT(0xE78988E69CAC207632 USING utf8mb4), CONVERT(0xE7ACACE4BA8CE78988E69687E6A188 USING utf8mb4), 'ACTIVE', 20, 1, 'schema', NOW(), NOW(), 0),
  ('v3', CONVERT(0xE78988E69CAC207633 USING utf8mb4), CONVERT(0xE7ACACE4B889E78988E69687E6A188 USING utf8mb4), 'ACTIVE', 30, 1, 'schema', NOW(), NOW(), 0),
  ('v4', CONVERT(0xE78988E69CAC207634 USING utf8mb4), CONVERT(0xE7ACACE59B9BE78988E69687E6A188 USING utf8mb4), 'ACTIVE', 40, 1, 'schema', NOW(), NOW(), 0),
  ('v5', CONVERT(0xE78988E69CAC207635 USING utf8mb4), CONVERT(0xE7ACACE4BA94E78988E69687E6A188 USING utf8mb4), 'ACTIVE', 50, 1, 'schema', NOW(), NOW(), 0);

-- Repair seed rows written by a client with the wrong connection encoding. User-edited rows are preserved.
UPDATE nx_content_copy_version_option
SET name = CASE version_key
      WHEN 'v1' THEN CONVERT(0xE78988E69CAC207631 USING utf8mb4)
      WHEN 'v2' THEN CONVERT(0xE78988E69CAC207632 USING utf8mb4)
      WHEN 'v3' THEN CONVERT(0xE78988E69CAC207633 USING utf8mb4)
      WHEN 'v4' THEN CONVERT(0xE78988E69CAC207634 USING utf8mb4)
      WHEN 'v5' THEN CONVERT(0xE78988E69CAC207635 USING utf8mb4)
    END,
    description = CASE version_key
      WHEN 'v1' THEN CONVERT(0xE5889DE5A78BE69687E6A188E78988E69CAC USING utf8mb4)
      WHEN 'v2' THEN CONVERT(0xE7ACACE4BA8CE78988E69687E6A188 USING utf8mb4)
      WHEN 'v3' THEN CONVERT(0xE7ACACE4B889E78988E69687E6A188 USING utf8mb4)
      WHEN 'v4' THEN CONVERT(0xE7ACACE59B9BE78988E69687E6A188 USING utf8mb4)
      WHEN 'v5' THEN CONVERT(0xE7ACACE4BA94E78988E69687E6A188 USING utf8mb4)
    END
WHERE version_key IN ('v1', 'v2', 'v3', 'v4', 'v5')
  AND is_deleted = 0
  AND revision = 1
  AND last_operator IN ('migration', 'schema');

CREATE TABLE IF NOT EXISTS nx_content_copy_position (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  position_key VARCHAR(96) NOT NULL,
  name VARCHAR(255) NOT NULL,
  surface VARCHAR(32) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_copy_position_key (position_key),
  KEY idx_content_copy_position_surface (surface, status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO nx_content_copy_position
  (position_key, name, surface, sort_order, status, last_operator, created_at, updated_at, is_deleted)
VALUES
  ('home.hero', '首页顶部主视觉', 'home', 10, 'ACTIVE', 'schema', NOW(), NOW(), 0),
  ('home.conversion-banner', '首页转化横幅', 'home', 20, 'ACTIVE', 'schema', NOW(), NOW(), 0),
  ('store.hero', '商城顶部横幅', 'store', 30, 'ACTIVE', 'schema', NOW(), NOW(), 0),
  ('earn.hero', '赚取顶部横幅', 'earn', 40, 'ACTIVE', 'schema', NOW(), NOW(), 0),
  ('me.notice', '我的页面提示', 'me', 50, 'ACTIVE', 'schema', NOW(), NOW(), 0);

CREATE TABLE IF NOT EXISTS nx_content_experiment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  experiment_id VARCHAR(64) NOT NULL,
  copy_key VARCHAR(96) NOT NULL,
  audience VARCHAR(96) NOT NULL,
  audience_snapshot_json JSON NULL,
  impressions_label VARCHAR(32) NOT NULL,
  conversions_label VARCHAR(32) NOT NULL,
  state VARCHAR(32) NOT NULL DEFAULT 'RUNNING',
  note VARCHAR(255) NULL,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_experiment_id (experiment_id),
  KEY idx_content_experiment_copy_state (copy_key, state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_content_experiment_variant (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  experiment_id VARCHAR(64) NOT NULL,
  variant_name VARCHAR(128) NOT NULL,
  copy_version VARCHAR(32) NULL,
  split_pct INT NOT NULL,
  cvr_pct DECIMAL(8,2) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_experiment_variant (experiment_id, variant_name),
  KEY idx_content_experiment_variant_version (experiment_id, copy_version),
  KEY idx_content_experiment_variant_order (experiment_id, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Backfill only when every live variant resolves to one safe audience snapshot.
UPDATE nx_content_experiment experiment
JOIN (
  SELECT candidate.experiment_id,
         MIN(CAST(version.audience_json AS CHAR)) AS audience_snapshot_json
    FROM nx_content_experiment candidate
    JOIN nx_content_experiment_variant variant
      ON variant.experiment_id = candidate.experiment_id
     AND variant.is_deleted = 0
    LEFT JOIN nx_content_copy_version version
      ON version.copy_key = candidate.copy_key
     AND version.version = variant.copy_version
     AND version.is_deleted = 0
   WHERE candidate.is_deleted = 0
     AND candidate.state IN ('SCHEDULED', 'RUNNING')
   GROUP BY candidate.experiment_id
  HAVING COUNT(*) > 0
     AND COUNT(version.id) = COUNT(*)
     AND COUNT(version.audience_json) = COUNT(*)
     AND COUNT(DISTINCT CAST(version.audience_json AS CHAR)) = 1
) safe_snapshot
  ON safe_snapshot.experiment_id = experiment.experiment_id
   SET experiment.audience_snapshot_json = safe_snapshot.audience_snapshot_json
 WHERE experiment.audience_snapshot_json IS NULL
   AND experiment.is_deleted = 0
   AND experiment.state IN ('SCHEDULED', 'RUNNING');

CREATE TABLE IF NOT EXISTS nx_content_experiment_assignment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  experiment_id VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  variant_name VARCHAR(128) NOT NULL,
  copy_version VARCHAR(32) NOT NULL,
  bucket_no INT NOT NULL,
  exposed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_content_experiment_assignment (experiment_id, user_id),
  KEY idx_content_experiment_assignment_variant (experiment_id, variant_name),
  KEY idx_content_experiment_assignment_exposed (experiment_id, exposed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_content_experiment_conversion (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  experiment_id VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  conversion_key VARCHAR(96) NOT NULL,
  variant_name VARCHAR(128) NOT NULL,
  converted_at DATETIME NOT NULL,
  UNIQUE KEY uk_content_experiment_conversion (experiment_id, user_id),
  KEY idx_content_experiment_conversion_variant (experiment_id, variant_name, converted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_content_experiment_framework (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  param_key VARCHAR(64) NOT NULL,
  param_name VARCHAR(128) NOT NULL,
  current_value VARCHAR(80) NOT NULL,
  description VARCHAR(255) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_content_framework_key (param_key),
  KEY idx_content_framework_order (sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_trust_section (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  section_key VARCHAR(64) NOT NULL,
  description VARCHAR(255) NOT NULL,
  struct_text VARCHAR(500) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PUBLISHED',
  role_gate VARCHAR(64) NOT NULL,
  high_sensitivity TINYINT NOT NULL DEFAULT 0,
  last_change VARCHAR(32) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_trust_section_key (section_key),
  KEY idx_trust_section_status_order (status, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_trust_section_version (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  section_key VARCHAR(64) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  description VARCHAR(255) NOT NULL,
  struct_text VARCHAR(255) NOT NULL,
  fields_json MEDIUMTEXT NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  revision BIGINT NOT NULL DEFAULT 0,
  last_operator VARCHAR(128) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_trust_section_version (section_key, version_label, is_deleted),
  KEY idx_trust_section_version_status (section_key, status, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_trust_section_field (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  section_key VARCHAR(64) NOT NULL,
  field_key VARCHAR(128) NOT NULL,
  field_value VARCHAR(500) NOT NULL,
  field_delta VARCHAR(64) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_trust_section_field (section_key, field_key),
  KEY idx_trust_section_field_order (section_key, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_jurisdiction_catalog (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  jurisdiction_code VARCHAR(32) NOT NULL,
  jurisdiction_name VARCHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'DISABLED',
  revision BIGINT NOT NULL DEFAULT 1,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_jurisdiction_catalog_code (jurisdiction_code),
  KEY idx_disclosure_jurisdiction_catalog_status (status, is_deleted),
  CONSTRAINT chk_disclosure_jurisdiction_catalog_status CHECK (status IN ('ACTIVE','DISABLED','ARCHIVED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_jurisdiction (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  jurisdiction_code VARCHAR(32) NOT NULL,
  jurisdiction_name VARCHAR(64) NOT NULL,
  country_codes VARCHAR(255) NOT NULL DEFAULT '',
  version_label VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PUBLISHED',
  published_at_label VARCHAR(32) NULL,
  affected_count BIGINT NOT NULL DEFAULT 0,
  ack_progress_pct DECIMAL(8,2) NOT NULL DEFAULT 0,
  blocked_count BIGINT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_jurisdiction (jurisdiction_code),
  KEY idx_disclosure_jurisdiction_version (version_label, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_chapter (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  jurisdiction_code VARCHAR(32) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  chapter_no VARCHAR(16) NOT NULL,
  zh_title VARCHAR(255) NOT NULL,
  vi_title VARCHAR(255) NOT NULL,
  en_title VARCHAR(255) NOT NULL,
  zh_body TEXT NOT NULL,
  vi_body TEXT NOT NULL,
  en_body TEXT NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_chapter (jurisdiction_code, version_label, chapter_no),
  KEY idx_disclosure_chapter_order (jurisdiction_code, version_label, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_gate_action (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  action_key VARCHAR(64) NOT NULL,
  action_name VARCHAR(128) NOT NULL,
  description VARCHAR(500) NOT NULL,
  status_label VARCHAR(64) NOT NULL,
  tone VARCHAR(32) NOT NULL DEFAULT 'dim',
  active TINYINT NOT NULL DEFAULT 0,
  sort_order INT NOT NULL DEFAULT 0,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_gate_action (action_key),
  KEY idx_disclosure_gate_action_order (active, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_disclosure_gate_action
  (action_key,action_name,description,status_label,tone,active,sort_order,last_operator,is_deleted)
VALUES
  ('staking','质押锁仓','质押锁仓前必须确认当前司法辖区生效的风险披露','ACTIVE','warn',1,40,'schema:g1-staking-disclosure',0)
ON DUPLICATE KEY UPDATE
  action_name=VALUES(action_name),description=VALUES(description),status_label=VALUES(status_label),
  tone=VALUES(tone),active=VALUES(active),sort_order=VALUES(sort_order),
  last_operator=VALUES(last_operator),is_deleted=0;

-- I5-BE-03: exchange is a live disclosure-gate action, not a retired one.
-- New databases start unrestricted; an existing exchange row keeps its state.
INSERT INTO nx_disclosure_gate_action
  (action_key,action_name,description,status_label,tone,active,sort_order,last_operator,is_deleted)
VALUES
  ('exchange','兑换','兑换（App 新兑换与 G2 排队处理）的风险披露确认范围','REMOVED','dim',0,60,'schema:i5-exchange-disclosure',0)
ON DUPLICATE KEY UPDATE
  is_deleted=0;

INSERT INTO nx_config_item
  (config_key,config_value,value_type,config_group,visibility,remark,status,created_at,updated_at,is_deleted)
VALUES
  ('disclosure.gate.staking','true','BOOLEAN','content','ADMIN',
   'I5 per-user disclosure requirement; not a global staking stop',1,NOW(),NOW(),0)
ON DUPLICATE KEY UPDATE
  config_value=VALUES(config_value),value_type=VALUES(value_type),config_group=VALUES(config_group),
  visibility=VALUES(visibility),remark=VALUES(remark),status=1,is_deleted=0;

CREATE TABLE IF NOT EXISTS nx_disclosure_draft (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  jurisdiction_code VARCHAR(32) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  language_scope VARCHAR(32) NOT NULL,
  effective_date VARCHAR(32) NOT NULL,
  requires_reack TINYINT NOT NULL DEFAULT 1,
  zh_body TEXT NOT NULL,
  vi_body TEXT NOT NULL,
  en_body TEXT NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  revision BIGINT NOT NULL DEFAULT 1,
  content_hash CHAR(64) NOT NULL DEFAULT '',
  published_slot TINYINT GENERATED ALWAYS AS (
    CASE WHEN status = 'PUBLISHED' AND is_deleted = 0 THEN 1 ELSE NULL END
  ) STORED,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_draft (jurisdiction_code, version_label),
  UNIQUE KEY uk_disclosure_single_published (jurisdiction_code, published_slot),
  KEY idx_disclosure_draft_status (jurisdiction_code, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_ack_status (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  jurisdiction_code VARCHAR(32) NOT NULL,
  required_version VARCHAR(32) NOT NULL,
  acknowledged_version VARCHAR(32) NULL,
  ack_status VARCHAR(16) NOT NULL DEFAULT 'STALE',
  acknowledged_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_disclosure_ack_user_jurisdiction (user_id, jurisdiction_code),
  KEY idx_disclosure_ack_gate (jurisdiction_code, required_version, ack_status, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_read_token (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  token_hash CHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  jurisdiction_code VARCHAR(32) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  expires_at DATETIME NOT NULL,
  consumed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_disclosure_read_token_hash (token_hash),
  UNIQUE KEY uk_disclosure_read_token_binding (user_id, jurisdiction_code, version_label),
  KEY idx_disclosure_read_token_expiry (expires_at, consumed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_disclosure_gate_block_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  jurisdiction_code VARCHAR(32) NOT NULL,
  action_key VARCHAR(64) NOT NULL,
  business_flow_id VARCHAR(128) NOT NULL,
  blocked_at DATETIME NOT NULL,
  UNIQUE KEY uk_disclosure_gate_block_flow (user_id, action_key, business_flow_id),
  KEY idx_disclosure_gate_block_jurisdiction (jurisdiction_code, blocked_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ===== 客户档案:自定义标签 + 内部备注(content 域,按 user_id 聚合,跨会话共享)=====

-- 客户自定义标签(坐席手动添加;物理删除,UNIQUE 防重,操作历史走审计日志)
CREATE TABLE IF NOT EXISTS nx_customer_tag (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  tag VARCHAR(64) NOT NULL,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_customer_tag_user_tag (user_id, tag),
  KEY idx_customer_tag_user (user_id, is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 客户内部备注(坐席留档;软删除保留合规追溯)
CREATE TABLE IF NOT EXISTS nx_customer_note (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  author VARCHAR(64) NOT NULL,
  content VARCHAR(2000) NOT NULL,
  last_operator VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  KEY idx_customer_note_user_time (user_id, is_deleted, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_audit_object_lock (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  ticket_id VARCHAR(64) NOT NULL,
  target_domain VARCHAR(4) NOT NULL,
  target_type VARCHAR(64) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  operator VARCHAR(128) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_target (target_domain, target_type, target_id),
  KEY idx_lock_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_admin_risk_param (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  section_key VARCHAR(32) NOT NULL,
  param_key VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  value_text VARCHAR(128) NOT NULL,
  unit_text VARCHAR(64) DEFAULT NULL,
  sub_text VARCHAR(255) NOT NULL,
  note_text VARCHAR(1000) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_admin_risk_param (section_key,param_key),
  KEY idx_admin_risk_param_section (section_key,is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Janus trusted executor baseline. The canonical startup runner still applies the idempotent migration.
CREATE TABLE IF NOT EXISTS nx_janus_applied_proof (
  id BIGINT NOT NULL AUTO_INCREMENT,
  proof_id VARCHAR(40) NOT NULL,
  executor_mode VARCHAR(16) NOT NULL,
  executor_id VARCHAR(64) NOT NULL,
  proof_nonce VARCHAR(128) NOT NULL,
  proof_hash CHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  sid VARCHAR(128) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  command_version BIGINT NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  target_version INT NULL,
  target_catalog_version BIGINT NULL,
  handoff_receipt VARCHAR(512) NOT NULL,
  proof_timestamp DATETIME(3) NOT NULL,
  earnings_consumed_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_janus_applied_proof_id (proof_id),
  UNIQUE KEY uk_janus_applied_proof_nonce (executor_id, proof_nonce),
  KEY idx_janus_applied_proof_command (sid, command_id, command_version),
  KEY idx_janus_applied_proof_user (user_id, device_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_janus_executor_claim_nonce (
  executor_id VARCHAR(128) NOT NULL,
  claim_nonce VARCHAR(128) NOT NULL,
  claim_hash CHAR(64) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  proof_timestamp DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (executor_id, claim_nonce),
  KEY idx_janus_executor_claim_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_janus_command_lease (
  device_id VARCHAR(128) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  command_version BIGINT NOT NULL,
  executor_id VARCHAR(128) NOT NULL,
  claim_nonce VARCHAR(128) NOT NULL,
  lease_token CHAR(64) NOT NULL,
  fencing_token BIGINT NOT NULL DEFAULT 1,
  lease_until DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (device_id, command_id, command_version),
  UNIQUE KEY uk_janus_command_lease_token (lease_token),
  KEY idx_janus_command_lease_expiry (lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- G2 acceptance-only fixture persistence. Never join these tables to production exchange/wallet/ledger read models.
CREATE TABLE IF NOT EXISTS nx_g2_acceptance_sandbox_batch (
  batch_no VARCHAR(80) PRIMARY KEY, source VARCHAR(16) NOT NULL, source_environment VARCHAR(16) NOT NULL,
  status VARCHAR(24) NOT NULL, created_at DATETIME NOT NULL, updated_at DATETIME NOT NULL,
  CONSTRAINT chk_g2_acceptance_batch_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_g2_acceptance_sandbox_order (
  exchange_no VARCHAR(100) PRIMARY KEY, batch_no VARCHAR(80) NOT NULL, fixture_outcome VARCHAR(16) NOT NULL,
  status VARCHAR(24) NOT NULL, reason_code VARCHAR(80), reason VARCHAR(255), amount_usdt DECIMAL(20,6) NOT NULL,
  source VARCHAR(16) NOT NULL, source_environment VARCHAR(16) NOT NULL, created_at DATETIME NOT NULL, updated_at DATETIME NOT NULL,
  KEY idx_g2_acceptance_order_batch (batch_no),
  CONSTRAINT chk_g2_acceptance_order_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_g2_acceptance_sandbox_ledger (
  entry_no VARCHAR(120) PRIMARY KEY, batch_no VARCHAR(80) NOT NULL, exchange_no VARCHAR(100) NOT NULL,
  asset VARCHAR(16) NOT NULL, direction VARCHAR(8) NOT NULL, amount DECIMAL(20,6) NOT NULL,
  source VARCHAR(16) NOT NULL, source_environment VARCHAR(16) NOT NULL, created_at DATETIME NOT NULL,
  KEY idx_g2_acceptance_ledger_batch (batch_no),
  CONSTRAINT chk_g2_acceptance_ledger_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_g2_acceptance_sandbox_idempotency (
  command_key VARCHAR(160) PRIMARY KEY, batch_no VARCHAR(80) NOT NULL, created_at DATETIME NOT NULL,
  KEY idx_g2_acceptance_idempotency_batch (batch_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- L6 Acceptance Sandbox facts. Production behavior facts and outbox never read this table.
CREATE TABLE IF NOT EXISTS nx_behavior_sandbox_fact (
  id BIGINT NOT NULL AUTO_INCREMENT,
  event_id VARCHAR(64) NOT NULL,
  client_event_id CHAR(32) NOT NULL,
  dedupe_key CHAR(64) NOT NULL,
  fingerprint CHAR(64) NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  observation_token CHAR(64) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  event_name VARCHAR(64) NOT NULL,
  session_hash CHAR(64) NOT NULL,
  actor_hash CHAR(64) NOT NULL,
  route VARCHAR(160) NOT NULL,
  page_level TINYINT NOT NULL,
  parent_l1 VARCHAR(160) NOT NULL,
  parent_l2 VARCHAR(160) NOT NULL,
  dwell_ms BIGINT NULL,
  x_norm DECIMAL(6,4) NULL,
  y_norm DECIMAL(6,4) NULL,
  zone VARCHAR(32) NULL,
  element_id VARCHAR(64) NULL,
  device_type VARCHAR(16) NOT NULL,
  locale VARCHAR(16) NOT NULL,
  occurred_at DATETIME(3) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_behavior_sandbox_run_client_event_id (run_id, client_event_id),
  UNIQUE KEY uk_behavior_sandbox_run_dedupe_key (run_id, dedupe_key),
  KEY idx_behavior_sandbox_fingerprint (fingerprint),
  KEY idx_behavior_sandbox_run_time (run_id, occurred_at),
  KEY idx_behavior_sandbox_observation_token (observation_token),
  KEY idx_behavior_sandbox_run_actor_session_time (run_id, actor_hash, session_hash, occurred_at),
  KEY idx_behavior_sandbox_run_route_time (run_id, route, occurred_at),
  KEY idx_behavior_sandbox_session_time (session_hash, occurred_at),
  KEY idx_behavior_sandbox_event_time (event_name, occurred_at),
  CONSTRAINT chk_behavior_sandbox_provenance CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Commerce callback state is isolated; money movements reuse the authoritative
-- nx_funds_sandbox_wallet and nx_funds_sandbox_ledger tables above.
CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_catalog (
  monthly_target_usdt DECIMAL(12,2) NULL,
  monthly_target_band_pct DECIMAL(4,1) NULL,
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  product_id BIGINT NOT NULL,
  product_no VARCHAR(96) NOT NULL,
  name VARCHAR(255) NOT NULL,
  tier VARCHAR(32) NOT NULL,
  price_usdt DECIMAL(18,6) NOT NULL,
  stock INT NOT NULL,
  inventory_mode VARCHAR(16) NOT NULL DEFAULT 'FINITE',
  sold_count INT NOT NULL DEFAULT 0,
  device_type VARCHAR(64) NULL,
  generation VARCHAR(64) NULL,
  gpu_model VARCHAR(255) NULL,
  vram_total_gb INT NULL,
  hashrate DECIMAL(18,6) NULL,
  daily_usdt DECIMAL(18,6) NOT NULL,
  daily_nex DECIMAL(18,6) NOT NULL,
  tagline VARCHAR(255) NULL,
  badge VARCHAR(128) NULL,
  unlock_phase VARCHAR(32) NULL,
  power_text VARCHAR(64) NULL,
  datacenter VARCHAR(128) NULL,
  uptime VARCHAR(64) NULL,
  warranty VARCHAR(128) NULL,
  phone_daily_earn DECIMAL(18,6) NULL,
  phone_daily_earn_nex DECIMAL(18,6) NULL,
  features_json TEXT NULL,
  ai_image_gen_per_min DECIMAL(18,6) NULL,
  ai_llm_tokens_per_sec DECIMAL(18,6) NULL,
  ai_video_min_per_hour DECIMAL(18,6) NULL,
  ai_fine_tune_mins DECIMAL(18,6) NULL,
  ai_unlocks VARCHAR(255) NULL,
  purchase_gate_json TEXT NULL,
  run_id VARCHAR(96) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  sandbox TINYINT(1) NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_catalog_run_product (run_id,product_id),
  UNIQUE KEY uk_commerce_sandbox_catalog_run_no (run_id,product_no),
  CONSTRAINT chk_commerce_sandbox_catalog_stock CHECK (stock >= 0 AND sold_count >= 0),
  CONSTRAINT chk_commerce_sandbox_catalog_inventory_mode CHECK (inventory_mode IN ('FINITE','UNLIMITED')),
  CONSTRAINT chk_commerce_sandbox_catalog_unlimited_share CHECK (inventory_mode = 'FINITE' OR UPPER(device_type) = 'SHARE'),
  CONSTRAINT chk_commerce_sandbox_catalog_price CHECK (price_usdt > 0),
  CONSTRAINT chk_commerce_sandbox_catalog_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_order (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  order_no VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  order_type VARCHAR(16) NOT NULL DEFAULT 'SINGLE',
  item_count INT NOT NULL DEFAULT 1,
  amount_usdt DECIMAL(18,6) NOT NULL,
  canonical_revision BIGINT NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  state VARCHAR(32) NOT NULL,
  wallet_debited TINYINT NOT NULL DEFAULT 0,
  stock_returned TINYINT NOT NULL DEFAULT 0,
  run_id VARCHAR(96) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_order_run_no (run_id,order_no),
  KEY idx_commerce_sandbox_order_user_time (run_id,user_id,created_at),
  CONSTRAINT chk_commerce_sandbox_order_quantity CHECK (quantity > 0),
  CONSTRAINT chk_commerce_sandbox_order_amount CHECK (amount_usdt >= 0),
  CONSTRAINT chk_commerce_sandbox_order_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_inventory (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  order_no VARCHAR(96) NOT NULL,
  product_id BIGINT NOT NULL,
  product_no VARCHAR(96) NOT NULL,
  unit_price_usdt DECIMAL(18,6) NOT NULL,
  reserved_quantity INT NOT NULL,
  released_quantity INT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  run_id VARCHAR(96) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_inventory_run_order_product (run_id,order_no,product_id),
  CONSTRAINT chk_commerce_sandbox_inventory_quantity CHECK (reserved_quantity > 0 AND released_quantity IN (0,reserved_quantity)),
  CONSTRAINT chk_commerce_sandbox_inventory_price CHECK (unit_price_usdt > 0),
  CONSTRAINT chk_commerce_sandbox_inventory_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_callback_inbox (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  event_id VARCHAR(128) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  target_status VARCHAR(48) NOT NULL,
  expected_version BIGINT NOT NULL,
  request_hash CHAR(64) NOT NULL,
  canonical_status VARCHAR(48) NOT NULL,
  result_version BIGINT NOT NULL,
  wallet_after DECIMAL(18,6) NULL,
  run_id VARCHAR(96) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  received_at DATETIME NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_callback_run_event (run_id,event_id),
  KEY idx_commerce_sandbox_callback_order (run_id,order_no,received_at),
  CONSTRAINT chk_commerce_sandbox_callback_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_order_receipt (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  result_json JSON NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_receipt_run_user_key (run_id,user_id,idempotency_key),
  CONSTRAINT chk_commerce_sandbox_receipt_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_audit (
  id BIGINT PRIMARY KEY AUTO_INCREMENT, run_id VARCHAR(96) NOT NULL, event_id VARCHAR(128) NOT NULL,
  order_no VARCHAR(96) NOT NULL, actor VARCHAR(128) NOT NULL, reason VARCHAR(300) NOT NULL, event VARCHAR(48) NOT NULL,
  replay TINYINT NOT NULL, canonical_status VARCHAR(48) NOT NULL, result_version BIGINT NOT NULL, wallet_after DECIMAL(18,6) NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  strict_profile TINYINT NOT NULL, created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_commerce_sandbox_audit_run_order (run_id,order_no,created_at),
  CONSTRAINT chk_commerce_sandbox_audit_source CHECK (source='mock' AND source_environment='SANDBOX' AND strict_profile=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_developer_api_key (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  key_id VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  name VARCHAR(100) NOT NULL,
  key_hash CHAR(64) NOT NULL,
  key_prefix VARCHAR(32) NOT NULL,
  key_last4 CHAR(4) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(64) NOT NULL DEFAULT '',
  last_used_at DATETIME NULL,
  revoked_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_developer_api_key_id (key_id),
  UNIQUE KEY uk_developer_api_key_idem (user_id,source_environment,run_id,idempotency_key),
  UNIQUE KEY uk_developer_api_key_hash (key_hash),
  KEY idx_developer_api_key_owner (user_id,source_environment,run_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_developer_webhook (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  name VARCHAR(100) NOT NULL,
  url VARCHAR(2048) NOT NULL,
  events_json JSON NOT NULL,
  secret_hash CHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  delivery_status VARCHAR(32) NOT NULL DEFAULT 'NOT_DELIVERED',
  version BIGINT NOT NULL DEFAULT 0,
  secret_rotation_key VARCHAR(128) NULL,
  secret_rotation_hash CHAR(64) NULL,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(64) NOT NULL DEFAULT '',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_developer_webhook_idem (user_id,source_environment,run_id,idempotency_key),
  KEY idx_developer_webhook_owner (user_id,source_environment,run_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_commerce_sandbox_trial_claim (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  claim_no VARCHAR(96) NOT NULL,
  product_no VARCHAR(96) NOT NULL,
  device_name VARCHAR(255) NOT NULL,
  status VARCHAR(32) NOT NULL,
  claimed_at DATETIME NOT NULL,
  expires_at DATETIME NOT NULL,
  finished_at DATETIME NULL,
  version BIGINT NOT NULL DEFAULT 0,
  shadow_daily_usdt DECIMAL(18,6) NOT NULL,
  shadow_daily_nex DECIMAL(18,6) NOT NULL,
  offset_cap_usdt DECIMAL(18,6) NOT NULL,
  price_usdt DECIMAL(18,6) NOT NULL,
  order_no VARCHAR(96) NULL,
  payment_no VARCHAR(96) NULL,
  discount_usdt DECIMAL(18,6) NULL,
  amount_usdt DECIMAL(18,6) NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_commerce_sandbox_trial_run_user (run_id,user_id),
  UNIQUE KEY uk_commerce_sandbox_trial_run_claim (run_id,claim_no),
  CONSTRAINT chk_commerce_sandbox_trial_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Learning Acceptance Sandbox facts. Published course content remains shared read-only;
-- progress, attempts, rewards, events and idempotency receipts are isolated here.
CREATE TABLE IF NOT EXISTS nx_learning_sandbox_progress (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(64) NOT NULL,
  progress_pct INT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  last_score INT NOT NULL DEFAULT 0,
  started_at DATETIME NULL,
  completed_at DATETIME NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_learning_sandbox_progress_run_user_course_version (run_id, user_id, course_id, course_version),
  KEY idx_learning_sandbox_progress_user_updated (user_id, updated_at),
  CONSTRAINT chk_learning_sandbox_progress_pct CHECK (progress_pct BETWEEN 0 AND 100),
  CONSTRAINT chk_learning_sandbox_progress_attempts CHECK (attempts >= 0),
  CONSTRAINT chk_learning_sandbox_progress_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_learning_sandbox_event (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(64) NOT NULL,
  event_type VARCHAR(64) NOT NULL,
  event_payload JSON NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_learning_sandbox_event_once (run_id, user_id, course_id, course_version, event_type),
  KEY idx_learning_sandbox_event_user_created (user_id, created_at),
  CONSTRAINT chk_learning_sandbox_event_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_learning_sandbox_reward_ledger (
  id BIGINT NOT NULL AUTO_INCREMENT,
  reward_no VARCHAR(160) NOT NULL,
  user_id BIGINT NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(64) NOT NULL,
  amount_nex DECIMAL(24,6) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'GRANTED',
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_learning_sandbox_reward_no (reward_no),
  UNIQUE KEY uk_learning_sandbox_reward_user_course_version (run_id, user_id, course_id, course_version),
  KEY idx_learning_sandbox_reward_user_created (user_id, created_at),
  CONSTRAINT chk_learning_sandbox_reward_amount CHECK (amount_nex > 0),
  CONSTRAINT chk_learning_sandbox_reward_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_learning_sandbox_idempotency (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(64) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  result_json JSON NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_learning_sandbox_idempotency_attempt (run_id, user_id, course_id, course_version, idempotency_key),
  KEY idx_learning_sandbox_idempotency_user_updated (user_id, updated_at),
  CONSTRAINT chk_learning_sandbox_idempotency_status CHECK (status IN ('PENDING', 'COMPLETED')),
  CONSTRAINT chk_learning_sandbox_idempotency_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_learning_sandbox_course (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(64) NOT NULL, course_id VARCHAR(96) NOT NULL, course_version VARCHAR(32) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'DRAFT', title_zh VARCHAR(255) NOT NULL, title_en VARCHAR(255) NOT NULL DEFAULT '', title_vi VARCHAR(255) NOT NULL DEFAULT '',
  body_zh TEXT NOT NULL, body_en TEXT NOT NULL, body_vi TEXT NOT NULL, category VARCHAR(64) NOT NULL, format VARCHAR(32) NOT NULL, level VARCHAR(32) NOT NULL,
  reward_nex DECIMAL(24,6) NOT NULL, duration VARCHAR(64) NOT NULL, featured TINYINT NOT NULL DEFAULT 0, quiz_json JSON NULL,
  pass_score INT NULL, retry_limit INT NULL, completion_condition VARCHAR(128) NOT NULL DEFAULT '', reward_event VARCHAR(96) NOT NULL DEFAULT '',
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX', revision BIGINT NOT NULL DEFAULT 0,
  published_course_id VARCHAR(96) GENERATED ALWAYS AS (CASE WHEN status='PUBLISHED' AND is_deleted=0 THEN course_id ELSE NULL END) STORED,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_sandbox_course_run_version (run_id,course_id,course_version),
  UNIQUE KEY uk_learning_sandbox_course_one_published (run_id,published_course_id),
  KEY idx_learning_sandbox_course_run_status (run_id,status,updated_at),
  CONSTRAINT chk_learning_sandbox_course_source CHECK (source='mock' AND source_environment='SANDBOX'),
  CONSTRAINT chk_learning_sandbox_course_status CHECK (status IN ('DRAFT','PUBLISHED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_learning_sandbox_admin_idempotency (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(64) NOT NULL, command_scope VARCHAR(96) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL, request_hash CHAR(64) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PENDING', result_json JSON NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'mock', source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_learning_sandbox_admin_idempotency (run_id,command_scope,idempotency_key),
  CONSTRAINT chk_learning_sandbox_admin_idempotency_source CHECK (source='mock' AND source_environment='SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Support Acceptance Sandbox facts. Production inboxes, schedulers, audits and outbox
-- do not consume these tables.
CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_run (
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  status VARCHAR(24) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (run_id, account_id),
  KEY idx_support_acceptance_run_account (account_id, updated_at),
  CONSTRAINT chk_support_acceptance_run_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_ticket (
  id BIGINT NOT NULL AUTO_INCREMENT,
  ticket_no VARCHAR(80) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  category VARCHAR(32) NOT NULL,
  priority VARCHAR(16) NOT NULL,
  title VARCHAR(160) NOT NULL,
  status VARCHAR(24) NOT NULL,
  owner_agent_id VARCHAR(80),
  owner_agent_name VARCHAR(120) NOT NULL,
  last_message_at DATETIME NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_support_acceptance_ticket_no (ticket_no),
  KEY idx_support_acceptance_ticket_account (account_id, run_id, updated_at),
  KEY idx_support_acceptance_ticket_run_status (run_id, status, updated_at),
  CONSTRAINT chk_support_acceptance_ticket_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_ticket_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  ticket_no VARCHAR(80) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  sender_type VARCHAR(16) NOT NULL,
  sender_name VARCHAR(120) NOT NULL,
  content VARCHAR(2000) NOT NULL,
  client_message_id VARCHAR(128),
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_support_acceptance_ticket_message_client (ticket_no, client_message_id),
  KEY idx_support_acceptance_ticket_message_account (account_id, run_id, ticket_no, id),
  CONSTRAINT chk_support_acceptance_ticket_message_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_conversation (
  id BIGINT NOT NULL AUTO_INCREMENT,
  conversation_no VARCHAR(80) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  conversation_type VARCHAR(24) NOT NULL,
  status VARCHAR(24) NOT NULL,
  owner_agent_id VARCHAR(80),
  owner_agent_name VARCHAR(120) NOT NULL,
  unread_count INT NOT NULL DEFAULT 0,
  last_message VARCHAR(2000) NOT NULL,
  last_message_at DATETIME NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_support_acceptance_conversation_no (conversation_no),
  KEY idx_support_acceptance_conversation_account (account_id, run_id, updated_at),
  KEY idx_support_acceptance_conversation_run_status (run_id, status, updated_at),
  CONSTRAINT chk_support_acceptance_conversation_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_conversation_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  conversation_no VARCHAR(80) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  sender_type VARCHAR(16) NOT NULL,
  sender_name VARCHAR(120) NOT NULL,
  content VARCHAR(2000) NOT NULL,
  client_message_id VARCHAR(128),
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_support_acceptance_conversation_message_client (conversation_no, client_message_id),
  KEY idx_support_acceptance_conversation_message_account (account_id, run_id, conversation_no, id),
  CONSTRAINT chk_support_acceptance_conversation_message_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_receipt (
  message_id BIGINT NOT NULL,
  conversation_no VARCHAR(80) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  receipt_status VARCHAR(16) NOT NULL,
  read_by VARCHAR(120),
  read_at DATETIME,
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (message_id),
  KEY idx_support_acceptance_receipt_account (account_id, run_id, conversation_no, receipt_status),
  CONSTRAINT chk_support_acceptance_receipt_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS nx_support_acceptance_sandbox_idempotency (
  command_key VARCHAR(160) NOT NULL,
  run_id VARCHAR(80) NOT NULL,
  account_id BIGINT NOT NULL,
  command_type VARCHAR(48) NOT NULL,
  business_key VARCHAR(128) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  payload_hash CHAR(64) NOT NULL,
  result_json JSON NOT NULL,
  result_type VARCHAR(32) NOT NULL,
  result_id VARCHAR(128) NOT NULL,
  status VARCHAR(24) NOT NULL,
  source VARCHAR(16) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (run_id, account_id, command_key),
  KEY idx_support_acceptance_command_business (account_id, run_id, command_type, business_key),
  KEY idx_support_acceptance_command_account (account_id, run_id, updated_at),
  CONSTRAINT chk_support_acceptance_command_source CHECK (source = 'mock' AND source_environment = 'SANDBOX')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Server-authoritative phone onboarding configuration and per-user result.
CREATE TABLE IF NOT EXISTS nx_onboarding_phone_tier_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tier INT NOT NULL,
  name VARCHAR(64) NOT NULL,
  tops_min INT NOT NULL,
  tops_max INT NOT NULL,
  base_rate_usdt DECIMAL(18,6) NOT NULL,
  base_rate_nex DECIMAL(18,6) NOT NULL,
  revision BIGINT NOT NULL DEFAULT 1,
  active TINYINT NOT NULL DEFAULT 1,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_onboarding_phone_tier (tier),
  KEY idx_onboarding_phone_tier_active (active,is_deleted,tier),
  CONSTRAINT chk_onboarding_phone_tier_range CHECK (tier BETWEEN 1 AND 5 AND tops_min >= 1 AND tops_max >= tops_min),
  CONSTRAINT chk_onboarding_phone_tier_rate CHECK (base_rate_usdt > 0 AND base_rate_nex > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_onboarding_phone_tier_config
  (tier,name,tops_min,tops_max,base_rate_usdt,base_rate_nex,revision,active,is_deleted)
VALUES
  (1,'Tier 1',8,18,0.040000,6.000000,1,1,0),
  (2,'Tier 2',19,24,0.050000,8.000000,1,1,0),
  (3,'Tier 3',25,34,0.060000,10.000000,1,1,0),
  (4,'Tier 4',35,46,0.080000,13.000000,1,1,0),
  (5,'Tier 5',47,58,0.095000,16.000000,1,1,0)
ON DUPLICATE KEY UPDATE tier=tier;

CREATE TABLE IF NOT EXISTS nx_onboarding_yield_comparison_config (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  config_key VARCHAR(64) NOT NULL,
  label VARCHAR(128) NOT NULL,
  daily_usdt DECIMAL(18,6) NOT NULL,
  daily_nex DECIMAL(18,6) NOT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  revision BIGINT NOT NULL DEFAULT 1,
  active TINYINT NOT NULL DEFAULT 1,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_onboarding_yield_comparison_key (config_key),
  KEY idx_onboarding_yield_comparison_active (active,is_deleted,sort_order),
  CONSTRAINT chk_onboarding_yield_comparison_rate CHECK (daily_usdt > 0 AND daily_nex > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_onboarding_yield_comparison_config
  (config_key,label,daily_usdt,daily_nex,sort_order,revision,active,is_deleted)
VALUES
  ('phone','Phone',0.060000,10.000000,1,1,1,0),
  ('s1','UVELBox S1',1.200000,65.000000,2,1,1,0),
  ('pro','UVELBox Pro',4.800000,260.000000,3,1,1,0),
  ('rack','UVELRack',18.000000,980.000000,4,1,1,0)
ON DUPLICATE KEY UPDATE config_key=config_key;

CREATE TABLE IF NOT EXISTS nx_onboarding_calibration (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  device_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  user_device_id BIGINT NULL,
  signal_json JSON NOT NULL,
  derived_json JSON NOT NULL,
  comparison_json JSON NOT NULL,
  source VARCHAR(32) NOT NULL DEFAULT 'server',
  server_canonical TINYINT NOT NULL DEFAULT 1,
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(96) NOT NULL DEFAULT '',
  config_revision BIGINT NOT NULL,
  row_version BIGINT NOT NULL DEFAULT 0,
  idempotency_key VARCHAR(128) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  activation_status VARCHAR(16) NOT NULL DEFAULT 'CALIBRATED',
  activation_idempotency_key VARCHAR(128) NULL,
  activation_request_hash CHAR(64) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_onboarding_calibration_scope (user_id,source_environment,run_id,device_id),
  UNIQUE KEY uk_onboarding_calibration_idem_scope (user_id,source_environment,run_id,device_id,idempotency_key),
  KEY idx_onboarding_calibration_user_scope (user_id,source_environment,run_id,updated_at),
  KEY idx_onboarding_calibration_user_device (user_device_id,activation_status),
  CONSTRAINT chk_onboarding_calibration_source CHECK (source='server' AND server_canonical=1),
  CONSTRAINT chk_onboarding_calibration_activation CHECK (activation_status IN ('CALIBRATED','ACTIVE','DEFERRED')),
  CONSTRAINT chk_onboarding_calibration_environment CHECK (
    source_environment IN ('PRODUCTION','SANDBOX')
    AND ((source_environment='PRODUCTION' AND run_id='') OR (source_environment='SANDBOX' AND run_id <> ''))
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Account-scoped storefront release notification subscriptions.
CREATE TABLE IF NOT EXISTS nx_product_notification_subscription (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  product_no VARCHAR(64) NOT NULL,
  release_state VARCHAR(96) NOT NULL,
  release_phase_id VARCHAR(64) NULL,
  revision VARCHAR(64) NOT NULL,
  source VARCHAR(64) NOT NULL DEFAULT 'nx_product',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'PRODUCTION',
  run_id VARCHAR(96) NOT NULL DEFAULT '',
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  active_subscription_key VARCHAR(256)
    GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' AND is_deleted = 0
                              THEN CONCAT(user_id, ':', source_environment, ':', run_id, ':', product_no) ELSE NULL END) STORED,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_product_notification_active (active_subscription_key),
  KEY idx_product_notification_user (user_id,source_environment,run_id,status,updated_at),
  KEY idx_product_notification_product (product_no,source_environment,run_id,status,updated_at),
  CONSTRAINT chk_product_notification_environment CHECK (source_environment IN ('PRODUCTION','SANDBOX')),
  CONSTRAINT chk_product_notification_run CHECK ((source_environment='PRODUCTION' AND run_id='') OR (source_environment='SANDBOX' AND run_id <> ''))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Local sandbox quest progress. Weekly definitions may mirror PC-managed
-- nx_mission configuration; nx_user_mission is never read or written.
CREATE TABLE IF NOT EXISTS nx_growth_quest_sandbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(96) NOT NULL,
  user_id BIGINT NOT NULL,
  quest_code VARCHAR(64) NOT NULL,
  quest_name VARCHAR(128) NOT NULL,
  layer VARCHAR(32) NOT NULL,
  reward_nex DECIMAL(18,6) NOT NULL,
  mission_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  claim_idempotency_key VARCHAR(128) NULL,
  sort_order INT NOT NULL DEFAULT 0,
  source VARCHAR(32) NOT NULL DEFAULT 'mock',
  source_environment VARCHAR(16) NOT NULL DEFAULT 'SANDBOX',
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_quest_sandbox_scope (run_id,user_id,quest_code),
  KEY idx_growth_quest_sandbox_user (run_id,user_id,source_environment,mission_status),
  CONSTRAINT chk_growth_quest_sandbox_source CHECK (source='mock' AND source_environment='SANDBOX'),
  CONSTRAINT chk_growth_quest_sandbox_status CHECK (mission_status IN ('PENDING','COMPLETED','CLAIMABLE','CLAIMED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_day_one_instance (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  instance_key VARCHAR(48) NOT NULL,
  snapshot_status VARCHAR(16) NOT NULL,
  entered_at DATETIME NOT NULL,
  eligibility_hours INT NOT NULL,
  full_reward_hours INT NOT NULL,
  eligible_until DATETIME NOT NULL,
  tri_reward VARCHAR(96) NULL,
  quest_bonus_multiplier DECIMAL(18,6) NULL,
  rhythm_month INT NULL,
  required_task_count INT NOT NULL,
  definition_hash CHAR(64) NOT NULL,
  snapshot_source VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_day_one_instance_user_key (user_id,instance_key),
  KEY idx_growth_day_one_instance_user_window (user_id,eligible_until,is_deleted),
  KEY idx_growth_day_one_instance_window (snapshot_status,entered_at,eligible_until,is_deleted),
  CONSTRAINT chk_growth_day_one_instance_status CHECK (snapshot_status IN ('SNAPSHOT','EMPTY')),
  CONSTRAINT chk_growth_day_one_instance_window CHECK (eligibility_hours BETWEEN 24 AND 720
    AND full_reward_hours BETWEEN 1 AND eligibility_hours AND eligible_until > entered_at),
  CONSTRAINT chk_growth_day_one_instance_snapshot_shape CHECK (
    (snapshot_status='EMPTY' AND required_task_count=0 AND tri_reward IS NULL
      AND quest_bonus_multiplier IS NULL AND rhythm_month IS NULL)
    OR (snapshot_status='SNAPSHOT' AND required_task_count>0 AND tri_reward IS NOT NULL
      AND quest_bonus_multiplier > 0 AND rhythm_month > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_day_one_instance_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  instance_id BIGINT NOT NULL,
  source_mission_id BIGINT NOT NULL,
  quest_code VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  category VARCHAR(32) NOT NULL,
  action_route VARCHAR(255) NOT NULL,
  reward_points INT NOT NULL DEFAULT 0,
  ordinal INT NOT NULL,
  completion_mode VARCHAR(32) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_day_one_item_code (instance_id,quest_code),
  UNIQUE KEY uk_growth_day_one_item_source (instance_id,source_mission_id),
  KEY idx_growth_day_one_item_instance (instance_id,ordinal,is_deleted),
  CONSTRAINT chk_growth_day_one_item_ordinal CHECK (ordinal > 0),
  CONSTRAINT chk_growth_day_one_item_reward CHECK (reward_points >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_growth_day_one_instance_binding (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  instance_id BIGINT NOT NULL,
  source_mission_id BIGINT NOT NULL,
  source_binding_id BIGINT NOT NULL,
  binding_code VARCHAR(48) NOT NULL,
  producer VARCHAR(32) NOT NULL,
  event_type VARCHAR(128) NOT NULL,
  user_id_field VARCHAR(64) NOT NULL,
  rule_json JSON NOT NULL,
  binding_hash CHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_growth_day_one_binding_code (instance_id,binding_code),
  UNIQUE KEY uk_growth_day_one_binding_source (instance_id,source_binding_id),
  KEY idx_growth_day_one_binding_event (event_type,producer,is_deleted),
  KEY idx_growth_day_one_binding_item (instance_id,source_mission_id,is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D1 bank receipt uploads are immutable, server-classified proof assets. The
-- opaque asset id can be bound once to a single reconciliation.
CREATE TABLE IF NOT EXISTS nx_vietqr_receipt_evidence (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  asset_id VARCHAR(64) NOT NULL,
  object_key VARCHAR(255) NOT NULL,
  purpose VARCHAR(64) NOT NULL,
  content_type VARCHAR(128) NOT NULL,
  size_bytes BIGINT NOT NULL,
  content_sha256 CHAR(64) NOT NULL,
  uploaded_by VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
  bound_resource_type VARCHAR(64) NULL,
  bound_resource_id VARCHAR(96) NULL,
  bound_by VARCHAR(128) NULL,
  bound_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  is_deleted TINYINT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_vietqr_receipt_evidence_asset (asset_id),
  UNIQUE KEY uk_vietqr_receipt_evidence_object (object_key),
  KEY idx_vietqr_receipt_evidence_status (purpose, status, created_at),
  KEY idx_vietqr_receipt_evidence_bound (bound_resource_type, bound_resource_id),
  CONSTRAINT chk_vietqr_receipt_evidence_status CHECK (status IN ('AVAILABLE', 'BOUND')),
  CONSTRAINT chk_vietqr_receipt_evidence_size CHECK (size_bytes > 0 AND size_bytes <= 10485760)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The isolated runtime was retired on 2026-08-28. Historical definitions are
-- intentionally left above so old dumps remain readable, but a canonical
-- schema installation must finish without any of those active tables.
DROP TABLE IF EXISTS
  nx_compute_sandbox_reward,
  nx_growth_wheel_sandbox_scope,
  nx_growth_wheel_sandbox_tier,
  nx_growth_wheel_sandbox_guard,
  nx_growth_wheel_sandbox_ticket,
  nx_growth_wheel_sandbox_spin,
  nx_growth_wheel_sandbox_reward_ledger,
  nx_growth_wheel_sandbox_command,
  nx_user_payout_address_sandbox,
  nx_user_payout_address_sandbox_history,
  nx_user_payout_address_sandbox_otp,
  nx_h8_sandbox_referral_settlement,
  nx_h8_sandbox_referral_ledger,
  nx_g2_acceptance_sandbox_batch,
  nx_g2_acceptance_sandbox_order,
  nx_g2_acceptance_sandbox_ledger,
  nx_g2_acceptance_sandbox_idempotency,
  nx_behavior_sandbox_fact,
  nx_commerce_sandbox_catalog,
  nx_commerce_sandbox_order,
  nx_commerce_sandbox_inventory,
  nx_commerce_sandbox_callback_inbox,
  nx_commerce_sandbox_order_receipt,
  nx_commerce_sandbox_audit,
  nx_commerce_sandbox_trial_claim,
  nx_learning_sandbox_progress,
  nx_learning_sandbox_event,
  nx_learning_sandbox_reward_ledger,
  nx_learning_sandbox_idempotency,
  nx_learning_sandbox_course,
  nx_learning_sandbox_admin_idempotency,
  nx_support_acceptance_sandbox_run,
  nx_support_acceptance_sandbox_ticket,
  nx_support_acceptance_sandbox_ticket_message,
  nx_support_acceptance_sandbox_conversation,
  nx_support_acceptance_sandbox_conversation_message,
  nx_support_acceptance_sandbox_receipt,
  nx_support_acceptance_sandbox_idempotency,
  nx_growth_quest_sandbox;

-- Password mutation receipts contain no submitted passwords or request bodies.
CREATE TABLE IF NOT EXISTS nx_user_password_command (
  user_id BIGINT NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  command_key VARCHAR(128) NOT NULL,
  changed_at DATETIME NOT NULL,
  revoked_count INT NOT NULL,
  PRIMARY KEY (user_id, command_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Login phone-number changes are counted per user; completed rows retain no phone or OTP values.
CREATE TABLE IF NOT EXISTS nx_user_phone_number_change (
  change_no VARCHAR(64) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  old_country_code VARCHAR(8) NULL,
  old_phone VARCHAR(32) NULL,
  new_country_code VARCHAR(8) NULL,
  new_phone VARCHAR(32) NULL,
  old_code_hash CHAR(64) NOT NULL,
  new_code_hash CHAR(64) NOT NULL,
  expires_at DATETIME NOT NULL,
  attempt_count INT NOT NULL DEFAULT 0,
  completed_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_phone_number_change_user_completed (user_id, completed_at),
  KEY idx_phone_number_change_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Personal inbox visibility only. Conversation, message and receipt rows are retained.
CREATE TABLE IF NOT EXISTS nx_app_conversation_dismissal (
  user_id BIGINT NOT NULL,
  conversation_no VARCHAR(40) NOT NULL,
  through_message_id BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (user_id, conversation_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_phone_binding (
  user_id BIGINT NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  run_id VARCHAR(96) NOT NULL DEFAULT '',
  installation_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  execution_installation_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  user_device_id BIGINT NOT NULL,
  hardware_key VARCHAR(64) NOT NULL DEFAULT '',
  changed_at DATETIME(6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 1,
  PRIMARY KEY (user_id,source_environment,run_id),
  KEY idx_phone_binding_device (user_device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_phone_native_session (
  user_id BIGINT NOT NULL,
  session_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  installation_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  nonce VARCHAR(64) NOT NULL,
  payload VARCHAR(1024) NOT NULL,
  challenge_expires_at BIGINT NOT NULL,
  verified_until BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id,session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS nx_phone_installation_key (
  user_id BIGINT NOT NULL,
  installation_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  key_hash CHAR(64) NOT NULL,
  PRIMARY KEY (user_id,installation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_direct_referral_policy (
  policy_version BIGINT NOT NULL PRIMARY KEY,
  effective_at DATETIME(6) NOT NULL,
  purchase_json JSON NOT NULL,
  device_earning_json JSON NOT NULL,
  operation_id VARCHAR(96) NOT NULL,
  reason VARCHAR(200) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_direct_policy_effective (effective_at, policy_version),
  UNIQUE KEY uk_direct_policy_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_direct_referral_settlement (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  settlement_no VARCHAR(64) NOT NULL,
  source_environment VARCHAR(16) NOT NULL,
  run_id VARCHAR(96) NOT NULL DEFAULT '',
  source_type VARCHAR(32) NOT NULL,
  source_ref VARCHAR(96) COLLATE utf8mb4_bin NOT NULL,
  source_user_id BIGINT NOT NULL,
  beneficiary_user_id BIGINT NULL,
  source_user_name VARCHAR(64) NULL,
  source_device_id BIGINT NULL,
  source_occurred_at DATETIME(6) NOT NULL,
  policy_version BIGINT NOT NULL,
  policy_snapshot JSON NOT NULL,
  basis_usdt DECIMAL(24,12) NOT NULL DEFAULT 0,
  nex_usdt_price DECIMAL(24,12) NULL,
  amount_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  amount_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  usdt_event_id BIGINT NULL,
  nex_event_id BIGINT NULL,
  status VARCHAR(32) NOT NULL,
  release_at DATETIME(6) NOT NULL,
  credited_at DATETIME(3) NULL,
  reversal_recorded TINYINT NOT NULL DEFAULT 0,
  refund_ratio DECIMAL(18,12) NOT NULL DEFAULT 0,
  recovered_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  recovered_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  recovery_pending_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
  recovery_pending_nex DECIMAL(18,6) NOT NULL DEFAULT 0,
  reason VARCHAR(200) NOT NULL DEFAULT '',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_direct_source (source_environment,run_id,source_type,source_ref),
  UNIQUE KEY uk_direct_settlement (settlement_no),
  UNIQUE KEY uk_direct_usdt_event (usdt_event_id),
  UNIQUE KEY uk_direct_nex_event (nex_event_id),
  KEY idx_direct_recipient (beneficiary_user_id,source_environment,created_at),
  KEY idx_direct_status (status,release_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE nx_commission_event MODIFY COLUMN order_no VARCHAR(128) NULL;

INSERT IGNORE INTO nx_config_item(config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES('team.direct-referral.policy-version','0','NUMBER','team','ADMIN','直属分成版本锁',1,0);

-- One order owns one immutable generation and all seven budget decisions. No production cutover is seeded.
CREATE TABLE IF NOT EXISTS nx_unilevel_order_settlement (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 source_environment VARCHAR(16) NOT NULL, run_id VARCHAR(96) NOT NULL DEFAULT '',
 order_no VARCHAR(96) COLLATE utf8mb4_bin NOT NULL, source_user_id BIGINT NOT NULL,
 source_occurred_at DATETIME(6) NOT NULL, prepared_at DATETIME(6) NOT NULL,
 settlement_mode VARCHAR(24) NOT NULL, split_enabled TINYINT NOT NULL DEFAULT 0,
 policy_version BIGINT NOT NULL, seven_layer_revision BIGINT NOT NULL,
 policy_snapshot JSON NOT NULL, chain_and_rules JSON NOT NULL,
 allocated_budget_usdt DECIMAL(18,6) NOT NULL DEFAULT 0,
 status VARCHAR(32) NOT NULL, refund_confirmed TINYINT NOT NULL DEFAULT 0,
 reason VARCHAR(200) NOT NULL DEFAULT '',
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_unilevel_order_source (source_environment,run_id,order_no),
 KEY idx_unilevel_order_pending (status,updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_direct_referral_settlement' AND COLUMN_NAME='layer_no')=0,
 'ALTER TABLE nx_direct_referral_settlement ADD COLUMN layer_no INT NOT NULL DEFAULT 1 AFTER source_ref, ADD COLUMN price_locked_at DATETIME(6) NULL AFTER nex_usdt_price', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_direct_referral_settlement' AND INDEX_NAME='uk_direct_source' AND COLUMN_NAME='layer_no')=0,
 'ALTER TABLE nx_direct_referral_settlement DROP INDEX uk_direct_source, ADD UNIQUE KEY uk_direct_source (source_environment,run_id,source_type,source_ref,layer_no)', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
INSERT IGNORE INTO nx_config_item(config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
VALUES('team.seven-layer.revision','0','NUMBER','team','ADMIN','七层配置一致性版本锁',1,0);

CREATE TABLE IF NOT EXISTS nx_unilevel_event_recovery (
 event_id BIGINT NOT NULL PRIMARY KEY, order_no VARCHAR(96) NOT NULL, source_environment VARCHAR(16) NOT NULL,
 run_id VARCHAR(96) NOT NULL DEFAULT '', user_id BIGINT NOT NULL, asset VARCHAR(8) NOT NULL,
 target_amount DECIMAL(18,6) NOT NULL, recovered_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
 pending_amount DECIMAL(18,6) NOT NULL DEFAULT 0, updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 KEY idx_unilevel_recovery_source (source_environment,run_id,order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @seven_asset_columns_added = (SELECT COUNT(*)=0 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_direct_referral_settlement' AND COLUMN_NAME='cancelled_usdt');
SET @sql = IF(@seven_asset_columns_added=1,
 'ALTER TABLE nx_direct_referral_settlement ADD COLUMN credited_usdt_at DATETIME(3) NULL AFTER credited_at, ADD COLUMN credited_nex_at DATETIME(3) NULL AFTER credited_usdt_at, ADD COLUMN cancelled_usdt DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER amount_nex, ADD COLUMN cancelled_nex DECIMAL(18,6) NOT NULL DEFAULT 0 AFTER cancelled_usdt', 'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
UPDATE nx_direct_referral_settlement SET credited_usdt_at=COALESCE(credited_usdt_at,credited_at) WHERE @seven_asset_columns_added=1 AND credited_at IS NOT NULL AND amount_usdt>0;
UPDATE nx_direct_referral_settlement SET credited_nex_at=COALESCE(credited_nex_at,credited_at) WHERE @seven_asset_columns_added=1 AND credited_at IS NOT NULL AND amount_nex>0;
UPDATE nx_direct_referral_settlement SET cancelled_usdt=amount_usdt,cancelled_nex=amount_nex WHERE @seven_asset_columns_added=1 AND reversal_recorded=1;
-- Explicitly TEST-only real BGE-M3 inference manifest. No business task, wallet or historical record is changed.
CREATE TABLE IF NOT EXISTS nx_test_cloud_execution (
  task_no VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  executor_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  owner_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  instance_no VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  task_config_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  next_key_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  claim_token CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  input_json TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  input_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  model_tag VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  model_digest VARCHAR(71) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  proof_nonce CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  result_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  result_artifact MEDIUMBLOB NULL,
  complete_key_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  complete_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  created_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_test_cloud_next (executor_id,next_key_hash),
  KEY idx_test_cloud_binding (owner_id,device_id),
  CONSTRAINT ck_test_cloud_input CHECK (JSON_VALID(input_json)),
  CONSTRAINT ck_test_cloud_result CHECK ((result_hash IS NULL AND result_artifact IS NULL AND complete_key_hash IS NULL AND complete_body_hash IS NULL)
    OR (result_hash IS NOT NULL AND result_artifact IS NOT NULL AND OCTET_LENGTH(result_artifact)=12288 AND complete_key_hash IS NOT NULL AND complete_body_hash IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- Non-secret immutable TEST executor routing. Register only while claiming a paid live instance.
CREATE TABLE IF NOT EXISTS nx_test_cloud_binding (
  executor_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  instance_no VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  task_config_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  model_tag VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  model_digest VARCHAR(71) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  created_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_test_cloud_fleet_device(device_id),
  UNIQUE KEY uk_test_cloud_fleet_instance(instance_no),
  KEY idx_test_cloud_fleet_owner(owner_id,device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Empty by default. Reviewed TEST identities only; this grants a date exception, never execution or payment proof.
CREATE TABLE IF NOT EXISTS nx_test_cloud_legacy_admission (
  device_id BIGINT NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  instance_no VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_order_no VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_channel VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  old_task_no VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  task_config_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  deployment_scope VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'TEST',
  enabled TINYINT NOT NULL DEFAULT 0,
  reason VARCHAR(512) NOT NULL,
  evidence_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  reviewed_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_test_cloud_legacy_instance(instance_no),
  UNIQUE KEY uk_test_cloud_legacy_task(old_task_no),
  CONSTRAINT ck_test_cloud_legacy_scope CHECK (deployment_scope='TEST'),
  CONSTRAINT ck_test_cloud_legacy_channel CHECK (source_channel IN ('ORDER','TRADE_IN')),
  CONSTRAINT ck_test_cloud_legacy_review CHECK (enabled IN (0,1) AND CHAR_LENGTH(reason)>0
    AND evidence_sha256 REGEXP '^[a-f0-9]{64}$')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- 2026-11-02 simulated task configuration and runtime; no policy values are seeded.
CREATE TABLE IF NOT EXISTS nx_sim_task_type_version (
  task_type_id VARCHAR(64) NOT NULL,
  version BIGINT NOT NULL,
  effective_at DATETIME(6) NOT NULL,
  name VARCHAR(128) NOT NULL,
  task_class VARCHAR(8) NOT NULL,
  duration_seconds INT NOT NULL,
  base_reward DECIMAL(18,6) NOT NULL,
  asset VARCHAR(8) NOT NULL,
  enabled TINYINT NOT NULL,
  PRIMARY KEY(task_type_id,version),
  KEY idx_sim_task_type_effective(task_type_id,effective_at,version),
  CHECK(duration_seconds BETWEEN 60 AND 86400 AND MOD(duration_seconds,60)=0),
  CHECK(base_reward>=0), CONSTRAINT chk_sim_task_type_asset CHECK(asset IN ('USDT','NEX','UVT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_sim_product_task_policy_version (
  monthly_target_usdt DECIMAL(12,2) NULL,
  monthly_target_band_pct DECIMAL(4,1) NULL,
  product_key VARCHAR(64) NOT NULL,
  version BIGINT NOT NULL,
  effective_at DATETIME(6) NOT NULL,
  allowed_task_type_ids JSON NOT NULL,
  allowed_task_classes JSON NULL,
  PRIMARY KEY(product_key,version),
  KEY idx_sim_product_policy_effective(product_key,effective_at,version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_sim_e3_version (
  version BIGINT NOT NULL PRIMARY KEY,
  effective_at DATETIME(6) NOT NULL,
  config_json JSON NOT NULL,
  KEY idx_sim_e3_effective(effective_at,version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- New simulated runtime only. Existing model tasks and receipts retain their original evidence.
CREATE TABLE IF NOT EXISTS nx_simulated_device_runtime (
  user_device_id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT NOT NULL,
  instance_no VARCHAR(96) NOT NULL,
  product_code VARCHAR(64) NOT NULL,
  phone TINYINT NOT NULL,
  generation BIGINT NOT NULL,
  interval_started_at DATETIME(6) NOT NULL,
  phone_valid_until DATETIME(6) NULL,
  stop_at DATETIME(6) NULL,
  stop_after_current TINYINT NOT NULL DEFAULT 0,
  finish_after_at DATETIME(6) NULL,
  next_start_at DATETIME(6) NOT NULL,
  current_task_no VARCHAR(64) NULL,
  next_action_at DATETIME(6) NULL,
  state VARCHAR(32) NOT NULL,
  last_error VARCHAR(128) NULL,
  UNIQUE KEY uk_simulated_current_task(current_task_no),
  KEY idx_simulated_due(next_action_at,user_device_id),
  KEY idx_simulated_runtime_user(user_id,user_device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_simulated_task (
  target_cycle_start DATETIME(6) NULL,
  target_snapshot_json JSON NULL,
  task_no VARCHAR(64) NOT NULL PRIMARY KEY,
  receipt_no VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NOT NULL,
  instance_no VARCHAR(96) NOT NULL,
  generation BIGINT NOT NULL,
  product_id BIGINT NULL,
  product_code VARCHAR(64) NOT NULL,
  product_tier VARCHAR(64) NULL,
  device_name VARCHAR(128) NOT NULL,
  device_type VARCHAR(64) NOT NULL,
  gpu_model VARCHAR(128) NULL,
  vram_total_gb INT NULL,
  task_type_id VARCHAR(64) NOT NULL,
  task_type_version BIGINT NOT NULL,
  product_policy_version BIGINT NOT NULL,
  e3_version BIGINT NOT NULL,
  task_name VARCHAR(128) NOT NULL,
  task_class VARCHAR(64) NOT NULL,
  duration_seconds INT NOT NULL,
  asset VARCHAR(8) NOT NULL,
  base_reward DECIMAL(18,6) NOT NULL,
  reward_amount DECIMAL(18,6) NOT NULL,
  e3_multiplier DECIMAL(18,8) NOT NULL,
  cloud_daily_nex DECIMAL(18,6) NOT NULL,
  wallet_id BIGINT NOT NULL,
  wallet_incarnation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  started_at DATETIME(6) NOT NULL,
  due_at DATETIME(6) NOT NULL,
  status VARCHAR(16) NOT NULL,
  completed_at DATETIME(6) NULL,
  posted_at DATETIME(6) NULL,
  cancel_reason VARCHAR(128) NULL,
  UNIQUE KEY uk_simulated_receipt(receipt_no),
  KEY idx_simulated_task_user(user_id,started_at,task_no),
  KEY idx_simulated_task_device(user_device_id,generation,started_at),
  KEY idx_simulated_task_recent(user_id,user_device_id,status,completed_at DESC,task_no DESC),
  CONSTRAINT chk_simulated_duration CHECK(duration_seconds BETWEEN 60 AND 86400),
  CONSTRAINT chk_simulated_asset CHECK(asset IN ('USDT','UVT')),
  CONSTRAINT chk_simulated_reward CHECK(base_reward>=0 AND reward_amount>=0),
  CONSTRAINT chk_simulated_status CHECK(status IN ('RUNNING','COMPLETED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS nx_sim_device_target_cycle (
  user_device_id BIGINT NOT NULL,
  cycle_start DATETIME(6) NOT NULL,
  cycle_end DATETIME(6) NOT NULL,
  cycle_index INT NOT NULL,
  user_id BIGINT NOT NULL,
  instance_no VARCHAR(96) NOT NULL,
  algorithm VARCHAR(32) NOT NULL,
  u DECIMAL(30,24) NOT NULL,
  weights_json JSON NOT NULL,
  p DECIMAL(50,24) NOT NULL DEFAULT 0,
  lo DECIMAL(50,24) NOT NULL DEFAULT 0,
  hi DECIMAL(50,24) NOT NULL DEFAULT 0,
  allocated_usdt DECIMAL(24,6) NOT NULL DEFAULT 0,
  credited_usdt DECIMAL(24,6) NOT NULL DEFAULT 0,
  first_product_version BIGINT NOT NULL,
  first_e3_version BIGINT NOT NULL,
  first_monthly_target_usdt DECIMAL(12,2) NOT NULL,
  first_monthly_target_band_pct DECIMAL(4,1) NOT NULL,
  first_capacity_pct DECIMAL(18,6) NOT NULL,
  config_changed TINYINT NOT NULL DEFAULT 0,
  PRIMARY KEY(user_device_id,cycle_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Append-only histories invalidate all instances atomically with the publication transaction.
CREATE TABLE IF NOT EXISTS nx_sim_policy_epoch (
  id TINYINT NOT NULL PRIMARY KEY,
  epoch BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
INSERT IGNORE INTO nx_sim_policy_epoch(id,epoch) VALUES(1,0);
DROP TRIGGER IF EXISTS nx_sim_policy_type_epoch_ai;
DROP TRIGGER IF EXISTS nx_sim_policy_product_epoch_ai;
DROP TRIGGER IF EXISTS nx_sim_policy_e3_epoch_ai;
DELIMITER $$
CREATE TRIGGER nx_sim_policy_type_epoch_ai AFTER INSERT ON nx_sim_task_type_version FOR EACH ROW
BEGIN
  UPDATE nx_sim_policy_epoch SET epoch=epoch+1 WHERE id=1;
END$$
CREATE TRIGGER nx_sim_policy_product_epoch_ai AFTER INSERT ON nx_sim_product_task_policy_version FOR EACH ROW
BEGIN
  UPDATE nx_sim_policy_epoch SET epoch=epoch+1 WHERE id=1;
END$$
CREATE TRIGGER nx_sim_policy_e3_epoch_ai AFTER INSERT ON nx_sim_e3_version FOR EACH ROW
BEGIN
  UPDATE nx_sim_policy_epoch SET epoch=epoch+1 WHERE id=1;
END$$
DELIMITER ;

-- Task pool schema and one-time cutover (same migration as startup/fresh post).
-- PLAN-v3.1: stop application, migrate once, then start new code.
-- Versions remain append-only; pool labels never touch epoch or wallet triggers.
CREATE TABLE IF NOT EXISTS nx_sim_task_pool (
  code VARCHAR(32) NOT NULL PRIMARY KEY,
  kind VARCHAR(8) NOT NULL,
  level INT NULL,
  name VARCHAR(128) NOT NULL,
  sort_order INT NOT NULL,
  CHECK(kind IN ('DEVICE','PHONE')),
  UNIQUE KEY uk_sim_pool_level(level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS nx_sim_task_pool_cutover (
  id TINYINT NOT NULL PRIMARY KEY,
  effective_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
SET @pool_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='nx_sim_task_type_version' AND column_name='pool_code'), 'SELECT 1',
  'ALTER TABLE nx_sim_task_type_version ADD COLUMN pool_code VARCHAR(32) NULL');
PREPARE pool_stmt FROM @pool_ddl;
EXECUTE pool_stmt;
DEALLOCATE PREPARE pool_stmt;
SET @pool_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='nx_sim_product_task_policy_version' AND column_name='allowed_pool_codes'), 'SELECT 1',
  'ALTER TABLE nx_sim_product_task_policy_version ADD COLUMN allowed_pool_codes JSON NULL');
PREPARE pool_stmt FROM @pool_ddl;
EXECUTE pool_stmt;
DEALLOCATE PREPARE pool_stmt;
SET @pool_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='nx_admin_device_sku' AND column_name='allowed_pool_codes_json'), 'SELECT 1',
  'ALTER TABLE nx_admin_device_sku ADD COLUMN allowed_pool_codes_json JSON NULL');
PREPARE pool_stmt FROM @pool_ddl;
EXECUTE pool_stmt;
DEALLOCATE PREPARE pool_stmt;
SET @pool_ddl = IF(EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
  AND table_name='nx_simulated_device_runtime' AND index_name='idx_sim_runtime_product_state'), 'SELECT 1',
  'ALTER TABLE nx_simulated_device_runtime ADD KEY idx_sim_runtime_product_state(product_code,state)');
PREPARE pool_stmt FROM @pool_ddl;
EXECUTE pool_stmt;
DEALLOCATE PREPARE pool_stmt;

DROP PROCEDURE IF EXISTS cutover_sim_task_pools;
DELIMITER $$
CREATE PROCEDURE cutover_sim_task_pools()
BEGIN
  DECLARE cutover_at DATETIME(6);
  IF NOT EXISTS(SELECT 1 FROM nx_sim_task_pool_cutover WHERE id=1) THEN
    SET cutover_at=CONVERT_TZ(UTC_TIMESTAMP(6),'+00:00','+08:00');
    START TRANSACTION;
    INSERT INTO nx_sim_task_pool_cutover VALUES(1,cutover_at);
    INSERT INTO nx_sim_task_pool(code,kind,level,name,sort_order) VALUES
      ('L1','DEVICE',1,'初级',10),('L2','DEVICE',2,'中级',20),
      ('L3','DEVICE',3,'高级',30),('L4','DEVICE',4,'旗舰',40),('PHONE','PHONE',NULL,'手机任务池',0);

    -- Resolve the phone's published concrete candidates BEFORE appending any version.
    CREATE TEMPORARY TABLE sim_pool_phone_candidates AS
    SELECT t.* FROM (
      SELECT v.*, ROW_NUMBER() OVER(PARTITION BY task_type_id ORDER BY effective_at DESC,version DESC) rn
      FROM nx_sim_task_type_version v WHERE effective_at<=cutover_at
    ) t JOIN (
      SELECT * FROM nx_sim_product_task_policy_version WHERE product_key='phone' AND effective_at<=cutover_at
      ORDER BY effective_at DESC,version DESC LIMIT 1
    ) p ON IF(p.allowed_task_classes IS NULL,
      JSON_CONTAINS(p.allowed_task_type_ids,JSON_QUOTE(t.task_type_id)),
      JSON_CONTAINS(p.allowed_task_classes,JSON_QUOTE(t.task_class)))
    WHERE t.rn=1;
    INSERT INTO nx_sim_task_type_version(task_type_id,version,effective_at,name,task_class,duration_seconds,base_reward,asset,enabled,pool_code)
      SELECT t.task_type_id,(SELECT MAX(v.version)+1 FROM nx_sim_task_type_version v WHERE v.task_type_id=t.task_type_id),
        cutover_at,t.name,t.task_class,t.duration_seconds,t.base_reward,t.asset,t.enabled,'PHONE'
      FROM sim_pool_phone_candidates t ORDER BY t.task_type_id;
    DROP TEMPORARY TABLE sim_pool_phone_candidates;

    -- All published non-phone keys, including delisted/deleted keys, retain their published T/b.
    CREATE TEMPORARY TABLE sim_pool_published AS
      SELECT p.*, (SELECT MAX(n.version) FROM nx_sim_product_task_policy_version n WHERE n.product_key=p.product_key) max_version
      FROM (SELECT v.*,ROW_NUMBER() OVER(PARTITION BY product_key ORDER BY effective_at DESC,version DESC) rn
        FROM nx_sim_product_task_policy_version v WHERE effective_at<=cutover_at) p WHERE p.rn=1;
    INSERT INTO nx_sim_product_task_policy_version(product_key,version,effective_at,allowed_task_type_ids,allowed_task_classes,
      allowed_pool_codes,monthly_target_usdt,monthly_target_band_pct)
      SELECT product_key,max_version+1,cutover_at,JSON_ARRAY(),NULL,
        IF(product_key='phone',JSON_ARRAY('PHONE'),JSON_ARRAY()),monthly_target_usdt,monthly_target_band_pct
      FROM sim_pool_published ORDER BY product_key;
    IF NOT EXISTS(SELECT 1 FROM sim_pool_published WHERE product_key='phone') THEN
      INSERT INTO nx_sim_product_task_policy_version(product_key,version,effective_at,allowed_task_type_ids,allowed_pool_codes)
        VALUES('phone',1,cutover_at,JSON_ARRAY(),JSON_ARRAY('PHONE'));
    END IF;
    DROP TEMPORARY TABLE sim_pool_published;
    -- Drafts get no published history. The old columns are no longer writable by the application.
    UPDATE nx_admin_device_sku SET allowed_task_type_ids_json=NULL,allowed_task_classes_json=NULL,allowed_pool_codes_json=JSON_ARRAY();

    -- Only old task/scope tickets; datacenter retirement is owned by the separate migration.
    CREATE TEMPORARY TABLE sim_pool_old_tickets AS
      SELECT operation_id FROM nx_audit_operation_ticket WHERE status='pending' AND is_deleted=0
        AND JSON_VALID(command_json)
        AND JSON_UNQUOTE(JSON_EXTRACT(command_json,'$.domain'))='E'
        AND JSON_UNQUOTE(JSON_EXTRACT(command_json,'$.op')) IN
          ('e1_sku_create','e1_sku_update','e1_sku_status','e1_phone_task_policy','e2_task_create','e2_task_update','e2_task_status');
    UPDATE nx_audit_operation_ticket t JOIN sim_pool_old_tickets o ON o.operation_id=t.operation_id
      SET t.status='rejected',t.decision_reason='TASK_POOL_FORMAT_RETIRED',t.decided_at=cutover_at;
    DELETE l FROM nx_audit_object_lock l JOIN sim_pool_old_tickets o ON o.operation_id=l.ticket_id;
    DROP TEMPORARY TABLE sim_pool_old_tickets;
    COMMIT;
  END IF;
END$$
DELIMITER ;
CALL cutover_sim_task_pools();
DROP PROCEDURE cutover_sim_task_pools;
