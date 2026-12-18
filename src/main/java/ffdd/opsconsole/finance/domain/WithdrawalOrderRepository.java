package ffdd.opsconsole.finance.domain;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.shared.api.PageResult;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface WithdrawalOrderRepository {
    record Filters(Long userId, String keyword, BigDecimal minAmount, BigDecimal maxAmount, Integer minRiskScore,
                   String ipSegment, LocalDateTime createdAtFrom, LocalDateTime createdAtToExclusive,
                   ReadScope scope, Long advisorAdminId, boolean lateConflictNeedsReview, String chain) {}
    record StatusCount(String status, long quantity, long lateConflicts) {}

    default PageResult<WithdrawalOrderView> pageStatuses(Filters filters, List<String> statuses,
            boolean includeLateConflicts, String sortBy, String sortDirection, int pageNum, int pageSize) {
        throw new UnsupportedOperationException("Withdrawal status groups require scoped repository support");
    }

    default List<StatusCount> statusCounts(Filters filters) {
        throw new UnsupportedOperationException("Withdrawal counts require scoped repository support");
    }

    PageResult<WithdrawalOrderView> page(
            String status,
            Long userId,
            String keyword,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            Integer minRiskScore,
            int pageNum,
            int pageSize);

    default PageResult<WithdrawalOrderView> page(
            String status,
            Long userId,
            String keyword,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            Integer minRiskScore,
            String ipSegment,
            String sortBy,
            String sortDirection,
            int pageNum,
            int pageSize) {
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore, pageNum, pageSize);
    }

    default PageResult<WithdrawalOrderView> page(
            String status,
            Long userId,
            String keyword,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            Integer minRiskScore,
            String ipSegment,
            String sortBy,
            String sortDirection,
            int pageNum,
            int pageSize,
            LocalDateTime createdAtFrom,
            LocalDateTime createdAtToExclusive) {
        if (createdAtFrom != null || createdAtToExclusive != null) {
            throw new UnsupportedOperationException("Withdrawal date filtering requires repository support");
        }
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore,
                ipSegment, sortBy, sortDirection, pageNum, pageSize);
    }

    default PageResult<WithdrawalOrderView> page(String status, Long userId, String keyword, BigDecimal minAmount,
            BigDecimal maxAmount, Integer minRiskScore, String ipSegment, String sortBy, String sortDirection,
            int pageNum, int pageSize, LocalDateTime createdAtFrom, LocalDateTime createdAtToExclusive,
            ReadScope scope, Long advisorAdminId) {
        if (scope != null || advisorAdminId != null) {
            throw new UnsupportedOperationException("Withdrawal customer scope requires repository support");
        }
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore, ipSegment, sortBy, sortDirection,
                pageNum, pageSize, createdAtFrom, createdAtToExclusive);
    }

    default PageResult<WithdrawalOrderView> page(String status, Long userId, String keyword, BigDecimal minAmount,
            BigDecimal maxAmount, Integer minRiskScore, String ipSegment, String sortBy, String sortDirection,
            int pageNum, int pageSize, LocalDateTime createdAtFrom, LocalDateTime createdAtToExclusive,
            ReadScope scope, Long advisorAdminId, boolean lateConflictNeedsReview, String chain) {
        if (lateConflictNeedsReview || chain != null) {
            throw new UnsupportedOperationException("Withdrawal conflict and chain filters require repository support");
        }
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore, ipSegment, sortBy, sortDirection,
                pageNum, pageSize, createdAtFrom, createdAtToExclusive, scope, advisorAdminId);
    }

    Optional<WithdrawalOrderView> findByWithdrawalNo(String withdrawalNo);

    Optional<String> findUserCountryCode(Long userId);

    void updateStatus(String withdrawalNo, String status, String failureReason);

    boolean transitionStatus(String withdrawalNo, String expectedStatus, String newStatus, String failureReason);

    default boolean confirmSent(
            String withdrawalNo,
            String expectedStatus,
            String chainTxHash,
            LocalDateTime completedAt) {
        return false;
    }

    default boolean chainTxHashUsedByOtherWithdrawal(String withdrawalNo, String chainTxHash) {
        return false;
    }

    default boolean transitionStatusWithLifecycle(
            String withdrawalNo,
            String expectedStatus,
            String newStatus,
            String failureReason,
            LocalDateTime holdUntil,
            String owner,
            String period,
            String previousStatus) {
        return transitionStatus(withdrawalNo, expectedStatus, newStatus, failureReason);
    }

    default int releaseExpiredHolds(LocalDateTime now) {
        return 0;
    }

    default List<String> findExpiredLifecycleNos(LocalDateTime now, Boolean complianceEnabled, int cooldownDays) {
        return List.of();
    }

    default BigDecimal findComplianceThreshold(String withdrawalNo) {
        return null;
    }

    default boolean releaseExpiredLifecycle(
            String withdrawalNo, String expectedStatus, String newStatus, String failureReason, LocalDateTime now) {
        return false;
    }

    default boolean accelerateDevelopmentH1Hold(
            String withdrawalNo,
            String expectedStatus,
            LocalDateTime expectedHoldUntil,
            LocalDateTime simulatedDueAt) {
        return false;
    }

    /**
     * Serializes development-only H1 expiry simulations for one withdrawal.
     * The concrete MySQL implementation holds the row mutex for the surrounding
     * idempotent command transaction and returns false outside the exact dev scope.
     */
    default boolean lockDevelopmentH1Hold(String withdrawalNo) {
        return false;
    }

    int freezePendingByUserId(Long userId, String reason);

    int restoreFrozenByUserStatus(Long userId);

    boolean isFrozenByUserStatus(String withdrawalNo);

    long countD2ActionableWithdrawals();
}
