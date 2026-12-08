CREATE TABLE IF NOT EXISTS nx_robot_event_participation (
  user_id BIGINT NOT NULL,
  event_code VARCHAR(64) NOT NULL,
  joined_at DATETIME(6) NOT NULL,
  region_name VARCHAR(96) NULL,
  reward_type VARCHAR(32) NULL,
  reward_amount DECIMAL(24,8) NULL,
  badge_code VARCHAR(64) NULL,
  PRIMARY KEY (user_id,event_code),
  KEY idx_robot_event_members(event_code,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_event_claim (
  user_id BIGINT NOT NULL,
  event_code VARCHAR(64) NOT NULL,
  claim_key VARCHAR(96) NOT NULL,
  status VARCHAR(16) NOT NULL,
  reward_json JSON NOT NULL,
  spent_uvt DECIMAL(24,8) NOT NULL DEFAULT 0,
  spent_usdt DECIMAL(24,8) NOT NULL DEFAULT 0,
  spent_devices INT NOT NULL DEFAULT 0,
  spent_tickets BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id,event_code,claim_key),
  KEY idx_robot_event_budget(event_code,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_event_close (
  event_code VARCHAR(64) PRIMARY KEY,
  rule_revision BIGINT NOT NULL,
  cutoff_at DATETIME(6) NOT NULL,
  rules_json JSON NOT NULL,
  settled_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_event_region_result (
  event_code VARCHAR(64) NOT NULL,
  user_id BIGINT NOT NULL,
  region_name VARCHAR(96) NOT NULL,
  volume_usdt DECIMAL(24,8) NOT NULL,
  reward_usdt DECIMAL(24,8) NOT NULL,
  status VARCHAR(12) NOT NULL DEFAULT 'READY',
  PRIMARY KEY (event_code,user_id),
  KEY idx_robot_event_region_payment(status,event_code,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_event_reminder (
  user_id BIGINT NOT NULL,
  event_code VARCHAR(64) NOT NULL,
  notified_at DATETIME(6) NULL,
  PRIMARY KEY (user_id,event_code),
  KEY idx_robot_event_reminders(event_code,notified_at,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
