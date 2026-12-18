package ffdd.opsconsole.platform.application;

import ffdd.opsconsole.content.application.SupportOwnershipService;
import com.fasterxml.jackson.databind.JsonNode;
import ffdd.opsconsole.device.application.HostingCenterService;
import ffdd.opsconsole.device.application.CatalogProductSeriesService;
import ffdd.opsconsole.emergency.application.OpsKillSwitchService;

import ffdd.opsconsole.device.application.E2TaskPricingApproval;
import ffdd.opsconsole.growth.application.H8RewardParamApproval;
import ffdd.opsconsole.growth.application.H5GrowthApproval;
import ffdd.opsconsole.growth.gift.GiftCodeBatches;
import ffdd.opsconsole.growth.application.H3GrowthApproval;
import ffdd.opsconsole.growth.application.H1GrowthApproval;
import ffdd.opsconsole.growth.facade.GrowthRhythmSnapshot;
import ffdd.opsconsole.growth.application.H4GrowthApproval;
import ffdd.opsconsole.growth.application.H7VoucherDisposition;
import ffdd.opsconsole.device.application.OpsDeviceService;
import ffdd.opsconsole.growth.application.OpsGrowthService;
import ffdd.opsconsole.growth.application.OpsReferralRewardService;
import ffdd.opsconsole.growth.dto.ReferralSettlementRunRequest;
import ffdd.opsconsole.risk.application.K1RiskApproval;
import ffdd.opsconsole.risk.application.K2OtpInitialApproval;
import ffdd.opsconsole.finance.application.WithdrawalConfigApproval;
import ffdd.opsconsole.market.application.G2G7ParamApproval;
import ffdd.opsconsole.market.application.G3MarketApproval;
import ffdd.opsconsole.market.application.G4CatalogApproval;
import ffdd.opsconsole.market.application.G4DividendApproval;
import ffdd.opsconsole.market.application.G4ParamApproval;
import ffdd.opsconsole.team.application.F5CommissionService;
import ffdd.opsconsole.team.application.LeadershipPoolService;
import ffdd.opsconsole.team.application.TeamFundApproval;
import ffdd.opsconsole.team.application.HardwareQuotaApproval;
import ffdd.opsconsole.treasury.application.TreasuryThresholdApproval;
import org.springframework.beans.factory.annotation.Autowired;

