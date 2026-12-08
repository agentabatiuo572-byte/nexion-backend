package ffdd.opsconsole.bi.infrastructure;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class WebsiteDownloadClicks {
    private static final long BUCKET_SECONDS = 1800;

    private final RestClient client;
    private final String url;
    private final String token;
    private final AtomicReference<Coverage> lastCoverage = new AtomicReference<>();

    public WebsiteDownloadClicks(
            RestClient.Builder builder,
            @Value("${UVEL_WEBSITE_DOWNLOAD_CLICKS_URL:https://www.uvel.ai/api/internal/download-clicks}") String url,
            @Value("${UVEL_WEBSITE_DOWNLOAD_CLICKS_TOKEN:}") String token) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(4));
        this.client = builder.clone().requestFactory(factory).build();
        this.url = url;
        this.token = token;
    }

    public Snapshot read(Instant from, Instant to) {
        Instant alignedFrom = bucketStart(from);
        Instant alignedTo = bucketStart(to);
        if (!alignedTo.equals(to)) alignedTo = alignedTo.plusSeconds(BUCKET_SECONDS);
        if (token.isBlank()) return unavailable();
        Payload response;
        try {
            response = client.get()
                    .uri(url + "?from={from}&to={to}", alignedFrom, alignedTo)
                    .headers(headers -> headers.setBearerAuth(token))
                    .retrieve()
                    .body(Payload.class);
        } catch (RestClientException | IllegalArgumentException unavailable) {
            return unavailable();
        }
        if (response == null || response.startedAt() == null || response.coveredUntil() == null
                || !bucketStart(response.startedAt()).equals(response.startedAt())
                || response.coveredUntil().isBefore(response.startedAt()) || response.buckets() == null) {
            return unavailable();
        }

        Coverage coverage = new Coverage(response.startedAt(), response.coveredUntil());
        lastCoverage.set(coverage);
        Instant firstExpected = alignedFrom.isAfter(coverage.startedAt()) ? alignedFrom : coverage.startedAt();
        Instant coveredEnd = alignedTo.isBefore(coverage.coveredUntil()) ? alignedTo : coverage.coveredUntil();
        Map<Instant, Bucket> buckets = new HashMap<>();
        for (Bucket bucket : response.buckets()) {
            if (bucket == null || bucket.start() == null || bucket.start().isBefore(firstExpected)
                    || !bucket.start().isBefore(coveredEnd) || !bucketStart(bucket.start()).equals(bucket.start())
                    || bucket.ios() == null || bucket.android() == null || bucket.webApp() == null
                    || bucket.ios() < 0 || bucket.android() < 0 || bucket.webApp() < 0
                    || buckets.putIfAbsent(bucket.start(), bucket) != null) {
                return new Snapshot(coverage, Map.of(), false);
            }
        }
        for (Instant start = firstExpected; start.isBefore(coveredEnd); start = start.plusSeconds(BUCKET_SECONDS)) {
            if (!buckets.containsKey(start)) return new Snapshot(coverage, Map.of(), false);
        }
        return new Snapshot(coverage, buckets, true);
    }

    private Snapshot unavailable() {
        return new Snapshot(lastCoverage.get(), Map.of(), false);
    }

    private static Instant bucketStart(Instant instant) {
        return Instant.ofEpochSecond(Math.floorDiv(instant.getEpochSecond(), BUCKET_SECONDS) * BUCKET_SECONDS);
    }

    public record Coverage(Instant startedAt, Instant coveredUntil) {}
    public record Snapshot(Coverage coverage, Map<Instant, Bucket> buckets, boolean valid) {}
    public record Payload(Instant startedAt, Instant coveredUntil, List<Bucket> buckets) {}
    public record Bucket(Instant start, Long ios, Long android, Long webApp) {}
}
