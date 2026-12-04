package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.finance.application.HdPayPayoutTransactions;
import ffdd.opsconsole.finance.hdpay.AllPayPayoutGateway;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutCallbackVerifier;
import ffdd.opsconsole.shared.exception.BizException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AllPayPayoutCallbackController {
    private final AllPayPayoutGateway allPay;
    private final HdPayPayoutTransactions transactions;

    @PostMapping(value = AllPayPayoutGateway.CALLBACK_PATH,
            consumes = "application/x-www-form-urlencoded", produces = "text/plain")
    public String accept(@RequestParam MultiValueMap<String, String> form, HttpServletRequest request) {
        if (request.getQueryString() != null || request.getContentLengthLong() > 16_384)
            throw new BizException(400, "ALLPAY_PAYOUT_CALLBACK_INVALID");
        var notice = allPay.verifyCallback(form);
        var order = notice.order().ledgerOrder();
        return transactions.accept(AllPayPayoutGateway.SOURCE, new HdPayPayoutCallbackVerifier.Callback(
                order.merchantOrderId(), order.providerOrderId(), order.status(), order.amount(), notice.hash()));
    }
}
