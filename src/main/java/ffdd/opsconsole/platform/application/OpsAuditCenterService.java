package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.emergency.application.OpsKillSwitchService;

import ffdd.opsconsole.content.application.DisclosureContentHash;
import ffdd.opsconsole.content.application.LearningCourseActivationApproval;
import ffdd.opsconsole.content.application.OpsI18nLearningService;
import ffdd.opsconsole.content.domain.TrustDisclosureRepository;
import ffdd.opsconsole.content.application.OpsI18nLearningService.CourseRewardReview;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.finance.application.BankChannelOperatorPolicy;
import ffdd.opsconsole.finance.application.WithdrawalConfigApproval;
import ffdd.opsconsole.growth.application.OpsGrowthService;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.user.application.SponsorChangeService;
import ffdd.opsconsole.platform.domain.AuditReplayContext;
import ffdd.opsconsole.platform.domain.PlatformConfigItem;
import ffdd.opsconsole.platform.domain.PlatformConfigRepository;
import ffdd.opsconsole.platform.dto.AuditCenterOverview;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditConfirmCategory;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditMechanismParam;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationHistory;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationStats;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.AuditOperationTicket;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.FundEffect;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.RoleGrantsDiff;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.V8PromotionSnapshot;
import ffdd.opsconsole.platform.dto.AuditMechanismParamUpdateRequest;
import ffdd.opsconsole.platform.dto.AuditOperationDecisionRequest;
import ffdd.opsconsole.platform.dto.AuditOperationProposalRequest;
import ffdd.opsconsole.platform.dto.AuditOperationReads;
import ffdd.opsconsole.platform.dto.AuditOperationWithdrawRequest;
import ffdd.opsconsole.platform.infrastructure.AuditConfirmCategoryEntity;
import ffdd.opsconsole.platform.infrastructure.AuditObjectLockEntity;
import ffdd.opsconsole.platform.infrastructure.AuditOperationHistoryEntity;
import ffdd.opsconsole.platform.infrastructure.AuditOperationTicketEntity;
import ffdd.opsconsole.platform.mapper.AuditConfirmCategoryMapper;
import ffdd.opsconsole.platform.mapper.AuditObjectLockMapper;
import ffdd.opsconsole.platform.mapper.AuditOperationHistoryMapper;
import ffdd.opsconsole.platform.mapper.AuditOperationTicketMapper;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import ffdd.opsconsole.shared.admin.AdminIdentities.Directory;
import ffdd.opsconsole.shared.admin.AdminIdentities.Identity;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogQueryRequest;
import ffdd.opsconsole.shared.audit.AuditLogRecord;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.audit.AuditStatsBucket;
import ffdd.opsconsole.shared.audit.AuditStatsQueryRequest;
import ffdd.opsconsole.shared.audit.AuditStatsSummaryResponse;
import ffdd.opsconsole.shared.audit.A2AuditAggregate;
import ffdd.opsconsole.shared.seed.OpsReadTimeSeedPolicy;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection;
import ffdd.opsconsole.shared.exception.AppTextChineseNotAllowedException;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.device.application.MonthlyTargetPoolException;
import ffdd.opsconsole.device.application.MonthlyTargetRewardOutOfRangeException;
import ffdd.opsconsole.treasury.application.TreasuryThresholdApproval;
import ffdd.opsconsole.device.application.E2TaskPricingApproval;
import ffdd.opsconsole.device.application.HostingCenterService;
import ffdd.opsconsole.device.application.CatalogProductSeriesService;
import ffdd.opsconsole.device.application.OpsDeviceService.SkuCreateDraft;
import ffdd.opsconsole.device.application.SkuCreateRequests;
import ffdd.opsconsole.device.domain.DeviceSkuView;
import ffdd.opsconsole.growth.application.H8RewardParamApproval;
import ffdd.opsconsole.growth.application.H5GrowthApproval;
import ffdd.opsconsole.growth.gift.GiftCodeBatches;
import ffdd.opsconsole.growth.gift.GiftCodeQueries;
import ffdd.opsconsole.growth.application.H3GrowthApproval;
import ffdd.opsconsole.growth.application.H4GrowthApproval;
import ffdd.opsconsole.growth.application.H7VoucherDisposition;
import ffdd.opsconsole.risk.application.K1RiskApproval;
import ffdd.opsconsole.risk.application.K2OtpInitialApproval;
import ffdd.opsconsole.team.application.BinaryCommissionSettlementService.SettlementResult;
import ffdd.opsconsole.team.application.OpsTeamService;
import ffdd.opsconsole.team.application.TeamFundApproval;
import ffdd.opsconsole.team.application.HardwareQuotaApproval;
import ffdd.opsconsole.team.domain.F4SettlementResult;
import ffdd.opsconsole.market.application.G2G7ParamApproval;
import ffdd.opsconsole.market.application.G3MarketApproval;
import ffdd.opsconsole.market.application.G4CatalogApproval;
import ffdd.opsconsole.market.application.G4DividendApproval;
import ffdd.opsconsole.market.application.G4ParamApproval;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import ffdd.opsconsole.promotion.application.PromotionOrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

