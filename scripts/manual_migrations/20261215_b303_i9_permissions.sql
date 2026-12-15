-- B303. Separate approval required before registering I9 in the permission matrix.
-- No menu creation, client activation, template enablement or reactivation of revoked grants.
SET NAMES utf8mb4;
START TRANSACTION;
INSERT INTO nx_admin_permission
  (permission_code,permission_name,resource_type,resource_path,perm_type,amplifies,menu_id,status,is_deleted)
VALUES
  ('content_i9_read','重要消息弹窗-读','API','/content/important-notices','READ',0,NULL,1,0),
  ('content_i9_write','重要消息弹窗-写','API','/content/important-notices','WRITE',0,NULL,1,0)
ON DUPLICATE KEY UPDATE permission_code=nx_admin_permission.permission_code;

INSERT INTO nx_admin_role_permission(role_id,permission_id,is_deleted)
SELECT r.id,p.id,0 FROM nx_admin_role r JOIN nx_admin_permission p
  ON p.permission_code IN ('content_i9_read','content_i9_write')
WHERE r.role_code='SUPER_ADMIN' AND r.status=1 AND r.is_deleted=0 AND p.status=1 AND p.is_deleted=0
ON DUPLICATE KEY UPDATE role_id=nx_admin_role_permission.role_id;
COMMIT;
