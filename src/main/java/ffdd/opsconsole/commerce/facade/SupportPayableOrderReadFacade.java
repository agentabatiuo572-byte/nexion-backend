package ffdd.opsconsole.commerce.facade;

import ffdd.opsconsole.commerce.application.AppOrderCommandService;
import ffdd.opsconsole.commerce.mapper.PayableOrderReadMapper;
import ffdd.opsconsole.common.boundary.DomainFacade;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The caller owns the snapshot and authorizes customer IDs before reading order details. */
@Component
@RequiredArgsConstructor
public class SupportPayableOrderReadFacade implements DomainFacade {
    private final PayableOrderReadMapper mapper;
    private final AppOrderCommandService orders;
    @Value("${nexion.commerce.pending-order-ttl-minutes:30}")
    private final int ttlMinutes;

    // Restrict the scope lookup to potential buyers. This predicate alone never proves payability.
    public static final String PENDING = """
        o.is_deleted=0 AND o.order_status='PENDING_PAYMENT' AND o.payment_status='PENDING'
        AND o.activation_status='WAITING_PAYMENT' AND o.paid_at IS NULL
        """;
    public static final String CANDIDATE_CUSTOMERS = "SELECT DISTINCT o.user_id FROM nx_order o WHERE " + PENDING;

    public record Order(long customerId, String orderNo, String productName, BigDecimal amountUsdt,
                        LocalDateTime createdAt, LocalDateTime deadlineAt, long otherCount) {}

    public List<Order> latest(Collection<Long> authorizedCustomers, LocalDateTime evaluatedAt) {
        if (authorizedCustomers.isEmpty()) return List.of();
        String ids = authorizedCustomers.stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
        int ttl = Math.max(1, ttlMinutes);
        var conversionRequired = mapper.trialCandidates(ids, evaluatedAt, ttl).stream()
                .filter(row -> orders.requiresTrialConversionForPendingOrder(row.customerId(), row.orderNo()))
                .map(PayableOrderReadMapper.TrialCandidate::orderNo).toList();
        return mapper.latest(ids, evaluatedAt, ttl, conversionRequired);
    }
}
