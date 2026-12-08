package ffdd.opsconsole.shared.security;


import ffdd.opsconsole.platform.application.AuthenticatedPrincipalRateLimitFilter;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.developer.web.DeveloperApiKeyAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final AdminRbacAuthorizationFilter adminRbacAuthorizationFilter;
    private final Environment environment;

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ImpersonationReadOnlyEnforcementFilter impersonationReadOnlyEnforcementFilter,
            ObjectProvider<DeveloperApiKeyAuthenticationFilter> developerApiKeyAuthenticationFilterProvider,
            ObjectProvider<AuthenticatedPrincipalRateLimitFilter> principalRateLimitFilterProvider,
            ObjectProvider<UserBlocklistEnforcementFilter> userBlocklistFilterProvider) throws Exception {
        UserBlocklistEnforcementFilter userBlocklistEnforcementFilter = userBlocklistFilterProvider.getIfAvailable(
                () -> new UserBlocklistEnforcementFilter(userId -> false));
        AuthenticatedPrincipalRateLimitFilter authenticatedPrincipalRateLimitFilter =
                principalRateLimitFilterProvider.getIfAvailable(
                        AuthenticatedPrincipalRateLimitFilter::disabledForSlice);
        DeveloperApiKeyAuthenticationFilter developerApiKeyAuthenticationFilter = developerApiKeyAuthenticationFilterProvider.getIfAvailable();
        HttpSecurity configured = http.csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) ->
                                writeAuthenticationRequired(request, response))
                        .accessDeniedHandler((request, response, exception) ->
                                writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, "ACCESS_DENIED")))
                .authorizeHttpRequests(auth -> auth
                        // The original REQUEST dispatch is authenticated before a StreamingResponseBody
                        // starts. ASYNC is a container-managed continuation of that authorized request;
                        // re-authorizing it after the response is committed produces a false 403/error dispatch.
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.GET, "/auth/users/oauth/provider/available",
                                "/auth/users/oauth/provider/authorize/{state}",
                                "/auth/users/oauth/provider/callback/{provider}").permitAll()
                        .requestMatchers(HttpMethod.POST, "/auth/users/oauth/provider/start",
                                "/auth/users/oauth/provider/status", "/auth/users/oauth/provider/complete",
                                "/auth/users/oauth/provider/callback/{provider}").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/platform").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/app/installations/first-open").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/app/updates/current", "/api/app/updates/apk/*", "/app-updates/android/*.apk").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/app/updates/apk/*", "/app-updates/android/*.apk").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/store/media/images/**", "/api/store/media/business-images/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/app/profile/avatar/image/*/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/referral-rewards").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/public/referrals/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/task-pricing", "/api/config/phone-tiers").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/staking/pools").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/v-ranks", "/api/config/home-display").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/v-rank-policy", "/api/developer/docs", "/api/legal/terms/current", "/api/legal/privacy-policy/current").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/legal/risk-disclosure/public/current").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/commission/rates", "/api/config/commission/guide", "/api/config/commission/direct-referral").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/exchange/caps", "/api/config/market/nex", "/api/config/market/external", "/api/market/nex").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/genesis/state").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/promotions", "/api/promotions/{activityId}").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/promotions/{activityId}/banner/{version}").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/repurchase").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/config/business-calendar").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/content/trust/sections/current", "/api/content/how-it-works/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/content/website/config", "/api/content/website/media").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/content/trust/documents", "/api/content/trust/documents/*/file", "/api/content/trust/documents/*/pages/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/content/i18n", "/api/content/i18n/**", "/i18n", "/i18n/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/captcha/challenge", "/api/auth/captcha/verify").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/openapi/v1/topups/card/admission",
                                "/openapi/v1/topups/card/settlements",
                                "/openapi/v1/topups/card/failures",
                                "/openapi/v1/topups/card/chargebacks",
                                "/openapi/v1/topups/provider-statements",
                                "/openapi/v1/withdrawals/cregis/callbacks/payout",
                                "/api/cregis/callbacks/payout",
                                "/openapi/v1/withdrawals/cregis/callbacks/deposit",
                                "/api/cregis/callbacks/deposit",
                                ffdd.opsconsole.finance.hdpay.AllPayPayInGateway.CALLBACK_PATH,
                                ffdd.opsconsole.finance.hdpay.AllPayPayoutGateway.CALLBACK_PATH,
                                "/openapi/v1/payments/hdpay/pay-in/callback",
                                "/openapi/v1/payments/hdpay/payout/callback")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/auth/users/password-reset/otp/send",
                                "/auth/users/password-reset/otp/verify",
                                "/auth/users/password-reset/otp/complete")
                        .permitAll()
                        .requestMatchers(
                                "/api/admin/auth/login",
                                "/api/admin/auth/mfa/verify",
                                "/auth/login",
                                "/auth/register",
                                "/auth/users/login",
                                "/auth/users/login/attempts/*/recover",
                                "/auth/users/login/2fa",
                                "/auth/users/login/otp/send",
                                "/auth/users/login/otp/verify",
                                "/auth/users/oauth/development/passkey/challenge",
                                "/auth/users/oauth/sandbox/challenge",
                                "/auth/users/oauth/exchange",
                                "/auth/users/refresh",
                                "/auth/users/logout",
                                "/auth/users/referrals/**",
                                "/auth/users/register/**",
                                "/auth/users/register",
                                "/commerce/app/store/**",
                                "/commerce/app/price-index",
                                "/commerce/app/payment-options")
                        .permitAll()
                        .requestMatchers("/ws/conversations").permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        // WebMvc slice tests and deployments that do not expose developer APIs
        // intentionally have no API-key filter bean. Do not add a null filter.
        if (developerApiKeyAuthenticationFilter != null) {
            configured.addFilterAfter(developerApiKeyAuthenticationFilter, JwtAuthenticationFilter.class);
            configured.addFilterAfter(authenticatedPrincipalRateLimitFilter, DeveloperApiKeyAuthenticationFilter.class);
        } else {
            configured.addFilterAfter(authenticatedPrincipalRateLimitFilter, JwtAuthenticationFilter.class);
        }
        configured
                .addFilterAfter(impersonationReadOnlyEnforcementFilter, AuthenticatedPrincipalRateLimitFilter.class)
                .addFilterAfter(userBlocklistEnforcementFilter, ImpersonationReadOnlyEnforcementFilter.class)
                .addFilterAfter(adminRbacAuthorizationFilter, UserBlocklistEnforcementFilter.class);
        return configured.build();
    }

    @Bean
    public ImpersonationReadOnlyEnforcementFilter impersonationReadOnlyEnforcementFilter() {
        return new ImpersonationReadOnlyEnforcementFilter();
    }

    @Bean
    @ConditionalOnBean({PlatformConfigFacade.class, StringRedisTemplate.class})
    public AuthenticatedPrincipalRateLimitFilter authenticatedPrincipalRateLimitFilter(
            PlatformConfigFacade config, StringRedisTemplate redis) {
        return new AuthenticatedPrincipalRateLimitFilter(config, redis);
    }

    @Bean
    public FilterRegistrationBean<AuthenticatedPrincipalRateLimitFilter> authenticatedPrincipalRateLimitServletRegistration(
            ObjectProvider<AuthenticatedPrincipalRateLimitFilter> filterProvider) {
        AuthenticatedPrincipalRateLimitFilter filter = filterProvider.getIfAvailable(
                AuthenticatedPrincipalRateLimitFilter::disabledForSlice);
        FilterRegistrationBean<AuthenticatedPrincipalRateLimitFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    static void writeAuthenticationRequired(jakarta.servlet.http.HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        Object reason = request.getAttribute(JwtAuthenticationFilter.SESSION_ENDED_REASON);
        if (reason == null) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_REQUIRED");
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("{\"code\":401,\"message\":\"AUTH_REQUIRED\",\"data\":{\"sessionEndedReason\":\""
                + reason + "\"}}");
    }

    static void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + message + "\",\"data\":null}");
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        if (developmentCorsEnabled()) {
            configuration.setAllowedOrigins(configuredDevelopmentOrigins());
        } else {
            configuration.setAllowedOrigins(configuredProductionOrigins());
        }
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("Authorization", "Retry-After", "X-Export-Masking", "X-Export-Redacted"));
        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration appleCallback = new CorsConfiguration();
        appleCallback.setAllowedOrigins(List.of("https://appleid.apple.com"));
        appleCallback.setAllowedMethods(List.of("POST"));
        appleCallback.setAllowedHeaders(List.of("Content-Type"));
        appleCallback.setAllowCredentials(true);
        source.registerCorsConfiguration("/auth/users/oauth/provider/callback/APPLE", appleCallback);
        CorsConfiguration websitePublic = new CorsConfiguration();
        websitePublic.setAllowedOrigins(List.of("*"));
        websitePublic.setAllowedMethods(List.of("GET", "HEAD", "OPTIONS"));
        websitePublic.setAllowedHeaders(List.of("*"));
        websitePublic.setAllowCredentials(false);
        source.registerCorsConfiguration("/api/content/website/**", websitePublic);
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    private boolean developmentCorsEnabled() {
        if (environment == null) return false;
        return Arrays.stream(environment.getActiveProfiles())
                .map(value -> value.toLowerCase(Locale.ROOT))
                .anyMatch(Set.of("dev", "local", "test")::contains);
    }

    private List<String> configuredProductionOrigins() {
        if (environment == null) return List.of();
        String value = environment.getProperty("nexion.cors.allowed-origins", "");
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .filter(origin -> origin.startsWith("https://"))
                .distinct()
                .toList();
    }

    private List<String> configuredDevelopmentOrigins() {
        if (environment == null) return List.of();
        String value = environment.getProperty("nexion.cors.development-allowed-origins",
                "http://localhost:5173,http://127.0.0.1:5173,http://[::1]:5173,http://localhost:3002,http://127.0.0.1:3002");
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .filter(origin -> origin.matches("https?://[^/*]+"))
                .distinct()
                .toList();
    }

}
