package ffdd.opsconsole.team.application;

import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.mapper.F5CommissionMapper;
import ffdd.opsconsole.treasury.facade.TreasuryLedgerPostingFacade;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class CommissionEventUnlockProcessor {
    private final F5CommissionMapper mapper;
    private final TeamCommissionRepository commissionRepository;
    private final EventOutboxService eventOutboxService;
    private final AuditLogService auditLogService;
    private final TreasuryLedgerPostingFacade ledgerPostingFacade;
    private final org.springframework.beans.factory.ObjectProvider<DirectReferralService> directReferrals;

    /** Reconcile before the due query so an overdue thaw can be paid in this round. */
    public void syncSponsorChanges() {
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        if (direct == null) return;
        long cursor = 0;
        while (true) {
            var changes = direct.sponsorChanges(cursor);
            for (var change : changes) {
                cursor = change.eventId();
                try {
                    direct.syncSponsor(change);
                } catch (RuntimeException failure) {
                    log.warn("F5 sponsor state sync failed: eventId={} err={}", cursor, failure.getMessage());
                }
            }
            if (changes.size() < 500) return;
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean unlock(Map<String, Object> row) {
        Long eventId = asLong(row.get("id"));
        Long userId = asLong(row.get("userId"));
        Long expectedVersion = asLong(row.get("version"));
        if (eventId == null || userId == null || expectedVersion == null || expectedVersion < 0) {
            return false;
        }
        var direct = directReferrals == null ? null : directReferrals.getIfAvailable();
        String group = direct == null ? null : direct.groupForEvent(eventId);
        if (group != null) return direct.releaseEvent(eventId);
        // A suspended user's ungrouped event keeps cooling instead of being released while the
        // pause is in force; it unlocks on the first run after the suspension is lifted.
        if (commissionRepository.countEventUserSuspended(eventId) > 0) {
            return false;
        }
        if (direct != null) direct.lockEventSource(eventId, true);
        if (direct != null && direct.legacySponsorBlockReason(eventId, "UNLOCKED", true) != null) return false;
        if (mapper.unlockCoolingEventCas(eventId, expectedVersion) != 1) {
            return false;
        }
        if (mapper.insertAutoUnlockOperation(eventId, expectedVersion) != 1) {
            throw new BizException(409, "F5_AUTO_UNLOCK_OPERATION_CONFLICT");
        }
        ledgerPostingFacade.releaseCommissionFunds(eventId);
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("F5_COMMISSION_AUTO_UNLOCKED")
                .resourceType("COMMISSION_EVENT")
                .resourceId(String.valueOf(eventId))
                .actorUsername("system")
                .riskLevel("HIGH")
                .detail(Map.of("eventId", eventId, "userId", userId,
                        "versionBefore", expectedVersion, "versionAfter", expectedVersion + 1,
                        "reason", "cooling period elapsed"))
                .build());
        eventOutboxService.publish(
                "COMMISSION",
                String.valueOf(eventId),
                "COMMISSION_UNLOCKED",
                Map.of("user_id", userId, "commission_event_id", eventId));
        return true;
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null) return null;
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

}
