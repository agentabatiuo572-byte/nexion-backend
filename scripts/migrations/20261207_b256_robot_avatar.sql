SET @b256_avatar_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
         WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='avatar_changed_at'),
  'SELECT 1',
  'ALTER TABLE nx_robot_account ADD COLUMN avatar_changed_at DATETIME(6) NULL'
);
PREPARE b256_avatar_stmt FROM @b256_avatar_ddl;
EXECUTE b256_avatar_stmt;
DEALLOCATE PREPARE b256_avatar_stmt;
