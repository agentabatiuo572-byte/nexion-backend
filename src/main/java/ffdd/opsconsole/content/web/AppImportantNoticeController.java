package ffdd.opsconsole.content.web;

import ffdd.opsconsole.content.application.AppImportantNoticeService;
import ffdd.opsconsole.content.application.AppImportantNoticeService.Detail;
import ffdd.opsconsole.content.application.AppImportantNoticeService.Pending;
import ffdd.opsconsole.shared.api.ApiResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/app/important-notice")
@PreAuthorize("authentication.details['subjectType'] == 'USER'")
@RequiredArgsConstructor
public class AppImportantNoticeController {
    private final AppImportantNoticeService service;

    @GetMapping
    public ApiResult<Pending> pending(Authentication auth, @RequestParam(required = false) String locale) {
        return service.pending(Long.parseLong(auth.getName()), locale);
    }

    @GetMapping("/{noticeNo}")
    public ApiResult<Detail> detail(Authentication auth, @PathVariable String noticeNo,
                                    @RequestParam(required = false) String locale) {
        return service.detail(Long.parseLong(auth.getName()), noticeNo, locale);
    }

    @PostMapping("/{noticeNo}/shown")
    public ApiResult<Void> shown(Authentication auth, @PathVariable String noticeNo) {
        return service.report(Long.parseLong(auth.getName()), noticeNo, false);
    }

    @PostMapping("/{noticeNo}/acted")
    public ApiResult<Void> acted(Authentication auth, @PathVariable String noticeNo) {
        return service.report(Long.parseLong(auth.getName()), noticeNo, true);
    }
}
