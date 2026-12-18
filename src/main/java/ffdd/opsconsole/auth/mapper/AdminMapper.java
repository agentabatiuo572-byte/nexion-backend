package ffdd.opsconsole.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.auth.infrastructure.AdminEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.Collection;
import java.util.List;

public interface AdminMapper extends BaseMapper<AdminEntity> {
    @Select("""
            <script>
            SELECT username, COALESCE(NULLIF(nickname,''), NULLIF(username,'')) AS displayName
              FROM nx_admin
             WHERE is_deleted=0
               AND username IN
               <foreach collection="usernames" item="username" open="(" separator="," close=")">#{username}</foreach>
            </script>
            """)
    List<AdminDisplayName> findDisplayNamesByUsernames(@Param("usernames") Collection<String> usernames);

    record AdminDisplayName(String username, String displayName) { }

    @Select("""
            <script>
            SELECT id, COALESCE(NULLIF(nickname,''), NULLIF(username,'')) AS displayName
              FROM nx_admin
             WHERE is_deleted=0
               AND id IN
               <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<AdminIdDisplayName> findDisplayNamesByIds(@Param("ids") Collection<Long> ids);

    record AdminIdDisplayName(Long id, String displayName) { }

    @Select("""
            <script>
            SELECT id, username, COALESCE(NULLIF(nickname,''), NULLIF(username,'')) AS displayName, `alias`
              FROM nx_admin
             WHERE is_deleted=0
               AND id IN
               <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<AdminIdIdentity> findIdentitiesByIds(@Param("ids") Collection<Long> ids);

    /** Display name keeps the repository-wide nickname-before-username order. */
    record AdminIdIdentity(Long id, String username, String displayName, String alias) { }

    @Select("""
            <script>
            SELECT username, COALESCE(NULLIF(nickname,''), NULLIF(username,'')) AS displayName
              FROM nx_admin
             WHERE is_deleted=0
               AND username IN
               <foreach collection="usernames" item="username" open="(" separator="," close=")">#{username}</foreach>
            </script>
            """)
    List<H8DisplayName> findH8DisplayNamesByUsernames(@Param("usernames") Collection<String> usernames);

    record H8DisplayName(String username, String displayName) { }

    @Select("SELECT id FROM nx_admin WHERE username=#{username} LIMIT 1")
    Long findIdByUsername(@Param("username") String username);

    @Select("SELECT * FROM nx_admin WHERE id=#{adminId} AND is_deleted=0 FOR UPDATE")
    AdminEntity selectActiveForUpdate(@Param("adminId") Long adminId);

    @Select("SELECT id FROM nx_admin WHERE active_alias = LOWER(#{alias})")
    Long findActiveAliasOwner(@Param("alias") String alias);

    @Update("UPDATE nx_admin SET `alias`=#{alias}, updated_at=updated_at WHERE id=#{adminId} AND is_deleted=0")
    int updateAlias(@Param("adminId") Long adminId, @Param("alias") String alias);

    @Update("UPDATE nx_admin SET version=version+1, updated_at=NOW() WHERE id=#{adminId} AND is_deleted=0")
    int touchVersion(@Param("adminId") Long adminId);

    @Update("""
            UPDATE nx_admin
               SET status=#{status}, version=version+1, updated_at=NOW()
             WHERE id=#{adminId} AND version=#{expectedVersion} AND is_deleted=0
            """)
    int updateStatusIfVersion(
            @Param("adminId") Long adminId,
            @Param("expectedVersion") long expectedVersion,
            @Param("status") int status);

    @Update("""
            UPDATE nx_admin
               SET username_since=IF(username=#{username}, username_since, NOW(6)),
                   username=#{username}, nickname=#{nickname}, email=#{email}, version=version+1, updated_at=NOW()
             WHERE id=#{adminId} AND version=#{expectedVersion} AND is_deleted=0
            """)
    int updateProfileIfVersion(
            @Param("adminId") Long adminId,
            @Param("expectedVersion") long expectedVersion,
            @Param("username") String username,
            @Param("nickname") String nickname,
            @Param("email") String email);

    @Update("""
            UPDATE nx_admin
               SET super_admin=#{superAdmin}, version=version+1, updated_at=NOW()
             WHERE id=#{adminId} AND version=#{expectedVersion} AND is_deleted=0
            """)
    int updateRoleIfVersion(
            @Param("adminId") Long adminId,
            @Param("expectedVersion") long expectedVersion,
            @Param("superAdmin") int superAdmin);

    @Update("""
            UPDATE nx_admin
               SET password_hash=#{passwordHash}, version=version+1, updated_at=NOW()
             WHERE id=#{adminId} AND version=#{expectedVersion} AND is_deleted=0
            """)
    int updatePasswordIfVersion(
            @Param("adminId") Long adminId,
            @Param("expectedVersion") long expectedVersion,
            @Param("passwordHash") String passwordHash);

    @Update("""
            UPDATE nx_admin
               SET version=version+1, updated_at=NOW()
             WHERE id=#{adminId} AND version=#{expectedVersion} AND is_deleted=0
            """)
    int incrementVersionIfVersion(@Param("adminId") Long adminId, @Param("expectedVersion") long expectedVersion);
}
