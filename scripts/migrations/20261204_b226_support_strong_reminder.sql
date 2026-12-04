SET @b226_alter = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_support_human_message' AND COLUMN_NAME = 'strong_reminder'
), 'SELECT 1', 'ALTER TABLE nx_support_human_message ADD COLUMN strong_reminder TINYINT(1) NOT NULL DEFAULT 0, ADD KEY ix_support_strong_reminder_customer (customer_id, strong_reminder, message_id)');
PREPARE b226_alter_stmt FROM @b226_alter;
EXECUTE b226_alter_stmt;
DEALLOCATE PREPARE b226_alter_stmt;

CREATE TABLE IF NOT EXISTS nx_support_strong_reminder_view (
  customer_id BIGINT NOT NULL PRIMARY KEY,
  last_seen_message_id BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
