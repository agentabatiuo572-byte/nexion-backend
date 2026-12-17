package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.growth.mapper.QuestCompletionFactMapper;
import ffdd.opsconsole.growth.mapper.QuestCompletionFactMapper.CompletionFact;
import ffdd.opsconsole.growth.mapper.QuestCompletionFactMapper.MissionDefinition;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.WeekFields;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Internal H3 fact boundary. There is intentionally no user-facing controller:
 * only trusted server producers can invoke this bean after proving the business fact.
 */
@Service
public class QuestCompletionFactConsumer {
    private final WeeklyQuestSnapshotService weeklySnapshots;

    private static final Set<String> TRUSTED_PRODUCERS = Set.of(
            "ORDER", "REFERRAL", "LEARNING", "DEVICE", "COMMISSION", "SYSTEM", "SHARE");

    private final QuestCompletionFactMapper mapper;
    private final AuditLogService auditLogService;
    private final EventOutboxService outboxService;
    private final AppGrowthWheelSandboxService sandboxService;
    private final Environment environment;

    /** Legacy direct construction; Spring uses the complete constructor below. */
    public QuestCompletionFactConsumer(
            QuestCompletionFactMapper mapper,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            AppGrowthWheelSandboxService sandboxService,
            Environment environment) {
        this(mapper, auditLogService, outboxService, sandboxService, environment, null);
    }

    @Autowired
    public QuestCompletionFactConsumer(
            QuestCompletionFactMapper mapper,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            AppGrowthWheelSandboxService sandboxService,
            Environment environment,
            WeeklyQuestSnapshotService weeklySnapshots) {
        this.mapper = mapper;
        this.auditLogService = auditLogService;
        this.outboxService = outboxService;
        this.sandboxService = sandboxService;
        this.environment = environment;
        this.weeklySnapshots = weeklySnapshots;
    }

