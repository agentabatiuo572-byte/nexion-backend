package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.infrastructure.ImportantNoticeEntity;
import ffdd.opsconsole.content.mapper.ImportantNoticeMapper;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ImportantNoticeGenerator {
    private final ImportantNoticeMapper mapper;
    private final ImportantNoticeCopy copy;

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void expire() {
        mapper.expire();
    }

    @Transactional
    public void generate(long userId, String eventKey, long sourceId, String sourceKey, LocalDateTime occurredAt) {
        boolean rank = eventKey.startsWith("VRANK_");
        // V1 serializes promotions across all eight templates. Hold the event template
        // until both inserts commit, so closing the template cannot miss an in-flight row.
        if (rank) mapper.lockRankGroup();
        var template = mapper.lockEnabled(eventKey, occurredAt);
        if (template == null) return;
        String dedup = rank ? Long.toString(sourceId)
                : eventKey.startsWith("FIRST_") ? Long.toString(userId) : sourceKey;
        if (mapper.generated(eventKey, dedup)) return;

        LocalDateTime expires = occurredAt.plusDays(template.days());
        String status = expires.isAfter(template.processedAt()) ? "PENDING" : "EXPIRED";
        if (rank) {
            if (mapper.superseded(userId, occurredAt, sourceId)) status = "VOID";
            mapper.replaceOlder(userId, occurredAt, sourceId);
        }
        // A notification's existing unique business number also identifies its popup.
        String no = "B303-" + UUID.randomUUID().toString().replace("-", "");
        var notice = new ImportantNoticeEntity();
        notice.setNoticeNo(no);
        notice.setUserId(userId);
        notice.setEventKey(eventKey);
        notice.setSourceId(sourceId);
        notice.setSourceKey(sourceKey);
        notice.setDedupKey(dedup);
        notice.setStatus(status);
        notice.setOccurredAt(occurredAt);
        notice.setExpiresAt(expires);
        mapper.insert(notice);
        if ("CONGRATS".equals(template.category())) {
            var text = copy.resolve(userId, null, template.content());
            mapper.notifyUser(no, userId, text.title(), text.body());
        }
    }
}
