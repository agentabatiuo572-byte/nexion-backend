package ffdd.opsconsole.shared.config;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** The temporary TEST listener can serve requests while the primary drains its workers. */
public final class TestHttpOnlyDeployment {
    public static final String FLAG = "nexion.deployment.test-http-only";

    private TestHttpOnlyDeployment() {}

    public static boolean httpOnly(Environment environment) {
        String flag = environment.getProperty(FLAG, "false");
        if ("false".equalsIgnoreCase(flag)) {
            if ("/run/uvel-api-green".equals(System.getenv("RUNTIME_DIRECTORY"))) {
                throw new IllegalStateException("MISSING_TEST_HTTP_ONLY_FLAG");
            }
            return false;
        }
        String[] profiles = environment.getActiveProfiles();
        if (!"true".equalsIgnoreCase(flag) || profiles.length != 1 || !"dev".equals(profiles[0])
                || !"127.0.0.1".equals(environment.getProperty("server.address"))
                || !"8111".equals(environment.getProperty("server.port"))
                || !"false".equalsIgnoreCase(environment.getProperty("nexion.compute-v2.enabled"))) {
            throw new IllegalStateException("TEST_HTTP_ONLY_REQUIRES_DEV_LOOPBACK_8111_COMPUTE_V2_DISABLED");
        }
        return true;
    }

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Conditional(Primary.class)
    public @interface PrimaryOnly {}

    public static final class Primary implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !httpOnly(context.getEnvironment());
        }
    }
}
