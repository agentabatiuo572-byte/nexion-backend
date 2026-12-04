SET @bank_payout_provider_sql := IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_hdpay_payout' AND COLUMN_NAME='provider'
), 'SELECT 1', 'ALTER TABLE nx_hdpay_payout ADD COLUMN provider VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT ''hdpay'', DROP INDEX uk_hdpay_payout_provider, ADD UNIQUE KEY uk_hdpay_payout_provider(provider,provider_order_id)');
PREPARE bank_payout_provider_stmt FROM @bank_payout_provider_sql;
EXECUTE bank_payout_provider_stmt;
DEALLOCATE PREPARE bank_payout_provider_stmt;
