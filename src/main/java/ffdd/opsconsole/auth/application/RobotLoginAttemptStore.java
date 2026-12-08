package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.shared.exception.BizException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "app-enabled"}, havingValue = "true")
class RobotLoginAttemptStore {
    private static final String SCOPE = "AUTH_LOGIN_ATTEMPT";
    private final JdbcTemplate db;

    boolean handles(String id) {
        return id != null && db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_app_command WHERE scope=? AND command_key=?)
                """, Boolean.class, SCOPE, id);
    }

    Attempt find(String id) {
        List<Attempt> matches = db.query("""
                SELECT user_id,command_key,LOWER(HEX(request_hash)),target_reference,resource_reference,
                       JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.clientHash')),
                       JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.phoneHash')),
                       JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.passwordReference')),operation_code
                FROM nx_robot_app_command WHERE scope=? AND command_key=? LIMIT 2
                """, (r, i) -> new Attempt(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9)), SCOPE, id);
        if (matches.size() > 1) throw new BizException(401, "LOGIN_ATTEMPT_RECOVERY_INVALID");
        return matches.isEmpty() ? null : matches.get(0);
    }

    void start(long user, AppLoginContext context, String phone, String challenge) {
        db.update("""
                INSERT INTO nx_robot_app_command(user_id,scope,command_key,request_hash,result_status,
                                                 operation_code,target_reference,result_json)
                VALUES (?,?,?,UNHEX(?),'PENDING','PASSWORD',?,
                        JSON_OBJECT('clientHash',?,'phoneHash',?,'passwordReference',?))
                """, user, SCOPE, context.loginAttemptId(), RobotAppSessionService.digest(context.recoveryProof()), challenge,
                clientHash(context), RobotAppSessionService.digest(phone), RobotAppSessionService.digest(context.authReference()));
    }

    void committed(long user, AppLoginContext context, String session) {
        db.update("""
                UPDATE nx_robot_app_command SET result_status='SUCCEEDED',operation_code=?,resource_reference=?,
                    updated_at=CURRENT_TIMESTAMP(6) WHERE user_id=? AND scope=? AND command_key=?
                """, context.authMethod(), session, user, SCOPE, context.loginAttemptId());
    }

    void validate(Attempt attempt, AppLoginContext context) {
        if (attempt == null || !MessageDigest.isEqual(attempt.proofHash().getBytes(StandardCharsets.US_ASCII),
                RobotAppSessionService.digest(context.recoveryProof()).getBytes(StandardCharsets.US_ASCII))) {
            throw new BizException(401, "LOGIN_ATTEMPT_RECOVERY_INVALID");
        }
        boolean referenceMatches = "PASSWORD".equals(context.authMethod())
                ? attempt.passwordReference().equals(RobotAppSessionService.digest(context.authReference()))
                : "TWO_FACTOR".equals(context.authMethod()) && context.authReference().equals(attempt.challenge());
        if (!referenceMatches || !attempt.clientHash().equals(clientHash(context))
                || (attempt.session() != null && !context.authMethod().equals(attempt.authMethod()))) {
            throw new BizException(409, "LOGIN_ATTEMPT_CONTEXT_MISMATCH");
        }
    }

    private String clientHash(AppLoginContext context) {
        return RobotAppSessionService.digest(context.group().name() + ":" + context.installationId().length()
                + ":" + context.installationId() + ":" + context.executionSupported());
    }

    record Attempt(long user, String id, String proofHash, String challenge, String session,
                   String clientHash, String phoneHash, String passwordReference, String authMethod) {}
}
