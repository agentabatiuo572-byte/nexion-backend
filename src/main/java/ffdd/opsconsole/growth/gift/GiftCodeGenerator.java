package ffdd.opsconsole.growth.gift;

import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Slf4j
class GiftCodeGenerator {
    private final JdbcTemplate db;
    private final GiftCodes codes;
    private final TransactionTemplate transaction;

    GiftCodeGenerator(JdbcTemplate db, GiftCodes codes, PlatformTransactionManager manager) {
        this.db = db;
        this.codes = codes;
        this.transaction = new TransactionTemplate(manager);
    }

    private record Work(long id, long generated, long version) {}

    // The approved batch is the durable queue. Void, retry and generation all take the same row lock.
    @Scheduled(fixedDelayString = "${nexion.gift-code.generation-delay-ms:1000}")
    void generate() {
        List<Work> pending = db.query("""
                SELECT id,generated_count,version FROM nx_gift_code_batch WHERE state IN ('APPROVED','GENERATING')
                ORDER BY id LIMIT 8
                """, (rs, row) -> new Work(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
        for (Work work : pending) {
            try {
                transaction.executeWithoutResult(tx -> issueChunk(work));
            } catch (RuntimeException failure) {
                if (failure instanceof DuplicateKeyException duplicate
                        && String.valueOf(duplicate.getMostSpecificCause().getMessage()).contains("uk_b294_digest")) {
                    log.warn("Gift batch {} will regenerate its uncommitted chunk after a collision", work.id());
                    continue;
                }
                // The failed chunk rolled back. Do not invalidate progress committed by a concurrent worker.
                log.error("Gift batch {} generation failed ({})", work.id(), failure.getClass().getSimpleName());
                db.update("""
                        UPDATE nx_gift_code_batch SET state='FAILED',version=version+1
                        WHERE id=? AND state IN ('APPROVED','GENERATING') AND generated_count=? AND version=?
                        """, work.id(), work.generated(), work.version());
            }
        }
    }

    private void issueChunk(Work work) {
        long id = work.id();
        List<Long> locked = db.queryForList("""
                SELECT total FROM nx_gift_code_batch
                WHERE id=? AND state IN ('APPROVED','GENERATING') AND generated_count=? AND version=?
                FOR UPDATE SKIP LOCKED
                """, Long.class, id, work.generated(), work.version());
        if (locked.isEmpty()) return;
        long total = locked.get(0);
        int count = (int) Math.min(1000, total - work.generated());
        List<Object[]> rows = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            long serial = work.generated() + i;
            var code = codes.issue(id, serial);
            rows.add(new Object[]{id, serial, code.digest(), code.encrypted(), code.masked()});
        }
        db.batchUpdate("""
                INSERT INTO nx_gift_code(batch_id,serial_no,code_hash,encrypted_code,masked_code)
                VALUES (?,?,?,?,?)
                """, rows);
        long done = work.generated() + count;
        if (done == total) {
            db.update("""
                    UPDATE nx_gift_code_batch SET generated_count=?,state='ACTIVE',starts_at=NOW(6),
                    ends_at=DATE_ADD(NOW(6),INTERVAL valid_days DAY),version=version+1 WHERE id=?
                    """, done, id);
        } else {
            db.update("UPDATE nx_gift_code_batch SET generated_count=?,state='GENERATING' WHERE id=?", done, id);
        }
    }

}
