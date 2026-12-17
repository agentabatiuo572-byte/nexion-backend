package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.domain.SupportPerformance.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Shared counts for the authorized monthly fact set. */
public final class SupportPerformanceMetrics {
    private SupportPerformanceMetrics() { }

    public static Map<String, Long> counts(Snapshot snapshot, Instant from, Instant to, List<Event> events,
                                           Predicate<EventAttribution> scope) {
        return counts(snapshot, from, to, events, scope, snapshot.firstPayments());
    }

    public static Map<String, Long> counts(Snapshot snapshot, Instant from, Instant to, List<Event> events,
                                           Predicate<EventAttribution> scope, List<FirstPayment> firstPayments) {
        var bindings = snapshot.bindings().stream().filter(binding -> scope.test(binding.attribution())).toList();
        var bound = new java.util.HashSet<Long>();
        for (var binding : bindings) {
            if (binding.from().isBefore(to) && (binding.to() == null || !binding.to().isBefore(to))) {
                bound.add(binding.customerId());
            }
        }
        var balance = new HashMap<Long, BigDecimal>();
        for (var event : events) {
            if (event.kind() == Kind.INFLOW || event.kind() == Kind.CORRECTION || event.kind() == Kind.WITHDRAWAL)
                balance.merge(event.customerId(), event.deltaUsdt(), BigDecimal::add);
        }
        var counts = new LinkedHashMap<String, Long>();
        counts.put("boundAtCutoff", (long) bound.size());
        counts.putAll(monthlyCustomerActivity(from, to, bindings, events));
        counts.put("firstPayment", firstPayments.stream()
                .filter(first -> first.confirmed() && "USDT".equals(first.currency()) && scope.test(first.attribution())
                        && SupportPerformance.contains(from, to, first.at())).count());
        counts.put("negativePerformance", balance.values().stream().filter(amount -> amount.signum() < 0).count());
        return counts;
    }

    static Map<String, Long> monthlyCustomerActivity(Instant from, Instant to, List<Binding> bindings, List<Event> events) {
        return customerActivity(from, to, bindings, events, binding -> true);
    }

    static Map<String, Long> customerActivity(Instant from, Instant to, List<Binding> bindings, List<Event> events,
                                             Predicate<Binding> scope) {
        var activity = new LinkedHashMap<String, Long>();
        activity.put("newlyBound", firstBindings(bindings, to).stream()
                .filter(binding -> !binding.from().isBefore(from) && scope.test(binding)).count());
        activity.put("withInflow", distinct(events, Kind.INFLOW));
        activity.put("withWithdrawal", distinct(events, Kind.WITHDRAWAL));
        return activity;
    }

    /** For a leaderboard row select over that agent's whole history before testing dates or groups. */
    static Collection<Binding> firstBindings(List<Binding> bindings, Instant to) {
        var firstBinding = new HashMap<Long, Binding>();
        for (var binding : bindings) {
            if (binding.from().isBefore(to)) {
                firstBinding.merge(binding.customerId(), binding,
                        (left, right) -> left.from().isAfter(right.from()) ? right : left);
            }
        }
        return firstBinding.values();
    }

    private static long distinct(List<Event> events, Kind kind) {
        return events.stream().filter(event -> event.kind() == kind).mapToLong(Event::customerId).distinct().count();
    }
}
