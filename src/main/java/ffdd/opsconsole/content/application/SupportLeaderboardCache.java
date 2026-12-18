package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import ffdd.opsconsole.content.domain.SupportLeaderboard;
import ffdd.opsconsole.content.domain.SupportLeaderboard.*;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** Only completed, system-owned publications; never stores an authenticated response. */
@Service
public class SupportLeaderboardCache {
    static final String KEY="uvel:support:leaderboard:v1:snapshot", LOCK="uvel:support:leaderboard:v1:lock";
    private static final String VERSION_KEY=KEY+":version";
    private static final String ACCOUNTS_KEY="uvel:support:leaderboard:v1:sample-accounts";
    private static final String ALIASES_KEY="uvel:support:leaderboard:v1:sample-aliases";
    static final Duration LEASE=Duration.ofMinutes(10);
    static final DefaultRedisScript<Long> PUBLISH=new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        redis.call('SET', KEYS[4], ARGV[3])
        if KEYS[5] then redis.call('SET', KEYS[5], ARGV[4]) end
        redis.call('SET', KEYS[3], ARGV[1])
        redis.call('SET', KEYS[2], ARGV[2])
        return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    @Value("${nexion.support.performance.leaderboard-agent-account-enabled:false}")
    private boolean agentAccountEnabled;
    private final ObjectMapper json=new ObjectMapper().registerModule(new JavaTimeModule())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final AtomicReference<Decoded> decoded=new AtomicReference<>();
    private record Decoded(SupportSnapshotRedis.Revision revision,String payload,String accounts,String aliases,Generation generation) { }
    public record Entry(Publication publication,boolean refreshFailed) { }
    // The strict v1 snapshot stays readable on rollback. Both maps are published atomically with it.
    public record Generation(Map<String,Entry> entries,@JsonIgnore Map<String,Map<Long,String>> sampleAccounts,
                             @JsonIgnore Map<String,Map<Long,String>> sampleAliases) {
        public Generation(Map<String,Entry> entries) { this(entries,Map.of(),Map.of()); }
        public Generation(Map<String,Entry> entries,Map<String,Map<Long,String>> sampleAccounts) { this(entries,sampleAccounts,Map.of()); }
        public Generation {
            entries=Map.copyOf(entries);
            sampleAccounts=sampleAccounts==null?Map.of():Map.copyOf(sampleAccounts);
            sampleAliases=sampleAliases==null?Map.of():Map.copyOf(sampleAliases);
        }
        public List<YearMonth> months(Context selected) {
            var months=new TreeSet<YearMonth>();
            for(Entry entry:entries.values()) {Context c=entry.publication().snapshot().context();
                if(c.rankMonth()!=null && !SupportLeaderboardPolicy.beforeProduction(c.rankMonth()) && c.board()==selected.board() && ffdd.opsconsole.common.domain.LegacyUvtProof.matches(c.currency(),selected.currency())
                    && c.scope()==selected.scope() && c.approvedGroupIds().equals(selected.approvedGroupIds())
                    && c.definitionVersion().equals(selected.definitionVersion()))months.add(c.rankMonth());}
            return List.copyOf(months.descendingSet());
        }
    }
    public SupportLeaderboardCache(StringRedisTemplate redis){this.redis=redis;}
    @org.springframework.beans.factory.annotation.Autowired
    SupportLeaderboardCache(SupportSnapshotRedis snapshots){this(snapshots.template);}
    boolean agentAccountEnabled(){return agentAccountEnabled;}
    public synchronized Generation current() {
        String payload, accounts,aliases,version;
        var keys=agentAccountEnabled?List.of(VERSION_KEY,KEY,ALIASES_KEY,ACCOUNTS_KEY):List.of(VERSION_KEY,KEY,ALIASES_KEY);
        Decoded previous=decoded.get();
        try {
            version=SupportSnapshotRedis.version(redis,keys);
            if(previous!=null && previous.revision().matches(version))return previous.generation();
            var values=redis.opsForValue().multiGet(keys.subList(1,keys.size()));
            if(values==null)throw unavailable();
            payload=values.get(0);aliases=values.get(1);accounts=agentAccountEnabled?values.get(2):null;
            if(version!=null && !version.equals(SupportSnapshotRedis.version(redis,keys)))version=null;
        }catch(DataAccessException ex){throw unavailable();}
        if(payload==null)throw new BizException(503,"SUPPORT_LEADERBOARD_CACHE_NOT_READY");
        if(previous!=null && payload.equals(previous.payload()) && Objects.equals(previous.accounts(),accounts)
                && Objects.equals(previous.aliases(),aliases)) {
            if(version!=null)decoded.set(new Decoded(new SupportSnapshotRedis.Revision(version),null,null,null,previous.generation()));
            return previous.generation();
        }
        try {
            Generation generation=json.readValue(payload,Generation.class);
            for(var entry:generation.entries().entrySet()) {
                Snapshot s=entry.getValue().publication().snapshot();
                if((!entry.getKey().equals(SupportLeaderboardPublicationService.streamKey(s.context()))
                        && !entry.getKey().equals(SupportLeaderboardPublicationService.currentStreamKey(s.context())))
                    || !SupportLeaderboardPolicy.DEFINITION.equals(s.context().definitionVersion())
                    || !SupportLeaderboard.validCachedSnapshot(s))throw new IllegalArgumentException("Invalid cached publication");
            }
            // Verify the original snapshot/version above, then index its current currency
            // without rewriting the immutable snapshot. Preserve the newest verified stream.
            Map<String,Entry> current=new HashMap<>();
            generation.entries().values().forEach(entry->current.merge(
                SupportLeaderboardPublicationService.currentStreamKey(entry.publication().snapshot().context()),entry,
                (a,b)->Comparator.comparing((Entry e)->e.publication().snapshot().context().evaluatedAt())
                    .thenComparing(e->e.publication().publishedAt()).thenComparingLong(e->e.publication().publicationId())
                    .compare(a,b)>=0?a:b));
            // Keep the original legacy generation readable by a rolled-back backend.
            generation=new Generation(current,accounts==null?Map.of():json.readValue(accounts,new TypeReference<>(){}),
                    aliases==null?Map.of():json.readValue(aliases,new TypeReference<>(){}));
            decoded.set(new Decoded(new SupportSnapshotRedis.Revision(version),version==null?payload:null,
                    version==null?accounts:null,version==null?aliases:null,generation));return generation;
        }catch(java.io.IOException | IllegalArgumentException | NullPointerException ex){throw new BizException(503,"SUPPORT_LEADERBOARD_CACHE_INVALID");}
    }
    public String tryLock() {
        String token=UUID.randomUUID().toString();
        try{return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK,token,LEASE))?token:null;}
        catch(DataAccessException ex){throw unavailable();}
    }
    public void renew(String token) {
        try {
            if(!Long.valueOf(1).equals(redis.execute(SupportAnalyticsRedisStore.RENEW,List.of(LOCK),token,Long.toString(LEASE.toMillis()))))
                throw new BizException(503,"SUPPORT_LEADERBOARD_CACHE_LEASE_LOST");
        }catch(DataAccessException ex){throw unavailable();}
    }
    public boolean publish(String token,Generation generation) {
        return publish(token,generation,()->{});
    }
    public boolean publish(String token,Generation generation,Runnable beforeWrite) {
        try {
            String payload=json.writeValueAsString(generation);
            String accounts=agentAccountEnabled?json.writeValueAsString(generation.sampleAccounts()):null;
            String aliases=json.writeValueAsString(generation.sampleAliases());
            beforeWrite.run();
            boolean published=Long.valueOf(1).equals(accounts==null
                    ? redis.execute(PUBLISH,List.of(LOCK,KEY,VERSION_KEY,ALIASES_KEY),token,payload,aliases)
                    : redis.execute(PUBLISH,List.of(LOCK,KEY,VERSION_KEY,ALIASES_KEY,ACCOUNTS_KEY),token,payload,aliases,accounts));
            if(published)decoded.set(new Decoded(new SupportSnapshotRedis.Revision(null),payload,accounts,aliases,generation));return published;
        }catch(java.io.IOException ex){throw new IllegalArgumentException("Invalid cache generation",ex);}
        catch(DataAccessException ex){throw unavailable();}
    }
    public void release(String token) {
        try{redis.execute(SupportAnalyticsRedisStore.RELEASE,List.of(LOCK),token);}
        catch(DataAccessException ex){throw unavailable();}
    }
    private static BizException unavailable(){return new BizException(503,"SUPPORT_LEADERBOARD_CACHE_UNAVAILABLE");}
}
