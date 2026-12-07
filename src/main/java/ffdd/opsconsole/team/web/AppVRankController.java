package ffdd.opsconsole.team.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotRankService;
import ffdd.opsconsole.user.application.RobotSalaryService;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.team.domain.TeamCommissionRepository;
import ffdd.opsconsole.team.domain.TeamCommissionCapabilities;
import ffdd.opsconsole.team.domain.VRankEvaluationSnapshot;
import ffdd.opsconsole.team.domain.VRankPerformanceRepository;
import ffdd.opsconsole.team.domain.VRankRewardRuleRow;
import ffdd.opsconsole.team.application.TeamSandboxFactGenerator;
import ffdd.opsconsole.team.application.VRankSalaryService;
import ffdd.opsconsole.team.mapper.AppTeamInsightsMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import java.util.regex.Pattern;

/**
 * App 侧 V-Rank 单一事实源。
 *
 * <p>等级定义来自 {@code nx_v_rank_config}，当前等级来自 {@code nx_team_member}，
 * 业绩进度复用晋升引擎的 {@link VRankPerformanceRepository} 聚合口径。客户端不得
 * 在 remote 模式继续以本地 seed/localStorage 作为等级结论。
 */
@RestController
@Slf4j
public class AppVRankController {
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{7,95}");
    private final TeamCommissionRepository commissionRepository;
    private final VRankPerformanceRepository performanceRepository;
    private final AppTeamInsightsMapper userMapper;
    private final Environment environment;
    private final PlatformConfigFacade configFacade;
    private final ObjectMapper objectMapper;
    private final VRankSalaryService salaries;

    @Autowired
    public AppVRankController(TeamCommissionRepository commissionRepository,
                              VRankPerformanceRepository performanceRepository,
                              AppTeamInsightsMapper userMapper,
                              Environment environment,
                              PlatformConfigFacade configFacade,
                              ObjectMapper objectMapper,
                              VRankSalaryService salaries) {
        this.commissionRepository = commissionRepository;
        this.performanceRepository = performanceRepository;
        this.userMapper = userMapper;
        this.environment = environment;
        this.configFacade = configFacade;
        this.objectMapper = objectMapper;
        this.salaries = salaries;
    }

    public AppVRankController(TeamCommissionRepository commissionRepository,
                              VRankPerformanceRepository performanceRepository,
                              AppTeamInsightsMapper userMapper,
                              Environment environment,
                              PlatformConfigFacade configFacade,
                              ObjectMapper objectMapper) {
        this(commissionRepository, performanceRepository, userMapper, environment, configFacade, objectMapper, null);
    }

    AppVRankController(TeamCommissionRepository commissionRepository,
                       VRankPerformanceRepository performanceRepository,
                       AppTeamInsightsMapper userMapper,
                       Environment environment) {
        this(commissionRepository, performanceRepository, userMapper, environment, null, null);
    }

    @GetMapping("/api/config/v-ranks")
    public ApiResult<Map<String, Object>> ranks() {
        Scope scope = runtimeScope();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("source", "nx_v_rank_config + nx_v_rank_reward_rule + nx_commission_rule");
        response.put("serverCanonical", true);
        response.put("sourceEnvironment", scope.sourceEnvironment());
        response.put("runId", scope.runId());
        // Only expose rules that are enforced by the server engine itself. UI
        // must not infer additional narrative/thresholds from local copy.
        response.put("policySnapshot", Map.of(
                "source", "VRankPromotionEngine",
                "promotionMode", "STEPWISE",
                "conditionSemantics", "POSITIVE_FIELDS_ONLY"));
        response.put("prizeName", configuredPrizeName());
        // 等级阶梯里的 peerBonus 是**该等级配置的比例**,不代表今天会派发。把服务端
        // 能力位一并下发,App 才能在展示「平级 5%」的同时标注当前不派发 —— 否则
        // /pages/team/rank 会把未开放的收益写成已生效权益,与玩法说明自相矛盾(#79)。
        response.put("capabilities", Map.of(
                "peer", TeamCommissionCapabilities.PEER_DISPATCHED,
                "genesis", TeamCommissionCapabilities.GENESIS_DISPATCHED));
        response.put("ranks", rankRows(configuredRankTitles()));
        return ApiResult.ok(response);
    }

    @GetMapping("/api/admin/teams/public-v-ranks")
    @PreAuthorize("hasAuthority('network_f2_read')")
    public ApiResult<Map<String, Object>> f2RankRates() {
        return ranks();
    }

