package ffdd.opsconsole.shared.security;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import org.springframework.beans.factory.ObjectProvider;

import ffdd.opsconsole.shared.security.mapper.AuthSessionMapper;
import ffdd.opsconsole.user.infrastructure.UserEntity;
import ffdd.opsconsole.user.mapper.UserOpsMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    static final String SESSION_ENDED_REASON = JwtAuthenticationFilter.class.getName() + ".sessionEndedReason";
    private final JwtTokenProvider tokenProvider;
    private final AuthSessionMapper authSessionMapper;
    private final UserOpsMapper userMapper;
    private final Environment environment;
    private final GatewaySecurityProperties gatewayProperties;
    private final AdminSessionRegistry adminSessionRegistry;
    private final AdminPermissionCache permissionCache;
    private final ImpersonationSessionVerifier impersonationSessionVerifier;
    private final PlatformConfigFacade configFacade;
    private final UserAccountBlocklistVerifier blocklist;
    private final UserSessionRevocationService revocations;
    private UserDailyActivityService dailyActivity;
    private ObjectProvider<RobotAppSessionService> robotSessions;

    @Autowired
    void setRobotSessions(ObjectProvider<RobotAppSessionService> robotSessions) {
        this.robotSessions = robotSessions;
    }

    @Autowired
    void setDailyActivity(UserDailyActivityService dailyActivity) {
        this.dailyActivity = dailyActivity;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String context = request.getContextPath();
        boolean recordActivity = !("POST".equals(request.getMethod())
                && ((context + "/api/app/support/realtime-ticket").equals(path)
                || (context + "/api/app/presence/heartbeat").equals(path))
                || "GET".equals(request.getMethod())
                && ((context + "/ws/conversations").equals(path) || (context + "/api/orders/commands").equals(path)
                || (context + "/api/app/purchase-payment-intents").equals(path)
                || path.startsWith(context + "/api/trial/commands/")
                || path.startsWith(context + "/api/team/rank/salary/claims/")));
        String token = resolveToken(request);
        if (token != null) {
            try {
                Claims claims = tokenProvider.parse(token);
                boolean robot = RobotAppSessionService.SUBJECT.equals(claims.get("subjectType"));
                if (robot) {
                    if (!activeRobot(claims)) {
                        writeRobotDenied(response, 401, "USER_AUTH_REQUIRED");
                        return;
                    }
                    String route = path.substring(context.length());
                    boolean phase2Allowed = environment.getProperty("nexion.robot.phase2-first-enabled", Boolean.class, false)
                            && (RobotAppSessionService.allowsPhase2FirstRequest(request.getMethod(), route)
                                || (environment.getProperty("nexion.robot.phase2-second-enabled", Boolean.class, false)
                                    && RobotAppSessionService.allowsPhase2SecondRequest(request.getMethod(), route)));
                    if (!RobotAppSessionService.allowsRequest(request.getMethod(), route) && !phase2Allowed) {
                        writeRobotDenied(response, 403, "ROBOT_OPERATION_FORBIDDEN");
                        return;
                    }
                }
                if (robot || isSessionActive(claims, recordActivity)) {
                    List<SimpleGrantedAuthority> authorities = resolveAuthorities(claims);
                    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                            claims.getSubject(), null, authorities);
                    String username = claims.get("username", String.class);
                    String sessionId = claims.get("sessionId", String.class);
                    Map<String, String> details = new LinkedHashMap<>();
                    details.put("subjectType", String.valueOf(claims.getOrDefault("subjectType", "USER")));
                    if (StringUtils.hasText(username)) {
                        details.put("username", username.trim());
                    }
                    if (StringUtils.hasText(sessionId)) {
                        details.put("sessionId", sessionId.trim());
                    }
                    authentication.setDetails(Map.copyOf(details));
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                } else {
                    SecurityContextHolder.clearContext();
                    String reason = sessionEndedReason(claims);
                    if (reason != null) request.setAttribute(SESSION_ENDED_REASON, reason);
                }
            } catch (SessionStoreUnavailableException ex) {
                SecurityContextHolder.clearContext();
                writeSessionStoreUnavailable(response, ex.subjectType());
                return;
            } catch (Exception ignored) {
                SecurityContextHolder.clearContext();
            }
        }
        if (token == null) {
            try {
                authenticateFromGatewayHeaders(request, recordActivity);
            } catch (SessionStoreUnavailableException ex) {
                SecurityContextHolder.clearContext();
                writeSessionStoreUnavailable(response, ex.subjectType());
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean activeRobot(Claims claims) {
        try {
            var sessions = robotSessions == null ? null : robotSessions.getIfAvailable();
            return sessions != null && sessions.active(Long.parseLong(claims.getSubject()), claims.get("sessionId", String.class));
        } catch (RuntimeException failure) {
            throw new SessionStoreUnavailableException(failure, RobotAppSessionService.SUBJECT);
        }
    }

    private static void writeRobotDenied(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + code + "\"}");
    }

    private void authenticateFromGatewayHeaders(HttpServletRequest request, boolean recordActivity) {
        if (!gatewayProperties.isHeaderAuthenticationEnabled()
                || !gatewayProperties.isTrustedProxy(request.getRemoteAddr())) {
            return;
        }
        String requestSecret = request.getHeader(AuthHeaders.GATEWAY_SECRET);
        if (!StringUtils.hasText(requestSecret) || !requestSecret.equals(gatewayProperties.getInternalSecret())) {
            return;
        }
        String subjectId = request.getHeader(AuthHeaders.SUBJECT_ID);
        String subjectType = request.getHeader(AuthHeaders.SUBJECT_TYPE);
        String authoritiesHeader = request.getHeader(AuthHeaders.AUTHORITIES);
        if (!StringUtils.hasText(subjectId) || !StringUtils.hasText(subjectType)) {
            return;
        }
        String normalizedSubjectType = subjectType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("USER", "ADMIN").contains(normalizedSubjectType)) {
            return;
        }
        if ("USER".equals(normalizedSubjectType)) {
            UserAuthEnvironment audience = UserAuthEnvironment.resolve(environment).orElse(null);
            if (audience == null) return;
            Long userId;
            try {
                userId = Long.valueOf(subjectId);
            } catch (NumberFormatException ignored) {
                return;
            }
            try {
                String sessionId = request.getHeader(AuthHeaders.SESSION_ID);
                if (!StringUtils.hasText(sessionId)) return;
                UserEntity user = userMapper.selectById(userId);
                if (user == null || !audience.acceptsSandbox(user.getSandbox()) || !"ACTIVE".equals(user.getStatus())
                        || !Integer.valueOf(0).equals(user.getIsDeleted()) || blocklist.isBlocked(userId)
                        || userMapper.isPasswordResetRequired(userId)) return;
                if (!supportedIdentity(user)) {
                    if (recordActivity) revocations.revokeAll(userId);
                    return;
                }
                if (!isUserSessionActive(sessionId.trim(), user, recordActivity)) return;
            } catch (RuntimeException ex) {
                throw new SessionStoreUnavailableException(ex, "USER");
            }
        }
        if ("ADMIN".equals(normalizedSubjectType)) {
            String sid = request.getHeader(AuthHeaders.SESSION_ID);
            if (!StringUtils.hasText(sid)) return;
            try {
                if (!adminSessionRegistry.isSessionActive(Long.valueOf(subjectId), sid.trim())) return;
            } catch (RuntimeException unavailable) {
                throw new SessionStoreUnavailableException(unavailable, "ADMIN");
            }
        }
        List<SimpleGrantedAuthority> authorities = List.of();
        if (StringUtils.hasText(authoritiesHeader)) {
            authorities = Arrays.stream(authoritiesHeader.split(","))
                    .map(String::trim)
                    .filter(StringUtils::hasText)
                    .map(SimpleGrantedAuthority::new)
                    .toList();
        }
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                subjectId, null, authorities);
        String username = request.getHeader(AuthHeaders.USERNAME);
        Map<String, String> details = new LinkedHashMap<>();
        details.put("subjectType", normalizedSubjectType);
        if (StringUtils.hasText(username)) {
            details.put("username", username.trim());
        }
        details.put("sessionId", request.getHeader(AuthHeaders.SESSION_ID).trim());
        authentication.setDetails(Map.copyOf(details));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private boolean supportedIdentity(UserEntity user) {
        return SupportedUserPhonePolicy.isSupportedDestination(user.getCountryCode(), user.getPhone())
                || user.getCountryCode() == null && user.getPhone() == null
                    && userMapper.countProviderIdentities(user.getId()) > 0;
    }

    private String resolveToken(HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            return null;
        }
        return authorization.substring(7);
    }

    /**
     * Resolve a business user number for a request that is being rejected before the security
     * chain runs. This reuses the exact signed Bearer + current session/user checks but uses only
     * their read-only branch: it never touches the session, refreshes a token, writes activity,
     * revokes anything, or sets the SecurityContext. Anonymous, admin, impersonation, stale or
     * malformed credentials return null; no header/body identity is consulted.
     */
    public record EdgeSubject(boolean robot, String userNo) {}

    public EdgeSubject readOnlyEdgeSubject(HttpServletRequest request) {
        String token = resolveToken(request);
        if (token == null) return null;
        try {
            Claims claims = tokenProvider.parse(token);
            if (RobotAppSessionService.SUBJECT.equals(claims.get("subjectType"))) {
                return activeRobot(claims) ? new EdgeSubject(true, null) : null;
            }
            if (!"USER".equals(String.valueOf(claims.getOrDefault("subjectType", "USER")))) return null;
            if (!isSessionActive(claims, false)) return null;
            return new EdgeSubject(false, userMapper.activeUserNo(Long.valueOf(claims.getSubject())));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean isSessionActive(Claims claims, boolean recordActivity) {
        Object subjectTypeClaim = claims.get("subjectType");
        String subjectType = subjectTypeClaim == null ? "USER" : String.valueOf(subjectTypeClaim);
        if ("ADMIN".equals(subjectType)) {
            String sessionId = claims.get("sessionId", String.class);
            if (!StringUtils.hasText(sessionId)) {
                return false;
            }
            try {
                return adminSessionRegistry.isSessionActive(Long.valueOf(claims.getSubject()), sessionId);
            } catch (RuntimeException ex) {
                throw new SessionStoreUnavailableException(ex, "ADMIN");
            }
        }
        if (!"USER".equals(subjectType)) {
            if (!"IMPERSONATION".equals(subjectType)) {
                return false;
            }
            String sessionId = claims.get("sessionId", String.class);
            if (!StringUtils.hasText(sessionId)) {
                return false;
            }
            return impersonationSessionVerifier.isActive(Long.valueOf(claims.getSubject()), sessionId);
        }
        String sessionId = claims.get("sessionId", String.class);
        if (!StringUtils.hasText(sessionId)) {
            return false;
        }
        try {
            UserAuthEnvironment audience = UserAuthEnvironment.fromClaim(
                            claims.get(UserAuthEnvironment.CLAIM, String.class))
                    .orElse(null);
            UserAuthEnvironment activeAudience = UserAuthEnvironment.resolve(environment).orElse(null);
            // Old unscoped bearer tokens are deliberately invalid: an audience is a mandatory security boundary.
            if (audience == null || audience != activeAudience) {
                return false;
            }
            Long userId = Long.valueOf(claims.getSubject());
            UserEntity user = userMapper.selectById(userId);
            if (user == null || !audience.acceptsSandbox(user.getSandbox()) || !"ACTIVE".equals(user.getStatus())
                    || !Integer.valueOf(0).equals(user.getIsDeleted()) || blocklist.isBlocked(userId)
                    || userMapper.isPasswordResetRequired(userId)) {
                if (recordActivity) revocations.revokeOwned(userId, sessionId);
                return false;
            }
            if (!supportedIdentity(user)) {
                if (recordActivity) revocations.revokeAll(userId);
                return false;
            }
            return isUserSessionActive(sessionId, user, recordActivity);
        } catch (RuntimeException ex) {
            throw new SessionStoreUnavailableException(ex, "USER");
        }
    }

    private boolean isUserSessionActive(String sessionId, UserEntity user, boolean recordActivity) {
        int idleDays = userSessionIdleTtlDays();
        Long userId = user.getId();
        if (!recordActivity) {
            if (!authSessionMapper.isReadableUserSession(sessionId, userId, idleDays)) return false;
            authSessionMapper.touchOnlineUserSession(sessionId, userId, idleDays);
            return true;
        }
        boolean active = authSessionMapper.touchActiveUserSession(sessionId, userId, idleDays) > 0
                || authSessionMapper.touchRecentlyRotatedUserSession(sessionId, userId, idleDays) > 0;
        if (active) recordDailyActivity(user);
        return active;
    }

    private void recordDailyActivity(UserEntity user) {
        if (dailyActivity == null || Integer.valueOf(1).equals(user.getSandbox())) return;
        try {
            dailyActivity.record(user);
        } catch (RuntimeException failure) {
            logger.warn("Daily App activity write failed: " + failure.getClass().getSimpleName());
        }
    }

    private String sessionEndedReason(Claims claims) {
        if (!"USER".equals(String.valueOf(claims.getOrDefault("subjectType", "USER")))) return null;
        var audience = UserAuthEnvironment.fromClaim(claims.get(UserAuthEnvironment.CLAIM, String.class)).orElse(null);
        if (audience == null || audience != UserAuthEnvironment.resolve(environment).orElse(null)) return null;
        String sessionId = claims.get("sessionId", String.class);
        if (!StringUtils.hasText(sessionId)) return null;
        try {
            long userId = Long.parseLong(claims.getSubject());
            var session = authSessionMapper.findOwnedSession(sessionId, userId);
            if (session == null || !Long.valueOf(userId).equals(session.getUserId())) return null;
            String ended = session.getSessionEndedReason();
            if (java.util.Set.of("APP_REPLACED", "H5_REPLACED", "CURRENT_LOGOUT", "SECURITY_REVOKED", "SESSION_EXPIRED", "REAUTH_REQUIRED")
                    .contains(ended == null ? "" : ended)) return ended;
            if (!java.util.Set.of("APP", "H5").contains(session.getSessionGroup() == null ? "" : session.getSessionGroup()))
                return "REAUTH_REQUIRED";
            var now = java.time.LocalDateTime.now(ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE);
            var lastActive = session.getLastActiveAt() == null ? session.getCreatedAt() : session.getLastActiveAt();
            if (session.getExpiresAt() == null || !session.getExpiresAt().isAfter(now)
                    || lastActive == null || !lastActive.plusDays(userSessionIdleTtlDays()).isAfter(now))
                return "SESSION_EXPIRED";
            if (session.getRotationRedeemedAt() != null) return "SESSION_ROTATED";
            return session.getRevokedAt() != null ? "SECURITY_REVOKED" : "REAUTH_REQUIRED";
        } catch (RuntimeException failure) {
            throw new SessionStoreUnavailableException(failure, "USER");
        }
    }

    private int userSessionIdleTtlDays() {
        try {
            return configFacade.sessionLifetimes().idleDays();
        } catch (RuntimeException ignored) {
            return 30;
        }
    }

    private void writeSessionStoreUnavailable(HttpServletResponse response, String subjectType) throws IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
        response.setContentType("application/json");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        String code = "ADMIN".equals(subjectType) ? "ADMIN_SESSION_STORE_UNAVAILABLE"
                : "IMPERSONATION".equals(subjectType) ? "IMPERSONATION_SESSION_STORE_UNAVAILABLE"
                : "USER_SESSION_STORE_UNAVAILABLE";
        response.getWriter().write("{\"code\":503,\"message\":\"" + code + "\",\"data\":null}");
    }

    private static final class SessionStoreUnavailableException extends RuntimeException {
        private SessionStoreUnavailableException(RuntimeException cause, String subjectType) {
            super(subjectType, cause);
        }

        private String subjectType() { return getMessage(); }
    }

    public Authentication authenticateSocketToken(String token) {
        return authenticateSocketClaims(tokenProvider.parse(token), true);
    }

    /** Socket background checks read the session without extending it. */
    public Authentication revalidateSocketToken(String token) {
        Claims claims;
        try {
            claims = tokenProvider.parse(token);
        } catch (JwtException | IllegalArgumentException ex) {
            throw new BadCredentialsException("SOCKET_TOKEN_INVALID", ex);
        }
        return authenticateSocketClaims(claims, false);
    }

    private Authentication authenticateSocketClaims(Claims claims, boolean recordActivity) {
        if (!isSessionActive(claims, recordActivity)) {
            String reason = sessionEndedReason(claims);
            throw new BadCredentialsException(reason == null ? "SESSION_EXPIRED" : reason);
        }
        var authentication = new UsernamePasswordAuthenticationToken(claims.getSubject(), null, resolveAuthorities(claims));
        Map<String, String> details = new LinkedHashMap<>();
        details.put("subjectType", String.valueOf(claims.getOrDefault("subjectType", "USER")));
        details.put("username", String.valueOf(claims.getOrDefault("username", "")));
        details.put("sessionId", String.valueOf(claims.getOrDefault("sessionId", "")));
        authentication.setDetails(Map.copyOf(details));
        return authentication;
    }

    public boolean isActiveSocketRefreshSuccessor(Long userId, String previousSessionId, String sessionId) {
        return authSessionMapper.isActiveRefreshSuccessor(previousSessionId, sessionId, userId,
                userSessionIdleTtlDays());
    }

    private List<SimpleGrantedAuthority> extractAuthorities(Claims claims) {
        Object raw = claims.get("authorities");
        if (!(raw instanceof Collection<?> values)) {
            return List.of();
        }
        return values.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .map(SimpleGrantedAuthority::new)
                .toList();
    }

    /** ADMIN 权限每次读取当前数据库授权；USER 仍从 JWT claim 读取。 */
    private List<SimpleGrantedAuthority> resolveAuthorities(Claims claims) {
        Object subjectTypeClaim = claims.get("subjectType");
        String subjectType = subjectTypeClaim == null ? "USER" : String.valueOf(subjectTypeClaim);
        if ("ADMIN".equals(subjectType)) {
            try {
                Long adminId = Long.valueOf(claims.getSubject());
                return permissionCache.getPermissionCodes(adminId).stream()
                        .map(SimpleGrantedAuthority::new)
                        .toList();
            } catch (RuntimeException ex) {
                return List.of();
            }
        }
        return extractAuthorities(claims);
    }
}
