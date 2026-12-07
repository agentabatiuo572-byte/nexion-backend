SET NAMES utf8mb4;
START TRANSACTION;

INSERT IGNORE INTO nx_admin_permission
    (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted)
SELECT 'user_phone_full_read', '查看客户完整手机号', 'API', '/users/search', 'READ', 0, menu.id, 1, 0
  FROM nx_admin_menu menu
 WHERE menu.menu_code = 'C1' AND menu.status = 1 AND menu.is_deleted = 0;

INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted)
SELECT r.id, p.id, 0
  FROM nx_admin_role r
  JOIN nx_admin_permission p ON p.permission_code = 'user_phone_full_read'
 WHERE r.role_code = 'SUPER_ADMIN' AND r.status = 1 AND r.is_deleted = 0
   AND p.status = 1 AND p.is_deleted = 0;

COMMIT;
