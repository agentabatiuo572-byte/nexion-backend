package ffdd.opsconsole.content.application;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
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

    // Large, complete analytics replacements can be filled off to the side, without
    // blocking session reads for the entire upload. An abandoned hash expires.
    private static final DefaultRedisScript<Long> STAGE_ANALYTICS = new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
        redis.call('HSET',KEYS[2],unpack(ARGV,2))
        redis.call('EXPIRE',KEYS[2],120)
        return 1
        """, Long.class);
    private static final DefaultRedisScript<Long> SWITCH_ANALYTICS = new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
        local fields = string.match(ARGV[3],'^[^|]+|[^|]+|(.+)$')
        for id in string.gmatch(fields,'[^,]+') do
            if redis.call('HEXISTS',KEYS[5],id) == 0 then return -1 end
        end
        redis.call('RENAME',KEYS[5],KEYS[4])
        redis.call('PERSIST',KEYS[4])
        redis.call('SET',KEYS[2],ARGV[3])
        redis.call('SET',KEYS[3],ARGV[2])
        redis.call('DEL',KEYS[1])
        return 1
        """, Long.class);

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
        -- A retained board may need a damaged part absent from the new capture.
        for id in string.gmatch(ARGV[7],'[^,]+') do
            if live[id] then missing[id] = true end
        end
        for i=8,#ARGV,2 do missing[ARGV[i]] = nil end
        if next(missing) then return -1 end
        -- Bound each AOF command to 64 pairs, retaining the single atomic publication.
        for i=8,#ARGV,128 do
            redis.call('HSET',KEYS[4],unpack(ARGV,i,math.min(i+127,#ARGV)))
        end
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
        local retired = {}
        for _,id in ipairs(stored) do
            if not live[id] then
                retired[#retired+1] = id
                if #retired == 64 then
                    redis.call('HDEL',KEYS[4],unpack(retired))
                    retired = {}
                end
            end
        end
        if #retired > 0 then redis.call('HDEL',KEYS[4],unpack(retired)) end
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
            if (header.length!=3 || header[0].isEmpty() || header[1].isEmpty() || header[2].isEmpty())
                throw new IOException("SUPPORT_SNAPSHOT_MANIFEST_INVALID");
            var ids=List.of(header[2].split(","));
            var values=redis.<String,String>opsForHash().multiGet(base+CHUNKS+header[1],ids);
            // A publisher can replace and retire fields between the pointer and bulk reads.
            if (!header[0].equals(manifest(redis,key,versionKey,"version"))) continue;
            var text=new StringBuilder();
            String repeated=null;
            var hash=sha256();
            var chunk=new ByteArrayOutputStream(128*1024);
            byte[] buffer=new byte[16384];
            for (int i=0;i<ids.size();i++) {
                if (values.get(i)==null) throw new IOException("SUPPORT_SNAPSHOT_PART_MISSING");
                try (var input=new DigestInputStream(new GZIPInputStream(
                        new ByteArrayInputStream(Base64.getDecoder().decode(values.get(i)))),hash)) {
                    chunk.reset();
                    for (int n;(n=input.read(buffer))!=-1;) chunk.write(buffer,0,n);
                    if (!HexFormat.of().formatHex(hash.digest()).equals(ids.get(i)))
                        throw new IOException("SUPPORT_SNAPSHOT_DIGEST_INVALID");
                    String part=chunk.toString(StandardCharsets.UTF_8);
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
        var parts=new Parts(redis,key,day);
        // Only the six analytics views use the repeated observation time. Preserve their existing header.
        int atTime=payload.indexOf(EVALUATED);
        String repeated=atTime<0?null:payload.substring(atTime,payload.indexOf('"',atTime+EVALUATED.length())+1);
        parts.split(payload,true,repeated);
        return publish(redis,lock,key,versionKey,token,revision,parts,failureKey,boards);
    }

    /** Stream the performance JSON in bounded windows. Only the final Lua call publishes a generation. */
    static final class Parts extends java.io.Writer {
        private static final int LIMIT=128*1024;
        private final String chunks;
        private final String day;
        private final Set<String> stored;
        private final StringJoiner damaged=new StringJoiner(",");
        private final List<String> changed=new ArrayList<>();
        private final StringJoiner ids=new StringJoiner(",");
        private final MessageDigest hash=sha256();
        private final CharsetEncoder encoder=StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE);
        private final ByteBuffer raw=ByteBuffer.allocate(3*LIMIT+256);
        private int bytes,written,partCount;
        private char[] window;
        private int count;

        Parts(StringRedisTemplate redis,String key,String day) {
            this.day=day;
            chunks=key+CHUNKS+day;
            var fields=redis.<String,String>opsForHash();
            var existing=new ArrayList<>(fields.keys(chunks));
            stored=new HashSet<>();
            // Verify compressed content in bounded batches. A bad field is regenerated
            // only if this capture can supply the original bytes with the same digest.
            byte[] buffer=new byte[16384];
            for (int start=0;start<existing.size();start+=64) {
                var ids=existing.subList(start,Math.min(start+64,existing.size()));
                var values=fields.multiGet(chunks,ids);
                for (int i=0;i<ids.size();i++) {
                    String id=ids.get(i);
                    if (matches(id,values.get(i),buffer)) stored.add(id);
                    else damaged.add(id);
                }
            }
            if (damaged.length()>0) LOG.warn("Support snapshot damaged parts detected key={}",key);
        }

        private boolean matches(String id,String value,byte[] buffer) {
            if (value==null) return false;
            hash.reset();
            try (var gzip=new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(value)))) {
                int length=0;
                for (int n;(n=gzip.read(buffer))!=-1;) {
                    length+=n;
                    if (length>3*LIMIT+buffer.length) return false;
                    hash.update(buffer,0,n);
                }
                return HexFormat.of().formatHex(hash.digest()).equals(id);
            } catch (IllegalArgumentException | IOException invalid) {
                return false;
            } finally {
                hash.reset();
            }
        }

        @Override public void write(char[] data,int offset,int length) throws IOException {
            if (window==null) window=new char[2*LIMIT];
            while (length>0) {
                int copied=Math.min(length,window.length-count);
                System.arraycopy(data,offset,window,count,copied);
                count+=copied;
                offset+=copied;
                length-=copied;
                if (count==window.length) {
                    int consumed=split(new String(window),false,null);
                    count-=consumed;
                    System.arraycopy(window,consumed,window,0,count);
                }
            }
        }

        // A flush is not an end-of-document signal. The trailing partial chunk needs more input.
        @Override public void flush() {}
        @Override public void close() {
            if (count>0) split(new String(window,0,count),true,null);
            count=0;
        }

        private int split(String payload,boolean last,String repeated) {
            int start=0;
            // Retain 40 characters of lookahead for a customer ID that crosses the window boundary.
            while (last ? start<payload.length() : payload.length()-start>=LIMIT+40) {
                int limit=Math.min(start+LIMIT,payload.length());
                int end=limit;
                for (int at=start+80*1024;at<limit;at++) {
                    if (payload.charAt(at)=='"' && (payload.startsWith("\"customerId\":",at)
                            || payload.startsWith("\"rootCustomerId\":",at))) {
                        int comma=payload.indexOf(',',at);
                        if (comma>at && comma-at<40 && (payload.charAt(comma-1)&7)==0) {end=at;break;}
                    }
                }
                if (Character.isHighSurrogate(payload.charAt(end-1)) && end<payload.length()) end--;
                CharBuffer chars;
                if (repeated!=null) {
                    String part=payload.substring(start,end).replace(repeated,"\0");
                    if (start==0) part=repeated+"\n"+part;
                    chars=CharBuffer.wrap(part);
                } else chars=CharBuffer.wrap(payload,start,end);
                // Reuse the encoded bytes for the digest and (only for new fields) gzip.
                raw.clear();
                if (!encoder.reset().encode(chars,raw,true).isUnderflow() || !encoder.flush(raw).isUnderflow())
                    throw new IllegalStateException("SUPPORT_SNAPSHOT_ENCODING_FAILED");
                int length=raw.position();
                start=end;
                bytes+=length;
                hash.update(raw.array(),0,length);
                String id=HexFormat.of().formatHex(hash.digest());
                ids.add(id);
                partCount++;
                if (!stored.add(id)) continue;
                var data=new ByteArrayOutputStream();
                try (var gzip=new GZIPOutputStream(data)) {gzip.write(raw.array(),0,length);}
                catch (IOException failure) {throw new IllegalStateException("SUPPORT_SNAPSHOT_COMPRESSION_FAILED",failure);}
                String compressed=Base64.getEncoder().encodeToString(data.toByteArray());
                written+=compressed.length();
                changed.add(id);
                changed.add(compressed);
            }
            return start;
        }
    }

    static boolean publish(StringRedisTemplate redis,String lock,String key,String versionKey,String token,
                           String revision,Parts parts,String failureKey,Map<String,Boolean> boards) {
        var keys=new ArrayList<>(List.of(lock,key+MANIFEST,versionKey,parts.chunks));
        var args=new ArrayList<>(List.of(token,revision,revision+"|"+parts.day+"|"+parts.ids,"0","0","0"));
        if (failureKey!=null) {
            keys.add(failureKey);
            boards.forEach((board,write)->{
                args.set(keys.size()-2,write?"1":"0");
                keys.add(board+MANIFEST);
            });
        }
        boolean performance=failureKey!=null;
        if (performance) checkMemory(redis);
        Long outcome;
        try {
            if (!performance && parts.written>=2*1024*1024 && parts.changed.size()==2*parts.partCount) {
                String staging=parts.chunks+":staging:"+token;
                var uploadKeys=List.of(lock,staging);
                for (int i=0;i<parts.changed.size();i+=128) {
                    var batch=new ArrayList<String>(129);
                    batch.add(token);
                    batch.addAll(parts.changed.subList(i,Math.min(i+128,parts.changed.size())));
                    if (!Long.valueOf(1).equals(redis.execute(STAGE_ANALYTICS,uploadKeys,batch.toArray())))
                        return false;
                }
                keys.add(staging);
                outcome=redis.execute(SWITCH_ANALYTICS,keys,args.get(0),args.get(1),args.get(2));
            } else {
                args.add(parts.damaged.toString());
                args.addAll(parts.changed);
                outcome=redis.execute(PUBLISH,keys,args.toArray());
            }
        } finally {
            if (performance) checkMemory(redis);
        }
        if (Long.valueOf(-1).equals(outcome)) {
            LOG.warn("Support snapshot publication rejected due to incomplete parts key={}",key);
            throw new IllegalStateException("SUPPORT_SNAPSHOT_PART_MISSING");
        }
        boolean committed=Long.valueOf(1).equals(outcome);
        LOG.info("Support snapshot key={} rawBytes={} changedChunks={} writtenBytes={} committed={}",
                key,parts.bytes,parts.changed.size()/2,parts.written,committed);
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
