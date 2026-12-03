package ffdd.opsconsole.finance.dto;

public record BankChannelOperatorUpdateRequest(
        Boolean enabled,
        Boolean expectedValue,
        Long expectedVersion,
        String reason) {
}
