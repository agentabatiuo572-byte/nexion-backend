package ffdd.opsconsole.device.application;

import ffdd.opsconsole.device.mapper.SimulatedTaskMapper;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.canonical.StorefrontProductReleasePolicy;
import ffdd.opsconsole.shared.canonical.mapper.CanonicalStateMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** A trial owns one slot and one unit of inventory until its claim is closed. */
@Service
@Slf4j
@RequiredArgsConstructor
public class GiftTrialDeviceService {
    private final JdbcTemplate db;
    private final CanonicalStateMapper canonical;
    private final StorefrontProductReleasePolicy releases;
    private final SimulatedTaskMapper simulated;
    private final DeviceMonthlyTargetService targets;
    private final AuditLogService audit;
    private final PlatformTransactionManager manager;

    private record Trial(long user, long device, long product, String instance, long version,
                         LocalDateTime expires, LocalDateTime ended, String reason) {}

    @Transactional(readOnly = true)
    public Map<String, Object> detail(long userId, long deviceId) {
        var rows = db.query("""
                SELECT d.instance_no,d.product_code,d.name,d.row_version,c.claimed_at,c.trial_ends_at,
                       COALESCE(c.ended_at,IF(c.trial_ends_at<=NOW(6),c.trial_ends_at,NULL)) AS ended_at,
                       COALESCE(c.end_reason,IF(c.trial_ends_at<=NOW(6),'EXPIRED',NULL)) AS end_reason,c.daily_uvt
                  FROM nx_user_device d
                  JOIN nx_gift_code_claim c ON c.device_id=d.id AND c.user_id=d.user_id
                 WHERE d.id=? AND d.user_id=? AND d.source_channel='GIFT_CODE_TRIAL' AND d.is_deleted=0
                """, (rs, n) -> {
            var result = new LinkedHashMap<String, Object>();
            LocalDateTime end = rs.getObject("ended_at", LocalDateTime.class);
            result.put("deviceId", deviceId);
            result.put("instanceNo", rs.getString("instance_no"));
            result.put("productNo", rs.getString("product_code"));
            result.put("productName", rs.getString("name"));
            result.put("rowVersion", rs.getLong("row_version"));
            result.put("state", end == null ? "ACTIVE" : "ENDED");
            result.put("startedAt", iso(rs.getObject("claimed_at", LocalDateTime.class)));
            result.put("endsAt", iso(rs.getObject("trial_ends_at", LocalDateTime.class)));
            result.put("endedAt", end == null ? null : iso(end));
            result.put("reason", rs.getString("end_reason"));
            result.put("dailyUvt", rs.getBigDecimal("daily_uvt").toPlainString());
            result.put("availableActions", end == null ? List.of("STOP_NOW") : List.of());
            return result;
        }, deviceId, userId);
        if (rows.isEmpty()) throw new BizException(404, "GIFT_TRIAL_NOT_FOUND");
        var result = rows.get(0);
        var product = canonical.findPurchasableProduct(null, (String) result.get("productNo"));
        result.put("sameProductPurchasable", product != null
                && releases.evaluate(product.productNo(), product.unlockPhase()).available());
        return result;
    }

