package ffdd.opsconsole.device.domain;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.ibatis.annotations.AutomapConstructor;

public record DeviceOrderView(
        String orderNo,
        String userNo,
        String skuId,
        String skuName,
        String skuSource,
        BigDecimal amount,
        String state,
        String dcLocation,
        String ageText,
        LocalDateTime orderedAt,
        LocalDateTime updatedAt,
        BigDecimal refundAmountUsdt,
        @JsonIgnore Map<String, String> customerIdentity) {

    @AutomapConstructor
    public DeviceOrderView(String orderNo, String userNo, String skuId, String skuName, String skuSource,
                           BigDecimal amount, String state, String dcLocation, String ageText,
                           LocalDateTime orderedAt, LocalDateTime updatedAt, BigDecimal refundAmountUsdt) {
        this(orderNo, userNo, skuId, skuName, skuSource, amount, state, dcLocation, ageText,
                orderedAt, updatedAt, refundAmountUsdt, null);
    }

    public DeviceOrderView(String orderNo, String userNo, String skuId, String skuName, String skuSource,
                           BigDecimal amount, String state, String dcLocation, String ageText,
                           LocalDateTime orderedAt, LocalDateTime updatedAt) {
        this(orderNo, userNo, skuId, skuName, skuSource, amount, state, dcLocation, ageText,
                orderedAt, updatedAt, null);
    }

    public DeviceOrderView withCustomerIdentity(String nickname, String advisorName, String advisorAccount, String advisorAlias) {
        Map<String, String> identity = new LinkedHashMap<>();
        identity.put("nickname", nickname);
        identity.put("supportAdvisorName", advisorName);
        identity.put("supportAdvisorAccount", advisorAccount);
        identity.put("supportAdvisorAlias", advisorAlias);
        return new DeviceOrderView(orderNo, userNo, skuId, skuName, skuSource, amount, state, dcLocation, ageText,
                orderedAt, updatedAt, refundAmountUsdt, identity);
    }

    @JsonAnyGetter
    @JsonInclude(value = JsonInclude.Include.ALWAYS, content = JsonInclude.Include.ALWAYS)
    public Map<String, String> customerFields() {
        return customerIdentity == null ? Map.of() : customerIdentity;
    }
}
