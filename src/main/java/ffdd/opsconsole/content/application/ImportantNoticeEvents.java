package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.mapper.ImportantNoticeEventMapper;
import ffdd.opsconsole.content.mapper.ImportantNoticeEventMapper.Event;
import ffdd.opsconsole.content.mapper.ImportantNoticeEventMapper.Window;
import ffdd.opsconsole.shared.outbox.EventOutboxMessage;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class ImportantNoticeEvents {
    private final ImportantNoticeEventMapper mapper;
    private final ImportantNoticeGenerator generator;

    @EventListener
    public void onPromotion(EventOutboxMessage message) {
        if (!"VRANK_PROMOTION_COMPLETED".equals(message.getEventType())) return;
        // The message has no upgrade id. Re-read the account's committed log, including consecutive upgrades.
        try {
            for (Window window : mapper.enabledWindows()) {
                if ("VRANK".equals(window.kind())) project(window, Long.valueOf(message.getAggregateId()));
            }
        } catch (RuntimeException failure) {
            log.warn("Important notice promotion will retry from the level log, eventId={}", message.getEventId(), failure);
        }
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 30000)
    public void scan() {
        for (Window window : mapper.enabledWindows()) {
            try {
                project(window, null);
            } catch (RuntimeException failure) {
                log.error("Important notice source unavailable, kind={}", window.kind(), failure);
            }
        }
    }

    // Cursors last only for this scan. The next scan also finds late commits and failed projections,
    // while the source queries exclude every notice already written, including terminal ones.
    private void project(Window window, Long rankUserId) {
        long after = 0;
        String afterIntent = "";
        while (true) {
            List<Event> page = switch (window.kind()) {
                case "VRANK" -> mapper.promotions(window.since(), rankUserId, after);
                case "FIRST_PURCHASE" -> mapper.purchases(window.since(), after);
                case "FIRST_WITHDRAWAL" -> mapper.withdrawals(window.since(), after);
                case "WITHDRAWAL_FROZEN" -> mapper.freezes(window.since(), after);
                case "PURCHASE_REVIEW" -> mapper.reviews(window.since(), afterIntent);
                default -> throw new IllegalStateException("Unknown important notice source " + window.kind());
            };
            for (Event event : page) {
                try {
                    generator.generate(event.userId(), event.eventKey(), event.sourceId(), event.sourceKey(), event.occurredAt());
                } catch (RuntimeException failure) {
                    log.error("Important notice generation will retry, eventKey={} sourceKey={}",
                            event.eventKey(), event.sourceKey(), failure);
                }
            }
            if (page.size() < ImportantNoticeEventMapper.PAGE_SIZE) return;
            Event last = page.get(page.size() - 1);
            after = "FIRST_PURCHASE".equals(window.kind()) ? last.userId() : last.sourceId();
            afterIntent = last.sourceKey();
        }
    }

    public boolean eligible(long userId, String eventKey, long sourceId, String sourceKey) {
        return switch (eventKey) {
            case "WITHDRAWAL_FROZEN" -> mapper.frozen(userId, sourceKey);
            case "PURCHASE_REVIEW" -> mapper.inReview(userId, sourceKey);
            default -> true;
        };
    }
}
