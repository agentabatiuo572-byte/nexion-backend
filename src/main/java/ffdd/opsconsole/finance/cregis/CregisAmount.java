package ffdd.opsconsole.finance.cregis;

import java.math.BigDecimal;

public final class CregisAmount {
    private static final int MAX_TEXT_LENGTH = 80;
    private static final int MAX_INTEGER_DIGITS = 18;
    private static final int MAX_FRACTION_DIGITS = 18;

    public static final BigDecimal MIN_DEPOSIT_USDT = new BigDecimal("0.01");

    private CregisAmount() { }

    public static boolean isDust(BigDecimal amount) {
        return amount.signum() >= 0 && amount.compareTo(MIN_DEPOSIT_USDT) < 0;
    }

    // Only inbound transfers may be zero. Payouts, claims and refunds still require positive amounts.
    static BigDecimal parseDeposit(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_TEXT_LENGTH) return null;
        try {
            BigDecimal parsed = new BigDecimal(value);
            return parsed.signum() == 0 ? BigDecimal.ZERO : normalizePositive(parsed);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    public static int reconciliationScale(CregisNetwork network) {
        return network.sharesEvmAddress() ? 8 : 6;
    }

    static boolean validReconciliationAmount(CregisNetwork network, BigDecimal amount) {
        return amount != null && amount.signum() > 0 && amount.scale() <= reconciliationScale(network)
                && (long) amount.precision() - amount.scale() <= 12;
    }

    static BigDecimal normalizePositive(BigDecimal value) {
        if (value == null || value.compareTo(BigDecimal.ZERO) <= 0) return null;
        BigDecimal normalized = value.stripTrailingZeros();
        long integerDigits = Math.max(1L, (long) normalized.precision() - normalized.scale());
        int fractionDigits = Math.max(0, normalized.scale());
        if (integerDigits > MAX_INTEGER_DIGITS || fractionDigits > MAX_FRACTION_DIGITS) return null;
        return normalized;
    }

    static BigDecimal parsePositive(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_TEXT_LENGTH) return null;
        try {
            return normalizePositive(new BigDecimal(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
