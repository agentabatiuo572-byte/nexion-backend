-- Date filters and the existing case-insensitive exchange queue use these leading expressions.
-- nx_wallet_ledger
SET @b336_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_wallet_ledger' AND index_name='idx_ledger_created_at'
), 'SELECT 1',
   'ALTER TABLE nx_wallet_ledger ADD INDEX idx_ledger_created_at (created_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b336_stmt FROM @b336_ddl;
EXECUTE b336_stmt;
DEALLOCATE PREPARE b336_stmt;

-- Wallet updated_at reuses B331 idx_wallet_flow_changed (updated_at,created_at).

-- nx_audit_log
SET @b336_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_audit_log' AND index_name='idx_audit_created_at'
), 'SELECT 1',
   'ALTER TABLE nx_audit_log ADD INDEX idx_audit_created_at (created_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b336_stmt FROM @b336_ddl;
EXECUTE b336_stmt;
DEALLOCATE PREPARE b336_stmt;

-- nx_order
SET @b336_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_order' AND index_name='idx_order_paid_at'
), 'SELECT 1',
   'ALTER TABLE nx_order ADD INDEX idx_order_paid_at (paid_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b336_stmt FROM @b336_ddl;
EXECUTE b336_stmt;
DEALLOCATE PREPARE b336_stmt;

SET @b336_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_order' AND index_name='idx_order_updated_at'
), 'SELECT 1',
   'ALTER TABLE nx_order ADD INDEX idx_order_updated_at (updated_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b336_stmt FROM @b336_ddl;
EXECUTE b336_stmt;
DEALLOCATE PREPARE b336_stmt;

-- nx_exchange_order
SET @b336_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_exchange_order' AND index_name='idx_exchange_status_created'
), 'SELECT 1',
   'ALTER TABLE nx_exchange_order ADD INDEX idx_exchange_status_created ((UPPER(status)),is_deleted,created_at), ALGORITHM=INPLACE, LOCK=SHARED');
PREPARE b336_stmt FROM @b336_ddl;
EXECUTE b336_stmt;
DEALLOCATE PREPARE b336_stmt;
