-- Old settlement numbers, times and sources remain authoritative for both occupied legs.
SET @b225_alter = IF(EXISTS(
  SELECT 1 FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_referral_reward_settlement' AND COLUMN_NAME='legs'
), 'SELECT 1', 'ALTER TABLE nx_referral_reward_settlement
  ADD COLUMN legs VARCHAR(12) NOT NULL DEFAULT ''LEGACY'',
  ADD COLUMN newcomer_occupied_user_id BIGINT GENERATED ALWAYS AS
    (CASE WHEN legs IN (''LEGACY'',''BOTH'',''NEWCOMER'') THEN invited_user_id END) STORED,
  ADD COLUMN inviter_occupied_user_id BIGINT GENERATED ALWAYS AS
    (CASE WHEN legs IN (''BOTH'',''INVITER'') OR (legs=''LEGACY'' AND inviter_user_id IS NOT NULL) THEN invited_user_id END) STORED,
  DROP INDEX uk_referral_reward_invited,
  ADD UNIQUE KEY uk_h8_reward_newcomer (newcomer_occupied_user_id),
  ADD UNIQUE KEY uk_h8_reward_inviter (inviter_occupied_user_id),
  ADD KEY idx_h8_reward_invited (invited_user_id)');
PREPARE b225_alter_stmt FROM @b225_alter;
EXECUTE b225_alter_stmt;
DEALLOCATE PREPARE b225_alter_stmt;

SET @b225_check = IF(EXISTS(
  SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
   WHERE CONSTRAINT_SCHEMA=DATABASE() AND TABLE_NAME='nx_referral_reward_settlement' AND CONSTRAINT_NAME='chk_h8_reward_legs'
), 'SELECT 1', 'ALTER TABLE nx_referral_reward_settlement ADD CONSTRAINT chk_h8_reward_legs CHECK (legs = ''LEGACY''
  OR (legs = ''NEWCOMER'' AND inviter_user_id IS NULL AND inviter_nex = 0)
  OR (legs = ''BOTH'' AND inviter_user_id IS NOT NULL)
  OR (legs = ''INVITER'' AND inviter_user_id IS NOT NULL AND newcomer_usdt = 0 AND newcomer_nex = 0))');
PREPARE b225_check_stmt FROM @b225_check;
EXECUTE b225_check_stmt;
DEALLOCATE PREPARE b225_check_stmt;

INSERT INTO nx_config_item
    (config_key, config_value, value_type, config_group, visibility, remark, status, is_deleted)
VALUES
    ('K.rewards.welcomeGift.delayHours','0','NUMBER','GROWTH_REFERRAL','ADMIN','H8 newcomer reward delay in hours',1,0),
    ('K.rewards.inviterReward.delayHours','0','NUMBER','GROWTH_REFERRAL','ADMIN','H8 inviter reward delay in hours',1,0)
ON DUPLICATE KEY UPDATE config_key=nx_config_item.config_key;
