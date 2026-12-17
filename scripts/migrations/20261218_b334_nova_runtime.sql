-- B334. Fresh installations have the Nova tables in schema.sql except for the receipt fence.
-- Existing receipt rows must keep their cursor when this migration is applied again.
CREATE TABLE IF NOT EXISTS nx_nova_business_event_receipt (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  channel_key VARCHAR(64) NOT NULL,
  source_event_id VARCHAR(64) NOT NULL,
  event_name VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL,
  reason VARCHAR(255) NOT NULL DEFAULT '',
  notification_count INT NOT NULL DEFAULT 0,
  fanout_cursor_user_id BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_nova_business_event (channel_key, source_event_id),
  KEY idx_nova_business_event_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @b334_ddl = IF(EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='nx_nova_business_event_receipt' AND column_name='fanout_cursor_user_id'
), 'SELECT 1', 'ALTER TABLE nx_nova_business_event_receipt ADD COLUMN fanout_cursor_user_id BIGINT NOT NULL DEFAULT 0 AFTER notification_count');
PREPARE b334_stmt FROM @b334_ddl;
EXECUTE b334_stmt;
DEALLOCATE PREPARE b334_stmt;
