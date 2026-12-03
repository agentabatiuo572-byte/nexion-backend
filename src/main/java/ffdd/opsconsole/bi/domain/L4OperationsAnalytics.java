package ffdd.opsconsole.bi.domain;

import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.StorageTime;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * L4 read model built only from schema-accepted A4 facts. It deliberately keeps
 * incomplete denominators as null instead of manufacturing operational rates.
 */
public final class L4OperationsAnalytics {
    private static final ZoneId STORAGE_ZONE = StorageTime.ZONE;
    private static final List<String> PHASES = List.of("P1", "P2", "P3", "P4", "P5", "P6");
    private static final Set<String> L4_EVENTS = Set.of(
            "device.purchase_completed", "device.first_yield_received", "device.locked", "device.retired",
            "earnings.credited", "quest.dispatched", "quest.completed", "daily.checkin",
            "referral.bound", "referral.invite_sent", "commission.paid", "checkout.completed",
            "auth.register_completed", "store.viewed", "app.dau", "phase.transitioned", "phase.dial_changed");
    private static final Set<String> ACTOR_EVENTS = Set.of(
            "device.purchase_completed", "quest.dispatched", "quest.completed", "daily.checkin",
            "referral.bound", "referral.invite_sent", "commission.paid", "checkout.completed",
            "auth.register_completed", "store.viewed", "app.dau");
    /** A4RuntimePolicyService.eventRetentionMonths lower bound; the minimum guaranteed history floor. */
    private static final int MIN_RETENTION_MONTHS = 13;

    private L4OperationsAnalytics() {
    }

    public static Map<String, Object> calculate(
            List<Map<String, Object>> source, String period, String phase, String from, String to) {
        return calculate(source, period, phase, from, to, LocalDateTime.now(STORAGE_ZONE));
    }

