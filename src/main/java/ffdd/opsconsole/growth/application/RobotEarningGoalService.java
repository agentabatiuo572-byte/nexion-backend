package ffdd.opsconsole.growth.application;

import ffdd.opsconsole.growth.application.AppEarningGoalService.GoalListView;
import ffdd.opsconsole.growth.application.AppEarningGoalService.GoalView;
import ffdd.opsconsole.growth.application.AppEarningGoalService.RecommendationView;
import ffdd.opsconsole.growth.mapper.AppEarningGoalMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.canonical.AppProductCatalogService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import ffdd.opsconsole.user.application.RobotOrderService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotEarningGoalService {
    private static final String SOURCE = "ROBOT_LEDGER";
    private static final String CREATE = "GOAL_CREATE";
    private static final BigDecimal STORAGE_LIMIT = new BigDecimal("1E18");
    private final AppEarningGoalMapper goals;
    private final AppEarningGoalService shared;
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;
    private final AppProductCatalogService catalog;
    private final RobotOrderService orders;

    @Transactional(readOnly = true)
    public ApiResult<GoalListView> list(long user) {
        accounts.appLanguage(user);
        var lifetime = lifetime(user);
        var rows = goals.robotList(user);
        if (rows == null) return ApiResult.fail(503, "GOALS_UNAVAILABLE");
        return ApiResult.ok(new GoalListView(true, SOURCE, lifetime, rows.stream().map(row -> shared.view(row, lifetime)).toList()));
    }

    @Transactional
    public ApiResult<GoalView> create(long user, BigDecimal target, LocalDateTime deadline, String rawKey) {
        if (rawKey == null || rawKey.isBlank()) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockActiveAccount(user);
        String amount = target == null ? "" : target.scale() > 6 ? target.toString() : target.stripTrailingZeros().toString();
        String fingerprint = amount + "|" + deadline;
        var current = commands.replay(user, CREATE, key, fingerprint, GoalView.class);
        if (current != null) return current;
        var validation = validate(target, deadline);
        if (validation.getCode() != 0) {
            ApiResult<GoalView> rejected = ApiResult.fail(validation.getCode(), validation.getMessage());
            commands.record(user, CREATE, key, fingerprint, rejected);
            return rejected;
        }
        var insertion = new AppEarningGoalMapper.GoalInsert(user, target, deadline);
        if (goals.insertRobot(insertion) != 1 || insertion.getId() == null) {
            throw new BizException(503, "GOAL_SAVE_FAILED");
        }
        var row = goals.robotById(user, insertion.getId());
        if (row == null) throw new BizException(503, "GOAL_SAVE_UNCONFIRMED");
        var result = ApiResult.ok(shared.view(row, lifetime(user)));
        commands.record(user, CREATE, key, fingerprint, result);
        return result;
    }

    @Transactional
    public ApiResult<GoalView> updateStatus(long user, long goal, boolean achieved) {
        if (goal <= 0) return ApiResult.fail(422, "GOAL_ID_REQUIRED");
        accounts.lockActiveAccount(user);
        goals.updateRobotStatus(user, goal, achieved);
        var row = goals.robotById(user, goal);
        return row == null ? ApiResult.fail(404, "GOAL_NOT_FOUND") : ApiResult.ok(shared.view(row, lifetime(user)));
    }

    @Transactional
    public ApiResult<Void> delete(long user, long goal) {
        if (goal <= 0) return ApiResult.fail(422, "GOAL_ID_REQUIRED");
        accounts.lockActiveAccount(user);
        return goals.softDeleteRobot(user, goal) == 1 ? ApiResult.ok() : ApiResult.fail(404, "GOAL_NOT_FOUND");
    }

    @Transactional(readOnly = true)
    public ApiResult<RecommendationView> recommendation(long user, BigDecimal target, LocalDateTime deadline) {
        String language = accounts.appLanguage(user);
        var validation = validate(target, deadline);
        if (validation.getCode() != 0) return ApiResult.fail(validation.getCode(), validation.getMessage());
        return shared.recommend(lifetime(user), target, deadline, SOURCE, () -> catalog.robotCatalog(user, language),
                skus -> eligibleProducts(user, skus));
    }

    private Set<String> eligibleProducts(long user, List<String> skus) {
        var eligible = new HashSet<String>();
        for (String sku : skus) {
            try {
                orders.checkGoalPurchase(user, sku);
                eligible.add(sku);
            } catch (BizException ex) {
                if (ex.getCode() != 404 && ex.getCode() != 409) return null;
            }
        }
        return eligible;
    }

    private ApiResult<Void> validate(BigDecimal target, LocalDateTime deadline) {
        if (target != null && target.compareTo(STORAGE_LIMIT) >= 0) return ApiResult.fail(422, "GOAL_TARGET_INVALID");
        return shared.validateGoal(target, deadline);
    }

    private BigDecimal lifetime(long user) {
        return goals.robotLifetimeEarnings(user).max(BigDecimal.ZERO);
    }
}
