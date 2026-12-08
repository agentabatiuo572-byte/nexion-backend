package ffdd.opsconsole.user.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record UserPresenceView(boolean online, boolean loggedIn, String client, String model,
                               long h5Sessions, LocalDateTime lastSeenAt) {
    public record Window(Instant asOf, LocalDateTime at, int idleDays) {}

    public record Summary(long online, long ios, long android, long h5, long appUnknown, Instant asOf) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LoginDevice(String deviceKey, String client, String model, String deviceName, boolean mergedByName,
                              LocalDateTime firstLoginAt, LocalDateTime lastActiveAt, long loginCount,
                              boolean loginCountIncludesLegacy, String lastIpMasked, String status) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Acquisition(Registration registration, H5DownloadClicks h5DownloadClicks,
                              FirstAppLogin firstAppLogin, boolean earlierUnconfirmedSessions) {}

    public record Registration(String client, LocalDateTime at) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record H5DownloadClicks(LocalDate since, String notCounted, DownloadDays ios, DownloadDays android,
                                   DownloadDays official) {}

    public record DownloadDays(LocalDate firstDate, LocalDate lastDate, long days) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record FirstAppLogin(String client, String model, LocalDateTime at, Boolean newInstall) {}
}
