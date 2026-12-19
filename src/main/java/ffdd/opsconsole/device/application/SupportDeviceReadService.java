package ffdd.opsconsole.device.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.device.facade.SupportDeviceReadFacade;
import ffdd.opsconsole.device.mapper.SupportDeviceReadMapper;
import ffdd.opsconsole.device.mapper.SupportDeviceReadMapper.Row;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Map;
import lombok.RequiredArgsConstructor;

/** The authorized caller owns the read transaction; this evidence reader never creates a transaction. */
@ApplicationService
@RequiredArgsConstructor
public class SupportDeviceReadService implements SupportDeviceReadFacade {
    private static final Set<String> DISPOSED = Set.of("RECYCLED", "RETIRED", "REFUNDED", "TRANSFERRED", "UNBOUND");
    private static final Set<String> RUNNING = Set.of("ONLINE", "BUSY", "RUNNING", "ACTIVE", "OFFLINE");
    private static final Set<String> NOT_STARTED = Set.of("INVENTORY", "PENDING", "PENDING_ACTIVATION");
    private final SupportDeviceReadMapper mapper;
    private final ffdd.opsconsole.device.mapper.SimulatedTaskMapper simulatedTasks;

    @Override public List<Display> readDisplay(List<DisplayKey> page) {
        if (page.size() > 100) throw new IllegalArgumentException("INVALID_SUPPORT_DEVICE_SCOPE");
        return page.isEmpty() ? List.of() : mapper.deviceDisplay(page);
    }

