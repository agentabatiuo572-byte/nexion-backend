package ffdd.opsconsole.growth.application;

import com.zaxxer.hikari.HikariDataSource;
import ffdd.opsconsole.shared.exception.BizException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ReferralRewardAutoSettlementScheduler {
    private static final String LOCK = "CONCAT('nx:h8:auto:', LEFT(SHA2(DATABASE(), 256), 32))";
    private final HikariDataSource dataSource;
    private final OpsReferralRewardService rewards;
    private final Clock clock;
    private final long intervalMillis;

    public ReferralRewardAutoSettlementScheduler(HikariDataSource dataSource, OpsReferralRewardService rewards,
            Clock clock, @Value("${nexion.h8.auto-settle-interval-ms:600000}") long intervalMillis) {
        this.dataSource = dataSource;
        this.rewards = rewards;
        this.clock = clock;
        this.intervalMillis = intervalMillis;
    }

    @Scheduled(fixedRateString = "${nexion.h8.auto-settle-interval-ms:600000}")
    public void settleDueRewards() throws SQLException {
        if (!rewards.automaticSettlementRuntime() || !rewards.autoSettlementEnabled()) return;
        // Keep the round lock on a dedicated MySQL session. Each reward batch uses its own transaction.
        try (Connection connection = dataSource.getConnection()) {
            try {
                if (!lockCommand(connection, "SELECT GET_LOCK(" + LOCK + ", 0)")) return;
                try {
                    Instant now = clock.instant();
                    long startedAt = now.toEpochMilli();
                    long slot = startedAt - Math.floorMod(startedAt, intervalMillis);
                    if (rewards.claimAutomaticSettlementSlot(slot)) {
                        run(slot, now);
                    }
                } finally {
                    if (!lockCommand(connection, "SELECT RELEASE_LOCK(" + LOCK + ")")) {
                        throw new SQLException("H8 automatic settlement round lock was lost");
                    }
                }
            } catch (SQLException ex) {
                dataSource.evictConnection(connection);
                throw ex;
            }
        }
    }

    private boolean lockCommand(Connection connection, String sql) throws SQLException {
        try (var statement = connection.prepareStatement(sql); var rows = statement.executeQuery()) {
            if (rows.next()) {
                int result = rows.getInt(1);
                if (!rows.wasNull()) return result == 1;
            }
            throw new SQLException("MySQL could not determine H8 automatic settlement round lock ownership");
        }
    }

    private void run(long slot, Instant now) {
        Set<Long> settledUsers = new HashSet<>();
        long skipped = 0;
        String reason = null;
        try {
            while (true) {
                var result = rewards.settleAutomaticBatch(now);
                result.rewards().forEach(row -> settledUsers.add(row.invitedUserId()));
                skipped += result.skipped();
                if (result.settled() == 0) break;
            }
        } catch (BizException ex) {
            reason = ex.getMessage();
            if (!OpsReferralRewardService.isCoverageBlock(reason)
                    && !OpsReferralRewardService.REWARD_DISABLED.equals(reason)) throw ex;
        }
        long settled = settledUsers.size();
        var alert = rewards.finishAutomaticSettlementSlot(slot, reason, settled, skipped, settled + skipped > 0);
        if (alert != null) {
            if (reason == null) log.info("event={} slot={} settled={}", alert, slot, settled);
            else log.warn("event={} slot={} reason={} settled={}", alert, slot, reason, settled);
        }
    }
}
