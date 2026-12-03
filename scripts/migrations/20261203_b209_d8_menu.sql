-- B209 step 1. Menu visibility only. D7 stays available until the PC cutover.
SET NAMES utf8mb4;
START TRANSACTION;

INSERT IGNORE INTO nx_admin_menu
  (menu_code,menu_name,menu_name_zh,menu_name_en,parent_id,route_path,icon,sort_order,status,is_deleted)
SELECT 'D8','通道管理','通道管理','Channel management',id,'/finance/channels','Connection',8,1,0
  FROM nx_admin_menu WHERE menu_code='D' AND status=1 AND is_deleted=0;

SET @b209_phase = COALESCE((SELECT JSON_EXTRACT(config_value,'$.phase')
    FROM nx_config_item WHERE config_key='platform.release.d8.cutover' AND status=1 AND is_deleted=0),1);

INSERT IGNORE INTO nx_admin_role_menu(role_id,menu_id,is_deleted)
SELECT DISTINCT source_grant.role_id,d8.id,0
  FROM nx_admin_role_menu source_grant
  JOIN nx_admin_role r ON r.id=source_grant.role_id AND r.status=1 AND r.is_deleted=0
  JOIN nx_admin_menu source_menu ON source_menu.id=source_grant.menu_id
    AND source_menu.menu_code IN ('D1','D5','D7') AND source_menu.status=1 AND source_menu.is_deleted=0
  JOIN nx_admin_menu d8 ON d8.menu_code='D8' AND d8.route_path='/finance/channels'
    AND d8.parent_id=source_menu.parent_id AND d8.status=1 AND d8.is_deleted=0
 WHERE source_grant.is_deleted=0 AND @b209_phase=1;

-- The local startup installer can replay the older D7 seeds. Restore an already
-- approved cutover from its database receipt without advancing the phase.
UPDATE nx_admin_permission p
  JOIN nx_admin_menu d8 ON d8.menu_code='D8' AND d8.route_path='/finance/channels'
    AND d8.status=1 AND d8.is_deleted=0
   SET p.menu_id=d8.id,p.resource_path=d8.route_path,p.updated_at=NOW()
 WHERE @b209_phase>=2
   AND p.permission_code IN ('finance_d7_read','finance_d7_manage','finance_d7_channel_toggle','finance_d7_force_inverted')
   AND (NOT (p.menu_id <=> d8.id) OR NOT (p.resource_path <=> d8.route_path));

UPDATE nx_admin_role_menu grant_row
  JOIN nx_admin_menu d7 ON d7.id=grant_row.menu_id AND d7.menu_code='D7'
   SET grant_row.is_deleted=1,grant_row.updated_at=NOW()
 WHERE @b209_phase>=2 AND grant_row.is_deleted=0;

UPDATE nx_admin_menu
   SET menu_name_zh=CASE WHEN menu_name_zh IN ('USDT 提现参数','提现参数配置') THEN '提现规则' ELSE menu_name_zh END,
       menu_name=CASE WHEN menu_name IN ('USDT 提现参数','提现参数配置') THEN '提现规则' ELSE menu_name END
 WHERE @b209_phase=3 AND menu_code='D5' AND route_path='/finance/params' AND is_deleted=0
   AND (menu_name_zh IN ('USDT 提现参数','提现参数配置') OR menu_name IN ('USDT 提现参数','提现参数配置'));

UPDATE nx_admin_menu SET status=0,is_deleted=1,updated_at=NOW()
 WHERE @b209_phase=3 AND menu_code='D7' AND (is_deleted<>1 OR status<>0);

COMMIT;
