package ffdd.opsconsole.content.application;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * One-time bootstrap for I8 Website Console menu and permissions.
 * Uses INSERT IGNORE and skips role re-seeding once I8 already exists so manual
 * revocations in A6 Role Management are never resurrected on restart.
 */
@Component
@PrimaryOnly
@RequiredArgsConstructor
public class WebsiteConsoleRbacBootstrap implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(WebsiteConsoleRbacBootstrap.class);
    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<Long> existingI8 = jdbcTemplate.queryForList(
                    "SELECT id FROM nx_admin_menu WHERE menu_code = 'I8' AND route_path = '/content/website' LIMIT 1",
                    Long.class);
            if (!existingI8.isEmpty()) {
                return;
            }
            List<Long> parentIds = jdbcTemplate.queryForList(
                    "SELECT id FROM nx_admin_menu WHERE menu_code = 'I' AND status = 1 AND is_deleted = 0 LIMIT 1",
                    Long.class);
            if (parentIds.isEmpty()) {
                return;
            }
            Long parentId = parentIds.get(0);
            jdbcTemplate.update(
                    "INSERT INTO nx_admin_menu (menu_code, menu_name, menu_name_zh, menu_name_en, parent_id, route_path, icon, sort_order, status, is_deleted) "
                            + "VALUES ('I8', '官网管理', '官网管理', 'Website Console', ?, '/content/website', 'Globe', 7, 1, 0) "
                            + "ON DUPLICATE KEY UPDATE menu_name = VALUES(menu_name), menu_name_zh = VALUES(menu_name_zh), "
                            + "menu_name_en = VALUES(menu_name_en), parent_id = VALUES(parent_id), route_path = VALUES(route_path), "
                            + "icon = VALUES(icon), sort_order = VALUES(sort_order), status = 1, is_deleted = 0",
                    parentId);

            List<Long> menuIds = jdbcTemplate.queryForList(
                    "SELECT id FROM nx_admin_menu WHERE menu_code = 'I8' AND status = 1 AND is_deleted = 0 LIMIT 1",
                    Long.class);
            if (menuIds.isEmpty()) {
                return;
            }
            Long menuId = menuIds.get(0);

            jdbcTemplate.update(
                    "INSERT IGNORE INTO nx_admin_permission (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted) "
                            + "VALUES ('content_i8_read', '官网管理-读', 'API', '/content/website', 'READ', 0, ?, 1, 0)",
                    menuId);
            jdbcTemplate.update(
                    "INSERT IGNORE INTO nx_admin_permission (permission_code, permission_name, resource_type, resource_path, perm_type, amplifies, menu_id, status, is_deleted) "
                            + "VALUES ('content_i8_write', '官网管理-写(动态配置/SKU图文/品牌历程/公告/FAQ/发布回滚)', 'API', '/content/website', 'WRITE', 0, ?, 1, 0)",
                    menuId);

            jdbcTemplate.update(
                    "INSERT IGNORE INTO nx_admin_role_menu (role_id, menu_id, is_deleted) "
                            + "SELECT DISTINCT r.id, ?, 0 FROM nx_admin_role r "
                            + "WHERE r.status = 1 AND r.is_deleted = 0 "
                            + "AND (UPPER(r.role_code) IN ('SUPER_ADMIN', 'SUPERADMIN', 'CONTENT') "
                            + "  OR EXISTS (SELECT 1 FROM nx_admin_role_menu rm JOIN nx_admin_menu sm ON sm.id = rm.menu_id "
                            + "             WHERE rm.role_id = r.id AND rm.is_deleted = 0 AND sm.menu_code IN ('I4', 'I6') AND sm.is_deleted = 0))",
                    menuId);

            jdbcTemplate.update(
                    "INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted) "
                            + "SELECT DISTINCT rm.role_id, p.id, 0 "
                            + "FROM nx_admin_role_menu rm "
                            + "JOIN nx_admin_permission p ON p.permission_code = 'content_i8_read' AND p.status = 1 AND p.is_deleted = 0 "
                            + "WHERE rm.menu_id = ? AND rm.is_deleted = 0",
                    menuId);

            jdbcTemplate.update(
                    "INSERT IGNORE INTO nx_admin_role_permission (role_id, permission_id, is_deleted) "
                            + "SELECT DISTINCT r.id, p.id, 0 "
                            + "FROM nx_admin_role r "
                            + "JOIN nx_admin_permission p ON p.permission_code = 'content_i8_write' AND p.status = 1 AND p.is_deleted = 0 "
                            + "WHERE r.status = 1 AND r.is_deleted = 0 "
                            + "AND (UPPER(r.role_code) IN ('SUPER_ADMIN', 'SUPERADMIN', 'CONTENT') "
                            + "  OR EXISTS (SELECT 1 FROM nx_admin_role_permission rp JOIN nx_admin_permission sp ON sp.id = rp.permission_id "
                            + "             WHERE rp.role_id = r.id AND rp.is_deleted = 0 AND sp.permission_code IN ('content_i4_write', 'content_i6_write') AND sp.is_deleted = 0))",
                    new Object[0]);
        } catch (Exception ex) {
            log.debug("Skipped I8 website RBAC bootstrap: {}", ex.getMessage());
        }
    }
}
