package ffdd.opsconsole.user.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportCustomerProfileService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.finance.application.FinanceSupportReadService;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.user.domain.UserOpsRepository;
import ffdd.opsconsole.user.domain.UserProfileListView;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
public class UserProfileFundsService {
    private final UserOpsRepository users;
    private final AdminOperatorRoleResolver roles;
    private final SupportOwnershipService ownership;
    private final FinanceSupportReadService finance;
    private final SupportCustomerProfileService profile;

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> summary(String userKey) {
        return finance.profileFundSummary(authorizedCustomer(userKey));
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> flows(String userKey, long page, int size, String currency, String status,
            String from, String to, String kind, String group) {
        return profile.flowsForAuthorizedCustomer(authorizedCustomer(userKey), page, size, currency, status, from, to, kind, group);
    }

    private Long authorizedCustomer(String userKey) {
        if (!UserProfileListView.canReadFunds(roles.resolveCode())) {
            throw new BizException(403, "C1_FUNDS_FORBIDDEN");
        }
        boolean scoped = ownership.currentSupportReader();
        Long id = users.findUserIdByLookupKey(userKey).orElseThrow(() ->
                new BizException(404, scoped ? "SUPPORT_CUSTOMER_NOT_FOUND" : "USER_NOT_FOUND"));
        if (scoped) ownership.customerQueryScope(id);
        return id;
    }
}
