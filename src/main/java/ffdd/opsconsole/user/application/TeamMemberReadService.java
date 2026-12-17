package ffdd.opsconsole.user.application;

import static ffdd.opsconsole.content.application.SupportOwnershipService.hasAuthority;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.application.SupportOwnershipService.CustomerReadAccess;
import ffdd.opsconsole.finance.application.SupportListFundsReadService;
import ffdd.opsconsole.shared.customer.CustomerPhoneFilter;
import ffdd.opsconsole.shared.customer.mapper.CustomerPhoneMapper;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.AdminOperatorRoleResolver;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import ffdd.opsconsole.user.application.TeamStatistics.Snapshot;
import ffdd.opsconsole.user.domain.UserProfileListView;
import ffdd.opsconsole.user.infrastructure.UserEntity;
import ffdd.opsconsole.user.mapper.TeamStatisticsMapper;
import ffdd.opsconsole.user.mapper.TeamStatisticsMapper.CurrentUser;
import ffdd.opsconsole.user.mapper.UserOpsMapper;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Shared invitation drawer and profile team table. Only the team facts are versioned. */
@Slf4j
@ApplicationService
@RequiredArgsConstructor
@Transactional(isolation = Isolation.REPEATABLE_READ)
public class TeamMemberReadService {
    private static final Set<String> FULL_ROLES = Set.of("SUPER_ADMIN", "RISK", "AUDITOR");
    private static final int BATCH_SIZE = 1000;
    private final TeamStatistics statistics;
    private final SupportOwnershipService ownership;
    private final AdminOperatorRoleResolver roles;
    private final OpsUser360Service details;
    private final SupportListFundsReadService pageFunds;
    private final OpsUserService users;
    private final UserOpsMapper userMapper;
    private final TeamStatisticsMapper statisticsMapper;
    private final CustomerPhoneMapper phoneMapper;
    @Value("${nexion.deployment.trusted-proxy-forwarding:false}")
    private final boolean trustedLoginIp;

    public record Query(String relation, String paymentStatus, String keyword, Integer layer, String vRank,
                        String sortBy, String sortDirection, Integer pageNum, Integer pageSize, String expectedTeamVersion,
                        Boolean includeTeamGrowth, String teamWindow, String registeredWithin) {
        public Query {
            if (relation == null) relation = "ALL";
            if (paymentStatus == null) paymentStatus = "ALL";
            keyword = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
            if (vRank != null && vRank.isBlank()) vRank = null;
            if (sortBy == null) sortBy = "DEFAULT";
            if (sortDirection == null) sortDirection = "ASC";
            if (pageNum == null) pageNum = 1;
            if (pageSize == null) pageSize = 20;
        }

        private void validate() {
            if (!Set.of("DIRECT", "INDIRECT", "ALL").contains(relation)
                    || !Set.of("ALL", "PAID", "UNPAID").contains(paymentStatus)
                    || (layer != null && (layer < 1 || "DIRECT".equals(relation) || ("INDIRECT".equals(relation) && layer == 1)))
                    || (vRank != null && !vRank.matches("V[0-8]"))
                    || (registeredWithin != null && !TeamListing.validWindow(registeredWithin))
                    || pageNum < 1 || !Set.of(20, 50, 100).contains(pageSize)) {
                throw new BizException(400, "INVITEE_QUERY_INVALID");
            }
        }
    }

    public boolean canReadTeam() {
        return profileRole() != null;
    }

    private String profileRole() {
        if (!hasAuthority("user_c1hub_read")) return null;
        if (ownership.currentSupportReader()) return hasAuthority("service_customer_team_read") ? "SUPPORT" : null;
        String role = roles.resolveCode();
        return role != null && (FULL_ROLES.contains(role) || "GROWTH".equals(role)) ? role : null;
    }

    public Map<String, Object> profile(String userKey, Query query) {
        String role = profileRole();
        if (role == null) throw new BizException(403, "USER_TEAM_READ_FORBIDDEN");
        Long id = userMapper.findUserIdByLookupKey(userKey.strip());
        if (id == null) throw new BizException(404, "SUPPORT".equals(role) ? "SUPPORT_CUSTOMER_NOT_FOUND" : "USER_NOT_FOUND");
        return members(id, role, false, query);
    }

    public Map<String, Object> support(long customerId, Query query) {
        requireSupportTeam();
        return members(customerId, "SUPPORT", true, query);
    }

    private static void requireSupportTeam() {
        if ((!hasAuthority("service_m1_read") && !hasAuthority("service_m3_read"))
                || !hasAuthority("service_customer_team_read")) {
            throw new BizException(403, "SUPPORT_TEAM_READ_FORBIDDEN");
        }
    }

