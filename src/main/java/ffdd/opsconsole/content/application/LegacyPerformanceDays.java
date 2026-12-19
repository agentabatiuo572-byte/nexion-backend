package ffdd.opsconsole.content.application;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SetArgs;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanIterator;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.TreeSet;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Operator command for retired v7/v8 daily JSON values. Never called by the sampler. */
public final class LegacyPerformanceDays {
    private static final String HEADER = "B339-GZ1:";
    private static final String DAILY = "uvel:support:performance:v[78]:day:[0-9]{4}-[0-9]{2}-[0-9]{2}:(customers|firstPayment|netContribution)";
    private static final int WINDOW = 256 * 1024;

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String decode(String value) throws IOException {
        if (!value.startsWith(HEADER)) return value;
        return new String(unpack(value), StandardCharsets.UTF_8);
    }

    private static byte[] unpack(String value) throws IOException {
        int split = HEADER.length() + 64;
        if (value.length() <= split || value.charAt(split) != ':') throw new IOException("Invalid daily archive");
        try (var input = new GZIPInputStream(new ByteArrayInputStream(
                Base64.getDecoder().decode(value.substring(split + 1))))) {
            byte[] raw = input.readAllBytes();
            if (!value.substring(HEADER.length(), split).equals(digest(raw)))
                throw new IOException("Daily archive checksum mismatch");
            return raw;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid daily archive encoding", invalid);
        }
    }

