CREATE TABLE IF NOT EXISTS nx_d2_late_conflict_review (
  withdrawal_no VARCHAR(96) NOT NULL,
  conflict_ref VARCHAR(128) NOT NULL,
  conclusion VARCHAR(24) NOT NULL,
  reason VARCHAR(255) NOT NULL,
  operator VARCHAR(128) NOT NULL,
  rechecked_at DATETIME NOT NULL,
  recheck_audit_id BIGINT NOT NULL,
  reviewed_at DATETIME NOT NULL,
  PRIMARY KEY (withdrawal_no, conflict_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
