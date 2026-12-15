-- B294. Times use the same storage wall clock as nx_user_device.
-- The compatibility release of PC must precede enabling gift_code in each environment.
CREATE TABLE IF NOT EXISTS nx_gift_code_batch (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  batch_no VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  maker_id BIGINT NOT NULL,
  request_hash BINARY(32) NOT NULL,
  payload_hash BINARY(32) NOT NULL,
  proposal_no VARCHAR(96) NULL,
  checker_id BIGINT NULL,
  state VARCHAR(24) NOT NULL,
  version BIGINT NOT NULL DEFAULT 1,
  total BIGINT NOT NULL,
  generated_count BIGINT NOT NULL DEFAULT 0,
  per_user BIGINT NULL,
  valid_days INT NOT NULL,
  amount_usdt DECIMAL(18,6) NULL,
  amount_uvt DECIMAL(18,6) NULL,
  tickets INT NULL,
  product_no VARCHAR(64) NULL,
  product_name VARCHAR(255) NULL,
  trial_days INT NULL,
  submitted_value JSON NOT NULL,
  checked_value JSON NULL,
  check_result VARCHAR(64) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  approved_at DATETIME(6) NULL,
  starts_at DATETIME(6) NULL,
  ends_at DATETIME(6) NULL,
  voided_at DATETIME(6) NULL,
  UNIQUE KEY uk_b294_batch (batch_no),
  UNIQUE KEY uk_b294_request (maker_id,request_hash),
  UNIQUE KEY uk_b294_proposal (proposal_no),
  KEY idx_b294_queue (state,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_gift_code (
  batch_id BIGINT NOT NULL,
  serial_no BIGINT NOT NULL,
  code_hash BINARY(32) NOT NULL,
  encrypted_code VARCHAR(256) CHARACTER SET ascii NOT NULL,
  masked_code CHAR(24) CHARACTER SET ascii NOT NULL,
  voided_at DATETIME(6) NULL,
  claim_no VARCHAR(48) NULL,
  PRIMARY KEY (batch_id,serial_no),
  UNIQUE KEY uk_b294_digest (code_hash),
  UNIQUE KEY uk_b294_claim (claim_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_gift_code_claim (
  claim_no VARCHAR(48) PRIMARY KEY,
  user_id BIGINT NOT NULL,
  batch_id BIGINT NOT NULL,
  serial_no BIGINT NOT NULL,
  claimed_at DATETIME(6) NOT NULL,
  usdt_status VARCHAR(24) NULL,
  device_id BIGINT NULL,
  daily_uvt DECIMAL(18,6) NULL,
  trial_ends_at DATETIME(6) NULL,
  ended_at DATETIME(6) NULL,
  end_reason VARCHAR(24) NULL,
  reminded_at DATETIME(6) NULL,
  UNIQUE KEY uk_b294_code (batch_id,serial_no),
  UNIQUE KEY uk_b294_device (device_id),
  KEY idx_b294_account (user_id,claimed_at,claim_no),
  KEY idx_b294_limit (user_id,batch_id),
  KEY idx_b294_expire (ended_at,trial_ends_at),
  KEY idx_b294_batch (batch_id,claimed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- No plaintext, encrypted codes or authentication tokens in request receipts.
CREATE TABLE IF NOT EXISTS nx_gift_code_attempt (
  user_id BIGINT NOT NULL,
  request_hash BINARY(32) NOT NULL,
  attempted_at DATETIME(6) NOT NULL,
  claim_no VARCHAR(48) NULL,
  rejection VARCHAR(64) NULL,
  counts_as_error TINYINT NOT NULL DEFAULT 0,
  locked_until DATETIME(6) NULL,
  PRIMARY KEY (user_id,request_hash),
  KEY idx_b294_attempts (user_id,counts_as_error,attempted_at),
  KEY idx_b294_lock (user_id,locked_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_gift_code_operation (
  admin_id BIGINT NOT NULL,
  request_hash BINARY(32) NOT NULL,
  payload_hash BINARY(32) NOT NULL,
  operation VARCHAR(24) NOT NULL,
  batch_id BIGINT NOT NULL,
  receipt JSON NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (admin_id,request_hash),
  KEY idx_b294_operation (batch_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- H6 API privileges only. High-risk actions must be outside the GROWTH prefix grant
-- and outside the AUDITOR READ grant. Menu changes and J1 activation are separate.
INSERT INTO nx_admin_permission
  (permission_code,permission_name,resource_type,resource_path,perm_type,amplifies,status,is_deleted)
VALUES
  ('growth_h6_gift_read','礼品码普通读取','API','/api/admin/growth/gift-codes','READ',0,1,0),
  ('growth_h6_gift_submit','提交礼品码批次','API','/api/admin/growth/gift-codes/batches','HIGH',1,1,0),
  ('gift_h6_retry','重试礼品码生成','API','/api/admin/growth/gift-codes/batches/*/retry','HIGH',1,1,0),
  ('gift_h6_view','查看礼品码原码','API','/api/admin/growth/gift-codes/batches/*/codes/*/plaintext','HIGH',0,1,0),
  ('gift_h6_copy','复制礼品码原码','API','/api/admin/growth/gift-codes/batches/*/codes/*/plaintext','HIGH',0,1,0),
  ('gift_h6_export','导出礼品码','API','/api/admin/growth/gift-codes/batches/*/exports','HIGH',0,1,0),
  ('gift_h6_void','作废礼品码','API','/api/admin/growth/gift-codes/batches/**/void','HIGH',0,1,0)
ON DUPLICATE KEY UPDATE permission_code=nx_admin_permission.permission_code;

INSERT INTO nx_admin_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM nx_admin_role r
JOIN nx_admin_permission p ON p.permission_code IN
  ('growth_h6_gift_read','growth_h6_gift_submit','gift_h6_retry','gift_h6_view','gift_h6_copy','gift_h6_export','gift_h6_void')
WHERE r.is_deleted=0 AND r.status=1 AND p.is_deleted=0 AND p.status=1
  AND (r.role_code='SUPER_ADMIN'
    OR (r.role_code='GROWTH' AND p.permission_code IN ('growth_h6_gift_read','growth_h6_gift_submit'))
    OR (r.role_code='AUDITOR' AND p.permission_code='growth_h6_gift_read'))
ON DUPLICATE KEY UPDATE role_id=nx_admin_role_permission.role_id;
