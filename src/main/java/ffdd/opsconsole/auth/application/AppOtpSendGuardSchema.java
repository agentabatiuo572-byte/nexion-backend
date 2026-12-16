package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.auth.mapper.UserLoginGuardMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Performs the OTP send-rate schema upgrade once, before any sender uses the guard. */
@Component
@RequiredArgsConstructor
class AppOtpSendGuardSchema {
    private final UserLoginGuardMapper mapper;

    @ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.HttpOnly
    private boolean httpOnly;

    @PostConstruct
    void ensureSchema() {
        if (httpOnly) {
            if (mapper.countOtpSendGuardLegacyWindowColumn() == 0 || mapper.countOtpSendGuardDateWindowColumn() > 0) {
                throw new IllegalStateException("OTP_SEND_GUARD_MIGRATION_REQUIRED");
            }
            return;
        }
        mapper.createOtpSendGuardTable();
        if (mapper.countOtpSendGuardLegacyWindowColumn() == 0) {
            mapper.addOtpSendGuardLegacyWindowColumn();
        }
        if (mapper.countOtpSendGuardDateWindowColumn() > 0) {
            mapper.preserveLegacyOtpSendGuardQuota();
            mapper.migrateOtpSendGuardWindowToTimestamp();
        }
        mapper.createOtpSendEventTable();
    }
}
