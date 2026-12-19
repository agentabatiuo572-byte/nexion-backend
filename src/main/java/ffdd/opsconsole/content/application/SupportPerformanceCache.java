package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import ffdd.opsconsole.content.domain.SupportLeaderboard.Board;
import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.mapper.SupportLeaderboardMapper;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.Evidence;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.Point;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.Witness;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * B80 v2 publication cache. Its names/lock are deliberately separate from the analytics v1
 * and leaderboard v1 stores, so old readers and rollback paths never observe a new generation.
 */
@Service
public class SupportPerformanceCache {
    // The v8 reader rejects new account fields. Keep its sharded publications intact for rollback.
    private static final String PREFIX = "uvel:support:performance:";
    private static final String V8 = PREFIX + "v8:";
    private static final String CURRENT = PREFIX + "v9:";
    static final String SNAPSHOT_KEY = CURRENT + "snapshot";
    static final String LOCK_KEY = CURRENT + "lock";
    static final String FAILED_KEY = CURRENT + "refresh-failed";
    private static final String CUTOFF_KEY = CURRENT + "cutoff";
    private static final String DAY_PREFIX = CURRENT + "day:";
    static final Duration LOCK_LEASE = Duration.ofMinutes(2);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        return redis.call('DEL', KEYS[1])
        """, Long.class);
    private static final DefaultRedisScript<Long> MARK_FAILED = new DefaultRedisScript<>("""
        local cutoff = redis.call('GET', KEYS[1])
        if cutoff and tonumber(cutoff) >= tonumber(ARGV[1]) then return 0 end
        local failure = redis.call('GET', KEYS[2])
        if failure and tonumber(failure) >= tonumber(ARGV[1]) then return 0 end
        redis.call('SET', KEYS[2], ARGV[1])
        return 1
        """, Long.class);
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final AtomicReference<Decoded> decoded = new AtomicReference<>();
    private final AtomicReference<Decoded> previousDay = new AtomicReference<>();
    private record Decoded(String key, SupportSnapshotRedis.Revision revision, String payload,
                           DaySnapshot publication, String fallbackPrefix) { }

    @org.springframework.beans.factory.annotation.Autowired
    SupportPerformanceCache(SupportSnapshotRedis snapshots, Clock clock) {
        this(snapshots.template, clock);
    }

    public SupportPerformanceCache(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    record RankEvidence(List<SupportLeaderboardMapper.Account> accounts,
                        List<SupportLeaderboardMapper.QualificationInterval> qualifications,
                        List<SupportLeaderboardMapper.MemberInterval> memberships,
                        List<SupportLeaderboardMapper.Group> groups,
                        List<SupportLeaderboardMapper.Binding> bindings, LocalDateTime cutover) {
        static RankEvidence capture(SupportLeaderboardMapper mapper) {
            return new RankEvidence(mapper.accounts(), mapper.qualifications(), mapper.memberships(),
                    mapper.groups(), mapper.currentBindings(), mapper.qualificationCutoverUtc());
        }
    }
    // Only the publishing worker knows which gaps are solely missing finance receipts.
    // Keep the Redis format compatible. A restored snapshot cannot authorize a new review.
    record DaySnapshot(SupportPerformance.Snapshot snapshot, RankEvidence evidence,
            @com.fasterxml.jackson.annotation.JsonIgnore Map<String, Set<String>> eligible) {
        DaySnapshot {
            eligible = eligible == null ? Map.of() : Map.copyOf(eligible);
        }
        DaySnapshot(SupportPerformance.Snapshot snapshot, RankEvidence evidence) {
            this(snapshot, evidence, Map.of());
        }
    }

    public Set<String> pendingReview(SupportPerformance.Snapshot snapshot, String month) {
        var current = decoded.get();
        return current != null && current.publication().snapshot() == snapshot
                ? current.publication().eligible().getOrDefault(month, Set.of()) : Set.of();
    }

    // Only update the exact generation which supplied the evidence, after the audit and
    // receipt have committed. The sampler reads persisted receipts for all future windows.
    void reviewed(String version, String month, Set<String> approved) {
        synchronized (decoded) {
            var current = decoded.get();
            if (current == null) return;
            var publication = current.publication();
            var old = publication.snapshot();
            if (!version.equals(old.sourceVersion()) || !pendingReview(old, month).containsAll(approved)) return;
            var months = old.months().stream().map(row -> row.month().equals(month)
                    ? SupportPerformanceReviewService.reviewed(row, approved) : row).toList();
            var updated = new SupportPerformance.Snapshot(old.definitionVersion(), old.sourceVersion(), old.historyStart(),
                    old.asOf(), old.generation(), months, old.events(), old.directPurchaseIssues(), old.monthlySubtotals(),
                    old.bindings(), old.firstPayments(), old.firstHistoryReady(), old.publishedAt(), old.booked());
            var remaining = new HashMap<>(publication.eligible());
            remaining.put(month, remaining.get(month).stream().filter(key -> !approved.contains(key))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()));
            decoded.compareAndSet(current, new Decoded(current.key(), current.revision(), current.payload(),
                    new DaySnapshot(updated, publication.evidence(), remaining), current.fallbackPrefix()));
        }
    }

    DaySnapshot priorDay(LocalDate day, Board board) {
        try {
            String suffix = day.minusDays(1) + ":" + board.name();
            return readPublication(DAY_PREFIX + suffix, previousDay);
        } catch (java.io.IOException | DataAccessException unavailable) {
            return null;
        }
    }

    java.util.function.Function<List<Point>, Map<String, List<Evidence>>> historyReader(
            SupportPerformanceHistoryMapper mapper, Instant asOf) {
        var calendar = BusinessCalendar.legacy();
        var openMonth = calendar.month(asOf);
        var closedEnd = LocalDateTime.ofInstant(calendar.startOf(openMonth.atDay(1)), ZoneOffset.UTC);
        return new java.util.function.Function<>() {
            private List<Witness> witnesses;
            private final Map<YearMonth, String> revisions = new HashMap<>();

            @Override
            public Map<String, List<Evidence>> apply(List<Point> points) {
                var byMonth = points.stream().collect(java.util.stream.Collectors.groupingBy(
                        point -> calendar.month(point.atUtc().toInstant(ZoneOffset.UTC)), java.util.TreeMap::new,
                        java.util.stream.Collectors.toList()));
                var result = new HashMap<String, List<Evidence>>();
                byMonth.forEach((month, batch) -> {
                    if (!month.isBefore(openMonth)) {
                        readEvidence(mapper, batch, result);
                        return;
                    }
                    if (witnesses == null) witnesses = mapper.checkpointWitnesses(closedEnd);
                    var end = LocalDateTime.ofInstant(calendar.startOf(month.plusMonths(1).atDay(1)), ZoneOffset.UTC);
                    var revision = revisions.computeIfAbsent(month, unused -> SupportPerformance.digest(witnesses.stream()
                            .filter(row -> row.startsAt().isBefore(end))
                            .toList().toString()));
                    var ordered = batch.stream().sorted(Comparator.comparing(Point::eventId)
                            .thenComparingLong(Point::customerId).thenComparing(Point::atUtc)).toList();
                    readMonthEvidence(mapper, ordered, result, month, revision);
                });
                return result;
            }
        };
    }

    private void readMonthEvidence(SupportPerformanceHistoryMapper mapper, List<Point> points,
            Map<String, List<Evidence>> target, YearMonth month, String revision) {
        String key = "uvel:support:performance:v6:history:" + month + ":"
                + SupportPerformance.digest(revision + "|" + points);
        try {
            String stored = redis.opsForValue().get(key);
            if (stored != null) {
                target.putAll(json.readValue(stored, new TypeReference<Map<String, List<Evidence>>>() { }));
                return;
            }
        } catch (java.io.IOException | DataAccessException unavailable) {
            // The SQL evidence remains authoritative when the checkpoint is unavailable.
            readEvidence(mapper, points, target);
            return;
        }
        var monthEvidence = new HashMap<String, List<Evidence>>();
        readEvidence(mapper, points, monthEvidence);
        try {
            redis.opsForValue().set(key, json.writeValueAsString(monthEvidence), Duration.ofDays(30));
        } catch (java.io.IOException | DataAccessException unavailable) {
            // The complete current read is still usable; the next run may recreate the checkpoint.
        }
        target.putAll(monthEvidence);
    }

    private static void readEvidence(SupportPerformanceHistoryMapper mapper, List<Point> points,
            Map<String, List<Evidence>> result) {
        for (int offset = 0; offset < points.size(); offset += 200) {
            mapper.atEvents(points.subList(offset, Math.min(offset + 200, points.size()))).forEach(row ->
                    result.computeIfAbsent(row.eventId(), unused -> new ArrayList<>()).add(row));
        }
    }

    /** Each bounded, closed-month subtotal is independently recoverable after a restart. */
    List<SupportPerformance.MonthlySubtotal> monthlySubtotals(SupportPerformance.Month month,
            List<SupportPerformance.Event> events) {
        if (!month.to().equals(month.calendarEnd())) {
            return SupportPerformanceAggregation.byMonth(List.of(month), events);
        }
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            for (var event : events) {
                hash.update(json.writeValueAsBytes(event));
                hash.update((byte) '\n');
            }
            String key = "uvel:support:performance:v6:month:" + month.month() + ":"
                    + HexFormat.of().formatHex(hash.digest());
            try {
                String stored = redis.opsForValue().get(key);
                if (stored != null) return json.readValue(stored, new TypeReference<>() { });
            } catch (java.io.IOException | DataAccessException unavailable) {
                // Rebuild the derived totals from this capture.
            }
            var totals = SupportPerformanceAggregation.byMonth(List.of(month), events);
            try {
                redis.opsForValue().set(key, json.writeValueAsString(totals), Duration.ofDays(30));
            } catch (java.io.IOException | DataAccessException unavailable) {
                // Derived totals are still valid for the current publication.
            }
            return totals;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } catch (java.io.IOException failure) {
            throw new IllegalArgumentException("SUPPORT_PERFORMANCE_GENERATION_INVALID", failure);
        }
    }

    public Optional<SupportPerformance.Snapshot> current() {
        return currentPublication().map(DaySnapshot::snapshot);
    }

    Optional<DaySnapshot> currentPublication() {
        try {
            return Optional.ofNullable(readPublication(SNAPSHOT_KEY, decoded));
        } catch (DataAccessException failure) { throw unavailable(); }
        catch (java.io.IOException | RuntimeException failure) {
            throw new BizException(503, "SUPPORT_PERFORMANCE_CACHE_INVALID");
        }
    }

    private DaySnapshot readPublication(String key, AtomicReference<Decoded> memo)
            throws java.io.IOException {
        // Only one full load per process on a version change. Keep one prior day, not one per board.
        synchronized (memo) {
            boolean current = key.equals(SNAPSHOT_KEY);
            String suffix = key.substring(CURRENT.length());
            Decoded previous = memo.get();
            String payload = null, revisionKey = null, version = null, fallbackPrefix = null;
            List<String> legacyKeys = null;
            for (String prefix : List.of(CURRENT, V8, PREFIX + "v7:", PREFIX + "v6:")) {
                key = prefix + suffix;
                revisionKey = current ? prefix + "cutoff" : null;
                boolean sharded = CURRENT.equals(prefix) || V8.equals(prefix);
                if (sharded) {
                    version = SupportSnapshotShards.version(redis, key, revisionKey);
                } else {
                    // v7 and v6 stored each board in one value. Only the current snapshot has a cutoff.
                    legacyKeys = current ? List.of(revisionKey, key) : List.of(key);
                    version = SupportSnapshotRedis.version(redis, legacyKeys);
                }
                if (previous != null && previous.key().equals(key) && previous.revision().matches(version)) {
                    return previous.publication();
                }
                payload = sharded ? SupportSnapshotShards.read(redis, key, revisionKey, prefix + "snapshot")
                        : redis.opsForValue().get(key);
                if (payload != null) {
                    if (!CURRENT.equals(prefix)) fallbackPrefix = prefix;
                    break;
                }
            }
            if (payload == null) return null;
            if (!current) payload = LegacyPerformanceDays.decode(payload);
            var publication = previous != null && payload.equals(previous.payload())
                    ? previous.publication() : json.readValue(payload, DaySnapshot.class);
            if (current && publication.snapshot().asOf().isAfter(Instant.now().plusSeconds(5))) throw invalid();
            if (version == null || version.equals(legacyKeys == null
                    ? SupportSnapshotShards.version(redis, key, revisionKey)
                    : SupportSnapshotRedis.version(redis, legacyKeys))) {
                memo.set(new Decoded(key, new SupportSnapshotRedis.Revision(version),
                        version == null ? payload : null, publication, fallbackPrefix));
            }
            return publication;
        }
    }

    /** A v2 publication is one complete generation; its key is never shared with v1. */
    boolean publish(SupportPerformance.Snapshot snapshot, RankEvidence evidence) {
        return publish(snapshot, evidence, Map.of());
    }

    boolean publish(SupportPerformance.Snapshot snapshot, RankEvidence evidence, Map<String, Set<String>> eligible) {
        if (snapshot == null) throw new IllegalArgumentException("SUPPORT_PERFORMANCE_GENERATION_REQUIRED");
        String token = UUID.randomUUID().toString();
        try {
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK_KEY, token, LOCK_LEASE))) return false;
        } catch (DataAccessException failure) { throw unavailable(); }
        try {
            snapshot = snapshot.published(Instant.now());
            var publication = new DaySnapshot(snapshot, evidence, eligible);
            var calendar = BusinessCalendar.legacy();
            var sampleDay = calendar.dateAt(snapshot.asOf());
            var parts = new SupportSnapshotShards.Parts(redis, SNAPSHOT_KEY, sampleDay.toString());
            try (parts) {
                json.writeValue(parts, publication);
            }
            String day = DAY_PREFIX + sampleDay;
            var month = snapshot.months().isEmpty() ? null : snapshot.months().get(snapshot.months().size() - 1);
            var booked = snapshot.booked();
            boolean sameDay = month != null && calendar.dateAt(snapshot.publishedAt()).equals(sampleDay);
            String revision = cutoffMicros(snapshot.asOf());
            boolean published = SupportSnapshotShards.publish(redis, LOCK_KEY, SNAPSHOT_KEY, CUTOFF_KEY, token,
                    revision, parts, FAILED_KEY, Map.of(
                    day + ":customers", sameDay, day + ":netContribution", sameDay && booked != null
                            && booked.amountCoverage(month.from(), month.to()) == SupportPerformance.Coverage.COMPLETE,
                    day + ":firstPayment", sameDay && booked != null));
            if (published) decoded.set(new Decoded(SNAPSHOT_KEY, new SupportSnapshotRedis.Revision(revision),
                    null, publication, null));
            return published;
        } catch (java.io.IOException failure) {
            throw new IllegalArgumentException("SUPPORT_PERFORMANCE_GENERATION_INVALID", failure);
        } catch (DataAccessException failure) {
            throw unavailable();
        } finally {
            try { redis.execute(RELEASE, List.of(LOCK_KEY), token); }
            catch (DataAccessException ignored) { /* lease will expire */ }
        }
    }

    public boolean refreshFailed() {
        try {
            if (Boolean.TRUE.equals(redis.hasKey(FAILED_KEY))) return true;
            var current = decoded.get();
            return current != null && current.fallbackPrefix() != null
                    && Boolean.TRUE.equals(redis.hasKey(current.fallbackPrefix() + "refresh-failed"));
        } catch (DataAccessException failure) { throw unavailable(); }
    }

    public boolean staleForLeaderboardOrExport(SupportPerformance.Snapshot snapshot) {
        return clock.instant().isAfter(snapshot.asOf().plus(Duration.ofMinutes(20)));
    }

    void markRefreshFailed(Instant asOf) {
        try { redis.execute(MARK_FAILED, List.of(CUTOFF_KEY, FAILED_KEY), cutoffMicros(asOf)); }
        catch (DataAccessException unavailable) { /* A reader cannot establish freshness while Redis is unavailable. */ }
    }

    private static String cutoffMicros(Instant asOf) {
        return Long.toString(asOf.getEpochSecond() * 1_000_000 + asOf.getNano() / 1_000);
    }

    private static BizException unavailable() {
        return new BizException(503, "SUPPORT_PERFORMANCE_CACHE_UNAVAILABLE");
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("SUPPORT_PERFORMANCE_CACHE_INVALID");
    }
}
