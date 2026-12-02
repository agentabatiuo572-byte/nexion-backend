package ffdd.opsconsole.finance.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ffdd.opsconsole.finance.domain.WithdrawalOrderView;
import java.math.BigDecimal;

public record WithdrawalReviewView(
        @JsonUnwrapped WithdrawalOrderView order,
        BigDecimal strongReviewThresholdUsdt,
        Boolean addressVerificationRequired,
        @JsonInclude(JsonInclude.Include.ALWAYS) String supportAdvisorName,
        @JsonInclude(JsonInclude.Include.ALWAYS) String supportAdvisorAccount) {

    public WithdrawalReviewView(WithdrawalOrderView order, BigDecimal strongReviewThresholdUsdt,
                                Boolean addressVerificationRequired) {
        this(order, strongReviewThresholdUsdt, addressVerificationRequired, null, null);
    }

    public WithdrawalReviewView withAdvisor(String name, String account) {
        return new WithdrawalReviewView(order, strongReviewThresholdUsdt, addressVerificationRequired, name, account);
    }
}
