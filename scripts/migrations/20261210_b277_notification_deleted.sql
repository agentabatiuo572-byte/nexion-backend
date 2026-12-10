START TRANSACTION;

SELECT current_revision INTO @b277_previous_revision
FROM nx_event_schema_revision WHERE id = 1 FOR UPDATE;

INSERT IGNORE INTO nx_event_schema_registry
    (event_name, owner_domain, family_key, producer, consumers, is_server_authoritative,
     sampling_policy, current_revision, status, created_by, reason, is_deleted)
VALUES
    ('notification.deleted', 'notification', 'notification', 'AppNotificationService', 'A4/I3/L', 1,
     '100%', @b277_previous_revision + 1, 'ACTIVE', 'migration:b277',
     'Authenticated owner removed a persisted inbox notification', 0);

SET @b277_inserted = ROW_COUNT();
UPDATE nx_event_schema_revision SET current_revision = @b277_previous_revision + 1
WHERE id = 1 AND @b277_inserted = 1;

INSERT IGNORE INTO nx_event_schema_property
    (schema_id, property_name, property_type, pii, required_field, registry_revision, is_deleted)
SELECT s.id, p.property_name, p.property_type, 0, 1, s.current_revision, 0
FROM nx_event_schema_registry s
JOIN (
    SELECT 'notification_id' property_name, 'id' property_type
    UNION ALL SELECT 'kind', 'enum'
    UNION ALL SELECT 'priority', 'enum'
) p ON s.event_name = 'notification.deleted';

INSERT IGNORE INTO nx_event_domain_extension
    (domain_name, event_name, producer, consumer, status, created_by, reason, is_deleted)
VALUES ('notification', 'notification.deleted', 'AppNotificationService', 'A4/I3/L', 'DONE',
        'migration:b277', 'I3 server-canonical deletion receipt', 0);

COMMIT;
