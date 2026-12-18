package ffdd.opsconsole.finance.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import java.math.BigDecimal;
import java.util.List;

public record WithdrawalReviewView(
        @JsonUnwrapped WithdrawalOrderView order,
        BigDecimal strongReviewThresholdUsdt,
        Boolean addressVerificationRequired,
        boolean fundsReturned,
        int payoutAttemptNo,
        @JsonInclude(JsonInclude.Include.ALWAYS) List<String> allowedActions,
        @JsonInclude(JsonInclude.Include.ALWAYS) String actionBlockedReason,
        @JsonInclude(JsonInclude.Include.ALWAYS) String retryPayoutBlockedReason,
        @JsonInclude(JsonInclude.Include.ALWAYS) D2LateConflict lateConflict,
        @JsonInclude(JsonInclude.Include.ALWAYS) String supportAdvisorName,
        @JsonInclude(JsonInclude.Include.ALWAYS) String supportAdvisorAccount,
        @JsonInclude(JsonInclude.Include.ALWAYS) String supportAdvisorAlias,
        String bankCode,
        @JsonInclude(JsonInclude.Include.ALWAYS) String bankName) {

    public WithdrawalReviewView(WithdrawalOrderView order, BigDecimal strongReviewThresholdUsdt,
                                Boolean addressVerificationRequired, boolean fundsReturned,
                                int payoutAttemptNo, List<String> allowedActions, String actionBlockedReason,
                                String retryPayoutBlockedReason) {
        this(order, strongReviewThresholdUsdt, addressVerificationRequired, fundsReturned, payoutAttemptNo,
                allowedActions, actionBlockedReason, retryPayoutBlockedReason, null, null, null, null, null, null);
    }

    public WithdrawalReviewView withLateConflict(D2LateConflict conflict) {
        return new WithdrawalReviewView(order, strongReviewThresholdUsdt, addressVerificationRequired, fundsReturned,
                payoutAttemptNo, allowedActions, actionBlockedReason, retryPayoutBlockedReason, conflict,
                supportAdvisorName, supportAdvisorAccount, supportAdvisorAlias, bankCode, bankName);
    }

    public WithdrawalReviewView withAdvisor(String name, String account, String alias) {
        return new WithdrawalReviewView(order, strongReviewThresholdUsdt, addressVerificationRequired, fundsReturned, payoutAttemptNo,
                allowedActions, actionBlockedReason, retryPayoutBlockedReason, lateConflict, name, account, alias, bankCode, bankName);
    }

    public WithdrawalReviewView withBank(String code, String name) {
        return new WithdrawalReviewView(order, strongReviewThresholdUsdt, addressVerificationRequired, fundsReturned,
                payoutAttemptNo, allowedActions, actionBlockedReason, retryPayoutBlockedReason, lateConflict,
                supportAdvisorName, supportAdvisorAccount, supportAdvisorAlias, code, name);
    }

    @JsonProperty
    public boolean frozenByAccount() {
        return order.accountFreezeTakeover();
    }

    @JsonProperty
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public String frozenSource() {
        if (!frozenByAccount()) return null;
        if (order.accountFreezeSource() == null) return "UNKNOWN";
        return switch (order.accountFreezeSource()) {
            case "C2_DIRECT" -> "C2";
            case "K1_MULTI_ACCOUNT_CLUSTER" -> "K1_CLUSTER";
            case "CREGIS_DEPOSIT_INCIDENT" -> "DEPOSIT_INCIDENT";
            default -> "UNKNOWN";
        };
    }

    @JsonProperty
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public String depositIncidentKind() {
        if (!frozenByAccount() || !"CREGIS_DEPOSIT_INCIDENT".equals(order.accountFreezeSource())) return null;
        String reason = order.accountFreezeReason();
        return "REORG_INVESTIGATING".equals(reason) || "PROVIDER_CONFLICT_HOLD".equals(reason) ? reason : null;
    }
}
