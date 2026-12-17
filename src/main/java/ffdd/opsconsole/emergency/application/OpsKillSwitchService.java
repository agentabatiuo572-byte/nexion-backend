package ffdd.opsconsole.emergency.application;


import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.emergency.domain.KillSwitchState;
import ffdd.opsconsole.emergency.dto.AutoTriggerConfirmationRequest;
import ffdd.opsconsole.emergency.dto.EmergencyConfigUpdateRequest;
import ffdd.opsconsole.emergency.dto.EmergencyDisableRequest;
import ffdd.opsconsole.emergency.dto.KillSwitchToggleRequest;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade;
import ffdd.opsconsole.treasury.facade.TreasuryCoverageSnapshot;
import ffdd.opsconsole.treasury.facade.TreasuryEmergencySignalFacade;
import ffdd.opsconsole.treasury.facade.TreasuryEmergencySignalSnapshot;
import ffdd.opsconsole.treasury.application.TreasuryEmergencySignalFacadeAdapter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import ffdd.opsconsole.platform.application.A2ReplayContext;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

@ApplicationService
@RequiredArgsConstructor
public class OpsKillSwitchService {
    public static final String RESTORE_OPERATION = "j1_gate_resume";
    public static final String RESTORE_AUTHORITY = "emergency_j1_gate_resume";
    private static final ObjectMapper AUDIT_JSON_READER = new ObjectMapper();
    private static final List<String> NOTIFICATION_STOP_GATES = List.of("withdraw", "staking", "genesis", "exchange", "trial");
    private static final String GIFT_CODE = "gift_code";
    private static final Set<String> RETIRED_GATES = Set.of("premium", "nexv2", "nex-v2", "points");
    private static final Set<String> TRIGGER_BASES = Set.of("监管点名", "挤兑风险", "安全事件", "其他");
    private static final Set<String> AUTO_CONFIRM_DECISIONS = Set.of("keep_disabled", "recommend_restore");
    private static final String GROUP_KILL_SWITCH = "admin_killswitch";
    private static final String GROUP_EMERGENCY = "admin_emergency";
    private static final String GROUP_AUTORULE = "admin_emergency_autorule";
    private static final String TAMPER_ALERT_THRESHOLD_CONFIG_KEY = "emergency.tamper.alert.threshold";
    private static final DateTimeFormatter CHANGE_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private static final List<GateSeed> GATE_SEEDS = List.of(
            new GateSeed("withdraw", "提现开关", "提现申请、审核和链上转账", "控制所有提现", "出现资金风险时一键停止提现", true, true, "immediate", ""),
            new GateSeed("staking", "质押开关", "新增质押和高收益档位", "控制新增质押和以后要付的质押奖励", "恢复后，以后要付的质押奖励会增加", true, true, "delayed", ""),
            new GateSeed("genesis", "创世节点开关", "创世节点购买和转让市场", "控制节点购买、收益发放和交易", "恢复后，节点收益发放和交易会马上增加", true, true, "immediate", ""),
            new GateSeed("exchange", "兑换开关", "UVT 与 USDT 兑换", "控制兑换", "出现资金风险时一键停止兑换", true, true, "immediate", ""),
            new GateSeed("trial", "试用开关", "试用权益发放和续期", "控制试用权益（不直接付钱）", "不直接付钱，但会影响拉新", false, false, "none", ""),
            new GateSeed(GIFT_CODE, "礼品码开关", "礼品码领取", "暂停领取不影响审批、生成和试用设备到期收回", "恢复后，用户可领取仍有效的礼品码", true, true, "immediate", ""));
    private static final List<String> ACTIVE_GATES = GATE_SEEDS.stream().map(GateSeed::key).toList();

    private static final List<EmergencySlaSeed> EMERGENCY_SLA_SEEDS = List.of(
            new EmergencySlaSeed("autoConfirmMins", "自动关停补录时限", "R1/R2 自动关停后，值班人员要在这个时间内补填处理原因", "30", "分钟", "number", true),
            new EmergencySlaSeed("recoverGate", "恢复业务的备付金门槛", "备付金覆盖率达到这条线，才允许恢复会往外付钱的业务", "", "%", "number", false));

    private static final List<AutoRuleSeed> AUTO_RULE_SEEDS = List.of(
            new AutoRuleSeed("withdrawSurge", "提现激增 / 挤兑", "资金安全 · R1", "surge",
                    List.of("24 小时提现申请额 ÷ 真实储备 ≥ ", "40%", "（挤兑红线）→ 自动暂停 ", "提现", ""),
                    "触发阈值", "40", "number", "%", "automatic", false, "与「风险提醒」的挤兑红线相同", "这个阈值在「风险提醒」设置（默认 40%），这里只引用"),
            new AutoRuleSeed("maturityGap", "对账缺口", "资金安全 · R2", "gap",
                    List.of("钱包余额与最新账本余额相差 > ", "50,000 USDT", " → 自动暂停 ", "兑换", "（不会自动恢复，需人工操作）"),
                    "触发阈值", "50000", "number", "USDT", "automatic", true, "", ""),
            new AutoRuleSeed("tamperCluster", "篡改告警激增", "风控 · R3", "shield",
                    List.of("单账户拦截次数达到 ", "告警阈值", " → ", "纳入告警监控，由人工判断是否停用", "（不以全平台环比触发）"),
                    "触发阈值", "10", "number", "次 / 24 小时", "advisory", false, "与「篡改防御监控」的告警阈值相同", "这个阈值在「篡改防御监控」页面顶部调整"),
            new AutoRuleSeed("regulatoryDirective", "监管指令", "合规 · R4", "clock",
                    List.of("监管点名或法务事件（必须填写原因）→ ", "由有权限的管理员手动紧急停用", "（系统不自动判断）", "", ""),
                    "触发方式", "人工 · 紧急停用", "text", "", "manual", false, "", ""));

    private final EmergencyControlRepository emergencyRepository;
    private final TreasuryCoverageFacade coverageFacade;
    private final TreasuryEmergencySignalFacade emergencySignalFacade;
    private final AuditLogService auditLogService;
    private final EventOutboxService outboxService;
    private final AdminIdempotencyService idempotencyService;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    @Transactional
    public ApiResult<Map<String, Object>> matrix() {
        ensureSeedData();
        return matrix(coverageFacade.snapshot());
    }

    private Function<String, Optional<String>> gateSettings() {
        List<String> keys = new ArrayList<>();
        for (String gate : ACTIVE_GATES) {
            keys.add(configKey(gate));
            if (!GIFT_CODE.equals(gate)) keys.add(legacyConfigKey(gate));
            keys.add(lastChangeConfigKey(gate));
            keys.add(emergencyFlagConfigKey(gate));
            for (String field : List.of("pending", "dueAt", "incidentId", "ruleId", "signalValue", "threshold", "triggeredAt")) {
                keys.add(autoConfirmationKey(gate, field));
            }
        }
        Map<String, String> values = emergencyRepository.settingValues(keys);
        return key -> Optional.ofNullable(values.get(key));
    }

    public ApiResult<Map<String, Object>> alerts() {
        var settings = gateSettings();
        List<Map<String, Object>> gates = activeGateKeys(settings).stream().map(key -> {
            Map<String, Object> gate = gateView(key, settings);
            return Map.<String, Object>of(
                    "key", gate.get("key"),
                    "name", gate.get("name"),
                    "enabled", gate.get("enabled"),
                    "emergency", gate.get("emergency"),
                    "lastChange", gate.get("lastChange"));
        }).toList();
        List<Map<String, Object>> confirmations = autoConfirmationRows(LocalDateTime.now(), settings).stream()
                .map(row -> Map.<String, Object>of(
                        "key", row.get("key"),
                        "name", row.get("name"),
                        "overdue", row.get("overdue")))
                .toList();
        return ApiResult.ok(new LinkedHashMap<>(Map.of(
                "activeGateCount", gates.size(),
                "activeGates", gates,
                "autoConfirmations", confirmations,
                "generatedAt", LocalDateTime.now().toString())));
    }

