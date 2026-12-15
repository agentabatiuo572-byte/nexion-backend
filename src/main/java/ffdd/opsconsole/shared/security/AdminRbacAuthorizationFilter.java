package ffdd.opsconsole.shared.security;

import ffdd.opsconsole.shared.customer.CustomerPhoneFilter;

import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.LearningCourseActivationApproval;
import ffdd.opsconsole.platform.application.AuditReplayBusinessPermissionGuard;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import ffdd.opsconsole.platform.infrastructure.AdminAccountStateEntity;
import ffdd.opsconsole.platform.mapper.AdminAccountStateMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@RequiredArgsConstructor
public class AdminRbacAuthorizationFilter extends OncePerRequestFilter {
    private static final String ADMIN_PREFIX = "/api/admin/";
    private static final String FINANCE_PREFIX = ADMIN_PREFIX + "finance/";
    private static final String DAILY_REPORT_PATH = ADMIN_PREFIX + "overview/daily-report";
    private static final Set<String> DAILY_REPORT_READ_GRANTS = Set.of("finance_d1_read", "finance_d2_read");
    private static final Set<String> CUSTOMER_FINANCE_READS = Set.of(
            "topup/flows", "vietqr/orders", "cregis/deposits", "purchase-payment-records",
            "purchase-payment-records/*", "users/*/avatar", "withdrawals", "withdrawals/*",
            "withdrawals/*/bank", "withdrawals/*/cregis", "withdrawals/address-users/*/avatar");
    private static final List<String> D1_D2_PATHS = List.of(
            "topup/**", "vietqr/**", "cregis/**", "purchase-payment-policy", "purchase-payment-records/**",
            "withdrawals/**");
    private static final String STAKING_POOL_RESTORE_PATH =
            "/api/admin/market/staking/pools/*/restore";
    private static final String STAKING_POOL_RESTORE_AUTHORITY = "emergency_j1_gate_resume";
    private static final String RECEIPT_STATUS_PATH =
            "/api/admin/commands/investigations/receipt-status";
    private static final String COMMAND_DISCOVER_PATH =
            "/api/admin/commands/investigations/by-command-key";
    private static final String COMMAND_READ_PATH =
            "/api/admin/commands/investigations";
    private static final String PASSWORD_CHANGE_REQUIRED = "PASSWORD_CHANGE_REQUIRED";
    private static final Set<String> PASSWORD_CHANGE_REQUIRED_STATUSES = Set.of(
            PASSWORD_CHANGE_REQUIRED,
            "MAIL_DISPATCHED",
            "HANDOFF_PENDING");
    private static final Set<String> PASSWORD_CHANGE_ALLOWED_PATHS = Set.of(
            "/api/admin/auth/me",
            "/api/admin/auth/password/change",
            "/api/admin/auth/logout");
    private static final Set<String> ANY_ADMIN_PATHS = Set.of(
            "/api/admin/auth/activity",
            "/api/admin/auth/me",
            "/api/admin/auth/password/change",
            "/api/admin/auth/logout",
            "/api/admin/options/*/*");
    // 经典 RBAC 域级前缀兜底：GET 需 <域>_*_read，非 GET 需 <域>_*（非 _read 结尾，含 write/high）。
    // null 前缀 = 仅验认证。路径域→权限码前缀映射（treasury→finance / teams→network / market→finprod / support→service 为跨域）。
    private static final List<Rule> RULES = List.of(
            // Authenticated legacy callers receive a retirement response, never a business action.
            rule("/api/admin/janus", null),
            rule("/api/admin/janus/**", null),
            rule("/api/admin/platform/audit/**", "platform_"),
            rule("/api/admin/platform/events/**", "platform_a4_"),
            rule("/api/admin/platform/**", "platform_"),
            rule("/api/admin/ops-dashboard/**", "overview_"),
            rule("/api/admin/funnel", "overview_b3_"),
            rule("/api/admin/funnel/**", "overview_b3_"),
            rule("/api/admin/phase", "overview_b4_"),
            rule("/api/admin/phase/**", "overview_b4_"),
            rule("/api/admin/commands/**", "platform_"),
            rule("/api/admin/media/**", "device_e1_"),
            // F5 canonical command lives under /users but is owned by the network domain.
            // Let the controller's exact network_f5_commission_suspend guard decide access;
            // the generic user_* prefix would otherwise reject valid F5 operators first.
            rule("/api/admin/users/*/commission/suspend", null),
            rule("/api/admin/users/**", "user_"),
            rule("/api/admin/phone-replacement-operations/**", null),
            rule("/api/admin/bills", "finance_d4_"),
            rule("/api/admin/bills/**", "finance_d4_"),
            // Canonical D5 PUT authorization is field-aware (including H1 read-only fields),
            // so the controller's exact @PreAuthorize rule is the single write gate here.
            rule("/api/admin/withdraw/**", null),
            rule("/api/admin/finance/**", "finance_"),
            // B1/B2 and D3 share these canonical treasury facts/actions. Their controller methods
            // declare the exact authority OR; the prefix filter must not require an unrelated
            // finance_* grant before method security can evaluate that contract.
            rule("/api/admin/treasury/coverage", null),
            rule("/api/admin/treasury/reserve", null),
            rule("/api/admin/treasury/liabilities", null),
            rule("/api/admin/treasury/liabilities/export", null),
            rule("/api/admin/treasury/maturity-forecast", null),
            rule("/api/admin/treasury/net-exposure", null),
            rule("/api/admin/treasury/liquidity-history", null),
            rule("/api/admin/treasury/growth-flow-history", null),
            rule("/api/admin/treasury/forecast-config", null),
            rule("/api/admin/treasury/forecast-config/preview", null),
            rule("/api/admin/treasury/b2/liabilities/export", null),
            rule("/api/admin/treasury/dual-ledger/scope", null),
            rule("/api/admin/treasury/dual-ledger/thresholds", null),
            rule("/api/admin/treasury/b-domain", "overview_"),
            rule("/api/admin/treasury/b-domain/**", "overview_"),
            rule("/api/admin/treasury/**", "finance_"),
            rule("/api/admin/config/task-pricing", "device_"),
            rule("/api/admin/config/phone-tiers", "device_"),
            rule("/api/admin/config/phone-tiers/comparison", "device_"),
            // Commerce acceptance callbacks are the E4 sandbox operations
            // surface even though their canonical route is not under /devices.
            rule("/api/admin/commerce/**", "device_"),
            rule("/api/admin/devices/**", "device_"),
            // Developer access requests are a global governance surface. Exact operation
            // permissions are enforced again by @PreAuthorize on the controller.
            rule("/api/admin/developer/**", "developer_"),
            rule("/api/admin/teams/**", "network_"),
            // F5's detailed audit/read and disposition endpoints are canonical root
            // commission routes (PRD §F5), rather than children of /teams.
            rule("/api/admin/commissions", "network_"),
            rule("/api/admin/commissions/**", "network_"),
            rule("/api/admin/market/**", "finprod_"),
            rule("/api/admin/repurchase/**", "finprod_"),
            // The sample search requires simulate AND C1 read at the controller/service boundary.
            rule("/api/admin/growth/promotion-account-samples", null),
            rule("/api/admin/growth/**", "growth_"),
            // Seat capacity is M1; every other retired ticket-desk route only reaches the 410 retirement response.
            rule("/api/admin/content/tickets/load-config", "service_m1_"),
            rule("/api/admin/content/tickets/load-config/**", "service_m1_"),
            rule("/api/admin/content/tickets", null),
            rule("/api/admin/content/tickets/**", null),
            rule("/api/admin/content/conversations", "service_"),
            rule("/api/admin/content/conversations/**", "service_"),
            rule("/api/admin/content/knowledge", "service_"),
            rule("/api/admin/content/knowledge/**", "service_"),
            rule("/api/admin/content/session-templates", "service_"),
            rule("/api/admin/content/session-templates/**", "service_"),
            rule("/api/admin/content/support-agents", "service_"),
            rule("/api/admin/content/support-agents/**", "service_"),
            rule("/api/admin/content/support-workbench", "service_"),
            rule("/api/admin/content/support-workbench/**", "service_"),
            rule("/api/admin/content/**", "content_"),
            rule("/api/admin/emergency-control/**", "emergency_"),
            rule("/api/admin/emergency/kill-switches/alerts", null),
            rule("/api/admin/emergency/**", "emergency_"),
            rule("/api/admin/risk/radar", "overview_b5_"),
            rule("/api/admin/risk/radar/**", "overview_b5_"),
            rule("/api/admin/risk/bankrun-thresholds", "overview_b5_"),
            rule("/api/admin/risk/bankrun-thresholds/**", "overview_b5_"),
            rule("/api/admin/risk/alert-subscription", "overview_b5_"),
            rule("/api/admin/risk/**", "risk_"),
            rule("/api/admin/regulatory/**", "bi_"),
            rule("/api/admin/bi/**", "bi_"));

    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    private final AuditLogService auditLogService;
    private final AdminAccountStateMapper accountStateMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private SupportOwnershipService supportOwnership;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith(ADMIN_PREFIX)
                || "/api/admin/auth/login".equals(path)
                || "/api/admin/auth/mfa/verify".equals(path)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            auditDenial(request, null, "ADMIN_AUTH_REQUIRED", null);
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "ADMIN_AUTH_REQUIRED");
            return;
        }
        boolean reasonPolicyRead = HttpMethod.GET.matches(request.getMethod())
                && "/api/admin/platform/audit/reason-policy".equals(path);
        // Every signed-in console cuts and labels time by the business calendar; only changing it needs platform grants.
        boolean businessCalendarRead = HttpMethod.GET.matches(request.getMethod())
                && "/api/admin/platform/business-calendar".equals(path);
        boolean operatingLanguagesRead = HttpMethod.GET.matches(request.getMethod())
                && "/api/admin/platform/config/operating-languages".equals(path);
        boolean customerPhoneAccess = HttpMethod.GET.matches(request.getMethod())
                && "/api/admin/customer-phone/access".equals(path);
        boolean selfAvatarRequest = isSelfAvatarRequest(path, request.getMethod());
        boolean selfInviteRequest = path.equals("/api/admin/content/support-agents/self/invite-code")
                && (HttpMethod.GET.matches(request.getMethod()) || HttpMethod.POST.matches(request.getMethod()));
        boolean supportCommandRead = HttpMethod.GET.matches(request.getMethod())
                && pathMatcher.match("/api/admin/content/support-workbench/commands/*",path);
        boolean commandReceiptStatusRead = HttpMethod.GET.matches(request.getMethod())
                && RECEIPT_STATUS_PATH.equals(path);
        boolean commandInvestigationRead = HttpMethod.GET.matches(request.getMethod())
                && (COMMAND_DISCOVER_PATH.equals(path) || COMMAND_READ_PATH.equals(path));
        boolean dashboardExportRequest = HttpMethod.POST.matches(request.getMethod())
                && "/api/admin/ops-dashboard/exports".equals(path);
        boolean exportMaskingOptionsRead = HttpMethod.GET.matches(request.getMethod())
                && "/api/admin/exports/masking-options".equals(path);
        if ((reasonPolicyRead || businessCalendarRead || operatingLanguagesRead || customerPhoneAccess || selfAvatarRequest || selfInviteRequest || supportCommandRead
                || commandReceiptStatusRead || commandInvestigationRead || dashboardExportRequest
                || exportMaskingOptionsRead || "/api/admin/auth/activity".equals(path))
                && !isTrustedAuthenticatedAdmin(authentication)) {
            auditDenial(request, authentication, "ADMIN_SUBJECT_REQUIRED", null);
            reject(response, HttpServletResponse.SC_FORBIDDEN, "ADMIN_SUBJECT_REQUIRED");
            return;
        }
        if (!matchesPasswordChangeAllowedPath(path) && passwordChangeRequired(authentication)) {
            auditDenial(request, authentication, "ADMIN_PASSWORD_CHANGE_REQUIRED", null);
            reject(response, HttpServletResponse.SC_FORBIDDEN, "ADMIN_PASSWORD_CHANGE_REQUIRED");
            return;
        }
        if (reasonPolicyRead || businessCalendarRead || operatingLanguagesRead || customerPhoneAccess || selfAvatarRequest || selfInviteRequest
                || supportCommandRead || commandReceiptStatusRead || commandInvestigationRead || exportMaskingOptionsRead) {
            filterChain.doFilter(request, response);
            return;
        }
        if (matchesAnyAdminPath(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        Set<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(StringUtils::hasText)
                .filter(authority -> !CustomerPhoneFilter.PERMISSION.equals(authority))
                .collect(java.util.stream.Collectors.toSet());
        RequiredAuthority required = requiredAuthority(path, request.getMethod());
        if (required == null) {
            auditDenial(request, authentication, "ADMIN_RBAC_RULE_MISSING", null);
            reject(response, HttpServletResponse.SC_FORBIDDEN, "ADMIN_RBAC_RULE_MISSING");
            return;
        }
        if (!required.matches(authorities) || (restrictedFinanceRequest(path, request.getMethod(), authorities)
                || path.equals(DAILY_REPORT_PATH) || path.startsWith(DAILY_REPORT_PATH + "/"))
                && supportOwnership.currentSupportReaderSnapshot()) {
            auditDenial(request, authentication, "ADMIN_PERMISSION_DENIED", required.describe());
            reject(response, HttpServletResponse.SC_FORBIDDEN, "ADMIN_PERMISSION_DENIED");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean restrictedFinanceRequest(String path, String method, Set<String> authorities) {
        if (!path.startsWith(FINANCE_PREFIX)) return false;
        String route = path.substring(FINANCE_PREFIX.length());
        boolean read = HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
        if (read && route.equals("channels/overview")) {
            return !authorities.contains("finance_d5_read") && !authorities.contains("finance_d7_read")
                    && !authorities.contains("emergency_j1_read");
        }
        if (pathMatcher.match("withdrawals/development/**", route)) return true;
        return D1_D2_PATHS.stream().anyMatch(pattern -> pathMatcher.match(pattern, route))
                && (!read || CUSTOMER_FINANCE_READS.stream().noneMatch(pattern -> pathMatcher.match(pattern, route)));
    }

    private boolean isTrustedAuthenticatedAdmin(Authentication authentication) {
        if (authentication instanceof AnonymousAuthenticationToken
                || !authentication.isAuthenticated()
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !(details.get("subjectType") instanceof String subjectType)
                || !"ADMIN".equals(subjectType)
                || !(authentication.getPrincipal() instanceof String principal)) {
            return false;
        }
        try {
            long adminId = Long.parseLong(principal);
            return adminId > 0 && Long.toString(adminId).equals(principal);
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    // The self service checks active eligibility and asset ownership; A1 account access stays separate.
    private boolean isSelfAvatarRequest(String path, String method) {
        String self = "/api/admin/platform/accounts/self/avatar";
        String assets = "/api/admin/platform/accounts/self/avatar-assets";
        boolean asset = pathMatcher.match(assets + "/*", path);
        boolean read = HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
        return read && (path.equals(self) || path.equals(self + "/content") || asset)
                || HttpMethod.PATCH.matches(method) && path.equals(self)
                || HttpMethod.POST.matches(method) && (path.equals(assets) || path.equals(assets + "/default"))
                || HttpMethod.DELETE.matches(method) && asset;
    }

    private boolean matchesAnyAdminPath(String path) {
        return ANY_ADMIN_PATHS.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    private boolean matchesPasswordChangeAllowedPath(String path) {
        return PASSWORD_CHANGE_ALLOWED_PATHS.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    public boolean passwordChangeRequired(Authentication authentication) {
        Long adminId = parseAdminId(authentication.getPrincipal());
        if (adminId == null) {
            return false;
        }
        AdminAccountStateEntity state = accountStateMapper.selectActiveByAdminId(adminId);
        return state != null && PASSWORD_CHANGE_REQUIRED_STATUSES.contains(state.getCredentialDeliveryStatus());
    }

    private Long parseAdminId(Object principal) {
        if (principal == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(principal));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    // Socket tickets authorize only the following read-only WebSocket session. Keep this
    // POST exact so the conversations/** write gate cannot turn an M3 observer into a writer.
    private RequiredAuthority requiredAuthority(String path, String method) {
        boolean read = HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
        if (path.startsWith("/api/admin/growth/gift-codes/")) {
            String route = path.substring("/api/admin/growth/gift-codes/".length());
            if (read && route.startsWith("proposals/")) return RequiredAuthority.exact("platform_a2_read");
            if (read && route.equals("trial-products")) return RequiredAuthority.exact("growth_h6_gift_submit");
            if (read) return RequiredAuthority.exact("growth_h6_gift_read");
            if (!HttpMethod.POST.matches(method)) return null;
            if (route.equals("batches")) return RequiredAuthority.allOf(Set.of(
                    "growth_h6_gift_submit", "platform_a2_proposal_create"));
            if (route.endsWith("/plaintext")) return RequiredAuthority.exact("gift_h6_view", "gift_h6_copy");
            if (route.endsWith("/exports")) return RequiredAuthority.exact("gift_h6_export");
            if (route.endsWith("/void")) return RequiredAuthority.exact("gift_h6_void");
            if (route.endsWith("/retry")) return RequiredAuthority.exact("gift_h6_retry");
            return null;
        }
        if (read && path.equals("/api/admin/support-advisor-options")) {
            return RequiredAuthority.exact("finance_d1_read", "finance_d2_read", "device_e4_read");
        }
        if (read && path.equals("/api/admin/finance/channels/overview")) {
            return RequiredAuthority.exact("finance_d1_read", "finance_d5_read", "finance_d7_read", "emergency_j1_read");
        }
        if (read && path.equals("/api/admin/overview/business-summary")) {
            // B36 filters every card by its own exact grant; growth's exception is sales totals only.
            return RequiredAuthority.exact("finance_d1_read", "finance_d2_read", "device_e4_read", "bi_l3_read",
                    "user_c1_read", "bi_l1_read", "overview_b0_sales_read");
        }
        String remarksPath = DAILY_REPORT_PATH + "/remarks";
        if (read && (path.equals(DAILY_REPORT_PATH) || path.equals(remarksPath))
                || HttpMethod.POST.matches(method) && path.equals(remarksPath)
                || (HttpMethod.PUT.matches(method) || HttpMethod.DELETE.matches(method))
                    && pathMatcher.match(remarksPath + "/*", path)) {
            return RequiredAuthority.allOf(DAILY_REPORT_READ_GRANTS);
        }
        if (HttpMethod.POST.matches(method) && path.equals(DAILY_REPORT_PATH + "/exports")) {
            return RequiredAuthority.allOf(Set.of("finance_d1_read", "finance_d2_read", "overview_b6_export"));
        }
        if (read && pathMatcher.match("/api/admin/finance/cregis/commands/*", path)) {
            // Each owned receipt keeps its original writer's grants; policy/challenge also check D1 read in the controller.
            return RequiredAuthority.exact("finance_d1_channel_manage");
        }
        if ((read || HttpMethod.POST.matches(method)) && path.equals("/api/admin/commissions/export")) {
            return RequiredAuthority.exact("network_f5_export");
        }
        if (HttpMethod.POST.matches(method) && path.equals("/api/admin/ops-dashboard/exports")) {
            return RequiredAuthority.exact("overview_b0_export");
        }
        if (read && (path.equals("/api/admin/developer/docs")
                || path.equals("/api/admin/content/how-it-works"))) {
            return RequiredAuthority.exact("platform_a3_read");
        }
        if (read && path.equals("/api/admin/bi/client-downloads")) {
            return RequiredAuthority.exact("bi_l7_read");
        }
        if (read && (pathMatcher.match("/api/admin/bi/exports/*/download-token", path)
                || pathMatcher.match("/api/admin/bi/exports/*/download", path))) {
            return RequiredAuthority.domainReadOr("bi_", "bi_l7_write");
        }
        if (read && path.equals("/api/admin/users/presence-summary")) {
            return RequiredAuthority.exact("user_c1_read");
        }
        if (read && (pathMatcher.match("/api/admin/users/profiles/*/login-devices", path)
                || pathMatcher.match("/api/admin/users/profiles/*/invitees", path))) {
            return RequiredAuthority.exact("user_c1hub_read");
        }
        if (read && pathMatcher.match("/api/admin/users/profiles/*/phone-replacement-verifications/by-idempotency-key",path)) {
            return RequiredAuthority.exact("user_c5_phone_replacement_exception_grant");
        }
        // The controller binds business grants to their exact A2 commands.
        if (HttpMethod.POST.matches(method)
                && (pathMatcher.match("/api/admin/platform/audit/operations/*/approve", path)
                    || pathMatcher.match("/api/admin/platform/audit/operations/*/reject", path))) {
            // The A2 service shares actor/global/scope rejection codes with the current ticket read model.
            // It also checks retained successful receipts before entering the mutation supplier.
            return RequiredAuthority.authenticated();
        }
        if (HttpMethod.POST.matches(method) && path.equals("/api/admin/platform/audit/operations")) {
            return RequiredAuthority.exactOrAll(LearningCourseActivationApproval.MAKER_AUTHORITIES,
                    AuditReplayBusinessPermissionGuard.F5_ACTION_AUTHORITIES,
                    "platform_a2_write", "platform_a2_proposal_create", "platform_a4_write", "growth_h7_write",
                    "overview_b1_redline_write", "overview_b5_threshold_write", "device_e2_write",
                    "network_f1_write", "network_f3_write", "network_f4_write", "network_f4_pool_fund", "growth_h8_write", "growth_h5_write", "growth_h3_write", "growth_h4_write", "growth_h4_wheel_pool_write", "finprod_g3_curve_target_price_write",
                    "finprod_g3_curve_pump_prob_write", "finprod_g3_override_price_write", "finprod_g3_write",
                    "finprod_g4_dividend_rate_write", "finprod_g4_write", "finprod_g4_price_write",
                    "finprod_g4_royalty_write", "finprod_g4_airdrop_pct_write",
                    "finprod_g4_emission_curve_write", "finprod_g4_airdrop_lock_days_write");
        }
        if (read && path.equals("/api/admin/platform/audit/operations/proposals/by-operation-id")) {
            // The controller and service verify the F3 grant and the exact original maker.
            return RequiredAuthority.exact("network_f3_write", "platform_a2_proposal_create", "platform_a2_write");
        }
        if (read && path.equals("/api/admin/platform/audit/operations/proposals/by-idempotency-key")) {
            // The service binds this exact lookup to the active maker, original key and current ticket grant.
            return RequiredAuthority.exactOrAll(LearningCourseActivationApproval.MAKER_AUTHORITIES,
                    AuditReplayBusinessPermissionGuard.F5_ACTION_AUTHORITIES,
                    "platform_a2_read", "platform_a2_proposal_create", "platform_a2_write", "platform_a4_write", "platform_a4_read", "overview_b1_redline_write", "overview_b5_threshold_write",
                    "risk_k2_write", "content_i7_course_reward_adjust", "growth_h7_write", "emergency_j1_gate_resume",
                    "device_e2_write", "network_f1_write", "network_f3_write", "network_f4_write", "network_f4_pool_fund", "growth_h8_write", "growth_h5_write", "growth_h3_write", "growth_h4_write", "growth_h4_read", "growth_h4_wheel_pool_write", "finprod_g3_curve_target_price_write",
                    "finprod_g3_curve_pump_prob_write", "finprod_g3_override_price_write", "finprod_g3_write",
                    "finprod_g4_dividend_rate_write", "finprod_g4_write", "finprod_g4_price_write",
                    "finprod_g4_royalty_write", "finprod_g4_airdrop_pct_write",
                    "finprod_g4_emission_curve_write", "finprod_g4_airdrop_lock_days_write", "emergency_j4_playbook_execute");
        }
        if (read && path.equals("/api/admin/market/nex/genesis/dividend-approval-state")) {
            return RequiredAuthority.exact("finprod_g4_dividend_rate_write", "finprod_g4_write");
        }
        // Method security additionally binds these grants to the requested media namespace.
        if (HttpMethod.POST.matches(method) && path.equals("/api/admin/media/uploads")) {
            // Reward disposition grants may reach the endpoint; the controller binds each grant to its
            // own purpose, so this adds no general media write.
            return RequiredAuthority.exact("device_e1_write", "growth_promotion_edit",
                    "growth_promotion_reward_cancel", "growth_promotion_reward_reverse",
                    "growth_promotion_reward_resolve");
        }
        if (HttpMethod.GET.matches(method) && pathMatcher.match("/api/admin/media/uploads/*/preview-url", path)) {
            return RequiredAuthority.exact("device_e1_read", "growth_promotion_read", "growth_promotion_edit");
        }
        if (read && (path.equals("/api/admin/content/support-agents/groups/supervisors")
                || path.matches("/api/admin/content/support-agents/[1-9][0-9]{0,15}/qualifications"))) {
            return RequiredAuthority.exact("platform_a1_read");
        }
        if (HttpMethod.PATCH.matches(method)
                && path.matches("/api/admin/content/support-agents/[1-9][0-9]{0,15}/qualification")) {
            return RequiredAuthority.exact("platform_a1_write");
        }
        if (read && pathMatcher.match("/api/admin/content/support-workbench/customers/*/invitees", path)) {
            return RequiredAuthority.exact("service_m1_read", "service_m3_read");
        }
        if (read && pathMatcher.match("/api/admin/content/support-workbench/commands/*", path)) {
            return RequiredAuthority.exact("service_m1_read", "service_m3_read", "platform_a1_read");
        }
        if (HttpMethod.GET.matches(method) && (path.equals("/api/admin/config/hosting-centers")
                || path.equals("/api/admin/config/product-series"))) {
            return RequiredAuthority.exact("device_e1_read");
        }
        if (HttpMethod.GET.matches(method) && path.equals("/api/admin/config/phone-calibration")) {
            return RequiredAuthority.exact("device_e6_read", "device_e2_read");
        }
        if (HttpMethod.GET.matches(method) && (path.equals("/api/admin/config/phone-calibration/ios-model-presets")
                || path.equals("/api/admin/config/phone-calibration/android-soc-presets"))) {
            return RequiredAuthority.exact("device_e6_read");
        }
        if (HttpMethod.POST.matches(method) && (path.equals("/api/admin/config/phone-calibration/preview")
                || path.equals("/api/admin/config/phone-calibration/direction"))) {
            return RequiredAuthority.exact("device_e6_read");
        }
        if (HttpMethod.GET.matches(method) && path.equals("/api/admin/config/phone-calibration/risk")) {
            return RequiredAuthority.exact("device_e6_read");
        }
        if (HttpMethod.GET.matches(method)
                && path.equals("/api/admin/config/phone-calibration/risk/receipts/by-key")) {
            return RequiredAuthority.exact("device_e6_read");
        }
        if (HttpMethod.PUT.matches(method) && path.equals("/api/admin/config/phone-calibration/risk")) {
            return RequiredAuthority.exact("device_e6_write");
        }
        if (HttpMethod.POST.matches(method)
                && path.equals("/api/admin/content/conversations/realtime-ticket")) {
            return RequiredAuthority.exact("service_m3_read");
        }
        if (path.equals("/api/admin/content/support-workbench/advisor-users")) {
            return RequiredAuthority.exact("service_m1_write");
        }
        if (HttpMethod.PATCH.matches(method) && pathMatcher.match(STAKING_POOL_RESTORE_PATH, path)) {
            return RequiredAuthority.exact(STAKING_POOL_RESTORE_AUTHORITY);
        }
        return RULES.stream()
                .filter(rule -> pathMatcher.match(rule.pattern(), path))
                .findFirst()
                .map(rule -> rule.domainPrefix() == null
                        ? RequiredAuthority.authenticated()
                        : (read ? RequiredAuthority.domainRead(rule.domainPrefix())
                                : RequiredAuthority.domainWrite(rule.domainPrefix())))
                .orElse(null);
    }

    private void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + message + "\",\"data\":null}");
    }

    private void auditDenial(
            HttpServletRequest request, Authentication authentication, String reason, String requiredAuthority) {
        if (auditLogService == null) {
            return;
        }
        auditLogService.record(AuditLogWriteRequest.builder()
                .action("A1_RBAC_ACCESS_DENIED")
                .resourceType("ADMIN_RBAC")
                .resourceId(request.getRequestURI())
                .actorType("ADMIN")
                .actorUsername(authentication == null ? null : authentication.getName())
                .method(request.getMethod())
                .path(request.getRequestURI())
                .result("DENIED")
                .riskLevel("MEDIUM")
                .detail(Map.of(
                        "reason", reason,
                        "requiredAuthority", requiredAuthority == null ? "" : requiredAuthority,
                        "method", request.getMethod(),
                        "path", request.getRequestURI()))
                .build());
    }

    private static Rule rule(String pattern, String domainPrefix) {
        return new Rule(pattern, domainPrefix);
    }

    private record Rule(String pattern, String domainPrefix) {
    }

    private record RequiredAuthority(
            String domainPrefix,
            boolean read,
            boolean authenticatedOnly,
            Set<String> exactAuthorities,
            Set<String> allOfAlternative) {
        static RequiredAuthority domainRead(String prefix) {
            return new RequiredAuthority(prefix, true, false, null, null);
        }

        static RequiredAuthority domainReadOr(String prefix, String authority) {
            return new RequiredAuthority(prefix, true, false, Set.of(authority), null);
        }

        static RequiredAuthority domainWrite(String prefix) {
            return new RequiredAuthority(prefix, false, false, null, null);
        }

        static RequiredAuthority authenticated() {
            return new RequiredAuthority(null, false, true, null, null);
        }

        static RequiredAuthority exact(String... authorities) {
            return new RequiredAuthority(null, false, false, Set.of(authorities), null);
        }

        static RequiredAuthority exactOrAll(Set<String> allOfAlternative, Set<String> extraExact, String... authorities) {
            Set<String> exact = new HashSet<>(Set.of(authorities));
            exact.addAll(extraExact);
            return new RequiredAuthority(null, false, false, Set.copyOf(exact), allOfAlternative);
        }

        static RequiredAuthority allOf(Set<String> authorities) {
            return exactOrAll(authorities, Set.of());
        }

        String describe() {
            if (authenticatedOnly) {
                return "AUTHENTICATED";
            }
            if (exactAuthorities != null) {
                String exact = String.join(" OR ", exactAuthorities);
                if (exactAuthorities.isEmpty()) return String.join(" AND ", allOfAlternative);
                return allOfAlternative == null ? exact : exact + " OR (" + String.join(" AND ", allOfAlternative) + ")";
            }
            return domainPrefix + (read ? "*_read" : "*_(write/high)");
        }

        boolean matches(Collection<String> actualAuthorities) {
            if (authenticatedOnly) {
                return true;
            }
            if (exactAuthorities != null && (actualAuthorities.stream().anyMatch(exactAuthorities::contains)
                    || (allOfAlternative != null && actualAuthorities.containsAll(allOfAlternative)))) {
                return true;
            }
            if (domainPrefix == null) {
                return false;
            }
            if ("developer_".equals(domainPrefix) && actualAuthorities.contains("ROLE_SUPER_ADMIN")) {
                return true;
            }
            return actualAuthorities.stream().anyMatch(authority -> authority.startsWith(domainPrefix)
                    && (read ? authority.endsWith("_read")
                            : !authority.endsWith("_read") && !"network_f5_export".equals(authority)));
        }
    }
}
