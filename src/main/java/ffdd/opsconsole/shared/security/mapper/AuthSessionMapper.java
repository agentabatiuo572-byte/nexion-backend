package ffdd.opsconsole.shared.security.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.shared.security.infrastructure.UserSessionEntity;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public interface AuthSessionMapper extends BaseMapper<UserSessionEntity> {
    @Select("""
            SELECT dau_recorded FROM nx_user_daily_active
             WHERE biz_date = #{date} AND user_id = #{userId}
            """)
    Boolean dailyActivityRecorded(@Param("date") LocalDate date, @Param("userId") Long userId);

    @Insert("""
            INSERT IGNORE INTO nx_user_daily_active (biz_date, user_id, first_seen_at, dau_recorded)
            VALUES (#{date}, #{userId}, #{seenAt}, 1)
            """)
    int recordDailyUserActivity(@Param("date") LocalDate date, @Param("userId") Long userId,
                                @Param("seenAt") LocalDateTime seenAt);

    @Update("""
            UPDATE nx_user_daily_active SET dau_recorded = 1
             WHERE biz_date = #{date} AND user_id = #{userId} AND dau_recorded = 0
            """)
    int claimDailyActivityEvent(@Param("date") LocalDate date, @Param("userId") Long userId);

    record SessionSummary(String sessionGroup,String installationId,Long appSessionVersion,boolean executionSupported,
                          long sessionCount,java.time.LocalDateTime lastActiveAt) { }
    @Select("SELECT session_group sessionGroup,installation_id installationId,app_session_version appSessionVersion,"
            +"execution_supported executionSupported,COUNT(*) sessionCount,MAX(last_active_at) lastActiveAt FROM nx_user_session "
            +"WHERE user_id=#{userId} AND is_deleted=0 AND revoked_at IS NULL AND session_ended_reason IS NULL "
            +"AND expires_at>NOW() "
            +"AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY) "
            +"AND (session_group='H5' OR (session_group='APP' AND EXISTS(SELECT 1 FROM nx_app_session_state a "
            +"WHERE a.user_id=nx_user_session.user_id AND a.app_session_version=nx_user_session.app_session_version "
            +"AND a.session_chain_id=nx_user_session.session_chain_id AND a.installation_id=nx_user_session.installation_id "
            +"AND a.execution_supported=nx_user_session.execution_supported))) "
            +"GROUP BY session_group,installation_id,app_session_version,execution_supported ORDER BY session_group,installation_id")
    List<SessionSummary> adminSessionSummary(@Param("userId") long userId,@Param("idleDays") int idleDays);
    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_security WHERE user_id=#{id} AND is_deleted=0 AND password_reset_required=1)")
    boolean passwordResetRequired(long id);
    @Select("SELECT id FROM nx_user WHERE id=#{userId} FOR UPDATE")
    @org.apache.ibatis.annotations.Options(flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long lockSecurityAccount(@Param("userId") long userId);

    @Update("UPDATE nx_user_session SET session_ended_reason=COALESCE(session_ended_reason,#{reason}) WHERE user_id=#{userId}")
    int endAllChains(@Param("userId") long userId, @Param("reason") String reason);

    @Select("SELECT COUNT(*) FROM nx_user_session WHERE user_id=#{userId} AND session_group='APP' "
            + "AND session_ended_reason IS NULL AND revoked_at IS NULL AND is_deleted=0 "
            + "AND session_chain_id<>(SELECT session_chain_id FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} LIMIT 1 FOR UPDATE) FOR UPDATE")
    int countAppOutsideChain(@Param("userId") long userId, @Param("sessionId") String sessionId);

    @Update("UPDATE nx_user_session SET session_ended_reason=COALESCE(session_ended_reason,'SECURITY_REVOKED') "
            + "WHERE user_id=#{userId} AND session_chain_id<>(SELECT session_chain_id FROM "
            + "(SELECT session_chain_id FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} LIMIT 1) current_chain)")
    int endOtherChains(@Param("userId") long userId, @Param("sessionId") String sessionId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    @org.apache.ibatis.annotations.Options(flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long lockAccount(@Param("userId") long userId);

    @Select("SELECT * FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND is_deleted=0")
    UserSessionEntity findSession(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} AND is_deleted=0")
    UserSessionEntity findOwnedSession(@Param("sessionId") String sessionId, @Param("userId") long userId);

    @org.apache.ibatis.annotations.Insert("INSERT IGNORE INTO nx_app_session_state(user_id,app_session_version) VALUES(#{userId},0)")
    int initializeAppState(@Param("userId") long userId);

    @Select("SELECT app_session_version FROM nx_app_session_state WHERE user_id=#{userId} FOR UPDATE")
    Long lockAppVersion(@Param("userId") long userId);

    @Select("SELECT installation_id FROM nx_app_session_state WHERE user_id=#{userId} FOR UPDATE")
    String appInstallation(@Param("userId") long userId);

    @Update("""
        UPDATE nx_app_session_state SET app_session_version=#{version},session_chain_id=#{chainId},
          installation_id=#{installationId},execution_supported=#{executionSupported}
        WHERE user_id=#{userId}
        """)
    int advanceAppState(@Param("userId") long userId, @Param("version") long version,
            @Param("chainId") String chainId, @Param("installationId") String installationId,
            @Param("executionSupported") boolean executionSupported);

    default int replaceAppSessions(long userId) {
        return replaceSessions(userId, "APP", "APP_REPLACED");
    }

    default int replaceH5Sessions(long userId) {
        return replaceSessions(userId, "H5", "APP_REPLACED");
    }

    @Update("""
        UPDATE nx_user_session SET revoked_at=COALESCE(revoked_at,NOW()),
          session_ended_reason=#{reason},updated_at=NOW()
        WHERE user_id=#{userId} AND session_group=#{group} AND is_deleted=0
          AND session_ended_reason IS NULL
        """)
    int replaceSessions(@Param("userId") long userId, @Param("group") String group,
            @Param("reason") String reason);

    @Update("UPDATE nx_user_session SET session_ended_reason=#{reason} WHERE session_chain_id=#{chainId} AND session_ended_reason IS NULL")
    int endChain(@Param("chainId") String chainId, @Param("reason") String reason);

    String FIXED_CONTEXT_MATCH = "(session_group='H5' OR (session_group='APP' AND EXISTS (SELECT 1 FROM nx_app_session_state a "
            + "WHERE a.user_id=nx_user_session.user_id AND a.app_session_version=nx_user_session.app_session_version "
            + "AND a.session_chain_id=nx_user_session.session_chain_id AND a.installation_id=nx_user_session.installation_id AND a.execution_supported=nx_user_session.execution_supported";
    String FIXED_CONTEXT = FIXED_CONTEXT_MATCH + " FOR UPDATE)))";
    String READ_FIXED_CONTEXT = FIXED_CONTEXT_MATCH + ")))";
    String READ_SESSION_CONTEXT = "refresh_token_id=#{sessionId} AND user_id=#{userId} AND is_deleted=0 "
            + "AND session_ended_reason IS NULL AND " + FIXED_CONTEXT_MATCH + ")))";
    String LIVE_SESSION = "revoked_at IS NULL AND expires_at>NOW() "
            + "AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)";
    String RECENT_ROTATION = "rotation_redeemed_at>DATE_SUB(NOW(),INTERVAL 10 SECOND)";

    @Select("SELECT app_session_version,installation_id FROM nx_user_session "
            + "WHERE user_id=#{userId} AND session_group='APP' AND is_deleted=0 AND session_ended_reason IS NULL "
            + "AND " + LIVE_SESSION + " AND " + READ_FIXED_CONTEXT + " LIMIT 1")
    UserSessionEntity findLiveAppSession(@Param("userId") long userId, @Param("idleDays") int idleDays);

    @Select("""
        SELECT a.user_id FROM nx_app_session_state a
        JOIN nx_user u ON u.id=a.user_id AND u.status='ACTIVE' AND u.is_deleted=0 AND u.sandbox=#{sandbox}
        WHERE a.user_id>#{after}
          AND EXISTS(SELECT 1 FROM nx_user_session WHERE user_id=a.user_id AND session_group='APP'
            AND session_chain_id=a.session_chain_id AND app_session_version=a.app_session_version
            AND installation_id=a.installation_id AND execution_supported=a.execution_supported
            AND is_deleted=0 AND session_ended_reason IS NULL AND
            """ + LIVE_SESSION + """
          )
          AND EXISTS(SELECT 1 FROM nx_user_session WHERE user_id=a.user_id AND session_group='H5'
            AND is_deleted=0 AND session_ended_reason IS NULL AND
            """ + LIVE_SESSION + """
          )
        ORDER BY a.user_id LIMIT 100
        """)
    List<Long> legacyDualSurfaceAccounts(@Param("after") long after, @Param("sandbox") boolean sandbox,
            @Param("idleDays") int idleDays);

    @Select("""
        WITH live AS (
          SELECT user_id,session_group,session_chain_id,login_attempt_id FROM nx_user_session
          WHERE user_id=#{userId} AND is_deleted=0 AND session_ended_reason IS NULL AND
          """ + LIVE_SESSION + " AND " + READ_FIXED_CONTEXT + """
        )
        SELECT live.session_group FROM live
        JOIN nx_app_login_attempt attempt ON attempt.attempt_id=live.login_attempt_id AND attempt.user_id=live.user_id
        JOIN nx_user_session original ON original.refresh_token_id=attempt.session_id
          AND original.user_id=live.user_id AND original.session_chain_id=live.session_chain_id
        GROUP BY live.session_group
        ORDER BY MAX(original.id) DESC
        """)
    List<String> liveSurfacesByLogin(@Param("userId") long userId, @Param("idleDays") int idleDays);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_session WHERE " + READ_SESSION_CONTEXT
            + " AND (" + LIVE_SESSION + " OR (" + RECENT_ROTATION + " AND rotated_to_id IS NOT NULL"
            + " AND EXISTS(SELECT 1 FROM nx_user_session live WHERE live.user_id=nx_user_session.user_id"
            + " AND live.session_chain_id=nx_user_session.session_chain_id AND live.is_deleted=0"
            + " AND live.session_ended_reason IS NULL AND " + LIVE_SESSION + "))))")
    boolean isReadableUserSession(@Param("sessionId") String sessionId, @Param("userId") Long userId,
            @Param("idleDays") int idleDays);

    @Update("UPDATE nx_user_session SET recent_online_at=GREATEST(COALESCE(recent_online_at,created_at),NOW(6)) WHERE "
            + READ_SESSION_CONTEXT + " AND " + LIVE_SESSION)
    int touchOnlineUserSession(@Param("sessionId") String sessionId, @Param("userId") long userId,
            @Param("idleDays") int idleDays);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_session WHERE " + READ_SESSION_CONTEXT
            + " AND session_group='H5' AND " + LIVE_SESSION + ")")
    boolean isLiveH5UserSession(@Param("sessionId") String sessionId, @Param("userId") long userId,
            @Param("idleDays") int idleDays);

    @Select("SELECT EXISTS(SELECT 1 FROM nx_user_session WHERE " + READ_SESSION_CONTEXT + " AND " + LIVE_SESSION
            + " AND EXISTS(SELECT 1 FROM nx_user_session prior WHERE prior.refresh_token_id=#{previousSessionId}"
            + " AND prior.user_id=nx_user_session.user_id AND prior.session_chain_id=nx_user_session.session_chain_id"
            + " AND prior.session_group=nx_user_session.session_group AND prior.rotated_to_id=nx_user_session.refresh_token_id"
            + " AND prior.is_deleted=0 AND prior.session_ended_reason IS NULL AND " + RECENT_ROTATION + "))")
    boolean isActiveRefreshSuccessor(@Param("previousSessionId") String previousSessionId,
            @Param("sessionId") String sessionId, @Param("userId") Long userId, @Param("idleDays") int idleDays);

    @Select("SELECT COUNT(*) FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} "
            + "AND is_deleted=0 AND session_ended_reason IS NULL AND " + FIXED_CONTEXT + " FOR UPDATE")
    int countFixedContext(@Param("sessionId") String sessionId, @Param("userId") long userId);

    @Select("SELECT * FROM nx_user_session WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} "
            + "AND is_deleted=0 AND session_ended_reason IS NULL AND " + FIXED_CONTEXT
            + " AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)"
            + " AND ((revoked_at IS NULL AND expires_at>NOW()) "
            + "OR (rotation_redeemed_at>DATE_SUB(NOW(),INTERVAL 10 SECOND) "
            + "AND EXISTS(SELECT 1 FROM nx_user_session live WHERE live.user_id=nx_user_session.user_id "
            + "AND live.session_chain_id=nx_user_session.session_chain_id AND live.revoked_at IS NULL "
            + "AND live.is_deleted=0 AND live.expires_at>NOW() FOR UPDATE))) FOR UPDATE")
    UserSessionEntity findAuthorizedSession(@Param("sessionId") String sessionId, @Param("userId") long userId, @Param("idleDays") int idleDays);

    @Select("SELECT COUNT(*) FROM nx_user_session WHERE user_id=#{userId} AND installation_id=#{installationId} "
            + "AND session_group='APP' AND execution_supported=1 AND revoked_at IS NULL AND is_deleted=0 "
            + "AND expires_at>NOW() "
            + "AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY) "
            + "AND session_ended_reason IS NULL AND " + FIXED_CONTEXT + " FOR UPDATE")
    int countExecutionOwner(@Param("userId") long userId, @Param("installationId") String installationId, @Param("idleDays") int idleDays);

    // The connection pool sets the MySQL session clock to the storage zone of nx_user_session.
    @Select("""
            SELECT * FROM nx_user_session
             WHERE user_id=#{userId}
               AND session_chain_id=(SELECT session_chain_id FROM nx_user_session
                     WHERE user_id=#{userId} AND refresh_token_id=#{currentSessionId} AND is_deleted=0 LIMIT 1)
               AND revoked_at IS NULL AND expires_at>NOW() AND is_deleted=0
               AND session_ended_reason IS NULL
               AND COALESCE(last_active_at,updated_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
               AND """ + READ_FIXED_CONTEXT + """
             ORDER BY id DESC LIMIT 1
            """)
    UserSessionEntity currentUserSession(@Param("userId") Long userId,
            @Param("currentSessionId") String currentSessionId, @Param("idleDays") int idleDays);

    @Select("""
            WITH valid AS (
              SELECT *, COALESCE(last_active_at,updated_at,created_at) AS activity,
                     CASE WHEN installation_id IS NULL OR TRIM(installation_id)=''
                          THEN CONCAT('EMPTY:',session_group,':',BINARY COALESCE(session_chain_id,refresh_token_id))
                          ELSE CONCAT('INSTALL:',session_group,':',BINARY installation_id)
                     END AS group_key
                FROM nx_user_session
               WHERE user_id=#{userId} AND is_deleted=0 AND revoked_at IS NULL
                 AND session_ended_reason IS NULL AND expires_at>NOW()
                 AND COALESCE(last_active_at,updated_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
                 AND """ + READ_FIXED_CONTEXT + """
            ), ranked AS (
              SELECT valid.*,
                     ROW_NUMBER() OVER (PARTITION BY group_key ORDER BY activity DESC,id DESC) AS group_rank
                FROM valid
            )
            SELECT * FROM ranked
             WHERE group_rank=1
               AND (#{beforeId} IS NULL OR id < #{beforeId})
               AND (#{includeCurrent}=TRUE OR #{currentGroupKey} IS NULL
                    OR BINARY group_key <> BINARY #{currentGroupKey})
             ORDER BY CASE WHEN #{includeCurrent}=TRUE AND #{currentGroupKey} IS NOT NULL
                             AND BINARY group_key = BINARY #{currentGroupKey} THEN 0 ELSE 1 END,
                      id DESC
             LIMIT #{limit}
            """)
    List<UserSessionEntity> pageSessionGroups(@Param("userId") long userId, @Param("idleDays") int idleDays,
            @Param("beforeId") Long beforeId, @Param("includeCurrent") boolean includeCurrent,
            @Param("currentGroupKey") String currentGroupKey, @Param("limit") int limit);

    @Select("""
            SELECT * FROM nx_user_session
             WHERE user_id=#{userId}
               AND session_chain_id<>(SELECT session_chain_id FROM nx_user_session
                     WHERE user_id=#{userId} AND refresh_token_id=#{currentSessionId} AND is_deleted=0 LIMIT 1)
               AND revoked_at IS NULL AND expires_at>NOW() AND is_deleted=0
               AND COALESCE(last_active_at,updated_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
               AND (#{beforeId} IS NULL OR id < #{beforeId})
             ORDER BY id DESC LIMIT 21
            """)
    List<UserSessionEntity> pageOtherUserSessions(@Param("userId") Long userId,
            @Param("currentSessionId") String currentSessionId, @Param("idleDays") int idleDays,
            @Param("beforeId") Long beforeId);

    @Select("""
            SELECT COUNT(1) FROM nx_user_session current_session
              JOIN nx_user_session target_session
                ON target_session.user_id=current_session.user_id
               AND target_session.session_chain_id=current_session.session_chain_id
             WHERE current_session.user_id=#{userId}
               AND current_session.refresh_token_id=#{currentSessionId}
               AND target_session.refresh_token_id=#{targetSessionId}
               AND current_session.is_deleted=0 AND target_session.is_deleted=0
            """)
    int countSameUserSessionChain(@Param("userId") Long userId,
            @Param("currentSessionId") String currentSessionId,
            @Param("targetSessionId") String targetSessionId);

    @Select("SELECT * FROM nx_user_session WHERE refresh_token_id=#{refreshTokenId} AND is_deleted=0 LIMIT 1 FOR UPDATE")
    UserSessionEntity findRefreshForUpdate(@Param("refreshTokenId") String refreshTokenId);

    @Update("""
            UPDATE nx_user_session
               SET rotated_to_id=#{rotatedToId},rotation_redeemed_at=NOW(),revoked_at=NOW(),updated_at=NOW()
             WHERE id=#{id} AND rotation_redeemed_at IS NULL AND revoked_at IS NULL AND is_deleted=0
            """)
    int markRefreshRotated(
            @Param("id") Long id,
            @Param("rotatedToId") String rotatedToId);

    @Update("UPDATE nx_user_session SET revoked_at=COALESCE(revoked_at,NOW()),updated_at=NOW() WHERE session_chain_id=#{chainId} AND is_deleted=0")
    int revokeRefreshChain(@Param("chainId") String chainId);
    @Select("""
            SELECT COUNT(1)
              FROM nx_user_session
             WHERE refresh_token_id = #{sessionId}
               AND user_id = #{userId}
               AND revoked_at IS NULL
               AND expires_at > NOW()
               AND is_deleted = 0
            """)
    int countActiveUserSession(@Param("sessionId") String sessionId, @Param("userId") Long userId);

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    default int touchActiveUserSession(String sessionId, Long userId, int idleDays) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Session activity requires a transaction");
        }
        if (lockAccount(userId) == null || countFixedContext(sessionId, userId) == 0) return 0;
        // Re-evaluate deadlines in a fresh statement after acquiring the unique-token row lock.
        return touchLockedActiveUserSession(sessionId, userId, idleDays);
    }

    @Update("""
            UPDATE nx_user_session SET updated_at=updated_at
             WHERE refresh_token_id=#{sessionId} AND user_id=#{userId}
               AND revoked_at IS NULL AND is_deleted=0
            """)
    int lockActiveUserSession(@Param("sessionId") String sessionId, @Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_session
               SET last_active_at=NOW(),updated_at=NOW(),
                   recent_online_at=GREATEST(COALESCE(recent_online_at,created_at),NOW(6))
             WHERE refresh_token_id=#{sessionId}
               AND user_id=#{userId}
               AND revoked_at IS NULL
               AND expires_at>NOW()
               AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
               AND is_deleted=0
            """)
    int touchLockedActiveUserSession(
            @Param("sessionId") String sessionId,
            @Param("userId") Long userId,
            @Param("idleDays") int idleDays);

    // Access requests already in flight when another H5 tab rotates the shared
    // cookie may still carry the previous bearer. The grace is bounded and
    // requires a live successor in the same chain; logout/reuse revokes it.
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    default int touchRecentlyRotatedUserSession(String sessionId, Long userId, int idleDays) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Session grace requires a transaction");
        }
        if (lockAccount(userId) == null || countFixedContext(sessionId, userId) == 0) return 0;
        UserSessionEntity issued = findRecentUserSessionRotation(sessionId, userId);
        if (issued == null) return 0;
        // Only the matching live row is locked. READ_COMMITTED releases nonmatching
        // UPDATE locks when a concurrent refresh retires a candidate.
        for (int attempt = 0; attempt < 3; attempt++) {
            Long liveId = findActiveUserSessionInChain(issued.getSessionChainId(), userId, idleDays);
            if (liveId == null) return 0;
            if (lockRotatedSuccessor(liveId, userId, issued.getSessionChainId()) == 0) continue;
            // NOW() is fixed at statement start. Acquire the live lock without
            // touching activity, then check expiry/idle in a fresh statement after waiting.
            int touched = touchRotatedSuccessor(liveId, userId, issued.getSessionChainId(),
                    issued.getRotationRedeemedAt(), idleDays);
            if (touched == 0) return 0; // Never relocate while holding a matched live lock.
            // UPDATE clears MyBatis's local cache. Recheck the issuer after any
            // lock wait, while revocation of the live row cannot commit.
            UserSessionEntity confirmed = findRecentUserSessionRotation(sessionId, userId);
            if (confirmed != null && java.util.Objects.equals(
                    issued.getSessionChainId(), confirmed.getSessionChainId())) return touched;
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return 0;
        }
        if (findRecentUserSessionRotation(sessionId, userId) == null) return 0;
        throw new ConcurrencyFailureException("Session rotation changed during authentication");
    }

    @Select("""
            SELECT * FROM nx_user_session
             WHERE refresh_token_id=#{sessionId} AND user_id=#{userId} AND is_deleted=0
               AND rotation_redeemed_at>DATE_SUB(NOW(),INTERVAL 10 SECOND)
               AND rotated_to_id IS NOT NULL
            """)
    UserSessionEntity findRecentUserSessionRotation(@Param("sessionId") String sessionId, @Param("userId") Long userId);

    @Select("""
            SELECT id FROM nx_user_session
             WHERE session_chain_id=#{chainId} AND user_id=#{userId} AND revoked_at IS NULL AND is_deleted=0
               AND expires_at>NOW()
               AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
             ORDER BY id DESC LIMIT 1
            """)
    Long findActiveUserSessionInChain(@Param("chainId") String chainId, @Param("userId") Long userId,
            @Param("idleDays") int idleDays);

    @Update("""
            UPDATE nx_user_session SET updated_at=updated_at
             WHERE id=#{id} AND user_id=#{userId} AND session_chain_id=#{chainId}
               AND revoked_at IS NULL AND is_deleted=0
            """)
    int lockRotatedSuccessor(@Param("id") Long id, @Param("userId") Long userId, @Param("chainId") String chainId);

    @Update("""
            UPDATE nx_user_session
               SET last_active_at=NOW(),updated_at=NOW(),
                   recent_online_at=GREATEST(COALESCE(recent_online_at,created_at),NOW(6))
             WHERE id=#{id} AND user_id=#{userId} AND session_chain_id=#{chainId}
               AND #{redeemedAt}>DATE_SUB(NOW(),INTERVAL 10 SECOND)
               AND revoked_at IS NULL AND is_deleted=0
               AND expires_at>NOW()
               AND COALESCE(last_active_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
            """)
    int touchRotatedSuccessor(@Param("id") Long id, @Param("userId") Long userId, @Param("chainId") String chainId,
            @Param("redeemedAt") java.time.LocalDateTime redeemedAt, @Param("idleDays") int idleDays);

    @Select("""
            SELECT *
              FROM nx_user_session
             WHERE user_id=#{userId}
               AND revoked_at IS NULL
               AND expires_at>NOW()
               AND COALESCE(last_active_at,updated_at,created_at)>DATE_SUB(NOW(),INTERVAL #{idleDays} DAY)
               AND is_deleted=0
             ORDER BY COALESCE(last_active_at,updated_at,created_at) DESC,id DESC
            """)
    List<UserSessionEntity> listActiveUserSessions(
            @Param("userId") Long userId,
            @Param("idleDays") int idleDays);

    @Update("""
            UPDATE nx_user_session live
              JOIN nx_user_session target
                ON target.session_chain_id=live.session_chain_id AND target.user_id=live.user_id
               SET live.revoked_at=NOW(),live.updated_at=NOW()
             WHERE target.user_id=#{userId} AND target.refresh_token_id=#{sessionId}
               AND target.is_deleted=0
               AND live.revoked_at IS NULL AND live.expires_at>NOW() AND live.is_deleted=0
            """)
    int revokeOwnedUserSession(@Param("userId") Long userId, @Param("sessionId") String sessionId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at=NOW(),updated_at=NOW()
             WHERE user_id=#{userId}
               AND session_chain_id<>(SELECT session_chain_id FROM (
                     SELECT session_chain_id FROM nx_user_session
                      WHERE user_id=#{userId} AND refresh_token_id=#{currentSessionId} AND is_deleted=0 LIMIT 1
                   ) current_chain)
               AND revoked_at IS NULL AND expires_at>NOW() AND is_deleted=0
            """)
    int revokeOtherUserSessions(
            @Param("userId") Long userId,
            @Param("currentSessionId") String currentSessionId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at=COALESCE(revoked_at,NOW()),updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0
            """)
    int revokeAllUserSessions(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at=COALESCE(revoked_at,NOW()),updated_at=NOW()
             WHERE user_id=#{userId} AND session_group=#{sessionGroup}
               AND BINARY installation_id = BINARY #{installationId}
               AND is_deleted=0 AND revoked_at IS NULL
            """)
    int revokeInstallationGroup(@Param("userId") long userId, @Param("sessionGroup") String sessionGroup,
            @Param("installationId") String installationId);

    @Update("""
            UPDATE nx_user_session
               SET session_ended_reason=COALESCE(session_ended_reason,'SECURITY_REVOKED')
             WHERE user_id=#{userId} AND session_group=#{sessionGroup}
               AND BINARY installation_id = BINARY #{installationId}
               AND is_deleted=0
            """)
    int endInstallationGroup(@Param("userId") long userId, @Param("sessionGroup") String sessionGroup,
            @Param("installationId") String installationId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at=COALESCE(revoked_at,NOW()),updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0 AND revoked_at IS NULL AND expires_at>NOW()
               AND NOT (session_group=#{sessionGroup} AND BINARY installation_id = BINARY #{installationId})
            """)
    int revokeOtherInstallationGroups(@Param("userId") long userId, @Param("sessionGroup") String sessionGroup,
            @Param("installationId") String installationId);

    @Update("""
            UPDATE nx_user_session
               SET session_ended_reason=COALESCE(session_ended_reason,'SECURITY_REVOKED')
             WHERE user_id=#{userId} AND is_deleted=0
               AND NOT (session_group=#{sessionGroup} AND BINARY installation_id = BINARY #{installationId})
            """)
    int endOtherInstallationGroups(@Param("userId") long userId, @Param("sessionGroup") String sessionGroup,
            @Param("installationId") String installationId);

    @Select("""
            SELECT COUNT(*) FROM nx_user_session
             WHERE user_id=#{userId} AND session_group='APP' AND is_deleted=0
               AND revoked_at IS NULL AND expires_at>NOW() AND session_ended_reason IS NULL
               AND NOT (session_group=#{sessionGroup} AND BINARY installation_id = BINARY #{installationId})
               FOR UPDATE
            """)
    int countAppOutsideInstallationGroup(@Param("userId") long userId, @Param("sessionGroup") String sessionGroup,
            @Param("installationId") String installationId);

    @Select("""
            SELECT COUNT(*) FROM nx_user_session
             WHERE user_id=#{userId} AND session_group='APP' AND is_deleted=0
               AND revoked_at IS NULL AND expires_at>NOW() AND session_ended_reason IS NULL
               AND BINARY installation_id = BINARY #{installationId}
               AND """ + FIXED_CONTEXT + """
               FOR UPDATE
            """)
    int countFixedAppContextInInstallationGroup(@Param("userId") long userId,
            @Param("installationId") String installationId);

    @Select("""
            SELECT COUNT(*) FROM nx_user_session
             WHERE user_id=#{userId} AND session_group='APP' AND is_deleted=0
               AND revoked_at IS NULL AND expires_at>NOW() AND session_ended_reason IS NULL
               AND session_chain_id=#{chainId}
               AND """ + FIXED_CONTEXT + """
               FOR UPDATE
            """)
    int countFixedAppContextInChain(@Param("userId") long userId, @Param("chainId") String chainId);
}
