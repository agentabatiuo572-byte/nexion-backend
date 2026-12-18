package ffdd.opsconsole.user.application;

import ffdd.opsconsole.auth.application.SessionClient;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.device.application.OpsDeviceService;
import ffdd.opsconsole.device.domain.DeviceOpsView;
import ffdd.opsconsole.device.domain.DeviceOrderView;
import ffdd.opsconsole.device.dto.DeviceOrderQueryRequest;
import ffdd.opsconsole.finance.application.OpsFinanceService;
import ffdd.opsconsole.finance.domain.DepositFlowView;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.dto.WithdrawalQueryRequest;
import ffdd.opsconsole.platform.application.AdminObjectDisplayNameService;
import ffdd.opsconsole.risk.application.OpsRiskService;
import ffdd.opsconsole.risk.domain.RiskCaseView;
import ffdd.opsconsole.risk.domain.RiskScoreUserView;
import ffdd.opsconsole.risk.dto.RiskCaseQueryRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.shared.security.ClientIpMask;
import ffdd.opsconsole.treasury.application.OpsTreasuryService;
import ffdd.opsconsole.team.facade.SupportInvitationReadFacade;
import ffdd.opsconsole.team.facade.SupportInvitationReadFacade.Completeness;
import ffdd.opsconsole.team.facade.SupportInvitationReadFacade.Invitation;
import ffdd.opsconsole.team.facade.SupportInvitationReadFacade.Invitee;
import ffdd.opsconsole.treasury.domain.TreasuryLedgerBillView;
import ffdd.opsconsole.user.domain.UserAccountView;
import ffdd.opsconsole.user.domain.UserInviterView;
import ffdd.opsconsole.user.domain.UserLatestFundActivityView;
import ffdd.opsconsole.user.domain.UserNotificationView;
import ffdd.opsconsole.user.domain.UserOpsRepository;
import ffdd.opsconsole.user.domain.UserPresenceView;
import ffdd.opsconsole.user.domain.UserPresenceView.Window;
import ffdd.opsconsole.user.domain.UserProfileListView;
import ffdd.opsconsole.user.domain.UserSecurityStatusView;
import ffdd.opsconsole.user.domain.UserTeamMemberView;
import ffdd.opsconsole.user.mapper.C1LedgerMapper;
import ffdd.opsconsole.user.mapper.UserOpsMapper;
import ffdd.opsconsole.user.mapper.UserPresenceMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
public class OpsUser360Service {
    private static final int C1_LEDGER_LIMIT = 100_000; // Same read limit as OpsTreasuryService.userLedger.
    private static final List<String> SOURCES = List.of(
            "nx_user",
            "nx_user_session",
            "nx_deposit_order",
            "nx_payment_record",
            "nx_topup_card_admission",
            "nx_vietqr_intent",
            "nx_vietqr_reconciliation",
            "nx_hdpay_payin_order",
            "nx_withdrawal_order",
            "nx_wallet_ledger",
            "nx_user_device",
            "nx_device_order",
            "nx_risk_decision",
            "nx_admin_risk_score_user",
            "nx_team_member",
            "nx_notification",
            "nx_audit_log");

    private final OpsUserService userService;
    private final OpsFinanceService financeService;
    private final OpsTreasuryService treasuryService;
    private final OpsDeviceService deviceService;
    private final OpsRiskService riskService;
    private final AuditLogService auditLogService;
    private final UserOpsRepository userRepository;
    private final ffdd.opsconsole.user.mapper.UserLatestFundActivityMapper latestFundActivityMapper;
    private final AdminOperatorRoleResolver roleResolver;
    @org.springframework.beans.factory.annotation.Value("${nexion.deployment.trusted-proxy-forwarding:false}")
    private boolean trustedLoginIp;
    private final EventOutboxService outboxService;
    private final ffdd.opsconsole.finance.application.FinanceSupportReadService financeSupport;
    private final SupportOwnershipService supportOwnership;
    @org.springframework.beans.factory.annotation.Autowired
    private SupportInvitationReadFacade invitations;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdminObjectDisplayNameService adminDisplayNames;
    @org.springframework.beans.factory.annotation.Autowired
    private UserPresenceMapper presenceMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private UserOpsMapper userMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private C1LedgerMapper c1Ledger;

    public record LedgerRequest(String view, Long throughId, Integer pageNum, Integer pageSize) {
        public LedgerRequest {
            if ("SUMMARY".equals(view)) {
                if (throughId != null || pageNum != null || pageSize != null) throw new BizException(400, "LEDGER_QUERY_INVALID");
            } else if (!Set.of("EARNINGS", "EXCHANGE").contains(view) || throughId == null || throughId < 0
                    || pageNum == null || pageNum < 1 || pageSize == null || pageSize < 1 || pageSize > 50) {
                throw new BizException(400, "LEDGER_QUERY_INVALID");
            }
        }

        public boolean page() { return !"SUMMARY".equals(view); }
    }

