-- Older export events omit the field and always represent a masked export.
INSERT INTO nx_event_schema_property
  (schema_id, property_name, property_type, pii, required_field, registry_revision, is_deleted)
SELECT id, 'masked', 'boolean', 0, 0, current_revision, 0
FROM nx_event_schema_registry
WHERE event_name = 'admin.user_list_exported' AND status = 'ACTIVE' AND is_deleted = 0
ON DUPLICATE KEY UPDATE
  property_type = 'boolean', pii = 0, required_field = 0,
  registry_revision = VALUES(registry_revision), is_deleted = 0;
