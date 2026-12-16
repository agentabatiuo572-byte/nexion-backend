package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.user.mapper.TeamStatisticsMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** C1/M1 invitation statistics. Each request holds one publication across filtering, sorting and paging. */
@ApplicationService
public class TeamStatistics {
    private static final Logger LOG = LoggerFactory.getLogger(TeamStatistics.class);
    private final TeamStatisticsMapper mapper;
    private final TransactionTemplate read;
    private final AtomicReference<Snapshot> published =
            new AtomicReference<>(new Snapshot(null, null, Map.of(), false));

    public TeamStatistics(TeamStatisticsMapper mapper, PlatformTransactionManager transactions) {
        this.mapper = mapper;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Snapshot current() {
        return published.get();
    }

    public static String userNo(long id) {
        String digits = Long.toString(id);
        return "U" + "0".repeat(Math.max(0, 8 - digits.length())) + digits;
    }

    @Scheduled(fixedRate = 60_000)
    public void refresh() {
        long start = System.nanoTime();
        try {
            Source source = read.execute(tx -> readSource());
            Map<Long, Entry> entries = aggregate(source.nodes);
            long[] sizes = entries.values().stream().map(Entry::stats)
                    .filter(s -> s != null && s.reason == null && s.total.count > 0)
                    .mapToLong(s -> s.total.count).sorted().toArray();
            int n = sizes.length;
            double median = n == 0 ? 0 : (sizes[(n - 1) / 2] + sizes[n / 2]) / 2.0;
            published.set(new Snapshot(UUID.randomUUID().toString(), source.observedAt, entries, false));
            LOG.info("team_statistics_published sourceUsers={} sourceOrders={} users={} nonEmptyTeams={} "
                            + "medianTeam={} maxTeam={} elapsedMs={}",
                    source.nodes.size(), source.orders, source.users, n, median, n == 0 ? 0 : sizes[n - 1],
                    (System.nanoTime() - start) / 1_000_000);
        } catch (RuntimeException ex) {
            // Keep the last complete publication and its original cut, including when the transaction failed.
            Snapshot old = current();
            published.set(new Snapshot(old.version, old.observedAt, old.entries, true));
            LOG.error("team_statistics_refresh_failed elapsedMs={}", (System.nanoTime() - start) / 1_000_000, ex);
        }
    }

    private record Source(LocalDateTime observedAt, long orders, long users, Map<Long, Node> nodes) {}

    private Source readSource() {
        // The first InnoDB read establishes the cut. A truncated user tree must never replace a complete tree.
        var cut = mapper.cut();
        Map<Long, Node> nodes = new HashMap<>();
        long users = 0;
        for (var row : mapper.users()) {
            UserIdentity identity = row.deleted() ? null : new UserIdentity(userNo(row.id()), row.nickname(), row.registeredAt());
            nodes.put(row.id(), new Node(row.id(), row.sponsorId(), row.sandbox(), identity, row.expected()));
            if (!row.deleted()) users++;
        }
        if (nodes.size() != cut.users()) throw new IllegalStateException("TEAM_USER_READ_INCOMPLETE");
        for (var order : mapper.orders()) {
            Node node = nodes.get(order.userId());
            if (node != null && node.identity != null) {
                node.orders.add(order.amountUsdt(), order.paidAt(), order.refunded(), order.refundedUsdt());
            }
        }
        return new Source(cut.observedAt(), cut.orders(), users, nodes);
    }

    private record Entry(UserIdentity identity, Inviter inviter, UserStats stats, List<Long> children) {}

    public static final class Snapshot {
        private final String version;
        private final LocalDateTime observedAt;
        private final LocalDateTime asOf;
        private final Map<Long, Entry> entries;
        private final boolean failed;

        private Snapshot(String version, LocalDateTime observedAt, Map<Long, Entry> entries, boolean failed) {
            this.version = version;
            this.observedAt = observedAt;
            this.asOf = observedAt == null ? null : BusinessCalendar.legacy().calendarTime(observedAt);
            this.entries = entries;
            this.failed = failed;
        }

        @JsonProperty("version") public String version() { return version; }
        @JsonProperty("asOf") public LocalDateTime asOf() { return asOf; }
        @JsonProperty("available") public boolean available() { return version != null; }
        @JsonProperty("lastUpdateFailed") public boolean lastUpdateFailed() { return failed; }

        @JsonProperty("status")
        public String status() {
            if (!available()) return "UNAVAILABLE";
            if (Instant.now().isAfter(observedAt.atZone(StorageTime.ZONE).toInstant().plusSeconds(120))) return "DELAYED";
            return failed ? "FAILED" : "READY";
        }

        public UserStats user(long userId) {
            Entry entry = entries.get(userId);
            return entry == null ? null : entry.stats;
        }

        public UserIdentity identity(long userId) {
            Entry entry = entries.get(userId);
            return entry == null ? null : entry.identity;
        }

        public Inviter inviter(long userId) {
            Entry entry = entries.get(userId);
            return entry == null ? Inviter.UNKNOWN : entry.inviter;
        }

        /** Only a requested deep team needs more than the seven exact, precomputed levels. */
        List<Group> distribution(long rootId) {
            var stats = user(rootId);
            if (stats.maxDepth == null) return List.of();
            if (stats.maxDepth <= 7) return stats.levels.subList(0, stats.maxDepth);
            var layers = new ArrayList<>(Collections.nCopies(stats.maxDepth, Group.EMPTY));
            members(rootId).forEach((id, depth) -> {
                int index = depth - 1;
                layers.set(index, layers.get(index).plus(Group.member(user(id).payment)));
            });
            return layers;
        }

        public Map<Long, Integer> members(long rootId) {
            UserStats root = user(rootId);
            if (root == null || root.reason != null || root.total.count == 0) return Map.of();
            Map<Long, Integer> depths = new LinkedHashMap<>();
            var pending = new ArrayDeque<Long>();
            pending.add(rootId);
            for (int depth = 1; !pending.isEmpty(); depth++) {
                for (int left = pending.size(); left > 0; left--) {
                    for (long child : entries.get(pending.remove()).children) {
                        if (entries.get(child).identity != null) depths.put(child, depth);
                        pending.add(child);
                    }
                }
            }
            return Collections.unmodifiableMap(depths);
        }
    }

    public record UserIdentity(String userNo, String nickname, LocalDateTime registeredAt) {}

    public record Inviter(@JsonIgnore Long userId, String nickname, String status) {
        private static final Inviter UNKNOWN = new Inviter(null, null, "UNKNOWN");
        private static final Inviter NONE = new Inviter(null, null, "NONE");
    }

    public record Payment(String status, Long orderCount,
                          @JsonSerialize(using = ToStringSerializer.class) BigDecimal amountUsdt,
                          LocalDateTime firstPaidAt, String reason, String firstPaidReason) {
        private static final Payment UNPAID = new Payment("UNPAID", 0L, BigDecimal.ZERO, null, null, "NO_VALID_PAID_ORDER");
    }

    /** Expected and received counts cover the same candidate set, including full and unresolved refunds. */
    private static final class Orders {
        private long remaining;
        private long paid;
        private BigDecimal amount = BigDecimal.ZERO;
        private boolean pending;
        private boolean missingTime;
        private LocalDateTime firstPaid;
        private LocalDateTime firstPending;

        private Orders(long expected) {
            remaining = expected;
        }

        private void add(BigDecimal gross, LocalDateTime at, boolean refunded, BigDecimal refund) {
            remaining--;
            if (refunded) {
                if (refund == null || refund.signum() <= 0 || refund.compareTo(gross) > 0) {
                    pending = true;
                    if (at == null) missingTime = true;
                    else if (firstPending == null || at.isBefore(firstPending)) firstPending = at;
                    return;
                }
                if (refund.compareTo(gross) == 0) return;
                gross = gross.subtract(refund);
            }
            paid++;
            amount = amount.add(gross);
            if (at == null) missingTime = true;
            else if (firstPaid == null || at.isBefore(firstPaid)) firstPaid = at;
        }

        private Payment result() {
            if (remaining != 0) return new Payment("UNKNOWN", null, null, null,
                    "ORDER_READ_INCOMPLETE", "FIRST_PAYMENT_UNKNOWN");
            if (paid == 0) return pending ? new Payment("UNKNOWN", null, null, null,
                    "REFUND_AMOUNT_UNKNOWN", "FIRST_PAYMENT_UNKNOWN") : Payment.UNPAID;
            boolean unknown = missingTime || firstPending != null && firstPending.isBefore(firstPaid);
            return new Payment("PAID", pending ? null : paid, pending ? null : amount,
                    unknown ? null : BusinessCalendar.legacy().calendarTime(firstPaid),
                    pending ? "REFUND_AMOUNT_UNKNOWN" : null, unknown ? "FIRST_PAYMENT_UNKNOWN" : null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Group(Long count, Long paidCount, Long orderCount,
                        @JsonSerialize(using = ToStringSerializer.class) BigDecimal amountUsdt, String reason) {
        private static final Group EMPTY = new Group(0L, 0L, 0L, BigDecimal.ZERO, null);

        private static Group member(Payment payment) {
            if ("UNKNOWN".equals(payment.status)) return new Group(1L, null, null, null, "MEMBER_PAYMENT_UNKNOWN");
            return new Group(1L, "PAID".equals(payment.status) ? 1L : 0L,
                    payment.orderCount, payment.amountUsdt, payment.reason);
        }

        private Group plus(Group other) {
            if (other.count == 0) return this;
            if (count == 0) return other;
            long people = count + other.count;
            if (paidCount == null || other.paidCount == null)
                return new Group(people, null, null, null, "MEMBER_PAYMENT_UNKNOWN");
            long payers = paidCount + other.paidCount;
            if (orderCount == null || other.orderCount == null)
                return new Group(people, payers, null, null, "REFUND_AMOUNT_UNKNOWN");
            return new Group(people, payers, orderCount + other.orderCount, amountUsdt.add(other.amountUsdt), null);
        }

        private Group countOnly() {
            return new Group(count, null, null, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UserStats(Payment payment, Group direct, Group indirect, Group total, Group firstSeven,
                            Group beyondSeven, List<Group> levels, Integer maxDepth, String reason) {
        public UserStats countsOnly() {
            return new UserStats(null, direct.countOnly(), indirect.countOnly(), total.countOnly(),
                    null, null, null, null, null);
        }

        public BigDecimal metric(String sortBy) {
            if (sortBy == null) return null;
            if ("TEAM_AMOUNT_USDT".equals(sortBy)) return total.amountUsdt;
            Long value = switch (sortBy) {
                case "TEAM_COUNT" -> total.count;
                case "TEAM_PAID_COUNT" -> total.paidCount;
                case "DIRECT_PAID_COUNT" -> direct.paidCount;
                case "DIRECT_COUNT" -> direct.count;
                default -> null;
            };
            return value == null ? null : BigDecimal.valueOf(value);
        }
    }

    /** Work buffers are discarded on publication. Slots 0..6 represent depths 1..7, slot 7 holds all deeper levels. */
    private static final class Node {
        private final long id;
        private final long sponsor;
        private final int sandbox;
        private final UserIdentity identity;
        private final Orders orders;
        private final List<Long> children = new ArrayList<>();
        private final Group[] layers = new Group[8];
        private int outstanding;
        private int maxDepth;
        private String reason;
        private Payment payment;

        private Node(long id, long sponsor, int sandbox, UserIdentity identity, long expected) {
            this.id = id;
            this.sponsor = sponsor;
            this.sandbox = sandbox;
            this.identity = identity;
            orders = new Orders(expected);
            Arrays.fill(layers, Group.EMPTY);
            if (sandbox != 0 && sandbox != 1) reason = "UNKNOWN_ENVIRONMENT";
        }

        private void include(Node child) {
            if (reason != null) return;
            if (child.reason != null || sandbox != child.sandbox) {
                reason = child.reason != null ? child.reason : "ENVIRONMENT_CONFLICT";
                return;
            }
            if (child.identity != null) layers[0] = layers[0].plus(Group.member(child.payment));
            // A deleted intermediate still shifts every descendant by one level.
            if (child.identity != null || child.maxDepth > 0) maxDepth = Math.max(maxDepth, child.maxDepth + 1);
            for (int i = 0; i < layers.length; i++) {
                int slot = Math.min(i + 1, 7);
                layers[slot] = layers[slot].plus(child.layers[i]);
            }
        }

        private Inviter inviter(Node parent) {
            if (sponsor == 0) return Inviter.NONE;
            if (parent == null || outstanding > 0 || sandbox != parent.sandbox || sandbox < 0 || sandbox > 1)
                return Inviter.UNKNOWN;
            return parent.identity == null ? new Inviter(parent.id, null, "DELETED")
                    : new Inviter(parent.id, parent.identity.nickname, "ACTIVE");
        }

        private UserStats stats() {
            if (identity == null) return null;
            if (outstanding > 0) reason = "CYCLE";
            if (reason != null) {
                Group unavailable = new Group(null, null, null, null, reason);
                return new UserStats(payment, unavailable, unavailable, unavailable, unavailable, unavailable,
                        Collections.nCopies(7, unavailable), null, reason);
            }
            Group middle = Group.EMPTY;
            for (int i = 1; i < 7; i++) middle = middle.plus(layers[i]);
            Group firstSeven = layers[0].plus(middle);
            return new UserStats(payment, layers[0], middle.plus(layers[7]), firstSeven.plus(layers[7]),
                    firstSeven, layers[7], List.copyOf(Arrays.asList(layers).subList(0, 7)),
                    maxDepth == 0 ? null : maxDepth, null);
        }
    }

    private static Map<Long, Entry> aggregate(Map<Long, Node> nodes) {
        for (Node child : nodes.values()) {
            Node parent = nodes.get(child.sponsor);
            if (parent != null) parent.children.add(child.id);
            if (child.identity != null) child.payment = child.orders.result();
        }
        var ready = new ArrayDeque<Node>();
        for (Node node : nodes.values()) {
            node.outstanding = node.children.size();
            if (node.outstanding == 0) ready.add(node);
        }
        // Each node has at most one parent. After pruning all leaves, only cycle participants remain.
        while (!ready.isEmpty()) {
            Node child = ready.remove();
            Node parent = nodes.get(child.sponsor);
            if (parent == null) continue;
            parent.include(child);
            if (--parent.outstanding == 0) ready.add(parent);
        }
        Map<Long, Entry> entries = new HashMap<>();
        for (Node node : nodes.values()) {
            entries.put(node.id, new Entry(node.identity, node.inviter(nodes.get(node.sponsor)),
                    node.stats(), List.copyOf(node.children)));
        }
        return Map.copyOf(entries);
    }
}
