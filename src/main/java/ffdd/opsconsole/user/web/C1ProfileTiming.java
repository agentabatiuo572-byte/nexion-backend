package ffdd.opsconsole.user.web;

import ffdd.opsconsole.common.api.OpsAdminApi;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

/** Single-request C1 timings. No request parameters, identity, or response data. */
@Configuration(proxyBeanMethods = false)
@Profile({"dev", "test"})
@Slf4j
class C1ProfileTiming {
    static final String ATTRIBUTE = "c1ProfileTiming";
    private static final String PATH = OpsAdminApi.ADMIN_PREFIX + "/users/team-stats/profiles";
    private static final String PROFILES = OpsAdminApi.ADMIN_PREFIX + "/users/profiles/";

    static final class Marks {
        final long start = System.nanoTime();
        long securityStart;
        long secured;
        long entered;
        long returned;
    }

    private static FilterRegistrationBean<Filter> register(int order, Filter filter) {
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns(PATH, PROFILES + "*");
        registration.setOrder(order);
        return registration;
    }

    @Bean
    FilterRegistrationBean<Filter> c1RequestTime() {
        // Start before GeoBlock (+30) and the global rate limit (+40).
        return register(Ordered.HIGHEST_PRECEDENCE + 29, (request, response, chain) -> {
            String path = ((HttpServletRequest) request).getServletPath();
            boolean detail = path.endsWith("/360/team-stats");
            if (!detail && !PATH.equals(path)) {
                chain.doFilter(request, response);
                return;
            }
            var t = new Marks();
            request.setAttribute(ATTRIBUTE, t);
            chain.doFilter(request, response);
            if (t.securityStart != 0 && t.secured != 0 && t.returned != 0) {
                long end = System.nanoTime();
                log.info("{} preUs={} securityUs={} dispatchUs={} controllerUs={} responseUs={} totalUs={}",
                        detail ? "c1_detail" : "c1_request",
                        (t.securityStart - t.start) / 1000, (t.secured - t.securityStart) / 1000,
                        (t.entered - t.secured) / 1000, (t.returned - t.entered) / 1000,
                        (end - t.returned) / 1000, (end - t.start) / 1000);
            }
        });
    }

    @Bean
    FilterRegistrationBean<Filter> c1BeforeSecurity(SecurityProperties security) {
        return register(security.getFilter().getOrder() - 1, (request, response, chain) -> {
            if (request.getAttribute(ATTRIBUTE) instanceof Marks t) t.securityStart = System.nanoTime();
            chain.doFilter(request, response);
        });
    }

    @Bean
    FilterRegistrationBean<Filter> c1AfterSecurity(SecurityProperties security) {
        return register(security.getFilter().getOrder() + 1, (request, response, chain) -> {
            if (request.getAttribute(ATTRIBUTE) instanceof Marks t) t.secured = System.nanoTime();
            chain.doFilter(request, response);
        });
    }
}
