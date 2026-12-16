package ffdd.opsconsole.user.mapper;

import ffdd.opsconsole.shared.customer.CustomerPhoneSql;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.user.domain.UserAccountListEntryView;
import ffdd.opsconsole.user.domain.UserAccountControlFactView;
import ffdd.opsconsole.user.domain.UserAssetAdjustmentView;
import ffdd.opsconsole.user.domain.UserAccountView;
import ffdd.opsconsole.user.domain.UserImpersonationSessionView;
import ffdd.opsconsole.user.domain.UserNotificationView;
import ffdd.opsconsole.user.domain.UserPresenceView.Window;
import ffdd.opsconsole.user.domain.UserReadonlyDeviceView;
import ffdd.opsconsole.user.domain.UserSecurityStatusView;
import ffdd.opsconsole.user.domain.UserSecurityUserRow;
import ffdd.opsconsole.user.domain.UserTeamMemberView;
import ffdd.opsconsole.user.dto.UserQueryRequest;
import ffdd.opsconsole.user.infrastructure.UserEntity;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.MapKey;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface UserOpsMapper extends BaseMapper<UserEntity> {
    @Select("""
            <script>
            SELECT id, phone FROM nx_user WHERE is_deleted=0 AND id IN
            <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<ExportPhone> exportPhones(@Param("ids") Collection<Long> ids);

    record ExportPhone(Long id, String phone) {}

    @Select("SELECT COUNT(*) > 0 FROM nx_user WHERE nickname = #{nickname}")
    boolean nicknameTaken(@Param("nickname") String nickname);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM nx_user WHERE id = #{id})
                OR EXISTS (SELECT 1 FROM nx_robot_account WHERE id = #{id})
            """)
    boolean userIdTaken(@Param("id") long id);

    @Select("SELECT NULLIF(COUNT(*), 0) FROM nx_user_daily_active WHERE biz_date=#{date}")
    Long dailyActiveUsers(@Param("date") LocalDate date);

    @Select("SELECT COUNT(*) FROM nx_user_oauth_identity WHERE user_id=#{userId} AND source_environment='PRODUCTION' AND is_deleted=0")
    int countProviderIdentities(@Param("userId") Long userId);
    @Select("SELECT * FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 FOR UPDATE")
    UserEntity findLoginUserForUpdate(@Param("userId") Long userId);

    // Select the original spelling before checking status or credentials. Legacy pairs are distinct accounts.
    @Select("""
            SELECT * FROM nx_user
             WHERE country_code IN (#{countryCode}, SUBSTRING(#{countryCode}, 2))
               AND sandbox = #{sandbox} AND is_deleted = 0
               AND phone IN (#{phone}, CASE
                   WHEN #{countryCode} != '+84' THEN #{phone}
                   WHEN LEFT(#{phone}, 1) = '0' THEN SUBSTRING(#{phone}, 2)
                   ELSE CONCAT('0', #{phone}) END)
             ORDER BY (phone = #{phone}) DESC, (country_code = #{countryCode}) DESC
             LIMIT 1
            """)
    UserEntity findPhoneOwner(@Param("countryCode") String countryCode, @Param("phone") String phone,
                              @Param("sandbox") int sandbox);

    @Select("""
            SELECT *
              FROM nx_user
             WHERE country_code IN (#{countryCode}, #{legacyCountryCode})
               AND phone = #{phone}
               AND sandbox = 1
               AND UPPER(COALESCE(status, 'ACTIVE')) = 'ACTIVE'
               AND is_deleted = 0
             ORDER BY id ASC
             LIMIT 1 FOR UPDATE
            """)
    UserEntity lockActiveDevelopmentUserByPhone(
            @Param("countryCode") String countryCode,
            @Param("legacyCountryCode") String legacyCountryCode,
            @Param("phone") String phone);

    @Select("""
            SELECT *
              FROM nx_user
             WHERE country_code IN (#{countryCode}, #{legacyCountryCode})
               AND phone = #{phone}
               AND sandbox = 0
               AND UPPER(COALESCE(status, 'ACTIVE')) = 'ACTIVE'
               AND is_deleted = 0
             ORDER BY id ASC
             LIMIT 1 FOR UPDATE
            """)
    UserEntity lockActiveCanonicalDevelopmentUserByPhone(
            @Param("countryCode") String countryCode,
            @Param("legacyCountryCode") String legacyCountryCode,
            @Param("phone") String phone);

    @Select("SELECT COALESCE((SELECT two_factor_enabled FROM nx_user_security WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE),0)=1")
    boolean isTwoFactorEnabled(@Param("userId") Long userId);

    @Select("SELECT COALESCE((SELECT password_reset_required FROM nx_user_security WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE),0)=1")
    boolean isPasswordResetRequired(@Param("userId") Long userId);

    @Select("""
            SELECT EXISTS(
                SELECT 1
                  FROM nx_onboarding_calibration
                 WHERE user_id=#{userId}
                   AND source_environment='PRODUCTION'
                   AND run_id=''
                   AND activation_status IN ('ACTIVE','DEFERRED')
                   AND is_deleted=0)
            """)
    boolean isOnboardingComplete(@Param("userId") Long userId);

    @Select("SELECT COALESCE(NULLIF(language, ''), 'en') FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    String activeUserLanguage(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_user_security(user_id,two_factor_enabled,login_fail_count,password_reset_required,created_at,updated_at,is_deleted)
            VALUES(#{userId},0,#{failedCount},0,NOW(),NOW(),0)
            ON DUPLICATE KEY UPDATE login_fail_count=VALUES(login_fail_count),updated_at=NOW(),is_deleted=0
            """)
    int syncLoginFailure(@Param("userId") Long userId, @Param("failedCount") int failedCount);

    @Update("UPDATE nx_user_security SET login_fail_count=0,updated_at=NOW() WHERE user_id=#{userId} AND is_deleted=0")
    int clearLoginFailure(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user
               SET password_hash=#{passwordHash},updated_at=NOW()
             WHERE id=#{userId} AND is_deleted=0
            """)
    int updatePasswordHash(@Param("userId") Long userId, @Param("passwordHash") String passwordHash);

    @Update("""
            UPDATE nx_user_security
               SET password_reset_required=0,updated_at=NOW()
             WHERE user_id=#{userId} AND password_reset_required=1 AND is_deleted=0
            """)
    int clearPasswordResetRequired(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at=NOW(),attempts=attempts+1,updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no=#{challengeNo}
               AND code_hash=SHA2(CONCAT(#{code}, ':', challenge_no),256)
               AND consumed_at IS NULL AND expires_at>=NOW()
               AND attempts < COALESCE((SELECT CAST(config_value AS UNSIGNED) FROM nx_config_item
                  WHERE config_key='auth.risk.otp_max_verify_attempts' AND status=1 AND is_deleted=0
                    AND config_value REGEXP '^[0-9]+$' AND CAST(config_value AS UNSIGNED) BETWEEN 1 AND 10
                  LIMIT 1),5) AND is_deleted=0
            """)
    int consumeValidLoginOtp(
            @Param("userId") Long userId,
            @Param("challengeNo") String challengeNo,
            @Param("code") String code);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user_otp_challenge
             WHERE user_id=#{userId} AND challenge_no=#{challengeNo}
               AND code_hash=SHA2(CONCAT(#{code}, ':', challenge_no),256)
               AND consumed_at IS NULL AND expires_at>=NOW()
               AND attempts < COALESCE((SELECT CAST(config_value AS UNSIGNED) FROM nx_config_item
                  WHERE config_key='auth.risk.otp_max_verify_attempts' AND status=1 AND is_deleted=0
                    AND config_value REGEXP '^[0-9]+$' AND CAST(config_value AS UNSIGNED) BETWEEN 1 AND 10
                  LIMIT 1),5) AND is_deleted=0
            """)
    int countValidLoginOtp(
            @Param("userId") Long userId,
            @Param("challengeNo") String challengeNo,
            @Param("code") String code);

    @Insert("""
            INSERT INTO nx_user_otp_challenge(
                challenge_no,user_id,code_hash,expires_at,attempts,created_at,updated_at,is_deleted)
            VALUES(#{challengeNo},#{userId},SHA2(CONCAT(#{code}, ':', #{challengeNo}),256),
                   DATE_ADD(NOW(), INTERVAL #{ttlMinutes} MINUTE),0,NOW(),NOW(),0)
            """)
    int createLoginOtpChallenge(
            @Param("userId") Long userId,
            @Param("challengeNo") String challengeNo,
            @Param("code") String code,
            @Param("ttlMinutes") int ttlMinutes);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at=NOW(),updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no LIKE 'LOGIN-%'
               AND consumed_at IS NULL AND is_deleted=0
            """)
    int invalidateOpenLoginOtpChallenges(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at=NOW(),updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no LIKE 'SEC2FA-%'
               AND consumed_at IS NULL AND is_deleted=0
            """)
    int invalidateOpenSecurityOtpChallenges(@Param("userId") Long userId);

    @Select("""
            SELECT #{cooldownSeconds} - TIMESTAMPDIFF(SECOND, created_at, NOW())
              FROM nx_user_otp_challenge
             WHERE user_id=#{userId} AND challenge_no LIKE 'SEC2FA-%' AND is_deleted=0
               AND created_at>DATE_SUB(NOW(), INTERVAL #{cooldownSeconds} SECOND)
             ORDER BY created_at DESC, id DESC
             LIMIT 1
            """)
    Integer securityOtpRetryAfterSeconds(@Param("userId") Long userId,
            @Param("cooldownSeconds") int cooldownSeconds);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET created_at=NOW(), updated_at=NOW(), expires_at=DATE_ADD(NOW(), INTERVAL #{ttlMinutes} MINUTE)
             WHERE user_id=#{userId} AND challenge_no=#{challengeNo}
            """)
    void markSecurityOtpChallengeSent(@Param("userId") Long userId, @Param("challengeNo") String challengeNo,
            @Param("ttlMinutes") int ttlMinutes);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at=NOW(),attempts=attempts+1,updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no=#{challengeNo}
               AND challenge_no LIKE 'SEC2FA-%'
               AND code_hash=SHA2(CONCAT(#{code}, ':', challenge_no),256)
               AND consumed_at IS NULL AND expires_at>=NOW()
               AND attempts < COALESCE((SELECT CAST(config_value AS UNSIGNED) FROM nx_config_item
                  WHERE config_key='auth.risk.otp_max_verify_attempts' AND status=1 AND is_deleted=0
                    AND config_value REGEXP '^[0-9]+$' AND CAST(config_value AS UNSIGNED) BETWEEN 1 AND 10
                  LIMIT 1),5) AND is_deleted=0
            """)
    int consumeValidSecurityOtp(
            @Param("userId") Long userId,
            @Param("challengeNo") String challengeNo,
            @Param("code") String code);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET consumed_at=NOW(),updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no LIKE 'RESET-%'
               AND consumed_at IS NULL AND is_deleted=0
            """)
    int invalidateOpenPasswordResetChallenges(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_otp_challenge
               SET attempts=attempts+1,updated_at=NOW()
             WHERE user_id=#{userId} AND challenge_no=#{challengeNo}
               AND consumed_at IS NULL AND expires_at>=NOW()
               AND attempts < COALESCE((SELECT CAST(config_value AS UNSIGNED) FROM nx_config_item
                  WHERE config_key='auth.risk.otp_max_verify_attempts' AND status=1 AND is_deleted=0
                    AND config_value REGEXP '^[0-9]+$' AND CAST(config_value AS UNSIGNED) BETWEEN 1 AND 10
                  LIMIT 1),5) AND is_deleted=0
            """)
    int recordInvalidLoginOtpAttempt(
            @Param("userId") Long userId,
            @Param("challengeNo") String challengeNo);
    @Select("SELECT COUNT(*) FROM nx_user WHERE is_deleted = 0")
    long countUsers();

    @Select("SELECT COUNT(*) FROM nx_user WHERE is_deleted = 0 AND COALESCE(status, 'ACTIVE') = 'ACTIVE'")
    long countActiveUsers();

    @Select("SELECT COUNT(*) FROM nx_user WHERE is_deleted = 0 AND COALESCE(status, 'ACTIVE') = 'FROZEN'")
    long countFrozenUsers();

    @Select("""
            SELECT COUNT(*)
              FROM nx_admin_risk_score_model
             WHERE state='active' AND is_deleted=0
            """)
    long countActiveRiskModels();

    @Select("""
            SELECT COUNT(*)
              FROM nx_admin_risk_score_user
             WHERE is_deleted=0 AND as_of >= DATE_SUB(NOW(), INTERVAL 1 DAY)
            """)
    long countFreshRiskScores();

    @Select("""
            SELECT COUNT(*)
              FROM nx_admin_risk_score_user rs
              JOIN nx_user u
                ON rs.user_no = CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0'))
               AND u.is_deleted = 0
              JOIN (
                    SELECT model_version,band_high_min
                      FROM nx_admin_risk_score_model
                     WHERE state='active' AND is_deleted=0
                     ORDER BY model_version DESC LIMIT 1
              ) model ON rs.model_version=CONCAT('k4-v',model.model_version)
              LEFT JOIN nx_admin_risk_score_override rso
                ON rso.user_no=rs.user_no AND rso.active=1 AND rso.is_deleted=0
             WHERE rs.is_deleted=0
               AND rs.as_of >= DATE_SUB(NOW(), INTERVAL 1 DAY)
               AND COALESCE(rso.override_score,rs.model_score) >= model.band_high_min
            """)
    long countHighRiskUsers();

    @Select("""
            SELECT band_high_min
              FROM nx_admin_risk_score_model
             WHERE state='active' AND is_deleted=0
             ORDER BY model_version DESC LIMIT 1
            """)
    Integer activeHighRiskThreshold();

    @Select("SELECT COUNT(*) FROM nx_account_list WHERE is_deleted=0 AND status='ACTIVE' AND kind=#{kind} AND (expires_at IS NULL OR expires_at > NOW())")
    long countActiveAccountListByKind(@Param("kind") String kind);

    @Select("SELECT COUNT(*) FROM nx_user_impersonation_session WHERE is_deleted=0 AND status='ACTIVE' AND expires_at > NOW()")
    long countActiveImpersonations();

    @Select("SELECT COUNT(*) FROM nx_user_impersonation_session WHERE session_no=#{sessionNo} AND user_id=#{userId} AND is_deleted=0 AND status='ACTIVE' AND expires_at > NOW()")
    int countActiveImpersonation(@Param("sessionNo") String sessionNo, @Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM nx_account_list WHERE is_deleted=0")
    long countAccountLists();

    @Select("""
            SELECT COUNT(*)
              FROM nx_account_list
             WHERE user_id=#{userId}
               AND kind='BLOCK'
               AND status='ACTIVE'
               AND (expires_at IS NULL OR expires_at > NOW())
               AND is_deleted=0 FOR UPDATE
            """)
    int countActiveBlocklistByUser(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_account_list
             WHERE user_id=#{userId}
               AND kind='ALLOW'
               AND status='ACTIVE'
               AND (expires_at IS NULL OR expires_at > NOW())
               AND is_deleted=0
            """)
    int countActiveAllowlistByUser(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM nx_user_impersonation_session WHERE is_deleted=0")
    long countImpersonations();

    @Select("SELECT COUNT(*) FROM nx_user_session WHERE is_deleted=0")
    long countSessions();

    @Select("""
            SELECT COUNT(*) FROM nx_user_session
             WHERE is_deleted = 0
               AND revoked_at IS NULL
               AND expires_at > NOW()
            """)
    long countActiveSessions();

    @Select("""
            SELECT u.id AS userId,
                   u.c2_freeze_source AS freezeSource,
                   u.c2_freeze_source_ref AS freezeSourceRef,
                   u.c2_freeze_reason AS freezeReason,
                   u.c2_freeze_operator AS freezeOperator,
                   u.c2_frozen_at AS frozenAt,
                   (SELECT COUNT(*)
                      FROM nx_withdrawal_order w
                     WHERE w.user_id = u.id
                       AND w.is_deleted = 0
                       AND w.status = 'FROZEN'
                       AND w.c2_frozen_by_user_status = 1) AS d2FrozenWithdrawalCount
              FROM nx_user u
             WHERE u.is_deleted = 0
               AND u.status = 'FROZEN'
             ORDER BY u.c2_frozen_at DESC, u.id DESC
             LIMIT #{limit}
            """)
    List<UserAccountControlFactView> accountControlFacts(@Param("limit") int limit);

    @Select("""
            SELECT u.id AS userId,
                   u.c2_freeze_source AS freezeSource,
                   u.c2_freeze_source_ref AS freezeSourceRef,
                   u.c2_freeze_reason AS freezeReason,
                   u.c2_freeze_operator AS freezeOperator,
                   u.c2_frozen_at AS frozenAt,
                   (SELECT COUNT(*)
                      FROM nx_withdrawal_order w
                     WHERE w.user_id = u.id
                       AND w.is_deleted = 0
                       AND w.status = 'FROZEN'
                       AND w.c2_frozen_by_user_status = 1) AS d2FrozenWithdrawalCount
              FROM nx_user u
             WHERE u.id = #{userId}
               AND u.is_deleted = 0
            """)
    UserAccountControlFactView findAccountControlFact(@Param("userId") Long userId);

    @Select("""
            SELECT CONCAT('U', LPAD(id, GREATEST(8, LENGTH(CAST(id AS CHAR))), '0'))
              FROM nx_user
             WHERE id = #{userId}
               AND status = 'ACTIVE'
               AND is_deleted = 0
            """)
    String activeUserNo(@Param("userId") Long userId);

    String PROFILE_LOGIN_COLUMNS = """
                   login_session.created_at AS lastLoginAt,
                   CASE WHEN INET6_ATON(login_session.client_ip) IS NOT NULL
                          AND login_session.client_ip NOT LIKE '127.%'
                          AND login_session.client_ip NOT LIKE '::ffff:127.%'
                          AND INET6_ATON(login_session.client_ip) &lt;&gt; INET6_ATON('::1')
                        THEN login_session.client_ip END AS lastLoginIp
            """;
    String PROFILE_SELECT = """
            SELECT u.id,
                   CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0')) AS userNo,
                   u.nickname,
                   CASE
                     WHEN u.phone REGEXP '^[0-9]{7,15}$'
                     THEN CONCAT(SUBSTRING(u.phone, 1, 3), '****', SUBSTRING(u.phone, LENGTH(u.phone) - 3))
                     ELSE NULL
                   END AS phoneMasked,
                   u.country_code AS countryCode,
                   COALESCE(u.status, 'ACTIVE') AS status,
                   u.user_level AS userLevel,
                   u.v_rank AS vRank,
                   COALESCE(s.two_factor_enabled, 0) AS twoFactorEnabled,
                   COALESCE(w.usdt_available, 0) AS walletUsdt,
                   COALESCE(w.nex_available, 0) AS walletNex,
                   COALESCE(rso.override_score, rs.model_score) AS riskScore,
                   CASE
                     WHEN COALESCE(rso.override_score, rs.model_score) >= rsm.band_high_min THEN '高风险'
                     WHEN COALESCE(rso.override_score, rs.model_score) >= rsm.band_low_max THEN '中风险'
                     WHEN COALESCE(rso.override_score, rs.model_score) IS NULL THEN NULL
                     ELSE '低风险'
                   END AS riskBand,
                   (SELECT COUNT(*) FROM nx_user_device d WHERE d.user_id = u.id AND d.is_deleted = 0) AS deviceCount,
                   (SELECT COUNT(*) FROM nx_user_device d WHERE d.user_id = u.id AND d.is_deleted = 0 AND d.status IN ('ONLINE','BUSY','ACTIVE','RUNNING')) AS activeDeviceCount,
                   u.created_at AS registeredAt,
            """ + PROFILE_LOGIN_COLUMNS;
    String PROFILE_JOINS = """
              LEFT JOIN nx_user_security s ON s.user_id = u.id AND s.is_deleted = 0
              LEFT JOIN nx_user_wallet w ON w.user_id = u.id AND w.is_deleted = 0
              LEFT JOIN (
                    SELECT model_version, band_low_max, band_high_min, auto_escalate_score
                      FROM nx_admin_risk_score_model
                     WHERE state = 'active' AND is_deleted = 0
                     ORDER BY model_version DESC
                     LIMIT 1
              ) rsm ON 1 = 1
              LEFT JOIN nx_admin_risk_score_user rs
                ON rs.user_no = CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0'))
               AND rs.is_deleted = 0
               AND rs.as_of >= DATE_SUB(NOW(), INTERVAL 1 DAY)
               AND rs.model_version = CONCAT('k4-v', rsm.model_version)
              LEFT JOIN nx_admin_risk_score_override rso ON rso.user_no = rs.user_no AND rso.active = 1 AND rso.is_deleted = 0
            """;
    String PROFILE_FILTER = """
             WHERE u.is_deleted = 0
            """ + CustomerPhoneSql.PROFILE_FILTER + """
             <if test='query.keyword != null and query.keyword != "" and (customerPhone == null or !customerPhone.keyword)'>
               AND (u.nickname LIKE CONCAT('%', #{query.keyword}, '%')
                    OR u.referral_code LIKE CONCAT('%', #{query.keyword}, '%')
                    OR CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0')) LIKE CONCAT('%', #{query.keyword}, '%')
                    OR CAST(u.id AS CHAR) = #{query.keyword}
                    <if test='phoneKeyword != null'>
                    OR RIGHT(REGEXP_REPLACE(u.phone, '[^0-9]', ''), LENGTH(#{phoneKeyword})) = #{phoneKeyword}
                    OR REGEXP_REPLACE(CONCAT(u.country_code, u.phone), '[^0-9]', '') = #{phoneKeyword}
                    </if>)
             </if>
             <if test='query.userId != null'>AND u.id = #{query.userId}</if>
             <if test='query.phoneHash != null and query.phoneHash != ""'>
               AND SHA2(REGEXP_REPLACE(u.phone, '[^0-9]', ''), 256) = LOWER(#{query.phoneHash})
             </if>
             <if test='query.phoneMasked != null and query.phoneMasked != ""'>
               AND u.phone REGEXP '^[0-9]{7,15}$'
               AND CONCAT(SUBSTRING(u.phone, 1, 3), '****', SUBSTRING(u.phone, LENGTH(u.phone) - 3)) = #{query.phoneMasked}
             </if>
             <if test='query.tier != null and query.tier != ""'>AND u.user_level = #{query.tier}</if>
             <if test='query.vRank != null and query.vRank != ""'>AND u.v_rank = #{query.vRank}</if>
             <if test='query.referralCode != null and query.referralCode != ""'>AND UPPER(u.referral_code) = UPPER(#{query.referralCode})</if>
             <if test='statuses != null and statuses.size() > 0'>
               AND UPPER(COALESCE(u.status, 'ACTIVE')) IN
               <foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach>
             </if>
             <if test='query.riskMin != null'>AND COALESCE(rso.override_score, rs.model_score) &gt;= #{query.riskMin}</if>
             <if test='query.riskBand != null and query.riskBand == "HIGH"'>AND COALESCE(rso.override_score, rs.model_score) &gt;= rsm.band_high_min</if>
             <if test='query.riskBand != null and query.riskBand == "MEDIUM"'>AND COALESCE(rso.override_score, rs.model_score) &gt;= rsm.band_low_max AND COALESCE(rso.override_score, rs.model_score) &lt; rsm.band_high_min</if>
             <if test='query.riskBand != null and query.riskBand == "LOW"'>AND COALESCE(rso.override_score, rs.model_score) &lt; rsm.band_low_max</if>
             <if test='query.depositMin != null'>
               AND (SELECT COALESCE(SUM(de.amount), 0) FROM nx_deposit_order de WHERE de.user_id = u.id AND de.is_deleted = 0 AND de.status IN ('CONFIRMED','CREDITED','SUCCESS')) &gt;= #{query.depositMin}
             </if>
             <if test='query.depositMax != null'>
               AND (SELECT COALESCE(SUM(de.amount), 0) FROM nx_deposit_order de WHERE de.user_id = u.id AND de.is_deleted = 0 AND de.status IN ('CONFIRMED','CREDITED','SUCCESS')) &lt;= #{query.depositMax}
             </if>
             <if test='query.walletUsdtMin != null'>AND COALESCE(w.usdt_available, 0) &gt;= #{query.walletUsdtMin}</if>
             <if test='query.walletUsdtMax != null'>AND COALESCE(w.usdt_available, 0) &lt;= #{query.walletUsdtMax}</if>
             <if test='query.walletNexMin != null'>AND COALESCE(w.nex_available, 0) &gt;= #{query.walletNexMin}</if>
             <if test='query.walletNexMax != null'>AND COALESCE(w.nex_available, 0) &lt;= #{query.walletNexMax}</if>
             <if test='query.joinedFrom != null and query.joinedFrom.trim() != ""'>
               <bind name='joinedFromBound' value='@ffdd.opsconsole.shared.config.BusinessCalendar@legacy().storageStart(@java.time.LocalDate@parse(query.joinedFrom.trim()))'/>
               AND u.created_at &gt;= #{joinedFromBound}
             </if>
             <if test='query.joinedTo != null and query.joinedTo.trim() != ""'>
               <bind name='joinedToBound' value='@ffdd.opsconsole.shared.config.BusinessCalendar@legacy().storageStart(@java.time.LocalDate@parse(query.joinedTo.trim()).plusDays(1))'/>
               AND u.created_at &lt; #{joinedToBound}
             </if>
            """;
    // Find chain starts once per user. A deleted first session must not promote a refresh to a login.
    String PROFILE_LOGIN_JOIN = """
              LEFT JOIN LATERAL (
                SELECT sess.created_at, sess.client_ip
                FROM (
                  SELECT MIN(id) AS id FROM nx_user_session
                  WHERE user_id=u.id AND session_chain_id IS NOT NULL
                  GROUP BY session_chain_id
                ) chain_start JOIN nx_user_session sess ON sess.id=chain_start.id
                WHERE sess.is_deleted=0 AND sess.session_chain_id &lt;&gt; sess.refresh_token_id
                ORDER BY sess.created_at DESC,sess.id DESC LIMIT 1
              ) login_session ON TRUE
            """;
    String PROFILE_FROM = " FROM nx_user u " + PROFILE_JOINS;
    String SCOPED_PROFILE_FROM = " FROM nx_user u JOIN nx_user scope_customer ON scope_customer.id=u.id " + PROFILE_JOINS;
    String PRESENCE_PROFILE_FROM = "<choose><when test='scope == null'>" + PROFILE_FROM
            + "</when><otherwise>" + SCOPED_PROFILE_FROM + "</otherwise></choose>";
    String PRESENCE_PROFILE_WHERE = PROFILE_FILTER
            + "<if test='scope != null'>" + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</if>"
            + UserPresenceMapper.PROFILE_PRESENCE_FILTER;
    String PRESENCE_PROFILE_ORDER = """
             ORDER BY
             <if test='scope != null and query.keyword != null and query.keyword.matches("[Uu]?[0-9]+")'>
               (CAST(u.id AS CHAR) = #{query.keyword}
                OR CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0'))
                   IN (UPPER(#{query.keyword}), CONCAT('U', #{query.keyword}))) DESC,
             </if>
             u.created_at DESC, u.id DESC
            """;

    @Select("<script>SELECT COUNT(*) " + PRESENCE_PROFILE_FROM + PRESENCE_PROFILE_WHERE + "</script>")
    long countPresenceProfiles(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                               @Param("phoneKeyword") String phoneKeyword, @Param("scope") ReadScope scope,
                               @Param("presence") String presence, @Param("window") Window window);

    @Select("<script>" + PROFILE_SELECT + PRESENCE_PROFILE_FROM + PROFILE_LOGIN_JOIN + PRESENCE_PROFILE_WHERE
            + PRESENCE_PROFILE_ORDER + " LIMIT #{pageSize} OFFSET #{offset}</script>")
    List<UserAccountView> pagePresenceProfiles(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                                               @Param("phoneKeyword") String phoneKeyword, @Param("scope") ReadScope scope,
                                               @Param("presence") String presence, @Param("window") Window window,
                                               @Param("offset") long offset, @Param("pageSize") int pageSize);

    @Select("<script>SELECT u.id " + PRESENCE_PROFILE_FROM + PRESENCE_PROFILE_WHERE + PRESENCE_PROFILE_ORDER
            + " LIMIT #{limit}</script>")
    List<Long> presenceExportIds(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                                 @Param("phoneKeyword") String phoneKeyword, @Param("scope") ReadScope scope,
                                 @Param("presence") String presence, @Param("window") Window window, @Param("limit") int limit);

    @Select("<script>SELECT u.id " + PRESENCE_PROFILE_FROM + PROFILE_FILTER
            + "<if test='scope != null'>" + SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</if>"
            + "<if test='presence != null'>" + UserPresenceMapper.PROFILE_PRESENCE_FILTER + "</if>"
            + PRESENCE_PROFILE_ORDER + "</script>")
    List<Long> teamProfileIds(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                              @Param("phoneKeyword") String phoneKeyword, @Param("scope") ReadScope scope,
                              @Param("presence") String presence, @Param("window") Window window);

    String EXPORT_IDS = "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>";

    @Select("<script>SELECT u.id, u.user_level AS userLevel, u.v_rank AS vRank, " + PROFILE_LOGIN_COLUMNS
            + " FROM nx_user u " + PROFILE_LOGIN_JOIN + " WHERE u.is_deleted=0 AND u.id IN " + EXPORT_IDS + "</script>")
    @MapKey("id")
    Map<Long, InviteeProfile> inviteeProfiles(@Param("ids") List<Long> ids);

    record InviteeProfile(Long id, String userLevel, String vRank, LocalDateTime lastLoginAt, String lastLoginIp) {}

    @Select("<script>" + PROFILE_SELECT + PROFILE_FROM + PROFILE_LOGIN_JOIN + " WHERE u.is_deleted=0 AND u.id IN "
            + EXPORT_IDS + " ORDER BY FIELD(u.id," + "<foreach collection='ids' item='id' separator=','>#{id}</foreach>)</script>")
    List<UserAccountView> presenceExportRows(@Param("ids") List<Long> ids);

    @Select("<script>SELECT COUNT(*) totalUsers,COALESCE(SUM(COALESCE(u.status,'ACTIVE')='ACTIVE'),0) activeUsers,"
            + "COALESCE(SUM(u.status='FROZEN'),0) frozenUsers,COUNT(rs.id) freshRiskCount,"
            + "COALESCE(SUM(COALESCE(rso.override_score,rs.model_score)&gt;=rsm.band_high_min),0) highRiskUsers "
            + SCOPED_PROFILE_FROM + " WHERE u.is_deleted=0 "
            + ffdd.opsconsole.content.mapper.SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</script>")
    java.util.Map<String,Object> supportOverview(@Param("scope") ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope);

    @Select("<script>SELECT COUNT(*) FROM nx_user scope_customer WHERE 1=1 "
            + "<choose><when test='customerIds != null and customerIds.size() > 0'>AND scope_customer.id IN "
            + "<foreach collection='customerIds' item='customer' open='(' separator=',' close=')'>#{customer}</foreach>"
            + "</when><otherwise>AND 1=0</otherwise></choose>"
            + ffdd.opsconsole.content.mapper.SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</script>")
    long countReadableSupportCustomers(@Param("customerIds") List<Long> customerIds,
                                       @Param("scope") ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope);

    @Select("<script>SELECT COUNT(*) " + PROFILE_FROM + PROFILE_FILTER + "</script>")
    long countUsersByQuery(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                          @Param("phoneKeyword") String phoneKeyword);

    @Select("<script>" + PROFILE_SELECT + PROFILE_FROM + PROFILE_LOGIN_JOIN + PROFILE_FILTER + " ORDER BY u.created_at DESC, u.id DESC LIMIT #{pageSize} OFFSET #{offset}</script>")
    List<UserAccountView> pageUsers(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                                    @Param("offset") int offset, @Param("pageSize") int pageSize,
                                    @Param("phoneKeyword") String phoneKeyword);

    @Select("""
            <script>
            SELECT child.id AS userId,
                   child.sponsor_user_id AS sponsorUserId,
                   child.sandbox AS userSandbox,
                   parent.id AS inviterId,
                   parent.sandbox AS inviterSandbox,
                   parent.is_deleted AS inviterDeleted,
                   parent.nickname AS inviterNickname
              FROM nx_user child
              LEFT JOIN nx_user parent ON parent.id = child.sponsor_user_id
             WHERE child.id IN
             <foreach collection="userIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<UserInviterRow> pageInviters(@Param("userIds") Collection<Long> userIds);

    record UserInviterRow(Long userId, Long sponsorUserId, Integer userSandbox, Long inviterId,
                          Integer inviterSandbox, Integer inviterDeleted, String inviterNickname) { }

    @Select("<script>SELECT COUNT(*) " + SCOPED_PROFILE_FROM + PROFILE_FILTER
            + ffdd.opsconsole.content.mapper.SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + "</script>")
    long countScopedUsersByQuery(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                                @Param("phoneKeyword") String phoneKeyword, @Param("scope") ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope);

    @Select("<script>" + PROFILE_SELECT + SCOPED_PROFILE_FROM + PROFILE_LOGIN_JOIN + PROFILE_FILTER
            + ffdd.opsconsole.content.mapper.SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE
            + """
             ORDER BY
             <if test='query.keyword != null and query.keyword.matches("[Uu]?[0-9]+")'>
               (CAST(u.id AS CHAR) = #{query.keyword}
                OR CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0'))
                   IN (UPPER(#{query.keyword}), CONCAT('U', #{query.keyword}))) DESC,
             </if>
             u.created_at DESC, u.id DESC LIMIT #{pageSize} OFFSET #{offset}</script>
            """)
    List<UserAccountView> pageScopedUsers(@Param("query") UserQueryRequest query, @Param("statuses") List<String> statuses,
                                         @Param("offset") long offset, @Param("pageSize") int pageSize,
                                         @Param("phoneKeyword") String phoneKeyword, @Param("scope") ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope);

    @Select("<script>" + PROFILE_SELECT + SCOPED_PROFILE_FROM + PROFILE_LOGIN_JOIN + " WHERE u.id=#{userId} AND u.is_deleted=0 "
            + ffdd.opsconsole.content.mapper.SupportBindingMapper.CUSTOMER_SCOPE_PREDICATE + " LIMIT 1</script>")
    UserAccountView findScopedById(@Param("userId") Long userId, @Param("scope") ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope);

    @Select("<script>" + PROFILE_SELECT + PROFILE_FROM + PROFILE_LOGIN_JOIN + " WHERE u.id=#{userId} AND u.is_deleted=0 LIMIT 1</script>")
    UserAccountView findById(@Param("userId") Long userId);

    @Select("""
            SELECT instance_no AS instanceNo,
                   name,
                   device_type AS deviceType,
                   generation,
                   status,
                   hashrate,
                   daily_usdt AS dailyUsdt,
                   daily_nex AS dailyNex,
                   last_seen_at AS lastSeenAt,id
              FROM nx_user_device
             WHERE user_id = #{userId}
               AND is_deleted = 0
             ORDER BY updated_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<UserReadonlyDeviceView> readonlyDevices(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("""
            SELECT u.id
              FROM nx_user u
              LEFT JOIN nx_user_profile p ON p.user_id = u.id AND p.is_deleted = 0
             WHERE u.is_deleted = 0
               AND (
                    CAST(u.id AS CHAR) = #{lookupKey}
                    OR UPPER(u.referral_code) = UPPER(#{lookupKey})
                    OR UPPER(REPLACE(u.referral_code, '-', '')) = UPPER(REPLACE(#{lookupKey}, '-', ''))
                    OR UPPER(CONCAT('U', LPAD(u.id, GREATEST(8, LENGTH(CAST(u.id AS CHAR))), '0'))) = UPPER(REPLACE(#{lookupKey}, '-', ''))
                    OR UPPER(p.email) = UPPER(#{lookupKey})
               )
             LIMIT 1
            """)
    Long findUserIdByLookupKey(@Param("lookupKey") String lookupKey);

    @Select("""
            SELECT wallet_address
              FROM nx_user_profile
             WHERE user_id = #{userId}
               AND is_deleted = 0
             LIMIT 1
            """)
    String findWalletAddressByUserId(@Param("userId") Long userId);

    @Select("""
            SELECT u.id AS userId,
                   COALESCE(s.two_factor_enabled, 0) AS twoFactorEnabled,
                   GREATEST(
                       COALESCE(s.login_fail_count, 0),
                       COALESCE((
                           SELECT MAX(g.failed_count)
                             FROM nx_user_login_guard g
                            WHERE g.user_id = u.id
                       ), 0)
                   ) AS loginFailCount,
                   CASE WHEN EXISTS (
                       SELECT 1
                         FROM nx_user_login_guard g
                        WHERE g.user_id = u.id
                          AND g.locked_until IS NOT NULL
                          AND g.locked_until > NOW()
                   ) THEN 1 ELSE 0 END AS locked,
                   COALESCE(s.password_reset_required, 0) AS passwordResetRequired,
                   0 AS lockThreshold,
                   0 AS lockDurationMinutes,
                   (SELECT MAX(g.locked_until) FROM nx_user_login_guard g
                     WHERE g.user_id=u.id AND g.locked_until>NOW()) AS lockedUntil,
                   (SELECT g.lock_kind FROM nx_user_login_guard g
                     WHERE g.user_id=u.id AND g.locked_until>NOW()
                     ORDER BY g.locked_until DESC LIMIT 1) AS lockKind
              FROM nx_user u
              LEFT JOIN nx_user_security s ON s.user_id = u.id AND s.is_deleted = 0
             WHERE u.id = #{userId} AND u.is_deleted = 0
             LIMIT 1
            """)
    UserSecurityStatusView securityStatus(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM nx_user_security WHERE is_deleted=0 AND two_factor_enabled=1")
    long countTwoFactorEnabledUsers();

    @Select("""
            SELECT COUNT(DISTINCT s.user_id)
              FROM nx_user_security s
              JOIN (
                  SELECT g.user_id, g.lock_kind
                    FROM nx_user_login_guard g
                    JOIN (
                        SELECT user_id, MAX(locked_until) AS locked_until
                          FROM nx_user_login_guard
                         WHERE user_id IS NOT NULL
                         GROUP BY user_id
                    ) latest ON latest.user_id = g.user_id AND latest.locked_until = g.locked_until
                   WHERE g.user_id IS NOT NULL
                     AND g.locked_until > NOW()
              ) g ON g.user_id = s.user_id
             WHERE s.is_deleted = 0
               AND COALESCE(NULLIF(g.lock_kind, ''), 'UNKNOWN') = 'SHORT'
            """)
    long countActiveShortLocks(@Param("longThreshold") int longThreshold);

    @Select("""
            SELECT COUNT(DISTINCT s.user_id)
              FROM nx_user_security s
              JOIN (
                  SELECT g.user_id, g.lock_kind
                    FROM nx_user_login_guard g
                    JOIN (
                        SELECT user_id, MAX(locked_until) AS locked_until
                          FROM nx_user_login_guard
                         WHERE user_id IS NOT NULL
                         GROUP BY user_id
                    ) latest ON latest.user_id = g.user_id AND latest.locked_until = g.locked_until
                   WHERE g.user_id IS NOT NULL
                     AND g.locked_until > NOW()
              ) g ON g.user_id = s.user_id
             WHERE s.is_deleted = 0
               AND COALESCE(NULLIF(g.lock_kind, ''), 'UNKNOWN') <> 'SHORT'
            """)
    long countActiveLongLocks(@Param("longThreshold") int longThreshold);

    @Select("SELECT COUNT(*) FROM nx_event_outbox WHERE event_type=#{eventType} AND created_at>=" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + " AND is_deleted=0")
    long countEventToday(@Param("eventType") String eventType);

    @Select("SELECT COUNT(*) FROM nx_user_otp_challenge WHERE created_at>=" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + " AND is_deleted=0")
    long countRegistrationOtpToday();

    @Select("SELECT COUNT(*) FROM nx_event_outbox WHERE event_type='auth.captcha_required' AND created_at>=" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + " AND is_deleted=0")
    long countRegistrationCaptchaTriggeredToday();

    @Select("""
            SELECT COUNT(*)
              FROM nx_event_outbox
             WHERE event_type='auth.login_locked'
               AND created_at>=""" + ffdd.opsconsole.shared.config.BusinessPeriodSql.Legacy.DAY_START + """
               AND is_deleted=0
               AND JSON_VALID(payload)=1
               AND COALESCE(
                     JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(payload) THEN payload ELSE '{}' END, '$.lockType')),
                     JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(payload) THEN payload ELSE '{}' END, '$.lock_type'))
                   )=#{lockType}
            """)
    long countRegistrationLoginLocksToday(@Param("lockType") String lockType);

    @Select("""
            SELECT COUNT(*)
              FROM nx_admin_risk_multi_account_cluster
             WHERE is_deleted=0
               AND threshold_hit=1
               AND created_at>=DATE_SUB(NOW(), INTERVAL 7 DAY)
            """)
    long countRegistrationStuffingClusters7d();

    @Select("""
            SELECT s.user_id AS userId,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, LENGTH(CAST(s.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   COALESCE(s.two_factor_enabled, 0) AS twoFactorEnabled,
                   GREATEST(COALESCE(s.login_fail_count, 0), COALESCE(g.failed_count, 0)) AS loginFailCount,
                   1 AS locked,
                   COALESCE(s.password_reset_required, 0) AS passwordResetRequired,
                   CASE WHEN COALESCE(NULLIF(g.lock_kind, ''), 'UNKNOWN') = 'SHORT' THEN 'SHORT' ELSE 'LONG' END AS lockKind,
                   CASE WHEN COALESCE(NULLIF(g.lock_kind, ''), 'UNKNOWN') = 'SHORT' THEN '已锁定（短锁）' ELSE '已锁定（长锁）' END AS lockLabel,
                   CASE WHEN COALESCE(NULLIF(g.lock_kind, ''), 'UNKNOWN') = 'UNKNOWN' THEN '历史锁未记录类型，按长锁处理' ELSE '按触发时的锁类型处理' END AS lockReason,
                   CONCAT('锁定至 ', DATE_FORMAT(g.locked_until, '%Y-%m-%d %H:%i:%s')) AS lockLeft
              FROM nx_user_security s
              JOIN nx_user u ON u.id = s.user_id AND u.is_deleted = 0
              JOIN (
                  SELECT g.user_id, g.locked_until, g.failed_count, g.lock_kind
                    FROM nx_user_login_guard g
                    JOIN (
                        SELECT user_id, MAX(locked_until) AS locked_until
                          FROM nx_user_login_guard
                         WHERE user_id IS NOT NULL
                         GROUP BY user_id
                    ) latest ON latest.user_id = g.user_id AND latest.locked_until = g.locked_until
                   WHERE g.user_id IS NOT NULL
              ) g ON g.user_id = s.user_id
             WHERE s.is_deleted = 0
               AND g.locked_until IS NOT NULL
               AND g.locked_until > NOW()
             ORDER BY GREATEST(COALESCE(s.login_fail_count, 0), COALESCE(g.failed_count, 0)) DESC, s.updated_at DESC, s.user_id DESC
             LIMIT #{limit}
            """)
    List<UserSecurityUserRow> lockedSecurityUsers(
            @Param("shortLockThreshold") int shortLockThreshold,
            @Param("longLockThreshold") int longLockThreshold,
            @Param("shortLockMinutes") int shortLockMinutes,
            @Param("longLockHours") int longLockHours,
            @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_user_session
             WHERE is_deleted = 0
             <if test='userId != null'>AND user_id = #{userId}</if>
            </script>
            """)
    long countSessionsByUser(@Param("userId") Long userId);

    @Select("""
            <script>
            SELECT COUNT(*) FROM nx_user_session
             WHERE 1=1
               <if test='userId != null'>AND user_id = #{userId}</if>
               AND is_deleted = 0
               AND revoked_at IS NULL
               AND expires_at > NOW()
               AND COALESCE(last_active_at,updated_at,created_at) > DATE_SUB(NOW(), INTERVAL #{idleDays} DAY)
            </script>
            """)
    long countActiveSessionsByUser(@Param("userId") Long userId, @Param("idleDays") int idleDays);

    record SessionRow(
            Long userId, String refreshTokenId, String deviceName, String clientIp, String status,
            LocalDateTime issuedAt, LocalDateTime lastActiveAt, LocalDateTime expiresAt, LocalDateTime revokedAt) {}

    @Select("""
            <script>
            SELECT user_id AS userId,
                   refresh_token_id AS refreshTokenId,
                   device_name AS deviceName,
                   client_ip AS clientIp,
                   CASE
                     WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                     WHEN expires_at &lt;= NOW() THEN 'EXPIRED'
                     WHEN COALESCE(last_active_at,updated_at,created_at) &lt;= DATE_SUB(NOW(), INTERVAL #{idleDays} DAY) THEN 'EXPIRED'
                     ELSE 'ACTIVE'
                   END AS status,
                   created_at AS issuedAt,
                   COALESCE(last_active_at,updated_at,created_at) AS lastActiveAt,
                   expires_at AS expiresAt,
                   revoked_at AS revokedAt
              FROM nx_user_session
             WHERE is_deleted = 0
             <if test='userId != null'>AND user_id = #{userId}</if>
             ORDER BY created_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    List<SessionRow> sessions(
            @Param("userId") Long userId,
            @Param("limit") int limit,
            @Param("idleDays") int idleDays);

    @Select("""
            <script>
            SELECT user_id AS userId,
                   refresh_token_id AS refreshTokenId,
                   device_name AS deviceName,
                   client_ip AS clientIp,
                   CASE
                     WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                     WHEN expires_at &lt;= NOW() THEN 'EXPIRED'
                     WHEN COALESCE(last_active_at,updated_at,created_at) &lt;= DATE_SUB(NOW(), INTERVAL #{idleDays} DAY) THEN 'EXPIRED'
                     ELSE 'ACTIVE'
                   END AS status,
                   created_at AS issuedAt,
                   COALESCE(last_active_at,updated_at,created_at) AS lastActiveAt,
                   expires_at AS expiresAt,
                   revoked_at AS revokedAt
              FROM nx_user_session
             WHERE is_deleted = 0
             <if test='userId != null'>AND user_id = #{userId}</if>
             ORDER BY created_at DESC, id DESC LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<SessionRow> pageSessions(
            @Param("userId") Long userId,
            @Param("offset") int offset,
            @Param("pageSize") int pageSize,
            @Param("idleDays") int idleDays);

    // C1 uses the same sponsor relation as the invitation counts, bounded to the reward range.
    String C1_TEAM_SCOPE = """
            WITH RECURSIVE c1_team AS (
                SELECT u.id, u.sandbox, u.is_deleted, 0 AS depth,
                       CAST(CONCAT('/', u.id, '/') AS CHAR(192)) AS path
                  FROM nx_user u
                 WHERE u.id = #{userId} AND u.is_deleted = 0
                UNION ALL
                SELECT member.id, member.sandbox, member.is_deleted, team.depth + 1,
                       CONCAT(team.path, member.id, '/')
                  FROM c1_team team
                  JOIN nx_user member ON member.sponsor_user_id = team.id AND member.sandbox = team.sandbox
                 WHERE team.depth < 7 AND LOCATE(CONCAT('/', member.id, '/'), team.path) = 0
            )
            """;

    String C1_VALID_PAID_ORDER = """
            o.is_deleted = 0 AND o.amount_usdt > 0
            AND o.payment_status IN ('PAID', 'CONFIRMED', 'SUCCESS')
            AND o.order_status NOT IN ('PENDING_PAYMENT', 'PAYMENT_FAILED', 'FAILED', 'CANCELLED', 'CANCELED',
                                       'CLOSED', 'EXPIRED', 'REFUNDED', 'CHARGEBACK', 'DISPUTED', 'REVERSED')
            """;

    /**
     * C1 推荐团队成员。
     *
     * <p>🔴 昵称必须 JOIN `nx_user` 取**实时**值(zentao #230)。`nx_team_member.nickname`
     * 是入队时写下的反规范化副本,用户改名后它不会跟着变 —— 于是 C1 推荐团队表格
     * 一直显示旧昵称,而同一页的账户摘要显示的是新昵称,同一个人的名字在一屏里对不上。
     * 历史投影的 `member_user_id` 可能与页面展示的 `member_no` 不一致，因此规范 U 编号优先用于
     * 定位用户；非规范编号仍兼容 `member_user_id`。用户行缺失时用反规范化昵称兜底；已删除账户和
     * 相隔 8 次以上的成员在 LIMIT 前排除。</p>
     */
    @Select(C1_TEAM_SCOPE + """
            SELECT COALESCE(u.id, tm.member_user_id) AS memberUserId,
                   tm.member_no AS memberNo,
                   COALESCE(u.nickname, tm.nickname) AS nickname,
                   tm.v_rank AS vRank,
                   tm.level,
                   COALESCE((SELECT SUM(o.amount_usdt) FROM nx_order o
                              WHERE o.user_id = contribution.id AND
            """ + C1_VALID_PAID_ORDER + """
                   ), 0) AS volume,
                   tm.created_at AS createdAt
              FROM nx_team_member tm
              LEFT JOIN nx_user u
                ON u.id = CASE
                              WHEN tm.member_no REGEXP '^U[0-9]{8,}$'
                                  THEN CAST(SUBSTRING(tm.member_no, 2) AS UNSIGNED)
                              ELSE tm.member_user_id
                          END
              LEFT JOIN c1_team contribution
                ON contribution.id = u.id AND contribution.depth > 0 AND contribution.is_deleted = 0
             WHERE tm.user_id = #{userId}
               AND tm.is_deleted = 0
               AND tm.level BETWEEN 1 AND 7
               AND COALESCE(u.id, tm.member_user_id) <> #{userId}
               AND (u.id IS NULL OR u.is_deleted = 0)
             ORDER BY tm.level ASC, tm.volume DESC, tm.id DESC
             LIMIT #{limit}
            """)
    List<UserTeamMemberView> teamMembers(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("""
            SELECT COUNT(*)
              FROM nx_team_member
             WHERE user_id = #{userId}
               AND level >= 1
               AND is_deleted = 0
            """)
    long countTeamMembers(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_team_member
             WHERE user_id = #{userId}
               AND level = 1
               AND is_deleted = 0
            """)
    long countDirectTeamMembers(@Param("userId") Long userId);

    @Select(C1_TEAM_SCOPE + """
            SELECT COALESCE(SUM(o.amount_usdt), 0)
              FROM c1_team team
              JOIN nx_order o ON o.user_id = team.id
             WHERE team.depth > 0 AND team.is_deleted = 0
               AND
            """ + C1_VALID_PAID_ORDER)
    BigDecimal sumTeamVolume(@Param("userId") Long userId);

    @Select("""
            SELECT id AS notificationId, biz_no AS bizNo,
                   type,
                   title,
                   body,
                   read_flag AS readFlag,
                   push_status AS pushStatus,
                   push_attempts AS pushAttempts,
                   next_push_at AS nextPushAt,
                   last_push_error AS lastPushError,
                   pushed_at AS pushedAt,
                   created_at AS createdAt
              FROM nx_notification
             WHERE user_id = #{userId}
               AND is_deleted = 0
             ORDER BY created_at DESC, id DESC
             LIMIT #{limit}
            """)
    List<UserNotificationView> notifications(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("""
            SELECT COUNT(*)
              FROM nx_notification
             WHERE user_id = #{userId}
               AND read_flag = 0
               AND is_deleted = 0
            """)
    long countUnreadNotifications(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_notification
             WHERE user_id = #{userId}
               AND UPPER(push_status) = 'PENDING'
               AND is_deleted = 0
            """)
    long countPendingNotifications(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_notification
             WHERE user_id = #{userId}
               AND UPPER(push_status) IN ('FAILED', 'ERROR')
               AND is_deleted = 0
            """)
    long countFailedNotifications(@Param("userId") Long userId);

    @Select("""
            <script>
            SELECT l.user_id AS userId,
                   CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   UPPER(l.kind) AS kind,
                   l.reason,
                   CASE WHEN UPPER(l.status)='ACTIVE' AND l.expires_at IS NOT NULL AND l.expires_at &lt;= NOW()
                        THEN 'EXPIRED' ELSE UPPER(l.status) END AS status,
                   l.expires_at AS expiresAt,
                   l.created_by AS createdBy,
                   l.created_at AS createdAt,
                   l.released_by AS releasedBy,
                   l.release_reason AS releaseReason,
                   l.released_at AS releasedAt
              FROM nx_account_list l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.is_deleted = 0
             <if test='status != null and status != ""'>AND UPPER(l.status) = UPPER(#{status})</if>
             ORDER BY l.updated_at DESC, l.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<UserAccountListEntryView> accountLists(@Param("status") String status, @Param("limit") int limit);

    @Select("""
            SELECT l.user_id AS userId,
                   CONCAT('U', LPAD(l.user_id, GREATEST(8, LENGTH(CAST(l.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   UPPER(l.kind) AS kind,
                   l.reason,
                   CASE WHEN UPPER(l.status)='ACTIVE' AND l.expires_at IS NOT NULL AND l.expires_at <= NOW()
                        THEN 'EXPIRED' ELSE UPPER(l.status) END AS status,
                   l.expires_at AS expiresAt,
                   l.created_by AS createdBy,
                   l.created_at AS createdAt,
                   l.released_by AS releasedBy,
                   l.release_reason AS releaseReason,
                   l.released_at AS releasedAt
              FROM nx_account_list l
              LEFT JOIN nx_user u ON u.id = l.user_id AND u.is_deleted = 0
             WHERE l.user_id = #{userId} AND l.is_deleted = 0
             LIMIT 1
            """)
    UserAccountListEntryView findAccountList(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_account_list (
                user_id, kind, reason, status, expires_at, created_by, created_at, updated_at, is_deleted
            ) VALUES (
                #{userId}, #{kind}, #{reason}, 'ACTIVE', #{expiresAt}, #{operator}, NOW(), NOW(), 0
            )
            ON DUPLICATE KEY UPDATE
                kind = VALUES(kind),
                reason = VALUES(reason),
                status = 'ACTIVE',
                expires_at = VALUES(expires_at),
                created_by = VALUES(created_by),
                released_by = NULL,
                release_reason = NULL,
                released_at = NULL,
                updated_at = NOW(),
                is_deleted = 0
            """)
    int upsertAccountList(@Param("userId") Long userId, @Param("kind") String kind,
                          @Param("reason") String reason, @Param("operator") String operator,
                          @Param("expiresAt") LocalDateTime expiresAt);

    @Update("""
            UPDATE nx_account_list
               SET status = 'REMOVED',
                   released_by = #{operator},
                   release_reason = #{reason},
                   released_at = NOW(),
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND is_deleted = 0
            """)
    int removeAccountList(@Param("userId") Long userId, @Param("reason") String reason, @Param("operator") String operator);

    @Select("""
            <script>
            SELECT s.session_no AS sessionNo,
                   s.user_id AS userId,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, LENGTH(CAST(s.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   CASE
                    WHEN s.status = 'ACTIVE' AND s.expires_at &lt;= NOW() THEN 'EXPIRED'
                     ELSE UPPER(s.status)
                   END AS status,
                   s.ttl_minutes AS ttlMinutes,
                   s.operator,
                   s.reason,
                   s.expires_at AS expiresAt,
                   s.created_at AS createdAt,
                   s.terminated_at AS endedAt,
                   s.terminated_by AS endedBy,
                   s.terminate_reason AS endReason,
                   GREATEST(TIMESTAMPDIFF(MINUTE, NOW(), s.expires_at), 0) AS leftMinutes
              FROM nx_user_impersonation_session s
              LEFT JOIN nx_user u ON u.id = s.user_id AND u.is_deleted = 0
             WHERE s.is_deleted = 0
             ORDER BY s.created_at DESC, s.id DESC
            LIMIT #{limit}
            </script>
            """)
    List<UserImpersonationSessionView> impersonations(@Param("limit") int limit);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user_impersonation_session
             WHERE user_id = #{userId}
               AND is_deleted = 0
            """)
    long countImpersonationsByUser(@Param("userId") Long userId);

    @Select("""
            SELECT s.session_no AS sessionNo,
                   s.user_id AS userId,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, LENGTH(CAST(s.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   CASE
                     WHEN s.status = 'ACTIVE' AND s.expires_at <= NOW() THEN 'EXPIRED'
                     ELSE UPPER(s.status)
                   END AS status,
                   s.ttl_minutes AS ttlMinutes,
                   s.operator,
                   s.reason,
                   s.expires_at AS expiresAt,
                   s.created_at AS createdAt,
                   s.terminated_at AS endedAt,
                   s.terminated_by AS endedBy,
                   s.terminate_reason AS endReason,
                   GREATEST(TIMESTAMPDIFF(MINUTE, NOW(), s.expires_at), 0) AS leftMinutes
              FROM nx_user_impersonation_session s
              LEFT JOIN nx_user u ON u.id = s.user_id AND u.is_deleted = 0
             WHERE s.user_id = #{userId}
               AND s.is_deleted = 0
             ORDER BY s.created_at DESC, s.id DESC
             LIMIT #{limit}
            """)
    List<UserImpersonationSessionView> impersonationsByUser(
            @Param("userId") Long userId,
            @Param("limit") int limit);

    @Select("""
            <script>
            SELECT s.session_no AS sessionNo,
                   s.user_id AS userId,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, LENGTH(CAST(s.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   CASE
                    WHEN s.status = 'ACTIVE' AND s.expires_at &lt;= NOW() THEN 'EXPIRED'
                     ELSE UPPER(s.status)
                   END AS status,
                   s.ttl_minutes AS ttlMinutes,
                   s.operator,
                   s.reason,
                   s.expires_at AS expiresAt,
                   s.created_at AS createdAt,
                   s.terminated_at AS endedAt,
                   s.terminated_by AS endedBy,
                   s.terminate_reason AS endReason,
                   GREATEST(TIMESTAMPDIFF(MINUTE, NOW(), s.expires_at), 0) AS leftMinutes
              FROM nx_user_impersonation_session s
              LEFT JOIN nx_user u ON u.id = s.user_id AND u.is_deleted = 0
             WHERE s.session_no = #{sessionNo} AND s.is_deleted = 0
            LIMIT 1
            </script>
            """)
    UserImpersonationSessionView findImpersonation(@Param("sessionNo") String sessionNo);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND is_deleted=0 FOR UPDATE")
    Long lockUser(@Param("userId") Long userId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user_impersonation_session
             WHERE user_id=#{userId}
               AND status='ACTIVE'
               AND expires_at > NOW()
               AND is_deleted=0
             FOR UPDATE
            """)
    int countActiveImpersonationsByUser(@Param("userId") Long userId);

    @Select("""
            <script>
            SELECT s.session_no AS sessionNo,
                   s.user_id AS userId,
                   CONCAT('U', LPAD(s.user_id, GREATEST(8, LENGTH(CAST(s.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, CONCAT('User ', s.user_id)) AS nickname,
                   s.status,
                   s.ttl_minutes AS ttlMinutes,
                   s.operator,
                   s.reason,
                   s.expires_at AS expiresAt,
                   s.created_at AS createdAt,
                   s.terminated_at AS endedAt,
                   s.terminated_by AS endedBy,
                   s.terminate_reason AS endReason,
                   0 AS leftMinutes
              FROM nx_user_impersonation_session s
              LEFT JOIN nx_user u ON u.id=s.user_id AND u.is_deleted=0
             WHERE s.status='ACTIVE'
               AND s.expires_at &lt;= NOW()
               AND s.is_deleted=0
             ORDER BY s.expires_at ASC
             LIMIT #{limit}
            </script>
            """)
    List<UserImpersonationSessionView> expiredActiveImpersonations(@Param("limit") int limit);

    @Update("""
            UPDATE nx_user_impersonation_session
               SET status='EXPIRED',
                   terminated_by=#{operator},
                   terminate_reason=#{reason},
                   terminated_at=NOW(),
                   updated_at=NOW()
             WHERE session_no=#{sessionNo}
               AND status='ACTIVE'
               AND expires_at <= NOW()
               AND is_deleted=0
            """)
    int expireActiveImpersonation(@Param("sessionNo") String sessionNo,
                                  @Param("reason") String reason,
                                  @Param("operator") String operator);

    @Update("""
            UPDATE nx_user_impersonation_session
               SET status = 'TERMINATED',
                   terminated_by = #{operator},
                   terminate_reason = #{reason},
                   terminated_at = NOW(),
                   updated_at = NOW()
             WHERE session_no = #{sessionNo}
               AND is_deleted = 0
               AND status = 'ACTIVE'
               AND expires_at > NOW()
            """)
    int terminateActiveImpersonation(@Param("sessionNo") String sessionNo, @Param("reason") String reason, @Param("operator") String operator);

    @Update("""
            UPDATE nx_user
             SET status = #{status},
                 c2_freeze_source = CASE WHEN #{status} = 'ACTIVE' THEN NULL ELSE c2_freeze_source END,
                 c2_freeze_source_ref = CASE WHEN #{status} = 'ACTIVE' THEN NULL ELSE c2_freeze_source_ref END,
                 c2_freeze_reason = CASE WHEN #{status} = 'ACTIVE' THEN NULL ELSE c2_freeze_reason END,
                 c2_freeze_operator = CASE WHEN #{status} = 'ACTIVE' THEN NULL ELSE c2_freeze_operator END,
                 c2_frozen_at = CASE WHEN #{status} = 'ACTIVE' THEN NULL ELSE c2_frozen_at END,
                 updated_at = NOW()
             WHERE id = #{userId}
               AND is_deleted = 0
               AND status = #{expectedStatus}
            """)
    int transitionUserStatus(@Param("userId") Long userId,
                             @Param("expectedStatus") String expectedStatus,
                             @Param("status") String status);

    @Update("""
            UPDATE nx_user
               SET status = 'FROZEN',
                   c2_freeze_source = #{source},
                   c2_freeze_source_ref = #{sourceRef},
                   c2_freeze_reason = #{reason},
                   c2_freeze_operator = #{operator},
                   c2_frozen_at = NOW(),
                   updated_at = NOW()
             WHERE id = #{userId}
               AND is_deleted = 0
               AND status = #{expectedStatus}
            """)
    int freezeUserStatusWithSource(
            @Param("userId") Long userId,
            @Param("expectedStatus") String expectedStatus,
            @Param("reason") String reason,
            @Param("operator") String operator,
            @Param("source") String source,
            @Param("sourceRef") String sourceRef);

    @Select("""
            SELECT COUNT(*)
              FROM nx_user
             WHERE id = #{userId}
               AND is_deleted = 0
               AND status = 'FROZEN'
               AND c2_freeze_source = #{source}
            """)
    int countFrozenBySource(@Param("userId") Long userId, @Param("source") String source);
    @Select("SELECT COUNT(*) FROM nx_cregis_reorg_resolution WHERE user_id=#{userId} "
        +"AND (status='INVESTIGATING' OR outstanding_debt>0 OR held_amount>0)")
    int unresolvedCregisIncidents(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user
               SET status = 'ACTIVE',
                   c2_freeze_source = NULL,
                   c2_freeze_source_ref = NULL,
                   c2_freeze_reason = NULL,
                   c2_freeze_operator = NULL,
                   c2_frozen_at = NULL,
                   updated_at = NOW()
             WHERE id = #{userId}
               AND is_deleted = 0
               AND status = 'FROZEN'
               AND c2_freeze_source = #{source}
               AND c2_freeze_source_ref = #{sourceRef}
            """)
    int restoreUserStatusByFreezeSource(
            @Param("userId") Long userId,
            @Param("source") String source,
            @Param("sourceRef") String sourceRef);

    @Select("""
            <script>
            SELECT user_id AS userId,
                   refresh_token_id AS refreshTokenId,
                   device_name AS deviceName,
                   client_ip AS clientIp,
                   CASE
                     WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                    WHEN expires_at &lt;= NOW() THEN 'EXPIRED'
                     ELSE 'ACTIVE'
                   END AS status,
                   created_at AS issuedAt,
                   COALESCE(last_active_at,updated_at,created_at) AS lastActiveAt,
                   expires_at AS expiresAt,
                   revoked_at AS revokedAt
             FROM nx_user_session
             WHERE refresh_token_id = #{refreshTokenId} AND is_deleted = 0
            LIMIT 1
            </script>
            """)
    SessionRow findSession(@Param("refreshTokenId") String refreshTokenId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at = NOW(), updated_at = NOW()
             WHERE refresh_token_id = #{refreshTokenId}
               AND revoked_at IS NULL
               AND expires_at > NOW()
               AND is_deleted = 0
            """)
    int revokeSession(@Param("refreshTokenId") String refreshTokenId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at = NOW(), updated_at = NOW()
             WHERE user_id = #{userId}
               AND revoked_at IS NULL
               AND is_deleted = 0
            """)
    int revokeUserSessions(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_session
               SET revoked_at = NOW(), updated_at = NOW()
             WHERE user_id = #{userId}
               AND revoked_at IS NULL
               AND expires_at > NOW()
               AND COALESCE(last_active_at,updated_at,created_at) > DATE_SUB(NOW(), INTERVAL #{idleDays} DAY)
               AND is_deleted = 0
            """)
    int revokeActiveUserSessions(@Param("userId") Long userId, @Param("idleDays") int idleDays);

    @Update("""
            UPDATE nx_user_security
               SET two_factor_enabled = 0,
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND two_factor_enabled = 1
               AND is_deleted = 0
            """)
    int disableTwoFactor(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_user_security (
                user_id, two_factor_enabled, login_fail_count, password_reset_required,
                created_at, updated_at, is_deleted
            ) VALUES (#{userId}, 0, 0, 1, NOW(), NOW(), 0)
            ON DUPLICATE KEY UPDATE
                updated_at = IF(password_reset_required = 0, NOW(), updated_at),
                password_reset_required = IF(password_reset_required = 0, 1, password_reset_required),
                is_deleted = 0
            """)
    int markPasswordResetRequired(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_user_security (
                user_id, two_factor_enabled, login_fail_count, created_at, updated_at, is_deleted
            ) VALUES (#{userId}, 0, 0, NOW(), NOW(), 0)
            ON DUPLICATE KEY UPDATE
                login_fail_count = 0,
                updated_at = NOW(),
                is_deleted = 0
            """)
    int resetLoginFailures(@Param("userId") Long userId);

    @Delete("""
            DELETE FROM nx_user_login_guard
             WHERE user_id = #{userId}
            """)
    int clearLoginGuardsByUserId(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO nx_user_impersonation_session (
                session_no, user_id, status, ttl_minutes, operator, reason, expires_at, created_at, updated_at, is_deleted
            ) VALUES (#{sessionNo}, #{userId}, 'ACTIVE', #{ttlMinutes}, #{operator}, #{reason}, #{expiresAt},
                      DATE_SUB(#{expiresAt}, INTERVAL #{ttlMinutes} MINUTE), NOW(), 0)
            """)
    int insertImpersonationSession(@Param("sessionNo") String sessionNo, @Param("userId") Long userId,
                                   @Param("ttlMinutes") int ttlMinutes, @Param("operator") String operator,
                                   @Param("reason") String reason, @Param("expiresAt") LocalDateTime expiresAt);

    @Insert("""
            INSERT INTO nx_wallet_asset_adjustment (
                adjustment_no, user_id, asset, direction, amount, amount_usd, reason_code, reason,
                evidence_ref, idempotency_key, reversal_of, maker, status, created_at, updated_at, is_deleted
            ) VALUES (
                #{adjustmentNo}, #{userId}, #{asset}, #{direction}, #{amount}, #{amountUsd}, #{reasonCode}, #{reason},
                #{evidenceRef}, #{idempotencyKey}, #{reversalOf}, #{operator}, 'PENDING_REVIEW', NOW(), NOW(), 0)
            """)
    int insertAssetAdjustment(@Param("adjustmentNo") String adjustmentNo, @Param("userId") Long userId,
                              @Param("asset") String asset, @Param("direction") String direction,
                              @Param("amount") BigDecimal amount, @Param("amountUsd") BigDecimal amountUsd,
                              @Param("reasonCode") String reasonCode, @Param("reason") String reason,
                              @Param("evidenceRef") String evidenceRef, @Param("idempotencyKey") String idempotencyKey,
                              @Param("reversalOf") String reversalOf,
                              @Param("operator") String operator);

    @Select("""
            <script>
            SELECT COUNT(*)
              FROM nx_wallet_asset_adjustment a
              LEFT JOIN nx_user u ON u.id = a.user_id AND u.is_deleted = 0
             WHERE a.is_deleted = 0
             <if test='status != null and status != ""'>AND UPPER(a.status) = UPPER(#{status})</if>
             <if test='historyOnly != null and historyOnly'>AND UPPER(a.status) NOT IN ('PENDING', 'PENDING_REVIEW', 'SUSPENDED')</if>
             <if test='asset != null and asset != ""'>AND UPPER(a.asset) = UPPER(#{asset})</if>
             <if test='userId != null'>AND a.user_id = #{userId}</if>
             <if test='keyword != null and keyword != ""'>
               AND (a.adjustment_no LIKE CONCAT('%', #{keyword}, '%')
                    OR a.reason LIKE CONCAT('%', #{keyword}, '%')
                    OR u.nickname LIKE CONCAT('%', #{keyword}, '%')
                    OR u.phone LIKE CONCAT('%', #{keyword}, '%')
                    OR u.referral_code LIKE CONCAT('%', #{keyword}, '%')
                    OR CONCAT('U', LPAD(a.user_id, GREATEST(8, LENGTH(CAST(a.user_id AS CHAR))), '0')) LIKE CONCAT('%', #{keyword}, '%')
                    OR CAST(a.user_id AS CHAR) = #{keyword})
             </if>
            </script>
            """)
    long countAssetAdjustments(
            @Param("status") String status,
            @Param("asset") String asset,
            @Param("userId") Long userId,
            @Param("keyword") String keyword,
            @Param("historyOnly") Boolean historyOnly);

    @Select("""
            <script>
            SELECT a.adjustment_no AS adjustmentNo,
                   a.user_id AS userId,
                   CONCAT('U', LPAD(a.user_id, GREATEST(8, LENGTH(CAST(a.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   a.asset,
                   a.direction,
                   a.amount,
                   a.amount_usd AS amountUsd,
                   CONCAT(CASE WHEN a.direction = 'CREDIT' THEN '+' ELSE '-' END,
                          CASE WHEN a.asset = 'USDT' THEN CONCAT('$', CAST(a.amount AS CHAR))
                               ELSE CONCAT(CAST(a.amount AS CHAR), ' UVT') END) AS amountLabel,
                   a.reason_code AS reasonCode,
                   a.reason,
                   a.evidence_ref AS evidenceRef,
                   a.idempotency_key AS idempotencyKey,
                   a.reversal_of AS reversalOf,
                   (SELECT r.adjustment_no
                      FROM nx_wallet_asset_adjustment r
                     WHERE r.reversal_of=a.adjustment_no AND r.status='APPROVED' AND r.is_deleted=0
                     ORDER BY r.id DESC LIMIT 1) AS reversedBy,
                   a.maker,
                   a.checker,
                   a.status,
                   CASE UPPER(a.status)
                     WHEN 'PENDING' THEN '待复核'
                     WHEN 'PENDING_REVIEW' THEN '待复核'
                     WHEN 'APPROVED' THEN '已通过'
                     WHEN 'REJECTED' THEN '已驳回'
                     WHEN 'WITHDRAWN' THEN '发起人已撤回'
                     WHEN 'SUSPENDED' THEN '红线挂起'
                     ELSE a.status
                   END AS statusLabel,
                   CASE UPPER(a.status)
                     WHEN 'APPROVED' THEN 'ok'
                     WHEN 'REJECTED' THEN 'bad'
                     WHEN 'WITHDRAWN' THEN 'dim'
                     WHEN 'SUSPENDED' THEN 'bad'
                     ELSE 'warn'
                   END AS statusTone,
                   CASE WHEN a.direction = 'CREDIT' THEN 1 ELSE 0 END AS credit,
                   CASE WHEN a.amount_usd > 500 THEN 1 ELSE 0 END AS escalated,
                   a.ledger_id AS ledgerId,
                   l.balance_after AS balanceAfter,
                   CASE WHEN a.ledger_id IS NULL THEN 'D4 待过账' ELSE CONCAT('账本 #', a.ledger_id) END AS sink,
                   a.review_reason AS reviewReason,
                   a.reviewed_at AS reviewedAt,
                   a.created_at AS createdAt,
                   a.updated_at AS updatedAt
              FROM nx_wallet_asset_adjustment a
              LEFT JOIN nx_user u ON u.id = a.user_id AND u.is_deleted = 0
              LEFT JOIN nx_wallet_ledger l ON l.id = a.ledger_id AND l.is_deleted = 0
             WHERE a.is_deleted = 0
             <if test='status != null and status != ""'>AND UPPER(a.status) = UPPER(#{status})</if>
             <if test='historyOnly != null and historyOnly'>AND UPPER(a.status) NOT IN ('PENDING', 'PENDING_REVIEW', 'SUSPENDED')</if>
             <if test='asset != null and asset != ""'>AND UPPER(a.asset) = UPPER(#{asset})</if>
             <if test='userId != null'>AND a.user_id = #{userId}</if>
             <if test='keyword != null and keyword != ""'>
               AND (a.adjustment_no LIKE CONCAT('%', #{keyword}, '%')
                    OR a.reason LIKE CONCAT('%', #{keyword}, '%')
                    OR u.nickname LIKE CONCAT('%', #{keyword}, '%')
                    OR u.phone LIKE CONCAT('%', #{keyword}, '%')
                    OR u.referral_code LIKE CONCAT('%', #{keyword}, '%')
                    OR CONCAT('U', LPAD(a.user_id, GREATEST(8, LENGTH(CAST(a.user_id AS CHAR))), '0')) LIKE CONCAT('%', #{keyword}, '%')
                    OR CAST(a.user_id AS CHAR) = #{keyword})
             </if>
             ORDER BY a.created_at DESC, a.id DESC
             LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<UserAssetAdjustmentView> pageAssetAdjustments(
            @Param("status") String status,
            @Param("asset") String asset,
            @Param("userId") Long userId,
            @Param("keyword") String keyword,
            @Param("historyOnly") Boolean historyOnly,
            @Param("offset") int offset,
            @Param("pageSize") int pageSize);

    @Select("""
            SELECT a.adjustment_no AS adjustmentNo,
                   a.user_id AS userId,
                   CONCAT('U', LPAD(a.user_id, GREATEST(8, LENGTH(CAST(a.user_id AS CHAR))), '0')) AS userNo,
                   COALESCE(u.nickname, '未知用户') AS nickname,
                   a.asset,
                   a.direction,
                   a.amount,
                   a.amount_usd AS amountUsd,
                   CONCAT(CASE WHEN a.direction = 'CREDIT' THEN '+' ELSE '-' END,
                          CASE WHEN a.asset = 'USDT' THEN CONCAT('$', CAST(a.amount AS CHAR))
                               ELSE CONCAT(CAST(a.amount AS CHAR), ' UVT') END) AS amountLabel,
                   a.reason_code AS reasonCode,
                   a.reason,
                   a.evidence_ref AS evidenceRef,
                   a.idempotency_key AS idempotencyKey,
                   a.reversal_of AS reversalOf,
                   (SELECT r.adjustment_no
                      FROM nx_wallet_asset_adjustment r
                     WHERE r.reversal_of=a.adjustment_no AND r.status='APPROVED' AND r.is_deleted=0
                     ORDER BY r.id DESC LIMIT 1) AS reversedBy,
                   a.maker,
                   a.checker,
                   a.status,
                   CASE UPPER(a.status)
                     WHEN 'PENDING' THEN '待复核'
                     WHEN 'PENDING_REVIEW' THEN '待复核'
                     WHEN 'APPROVED' THEN '已通过'
                     WHEN 'REJECTED' THEN '已驳回'
                     WHEN 'SUSPENDED' THEN '红线挂起'
                     ELSE a.status
                   END AS statusLabel,
                   CASE UPPER(a.status)
                     WHEN 'APPROVED' THEN 'ok'
                     WHEN 'REJECTED' THEN 'bad'
                     WHEN 'SUSPENDED' THEN 'bad'
                     ELSE 'warn'
                   END AS statusTone,
                   CASE WHEN a.direction = 'CREDIT' THEN 1 ELSE 0 END AS credit,
                   CASE WHEN a.amount_usd > 500 THEN 1 ELSE 0 END AS escalated,
                   a.ledger_id AS ledgerId,
                   l.balance_after AS balanceAfter,
                   CASE WHEN a.ledger_id IS NULL THEN 'D4 待过账' ELSE CONCAT('账本 #', a.ledger_id) END AS sink,
                   a.review_reason AS reviewReason,
                   a.reviewed_at AS reviewedAt,
                   a.created_at AS createdAt,
                   a.updated_at AS updatedAt
              FROM nx_wallet_asset_adjustment a
              LEFT JOIN nx_user u ON u.id = a.user_id AND u.is_deleted = 0
              LEFT JOIN nx_wallet_ledger l ON l.id = a.ledger_id AND l.is_deleted = 0
             WHERE a.adjustment_no = #{adjustmentNo}
               AND a.is_deleted = 0
             LIMIT 1
            """)
    UserAssetAdjustmentView findAssetAdjustment(@Param("adjustmentNo") String adjustmentNo);

    @Select("""
            SELECT status
              FROM nx_wallet_asset_adjustment
             WHERE adjustment_no = #{adjustmentNo}
               AND is_deleted = 0
             FOR UPDATE
            """)
    String lockAssetAdjustmentStatus(@Param("adjustmentNo") String adjustmentNo);

    @Update("""
            UPDATE nx_wallet_asset_adjustment
               SET status = #{status},
                   checker = #{checker},
                   review_reason = #{reason},
                   reviewed_at = NOW(),
                   updated_at = NOW()
             WHERE adjustment_no = #{adjustmentNo}
               AND is_deleted = 0
               AND UPPER(status) IN ('PENDING', 'PENDING_REVIEW', 'SUSPENDED')
            """)
    int reviewAssetAdjustment(
            @Param("adjustmentNo") String adjustmentNo,
            @Param("status") String status,
            @Param("checker") String checker,
            @Param("reason") String reason);

    @Update("""
            UPDATE nx_wallet_asset_adjustment
               SET status = 'WITHDRAWN',
                   checker = NULL,
                   review_reason = #{reason},
                   reviewed_at = NOW(),
                   updated_at = NOW()
             WHERE adjustment_no = #{adjustmentNo}
               AND maker = #{maker}
               AND is_deleted = 0
               AND UPPER(status) IN ('PENDING', 'PENDING_REVIEW', 'SUSPENDED')
            """)
    int withdrawAssetAdjustment(
            @Param("adjustmentNo") String adjustmentNo,
            @Param("maker") String maker,
            @Param("reason") String reason);

    @Insert("""
            INSERT INTO nx_user_wallet (
                user_id,
                usdt_available,
                nex_available,
                pending_withdraw,
                lifetime_earned,
                version,
                created_at,
                updated_at,
                is_deleted
            )
            VALUES (
                #{userId},
                0,
                0,
                0,
                0,
                0,
                NOW(),
                NOW(),
                0
            )
            ON DUPLICATE KEY UPDATE
                is_deleted = 0,
                updated_at = NOW()
            """)
    int ensureUserWallet(@Param("userId") Long userId);

    /**
     * Registration is the only wallet-creation path that needs the account's
     * server-selected isolation bit. Existing wallets continue to use the
     * general ensure method above so no unrelated write path can reclassify
     * them.
     */
    @Insert("""
            INSERT INTO nx_user_wallet (
                user_id,
                usdt_available,
                nex_available,
                pending_withdraw,
                lifetime_earned,
                version,
                sandbox,
                created_at,
                updated_at,
                is_deleted
            )
            VALUES (
                #{userId},
                0,
                0,
                0,
                0,
                0,
                #{sandbox},
                NOW(),
                NOW(),
                0
            )
            ON DUPLICATE KEY UPDATE
                is_deleted = 0,
                sandbox = VALUES(sandbox),
                updated_at = NOW()
            """)
    int ensureRegisteredUserWallet(@Param("userId") Long userId, @Param("sandbox") int sandbox);

    /** INSERT-only nonce: the duplicate branch preserves both existing money and fund identity. */
    @Insert("""
            INSERT INTO nx_user_wallet
              (user_id,usdt_available,nex_available,pending_withdraw,lifetime_earned,version,
               sandbox,fund_incarnation,created_at,updated_at,is_deleted)
            VALUES (#{userId},0,0,0,0,0,#{sandbox},#{incarnation},NOW(),NOW(),0)
            ON DUPLICATE KEY UPDATE
                is_deleted = 0,
                sandbox = VALUES(sandbox),
                updated_at = NOW()
            """)
    int ensureNewRegisteredUserWallet(@Param("userId") Long userId, @Param("sandbox") int sandbox,
                                  @Param("incarnation") String incarnation);

    /**
     * A losing concurrent OAuth creator must not leave a sandbox account or
     * wallet behind after the identity unique key is won by another request.
     */
    @Update("""
            UPDATE nx_user_wallet
               SET is_deleted = 1, updated_at = NOW()
             WHERE user_id = #{userId} AND sandbox = 1 AND is_deleted = 0
            """)
    int softDeleteSandboxOAuthWallet(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user
               SET is_deleted = 1, updated_at = NOW()
             WHERE id = #{userId} AND sandbox = 1 AND is_deleted = 0
            """)
    int softDeleteSandboxOAuthUser(@Param("userId") Long userId);

    @Update("""
            <script>
            UPDATE nx_user_wallet
               SET
                   <choose>
                       <when test="asset == 'USDT'">
                           usdt_available = CASE
                               WHEN #{direction} = 'CREDIT' THEN usdt_available + #{amount}
                               ELSE usdt_available - #{amount}
                           END,
                       </when>
                       <otherwise>
                           nex_available = CASE
                               WHEN #{direction} = 'CREDIT' THEN nex_available + #{amount}
                               ELSE nex_available - #{amount}
                           END,
                       </otherwise>
                   </choose>
                   version = version + 1,
                   updated_at = NOW()
             WHERE user_id = #{userId}
               AND is_deleted = 0
               <if test="direction == 'DEBIT' and asset == 'USDT'">
                   AND usdt_available &gt;= #{amount}
               </if>
               <if test="direction == 'DEBIT' and asset != 'USDT'">
                   AND nex_available &gt;= #{amount}
               </if>
            </script>
            """)
    int applyAssetAdjustmentToWallet(
            @Param("userId") Long userId,
            @Param("asset") String asset,
            @Param("direction") String direction,
            @Param("amount") BigDecimal amount);

    @Select("""
            SELECT CASE WHEN #{asset} = 'USDT' THEN usdt_available ELSE nex_available END
              FROM nx_user_wallet
             WHERE user_id = #{userId}
               AND is_deleted = 0
             LIMIT 1
            """)
    BigDecimal findWalletAvailable(
            @Param("userId") Long userId,
            @Param("asset") String asset);

    @Insert("""
            INSERT INTO nx_wallet_ledger (
                user_id,
                biz_no,
                biz_type,
                asset,
                direction,
                amount,
                balance_after,
                status,
                remark,
                created_at,
                updated_at,
                is_deleted
            )
            VALUES (
                #{userId},
                #{adjustmentNo},
                'ADJUSTMENT',
                #{asset},
                CASE WHEN #{adjustmentDirection} = 'CREDIT' THEN 'IN' ELSE 'OUT' END,
                #{amount},
                #{balanceAfter},
                'SUCCESS',
                #{remark},
                NOW(),
                NOW(),
                0
            )
            ON DUPLICATE KEY UPDATE
                user_id = VALUES(user_id),
                biz_type = VALUES(biz_type),
                amount = VALUES(amount),
                balance_after = VALUES(balance_after),
                status = VALUES(status),
                remark = VALUES(remark),
                updated_at = NOW(),
                is_deleted = 0
            """)
    int upsertApprovedAssetAdjustmentLedger(
            @Param("adjustmentNo") String adjustmentNo,
            @Param("userId") Long userId,
            @Param("asset") String asset,
            @Param("adjustmentDirection") String adjustmentDirection,
            @Param("amount") BigDecimal amount,
            @Param("balanceAfter") BigDecimal balanceAfter,
            @Param("remark") String remark);

    @Select("""
            SELECT id
              FROM nx_wallet_ledger
             WHERE biz_no = #{adjustmentNo}
               AND asset = #{asset}
               AND direction = CASE WHEN #{adjustmentDirection} = 'CREDIT' THEN 'IN' ELSE 'OUT' END
               AND is_deleted = 0
             LIMIT 1
            """)
    Long findAssetAdjustmentLedgerId(
            @Param("adjustmentNo") String adjustmentNo,
            @Param("asset") String asset,
            @Param("adjustmentDirection") String adjustmentDirection);

    @Update("""
            UPDATE nx_wallet_asset_adjustment
               SET status = 'APPROVED',
                   checker = #{checker},
                   review_reason = #{reason},
                   reviewed_at = NOW(),
                   ledger_id = #{ledgerId},
                   updated_at = NOW()
             WHERE adjustment_no = #{adjustmentNo}
               AND is_deleted = 0
               AND UPPER(status) IN ('PENDING', 'PENDING_REVIEW', 'SUSPENDED')
            """)
    int approveAssetAdjustmentWithLedger(
            @Param("adjustmentNo") String adjustmentNo,
            @Param("checker") String checker,
            @Param("reason") String reason,
            @Param("ledgerId") Long ledgerId);

    @Select("""
            SELECT COUNT(*)
              FROM nx_wallet_asset_adjustment
             WHERE reversal_of = #{adjustmentNo}
               AND is_deleted = 0
               AND UPPER(status) <> 'REJECTED'
            """)
    int countActiveAssetAdjustmentReversals(@Param("adjustmentNo") String adjustmentNo);

    @Select("""
            SELECT COALESCE(pending_withdraw, 0)
              FROM nx_user_wallet
             WHERE user_id = #{userId}
               AND is_deleted = 0
             LIMIT 1
            """)
    BigDecimal findWalletPendingWithdraw(@Param("userId") Long userId);
}
