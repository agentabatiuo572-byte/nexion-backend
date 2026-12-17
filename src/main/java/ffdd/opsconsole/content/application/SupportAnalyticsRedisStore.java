package ffdd.opsconsole.content.application;

import ffdd.opsconsole.shared.exception.BizException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** One complete statistics generation; contains no authenticated operator response. */
@Service
public class SupportAnalyticsRedisStore {
    static final String SNAPSHOT_KEY="uvel:support:analytics:v1:snapshot";
    private static final String VERSION_KEY=SNAPSHOT_KEY+":version";
    static final String LOCK_KEY="uvel:support:analytics:v1:lock";
    static final Duration LOCK_LEASE=Duration.ofSeconds(120);
    static final DefaultRedisScript<Long> RENEW=new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        return redis.call('PEXPIRE', KEYS[1], ARGV[2])
        """,Long.class);
    static final DefaultRedisScript<Long> PUBLISH=SupportSnapshotShards.PUBLISH;
    static final DefaultRedisScript<Long> RELEASE=new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        return redis.call('DEL', KEYS[1])
        """,Long.class);
    private final StringRedisTemplate redis;
    public SupportAnalyticsRedisStore(StringRedisTemplate redis) {this.redis=redis;}

    @org.springframework.beans.factory.annotation.Autowired
    SupportAnalyticsRedisStore(SupportSnapshotRedis snapshots) {this(snapshots.template);}

    String version() {
        try {return SupportSnapshotShards.version(redis,SNAPSHOT_KEY,VERSION_KEY);}
        catch(DataAccessException failure) {throw unavailable();}
    }
    public String read() {
        try {return SupportSnapshotShards.read(redis,SNAPSHOT_KEY,VERSION_KEY,SNAPSHOT_KEY);}
        catch(DataAccessException failure) {throw unavailable();}
        catch(java.io.IOException | RuntimeException failure) {throw new BizException(503,"SUPPORT_ANALYTICS_CACHE_INVALID");}
    }
    public String tryLock() {
        String token=UUID.randomUUID().toString();
        try {return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK_KEY,token,LOCK_LEASE))?token:null;}
        catch(DataAccessException failure) {throw unavailable();}
    }
    public void renew(String token) {
        try {
            if(!Long.valueOf(1).equals(redis.execute(RENEW,List.of(LOCK_KEY),token,Long.toString(LOCK_LEASE.toMillis()))))
                throw new BizException(503,"SUPPORT_ANALYTICS_CACHE_LEASE_LOST");
        } catch(DataAccessException failure) {throw unavailable();}
    }
    public boolean publish(String token,String payload) {
        if(token==null || token.isBlank() || payload==null || payload.isBlank())throw new IllegalArgumentException("COMPLETE_STATISTICS_GENERATION_REQUIRED");
        try {
            SupportSnapshotShards.checkMemory(redis);
            return SupportSnapshotShards.publish(redis,LOCK_KEY,SNAPSHOT_KEY,VERSION_KEY,token,token,payload,
                    "current",null,java.util.Map.of());
        }
        catch(DataAccessException failure) {throw unavailable();}
    }
    public void release(String token) {
        if(token==null)return;
        try {redis.execute(RELEASE,List.of(LOCK_KEY),token);}
        catch(DataAccessException failure) {throw unavailable();}
    }
    private static BizException unavailable() {return new BizException(503,"SUPPORT_ANALYTICS_CACHE_UNAVAILABLE");}
}
