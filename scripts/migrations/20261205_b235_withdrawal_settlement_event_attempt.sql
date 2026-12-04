-- The public withdrawal remains the aggregate ID. Later settlements carry their own attempt number.
INSERT INTO nx_event_schema_property
    (schema_id,property_name,property_type,pii,required_field,registry_revision,is_deleted)
SELECT s.id,'payout_attempt_no','number',0,0,s.current_revision,0
  FROM nx_event_schema_registry s
 WHERE s.event_name IN ('withdraw.confirmed','withdraw.refunded') AND s.status='ACTIVE' AND s.is_deleted=0
ON DUPLICATE KEY UPDATE property_type='number',pii=0,required_field=0,
    registry_revision=s.current_revision,is_deleted=0;
