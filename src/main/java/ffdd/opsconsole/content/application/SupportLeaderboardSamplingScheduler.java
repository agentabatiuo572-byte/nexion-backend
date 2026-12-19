package ffdd.opsconsole.content.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SupportLeaderboardSamplingScheduler {
    private static final Logger log=LoggerFactory.getLogger(SupportLeaderboardSamplingScheduler.class);
    @org.springframework.beans.factory.annotation.Value("${nexion.support.background-sampling.enabled:true}")
    private boolean backgroundSamplingEnabled=true;
    private final SupportLeaderboardSamplingService sampling;
    public SupportLeaderboardSamplingScheduler(SupportLeaderboardSamplingService sampling){this.sampling=sampling;}
    // Both scheduled readers replay full wallet evidence; keep only one proof graph active at a time.
    @Scheduled(initialDelay=0,fixedDelay=30_000,scheduler="supportAnalyticsFactTaskScheduler")
    public void poll(){
        if(!backgroundSamplingEnabled)return;
        long started=System.nanoTime();
        var result=sampling.sample();
        if(!"PROFILE_BLOCKED".equals(result.status()) && (!"IDLE".equals(result.status()) || result.deferred()>0))
            log.info("Leaderboard sampling status={} planned={} scanned={} due={} committed={} superseded={} failed={} deferred={} retired={} durationMs={}",
                result.status(),result.planned(),result.scanned(),result.due(),result.committed(),result.superseded(),result.failed(),result.deferred(),result.retired(),
                (System.nanoTime()-started)/1_000_000);
    }
}
