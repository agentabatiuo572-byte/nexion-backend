SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS nx_daily_report_remark (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    start_date DATE NOT NULL,
    end_date DATE NOT NULL,
    name MEDIUMTEXT NOT NULL,
    description MEDIUMTEXT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_name VARCHAR(128) NOT NULL,
    created_account VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_name VARCHAR(128) NOT NULL,
    updated_account VARCHAR(128) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY idx_daily_report_remark_dates(start_date,end_date),
    CHECK (start_date <= end_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_daily_report_snapshot (
    as_of DATETIME(6) NOT NULL PRIMARY KEY,
    statistics_start DATE NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS nx_daily_report_export (
    export_no VARCHAR(48) NOT NULL PRIMARY KEY,
    from_date DATE NULL,
    to_date DATE NULL,
    as_of DATETIME(6) NOT NULL,
    row_count SMALLINT UNSIGNED NOT NULL,
    reason MEDIUMTEXT NOT NULL,
    admin_id BIGINT NOT NULL,
    operator_name VARCHAR(128) NOT NULL,
    operator_account VARCHAR(128) NOT NULL,
    recorded_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

START TRANSACTION;
INSERT IGNORE INTO nx_admin_operation_mutex(lock_key) VALUES ('B6_DAILY_REPORT_REMARK');

INSERT IGNORE INTO nx_admin_menu
  (menu_code,menu_name,menu_name_zh,parent_id,route_path,sort_order,status,is_deleted)
SELECT 'B6','经营日报','经营日报',id,'/overview/daily-report',6,1,0
FROM nx_admin_menu WHERE menu_code='B' AND is_deleted=0;

INSERT IGNORE INTO nx_admin_permission
  (permission_code,permission_name,resource_type,resource_path,perm_type,amplifies,menu_id,status,is_deleted)
SELECT 'overview_b6_export','B6 经营日报导出登记','API','/api/admin/overview/daily-report/exports','WRITE',0,id,1,0
FROM nx_admin_menu WHERE menu_code='B6' AND is_deleted=0;

INSERT IGNORE INTO nx_admin_role_menu (role_id,menu_id,is_deleted)
SELECT r.id,m.id,0 FROM nx_admin_role r
 JOIN nx_admin_menu m ON m.menu_code='B6' AND m.status=1 AND m.is_deleted=0
WHERE r.role_code IN ('SUPER_ADMIN','FINANCE','FINANCE_LEAD','RISK','AUDITOR') AND r.status=1 AND r.is_deleted=0;

INSERT IGNORE INTO nx_admin_role_permission (role_id,permission_id,is_deleted)
SELECT r.id,p.id,0 FROM nx_admin_role r
 JOIN nx_admin_permission p ON p.permission_code='overview_b6_export' AND p.status=1 AND p.is_deleted=0
WHERE r.role_code='SUPER_ADMIN' AND r.status=1 AND r.is_deleted=0;
COMMIT;
