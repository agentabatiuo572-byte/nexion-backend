-- Indefinite holds have no review time. The D2 command still requires one for timed holds.
-- Both freeze and unfreeze report risk_score_status when no risk score is available.
START TRANSACTION;

UPDATE nx_event_schema_property property
JOIN nx_event_schema_registry event ON event.id = property.schema_id
SET property.required_field = 0
WHERE event.event_name IN ('withdraw.frozen', 'withdraw.unfrozen')
  AND event.status = 'ACTIVE' AND event.is_deleted = 0
  AND property.is_deleted = 0 AND property.registry_revision = event.current_revision
  AND (property.property_name = 'risk_score'
    OR (event.event_name = 'withdraw.frozen' AND property.property_name = 'review_at'));

INSERT INTO nx_event_schema_property
  (schema_id, property_name, property_type, pii, required_field, registry_revision, is_deleted)
SELECT id, 'risk_score_status', 'string', 0, 0, current_revision, 0
FROM nx_event_schema_registry
WHERE event_name IN ('withdraw.frozen', 'withdraw.unfrozen')
  AND status = 'ACTIVE' AND is_deleted = 0
ON DUPLICATE KEY UPDATE
  property_type = 'string', pii = 0, required_field = 0,
  registry_revision = VALUES(registry_revision), is_deleted = 0;

COMMIT;
