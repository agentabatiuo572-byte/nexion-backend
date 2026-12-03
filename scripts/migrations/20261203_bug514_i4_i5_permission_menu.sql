-- BUG-514: classify the eight active I4/I5 permissions with a missing menu.
UPDATE nx_admin_permission p
JOIN nx_admin_menu m ON (
    m.menu_code = 'I4' AND m.route_path = '/content/trust'
    AND p.permission_code IN (
        'content_i4_read', 'content_i4_write', 'content_i4_publish_standard',
        'content_i4_trust_section_manage'
    )
) OR (
    m.menu_code = 'I5' AND m.route_path = '/content/disclosures'
    AND p.permission_code IN (
        'content_i5_read', 'content_i5_write', 'content_i5_disclosure_publish',
        'content_i5_gate_adjust'
    )
)
JOIN nx_admin_menu domain ON domain.id = m.parent_id AND domain.menu_code = 'I'
SET p.menu_id = m.id, p.updated_at = NOW()
WHERE p.resource_type = 'API' AND p.status = 1 AND p.is_deleted = 0
  AND p.menu_id IS NULL
  AND m.status = 1 AND m.is_deleted = 0
  AND domain.status = 1 AND domain.is_deleted = 0;
