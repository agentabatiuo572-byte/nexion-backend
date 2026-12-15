package ffdd.opsconsole.user.infrastructure;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.user.domain.UserPresenceView.Window;


import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.domain.UserAccountListEntryView;
import ffdd.opsconsole.user.domain.UserAccountControlFactView;
import ffdd.opsconsole.user.domain.UserAccountView;
import ffdd.opsconsole.user.domain.UserInviterView;
import ffdd.opsconsole.user.domain.UserAssetAdjustmentView;
import ffdd.opsconsole.user.domain.UserImpersonationSessionView;
import ffdd.opsconsole.user.domain.UserNotificationView;
import ffdd.opsconsole.user.domain.UserOpsRepository;
import ffdd.opsconsole.user.domain.UserReadonlyDeviceView;
import ffdd.opsconsole.user.domain.UserSecurityStatusView;
import ffdd.opsconsole.user.domain.UserSecurityUserRow;
import ffdd.opsconsole.user.domain.UserSessionView;
import ffdd.opsconsole.user.domain.UserTeamMemberView;
import ffdd.opsconsole.user.dto.UserAssetAdjustmentQueryRequest;
import ffdd.opsconsole.user.dto.UserQueryRequest;
import ffdd.opsconsole.user.mapper.UserOpsMapper;
import ffdd.opsconsole.shared.security.ClientIpMask;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class MybatisUserOpsRepository implements UserOpsRepository {
    private final UserOpsMapper mapper;
    private final ffdd.opsconsole.shared.security.UserSessionRevocationService revocations;

    @Override
    public Long dailyActiveUsers(LocalDate date) {
        return mapper.dailyActiveUsers(date);
    }

    @Override
    public Map<String, Object> overview() {
        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("totalUsers", mapper.countUsers());
        overview.put("activeUsers", mapper.countActiveUsers());
        overview.put("frozenUsers", mapper.countFrozenUsers());
        boolean riskAuthorityAvailable = mapper.countActiveRiskModels() == 1 && mapper.countFreshRiskScores() > 0;
        overview.put("riskAuthorityAvailable", riskAuthorityAvailable);
        overview.put("highRiskUsers", riskAuthorityAvailable ? mapper.countHighRiskUsers() : null);
        overview.put("highRiskThreshold", riskAuthorityAvailable ? mapper.activeHighRiskThreshold() : null);
        overview.put("activeSessions", mapper.countActiveSessions());
        overview.put("twoFactorEnabledUsers", mapper.countTwoFactorEnabledUsers());
        overview.put("lockedShort", mapper.countActiveShortLocks(10));
        overview.put("lockedLong", mapper.countActiveLongLocks(10));
        overview.put("tokenReuseToday", mapper.countEventToday("auth.refresh_token_reuse_detected"));
        overview.put("trustListCount", mapper.countActiveAccountListByKind("ALLOW"));
        overview.put("blockedListCount", mapper.countActiveAccountListByKind("BLOCK"));
        overview.put("activeImpersonations", mapper.countActiveImpersonations());
        overview.put("totalAccountLists", mapper.countAccountLists());
        overview.put("totalImpersonations", mapper.countImpersonations());
        overview.put("totalSessions", mapper.countSessions());
        return overview;
    }

    @Override
    public Map<String,Object> supportOverview(ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        java.util.Objects.requireNonNull(scope, "SUPPORT_READ_SCOPE_REQUIRED");
        Map<String,Object> overview=new LinkedHashMap<>(mapper.supportOverview(scope));
        boolean riskAvailable=mapper.countActiveRiskModels()==1 && ((Number)overview.remove("freshRiskCount")).longValue()>0;
        overview.put("riskAuthorityAvailable",riskAvailable);
        if(!riskAvailable) overview.put("highRiskUsers",null);
        overview.put("highRiskThreshold",riskAvailable?mapper.activeHighRiskThreshold():null);
        // C1's support projection does not imply authority over separate security/control dashboards.
        for(String field:List.of("activeSessions","twoFactorEnabledUsers","lockedShort","lockedLong","tokenReuseToday",
                "trustListCount","blockedListCount","activeImpersonations","totalAccountLists","totalImpersonations","totalSessions"))
            overview.put(field,null);
        return overview;
    }

    @Override
    public List<UserAccountView> search(String keyword, String status, int limit) {
        UserQueryRequest query = UserQueryRequest.basic(
                trim(keyword), status, null, 1, cappedLimit(limit), null);
        return mapper.pageUsers(query, statusList(status), 0, cappedLimit(limit), null);
    }

    @Override
    public List<UserAccountControlFactView> accountControlFacts(int limit) {
        return mapper.accountControlFacts(Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public Optional<UserAccountControlFactView> findAccountControlFact(Long userId) {
        return Optional.ofNullable(mapper.findAccountControlFact(userId));
    }

    @Override
    public PageResult<UserAccountView> pageProfiles(UserQueryRequest request) {
        return pageProfiles(request, null, false);
    }

    @Override
    public PageResult<UserAccountView> pageSupportProfiles(UserQueryRequest request) {
        return pageProfiles(request, supportPhoneKeyword(request == null ? null : request.keyword()), true);
    }

    @Override
    public PageResult<UserAccountView> pageSupportProfiles(UserQueryRequest request, ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        java.util.Objects.requireNonNull(scope, "SUPPORT_READ_SCOPE_REQUIRED");
        int pageNum = page(request == null ? null : request.pageNum());
        int pageSize = request == null || request.pageSize() == null ? 20 : Math.max(1, Math.min(200, request.pageSize()));
        UserQueryRequest query = normalizeProfileQuery(request, pageNum, pageSize);
        List<String> statuses = statusList(request == null ? null : request.status());
        String phoneKeyword = supportPhoneKeyword(request == null ? null : request.keyword());
        long total = mapper.countScopedUsersByQuery(query, statuses, phoneKeyword, scope);
        List<UserAccountView> records = total == 0 ? List.of()
                : mapper.pageScopedUsers(query, statuses, (long)(pageNum - 1) * pageSize, pageSize, phoneKeyword, scope);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public PageResult<UserAccountView> pagePresenceProfiles(UserQueryRequest request, ReadScope scope, String presence, Window window) {
        int pageNum = page(request.pageNum());
        Integer requestedSize = request.pageSize();
        int pageSize = scope == null ? profilePageSize(requestedSize)
                : requestedSize == null ? 20 : Math.max(1, Math.min(200, requestedSize));
        UserQueryRequest query = normalizeProfileQuery(request, pageNum, pageSize);
        List<String> statuses = statusList(request.status());
        String phoneKeyword = scope == null ? null : supportPhoneKeyword(request.keyword());
        long total = mapper.countPresenceProfiles(query, statuses, phoneKeyword, scope, presence, window);
        List<UserAccountView> records = total == 0 ? List.of() : mapper.pagePresenceProfiles(
                query, statuses, phoneKeyword, scope, presence, window, ((long) pageNum - 1) * pageSize, pageSize);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public PageResult<UserAccountView> pageTeamProfiles(UserQueryRequest request, ReadScope scope, String presence,
                                                        Window window, java.util.Comparator<Long> order) {
        int pageNum = page(request.pageNum());
        Integer requestedSize = request.pageSize();
        int pageSize = scope == null ? profilePageSize(requestedSize)
                : requestedSize == null ? 20 : Math.max(1, Math.min(200, requestedSize));
        var query = normalizeProfileQuery(request, pageNum, pageSize);
        var ids = mapper.teamProfileIds(query, statusList(request.status()),
                scope == null ? null : supportPhoneKeyword(request.keyword()), scope, presence, window);
        ids.sort(order);
        var selected = ids.stream().skip(((long) pageNum - 1) * pageSize).limit(pageSize).toList();
        List<UserAccountView> records = selected.isEmpty() ? List.of() : mapper.presenceExportRows(selected);
        return new PageResult<>(ids.size(), pageNum, pageSize, records);
    }

    @Override
    public List<UserAccountView> presenceExportProfiles(UserQueryRequest request, ReadScope scope, String presence,
                                                       Window window, int batchSize, int limit) {
        UserQueryRequest query = normalizeProfileQuery(request, 1, batchSize);
        List<String> statuses = statusList(request.status());
        String phoneKeyword = scope == null ? null : supportPhoneKeyword(request.keyword());
        List<Long> ids = mapper.presenceExportIds(query, statuses, phoneKeyword, scope, presence, window, limit);
        List<UserAccountView> rows = new java.util.ArrayList<>(ids.size());
        for (int start = 0; start < ids.size(); start += batchSize) {
            rows.addAll(mapper.presenceExportRows(ids.subList(start, Math.min(start + batchSize, ids.size()))));
        }
        return rows;
    }

    @Override
    public Optional<UserAccountView> findById(Long userId, ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        java.util.Objects.requireNonNull(scope, "SUPPORT_READ_SCOPE_REQUIRED");
        return Optional.ofNullable(mapper.findScopedById(userId, scope));
    }

    @Override
    public long countReadableSupportCustomers(List<Long> customerIds, ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope scope) {
        java.util.Objects.requireNonNull(scope, "SUPPORT_READ_SCOPE_REQUIRED");
        return mapper.countReadableSupportCustomers(customerIds,scope);
    }

    private PageResult<UserAccountView> pageProfiles(UserQueryRequest request, String phoneKeyword, boolean supportSearch) {
        List<String> statuses = statusList(request == null ? null : request.status());
        int pageNum = page(request == null ? null : request.pageNum());
        Integer requestedSize = request == null ? null : request.pageSize();
        int pageSize = supportSearch
                ? requestedSize == null ? 20 : Math.max(1, Math.min(200, requestedSize))
                : profilePageSize(requestedSize);
        UserQueryRequest query = normalizeProfileQuery(request, pageNum, pageSize);
        int offset;
        try {
            offset = Math.multiplyExact(pageNum - 1, pageSize);
        } catch (ArithmeticException invalidOffset) {
            throw new BizException(422, "C1_PAGE_NUM_INVALID");
        }
        long total = mapper.countUsersByQuery(query, statuses, phoneKeyword);
        List<UserAccountView> records = total == 0
                ? List.of()
                : mapper.pageUsers(query, statuses, offset, pageSize, phoneKeyword);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    private String supportPhoneKeyword(String keyword) {
        if (keyword == null || !keyword.trim().matches("[+0-9()\\s-]+")) {
            return null;
        }
        String digits = keyword.replaceAll("[^0-9]", "");
        return digits.length() >= 4 && digits.length() <= 15 ? digits : null;
    }

    @Override
    public Optional<UserAccountView> findById(Long userId) {
        return Optional.ofNullable(mapper.findById(userId));
    }

    @Override
    public Map<Long, UserInviterView> findInviters(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return Map.of();
        List<Long> ids = userIds.stream().filter(id -> id != null && id > 0).distinct().sorted().toList();
        if (ids.isEmpty()) return Map.of();
        List<UserOpsMapper.UserInviterRow> rows = mapper.pageInviters(ids);
        if (rows == null || rows.isEmpty()) return Map.of();
        Map<Long, UserInviterView> result = new LinkedHashMap<>();
        for (var row : rows) {
            if (row == null || row.userId() == null || row.userId() <= 0) continue;
            result.putIfAbsent(row.userId(), inviter(row));
        }
        return result;
    }

    private static UserInviterView inviter(UserOpsMapper.UserInviterRow row) {
        Long sponsor = row.sponsorUserId();
        if (sponsor == null || sponsor <= 0) return UserInviterView.none();
        if (row.inviterId() == null || row.inviterId() <= 0) {
            return UserInviterView.unknown(UserInviterView.Reason.DANGLING_SPONSOR);
        }
        if (!knownSandbox(row.userSandbox()) || !knownSandbox(row.inviterSandbox())) {
            return UserInviterView.unknown(UserInviterView.Reason.UNKNOWN_ENVIRONMENT);
        }
        if (!row.userSandbox().equals(row.inviterSandbox())) {
            return UserInviterView.unknown(UserInviterView.Reason.ENVIRONMENT_CONFLICT);
        }
        if (row.inviterDeleted() == null || row.inviterDeleted() < 0 || row.inviterDeleted() > 1) {
            return UserInviterView.unknown(UserInviterView.Reason.SOURCE_READ_FAILED);
        }
        String userNo = userNo(row.inviterId());
        return row.inviterDeleted() == 1
                ? UserInviterView.deleted(userNo)
                : UserInviterView.present(userNo, row.inviterNickname());
    }

    private static boolean knownSandbox(Integer sandbox) {
        return Integer.valueOf(0).equals(sandbox) || Integer.valueOf(1).equals(sandbox);
    }

    private static String userNo(long userId) {
        String digits = Long.toString(userId);
        return "U" + "0".repeat(Math.max(0, 8 - digits.length())) + digits;
    }

    @Override
    public List<UserReadonlyDeviceView> readonlyDevices(Long userId, int limit) {
        return mapper.readonlyDevices(userId, Math.max(1, Math.min(limit, 50)));
    }

    @Override
    public Optional<String> findWalletAddressByUserId(Long userId) {
        return Optional.ofNullable(mapper.findWalletAddressByUserId(userId)).filter(value -> !value.isBlank());
    }

    @Override
    public Optional<Long> findUserIdByLookupKey(String lookupKey) {
        return Optional.ofNullable(mapper.findUserIdByLookupKey(trim(lookupKey)));
    }

    @Override
    public Optional<UserSecurityStatusView> securityStatus(Long userId) {
        return Optional.ofNullable(mapper.securityStatus(userId));
    }

    @Override
    public List<UserSecurityUserRow> lockedSecurityUsers(
            int shortLockThreshold,
            int longLockThreshold,
            int shortLockMinutes,
            int longLockHours,
            int limit) {
        int normalizedShortThreshold = Math.max(shortLockThreshold, 1);
        int normalizedLongThreshold = Math.max(longLockThreshold, normalizedShortThreshold);
        return mapper.lockedSecurityUsers(
                normalizedShortThreshold,
                normalizedLongThreshold,
                Math.max(shortLockMinutes, 1),
                Math.max(longLockHours, 1),
                cappedLimit(limit));
    }

    @Override
    public List<UserSessionView> sessions(Long userId, int limit) {
        return sessions(userId, limit, 30);
    }

    @Override
    public List<UserSessionView> sessions(Long userId, int limit, int idleDays) {
        return mapper.sessions(userId, limit, Math.max(1, Math.min(idleDays, 90))).stream()
                .map(MybatisUserOpsRepository::sessionView)
                .toList();
    }

    @Override
    public long countActiveSessions(Long userId) {
        return countActiveSessions(userId, 30);
    }

    @Override
    public long countActiveSessions(Long userId, int idleDays) {
        return mapper.countActiveSessionsByUser(userId, Math.max(1, Math.min(idleDays, 90)));
    }

    @Override
    public long countActiveShortLocks(int longThreshold) {
        return mapper.countActiveShortLocks(Math.max(1, longThreshold));
    }

    @Override
    public long countActiveLongLocks(int longThreshold) {
        return mapper.countActiveLongLocks(Math.max(1, longThreshold));
    }

    @Override
    public long countRefreshTokenReuseToday() {
        return mapper.countEventToday("auth.refresh_token_reuse_detected");
    }

    @Override
    public long countRegistrationOtpToday() {
        return mapper.countRegistrationOtpToday();
    }

    @Override
    public long countRegistrationCaptchaTriggeredToday() {
        return mapper.countRegistrationCaptchaTriggeredToday();
    }

    @Override
    public long countRegistrationLoginLocksToday(String lockType) {
        return mapper.countRegistrationLoginLocksToday(lockType);
    }

    @Override
    public long countRegistrationStuffingClusters7d() {
        return mapper.countRegistrationStuffingClusters7d();
    }

    @Override
    public PageResult<UserSessionView> pageSessions(Long userId, int pageNum, int pageSize) {
        return pageSessions(userId, pageNum, pageSize, 30);
    }

    @Override
    public PageResult<UserSessionView> pageSessions(Long userId, int pageNum, int pageSize, int idleDays) {
        int normalizedPageNum = page(pageNum);
        int normalizedPageSize = pageSize(pageSize);
        long total = mapper.countSessionsByUser(userId);
        List<UserSessionView> records = total == 0
                ? List.of()
                : mapper.pageSessions(userId, (normalizedPageNum - 1) * normalizedPageSize, normalizedPageSize,
                        Math.max(1, Math.min(idleDays, 90))).stream()
                        .map(MybatisUserOpsRepository::sessionView)
                        .toList();
        return new PageResult<>(total, normalizedPageNum, normalizedPageSize, records);
    }

    @Override
    public List<UserTeamMemberView> teamMembers(Long userId, int limit) {
        return mapper.teamMembers(userId, cappedLimit(limit));
    }

    @Override
    public long countTeamMembers(Long userId) {
        return mapper.countTeamMembers(userId);
    }

    @Override
    public long countDirectTeamMembers(Long userId) {
        return mapper.countDirectTeamMembers(userId);
    }

    @Override
    public BigDecimal sumTeamVolume(Long userId) {
        BigDecimal volume = mapper.sumTeamVolume(userId);
        return volume == null ? BigDecimal.ZERO : volume;
    }

    @Override
    public List<UserNotificationView> notifications(Long userId, int limit) {
        return mapper.notifications(userId, cappedLimit(limit));
    }

    @Override
    public long countUnreadNotifications(Long userId) {
        return mapper.countUnreadNotifications(userId);
    }

    @Override
    public long countPendingNotifications(Long userId) {
        return mapper.countPendingNotifications(userId);
    }

    @Override
    public long countFailedNotifications(Long userId) {
        return mapper.countFailedNotifications(userId);
    }

    @Override
    public List<UserAccountListEntryView> accountLists(String status, int limit) {
        return mapper.accountLists(normalize(status), limit);
    }

    @Override
    public Optional<UserAccountListEntryView> findAccountList(Long userId) {
        return Optional.ofNullable(mapper.findAccountList(userId));
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public void upsertAccountList(Long userId, String kind, String reason, String operator, LocalDateTime expiresAt) {
        revocations.lockAccount(userId);
        mapper.upsertAccountList(userId, kind, reason, operator, expiresAt);
    }

    @Override
    public void removeAccountList(Long userId, String reason, String operator) {
        mapper.removeAccountList(userId, reason, operator);
    }

    @Override
    public List<UserImpersonationSessionView> impersonations(int limit) {
        return mapper.impersonations(limit);
    }

    @Override
    public List<UserImpersonationSessionView> impersonations(Long userId, int limit) {
        return mapper.impersonationsByUser(userId, Math.max(1, Math.min(limit, 100)));
    }

    @Override
    public long countImpersonations(Long userId) {
        return mapper.countImpersonationsByUser(userId);
    }

    @Override
    public Optional<UserImpersonationSessionView> findImpersonation(String sessionNo) {
        return Optional.ofNullable(mapper.findImpersonation(trim(sessionNo)));
    }

    @Override
    public void lockUser(Long userId) {
        mapper.lockUser(userId);
    }

    @Override
    public boolean hasActiveImpersonation(Long userId) {
        return mapper.countActiveImpersonationsByUser(userId) > 0;
    }

    @Override
    public List<UserImpersonationSessionView> expiredActiveImpersonations(int limit) {
        return mapper.expiredActiveImpersonations(Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public boolean expireActiveImpersonation(String sessionNo, String reason, String operator) {
        return mapper.expireActiveImpersonation(trim(sessionNo), reason, operator) == 1;
    }

    @Override
    public boolean terminateActiveImpersonation(String sessionNo, String reason, String operator) {
        return mapper.terminateActiveImpersonation(trim(sessionNo), reason, operator) == 1;
    }

    @Override
    public boolean transitionUserStatus(Long userId, String expectedStatus, String status, String reason) {
        return mapper.transitionUserStatus(userId, expectedStatus, status) == 1;
    }

    @Override
    public boolean freezeUserStatusWithSource(
            Long userId, String expectedStatus, String reason, String operator, String source, String sourceRef) {
        return mapper.freezeUserStatusWithSource(userId, expectedStatus, reason, operator, source, sourceRef) == 1;
    }

    @Override
    public boolean isFrozenBySource(Long userId, String source) {
        return mapper.countFrozenBySource(userId, source) > 0;
    }

    @Override
    public boolean hasUnresolvedCregisIncident(Long userId) {
        return mapper.unresolvedCregisIncidents(userId)>0;
    }

    @Override
    public boolean restoreUserStatusByFreezeSource(Long userId, String source, String sourceRef) {
        return mapper.restoreUserStatusByFreezeSource(userId, source, sourceRef) == 1;
    }

    @Override
    public Optional<UserSessionView> findSession(String refreshTokenId) {
        return Optional.ofNullable(mapper.findSession(refreshTokenId)).map(MybatisUserOpsRepository::sessionView);
    }

    private static UserSessionView sessionView(UserOpsMapper.SessionRow row) {
        return new UserSessionView(row.userId(), row.refreshTokenId(), row.deviceName(), ClientIpMask.mask(row.clientIp()),
                row.status(), row.issuedAt(), row.lastActiveAt(), row.expiresAt(), row.revokedAt());
    }

    @Override
    public boolean revokeSession(String refreshTokenId, String reason) {
        var session = mapper.findSession(refreshTokenId);
        return session != null && revocations.revokeOwned(session.userId(), refreshTokenId) > 0;
    }

    @Override
    public void revokeUserSessions(Long userId, String reason) {
        revocations.revokeAll(userId);
    }

    @Override
    public void revokeActiveUserSessions(Long userId, String reason, int idleDays) {
        revocations.revokeAll(userId);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public boolean disableTwoFactor(Long userId) {
        revocations.lockAccount(userId);
        return mapper.disableTwoFactor(userId) == 1;
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public boolean markPasswordResetRequired(Long userId, String resetMarker) {
        revocations.lockAccount(userId);
        // MySQL reports 2 affected rows when ON DUPLICATE KEY UPDATE changes an existing
        // security row; both the insert (1) and update (2) paths are successful writes.
        return mapper.markPasswordResetRequired(userId) > 0;
    }

    @Override
    public boolean resetLoginFailures(Long userId) {
        int securityRows = mapper.resetLoginFailures(userId);
        int guardRows = mapper.clearLoginGuardsByUserId(userId);
        return securityRows > 0 || guardRows > 0;
    }

    @Override
    public void recordImpersonationSession(String sessionNo, Long userId, int ttlMinutes, String operator, String reason, LocalDateTime expiresAt) {
        mapper.insertImpersonationSession(sessionNo, userId, ttlMinutes, operator, reason, expiresAt);
    }

    @Override
    public void createAssetAdjustment(
            String adjustmentNo,
            Long userId,
            String asset,
            String direction,
            BigDecimal amount,
            BigDecimal amountUsd,
            String reasonCode,
            String reason,
            String evidenceRef,
            String idempotencyKey,
            String reversalOf,
            String operator) {
        mapper.insertAssetAdjustment(
                adjustmentNo, userId, asset, direction, amount, amountUsd, reasonCode, reason,
                evidenceRef, idempotencyKey, reversalOf, operator);
    }

    @Override
    public PageResult<UserAssetAdjustmentView> pageAssetAdjustments(UserAssetAdjustmentQueryRequest request) {
        String status = normalize(request == null ? null : request.status());
        String asset = normalize(request == null ? null : request.asset());
        Long userId = request == null ? null : request.userId();
        String keyword = trim(request == null ? null : request.keyword());
        Boolean historyOnly = request == null ? null : request.historyOnly();
        int pageNum = page(request == null ? null : request.pageNum());
        int pageSize = pageSize(request == null ? null : request.pageSize());
        int offset = (pageNum - 1) * pageSize;
        long total = mapper.countAssetAdjustments(status, asset, userId, keyword, historyOnly);
        List<UserAssetAdjustmentView> records = total == 0
                ? List.of()
                : mapper.pageAssetAdjustments(status, asset, userId, keyword, historyOnly, offset, pageSize);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public Optional<UserAssetAdjustmentView> findAssetAdjustment(String adjustmentNo) {
        return Optional.ofNullable(mapper.findAssetAdjustment(trim(adjustmentNo)));
    }

    @Override
    public Long approveAssetAdjustmentAndPostLedger(UserAssetAdjustmentView adjustment, String checker, String reason) {
        if (adjustment == null) {
            throw new IllegalArgumentException("ASSET_ADJUSTMENT_REQUIRED");
        }
        String lockedStatus = normalize(mapper.lockAssetAdjustmentStatus(adjustment.adjustmentNo()));
        if (!List.of("PENDING", "PENDING_REVIEW", "SUSPENDED").contains(lockedStatus)) {
            throw new IllegalStateException("ASSET_ADJUSTMENT_NOT_REVIEWABLE");
        }
        String asset = normalize(adjustment.asset());
        String direction = normalize(adjustment.direction());
        mapper.ensureUserWallet(adjustment.userId());
        int walletRows = mapper.applyAssetAdjustmentToWallet(
                adjustment.userId(),
                asset,
                direction,
                adjustment.amount());
        if (walletRows == 0) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "C3_INSUFFICIENT_BALANCE");
        }
        BigDecimal balanceAfter = mapper.findWalletAvailable(adjustment.userId(), asset);
        if (balanceAfter == null) {
            throw new IllegalStateException("ASSET_ADJUSTMENT_BALANCE_NOT_FOUND");
        }
        mapper.upsertApprovedAssetAdjustmentLedger(
                adjustment.adjustmentNo(),
                adjustment.userId(),
                asset,
                direction,
                adjustment.amount(),
                balanceAfter,
                ledgerRemark(reason));
        Long ledgerId = mapper.findAssetAdjustmentLedgerId(adjustment.adjustmentNo(), asset, direction);
        if (ledgerId == null) {
            throw new IllegalStateException("ASSET_ADJUSTMENT_LEDGER_NOT_FOUND");
        }
        int adjustmentRows = mapper.approveAssetAdjustmentWithLedger(adjustment.adjustmentNo(), checker, reason, ledgerId);
        if (adjustmentRows == 0) {
            throw new IllegalStateException("ASSET_ADJUSTMENT_REVIEW_UPDATE_FAILED");
        }
        return ledgerId;
    }

    @Override
    public boolean reviewAssetAdjustment(String adjustmentNo, String status, String checker, String reason) {
        return mapper.reviewAssetAdjustment(adjustmentNo, status, checker, reason) == 1;
    }

    @Override
    public boolean withdrawAssetAdjustment(String adjustmentNo, String maker, String reason) {
        return mapper.withdrawAssetAdjustment(adjustmentNo, maker, reason) == 1;
    }

    @Override
    public boolean assetAdjustmentHasReversal(String adjustmentNo) {
        return mapper.countActiveAssetAdjustmentReversals(trim(adjustmentNo)) > 0;
    }

    @Override
    public BigDecimal findWalletPendingWithdraw(Long userId) {
        BigDecimal value = mapper.findWalletPendingWithdraw(userId);
        return value == null ? BigDecimal.ZERO : value;
    }

    private String normalize(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    private String ledgerRemark(String reason) {
        String remark = trim(reason);
        if (remark == null || remark.isBlank()) {
            return "C3 approved asset adjustment";
        }
        return remark.length() <= 255 ? remark : remark.substring(0, 255);
    }

    private List<String> statusList(String value) {
        String trimmed = trim(value);
        if (trimmed == null) {
            return List.of();
        }
        return Arrays.stream(trimmed.split(","))
                .map(this::normalize)
                .filter(item -> item != null && !item.isBlank())
                .distinct()
                .toList();
    }

    private Integer normalizeRiskMin(Integer value) {
        if (value == null) {
            return null;
        }
        return Math.max(0, Math.min(value, 100));
    }

    private UserQueryRequest normalizeProfileQuery(UserQueryRequest request, int pageNum, int pageSize) {
        return new UserQueryRequest(
                trim(request == null ? null : request.keyword()),
                normalize(request == null ? null : request.status()),
                normalizeRiskMin(request == null ? null : request.riskMin()),
                pageNum,
                pageSize,
                null,
                request == null ? null : request.userId(),
                lower(request == null ? null : request.phoneHash()),
                trim(request == null ? null : request.phoneMasked()),
                normalize(request == null ? null : request.tier()),
                normalize(request == null ? null : request.vRank()),
                trim(request == null ? null : request.referralCode()),
                request == null ? null : request.depositMin(),
                request == null ? null : request.depositMax(),
                request == null ? null : request.walletUsdtMin(),
                request == null ? null : request.walletUsdtMax(),
                request == null ? null : request.walletNexMin(),
                request == null ? null : request.walletNexMax(),
                normalize(request == null ? null : request.riskBand()),
                trim(request == null ? null : request.joinedFrom()),
                trim(request == null ? null : request.joinedTo()));
    }

    private String lower(String value) {
        String trimmed = trim(value);
        return trimmed == null ? null : trimmed.toLowerCase(Locale.ROOT);
    }

    private String trim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private int page(Integer value) {
        return value == null || value < 1 ? 1 : value;
    }

    private int pageSize(Integer value) {
        int normalized = value == null || value < 1 ? 20 : value;
        return Math.min(normalized, 100);
    }

    private int profilePageSize(Integer value) {
        if (value == null) {
            return 50;
        }
        return Math.min(Math.max(value, 20), 200);
    }

    private int cappedLimit(int limit) {
        return Math.min(Math.max(limit, 1), 100);
    }
}
