SET NAMES utf8mb4;
START TRANSACTION;

-- Bootstrap the roles that hold M1/M3 only when this migration creates the code. Future role edits belong to A6, including explicit revocations.
-- Read the flag before the insert: ROW_COUNT() is not reliable here because the mysql client resets it across comment lines.
SET @customer_team_read_created = NOT EXISTS (
    SELECT 1 FROM nx_admin_permission WHERE permission_code = 'service_customer_team_read');

INSERT IGNORE INTO nx_admin_permission
    (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted)
SELECT 'service_customer_team_read', '客户资料 · 团队与互动', 'API', m.route_path, 'READ', 0, m.id, 1, 0
  FROM nx_admin_menu m
 WHERE m.menu_code = 'M1' AND m.status = 1 AND m.is_deleted = 0;

INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted)
SELECT DISTINCT r.id, team.id, 0
  FROM nx_admin_role r
  JOIN nx_admin_permission team ON team.permission_code = 'service_customer_team_read'
  LEFT JOIN nx_admin_role_permission rp ON rp.role_id = r.id AND rp.is_deleted = 0
  LEFT JOIN nx_admin_permission p ON p.id = rp.permission_id AND p.status = 1 AND p.is_deleted = 0
       AND p.resource_type = 'API' AND p.permission_code IN ('service_m1_read', 'service_m3_read')
 WHERE r.is_deleted = 0 AND team.status = 1 AND team.is_deleted = 0
   AND (r.role_code = 'SUPER_ADMIN' OR (@customer_team_read_created = 1 AND p.id IS NOT NULL));

COMMIT;
