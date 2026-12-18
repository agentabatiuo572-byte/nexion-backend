package ffdd.opsconsole.content.performanceexport;

import ffdd.opsconsole.content.application.SupportPerformanceMetrics;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.SupportPerformanceAggregation;
import ffdd.opsconsole.content.application.SupportPerformanceCache;
import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.domain.SupportPerformance.Event;
import ffdd.opsconsole.content.domain.SupportPerformance.EventAttribution;
import ffdd.opsconsole.content.domain.SupportPerformance.Kind;
import ffdd.opsconsole.content.domain.SupportPerformance.MonthlySubtotal;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper.RootDisplayRow;
import ffdd.opsconsole.content.mapper.SupportLeaderboardMapper;
import ffdd.opsconsole.platform.application.AdminObjectDisplayNameService;
import ffdd.opsconsole.shared.admin.AdminIdentities;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Projects the frozen B80 observations into each authorized export. */
@Component
class SupportPerformanceExportFacts implements PerformanceExportFactSource {
    private final SupportPerformanceCache cache;
    private final SupportOwnershipService ownership;
    private final SupportLeaderboardMapper leaderboard;
    private final AdminObjectDisplayNameService names;
    private final SupportAnalyticsMapper analytics;
    private final SupportPerformanceHistoryMapper history;

    SupportPerformanceExportFacts(SupportPerformanceCache cache, SupportOwnershipService ownership,
            SupportLeaderboardMapper leaderboard, AdminObjectDisplayNameService names, SupportAnalyticsMapper analytics,
            SupportPerformanceHistoryMapper history) {
        this.cache = cache;
        this.ownership = ownership;
        this.leaderboard = leaderboard;
        this.names = names;
        this.analytics = analytics;
        this.history = history;
    }

    @Override
    public List<MonthOption> months() {
        return published().map(snapshot -> snapshot.months().stream().sorted(Comparator.comparing(SupportPerformance.Month::month).reversed())
                .map(month -> new MonthOption(month.month(), month.from().toString(), month.calendarEnd().toString(), month.businessZone(),
                        month.coverage() == SupportPerformance.Coverage.COMPLETE ? "READY" : month.coverage().name(),
                        month.reasons().stream().map(Enum::name).toList())).toList())
                .orElseGet(List::of);
    }

    @Override
    public Window window(String month, Scope scope) {
        return published().map(snapshot -> window(snapshot, month, scope)).orElse(null);
    }

    private Window window(SupportPerformance.Snapshot snapshot, String month, Scope scope) {
        return snapshot.months().stream().filter(entry -> entry.month().equals(month)).findFirst()
                .map(m -> new Window(snapshot.definitionVersion(), snapshot.sourceVersion(), month,
                        "PERIOD_EVENT", m.from().toString(), m.to().toString(), snapshot.asOf().toString(), m.businessZone(),
                        SupportPerformance.digest(snapshot.sourceVersion() + "|" + ownership.actorId() + "|" + scope.kind()
                                + "|" + scope.groupIds())))
                .orElse(null);
    }

    @Override
    public Table read(Type type, Window window, Scope scope) {
        var snapshot = published().filter(value -> value.sourceVersion().equals(window.sourceVersion())).orElse(null);
        return read(type, window, scope, snapshot, false);
    }

    @Override
    public Preparation prepare(String month, Scope scope) {
        return prepare(month, scope, false);
    }

    @Override
    public Preparation prepare(String month, Scope scope, boolean completeCustomerDetail) {
        var snapshot = published().orElse(null);
        var window = snapshot == null ? null : window(snapshot, month, scope);
        return new Preparation(window, newRequestBlocker(window, snapshot),
                type -> read(type, window, scope, snapshot, completeCustomerDetail));
    }

