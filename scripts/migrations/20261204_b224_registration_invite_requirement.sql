INSERT INTO nx_config_item
    (config_key, config_value, value_type, config_group, visibility, remark, status, is_deleted)
VALUES
    ('auth.risk.registration.invite_code_required', 'true', 'BOOLEAN', 'auth', 'ADMIN',
     'Require an invitation code when creating a user account', 1, 0)
ON DUPLICATE KEY UPDATE config_key=nx_config_item.config_key;
