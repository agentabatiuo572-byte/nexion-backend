INSERT INTO nx_config_item (config_key, config_value, value_type, config_group, visibility, remark)
VALUES ('learning.course.reward_range', '{"min":10,"max":50,"revision":1}', 'JSON', 'learning', 'ADMIN',
        'B154 existing learning course reward limits')
ON DUPLICATE KEY UPDATE config_key = config_key;
