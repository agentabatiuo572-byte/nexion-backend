-- Match the E5/E6 200-code-point pause reason limit without rewriting old reasons.
SET @b237_pause_reason_ddl = COALESCE((
  SELECT IF(CHARACTER_MAXIMUM_LENGTH >= 255, 'SELECT 1',
    CONCAT('ALTER TABLE nx_user_device_runtime MODIFY COLUMN ops_pause_reason VARCHAR(255) CHARACTER SET ',
           CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME, ' NULL DEFAULT NULL'))
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'nx_user_device_runtime'
    AND COLUMN_NAME = 'ops_pause_reason'
    AND DATA_TYPE = 'varchar'
    AND CHARACTER_SET_NAME = 'utf8mb4'
    AND IS_NULLABLE = 'YES'
    AND COLUMN_DEFAULT IS NULL
), 'CALL b237_ops_pause_reason_shape_invalid()');
PREPARE b237_pause_reason_stmt FROM @b237_pause_reason_ddl;
EXECUTE b237_pause_reason_stmt;
DEALLOCATE PREPARE b237_pause_reason_stmt;
