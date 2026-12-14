package ffdd.opsconsole.team.facade;

import ffdd.opsconsole.common.boundary.DomainFacade;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/** Callers authorize roots and keep internal descendant IDs out of unscoped responses. */
public interface SupportInvitationReadFacade extends DomainFacade {
    List<Invitation> readInvitations(Collection<Long> rootCustomerIds);

    InviteePage readInvitees(long rootCustomerId, boolean direct, int pageNum, int pageSize);

    record InviteePage(Invitation tree, List<Invitee> records) {}

    record Invitee(Long customerId, String userNo, String nickname, Integer layer, LocalDateTime registeredAt,
                   String status) {}

    /** COMPLETE proves traversal of the current relationship snapshot, not financial history coverage. */
    enum Completeness { COMPLETE, PARTIAL, UNKNOWN, FAILED }

    enum Reason {
        MISSING_ROOT, UNKNOWN_ENVIRONMENT, ENVIRONMENT_CONFLICT, DELETED_NODE,
        DANGLING_SPONSOR, INVALID_ROW, DUPLICATE_EDGE, CONFLICTING_EDGE, CYCLE, SOURCE_READ_FAILED,
        GENERATION_UPGRADING
    }

    /**
     * Observed, same-environment, retained customer IDs stay inside the server. Deleted intermediates are
     * traversed but excluded, and PARTIAL never promises a complete count. Overlapping roots cannot be added.
     * {@code withinRewardRange} counts depths 1-7; {@code beyondRewardRange} counts depths 8 and later.
     * Inviter-only problems are kept apart from the downward {@code reasons} and never affect counts.
     */
    record Invitation(long rootCustomerId, Integer rootSandbox, List<Long> directCustomerIds, List<Long> descendantCustomerIds,
                      int withinRewardRange, int beyondRewardRange, Completeness completeness, Set<Reason> reasons,
                      Set<Reason> inviterReasons) {
        public Invitation {
            directCustomerIds = List.copyOf(directCustomerIds);
            descendantCustomerIds = List.copyOf(descendantCustomerIds);
            reasons = Set.copyOf(reasons);
            inviterReasons = Set.copyOf(inviterReasons);
        }

        /** Source-compatible shape for callers that only provide the old depth-free result. */
        public Invitation(long rootCustomerId, Integer rootSandbox, List<Long> directCustomerIds,
                          List<Long> descendantCustomerIds, Completeness completeness, Set<Reason> reasons) {
            this(rootCustomerId, rootSandbox, directCustomerIds, descendantCustomerIds,
                    descendantCustomerIds.size(), 0, completeness, reasons, Set.of());
        }

        public int direct() { return directCustomerIds.size(); }
        public int total() { return descendantCustomerIds.size(); }

        public static Invitation failed(long root) {
            return new Invitation(root, null, List.of(), List.of(), 0, 0,
                    Completeness.FAILED, Set.of(Reason.SOURCE_READ_FAILED), Set.of());
        }

        public String countStatus() { return completeness == Completeness.COMPLETE ? "AVAILABLE" : completeness.name(); }
        public List<String> countReasons() { return reasons.stream().map(Enum::name).sorted().toList(); }
    }
}
