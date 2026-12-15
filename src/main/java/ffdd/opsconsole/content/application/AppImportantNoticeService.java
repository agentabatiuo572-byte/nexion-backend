package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import ffdd.opsconsole.emergency.application.OpsKillSwitchService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.content.mapper.ImportantNoticeMapper;
import ffdd.opsconsole.content.mapper.ImportantNoticeMapper.Row;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AppImportantNoticeService {
    private final ImportantNoticeMapper mapper;
    private final ImportantNoticeCopy copy;
    private final SupportAdvisorLinks advisors;
    private final ImportantNoticeEvents events;
    private final OpsKillSwitchService killSwitch;

    public record Pending(Notice pending) {}
    public record Detail(Notice notice) {}
    public record Notice(String noticeNo, String eventKey, String category, String title, String reward, String body,
                         String note, String buttonLabel, Map<String, String> action,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Long advisorId,
                         LocalDateTime createdAt, LocalDateTime expiresAt) {}

    @Transactional(readOnly = true)
    public ApiResult<Pending> pending(long userId, String locale) {
        if (killSwitch.notificationEmergencyStop()) return ApiResult.ok(new Pending(null));
        for (var row : mapper.pending(userId)) {
            if ("FUNDS".equals(row.category()) && !events.eligible(userId, row.eventKey(),
                    row.sourceId(), row.sourceKey())) continue;
            Notice notice = render(userId, locale, row);
            if (notice != null) return ApiResult.ok(new Pending(notice));
        }
        return ApiResult.ok(new Pending(null));
    }

    @Transactional(readOnly = true)
    public ApiResult<Detail> detail(long userId, String no, String locale) {
        var row = mapper.detail(userId, no);
        if (row == null) return ApiResult.fail(404, "IMPORTANT_NOTICE_NOT_FOUND");
        return ApiResult.ok(new Detail(row.enabled() ? render(userId, locale, row) : null));
    }

    private Notice render(long userId, String locale, Row row) {
        var text = copy.resolve(userId, locale, row.content());
        Map<String, String> action = Map.of("type", "SUPPORT_CHAT");
        Long advisorId = null;
        String target = row.targetType();
        if ("IM".equals(target)) {
            var advisor = advisors.current(userId);
            if (advisor != null) {
                advisorId = advisor.advisorId();
                action = Map.of("type", "IM", "imTool", advisor.imTool(), "url", advisor.imLink());
            } else {
                // An unconfigured legacy IM button must never open the in-app chat.
                if (row.imLink() == null || !SupportAgentIm.valid(row.imTool(), row.imLink())) return null;
                action = Map.of("type", "IM", "imTool", row.imTool(), "url", row.imLink());
            }
        } else if ("PAGE".equals(target)) {
            action = Map.of("type", "PAGE", "route", row.pageRoute());
        }
        return new Notice(row.noticeNo(), row.eventKey(), row.category(),
                text.title(), "FUNDS".equals(row.category()) ? "" : text.reward(), text.body(), text.note(), text.buttonLabel(), action, advisorId,
                row.createdAt(), row.expiresAt());
    }

    @Transactional
    public ApiResult<Void> report(long userId, String no, boolean acted) {
        // A repeated report can affect zero rows. Check ownership independently of the update count.
        if (!mapper.owned(userId, no)) return ApiResult.fail(404, "IMPORTANT_NOTICE_NOT_FOUND");
        if (acted) mapper.acted(userId, no);
        else mapper.shown(userId, no);
        return ApiResult.ok();
    }
}
