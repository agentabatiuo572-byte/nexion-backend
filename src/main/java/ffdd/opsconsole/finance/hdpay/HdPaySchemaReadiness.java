package ffdd.opsconsole.finance.hdpay;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Fails provider-mode startup before traffic if the expand migration is incomplete. */
@Component
public class HdPaySchemaReadiness {
    private final HdPayProperties properties;
    private final HdPayOrderMapper mapper;
    private AllPayPayInGateway allPay;

    @Autowired
    void useAllPay(AllPayPayInGateway allPay) {
        this.allPay = allPay;
    }

    public HdPaySchemaReadiness(HdPayProperties properties, HdPayOrderMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    @PostConstruct
    void verify() {
        boolean allPaySelected = allPay != null && allPay.selected();
        if (!properties.providerMode() && !allPaySelected) return;
        if (allPaySelected && !allPay.ready()) {
            throw new IllegalStateException("ALLPAY_CONFIGURATION_INCOMPLETE");
        }
        if (properties.providerMode() && !properties.ready()) {
            throw new IllegalStateException("HDPAY_CONFIGURATION_INCOMPLETE");
        }
        if (mapper.countRequiredSchemaTables() != 3
                || mapper.countRequiredSchemaColumns() != 15
                || mapper.countRequiredUniqueIndexes() != 6
                || mapper.countSettlementTargetCheck() != 1
                || mapper.countCallbackRecoveryIndex() != 1
                || mapper.countNullableIntentBankAccountColumn() != 1
                || mapper.countIntentPaymentRailColumn() != 1) {
            throw new IllegalStateException("HDPAY_SCHEMA_NOT_READY");
        }
    }
}