    public Map<Long, Map<String, Object>> profileFunds(List<Long> ids) {
        return financeSupport.listFunds(ids, true);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> detail(String userKey) {
        return teamDetail(userKey, null);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> teamDetail(String userKey, TeamListing listing) {
        return teamDetail(userKey, listing, null);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> teamDetail(String userKey, TeamListing listing, LedgerRequest ledgerRequest) {
        String lookupKey = trim(userKey);
        if (lookupKey == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        Long existingUserId = userRepository.findUserIdByLookupKey(lookupKey).orElse(null);
        if (existingUserId != null) {
            return teamDetail(existingUserId, false, listing, ledgerRequest);
        }
        if (listing != null && supportOwnership.currentSupportReader()) return ApiResult.fail(404, "SUPPORT_CUSTOMER_NOT_FOUND");
        return ApiResult.fail(404, "USER_NOT_FOUND");
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> detail(Long userId) {
        return detail(userId, false);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> detail(Long userId, boolean supportEntry) {
        return teamDetail(userId, supportEntry, null);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> teamDetail(Long userId, boolean supportEntry, TeamListing listing) {
        return teamDetail(userId, supportEntry, listing, null);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> supportLedgerDetail(Long userId, TeamListing listing, LedgerRequest ledger) {
        return teamDetail(userId, true, listing, ledger);
    }

    private ApiResult<Map<String, Object>> teamDetail(Long userId, boolean supportEntry, TeamListing listing,
                                                       LedgerRequest ledgerRequest) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        String role = detailRole(userId);
        if (supportEntry && listing != null) supportOwnership.requireCanonicalCustomer(userId);
        // The controller is the authorization boundary for C1: it requires user_c1hub_read.
        // A role code is only used below to choose the least-privilege projection, so a
        // valid custom role must not be rejected merely because it is not one of the
        // built-in labels.
        boolean full = canReadSessions(role);
        boolean canFinance = full || Set.of("FINANCE", "SUPPORT").contains(role);
        boolean canGrowth = canReadTeam(role) && (listing == null || listing.snapshot() != null);
        if (listing != null && canGrowth) listing.requireVersion(1);
        boolean canDevices = full || "SUPPORT".equals(role);
        boolean canCommerce = full || Set.of("GROWTH", "SUPPORT").contains(role);
        ApiResult<UserAccountView> profileResult = userService.profile(userId);
        if (profileResult.getCode() != 0 || profileResult.getData() == null) {
            return ApiResult.fail(profileResult.getCode(), profileResult.getMessage());
        }

        UserAccountView profile = profileResult.getData();
        if (ledgerRequest != null && ledgerRequest.page()) {
            boolean earnings = "EARNINGS".equals(ledgerRequest.view());
            if (!canFinance || (earnings && !full)) return ApiResult.fail(403, "USER_LEDGER_FORBIDDEN");
            if (c1Ledger.count(userId) > C1_LEDGER_LIMIT) return ApiResult.fail(422, "D4_USER_LEDGER_TOO_LARGE_REFINE_RANGE");
            var rows = c1Ledger.page(userId, ledgerRequest.throughId(), earnings, ledgerRequest.pageSize(),
                    (ledgerRequest.pageNum() - 1L) * ledgerRequest.pageSize());
            auditView(userId, profile, role, List.of(earnings ? "earnings" : "financial"));
            return ApiResult.ok(section("view", ledgerRequest.view(), "throughId", ledgerRequest.throughId().toString(),
                    "userNo", profile.userNo(), "pageNum", ledgerRequest.pageNum(), "pageSize", ledgerRequest.pageSize(),
                    "records", rows));
        }
        Read<UserSecurityStatusView> securityRead = full
                ? read(() -> userService.securityStatus(userId))
                : Read.hiddenRead();
        UserSecurityStatusView security = securityRead.value();
        Window presenceWindow = full ? userService.presenceWindow() : null;
        Read<List<UserPresenceMapper.SessionDetail>> sessionRead = full
                ? read(() -> ApiResult.ok(presenceMapper.sessionDetails(userId, presenceWindow)))
                : Read.hiddenRead();
        List<Map<String, Object>> sessions = sanitizeSessions(listOrEmpty(sessionRead.value()));
        Read<Long> onlineSessionCount = full
                ? read(() -> ApiResult.ok(presenceMapper.countOnline(userId, presenceWindow))) : Read.hiddenRead();
        Read<UserPresenceView.Acquisition> acquisition = full
                ? read(() -> ApiResult.ok(acquisition(userId))) : Read.hiddenRead();
        Read<PageResult<DepositFlowView>> depositRead = canFinance
                ? read(() -> financeService.topupFlows("confirmed", userId, null, 1, 30))
                : Read.hiddenRead();
        PageResult<DepositFlowView> deposits = pageOrEmpty(depositRead.value(), 1, 30);
        Read<PageResult<WithdrawalOrderView>> withdrawalRead = canFinance
                ? read(() -> financeService.withdrawals(new WithdrawalQueryRequest(null, userId, null, 1, 30)))
                : Read.hiddenRead();
        PageResult<WithdrawalOrderView> withdrawals = pageOrEmpty(withdrawalRead.value(), 1, 30);
        Read<Map<String, Object>> ledgerRead = canFinance && ledgerRequest == null
                ? read(() -> treasuryService.userLedger(userId))
                : Read.hiddenRead();
        Map<String, Object> ledger = mapOrEmpty(ledgerRead.value());
        Read<List<DeviceOpsView>> deviceRead = canDevices
                ? read(() -> deviceService.userDevices(userId, 200))
                : Read.hiddenRead();
        List<DeviceOpsView> devices = listOrEmpty(deviceRead.value());
        Read<PageResult<DeviceOrderView>> orderRead = canCommerce
                ? read(() -> deviceService.orders(new DeviceOrderQueryRequest(null, profile.userNo(), 1L, 50L)))
                : Read.hiddenRead();
        List<DeviceOrderView> orders = pageOrEmpty(orderRead.value(), 1, 50)
                .getRecords()
                .stream()
                .filter(order -> sameText(order.userNo(), profile.userNo()))
                .toList();
        Read<PageResult<RiskCaseView>> riskCaseRead = full
                ? read(() -> riskService.cases(new RiskCaseQueryRequest(userId, null, null, 1, 20, null)))
                : Read.hiddenRead();
        Read<RiskScoreUserView> riskScoreRead = full
                ? read(() -> riskService.currentScoreUser(profile.userNo()))
                : Read.hiddenRead();
        RiskScoreUserView riskScore = riskScoreRead.value();
        List<AuditLogRecord> audit = full ? safeList(() -> auditLogs(userId)) : List.of();

        Map<String, Object> risk = risk(profile, riskScore, riskCaseRead);
        risk.put("sourceStatus", riskScoreRead.hidden()
                ? "HIDDEN"
                : riskScoreRead.ready() && riskScore != null ? "READY" : "UNAVAILABLE");
        Map<String, Object> deviceSection = devices(devices);
        sourceStatus(deviceSection, deviceRead);
        Read<List<C1LedgerMapper.Totals>> totalsByAsset = canFinance && ledgerRequest != null
                ? read(() -> c1Ledger.count(userId) > C1_LEDGER_LIMIT
                        ? ApiResult.fail(422, "D4_USER_LEDGER_TOO_LARGE_REFINE_RANGE") : ApiResult.ok(c1Ledger.totals(userId)))
                : Read.hiddenRead();
        // All three reads share this detail transaction. Missing evidence must not be treated as zero.
        boolean noDeposits = totalsByAsset.ready() && totalsByAsset.value().stream().noneMatch(row -> row.depositRows() != 0)
                && Boolean.FALSE.equals(read(() -> ApiResult.ok(c1Ledger.hasDepositSource(userId))).value());
        Read<Map<String,Object>> totalsRead = canFinance ? read(() -> ApiResult.ok(noDeposits
                ? financeSupport.c1TotalsWithoutDeposits(userId) : financeSupport.displayTotals(userId))) : Read.hiddenRead();
        Map<String,Object> totals=mapOrEmpty(totalsRead.value());
        Map<String, Object> depositSection = deposits(deposits.getRecords(),totals);
        depositSection.put("total",deposits.getTotal());
        sourceStatus(depositSection, depositRead);
        Map<String, Object> withdrawalSection = withdrawals(withdrawals.getRecords(),totals,role);
        withdrawalSection.put("total",withdrawals.getTotal());
        sourceStatus(withdrawalSection, withdrawalRead);
        Read<UserLatestFundActivityView> latestDepositRead = canFinance
                ? read(() -> ApiResult.ok(latestFundActivityMapper.latestDeposit(userId,
                        java.time.LocalDateTime.ofInstant(Instant.now(), ffdd.opsconsole.shared.config.BusinessCalendar.STORAGE_ZONE))))
                : Read.hiddenRead();
        Read<UserLatestFundActivityView> latestWithdrawalRead = canFinance
                ? read(() -> ApiResult.ok(latestFundActivityMapper.latestWithdrawal(userId)))
                : Read.hiddenRead();
        Map<String, Object> rankBasis = canGrowth
                ? safeSection(() -> team(userId, listing == null))
                : hiddenSection();
        Map<String, Object> teamSection = listing != null && canGrowth ? publicationTeam(userId, listing, rankBasis) : rankBasis;
        Map<String, Object> notificationSection = canGrowth
                ? safeSection(() -> notifications(userId))
                : hiddenSection();
        List<TreasuryLedgerBillView> ledgerRows = ledgerRows(ledger);
        Map<String, Object> earningsSection = earnings(ledgerRows, deviceSection);
        Map<String, Object> referralSection = referral(teamSection, ledgerRows);
        if (listing != null) referralSection.remove("members");
        Map<String, Object> vrankSection = vrank(profile, rankBasis);
        Map<String, Object> financialSection = financial(profile, ledger, ledgerRows);
        if (canFinance && ledgerRequest != null) {
            if (totalsByAsset.ready()) {
                applyLedgerSummary(totalsByAsset.value(), ledger, earningsSection, referralSection, financialSection);
            } else {
                ledger.put("sourceStatus", "ERROR");
                earningsSection.put("sourceStatus", "ERROR");
                remove(earningsSection, "total", "totalUsdt", "totalNex", "records");
                remove(referralSection, "commissionUsdt", "commissionNex", "commissionRows");
                remove(financialSection, "exchangeRows", "stakingLedgerRows", "genesisLedgerRows");
            }
        }
        financialSection.put("byCurrency",totals.get("byCurrency"));
        financialSection.put("totalsStatus",totalsRead.hidden()?"FORBIDDEN":totalsRead.ready()?"READY":"ERROR");
        Map<String, Object> engagementSection = engagement(notificationSection, audit);
        Map<String, Object> commerceSection = commerce(orders);
        sourceStatus(commerceSection, orderRead);
        Map<String, Object> accountSection = account(profile, security, sessions, risk);
        Map<String, Object> hub = section(
                "deposit", depositSection,
                "withdrawal", withdrawalSection,
                "devices", deviceSection,
                "earnings", earningsSection,
                "referral", referralSection,
                "vrank", vrankSection,
                "financial", financialSection,
                "engagement", engagementSection,
                "commerce", commerceSection,
                "account", accountSection,
                "notification", notificationSection);

        var summary = summary(profile, security, sessions, depositSection, withdrawalSection, deviceSection, risk, teamSection);
        if (listing != null && canGrowth) {
            listing.metadata(summary);
            summary.put("teamVolumeUsd", teamSection.get("teamVolumeUsd"));
            summary.put("teamStatus", teamSection.get("teamStatus"));
        }
        if (full) {
            summary.put("onlineSessionCount", onlineSessionCount.value());
            summary.put("onlineSessionCountStatus", onlineSessionCount.ready() ? "READY" : "FAILED");
        }
        Map<String, Object> response = section(
                "profile", profile,
                "security", security,
                "sessions", sessions,
                "deposits", depositSection,
                "withdrawals", withdrawalSection,
                "ledger", ledger,
                "devices", deviceSection,
                "orders", section("total", orders.size(), "records", orders),
                "risk", risk,
                "team", teamSection,
                "notifications", notificationSection,
                "earnings", earningsSection,
                "referral", referralSection,
                "vrank", vrankSection,
                "financial", financialSection,
                "engagement", engagementSection,
                "commerce", commerceSection,
                "account", accountSection,
                "hub", hub,
                "audit", audit,
                "summary", summary,
                "sources", SOURCES,
                "redlines", List.of(
                        "server-canonical user 360",
                        "write actions require Idempotency-Key, reason and A2 audit",
                        "media URLs must come from nx_admin media upload APIs",
                        "sunset products are historical compatibility only"));
        trimForRole(response, role, full, canFinance, canGrowth, canDevices, canCommerce, inviter(userId, supportEntry));
        if (full) {
            response.put("sessionsStatus", sessionRead.ready() ? "READY" : "FAILED");
            response.put("acquisition", acquisition.value());
            response.put("acquisitionStatus", acquisition.ready() ? "READY" : "FAILED");
        }
        if (canFinance) {
            response.put("latestDeposit", latestDepositRead.value());
            response.put("latestDepositStatus", latestDepositRead.ready() ? "READY" : "ERROR");
            response.put("latestWithdrawal", latestWithdrawalRead.value());
            response.put("latestWithdrawalStatus", latestWithdrawalRead.ready() ? "READY" : "ERROR");
        }
        List<String> cardsViewed = response.keySet().stream()
                .filter(key -> !Set.of("sources", "redlines", "hub").contains(key))
                .toList();
        auditView(userId, profile, role, cardsViewed);
        return ApiResult.ok(response);
    }

    private void auditView(Long userId, UserAccountView profile, String role, List<String> cardsViewed) {
        // Both writes commit together. The stable audit key lets the C1 consumer
        // verify this particular view without matching actors or timestamps approximately.
        String eventId = outboxService.publish("USER_PROFILE", profile.userNo(), "ADMIN_USER_PROFILE_VIEWED", Map.of(
                "target_user_id", userId,
                "viewer_operator", AdminActorResolver.resolve("SYSTEM"),
                "viewer_role", role,
                "cards_viewed", cardsViewed,
                "occurred_at", Instant.now().toString()));
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("ADMIN.USER_PROFILE_VIEWED")
                .resourceType("USER_PROFILE")
                .resourceId(profile.userNo())
                .bizNo("C1-VIEW-" + eventId)
                .userId(userId)
                .actorType("ADMIN")
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(Map.of(
                        "role", role,
                        "cardsViewed", cardsViewed))
                .build());
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<PageResult<UserPresenceView.LoginDevice>> loginDevices(String userKey, int pageNum, int pageSize) {
        String lookupKey = trim(userKey);
        if (lookupKey == null) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "USER_ID_REQUIRED");
        }
        Long userId = userRepository.findUserIdByLookupKey(lookupKey).orElse(null);
        if (userId == null) return ApiResult.fail(404, "USER_NOT_FOUND");
        if (!canReadSessions(detailRole(userId))) return ApiResult.fail(403, "USER_SESSION_DETAILS_FORBIDDEN");
        Window window = userService.presenceWindow();
        long total = presenceMapper.countLoginDevices(userId);
        long offset = ((long) pageNum - 1) * pageSize;
        List<UserPresenceView.LoginDevice> records = offset >= total ? List.of()
                : presenceMapper.loginDevices(userId, window, pageSize, offset).stream()
                        .map(row -> new UserPresenceView.LoginDevice(row.deviceKey(), row.client(),
                                SessionClient.model(row.client(), row.deviceName()), row.deviceName(), row.mergedByName(),
                                row.firstLoginAt(), row.lastActiveAt(), row.loginCount(), row.loginCountIncludesLegacy(),
                                ClientIpMask.mask(row.clientIp()), row.status()))
                        .toList();
        return ApiResult.ok(new PageResult<>(total, pageNum, pageSize, records));
    }

    private String detailRole(long userId) {
        if (supportOwnership.currentSupportReader()) {
            supportOwnership.requireRead(userId);
            return "SUPPORT";
        }
        return text(roleResolver.resolveCode());
    }

    private boolean canReadSessions(String role) {
        return Set.of("SUPER_ADMIN", "RISK", "AUDITOR").contains(role);
    }

    private boolean canReadTeam(String role) {
        return canReadSessions(role) || "GROWTH".equals(role)
                || ("SUPPORT".equals(role) && SupportOwnershipService.hasAuthority("service_customer_team_read"));
    }

    public Map<Long, Map<String, Object>> profileInvitationCounts(List<Long> ids, String role) {
        if (ids.isEmpty() || !SupportOwnershipService.hasAuthority("user_c1hub_read")) return Map.of();
        return canReadTeam(supportOwnership.currentSupportReader() ? "SUPPORT" : text(role))
                ? invitationCounts(ids) : Map.of();
    }

    /** Roots are already scoped by the C1 or M1 list read. M1 permits aggregates independently of team access. */
    public Map<Long, Map<String, Object>> invitationCounts(List<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        var result = new LinkedHashMap<Long, Map<String, Object>>();
        for (var tree : invitations.readInvitations(ids)) {
            boolean complete = tree.completeness() == Completeness.COMPLETE;
            result.put(tree.rootCustomerId(), section("status", tree.countStatus(), "reasons", tree.countReasons(),
                    "direct", complete ? tree.direct() : null, "indirect", complete ? tree.total() - tree.direct() : null));
        }
        return result;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> profileInvitees(String userKey, String relation, int pageNum, String pageSize) {
        boolean scoped = supportOwnership.currentSupportReader();
        String role = scoped ? "SUPPORT" : text(roleResolver.resolveCode());
        if (!canReadTeam(role)) {
            throw new BizException(403, "USER_TEAM_READ_FORBIDDEN");
        }
        Long userId = userRepository.findUserIdByLookupKey(trim(userKey)).orElse(null);
        if (userId == null) return ApiResult.fail(404, "USER_NOT_FOUND");
        if (scoped) supportOwnership.requireRead(userId);
        return ApiResult.ok(invitees(userId, relation, pageNum, pageSize, role, scoped, false));
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String, Object> supportInvitees(long customerId, String relation, int pageNum, String pageSize) {
        if (!SupportOwnershipService.hasAuthority("service_customer_team_read")) {
            throw new BizException(403, "SUPPORT_TEAM_READ_FORBIDDEN");
        }
        supportOwnership.requireRead(customerId);
        return invitees(customerId, relation, pageNum, pageSize, "SUPPORT", true, true);
    }

    private Map<String, Object> invitees(long root, String relation, int pageNum, String requestedSize,
                                        String role, boolean scoped, boolean supportEntry) {
        boolean direct = "DIRECT".equals(relation);
        if ((!direct && !"INDIRECT".equals(relation)) || pageNum < 1
                || (requestedSize != null && !Set.of("20", "50", "100").contains(requestedSize))) {
            throw new BizException(400, "INVITEE_QUERY_INVALID");
        }
        int pageSize = requestedSize == null ? 20 : Integer.parseInt(requestedSize);
        var page = invitations.readInvitees(root, direct, pageNum, pageSize);
        var tree = page.tree();
        Integer total = switch (tree.completeness()) {
            case COMPLETE, PARTIAL -> direct ? tree.direct() : tree.total() - tree.direct();
            case UNKNOWN, FAILED -> null;
        };
        var ids = page.records().stream().map(Invitee::customerId).toList();
        var access = scoped ? supportOwnership.customerReadAccess(ids) : null;
        boolean canReadFunds = scoped ? access.hasPersonalMode() : UserProfileListView.canReadFunds(role);
        String fundsVisibility = !canReadFunds ? "NONE" : scoped ? "OWN_CUSTOMERS" : "ALL";
        var fundIds = scoped ? access.personal() : ids;
        var funds = canReadFunds && !fundIds.isEmpty() ? profileFunds(fundIds) : Map.<Long, Map<String, Object>>of();
        boolean showLoginIp = !scoped && canReadSessions(role);
        var profiles = ids.isEmpty() ? Map.<Long, UserOpsMapper.InviteeProfile>of() : userMapper.inviteeProfiles(ids);
        var presence = ids.isEmpty() ? Map.<Long, UserPresenceView>of() : userService.profilePresence(ids, userService.presenceWindow());
        var counts = invitationCounts(ids);
        var records = page.records().stream().map(row -> {
            Long id = row.customerId();
            boolean navigable = !scoped || access.readable().contains(id);
            var profile = profiles.get(id);
            var registeredAt = row.registeredAt() == null ? null : row.registeredAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            var view = section("userNo", row.userNo(), "nickname", row.nickname(), "layer", row.layer(),
                    "registeredAt", registeredAt, "status", row.status(), "navigable", navigable,
                    "userLevel", profile.userLevel(), "vRank", profile.vRank(), "lastLoginAt", profile.lastLoginAt(),
                    "presence", presence.get(id), "invitationCounts", counts.get(id));
            if (supportEntry && navigable) view.put("customerId", id);
            if (navigable && funds.containsKey(id)) view.put("funds", funds.get(id));
            if (showLoginIp) view.put("lastLoginIp", trustedLoginIp ? profile.lastLoginIp() : null);
            return view;
        }).toList();
        return section("relation", relation, "status", tree.countStatus(), "reasons", tree.countReasons(),
                "total", total, "pageNum", pageNum, "pageSize", pageSize, "fundsVisibility", fundsVisibility, "records", records);
    }

    private UserPresenceView.Acquisition acquisition(long userId) {
        var registration = presenceMapper.registration(userId);
        LocalDate h5Since = reportingDay("H5_CLICK");
        Map<String, UserPresenceView.DownloadDays> clicksByTarget = new LinkedHashMap<>();
        if (!registration.sandbox()) {
            for (var clicks : presenceMapper.downloadClicks(userId)) {
                clicksByTarget.put(clicks.target(), new UserPresenceView.DownloadDays(clicks.firstDate(), clicks.lastDate(), clicks.days()));
            }
        }
        var h5Clicks = new UserPresenceView.H5DownloadClicks(h5Since, registration.sandbox() ? "SANDBOX" : null,
                clicksByTarget.get("ios"), clicksByTarget.get("android"), clicksByTarget.get("official"));
        var login = presenceMapper.firstAppLogin(userId);
        UserPresenceView.FirstAppLogin firstLogin = null;
        if (login != null) {
            LocalDate firstOpenSince = reportingDay("FIRST_OPEN");
            LocalDate loginDay = BusinessCalendar.legacy().dateAtStorage(login.issuedAt());
            Boolean newInstall = login.firstOpenFound() ? Boolean.TRUE
                    : firstOpenSince != null && !loginDay.isBefore(firstOpenSince) ? Boolean.FALSE : null;
            firstLogin = new UserPresenceView.FirstAppLogin(login.client(), SessionClient.model(login.client(), login.deviceName()),
                    login.issuedAt(), newInstall);
        }
        boolean earlierUnknown = presenceMapper.hasEarlierUnknown(userId, login == null ? null : login.issuedAt());
        return new UserPresenceView.Acquisition(new UserPresenceView.Registration(registration.client(), registration.registeredAt()),
                h5Clicks, firstLogin, earlierUnknown);
    }

    private LocalDate reportingDay(String kind) {
        LocalDateTime startedAt = presenceMapper.reportingStart(kind);
        return startedAt == null ? null : BusinessCalendar.legacy().dateAt(startedAt.toInstant(ZoneOffset.UTC));
    }

    public Map<Long, Map<String, Object>> profileAdvisors(List<Long> customerIds) {
        return supportOwnership.profileAdvisors(customerIds);
    }

    private <T> Read<T> read(Supplier<ApiResult<T>> supplier) {
        try {
            ApiResult<T> result = supplier.get();
            if (result == null || result.getCode() != 0) {
                return Read.error();
            }
            return Read.ready(result.getData());
        } catch (RuntimeException ex) {
            return Read.error();
        }
    }

    private <T> List<T> safeList(Supplier<List<T>> supplier) {
        try {
            List<T> values = supplier.get();
            return values == null ? List.of() : values;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private Map<String, Object> safeSection(Supplier<Map<String, Object>> supplier) {
        try {
            Map<String, Object> value = supplier.get();
            return value == null ? errorSection() : value;
        } catch (RuntimeException ex) {
            return errorSection();
        }
    }

    private Map<String, Object> errorSection() {
        return section("total", 0, "records", List.of(), "sourceStatus", "ERROR");
    }

    private Map<String, Object> hiddenSection() {
        return section("total", 0, "records", List.of(), "sourceStatus", "HIDDEN");
    }

    private void sourceStatus(Map<String, Object> section, Read<?> read) {
        if (section != null && read != null && !read.ready()) {
            section.put("sourceStatus", read.hidden() ? "HIDDEN" : "ERROR");
        }
    }

    private List<Map<String, Object>> sanitizeSessions(List<UserPresenceMapper.SessionDetail> sessions) {
        return sessions.stream()
                .map(value -> section(
                        "deviceName", value.deviceName(),
                        "clientIpMasked", ClientIpMask.mask(value.clientIp()),
                        "status", value.status(),
                        "issuedAt", value.issuedAt(),
                        "lastActiveAt", value.lastActiveAt(),
                        "expiresAt", value.expiresAt(),
                        "revokedAt", value.revokedAt(),
                        "client", value.client(),
                        "model", SessionClient.model(value.client(), value.deviceName()),
                        "online", value.online()))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private void trimForRole(
            Map<String, Object> response,
            String role,
            boolean full,
            boolean canFinance,
            boolean canGrowth,
            boolean canDevices,
            boolean canCommerce,
            Map<String, Object> inviter) {
        UserAccountView profile = (UserAccountView) response.get("profile");
        Map<String, Object> projectedProfile = section(
                "id", profile.id(),
                "userNo", profile.userNo(),
                "nickname", profile.nickname(),
                "phoneMasked", profile.phoneMasked(),
                "countryCode", profile.countryCode(),
                "status", profile.status(),
                "userLevel", profile.userLevel(),
                "vRank", profile.vRank(),
                "registeredAt", profile.registeredAt(),
                "lastLoginAt", profile.lastLoginAt());
        if (canFinance) {
            projectedProfile.put("walletUsdt", profile.walletUsdt());
            projectedProfile.put("walletNex", profile.walletNex());
        }
        projectedProfile.put("inviter", inviter);
        var advisor = profileAdvisors(List.of(profile.id())).get(profile.id());
        if (advisor != null) projectedProfile.put("supportAdvisor", advisor);
        if (full) {
            projectedProfile.put("lastLoginIp", trustedLoginIp ? profile.lastLoginIp() : null);
            projectedProfile.put("twoFactorEnabled", profile.twoFactorEnabled());
            projectedProfile.put("riskScore", profile.riskScore());
            projectedProfile.put("riskBand", profile.riskBand());
            projectedProfile.put("deviceCount", profile.deviceCount());
            projectedProfile.put("activeDeviceCount", profile.activeDeviceCount());
        } else if ("SUPPORT".equals(role)) {
            projectedProfile.put("riskBand", profile.riskBand());
        }
        response.put("profile", projectedProfile);

        if (!full) {
            response.remove("security");
            response.remove("sessions");
            response.remove("audit");
            response.put("account", section(
                    "status", profile.status(),
                    "riskBand", "SUPPORT".equals(role) ? profile.riskBand() : null,
                    "sourceStatus", "READY"));
            if ("SUPPORT".equals(role)) {
                response.put("risk", section(
                        "bandLabel", profile.riskBand(),
                        "sourceStatus", "READY",
                        "casesSourceStatus", "HIDDEN"));
            } else {
                response.remove("risk");
            }
        }
        if (!canFinance) {
            remove(response, "deposits", "withdrawals", "ledger", "financial");
        }
        if (!canGrowth) {
            remove(response, "team", "notifications", "referral", "vrank", "engagement");
        }
        if (!canDevices) {
            response.remove("devices");
        }
        if (!canCommerce) {
            response.remove("orders");
            response.remove("commerce");
        }
        if (!full) {
            response.remove("earnings");
        }

        Object summaryValue = response.get("summary");
        if (summaryValue instanceof Map<?, ?> rawSummary) {
            Map<String, Object> summary = (Map<String, Object>) rawSummary;
            if (!full) {
                remove(summary, "twoFactorEnabled", "locked", "passwordResetRequired", "activeSessionCount", "riskScore");
            }
            if (!canFinance) {
                remove(summary, "walletUsdt", "walletNex", "depositedUsd", "withdrawnUsd", "withdrawRequestedUsd");
            }
            if (!canDevices) {
                remove(summary, "deviceCount", "activeDeviceCount", "onlineDeviceCount", "dailyUsdt", "dailyNex");
            }
            if (!canGrowth) {
                remove(summary, "teamSize", "directTeamSize", "teamVolumeUsd", "unreadNotificationCount");
            }
        }

        Map<String, Object> hub = new LinkedHashMap<>();
        Map<String, String> hubKeys = Map.ofEntries(
                Map.entry("deposit", "deposits"),
                Map.entry("withdrawal", "withdrawals"),
                Map.entry("devices", "devices"),
                Map.entry("earnings", "earnings"),
                Map.entry("referral", "referral"),
                Map.entry("vrank", "vrank"),
                Map.entry("financial", "financial"),
                Map.entry("engagement", "engagement"),
                Map.entry("commerce", "commerce"),
                Map.entry("account", "account"),
                Map.entry("notification", "notifications"));
        for (Map.Entry<String, String> entry : hubKeys.entrySet()) {
            String key = entry.getKey();
            String responseKey = entry.getValue();
            if (response.containsKey(responseKey)) {
                hub.put(key, response.get(responseKey));
            }
        }
        response.put("hub", hub);
    }

    private void remove(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            map.remove(key);
        }
    }

    private record Read<T>(T value, boolean ready, boolean hidden) {
        private static <T> Read<T> ready(T value) {
            return new Read<>(value, true, false);
        }

        private static <T> Read<T> error() {
            return new Read<>(null, false, false);
        }

        private static <T> Read<T> hiddenRead() {
            return new Read<>(null, false, true);
        }
    }

    private Map<String, Object> summary(
            UserAccountView profile,
            UserSecurityStatusView security,
            List<Map<String, Object>> sessions,
            Map<String, Object> deposits,
            Map<String, Object> withdrawals,
            Map<String, Object> devices,
            Map<String, Object> risk,
            Map<String, Object> team) {
        return section(
                "userId", profile.id(),
                "userNo", profile.userNo(),
                "status", profile.status(),
                "walletUsdt", money(profile.walletUsdt()),
                "walletNex", money(profile.walletNex()),
                "twoFactorEnabled", security != null && security.twoFactorEnabled(),
                "locked", security != null && security.locked(),
                "passwordResetRequired", security != null && security.passwordResetRequired(),
                "activeSessionCount", (int) sessions.stream().filter(session -> "ACTIVE".equalsIgnoreCase(String.valueOf(session.get("status")))).count(),
                "depositedUsd", deposits.get("confirmedUsd"),
                "withdrawnUsd", withdrawals.get("completedUsd"),
                "withdrawRequestedUsd", withdrawals.get("requestedUsd"),
                "deviceCount", devices.get("total"),
                "activeDeviceCount", devices.get("activeCount"),
                "onlineDeviceCount", devices.get("onlineCount"),
                "dailyUsdt", devices.get("dailyUsdt"),
                "teamSize", team.get("teamSize"),
                "riskScore", risk.get("effectiveScore"),
                "riskBand", risk.get("bandLabel"));
    }

    private Map<String, Object> publicationTeam(long userId, TeamListing listing, Map<String, Object> legacy) {
        var result = new LinkedHashMap<String, Object>();
        listing.metadata(result);
        if (!listing.available()) {
            for (String key : List.of("teamSize", "directCount", "countStatus", "countReasons")) result.put(key, legacy.get(key));
            result.put("sourceStatus", "UNAVAILABLE");
            return result;
        }
        var stats = listing.snapshot().user(userId);
        if (stats == null || stats.reason() != null) {
            result.put("teamStatus", stats == null ? "PENDING" : "UNAVAILABLE");
            result.put("countReasons", List.of(stats == null ? "PENDING" : stats.reason()));
            result.put("sourceStatus", "UNAVAILABLE");
            return result;
        }
        result.put("teamStats", listing.projection(userId, true));
        result.put("teamSize", stats.total().count());
        result.put("directCount", stats.direct().count());
        result.put("withinRewardRange", stats.firstSeven().count());
        result.put("beyondRewardRange", stats.beyondSeven().count());
        result.put("countStatus", "AVAILABLE");
        result.put("countReasons", List.of());
        if (stats.total().amountUsdt() != null) result.put("teamVolumeUsd", stats.total().amountUsdt().toPlainString());
        result.put("sourceStatus", "READY");
        return result;
    }

    private Map<String, Object> team(Long userId, boolean includeSample) {
        List<UserTeamMemberView> rows = includeSample ? userRepository.teamMembers(userId, 20) : List.of();
        BigDecimal volume = userRepository.sumTeamVolume(userId);
        Invitation tree = invitationTree(userId);
        boolean complete = tree.completeness() == Completeness.COMPLETE;
        return section(
                "teamSize", complete ? tree.total() : null,
                "directCount", complete ? tree.direct() : null,
                "withinRewardRange", complete ? tree.withinRewardRange() : null,
                "beyondRewardRange", complete ? tree.beyondRewardRange() : null,
                "countStatus", tree.countStatus(),
                "countReasons", tree.countReasons(),
                "teamVolumeUsd", money(volume),
                "records", rows,
                "sourceStatus", "READY");
    }

    private Invitation invitationTree(Long userId) {
        try {
            var rows = invitations.readInvitations(List.of(userId));
            return rows == null || rows.isEmpty() ? Invitation.failed(userId) : rows.get(0);
        } catch (RuntimeException ex) {
            return Invitation.failed(userId);
        }
    }

    private Map<String, Object> inviter(Long userId, boolean supportEntry) {
        UserInviterView view;
        try {
            view = userService.inviters(List.of(userId)).get(userId);
        } catch (RuntimeException ex) {
            view = null;
        }
        if (view == null) view = UserInviterView.unknown(UserInviterView.Reason.SOURCE_READ_FAILED);
        boolean present = view.state() == UserInviterView.State.PRESENT && view.userNo() != null;
        boolean scoped = supportEntry || supportOwnership.currentSupportReader();
        Long target = null;
        if (present && scoped) {
            try {
                target = userRepository.findUserIdByLookupKey(view.userNo()).orElse(null);
            } catch (RuntimeException ex) {
                target = null;
            }
        }
        boolean navigable = present;
        if (present && scoped) {
            try {navigable = target != null && supportOwnership.canRead(supportOwnership.actorId(), target);}
            catch (RuntimeException ex) {navigable = false;}
        }
        Map<String, Object> result = section(
                "state", view.state(), "userNo", view.userNo(), "nickname", view.nickname(),
                "reason", view.reason(), "navigable", navigable);
        if (supportEntry) result.put("customerId", navigable ? String.valueOf(target) : null);
        return result;
    }

    private Map<String, Object> notifications(Long userId) {
        List<UserNotificationView> rows = userRepository.notifications(userId, 20);
        return section(
                "total", rows.size(),
                "records", rows,
                "unreadCount", userRepository.countUnreadNotifications(userId),
                "pendingPushCount", userRepository.countPendingNotifications(userId),
                "failedPushCount", userRepository.countFailedNotifications(userId),
                "sourceStatus", "READY");
    }

    private Map<String, Object> deposits(List<DepositFlowView> rows,Map<String,Object> totals) {
        return section(
                "total", rows.size(),
                "records", rows,
                "confirmedUsd", supportTotal(totals,"creditedDepositTotal"),
                "sourceStatus", "READY");
    }

    private Map<String, Object> withdrawals(List<WithdrawalOrderView> rows,Map<String,Object> totals,String role) {
        Object records = "SUPPORT".equals(role) ? rows.stream().map(row -> section(
                "id", row.id(), "userId", row.userId(), "withdrawalNo", row.withdrawalNo(),
                "asset", row.asset(), "chain", row.chain(), "amount", row.amount(), "fee", row.fee(),
                "targetAddress", row.targetAddress(), "chainTxHash", row.chainTxHash(), "status", row.status(),
                "chainSubmittedAt", row.chainSubmittedAt(), "completedAt", row.completedAt(), "failedAt", row.failedAt(),
                "failureReason", row.failureReason(), "createdAt", row.createdAt(), "updatedAt", row.updatedAt(),
                "userNo", row.userNo(), "nickname", row.nickname(), "phoneMasked", row.phoneMasked(), "userStatus", row.userStatus(),
                "penaltyFeeRate", row.penaltyFeeRate(), "grossFee", row.grossFee(), "nexBurned", row.nexBurned(),
                "nexFeeOffsetRate", row.nexFeeOffsetRate(), "feeWaived", row.feeWaived(), "actualFee", row.actualFee(),
                "netReceive", row.netReceive(), "networkFee", row.networkFee(), "holdUntil", row.holdUntil())).toList() : rows;
        return section(
                "total", rows.size(),
                "records", records,
                "completedUsd", supportTotal(totals,"successfulWithdrawalPrincipalTotal"),
                "requestedUsd", supportTotal(totals,"processingWithdrawalPrincipalTotal"),
                "sourceStatus", "READY");
    }
    private static Object supportTotal(Map<String,Object> totals,String field) {
        if(totals.get("byCurrency") instanceof List<?> rows)
            for(Object value:rows) if(value instanceof Map<?,?> row && "USDT".equals(row.get("currency"))) return row.get(field);
        return null;
    }

    private Map<String, Object> devices(List<DeviceOpsView> rows) {
        long activeCount = rows.stream().filter(this::isActiveDevice).count();
        long onlineCount = rows.stream().filter(this::isOnlineDevice).count();
        BigDecimal dailyUsdt = rows.stream()
                .map(row -> safe(row.dailyUsdt()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal dailyNex = rows.stream()
                .map(row -> safe(row.dailyNex()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return section(
                "total", rows.size(),
                "records", rows,
                "activeCount", (int) activeCount,
                "onlineCount", (int) onlineCount,
                "dailyUsdt", money(dailyUsdt),
                "dailyNex", money(dailyNex),
                "sourceStatus", "READY");
    }

    private void applyLedgerSummary(List<C1LedgerMapper.Totals> totals, Map<String, Object> ledger,
                                    Map<String, Object> earnings, Map<String, Object> referral, Map<String, Object> financial) {
        long throughId = 0, total = 0, earningCount = 0, exchangeCount = 0, stakeCount = 0;
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        for (var row : totals) {
            throughId = Math.max(throughId, row.throughId());
            total += row.total();
            earningCount += row.earnings();
            exchangeCount += row.exchanges();
            stakeCount += row.stakes();
            sums.put(row.asset(), row.net());
            String suffix = switch (text(row.asset())) {
                case "USDT" -> "Usdt";
                case "UVT" -> "Nex";
                default -> null;
            };
            if (suffix != null) {
                earnings.put("total" + suffix, money(row.earned()));
                referral.put("commission" + suffix, money(row.commission()));
            }
        }
        ledger.put("view", "SUMMARY");
        ledger.put("throughId", Long.toString(throughId));
        ledger.put("total", total);
        ledger.put("exchangeTotal", exchangeCount);
        ledger.put("stakingTotal", stakeCount);
        ledger.put("sums", sums);
        earnings.put("total", earningCount);
        earnings.remove("records");
        referral.remove("commissionRows");
        financial.put("assetSums", sums);
        remove(financial, "exchangeRows", "stakingLedgerRows", "genesisLedgerRows");
    }

    private Map<String, Object> earnings(List<TreasuryLedgerBillView> ledgerRows, Map<String, Object> deviceSection) {
        List<TreasuryLedgerBillView> earningRows = ledgerRows.stream()
                .filter(row -> direction(row, "IN"))
                .filter(row -> ledgerKind(row, "EARNING", "REWARD", "COMMISSION", "MINING", "YIELD", "STAKING"))
                .toList();
        return section(
                "total", earningRows.size(),
                "records", earningRows,
                "totalUsdt", money(sumAsset(earningRows, "USDT")),
                "totalNex", money(sumAsset(earningRows, "UVT")),
                "deviceDailyUsdt", deviceSection.get("dailyUsdt"),
                "deviceDailyNex", deviceSection.get("dailyNex"),
                "sources", List.of("nx_wallet_ledger", "nx_user_device"),
                "sourceStatus", "READY");
    }

    private Map<String, Object> referral(Map<String, Object> teamSection, List<TreasuryLedgerBillView> ledgerRows) {
        List<TreasuryLedgerBillView> commissionRows = ledgerRows.stream()
                .filter(row -> direction(row, "IN"))
                .filter(row -> ledgerKind(row, "REFERRAL", "TEAM", "COMMISSION"))
                .toList();
        return section(
                "teamSize", teamSection.get("teamSize"),
                "directCount", teamSection.get("directCount"),
                "withinRewardRange", teamSection.get("withinRewardRange"),
                "beyondRewardRange", teamSection.get("beyondRewardRange"),
                "countStatus", teamSection.get("countStatus"),
                "countReasons", teamSection.get("countReasons"),
                "teamVolumeUsd", teamSection.get("teamVolumeUsd"),
                "members", teamSection.get("records"),
                "commissionRows", commissionRows,
                "commissionUsdt", money(sumAsset(commissionRows, "USDT")),
                "commissionNex", money(sumAsset(commissionRows, "UVT")),
                "sources", List.of("nx_user", "nx_order", "nx_team_member", "nx_wallet_ledger"),
                "sourceStatus", teamSection.getOrDefault("sourceStatus", "ERROR"));
    }

    private Map<String, Object> vrank(UserAccountView profile, Map<String, Object> teamSection) {
        return section(
                "currentRank", profile.vRank(),
                "userLevel", profile.userLevel(),
                "teamSize", teamSection.get("teamSize"),
                "directCount", teamSection.get("directCount"),
                "teamVolumeUsd", teamSection.get("teamVolumeUsd"),
                "promotionSignals", section(
                        "accountStatus", profile.status(),
                        "teamSize", teamSection.get("teamSize"),
                        "directCount", teamSection.get("directCount"),
                        "teamVolumeUsd", teamSection.get("teamVolumeUsd")),
                "sourceStatus", "READY");
    }

    private Map<String, Object> financial(
            UserAccountView profile,
            Map<String, Object> ledger,
            List<TreasuryLedgerBillView> ledgerRows) {
        List<TreasuryLedgerBillView> exchangeRows = ledgerRows.stream()
                .filter(row -> ledgerKind(row, "EXCHANGE", "SWAP", "CONVERT"))
                .toList();
        List<TreasuryLedgerBillView> stakingRows = ledgerRows.stream()
                .filter(row -> ledgerKind(row, "STAKING", "STAKE", "YIELD"))
                .toList();
        List<TreasuryLedgerBillView> genesisRows = ledgerRows.stream()
                .filter(row -> ledgerKind(row, "GENESIS"))
                .toList();
        return section(
                "wallet", section(
                        "usdt", money(amountValue(ledger.get("currentUsdtBalance"), profile.walletUsdt())),
                        "nex", money(amountValue(ledger.get("currentNexBalance"), profile.walletNex()))),
                "assetSums", ledger.get("sums"),
                "exchangeRows", exchangeRows,
                "stakingLedgerRows", stakingRows,
                "genesisLedgerRows", genesisRows,
                "sources", List.of("nx_wallet_ledger"),
                "sourceStatus", "READY");
    }

    private Map<String, Object> engagement(Map<String, Object> notificationSection, List<AuditLogRecord> audit) {
        List<AuditLogRecord> activityAudit = audit.stream()
                .filter(record -> record.getAction() != null)
                .filter(record -> text(record.getAction()).contains("CHECK")
                        || text(record.getAction()).contains("QUEST")
                        || text(record.getAction()).contains("MILESTONE")
                        || text(record.getAction()).contains("REWARD"))
                .toList();
        return section(
                "notifications", notificationSection.get("records"),
                "activityAudit", withActorDisplayNames(activityAudit),
                "checkInRewardAsset", "UVT",
                "sunsetCompatibility", List.of("legacy points records are read-only migration context"),
                "sourceStatus", "READY");
    }

    private List<Map<String, Object>> withActorDisplayNames(List<AuditLogRecord> rows) {
        if (rows.isEmpty()) return List.of();
        List<Long> ids = rows.stream()
                .filter(this::isTrustedAdminActor)
                .map(AuditLogRecord::getActorId)
                .filter(id -> id != null && id > 0)
                .distinct()
                .toList();
        List<String> usernames = rows.stream()
                .filter(this::isTrustedAdminActor)
                .filter(record -> record.getActorId() == null || record.getActorId() <= 0)
                .map(AuditLogRecord::getActorUsername)
                .filter(value -> value != null && !value.trim().isEmpty())
                .map(String::trim)
                .distinct()
                .toList();
        Map<Long, String> namesById = adminDisplayNames == null ? Map.of() : adminDisplayNames.byIds(ids);
        Map<String, String> namesByUsername = adminDisplayNames == null || usernames.isEmpty()
                ? Map.of() : adminDisplayNames.byUsernames(usernames);
        return rows.stream().map(record -> auditRow(record, actorDisplayName(record, namesById, namesByUsername))).toList();
    }

    private String actorDisplayName(AuditLogRecord record, Map<Long, String> namesById,
                                    Map<String, String> namesByUsername) {
        if (!isTrustedAdminActor(record)) return null;
        Long actorId = record.getActorId();
        if (actorId != null && actorId > 0) return namesById.get(actorId);
        if (record.getActorUsername() == null || record.getActorUsername().trim().isEmpty()) return null;
        return namesByUsername.get(record.getActorUsername().trim());
    }

    private boolean isTrustedAdminActor(AuditLogRecord record) {
        return "ADMIN".equals(text(record.getActorType()));
    }

    private Map<String, Object> auditRow(AuditLogRecord record, String actorDisplayName) {
        return section(
                "id", record.getId(),
                "traceId", record.getTraceId(),
                "serviceName", record.getServiceName(),
                "action", record.getAction(),
                "resourceType", record.getResourceType(),
                "resourceId", record.getResourceId(),
                "bizNo", record.getBizNo(),
                "userId", record.getUserId(),
                "actorId", record.getActorId(),
                "actorType", record.getActorType(),
                "actorUsername", record.getActorUsername(),
                "actorDisplayName", actorDisplayName,
                "clientIp", record.getClientIp(),
                "method", record.getMethod(),
                "path", record.getPath(),
                "result", record.getResult(),
                "riskLevel", record.getRiskLevel(),
                "detailJson", record.getDetailJson(),
                "schemaVersion", record.getSchemaVersion(),
                "createdAt", record.getCreatedAt());
    }

    private Map<String, Object> commerce(List<DeviceOrderView> orders) {
        long activeOrders = orders.stream()
                .filter(order -> List.of("ACTIVE", "PAID", "CREATED").contains(text(order.state())))
                .count();
        return section(
                "total", orders.size(),
                "orders", orders,
                "activeOrderCount", activeOrders,
                "receiptRows", orders,
                "trialRows", List.of(),
                "cartRows", List.of(),
                "sources", List.of("nx_device_order"),
                "sourceStatus", "READY");
    }

    private Map<String, Object> account(
            UserAccountView profile,
            UserSecurityStatusView security,
            List<Map<String, Object>> sessions,
            Map<String, Object> risk) {
        return section(
                "profile", profile,
                "security", security,
                "sessions", sessions,
                "compliance", section(
                        "riskScore", risk.get("effectiveScore"),
                        "riskBand", risk.get("bandLabel"),
                        "flags", risk.get("flags")),
                "sourceStatus", "READY");
    }

    private Map<String, Object> risk(
            UserAccountView profile, RiskScoreUserView score, Read<PageResult<RiskCaseView>> casesRead) {
        Integer effectiveScore = score == null ? null : score.effectiveScore();
        String bandLabel = score == null ? null : score.bandLabel();
        List<String> flags = new ArrayList<>();
        if (!"ACTIVE".equalsIgnoreCase(profile.status())) {
            flags.add(profile.status());
        }
        PageResult<RiskCaseView> casePage = casesRead.value();
        List<RiskCaseView> cases = casePage == null ? null : casePage.getRecords();
        Long openCases = cases == null ? null : cases.stream()
                .filter(riskCase -> !"FINALIZED".equalsIgnoreCase(riskCase.status()))
                .count();
        if (openCases != null && openCases > 0) {
            flags.add("OPEN_RISK_CASES:" + openCases);
        }
        return section(
                "score", score,
                "cases", listOrEmpty(cases),
                "casesSourceStatus", casesRead.hidden() ? "HIDDEN" : openCases == null ? "UNAVAILABLE" : "READY",
                "effectiveScore", effectiveScore,
                "bandLabel", bandLabel,
                "flags", flags,
                "openCaseCount", openCases);
    }

    private List<AuditLogRecord> auditLogs(Long userId) {
        AuditLogQueryRequest request = new AuditLogQueryRequest();
        request.setUserId(userId);
        request.setLimit(20);
        return auditLogService.list(request);
    }

    private List<TreasuryLedgerBillView> ledgerRows(Map<String, Object> ledger) {
        Object rows = ledger.get("rows");
        if (!(rows instanceof List<?> values)) {
            return List.of();
        }
        return values.stream()
                .filter(TreasuryLedgerBillView.class::isInstance)
                .map(TreasuryLedgerBillView.class::cast)
                .toList();
    }

    private boolean direction(TreasuryLedgerBillView row, String direction) {
        return text(row.direction()).equals(text(direction));
    }

    private boolean ledgerKind(TreasuryLedgerBillView row, String... keywords) {
        String bizType = text(row.bizType());
        String remark = text(row.remark());
        for (String keyword : keywords) {
            String normalized = text(keyword);
            if (bizType.contains(normalized) || remark.contains(normalized)) {
                return true;
            }
        }
        return false;
    }

    private BigDecimal sumAsset(List<TreasuryLedgerBillView> rows, String asset) {
        return rows.stream()
                .filter(row -> text(row.asset()).equals(text(asset)))
                .map(row -> safe(row.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal amountValue(Object value, BigDecimal fallback) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        return safe(fallback);
    }

    private boolean isActiveDevice(DeviceOpsView device) {
        String status = text(device.status());
        return List.of("ONLINE", "OFFLINE", "ACTIVE", "RUNNING").contains(status);
    }

    private boolean isOnlineDevice(DeviceOpsView device) {
        return "ONLINE".equals(text(device.status())) || "ONLINE".equals(text(device.runtimeStatus()));
    }

    private <T> T dataOrNull(ApiResult<T> result) {
        if (result == null || result.getCode() != 0) {
            return null;
        }
        return result.getData();
    }

    private <T> List<T> listOrEmpty(List<T> rows) {
        return rows == null ? List.of() : rows;
    }

    private <T> PageResult<T> pageOrEmpty(PageResult<T> page, long pageNum, long pageSize) {
        if (page == null) {
            return new PageResult<>(0, pageNum, pageSize, List.of());
        }
        if (page.getRecords() == null) {
            return new PageResult<>(page.getTotal(), page.getPageNum(), page.getPageSize(), List.of());
        }
        return page;
    }

    private Map<String, Object> mapOrEmpty(Map<String, Object> value) {
        return value == null ? new LinkedHashMap<>() : value;
    }

    private BigDecimal firstAmount(BigDecimal first, BigDecimal fallback) {
        return first == null ? safe(fallback) : safe(first);
    }

    private BigDecimal money(BigDecimal value) {
        return safe(value).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal safe(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private boolean sameText(String left, String right) {
        return text(left).equals(text(right));
    }

    private String text(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private String trim(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private Map<String, Object> section(Object... pairs) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            detail.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return detail;
    }
}
