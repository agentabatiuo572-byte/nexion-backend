package ffdd.opsconsole.content.application;

import java.net.URI;
import java.net.URISyntaxException;

/** Shared validation for an advisor's own contact and the notice template fallback. */
public final class SupportAgentIm {
    private SupportAgentIm() {}

    public static boolean valid(String tool, String link) {
        if (tool == null || link == null) return tool == null && link == null;
        if (link.isBlank() || link.codePointCount(0, link.length()) > 500) return false;
        URI uri;
        try {
            uri = new URI(link);
        } catch (URISyntaxException invalid) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getPort() > 65535) return false;
        if ("OTHER".equals(tool)) return true;
        String host = switch (tool) {
            case "TELEGRAM" -> "t.me";
            case "WHATSAPP" -> "wa.me";
            default -> null;
        };
        return host != null && host.equalsIgnoreCase(uri.getHost())
                && !uri.normalize().getPath().replace("/", "").isBlank();
    }
}
