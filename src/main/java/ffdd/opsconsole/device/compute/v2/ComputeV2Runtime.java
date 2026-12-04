package ffdd.opsconsole.device.compute.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import ffdd.opsconsole.device.compute.v2.ComputeV2Event.*;
import ffdd.opsconsole.device.compute.v2.ComputeV2Persistence.AdminCancellation;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Trusted adapters validate eligibility and real proof before entering this runtime. */
@Service
@ConditionalOnProperty(name = "nexion.compute-v2.enabled", havingValue = "true")
public class ComputeV2Runtime {
    private final ComputeV2RedisStore store;
    private final ComputeV2MessageLog log;
    private final ComputeV2Properties config;
    private final Clock clock;
    private final ComputeV2Persistence persistence;
    public record RuntimeView(ComputeV2Event event, String status, String executorId, Instant leaseExpiresAt,
            long pendingUsdtMicros, long pendingNexMicros) { }
    public record ReplacementView(ComputeV2Event event, String status, boolean executing, boolean exited) { }
    public record PendingSummary(long pendingUsdtMicros,long pendingNexMicros,long pendingTaskCount,long pendingNexTaskCount) { }
    public record PendingVerifiedSnapshot(PendingSummary summary,List<ComputeV2Event> events) {
        public PendingVerifiedSnapshot { events = List.copyOf(events); }
    }

    public ComputeV2Runtime(ComputeV2RedisStore store, ComputeV2MessageLog log, ComputeV2Properties config, Clock clock) {
        this(store,log,config,clock,null);
    }
    @Autowired
    public ComputeV2Runtime(ComputeV2RedisStore store,ComputeV2MessageLog log,ComputeV2Properties config,Clock clock,
            ComputeV2Persistence persistence) {
        this.store = store; this.log = log; this.config = config; this.clock = clock; this.persistence = persistence;
    }

    public record ReservedIssue(ComputeV2Event event, boolean historical) { }

    public ComputeV2Event issue(long userId, long deviceId, String instanceNo, TaskSnapshot frozen) {
        return confirmIssue(reserveIssue(userId,deviceId,instanceNo,frozen));
    }

