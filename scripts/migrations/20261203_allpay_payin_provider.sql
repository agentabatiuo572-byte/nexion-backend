-- Keep existing HDPay order identities and recovery while routing new VND top-ups.
SET @allpay_order_provider_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='nx_hdpay_payin_order' AND column_name='payment_provider'
), 'SELECT 1', 'ALTER TABLE nx_hdpay_payin_order ADD COLUMN payment_provider VARCHAR(8) NOT NULL DEFAULT ''HDPAY''');
PREPARE allpay_order_provider_stmt FROM @allpay_order_provider_sql;
EXECUTE allpay_order_provider_stmt;
DEALLOCATE PREPARE allpay_order_provider_stmt;

SET @allpay_provider_index_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
        AND table_name='nx_hdpay_payin_order' AND index_name='uk_nx_hdpay_payin_provider_order'
        AND column_name='payment_provider' AND seq_in_index=1
), 'SELECT 1', 'ALTER TABLE nx_hdpay_payin_order DROP INDEX uk_nx_hdpay_payin_provider_order, ADD UNIQUE KEY uk_nx_hdpay_payin_provider_order (payment_provider, provider_order_id)');
PREPARE allpay_provider_index_stmt FROM @allpay_provider_index_sql;
EXECUTE allpay_provider_index_stmt;
DEALLOCATE PREPARE allpay_provider_index_stmt;
