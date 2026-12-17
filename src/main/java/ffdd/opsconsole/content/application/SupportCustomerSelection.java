package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportAnalyticsMapper;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.TeamListing;
import java.util.*;
import lombok.RequiredArgsConstructor;

/** Both support lists select within their own authorized candidates before sorting or paging. */
@ApplicationService
@RequiredArgsConstructor
public class SupportCustomerSelection {
    private final SupportBindingSourceService sources;
    private final SupportPayableOrderService orders;
    private final SupportAnalyticsMapper grants;

    public record Options(String source, boolean payable, String expectedPayableVersion, boolean deviceCounts) {
        public static Options read(Map<String,List<String>> raw) {
            String source = single(raw, "bindingSource");
            boolean payable = flag(raw, "payableOnly");
            String expected = single(raw, "expectedPayableVersion");
            if (!payable && expected != null) throw invalid();
            return new Options(source, payable, expected, flag(raw, "includeDeviceCounts"));
        }

        public boolean filters() { return source != null || payable; }
    }

    public static String single(Map<String,List<String>> raw, String name) {
        var values = raw.get(name);
        if (values == null) return null;
        if (values.size() != 1 || values.get(0) == null || values.get(0).isBlank()) throw invalid();
        return values.get(0);
    }

    public static boolean flag(Map<String,List<String>> raw, String name) {
        String value = single(raw, name);
        if (value == null || "false".equals(value)) return false;
        if ("true".equals(value)) return true;
        throw invalid();
    }

    private static BizException invalid() { return new BizException(422, "SUPPORT_CUSTOMER_FILTER_INVALID"); }

    void requireGrant(ReadScope scope, String code) {
        if (!SupportOwnershipService.hasAuthority(code) || grants.activePermission(scope.actorId(),code).isEmpty())
            throw new BizException(403,"SUPPORT_SCOPE_FORBIDDEN");
    }

    Selection select(ReadScope scope, Options options, TeamListing teams, String keyword, long pageNum) {
        if (teams != null && (teams.opportunity() != null || teams.includeTeamGrowth() || teams.teamWindow()!=null))
            requireGrant(scope,"service_customer_team_read");
        Set<Long> ids = options.source() == null ? null : sources.currentCustomerIds(scope, options.source());
        SupportPayableOrderService.Ordered payable = null;
        Map<Long,Integer> position = null;
        if (options.payable()) {
            if (teams != null && (teams.opportunity() != null || !"DEFAULT".equals(teams.sort()))) throw invalid();
            payable = orders.ordered(scope,keyword,pageNum,options.expectedPayableVersion());
            position = new HashMap<>();
            for (long id : payable.customerIds()) position.put(id,position.size());
        }
        return new Selection(ids, teams, payable, position);
    }

    record Selection(Set<Long> ids, TeamListing teams, SupportPayableOrderService.Ordered payable,
                     Map<Long,Integer> position) {
        boolean matches(long id) {
            return (ids == null || ids.contains(id)) && (position == null || position.containsKey(id))
                    && (teams == null || teams.opportunity() == null || teams.matches(id));
        }
        Comparator<Long> order() {
            return position != null ? Comparator.comparingInt(position::get) : teams == null ? null : teams.order();
        }
        void metadata(Map<String,Object> result) {
            if (payable == null) return;
            result.put("payableVersion", payable.queryVersion());
            result.put("payableAsOf", payable.evaluatedAt());
        }
    }
}
