package ffdd.opsconsole.team.application;

import ffdd.opsconsole.user.application.RobotAccountService;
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
                    CASE u.status WHEN 'REFUNDED' THEN 'reversed' WHEN 'PAID' THEN 'unlocked'
                        WHEN 'NO_AWARD' THEN 'rejected' ELSE 'cooling' END status,
                    u.unlock_at unlock_at,u.order_no reference,u.layer_no layer,o.purchase_day settled_at,
                    NULL settlement_no,NULL policy_version,NULL basis_usdt,NULL nex_price,NULL amount_usdt,NULL amount_uvt,
                    NULL forfeiture_reason
                FROM nx_robot_sale_upline u JOIN nx_robot_order o ON o.order_no=u.order_no CROSS JOIN (SELECT 'USDT' currency UNION ALL SELECT 'UVT') asset
                UNION ALL
                SELECT 8100000000000+2*e.id+(asset.currency='UVT'),e.beneficiary_id,'direct_device_earning',asset.currency,
                    IF(asset.currency='USDT',e.usdt,e.uvt),
                    CASE WHEN e.released_at IS NOT NULL THEN 'unlocked' WHEN %s IS NOT NULL THEN 'rejected' ELSE 'cooling' END,
                    e.release_at,CONCAT('RD-',e.device_id),e.layer_no,e.business_day,
                    CONCAT('RDE-',e.id),e.policy_version,d.usdt+d.uvt*e.price_usdt,e.price_usdt,e.usdt,e.uvt,
                    CASE WHEN e.released_at IS NULL THEN %s END
                FROM nx_robot_earning_referral e
                JOIN nx_robot_device_earning d ON d.device_id=e.device_id AND d.business_day=e.business_day
                JOIN nx_robot_device device_owner ON device_owner.id=e.device_id
                CROSS JOIN (SELECT 'USDT' currency UNION ALL SELECT 'UVT') asset
                UNION ALL
                SELECT 8200000000000+a.read_id,a.user_id,LOWER(a.kind),'USDT',a.payout_usdt,
                    CASE WHEN a.credited THEN 'unlocked' WHEN %s THEN 'rejected' ELSE 'cooling' END,
                    a.unlock_at,DATE_FORMAT(a.end_day,'%%Y-%%m-%%d'),NULL,p.settled_on,
                    NULL,NULL,NULL,NULL,NULL,NULL,NULL
                FROM nx_robot_pool_award a JOIN nx_robot_pool_period p ON p.kind=a.kind AND p.end_day=a.end_day
                UNION ALL
                SELECT 8300000000000+s.read_id,s.user_id,'vrank_salary','USDT',s.amount_usdt,'unlocked',
                    s.claimed_at,s.claim_no,NULL,s.claimed_at,NULL,NULL,NULL,NULL,NULL,NULL,NULL
                FROM nx_robot_salary_claim s
            )
            """.formatted(RobotAccountService.deviceRewardReasonSql("device_owner.user_id"),
            RobotAccountService.deviceRewardReasonSql("device_owner.user_id"),
            RobotAccountService.forfeitedRewardSql("a.user_id", "a.unlock_at"));
    private static final String VISIBLE = """
            (e.amount>0 OR (e.forfeiture_reason IS NOT NULL AND e.amount_usdt=0 AND e.amount_uvt=0 AND e.currency='USDT'))
            """;
    private static final String FILTER = """
            FROM isolated e JOIN nx_robot_account r ON r.id=e.user_id
            WHERE %s AND (? IS NULL OR e.kind=?) AND (? IS NULL OR e.currency=?)
              AND (? IS NULL OR e.user_id=?) AND (? IS NULL OR e.status=?)
              AND (? IS NULL OR DATE_FORMAT(r.registered_at,'%%Y-%%m')=?)
            """.formatted(VISIBLE);
    private static final String VIEW = """
            SELECT e.event_id eventId,CONCAT('CM-',e.event_id) commissionId,e.user_id userId,r.nickname,
                e.kind,e.currency,CAST(e.amount AS CHAR) amount,e.status,e.reference sourceRef,e.layer,0 version,
                DATE_FORMAT(r.registered_at,'%Y-%m') cohort,
                DATE_FORMAT(e.settled_at,'%Y-%m-%d %H:%i:%s') settledAt,
                e.settlement_no settlementNo,e.policy_version policyVersion,CAST(e.basis_usdt AS CHAR) basisUsdt,
                CAST(e.nex_price AS CHAR) nexUsdtPrice,CAST(e.amount_usdt AS CHAR) amountUSDT,CAST(e.amount_uvt AS CHAR) amountNEX,
                CAST(UNIX_TIMESTAMP(e.unlock_at)*1000 AS SIGNED) unlockAt,e.forfeiture_reason forfeitureReason,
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
                + " WHERE " + VISIBLE + " AND e.event_id=?", id).stream().findFirst().orElse(null);
    }

    private static List<Object> filters(String kind, String currency, Long userId, String status, String cohort) {
        return Arrays.asList(kind, kind, currency, currency, userId, userId, status, status, cohort, cohort);
    }
}
