package ffdd.opsconsole.team.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.shared.outbox.EventConsumerDeliveryService;
import ffdd.opsconsole.shared.outbox.EventOutboxMessage;
import ffdd.opsconsole.team.domain.VRankPromotionContext;
import ffdd.opsconsole.user.application.SponsorChangeService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class SponsorChangeRankConsumer {
    private static final String GROUP = "sponsor-change-rank";
    private final EventConsumerDeliveryService deliveries;
    private final VRankPromotionEngine ranks;
    private final ObjectMapper json;

    @EventListener
    @Transactional(rollbackFor = Exception.class)
    public void consume(EventOutboxMessage message) throws com.fasterxml.jackson.core.JsonProcessingException {
        if (!SponsorChangeService.EVALUATE_EVENT.equals(message.getEventType())
                || !"SPONSOR_CHANGE".equals(message.getAggregateType())
                || !Boolean.TRUE.equals(message.getServerAuthoritative())) return;
        var claim = deliveries.claim(message, GROUP, "event-outbox", message.getEventId(), 0);
        if (!claim.claimed()) {
            if ("SUCCESS".equals(claim.status())) return;
            throw new IllegalStateException("SPONSOR_CHANGE_RANK_DELIVERY_NOT_COMPLETE:" + claim.status());
        }
        var ids = json.readTree(message.getPayload()).path("userIds");
        if (!ids.isArray() || ids.isEmpty()) throw new IllegalStateException("SPONSOR_CHANGE_RANK_USERS_MISSING");
        var covered = new java.util.LinkedHashSet<Long>();
        for (var id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
                throw new IllegalStateException("SPONSOR_CHANGE_RANK_USER_INVALID");
            }
            covered.add(id.longValue());
        }
        for (var id : covered) {
            ranks.evaluate(new VRankPromotionContext(id, VRankPromotionContext.TriggerType.SYSTEM_EVALUATION,
                    message.getEventId(), "ENGINE", covered));
        }
        deliveries.markSuccess(GROUP, claim.eventId(), covered.size());
    }
}