    private Table read(Type type, Window window, Scope scope, SupportPerformance.Snapshot snapshot,
                       boolean completeCustomerDetail) {
        Long actor = ownership.actorId();
        if (snapshot == null || snapshot.booked() == null || actor == null) return null;
        var month = snapshot.months().stream().filter(entry -> window.month().equals(entry.month())).findFirst().orElse(null);
        if (month == null) return null;
        var booked = snapshot.booked();
        var amountCoverage = booked.amountCoverage(month.from(), month.to());
        var coverage = new Coverage(Status.valueOf(amountCoverage.name()),
                amountCoverage == SupportPerformance.Coverage.COMPLETE ? List.of() : List.of("SOURCE_INCOMPLETE"));
        if (type != Type.SUMMARY) return detail(type, window, scope, actor, snapshot, month, coverage, completeCustomerDetail);
        var buckets = new LinkedHashMap<EventAttribution, MonthlySubtotal>();
        booked.monthlySubtotals().stream().filter(row -> window.month().equals(row.month())
                        && visible(row.attribution(), scope, actor)).forEach(row -> buckets.put(row.attribution(), row));
        snapshot.bindings().stream().filter(binding -> binding.from().isBefore(month.to())
                        && (binding.to() == null || binding.to().isAfter(month.from()))).map(SupportPerformance.Binding::attribution)
                .filter(assignment -> visible(assignment, scope, actor)).forEach(assignment -> buckets.computeIfAbsent(assignment,
                        key -> SupportPerformanceAggregation.subtotal(month.month(), key, List.of())));
        var subtotals = List.copyOf(buckets.values());
        if (subtotals.isEmpty()) return new Table(type, Columns.forType(type), List.of(), coverage, 0, List.of());

        var groupNames = groupNames();
        var monthlyEvents = booked.events().stream().filter(event -> month.contains(event.effectiveAt()))
                .collect(Collectors.groupingBy(event -> SupportPerformanceAggregation.subtotalAttribution(event.attribution())));
        var firstPayments = booked.firstPayments();
        var supervisors = history.supervisorsAtCutoff(LocalDateTime.ofInstant(month.to(), ZoneOffset.UTC));
        var byGroup = supervisors.stream().collect(Collectors.toMap(SupportPerformanceHistoryMapper.Supervisor::groupId,
                SupportPerformanceHistoryMapper.Supervisor::adminId));
        var identities = names.identitiesByIds(subtotals.stream().map(MonthlySubtotal::attribution)
                .flatMap(a -> java.util.stream.Stream.of(a.agentId(), byGroup.get(a.groupId()))).toList());
        var rows = subtotals.stream().map(subtotal -> {
            var assignment = subtotal.attribution();
            var events = monthlyEvents.getOrDefault(assignment, List.of());
            var row = values(subtotal, window, identities.get(assignment.agentId()), groupNames, coverage);
            var supervisor = identities.get(byGroup.get(assignment.groupId()));
            if (supervisor != null) {
                row.put("supervisorAtCutoff", supervisor.displayName());
                row.put("supervisorAtCutoffAlias", supervisor.alias());
            }
            boolean knownAttribution = assignment.state() != SupportPerformance.AttributionState.UNKNOWN;
            SupportPerformanceMetrics.counts(snapshot, month.from(), month.to(), events, assignment::equals, firstPayments)
                    .forEach((key, count) -> {
                        if ("firstPayment".equals(key) ? knownAttribution : count > 0 || coverage.status() == Status.COMPLETE) {
                            row.put("counts." + key, count.toString());
                        }
                    });
            if (!knownAttribution) row.put("missingSources",
                    java.util.stream.Stream.concat(coverage.reasons().stream(), java.util.stream.Stream.of("ATTRIBUTION_UNKNOWN"))
                            .collect(Collectors.joining(",")));
            fillReferences(row, "references.", events);
            putTotal(row, "vndReference.bankTopupReceived", events.stream().filter(event -> event.kind() == Kind.INFLOW
                    && "VN_BANK_TOPUP".equals(event.channel())).map(Event::vnd).filter(Objects::nonNull).toList());
            putTotal(row, "vndReference.bankDirectReceived", events.stream().filter(event -> event.kind() == Kind.INFLOW
                    && "VN_BANK_DIRECT_PURCHASE".equals(event.channel())).map(Event::vnd).filter(Objects::nonNull).toList());
            putTotal(row, "vndReference.bankInflowCorrection", events.stream().filter(event -> event.kind() == Kind.CORRECTION
                    && event.vnd() != null).map(event -> event.deltaUsdt().signum() < 0 ? event.vnd().negate() : event.vnd()).toList());
            return row;
        }).toList();
        return new Table(type, Columns.forType(type), rows, coverage,
                0, List.of());
    }

