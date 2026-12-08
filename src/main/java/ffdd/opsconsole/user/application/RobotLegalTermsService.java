package ffdd.opsconsole.user.application;

import ffdd.opsconsole.content.terms.LegalTermsService;
import ffdd.opsconsole.content.terms.domain.LegalTermsCurrentView;
import ffdd.opsconsole.content.terms.dto.LegalTermsAckRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class RobotLegalTermsService {
    private final LegalTermsService terms;
    private final RobotAccountService accounts;
    private final JdbcTemplate db;
    private final Clock clock;

    @Transactional(readOnly = true)
    public ApiResult<LegalTermsCurrentView> current(long user, String locale, String jurisdiction) {
        var published = terms.current(locale, jurisdiction, null);
        if (published.getCode() != 0) return published;
        return ApiResult.ok(personal(published.getData(), acknowledgedAt(user, published.getData())));
    }

    @Transactional
    public ApiResult<LegalTermsCurrentView> acknowledge(long user, LegalTermsAckRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed()) || !StringUtils.hasText(request.version())
                || !StringUtils.hasText(request.idempotencyKey()) || request.idempotencyKey().trim().length() > 128) {
            return ApiResult.fail(422, "LEGAL_TERMS_CONFIRMATION_REQUIRED");
        }
        accounts.lockActiveAccount(user);
        var published = terms.current(request.locale(), request.jurisdiction(), null);
        if (published.getCode() != 0) return published;
        var view = published.getData();
        if (!"PRODUCTION".equals(view.sourceEnvironment())) {
            return ApiResult.fail(503, "LEGAL_TERMS_ENVIRONMENT_UNAVAILABLE");
        }
        if (StringUtils.hasText(request.runId())) return ApiResult.fail(409, "LEGAL_TERMS_RUN_SCOPE_INVALID");
        if (!view.version().equals(request.version().trim()) || !view.requestedLocale().equals(view.resolvedLocale())
                || !view.requestedJurisdiction().equals(view.resolvedJurisdiction())) {
            return ApiResult.fail(409, "LEGAL_TERMS_VERSION_CHANGED");
        }
        String key = request.idempotencyKey().trim();
        var previous = db.query("""
                SELECT locale,jurisdiction,version_label,acknowledged_at FROM nx_robot_legal_terms_ack
                WHERE user_id=? AND idempotency_key=?
                """, (row, index) -> new Receipt(row.getString(1), row.getString(2),
                row.getString(3), row.getObject(4, LocalDateTime.class)), user, key).stream().findFirst().orElse(null);
        if (previous != null) {
            return previous.locale().equals(view.resolvedLocale()) && previous.jurisdiction().equals(view.resolvedJurisdiction())
                    && previous.version().equals(view.version())
                    ? ApiResult.ok(personal(view, previous.at()))
                    : ApiResult.fail(409, "LEGAL_TERMS_ACK_IDEMPOTENCY_CONFLICT");
        }
        if (acknowledgedAt(user, view) != null) return ApiResult.fail(409, "LEGAL_TERMS_ACK_IDEMPOTENCY_CONFLICT");
        var now = LocalDateTime.now(clock);
        db.update("""
                INSERT INTO nx_robot_legal_terms_ack(user_id,locale,jurisdiction,version_label,idempotency_key,acknowledged_at)
                VALUES (?,?,?,?,?,?)
                """, user, view.resolvedLocale(), view.resolvedJurisdiction(), view.version(), key, now);
        return ApiResult.ok(personal(view, now));
    }

    private LocalDateTime acknowledgedAt(long user, LegalTermsCurrentView view) {
        return db.queryForObject("""
                SELECT MIN(acknowledged_at) FROM nx_robot_legal_terms_ack WHERE user_id=? AND jurisdiction=? AND version_label=?
                """, LocalDateTime.class, user, view.resolvedJurisdiction(), view.version());
    }

    private LegalTermsCurrentView personal(LegalTermsCurrentView view, LocalDateTime acknowledged) {
        return new LegalTermsCurrentView(view.source(), view.sourceEnvironment(), view.runId(), view.requestedLocale(),
                view.resolvedLocale(), view.requestedJurisdiction(), view.resolvedJurisdiction(), view.provenance(),
                view.version(), view.effectiveAt(), view.title(), view.summary(), view.sections(),
                acknowledged != null, acknowledged);
    }

    private record Receipt(String locale, String jurisdiction, String version, LocalDateTime at) {}
}