    private ApiResult<Map<String, Object>> matrix(TreasuryCoverageSnapshot coverage) {
        var settings = gateSettings();
        List<Map<String, Object>> gates = activeGateKeys(settings).stream()
                .map(key -> gateView(key, settings)).toList();
        long live = gates.stream().filter(gate -> Boolean.TRUE.equals(gate.get("enabled"))).count();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", "J1");
        response.put("activeGateCount", gates.size());
        response.put("activeGates", gates);
        response.put("retiredGates", retiredGates());
        Map<String, Object> coverageView = new LinkedHashMap<>();
        coverageView.put("coverageRatio", coverage.coverageRatio());
        coverageView.put("redlinePct", coverage.redlinePct());
        coverageView.put("yellowLinePct", coverage.healthyPct());
        coverageView.put("valuationReliable", coverage.reliable());
        // The existing PC parser requires the display comparison to match this legacy field.
        coverageView.put("recoveryAllowed", coverage.coverageRatio().compareTo(coverage.redlinePct()) >= 0);
        coverageView.put("recoveryAllowedByServer", coverageAllowsRecovery(coverage));
        response.put("coverage", coverageView);
        response.put("stats", Map.of(
                "liveGateCount", live,
                "killedGateCount", gates.size() - live,
                "emergencyGateCount", gates.stream().filter(gate -> Boolean.TRUE.equals(gate.get("emergency"))).count(),
                "coverageBlockedCount", auditLogService.countByActionAndResourceType(
                        "J1_COVERAGE_RESTORE_BLOCKED", "KILL_SWITCH")));
        response.put("emergencySla", emergencySlaRows(coverage));
        response.put("autoRules", autoRuleRows());
        response.put("autoConfirmations", autoConfirmationRows(LocalDateTime.now(), settings));
        response.put("executionModel", "immediate kill; restore only after A2 approval");
        response.put("sources", List.of("nx_emergency_control_setting:killswitch.*", "nx_emergency_control_setting:ops.J.emergency.*", "nx_emergency_control_setting:emergency.autorule.*", "B1 treasury coverage facade"));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> toggle(String key, String idempotencyKey, KillSwitchToggleRequest request) {
        return toggle(key, idempotencyKey, request, null);
    }

    public static boolean isRestoreCommand(AuditReplayCommand command) {
        return command != null && "J".equals(command.domain()) && RESTORE_OPERATION.equals(command.op());
    }

    public static AuditLockTarget restoreTarget(AuditReplayCommand command) {
        if (!isRestoreCommand(command) || command.params() == null
                || !(command.params().get("gateKey") instanceof String key) || !ACTIVE_GATES.contains(key)) return null;
        return new AuditLockTarget("J", "kill_switch", key);
    }

    public static boolean requiresRestoreCoverage(AuditLockTarget target) {
        return GATE_SEEDS.stream().anyMatch(seed -> seed.key().equals(target.id()) && seed.coveragePrecheckRequired());
    }

    public ApiResult<AuditReplayCommand> prepareRestoreProposal(AuditReplayCommand command) {
        AuditLockTarget target = restoreTarget(command);
        if (target == null || !command.params().keySet().equals(Set.of("gateKey")) || !gateRegistered(target.id())) {
            return ApiResult.fail(422, "J1_RESTORE_TARGET_INVALID");
        }
        String key = target.id();
        if (gateEnabled(key)) return ApiResult.fail(409, "KILL_SWITCH_STATE_UNCHANGED");
        if (autoConfirmationPending(key)) return ApiResult.fail(409, "AUTO_CONFIRMATION_REQUIRED");
        if (requiresRestoreCoverage(target) && !coverageAllowsRecovery(coverageFacade.snapshot())) {
            return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(), "COVERAGE_BELOW_REDLINE");
        }
        // The current change marker already carries the unique J4 ownership token when J4 killed this gate.
        return ApiResult.ok(new AuditReplayCommand("J", RESTORE_OPERATION,
                Map.of("gateKey", key, "expectedLastChange", activeValue(lastChangeConfigKey(key)).orElse(""))));
    }

    @Transactional
    public ApiResult<Map<String, Object>> restoreApproved(AuditReplayCommand command, String idempotencyKey,
                                                          String reason, String operator) {
        AuditLockTarget target = restoreTarget(command);
        if (target == null || !(command.params().get("expectedLastChange") instanceof String expectedLastChange)
                || !gateRegistered(target.id())) {
            return ApiResult.fail(409, "J1_RESTORE_TARGET_INVALID");
        }
        return toggle(target.id(), idempotencyKey, new KillSwitchToggleRequest("enabled", reason, operator), expectedLastChange);
    }

    private ApiResult<Map<String, Object>> toggle(String key, String idempotencyKey, KillSwitchToggleRequest request,
                                                   String expectedLastChange) {
        boolean enable = request != null && parseEnabled(request.enabled());
        if (enable && (expectedLastChange == null || !A2ReplayContext.isReplaying() || A2ReplayContext.operationId() == null)) {
            return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        }
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedKey = normalizeGate(key);
        if (isRetired(normalizedKey)) {
            return retiredFeature();
        }
        if (!enable && !StringUtils.hasText(request.triggerBasis())) {
            return validationFailed("TRIGGER_BASIS_REQUIRED");
        }
        if (!enable && !validTriggerBasis(request.triggerBasis())) {
            return validationFailed("TRIGGER_BASIS_INVALID");
        }
        if (!enable && requiresDispositionPlan(normalizedKey) && !StringUtils.hasText(request.dispositionPlan())) {
            return validationFailed("DISPOSITION_PLAN_REQUIRED");
        }
        String operator = authenticatedOperator(request.operator());
        return idempotentTargets(
                enable ? "J1_RESTORE:" + A2ReplayContext.operationId() : "J1_TOGGLE:" + normalizedKey,
                idempotencyKey,
                requestHash(normalizedKey, String.valueOf(enable), request.reason(), operator,
                        request.triggerBasis(), request.dispositionPlan()),
                List.of(new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target("TOGGLE", "J1", "kill_switch", normalizedKey)),
                () -> {
                    if (enable && !expectedLastChange.equals(activeValue(lastChangeConfigKey(normalizedKey)).orElse(""))) {
                        return ApiResult.fail(409, "J1_RESTORE_STALE");
                    }
                    return toggleOnce(normalizedKey, enable, idempotencyKey, request, operator);
                });
    }

    private ApiResult<Map<String, Object>> toggleOnce(
            String normalizedKey,
            boolean enable,
            String idempotencyKey,
            KillSwitchToggleRequest request,
            String operator) {
        boolean before = gateEnabled(normalizedKey);
        GateSeed seed = gateSeed(normalizedKey);
        if (autoConfirmationPending(normalizedKey)) {
            auditRejected("J1_KILLSWITCH_TOGGLE_BLOCKED", normalizedKey, operator, Map.of(
                    "before", before,
                    "requested", enable,
                    "reason", request.reason().trim(),
                    "rejection", "AUTO_CONFIRMATION_REQUIRED",
                    "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "AUTO_CONFIRMATION_REQUIRED");
        }
        if (before == enable) {
            auditRejected("J1_KILLSWITCH_TOGGLE_BLOCKED", normalizedKey, operator, Map.of(
                    "before", before,
                    "requested", enable,
                    "reason", request.reason().trim(),
                    "rejection", "KILL_SWITCH_STATE_UNCHANGED",
                    "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "KILL_SWITCH_STATE_UNCHANGED");
        }
        TreasuryCoverageSnapshot restoreCoverage = null;
        if (enable && !before && seed.coveragePrecheckRequired()) {
            restoreCoverage = coverageFacade.snapshot();
            if (!coverageAllowsRecovery(restoreCoverage)) {
                auditCoverageBlocked(normalizedKey, request, operator, idempotencyKey, restoreCoverage);
                return coverageRedline();
            }
        }
        boolean changed = enable
                ? emergencyRepository.restoreKillSwitchIfNoPending(
                        configKey(normalizedKey), autoConfirmationKey(normalizedKey, "pending"), operator)
                : emergencyRepository.disableKillSwitchIfEnabled(
                        configKey(normalizedKey), legacyConfigKey(normalizedKey), operator);
        if (!changed) {
            String rejection = autoConfirmationPending(normalizedKey)
                    ? "AUTO_CONFIRMATION_REQUIRED"
                    : gateEnabled(normalizedKey) == enable
                            ? "KILL_SWITCH_STATE_UNCHANGED"
                            : enable ? "KILL_SWITCH_RECOVERY_CONFLICT" : "KILL_SWITCH_DISABLE_CONFLICT";
            auditRejected("J1_KILLSWITCH_TOGGLE_BLOCKED", normalizedKey, operator, Map.of(
                    "before", before,
                    "requested", enable,
                    "reason", request.reason().trim(),
                    "rejection", rejection,
                    "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), rejection);
        }
        writeEmergencyFlag(normalizedKey, false, operator);
        writeLastChange(normalizedKey, operator, "人工切换");
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("switchKey", normalizedKey);
        auditDetail.put("before", before);
        auditDetail.put("after", enable);
        auditDetail.put("reason", request.reason().trim());
        auditDetail.put("triggerBasis", StringUtils.hasText(request.triggerBasis()) ? request.triggerBasis().trim() : "恢复");
        if (StringUtils.hasText(request.dispositionPlan())) {
            auditDetail.put("dispositionPlan", request.dispositionPlan().trim());
        }
        if (restoreCoverage != null) {
            auditDetail.put("coverageRatio", restoreCoverage.coverageRatio());
            auditDetail.put("redlinePct", restoreCoverage.redlinePct());
        }
        auditDetail.put("idempotencyKey", idempotencyKey.trim());
        auditDetail.put("trigger", "manual");
        auditDetail.put("broadcast", true);
        auditDetail.put("broadcastEventId", broadcastGateChange(
                normalizedKey, before, enable, "manual", operator, request.reason().trim()));
        audit("J1_KILLSWITCH_TOGGLED", normalizedKey, operator, auditDetail);
        Map<String, Object> response = (restoreCoverage == null ? matrix() : matrix(restoreCoverage)).getData();
        response.put("updated", Map.of("key", normalizedKey, "before", before, "after", enable));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> emergencyDisable(String idempotencyKey, EmergencyDisableRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        if (request.keys() == null || request.keys().isEmpty()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "KILL_SWITCH_KEYS_REQUIRED");
        }
        List<String> keys = request.keys().stream()
                .map(this::normalizeGate)
                .distinct()
                .toList();
        if (!StringUtils.hasText(request.triggerBasis())) {
            return validationFailed("TRIGGER_BASIS_REQUIRED");
        }
        if (!validTriggerBasis(request.triggerBasis())) {
            return validationFailed("TRIGGER_BASIS_INVALID");
        }
        if (!StringUtils.hasText(request.regulatoryContext())) {
            return validationFailed("REGULATORY_CONTEXT_REQUIRED");
        }
        if (keys.stream().anyMatch(this::requiresDispositionPlan)
                && !StringUtils.hasText(request.dispositionPlan())) {
            return validationFailed("DISPOSITION_PLAN_REQUIRED");
        }
        for (String key : keys) {
            if (isRetired(key)) {
                return retiredFeature();
            }
        }
        String operator = authenticatedOperator(request.operator());
        return idempotentTargets(
                "J1_BATCH_DISABLE",
                idempotencyKey,
                requestHash(String.join(",", keys), request.reason(), operator, request.triggerBasis(),
                        request.regulatoryContext(), request.dispositionPlan()),
                keys.stream().map(key -> new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                        "TOGGLE", "J1", "kill_switch", key)).toList(),
                () -> emergencyDisableOnce(keys, idempotencyKey, request, operator));
    }

    private ApiResult<Map<String, Object>> emergencyDisableOnce(
            List<String> keys,
            String idempotencyKey,
            EmergencyDisableRequest request,
            String operator) {
        List<String> conflicts = keys.stream()
                .filter(key -> !gateEnabled(key) || autoConfirmationPending(key))
                .toList();
        if (!conflicts.isEmpty()) {
            auditRejected("J1_EMERGENCY_KILLSWITCH_BLOCKED", "batch", operator, Map.of(
                    "requestedKeys", keys,
                    "conflictKeys", conflicts,
                    "reason", request.reason().trim(),
                    "rejection", "KILL_SWITCH_BATCH_CONFLICT",
                    "idempotencyKey", idempotencyKey.trim()));
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "KILL_SWITCH_BATCH_CONFLICT");
        }
        List<Map<String, Object>> changed = new ArrayList<>();
        for (String key : keys) {
            boolean before = gateEnabled(key);
            if (!emergencyRepository.disableKillSwitchIfEnabled(
                    configKey(key), legacyConfigKey(key), operator)) {
                if (org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive()) {
                    org.springframework.transaction.interceptor.TransactionAspectSupport
                            .currentTransactionStatus().setRollbackOnly();
                }
                return ApiResult.fail(
                        OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        "KILL_SWITCH_BATCH_CONFLICT");
            }
            writeEmergencyFlag(key, true, operator);
            writeLastChange(key, operator, "批量应急关停");
            String broadcastEventId = broadcastGateChange(
                    key, before, false, "manual", operator, request.reason().trim());
            Map<String, Object> changedGate = new LinkedHashMap<>();
            changedGate.put("key", key);
            changedGate.put("before", before);
            changedGate.put("after", false);
            changedGate.put("broadcastEventId", broadcastEventId);
            changed.add(changedGate);

            Map<String, Object> gateAudit = new LinkedHashMap<>();
            gateAudit.put("switchKey", key);
            gateAudit.put("batchKeys", keys);
            gateAudit.put("before", before);
            gateAudit.put("after", false);
            gateAudit.put("reason", request.reason().trim());
            gateAudit.put("triggerBasis", request.triggerBasis().trim());
            gateAudit.put("regulatoryContext", request.regulatoryContext().trim());
            if (StringUtils.hasText(request.dispositionPlan())) {
                gateAudit.put("dispositionPlan", request.dispositionPlan().trim());
            }
            gateAudit.put("idempotencyKey", idempotencyKey.trim());
            gateAudit.put("trigger", "manual");
            gateAudit.put("operationMode", "batch");
            gateAudit.put("broadcast", true);
            gateAudit.put("broadcastEventId", broadcastEventId);
            audit("J1_EMERGENCY_KILLSWITCH_TRIGGERED", key, operator, gateAudit);
        }
        Map<String, Object> response = matrix().getData();
        response.put("updated", changed);
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> restoreFromLinkedDomain(
            String key,
            String operator,
            String reason,
            String sourceDomain) {
        String normalizedKey = normalizeGate(key);
        if (GIFT_CODE.equals(normalizedKey)) return ApiResult.fail(409, "A2_CONFIRMATION_REQUIRED");
        GateSeed seed = gateSeed(normalizedKey);
        if (autoConfirmationPending(normalizedKey)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "AUTO_CONFIRMATION_REQUIRED");
        }
        if (gateEnabled(normalizedKey)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "KILL_SWITCH_STATE_UNCHANGED");
        }
        TreasuryCoverageSnapshot coverage = coverageFacade.snapshot();
        if (seed.coveragePrecheckRequired() && !coverageAllowsRecovery(coverage)) {
            auditRejected("J1_COVERAGE_RESTORE_BLOCKED", normalizedKey, authenticatedOperator(operator), Map.of(
                    "switchKey", normalizedKey,
                    "coverageRatio", coverage.coverageRatio(),
                    "redlinePct", coverage.redlinePct(),
                    "valuationReliable", coverage.reliable(),
                    "redlineBreached", coverage.redlineBreached(),
                    "reason", reason == null ? "" : reason.trim(),
                    "sourceDomain", sourceDomain == null ? "" : sourceDomain,
                    "trigger", "linked-domain"));
            return coverageRedline();
        }
        String actor = authenticatedOperator(operator);
        if (!emergencyRepository.restoreKillSwitchIfNoPending(
                configKey(normalizedKey), autoConfirmationKey(normalizedKey, "pending"), actor)) {
            if (autoConfirmationPending(normalizedKey)) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "AUTO_CONFIRMATION_REQUIRED");
            }
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    gateEnabled(normalizedKey)
                            ? "KILL_SWITCH_STATE_UNCHANGED"
                            : "KILL_SWITCH_RECOVERY_CONFLICT");
        }
        writeEmergencyFlag(normalizedKey, false, actor);
        writeLastChange(normalizedKey, actor, "关联业务自动恢复");
        return matrix(coverage);
    }

