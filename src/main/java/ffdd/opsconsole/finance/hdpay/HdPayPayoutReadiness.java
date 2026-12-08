package ffdd.opsconsole.finance.hdpay;

import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.finance.mapper.BankWithdrawalMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component @RequiredArgsConstructor
public class HdPayPayoutReadiness {
    private final HdPayProperties transport;
    private final HdPayPayoutProperties properties;
    private final BankWithdrawalMapper mapper;
    private final FinanceSensitiveDataCipher cipher;
    private final Environment environment;
    private final AllPayPayoutGateway allPay;

    public String source() {
        return allPay.selected() ? AllPayPayoutGateway.SOURCE : "hdpay";
    }

    public boolean userSelectedBank() {
        return userSelectedBank(source());
    }

    public boolean userSelectedBank(String provider) {
        return AllPayPayoutGateway.SOURCE.equals(provider)
                && environment.getProperty("nexion.finance.allpay-payout.user-bank-selection-enabled", Boolean.class, false);
    }

    public boolean ready() {
        try {
            return read();
        } catch (RuntimeException unavailable) { return false; }
    }

    public boolean read() {
        if (!FundsSandboxProfileGuard.isStrictProductionProfile(environment.getActiveProfiles())
                || mapper.schemaTables() != 4 || mapper.clientIpColumn() != 1 || mapper.providerColumn() != 1
                || !(allPay.selected() ? allPay.ready() : properties.ready(transport))) return false;
        cipher.validateConfiguration();
        return true;
    }
}
