-- A7-BE-07: repair catalog damage left by the eight-menu removal in dd67e02f.
-- The old transaction wrote the permission tombstones immediately before the
-- menu tombstones. The two NOW() values can fall in adjacent seconds.
UPDATE nx_admin_permission p
JOIN nx_admin_menu legacy ON legacy.id = p.menu_id
JOIN nx_admin_menu current_menu ON current_menu.route_path = legacy.route_path AND (
    legacy.menu_code = 'MENU_CONTENT_I4'
    AND current_menu.menu_code = 'I4' AND current_menu.route_path = '/content/trust'
    AND p.permission_code IN (
        'content_i4_read', 'content_i4_write',
        'content_i4_publish_standard', 'content_i4_trust_section_manage'
    )
    OR legacy.menu_code = 'MENU_CONTENT_I5'
    AND current_menu.menu_code = 'I5' AND current_menu.route_path = '/content/disclosures'
    AND p.permission_code IN (
        'content_i5_read', 'content_i5_write',
        'content_i5_disclosure_publish', 'content_i5_gate_adjust'
    )
)
JOIN nx_admin_menu domain ON domain.id = current_menu.parent_id AND domain.menu_code = 'I'
SET p.menu_id = current_menu.id, p.status = 1, p.is_deleted = 0, p.updated_at = NOW()
WHERE p.resource_type = 'API' AND p.status = 0 AND p.is_deleted = 1
  AND legacy.status = 0 AND legacy.is_deleted = 1
  AND legacy.updated_at BETWEEN p.updated_at AND p.updated_at + INTERVAL 1 SECOND
  AND current_menu.status = 1 AND current_menu.is_deleted = 0
  AND domain.status = 1 AND domain.is_deleted = 0;
