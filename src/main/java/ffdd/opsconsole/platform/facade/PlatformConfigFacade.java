package ffdd.opsconsole.platform.facade;

import ffdd.opsconsole.common.boundary.DomainFacade;
import java.util.Map;
import java.util.Optional;

public interface PlatformConfigFacade extends DomainFacade {
    String REGISTRATION_INVITE_CODE_REQUIRED_KEY = "auth.risk.registration.invite_code_required";

    String IOS_NATIVE_CHROME_FLAG = "platform.app.iosNativeChromeEnabled";
    String IOS_NATIVE_CHROME_CONFIG_KEY = "feature." + IOS_NATIVE_CHROME_FLAG;

    Optional<String> activeValue(String configKey);

    default boolean registrationInviteCodeRequired() {
        return !"false".equals(activeValue(REGISTRATION_INVITE_CODE_REQUIRED_KEY).orElse("true"));
    }

    /** Reads a stored value for compatibility with an existing snapshot. */
    default Optional<String> storedValue(String configKey) {
        return activeValue(configKey);
    }

    default Map<String, String> activeValuesByKeys(java.util.Collection<String> keys) {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        for (String key : keys) activeValue(key).ifPresent(value -> values.put(key, value));
        return values;
    }

    default SessionLifetimes sessionLifetimes() {
        return SessionLifetimes.from(activeValue(SessionLifetimes.ACCESS_KEY).orElse(null),
                activeValue(SessionLifetimes.REFRESH_KEY).orElse(null),
                activeValue(SessionLifetimes.IDLE_KEY).orElse(null));
    }

    record SessionLifetimes(int accessHours, int refreshDays, int idleDays) {
        public static final String ACCESS_KEY = "auth.session.access_ttl_hours";
        public static final String REFRESH_KEY = "auth.session.refresh_ttl_days";
        public static final String IDLE_KEY = "auth.session.idle_ttl_days";
        public static final SessionLifetimes DEFAULT = new SessionLifetimes(4, 30, 30);

        public static SessionLifetimes from(String access, String refresh, String idle) {
            return new SessionLifetimes(bounded(access, 4, 1, 24), bounded(refresh, 30, 7, 90),
                    bounded(idle, 30, 7, 90));
        }

        private static int bounded(String raw, int fallback, int min, int max) {
            if (raw == null) return fallback;
            try {
                int value = Integer.parseInt(raw.trim());
                return value >= min && value <= max ? value : fallback;
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }
    }

    /** Reads the current value under a database row lock when called inside a transaction. */
    default Optional<String> activeValueForUpdate(String configKey) {
        return activeValue(configKey);
    }

    /** Holds an admission decision stable through the enclosing transaction. */
    default Optional<String> activeValueForShare(String configKey) {
        return activeValue(configKey);
    }

    void upsertAdminValue(String configKey, String configValue, String valueType, String configGroup, String remark);

    /**
     * Atomically inserts an operator-editable value only when the key has never existed.
     * Disabled and soft-deleted rows still count as existing and are never overwritten.
     */
    default boolean insertAdminValueIfMissing(
            String configKey, String configValue, String valueType, String configGroup, String remark) {
        return false;
    }

    /** Inserts or reactivates a value only while there is no active row for the key. */
    default boolean upsertAdminValueIfUnconfigured(
            String configKey, String configValue, String valueType, String configGroup, String remark) {
        return insertAdminValueIfMissing(configKey, configValue, valueType, configGroup, remark);
    }

    default Map<String, String> activeValuesByGroup(String configGroup) {
        return Map.of();
    }
}