    public Map<String, Object> profileAnalysis(String userKey, String expectedTeamVersion) {
        String role = profileRole();
        if (role == null) throw new BizException(403, "USER_TEAM_READ_FORBIDDEN");
        boolean scoped = "SUPPORT".equals(role);
        // This endpoint takes the user code, never an email, phone number or referral code.
        if (!userKey.matches("[Uu](?:[0-9]{8}|[1-9][0-9]{8,17})|[1-9][0-9]{0,17}"))
            throw new BizException(404, scoped ? "SUPPORT_CUSTOMER_NOT_FOUND" : "USER_NOT_FOUND");
        long root = Long.parseLong(userKey.replaceFirst("^[Uu]", ""));
        return analysis(root, scoped, false, expectedTeamVersion);
    }

    public Map<String, Object> supportAnalysis(long customerId, String expectedTeamVersion) {
        requireSupportTeam();
        return analysis(customerId, true, true, expectedTeamVersion);
    }

    private Map<String, Object> analysis(long root, boolean scoped, boolean supportEntry, String expectedTeamVersion) {
        if (scoped) ownership.requireRead(root);
        var account = statisticsMapper.analysisRoot(root);
        if (scoped && (account == null || account.deleted() || (supportEntry && account.sandbox() != 0)))
            throw new BizException(404, "SUPPORT_CUSTOMER_NOT_FOUND");
        if (account == null) {
            if (statisticsMapper.robotExists(root)) throw new BizException(422, "ROBOT_NOT_SUPPORTED");
            throw new BizException(404, "USER_NOT_FOUND");
        }
        if (account.deleted()) throw new BizException(404, "USER_DELETED");

        var listing = TeamListing.open(statistics, true, null, null, expectedTeamVersion, true, null, null);
        listing.requireVersion(1);
        Snapshot snapshot = listing.snapshot();
        var result = new LinkedHashMap<String, Object>();
        listing.metadata(result);
        result.put("root", Map.of("userNo", TeamStatistics.userNo(root), "sandbox", account.sandbox() == 1));
        var stats = snapshot.user(root);
        if (stats == null) {
            result.put("rootStatus", snapshot.available() ? "PENDING" : "NO_STATS");
            if (snapshot.available()) result.put("teamStatus", "PENDING");
            return result;
        }

        result.put("chain", chain(snapshot, root, account.sandbox(), scoped, supportEntry));
        if (stats.reason() != null) {
            result.put("rootStatus", "RELATION_ERROR");
            result.put("reason", stats.reason());
            return result;
        }
        result.put("rootStatus", "READY");
        var distribution = snapshot.distribution(root);
        var summary = new LinkedHashMap<String, Object>();
        summary.put("total", analysisGroup(stats.total()));
        summary.put("firstSeven", breakdown(distribution.firstSeven()));
        summary.put("beyondSeven", breakdown(distribution.beyondSeven()));
        summary.put("growth", Map.of("7d", snapshot.growth(root, "7d"), "30d", snapshot.growth(root, "30d")));
        summary.put("maxDepth", stats.maxDepth());
        result.put("summary", summary);
        var layers = new ArrayList<Map<String, Object>>();
        for (var group : distribution.layers()) {
            var layer = breakdown(group);
            layer.put("layer", layers.size() + 1);
            layers.add(layer);
        }
        result.put("layers", layers);
        return result;
    }

    private static Map<String, Object> breakdown(TeamStatistics.Layer layer) {
        var fields = analysisGroup(layer.group());
        fields.put("newMembers", layer.newMembers());
        return fields;
    }

