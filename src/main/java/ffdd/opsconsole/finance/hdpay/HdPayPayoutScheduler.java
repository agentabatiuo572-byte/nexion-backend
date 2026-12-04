package ffdd.opsconsole.finance.hdpay;

import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.finance.application.HdPayPayoutTransactions;
import ffdd.opsconsole.finance.mapper.BankWithdrawalMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component @RequiredArgsConstructor @Slf4j
public class HdPayPayoutScheduler {
    private final BankWithdrawalMapper bank;
    private final HdPayProperties transport;
    private final HdPayPayoutGateway gateway;
    private final AllPayPayoutGateway allPay;
    private final HdPayPayoutReadiness readiness;
    private final HdPayPayoutTransactions transactions;
    private final Environment environment;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${nexion.finance.hdpay-payout.poll-ms:30000}")
    public void tick() {
        if (!FundsSandboxProfileGuard.isStrictProductionProfile(environment.getActiveProfiles())
                || bank.schemaTables() != 4 || bank.providerColumn() != 1) return;
        if (transport.connectionReady()) queryDue("hdpay");
        if (allPay.configured()) queryDue(AllPayPayoutGateway.SOURCE);
        if (!readiness.ready()) return;
        String source = readiness.source();
        for (String order : bank.ready(LocalDateTime.now(clock), source)) {
            try {
                var request = transactions.prepare(order);
                if (request == null) continue;
                if (AllPayPayoutGateway.SOURCE.equals(source)) transactions.acknowledgeAllPay(allPay.create(request));
                else gateway.create(request);
            } catch (RuntimeException unavailable) {
                // Once dispatched, recover only by querying the same order and provider.
                log.warn("Bank payout attempt requires readback provider={} order={} code={}", source, order, safeCode(unavailable));
            }
        }
    }

    private void queryDue(String source) {
        for (String order : bank.queryDue(LocalDateTime.now(clock), source)) {
            HdPayPayoutGateway.Order response;
            try {
                response = AllPayPayoutGateway.SOURCE.equals(source)
                        ? allPay.query(order).ledgerOrder() : gateway.query(order);
            }
            catch (RuntimeException unavailable) {
                transactions.defer(order);
                log.warn("Bank payout query deferred provider={} order={} code={}", source, order, safeCode(unavailable));
                continue;
            }
            try { transactions.reconcile(order, source, response); }
            catch (RuntimeException failed) {
                transactions.deferReconciliation(order);
                log.warn("Bank payout reconciliation deferred provider={} order={} code={}", source, order, safeCode(failed));
            }
        }
    }

    private static String safeCode(RuntimeException failure) {
        String message = failure.getMessage();
        return (failure instanceof ffdd.opsconsole.shared.exception.BizException || failure instanceof HdPayGatewayException)
                && message != null && message.matches("[A-Z][A-Z0-9_]{0,127}")
                ? message : failure.getClass().getSimpleName();
    }
}
