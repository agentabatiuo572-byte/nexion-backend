package ffdd.opsconsole.content.application;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** The existing version/cutoff also identifies a legacy writer after a rollback. */
final class SupportSnapshotShards {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(SupportSnapshotShards.class);
    private static final String MANIFEST = ":parts";
    private static final String CHUNKS = ":chunks:";
    private static final String EVALUATED = "\"evaluatedDbAt\":\"";
    private static final DefaultRedisScript<String> CURRENT = new DefaultRedisScript<>("""
        local manifest
        if ARGV[1] == 'version' then manifest = redis.call('GETRANGE',KEYS[1],0,63)
        else manifest = redis.call('GET',KEYS[1]) end
        if not manifest then return nil end
        local revision = string.match(manifest,'^([^|]+)|')
        if #KEYS == 2 and redis.call('GET',KEYS[2]) ~= revision then return nil end
        if ARGV[1] == 'version' then return revision end
        return manifest
        """, String.class);

    // One script protects the previous generation from a lost lease, stale cutoff or incomplete set.
    // Three day pointers can refer to different captures. Keep the union of their live fields.
    static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
        local performance = #KEYS > 4
        if performance then
            local cutoff = redis.call('GET',KEYS[3])
            if cutoff and tonumber(cutoff) >= tonumber(ARGV[2]) then return 0 end
        end
        local previous = redis.call('GET',KEYS[2])
        local live = {}
        local function include(manifest)
            if not manifest then return end
            local fields = string.match(manifest,'^[^|]+|[^|]+|(.+)$')
            for id in string.gmatch(fields,'[^,]+') do live[id] = true end
        end
        include(ARGV[3])
        if performance then
            for i=6,8 do
                if ARGV[i-2] == '0' then include(redis.call('GET',KEYS[i])) end
            end
        end
        local stored = redis.call('HKEYS',KEYS[4])
        local missing = {}
        for id in pairs(live) do missing[id] = true end
        for _,id in ipairs(stored) do missing[id] = nil end
        for i=7,#ARGV,2 do missing[ARGV[i]] = nil end
        if next(missing) then return 0 end
        for i=7,#ARGV,2 do redis.call('HSET',KEYS[4],ARGV[i],ARGV[i+1]) end
        if performance then
            for i=6,8 do
                if ARGV[i-2] == '1' then redis.call('SET',KEYS[i],ARGV[3],'EX',259200) end
            end
            local failure = redis.call('GET',KEYS[5])
            if not failure or tonumber(failure) <= tonumber(ARGV[2]) then redis.call('DEL',KEYS[5]) end
            local oldDay = previous and string.match(previous,'^[^|]+|([%d-]+)|')
            if oldDay then
                local oldKey = string.gsub(KEYS[4],'[%d-]+$',oldDay)
                if oldKey ~= KEYS[4] then redis.call('EXPIRE',oldKey,259200) end
            end
        end
        redis.call('SET',KEYS[2],ARGV[3])
        redis.call('SET',KEYS[3],ARGV[2])
        for _,id in ipairs(stored) do
            if not live[id] then redis.call('HDEL',KEYS[4],id) end
        end
        redis.call('DEL',KEYS[1])
        return 1
        """, Long.class);

    private static String manifest(StringRedisTemplate redis,String key,String versionKey,String mode) {
        return redis.execute(CURRENT,versionKey==null ? List.of(key + MANIFEST) : List.of(key + MANIFEST,versionKey),mode);
    }

    static String version(StringRedisTemplate redis,String key,String versionKey) {
        String revision = manifest(redis,key,versionKey,"version");
        if (revision != null) return revision;
        return SupportSnapshotRedis.version(redis,versionKey==null ? List.of(key) : List.of(versionKey,key));
    }

    static String read(StringRedisTemplate redis,String key,String versionKey,String base) throws IOException {
        for (int attempt=0;attempt<2;attempt++) {
            String parts=manifest(redis,key,versionKey,"full");
            if (parts==null) return redis.opsForValue().get(key);
            var header=parts.split("[|]",3);
            var ids=List.of(header[2].split(","));
            var values=redis.<String,String>opsForHash().multiGet(base+CHUNKS+header[1],ids);
            // A publisher can replace and retire fields between the pointer and bulk reads.
            if (!header[0].equals(manifest(redis,key,versionKey,"version"))) continue;
            var text=new StringBuilder();
            String repeated=null;
            var hash=sha256();
            for (int i=0;i<ids.size();i++) {
                if (values.get(i)==null) throw new IOException("SUPPORT_SNAPSHOT_PART_MISSING");
                try (var gzip=new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(values.get(i))))) {
                    byte[] chunk=gzip.readAllBytes();
                    if (!HexFormat.of().formatHex(hash.digest(chunk)).equals(ids.get(i)))
                        throw new IOException("SUPPORT_SNAPSHOT_DIGEST_INVALID");
                    String part=new String(chunk,StandardCharsets.UTF_8);
                    if (i==0 && part.startsWith(EVALUATED)) {
                        int newline=part.indexOf('\n');
                        repeated=part.substring(0,newline);
                        part=part.substring(newline+1);
                    }
                    text.append(repeated==null?part:part.replace("\0",repeated));
                } catch(IllegalArgumentException failure) {
                    throw new IOException("SUPPORT_SNAPSHOT_COMPRESSED_DATA_INVALID",failure);
                }
            }
            return text.toString();
        }
        throw new IOException("SUPPORT_SNAPSHOT_VERSION_CHANGED");
    }

    static boolean publish(StringRedisTemplate redis,String lock,String key,String versionKey,String token,
                           String revision,String payload,String day,String failureKey,Map<String,Boolean> boards) {
        String chunks=key+CHUNKS+day;
        var stored=new HashSet<>(redis.<String,String>opsForHash().keys(chunks));
        var keys=new ArrayList<>(List.of(lock,key+MANIFEST,versionKey,chunks));
        var args=new ArrayList<>(List.of(token,revision,"","0","0","0"));
        if (failureKey!=null) {
            keys.add(failureKey);
            boards.forEach((board,write)->{
                args.set(keys.size()-2,write?"1":"0");
                keys.add(board+MANIFEST);
            });
        }
        var ids=new StringJoiner(",");
        var hash=sha256();
        // One observation time is repeated across the six customer views. A raw zero byte
        // cannot occur in JSON. Restore the exact field before the existing decoder sees it.
        int atTime=payload.indexOf(EVALUATED);
        String repeated=atTime<0?null:payload.substring(atTime,payload.indexOf('"',atTime+EVALUATED.length())+1);
        int bytes=0,written=0;
        for (int start=0;start<payload.length();) {
            // A customer boundary resynchronizes the next group after an insert or a variable-length edit.
            int limit=Math.min(start+128*1024,payload.length());
            int end=limit;
            for (int at=start+24*1024;at<limit;at++) {
                if (payload.charAt(at)=='"' && (payload.startsWith("\"customerId\":",at)
                        || payload.startsWith("\"rootCustomerId\":",at))) {
                    int last=payload.indexOf(',',at);
                    if (last>at && last-at<40 && (payload.charAt(last-1)&7)==0) {end=at;break;}
                }
            }
            if (Character.isHighSurrogate(payload.charAt(end-1))) end--;
            String part=payload.substring(start,end);
            if (repeated!=null) {
                part=part.replace(repeated,"\0");
                if (start==0) part=repeated+"\n"+part;
            }
            byte[] raw=part.getBytes(StandardCharsets.UTF_8);
            start=end;
            bytes+=raw.length;
            String id=HexFormat.of().formatHex(hash.digest(raw));
            ids.add(id);
            if (!stored.add(id)) continue;
            var data=new ByteArrayOutputStream();
            try (var gzip=new GZIPOutputStream(data)) {gzip.write(raw);}
            catch (IOException failure) {throw new IllegalStateException("SUPPORT_SNAPSHOT_COMPRESSION_FAILED",failure);}
            String compressed=Base64.getEncoder().encodeToString(data.toByteArray());
            written+=compressed.length();
            args.add(id);
            args.add(compressed);
        }
        args.set(2,revision+"|"+day+"|"+ids);
        boolean committed=Long.valueOf(1).equals(redis.execute(PUBLISH,keys,args.toArray()));
        LOG.info("Support snapshot key={} rawBytes={} changedChunks={} writtenBytes={} committed={}",
                key,bytes,(args.size()-6)/2,written,committed);
        return committed;
    }

    static void checkMemory(StringRedisTemplate redis) {
        try {
            var info=redis.execute((RedisCallback<Properties>) connection->connection.serverCommands().info("memory"));
            if (info==null) return;
            long used=Long.parseLong(info.getProperty("used_memory","0"));
            long limit=Long.parseLong(info.getProperty("maxmemory","0"));
            if (limit>0 && used>=limit*0.7) LOG.warn("Support Redis memory >=70% usedBytes={} maxBytes={}",used,limit);
        } catch(DataAccessException failure) {
            LOG.warn("Support Redis memory check unavailable type={}",failure.getClass().getSimpleName());
        }
    }

    private static MessageDigest sha256() {
        try {return MessageDigest.getInstance("SHA-256");}
        catch (NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
}
