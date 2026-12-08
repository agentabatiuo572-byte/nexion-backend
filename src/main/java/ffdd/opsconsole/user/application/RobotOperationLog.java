package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** C7 presentation of stored robot actions, including rows written before the display contract. */
record RobotOperationLog(String action, Object before, Object after) {
    static RobotOperationLog project(String action, JsonNode before, JsonNode after) {
        return switch (action) {
            case "CREATE" -> new RobotOperationLog(action, null, fields(after, "nickname", "language"));
            case "PROFILE" -> changed("PROFILE_UPDATE", before, after, "nickname", "language", "tags", "remark", "registeredAt");
            case "PROFILE_SAVED" -> changed("PROFILE_UPDATE", before, after, "nickname");
            case "AVATAR" -> new RobotOperationLog("AVATAR_UPDATE", fields(before, "hasAvatar"),
                    fields(after, "contentType", "sizeBytes"));
            case "PASSWORDS" -> new RobotOperationLog("PASSWORDS_RESET", null,
                    fields(after, "loginPasswordReset", "paymentPinReset"));
            case "PHONE_REASSIGN", "PHONE_AUTO_CHANGED" -> new RobotOperationLog(action, phone(before), phone(after));
            case "PHONE_AUTO_DEACTIVATED" -> new RobotOperationLog(action,
                    fields(before, "slotState", "deviceIds"), fields(after, "slotState", "deviceIds"));
            case "STATUS" -> new RobotOperationLog("ENABLED".equals(after.path("status").asText()) ? "ENABLE" : "DISABLE",
                    fields(before, "status"), fields(after, "status"));
            case "BALANCE" -> balance(before, after);
            case "SET_RANK", "AUTO_RANK" -> new RobotOperationLog("SET_RANK".equals(action) ? "RANK_SET" : "RANK_AUTO",
                    fields(before, "rank"), fields(after, "rank"));
            case "SPONSOR" -> new RobotOperationLog("SPONSOR_CHANGE",
                    renamed(before, "userNo", "sponsorUserNo"), renamed(after, "userNo", "sponsorUserNo"));
            case "SUPPORT_AGENT" -> new RobotOperationLog("SUPPORT_AGENT_CHANGE",
                    renamed(before, "name", "supportAgentName"), renamed(after, "name", "supportAgentName"));
            case "F3_LEG" -> new RobotOperationLog("F3_LEG_ASSIGN", null, fields(after, "memberUserId", "leg"));
            case "DEVICES_GRANT" -> new RobotOperationLog(action, null, fields(after, "orderNo", "skuId", "quantity", "productName"));
            case "DEVICE_DAILY_EARNING" -> changed(action, before, after, "dailyUsdt", "dailyUvt");
            case "EARNINGS_BACKFILL" -> new RobotOperationLog(action, null,
                    fields(after, "creditedDays", "skippedDays", "usdt", "uvt", "referralUsdt", "referralUvt",
                            "businessCode", "businessMessage"));
            case "ORDER_REFUND" -> new RobotOperationLog(action, null, fields(after, "orderNo"));
            case "WITHDRAWAL_ARRIVE", "WITHDRAWAL_RETURN" -> new RobotOperationLog(action, null, fields(after, "withdrawalNo"));
            case "AMBASSADOR_APPROVE", "AMBASSADOR_REJECT" -> new RobotOperationLog(action, null, fields(after, "applicationId"));
            case "PAYOUT_ADDRESS", "APP_PAYOUT_ADDRESS_CHANGED" -> new RobotOperationLog("PAYOUT_ADDRESS_SET",
                    fields(before, "network", "address"), fields(after, "network", "address"));
            case "PAYOUT_BANK_CARD" -> new RobotOperationLog("PAYOUT_BANK_CARD_SET",
                    fields(before, "accountName", "accountNoTail"), fields(after, "accountName", "accountNoTail"));
            case "SESSIONS_REVOKE" -> new RobotOperationLog(action, null, fields(after, "revokedSessions"));
            case "PHONE_NOTICE_ACK" -> new RobotOperationLog(action, null, null);
            default -> new RobotOperationLog(action, null, null);
        };
    }

    private static RobotOperationLog balance(JsonNode before, JsonNode after) {
        String asset = after.path("asset").asText();
        String direction = after.path("direction").asText(null);
        if (direction == null) {
            // A legacy row does not distinguish setting a balance from a relative adjustment.
            return new RobotOperationLog("BALANCE", Map.of("asset", asset, "balance", before.get("amount")),
                    Map.of("asset", asset, "balance", after.get("amount")));
        }
        return new RobotOperationLog("BALANCE_" + direction + "_" + asset,
                renamed(before, "amount", "balance"), renamed(after, "amount", "balance"));
    }

    private static RobotOperationLog changed(String action, JsonNode before, JsonNode after, String... fields) {
        Map<String, JsonNode> oldValues = new LinkedHashMap<>();
        Map<String, JsonNode> newValues = new LinkedHashMap<>();
        for (String name : fields) {
            if (!Objects.equals(before.get(name), after.get(name))) {
                oldValues.put(name, before.get(name));
                newValues.put(name, after.get(name));
            }
        }
        return new RobotOperationLog(action, oldValues, newValues);
    }

    private static Map<String, JsonNode> fields(JsonNode value, String... names) {
        if (value == null) return null;
        Map<String, JsonNode> result = new LinkedHashMap<>();
        for (String name : names) {
            if (value.has(name)) result.put(name, value.get(name));
        }
        return result.isEmpty() ? null : result;
    }

    private static Map<String, JsonNode> renamed(JsonNode value, String from, String to) {
        return value == null || !value.has(from) ? null : Map.of(to, value.get(from));
    }

    private static String phone(JsonNode value) {
        if (value == null || !value.isTextual()) return null;
        String masked = value.textValue();
        return masked.matches("[0-9]{3}\\*{4}[0-9]{4}") ? masked : null;
    }
}
