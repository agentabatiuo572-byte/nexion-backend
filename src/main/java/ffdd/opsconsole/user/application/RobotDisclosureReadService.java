package ffdd.opsconsole.user.application;

import ffdd.opsconsole.content.application.AppRiskDisclosureService;
import ffdd.opsconsole.content.application.RiskDisclosureAckProperties;
import ffdd.opsconsole.content.domain.AppRiskDisclosureView;
import ffdd.opsconsole.shared.api.ApiResult;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotDisclosureReadService {
    private final AppRiskDisclosureService content;
    private final RiskDisclosureAckProperties policy;
    private final RobotAccountService accounts;
    private final RobotAppOtpService challenges;
    private final Clock clock;

    @Transactional
    public ApiResult<AppRiskDisclosureView> current(long userId, String sessionId, String locale) {
        var published = content.publishedForRobot(locale);
        if (published.getCode() != 0) return published;
        var view = published.getData();
        accounts.lockActiveAccount(userId);
        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        OffsetDateTime expiresAt = OffsetDateTime.now(clock).plusMinutes(policy.boundedTokenTtlMinutes());
        challenges.issue(userId, "DISCLOSURE", sessionId + "|" + view.jurisdiction() + "|" + view.version(),
                token, expiresAt.toInstant());
        return ApiResult.ok(new AppRiskDisclosureView(view.source(), view.sourceEnvironment(), view.jurisdiction(),
                view.jurisdictionName(), view.version(), view.languageScope(), view.effectiveDate(), false, null,
                view.chapters(), token, expiresAt, view.minimumReadingSeconds(), view.text()));
    }
}