    private static Map<String, Object> analysisGroup(TeamStatistics.Group group) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("count", group.count());
        if (group.paidCount() != null) fields.put("paidCount", group.paidCount());
        if (group.amountUsdt() != null) fields.put("amountUsdt", group.amountUsdt().toPlainString());
        if (group.reason() != null) fields.put("reason", group.reason());
        return fields;
    }

    private Map<String, Object> chain(Snapshot snapshot, long root, int sandbox, boolean scoped, boolean supportEntry) {
        // A cycle or invalid edge ends at UNKNOWN in the publication. Never return a partial lineage.
        var ids = new ArrayList<Long>();
        var parent = snapshot.inviter(root);
        while (parent.userId() != null) {
            ids.add(parent.userId());
            parent = snapshot.inviter(parent.userId());
        }
        if ("UNKNOWN".equals(parent.status())) return Map.of("state", "UNKNOWN", "reason", "INVITER_RELATION_UNKNOWN");
        if (ids.isEmpty()) return Map.of("state", "NONE");
        Collections.reverse(ids);
        var ancestors = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            var batch = ids.subList(i, Math.min(i + BATCH_SIZE, ids.size()));
            var current = new HashMap<Long, CurrentUser>();
            for (var row : statisticsMapper.currentUsers(batch, sandbox)) current.put(row.id(), row);
            var readable = scoped ? ownership.readableCustomerIds(batch) : Set.<Long>of();
            for (long id : batch) {
                var user = current.get(id);
                if (user == null) return Map.of("state", "UNKNOWN", "reason", "INVITER_UNAVAILABLE");
                String code = TeamStatistics.userNo(id);
                boolean navigable = user.active() && (!scoped || readable.contains(id));
                var view = new LinkedHashMap<String, Object>();
                view.put("userNo", code);
                view.put("state", user.active() ? "PRESENT" : "DELETED");
                view.put("navigable", navigable);
                if (user.active()) view.put("nickname", user.nickname());
                if (navigable) view.put("targetId", supportEntry ? Long.toString(id) : code);
                ancestors.add(view);
            }
        }
        return Map.of("state", "READY", "ancestors", ancestors);
    }

    private Map<String, Object> members(long root, String role, boolean supportEntry, Query q) {
        long started = System.nanoTime();
        boolean scoped = "SUPPORT".equals(role);
        if (scoped) ownership.requireRead(root);
        var account = userMapper.selectOne(Wrappers.<UserEntity>lambdaQuery()
                .select(UserEntity::getId, UserEntity::getNickname, UserEntity::getSandbox)
                .eq(UserEntity::getId, root).eq(UserEntity::getIsDeleted, 0)
                .eq(supportEntry, UserEntity::getSandbox, 0));
        if (account == null) throw new BizException(404, scoped ? "SUPPORT_CUSTOMER_NOT_FOUND" : "USER_NOT_FOUND");
        q.validate();
        var listing = TeamListing.open(statistics, true, q.sortBy(), q.sortDirection(), q.expectedTeamVersion(),
                Boolean.TRUE.equals(q.includeTeamGrowth()), q.teamWindow(), null);
        listing.requireVersion(q.pageNum());
        Snapshot snapshot = listing.snapshot();

        var summary = snapshot.user(root);
        var result = new LinkedHashMap<String, Object>();
        result.put("userNo", TeamStatistics.userNo(root));
        result.put("nickname", account.getNickname());
        listing.metadata(result);
        if (snapshot.available() && summary == null) result.put("teamStatus", "PENDING");
        result.put("teamStats", listing.projection(root, true));
        result.put("relation", q.relation());
        result.put("pageNum", q.pageNum());
        result.put("pageSize", q.pageSize());
        if (summary == null || summary.reason() != null) {
            if (!snapshot.available()) result.put("invitationCounts", details.invitationCounts(List.of(root)).get(root));
            result.put("status", "UNAVAILABLE");
            result.put("total", null);
            result.put("records", List.of());
            return result;
        }

        var layers = snapshot.members(root);
        // Keep the published depth through deleted intermediates, but never disclose their former identity.
        var targets = new LinkedHashSet<>(layers.keySet());
        for (long id : layers.keySet()) {
            Long parent = snapshot.inviter(id).userId();
            if (parent != null) targets.add(parent);
        }
        var ids = List.copyOf(targets);
        var current = new HashMap<Long, CurrentUser>();
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            var batch = ids.subList(i, Math.min(ids.size(), i + BATCH_SIZE));
            for (var user : statisticsMapper.currentUsers(batch, account.getSandbox())) current.put(user.id(), user);
        }
        boolean partial = layers.size() != summary.total().count();
        var candidates = new ArrayList<Long>();
        for (var entry : layers.entrySet()) {
            var member = current.get(entry.getKey());
            if (member == null || !member.active()) {
                partial = true;
                continue;
            }
            int layer = entry.getValue();
            if (("DIRECT".equals(q.relation()) && layer != 1) || ("INDIRECT".equals(q.relation()) && layer == 1)
                    || (q.layer() != null && q.layer() != layer)) continue;
            if (q.vRank() != null && !q.vRank().equals(member.vRank())) continue;
            if (q.registeredWithin() != null && !snapshot.registeredWithin(entry.getKey(), q.registeredWithin())) {
                if (snapshot.identity(entry.getKey()).registeredAt() == null) partial = true;
                continue;
            }
            candidates.add(entry.getKey());
        }

        // Only paid filters, paid sorts and phone searches need all candidate permissions before paging.
        String keyword = q.keyword();
        CustomerPhoneFilter.bindKeyword(keyword);
        var filter = CustomerPhoneFilter.current();
        String digits = filter == null ? null : filter.digits();
        boolean sandbox = Integer.valueOf(1).equals(account.getSandbox());
        boolean masked = keyword.matches("[0-9]{3}[*]{4}[0-9]{4}");
        boolean byPhone = !sandbox && (digits != null || masked);
        boolean byPayment = !"ALL".equals(q.paymentStatus());
        boolean byPaidMetric = !Set.of("DEFAULT", "TEAM_COUNT", "RECENT_TEAM_COUNT").contains(q.sortBy());
        var scope = scoped && (byPayment || byPaidMetric || byPhone) ? access(snapshot, candidates) : null;
        LongPredicate readable = id -> !scoped || (scope != null && scope.readable().contains(id));
        if (byPayment) candidates.removeIf(id -> !readable.test(id)
                || !q.paymentStatus().equals(snapshot.user(id).payment().status()));
        var matches = byPhone ? phones(candidates, scope) : Map.<Long, Phone>of();
        if (!keyword.isEmpty()) {
            // Classify before applying phone permissions so a hidden number never falls back to a nickname.
            boolean byName = !masked && !keyword.matches("u[0-9]+") && !keyword.matches("[+ -]*[0-9][+0-9 -]*");
            String code = keyword.replaceFirst("^u?0*(?=[0-9])", "");
            candidates.removeIf(id -> {
                if (id.toString().equals(code)) return false;
                if (byName) {
                    String name = current.get(id).nickname();
                    return name == null || !name.toLowerCase(Locale.ROOT).contains(keyword);
                }
                Phone phone = matches.get(id);
                return phone == null || !phone.matches(keyword, digits);
            });
        }
        Comparator<Long> defaultOrder = Comparator.<Long>comparingInt(layers::get)
                .thenComparing(id -> snapshot.identity(id).registeredAt(), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(id -> snapshot.identity(id).userNo());
        long sortStarted = System.nanoTime();
        var order = listing.order(readable);
        candidates.sort(order == null ? defaultOrder : order.thenComparing(defaultOrder));
        long sortNanos = System.nanoTime() - sortStarted;
        int start = (int) Math.min(candidates.size(), (q.pageNum() - 1L) * q.pageSize());
        var page = candidates.subList(start, Math.min(candidates.size(), start + q.pageSize()));
        var pageScope = scoped && scope == null ? access(snapshot, page) : scope;
        var pagePhones = byPhone || sandbox ? matches : phones(page, pageScope);
        result.put("status", partial ? "PARTIAL" : "AVAILABLE");
        result.put("total", candidates.size());
        boolean fundsVisible = scoped ? pageScope.hasPersonalMode() : UserProfileListView.canReadFunds(role);
        result.put("fundsVisibility", !fundsVisible ? "NONE" : scoped ? "OWN_CUSTOMERS" : "ALL");
        var personal = scoped ? Set.copyOf(pageScope.personal()) : Set.<Long>of();
        var fundIds = !fundsVisible ? List.<Long>of() : scoped ? page.stream().filter(personal::contains).toList() : page;
        long fundsStarted = System.nanoTime();
        var funds = fundIds.isEmpty() ? Map.<Long, Map<String, Object>>of()
                : supportEntry ? details.profileFunds(fundIds) : pageFunds.c1PageFunds(fundIds);
        long fundsNanos = System.nanoTime() - fundsStarted;
        var profiles = page.isEmpty() ? Map.<Long, UserOpsMapper.InviteeProfile>of() : userMapper.inviteeProfiles(page);
        var window = users.presenceWindow();
        var presence = users.profilePresence(page, window);
        result.put("readAt", window.asOf());
        var rows = new ArrayList<Map<String, Object>>();
        for (Long id : page) {
            var profile = profiles.get(id);
            var member = current.get(id);
            var identity = snapshot.identity(id);
            boolean navigable = profile != null && (!scoped || pageScope.readable().contains(id));
            var row = new LinkedHashMap<String, Object>();
            row.put("userNo", identity.userNo());
            row.put("nickname", member.nickname());
            row.put("layer", layers.get(id));
            row.put("status", member.status());
            row.put("registeredAt", identity.registeredAt() == null ? null
                    : identity.registeredAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            row.put("vRank", member.vRank());
            row.put("userLevel", profile == null ? null : profile.userLevel());
            row.put("lastLoginAt", profile == null ? null : profile.lastLoginAt());
            row.put("presence", presence.get(id));
            row.put("navigable", navigable);
            if (!"DIRECT".equals(q.relation())) row.put("inviter", inviter(snapshot.inviter(id), current, pageScope, supportEntry));
            if (navigable) {
                listing.project(row, id);
                if (supportEntry) row.put("customerId", id);
                Phone phone = pagePhones.get(id);
                row.put("phoneMasked", phone == null ? null : phone.masked());
                row.put("phoneFull", phone == null ? null : phone.full());
                if (funds.containsKey(id)) row.put("funds", funds.get(id));
                if (FULL_ROLES.contains(role)) row.put("lastLoginIp", trustedLoginIp ? profile.lastLoginIp() : null);
            } else {
                row.put("teamStats", listing.projection(id, false));
            }
            rows.add(row);
        }
        result.put("records", rows);
        if (!supportEntry && "TEAM_AMOUNT_USDT".equals(q.sortBy())) {
            long elapsed = System.nanoTime() - started;
            if (elapsed >= 50_000_000L) {
                log.info("c1_team_amount members={} pageRows={} sortUs={} fundsMs={} totalMs={}",
                        candidates.size(), page.size(), sortNanos / 1_000, fundsNanos / 1_000_000, elapsed / 1_000_000);
            }
        }
        return result;
    }

    private CustomerReadAccess access(Snapshot snapshot, List<Long> members) {
        var targets = new LinkedHashSet<>(members);
        for (long id : members) {
            var inviter = snapshot.inviter(id);
            if ("ACTIVE".equals(inviter.status())) targets.add(inviter.userId());
        }
        var ids = List.copyOf(targets);
        if (ids.size() <= BATCH_SIZE) return ownership.customerReadAccess(ids);
        var readable = new HashSet<Long>();
        var personal = new ArrayList<Long>();
        boolean personalMode = false;
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            var batch = ownership.customerReadAccess(ids.subList(i, Math.min(ids.size(), i + BATCH_SIZE)));
            readable.addAll(batch.readable());
            personal.addAll(batch.personal());
            personalMode = batch.hasPersonalMode();
        }
        return new CustomerReadAccess(readable, personal, personalMode);
    }

    private static Map<String, Object> inviter(TeamStatistics.Inviter inviter, Map<Long, CurrentUser> current,
                                                CustomerReadAccess scope, boolean supportEntry) {
        var view = new LinkedHashMap<String, Object>();
        var parent = current.get(inviter.userId());
        String state = inviter.status();
        if (inviter.userId() != null) {
            if (parent != null && Integer.valueOf(1).equals(parent.deleted())) state = "DELETED";
            else if (parent == null || !parent.active() || !"ACTIVE".equals(state)) state = "UNKNOWN";
        }
        boolean active = "ACTIVE".equals(state);
        boolean navigable = active && (scope == null || scope.readable().contains(inviter.userId()));
        view.put("state", active ? "PRESENT" : state);
        view.put("navigable", navigable);
        if (active || "DELETED".equals(state)) view.put("userNo", TeamStatistics.userNo(inviter.userId()));
        if (active) view.put("nickname", parent.nickname());
        if (supportEntry && navigable) view.put("customerId", inviter.userId());
        return view;
    }

    private Map<Long, Phone> phones(List<Long> ids, CustomerReadAccess scope) {
        var visible = scope == null ? ids : ids.stream().filter(scope.readable()::contains).toList();
        boolean full = CustomerPhoneFilter.canReadFull();
        var phones = new HashMap<Long, Phone>();
        for (int i = 0; i < visible.size(); i += BATCH_SIZE) {
            for (var customer : phoneMapper.customers(visible.subList(i, Math.min(visible.size(), i + BATCH_SIZE)))) {
                String raw = customer.phone();
                if (customer.sandbox() || raw == null || !raw.matches("[0-9]{8,15}")) continue;
                phones.put(customer.id(), new Phone(raw.substring(0, 3) + "****" + raw.substring(raw.length() - 4),
                        full ? SupportedUserPhonePolicy.displayNumber(customer.countryCode(), raw) : null));
            }
        }
        return phones;
    }

    private record Phone(String masked, String full) {
        boolean matches(String keyword, String digits) {
            if (masked.equals(keyword)) return true;
            if (digits == null || full == null) return false;
            String national = full.substring(full.indexOf(' ') + 1);
            // CustomerPhoneFilter only supplies authorized phone queries of at least four digits.
            return national.endsWith(digits) || digits.equals(full.substring(1).replace(" ", ""))
                    || (full.startsWith("+84 ") && digits.equals("0" + national));
        }
    }
}
