package ffdd.opsconsole;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import ffdd.opsconsole.content.realtime.ConversationSocketHandler;
import ffdd.opsconsole.platform.application.BusinessCalendarService;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment;
import ffdd.opsconsole.user.application.TeamStatistics;
import ffdd.opsconsole.user.infrastructure.UserWeeklyRegionMapper;
import java.time.Duration;
import java.util.TimeZone;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("ffdd.opsconsole.**.mapper")
@MapperScan(basePackages = "ffdd.opsconsole.finance.hdpay", markerInterface = BaseMapper.class)
@MapperScan(basePackageClasses = UserWeeklyRegionMapper.class, annotationClass = Mapper.class)
public class NexionOpsConsoleApplication {
    @Configuration(proxyBeanMethods = false)
    @TestHttpOnlyDeployment.PrimaryOnly
    @EnableScheduling
    static class PrimaryScheduling {}

    // Only per-JVM connection maintenance and local read caches belong on the temporary listener.
    @Bean
    @ConditionalOnProperty(name = TestHttpOnlyDeployment.FLAG, havingValue = "true")
    ApplicationRunner httpOnlyLocalTasks(@Qualifier("taskScheduler") TaskScheduler scheduler,
            ConversationSocketHandler sockets, BusinessCalendarService calendar, TeamStatistics statistics,
            Environment environment) {
        return args -> {
            scheduler.scheduleWithFixedDelay(sockets::heartbeat, Duration.ofSeconds(10));
            scheduler.scheduleAtFixedRate(statistics::refresh, Duration.ofMinutes(1));
            Duration delay = Duration.ofMillis(environment.getProperty("nexion.business-calendar.refresh-ms", Long.class, 60_000L));
            scheduler.scheduleWithFixedDelay(calendar::refresh, scheduler.getClock().instant().plus(delay), delay);
        };
    }

    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone(StorageTime.ZONE));
        System.out.println("Nexion JVM default time zone: " + TimeZone.getDefault().getID());
        var application = new SpringApplication(NexionOpsConsoleApplication.class);
        application.addInitializers(context -> TestHttpOnlyDeployment.httpOnly(context.getEnvironment()));
        var environment = application.run(args).getEnvironment();
        String role = TestHttpOnlyDeployment.httpOnly(environment) ? "TEST_HTTP_ONLY" : "PRIMARY";
        System.out.println("UVEL_BACKEND_READY role=" + role + " port=" + environment.getProperty("local.server.port"));
    }
}
