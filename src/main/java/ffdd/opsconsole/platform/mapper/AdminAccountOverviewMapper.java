package ffdd.opsconsole.platform.mapper;

import ffdd.opsconsole.auth.infrastructure.AdminEntity;
import ffdd.opsconsole.platform.infrastructure.AdminAccountStateEntity;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/** Read-only A1 projections. Mutations keep their individual authoritative reads. */
public interface AdminAccountOverviewMapper {
    @Getter
    @Setter
    class AccountRow extends AdminEntity {
        private String roleCode;
        private AdminAccountStateEntity state;
    }

    @Select("""
            SELECT a.id, a.username, a.nickname, a.`alias`, a.created_at AS createdAt, a.email,
                   a.super_admin AS superAdmin, a.status, a.version,
                   roles.role_code AS roleCode, s.tfa_required, s.tfa_secret_encrypted, s.tfa_bound_at,
                   s.tfa_reset_at, s.last_login_at, s.credential_delivery_status,
                   s.avatar_asset_id, s.avatar_version, s.avatar_gender
              FROM nx_admin a
              LEFT JOIN nx_admin_account_state s ON s.admin_id = a.id AND s.is_deleted = 0
              LEFT JOIN (
                  SELECT rr.admin_id, r.role_code,
                         ROW_NUMBER() OVER (PARTITION BY rr.admin_id ORDER BY rr.updated_at DESC, rr.id DESC) AS rn
                    FROM nx_admin_role_relation rr
                    JOIN nx_admin_role r ON r.id = rr.role_id AND r.status = 1 AND r.is_deleted = 0
                   WHERE rr.is_deleted = 0
              ) roles ON roles.admin_id = a.id AND roles.rn = 1
             WHERE a.is_deleted = 0
             ORDER BY a.id
            """)
    @Results({
            @Result(column = "tfa_required", property = "state.tfaRequired"),
            @Result(column = "tfa_secret_encrypted", property = "state.tfaSecretEncrypted"),
            @Result(column = "tfa_bound_at", property = "state.tfaBoundAt"),
            @Result(column = "tfa_reset_at", property = "state.tfaResetAt"),
            @Result(column = "last_login_at", property = "state.lastLoginAt"),
            @Result(column = "credential_delivery_status", property = "state.credentialDeliveryStatus"),
            @Result(column = "avatar_asset_id", property = "state.avatarAssetId"),
            @Result(column = "avatar_version", property = "state.avatarVersion"),
            @Result(column = "avatar_gender", property = "state.avatarGender")
    })
    List<AccountRow> accounts();

    @Select("""
            <script>
            SELECT resource_id AS resourceId, actor_id AS actorId, actor_type AS actorType, actor_username AS actorUsername,
                   detail_json AS detailJson, created_at AS createdAt
              FROM (
                  SELECT resource_id, actor_id, actor_type, actor_username, detail_json, created_at,
                         ROW_NUMBER() OVER (PARTITION BY resource_id ORDER BY id DESC) AS rn
                    FROM nx_audit_log
                   WHERE is_deleted = 0 AND resource_type = 'A1_ADMIN_ACCOUNT'
                     AND action LIKE '%A1_OPERATOR_ROLE_CHANGED%'
                     AND resource_id IN
                     <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              ) history
             WHERE rn &lt;= 20
             ORDER BY resource_id, rn
            </script>
            """)
    List<AuditLogRecord> roleHistory(@Param("ids") List<String> ids);
}
