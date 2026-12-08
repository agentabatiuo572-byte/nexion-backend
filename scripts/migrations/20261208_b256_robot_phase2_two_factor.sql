SET @b256_robot_2fa_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_robot_account' AND COLUMN_NAME='two_factor_enabled'),
  'SELECT 1',
  'ALTER TABLE nx_robot_account ADD COLUMN two_factor_enabled BOOLEAN NOT NULL DEFAULT FALSE'
);
PREPARE b256_robot_2fa_stmt FROM @b256_robot_2fa_ddl;
EXECUTE b256_robot_2fa_stmt;
DEALLOCATE PREPARE b256_robot_2fa_stmt;
