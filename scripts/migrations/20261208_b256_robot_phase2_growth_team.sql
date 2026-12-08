CREATE TABLE IF NOT EXISTS nx_robot_earning_goal (
  id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  target_usdt DECIMAL(24,6) NOT NULL,
  deadline_at DATETIME(6) NOT NULL,
  achieved BOOLEAN NOT NULL DEFAULT FALSE,
  achieved_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  deleted_at DATETIME(6) NULL,
  PRIMARY KEY(id),
  KEY idx_robot_goal_list(user_id,deleted_at,achieved,deadline_at,id),
  CONSTRAINT fk_robot_goal_user FOREIGN KEY(user_id) REFERENCES nx_robot_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @b256_l1_columns = CONCAT_WS(', ',
  IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='nx_robot_sale_upline' AND column_name='direct_policy_version'),NULL,
       'ADD COLUMN direct_policy_version BIGINT NULL'),
  IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='nx_robot_sale_upline' AND column_name='direct_basis_usdt'),NULL,
       'ADD COLUMN direct_basis_usdt DECIMAL(24,8) NULL'),
  IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='nx_robot_sale_upline' AND column_name='direct_nex_usdt_price'),NULL,
       'ADD COLUMN direct_nex_usdt_price DECIMAL(24,12) NULL'),
  IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='nx_robot_sale_upline' AND column_name='direct_price_locked_at'),NULL,
       'ADD COLUMN direct_price_locked_at DATETIME(6) NULL'),
  IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='nx_robot_sale_upline' AND column_name='direct_source_occurred_at'),NULL,
       'ADD COLUMN direct_source_occurred_at DATETIME(6) NULL')
);
SET @b256_l1_ddl=IF(@b256_l1_columns='', 'SELECT 1',
  CONCAT('ALTER TABLE nx_robot_sale_upline ', @b256_l1_columns));
PREPARE b256_l1_stmt FROM @b256_l1_ddl;
EXECUTE b256_l1_stmt;
DEALLOCATE PREPARE b256_l1_stmt;