    static Map<String, Object> calculate(
            List<Map<String, Object>> source, String period, String phase, String from, String to,
            LocalDateTime now) {
        String normalizedPeriod = normalizePeriod(period);
        String normalizedPhase = normalizePhase(phase);
        Range range = range(normalizedPeriod, from, to, now);
        List<Fact> all = new ArrayList<>();
        Set<String> eventIds = new LinkedHashSet<>();
        int duplicateEventsIgnored = 0;
        if (source != null) {
            for (Map<String, Object> row : source) {
                Fact item = fact(row);
                if (item == null || !L4_EVENTS.contains(item.event())) {
                    throw new IllegalArgumentException("L4_EVENT_FACT_INVALID");
                }
                if (!eventIds.add(item.eventId())) {
                    duplicateEventsIgnored++;
                    continue;
                }
                all.add(item);
            }
        }
        all.sort(Comparator.comparing(Fact::ts));
        List<Fact> currentRows = all.stream()
                .filter(item -> !item.ts().isBefore(range.from()) && !item.ts().isAfter(range.to()))
                .toList();
        List<Fact> selected = currentRows.stream()
                .filter(item -> "ALL".equals(normalizedPhase) || normalizedPhase.equals(item.phase()))
                .toList();
        Range previousRange = range.previous();
        LocalDateTime historyStart = historyCoverageStart(now);
        boolean currentCovered = !range.from().isBefore(historyStart);
        boolean previousCovered = !previousRange.from().isBefore(historyStart);
        List<Fact> previousSelected = all.stream()
                .filter(item -> !item.ts().isBefore(previousRange.from()) && !item.ts().isAfter(previousRange.to()))
                .filter(item -> "ALL".equals(normalizedPhase) || normalizedPhase.equals(item.phase()))
                .toList();
        boolean comparisonAvailable = currentCovered && previousCovered
                && !selected.isEmpty() && !previousSelected.isEmpty();
        String comparisonReason = !currentCovered
                ? "CURRENT_WINDOW_OUTSIDE_RETENTION_FLOOR"
                : !previousCovered ? "PREVIOUS_WINDOW_OUTSIDE_RETENTION_FLOOR"
                : selected.isEmpty() ? "CURRENT_WINDOW_NO_FACTS"
                : previousSelected.isEmpty() ? "PREVIOUS_WINDOW_NO_FACTS" : null;

        long actorRequired = selected.stream().filter(item -> ACTOR_EVENTS.contains(item.event())).count();
        long actorPresent = selected.stream()
                .filter(item -> ACTOR_EVENTS.contains(item.event()) && hasText(item.actor()))
                .count();
        boolean actorComplete = actorRequired == actorPresent;
        double actorCoverage = actorRequired == 0 ? 100.0 : pct(actorPresent, actorRequired);

        // The trend table and the summary card render the same window, so they must
        // not disagree. The trend is the displayed authority for per-bucket completion
        // volume; the summary reports its total, making the two recomputable by
        // construction instead of by two independent derivations that can drift.
        List<Map<String, Object>> history = history(selected, normalizedPeriod);
        long completionVolume = history.stream()
                .mapToLong(row -> ((Number) row.get("tasksCompleted")).longValue())
                .sum();
        Map<String, Object> result = linked(
                "module", "L4",
                "available", !selected.isEmpty(),
                "period", linked(
                        "key", normalizedPeriod,
                        "label", periodLabel(normalizedPeriod),
                        "from", ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(range.from()).toString(),
                        "to", ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(range.to()).toString()),
                "phaseFilter", normalizedPhase,
                "device", device(selected),
                "tasks", tasks(selected, actorComplete, completionVolume, normalizedPeriod),
                "network", network(selected, actorComplete),
                "phaseEffect", phaseEffect(selected, events(currentRows, "app.dau"), actorComplete, normalizedPhase),
                "history", history,
                "comparison", comparison(previousSelected, previousRange, comparisonAvailable, comparisonReason, normalizedPeriod),
                "quality", linked(
                        "serverCanonical", true,
                        "sameActorRates", actorComplete,
                        "actorCoveragePct", actorCoverage,
                        "incompleteRatesAreNull", true,
                        "eventCount", selected.size(),
                        "duplicateEventsIgnored", duplicateEventsIgnored,
                        "businessTimeZone", ffdd.opsconsole.shared.config.BusinessCalendar.legacy().offsetLabel(),
                        "lateArrivalRule", "included_on_next_query"),
                "capabilities", linked(
                        "currentSnapshot", true,
                        "periodSlicing", true,
                        "customPeriod", true,
                        "phaseEffectHistory", true,
                        "networkTreeExport", true),
                "sources", List.of("A4 schema-accepted operational event stream", "E device/task facts", "F network facts", "H1 phase facts"));
        if (selected.isEmpty()) {
            result.put("degraded", linked(
                    "code", "L4_HISTORY_NOT_AVAILABLE",
                    "message", "所选周期没有可核验的运营事件，未生成比率或趋势。"));
        }
        return result;
    }