    private Optional<SupportPerformance.Snapshot> published() {
        return cache.current().filter(snapshot -> snapshot.generation() == SupportPerformance.Generation.READY);
    }

    @Override
    public String newRequestBlocker(Window window) {
        var snapshot = window == null ? null : published().filter(value -> value.sourceVersion().equals(window.sourceVersion())).orElse(null);
        return newRequestBlocker(window, snapshot);
    }

    private String newRequestBlocker(Window window, SupportPerformance.Snapshot snapshot) {
        if (cache.refreshFailed()) return "EXPORT_REFRESH_FAILED";
        if (window == null) return null;
        if (snapshot == null) return "EXPORT_SOURCE_UNAVAILABLE";
        if (snapshot.booked() == null) return "EXPORT_GENERATION_UPGRADING";
        if (cache.staleForLeaderboardOrExport(snapshot)) return "EXPORT_DATA_STALE";
        return null;
    }

    private static boolean visible(EventAttribution attribution, Scope scope, Long actor) {
        return switch (scope.kind()) {
            case "SELF" -> attribution.state() != SupportPerformance.AttributionState.UNKNOWN && actor.equals(attribution.agentId());
            case "MANAGED_GROUPS" -> attribution.state() == SupportPerformance.AttributionState.ASSIGNED
                    && scope.groupIds().contains(String.valueOf(attribution.groupId()));
            case "ALL" -> true;
            default -> false;
        };
    }

    private Table detail(Type type, Window window, Scope scope, Long actor, SupportPerformance.Snapshot snapshot,
            SupportPerformance.Month month, Coverage coverage, boolean completeCustomerDetail) {
        var portfolio = snapshot.booked().events().stream().filter(event -> event.effectiveAt().isBefore(month.to())
                && visible(event.attribution(), scope, actor)).toList();
        var monthEvents = portfolio.stream().filter(event -> month.contains(event.effectiveAt())).toList();
        if (monthEvents.isEmpty()) return new Table(type, Columns.forType(type), List.of(), coverage, 0, List.of());
        var ids = monthEvents.stream().map(Event::customerId).distinct().toList();
        Map<Long, RootDisplayRow> allowed = new LinkedHashMap<>();
        for (var readScope : scope.currentCustomerScopes(actor)) {
            for (int offset = 0; offset < ids.size(); offset += 200) {
                analytics.rootDisplayRows(readScope, ids.subList(offset, Math.min(offset + 200, ids.size())))
                        .forEach(row -> allowed.put(row.customerId(), row));
            }
        }
        var disclosed = monthEvents.stream().filter(event -> identifiable(event, allowed)).toList();
        var identities = names.identitiesByIds(disclosed.stream().map(event -> event.attribution().agentId()).toList());
        List<Map<String, String>> rows = new ArrayList<>();
        if (type == Type.CUSTOMER_DETAIL) {
            var cumulative = portfolio.stream().filter(event -> identifiable(event, allowed))
                    .filter(event -> coverage.status() == Status.COMPLETE || countsTowardPerformance(event))
                    .collect(Collectors.toMap(CustomerAgent::of, Event::deltaUsdt, BigDecimal::add));
            disclosed.stream().collect(Collectors.groupingBy(CustomerAgent::of, LinkedHashMap::new, Collectors.toList()))
                    .forEach((key, events) -> rows.add(customer(window, month, coverage, events, allowed.get(key.customerId()),
                            identities.get(key.agentId()), cumulative.get(key),
                            snapshot.bindings().stream().filter(binding -> binding.customerId() == key.customerId()
                                    && Objects.equals(key.agentId(), binding.attribution().agentId())
                                    && visible(binding.attribution(), scope, actor)).toList(), completeCustomerDetail)));
        } else {
            var groups = groupNames();
            disclosed.forEach(event -> rows.add(transaction(event, allowed.get(event.customerId()).customerNo(),
                    identities.get(event.attribution().agentId()), groups, coverage)));
        }
        var restricted = monthEvents.stream().filter(event -> !identifiable(event, allowed)).toList();
        if (!restricted.isEmpty()) {
            // One anonymous subtotal; none of its source identifiers enter the frozen export.
            Map<String, String> summary = new LinkedHashMap<>();
            String amount = coverage.status() != Status.COMPLETE
                    && restricted.stream().noneMatch(SupportPerformanceExportFacts::countsTowardPerformance)
                    ? null : decimal(restricted.stream().map(Event::deltaUsdt).reduce(BigDecimal.ZERO, BigDecimal::add));
            String reasons = java.util.stream.Stream.concat(coverage.reasons().stream(), java.util.stream.Stream.of("RESTRICTED_HISTORY"))
                    .collect(Collectors.joining(","));
            if (type == Type.CUSTOMER_DETAIL) {
                addContext(summary, window, coverage);
                summary.put("month", month.month());
                summary.put("performanceAmount", amount);
                summary.put("missingSources", reasons);
            } else {
                summary.put("status", "RESTRICTED_HISTORY");
                summary.put("performanceDeltaUsdt", amount);
                summary.put("coverageReason", reasons);
            }
            rows.add(summary);
        }
        return new Table(type, Columns.forType(type), List.copyOf(rows), coverage, restricted.isEmpty() ? 0 : 1,
                disclosed.stream().map(Event::customerId).distinct().toList());
    }

