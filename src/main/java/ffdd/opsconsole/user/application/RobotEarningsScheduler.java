package ffdd.opsconsole.user.application;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
class RobotEarningsScheduler {
    private final JdbcTemplate db;
    private final RobotDeviceService devices;

    @Scheduled(fixedDelayString = "${nexion.robot.daily-earnings-delay-ms:60000}")
    public void creditDailyEarnings() {
        var owners = db.queryForList("""
                SELECT r.id FROM nx_robot_account r
                WHERE r.enabled=1 AND EXISTS (
                    SELECT 1 FROM nx_robot_device d WHERE d.user_id=r.id AND d.slot_state='ACTIVE'
                )
                ORDER BY r.id
                """, Long.class);
        for (long owner : owners) {
            try {
                devices.creditDailyEarnings(owner);
            } catch (RuntimeException failure) {
                log.warn("Robot device earnings remain pending userId={}", owner, failure);
            }
        }
    }

    @Scheduled(fixedDelayString = "${nexion.robot.referral-unlock-delay-ms:60000}")
    public void releaseDueReferrals() {
        devices.releaseDueReferrals();
    }
}
