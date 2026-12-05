package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.domain.SupportFundAllocation.Account;
import ffdd.opsconsole.finance.domain.SupportFundAllocation.Action;
import ffdd.opsconsole.finance.domain.SupportFundAllocation.Event;
import ffdd.opsconsole.finance.facade.SupportFundJournalFacade;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Binds the actual wallet change back to the original, fully funded AllPay intent. */
@Service
@RequiredArgsConstructor
public class SupportPurchaseRefundFundSource {
    public static final String BUSINESS_TYPE = "PURCHASE_PAYMENT_REFUND";
    private final SupportFundJournalFacade journal;
    private final ObjectMapper json;

    public SupportFundJournalFacade.Before begin(long owner) {
        return journal.begin(List.of(owner));
    }

    public void record(SupportFundJournalFacade.Before before, String intentNo, long owner, Map<String,Object> receipt) {
        var amount = new BigDecimal((String) receipt.get("amount"));
        var bound = journal.bind(before, new SupportFundJournalFacade.ReceiptInput(
                key(intentNo), BUSINESS_TYPE, "CREDIT", "nx_purchase_payment_intent", intentNo, "PRODUCTION",
                encode(List.of(event(intentNo, owner, amount))), encode(receipt),
                encode(Map.of("walletLedgerId",receipt.get("walletLedgerId")))));
        if (bound.journalLegs() != 1) throw new IllegalStateException("PURCHASE_REFUND_CASH_BINDING_MISMATCH");
    }

    static String key(String intentNo) {
        return "D1-PURCHASE-REFUND:" + intentNo;
    }

    static Event event(String intentNo,long owner,BigDecimal amount) {
        return new Event(key(intentNo),Action.PURCHASE_REFUND_CREDIT,null,new Account(owner,"USDT","available"),null,amount,null);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("PURCHASE_REFUND_CASH_BINDING_INVALID",invalid);
        }
    }
}
