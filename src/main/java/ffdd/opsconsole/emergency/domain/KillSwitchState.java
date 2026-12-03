package ffdd.opsconsole.emergency.domain;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Canonical parser for J1 kill-switch state.
 * A missing row means the capability state is unknown and must remain disabled.
 * Every enforcement point uses this fail-closed default so a deleted or
 * unavailable control row cannot reopen a protected business capability.
 */
public final class KillSwitchState {
    public enum Status { ENABLED, DISABLED, UNKNOWN }
    private KillSwitchState() {
    }

    public static boolean enabled(Optional<String> primary, Optional<String> legacy) {
        Optional<String> value = primary == null ? Optional.empty() : primary;
        Optional<String> fallback = legacy == null ? Optional.empty() : legacy;
        return value.or(() -> fallback).map(KillSwitchState::parse).orElse(false);
    }

    public static boolean enabledFailClosed(Optional<String> primary, Optional<String> legacy) {
        return enabled(primary, legacy);
    }

    public static boolean parse(String raw) {
        return status(raw) == Status.ENABLED;
    }

    public static Status status(String raw) {
        String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (Set.of("enabled", "enable", "on", "true", "1").contains(normalized)) return Status.ENABLED;
        if (Set.of("disabled", "disable", "off", "false", "0").contains(normalized)) return Status.DISABLED;
        return Status.UNKNOWN;
    }
}
