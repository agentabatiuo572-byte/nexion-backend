package ffdd.opsconsole.user.application;

import ffdd.opsconsole.shared.api.ApiResult;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
public class RobotEarningsReleaseService {
    private final JdbcTemplate db;

    public ApiResult<Map<String, Object>> status(long userId) {
        var assets = db.queryForObject("""
                SELECT LEAST(w.usdt,GREATEST(0,COALESCE(SUM(CASE WHEN e.asset='USDT' THEN e.amount END),0))) usdt,
                       LEAST(w.uvt,GREATEST(0,COALESCE(SUM(CASE WHEN e.asset='UVT' THEN e.amount END),0))) uvt
                FROM nx_robot_wallet w LEFT JOIN nx_robot_wallet_entry e ON e.user_id=w.user_id
                    AND e.category IN ('earnings','commission','trial','promotion','rank','binary','leadership','clawback',
                        'DAILY_CHECK_IN','DAILY_MILESTONE','EARNING_MILESTONE','QUEST_REWARD','LEARNING_REWARD','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD')
                WHERE w.user_id=? GROUP BY w.user_id,w.usdt,w.uvt
                """, (rs, index) -> Map.of("USDT", bucket(rs.getBigDecimal("usdt")), "UVT", bucket(rs.getBigDecimal("uvt"))), userId);
        return ApiResult.ok(Map.of("buckets", assets.get("USDT"), "assets", assets, "releaseMode", "manual_only",
                "attestedOnlineSeconds", 0L, "requiredAttestationSeconds", 0L, "clusterRestricted", false, "serverCanonical", true));
    }

    private Map<String, BigDecimal> bucket(BigDecimal withdrawable) {
        // Cooling referrals do not enter the wallet until their credit posts.
        return Map.of("withdrawable", withdrawable, "pending_review", BigDecimal.ZERO, "bonus_locked", BigDecimal.ZERO);
    }
}
