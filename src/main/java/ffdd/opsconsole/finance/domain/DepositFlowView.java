package ffdd.opsconsole.finance.domain;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.AutomapConstructor;

public record DepositFlowView(
        Long id,
        Long userId,
        String depositNo,
        String channel,
        String asset,
        BigDecimal amount,
        BigDecimal providerReceived,
        String proof,
        String status,
        String statusLabel,
        LocalDateTime createdAt,
        LocalDateTime confirmedAt,
        LocalDateTime creditedAt,
        @JsonUnwrapped D1CustomerIdentity d1Identity) {

    @AutomapConstructor
    public DepositFlowView(Long id, Long userId, String depositNo, String channel, String asset,
                           BigDecimal amount, BigDecimal providerReceived, String proof, String status,
                           String statusLabel, LocalDateTime createdAt, LocalDateTime confirmedAt,
                           LocalDateTime creditedAt) {
        this(id, userId, depositNo, channel, asset, amount, providerReceived, proof, status,
                statusLabel, createdAt, confirmedAt, creditedAt, null);
    }

    public DepositFlowView withD1Identity(D1CustomerIdentity identity) {
        return new DepositFlowView(id, userId, depositNo, channel, asset, amount, providerReceived,
                proof, status, statusLabel, createdAt, confirmedAt, creditedAt, identity);
    }
}
