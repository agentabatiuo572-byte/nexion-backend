SET @b256_support_watermark_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_conversation' AND COLUMN_NAME='clear_through'),
  'SELECT 1',
  'ALTER TABLE nx_robot_conversation ADD COLUMN clear_through BIGINT NULL'
);
PREPARE b256_support_watermark_stmt FROM @b256_support_watermark_ddl;
EXECUTE b256_support_watermark_stmt;
DEALLOCATE PREPARE b256_support_watermark_stmt;

SET @b256_support_watermark_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_conversation' AND COLUMN_NAME='cleared_peer_key'),
  'SELECT 1',
  'ALTER TABLE nx_robot_conversation ADD COLUMN cleared_peer_key VARCHAR(64) NULL'
);
PREPARE b256_support_watermark_stmt FROM @b256_support_watermark_ddl;
EXECUTE b256_support_watermark_stmt;
DEALLOCATE PREPARE b256_support_watermark_stmt;

SET @b256_support_watermark_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_conversation' AND COLUMN_NAME='dismissed_through'),
  'SELECT 1',
  'ALTER TABLE nx_robot_conversation ADD COLUMN dismissed_through BIGINT NULL'
);
PREPARE b256_support_watermark_stmt FROM @b256_support_watermark_ddl;
EXECUTE b256_support_watermark_stmt;
DEALLOCATE PREPARE b256_support_watermark_stmt;
