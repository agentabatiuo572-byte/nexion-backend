SET @b256_robot_otp_limits_ddl=IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='nx_robot_otp_challenge' AND COLUMN_NAME='issued_at'
), 'SELECT 1', 'ALTER TABLE nx_robot_otp_challenge
  ADD COLUMN issued_at DATETIME(6) NULL,
  ADD KEY idx_robot_otp_issued(user_id,issued_at)');
PREPARE b256_robot_otp_limits_stmt FROM @b256_robot_otp_limits_ddl;
EXECUTE b256_robot_otp_limits_stmt;
DEALLOCATE PREPARE b256_robot_otp_limits_stmt;
