CREATE TABLE IF NOT EXISTS nx_robot_learning_progress (
  user_id BIGINT NOT NULL,
  course_id VARCHAR(96) NOT NULL,
  course_version VARCHAR(32) NOT NULL,
  progress_pct INT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  last_score INT NOT NULL DEFAULT 0,
  reward_uvt DECIMAL(18,6) NULL,
  completed_at DATETIME(6) NULL,
  reward_bill_no VARCHAR(96) NULL,
  PRIMARY KEY (user_id, course_id, course_version),
  UNIQUE KEY uk_robot_learning_reward_bill (reward_bill_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
