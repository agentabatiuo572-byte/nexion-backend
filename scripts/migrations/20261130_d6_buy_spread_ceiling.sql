SET @d6_spread_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_finance_fx_quote_config'
     AND CONSTRAINT_NAME = 'chk_fx_buy_spread_pct'
), 'SELECT 1', 'ALTER TABLE nx_finance_fx_quote_config
  DROP CHECK chk_fx_spread,
  ADD CONSTRAINT chk_fx_buy_spread_pct CHECK (buy_spread_pct BETWEEN 0 AND 50)');
PREPARE d6_spread_statement FROM @d6_spread_ddl;
EXECUTE d6_spread_statement;
DEALLOCATE PREPARE d6_spread_statement;
