package ffdd.opsconsole.content.application;

import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** Keep bulk traffic off the connection used by sessions, permissions and chat. */
@Component
final class SupportSnapshotRedis implements DisposableBean {
    private final LettuceConnectionFactory factory;
    final StringRedisTemplate template;

    SupportSnapshotRedis(LettuceConnectionFactory shared) {
        var core = shared.getStandaloneConfiguration();
        var target = dedicatedEndpoint(core.getHostName(), Integer.toString(core.getPort()));
        factory = new LettuceConnectionFactory(target == null ? core : target, shared.getClientConfiguration());
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
    }

    // Unconfigured deployments keep the original connection until their statistics have been copied.
    static RedisStandaloneConfiguration dedicatedEndpoint(String coreHost, String corePort) {
        String host = System.getenv("NEXION_SUPPORT_REDIS_HOST");
        String port = System.getenv("NEXION_SUPPORT_REDIS_PORT");
        String password = System.getenv("NEXION_SUPPORT_REDIS_PASSWORD");
        if (host == null && port == null && password == null) return null;
        if (host == null || host.isBlank() || port == null || port.isBlank()
                || password == null || password.isBlank()) {
            throw new IllegalArgumentException("Incomplete support Redis configuration");
        }
        var endpoint = new RedisStandaloneConfiguration(host.trim(), Integer.parseInt(port));
        if (endpoint.getHostName().equalsIgnoreCase(coreHost) && endpoint.getPort() == Integer.parseInt(corePort)) {
            throw new IllegalArgumentException("Support statistics require a separate Redis instance");
        }
        endpoint.setPassword(password);
        return endpoint;
    }

    @Override public void destroy() { factory.destroy(); }

    // The publication token and the existence, size and edges of its data are checked atomically.
    // Old writers have no token. Day keys already carry sourceVersion in their first 256 bytes.
    private static final DefaultRedisScript<String> VERSION = new DefaultRedisScript<>("""
        local version = ''
        if ARGV[1] == '1' then
            version = redis.call('GET', KEYS[1])
            if not version then return nil end
        end
        for i = 1 + tonumber(ARGV[1]), #KEYS do
            local size = redis.call('STRLEN', KEYS[i])
            if size == 0 then return nil end
            local head = redis.call('GETRANGE', KEYS[i], 0, 255)
            local tail = redis.call('GETRANGE', KEYS[i], -128, -1)
            version = version .. ':' .. size .. ':' .. redis.sha1hex(head .. tail)
        end
        return version
        """, String.class);

    static String version(StringRedisTemplate redis, List<String> keys) {
        return redis.execute(VERSION, keys, keys.size() == 1 ? "0" : "1");
    }

    // Periodic full reads also catch an out-of-band edit in the middle of a same-size value.
    record Revision(String value, long loadedAt) {
        Revision(String value) { this(value, System.nanoTime()); }
        boolean matches(String current) {
            return value != null && value.equals(current)
                    && System.nanoTime() - loadedAt < Duration.ofMinutes(1).toNanos();
        }
    }
}
