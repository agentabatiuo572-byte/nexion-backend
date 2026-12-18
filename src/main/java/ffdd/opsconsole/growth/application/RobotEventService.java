package ffdd.opsconsole.growth.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.growth.mapper.AppGrowthEngagementMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import ffdd.opsconsole.user.application.RobotDeviceService;
import ffdd.opsconsole.user.application.RobotVoucherService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import static ffdd.opsconsole.growth.application.H4EventRuleService.date;
import static ffdd.opsconsole.growth.application.H4EventRuleService.isRetiredEvent;
import static ffdd.opsconsole.growth.application.H4EventRuleService.number;
import static ffdd.opsconsole.growth.application.H4EventRuleService.text;
import static ffdd.opsconsole.growth.application.H4EventRuleService.values;

@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled", "phase2-second-enabled"}, havingValue = "true")
public class RobotEventService {
    private static final Set<String> TRACKED = Set.of("onboarding", "referral", "regional");
    private static final String ACTIVE_AT = """
            COALESCE((SELECT h.enabled FROM nx_robot_status_history h WHERE h.user_id=a.id AND h.changed_at<=?
                ORDER BY h.changed_at DESC,h.id DESC LIMIT 1),0)=1
            """;
    private final H4EventRuleService policy;
    private final H4EventEngine presentation;
    private final ffdd.opsconsole.treasury.facade.TreasuryCoverageFacade coverage;
    private final AppGrowthEngagementMapper publications;
    private final AppGrowthEngagementService shared;
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;
    private final RobotDeviceService devices;
    private final RobotVoucherService vouchers;
    private final RobotRaffleService raffle;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final Clock clock;
    private final PlatformTransactionManager transactions;

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> state(long user, String language) {
        shared.requireCanonicalEngagementRuntime();
        String locale = InterfaceLanguages.baseCode(language);
        var rows = new ArrayList<Map<String, Object>>();
        for (var row : publications.eventState(0L, locale)) {
            if (isRetiredEvent(text(row.get("eventCode")))) continue;
            var result = project(user, row, rule(text(row.get("eventCode")), false), locale);
            if (result.enabled() || !"AVAILABLE".equals(result.status()) || !"ended".equals(result.event().get("state"))) {
                rows.add(result.event());
            }
        }
        if (rows.stream().filter(e -> flag(e.get("featured")) && "ongoing".equals(e.get("state"))).count() > 1) {
            throw new BizException(409, "EVENT_FEATURED_UNIQUE_VIOLATION");
        }
        return ApiResult.ok(values("events", rows, "serverTimeUtc", clock.instant().toString(), "source", "ROBOT_LEDGER"));
    }

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> detail(long user, String rawCode, String language) {
        shared.requireCanonicalEngagementRuntime();
        String locale = InterfaceLanguages.baseCode(language);
        String code = AppGrowthEngagementService.reference(rawCode, "EVENT_CODE_REQUIRED");
        var page = publication(code, locale, false);
        boolean retired = page == null || isRetiredEvent(code);
        if (page == null) page = publication(code, locale, true);
        if (page == null) return ApiResult.fail(404, "EVENT_NOT_FOUND");
        var rule = rule(code, false);
        var result = project(user, page, rule, locale);
        if (retired && "AVAILABLE".equals(result.status())) return ApiResult.fail(404, "EVENT_NOT_FOUND");
        if (retired) {
            result.event().put("deleted", true);
            result.event().put("href", "");
        }
        var rules = new LinkedHashMap<>(rule == null ? Map.<String, Object>of() : rule.parameters());
        for (String key : List.of("budgetNex", "deviceBudget", "ticketBudget")) rules.remove(key);
        boolean regional = "regional".equals(text(page.get("kind")));
        boolean canParticipate = "ongoing".equals(result.event().get("state"));
        if (rule != null && canParticipate) {
            if (regional) canParticipate = region(rule) != null;
            if ("onboarding".equals(rule.kind())) {
                canParticipate = exists("""
                        SELECT EXISTS(SELECT 1 FROM nx_robot_account a
                            JOIN nx_robot_quest_instance q ON q.user_id=a.id AND q.kind='DAY_ONE' AND q.period_key='REGISTRATION'
                            WHERE a.id=? AND ?<TIMESTAMPADD(DAY,?,a.actual_created_at))
                        """, user, local(now()), number(rule.parameters().get("windowDays")).intValueExact());
            }
            if ("evt-black-friday".equals(code)) canParticipate = result.eligible();
        }
        if ("CLAIMABLE".equals(result.status())) canParticipate = true;
        String reason = !canParticipate && "IN_PROGRESS".equals(result.reason()) ? "NOT_ELIGIBLE" : result.reason();
        return ApiResult.ok(values("event", result.event(), "rules", rules, "enabled", !retired && result.enabled(),
                "eligible", canParticipate && (!retired || "CLAIMABLE".equals(result.status())), "eligibilityReason", reason,
                "progressValue", result.event().get("progressValue"), "targetValue", result.event().get("targetValue"),
                "rewards", rule == null ? List.of() : H4EventEngine.rewards(rule.parameters()), "voucher", result.voucher(),
                "results", regional ? results(code, rule) : List.of(), "myRewardAmount", regional ? poolReward(code, user) : null,
                "userStatus", result.status(), "claimKeys", "CLAIMABLE".equals(result.status()) ? List.of("ONCE") : List.of(),
                "reminderSubscribed", exists("SELECT EXISTS(SELECT 1 FROM nx_robot_event_reminder WHERE user_id=? AND event_code=?)", user, code)));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> command(long user, String rawCode, String operation, String rawKey) {
        shared.requireCanonicalEngagementRuntime();
        String code = AppGrowthEngagementService.reference(rawCode, "EVENT_CODE_REQUIRED");
        String scope = scope(operation);
        String key = key(rawKey, "reminder".equals(operation));
        accounts.lockTopology();
        accounts.lockActiveAccount(user);
        if (key != null) {
            var replay = commands.replay(user, scope, key, code, Map.class);
            if (replay != null) return (ApiResult) replay;
        }
        if (isRetiredEvent(code)) return ApiResult.fail(409, "EVENT_NOT_OPEN");
        var rule = rule(code, true);
        var result = switch (operation) {
            case "join" -> join(user, code, rule);
            case "claim" -> claim(user, code, rule);
            case "reminder" -> remind(user, code, rule);
            default -> throw new BizException(422, "EVENT_COMMAND_OPERATION_UNSUPPORTED");
        };
        if (key != null) commands.recordReplacingExpired(user, scope, key, code, result, result.getCode() != 0);
        return result;
    }

    @Transactional
    public ApiResult<Map<String, Object>> receipt(long user, String rawCode, String operation, String rawKey) {
        String code = AppGrowthEngagementService.reference(rawCode, "EVENT_CODE_REQUIRED");
        String key = key(rawKey, false);
        accounts.lockActiveAccount(user);
        var replay = commands.replay(user, scope(operation), key, code, Map.class);
        if (replay == null) return ApiResult.fail(404, "EVENT_COMMAND_NOT_FOUND", Map.of("status", "NOT_FOUND"));
        if (replay.getCode() != 0) return ApiResult.ok(Map.of("status", "FAILED",
                "error", Map.of("code", replay.getCode(), "message", replay.getMessage())));
        return ApiResult.ok(Map.of("status", "SUCCEEDED", "result", replay.getData()));
    }

    private ApiResult<Map<String, Object>> join(long user, String code, Rule rule) {
        var definition = publications.lockOpenEvent(code);
        if (definition == null || rule != null && !"IN_PROGRESS".equals(rule.phase())) return ApiResult.fail(409, "EVENT_NOT_OPEN");
        String region = null;
        if (rule != null && "regional".equals(rule.kind())) {
            region = region(rule);
            if (region == null) return ApiResult.fail(409, "EVENT_REGION_NOT_ELIGIBLE");
        }
        int added = db.update("""
                INSERT IGNORE INTO nx_robot_event_participation(user_id,event_code,joined_at,region_name,reward_type,reward_amount,badge_code)
                VALUES(?,?,?,?,?,?,?)
                """, user, code, local(now()), region, definition.normalizedRewardType(), definition.rewardAmount(), definition.badgeCode());
        if (added != 1 && rule == null) return ApiResult.fail(409, "EVENT_ALREADY_JOINED");
        return ApiResult.ok(Map.of("eventId", code, "status", "JOINED"));
    }

    private ApiResult<Map<String, Object>> remind(long user, String code, Rule rule) {
        if (rule == null || !"NOT_STARTED".equals(rule.phase())) return ApiResult.fail(409, "EVENT_REMINDER_NOT_AVAILABLE");
        db.update("INSERT IGNORE INTO nx_robot_event_reminder(user_id,event_code) VALUES (?,?)", user, code);
        return ApiResult.ok(Map.of("eventId", code, "status", "SUBSCRIBED"));
    }

    private ApiResult<Map<String, Object>> claim(long user, String code, Rule rule) {
        var claim = claimRow(user, code);
        if ("CLAIMED".equals(claim.get("status"))) return ApiResult.fail(409, "EVENT_ALREADY_CLAIMED");
        var page = publication(code, "en", false);
        if (page == null) page = publication(code, "en", true);
        if (page == null) return ApiResult.fail(409, "EVENT_NOT_OPEN");
        if (!"CLAIMABLE".equals(project(user, page, rule, "en").status())) return ApiResult.fail(409, "EVENT_NOT_CLAIMABLE");
        var parameters = claim.containsKey("reward_json") ? decode(text(claim.get("reward_json")))
                : rule == null ? Map.<String, Object>of() : rule.parameters();
        var joined = participation(user, code);
        String ref = "EVENT:" + user + ":" + ffdd.opsconsole.promotion.domain.PromotionValues.sha256(code);
        Map<String, Object> reward;
        if (rule != null && "onboarding".equals(rule.kind()) && number(parameters.get("rewardNex")).signum() > 0 && !coverageAvailable()) {
            return ApiResult.fail(409, "COVERAGE_REDLINE");
        }
        BigDecimal uvt = BigDecimal.ZERO;
        BigDecimal usdt = BigDecimal.ZERO;
        int quantity = 0;
        String badge = null;
        if (rule == null) {
            String kind = text(joined.get("reward_type"));
            var amount = number(joined.get("reward_amount"));
            if (Set.of("UVT", "USDT").contains(kind) && amount.signum() > 0) {
                if ("UVT".equals(kind)) uvt = amount;
                else usdt = amount;
            } else if ("BADGE".equals(kind)) {
                badge = text(joined.get("badge_code"));
                if (badge.isBlank() || !exists("SELECT EXISTS(SELECT 1 FROM nx_achievement WHERE achievement_code=? AND status=1 AND is_deleted=0)", badge)) {
                    return ApiResult.fail(409, "EVENT_BADGE_GRANT_CONFLICT");
                }
                db.update("INSERT IGNORE INTO nx_robot_achievement(user_id,achievement_code) VALUES(?,?)", user, badge);
            } else return ApiResult.fail(409, "REWARD_TYPE_UNSUPPORTED");
            reward = values("rewardType", kind, "rewardAmount", amount);
        } else if ("onboarding".equals(rule.kind())) {
            uvt = number(parameters.get("rewardNex"));
            int savers = number(parameters.get("streakSavers")).intValueExact();
            if (!withinBudget(code, "uvt", uvt, number(parameters.get("budgetNex")))) return ApiResult.fail(409, "EVENT_BUDGET_EXHAUSTED");
            if (savers > 0) db.update("""
                    INSERT INTO nx_robot_streak(user_id,current_streak,longest_streak,streak_savers) VALUES (?,0,0,?)
                    ON DUPLICATE KEY UPDATE streak_savers=streak_savers+VALUES(streak_savers)
                    """, user, savers);
            reward = values("rewardType", "UVT", "rewardAmount", uvt, "streakSavers", savers);
        } else if ("referral".equals(rule.kind())) {
            quantity = number(parameters.get("giftQuantity")).intValueExact();
            if (!withinBudget(code, "devices", BigDecimal.valueOf(quantity), number(parameters.get("deviceBudget")))) {
                return ApiResult.fail(409, "EVENT_BUDGET_EXHAUSTED");
            }
            try {
                reward = devices.grantEventGift(user, ref, text(parameters.get("giftProductNo")), quantity);
            } catch (BizException ex) {
                if (!ex.getMessage().startsWith("H4_EVENT_")) throw ex;
                return ApiResult.fail(ex.getCode(), ex.getMessage());
            }
        } else return ApiResult.fail(409, "EVENT_NOT_CLAIMABLE");
        if (uvt.signum() > 0 || usdt.signum() > 0) accounts.credit(user, usdt, uvt, "EVENT_REWARD", ref);
        saveClaim(user, code, "ONCE", reward, uvt, usdt, quantity, 0);
        return ApiResult.ok(values("eventId", code, "rewardType", reward.get("rewardType"),
                "rewardAmount", reward.getOrDefault("rewardAmount", quantity), "receipt", reward, "badgeCode", badge));
    }

    private Projection project(long user, Map<String, Object> source, Rule rule, String locale) {
        var row = new LinkedHashMap<>(source);
        String code = text(row.get("eventCode"));
        String kind = text(row.get("kind"));
        var joined = participation(user, code);
        var claim = claimRow(user, code);
        BigDecimal current = BigDecimal.ZERO;
        BigDecimal target = number(row.getOrDefault("targetValue", 1));
        Map<String, Object> voucher = null;
        boolean eligible = false;
        String phase = rule == null ? switch (text(row.get("state"))) {
            case "ongoing" -> "IN_PROGRESS";
            case "upcoming" -> "NOT_STARTED";
            default -> "ENDED";
        } : rule.phase();
        if ("wheel".equals(kind)) {
            current = exists("SELECT EXISTS(SELECT 1 FROM nx_robot_wheel_spin WHERE user_id=? AND event_code=?)", user, code)
                    ? BigDecimal.ONE : BigDecimal.ZERO;
        } else if (rule != null && "referral".equals(kind) && rule.activated() != null) {
            target = number(rule.parameters().get("targetInvites"));
            current = BigDecimal.valueOf(referrals(user, rule, progressCutoff(rule)));
            eligible = current.compareTo(target) >= 0 && target.signum() > 0 && !"NOT_STARTED".equals(phase)
                    && (cutoff(rule).isAfter(now()) || activeAt(user, cutoff(rule)));
        } else if (rule != null && "onboarding".equals(kind) && rule.activated() != null) {
            target = number(rule.parameters().get("minRank"));
            int rank = onboardingRank(user, rule, progressCutoff(rule));
            current = BigDecimal.valueOf(Math.max(rank, 0));
            eligible = rank >= target.intValue() && !"NOT_STARTED".equals(phase);
        } else if (rule != null && "evt-black-friday".equals(code) && "IN_PROGRESS".equals(phase)) {
            voucher = eventVoucher(user, rule);
        } else if (rule != null && Set.of("discount", "seasonal", "regional").contains(kind) && rule.activated() != null) {
            current = purchaseVolume(user, rule, joined);
        } else if (rule != null && "boost".equals(kind) && rule.activated() != null) {
            current = db.queryForObject("""
                    SELECT COUNT(*) FROM nx_robot_event_claim WHERE user_id=? AND event_code=? AND claim_key LIKE 'CHECKIN:%'
                    """, BigDecimal.class, user, code);
        } else if (rule == null && !joined.isEmpty() && "IN_PROGRESS".equals(phase)) {
            current = legacyProgress(user, kind, joined.get("joined_at"));
            eligible = target.signum() > 0 && current.compareTo(target) >= 0;
        }
        String claimStatus = text(claim.get("status"));
        if ("QUALIFIED".equals(claimStatus)) {
            eligible = true;
            current = target;
        }
        String status = "CLAIMED".equals(claimStatus) ? "CLAIMED" : eligible ? "CLAIMABLE"
                : !joined.isEmpty() || ("wheel".equals(kind) && current.signum() > 0) ? "JOINED" : "AVAILABLE";
        if ("CLAIMED".equals(status)) eligible = false;
        if (rule != null) {
            row.put("state", switch (phase) { case "IN_PROGRESS" -> "ongoing"; case "NOT_STARTED" -> "upcoming"; default -> "ended"; });
            row.put("startsAt", iso(rule.start()));
            row.put("endsAt", iso(rule.end()));
            row.put("trackable", TRACKED.contains(kind));
            if (!H4EventEngine.usesAuthoredRewardName(kind, true, null, null)) {
                row.put("rewardType", "COMPOSITE");
                row.put("rewardAmount", 0);
            }
            row.put("rewardName", H4EventEngine.displayRewardName(kind, rule.parameters(), source.get("rewardType"), source.get("rewardAmount"),
                    text(source.get("rewardName")), locale));
        }
        if (rule == null && !joined.isEmpty()) {
            row.put("rewardType", joined.get("reward_type"));
            row.put("rewardAmount", joined.get("reward_amount"));
            row.putAll(presentation.legacyRewardDisplay(row));
        }
        row.put("userStatus", status);
        row.put("progressValue", current);
        row.put("targetValue", target);
        String reason = "CLAIMED".equals(status) ? "CLAIMED" : eligible ? "READY" : phase;
        if (voucher != null) reason = text(voucher.remove("reason"));
        return new Projection(row, !"DISABLED".equals(phase), status, eligible || voucher != null && "READY".equals(reason), reason, voucher);
    }

    private Map<String, Object> eventVoucher(long user, Rule rule) {
        String code = text(rule.parameters().get("voucherId"));
        var rows = (List<?>) vouchers.state(user).getData().get("vouchers");
        Map<?, ?> personal = rows.stream().filter(it -> it instanceof Map<?, ?> m && code.equals(m.get("voucherId")))
                .map(it -> (Map<?, ?>) it).findFirst().orElseGet(Map::of);
        String state = personal.isEmpty() ? "UNCLAIMED" : text(personal.get("grantStatus"));
        boolean claimable = flag(personal.get("claimable"));
        boolean usable = "AVAILABLE".equals(state);
        String reason = usable || claimable ? "READY" : switch (state) {
            case "USED" -> "VOUCHER_ALREADY_USED";
            case "EXPIRED" -> "VOUCHER_EXPIRED";
            default -> "VOUCHER_UNAVAILABLE";
        };
        return values("voucherId", code, "percent", personal.get("percentValue"), "applicableSkus", personal.containsKey("applicableSkus")
                ? personal.get("applicableSkus") : List.of(), "grantStatus", state, "claimable", claimable, "usable", usable,
                "singleSkuOnly", true, "singleUse", true, "claimSurface", "store", "reason", reason);
    }

    private BigDecimal legacyProgress(long user, String kind, Object joinedAt) {
        if ("referral".equals(kind)) return db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_account WHERE original_sponsor_id=? AND actual_created_at>=? AND enabled=1
                """, BigDecimal.class, user, joinedAt);
        if ("boost".equals(kind)) return db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_checkin WHERE user_id=? AND checked_at>=?
                """, BigDecimal.class, user, joinedAt);
        return db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE o.user_id=? AND o.source='PURCHASE' AND o.status='PAID' AND o.amount_usdt>0 AND p.paid_at>=?
                """, BigDecimal.class, user, joinedAt);
    }

    private long referrals(long user, Rule rule, LocalDateTime through) {
        return db.queryForObject("""
                WITH eligible AS (
                  SELECT a.id,a.actual_created_at FROM nx_robot_account a
                  JOIN nx_robot_quest_instance q ON q.user_id=a.id AND q.kind='DAY_ONE' AND q.period_key='REGISTRATION'
                  LEFT JOIN nx_robot_operation op ON op.id=(
                      SELECT last.id FROM nx_robot_operation last
                      WHERE last.user_id=a.id AND last.action='SPONSOR' AND last.created_at<=?
                      ORDER BY last.created_at DESC,last.id DESC LIMIT 1)
                  WHERE (CASE WHEN op.id IS NULL THEN a.original_sponsor_id
                    ELSE CAST(JSON_UNQUOTE(JSON_EXTRACT(op.after_value,'$.userId')) AS UNSIGNED) END)=?
                    AND a.id<>? AND a.actual_created_at>=? AND a.actual_created_at<? AND
                """ + ACTIVE_AT + """
                )
                SELECT COALESCE(MAX(window_count),0) FROM (
                  SELECT COUNT(invited.id) window_count FROM eligible seed
                  JOIN eligible invited ON invited.actual_created_at>=seed.actual_created_at
                    AND invited.actual_created_at<TIMESTAMPADD(DAY,?,seed.actual_created_at)
                  GROUP BY seed.id
                ) windows
                """, Long.class, local(through), user, user, local(effectiveStart(rule)), local(through), local(through),
                number(rule.parameters().get("windowDays")).intValueExact());
    }

    private int onboardingRank(long user, Rule rule, LocalDateTime through) {
        LocalDateTime end = local(through);
        var rows = db.query("""
                SELECT a.actual_created_at,COALESCE(MAX(CAST(SUBSTRING(r.rank_code,2) AS UNSIGNED)),0) rank_no
                FROM nx_robot_account a
                JOIN nx_robot_quest_instance q ON q.user_id=a.id AND q.kind='DAY_ONE' AND q.period_key='REGISTRATION'
                LEFT JOIN nx_robot_rank_change r ON r.user_id=a.id AND r.changed_at<=?
                  AND GREATEST(r.changed_at,?)<TIMESTAMPADD(DAY,?,a.actual_created_at)
                WHERE a.id=? AND a.actual_created_at IS NOT NULL AND a.actual_created_at<? AND
                """ + ACTIVE_AT + " GROUP BY a.id,a.actual_created_at",
                (r, i) -> r.getInt(2), end, local(effectiveStart(rule)), number(rule.parameters().get("windowDays")).intValueExact(),
                user, end, end);
        return rows.stream().findFirst().orElse(-1);
    }

    private BigDecimal purchaseVolume(long user, Rule rule, Map<String, Object> joined) {
        var since = local(effectiveStart(rule));
        if ("regional".equals(rule.kind())) {
            if (joined.isEmpty()) return BigDecimal.ZERO;
            var enrolled = date(joined.get("joined_at"));
            if (enrolled.isAfter(since)) since = enrolled;
        }
        String promotion = text(rule.parameters().get("promotionActivityId"));
        return db.queryForObject("""
                SELECT COALESCE(SUM(o.amount_usdt),0) FROM nx_robot_order o JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE o.user_id=? AND o.status='PAID' AND o.source='PURCHASE' AND p.paid_at>=? AND p.paid_at<?
                  AND (?='' OR EXISTS(SELECT 1 FROM nx_robot_promotion_quote q
                      WHERE q.order_no=o.order_no AND q.buyer_id=o.user_id AND q.activity_id=? AND q.status='ISSUED'))
                """, BigDecimal.class, user, since, local(progressCutoff(rule)), promotion, promotion);
    }

    /** Called after the original promotion receipt is written, in the robot payment transaction. */
    public void purchaseCompleted(long user, String order, LocalDateTime paidAt, BigDecimal paid) {
        if (paid.signum() <= 0) return;
        var committed = one("SELECT activity_id FROM nx_robot_promotion_quote WHERE order_no=? AND buyer_id=? AND status='ISSUED'", order, user);
        if (committed.isEmpty()) return;
        var time = utc(paidAt);
        for (String code : db.queryForList("""
                SELECT event_code FROM nx_growth_event_rule
                WHERE kind IN ('discount','seasonal') AND activated_at IS NOT NULL AND starts_at<=? AND ends_at>?
                ORDER BY event_code
                """, String.class, time, time)) {
            var rule = rule(code, true);
            if (rule == null || time.isBefore(effectiveStart(rule)) || !time.isBefore(cutoff(rule))) continue;
            var parameters = rule.parameters();
            long tickets = number(parameters.get("extraGenesisTickets")).longValueExact();
            if (tickets <= 0 || !text(committed.get("activity_id")).equals(text(parameters.get("promotionActivityId")))) continue;
            if (exists("SELECT EXISTS(SELECT 1 FROM nx_robot_event_claim WHERE user_id=? AND event_code=? AND claim_key=?)", user, code, order)) continue;
            if (!withinBudget(code, "tickets", BigDecimal.valueOf(tickets), number(parameters.get("ticketBudget")))) continue;
            raffle.grant(user, "H4_PROMOTION:" + code + ":" + order, order, tickets);
            saveClaim(user, code, order, values("rewardType", "GENESIS_TICKET", "quantity", tickets, "orderNo", order),
                    BigDecimal.ZERO, BigDecimal.ZERO, 0, tickets);
        }
    }

    public BigDecimal checkInReward(long user, LocalDate day, BigDecimal base) {
        var rule = rule("evt-weekend-double-nex", true);
        if (rule == null || !"IN_PROGRESS".equals(rule.phase())) return base;
        var parameters = rule.parameters();
        int weekday = clock.instant().atZone(ZoneId.of(text(parameters.get("timeZone")))).getDayOfWeek().getValue();
        if (!(parameters.get("weekdays") instanceof List<?> days) || days.stream().noneMatch(d -> number(d).intValue() == weekday)) return base;
        BigDecimal reward = base.multiply(number(parameters.get("multiplier"))).setScale(0, java.math.RoundingMode.DOWN);
        BigDecimal delta = reward.subtract(base);
        if (delta.signum() <= 0 || !withinBudget(rule.code(), "uvt", delta, number(parameters.get("budgetNex")))) return base;
        saveClaim(user, rule.code(), "CHECKIN:" + day, values("rewardType", "UVT", "rewardAmount", delta),
                delta, BigDecimal.ZERO, 0, 0);
        return reward;
    }

    @Scheduled(fixedDelayString = "${nexion.robot.event-delay-ms:60000}", scheduler = "robotEarningsTaskScheduler")
    public void settle() {
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        for (String code : db.queryForList("""
                SELECT r.event_code FROM nx_growth_event_rule r
                WHERE r.activated_at IS NOT NULL AND r.kind IN ('referral','onboarding','regional')
                  AND LEAST(r.ends_at,COALESCE(r.disabled_at,r.ends_at))<=?
                  AND NOT EXISTS(SELECT 1 FROM nx_robot_event_close c WHERE c.event_code=r.event_code)
                ORDER BY r.event_code
                """, String.class, now())) {
            run(transaction, code, () -> close(code));
        }
        for (var member : db.queryForList("SELECT event_code,user_id FROM nx_robot_event_region_result WHERE status='READY' ORDER BY event_code,user_id")) {
            String code = text(member.get("event_code"));
            run(transaction, code, () -> payRegion(code, number(member.get("user_id")).longValue()));
        }
        for (var viewer : db.queryForList("""
                SELECT n.event_code,n.user_id FROM nx_robot_event_reminder n JOIN nx_growth_event_rule r ON r.event_code=n.event_code
                JOIN nx_robot_account a ON a.id=n.user_id AND a.enabled=1
                WHERE n.notified_at IS NULL AND r.enabled=1 AND r.starts_at<=? AND r.ends_at>?
                """, now(), now())) {
            String code = text(viewer.get("event_code"));
            run(transaction, code, () -> notify(code, number(viewer.get("user_id")).longValue()));
        }
    }

    private void run(TransactionTemplate transaction, String code, Runnable work) {
        try {
            transaction.executeWithoutResult(status -> work.run());
        } catch (RuntimeException ex) {
            log.warn("Robot activity pending eventCode={}", code, ex);
        }
    }

    private void close(String code) {
        accounts.lockTopology();
        var rule = rule(code, true);
        if (rule == null || rule.activated() == null || cutoff(rule).isAfter(now())) return;
        if (db.update("""
                INSERT IGNORE INTO nx_robot_event_close(event_code,rule_revision,cutoff_at,rules_json,settled_at) VALUES(?,?,?,?,?)
                """, code, rule.revision(), local(cutoff(rule)), encode(rule.parameters()), local(now())) != 1) return;
        if ("regional".equals(rule.kind())) {
            settleRegions(rule);
            return;
        }
        var end = cutoff(rule);
        for (long user : db.queryForList("SELECT a.id FROM nx_robot_account a WHERE " + ACTIVE_AT + " ORDER BY a.id",
                Long.class, local(end))) {
            long goal = number(rule.parameters().getOrDefault("targetInvites", rule.parameters().get("minRank"))).longValue();
            long actual = "onboarding".equals(rule.kind()) ? onboardingRank(user, rule, end) : referrals(user, rule, end);
            if (goal <= 0 || actual < goal) continue;
            db.update("""
                    INSERT IGNORE INTO nx_robot_event_claim(user_id,event_code,claim_key,status,reward_json) VALUES(?,?,'ONCE','QUALIFIED',?)
                    """, user, code, encode(rule.parameters()));
        }
    }

    private void settleRegions(Rule rule) {
        var members = regionMembers(rule);
        var totals = new LinkedHashMap<String, BigDecimal>();
        for (var member : members) totals.merge(text(member.get("region")), number(member.get("volume")), BigDecimal::add);
        BigDecimal max = totals.values().stream().max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        var winners = members.stream().filter(m -> totals.get(text(m.get("region"))).compareTo(max) == 0).toList();
        var allocations = H4EventEngine.allocatePool(winners, number(rule.parameters().get("poolUsdt")));
        for (var member : winners) {
            long user = number(member.get("userId")).longValue();
            db.update("""
                    INSERT IGNORE INTO nx_robot_event_region_result(event_code,user_id,region_name,volume_usdt,reward_usdt)
                    VALUES(?,?,?,?,?)
                    """, rule.code(), user, member.get("region"), member.get("volume"), allocations.get(user));
        }
    }

    private List<Map<String, Object>> regionMembers(Rule rule) {
        return db.queryForList("""
                SELECT e.user_id userId,e.region_name region,SUM(o.amount_usdt) volume
                FROM nx_robot_event_participation e JOIN nx_robot_account a ON a.id=e.user_id
                JOIN nx_robot_order o ON o.user_id=e.user_id JOIN nx_robot_purchase p ON p.order_no=o.order_no
                WHERE e.event_code=? AND e.region_name IS NOT NULL AND o.source='PURCHASE' AND o.status='PAID'
                  AND p.paid_at>=GREATEST(e.joined_at,?) AND p.paid_at<? AND
                """ + ACTIVE_AT + " GROUP BY e.user_id,e.region_name HAVING SUM(o.amount_usdt)>0",
                rule.code(), local(effectiveStart(rule)), local(progressCutoff(rule)), local(progressCutoff(rule)));
    }

    private void payRegion(String code, long user) {
        accounts.lockTopology();
        accounts.lockActiveAccount(user);
        var result = one("""
                SELECT reward_usdt FROM nx_robot_event_region_result WHERE event_code=? AND user_id=? AND status='READY' FOR UPDATE
                """, code, user);
        if (result.isEmpty()) return;
        BigDecimal amount = number(result.get("reward_usdt"));
        if (amount.signum() > 0 && !coverageAvailable()) return;
        if (amount.signum() > 0) accounts.credit(user, amount, BigDecimal.ZERO, "EVENT_REWARD",
                "EVENTPOOL:" + user + ":" + ffdd.opsconsole.promotion.domain.PromotionValues.sha256(code));
        saveClaim(user, code, "ONCE", values("rewardType", "USDT", "rewardAmount", amount), BigDecimal.ZERO, amount, 0, 0);
        db.update("UPDATE nx_robot_event_region_result SET status='PAID' WHERE event_code=? AND user_id=? AND status='READY'", code, user);
    }

    private List<Map<String, Object>> results(String code, Rule rule) {
        if (rule == null || rule.activated() == null) return List.of();
        if (exists("SELECT EXISTS(SELECT 1 FROM nx_robot_event_close WHERE event_code=?)", code)) {
            return db.queryForList("""
                    SELECT region_name region,1 AS `rank`,SUM(volume_usdt) volume,SUM(reward_usdt) rewardAmount
                    FROM nx_robot_event_region_result WHERE event_code=? AND status='PAID' GROUP BY region_name ORDER BY region_name
                    """, code);
        }
        var totals = new java.util.TreeMap<String, BigDecimal>();
        for (var member : regionMembers(rule)) totals.merge(text(member.get("region")), number(member.get("volume")), BigDecimal::add);
        var ranks = new ArrayList<Map<String, Object>>();
        totals.entrySet().stream().sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                .forEach(v -> ranks.add(values("region", v.getKey(), "rank", ranks.size() + 1, "volume", v.getValue())));
        return ranks;
    }

    private Object poolReward(String code, long user) {
        return one("SELECT reward_usdt FROM nx_robot_event_region_result WHERE event_code=? AND user_id=? AND status='PAID'", code, user)
                .get("reward_usdt");
    }

    private void notify(String code, long user) {
        accounts.lockActiveAccount(user);
        var rule = rule(code, false);
        if (rule == null || !"IN_PROGRESS".equals(rule.phase())) return;
        var reminder = one("SELECT notified_at FROM nx_robot_event_reminder WHERE user_id=? AND event_code=? FOR UPDATE", user, code);
        if (reminder.isEmpty() || reminder.get("notified_at") != null) return;
        String locale = InterfaceLanguages.baseCode(accounts.appLanguage(user));
        var event = publication(code, locale, false);
        if (event == null) return;
        String cta = switch (locale) { case "zh" -> "查看活动"; case "vi" -> "Xem hoạt động"; default -> "View activity"; };
        db.update("""
                INSERT IGNORE INTO nx_robot_notification(user_id,source_key,kind,priority,title,body,cta_label,cta_href,created_at)
                VALUES(?,?,'nova_eventclaim','normal',?,?,?,?,?)
                """, user, "H4-REMINDER:" + code, text(event.get("title")), text(event.get("subtitle")), cta,
                "/pages/events/detail?id=" + code, local(now()));
        db.update("UPDATE nx_robot_event_reminder SET notified_at=? WHERE user_id=? AND event_code=?", local(now()), user, code);
    }

    private void saveClaim(long user, String code, String key, Map<String, Object> reward, BigDecimal uvt, BigDecimal usdt,
            int devices, long tickets) {
        db.update("""
                INSERT INTO nx_robot_event_claim(user_id,event_code,claim_key,status,reward_json,spent_uvt,spent_usdt,spent_devices,spent_tickets)
                VALUES(?,?,?,'CLAIMED',?,?,?,?,?) ON DUPLICATE KEY UPDATE status='CLAIMED',reward_json=VALUES(reward_json),
                    spent_uvt=VALUES(spent_uvt),spent_usdt=VALUES(spent_usdt),spent_devices=VALUES(spent_devices),spent_tickets=VALUES(spent_tickets)
                """, user, code, key, encode(reward), uvt, usdt, devices, tickets);
    }

    private boolean withinBudget(String code, String asset, BigDecimal amount, BigDecimal budget) {
        BigDecimal spent = db.queryForObject("SELECT COALESCE(SUM(spent_" + asset
                + "),0) FROM nx_robot_event_claim WHERE event_code=? AND status='CLAIMED' FOR UPDATE", BigDecimal.class, code);
        return amount.signum() >= 0 && spent.add(amount).compareTo(budget) <= 0;
    }

    private Map<String, Object> claimRow(long user, String code) {
        return one("SELECT status,reward_json FROM nx_robot_event_claim WHERE user_id=? AND event_code=? AND claim_key='ONCE'", user, code);
    }

    private Map<String, Object> participation(long user, String code) {
        return one("SELECT * FROM nx_robot_event_participation WHERE user_id=? AND event_code=?", user, code);
    }

    private Map<String, Object> publication(String code, String locale, boolean retired) {
        return (retired ? publications.deletedEventState(0L, locale, code) : publications.eventState(0L, locale))
                .stream().filter(m -> code.equals(m.get("eventCode"))).findFirst().orElse(null);
    }

    private Rule rule(String code, boolean lock) {
        var row = policy.find(code, lock);
        if (row == null) return null;
        var start = date(row.get("starts_at"));
        var end = date(row.get("ends_at"));
        boolean enabled = !isRetiredEvent(code) && flag(row.get("enabled"));
        String phase = !enabled || start == null || end == null ? "DISABLED"
                : now().isBefore(start) ? "NOT_STARTED" : now().isBefore(end) ? "IN_PROGRESS" : "ENDED";
        return new Rule(code, text(row.get("kind")), number(row.get("revision")).longValue(), phase, start, end,
                date(row.get("activated_at")), date(row.get("disabled_at")), policy.rules(row));
    }

    private LocalDateTime cutoff(Rule rule) { return rule.disabled() != null && rule.disabled().isBefore(rule.end()) ? rule.disabled() : rule.end(); }
    private LocalDateTime progressCutoff(Rule rule) { var end = cutoff(rule); return now().isBefore(end) ? now() : end; }
    private LocalDateTime effectiveStart(Rule rule) { return rule.activated().isAfter(rule.start()) ? rule.activated() : rule.start(); }
    private boolean activeAt(long user, LocalDateTime at) {
        return exists("SELECT EXISTS(SELECT 1 FROM nx_robot_account a WHERE a.id=? AND " + ACTIVE_AT + ")", user, local(at));
    }

    private String region(Rule rule) {
        for (Object item : (List<?>) rule.parameters().getOrDefault("regions", List.of())) {
            if (item instanceof Map<?, ?> group && group.get("countries") instanceof List<?> countries && countries.contains("VN")) {
                return text(group.get("name"));
            }
        }
        return null;
    }

    private String scope(String operation) {
        if (!Set.of("join", "claim", "reminder").contains(operation)) throw new BizException(422, "EVENT_COMMAND_OPERATION_UNSUPPORTED");
        return "EVENT_" + operation.toUpperCase(java.util.Locale.ROOT);
    }

    private String key(String raw, boolean optional) {
        if (!StringUtils.hasText(raw)) {
            if (optional) return null;
            throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        }
        String key = raw.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        return key;
    }

    private Map<String, Object> one(String sql, Object... arguments) {
        var rows = db.queryForList(sql, arguments);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private boolean exists(String sql, Object... arguments) { return Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, arguments)); }
    private boolean coverageAvailable() {
        var snapshot = coverage.snapshot();
        return snapshot != null && snapshot.reliable() && snapshot.coverageRatio() != null && snapshot.redlinePct() != null
                && !snapshot.redlineBreached();
    }

    private boolean flag(Object value) { return Boolean.TRUE.equals(value) || number(value).signum() > 0; }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private LocalDateTime local(LocalDateTime utc) { return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(StorageTime.ZONE).toLocalDateTime(); }
    private LocalDateTime utc(LocalDateTime local) { return local.atZone(StorageTime.ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime(); }
    private String iso(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC).toString(); }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Robot event result cannot be saved", ex);
        }
    }

    private Map<String, Object> decode(String value) {
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException ex) {
            throw new BizException(503, "EVENT_REWARD_INVALID");
        }
    }

    private record Rule(String code, String kind, long revision, String phase, LocalDateTime start, LocalDateTime end,
            LocalDateTime activated, LocalDateTime disabled, Map<String, Object> parameters) {}
    private record Projection(Map<String, Object> event, boolean enabled, String status, boolean eligible, String reason, Map<String, Object> voucher) {}
}
