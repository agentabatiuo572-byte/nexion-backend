-- Legacy HDPay and non-bank intents have no explicit bank provider.
SET @purchase_bank_provider_sql := IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_purchase_payment_intent' AND COLUMN_NAME='bank_provider'
), 'SELECT 1', 'ALTER TABLE nx_purchase_payment_intent ADD COLUMN bank_provider VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL');
PREPARE purchase_bank_provider_stmt FROM @purchase_bank_provider_sql;
EXECUTE purchase_bank_provider_stmt;
DEALLOCATE PREPARE purchase_bank_provider_stmt;

SET @purchase_bank_callback_sql := IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_purchase_payment_intent' AND COLUMN_NAME='bank_callback_json'
), 'SELECT 1', 'ALTER TABLE nx_purchase_payment_intent ADD COLUMN bank_callback_json JSON NULL');
PREPARE purchase_bank_callback_stmt FROM @purchase_bank_callback_sql;
EXECUTE purchase_bank_callback_stmt;
DEALLOCATE PREPARE purchase_bank_callback_stmt;

SET @purchase_bank_provider_index_sql := IF(EXISTS(
    SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_purchase_payment_intent' AND INDEX_NAME='uk_purchase_bank_provider_reference'
), 'SELECT 1', 'ALTER TABLE nx_purchase_payment_intent ADD UNIQUE KEY uk_purchase_bank_provider_reference(bank_provider,provider_reference)');
PREPARE purchase_bank_provider_index_stmt FROM @purchase_bank_provider_index_sql;
EXECUTE purchase_bank_provider_index_stmt;
DEALLOCATE PREPARE purchase_bank_provider_index_stmt;