import ffdd.opsconsole.common.api.OpsErrorCode;
import ffdd.opsconsole.market.application.OpsNexMarketService;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.common.boundary.PhoneReplacementContract;
import ffdd.opsconsole.common.boundary.PhoneReplacementContract.Policy;
import ffdd.opsconsole.content.domain.TrustDisclosureRepository;
import ffdd.opsconsole.content.domain.TrustSectionView;
import ffdd.opsconsole.content.domain.DisclosureDraftView;
import ffdd.opsconsole.content.application.DisclosureContentHash;
import ffdd.opsconsole.content.application.LearningCourseActivationApproval;
import ffdd.opsconsole.content.application.OpsI18nLearningService;
import ffdd.opsconsole.content.application.OpsTrustDisclosureService;
import ffdd.opsconsole.device.domain.ComputeConfigRegistry;
import ffdd.opsconsole.emergency.domain.EmergencyControlRepository;
import ffdd.opsconsole.market.facade.GenesisParamPermissions;
import ffdd.opsconsole.platform.domain.AuditReplayCommand;
import ffdd.opsconsole.platform.domain.AuditLockTarget;
import ffdd.opsconsole.platform.dto.AuditOperationProposalRequest;
import ffdd.opsconsole.platform.dto.AuditCenterOverview.RoleGrantsDiff;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.PhoneReplacementException;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.shared.security.AdminPermissionCache;
import ffdd.opsconsole.shared.security.SuperAdminAuthorization;
import ffdd.opsconsole.user.application.SponsorChangeService;
import ffdd.opsconsole.team.application.OpsTeamService;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@ApplicationService
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AuditReplayBusinessPermissionGuard {


    static final String E4_REFUND_AUTHORITY = "device_e4_order_refund";
    static final String DECISION_SUPER_ADMIN_REQUIRED = "A2_SUPER_ADMIN_APPROVAL_REQUIRED";
    static final String J4_PLAYBOOK_SNAPSHOT_CHANGED = "J4_PLAYBOOK_SNAPSHOT_CHANGED";
    private static final String J4_EXECUTE_AUTHORITY = "emergency_j4_playbook_execute";
    private static final String E1_WRITE_AUTHORITY = "device_e1_write";
    private static final String E5_RESTORE_OPERATION = "e3_restore";
    private static final String E5_RESTORE_AUTHORITY = "device_e5_write";
    private static final Set<String> E1_RELEASE_RULE_OPERATIONS = Set.of(
            "e1_phase_create", "e1_phase_patch", "e1_phase_archive", "e1_gate_create", "e1_gate_patch",
            "e1_gate_archive", "e1_gate_field", "e1_bundle_discount", "e1_early_access_update");
    private static final Set<String> E1_CATALOG_CHANGE_OPERATIONS = Set.of(
            "e1_sku_status", "e1_sku_delete", "e1_phone_task_policy");
    public static final Set<String> F5_ACTION_AUTHORITIES = Set.of(
            "network_f5_commission_freeze", "network_f5_commission_suspend", "network_f5_commission_release",
            "network_f5_commission_reverse", "network_f5_commission_reissue");

    private static final Set<String> SENSITIVE_TRUST_SECTIONS = Set.of(
            "financials", "nexnarrative", "nexstory", "auditsreserves", "compliancebadges");
    private static final Map<String, String> A1_ACCOUNT_PROPOSAL_AUTHORITIES = Map.of(
            "a1_account_update_profile", "platform_a1_write",
            "a1_account_change_role", "platform_a1_account_role_change",
            "a1_account_reset_2fa", "platform_a1_account_2fa_reset",
            "a1_account_status_update", "platform_a1_account_disable");
    private static final Set<String> I3_CAP_TIERS = Set.of("critical", "high", "normal", "low");
    private static final Map<String, String> E3_CONFIG_TARGET_IDS = Map.ofEntries(
            Map.entry("E.device.capacity.band1DeltaPct", "capacityBand1DeltaPct"),
            Map.entry("E.device.capacity.band2DeltaPct", "capacityBand2DeltaPct"),
            Map.entry("E.device.capacity.band3DeltaPct", "capacityBand3DeltaPct"),
            Map.entry("E.device.stageEarlyEnd", "stageEarlyEnd"),
            Map.entry("E.device.stageMidEnd", "stageMidEnd"),
            Map.entry("E.device.cycleMonths", "cycleMonths"),
            Map.entry("E.device.capacity.floorPct", "capacityFloorPct"),
            Map.entry("E.device.capacity.subsidyDays", "capacitySubsidyDays"),
            Map.entry("E.device.capacity.applyTo.phone", "capacityApplyToPhone"),
            Map.entry("E.device.capacity.applyTo.cloud-share", "capacityApplyToCloudShare"),
            Map.entry("E.device.capacity.applyTo.pc-gpu", "capacityApplyToPcGpu"),
            Map.entry("E.device.capacity.applyTo.stellarbox-s1", "capacityApplyToS1"),
            Map.entry("E.device.capacity.applyTo.stellarbox-pro", "capacityApplyToPro"),
            Map.entry("E.device.capacity.applyTo.stellarbox-pro-v2", "capacityApplyToProV2"),
            Map.entry("E.device.capacity.applyTo.stellarrack-p1", "capacityApplyToRackP1"),
            Map.entry("E.device.capacity.applyTo.stellarrack-p2", "capacityApplyToRackP2"),
            Map.entry("E.device.taskLock.s1", "taskLockS1"),
            Map.entry("E.device.taskLock.pro", "taskLockPro"),
            Map.entry("E.device.taskLock.rack", "taskLockRack"),
            Map.entry("E.tradein.enabled", "tradeinEnabled"),
            Map.entry("E.tradein.ladder.cut1", "tradeinLadderCut1"),
            Map.entry("E.tradein.ladder.cut2", "tradeinLadderCut2"),
            Map.entry("E.tradein.ladder.cut3", "tradeinLadderCut3"),
            Map.entry("E.tradein.ladder.cut4", "tradeinLadderCut4"),
            Map.entry("E.tradein.ladder.credit1", "tradeinLadderCredit1"),
            Map.entry("E.tradein.ladder.credit2", "tradeinLadderCredit2"),
            Map.entry("E.tradein.ladder.credit3", "tradeinLadderCredit3"),
            Map.entry("E.tradein.ladder.credit4", "tradeinLadderCredit4"),
            Map.entry("E.tradein.ladder.credit5", "tradeinLadderCredit5"),
            Map.entry("E.tradein.requireHigherPrice", "tradeinRequireHigherPrice"),
            Map.entry("E.tradein.maxDevicesPerOrder", "tradeinMaxDevicesPerOrder"),
            Map.entry("E.tradein.eligibility", "eligibility"),
            Map.entry("E.tradein.promoMult", "promoMult"),
            Map.entry("E.tradein.promo.cooldownDays", "promoCooldownDays"),
            Map.entry("E.tradein.promo.maxPerSession", "promoMaxPerSession"),
            Map.entry("E.tradein.promo.delaySec", "promoDelaySeconds"),
            Map.entry("E.tradein.promo.minAgeDays", "promoMinAgeDays"),
            Map.entry("E.tradein.promo.routes", "promoRoutes"),
            Map.entry("E.tradein.inventorySoftMax", "inventorySoftMax"),
            Map.entry("E.release.earlyAccess.enabled", "earlyAccessEnabled"),
            Map.entry("E.release.earlyAccess.leadDays", "earlyAccessLeadDays"));
    private final TrustDisclosureRepository trustDisclosureRepository;
    private final AdminOperatorRoleResolver roleResolver;
    private final EmergencyControlRepository emergencyControlRepository;
    private final org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies;
    private final PlatformConfigFacade configFacade;
    private final ffdd.opsconsole.growth.application.WeeklyRegionPolicyService weeklyRegionPolicies;
    private final PhoneReplacementContract phoneReplacement;
    private final ffdd.opsconsole.finance.cregis.CregisDepositPolicyService depositPolicies;
    @Autowired
    private SupportOwnershipService supportOwnership;
    private final ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService legacyUnknownZeroCredit;
    private final TeamCommissionRepository teamCommissionRepository;
    @Autowired
    private AdminPermissionCache permissions;
    @Autowired
    private WithdrawalConfigApproval withdrawalConfigApproval;
    @Autowired
    private TreasuryThresholdApproval treasuryThresholdApproval;
    @Autowired
    private E2TaskPricingApproval e2TaskPricingApproval;
    @Autowired
    private TeamFundApproval teamFundApproval;
    @Autowired
    private HardwareQuotaApproval hardwareQuotaApproval;
    @Autowired
    private ffdd.opsconsole.team.application.AmbassadorMaterialService ambassadorMaterials;
    @Autowired
    private G3MarketApproval g3MarketApproval;
    @Autowired
    private G2G7ParamApproval g2g7ParamApproval;
    @Autowired
    private G4CatalogApproval g4CatalogApproval;
    @Autowired
    private G4DividendApproval g4DividendApproval;
    @Autowired
    private G4ParamApproval g4ParamApproval;
    @Autowired
    private H8RewardParamApproval h8RewardParamApproval;
    @Autowired
    private OpsReferralRewardService referralRewards;
    @Autowired
    private H1GrowthApproval h1GrowthApproval;
    @Autowired
    private H5GrowthApproval h5GrowthApproval;
    @Autowired
    private GiftCodeBatches giftBatches;
    @Autowired
    private H3GrowthApproval h3GrowthApproval;
    @Autowired
    private H4GrowthApproval h4GrowthApproval;
    @Autowired
    private OpsGrowthService growth;
    @Autowired
    private K1RiskApproval k1RiskApproval;
    @Autowired
    private K2OtpInitialApproval k2OtpInitialApproval;
    @Autowired
    private LearningCourseActivationApproval learningCourseActivationApproval;
    @Autowired
    private A4RegistryApproval a4RegistryApproval;
    @Autowired
    private org.springframework.beans.factory.ObjectProvider<OpsPlatformRoleService> platformRoles;
    @Autowired
    private SuperAdminAuthorization superAdmins;
    @Autowired
    private OpsKillSwitchService killSwitches;
    @Autowired
    private ffdd.opsconsole.device.application.OpsDeviceService devices;
    @Autowired
    private ffdd.opsconsole.onboarding.mapper.OnboardingCalibrationMapper calibrationMapper;

    public AuditReplayBusinessPermissionGuard(TrustDisclosureRepository trustDisclosureRepository,
            AdminOperatorRoleResolver roleResolver, EmergencyControlRepository emergencyControlRepository,
            org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies,
            PlatformConfigFacade configFacade,
            ffdd.opsconsole.growth.application.WeeklyRegionPolicyService weeklyRegionPolicies,
            PhoneReplacementContract phoneReplacement,
            ffdd.opsconsole.finance.cregis.CregisDepositPolicyService depositPolicies) {
        this(trustDisclosureRepository,roleResolver,emergencyControlRepository,directPolicies,configFacade,
                weeklyRegionPolicies,phoneReplacement,depositPolicies,null,null);
    }

    public AuditReplayBusinessPermissionGuard(TrustDisclosureRepository trustDisclosureRepository,
            AdminOperatorRoleResolver roleResolver, EmergencyControlRepository emergencyControlRepository,
            org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies,
            PlatformConfigFacade configFacade,
            ffdd.opsconsole.growth.application.WeeklyRegionPolicyService weeklyRegionPolicies,
            PhoneReplacementContract phoneReplacement,
            ffdd.opsconsole.finance.cregis.CregisDepositPolicyService depositPolicies,
            ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService legacyUnknownZeroCredit) {
        this(trustDisclosureRepository, roleResolver, emergencyControlRepository, directPolicies, configFacade,
                weeklyRegionPolicies, phoneReplacement, depositPolicies, legacyUnknownZeroCredit, null);
    }

    public AuditReplayBusinessPermissionGuard(TrustDisclosureRepository trustDisclosureRepository,
            AdminOperatorRoleResolver roleResolver, EmergencyControlRepository emergencyControlRepository,
            org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies,
            PlatformConfigFacade configFacade) {
        this(trustDisclosureRepository, roleResolver, emergencyControlRepository, directPolicies, configFacade, null, null);
    }

    public AuditReplayBusinessPermissionGuard(TrustDisclosureRepository trustDisclosureRepository,
            AdminOperatorRoleResolver roleResolver, EmergencyControlRepository emergencyControlRepository,
            org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies,
            PlatformConfigFacade configFacade,
            ffdd.opsconsole.growth.application.WeeklyRegionPolicyService weeklyRegionPolicies) {
        this(trustDisclosureRepository, roleResolver, emergencyControlRepository, directPolicies, configFacade, weeklyRegionPolicies, null);
    }

    public AuditReplayBusinessPermissionGuard(TrustDisclosureRepository trustDisclosureRepository,
            AdminOperatorRoleResolver roleResolver, EmergencyControlRepository emergencyControlRepository,
            org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.team.application.DirectReferralPolicyService> directPolicies,
            PlatformConfigFacade configFacade,
            ffdd.opsconsole.growth.application.WeeklyRegionPolicyService weeklyRegionPolicies,
            PhoneReplacementContract phoneReplacement) {
        this(trustDisclosureRepository, roleResolver, emergencyControlRepository, directPolicies, configFacade,
                weeklyRegionPolicies, phoneReplacement, null);
    }

    public record DelegatedProposalDescriptor(
            String action,
            String objectId,
            String beforeValue,
            String afterValue,
            String sourceDomain,
            String operationType,
            boolean amplifies,
            AuditLockTarget target,
            TeamFundApproval.Review teamReview,
            G3MarketApproval.Review marketReview,
            JsonNode withdrawalConfigChanges,
            String e2PricingMaterialRevision) {
        public DelegatedProposalDescriptor(
                String action, String objectId, String beforeValue, String afterValue,
                String sourceDomain, String operationType, boolean amplifies, AuditLockTarget target,
                TeamFundApproval.Review teamReview, G3MarketApproval.Review marketReview, JsonNode withdrawalConfigChanges) {
            this(action, objectId, beforeValue, afterValue, sourceDomain, operationType, amplifies,
                    target, teamReview, marketReview, withdrawalConfigChanges, null);
        }
        public DelegatedProposalDescriptor(
                String action, String objectId, String beforeValue, String afterValue,
                String sourceDomain, String operationType, boolean amplifies, AuditLockTarget target,
                TeamFundApproval.Review teamReview, G3MarketApproval.Review marketReview) {
            this(action, objectId, beforeValue, afterValue, sourceDomain, operationType, amplifies,
                    target, teamReview, marketReview, null);
        }
        public DelegatedProposalDescriptor(
                String action, String objectId, String beforeValue, String afterValue,
                String sourceDomain, String operationType, boolean amplifies, AuditLockTarget target,
                TeamFundApproval.Review teamReview) {
            this(action, objectId, beforeValue, afterValue, sourceDomain, operationType, amplifies, target, teamReview, null);
        }
        public DelegatedProposalDescriptor(
                String action, String objectId, String beforeValue, String afterValue,
                String sourceDomain, String operationType, boolean amplifies, AuditLockTarget target) {
            this(action, objectId, beforeValue, afterValue, sourceDomain, operationType, amplifies, target, null);
        }
    }

    static boolean isE4Refund(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && "e4_order_refund".equals(command.op());
    }

    static boolean isE5Restore(AuditReplayCommand command) {
        return command != null && "E".equalsIgnoreCase(Objects.toString(command.domain(), "").trim())
                && E5_RESTORE_OPERATION.equalsIgnoreCase(Objects.toString(command.op(), "").trim());
    }

    static AuditLockTarget e5RestoreTarget(AuditReplayCommand command) {
        String id = command.params() == null ? "" : positiveIdentifier(command.params().get("deviceId"));
        return id.isEmpty() ? null : new AuditLockTarget("E", "device", id);
    }

    static boolean isE1ReleaseRuleOperation(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && command.op() != null
                && E1_RELEASE_RULE_OPERATIONS.contains(command.op());
    }

    static boolean isE1CatalogChangeOperation(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && command.op() != null
                && E1_CATALOG_CHANGE_OPERATIONS.contains(command.op());
    }

    static boolean isSkuCreate(AuditReplayCommand command) {
        return command != null && "E".equals(command.domain()) && "e1_sku_create".equals(command.op());
    }

    static String skuCreateRequestId(AuditReplayCommand command) {
        return isSkuCreate(command) && command.params() != null
                && command.params().get("createRequestId") instanceof String id ? id : null;
    }

    static AuditLockTarget skuCreateTarget(String requestId) {
        return new AuditLockTarget("E", "device_sku_create", requestId);
    }

    private static boolean isSkuCreateTarget(AuditLockTarget target) {
        return target != null && "E".equalsIgnoreCase(Objects.toString(target.domain(), "").trim())
                && "device_sku_create".equalsIgnoreCase(Objects.toString(target.type(), "").trim());
    }

    static boolean isUserSessionRevocation(AuditReplayCommand command) {
        return command != null && "C".equalsIgnoreCase(command.domain())
                && "c2_session_revoke_all".equalsIgnoreCase(command.op());
    }

    private static boolean isD1D2Replay(AuditReplayCommand command) {
        return command != null && "D".equalsIgnoreCase(command.domain())
                && command.op() != null && Set.of("d_cregis_deposit_policy", "d2_withdraw_approve", "d2_withdraw_unfreeze")
                        .contains(command.op().trim().toLowerCase(Locale.ROOT));
    }

    boolean isScopedD1D2Replay(AuditReplayCommand command, long actorId) {
        return isD1D2Replay(command) && supportOwnership.supportReader(actorId);
    }

    boolean canReadOwnFinanceProposal(AuditReplayCommand command, long actorId, Set<String> grants) {
        if (command == null || !"D".equalsIgnoreCase(text(command.domain()))) return false;
        if (WithdrawalConfigApproval.supports(command)) {
            return withdrawalConfigApproval.canReadOwnProposal(command, actorId, grants);
        }
        String operation = text(command.op()).toLowerCase(Locale.ROOT);
        return "d_cregis_deposit_policy".equals(operation) && grants.contains(requiredAuthority(command, operation))
                && !isScopedD1D2Replay(command, actorId);
    }

    /** Checks permissions for the stored proposal without revalidating its historical business inputs. */
    boolean hasMappedProposalGrant(AuditReplayCommand command, String domain, long actorId, Set<String> grants) {
        if (isScopedD1D2Replay(command, actorId)) return false;
        if (WithdrawalConfigApproval.supports(command)) {
            return canReadOwnFinanceProposal(command, actorId, grants);
        }
        if (isE1ReleaseRuleOperation(command)) {
            return command.params() != null && !command.params().isEmpty() && grants.contains(E1_WRITE_AUTHORITY);
        }
        String operation = text(command.op()).toLowerCase(Locale.ROOT);
        if ("F".equals(domain) && "f_config_batch".equals(operation)) {
            return fConfigBatchCommands(command.params()).stream()
                    .allMatch(item -> hasMappedProposalGrant(item, domain, actorId, grants));
        }
        String required = requiredAuthority(command, operation);
        if (required == null || !grants.contains(required)) return false;
        if (isE4Refund(command)) return hasRefundMakerRole(actorId);
        if (isVRankOverride(command)) return grants.contains("network_f1_read");
        if ("E".equals(domain) && Set.of(HostingCenterService.OPERATION, CatalogProductSeriesService.OPERATION, "e6_onboarding_yield_sku").contains(operation)) {
            return grants.contains("device_e1_read");
        }
        if ("E".equals(domain) && "e6_compute_config_batch".equals(operation)) {
            var values = canonicalComputeBatchValues(command.params());
            return values != null && (grants.contains("device_e6_flag_toggle")
                    || values.keySet().stream().noneMatch(ComputeConfigRegistry::isFlagParamKey));
        }
        return true;
    }

    private boolean hasRefundMakerRole(Long actorId) {
        return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                || permissions.getPermissionGrantRoles(actorId, E4_REFUND_AUTHORITY).contains("FINANCE_LEAD");
    }

    public boolean canProposeH7(AuditReplayCommand command) {
        return H7VoucherDisposition.isOperation(command) && "H".equals(command.domain())
                && hasAuthority(H7VoucherDisposition.AUTHORITY);
    }

    public boolean canProposeF5(AuditReplayCommand command) {
        String authority = f5ActionAuthority(command);
        return authority != null && hasAuthority(authority) && delegatedDescriptor(command) != null;
    }

    public boolean canProposeHardwareQuota(AuditReplayCommand command) {
        return HardwareQuotaApproval.supports(command) && hasAuthority(HardwareQuotaApproval.AUTHORITY);
    }

    public boolean hasF5ProposalAuthority() {
        return F5_ACTION_AUTHORITIES.stream().anyMatch(this::hasAuthority);
    }

    boolean canRecoverF3Proposal(AuditReplayCommand command, Set<String> grants) {
        if (command == null || !"F".equalsIgnoreCase(command.domain())
                || !(grants.contains("platform_a2_proposal_create") || grants.contains("platform_a2_write"))) {
            return false;
        }
        if ("f_ui_config".equalsIgnoreCase(command.op())) return canRecoverF3Config(command.params(), grants);
        return "f_config_batch".equalsIgnoreCase(command.op()) && command.params() != null
                && command.params().get("changes") instanceof List<?> changes && !changes.isEmpty()
                && changes.stream().allMatch(item -> item instanceof Map<?, ?> change && canRecoverF3Config(change, grants));
    }

    private boolean canRecoverF3Config(Map<?, ?> params, Set<String> grants) {
        String authority = fConfigAuthority("f_ui_config", params);
        return authority != null && "F3".equals(fSourceDomain("f_ui_config", value(params, "key"))) && grants.contains(authority);
    }

    boolean canRecoverF5Proposal(AuditReplayCommand command, Set<String> grants) {
        String authority = f5ActionAuthority(command);
        return authority != null && grants.contains(authority);
    }

    String f5ActionAuthority(AuditReplayCommand command) {
        if (command == null || !"F".equalsIgnoreCase(text(command.domain()))) return null;
        String operation = text(command.op()).toLowerCase(Locale.ROOT);
        return switch (operation) {
            case "f_commission_status", "f5_commission_reverse", "f5_commission_suspension",
                    "f5_commission_reissue" -> requiredAuthority(command, operation);
            default -> null;
        };
    }

    boolean isF5StatusUiAlias(AuditReplayCommand command) {
        return command != null && "F".equalsIgnoreCase(text(command.domain()))
                && "f_ui_config".equalsIgnoreCase(text(command.op()))
                && OpsTeamService.isCommissionEventStatusKey(value(command.params(), "key"));
    }

    ApiResult<Void> validateAccountCreateMaker() {
        return hasAuthority("platform_a1_write") && hasAuthority("platform_a2_write")
                && superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                ? ApiResult.ok() : ApiResult.fail(403, "ROLE_ASSIGNMENT_FORBIDDEN");
    }

    public ApiResult<Void> validateProposal(AuditReplayCommand command) {
        if (isD1D2Replay(command) && supportOwnership.currentSupportReader())
            return ApiResult.fail(403, "ADMIN_PERMISSION_DENIED");
        if (SponsorChangeService.supports(command)) {
            return !delegatedProposal() && hasAuthority("platform_a2_write")
                    && superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                    ? ApiResult.ok() : ApiResult.fail(403, "SPONSOR_CHANGE_SUPER_ADMIN_REQUIRED");
        }
        if (HardwareQuotaApproval.supports(command)) {
            return canProposeHardwareQuota(command) ? ApiResult.ok()
                    : ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + HardwareQuotaApproval.AUTHORITY);
        }
        if (isE4Refund(command)) {
            Long actor = A2ReplayContext.authenticatedAdminId();
            return hasRefundMakerRole(actor) && permissions.getPermissionCodes(actor).contains(E4_REFUND_AUTHORITY)
                    ? ApiResult.ok() : ApiResult.fail(403, "E4_REFUND_MAKER_FORBIDDEN");
        }
        if (AuditReplayDispatcher.isRetiredBiApproval(command)) {
            return ApiResult.fail(410, "BI_REPORT_APPROVAL_RETIRED");
        }
        if (command != null && OpsNexMarketService.isRetiredStakingReplay(command.domain(), command.op())) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        if (command != null && "G".equals(command.domain())
                && ("g3_override".equals(command.op()) || "g3_curve_update".equals(command.op()))) {
            g3MarketApproval.validateLegacyProposal(command);
        }
        if (A4RegistryApproval.isOperation(command)) {
            return a4RegistryApproval.canPropose(command) ? ApiResult.ok()
                    : ApiResult.fail(403, "A4_REGISTRY_MAKER_FORBIDDEN");
        }
        if (OpsI18nLearningService.isCourseRewardAdjustment(command)
                || OpsI18nLearningService.isCourseRewardRangeAdjustment(command)) {
            return hasAuthority("content_i7_course_reward_adjust") ? ApiResult.ok()
                    : ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:content_i7_course_reward_adjust");
        }
        if (G4CatalogApproval.supports(command)) {
            return g4CatalogApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "G4_CATALOG_MAKER_FORBIDDEN");
        }
        if (LearningCourseActivationApproval.supports(command)) {
            return learningCourseActivationApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "LEARNING_ACTIVATION_MAKER_FORBIDDEN");
        }
        if (GiftCodeBatches.supports(command)) {
            return hasAuthority(GiftCodeBatches.SUBMIT) && hasAuthority("platform_a2_proposal_create")
                    ? ApiResult.ok() : ApiResult.fail(403, "GIFT_CODE_FORBIDDEN");
        }
        if (H4GrowthApproval.supports(command)) {
            return h4GrowthApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "H4_MAKER_FORBIDDEN");
        }
        if (G4DividendApproval.supports(command)) {
            return g4DividendApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "G4_MAKER_FORBIDDEN");
        }
        if (G4ParamApproval.supports(command)) {
            return g4ParamApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "G4_PARAM_MAKER_FORBIDDEN");
        }
        if (H3GrowthApproval.supports(command)) {
            return h3GrowthApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "H3_MAKER_FORBIDDEN");
        }
        if (K1RiskApproval.supports(command)) {
            return k1RiskApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "K1_MAKER_FORBIDDEN");
        }
        if (K2OtpInitialApproval.supports(command)) {
            return k2OtpInitialApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "K2_OTP_MAKER_FORBIDDEN");
        }
        if (G3MarketApproval.supports(command)) {
            return g3MarketApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "G3_APPROVAL_MAKER_FORBIDDEN");
        }
        if (G2G7ParamApproval.supports(command)) {
            return g2g7ParamApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "G2G7_PARAM_MAKER_FORBIDDEN");
        }
        if (H5GrowthApproval.supports(command)) {
            return h5GrowthApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "H5_MAKER_FORBIDDEN");
        }
        if (H8RewardParamApproval.supports(command)) {
            return h8RewardParamApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "H8_REWARD_PARAM_MAKER_FORBIDDEN");
        }
        if (TeamFundApproval.supports(command)) {
            return teamFundApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "FUND_APPROVAL_MAKER_FORBIDDEN");
        }
        if (E2TaskPricingApproval.supports(command)) {
            return e2TaskPricingApproval.canPropose(command)
                    ? ApiResult.ok() : ApiResult.fail(403, "E2_TASK_PRICING_MAKER_FORBIDDEN");
        }
        if (TreasuryThresholdApproval.supports(command)) {
            return treasuryThresholdApproval.validateMaker(command);
        }
        if (WithdrawalConfigApproval.supports(command)) {
            return withdrawalConfigApproval.validateMaker(command);
        }
        if (command == null || command.op() == null) {
            return delegatedProposal()
                    ? ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "A2_BUSINESS_COMMAND_REQUIRED")
                    : ApiResult.ok();
        }
        if (requiresDirectJ1Execution(command)) return ApiResult.fail(409, "J1_DIRECT_EXECUTION_REQUIRED");
        String operation = command.op().trim().toLowerCase(Locale.ROOT);
        if ("E".equalsIgnoreCase(command.domain()) && operation.startsWith("e5_datacenter_")) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        if (ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.OP.equals(operation)) {
            try {
                if (!"E".equals(command.domain())) return ApiResult.fail(422,"LEGACY_UNKNOWN_COMMAND_INVALID");
                var typed=ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService.command(command.params());
            } catch (RuntimeException invalid) { return ApiResult.fail(422,"LEGACY_UNKNOWN_COMMAND_INVALID"); }
        }
        if ("h8_referral_settlement_user".equals(operation)
                && (!"H".equalsIgnoreCase(command.domain())
                    || delegatedHDescriptor(operation, command.params() == null ? Map.of() : command.params()) == null)) {
            return ApiResult.fail(422, "REFERRAL_REWARD_TARGET_REQUEST_INVALID");
        }
        if("promotion_reward_correction".equals(operation)
                &&(!"H".equals(command.domain())||!promotionCorrectionValid(command.params())))
            return ApiResult.fail(422,"PROMOTION_CORRECTION_FIELDS_INVALID");
        ApiResult<Void> ordinaryPermission = validateOrdinaryProposalPermission(command, operation, false);
        if (ordinaryPermission.getCode() != 0) return ordinaryPermission;
        if ("A".equalsIgnoreCase(command.domain()) && "a6_role_grants_update".equals(operation)) {
            ApiResult<Void> snapshot = platformRoles.getObject().validateRoleGrantsProposal(command.params());
            if (snapshot.getCode() != 0) return snapshot;
        }
        if ("H".equalsIgnoreCase(command.domain()) && "h5_checkin_rule".equals(operation)) {
            ApiResult<Void> stale = growth.validateCheckInRuleProposal(command.params());
            if (stale.getCode() != 0) return stale;
        }
        if ("H".equalsIgnoreCase(command.domain()) && "h2_trial_charge".equals(operation)) {
            return ApiResult.fail(410, "TRIAL_EXPLICIT_PURCHASE_REQUIRED");
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e1_bundle_discount".equals(operation)) {
            return OpsDeviceService.validateBundleDiscountProposal(command.params());
        }
        if ("F".equalsIgnoreCase(command.domain())) {
            if ("f_reward_payout_action".equals(operation)) {
                ApiResult<Void> clawback = validateF1RewardClawbackProposal(command.params());
                if (clawback.getCode() != 0) return clawback;
            }
            if ("f_commission_status".equals(operation)) {
                String requestedStatus = OpsTeamService.canonicalCommissionState(value(command.params(), "value"));
                String key = value(command.params(), "key");
                if (Set.of("COOLING", "REJECTED").contains(requestedStatus)
                        && key.matches("F\\.commission\\.CM-[1-9]\\d*\\.status")) {
                    Long eventId = strictLong(key.substring("F.commission.CM-".length(), key.length() - ".status".length()), 1, Long.MAX_VALUE);
                    Map<String, Object> event = eventId == null ? null : teamCommissionRepository.commissionEventById(eventId);
                    if (event != null && "REJECTED".equals(requestedStatus) && "vrank_salary".equals(event.get("kind"))) {
                        return ApiResult.fail(409, "VRANK_SALARY_REVERSE_REQUIRES_EVIDENCE");
                    }
                    if (event != null && "COOLING".equals(requestedStatus) && (event.get("settlementSourceType") == null
                            || "network".equals(event.get("settlementSourceType")))) {
                        String unfreezeBlocked = OpsTeamService.commissionUnfreezeBlockedReason(
                                OpsTeamService.canonicalCommissionState(String.valueOf(event.get("status"))), "COOLING", event.get("unlockAt"));
                        if (unfreezeBlocked != null) return ApiResult.fail(409, unfreezeBlocked);
                    }
                }
            }
            if ("f_config".equals(operation) && OpsTeamService.isBinaryPayoutControlKey(value(command.params(), "key"))) {
                return ApiResult.fail(422, "F3_UI_CONFIG_COMMAND_REQUIRED");
            }
            if (Set.of("f_config", "f_ui_config", "f_unilevel_rule").contains(operation)) {
                OpsTeamService.validateUnilevelUsdtRate(value(command.params(), "key"), value(command.params(), "value"));
            }
            if ("f_ui_config".equals(operation)) {
                ApiResult<Void> direction = validateF3ConfigProposal(command.params());
                if (direction.getCode() != 0) return direction;
            }
            if ("f_config_batch".equals(operation) && command.params() != null
                    && command.params().get("changes") instanceof List<?> changes) {
                for (Object item : changes) {
                    if (item instanceof Map<?, ?> change) {
                        String key = value(change, "key");
                        String next = value(change, "value");
                        OpsTeamService.validateUnilevelUsdtRate(key, next);
                        if (OpsTeamService.isBinaryPayoutControlKey(key)) {
                            ApiResult<Void> direction = validateF3ConfigProposal(change);
                            if (direction.getCode() != 0) return direction;
                        }
                    }
                }
            }
            ApiResult<Void> evidence = validateLeaderboardMemberProposal(operation, command.params());
            if (evidence.getCode() != 0) return evidence;
        }
        if (ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.OP.equals(operation)) {
            if (legacyUnknownZeroCredit==null) return ApiResult.fail(503,"LEGACY_UNKNOWN_RESOLUTION_UNAVAILABLE");
            try { legacyUnknownZeroCredit.validateProposal(ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService.command(command.params())); }
            catch (ffdd.opsconsole.shared.exception.BizException invalid) { return ApiResult.fail(invalid.getCode(),invalid.getMessage()); }
        }
        if ("F".equalsIgnoreCase(command.domain()) && "f4_leaderboard_period_payout".equals(operation)
                && configFacade.activeValue("team.ui.F.leaderboard.paused")
                    .map(value -> Set.of("on", "true", "1", "paused").contains(value.trim().toLowerCase(Locale.ROOT)))
                    .orElse(false)) {
            return ApiResult.fail(409, "F4_LEADERBOARD_PAUSED");
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e6_phone_calibration".equals(operation)) {
            try {
                var proposal = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(command.params(),
                        ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.Proposal.class);
                long now = System.currentTimeMillis();
                if (proposal.expectedRevision() < 0 || proposal.effectiveAt() < 0
                        || proposal.effectiveAt() > now + 366L * 86400000) {
                    return ApiResult.fail(422, "PHONE_CALIBRATION_PROPOSAL_INVALID");
                }
                if (proposal.effectiveAt() > 0 && proposal.effectiveAt() <= now) {
                    return ApiResult.fail(422, "PHONE_CALIBRATION_EFFECTIVE_TIME_NOT_FUTURE");
                }
                var service = new ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService(configFacade,
                        java.time.Clock.systemUTC());
                service.candidate(proposal, service.read());
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                return ApiResult.fail(invalid.getCode(), invalid.getMessage());
            } catch (RuntimeException invalid) {
                return ApiResult.fail(422, "PHONE_CALIBRATION_PROPOSAL_INVALID");
            }
        }
        if ("H".equalsIgnoreCase(command.domain()) && "h3_weekly_region_policy".equals(operation)) {
            if (weeklyRegionPolicies == null) return ApiResult.fail(503, "WEEKLY_REGION_POLICY_UNAVAILABLE");
            try {
                weeklyRegionPolicies.candidate(weeklyRegionPolicies.proposal(command.params()), weeklyRegionPolicies.read());
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                return ApiResult.fail(invalid.getCode(), invalid.getMessage());
            }
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e6_compute_config".equals(operation)
                && !ComputeConfigRegistry.isComputeParamKey(value(command.params(), "paramKey"))) {
            return ApiResult.fail(422, "COMPUTE_PARAM_KEY_INVALID");
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e6_compute_config_batch".equals(operation)) {
            TreeMap<String, Object> values = canonicalComputeBatchValues(command.params());
            if (values == null) return ApiResult.fail(422, "COMPUTE_PARAM_KEY_INVALID");
            if (values.keySet().stream().anyMatch(ComputeConfigRegistry::isFlagParamKey)
                    && !hasAuthority("device_e6_flag_toggle")) {
                return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e6_flag_toggle");
            }
        }
        if (isJ4Execution(command)) {
            return validateJ4MakerAuthority(command);
        }
        if ("I".equalsIgnoreCase(command.domain())
                && Set.of("i4_disclosure_publish", "i5_disclosure_publish").contains(operation)) {
            return validateDisclosureSnapshot(command.params());
        }
        if ("I".equalsIgnoreCase(command.domain()) && "i5_matrix_configure".equals(operation)) {
            var params = command.params();
            String jurisdiction = value(params, "jurisdictionCode");
            if (jurisdiction.isBlank()) jurisdiction = value(params, "jurisdiction");
            DisclosureDraftView target = trustDisclosureRepository
                    .findDisclosureVersion(jurisdiction, value(params, "version")).orElse(null);
            if (target != null && ("published".equalsIgnoreCase(target.status())
                    || "superseded".equalsIgnoreCase(target.status()))
                    && !OpsTrustDisclosureService.hasStoredDisclosureEnglish(target,
                    trustDisclosureRepository.listChapters(jurisdiction, target.version()))) {
                return ApiResult.fail(422, "DISCLOSURE_EN_REQUIRED_FOR_SCOPE");
            }
        }
        return ApiResult.ok();
    }

    RoleGrantsDiff roleGrantsDiff(AuditReplayCommand command) {
        return platformRoles.getObject().roleGrantsDiff(command.params());
    }

    /**
     * Replaces any client-supplied J4 snapshot with the authoritative current definition before an A2 ticket is
     * serialized.  The snapshot binds the maker's target-domain grants to exactly the playbook that the checker
     * will later approve; it is intentionally not an input the browser can choose.
     */
    ApiResult<AuditReplayCommand> bindProposalCommand(AuditOperationProposalRequest request) {
        AuditReplayCommand command = request.command();
        if (SponsorChangeService.supports(command)) return ApiResult.ok(command);
        if (isE5Restore(command)) return bindE5RestoreProposal(request, command);
        if (isSponsorChangeTarget(request.target()) || request.targets() != null
                && request.targets().stream().anyMatch(AuditReplayBusinessPermissionGuard::isSponsorChangeTarget)) {
            return ApiResult.fail(422, "A2_TARGET_MISMATCH");
        }
        if (!OpsI18nLearningService.isCourseRewardRangeAdjustment(command)
                && (isCourseRewardRangeTarget(request.target()) || (request.targets() != null
                && request.targets().stream().anyMatch(AuditReplayBusinessPermissionGuard::isCourseRewardRangeTarget)))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        if (!isSkuCreate(command) && (isSkuCreateTarget(request.target())
                || (request.targets() != null && request.targets().stream()
                        .anyMatch(AuditReplayBusinessPermissionGuard::isSkuCreateTarget)))) {
            return ApiResult.fail(422, "A2_TARGET_MISMATCH");
        }
        if (HardwareQuotaApproval.supports(command)) {
            if (!canProposeHardwareQuota(command)) {
                return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + HardwareQuotaApproval.AUTHORITY);
            }
            try {
                return ApiResult.ok(hardwareQuotaApproval.prepare(command));
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                return ApiResult.fail(invalid.getCode(), invalid.getMessage());
            }
        }
        if ((request.target() != null && "device_datacenter".equals(request.target().type()))
                || (request.targets() != null && request.targets().stream()
                    .anyMatch(target -> target != null && "device_datacenter".equals(target.type())))) {
            return ApiResult.fail(OpsErrorCode.RETIRED_FEATURE.httpStatus(), OpsErrorCode.RETIRED_FEATURE.name());
        }
        if (A4RegistryApproval.isOperation(command)) {
            return ApiResult.ok(a4RegistryApproval.prepare(request));
        }
        if (A4RegistryApproval.isRegistrationTarget(request.target()) || (request.targets() != null
                && request.targets().stream().anyMatch(A4RegistryApproval::isRegistrationTarget))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        if (OpsKillSwitchService.isRestoreCommand(command)) {
            if (!hasAuthority(OpsKillSwitchService.RESTORE_AUTHORITY)) {
                return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + OpsKillSwitchService.RESTORE_AUTHORITY);
            }
            return killSwitches.prepareRestoreProposal(command);
        }
        if (G4CatalogApproval.isOperation(command)) {
            if (!G4CatalogApproval.supports(command)) return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            return ApiResult.ok(g4CatalogApproval.prepare(request, A2ReplayContext.authenticatedAdminId()));
        }
        if (G4CatalogApproval.isCatalogTarget(request.target()) || (request.targets() != null
                && request.targets().stream().anyMatch(G4CatalogApproval::isCatalogTarget))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        if (e2TaskPricingApproval.shouldBindLifecycle(command)) {
            return ApiResult.ok(e2TaskPricingApproval.bindLifecycle(request, A2ReplayContext.authenticatedAdminId()));
        }
        if (isVersionedFUiConfigProposal(command)) {
            ApiResult<AuditReplayCommand> canonical = canonicalizeProposalCommand(command);
            return canonical.getCode() == 0
                    ? ApiResult.ok(bindFUiConfigProposalSnapshot(canonical.getData()))
                    : canonical;
        }
        if (!LearningCourseActivationApproval.isOperation(command)) return canonicalizeProposalCommand(command);
        if (!LearningCourseActivationApproval.supports(command)) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        return ApiResult.ok(learningCourseActivationApproval.prepare(request, A2ReplayContext.authenticatedAdminId()));
    }

    private ApiResult<AuditReplayCommand> bindE5RestoreProposal(AuditOperationProposalRequest request,
                                                               AuditReplayCommand command) {
        if (!hasAuthority(E5_RESTORE_AUTHORITY)) {
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + E5_RESTORE_AUTHORITY);
        }
        AuditLockTarget target = e5RestoreTarget(command);
        if (target == null) return ApiResult.fail(422, "DEVICE_ID_REQUIRED");
        if ((request.target() != null && !target.equals(request.target()))
                || (request.targets() != null && !request.targets().isEmpty())) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        try {
            var snapshot = devices.e5RestoreProposalSnapshot(Long.valueOf(target.id()));
            String owner = Objects.toString(snapshot.userNo(), String.valueOf(snapshot.userId()));
            Map<String, Object> params = Map.of(
                    "deviceId", snapshot.deviceId(), "restoreExpectedUserId", snapshot.userId(),
                    "restoreExpectedBeforeStatus", snapshot.beforeStatus(),
                    "restoreExpectedBeforePauseSource", snapshot.beforePauseSource(),
                    "restoreExpectedAfterStatus", snapshot.afterStatus(),
                    "restoreExpectedAfterDisplay", snapshot.afterDisplay(),
                    "restoreBeforeDisplay", "用户 " + owner + " · " + snapshot.beforeDisplay(),
                    "restoreSerialNumber", Objects.toString(snapshot.serialNumber(), target.id()));
            return ApiResult.ok(new AuditReplayCommand("E", E5_RESTORE_OPERATION, params));
        } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
            return ApiResult.fail(invalid.getCode(), invalid.getMessage());
        }
    }

    private static boolean isCourseRewardRangeTarget(AuditLockTarget target) {
        return target != null && target.type() != null && "learning_reward_range".equalsIgnoreCase(target.type().trim());
    }

    private ApiResult<Void> validateF3ConfigProposal(Map<?, ?> params) {
        String key = value(params, "key");
        String next = value(params, "value");
        OpsTeamService.validateBinaryUiConfig(key, next);
        if (OpsTeamService.isBinaryPayoutControlKey(key)
                && !OpsTeamService.binaryPayoutControlAmplifies(key, value(params, "expectedValue"), next)) {
            return ApiResult.fail(409, "F3_DIRECT_EXECUTION_REQUIRED");
        }
        return ApiResult.ok();
    }

    private boolean isVersionedFUiConfigProposal(AuditReplayCommand command) {
        if (command == null || !"F".equalsIgnoreCase(command.domain())) {
            return false;
        }
        if ("f_ui_config".equalsIgnoreCase(command.op())) {
            return isVersionedFUiConfigKey(value(command.params(), "key"));
        }
        if (!"f_config_batch".equalsIgnoreCase(command.op())
                || command.params() == null
                || !(command.params().get("changes") instanceof List<?> changes)) {
            return false;
        }
        return changes.stream().anyMatch(item -> item instanceof Map<?, ?> change
                && isVersionedFUiConfigKey(value(change, "key")));
    }

    private boolean isVersionedFUiConfigKey(String key) {
        return OpsTeamService.isF4StoredUiConfigKey(key) || OpsTeamService.isBinaryPayoutControlKey(key);
    }

    /** Binds the server's prior value so replay cannot apply an approval to a different change. */
    private AuditReplayCommand bindFUiConfigProposalSnapshot(AuditReplayCommand command) {
        Map<String, Object> params = new LinkedHashMap<>(command.params() == null ? Map.of() : command.params());
        if ("f_config_batch".equalsIgnoreCase(command.op())
                && params.get("changes") instanceof List<?> changes) {
            List<Map<String, Object>> bound = new ArrayList<>(changes.size());
            for (Object item : changes) {
                Map<String, Object> change = new LinkedHashMap<>();
                if (item instanceof Map<?, ?> raw) {
                    raw.forEach((key, value) -> change.put(String.valueOf(key), value));
                }
                String key = value(change, "key");
                if (isVersionedFUiConfigKey(key)) {
                    change.put("expectedValue", OpsTeamService.proposalUiConfigValue(configFacade, key));
                }
                bound.add(change);
            }
            params.put("changes", bound);
            return new AuditReplayCommand(command.domain(), command.op(), params);
        }
        String key = value(params, "key");
        params.put("expectedValue", OpsTeamService.proposalUiConfigValue(configFacade, key));
        return new AuditReplayCommand(command.domain(), command.op(), params);
    }

    public ApiResult<AuditReplayCommand> canonicalizeProposalCommand(AuditReplayCommand command) {
        if (command != null && "E".equalsIgnoreCase(text(command.domain()))
                && (E1_CATALOG_CHANGE_OPERATIONS.contains(text(command.op()).toLowerCase(Locale.ROOT))
                    || "e1_sku_create".equalsIgnoreCase(text(command.op())))
                && !isE1CatalogChangeOperation(command) && !isSkuCreate(command)) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        if (isF5StatusUiAlias(command)) {
            return ApiResult.fail(422, "F5_COMMISSION_STATUS_COMMAND_REQUIRED");
        }
        if (command != null && "F".equalsIgnoreCase(text(command.domain()))
                && "f_vrank_override".equalsIgnoreCase(text(command.op()))) {
            return ApiResult.ok(new AuditReplayCommand("F", "f_vrank_override", command.params()));
        }
        if (command != null && "F".equalsIgnoreCase(command.domain())
                && "f5_commission_suspension".equalsIgnoreCase(command.op())
                && command.params() != null && command.params().get("kinds") instanceof List<?> kinds
                && kinds.stream().anyMatch(kind -> "vrank_salary".equalsIgnoreCase(text(kind).trim()))) {
            return ApiResult.fail(422, "COMMISSION_KIND_INVALID");
        }
        if (command != null && "F".equalsIgnoreCase(command.domain())
                && "f4_leaderboard_period_payout".equalsIgnoreCase(text(command.op()).trim())) {
            Map<String, Object> params = new LinkedHashMap<>(command.params() == null ? Map.of() : command.params());
            params.put("payoutRule", LeadershipPoolService.LEADERBOARD_PAYOUT_RULE);
            return ApiResult.ok(new AuditReplayCommand(command.domain(), command.op(), params));
        }
        if (GiftCodeBatches.supports(command)) return ApiResult.ok(giftBatches.bindMaker(command));
        if (H4GrowthApproval.supports(command)) {
            return ApiResult.ok(h4GrowthApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (G4DividendApproval.supports(command)) {
            return ApiResult.ok(g4DividendApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (G4ParamApproval.supports(command)) {
            return ApiResult.ok(g4ParamApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (H3GrowthApproval.supports(command)) {
            return ApiResult.ok(h3GrowthApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (K1RiskApproval.supports(command)) {
            return ApiResult.ok(k1RiskApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (K2OtpInitialApproval.supports(command)) {
            return ApiResult.ok(k2OtpInitialApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (G3MarketApproval.supports(command)) {
            return ApiResult.ok(g3MarketApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (G2G7ParamApproval.supports(command)) {
            return ApiResult.ok(g2g7ParamApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (H5GrowthApproval.supports(command)) {
            return ApiResult.ok(h5GrowthApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (H8RewardParamApproval.supports(command)) {
            return ApiResult.ok(h8RewardParamApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (TeamFundApproval.supports(command)) {
            return ApiResult.ok(teamFundApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (E2TaskPricingApproval.supports(command)) {
            return ApiResult.ok(e2TaskPricingApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (TreasuryThresholdApproval.supports(command)) {
            return ApiResult.ok(treasuryThresholdApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (WithdrawalConfigApproval.supports(command)) {
            return ApiResult.ok(withdrawalConfigApproval.bindMaker(command, A2ReplayContext.authenticatedAdminId()));
        }
        if (!isJ4Execution(command)) {
            return ApiResult.ok(command);
        }
        J4AuthorizationSnapshot snapshot = currentJ4AuthorizationSnapshot(command);
        if (snapshot == null) {
            return ApiResult.fail(404, "J4_PLAYBOOK_NOT_FOUND");
        }
        if (snapshot.requiredAuthorities().isEmpty()) {
            return ApiResult.fail(422, "J4_TARGET_AUTHORITY_UNMAPPED");
        }
        Map<String, Object> params = new LinkedHashMap<>(command.params() == null ? Map.of() : command.params());
        params.remove("j4AuthorizationSnapshot");
        params.put("j4AuthorizationSnapshot", snapshot.toMap());
        return ApiResult.ok(new AuditReplayCommand(command.domain(), command.op(), params));
    }

    private static boolean isSponsorChangeTarget(AuditLockTarget target) {
        return target != null && "C".equalsIgnoreCase(target.domain())
                && SponsorChangeService.LOCK_TYPE.equalsIgnoreCase(target.type());
    }

    ApiResult<Void> validateRejection(AuditReplayCommand command) {
        return validateDecisionPermission(command, false);
    }

    ApiResult<Void> validateDecisionRole(AuditReplayCommand command) {
        if (isVRankOverride(command)) {
            return validateDecisionAuthority(requiredAuthority(command, command.op()));
        }
        if (superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) return ApiResult.ok();
        return ApiResult.fail(403, hasFundCheckerError(command)
                ? "FUND_APPROVAL_CHECKER_FORBIDDEN" : DECISION_SUPER_ADMIN_REQUIRED);
    }

    private boolean hasFundCheckerError(AuditReplayCommand command) {
        if (command == null) return false;
        String domain = text(command.domain());
        String operation = text(command.op()).trim().toLowerCase(Locale.ROOT);
        if ("H".equalsIgnoreCase(domain)) {
            return "h8_referral_settlement".equals(operation) || "h8_referral_settlement_user".equals(operation);
        }
        if (!"F".equalsIgnoreCase(domain)) return false;
        if (f5ActionAuthority(command) != null) return true;
        return switch (operation) {
            case "f_unilevel_bootstrap", "f_seven_layer_activation", "f_direct_referral_policy",
                    "f4_pool_settle", "f4_leaderboard_period_payout" -> true;
            case "f_config", "f_ui_config", "f_unilevel_rule" ->
                    hasFundConfigCheckerError(operation, value(command.params(), "key"));
            case "f_config_batch" -> command.params() != null
                    && command.params().get("changes") instanceof List<?> changes
                    && changes.stream().anyMatch(item -> item instanceof Map<?, ?> change
                            && hasFundConfigCheckerError("f_ui_config", value(change, "key")));
            default -> false;
        };
    }

    private boolean hasFundConfigCheckerError(String operation, String key) {
        String source = fSourceDomain(operation, key);
        return "F2".equals(source) || "F4".equals(source);
    }

    /** Actor, original command and authorization binding only; safe for the A2 read model. */
    ApiResult<Void> validateDecisionPermission(AuditReplayCommand command, boolean approving) {
        if (isD1D2Replay(command) && supportOwnership.currentSupportReader())
            return ApiResult.fail(403, "ADMIN_PERMISSION_DENIED");
        var role = validateDecisionRole(command);
        if (role.getCode() != 0 && !DECISION_SUPER_ADMIN_REQUIRED.equals(role.getMessage())) return role;
        var business = validateBusinessDecisionPermission(command, approving, role.getCode() == 0);
        // Keep the existing business-specific 403 when the actor also fails the shared decision rule.
        return role.getCode() == 0 || business.getCode() == 403 ? business : role;
    }

    private ApiResult<Void> validateBusinessDecisionPermission(
            AuditReplayCommand command, boolean approving, boolean roleAllowed) {
        if (SponsorChangeService.supports(command)) {
            return roleAllowed && hasAuthority("platform_a2_operation_approve")
                    ? ApiResult.ok() : ApiResult.fail(403, "SPONSOR_CHANGE_SUPER_ADMIN_REQUIRED");
        }
        if (HardwareQuotaApproval.supports(command)) {
            return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                    && hasAuthority("platform_a2_operation_approve") && hasAuthority(HardwareQuotaApproval.AUTHORITY)
                    ? ApiResult.ok() : ApiResult.fail(403, "F4_QUOTA_CHECKER_FORBIDDEN");
        }
        if (isE4Refund(command)) return validateRefundChecker();
        if (approving && isF5StatusUiAlias(command)) return ApiResult.fail(422, "F5_COMMISSION_STATUS_COMMAND_REQUIRED");
        if (A4RegistryApproval.isOperation(command)) return a4RegistryApproval.validateChecker();
        if (OpsKillSwitchService.isRestoreCommand(command)) return validateJ1RestoreChecker();
        if (OpsI18nLearningService.isCourseRewardAdjustment(command)
                || OpsI18nLearningService.isCourseRewardRangeAdjustment(command)) return validateCourseRewardChecker();
        if (G4CatalogApproval.supports(command))
            return g4CatalogApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId(), approving);
        if (LearningCourseActivationApproval.supports(command))
            return learningCourseActivationApproval.validateDecision(command, A2ReplayContext.authenticatedAdminId(), approving);
        if (GiftCodeBatches.supports(command)) return giftBatches.checker(command);
        if (H4GrowthApproval.supports(command)) return h4GrowthApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (G4DividendApproval.supports(command)) return g4DividendApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (G4ParamApproval.supports(command)) return g4ParamApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (H3GrowthApproval.supports(command)) return h3GrowthApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (K1RiskApproval.supports(command)) return k1RiskApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (K2OtpInitialApproval.supports(command)) return k2OtpInitialApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (G3MarketApproval.supports(command)) return g3MarketApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (G2G7ParamApproval.supports(command)) return g2g7ParamApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (H5GrowthApproval.supports(command)) return h5GrowthApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (H8RewardParamApproval.supports(command)) return h8RewardParamApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (TeamFundApproval.supports(command)) return teamFundApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (E2TaskPricingApproval.supports(command)) return e2TaskPricingApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (TreasuryThresholdApproval.supports(command)) return treasuryThresholdApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
        if (WithdrawalConfigApproval.supports(command))
            return withdrawalConfigApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId(), approving);
        if (isE1SuperAdminDecision(command) && !approving) {
            if (!hasAuthority("device_e1_write")) {
                return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e1_write");
            }
            if (!superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
                return ApiResult.fail(403, "E1_SUPER_ADMIN_APPROVAL_REQUIRED");
            }
            return ApiResult.ok();
        }
        if (command == null || command.op() == null)
            return approving ? ApiResult.fail(403, "A2_BUSINESS_COMMAND_REQUIRED") : ApiResult.ok();
        String operation = command.op().trim().toLowerCase(Locale.ROOT);
        if (!approving) {
            return roleAllowed || H7VoucherDisposition.isOperation(command)
                    ? validateRejectionBusinessPermission(command, operation) : ApiResult.ok();
        }
        if (AuditReplayDispatcher.isRetiredBiApproval(command)) {
            return ApiResult.fail(410, "BI_REPORT_APPROVAL_RETIRED");
        }
        if (ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.OP.equals(operation))
            return "E".equals(command.domain()) && hasAuthority("device_e5_write") && hasAuthority("platform_a2_operation_approve")
                    ? ApiResult.ok() : ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e5_write");
        if (isJ4Execution(command)) return validateDecisionAuthority(J4_EXECUTE_AUTHORITY);
        boolean genesisParamApproval = "G".equalsIgnoreCase(text(command.domain())) && "g4_genesis_param".equals(operation);
        String authority = genesisParamApproval ? GenesisParamPermissions.forKey(value(command.params(), "paramKey"))
                : approvalAuthority(command, operation);
        if (authority != null) return validateDecisionAuthority(authority);
        if (genesisParamApproval) return ApiResult.fail(422, "G4_GENESIS_PARAM_KEY_INVALID");
        if (ffdd.opsconsole.market.application.OpsNexMarketService.isRetiredStakingReplay(command.domain(), command.op()))
            return ApiResult.fail(422, "RETIRED_FEATURE");
        if (requiresDirectJ1Execution(command))
            return ApiResult.fail(409, "J1_DIRECT_EXECUTION_REQUIRED");
        if (H1GrowthApproval.supports(command)) {
            ApiResult<Void> h1Checker = h1GrowthApproval.validateChecker(command, A2ReplayContext.authenticatedAdminId());
            if (h1Checker.getCode() != 0) return h1Checker;
        }
        if (isUserSessionRevocation(command)) {
            // C5-BE-03: who may approve "revoke all devices" is a security boundary, not a UI choice.
            if (!hasAuthority("platform_a2_operation_approve")
                    || !superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
                return ApiResult.fail(403, "C5_SESSION_REVOKE_APPROVAL_FORBIDDEN");
            }
        }
        var permission = validateOrdinaryProposalPermission(command, operation, approving);
        if (permission.getCode() != 0) return permission;
        if (isE1SuperAdminDecision(command)
                && !superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
            return ApiResult.fail(403, "E1_SUPER_ADMIN_APPROVAL_REQUIRED");
        }
        return "H".equalsIgnoreCase(command.domain()) && "h2_trial_charge".equals(operation)
                ? ApiResult.fail(410, "TRIAL_EXPLICIT_PURCHASE_REQUIRED") : ApiResult.ok();
    }

    private ApiResult<Void> validateRejectionBusinessPermission(AuditReplayCommand command, String operation) {
        if (OpsNexMarketService.isRetiredStakingReplay(command.domain(), command.op())) return ApiResult.ok();
        if ("F".equalsIgnoreCase(command.domain()) && "f_config_batch".equals(operation)) {
            List<AuditReplayCommand> changes;
            try {
                changes = fConfigBatchCommands(command.params());
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                // A historical unusable command can still be dismissed without executing the batch.
                return ApiResult.ok();
            }
            for (AuditReplayCommand change : changes) {
                var permission = validateRejectionBusinessPermission(change, change.op());
                if (permission.getCode() != 0) return permission;
            }
            return ApiResult.ok();
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e2_phone_tier".equals(operation)) {
            return validateE2PhoneTierPermission(command);
        }
        String authority = "G".equalsIgnoreCase(command.domain()) && "g4_genesis_param".equals(operation)
                ? GenesisParamPermissions.forKey(value(command.params(), "paramKey")) : approvalAuthority(command, operation);
        if (authority == null) authority = requiredAuthority(command, operation);
        if (isUserSessionRevocation(command) && hasAuthority("user_c5_session_revoke_all")) return ApiResult.ok();
        return authority == null ? ApiResult.ok() : validateDecisionAuthority(authority);
    }

    private ApiResult<Void> validateDecisionAuthority(String authority) {
        return hasAuthority("platform_a2_operation_approve") && hasAuthority(authority)
                ? ApiResult.ok() : ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + authority);
    }

    public ApiResult<Void> validateApproval(AuditReplayCommand command) {
        var permission = validateDecisionPermission(command, true);
        return permission.getCode() != 0 ? permission : validateApprovalPreconditions(command);
    }

    ApiResult<Void> validateCurrentJ4CheckerGrants(long actorId) {
        return permissions.getPermissionCodes(actorId).containsAll(Set.of("platform_a2_operation_approve", J4_EXECUTE_AUTHORITY))
                ? ApiResult.ok() : ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + J4_EXECUTE_AUTHORITY);
    }

    ApiResult<Void> validateJ4DecisionSnapshot(AuditReplayCommand command) {
        return validateJ4SnapshotCurrent(command, false);
    }

    boolean supersededPurchaseRate(AuditReplayCommand command) {
        if (command == null || !"F".equalsIgnoreCase(command.domain()) || configFacade == null) return false;
        boolean changesBaseRate = switch (text(command.op()).toLowerCase(Locale.ROOT)) {
            case "f_unilevel_rule", "f_ui_config" -> purchaseRankBaseKey(command.params());
            case "f_config_batch" -> fConfigBatchCommands(command.params()).stream()
                    .anyMatch(item -> purchaseRankBaseKey(item.params()));
            default -> false;
        };
        if (!changesBaseRate) return false;
        var policies = directPolicies == null ? null : directPolicies.getIfAvailable();
        if (policies != null) policies.lockSevenLayerRevision();
        return ffdd.opsconsole.team.application.PurchaseRankPolicy.cutover(configFacade, true) != null;
    }

    private boolean purchaseRankBaseKey(Map<String, Object> params) {
        return Set.of("F.unilevel.L1", "F.unilevel.L2").contains(value(params, "key"));
    }

    /** Execution preconditions stay on the actual approval path, after its shared qualification. */
    ApiResult<Void> validateApprovalPreconditions(AuditReplayCommand command) {
        if (HardwareQuotaApproval.supports(command)) return ApiResult.ok();
        if (command != null && ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.OP.equals(command.op())) {
            if (legacyUnknownZeroCredit == null) return ApiResult.fail(503, "LEGACY_UNKNOWN_RESOLUTION_UNAVAILABLE");
            try {
                legacyUnknownZeroCredit.validateApproval(ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService.command(command.params()));
                return ApiResult.ok();
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                return ApiResult.fail(invalid.getCode(), invalid.getMessage());
            }
        }
        if (isJ4Execution(command)) return validateJ4SnapshotCurrent(command);
        if (isE4Refund(command) || A4RegistryApproval.isOperation(command) || OpsKillSwitchService.isRestoreCommand(command)
                || OpsI18nLearningService.isCourseRewardAdjustment(command)
                || OpsI18nLearningService.isCourseRewardRangeAdjustment(command) || G4CatalogApproval.supports(command)
                || LearningCourseActivationApproval.supports(command) || H4GrowthApproval.supports(command)
                || GiftCodeBatches.supports(command)
                || G4DividendApproval.supports(command) || H3GrowthApproval.supports(command) || K1RiskApproval.supports(command) || K2OtpInitialApproval.supports(command)
                || G3MarketApproval.supports(command) || G2G7ParamApproval.supports(command)
                || H5GrowthApproval.supports(command) || H8RewardParamApproval.supports(command)
                || TeamFundApproval.supports(command) || E2TaskPricingApproval.supports(command)
                || TreasuryThresholdApproval.supports(command) || WithdrawalConfigApproval.supports(command)) return ApiResult.ok();
        String operation = text(command.op()).toLowerCase(Locale.ROOT);
        if (approvalAuthority(command, operation) != null
                || "G".equalsIgnoreCase(text(command.domain())) && "g4_genesis_param".equals(operation)) return ApiResult.ok();
        return validateProposal(command);
    }

    private ApiResult<Void> validateOrdinaryProposalPermission(AuditReplayCommand command, String operation,
            boolean approving) {
        if ("F".equalsIgnoreCase(command.domain()) && "f_config_batch".equals(operation)) {
            for (AuditReplayCommand item : fConfigBatchCommands(command.params())) {
                ApiResult<Void> permission = validateOrdinaryProposalPermission(item, item.op(), approving);
                if (permission.getCode() != 0) return permission;
            }
            return ApiResult.ok();
        }
        if ("E".equalsIgnoreCase(command.domain()) && "e2_phone_tier".equals(operation)) {
            return validateE2PhoneTierPermission(command);
        }
        String authority = requiredAuthority(command, operation);
        if (delegatedProposal() && authority == null) return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_UNMAPPED");
        if (authority != null && !hasAuthority(authority)
                && !(isUserSessionRevocation(command) && hasAuthority("user_c5_session_revoke_all"))
                && !scopedMakerMayPropose(command, operation))
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:" + authority);
        if (approving && "F".equalsIgnoreCase(command.domain()) && "f_ui_config".equals(operation)) {
            String key = value(command.params(), "key");
            if (OpsTeamService.isBinaryPayoutControlKey(key)
                    && OpsTeamService.binaryPayoutControlAmplifies(key,
                            value(command.params(), "expectedValue"), value(command.params(), "value"))
                    && (!hasAuthority("platform_a2_operation_approve")
                        || !superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication()))) {
                return ApiResult.fail(403, "F3_SUPER_ADMIN_APPROVAL_REQUIRED");
            }
        }
        return ApiResult.ok();
    }

    private ApiResult<Void> validateE2PhoneTierPermission(AuditReplayCommand command) {
        Map<String, Object> params = command.params() == null ? Map.of() : command.params();
        // configKey 走收益对比来源推导路径(服务端固定 409),逐币种专权只约束档位日收益(dailyUsdt/dailyNex)。
        boolean tierRoute = value(params, "configKey").isBlank();
        boolean changesUsdt = tierRoute && !value(params, "dailyUsdt").isBlank();
        boolean changesNex = tierRoute && !value(params, "dailyNex").isBlank();
        if (delegatedProposal()) return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_UNMAPPED");
        if (changesUsdt && !hasAuthority("device_e2_phone_tier_usdt")) {
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e2_phone_tier_usdt");
        }
        if (changesNex && !hasAuthority("device_e2_phone_tier_nex")) {
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e2_phone_tier_nex");
        }
        return ApiResult.ok();
    }

    private ApiResult<Void> validateRefundChecker() {
        return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                && permissions.getPermissionCodes(A2ReplayContext.authenticatedAdminId())
                        .containsAll(Set.of("platform_a2_operation_approve", E4_REFUND_AUTHORITY))
                ? ApiResult.ok() : ApiResult.fail(403, "E4_REFUND_APPROVAL_FORBIDDEN");
    }

    private ApiResult<Void> validateCourseRewardChecker() {
        return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                && hasAuthority("platform_a2_operation_approve") && hasAuthority("content_i7_course_reward_adjust")
                ? ApiResult.ok() : ApiResult.fail(403, "LEARNING_COURSE_REWARD_APPROVAL_FORBIDDEN");
    }

    private ApiResult<Void> validateLeaderboardMemberProposal(String operation, Map<String, Object> params) {
        if ("f_ui_config".equals(operation) || "f_config".equals(operation)) {
            return OpsTeamService.validateLeaderboardMemberProposal(
                    teamCommissionRepository, value(params, "key"), value(params, "value"));
        }
        if ("f_config_batch".equals(operation) && params != null && params.get("changes") instanceof List<?> changes) {
            for (Object item : changes) {
                if (item instanceof Map<?, ?> change) {
                    ApiResult<Void> evidence = OpsTeamService.validateLeaderboardMemberProposal(
                            teamCommissionRepository, value(change, "key"), value(change, "value"));
                    if (evidence.getCode() != 0) return evidence;
                }
            }
        }
        return ApiResult.ok();
    }

    private ApiResult<Void> validateJ1RestoreChecker() {
        return superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())
                && hasAuthority("platform_a2_operation_approve") && hasAuthority(OpsKillSwitchService.RESTORE_AUTHORITY)
                ? ApiResult.ok() : ApiResult.fail(403, "J1_RESTORE_CHECKER_FORBIDDEN");
    }

    private ApiResult<Void> validateJ4MakerAuthority(AuditReplayCommand command) {
        ApiResult<Void> snapshotCurrent = validateJ4SnapshotCurrent(command);
        if (snapshotCurrent.getCode() != 0) {
            return snapshotCurrent;
        }
        J4AuthorizationSnapshot snapshot = snapshotFrom(command);
        for (String authority : snapshot.requiredAuthorities()) {
            if (!hasAuthority(authority)) {
                return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(),
                        "A2_BUSINESS_PERMISSION_DENIED:" + authority);
            }
        }
        return ApiResult.ok();
    }

    private ApiResult<Void> validateJ4SnapshotCurrent(AuditReplayCommand command) {
        return validateJ4SnapshotCurrent(command, true);
    }

    private ApiResult<Void> validateJ4SnapshotCurrent(AuditReplayCommand command, boolean lock) {
        J4AuthorizationSnapshot supplied = snapshotFrom(command);
        if (supplied == null || !supplied.code().equalsIgnoreCase(value(command.params(), "code"))) {
            return ApiResult.fail(OpsErrorCode.VALIDATION_FAILED.httpStatus(),
                    "J4_TARGET_AUTHORIZATION_SNAPSHOT_REQUIRED");
        }
        J4AuthorizationSnapshot current = currentJ4AuthorizationSnapshot(command, lock);
        if (current == null) {
            return ApiResult.fail(404, "J4_PLAYBOOK_NOT_FOUND");
        }
        if (current.requiredAuthorities().isEmpty() || current.version().isBlank()) {
            return ApiResult.fail(422, "J4_TARGET_AUTHORITY_UNMAPPED");
        }
        if (!supplied.equals(current)) {
            return ApiResult.fail(409, J4_PLAYBOOK_SNAPSHOT_CHANGED);
        }
        return ApiResult.ok();
    }

    private J4AuthorizationSnapshot currentJ4AuthorizationSnapshot(AuditReplayCommand command) {
        return currentJ4AuthorizationSnapshot(command, true);
    }

    private J4AuthorizationSnapshot currentJ4AuthorizationSnapshot(AuditReplayCommand command, boolean lock) {
        String code = value(command == null ? null : command.params(), "code").toUpperCase(Locale.ROOT);
        if (!code.matches("^SOP-[A-Z0-9-]{1,64}$")) {
            return null;
        }
        Map<String, Object> playbook = (lock ? emergencyControlRepository.playbookForUpdate(code)
                : emergencyControlRepository.playbookForDecision(code)).orElse(null);
        if (playbook == null) {
            return null;
        }
        List<String> requiredAuthorities = new ArrayList<>();
        Object rawSequence = playbook.get("sequence");
        if (!(rawSequence instanceof List<?> sequence) || sequence.isEmpty()) {
            return new J4AuthorizationSnapshot(code, text(playbook.get("version")), List.of(), "");
        }
        StringBuilder canonical = new StringBuilder(code).append('|').append(text(playbook.get("version")));
        for (Object rawStep : sequence) {
            if (!(rawStep instanceof Map<?, ?> map)) {
                return new J4AuthorizationSnapshot(code, text(playbook.get("version")), List.of(), "");
            }
            String domain = text(map.get("domain")).toUpperCase(Locale.ROOT);
            String action = text(map.get("action"));
            String ref = text(map.get("ref"));
            String authority = j4TargetAuthority(domain);
            if (authority == null || action.isBlank() || ref.isBlank()) {
                return new J4AuthorizationSnapshot(code, text(playbook.get("version")), List.of(), "");
            }
            if (!requiredAuthorities.contains(authority)) {
                requiredAuthorities.add(authority);
            }
            canonical.append('|').append(domain).append('\u001f').append(action)
                    .append('\u001f').append(ref).append('\u001f').append(Boolean.TRUE.equals(map.get("approve")));
        }
        return new J4AuthorizationSnapshot(code, text(playbook.get("version")), List.copyOf(requiredAuthorities),
                sha256(canonical.toString()));
    }

    private J4AuthorizationSnapshot snapshotFrom(AuditReplayCommand command) {
        Object rawSnapshot = command == null || command.params() == null
                ? null : command.params().get("j4AuthorizationSnapshot");
        if (!(rawSnapshot instanceof Map<?, ?> raw)) {
            return null;
        }
        String code = text(raw.get("code")).toUpperCase(Locale.ROOT);
        String version = text(raw.get("version"));
        String hash = text(raw.get("hash"));
        Object rawAuthorities = raw.get("requiredAuthorities");
        if (!(rawAuthorities instanceof List<?> values) || code.isBlank() || version.isBlank()
                || !hash.matches("[0-9a-f]{64}")) {
            return null;
        }
        List<String> authorities = values.stream().map(this::text).toList();
        return authorities.isEmpty() || authorities.stream().anyMatch(String::isBlank)
                ? null : new J4AuthorizationSnapshot(code, version, authorities, hash);
    }

    static boolean isJ4Execution(AuditReplayCommand command) {
        return command != null && command.domain() != null && command.op() != null
                && "J".equalsIgnoreCase(command.domain().trim())
                && "j4_playbook_execute".equalsIgnoreCase(command.op().trim());
    }

    private String j4TargetAuthority(String domain) {
        return switch (domain) {
            case "J1" -> "emergency_j1_gate_kill";
            case "J2" -> "emergency_j2_emergency_block";
            case "C2" -> "user_c2_account_freeze";
            case "K1" -> "risk_k1_cluster_freeze";
            case "I3" -> "content_i3_write";
            case "I5" -> "content_i5_disclosure_publish";
            default -> null;
        };
    }

    private String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record J4AuthorizationSnapshot(
            String code, String version, List<String> requiredAuthorities, String hash) {
        Map<String, Object> toMap() {
            return Map.of(
                    "code", code,
                    "version", version,
                    "requiredAuthorities", requiredAuthorities,
                    "hash", hash);
        }
    }

    private boolean scopedMakerMayPropose(AuditReplayCommand command, String operation) {
        if (!delegatedProposal() || command == null || command.domain() == null) {
            return false;
        }
        String role = roleResolver.resolveCode();
        String domain = command.domain().trim().toUpperCase(Locale.ROOT);
        return "GROWTH".equalsIgnoreCase(role)
                && "E".equals(domain)
                && (Set.of("e5_device_force_activate", "e5_device_unbind").contains(operation)
                    || ("e6_compute_config".equals(operation)
                        && ComputeConfigRegistry.isFlagParamKey(value(command.params(), "paramKey"))));
    }

    static boolean isVRankOverride(AuditReplayCommand command) {
        return command != null && "F".equals(command.domain()) && "f_vrank_override".equals(command.op());
    }

    static boolean requiresDirectJ1Execution(AuditReplayCommand command) {
        return command != null && "J".equalsIgnoreCase(command.domain()) && command.op() != null
                && command.op().trim().toLowerCase(Locale.ROOT).startsWith("j1_")
                && !OpsKillSwitchService.isRestoreCommand(command);
    }

    /**
     * A delegated proposer may choose a business command, but may not choose a
     * different display object, lock target, risk direction or approval copy.
     * Canonical fields are derived from the executable command and replace the
     * client-supplied ticket description before persistence.
     */
    ApiResult<DelegatedProposalDescriptor> validateProposalContext(
            AuditOperationProposalRequest request, AuditReplayCommand boundCommand) {
        if (SponsorChangeService.supports(boundCommand)) return ApiResult.ok(null);
        if (isE5Restore(boundCommand)) return ApiResult.ok(e5RestoreDescriptor(boundCommand.params()));
        if (isVRankOverride(boundCommand)) {
            if (delegatedProposal()) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_UNMAPPED");
            }
            if (!hasAuthority("network_f1_read")) {
                return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:network_f1_read");
            }
            String suppliedId = value(boundCommand.params(), "userId");
            String userId = positiveIdentifier(suppliedId);
            if (userId.isEmpty() || !userId.equals(suppliedId)
                    || !new AuditLockTarget("F", "vrank_override", userId).equals(request.target())
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(422, "A2_TARGET_MISMATCH");
            }
            return ApiResult.ok(null);
        }
        if (HardwareQuotaApproval.supports(boundCommand)) {
            var target = HardwareQuotaApproval.target(boundCommand);
            if ((request.target() != null && !target.equals(request.target()))
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor("新增购机名额档位", target.id(),
                    "不存在", "新增档位", "F4", "param", false, target));
        }
        if (A4RegistryApproval.supports(boundCommand)) {
            return ApiResult.ok(A4RegistryApproval.describe(boundCommand));
        }
        if (OpsI18nLearningService.isCourseRewardAdjustment(boundCommand)
                || OpsI18nLearningService.isCourseRewardRangeAdjustment(boundCommand)) {
            // The ticket writer validates the exact context when it attaches the server-only review.
            return ApiResult.ok(null);
        }
        if (G4CatalogApproval.supports(boundCommand)) {
            var target = G4CatalogApproval.TARGET;
            return ApiResult.ok(new DelegatedProposalDescriptor("调整创世节点价格档位", target.id(),
                    (String) boundCommand.params().get("beforeSummary"), (String) boundCommand.params().get("afterSummary"),
                    "G4", "fund", true, target));
        }
        if (LearningCourseActivationApproval.supports(boundCommand)) {
            var target = LearningCourseActivationApproval.target(boundCommand);
            return ApiResult.ok(new DelegatedProposalDescriptor(LearningCourseActivationApproval.action(boundCommand), target.id(),
                    (String) boundCommand.params().get("beforeSummary"), (String) boundCommand.params().get("afterSummary"),
                    "I", "fund", true, target));
        }
        if (E2TaskPricingApproval.isLifecycle(boundCommand)) {
            var preview = e2TaskPricingApproval.preview(boundCommand, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor("变更正式任务目录", review.target().id(),
                    review.before(), review.after(), "E2", "fund", true, review.target()));
        }
        if (G4ParamApproval.supports(boundCommand)) {
            AuditLockTarget target = G4ParamApproval.target(boundCommand);
            if (!"G4".equals(text(request.sourceDomain())) || target == null
                    || !target.id().equals(text(request.obj())) || !target.equals(request.target())
                    || (request.targets() != null && !request.targets().isEmpty()))
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            var review = g4ParamApproval.preview(boundCommand, request.reason());
            return ApiResult.ok(new DelegatedProposalDescriptor("调整创世参数 · " + review.get("displayName"), target.id(),
                    String.valueOf(review.get("before")), String.valueOf(review.get("after")),
                    "G4", "fund", true, target));
        }
        if (G2G7ParamApproval.supports(boundCommand)) {
            AuditLockTarget target = G2G7ParamApproval.target(boundCommand);
            String domain = G2G7ParamApproval.sourceDomain(boundCommand);
            if (target == null || !domain.equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty()))
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            var review = g2g7ParamApproval.preview(boundCommand, request.reason());
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    G2G7ParamApproval.proposalAction(boundCommand), target.id(),
                    String.valueOf(review.get("before")), String.valueOf(review.get("after")),
                    domain, "fund", true, target));
        }
        if (GiftCodeBatches.supports(boundCommand)) {
            AuditLockTarget target = GiftCodeBatches.target(boundCommand);
            if (!"H6".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor("生成礼品码", target.id(),
                    "未生成", giftBatches.summary(boundCommand), "H6", "fund", true, target));
        }
        if (H4GrowthApproval.isRaffleOpen(boundCommand)) {
            return describeH4Proposal(request, boundCommand);
        }
        if (isH8Settlement(boundCommand)) {
            return describeH8SettlementProposal(request, boundCommand);
        }
        if (G3MarketApproval.supports(boundCommand) || isVersionedFUiConfigProposal(boundCommand)) {
            return validateRequestContext(request, boundCommand);
        }
        return validateProposalContext(request);
    }

    private ApiResult<DelegatedProposalDescriptor> describeH8SettlementProposal(
            AuditOperationProposalRequest request, AuditReplayCommand command) {
        var context = validateRequestContext(request, command);
        if (context.getCode() != 0) return context;
        if (!hasAuthority("growth_h8_settle")) {
            return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:growth_h8_settle");
        }
        var descriptor = context.getData();
        var params = command.params();
        boolean targeted = "h8_referral_settlement_user".equalsIgnoreCase(text(command.op()));
        Long user = targeted ? strictLong(params.get("invitedUserId"), 1, 9_007_199_254_740_991L) : null;
        Integer limit = targeted ? Integer.valueOf(1) : strictInteger(params.get("limit"), 1, 100);
        var snapshot = new ReferralSettlementRunRequest(limit, null, null,
                strictLong(params.get("expectedH8Version"), 0, Long.MAX_VALUE),
                strictInteger(params.get("expectedRhythmMonth"), 1, 24), value(params, "rewardSnapshotHash"));
        var review = referralRewards.previewSettlementProposal(user, snapshot);
        return ApiResult.ok(new DelegatedProposalDescriptor(descriptor.action(), descriptor.objectId(),
                review.before(), review.after(), descriptor.sourceDomain(), descriptor.operationType(),
                descriptor.amplifies(), descriptor.target()));
    }

    private boolean isH8Settlement(AuditReplayCommand command) {
        return command != null && "H".equalsIgnoreCase(text(command.domain()))
                && Set.of("h8_referral_settlement", "h8_referral_settlement_user")
                .contains(text(command.op()).toLowerCase(Locale.ROOT));
    }

    private ApiResult<DelegatedProposalDescriptor> describeH4Proposal(
            AuditOperationProposalRequest request, AuditReplayCommand command) {
        AuditLockTarget target = H4GrowthApproval.target(command);
        if (!"H4".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        var preview = h4GrowthApproval.preview(command, request.reason());
        if (preview.getCode() != 0) {
            if (Set.of("EVENT_RULE_INCOMPLETE", "EVENT_LOCALIZED_CONTENT_INCOMPLETE").contains(preview.getMessage())
                    && preview.getData() != null) {
                throw new ffdd.opsconsole.shared.exception.H4EventRuleIncompleteException(
                        preview.getCode(), preview.getMessage(), preview.getData());
            }
            return ApiResult.fail(preview.getCode(), preview.getMessage());
        }
        var review = preview.getData();
        boolean historical = "h4_event_rule".equals(target.type()) && "evt-anniversary-spin".equals(target.id());
        return ApiResult.ok(new DelegatedProposalDescriptor(historical ? "发布历史活动只读记录" : H4GrowthApproval.proposalAction(command), target.id(),
                String.valueOf(review.get("before")), String.valueOf(review.get("after")), "H4", historical ? "param" : "fund", !historical, target));
    }

    AuditReplayCommand bindH4EventCopy(AuditReplayCommand command, String operator,
            String reason, String idempotencyKey, String operationId) {
        return h4GrowthApproval.bindEventCopy(command, operator, reason, idempotencyKey, operationId);
    }

    public ApiResult<DelegatedProposalDescriptor> validateProposalContext(
            AuditOperationProposalRequest request) {
        if (request != null && isE5Restore(request.command())) {
            var bound = bindE5RestoreProposal(request, request.command());
            return bound.getCode() == 0 ? validateProposalContext(request, bound.getData())
                    : ApiResult.fail(bound.getCode(), bound.getMessage());
        }
        return validateRequestContext(request, request == null ? null : request.command());
    }

    private ApiResult<DelegatedProposalDescriptor> validateRequestContext(
            AuditOperationProposalRequest request, AuditReplayCommand command) {
        boolean delegated = delegatedProposal();
        if (isE1ReleaseRuleOperation(command)
                && !superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
            var permission = devices.validateReplayPermission(command);
            if (permission.getCode() != 0) return ApiResult.fail(permission.getCode(), permission.getMessage());
            OpsDeviceService.E1ReleaseProposalReview review;
            try {
                review = devices.e1ReleaseProposalReview(command);
            } catch (ffdd.opsconsole.shared.exception.BizException invalid) {
                return ApiResult.fail(invalid.getCode(), invalid.getMessage());
            } catch (IllegalArgumentException invalid) {
                return ApiResult.fail(422, invalid.getMessage());
            }
            if (!"E1".equals(text(request.sourceDomain())) || !review.objectId().equals(text(request.obj()))
                    || !review.target().equals(request.target())
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor(review.action(), review.objectId(), review.before(),
                    review.after(), "E1", review.operationType(), review.amplifies(), review.target()));
        }
        if (command != null && "E".equals(command.domain()) && Set.of("e1_sku_create", "e1_sku_update").contains(command.op()))
            return ApiResult.ok(delegatedDescriptor(command));

        if (isE1CatalogChangeOperation(command)
                && superAdmins.isSuperAdmin(SecurityContextHolder.getContext().getAuthentication())) {
            return ApiResult.ok(null); // Keep the existing super-admin proposal path.
        }

        if (command != null && "E".equals(command.domain()) && CatalogProductSeriesService.OPERATION.equals(command.op())) {
            if (!hasAuthority("device_e1_read")) return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e1_read");
            var review = devices.reviewCatalogSeries(command.params());
            var target = new AuditLockTarget("E", CatalogProductSeriesService.TARGET_TYPE, review.after().code());
            if (!"E1".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor("调整商品系列 · " + review.after().name(), target.id(),
                    review.before() == null ? "未创建" : review.before().name(),
                    review.after().name(), "E1", "param", false, target));
        }
        if (command != null && "E".equals(command.domain()) && HostingCenterService.OPERATION.equals(command.op())) {
            if (!hasAuthority("device_e1_read")) return ApiResult.fail(403, "A2_BUSINESS_PERMISSION_DENIED:device_e1_read");
            var target = new AuditLockTarget("E", "hosting_centers", "default");
            if (!"E1".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor("调整托管机房清单", target.id(),
                    "托管机房当前清单", "托管机房拟发布清单", "E1", "param", false, target));
        }

        if (command != null && "E".equals(command.domain()) && "e6_onboarding_yield_sku".equals(command.op())) {
            if (!hasAuthority("device_e1_read"))
                return ApiResult.fail(403,"A2_BUSINESS_PERMISSION_DENIED:device_e1_read");
            if (!hasAuthority("platform_a2_read") && !hasAuthority("platform_a2_proposal_create"))
                return ApiResult.fail(403,"A2_BUSINESS_PERMISSION_DENIED:platform_a2_proposal_create");
            var review = devices.reviewOnboardingYieldSku(command.params());
            var target = new AuditLockTarget("E","onboarding_yield_comparison",review.key());
            if (!"E6".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets()!=null && !request.targets().isEmpty()))
                return ApiResult.fail(403,"A2_BUSINESS_CONTEXT_MISMATCH");
            return ApiResult.ok(new DelegatedProposalDescriptor("更换引导对比商品",review.key(),
                    review.beforeValue(),review.afterValue(),"E6","param",false,target));
        }

        if (H7VoucherDisposition.isOperation(command)) {
            var disposition = H7VoucherDisposition.parse(command);
            var target = disposition.target();
            if (!"H7".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var voucher = growth.reviewVoucherDisposition(disposition);
            boolean delete = H7VoucherDisposition.DELETE.equals(command.op());
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    delete ? "删除代金券" : "作废未使用的代金券", target.id(),
                    voucher.get("name") + " · 版本 " + disposition.expectedVersion()
                            + " · 可用 " + voucher.get("availableCount") + " 张 · 已用 " + voucher.get("redeemedCount") + " 张",
                    delete ? "批准后删除券模板，已领取的券保留" : "批准后作废届时仍未使用的券，已使用的券保留",
                    "H7", "param", false, target));
        }
        if (OpsKillSwitchService.isRestoreCommand(command)) {
            AuditLockTarget target = OpsKillSwitchService.restoreTarget(command);
            if (target == null || !"J1".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor("恢复业务开关 · " + target.id(), target.id(),
                    "已关停", "批准后恢复", "J1", "sos", OpsKillSwitchService.requiresRestoreCoverage(target), target));
        }
        if (G4DividendApproval.supports(command)) {
            var target=G4DividendApproval.target(command);
            if (!"G4".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj())) || !target.equals(request.target()) || (request.targets()!=null && !request.targets().isEmpty())) return ApiResult.fail(403,"A2_BUSINESS_CONTEXT_MISMATCH");
            var review=g4DividendApproval.preview(command,request.reason());
            return ApiResult.ok(new DelegatedProposalDescriptor("批准创世分红操作",target.id(),String.valueOf(review.get("before")),String.valueOf(review.get("after")),"G4","fund",true,target));
        }
        if (K1RiskApproval.supports(command)) {
            AuditLockTarget target = K1RiskApproval.target(command);
            if (!"K1".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = k1RiskApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    review.action(), target.id(), review.before(), review.after(), "K1", "fund", true, target));
        }
        if (K2OtpInitialApproval.supports(command)) {
            AuditLockTarget target = K2OtpInitialApproval.target(command);
            if (!"K2".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = k2OtpInitialApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    review.action(), target.id(), review.before(), review.after(), "K2", "fund", true, target));
        }
        if (G2G7ParamApproval.supports(command)) {
            AuditLockTarget target = G2G7ParamApproval.target(command);
            String domain = G2G7ParamApproval.sourceDomain(command);
            if (target == null || !domain.equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var review = g2g7ParamApproval.preview(command, request.reason());
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    G2G7ParamApproval.proposalAction(command), target.id(),
                    String.valueOf(review.get("before")), String.valueOf(review.get("after")),
                    domain, "fund", true, target));
        }
        if (G3MarketApproval.supports(command)) {
            if (!"G3".equals(text(request.sourceDomain())) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = g3MarketApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            var target = review.target();
            if (!target.id().equals(text(request.obj())) || !target.equals(request.target())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor(review.action(), target.id(), review.before(), review.after(),
                    "G3", review.operationType(), review.amplifies(), target, null, review));
        }
        if (H4GrowthApproval.supports(command)) {
            return describeH4Proposal(request, command);
        }
        if (H3GrowthApproval.supports(command)) {
            AuditLockTarget target = H3GrowthApproval.target(command);
            if (!"H3".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = h3GrowthApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor("放宽用户任务配置", target.id(),
                    String.valueOf(review.get("before")), String.valueOf(review.get("after")), "H3", "fund", true, target));
        }
        if (H5GrowthApproval.supports(command)) {
            AuditLockTarget target = H5GrowthApproval.target(command);
            if (!"H5".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = h5GrowthApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    review.action(), target.id(), review.before(), review.after(), "H5", "fund", true, target));
        }
        if (H8RewardParamApproval.supports(command)) {
            AuditLockTarget target = H8RewardParamApproval.target(command);
            if (!"H8".equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = h8RewardParamApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    review.action(), target.id(), review.before(), review.after(), "H8", "fund", true, target));
        }
        if (TeamFundApproval.supports(command)) {
            String source = TeamFundApproval.source(command);
            if (!source.equals(text(request.sourceDomain())) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = teamFundApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            var target = review.target();
            if (!target.id().equals(text(request.obj())) || !target.equals(request.target())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    review.action(), target.id(), review.before(), review.after(), source, "fund", true, target, review));
        }
        if (E2TaskPricingApproval.supports(command) && !E2TaskPricingApproval.isLifecycle(command)) {
            if (!"E2".equals(text(request.sourceDomain())) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = e2TaskPricingApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var review = preview.getData();
            var target = review.target();
            if (!target.id().equals(text(request.obj())) || !target.equals(request.target())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    "放宽任务定价", target.id(), review.before(), review.after(), "E2", "fund", true, target,
                    null, null, null, review.materialRevision()));
        }
        if (TreasuryThresholdApproval.supports(command)) {
            String source = TreasuryThresholdApproval.source(command);
            AuditLockTarget target = TreasuryThresholdApproval.target(command);
            if (!source.equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = treasuryThresholdApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var values = preview.getData();
            return ApiResult.ok(new DelegatedProposalDescriptor(
                    "B1".equals(source) ? "降低兑付覆盖率红线" : "提高提现压力红线", target.id(),
                    (String) values.get("before"), (String) values.get("after"), source, "fund", true, target));
        }
        if (WithdrawalConfigApproval.supports(command)) {
            String source = WithdrawalConfigApproval.source(command);
            AuditLockTarget target = WithdrawalConfigApproval.target(command);
            if (!source.equals(text(request.sourceDomain())) || !target.id().equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var preview = withdrawalConfigApproval.preview(command, request.reason());
            if (preview.getCode() != 0) return ApiResult.fail(preview.getCode(), preview.getMessage());
            var values = preview.getData();
            String action = switch (source) {
                case "D5" -> "放宽提现参数";
                case "D6" -> "调整敏感汇率";
                default -> WithdrawalConfigApproval.bankChannelEnable(command) ? "开放银行卡提现" : "放宽越南盾提现参数";
            };
            return ApiResult.ok(new DelegatedProposalDescriptor(action, target.id(),
                    values.before(), values.after(), source, "fund", true, target, null, null, values.changes()));
        }
        if (command != null && "A".equals(command.domain())
                && A1_ACCOUNT_PROPOSAL_AUTHORITIES.containsKey(text(command.op()))) {
            return validateA1AccountProposalContext(request, command, delegated);
        }
        if (isE4Refund(command)) {
            Object rawOrderNo = command.params() == null ? null : command.params().get("orderNo");
            if (!(rawOrderNo instanceof String suppliedOrderNo) || suppliedOrderNo.isBlank()) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            String orderNo = suppliedOrderNo.trim();
            var target = new AuditLockTarget("E", "device_order", orderNo);
            if (!"E4".equals(text(request.sourceDomain()))
                    || !orderNo.equals(text(request.obj())) || !target.equals(request.target())
                    || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var review = devices.refundProposalReview(command, request.reason());
            return ApiResult.ok(new DelegatedProposalDescriptor("退款设备订单", orderNo,
                    review.state() + " · 原金额 " + review.originalAmountUsdt().toPlainString() + " USDT",
                    "终态退款 · 实退 " + review.refundAmountUsdt().toPlainString() + " USDT",
                    "E4", "fund", true, target));
        }
        if (command != null && Set.of("f_direct_referral_policy","f_seven_layer_activation").contains(command.op())
                && (request.reason() == null || request.reason().trim().length() < 8 || request.reason().trim().length() > 200)) {
            return ApiResult.fail(422, "DIRECT_REFERRAL_POLICY_REQUEST_INVALID");
        }
        String thresholdDial = GrowthRhythmSnapshot.COMPLIANCE_REVIEW_THRESHOLD_DIAL;
        if (H1GrowthApproval.supports(command) && thresholdDial.equals(value(command.params(), "dialKey"))) {
            Integer month = strictInteger(command.params().get("month"), 1, 24);
            var proposed = GrowthRhythmSnapshot.parseComplianceReviewThreshold(value(command.params(), "value"));
            if (month == null || proposed == null) return ApiResult.fail(422, "H1_COMPLIANCE_THRESHOLD_INVALID");
            String id = month + ":" + thresholdDial;
            var target = new AuditLockTarget("H", "growth_phase_dial", id);
            if (!"H1".equals(text(request.sourceDomain())) || !id.equals(text(request.obj()))
                    || !target.equals(request.target()) || (request.targets() != null && !request.targets().isEmpty())) {
                return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
            }
            var before = growth.complianceThresholdBeforeIncrease(month, proposed);
            return ApiResult.ok(new DelegatedProposalDescriptor("调整第 " + month + " 月合规大额线", id,
                    before.toPlainString(), proposed.toPlainString(), "H1", "param", true, target));
        }
        if (supersededPurchaseRate(command)) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "F2_PURCHASE_RATE_SET_BY_BENEFICIARY_RANK_IN_F1");
        }
        DelegatedProposalDescriptor descriptor = delegatedDescriptor(command);
        // Only new E3 proposals require a server snapshot. Historical recovery still uses the original command.
        if (descriptor == null && isE3Config(command)) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "A2_BUSINESS_CONTEXT_UNMAPPED");
        }
        if (descriptor == null) {
            return delegated || isH8Settlement(command)
                    || command != null && "h8_referral_settlement_user".equalsIgnoreCase(text(command.op()))
                    ? ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "A2_BUSINESS_CONTEXT_UNMAPPED")
                    : ApiResult.ok(null);
        }
        AuditLockTarget suppliedTarget = request.target();
        List<AuditLockTarget> canonicalTargets = delegatedTargets(command);
        boolean targetMatches;
        if (canonicalTargets != null) {
            targetMatches = suppliedTarget == null
                    && canonicalTargets.equals(request.targets());
        } else {
            targetMatches = suppliedTarget != null
                    && descriptor.target() != null
                    && descriptor.target().domain().equalsIgnoreCase(text(suppliedTarget.domain()))
                    && descriptor.target().type().equalsIgnoreCase(text(suppliedTarget.type()))
                    && descriptor.target().id().equals(text(suppliedTarget.id()))
                    && (request.targets() == null || request.targets().isEmpty());
        }
        boolean contextMatches = descriptor.sourceDomain().equalsIgnoreCase(text(request.sourceDomain()))
                && descriptor.objectId().equals(text(request.obj()));
        if (!targetMatches || !contextMatches) {
            return ApiResult.fail(OpsErrorCode.FORBIDDEN.httpStatus(), "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        return ApiResult.ok(descriptor);
    }

    private ApiResult<DelegatedProposalDescriptor> validateA1AccountProposalContext(
            AuditOperationProposalRequest request, AuditReplayCommand command, boolean delegated) {
        if (!delegated && A2ReplayContext.isAvatarCommand(command)) {
            return ApiResult.ok(null); // The avatar proposal path verifies its own canonical lock.
        }
        Map<String, Object> params = command.params();
        String accountId = value(params, "accountId");
        String sourceDomain = text(request.sourceDomain());
        if (!A1_ACCOUNT_PROPOSAL_AUTHORITIES.containsKey(command.op())
                || accountId.isEmpty() || !accountId.equals(positiveIdentifier(accountId))
                || !accountId.equals(text(request.obj()))
                || !new AuditLockTarget("A", "account", accountId).equals(request.target())
                || (request.targets() != null && !request.targets().isEmpty())
                || !("A".equalsIgnoreCase(sourceDomain) || "A1".equalsIgnoreCase(sourceDomain))) {
            return ApiResult.fail(403, "A2_BUSINESS_CONTEXT_MISMATCH");
        }
        if (!delegated) {
            return ApiResult.ok(null);
        }
        String action = switch (command.op()) {
            case "a1_account_update_profile" -> "编辑账号资料";
            case "a1_account_change_role" -> "变更角色";
            case "a1_account_reset_2fa" -> "重置两步验证";
            default -> "启用/禁用账号";
        };
        String afterValue = switch (command.op()) {
            case "a1_account_update_profile" -> value(params, "username");
            case "a1_account_change_role" -> value(params, "role");
            case "a1_account_reset_2fa" -> "待重新绑定";
            default -> value(params, "status");
        };
        if (afterValue.length() > 128) {
            return ApiResult.fail(422, "A2_A1_PROPOSAL_VALUE_TOO_LONG");
        }
        return ApiResult.ok(descriptor(action, accountId, afterValue, false, "A1", "A", "account", accountId));
    }

    /** Canonical business objects for recovery fencing; never treats a collection route as an object. */
    List<AuditLockTarget> investigationTargets(AuditReplayCommand command) {
        var targets = delegatedTargets(command);
        if (targets != null) return targets;
        var descriptor = delegatedDescriptor(command);
        return descriptor == null || descriptor.target() == null ? List.of() : List.of(descriptor.target());
    }

    private DelegatedProposalDescriptor delegatedDescriptor(AuditReplayCommand command) {
        if (command == null || command.domain() == null || command.op() == null) {
            return null;
        }
        String domain = command.domain().trim().toUpperCase(Locale.ROOT);
        String operation = command.op().trim().toLowerCase(Locale.ROOT);
        Map<String, Object> params = command.params() == null ? Map.of() : command.params();
        if ("D".equals(domain) && "d_cregis_deposit_policy".equals(operation)) {
            var proposed = ffdd.opsconsole.finance.cregis.CregisDepositPolicy.parse(params);
            var current = depositPolicies.current();
            if (current.version() != proposed.version()) throw new ffdd.opsconsole.shared.exception.BizException(409,"CREGIS_DEPOSIT_POLICY_VERSION_CONFLICT");
            String networks = "BEP20、ERC20、TRC20";
            return new DelegatedProposalDescriptor("USDT " + networks + " 共同充值规则", "current",
                    networks + " 共用最低 " + current.minDepositUsdt() + "，手续费 " + current.feeUsdt() + "，确认数 " + current.confirmations(),
                    networks + " 共用最低 " + proposed.minDepositUsdt() + "，手续费 " + proposed.feeUsdt() + "，确认数 " + proposed.confirmations(),
                    "D1", "fund", true, new AuditLockTarget("D", "cregis_deposit_policy", "current"));
        }
        if ("C".equals(domain)) {
            return delegatedC2Descriptor(operation, params);
        }
        if ("K".equals(domain)) {
            return delegatedKDescriptor(operation, params);
        }
        if ("J".equals(domain)) {
            return delegatedJDescriptor(operation, params);
        }
        if ("E".equals(domain)) {
            return delegatedEDescriptor(operation, params);
        }
        if ("F".equals(domain)) {
            return delegatedFDescriptor(operation, params);
        }
        if ("H".equals(domain)) {
            return delegatedHDescriptor(operation, params);
        }
        if ("I".equals(domain)) {
            return delegatedIDescriptor(operation, params);
        }
        return null;
    }

    /**
     * I3 CAP is replayed by the content service with an expected-cap CAS.  The
     * browser may choose only the real tier and the next cap; all ticket copy
     * and the exact notification-cap lock are reconstructed here.
     */
    private DelegatedProposalDescriptor delegatedIDescriptor(String operation, Map<String, Object> params) {
        if (!"i3_cap_adjust".equals(operation)) {
            return null;
        }
        String tier = normalizeI3Tier(value(params, "tier"));
        String cap = normalizeI3Cap(value(params, "cap"));
        String expectedCap = value(params, "expectedCap");
        if (tier == null || cap == null
                || expectedCap.isBlank() || expectedCap.length() > 160) {
            return null;
        }
        return new DelegatedProposalDescriptor(
                "调整通知优先级 CAP · " + tier,
                tier,
                "以服务器执行时状态为准",
                cap,
                "I3",
                "param",
                false,
                new AuditLockTarget("I", "notification_cap", tier));
    }

    // Keep the A2 lock identity byte-for-byte aligned with
    // OpsNotificationCampaignService.updateCapRule: only known lowercase
    // tiers are executable and equivalent numeric CAP spellings collapse to
    // the same canonical "n 条" command.
    private String normalizeI3Tier(String raw) {
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return I3_CAP_TIERS.contains(normalized) ? normalized : null;
    }

    private String normalizeI3Cap(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.matches("^[0-9]+(?:\\s*条)?$")) {
            return null;
        }
        String digits = trimmed.replaceAll("\\D", "");
        try {
            int count = Integer.parseInt(digits);
            return count >= 1 && count <= 10000 ? count + " 条" : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * H8 结算会写入钱包、资金台账和 outbox。即使调用方已持有
     * growth_h8_settle，也只能把 PC 已展示的奖励快照和固定 batch 锁
     * 提交给 A2；实际快照是否仍有效由回放服务再次用数据库状态校验。
     */
    private DelegatedProposalDescriptor delegatedHDescriptor(String operation, Map<String, Object> params) {
        if ("h3_weekly_region_policy".equals(operation)) {
            if (weeklyRegionPolicies == null) throw new ffdd.opsconsole.shared.exception.BizException(503, "WEEKLY_REGION_POLICY_UNAVAILABLE");
            var before = weeklyRegionPolicies.read();
            var after = weeklyRegionPolicies.candidate(weeklyRegionPolicies.proposal(params), before);
            return new DelegatedProposalDescriptor("调整每周任务地区映射",
                    ffdd.opsconsole.growth.application.WeeklyRegionPolicyService.TARGET,
                    weeklyRegionPolicies.encode(before), weeklyRegionPolicies.encode(after), "H", "acct", true,
                    new AuditLockTarget("H", "config", ffdd.opsconsole.growth.application.WeeklyRegionPolicyService.TARGET));
        }
        if("promotion_reward_correction".equals(operation)) {
            if(!promotionCorrectionValid(params))return null;
            String id=value(params,"obligationId"),action=value(params,"action");
            return new DelegatedProposalDescriptor("CANCEL".equals(action)?"批准取消成交奖励":"批准追回成交奖励",id,
                "奖励版本 "+value(params,"expectedRevision"),"仅批准指定奖励及资产的处置", "H", "fund",false,
                new AuditLockTarget("H","promotion_reward",id));
        }
        if (!Set.of("h8_referral_settlement", "h8_referral_settlement_user").contains(operation)) {
            return null;
        }
        boolean targeted = "h8_referral_settlement_user".equals(operation);
        Long invitedUserId = targeted ? strictLong(params.get("invitedUserId"), 1, 9_007_199_254_740_991L) : null;
        Integer limit = targeted ? Integer.valueOf(1) : strictInteger(params.get("limit"), 1, 100);
        Long expectedVersion = strictLong(params.get("expectedH8Version"), 0, Long.MAX_VALUE);
        Integer expectedRhythmMonth = strictInteger(params.get("expectedRhythmMonth"), 1, 24);
        String snapshotHash = value(params, "rewardSnapshotHash");
        if ((targeted && invitedUserId == null) || limit == null
                || expectedVersion == null
                || expectedRhythmMonth == null
                || !snapshotHash.matches("(?i)^[0-9a-f]{64}$")) {
            return null;
        }
        return new DelegatedProposalDescriptor(
                targeted ? "执行指定新人邀请奖励结算" : "执行邀请奖励真实结算",
                targeted ? "新人 " + invitedUserId : "待结算邀请批次",
                "以服务器执行时状态为准",
                targeted ? "仅结算新人 " + invitedUserId + " 的邀请奖励" : "最多结算 " + limit + " 条",
                "H8",
                "fund",
                true,
                new AuditLockTarget("H", "referral_settlement_batch", "pending"));
    }

    private DelegatedProposalDescriptor delegatedFDescriptor(
            String operation, Map<String, Object> params) {
        if ("f_config_batch".equals(operation)) {
            List<DelegatedProposalDescriptor> items = fConfigBatchCommands(params).stream()
                    .map(item -> delegatedFDescriptor(item.op(), item.params())).toList();
            if (items.stream().anyMatch(java.util.Objects::isNull)) return null;
            String objectId = items.stream().map(DelegatedProposalDescriptor::objectId)
                    .collect(java.util.stream.Collectors.joining(","));
            List<String> sources = items.stream().map(DelegatedProposalDescriptor::sourceDomain).distinct().toList();
            return new DelegatedProposalDescriptor(
                    "网络参数整批原子调整 · " + items.size() + " 项", objectId,
                    items.stream().map(item -> item.objectId() + "=" + item.beforeValue())
                            .collect(java.util.stream.Collectors.joining(" / ")),
                    items.stream().map(item -> item.objectId() + "=" + item.afterValue())
                            .collect(java.util.stream.Collectors.joining(" / ")),
                    sources.size() == 1 ? sources.get(0) : "F", "fund",
                    items.stream().anyMatch(DelegatedProposalDescriptor::amplifies), null);
        }
        if ("f_ui_config".equals(operation) && ffdd.opsconsole.team.application.AmbassadorMaterialService.isProposal(new AuditReplayCommand("F",operation,params))) {
            var proposal=ambassadorMaterials.proposal(new AuditReplayCommand("F",operation,params));
            String id=String.valueOf(proposal.get("applicationId"));
            if (proposal.get("applicationDecision")==null) throw new ffdd.opsconsole.shared.exception.BizException(422,"AMBASSADOR_STATUS_INVALID");
            boolean approve="APPROVE".equals(proposal.get("applicationDecision"));
            if (approve && (proposal.get("expectedMaterialRevision")==null || !proposal.get("expectedMaterialRevision").equals(proposal.get("materialRevision"))))
                throw new ffdd.opsconsole.shared.exception.BizException(409,"MATERIAL_REVISION_STALE");
            String summary="类别 "+proposal.get("bucket")+"；申请 "+proposal.get("budgetUsdt")+" USDT；认可 "+proposal.get("recognizedBudgetUsdt")
                    +" USDT；材料版本 "+proposal.get("materialRevision")+"；"+proposal.get("materialState");
            return new DelegatedProposalDescriptor(approve?"批准区域大使申请":"驳回区域大使申请",id,summary,
                    approve?"仅开通所选类别额度；执行时重核材料和覆盖率":"驳回原申请，不开通额度","F4",approve?"fund":"param",approve,
                    new AuditLockTarget("F","ambassador_application",id));
        }
        if ("f_vrank_bootstrap".equals(operation)) {
            var request = ffdd.opsconsole.team.dto.VRankBootstrapRequest.from(params);
            try {
                return new DelegatedProposalDescriptor("首次配置 V0–V8", "current", "配置表必须完全为空",
                        new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(request),
                        "F1", "fund", true, new AuditLockTarget("F", "vrank_bootstrap", "current"));
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new ffdd.opsconsole.shared.exception.BizException(422, "VRANK_BOOTSTRAP_INVALID");
            }
        }
        if ("f_unilevel_bootstrap".equals(operation)) {
            var request = ffdd.opsconsole.team.dto.TeamCommissionConfigUpdateRequest.UnilevelBootstrap.from(params);
            var unilevelRows = OpsTeamService.unilevelBootstrapLayerRates(request,
                    !ffdd.opsconsole.team.application.PurchaseRankPolicy.active(configFacade));
            String unilevelAfter = unilevelRows.stream().map(row -> row.get("level")
                    + ": usdtPct=" + ((java.math.BigDecimal) row.get("usdtPct")).stripTrailingZeros().toPlainString()
                    + ", nexPerUsd=" + ((java.math.BigDecimal) row.get("nexReward")).stripTrailingZeros().toPlainString())
                    .collect(java.util.stream.Collectors.joining("; "));
            if (!teamCommissionRepository.allUnilevelRuleIds().isEmpty()) {
                throw new ffdd.opsconsole.shared.exception.BizException(409, "F2_UNILEVEL_RULES_ALREADY_CONFIGURED");
            }
            return new DelegatedProposalDescriptor(
                    "首次配置 L1–L7 团队购买奖励", "unilevel_bootstrap/current",
                    "无 UNILEVEL 规则", unilevelAfter,
                    "F2", "fund", true, new AuditLockTarget("F", "unilevel_rule", "bootstrap"));
        }
        if ("f_seven_layer_activation".equals(operation)) {
            var request=ffdd.opsconsole.team.dto.SevenLayerActivationRequest.from(params);
            var state=directPolicies.getObject().activationPreview(request);
            String label=switch(request.action()){case "ACTIVATE"->"启用";case "PAUSE"->"暂停";default->"恢复";};
            boolean amplifies=!"PAUSE".equals(request.action());
            return new DelegatedProposalDescriptor("七层结算"+label,"current",
                    "L1–L7 版本 "+request.expectedSevenLayerRevision()+"；政策版本 "+request.expectedPolicyVersion()+"；启用时间 "+state.get("cutoverAt")+"；暂停 "+state.get("sevenLayerPaused"),
                    "ACTIVATE".equals(request.action())?"批准时以服务器时间首次启用；旧来源不改、不回补历史":
                            "PAUSE".equals(request.action())?"仅暂停尚无冻结的 L1–L7 新来源；保留因暂停滞留的原来源；既有快照继续":
                                    "保持原启用时间，恢复新来源及因本次暂停滞留的原来源；不重复处理已完成来源",
                    "F2",amplifies?"fund":"param",amplifies,new AuditLockTarget("F","seven_layer_activation","current"));
        }
        if ("f_direct_referral_policy".equals(operation)) {
            var values = new LinkedHashMap<String,Object>(params);
            values.put("reason", "A2 policy proposal");
            var request = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .convertValue(values, ffdd.opsconsole.team.dto.DirectReferralPolicyRequest.class);
            ffdd.opsconsole.team.application.DirectReferralPolicyService.validate(request, java.time.Instant.now());
            var service = directPolicies.getObject();
            service.requireSchema(request.schemaVersion());
            if(Integer.valueOf(2).equals(request.schemaVersion())&&service.sevenLayerRevision()!=request.expectedSevenLayerRevision())throw new ffdd.opsconsole.shared.exception.BizException(409,"SEVEN_LAYER_REVISION_CONFLICT");
            var current = service.current();
            if (((Number)current.get("policyVersion")).longValue() != request.expectedVersion())
                throw new ffdd.opsconsole.shared.exception.BizException(409,"DIRECT_REFERRAL_VERSION_CONFLICT");
            boolean amplifies = (Integer.valueOf(2).equals(request.schemaVersion())?service.purchaseAmplifies(request.effectivePurchase(),Integer.valueOf(2).equals(current.get("policySchemaVersion"))?(ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule)current.get("purchase"):ffdd.opsconsole.team.domain.DirectReferralPolicy.DISABLED):request.purchase().amplifies((ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule)current.get("purchase")))
                    || request.deviceEarning().amplifies((ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule)current.get("deviceEarning"));
            if (amplifies) service.requirePayoutCoverage();
            boolean v2=Integer.valueOf(2).equals(request.schemaVersion());
            String purchaseBasis = service.purchaseBaseRateSummary();
            var beforePurchase=Integer.valueOf(2).equals(current.get("policySchemaVersion"))?(ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule)current.get("purchase"):ffdd.opsconsole.team.domain.DirectReferralPolicy.DISABLED;
            String beforeSummary=v2?"L1–L7 版本 "+request.expectedSevenLayerRevision()+"；"+purchaseBasis+"；统一冷却 "+service.sevenLayerReference().get("coolingDays")+" 天；"+(beforePurchase.enabled()?"购买拆分 USDT "+beforePurchase.usdtSharePct()+"%":"购买未拆分，全额USDT加旧UVT系数 "+service.sevenLayerReference().get("legacyNexPerUsd"))+"；设备 "+directRuleSummary((ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule)current.get("deviceEarning")):
                    directPolicySummary(((Number) current.get("policyVersion")).longValue(),
                            (ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule) current.get("purchase"),
                            (ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule) current.get("deviceEarning"));
            String afterSummary=v2?"L1–L7 版本 "+request.expectedSevenLayerRevision()+"；"+purchaseBasis+"；统一冷却不变；"+(request.purchaseSplit().enabled()?"购买拆分 USDT "+request.purchaseSplit().usdtSharePct()+"%，拆分UVT替代旧额外UVT":"购买拆分关闭，恢复全额USDT和旧UVT系数 "+service.sevenLayerReference().get("legacyNexPerUsd"))+"；设备 "+directRuleSummary(request.deviceEarning()):directPolicySummary(request.expectedVersion()+1,request.effectivePurchase(),request.deviceEarning());
            return new DelegatedProposalDescriptor("好友奖励双币政策", "current",beforeSummary,afterSummary,
                    "F2", amplifies?"fund":"param", amplifies,
                    new AuditLockTarget("F","direct_referral_policy","current"));
        }
        if ("f5_commission_reverse".equals(operation)) {
            String commissionId = value(params, "commissionId");
            String refundRef = value(params, "refundRef");
            if (!commissionId.matches("^CM-[1-9]\\d*$") || refundRef.isBlank() || refundRef.length() > 160) return null;
            return new DelegatedProposalDescriptor(
                    "撤销奖励记录 " + commissionId, commissionId, "以服务器执行时状态为准", "REVERSED",
                    "F5", "fund", false, new AuditLockTarget("F", "commission_event", commissionId));
        }
        if ("f5_commission_reissue".equals(operation)) {
            List<String> ids = canonicalF5CommissionIds(params.get("commissionIds"));
            if (ids.isEmpty()) return null;
            return new DelegatedProposalDescriptor(
                    "批量补发奖励 · " + ids.size() + " 笔", String.join(",", ids),
                    "以服务器执行时状态为准", "重新进入冷却计提", "F5", "fund", true, null);
        }
        if ("f5_commission_suspension".equals(operation)) {
            String userId = positiveIdentifier(params.get("userId"));
            List<String> kinds = canonicalF5Kinds(params.get("kinds"));
            Object rawSuspended = params.get("suspended");
            if (userId.isBlank() || kinds.isEmpty() || !(rawSuspended instanceof Boolean suspended)) return null;
            String targetId = userId + ":" + String.join(",", kinds);
            return new DelegatedProposalDescriptor(
                    (suspended ? "暂停" : "恢复") + "用户奖励 " + userId, targetId,
                    "以服务器执行时状态为准", suspended ? "SUSPENDED" : "ACTIVE",
                    "F5", "acct", false, new AuditLockTarget("F", "commission_user_kind", targetId));
        }
        if ("f_commission_status".equals(operation)) {
            String key = value(params, "key");
            String state = OpsTeamService.canonicalCommissionState(value(params, "value")).toLowerCase(Locale.ROOT);
            Long expectedVersion = strictLong(params.get("expectedVersion"), 0, Long.MAX_VALUE);
            String prefix = "F.commission.";
            String suffix = ".status";
            if (!key.startsWith(prefix) || !key.endsWith(suffix)
                    || expectedVersion == null
                    || !Set.of("frozen", "unlocked", "cooling", "rejected", "settled", "paid").contains(state)) {
                return null;
            }
            String eventId = key.substring(prefix.length(), key.length() - suffix.length());
            if (!eventId.matches("^CM-[1-9]\\d*$")) {
                return null;
            }
            boolean amplifies = Set.of("unlocked", "settled", "paid").contains(state);
            String action = switch (state) {
                case "frozen" -> "冻结奖励记录 " + eventId;
                case "unlocked" -> "提前解锁奖励记录 " + eventId;
                case "rejected" -> "驳回奖励记录 " + eventId;
                case "settled" -> "结算奖励记录 " + eventId;
                case "paid" -> "发放奖励记录 " + eventId;
                default -> "解冻奖励记录 " + eventId;
            };
            return new DelegatedProposalDescriptor(
                    action,
                    key,
                    "以服务器执行时状态与版本为准",
                    state,
                    "F5",
                    amplifies ? "fund" : "param",
                    amplifies,
                    new AuditLockTarget("F", "commission_event", eventId));
        }
        if (!Set.of("f_config", "f_ui_config", "f_unilevel_rule").contains(operation)) {
            return null;
        }
        String key = value(params, "key");
        String nextValue = value(params, "value");
        if (key.isBlank() || nextValue.isBlank() || fConfigAuthority(operation, params) == null) {
            return null;
        }
        String targetType = switch (operation) {
            case "f_config" -> "team_config";
            case "f_unilevel_rule" -> "unilevel_rule";
            default -> "ui_config";
        };
        String targetId = "f_unilevel_rule".equals(operation)
                ? fUnilevelTargetId(key)
                : key;
        if (targetId.isBlank()) {
            return null;
        }
        boolean boundBinaryControl = "f_ui_config".equals(operation) && OpsTeamService.isBinaryPayoutControlKey(key)
                && params.get("expectedValue") instanceof String;
        String beforeValue = boundBinaryControl ? (String) params.get("expectedValue")
                : OpsTeamService.proposalCurrentValue(configFacade, teamCommissionRepository, operation, key);
        boolean amplifies = boundBinaryControl ? OpsTeamService.binaryPayoutControlAmplifies(key, beforeValue, nextValue)
                : "f_config".equals(operation)
                    || OpsTeamService.uiConfigAmplifies(configFacade, teamCommissionRepository, key, nextValue);
        return new DelegatedProposalDescriptor(
                "F 域配置调整 · " + key,
                key,
                beforeValue,
                nextValue,
                fSourceDomain(operation, key),
                amplifies ? "fund" : "param",
                amplifies,
                new AuditLockTarget("F", targetType, targetId));
    }

    private DelegatedProposalDescriptor delegatedJDescriptor(
            String operation, Map<String, Object> params) {
        String code = value(params, "code").toUpperCase(Locale.ROOT);
        if (!"j4_playbook_execute".equals(operation)
                || !code.matches("^SOP-[A-Z0-9-]{1,64}$")) {
            return null;
        }
        return new DelegatedProposalDescriptor(
                "执行应急剧本 · " + code,
                code,
                "演练就绪",
                "批准后逐步执行",
                "J4",
                "sos",
                false,
                new AuditLockTarget("J", "playbook", code));
    }

    private DelegatedProposalDescriptor delegatedEDescriptor(String operation, Map<String, Object> params) {
        String deviceId = positiveIdentifier(params.get("deviceId"));
        return switch (operation) {
            case "e1_sku_create", "e1_sku_update" -> {
                var review=devices.skuProposalReview(new AuditReplayCommand("E",operation,params));
                String verb = "e1_sku_create".equals(operation) ? "新增商品" : "编辑商品";
                // nx_product.name is VARCHAR(128); the 7-character prefix still fits action VARCHAR(160).
                String name = org.springframework.util.StringUtils.hasText(review.after().name())
                        ? review.after().name().trim() : review.skuId();
                var target = review.createRequestId() == null ? new AuditLockTarget("E", "device_sku", review.skuId())
                        : skuCreateTarget(review.createRequestId());
                String object = review.createRequestId() == null ? review.skuId() : name;
                yield new DelegatedProposalDescriptor(verb + " · " + name, object, "以服务器型号快照为准", "批准后新任务生效", "E1",
                        review.amplifies() ? "fund" : "param", review.amplifies(), target);
            }
            case "e1_sku_status", "e1_sku_delete" -> e1SkuLifecycleDescriptor(operation, params);
            case "e1_phone_task_policy" -> {
                var review = devices.phoneClassReview(new AuditReplayCommand("E", operation, params));
                yield new DelegatedProposalDescriptor("发布手机可跑任务", "phone",
                        review.before().isEmpty() ? "未配置" : review.before(), review.after(), "E1", "param", false,
                        new AuditLockTarget("E", "device_sku", "phone"));
            }
            case "e1_legacy_unknown_zero_credit_cancel" -> legacyUnknownDescriptor(params);
            case "e3_config" -> e3ConfigDescriptor(params);
            case "e3_config_batch" -> e3ConfigBatchDescriptor(params);
            case E5_RESTORE_OPERATION -> e5RestoreDescriptor(params);
            case "e5_device_force_activate" -> deviceDescriptor(
                    "强制激活设备", deviceId, "e5_device_force_activate");
            case "e5_device_unbind" -> deviceDescriptor(
                    "解绑设备资产", deviceId, "e5_device_unbind");
            case "e6_compute_config" -> computeConfigDescriptor(params);
            case "e6_phone_calibration" -> phoneCalibrationDescriptor(params);
            case "e6_compute_config_batch" -> computeConfigBatchDescriptor(params);
            default -> null;
        };
    }

    private DelegatedProposalDescriptor e1SkuLifecycleDescriptor(String operation, Map<String, Object> params) {
        var review = devices.skuLifecycleReview(new AuditReplayCommand("E", operation, params));
        var before = review.before();
        String name = org.springframework.util.StringUtils.hasText(before.name()) ? before.name().trim() : before.skuId();
        String verb = switch (review.status()) {
            case "on" -> "上架";
            case "off" -> "下架";
            case "deleted" -> "删除商品";
            default -> "设为待上架";
        };
        return new DelegatedProposalDescriptor(verb + " · " + name, before.skuId(), e1SkuStatusLabel(before.status()),
                e1SkuStatusLabel(review.status()), "E1", "deleted".equals(review.status()) ? "sos" : "param", false,
                new AuditLockTarget("E", "device_sku", before.skuId()));
    }

    private static String e1SkuStatusLabel(String status) {
        return switch (status) {
            case "on" -> "在售";
            case "off" -> "下架";
            case "deleted" -> "已移除";
            default -> "待上架";
        };
    }

    private DelegatedProposalDescriptor phoneCalibrationDescriptor(Map<String, Object> params) {
        var proposal = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(params,
                ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService.Proposal.class);
        var direction = new ffdd.opsconsole.onboarding.application.PhoneCalibrationConfigService(configFacade,
                java.time.Clock.systemUTC()).direction(proposal, calibrationMapper.activeTiers());
        return new DelegatedProposalDescriptor(
                "发布手机校准规则", "phone-calibration", "以服务器执行时版本为准",
                "规则匹配后自动校准；不逐人审批", "E6", "param", direction.amplifies(),
                new AuditLockTarget("E", "phone_calibration_policy", "phone-calibration"));
    }

    private DelegatedProposalDescriptor legacyUnknownDescriptor(Map<String,Object> params) {
        var command=ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService.command(params);
        var c=ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.require(command.deviceId());
        String proofSha=ffdd.opsconsole.device.application.LegacyUnknownZeroCreditCases.sha(command.proof().observation());
        return new DelegatedProposalDescriptor("结束未确认任务（不计收益）",String.valueOf(c.deviceId()),
                c.taskNo()+" / "+c.caseId()+" / 未确认 COMPLETE generation 1",
                "CANCELLED / ZERO CREDIT / proof "+proofSha+" / epoch "+ffdd.opsconsole.device.application.LegacyUnknownZeroCreditService.proofEpoch(command),
                "E5","acct",false,new AuditLockTarget("E","legacy_unknown",c.taskNo()));
    }

    static boolean isE3Config(AuditReplayCommand command) {
        if (command == null || command.domain() == null || !"E".equalsIgnoreCase(command.domain().trim())) {
            return false;
        }
        String op = command.op() == null ? "" : command.op().trim();
        return "e3_config".equalsIgnoreCase(op) || "e3_config_batch".equalsIgnoreCase(op);
    }

    private TreeMap<String, Object> canonicalE3BatchValues(Map<String, Object> params) {
        Object raw = params == null ? null : params.get("values");
        if (!(raw instanceof Map<?, ?> input) || input.isEmpty()) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "E3_CONFIG_VALUES_REQUIRED");
        }
        TreeMap<String, Object> values = new TreeMap<>();
        for (Map.Entry<?, ?> entry : input.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !E3_CONFIG_TARGET_IDS.containsKey(key)) {
                throw new ffdd.opsconsole.shared.exception.BizException(403, "A2_BUSINESS_CONTEXT_UNMAPPED");
            }
            values.put(key, entry.getValue());
        }
        return values;
    }

    private DelegatedProposalDescriptor e3ConfigBatchDescriptor(Map<String, Object> params) {
        TreeMap<String, Object> values = canonicalE3BatchValues(params);
        var review = devices.reviewE3ConfigBatch(values);
        return new DelegatedProposalDescriptor(
                "批量更新升级置换设置", String.join(",", values.keySet()),
                review.beforeValue(),
                values.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                        .collect(java.util.stream.Collectors.joining(" / ")),
                "E3", "param", review.amplifies(), null);
    }

    private DelegatedProposalDescriptor e3ConfigDescriptor(Map<String, Object> params) {
        String key = value(params, "key");
        String targetId = E3_CONFIG_TARGET_IDS.get(key);
        String nextValue = value(params, "value");
        if (targetId == null || nextValue.isBlank()) {
            return null;
        }
        var review = devices.reviewE3Config(key, nextValue);
        return new DelegatedProposalDescriptor(
                "更新 E3 生命周期配置 · " + key,
                key,
                review.beforeValue(),
                nextValue,
                "E3",
                "param",
                review.amplifies(),
                new AuditLockTarget("E", "device_e3_config", targetId));
    }

    private DelegatedProposalDescriptor computeConfigDescriptor(Map<String, Object> params) {
        String paramKey = value(params, "paramKey");
        if (paramKey.startsWith("E.compute.phoneBinding.")) {
            return phonePolicyDescriptor(params, java.util.Collections.singletonMap(paramKey, params.get("value")), true);
        }
        String nextValue = value(params, "value");
        if (!ComputeConfigRegistry.isFlagParamKey(paramKey)
                || !Set.of("on", "off").contains(nextValue)) {
            return null;
        }
        return new DelegatedProposalDescriptor(
                ("on".equals(nextValue) ? "开启" : "关闭")
                        + (ComputeConfigRegistry.phoneBindingKey("allowReplacement").equals(paramKey) ? "手机换绑" : "电脑共享算力入口"),
                paramKey,
                "以服务器执行时状态为准",
                nextValue,
                "E6",
                "param",
                false,
                new AuditLockTarget("E", "e6_compute_config", paramKey));
    }

    private DelegatedProposalDescriptor computeConfigBatchDescriptor(Map<String, Object> params) {
        TreeMap<String, Object> values = canonicalComputeBatchValues(params);
        if (values == null) {
            return null;
        }
        if (values.keySet().stream().anyMatch(key -> key.startsWith("E.compute.phoneBinding."))) {
            return phonePolicyDescriptor(params, values, false);
        }
        String objectId = String.join(",", values.keySet());
        return new DelegatedProposalDescriptor(
                "批量更新算力配置参数 · " + values.size() + " 项",
                objectId,
                "以服务器执行时状态为准",
                values.size() + " 项配置待执行",
                "E6",
                "param",
                false,
                null);
    }

    /** Persist a reviewable snapshot of the actual command, never the maker's display text. */
    private DelegatedProposalDescriptor phonePolicyDescriptor(Map<String, Object> params, Map<String, Object> values, boolean single) {
        String prefix = "E.compute.phoneBinding.";
        Set<String> keys = Set.of(prefix + "allowReplacement", prefix + "minReplacementIntervalDays",
                prefix + "replacementWindowDays", prefix + "maxReplacementsInWindow");
        if ((single ? values.size() != 1 || !keys.containsAll(values.keySet()) : !keys.equals(values.keySet()))
                || values.values().stream().anyMatch(value -> !(value instanceof String))) {
            throw new PhoneReplacementException(422, "INVALID_POLICY", Map.of("policy", "请提交完整合法的手机策略参数"));
        }
        Object rawVersion = params.get("expectedPolicyVersion");
        long expected;
        try {
            if (!(rawVersion instanceof Byte || rawVersion instanceof Short || rawVersion instanceof Integer
                    || rawVersion instanceof Long || rawVersion instanceof java.math.BigInteger)) throw new ArithmeticException();
            expected = new java.math.BigInteger(rawVersion.toString()).longValueExact();
            if (expected < 1 || expected >= 9_007_199_254_740_991L) throw new ArithmeticException();
        } catch (ArithmeticException invalid) {
            throw new PhoneReplacementException(422, "INVALID_POLICY", Map.of("policyVersion", "请提供可发布的整数策略版本"));
        }
        if (phoneReplacement == null) throw new PhoneReplacementException(503, "PHONE_REPLACEMENT_POLICY_UNAVAILABLE");
        Policy before = phoneReplacement.currentPolicy();
        if (before == null || before.policyVersion() == null || single && !before.available())
            throw new PhoneReplacementException(503, "PHONE_REPLACEMENT_POLICY_UNAVAILABLE");
        if (before.policyVersion() != expected) throw new PhoneReplacementException(409, "POLICY_VERSION_CHANGED");
        Map<String, Object> merged = new LinkedHashMap<>();
        if (before.available()) {
            merged.put(prefix + "allowReplacement", Boolean.TRUE.equals(before.allowReplacement()) ? "on" : "off");
            merged.put(prefix + "minReplacementIntervalDays", String.valueOf(before.minReplacementIntervalDays()));
            merged.put(prefix + "replacementWindowDays", String.valueOf(before.replacementWindowDays()));
            merged.put(prefix + "maxReplacementsInWindow", String.valueOf(before.maxReplacementsInWindow()));
        }
        merged.putAll(values);
        Policy after;
        try {
            String flag = (String) merged.get(prefix + "allowReplacement");
            if (!Set.of("on", "off").contains(flag)) throw new IllegalArgumentException();
            after = new Policy(true, "on".equals(flag), phonePolicyInteger(merged, prefix + "minReplacementIntervalDays"),
                    Math.toIntExact(phonePolicyInteger(merged, prefix + "replacementWindowDays")),
                    Math.toIntExact(phonePolicyInteger(merged, prefix + "maxReplacementsInWindow")), expected + 1);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new PhoneReplacementException(422, "INVALID_POLICY", Map.of("policy", "手机策略值必须为开关或非负整数字符串"));
        }
        Map<String, String> errors = phoneReplacement.validatePolicy(after, System.currentTimeMillis());
        if (!errors.isEmpty()) throw new PhoneReplacementException(422, "INVALID_POLICY", errors);
        String objectId = String.join(",", new java.util.TreeSet<>(values.keySet()));
        return new DelegatedProposalDescriptor("发布手机换机策略", objectId,
                "策略版本 " + expected + "；" + phonePolicySummary(before),
                "预期版本 " + expected + "；" + phonePolicySummary(after), "E6", "param", false,
                single ? new AuditLockTarget("E", "e6_compute_config", objectId) : null);
    }

    private static long phonePolicyInteger(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof String text) || !text.matches("[0-9]{1,16}")) throw new IllegalArgumentException();
        return Long.parseLong(text);
    }

    private static String phonePolicySummary(Policy policy) {
        return "允许换机：" + (policy.allowReplacement() == null ? "未配置" : policy.allowReplacement() ? "是" : "否")
                + "；最短间隔：" + (policy.minReplacementIntervalDays() == null ? "未配置" : policy.minReplacementIntervalDays()) + "天"
                + "；滚动窗口：" + (policy.replacementWindowDays() == null ? "未配置" : policy.replacementWindowDays()) + "天"
                + "；窗口上限：" + (policy.maxReplacementsInWindow() == null ? "未配置" : policy.maxReplacementsInWindow()) + "次";
    }

    private List<AuditLockTarget> delegatedTargets(AuditReplayCommand command) {
        if (command != null && "E".equalsIgnoreCase(text(command.domain()))
                && "e3_config_batch".equalsIgnoreCase(text(command.op()))) {
            return canonicalE3BatchValues(command.params()).keySet().stream()
                    .map(key -> new AuditLockTarget("E", "device_e3_config", E3_CONFIG_TARGET_IDS.get(key)))
                    .toList();
        }
        if (command != null && "F".equalsIgnoreCase(text(command.domain()))
                && "f_config_batch".equalsIgnoreCase(text(command.op()))) {
            return fConfigBatchCommands(command.params()).stream()
                    .map(item -> delegatedFDescriptor(item.op(), item.params()).target()).toList();
        }
        if (command != null && "F".equalsIgnoreCase(text(command.domain()))
                && "f5_commission_reissue".equalsIgnoreCase(text(command.op()))) {
            return canonicalF5CommissionIds(command.params() == null ? null : command.params().get("commissionIds"))
                    .stream().map(id -> new AuditLockTarget("F", "commission_event", id)).toList();
        }
        if (command == null
                || !"E".equalsIgnoreCase(text(command.domain()))
                || !"e6_compute_config_batch".equalsIgnoreCase(text(command.op()))) {
            return null;
        }
        TreeMap<String, Object> values = canonicalComputeBatchValues(command.params());
        if (values == null) {
            return List.of();
        }
        return values.keySet().stream()
                .map(key -> new AuditLockTarget("E", "e6_compute_config", key))
                .toList();
    }

    private List<String> canonicalF5CommissionIds(Object raw) {
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 100) return List.of();
        List<String> ids = values.stream().map(this::text).toList();
        List<String> canonical = ids.stream().sorted().distinct().toList();
        return ids.equals(canonical) && canonical.stream().allMatch(id -> id.matches("^CM-[1-9]\\d*$")) ? canonical : List.of();
    }

    private List<String> canonicalF5Kinds(Object raw) {
        if (!(raw instanceof List<?> values) || values.isEmpty()
                || values.size() > F5CommissionService.SUSPENDABLE_KINDS.size()) return List.of();
        List<String> kinds = values.stream().map(this::text).map(value -> value.toLowerCase(Locale.ROOT)).toList();
        List<String> canonical = kinds.stream().sorted().distinct().toList();
        return kinds.equals(canonical) && F5CommissionService.SUSPENDABLE_KINDS.containsAll(canonical)
                ? canonical : List.of();
    }

    private TreeMap<String, Object> canonicalComputeBatchValues(Map<String, Object> params) {
        Object raw = params == null ? null : params.get("values");
        if (!(raw instanceof Map<?, ?> input) || input.isEmpty()) {
            return null;
        }
        TreeMap<String, Object> values = new TreeMap<>();
        for (Map.Entry<?, ?> entry : input.entrySet()) {
            if (!(entry.getKey() instanceof String rawKey)) {
                return null;
            }
            String key = rawKey.trim();
            if (!key.equals(rawKey)
                    || !ComputeConfigRegistry.isComputeParamKey(key)
                    || values.putIfAbsent(key, entry.getValue()) != null) {
                return null;
            }
        }
        return values;
    }

    private DelegatedProposalDescriptor deviceDescriptor(
            String action, String deviceId, String operation) {
        if (deviceId == null || deviceId.isBlank()) {
            return null;
        }
        var snapshot = devices.e5ProposalSnapshot(operation, Long.valueOf(deviceId));
        return new DelegatedProposalDescriptor(
                action + " · " + deviceId,
                deviceId,
                snapshot.beforeStatus(),
                snapshot.afterStatus(),
                "E5",
                "sos",
                false,
                new AuditLockTarget("E", "device", deviceId));
    }

    private DelegatedProposalDescriptor e5RestoreDescriptor(Map<String, Object> params) {
        String deviceId = positiveIdentifier(params.get("deviceId"));
        if (deviceId.isEmpty()) return null;
        String serial = value(params, "restoreSerialNumber");
        return new DelegatedProposalDescriptor("撤销回收 · " + (serial.isBlank() ? deviceId : serial), deviceId,
                value(params, "restoreBeforeDisplay"), value(params, "restoreExpectedAfterDisplay"), "E5", "fund", true,
                new AuditLockTarget("E", "device", deviceId));
    }

    private DelegatedProposalDescriptor delegatedC2Descriptor(String operation, Map<String, Object> params) {
        return switch (operation) {
            case "c2_account_freeze" -> userStatusDescriptor(params, "冻结账户", "FROZEN", false);
            case "c2_account_unfreeze" -> userStatusDescriptor(params, "恢复账户", "ACTIVE", true);
            case "c2_session_revoke_all" -> userDescriptor(params, "强制登出", "0 个活跃会话", false, "user");
            case "c2_impersonate_start" -> {
                Integer ttlMinutes = impersonationTtlMinutes(params.get("ttlMinutes"));
                yield ttlMinutes == null ? null : userDescriptor(
                        params, "用户数据只读视图", "只读会话 · " + ttlMinutes + " 分钟", false, "user");
            }
            case "c2_blocklist_upsert" -> {
                String kind = value(params, "kind").toUpperCase(Locale.ROOT);
                String expiryLabel = accountListExpiryLabel(params.get("expiresAt"));
                if (!Set.of("ALLOW", "BLOCK").contains(kind) || expiryLabel.isBlank()) {
                    yield null;
                }
                yield userDescriptor(params, "ALLOW".equals(kind) ? "加入信任名单" : "加入禁入名单",
                        ("ALLOW".equals(kind) ? "信任" : "禁入") + " · " + expiryLabel,
                        false, "accountlist");
            }
            case "c2_blocklist_remove" -> userDescriptor(
                    params, "移出账户名单", "REMOVED", false, "accountlist");
            case "c2_impersonate_terminate" -> {
                String sessionNo = value(params, "sessionNo");
                yield descriptor("终止模拟会话", sessionNo, "TERMINATED", false,
                        "C2", "C", "impersonation", sessionNo);
            }
            default -> null;
        };
    }

    private DelegatedProposalDescriptor delegatedKDescriptor(String operation, Map<String, Object> params) {
        String clusterId = value(params, "clusterId");
        String rowId = value(params, "rowId");
        return switch (operation) {
            case "k1_cluster_freeze" -> descriptor("批量冻结关联账户", clusterId, "frozen", false,
                    "K1", "K", "cluster", clusterId);
            case "k1_cluster_release" -> descriptor("解除误判", clusterId, "released", true,
                    "K1", "K", "cluster", clusterId);
            case "k1_cluster_cleared" -> descriptor("判定为正常", clusterId, "cleared", true,
                    "K1", "K", "cluster", clusterId);
            case "k1_cluster_flag" -> descriptor("标记可疑账户簇", clusterId, "flagged", false,
                    "K1", "K", "cluster", clusterId);
            case "k2_row_flag" -> descriptor("标记套利账户", rowId, "已标记套利", false,
                    "K2", "K", "arbitrage_row", rowId);
            case "k2_row_blockgift" -> descriptor("拦截新人礼", rowId, "新人礼已拦截", false,
                    "K2", "K", "arbitrage_row", rowId);
            case "k2_row_boardflag" -> descriptor("标记刷榜账户", rowId, "已标记刷榜", false,
                    "K2", "K", "arbitrage_row", rowId);
            case "k2_row_freeze" -> descriptor("联动 K1 批量冻结", rowId, "已联动 K1 冻结", false,
                    "K2", "K", "arbitrage_row", rowId);
            default -> null;
        };
    }

    private DelegatedProposalDescriptor userDescriptor(
            Map<String, Object> params, String action, String afterValue, boolean amplifies, String targetType) {
        String userId = positiveIdentifier(params.get("userId"));
        return descriptor(action, userId, afterValue, amplifies, "C2", "C", targetType, userId);
    }

    private DelegatedProposalDescriptor userStatusDescriptor(
            Map<String, Object> params, String action, String expectedStatus, boolean amplifies) {
        if (!expectedStatus.equalsIgnoreCase(value(params, "status"))) {
            return null;
        }
        return userDescriptor(params, action, expectedStatus, amplifies, "user");
    }

    private DelegatedProposalDescriptor descriptor(
            String action, String objectId, String afterValue, boolean amplifies,
            String sourceDomain, String targetDomain, String targetType, String targetId) {
        if (objectId == null || objectId.isBlank() || targetId == null || targetId.isBlank()) {
            return null;
        }
        return new DelegatedProposalDescriptor(
                action + " · " + objectId,
                objectId,
                "以服务器执行时状态为准",
                afterValue,
                sourceDomain,
                "acct",
                amplifies,
                new AuditLockTarget(targetDomain, targetType, targetId));
    }

    private boolean promotionCorrectionValid(Map<String,Object> p) {
        return p!=null&&p.keySet().equals(Set.of("obligationId","expectedRevision","snapshotHash","action","asset"))
            &&value(p,"obligationId").matches("^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$")
            &&strictLong(p.get("expectedRevision"),1,Long.MAX_VALUE)!=null
            &&value(p,"snapshotHash").matches("^[0-9a-f]{64}$")
            &&Set.of("CANCEL","REVERSE").contains(value(p,"action"))
            &&Set.of("DEVICE","USDT","UVT").contains(value(p,"asset"));
    }

    private static String positiveIdentifier(Object value) {
        String identifier = value == null ? "" : String.valueOf(value).trim();
        try {
            long parsed = Long.parseLong(identifier);
            return parsed > 0 ? Long.toString(parsed) : "";
        } catch (NumberFormatException ex) {
            return "";
        }
    }

    private Integer strictInteger(Object value, int min, int max) {
        Long parsed = strictLong(value, min, max);
        return parsed == null ? null : parsed.intValue();
    }

    private Long strictLong(Object value, long min, long max) {
        String raw = text(value);
        if (!raw.matches("(?:0|[1-9]\\d*)")) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw);
            return parsed >= min && parsed <= max ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Integer impersonationTtlMinutes(Object value) {
        String raw = value == null ? "" : String.valueOf(value).trim();
        if (raw.isBlank()) {
            return 15;
        }
        try {
            int parsed = Integer.parseInt(raw);
            return parsed >= 5 && parsed <= 30 ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String accountListExpiryLabel(Object value) {
        String raw = value == null ? "" : String.valueOf(value).trim();
        if (raw.isBlank() || Set.of("LONG_TERM", "PERMANENT", "长期").contains(raw.toUpperCase(Locale.ROOT))) {
            return "长期";
        }
        try {
            LocalDateTime expiresAt;
            if (raw.matches("\\d{4}-\\d{2}-\\d{2}")) {
                expiresAt = LocalDate.parse(raw).atTime(23, 59, 59);
            } else {
                expiresAt = LocalDateTime.parse(raw);
            }
            return expiresAt.isAfter(LocalDateTime.now())
                    ? "有效期至 " + expiresAt.toString().replace('T', ' ')
                    : "";
        } catch (DateTimeParseException ex) {
            return "";
        }
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private String requiredAuthority(AuditReplayCommand command, String operation) {
        String domain = command.domain() == null ? "" : command.domain().trim().toUpperCase(Locale.ROOT);
        return switch (domain) {
            case "A" -> switch (operation) {
                case "a6_role_status_update", "a6_role_disable", "a6_role_delete" -> "platform_a6_write";
                case "a6_role_grants_update" -> "platform_a6_role_grants_update";
                default -> A1_ACCOUNT_PROPOSAL_AUTHORITIES.get(operation);
            };
            case "D" -> switch (operation) {
                case "d_cregis_deposit_policy" -> "finance_d1_channel_manage";
                default -> null;
            };
            case "C" -> switch (operation) {
                case "c2_account_freeze" -> "user_c2_account_freeze";
                case "c2_account_unfreeze" -> "user_c2_account_unfreeze";
                case "c2_session_revoke_all" -> "user_c2_session_revoke_all";
                case "c2_impersonate_terminate" -> "user_c2_impersonate_terminate";
                case "c2_impersonate_start" -> "user_c2_impersonate_start";
                case "c2_blocklist_upsert" -> "user_c2_blocklist_add";
                case "c2_blocklist_remove" -> "user_c2_blocklist_add";
                case "c3_adjust_create" -> "user_c3_adjust_create";
                case "c3_adjust_approve", "c3_adjust_reject" -> "user_c3_adjust_approve";
                case "c5_2fa_disable" -> "user_c5_2fa_disable";
                case "c5_password_reset" -> "user_c5_password_reset";
                case "c5_user_unlock" -> c5UnlockAuthority(command.params());
                case "c5_session_revoke_one" -> "user_c5_session_revoke_one";
                default -> null;
            };
            case "K" -> switch (operation) {
                case "k1_cluster_freeze" -> "risk_k1_cluster_freeze";
                case "k1_cluster_release" -> "risk_k1_cluster_release";
                case "k1_cluster_cleared" -> "risk_k1_cluster_cleared";
                case "k1_cluster_flag" -> "risk_k1_cluster_flag";
                case "k2_row_flag" -> "risk_k2_row_flag";
                case "k2_row_freeze" -> "risk_k2_row_freeze";
                case "k2_row_blockgift" -> "risk_k2_row_blockgift";
                case "k2_row_boardflag" -> "risk_k2_row_boardflag";
                default -> null;
            };
            case "J" -> switch (operation) {
                case OpsKillSwitchService.RESTORE_OPERATION -> OpsKillSwitchService.RESTORE_AUTHORITY;
                case "j4_playbook_execute" -> "emergency_j4_playbook_execute";
                case "j4_playbook_rollback" -> "emergency_j4_playbook_execute";
                case "j2_country_manage" -> "emergency_j2_write";
                case "j2_emergency_block" -> "emergency_j2_emergency_block";
                default -> null;
            };
            case "H" -> switch (operation) {
                case H7VoucherDisposition.DELETE, H7VoucherDisposition.REVOKE_AVAILABLE -> H7VoucherDisposition.AUTHORITY;
                case "h3_weekly_region_policy" -> "growth_h3_write";
                case "promotion_reward_correction" -> "CANCEL".equals(value(command.params(),"action"))
                        ?"growth_promotion_reward_cancel":"growth_promotion_reward_reverse";
                case "h1_phase_dial" -> "growth_h1_write";
                case "h1_phase_control" -> "growth_h1_control_pin_write";
                case "h1_phase_override" -> "growth_h1_override_revoke";
                case "h2_trial_cancel" -> "growth_h2_session_cancel";
                case "h2_trial_charge" -> "growth_h2_session_charge";
                case "h5_checkin_rule" -> "growth_h5_rule_write";
                case "h8_referral_settlement", "h8_referral_settlement_user" -> "growth_h8_settle";
                default -> null;
            };
            case "I" -> switch (operation) {
                case "i3_cap_adjust" -> "content_i3_cap_adjust";
                case "i4_trust_section_manage" -> sectionAuthority(command.params());
                case "i4_disclosure_publish", "i5_disclosure_publish",
                        "i5_matrix_configure", "i5_matrix_archive",
                        "i5_jurisdiction_status", "i5_jurisdiction_delete" -> "content_i5_disclosure_publish";
                case "i4_gate_adjust", "i5_gate_adjust" -> "content_i5_gate_adjust";
                default -> null;
            };
            case "E" -> switch (operation) {
                case HostingCenterService.OPERATION, CatalogProductSeriesService.OPERATION, "e1_sku_create", "e1_sku_update", "e1_sku_status", "e1_sku_delete", "e1_phone_task_policy" -> E1_WRITE_AUTHORITY;
                case "e2_task_create", "e2_task_update", "e2_task_price", "e2_task_status", "e2_task_delete" -> "device_e2_write";
                case E5_RESTORE_OPERATION, "e1_legacy_unknown_zero_credit_cancel" -> E5_RESTORE_AUTHORITY;
                case "e3_config", "e3_config_batch" -> "device_e3_write";
                case "e4_order_refund" -> E4_REFUND_AUTHORITY;
                case "e4_order_cancel", "e4_order_terminal", "e4_order_state" -> "device_e4_write";
                case "e5_device_force_activate" -> "device_e5_device_force_activate";
                case "e5_device_unbind" -> "device_e5_device_unbind";
                case "e5_device_activate", "e5_device_deactivate",
                        "e5_device_batch_pause", "e5_device_batch_resume" -> "device_e5_write";
                case "e6_compute_config" -> e6ComputeAuthority(command.params());
                case "e6_compute_config_batch", "e6_phone_calibration", "e6_onboarding_yield_sku" -> "device_e6_write";
                default -> isE1ReleaseRuleOperation(command) ? E1_WRITE_AUTHORITY : null;
            };
            // A1 批1a 修复3:F5 佣金事件 A2 越权守卫(原无 F 域 case → 持 platform_a2_proposal_create/approve 可任意处置佣金)。
            // 按 params.value 目标状态分流 freeze/release/reverse;OpsTeamService.updateCommissionEventStatus 二次校验兜底。
            case "F" -> switch (operation) {
                case "f_vrank_bootstrap" -> "network_f1_write";
                case "f_unilevel_bootstrap" -> "network_f2_royalty_rate";
                case "f_seven_layer_activation" -> "network_f2_policy_amplify";
                case "f_direct_referral_policy" -> "network_f2_royalty_rate";
                case "f_config", "f_ui_config", "f_unilevel_rule" ->
                        fConfigAuthority(operation, command.params());
                case "f_commission_status" -> f5CommissionAuthority(command.params());
                case "f5_commission_reverse" -> "network_f5_commission_reverse";
                case "f5_commission_suspension" -> "network_f5_commission_suspend";
                case "f5_commission_reissue" -> "network_f5_commission_reissue";
                case "f_vrank_override" -> "network_f1_promote_user";
                case "f_reward_payout_action" -> f1RewardPayoutAuthority(command.params());
                case "f4_pool_settle", "f4_leaderboard_period_payout" -> "network_f4_pool_fund";
                default -> null;
            };
            default -> null;
        };
    }

    private static String directPolicySummary(long version,
            ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule purchase,
            ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule earning) {
        return "版本 " + version + "；购买：" + directRuleSummary(purchase)
                + "；设备收益：" + directRuleSummary(earning);
    }

    private static String directRuleSummary(ffdd.opsconsole.team.domain.DirectReferralPolicy.Rule rule) {
        return (rule.enabled() ? "启用" : "停用")
                + "，一级 " + rule.totalRatePct().stripTrailingZeros().toPlainString() + "%"
                + "，二级 " + rule.level2RatePct().stripTrailingZeros().toPlainString() + "%"
                + "，USDT " + rule.usdtSharePct().stripTrailingZeros().toPlainString() + "%"
                + " / UVT " + new java.math.BigDecimal("100").subtract(rule.usdtSharePct()).stripTrailingZeros().toPlainString() + "%"
                + "，等待 " + rule.coolingDays() + " 天";
    }

    private String approvalAuthority(AuditReplayCommand command, String operation) {
        String domain = command.domain() == null ? "" : command.domain().trim().toUpperCase(Locale.ROOT);
        if ("H".equals(domain) && H7VoucherDisposition.isOperation(command)) {
            return H7VoucherDisposition.AUTHORITY;
        }
        if (!"E".equals(domain)) {
            return null;
        }
        return switch (operation) {
            case "e3_config", "e3_config_batch" -> "device_e3_read";
            case E5_RESTORE_OPERATION -> E5_RESTORE_AUTHORITY;
            case "e6_compute_config", "e6_compute_config_batch", "e6_phone_calibration", "e6_onboarding_yield_sku" -> "device_e6_read";
            default -> null;
        };
    }

    boolean requiresProductWritePermission(AuditReplayCommand command) {
        return "E".equals(command.domain()) && E1_WRITE_AUTHORITY.equals(requiredAuthority(command, command.op()));
    }

    /** Mirrors the batch writer's ordered key/value items without executing or creating sub-proposals. */
    private List<AuditReplayCommand> fConfigBatchCommands(Map<String, Object> params) {
        Object rawChanges = params == null ? null : params.get("changes");
        if (!(rawChanges instanceof List<?> changes) || changes.isEmpty() || changes.size() > 32) {
            throw new ffdd.opsconsole.shared.exception.BizException(422, "F_CONFIG_BATCH_INVALID");
        }
        List<AuditReplayCommand> commands = new ArrayList<>(changes.size());
        for (Object item : changes) {
            if (!(item instanceof Map<?, ?> change)) {
                throw new ffdd.opsconsole.shared.exception.BizException(422, "F_CONFIG_BATCH_ITEM_INVALID");
            }
            String key = value(change, "key");
            String next = value(change, "value");
            if (key.isBlank() || next.isBlank()) {
                throw new ffdd.opsconsole.shared.exception.BizException(422, "F_CONFIG_BATCH_ITEM_INVALID");
            }
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("key", key);
            values.put("value", next);
            if (change.get("expectedValue") instanceof String expected) {
                values.put("expectedValue", expected);
            }
            String operation = fConfigAuthority("f_config", values) != null ? "f_config" : "f_ui_config";
            if (fConfigAuthority(operation, values) == null) {
                throw new ffdd.opsconsole.shared.exception.BizException(403, "A2_BUSINESS_PERMISSION_UNMAPPED");
            }
            commands.add(new AuditReplayCommand("F", operation, values));
        }
        return List.copyOf(commands);
    }

    private String fConfigAuthority(String operation, Map<?, ?> params) {
        String key = value(params, "key");
        if ("f_unilevel_rule".equals(operation)) {
            return key.matches("^F\\.unilevel\\.(?:nex\\.)?L[1-7]$")
                    ? "network_f2_royalty_rate"
                    : null;
        }
        if ("f_config".equals(operation)) {
            if (Set.of(
                    "directRoyaltyPct", "networkRoyaltyPct", "binaryPairRatePct",
                    "maxCombinedOutflowPct", "minPayoutUsdt").contains(key)) {
                return "network_f2_royalty_rate";
            }
            return Set.of("rankWindowDays", "hardwareQuotaPerRank").contains(key)
                    ? "network_f2_write"
                    : null;
        }
        if (!"f_ui_config".equals(operation)) {
            return null;
        }
        if (Set.of("F.prize.name", "F.vrank.titles").contains(key)) {
            return "network_f1_write";
        }
        if ("F.vrank.permanent".equals(key)) {
            return "network_f1_permanent_protection";
        }
        if (key.matches("^F\\.unilevel\\.(?:nex\\.)?L[1-7]$")
                || Set.of("F.promo.weekMultiplier", "F.peer.rate").contains(key)) {
            return "network_f2_royalty_rate";
        }
        if (Set.of(
                "F.influence.clampMin", "F.influence.clampMax",
                "F.cooldown", "F.partner.tiers", "F.royalty.minPayout",
                "F.unilevel.depthGate", "F.unilevel.depthGateRank", "F.unilevel.nexCap", "F.unilevel.backfill",
                "F.unilevel.depth", "F.unilevel.mergeExitMaxPct", "F.sunset.exclusions").contains(key)
                || key.matches("^F\\.unilevel\\.L[1-7]\\.paused$")) {
            return "network_f2_policy_amplify";
        }
        if (Set.of("F.binary.paused", "F.binary.autoSettle").contains(key)) {
            return "network_f3_engine_pause";
        }
        if (key.startsWith("F.binary.")) {
            return "network_f3_match_rate";
        }
        if (key.startsWith("F3.dailyCap.")) {
            return "network_f3_write";
        }
        if (key.startsWith("F.pool.votes.")) {
            return "network_f4_pool_fund";
        }
        if (key.startsWith("F.quota.")) {
            return "network_f4_write";
        }
        if (key.startsWith("F.ambassador.") && key.endsWith(".status")) {
            return "network_f4_ambassador_approve";
        }
        if (Set.of(
                "F.pool.monthlyCap", "F.pool.settleCron", "F.pool.unlockVRank",
                "F.leaderboard.minUsd", "F.leaderboard.minComputePoints").contains(key)) {
            return "network_f4_write";
        }
        if ("F.leaderboard.poolUsd".equals(key)) {
            return "network_f4_pool_fund";
        }
        if (key.startsWith("F.leaderboard.")) {
            return "network_f4_leaderboard_control";
        }
        if (key.startsWith("F.pool.")) {
            return "network_f4_pool_fund";
        }
        return null;
    }

    private String fUnilevelTargetId(String key) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^F\\.unilevel\\.(?:nex\\.)?L([1-7])$")
                .matcher(key);
        return matcher.matches() ? "L" + matcher.group(1) : "";
    }

    private String fSourceDomain(String operation, String key) {
        if ("f_unilevel_rule".equals(operation)
                || Set.of(
                "directRoyaltyPct", "networkRoyaltyPct", "maxCombinedOutflowPct",
                "minPayoutUsdt", "rankWindowDays", "hardwareQuotaPerRank").contains(key)
                || key.startsWith("F.unilevel.")
                || key.startsWith("F.promo.")
                || key.startsWith("F.peer.")
                || key.startsWith("F.influence.")
                || key.startsWith("F.royalty.")
                || key.startsWith("F.partner.")
                || "F.cooldown".equals(key)
                || "F.sunset.exclusions".equals(key)) {
            return "F2";
        }
        if ("binaryPairRatePct".equals(key)
                || key.startsWith("F.binary.")
                || key.startsWith("F3.dailyCap.")) {
            return "F3";
        }
        if (key.startsWith("F.pool.")
                || key.startsWith("F.quota.")
                || key.startsWith("F.ambassador.")
                || key.startsWith("F.leaderboard.")) {
            return "F4";
        }
        return "F1";
    }

    /**
     * F5 佣金事件状态处置权限分流(按目标状态,与 OpsTeamService.canonicalCommissionState 同一归一化):
     * 红冲 → commission_reverse;冻结/解冻回冷却 → commission_freeze;解锁/结算/支付 → commission_release。
     */
    private String f5CommissionAuthority(Map<String, Object> params) {
        return switch (OpsTeamService.canonicalCommissionState(value(params, "value"))) {
            case "REJECTED" -> "network_f5_commission_reverse";
            case "FROZEN", "COOLING" -> "network_f5_commission_freeze";
            default -> "network_f5_commission_release";
        };
    }

    private String f1RewardPayoutAuthority(Map<String, Object> params) {
        return "reissue".equalsIgnoreCase(value(params, "action"))
                ? "network_f1_reward_reissue"
                : "network_f1_reward_reverse";
    }

    String vRankReissueSummary(AuditReplayCommand command) {
        if (command == null || !"F".equalsIgnoreCase(command.domain())
                || !"f_reward_payout_action".equalsIgnoreCase(command.op())
                || !"reissue".equalsIgnoreCase(value(command.params(), "action"))) {
            return null;
        }
        String payoutId = value(command.params(), "payoutId").trim();
        Map<String, Object> payout = teamCommissionRepository.findRewardPayoutByPayoutId(payoutId);
        if (payout == null) return null;
        String currency = text(payout.get("rewardType")).toUpperCase(Locale.ROOT);
        Object sponsorUserId = payout.get("sponsorUserId");
        if (sponsorUserId != null && ("UVT".equals(currency) || "USDT".equals(currency))) {
            return "补发 " + payout.get("amount") + " " + currency + " 给原收款邀请人 " + sponsorUserId + " · 直接到账";
        }
        return "UVT".equals(currency)
                ? "补发 " + payout.get("amount") + " UVT 给晋级用户 " + payout.get("userId") + " · 冷却后可用"
                : null;
    }

    /** F1-BE-09:提案阶段就校验「已用券扣不扣回」的参数,不让非法参数拖到批准回放才失败。 */
    private ApiResult<Void> validateF1RewardClawbackProposal(Map<String, Object> params) {
        Object raw = params == null ? null : params.get("usedVoucherClawback");
        if (raw == null) return ApiResult.ok();
        if (!(raw instanceof Boolean)) return ApiResult.fail(422, "F1_CLAWBACK_VALUE_INVALID");
        if (!"reverse".equalsIgnoreCase(value(params, "action"))) {
            return ApiResult.fail(422, "F1_CLAWBACK_REVERSE_ONLY");
        }
        String payoutId = value(params, "payoutId");
        if (payoutId.isBlank()) return ApiResult.fail(422, "F1_CLAWBACK_PAYOUT_REQUIRED");
        Map<String, Object> payout = teamCommissionRepository.findRewardPayoutByPayoutId(payoutId.trim());
        if (payout == null) return ApiResult.fail(422, "PAYOUT_NOT_FOUND");
        if (!"voucher".equalsIgnoreCase(String.valueOf(payout.getOrDefault("rewardType", "")))) {
            return ApiResult.fail(422, "F1_CLAWBACK_VOUCHER_ONLY");
        }
        return ApiResult.ok();
    }

    private String c5UnlockAuthority(Map<String, Object> params) {
        Object lockKind = params == null ? null : params.get("lockKind");
        return "LONG".equalsIgnoreCase(text(lockKind))
                ? "user_c5_unlock_long"
                : "user_c5_unlock_short";
    }

    private String e6ComputeAuthority(Map<String, Object> params) {
        return ComputeConfigRegistry.isFlagParamKey(value(params, "paramKey"))
                ? "device_e6_flag_toggle"
                : "device_e6_write";
    }

    /**
     * Returns whether the current caller is limited to proposal creation.
     * The audit service uses the same server-side authority decision when it
     * records the proposer's role, so a full writer is not mislabeled as risk.
     */
    public boolean delegatedProposal() {
        return hasAuthority("platform_a2_proposal_create") && !hasAuthority("platform_a2_write");
    }

    /** Called by A2 only after proposal and business authorization have succeeded. */
    Map<String, Object> freezeDisclosureReview(AuditReplayCommand command) {
        if (command == null || !"I".equalsIgnoreCase(command.domain()) || command.op() == null) return null;
        if (!Set.of("i4_disclosure_publish", "i5_disclosure_publish").contains(command.op())) return null;
        var params = command.params();
        String jurisdiction = value(params, "jurisdiction");
        String version = value(params, "version");
        String expectedHash = value(params, "expectedContentHash");
        Long revision = longValue(params, "expectedRevision");
        var draft = trustDisclosureRepository.findDisclosureVersion(jurisdiction, version).orElse(null);
        if (draft == null || !"draft".equalsIgnoreCase(draft.status()) || revision == null
                || revision != draft.revision() || expectedHash.isBlank() || !expectedHash.equals(draft.contentHash())) {
            throw new ffdd.opsconsole.shared.exception.BizException(409, "A2_DISCLOSURE_SNAPSHOT_CHANGED");
        }
        var chapters = trustDisclosureRepository.listChapters(jurisdiction, version);
        if (!expectedHash.equals(DisclosureContentHash.from(draft, chapters))) {
            throw new ffdd.opsconsole.shared.exception.BizException(409, "A2_DISCLOSURE_SNAPSHOT_CHANGED");
        }
        java.util.Map<String, Object> frozen = new java.util.LinkedHashMap<>();
        frozen.put("kind", "PUBLISH");
        frozen.put("jurisdiction", jurisdiction);
        frozen.put("version", version);
        frozen.put("revision", revision);
        frozen.put("contentHash", expectedHash);
        frozen.put("draft", draft);
        frozen.put("chapters", chapters);
        java.util.Map<String, Object> previous = previousPublishedDisclosure(jurisdiction, version);
        frozen.put("previousVersion", previous == null ? null : previous.get("version"));
        frozen.put("previousVersionSummary", previous);
        return frozen;
    }

    /** Freezes the latest already-published version for the same jurisdiction, or null for a first publish. */
    private java.util.Map<String, Object> previousPublishedDisclosure(String jurisdiction, String version) {
        return trustDisclosureRepository.listDisclosureVersionItems().stream()
                .filter(item -> item.jurisdiction() != null && item.jurisdiction().equalsIgnoreCase(jurisdiction))
                .filter(item -> item.version() != null && !item.version().equalsIgnoreCase(version))
                .filter(item -> "PUBLISHED".equalsIgnoreCase(item.status()) || "ARCHIVED".equalsIgnoreCase(item.status()))
                .findFirst()
                .map(item -> {
                    java.util.List<java.util.Map<String, Object>> chapters =
                            trustDisclosureRepository.listChapters(jurisdiction, item.version()).stream()
                                    .map(chapter -> java.util.Map.<String, Object>of(
                                            "no", chapter.no() == null ? "" : chapter.no(),
                                            "zh", chapter.zh() == null ? "" : chapter.zh(),
                                            "vi", chapter.vi() == null ? "" : chapter.vi(),
                                            "en", chapter.en() == null ? "" : chapter.en(),
                                            "zhBody", chapter.zhBody() == null ? "" : chapter.zhBody(),
                                            "viBody", chapter.viBody() == null ? "" : chapter.viBody(),
                                            "enBody", chapter.enBody() == null ? "" : chapter.enBody(),
                                            "titleTranslations", chapter.titleTranslations() == null ? java.util.Map.of() : chapter.titleTranslations(),
                                            "bodyTranslations", chapter.bodyTranslations() == null ? java.util.Map.of() : chapter.bodyTranslations()))
                                    .toList();
                    java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
                    summary.put("version", item.version());
                    summary.put("status", item.status());
                    summary.put("languageScope", item.languageScope());
                    summary.put("effectiveDate", item.effectiveDate());
                    summary.put("requiresReack", item.requiresReack());
                    summary.put("zh", item.zh());
                    summary.put("vi", item.vi());
                    summary.put("en", item.en());
                    summary.put("revision", item.revision());
                    summary.put("contentHash", item.contentHash());
                    // Freeze the previous version's own total-body translations; never derive them from the current release.
                    summary.put("translations", item.translations() == null ? java.util.Map.of() : item.translations());
                    summary.put("chapters", chapters);
                    return summary;
                }).orElse(null);
    }

    private ApiResult<Void> validateDisclosureSnapshot(Map<String, Object> params) {
        String jurisdiction = value(params, "jurisdiction");
        String version = value(params, "version");
        String expectedHash = value(params, "expectedContentHash");
        Long expectedRevision = longValue(params, "expectedRevision");
        DisclosureDraftView draft = trustDisclosureRepository
                .findDisclosureVersion(jurisdiction, version).orElse(null);
        if (draft == null || !"draft".equalsIgnoreCase(draft.status())
                || expectedRevision == null || expectedRevision != draft.revision()
                || expectedHash.isBlank() || !expectedHash.equals(draft.contentHash())) {
            return ApiResult.fail(409, "A2_DISCLOSURE_SNAPSHOT_CHANGED");
        }
        var chapters = trustDisclosureRepository.listChapters(jurisdiction, version);
        if (!expectedHash.equals(DisclosureContentHash.from(draft, chapters))) {
            return ApiResult.fail(409, "A2_DISCLOSURE_SNAPSHOT_CHANGED");
        }
        if (!OpsTrustDisclosureService.hasStoredDisclosureEnglish(draft, chapters)) {
            return ApiResult.fail(422, "DISCLOSURE_EN_REQUIRED_FOR_SCOPE");
        }
        return ApiResult.ok();
    }

    private String sectionAuthority(Map<String, Object> params) {
        String sectionKey = value(params, "sectionKey");
        String action = value(params, "action");
        if (!Set.of("publish", "rollback", "archive").contains(action.toLowerCase(Locale.ROOT))) {
            return null;
        }
        String normalizedKey = sectionKey.toLowerCase(Locale.ROOT);
        boolean sensitive = SENSITIVE_TRUST_SECTIONS.contains(normalizedKey)
                || trustDisclosureRepository.listTrustSections().stream()
                .filter(section -> section.key().equalsIgnoreCase(sectionKey))
                .map(TrustSectionView::highSensitivity)
                .findFirst()
                .orElse(false);
        return sensitive ? "content_i4_trust_section_manage" : "content_i4_publish_standard";
    }

    private static boolean isE1SuperAdminDecision(AuditReplayCommand command) {
        if (command == null || !"E".equalsIgnoreCase(command.domain()) || command.op() == null) return false;
        return Set.of("e1_sku_create", "e1_sku_update", HostingCenterService.OPERATION, CatalogProductSeriesService.OPERATION).contains(command.op());
    }

    private boolean hasAuthority(String requiredAuthority) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null
                && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(requiredAuthority::equals);
    }

    private String value(Map<?, ?> params, String key) {
        Object value = params == null ? null : params.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private Long longValue(Map<String, Object> params, String key) {
        Object value = params == null ? null : params.get(key);
        if (value instanceof Number number) return number.longValue();
        try {
            return value == null ? null : Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
