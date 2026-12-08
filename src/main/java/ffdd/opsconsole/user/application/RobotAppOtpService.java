package ffdd.opsconsole.user.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HexFormat;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Robot-only short-lived credentials. Callers serialize changes on the robot account row. */
@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotAppOtpService {
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;

    public void issue(long userId, String purpose, String binding, String token, Instant expiresAt) {
        String key = storedKey(purpose, binding, token);
        Instant now = clock.instant();
        db.update("DELETE FROM nx_robot_otp_challenge WHERE user_id=? AND challenge_no LIKE ? AND expires_at<=?",
                userId, purpose + "-%", dbTime(now.minusSeconds(86_400)));
        db.update("""
                INSERT INTO nx_robot_otp_challenge(challenge_no,user_id,credential_phone,expires_at,issued_at)
                SELECT ?,id,phone,?,? FROM nx_robot_account WHERE id=?
                """, key, dbTime(expiresAt), dbTime(now), userId);
    }

    public int issuedSince(long userId, String purpose, Instant since) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM nx_robot_otp_challenge WHERE user_id=? AND challenge_no LIKE ? AND issued_at>=?
                """, Integer.class, userId, purpose + "-%", dbTime(since));
    }

    public void invalidate(long userId, String purpose) {
        db.update("""
                UPDATE nx_robot_otp_challenge SET consumed=1
                WHERE user_id=? AND challenge_no LIKE ? AND consumed=0 AND expires_at>?
                """, userId, purpose + "-%", dbTime(clock.instant()));
    }

    public boolean verify(long userId, String purpose, String binding, String token, String code, int maxAttempts) {
        String key = storedKey(purpose, binding, token);
        int updated = db.update("""
                UPDATE nx_robot_otp_challenge c JOIN nx_robot_account r ON r.id=c.user_id AND r.phone<=>c.credential_phone
                SET c.attempts=c.attempts+1
                WHERE c.challenge_no=? AND c.user_id=? AND c.expires_at>? AND c.consumed=0 AND c.attempts<?
                """, key, userId, dbTime(clock.instant()), maxAttempts);
        if (updated != 1 || !MessageDigest.isEqual(accounts.fixedOtp(userId).getBytes(StandardCharsets.UTF_8),
                code.getBytes(StandardCharsets.UTF_8))) return false;
        db.update("UPDATE nx_robot_otp_challenge SET consumed=1 WHERE challenge_no=? AND user_id=?", key, userId);
        return true;
    }

    public Instant openExpiry(long userId, String purpose, String binding, String token) {
        return db.query("""
                SELECT c.expires_at FROM nx_robot_otp_challenge c
                JOIN nx_robot_account r ON r.id=c.user_id AND r.phone<=>c.credential_phone
                WHERE c.challenge_no=? AND c.user_id=? AND c.consumed=0 AND c.expires_at>?
                """, (row, index) -> row.getObject(1, LocalDateTime.class).atZone(clock.getZone()).toInstant(),
                storedKey(purpose, binding, token), userId, dbTime(clock.instant())).stream().findFirst().orElse(null);
    }

    boolean consumeProof(long userId, String purpose, String binding, String token) {
        if (token == null || token.isBlank() || token.length() > 128) return false;
        return db.update("""
                UPDATE nx_robot_otp_challenge c JOIN nx_robot_account r ON r.id=c.user_id AND r.phone<=>c.credential_phone
                SET c.consumed=1
                WHERE c.challenge_no=? AND c.user_id=? AND c.expires_at>? AND c.consumed=0
                """, storedKey(purpose, binding, token), userId, dbTime(clock.instant())) == 1;
    }

    private Timestamp dbTime(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, clock.getZone()));
    }

    private String storedKey(String purpose, String binding, String token) {
        return purpose + "-" + digest(binding + "|" + token).substring(0, 32);
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