    private static byte[] pack(byte[] raw, String hash) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(raw);
        }
        return (HEADER + hash + ":" + Base64.getEncoder().encodeToString(bytes.toByteArray()))
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] read(RedisCommands<String, byte[]> redis, String key) throws IOException {
        byte[] result = new byte[Math.toIntExact(redis.strlen(key))];
        for (int start = 0; start < result.length; start += WINDOW) {
            int end = Math.min(start + WINDOW, result.length);
            byte[] part = redis.getrange(key, start, end - 1);
            if (part.length != end - start) throw new IOException("Changed while reading " + key);
            System.arraycopy(part, 0, result, start, part.length);
        }
        return result;
    }

    private static void convert(RedisCommands<String, byte[]> redis, String mode, String key,
                                Properties inventory) throws IOException {
        String lock = key.substring(0, key.indexOf("day:")) + "lock";
        redis.watch(key, lock);
        long expires = redis.pexpiretime(key);
        if (expires == -2 && inventory.containsKey(key)) {
            long originalExpiry = Long.parseLong(inventory.getProperty(key).split(",")[0]);
            var time = redis.time();
            long now = Long.parseLong(new String(time.get(0), StandardCharsets.US_ASCII)) * 1000
                    + Long.parseLong(new String(time.get(1), StandardCharsets.US_ASCII)) / 1000;
            if (originalExpiry > now) throw new IOException("Missing before expiry " + key);
            redis.unwatch();
            System.out.println("expired " + key);
            return;
        }
        if (expires < 0 || redis.exists(lock) != 0) throw new IOException("No expiry or writer active " + key);
        byte[] before = read(redis, key);
        String head = new String(before, 0, Math.min(16, before.length), StandardCharsets.US_ASCII);
        boolean packed = head.startsWith(HEADER);
        if (!packed && !head.startsWith("{\"snapshot\":")) throw new IOException("Unexpected daily format " + key);
        byte[] raw = packed ? unpack(new String(before, StandardCharsets.US_ASCII)) : before;
        String hash = digest(raw);
        String expected = expires + "," + raw.length + "," + hash;
        if (mode.equals("audit")) inventory.setProperty(key, expected);
        else if (!expected.equals(inventory.getProperty(key))) throw new IOException("Inventory changed " + key);
        if (mode.equals("verify-raw") && packed) throw new IOException("Restore required " + key);
        if (mode.equals("verify-packed") && !packed) throw new IOException("Still uncompressed " + key);
        boolean change = mode.equals("pack") && !packed || mode.equals("restore") && packed;
        if (change) {
            byte[] next = packed ? raw : pack(raw, hash);
            if (!packed && next.length >= before.length) throw new IOException("Compression not beneficial " + key);
            String stage = key + ":staging:" + UUID.randomUUID();
            if (redis.set(stage, new byte[]{0}, new SetArgs().nx().px(300000)) == null)
                throw new IOException("Could not stage " + key);
            try {
                // Reserve the final size once; keep reads and AOF writes bounded on restore as well.
                redis.setrange(stage, next.length - 1, new byte[]{next[next.length - 1]});
                for (int i = 0; i < next.length; i += WINDOW) {
                    if (redis.setrange(stage, i, Arrays.copyOfRange(next, i, Math.min(i + WINDOW, next.length)))
                            != next.length) throw new IOException("Staging expired " + key);
                }
                redis.watch(stage);
                if (redis.pttl(stage) <= 0) throw new IOException("Staging expired " + key);
                byte[] check = read(redis, stage);
                if (!Arrays.equals(next, check) || !packed && !Arrays.equals(raw,
                        unpack(new String(check, StandardCharsets.US_ASCII))))
                    throw new IOException("Staged data mismatch " + key);
                redis.multi();
                redis.rename(stage, key);
                redis.pexpireat(key, expires);
                var done = redis.exec();
                if (done.wasDiscarded() || !"OK".equals(done.get(0)) || !Boolean.TRUE.equals(done.get(1)))
                    throw new IOException("Concurrent change, recheck " + key);
                if (redis.pexpiretime(key) != expires || !Arrays.equals(next, read(redis, key)))
                    throw new IOException("Verify committed value " + key);
                packed = !packed;
            } finally {
                redis.del(stage);
            }
        } else {
            redis.multi();
            redis.pexpiretime(key);
            var verified = redis.exec();
            if (verified.wasDiscarded() || !Long.valueOf(expires).equals(verified.get(0)))
                throw new IOException("Changed during audit " + key);
        }
        System.out.printf("%s %s expires=%d bytes=%d sha256=%s changed=%s%n",
                key, packed ? "packed" : "raw", expires, raw.length, hash, change);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3 || !List.of("audit","pack","restore","verify-raw","verify-packed").contains(args[0]))
            throw new IllegalArgumentException("audit|pack|restore|verify-raw|verify-packed database inventory-file");
        Path file = Path.of(args[2]);
        var inventory = new Properties();
        if (args[0].equals("audit")) inventory.setProperty("db", args[1]);
        else {
            try (var in = Files.newInputStream(file)) { inventory.load(in); }
            if (!args[1].equals(inventory.getProperty("db")) || inventory.size() < 2)
                throw new IOException("Wrong database or empty inventory");
        }
        String socket = System.getenv("B339_REDIS_SOCKET");
        int database = Integer.parseInt(args[1]);
        RedisURI.Builder endpoint;
        if (socket != null) {
            endpoint = RedisURI.Builder.socket(socket);
        } else {
            String host = System.getenv("NEXION_REDIS_HOST");
            String port = System.getenv("NEXION_REDIS_PORT");
            var dedicated = SupportSnapshotRedis.dedicatedEndpoint(host, port);
            if (dedicated == null) {
                endpoint = RedisURI.Builder.redis(host, Integer.parseInt(port))
                        .withPassword(System.getenv("NEXION_REDIS_PASSWORD").toCharArray());
            } else {
                if (database != dedicated.getDatabase()) throw new IOException("Wrong support Redis database");
                endpoint = RedisURI.Builder.redis(dedicated.getHostName(), dedicated.getPort())
                        .withPassword(dedicated.getPassword().get());
            }
        }
        var client = RedisClient.create(endpoint.withDatabase(database).build());
        client.setOptions(ClientOptions.builder().autoReconnect(false).build());
        try (var connection = client.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE))) {
            var redis = connection.sync();
            var keys = new TreeSet<String>();
            var scan = ScanIterator.scan(redis, new ScanArgs().match("uvel:support:performance:v[78]:day:*"));
            scan.forEachRemaining(key -> {
                if (key.matches(DAILY))
                    keys.add(key);
            });
            if (args[0].equals("audit")) {
                if (keys.isEmpty()) throw new IOException("No legacy daily results");
            } else {
                var expected = new TreeSet<>(inventory.stringPropertyNames());
                expected.remove("db");
                if (!expected.containsAll(keys)) throw new IOException("Unexpected new day, check old writers");
                for (String key : expected) {
                    if (!key.matches(DAILY))
                        throw new IOException("Unexpected inventory key");
                }
                keys.addAll(expected);
            }
            for (var key : keys) convert(redis, args[0], key, inventory);
            if (args[0].equals("audit")) {
                try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                    inventory.store(out, "B339 original expiry, bytes, sha256");
                }
            }
        } finally {
            client.shutdown();
        }
    }
}
