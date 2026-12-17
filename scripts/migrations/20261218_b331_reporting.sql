-- B331/B337. Additive only. The reporting columns do not change outbox delivery or ledger entries.
SET @b331_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='nx_commission_operation' AND index_name='idx_commission_result_type'
), 'SELECT 1', 'ALTER TABLE nx_commission_operation ADD INDEX idx_commission_result_type (result_commission_id,operation_type)');
PREPARE b331_stmt FROM @b331_sql;
EXECUTE b331_stmt;
DEALLOCATE PREPARE b331_stmt;

-- STORED projections backfill the existing JSON documents and preserve the original unbounded text.
-- The daily key is only for direct-device commissions used by the L1 phase indicator.
-- Network commissions and all cohorts that depend on event order keep the complete event stream.
SET @b331_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='nx_event_outbox' AND column_name='bi_metric'
), 'SELECT 1', 'ALTER TABLE nx_event_outbox
  ADD COLUMN bi_user_id LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.user_id''))) STORED,
  ADD COLUMN bi_user_camel LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.userId''))) STORED,
  ADD COLUMN bi_anon_id LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.anon_id''))) STORED,
  ADD COLUMN bi_anon_camel LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.anonId''))) STORED,
  ADD COLUMN bi_source_actor LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.source_user_id'')),''''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.sourceUserId'')),''''))) STORED,
  ADD COLUMN bi_kind LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.kind'')),''''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.commission_type'')),''''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.tier'')),''''))) STORED,
  ADD COLUMN bi_cohort LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(NULLIF(cohort,''''),JSON_UNQUOTE(JSON_EXTRACT(payload,''$.cohort'')))) STORED,
  ADD COLUMN bi_phase LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(NULLIF(phase,''''),JSON_UNQUOTE(JSON_EXTRACT(payload,''$.phase'')))) STORED,
  ADD COLUMN bi_registration_phase LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.registration_phase''))) STORED,
  ADD COLUMN bi_locale LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.locale'')),''und'')) STORED,
  ADD COLUMN bi_ref LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.ref''))) STORED,
  ADD COLUMN bi_ref_code LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(NULLIF(bi_ref,''''),NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.source'')),''''),''direct'')) STORED,
  ADD COLUMN bi_latency LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(payload,''$.latency_sec''))) STORED,
  ADD COLUMN bi_quantity LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,''$.quantity'')),''1'')) STORED,
  ADD COLUMN bi_at DATETIME(3) GENERATED ALWAYS AS (COALESCE(event_ts,created_at)) STORED,
  ADD COLUMN bi_metric VARCHAR(128) GENERATED ALWAYS AS (
      CASE WHEN is_deleted=0 AND analytics_event=1 AND schema_registered=1
                AND (is_server_authoritative=1 OR event_name=''store.viewed'')
           THEN CASE WHEN event_name=''commission.paid'' AND bi_kind=''direct_device_earning''
                         AND ASCII(COALESCE(NULLIF(bi_user_id,''''),NULLIF(bi_user_camel,''''),NULLIF(bi_anon_id,''''),NULLIF(bi_anon_camel,'''')))>32
                     THEN ''commission.phase'' ELSE event_name END END) STORED,
  ADD COLUMN bi_phase_day DATE GENERATED ALWAYS AS (IF(bi_metric=''commission.phase'',DATE(bi_at),NULL)) STORED,
  ADD COLUMN bi_phase_dimensions BINARY(32) GENERATED ALWAYS AS (
      IF(bi_metric=''commission.phase'',UNHEX(SHA2(JSON_ARRAY(bi_cohort,bi_phase,bi_locale,bi_ref_code),256)),NULL)) STORED,
  ADD INDEX idx_bi_metric_time (bi_metric,bi_at,id),
  ADD INDEX idx_bi_phase_day (bi_phase_day,bi_phase_dimensions,bi_at,id)');
PREPARE b331_stmt FROM @b331_sql;
EXECUTE b331_stmt;
DEALLOCATE PREPARE b331_stmt;

-- Storage-day slices retain the business date in force at each ledger timestamp.
SET @b331_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='nx_wallet_ledger' AND index_name='idx_wallet_flow_changed'
), 'SELECT 1', 'ALTER TABLE nx_wallet_ledger ADD INDEX idx_wallet_flow_changed (updated_at,created_at)');
PREPARE b331_stmt FROM @b331_sql;
EXECUTE b331_stmt;
DEALLOCATE PREPARE b331_stmt;

SET @b331_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='nx_wallet_ledger' AND index_name='idx_wallet_flow_read'
), 'SELECT 1', 'ALTER TABLE nx_wallet_ledger ADD INDEX idx_wallet_flow_read (asset,status,is_deleted,created_at,direction,amount,biz_type)');
PREPARE b331_stmt FROM @b331_sql;
EXECUTE b331_stmt;
DEALLOCATE PREPARE b331_stmt;

CREATE TABLE IF NOT EXISTS nx_wallet_flow_daily (
    storage_day DATE NOT NULL,
    business_day DATE NOT NULL,
    deposits DECIMAL(38,8) NOT NULL,
    gross_inflow DECIMAL(38,8) NOT NULL,
    payouts DECIMAL(38,8) NOT NULL,
    PRIMARY KEY (storage_day,business_day)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_wallet_flow_state (
    id TINYINT PRIMARY KEY,
    covered_until DATE NULL,
    refreshed_at DATETIME NULL
) ENGINE=InnoDB;
INSERT IGNORE INTO nx_wallet_flow_state(id) VALUES (1);
