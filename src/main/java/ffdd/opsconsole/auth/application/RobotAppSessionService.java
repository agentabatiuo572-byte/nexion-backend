package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.auth.dto.UserLoginRequest;
import ffdd.opsconsole.auth.dto.AppSecurityStateResponse;
import ffdd.opsconsole.auth.dto.UserLoginResponse;
import ffdd.opsconsole.auth.dto.UserRefreshRequest;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.security.JwtTokenProvider;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** App credentials for a synthetic account never make a real USER session. */
@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "app-enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotAppSessionService {
    public static final String SUBJECT = "ROBOT";
    private static final String REFRESH_PREFIX = "NXROBOT1_";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int OTP_ATTEMPTS = 5;
    private static final String UNCOLLIDED = """
             AND NOT EXISTS (
                 SELECT 1 FROM nx_user u
                 WHERE u.is_deleted=0 AND u.country_code IN ('+84','84')
                   AND u.phone IN (r.phone,CONCAT('0',r.phone))
             )
            """;
    private final JdbcTemplate db;
    private final Clock clock;
    private final PasswordEncoder passwords;
    private final JwtTokenProvider tokens;
    private final PlatformConfigFacade config;

    public boolean handlesPhone(String country, String phone) {
        return find(country, phone, false) != null;
    }

    @Transactional
    public ApiResult<UserLoginResponse> passwordLogin(UserLoginRequest request, AppLoginContext context) {
        Account account = find(request.countryCode(), request.phone(), true);
        if (account == null || !account.enabled() || locked(account.id())) {
            return ApiResult.fail(401, "USER_LOGIN_INVALID_CREDENTIALS");
        }
        if (request.password() == null || request.password().length() > 64
                || !passwords.matches(request.password(), account.loginHash())) {
            failed(account.id());
            return ApiResult.fail(401, "USER_LOGIN_INVALID_CREDENTIALS");
        }
        return issue(account, context);
    }

    public boolean handlesRefresh(UserRefreshRequest request) {
        return request != null && request.refreshToken() != null && request.refreshToken().startsWith(REFRESH_PREFIX);
    }

    @Transactional
    public ApiResult<UserLoginResponse> refresh(UserRefreshRequest request) {
        String raw = request.refreshToken();
        if (raw.length() > 128) return ApiResult.fail(401, "USER_REFRESH_TOKEN_INVALID");
        var candidates = db.query("SELECT user_id FROM nx_robot_session WHERE refresh_hash=? AND revoked=0",
                (row, i) -> row.getLong(1), digest(raw));
        if (candidates.isEmpty()) return ApiResult.fail(401, "USER_REFRESH_TOKEN_INVALID");
        long user = candidates.get(0);
        var account = account(user, true);
        if (account == null || !account.enabled()) return ApiResult.fail(401, "USER_REFRESH_TOKEN_INVALID");
        var sessions = db.query("""
                SELECT session_id,surface,installation_id,execution_supported,login_attempt_id,device_name
                FROM nx_robot_session WHERE user_id=? AND refresh_hash=? AND revoked=0 AND expires_at>? FOR UPDATE
                """, this::session, user, digest(raw), Timestamp.valueOf(now()));
        if (sessions.isEmpty()) return ApiResult.fail(401, "USER_REFRESH_TOKEN_INVALID");
        Session session = sessions.get(0);
        if (session.surface() != AppSessionSurface.APP) {
            releasePhoneSlots(user);
        }
        String next = refreshSecret();
        db.update("UPDATE nx_robot_session SET refresh_hash=?,expires_at=?,last_active_at=? WHERE session_id=?",
                digest(next), Timestamp.valueOf(now().plusDays(config.sessionLifetimes().refreshDays())),
                Timestamp.valueOf(now()), session.id());
        return response(account, session, next);
    }

    @Transactional
    public ApiResult<Map<String, Object>> logout(UserRefreshRequest request) {
        int revoked = db.update("UPDATE nx_robot_session SET revoked=1 WHERE refresh_hash=? AND revoked=0",
                digest(request.refreshToken()));
        return ApiResult.ok(Map.of("revoked", revoked > 0));
    }

    public static boolean isRobot(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && authentication.getDetails() instanceof Map<?, ?> detail && SUBJECT.equals(detail.get("subjectType"));
    }

    public static boolean allowsRequest(String method, String path) {
        return ("GET".equals(method) && List.of("/api/app/security", "/api/app/profile", "/api/deposits", "/api/deposits/policy",
                "/api/app/payments/config", "/api/app/deposits/vietqr/intents",
                "/api/app/purchase-payment-policy", "/api/withdrawals", "/api/withdrawals/policy",
                "/api/app/wallet/bills", "/api/app/wallet/bills/summary",
                "/api/app/security/payment-password", "/api/orders", "/api/orders/commands", "/api/store/purchase-eligibility",
                "/api/app/team/insights/leadership-pool", "/api/team/rank", "/api/team/binary", "/api/devices/earnings", "/api/vouchers",
                "/api/withdrawals/bank/config", "/api/withdrawals/bank/recovery",
                "/api/store/catalog", "/api/store/bundle-discount", "/api/promotions", "/api/promotion-rewards",
                "/api/app/support/advisor", "/api/app/support/conversation-categories", "/api/app/support/conversations",
                "/api/app/support/conversations/cursor", "/api/app/support/attachments/policy", "/api/app/support/conversation-dismissals",
                "/api/trial/state", "/api/trial/purchase-options", "/api/trial/eligibility",
                "/api/app/team/ambassador-applications", "/api/app/team/ambassador-applications/policy",
                "/api/app/team/ambassador-applications/latest",
                "/api/app/home/overview", "/api/product/phase", "/api/earnings/release-status",
                "/api/tasks/assignments", "/api/tasks/v2/assignments", "/api/tasks/receipts",
                "/api/tasks/v2/settlements", "/api/app/network/device-rank", "/api/app/team/network",
                "/api/app/team/insights/commissions", "/api/app/team/insights/unilevel",
                "/api/app/team/insights/leaderboard", "/api/app/team/insights/direct-referral",
                "/api/app/team/quota", "/api/app/proof",
                "/api/payout-addresses").contains(path))
                || ("GET".equals(method) && path.matches("/api/tasks/(?:receipts|v2/settlements)/[^/]+"))
                || ("GET".equals(method) && path.matches("/api/promotions/[A-Za-z0-9][A-Za-z0-9._-]{0,127}(?:/banner/[1-9][0-9]*)?"))
                || ("GET".equals(method) && path.matches("/api/promotion-rewards/[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
                || ("GET".equals(method) && path.matches("/api/app/profile/avatar/image/[1-9][0-9]{0,18}/[a-f0-9]{64}"))
                || ("GET".equals(method) && path.matches("/api/app/team/ambassador-applications/[1-9][0-9]{0,18}/materials"))
                || ("GET".equals(method) && path.matches("/api/app/payment-commands/(?:trial-convert|order-pay)/(?:[A-Za-z0-9._:-]|%3[Aa]){1,128}"))
                || ("GET".equals(method) && path.matches("/api/trial/commands/(?:start|cancel)"))
                || ("GET".equals(method) && path.matches("/api/app/support/commands/(?:[A-Za-z0-9._:-]|%3[Aa]){8,128}"))
                || ("POST".equals(method) && List.of("/api/app/support/attachments", "/api/app/support/realtime-ticket").contains(path))
                || ("GET".equals(method) && path.matches("/api/app/support/attachments/[a-f0-9-]{36}/content"))
                || ("DELETE".equals(method) && path.matches("/api/app/support/attachments/[a-f0-9-]{36}"))
                || ("GET".equals(method) && path.matches("/api/app/support/conversations/RC-[A-F0-9-]{36}"))
                || ("POST".equals(method) && path.matches("/api/app/support/conversations/RC-[A-F0-9-]{36}/(?:read|replies)"))
                || ("GET".equals(method) && path.matches("/api/withdrawals/bank/(?:quotes/BQ-[a-f0-9]{32}|orders/WD-RB[A-F0-9]{32})"))
                || ("POST".equals(method) && path.matches("/api/withdrawals/bank/quotes/BQ-[a-f0-9]{32}/abandon"))
                || ("POST".equals(method) && path.matches("/api/(?:app/)?orders/(?:RO-[A-F0-9-]{36}|TRC-[A-F0-9]{32})/(?:pay|cancel|hide)"))
                || ("POST".equals(method) && path.matches("/api/vouchers/(?:[A-Za-z0-9._:-]|%3[Aa]){1,64}/(?:claim|popup-seen)"))
                || ("GET".equals(method) && path.matches("/api/team/rank/salary/claims/(?:[A-Za-z0-9._:-]|%3[Aa]){8,96}"))
                || ("GET".equals(method) && path.matches("/api/withdrawals/(?:RW-[A-F0-9-]{36}|WD-RB[A-F0-9]{32})"))
                || ("GET".equals(method) && path.matches("/api/withdrawals/attempts/(?:[A-Za-z0-9_:-]|%3[Aa]){8,128}"))
                || ("POST".equals(method) && path.matches("/api/withdrawals/attempts/(?:[A-Za-z0-9_:-]|%3[Aa]){8,128}/abandon"))
                || ("POST".equals(method) && List.of("/auth/users/refresh", "/auth/users/logout",
                        "/api/orders", "/api/orders/quote", "/api/orders/bundle", "/api/team/rank/salary/claim",
                        "/api/app/team/ambassador-applications", "/api/app/profile/avatar",
                        "/api/app/support/conversations",
                        "/api/trial/start", "/api/trial/cancel", "/api/trial/convert",
                        "/api/withdrawals/bank/quotes", "/api/withdrawals/bank/orders", "/api/withdrawals/bank/beneficiary",
                        "/api/withdrawals/bank/beneficiary/otp", "/api/withdrawals/bank/beneficiary/verify",
                        "/api/withdrawals", "/api/withdrawals/eligibility").contains(path));
    }

    public AppSecurityStateResponse security(Authentication authentication) {
        long userId = Long.parseLong(authentication.getName());
        String current = (String) ((Map<?, ?>) authentication.getDetails()).get("sessionId");
        var sessions = db.query("""
                SELECT session_id,device_name,last_active_at FROM nx_robot_session
                WHERE user_id=? AND revoked=0 AND expires_at>? ORDER BY last_active_at DESC,session_id DESC
                """, (rs, index) -> new AppSecurityStateResponse.Session(rs.getString(1),
                rs.getString(2), "", rs.getObject(3, LocalDateTime.class), rs.getString(1).equals(current)),
                userId, Timestamp.valueOf(now()));
        return new AppSecurityStateResponse(false, null, sessions, null,
                List.of("PHONE_CHANGE", "THIRD_PARTY_LINK", "ACCOUNT_DELETION"));
    }

    public boolean active(long userId, String sessionId) {
        return sessionId != null && db.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM nx_robot_session s JOIN nx_robot_account r ON r.id=s.user_id
                    WHERE r.id=? AND s.session_id=? AND s.revoked=0 AND r.enabled=1 AND s.expires_at>?
                """ + UNCOLLIDED + ")", Boolean.class, userId, sessionId, Timestamp.valueOf(now()));
    }

    private ApiResult<UserLoginResponse> issue(Account account, AppLoginContext context) {
        context.validate();
        db.update("DELETE FROM nx_robot_auth_guard WHERE user_id=?", account.id());
        Session session = new Session(UUID.randomUUID().toString(), context.group(), context.installationId(),
                context.executionSupported(), context.loginAttemptId(),
                context.deviceName() == null ? context.group().deviceName() : context.deviceName());
        if (session.surface() == AppSessionSurface.APP) {
            db.update("UPDATE nx_robot_session SET revoked=1 WHERE user_id=? AND revoked=0", account.id());
        } else {
            db.update("UPDATE nx_robot_session SET revoked=1 WHERE user_id=? AND revoked=0 AND surface='APP'", account.id());
            releasePhoneSlots(account.id());
        }
        String refresh = refreshSecret();
        db.update("""
                INSERT INTO nx_robot_session(session_id,user_id,surface,installation_id,login_attempt_id,execution_supported,
                  device_name,refresh_hash,expires_at,last_active_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, session.id(), account.id(), session.surface().name(), session.installation(), session.attemptId(),
                session.execution(), session.device(), digest(refresh),
                Timestamp.valueOf(now().plusDays(config.sessionLifetimes().refreshDays())), Timestamp.valueOf(now()));
        return response(account, session, refresh);
    }

    private void releasePhoneSlots(long userId) {
        // Login and refresh already hold the robot account lock. Record exactly the slots being released.
        db.update("""
                INSERT INTO nx_robot_operation(user_id,actor,action,before_value,after_value)
                SELECT user_id,'SYSTEM','PHONE_AUTO_DEACTIVATED',
                       JSON_OBJECT('slotState','ACTIVE','deviceIds',JSON_ARRAYAGG(id)),
                       JSON_OBJECT('slotState','INVENTORY','deviceIds',JSON_ARRAYAGG(id))
                FROM nx_robot_device WHERE user_id=? AND phone_device=1 AND slot_state='ACTIVE'
                GROUP BY user_id
                """, userId);
        db.update("""
                UPDATE nx_robot_device SET slot_state='INVENTORY'
                WHERE user_id=? AND phone_device=1 AND slot_state='ACTIVE'
                """, userId);
    }

    private ApiResult<UserLoginResponse> response(Account account, Session session, String refresh) {
        String access = tokens.createToken(account.id(), SUBJECT, "U" + account.id(), List.of(), session.id(),
                Duration.ofHours(config.sessionLifetimes().accessHours()));
        var user = new UserLoginResponse.UserSession(account.id(), "+84", account.phone(), account.nickname(), true);
        return ApiResult.ok(new UserLoginResponse(access, "Bearer", user, null, null, refresh, null,
                tokens.sessionSyncKey(session.id()), session.surface().name(), session.installation(), null, session.id(),
                session.attemptId(), null, session.execution(), "SUCCEEDED"));
    }

    private Account find(String country, String input, boolean lock) {
        if (!"+84".equals(country) && !"84".equals(country)) return null;
        String phone;
        try {
            phone = SupportedUserPhonePolicy.toE164Digits(country, input).substring(2);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        var accounts = db.query("""
                SELECT r.id,r.phone,r.nickname,r.login_password_hash,r.enabled FROM nx_robot_account r WHERE r.phone=?
                """ + UNCOLLIDED + (lock ? " FOR UPDATE" : ""), this::account, phone);
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    private Account account(long id, boolean lock) {
        var accounts = db.query("""
                SELECT r.id,r.phone,r.nickname,r.login_password_hash,r.enabled FROM nx_robot_account r WHERE r.id=?
                """ + UNCOLLIDED + (lock ? " FOR UPDATE" : ""), this::account, id);
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    private Account account(ResultSet row, int index) throws SQLException {
        return new Account(row.getLong(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5));
    }

    private Session session(ResultSet row, int index) throws SQLException {
        return new Session(row.getString(1), AppSessionSurface.valueOf(row.getString(2)), row.getString(3),
                row.getBoolean(4), row.getString(5), row.getString(6));
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private boolean locked(long userId) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_auth_guard
                WHERE user_id=? AND failed_attempts>=? AND window_until>?)
                """, Boolean.class, userId, OTP_ATTEMPTS, Timestamp.valueOf(now()));
    }

    private void failed(long userId) {
        LocalDateTime now = now();
        db.update("""
                INSERT INTO nx_robot_auth_guard(user_id,failed_attempts,window_until) VALUES (?,1,?)
                ON DUPLICATE KEY UPDATE
                   failed_attempts=CASE WHEN window_until<=? THEN 1 ELSE failed_attempts+1 END,
                   window_until=CASE WHEN window_until<=? THEN VALUES(window_until) ELSE window_until END
                """, userId, Timestamp.valueOf(now.plusMinutes(5)), Timestamp.valueOf(now), Timestamp.valueOf(now));
    }

    private static String phoneHint(String phone) {
        return "+84 " + phone.substring(0, 3) + "****" + phone.substring(5);
    }

    private static String refreshSecret() {
        byte[] value = new byte[32];
        RANDOM.nextBytes(value);
        return REFRESH_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private record Account(long id, String phone, String nickname, String loginHash, boolean enabled) {}
    private record Session(String id, AppSessionSurface surface, String installation, boolean execution,
                           String attemptId, String device) {}
}
