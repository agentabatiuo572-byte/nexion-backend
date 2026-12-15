package ffdd.opsconsole.user.domain;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Collections;
import java.util.LinkedHashMap;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** C1 list projection that deliberately excludes the internal numeric database id. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UserProfileListView(
        String userNo,
        String nickname,
        String phoneMasked,
        String countryCode,
        String status,
        String userLevel,
        String vRank,
        Boolean twoFactorEnabled,
        @JsonSerialize(using = ToStringSerializer.class) BigDecimal walletUsdt,
        @JsonSerialize(using = ToStringSerializer.class) BigDecimal walletNex,
        Integer riskScore,
        String riskBand,
        Long deviceCount,
        Long activeDeviceCount,
        LocalDateTime registeredAt,
        LocalDateTime lastLoginAt,
        UserInviterView inviter,
        Map<String, Object> supportAdvisor,
        Map<String, Object> funds,
        @JsonIgnore Map<String, Object> privateFields) {

    @JsonAnyGetter
    public Map<String, Object> authorizedProperties() {
        return privateFields;
    }

    public static boolean canReadFunds(String roleCode) {
        return Set.of("SUPER_ADMIN", "RISK", "AUDITOR", "FINANCE", "FINANCE_LEAD", "SUPPORT")
                .contains(roleCode == null ? "" : roleCode.trim().toUpperCase(Locale.ROOT));
    }

    public static UserProfileListView from(UserAccountView value, String roleCode) {
        return from(value, roleCode, null);
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter) {
        return from(value, roleCode, inviter, null);
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter,
                                           Map<String, Object> supportAdvisor) {
        return from(value, roleCode, inviter, supportAdvisor, null, false);
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter,
                                           Map<String, Object> supportAdvisor, Map<String, Object> funds, boolean trustedIp) {
        return from(value, roleCode, inviter, supportAdvisor, funds, trustedIp, null);
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter,
                                           Map<String, Object> supportAdvisor, Map<String, Object> funds, boolean trustedIp,
                                           UserPresenceView presence) {
        return from(value, roleCode, inviter, supportAdvisor, funds, trustedIp, presence, null);
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter,
                                           Map<String, Object> supportAdvisor, Map<String, Object> funds, boolean trustedIp,
                                           UserPresenceView presence, Map<String, Object> invitationCounts) {
        return from(value, roleCode, inviter, supportAdvisor, funds, trustedIp, presence, invitationCounts, Map.of());
    }

    public static UserProfileListView from(UserAccountView value, String roleCode, UserInviterView inviter,
                                           Map<String, Object> supportAdvisor, Map<String, Object> funds, boolean trustedIp,
                                           UserPresenceView presence, Map<String, Object> invitationCounts,
                                           Map<String, Object> teamFields) {
        String role = roleCode == null ? "" : roleCode.trim().toUpperCase(Locale.ROOT);
        boolean full = Set.of("SUPER_ADMIN", "RISK", "AUDITOR").contains(role);
        boolean canFinance = canReadFunds(role);
        boolean canSeeRiskBand = full || "SUPPORT".equals(role);
        boolean canSeeDevices = full || "SUPPORT".equals(role);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("robot", false);
        fields.putAll(teamFields);
        fields.put("presence", presence == null ? NullNode.getInstance() : presence);
        if (invitationCounts != null) fields.put("invitationCounts", invitationCounts);
        if (full) fields.put("lastLoginIp", trustedIp ? value.lastLoginIp() : null);
        return new UserProfileListView(
                value.userNo(), value.nickname(), value.phoneMasked(), value.countryCode(),
                value.status(), value.userLevel(), value.vRank(),
                full ? value.twoFactorEnabled() : null,
                canFinance ? value.walletUsdt() : null,
                canFinance ? value.walletNex() : null,
                full ? value.riskScore() : null,
                canSeeRiskBand ? value.riskBand() : null,
                canSeeDevices ? value.deviceCount() : null,
                canSeeDevices ? value.activeDeviceCount() : null,
                value.registeredAt(), value.lastLoginAt(), inviter, supportAdvisor, canFinance ? funds : null,
                Collections.unmodifiableMap(fields));
    }
}
