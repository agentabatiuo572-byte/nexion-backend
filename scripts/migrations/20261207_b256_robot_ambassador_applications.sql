SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS nx_robot_ambassador_application (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  rank_code CHAR(2) NOT NULL,
  city VARCHAR(64) NOT NULL,
  event_date DATE NOT NULL,
  budget_usdt DECIMAL(18,6) NOT NULL,
  bucket VARCHAR(8) NOT NULL,
  status VARCHAR(8) NOT NULL DEFAULT 'PENDING',
  idempotency_key VARBINARY(512) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  submitted_at DATETIME(6) NOT NULL,
  decided_at DATETIME(6) NULL,
  decided_by VARCHAR(128) NULL,
  UNIQUE KEY uk_robot_ambassador_command(user_id,idempotency_key),
  KEY idx_robot_ambassador_owner(user_id,status,id),
  KEY idx_robot_ambassador_pending(status,id),
  CONSTRAINT fk_robot_ambassador_user FOREIGN KEY (user_id) REFERENCES nx_robot_account(id),
  CONSTRAINT chk_robot_ambassador_status CHECK (status IN ('PENDING','APPROVED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 AUTO_INCREMENT=900000000000;
