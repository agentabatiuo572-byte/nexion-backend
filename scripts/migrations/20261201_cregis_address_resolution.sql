CREATE TABLE IF NOT EXISTS nx_cregis_address_resolution_case (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  address_id BIGINT NOT NULL,
  chain_id VARCHAR(16) NOT NULL,
  outcome VARCHAR(24) NOT NULL,
  confirmed_address VARCHAR(64) NULL,
  evidence_reference VARCHAR(255) NOT NULL,
  maker_reason VARCHAR(255) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'MAKER_DONE',
  maker_id BIGINT NOT NULL,
  checker_id BIGINT NULL,
  checker_reason VARCHAR(255) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  checked_at DATETIME NULL,
  KEY idx_cregis_resolution_address (project_id, address_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
