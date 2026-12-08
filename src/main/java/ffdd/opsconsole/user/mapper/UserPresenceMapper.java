package ffdd.opsconsole.user.mapper;

import ffdd.opsconsole.shared.security.mapper.AuthSessionMapper;
import ffdd.opsconsole.user.domain.UserPresenceView.Window;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface UserPresenceMapper {
    String LAST_SEEN = "COALESCE(recent_online_at,last_active_at,created_at)";
    String LIVE = "revoked_at IS NULL AND session_ended_reason IS NULL AND expires_at > #{window.at} "
            + "AND COALESCE(last_active_at,created_at) > DATE_SUB(#{window.at}, INTERVAL #{window.idleDays} DAY) "
            + "AND " + AuthSessionMapper.READ_FIXED_CONTEXT;
    String ONLINE = "(" + LIVE + " AND " + LAST_SEEN + " >= DATE_SUB(#{window.at}, INTERVAL 120 SECOND))";
    // Legacy names use the same system-segment rule as SessionClient.
    String CLIENT = """
            CASE
              WHEN session_group='H5' THEN 'H5'
              WHEN session_group='APP' THEN COALESCE(client_platform, CASE
                TRIM(LEADING ' · ' FROM REGEXP_SUBSTR(device_name,'(^| · )(iOS|Android)',1,1,'c'))
                WHEN 'iOS' THEN 'IOS'
                WHEN 'Android' THEN 'ANDROID'
                ELSE 'APP_UNKNOWN' END)
            END
            """;
    String ONLINE_USER = "FROM nx_user_session WHERE user_id=u.id AND is_deleted=0 AND " + ONLINE;
    String PROFILE_PRESENCE_FILTER = """
              <choose>
                <when test='presence == "OFFLINE"'>
                  AND NOT EXISTS (SELECT 1
            """ + ONLINE_USER + """
                  )
                </when>
                <when test='presence == "ONLINE"'>
                  AND EXISTS (SELECT 1
            """ + ONLINE_USER + """
                  )
                </when>
                <otherwise>
                  AND (SELECT
            """ + CLIENT + ONLINE_USER + " ORDER BY " + LAST_SEEN + " DESC,id DESC LIMIT 1) = SUBSTRING(#{presence},8)" + """
                </otherwise>
              </choose>
            """;

    @Select("""
            <script>
            WITH sessions AS (
              SELECT id,user_id,device_name,
            """ + CLIENT + " AS client," + LAST_SEEN + " AS lastSeenAt,(" + LIVE + ") AS loggedIn," + ONLINE + """
                  AS online
              FROM nx_user_session WHERE is_deleted=0 AND user_id IN
              <foreach collection='ids' item='id' open='(' close=')' separator=','>#{id}</foreach>
            ),
            ranked AS (
              SELECT user_id,client,device_name,lastSeenAt,loggedIn,online,
                     ROW_NUMBER() OVER(PARTITION BY user_id ORDER BY online DESC,loggedIn DESC,lastSeenAt DESC,id DESC) AS recencyRank,
                     SUM(CASE WHEN online AND client='H5' THEN 1 ELSE 0 END) OVER(PARTITION BY user_id) AS onlineH5,
                     SUM(CASE WHEN loggedIn AND client='H5' THEN 1 ELSE 0 END) OVER(PARTITION BY user_id) AS loggedInH5
              FROM sessions
            )
            SELECT user_id AS userId,client,device_name AS deviceName,lastSeenAt,loggedIn,online,
                   CASE WHEN client='H5' AND online THEN onlineH5
                        WHEN client='H5' AND loggedIn THEN loggedInH5 ELSE 0 END AS h5Sessions
              FROM ranked WHERE recencyRank=1
            </script>
            """)
    List<PresenceRow> profiles(@Param("ids") List<Long> ids, @Param("window") Window window);

    record PresenceRow(long userId, String client, String deviceName, LocalDateTime lastSeenAt,
                       boolean loggedIn, boolean online, long h5Sessions) {}

    @Select("""
            WITH online_users AS (
              SELECT
            """ + CLIENT + " AS client, ROW_NUMBER() OVER(PARTITION BY user_id ORDER BY " + LAST_SEEN + """
                   DESC,nx_user_session.id DESC) AS recencyRank
                FROM nx_user_session
               WHERE is_deleted=0 AND EXISTS (SELECT 1 FROM nx_user u WHERE u.id=nx_user_session.user_id
                                              AND u.is_deleted=0 AND COALESCE(u.sandbox,0)=0) AND
            """ + ONLINE + """
            )
            SELECT COUNT(*) AS online,
                   COUNT(CASE WHEN client='IOS' THEN 1 END) AS ios,
                   COUNT(CASE WHEN client='ANDROID' THEN 1 END) AS android,
                   COUNT(CASE WHEN client='H5' THEN 1 END) AS h5,
                   COUNT(CASE WHEN client='APP_UNKNOWN' THEN 1 END) AS appUnknown
              FROM online_users WHERE recencyRank=1
            """)
    PresenceSummary summary(@Param("window") Window window);

    record PresenceSummary(long online, long ios, long android, long h5, long appUnknown) {}

    @Select("SELECT COUNT(*) FROM nx_user_session WHERE user_id=#{userId} AND is_deleted=0 AND " + ONLINE)
    long countOnline(@Param("userId") long userId, @Param("window") Window window);

    @Select("""
            SELECT device_name AS deviceName,client_ip AS clientIp,
                   CASE
                     WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                     WHEN expires_at <= #{window.at} THEN 'EXPIRED'
                     WHEN COALESCE(last_active_at,updated_at,created_at) <= DATE_SUB(#{window.at}, INTERVAL #{window.idleDays} DAY) THEN 'EXPIRED'
                     ELSE 'ACTIVE'
                   END AS status,
                   created_at AS issuedAt, COALESCE(last_active_at,updated_at,created_at) AS lastActiveAt,
                   expires_at AS expiresAt, revoked_at AS revokedAt,
            """ + CLIENT + " AS client, " + ONLINE + """
                   AS online
              FROM nx_user_session WHERE user_id=#{userId} AND is_deleted=0
             ORDER BY created_at DESC,id DESC LIMIT 50
            """)
    List<SessionDetail> sessionDetails(@Param("userId") long userId, @Param("window") Window window);

    record SessionDetail(String deviceName, String clientIp, String status, LocalDateTime issuedAt,
                         LocalDateTime lastActiveAt, LocalDateTime expiresAt, LocalDateTime revokedAt,
                         String client, boolean online) {}

    // Use the same account creation timestamp as the 360 profile. Origin stores its own UTC event timestamp.
    @Select("""
            SELECT CASE origin.surface
                     WHEN 'H5' THEN 'H5'
                     WHEN 'APP' THEN CASE WHEN origin.client_platform IN ('IOS','ANDROID') THEN origin.client_platform
                                     ELSE 'APP_UNKNOWN' END
                     ELSE 'UNKNOWN'
                   END AS client,
                   u.created_at AS registeredAt,
                   COALESCE(u.sandbox,0) AS sandbox
              FROM nx_user u LEFT JOIN nx_user_registration_origin origin ON origin.user_id=u.id
             WHERE u.id=#{userId} AND u.is_deleted=0
            """)
    Registration registration(@Param("userId") long userId);

    record Registration(String client, LocalDateTime registeredAt, boolean sandbox) {}

    @Select("""
            SELECT target,MIN(biz_date) AS firstDate, MAX(biz_date) AS lastDate, COUNT(*) AS days
              FROM nx_h5_download_click WHERE user_id=#{userId} GROUP BY target
            """)
    List<DownloadClicks> downloadClicks(@Param("userId") long userId);

    record DownloadClicks(String target, LocalDate firstDate, LocalDate lastDate, long days) {}

    @Select("SELECT started_at FROM nx_client_reporting_start WHERE kind=#{kind}")
    LocalDateTime reportingStart(@Param("kind") String kind);

    @Select("""
            SELECT
            """ + CLIENT + """
                   AS client,device_name AS deviceName,created_at AS issuedAt,
                   EXISTS (SELECT 1 FROM nx_app_first_open f WHERE f.installation_id=nx_user_session.installation_id)
                     AS firstOpenFound
              FROM nx_user_session
             WHERE user_id=#{userId} AND is_deleted=0 AND session_group='APP'
             ORDER BY created_at,id LIMIT 1
            """)
    FirstAppLogin firstAppLogin(@Param("userId") long userId);

    record FirstAppLogin(String client, String deviceName,
                         LocalDateTime issuedAt, boolean firstOpenFound) {}

    @Select("""
            <script>
            SELECT EXISTS (SELECT 1 FROM nx_user_session
             WHERE user_id=#{userId} AND is_deleted=0 AND session_group='UNKNOWN'
             <if test='before != null'>AND created_at &lt; #{before}</if>)
            </script>
            """)
    boolean hasEarlierUnknown(@Param("userId") long userId, @Param("before") LocalDateTime before);

    String DEVICE_KEY = """
            SHA2(CASE WHEN NULLIF(installation_id,'') IS NULL THEN CONCAT('name:',JSON_ARRAY(device_name))
                      ELSE CONCAT('installation:',installation_id) END,256)
            """;

    @Select("SELECT COUNT(DISTINCT " + DEVICE_KEY + ") FROM nx_user_session WHERE user_id=#{userId} AND is_deleted=0")
    long countLoginDevices(@Param("userId") long userId);

    @Select("""
            WITH session_facts AS (
              SELECT id, device_name, client_ip, created_at, refresh_token_id,
                     NULLIF(session_chain_id,'') AS chainId, NULLIF(installation_id,'') IS NULL AS mergedByName,
            """ + CLIENT + " AS client, " + DEVICE_KEY + " AS deviceKey, " + LAST_SEEN + " AS lastSeenAt, (" + LIVE
            + ") AS loggedIn, " + ONLINE + """
                  AS online
              FROM nx_user_session WHERE user_id=#{userId} AND is_deleted=0
            ),
            ranked AS (
              SELECT *,
                     ROW_NUMBER() OVER(PARTITION BY deviceKey ORDER BY lastSeenAt DESC,id DESC) AS recencyRank,
                     ROW_NUMBER() OVER(PARTITION BY chainId, CASE WHEN chainId IS NULL THEN id END
                                       ORDER BY created_at,id) AS chainRank
                FROM session_facts
            ),
            device_facts AS (
              SELECT deviceKey,MIN(created_at) AS firstLoginAt,MAX(lastSeenAt) AS lastActiveAt,
                     SUM(chainRank=1) AS loginCount,
                     MAX(chainRank=1 AND (chainId IS NULL OR chainId=refresh_token_id)) AS loginCountIncludesLegacy,
                     CASE WHEN MAX(online) THEN 'ONLINE' WHEN MAX(loggedIn) THEN 'LOGGED_IN'
                          ELSE 'SIGNED_OUT' END AS status
                FROM ranked GROUP BY deviceKey
            ),
            latest_login AS (
              SELECT deviceKey,client_ip,
                     ROW_NUMBER() OVER(PARTITION BY deviceKey ORDER BY created_at DESC,id DESC) AS loginRank
                FROM ranked WHERE chainRank=1
            )
            SELECT f.deviceKey, r.client, r.device_name AS deviceName, r.mergedByName,
                   f.firstLoginAt, f.lastActiveAt, f.loginCount, f.loginCountIncludesLegacy,
                   l.client_ip AS clientIp, f.status
              FROM device_facts f JOIN ranked r ON r.deviceKey=f.deviceKey AND r.recencyRank=1
              LEFT JOIN latest_login l ON l.deviceKey=f.deviceKey AND l.loginRank=1
             ORDER BY f.lastActiveAt DESC,f.deviceKey LIMIT #{pageSize} OFFSET #{offset}
            """)
    List<LoginDevice> loginDevices(@Param("userId") long userId, @Param("window") Window window,
                                   @Param("pageSize") int pageSize, @Param("offset") long offset);

    record LoginDevice(String deviceKey, String client, String deviceName, boolean mergedByName,
                       LocalDateTime firstLoginAt, LocalDateTime lastActiveAt, long loginCount,
                       boolean loginCountIncludesLegacy, String clientIp, String status) {}
}
