package ffdd.opsconsole.content.businessnotification;

import ffdd.opsconsole.content.businessnotification.mapper.BusinessNotificationMapper;
import ffdd.opsconsole.content.businessnotification.mapper.BusinessNotificationMapper.GiftTrial;
import ffdd.opsconsole.content.domain.I18nLearningRepository;
import ffdd.opsconsole.content.domain.I18nMessagePairView;
import ffdd.opsconsole.emergency.application.OpsKillSwitchService;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nexion.business-notifications.enabled", havingValue = "true")
public class GiftTrialNotifications {
    private static final String KEY = "notifications.business.gift_trial_24h.";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'xxx");
    private final BusinessNotificationMapper mapper;
    private final I18nLearningRepository messages;
    private final OpsKillSwitchService killSwitch;

    // A separate transaction keeps failures here independent of purchases, withdrawals and H2 notices.
    @Scheduled(fixedDelayString = "${nexion.business-notifications.delay-ms:30000}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void scan() {
        // The activation migration publishes these keys after installing the claim tables.
        var title = messages.findPublishedMessagePair(KEY + "title");
        if (title.isEmpty()) return;
        var trials = mapper.giftTrialDeadlines();
        if (trials.isEmpty() || killSwitch.notificationEmergencyStop()) return;
        var body = messages.findPublishedMessagePair(KEY + "body").orElseThrow();
        var details = messages.findPublishedMessagePair("notifications.details").orElseThrow();
        for (var trial : trials) {
            if (mapper.markGiftTrialReminder(trial) == 0) continue;
            String key = "GIFT24:" + trial.deviceId();
            String bizNo = "NATIVE1:" + key;
            if (mapper.receipt(key, bizNo, trial.userId()) == 0) continue;
            String language = InterfaceLanguages.baseCode(trial.language());
            mapper.notifyGiftTrial(trial, bizNo, localize(title.get(), language),
                    summary(trial, trial.appZone(), localize(body, language)), localize(details, language));
        }
    }

    public record Alert(Map<String, String> copy, Instant expiresAt) {}

    public Alert push(long notificationId, long userId, String installationZone) {
        GiftTrial trial = mapper.giftTrialForPush(notificationId, userId);
        if (trial == null) return null;
        String language = InterfaceLanguages.baseCode(trial.language());
        String title = localize(messages.findPublishedMessagePair(KEY + "title").orElseThrow(), language);
        String body = localize(messages.findPublishedMessagePair(KEY + "body").orElseThrow(), language);
        String zone = installationZone == null ? trial.appZone() : installationZone;
        return new Alert(Map.of("title", title, "body", summary(trial, zone, body)),
                trial.endsAt().atZone(StorageTime.ZONE).toInstant());
    }

    private String localize(I18nMessagePairView message, String language) {
        String localized = switch (language) {
            case "zh" -> message.zh();
            case "vi" -> message.vi();
            default -> message.translations().getOrDefault(language, message.en());
        };
        return localized == null || localized.isBlank() ? message.en() : localized;
    }

    private String summary(GiftTrial trial, String installationZone, String template) {
        ZoneId zone = zoneOrDefault(trial.userZone(), zoneOrDefault(installationZone, StorageTime.ZONE));
        String time = TIME.format(trial.endsAt().atZone(StorageTime.ZONE).withZoneSameInstant(zone));
        return template.replace("{time}", time).replace("{device}", trial.deviceName());
    }

    private ZoneId zoneOrDefault(String value, ZoneId fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            return ZoneId.of(value.trim());
        } catch (DateTimeException invalidZone) {
            return fallback;
        }
    }
}
