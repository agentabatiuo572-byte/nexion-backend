SET NAMES utf8mb4;

START TRANSACTION;

INSERT INTO nx_admin_menu
    (menu_code, menu_name, menu_name_zh, parent_id, route_path, sort_order, status, is_deleted)
SELECT 'L7', '客户端与下载统计', '客户端与下载统计', id, '/analytics/client-downloads', 7, 1, 0
FROM nx_admin_menu WHERE menu_code = 'L' AND status = 1 AND is_deleted = 0
ON DUPLICATE KEY UPDATE menu_name = VALUES(menu_name), menu_name_zh = VALUES(menu_name_zh),
    parent_id = VALUES(parent_id), route_path = VALUES(route_path), sort_order = VALUES(sort_order),
    status = 1, is_deleted = 0;

INSERT INTO nx_admin_permission
    (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted)
SELECT p.code, p.name, 'API', m.route_path, p.access_type, 0, m.id, 1, 0
FROM nx_admin_menu m
JOIN (
    SELECT 'bi_l7_read' AS code, 'L7 客户端与下载统计-查看' AS name, 'READ' AS access_type
    UNION ALL SELECT 'bi_l7_write', 'L7 客户端与下载统计-导出', 'WRITE'
) p ON m.menu_code = 'L7' AND m.status = 1 AND m.is_deleted = 0
ON DUPLICATE KEY UPDATE permission_name = VALUES(permission_name), resource_path = VALUES(resource_path),
    perm_type = VALUES(perm_type), menu_id = VALUES(menu_id), status = 1, is_deleted = 0;

INSERT INTO nx_admin_role_permission (role_id, permission_id, is_deleted)
SELECT r.id, next_grant.id, 0
FROM nx_admin_role r
JOIN nx_admin_role_permission old_role_grant ON old_role_grant.role_id = r.id AND old_role_grant.is_deleted = 0
JOIN nx_admin_permission old_grant ON old_grant.id = old_role_grant.permission_id
    AND old_grant.permission_code IN ('bi_l1_read', 'bi_l1_write') AND old_grant.status = 1 AND old_grant.is_deleted = 0
JOIN nx_admin_permission next_grant ON next_grant.permission_code = REPLACE(old_grant.permission_code, 'bi_l1_', 'bi_l7_')
    AND next_grant.status = 1 AND next_grant.is_deleted = 0
WHERE r.status = 1 AND r.is_deleted = 0
ON DUPLICATE KEY UPDATE is_deleted = 0, updated_at = NOW();

INSERT INTO nx_admin_role_menu (role_id, menu_id, is_deleted)
SELECT r.id, m.id, 0
FROM nx_admin_role r
JOIN nx_admin_role_permission rp ON rp.role_id = r.id AND rp.is_deleted = 0
JOIN nx_admin_permission p ON p.id = rp.permission_id AND p.permission_code = 'bi_l7_read'
    AND p.status = 1 AND p.is_deleted = 0
JOIN nx_admin_menu m ON m.menu_code IN ('L', 'L7') AND m.status = 1 AND m.is_deleted = 0
WHERE r.status = 1 AND r.is_deleted = 0
ON DUPLICATE KEY UPDATE is_deleted = 0, updated_at = NOW();

COMMIT;