    /**
     * Previous same-length window from the already parsed A4 facts. Complete history requires both the
     * 400-day query bound and the explicit 13-month retention floor; the later bound is the safe start.
     * Empty windows are explicitly unavailable because they are not evidence of a true zero.
     */
    private static Map<String, Object> comparison(
            List<Fact> previousSelected, Range previousRange, boolean available, String reason, String period) {
        var calendar = ffdd.opsconsole.shared.config.BusinessCalendar.legacy();
        Map<String, Object> block = linked(
                "available", available,
                "reason", reason,
                "previousPeriod", linked(
                        "from", calendar.dateAtStorage(previousRange.from()).toString(),
                        "to", calendar.dateAtStorage(previousRange.to()).toString(),
                        "fromAt", previousRange.from().toString(),
                        "toAt", previousRange.to().toString()));
        if (!available) {
            block.put("device", null);
            block.put("tasks", null);
            block.put("network", null);
            block.put("quality", null);
            block.put("excludedSnapshots", excludedSnapshots());
            return block;
        }

        long actorRequired = previousSelected.stream().filter(item -> ACTOR_EVENTS.contains(item.event())).count();
        long actorPresent = previousSelected.stream()
                .filter(item -> ACTOR_EVENTS.contains(item.event()) && hasText(item.actor()))
                .count();
        boolean actorComplete = actorRequired == actorPresent;
        double actorCoverage = actorRequired == 0 ? 100.0 : pct(actorPresent, actorRequired);
        List<Map<String, Object>> previousHistory = history(previousSelected, period);
        long completionVolume = previousHistory.stream()
                .mapToLong(row -> ((Number) row.get("tasksCompleted")).longValue())
                .sum();
        Map<String, Object> deviceSummary = summary(device(previousSelected));
        Map<String, Object> taskSummary = summary(tasks(previousSelected, actorComplete, completionVolume, period));
        Map<String, Object> networkSummary = summary(network(previousSelected, actorComplete));

        block.put("device", linked("summary", linked(
                "periodPurchasedDevices", deviceSummary.get("periodPurchasedDevices"),
                "periodRetiredDevices", deviceSummary.get("periodRetiredDevices"),
                "periodLockedDevices", deviceSummary.get("periodLockedDevices"),
                "periodFirstYieldDevices", deviceSummary.get("periodFirstYieldDevices"),
                "dailyYieldUsdt", deviceSummary.get("dailyYieldUsdt"),
                "dailyYieldNex", deviceSummary.get("dailyYieldNex"),
                "degradationLossUsdt", deviceSummary.get("degradationLossUsdt"))));
        block.put("tasks", linked("summary", linked(
                "dispatched", taskSummary.get("dispatched"),
                "completed", taskSummary.get("completed"),
                "acceptanceRate", taskSummary.get("acceptanceRate"),
                "checkinActive", taskSummary.get("checkinActive"))));
        block.put("network", linked("summary", networkSummary));
        block.put("quality", linked(
                "sameActorRates", actorComplete,
                "actorCoveragePct", actorCoverage,
                "incompleteRatesAreNull", true));
        block.put("excludedSnapshots", excludedSnapshots());
        return block;
    }

