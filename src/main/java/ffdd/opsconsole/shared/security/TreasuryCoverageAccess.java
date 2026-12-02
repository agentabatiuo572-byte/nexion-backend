package ffdd.opsconsole.shared.security;

import java.util.Set;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

public final class TreasuryCoverageAccess {
    private static final String B1 = "overview_b1_read";
    private static final String D3 = "finance_d3_read";
    private static final String L3 = "bi_l3_read";
    private static final Set<String> AUTHORITIES = Set.of(B1, D3, L3);
    public static final String READ_EXPRESSION = "hasAnyAuthority('" + B1 + "', '" + D3 + "', '" + L3 + "')";

    private TreasuryCoverageAccess() {}

    public static boolean canRead() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getAuthorities().stream()
                        .map(GrantedAuthority::getAuthority).anyMatch(AUTHORITIES::contains);
    }
}