    private record CustomerAgent(long customerId, Long agentId) {
        static CustomerAgent of(Event event) { return new CustomerAgent(event.customerId(), event.attribution().agentId()); }
    }

    private Map<Long, String> groupNames() {
        return leaderboard.groups().stream().filter(group -> group.name() != null)
                .collect(Collectors.toMap(SupportLeaderboardMapper.Group::id, SupportLeaderboardMapper.Group::name));
    }

    private static boolean identifiable(Event event, Map<Long, RootDisplayRow> allowed) {
        return event.attribution().state() != SupportPerformance.AttributionState.UNKNOWN
                && allowed.containsKey(event.customerId());
    }

    private static boolean countsTowardPerformance(Event event) {
        return event.kind() != Kind.REFERENCE && event.kind() != Kind.WITHDRAWAL_REFERENCE;
    }

    private static Map<String, String> customer(Window window, SupportPerformance.Month month, Coverage coverage,
            List<Event> events, RootDisplayRow display, AdminIdentities.Identity agent, BigDecimal cumulative,
            List<SupportPerformance.Binding> bindings, boolean completeCustomerDetail) {
        Map<String, String> row = new LinkedHashMap<>();
        var subtotal = SupportPerformanceAggregation.subtotal(month.month(), events.get(0).attribution(), events);
        row.put("customerNo", display.customerNo());
        row.put("maskedNickname", completeCustomerDetail ? display.nickname() : SupportPerformance.maskNickname(display.nickname()));
        row.put("eventAgent", agent == null ? null : agent.displayName());
        row.put("eventAgentAlias", agent == null ? null : agent.alias());
        var periods = new LinkedHashSet<String>();
        java.util.stream.Stream.concat(events.stream().map(Event::bindingPeriod).filter(Objects::nonNull),
                bindings.stream().map(binding -> new SupportPerformance.BindingPeriod(binding.from(), binding.to())))
                .sorted(Comparator.comparing(SupportPerformance.BindingPeriod::from)).forEach(period -> {
                    Instant start = period.from().isBefore(month.from()) ? month.from() : period.from();
                    Instant end = period.to() == null || period.to().isAfter(month.to()) ? month.to() : period.to();
                    if (start.isBefore(end)) periods.add(start + "/" + end);
                });
        if (!periods.isEmpty()) row.put("bindingPeriods", String.join("; ", periods));
        row.put("month", month.month());
        subtotal.inflows().forEach((channel, amount) -> row.put("inflowByChannel." + channel, decimal(amount)));
        row.put("correctionTotal", total(subtotal.corrections()));
        subtotal.withdrawals().forEach((channel, withdrawal) ->
                row.put("withdrawalByChannel." + channel + ".walletDebited", decimal(withdrawal.walletDebitedUsdt())));
        fillReferences(row, "", events);
        row.put("performanceAmount", performanceAmount(subtotal, coverage));
        row.put("customerAgentCumulativePerformance", decimal(cumulative));
        addContext(row, window, coverage);
        return row;
    }

