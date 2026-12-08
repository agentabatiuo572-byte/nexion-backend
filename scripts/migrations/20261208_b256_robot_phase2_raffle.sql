CREATE TABLE IF NOT EXISTS nx_robot_raffle_run (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  draw_id VARCHAR(64) NOT NULL,
  opened_at DATETIME(6) NOT NULL,
  publication_revision BIGINT NOT NULL,
  draw_at DATETIME(6) NOT NULL,
  publication JSON NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  UNIQUE KEY uk_robot_raffle_publication(draw_id,opened_at),
  KEY idx_robot_raffle_due(status,draw_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_raffle_ticket (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  source_ref VARCHAR(192) NOT NULL,
  order_no VARCHAR(96) NOT NULL,
  quantity BIGINT NOT NULL,
  spent BIGINT NOT NULL DEFAULT 0,
  UNIQUE KEY uk_robot_raffle_ticket_source(user_id,source_ref),
  KEY idx_robot_raffle_ticket_user(user_id,id),
  KEY idx_robot_raffle_ticket_order(order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_raffle_entry (
  run_id BIGINT NOT NULL,
  ticket_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  quantity BIGINT NOT NULL,
  PRIMARY KEY (run_id,ticket_id),
  KEY idx_robot_raffle_entry_owner(user_id,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_raffle_result (
  run_id BIGINT NOT NULL,
  prize_id VARCHAR(64) NOT NULL,
  award_index INT NOT NULL,
  user_id BIGINT NOT NULL,
  ticket_id BIGINT NOT NULL,
  receipt JSON NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  PRIMARY KEY (run_id,prize_id,award_index),
  KEY idx_robot_raffle_reward_owner(user_id,run_id),
  KEY idx_robot_raffle_reward_status(status,run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
