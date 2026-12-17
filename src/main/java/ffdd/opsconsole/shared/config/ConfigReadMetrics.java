package ffdd.opsconsole.shared.config;

import ffdd.opsconsole.common.api.OpsAdminApi;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.Connection;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

/** Count synchronous MyBatis statements, including authentication, without recording SQL or arguments. */
@Configuration(proxyBeanMethods = false)
@Profile({"dev", "test"})
@Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
@Slf4j
class ConfigReadMetrics implements Interceptor {
    private final ThreadLocal<Counts> active = new ThreadLocal<>();

    private static final class Counts {
        int total;
        int config;
    }

    @Bean
    FilterRegistrationBean<Filter> configReadTiming() {
        String root = OpsAdminApi.ADMIN_PREFIX;
        var registration = new FilterRegistrationBean<Filter>();
        registration.addUrlPatterns(root + "/emergency/kill-switches", root + "/emergency/kill-switches/alerts",
                root + "/teams/overview", root + "/commissions",
                root + "/teams/ranks", root + "/teams/rates", root + "/teams/binary",
                root + "/teams/leadership-pool", root + "/teams/commissions", root + "/growth/phases",
                root + "/platform/accounts/overview", root + "/content/i18n-learning/overview");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 29);
        registration.setFilter((request, response, chain) -> {
            var http = (HttpServletRequest) request;
            if (!"GET".equals(http.getMethod())) {
                chain.doFilter(request, response);
                return;
            }
            var counts = new Counts();
            long start = System.nanoTime();
            active.set(counts);
            try {
                chain.doFilter(request, response);
            } finally {
                active.remove();
                log.info("config_read path={} status={} statements={} config={} elapsedUs={}",
                        http.getServletPath(), ((HttpServletResponse) response).getStatus(),
                        counts.total, counts.config, (System.nanoTime() - start) / 1000);
            }
        });
        return registration;
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        var counts = active.get();
        if (counts != null) {
            counts.total++;
            String sql = ((StatementHandler) invocation.getTarget()).getBoundSql().getSql();
            if (sql.contains("nx_config_item") || sql.contains("nx_emergency_control_setting")
                    || sql.contains("nx_i18n_message")) counts.config++;
        }
        return invocation.proceed();
    }
}