    /** Reserve while the device owner is locked. Broker I/O happens after the SQL transaction. */
    public ReservedIssue reserveIssue(long userId, long deviceId, String instanceNo, TaskSnapshot frozen) {
        String request = userId + ":" + deviceId + ":" + frozen.requestId();
        String mapping = store.value("request:"+request);
        String cached = store.value("request-event:"+request);
        if (cached == null && mapping != null) cached = store.field("issued-events",mapping.substring(0,mapping.lastIndexOf('|')));
        if (cached != null) return new ReservedIssue(store.decode(cached,ComputeV2Event.class),false);
        String recoveredAt = store.value("recovered-at");
        boolean coldRequest = frozen.issuedAt().isBefore(clock.instant().minusSeconds(config.getPostedDedupSeconds()))
                || recoveredAt != null && frozen.issuedAt().toEpochMilli()<Long.parseLong(recoveredAt);
        if (mapping != null || coldRequest) return new ReservedIssue(historicalIssue(userId,deviceId,frozen.requestId()),true);
        if (!config.isAccepting()) throw new IllegalStateException("COMPUTE_V2_ADMISSION_PAUSED");
        String candidate = "CV2-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        List<?> reserved = store.reserve("reserve",request,Long.toString(deviceId),candidate,Long.toString(userId),
                Long.toString(clock.millis()),Integer.toString(config.getManagedCapacity()),
                Long.toString(config.getBacklogStopSeconds()*1000L),Integer.toString(config.getUnpersistedCapacity()),store.encode(frozen),
                Integer.toString(config.getDedupRetentionSeconds()),instanceNo,config.isAccepting() ? "1" : "0",Integer.toString(config.getPostedDedupSeconds()));
        String taskNo = reserved.get(0).toString(); long generation = Long.parseLong(reserved.get(1).toString());
        String issued = store.value("request-event:"+request);
        if (issued == null) issued = store.field("issued-events",taskNo);
        ComputeV2Event event;
        if (issued != null) event = store.decode(issued,ComputeV2Event.class);
        else {
            TaskSnapshot original = store.decode(store.field("snapshots",taskNo),TaskSnapshot.class);
            event = event(Kind.ISSUED,userId,deviceId,instanceNo,taskNo,generation,original.issuedAt(),original,null,null);
            // Two same-request writers construct exactly the same envelope from the first frozen snapshot.
            store.field("issued-events",taskNo,store.encode(event));
            store.cache("request-event:"+request,store.encode(event));
        }
        return new ReservedIssue(event,false);
    }

    public ComputeV2Event confirmIssue(ReservedIssue reserved) {
        var event = reserved.event();
        return reserved.historical() || store.persisted(event.eventId())
                || store.field("posted-requests",event.taskNo()) != null ? event : send(event);
    }
    private ComputeV2Event historicalIssue(long userId,long deviceId,String requestId) {
        var original = persistence == null ? Optional.<ComputeV2Event>empty() : persistence.findIssued(userId,deviceId,requestId);
        var event = original.orElseThrow(() -> new IllegalStateException("COMPUTE_V2_REQUEST_HISTORY_UNAVAILABLE"));
        if (event.kind()!=Kind.ISSUED || event.userId()!=userId || event.deviceId()!=deviceId || !event.task().requestId().equals(requestId)
                || !event.deploymentScope().equals(config.getDeploymentScope())) throw new IllegalStateException("COMPUTE_V2_REQUEST_HISTORY_CONFLICT");
        return event;
    }

    public Optional<ComputeV2Event> acquireExecution(long userId, long deviceId, String executorId) {
        return reserveExecution(userId,deviceId,executorId).map(this::confirmExecution);
    }

    /** Runs under the shared short resourceGuard transaction; contains Redis work only, never MQ or inference. */
    public Optional<ComputeV2Event> reserveExecution(long userId,long deviceId,String executorId) {
        if (executorId == null || !executorId.matches("[A-Za-z0-9._:-]{1,128}")) throw new IllegalArgumentException("Invalid executor");
        RuntimeView view = view(userId,deviceId).orElseThrow(); ComputeV2Event current = view.event();
        Instant now = clock.instant(); Instant lease = now.plusSeconds(config.getLeaseSeconds());
        TaskSnapshot started = started(current.task(),now,lease,now.plusSeconds(current.task().executionTimeoutSec()+120L));
        ComputeV2Event event = event(Kind.STARTED,userId,deviceId,current.instanceNo(),current.taskNo(),current.generation(),now,started,null,null);
        String reserved = store.execute("start",current.taskNo(),Long.toString(current.generation()),executorId,
                Long.toString(lease.toEpochMilli()),store.encode(event),Integer.toString(config.getExecutionCapacity()),
                Long.toString(clock.millis()),Long.toString(config.getBacklogStopSeconds()*1000L),Integer.toString(config.getUnpersistedCapacity()),
                config.isAccepting() ? "1" : "0",store.encode(config.executionResourcePolicy()));
        if (reserved == null || reserved.isEmpty()) return Optional.empty();
        return Optional.of(store.decode(reserved,ComputeV2Event.class));
    }

    /** Sends the exact reserved envelope after the resourceGuard SQL transaction has ended. */
    public ComputeV2Event confirmExecution(ComputeV2Event reserved) {
        if (reserved.kind()!=Kind.STARTED) throw new IllegalArgumentException("Reserved STARTED event required");
        return send(reserved);
    }
    public int activeExecutionCount() {
        return Math.toIntExact(store.setSize("permits") + store.setSize("cancelled-host-permits"));
    }

    private Set<String> physicalPermits() {
        var permits = new HashSet<>(store.members("permits"));
        permits.addAll(store.members("cancelled-host-permits"));
        return permits;
    }

    public ComputeV2Event renew(long userId, long deviceId, long generation, String executorId) {
        var current = require(userId,deviceId,generation);
        store.execute("renew",current.taskNo(),Long.toString(generation),executorId,Long.toString(clock.millis()),
                Long.toString(clock.instant().plusSeconds(config.getLeaseSeconds()).toEpochMilli()));
        return current;
    }

    public ComputeV2Event verifiedComplete(long userId, long deviceId, long generation, Verified evidence) {
        var current = require(userId,deviceId,generation);
        String id = ComputeV2Event.eventId(current.taskNo(),generation,Kind.VERIFIED);
        String existing = store.field("completed",current.taskNo());
        if (existing != null) return sameProof(store.decode(existing,ComputeV2Event.class),evidence);
        String staged = store.field("staged",id);
        if (staged != null) return send(sameProof(store.decode(staged,ComputeV2Event.class),evidence));
        ComputeV2Event event = event(Kind.VERIFIED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),evidence,null);
        return stageAndSend(event);
    }
    public boolean beginVerification(long userId,long deviceId,long generation,String submissionId) {
        if (submissionId == null || !submissionId.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Submission SHA-256 required");
        var current = require(userId,deviceId,generation);
        return "1".equals(store.execute("verify",current.taskNo(),Long.toString(generation),submissionId,Long.toString(clock.millis())));
    }
    public ComputeV2Event failVerification(long userId,long deviceId,long generation,String submissionId,String reason) {
        var current = require(userId,deviceId,generation);
        if (!Objects.equals(submissionId,store.field("verification-id",current.taskNo())))
            throw new IllegalArgumentException("Verification owner mismatch");
        return fail(userId,deviceId,generation,reason);
    }

    public ComputeV2Event fail(long userId,long deviceId,long generation,String reason) {
        var current = require(userId,deviceId,generation);
        return stageAndSend(event(Kind.FAILED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),null,reason));
    }
    /** Runs under the device command lock and atomically registers the cancellation for MQ delivery. */
    public Optional<ComputeV2Event> reserveQueuedCancellation(long userId,long deviceId,long generation,String reason) {
        var current = require(userId,deviceId,generation);
        var failed = event(Kind.FAILED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),null,reason);
        String original = store.execute("cancel",current.taskNo(),Long.toString(generation),failed.eventId(),store.encode(failed),
                Long.toString(clock.millis()),Integer.toString(config.getUnpersistedCapacity()));
        return original == null || original.isEmpty() ? Optional.empty() : Optional.of(store.decode(original,ComputeV2Event.class));
    }

    public void confirmQueuedCancellation(ComputeV2Event reserved) {
        if (reserved.kind()!=Kind.FAILED || reserved.task().startedAt()!=null)
            throw new IllegalArgumentException("Reserved queued cancellation required");
        send(reserved);
    }

    /** Database rollback leaves the queue and executing generation untouched. */
    public void cancelForAdminRecycle(ComputeV2Event event) {
        if (!TransactionSynchronizationManager.isSynchronizationActive() || persistence==null)
            throw new IllegalStateException("COMPUTE_V2_CANCELLATION_TRANSACTION_REQUIRED");
        var cancellation = AdminCancellation.from(event);
        if (!persistence.recordAdminCancellation(cancellation)) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    store.applyAdminCancellation(cancellation);
                } catch (RuntimeException unavailable) {
                    // The checkpoint retries the committed cancellation.
                }
            }
        });
    }

    public boolean isAdminCancelled(ComputeV2Event event) {
        return persistence!=null && persistence.isAdminCancelled(AdminCancellation.from(event));
    }
    public ComputeV2Event fenceExpired(long userId,long deviceId,long generation) {
        var current = require(userId,deviceId,generation);
        return stageAndSend(event(Kind.FENCED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),null,"LEASE_EXPIRED"));
    }

    /** Retries immutable staged outcomes and fences expired work restored without a terminal event. */
    public void retryExecutionTerminations() {
        long now = clock.millis();
        String recoveredAt = store.value("recovered-at");
        for (String permit : store.members("permits")) {
            int delimiter = permit.lastIndexOf(':');
            String task = permit.substring(0,delimiter);
            String state = store.field("states",task);
            Kind kind;
            if ("VERIFYING".equals(state)) kind = Kind.VERIFIED;
            else if ("RECOVERING".equals(state)) kind = Kind.FENCED;
            else if ("FAILING".equals(state)) kind = Kind.FAILED;
            else continue;
            long generation = Long.parseLong(permit.substring(delimiter+1));
            String id = ComputeV2Event.eventId(task,generation,kind);
            String staged = store.field("staged",id);
            if (staged != null) {
                if (store.field("outgoing",id) == null) send(store.decode(staged,ComputeV2Event.class));
                continue;
            }
            if (kind == Kind.FENCED && "RECOVERY_REQUIRED".equals(store.field("executors",task))
                    && store.field("lifecycle-events",id) == null && recoveredAt != null
                    && now >= Long.parseLong(recoveredAt) + config.getLeaseSeconds()*1000L) {
                Double lease = store.score("leases",task);
                if (lease != null && lease <= now && !completionPending(task,generation)) {
                    var current = event(task).orElseThrow();
                    fenceExpired(current.userId(),current.deviceId(),generation);
                }
            }
        }
    }

    public List<Long> executingDevices() {
        return physicalPermits().stream()
                .map(permit -> permit.substring(0,permit.lastIndexOf(':')))
                .map(task -> store.field("task-devices",task)).filter(Objects::nonNull)
                .map(Long::parseLong).distinct().toList();
    }

    /** The device slot may move once the old generation is durably unable to settle a new result. */
    public boolean hasExpiredTerminalResult(RuntimeView view) {
        var current = view.event();
        if (persistence == null || current.task().startedAt() == null || view.leaseExpiresAt() == null
                || view.leaseExpiresAt().isAfter(clock.instant())) return false;
        if ("RECOVERY_REQUIRED".equals(view.executorId())) {
            String recoveredAt = store.value("recovered-at");
            if (recoveredAt == null || clock.millis() < Long.parseLong(recoveredAt) + config.getLeaseSeconds()*1000L) return false;
        }
        Kind terminal;
        if ("COMPLETED".equals(view.status()) && current.kind() == Kind.VERIFIED) terminal = Kind.VERIFIED;
        else if ("RECOVERING".equals(view.status())) terminal = Kind.FENCED;
        else if ("FAILED".equals(view.status())) terminal = Kind.FAILED;
        else return false;
        String task = current.taskNo();
        long generation = current.generation();
        if (terminal != Kind.VERIFIED && (current.kind() == Kind.VERIFIED || completionPending(task,generation)
                || persistence.findLifecycle(ComputeV2Event.eventId(task,generation,Kind.VERIFIED)).isPresent())) return false;
        return persistence.findLifecycle(ComputeV2Event.eventId(task,generation,terminal))
                .filter(event -> event.userId() == current.userId() && event.deviceId() == current.deviceId()
                        && event.instanceNo().equals(current.instanceNo()) && event.deploymentScope().equals(current.deploymentScope()))
                .isPresent();
    }
    /** Called only by the trusted process observer after the inference process actually exits. */
    public ComputeV2Event executionExited(long userId,long deviceId,long generation,String executorId) {
        var current = require(userId,deviceId,generation);
        String owner = store.field("executors",current.taskNo());
        if (owner != null && !owner.equals(executorId)) throw new IllegalStateException("COMPUTE_V2_LEASE_OWNED");
        return stageAndSend(event(Kind.EXITED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),null,"PROCESS_EXIT_CONFIRMED"));
    }
    /** Only the trusted host observer may call this after signed evidence proves both processes have exited. */
    public ComputeV2Event executionObservedExit(long userId,long deviceId,long generation,String evidenceRef) {
        var current = require(userId,deviceId,generation);
        String prefix = "compute-v2/"+config.getDeploymentScope()+"/recovery/"+current.taskNo()+"/";
        if (evidenceRef == null || !evidenceRef.startsWith(prefix)
                || !evidenceRef.substring(prefix.length()).matches("[a-f0-9]{64}\\.json"))
            throw new IllegalArgumentException("Canonical process exit evidence required");
        return stageAndSend(event(Kind.EXITED,userId,deviceId,current.instanceNo(),current.taskNo(),generation,
                clock.instant(),current.task(),null,evidenceRef));
    }

    public Optional<RuntimeView> view(long userId,long deviceId) {
        String taskNo = store.field("devices",Long.toString(deviceId));
        if (taskNo == null) return Optional.empty();
        if (!Long.toString(userId).equals(store.field("owners",taskNo))) throw new IllegalArgumentException("Compute owner mismatch");
        String serialized = store.field("completed",taskNo);
        if (serialized == null) serialized = store.field("start-events",taskNo);
        if (serialized == null) serialized = store.field("issued-events",taskNo);
        if (serialized == null) {
            var task = store.decode(store.field("snapshots",taskNo),TaskSnapshot.class);
            serialized = store.encode(event(Kind.ISSUED,userId,deviceId,store.field("instances",taskNo),taskNo,
                    Long.parseLong(store.field("generation",taskNo)),task.issuedAt(),task,null,null));
        }
        Double lease = store.score("leases",taskNo);
        return Optional.of(new RuntimeView(store.decode(serialized,ComputeV2Event.class),store.field("states",taskNo),
                store.field("executors",taskNo),lease == null ? null : Instant.ofEpochMilli(lease.longValue()),
                amount("pending-usdt",userId),amount("pending-nex",userId)));
    }

    /** Reads the pointer, generation and exit evidence together while terminal cleanup can run. */
    public Optional<ReplacementView> replacementView(long userId,long deviceId) {
        var values = store.reserve("replacement-view",Long.toString(deviceId),Long.toString(userId));
        switch (values.get(0).toString()) {
            case "EMPTY": return Optional.empty();
            case "UNAVAILABLE": throw replacementUnavailable();
            case "OWNER_MISMATCH": throw new BizException(409,"COMPUTE_V2_OWNER_CHANGED");
            case "PRESENT": break;
            default: throw new IllegalStateException("Invalid compute replacement view");
        }
        String taskNo = values.get(1).toString();
        String generationText = values.get(2).toString();
        String instanceNo = values.get(3).toString();
        String payload = values.get(8).toString();
        long generation;
        ComputeV2Event current;
        try {
            generation = Long.parseLong(generationText);
            if (generation <= 0 || !Long.toString(generation).equals(generationText)) throw replacementUnavailable();
            if ("EVENT".equals(values.get(7))) {
                current = store.decode(payload,ComputeV2Event.class);
            } else {
                var task = store.decode(payload,TaskSnapshot.class);
                if (task == null) throw replacementUnavailable();
                current = event(Kind.ISSUED,userId,deviceId,instanceNo,taskNo,generation,task.issuedAt(),task,null,null);
            }
        } catch (IllegalArgumentException invalid) {
            throw replacementUnavailable();
        } catch (IllegalStateException invalid) {
            if (invalid.getCause() instanceof JsonProcessingException) throw replacementUnavailable();
            throw invalid;
        }
        if (current == null) throw replacementUnavailable();
        if (current.userId()!=userId || current.deviceId()!=deviceId || !taskNo.equals(current.taskNo())
                || generation!=current.generation() || !instanceNo.equals(current.instanceNo()))
            throw new BizException(409,"COMPUTE_V2_OWNER_CHANGED");
        return Optional.of(new ReplacementView(current,values.get(4).toString(),
                "1".equals(values.get(5)),"1".equals(values.get(6))));
    }

    private BizException replacementUnavailable() {
        return new BizException(503,"COMPUTE_V2_RUNTIME_RECOVERING");
    }

    /** Internal scheduler lookup. Public callers must always use the authenticated-owner overload. */
    public Optional<RuntimeView> viewDevice(long deviceId) {
        String taskNo = store.field("devices",Long.toString(deviceId));
        if (taskNo == null) return Optional.empty();
        String owner = store.field("owners",taskNo);
        return owner == null ? Optional.empty() : view(Long.parseLong(owner),deviceId);
    }
    public List<String> queuedTasks(int limit) {
        return store.sorted("queue").stream().limit(Math.min(limit,config.getManagedCapacity())).toList();
    }
    public List<RuntimeView> queued(int limit) {
        return queuedTasks(limit).stream().map(task -> store.field("issued-events",task)).filter(Objects::nonNull)
                .map(value -> store.decode(value,ComputeV2Event.class)).map(event -> view(event.userId(),event.deviceId()).orElseThrow()).toList();
    }
    /** Cloud FIFO excludes phone-owned work; phones reserve only their authenticated device's task. */
    public List<RuntimeView> queuedCloud(int limit) {
        return store.sorted("queue").stream().map(task -> store.field("issued-events",task)).filter(Objects::nonNull)
                .map(value -> store.decode(value,ComputeV2Event.class)).filter(event -> !phoneExecution(event.task()))
                .limit(Math.min(limit,config.getManagedCapacity()))
                .map(event -> view(event.userId(),event.deviceId()).orElseThrow()).toList();
    }
    private static boolean phoneExecution(TaskSnapshot snapshot) {
        return "EM".equals(snapshot.taskClass()) && "all-MiniLM-L6-v2".equals(snapshot.modelName())
                && Set.of("PHONE","MOBILE").contains(snapshot.device().deviceType());
    }
    public PendingSummary pendingSummary(long userId) {
        return pendingVerifiedSnapshot(userId).summary();
    }
    public List<ComputeV2Event> pendingEvents(long userId) { return pendingVerifiedSnapshot(userId).events(); }
    public PendingVerifiedSnapshot pendingVerifiedSnapshot(long userId) {
        if (userId <= 0) throw new IllegalArgumentException("Invalid owner");
        var values = store.reserve("summary",Long.toString(userId));
        var summary = new PendingSummary(Long.parseLong(values.get(0).toString()),Long.parseLong(values.get(1).toString()),
                Long.parseLong(values.get(2).toString()),Long.parseLong(values.get(3).toString()));
        var events = values.subList(4,values.size()).stream().map(value -> store.decode(value.toString(),ComputeV2Event.class)).toList();
        return new PendingVerifiedSnapshot(summary,events);
    }
    public void retire(long userId,long deviceId) {
        view(userId,deviceId); store.execute("retire",Long.toString(deviceId),Integer.toString(config.getPostedDedupSeconds()));
    }
    public Optional<ComputeV2Event> event(String taskNo) {
        String value = store.field("completed",taskNo);
        if (value == null) value = store.field("start-events",taskNo);
        if (value == null) value = store.field("issued-events",taskNo);
        return value == null ? Optional.empty() : Optional.of(store.decode(value,ComputeV2Event.class));
    }
    public boolean hasExited(String taskNo,long generation) {
        return store.field("lifecycle-events",ComputeV2Event.eventId(taskNo,generation,Kind.EXITED)) != null;
    }
    public boolean completionPending(String taskNo,long generation) {
        String id = ComputeV2Event.eventId(taskNo,generation,Kind.VERIFIED);
        return store.field("staged",id) != null || store.field("outgoing",id) != null;
    }
    public boolean isReady() { return "1".equals(store.execute("ready")); }
    public boolean isAccepting() { return config.isAccepting(); }
    public boolean canAcceptWork() {
        return "1".equals(store.execute("admission",Long.toString(clock.millis()),Long.toString(config.getBacklogStopSeconds()*1000L),
                Integer.toString(config.getUnpersistedCapacity()),config.isAccepting() ? "1" : "0"));
    }
    public Optional<String> settlementBlock(String taskNo,long generation) {
        return Optional.ofNullable(store.field("blocked-events",ComputeV2Event.eventId(taskNo,generation,Kind.VERIFIED)));
    }
    public Optional<RuntimeView> forExecutor(String executorId) {
        for (String permit : physicalPermits()) {
            String taskNo = permit.substring(0,permit.lastIndexOf(':'));
            if (executorId.equals(store.field("executors",taskNo))) {
                long user = Long.parseLong(store.field("owners",taskNo));
                long device = Long.parseLong(store.field("task-devices",taskNo));
                return view(user,device);
            }
        }
        return Optional.empty();
    }
    private long amount(String name,long userId) { String value = store.field(name,Long.toString(userId)); return value == null ? 0 : Long.parseLong(value); }
    private ComputeV2Event require(long userId,long deviceId,long generation) {
        var event = view(userId,deviceId).orElseThrow().event();
        if (event.generation() != generation) throw new IllegalStateException("COMPUTE_V2_STALE_GENERATION");
        return event;
    }
    private ComputeV2Event stageAndSend(ComputeV2Event event) {
        String entitlement = "", zeroReward = "";
        if (event.evidence() != null && event.evidence().rewardNexMicros() > 0) {
            var e = event.evidence(); entitlement = e.dailyEntitlementKey();
            var zero = new Verified(e.proofHash(),e.inputSha256(),e.resultSha256(),e.verifiedAt(),e.completedAt(),
                    e.artifactRef(),e.artifactBytes(),0,null,e.utcDay());
            zeroReward = store.encode(event(Kind.VERIFIED,event.userId(),event.deviceId(),event.instanceNo(),event.taskNo(),
                    event.generation(),event.occurredAt(),event.task(),zero,null));
        }
        String original = store.execute("stage",event.taskNo(),Long.toString(event.generation()),event.eventId(),store.encode(event),
                event.kind().name(),Long.toString(clock.millis()),entitlement,zeroReward,Integer.toString(config.getDedupRetentionSeconds()),
                Long.toString(config.getLeaseSeconds()*1000L));
        return send(store.decode(original,ComputeV2Event.class));
    }
    private ComputeV2Event sameProof(ComputeV2Event original,Verified evidence) {
        var saved = original.evidence();
        if (!saved.proofHash().equals(evidence.proofHash()) || !saved.resultSha256().equals(evidence.resultSha256())
                || !saved.inputSha256().equals(evidence.inputSha256()) || !saved.artifactRef().equals(evidence.artifactRef()))
            throw new IllegalStateException("COMPUTE_V2_COMPLETION_CONFLICT");
        return original;
    }
    private ComputeV2Event send(ComputeV2Event event) {
        String original = store.execute("outgoing",event.eventId(),store.encode(event),Long.toString(clock.millis()),Integer.toString(config.getUnpersistedCapacity()));
        event = store.decode(original,ComputeV2Event.class);
        log.send(event); // Unknown sends throw; caller receives no completion acknowledgement and retries this event ID.
        store.apply(event,clock.instant());
        return event;
    }
    private ComputeV2Event event(Kind kind,long userId,long deviceId,String instanceNo,String taskNo,long gen,Instant at,
            TaskSnapshot task,Verified verified,String reason) {
        return new ComputeV2Event(2,ComputeV2Event.eventId(taskNo,gen,kind),kind,config.getDeploymentScope(),"PRODUCTION","",
                userId,deviceId,instanceNo,taskNo,gen,at,task,verified,reason);
    }
    public static TaskSnapshot started(TaskSnapshot t,Instant at,Instant lease,Instant proof) {
        return new TaskSnapshot(t.requestId(),t.taskConfigId(),t.taskName(),t.taskClass(),t.modelName(),t.clientName(),
                t.configVersion(),t.expectedSeconds(),t.minSeconds(),t.maxSeconds(),t.requiredSeconds(),t.executionTimeoutSec(),t.taskLockMinutes(),
                t.issuedAt(),at,lease,proof,t.rewardUsdtMicros(),t.rawQuoteMicros(),t.e3Multiplier(),t.walletId(),
                t.walletIncarnation(),t.device(),t.inputSha256(),t.modelSha256(),t.inputArtifactRef());
    }
}
