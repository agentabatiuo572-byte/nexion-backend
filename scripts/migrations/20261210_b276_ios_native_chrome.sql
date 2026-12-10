INSERT IGNORE INTO nx_config_item
    (config_key, config_value, value_type, config_group, visibility, remark, status, is_deleted)
VALUES ('feature.platform.app.iosNativeChromeEnabled', 'on', 'STRING', 'admin_feature_flag', 'ADMIN',
        'Enable iOS system navigation in the App', 1, 0);
