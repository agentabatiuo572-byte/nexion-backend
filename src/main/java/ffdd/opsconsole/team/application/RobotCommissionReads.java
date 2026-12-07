package ffdd.opsconsole.team.application;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotCommissionReads {
    private static final String EVENTS = """
            WITH isolated AS (
                SELECT 8000000000000+2*u.read_id+(asset.currency='UVT') event_id,u.beneficiary_id user_id,
                    'network' kind,asset.currency,IF(asset.currency='USDT',u.usdt,u.uvt) amount,
                    CASE u.status WHEN 'REFUNDED' THEN 'reversed' WHEN 'PAID' THEN 'unlocked' ELSE 'cooling' END status,
                    u.unlock_at unlock_at,u.order_no reference,u.layer_no layer
                FROM nx_robot_sale_upline u CROSS JOIN (SELECT 'USDT' currency UNION ALL SELECT 'UVT') asset
                WHERE u.status<>'NO_AWARD'
                UNION ALL
                SELECT 8100000000000+2*e.id+(asset.currency='UVT'),e.beneficiary_id,'direct_device_earning',asset.currency,
                    IF(asset.currency='USDT',e.usdt,e.uvt),IF(e.released_at IS NULL,'cooling','unlocked'),
                    e.release_at,CONCAT('RD-',e.device_id),e.layer_no
                FROM nx_robot_earning_referral e CROSS JOIN (SELECT 'USDT' currency UNION ALL SELECT 'UVT') asset
                UNION ALL
                SELECT 8200000000000+a.read_id,a.user_id,LOWER(a.kind),'USDT',a.payout_usdt,
                    IF(a.credited,'unlocked','cooling'),a.unlock_at,DATE_FORMAT(a.end_day,'%Y-%m-%d'),NULL
                FROM nx_robot_pool_award a
                UNION ALL
                SELECT 8300000000000+s.read_id,s.user_id,'vrank_salary','USDT',s.amount_usdt,'unlocked',
                    s.claimed_at,s.claim_no,NULL
                FROM nx_robot_salary_claim s
            )
            """;
    private static final String FILTER = """
            FROM isolated e JOIN nx_robot_account r ON r.id=e.user_id
            WHERE e.amount>0 AND (? IS NULL OR e.kind=?) AND (? IS NULL OR e.currency=?)
              AND (? IS NULL OR e.user_id=?) AND (? IS NULL OR e.status=?)
              AND (? IS NULL OR DATE_FORMAT(r.registered_at,'%Y-%m')=?)
            """;
    private static final String VIEW = """
            SELECT e.event_id eventId,CONCAT('CM-',e.event_id) commissionId,e.user_id userId,r.nickname,
                e.kind,e.currency,CAST(e.amount AS CHAR) amount,e.status,e.reference sourceRef,e.layer,0 version,
                DATE_FORMAT(r.registered_at,'%Y-%m') cohort,
                CAST(UNIX_TIMESTAMP(e.unlock_at)*1000 AS SIGNED) unlockAt,
                CASE WHEN e.status='cooling' THEN GREATEST(0,DATEDIFF(e.unlock_at,NOW())) ELSE 0 END coolingDaysLeft
            """;

    private final JdbcTemplate db;

    static boolean reservedId(long id) {
        return id >= 8_000_000_000_000L && id < 8_400_000_000_000L;
    }

    public List<Map<String, Object>> page(String kind, String currency, Long userId, String status, String cohort,
                                          Long cursor, int limit) {
        var args = new ArrayList<>(filters(kind, currency, userId, status, cohort));
        args.add(cursor);
        args.add(cursor);
        args.add(limit);
        return db.queryForList(EVENTS + VIEW + FILTER + " AND (? IS NULL OR e.event_id<?) ORDER BY e.event_id DESC LIMIT ?",
                args.toArray());
    }

    public long count(String kind, String currency, Long userId, String status, String cohort) {
        return db.queryForObject(EVENTS + "SELECT COUNT(*) " + FILTER, Long.class,
                filters(kind, currency, userId, status, cohort).toArray());
    }

    public Map<String, Object> detail(long id) {
        return db.queryForList(EVENTS + VIEW + " FROM isolated e JOIN nx_robot_account r ON r.id=e.user_id"
                + " WHERE e.amount>0 AND e.event_id=?", id).stream().findFirst().orElse(null);
    }

    private static List<Object> filters(String kind, String currency, Long userId, String status, String cohort) {
        return Arrays.asList(kind, kind, currency, currency, userId, userId, status, status, cohort, cohort);
    }
}
