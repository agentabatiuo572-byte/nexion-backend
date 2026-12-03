package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.finance.hdpay.AllPayPayInGateway;
import ffdd.opsconsole.finance.hdpay.HdPayCallbackSettlementService;
import ffdd.opsconsole.finance.purchase.PurchasePaymentService;
import org.springframework.http.MediaType;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AllPayPayInCallbackController {
    private final AllPayPayInGateway gateway;
    private final HdPayCallbackSettlementService settlement;
    private final PurchasePaymentService purchases;

    public AllPayPayInCallbackController(AllPayPayInGateway gateway, HdPayCallbackSettlementService settlement,
            PurchasePaymentService purchases) {
        this.gateway = gateway;
        this.settlement = settlement;
        this.purchases = purchases;
    }

    @PostMapping(value = AllPayPayInGateway.CALLBACK_PATH,
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.TEXT_PLAIN_VALUE)
    public String callback(@RequestParam MultiValueMap<String, String> form) {
        var payment = gateway.verifyCallback(form);
        return payment.merchantOrderNo().startsWith("PPI-")
                ? purchases.settleAllPay(payment) : settlement.settleAllPay(payment);
    }
}
