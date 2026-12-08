package ffdd.opsconsole.shared.security;

import io.netty.util.NetUtil;

public final class ClientIpMask {
    private ClientIpMask() {
    }

    public static String maskReceipt(String value) {
        if (value != null && value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){2}\\.\\*")) {
            return mask(value.substring(0, value.length() - 1) + "0");
        }
        if (value != null && value.matches("([0-9a-fA-F]{1,4}:){4}\\*")) {
            return mask(value.substring(0, value.length() - 1) + "0:0:0:0");
        }
        return mask(value);
    }

    public static String mask(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        byte[] ip = NetUtil.createByteArrayFromIpAddressString(value.strip());
        if (ip == null) {
            return null;
        }
        if (ip.length == 4) {
            return (ip[0] & 255) + "." + (ip[1] & 255) + "." + (ip[2] & 255) + ".*";
        }
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < 8; i += 2) {
            prefix.append(Integer.toHexString(((ip[i] & 255) << 8) | (ip[i + 1] & 255))).append(':');
        }
        return prefix.append('*').toString();
    }
}
