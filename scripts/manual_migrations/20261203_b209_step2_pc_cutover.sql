-- Manual only. Set @b209_pc_cutover_receipt in this mysql session after PC cutover acceptance.
SET NAMES utf8mb4;
DELIMITER $$
DROP PROCEDURE IF EXISTS b209_cutover_d7$$
CREATE PROCEDURE b209_cutover_d7()
BEGIN
  DECLARE d7_id BIGINT;
  DECLARE d8_id BIGINT;
  DECLARE current_phase INT DEFAULT 1;
  DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;

  IF COALESCE(CHAR_LENGTH(TRIM(@b209_pc_cutover_receipt)),0) NOT BETWEEN 8 AND 200 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_PC_CUTOVER_RECEIPT_REQUIRED';
  END IF;
  START TRANSACTION;
  SET current_phase=COALESCE((SELECT JSON_EXTRACT(config_value,'$.phase') FROM nx_config_item
      WHERE config_key='platform.release.d8.cutover' AND status=1 AND is_deleted=0 FOR UPDATE),1);
  IF current_phase NOT IN (1,2) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_STEP_2_ALREADY_SUPERSEDED';
  END IF;
  SELECT id INTO d7_id FROM nx_admin_menu
   WHERE menu_code='D7' AND route_path='/finance/payout-vnd' AND status=1 AND is_deleted=0 FOR UPDATE;
  SELECT d8.id INTO d8_id FROM nx_admin_menu d8
    JOIN nx_admin_menu d ON d.id=d8.parent_id AND d.menu_code='D' AND d.status=1 AND d.is_deleted=0
   WHERE d8.menu_code='D8' AND d8.route_path='/finance/channels' AND d8.status=1 AND d8.is_deleted=0 FOR UPDATE;
  IF d7_id IS NULL OR d8_id IS NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_ACTIVE_D7_AND_D8_REQUIRED';
  END IF;
  IF (SELECT COUNT(*) FROM nx_admin_permission
       WHERE permission_code IN ('finance_d7_read','finance_d7_manage','finance_d7_channel_toggle','finance_d7_force_inverted')
         AND status=1 AND is_deleted=0 AND resource_type='API'
         AND ((menu_id=d7_id AND resource_path='/finance/payout-vnd') OR (menu_id=d8_id AND resource_path='/finance/channels')))<>4 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_D7_PERMISSION_CATALOG_REQUIRED';
  END IF;

  -- Carry existing D7 menu holders and D7-read-only roles to their new entry.
  INSERT INTO nx_admin_role_menu(role_id,menu_id,is_deleted)
  SELECT r.id,d8_id,0 FROM nx_admin_role r
   WHERE r.status=1 AND r.is_deleted=0 AND (
      EXISTS (SELECT 1 FROM nx_admin_role_menu old_grant
               WHERE old_grant.role_id=r.id AND old_grant.menu_id=d7_id AND old_grant.is_deleted=0)
      OR EXISTS (SELECT 1 FROM nx_admin_role_permission rp JOIN nx_admin_permission p ON p.id=rp.permission_id
                  WHERE rp.role_id=r.id AND rp.is_deleted=0 AND p.permission_code='finance_d7_read'))
  ON DUPLICATE KEY UPDATE is_deleted=0;

  UPDATE nx_admin_permission SET menu_id=d8_id,resource_path='/finance/channels',updated_at=NOW()
   WHERE menu_id=d7_id
     AND permission_code IN ('finance_d7_read','finance_d7_manage','finance_d7_channel_toggle','finance_d7_force_inverted');
  UPDATE nx_admin_role_menu SET is_deleted=1,updated_at=NOW() WHERE menu_id=d7_id AND is_deleted=0;
  INSERT IGNORE INTO nx_config_item (config_key,config_value,value_type,config_group,visibility,remark,status,is_deleted)
  VALUES ('platform.release.d8.cutover',JSON_OBJECT('phase',2,'pcReceipt',TRIM(@b209_pc_cutover_receipt)),
          'JSON','admin_release','ADMIN','B209 approved PC cutover',1,0);
  IF NOT EXISTS (SELECT 1 FROM nx_config_item WHERE config_key='platform.release.d8.cutover'
                   AND status=1 AND is_deleted=0 AND JSON_EXTRACT(config_value,'$.phase')=2) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B209_PC_CUTOVER_RECEIPT_STORAGE_CONFLICT';
  END IF;
  COMMIT;
  SELECT 'B209_D7_CATALOG_MOVED' AS result,d7_id,d8_id;
END$$
CALL b209_cutover_d7()$$
DROP PROCEDURE b209_cutover_d7$$
DELIMITER ;
