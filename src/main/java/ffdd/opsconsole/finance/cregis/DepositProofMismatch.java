package ffdd.opsconsole.finance.cregis;

import java.math.BigDecimal;

/** Keep the proof error code used by existing callers. Only controlled, masked facts go into an alert. */
final class DepositProofMismatch extends IllegalStateException {
    private final String detail;

    DepositProofMismatch(String code, String detail) {
        super(code);
        this.detail = detail;
    }

    String detail() { return detail; }

    static String masked(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9]{26,66}")) return "缺失或格式无效";
        return value.substring(0, 6) + "…" + value.substring(value.length() - 6);
    }

    static String amount(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** A receipt may contain unrelated transfers. Never attribute an arbitrary one to this deposit. */
    static final class Transfers {
        private int total;
        private int toRecipient;
        private String lastAddress;
        private BigDecimal lastAmount;

        void observe(String address, boolean sameRecipient) {
            total++;
            lastAddress = address;
            if (sameRecipient) toRecipient++;
        }

        void wrongAmount(BigDecimal amount) {
            lastAmount = amount;
        }

        String missing(String address, BigDecimal expected) {
            if (total == 0) return "转账记录缺失，链上回执中没有该代币的转账记录。";
            if (toRecipient == 0) return "收款地址不一致。收款服务记录为 " + masked(address)
                    + (total == 1 ? "，链上记录为 " + masked(lastAddress) : "，链上 " + total + " 条转账均未转入该地址") + "。";
            return "充值金额不一致。收款服务记录为 " + amount(expected)
                    + (toRecipient == 1 ? "，链上记录为 " + amount(lastAmount)
                    : "，链上转入该地址的 " + toRecipient + " 条记录均无此金额") + "。";
        }
    }
}