    @Override public FundEarnings readFundEarnings(Collection<Long> ids) {
        if(ids==null||ids.size()>4096||ids.stream().anyMatch(id->id==null||id<=0))throw new IllegalArgumentException("INVALID_SUPPORT_DEVICE_SCOPE");
        var scope=List.copyOf(new TreeSet<>(ids));if(scope.isEmpty())return new FundEarnings(List.of(),List.of(),List.of(),List.of());
        var receipts=mapper.fundReceipts(scope);var tasks=mapper.fundTasks(scope);var ledgers=mapper.fundLedgers(scope);var events=mapper.fundEvents(scope);
        for(var rows:java.util.Arrays.asList(receipts,tasks,ledgers,events))validateFundRows(scope,rows);
        return new FundEarnings(receipts,simulationTaskSnapshots(tasks),ledgers,events);
    }
    @Override public FundEarnings readFundEarning(long customerId,String receiptNo) {
        if(customerId<=0||receiptNo==null||receiptNo.isEmpty())throw new IllegalArgumentException("INVALID_SUPPORT_DEVICE_SCOPE");
        var scope=List.of(customerId);var receipts=mapper.fundReceipt(customerId,receiptNo);validateFundRows(scope,receipts);
        // SQL uses the existing indexed collation; preserve the writer's exact Java identity matching.
        receipts=receipts.stream().filter(r->receiptNo.equals(r.get("receiptNo"))).toList();
        if(receipts.size()!=1)throw new IllegalStateException("Device receipt missing or ambiguous");
        var receipt=receipts.get(0);String taskNo=(String)receipt.get("taskNo");
        var ledgerNos=new java.util.LinkedHashSet<String>();ledgerNos.add(taskNo);
        if(new java.math.BigDecimal(receipt.get("rewardNex").toString()).signum()>0){
            Object value=receipt.get("completedAt");LocalDateTime completed=value instanceof java.sql.Timestamp t?t.toLocalDateTime():(LocalDateTime)value;
            ledgerNos.add("CLOUD_SHARE_DAILY:"+receipt.get("deviceId")+":"+completed.atZone(ffdd.opsconsole.shared.config.DateTimeFormatConfig.BUSINESS_ZONE).withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDate());
        }
        var tasks=mapper.fundReceiptTasks(customerId,taskNo);var ledgers=mapper.fundReceiptLedgers(customerId,List.copyOf(ledgerNos));var events=mapper.fundReceiptEvents(customerId,receiptNo);
        for(var rows:java.util.Arrays.asList(tasks,ledgers,events))validateFundRows(scope,rows);
        return new FundEarnings(receipts,simulationTaskSnapshots(tasks.stream().filter(t->java.util.Objects.equals(taskNo,t.get("taskNo"))).toList()),
            ledgers.stream().filter(l->ledgerNos.contains(l.get("bizNo"))).toList(),events.stream().filter(e->receiptNo.equals(e.get("receiptNo"))).toList());
    }
    private List<Map<String,Object>> simulationTaskSnapshots(List<Map<String,Object>> tasks) {
        var groups=new java.util.LinkedHashMap<Long,List<String>>();
        for(var task:tasks)if(task.get("taskNo") instanceof String no && no.startsWith("SIM-"))
            groups.computeIfAbsent(((Number)task.get("customerId")).longValue(),id->new ArrayList<>()).add(no);
        var snapshots=new java.util.HashMap<String,ffdd.opsconsole.device.mapper.SimulatedTaskMapper.TaskRow>();
        for(var group:groups.entrySet())for(int start=0;start<group.getValue().size();start+=200)
            for(var row:simulatedTasks.tasksByUser(group.getKey(),group.getValue().subList(start,Math.min(start+200,group.getValue().size()))))
                snapshots.put(row.taskNo(),row);
        return tasks.stream().map(task->{
            String no=(String)task.get("taskNo");
            if(!no.startsWith("SIM-"))return task;
            var snapshot=snapshots.get(no);
            if(snapshot==null || snapshot.userId()!=((Number)task.get("customerId")).longValue()
                    || snapshot.deviceId()!=((Number)task.get("deviceId")).longValue())
                throw new IllegalStateException("SIMULATED_TASK_FUND_SOURCE_MISSING");
            var enriched=new java.util.LinkedHashMap<>(task);
            // TaskRow.evidenceProjection explicitly preserves the V2 key set and null shape.
            enriched.put("executionMode","SIMULATED");enriched.put("simulation",snapshot);return (Map<String,Object>)enriched;
        }).toList();
    }
    private static void validateFundRows(Collection<Long> scope,List<Map<String,Object>> rows){
        if(rows==null||rows.stream().anyMatch(r->r==null||!(r.get("customerId") instanceof Number n)||!scope.contains(n.longValue())))throw new IllegalStateException("INVALID_SUPPORT_DEVICE_FUND_ROWS");
    }
    @Override public Map<String,Integer> timePrecisions(){
        var rows=mapper.fundTimePrecisions();if(rows==null)throw new IllegalStateException("INVALID_SUPPORT_DEVICE_PRECISION");var result=new TreeMap<String,Integer>();
        var allowed=Set.of("nx_compute_receipt.completed_at","nx_compute_task.completed_at","nx_compute_task.proof_consumed_at","nx_wallet_ledger.created_at","nx_earning_event.wallet_posted_at","nx_earning_event.created_at");
        for(var row:rows){if(row==null||!(row.get("precision") instanceof Number n))throw new IllegalStateException("INVALID_SUPPORT_DEVICE_PRECISION");String key=row.get("tableName")+"."+row.get("columnName");int p=new java.math.BigDecimal(n.toString()).intValueExact();if(!allowed.contains(key)||p<0||p>6||result.put(key,p)!=null)throw new IllegalStateException("INVALID_SUPPORT_DEVICE_PRECISION");}return Map.copyOf(result);
    }

