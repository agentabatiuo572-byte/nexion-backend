CREATE TABLE IF NOT EXISTS nx_robot_streak (
  user_id BIGINT PRIMARY KEY,
  current_streak INT UNSIGNED NOT NULL DEFAULT 0,
  longest_streak INT UNSIGNED NOT NULL DEFAULT 0,
  streak_savers INT UNSIGNED NOT NULL DEFAULT 0,
  effective_last_checkin_day DATE NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  CONSTRAINT fk_robot_streak_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_checkin (
  user_id BIGINT NOT NULL,
  business_day DATE NOT NULL,
  mission_id BIGINT NOT NULL,
  streak_days INT UNSIGNED NOT NULL,
  base_uvt INT UNSIGNED NOT NULL,
  lucky_multiplier DECIMAL(12,4) NOT NULL,
  streak_bonus_uvt INT UNSIGNED NOT NULL,
  power_up_multiplier DECIMAL(12,4) NOT NULL,
  reward_uvt DECIMAL(24,8) NOT NULL,
  checked_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,business_day),
  CONSTRAINT fk_robot_checkin_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_streak_power_up (
  user_id BIGINT NOT NULL,
  power_up_code VARCHAR(64) NOT NULL,
  power_up_id BIGINT NOT NULL,
  status VARCHAR(12) NOT NULL,
  activated_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NULL,
  PRIMARY KEY (user_id,power_up_code),
  CONSTRAINT fk_robot_power_up_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_achievement (
  user_id BIGINT NOT NULL,
  achievement_code VARCHAR(64) NOT NULL,
  unlocked_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,achievement_code),
  CONSTRAINT fk_robot_achievement_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_milestone (
  user_id BIGINT NOT NULL,
  kind VARCHAR(8) NOT NULL,
  milestone_key VARCHAR(64) NOT NULL,
  definition_id VARCHAR(64) NOT NULL,
  reward_type VARCHAR(12) NOT NULL,
  reward_amount DECIMAL(24,8) NOT NULL,
  threshold_usdt DECIMAL(24,8) NULL,
  lifetime_usdt_at_award DECIMAL(24,8) NULL,
  badge_code VARCHAR(64) NULL,
  earned_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,kind,milestone_key),
  CONSTRAINT fk_robot_milestone_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_spin_ticket (
  ticket_id VARCHAR(64) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  source_type VARCHAR(32) NOT NULL,
  source_id VARCHAR(96) NOT NULL,
  issue_index INT UNSIGNED NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  used_at DATETIME(6) NULL,
  UNIQUE KEY uk_robot_spin_ticket_grant (user_id,source_type,source_id,issue_index),
  KEY ix_robot_spin_ticket_available (user_id,used_at,created_at,ticket_id),
  CONSTRAINT fk_robot_spin_ticket_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;
