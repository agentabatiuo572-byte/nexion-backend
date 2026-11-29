package ffdd.opsconsole.content.businessnotification;

import ffdd.opsconsole.content.businessnotification.mapper.BusinessNotificationMapper;
import ffdd.opsconsole.content.push.NativePushDispatcher;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("prod")
@ConditionalOnProperty(name = "native-push.support-android.enabled", havingValue = "true")
public class ProductionSupportPushScheduler {
    private final BusinessNotificationMapper mapper;
    private final NativePushDispatcher dispatcher;
    private final LocalDateTime sinceUtc;
    private final TransactionTemplate transaction;
    private final Environment env;

    public ProductionSupportPushScheduler(BusinessNotificationMapper mapper, NativePushDispatcher dispatcher,
            PlatformTransactionManager transactions, Environment env,
            @Value("${native-push.support-android.since}") String since) {
        this.mapper = mapper;
        this.dispatcher = dispatcher;
        this.env = env;
        this.sinceUtc = LocalDateTime.ofInstant(Instant.parse(since), ZoneOffset.UTC);
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(fixedDelayString = "${native-push.dispatch-delay-ms:15000}")
    public void tick() {
        if (!UserAuthEnvironment.hasSingleActiveProfile(env, "prod")) return;
        transaction.executeWithoutResult(status -> {
            if (mapper.lockControl() == null) throw new IllegalStateException("BUSINESS_NOTIFICATION_MIGRATION_REQUIRED");
            var text = BusinessNotificationService.text("support");
            for (var fact : mapper.newProductionSupportReplies(sinceUtc)) {
                String bizNo = BusinessNotificationService.bizNo(fact.factKey());
                if (mapper.receipt(fact.factKey(), bizNo, fact.userId()) != 0) {
                    mapper.notify(fact, bizNo, text.zh(), text.en(), text.vi());
                    mapper.markProductionSupportNativeOnly(bizNo, fact.userId());
                }
            }
        });
        dispatcher.tickProductionAndroidSupport(sinceUtc);
    }
}
