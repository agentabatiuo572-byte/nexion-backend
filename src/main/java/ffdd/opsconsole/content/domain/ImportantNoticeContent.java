package ffdd.opsconsole.content.domain;

import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import java.util.regex.Pattern;

/** Keep empty translations in storage. Resolve a whole language only when displaying it. */
public record ImportantNoticeContent(Text zh, Text en, Text vi) {
    private static final Text EMPTY = new Text("", "", "", "", "");

    public ImportantNoticeContent {
        zh = zh == null ? EMPTY : zh;
        en = en == null ? EMPTY : en;
        vi = vi == null ? EMPTY : vi;
    }

    public record Text(String title, String reward, String body, String note, String buttonLabel) {
        private static final Pattern BLANK = Pattern.compile("[\\s\\p{Z}\\uFEFF]*");

        public Text {
            title = value(title);
            reward = value(reward);
            body = value(body);
            note = value(note);
            buttonLabel = value(buttonLabel);
        }

        private static String value(String text) {
            return text == null || BLANK.matcher(text).matches() ? "" : text;
        }

        public boolean empty() {
            return title.isEmpty() && reward.isEmpty() && body.isEmpty() && note.isEmpty() && buttonLabel.isEmpty();
        }
    }

    public Text original(String language) {
        return switch (language) {
            case "zh" -> zh;
            case "vi" -> vi;
            default -> en;
        };
    }

    public Text localized(String locale) {
        Text text = original(InterfaceLanguages.baseCode(locale));
        return text.empty() ? en : text;
    }
}