    private static Map<String, String> transaction(Event event, String customerNo, AdminIdentities.Identity agent,
            Map<Long, String> groups, Coverage coverage) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("effectiveAt", event.effectiveAt().toString());
        row.put("occurredAt", event.occurredAt() == null ? null : event.occurredAt().toString());
        row.put("customerNo", customerNo);
        row.put("eventAgent", agent == null ? null : agent.displayName());
        row.put("eventAgentAlias", agent == null ? null : agent.alias());
        if (event.attribution().groupId() != null) row.put("eventGroup", groups.get(event.attribution().groupId()));
        row.put("kind", event.kind() == Kind.WITHDRAWAL_REFERENCE ? "WITHDRAWAL"
                : event.kind() == Kind.REFERENCE ? event.sourceStatus() : event.kind().name());
        if (event.devicePurchase()) row.put("referenceCategories", "DEVICE_PURCHASE");
        else if (event.kind() == Kind.REFERENCE) row.put("referenceCategories", event.sourceStatus());
        if (refund(event)) row.put("referenceCategories", "REFUND");
        row.put("channel", event.channel());
        row.put("network", event.network());
        row.put("businessNo", event.businessNo());
        row.put("businessAmount", decimal(event.vndBusiness() ? event.vnd() : event.amountUsdt()));
        row.put("businessCurrency", event.vndBusiness() ? event.vnd() == null ? null : "VND"
                : event.amountUsdt() == null ? null : SupportPerformance.CURRENCY);
        row.put("roundingAdjustmentUsdt", decimal(event.roundingUsdt()));
        row.put("totalPaidUsdt", decimal(event.totalPaidUsdt()));
        boolean excludedWithdrawal = event.kind() == Kind.WITHDRAWAL_REFERENCE && !"CONFIRMED".equals(event.sourceStatus());
        row.put("performanceDeltaUsdt", event.settlementUnknown() && !excludedWithdrawal ? null : decimal(event.deltaUsdt()));
        if (event.kind() == Kind.WITHDRAWAL) row.put("walletDebitUsdt", decimal(event.amountUsdt()));
        row.put("withdrawalFeeUsdt", decimal(event.feeUsdt()));
        row.put("channelFeeUsdt", decimal(event.channelFeeUsdt()));
        row.put("networkFeeUsdt", decimal(event.networkFeeUsdt()));
        row.put("receivedUsdt", decimal(event.receivedUsdt()));
        row.put("vndAmount", decimal(event.vnd() == null || event.kind() != Kind.CORRECTION || event.deltaUsdt().signum() >= 0
                ? event.vnd() : event.vnd().negate()));
        row.put("sourceStatus", event.sourceStatus());
        row.put("status", event.performanceStatus());
        row.put("originalBusinessNo", event.originalBusinessNo());
        var reasons = new LinkedHashSet<>(coverage.reasons());
        reasons.addAll(event.factReasons());
        event.missingAmounts(true).forEach((column, reason) -> {
            if (excludedWithdrawal && "WITHDRAWAL_SETTLEMENT_UNVERIFIED".equals(reason)) return;
            if (row.get(column) == null) row.put(column, "未知");
            if ("businessAmount".equals(column)) row.put("businessCurrency", "未知");
            reasons.add(SupportPerformanceExportService.label(column) + "：" + reason);
        });
        row.put("coverageReason", String.join("，", reasons));
        return row;
    }

    private static Map<String, String> values(MonthlySubtotal subtotal, Window window,
            AdminIdentities.Identity agent, Map<Long, String> groupNames, Coverage coverage) {
        Map<String, String> row = new LinkedHashMap<>();
        var attribution = subtotal.attribution();
        if (attribution.agentId() != null) {
            row.put("agent", agent == null ? null : agent.displayName());
            row.put("agentAlias", agent == null ? null : agent.alias());
        } else {
            row.put("agent", attribution.state() == SupportPerformance.AttributionState.UNASSIGNED ? "未分配" : "归属未知");
        }
        if (attribution.groupId() != null) row.put("group", groupNames.get(attribution.groupId()));
        row.put("month", subtotal.month());
        row.put("performanceAmount", performanceAmount(subtotal, coverage));
        row.put("inflowTotal", total(subtotal.inflows()));
        row.put("correctionTotal", total(subtotal.corrections()));
        subtotal.inflows().forEach((channel, amount) -> row.put("inflowByChannel." + channel, decimal(amount)));
        subtotal.corrections().forEach((channel, amount) -> row.put("correctionByChannel." + channel, decimal(amount)));
        if (!subtotal.withdrawals().isEmpty()) {
            var debit = subtotal.withdrawals().values().stream().map(SupportPerformance.WithdrawalSubtotal::walletDebitedUsdt)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            row.put("withdrawalTotal", decimal(debit));
            subtotal.withdrawals().forEach((channel, amount) -> {
                String prefix = "withdrawalByChannel." + channel + ".";
                row.put(prefix + "walletDebited", decimal(amount.walletDebitedUsdt()));
                row.put(prefix + "fee", decimal(amount.feeUsdt()));
                row.put(prefix + "netReceived", decimal(amount.receivedUsdt()));
                if ("VN_BANK".equals(channel)) row.put("vndReference.bankPayoutReceived", decimal(amount.receivedVnd()));
            });
        }
        if (coverage.status() == Status.COMPLETE) {
            zeroIfMissing(row, "inflowTotal");
            zeroIfMissing(row, "correctionTotal");
            zeroIfMissing(row, "withdrawalTotal");
            SupportPerformance.INFLOW_CHANNELS.forEach(channel -> {
                zeroIfMissing(row, "inflowByChannel." + channel);
                zeroIfMissing(row, "correctionByChannel." + channel);
            });
            SupportPerformance.WITHDRAWAL_CHANNELS.forEach(channel -> zeroIfMissing(row, "withdrawalByChannel." + channel + ".walletDebited"));
        }
        addContext(row, window, coverage);
        return row;
    }

    private static void addContext(Map<String, String> row, Window window, Coverage coverage) {
        row.put("asOf", window.asOf());
        row.put("businessZone", window.businessZone());
        row.put("coverage", coverage.status().name());
        row.put("missingSources", String.join(",", coverage.reasons()));
    }

    private static String performanceAmount(MonthlySubtotal subtotal, Coverage coverage) {
        if (coverage.status() != Status.COMPLETE && subtotal.inflows().isEmpty() && subtotal.withdrawals().isEmpty()) return null;
        return decimal(subtotal.performanceUsdt());
    }

    private static void fillReferences(Map<String, String> row, String prefix, List<Event> events) {
        putTotal(row, prefix + "devicePurchases", events.stream().filter(Event::devicePurchase).map(Event::amountUsdt).toList());
        putTotal(row, prefix + "refunds", events.stream().filter(SupportPerformanceExportFacts::refund).map(Event::amountUsdt).toList());
        putTotal(row, prefix + "manualCredits", events.stream().filter(event -> "MANUAL_CREDIT".equals(event.sourceStatus()))
                .map(Event::amountUsdt).toList());
        putTotal(row, prefix + "rewardsCredited", events.stream().filter(event -> "REWARD".equals(event.sourceStatus()))
                .map(Event::amountUsdt).toList());
    }

    private static void zeroIfMissing(Map<String, String> row, String column) {
        if (row.get(column) == null) row.put(column, "0");
    }

    private static boolean refund(Event event) {
        return "REFUND".equals(event.sourceStatus()) || "EXTERNAL_REFUND_CONFIRMED".equals(event.sourceStatus());
    }

    private static void putTotal(Map<String, String> row, String field, List<BigDecimal> amounts) {
        if (!amounts.isEmpty()) row.put(field, decimal(amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add)));
    }

    private static String total(Map<String, BigDecimal> amounts) {
        return amounts.isEmpty() ? null : decimal(amounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private static String decimal(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toPlainString();
    }
}