@ApplicationService
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class OpsAuditCenterService {
    private static final String GROUP_A2 = "admin_a2";
    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_APPROVED = "approved";
    private static final String STATUS_REJECTED = "rejected";
    private static final String A2_COMMAND = "A2_COMMAND";
    private static final String A2_OPERATION_PROPOSED = "A2_OPERATION_PROPOSED";
    private static final String A2_OPERATION_PROPOSAL_REUSED = "A2_OPERATION_PROPOSAL_REUSED";
    private static final String A2_OPERATION_EXECUTED = "A2_OPERATION_EXECUTED";
    private static final String F5_COMMISSION_SUSPENSION = "f5_commission_suspension";
    private static final String E4_ORDER_REFUND = "e4_order_refund";
    private static final String WITHDRAWAL_CONFIG_CHANGES = "withdrawalConfigChanges";
    private static final String APPROVAL_FAILURE_REASON = "approvalFailureReason";
    private static final String F4_BUSINESS_RESULT = "f4BusinessResult";
    private static final String LAST_F4_APPROVAL_ATTEMPT_RESULT = "lastApprovalAttemptResult";
    private static final String RESULT_SKU_ID = "resultSkuId";
    private static final String RESULT_SKU_STATUS = "resultSkuStatus";
    private static final String EXECUTED_DECISION_REASON = "即时执行·已生效(单人确认)";
    private static final Set<String> TERMINAL_STATUSES = Set.of(STATUS_APPROVED, STATUS_REJECTED, "withdrawn", "expired");
    private static final Set<String> A1_ACCOUNT_OBJECT_OPS = Set.of(
            "a1_account_update_profile", "a1_account_change_role", "a1_account_status_update",
            "a1_account_reset_2fa", "a1_account_force_logout");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static final List<OperationSeed> OPERATION_SEEDS = List.of();
    private static final List<AuditOperationHistory> DEFAULT_HISTORY = List.of();
    private static final List<AuditLogSeed> AUDIT_LOG_SEEDS = List.of();

    private static final List<AuditConfirmCategory> CONFIRM_CATEGORY_SEEDS = List.of(
            new AuditConfirmCategory("资金/资产调整", "余额调整 · 手工账单 · 储备注入 · 充值对账核销", "财务 / 超管"),
            new AuditConfirmCategory("大额资金放行", "提现放行、冻结、退款 · 充值渠道退款", "财务 / 超管"),
            new AuditConfirmCategory("参数批改", "资金健康线 · 提现参数 · 短信验证码与登录锁定 · 运营阶段调节项 · 试用关键参数", "对应模块负责人 / 超管（调高运营阶段调节项需风控或超管）"),
            new AuditConfirmCategory("风险评分规则", "评分权重和分档（启用需超管）", "超管 / 风控"),
            new AuditConfirmCategory("紧急停用", "业务紧急停用开关 · 地区访问限制", "超管"),
            new AuditConfirmCategory("账户高敏处置", "冻结 / 解冻 · 代用户查看 · 两步验证 / 密码", "风控 / 超管"),
            new AuditConfirmCategory("批量簇冻结", "关联账户组批量冻结", "风控 / 超管"),
            new AuditConfirmCategory("后台账号治理", "新建、停用、启用、改角色、重置两步验证", "超管"),
            new AuditConfirmCategory("平台配置", "功能开关 · 系统参数 · 内容发布", "超管 / 内容"));

    private final PlatformConfigRepository configRepository;
    private final AuditLogService auditLogService;
    private final OpsReadTimeSeedPolicy readTimeSeedPolicy;
    private final AuditOperationTicketMapper ticketMapper;
    private final AuditOperationHistoryMapper historyMapper;
    private final AuditConfirmCategoryMapper confirmCategoryMapper;
    private final AuditObjectLockMapper lockMapper;
    private final AuditReplayBusinessPermissionGuard replayBusinessPermissionGuard;
    @Lazy
    private final AuditReplayDispatcher replayDispatcher;
    private final A2AccessPolicy accessPolicy;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final AdminIdempotencyService idempotencyService;
    private final PromotionOrderService promotions;
    private static final java.util.Set<String> RULE_TASK_OPERATIONS =
            java.util.Set.of("e2_task_create", "e2_task_update", "e2_task_status");

    private final ffdd.opsconsole.device.application.OpsDeviceService devices;
    @Autowired
    private HostingCenterService hostingCenters;
    @Autowired
    private SponsorChangeService sponsorChanges;
    @Autowired
    private SkuCreateRequests skuCreateRequests;
    private final OpsI18nLearningService learning;
    @Autowired @Lazy
    private OpsAdminAccountService accounts;
    @Autowired
    private OpsGrowthService growth;
    @Autowired
    private GiftCodeBatches giftBatches;
    @Autowired
    private GiftCodeQueries giftQueries;
    @Autowired
    private AdminObjectDisplayNameService adminObjectDisplayNames;
    @Autowired
    private AdminIdentities adminIdentities;
    @Autowired
    private ffdd.opsconsole.team.application.AmbassadorMaterialService ambassadorMaterials;
    @Autowired
    private OpsTeamService teams;
    private final TrustDisclosureRepository trustDisclosureRepository;

    public OpsAuditCenterService(PlatformConfigRepository configRepository, AuditLogService auditLogService,
            OpsReadTimeSeedPolicy readTimeSeedPolicy, AuditOperationTicketMapper ticketMapper,
            AuditOperationHistoryMapper historyMapper, AuditConfirmCategoryMapper confirmCategoryMapper,
            AuditObjectLockMapper lockMapper, AuditReplayBusinessPermissionGuard replayBusinessPermissionGuard,
            AuditReplayDispatcher replayDispatcher, A2AccessPolicy accessPolicy,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper, AdminIdempotencyService idempotencyService) {
        this(configRepository, auditLogService, readTimeSeedPolicy, ticketMapper, historyMapper,
                confirmCategoryMapper, lockMapper, replayBusinessPermissionGuard, replayDispatcher,
                accessPolicy, objectMapper, idempotencyService, null, null, null, null);
    }

    public ApiResult<AuditCenterOverview> overview() {
        return overview(new AuditLogQueryRequest());
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationTicket> giftCodeProposal(String operationId) {
        Long viewer = A2ReplayContext.authenticatedAdminId();
        if (viewer == null) return ApiResult.fail(403, "GIFT_CODE_FORBIDDEN");
        var ticket = ticketMapper.selectActiveByOperationId(operationId);
        var command = ticket == null ? null : deserializeCommand(ticket.getCommandJson());
        if (!GiftCodeBatches.supports(command)) return ApiResult.fail(404, "GIFT_CODE_PROPOSAL_NOT_FOUND");
        return ApiResult.ok(toTicket(ticket, viewer.equals(ticketMakerId(ticket, command))));
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationTicket> proposalByIdempotencyKey(String key) {
        var reader = accessPolicy.requireOriginalKeyProposalReader();
        long actorId = reader.actorId();
        String operationId = auditLogService.findA2ProposalId(actorId, key);
        if (operationId == null) return ApiResult.fail(404, "A2_PROPOSAL_NOT_FOUND");
        AuditOperationTicketEntity ticket = ticketMapper.selectActiveByOperationId(operationId);
        if (ticket == null) return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
        AuditReplayCommand command = deserializeCommand(ticket.getCommandJson());
        if (!Long.valueOf(actorId).equals(ticketMakerId(ticket, command))) {
            return ApiResult.fail(409, "A2_MAKER_ID_UNVERIFIED");
        }
        if (!canReadOriginalKeyProposal(ticket, command, reader)) {
            return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
        }
        return ApiResult.ok(toTicket(ticket, true));
    }

    private boolean canReadOriginalKeyProposal(AuditOperationTicketEntity ticket, AuditReplayCommand command,
            A2AccessPolicy.OriginalKeyReader reader) {
        if (replayBusinessPermissionGuard.isScopedD1D2Replay(command, reader.actorId())) return false;
        if (AuditReplayBusinessPermissionGuard.isE5Restore(command)) {
            var target = AuditReplayBusinessPermissionGuard.e5RestoreTarget(command);
            var grants = reader.grants();
            return target != null && "E".equals(ticket.getSourceDomain()) && grants.contains("device_e5_write")
                    && (grants.contains("platform_a2_proposal_create") || grants.contains("platform_a2_write"))
                    && devices.canReadE5RestoreProposal(Long.parseLong(target.id()), reader.actorId());
        }
        if (SponsorChangeService.supports(command)) {
            return sponsorChanges.canView() || (reader.grants().contains("platform_a2_read")
                    && accessPolicy.canAccessTicket(ticket, reader.actorId()));
        }
        if (AuditReplayBusinessPermissionGuard.skuCreateRequestId(command) != null) {
            return accessPolicy.canRecoverOwnSkuCreate(reader)
                    || (reader.grants().contains("platform_a2_read") && canReadOwnProposal(ticket, command, reader.actorId()));
        }
        boolean pageRead = accessPolicy.canReadPageProposal(command, reader.grants());
        boolean verifiedMakerPageRead = pageRead && (A4RegistryApproval.supports(command)
                || AuditReplayBusinessPermissionGuard.isVRankOverride(command));
        boolean existingRead = reader.access() != A2AccessPolicy.OriginalKeyAccess.WRITE_ONLY
                && (reader.access() != A2AccessPolicy.OriginalKeyAccess.BUSINESS_PAGE || pageRead)
                && (verifiedMakerPageRead || canReadOwnProposal(ticket, command, reader.actorId()));
        return existingRead || accessPolicy.canRecoverOwnWriteProposal(ticket, command, reader);
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationTicket> ownF3ProposalByOperationId(String operationId) {
        long actorId = accessPolicy.requireF3ProposalReader();
        if (!StringUtils.hasText(operationId)) return ApiResult.fail(400, "operationId is required");
        String originalId = operationId.trim();
        var ticket = ticketMapper.selectActiveByOperationId(originalId);
        if (ticket == null || !originalId.equals(ticket.getOperationId())) {
            return ApiResult.fail(404, "A2_PROPOSAL_NOT_FOUND");
        }
        var command = deserializeCommand(ticket.getCommandJson());
        if (!Long.valueOf(actorId).equals(ticketMakerId(ticket, command))
                || !accessPolicy.canAccessOwnF3Proposal(command, actorId)) {
            return ApiResult.fail(404, "A2_PROPOSAL_NOT_FOUND");
        }
        return ApiResult.ok(toTicket(ticket, true, actorId));
    }

    // Keep repeated viewer reads in this overview's MyBatis session. Decisions still check each ticket.
    @Transactional(readOnly = true)
    public ApiResult<AuditCenterOverview> overview(AuditLogQueryRequest filter) {
        ensureSeedData();
        Map<String, PlatformConfigItem> configs = loadConfigMap(List.of(GROUP_A2));
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var visible = visibleTickets(ticketRows(filter, ownOnly), ownOnly);
        Map<Long, String> displayNames = objectDisplayNames(visible.stream().map(ViewerTicket::row).toList());
        Directory directory = adminIdentities.load();
        List<AuditOperationTicket> tickets = visible.stream().map(ticket -> toTicket(ticket, displayNames, directory))
                .sorted(Comparator.comparing(ticket -> !(STATUS_PENDING.equals(ticket.status()) && ticket.sos()
                        && OpsKillSwitchService.RESTORE_OPERATION.equals(ticket.operationCode()))))
                .toList();
        List<AuditOperationHistory> history = history(tickets, visible, directory);
        List<AuditLogRecord> logs = recentLogs(filter);
        AuditLogQueryRequest aggregateFilter = calendarTodayFilter(filter);
        List<A2AuditAggregate> aggregates = auditLogService.aggregate(aggregateFilter);
        AuditStatsSummaryResponse todaySummary = filteredSummary(aggregateFilter, aggregates);
        return ApiResult.ok(new AuditCenterOverview(
                stats(tickets, history, todaySummary),
                tickets,
                history,
                mechanismParams(configs),
                confirmCategories(),
                logs,
                todaySummary,
                filteredTopActions(aggregates)));
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.PendingSummary> pendingSummary(AuditLogQueryRequest request) {
        var filter = accessPolicy.constrain(request);
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var pending = operationIndex(filter, ownOnly, STATUS_PENDING, null, null, true);
        int sosCount = (int) pending.stream().filter(row -> isTrue(row.getSos())).count();
        var visible = operationPage(pending, 0, 20, filter, ownOnly);
        var names = objectDisplayNames(visible.stream().map(ViewerTicket::row).toList());
        Directory directory = adminIdentities.load();
        Long viewer = A2ReplayContext.authenticatedAdminId();
        var items = visible.stream().map(ticket -> {
            var row = ticket.row();
            var command = deserializeCommand(row.getCommandJson());
            return new AuditOperationReads.PendingItem(row.getOperationId(), row.getAction(), row.getObjectText(),
                    objectDisplayName(row, command, names), row.getOperatorName(), row.getOperatorRole(), row.getOperationType(),
                    !isRoleGrantsCommand(command) && isTrue(row.getAmplifies()), isTrue(row.getSos()),
                    row.getCreatedAt() == null ? row.getTimeLabel() : row.getCreatedAt().format(ISO), ticket.mine(),
                    roleGateText(row.getRoleGate(), command), STATUS_PENDING, ticketMetadata(row, command).operationCode(),
                    ruleTaskAction(command), retiredOperation(command),
                    approvalQualificationForViewer(row, command, ticket.makerId(), viewer).getCode() == 0,
                    decisionQualification(row, command, ticket.makerId(), viewer, false).getCode() == 0,
                    ticket.operatorIdentity(directory), directory.byId(a1AccountObjectId(row, command)), proposedAlias(command));
        }).toList();
        return ApiResult.ok(new AuditOperationReads.PendingSummary(pending.size(), sosCount, Instant.now().toString(), items));
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.Bell> bell(AuditLogQueryRequest request) {
        var filter = accessPolicy.constrain(request);
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var pending = operationIndex(filter, ownOnly, STATUS_PENDING, null, null, true, true);
        if (pending.isEmpty()) return ApiResult.ok(new AuditOperationReads.Bell(0, null));
        // Keep the overview's SOS/ID ordering for tickets with identical submission times.
        var oldest = pending.stream().min(Comparator.comparing(AuditOperationTicketEntity::getCreatedAt)).orElseThrow();
        var visible = operationPage(List.of(oldest), 0, 1, filter, ownOnly);
        Directory directory = adminIdentities.load();
        var ticket = pageTickets(visible, directory).get(0);
        // The generic identity projection only visits gift batches under records, ticket or operationQueue.
        var batch = ticket.giftCodeBatch();
        if (batch != null) {
            for (String field : List.of("maker", "checker")) {
                batch.put(field + "Identity", directory.resolveActor((Number) batch.get(field + "Id"),
                        (String) batch.get(field), oldest.getCreatedAt()));
            }
        }
        return ApiResult.ok(new AuditOperationReads.Bell(pending.size(), ticket));
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.PendingPage> pendingPage(AuditLogQueryRequest request, int pageNum,
            int pageSize, String queueType, String queueRole, String linkedObject, String locateId) {
        var filter = accessPolicy.constrain(request);
        var scope = accessPolicy.current();
        var pending = operationIndex(filter, scope.ownActorOnly(), STATUS_PENDING, null, null, true, true);
        var makers = scope.ownActorOnly() ? Map.<String, Long>of() : auditedMakers(pending);
        Long viewer = A2ReplayContext.authenticatedAdminId();
        Directory directory = adminIdentities.load();
        var account = directory.byId(viewer);
        var roles = switch (queueRole) {
            case "all" -> List.<String>of();
            case "财务" -> List.of("财务", "finance");
            case "风控" -> List.of("风控", "risk");
            case "增长" -> List.of("增长", "growth");
            case "内容" -> List.of("内容", "content");
            case "客服" -> List.of("客服", "support");
            case "超管" -> List.of("超管", "总管理员", "superadmin", "super_admin", "super admin");
            default -> List.of(queueRole.toLowerCase(Locale.ROOT));
        };
        int mine = 0, sos = 0, fund = 0;
        var rows = new java.util.ArrayList<AuditOperationTicketEntity>();
        for (var row : pending) {
            var command = deserializeCommand(row.getCommandJson());
            String type = queueTypeOf(row);
            boolean urgent = isTrue(row.getSos());
            // The legacy login match affects only the PC counter, never visibility or decision rights.
            if (scope.ownActorOnly() || viewer != null && viewer.equals(ticketMakerId(row, command, makers.get(row.getOperationId())))
                    || !GiftCodeBatches.supports(command) && account != null && StringUtils.hasText(account.account())
                    && account.account().equals(row.getOperatorName().trim())) mine++;
            if (urgent) sos++;
            if ("fund".equals(type)) fund++;
            if (!"all".equals(queueType) && !queueType.equals(type) && !("sos".equals(queueType) && urgent)) continue;
            var role = row.getOperatorRole().trim().toLowerCase(Locale.ROOT);
            if (!roles.isEmpty() && roles.stream().noneMatch(role::contains)) continue;
            if (StringUtils.hasText(linkedObject) && !linkedObject.equals(row.getObjectText())) {
                if (!SponsorChangeService.supports(command) || command.params() == null) continue;
                JsonNode snapshot = objectMapper.valueToTree(command.params().get("sponsorChangeSnapshot"));
                if (snapshot.has("preview") && sponsorChanges.canView()) snapshot = snapshot.path("preview");
                if (!linkedObject.equals(snapshot.path("newSponsor").path("userNo").asText(null))) continue;
            }
            rows.add(row);
        }
        rows.sort(Comparator.comparingInt(row -> isTrue(row.getSos()) ? 0 : "fund".equals(queueTypeOf(row)) ? 1 : 2));
        int size = pageSize < 1 ? 10 : Math.min(pageSize, 100);
        int number = locatedPage(rows, pageNum, size, locateId);
        var visible = operationPage(rows, (number - 1L) * size, size, filter, scope.ownActorOnly());
        var records = pageTickets(visible, directory);
        return ApiResult.ok(new AuditOperationReads.PendingPage(rows.size(), number, size, records,
                pending.size(), mine, sos, fund));
    }

    private String queueTypeOf(AuditOperationTicketEntity row) {
        String type = row.getOperationType().trim().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "fund", "acct", "sos" -> type;
            default -> "param";
        };
    }

    private int locatedPage(List<AuditOperationTicketEntity> rows, int requested, int size, String locateId) {
        if (StringUtils.hasText(locateId)) {
            for (int i = 0; i < rows.size(); i++) {
                if (locateId.equals(rows.get(i).getOperationId())) return i / size + 1;
            }
        }
        return Math.max(1, Math.min(requested, (rows.size() - 1) / size + 1));
    }

    private List<AuditOperationTicket> pageTickets(List<ViewerTicket> visible, Directory directory) {
        var names = objectDisplayNames(visible.stream().map(ViewerTicket::row).toList());
        return visible.stream().map(ticket -> toTicket(ticket, names, directory)).toList();
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.HistoryPage> historyPage(AuditLogQueryRequest request, int pageNum,
            int pageSize, String locateId) {
        var filter = accessPolicy.constrain(request);
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var index = operationIndex(filter, ownOnly, null, null, null, false);
        // A terminal ticket wins over its archived history. Only a non-terminal ticket needs a fallback.
        var pending = index.stream().filter(row -> STATUS_PENDING.equals(status(row.getStatus())))
                .map(AuditOperationTicketEntity::getOperationId).toList();
        var legacy = pending.isEmpty() ? List.<AuditOperationHistoryEntity>of() : historyMapper.selectList(
                new LambdaQueryWrapper<AuditOperationHistoryEntity>().eq(AuditOperationHistoryEntity::getIsDeleted, 0)
                        .in(AuditOperationHistoryEntity::getOperationId, pending)
                        .orderByDesc(AuditOperationHistoryEntity::getId));
        var fallbackTime = LocalDateTime.now();
        var times = new LinkedHashMap<String, LocalDateTime>();
        for (var row : index) {
            if (TERMINAL_STATUSES.contains(status(row.getStatus()))) {
                times.put(row.getOperationId(), row.getDecidedAt() == null ? fallbackTime : row.getDecidedAt());
            }
        }
        for (var row : legacy) {
            times.putIfAbsent(row.getOperationId(), row.getCreatedAt() == null ? parseHistoryTime(row.getTimeLabel()) : row.getCreatedAt());
        }
        var rows = index.stream().filter(row -> times.containsKey(row.getOperationId()))
                .sorted(Comparator.comparing((AuditOperationTicketEntity row) -> times.get(row.getOperationId())).reversed()
                        .thenComparing(AuditOperationTicketEntity::getOperationId, Comparator.reverseOrder()))
                .toList();
        int size = pageSize < 1 ? 4 : Math.min(pageSize, 100);
        int number = locatedPage(rows, pageNum, size, locateId);
        var visible = operationPage(rows, (number - 1L) * size, size, filter, ownOnly);
        Directory directory = adminIdentities.load();
        var records = pageTickets(visible, directory);
        return ApiResult.ok(new AuditOperationReads.HistoryPage(rows.size(), number, size, records,
                history(records, visible, directory, legacy, fallbackTime)));
    }

    @Transactional(readOnly = true)
    public ApiResult<PageResult<AuditOperationTicket>> operations(AuditLogQueryRequest request, String status,
            String operationCode, String objectId, int pageNum, int pageSize) {
        String state = StringUtils.hasText(status) ? status.trim().toLowerCase(Locale.ROOT) : null;
        if ("all".equals(state)) state = null;
        if (state != null && !STATUS_PENDING.equals(state) && !TERMINAL_STATUSES.contains(state)) {
            return ApiResult.fail(422, "A2_OPERATION_STATUS_INVALID");
        }
        int number = Math.max(1, pageNum);
        int size = pageSize < 1 ? 20 : Math.min(100, pageSize);
        var filter = accessPolicy.constrain(request);
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var index = operationIndex(filter, ownOnly, state, operationCode, objectId, true);
        var visible = operationPage(index, (number - 1L) * size, size, filter, ownOnly);
        var names = objectDisplayNames(visible.stream().map(ViewerTicket::row).toList());
        Directory directory = adminIdentities.load();
        var records = visible.stream().map(ticket -> toTicket(ticket, names, directory)).toList();
        return ApiResult.ok(new PageResult<>(index.size(), number, size, records));
    }

    // Resolve the same domains, legacy maker evidence and SOS priority before counting or slicing.
    // Most reads need neither command snapshots nor any before/after payload to select the page.
    private List<AuditOperationTicketEntity> operationIndex(AuditLogQueryRequest filter, boolean ownOnly,
            String state, String operationCode, String objectId, boolean queue) {
        return operationIndex(filter, ownOnly, state, operationCode, objectId, queue, false);
    }

    private List<AuditOperationTicketEntity> operationIndex(AuditLogQueryRequest filter, boolean ownOnly,
            String state, String operationCode, String objectId, boolean queue, boolean activePending) {
        String code = StringUtils.hasText(operationCode) ? operationCode.trim() : null;
        String target = StringUtils.hasText(objectId) ? objectId.trim() : null;
        String command = ownOnly || code != null || activePending ? "command_json"
                : queue ? "IF(sos = 1, command_json, NULL) AS command_json" : "NULL AS command_json";
        var query = new QueryWrapper<AuditOperationTicketEntity>()
                .select("id", "operation_id", "status", "operation_type", "sos", "source_domain",
                        "action", "object_text", "operator_name", "operator_role", "created_at", "decided_at", command)
                .eq("is_deleted", 0).eq(target != null, "object_text", target);
        // Legacy blank or unrecognised statuses are pending in the full overview.
        if (STATUS_PENDING.equals(state)) query.notIn("status", TERMINAL_STATUSES);
        else if (state != null) query.eq("LOWER(TRIM(status))", state);
        if (code != null) query.apply("CASE WHEN JSON_VALID(command_json) THEN "
                + "LOWER(JSON_UNQUOTE(JSON_EXTRACT(command_json, '$.op'))) = LOWER({0}) ELSE FALSE END", code);
        if (queue) query.orderByDesc("created_at", "id");
        var rows = ticketMapper.selectList(query).stream()
                .filter(row -> matches(row, filter, ownOnly))
                .filter(row -> target == null || target.equals(row.getObjectText()))
                .filter(row -> state == null || state.equals(status(row.getStatus()))).toList();
        if (ownOnly) rows = visibleTickets(rows, true).stream().map(ViewerTicket::row).toList();
        if (!queue) return rows;
        var urgent = new java.util.ArrayList<AuditOperationTicketEntity>();
        var normal = new java.util.ArrayList<AuditOperationTicketEntity>();
        for (var row : rows) {
            boolean sos = isTrue(row.getSos()) && STATUS_PENDING.equals(status(row.getStatus()));
            String op = activePending || code != null || sos
                    ? ticketMetadata(row, deserializeCommand(row.getCommandJson())).operationCode() : null;
            if (activePending && "l5_task_approve".equals(op)) continue;
            if (code != null && !code.equals(op)) continue;
            if (sos && OpsKillSwitchService.RESTORE_OPERATION.equals(op)) urgent.add(row);
            else normal.add(row);
        }
        if (urgent.isEmpty()) return normal;
        urgent.addAll(normal);
        return urgent;
    }

    private List<ViewerTicket> operationPage(List<AuditOperationTicketEntity> index, long offset, int size,
            AuditLogQueryRequest filter, boolean ownOnly) {
        if (offset >= index.size()) return List.of();
        var ids = index.subList((int) offset, (int) Math.min(index.size(), offset + size))
                .stream().map(AuditOperationTicketEntity::getId).toList();
        var byId = ticketMapper.selectList(new LambdaQueryWrapper<AuditOperationTicketEntity>()
                        .eq(AuditOperationTicketEntity::getIsDeleted, 0)
                        .in(AuditOperationTicketEntity::getId, ids))
                .stream().filter(row -> matches(row, filter, ownOnly))
                .collect(Collectors.toMap(AuditOperationTicketEntity::getId, row -> row));
        return visibleTickets(ids.stream().map(byId::get).filter(Objects::nonNull).toList(), ownOnly);
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.Detail> operation(String operationId) {
        var filter = accessPolicy.constrain(new AuditLogQueryRequest());
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var row = accessPolicy.operationForAccess(operationId);
        if (row == null || !matches(row, filter, ownOnly)) return ApiResult.fail(404, "A2_OPERATION_NOT_FOUND");
        var visible = visibleTickets(List.of(row), ownOnly);
        if (visible.isEmpty()) return ApiResult.fail(404, "A2_OPERATION_NOT_FOUND");
        var viewer = visible.get(0);
        Directory directory = adminIdentities.load();
        var ticket = toTicket(viewer, objectDisplayNames(List.of(row)), directory);
        return ApiResult.ok(new AuditOperationReads.Detail(ticket, operationHistory(row, ticket, directory)));
    }

    // Match history()'s terminal-ticket precedence without loading unrelated history or decision actors.
    private List<AuditOperationHistory> operationHistory(AuditOperationTicketEntity row, AuditOperationTicket ticket,
            Directory directory) {
        boolean terminal = TERMINAL_STATUSES.contains(ticket.status());
        var actors = terminal ? decisionActors(List.of(row), directory) : Map.<String, DecisionActor>of();
        String action = ticket.action();
        String state = ticket.status();
        String time;
        String note;
        if (terminal) {
            time = (row.getDecidedAt() == null ? LocalDateTime.now() : row.getDecidedAt()).format(ISO);
            note = "原因:" + (StringUtils.hasText(row.getDecisionReason()) ? row.getDecisionReason() : row.getReason())
                    + (ticket.approvalFailureReason() == null ? "" : " · 复核失败:" + ticket.approvalFailureReason());
        } else {
            var history = historyMapper.selectOne(new LambdaQueryWrapper<AuditOperationHistoryEntity>()
                    .eq(AuditOperationHistoryEntity::getIsDeleted, 0)
                    .eq(AuditOperationHistoryEntity::getOperationId, ticket.id())
                    .orderByDesc(AuditOperationHistoryEntity::getId).last("LIMIT 1"));
            if (history == null || !ticket.id().equals(history.getOperationId())) return List.of();
            action = history.getAction();
            state = status(history.getStatus());
            time = history.getCreatedAt() == null ? history.getTimeLabel() : history.getCreatedAt().format(ISO);
            note = history.getNote();
        }
        return List.of(new AuditOperationHistory(ticket.id(), action, ticket.ruleTaskAction(), state,
                executionChain(ticket.id(), ticket.operator(), state, actors), time, note, ticket.operationCode(),
                ticket.sponsorChangeSnapshot(), ticket.sponsorChangeResult(), ticket.staleReasons(),
                terminal ? ticket.operatorIdentity() : null, handlerIdentity(actors, ticket.id())));
    }

    @Transactional(readOnly = true)
    public ApiResult<AuditOperationReads.OverviewSummary> overviewSummary(AuditLogQueryRequest request) {
        var filter = accessPolicy.constrain(request);
        ensureSeedData();
        var rows = operationIndex(filter, accessPolicy.current().ownActorOnly(), null, null, null, false);
        var pending = rows.stream().filter(row -> STATUS_PENDING.equals(status(row.getStatus())))
                .map(AuditOperationTicketEntity::getOperationId).toList();
        // Terminal tickets already supply their outcome. Only non-terminal tickets can need legacy history.
        Map<String, String> fallback = pending.isEmpty() ? Map.of() : historyMapper.selectList(
                        new LambdaQueryWrapper<AuditOperationHistoryEntity>()
                                .select(AuditOperationHistoryEntity::getOperationId, AuditOperationHistoryEntity::getStatus)
                                .eq(AuditOperationHistoryEntity::getIsDeleted, 0)
                                .in(AuditOperationHistoryEntity::getOperationId, pending)
                                .orderByDesc(AuditOperationHistoryEntity::getId))
                .stream().collect(Collectors.toMap(AuditOperationHistoryEntity::getOperationId,
                        row -> status(row.getStatus()), (latest, older) -> latest));
        int fund = 0, sos = 0, approved = 0, rejected = 0, expired = 0, withdrawn = 0;
        for (var row : rows) {
            String state = status(row.getStatus());
            if (STATUS_PENDING.equals(state)) {
                if ("fund".equals(row.getOperationType())) fund++;
                if (isTrue(row.getSos())) sos++;
                state = fallback.getOrDefault(row.getOperationId(), STATUS_PENDING);
            }
            switch (state) {
                case STATUS_APPROVED -> approved++;
                case STATUS_REJECTED -> rejected++;
                case "expired" -> expired++;
                case "withdrawn" -> withdrawn++;
            }
        }
        var todayFilter = calendarTodayFilter(filter);
        var today = filteredSummary(todayFilter, auditLogService.aggregate(todayFilter));
        var stats = new AuditOperationStats(pending.size(), fund, sos, today.getTotal(), approved, rejected, expired, withdrawn);
        return ApiResult.ok(new AuditOperationReads.OverviewSummary(stats,
                mechanismParams(loadConfigMap(List.of(GROUP_A2))), confirmCategories(), today));
    }

    public record VisibleFinanceProposal(String operationId, AuditReplayCommand command, JsonNode withdrawalConfigChanges) {}

    /** The same grant and row scope as the A2 overview. Only D5 and D7 switch readers use this projection. */
    @Transactional(readOnly = true)
    public List<VisibleFinanceProposal> visiblePendingFinanceProposals() {
        if (!A2ReplayContext.hasAuthority("platform_a2_read")) return List.of();
        boolean ownOnly = accessPolicy.current().ownActorOnly();
        var query = new AuditLogQueryRequest();
        query.setDomain("D");
        var filter = accessPolicy.constrain(query);
        var rows = ticketMapper.selectList(new LambdaQueryWrapper<AuditOperationTicketEntity>()
                        .eq(AuditOperationTicketEntity::getIsDeleted, 0)
                        .eq(AuditOperationTicketEntity::getStatus, STATUS_PENDING)
                        .orderByDesc(AuditOperationTicketEntity::getCreatedAt)
                        .orderByDesc(AuditOperationTicketEntity::getId))
                .stream().filter(row -> matches(row, filter, ownOnly)).toList();
        return visibleTickets(rows, ownOnly).stream().map(ticket -> {
            var command = deserializeCommand(ticket.row().getCommandJson());
            return new VisibleFinanceProposal(ticket.row().getOperationId(), command, withdrawalConfigChanges(ticket.row(), command));
        }).toList();
    }

    private List<ViewerTicket> visibleTickets(List<AuditOperationTicketEntity> rows, boolean ownOnly) {
        Long viewer = A2ReplayContext.authenticatedAdminId();
        var auditedMakers = auditedMakers(rows);
        return rows.stream().map(row -> {
                    Long audited = auditedMakers.get(row.getOperationId());
                    Long maker = ticketMakerId(row, deserializeCommand(row.getCommandJson()), audited);
                    return new ViewerTicket(row, viewer != null && viewer.equals(maker), maker, audited == null);
                }).filter(ticket -> !ownOnly || ticket.mine()).toList();
    }

    public int pendingOperationCountByActionMarker(String marker) {
        if (!StringUtils.hasText(marker)) {
            return 0;
        }
        ensureSeedData();
        String normalizedMarker = marker.trim();
        return (int) ticketMapper.selectList(new LambdaQueryWrapper<AuditOperationTicketEntity>()
                        .eq(AuditOperationTicketEntity::getIsDeleted, 0)
                        .eq(AuditOperationTicketEntity::getStatus, STATUS_PENDING))
                .stream()
                .filter(ticket -> ticket.getAction() != null && ticket.getAction().contains(normalizedMarker))
                .count();
    }

    /** A1 pending count by canonical command, not action text or the normalized source-domain letter. */
    public int pendingA1OperationCount() {
        ensureSeedData();
        return ticketMapper.countPendingA1Commands();
    }

    public ApiResult<AuditOperationTicket> approve(
            String idempotencyKey, String operationId, AuditOperationDecisionRequest request) {
        return idempotentTicket("APPROVE:" + operationId, idempotencyKey, request,
                () -> decide(idempotencyKey, operationId, request, STATUS_APPROVED, "A2_OPERATION_APPROVED"));
    }

    public ApiResult<AuditOperationTicket> reject(
            String idempotencyKey, String operationId, AuditOperationDecisionRequest request) {
        return idempotentTicket("REJECT:" + operationId, idempotencyKey, request,
                () -> decide(idempotencyKey, operationId, request, STATUS_REJECTED, "A2_OPERATION_REJECTED"));
    }

    public boolean canWithdrawOperation(String operationId) {
        var ticket = accessPolicy.operationForAccess(operationId);
        if (ticket == null) return false;
        var command = deserializeCommand(ticket.getCommandJson());
        if (!isV8Promotion(command)) {
            var actorId = A2ReplayContext.authenticatedAdminId();
            return actorId != null && !replayBusinessPermissionGuard.isScopedD1D2Replay(command, actorId)
                    && A2ReplayContext.hasAuthority("platform_a2_proposal_create") && accessPolicy.canAccessTicket(ticket);
        }
        return canAccessWithdrawal(ticket, command, ticketMakerId(ticket, command),
                A2ReplayContext.authenticatedAdminId());
    }

    private boolean isV8Promotion(AuditReplayCommand command) {
        return AuditReplayBusinessPermissionGuard.isVRankOverride(command) && command.params() != null
                && "V8".equalsIgnoreCase(Objects.toString(command.params().get("targetV"), "").trim())
                && "promote".equalsIgnoreCase(Objects.toString(command.params().get("direction"), "").trim());
    }

    private boolean canAccessWithdrawal(AuditOperationTicketEntity ticket, AuditReplayCommand command,
            Long makerId, Long actorId) {
        if (actorId == null) return false;
        if (isV8Promotion(command)) {
            return actorId.equals(makerId) && accessPolicy.canWithdrawV8Proposal(actorId);
        }
        return A2ReplayContext.hasAuthority("platform_a2_proposal_create")
                && accessPolicy.canAccessTicket(ticket, makerId);
    }

    public ApiResult<AuditOperationTicket> withdraw(
            String idempotencyKey, String operationId, AuditOperationWithdrawRequest request) {
        return idempotentTicket("WITHDRAW:" + operationId, idempotencyKey, request,
                () -> decide(idempotencyKey, operationId,
                        request == null ? null : new AuditOperationDecisionRequest(request.reason(), request.operator()),
                        "withdrawn", "A2_OPERATION_WITHDRAWN",
                        request == null ? null : request.expectedStatus(), true));
    }

    public ApiResult<AuditOperationTicket> createProposal(String idempotencyKey, AuditOperationProposalRequest request) {
        var command = request == null ? null : request.command();
        if (command != null && "A".equalsIgnoreCase(command.domain()) && "a1_account_create".equals(command.op())) {
            var permission = replayBusinessPermissionGuard.validateAccountCreateMaker();
            if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
        }
        if (SponsorChangeService.supports(command)) {
            var permission = replayBusinessPermissionGuard.validateProposal(command);
            if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
        }
        SkuCreateDraft draft = null;
        if (StringUtils.hasText(idempotencyKey) && AuditReplayBusinessPermissionGuard.isSkuCreate(command)
                && command.params() != null && command.params().containsKey("createRequestId")) {
            var permission = replayBusinessPermissionGuard.validateProposal(command);
            if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
            try {
                draft = devices.skuCreateDraft(command);
            } catch (BizException ex) {
                return ApiResult.fail(ex.getCode(), ex.getMessage());
            }
            var target = AuditReplayBusinessPermissionGuard.skuCreateTarget(draft.createRequestId());
            var supplied = request.target();
            if (supplied == null || !target.equals(new AuditLockTarget(supplied.domain(), supplied.type(),
                    Objects.toString(supplied.id(), "").toLowerCase(Locale.ROOT)))
                    || !Objects.equals(draft.name(), normalizeText(request.obj()))
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return fail(OpsErrorCode.VALIDATION_FAILED, "A2_TARGET_MISMATCH");
            }
        }
        SkuCreateDraft createDraft = draft;
        return idempotentTicket("PROPOSE", idempotencyKey, request, createDraft,
                () -> createProposalOnce(idempotencyKey, request, createDraft));
    }

    private ApiResult<AuditOperationTicket> createProposalOnce(String idempotencyKey, AuditOperationProposalRequest request,
            SkuCreateDraft createDraft) {
        ensureSeedData();
        String authenticatedOperator = AdminActorResolver.resolve(request == null ? null : request.operator());
        ApiResult<AuditOperationTicket> guard = requireMutation(idempotencyKey,
                request == null ? null : request.reason(),
                authenticatedOperator);
        if (guard != null) {
            return guard;
        }
        String operationType;
        String action;
        String objectText;
        String beforeValue;
        String afterValue;
        String operator;
        String operatorRole;
        String roleGate;
        String reason;
        String sourceDomain;
        boolean e5Restore = AuditReplayBusinessPermissionGuard.isE5Restore(request.command());
        try {
            operationType = e5Restore ? "fund" : normalizeOperationType(request.type());
            action = e5Restore ? "撤销回收" : normalizeLimitedText(request.action(), "ACTION_REQUIRED", 160);
            objectText = e5Restore ? "—" : normalizeLimitedText(request.obj(), "OBJECT_REQUIRED", 255);
            boolean serverReview = e5Restore || isSkuReviewCommand(request.command()) || isHostingCenterCommand(request.command());
            beforeValue = serverReview ? "完整旧值" : normalizeOptionalText(request.beforeValue(), "—", 128);
            afterValue = serverReview ? "完整新值" : normalizeOptionalText(request.afterValue(), "—", 128);
            operator = normalizeLimitedText(authenticatedOperator, "OPERATOR_REQUIRED", 128);
            operatorRole = normalizeOptionalText(request.operatorRole(), "operator", 32);
            roleGate = normalizeOptionalText(request.roleGate(), "超管", 255);
            reason = normalizeLimitedText(request.reason(), "REASON_REQUIRED", 512);
            if (TreasuryThresholdApproval.bankRun(request.command()) && reason.length() == 512
                    && Character.isHighSurrogate(reason.charAt(511))) {
                reason = reason.substring(0, 511);
            }
            sourceDomain = normalizeOptionalText(request.sourceDomain(), "A2", 32);
        } catch (IllegalArgumentException ex) {
            return fail(OpsErrorCode.VALIDATION_FAILED, ex.getMessage());
        }

        AuditOperationTicketEntity ticket = new AuditOperationTicketEntity();
        ticket.setOperationId(nextOperationId());
        ticket.setAction(action);
        ticket.setObjectText(objectText);
        ticket.setBeforeValue(beforeValue);
        ticket.setAfterValue(afterValue);
        ticket.setOperatorName(operator);
        ticket.setOperatorRole(operatorRole);
        ticket.setOperationType(operationType);
        ticket.setAmplifies(Boolean.TRUE.equals(request.amplifies()) ? 1 : 0);
        ticket.setSos(Boolean.TRUE.equals(request.sos()) || "sos".equals(operationType) ? 1 : 0);
        ticket.setTimeLabel("刚刚");
        ticket.setMine(0);
        ticket.setRoleGate(normalizeRoleGate(roleGate));
        ticket.setReason(reason);
        ticket.setStatus(STATUS_PENDING);
        ticket.setSourceDomain(normalizeDomain(sourceDomain));
        ticket.setIsDeleted(0);
        // 存回放指令(供 approve 时回放执行)
        ApiResult<AuditReplayCommand> canonicalCommand =
                replayBusinessPermissionGuard.bindProposalCommand(request);
        if (canonicalCommand.getCode() != 0) {
            return ApiResult.fail(canonicalCommand.getCode(), canonicalCommand.getMessage());
        }
        AuditReplayCommand command = canonicalCommand.getData();
        ApiResult<Void> businessPermission = replayBusinessPermissionGuard.validateProposal(command);
        if (businessPermission.getCode() != 0) {
            return ApiResult.fail(businessPermission.getCode(), businessPermission.getMessage());
        }
        devices.requireScopedCommandTarget(command, A2ReplayContext.authenticatedAdminId());
        if (AuditReplayBusinessPermissionGuard.isSkuCreate(command)) {
            if (createDraft == null) return fail(OpsErrorCode.VALIDATION_FAILED, "SKU_CREATE_REQUEST_ID_REQUIRED");
            String requestId = createDraft.createRequestId();
            long maker = A2ReplayContext.authenticatedAdminId();
            var draft = skuCreateRequests.claim(maker, requestId, createDraft.businessHash());
            if (draft.operationId() != null) {
                return reuseSkuCreateProposal(draft, idempotencyKey, operator);
            }
            if (draft.resultSkuId() != null) return ApiResult.fail(409, "SKU_CREATE_REQUEST_CONFLICT");
            Map<String, Object> params = new LinkedHashMap<>(command.params());
            params.remove("skuId");
            params.put("createRequestId", requestId);
            command = new AuditReplayCommand(command.domain(), command.op(), params);
        }
        ApiResult<AuditReplayBusinessPermissionGuard.DelegatedProposalDescriptor> proposalContext =
                replayBusinessPermissionGuard.validateProposalContext(request, command);
        if (proposalContext.getCode() != 0) {
            return ApiResult.fail(proposalContext.getCode(), proposalContext.getMessage());
        }
        AuditReplayBusinessPermissionGuard.DelegatedProposalDescriptor descriptor = proposalContext.getData();
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        AuditLockTarget target = request.target();
        if (command != null && "A".equals(command.domain()) && "a1_account_create".equals(command.op())
                && command.params() != null && command.params().get("alias") != null) {
            String username = Objects.toString(command.params().get("username"), "").trim().toLowerCase(Locale.ROOT);
            if (username.isBlank() || !new AuditLockTarget("A", "account", username).equals(target)
                    || !username.equals(objectText) || (request.targets() != null && !request.targets().isEmpty())) {
                return fail(OpsErrorCode.VALIDATION_FAILED, "A2_TARGET_MISMATCH");
            }
        }
        if (A2ReplayContext.isAvatarCommand(command)) {
            var expectedTarget = A2ReplayContext.avatarTarget(command);
            if ("a1_account_create".equals(command.op()) && target != null && target.id() != null)
                target = new AuditLockTarget(target.domain(), target.type(), target.id().trim().toLowerCase(Locale.ROOT));
            if (expectedTarget == null || !expectedTarget.equals(target)
                    || (request.targets() != null && !request.targets().isEmpty()))
                return fail(OpsErrorCode.VALIDATION_FAILED, "A2_AVATAR_TARGET_MISMATCH");
            target = expectedTarget;
            ticket.setObjectText(expectedTarget.id());
            sourceDomain = "A";
            ticket.setSourceDomain(sourceDomain);
        }
        if (command != null && "A".equals(command.domain())
                && ("a1_account_create".equals(command.op()) || "a1_account_update_profile".equals(command.op()))) {
            var review = accounts.reviewDisplayNameProposal(command);
            if (review.getCode() != 0) return ApiResult.fail(review.getCode(), review.getMessage());
        }
        if (descriptor != null) {
            boolean j1Restore = OpsKillSwitchService.isRestoreCommand(command);
            boolean e1ReleaseRule = AuditReplayBusinessPermissionGuard.isE1ReleaseRuleOperation(command);
            boolean e1CatalogChange = AuditReplayBusinessPermissionGuard.isE1CatalogChangeOperation(command);
            boolean superAdminProposal = j1Restore || "A1".equals(descriptor.sourceDomain())
                    || superAdminProposalCommand(command) || A4RegistryApproval.supports(command)
                    || AuditReplayBusinessPermissionGuard.isE4Refund(command) || e5Restore;
            ticket.setAction(descriptor.action());
            String descriptorObjectId = descriptor.objectId();
            if ("F".equalsIgnoreCase(command.domain()) && "f_config_batch".equalsIgnoreCase(command.op())
                    && descriptorObjectId.length() > 255) {
                descriptorObjectId = "F.batch:" + sha256(descriptorObjectId);
            }
            ticket.setObjectText(descriptorObjectId);
            ticket.setBeforeValue(H4GrowthApproval.supports(command) ? "H4 original configuration: " + descriptor.objectId() : descriptor.beforeValue());
            ticket.setAfterValue(H4GrowthApproval.supports(command) ? "H4 proposed configuration: " + command.op() : descriptor.afterValue());
            if (j1Restore) {
                ticket.setOperatorRole(normalizeOptionalText(accessPolicy.current().roleCode(), "运营员", 32));
            } else if (AuditReplayBusinessPermissionGuard.isE4Refund(command) || e5Restore) {
                ticket.setOperatorRole(accessPolicy.authenticatedOperatorRoleLabel());
            } else if (H7VoucherDisposition.isOperation(command) || GiftCodeBatches.supports(command)) {
                ticket.setOperatorRole(accessPolicy.authenticatedOperatorRoleLabel());
            } else if ("F5".equals(descriptor.sourceDomain())) {
                String actualRole = accessPolicy.current().roleCode();
                ticket.setOperatorRole("FINANCE_LEAD".equals(actualRole) ? "财务主管"
                        : "RISK_LEAD".equals(actualRole) ? "风控主管"
                        : accessPolicy.authenticatedOperatorRoleLabel());
            } else if (!superAdminProposal && replayBusinessPermissionGuard.delegatedProposal()) {
                String roleCode = accessPolicy.current().roleCode();
                ticket.setOperatorRole(AdminOperatorRoleResolver.roleLabel(roleCode));
                if (roleCode != null) auditDetail.put("role", roleCode);
            }
            ticket.setOperationType(descriptor.operationType());
            ticket.setAmplifies(descriptor.amplifies() ? 1 : 0);
            ticket.setSos(j1Restore || ((e1ReleaseRule || e1CatalogChange) && "sos".equals(descriptor.operationType())) ? 1 : 0);
            ticket.setRoleGate(superAdminProposal || e1ReleaseRule ? "超管" : ROLE_GATE_DELEGATED_APPROVER);
            sourceDomain = descriptor.sourceDomain();
            ticket.setSourceDomain(normalizeDomain(sourceDomain));
            target = descriptor.target();
        }
        SponsorChangeService.Proposal sponsorProposal = null;
        if (SponsorChangeService.supports(command)) {
            sponsorProposal = sponsorChanges.prepare(command);
            if (target != null && !sponsorProposal.locks().contains(target)
                    || request.targets() != null && !request.targets().isEmpty()
                            && !Set.copyOf(request.targets()).equals(Set.copyOf(sponsorProposal.locks()))) {
                return ApiResult.fail(422, "A2_TARGET_MISMATCH");
            }
            target = null;
            command = sponsorProposal.command();
            sourceDomain = "C";
            ticket.setSourceDomain(sourceDomain);
            ticket.setAction("修改用户邀请人");
            ticket.setObjectText(sponsorProposal.subject());
            ticket.setBeforeValue(sponsorProposal.oldSponsor());
            ticket.setAfterValue(sponsorProposal.newSponsor() + " · 影响 " + sponsorProposal.affected() + " 人");
            ticket.setOperatorRole("超管");
            ticket.setRoleGate("超管");
            ticket.setOperationType("param");
            ticket.setAmplifies(0);
            ticket.setSos(0);
        }
        var pendingOperation = PendingApprovalProjection.operation(command);
        if (pendingOperation != null) {
            String targetId = pendingActionId(command, pendingOperation);
            String suppliedTargetId = target == null ? null : target.id();
            if ("H".equals(pendingOperation.domain())) {
                suppliedTargetId = growth.canonicalTrialSessionId(suppliedTargetId);
            }
            if (targetId == null || target == null || !pendingOperation.target(targetId).equals(
                    new AuditLockTarget(target.domain(), target.type(), suppliedTargetId))
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return fail(OpsErrorCode.VALIDATION_FAILED, "A2_TARGET_MISMATCH");
            }
            target = pendingOperation.target(targetId);
            if ("H".equals(pendingOperation.domain())
                    && lockMapper.countActiveByTarget("H", "trial_session", targetId.substring("trial-".length())) > 0) {
                return ApiResult.fail(409, "OBJECT_ALREADY_PENDING");
            }
            Map<String, Object> params = new LinkedHashMap<>(command.params());
            params.put(pendingOperation.idField(), targetId);
            command = new AuditReplayCommand(command.domain(), command.op(), params);
        } else if (PendingApprovalProjection.coversTarget(target) || (request.targets() != null
                && request.targets().stream().anyMatch(PendingApprovalProjection::coversTarget))) {
            return fail(OpsErrorCode.VALIDATION_FAILED, "A2_TARGET_MISMATCH");
        }
        if (AuditReplayBusinessPermissionGuard.isE4Refund(command)) {
            var review = devices.refundProposalReview(command, reason);
            Map<String, Object> params = new LinkedHashMap<>(command.params());
            // New tickets freeze both authoritative amounts; pre-B37 tickets keep their omitted/full replay.
            params.put("originalAmountUsdt", review.originalAmountUsdt());
            params.put("refundAmountUsdt", review.refundAmountUsdt());
            command = new AuditReplayCommand(command.domain(), command.op(), params);
        }
        if (OpsI18nLearningService.isCourseRewardRangeAdjustment(command)) {
            Long makerId = A2ReplayContext.authenticatedAdminId();
            var expected = OpsI18nLearningService.COURSE_REWARD_RANGE_TARGET;
            if (makerId == null || !Set.of("I", "I7").contains(sourceDomain.toUpperCase(Locale.ROOT))
                    || !expected.id().equals(objectText) || !expected.equals(target)
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            if (command.params() == null || !command.params().keySet().equals(Set.of("min", "max", "expectedRevision"))) {
                return ApiResult.fail(422, "LEARNING_REWARD_RANGE_INVALID");
            }
            var change = learning.reviewRewardRangeChange(OpsI18nLearningService.rewardRangeRequest(command.params(), reason));
            if (!change.after().widens(change.before())) return ApiResult.fail(409, "LEARNING_REWARD_RANGE_DIRECT_REQUIRED");
            var before = change.before();
            var after = change.after();
            command = new AuditReplayCommand("I", OpsI18nLearningService.COURSE_REWARD_RANGE_ADJUST,
                    Map.of("min", after.min().toPlainString(), "max", after.max().toPlainString(),
                            "expectedRevision", before.revision(), "makerAdminId", makerId));
            ticket.setAction("放宽课程奖励范围");
            ticket.setSourceDomain("I");
            ticket.setOperationType("fund");
            ticket.setAmplifies(1);
            ticket.setSos(0);
            ticket.setRoleGate("超管");
            ticket.setBeforeValue(before.min().toPlainString() + " – " + before.max().toPlainString() + " UVT");
            ticket.setAfterValue(after.min().toPlainString() + " – " + after.max().toPlainString() + " UVT");
        }
        CourseRewardReview rewardReview = null;
        if (OpsI18nLearningService.isCourseRewardAdjustment(command)) {
            Long makerId = A2ReplayContext.authenticatedAdminId();
            if (makerId == null) return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            var params = command.params();
            if (params == null || !params.keySet().equals(Set.of("courseId", "rewardNex"))
                    || !(params.get("courseId") instanceof String courseId) || courseId.isBlank()) {
                return ApiResult.fail(422, "LEARNING_COURSE_REWARD_PROPOSAL_INVALID");
            }
            var expectedTarget = new AuditLockTarget("I", "learning_course", courseId.trim());
            if (!Set.of("I", "I7").contains(sourceDomain.toUpperCase(Locale.ROOT))
                    || !expectedTarget.id().equals(objectText) || !expectedTarget.equals(target)
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var proposedReward = OpsI18nLearningService.courseRewardAmount(params.get("rewardNex"));
            rewardReview = learning.reviewCourseReward(expectedTarget.id(), proposedReward, makerId);
            ticket.setOperationType("fund");
            BigDecimal currentReward = rewardReview.rewardNex() == null
                    ? BigDecimal.ZERO : new BigDecimal(rewardReview.rewardNex());
            ticket.setAmplifies(proposedReward.compareTo(currentReward) > 0 ? 1 : 0);
            ticket.setSos(0);
            ticket.setRoleGate("超管");
            ticket.setBeforeValue(rewardReview.version() + " · r" + rewardReview.revision() + " · "
                    + (rewardReview.rewardNex() == null ? "—" : rewardReview.rewardNex() + " UVT"));
            ticket.setAfterValue(rewardReview.version() + " · "
                    + proposedReward.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " UVT");
        }
        if (H4GrowthApproval.supports(command)) {
            command = replayBusinessPermissionGuard.bindH4EventCopy(command, operator, reason,
                    idempotencyKey, ticket.getOperationId());
        }
        if (command != null) {
            try {
                com.fasterxml.jackson.databind.node.ObjectNode stored = objectMapper.valueToTree(command);
                if (descriptor != null && descriptor.withdrawalConfigChanges() != null) {
                    stored.set(WITHDRAWAL_CONFIG_CHANGES, descriptor.withdrawalConfigChanges());
                }
                if (isV8Promotion(command)) {
                    var snapshot = teams.snapshotV8Promotion(Long.parseLong(target.id()));
                    ticket.setObjectText("用户 " + target.id());
                    ticket.setBeforeValue(snapshot.originalRank());
                    ticket.setAfterValue("V8");
                    sourceDomain = "F1";
                    ticket.setSourceDomain(normalizeDomain(sourceDomain));
                    // Only the server writes the review snapshot at the command root.
                    stored.set(V8PromotionSnapshot.FIELD, objectMapper.valueToTree(snapshot));
                }
                var disclosureReview = replayBusinessPermissionGuard.freezeDisclosureReview(command);
                if (disclosureReview != null) stored.set("disclosureReview", objectMapper.valueToTree(disclosureReview));
                if (isCatalogSeriesCommand(command)) {
                    var review = devices.reviewCatalogSeries(command.params());
                    var metadata = stored.putObject(CatalogProductSeriesService.REVIEW_FIELD);
                    var writer = objectMapper.writerWithDefaultPrettyPrinter();
                    metadata.put("before", review.before() == null ? "未创建" : writer.writeValueAsString(review.before()));
                    metadata.put("after", writer.writeValueAsString(review.after()));
                }
                if (isHostingCenterCommand(command)) {
                    var review = hostingCenters.review(command.params());
                    ticket.setBeforeValue("托管机房清单 r" + review.before().revision());
                    ticket.setAfterValue("托管机房清单 r" + review.after().revision());
                    var reviewMetadata = stored.putObject(HostingCenterService.REVIEW_FIELD);
                    var writer = objectMapper.writerWithDefaultPrettyPrinter();
                    reviewMetadata.put("before", writer.writeValueAsString(review.before()));
                    reviewMetadata.put("after", writer.writeValueAsString(review.after()));
                }
                if (isRoleGrantsCommand(command)) {
                    ticket.setAmplifies(0);
                    ticket.setOperationType("acct");
                    ticket.setRoleGate(normalizeRoleGate("TWO_PERSON"));
                    stored.set(RoleGrantsDiff.FIELD,
                            objectMapper.valueToTree(replayBusinessPermissionGuard.roleGrantsDiff(command)));
                }
                if (A4RegistryApproval.supports(command)) {
                    stored.put(A4RegistryApproval.MAKER_FIELD, A2ReplayContext.authenticatedAdminId());
                }
                if (rewardReview != null) {
                    // Root metadata is written by A2. Old clients could include arbitrary fields in params.
                    stored.set(CourseRewardReview.PARAM, objectMapper.valueToTree(rewardReview));
                }
                if (superAdminProposalCommand(command)) {
                    // B5 validates visible characters, so its complete reason can exceed the ticket summary.
                    String replayReason = TreasuryThresholdApproval.bankRun(command) ? request.reason() : reason;
                    ((com.fasterxml.jackson.databind.node.ObjectNode) stored.get("params")).put("proposalReason", replayReason);
                }
                if (E2TaskPricingApproval.supports(command) || TeamFundApproval.supports(command)
                        || G3MarketApproval.supports(command)) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) stored.get("params")).put("targetId", target.id());
                }
                if (descriptor != null && descriptor.e2PricingMaterialRevision() != null) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) stored.get("params"))
                            .put(E2TaskPricingApproval.MATERIAL_REVISION_FIELD, descriptor.e2PricingMaterialRevision());
                }
                if (descriptor != null && descriptor.teamReview() != null && descriptor.teamReview().beforeFields() != null) {
                    var review = stored.putObject(TeamFundApproval.isVRank(command)
                            ? "vrankPolicyReview" : "ambassadorPolicyReview");
                    var writer = objectMapper.writerWithDefaultPrettyPrinter()
                            .with(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
                    review.put("before", writer.writeValueAsString(descriptor.teamReview().beforeFields()));
                    review.put("after", writer.writeValueAsString(descriptor.teamReview().afterFields()));
                }
                if (descriptor != null && descriptor.marketReview() != null) {
                    var review = stored.putObject("marketPolicyReview");
                    var writer = objectMapper.writerWithDefaultPrettyPrinter()
                            .with(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
                    review.put("before", writer.writeValueAsString(descriptor.marketReview().beforeFields()));
                    review.put("after", writer.writeValueAsString(descriptor.marketReview().afterFields()));
                }
                boolean skuStatus="E".equals(command.domain()) && "e1_sku_status".equals(command.op());
                boolean phonePolicy="E".equals(command.domain()) && "e1_phone_task_policy".equals(command.op());
                if((skuStatus || phonePolicy || isSkuReviewCommand(command)) && request.targets()!=null && !request.targets().isEmpty())
                    return fail(OpsErrorCode.VALIDATION_FAILED,"E1_POLICY_TARGET_INVALID");
                if(skuStatus && descriptor == null) {
                    devices.skuStatusReview(command.params());
                    Object id=command.params().get("skuId");
                    target=new AuditLockTarget("E","device_sku",devices.hardwarePolicyTarget(id instanceof String key?key:null));
                    ticket.setObjectText(target.id());
                }
                if (isSkuReviewCommand(command)) {
                    var review = devices.skuProposalReview(command);
                    com.fasterxml.jackson.databind.node.ObjectNode after = objectMapper.valueToTree(review.after());
                    after.remove(List.of("reason", "operator", "imagePreviewUrl"));
                    after.set("allowedPoolCodes",objectMapper.valueToTree(review.classes()));
                    if (review.createRequestId() == null) {
                        target = new AuditLockTarget("E", "device_sku", review.skuId());
                        after.put("skuId", review.skuId());
                    } else {
                        target = AuditReplayBusinessPermissionGuard.skuCreateTarget(review.createRequestId());
                        after.remove("skuId");
                        after.put("createRequestId", review.createRequestId());
                    }
                    int currentBase = review.before() == null ? 0 : review.before().displaySoldBase();
                    boolean currentVisibility = review.before() == null || review.before().liveActivityVisible();
                    after.put("displaySoldBase", Objects.requireNonNullElse(review.after().proposedDisplaySoldBase(), currentBase));
                    after.put("liveActivityVisible", Objects.requireNonNullElse(review.after().proposedLiveActivityVisible(), currentVisibility));
                    com.fasterxml.jackson.databind.node.ObjectNode before = objectMapper.createObjectNode();
                    if (review.before() != null) {
                        com.fasterxml.jackson.databind.JsonNode current = objectMapper.valueToTree(review.before());
                        after.fieldNames().forEachRemaining(key -> before.set(key, current.path(key)));
                    }
                    var series = devices.skuCatalogSeriesReview(command, review);
                    if (series.beforeCode() != null) {
                        before.put("catalogSeriesCode", series.beforeCode());
                        before.put("catalogSeriesName", series.beforeName());
                    }
                    after.put("catalogSeriesCode", series.afterCode());
                    after.put("catalogSeriesName", series.afterName());
                    before.put("displaySoldBase", currentBase);
                    before.put("liveActivityVisible", currentVisibility);
                    ticket.setSourceDomain("E1");
                    ticket.setOperationType(review.amplifies()?"fund":"param");
                    ticket.setAmplifies(review.amplifies()?1:0);
                    var metadata = stored.putObject("skuReview");
                    if (review.createRequestId() != null) metadata.put("createRequestId", review.createRequestId());
                    metadata.put("storeDisplayControlsReviewed", true);
                    metadata.put("storeSortOrderReviewed", true);
                    metadata.put("before", objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(before));
                    metadata.put("after", objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(after));
                }
                if(phonePolicy && descriptor == null) {
                    var review=devices.phoneClassReview(command);
                    target=new AuditLockTarget("E","device_sku","phone");
                    ticket.setAction("发布手机可跑任务"); ticket.setObjectText("phone");
                    ticket.setSourceDomain("E1"); ticket.setOperationType("param"); ticket.setAmplifies(0); ticket.setSos(0);
                    ticket.setRoleGate(ROLE_GATE_DELEGATED_APPROVER);
                    ticket.setBeforeValue(review.before()); ticket.setAfterValue(review.after());
                }
                if("E".equals(command.domain()) && java.util.Set.of("e2_task_create","e2_task_update","e2_task_status").contains(command.op())) {
                    var rule=devices.ruleTaskReview(command);
                    if(rule!=null) {
                        if(request.targets()!=null && !request.targets().isEmpty())return fail(OpsErrorCode.VALIDATION_FAILED,"A2_TARGET_MISMATCH");
                        target=new AuditLockTarget("E","device_task",rule.target());
                        ticket.setAction("发布规则任务"); ticket.setObjectText(rule.name()); ticket.setSourceDomain("E2");
                        ticket.setOperationType(rule.amplifies()?"fund":"param"); ticket.setAmplifies(rule.amplifies()?1:0); ticket.setSos(0); ticket.setRoleGate(ROLE_GATE_DELEGATED_APPROVER);
                        ticket.setBeforeValue(rule.before()); ticket.setAfterValue(rule.after());
                        if(rule.statusVersion()!=null)stored.put("ruleStatusReviewVersion",rule.statusVersion());
                    }
                }
                if ("E".equals(command.domain()) && "e2_phone_tier".equals(command.op())
                        && !StringUtils.hasText(Objects.toString(command.params().get("configKey"), ""))) {
                    var review=devices.reviewPhoneTierReward(command.params());
                    if (target!=null && !review.target().equals(target) || request.targets()!=null && !request.targets().isEmpty())
                        return fail(OpsErrorCode.VALIDATION_FAILED, "A2_TARGET_MISMATCH");
                    target=review.target();
                    ticket.setObjectText("T"+target.id());
                    ticket.setBeforeValue(review.before());
                    ticket.setAfterValue(review.after());
                    ticket.setOperationType(review.amplifies()?"fund":"param");
                    ticket.setAmplifies(review.amplifies()?1:0);
                    ticket.setSos(0);
                }
                if (A2ReplayContext.isAvatarCommand(command)) {
                    Long maker = A2ReplayContext.authenticatedAdminId();
                    if (maker == null || !A2ReplayContext.hasAuthority("platform_a1_write"))
                        return fail(OpsErrorCode.FORBIDDEN, "A2_AVATAR_MAKER_REQUIRED");
                    // Root metadata is server-only: the client command record can supply domain/op/params only.
                    stored.put("avatarMakerAdminId", maker);
                }
                ticket.setCommandJson(objectMapper.writeValueAsString(stored));
            } catch (MonthlyTargetPoolException | MonthlyTargetRewardOutOfRangeException
                    | AppTextChineseNotAllowedException ex) {
                throw ex; // Preserve structured validation details at the HTTP boundary.
            } catch (BizException ex) {
                return ApiResult.fail(ex.getCode(), ex.getMessage());
            } catch (Exception ex) {
                return fail(OpsErrorCode.VALIDATION_FAILED, "COMMAND_SERIALIZE_FAILED");
            }
        }
        String reissueSummary = replayBusinessPermissionGuard.vRankReissueSummary(command);
        if (reissueSummary != null) {
            ticket.setAfterValue(reissueSummary);
        }
        String refundOrderNo = refundOrderNo(command);
        if (promotions != null && refundOrderNo != null) promotions.lockOrderParticipants(refundOrderNo);
        List<AuditLockTarget> targets = sponsorProposal == null ? request.targets() : sponsorProposal.locks();
        if (descriptor != null && "F5".equals(descriptor.sourceDomain())) {
            if (target != null && "commission_event".equals(target.type())) {
                var commissionTargets = teams.commissionEventApprovalTargets(target);
                if (commissionTargets.size() > 1) {
                    targets = commissionTargets;
                    target = null;
                }
            } else if ("f5_commission_reissue".equalsIgnoreCase(command.op())) {
                targets = targets.stream().flatMap(t -> teams.commissionEventApprovalTargets(t).stream())
                        .distinct().sorted(Comparator.comparing(AuditLockTarget::id)).toList();
            }
        }
        // 加目标对象锁(防 pending 期间重复发起)
        if (target != null) {
            int exists = lockMapper.countActiveByTarget(target.domain(), target.type(), target.id());
            if (exists > 0) {
                return ApiResult.fail(409, "OBJECT_ALREADY_PENDING");
            }
            AuditObjectLockEntity lock = new AuditObjectLockEntity();
            lock.setTicketId(ticket.getOperationId());
            lock.setTargetDomain(target.domain());
            lock.setTargetType(target.type());
            lock.setTargetId(target.id());
            lock.setOperator(operator);
            lock.setIsDeleted(0);
            try {
                lockMapper.insert(lock);
            } catch (org.springframework.dao.DataIntegrityViolationException ex) {
                // 并发命中 uk_target 唯一键:转 409 而非 500
                return ApiResult.fail(409, "OBJECT_ALREADY_PENDING");
            }
        }
        // 多锁按目标分别插入，任一冲突整单回滚
        if (targets != null && !targets.isEmpty()) {
            for (AuditLockTarget t : targets) {
                int exists = lockMapper.countActiveByTarget(t.domain(), t.type(), t.id());
                if (exists > 0) {
                    return sponsorProposal == null ? ApiResult.fail(409, "OBJECT_ALREADY_PENDING")
                            : sponsorLockConflict(sponsorProposal, t);
                }
            }
            for (AuditLockTarget t : targets) {
                AuditObjectLockEntity lock = new AuditObjectLockEntity();
                lock.setTicketId(ticket.getOperationId());
                lock.setTargetDomain(t.domain());
                lock.setTargetType(t.type());
                lock.setTargetId(t.id());
                lock.setOperator(operator);
                lock.setIsDeleted(0);
                try {
                    lockMapper.insert(lock);
                } catch (org.springframework.dao.DataIntegrityViolationException ex) {
                    // 多锁并发命中 uk_target:前 i-1 个 insert 已在当前事务内,必须标记回滚,否则 commit 后留下孤儿锁
                    // (ticketId 指向未创建的 ticket,uk_target 永久被占,后续同 target propose 永远 409)
                    TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                    return sponsorProposal == null ? ApiResult.fail(409, "OBJECT_ALREADY_PENDING")
                            : sponsorLockConflict(sponsorProposal, t);
                }
            }
        }
        String approvalRoleGate = approvalRoleGateText(ticket.getRoleGate(), command);
        if (approvalRoleGate != null) ticket.setRoleGate(approvalRoleGate);
        ticketMapper.insert(ticket);
        if (GiftCodeBatches.supports(command)) {
            giftBatches.submitted(command, idempotencyKey, ticket.getOperationId());
        }
        if (createDraft != null) {
            skuCreateRequests.bindProposal(createDraft.createRequestId(), ticket.getOperationId());
            auditDetail.put("createRequestId", createDraft.createRequestId());
        }
        if (promotions != null && refundOrderNo != null) promotions.holdA2Refund(ticket.getOperationId(), refundOrderNo);

        auditDetail.putAll(Map.of(
                "operationId", ticket.getOperationId(),
                "action", ticket.getAction(),
                "resource", ticket.getObjectText(),
                "before", TeamFundApproval.supports(command) || G3MarketApproval.supports(command) ? ticket.getBeforeValue() : auditReviewValue(ticket, "before"),
                "after", TeamFundApproval.supports(command) || G3MarketApproval.supports(command) ? ticket.getAfterValue() : auditReviewValue(ticket, "after"),
                "type", ticket.getOperationType(),
                "sourceDomain", sourceDomain,
                "reason", ticket.getReason(),
                "idempotencyKey", idempotencyKey.trim()));
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(A2_OPERATION_PROPOSED)
                .resourceType("A2_OPERATION")
                .resourceId(ticket.getOperationId())
                .bizNo(ticket.getOperationId())
                .actorType("ADMIN")
                .actorUsername(ticket.getOperatorName())
                .result("SUCCESS")
                .riskLevel(operationRiskLevel(ticket))
                .detail(auditDetail)
                .build());
        return ApiResult.ok(toTicket(ticket, true));
    }

    private ApiResult<AuditOperationTicket> sponsorLockConflict(SponsorChangeService.Proposal proposal, AuditLockTarget target) {
        var locks = lockMapper.selectActiveTargetLocks("C", SponsorChangeService.LOCK_TYPE, List.of(target.id()));
        if (locks.isEmpty()) return ApiResult.fail(409, "OBJECT_ALREADY_PENDING");
        return rejectionResult(ApiResult.fail(409, "OBJECT_ALREADY_PENDING", Map.of(
                "pendingOperationId", locks.get(0).ticketId(), "lockedUserNo", target.id(),
                "lockedRole", target.id().equals(proposal.subject()) ? "SUBJECT" : "NEW_SPONSOR")));
    }

    private ApiResult<AuditOperationTicket> reuseSkuCreateProposal(SkuCreateRequests.Draft draft, String key, String operator) {
        // Approval locks the ticket before the draft. A committed read here keeps that lock order.
        var ticket = ticketMapper.selectActiveByOperationId(draft.operationId());
        if (ticket == null) return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        var command = deserializeCommand(ticket.getCommandJson());
        if (!draft.requestId().equals(AuditReplayBusinessPermissionGuard.skuCreateRequestId(command))
                || !Long.valueOf(draft.makerId()).equals(ticketMakerId(ticket, command))) {
            return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        }
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(A2_OPERATION_PROPOSAL_REUSED)
                .resourceType("A2_OPERATION")
                .resourceId(ticket.getOperationId())
                .bizNo(ticket.getOperationId())
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel(operationRiskLevel(ticket))
                .detail(Map.of("idempotencyKey", key.trim(), "createRequestId", draft.requestId(), "sourceDomain", "E1"))
                .build());
        return ApiResult.ok(toTicket(ticket, true));
    }

    public ApiResult<AuditOperationTicket> recordExecuted(
            String idempotencyKey, AuditOperationProposalRequest request) {
        return idempotentTicket("EXECUTED", idempotencyKey, request,
                () -> recordExecutedOnce(idempotencyKey, request));
    }

    private ApiResult<AuditOperationTicket> recordExecutedOnce(
            String idempotencyKey, AuditOperationProposalRequest request) {
        // 事后台账:高敏操作已即时执行（单人确认），建已执行票作为审计留痕。
        // 建 status=approved 的票作为"已执行留痕",而非 pending 待审。
        ensureSeedData();
        String authenticatedOperator = AdminActorResolver.resolve(request == null ? null : request.operator());
        ApiResult<AuditOperationTicket> guard = requireMutation(idempotencyKey,
                request == null ? null : request.reason(), authenticatedOperator);
        if (guard != null) {
            return guard;
        }
        String operationType;
        String action;
        String objectText;
        String beforeValue;
        String afterValue;
        String operator;
        String operatorRole;
        String roleGate;
        String reason;
        String sourceDomain;
        try {
            operationType = normalizeOperationType(request.type());
            action = normalizeLimitedText(request.action(), "ACTION_REQUIRED", 160);
            objectText = normalizeLimitedText(request.obj(), "OBJECT_REQUIRED", 255);
            beforeValue = normalizeOptionalText(request.beforeValue(), "—", 128);
            afterValue = normalizeOptionalText(request.afterValue(), "—", 128);
            operator = normalizeLimitedText(authenticatedOperator, "OPERATOR_REQUIRED", 128);
            operatorRole = normalizeOptionalText(request.operatorRole(), "operator", 32);
            roleGate = normalizeOptionalText(request.roleGate(), "超管", 255);
            reason = normalizeLimitedText(request.reason(), "REASON_REQUIRED", 512);
            sourceDomain = normalizeOptionalText(request.sourceDomain(), "A2", 32);
        } catch (IllegalArgumentException ex) {
            return fail(OpsErrorCode.VALIDATION_FAILED, ex.getMessage());
        }

        AuditOperationTicketEntity ticket = new AuditOperationTicketEntity();
        ticket.setOperationId(nextOperationId());
        ticket.setAction(action);
        ticket.setObjectText(objectText);
        ticket.setBeforeValue(beforeValue);
        ticket.setAfterValue(afterValue);
        ticket.setOperatorName(operator);
        ticket.setOperatorRole(operatorRole);
        ticket.setOperationType(operationType);
        ticket.setAmplifies(Boolean.TRUE.equals(request.amplifies()) ? 1 : 0);
        ticket.setSos(Boolean.TRUE.equals(request.sos()) || "sos".equals(operationType) ? 1 : 0);
        ticket.setTimeLabel("刚刚");
        ticket.setMine(0);
        ticket.setRoleGate(normalizeRoleGate(roleGate));
        ticket.setReason(reason);
        ticket.setStatus(STATUS_APPROVED);
        ticket.setSourceDomain(normalizeDomain(sourceDomain));
        ticket.setDecisionReason(EXECUTED_DECISION_REASON);
        ticket.setDecidedAt(LocalDateTime.now());
        ticket.setIsDeleted(0);
        ticketMapper.insert(ticket);

        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(A2_OPERATION_EXECUTED)
                .resourceType("A2_OPERATION")
                .resourceId(ticket.getOperationId())
                .bizNo(ticket.getOperationId())
                .actorType("ADMIN")
                .actorUsername(ticket.getOperatorName())
                .result("SUCCESS")
                .riskLevel(operationRiskLevel(ticket))
                .detail(Map.of(
                        "operationId", ticket.getOperationId(),
                        "action", ticket.getAction(),
                        "resource", ticket.getObjectText(),
                        "before", auditReviewValue(ticket, "before"),
                        "after", auditReviewValue(ticket, "after"),
                        "type", ticket.getOperationType(),
                        "sourceDomain", sourceDomain,
                        "reason", ticket.getReason(),
                        "status", STATUS_APPROVED,
                        "idempotencyKey", idempotencyKey.trim()))
                .build());
        return ApiResult.ok(toTicket(ticket, true));
    }

    @org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
    public ApiResult<AuditMechanismParam> updateMechanismParam(
            String idempotencyKey, String paramKey, AuditMechanismParamUpdateRequest request) {
        String actor = AdminActorResolver.resolve(request == null ? null : request.operator());
        ApiResult<AuditMechanismParam> guard = requireMechanismMutation(idempotencyKey, paramKey, request, actor);
        if (guard != null) {
            return guard;
        }
        ApiResult<AuditMechanismParam> schemaGuard = requireSchemaUpgrade(paramKey, request);
        if (schemaGuard != null) {
            return schemaGuard;
        }
        try {
            AuditMechanismParam result = idempotencyService.execute(
                    "A2_COMMAND", idempotencyKey, commandHash(actor, "PARAM:" + paramKey, request),
                    AuditMechanismParam.class,
                    () -> requireSuccess(updateMechanismParamOnce(idempotencyKey, paramKey, request)));
            return ApiResult.ok(result);
        } catch (BizException ex) {
            // The API keeps its structured ApiResult contract, but swallowing BizException must
            // never commit a policy row/idempotency claim after the required audit failed.
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            }
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        }
    }

    private ApiResult<AuditMechanismParam> updateMechanismParamOnce(
            String idempotencyKey, String paramKey, AuditMechanismParamUpdateRequest request) {
        ensureSeedData();
        MechanismConfig config = mechanismConfig(paramKey);
        if (config == null || config.locked()) {
            return fail(OpsErrorCode.VALIDATION_FAILED, "A2_MECHANISM_PARAM_NOT_MUTABLE");
        }
        String normalizedValue;
        try {
            normalizedValue = normalizeMechanismValue(config.key(), request.value());
        } catch (IllegalArgumentException ex) {
            return fail(OpsErrorCode.VALIDATION_FAILED, ex.getMessage());
        }
        String before = configRepository.findActiveByKey(config.configKey())
                .map(PlatformConfigItem::configValue).filter(StringUtils::hasText)
                .orElse(defaultMechanismValue(config.key()));
        boolean controlledBootstrap = "ttl".equals(config.key())
                && configRepository.findActiveByKey(A2RuntimePolicy.REASON_MIN_KEY)
                        .map(PlatformConfigItem::configValue).filter(StringUtils::hasText).isEmpty();
        PlatformConfigItem saved = saveConfig(config.configKey(), normalizedValue, config.remark(request.reason()));
        if (controlledBootstrap) {
            bootstrapMissingA2CompanionPolicies(request.reason());
        }
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("A2_MECHANISM_PARAM_CHANGED")
                .resourceType("A2_MECHANISM_PARAM")
                .resourceId(config.key())
                .actorType("ADMIN")
                .actorUsername(AdminActorResolver.resolve(request.operator()))
                .result("SUCCESS")
                .riskLevel("MEDIUM")
                .detail(Map.of(
                        "paramKey", config.key(),
                        "configKey", config.configKey(),
                        "before", before,
                        "after", normalizedValue,
                        "reason", request.reason().trim(),
                        "idempotencyKey", idempotencyKey.trim()))
                .build());
        return ApiResult.ok(paramView(config, saved.configValue()));
    }

    /** Reject schema rollback before the idempotency executor, config save, or audit write. */
    private ApiResult<AuditMechanismParam> requireSchemaUpgrade(
            String paramKey, AuditMechanismParamUpdateRequest request) {
        if (!"schema".equalsIgnoreCase(normalizeText(paramKey))) {
            return null;
        }
        try {
            String requestedValue = normalizeText(request == null ? null : request.value());
            String current = configRepository.findActiveByKey(A2RuntimePolicy.SCHEMA_VERSION_KEY)
                    .map(PlatformConfigItem::configValue)
                    .filter(StringUtils::hasText)
                    .orElse("v3");
            if (A2RuntimePolicy.numericSchemaVersionOrder(requestedValue)
                    <= A2RuntimePolicy.schemaVersionOrder(current)) {
                return ApiResult.fail(OpsErrorCode.INVALID_STATE_TRANSITION.httpStatus(),
                        "A2_SCHEMA_VERSION_DOWNGRADE_OR_NOOP");
            }
            normalizeSchemaValue(requestedValue);
            return null;
        } catch (IllegalArgumentException ex) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(), ex.getMessage());
        }
    }

    private void bootstrapMissingA2CompanionPolicies(String reason) {
        if (configRepository.findActiveByKey(A2RuntimePolicy.RETENTION_KEY)
                .map(PlatformConfigItem::configValue).filter(StringUtils::hasText).isEmpty()) {
            saveConfig(A2RuntimePolicy.RETENTION_KEY, "13 个月", "A2 controlled bootstrap: " + reason.trim());
        }
        if (configRepository.findActiveByKey(A2RuntimePolicy.SCHEMA_VERSION_KEY)
                .map(PlatformConfigItem::configValue).filter(StringUtils::hasText).isEmpty()) {
            saveConfig(A2RuntimePolicy.SCHEMA_VERSION_KEY, "v3", "A2 controlled bootstrap: " + reason.trim());
        }
    }

    private ApiResult<AuditOperationTicket> idempotentTicket(
            String operation, String idempotencyKey, Object request,
            java.util.function.Supplier<ApiResult<AuditOperationTicket>> action) {
        return idempotentTicket(operation, idempotencyKey, request, null, action);
    }

    private ApiResult<AuditOperationTicket> idempotentTicket(
            String operation, String idempotencyKey, Object request, SkuCreateDraft createDraft,
            java.util.function.Supplier<ApiResult<AuditOperationTicket>> action) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        Long actorId = A2ReplayContext.authenticatedAdminId();
        if (actorId == null) return fail(OpsErrorCode.FORBIDDEN, OpsErrorCode.FORBIDDEN.name());
        try {
            int separator = operation.indexOf(':');
            String verb = separator < 0 ? operation : operation.substring(0, separator);
            boolean proposal = "PROPOSE".equals(verb);
            boolean decision = "APPROVE".equals(verb) || "REJECT".equals(verb);
            boolean catalogProposal = proposal && request instanceof AuditOperationProposalRequest value
                    && G4CatalogApproval.supports(value.command());
            boolean restoreProposal = proposal && request instanceof AuditOperationProposalRequest value
                    && AuditReplayBusinessPermissionGuard.isE5Restore(value.command());
            boolean catalogReceipt = catalogProposal;
            String operationId = separator < 0 ? null : operation.substring(separator + 1).trim().toUpperCase(Locale.ROOT);
            if (request instanceof AuditOperationProposalRequest value
                    && replayBusinessPermissionGuard.isScopedD1D2Replay(value.command(), actorId)) {
                return ApiResult.fail(403, "ADMIN_PERMISSION_DENIED");
            }
            if (operationId != null) {
                var ticket = ticketMapper.selectActiveByOperationId(operationId);
                var command = ticket == null ? null : deserializeCommand(ticket.getCommandJson());
                if (replayBusinessPermissionGuard.isScopedD1D2Replay(command, actorId)) {
                    return ApiResult.fail(403, "ADMIN_PERMISSION_DENIED");
                }
                Long makerId = ticket == null ? null : ticketMakerId(ticket, command);
                // A successful old decision still needs today's actor/global/scope authorization.
                // It does not need to qualify as a new decision against a now-terminal ticket.
                if ("WITHDRAW".equals(verb)) {
                    if (ticket == null) return fail(OpsErrorCode.FORBIDDEN);
                    if (!canAccessWithdrawal(ticket, command, makerId, actorId)) {
                        return fail(OpsErrorCode.FORBIDDEN);
                    }
                } else {
                    var access = decisionAccess(ticket, makerId, actorId);
                    if (access.getCode() != 0) return ApiResult.fail(access.getCode(), access.getMessage());
                    if ("APPROVE".equals(verb) && replayBusinessPermissionGuard.f5ActionAuthority(command) != null) {
                        var makerCheck = decisionMakerCheck(makerId, actorId);
                        if (makerCheck.getCode() != 0) return ApiResult.fail(makerCheck.getCode(), makerCheck.getMessage());
                        var permission = replayBusinessPermissionGuard.validateDecisionPermission(command, true);
                        if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
                    } else if (decision) {
                        var role = replayBusinessPermissionGuard.validateDecisionRole(command);
                        if (role.getCode() != 0) {
                            var denial = STATUS_PENDING.equals(status(ticket.getStatus()))
                                    ? decisionQualification(ticket, command, makerId, actorId, "APPROVE".equals(verb))
                                    : role;
                            if (denial.getCode() != 0) return ApiResult.fail(denial.getCode(), denial.getMessage());
                        }
                    }
                }
                catalogReceipt = G4CatalogApproval.supports(command);
            }
            com.fasterxml.jackson.databind.node.ObjectNode fields = request == null ? null : objectMapper.valueToTree(request);
            var fingerprint = fields == null ? null : fields.deepCopy();
            if (fingerprint != null) fingerprint.remove(List.of("operator", "operatorRole"));
            if (createDraft != null) {
                fingerprint = objectMapper.createObjectNode().put("createRequestId", createDraft.createRequestId())
                        .put("businessHash", createDraft.businessHash());
            }
            // G4 already uses a stable fingerprint. The numeric ID keeps new hashes distinct from old name hashes.
            String requestHash = commandHash(catalogReceipt ? "admin:" + actorId : actorId, operation, fingerprint);
            var recovery = idempotencyService.recoveryResult(A2_COMMAND, idempotencyKey, requestHash, AuditOperationTicket.class);
            if (proposal && recovery.status() == AdminIdempotencyService.RecoveryStatus.NOT_FOUND
                    && auditLogService.findA2ProposalId(actorId, idempotencyKey) != null) {
                // A committed audit may belong to a concurrent success or to a historical claim we can no longer prove.
                recovery = idempotencyService.recoveryResult(A2_COMMAND, idempotencyKey, requestHash, AuditOperationTicket.class);
                if (recovery.status() != AdminIdempotencyService.RecoveryStatus.SUCCEEDED
                        && recovery.status() != AdminIdempotencyService.RecoveryStatus.MISMATCH) {
                    return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
                }
            }
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.SUCCEEDED) {
                if (catalogProposal || restoreProposal) return proposalByIdempotencyKey(idempotencyKey);
                if (request instanceof AuditOperationProposalRequest proposed)
                    devices.requireScopedCommandTarget(proposed.command(), actorId);
                if (proposal && !Objects.equals(recovery.response().id(),
                        auditLogService.findA2ProposalId(actorId, idempotencyKey))) {
                    return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
                }
                if (proposal && recovery.response().v8PromotionSnapshot() != null) {
                    return proposalByIdempotencyKey(idempotencyKey);
                }
                return ticketReceipt(recovery.response(), actorId, verb, operationId);
            }
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.UNKNOWN) {
                return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
            }
            if (recovery.status() == AdminIdempotencyService.RecoveryStatus.MISMATCH) {
                var legacy = legacyTicketReceipt(idempotencyKey, operation, verb, operationId, actorId, request, fields);
                if (legacy != null) return legacy;
            }
            // Retained claims keep successful keys across expiry and fence an unresolved processing lease.
            String originAuthority = null;
            List<ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target> originTargets = List.of();
            if (request instanceof AuditOperationProposalRequest value) {
                originAuthority = value.command() == null || value.command().op() == null ? null
                        : ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.readAuthority(value.command().op().toUpperCase(Locale.ROOT));
                var targets = value.targets() != null && !value.targets().isEmpty() ? value.targets()
                        : value.target() == null ? List.<AuditLockTarget>of() : List.of(value.target());
                if (createDraft != null) {
                    targets = List.of(AuditReplayBusinessPermissionGuard.skuCreateTarget(createDraft.createRequestId()));
                }
                if (targets.isEmpty() && originAuthority != null) targets = replayBusinessPermissionGuard.investigationTargets(value.command());
                if (!targets.isEmpty() && value.command() != null && value.command().op() != null
                        && targets.stream().allMatch(target -> target != null && target.domain() != null
                                && target.type() != null && target.id() != null)) {
                    originTargets = targets.stream()
                            .distinct()
                            .sorted(java.util.Comparator.comparing(AuditLockTarget::domain)
                                    .thenComparing(AuditLockTarget::type).thenComparing(AuditLockTarget::id))
                            .map(target -> new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                                    "A2_" + verb + ":" + value.command().op().toLowerCase(Locale.ROOT),
                                    target.domain().trim().toUpperCase(Locale.ROOT), target.type().trim().toLowerCase(Locale.ROOT), target.id().trim())).toList();
                }
            } else if (operationId != null) {
                var originalTicket = ticketMapper.selectActiveByOperationId(operationId);
                if (originalTicket != null) {
                    var originalCommand = deserializeCommand(originalTicket.getCommandJson());
                    originAuthority = originalCommand == null || originalCommand.op() == null ? null
                            : ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.readAuthority(originalCommand.op().toUpperCase(Locale.ROOT));
                    originTargets = List.of(new ffdd.opsconsole.shared.idempotency.AdminCommandOrigin.Target(
                            "A2_" + verb, "A2", "operation", operationId));
                }
            }
            var receipt = proposal
                    ? idempotencyService.executeBoundTargets(A2_COMMAND, idempotencyKey, requestHash,
                            AuditOperationTicket.class, originAuthority, originTargets, () -> requireSuccess(action.get()))
                    : "APPROVE".equals(verb)
                    ? idempotencyService.executeA2Approval(idempotencyKey, requestHash, AuditOperationTicket.class,
                            actorId, originAuthority, originTargets, () -> requireSuccess(action.get()),
                            this::approvalRollbackFinalizer)
                    : idempotencyService.executeOwned(A2_COMMAND, idempotencyKey, requestHash,
                            AuditOperationTicket.class, actorId, originAuthority, originTargets, () -> requireSuccess(action.get()));
            if (catalogProposal || restoreProposal || (proposal && receipt.v8PromotionSnapshot() != null)) {
                return proposalByIdempotencyKey(idempotencyKey);
            }
            if (createDraft != null) return ticketReceipt(receipt, actorId, verb, operationId);
            return ApiResult.ok(receipt);
        } catch (MonthlyTargetPoolException | MonthlyTargetRewardOutOfRangeException | AppTextChineseNotAllowedException
                | ffdd.opsconsole.shared.exception.H4EventRuleIncompleteException ex) {
            throw ex; // Idempotency has rolled back; preserve the structured approval rejection.
        } catch (ffdd.opsconsole.shared.exception.PhoneReplacementException ex) {
            // Preserve the phone command conflict contract through A2 and roll back its approval transaction.
            throw ex;
        } catch (AdminCommandBusinessRejection ex) {
            if (ex instanceof ApprovalRecheckRejection rejected
                    && GiftCodeBatches.supports(deserializeCommand(rejected.commandJson))) {
                var current = ticketMapper.selectActiveByOperationId(rejected.operationId);
                if (current != null) return ApiResult.fail(ex.getCode(), ex.getMessage(), toTicket(current, false));
            }
            if (ex.response() instanceof ApiResult<?> result) {
                return rejectionResult(result);
            }
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        } catch (BizException ex) {
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private ApiResult<AuditOperationTicket> rejectionResult(ApiResult<?> result) {
        return (ApiResult<AuditOperationTicket>) result;
    }

    private ApiResult<AuditOperationTicket> legacyTicketReceipt(String key, String operation, String verb,
            String operationId, long actorId, Object request, com.fasterxml.jackson.databind.node.ObjectNode fields) {
        String action = switch (verb) {
            case "PROPOSE" -> A2_OPERATION_PROPOSED;
            case "EXECUTED" -> A2_OPERATION_EXECUTED;
            case "APPROVE" -> "A2_OPERATION_APPROVED";
            case "REJECT" -> "A2_OPERATION_REJECTED";
            case "WITHDRAW" -> "A2_OPERATION_WITHDRAWN";
            default -> throw new IllegalArgumentException(verb);
        };
        var audit = auditLogService.findA2CommandAudit(actorId, key, action, operationId);
        if (audit == null) return null;
        if (fields == null || !StringUtils.hasText(audit.actorUsername())
                || (operationId != null && !operationId.equals(audit.operationId()))) {
            return ApiResult.fail(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        String legacyHash = commandHash(audit.actorUsername(), operation, request);
        var recovered = idempotencyService.recoveryResult(A2_COMMAND, key, legacyHash, AuditOperationTicket.class);
        if (recovered.status() == AdminIdempotencyService.RecoveryStatus.MISMATCH
                && !Objects.equals(fields.path("operator").asText(null), audit.actorUsername())) {
            fields.put("operator", audit.actorUsername());
            legacyHash = commandHash(audit.actorUsername(), operation, fields);
            recovered = idempotencyService.recoveryResult(A2_COMMAND, key, legacyHash, AuditOperationTicket.class);
        }
        if (recovered.status() == AdminIdempotencyService.RecoveryStatus.MISMATCH && operationId == null) {
            var ticket = ticketMapper.selectActiveByOperationId(audit.operationId());
            if (ticket != null && !Objects.equals(fields.path("operatorRole").asText(null), ticket.getOperatorRole())) {
                fields.put("operatorRole", ticket.getOperatorRole());
                legacyHash = commandHash(audit.actorUsername(), operation, fields);
                recovered = idempotencyService.recoveryResult(A2_COMMAND, key, legacyHash, AuditOperationTicket.class);
            }
        }
        if (recovered.status() != AdminIdempotencyService.RecoveryStatus.SUCCEEDED) {
            return ApiResult.fail(409, recovered.status() == AdminIdempotencyService.RecoveryStatus.MISMATCH
                    ? "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH" : "IDEMPOTENCY_RESULT_UNKNOWN");
        }
        if (!audit.operationId().equals(recovered.response().id())) {
            return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        }
        return ticketReceipt(recovered.response(), actorId, verb, operationId);
    }

    private ApiResult<AuditOperationTicket> ticketReceipt(AuditOperationTicket receipt, long actorId, String verb,
            String operationId) {
        if (!StringUtils.hasText(receipt.id()) || (operationId != null && !operationId.equals(receipt.id()))) {
            return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        }
        var ticket = ticketMapper.selectActiveByOperationId(receipt.id());
        if (ticket == null) return ApiResult.fail(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        var command = deserializeCommand(ticket.getCommandJson());
        if (replayBusinessPermissionGuard.isScopedD1D2Replay(command, actorId)) {
            return ApiResult.fail(403, "ADMIN_PERMISSION_DENIED");
        }
        Long makerId = ticketMakerId(ticket, command);
        boolean mine = Long.valueOf(actorId).equals(makerId);
        if (operationId == null && !mine) return ApiResult.fail(409, "A2_MAKER_ID_UNVERIFIED");
        if ("PROPOSE".equals(verb) && AuditReplayBusinessPermissionGuard.skuCreateRequestId(command) != null) {
            var permission = replayBusinessPermissionGuard.validateProposal(command);
            if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
            return ApiResult.ok(toTicket(ticket, true));
        }
        if ("WITHDRAW".equals(verb)) {
            if (!canAccessWithdrawal(ticket, command, makerId, actorId)) return fail(OpsErrorCode.FORBIDDEN);
            if (!mine) return fail(OpsErrorCode.FORBIDDEN, "A2_WITHDRAW_MAKER_ONLY");
        }
        if ("PROPOSE".equals(verb) && K1RiskApproval.supports(command)
                && (!mine || !canReadOwnProposal(ticket, command, actorId))) {
            return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
        }
        if ("PROPOSE".equals(verb) && command != null && "H".equalsIgnoreCase(command.domain())
                && "h1_phase_override".equalsIgnoreCase(command.op())) {
            // H1 override recovery must not inherit generic H-domain ticket visibility.
            if (!canReadOwnProposal(ticket, command, actorId)) return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
            return ApiResult.ok(toTicket(ticket, true));
        }
        if ("PROPOSE".equals(verb) && (G4CatalogApproval.supports(command) || A4RegistryApproval.supports(command)
                || G4ParamApproval.supports(command)
                || H7VoucherDisposition.isOperation(command) || HardwareQuotaApproval.supports(command)
                || AuditReplayBusinessPermissionGuard.isUserSessionRevocation(command))) {
            if (!canReadOwnProposal(ticket, command, actorId)) return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
            return ApiResult.ok(toTicket(ticket, true));
        }
        if ("PROPOSE".equals(verb) && AuditReplayBusinessPermissionGuard.isE4Refund(command)) {
            if (!A2ReplayContext.hasAuthority(AuditReplayBusinessPermissionGuard.E4_REFUND_AUTHORITY)) {
                return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
            }
            if (canReadOwnProposal(ticket, command, actorId)) return ApiResult.ok(toTicket(ticket, true));
        }
        if ("APPROVE".equals(verb) || "REJECT".equals(verb)) {
            var access = decisionAccess(ticket, makerId, actorId);
            if (access.getCode() != 0) return ApiResult.fail(access.getCode(), access.getMessage());
            var makerCheck = decisionMakerCheck(makerId, actorId);
            if (makerCheck.getCode() != 0) return ApiResult.fail(makerCheck.getCode(), makerCheck.getMessage());
            var role = replayBusinessPermissionGuard.validateDecisionRole(command);
            if (role.getCode() != 0) return ApiResult.fail(role.getCode(), role.getMessage());
        } else if ("PROPOSE".equals(verb) && AuditReplayBusinessPermissionGuard.isE1CatalogChangeOperation(command)) {
            if (!mine || !canReadOriginalKeyProposal(ticket, command, accessPolicy.requireOriginalKeyProposalReader())) {
                return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
            }
        } else if (!"WITHDRAW".equals(verb) && !accessPolicy.canAccessTicket(ticket, makerId)
                && !("PROPOSE".equals(verb) && (accessPolicy.canAccessOwnBusinessProposal(command, actorId)
                        || (AuditReplayBusinessPermissionGuard.isE1ReleaseRuleOperation(command)
                            && accessPolicy.canRecoverOwnE1Proposal(ticket, command,
                                    accessPolicy.requireOriginalKeyProposalReader()))))) {
            return fail(OpsErrorCode.FORBIDDEN, OpsErrorCode.FORBIDDEN.name());
        }
        if (SponsorChangeService.supports(command)) {
            if ("PROPOSE".equals(verb) && !canReadOriginalKeyProposal(ticket, command,
                    accessPolicy.requireOriginalKeyProposalReader())) {
                return ApiResult.fail(404, "OPERATION_RESULT_UNKNOWN");
            }
            return ApiResult.ok(toTicket(ticket, mine));
        }
        if (GiftCodeBatches.supports(command)) return ApiResult.ok(toTicket(ticket, mine));
        if ("PROPOSE".equals(verb) && approvalFailureReason(ticket) != null) return ApiResult.ok(toTicket(ticket, mine));
        var metadata = ticketMetadata(ticket, command);
        return ApiResult.ok(receipt.withViewerMetadata(mine, metadata.operationCode(), metadata.fundEffect(),
                metadata.refundOrderNo(), retiredOperation(command), roleGateText(receipt.roleGate(), command),
                approvalQualificationForViewer(ticket, command, makerId, actorId),
                decisionQualification(ticket, command, makerId, actorId, false), disclosureReview(ticket, command),
                commissionReverseEvidence(command), v8PromotionSnapshot(ticket, command),
                withdrawalConfigChanges(ticket, command), lastF4ApprovalAttemptResult(ticket, command)));
    }

    private ApiResult<Void> decisionAccess(AuditOperationTicketEntity ticket, Long makerId, Long actorId) {
        if (!accessPolicy.canDecide(actorId) || !accessPolicy.canAccessTicket(ticket, makerId))
            return ApiResult.fail(403, "FORBIDDEN");
        return ApiResult.ok();
    }

    private ApiResult<Void> decisionMakerCheck(Long makerId, Long actorId) {
        if (makerId == null) return ApiResult.fail(409, "A2_MAKER_ID_UNVERIFIED");
        return makerId.equals(actorId) ? ApiResult.fail(403, "A2_MAKER_CHECKER_REQUIRED") : ApiResult.ok();
    }

    private ApiResult<Void> approvalQualificationForViewer(AuditOperationTicketEntity ticket, AuditReplayCommand cmd,
            Long makerId, Long actorId) {
        var qualification = decisionQualification(ticket, cmd, makerId, actorId, true);
        return qualification.getCode() == 0 && AuditReplayBusinessPermissionGuard.isJ4Execution(cmd)
                ? replayBusinessPermissionGuard.validateJ4DecisionSnapshot(cmd) : qualification;
    }

    private ApiResult<Void> decisionQualification(AuditOperationTicketEntity ticket, AuditReplayCommand cmd,
            Long makerId, Long actorId, boolean approving) {
        try {
            var access = decisionAccess(ticket, makerId, actorId);
            if (access.getCode() != 0) return access;
            if (!STATUS_PENDING.equals(status(ticket.getStatus()))) return ApiResult.fail(409, "A2_OPERATION_ALREADY_TERMINAL");
            var makerCheck = decisionMakerCheck(makerId, actorId);
            if (makerCheck.getCode() != 0) return makerCheck;
            if (approving) {
                if (cmd == null) {
                    var role = replayBusinessPermissionGuard.validateDecisionRole(null);
                    return role.getCode() != 0 ? role : ApiResult.fail(422, "COMMAND_REQUIRED");
                }
                var integrity = approvalIntegrity(ticket, cmd, actorId);
                if (integrity.getCode() != 0) return integrity;
            }
            var permission = replayBusinessPermissionGuard.validateDecisionPermission(cmd, approving);
            if (!approving) return permission;
            if (permission.getCode() == 0) {
                if (AuditReplayBusinessPermissionGuard.isJ4Execution(cmd)) {
                    var currentGrants = replayBusinessPermissionGuard.validateCurrentJ4CheckerGrants(actorId);
                    if (currentGrants.getCode() != 0) return currentGrants;
                }
                return replayDispatcher.validateReplayPermission(cmd);
            }
            if (AuditReplayBusinessPermissionGuard.DECISION_SUPER_ADMIN_REQUIRED.equals(permission.getMessage())
                    && "A".equals(cmd.domain()) && cmd.op() != null && cmd.op().startsWith("a1_")) {
                var accountPermission = replayDispatcher.validateReplayPermission(cmd);
                if (accountPermission.getCode() == 403) return accountPermission;
            }
            return permission;
        } catch (BizException denied) {
            return ApiResult.fail(denied.getCode(), denied.getMessage());
        }
    }

    private ApiResult<Void> approvalIntegrity(AuditOperationTicketEntity ticket, AuditReplayCommand cmd, Long actorId) {
        if (AuditReplayBusinessPermissionGuard.isE5Restore(cmd)) {
            if (cmd.params() == null || !cmd.params().containsKey("restoreExpectedUserId")) {
                return ApiResult.fail(409, "DEVICE_RESTORE_APPROVAL_SNAPSHOT_REQUIRED");
            }
            var target = AuditReplayBusinessPermissionGuard.e5RestoreTarget(cmd);
            var locks = lockMapper.selectActiveByTicketId(ticket.getOperationId());
            if (target == null || !target.id().equals(ticket.getObjectText()) || !"E".equals(ticket.getSourceDomain())
                    || !"fund".equals(ticket.getOperationType()) || !isTrue(ticket.getAmplifies())
                    || locks.size() != 1 || !target.equals(new AuditLockTarget(locks.get(0).getTargetDomain(),
                            locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
        }
        if (SponsorChangeService.supports(cmd)) {
            String subject = Objects.toString(cmd.params().get("subjectUserNo"), "");
            String target = Objects.toString(cmd.params().get("newSponsorUserNo"), "");
            var locks = lockMapper.selectActiveByTicketId(ticket.getOperationId()).stream()
                    .map(row -> new AuditLockTarget(row.getTargetDomain(), row.getTargetType(), row.getTargetId())).toList();
            if (!"C".equals(ticket.getSourceDomain()) || !subject.equals(ticket.getObjectText())
                    || locks.size() != 2 || !locks.containsAll(SponsorChangeService.locks(subject, target))) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
        }
        Long avatarMaker = A2ReplayContext.isAvatarCommand(cmd)
                ? boundMakerId(ticket.getCommandJson(), "avatarMakerAdminId") : null;
        if (A2ReplayContext.isAvatarCommand(cmd)) {
            var expectedTarget = A2ReplayContext.avatarTarget(cmd);
            var locks = lockMapper.selectActiveByTicketId(ticket.getOperationId());
            if (expectedTarget == null || !expectedTarget.id().equals(ticket.getObjectText())
                    || !"A".equals(ticket.getSourceDomain()) || locks == null || locks.size() != 1
                    || !ticket.getOperationId().equals(locks.get(0).getTicketId())
                    || !expectedTarget.equals(new AuditLockTarget(locks.get(0).getTargetDomain(),
                            locks.get(0).getTargetType(), locks.get(0).getTargetId())))
                return fail(OpsErrorCode.VALIDATION_FAILED, "A2_AVATAR_TARGET_MISMATCH");
            if (avatarMaker == null || actorId == null || !A2ReplayContext.hasAuthority("platform_a2_operation_approve")
                    || !A2ReplayContext.hasAuthority("platform_a1_write"))
                return fail(OpsErrorCode.FORBIDDEN, "A2_AVATAR_APPROVAL_REQUIRED");
        }
        if (A4RegistryApproval.isOperation(cmd)) {
            var target = A4RegistryApproval.target(cmd);
            var locks = lockMapper.selectActiveByTicketId(ticket.getOperationId());
            if (target == null || !"A".equals(ticket.getSourceDomain()) || !target.id().equals(ticket.getObjectText())
                    || !"param".equals(ticket.getOperationType()) || !Integer.valueOf(0).equals(ticket.getAmplifies())
                    || !Integer.valueOf(0).equals(ticket.getSos()) || !"超管".equals(ticket.getRoleGate())
                    || !Objects.equals(ticket.getReason(), cmd.params().get("proposalReason"))
                    || locks.size() != 1 || !target.equals(new AuditLockTarget(locks.get(0).getTargetDomain(),
                            locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
                return fail(OpsErrorCode.FORBIDDEN, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
        }
        boolean j1Restore = OpsKillSwitchService.isRestoreCommand(cmd);
        if (j1Restore || superAdminProposalCommand(cmd)) {
            var target = j1Restore ? OpsKillSwitchService.restoreTarget(cmd)
                    : LearningCourseActivationApproval.supports(cmd) ? LearningCourseActivationApproval.target(cmd)
                    : G4CatalogApproval.supports(cmd) ? G4CatalogApproval.TARGET
                    : HardwareQuotaApproval.supports(cmd) ? HardwareQuotaApproval.target(cmd)
                    : TeamFundApproval.supports(cmd) ? TeamFundApproval.target(cmd)
                    : G3MarketApproval.supports(cmd) ? G3MarketApproval.target(cmd)
                    : G2G7ParamApproval.supports(cmd) ? G2G7ParamApproval.target(cmd)
                    : H5GrowthApproval.supports(cmd) ? H5GrowthApproval.target(cmd)
                    : GiftCodeBatches.supports(cmd) ? GiftCodeBatches.target(cmd)
                    : G4DividendApproval.supports(cmd) ? G4DividendApproval.target(cmd)
                    : G4ParamApproval.supports(cmd) ? G4ParamApproval.target(cmd)
                    : H3GrowthApproval.supports(cmd) ? H3GrowthApproval.target(cmd)
                    : H4GrowthApproval.supports(cmd) ? H4GrowthApproval.target(cmd)
                    : H8RewardParamApproval.supports(cmd) ? H8RewardParamApproval.target(cmd)
                    : K1RiskApproval.supports(cmd) ? K1RiskApproval.target(cmd)
                    : K2OtpInitialApproval.supports(cmd) ? K2OtpInitialApproval.target(cmd)
                    : E2TaskPricingApproval.supports(cmd) ? E2TaskPricingApproval.target(cmd)
                    : TreasuryThresholdApproval.supports(cmd) ? TreasuryThresholdApproval.target(cmd)
                    : WithdrawalConfigApproval.target(cmd);
            var locks = lockMapper.selectActiveByTicketId(ticket.getOperationId());
            boolean initialSchedule = G3MarketApproval.supports(cmd) && target != null
                    && "nex_market_control".equals(target.type()) && "schedule".equals(target.id());
            boolean historicalH4 = H4GrowthApproval.supports(cmd) && target != null
                    && "h4_event_rule".equals(target.type()) && "evt-anniversary-spin".equals(target.id());
            boolean classificationMatches = j1Restore
                    ? target != null && "sos".equals(ticket.getOperationType()) && isTrue(ticket.getSos())
                        && isTrue(ticket.getAmplifies()) == OpsKillSwitchService.requiresRestoreCoverage(target)
                    : initialSchedule || historicalH4 || HardwareQuotaApproval.supports(cmd)
                    ? "param".equals(ticket.getOperationType()) && Integer.valueOf(0).equals(ticket.getAmplifies())
                    : "fund".equals(ticket.getOperationType()) && Integer.valueOf(1).equals(ticket.getAmplifies());
            if (target == null || !target.id().equals(ticket.getObjectText()) || !target.domain().equals(ticket.getSourceDomain())
                    || !classificationMatches
                    || locks.size() != 1 || !target.equals(new AuditLockTarget(locks.get(0).getTargetDomain(),
                        locks.get(0).getTargetType(), locks.get(0).getTargetId()))) {
                return fail(OpsErrorCode.FORBIDDEN, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
        }
        return ApiResult.ok();
    }

    private boolean canReadOwnProposal(AuditOperationTicketEntity ticket, AuditReplayCommand command, long actorId) {
        if (A4RegistryApproval.supports(command)) {
            return accessPolicy.canAccessOwnBusinessProposal(command, actorId);
        }
        if (G4ParamApproval.supports(command)) {
            Long maker = ticketMakerId(ticket, command);
            return maker != null && maker == actorId;
        }
        return (!G4CatalogApproval.supports(command) && accessPolicy.canAccessRecoveredProposal(ticket, command, actorId))
                || accessPolicy.canAccessOwnBusinessProposal(command, actorId);
    }

    private <T> T requireSuccess(ApiResult<T> result) {
        if (result == null || result.getCode() != 0) {
            if(result!=null && "MONTHLY_TARGET_POOL_INELIGIBLE".equals(result.getMessage()))throw MonthlyTargetPoolException.fromResult(result);
            if(result!=null && "MONTHLY_TARGET_REWARD_OUT_OF_RANGE".equals(result.getMessage()))throw MonthlyTargetRewardOutOfRangeException.fromResult(result);
            throw new ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection(
                    result == null ? 500 : result.getCode(),
                    result == null ? "A2_COMMAND_FAILED" : result.getMessage(), result);
        }
        return result.getData();
    }

    private String commandHash(Object actor, String operation, Object request) {
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("actor", actor == null ? "unknown" : actor);
            envelope.put("operation", operation);
            envelope.put("payload", request);
            return sha256(objectMapper.writeValueAsString(envelope));
        } catch (Exception ex) {
            throw new BizException(OpsErrorCode.VALIDATION_FAILED.httpStatus(), "A2_REQUEST_HASH_FAILED");
        }
    }

    private String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private ApiResult<AuditOperationTicket> decide(
            String idempotencyKey,
            String operationId,
            AuditOperationDecisionRequest request,
            String nextStatus,
            String auditAction) {
        return decide(idempotencyKey, operationId, request, nextStatus, auditAction, null, false);
    }

    private ApiResult<AuditOperationTicket> decide(
            String idempotencyKey,
            String operationId,
            AuditOperationDecisionRequest request,
            String nextStatus,
            String auditAction,
            String expectedStatus,
            boolean makerOnly) {
        ensureSeedData();
        String authenticatedOperator = AdminActorResolver.resolve(request == null ? null : request.operator());
        ApiResult<AuditOperationTicket> guard = requireMutation(idempotencyKey, request == null ? null : request.reason(),
                authenticatedOperator);
        if (guard != null) {
            return guard;
        }
        String lockedRefundOrder = null;
        if (promotions != null) {
            AuditOperationTicketEntity preview = ticketMapper.selectActiveByOperationId(normalizeText(operationId).toUpperCase(Locale.ROOT));
            if (preview != null && accessPolicy.canAccessTicket(preview)) {
                lockedRefundOrder = refundOrderNo(deserializeCommand(preview.getCommandJson()));
                if (lockedRefundOrder != null) promotions.lockOrderParticipants(lockedRefundOrder);
            }
        }
        AuditOperationTicketEntity ticket = ticketForUpdate(operationId).orElse(null);
        Long actorId = A2ReplayContext.authenticatedAdminId();
        AuditReplayCommand ticketCommand = ticket == null ? null : deserializeCommand(ticket.getCommandJson());
        Long makerId = ticket == null ? null : ticketMakerId(ticket, ticketCommand);
        if (!makerOnly) {
            var qualification = decisionQualification(ticket, ticketCommand, makerId, actorId, STATUS_APPROVED.equals(nextStatus));
            if (qualification.getCode() != 0) return ApiResult.fail(qualification.getCode(), qualification.getMessage());
        } else {
            if (ticket == null) return fail(OpsErrorCode.VALIDATION_FAILED, "A2_OPERATION_NOT_FOUND");
            if (!canAccessWithdrawal(ticket, ticketCommand, makerId, actorId)) return fail(OpsErrorCode.FORBIDDEN);
            if (expectedStatus != null && !status(ticket.getStatus()).equalsIgnoreCase(expectedStatus.trim()))
                return fail(OpsErrorCode.INVALID_STATE_TRANSITION, "A2_WITHDRAW_STALE");
            if (!STATUS_PENDING.equals(status(ticket.getStatus())))
                return fail(OpsErrorCode.INVALID_STATE_TRANSITION, "A2_OPERATION_ALREADY_TERMINAL");
            if (makerId == null) return fail(OpsErrorCode.INVALID_STATE_TRANSITION, "A2_MAKER_ID_UNVERIFIED");
            if (!makerId.equals(actorId)) return fail(OpsErrorCode.FORBIDDEN, "A2_WITHDRAW_MAKER_ONLY");
        }
        if (promotions != null && !Objects.equals(lockedRefundOrder, refundOrderNo(ticketCommand)))
            return fail(OpsErrorCode.INVALID_STATE_TRANSITION, "A2_REFUND_COMMAND_CHANGED");
        boolean makerMatches = Objects.equals(makerId, actorId);
        if (STATUS_APPROVED.equals(nextStatus) && replayBusinessPermissionGuard.supersededPurchaseRate(ticketCommand)) {
            // A pre-cutover ticket must release its lock without changing the legacy rates.
            nextStatus = STATUS_REJECTED;
            auditAction = "A2_OPERATION_REJECTED";
            ticket.setAfterValue("配置已失效：第 1、2 层按受益人等级，请在团队等级晋升设置调整。");
        }
        AuditReplayCommand cmd = STATUS_APPROVED.equals(nextStatus) ? ticketCommand : null;
        boolean f4Settlement = isF4Settlement(cmd);
        boolean skuCreate = AuditReplayBusinessPermissionGuard.skuCreateRequestId(cmd) != null;
        Long avatarMaker = A2ReplayContext.isAvatarCommand(cmd)
                ? boundMakerId(ticket.getCommandJson(), "avatarMakerAdminId") : null;
        // Refund participants were locked before the ticket; qualifications only read this locked transaction.
        if (STATUS_APPROVED.equals(nextStatus)) {
            devices.requireScopedCommandTarget(cmd, makerId);
            if (!Objects.equals(makerId, actorId)) devices.requireScopedCommandTarget(cmd, actorId);
            ApiResult<Void> preconditions = replayBusinessPermissionGuard.validateApprovalPreconditions(cmd);
            if (preconditions.getCode() != 0) {
                if (AuditApprovalRechecks.confirmed(cmd, preconditions.getCode(), preconditions.getMessage())) {
                    throw new ApprovalRecheckRejection(ticket, actorId, authenticatedOperator, idempotencyKey,
                            request.reason(), preconditions);
                }
                if (isF4BlockedAttempt(cmd, preconditions.getCode(), preconditions.getMessage())) {
                    throw new F4ApprovalBlocked(ticket, cmd, actorId, preconditions.getCode(), preconditions.getMessage());
                }
                return ApiResult.fail(preconditions.getCode(), preconditions.getMessage());
            }
            String reissueSummary = replayBusinessPermissionGuard.vRankReissueSummary(cmd);
            if (reissueSummary != null && !reissueSummary.equals(ticket.getAfterValue())) {
                throw new ApprovalRecheckRejection(ticket, actorId, authenticatedOperator, idempotencyKey,
                        request.reason(), ApiResult.fail(409, "F1_UVT_REISSUE_REVIEW_CHANGED"));
            }
            var pendingOperation = PendingApprovalProjection.operation(cmd);
            if (pendingOperation != null) {
                String targetId = pendingActionId(cmd, pendingOperation);
                if (targetId != null && (lockMapper.countActiveByOtherTicket(pendingOperation.domain(),
                        pendingOperation.targetType(), targetId, ticket.getOperationId()) > 0
                        || ("H".equals(pendingOperation.domain()) && lockMapper.countActiveByOtherTicket("H",
                        "trial_session", targetId.substring("trial-".length()), ticket.getOperationId()) > 0))) {
                    return ApiResult.fail(409, "OBJECT_LOCKED_BY_A2");
                }
            }
            AuditReplayContext ctx = new AuditReplayContext(
                    authenticatedOperator, request.reason().trim(), idempotencyKey.trim());
            if (avatarMaker != null) {
                A2ReplayContext.enterAvatarApproval(ticket.getOperationId(), avatarMaker,
                        actorId, deserializeCommand(ticket.getCommandJson()));
            } else if (LearningCourseActivationApproval.supports(cmd)) {
                A2ReplayContext.enterCourseActivationApproval(ticket.getOperationId(), cmd);
            } else if (G4CatalogApproval.supports(cmd)) {
                A2ReplayContext.enterGenesisCatalogApproval(ticket.getOperationId(), cmd);
            } else {
                A2ReplayContext.enterReplay(ticket.getOperationId());
            }
            try {
                ApiResult<?> replayResult;
                try {
                    replayResult = replayDispatcher.dispatch(cmd, ctx);
                } catch (BizException failure) {
                    if (AuditApprovalRechecks.confirmed(cmd, failure)) {
                        throw new ApprovalRecheckRejection(ticket, actorId, authenticatedOperator, idempotencyKey,
                                request.reason(), ApiResult.fail(failure.getCode(), failure.getMessage(), failure.errorData()));
                    }
                    if (isF4BlockedAttempt(cmd, failure.getCode(), failure.getMessage())) {
                        throw new F4ApprovalBlocked(ticket, cmd, actorId, failure.getCode(), failure.getMessage());
                    }
                    throw failure;
                }
                if (replayResult.getCode() != 0) {
                    if("MONTHLY_TARGET_POOL_INELIGIBLE".equals(replayResult.getMessage()))throw MonthlyTargetPoolException.fromResult(replayResult);
                    if("MONTHLY_TARGET_REWARD_OUT_OF_RANGE".equals(replayResult.getMessage()))throw MonthlyTargetRewardOutOfRangeException.fromResult(replayResult);
                    if (AuditApprovalRechecks.confirmed(cmd, replayResult.getCode(), replayResult.getMessage())
                            || (WithdrawalConfigApproval.bankChannelEnable(cmd) && replayResult.getCode() == 503
                            && BankChannelOperatorPolicy.COVERAGE_UNAVAILABLE.equals(replayResult.getMessage()))) {
                        throw new ApprovalRecheckRejection(ticket, actorId, authenticatedOperator, idempotencyKey,
                                request.reason(), replayResult);
                    }
                    if (isF4BlockedAttempt(cmd, replayResult.getCode(), replayResult.getMessage())) {
                        throw new F4ApprovalBlocked(ticket, cmd, actorId, replayResult.getCode(), replayResult.getMessage());
                    }
                    if (replayResult.getCode() == 409 && "HARDWARE_QUOTA_TIER_STALE_OR_MISSING".equals(replayResult.getMessage())) {
                        return rejectionResult(replayResult);
                    }
                    return ApiResult.fail(replayResult.getCode(), replayResult.getMessage());
                }
                if (GiftCodeBatches.supports(cmd)) {
                    var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.valueToTree(cmd);
                    var result = objectMapper.valueToTree(replayResult.getData());
                    ((com.fasterxml.jackson.databind.node.ObjectNode) stored.get("params"))
                            .set("checkedValue", result.required("checkedValue"));
                    ticket.setCommandJson(stored.toString());
                }
                if (SponsorChangeService.supports(cmd)) {
                    storeSponsorResult(ticket, "sponsorChangeResult", replayResult.getData());
                }
                if (f4Settlement) {
                    if (!(replayResult.getData() instanceof F4SettlementResult actual)) {
                        throw new IllegalStateException("F4_APPROVAL_RESULT_MISSING");
                    }
                    storeF4Result(ticket, F4_BUSINESS_RESULT, actual);
                }
                if (skuCreate) {
                    if (!(replayResult.getData() instanceof DeviceSkuView sku) || !StringUtils.hasText(sku.skuId())) {
                        throw new IllegalStateException("SKU_CREATE_APPROVAL_RESULT_MISSING");
                    }
                    storeSkuCreateResult(ticket, sku);
                }
                if (TeamFundApproval.isSettlement(cmd) && replayResult.getData() instanceof SettlementResult settlement) {
                    Long eventId = settlement.commissionEventId();
                    String summary;
                    if (settlement.replayed()) {
                        summary = "此结算日已有结果";
                    } else if (eventId != null) {
                        summary = "已结算 " + settlement.amountUsdt().stripTrailingZeros().toPlainString() + " USDT";
                    } else if ("F3_PLATFORM_CAP_ZERO".equals(settlement.reason())) {
                        summary = "本次未结算（平台封顶为 0）";
                    } else {
                        summary = "本次未结算" + (StringUtils.hasText(settlement.reason()) ? " · " + settlement.reason() : "");
                    }
                    ticket.setAfterValue(eventId == null ? summary : summary + " · 奖励记录 " + eventId);
                }
                if ("F".equalsIgnoreCase(cmd.domain()) && "f_reward_payout_action".equalsIgnoreCase(cmd.op())) {
                    String f1After = f1RewardPayoutAfterValue(replayResult.getData());
                    if (f1After != null) ticket.setAfterValue(f1After);
                }
                if ("F".equalsIgnoreCase(cmd.domain()) && "f5_commission_reverse".equalsIgnoreCase(cmd.op())
                        && replayResult.getData() instanceof Map<?, ?> data && data.get("pendingRecoveryAmount") instanceof BigDecimal pending
                        && pending.signum() > 0) {
                    ticket.setAfterValue("已扣回 " + data.get("recoveredAmount") + " USDT · 待追回 "
                            + pending.stripTrailingZeros().toPlainString() + " USDT");
                }
            } finally {
                A2ReplayContext.exitReplay();
            }
            releaseLock(ticket.getOperationId());
        } else {
            // reject / withdrawn:删锁,目标域不动(原值恢复)
            if (GiftCodeBatches.supports(ticketCommand)) {
                giftBatches.decision(ticketCommand, ticket.getOperationId(),
                        "withdrawn".equals(nextStatus) ? "WITHDRAWN" : "REJECTED", null);
                // A blocked approval remains in the attempt audit, never in the later manual decision.
                var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.valueToTree(ticketCommand);
                stored.remove(APPROVAL_FAILURE_REASON);
                ticket.setCommandJson(stored.toString());
            }
            releaseLock(ticket.getOperationId());
        }
        ticket.setStatus(nextStatus);
        ticket.setDecisionReason(A2RuntimePolicy.reasonExcerpt(request.reason(), 512));
        ticket.setDecidedAt(LocalDateTime.now());
        int updated = ticketMapper.updateById(ticket);
        if (GiftCodeBatches.supports(ticketCommand) && updated != 1)
            throw new IllegalStateException("GIFT_CODE_APPROVAL_UPDATE_FAILED");
        if (f4Settlement && updated != 1) throw new IllegalStateException("F4_APPROVAL_RESULT_UPDATE_FAILED");
        if (skuCreate && updated != 1) throw new IllegalStateException("SKU_CREATE_APPROVAL_RESULT_UPDATE_FAILED");
        if (SponsorChangeService.supports(ticketCommand) && updated != 1) {
            throw new IllegalStateException("SPONSOR_CHANGE_APPROVAL_UPDATE_FAILED");
        }
        if (promotions != null && lockedRefundOrder != null
                && (STATUS_REJECTED.equals(nextStatus) || "withdrawn".equals(nextStatus))) {
            promotions.clearA2Refund(ticket.getOperationId(), lockedRefundOrder);
        }
        recordDecision(ticket, auditAction, authenticatedOperator,
                decisionDetail(ticket, nextStatus, idempotencyKey, request.reason()));
        return ApiResult.ok(toTicket(ticket, makerMatches));
    }

    private void storeSponsorResult(AuditOperationTicketEntity ticket, String key, Object value) {
        try {
            var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(ticket.getCommandJson());
            stored.set(key, objectMapper.valueToTree(value));
            ticket.setCommandJson(objectMapper.writeValueAsString(stored));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("SPONSOR_CHANGE_APPROVAL_RESULT_WRITE_FAILED", ex);
        }
    }

    private void storeSkuCreateResult(AuditOperationTicketEntity ticket, DeviceSkuView sku) {
        try {
            var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.reader()
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(ticket.getCommandJson());
            stored.put(RESULT_SKU_ID, sku.skuId());
            stored.put(RESULT_SKU_STATUS, sku.status());
            ticket.setCommandJson(objectMapper.writeValueAsString(stored));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("SKU_CREATE_APPROVAL_RESULT_WRITE_FAILED", invalid);
        }
    }

    private String resultSkuId(AuditOperationTicketEntity ticket, AuditReplayCommand command) {
        if (!STATUS_APPROVED.equals(ticket.getStatus()) || AuditReplayBusinessPermissionGuard.skuCreateRequestId(command) == null) {
            return null;
        }
        try {
            return objectMapper.readTree(ticket.getCommandJson()).path(RESULT_SKU_ID).textValue();
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("SKU_CREATE_APPROVAL_RESULT_READ_FAILED", invalid);
        }
    }

    private static boolean isF4Settlement(AuditReplayCommand command) {
        return command != null && "F".equals(command.domain())
                && ("f4_leaderboard_period_payout".equals(command.op()) || "f4_pool_settle".equals(command.op()));
    }

    private static boolean isF4BlockedAttempt(AuditReplayCommand command, int code, String reason) {
        return isF4Settlement(command) && ((code == 409 && "F4_LEADERBOARD_PAUSED".equals(reason))
                || (code == 422 && "COVERAGE_BELOW_REDLINE".equals(reason)));
    }

    private void storeF4Result(AuditOperationTicketEntity ticket, String field, F4SettlementResult result) {
        try {
            var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(ticket.getCommandJson());
            if (F4_BUSINESS_RESULT.equals(field)) stored.remove(LAST_F4_APPROVAL_ATTEMPT_RESULT);
            stored.set(field, objectMapper.valueToTree(result));
            ticket.setCommandJson(objectMapper.writeValueAsString(stored));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("F4_APPROVAL_RESULT_WRITE_FAILED", invalid);
        }
    }

    private Runnable approvalRollbackFinalizer(RuntimeException failure) {
        if (failure instanceof ApprovalRecheckRejection recheck) return () -> finalizeApprovalRecheck(recheck);
        if (failure instanceof F4ApprovalBlocked blocked) return () -> finalizeF4BlockedApproval(blocked);
        return null;
    }

    private void finalizeF4BlockedApproval(F4ApprovalBlocked failure) {
        Long actorId = A2ReplayContext.authenticatedAdminId();
        if (!Objects.equals(actorId, failure.actorId)) throw new IllegalStateException("F4 approval actor changed");
        var ticket = ticketForUpdate(failure.operationId).orElse(null);
        if (ticket == null || !STATUS_PENDING.equals(ticket.getStatus())) return;
        var command = deserializeCommand(ticket.getCommandJson());
        if (!isF4Settlement(command) || !Objects.equals(command, failure.command)) return;
        if (decisionQualification(ticket, command, ticketMakerId(ticket, command), actorId, true).getCode() != 0) return;

        // The ticket lock was released on rollback. A later attempt may have recorded its result first.
        var previous = lastF4ApprovalAttemptResult(ticket, command);
        if (previous != null && previous.attemptedAt() != null
                && !Instant.parse(failure.result.attemptedAt()).isAfter(Instant.parse(previous.attemptedAt()))) return;
        storeF4Result(ticket, LAST_F4_APPROVAL_ATTEMPT_RESULT, failure.result);
        if (ticketMapper.updateById(ticket) != 1) throw new IllegalStateException("F4 approval attempt update failed");
    }

    private void finalizeApprovalRecheck(ApprovalRecheckRejection failure) {
        Long actorId = A2ReplayContext.authenticatedAdminId();
        if (!Objects.equals(actorId, failure.actorId)) {
            throw new IllegalStateException("A2 approval recheck actor changed");
        }
        AuditReplayCommand originalCommand = deserializeCommand(failure.commandJson);
        String refundOrder = refundOrderNo(originalCommand);
        if (promotions != null && refundOrder != null) promotions.lockOrderParticipants(refundOrder);
        var ticket = ticketForUpdate(failure.operationId).orElse(null);
        if (ticket == null) throw new IllegalStateException("A2 approval recheck ticket disappeared");
        String currentStatus = normalizeText(ticket.getStatus()).toLowerCase(Locale.ROOT);
        if (TERMINAL_STATUSES.contains(currentStatus)) return;
        if (!STATUS_PENDING.equals(currentStatus) || !Objects.equals(failure.commandJson, ticket.getCommandJson())) {
            throw new IllegalStateException("A2 approval recheck snapshot changed");
        }
        if (decisionQualification(ticket, originalCommand, ticketMakerId(ticket, originalCommand), actorId, true)
                .getCode() != 0) {
            throw new IllegalStateException("A2 approval recheck authorization changed");
        }
        try {
            var stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(ticket.getCommandJson());
            stored.put(APPROVAL_FAILURE_REASON, failure.getMessage());
            if (SponsorChangeService.supports(originalCommand) && failure.response() instanceof ApiResult<?> failed
                    && failed.getData() instanceof Map<?, ?> data) {
                stored.set("staleReasons", objectMapper.valueToTree(data.get("staleReasons")));
            }
            ticket.setCommandJson(objectMapper.writeValueAsString(stored));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("A2 approval snapshot cannot store its recheck result", invalid);
        }
        boolean keepPending = WithdrawalConfigApproval.bankChannelEnable(originalCommand)
                && BankChannelOperatorPolicy.COVERAGE_UNAVAILABLE.equals(failure.getMessage());
        if (GiftCodeBatches.supports(originalCommand)) {
            keepPending = GiftCodeBatches.UNAVAILABLE.equals(failure.getMessage());
            giftBatches.decision(originalCommand, ticket.getOperationId(),
                    keepPending ? "PENDING" : "REJECTED", failure.getMessage());
        }
        if (!keepPending) {
            ticket.setStatus(STATUS_REJECTED);
            ticket.setDecisionReason(A2RuntimePolicy.reasonExcerpt(failure.decisionReason, 512));
            ticket.setDecidedAt(LocalDateTime.now());
        }
        if (ticketMapper.updateById(ticket) != 1) {
            throw new IllegalStateException("A2 approval recheck ticket update failed");
        }
        if (!keepPending) {
            releaseLock(ticket.getOperationId());
            if (promotions != null && refundOrder != null) promotions.clearA2Refund(ticket.getOperationId(), refundOrder);
        }
        var detail = decisionDetail(ticket, ticket.getStatus(), failure.idempotencyKey, failure.decisionReason);
        detail.put("attemptedDecision", "approved");
        detail.put(APPROVAL_FAILURE_REASON, failure.getMessage());
        recordDecision(ticket, keepPending ? "A2_OPERATION_APPROVAL_BLOCKED" : "A2_OPERATION_REJECTED", failure.operator, detail);
    }

    private void recordDecision(AuditOperationTicketEntity ticket, String action, String operator, Map<String, Object> detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType("A2_OPERATION")
                .resourceId(ticket.getOperationId())
                .bizNo(ticket.getOperationId())
                .actorType("ADMIN")
                .actorUsername(operator)
                .result("SUCCESS")
                .riskLevel(operationRiskLevel(ticket))
                .detail(detail)
                .build());
    }

    private static final class ApprovalRecheckRejection extends AdminCommandBusinessRejection {
        private final String operationId;
        private final String commandJson;
        private final Long actorId;
        private final String operator;
        private final String idempotencyKey;
        private final String decisionReason;

        private ApprovalRecheckRejection(AuditOperationTicketEntity ticket, Long actorId, String operator,
                String idempotencyKey, String decisionReason, ApiResult<?> failure) {
            super(failure.getCode(), failure.getMessage(), failure);
            this.operationId = ticket.getOperationId();
            this.commandJson = ticket.getCommandJson();
            this.actorId = actorId;
            this.operator = operator;
            this.idempotencyKey = idempotencyKey;
            this.decisionReason = decisionReason.trim();
        }
    }

    private static final class F4ApprovalBlocked extends AdminCommandBusinessRejection {
        private final String operationId;
        private final AuditReplayCommand command;
        private final Long actorId;
        private final F4SettlementResult result;

        private F4ApprovalBlocked(AuditOperationTicketEntity ticket, AuditReplayCommand command, Long actorId,
                int code, String reason) {
            this(ticket, command, actorId, code, F4SettlementResult.blockedAttempt(reason, Instant.now()));
        }

        private F4ApprovalBlocked(AuditOperationTicketEntity ticket, AuditReplayCommand command, Long actorId,
                int code, F4SettlementResult result) {
            super(code, result.reasonCode(), ApiResult.fail(code, result.reasonCode(), Map.of("businessResult", result)));
            this.operationId = ticket.getOperationId();
            this.command = command;
            this.actorId = actorId;
            this.result = result;
        }
    }

    /**
     * F1-BE-19: the F1 replay response already carries the real voucher disposition and the
     * {@code REDEEMED_AMOUNT_UNKNOWN} reason for legacy used vouchers. Keep that result on the
     * approved ticket so the decision receipt, ticket detail and same-key replay all expose it.
     */
    private String f1RewardPayoutAfterValue(Object result) {
        if (!(result instanceof Map<?, ?> data)) return null;
        Object disposition = data.get("voucherClawback");
        if (disposition == null || !StringUtils.hasText(String.valueOf(disposition))) return null;
        StringBuilder text = new StringBuilder("已冲正 · 券处置: ").append(disposition);
        Object reason = data.get("clawbackSkippedReason");
        if (reason != null && StringUtils.hasText(String.valueOf(reason))) {
            text.append(" · 未扣回原因: ").append(reason);
        }
        Object amount = data.get("clawbackAmountUsdt");
        if (amount != null && StringUtils.hasText(String.valueOf(amount))) {
            text.append(" · 已扣回: ").append(amount).append(" USDT");
        }
        return text.length() <= 1024 ? text.toString() : text.substring(0, 1024);
    }

    private static boolean superAdminProposalCommand(AuditReplayCommand command) {
        return WithdrawalConfigApproval.supports(command) || TreasuryThresholdApproval.supports(command)
                || LearningCourseActivationApproval.supports(command)
                || E2TaskPricingApproval.supports(command) || TeamFundApproval.supports(command)
                || HardwareQuotaApproval.supports(command)
                || G3MarketApproval.supports(command) || H8RewardParamApproval.supports(command)
                || G2G7ParamApproval.supports(command)
                || G4CatalogApproval.supports(command) || G4DividendApproval.supports(command)
                || G4ParamApproval.supports(command) || H5GrowthApproval.supports(command)
                || GiftCodeBatches.supports(command)
                || H3GrowthApproval.supports(command)
                || H4GrowthApproval.supports(command) || K1RiskApproval.supports(command) || K2OtpInitialApproval.supports(command);
    }

    private String refundOrderNo(AuditReplayCommand command) {
        if (command == null || !"E".equals(command.domain()) || !E4_ORDER_REFUND.equals(command.op())
                || command.params() == null || !(command.params().get("orderNo") instanceof String orderNo)
                || !StringUtils.hasText(orderNo)) return null;
        return orderNo.trim();
    }

    private String operationRiskLevel(AuditOperationTicketEntity ticket) {
        if (ticket == null) {
            return "MEDIUM";
        }
        return isTrue(ticket.getAmplifies()) || isTrue(ticket.getSos()) || "acct".equals(ticket.getOperationType())
                ? "HIGH"
                : "MEDIUM";
    }

    private Map<String, Object> decisionDetail(
            AuditOperationTicketEntity ticket, String status, String idempotencyKey, String reason) {
        AuditReplayCommand command = deserializeCommand(ticket.getCommandJson());
        // Keep the recovery key and domain in the bounded audit entry. The ticket retains the full review.
        String before = TeamFundApproval.supports(command) || G3MarketApproval.supports(command) ? ticket.getBeforeValue() : auditReviewValue(ticket, "before");
        String after = TeamFundApproval.supports(command) || G3MarketApproval.supports(command) ? ticket.getAfterValue() : auditReviewValue(ticket, "after");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operationId", ticket.getOperationId());
        detail.put("status", status);
        detail.put("action", ticket.getAction());
        detail.put("resource", ticket.getObjectText());
        detail.put("before", before);
        detail.put("after", after);
        detail.put("delta", before + " -> " + after);
        detail.put("type", ticket.getOperationType());
        detail.put("amplifies", isTrue(ticket.getAmplifies()));
        detail.put("sos", isTrue(ticket.getSos()));
        detail.put("reason", A2RuntimePolicy.reasonForAudit(reason));
        detail.put("idempotencyKey", idempotencyKey.trim());
        String createRequestId = AuditReplayBusinessPermissionGuard.skuCreateRequestId(command);
        if (createRequestId != null) {
            detail.put("createRequestId", createRequestId);
            String skuId = resultSkuId(ticket, command);
            if (skuId != null) detail.put(RESULT_SKU_ID, skuId);
        }
        if (AuditReplayBusinessPermissionGuard.isE3Config(command)) {
            detail.put("domain", "E");
            return detail;
        }
        detail.put("domain", TreasuryThresholdApproval.supports(command) || E2TaskPricingApproval.supports(command)
                || AuditReplayBusinessPermissionGuard.isE5Restore(command)
                || LearningCourseActivationApproval.supports(command) || OpsI18nLearningService.isCourseRewardAdjustment(command)
                || OpsI18nLearningService.isCourseRewardRangeAdjustment(command) || TeamFundApproval.supports(command) || HardwareQuotaApproval.supports(command)
                || G3MarketApproval.supports(command) || H8RewardParamApproval.supports(command)
                || G4CatalogApproval.supports(command) || G4DividendApproval.supports(command)
                || G4ParamApproval.supports(command) || H5GrowthApproval.supports(command)
                || GiftCodeBatches.supports(command)
                || H3GrowthApproval.supports(command)
                || H4GrowthApproval.supports(command) || K1RiskApproval.supports(command)
                || K2OtpInitialApproval.supports(command)
                ? ticket.getSourceDomain() : inferAuditDomain(ticket.getAction(), ticket.getObjectText()));
        return detail;
    }

    private <T> ApiResult<T> requireMutation(String idempotencyKey, String reason, String operator) {
        if (!StringUtils.hasText(idempotencyKey)) {
            return fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        int minimum = currentReasonMinChars();
        try {
            A2RuntimePolicy.validateReason(reason, minimum);
        } catch (BizException ex) {
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        }
        if (!StringUtils.hasText(operator)) {
            return fail(OpsErrorCode.VALIDATION_FAILED, "OPERATOR_REQUIRED");
        }
        return null;
    }

    private ApiResult<AuditMechanismParam> requireMechanismMutation(
            String idempotencyKey, String paramKey, AuditMechanismParamUpdateRequest request, String operator) {
        boolean reasonPolicyMissing = configRepository.findActiveByKey(A2RuntimePolicy.REASON_MIN_KEY)
                .map(PlatformConfigItem::configValue).filter(StringUtils::hasText).isEmpty();
        if (!reasonPolicyMissing) {
            return requireMutation(idempotencyKey, request == null ? null : request.reason(), operator);
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            return fail(OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED, OpsErrorCode.IDEMPOTENCY_KEY_REQUIRED.name());
        }
        if (!"ttl".equalsIgnoreCase(normalizeText(paramKey)) || request == null) {
            return ApiResult.fail(503, "A2_REASON_POLICY_UNAVAILABLE");
        }
        try {
            int proposedMinimum = A2RuntimePolicy.parseReasonMinChars(normalizeReasonMin(request.value()));
            A2RuntimePolicy.validateReason(request.reason(), proposedMinimum);
        } catch (BizException | IllegalArgumentException ex) {
            int code = ex instanceof BizException biz ? biz.getCode() : OpsErrorCode.VALIDATION_FAILED.httpStatus();
            return ApiResult.fail(code, ex.getMessage());
        }
        if (!StringUtils.hasText(operator)) {
            return fail(OpsErrorCode.VALIDATION_FAILED, "OPERATOR_REQUIRED");
        }
        return null;
    }

    public int currentReasonMinChars() {
        String configured = configRepository.findActiveByKey(A2RuntimePolicy.REASON_MIN_KEY)
                .map(PlatformConfigItem::configValue)
                .filter(StringUtils::hasText)
                .orElseThrow(() -> new BizException(503, "A2_REASON_POLICY_UNAVAILABLE"));
        return A2RuntimePolicy.parseReasonMinChars(configured);
    }

    private String defaultMechanismValue(String key) {
        return switch (key) {
            case "ttl" -> "8 字";
            case "retention" -> "13 个月";
            case "schema" -> "v3";
            default -> "";
        };
    }

    /** 释放目标对象锁(approve/reject 后调用,物理删除 nx_audit_object_lock 行,放开 uk_target 唯一键).单锁/多锁均按 ticketId 全删。 */
    private void releaseLock(String operationId) {
        java.util.List<AuditObjectLockEntity> locks = lockMapper.selectActiveByTicketId(operationId);
        for (AuditObjectLockEntity lock : locks) {
            lockMapper.deleteById(lock.getId());
        }
    }

    private String pendingActionId(AuditReplayCommand command, PendingApprovalProjection.Operation operation) {
        Object value = command.params() == null ? null : command.params().get(operation.idField());
        if (!(value instanceof String id) || id.isBlank() || id.trim().length() > 128) return null;
        return "H".equals(operation.domain()) ? growth.canonicalTrialSessionId(id) : id.trim();
    }

    /** 反序列化回放指令;空或解析失败返回 null。 */
    private AuditReplayCommand deserializeCommand(String commandJson) {
        if (!StringUtils.hasText(commandJson)) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode stored = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(commandJson);
            stored.remove(APPROVAL_FAILURE_REASON);
            stored.remove(F4_BUSINESS_RESULT);
            stored.remove(LAST_F4_APPROVAL_ATTEMPT_RESULT);
            stored.remove(List.of(RESULT_SKU_ID, RESULT_SKU_STATUS));
            if ("E".equals(stored.path("domain").asText())
                    && Set.of("e1_bundle_discount", E4_ORDER_REFUND).contains(stored.path("op").asText())) {
                return objectMapper.treeToValue(stored, AuditReplayCommand.class);
            }
            stored.remove("avatarMakerAdminId");
            stored.remove(RoleGrantsDiff.FIELD);
            stored.remove(V8PromotionSnapshot.FIELD);
            stored.remove(WITHDRAWAL_CONFIG_CHANGES);
            stored.remove(A4RegistryApproval.MAKER_FIELD);
            var skuReview = stored.remove("skuReview");
            stored.remove(HostingCenterService.REVIEW_FIELD);
            stored.remove(CatalogProductSeriesService.REVIEW_FIELD);
            stored.remove("ambassadorPolicyReview");
            var version=stored.remove("ruleStatusReviewVersion");
            if("E".equals(stored.path("domain").asText()) && "e2_task_status".equals(stored.path("op").asText())
                    && stored.path("params") instanceof com.fasterxml.jackson.databind.node.ObjectNode params) {
                params.remove("reviewedRuleVersion");
                if(version!=null)params.set("reviewedRuleVersion",version);
            }
            var courseRewardReview = stored.remove(CourseRewardReview.PARAM);
            AuditReplayCommand command = objectMapper.treeToValue(stored, AuditReplayCommand.class);
            // Old SKU tickets kept unknown request parameters without presenting them for approval.
            if (AuditReplayBusinessPermissionGuard.isSkuCreate(command) && command.params() != null
                    && (skuReview == null || !skuReview.path("createRequestId").isTextual())) {
                command.params().remove("createRequestId");
            }
            if (isSkuReviewCommand(command) && command.params() != null
                    && (skuReview == null || !com.fasterxml.jackson.databind.node.BooleanNode.TRUE.equals(
                            skuReview.path("storeDisplayControlsReviewed")))) {
                command.params().remove("displaySoldBase");
                command.params().remove("liveActivityVisible");
            }
            if (isSkuReviewCommand(command) && command.params() != null
                    && (skuReview == null || !com.fasterxml.jackson.databind.node.BooleanNode.TRUE.equals(
                            skuReview.path("storeSortOrderReviewed")))) {
                command.params().remove("storeSortOrder");
            }
            if (OpsI18nLearningService.isCourseRewardAdjustment(command) && command.params() != null) {
                command.params().remove(CourseRewardReview.PARAM);
                if (courseRewardReview != null) {
                    command.params().put(CourseRewardReview.PARAM, objectMapper.treeToValue(courseRewardReview, CourseRewardReview.class));
                }
            }
            return command;
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean isSkuReviewCommand(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain())
                && ("e1_sku_create".equals(command.op()) || "e1_sku_update".equals(command.op()));
    }

    private boolean isCatalogSeriesCommand(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && CatalogProductSeriesService.OPERATION.equals(command.op());
    }

    private boolean isHostingCenterCommand(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && HostingCenterService.OPERATION.equals(command.op());
    }

    // H4 keeps complete review data in its bound command; audit summaries keep the recovery key structured.
    private String auditReviewValue(AuditOperationTicketEntity ticket, String side) {
        var command = deserializeCommand(ticket.getCommandJson());
        if (A4RegistryApproval.supports(command) || H4GrowthApproval.supports(command) || LearningCourseActivationApproval.supports(command)
                || E2TaskPricingApproval.isLifecycle(command) || HardwareQuotaApproval.supports(command)) {
            return "before".equals(side) ? ticket.getBeforeValue() : ticket.getAfterValue();
        }
        return reviewValue(ticket, side);
    }

    private String reviewValue(AuditOperationTicketEntity ticket, String side) {
        var command = deserializeCommand(ticket.getCommandJson());
        if (GiftCodeBatches.supports(command)) {
            var params = command.params();
            if ("before".equals(side)) {
                var fields = new LinkedHashMap<String,Object>();
                fields.put("batchId",params.get("batchId"));
                fields.put("values",params.get("values"));
                if (params.containsKey("productName")) fields.put("productName",params.get("productName"));
                fields.put("submittedValue",params.get("submittedValue"));
                return objectMapper.valueToTree(fields).toPrettyString();
            }
            return params.containsKey("checkedValue")
                    ? objectMapper.valueToTree(params.get("checkedValue")).toPrettyString() : "未批准";
        }
        if (HardwareQuotaApproval.supports(command) && "after".equals(side)) {
            return objectMapper.valueToTree(command.params().get("values")).toPrettyString();
        }
        if (A4RegistryApproval.supports(command) && "after".equals(side)) {
            return A4RegistryApproval.reviewAfter(command);
        }
        if ((LearningCourseActivationApproval.supports(command) || E2TaskPricingApproval.isLifecycle(command))
                && command.params() != null
                && command.params().get(side + "Review") instanceof String review) {
            return review;
        }
        if (H4GrowthApproval.supports(command)) {
            try {
                if ("h4_legacy_event_reward_update".equals(command.op())) {
                    String change = H4TicketReviewText.legacyRewardChange(objectMapper,
                            command.params().get("expectedState"), command.params().get("values"), "before".equals(side));
                    if (change != null) return change;
                }
                if ("h4_wheel_tier_update".equals(command.op())) {
                    String changes = H4TicketReviewText.wheelTierChanges(objectMapper,
                            command.params().get("expectedState"), command.params().get("values"), "before".equals(side));
                    if (changes != null) return changes;
                }
                if ("h4_wheel_probabilities_update".equals(command.op())) {
                    String changes = H4TicketReviewText.probabilityChanges(objectMapper,
                            command.params().get("expectedState"), command.params().get("values"), "before".equals(side));
                    if (changes != null) return changes;
                }
                String operationChanges = H4TicketReviewText.remainingOperationChanges(objectMapper, command.op(),
                        command.params().get("expectedState"), command.params().get("values"), "before".equals(side));
                if (Set.of("h4_event_rule_enable", "h4_legacy_event_open").contains(command.op())) {
                    String copy = H4TicketReviewText.publicationCopy(objectMapper,
                            command.params().get("before".equals(side) ? "eventCopyBefore" : "eventCopy"));
                    if (operationChanges != null) return operationChanges + "；" + copy;
                    String snapshot = "before".equals(side) ? "expectedState" : "values";
                    return H4TicketReviewText.render(objectMapper, objectMapper.writeValueAsString(command.params().get(snapshot)))
                            + "；" + copy;
                }
                if (operationChanges != null) return operationChanges;
                if (!command.params().containsKey("expectedState") || !command.params().containsKey("values")) {
                    return "原票缺少冻结快照，无法核对变更";
                }
                if ("before".equals(side)) {
                    Object state = command.params().get("expectedState");
                    if (command.params().get("eventCopyBefore") instanceof String originalCopy) {
                        var original = objectMapper.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(state);
                        original.put("localized", originalCopy);
                        state = original;
                    }
                    return H4TicketReviewText.render(objectMapper, objectMapper.writeValueAsString(state));
                }
                var values = objectMapper.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(command.params().get("values"));
                if (command.params().containsKey("eventCopy")) {
                    values.set("localized", objectMapper.valueToTree(command.params().get("eventCopy")));
                }
                return H4TicketReviewText.render(objectMapper, objectMapper.writeValueAsString(values));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                return "原票冻结快照格式不可核对";
            }
        }
        String reviewKey = isSkuReviewCommand(command) ? "skuReview"
                : isHostingCenterCommand(command) ? HostingCenterService.REVIEW_FIELD
                : isCatalogSeriesCommand(command) ? CatalogProductSeriesService.REVIEW_FIELD
                : G3MarketApproval.supports(command) ? "marketPolicyReview"
                : TeamFundApproval.isVRank(command) ? "vrankPolicyReview"
                : TeamFundApproval.supports(command) && !TeamFundApproval.isSettlement(command) ? "ambassadorPolicyReview" : null;
        if (reviewKey != null) {
            try {
                var value = objectMapper.readTree(ticket.getCommandJson()).path(reviewKey).path(side);
                if (value.isTextual()) return value.textValue();
            } catch (Exception ignored) {
                // Historical tickets without review metadata retain their original summaries.
            }
        }
        return "before".equals(side) ? ticket.getBeforeValue() : ticket.getAfterValue();
    }

    private Long boundMakerId(String commandJson, String field) {
        try {
            var maker = objectMapper.readTree(commandJson).get(field);
            if (maker == null || !maker.isIntegralNumber() || !maker.canConvertToLong()) return null;
            long id = maker.longValue();
            return id > 0 && id <= 9_007_199_254_740_991L ? id : null;
        } catch (Exception ex) { return null; }
    }

    private Map<String, PlatformConfigItem> loadConfigMap(Collection<String> groups) {
        return configRepository.findActiveByGroups(groups).stream()
                .collect(Collectors.toMap(
                        PlatformConfigItem::configKey,
                        item -> item,
                        (left, right) -> left,
                        LinkedHashMap::new));
    }

    private List<AuditOperationTicketEntity> ticketRows(AuditLogQueryRequest filter, boolean ownOnly) {
        return ticketMapper.selectList(new LambdaQueryWrapper<AuditOperationTicketEntity>()
                        .eq(AuditOperationTicketEntity::getIsDeleted, 0)
                        .orderByDesc(AuditOperationTicketEntity::getCreatedAt)
                        .orderByDesc(AuditOperationTicketEntity::getId))
                .stream()
                .filter(row -> matches(row, filter, ownOnly))
                .toList();
    }

    private Map<String, Long> auditedMakers(List<AuditOperationTicketEntity> rows) {
        if (rows.isEmpty()) return Map.of();
        var ids = rows.stream().map(AuditOperationTicketEntity::getOperationId).toList();
        return ticketMapper.selectMakerAudits(ids).stream().collect(Collectors.toMap(
                AuditOperationTicketMapper.MakerAudit::operationId, AuditOperationTicketMapper.MakerAudit::makerId));
    }

    private Long ticketMakerId(AuditOperationTicketEntity ticket, AuditReplayCommand command) {
        var audit = ticketMapper.selectMakerAudits(List.of(ticket.getOperationId()));
        return ticketMakerId(ticket, command, audit.isEmpty() ? null : audit.get(0).makerId());
    }

    private Long ticketMakerId(AuditOperationTicketEntity ticket, AuditReplayCommand command, Long auditedMaker) {
        // Only metadata bound by the server on write is a second source of maker identity.
        CourseRewardReview reward = CourseRewardReview.fromCommand(command);
        Long boundMaker = null;
        if (reward != null) {
            boundMaker = reward.makerAdminId();
        } else if (G4CatalogApproval.supports(command)) {
            boundMaker = G4CatalogApproval.makerId(command);
        } else if (G4ParamApproval.supports(command) && command.params().get("makerAdminId") instanceof Number maker) {
            boundMaker = maker.longValue();
        } else if (LearningCourseActivationApproval.supports(command)) {
            boundMaker = LearningCourseActivationApproval.makerId(command);
        } else if (A2ReplayContext.isAvatarCommand(command)) {
            boundMaker = boundMakerId(ticket.getCommandJson(), "avatarMakerAdminId");
        } else if (A4RegistryApproval.supports(command)) {
            return auditedMaker != null && auditedMaker.equals(boundMakerId(ticket.getCommandJson(), A4RegistryApproval.MAKER_FIELD))
                    ? auditedMaker : null;
        }
        if (auditedMaker != null) {
            return auditedMaker > 0 && (boundMaker == null || boundMaker.equals(auditedMaker)) ? auditedMaker : null;
        }
        return boundMaker != null && boundMaker > 0 ? boundMaker : null;
    }

    private record ViewerTicket(AuditOperationTicketEntity row, boolean mine, Long makerId, boolean noMakerAudit) {
        Identity operatorIdentity(Directory directory) {
            // A rejected/conflicting maker ID must never fall back to another account with the same login.
            if (makerId == null && !noMakerAudit) return null;
            return directory.resolveActor(makerId, row.getOperatorName(), row.getCreatedAt());
        }
    }

    private record TicketMetadata(String operationCode, FundEffect fundEffect, String refundOrderNo) {
        private static final TicketMetadata NONE = new TicketMetadata(null, null, null);
    }

    private TicketMetadata ticketMetadata(AuditOperationTicketEntity ticket, AuditReplayCommand command) {
        if (GiftCodeBatches.supports(command)) return new TicketMetadata(command.op(), null, null);
        String domain = normalizeDomain(ticket.getSourceDomain());
        if (SponsorChangeService.supports(command)) return new TicketMetadata(SponsorChangeService.OPERATION, null, null);
        if ("A".equals(domain) && A4RegistryApproval.supports(command)) {
            return new TicketMetadata(command.op(), null, null);
        }
        if ("H".equals(domain) && H7VoucherDisposition.isOperation(command)) {
            return new TicketMetadata(command.op(), null, null);
        }
        if ("H".equals(domain) && command != null && "H".equals(command.domain())
                && "h2_trial_charge".equals(command.op())) {
            return new TicketMetadata("h2_trial_charge", null, null);
        }
        if ("J".equals(domain) && OpsKillSwitchService.isRestoreCommand(command)) {
            return new TicketMetadata(OpsKillSwitchService.RESTORE_OPERATION, null, null);
        }
        if ("F".equals(domain) && command != null && "F".equals(command.domain())
                && F5_COMMISSION_SUSPENSION.equals(command.op()) && command.params() != null
                && command.params().get("suspended") instanceof Boolean suspended) {
            return new TicketMetadata(F5_COMMISSION_SUSPENSION,
                    suspended ? FundEffect.REWARD_SUSPENSION : FundEffect.REWARD_RESUMPTION, null);
        }
        String orderNo = "E".equals(domain) ? refundOrderNo(command) : null;
        if (orderNo != null) {
            return new TicketMetadata(E4_ORDER_REFUND, FundEffect.ORDER_REFUND, orderNo);
        }
        // Preserve the existing E4 refund contract: a refund command without an order number
        // stays without an operation code; it must not fall through to a generic code.
        if ("E".equals(domain) && command != null && E4_ORDER_REFUND.equals(command.op())) {
            return TicketMetadata.NONE;
        }
        // Command tickets use the persisted, parsed command op as the stable operation identifier.
        // Old tickets without a command keep NONE; never infer from action names or review text.
        if (command != null && StringUtils.hasText(command.op())) {
            return new TicketMetadata(command.op(), null, null);
        }
        return TicketMetadata.NONE;
    }

    private AuditOperationTicket toTicket(AuditOperationTicketEntity row, boolean mine) {
        Long audited = auditedMakers(List.of(row)).get(row.getOperationId());
        Long maker = ticketMakerId(row, deserializeCommand(row.getCommandJson()), audited);
        return toTicket(new ViewerTicket(row, mine, maker, audited == null), null, adminIdentities.load());
    }

    private AuditOperationTicket toTicket(AuditOperationTicketEntity row, boolean mine, Long makerId) {
        return toTicket(new ViewerTicket(row, mine, makerId, false), null, adminIdentities.load());
    }

    private JsonNode proposedAlias(AuditReplayCommand command) {
        if (command == null || !"A".equals(command.domain()) || !"a1_account_create".equals(command.op())) return null;
        // Only account proposals have this key. An omitted optional alias is shown as an explicit null.
        return command.params() != null && command.params().get("alias") instanceof String alias
                ? objectMapper.getNodeFactory().textNode(alias) : objectMapper.getNodeFactory().nullNode();
    }

    private AuditOperationTicket toTicket(ViewerTicket visible, Map<Long, String> displayNames, Directory directory) {
        var row = visible.row();
        Long makerId = visible.makerId();
        AuditReplayCommand command = deserializeCommand(row.getCommandJson());
        Long viewer = A2ReplayContext.authenticatedAdminId();
        var approve = approvalQualificationForViewer(row, command, makerId, viewer);
        var reject = decisionQualification(row, command, makerId, viewer, false);
        var metadata = ticketMetadata(row, command);
        var refund = metadata.refundOrderNo() == null ? Map.<String, Object>of() : command.params();
        BigDecimal originalAmount = refund.get("originalAmountUsdt") instanceof Number amount
                ? new BigDecimal(amount.toString()) : null;
        BigDecimal refundAmount = refund.get("refundAmountUsdt") instanceof Number amount
                ? new BigDecimal(amount.toString()) : null;
        String reason = TreasuryThresholdApproval.bankRun(command) && command.params() != null
                && command.params().get("proposalReason") instanceof String proposalReason
                ? proposalReason : row.getReason();
        JsonNode sponsorSnapshot = null;
        JsonNode sponsorResult = null;
        JsonNode sponsorStaleReasons = null;
        if (SponsorChangeService.supports(command)) {
            try {
                var stored = objectMapper.readTree(row.getCommandJson());
                sponsorSnapshot = stored.path("params").get("sponsorChangeSnapshot");
                sponsorResult = stored.get("sponsorChangeResult");
                sponsorStaleReasons = stored.get("staleReasons");
                boolean includeAdvisor = sponsorChanges.canView();
                if (sponsorSnapshot instanceof ObjectNode snapshot) {
                    var historicalDeleted = snapshot.path("advisor").path("skipped").get("deleted");
                    if (!snapshot.has("deletedTraversed") && historicalDeleted != null) {
                        snapshot.set("deletedTraversed", historicalDeleted);
                    }
                    if (!includeAdvisor) {
                        snapshot.retain("subject", "oldSponsor", "newSponsor", "affected", "deletedTraversed",
                                "completeness", "incompleteReasons", "previewVersion");
                        for (String party : List.of("subject", "oldSponsor", "newSponsor")) {
                            if (snapshot.get(party) instanceof ObjectNode identity) {
                                identity.retain("userNo", "nickname", "phoneMasked", "referralCode", "status", "vRank", "sandbox");
                            }
                        }
                    } else {
                        sponsorChanges.fillAdvisorIdentities(snapshot, directory);
                    }
                }
                if (!includeAdvisor && sponsorResult instanceof ObjectNode result) {
                    result.retain("actualTotal", "actualSkipped", "actualDeletedTraversed", "newMembersSinceSnapshot",
                            "vRankEvaluationQueued");
                }
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("SPONSOR_CHANGE_APPROVAL_SNAPSHOT_INVALID", invalid);
            }
        }
        return new AuditOperationTicket(
                row.getOperationId(),
                row.getAction(),
                row.getObjectText(),
                reviewValue(row, "before"),
                reviewValue(row, "after"),
                row.getOperatorName(),
                row.getOperatorRole(),
                row.getOperationType(),
                !isRoleGrantsCommand(command) && isTrue(row.getAmplifies()),
                isTrue(row.getSos()),
                row.getCreatedAt() == null ? row.getTimeLabel() : row.getCreatedAt().format(ISO),
                visible.mine(),
                roleGateText(row.getRoleGate(), command),
                reason,
                status(row.getStatus()), phoneCalibrationProposal(command),
                OpsKillSwitchService.RESTORE_OPERATION.equals(metadata.operationCode()) && isTrue(row.getAmplifies())
                        || AuditReplayBusinessPermissionGuard.isE5Restore(command)
                        || H5GrowthApproval.isEarnMilestoneCreate(command)
                        || GiftCodeBatches.supports(command)
                        || command != null && "K".equals(command.domain())
                            && ("k1_cluster_release".equals(command.op()) || "k1_cluster_cleared".equals(command.op()))
                        || ffdd.opsconsole.team.application.AmbassadorMaterialService.isProposal(command)
                            && Set.of("approved","通过","已批").contains(Objects.toString(command.params().get("value"),"").trim().toLowerCase(Locale.ROOT)),
                metadata.operationCode(), metadata.fundEffect(), metadata.refundOrderNo(), retiredOperation(command),
                ruleTaskAction(command),
                ambassadorMaterials.queueProposal(command, directory), originalAmount, refundAmount,
                approve.getCode() == 0, reject.getCode() == 0,
                approve.getCode() == 0 ? null : approve.getCode(), approve.getCode() == 0 ? null : approve.getMessage(),
                reject.getCode() == 0 ? null : reject.getCode(), reject.getCode() == 0 ? null : reject.getMessage(),
                objectDisplayName(row, command, displayNames), roleGrantsDiff(row, command), disclosureReview(row, command),
                commissionReverseEvidence(command), v8PromotionSnapshot(row, command), withdrawalConfigChanges(row, command),
                approvalFailureReason(row), f4BusinessResult(row, command), lastF4ApprovalAttemptResult(row, command),
                H3GrowthApproval.missionTarget(command), AuditReplayBusinessPermissionGuard.skuCreateRequestId(command),
                resultSkuId(row, command),
                GiftCodeBatches.supports(command) ? giftQueries.proposal(row.getOperationId()) : null,
                sponsorSnapshot, sponsorResult, sponsorStaleReasons,
                visible.operatorIdentity(directory), directory.byId(a1AccountObjectId(row, command)), proposedAlias(command));
    }

    private F4SettlementResult f4BusinessResult(AuditOperationTicketEntity ticket, AuditReplayCommand command) {
        return f4Result(ticket, command, STATUS_APPROVED, F4_BUSINESS_RESULT);
    }

    private F4SettlementResult lastF4ApprovalAttemptResult(AuditOperationTicketEntity ticket, AuditReplayCommand command) {
        return f4Result(ticket, command, STATUS_PENDING, LAST_F4_APPROVAL_ATTEMPT_RESULT);
    }

    private F4SettlementResult f4Result(AuditOperationTicketEntity ticket, AuditReplayCommand command,
            String expectedStatus, String field) {
        if (!isF4Settlement(command) || !expectedStatus.equals(ticket.getStatus())) return null;
        try {
            var stored = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(ticket.getCommandJson()).path(field);
            return stored.isObject() ? objectMapper.treeToValue(stored, F4SettlementResult.class) : null;
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    private String approvalFailureReason(AuditOperationTicketEntity ticket) {
        String state = status(ticket.getStatus());
        if ((!STATUS_REJECTED.equals(state) && !STATUS_PENDING.equals(state))
                || !StringUtils.hasText(ticket.getCommandJson())) return null;
        try {
            return objectMapper.readTree(ticket.getCommandJson()).path(APPROVAL_FAILURE_REASON).asText(null);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    private JsonNode withdrawalConfigChanges(AuditOperationTicketEntity row, AuditReplayCommand command) {
        if (!WithdrawalConfigApproval.supports(command) || "D6".equals(WithdrawalConfigApproval.source(command))) return null;
        try {
            var stored = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(row.getCommandJson());
            var changes = stored.path(WITHDRAWAL_CONFIG_CHANGES);
            return changes.isArray() && !changes.isEmpty() ? changes : null;
        } catch (JsonProcessingException invalidSnapshot) {
            return null;
        }
    }

    private V8PromotionSnapshot v8PromotionSnapshot(AuditOperationTicketEntity row, AuditReplayCommand command) {
        if (!isV8Promotion(command)) return null;
        try {
            var stored = objectMapper.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(row.getCommandJson());
            var snapshot = stored.get(V8PromotionSnapshot.FIELD);
            return snapshot == null ? null : objectMapper.treeToValue(snapshot, V8PromotionSnapshot.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidSnapshot) {
            return null;
        }
    }

    private AuditCenterOverview.CommissionReverseEvidence commissionReverseEvidence(AuditReplayCommand command) {
        if (command == null || !"F".equalsIgnoreCase(command.domain())
                || !"f5_commission_reverse".equalsIgnoreCase(command.op()) || command.params() == null) {
            return null;
        }
        String ref = Objects.toString(command.params().get("refundRef"), "");
        if (ref.isBlank()) return null;
        String type = ref.trim().matches("(?i)SAL-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                ? "SALARY_CLAIM_NO" : "REFUND_REF";
        return new AuditCenterOverview.CommissionReverseEvidence(type, ref);
    }

    private com.fasterxml.jackson.databind.JsonNode disclosureReview(AuditOperationTicketEntity row, AuditReplayCommand command) {
        if (command == null || !"I".equalsIgnoreCase(command.domain()) || command.params() == null || command.op() == null) return null;
        var params = objectMapper.<com.fasterxml.jackson.databind.JsonNode>valueToTree(command.params());
        if ("i5_matrix_configure".equals(command.op())) {
            String jurisdiction = params.path("jurisdictionCode").asText("");
            if (jurisdiction.isBlank()) jurisdiction = params.path("jurisdiction").asText("");
            String version = params.path("version").asText("");
            if (jurisdiction.isBlank() || version.isBlank()) return null;
            var matrix = objectMapper.createObjectNode().put("kind", "MATRIX").put("jurisdiction", jurisdiction)
                    .put("expectedVersion", params.path("expectedVersion").asText("")).put("version", version);
            if (params.has("countryCodes")) matrix.set("targetCountryCodes", params.path("countryCodes"));
            if (params.has("expectedCountryCodes")) matrix.set("originalCountryCodes", params.path("expectedCountryCodes"));
            return matrix;
        }
        if (!Set.of("i4_disclosure_publish", "i5_disclosure_publish").contains(command.op())) return null;
        try {
            var frozen = objectMapper.readTree(row.getCommandJson()).get("disclosureReview");
            if (frozen != null && frozen.isObject()) {
                if (frozen instanceof com.fasterxml.jackson.databind.node.ObjectNode node) {
                    node.put("draftMatchesFrozenEvidence", disclosureDraftMatchesFrozenEvidence(frozen));
                    return node;
                }
                return frozen;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            // Legacy tickets can still show their original binding, never current draft contents.
        }
        return objectMapper.createObjectNode().put("kind", "PUBLISH")
                .put("jurisdiction", params.path("jurisdiction").asText(""))
                .put("version", params.path("version").asText(""))
                .put("contentHash", params.path("expectedContentHash").asText(""))
                .set("revision", params.path("expectedRevision"));
    }

    /** True only when the current stored draft still equals the frozen publish evidence; unknown states stay null. */
    private Boolean disclosureDraftMatchesFrozenEvidence(com.fasterxml.jackson.databind.JsonNode frozen) {
        String jurisdiction = frozen.path("jurisdiction").asText("");
        String version = frozen.path("version").asText("");
        long revision = frozen.path("revision").asLong(-1L);
        String contentHash = frozen.path("contentHash").asText("");
        if (jurisdiction.isBlank() || version.isBlank() || revision < 0 || contentHash.isBlank()) return null;
        try {
            var current = trustDisclosureRepository.findDisclosureVersion(jurisdiction, version).orElse(null);
            if (current == null || current.revision() != revision) return false;
            var chapters = trustDisclosureRepository.listChapters(jurisdiction, version);
            return contentHash.equals(DisclosureContentHash.from(current, chapters));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean isRoleGrantsCommand(AuditReplayCommand command) {
        return command != null && "A".equalsIgnoreCase(command.domain())
                && "a6_role_grants_update".equals(command.op());
    }

    private RoleGrantsDiff roleGrantsDiff(AuditOperationTicketEntity row, AuditReplayCommand command) {
        if (!isRoleGrantsCommand(command)) return null;
        try {
            var review = objectMapper.readTree(row.getCommandJson()).get(RoleGrantsDiff.FIELD);
            return review == null || review.isNull() ? null : objectMapper.treeToValue(review, RoleGrantsDiff.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidReview) {
            return null;
        }
    }

    private Map<Long, String> objectDisplayNames(Collection<AuditOperationTicketEntity> rows) {
        if (rows == null || rows.isEmpty() || adminObjectDisplayNames == null) return Map.of();
        List<Long> ids = rows.stream()
                .map(row -> a1AccountObjectId(row, deserializeCommand(row.getCommandJson())))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        return adminObjectDisplayNames.byIds(ids);
    }

    private Long a1AccountObjectId(AuditOperationTicketEntity row, AuditReplayCommand command) {
        if (command == null || command.op() == null || !"A".equalsIgnoreCase(command.domain())
                || !A1_ACCOUNT_OBJECT_OPS.contains(command.op())) return null;
        Object rawAccountId = command.params() == null ? null : command.params().get("accountId");
        Long commandAccountId = positiveAccountId(rawAccountId == null ? "" : String.valueOf(rawAccountId));
        Long objectId = positiveAccountId(row.getObjectText());
        // Some legacy A1 ops do not bind request.obj to the command account; never label the wrong admin.
        return commandAccountId != null && commandAccountId.equals(objectId) ? commandAccountId : null;
    }

    private String objectDisplayName(AuditOperationTicketEntity row, AuditReplayCommand command,
            Map<Long, String> displayNames) {
        if ("current".equals(row.getObjectText())) {
            String h8Name = H8RewardParamApproval.displayName(command);
            if (h8Name != null) return h8Name;
        }
        if (H3GrowthApproval.supports(command) && command.params() != null
                && command.params().get("values") instanceof Map<?, ?> values
                && "dayOne.triReward".equals(values.get("configKey"))
                && "dayOne.triReward".equals(row.getObjectText())) return "新手任务奖励";
        if (G4ParamApproval.supports(command)) {
            var target = G4ParamApproval.target(command);
            if (target != null && target.id().equals(row.getObjectText())) {
                String label = ffdd.opsconsole.market.application.OpsNexMarketService.genesisParamDisplayName(target.id());
                // Only the new ticket format exposes this name; historical snapshots remain unchanged.
                if (label != null && ("调整创世参数 · " + label).equals(row.getAction())) return label;
            }
            return null;
        }
        if (command == null || command.op() == null || !"A".equalsIgnoreCase(command.domain())) return null;
        if ("a1_account_create".equals(command.op())) {
            return StringUtils.hasText(row.getObjectText()) ? row.getObjectText().trim() : null;
        }
        Long id = a1AccountObjectId(row, command);
        if (id == null) return null;
        if (displayNames != null) return displayNames.get(id);
        if (adminObjectDisplayNames == null) return null;
        return adminObjectDisplayNames.byIds(List.of(id)).get(id);
    }

    private static Long positiveAccountId(String value) {
        if (!StringUtils.hasText(value)) return null;
        try {
            long id = Long.parseLong(value.trim());
            return id > 0 ? id : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 规则任务审批单动作:只由落库的原始回放命令推出(建单/详情共用,读时绝不查实时库)。
     * e2_task_create→CREATE;e2_task_status active→ENABLE 其余→DISABLE;e2_task_update 一律→UPDATE(含 enabled=false 与前后值相同)。
     * 非规则任务、非 PHONE、旧单无 simulation(legacy 不产出审批单)→null。
     */
    private String ruleTaskAction(AuditReplayCommand command) {
        if (command == null || !"E".equals(command.domain())
                || !RULE_TASK_OPERATIONS.contains(command.op()) || command.params() == null) return null;
        var params = command.params();
        if (!"PHONE".equals(params.get("poolCode"))) return null;
        if ("e2_task_create".equals(command.op())) return "CREATE";
        if ("e2_task_status".equals(command.op())) {
            String status = params.get("status") instanceof String value ? value.trim().toLowerCase(Locale.ROOT) : null;
            return "active".equals(status) ? "ENABLE" : "DISABLE";
        }
        if (!(params.get("simulation") instanceof Map<?, ?>)) return null;
        return "UPDATE";
    }

    private boolean retiredOperation(AuditReplayCommand command) {
        if (command == null) return false;
        if (AuditReplayDispatcher.isRetiredBiApproval(command)) return true;
        if ("H".equals(command.domain()) && "h2_trial_charge".equals(command.op())) return true;
        if ("E".equals(command.domain()) && "e2_task_delete".equals(command.op())) return true;
        if ("E".equals(command.domain()) && "e2_task_lifecycle_change".equals(command.op())
                && command.params() != null
                && command.params().get("values") instanceof Map<?, ?> values
                && "delete".equalsIgnoreCase(Objects.toString(values.get("action"), ""))) return true;
        if (!"E".equals(command.domain()) || command.params() == null) return false;
        if ("e6_compute_config".equals(command.op())) {
            return ffdd.opsconsole.device.domain.ComputeConfigRegistry.isCoefficientParamKey(
                    Objects.toString(command.params().get("paramKey"), ""));
        }
        return "e6_compute_config_batch".equals(command.op())
                && command.params().get("values") instanceof Map<?, ?> values
                && values.keySet().stream().anyMatch(key -> key instanceof String text
                    && ffdd.opsconsole.device.domain.ComputeConfigRegistry.isCoefficientParamKey(text));
    }

    private String phoneCalibrationProposal(AuditReplayCommand command) {
        if (command == null || !"E".equals(command.domain()) || !"e6_phone_calibration".equals(command.op())) return null;
        try {
            var proposal = objectMapper.convertValue(command.params(),
                    ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.Proposal.class);
            Map<String, Object> view = objectMapper.convertValue(proposal, new com.fasterxml.jackson.core.type.TypeReference<>() { });
            // Reviewers compare against the latest published rules, read from the server, not from the proposer.
            view.put("baseline", phoneCalibrationBaseline());
            return objectMapper.writeValueAsString(view);
        } catch (Exception invalid) {
            // Keep the queue readable so an invalid historical proposal can be rejected.
            return null;
        }
    }

    private Map<String, Object> phoneCalibrationBaseline() {
        var config = new ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService(
                new PlatformConfigFacadeAdapter(configRepository), java.time.Clock.systemUTC());
        ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.State state;
        try {
            state = config.read();
        } catch (RuntimeException unavailable) {
            return null; // The proposal stays reviewable; the page says the comparison is unavailable.
        }
        var latest = state.scheduled() != null ? state.scheduled() : state.current();
        Map<String, Object> baseline = new java.util.LinkedHashMap<>();
        baseline.put("revision", state.revision());
        baseline.put("androidSocRules", latest == null ? List.of() : latest.androidSocRules());
        baseline.put("androidPresetRemovals", latest == null ? null : latest.androidPresetRemovals());
        baseline.put("iosModelRules", latest == null ? List.of() : latest.iosModelRules());
        return baseline;
    }

    private List<AuditOperationHistory> history(List<AuditOperationTicket> tickets, List<ViewerTicket> visible,
            Directory directory) {
        return history(tickets, visible, directory, historyMapper.selectList(
                new LambdaQueryWrapper<AuditOperationHistoryEntity>()
                        .eq(AuditOperationHistoryEntity::getIsDeleted, 0)
                        .orderByDesc(AuditOperationHistoryEntity::getId)), null);
    }

    private List<AuditOperationHistory> history(List<AuditOperationTicket> tickets, List<ViewerTicket> visible,
            Directory directory, List<AuditOperationHistoryEntity> legacy, LocalDateTime fallbackTime) {
        Set<String> visibleIds = tickets.stream().map(AuditOperationTicket::id).collect(Collectors.toSet());
        Map<String, AuditOperationTicket> ticketsById = tickets.stream()
                .collect(Collectors.toMap(AuditOperationTicket::id, ticket -> ticket, (left, right) -> left));
        List<AuditOperationTicketEntity> terminal = visible.stream().map(ViewerTicket::row)
                .filter(ticket -> TERMINAL_STATUSES.contains(status(ticket.getStatus())))
                .toList();
        Map<String, DecisionActor> decisionActors = decisionActors(terminal, directory);
        Map<String, AuditOperationHistory> rowsByOperation = new LinkedHashMap<>();
        terminal.forEach(ticket -> rowsByOperation.putIfAbsent(ticket.getOperationId(), new AuditOperationHistory(
                        ticket.getOperationId(),
                        ticket.getAction(),
                        ticketsById.get(ticket.getOperationId()) == null
                                ? null : ticketsById.get(ticket.getOperationId()).ruleTaskAction(),
                        status(ticket.getStatus()),
                        executionChain(ticket.getOperationId(), ticket.getOperatorName(), ticket.getStatus(), decisionActors),
                        ticket.getDecidedAt() == null ? (fallbackTime == null ? LocalDateTime.now() : fallbackTime).format(ISO)
                                : ticket.getDecidedAt().format(ISO),
                        "原因:" + (StringUtils.hasText(ticket.getDecisionReason())
                                ? ticket.getDecisionReason()
                                : ticket.getReason()) + (ticketsById.get(ticket.getOperationId()) != null
                                && ticketsById.get(ticket.getOperationId()).approvalFailureReason() != null
                                ? " · 复核失败:" + ticketsById.get(ticket.getOperationId()).approvalFailureReason() : ""),
                        ticketsById.get(ticket.getOperationId()) == null
                                ? null : ticketsById.get(ticket.getOperationId()).operationCode(),
                        ticketsById.get(ticket.getOperationId()).sponsorChangeSnapshot(),
                        ticketsById.get(ticket.getOperationId()).sponsorChangeResult(),
                        ticketsById.get(ticket.getOperationId()).staleReasons(),
                        ticketsById.get(ticket.getOperationId()).operatorIdentity(),
                        handlerIdentity(decisionActors, ticket.getOperationId()))));
        legacy.stream()
                .filter(row -> visibleIds.contains(row.getOperationId()))
                .map(row -> new AuditOperationHistory(
                        row.getOperationId(),
                        row.getAction(),
                        ticketsById.get(row.getOperationId()) == null
                                ? null : ticketsById.get(row.getOperationId()).ruleTaskAction(),
                        status(row.getStatus()),
                        historicalExecutionChain(row, ticketsById.get(row.getOperationId()), decisionActors),
                        row.getCreatedAt() == null ? row.getTimeLabel() : row.getCreatedAt().format(ISO),
                        row.getNote(),
                        ticketsById.get(row.getOperationId()) == null
                                ? null : ticketsById.get(row.getOperationId()).operationCode(),
                        ticketsById.get(row.getOperationId()).sponsorChangeSnapshot(),
                        ticketsById.get(row.getOperationId()).sponsorChangeResult(),
                        ticketsById.get(row.getOperationId()).staleReasons(), null, null))
                .forEach(row -> rowsByOperation.putIfAbsent(row.id(), row));
        return rowsByOperation.values().stream()
                .sorted(Comparator.comparing(this::historyTime).reversed()
                        .thenComparing(AuditOperationHistory::id, Comparator.reverseOrder()))
                .toList();
    }

    private LocalDateTime historyTime(AuditOperationHistory row) {
        return parseHistoryTime(row.t());
    }

    private LocalDateTime parseHistoryTime(String time) {
        if (!StringUtils.hasText(time)) {
            return LocalDateTime.MIN;
        }
        try {
            return LocalDateTime.parse(time, ISO);
        } catch (RuntimeException ignored) {
            return LocalDateTime.MIN;
        }
    }

    private Identity handlerIdentity(Map<String, DecisionActor> actors, String operationId) {
        var actor = actors.get(operationId);
        return actor == null ? null : actor.identity();
    }

    private Map<String, DecisionActor> decisionActors(List<AuditOperationTicketEntity> terminalTickets, Directory directory) {
        Map<String, String> expectedActionByOperation = new LinkedHashMap<>();
        terminalTickets.forEach(ticket -> {
            String expectedAction = decisionAuditAction(ticket);
            if (expectedAction != null) {
                expectedActionByOperation.putIfAbsent(ticket.getOperationId(), expectedAction);
            }
        });
        if (expectedActionByOperation.isEmpty()) {
            return Map.of();
        }
        Map<String, DecisionActor> actors = new LinkedHashMap<>();
        auditLogService.listSuccessfulA2OutcomeRecords(expectedActionByOperation.keySet()).stream()
                .filter(record -> expectedActionByOperation.get(record.getResourceId()) != null)
                .filter(record -> expectedActionByOperation.get(record.getResourceId()).equals(record.getAction()))
                .filter(record -> StringUtils.hasText(record.getActorUsername()) || record.getActorId() != null)
                .forEach(record -> actors.putIfAbsent(record.getResourceId(),
                        new DecisionActor(StringUtils.hasText(record.getActorUsername()) ? record.getActorUsername().trim() : "未知",
                                StringUtils.hasText(record.getActorUsername()) ? record.getAction() : null, "ADMIN".equals(record.getActorType())
                                ? directory.resolveActor(record.getActorId(), record.getActorUsername(), record.getCreatedAt()) : null)));
        return actors;
    }

    private String historicalExecutionChain(
            AuditOperationHistoryEntity row,
            AuditOperationTicket ticket,
            Map<String, DecisionActor> decisionActors) {
        if (ticket == null) {
            return executionChain(row.getOperationId(), null, row.getStatus(), decisionActors);
        }
        return executionChain(ticket.id(), ticket.operator(), row.getStatus(), decisionActors);
    }

    private String executionChain(
            String operationId,
            String proposer,
            String terminalStatus,
            Map<String, DecisionActor> decisionActors) {
        String normalizedStatus = status(terminalStatus);
        DecisionActor decisionActor = decisionActors.get(operationId);
        boolean isImmediateExecution = decisionActor != null && A2_OPERATION_EXECUTED.equals(decisionActor.action());
        String decisionRole = isImmediateExecution ? "执行人" : "withdrawn".equals(normalizedStatus) ? "撤回人" : "审批人";
        String knownProposer = StringUtils.hasText(proposer) ? proposer.trim() : "未知";
        String knownDecisionActor = decisionActor == null ? "未知" : decisionActor.actor();
        return "发起人:" + knownProposer + " → " + decisionRole + ":" + knownDecisionActor
                + " · reason + admin.operation_" + (isImmediateExecution ? "executed" : terminalAction(normalizedStatus));
    }

    private String decisionAuditAction(AuditOperationTicketEntity ticket) {
        if (EXECUTED_DECISION_REASON.equals(ticket.getDecisionReason())) {
            return A2_OPERATION_EXECUTED;
        }
        return decisionAuditAction(ticket.getStatus());
    }

    private String decisionAuditAction(String terminalStatus) {
        return switch (status(terminalStatus)) {
            case STATUS_APPROVED -> "A2_OPERATION_APPROVED";
            case STATUS_REJECTED -> "A2_OPERATION_REJECTED";
            case "withdrawn" -> "A2_OPERATION_WITHDRAWN";
            default -> null;
        };
    }

    private String terminalAction(String status) {
        return STATUS_APPROVED.equals(status) ? "confirmed" : STATUS_REJECTED.equals(status) ? "rejected" : status;
    }

    private AuditOperationStats stats(
            List<AuditOperationTicket> tickets,
            List<AuditOperationHistory> history,
            AuditStatsSummaryResponse todaySummary) {
        long todayTotal = todaySummary == null || todaySummary.getTotal() == null ? 0L : todaySummary.getTotal();
        return new AuditOperationStats(
                (int) tickets.stream().filter(ticket -> STATUS_PENDING.equals(ticket.status())).count(),
                (int) tickets.stream().filter(ticket -> STATUS_PENDING.equals(ticket.status()) && "fund".equals(ticket.type())).count(),
                (int) tickets.stream().filter(ticket -> STATUS_PENDING.equals(ticket.status()) && ticket.sos()).count(),
                todayTotal,
                countHistory(history, STATUS_APPROVED),
                countHistory(history, STATUS_REJECTED),
                countHistory(history, "expired"),
                countHistory(history, "withdrawn"));
    }

    private int countHistory(List<AuditOperationHistory> history, String status) {
        return (int) history.stream().filter(row -> status.equals(row.st())).count();
    }

    private List<AuditMechanismParam> mechanismParams(Map<String, PlatformConfigItem> configs) {
        return List.of(
                new AuditMechanismParam("reason_required", "理由必填",
                        "所有敏感操作都要填写理由，为空或太短不能提交", "强制", true),
                paramView(mechanismConfig("ttl"), value(configs, "admin.a2.reason_min_chars", "8 字")),
                paramView(mechanismConfig("retention"), value(configs, "admin.a2.retention_months", "13 个月")),
                new AuditMechanismParam("confirm_list", "操作确认适用动作清单",
                        "哪些操作必须单独确认，按模块汇总", "9 大类", false),
                paramView(mechanismConfig("schema"), value(configs, "admin.a2.schema_version", "v3")));
    }

    private List<AuditConfirmCategory> confirmCategories() {
        return confirmCategoryMapper.selectList(new LambdaQueryWrapper<AuditConfirmCategoryEntity>()
                        .eq(AuditConfirmCategoryEntity::getIsDeleted, 0)
                        .orderByAsc(AuditConfirmCategoryEntity::getSortOrder)
                        .orderByAsc(AuditConfirmCategoryEntity::getId))
                .stream()
                .map(row -> new AuditConfirmCategory(row.getCategoryName(), row.getExamples(), row.getRoleGate()))
                .toList();
    }

    private AuditMechanismParam paramView(MechanismConfig config, String value) {
        String displayValue = "schema".equals(config.key())
                ? (StringUtils.hasText(value) ? "统一字段 · " + normalizeSchemaValue(value) : "")
                : value;
        return new AuditMechanismParam(config.key(), config.name(), config.sub(), displayValue, config.locked());
    }

    private MechanismConfig mechanismConfig(String key) {
        if (!StringUtils.hasText(key)) {
            return null;
        }
        String normalized = normalizeText(key).toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "ttl" -> new MechanismConfig("ttl", "理由最短长度",
                    "默认 8 字；提交确认前检查，已有记录不受影响", "admin.a2.reason_min_chars", false);
            case "retention" -> new MechanismConfig("retention", "日志保留期",
                    "覆盖 12 个月运营周期，再多留 1 个月，满足合规取证要求", "admin.a2.retention_months", false);
            case "schema" -> new MechanismConfig("schema", "记录字段",
                    "全后台使用同一套字段；新增事件或字段要先登记", "admin.a2.schema_version", false);
            default -> null;
        };
    }

    private String normalizeMechanismValue(String key, String value) {
        return switch (key) {
            case "ttl" -> normalizeReasonMin(value);
            case "retention" -> normalizeRetention(value);
            case "schema" -> normalizeSchemaValue(value);
            default -> normalizeText(value);
        };
    }

    private String normalizeReasonMin(String value) {
        int chars = parsePositiveInt(value, "reason min chars");
        if (chars < 8 || chars > 200) {
            throw new IllegalArgumentException("reason min chars must be 8-200");
        }
        return chars + " 字";
    }

    private String normalizeRetention(String value) {
        int months = parsePositiveInt(value, "audit retention months");
        if (months < 13 || months > 36) {
            throw new IllegalArgumentException("audit retention months must be 13-36");
        }
        return months + " 个月";
    }

    private String normalizeSchemaValue(String value) {
        return A2RuntimePolicy.normalizeSupportedSchemaVersion(normalizeText(value));
    }

    private int parsePositiveInt(String value, String label) {
        String normalized = normalizeText(value).trim();
        if (!normalized.matches("[0-9]+")) {
            throw new IllegalArgumentException(label + " is required");
        }
        return Integer.parseInt(normalized);
    }

    private int parseConfiguredPositiveInt(String value, String label) {
        String digits = normalizeText(value).replaceAll("[^0-9]", "");
        if (!StringUtils.hasText(digits)) {
            throw new IllegalArgumentException(label + " is required");
        }
        return Integer.parseInt(digits);
    }

    private String value(Map<String, PlatformConfigItem> configs, String key, String fallback) {
        PlatformConfigItem item = configs.get(key);
        if (item != null && StringUtils.hasText(item.configValue())) {
            return item.configValue();
        }
        return fallback;
    }

    private String status(String value) {
        if (!StringUtils.hasText(value)) {
            return STATUS_PENDING;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return TERMINAL_STATUSES.contains(normalized) || STATUS_PENDING.equals(normalized) ? normalized : STATUS_PENDING;
    }

    private String nextOperationId() {
        return "WO-" + DateTimeFormatter.ofPattern("yyMMddHHmmssSSS").format(LocalDateTime.now())
                + "-" + Math.floorMod(System.nanoTime(), 1000);
    }

    private String normalizeOperationType(String value) {
        String normalized = normalizeLimitedText(value, "OPERATION_TYPE_REQUIRED", 32).toLowerCase(Locale.ROOT);
        if (!Set.of("fund", "param", "acct", "sos").contains(normalized)) {
            throw new IllegalArgumentException("A2_OPERATION_TYPE_INVALID");
        }
        return normalized;
    }

    private String normalizeOptionalText(String value, String fallback, int maxLength) {
        if (!StringUtils.hasText(value)) {
            return fallback;
        }
        return trimToLength(value, maxLength);
    }

    private String normalizeLimitedText(String value, String message, int maxLength) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(message);
        }
        return trimToLength(value, maxLength);
    }

    private String trimToLength(String value, int maxLength) {
        String normalized = value.trim();
        if (normalized.length() > maxLength) {
            return normalized.substring(0, maxLength);
        }
        return normalized;
    }

    private PlatformConfigItem saveConfig(String configKey, String value, String remark) {
        LocalDateTime now = LocalDateTime.now();
        // Reuse and reactivate a tombstoned unique-key row during the explicit controlled
        // bootstrap; inserting a second row would fail uk_config_key and deadlock recovery.
        PlatformConfigItem existing = configRepository.findAnyByKey(configKey).orElseGet(() ->
                new PlatformConfigItem(null, configKey, value, "STRING", GROUP_A2, "ADMIN", remark, 1, now, now));
        return configRepository.save(existing.withValue(value, GROUP_A2, remark, 1));
    }

    private void ensureSeedData() {
        if (readTimeBusinessSeedsDisabled()) {
            return;
        }
        if (!readTimeSeedPolicy.enabled()) {
            return;
        }
        seedTicketsIfEmpty();
        seedHistoryIfEmpty();
        seedConfirmCategoriesIfEmpty();
        seedMechanismConfigsIfMissing();
        seedAuditLogsIfEmpty();
    }

    private boolean readTimeBusinessSeedsDisabled() {
        return true;
    }

    private void seedTicketsIfEmpty() {
        Long total = ticketMapper.selectCount(new LambdaQueryWrapper<AuditOperationTicketEntity>()
                .eq(AuditOperationTicketEntity::getIsDeleted, 0));
        if (total != null && total > 0) {
            return;
        }
        OPERATION_SEEDS.stream()
                .map(this::ticketEntity)
                .forEach(ticketMapper::insert);
    }

    private AuditOperationTicketEntity ticketEntity(OperationSeed seed) {
        AuditOperationTicketEntity entity = new AuditOperationTicketEntity();
        entity.setOperationId(seed.id());
        entity.setAction(seed.action());
        entity.setObjectText(seed.obj());
        entity.setBeforeValue(seed.beforeValue());
        entity.setAfterValue(seed.afterValue());
        entity.setOperatorName(seed.operator());
        entity.setOperatorRole(seed.operatorRole());
        entity.setOperationType(seed.type());
        entity.setAmplifies(seed.amplifies() ? 1 : 0);
        entity.setSos(seed.sos() ? 1 : 0);
        entity.setTimeLabel(seed.ts());
        entity.setMine(seed.mine() ? 1 : 0);
        entity.setRoleGate(seed.roleGate());
        entity.setReason(seed.reason());
        entity.setStatus(STATUS_PENDING);
        entity.setIsDeleted(0);
        return entity;
    }

    private void seedHistoryIfEmpty() {
        Long total = historyMapper.selectCount(new LambdaQueryWrapper<AuditOperationHistoryEntity>()
                .eq(AuditOperationHistoryEntity::getIsDeleted, 0));
        if (total != null && total > 0) {
            return;
        }
        DEFAULT_HISTORY.stream()
                .map(this::historyEntity)
                .forEach(historyMapper::insert);
    }

    private AuditOperationHistoryEntity historyEntity(AuditOperationHistory row) {
        AuditOperationHistoryEntity entity = new AuditOperationHistoryEntity();
        entity.setOperationId(row.id());
        entity.setAction(row.action());
        entity.setStatus(row.st());
        entity.setChainText(row.chain());
        entity.setTimeLabel(row.t());
        entity.setNote(row.note());
        entity.setIsDeleted(0);
        return entity;
    }

    private void seedConfirmCategoriesIfEmpty() {
        Long total = confirmCategoryMapper.selectCount(new LambdaQueryWrapper<AuditConfirmCategoryEntity>()
                .eq(AuditConfirmCategoryEntity::getIsDeleted, 0));
        if (total != null && total > 0) {
            return;
        }
        for (int i = 0; i < CONFIRM_CATEGORY_SEEDS.size(); i++) {
            confirmCategoryMapper.insert(confirmCategoryEntity(CONFIRM_CATEGORY_SEEDS.get(i), i + 1));
        }
    }

    private AuditConfirmCategoryEntity confirmCategoryEntity(AuditConfirmCategory row, int sortOrder) {
        AuditConfirmCategoryEntity entity = new AuditConfirmCategoryEntity();
        entity.setCategoryName(row.cat());
        entity.setExamples(row.examples());
        entity.setRoleGate(row.roleGate());
        entity.setSortOrder(sortOrder);
        entity.setIsDeleted(0);
        return entity;
    }

    private void seedMechanismConfigsIfMissing() {
        // Intentionally empty: A2 reads existing configuration only.
    }

    private void seedConfigIfMissing(String key, String value, String remark) {
        // Intentionally empty: A2 reads existing configuration only.
    }

    private void seedAuditLogsIfEmpty() {
        // Intentionally empty: A2 reads audit logs from the audit table only.
    }

    private Optional<AuditOperationTicketEntity> ticketForUpdate(String operationId) {
        String normalized = normalizeText(operationId).toUpperCase(Locale.ROOT);
        return Optional.ofNullable(ticketMapper.selectActiveByOperationIdForUpdate(normalized));
    }

    private boolean isTrue(Integer value) {
        return value != null && value == 1;
    }

    private String inferAuditDomain(String action, String objectText) {
        String source = ((action == null ? "" : action) + " " + (objectText == null ? "" : objectText)).toUpperCase(Locale.ROOT);
        java.util.regex.Matcher marker = java.util.regex.Pattern.compile("(?:^|[^A-Z])([A-M])\\d").matcher(source);
        if (marker.find()) {
            return marker.group(1);
        }
        if (source.contains("D2") || source.contains("D5") || source.contains("提现") || source.contains("账单")) {
            return "D";
        }
        if (source.contains("C2") || source.contains("C3") || source.contains("账户") || source.contains("余额")) {
            return "C";
        }
        if (source.contains("风险") || source.contains("仲裁")) {
            return "K";
        }
        if (source.contains("H1") || source.contains("PHASE")) {
            return "H";
        }
        if (source.contains("I5") || source.contains("I7") || source.contains("课程") || source.contains("披露")) {
            return "I";
        }
        return "A";
    }

    private AuditStatsSummaryResponse statsSummary(int days) {
        AuditStatsQueryRequest request = new AuditStatsQueryRequest();
        request.setDays(days);
        AuditStatsSummaryResponse response = auditLogService.summary(request);
        if (response != null) {
            return response;
        }
        AuditStatsSummaryResponse empty = new AuditStatsSummaryResponse();
        empty.setStartAt(LocalDateTime.now().minusDays(days));
        empty.setEndAt(LocalDateTime.now());
        empty.setTotal(0L);
        empty.setByResult(List.of());
        empty.setByRiskLevel(List.of());
        return empty;
    }

    private List<AuditLogRecord> recentLogs(AuditLogQueryRequest filter) {
        AuditLogQueryRequest request = filter == null ? new AuditLogQueryRequest() : filter;
        request.setLimit(500);
        List<AuditLogRecord> rows = auditLogService.list(request);
        return rows == null ? List.of() : rows;
    }

    private AuditLogQueryRequest calendarTodayFilter(AuditLogQueryRequest filter) {
        AuditLogQueryRequest query = copyFilter(filter);
        LocalDateTime start = ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(java.time.Instant.now()));
        LocalDateTime now = LocalDateTime.now();
        if (query.getStartTime() == null || query.getStartTime().isBefore(start)) query.setStartTime(start);
        if (query.getEndTime() == null || query.getEndTime().isAfter(now)) query.setEndTime(now);
        return query;
    }

    private AuditStatsSummaryResponse filteredSummary(AuditLogQueryRequest filter, List<A2AuditAggregate> rows) {
        AuditStatsSummaryResponse summary = new AuditStatsSummaryResponse();
        summary.setStartAt(filter.getStartTime()); summary.setEndAt(filter.getEndTime());
        summary.setTotal(rows.stream().mapToLong(A2AuditAggregate::count).sum());
        summary.setByResult(rows.stream().collect(Collectors.groupingBy(A2AuditAggregate::result, Collectors.summingLong(A2AuditAggregate::count)))
                .entrySet().stream().map(entry -> new AuditStatsBucket(entry.getKey(), entry.getValue())).toList());
        summary.setByRiskLevel(rows.stream().collect(Collectors.groupingBy(A2AuditAggregate::riskLevel, Collectors.summingLong(A2AuditAggregate::count)))
                .entrySet().stream().map(entry -> new AuditStatsBucket(entry.getKey(), entry.getValue())).toList());
        return summary;
    }

    private AuditLogQueryRequest copyFilter(AuditLogQueryRequest source) {
        AuditLogQueryRequest copy = new AuditLogQueryRequest();
        if (source == null) return copy;
        copy.setAction(source.getAction());
        copy.setDomain(source.getDomain());
        copy.setOperator(source.getOperator());
        copy.setOperatorExact(source.getOperatorExact());
        copy.setOwnLogOperator(source.getOwnLogOperator());
        copy.setObject(source.getObject());
        copy.setStartTime(source.getStartTime());
        copy.setEndTime(source.getEndTime());
        copy.setAllowedDomains(source.getAllowedDomains());
        return copy;
    }

    private List<AuditStatsBucket> filteredTopActions(List<A2AuditAggregate> rows) {
        return rows.stream().collect(Collectors.groupingBy(A2AuditAggregate::action, Collectors.summingLong(A2AuditAggregate::count)))
                .entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(10).map(entry -> new AuditStatsBucket(entry.getKey(), entry.getValue())).toList();
    }

    private boolean matches(AuditOperationTicketEntity row, AuditLogQueryRequest filter, boolean ownOnly) {
        if (filter == null) {
            return true;
        }
        String domain = StringUtils.hasText(row.getSourceDomain()) ? normalizeDomain(row.getSourceDomain())
                : inferAuditDomain(row.getAction(), row.getObjectText());
        if (filter.getAllowedDomains() != null && !filter.getAllowedDomains().contains(domain)) {
            return false;
        }
        if (StringUtils.hasText(filter.getDomain()) && !domain.equalsIgnoreCase(filter.getDomain().trim())) {
            return false;
        }
        if (!ownOnly && StringUtils.hasText(filter.getOperatorExact())
                && !filter.getOperatorExact().equalsIgnoreCase(row.getOperatorName() == null ? "" : row.getOperatorName())) {
            return false;
        }
        if (StringUtils.hasText(filter.getOperator()) && !contains(row.getOperatorName(), filter.getOperator())) {
            return false;
        }
        if (StringUtils.hasText(filter.getAction()) && !contains(row.getAction(), filter.getAction())) {
            return false;
        }
        if (StringUtils.hasText(filter.getObject()) && !contains(row.getObjectText(), filter.getObject())) {
            return false;
        }
        if (filter.getStartTime() != null && row.getCreatedAt() != null && row.getCreatedAt().isBefore(filter.getStartTime())) {
            return false;
        }
        return filter.getEndTime() == null || row.getCreatedAt() == null || !row.getCreatedAt().isAfter(filter.getEndTime());
    }

    private boolean contains(String source, String expected) {
        return source != null && source.toLowerCase(Locale.ROOT).contains(expected.trim().toLowerCase(Locale.ROOT));
    }

    private String normalizeDomain(String value) {
        if (!StringUtils.hasText(value)) return "A";
        char first = Character.toUpperCase(value.trim().charAt(0));
        return first >= 'A' && first <= 'M' ? String.valueOf(first) : "A";
    }

    // Older tickets and proposal requests can still carry the delegation code or its display label.
    private static final String ROLE_GATE_DELEGATED_APPROVER = "DELEGATED_APPROVER";
    private static final String ROLE_GATE_DELEGATED_APPROVER_LABEL = "另一位有审批批准权限和对应业务权限的管理员";
    private static final String ROLE_GATE_SUPER_ADMIN = "另一位具备 A2 批准权限的超级管理员，如该操作另有业务权限要求，也须具备";
    private static final Set<String> LEGACY_APPROVER_LABELS = Set.of("财务 / 超管", "负责人", "运维", "审批确认",
            "需要审批（发起人和审批人不能是同一人）");

    private String normalizeRoleGate(String value) {
        if (!StringUtils.hasText(value) || "TWO_PERSON".equalsIgnoreCase(value.trim())) {
            return "超管";
        }
        return value.trim();
    }

    private String roleGateText(String value, AuditReplayCommand command) {
        String normalized = normalizeRoleGate(value);
        String approvalRoleGate = approvalRoleGateText(normalized, command);
        if (approvalRoleGate != null) return approvalRoleGate;
        return isDelegatedRoleGate(normalized) ? ROLE_GATE_DELEGATED_APPROVER_LABEL : normalized;
    }

    private String approvalRoleGateText(String value, AuditReplayCommand command) {
        // Retired and non-replayable tickets keep their original execution label.
        if (!AuditReplayDispatcher.recognizesOperation(command) || retiredOperation(command)
                || AuditReplayBusinessPermissionGuard.requiresDirectJ1Execution(command)
                || replayBusinessPermissionGuard.isF5StatusUiAlias(command)) return null;
        if (AuditReplayBusinessPermissionGuard.isVRankOverride(command))
            return "另一位具备 A2 批准权限和用户 V 等级调整权限的管理员";
        if ("H".equals(command.domain()) && H7VoucherDisposition.isOperation(command))
            return "另一位具备 A2 批准权限和代金券操作权限的超级管理员";
        if (replayBusinessPermissionGuard.requiresProductWritePermission(command))
            return "另一位具备 A2 批准权限和商品管理写权限的超级管理员";
        // The decision guard requires a super administrator for the remaining operations.
        // Preserve already accurate labels, including the literal used by the A4 and I7 flows.
        return isDelegatedRoleGate(value) || LEGACY_APPROVER_LABELS.contains(value)
                || value.contains("管理员") && !value.contains("超级管理员") && !value.contains("超管")
                ? ROLE_GATE_SUPER_ADMIN : null;
    }

    private boolean isDelegatedRoleGate(String value) {
        return ROLE_GATE_DELEGATED_APPROVER.equalsIgnoreCase(value) || "门槛者".equals(value);
    }

    private List<AuditStatsBucket> topActions() {
        AuditStatsQueryRequest request = new AuditStatsQueryRequest();
        request.setDays(7);
        request.setLimit(10);
        List<AuditStatsBucket> rows = auditLogService.topActions(request);
        return rows == null ? List.of() : rows;
    }

    private String normalizeText(String value) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException("value is required");
        }
        return value.trim();
    }

    private <T> ApiResult<T> fail(OpsErrorCode errorCode, String message) {
        return ApiResult.fail(errorCode.httpStatus(), message);
    }

    private <T> ApiResult<T> fail(OpsErrorCode errorCode) {
        return fail(errorCode, errorCode.name());
    }

    private static OperationSeed op(
            String id,
            String action,
            String obj,
            String beforeValue,
            String afterValue,
            String operator,
            String operatorRole,
            String type,
            boolean amplifies,
            boolean sos,
            String ts,
            boolean mine,
            String roleGate,
            String reason) {
        return new OperationSeed(id, action, obj, beforeValue, afterValue, operator, operatorRole, type, amplifies, sos,
                ts, mine, roleGate, reason);
    }

    private static AuditLogSeed audit(
            String ts,
            String actor,
            String role,
            String action,
            String obj,
            String delta,
            String domain,
            String ip,
            String resourceType) {
        return new AuditLogSeed(ts, actor, role, action, obj, delta, domain, ip, resourceType);
    }

    private record DecisionActor(String actor, String action, Identity identity) {
    }

    private record OperationSeed(
            String id,
            String action,
            String obj,
            String beforeValue,
            String afterValue,
            String operator,
            String operatorRole,
            String type,
            boolean amplifies,
            boolean sos,
            String ts,
            boolean mine,
            String roleGate,
            String reason) {
    }

    private record AuditLogSeed(
            String ts,
            String actor,
            String role,
            String action,
            String obj,
            String delta,
            String domain,
            String ip,
            String resourceType) {
        String riskLevel() {
            return "D".equals(domain) || "A".equals(domain) ? "HIGH" : "MEDIUM";
        }

        String resourceId() {
            return obj;
        }
    }

    private record MechanismConfig(
            String key,
            String name,
            String sub,
            String configKey,
            boolean locked) {
        String remark(String reason) {
            return "A2 mechanism param change: " + reason.trim();
        }
    }
}
