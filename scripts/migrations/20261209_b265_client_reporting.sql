SET @b265_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user_session' AND COLUMN_NAME='client_platform'),
    'SELECT 1', 'ALTER TABLE nx_user_session ADD COLUMN client_platform VARCHAR(16) NULL');
PREPARE b265_stmt FROM @b265_ddl;
EXECUTE b265_stmt;
DEALLOCATE PREPARE b265_stmt;

SET @b265_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user_session' AND COLUMN_NAME='recent_online_at'),
    'SELECT 1', 'ALTER TABLE nx_user_session ADD COLUMN recent_online_at DATETIME(6) NULL');
PREPARE b265_stmt FROM @b265_ddl;
EXECUTE b265_stmt;
DEALLOCATE PREPARE b265_stmt;

SET @b265_ddl = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user_session' AND INDEX_NAME='idx_user_session_presence'),
    'SELECT 1', 'ALTER TABLE nx_user_session ADD INDEX idx_user_session_presence (user_id,is_deleted,revoked_at,recent_online_at)');
PREPARE b265_stmt FROM @b265_ddl;
EXECUTE b265_stmt;
DEALLOCATE PREPARE b265_stmt;

SET @b265_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user_registration_origin' AND COLUMN_NAME='client_platform'),
    'SELECT 1', 'ALTER TABLE nx_user_registration_origin ADD COLUMN client_platform VARCHAR(16) NULL');
PREPARE b265_stmt FROM @b265_ddl;
EXECUTE b265_stmt;
DEALLOCATE PREPARE b265_stmt;

CREATE TABLE IF NOT EXISTS nx_app_first_open (
    installation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    platform VARCHAR(16) NOT NULL,
    app_version VARCHAR(32) NOT NULL,
    app_build VARCHAR(32) NOT NULL,
    received_at DATETIME(6) NOT NULL,
    INDEX idx_first_open_received (received_at, platform)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_h5_download_click (
    user_id BIGINT NOT NULL,
    biz_date DATE NOT NULL,
    target VARCHAR(16) NOT NULL,
    PRIMARY KEY (user_id, biz_date, target),
    INDEX idx_h5_click_date (biz_date, target)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_client_reporting_start (
    kind VARCHAR(16) PRIMARY KEY,
    started_at DATETIME(6) NOT NULL
) ENGINE=InnoDB;
