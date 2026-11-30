package ffdd.opsconsole.user.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public record UserAccountView(
        Long id,
        String userNo,
        String nickname,
        String phoneMasked,
        String countryCode,
        String status,
        String userLevel,
        String vRank,
        Boolean twoFactorEnabled,
        BigDecimal walletUsdt,
        BigDecimal walletNex,
        Integer riskScore,
        String riskBand,
        Long deviceCount,
        Long activeDeviceCount,
        LocalDateTime registeredAt,
        LocalDateTime lastLoginAt,
        @JsonIgnore String lastLoginIp) {

    @org.apache.ibatis.annotations.AutomapConstructor
    public UserAccountView { }

    public UserAccountView(Long id, String userNo, String nickname, String phoneMasked, String countryCode,
            String status, String userLevel, String vRank, Boolean twoFactorEnabled, BigDecimal walletUsdt,
            BigDecimal walletNex, Integer riskScore, String riskBand, Long deviceCount, Long activeDeviceCount,
            LocalDateTime registeredAt, LocalDateTime lastLoginAt) {
        this(id, userNo, nickname, phoneMasked, countryCode, status, userLevel, vRank, twoFactorEnabled,
                walletUsdt, walletNex, riskScore, riskBand, deviceCount, activeDeviceCount, registeredAt, lastLoginAt, null);
    }

    /** Stable explicit identifier for clients that should not infer a database id from userNo. */
    @JsonProperty("userId")
    public Long userId() {
        return id;
    }
}
