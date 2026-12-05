-- I8 官网管理：菜单、权限点与默认角色授权（幂等，可重复执行）
SET NAMES utf8mb4;
START TRANSACTION;

INSERT INTO nx_admin_menu
  (menu_code, menu_name, menu_name_zh, menu_name_en, parent_id, route_path, icon, sort_order, status, is_deleted)
SELECT 'I8', '官网管理', '官网管理', 'Website Console', id, '/content/website', 'Globe', 7, 1, 0
  FROM nx_admin_menu
 WHERE menu_code = 'I' AND status = 1 AND is_deleted = 0
ON DUPLICATE KEY UPDATE
  menu_name = VALUES(menu_name),
  menu_name_zh = VALUES(menu_name_zh),
  menu_name_en = VALUES(menu_name_en),
  route_path = VALUES(route_path),
  sort_order = VALUES(sort_order),
  status = 1,
  is_deleted = 0;

INSERT INTO nx_admin_permission
  (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, status, is_deleted)
VALUES
  ('content_i8_read',  '官网管理-读', 'API', '/content/website', 'READ',  0, 1, 0),
  ('content_i8_write', '官网管理-写(动态配置/SKU图文/品牌历程/公告/FAQ/发布回滚)', 'API', '/content/website', 'WRITE', 0, 1, 0)
ON DUPLICATE KEY UPDATE
  permission_name = VALUES(permission_name),
  resource_path = VALUES(resource_path),
  perm_type = VALUES(perm_type),
  status = 1,
  is_deleted = 0;

UPDATE nx_admin_permission p
  JOIN nx_admin_menu m ON m.menu_code = 'I8' AND m.status = 1 AND m.is_deleted = 0
   SET p.menu_id = m.id, p.updated_at = NOW()
 WHERE p.permission_code IN ('content_i8_read', 'content_i8_write')
   AND p.is_deleted = 0;

-- 给 SUPER_ADMIN、CONTENT 以及已有 I4/I6 权限的角色补齐 I8 菜单授权（使用 INSERT IGNORE，不复活已被撤销的授权）
INSERT IGNORE INTO nx_admin_role_menu (role_id, menu_id, is_deleted)
SELECT DISTINCT r.id, m.id, 0
  FROM nx_admin_role r
  JOIN nx_admin_menu m ON m.menu_code = 'I8' AND m.status = 1 AND m.is_deleted = 0
 WHERE r.status = 1 AND r.is_deleted = 0
   AND (
     UPPER(r.role_code) IN ('SUPER_ADMIN', 'SUPERADMIN', 'CONTENT')
     OR EXISTS (
       SELECT 1 FROM nx_admin_role_menu rm
       JOIN nx_admin_menu sm ON sm.id = rm.menu_id AND sm.menu_code IN ('I4', 'I6') AND sm.is_deleted = 0
       WHERE rm.role_id = r.id AND rm.is_deleted = 0
     )
   );

-- 同时确保父域 I 菜单可见
INSERT IGNORE INTO nx_admin_role_menu (role_id, menu_id, is_deleted)
SELECT DISTINCT rm.role_id, parent_m.id, 0
  FROM nx_admin_role_menu rm
  JOIN nx_admin_menu child_m ON child_m.id = rm.menu_id AND child_m.menu_code = 'I8' AND child_m.is_deleted = 0
  JOIN nx_admin_menu parent_m ON parent_m.id = child_m.parent_id AND parent_m.is_deleted = 0
 WHERE rm.is_deleted = 0;

-- 读权限给所有拥有 I8 菜单的角色
INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted)
SELECT DISTINCT rm.role_id, p.id, 0
  FROM nx_admin_role_menu rm
  JOIN nx_admin_menu m ON m.id = rm.menu_id AND m.menu_code = 'I8' AND m.is_deleted = 0
  JOIN nx_admin_permission p ON p.permission_code = 'content_i8_read' AND p.status = 1 AND p.is_deleted = 0
 WHERE rm.is_deleted = 0;

-- 写权限仅授予 SUPER_ADMIN、CONTENT 或已拥有 I4/I6 写权限的角色（不提权只读/审计角色）
INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted)
SELECT DISTINCT r.id, p.id, 0
  FROM nx_admin_role r
  JOIN nx_admin_permission p ON p.permission_code = 'content_i8_write' AND p.status = 1 AND p.is_deleted = 0
 WHERE r.status = 1 AND r.is_deleted = 0
   AND (
     UPPER(r.role_code) IN ('SUPER_ADMIN', 'SUPERADMIN', 'CONTENT')
     OR EXISTS (
       SELECT 1 FROM nx_admin_role_permission rp
       JOIN nx_admin_permission sp ON sp.id = rp.permission_id
         AND sp.permission_code IN ('content_i4_write', 'content_i6_write') AND sp.is_deleted = 0
       WHERE rp.role_id = r.id AND rp.is_deleted = 0
     )
   );

COMMIT;
