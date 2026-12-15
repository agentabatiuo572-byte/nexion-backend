package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.auth.dto.AppPasswordChangeRequest;
import ffdd.opsconsole.auth.dto.AppSecurityMutationResponse;
import ffdd.opsconsole.auth.dto.UserLoginRequest;
import ffdd.opsconsole.auth.dto.AppSecurityStateResponse;
import ffdd.opsconsole.auth.dto.UserLoginResponse;
import ffdd.opsconsole.auth.dto.UserRefreshRequest;
import ffdd.opsconsole.auth.dto.UserTwoFactorLoginRequest;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.JwtTokenProvider;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import ffdd.opsconsole.user.application.RobotAppOtpService;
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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** App credentials for a synthetic account never make a real USER session. */
@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "app-enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotAppSessionService {
    public static final String SUBJECT = "ROBOT";
    private static final String REFRESH_PREFIX = "NXROBOT1_";
    private static final String LOGIN_OTP_PURPOSE = "LOGIN2FA";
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
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotLoginAttemptStore loginAttempts;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotAppOtpService loginOtp;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-first-enabled:false}")
    private boolean phase2FirstEnabled;

    public boolean handlesPhone(String country, String phone) {
        return find(country, phone, false) != null;
    }

    @Transactional
    public ApiResult<UserLoginResponse> passwordLogin(UserLoginRequest request, AppLoginContext context) {
        Account account = passwordAccount(request.countryCode(), request.phone(), request.password());
        if (account == null) return ApiResult.fail(401, "USER_LOGIN_INVALID_CREDENTIALS");
        if (!phase2FirstEnabled && !account.twoFactorEnabled() && !handlesLoginAttempt(context.loginAttemptId())) {
            return issue(account, context, refreshSecret());
        }
        if (loginAttempts == null || loginOtp == null) return ApiResult.fail(403, "ROBOT_OPERATION_FORBIDDEN");
        context.validate();
        var previous = loginAttempts.find(context.loginAttemptId());
        if (previous != null) return loginReceipt(account, previous, context);
        String challenge = null;
        if (account.twoFactorEnabled()) {
            var policy = AppOtpPolicy.load(config);
            var now = clock.instant();
            if (loginOtp.issuedSince(account.id(), LOGIN_OTP_PURPOSE, now.minusSeconds(policy.cooldownSeconds())) > 0) {
                return ApiResult.fail(429, "USER_OTP_SEND_RATE_LIMITED");
            }
            challenge = "R2FA-" + UUID.randomUUID().toString().replace("-", "");
            loginOtp.invalidate(account.id(), LOGIN_OTP_PURPOSE);
            loginOtp.issue(account.id(), LOGIN_OTP_PURPOSE, context.loginAttemptId(), challenge,
                    now.plusSeconds(policy.ttlMinutes() * 60L));
        }
        loginAttempts.start(account.id(), context, account.phone(), challenge);
        return challenge == null ? completeAttempt(account, context) : challenge(account, challenge);
    }

    public boolean handlesLoginAttempt(String id) {
        return loginAttempts != null && loginAttempts.handles(id);
    }

    public boolean handlesTwoFactorChallenge(UserTwoFactorLoginRequest request) {
        return loginAttempts != null && request != null && (handlesPhone(request.countryCode(), request.phone())
                || (request.challengeNo() != null && request.challengeNo().trim().startsWith("R2FA-")));
    }

    @Transactional
    public ApiResult<UserLoginResponse> completeTwoFactorLogin(UserTwoFactorLoginRequest request, AppLoginContext context) {
        if (request.challengeNo() == null || !request.challengeNo().trim().matches("R2FA-[a-f0-9]{32}")
                || request.code() == null || !request.code().trim().matches("[0-9]{6}")) {
            return ApiResult.fail(422, "USER_TWO_FACTOR_CHALLENGE_INVALID");
        }
        context.validate();
        Account account = passwordAccount(request.countryCode(), request.phone(), request.password());
        if (account == null) return ApiResult.fail(401, "USER_LOGIN_INVALID_CREDENTIALS");
        var attempt = loginAttempts.find(context.loginAttemptId());
        loginAttempts.validate(attempt, context);
        requireAttemptOwner(account, attempt);
        if (attempt.session() != null) return loginReceipt(account, attempt, context);
        if (!account.twoFactorEnabled()) return ApiResult.fail(409, "USER_TWO_FACTOR_NOT_REQUIRED");
        if (loginOtp.openExpiry(account.id(), LOGIN_OTP_PURPOSE, attempt.id(), attempt.challenge()) == null) {
            return ApiResult.fail(401, "USER_TWO_FACTOR_OTP_INVALID_OR_EXPIRED");
        }
        if (!loginOtp.verify(account.id(), LOGIN_OTP_PURPOSE, attempt.id(), attempt.challenge(), request.code().trim(),
                AppOtpPolicy.securityVerifyAttempts(config))) {
            failed(account.id());
            return ApiResult.fail(422, "USER_TWO_FACTOR_CHALLENGE_INVALID");
        }
        return completeAttempt(account, context);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<UserLoginResponse> recoverLogin(AppLoginContext context) {
        context.validate();
        var attempt = loginAttempts.find(context.loginAttemptId());
        loginAttempts.validate(attempt, context);
        var account = account(attempt.user(), true);
        if (account == null || !account.enabled()) return ApiResult.fail(403, "USER_REFRESH_NOT_ALLOWED");
        return loginReceipt(account, loginAttempts.find(context.loginAttemptId()), context);
    }

    private Account passwordAccount(String country, String phone, String password) {
        Account account = find(country, phone, true);
        if (account == null || !account.enabled() || locked(account.id())) return null;
        if (password == null || password.length() > 64 || !passwords.matches(password, account.loginHash())) {
            failed(account.id());
            return null;
        }
        return account;
    }

    private ApiResult<UserLoginResponse> completeAttempt(Account account, AppLoginContext context) {
        var result = issue(account, context, attemptRefresh(account.id(), context));
        loginAttempts.committed(account.id(), context, result.getData().sessionChainId());
        return result;
    }

    private ApiResult<UserLoginResponse> loginReceipt(Account account, RobotLoginAttemptStore.Attempt attempt,
            AppLoginContext context) {
        loginAttempts.validate(attempt, context);
        requireAttemptOwner(account, attempt);
        if (attempt.session() == null) {
            return account.twoFactorEnabled() && attempt.challenge() != null
                    && loginOtp.openExpiry(account.id(), LOGIN_OTP_PURPOSE, attempt.id(), attempt.challenge()) != null
                    ? challenge(account, attempt.challenge()) : ApiResult.fail(401, "USER_TWO_FACTOR_OTP_INVALID_OR_EXPIRED");
        }
        var receipt = db.query("""
                SELECT session_id,surface,installation_id,execution_supported,login_attempt_id,device_name,refresh_hash,revoked,expires_at
                FROM nx_robot_session WHERE user_id=? AND session_id=? AND login_attempt_id=?
                """, (rs, i) -> new SessionReceipt(session(rs, i), rs.getString(7), rs.getBoolean(8),
                rs.getObject(9, LocalDateTime.class)), account.id(), attempt.session(), attempt.id())
                .stream().findFirst().orElse(null);
        String refresh = attemptRefresh(account.id(), context);
        String ended = receipt == null || receipt.revoked() ? "SESSION_REPLACED"
                : !receipt.expires().isAfter(now()) ? "SESSION_EXPIRED"
                : !digest(refresh).equals(receipt.refreshHash()) ? "SESSION_ROTATED" : null;
        return ended == null ? response(account, receipt.session(), refresh)
                : ApiResult.ok(UserLoginResponse.ended(ended));
    }

    private void requireAttemptOwner(Account account, RobotLoginAttemptStore.Attempt attempt) {
        if (account.id() != attempt.user() || account.phone() == null
                || !digest(account.phone()).equals(attempt.phoneHash())) {
            throw new BizException(409, "LOGIN_ATTEMPT_CONTEXT_MISMATCH");
        }
    }

    private String attemptRefresh(long user, AppLoginContext context) {
        return REFRESH_PREFIX + tokens.refreshSuccessor(context.recoveryProof(),
                "ROBOT_LOGIN_ATTEMPT_V1:" + user + ":" + context.loginAttemptId());
    }

    private ApiResult<UserLoginResponse> challenge(Account account, String challenge) {
        String masked = "****" + account.phone().substring(account.phone().length() - 4);
        return ApiResult.fail(428, "USER_TWO_FACTOR_VERIFICATION_REQUIRED", UserLoginResponse.challenge(
                new UserLoginResponse.UserSession(account.id(), "+84", masked, account.nickname(), true), challenge, masked));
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

    public static String sessionId(Authentication authentication) {
        if (!isRobot(authentication) || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !(details.get("sessionId") instanceof String id) || id.isBlank()) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        return id;
    }

    public static boolean allowsPhase2SecondRequest(String method, String path) {
        return ("GET".equals(method) && (path.matches("/api/content/learning/courses(?:/[^/]+(?:/quiz/receipts/[^/]+)?)?")
                    || path.matches("/api/app/referral-rewards(?:/welcome-gift)?")
                    || path.equals("/api/events") || path.equals("/api/events/genesis-raffle")
                    || path.matches("/api/events/[^/]+/(?:detail|spin/state|commands/(?:join|claim|reminder))")))
                || ("POST".equals(method) && (path.matches("/api/content/learning/courses/[^/]+/(?:start|complete|quiz)")
                    || path.matches("/api/events/[^/]+/(?:join|claim|reminder|spin)")
                    || path.matches("/api/events/genesis-raffle/[^/]+/enter")));
    }

    public static boolean allowsPhase2FirstRequest(String method, String path) {
        if ("POST".equals(method)) {
            return path.equals("/api/legal/risk-disclosure/acknowledgment")
                    || path.matches("/api/legal/risk-disclosure/gates/[^/]+/check")
                    || path.equals("/api/legal/terms/acknowledgment")
                    || path.equals("/api/share/event")
                    || path.equals("/api/exchange")
                    || path.equals("/api/points/sign-in") || path.equals("/api/points/streak-saver/use")
                    || path.matches("/api/points/(?:power-ups/[^/]+/activate|milestones/[^/]+/claim)")
                    || path.equals("/api/earnings/milestones/evaluate")
                    || path.matches("/api/quests/[^/]+/claim")
                    || path.matches("/api/growth/day-one/page-observations/[^/]+")
                    || path.matches("/api/store/products/[^/]+/detail-observation")
                    || path.equals("/api/genesis/secondary-market/observation")
                    || path.equals("/api/notifications/read-all")
                    || path.matches("/api/notifications/[^/]+/(?:read|actions)")
                    || path.matches("/api/app/support/conversations/RC-[A-F0-9-]{36}/dismiss")
                    || path.equals("/api/goals")
                    || path.matches("/api/goals/[^/]+/status")
                    || path.matches("/api/store/notifications(?:/[^/]+)?");
        }
        if ("GET".equals(method)) {
            return path.equals("/api/legal/risk-disclosure/current")
                    || path.equals("/api/goals")
                    || path.equals("/api/goals/recommendation")
                    || path.equals("/api/notifications")
                    || path.equals("/api/exchange") || path.equals("/api/exchange/recovery")
                    || path.equals("/api/points/state")
                    || path.equals("/api/quests/state")
                    || path.matches("/api/promotions/[A-Za-z0-9][A-Za-z0-9._-]{0,127}/referral-progress")
                    || path.matches("/api/promotion-commands/[^/]+")
                    || path.equals("/api/me/notification-preferences")
                    || path.equals("/api/notifications/preferences")
                    || path.matches("/api/store/notifications(?:/[^/]+)?");
        }
        if ("PATCH".equals(method)) {
            return path.equals("/api/me/notification-preferences") || path.equals("/api/notifications/preferences");
        }
        return "DELETE".equals(method) && (path.matches("/api/store/notifications/[^/]+")
                || path.matches("/api/goals/[^/]+") || path.matches("/api/notifications/[^/]+")
                || path.matches("/api/app/support/conversations/RC-[A-F0-9-]{36}"));
    }

    public static boolean allowsRequest(String method, String path) {
        if ("GET".equals(method) && "/api/gift-codes/claims".equals(path)) return true;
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
                || ("POST".equals(method) && path.matches("/api/vouchers/(?:[A-Za-z0-9._:-]|%3[Aa]){1,80}/(?:claim|popup-seen)"))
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
                        "/api/withdrawals/bank/beneficiary/bank",
                        "/api/withdrawals", "/api/withdrawals/eligibility").contains(path))
                || ("GET".equals(method) && List.of("/api/app/profile/nickname-candidates",
                        "/api/genesis/account", "/api/genesis/points", "/api/genesis/eligibility",
                        "/api/stakes", "/api/stakes/open-status", "/api/payment-methods",
                        "/api/app/payments/fx-quote", "/api/app/deposits/vietqr/receipts", "/api/app/purchase-payment-intents",
                        "/api/app/support/strong-reminder", "/api/app/support/conversation-management", "/api/app/support/faqs/page",
                        "/api/legal/risk-disclosure/public/current", "/api/legal/terms/current", "/api/storefront/activity").contains(path))
                || ("GET".equals(method) && path.matches("/api/app/security/(?:password|payment-password)/commands/(?:[A-Za-z0-9:_-]|%3[Aa]){8,128}"))
                || ("GET".equals(method) && path.matches("/api/app/deposits/vietqr/intents/[^/]+"))
                || ("GET".equals(method) && path.matches("/api/app/purchase-payment-intents/(?:(?:by-order|snapshots)/)?[^/]+"))
                || ("GET".equals(method) && path.matches("/api/content/positions/[^/]+"))
                || ("GET".equals(method) && path.matches("/api/app/support/advisor/avatar/[1-9][0-9]{0,18}"))
                || ("GET".equals(method) && path.matches("/api/storefront/products/[^/]+/social-proof"))
                || ("POST".equals(method) && List.of("/api/app/security/password", "/api/app/security/sessions/revoke-others",
                        "/auth/users/session/discard", "/api/app/security/two-factor/challenge",
                        "/api/payout-addresses/otp/send", "/api/genesis/purchase", "/api/app/analytics/events",
                        "/api/app/presence/heartbeat", "/api/app/download-clicks").contains(path))
                || ("POST".equals(method) && path.matches("/api/app/security/sessions/[A-Za-z0-9_-]{1,128}/revoke"))
                || ("POST".equals(method) && path.matches("/api/app/security/payment-password/(?:setup|change(?:/verify)?|reset(?:/challenge|/verify)?)"))
                || ("POST".equals(method) && path.matches("/api/content/(?:experiments/[^/]+/convert|trust/sections/[^/]+/view)"))
                || ("PUT".equals(method) && List.of("/api/app/profile", "/api/app/profile/language",
                        "/api/app/security/two-factor", "/api/payout-addresses").contains(path))
                || (("PUT".equals(method) || "DELETE".equals(method)) && path.matches("/api/me/push-installations/[^/]+"));
    }

    public AppSecurityStateResponse security(Authentication authentication) {
        long userId = Long.parseLong(authentication.getName());
        String current = sessionId(authentication);
        var sessions = db.query("""
                SELECT session_id,device_name,last_active_at FROM nx_robot_session
                WHERE user_id=? AND revoked=0 AND expires_at>? ORDER BY last_active_at DESC,session_id DESC
                """, (rs, index) -> new AppSecurityStateResponse.Session(rs.getString(1),
                rs.getString(2), "", rs.getObject(3, LocalDateTime.class), rs.getString(1).equals(current)),
                userId, Timestamp.valueOf(now()));
        LocalDateTime changedAt = db.queryForObject("""
                SELECT MAX(created_at) FROM nx_robot_operation WHERE user_id=? AND action='PASSWORDS'
                  AND JSON_UNQUOTE(JSON_EXTRACT(after_value,'$.loginPasswordReset'))='true'
                """, LocalDateTime.class, userId);
        boolean twoFactor = Boolean.TRUE.equals(db.queryForObject(
                "SELECT two_factor_enabled FROM nx_robot_account WHERE id=?", Boolean.class, userId));
        return new AppSecurityStateResponse(twoFactor, changedAt, sessions, null,
                List.of("PHONE_CHANGE", "THIRD_PARTY_LINK", "ACCOUNT_DELETION"));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void changeTwoFactor(long user, boolean enabled) {
        db.update("UPDATE nx_robot_account SET two_factor_enabled=? WHERE id=?", enabled, user);
        if (!enabled) loginOtp.invalidate(user, LOGIN_OTP_PURPOSE);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void requireActiveSession(long user, String sessionId) {
        var sessions = db.queryForList("""
                SELECT session_id FROM nx_robot_session
                WHERE user_id=? AND session_id=? AND revoked=0 AND expires_at>? FOR UPDATE
                """, String.class, user, sessionId, Timestamp.valueOf(now()));
        if (sessions.isEmpty()) throw new BizException(401, "USER_AUTH_REQUIRED");
    }

    @Transactional(noRollbackFor = CurrentPasswordRejection.class)
    public AppSecurityMutationResponse changePassword(Authentication auth, String key, AppPasswordChangeRequest request) {
        long userId = Long.parseLong(auth.getName());
        String session = sessionId(auth);
        String receiptKey = passwordReceiptKey(session, key);
        Account account = requireActiveAccount(userId);
        var receipt = passwordReceipt(userId, receiptKey);
        if (receipt != null) {
            if (request == null || !matchesPassword(request.newPassword(), account.loginHash())) {
                throw new BizException(409, "PASSWORD_COMMAND_INPUT_CHANGED");
            }
            return receipt;
        }
        if (request == null || !AppUserRegistrationService.validPassword(request.newPassword(), account.phone())) {
            throw new BizException(422, "USER_NEW_PASSWORD_POLICY_REJECTED");
        }
        verifyCurrentPassword(account, request.currentPassword());
        if (matchesPassword(request.newPassword(), account.loginHash())) {
            throw new CurrentPasswordRejection(422, "USER_NEW_PASSWORD_MUST_DIFFER");
        }
        db.update("UPDATE nx_robot_account SET login_password_hash=? WHERE id=?",
                passwords.encode(request.newPassword()), userId);
        int revoked = db.update("UPDATE nx_robot_session SET revoked=1 WHERE user_id=? AND revoked=0 AND session_id<>?",
                userId, session);
        LocalDateTime changedAt = now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        db.update("""
                INSERT INTO nx_robot_operation(user_id,actor,action,after_value,command_key,created_at)
                VALUES (?,?,'PASSWORDS',JSON_OBJECT('loginPasswordReset',CAST('true' AS JSON),'revokedSessionCount',?),?,?)
                """, userId, "user:" + userId, revoked, receiptKey, Timestamp.valueOf(changedAt));
        return AppSecurityMutationResponse.password(changedAt, revoked);
    }

    public AppSecurityMutationResponse passwordCommand(Authentication auth, String key) {
        return passwordReceipt(Long.parseLong(auth.getName()), passwordReceiptKey(sessionId(auth), key));
    }

    private AppSecurityMutationResponse passwordReceipt(long userId, String receiptKey) {
        return db.query("""
                SELECT created_at,JSON_UNQUOTE(JSON_EXTRACT(after_value,'$.revokedSessionCount'))
                FROM nx_robot_operation WHERE user_id=? AND action='PASSWORDS' AND command_key=?
                  AND JSON_CONTAINS_PATH(after_value,'one','$.revokedSessionCount')
                ORDER BY id DESC LIMIT 1
                """, (row, index) -> AppSecurityMutationResponse.password(
                row.getObject(1, LocalDateTime.class), row.getInt(2)), userId, receiptKey).stream().findFirst().orElse(null);
    }

    private String passwordReceiptKey(String session, String key) {
        if (key == null || !key.matches("[A-Za-z0-9:_-]{8,128}")) {
            throw new BizException(422, "PASSWORD_COMMAND_KEY_INVALID");
        }
        return digest(session + "|" + key);
    }

    @Transactional(noRollbackFor = CurrentPasswordRejection.class)
    public String requireCurrentPassword(long userId, String password) {
        Account account = requireActiveAccount(userId);
        verifyCurrentPassword(account, password);
        return account.phone();
    }

    private Account requireActiveAccount(long userId) {
        var accounts = db.query("""
                SELECT id,phone,nickname,login_password_hash,enabled,two_factor_enabled FROM nx_robot_account WHERE id=? FOR UPDATE
                """, this::account, userId);
        if (accounts.isEmpty() || !accounts.get(0).enabled()) throw new BizException(401, "USER_AUTH_REQUIRED");
        return accounts.get(0);
    }

    private void verifyCurrentPassword(Account account, String password) {
        // The account row is already locked. This window is independent of password login.
        String key = "SECPASS-" + account.id();
        LocalDateTime now = now();
        var guard = db.query("""
                SELECT attempts,consumed,expires_at FROM nx_robot_otp_challenge
                WHERE challenge_no=? AND user_id=? AND expires_at>=?
                """, (row, index) -> new SecurityPasswordWindow(row.getInt(1), row.getBoolean(2),
                row.getObject(3, LocalDateTime.class)), key, account.id(), Timestamp.valueOf(now))
                .stream().findFirst().orElse(null);
        if (guard != null && guard.locked() && guard.until().isAfter(now)) {
            throw new CurrentPasswordRejection(429, "USER_SECURITY_VERIFICATION_RATE_LIMITED");
        }
        if (matchesPassword(password, account.loginHash())) {
            db.update("DELETE FROM nx_robot_otp_challenge WHERE challenge_no=? AND user_id=?", key, account.id());
            return;
        }
        int attempts = guard == null || guard.locked() ? 1 : guard.attempts() + 1;
        boolean locked = attempts >= AppUserSecurityVerificationGuard.MAX_FAILURES;
        LocalDateTime until = guard == null || guard.locked() || locked
                ? now.plusMinutes(AppUserSecurityVerificationGuard.WINDOW_MINUTES) : guard.until();
        db.update("""
                INSERT INTO nx_robot_otp_challenge(challenge_no,user_id,expires_at,attempts,consumed) VALUES (?,?,?,?,?)
                ON DUPLICATE KEY UPDATE expires_at=VALUES(expires_at),attempts=VALUES(attempts),consumed=VALUES(consumed)
                """, key, account.id(), Timestamp.valueOf(until), attempts, locked);
        if (locked) throw new CurrentPasswordRejection(429, "USER_SECURITY_VERIFICATION_RATE_LIMITED");
        throw new CurrentPasswordRejection(401, "CURRENT_PASSWORD_INVALID");
    }

    private boolean matchesPassword(String password, String hash) {
        return password != null && !password.isBlank() && password.length() <= 64 && passwords.matches(password, hash);
    }

    private record SecurityPasswordWindow(int attempts, boolean locked, LocalDateTime until) {}

    public static class CurrentPasswordRejection extends BizException {
        CurrentPasswordRejection(int code, String message) { super(code, message); }
    }

    @Transactional
    public AppSecurityMutationResponse revokeSession(Authentication auth, String target) {
        long userId = Long.parseLong(auth.getName());
        String currentId = sessionId(auth);
        if (target == null || target.isBlank()) throw new BizException(422, "SESSION_ID_REQUIRED");
        String targetId = target.trim();
        if (!targetId.matches("[A-Za-z0-9_-]{1,128}")) throw new BizException(422, "SESSION_ID_INVALID");
        requireActiveAccount(userId);
        SessionGroup current = sessionGroup(userId, currentId);
        SessionGroup selected = sessionGroup(userId, targetId);
        if (selected == null) throw new BizException(404, "SESSION_NOT_ACTIVE_OR_NOT_OWNED");
        if (targetId.equals(currentId) || (selected.hasInstallation() && selected.equals(current))) {
            throw new BizException(409, "CURRENT_SESSION_REVOKE_FORBIDDEN");
        }
        int revoked = selected.hasInstallation()
                ? db.update("""
                        UPDATE nx_robot_session SET revoked=1
                        WHERE user_id=? AND surface=? AND installation_id=? AND revoked=0 AND expires_at>?
                        """, userId, selected.surface(), selected.installation(), Timestamp.valueOf(now()))
                : revokeOwned(userId, targetId);
        if (revoked == 0) throw new BizException(404, "SESSION_NOT_ACTIVE_OR_NOT_OWNED");
        return AppSecurityMutationResponse.sessions(revoked);
    }

    @Transactional
    public AppSecurityMutationResponse revokeOthers(Authentication auth) {
        long userId = Long.parseLong(auth.getName());
        String currentId = sessionId(auth);
        requireActiveAccount(userId);
        SessionGroup current = sessionGroup(userId, currentId);
        if (current == null) throw new BizException(401, "USER_AUTH_REQUIRED");
        String scope = """
                UPDATE nx_robot_session SET revoked=1
                WHERE user_id=? AND session_id<>? AND revoked=0 AND expires_at>?
                """;
        Timestamp now = Timestamp.valueOf(now());
        int revoked = current.hasInstallation()
                ? db.update(scope + " AND NOT (surface=? AND installation_id=?)",
                        userId, currentId, now, current.surface(), current.installation())
                : db.update(scope, userId, currentId, now);
        return AppSecurityMutationResponse.sessions(revoked);
    }

    @Transactional
    public ApiResult<Map<String, Object>> discard(Authentication auth) {
        return ApiResult.ok(Map.of("revoked", revokeOwned(Long.parseLong(auth.getName()), sessionId(auth)) > 0));
    }

    private int revokeOwned(long userId, String id) {
        return db.update("""
                UPDATE nx_robot_session SET revoked=1 WHERE user_id=? AND session_id=? AND revoked=0 AND expires_at>?
                """, userId, id, Timestamp.valueOf(now()));
    }

    private SessionGroup sessionGroup(long userId, String id) {
        return db.query("""
                SELECT surface,installation_id FROM nx_robot_session
                WHERE user_id=? AND session_id=? AND revoked=0 AND expires_at>?
                """, (row, index) -> new SessionGroup(row.getString(1), row.getString(2)),
                userId, id, Timestamp.valueOf(now())).stream().findFirst().orElse(null);
    }

    private record SessionGroup(String surface, String installation) {
        boolean hasInstallation() { return installation != null && !installation.isBlank(); }
    }

    public boolean active(long userId, String sessionId) {
        return sessionId != null && db.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM nx_robot_session s JOIN nx_robot_account r ON r.id=s.user_id
                    WHERE r.id=? AND s.session_id=? AND s.revoked=0 AND r.enabled=1 AND s.expires_at>?
                """ + UNCOLLIDED + ")", Boolean.class, userId, sessionId, Timestamp.valueOf(now()));
    }

    private ApiResult<UserLoginResponse> issue(Account account, AppLoginContext context, String refresh) {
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
                SELECT r.id,r.phone,r.nickname,r.login_password_hash,r.enabled,r.two_factor_enabled FROM nx_robot_account r WHERE r.phone=?
                """ + UNCOLLIDED + (lock ? " FOR UPDATE" : ""), this::account, phone);
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    private Account account(long id, boolean lock) {
        var accounts = db.query("""
                SELECT r.id,r.phone,r.nickname,r.login_password_hash,r.enabled,r.two_factor_enabled FROM nx_robot_account r WHERE r.id=?
                """ + UNCOLLIDED + (lock ? " FOR UPDATE" : ""), this::account, id);
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    private Account account(ResultSet row, int index) throws SQLException {
        return new Account(row.getLong(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5), row.getBoolean(6));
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

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private record Account(long id, String phone, String nickname, String loginHash, boolean enabled, boolean twoFactorEnabled) {}
    private record SessionReceipt(Session session, String refreshHash, boolean revoked, LocalDateTime expires) {}
    private record Session(String id, AppSessionSurface surface, String installation, boolean execution,
                           String attemptId, String device) {}
}