    @GetMapping("/api/team/rank")
    public ApiResult<Map<String, Object>> current(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robotRank.current(Long.parseLong(authentication.getName())));
        }
        Long userId = userId(authentication);
        if (userId == null) {
            return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
        }
        Scope scope = userScope(userId);
        if ("SANDBOX".equals(scope.sourceEnvironment())) {
            var response = new LinkedHashMap<>(TeamSandboxFactGenerator.currentRank(scope.runId(), userId,
                    commissionRepository.vRankConfigRows()));
            addSalary(response, userId, true);
            return ApiResult.ok(response);
        }
        VRankEvaluationSnapshot snapshot = performanceRepository.computeSnapshot(userId);
        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("selfComputePoints", snapshot.selfComputePoints());
        progress.put("directRefs", snapshot.directRefs());
        progress.put("teamComputePoints", snapshot.teamComputePoints());
        progress.put("vDownlineCounts", snapshot.legCounts());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("source", "nx_team_member + server VRankPerformanceRepository");
        response.put("serverCanonical", true);
        response.put("sourceEnvironment", scope.sourceEnvironment());
        response.put("runId", scope.runId());
        response.put("rankCode", commissionRepository.currentMemberVRank(userId));
        response.put("progress", progress);
        addSalary(response, userId, scope.sandbox() == 1);
        return ApiResult.ok(response);
    }

    private void addSalary(Map<String, Object> response, long user, boolean sandbox) {
        if (salaries == null) return;
        try {
            response.put("salary", salaries.salary(user, sandbox));
        } catch (DataAccessException ex) {
            log.warn("Could not read monthly salary for user {}", user, ex);
            response.put("salary", null);
            response.put("salaryUnavailable", true);
        }
    }

    @PostMapping("/api/team/rank/salary/claim")
    public ApiResult<VRankSalaryService.Receipt> claimSalary(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody VRankSalaryService.ClaimRequest request, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotSalary.claim(Long.parseLong(authentication.getName()), key, request);
        }
        long user = salaryUser(authentication);
        if (userScope(user).sandbox() == 1) return ApiResult.fail(409, "SALARY_NOT_CLAIMABLE");
        return salaries.claim(user, key, request);
    }

    @GetMapping("/api/team/rank/salary/claims/{key}")
    public ApiResult<VRankSalaryService.Receipt> salaryReceipt(@PathVariable String key,
                                                              Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) {
            return ApiResult.ok(robotSalary.receipt(Long.parseLong(authentication.getName()), key));
        }
        long user = salaryUser(authentication);
        userScope(user);
        return ApiResult.ok(salaries.receipt(user, key));
    }

    private RobotRankService robotRank;
    private RobotSalaryService robotSalary;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRobotRankServices(RobotRankService robotRank, RobotSalaryService robotSalary) {
        this.robotRank = robotRank;
        this.robotSalary = robotSalary;
    }

    private long salaryUser(Authentication authentication) {
        Long user = userId(authentication);
        if (user == null) throw new BizException(403, "USER_SUBJECT_REQUIRED");
        return user;
    }

    private Scope userScope(Long userId) {
        Scope runtime = runtimeScope();
        AppTeamInsightsMapper.UserScope user = userMapper.userScope(userId);
        if (user == null || user.sandbox() == null) {
            throw new BizException(403, "V_RANK_USER_REQUIRED");
        }
        if (runtime.development()) {
            requireDevelopmentUser(userId, user.sandbox());
        } else if (runtime.sandbox() == 1 && user.sandbox() != 1) {
            throw new BizException(403, "V_RANK_SANDBOX_USER_REQUIRED");
        } else if (runtime.sandbox() == 0 && user.sandbox() != 0) {
            throw new BizException(403, "V_RANK_PRODUCTION_USER_REQUIRED");
        }
        return new Scope(user.sandbox(), runtime.sourceEnvironment(), runtime.runId(), runtime.development());
    }

    private Scope runtimeScope() {
        Set<String> profiles = environment == null ? Set.of() : Arrays.stream(environment.getActiveProfiles())
                .map(value -> value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT))
                .filter(value -> !value.isBlank()).collect(Collectors.toSet());
        if (profiles.size() == 1 && "test".equals(profiles.iterator().next())) {
            String runId = environment == null ? "" : environment.getProperty("NEXION_ACCEPTANCE_RUN_ID", "").trim();
            if (!RUN_ID.matcher(runId).matches()) {
                throw new BizException(503, "V_RANK_SANDBOX_RUN_ID_REQUIRED");
            }
            return new Scope(1, "SANDBOX", runId, false);
        }
        if (profiles.isEmpty() || (profiles.size() == 1 && Set.of("dev", "prod").contains(profiles.iterator().next()))) {
            return new Scope(0, "PRODUCTION", "", false);
        }
        throw new BizException(503, "V_RANK_PROFILE_INVALID");
    }

    private List<Map<String, Object>> rankRows(Map<Integer, String> titleOverrides) {
        boolean rankRates = ffdd.opsconsole.team.application.PurchaseRankPolicy.active(configFacade);
        BigDecimal directBonus = rankRates ? null : directBonus();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> source : commissionRepository.vRankRows()) {
            String rankCode = String.valueOf(source.getOrDefault("v", ""));
            if (!rankCode.matches("V[0-8]")) {
                continue;
            }
            int rank = Integer.parseInt(rankCode.substring(1));
            List<VRankRewardRuleRow> rewardRules = commissionRepository.selectVRankRewardRulesByRank(rankCode);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("v", rank);
            if (rank == 8) {
                row.put("reviewRequired", true);
            }
            String title = titleOverrides.getOrDefault(rank,
                    String.valueOf(source.getOrDefault("label", rankCode)));
            row.put("title", title);
            row.put("cnTitle", title);
            row.put("selfComputePoints", source.get("selfComputePoints"));
            row.put("directRefs", source.get("directRefs"));
            row.put("teamComputePoints", source.get("teamComputePoints"));
            row.put("requiredDownlineRank", source.get("legRank"));
            row.put("requiredDownlineCount", source.get("legCount"));
            row.put(VRankSalaryService.POLICY_FIELD,
                    decimal(source.get(VRankSalaryService.POLICY_FIELD)).stripTrailingZeros().toPlainString());
            if (rankRates) {
                row.put("purchaseL1Rate", decimal(source.get("purchaseL1Rate")));
                row.put("purchaseL2Rate", decimal(source.get("purchaseL2Rate")));
            }
            row.put("directBonus", rankRates ? row.get("purchaseL1Rate") : directBonus);
            row.put("unilevelDepth", parseDepth(source.get("unilevelDepth")));
            row.put("peerBonus", decimal(source.get("peerBonusRate")));
            row.put("leadershipVotes", integer(source.get("votes")));
            row.put("cultivationBonus", BigDecimal.ZERO);
            row.put("rewards", rewardProjection(rewardRules));
            row.put("visible", booleanValue(source.get("visible")));
            rows.add(row);
        }
        return rows;
    }

    private String configuredPrizeName() {
        if (configFacade == null) return "UVEL V-Rank";
        return configFacade.activeValue("team.ui.F.prize.name")
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .orElse("UVEL V-Rank");
    }

    private Map<Integer, String> configuredRankTitles() {
        if (configFacade == null || objectMapper == null) return Map.of();
        String raw = configFacade.activeValue("team.ui.F.vrank.titles").orElse("").trim();
        if (raw.isBlank()) return Map.of();
        try {
            Map<String, String> parsed = objectMapper.readValue(raw, new TypeReference<>() { });
            Map<Integer, String> result = new LinkedHashMap<>();
            for (int rank = 0; rank <= 12; rank++) {
                String title = parsed.getOrDefault("V" + rank, "").trim();
                if (!title.isBlank()) result.put(rank, title);
            }
            return result;
        } catch (RuntimeException | java.io.IOException ignored) {
            // PC validation normally prevents malformed values. If the row was
            // edited out of band, keep serving the enforced rank definition.
            return Map.of();
        }
    }

    private BigDecimal directBonus() {
        return commissionRepository.unilevelRates().stream()
                .filter(row -> "L1".equalsIgnoreCase(String.valueOf(row.get("level"))))
                .map(row -> decimal(row.get("usdtPct")).movePointLeft(2))
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    private List<Map<String, Object>> rewardProjection(List<VRankRewardRuleRow> rewardRules) {
        return rewardRules.stream().map(rule -> {
            Map<String, Object> reward = new LinkedHashMap<>();
            String type = rule.rewardType() == null || rule.rewardType().isBlank()
                    ? "CUSTOM" : rule.rewardType().trim().toUpperCase(java.util.Locale.ROOT);
            reward.put("type", type);
            reward.put("amount", rule.amount());
            reward.put("voucherId", rule.voucherId());
            reward.put("skuId", rule.skuId());
            reward.put("customLabel", rule.customLabel());
            String displayName = "VOUCHER".equals(type) && rule.voucherId() != null
                    ? userMapper.voucherDisplayName(rule.voucherId())
                    : "SKU".equals(type) && rule.skuId() != null ? userMapper.skuDisplayName(rule.skuId()) : null;
            if (displayName != null && !displayName.isBlank()) reward.put("displayName", displayName.trim());
            return reward;
        }).toList();
    }

    private int parseDepth(Object value) {
        String text = String.valueOf(value == null ? "" : value).trim().toUpperCase();
        if (text.isEmpty()) return 0;
        if (text.contains("UNLIMITED")) return 99;
        int dash = text.lastIndexOf('L');
        String candidate = dash >= 0 ? text.substring(dash + 1) : text.replaceAll("[^0-9]", "");
        try {
            return Integer.parseInt(candidate.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal number) return number;
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (RuntimeException ignored) {
            return BigDecimal.ZERO;
        }
    }

    private int integer(Object value) {
        return decimal(value).intValue();
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) return bool;
        String text = String.valueOf(value);
        return "1".equals(text) || "true".equalsIgnoreCase(text);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) {
            return null;
        }
        try {
            long value = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private void requireDevelopmentUser(Long userId, Integer sandbox) {
        if (!Integer.valueOf(1).equals(sandbox)) throw new BizException(403, "V_RANK_DEVELOPMENT_USER_REQUIRED");
    }

    private record Scope(Integer sandbox, String sourceEnvironment, String runId, boolean development) { }
}
