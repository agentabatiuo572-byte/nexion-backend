SET NAMES utf8mb4;

-- Align wallet top-up storage with the approved B142 minimum.
SET @vietqr_old_wallet_minimum = EXISTS (
  SELECT 1
  FROM information_schema.check_constraints
  WHERE constraint_schema=DATABASE()
    AND constraint_name='chk_vietqr_intent_requested'
    AND LOWER(check_clause) LIKE '%wallet_topup%'
    AND REGEXP_LIKE(check_clause, 'requested_usdt`?[[:space:]]*>=[[:space:]]*10([^0-9.]|$)', 'i')
);
SET @vietqr_wallet_minimum_sql = IF(@vietqr_old_wallet_minimum,
  'ALTER TABLE nx_vietqr_intent DROP CHECK chk_vietqr_intent_requested, ADD CONSTRAINT chk_vietqr_intent_requested CHECK ((settlement_target_type=''WALLET_TOPUP'' AND requested_usdt >= 5) OR (settlement_target_type=''COMMERCE_ORDER'' AND requested_usdt > 0))',
  'SELECT 1');
PREPARE vietqr_wallet_minimum_stmt FROM @vietqr_wallet_minimum_sql;
EXECUTE vietqr_wallet_minimum_stmt;
DEALLOCATE PREPARE vietqr_wallet_minimum_stmt;
