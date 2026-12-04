CREATE TABLE IF NOT EXISTS nx_compute_v2_admin_cancellation (
  task_no VARCHAR(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  generation BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  user_device_id BIGINT NOT NULL,
  instance_no VARCHAR(128) NOT NULL,
  deployment_scope VARCHAR(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  cancelled_at_utc DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
  applied_at_utc DATETIME(6) NULL,
  PRIMARY KEY (task_no,generation),
  KEY idx_compute_v2_admin_cancel_apply (deployment_scope,applied_at_utc,cancelled_at_utc),
  KEY idx_compute_v2_admin_cancel_device (user_device_id,generation)
) ENGINE=InnoDB;
