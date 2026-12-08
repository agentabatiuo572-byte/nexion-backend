CREATE TABLE IF NOT EXISTS nx_robot_notification (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  source_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  kind VARCHAR(64) NOT NULL,
  priority VARCHAR(16) NOT NULL,
  title VARCHAR(255) NOT NULL,
  body TEXT NOT NULL,
  cta_label VARCHAR(128) NULL,
  cta_href VARCHAR(512) NULL,
  created_at DATETIME(6) NOT NULL,
  read_at DATETIME(6) NULL,
  deleted_at DATETIME(6) NULL,
  UNIQUE KEY uk_robot_notification_source (user_id,source_key),
  UNIQUE KEY uk_robot_notification_owner (user_id,id),
  KEY ix_robot_notification_page (user_id,deleted_at,id),
  KEY ix_robot_notification_unread (user_id,deleted_at,read_at,id),
  CONSTRAINT fk_robot_notification_account FOREIGN KEY (user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_robot_notification_action (
  user_id BIGINT NOT NULL,
  notification_id BIGINT NOT NULL,
  action_code VARCHAR(24) NOT NULL,
  command_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  route VARCHAR(512) NOT NULL,
  recorded_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,notification_id,action_code),
  UNIQUE KEY uk_robot_notification_action_key (user_id,command_key),
  CONSTRAINT fk_robot_notification_action_owner FOREIGN KEY (user_id,notification_id)
    REFERENCES nx_robot_notification(user_id,id)
) ENGINE=InnoDB;
