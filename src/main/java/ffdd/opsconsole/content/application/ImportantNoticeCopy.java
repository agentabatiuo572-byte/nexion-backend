package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import ffdd.opsconsole.content.domain.ImportantNoticeContent;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.mapper.NotificationCampaignMapper;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class ImportantNoticeCopy {
    private final ObjectMapper json;
    private final NotificationCampaignMapper notifications;

    ImportantNoticeContent.Text resolve(long userId, String locale, String content) {
        String language = InterfaceLanguages.baseCode(locale == null || locale.isBlank()
                ? notifications.notificationReaderLanguage(userId) : locale);
        try {
            return json.readValue(content, ImportantNoticeContent.class).localized(language);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("IMPORTANT_NOTICE_CONTENT_INVALID", invalid);
        }
    }
}
