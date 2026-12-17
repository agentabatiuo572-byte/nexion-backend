package ffdd.opsconsole.bi.domain;

import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.StorageTime;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** L1 pure read-model calculator over schema-accepted A4 KPI event facts. */
public final class L1KpiAnalytics {
    private static final ZoneId BUSINESS_ZONE = StorageTime.ZONE;
    private static final int MINIMUM_SAMPLE_SIZE = 5;
    public static final List<Integer> KPI_IDS = List.of(1, 2, 3, 4, 5, 7, 8);
    private static final List<Integer> REGISTRATION_COHORT_KPI_IDS = List.of(1, 2, 3, 4, 5, 7);
    private static final String DAU_NOT_COLLECTED = "DAU_NOT_COLLECTED";
    private static final List<String> COLORS = List.of(
            "#2dd4bf", "#60a5fa", "#818cf8", "#c084fc",
            "#f472b6", "#f59e0b", "#84cc16");

    private L1KpiAnalytics() {
    }

    /** R-1: business calendar date of a storage-zone timestamp. */
    private static LocalDate businessDay(LocalDateTime storageTime) { return ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(storageTime); }

    /** Calendar boundary shared by L1 reads and export selection validation. */
    public static LocalDate businessDate(Instant instant) {
        return ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAt(instant);
    }

    public static Map<String, Object> calculate(
            List<Map<String, Object>> rawRows,
            String window,
            String cohort,
            String phase,
            String locale,
            String ref) {
        return calculate(rawRows, window, cohort, phase, locale, ref, 90);
    }

    public static Map<String, Object> calculate(
            List<Map<String, Object>> rawRows,
            String window,
            String cohort,
            String phase,
            String locale,
            String ref,
            int day0WindowSeconds) {
        LocalDate collectionFrom = firstFullCollectionDay(facts(rawRows));
        return calculate(rawRows, window, cohort, phase, locale, ref, day0WindowSeconds, collectionFrom);
    }

    public static Map<String, Object> calculate(
            List<Map<String, Object>> rawRows, String window, String cohort, String phase, String locale, String ref,
            int day0WindowSeconds, LocalDate collectionFrom) {
        return calculateWindow(rawRows, readWindow(window), cohort, phase, locale, ref, day0WindowSeconds, collectionFrom);
    }

    public static Map<String, Object> calculateWindow(
            List<Map<String, Object>> rawRows, WindowRange range, String cohort, String phase, String locale, String ref,
            int day0WindowSeconds, LocalDate collectionFrom) {
        if (day0WindowSeconds < 30 || day0WindowSeconds > 600) {
            throw new IllegalArgumentException("A4_DAY0_POLICY_INVALID");
        }
        String normalizedWindow = range.label();
        LocalDateTime from = range.from();
        LocalDateTime end = range.to();
        EventIndex all = EventIndex.of(facts(rawRows));
        Predicate<EventFact> dimensions = dimensions(cohort, phase, locale, ref);
        LocalDateTime previousFrom = range.previousFrom();

        List<KpiSpec> specs = specs(day0WindowSeconds);
        List<Map<String, Object>> kpis = new ArrayList<>();
        Map<String, Object> plain = new LinkedHashMap<>();
        Map<String, Object> ext = new LinkedHashMap<>();
        for (KpiSpec spec : specs) {
            KpiValue current = value(spec.id(), all, from, end, dimensions, day0WindowSeconds, collectionFrom);
            KpiValue previous = value(spec.id(), all, previousFrom, from, dimensions, day0WindowSeconds, collectionFrom);
            Trend spark = spark(spec.id(), all, from, end, dimensions, day0WindowSeconds, collectionFrom);
            Double currentValue = current.visibleValue();
            Double previousValue = previous.visibleValue();
            boolean suppressed = current.suppressed();
            boolean showCounts = !suppressed && !DAU_NOT_COLLECTED.equals(current.reason());
            Long numerator = showCounts ? current.numerator() : null;
            Long denominator = showCounts ? current.denominator() : null;
            kpis.add(linked(
                    "n", spec.id(), "kpiId", String.valueOf(spec.id()), "name", spec.name(),
                    "value", currentValue, "target", spec.target(), "unit", spec.unit(),
                    "dir", spec.direction(), "band", spec.band(), "status", suppressed ? "SUPPRESSED" : status(spec, currentValue),
                    "available", currentValue != null, "unavailableReason", suppressed ? null : current.reason(),
                    "suppressed", suppressed, "previousSuppressed", previous.suppressed(),
                    "momDelta", delta(currentValue, previousValue), "cohort", defaultText(cohort, "全部 cohort"),
                    "vis", spec.maturity(), "spark", spark.values(), "sparkSuppressed", spark.suppressed(),
                    "sparkUnavailableReasons", spark.reasons(),
                    "numerator", numerator,
                    "denominator", denominator,
                    "kpiSpec", spec.formula()));
            plain.put(String.valueOf(spec.id()), spec.plain());
            ext.put(String.valueOf(spec.id()), linked(
                    "fx", spec.formula(), "fxBold", spec.events(),
                    "num", Objects.toString(numerator, null),
                    "den", Objects.toString(denominator, null),
                    "delta", deltaLabel(currentValue, previousValue),
                    "note", suppressed ? "样本过小" : currentValue == null ? unavailableMessage(current.reason()) : spec.note(),
                    "jump", spec.jumps()));
        }
        return linked(
                "module", "L1", "window", normalizedWindow,
                "filters", linked("cohort", emptyToNull(cohort), "phase", emptyToNull(phase),
                        "locale", emptyToNull(locale), "ref", emptyToNull(ref)),
                "kpis", kpis, "weeks", sparkLabels(from, end),
                "phaseSwitchIndex", phaseSwitchIndex(all.ordered().stream()
                        .filter(event -> within(event, from, end))
                        .filter(dimensions)
                        .toList(), from, end),
                "kpiColors", COLORS, "kpiPlain", plain, "kpiExt", ext,
                "capabilities", linked("sevenKpis", true, "drilldown", true, "trend", true,
                        "incompleteRatesAreNull", true),
                "sources", List.of("nx_event_outbox", "nx_event_schema_registry"));
    }

