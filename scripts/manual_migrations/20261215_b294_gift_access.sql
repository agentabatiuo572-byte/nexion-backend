-- B294 activation. Apply 20261214_b294_gift_codes.sql first. Run only in the coordinated
-- release window after confirming the compatible PC version and App/Lite readiness.
-- No startup or read-time seed may create this gate. Reruns preserve a manual shutdown.
SET NAMES utf8mb4;
START TRANSACTION;

INSERT INTO nx_emergency_control_setting(setting_key,setting_value,value_type,group_code,remark,operator,is_deleted)
VALUES ('killswitch.gift_code','enabled','STRING','admin_killswitch','礼品码开关','migration',0)
ON DUPLICATE KEY UPDATE setting_key=nx_emergency_control_setting.setting_key;

-- Keep the retired H6 milestone alias intact. Its replacement uses a distinct menu code.
INSERT INTO nx_admin_menu(menu_code,menu_name,menu_name_zh,parent_id,route_path,sort_order,status,is_deleted)
SELECT 'H6_GIFT_CODES','礼品码','礼品码',h.id,'/growth/gift-codes',6,1,0
FROM nx_admin_menu h WHERE h.menu_code='H' AND h.status=1 AND h.is_deleted=0
ON DUPLICATE KEY UPDATE menu_code=nx_admin_menu.menu_code;

INSERT INTO nx_admin_role_menu(role_id,menu_id)
SELECT r.id,m.id FROM nx_admin_role r JOIN nx_admin_menu m
  ON (m.menu_code='H6_GIFT_CODES' AND r.role_code IN ('SUPER_ADMIN','GROWTH','AUDITOR'))
  OR (m.menu_code IN ('A','A2') AND r.role_code='GROWTH')
WHERE r.status=1 AND r.is_deleted=0 AND m.status=1 AND m.is_deleted=0
ON DUPLICATE KEY UPDATE is_deleted=0;

UPDATE nx_admin_permission p JOIN nx_admin_menu m ON m.menu_code='H6_GIFT_CODES' AND m.is_deleted=0
SET p.menu_id=m.id
WHERE p.menu_id IS NULL AND p.permission_code IN
  ('growth_h6_gift_read','growth_h6_gift_submit','gift_h6_retry','gift_h6_view','gift_h6_copy','gift_h6_export','gift_h6_void');

INSERT INTO nx_admin_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM nx_admin_role r JOIN nx_admin_permission p
  ON p.permission_code IN ('platform_a2_read','platform_a2_proposal_create')
WHERE r.role_code='GROWTH' AND r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0
ON DUPLICATE KEY UPDATE is_deleted=0;

INSERT INTO nx_i18n_message_version(message_key,version_no,zh_value,en_value,vi_value,translations_json,status,is_deleted)
VALUES
  ('notifications.business.gift_trial_24h.title',1,
   '礼品码试用即将到期','Gift code trial ends soon','Dùng thử quà tặng sắp hết hạn',
   JSON_OBJECT('ru','Пробный период по коду скоро закончится','kk','Код бойынша сынақ жақында аяқталады',
               'uz','Kod orqali sinov tez orada tugaydi','id','Uji coba kode hadiah segera berakhir',
               'ms','Percubaan kod hadiah akan tamat','fil','Malapit nang matapos ang trial sa code ng regalo'),
   'PUBLISHED',0),
  ('notifications.business.gift_trial_24h.body',1,
   '{device} 的试用将于 {time} 到期','Your {device} trial ends {time}','Dùng thử {device} sẽ hết hạn {time}',
   JSON_OBJECT('ru','Пробный период {device} закончится {time}','kk','{device} сынағының аяқталу уақыты: {time}',
               'uz','{device} sinovining tugash vaqti: {time}','id','Uji coba {device} berakhir {time}',
               'ms','Percubaan {device} tamat {time}','fil','Matatapos ang trial ng {device} sa {time}'),
   'PUBLISHED',0)
ON DUPLICATE KEY UPDATE message_key=nx_i18n_message_version.message_key;

INSERT INTO nx_i18n_message(message_key,locale,message_value,status,is_deleted)
SELECT v.message_key,l.locale,CASE l.code WHEN 'zh' THEN v.zh_value WHEN 'vi' THEN v.vi_value
       WHEN 'en' THEN v.en_value ELSE JSON_UNQUOTE(JSON_EXTRACT(v.translations_json,CONCAT('$.',l.code))) END,1,0
FROM nx_i18n_message_version v
CROSS JOIN (SELECT 'zh' code,'zh-CN' locale UNION ALL SELECT 'en','en-US' UNION ALL SELECT 'vi','vi-VN'
            UNION ALL SELECT 'id','id-ID' UNION ALL SELECT 'ms','ms-MY' UNION ALL SELECT 'fil','fil-PH'
            UNION ALL SELECT 'ru','ru-RU' UNION ALL SELECT 'kk','kk-KZ' UNION ALL SELECT 'uz','uz-UZ') l
WHERE v.message_key IN ('notifications.business.gift_trial_24h.title','notifications.business.gift_trial_24h.body')
  AND v.version_no=1 AND v.status='PUBLISHED' AND v.is_deleted=0
ON DUPLICATE KEY UPDATE message_key=nx_i18n_message.message_key;
COMMIT;
