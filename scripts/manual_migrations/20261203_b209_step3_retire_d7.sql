-- Manual only. Set @b209_d7_retirement_receipt after accepting the step 2 cutover.
SET NAMES utf8mb4;
DELIMITER $$
DROP PROCEDURE IF EXISTS b209_retire_d7$$
CREATE PROCEDURE b209_retire_d7()
BEGIN
  DECLARE d7_id BIGINT;
  DECLARE d8_id BIGINT;
  DECLARE current_phase INT;
  DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;

  IF COALESCE(CHAR_LENGTH(TRIM(@b209_d7_retirement_receipt)),0) NOT BETWEEN 8 AND 200 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_D7_RETIREMENT_RECEIPT_REQUIRED';
  END IF;
  START TRANSACTION;
  SELECT JSON_EXTRACT(config_value,'$.phase') INTO current_phase FROM nx_config_item
   WHERE config_key='platform.release.d8.cutover' AND status=1 AND is_deleted=0 FOR UPDATE;
  IF current_phase IS NULL OR current_phase NOT IN (2,3) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_PC_CUTOVER_REQUIRED';
  END IF;
  SELECT id INTO d7_id FROM nx_admin_menu WHERE menu_code='D7' AND route_path='/finance/payout-vnd' FOR UPDATE;
  SELECT id INTO d8_id FROM nx_admin_menu
   WHERE menu_code='D8' AND route_path='/finance/channels' AND status=1 AND is_deleted=0 FOR UPDATE;
  IF d7_id IS NULL OR d8_id IS NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_D7_AND_ACTIVE_D8_REQUIRED';
  END IF;
  IF (SELECT COUNT(*) FROM nx_admin_permission WHERE menu_id=d8_id AND resource_path='/finance/channels'
       AND permission_code IN ('finance_d7_read','finance_d7_manage','finance_d7_channel_toggle','finance_d7_force_inverted')
       AND status=1 AND is_deleted=0 AND resource_type='API')<>4 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_D7_PERMISSION_CATALOG_NOT_MOVED';
  END IF;
  IF EXISTS (SELECT 1 FROM nx_admin_menu WHERE parent_id=d7_id AND is_deleted=0)
      OR EXISTS (SELECT 1 FROM nx_admin_permission WHERE menu_id=d7_id AND status=1 AND is_deleted=0)
      OR EXISTS (SELECT 1 FROM nx_admin_role_menu WHERE menu_id=d7_id AND is_deleted=0) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_D7_STILL_REFERENCED';
  END IF;
  UPDATE nx_admin_menu SET status=0,is_deleted=1,updated_at=NOW()
   WHERE id=d7_id AND (status<>0 OR is_deleted<>1);
  UPDATE nx_admin_menu
     SET menu_name_zh=CASE WHEN menu_name_zh IN ('USDT 提现参数','提现参数配置') THEN '提现规则' ELSE menu_name_zh END,
         menu_name=CASE WHEN menu_name IN ('USDT 提现参数','提现参数配置') THEN '提现规则' ELSE menu_name END
   WHERE menu_code='D5' AND route_path='/finance/params' AND is_deleted=0
     AND (menu_name_zh IN ('USDT 提现参数','提现参数配置') OR menu_name IN ('USDT 提现参数','提现参数配置'));
  UPDATE nx_config_item
     SET config_value=JSON_SET(config_value,'$.phase',3,'$.retirementReceipt',TRIM(@b209_d7_retirement_receipt)),updated_at=NOW()
   WHERE config_key='platform.release.d8.cutover' AND current_phase=2;
  COMMIT;
  SELECT 'B209_D7_MENU_RETIRED' AS result,d7_id,d8_id;
END$$
CALL b209_retire_d7()$$
DROP PROCEDURE b209_retire_d7$$
DELIMITER ;
