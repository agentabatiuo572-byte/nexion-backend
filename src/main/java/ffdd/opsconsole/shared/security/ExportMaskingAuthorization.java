package ffdd.opsconsole.shared.security;

import ffdd.opsconsole.shared.exception.BizException;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ExportMaskingAuthorization {
    private final SuperAdminAuthorization superAdmins;

    public boolean canComplete(Authentication authentication) {
        return superAdmins.isSuperAdmin(authentication);
    }

    public void requireComplete() {
        if (!canComplete(SecurityContextHolder.getContext().getAuthentication())) {
            throw new BizException(403, "EXPORT_UNMASKED_FORBIDDEN");
        }
    }
}
