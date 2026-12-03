-- Group the active support performance export permissions under the existing M1 menu.
UPDATE nx_admin_permission permission
JOIN nx_admin_menu menu ON menu.menu_code = 'M1' AND menu.status = 1 AND menu.is_deleted = 0
SET permission.menu_id = menu.id, permission.updated_at = NOW()
WHERE permission.permission_code IN ('service_performance_export_summary', 'service_performance_export_detail')
  AND permission.resource_type = 'API' AND permission.is_deleted = 0
  AND NOT (permission.menu_id <=> menu.id);
