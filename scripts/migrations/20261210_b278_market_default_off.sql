ALTER TABLE nx_user_preference ALTER COLUMN notify_market SET DEFAULT 0;
ALTER TABLE nx_robot_notification_preference ALTER COLUMN market SET DEFAULT 0;

-- The startup runner may execute this file again after users have opted back in.
START TRANSACTION;
INSERT IGNORE INTO nx_schema_migration_state (migration_key, phase)
VALUES ('20261210_b278_market_default_off', 'APPLIED');
SET @b278_apply = ROW_COUNT();
UPDATE nx_user_preference SET notify_market = 0, updated_at = updated_at
WHERE @b278_apply = 1 AND notify_market <> 0;
UPDATE nx_robot_notification_preference SET market = 0, updated_at = updated_at
WHERE @b278_apply = 1 AND market <> 0;
COMMIT;
