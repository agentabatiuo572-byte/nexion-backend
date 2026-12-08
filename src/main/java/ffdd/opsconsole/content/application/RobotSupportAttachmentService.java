package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.SupportAttachment;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import ffdd.opsconsole.user.application.UserIds;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import static ffdd.opsconsole.content.application.SupportAttachmentService.token;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotSupportAttachmentService {
    private final JdbcTemplate db;
    private final SupportAttachmentPolicy policy;
    private final ObjectStorageService storage;
    private final PlatformTransactionManager transactions;

    public boolean handlesCustomer(long customer) {
        return customer >= UserIds.FIRST_ROBOT_ID && db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, customer);
    }

    public boolean handles(String id) {
        return validId(id) && db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_support_attachment WHERE id=?)",
                Boolean.class, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SupportAttachment.View upload(long customer, long sender, boolean admin, Long expectedAssignment,
                                         String clientId, String key, MultipartFile file) {
        token(clientId);
        token(key);
        var seat = lockCustomer(customer);
        requireParticipant(seat, customer, sender, admin);
        if (admin && !Long.valueOf(seat.version()).equals(expectedAssignment)) throw conflict();
        var limits = policy.view();
        if (!limits.available()) throw new BizException(422, "ATTACHMENT_POLICY_UNCONFIGURED");
        var encoded = SupportAttachmentService.decode(file, limits);
        String type = admin ? "ADMIN" : "ROBOT";
        String hash = HdPayPayoutDigest.sha(customer + "|" + type + "|" + sender + "|" + clientId + "|" + encoded.rawHash());
        String previousId = command(type, sender, "UPLOAD", key);
        var existing = previousId == null
                ? rows("uploader_type=? AND uploader_id=? AND client_upload_id=?", type, sender, clientId)
                : rows("id=?", previousId);
        if (!existing.isEmpty()) {
            var prior = existing.get(0);
            if (!hash.equals(prior.requestHash())) throw conflict();
            requireReadable(prior, seat, sender, admin);
            if (previousId == null) recordCommand(type, sender, "UPLOAD", key, prior.id());
            return prior.view();
        }
        String id = UUID.randomUUID().toString();
        String object = "private/support/robot/" + id;
        var expires = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(limits.ttlSeconds());
        db.update("""
                INSERT INTO nx_robot_support_attachment(id,customer_id,uploader_type,uploader_id,assignment_id,
                  client_upload_id,request_hash,mime,bytes,width,height,object_key,state,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'READY',?)
                """, id, customer, type, sender, seat.version(), clientId, hash, encoded.mime(), encoded.content().length,
                encoded.width(), encoded.height(), object, expires);
        recordCommand(type, sender, "UPLOAD", key, id);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) storage.removeQuietly(object);
            }
        });
        try { storage.put(object, encoded.mime(), new ByteArrayInputStream(encoded.content()), encoded.content().length); }
        catch (RuntimeException ex) { throw unavailable(); }
        return find(id).view();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void attach(long customer, long sender, boolean admin, String id, long message) {
        var seat = lockCustomer(customer);
        requireParticipant(seat, customer, sender, admin);
        var row = find(id);
        if (row.customerId() != customer || !uploader(row, sender, admin)) throw missing();
        if (admin && !row.assignmentId().equals(seat.version())) throw conflict();
        ready(row);
        try { if (!storage.exists(row.objectKey())) throw unavailable(); }
        catch (RuntimeException ex) { throw unavailable(); }
        if (db.update("""
                UPDATE nx_robot_support_attachment SET state='ATTACHED',message_id=?
                WHERE id=? AND state='READY' AND expires_at>UTC_TIMESTAMP(6)
                """, message, id) != 1) throw conflict();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SupportAttachmentService.Content content(String id, long actor, boolean admin) {
        var locked = lockAttachment(id);
        var row = locked.row();
        requireReadable(row, locked.seat(), actor, admin);
        try (var input = storage.get(row.objectKey())) {
            byte[] bytes = input.readNBytes(Math.toIntExact(row.bytes()) + 1);
            if (bytes.length != row.bytes()) throw unavailable();
            return new SupportAttachmentService.Content(row.mime(), bytes);
        } catch (IOException | RuntimeException ex) { throw unavailable(); }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SupportAttachment.View cancel(String id, long actor, boolean admin, String key) {
        token(key);
        var locked = lockAttachment(id);
        var row = locked.row();
        requireParticipant(locked.seat(), row.customerId(), actor, admin);
        if (!uploader(row, actor, admin) || (admin && !row.assignmentId().equals(locked.seat().version()))) throw missing();
        String previous = command(row.uploaderType(), actor, "CANCEL", key);
        if ((previous != null && !previous.equals(id)) || "ATTACHED".equals(row.state())) throw conflict();
        if (previous == null) recordCommand(row.uploaderType(), actor, "CANCEL", key, id);
        if ("READY".equals(row.state())) retire(row, "REJECTED");
        return find(id).view();
    }

    @Scheduled(fixedDelayString = "${nexion.support.attachments.cleanup-delay-ms:60000}")
    public void cleanup() {
        var tx = new TransactionTemplate(transactions);
        for (String id : db.queryForList("""
                SELECT id FROM nx_robot_support_attachment WHERE state='READY' AND expires_at<=UTC_TIMESTAMP(6)
                ORDER BY expires_at,id LIMIT 100
                """, String.class)) {
            try {
                tx.executeWithoutResult(status -> {
                    var row = lockAttachment(id).row();
                    if ("READY".equals(row.state()) && !row.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
                        retire(row, "EXPIRED");
                    }
                });
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(RobotSupportAttachmentService.class)
                        .warn("Robot support attachment expiry cleanup failed: {}", id, ex);
            }
        }
    }

    private Locked lockAttachment(String id) {
        if (!validId(id)) throw missing();
        var customer = db.queryForList("SELECT customer_id FROM nx_robot_support_attachment WHERE id=?", Long.class, id)
                .stream().findFirst().orElseThrow(RobotSupportAttachmentService::missing);
        return new Locked(lockCustomer(customer), find(id));
    }

    private SupportAttachment find(String id) {
        if (!validId(id)) throw missing();
        return rows("id=?", id).stream().findFirst().orElseThrow(RobotSupportAttachmentService::missing);
    }

    private List<SupportAttachment> rows(String predicate, Object... args) {
        return db.query("SELECT * FROM nx_robot_support_attachment WHERE " + predicate + " FOR UPDATE",
                (rs, i) -> new SupportAttachment(rs.getString("id"), rs.getLong("customer_id"), rs.getString("uploader_type"),
                        rs.getLong("uploader_id"), rs.getObject("assignment_id", Long.class), rs.getString("client_upload_id"),
                        rs.getString("request_hash"), rs.getString("mime"), rs.getLong("bytes"), rs.getInt("width"),
                        rs.getInt("height"), rs.getString("object_key"), rs.getString("state"),
                        rs.getObject("expires_at", LocalDateTime.class), rs.getObject("message_id", Long.class)), args);
    }

    private Seat lockCustomer(long customer) {
        return db.query("""
                SELECT support_agent_id,support_assignment_version,enabled FROM nx_robot_account WHERE id=? FOR UPDATE
                """, (rs, i) -> new Seat(rs.getLong(1), rs.getLong(2), rs.getBoolean(3)), customer)
                .stream().findFirst().orElseThrow(RobotSupportAttachmentService::missing);
    }

    private void requireParticipant(Seat seat, long customer, long actor, boolean admin) {
        if (!seat.enabled() || (admin ? seat.agent() != actor : customer != actor)) throw missing();
    }

    private void requireReadable(SupportAttachment row, Seat seat, long actor, boolean admin) {
        requireParticipant(seat, row.customerId(), actor, admin);
        if ("ATTACHED".equals(row.state())) {
            if (!admin && !db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM nx_robot_conversation c
                    JOIN nx_robot_support_message m ON m.conversation_id=c.id
                    WHERE c.user_id=? AND m.id=? AND m.id>COALESCE(c.clear_through,0))
                    """, Boolean.class, row.customerId(), row.messageId())) throw missing();
            return;
        }
        if (!uploader(row, actor, admin) || (admin && !Objects.equals(row.assignmentId(), seat.version()))) throw missing();
        ready(row);
    }

    private boolean uploader(SupportAttachment row, long actor, boolean admin) {
        return row.uploaderId() == actor && row.uploaderType().equals(admin ? "ADMIN" : "ROBOT");
    }

    private void ready(SupportAttachment row) {
        if (!"READY".equals(row.state()) || !row.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new BizException(409, "ATTACHMENT_NOT_READY");
        }
    }

    private void retire(SupportAttachment row, String state) {
        try { storage.remove(row.objectKey()); }
        catch (RuntimeException ex) { throw unavailable(); }
        db.update("UPDATE nx_robot_support_attachment SET state=? WHERE id=? AND state='READY'", state, row.id());
    }

    private String command(String type, long actor, String operation, String key) {
        return db.queryForList("""
                SELECT attachment_id FROM nx_robot_support_attachment_command
                WHERE actor_type=? AND actor_id=? AND operation=? AND command_key=?
                """, String.class, type, actor, operation, key).stream().findFirst().orElse(null);
    }

    private void recordCommand(String type, long actor, String operation, String key, String id) {
        try {
            db.update("""
                    INSERT INTO nx_robot_support_attachment_command(actor_type,actor_id,operation,command_key,attachment_id)
                    VALUES (?,?,?,?,?)
                    """, type, actor, operation, key, id);
        } catch (org.springframework.dao.DuplicateKeyException ex) { throw conflict(); }
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    private static BizException missing() { return new BizException(404, "ATTACHMENT_NOT_FOUND"); }
    private static BizException conflict() { return new BizException(409, "ATTACHMENT_CONFLICT"); }
    private static BizException unavailable() { return new BizException(503, "ATTACHMENT_STORAGE_UNAVAILABLE"); }

    private record Seat(long agent, long version, boolean enabled) {}
    private record Locked(Seat seat, SupportAttachment row) {}
}