    QuestCompletionFactConsumer(
            QuestCompletionFactMapper mapper,
            AuditLogService auditLogService,
            EventOutboxService outboxService,
            AppGrowthWheelSandboxService sandboxService) {
        this(mapper, auditLogService, outboxService, sandboxService, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public CompletionResult consume(QuestCompletionCommand command) {
        return consume(command, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public CompletionResult consumeLegacyDayOneReferral(QuestCompletionCommand command) {
        return consume(command, true);
    }

    private CompletionResult consume(QuestCompletionCommand command, boolean skipMissingCurrentInstance) {
        if (command == null) throw new BizException(422, "QUEST_COMPLETION_FACT_REQUIRED");
        String producer = reference(command.producer(), 32, "QUEST_COMPLETION_PRODUCER_INVALID")
                .toUpperCase(Locale.ROOT);
        if (!TRUSTED_PRODUCERS.contains(producer)) {
            throw new BizException(403, "QUEST_COMPLETION_PRODUCER_NOT_TRUSTED");
        }
        String eventId = reference(command.eventId(), 96, "QUEST_COMPLETION_EVENT_ID_INVALID");
        String questCode = reference(command.questCode(), 64, "QUEST_CODE_REQUIRED");
        if (sandboxService != null) {
            if (sandboxService.enabled()) {
                AppGrowthWheelSandboxService.QuestCompletionResult result =
                        sandboxService.completeQuest(command.userId(), questCode);
                return new CompletionResult(result.questCode(), result.status(), result.replay());
            }
            if (sandboxService.unknownProfile()) throw new BizException(503, "WHEEL_RUNTIME_PROFILE_UNSUPPORTED");
        }
        Long userId = command.userId();
        requireActiveUser(userId);
        boolean snapshotTarget = command.sourceMissionId() != null || StringUtils.hasText(command.instanceKey());
        if (snapshotTarget && (command.sourceMissionId() == null || command.sourceMissionId() <= 0
                || !StringUtils.hasText(command.instanceKey()) || command.occurredAt() == null)) {
            throw new BizException(422, "QUEST_SNAPSHOT_TARGET_INVALID");
        }
        String targetInstanceKey = snapshotTarget
                ? reference(command.instanceKey(), 64, "QUEST_SNAPSHOT_TARGET_INVALID")
                : null;
        boolean weeklyTarget = weeklySnapshots != null && weeklySnapshots.isWeekly(questCode);
        MissionDefinition mission = snapshotTarget
                ? targetInstanceKey.startsWith("WEEK:") && weeklySnapshots != null
                        ? weeklySnapshots.mission(userId, questCode, command.occurredAt(), targetInstanceKey)
                        : mapper.lockDayOneSnapshotMissionAt(userId, command.sourceMissionId(), questCode,
                                targetInstanceKey, command.occurredAt())
                : weeklyTarget
                        ? weeklySnapshots.mission(userId, questCode, command.occurredAt(), null)
                        : command.occurredAt() == null
                        ? mapper.lockMissionInstance(userId, questCode)
                        : mapper.lockMissionInstanceAt(userId, questCode, command.occurredAt());
        if (mission == null) {
            if (snapshotTarget) {
                throw new BizException(409, "QUEST_NOT_ELIGIBLE_FOR_SNAPSHOT_INSTANCE");
            }
            if (mapper.activeMissionCount(questCode) > 0) {
                if (skipMissingCurrentInstance) return new CompletionResult(questCode, "SKIPPED", false);
                throw new BizException(409, "QUEST_NOT_ELIGIBLE_FOR_CURRENT_INSTANCE");
            }
            throw new BizException(409, "QUEST_NOT_CONFIGURED");
        }
        if (snapshotTarget && !command.sourceMissionId().equals(mission.missionId())) {
            throw new BizException(409, "QUEST_NOT_ELIGIBLE_FOR_SNAPSHOT_INSTANCE");
        }
        validateEventInstance(userId, command.occurredAt(), mission);

        String currentStatus = mapper.lockUserMissionStatus(
                userId, mission.missionId(), mission.instanceKey());
        if (currentStatus != null && Set.of("COMPLETED", "CLAIMABLE", "CLAIMED")
                .contains(currentStatus.trim().toUpperCase(Locale.ROOT))) {
            if ("SHARE".equals(producer)
                    && mapper.lockFactForUserMission(producer, eventId, userId,
                            mission.missionId(), questCode, mission.instanceKey()) == null) {
                throw new BizException(429, "SHARE_EVENT_RATE_LIMITED");
            }
            return new CompletionResult(questCode, currentStatus.trim().toUpperCase(Locale.ROOT), true);
        }
        String payloadBasis = producer + "|" + eventId + "|" + userId + "|"
                + mission.missionId() + "|" + questCode;
        if (command.occurredAt() != null) payloadBasis += "|" + command.occurredAt();
        String payloadHash = sha256(payloadBasis);
        if (mapper.insertFact(producer, eventId, payloadHash, userId, mission.missionId(), questCode,
                mission.instanceKey()) == 0) {
            CompletionFact existing = mapper.lockFact(producer, eventId);
            if (existing == null || !payloadHash.equals(existing.payloadHash())) {
                throw new BizException(409, "QUEST_COMPLETION_FACT_CONFLICT");
            }
            if (!mission.instanceKey().equals(existing.instanceKey())) {
                throw new BizException(409, "QUEST_COMPLETION_STALE_INSTANCE_REPLAY");
            }
            return new CompletionResult(questCode, "COMPLETED", true);
        }
        currentStatus = mapper.lockUserMissionStatus(userId, mission.missionId(), mission.instanceKey());
        if (currentStatus != null && Set.of("COMPLETED", "CLAIMABLE", "CLAIMED")
                .contains(currentStatus.trim().toUpperCase(Locale.ROOT))) {
            return new CompletionResult(questCode, currentStatus.trim().toUpperCase(Locale.ROOT), true);
        }
        if (mapper.markMissionCompleted(userId, mission.missionId(), mission.instanceKey()) < 1) {
            throw new BizException(409, "QUEST_COMPLETION_STATE_CONFLICT");
        }

        Map<String, Object> detail = linked(
                "questId", questCode, "layer", mission.layer(),
                "producer", producer, "sourceEventId", eventId,
                "instanceKey", mission.instanceKey());
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("H3_QUEST_COMPLETED").resourceType("USER_MISSION")
                .resourceId(questCode).bizNo(producer + ":" + eventId)
                .userId(userId).actorId(userId).actorType("SYSTEM")
                .actorUsername("system:" + producer).result("SUCCESS").riskLevel("MEDIUM")
                .detail(detail).build());
        Map<String, Object> attribution = mapper.attribution(userId);
        if (attribution == null || attribution.get("accountAgeMonths") == null
                || !StringUtils.hasText(String.valueOf(attribution.get("cohort")))) {
            throw new BizException(409, "USER_EVENT_ATTRIBUTION_UNAVAILABLE");
        }
        outboxService.publishUserEvent(
                "MISSION", questCode, "quest.completed", userId,
                normalizePhase(attribution.get("phase")),
                Integer.parseInt(String.valueOf(attribution.get("accountAgeMonths"))),
                String.valueOf(attribution.get("cohort")), detail);
        return new CompletionResult(questCode, "COMPLETED", false);
    }

    void requireActiveUser(Long userId) {
        UserAuthEnvironment runtime = environment == null
                ? UserAuthEnvironment.PRODUCTION
                : UserAuthEnvironment.resolve(environment)
                        .orElseThrow(() -> new BizException(503, "USER_AUTH_ENVIRONMENT_UNSUPPORTED"));
        Long activeUser = userId == null || userId <= 0
                ? null
                : runtime == UserAuthEnvironment.SANDBOX
                        ? mapper.lockActiveSandboxUser(userId)
                        : mapper.lockActiveUser(userId);
        if (activeUser == null) throw new BizException(404, "USER_NOT_FOUND_OR_INACTIVE");
    }

    private String normalizePhase(Object raw) {
        String phase = raw == null ? "P1" : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (phase.matches("[1-6]")) phase = "P" + phase;
        return phase.matches("P[1-6]") ? phase : "P1";
    }

    private void validateEventInstance(Long userId, LocalDateTime occurredAt, MissionDefinition mission) {
        if (occurredAt == null || mission == null || mission.layer() == null
                || !mission.layer().toUpperCase(Locale.ROOT).startsWith("WEEKLY")) {
            return;
        }
        if (weeklySnapshots != null) {
            boolean valid = "weekly_t2_nex_swap".equals(mission.questCode())
                    ? weeklySnapshots.publishedForExchange(userId, occurredAt, mission.instanceKey())
                    : weeklySnapshots.publishedFor(userId, occurredAt, mission.instanceKey());
            if (!valid) {
                throw new BizException(409, "QUEST_COMPLETION_STALE_INSTANCE_EVENT");
            }
            return;
        }
        String occurredInstance = VietnamBusinessPeriod.weekKey(occurredAt);
        if (!occurredInstance.equals(mission.instanceKey())) {
            throw new BizException(409, "QUEST_COMPLETION_STALE_INSTANCE_EVENT");
        }
    }

    private String reference(String value, int maxLength, String error) {
        if (!StringUtils.hasText(value) || value.length() > maxLength
                || !value.matches("^[A-Za-z0-9._:-]+$")) {
            throw new BizException(422, error);
        }
        return value.trim();
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    public record QuestCompletionCommand(
            String producer,
            String eventId,
            Long userId,
            String questCode,
            LocalDateTime occurredAt,
            Long sourceMissionId,
            String instanceKey) {
        public QuestCompletionCommand(
                String producer,
                String eventId,
                Long userId,
                String questCode,
                LocalDateTime occurredAt) {
            this(producer, eventId, userId, questCode, occurredAt, null, null);
        }
        public QuestCompletionCommand(String producer, String eventId, Long userId, String questCode) {
            this(producer, eventId, userId, questCode, null, null, null);
        }
    }

    public record CompletionResult(String questCode, String status, boolean replay) {
    }
}
