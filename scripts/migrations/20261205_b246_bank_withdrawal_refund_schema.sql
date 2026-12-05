-- Bank refund evidence must be available on the active withdrawal refund schema.
INSERT INTO nx_event_schema_property
  (schema_id, property_name, property_type, pii, required_field, registry_revision, is_deleted)
SELECT event.id, fields.field_name, fields.field_type, 0, 0, event.current_revision, 0
FROM nx_event_schema_registry event
CROSS JOIN (
  SELECT 'rail' AS field_name, 'string' AS field_type
  UNION ALL SELECT 'provider', 'string'
  UNION ALL SELECT 'provider_order_id', 'id'
  UNION ALL SELECT 'amount_vnd', 'number'
  UNION ALL SELECT 'risk_score_status', 'string'
) fields
WHERE event.event_name = 'withdraw.refunded' AND event.status = 'ACTIVE' AND event.is_deleted = 0
ON DUPLICATE KEY UPDATE
  property_type = fields.field_type,
  pii = 0,
  required_field = 0,
  registry_revision = event.current_revision,
  is_deleted = 0;