    /**
     * Single write boundary for downstream surfaces that are projections of a J1 gate.
     * The caller owns its domain validation; J1 owns the authenticated actor, deduplication,
     * atomic gate transition and audit trail.
     */
    @Transactional
    public ApiResult<Map<String, Object>> changeFromLinkedDomain(
            String key,
            boolean enable,
            String operator,
            String reason,
            String sourceDomain,
            String idempotencyKey) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, reason);
        if (guard != null) {
            return guard;
        }
        String normalizedKey = normalizeGate(key);
        gateSeed(normalizedKey);
        String actor = authenticatedOperator(operator);
        String source = StringUtils.hasText(sourceDomain) ? sourceDomain.trim().toUpperCase(Locale.ROOT) : "LINKED";
        return idempotent(
                "J1_LINKED_GATE:" + source + ":" + normalizedKey,
                idempotencyKey,
                requestHash(normalizedKey, String.valueOf(enable), reason.trim(), actor, source),
                () -> changeFromLinkedDomainOnce(normalizedKey, enable, actor, reason.trim(), source, idempotencyKey));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ApiResult<Map<String, Object>> changeFromJ4Execution(
            String key,
            String operator,
            String reason,
            String executionId) {
        String normalizedExecutionId = normalizeConfigValue(executionId, "J4_EXECUTION_ID_REQUIRED");
        return changeFromLinkedDomain(
                key,
                false,
                operator,
                reason,
                "J4",
                "J4:" + normalizedExecutionId + ":" + normalizeGate(key));
    }

    @Transactional
    public ApiResult<Map<String, Object>> restoreFromJ4Execution(
            String key,
            String operator,
            String reason,
            String executionId,
            String expectedOwnershipToken) {
        String normalizedKey = normalizeGate(key);
        String actor = authenticatedOperator(operator);
        String normalizedExecutionId = normalizeConfigValue(executionId, "J4_EXECUTION_ID_REQUIRED");
        if (!StringUtils.hasText(expectedOwnershipToken)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "J4_GATE_OWNERSHIP_MISSING");
        }
        gateSeed(normalizedKey);
        String ownershipKey = lastChangeConfigKey(normalizedKey);
        String expectedToken = expectedOwnershipToken.trim();
        String claim = expectedToken + " · 回滚中 " + normalizedExecutionId;
        if (!emergencyRepository.compareAndSetSetting(
                ownershipKey, expectedToken, claim, actor)) {
            if (A2ReplayContext.isReplaying()
                    && expectedToken.equals(j4OwnershipToken(normalizedExecutionId, normalizedKey))) {
                String currentToken = emergencyRepository.settingValueForUpdate(ownershipKey).orElse("");
                if (!currentToken.equals(expectedToken)
                        && currentToken.matches(j4OwnershipToken("[A-Z0-9_-]+-[0-9A-F]{8}", normalizedKey))) {
                    throw new J4GateOwnershipRecheck();
                }
            }
            return ApiResult.fail(409, "J4_GATE_OWNERSHIP_LOST");
        }
        ApiResult<Map<String, Object>> restored = restoreFromLinkedDomain(normalizedKey, actor, reason, "J4");
        if (restored.getCode() != 0) {
            throw new BizException(restored.getCode(), restored.getMessage());
        }
        recordLinkedGateChange(
                normalizedKey,
                false,
                true,
                actor,
                reason,
                "J4",
                "J4_ROLLBACK:" + normalizedExecutionId + ":" + normalizedKey);
        writeLastChange(normalizedKey, actor, "应急处理回滚 " + normalizedExecutionId);
        return restored;
    }

    private ApiResult<Map<String, Object>> changeFromLinkedDomainOnce(
            String normalizedKey,
            boolean enable,
            String actor,
            String reason,
            String source,
            String idempotencyKey) {
        boolean before = gateEnabled(normalizedKey);
        if (autoConfirmationPending(normalizedKey)) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "AUTO_CONFIRMATION_REQUIRED");
        }
        if (before == enable) {
            return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(), "KILL_SWITCH_STATE_UNCHANGED");
        }
        if (enable) {
            ApiResult<Map<String, Object>> recovery = restoreFromLinkedDomain(
                    normalizedKey, actor, reason, source);
            if (recovery.getCode() != 0) {
                return recovery;
            }
        } else {
            if (!emergencyRepository.disableKillSwitchIfEnabled(
                    configKey(normalizedKey), legacyConfigKey(normalizedKey), actor)) {
                return ApiResult.fail(
                        OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        gateEnabled(normalizedKey)
                                ? "KILL_SWITCH_DISABLE_CONFLICT"
                                : "KILL_SWITCH_STATE_UNCHANGED");
            }
            writeEmergencyFlag(normalizedKey, true, actor);
            // The canonical ownership marker is written below for both directions.
        }
        String ownershipToken = "J4".equals(source) && idempotencyKey.startsWith("J4:")
                ? writeOwnershipToken(normalizedKey, actor, idempotencyKey)
                : writeLastChange(normalizedKey, actor, "下游联动 " + source + " " + idempotencyKey.trim());
        recordLinkedGateChange(
                normalizedKey, before, enable, actor, reason, source, idempotencyKey.trim());
        ApiResult<Map<String, Object>> response = matrix();
        response.getData().put("updated", Map.of(
                "key", normalizedKey,
                "before", before,
                "after", enable,
                "sourceDomain", source,
                "ownershipToken", ownershipToken));
        return response;
    }

    private void recordLinkedGateChange(
            String key,
            boolean before,
            boolean after,
            String actor,
            String reason,
            String source,
            String idempotencyKey) {
        Map<String, Object> linkedAudit = new LinkedHashMap<>();
        linkedAudit.put("switchKey", key);
        linkedAudit.put("before", before);
        linkedAudit.put("after", after);
        linkedAudit.put("reason", reason);
        linkedAudit.put("sourceDomain", source);
        linkedAudit.put("idempotencyKey", idempotencyKey);
        linkedAudit.put("trigger", "linked-domain");
        linkedAudit.put("broadcast", true);
        linkedAudit.put("broadcastEventId", broadcastGateChange(
                key, before, after, "linked-domain", actor, reason));
        audit("J1_LINKED_DOMAIN_GATE_CHANGED", key, actor, linkedAudit);
    }

    private String writeOwnershipToken(String key, String operator, String idempotencyKey) {
        String[] parts = idempotencyKey.split(":", 3);
        String executionId = parts.length > 1 ? parts[1] : "";
        String token = j4OwnershipToken(executionId, key);
        emergencyRepository.upsertSetting(
                lastChangeConfigKey(key), token, "STRING", GROUP_KILL_SWITCH,
                "J4 execution ownership marker", operator);
        return token;
    }

    private static String j4OwnershipToken(String executionId, String key) {
        return "J4_OWNERSHIP:" + executionId + ":" + key;
    }

    public static final class J4GateOwnershipRecheck extends BizException {
        private J4GateOwnershipRecheck() {
            super(409, "J4_GATE_OWNERSHIP_LOST");
        }
    }

    @Transactional
    public ApiResult<Map<String, Object>> confirmAutoTrigger(
            String key,
            String idempotencyKey,
            AutoTriggerConfirmationRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(
                idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        String normalizedKey = normalizeGate(key);
        String incidentId;
        try {
            incidentId = normalizeConfigValue(
                    request.incidentId(), "AUTO_CONFIRMATION_INCIDENT_ID_REQUIRED");
        } catch (IllegalArgumentException ex) {
            return validationFailed(ex.getMessage());
        }
        String decision = request.decision() == null
                ? ""
                : request.decision().trim().toLowerCase(Locale.ROOT);
        if (!AUTO_CONFIRM_DECISIONS.contains(decision)) {
            return validationFailed("AUTO_CONFIRMATION_DECISION_INVALID");
        }
        String operator = authenticatedOperator(request.operator());
        return idempotent(
                "J1_AUTO_CONFIRM:" + normalizedKey,
                idempotencyKey,
                requestHash(normalizedKey, incidentId, decision, request.reason(), operator),
                () -> confirmAutoTriggerOnce(
                        normalizedKey, incidentId, decision, idempotencyKey, request, operator));
    }

    private ApiResult<Map<String, Object>> confirmAutoTriggerOnce(
            String normalizedKey,
            String expectedIncidentId,
            String decision,
            String idempotencyKey,
            AutoTriggerConfirmationRequest request,
            String operator) {
        String incidentSettingKey = autoConfirmationKey(normalizedKey, "incidentId");
        String currentIncidentId = activeValue(incidentSettingKey).orElse("");
        if (!expectedIncidentId.equals(currentIncidentId)) {
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    "AUTO_CONFIRMATION_INCIDENT_MISMATCH");
        }
        if (!emergencyRepository.completeAutoConfirmation(
                autoConfirmationKey(normalizedKey, "pending"),
                incidentSettingKey,
                expectedIncidentId,
                operator)) {
            String incidentAfterConflict = activeValue(incidentSettingKey).orElse("");
            return ApiResult.fail(
                    OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                    expectedIncidentId.equals(incidentAfterConflict)
                            ? "AUTO_CONFIRMATION_ALREADY_COMPLETED"
                            : "AUTO_CONFIRMATION_INCIDENT_MISMATCH");
        }
        LocalDateTime confirmedAt = LocalDateTime.now();
        writeAutoConfirmationField(normalizedKey, "decision", decision, "STRING", operator);
        writeAutoConfirmationField(normalizedKey, "confirmedAt", confirmedAt.toString(), "DATETIME", operator);
        writeAutoConfirmationField(normalizedKey, "confirmedBy", operator, "STRING", operator);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("switchKey", normalizedKey);
        detail.put("decision", decision);
        detail.put("reason", request.reason().trim());
        detail.put("incidentId", expectedIncidentId);
        detail.put("ruleId", activeValue(autoConfirmationKey(normalizedKey, "ruleId")).orElse(""));
        detail.put("triggeredAt", activeValue(autoConfirmationKey(normalizedKey, "triggeredAt")).orElse(""));
        detail.put("confirmationDueAt", activeValue(autoConfirmationKey(normalizedKey, "dueAt")).orElse(""));
        detail.put("confirmedAt", confirmedAt.toString());
        detail.put("idempotencyKey", idempotencyKey.trim());
        detail.put("trigger", "auto");
        audit("J1_AUTO_KILLSWITCH_CONFIRMED", normalizedKey, operator, detail);
        Map<String, Object> response = matrix().getData();
        response.put("updated", Map.of("key", normalizedKey, "decision", decision, "confirmedAt", confirmedAt));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateEmergencySla(String paramKey, String idempotencyKey, EmergencyConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        EmergencySlaSeed seed = emergencySlaSeed(paramKey);
        if (!seed.editable()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "EMERGENCY_SLA_READONLY");
        }
        String value;
        String expectedValue;
        try {
            value = normalizeSlaValue(seed, request.value());
            expectedValue = requireExpectedValue(request.expectedValue(), "EMERGENCY_SLA_EXPECTED_VALUE_REQUIRED");
            normalizeSlaValue(seed, expectedValue);
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        String operator = authenticatedOperator(request.operator());
        return idempotent(
                "J1_EMERGENCY_SLA:" + seed.id(),
                idempotencyKey,
                requestHash(seed.id(), value, expectedValue, request.reason(), operator),
                () -> updateEmergencySlaOnce(seed, value, expectedValue, idempotencyKey, request, operator));
    }

    private ApiResult<Map<String, Object>> updateEmergencySlaOnce(
            EmergencySlaSeed seed, String value, String expectedValue, String idempotencyKey,
            EmergencyConfigUpdateRequest request, String operator) {
        String configKey = emergencySlaConfigKey(seed.id());
        Optional<String> current = activeValue(configKey);
        if (current.isEmpty()) {
            auditRejected("J1_EMERGENCY_SLA_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "paramKey", seed.id(), "expectedValue", expectedValue,
                    "reason", request.reason().trim(), "result", "STATE_UNAVAILABLE"));
            return ApiResult.fail(409, "J1_CONFIG_STATE_UNAVAILABLE");
        }
        String before = current.get().trim();
        if (!before.equals(expectedValue)) {
            auditRejected("J1_EMERGENCY_SLA_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "paramKey", seed.id(), "expectedValue", expectedValue, "actualValue", before,
                    "reason", request.reason().trim(), "result", "STALE_VERSION"));
            return ApiResult.fail(409, "J1_CONFIG_STALE_VERSION");
        }
        if (normalizeSlaValue(seed, before).equals(value)) {
            auditRejected("J1_EMERGENCY_SLA_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "paramKey", seed.id(), "expectedValue", expectedValue, "actualValue", before,
                    "reason", request.reason().trim(), "result", "NO_CHANGES"));
            return ApiResult.fail(409, "J1_CONFIG_NO_CHANGES");
        }
        if (!emergencyRepository.compareAndSetSetting(configKey, before, value, operator)) {
            String actual = activeValue(configKey).orElse("<missing>");
            auditRejected("J1_EMERGENCY_SLA_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "paramKey", seed.id(), "expectedValue", expectedValue, "actualValue", actual,
                    "reason", request.reason().trim(), "result", "CONCURRENT_WRITE"));
            return ApiResult.fail(409, "J1_CONFIG_STALE_VERSION");
        }
        audit("J1_EMERGENCY_SLA_CHANGED", seed.id(), operator, Map.of(
                "paramKey", seed.id(),
                "before", before,
                "after", value,
                "reason", request.reason().trim(),
                "trigger", "manual",
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = matrix().getData();
        response.put("updated", Map.of("paramKey", seed.id(), "value", value));
        return ApiResult.ok(response);
    }

    @Transactional
    public ApiResult<Map<String, Object>> updateAutoRule(String ruleId, String idempotencyKey, EmergencyConfigUpdateRequest request) {
        ApiResult<Map<String, Object>> guard = requireCommand(idempotencyKey, request == null ? null : request.reason());
        if (guard != null) {
            return guard;
        }
        AutoRuleSeed seed = autoRuleSeed(ruleId);
        if (!seed.adjustable()) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "AUTO_RULE_READONLY");
        }
        String value;
        String expectedValue;
        try {
            value = normalizeAutoRuleValue(seed, request.value());
            expectedValue = requireExpectedValue(request.expectedValue(), "AUTO_RULE_EXPECTED_VALUE_REQUIRED");
            validateAutoRuleExpected(seed, expectedValue);
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
        String operator = authenticatedOperator(request.operator());
        return idempotent(
                "J1_AUTO_RULE:" + seed.id(),
                idempotencyKey,
                requestHash(seed.id(), value, expectedValue, request.reason(), operator),
                () -> updateAutoRuleOnce(seed, value, expectedValue, idempotencyKey, request, operator));
    }

    private ApiResult<Map<String, Object>> updateAutoRuleOnce(
            AutoRuleSeed seed, String value, String expectedValue, String idempotencyKey,
            EmergencyConfigUpdateRequest request, String operator) {
        String configKey = autoRuleConfigKey(seed.id());
        Optional<String> current = activeValue(configKey);
        String before = current.orElse(seed.threshold()).trim();
        if (!before.equals(expectedValue)) {
            auditRejected("J1_AUTO_RULE_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "ruleId", seed.id(), "expectedValue", expectedValue, "actualValue", before,
                    "reason", request.reason().trim(), "result", "STALE_VERSION"));
            return ApiResult.fail(409, "J1_CONFIG_STALE_VERSION");
        }
        if (autoRuleValuesEqual(seed, before, value)) {
            auditRejected("J1_AUTO_RULE_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "ruleId", seed.id(), "expectedValue", expectedValue, "actualValue", before,
                    "reason", request.reason().trim(), "result", "NO_CHANGES"));
            return ApiResult.fail(409, "J1_CONFIG_NO_CHANGES");
        }
        boolean written = current.isPresent()
                ? emergencyRepository.compareAndSetSetting(configKey, before, value, operator)
                : emergencyRepository.insertSettingIfAbsent(configKey, value, GROUP_AUTORULE, operator);
        if (!written) {
            String actual = activeValue(configKey).orElse("<missing>");
            auditRejected("J1_AUTO_RULE_CHANGE_BLOCKED", seed.id(), operator, Map.of(
                    "ruleId", seed.id(), "expectedValue", expectedValue, "actualValue", actual,
                    "reason", request.reason().trim(), "result", "CONCURRENT_WRITE"));
            return ApiResult.fail(409, "J1_CONFIG_STALE_VERSION");
        }
        audit("J1_AUTO_RULE_CHANGED", seed.id(), operator, Map.of(
                "ruleId", seed.id(),
                "before", before,
                "after", value,
                "reason", request.reason().trim(),
                "trigger", "manual",
                "idempotencyKey", idempotencyKey.trim()));
        Map<String, Object> response = matrix().getData();
        response.put("updated", Map.of("ruleId", seed.id(), "value", value));
        return ApiResult.ok(response);
    }

    private Map<String, Object> gateView(String key, Function<String, Optional<String>> settings) {
        GateSeed seed = gateSeed(key);
        boolean enabled = gateEnabled(key, settings);
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("key", key);
        gate.put("name", seed.name());
        gate.put("cap", seed.cap());
        gate.put("desc", seed.description());
        gate.put("enabled", enabled);
        gate.put("on", enabled);
        gate.put("status", enabled ? "enabled" : "disabled");
        gate.put("configKey", configKey(key));
        gate.put("recoveryPrecheck", seed.coveragePrecheckRequired() ? "B1_COVERAGE_REDLINE" : "NONE");
        gate.put("coveragePrecheckRequired", seed.coveragePrecheckRequired());
        gate.put("coverageImpactCategory", seed.coverageImpactCategory());
        gate.put("amplifies", seed.amplifies());
        gate.put("ownerDomain", "J1");
        gate.put("lastChange", settings.apply(lastChangeConfigKey(key))
                .orElse(""));
        gate.put("emergency", Boolean.parseBoolean(settings.apply(emergencyFlagConfigKey(key)).orElse("false")));
        return gate;
    }

    private List<String> activeGateKeys() {
        return activeGateKeys(this::activeValue);
    }

    private List<String> activeGateKeys(Function<String, Optional<String>> settings) {
        return ACTIVE_GATES.stream().filter(key -> gateRegistered(key, settings)).toList();
    }

    // The migration registers this gate only after the compatible PC release.
    private boolean gateRegistered(String key) {
        return gateRegistered(key, this::activeValue);
    }

    private boolean gateRegistered(String key, Function<String, Optional<String>> settings) {
        return !GIFT_CODE.equals(key) || settings.apply(configKey(key)).isPresent();
    }

    private List<Map<String, Object>> retiredGates() {
        List<Map<String, Object>> retired = new ArrayList<>();
        retired.add(retired("premium", "Premium subscription is sunset"));
        retired.add(retired("nexv2", "UVT v2 vault is sunset; only historical maturity remains"));
        retired.add(retired("points", "Points system is sunset and replaced by UVT reward rules"));
        return retired;
    }

    private Map<String, Object> retired(String key, String reason) {
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("key", key);
        gate.put("status", "SUNSET_HISTORY_ONLY");
        gate.put("toggleAllowed", false);
        gate.put("reason", reason);
        return gate;
    }

    private ApiResult<Map<String, Object>> requireCommand(String idempotencyKey, String reason) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return ApiResult.fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.httpStatus(), OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!StringUtils.hasText(reason)) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), OpsErrorCode.REASON_REQUIRED.name());
        }
        int reasonLength = reason.trim().length();
        if (reasonLength < 8 || reasonLength > 200) {
            return ApiResult.fail(OpsErrorCode.REASON_REQUIRED.httpStatus(), "REASON_LENGTH_INVALID");
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<Map<String, Object>> idempotentTargets(String scope, String key, String requestHash,
            List<ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target> targets,
            Supplier<ApiResult<Map<String, Object>>> action) {
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.executeBoundTargets(
                scope, key, requestHash, ApiResult.class, "emergency_j1_read", targets, (Supplier) action);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ApiResult<Map<String, Object>> idempotent(
            String scope,
            String idempotencyKey,
            String requestHash,
            Supplier<ApiResult<Map<String, Object>>> action) {
        return (ApiResult<Map<String, Object>>) (ApiResult) idempotencyService.execute(
                scope, idempotencyKey, requestHash, ApiResult.class, (Supplier) action);
    }

    private String requestHash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (RuntimeException | java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("J1_REQUEST_HASH_FAILED", ex);
        }
    }

    private String authenticatedOperator(String fallback) {
        String resolved = AdminActorResolver.resolve(fallback);
        return StringUtils.hasText(resolved) ? resolved.trim() : "system";
    }

    private boolean validTriggerBasis(String triggerBasis) {
        return StringUtils.hasText(triggerBasis) && TRIGGER_BASES.contains(triggerBasis.trim());
    }

    private String normalizeGate(String key) {
        String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        if (isRetired(normalized)) {
            return normalized;
        }
        if (!ACTIVE_GATES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported J1 kill switch key");
        }
        return normalized;
    }

    private boolean isRetired(String key) {
        return RETIRED_GATES.contains(key);
    }

    private ApiResult<Map<String, Object>> retiredFeature() {
        return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
    }

    private ApiResult<Map<String, Object>> coverageRedline() {
        return ApiResult.fail(OpsErrorCode.COVERAGE_BELOW_REDLINE.httpStatus(), OpsErrorCode.COVERAGE_BELOW_REDLINE.name());
    }

    private static boolean coverageAllowsRecovery(TreasuryCoverageSnapshot coverage) {
        return coverage.reliable() && !coverage.redlineBreached();
    }

    private boolean parseEnabled(String enabled) {
        String normalized = enabled == null ? "" : enabled.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "true", "enabled", "enable", "on", "1" -> true;
            case "false", "disabled", "disable", "off", "0" -> false;
            default -> throw new IllegalArgumentException("enabled must be true/false or enabled/disabled");
        };
    }

    private boolean gateEnabled(String key) {
        return gateEnabled(key, this::activeValue);
    }

    private boolean gateEnabled(String key, Function<String, Optional<String>> settings) {
        return KillSwitchState.enabled(settings.apply(configKey(key)),
                GIFT_CODE.equals(key) ? Optional.empty() : settings.apply(legacyConfigKey(key)));
    }

    /**
     * Existing J1 full-stop state for notification producers. The platform maintenance
     * stop wins; otherwise all five active gates must be explicitly disabled. Missing
     * gate rows are unknown, not a full stop.
     */
    public boolean notificationEmergencyStop() {
        if (KillSwitchState.enabled(activeValue(configKey("maintenance")),
                activeValue(legacyConfigKey("maintenance")))) return true;
        return NOTIFICATION_STOP_GATES.stream().allMatch(this::gateExplicitlyDisabled);
    }

    private boolean gateExplicitlyDisabled(String key) {
        Optional<String> primary = activeValue(configKey(key));
        Optional<String> legacy = activeValue(legacyConfigKey(key));
        return (primary.isPresent() || legacy.isPresent()) && !KillSwitchState.enabled(primary, legacy);
    }

    private void writeGate(String key, boolean enabled, String operator) {
        emergencyRepository.upsertSetting(configKey(key), enabled ? "enabled" : "disabled", "STRING", GROUP_KILL_SWITCH, "J1 active kill switch", operator);
    }

    private void writeEmergencyFlag(String key, boolean emergency, String operator) {
        emergencyRepository.upsertSetting(emergencyFlagConfigKey(key), String.valueOf(emergency), "BOOLEAN", GROUP_KILL_SWITCH, "J1 emergency kill switch marker", operator);
    }

    private String writeLastChange(String key, String operator, String trigger) {
        String actor = StringUtils.hasText(operator) ? operator.trim() : "system";
        String source = StringUtils.hasText(trigger) ? trigger.trim() : "状态切换";
        String value = CHANGE_TIME.format(LocalDateTime.now()) + " · " + actor + " · " + source;
        emergencyRepository.upsertSetting(
                lastChangeConfigKey(key),
                value,
                "STRING",
                GROUP_KILL_SWITCH,
                "J1 kill switch latest change",
                actor);
        return value;
    }

    private void ensureSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        if (!readTimeSeedPolicy.enabled()) {
            return;
        }
        for (GateSeed seed : GATE_SEEDS) {
            if (GIFT_CODE.equals(seed.key())) continue;
            ensureConfig(configKey(seed.key()), "enabled", "STRING", GROUP_KILL_SWITCH, "J1 active kill switch default");
            ensureConfig(emergencyFlagConfigKey(seed.key()), "false", "BOOLEAN", GROUP_KILL_SWITCH, "J1 emergency kill switch marker");
            ensureConfig(lastChangeConfigKey(seed.key()), seed.lastChange(), "STRING", GROUP_KILL_SWITCH, "J1 kill switch latest change");
        }
        for (EmergencySlaSeed seed : EMERGENCY_SLA_SEEDS) {
            if (seed.editable()) {
                ensureConfig(emergencySlaConfigKey(seed.id()), seed.defaultValue(), seed.valueType().toUpperCase(Locale.ROOT), GROUP_EMERGENCY, "J1 emergency SLA parameter");
            }
        }
        for (AutoRuleSeed seed : AUTO_RULE_SEEDS) {
            if (StringUtils.hasText(seed.threshold())) {
                ensureConfig(autoRuleConfigKey(seed.id()), seed.threshold(), "STRING", GROUP_AUTORULE, "J1 auto trigger rule threshold");
            }
        }
    }

    private boolean readTimeBusinessSeedsDisabled() {
        return true;
    }

    private void ensureConfig(String key, String value, String valueType, String group, String remark) {
        if (!readTimeSeedPolicy.enabled()) {
            return;
        }
        if (activeValue(key).isEmpty()) {
            emergencyRepository.upsertSetting(key, value, valueType, group, remark, "system");
        }
    }

    private Optional<String> activeValue(String configKey) {
        return emergencyRepository.settingValue(configKey);
    }

    private List<Map<String, Object>> emergencySlaRows(TreasuryCoverageSnapshot coverage) {
        return EMERGENCY_SLA_SEEDS.stream()
                .map(seed -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", seed.id());
            row.put("k", seed.name());
            row.put("d", seed.description());
            row.put("unit", seed.unit());
            row.put("kind", seed.valueType().toLowerCase(Locale.ROOT));
            row.put("editable", seed.editable());
            row.put("v", "recoverGate".equals(seed.id())
                    ? coverage.redlinePct().stripTrailingZeros().toPlainString()
                    : activeValue(emergencySlaConfigKey(seed.id()))
                    .filter(StringUtils::hasText)
                    .orElse(seed.defaultValue()));
            row.put("source", "recoverGate".equals(seed.id()) ? "B1 treasury coverage" : emergencySlaConfigKey(seed.id()));
            return row;
        }).toList();
    }

    private List<Map<String, Object>> autoRuleRows() {
        // 四条自动触发规则是固定目录,不应因 DB 未配阈值而消失;DB 有值则覆盖,否则落回 seed 自带阈值。
        return AUTO_RULE_SEEDS.stream()
                .map(seed -> {
            Optional<String> configuredThreshold = seed.adjustable()
                    ? activeValue(autoRuleConfigKey(seed.id())) : Optional.empty();
            String threshold = switch (seed.id()) {
                case "withdrawSurge" -> emergencySignalFacade.bankRunRedlinePct()
                        .stripTrailingZeros().toPlainString();
                case "tamperCluster" -> activeValue(TAMPER_ALERT_THRESHOLD_CONFIG_KEY)
                        .filter(StringUtils::hasText)
                        .orElse(seed.threshold());
                default -> configuredThreshold.orElse(seed.threshold());
            };
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", seed.id());
            row.put("nm", seed.name());
            row.put("tag", seed.tag());
            row.put("icon", seed.icon());
            row.put("cond", "withdrawSurge".equals(seed.id())
                    ? List.of("24 小时提现申请额 ÷ 真实储备 ≥ ", threshold + "%", "（挤兑红线）→ 自动暂停 ", "提现", "")
                    : seed.condition());
            row.put("thrK", seed.thresholdKey());
            row.put("thr", threshold);
            row.put("kind", seed.valueType());
            row.put("unit", seed.unit());
            row.put("mode", seed.mode());
            row.put("adjustable", seed.adjustable());
            if (seed.adjustable()) row.put("thresholdSource", configuredThreshold.isPresent() ? "CONFIGURED" : "DEFAULT");
            row.put("refNote", seed.refNote());
            row.put("refTitle", seed.refTitle());
            if ("withdrawSurge".equals(seed.id())) {
                row.put("metric", "bankRunRatioPct");
                row.put("comparator", ">=");
                row.put("actualThreshold", new BigDecimal(threshold).stripTrailingZeros());
                row.put("target", "withdraw");
                row.put("action", "autoDisable");
            } else if ("maturityGap".equals(seed.id())) {
                row.put("metric", "reconciliationGapUsdt");
                row.put("comparator", ">");
                BigDecimal actualThreshold = maturityGapThresholdUsdt(threshold).stripTrailingZeros();
                row.put("actualThreshold", actualThreshold);
                List<String> condition = new ArrayList<>(seed.condition());
                condition.set(1, actualThreshold.toPlainString() + " USDT");
                row.put("cond", condition);
                row.put("target", "exchange");
                row.put("action", "autoDisable");
            } else if ("tamperCluster".equals(seed.id())) {
                putTamperAdvisoryState(row, threshold);
            } else if ("regulatoryDirective".equals(seed.id())) {
                // R4 has no automatic judgement: it only exists through the existing manual batch route.
                row.put("manualDisable", true);
                row.put("autoDisable", false);
                row.put("manualDisableCommand", "/api/admin/emergency/kill-switches/emergency-disable");
                row.put("manualDisablePermission", "emergency_j1_batch_kill");
                row.put("manualDisableRequiredInputs", List.of("keys", "reason", "triggerBasis", "regulatoryContext"));
                row.put("manualDisableRequiredHeaders", List.of(ffdd.opsconsole.common.api.OpsAdminApi.IDEMPOTENCY_KEY_HEADER));
                row.put("manualDisableConditionalInputs", List.of("dispositionPlan"));
            }
            row.put("configKey", switch (seed.id()) {
                case "withdrawSurge" -> TreasuryEmergencySignalFacadeAdapter.BANK_RUN_REDLINE_CONFIG_KEY;
                case "tamperCluster" -> TAMPER_ALERT_THRESHOLD_CONFIG_KEY;
                default -> autoRuleConfigKey(seed.id());
            });
            return row;
        }).toList();
    }

    /**
     * J3 counts SUM(event_count) per account over the selected window and flags accounts at or above
     * the threshold. The J1 row exposes the same 24h baseline as advisory metadata only: it does not
     * send an alert, send a report, or change a kill switch. A non-empty value that J3 cannot parse is
     * reported as unknown rather than silently replaced by the default 10.
     */
    private void putTamperAdvisoryState(Map<String, Object> row, String threshold) {
        row.put("metric", "tamperAccountEventCount");
        row.put("comparator", ">=");
        row.put("window", "24h");
        row.put("scope", "PER_ACCOUNT");
        row.put("target", "account");
        row.put("action", "advisory");
        row.put("classification", "TAMPER_ACCOUNT_MONITOR");
        row.put("autoDisable", false);
        try {
            row.put("actualThreshold", BigDecimal.valueOf(Integer.parseInt(threshold)).stripTrailingZeros());
            row.put("available", true);
            row.put("unknownReason", null);
        } catch (NumberFormatException invalid) {
            row.put("actualThreshold", null);
            row.put("available", false);
            row.put("unknownReason", "TAMPER_ALERT_THRESHOLD_INVALID");
        }
    }

    private GateSeed gateSeed(String key) {
        return GATE_SEEDS.stream()
                .filter(seed -> seed.key().equals(key))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported J1 kill switch key"));
    }

    private EmergencySlaSeed emergencySlaSeed(String paramKey) {
        String normalized = paramKey == null ? "" : paramKey.trim();
        return EMERGENCY_SLA_SEEDS.stream()
                .filter(seed -> seed.id().equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("EMERGENCY_SLA_PARAM_NOT_FOUND"));
    }

    private AutoRuleSeed autoRuleSeed(String ruleId) {
        String normalized = ruleId == null ? "" : ruleId.trim();
        return AUTO_RULE_SEEDS.stream()
                .filter(seed -> seed.id().equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("AUTO_RULE_NOT_FOUND"));
    }

    private String normalizeConfigValue(String value, String errorCode) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(errorCode);
        }
        return value.trim();
    }

    private String requireExpectedValue(String value, String errorCode) {
        return normalizeConfigValue(value, errorCode);
    }

    private ApiResult<Map<String, Object>> validationFailed(String message) {
        return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), message);
    }

    private boolean requiresDispositionPlan(String key) {
        return "staking".equals(key) || "genesis".equals(key);
    }

    private String normalizeSlaValue(EmergencySlaSeed seed, String rawValue) {
        String value = normalizeConfigValue(rawValue, "EMERGENCY_SLA_VALUE_REQUIRED");
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("EMERGENCY_SLA_VALUE_MUST_BE_INTEGER");
        }
        int min = "autoConfirmMins".equals(seed.id()) ? 10 : 1;
        int max = "autoConfirmMins".equals(seed.id()) ? 120 : 60;
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("EMERGENCY_SLA_VALUE_OUT_OF_RANGE");
        }
        return String.valueOf(parsed);
    }

    private String normalizeAutoRuleValue(AutoRuleSeed seed, String rawValue) {
        String value = normalizeConfigValue(rawValue, "AUTO_RULE_VALUE_REQUIRED");
        if (!"maturityGap".equals(seed.id())) {
            return value;
        }
        try {
            BigDecimal parsed = new BigDecimal(value);
            if (parsed.compareTo(BigDecimal.ZERO) <= 0 || parsed.compareTo(new BigDecimal("1000000000")) > 0) {
                throw new NumberFormatException("out of range");
            }
            return parsed.stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("AUTO_RULE_THRESHOLD_MUST_BE_POSITIVE_USDT");
        }
    }

    /**
     * The stored value may be an older positive form the runtime already accepts (for example {@code 50K});
     * only the maturity-gap threshold allows it, and only as the expected/current value — new values keep the
     * strict format above.
     */
    private void validateAutoRuleExpected(AutoRuleSeed seed, String expectedValue) {
        try {
            normalizeAutoRuleValue(seed, expectedValue);
            return;
        } catch (IllegalArgumentException strict) {
            if (!"maturityGap".equals(seed.id())) {
                throw strict;
            }
        }
        maturityGapLegacyAmount(expectedValue);
    }

    /** Same-value check between the stored raw and the normalized new value, read with one numeric meaning. */
    private boolean autoRuleValuesEqual(AutoRuleSeed seed, String before, String value) {
        try {
            return normalizeAutoRuleValue(seed, before).equals(value);
        } catch (IllegalArgumentException legacyRaw) {
            if (!"maturityGap".equals(seed.id())) {
                throw legacyRaw;
            }
        }
        return maturityGapLegacyAmount(before).compareTo(new BigDecimal(value)) == 0;
    }

    /**
     * Strict reading of the legacy threshold formats (K/M, thousands separators, {@code $}). Unlike
     * {@link #maturityGapThresholdUsdt(String)} it never falls back to 50000, so an unusable string is
     * rejected instead of being treated as a real stored threshold.
     */
    private BigDecimal maturityGapLegacyAmount(String raw) {
        String normalized = raw == null ? "" : raw.trim().replace(",", "").replace("$", "").toUpperCase(Locale.ROOT);
        BigDecimal multiplier = BigDecimal.ONE;
        if (normalized.endsWith("K")) {
            normalized = normalized.substring(0, normalized.length() - 1);
            multiplier = new BigDecimal("1000");
        } else if (normalized.endsWith("M")) {
            normalized = normalized.substring(0, normalized.length() - 1);
            multiplier = new BigDecimal("1000000");
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(normalized).multiply(multiplier);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("AUTO_RULE_THRESHOLD_MUST_BE_POSITIVE_USDT");
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("AUTO_RULE_THRESHOLD_MUST_BE_POSITIVE_USDT");
        }
        return amount;
    }

    BigDecimal maturityGapThresholdUsdt() {
        return maturityGapThresholdUsdt(activeValue(autoRuleConfigKey("maturityGap")).orElse("50000"));
    }

    private BigDecimal maturityGapThresholdUsdt(String configured) {
        try {
            String normalized = configured.trim().replace(",", "").replace("$", "").toUpperCase(Locale.ROOT);
            BigDecimal multiplier = BigDecimal.ONE;
            if (normalized.endsWith("K")) {
                normalized = normalized.substring(0, normalized.length() - 1);
                multiplier = new BigDecimal("1000");
            } else if (normalized.endsWith("M")) {
                normalized = normalized.substring(0, normalized.length() - 1);
                multiplier = new BigDecimal("1000000");
            }
            BigDecimal value = new BigDecimal(normalized).multiply(multiplier);
            return value.compareTo(BigDecimal.ZERO) > 0 ? value : new BigDecimal("50000");
        } catch (RuntimeException ex) {
            return new BigDecimal("50000");
        }
    }

    /** Restore missing pending work items for historical automatic kills. */
    @Transactional
    public int repairLegacyLastChangeLabels() {
        int repaired = 0;
        for (String key : activeGateKeys()) {
            if (emergencyRepository.repairLegacyLastChange(
                    lastChangeConfigKey(key), "system:j1-consistency-repair")) {
                repaired++;
            }
        }
        return repaired;
    }

    /** Restore missing pending work items for historical automatic kills. */
    @Transactional
    public int repairAutoConfirmationOrphans() {
        int repaired = 0;
        for (String key : activeGateKeys()) {
            if (!isAutoConfirmationOrphan(key)) {
                continue;
            }
            String operator = "system:j1-auto-repair";
            if (!emergencyRepository.claimMissingAutoConfirmation(
                    autoConfirmationKey(key, "pending"), configKey(key), emergencyFlagConfigKey(key),
                    lastChangeConfigKey(key), operator)) {
                continue;
            }
            AutoTriggerEvidence evidence = latestAutoTriggerEvidence(key).orElseGet(() -> currentAutoTriggerEvidence(key));
            writeAutoConfirmationField(key, "incidentId", evidence.incidentId(), "STRING", operator);
            writeAutoConfirmationField(key, "ruleId", evidence.ruleId(), "STRING", operator);
            writeAutoConfirmationField(key, "signalValue", evidence.signalValue(), "DECIMAL", operator);
            writeAutoConfirmationField(key, "threshold", evidence.threshold(), "DECIMAL", operator);
            writeAutoConfirmationField(key, "triggeredAt", evidence.triggeredAt().toString(), "DATETIME", operator);
            writeAutoConfirmationField(key, "dueAt", evidence.dueAt().toString(), "DATETIME", operator);
            writeAutoConfirmationField(key, "lastReminderAt", "", "DATETIME", operator);
            audit("J1_AUTO_CONFIRMATION_REPAIRED", key, operator, Map.of(
                    "switchKey", key,
                    "incidentId", evidence.incidentId(),
                    "ruleId", evidence.ruleId(),
                    "sourceAuditId", evidence.sourceAuditId(),
                    "trigger", "consistency-repair",
                    "reason", "自动关停状态存在但待补录记录缺失，按原始审计恢复失败关闭状态"));
            repaired++;
        }
        return repaired;
    }

    private Optional<AutoTriggerEvidence> latestAutoTriggerEvidence(String key) {
        AuditLogQueryRequest query = new AuditLogQueryRequest();
        query.setAction("J1_AUTO_KILLSWITCH_TRIGGERED");
        query.setResourceType("KILL_SWITCH");
        query.setResourceId(key);
        query.setResult("SUCCESS");
        query.setLimit(1);
        List<AuditLogRecord> records = auditLogService.list(query);
        if (records == null || records.isEmpty()) {
            return Optional.empty();
        }
        AuditLogRecord record = records.get(0);
        try {
            Map<String, Object> detail = AUDIT_JSON_READER.readValue(
                    record.getDetailJson(), new TypeReference<Map<String, Object>>() {});
            LocalDateTime triggeredAt = record.getCreatedAt() == null ? LocalDateTime.now() : record.getCreatedAt();
            LocalDateTime dueAt = parseDateTime(text(detail.get("confirmationDueAt")));
            if (dueAt == null) {
                dueAt = triggeredAt.plusMinutes(autoConfirmMins());
            }
            return Optional.of(new AutoTriggerEvidence(
                    textOr(detail.get("incidentId"), "J1-AUTO-REPAIR-" + UUID.randomUUID()),
                    textOr(detail.get("ruleId"), inferredAutoRule(key)),
                    decimalText(detail.get("signalValue"), "0"),
                    decimalText(detail.get("threshold"), inferredAutoThreshold(key)),
                    triggeredAt,
                    dueAt,
                    record.getId() == null ? "" : String.valueOf(record.getId())));
        } catch (RuntimeException | java.io.IOException ignored) {
            return Optional.empty();
        }
    }

    private AutoTriggerEvidence currentAutoTriggerEvidence(String key) {
        LocalDateTime now = LocalDateTime.now();
        String signal = "0";
        try {
            TreasuryEmergencySignalSnapshot signals = emergencySignalFacade.snapshot();
            if (signals != null) {
                BigDecimal value = "withdraw".equals(key)
                        ? signals.bankRunRatioPct()
                        : signals.reconciliationGapUsdt();
                if (value != null) {
                    signal = value.stripTrailingZeros().toPlainString();
                }
            }
        } catch (RuntimeException ignored) {
            // Consistency repair must fail closed even when a signal source is temporarily unavailable.
        }
        return new AutoTriggerEvidence(
                "J1-AUTO-REPAIR-" + UUID.randomUUID(), inferredAutoRule(key), signal,
                inferredAutoThreshold(key), now, now, "");
    }

    private String inferredAutoRule(String key) {
        return "withdraw".equals(key) ? "withdrawSurge" : "maturityGap";
    }

    private String inferredAutoThreshold(String key) {
        BigDecimal value;
        try {
            value = "withdraw".equals(key) ? emergencySignalFacade.bankRunRedlinePct() : maturityGapThresholdUsdt();
        } catch (RuntimeException ignored) {
            value = "withdraw".equals(key) ? new BigDecimal("40") : new BigDecimal("50000");
        }
        if (value == null) {
            value = "withdraw".equals(key) ? new BigDecimal("40") : new BigDecimal("50000");
        }
        return value.stripTrailingZeros().toPlainString();
    }

    private String decimalText(Object value, String fallback) {
        try {
            return new BigDecimal(textOr(value, fallback)).stripTrailingZeros().toPlainString();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private String textOr(Object value, String fallback) {
        String resolved = text(value);
        return StringUtils.hasText(resolved) ? resolved : fallback;
    }

    @Transactional
    public boolean autoDisable(String key, String ruleId, BigDecimal signalValue, BigDecimal threshold) {
        String normalizedKey = normalizeGate(key);
        if (!gateRegistered(normalizedKey)) return false;
        gateSeed(normalizedKey);
        String operator = "system:j1-auto-trigger";
        if (!emergencyRepository.disableKillSwitchIfEnabled(
                configKey(normalizedKey), legacyConfigKey(normalizedKey), operator)) {
            return false;
        }
        writeEmergencyFlag(normalizedKey, true, operator);
        writeLastChange(normalizedKey, operator, "自动触发 " + autoRuleSeed(ruleId).name());
        int autoConfirmMins = autoConfirmMins();
        LocalDateTime triggeredAt = LocalDateTime.now();
        LocalDateTime confirmationDueAt = triggeredAt.plusMinutes(autoConfirmMins);
        String incidentId = "J1-AUTO-" + UUID.randomUUID();
        writeAutoConfirmationField(normalizedKey, "pending", "true", "BOOLEAN", operator);
        writeAutoConfirmationField(normalizedKey, "incidentId", incidentId, "STRING", operator);
        writeAutoConfirmationField(normalizedKey, "ruleId", ruleId, "STRING", operator);
        writeAutoConfirmationField(normalizedKey, "signalValue", signalValue.toPlainString(), "DECIMAL", operator);
        writeAutoConfirmationField(normalizedKey, "threshold", threshold.toPlainString(), "DECIMAL", operator);
        writeAutoConfirmationField(normalizedKey, "triggeredAt", triggeredAt.toString(), "DATETIME", operator);
        writeAutoConfirmationField(normalizedKey, "dueAt", confirmationDueAt.toString(), "DATETIME", operator);
        writeAutoConfirmationField(normalizedKey, "lastReminderAt", "", "DATETIME", operator);
        // Once the pending incident exists, reassert the disabled postcondition. A
        // concurrent restore that slipped in before the pending marker is now closed,
        // and all later restores are rejected by restoreKillSwitchIfNoPending.
        emergencyRepository.disableKillSwitchIfEnabled(
                configKey(normalizedKey), legacyConfigKey(normalizedKey), operator);
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("switchKey", normalizedKey);
        auditDetail.put("incidentId", incidentId);
        auditDetail.put("ruleId", ruleId);
        auditDetail.put("signalValue", signalValue);
        auditDetail.put("threshold", threshold);
        auditDetail.put("before", true);
        auditDetail.put("after", false);
        auditDetail.put("pendingAutoConfirmation", true);
        auditDetail.put("autoConfirmMins", autoConfirmMins);
        auditDetail.put("confirmationDueAt", confirmationDueAt.toString());
        auditDetail.put("trigger", "auto");
        auditDetail.put("broadcast", true);
        auditDetail.put("broadcastEventId", broadcastGateChange(
                normalizedKey, true, false, "auto", operator,
                ruleId + ":" + signalValue.toPlainString() + "/" + threshold.toPlainString()));
        audit("J1_AUTO_KILLSWITCH_TRIGGERED", normalizedKey, operator, auditDetail);
        return true;
    }

    @Transactional
    public int remindOverdueAutoConfirmations() {
        LocalDateTime now = LocalDateTime.now();
        int reminded = 0;
        for (Map<String, Object> row : autoConfirmationRows(now, this::activeValue)) {
            if (!Boolean.TRUE.equals(row.get("overdue"))) {
                continue;
            }
            String key = String.valueOf(row.get("key"));
            String reminderKey = autoConfirmationKey(key, "lastReminderAt");
            String expected = activeValue(reminderKey).orElse("");
            LocalDateTime previous = parseDateTime(expected);
            if (previous != null && previous.isAfter(now.minusMinutes(10))) {
                continue;
            }
            if (!emergencyRepository.compareAndSetSetting(reminderKey, expected, now.toString(), "system:j1-auto-reminder")) {
                continue;
            }
            audit("J1_AUTO_CONFIRMATION_OVERDUE_REMINDER", key, "system:j1-auto-reminder", Map.of(
                    "switchKey", key,
                    "incidentId", row.get("incidentId"),
                    "ruleId", row.get("ruleId"),
                    "confirmationDueAt", row.get("dueAt"),
                    "trigger", "auto",
                    "remindedAt", now.toString()));
            reminded++;
        }
        return reminded;
    }

    private List<Map<String, Object>> autoConfirmationRows(LocalDateTime now, Function<String, Optional<String>> settings) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String key : activeGateKeys(settings)) {
            if (!autoConfirmationPending(key, settings)) {
                continue;
            }
            String dueAtValue = settings.apply(autoConfirmationKey(key, "dueAt")).orElse("");
            LocalDateTime dueAt = parseDateTime(dueAtValue);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            row.put("name", gateSeed(key).name());
            row.put("incidentId", settings.apply(autoConfirmationKey(key, "incidentId")).orElse(""));
            row.put("ruleId", settings.apply(autoConfirmationKey(key, "ruleId")).orElse(""));
            row.put("signalValue", settings.apply(autoConfirmationKey(key, "signalValue")).orElse(""));
            row.put("threshold", settings.apply(autoConfirmationKey(key, "threshold")).orElse(""));
            row.put("triggeredAt", settings.apply(autoConfirmationKey(key, "triggeredAt")).orElse(""));
            row.put("dueAt", dueAtValue);
            row.put("overdue", dueAt == null || !dueAt.isAfter(now));
            rows.add(row);
        }
        return rows;
    }

    private boolean autoConfirmationPending(String key) {
        return autoConfirmationPending(key, this::activeValue);
    }

    private boolean autoConfirmationPending(String key, Function<String, Optional<String>> settings) {
        Optional<String> pending = settings.apply(autoConfirmationKey(key, "pending"));
        return pending.map(Boolean::parseBoolean).orElseGet(() -> isAutoConfirmationOrphan(key, settings));
    }

    private boolean isAutoConfirmationOrphan(String key) {
        return isAutoConfirmationOrphan(key, this::activeValue);
    }

    private boolean isAutoConfirmationOrphan(String key, Function<String, Optional<String>> settings) {
        return settings.apply(autoConfirmationKey(key, "pending")).isEmpty()
                && !gateEnabled(key, settings)
                && Boolean.parseBoolean(settings.apply(emergencyFlagConfigKey(key)).orElse("false"))
                && settings.apply(lastChangeConfigKey(key))
                .filter(value -> value.contains("system:j1-auto-trigger"))
                .isPresent();
    }

    private LocalDateTime parseDateTime(String value) {
        try {
            return StringUtils.hasText(value) ? LocalDateTime.parse(value) : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void writeAutoConfirmationField(
            String key, String field, String value, String valueType, String operator) {
        emergencyRepository.upsertSetting(
                autoConfirmationKey(key, field), value, valueType, GROUP_EMERGENCY,
                "J1 automatic kill switch confirmation", operator);
    }

    private int autoConfirmMins() {
        try {
            int configured = Integer.parseInt(activeValue(emergencySlaConfigKey("autoConfirmMins")).orElse("30"));
            return configured >= 10 && configured <= 120 ? configured : 30;
        } catch (RuntimeException ex) {
            return 30;
        }
    }

    private String configKey(String key) {
        return "killswitch." + key;
    }

    private String legacyConfigKey(String key) {
        if ("staking".equals(key) || "genesis".equals(key)) {
            return "J.killswitch." + key;
        }
        return "emergency.killswitch." + key;
    }

    private String emergencyFlagConfigKey(String key) {
        return "emergency.killswitch." + key + ".emergency";
    }

    private String lastChangeConfigKey(String key) {
        return "emergency.killswitch." + key + ".lastChange";
    }

    private String autoConfirmationKey(String key, String field) {
        return "emergency.killswitch." + key + ".auto-confirm." + field;
    }

    private String emergencySlaConfigKey(String paramKey) {
        return "ops.J.emergency." + paramKey;
    }

    private String autoRuleConfigKey(String ruleId) {
        return "emergency.autorule." + ruleId;
    }

    private String broadcastGateChange(
            String switchKey,
            boolean before,
            boolean after,
            String trigger,
            String operator,
            String reason) {
        return outboxService.publish("KILL_SWITCH", switchKey, "J1_KILLSWITCH_CHANGED", Map.of(
                "switchKey", switchKey,
                "before", before,
                "after", after,
                "trigger", trigger,
                "operator", operator,
                "reason", reason,
                "occurredAt", LocalDateTime.now().toString()));
    }

    private void audit(String action, String switchKey, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("KILL_SWITCH")
                .resourceId(switchKey)
                .bizNo(switchKey)
                .actorType("ADMIN")
                .actorUsername(StringUtils.hasText(operator) ? operator.trim() : "system")
                .result("SUCCESS")
                .riskLevel("CRITICAL")
                .detail(detail)
                .build());
    }

    private void auditRejected(String action, String switchKey, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("KILL_SWITCH")
                .resourceId(switchKey)
                .bizNo(switchKey)
                .actorType("ADMIN")
                .actorUsername(StringUtils.hasText(operator) ? operator.trim() : "system")
                .result("BLOCKED")
                .riskLevel("CRITICAL")
                .detail(detail)
                .build());
    }

    private void auditCoverageBlocked(String switchKey, KillSwitchToggleRequest request, String operator, String idempotencyKey,
                                      TreasuryCoverageSnapshot coverage) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("J1_COVERAGE_RESTORE_BLOCKED")
                .resourceType("KILL_SWITCH")
                .resourceId(switchKey)
                .bizNo(switchKey)
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("BLOCKED")
                .riskLevel("CRITICAL")
                .detail(Map.of(
                        "switchKey", switchKey,
                        "coverageRatio", coverage.coverageRatio(),
                        "redlinePct", coverage.redlinePct(),
                        "valuationReliable", coverage.reliable(),
                        "redlineBreached", coverage.redlineBreached(),
                        "reason", request.reason().trim(),
                        "trigger", "manual",
                        "idempotencyKey", idempotencyKey.trim()))
                .build());
    }

    private record AutoTriggerEvidence(
            String incidentId,
            String ruleId,
            String signalValue,
            String threshold,
            LocalDateTime triggeredAt,
            LocalDateTime dueAt,
            String sourceAuditId) {}

    private record GateSeed(String key, String name, String cap, String description, String recoveryNote,
                            boolean coveragePrecheckRequired, boolean amplifies, String coverageImpactCategory,
                            String lastChange) {
    }

    private record EmergencySlaSeed(String id, String name, String description, String defaultValue,
                                    String unit, String valueType, boolean editable) {
    }

    private record AutoRuleSeed(String id, String name, String tag, String icon, List<String> condition,
                                String thresholdKey, String threshold, String valueType, String unit, String mode,
                                boolean adjustable, String refNote, String refTitle) {
    }
}
