package ffdd.opsconsole.shared.config;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Temporary listeners serve HTTP while the primary drains its workers. */
public final class TestHttpOnlyDeployment {
    public static final String FLAG = "nexion.deployment.test-http-only";
    public static final String PROD_FLAG = "nexion.deployment.prod-http-only";
    private static final String PROD_DIRECTORY = "/run/nexgrid-prod-green";

    private TestHttpOnlyDeployment() {}

    public static void validateLaunch(Environment environment, String[] args) {
        boolean requested = Arrays.asList(args).contains("--" + PROD_FLAG + "=true");
        if (requested != "PROD_HTTP_ONLY".equals(role(environment))) {
            throw new IllegalStateException("PROD_HTTP_ONLY_COMMAND_LINE_MISMATCH");
        }
    }

    public static String role(Environment environment) {
        String flag = environment.getProperty(FLAG, "false");
        String prod = environment.getProperty(PROD_FLAG, "false");
        String directory = System.getenv("RUNTIME_DIRECTORY");
        if (!"false".equalsIgnoreCase(prod) || PROD_DIRECTORY.equals(directory)) {
            String[] profiles = environment.getActiveProfiles();
            if (!"true".equalsIgnoreCase(prod) || !"false".equalsIgnoreCase(flag)
                    || !PROD_DIRECTORY.equals(directory) || profiles.length != 1 || !"prod".equals(profiles[0])
                    || !"false".equalsIgnoreCase(environment.getProperty("nexion.deployment.public-test"))
                    || !"127.0.0.1".equals(environment.getProperty("server.address"))
                    || !"8111".equals(environment.getProperty("server.port"))
                    || environment.getProperty("nexion.compute-v2.enabled", Boolean.class, false)
                    || environment.getProperty("nexion.compute-task.test-cloud.enabled", Boolean.class, false)
                    || environment.getProperty("nexion.compute-task.test-worker.enabled", Boolean.class, false)
                    || environment.getProperty("nexion.compute-task.test-worker.continuous.enabled", Boolean.class, false)) {
                throw new IllegalStateException("INVALID_PROD_HTTP_ONLY_DEPLOYMENT");
            }
            return "PROD_HTTP_ONLY";
        }
        if ("false".equalsIgnoreCase(flag)) {
            if ("/run/uvel-api-green".equals(directory)) {
                throw new IllegalStateException("MISSING_TEST_HTTP_ONLY_FLAG");
            }
            return "PRIMARY";
        }
        String[] profiles = environment.getActiveProfiles();
        if (!"true".equalsIgnoreCase(flag) || profiles.length != 1 || !"dev".equals(profiles[0])
                || !"127.0.0.1".equals(environment.getProperty("server.address"))
                || !"8111".equals(environment.getProperty("server.port"))
                || !"false".equalsIgnoreCase(environment.getProperty("nexion.compute-v2.enabled"))) {
            throw new IllegalStateException("TEST_HTTP_ONLY_REQUIRES_DEV_LOOPBACK_8111_COMPUTE_V2_DISABLED");
        }
        return "TEST_HTTP_ONLY";
    }

    public static boolean httpOnly(Environment environment) {
        return !"PRIMARY".equals(role(environment));
    }

    // Mixed HTTP services still need their beans. Suppress only their startup writes.
    @Target(ElementType.FIELD)
    @Retention(RetentionPolicy.RUNTIME)
    @Value("#{T(ffdd.opsconsole.shared.config.TestHttpOnlyDeployment).httpOnly(environment)}")
    public @interface HttpOnly {}

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Conditional(Primary.class)
    public @interface PrimaryOnly {}

    public static final class Listener implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return httpOnly(context.getEnvironment());
        }
    }

    public static final class Primary implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !httpOnly(context.getEnvironment());
        }
    }
}