    /** The caller holds the account row, including for a frozen account. */
    private List<Trial> lockTrials(long user, Long device) {
        return db.query("""
                SELECT d.id,d.product_id,d.instance_no,d.row_version,c.trial_ends_at,c.ended_at,c.end_reason
                  FROM nx_user_device d
                  JOIN nx_gift_code_claim c ON c.device_id=d.id AND c.user_id=d.user_id
                 WHERE d.user_id=? AND d.source_channel='GIFT_CODE_TRIAL' AND d.is_deleted=0
                   AND (d.id=? OR (? IS NULL AND c.ended_at IS NULL))
                 ORDER BY d.id FOR UPDATE
                """, (rs, n) -> new Trial(user, rs.getLong(1), rs.getLong(2), rs.getString(3),
                rs.getLong(4), rs.getObject(5, LocalDateTime.class), rs.getObject(6, LocalDateTime.class),
                rs.getString(7)), user, device, device);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> stop(CanonicalStateMapper.UserDeviceCommandRow device, long version) {
        var rows = lockTrials(device.userId(), device.id());
        if (rows.isEmpty()) throw new BizException(409, "GIFT_TRIAL_CLAIM_MISSING");
        Trial trial = rows.get(0);
        if (trial.ended() == null && trial.version() != version) throw new BizException(409, "DEVICE_VERSION_CONFLICT");
        return finish(trial, "USER_STOPPED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeAccountClosure(long user) {
        for (Trial trial : lockTrials(user, null)) finish(trial, "ACCOUNT_CLOSED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void freeze(long user) {
        for (Trial trial : lockTrials(user, null)) cancelWork(trial, true);
    }

    /** The earnings and claim transactions already hold this user's account lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LocalDateTime expireForAccount(long user, LocalDateTime asOf) {
        var cutoff = asOf == null ? db.queryForObject("SELECT NOW(6)", LocalDateTime.class) : asOf;
        var devices = db.queryForList("""
                SELECT device_id FROM nx_gift_code_claim
                 WHERE user_id=? AND ended_at IS NULL AND trial_ends_at<=?
                 ORDER BY device_id
                """, Long.class, user, cutoff);
        for (long device : devices) expireLocked(user, device);
        return cutoff;
    }

    private record Due(long user, long device) {}

    /** Only a sold-out claim needs another owner's return. Never wait on a second account lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void expireForStock(String productNo, LocalDateTime cutoff) {
        var due = db.query("""
                SELECT c.user_id,c.device_id
                  FROM nx_product p
                  JOIN nx_user_device d ON d.product_id=p.id AND d.source_channel='GIFT_CODE_TRIAL'
                  JOIN nx_gift_code_claim c ON c.device_id=d.id AND c.user_id=d.user_id
                  JOIN nx_user u ON u.id=c.user_id
                 WHERE p.product_no=? AND p.stock=0 AND p.inventory_mode='FINITE' AND p.is_deleted=0
                   AND d.ownership_status='OWNED' AND d.is_deleted=0
                   AND c.ended_at IS NULL AND c.trial_ends_at<=?
                 LIMIT 1 FOR UPDATE OF u SKIP LOCKED
                """, (rs, n) -> new Due(rs.getLong(1), rs.getLong(2)), productNo, cutoff);
        for (Due item : due) expireLocked(item.user(), item.device());
    }

    private void expireLocked(long user, long device) {
        var rows = lockTrials(user, device);
        if (rows.isEmpty()) throw new BizException(409, "GIFT_TRIAL_DEVICE_MISSING");
        finish(rows.get(0), "EXPIRED");
    }

    @Scheduled(fixedDelayString = "${nexion.gift-code.expiry-delay-ms:5000}")
    public void expire() {
        var due = db.query("""
                SELECT user_id,device_id FROM nx_gift_code_claim
                 WHERE ended_at IS NULL AND trial_ends_at<=NOW(6)
                 ORDER BY trial_ends_at LIMIT 200
                """, (rs, n) -> new Due(rs.getLong(1), rs.getLong(2)));
        var transactions = new TransactionTemplate(manager);
        for (Due item : due) {
            try {
                transactions.executeWithoutResult(status -> {
                    db.queryForList("SELECT id FROM nx_user WHERE id=? FOR UPDATE", Long.class, item.user());
                    expireLocked(item.user(), item.device());
                });
            } catch (RuntimeException failure) {
                log.error("Gift trial expiry rolled back for device {}, will retry", item.device(), failure);
            }
        }
    }

    private Map<String, Object> finish(Trial trial, String trigger) {
        if (trial.ended() != null) return receipt(trial.device(), trial.ended(), trial.reason());
        var now = db.queryForObject("SELECT NOW(6)", LocalDateTime.class);
        boolean expired = !trial.expires().isAfter(now);
        LocalDateTime ended = expired ? trial.expires() : now;
        String reason = expired ? "EXPIRED" : "USER_STOPPED";
        cancelWork(trial, false);
        if (db.update("""
                UPDATE nx_user_device SET status='DEACTIVATED',ownership_status='RETURNED',activated_at=NULL,
                       deactivated_at=?,pending_deactivate=0,row_version=row_version+1,updated_at=NOW(6)
                 WHERE id=? AND user_id=? AND source_channel='GIFT_CODE_TRIAL' AND ownership_status='OWNED'
                """, ended, trial.device(), trial.user()) != 1
                || db.update("UPDATE nx_product SET stock=stock+1,updated_at=NOW(6) WHERE id=?", trial.product()) != 1
                || db.update("""
                    UPDATE nx_gift_code_claim SET ended_at=?,end_reason=?
                     WHERE device_id=? AND user_id=? AND ended_at IS NULL
                    """, ended, reason, trial.device(), trial.user()) != 1) {
            throw new BizException(409, "GIFT_TRIAL_CLOSE_CONFLICT");
        }
        boolean self = "USER_STOPPED".equals(trigger);
        audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action("GIFT_TRIAL_ENDED")
                .resourceType("USER_DEVICE").resourceId(String.valueOf(trial.device())).bizNo(trial.instance())
                .userId(trial.user()).actorId(self ? trial.user() : 0L).actorType(self ? "USER" : "SYSTEM")
                .actorUsername(self ? "user:" + trial.user() : "system").method(self ? "POST" : "INTERNAL")
                .path(self ? "/api/device/" + trial.device() + "/deactivate" : "/internal/gift-trials/close")
                .result("SUCCESS").riskLevel("MEDIUM")
                .detail(Map.of("trigger", trigger, "reason", reason, "endedAt", iso(ended))).build());
        return receipt(trial.device(), ended, reason);
    }

    private void cancelWork(Trial trial, boolean freeze) {
        var runtime = simulated.lockRuntime(trial.device());
        if (runtime != null) {
            if (runtime.userId() != trial.user() || !trial.instance().equals(runtime.instanceNo()))
                throw new BizException(409, "SIMULATED_RUNTIME_OWNER_CHANGED");
            if (runtime.currentTaskNo() != null) {
                var task = simulated.lockTask(runtime.currentTaskNo());
                if (task == null || task.deviceId() != trial.device() || task.userId() != trial.user()
                        || !trial.instance().equals(task.instanceNo()) || task.generation() != runtime.generation()
                        || task.postedAt() != null
                        || simulated.cancelTask(task.taskNo(), freeze ? "ACCOUNT_FROZEN" : "GIFT_TRIAL_ENDED") != 1)
                    throw new BizException(409, "SIMULATED_TASK_CANCELLATION_CONFLICT");
                targets.cancel(task);
            }
            // DEVICE_PAUSED can start a new interval only after the owner is ACTIVE again.
            db.update("""
                    UPDATE nx_simulated_device_runtime SET state='STOPPED',last_error=?,stop_at=NOW(6),
                           current_task_no=NULL,next_action_at=NULL,stop_after_current=0,finish_after_at=NULL
                     WHERE user_device_id=?
                    """, freeze ? "DEVICE_PAUSED" : "GIFT_TRIAL_ENDED", trial.device());
        }
        db.update("""
                UPDATE nx_compute_task SET status='CANCELLED',proof_consumed_at=NOW(6),updated_at=NOW(6)
                 WHERE user_id=? AND user_device_id=? AND is_deleted=0 AND status IN ('CLAIMED','RUNNING','PAUSED')
                """, trial.user(), trial.device());
        if (freeze) {
            db.update("UPDATE nx_user_device_runtime SET active_task_no=NULL WHERE user_device_id=?", trial.device());
        } else {
            canonical.markDeviceRuntimeDeactivated(trial.device());
        }
    }

    private static Map<String, Object> receipt(long device, LocalDateTime ended, String reason) {
        return Map.of("deviceId", device, "state", "ENDED", "endedAt", iso(ended), "reason", reason);
    }

    private static String iso(LocalDateTime time) {
        return time.atZone(StorageTime.ZONE).toOffsetDateTime().toString();
    }
}
