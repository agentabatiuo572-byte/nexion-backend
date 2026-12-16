package ffdd.opsconsole.auth.web;

import com.fasterxml.jackson.databind.JsonNode;
import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.mapper.AuthSessionMapper;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ClientReportingController {
    @org.springframework.beans.factory.annotation.Value("${nexion.deployment.test-http-only:false}")
    private boolean testHttpOnly;
    private final JdbcTemplate jdbc;
    private final AuthSessionMapper sessions;
    private final PlatformConfigFacade config;
    private final Clock clock;

    @EventListener(ApplicationReadyEvent.class)
    public void startReporting() {
        if (testHttpOnly) return;
        jdbc.update("""
                INSERT IGNORE INTO nx_client_reporting_start(kind,started_at)
                VALUES ('FIRST_OPEN',UTC_TIMESTAMP(6)),('H5_CLICK',UTC_TIMESTAMP(6))
                """);
    }

    @PostMapping("/api/app/presence/heartbeat")
    public ApiResult<Void> heartbeat(Authentication actor) {
        if (!RobotAppSessionService.isRobot(actor)) requireSession(actor);
        return ApiResult.ok();
    }

    @PostMapping("/api/app/installations/first-open")
    public ApiResult<Map<String, Boolean>> firstOpen(@RequestBody(required = false) JsonNode request) {
        String installationId = text(request, "installationId");
        String platform = text(request, "platform");
        String version = text(request, "appVersion");
        String build = text(request, "appBuild");
        if (!installationId.matches("[A-Za-z0-9._:-]{1,128}") || !Set.of("ios", "android").contains(platform)
                || version.isBlank() || version.length() > 32 || build.isBlank() || build.length() > 32) {
            throw new BizException(400, "FIRST_OPEN_INVALID");
        }
        var recorded = jdbc.update("""
                INSERT IGNORE INTO nx_app_first_open(installation_id,platform,app_version,app_build,received_at)
                VALUES (?,?,?,?,UTC_TIMESTAMP(6))
                """, installationId, platform, version, build);
        return ApiResult.ok(Map.of("recorded", recorded == 1));
    }

    @PostMapping("/api/app/download-clicks")
    public ApiResult<Void> click(Authentication actor, @RequestBody(required = false) JsonNode request) {
        if (RobotAppSessionService.isRobot(actor)) return ApiResult.ok();
        String sessionId = requireSession(actor);
        String target = text(request, "target");
        if (!Set.of("ios", "android", "official").contains(target)) {
            throw new BizException(400, "DOWNLOAD_CLICK_INVALID");
        }
        long userId = Long.parseLong(actor.getName());
        if (!sessions.isLiveH5UserSession(sessionId, userId, idleDays())) {
            throw new BizException(403, "H5_SESSION_REQUIRED");
        }
        jdbc.update("""
                INSERT IGNORE INTO nx_h5_download_click(user_id,biz_date,target)
                SELECT id,?,? FROM nx_user WHERE id=? AND sandbox=0 AND is_deleted=0
                """, BusinessCalendar.legacy().dateAt(clock.instant()), target, userId);
        return ApiResult.ok();
    }

    private int idleDays() {
        return config.sessionLifetimes().idleDays();
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isTextual() ? value.textValue() : "";
    }

    private static String requireSession(Authentication actor) {
        if (actor == null || !actor.isAuthenticated() || !(actor.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(details.get("subjectType")) || !(details.get("sessionId") instanceof String id)
                || id.isBlank()) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        return id;
    }
}
