package ffdd.opsconsole.shared.config;

import ffdd.opsconsole.common.api.OpsAdminApi;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile({"dev", "test"})
class ConversationStreamProxyConfig {
    @Bean
    FilterRegistrationBean<Filter> conversationStreamProxy() {
        var registration = new FilterRegistrationBean<Filter>();
        registration.addUrlPatterns(OpsAdminApi.ADMIN_PREFIX + "/content/conversations/stream");
        registration.setAsyncSupported(true);
        registration.setFilter((request, response, chain) -> {
            // The API gateway precedes the PC proxy, so it needs its own streaming hint.
            ((HttpServletResponse) response).setHeader("X-Accel-Buffering", "no");
            chain.doFilter(request, response);
        });
        return registration;
    }
}
