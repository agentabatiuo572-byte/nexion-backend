-- B303: run after 20261215_b303_i9_permissions.sql. Check the active I parent,
-- I9 code/path and both grants before execution. Preserve revoked menu grants.
SET NAMES utf8mb4;
START TRANSACTION;

INSERT INTO nx_admin_menu
  (menu_code,menu_name,menu_name_zh,menu_name_en,parent_id,route_path,sort_order,status,is_deleted)
SELECT 'I9','重要消息弹窗','重要消息弹窗','Important Notices',parent.id,'/content/important-notices',8,1,0
  FROM nx_admin_menu parent
  LEFT JOIN nx_admin_menu occupied ON occupied.route_path='/content/important-notices'
 WHERE parent.menu_code='I' AND parent.status=1 AND parent.is_deleted=0
   AND occupied.id IS NULL
ON DUPLICATE KEY UPDATE menu_code=nx_admin_menu.menu_code;

UPDATE nx_admin_permission p
  JOIN nx_admin_menu m ON m.menu_code='I9' AND m.route_path=p.resource_path
  JOIN nx_admin_menu parent ON parent.id=m.parent_id AND parent.menu_code='I'
   SET p.menu_id=m.id
 WHERE p.permission_code IN ('content_i9_read','content_i9_write')
   AND p.resource_path='/content/important-notices' AND p.menu_id IS NULL
   AND p.status=1 AND p.is_deleted=0 AND m.status=1 AND m.is_deleted=0
   AND parent.status=1 AND parent.is_deleted=0;

INSERT INTO nx_admin_role_menu(role_id,menu_id,is_deleted)
SELECT r.id,m.id,0
  FROM nx_admin_role r
  JOIN nx_admin_role_permission rp ON rp.role_id=r.id AND rp.is_deleted=0
  JOIN nx_admin_permission p ON p.id=rp.permission_id AND p.permission_code='content_i9_read'
  JOIN nx_admin_menu m ON m.id=p.menu_id AND m.menu_code='I9' AND m.route_path='/content/important-notices'
 WHERE r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0
   AND m.status=1 AND m.is_deleted=0
ON DUPLICATE KEY UPDATE role_id=nx_admin_role_menu.role_id;

COMMIT;
