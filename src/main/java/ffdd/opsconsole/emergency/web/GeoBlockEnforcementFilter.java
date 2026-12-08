package ffdd.opsconsole.emergency.web;

import ffdd.opsconsole.emergency.application.GeoBlockDecision;
import ffdd.opsconsole.emergency.application.GeoBlockPolicyService;
import ffdd.opsconsole.emergency.application.GeoEdgeSourceRegistry;
import ffdd.opsconsole.emergency.application.GeoEdgeHealthMonitor;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.shared.security.JwtAuthenticationFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/** Enforces J2 at the first application request boundary using only trusted proxy metadata. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
@RequiredArgsConstructor
public class GeoBlockEnforcementFilter extends OncePerRequestFilter {
    private static final String TRUSTED_COUNTRY_ATTRIBUTE = GeoBlockEnforcementFilter.class.getName() + ".trustedCountry";
    private static final String EDGE_SETTING = "emergency.geo.edgeJudgeSource";
    private static final String EDGE_FALLBACK_SETTING = "emergency.geo.edgeJudgeFallbackSource";
    private static final String EDGE_FALLBACK_UNTIL_SETTING = "emergency.geo.edgeJudgeFallbackUntilEpochMs";
    private static final String ORIGINAL_REMOTE_ADDRESS = "org.apache.catalina.AccessLog.RemoteAddr";
    private static final Set<String> ISO_COUNTRIES = Set.of(Locale.getISOCountries());
    private static final Pattern TEST_WORKER_POST_PATH = Pattern.compile(
            "/api/test/compute-workers/v1/tasks/(?!\\.{1,2}/)[A-Za-z0-9._:-]{1,96}/(?:claim|complete|release)");
    private static final Pattern CONTINUOUS_POST_PATH = Pattern.compile(
            "/api/test/compute-workers/v2/(?:next-task|tasks/(?!\\.{1,2}/)[A-Za-z0-9._:-]{1,96}/(?:complete|release))");
    private static final Pattern CONTINUOUS_GET_PATH = Pattern.compile(
            "/api/test/compute-workers/v2/tasks/(?!\\.{1,2}/)[A-Za-z0-9._:-]{1,96}/receipt");
    private static final Pattern CLOUD_POST_PATH = Pattern.compile(
            "/api/test/cloud-executors/v1/(?:next-task|heartbeat|requests/terminate|tasks/(?!\\.{1,2}/)[A-Za-z0-9._:-]{1,96}/(?:complete|heartbeat))");
    private static final Pattern CLOUD_GET_PATH = Pattern.compile(
            "/api/test/cloud-executors/v1/(?:instances|eligibility|requests/status|tasks/(?!\\.{1,2}/)[A-Za-z0-9._:-]{1,96}/(?:receipt|manifest|rollback-review|stability-review))");
    private static final Pattern CLOUD_V2_POST_PATH = Pattern.compile(
            "/api/test/cloud-executors/v2/(?:next-task|legacy-unknown-quiescence|tasks/CV2-[0-9A-F]{32}/(?:complete|heartbeat|exited|observed-exit))");
    private static final Pattern CLOUD_V2_GET_PATH = Pattern.compile(
            "/api/test/cloud-executors/v2/(?:legacy-unknown-quiescence/info|tasks/CV2-[0-9A-F]{32}/receipt)");

    public static boolean isTestCloudRoute(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && (("POST".equals(request.getMethod()) && (CLOUD_POST_PATH.matcher(path).matches() || CLOUD_V2_POST_PATH.matcher(path).matches()))
                || ("GET".equals(request.getMethod()) && (CLOUD_GET_PATH.matcher(path).matches() || CLOUD_V2_GET_PATH.matcher(path).matches())));
    }

    public static boolean isContinuousWorkerRoute(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && (("POST".equals(request.getMethod()) && CONTINUOUS_POST_PATH.matcher(path).matches())
                || ("GET".equals(request.getMethod()) && CONTINUOUS_GET_PATH.matcher(path).matches()));
    }

    public static boolean isDirectLoopback(HttpServletRequest request) {
        if (!Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())) return false;
        // Checked before the deployment ForwardedHeaderFilter can remove/wrap these headers.
        return java.util.Collections.list(request.getHeaderNames()).stream().noneMatch(name -> {
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.equals("forwarded") || lower.equals("x-real-ip") || lower.startsWith("x-forwarded-");
        });
    }

    private final GeoBlockPolicyService policyService;
    private final EmergencyControlRepository repository;
    private final GeoBlockEnforcementProperties properties;
    private final GeoEdgeHealthMonitor healthMonitor;
    @Autowired(required = false)
    private JwtAuthenticationFilter trustedIdentity;

    public static String trustedCountry(HttpServletRequest request) {
        return (String) request.getAttribute(TRUSTED_COUNTRY_ATTRIBUTE);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (isContinuousWorkerRoute(request) || isTestCloudRoute(request)) return false; // Enforce the raw local peer before forwarded headers can be removed.
        // These exact machine POSTs use the dedicated TEST-only, default-disabled
        // worker chain below this filter. It enforces credentials and task binding.
        if ("POST".equals(request.getMethod()) && path != null
                && TEST_WORKER_POST_PATH.matcher(path).matches()) {
            return true;
        }
        // Provider settlement notifications are not user-origin requests. The exact
        // payment endpoints independently enforce mode, signature and order-query
        // reconciliation; a provider's hosting country must not strand a payment.
        if ("POST".equals(request.getMethod())
                && (ffdd.opsconsole.finance.hdpay.AllPayPayInGateway.CALLBACK_PATH.equals(path)
                    || ffdd.opsconsole.finance.hdpay.AllPayPayoutGateway.CALLBACK_PATH.equals(path)
                    || "/openapi/v1/payments/hdpay/pay-in/callback".equals(path)
                    || "/openapi/v1/payments/hdpay/payout/callback".equals(path)
                    || "/api/cregis/callbacks/deposit".equals(path)
                    || "/api/cregis/callbacks/payout".equals(path)
                    || "/openapi/v1/withdrawals/cregis/callbacks/payout".equals(path))) {
            return true;
        }
        if (!properties.isEnabled() || path == null
                || "/api/admin".equals(path) || path.startsWith("/api/admin/")
                // C2 impersonation is an authenticated admin support surface, not an app-user request.
                // Its server-signed, read-only token is enforced by the security chain below this filter.
                || path.startsWith("/api/impersonation/")) {
            return true;
        }
        return !(path.startsWith("/api/")
                || path.startsWith("/auth/")
                || path.startsWith("/commerce/app/")
                || path.startsWith("/content/app/")
                || path.startsWith("/openapi/v1/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (isContinuousWorkerRoute(request) || isTestCloudRoute(request)) {
            if (!isDirectLoopback(request)) reject(response, 403, "TEST_COMPUTE_WORKER_LOCAL_ONLY");
            else filterChain.doFilter(request, response);
            return;
        }
        String remoteAddress = connectionPeerAddress(request);
        if (!properties.isTrustedProxy(remoteAddress)) {
            reject(response, 503, "GEO_EDGE_TRUST_REQUIRED");
            return;
        }
        String source = repository.settingValue(EDGE_SETTING).orElse(GeoEdgeSourceRegistry.DEFAULT_SOURCE);
        String header = GeoEdgeSourceRegistry.headerName(source);
        if (!StringUtils.hasText(header)) {
            reject(response, 503, "GEO_EDGE_SOURCE_INVALID");
            return;
        }
        long resolutionStartedAt = System.nanoTime();
        for (String candidate : GeoEdgeSourceRegistry.keys()) {
            String candidateValue = normalizeCountry(request.getHeader(GeoEdgeSourceRegistry.headerName(candidate)));
            // Every trusted request is a probe for every supported source. Missing
            // and invalid candidate headers must be part of the failure denominator;
            // otherwise a few successful samples could hide a mostly absent feed.
            healthMonitor.record(candidate, ISO_COUNTRIES.contains(candidateValue), System.nanoTime() - resolutionStartedAt);
        }
        String countryCode = normalizeCountry(request.getHeader(header));
        String resolvedSource = source;
        boolean primaryValid = ISO_COUNTRIES.contains(countryCode);
        if (!primaryValid && fallbackActive()) {
            String fallbackSource = repository.settingValue(EDGE_FALLBACK_SETTING).orElse("");
            String fallbackHeader = GeoEdgeSourceRegistry.headerName(fallbackSource);
            String fallbackCountry = StringUtils.hasText(fallbackHeader)
                    ? normalizeCountry(request.getHeader(fallbackHeader))
                    : "";
            if (ISO_COUNTRIES.contains(fallbackCountry)) {
                countryCode = fallbackCountry;
                resolvedSource = fallbackSource;
            }
        }
        if (!StringUtils.hasText(countryCode)) {
            if (properties.isAllowLoopbackWithoutCountry() && properties.isLoopback(remoteAddress)) {
                filterChain.doFilter(request, response);
                return;
            }
            reject(response, 503, "GEO_COUNTRY_UNRESOLVED");
            return;
        }
        if (!ISO_COUNTRIES.contains(countryCode)) {
            // The candidate-probe loop above already recorded the invalid sample.
            reject(response, 503, "GEO_COUNTRY_INVALID");
            return;
        }

        GeoBlockDecision decision = policyService.evaluate(countryCode, request.getMethod(), request.getRequestURI());
        if (!decision.blocked()) {
            request.setAttribute(TRUSTED_COUNTRY_ATTRIBUTE, countryCode);
            filterChain.doFilter(request, response);
            return;
        }
        var subject = trustedSubject(request);
        if (subject != null && subject.robot()) {
            reject(response, 403, decision.code());
            return;
        }
        String userNo = subject == null ? null : subject.userNo();
        if (userNo == null) {
            repository.recordGeoBlockEvent(
                    countryCode,
                    new Locale("", countryCode).getDisplayCountry(Locale.SIMPLIFIED_CHINESE),
                    decision.endpointKey(),
                    resolvedSource);
        } else {
            repository.recordGeoBlockEvent(
                    countryCode,
                    new Locale("", countryCode).getDisplayCountry(Locale.SIMPLIFIED_CHINESE),
                    decision.endpointKey(),
                    resolvedSource,
                    userNo);
        }
        reject(response, 403, decision.code());
    }

    private JwtAuthenticationFilter.EdgeSubject trustedSubject(HttpServletRequest request) {
        if (trustedIdentity == null) return null;
        try {
            return trustedIdentity.readOnlyEdgeSubject(request);
        } catch (RuntimeException ignored) {
            // A denied request must keep its same 403 even if identity resolution fails.
            return null;
        }
    }

    private boolean fallbackActive() {
        return repository.settingValue(EDGE_FALLBACK_UNTIL_SETTING)
                .map(value -> {
                    try {
                        return Long.parseLong(value) >= System.currentTimeMillis();
                    } catch (NumberFormatException ignored) {
                        return false;
                    }
                })
                .orElse(false);
    }

    private String normalizeCountry(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private String connectionPeerAddress(HttpServletRequest request) {
        Object original = request.getAttribute(ORIGINAL_REMOTE_ADDRESS);
        if (original != null && StringUtils.hasText(String.valueOf(original))) {
            return String.valueOf(original).trim();
        }
        return request.getRemoteAddr();
    }

    private void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + code + "\",\"data\":null}");
    }
}