    @Override
    public Snapshot readCurrent(Collection<Long> customerIds) {
        if (customerIds == null || customerIds.stream().anyMatch(id -> id == null || id <= 0))
            throw new IllegalArgumentException("INVALID_SUPPORT_DEVICE_SCOPE");
        var scope = new TreeSet<>(customerIds);
        // An authorized empty scope is not a query against all customers.
        if (scope.isEmpty()) return new Snapshot(List.of(), List.of(), null);
        var rows = mapper.readCurrent(List.copyOf(scope));
        if (rows == null) throw new IllegalStateException("INVALID_SUPPORT_DEVICE_ROW");
        // Scope checking precedes every disposal filter and every other row-validation path.
        if (rows.stream().anyMatch(row -> row != null && row.customerId() != null && !scope.contains(row.customerId())))
            throw new IllegalStateException("INVALID_SUPPORT_DEVICE_SCOPE");
        var unique = new TreeMap<Long, Row>();
        LocalDateTime evaluatedAt = null;
        for (var row : rows) {
            validate(row);
            if (evaluatedAt == null) evaluatedAt = row.evaluatedDbAt();
            else if (!evaluatedAt.equals(row.evaluatedDbAt()))
                throw new IllegalStateException("INVALID_SUPPORT_DEVICE_OBSERVATION_TIME");
            var previous = unique.putIfAbsent(row.deviceId(), row);
            if (previous != null && !previous.equals(row))
                throw new IllegalStateException("CONFLICTING_SUPPORT_DEVICE_ROW");
        }
        if (evaluatedAt == null) {
            evaluatedAt = mapper.currentDbTime();
            if (evaluatedAt == null) throw new IllegalStateException("INVALID_SUPPORT_DEVICE_OBSERVATION_TIME");
        }
        var held = new ArrayList<DeviceEvidence>();
        var unknown = new ArrayList<DeviceEvidence>();
        for (var row : unique.values()) {
            var ownership = normalized(row.ownershipStatus());
            var lifecycle = normalized(row.lifecycleStatus());
            if (DISPOSED.contains(ownership) || DISPOSED.contains(lifecycle)) continue;
            var evidence = evidence(row, "OWNED".equals(ownership) ? connection(row) : ConnectionStatus.UNKNOWN);
            if ("OWNED".equals(ownership)) held.add(evidence);
            else unknown.add(evidence);
        }
        return new Snapshot(held, unknown, evaluatedAt);
    }

    private static void validate(Row row) {
        if (row == null || row.deviceId() == null || row.deviceId() <= 0 || row.customerId() == null
                || row.customerId() <= 0 || row.hashrate() == null || row.hashrate().signum() < 0
                || row.pendingDeactivate() == null || (row.pendingDeactivate() != 0 && row.pendingDeactivate() != 1)
                || row.evaluatedDbAt() == null || row.heartbeatFresh() == null
                || (row.heartbeatFresh() != 0 && row.heartbeatFresh() != 1)
                || (row.runtimeId() != null && row.runtimeId() <= 0))
            throw new IllegalStateException("INVALID_SUPPORT_DEVICE_ROW");
    }

    private static ConnectionStatus connection(Row row) {
        var lifecycle = normalized(row.lifecycleStatus());
        // Not applicable to current operation, not an assertion that this hardware can never connect.
        if ((NOT_STARTED.contains(lifecycle) && row.activatedAt() == null)
                || (Set.of("DEACTIVATED", "INACTIVE").contains(lifecycle) && row.deactivatedAt() != null))
            return ConnectionStatus.NOT_APPLICABLE;
        if (!RUNNING.contains(lifecycle) || row.activatedAt() == null || row.deactivatedAt() != null
                || row.runtimeId() == null || row.heartbeatAt() == null
                || row.heartbeatAt().isAfter(row.evaluatedDbAt())) return ConnectionStatus.UNKNOWN;
        return switch (normalized(row.runtimeStatus())) {
            case "ONLINE" -> row.heartbeatFresh() == 1 ? ConnectionStatus.ONLINE : ConnectionStatus.OFFLINE;
            case "OFFLINE" -> ConnectionStatus.OFFLINE;
            default -> ConnectionStatus.UNKNOWN;
        };
    }

    private static DeviceEvidence evidence(Row row, ConnectionStatus status) {
        return new DeviceEvidence(row.deviceId(), row.customerId(), row.sourceOrderNo(), row.sourceChannel(),
            row.deviceType(), row.hashrate(), row.ownershipStatus(), row.lifecycleStatus(), row.activatedAt(),
            row.deactivatedAt(), row.pendingDeactivate(), row.sourceEnvironment(), row.runId(),
            new RuntimeEvidence(row.runtimeId(), row.runtimeStatus(), row.heartbeatAt(), row.pausedReason(),
                row.activeTaskNo(), row.networkReachable(), row.runtimeUpdatedAt()), status);
    }

    private static String normalized(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}
