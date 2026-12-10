package ffdd.opsconsole.content.application;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Shared limits must be configured before any attachment policy becomes available. */
@Data
@Component
@ConfigurationProperties(prefix = "nexion.support.attachments")
public class SupportAttachmentPolicy {
    private List<String> allowedMimeTypes;
    private Long maxBytes;
    private Long maxPixels;
    private Long ttlSeconds;
    private String appPhotoPython;

    public View view() {
        return view(null);
    }

    Path appPhotoDecoder() {
        if (appPhotoPython == null || appPhotoPython.isBlank()) return null;
        Path python = Path.of(appPhotoPython);
        return python.isAbsolute() && Files.isRegularFile(python) && Files.isExecutable(python) ? python : null;
    }

    View view(Path appPhotoDecoder) {
        boolean configured = allowedMimeTypes != null && !allowedMimeTypes.isEmpty()
                && Set.of("image/png", "image/jpeg").containsAll(allowedMimeTypes)
                && maxBytes != null && maxBytes > 0 && maxBytes < Integer.MAX_VALUE
                && maxPixels != null && maxPixels > 0 && maxPixels <= Integer.MAX_VALUE
                && ttlSeconds != null && ttlSeconds > 0 && ttlSeconds <= Integer.MAX_VALUE;
        if (configured && appPhotoDecoder != null) {
            var appMimeTypes = new ArrayList<>(allowedMimeTypes);
            appMimeTypes.addAll(List.of("image/heic", "image/heif"));
            return new View(true, List.copyOf(appMimeTypes),
                    10L * 1024 * 1024, 25_000_000L, ttlSeconds, null);
        }
        return new View(configured, configured ? List.copyOf(allowedMimeTypes) : List.of(),
                configured ? maxBytes : null, configured ? maxPixels : null,
                configured ? ttlSeconds : null, configured ? null : "ATTACHMENT_POLICY_UNCONFIGURED");
    }

    public record View(boolean available, List<String> allowedMimeTypes, Long maxBytes,
            Long maxPixels, Long ttlSeconds, String unavailableReason) {}
}
