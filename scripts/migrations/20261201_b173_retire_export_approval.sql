-- B173: retire both approval permissions after their historical seeds. Keep old
-- permission and role rows for audit and remove active bindings before the codes.
SET NAMES utf8mb4;

UPDATE nx_admin_role_permission rp
JOIN nx_admin_permission p ON p.id = rp.permission_id
   SET rp.is_deleted = 1, rp.updated_at = NOW()
 WHERE p.permission_code IN ('bi_l5_task_approve', 'service_performance_export_approve')
   AND rp.is_deleted = 0;

UPDATE nx_admin_permission
   SET status = 0, is_deleted = 1, updated_at = NOW()
 WHERE permission_code IN ('bi_l5_task_approve', 'service_performance_export_approve')
   AND (status <> 0 OR is_deleted = 0);

UPDATE nx_admin_permission
   SET permission_name = '导出脱敏资金明细', updated_at = NOW()
 WHERE permission_code = 'bi_l3_export_detail'
   AND permission_name = '导出含资金明细(高敏·PII敏感·操作确认·财务→超管)';

UPDATE nx_admin_permission
   SET permission_name = '导出脱敏网络团队结构明细', updated_at = NOW()
 WHERE permission_code = 'bi_l4_export_tree'
   AND permission_name = '导出网络团队结构明细(高敏·PII敏感·userId维度·操作确认)';