    private static List<Map<String, Object>> excludedSnapshots() {
        return List.of(
                linked("field", "device.summary.activeDevices",
                        "reason", "current live DB snapshot, not a historical A4 event fact"),
                linked("field", "tasks.summary.queueSaturation",
                        "reason", "latest event snapshot, not a window flow"),
                linked("field", "liveFacts",
                        "reason", "current live DB counts, not historical event facts"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> section) {
        return (Map<String, Object>) section.get("summary");
    }

    private static LocalDateTime historyCoverageStart(LocalDateTime now) {
        var calendar = ffdd.opsconsole.shared.config.BusinessCalendar.legacy();
        LocalDateTime queryStart = calendar.storageStart(calendar.dateAtStorage(now).minusDays(400));
        LocalDateTime retentionStart = now.minusMonths(MIN_RETENTION_MONTHS);
        return retentionStart.isAfter(queryStart) ? retentionStart : queryStart;
    }

    private static Map<String, Object> device(List<Fact> rows) {
        List<Fact> purchases = events(rows, "device.purchase_completed");
        List<Fact> earnings = events(rows, "earnings.credited");
        long purchased = distinctKey(purchases, Fact::deviceId);
        long retired = distinctKey(events(rows, "device.retired"), Fact::deviceId);
        long locked = distinctKey(events(rows, "device.locked"), Fact::deviceId);
        BigDecimal yieldUsdt = sum(earnings, Fact::amountUsdt);
        BigDecimal yieldNex = sum(earnings, Fact::amountNex);
        BigDecimal degradationLoss = earnings.stream()
                .map(item -> positive(item.baselineUsdt().subtract(item.amountUsdt())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return linked(
                "summary", linked(
                        "periodPurchasedDevices", purchased,
                        "periodRetiredDevices", retired,
                        "periodLockedDevices", locked,
                        "periodFirstYieldDevices", distinctKey(events(rows, "device.first_yield_received"), Fact::deviceId),
                        "dailyYieldUsdt", decimal(yieldUsdt),
                        "dailyYieldNex", decimal(yieldNex),
                        "degradationLossUsdt", decimal(degradationLoss)),
                "byGeneration", distribution(purchases, Fact::generation),
                "byModel", distribution(purchases, Fact::model),
                "degradation", degradation(earnings));
    }

    private static Map<String, Object> tasks(
            List<Fact> rows, boolean actorComplete, long completionVolume, String period) {
        List<Fact> dispatched = events(rows, "quest.dispatched");
        List<Fact> completed = events(rows, "quest.completed");
        boolean keysComplete = merge(dispatched, completed).stream()
                .allMatch(item -> hasText(item.actor()) && hasText(item.questKey()));
        // 派发实例身份复用既有可证实的事实身份:每条派发事实(一条 nx_user_event_quest 行)
        // 的 eventId 就是一次真实派发实例,分母按它计数;不再按 actor+任务码 firstTimes 合并,
        // 同一用户同任务码跨周期的多条派发各算一个独立实例。
        Map<String, List<Fact>> dispatchesByKey = new LinkedHashMap<>();
        for (Fact item : dispatched) {
            dispatchesByKey.computeIfAbsent(taskKey(item), ignored -> new ArrayList<>()).add(item);
        }
        long dispatchedCount = distinctKey(dispatched, Fact::eventId);
        // 「完成量」与「周期趋势」同源同式：两者都读窗口内 quest.completed 的完成实例。
        // 派发-完成 join 只用于判定承接率分母是否可用，绝不能反过来把完成量压成 0：
        // quest.dispatched 当前没有生产方，若以 join 结果作完成量，汇总会恒为 0，
        // 而同一窗口的趋势表仍显示真实完成数，形成两个互相矛盾的权威值。
        boolean orderedJoin = actorComplete && keysComplete && dispatchedCount > 0;
        // L4-BE-09: 承接率分子只统计与派发实例(actor+任务)匹配的完成,分子分母同一批任务实例;
        // 无派发事实时承接率不可用。完成量/趋势仍读全部 quest.completed。
        // L4-BE-12: 完成必须晚于该实例的派发,同一实例的多条完成只计一次,分子因此不自造超过分母。
        // 完成端只带 actor+任务码、没有派发实例号:同一键在窗口内有多条派发时无法证明完成属于
        // 哪一条实例(跨周期),这类歧义组保留各自的真实派发在分母里,承接率报不可用,不合并实例。
        Set<String> completedInstances = new LinkedHashSet<>();
        boolean ambiguousCompletions = false;
        long unmatchedCompletions = 0;
        if (orderedJoin) {
            for (Fact item : completed) {
                List<Fact> instances = dispatchesByKey.get(taskKey(item));
                if (instances == null || instances.isEmpty()) {
                    unmatchedCompletions++;
                    continue;
                }
                if (instances.size() > 1) {
                    ambiguousCompletions = true;
                    continue;
                }
                if (item.ts().isAfter(instances.get(0).ts())) {
                    completedInstances.add(taskKey(item));
                } else {
                    unmatchedCompletions++;
                }
            }
        }
        // 窗口里确有完成却对不上派发实例(如两批事实代码空间不同)、或存在无法归属的歧义组时,
        // 0% 或任何百分比都不是可证明的值;按平台既有口径把承接率报为不可用(null),不把未知记 0。
        boolean rateProvable = orderedJoin && !ambiguousCompletions
                && (!completedInstances.isEmpty() || unmatchedCompletions == 0);
        long matchedCompletions = completedInstances.size();
        return linked(
                "summary", linked(
                        "dispatched", dispatchedCount,
                        "completed", completionVolume,
                        "acceptanceRate", rateProvable ? pct(matchedCompletions, dispatchedCount) : null,
                        "queueSaturation", saturation(rows),
                        "checkinActive", distinctActors(events(rows, "daily.checkin")),
                        "orderedTaskJoin", rateProvable),
                "byTier", distribution(completionInstances(rows, period), Fact::tier));
    }

    /**
     * The single completion derivation shared by the trend table and the summary card: one completion
     * instance per (actor, task) inside each time bucket, so the trend's per-bucket counts sum exactly
     * to the summary's completion volume. Two independent derivations could drift and contradict.
     */
    private static List<Fact> completionInstances(List<Fact> rows, String period) {
        Map<String, List<Fact>> buckets = new TreeMap<>();
        for (Fact item : events(rows, "quest.completed")) {
            buckets.computeIfAbsent(bucket(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(item.ts()), period), ignored -> new ArrayList<>()).add(item);
        }
        List<Fact> result = new ArrayList<>();
        for (List<Fact> facts : buckets.values()) {
            Map<String, Fact> firstByKey = new LinkedHashMap<>();
            for (Fact item : facts) {
                firstByKey.putIfAbsent(taskKey(item), item);
            }
            result.addAll(firstByKey.values());
        }
        return result;
    }

    private static Double saturation(List<Fact> rows) {
        Double saturation = rows.stream()
                .filter(item -> item.queueSaturation() != null)
                .max(Comparator.comparing(Fact::ts))
                .map(Fact::queueSaturation)
                .orElse(null);
        return saturation == null ? null : round(saturation);
    }

    private static Map<String, Object> network(List<Fact> rows, boolean actorComplete) {
        List<Fact> holders = events(rows, "device.purchase_completed");
        List<Fact> invites = events(rows, "referral.invite_sent");
        List<Fact> referrals = events(rows, "referral.bound");
        List<Fact> commissions = events(rows, "commission.paid");
        List<Fact> networkCommissions = commissions.stream()
                .filter(item -> "network".equalsIgnoreCase(item.tier()))
                .toList();
        boolean networkAttributionComplete = networkCommissions.stream()
                .allMatch(item -> hasText(item.sourceActor()));
        Set<String> referredActors = actorSet(referrals);
        long triggered = orderedSourceActors(referrals, networkCommissions).size();
        long holderActors = distinctActors(holders);
        long inviteActors = orderedActors(holders, invites).size();
        Set<String> referredBeforeCheckout = orderedActors(referrals, events(rows, "checkout.completed"));
        BigDecimal gmv = events(rows, "checkout.completed").stream()
                .filter(item -> referredBeforeCheckout.contains(item.actor()))
                .map(Fact::amountUsdt)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return linked(
                "summary", linked(
                        "directRefs", referredActors.size(),
                        "commissionEvents", commissions.size(),
                        "commissionPaidUsdt", decimal(sum(commissions, Fact::amountUsdt)),
                        "teamGmvUsdt", decimal(gmv),
                        "promotionRate", actorComplete && holderActors > 0 ? pct(inviteActors, holderActors) : null,
                        "commissionTriggerRate", actorComplete && networkAttributionComplete && !referredActors.isEmpty()
                                ? pct(triggered, referredActors.size()) : null),
                "teamSizeDist", numericDistribution(referrals, Fact::teamSize),
                "vRankDist", distribution(merge(referrals, commissions), Fact::vRank),
                "commissionStructure", distribution(commissions, Fact::tier));
    }

    private static List<Map<String, Object>> phaseEffect(
            List<Fact> rows, List<Fact> activity, boolean actorComplete, String phaseFilter) {
        boolean retentionActorsComplete = actorComplete && activity.stream().allMatch(fact -> hasText(fact.actor()));
        List<Map<String, Object>> result = new ArrayList<>();
        Double previousConversion = null;
        List<String> phases = "ALL".equals(phaseFilter) ? PHASES : List.of(phaseFilter);
        for (String phase : phases) {
            List<Fact> phaseRows = rows.stream().filter(item -> phase.equals(item.phase())).toList();
            List<Fact> registrations = events(phaseRows, "auth.register_completed");
            List<Fact> activeFacts = events(phaseRows, "app.dau");
            List<Fact> storeFacts = events(phaseRows, "store.viewed");
            List<Fact> buyerFacts = events(phaseRows, "checkout.completed");
            long registered = distinctActors(registrations);
            long active = distinctActors(activeFacts);
            long store = distinctActors(storeFacts);
            long retained = returningActors(registrations, activity).size();
            long converted = orderedActors(storeFacts, buyerFacts).size();
            Double retention = retentionActorsComplete && registered > 0 ? pct(retained, registered) : null;
            Double conversion = actorComplete && store > 0 ? pct(converted, store) : null;
            Double step = conversion == null || previousConversion == null ? null : round(conversion - previousConversion);
            result.add(linked(
                    "phase", phase,
                    "activeUsers", active,
                    "retentionRate", retention,
                    "conversionRate", conversion,
                    "yieldUsdt", decimal(sum(events(phaseRows, "earnings.credited"), Fact::amountUsdt)),
                    "transitionCount", events(phaseRows, "phase.transitioned").size(),
                    "dialChangeCount", events(phaseRows, "phase.dial_changed").size(),
                    "conversionStepPct", step));
            previousConversion = conversion;
        }
        return result;
    }

    private static List<Map<String, Object>> history(List<Fact> rows, String period) {
        Map<String, List<Fact>> buckets = new TreeMap<>();
        for (Fact row : rows) {
            String key = bucket(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(row.ts()), period);
            buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        buckets.forEach((key, facts) -> result.add(linked(
                "bucket", key,
                "devicePurchases", distinctKey(events(facts, "device.purchase_completed"), Fact::deviceId),
                "deviceRetirements", distinctKey(events(facts, "device.retired"), Fact::deviceId),
                "yieldUsdt", decimal(sum(events(facts, "earnings.credited"), Fact::amountUsdt)),
                "tasksCompleted", completionInstances(facts, period).size(),
                "directRefs", distinctKey(events(facts, "referral.bound"), Fact::actor),
                "commissionPaidUsdt", decimal(sum(events(facts, "commission.paid"), Fact::amountUsdt)))));
        return result;
    }

    private static String bucket(LocalDate date, String period) {
        if ("month".equals(period) || "custom".equals(period)) {
            LocalDate monday = date.minusDays(date.getDayOfWeek().getValue() - 1L);
            return monday.toString();
        }
        return date.toString();
    }

    private static List<Map<String, Object>> degradation(List<Fact> rows) {
        Map<String, List<Fact>> grouped = new TreeMap<>();
        for (Fact row : rows) {
            String key = row.degradationRate() == null ? "未标注" : round(row.degradationRate()) + "%";
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        grouped.forEach((key, values) -> result.add(linked(
                "band", key,
                "events", values.size(),
                "actualUsdt", decimal(sum(values, Fact::amountUsdt)),
                "lossUsdt", decimal(values.stream()
                        .map(item -> positive(item.baselineUsdt().subtract(item.amountUsdt())))
                        .reduce(BigDecimal.ZERO, BigDecimal::add)))));
        return result;
    }

    private static List<Map<String, Object>> distribution(List<Fact> rows, TextValue value) {
        Map<String, Long> grouped = new TreeMap<>();
        for (Fact row : rows) {
            String key = hasText(value.apply(row)) ? value.apply(row).trim() : "未标注";
            grouped.merge(key, 1L, Long::sum);
        }
        return grouped.entrySet().stream()
                .map(entry -> linked("key", entry.getKey(), "count", entry.getValue()))
                .toList();
    }

    private static List<Map<String, Object>> numericDistribution(List<Fact> rows, NumericValue value) {
        Map<String, Long> grouped = new TreeMap<>();
        for (Fact row : rows) {
            Double number = value.apply(row);
            String key = number == null ? "未标注" : number < 10 ? "1-9" : number < 50 ? "10-49" : number < 200 ? "50-199" : "200+";
            grouped.merge(key, 1L, Long::sum);
        }
        return grouped.entrySet().stream().map(entry -> linked("key", entry.getKey(), "count", entry.getValue())).toList();
    }

    private static List<Fact> merge(List<Fact> first, List<Fact> second) {
        List<Fact> result = new ArrayList<>(first);
        result.addAll(second);
        return result;
    }

    private static List<Fact> events(List<Fact> rows, String event) {
        return rows.stream().filter(item -> event.equals(item.event())).toList();
    }

    private static long distinctActors(List<Fact> rows) {
        return actorSet(rows).size();
    }

    private static Set<String> actorSet(List<Fact> rows) {
        Set<String> result = new LinkedHashSet<>();
        rows.stream().map(Fact::actor).filter(L4OperationsAnalytics::hasText).forEach(result::add);
        return result;
    }

    private static long distinctKey(List<Fact> rows, TextValue value) {
        Set<String> result = new LinkedHashSet<>();
        rows.forEach(item -> result.add(hasText(value.apply(item)) ? value.apply(item) : item.eventId()));
        return result.size();
    }

    private static String taskKey(Fact fact) {
        return fact.actor() + "|" + fact.questKey();
    }

    private static Map<String, LocalDateTime> firstTimes(List<Fact> rows, TextValue keyValue) {
        Map<String, LocalDateTime> result = new LinkedHashMap<>();
        for (Fact item : rows) {
            String key = keyValue.apply(item);
            if (!hasText(key)) continue;
            result.merge(key, item.ts(), (left, right) -> left.isBefore(right) ? left : right);
        }
        return result;
    }

    private static Set<String> returningActors(List<Fact> registrations, List<Fact> activity) {
        var calendar = BusinessCalendar.legacy();
        Map<String, LocalDateTime> starts = firstTimes(registrations, Fact::actor);
        Set<String> result = new LinkedHashSet<>();
        for (Fact item : activity) {
            LocalDateTime start = starts.get(item.actor());
            if (start != null && calendar.dateAtStorage(item.ts()).isAfter(calendar.dateAtStorage(start))) {
                result.add(item.actor());
            }
        }
        return result;
    }

    private static Set<String> orderedActors(List<Fact> prerequisite, List<Fact> consequence) {
        Map<String, LocalDateTime> starts = firstTimes(prerequisite, Fact::actor);
        Set<String> result = new LinkedHashSet<>();
        for (Fact item : consequence) {
            LocalDateTime start = starts.get(item.actor());
            if (start != null && item.ts().isAfter(start)) result.add(item.actor());
        }
        return result;
    }

    private static Set<String> orderedSourceActors(List<Fact> prerequisite, List<Fact> consequence) {
        Map<String, LocalDateTime> starts = firstTimes(prerequisite, Fact::actor);
        Set<String> result = new LinkedHashSet<>();
        for (Fact item : consequence) {
            LocalDateTime start = starts.get(item.sourceActor());
            if (start != null && item.ts().isAfter(start)) result.add(item.sourceActor());
        }
        return result;
    }

    private static BigDecimal sum(List<Fact> rows, DecimalValue value) {
        return rows.stream().map(value::apply).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static Fact fact(Map<String, Object> row) {
        if (row == null) return null;
        LocalDateTime ts = timestamp(row.get("eventTs"));
        String event = text(row.get("eventName"));
        String eventId = text(row.get("eventId"));
        String actor = text(row.get("actorId"));
        BigDecimal amountUsdt = money(row.get("amountUsdt"));
        BigDecimal amountNex = money(row.get("amountNex"));
        BigDecimal baselineUsdt = money(row.get("baselineUsdt"));
        Double degradationRate = number(row.get("degradationRate"));
        Double queueSaturation = number(row.get("queueSaturation"));
        if (ts == null || !hasText(event) || !hasText(eventId)
                || (ACTOR_EVENTS.contains(event) && !hasText(actor))
                || amountUsdt == null || amountNex == null || baselineUsdt == null
                || amountUsdt.signum() < 0 || amountNex.signum() < 0 || baselineUsdt.signum() < 0
                || (degradationRate != null && (degradationRate < 0 || degradationRate > 100))
                || (queueSaturation != null && (queueSaturation < 0 || queueSaturation > 100))) {
            return null;
        }
        return new Fact(
                event, ts, eventId, actor, text(row.get("sourceActorId")),
                upper(row.get("phase"), "UNASSIGNED"), text(row.get("cohort")), text(row.get("locale")),
                text(row.get("refCode")), text(row.get("deviceId")), text(row.get("model")),
                text(row.get("generation")), text(row.get("status")), text(row.get("tier")),
                text(row.get("questKey")), text(row.get("relationshipKey")),
                text(row.get("vRank")), number(row.get("teamSize")), amountUsdt,
                amountNex, baselineUsdt, degradationRate, queueSaturation);
    }

    private static LocalDateTime timestamp(Object value) {
        if (value instanceof LocalDateTime dateTime) return dateTime;
        if (value instanceof Timestamp timestamp) return timestamp.toLocalDateTime();
        if (value == null) return null;
        try {
            return LocalDateTime.parse(String.valueOf(value).replace(' ', 'T'));
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Range range(String period, String from, String to, LocalDateTime now) {
        if ("custom".equals(period)) {
            LocalDate start = parseDate(from);
            LocalDate end = parseDate(to);
            if (start == null || end == null || start.isAfter(end)
                    || end.isAfter(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now))
                    || ChronoUnit.DAYS.between(start, end) > 399) {
                throw new IllegalArgumentException("L4_CUSTOM_RANGE_INVALID");
            }
            // R-1: custom dates are business dates; bounds are storage-zone timestamps.
            long days = ChronoUnit.DAYS.between(start, end) + 1;
            return new Range(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(start),
                    ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(end.plusDays(1)).minusNanos(1), days);
        }
        long days = "day".equals(period) ? 1 : "month".equals(period) ? 30 : 7;
        return new Range(now.minusDays(days), now, days);
    }

    private static LocalDate parseDate(String value) {
        try {
            return hasText(value) ? LocalDate.parse(value.trim()) : null;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String normalizePeriod(String value) {
        String normalized = text(value).toLowerCase(Locale.ROOT);
        if (!Set.of("day", "week", "month", "custom").contains(normalized)) {
            throw new IllegalArgumentException("L4_PERIOD_INVALID");
        }
        return normalized;
    }

    private static String normalizePhase(String value) {
        String normalized = upper(value, "ALL");
        if (!"ALL".equals(normalized) && !PHASES.contains(normalized)) {
            throw new IllegalArgumentException("L4_PHASE_INVALID");
        }
        return normalized;
    }

    private static String periodLabel(String period) {
        return switch (period) {
            case "day" -> "近 24 小时";
            case "month" -> "近 30 天";
            case "custom" -> "自定义周期";
            default -> "近 7 天";
        };
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String upper(Object value, String fallback) {
        String text = text(value);
        return text.isEmpty() ? fallback : text.toUpperCase(Locale.ROOT);
    }

    private static BigDecimal money(Object value) {
        try {
            return value == null || String.valueOf(value).isBlank() ? BigDecimal.ZERO : new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Double number(Object value) {
        try {
            if (value == null || String.valueOf(value).isBlank()) return null;
            double number = Double.parseDouble(String.valueOf(value));
            return Double.isFinite(number) ? number : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static BigDecimal positive(BigDecimal value) {
        return value.signum() > 0 ? value : BigDecimal.ZERO;
    }

    private static double decimal(BigDecimal value) {
        return value.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().doubleValue();
    }

    private static double pct(long numerator, long denominator) {
        return denominator == 0 ? 0.0 : round(numerator * 100.0 / denominator);
    }

    private static double round(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, Object> linked(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i + 1 < values.length; i += 2) result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    private record Range(LocalDateTime from, LocalDateTime to, long days) {
        private Range previous() {
            return new Range(from.minusDays(days), from.minusNanos(1), days);
        }
    }

    private record Fact(
            String event, LocalDateTime ts, String eventId, String actor, String sourceActor, String phase, String cohort,
            String locale, String refCode, String deviceId, String model, String generation, String status,
            String tier, String questKey, String relationshipKey, String vRank, Double teamSize, BigDecimal amountUsdt, BigDecimal amountNex,
            BigDecimal baselineUsdt, Double degradationRate, Double queueSaturation) {
    }

    @FunctionalInterface
    private interface TextValue {
        String apply(Fact fact);
    }

    @FunctionalInterface
    private interface NumericValue {
        Double apply(Fact fact);
    }

    @FunctionalInterface
    private interface DecimalValue {
        BigDecimal apply(Fact fact);
    }
}
