package ffdd.opsconsole.team.application;

import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.team.application.BinarySettlementPolicyProvider.BinarySettlementPolicy;
import ffdd.opsconsole.team.application.BinarySettlementPolicyProvider.PolicyBlocked;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper;
import ffdd.opsconsole.team.mapper.BinaryPlatformSettlementMapper;
import ffdd.opsconsole.team.mapper.BinaryPlatformSettlementMapper.Allocation;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper.BinaryCommissionEventRow;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper.BinaryLegAssignmentRow;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper.BinarySettlementRow;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper.LegVolumeSnapshot;
import ffdd.opsconsole.team.mapper.BinaryCommissionSettlementMapper.PaidOrderVolumeCandidate;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Minimal F3 money closure. No leg is inferred: every owner L1 root must have one immutable A/B assignment.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BinaryCommissionSettlementService {
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(6);
    static final String EARLIER_PERIOD_PENDING = "F3_EARLIER_PERIOD_PENDING";
    private static final DateTimeFormatter DAY_KEY = DateTimeFormatter.BASIC_ISO_DATE;
    /** F5 coolingDays 配置 key(PRD line231 默认30;读 commission/cooling-days)。 */
    private static final String CONFIG_KEY_COOLING_DAYS = "commission/cooling-days";
    private static final int DEFAULT_COOLING_DAYS = 30;

    private final BinaryCommissionSettlementMapper mapper;
    private final BinarySettlementPolicyProvider policyProvider;
    private final TreasuryLedgerPostingFacade ledgerFacade;
    private final AuditLogService auditLogService;
    private final PlatformConfigFacade configFacade;
    private final EventOutboxService eventOutboxService;

    private final AdminIdempotencyService idempotencyService;
    private BinaryPlatformSettlementPlan platformPlan;
    private BinaryPlatformSettlementMapper platformPeriods;

    @Autowired
    void configurePlatformCap(BinaryPlatformSettlementPlan platformPlan, BinaryPlatformSettlementMapper platformPeriods) {
        this.platformPlan = platformPlan;
        this.platformPeriods = platformPeriods;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AssignmentPage assignments(Long ownerUserId, Long memberUserId, String status, int page, int pageSize) {
        if (ownerUserId == null || ownerUserId <= 0 || (memberUserId != null && memberUserId <= 0)
                || !List.of("ALL", "ASSIGNED", "UNASSIGNED").contains(status == null ? "" : status)
                || page < 1 || pageSize < 1 || pageSize > 100) {
            throw new BizException(400, "BINARY_ASSIGNMENT_QUERY_INVALID");
        }
        if (mapper.userSandbox(ownerUserId) == null) {
            throw new BizException(404, "BINARY_OWNER_NOT_ACTIVE");
        }
        long total = mapper.countAssignmentMembers(ownerUserId, memberUserId, status);
        var records = mapper.listAssignmentMembers(ownerUserId, memberUserId, status, ((long) page - 1) * pageSize, pageSize);
        return new AssignmentPage(ownerUserId, status, page, pageSize, total, records);
    }

    public record AssignmentPage(Long ownerUserId, String status, int page, int pageSize, long total,
                                 List<BinaryCommissionSettlementMapper.AssignmentMemberRow> records) { }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public AssignmentResult assignLeg(
            Long ownerUserId, Long memberUserId, String rawLeg,
            Long actorAdminId, String actorUsername) {
        requirePositive(ownerUserId, "BINARY_OWNER_REQUIRED");
        requirePositive(memberUserId, "BINARY_MEMBER_REQUIRED");
        requirePositive(actorAdminId, "BINARY_ADMIN_ACTOR_REQUIRED");
        if (Objects.equals(ownerUserId, memberUserId)) throw new IllegalArgumentException("BINARY_MEMBER_NOT_OWNER_L1");
        String leg = normalizeLeg(rawLeg);
        String operator = text(actorUsername, "BINARY_ASSIGNER_REQUIRED");
        if (mapper.lockSponsorGraphForSettlement() == null) throw new IllegalStateException("SPONSOR_GRAPH_MUTEX_MISSING");
        if (mapper.lockActiveOwner(ownerUserId) == null
                || mapper.lockDirectMember(ownerUserId, memberUserId) == null) {
            throw new IllegalArgumentException("BINARY_MEMBER_NOT_OWNER_L1");
        }
        BinaryLegAssignmentRow existing = mapper.findAssignmentForUpdate(ownerUserId, memberUserId);
        if (existing != null) {
            if (!leg.equals(existing.leg())) throw new BizException(409, "BINARY_LEG_ASSIGNMENT_IMMUTABLE");
            return new AssignmentResult(ownerUserId, memberUserId, leg, true);
        }
        if (mapper.insertAssignment(ownerUserId, memberUserId, leg, actorAdminId, operator) != 1) {
            existing = mapper.findAssignmentForUpdate(ownerUserId, memberUserId);
            if (existing == null || !leg.equals(existing.leg())) {
                throw new BizException(409, "BINARY_LEG_ASSIGNMENT_IMMUTABLE");
            }
            return new AssignmentResult(ownerUserId, memberUserId, leg, true);
        }
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("F3_BINARY_LEG_ASSIGNED").resourceType("BINARY_LEG_ASSIGNMENT")
                .resourceId(ownerUserId + ":" + memberUserId).bizNo(ownerUserId + ":" + memberUserId)
                .userId(ownerUserId).actorId(actorAdminId).actorType("ADMIN").actorUsername(operator)
                .result("SUCCESS").riskLevel("HIGH")
                .detail(linked("ownerUserId", ownerUserId, "memberUserId", memberUserId, "leg", leg))
                .build());
        return new AssignmentResult(ownerUserId, memberUserId, leg, false);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public SettlementResult settle(Long ownerUserId, LocalDate settlementDate) {
        SettlementResult result = settleTrusted(ownerUserId, settlementDate, null, "SYSTEM", "SYSTEM", "系统周期结算", null);
        if ("BLOCKED".equals(result.status()) && !isBatchBlock(result.reason())) {
            recordBlockedDecision(result, null, null, "SYSTEM");
        }
        return result;
    }

    public String automaticBatchBlock(LocalDate date) {
        if (platformPeriods.period(date) != null) {
            return policyProvider.projectedCoverageBlock(platformPeriods.remaining(date));
        }
        return policyProvider.currentCoverageBlock();
    }

    static boolean isBatchBlock(String code) {
        return switch (code) {
            case "B1_COVERAGE_UNRELIABLE", "COVERAGE_BELOW_REDLINE",
                    "F3_BINARY_PAUSED", "F3_AUTO_SETTLEMENT_DISABLED", "F3_PLATFORM_QUOTE_UNAVAILABLE" -> true;
            default -> false;
        };
    }

    /** Legacy clients can recover a committed receipt without claiming another write. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public SettlementResult settleAsAdmin(
            Long ownerUserId, LocalDate settlementDate, String reason,
            Long actorAdminId, String actorUsername, String idempotencyKey) {
        requirePositive(ownerUserId, "BINARY_OWNER_REQUIRED");
        if (settlementDate == null) throw new IllegalArgumentException("BINARY_SETTLEMENT_DATE_REQUIRED");
        requirePositive(actorAdminId, "BINARY_ADMIN_ACTOR_REQUIRED");
        text(actorUsername, "BINARY_ADMIN_ACTOR_REQUIRED");
        String normalizedReason = reason(reason);
        var recovery = idempotencyService.recoveryResult("F3_BINARY_SETTLEMENT", idempotencyKey,
                requestHash(ownerUserId, settlementDate, normalizedReason), SettlementResult.class);
        if (recovery.status() == AdminIdempotencyService.RecoveryStatus.MISMATCH) {
            throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        BinarySettlementRow existing = mapper.findSettlementReceipt(ownerUserId, settlementDate);
        if (existing == null) throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
        SettlementResult replay = recovery.response();
        return replay != null && Objects.equals(existing.commissionEventId(), replay.commissionEventId())
                ? replay : fromExisting(existing);
    }

    @Transactional(readOnly = true)
    public void validateManualProposal(Long ownerUserId, LocalDate settlementDate) {
        if (ownerUserId == null || ownerUserId <= 0) throw new BizException(422, "BINARY_OWNER_REQUIRED");
        requireClosedSettlementDate(settlementDate);
        if (mapper.userSandbox(ownerUserId) == null) throw new BizException(404, "BINARY_OWNER_NOT_ACTIVE");
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public SettlementResult settleApproved(
            Long ownerUserId, LocalDate settlementDate, String makerReason,
            Long checkerId, String checkerUsername, String operationId, String decisionKey,
            String makerDisplayName) {
        if (!A2ReplayContext.isReplaying() || !StringUtils.hasText(operationId)
                || !operationId.equals(A2ReplayContext.operationId())) {
            throw new BizException(409, "A2_CONFIRMATION_REQUIRED");
        }
        requireClosedSettlementDate(settlementDate);
        requirePositive(checkerId, "BINARY_ADMIN_ACTOR_REQUIRED");
        ManualApproval approval = new ManualApproval(operationId, decisionKey, makerDisplayName,
                auditLogService.captureAdminDisplayName(checkerId));
        SettlementResult result = settleTrusted(ownerUserId, settlementDate, checkerId,
                text(checkerUsername, "BINARY_ADMIN_ACTOR_REQUIRED"), "ADMIN", makerReason,
                approval);
        if ("BLOCKED".equals(result.status())) recordBlockedDecision(result, approval, checkerId, checkerUsername);
        return result;
    }

    private void recordBlockedDecision(SettlementResult result, ManualApproval approval,
                                       Long checkerId, String checkerUsername) {
        Map<String, Object> detail = linked("ownerUserId", result.ownerUserId(),
                "settlementDate", result.settlementDate().toString(), "reason", result.reason(),
                "settlementMode", approval == null ? "AUTOMATIC" : "MANUAL");
        if (approval != null) {
            detail.put("a2OperationId", approval.operationId());
            detail.put("proposerName", approval.makerDisplayName());
            detail.put("approverName", approval.checkerDisplayName());
        }
        // A2 converts BLOCKED to a failed decision and rolls the money transaction back.
        // Keep only the decision fact in the existing independent audit transaction.
        var write = AuditLogWriteRequest.builder()
                .action("F3_BINARY_SETTLED").resourceType("BINARY_SETTLEMENT")
                .resourceId(settlementNo(result.ownerUserId(), result.settlementDate()))
                .userId(result.ownerUserId()).actorId(checkerId)
                .actorType(approval == null ? "SYSTEM" : "ADMIN").actorUsername(checkerUsername)
                .result("BLOCKED").riskLevel("HIGH").detail(detail).build();
        if (approval == null) auditLogService.recordRequired(write);
        else auditLogService.recordRequiredInNewTransaction(write);
    }

    private void requireClosedSettlementDate(LocalDate settlementDate) {
        if (settlementDate == null) throw new BizException(422, "BINARY_SETTLEMENT_DATE_REQUIRED");
        if (settlementDate.getYear() < 1000) throw new BizException(422, "BINARY_SETTLEMENT_DATE_INVALID");
        if (!settlementDate.isBefore(VietnamBusinessPeriod.dateAt(Instant.now()))) {
            throw new BizException(422, "F3_SETTLEMENT_DATE_NOT_CLOSED");
        }
    }

    private String requestHash(Long ownerUserId, LocalDate settlementDate, String reason) {
        String canonical = ownerUserId + "\u001f" + settlementDate + "\u001f" + reason;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA256_NOT_AVAILABLE", ex);
        }
    }

    private SettlementResult settleTrusted(
            Long ownerUserId, LocalDate settlementDate, Long actorId, String actorUsername,
            String actorType, String reason, ManualApproval approval) {
        requirePositive(ownerUserId, "BINARY_OWNER_REQUIRED");
        requireClosedSettlementDate(settlementDate);
        // This configuration row is also the shared lock for plan creation, payouts and switch changes.
        String autoSettle = configFacade.activeValueForUpdate(BinarySettlementPolicyProvider.AUTO_SETTLE_KEY)
                .orElseThrow(() -> new BizException(503, "F3_AUTO_SETTLEMENT_CONFIG_UNAVAILABLE"));
        if (approval == null && !Boolean.TRUE.equals(BinarySettlementPolicyProvider.parsePaused(autoSettle))) {
            return blockedWithoutRow(ownerUserId, settlementDate, "F3_AUTO_SETTLEMENT_DISABLED");
        }
        mapper.ensureSettlementMutex(ownerUserId, settlementDate);
        if (mapper.lockSettlementMutex(ownerUserId, settlementDate) == null) {
            throw new IllegalStateException("BINARY_SETTLEMENT_MUTEX_UNAVAILABLE");
        }
        if (approval != null) {
            BinarySettlementRow committed = mapper.findSettlementReceipt(ownerUserId, settlementDate);
            if (committed != null) return fromExisting(committed);
        }
        if (mapper.lockSponsorGraphForSettlement() == null) throw new IllegalStateException("SPONSOR_GRAPH_MUTEX_MISSING");
        if (mapper.lockActiveOwner(ownerUserId) == null) {
            return blockedWithoutRow(ownerUserId, settlementDate, "BINARY_OWNER_NOT_ACTIVE");
        }
        boolean productionAccount = Integer.valueOf(0).equals(mapper.userSandbox(ownerUserId));
        if (approval == null && !productionAccount) {
            return blockedWithoutRow(ownerUserId, settlementDate, "F3_AUTOMATIC_OWNER_SCOPE_INVALID");
        }
        reconcileRefundedVolumes(ownerUserId);
        if (mapper.countReversalRequiredVolumes(ownerUserId) > 0) {
            return blockedWithoutRow(ownerUserId, settlementDate, "BINARY_REFUND_REVERSAL_REQUIRED");
        }
        BinarySettlementRow existing = mapper.findSettlementForUpdate(ownerUserId, settlementDate);
        if (existing != null && !"BLOCKED".equalsIgnoreCase(existing.status())) {
            return approval == null ? fromExisting(existing)
                    : blockedWithoutRow(ownerUserId, settlementDate, "BINARY_SETTLEMENT_RECEIPT_UNAVAILABLE");
        }
        if (existing != null && mapper.deleteBlockedSettlement(ownerUserId, settlementDate) != 1) {
            throw new IllegalStateException("BINARY_BLOCKED_SETTLEMENT_RETRY_CONFLICT");
        }

        BinarySettlementPolicy policy;
        try {
            policy = approval == null ? policyProvider.lockPolicy() : policyProvider.lockPolicyForApproval();
        } catch (PolicyBlocked ex) {
            if (approval == null) throw ex;
            return blockedWithoutRow(ownerUserId, settlementDate, ex.getMessage());
        }

        var period = productionAccount ? platformPeriods.period(settlementDate) : null;
        int days = period != null ? period.periodDays()
                : isSettlementDue(settlementDate, policy.settlePeriod()) ? periodDays(settlementDate, policy.settlePeriod()) : 0;
        if (days > 0 && !policy.paused() && productionAccount
                && platformPlan.hasBlockingEarlierPeriod(ownerUserId, settlementDate,
                earlierVolumeStart(settlementDate, policy), previous -> !hasNoPayableVolume(prepare(ownerUserId,
                        previous.settlementDate(), policy, previous.periodDays(), null, "SYSTEM", "SYSTEM", true)))) {
            return blockedWithoutRow(ownerUserId, settlementDate, EARLIER_PERIOD_PENDING);
        }
        Preparation preparation = prepare(ownerUserId, settlementDate, policy, days, actorId, actorUsername, actorType, false);
        if (preparation.blocked() != null) return preparation.blocked();
        Quote quote = preparation.quote();
        BigDecimal rawAmount = quote.rawAmount();
        BigDecimal amount = rawAmount;
        String mode = approval == null ? "AUTOMATIC" : "MANUAL";
        Allocation allocation = null;
        BinaryPlatformSettlementPlan.ProposedPlan proposed = null;
        if (productionAccount) {
            if (period == null) {
                if (platformPeriods.hasEarlierSettlement(settlementDate)) {
                    return blockedWithoutRow(ownerUserId, settlementDate, "F3_LEGACY_PERIOD_NO_PLATFORM_CAP");
                }
                if (platformPeriods.includedInLaterPeriod(settlementDate)) {
                    return blockedWithoutRow(ownerUserId, settlementDate, "F3_DATE_INCLUDED_IN_LATER_PLATFORM_PERIOD");
                }
                BigDecimal capPct;
                try {
                    capPct = policyProvider.platformCapPctForUpdate();
                } catch (PolicyBlocked ex) {
                    if (approval == null) throw ex;
                    return blockedWithoutRow(ownerUserId, settlementDate, ex.getMessage());
                }
                try {
                    proposed = platformPlan.quote(settlementDate, days, capPct,
                            ownerUserId, rawAmount, owner -> quoteOwner(owner, settlementDate, policy, days));
                } catch (RuntimeException failure) {
                    log.warn("F3 platform settlement quote unavailable date={}", settlementDate, failure);
                    return blockedWithoutRow(ownerUserId, settlementDate, "F3_PLATFORM_QUOTE_UNAVAILABLE");
                }
                period = proposed.period();
                allocation = proposed.forOwner(ownerUserId);
            } else {
                allocation = platformPeriods.allocation(settlementDate, ownerUserId);
                if (allocation == null) {
                    return blockedWithoutRow(ownerUserId, settlementDate, "F3_PLATFORM_ALLOCATION_NOT_FROZEN");
                }
            }
        }
        if (allocation != null) {
            // An existing share can only decrease when live eligibility is rechecked.
            amount = allocation.allocated().multiply(rawAmount.min(allocation.rawAmount()))
                    .divide(allocation.rawAmount(), 6, RoundingMode.DOWN);
        }
        BigDecimal coverageImplication = approval == null
                ? proposed != null ? proposed.budget() : period != null ? platformPeriods.remaining(settlementDate) : amount
                : amount;
        if (coverageImplication.signum() > 0) {
            String coverageBlock = policyProvider.projectedCoverageBlock(coverageImplication);
            if (coverageBlock != null) return blockedWithoutRow(ownerUserId, settlementDate, coverageBlock);
        }
        if (proposed != null) platformPlan.freeze(proposed);

        BigDecimal left = quote.left();
        BigDecimal right = quote.right();
        BigDecimal rawMatched = quote.rawMatched();
        BigDecimal consumedMatched = quote.consumedMatched();
        BigDecimal settlementCap = quote.settlementCap();
        VolumeWindow volumeWindow = quote.volumeWindow();
        BigDecimal consumedBefore = volumeWindow.consumedBefore();
        String status = recordVolumeConsumption(ownerUserId, settlementDate, quote, amount);

        String settlementNo = settlementNo(ownerUserId, settlementDate);
        String billId = billId(ownerUserId, settlementDate);
        Long eventId = null;
        if (amount.signum() > 0) {
            String remark = "F3 binary settlement | rawMatched=" + rawMatched.toPlainString()
                    + " | consumedBefore=" + consumedBefore.toPlainString()
                    + " | rate=" + policy.matchRate().toPlainString();
            if (mapper.insertBinaryCommissionEvent(new BinaryCommissionEventRow(
                    ownerUserId, settlementNo, consumedMatched, amount, remark, resolveCoolingDays())) != 1) {
                throw new IllegalStateException("BINARY_COMMISSION_EVENT_INSERT_FAILED");
            }
            eventId = mapper.selectLastInsertId();
            if (eventId == null || eventId <= 0
                    || mapper.linkSettlementEvent(ownerUserId, settlementDate, eventId) != 1) {
                throw new IllegalStateException("BINARY_SETTLEMENT_EVENT_LINK_FAILED");
            }
            ledgerFacade.postLedgerEntry(
                    billId, ownerUserId, "TEAM_COMMISSION", "USDT", "IN", amount,
                    "PENDING", "F3 binary commission cooling payout");
        }
        Map<String, Object> auditDetail = linked(
                "leftVolume", left, "rightVolume", right,
                "rawMatched", rawMatched, "consumedBefore", consumedBefore,
                "consumedMatched", consumedMatched, "amountUsdt", amount,
                "settlementCap", settlementCap,
                "settlePeriod", policy.settlePeriod(),
                "residualPolicy", policy.residualPolicy(),
                "commissionEventId", eventId,
                "reason", reason);
        var residual = AuditLogService.f3ResidualSnapshot(policy.residualPolicy(), left, right,
                consumedBefore, consumedMatched);
        auditDetail.put("residualTrackARaw", residual.left());
        auditDetail.put("residualTrackBRaw", residual.right());
        auditDetail.put("residualAmountUsdt", residual.amount());
        auditDetail.put("settlementMode", mode);
        if (allocation != null) {
            if (platformPeriods.markSettled(settlementDate, ownerUserId, mode, rawAmount) != 1) {
                throw new IllegalStateException("F3_PLATFORM_ALLOCATION_ALREADY_SETTLED");
            }
            auditDetail.put("platformCapPct", period.platformCapPct());
            auditDetail.put("platformCapUsdt", period.capAmount());
            auditDetail.put("rawAmountUsdt", rawAmount);
            auditDetail.put("platformAllocatedUsdt", allocation.allocated());
            auditDetail.put("platformReductionPct", rawAmount.subtract(amount).multiply(BigDecimal.valueOf(100))
                    .divide(rawAmount, 6, RoundingMode.DOWN));
        }
        if (approval != null) {
            auditDetail.put("a2OperationId", approval.operationId());
            auditDetail.put("idempotencyKey", approval.decisionKey());
            auditDetail.put("proposerName", approval.makerDisplayName());
            auditDetail.put("approverName", approval.checkerDisplayName());
        }
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("F3_BINARY_SETTLED").resourceType("BINARY_SETTLEMENT")
                .resourceId(settlementNo).bizNo(billId).userId(ownerUserId).actorId(actorId)
                .actorType(actorType).actorUsername(actorUsername)
                .result("SUCCESS").riskLevel("HIGH")
                .detail(auditDetail)
                .build());
        if (eventId != null) {
            eventOutboxService.publish(
                    "BINARY_COMMISSION",
                    settlementNo,
                    "commission.paid",
                    linked(
                            "userId", ownerUserId,
                            "kind", "binary",
                            "currency", "USDT",
                            "amount", amount,
                            "smallerTrackGv", rawMatched,
                            "matchRate", policy.matchRate(),
                            "dailyCapApplied", rawAmount.compareTo(settlementCap) >= 0,
                            "commissionEventId", eventId));
        }
        return new SettlementResult(
                ownerUserId, settlementDate, status, amount.signum() == 0 ? "F3_PLATFORM_CAP_ZERO" : "", left, right,
                consumedMatched, amount, settlementCap, eventId, false);
    }


    private String recordVolumeConsumption(long owner, LocalDate date, Quote quote, BigDecimal amount) {
        String status = amount.signum() == 0 ? "CAPPED" : "PENDING";
        BinarySettlementRow pending = new BinarySettlementRow(null, owner, date, quote.leftRoot(), quote.rightRoot(),
                quote.left(), quote.right(), quote.consumedMatched(), amount, quote.settlementCap(), null, status);
        if (mapper.insertSettlement(pending) != 1) throw new IllegalStateException("BINARY_SETTLEMENT_INSERT_FAILED");
        VolumeWindow window = quote.volumeWindow();
        if (window.pairReset() && mapper.insertPairResetCursorCas(owner, date, window.fromVolumeId(), window.throughVolumeId(),
                quote.left(), quote.right(), quote.consumedMatched()) != 1) {
            throw new BizException(409, "F3_PAIR_RESET_CURSOR_CAS_CONFLICT");
        }
        return status;
    }

    // BinaryPlatformSettlementPlan invokes this in a rollback-only transaction.
    private BigDecimal quoteOwner(long owner, LocalDate date, BinarySettlementPolicy policy, int days) {
        if (mapper.lockActiveOwner(owner) == null) return ZERO;
        BinarySettlementRow settled = mapper.findSettlementForUpdate(owner, date);
        if (settled != null && !"BLOCKED".equals(settled.status())) return ZERO;
        reconcileRefundedVolumes(owner);
        if (mapper.countReversalRequiredVolumes(owner) > 0) return ZERO;
        // Consume earlier payable volume in date order before capturing orders for the later quote.
        // Zero records the same volume consumption without a commission, ledger entry or audit event.
        for (var previous : platformPeriods.earlierPendingPeriods(owner, date, earlierVolumeStart(date, policy))) {
            LocalDate earlierDate = previous.settlementDate();
            BinarySettlementRow existing = mapper.findSettlementForUpdate(owner, earlierDate);
            if (existing != null && !"BLOCKED".equals(existing.status())) continue;
            Preparation earlier = prepare(owner, earlierDate, policy, previous.periodDays(), null, "SYSTEM", "SYSTEM", true);
            if (hasNoPayableVolume(earlier)) continue;
            if (earlier.blocked() != null) {
                String block = earlier.blocked().reason();
                if ("BINARY_LEG_ASSIGNMENT_INCOMPLETE".equals(block) || "BINARY_BOTH_LEGS_REQUIRED".equals(block)) {
                    return ZERO;
                }
                throw new SettlementBlocked(block);
            }
            if (existing != null && mapper.deleteBlockedSettlement(owner, earlierDate) != 1) {
                throw new IllegalStateException("BINARY_BLOCKED_SETTLEMENT_RETRY_CONFLICT");
            }
            recordVolumeConsumption(owner, earlierDate, earlier.quote(), ZERO);
        }
        Preparation prepared = prepare(owner, date, policy, days, null, "SYSTEM", "SYSTEM", true);
        return prepared.quote() == null ? ZERO : prepared.quote().rawAmount();
    }

    private LocalDate earlierVolumeStart(LocalDate date, BinarySettlementPolicy policy) {
        return "每月清零".equals(policy.residualPolicy()) ? date.withDayOfMonth(1) : null;
    }

    private boolean hasNoPayableVolume(Preparation prepared) {
        return prepared.blocked() != null && switch (prepared.blocked().reason()) {
            case "BINARY_THRESHOLD_NOT_MET", "BINARY_NO_AVAILABLE_MATCHED_VOLUME", "BINARY_PAYABLE_AMOUNT_ZERO" -> true;
            default -> false;
        };
    }

    private Preparation prepare(Long ownerUserId, LocalDate settlementDate, BinarySettlementPolicy policy, int days,
                                Long actorId, String actorUsername, String actorType, boolean planning) {
        List<BinaryLegAssignmentRow> assignments = mapper.listAssignmentsForUpdate(ownerUserId);
        int directMembers = mapper.countDirectMembers(ownerUserId);
        if (policy.spilloverEnabled() && directMembers >= 2
                && (assignments == null || assignments.size() != directMembers)) {
            autoPlaceMissing(ownerUserId, assignments, actorId, actorUsername, actorType, planning);
            assignments = mapper.listAssignmentsForUpdate(ownerUserId);
        }
        LocalDate month = settlementDate.withDayOfMonth(1);
        LocalDateTime monthStart = VietnamBusinessPeriod.storageBoundary(month);
        boolean incomplete = directMembers < 2 || assignments == null || assignments.size() != directMembers;
        var currentLegs = assignments == null ? List.<BinaryLegAssignmentRow>of() : assignments;
        Long leftRoot = anchor(currentLegs, "A");
        Long rightRoot = anchor(currentLegs, "B");
        if (incomplete || leftRoot == null || rightRoot == null) {
            var historicalLegs = mapper.historicalSponsorLegs(ownerUserId, monthStart);
            if (historicalLegs.isEmpty()) {
                return new Preparation(blockedWithoutRow(ownerUserId, settlementDate, incomplete
                        ? "BINARY_LEG_ASSIGNMENT_INCOMPLETE" : "BINARY_BOTH_LEGS_REQUIRED"));
            }
            if (leftRoot == null) leftRoot = anchor(historicalLegs, "A");
            if (rightRoot == null) rightRoot = anchor(historicalLegs, "B");
            if (leftRoot == null || rightRoot == null) {
                return new Preparation(blockedWithoutRow(ownerUserId, settlementDate, "BINARY_BOTH_LEGS_REQUIRED"));
            }
        }
        LocalDateTime settlementWindowEnd = VietnamBusinessPeriod.storageBoundary(settlementDate.plusDays(1));
        try {
            capturePaidOrders(ownerUserId, monthStart, settlementWindowEnd);
        } catch (SettlementBlocked ex) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    ZERO, ZERO, ZERO, ex.getMessage()));
        }
        VolumeWindow volumeWindow = volumeWindow(
                ownerUserId, policy.residualPolicy(), monthStart, settlementWindowEnd, settlementDate);
        BigDecimal consumedBefore = volumeWindow.consumedBefore();
        BigDecimal left = volumeWindow.left();
        BigDecimal right = volumeWindow.right();

        if (policy.paused()) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, policy.dailyCap(), "F3_BINARY_PAUSED"));
        }
        if (days == 0) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, policy.dailyCap(), "F3_SETTLEMENT_NOT_DUE"));
        }
        if (left.compareTo(policy.threshold()) < 0 || right.compareTo(policy.threshold()) < 0) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, policy.dailyCap(), "BINARY_THRESHOLD_NOT_MET"));
        }

        BigDecimal rawMatched = left.min(right);
        BigDecimal availableMatched = rawMatched.subtract(consumedBefore).max(BigDecimal.ZERO);
        if (availableMatched.signum() <= 0) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, policy.dailyCap(), "BINARY_NO_AVAILABLE_MATCHED_VOLUME"));
        }
        BigDecimal settlementCap = policy.dailyCap()
                .multiply(BigDecimal.valueOf(days))
                .setScale(6, RoundingMode.DOWN);
        BigDecimal settledToday = money(mapper.settledAmountOnDate(ownerUserId, settlementDate));
        BigDecimal capRemaining = settlementCap.subtract(settledToday).max(BigDecimal.ZERO);
        if (capRemaining.signum() <= 0) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, settlementCap, "H1_BINARY_DAILY_CAP_EXHAUSTED"));
        }
        BigDecimal capMatched = capRemaining.divide(policy.matchRate(), 6, RoundingMode.DOWN);
        BigDecimal consumedMatched = availableMatched.min(capMatched).setScale(6, RoundingMode.DOWN);
        BigDecimal amount = consumedMatched.multiply(policy.matchRate()).setScale(6, RoundingMode.DOWN);
        if (consumedMatched.signum() <= 0 || amount.signum() <= 0) {
            return new Preparation(blocked(ownerUserId, settlementDate, leftRoot, rightRoot,
                    left, right, settlementCap, "BINARY_PAYABLE_AMOUNT_ZERO"));
        }
        return new Preparation(new Quote(leftRoot, rightRoot, left, right, rawMatched, consumedMatched,
                amount, settlementCap, volumeWindow));
    }

    private record Quote(Long leftRoot, Long rightRoot, BigDecimal left, BigDecimal right,
                         BigDecimal rawMatched, BigDecimal consumedMatched, BigDecimal rawAmount,
                         BigDecimal settlementCap, VolumeWindow volumeWindow) { }

    private record Preparation(Quote quote, SettlementResult blocked) {
        Preparation(Quote quote) { this(quote, null); }
        Preparation(SettlementResult blocked) { this(null, blocked); }
    }

    private VolumeWindow volumeWindow(
            Long ownerUserId,
            String residualPolicy,
            LocalDateTime monthStart,
            LocalDateTime settlementWindowEnd,
            LocalDate settlementDate) {
        if ("每次对碰清零".equals(residualPolicy)) {
            long fromVolumeId = positiveOrZero(mapper.latestPairResetThroughVolumeId(ownerUserId));
            long throughVolumeId = positiveOrZero(mapper.latestActiveVolumeIdInWindow(
                    ownerUserId, monthStart, settlementWindowEnd));
            if (throughVolumeId <= fromVolumeId) {
                return new VolumeWindow(ZERO, ZERO, ZERO, true, fromVolumeId, throughVolumeId);
            }
            LegVolumeSnapshot snapshot = mapper.pairResetLegVolumes(
                    ownerUserId, fromVolumeId, throughVolumeId, monthStart, settlementWindowEnd);
            return new VolumeWindow(
                    money(snapshot == null ? null : snapshot.leftVolume()),
                    money(snapshot == null ? null : snapshot.rightVolume()),
                    ZERO, true, fromVolumeId, throughVolumeId);
        }
        if ("转结".equals(residualPolicy)) {
            // The owner lock serializes dates. A later settlement may already have used these orders.
            BigDecimal consumed = money(mapper.totalConsumedMatched(ownerUserId));
            LegVolumeSnapshot snapshot = mapper.carriedLegVolumes(ownerUserId, settlementWindowEnd);
            BigDecimal left = money(snapshot == null ? null : snapshot.leftVolume())
                    .subtract(consumed).max(BigDecimal.ZERO).setScale(6, RoundingMode.DOWN);
            BigDecimal right = money(snapshot == null ? null : snapshot.rightVolume())
                    .subtract(consumed).max(BigDecimal.ZERO).setScale(6, RoundingMode.DOWN);
            return new VolumeWindow(left, right, ZERO, false, 0L, 0L);
        }
        BigDecimal consumed = money(mapper.consumedMatchedInMonth(
                ownerUserId, settlementDate.withDayOfMonth(1)));
        LegVolumeSnapshot snapshot = mapper.monthlyLegVolumes(ownerUserId, monthStart, settlementWindowEnd);
        return new VolumeWindow(
                money(snapshot == null ? null : snapshot.leftVolume()),
                money(snapshot == null ? null : snapshot.rightVolume()),
                consumed, false, 0L, 0L);
    }

    private long positiveOrZero(Long value) {
        return value == null || value < 0 ? 0L : value;
    }

    private void reconcileRefundedVolumes(Long ownerUserId) {
        int invalidVolumes = mapper.countInvalidPaidOrderVolumes(ownerUserId);
        if (invalidVolumes <= 0) return;
        int reversalRequired = mapper.markInvalidPaidOrderVolumesReversalRequired(ownerUserId);
        int voided = mapper.voidInvalidUnconsumedPaidOrderVolumes(ownerUserId);
        if (reversalRequired + voided != invalidVolumes) {
            throw new IllegalStateException("BINARY_REFUND_RECONCILIATION_FAILED");
        }
    }

    private void capturePaidOrders(Long ownerUserId, LocalDateTime monthStart, LocalDateTime monthEnd) {
        List<PaidOrderVolumeCandidate> candidates = mapper.listPaidOrderCandidates(ownerUserId, monthStart, monthEnd);
        if (candidates == null) throw new SettlementBlocked("BINARY_PAID_ORDER_SOURCE_UNAVAILABLE");
        for (PaidOrderVolumeCandidate candidate : candidates) {
            if (candidate == null || candidate.mappedRootCount() != 1
                    || !List.of("A", "B").contains(candidate.leg())
                    || candidate.amountUsdt() == null || candidate.amountUsdt().signum() <= 0
                    || candidate.paidAt() == null || !StringUtils.hasText(candidate.orderNo())) {
                throw new SettlementBlocked("BINARY_ORDER_MAPPING_AMBIGUOUS");
            }
            if (mapper.insertPaidOrderVolume(ownerUserId, candidate) == 1) continue;
            PaidOrderVolumeCandidate stored = mapper.findPaidOrderVolumeForUpdate(ownerUserId, candidate.orderNo());
            if (!sameVolume(stored, candidate)) throw new SettlementBlocked("BINARY_ORDER_VOLUME_CONFLICT");
        }
    }

    private boolean sameVolume(PaidOrderVolumeCandidate stored, PaidOrderVolumeCandidate candidate) {
        return stored != null
                && Objects.equals(stored.orderUserId(), candidate.orderUserId())
                && Objects.equals(stored.rootMemberUserId(), candidate.rootMemberUserId())
                && Objects.equals(stored.leg(), candidate.leg())
                && money(stored.amountUsdt()).compareTo(money(candidate.amountUsdt())) == 0
                && Objects.equals(stored.paidAt(), candidate.paidAt());
    }

    private SettlementResult blocked(
            Long ownerUserId, LocalDate date, Long leftRoot, Long rightRoot,
            BigDecimal left, BigDecimal right, BigDecimal cap, String reason) {
        // BLOCKED is a retriable decision, not a durable payout. Do not consume the owner/date
        // idempotency key: assignment/config/B1/threshold repairs may safely retry the same day.
        return new SettlementResult(ownerUserId, date, "BLOCKED", reason,
                money(left), money(right), ZERO, ZERO, money(cap), null, false);
    }

    private SettlementResult blockedWithoutRow(Long ownerUserId, LocalDate date, String reason) {
        return new SettlementResult(ownerUserId, date, "BLOCKED", reason,
                ZERO, ZERO, ZERO, ZERO, ZERO, null, false);
    }

    private SettlementResult fromExisting(BinarySettlementRow row) {
        return new SettlementResult(
                row.userId(), row.settlementDate(), row.status(), "IDEMPOTENT_REPLAY",
                money(row.leftVolume()), money(row.rightVolume()), money(row.matchedVolume()),
                money(row.amountUsdt()), money(row.dailyCapUsdt()), row.commissionEventId(), true);
    }

    private Long anchor(List<BinaryLegAssignmentRow> assignments, String leg) {
        return assignments.stream().filter(row -> leg.equals(row.leg()))
                .map(BinaryLegAssignmentRow::memberUserId).min(Long::compareTo).orElse(null);
    }

    private void autoPlaceMissing(
            Long ownerUserId,
            List<BinaryLegAssignmentRow> current,
            Long actorId,
            String actorUsername,
            String actorType,
            boolean planning) {
        List<BinaryLegAssignmentRow> safeCurrent = current == null ? List.of() : current;
        int aCount = (int) safeCurrent.stream().filter(row -> "A".equals(row.leg())).count();
        int bCount = (int) safeCurrent.stream().filter(row -> "B".equals(row.leg())).count();
        List<Long> missing = mapper.listUnassignedDirectMembersForUpdate(ownerUserId);
        if (missing == null) throw new IllegalStateException("BINARY_AUTO_PLACEMENT_SOURCE_UNAVAILABLE");
        for (Long memberUserId : missing) {
            String leg = aCount <= bCount ? "A" : "B";
            if (mapper.insertAssignment(ownerUserId, memberUserId, leg,
                    actorId == null ? 0L : actorId,
                    "SYSTEM".equals(actorType) ? "SYSTEM_AUTO_PLACEMENT" : actorUsername) != 1) {
                BinaryLegAssignmentRow replay = mapper.findAssignmentForUpdate(ownerUserId, memberUserId);
                if (replay == null || !leg.equals(replay.leg())) {
                    throw new BizException(409, "BINARY_AUTO_PLACEMENT_CONFLICT");
                }
            } else if (!planning) {
                auditLogService.recordRequired(AuditLogWriteRequest.builder()
                        .action("F3_BINARY_AUTO_PLACED").resourceType("BINARY_LEG_ASSIGNMENT")
                        .resourceId(ownerUserId + ":" + memberUserId)
                        .bizNo(ownerUserId + ":" + memberUserId).userId(ownerUserId)
                        .actorId(actorId).actorType(actorType).actorUsername(actorUsername)
                        .result("SUCCESS").riskLevel("HIGH")
                        .detail(linked("ownerUserId", ownerUserId, "memberUserId", memberUserId, "leg", leg))
                        .build());
            }
            if ("A".equals(leg)) aCount++; else bCount++;
        }
    }

    private boolean isSettlementDue(LocalDate date, String settlePeriod) {
        return switch (settlePeriod) {
            case "每日" -> true;
            case "每周" -> date.getDayOfWeek() == java.time.DayOfWeek.SUNDAY;
            case "每月" -> date.getDayOfMonth() == date.lengthOfMonth();
            default -> false;
        };
    }

    private int periodDays(LocalDate date, String settlePeriod) {
        return switch (settlePeriod) {
            case "每日" -> 1;
            case "每周" -> 7;
            case "每月" -> date.lengthOfMonth();
            default -> 0;
        };
    }

    private String normalizeLeg(String value) {
        String leg = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!List.of("A", "B").contains(leg)) throw new IllegalArgumentException("BINARY_LEG_INVALID");
        return leg;
    }

    /** F5 coolingDays(读 commission/cooling-days,默认30;PRD line231)。 */
    private int resolveCoolingDays() {
        return configFacade.activeValue(CONFIG_KEY_COOLING_DAYS)
                .map(v -> {
                    try { return Integer.parseInt(v.trim()); }
                    catch (NumberFormatException e) { return null; }
                })
                .filter(d -> d >= 0)
                .orElse(DEFAULT_COOLING_DAYS);
    }

    private String text(String value, String code) {
        if (!StringUtils.hasText(value) || value.trim().length() > 64) throw new IllegalArgumentException(code);
        return value.trim();
    }

    private String reason(String value) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException("REASON_REQUIRED");
        }
        String reason = value.trim();
        if (reason.length() < 8 || reason.length() > 200) {
            throw new IllegalArgumentException("REASON_REQUIRED");
        }
        return reason;
    }

    private void requirePositive(Long value, String code) {
        if (value == null || value <= 0) throw new IllegalArgumentException(code);
    }

    private BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(6, RoundingMode.DOWN);
    }

    private String settlementNo(Long ownerUserId, LocalDate date) {
        return "BINARY-" + ownerUserId + "-" + DAY_KEY.format(date);
    }

    private String billId(Long ownerUserId, LocalDate date) {
        return "F3-BINARY-" + ownerUserId + "-" + DAY_KEY.format(date);
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    private static final class SettlementBlocked extends RuntimeException {
        private SettlementBlocked(String code) {
            super(code);
        }
    }

    private record VolumeWindow(
            BigDecimal left,
            BigDecimal right,
            BigDecimal consumedBefore,
            boolean pairReset,
            long fromVolumeId,
            long throughVolumeId) { }

    private record ManualApproval(String operationId, String decisionKey,
                                  String makerDisplayName, String checkerDisplayName) { }

    public record AssignmentResult(Long ownerUserId, Long memberUserId, String leg, boolean replayed) { }

    public record SettlementResult(
            Long ownerUserId,
            LocalDate settlementDate,
            String status,
            String reason,
            BigDecimal leftVolume,
            BigDecimal rightVolume,
            BigDecimal matchedVolume,
            BigDecimal amountUsdt,
            BigDecimal dailyCapUsdt,
            Long commissionEventId,
            boolean replayed) { }
}