    public static Map<String, Object> calculateRegistrationCohorts(List<Map<String, Object>> rawEventRows,
            List<Map<String, Object>> registrationRows, L1RegistrationCohortQuery query, int day0WindowSeconds) {
        LocalDate collectionFrom = firstFullCollectionDay(registrationCohortFacts(rawEventRows));
        return calculateRegistrationCohorts(rawEventRows, registrationRows, query, day0WindowSeconds, collectionFrom);
    }

    public static Map<String, Object> calculateRegistrationCohorts(List<Map<String, Object>> rawEventRows,
            List<Map<String, Object>> registrationRows, L1RegistrationCohortQuery query, int day0WindowSeconds,
            LocalDate collectionFrom) {
        if (day0WindowSeconds < 30 || day0WindowSeconds > 600) {
            throw new IllegalStateException("A4_DAY0_POLICY_INVALID");
        }
        NavigableMap<Instant, CohortBucket> buckets = new TreeMap<>();
        for (L1RegistrationCohortQuery.Bucket bucket : query.buckets()) {
            buckets.put(bucket.selectedFrom(), new CohortBucket(bucket, new CohortTally()));
        }
        Map<String, CohortMember> members = cohortMembers(registrationRows, buckets);
        LocalDateTime end = query.observationEnd();
        for (EventFact event : registrationCohortFacts(rawEventRows)) {
            // The beneficiary of a commission can be outside the referred user's registration cohort.
            String actor = event.name().equals("commission.paid") ? event.sourceActor() : event.actor();
            CohortMember member = members.get(actor);
            if (member != null && !event.at().isBefore(member.registeredAt()) && !event.at().isAfter(end)) {
                member.events().add(event);
            }
        }

        CohortTally summary = new CohortTally();
        String locale = query.locale().isEmpty() ? null : normalizeLocale(query.locale());
        Predicate<EventFact> dimensions = dimensions(null, query.phase(), locale, query.ref());
        for (CohortMember member : members.values()) {
            boolean historyCovered = !member.registeredAt().isBefore(query.historyFrom());
            addCohortMember(summary, member, dimensions, query.asOf(), end, day0WindowSeconds, historyCovered, collectionFrom);
        }
        return registrationCohortDashboard(query, day0WindowSeconds, summary, buckets.values().stream().toList());
    }

    private static List<EventFact> registrationCohortFacts(List<Map<String, Object>> rows) {
        try {
            return facts(Objects.requireNonNull(rows));
        } catch (IllegalArgumentException invalidFact) {
            throw new IllegalStateException("L1_EVENT_FACT_INVALID", invalidFact);
        }
    }

