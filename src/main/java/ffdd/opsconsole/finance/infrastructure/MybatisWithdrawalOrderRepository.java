package ffdd.opsconsole.finance.infrastructure;


import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.finance.domain.WithdrawalOrderRepository;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import ffdd.opsconsole.finance.mapper.WithdrawalOrderMapper;
import ffdd.opsconsole.shared.api.PageResult;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class MybatisWithdrawalOrderRepository implements WithdrawalOrderRepository {
    private final WithdrawalOrderMapper mapper;

    @Override
    public PageResult<WithdrawalOrderView> pageStatuses(Filters filters, List<String> statuses,
            boolean includeLateConflicts, String sortBy, String sortDirection, int pageNum, int pageSize) {
        long total = mapper.countPage(null, filters.userId(), filters.keyword(), filters.minAmount(), filters.maxAmount(),
                filters.minRiskScore(), filters.ipSegment(), filters.createdAtFrom(), filters.createdAtToExclusive(),
                filters.scope(), filters.advisorAdminId(), filters.lateConflictNeedsReview(), filters.chain(),
                statuses, includeLateConflicts);
        int offset = (pageNum-1)*pageSize;
        List<WithdrawalOrderView> records = offset>=total ? List.of() : mapper.page(null, filters.userId(),
                filters.keyword(), filters.minAmount(), filters.maxAmount(), filters.minRiskScore(), filters.ipSegment(),
                sortBy, sortDirection, pageSize, offset, filters.createdAtFrom(), filters.createdAtToExclusive(),
                filters.scope(), filters.advisorAdminId(), filters.lateConflictNeedsReview(), filters.chain(),
                statuses, includeLateConflicts);
        return new PageResult<>(total,pageNum,pageSize,records);
    }

    @Override
    public List<StatusCount> statusCounts(Filters filters) {
        return mapper.statusCounts(filters);
    }

    @Override
    public PageResult<WithdrawalOrderView> page(
            String status,
            Long userId,
            String keyword,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            Integer minRiskScore,
            int pageNum,
            int pageSize) {
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore,
                null, "createdAt", "desc", pageNum, pageSize);
    }

    @Override
    public PageResult<WithdrawalOrderView> page(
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
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore,
                ipSegment, sortBy, sortDirection, pageNum, pageSize, null, null);
    }

    @Override
    public PageResult<WithdrawalOrderView> page(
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
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore, ipSegment, sortBy, sortDirection,
                pageNum, pageSize, createdAtFrom, createdAtToExclusive, null, null);
    }

    @Override
    public PageResult<WithdrawalOrderView> page(String status, Long userId, String keyword, BigDecimal minAmount,
            BigDecimal maxAmount, Integer minRiskScore, String ipSegment, String sortBy, String sortDirection,
            int pageNum, int pageSize, LocalDateTime createdAtFrom, LocalDateTime createdAtToExclusive,
            ReadScope scope, Long advisorAdminId) {
        return page(status, userId, keyword, minAmount, maxAmount, minRiskScore, ipSegment, sortBy, sortDirection,
                pageNum, pageSize, createdAtFrom, createdAtToExclusive, scope, advisorAdminId, false, null);
    }

    @Override
    public PageResult<WithdrawalOrderView> page(String status, Long userId, String keyword, BigDecimal minAmount,
            BigDecimal maxAmount, Integer minRiskScore, String ipSegment, String sortBy, String sortDirection,
            int pageNum, int pageSize, LocalDateTime createdAtFrom, LocalDateTime createdAtToExclusive,
            ReadScope scope, Long advisorAdminId, boolean lateConflictNeedsReview, String chain) {
        String trimmedKeyword = keyword == null ? null : keyword.trim();
        String trimmedIpSegment = ipSegment == null ? null : ipSegment.trim();
        long total = mapper.countPage(
                status, userId, trimmedKeyword, minAmount, maxAmount, minRiskScore,
                trimmedIpSegment, createdAtFrom, createdAtToExclusive, scope, advisorAdminId, lateConflictNeedsReview, chain);
        List<WithdrawalOrderView> records = mapper.page(
                status, userId, trimmedKeyword, minAmount, maxAmount, minRiskScore,
                trimmedIpSegment, sortBy, sortDirection, pageSize, (pageNum - 1) * pageSize,
                createdAtFrom, createdAtToExclusive, scope, advisorAdminId, lateConflictNeedsReview, chain);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Override
    public Optional<WithdrawalOrderView> findByWithdrawalNo(String withdrawalNo) {
        return Optional.ofNullable(mapper.findByWithdrawalNo(withdrawalNo));
    }

    @Override
    public Optional<String> findUserCountryCode(Long userId) {
        return Optional.ofNullable(mapper.findUserCountryCode(userId));
    }

    @Override
    public void updateStatus(String withdrawalNo, String status, String failureReason) {
        mapper.updateStatus(withdrawalNo, status, failureReason);
    }

    @Override
    public boolean transitionStatus(String withdrawalNo, String expectedStatus, String newStatus, String failureReason) {
        return mapper.transitionStatus(withdrawalNo, expectedStatus, newStatus, failureReason) == 1;
    }

    @Override
    public boolean confirmSent(
            String withdrawalNo,
            String expectedStatus,
            String chainTxHash,
            LocalDateTime completedAt) {
        return mapper.confirmSent(withdrawalNo, expectedStatus, chainTxHash, completedAt) == 1;
    }

    @Override
    public boolean chainTxHashUsedByOtherWithdrawal(String withdrawalNo, String chainTxHash) {
        return mapper.countOtherByChainTxHash(withdrawalNo, chainTxHash) > 0;
    }

    @Override
    public boolean transitionStatusWithLifecycle(
            String withdrawalNo,
            String expectedStatus,
            String newStatus,
            String failureReason,
            LocalDateTime holdUntil,
            String owner,
            String period,
            String previousStatus) {
        return mapper.transitionStatusWithLifecycle(
                withdrawalNo, expectedStatus, newStatus, failureReason, holdUntil, owner, period, previousStatus) == 1;
    }

    @Override
    public int releaseExpiredHolds(LocalDateTime now) {
        return mapper.releaseExpiredHolds(now);
    }

    @Override
    public List<String> findExpiredLifecycleNos(LocalDateTime now, Boolean complianceEnabled, int cooldownDays) {
        return mapper.findExpiredLifecycleNos(now, complianceEnabled, cooldownDays);
    }

    @Override
    public BigDecimal findComplianceThreshold(String withdrawalNo) {
        return mapper.findComplianceThreshold(withdrawalNo);
    }

    @Override
    public boolean releaseExpiredLifecycle(
            String withdrawalNo, String expectedStatus, String newStatus, String failureReason, LocalDateTime now) {
        return mapper.releaseExpiredLifecycle(withdrawalNo, expectedStatus, newStatus, failureReason, now) == 1;
    }

    @Override
    public boolean accelerateDevelopmentH1Hold(
            String withdrawalNo,
            String expectedStatus,
            LocalDateTime expectedHoldUntil,
            LocalDateTime simulatedDueAt) {
        return mapper.accelerateDevelopmentH1Hold(
                withdrawalNo, expectedStatus, expectedHoldUntil, simulatedDueAt) == 1;
    }

    @Override
    public boolean lockDevelopmentH1Hold(String withdrawalNo) {
        return mapper.lockDevelopmentH1Hold(withdrawalNo) != null;
    }

    @Override
    public int freezePendingByUserId(Long userId, String reason) {
        return mapper.freezePendingByUserId(userId, reason);
    }

    @Override
    public int restoreFrozenByUserStatus(Long userId) {
        return mapper.restoreFrozenByUserStatus(userId);
    }

    @Override
    public boolean isFrozenByUserStatus(String withdrawalNo) {
        return mapper.countFrozenByUserStatus(withdrawalNo) > 0;
    }

    @Override
    public long countD2ActionableWithdrawals() {
        return mapper.countD2ActionableWithdrawals();
    }
}
