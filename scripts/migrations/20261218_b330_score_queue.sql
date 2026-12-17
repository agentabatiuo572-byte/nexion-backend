-- Queue and source checkpoints are committed together. New facts precede daily repairs.
CREATE TABLE IF NOT EXISTS nx_admin_risk_score_queue (
    user_no VARCHAR(64) NOT NULL PRIMARY KEY,
    priority TINYINT NOT NULL DEFAULT 0,
    queued_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_k4_queue_pending (priority,queued_at,user_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Maintain only a short overlap of committed source observations, never the source payload.
CREATE TABLE IF NOT EXISTS nx_admin_risk_score_observed (
    fact_type CHAR(1) NOT NULL,
    source_id BIGINT NOT NULL,
    changed_at DATETIME NOT NULL,
    fingerprint CHAR(64) CHARACTER SET ascii NOT NULL,
    PRIMARY KEY (fact_type,source_id),
    KEY idx_k4_observed_time (changed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_admin_risk_score_cursor (
    id TINYINT NOT NULL PRIMARY KEY,
    observed_until DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO nx_admin_risk_score_cursor (id,observed_until) VALUES (1,NOW())
ON DUPLICATE KEY UPDATE id=1;

-- nx_user
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_user' AND index_name='idx_k4_user_updated'
), 'SELECT 1',
   'ALTER TABLE nx_user ADD INDEX idx_k4_user_updated (updated_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;

-- nx_withdrawal_order
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_withdrawal_order' AND index_name='idx_k4_withdrawal_updated'
), 'SELECT 1',
   'ALTER TABLE nx_withdrawal_order ADD INDEX idx_k4_withdrawal_updated (updated_at,user_id), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;

-- nx_risk_signal
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_risk_signal' AND index_name='idx_k4_signal_updated'
), 'SELECT 1',
   'ALTER TABLE nx_risk_signal ADD INDEX idx_k4_signal_updated (updated_at,user_id), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;

-- nx_admin_risk_multi_account_cluster
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_multi_account_cluster' AND index_name='idx_k4_cluster_updated'
) OR NOT EXISTS (
    SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_multi_account_cluster'
), 'SELECT 1',
   'ALTER TABLE nx_admin_risk_multi_account_cluster ADD INDEX idx_k4_cluster_updated (updated_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;

-- nx_admin_risk_arbitrage_row
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_arbitrage_row' AND index_name='idx_k4_arbitrage_updated'
) OR NOT EXISTS (
    SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_arbitrage_row'
), 'SELECT 1',
   'ALTER TABLE nx_admin_risk_arbitrage_row ADD INDEX idx_k4_arbitrage_updated (updated_at), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;

-- nx_admin_risk_score_user
SET @b330_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_score_user' AND index_name='idx_k4_score_due'
) OR NOT EXISTS (
    SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='nx_admin_risk_score_user'
), 'SELECT 1',
   'ALTER TABLE nx_admin_risk_score_user ADD INDEX idx_k4_score_due (is_deleted,as_of), ALGORITHM=INPLACE, LOCK=NONE');
PREPARE b330_stmt FROM @b330_ddl;
EXECUTE b330_stmt;
DEALLOCATE PREPARE b330_stmt;
