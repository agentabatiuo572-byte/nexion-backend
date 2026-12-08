package ffdd.opsconsole.user.application;

import ffdd.opsconsole.content.application.AppRiskDisclosureService;
import ffdd.opsconsole.content.application.RiskDisclosureAckProperties;
import ffdd.opsconsole.content.domain.AppRiskDisclosureView;
import ffdd.opsconsole.content.domain.TrustDisclosureRepository;
import ffdd.opsconsole.content.dto.AppRiskDisclosureAckRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotDisclosureReadService {
    private final AppRiskDisclosureService content;
    private final TrustDisclosureRepository rules;
    private final RiskDisclosureAckProperties policy;
    private final RobotAccountService accounts;
    private final JdbcTemplate db;
    private final Clock clock;

    @Transactional
    public ApiResult<AppRiskDisclosureView> current(long user, String session, String locale) {
        var published = content.publishedForRobot(locale);
        if (published.getCode() != 0) return published;
        accounts.lockActiveAccount(user);
        var view = published.getData();
        var acknowledged = acknowledgedAt(user, view);
        if (acknowledged != null) return ApiResult.ok(personal(view, acknowledged, null, null));

        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        OffsetDateTime now = OffsetDateTime.now(clock);
        OffsetDateTime expiry = now.plusMinutes(policy.boundedTokenTtlMinutes());
        db.update("""
                INSERT INTO nx_robot_disclosure_read_token
                    (token_hash,user_id,session_id,jurisdiction_code,version_label,created_at,expires_at)
                VALUES (UNHEX(?),?,?,?,?,?,?) AS fresh
                ON DUPLICATE KEY UPDATE token_hash=fresh.token_hash,created_at=fresh.created_at,
                    expires_at=fresh.expires_at,consumed_at=NULL
                """, RobotAppOtpService.digest(token), user, session, view.jurisdiction(), view.version(),
                now.toLocalDateTime(), expiry.toLocalDateTime());
        return ApiResult.ok(personal(view, null, token, expiry));
    }

    @Transactional
    public ApiResult<AppRiskDisclosureView> acknowledge(long user, String session, AppRiskDisclosureAckRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            return ApiResult.fail(422, "RISK_DISCLOSURE_CONFIRMATION_REQUIRED");
        }
        if (!StringUtils.hasText(request.acknowledgmentToken())) {
            return ApiResult.fail(422, "RISK_DISCLOSURE_READ_TOKEN_REQUIRED");
        }
        accounts.lockActiveAccount(user);
        var published = content.publishedForRobot(null);
        if (published.getCode() != 0) return published;
        var view = published.getData();
        if (!StringUtils.hasText(request.jurisdiction()) || !StringUtils.hasText(request.version())
                || !view.jurisdiction().equalsIgnoreCase(request.jurisdiction().trim())
                || !view.version().equals(request.version().trim())) {
            return ApiResult.fail(409, "RISK_DISCLOSURE_VERSION_CHANGED");
        }
        String token = request.acknowledgmentToken().trim();
        LocalDateTime now = LocalDateTime.now(clock);
        if (token.length() > 128 || db.update("""
                UPDATE nx_robot_disclosure_read_token SET consumed_at=?
                WHERE token_hash=UNHEX(?) AND user_id=? AND session_id=? AND jurisdiction_code=? AND version_label=?
                    AND consumed_at IS NULL AND created_at<=? AND expires_at>?
                """, now, RobotAppOtpService.digest(token), user, session, view.jurisdiction(), view.version(),
                now.minusSeconds(view.minimumReadingSeconds()), now) != 1) {
            return ApiResult.fail(409, "RISK_DISCLOSURE_READ_TOKEN_INVALID");
        }
        db.update("""
                INSERT INTO nx_robot_disclosure_ack(user_id,jurisdiction_code,version_label,acknowledged_at)
                VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE acknowledged_at=nx_robot_disclosure_ack.acknowledged_at
                """, user, view.jurisdiction(), view.version(), now);
        return ApiResult.ok(personal(view, acknowledgedAt(user, view), null, null));
    }

    @Transactional(readOnly = true)
    public ApiResult<Void> checkGate(long user, String actionKey, String operationId) {
        if (!StringUtils.hasText(actionKey)) return ApiResult.fail(422, "DISCLOSURE_GATE_ACTION_REQUIRED");
        if (StringUtils.hasText(operationId) && operationId.trim().length() > 128) {
            return ApiResult.fail(422, "DISCLOSURE_GATE_BUSINESS_FLOW_ID_INVALID");
        }
        var gate = rules.listGateActions().stream().filter(row -> row.key().equalsIgnoreCase(actionKey.trim()))
                .findFirst().orElse(null);
        if (gate == null) return ApiResult.fail(404, "DISCLOSURE_GATE_ACTION_NOT_FOUND");
        if (!gate.active()) return ApiResult.ok(null);
        var published = content.publishedForRobot(null);
        if (published.getCode() != 0) return ApiResult.fail(published.getCode(), published.getMessage());
        return acknowledgedAt(user, published.getData()) == null
                ? ApiResult.fail(409, "RISK_DISCLOSURE_ACK_REQUIRED") : ApiResult.ok(null);
    }

    private LocalDateTime acknowledgedAt(long user, AppRiskDisclosureView view) {
        return db.query("""
                SELECT acknowledged_at FROM nx_robot_disclosure_ack WHERE user_id=? AND jurisdiction_code=? AND version_label=?
                """, (row, index) -> row.getObject(1, LocalDateTime.class), user, view.jurisdiction(), view.version())
                .stream().findFirst().orElse(null);
    }

    private AppRiskDisclosureView personal(AppRiskDisclosureView view, LocalDateTime acknowledged, String token, OffsetDateTime expiry) {
        return new AppRiskDisclosureView(view.source(), view.sourceEnvironment(), view.jurisdiction(),
                view.jurisdictionName(), view.version(), view.languageScope(), view.effectiveDate(),
                acknowledged != null, acknowledged, view.chapters(), token, expiry, view.minimumReadingSeconds(), view.text());
    }
}
