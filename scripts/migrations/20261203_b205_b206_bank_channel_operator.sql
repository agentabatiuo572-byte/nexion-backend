-- Keep operator admission and its CAS version separate from provider readiness and fee policies.
SET NAMES utf8mb4;

INSERT INTO nx_config_item
    (config_key, config_value, value_type, config_group, visibility, remark, status, is_deleted)
VALUES
    ('finance.payout.vnd.operator-enabled', '{"enabled":true,"version":1}', 'JSON', 'finance',
     'ADMIN', 'Operator admission for new bank withdrawals', 1, 0),
    ('finance.purchase.payment.hdpay-bank.operator-enabled', '{"enabled":true,"version":1}', 'JSON', 'finance',
     'ADMIN', 'Operator admission for new bank purchase payments', 1, 0)
ON DUPLICATE KEY UPDATE config_key=nx_config_item.config_key;

UPDATE nx_admin_permission
   SET remark='关闭立即生效，开放由 A2 双人批准并在批准时复核覆盖率；可在供应商未就绪时开放'
 WHERE permission_code='finance_d7_channel_toggle' AND is_deleted=0;
