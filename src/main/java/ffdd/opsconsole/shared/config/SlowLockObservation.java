package ffdd.opsconsole.shared.config;

import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/** Statement time and remaining transaction time are observations, not proof of a lock wait. */
@Component
@Slf4j
@Intercepts({
        @Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class}),
        @Signature(type = StatementHandler.class, method = "update", args = {Statement.class})
})
public class SlowLockObservation implements Interceptor {
    private static final long THRESHOLD = TimeUnit.SECONDS.toNanos(2);
    private static final Pattern TARGET = Pattern.compile(
            "(?i)\\b(?:FROM|UPDATE|INTO|JOIN)\\s+`?(nx_user|nx_admin|nx_business_notification_control)\\b");
    private static final Pattern LOCK = Pattern.compile("(?i)\\bFOR\\s+(UPDATE|SHARE)\\b");

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        String sql = ((StatementHandler) invocation.getTarget()).getBoundSql().getSql();
        boolean write = invocation.getMethod().getName().equals("update");
        if (!write && !sql.contains("FOR") && !sql.contains("for")) return invocation.proceed();
        var lock = LOCK.matcher(sql);
        if (!write && !lock.find()) return invocation.proceed();

        long start = System.nanoTime();
        boolean completed = false;
        try {
            Object result = invocation.proceed();
            completed = true;
            return result;
        } finally {
            long end = System.nanoTime();
            boolean slow = end - start > THRESHOLD;
            boolean transactional = completed && TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.isActualTransactionActive();
            if (slow || transactional) {
                var target = TARGET.matcher(sql);
                if (target.find()) {
                    String table = target.group(1);
                    String action = write ? "WRITE" : "FOR_" + lock.group(1);
                    if (slow) log.warn("slow_lock_statement table={} action={} route={} elapsedMs={} completed={}",
                            table, action, route(table), TimeUnit.NANOSECONDS.toMillis(end - start), completed);
                    if (transactional && TransactionSynchronizationManager.getSynchronizations().stream()
                            .noneMatch(sync -> sync instanceof LockStart first && first.table().equals(table))) {
                        TransactionSynchronizationManager.registerSynchronization(new LockStart(table, action, route(table), end));
                    }
                }
            }
        }
    }

    private static String route(String table) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context)) {
            if (!"nx_business_notification_control".equalsIgnoreCase(table)) return "background";
            return StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::getClassName)
                    .filter(name -> name.endsWith(".BusinessNotificationService") || name.endsWith(".ProductionSupportPushScheduler"))
                    .findFirst().map(name -> name.endsWith(".BusinessNotificationService")
                            ? "notification-scan" : "support-push").orElse("background"));
        }
        var request = context.getRequest();
        Object template = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return template == null ? "before-routing" : request.getMethod() + " " + template;
    }

    private record LockStart(String table, String action, String route, long at) implements TransactionSynchronization {
        @Override
        public void afterCompletion(int status) {
            long remaining = System.nanoTime() - at;
            if (remaining > THRESHOLD) log.warn(
                    "long_transaction_after_lock_statement table={} action={} route={} elapsedMs={} completion={}",
                    table, action, route, TimeUnit.NANOSECONDS.toMillis(remaining), status);
        }
    }
}
