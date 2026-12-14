package ffdd.opsconsole.finance.cregis;

import ffdd.opsconsole.finance.cregis.CregisDepositService.ReviewAction;
import ffdd.opsconsole.finance.mapper.CregisDepositMapper;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CregisDepositReviewService {
    private static final String ALLOCATION_ANCHOR_MISMATCH = "CREGIS_ALLOCATION_ANCHOR_MISMATCH";

    private final CregisProperties config;
    private final CregisDepositMapper db;
    private final CregisDepositService deposits;
    private final AuditLogService audit;
    private final PlatformTransactionManager txManager;
    private final CregisExceptionAdminGuard administrators;
    private final AuditObjectLockMapper locks;

    public CregisDepositReviewService(CregisProperties config, CregisDepositMapper db,
            CregisDepositService deposits, AuditLogService audit, PlatformTransactionManager txManager) {
        this(config, db, deposits, audit, txManager, null, null);
    }

    @Autowired
    public CregisDepositReviewService(CregisProperties config, CregisDepositMapper db, CregisDepositService deposits,
            AuditLogService audit, PlatformTransactionManager txManager, CregisExceptionAdminGuard administrators,
            AuditObjectLockMapper locks) {
        this.config = config;
        this.db = db;
        this.deposits = deposits;
        this.audit = audit;
        this.txManager = txManager;
        this.administrators = administrators;
        this.locks = locks;
    }

    public List<Map<String, Object>> cases() {
        return config.getMode() == CregisProperties.Mode.PROVIDER
                ? db.reviewCases(config.getProjectId(), 0) : List.of();
    }

    public List<Map<String, Object>> casesBefore(long beforeId) {
        if (beforeId <= 0) throw new BizException(400, "CREGIS_REVIEW_CURSOR_INVALID");
        return config.getMode() == CregisProperties.Mode.PROVIDER
                ? db.reviewCases(config.getProjectId(), beforeId) : List.of();
    }

    /** No money moves. The observation lock serializes close with both a repeat and a late callback. */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> closeDustObservation(long adminId, long observationId, String reason) {
        requireAdmin(adminId);
        if (config.getMode() != CregisProperties.Mode.PROVIDER)
            throw new BizException(409, "CREGIS_PROVIDER_DISABLED");
        if (observationId <= 0) throw new BizException(400, "CREGIS_DUST_OBSERVATION_INVALID");
        if (reason == null || reason.strip().length() < 8 || reason.strip().length() > 255)
            throw new BizException(400, "CREGIS_DUST_REASON_REQUIRED");
        var row = db.lockDustObservation(config.getProjectId(), observationId);
        if (row == null) throw new BizException(404, "CREGIS_DUST_OBSERVATION_MISSING");
        Map<String, Object> result = Map.of("observationId", Long.toString(observationId),
                "status", "DUST_CLOSED", "lastError", "DUST_NOT_CREDITED");
        if ("DUST_CLOSED".equals(row.get("status"))) return result;
        if (!"DUST_HOLD".equals(row.get("status")) || row.get("userId") == null
                || db.closeDustObservation(config.getProjectId(), observationId) != 1)
            throw new BizException(409, "CREGIS_DUST_OBSERVATION_CHANGED");
        var detail = new java.util.LinkedHashMap<>(row);
        detail.put("reason", reason.strip());
        detail.put("decision", "DUST_NOT_CREDITED");
        audit.recordRequired(AuditLogWriteRequest.builder().action("CREGIS_DUST_CLOSED")
                .resourceType("CREGIS_CHAIN_OBSERVATION").resourceId(Long.toString(observationId))
                .userId(Long.valueOf(row.get("userId").toString())).actorType("ADMIN").actorId(adminId)
                .actorUsername(AdminActorResolver.resolve("admin:" + adminId))
                .riskLevel("HIGH").result("SUCCESS").detail(detail).build());
        return result;
    }

    public Map<String, Object> preview(long cid) {
        return preview(null,cid);
    }

    public Map<String, Object> preview(CregisNetwork network,long cid) {
        return preview(network, cid, false);
    }

    public Map<String, Object> preview(CregisNetwork network, long cid, boolean lowAmount) {
        ReviewAction action = action(network, lowAmount);
        if (cid <= 0 || config.getMode() != CregisProperties.Mode.PROVIDER)
            throw new BizException(400, "CREGIS_REVIEW_REQUEST_INVALID");
        Long eventId = reviewEventId(network,cid);
        if (eventId == null) throw new BizException(404, "CREGIS_REVIEW_EVENT_MISSING");
        return preflight(eventId, action, true).summary(action);
    }

    public Map<String, Object> lowAmountTarget(long cid) {
        if (cid <= 0 || config.getMode() != CregisProperties.Mode.PROVIDER) return Map.of();
        var row = db.lowAmountTarget(config.getProjectId(), cid);
        return row == null ? Map.of() : row;
    }

    public Map<String, Object> previewObservation(long observationId) {
        var proof = observedProof(observationId);
        var result = new java.util.HashMap<>(proof.summary(ReviewAction.CREDIT_REVIEW_HOLD));
        result.remove("eventId");
        result.put("observationId", Long.toString(observationId));
        result.put("grossAmount", proof.amount().stripTrailingZeros().toPlainString());
        result.put("feeAmount", proof.feeAmount().stripTrailingZeros().toPlainString());
        result.put("proposedNetAmount", proof.amount().subtract(proof.feeAmount()).stripTrailingZeros().toPlainString());
        result.put("evidenceHash", proof.evidenceHash(ReviewAction.CREDIT_REVIEW_HOLD, -observationId));
        return result;
    }

    public CregisNetwork proposalNetwork(CregisNetwork requested,long cid) {
        if (requested != null) return requested;
        if (cid > 0 && config.getMode() == CregisProperties.Mode.PROVIDER
                && db.eventId(CregisNetwork.ERC20, config.getProjectId(), cid) != null)
            return CregisNetwork.ERC20;
        return CregisNetwork.BEP20;
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String, Object> propose(long adminId, long cid, String reason, String evidenceHash) {
        return propose(adminId,null,cid,reason,evidenceHash);
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String, Object> propose(long adminId,CregisNetwork network,long cid,String reason,String evidenceHash) {
        return propose(adminId, network, cid, reason, evidenceHash, false);
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String, Object> propose(long adminId, CregisNetwork network, long cid, String reason,
                                       String evidenceHash, boolean lowAmount) {
        return propose(adminId, network, cid, reason, evidenceHash, lowAmount, null);
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String, Object> propose(long adminId, CregisNetwork network, long cid, String reason,
                                       String evidenceHash, boolean lowAmount, Long observationId) {
        ReviewAction requestedAction = action(network, lowAmount);
        requireAdmin(adminId);
        if (lowAmount) administrators.require(true);
        requireReason(reason);
        if (cid <= 0 || evidenceHash == null || !evidenceHash.matches("(?i)[0-9a-f]{64}"))
            throw new BizException(400, "CREGIS_REVIEW_EVIDENCE_INVALID");
        if (config.getMode() != CregisProperties.Mode.PROVIDER)
            throw new BizException(503, "CREGIS_PROVIDER_DISABLED");
        if (observationId != null && (network != CregisNetwork.BEP20 || lowAmount))
            throw new BizException(400, "CREGIS_REVIEW_REQUEST_INVALID");
        Long existingEventId = observationId == null ? reviewEventId(network,cid) : null;
        if (observationId == null && existingEventId == null) throw new BizException(409, "CREGIS_REVIEW_EVIDENCE_CHANGED");
        ReviewAction action = observationId != null || (!lowAmount && db.hasObservedReview(config.getProjectId(), existingEventId))
                ? ReviewAction.CREDIT_OBSERVED_DEPOSIT : requestedAction;
        var proof = observationId == null ? preflight(existingEventId, action, false) : observedProof(observationId);
        long evidenceId = observationId == null ? existingEventId : -observationId;
        if (cid != proof.cid() || !evidenceHash.equalsIgnoreCase(proof.evidenceHash(action, evidenceId)))
            throw new BizException(409, "CREGIS_REVIEW_EVIDENCE_CHANGED");
        return new TransactionTemplate(txManager).execute(ignored -> {
                lockGate();
                if (action == ReviewAction.CREDIT_OBSERVED_DEPOSIT) requireUnlocked(cid, proof.userId());
                long eventId = observationId == null ? existingEventId : deposits.stageObservedDepositForReview(observationId, proof);
                List<Map<String, Object>> events = db.lockReviewEvent(eventId);
                if (events.size() != 1 || !action.accepts(events.get(0)))
                    throw new BizException(409, "CREGIS_REVIEW_EVENT_CHANGED");
                if (db.pendingReviewCaseCount(config.getProjectId(), eventId) != 0)
                    throw new BizException(409, "CREGIS_REVIEW_CASE_EXISTS");
                var event = events.get(0);
                if (action.reservesAtProposal(event)) {
                    requireUnlocked(cid, proof.userId());
                    if (!Long.valueOf(proof.userId()).equals(db.lockActiveUser(proof.userId())))
                        throw new BizException(409, "CREGIS_DEPOSIT_USER_FROZEN");
                    if ("WALLET_MISSING".equals(event.get("holdReason")) && db.lockWallet(proof.userId()) == null)
                        throw new BizException(409, "CREGIS_WALLET_MISSING");
                    deposits.reserveHeldReview(event);
                }
                String caseEvidenceHash = proof.evidenceHash(action, eventId);
                if (db.createReviewCase(config.getProjectId(), eventId, action.name(), reason.trim(),
                        caseEvidenceHash, adminId) != 1)
                    throw new IllegalStateException("CREGIS_REVIEW_CASE_INSERT_FAILED");
                Long caseId = db.lastInsertId();
                if (caseId == null) throw new IllegalStateException("CREGIS_REVIEW_CASE_MISSING");
                Map<String, Object> detail = new java.util.HashMap<>(Map.of(
                        "cid", cid, "action", action.name(), "evidenceHash", caseEvidenceHash));
                if (observationId != null) detail.put("observationId", observationId);
                audit.recordRequired(entry("CREGIS_REVIEW_PROPOSED", caseId, adminId, detail, "SUCCESS"));
                return Map.of("caseId", caseId, "status", "MAKER_DONE", "version", 0);
        });
    }

    private CregisDepositService.ReviewProof observedProof(long observationId) {
        if (observationId <= 0) throw new BizException(400, "CREGIS_REVIEW_REQUEST_INVALID");
        if (config.getMode() != CregisProperties.Mode.PROVIDER)
            throw new BizException(503, "CREGIS_PROVIDER_DISABLED");
        try {
            return deposits.preflightObservedDeposit(observationId);
        } catch (IllegalStateException failure) {
            String reason = failure.getMessage();
            if ("CREGIS_BSC_PROOF_INVALID".equals(reason))
                throw new BizException(409, "CREGIS_REVIEW_CHAIN_MISMATCH");
            if (List.of("CREGIS_REVIEW_PROVIDER_MISMATCH", "CREGIS_REVIEW_CHAIN_MISMATCH",
                    "CREGIS_REVIEW_OWNER_MISMATCH", "CREGIS_REVIEW_CHAIN_NOT_FINAL",
                    ALLOCATION_ANCHOR_MISMATCH).contains(String.valueOf(reason)))
                throw new BizException(409, reason);
            throw new BizException(503, "CREGIS_REVIEW_PREFLIGHT_UNAVAILABLE");
        } catch (CregisGatewayException failure) {
            throw new BizException(503, "CREGIS_REVIEW_PREFLIGHT_UNAVAILABLE");
        }
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String, Object> check(long adminId, long caseId, long expectedVersion,
                                      String decision, String reason) {
        requireAdmin(adminId);
        requireReason(reason);
        if (caseId <= 0 || expectedVersion < 0
                || !("APPROVE".equals(decision) || "REJECT".equals(decision)))
            throw new BizException(400, "CREGIS_REVIEW_REQUEST_INVALID");
        CregisDepositService.ReviewProof proof = null;
        if ("APPROVE".equals(decision)) {
            Map<String, Object> snapshot = db.reviewCaseSnapshot(caseId);
            if (snapshot == null || ((Number) snapshot.get("projectId")).longValue() != config.getProjectId()
                    || !"MAKER_DONE".equals(snapshot.get("status"))
                    || ((Number) snapshot.get("version")).longValue() != expectedVersion)
                throw new BizException(409, "CREGIS_REVIEW_VERSION_CHANGED");
            if (((Number) snapshot.get("makerId")).longValue() == adminId)
                throw new BizException(403, "CREGIS_REVIEW_DIFFERENT_CHECKER_REQUIRED");
            ReviewAction action = ReviewAction.valueOf((String) snapshot.get("action"));
            if (action == ReviewAction.CREDIT_DUST_HOLD) {
                administrators.require(true);
            }
            proof = preflight(((Number) snapshot.get("eventId")).longValue(), action, false);
            if (!proof.evidenceHash(action).equalsIgnoreCase(String.valueOf(snapshot.get("evidenceHash"))))
                throw new BizException(409, "CREGIS_REVIEW_EVIDENCE_CHANGED");
        }
        CregisDepositService.ReviewProof checkedProof = proof;
        try {
            return new TransactionTemplate(txManager).execute(ignored -> {
            lockGate();
            Map<String, Object> row = db.lockReviewCase(caseId);
            if (row == null || ((Number) row.get("projectId")).longValue() != config.getProjectId()
                    || !"MAKER_DONE".equals(row.get("status"))
                    || ((Number) row.get("version")).longValue() != expectedVersion)
                throw new BizException(409, "CREGIS_REVIEW_VERSION_CHANGED");
            if (((Number) row.get("makerId")).longValue() == adminId)
                throw new BizException(403, "CREGIS_REVIEW_DIFFERENT_CHECKER_REQUIRED");
            ReviewAction action = ReviewAction.valueOf((String) row.get("action"));
            boolean approve = "APPROVE".equals(decision);
            if (action == ReviewAction.CREDIT_DUST_HOLD && !approve) administrators.require(true);
            if (approve && !checkedProof.evidenceHash(action).equalsIgnoreCase(String.valueOf(row.get("evidenceHash"))))
                throw new BizException(409, "CREGIS_REVIEW_EVIDENCE_CHANGED");
            long eventId = ((Number) row.get("eventId")).longValue();
            List<Map<String, Object>> events = db.lockReviewEvent(eventId);
            if (events.size() != 1 || (approve && !action.accepts(events.get(0))))
                throw new BizException(409, "CREGIS_REVIEW_EVENT_CHANGED");
            Map<String, Object> event = events.get(0);
            if (approve) {
                if (checkedProof.eventId() != eventId)
                    throw new BizException(409, "CREGIS_REVIEW_EVENT_CHANGED");
                long cid = ((Number) event.get("cid")).longValue();
                if (action == ReviewAction.CREDIT_OBSERVED_DEPOSIT || action.reservesAtProposal(event))
                    requireUnlocked(cid, checkedProof.userId());
                if (action == ReviewAction.CREDIT_DUST_HOLD) {
                    administrators.requireFinanceMaker(((Number) row.get("makerId")).longValue());
                    deposits.creditReviewedHold(cid, checkedProof, action);
                } else deposits.creditReviewedHold(cid, checkedProof);
            } else if (action.reservesAtProposal(event)) {
                deposits.releaseHeldReview(event);
            }
            String status = approve ? "RESOLVED" : "REJECTED";
            if (db.checkReviewCase(caseId, adminId, status, expectedVersion) != 1)
                throw new BizException(409, "CREGIS_REVIEW_VERSION_CHANGED");
            audit.recordRequired(entry("CREGIS_REVIEW_" + decision, caseId, adminId,
                    Map.of("eventId", eventId, "action", action.name(), "reason", reason.trim(),
                            "evidenceHash", String.valueOf(row.get("evidenceHash"))), "SUCCESS"));
            if (approve) deposits.requireReviewProofFresh(checkedProof);
            return Map.of("caseId", caseId, "status", status, "version", expectedVersion + 1);
            });
        } catch (IllegalStateException failure) {
            // A gate update inside the rolled-back review transaction cannot remain effective.
            if (ALLOCATION_ANCHOR_MISMATCH.equals(failure.getMessage())) {
                db.blockAddressIntegrity(config.getProjectId(), ALLOCATION_ANCHOR_MISMATCH, "review=" + caseId);
                throw new BizException(409, ALLOCATION_ANCHOR_MISMATCH);
            }
            throw failure;
        }
    }

    public void auditRejected(long adminId, String action, String reason) {
        audit.recordRequiredInNewTransaction(entry("CREGIS_REVIEW_REJECTED", 0, adminId,
                Map.of("action", action, "reason", reason), "REJECTED"));
    }

    private void lockGate() {
        if (db.lockProvisionGate() == null)
            throw new BizException(503, "CREGIS_DEPOSIT_RISK_GATE_MISSING");
    }

    private static ReviewAction action(CregisNetwork network, boolean lowAmount) {
        if (lowAmount && network == null) throw new BizException(400, "CREGIS_REVIEW_REQUEST_INVALID");
        return lowAmount ? ReviewAction.CREDIT_DUST_HOLD : ReviewAction.CREDIT_REVIEW_HOLD;
    }

    private void requireUnlocked(long cid, long userId) {
        if (!A2ReplayContext.isReplaying() && (locks.countActiveByTarget("D", "deposit", "CR-" + cid) > 0
                || locks.countActiveByTarget("C", "user", Long.toString(userId)) > 0))
            throw new BizException(409, "OBJECT_LOCKED_BY_A2");
    }

    private CregisDepositService.ReviewProof preflight(long eventId, ReviewAction action, boolean preview) {
        try {
            return action == ReviewAction.CREDIT_DUST_HOLD ? deposits.preflightReviewedHold(eventId, action, preview)
                    : deposits.preflightReviewedHold(eventId);
        } catch (BizException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            String reason = failure.getMessage();
            if (ALLOCATION_ANCHOR_MISMATCH.equals(reason) || (reason != null && reason.startsWith("CREGIS_REVIEW_")
                    && (reason.endsWith("_MISMATCH") || reason.endsWith("_CHANGED"))))
                throw new BizException(409, reason);
            throw new BizException(503, "CREGIS_REVIEW_PREFLIGHT_UNAVAILABLE");
        }
    }

    private Long reviewEventId(CregisNetwork network,long cid) {
        long projectId=config.getProjectId();
        return network==null ? db.reviewEventIdByCid(projectId,cid) : db.eventId(network,projectId,cid);
    }

    private static AuditLogWriteRequest entry(String action, long caseId, long adminId,
                                              Map<String, Object> detail, String result) {
        return AuditLogWriteRequest.builder().action(action).resourceType("CREGIS_REVIEW_CASE")
                .resourceId(Long.toString(caseId)).actorType("ADMIN")
                .actorUsername(AdminActorResolver.resolve("admin:" + adminId))
                .result(result).riskLevel("CRITICAL").detail(detail).build();
    }

    private static void requireAdmin(long adminId) {
        if (adminId <= 0) throw new BizException(401, "ADMIN_AUTH_REQUIRED");
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.trim().length() < 10 || reason.trim().length() > 255)
            throw new BizException(400, "CREGIS_REVIEW_REASON_REQUIRED");
    }
}
