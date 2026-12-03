package ffdd.opsconsole.shared.config;

import ffdd.opsconsole.shared.exception.BizException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

/** Inclusive Vietnam business dates expressed as a half-open database time window. */
public record BusinessDateWindow(LocalDateTime fromInclusive, LocalDateTime toExclusive) {
    private static final ZoneId VIETNAM = ZoneId.of(StorageTime.VIETNAM);

    public static BusinessDateWindow parse(String createdFrom, String createdTo) {
        LocalDate from = parseDate(createdFrom);
        LocalDate to = parseDate(createdTo);
        if (from != null && to != null && from.isAfter(to)) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
        return new BusinessDateWindow(
                from == null ? null : storageStart(from),
                to == null ? null : storageStart(to.plusDays(1)));
    }

    public static LocalDateTime storageStart(LocalDate date) {
        return BusinessCalendar.switchStorageAt(date, VIETNAM, List.of());
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
    }
}
