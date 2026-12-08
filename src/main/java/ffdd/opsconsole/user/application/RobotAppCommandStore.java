package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Robot command receipts are read and written under the caller's robot account lock. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotAppCommandStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public <T> ApiResult<T> replay(long user, String scope, String key, String fingerprint, Class<T> dataType) {
        return read(user, scope, key, RobotAppOtpService.digest(fingerprint), dataType);
    }

    public <T> ApiResult<T> result(long user, String scope, String key, Class<T> dataType) {
        return read(user, scope, key, null, dataType);
    }

    private <T> ApiResult<T> read(long user, String scope, String key, String expectedHash, Class<T> dataType) {
        var receipt = db.query("""
                SELECT LOWER(HEX(request_hash)), COALESCE(result_json,error_json) FROM nx_robot_app_command
                WHERE user_id=? AND scope=? AND command_key=?
                  AND (expires_at IS NULL OR expires_at>CURRENT_TIMESTAMP(6))
                """, (row, index) -> new Receipt(row.getString(1), row.getString(2)), user, scope, key)
                .stream().findFirst().orElse(null);
        if (receipt == null) return null;
        if (expectedHash != null && !expectedHash.equals(receipt.hash())) {
            throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        if (receipt.body() == null) throw new BizException(409, "IDEMPOTENCY_RESULT_UNKNOWN");
        try {
            JsonNode body = json.readTree(receipt.body());
            JsonNode data = body.path("data");
            return new ApiResult<>(body.path("code").intValue(), body.path("message").textValue(),
                    data.isNull() || data.isMissingNode() ? null : json.treeToValue(data, dataType));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Robot command receipt is unreadable", ex);
        }
    }

    public void record(long user, String scope, String key, String fingerprint, ApiResult<?> response) {
        record(user, scope, key, fingerprint, response, null);
    }

    public void recordReplacingExpired(long user, String scope, String key, String fingerprint,
            ApiResult<?> response, boolean temporary) {
        db.update("""
                DELETE FROM nx_robot_app_command WHERE user_id=? AND scope=? AND command_key=?
                  AND expires_at<=CURRENT_TIMESTAMP(6)
                """, user, scope, key);
        record(user, scope, key, fingerprint, response, temporary ? 24 : null);
    }

    private void record(long user, String scope, String key, String fingerprint, ApiResult<?> response, Integer hours) {
        boolean success = response.getCode() == 0;
        String body;
        try {
            body = json.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Robot command receipt cannot be saved", ex);
        }
        db.update("""
                INSERT INTO nx_robot_app_command
                  (user_id,scope,command_key,request_hash,result_status,result_json,error_json,expires_at)
                VALUES (?,?,?,UNHEX(?),?,?,?,TIMESTAMPADD(HOUR,?,CURRENT_TIMESTAMP(6)))
                """, user, scope, key, RobotAppOtpService.digest(fingerprint), success ? "SUCCEEDED" : "REJECTED",
                success ? body : null, success ? null : body, hours);
    }

    private record Receipt(String hash, String body) {}
}
