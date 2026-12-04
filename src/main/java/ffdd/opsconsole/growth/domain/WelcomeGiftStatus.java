package ffdd.opsconsole.growth.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

public record WelcomeGiftStatus(Status status, BigDecimal usdtAmount, BigDecimal nexAmount,
                                boolean freezeUntilFirstOrder, OffsetDateTime expectedAt, OffsetDateTime settledAt) {
    public enum Status { CREDITED, HELD, WAITING, NONE }
}