    private static Map<String, CohortMember> cohortMembers(List<Map<String, Object>> rows,
            NavigableMap<Instant, CohortBucket> buckets) {
        Map<String, CohortMember> members = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String actor = row == null ? "" : text(row, "userId", "user_id");
            LocalDateTime registeredAt = row == null ? null : dateTime(value(row, "registeredAt", "registered_at"));
            if (actor.isBlank() || registeredAt == null) {
                throw new IllegalStateException("L1_REGISTRATION_FACT_INVALID");
            }
            Instant at = L1RegistrationCohortQuery.instant(registeredAt);
            Map.Entry<Instant, CohortBucket> entry = buckets.floorEntry(at);
            if (entry == null || !at.isBefore(entry.getValue().bucket().selectedToExclusive())) continue;
            CohortTally bucket = entry.getValue().tally();
            CohortMember duplicate = members.putIfAbsent(actor, new CohortMember(registeredAt, bucket, new ArrayList<>()));
            if (duplicate != null && !duplicate.registeredAt().equals(registeredAt)) {
                throw new IllegalStateException("L1_REGISTRATION_FACT_INVALID");
            }
        }
        return members;
    }

    private static void addCohortMember(CohortTally summary, CohortMember member,
            Predicate<EventFact> dimensions, Instant asOf, LocalDateTime end, int day0WindowSeconds, boolean historyCovered,
            LocalDate collectionFrom) {
        List<EventFact> events = member.events();
        List<EventFact> registrations = events.stream().filter(named("auth.register_completed")).toList();
        summary.addRegistration(!registrations.isEmpty(), historyCovered);
        member.bucket().addRegistration(!registrations.isEmpty(), historyCovered);
        if (!historyCovered) return;
        EventFact registration = registrations.stream().filter(dimensions).findFirst().orElse(null);
        EventIndex index = EventIndex.of(events);
        for (int id : REGISTRATION_COHORT_KPI_IDS) {
            KpiValue result = null;
            Boolean mature = null;
            if (id >= 3) {
                result = value(id, index, member.registeredAt(), end, dimensions, day0WindowSeconds, collectionFrom);
            } else if (registration != null && id == 1) {
                mature = !registration.at().plusSeconds(day0WindowSeconds).isAfter(end);
                if (mature) {
                    result = value(id, index, member.registeredAt(), end, dimensions, day0WindowSeconds, collectionFrom);
                }
            } else if (registration != null) {
                LocalDate registrationDay = businessDay(registration.at());
                mature = !BusinessCalendar.legacy().startOf(registrationDay.plusDays(8)).isAfter(asOf);
                if (mature) {
                    boolean active = events.stream().anyMatch(event -> day7Activity(event, registration.actor(),
                            registrationDay, end));
                    result = !dauCovered(collectionFrom, registrationDay.plusDays(7))
                            ? dauNotCollected() : new KpiValue(null, active ? 1 : 0, 1, null);
                }
            }
            summary.metrics.get(id).add(result, mature);
            member.bucket().metrics.get(id).add(result, mature);
        }
    }

    private static Map<String, Object> registrationCohortDashboard(L1RegistrationCohortQuery query, int day0WindowSeconds,
            CohortTally summary, List<CohortBucket> buckets) {
        List<Map<String, Object>> kpis = new ArrayList<>();
        Map<String, Object> plain = new LinkedHashMap<>();
        Map<String, Object> ext = new LinkedHashMap<>();
        int onTarget = 0;
        for (KpiSpec spec : specs(day0WindowSeconds)) {
            String kpiId = String.valueOf(spec.id());
            Map<String, Object> item = linked(
                    "n", spec.id(), "kpiId", kpiId, "name", spec.name(), "target", spec.target(),
                    "unit", spec.unit(), "dir", spec.direction(), "band", spec.band(), "vis", spec.maturity(),
                    "kpiSpec", spec.formula(), "cohort", defaultText(query.cohort(), "全部 cohort"),
                    "scope", REGISTRATION_COHORT_KPI_IDS.contains(spec.id()) ? "REGISTRATION_COHORT" : "NOT_APPLICABLE_TO_COHORT",
                    "momDelta", null, "comparisonUnavailableReason", "COHORT_COMPARISON_UNDEFINED", "points",
                    buckets.stream().map(bucket -> cohortPoint(bucket, spec.id(), query.asOf())).toList());
            item.putAll(cohortMetric(summary, spec.id()));
            String status = Boolean.TRUE.equals(item.get("suppressed"))
                    ? "SUPPRESSED" : status(spec, (Double) item.get("value"));
            item.put("status", status);
            if (status.equals("GREEN")) onTarget++;
            kpis.add(item);
            plain.put(kpiId, spec.plain());
            ext.put(kpiId, linked("fx", spec.formula(), "fxBold", spec.events(), "delta", "—",
                    "num", Objects.toString(item.get("numerator"), null),
                    "den", Objects.toString(item.get("denominator"), null),
                    "note", cohortNote((String) item.get("unavailableReason"), spec), "jump", spec.jumps()));
        }
        List<Map<String, Object>> versions = BusinessCalendar.legacy().versions().stream()
                .sorted(Comparator.comparing(BusinessCalendar.Version::effectiveStorageAt))
                .map(version -> linked("effectiveDate", version.effectiveDate().toString(), "zoneId", version.zone().getId()))
                .toList();
        return linked(
                "module", "L1", "window", query.window(), "contractVersion", L1RegistrationCohortQuery.CONTRACT_VERSION,
                "granularity", query.granularity(), "observationAsOf", query.asOf().toString(),
                "range", linked("registrationFrom", L1RegistrationCohortQuery.instant(query.registrationFrom()).toString(),
                        "registrationToExclusive", L1RegistrationCohortQuery.instant(query.registrationToExclusive()).toString(),
                        "selectedFrom", Objects.toString(query.selectedFrom(), null),
                        "selectedToExclusive", Objects.toString(query.selectedToExclusive(), null)),
                "calendar", linked("track", BusinessCalendar.LEGACY, "weekStartsOn", "MONDAY", "weekNumbering", "ISO", "versions", versions),
                "filters", linked("cohort", emptyToNull(query.cohort()), "phase", emptyToNull(query.phase()),
                        "locale", emptyToNull(query.locale()), "ref", emptyToNull(query.ref())),
                "coverage", linked("registrationTimeSource", "nx_user.created_at", "historyComplete",
                        summary.historyComplete && summary.registrationComplete,
                        "registrationEventCoverage", summary.registrationComplete ? "COMPLETE" : "INCOMPLETE"),
                "kpis", kpis, "applicableKpiCount", REGISTRATION_COHORT_KPI_IDS.size(), "onTargetKpiCount", onTarget,
                "phaseSwitchIndex", null, "kpiColors", COLORS, "kpiPlain", plain, "kpiExt", ext,
                "capabilities", linked("sevenKpis", true, "drilldown", true, "trend", true, "incompleteRatesAreNull", true,
                        "registrationCohorts", true, "minimumSampleSize", MINIMUM_SAMPLE_SIZE,
                        "maxPoints", L1RegistrationCohortQuery.MAX_POINTS, "phaseMarkers", false),
                "sources", List.of("nx_user", "nx_event_outbox", "nx_event_schema_registry"));
    }

    private static Map<String, Object> cohortPoint(CohortBucket bucket, int id, Instant asOf) {
        L1RegistrationCohortQuery.Bucket boundary = bucket.bucket();
        Map<String, Object> point = linked("bucketKey", boundary.key(), "startDate", boundary.startDate().toString(),
                "endDateExclusive", boundary.endDateExclusive().toString(), "registrationFrom", boundary.from().toString(),
                "registrationToExclusive", boundary.toExclusive().toString(), "selectedFrom", boundary.selectedFrom().toString(),
                "selectedToExclusive", boundary.selectedToExclusive().toString(), "partial", boundary.partial(),
                "observationAsOf", asOf.toString());
        point.putAll(cohortMetric(bucket.tally(), id));
        return point;
    }

    private static Map<String, Object> cohortMetric(CohortTally cohort, int id) {
        boolean applicable = REGISTRATION_COHORT_KPI_IDS.contains(id);
        boolean sourceIncomplete = applicable && (!cohort.historyComplete || (id <= 3 && !cohort.registrationComplete));
        String sampleBasis = id == 1 || id == 3 ? "NUMERATOR_USERS" : "DENOMINATOR_USERS";
        boolean dauMissing = id == 2 && cohort.metrics.get(id).dauMissing;
        if (!applicable || sourceIncomplete || dauMissing) {
            return linked("value", null, "available", false, "unavailableReason",
                    !applicable ? "COHORT_NOT_APPLICABLE" : sourceIncomplete ? "SOURCE_INCOMPLETE" : DAU_NOT_COLLECTED,
                    "suppressed", false,
                    "cohortSize", null, "eligibleUsers", null, "sampleSize", null, "numerator", null, "denominator", null,
                    "sampleBasis", applicable ? sampleBasis : null, "mature", null,
                    "maturityStatus", !applicable ? "NOT_APPLICABLE" : id >= 3 ? "OPEN_ENDED" : "UNKNOWN");
        }

        MetricTally metric = cohort.metrics.get(id);
        long sampleSize = id == 1 || id == 3 ? metric.numerator : metric.denominator;
        boolean suppressed = sampleSize < MINIMUM_SAMPLE_SIZE;
        String reason = metric.denominator == 0 ? emptyCohortMetricReason(id, metric.maturityCandidates > 0)
                : suppressed ? "BELOW_MINIMUM" : null;
        String maturity = id >= 3 ? "OPEN_ENDED" : metric.maturityCandidates == 0 ? "UNKNOWN"
                : metric.denominator == 0 ? "IMMATURE"
                : metric.denominator < metric.maturityCandidates ? "PARTIAL" : "MATURE";
        Boolean mature = id >= 3 || metric.maturityCandidates == 0 ? null : maturity.equals("MATURE");
        return linked("value", reason == null ? round(metric.numerator * 100D / metric.denominator) : null,
                "available", reason == null, "unavailableReason", reason, "suppressed", suppressed,
                "cohortSize", suppressed ? null : cohort.cohortSize, "eligibleUsers", suppressed ? null : metric.denominator,
                "sampleSize", suppressed ? null : sampleSize, "numerator", suppressed ? null : metric.numerator,
                "denominator", suppressed ? null : metric.denominator, "sampleBasis", sampleBasis,
                "mature", mature, "maturityStatus", maturity);
    }

    private static String emptyCohortMetricReason(int id, boolean hasMaturityCandidates) {
        return switch (id) {
            case 1 -> hasMaturityCandidates ? "NO_MATURE_DAY0_COHORT" : "NO_REGISTRATION_DENOMINATOR";
            case 2 -> "NO_MATURE_DAY7_COHORT";
            case 3 -> "NO_REGISTRATION_DENOMINATOR";
            case 4 -> "NO_STORE_VIEW_DENOMINATOR";
            case 5 -> "NO_DEVICE_HOLDER_DENOMINATOR";
            case 7 -> "NO_DIRECT_REFERRAL_DENOMINATOR";
            default -> throw new IllegalArgumentException("KPI_ID_UNKNOWN");
        };
    }

    private static String cohortNote(String reason, KpiSpec spec) {
        if (reason == null) return spec.note();
        return switch (reason) {
            case "BELOW_MINIMUM" -> "样本过小";
            case "SOURCE_INCOMPLETE" -> "该注册范围的权威事件覆盖不全";
            case "COHORT_NOT_APPLICABLE" -> "平台累计售罄速度不适用于注册批次";
            case "NO_MATURE_DAY0_COHORT" -> "当前注册范围尚无完成 Day0 观察期的用户";
            case "NO_MATURE_DAY7_COHORT" -> "当前注册范围尚无完整观察第 7 天的用户";
            default -> unavailableMessage(reason);
        };
    }

    public static Map<String, Object> drilldown(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref) {
        return drilldown(rows, kpiId, window, cohort, phase, locale, ref, 90);
    }

    public static Map<String, Object> drilldown(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref, int day0WindowSeconds) {
        return drilldown(rows, kpiId, window, cohort, phase, locale, ref, day0WindowSeconds, firstFullCollectionDay(facts(rows)));
    }

    public static Map<String, Object> drilldown(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref, int day0WindowSeconds, LocalDate collectionFrom) {
        Map<String, Object> dashboard = calculate(rows, window, cohort, phase, locale, ref, day0WindowSeconds, collectionFrom);
        return drilldown(dashboard, kpiId);
    }

    public static Map<String, Object> drilldown(Map<String, Object> dashboard, int kpiId) {
        Object selected = ((List<?>) dashboard.get("kpis")).stream()
                .filter(row -> row instanceof Map<?, ?> map && Objects.equals(map.get("n"), kpiId))
                .findFirst().orElse(null);
        return linked("module", "L1", "kpiId", kpiId, "selected", selected,
                "weeks", dashboard.get("weeks"), "filters", dashboard.get("filters"),
                "sources", dashboard.get("sources"));
    }

    public static Map<String, Object> trend(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref) {
        return trend(rows, kpiId, window, cohort, phase, locale, ref, 90);
    }

    public static Map<String, Object> trend(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref, int day0WindowSeconds) {
        return trend(rows, kpiId, window, cohort, phase, locale, ref, day0WindowSeconds, firstFullCollectionDay(facts(rows)));
    }

    public static Map<String, Object> trend(
            List<Map<String, Object>> rows, int kpiId, String window,
            String cohort, String phase, String locale, String ref, int day0WindowSeconds, LocalDate collectionFrom) {
        Map<String, Object> dashboard = calculate(rows, window, cohort, phase, locale, ref, day0WindowSeconds, collectionFrom);
        return trend(dashboard, kpiId);
    }

    public static Map<String, Object> trend(Map<String, Object> dashboard, int kpiId) {
        Object selected = ((List<?>) dashboard.get("kpis")).stream()
                .filter(row -> row instanceof Map<?, ?> map && Objects.equals(map.get("n"), kpiId))
                .findFirst().orElse(null);
        Map<?, ?> row = selected instanceof Map<?, ?> map ? map : Map.of();
        return linked("module", "L1", "kpiId", kpiId, "labels", dashboard.get("weeks"),
                "values", row.get("spark"), "suppressed", row.get("suppressed"),
                "suppressedPoints", row.get("sparkSuppressed"),
                "unavailableReasons", row.get("sparkUnavailableReasons"),
                "filters", dashboard.get("filters"), "sources", dashboard.get("sources"));
    }

    private static KpiValue value(
            int id,
            EventIndex index,
            LocalDateTime from,
            LocalDateTime end,
            Predicate<EventFact> dimensions,
            int day0WindowSeconds, LocalDate collectionFrom) {
        // Only direct referral conversion needs commission events, matched by source actor.
        List<EventFact> events = id == 7 ? index.ordered() : index.withoutCommissions();
        return switch (id) {
            case 1 -> orderedRatio(
                    anchors(events, "auth.register_completed", from, end, dimensions),
                    index.byActor(),
                    event -> event.name().equals("device.first_yield_received")
                            && event.latencySec() != null && event.latencySec() <= day0WindowSeconds,
                    (long) day0WindowSeconds,
                    end,
                    "NO_REGISTRATION_DENOMINATOR").withNumeratorSample();
            case 2 -> day7(events, from, end, dimensions, collectionFrom);
            case 3 -> orderedRatio(
                    anchors(events, "auth.register_completed", from, end, dimensions),
                    index.byActor(), named("store.viewed"), null, end, "NO_REGISTRATION_DENOMINATOR").withNumeratorSample();
            case 4 -> orderedRatio(
                    anchors(events, "store.viewed", from, end, dimensions),
                    index.byActor(), named("checkout.completed"), null, end, "NO_STORE_VIEW_DENOMINATOR");
            case 5 -> orderedRatio(
                    anchors(events, Set.of("device.purchase_completed", "device.first_yield_received"),
                            from, end, dimensions),
                    index.byActor(), named("referral.invite_sent"), null, end, "NO_DEVICE_HOLDER_DENOMINATOR");
            case 7 -> directReferralCommissionRate(
                    anchors(events, "referral.bound", from, end, dimensions),
                    events, end);
            case 8 -> genesis(events.stream()
                    .filter(event -> within(event, from, end))
                    .filter(dimensions)
                    .toList());
            default -> new KpiValue(null, 0, 0, "KPI_ID_UNKNOWN");
        };
    }

    private static KpiValue day7(
            List<EventFact> events,
            LocalDateTime from,
            LocalDateTime end,
            Predicate<EventFact> dimensions, LocalDate collectionFrom) {
        Map<String, EventFact> registrations = firstByActor(events.stream()
                .filter(named("auth.register_completed"))
                .filter(dimensions)
                .filter(event -> {
                    LocalDate matureOn = businessDay(event.at()).plusDays(7);
                    return !matureOn.isBefore(businessDay(from))
                            && !BusinessCalendar.legacy().storageStart(matureOn.plusDays(1)).isAfter(end.plusNanos(1));
                })
                .toList());
        if (registrations.values().stream().anyMatch(
                registration -> !dauCovered(collectionFrom, businessDay(registration.at()).plusDays(7)))) {
            return dauNotCollected();
        }
        Set<String> active = new LinkedHashSet<>();
        for (EventFact event : events) {
            EventFact registration = registrations.get(event.actor());
            if (registration != null && day7Activity(event, event.actor(), businessDay(registration.at()), end)) {
                active.add(event.actor());
            }
        }
        return ratio(active, registrations.keySet(), "NO_MATURE_DAY7_COHORT");
    }

    private static LocalDate firstFullCollectionDay(List<EventFact> events) {
        return events.stream().filter(named("app.dau")).map(EventFact::at).min(LocalDateTime::compareTo)
                .map(L1KpiAnalytics::firstFullDauDay).orElse(null);
    }

    public static LocalDate firstFullDauDay(LocalDateTime firstDauAt) {
        return firstDauAt == null ? null : businessDay(firstDauAt).plusDays(1);
    }

    private static boolean dauCovered(LocalDate collectionFrom, LocalDate activityDay) {
        return collectionFrom != null && !activityDay.isBefore(collectionFrom);
    }

    private static KpiValue dauNotCollected() {
        return new KpiValue(null, 0, 0, DAU_NOT_COLLECTED);
    }

    private static boolean day7Activity(EventFact event, String actor, LocalDate registrationDay, LocalDateTime end) {
        return event.actor().equals(actor) && event.name().equals("app.dau") && !event.at().isAfter(end)
                && ChronoUnit.DAYS.between(registrationDay, businessDay(event.at())) == 7;
    }

    private static KpiValue orderedRatio(
            List<EventFact> denominatorEvents,
            Map<String, List<EventFact>> byActor,
            Predicate<EventFact> numeratorPredicate,
            Long maxLatencySeconds,
            LocalDateTime observationEnd,
            String unavailableReason) {
        Map<String, EventFact> anchors = firstByActor(denominatorEvents);
        Set<String> matched = new LinkedHashSet<>();
        anchors.forEach((actor, anchor) -> {
            boolean found = byActor.get(actor).stream().anyMatch(event -> numeratorPredicate.test(event)
                    && !event.at().isBefore(anchor.at())
                    && !event.at().isAfter(observationEnd)
                    && (maxLatencySeconds == null
                    || !event.at().isAfter(anchor.at().plusSeconds(maxLatencySeconds))));
            if (found) matched.add(actor);
        });
        return ratio(matched, anchors.keySet(), unavailableReason);
    }

    private static KpiValue directReferralCommissionRate(
            List<EventFact> referralEvents,
            List<EventFact> allEvents,
            LocalDateTime observationEnd) {
        Map<String, EventFact> referrals = firstByActor(referralEvents);
        Set<String> matchedReferredActors = new LinkedHashSet<>();
        allEvents.stream()
                .filter(event -> event.name().equals("commission.paid"))
                .filter(event -> event.commissionKind().equalsIgnoreCase("network"))
                .filter(event -> !event.at().isAfter(observationEnd))
                .forEach(event -> {
                    EventFact referral = referrals.get(event.sourceActor());
                    if (referral != null && event.at().isAfter(referral.at())) {
                        matchedReferredActors.add(event.sourceActor());
                    }
                });
        return ratio(matchedReferredActors, referrals.keySet(), "NO_DIRECT_REFERRAL_DENOMINATOR");
    }

    private static KpiValue genesis(List<EventFact> events) {
        List<EventFact> purchases = events.stream().filter(named("genesis.purchased")).toList();
        long purchasers = purchases.stream().map(EventFact::actor).distinct().count();
        long sold = purchases.stream().mapToLong(event -> Math.max(0, event.quantity())).sum();
        if (purchases.isEmpty()) return new KpiValue(null, 0, 1000, purchasers, "NO_GENESIS_PURCHASES");
        if (sold < 1000) return new KpiValue(null, sold, 1000, purchasers, "GENESIS_NOT_SOLD_OUT");
        LocalDate first = businessDay(purchases.get(0).at());
        long cumulative = 0;
        for (EventFact event : purchases) {
            cumulative += Math.max(0, event.quantity());
            if (cumulative >= 1000) {
                return new KpiValue((double) Math.max(1, ChronoUnit.DAYS.between(first, businessDay(event.at())) + 1),
                        sold, 1000, purchasers, null);
            }
        }
        return new KpiValue(null, sold, 1000, purchasers, "GENESIS_NOT_SOLD_OUT");
    }

    private static KpiValue ratio(Set<String> numerator, Set<String> denominator, String reason) {
        if (denominator.isEmpty()) return new KpiValue(null, numerator.size(), 0, reason);
        Set<String> matched = new LinkedHashSet<>(numerator);
        matched.retainAll(denominator);
        return new KpiValue(round(matched.size() * 100D / denominator.size()), matched.size(), denominator.size(), null);
    }

    private static Trend spark(
            int id,
            EventIndex events,
            LocalDateTime from,
            LocalDateTime to,
            Predicate<EventFact> dimensions,
            int day0WindowSeconds, LocalDate collectionFrom) {
        List<Double> result = new ArrayList<>();
        List<Boolean> suppressed = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        long seconds = Math.max(1, ChronoUnit.SECONDS.between(from, to));
        for (int index = 0; index < 6; index++) {
            LocalDateTime start = from.plusSeconds(seconds * index / 6);
            LocalDateTime end = from.plusSeconds(seconds * (index + 1) / 6);
            KpiValue point = value(id, events, start, end, dimensions, day0WindowSeconds, collectionFrom);
            result.add(point.visibleValue());
            suppressed.add(point.suppressed());
            reasons.add(point.suppressed() ? null : point.reason());
        }
        return new Trend(result, suppressed, reasons);
    }

    private static List<String> sparkLabels(LocalDateTime from, LocalDateTime to) {
        List<String> labels = new ArrayList<>();
        long seconds = Math.max(1, ChronoUnit.SECONDS.between(from, to));
        for (int index = 1; index <= 6; index++) {
            labels.add(businessDay(from.plusSeconds(seconds * index / 6)).toString().substring(5));
        }
        return labels;
    }

    private static int phaseSwitchIndex(List<EventFact> events, LocalDateTime from, LocalDateTime to) {
        List<EventFact> phased = events.stream()
                .filter(event -> !event.phase().isBlank() && !event.phase().equalsIgnoreCase("unknown"))
                .sorted(Comparator.comparing(EventFact::at))
                .toList();
        if (phased.size() < 2) return -1;
        String first = phased.get(0).phase();
        EventFact changed = phased.stream().filter(event -> !event.phase().equalsIgnoreCase(first)).findFirst().orElse(null);
        if (changed == null) return -1;
        long total = Math.max(1, ChronoUnit.SECONDS.between(from, to));
        long elapsed = Math.max(0, ChronoUnit.SECONDS.between(from, changed.at()));
        return Math.min(5, (int) (elapsed * 6 / total));
    }

    private static List<KpiSpec> specs(int day0WindowSeconds) {
        return List.of(
                spec(1, "Day0 接入", 95, "%", "gte", List.of(), "V1 实时", day0WindowSeconds + " 秒内首笔收益人数 ÷ 注册完成人数", "device.first_yield_received.latency_sec ≤ " + day0WindowSeconds + " ÷ auth.register_completed", List.of("device.first_yield_received", "auth.register_completed"), "衡量注册后能否快速感知收益", "/analytics/funnel-cohort"),
                spec(2, "Day7 留存", 60, "%", "gte", List.of(), "V1 实时", "第 7 天活跃人数 ÷ 已成熟注册 cohort", "day7 app.dau ÷ register cohort", List.of("app.dau", "auth.register_completed"), "未满 7 天的 cohort 不进入分母", "/analytics/funnel-cohort"),
                spec(3, "注册→进 store", 30, "%", "gte", List.of(), "V1 实时", "看过商城的去重用户 ÷ 注册完成人数", "store.viewed distinct user ÷ auth.register_completed", List.of("store.viewed", "auth.register_completed"), "客户端浏览事件按锁定 KPI 口径统计", "/analytics/funnel-cohort"),
                spec(4, "购买转化", 5, "%", "band", List.of(5, 10), "V1 实时", "支付完成去重用户 ÷ 看过商城去重用户", "checkout.completed ÷ store.viewed", List.of("checkout.completed", "store.viewed"), "健康带为 5%–10%", "/analytics/funnel-cohort"),
                spec(5, "L4→L5 推广", 40, "%", "gte", List.of(), "V4 完整", "发出邀请的设备持有者 ÷ 设备持有者", "device holder referral.invite_sent ÷ device holders", List.of("referral.invite_sent", "device.purchase_completed"), "推广率不是提现或收入指标", "/analytics/operations"),
                spec(7, "团队奖励触发率", 80, "%", "gte", List.of(), "V4 完整", "直接邀请的好友中产生首笔奖励的人数 ÷ 直接邀请的好友人数", "L1 referred first commission.paid ÷ referral.bound", List.of("commission.paid", "referral.bound"), "只计算能与邀请关系匹配的奖励事件", "/analytics/operations"),
                spec(8, "Genesis 售罄速度", 14, "d", "lte", List.of(), "V1 实时", "累计售出达到 1,000 的自然日数", "genesis.purchased cumulative 1,000 days", List.of("genesis.purchased"), "未售罄时显示不可计算并保留进度", "/analytics/financial"));
    }

    private static KpiSpec spec(int id, String name, double target, String unit, String direction,
                                List<Integer> band, String maturity, String plain, String formula,
                                List<String> events, String note, String href) {
        return new KpiSpec(id, name, target, unit, direction, band, maturity, plain, formula,
                events, note, List.of(linked("label", "关联下钻", "href", href)));
    }

    private static Predicate<EventFact> named(String name) {
        return event -> event.name().equals(name);
    }

    private static Set<String> actors(List<EventFact> events, Predicate<EventFact> predicate) {
        Set<String> result = new LinkedHashSet<>();
        events.stream().filter(predicate).map(EventFact::actor).filter(actor -> !actor.isBlank()).forEach(result::add);
        return result;
    }

    private static Map<String, EventFact> firstByActor(List<EventFact> events, String name) {
        return firstByActor(events.stream().filter(named(name)).toList());
    }

    private static Map<String, EventFact> firstByActor(List<EventFact> events) {
        Map<String, EventFact> result = new LinkedHashMap<>();
        for (EventFact event : events) result.putIfAbsent(event.actor(), event);
        return result;
    }

    private static List<EventFact> anchors(
            List<EventFact> events,
            String name,
            LocalDateTime from,
            LocalDateTime end,
            Predicate<EventFact> dimensions) {
        return anchors(events, Set.of(name), from, end, dimensions);
    }

    private static List<EventFact> anchors(
            List<EventFact> events,
            Set<String> names,
            LocalDateTime from,
            LocalDateTime end,
            Predicate<EventFact> dimensions) {
        return events.stream()
                .filter(event -> names.contains(event.name()))
                .filter(event -> within(event, from, end))
                .filter(dimensions)
                .toList();
    }

    private static boolean within(EventFact event, LocalDateTime from, LocalDateTime end) {
        return !event.at().isBefore(from) && !event.at().isAfter(end);
    }

    private static Predicate<EventFact> dimensions(
            String cohort,
            String phase,
            String locale,
            String ref) {
        return event -> matches(cohort, event.cohort())
                && matches(phase, event.phase())
                && matches(locale, event.locale())
                && matches(ref, event.ref());
    }

    private static List<EventFact> facts(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<EventFact> result = new ArrayList<>();
        Set<String> eventIds = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            EventFact fact = eventFact(row);
            if (fact == null) {
                throw new IllegalArgumentException("L1_EVENT_FACT_INVALID");
            }
            if (!fact.eventId().isBlank() && !eventIds.add(fact.eventId())) {
                continue;
            }
            result.add(fact);
        }
        result.sort(Comparator.comparing(EventFact::at));
        return List.copyOf(result);
    }

    private static EventFact eventFact(Map<String, Object> row) {
        if (row == null) return null;
        String eventId = text(row, "eventId", "event_id");
        String name = text(row, "eventName", "event_name");
        String actor = text(row, "actorId", "actor_id");
        String sourceActor = text(row, "sourceActorId", "source_actor_id");
        String commissionKind = text(row, "commissionKind", "commission_kind", "kind", "tier");
        LocalDateTime at = dateTime(value(row, "eventTs", "event_ts"));
        Double latency = number(row, "latencySec", "latency_sec");
        long quantity = longNumber(row, "quantity", 1);
        if (name.isBlank() || actor.isBlank() || at == null
                || ("device.first_yield_received".equals(name)
                && (latency == null || !Double.isFinite(latency) || latency < 0))
                || ("genesis.purchased".equals(name) && quantity <= 0)) {
            return null;
        }
        return new EventFact(eventId, name, actor, sourceActor, commissionKind, at, text(row, "cohort"),
                defaultText(text(row, "phase"), "unknown"), normalizeLocale(text(row, "locale")),
                defaultText(text(row, "refCode", "ref_code", "ref"), "direct"),
                latency, quantity);
    }

    private static LocalDateTime dateTime(Object raw) {
        if (raw instanceof LocalDateTime local) return local;
        if (raw instanceof Timestamp timestamp) return timestamp.toLocalDateTime();
        if (raw == null) return null;
        try { return LocalDateTime.parse(String.valueOf(raw).trim().replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME); }
        catch (RuntimeException ignored) { return null; }
    }

    private static String status(KpiSpec spec, Double value) {
        if (value == null) return "UNAVAILABLE";
        if (spec.direction().equals("band")) return value >= spec.band().get(0) && value <= spec.band().get(1) ? "GREEN" : "RED";
        if (spec.direction().equals("lte")) return value <= spec.target() ? "GREEN" : "RED";
        return value >= spec.target() ? "GREEN" : "RED";
    }

    private static Double delta(Double current, Double previous) {
        return current == null || previous == null ? null : round(current - previous);
    }

    private static String deltaLabel(Double current, Double previous) {
        Double value = delta(current, previous);
        return value == null ? "—" : (value >= 0 ? "+" : "") + value;
    }

    private static String unavailableMessage(String reason) {
        return switch (defaultText(reason, "SOURCE_INCOMPLETE")) {
            case DAU_NOT_COLLECTED -> "未采集";
            case "GENESIS_NOT_SOLD_OUT" -> "Genesis 尚未累计售出 1,000，售罄天数不可计算";
            case "NO_MATURE_DAY7_COHORT" -> "当前筛选范围没有已满 7 天的注册 cohort";
            default -> "当前筛选范围缺少权威分母，指标不可计算；不会用 0% 冒充结果";
        };
    }

    private static boolean matches(String expected, String actual) {
        return expected == null || expected.isBlank() || "all".equalsIgnoreCase(expected) || expected.equalsIgnoreCase(actual);
    }

    public static WindowRange readWindow(String value) {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        String normalized = defaultText(value, "7d").toLowerCase(Locale.ROOT);
        if (normalized.startsWith("custom|")) {
            String[] parts = normalized.split("\\|", -1);
            try {
                if (parts.length != 3) {
                    throw new IllegalArgumentException("L1_CUSTOM_WINDOW_INVALID");
                }
                LocalDate fromDate = LocalDate.parse(parts[1]);
                LocalDate toDate = LocalDate.parse(parts[2]);
                if (fromDate.isAfter(toDate)
                        || ChronoUnit.DAYS.between(fromDate, toDate) > 400
                        || toDate.isAfter(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now))) {
                    throw new IllegalArgumentException("L1_CUSTOM_WINDOW_INVALID");
                }
                // R-1: custom dates are business dates; bounds are storage-zone timestamps.
                LocalDateTime to = toDate.equals(ffdd.opsconsole.shared.config.BusinessCalendar.legacy().dateAtStorage(now))
                        ? now : ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(toDate.plusDays(1)).minusNanos(1);
                return new WindowRange("custom", ffdd.opsconsole.shared.config.BusinessCalendar.legacy().storageStart(fromDate), to);
            } catch (RuntimeException exception) {
                throw new IllegalArgumentException("L1_CUSTOM_WINDOW_INVALID", exception);
            }
        }
        return switch (normalized) {
            case "1d" -> new WindowRange("1d", now.minusDays(1), now);
            case "30d" -> new WindowRange("30d", now.minusDays(30), now);
            case "7d" -> new WindowRange("7d", now.minusDays(7), now);
            default -> throw new IllegalArgumentException("L1_WINDOW_INVALID");
        };
    }

    private static String normalizeLocale(String value) {
        String normalized = defaultText(value, "und").toLowerCase(Locale.ROOT);
        int separator = normalized.indexOf('-');
        return separator > 0 ? normalized.substring(0, separator) : normalized;
    }

    private static Double number(Map<String, Object> row, String... keys) {
        Object raw = value(row, keys);
        if (raw == null) return null;
        try { return Double.valueOf(String.valueOf(raw)); } catch (RuntimeException ignored) { return null; }
    }

    private static long longNumber(Map<String, Object> row, String key, long fallback) {
        Double value = number(row, key);
        return value == null ? fallback : value.longValue();
    }

    private static Object value(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            if (row.containsKey(key)) return row.get(key);
            String match = row.keySet().stream().filter(candidate -> candidate.equalsIgnoreCase(key)).findFirst().orElse(null);
            if (match != null) return row.get(match);
        }
        return null;
    }

    private static String text(Map<String, Object> row, String... keys) {
        Object raw = value(row, keys);
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static Object emptyToNull(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    private static String defaultText(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }
    private static Double round(double value) { return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue(); }

    private static Map<String, Object> linked(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) result.put(String.valueOf(pairs[index]), pairs[index + 1]);
        return result;
    }

    private record EventFact(String eventId, String name, String actor, String sourceActor,
                             String commissionKind, LocalDateTime at, String cohort,
                             String phase, String locale, String ref, Double latencySec, long quantity) { }
    // facts() 去重并稳定按时间排序。各窗口按原顺序选首个事件，后续转化只查同一人的完整记录。
    private record EventIndex(List<EventFact> ordered, List<EventFact> withoutCommissions,
                              Map<String, List<EventFact>> byActor) {
        static EventIndex of(List<EventFact> ordered) {
            List<EventFact> withoutCommissions = ordered.stream()
                    .filter(event -> !event.name().equals("commission.paid"))
                    .toList();
            return new EventIndex(ordered, withoutCommissions,
                    withoutCommissions.stream().collect(Collectors.groupingBy(EventFact::actor)));
        }
    }

    private record Trend(List<Double> values, List<Boolean> suppressed, List<String> reasons) { }

    private record CohortBucket(L1RegistrationCohortQuery.Bucket bucket, CohortTally tally) { }
    private record CohortMember(LocalDateTime registeredAt, CohortTally bucket, List<EventFact> events) { }

    private static final class CohortTally {
        private final Map<Integer, MetricTally> metrics = new LinkedHashMap<>();
        private long cohortSize;
        private boolean registrationComplete = true;
        private boolean historyComplete = true;

        private CohortTally() {
            for (int id : REGISTRATION_COHORT_KPI_IDS) metrics.put(id, new MetricTally());
        }

        private void addRegistration(boolean registrationCovered, boolean historyCovered) {
            cohortSize++;
            registrationComplete &= registrationCovered;
            historyComplete &= historyCovered;
        }

    }

    private static final class MetricTally {
        private long numerator;
        private long denominator;
        private long maturityCandidates;
        private boolean dauMissing;

        private void add(KpiValue value, Boolean mature) {
            if (mature != null) maturityCandidates++;
            if (value != null) {
                dauMissing |= DAU_NOT_COLLECTED.equals(value.reason());
                numerator += value.numerator();
                denominator += value.denominator();
            }
        }
    }

    private record KpiValue(Double value, long numerator, long denominator, long sampleSize, String reason) {
        private KpiValue(Double value, long numerator, long denominator, String reason) {
            this(value, numerator, denominator, denominator, reason);
        }

        // These B3-aligned ratios already constrain the numerator to a subset of the denominator.
        private KpiValue withNumeratorSample() {
            return new KpiValue(value, numerator, denominator, numerator, reason);
        }

        private boolean suppressed() {
            return !DAU_NOT_COLLECTED.equals(reason) && sampleSize < MINIMUM_SAMPLE_SIZE;
        }

        private Double visibleValue() {
            return suppressed() ? null : value;
        }
    }
    public record WindowRange(String label, LocalDateTime from, LocalDateTime to) {
        public LocalDateTime previousFrom() {
            return from.minusSeconds(Math.max(1, ChronoUnit.SECONDS.between(from, to)));
        }

        public LocalDateTime registrationFrom() {
            // Day 7 may mature on the first day of the comparison period.
            return BusinessCalendar.legacy().storageStart(businessDay(previousFrom()).minusDays(7));
        }

        public LocalDateTime activityFrom() {
            return BusinessCalendar.legacy().storageStart(businessDay(previousFrom()));
        }
    }
    private record KpiSpec(int id, String name, double target, String unit, String direction,
                           List<Integer> band, String maturity, String plain, String formula,
                           List<String> events, String note, List<Map<String, Object>> jumps) { }
}
