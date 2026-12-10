package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.dto.WithdrawalBatchReviewRequest;
import ffdd.opsconsole.finance.dto.WithdrawalReviewRequest;
import java.util.Locale;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

@Component("d2WithdrawalAuthorization")
public class D2WithdrawalAuthorization {

    public boolean canReview(Authentication authentication, WithdrawalReviewRequest request) {
        return request != null && has(authentication, permission(request.action()))
                && (!"REFUND_CLOSE".equals(normalize(request.action()))
                    || !OpsFinanceService.RETIRED_HDPAY_REFUND.equals(request.reasonCode() == null ? null : request.reasonCode().trim())
                    || has(authentication, "finance_d2_withdrawal_refund"));
    }

    public boolean canBatch(Authentication authentication, WithdrawalBatchReviewRequest request) {
        return request != null
                && !java.util.Set.of("CLOSE", "REFUND_CLOSE", "RETRY_PAYOUT").contains(normalize(request.action()))
                && has(authentication, "finance_d2_withdrawal_batch")
                && has(authentication, permission(request.action()));
    }

    private String permission(String action) {
        return switch (normalize(action)) {
            case "APPROVE" -> "finance_d2_withdrawal_approve";
            case "DELAY" -> "finance_d2_withdrawal_delay";
            case "FREEZE" -> "finance_d2_withdrawal_freeze";
            case "UNFREEZE", "REFUND_CLOSE" -> "finance_d2_withdrawal_unfreeze";
            case "REJECT" -> "finance_d2_withdrawal_reject";
            case "REFUND", "CLOSE", "RETRY_PAYOUT" -> "finance_d2_withdrawal_refund";
            default -> null;
        };
    }

    private String normalize(String action) {
        return action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
    }

    private boolean has(Authentication authentication, String authority) {
        return authority != null && authentication != null
                && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                .anyMatch(granted -> authority.equals(granted.getAuthority()));
    }
}
