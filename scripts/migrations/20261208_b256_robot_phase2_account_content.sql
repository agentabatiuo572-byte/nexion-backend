SET @b256_phase2_nickname=IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='nickname_changed_at'
), 'SELECT 1', 'ALTER TABLE nx_robot_account ADD COLUMN nickname_changed_at DATETIME(6) NULL');
PREPARE b256_phase2_stmt FROM @b256_phase2_nickname;
EXECUTE b256_phase2_stmt;
DEALLOCATE PREPARE b256_phase2_stmt;

SET @b256_phase2_nickname_index=IF(EXISTS(
  SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='nx_robot_account' AND INDEX_NAME='idx_robot_nickname'
), 'SELECT 1', 'ALTER TABLE nx_robot_account ADD KEY idx_robot_nickname(nickname)');
PREPARE b256_phase2_stmt FROM @b256_phase2_nickname_index;
EXECUTE b256_phase2_stmt;
DEALLOCATE PREPARE b256_phase2_stmt;

SET @b256_f3_time_exists = (
  SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'nx_robot_pool_period' AND column_name = 'settled_at'
);
SET @b256_f3_ddl = IF(@b256_f3_time_exists = 0,
  'ALTER TABLE nx_robot_pool_period ADD COLUMN settled_at DATETIME(6) NULL', 'SELECT 1');
PREPARE b256_f3_statement FROM @b256_f3_ddl;
EXECUTE b256_f3_statement;
DEALLOCATE PREPARE b256_f3_statement;

-- F3 settlement snapshot boundary. Rows 1 and 2 remain the topology and phone locks.
INSERT IGNORE INTO nx_robot_control(id) VALUES (3);

CREATE TABLE IF NOT EXISTS nx_robot_app_command (
  user_id BIGINT NOT NULL,
  scope VARCHAR(96) COLLATE utf8mb4_0900_bin NOT NULL,
  command_key VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL,
  request_hash BINARY(32) NOT NULL,
  result_status VARCHAR(24) NOT NULL,
  operation_code VARCHAR(32) NULL,
  target_reference VARCHAR(128) NULL,
  resource_reference VARCHAR(128) NULL,
  result_json JSON NULL,
  error_json JSON NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  replay_until DATETIME(6) NULL,
  expires_at DATETIME(6) NULL,
  PRIMARY KEY(user_id,scope,command_key),
  KEY ix_robot_app_command_lookup(scope,command_key,user_id),
  CONSTRAINT fk_robot_app_command_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_disclosure_ack (
  user_id BIGINT NOT NULL,
  jurisdiction_code VARCHAR(32) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  acknowledged_at DATETIME(6) NOT NULL,
  PRIMARY KEY(user_id,jurisdiction_code,version_label),
  CONSTRAINT fk_robot_disclosure_ack_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_disclosure_read_token (
  token_hash BINARY(32) NOT NULL,
  user_id BIGINT NOT NULL,
  session_id CHAR(36) NOT NULL,
  jurisdiction_code VARCHAR(32) NOT NULL,
  version_label VARCHAR(32) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  consumed_at DATETIME(6) NULL,
  PRIMARY KEY(token_hash),
  UNIQUE KEY uk_robot_disclosure_session(user_id,session_id,jurisdiction_code,version_label),
  KEY idx_robot_disclosure_token_expiry(user_id,expires_at,consumed_at),
  CONSTRAINT fk_robot_disclosure_token_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_legal_terms_ack (
  user_id BIGINT NOT NULL,
  locale VARCHAR(16) NOT NULL,
  jurisdiction VARCHAR(32) NOT NULL,
  version_label VARCHAR(64) NOT NULL,
  idempotency_key VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL,
  acknowledged_at DATETIME(6) NOT NULL,
  PRIMARY KEY(user_id,locale,jurisdiction,version_label),
  UNIQUE KEY uk_robot_legal_terms_command(user_id,idempotency_key),
  KEY idx_robot_legal_terms_version(user_id,jurisdiction,version_label,acknowledged_at),
  CONSTRAINT fk_robot_legal_terms_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_product_subscription (
  user_id BIGINT NOT NULL,
  product_no VARCHAR(96) NOT NULL,
  product_id BIGINT NOT NULL,
  release_state VARCHAR(96) NOT NULL,
  release_phase_id VARCHAR(64) NULL,
  revision VARCHAR(64) NOT NULL,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY(user_id,product_no),
  CONSTRAINT fk_robot_product_subscription_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
