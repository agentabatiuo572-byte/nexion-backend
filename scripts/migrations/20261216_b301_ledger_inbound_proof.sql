-- B301: screen unrelated wallet entries in the index before fetching amounts and evidence.
SET @b301_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'nx_wallet_ledger'
      AND index_name = 'idx_ledger_inbound_proof'
), 'SELECT 1',
   'ALTER TABLE nx_wallet_ledger ADD INDEX idx_ledger_inbound_proof
      (direction, status, is_deleted, user_id, asset, biz_type, created_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b301_stmt FROM @b301_ddl;
EXECUTE b301_stmt;
DEALLOCATE PREPARE b301_stmt;
