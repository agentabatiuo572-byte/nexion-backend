SET @b242_sql = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_cregis_deposit_event' AND COLUMN_NAME='hold_reason'), 'SELECT 1',
  'ALTER TABLE nx_cregis_deposit_event ADD COLUMN hold_reason VARCHAR(64) NULL');
PREPARE b242_stmt FROM @b242_sql;
EXECUTE b242_stmt;
DEALLOCATE PREPARE b242_stmt;

SET @b242_sql = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_cregis_deposit_delivery' AND COLUMN_NAME='received_project_id'), 'SELECT 1',
  'ALTER TABLE nx_cregis_deposit_delivery ADD COLUMN received_project_id BIGINT UNSIGNED NULL,
    ADD COLUMN received_block_number BIGINT UNSIGNED NULL');
PREPARE b242_stmt FROM @b242_sql;
EXECUTE b242_stmt;
DEALLOCATE PREPARE b242_stmt;

UPDATE nx_cregis_deposit_delivery
   SET received_project_id=CAST(JSON_UNQUOTE(JSON_EXTRACT(raw_json,'$.pid')) AS UNSIGNED),
       received_block_number=CAST(JSON_UNQUOTE(JSON_EXTRACT(raw_json,'$.block_height')) AS UNSIGNED)
 WHERE accepted=1 AND received_project_id IS NULL
   AND payload_sha256=SHA2(raw_json,256)
   AND JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(raw_json),raw_json,'{}'),'$.pid')) REGEXP '^[0-9]{1,19}$'
   AND JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(raw_json),raw_json,'{}'),'$.block_height')) REGEXP '^[0-9]{1,16}$';

-- An accepted historic receipt can have lost its raw JSON after its policy snapshot was stored.
UPDATE nx_cregis_deposit_delivery d
   JOIN (SELECT chain_id,token_id,txid,MIN(project_id) AS project_id
           FROM nx_cregis_deposit_policy_snapshot
          GROUP BY chain_id,token_id,txid HAVING COUNT(DISTINCT project_id)=1) s
     ON s.txid=CASE WHEN d.chain_id='195' THEN LOWER(d.txid)
                    WHEN LOWER(d.txid) LIKE '0x%' THEN LOWER(d.txid) ELSE CONCAT('0x',LOWER(d.txid)) END
    AND s.chain_id=CASE d.chain_id WHEN '60' THEN 'ETH' WHEN '195' THEN 'TRON' ELSE 'BSC' END
    AND s.token_id=CASE d.chain_id WHEN '60' THEN 'USDT-ERC20' WHEN '195' THEN 'USDT-TRC20' ELSE 'USDT-BEP20' END
   SET d.received_project_id=s.project_id
 WHERE d.accepted=1 AND d.received_project_id IS NULL
   AND (d.txid IS NOT NULL AND d.signature_valid=1 AND d.timestamp_valid=1 AND d.ip_valid=1);

SET @b242_sql = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_cregis_deposit_delivery' AND COLUMN_NAME='last_attempt_at'), 'SELECT 1',
  'ALTER TABLE nx_cregis_deposit_delivery ADD COLUMN attempts INT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN first_failed_at DATETIME(3) NULL, ADD COLUMN last_attempt_at DATETIME(3) NULL,
    ADD COLUMN wait_reason VARCHAR(64) NULL');
PREPARE b242_stmt FROM @b242_sql;
EXECUTE b242_stmt;
DEALLOCATE PREPARE b242_stmt;

SET @b242_sql = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='nx_cregis_chain_observation' AND COLUMN_NAME='last_attempt_at'), 'SELECT 1',
  'ALTER TABLE nx_cregis_chain_observation ADD COLUMN attempts INT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN first_failed_at DATETIME(3) NULL, ADD COLUMN last_attempt_at DATETIME(3) NULL');
PREPARE b242_stmt FROM @b242_sql;
EXECUTE b242_stmt;
DEALLOCATE PREPARE b242_stmt;

-- Without trustworthy original bytes or a unique policy snapshot, the receipt cannot fund an account.
UPDATE nx_cregis_deposit_delivery
   SET reason='RECEIPT_INVALID',processed_at=NOW(3),last_error=NULL,wait_reason=NULL,
       attempts=attempts+1,last_attempt_at=NOW(3)
 WHERE accepted=1 AND processed_at IS NULL AND received_project_id IS NULL
   AND (JSON_VALID(raw_json)=0 OR payload_sha256<>SHA2(raw_json,256));
